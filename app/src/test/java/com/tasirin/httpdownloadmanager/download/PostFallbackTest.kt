package com.tasirin.httpdownloadmanager.download

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

class PostFallbackTest {

    @Test
    fun `pra-body - DNS dan connect`() {
        assertTrue(isPreBodyFailure(UnknownHostException("cdn.example.com")))
        assertTrue(isPreBodyFailure(ConnectException("Connection refused")))
        assertTrue(isPreBodyFailure(IOException("Unable to resolve host \"x\": No address associated with hostname")))
        assertTrue(isPreBodyFailure(IOException("connect timed out")))
        assertTrue(isPreBodyFailure(IOException("failed to connect to /1.2.3.4 (port 443)")))
    }

    @Test
    fun `tengah-aliran - body mungkin sudah terkirim`() {
        // Read timeout (okio "timeout" telanjang), reset, broken pipe:
        // body bisa sudah terkirim sebagian — bukan pra-body.
        assertFalse(isPreBodyFailure(SocketTimeoutException("Read timed out")))
        assertFalse(isPreBodyFailure(SocketTimeoutException("timeout")))
        assertFalse(isPreBodyFailure(IOException("connection reset")))
        assertFalse(isPreBodyFailure(IOException("broken pipe")))
        assertFalse(isPreBodyFailure(IOException("Basic auth requires HTTPS — refusing credentials over plain http")))
    }

    @Test
    fun `fallback POST - hanya pra-body dan body belum terkirim`() {
        val dns = UnknownHostException("cdn.example.com")
        val readTimeout = SocketTimeoutException("Read timed out")
        // DNS sebelum body: fallback boleh (anchor bisa menyelamatkan).
        assertTrue(isAnchorFallbackAllowed("POST", false, dns))
        // Body sudah terkirim (hop POST selesai) lalu hop berikut gagal
        // connect: fallback DILARANG — aksi sudah dieksekusi sekali.
        assertFalse(isAnchorFallbackAllowed("POST", true, dns))
        // Galat tengah-aliran walau body belum selesai ditulis: DILARANG.
        assertFalse(isAnchorFallbackAllowed("POST", false, readTimeout))
        // GET idempotent: fallback selalu boleh, apa pun galatnya.
        assertTrue(isAnchorFallbackAllowed("GET", false, readTimeout))
        assertTrue(isAnchorFallbackAllowed("GET", true, readTimeout))
        assertTrue(isAnchorFallbackAllowed("GET", false, dns))
    }
}
