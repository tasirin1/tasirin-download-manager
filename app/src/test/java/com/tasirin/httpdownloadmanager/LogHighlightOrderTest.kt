package com.tasirin.httpdownloadmanager

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Urutan span sorotan log (issue #2590). */
class LogHighlightOrderTest {

    @Test
    fun `span merah error dipasang sebelum sorotan pencarian`() {
        // Span yang dipasang terakhir menang di rentang tumpang
        // tindih: kata yang dicari di baris ERROR/FAILED wajib teks
        // gelap di atas kuning, bukan merah di atas kuning pucat.
        val found = SourceLocator.findSource(
            "src/main/java/com/tasirin/httpdownloadmanager/LogActivity.kt"
        )
        assertTrue("LogActivity.kt tidak ditemukan", found != null)
        val src = found!!.readText()
        val start = src.indexOf("private fun highlightLog")
        assertTrue(start >= 0)
        val body = src.substring(start, src.indexOf("private fun lineContains", start))
        val red = body.indexOf("ForegroundColorSpan(0xFFC62828.toInt())")
        val searchBg = body.indexOf("R.color.log_highlight_bg")
        val searchFg = body.indexOf("R.color.text_primary")
        assertTrue(red >= 0 && searchBg >= 0 && searchFg >= 0)
        assertTrue("span merah harus mendahului sorotan pencarian", red < searchBg)
        assertTrue(red < searchFg)
    }

    @Test
    fun `sorotan pencarian log berplafon lima ratus`() {
        // Ekspektasi port Python 1:1 port-2694.py (7 kasus OK).
        assertEquals(
            listOf(0, 6, 12),
            logHighlightPositions("Error error ERROR", "error")
        )
        assertEquals(listOf(0, 2), logHighlightPositions("aaaa", "aa"))
        assertEquals(emptyList<Int>(), logHighlightPositions("abc", ""))
        assertEquals(emptyList<Int>(), logHighlightPositions("abc", "  "))
        assertEquals(
            (0 until 500).toList(),
            logHighlightPositions("e".repeat(20_000), "e")
        )
        assertEquals(
            listOf(0), logHighlightPositions("abcabc", "abc", 1)
        )
        assertEquals(emptyList<Int>(), logHighlightPositions("abc", "x"))
        // Penanda terpangkas (issue #2766, port-2766.py).
        val many = "e".repeat(600)
        assertTrue(
            logHighlightHasMore(many, "e", logHighlightPositions(many, "e"))
        )
        val exact = "e".repeat(500)
        assertTrue(
            !logHighlightHasMore(
                exact, "e", logHighlightPositions(exact, "e")
            )
        )
        assertTrue(
            logHighlightHasMore(
                "abcabc", "abc", logHighlightPositions("abcabc", "abc", 1), 1
            )
        )
        assertTrue(!logHighlightHasMore("abc", "x", emptyList()))
    }

    @Test
    fun `nama ekspor log dan klaim tanpa mengikuti symlink`() {
        // Ekspektasi port Python 1:1 port-2760.py (3 kasus OK).
        assertEquals(
            "httpdm-serverlog-20261225-120000.txt",
            logExportFileName("20261225-120000", 0)
        )
        assertEquals(
            "httpdm-serverlog-20261225-120000 (1).txt",
            logExportFileName("20261225-120000", 1)
        )
        assertEquals(
            "httpdm-serverlog-x.txt", logExportFileName("x", -3)
        )
        // Wiring klaim atomik dikunci struktural: Os stub di
        // unit test JVM, pola tes call-site #1892.
        val found = SourceLocator.findSource(
            "src/main/java/com/tasirin/httpdownloadmanager/LogActivity.kt"
        )
        assertTrue("LogActivity.kt tidak ditemukan", found != null)
        val src = found!!.readText()
        assertTrue(src.contains("openNewNoFollowOutput(target)"))
        assertTrue(!src.contains("target.writeText(exportText)"))
    }
}
