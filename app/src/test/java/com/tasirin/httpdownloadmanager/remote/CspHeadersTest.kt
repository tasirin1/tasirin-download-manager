package com.tasirin.httpdownloadmanager.remote

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Issue #1864: header CSP berlaku untuk semua respons HTML — halaman
 *  remote ("/"), halaman login, dan redirect login/logout ber-body
 *  HTML — bukan hanya "/". */
class CspHeadersTest {

    @Test
    fun `csp berlaku untuk semua varian mime html`() {
        assertTrue(cspAppliesTo("text/html"))
        assertTrue(cspAppliesTo("text/html; charset=utf-8"))
    }

    @Test
    fun `csp tidak berlaku untuk json teks sse dan media`() {
        assertFalse(cspAppliesTo("application/json; charset=utf-8"))
        assertFalse(cspAppliesTo("text/plain; charset=utf-8"))
        assertFalse(cspAppliesTo("text/event-stream"))
        assertFalse(cspAppliesTo("video/mp4"))
        assertFalse(cspAppliesTo("image/svg+xml"))
        assertFalse(cspAppliesTo("application/xhtml+xml"))
        assertFalse(cspAppliesTo(""))
    }
}
