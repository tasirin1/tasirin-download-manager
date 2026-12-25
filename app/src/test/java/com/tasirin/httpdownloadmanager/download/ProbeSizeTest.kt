package com.tasirin.httpdownloadmanager.download

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ProbeSizeTest {

    @Test
    fun `206 total numerik dari Content-Range (issue 2665)`() {
        assertEquals(1048576L, probeFallbackSizeBytes(206, "bytes 0-0/1048576", 1L))
        assertEquals(42L, probeFallbackSizeBytes(206, "bytes 0-0/ 42 ", 1L))
    }

    @Test
    fun `206 total bintang atau rusak tak jatuh ke Content-Length 1 (issue 2665)`() {
        assertEquals(-1L, probeFallbackSizeBytes(206, "bytes 0-0/*", 1L))
        assertEquals(-1L, probeFallbackSizeBytes(206, null, 1L))
        assertEquals(-1L, probeFallbackSizeBytes(206, "bytes 0-0/0", 1L))
        assertEquals(-1L, probeFallbackSizeBytes(206, "bytes 0-0/abc", 1L))
    }

    @Test
    fun `200 memakai Content-Length penuh (issue 2665)`() {
        assertEquals(1048576L, probeFallbackSizeBytes(200, null, 1048576L))
        assertEquals(500L, probeFallbackSizeBytes(200, "bytes 0-0/*", 500L))
        assertEquals(-1L, probeFallbackSizeBytes(200, null, -1L))
        assertEquals(-1L, probeFallbackSizeBytes(200, null, 0L))
    }

    @Test
    fun `kegagalan HEAD jatuh ke fallback GET kecuali penolakan definitif (issue 2865)`() {
        assertTrue(probeHeadFailureFallsBack("timeout"))
        assertTrue(probeHeadFailureFallsBack("Connection reset"))
        assertTrue(probeHeadFailureFallsBack(null))
        // Penolakan yang sama persis untuk GET tak diulang.
        assertFalse(
            probeHeadFailureFallsBack("Host resolves to loopback — refusing to connect")
        )
        assertFalse(
            probeHeadFailureFallsBack(
                "Basic auth requires HTTPS — refusing credentials over plain http"
            )
        )
    }
}
