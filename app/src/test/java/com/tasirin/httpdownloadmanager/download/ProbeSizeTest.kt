package com.tasirin.httpdownloadmanager.download

import org.junit.Assert.assertEquals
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
}
