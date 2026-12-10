package com.tasirin.httpdownloadmanager.download

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class EtagNormalizeTest {

    @Test
    fun `W-prefix dicopot - bentuk lemah dan kuat sama`() {
        // Issue #1621: server yang berganti W/"abc" <-> "abc" tak boleh
        // memicu "versi baru" + unduh ulang tiap tick.
        assertEquals("\"abc\"", normalizeEtagForCompare("W/\"abc\""))
        assertEquals("\"abc\"", normalizeEtagForCompare("\"abc\""))
        assertEquals(
            normalizeEtagForCompare("W/\"abc\""),
            normalizeEtagForCompare("\"abc\"")
        )
        assertEquals("\"x\"", normalizeEtagForCompare("w/\"x\""))
        assertEquals("\"x\"", normalizeEtagForCompare("W/ \"x\""))
    }

    @Test
    fun `tanda kutip dipertahankan - nilai beda tetap beda`() {
        assertEquals("\"abc\"", normalizeEtagForCompare("\"abc\""))
        assertEquals("abc", normalizeEtagForCompare("abc"))
        assertEquals("\"def\"", normalizeEtagForCompare("W/\"def\""))
    }

    @Test
    fun `spasi dan blank - dipangkas atau null`() {
        assertEquals("\"a\"", normalizeEtagForCompare("  \"a\"  "))
        assertEquals("\"a\"", normalizeEtagForCompare("  W/\"a\""))
        assertNull(normalizeEtagForCompare(null))
        assertNull(normalizeEtagForCompare(""))
        assertNull(normalizeEtagForCompare("   "))
    }

    @Test
    fun `cappedEtag - nilai wajar lolos, raksasa dibuang bukan dipangkas (issue 2203)`() {
        assertEquals("\"abc\"", cappedEtag("\"abc\""))
        assertEquals("W/\"abc\"", cappedEtag("W/\"abc\""))
        assertNull(cappedEtag(null))
        assertEquals("", cappedEtag(""))
        assertEquals(512, cappedEtag("x".repeat(512))?.length)
        // Di atas plafon = null (tak ada ETag): memangkas akan
        // menghasilkan validator yang tak pernah cocok dan resume
        // yang sah malah diinvalidasi.
        assertNull(cappedEtag("x".repeat(513)))
    }

    @Test
    fun `budget tick - 10 menit dari interval 30 menit`() {
        assertEquals(10 * 60 * 1000L, DownloadEngine.MONITOR_TICK_BUDGET_MS)
    }
}
