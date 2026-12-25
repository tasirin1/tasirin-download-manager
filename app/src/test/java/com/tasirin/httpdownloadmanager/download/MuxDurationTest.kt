package com.tasirin.httpdownloadmanager.download

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MuxDurationTest {

    @Test
    fun `durasi lengkap dan dalam toleransi - true`() {
        // Berkas utuh: sampel terakhir hanya tertinggal satu durasi
        // sampel dari ujung yang dinyatakan.
        assertTrue(isTrackComplete(writtenUs = 299_000_000, declaredUs = 300_000_000))
        assertTrue(isTrackComplete(writtenUs = 298_000_000, declaredUs = 300_000_000))
        // Tepat di batas toleransi 2 detik untuk klip 10 detik.
        assertTrue(isTrackComplete(writtenUs = 8_000_000, declaredUs = 10_000_000))
    }

    @Test
    fun `terpotong jauh - false`() {
        // Issue #1606: video 300 detik yang hanya tersalin 30 detik
        // (total tak diketahui, EOF prematur tanpa exception) harus gagal,
        // bukan terbit COMPLETED sebagai video pendek.
        assertFalse(isTrackComplete(writtenUs = 30_000_000, declaredUs = 300_000_000))
        assertFalse(isTrackComplete(writtenUs = 7_900_000, declaredUs = 10_000_000))
        assertFalse(isTrackComplete(writtenUs = 0, declaredUs = 10_000_000))
        assertFalse(isTrackComplete(writtenUs = -1, declaredUs = 10_000_000))
    }

    @Test
    fun `durasi tak dinyatakan - tak ada yang diperiksa`() {
        assertTrue(isTrackComplete(writtenUs = 0, declaredUs = 0))
        assertTrue(isTrackComplete(writtenUs = 0, declaredUs = -5))
    }

    @Test
    fun `offset awal track tidak menutupi pemotongan ekor (issue 2498)`() {
        // Audio mulai 5 detik sesudah video, durasi dinyatakan 60
        // detik, isi tersalin hanya 53 detik (PTS mentah 5..58 detik).
        assertEquals(53_000_000L, trackCopiedDurationUs(5_000_000, 58_000_000))
        assertFalse(isTrackComplete(trackCopiedDurationUs(5_000_000, 58_000_000), 60_000_000))
        // Isi utuh dengan offset yang sama tetap lolos.
        assertTrue(isTrackComplete(trackCopiedDurationUs(5_000_000, 64_900_000), 60_000_000))
        assertEquals(-1L, trackCopiedDurationUs(null, null))
        assertEquals(0L, trackCopiedDurationUs(0, 0))
    }

    @Test
    fun `offset awal A V dipertahankan basis bersama (issue 2457)`() {
        // Audio mulai 0,5 detik lebih lambat: jeda itu tetap ada.
        val baseAudioLate = muxPtsBase(videoFirstPts = 0, audioFirstPts = 500_000)
        assertEquals(0L, normalizeMuxPts(pts = 0, ptsBase = baseAudioLate))
        assertEquals(500_000L, normalizeMuxPts(pts = 500_000, ptsBase = baseAudioLate))
        // Video mulai lebih lambat: giliran video yang mempertahankan jeda.
        val baseVideoLate = muxPtsBase(videoFirstPts = 200_000, audioFirstPts = 0)
        assertEquals(200_000L, normalizeMuxPts(pts = 200_000, ptsBase = baseVideoLate))
        assertEquals(0L, normalizeMuxPts(pts = 0, ptsBase = baseVideoLate))
        // Kasus umum adaptif (keduanya ~0): perilaku lama.
        val baseZero = muxPtsBase(videoFirstPts = 0, audioFirstPts = 0)
        assertEquals(1_000_000L, normalizeMuxPts(pts = 1_000_000, ptsBase = baseZero))
        // PTS pertama negatif yang sah tetap jadi basis terkecil.
        val baseNegative = muxPtsBase(videoFirstPts = -1, audioFirstPts = 500_000)
        assertEquals(0L, normalizeMuxPts(pts = -1, ptsBase = baseNegative))
        assertEquals(500_001L, normalizeMuxPts(pts = 500_000, ptsBase = baseNegative))
    }

    @Test
    fun `PTS B-frame tanpa drift kumulatif (issue 2668)`() {
        // Urutan decode B-frame (ms->us disederhanakan): presentasi
        // 0,40,80,... tiba sebagai 0,120,40,80,240,160,...
        val seq = listOf(0L, 120L, 40L, 80L, 240L, 160L, 200L, 360L, 280L, 320L, 480L)
        // API 25+: PTS asli diteruskan persis ke muxer B-frame.
        var last = -1L
        val exact = seq.map { pts ->
            muxPtsToWrite(pts, 0L, last, bFramesSupported = true).also { last = it }
        }
        assertEquals(seq, exact)
        // API 23-24: jepit naik non-kumulatif; jangkar 240/360/480
        // kembali ke PTS asli (drift lama menggesernya ratusan ms).
        last = -1L
        val clamped = seq.map { pts ->
            muxPtsToWrite(pts, 0L, last, bFramesSupported = false).also { last = it }
        }
        assertEquals(
            listOf(0L, 120L, 121L, 122L, 240L, 241L, 242L, 360L, 361L, 362L, 480L),
            clamped
        )
        // Negatif relatif basis + duplikat: jepit awal saja.
        assertEquals(0L, muxPtsToWrite(40L, 100L, 20L, bFramesSupported = true))
        assertEquals(41L, muxPtsToWrite(40L, 0L, 40L, bFramesSupported = true))
        assertEquals(80L, muxPtsToWrite(80L, 0L, 41L, bFramesSupported = true))
    }
}
