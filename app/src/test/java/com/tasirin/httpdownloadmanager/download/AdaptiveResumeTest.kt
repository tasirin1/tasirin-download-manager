package com.tasirin.httpdownloadmanager.download

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AdaptiveResumeTest {

    @Test
    fun `keputusan resume adaptif`() {
        // Nilai harapan dibuktikan port Python 1:1 (audit 14, port-1434.py).
        assertEquals(
            AdaptiveResumeAction.FRESH,
            adaptiveResumeAction(existing = 0, code = 200, rangeStart = null, rangeTotal = null)
        )
        assertEquals(
            AdaptiveResumeAction.APPEND,
            adaptiveResumeAction(existing = 0, code = 206, rangeStart = 0, rangeTotal = 500)
        )
        assertEquals(
            AdaptiveResumeAction.APPEND,
            adaptiveResumeAction(existing = 100, code = 206, rangeStart = 100, rangeTotal = 500)
        )
        // Issue #1627: 206 yang mengklaim total LEBIH KECIL dari awal
        // Range = resource menyusut, temp bukan prefix-nya lagi.
        // Vonis RESTART (buang prefix basi + unduh ulang dari nol,
        // sama seperti temp basi pada 416) — bukan APPEND yang
        // mempertahankan prefix basi lalu lolos cek underrun satu arah.
        assertEquals(
            AdaptiveResumeAction.RESTART,
            adaptiveResumeAction(existing = 100, code = 206, rangeStart = 100, rangeTotal = 60)
        )
        // Batas: total SAMA dengan temp = sisa kosong, temp sudah utuh —
        // APPEND (loop langsung berhenti, byte == total) tetap benar.
        assertEquals(
            AdaptiveResumeAction.APPEND,
            adaptiveResumeAction(existing = 100, code = 206, rangeStart = 100, rangeTotal = 100)
        )
        // Total tak dinyatakan = tak bisa menilai — APPEND seperti dulu.
        assertEquals(
            AdaptiveResumeAction.APPEND,
            adaptiveResumeAction(existing = 100, code = 206, rangeStart = 100, rangeTotal = null)
        )
        // Issue #1603 + #1693 (keputusan pemilik): 206 tanpa Content-Range
        // DITOLAK seperti CR malformed — badan tak terverifikasi, jangan
        // dipercaya sebagai resume-append. Dulu kasus ini mengunci APPEND.
        assertEquals(
            AdaptiveResumeAction.FAIL,
            adaptiveResumeAction(existing = 100, code = 206, rangeStart = null, rangeTotal = null)
        )
        assertEquals(
            AdaptiveResumeAction.FAIL,
            adaptiveResumeAction(existing = 0, code = 206, rangeStart = null, rangeTotal = null)
        )
        assertEquals(
            AdaptiveResumeAction.FAIL,
            adaptiveResumeAction(existing = 100, code = 206, rangeStart = 50, rangeTotal = 500)
        )
        // Issue #1560: 206 yang memulai dari byte 0 atas temp berisi =
        // badan isi penuh — FRESH, bukan FAIL. Offset acak lain tetap FAIL.
        // (Nilai dibuktikan port Python 1:1 audit-dm-20261204/port-1560.py.)
        assertEquals(
            AdaptiveResumeAction.FRESH,
            adaptiveResumeAction(existing = 100, code = 206, rangeStart = 0, rangeTotal = 500)
        )
        assertEquals(
            AdaptiveResumeAction.FAIL,
            adaptiveResumeAction(existing = 100, code = 206, rangeStart = 1, rangeTotal = 500)
        )
        assertEquals(
            AdaptiveResumeAction.FAIL,
            adaptiveResumeAction(existing = 0, code = 206, rangeStart = 5, rangeTotal = 500)
        )
        assertEquals(
            AdaptiveResumeAction.FRESH,
            adaptiveResumeAction(existing = 100, code = 200, rangeStart = null, rangeTotal = null)
        )
        assertEquals(
            AdaptiveResumeAction.COMPLETE,
            adaptiveResumeAction(existing = 500, code = 416, rangeStart = null, rangeTotal = 500)
        )
        assertEquals(
            AdaptiveResumeAction.RESTART,
            adaptiveResumeAction(existing = 100, code = 416, rangeStart = null, rangeTotal = 500)
        )
        assertEquals(
            AdaptiveResumeAction.RESTART,
            adaptiveResumeAction(existing = 600, code = 416, rangeStart = null, rangeTotal = 500)
        )
        assertEquals(
            AdaptiveResumeAction.RESTART,
            adaptiveResumeAction(existing = 100, code = 416, rangeStart = null, rangeTotal = null)
        )
        assertEquals(
            AdaptiveResumeAction.FAIL,
            adaptiveResumeAction(existing = 0, code = 416, rangeStart = null, rangeTotal = 500)
        )
        assertEquals(
            AdaptiveResumeAction.FAIL,
            adaptiveResumeAction(existing = 100, code = 404, rangeStart = null, rangeTotal = null)
        )
        assertEquals(
            AdaptiveResumeAction.FAIL,
            adaptiveResumeAction(existing = 100, code = 500, rangeStart = null, rangeTotal = null)
        )
    }

    @Test
    fun `2xx non-200 bukan FRESH - temp resume dipertahankan (issue 2454)`() {
        // 204/205 tanpa badan dan 201 bukan pengiriman berkas: vonis
        // FAIL mempertahankan temp, bukan menimpanya kosong.
        for (code in listOf(201, 204, 205, 226)) {
            assertEquals(
                AdaptiveResumeAction.FAIL,
                adaptiveResumeAction(existing = 900, code = code, rangeStart = null, rangeTotal = null)
            )
            assertEquals(
                AdaptiveResumeAction.FAIL,
                adaptiveResumeAction(existing = 0, code = code, rangeStart = null, rangeTotal = null)
            )
        }
        assertEquals(
            AdaptiveResumeAction.FRESH,
            adaptiveResumeAction(existing = 900, code = 200, rangeStart = null, rangeTotal = null)
        )
    }

    @Test
    fun `identitas temp adaptif - etag memutuskan, total cadangan (issue 2858)`() {
        // ETag sama (weak/strong dinormalisasi) = resource sama.
        assertTrue(adaptiveIdentityMatches("\"a\"", 500, "W/\"a\"", 999))
        // ETag beda = encode lain walau total kebetulan sama.
        assertFalse(adaptiveIdentityMatches("\"a\"", 500, "\"b\"", 500))
        // Tanpa ETag: total wajib sama persis.
        assertTrue(adaptiveIdentityMatches(null, 500, null, 500))
        assertFalse(adaptiveIdentityMatches(null, 500, null, 900))
        // ETag tersimpan, respons tanpa ETag: total yang menilai.
        assertTrue(adaptiveIdentityMatches("\"a\"", 500, null, 500))
        // Tak terverifikasi (temp warisan tanpa sidecar / tanpa
        // pembanding) = jangan tempel buta.
        assertFalse(adaptiveIdentityMatches(null, 0, null, 500))
        assertFalse(adaptiveIdentityMatches("\"a\"", 0, null, 0))
    }

    @Test
    fun `sidecar identitas adaptif - encode parse bolak-balik (issue 2858)`() {
        assertEquals(
            AdaptiveTempIdentity("\"abc\"", 12345L),
            parseAdaptiveIdentity(encodeAdaptiveIdentity("\"abc\"", 12345L))
        )
        assertEquals(
            AdaptiveTempIdentity(null, 0L),
            parseAdaptiveIdentity(encodeAdaptiveIdentity(null, 0L))
        )
        assertNull(parseAdaptiveIdentity("bukan-angka\n\"abc\""))
        assertNull(parseAdaptiveIdentity("-5\n"))
        assertNull(parseAdaptiveIdentity(""))
    }
}
