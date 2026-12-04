package com.tasirin.httpdownloadmanager.download

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BasicAuthAllowedTest {

    @Test
    fun `https selalu boleh`() {
        assertTrue(isBasicAuthAllowed("https://example.com/file.zip"))
        assertTrue(isBasicAuthAllowed("https://nas.local:8443/f.zip"))
        assertTrue(isBasicAuthAllowed("HTTPS://EXAMPLE.COM/f.zip"))
    }

    @Test
    fun `http publik dan lan ditolak`() {
        // Issue #1604: Basic Auth Base64 = plaintext di jaringan.
        assertFalse(isBasicAuthAllowed("http://example.com/file.zip"))
        assertFalse(isBasicAuthAllowed("http://nas.local/file.zip"))
        assertFalse(isBasicAuthAllowed("http://192.168.1.1/file.zip"))
        assertFalse(isBasicAuthAllowed("http://10.0.0.5:8080/f.zip"))
    }

    @Test
    fun `http loopback boleh - trafik tak keluar perangkat`() {
        assertTrue(isBasicAuthAllowed("http://localhost/file.zip"))
        assertTrue(isBasicAuthAllowed("http://localhost:8080/f.zip"))
        assertTrue(isBasicAuthAllowed("http://127.0.0.1/file.zip"))
        assertTrue(isBasicAuthAllowed("http://127.0.0.5/file.zip"))
        assertTrue(isBasicAuthAllowed("http://[::1]/file.zip"))
        assertTrue(isBasicAuthAllowed("http://[::1]:8080/f.zip"))
    }

    @Test
    fun `loopback palsu dan skema lain ditolak`() {
        assertFalse(isBasicAuthAllowed("http://localhost.evil.com/f.zip"))
        assertFalse(isBasicAuthAllowed("http://127.0.0.1.evil.com/f.zip"))
        assertFalse(isBasicAuthAllowed("http://evil.com/?x=localhost"))
        assertFalse(isBasicAuthAllowed("ftp://example.com/f.zip"))
        assertFalse(isBasicAuthAllowed(""))
    }
}
