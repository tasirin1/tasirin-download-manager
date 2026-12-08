package com.tasirin.httpdownloadmanager.download

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Klasifikasi host CDN Instagram (issue #1854): hanya host scontent
 *  sungguhan yang menerima Referer/Origin Instagram. */
class InstagramCdnHostTest {

    @Test
    fun `scontent fbcdn - lolos`() {
        assertTrue(isInstagramCdnHost("scontent.fcgk4-1.fna.fbcdn.net"))
        assertTrue(isInstagramCdnHost("scontent.sin6-1.fna.fbcdn.net"))
    }

    @Test
    fun `cdninstagram - lolos`() {
        assertTrue(isInstagramCdnHost("cdninstagram.com"))
        assertTrue(isInstagramCdnHost("scontent.cdninstagram.com"))
        assertTrue(isInstagramCdnHost("scontent-cdn1-1.cdninstagram.com"))
    }

    @Test
    fun `scontent di domain asing - ditolak`() {
        assertFalse(isInstagramCdnHost("scontent.evil.com"))
        assertFalse(isInstagramCdnHost("scontentx.attacker.test"))
        assertFalse(isInstagramCdnHost("scontent.fbcdn.net.evil.com"))
        assertFalse(isInstagramCdnHost("scontentx.fbcdn.net"))
    }

    @Test
    fun `host fbcdn lain dan kosong - ditolak`() {
        assertFalse(isInstagramCdnHost("video.xx.fbcdn.net"))
        assertFalse(isInstagramCdnHost("instagram.com"))
        assertFalse(isInstagramCdnHost(""))
    }
}
