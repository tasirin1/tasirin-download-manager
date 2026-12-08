package com.tasirin.httpdownloadmanager.download

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Validasi CRLF header kustom sebelum setRequestProperty (issue #1856). */
class CustomHeaderCrlfTest {

    @Test
    fun `normal - lolos`() {
        assertTrue(isSafeCustomHeader("X-Custom", "abc-123"))
        assertTrue(isSafeCustomHeader("Authorization", "Bearer token"))
        assertTrue(isSafeCustomHeader("X-Empty", ""))
    }

    @Test
    fun `nilai ber-CR - ditolak`() {
        assertFalse(isSafeCustomHeader("X-A", "a\rb"))
        assertFalse(isSafeCustomHeader("X-A", "a\r\nAuthorization: Basic eA=="))
    }

    @Test
    fun `nilai ber-LF - ditolak`() {
        assertFalse(isSafeCustomHeader("X-A", "a\nAuthorization: Basic eA=="))
    }

    @Test
    fun `nama ber-CR atau LF - ditolak`() {
        assertFalse(isSafeCustomHeader("X\r-A", "b"))
        assertFalse(isSafeCustomHeader("X\n-A", "b"))
    }
}
