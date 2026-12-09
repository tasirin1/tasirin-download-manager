package com.tasirin.httpdownloadmanager.download

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MirrorSchemeTest {

    @Test
    fun `http dan https lolos, skema lain ditolak`() {
        assertTrue(isHttpUrl("http://example.com/a.zip"))
        assertTrue(isHttpUrl("https://example.com/a.zip"))
        assertTrue(isHttpUrl("HTTP://example.com/a.zip"))
        assertTrue(isHttpUrl("  https://example.com/a.zip  "))
    }

    @Test
    fun `ftp file dan skema lain ditolak`() {
        // Issue #1897: mirror ftp:// lolos admission lalu gagal obscure
        // (ClassCastException di openConn) saat failover — gerbang skema
        // di addDownload/sanitizeLoadedQueue memakai predikat ini.
        assertFalse(isHttpUrl("ftp://example.com/a.zip"))
        assertFalse(isHttpUrl("file:///sdcard/a.zip"))
        assertFalse(isHttpUrl("upload://video.mp4"))
        assertFalse(isHttpUrl("example.com/a.zip"))
        assertFalse(isHttpUrl(""))
        assertFalse(isHttpUrl("httpx://example.com/a.zip"))
    }
}
