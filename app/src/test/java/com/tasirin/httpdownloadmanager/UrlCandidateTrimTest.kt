package com.tasirin.httpdownloadmanager

import org.junit.Assert.assertEquals
import org.junit.Test

class UrlCandidateTrimTest {

    @Test
    fun `kurung berpasangan milik URL dipertahankan`() {
        // Nilai harapan dibuktikan port Python 1:1 (audit-dm-20261205/port-1750.py).
        assertEquals(
            "https://example.com/wiki/Berkas_(2024)",
            trimUrlCandidate("https://example.com/wiki/Berkas_(2024)")
        )
        assertEquals(
            "https://example.com/[a]",
            trimUrlCandidate("https://example.com/[a]")
        )
        assertEquals(
            "https://example.com/{a}",
            trimUrlCandidate("https://example.com/{a}")
        )
        // Titik tempelan sesudah kurung berpasangan: titik hilang, kurung tetap.
        assertEquals(
            "https://example.com/wiki/Berkas_(2024)",
            trimUrlCandidate("https://example.com/wiki/Berkas_(2024).")
        )
    }

    @Test
    fun `kurung pembungkus teks dipangkas`() {
        assertEquals("https://example.com/a", trimUrlCandidate("https://example.com/a)"))
        assertEquals("https://example.com/a", trimUrlCandidate("https://example.com/a]"))
        assertEquals("https://example.com/a", trimUrlCandidate("https://example.com/a}"))
        // Campuran: URL berpasangan + satu kurung pembungkus.
        assertEquals(
            "https://example.com/wiki/Berkas_(2024)",
            trimUrlCandidate("https://example.com/wiki/Berkas_(2024))")
        )
    }

    @Test
    fun `tanda baca polos dipangkas seperti perilaku lama`() {
        assertEquals("https://example.com/a", trimUrlCandidate("https://example.com/a."))
        assertEquals("https://example.com/a", trimUrlCandidate("https://example.com/a)."))
        assertEquals("https://example.com/a", trimUrlCandidate("https://example.com/a,"))
        assertEquals("https://example.com/a", trimUrlCandidate("https://example.com/a..."))
        assertEquals("https://example.com/a", trimUrlCandidate("https://example.com/a:"))
        assertEquals("https://example.com/a", trimUrlCandidate("https://example.com/a;"))
        assertEquals("https://example.com/a", trimUrlCandidate("https://example.com/a\u2026"))
        // Port di tengah URL tak tersentuh.
        assertEquals(
            "https://example.com:8080/a",
            trimUrlCandidate("https://example.com:8080/a")
        )
    }
}
