package com.tasirin.httpdownloadmanager.download

import java.net.HttpCookie
import org.junit.Assert.assertEquals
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

    @Test
    fun `kunci asal - domain dinormalisasi huruf kecil tanpa titik tepi`() {
        assertTrue(cookieOriginKey("sess", ".Example.COM") == cookieOriginKey("sess", "example.com"))
        assertFalse(cookieOriginKey("sess", "example.com") == cookieOriginKey("other", "example.com"))
        assertFalse(cookieOriginKey("sess", "example.com") == cookieOriginKey("sess", "victim.com"))
    }

    @Test
    fun `muat - blob baru ber-flag httpsSet dipulihkan apa adanya (issue 2082)`() {
        assertTrue(restoredCookieSetHttps(hasFlag = true, storedFlag = true))
        assertFalse(restoredCookieSetHttps(hasFlag = true, storedFlag = false))
    }

    @Test
    fun `muat - blob lama tanpa flag skema dianggap dipasang lewat https (issue 2082)`() {
        // Gagal-tertutup: tanpa kunci "httpsSet", cookie lama tak boleh
        // turun ke http sesudah restart.
        assertTrue(restoredCookieSetHttps(hasFlag = false, storedFlag = false))
        assertTrue(restoredCookieSetHttps(hasFlag = false, storedFlag = true))
    }

    @Test
    fun `muat - cookie blob lama tanpa flag tidak turun ke http tapi tetap terkirim lewat https (issue 2082)`() {
        // Peta gerbang hasil pemulihan blob lama (tanpa flag -> https).
        val httpsSet = mapOf(
            cookieOriginKey("sess", "example.com") to
                restoredCookieSetHttps(hasFlag = false, storedFlag = false)
        )
        val c = HttpCookie("sess", "abc")
        c.domain = "example.com"
        c.path = "/"
        c.maxAge = 3600
        assertEquals("", jarCookieHeaderFor(listOf(c), "example.com", "http", "/", httpsSet))
        assertEquals("sess=abc", jarCookieHeaderFor(listOf(c), "example.com", "https", "/", httpsSet))
    }

    @Test
    fun `muat - entri tanpa asal dibuang walau domain bukan akhiran publik (issue 2026)`() {
        // Racun pra-1956 ber-Domain registrable tak bisa dibedakan dari
        // cookie sah tanpa asal — gagal-tertutup.
        assertFalse(isStoredCookieOriginAcceptable(origin = null, domain = "victim.com"))
        assertFalse(isStoredCookieOriginAcceptable(origin = "", domain = "victim.com"))
        assertFalse(isStoredCookieOriginAcceptable(origin = "   ", domain = "example.com"))
    }

    @Test
    fun `muat - entri ber-asal divonis kebijakan scope yang sama seperti put (issue 2026)`() {
        // Sah: asal sama dengan domain, atau domain suffix asal.
        assertTrue(isStoredCookieOriginAcceptable(origin = "example.com", domain = "example.com"))
        assertTrue(isStoredCookieOriginAcceptable(origin = "www.example.com", domain = "example.com"))
        // Racun: domain bukan suffix asal.
        assertFalse(isStoredCookieOriginAcceptable(origin = "evil.example", domain = "victim.com"))
        // Racun: domain suffix asal tetapi akhiran publik.
        assertFalse(isStoredCookieOriginAcceptable(origin = "tenant.co.uk", domain = "co.uk"))
        // Asal dinormalisasi seperti kunci (huruf besar / titik akhir).
        assertTrue(isStoredCookieOriginAcceptable(origin = "WWW.Example.COM.", domain = "example.com"))
    }
}
