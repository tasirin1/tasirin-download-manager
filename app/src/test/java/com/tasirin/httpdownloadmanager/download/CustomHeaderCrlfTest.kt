package com.tasirin.httpdownloadmanager.download

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Validasi header kustom sebelum setRequestProperty (issue #1856/#2673). */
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
    fun `nama bukan token RFC 9110 - ditolak bukan menggagalkan unduhan (issue 2673)`() {
        assertFalse(isSafeCustomHeader("X Foo", "bar"))
        assertFalse(isSafeCustomHeader("X:Foo", "bar"))
        assertFalse(isSafeCustomHeader("X(Foo)", "bar"))
        assertFalse(isSafeCustomHeader("", "bar"))
        assertFalse(isSafeCustomHeader("X\u00E9", "bar"))
        // Token sah berkarakter khusus tetap lolos.
        assertTrue(isSafeCustomHeader("X_A.B~1", "bar"))
    }

    @Test
    fun `nilai ber-kontrol selain tab - ditolak (issue 2673)`() {
        assertFalse(isSafeCustomHeader("X-A", "a\u0000b"))
        assertFalse(isSafeCustomHeader("X-A", "a\u001Fb"))
        assertFalse(isSafeCustomHeader("X-A", "a\u007Fb"))
        // Tab sah; obs-text non-ASCII ditolak platform header
        // walau sah RFC 9110 (issue #2963).
        assertTrue(isSafeCustomHeader("X-A", "a\tb"))
        assertFalse(isSafeCustomHeader("X-A", "caf\u00E9"))
    }

    @Test
    fun `nama ber-CR atau LF - ditolak`() {
        assertFalse(isSafeCustomHeader("X\r-A", "b"))
        assertFalse(isSafeCustomHeader("X\n-A", "b"))
    }
}
