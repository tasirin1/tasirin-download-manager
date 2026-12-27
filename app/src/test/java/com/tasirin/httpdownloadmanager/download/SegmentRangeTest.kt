package com.tasirin.httpdownloadmanager.download

import com.tasirin.httpdownloadmanager.data.DownloadSegment
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SegmentRangeTest {

    @Test
    fun `ujung range tak dikirim atau pas - diizinkan`() {
        assertTrue(isSegmentEndAllowed(null, 999))
        assertTrue(isSegmentEndAllowed(999, 999))
    }

    @Test
    fun `ujung lebih kecil - ditoleransi, lebih besar - ditolak`() {
        // Server boleh mempersempit respons; kekurangan tertangkap cek
        // incomplete lalu retry mengisi sisa.
        assertTrue(isSegmentEndAllowed(499, 999))
        // Kelebihan = byte korup bila diserap (verifySize membolehkan overrun).
        assertFalse(isSegmentEndAllowed(1000, 999))
        assertFalse(isSegmentEndAllowed(5000, 999))
    }

    @Test
    fun `segmen utuh dikenali dari hitungan tercatatnya`() {
        // Rentang [0, 999] panjangnya 1000 byte (issue #630).
        assertTrue(isSegmentComplete(0, 999, 1000))
        // Kelebihan catatan (paranoia) tetap utuh.
        assertTrue(isSegmentComplete(0, 999, 1001))
        // Kurang satu byte saja belum utuh: Range sisanya masih sah.
        assertFalse(isSegmentComplete(0, 999, 999))
        assertFalse(isSegmentComplete(0, 999, 0))
        // Segmen bergeser: yang dihitung panjang rentang, bukan posisi akhir.
        assertTrue(isSegmentComplete(1000, 1999, 1000))
        assertFalse(isSegmentComplete(1000, 1999, 999))
    }

    @Test
    fun `panjang segmen terbuka jenuh, tidak membungkus`() {
        // Segmen terbuka [0, Long.MAX_VALUE] dari parseSegments (keluarga
        // #748/#789): panjang sebenarnya MAX+1, dijenuhkan ke MAX —
        // hitungan polos end - start + 1 membungkus ke Long.MIN_VALUE
        // dan segmen divonis tuntas tanpa satu byte pun (issue #812).
        // Nilai harapan dibuktikan dengan port Python 1:1.
        assertEquals(Long.MAX_VALUE, segmentLength(0, Long.MAX_VALUE))
        assertEquals(Long.MAX_VALUE - 4, segmentLength(5, Long.MAX_VALUE))
        assertEquals(10L, segmentLength(10, 19))
        assertEquals(1L, segmentLength(0, 0))
        assertTrue(isSegmentComplete(0, Long.MAX_VALUE, Long.MAX_VALUE))
        assertFalse(isSegmentComplete(0, Long.MAX_VALUE, Long.MAX_VALUE - 1))
    }

    @Test
    fun `resume single-stream sudah utuh - total diketahui dan catatan mencapai total`() {
        // Pas di total dan melebihi total (catatan basi) sama-sama utuh.
        assertTrue(isResumeAlreadyComplete(1000, 1000))
        assertTrue(isResumeAlreadyComplete(1001, 1000))
        // Kurang dari total -> tetap unduh; total tak diketahui -> tetap unduh.
        assertFalse(isResumeAlreadyComplete(999, 1000))
        assertFalse(isResumeAlreadyComplete(0, 1000))
        assertFalse(isResumeAlreadyComplete(1000, 0))
        assertFalse(isResumeAlreadyComplete(1000, -1))
    }

    @Test
    fun `tulis segmen dibatasi budget`() {
        assertEquals(100, cappedSegmentWrite(100, 1000))
        assertEquals(1000, cappedSegmentWrite(2000, 1000))
        // Budget habis/negatif -> nol: pemanggil wajib gagal eksplisit.
        assertEquals(0, cappedSegmentWrite(100, 0))
        assertEquals(0, cappedSegmentWrite(100, -50))
    }

    @Test
    fun `byte resume segmen terpangkas ke ketersediaan dan panjang segmen`() {
        // Nilai harapan dibuktikan port Python 1:1 (audit 14, port-1427.py).
        // Normal: catatan di dalam semua batas lolos apa adanya.
        assertEquals(500L, segmentResumeBytes(500, 1000, 1000))
        assertEquals(1000L, segmentResumeBytes(1000, 1000, 1000))
        // Migrasi warisan: catatan mendahului isi part -> pangkas ke isi part.
        assertEquals(1000L, segmentResumeBytes(1200, 1000, 1000))
        assertEquals(300L, segmentResumeBytes(500, 300, 1000))
        // Panjang segmen adalah plafon terakhir.
        assertEquals(400L, segmentResumeBytes(500, 1000, 400))
        assertEquals(1000L, segmentResumeBytes(Long.MAX_VALUE, Long.MAX_VALUE, 1000))
        // Nilai rusak (negatif di posisi mana pun) jatuh ke 0, bukan negatif.
        assertEquals(0L, segmentResumeBytes(0, 1000, 1000))
        assertEquals(0L, segmentResumeBytes(-5, 1000, 1000))
        assertEquals(0L, segmentResumeBytes(500, -1, 1000))
        assertEquals(0L, segmentResumeBytes(500, 1000, -1))
    }

    @Test
    fun `rencana segmen warisan ber-end melewati total dijepit ke total`() {
        // Nilai harapan dibuktikan port Python 1:1 (audit-dm-20261205/port-1740.py).
        fun seg(index: Int, start: Long, end: Long, downloaded: Long) =
            DownloadSegment(index, start, end, downloaded)
        // Segmen terakhir terbuka MAX: end -> total-1, progres dipertahankan.
        assertEquals(
            listOf(seg(0, 0, 499, 500), seg(1, 500, 999, 300)),
            clampSegmentEndsToTotal(
                listOf(seg(0, 0, 499, 500), seg(1, 500, Long.MAX_VALUE, 300)), 1000
            )
        )
        // Rencana normal persis total -> tak berubah.
        val normal = listOf(seg(0, 0, 499, 500), seg(1, 500, 999, 500))
        assertEquals(normal, clampSegmentEndsToTotal(normal, 1000))
        // Total tak diketahui -> tak berubah.
        val open = listOf(seg(0, 0, Long.MAX_VALUE, 10))
        assertEquals(open, clampSegmentEndsToTotal(open, 0))
        assertEquals(open, clampSegmentEndsToTotal(open, -5))
        // End melewati total (bukan MAX) + downloaded dijepit ke panjang baru.
        assertEquals(
            listOf(seg(0, 0, 499, 0), seg(1, 500, 999, 500)),
            clampSegmentEndsToTotal(
                listOf(seg(0, 0, 499, 0), seg(1, 500, 1500, 700)), 1000
            )
        )
        // Satu segmen terbuka: downloaded 5000 dijepit ke panjang baru 1000.
        assertEquals(
            listOf(seg(0, 0, 999, 1000)),
            clampSegmentEndsToTotal(listOf(seg(0, 0, Long.MAX_VALUE, 5000)), 1000)
        )
        // Start segmen ber-end terbesar sudah di luar total -> dibiarkan.
        val beyond = listOf(seg(0, 0, 99, 100), seg(1, 500, Long.MAX_VALUE, 0))
        assertEquals(beyond, clampSegmentEndsToTotal(beyond, 100))
        // Daftar kosong -> kosong.
        assertEquals(emptyList<DownloadSegment>(), clampSegmentEndsToTotal(emptyList(), 1000))
    }

    @Test
    fun `budget resume single-stream hanya dari total Content-Range respons 206`() {
        // Nilai harapan dibuktikan port Python 1:1 (maraton 12, port-1369).
        assertEquals(600L, singleStreamRangeBudget(206, 1000, 400))
        assertEquals(0L, singleStreamRangeBudget(206, 1000, 1000))
        // Catatan basi melebihi total -> budget 0, bukan negatif.
        assertEquals(0L, singleStreamRangeBudget(206, 1000, 1200))
        // 200 = klaim Content-Length (bisa basi) -> tanpa budget.
        assertEquals(null, singleStreamRangeBudget(200, 1000, 0))
        // 206 tanpa total rentang -> tanpa budget.
        assertEquals(null, singleStreamRangeBudget(206, null, 400))
        assertEquals(null, singleStreamRangeBudget(206, 0, 400))
    }

    @Test
    fun `total Content-Range segmen wajib cocok rencana (issue 2863)`() {
        assertEquals(1000L, parseContentRangeTotal("bytes 0-99/1000"))
        assertEquals(null, parseContentRangeTotal("bytes 0-99/*"))
        assertEquals(null, parseContentRangeTotal("bytes 0-99"))
        assertTrue(isSegmentRangeTotalAllowed(1000, 1000))
        // Resource berganti sesudah probe: total beda = tolak.
        assertFalse(isSegmentRangeTotalAllowed(2000, 1000))
        assertFalse(isSegmentRangeTotalAllowed(500, 1000))
        // Tak dinyatakan / rencana tak dikenal: toleransi lama.
        assertTrue(isSegmentRangeTotalAllowed(null, 1000))
        assertTrue(isSegmentRangeTotalAllowed(1000, 0))
    }

    @Test
    fun `awal Content-Range tak peka kapital unit bytes (issue 2986)`() {
        // Ekspektasi dibuktikan port Python 1:1
        // (port-2986-content-range-start.py, 16 kasus).
        assertEquals(0L, parseContentRangeStart("bytes 0-1048575/5242880"))
        assertEquals(100L, parseContentRangeStart("bytes 100-199/1000"))
        // Unit token RFC 9110 tak peka kapital: respons sah, bukan
        // malformed.
        assertEquals(100L, parseContentRangeStart("Bytes 100-199/1000"))
        assertEquals(0L, parseContentRangeStart("BYTES 0-1048575/5242880"))
        assertEquals(42L, parseContentRangeStart("bYtEs 42-99/100"))
        assertEquals(7L, parseContentRangeStart(" bytes 7-8/9 "))
        assertEquals(7L, parseContentRangeStart("bytes  7-8/9"))
        assertEquals(5L, parseContentRangeStart("bytes +5-9/10"))
        // Bentuk rusak / bukan byte-range tetap null.
        assertEquals(null, parseContentRangeStart(null))
        assertEquals(null, parseContentRangeStart(""))
        assertEquals(null, parseContentRangeStart("bytes */1000"))
        assertEquals(null, parseContentRangeStart("bytes -199/1000"))
        assertEquals(null, parseContentRangeStart("items 0-99/1000"))
        assertEquals(null, parseContentRangeStart("bytes100-199/1000"))
        assertEquals(null, parseContentRangeStart("bytes abc-def/1000"))
        assertEquals(null, parseContentRangeStart("bytes 99999999999999999999-1/2"))
    }
}
