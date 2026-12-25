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

    @Test
    fun `ekstraksi url berplafon jumlah dan panjang pindai`() {
        // Ekspektasi port Python 1:1 port-2695.py (6 kasus OK).
        assertEquals(
            listOf("https://Example.com/A", "http://b.example/x"),
            extractUrls(
                "lihat HTTPS://Example.com/A. dan http://b.example/x"
            )
        )
        assertEquals(
            listOf("https://a.example"),
            extractUrls("https://a.example https://a.example")
        )
        val many = (0 until 5000).joinToString(" ") {
            "https://example.com/$it"
        }
        assertEquals(200, extractUrls(many).size)
        assertEquals(
            "https://example.com/199", extractUrls(many).last()
        )
        assertEquals(
            emptyList<String>(),
            extractUrls("x".repeat(300_000) + " https://late.example")
        )
        assertEquals(emptyList<String>(), extractUrls("tanpa url"))
        // URL tunggal raksasa dibuang utuh (issue #2764).
        assertEquals(
            emptyList<String>(),
            extractUrls("https://x.example/" + "a".repeat(9000))
        )
        assertEquals(
            listOf("https://x.example/" + "a".repeat(8000)),
            extractUrls("https://x.example/" + "a".repeat(8000))
        )
    }

    @Test
    fun `url melewati plafon dihitung untuk dilaporkan`() {
        // Ekspektasi port Python 1:1 port-ui6.py (issue #2825).
        val long1 = "https://x.example/" + "a".repeat(9000)
        assertEquals(1, countTooLongUrls(long1))
        assertEquals(1, countTooLongUrls("https://a.example " + long1))
        assertEquals(1, countTooLongUrls(long1 + " " + long1))
        assertEquals(
            2,
            countTooLongUrls(
                long1 + " https://y.example/" + "b".repeat(9000)
            )
        )
        assertEquals(
            0, countTooLongUrls("https://x.example/" + "a".repeat(8000))
        )
        assertEquals(0, countTooLongUrls("tanpa url"))
        assertEquals(1, countTooLongUrls(long1 + "."))
    }

    @Test
    fun `teks masuk dan bahan sidik intent berplafon`() {
        // Ekspektasi port Python 1:1 port-2764.py.
        assertEquals(262_144, capIncomingText("x".repeat(300_000)).length)
        assertEquals("abc", capIncomingText("abc"))
        assertEquals("abc", intentSigMaterial("abc"))
        // Issue #2826: bahan sidik adalah teks utuh; dua share
        // sama panjang yang hanya beda di tengah tak bertabrakan.
        val material = intentSigMaterial(
            "a".repeat(10_000) + "b".repeat(10_000)
        )
        assertEquals(20_000, material.length)
        val shareA = "x".repeat(9000) + "https://a.example/" +
            "y".repeat(9000)
        val shareB = "x".repeat(9000) + "https://b.example/" +
            "y".repeat(9000)
        assertEquals(shareA.length, shareB.length)
        assertEquals(
            true, intentSigMaterial(shareA) != intentSigMaterial(shareB)
        )
    }

    @Test
    fun `tempelan kurung raksasa dipangkas linear`() {
        // Ekspektasi port Python 1:1 port-2757.py.
        assertEquals(
            "https://example.com/a",
            trimUrlCandidate("https://example.com/a" + ")".repeat(100_000))
        )
        assertEquals(
            "https://example.com/(a)",
            trimUrlCandidate(
                "https://example.com/(a)" + "]".repeat(50_000) + "."
            )
        )
    }
}
