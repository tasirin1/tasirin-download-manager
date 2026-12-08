package com.tasirin.httpdownloadmanager.download

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Cookie sesi tidak dipersist (issue #1855). */
class CookieSessionTest {

    @Test
    fun `simpan - hanya cookie ber-TTL yang dipersist`() {
        assertTrue(shouldPersistCookie(maxAge = 3600))
        assertTrue(shouldPersistCookie(maxAge = 1))
        assertFalse(shouldPersistCookie(maxAge = 0))
        assertFalse(shouldPersistCookie(maxAge = -1))
    }

    @Test
    fun `muat - entri blob lama bermaxAge nonpositif adalah cookie sesi`() {
        assertTrue(isStoredSessionCookie(hasMaxAge = true, storedMaxAge = -1))
        assertTrue(isStoredSessionCookie(hasMaxAge = true, storedMaxAge = 0))
        assertFalse(isStoredSessionCookie(hasMaxAge = true, storedMaxAge = 3600))
    }

    @Test
    fun `muat - entri format lama tanpa kunci maxAge bukan cookie sesi`() {
        assertFalse(isStoredSessionCookie(hasMaxAge = false, storedMaxAge = -1))
        assertFalse(isStoredSessionCookie(hasMaxAge = false, storedMaxAge = 0))
    }
}
