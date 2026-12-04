package com.tasirin.httpdownloadmanager.remote

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HttpBodyTest {
    @Test
    fun `chunked body detected case-insensitively`() {
        assertTrue(isChunkedBody(mapOf("transfer-encoding" to "chunked")))
        assertTrue(isChunkedBody(mapOf("Transfer-Encoding" to "Chunked")))
        assertTrue(isChunkedBody(mapOf("transfer-encoding" to "gzip, chunked")))
        assertFalse(isChunkedBody(mapOf("transfer-encoding" to "identity")))
        assertFalse(isChunkedBody(mapOf("content-length" to "100")))
        assertFalse(isChunkedBody(emptyMap()))
    }

    @Test
    fun `content-length plus chunked ditolak sebagai smuggling`() {
        // Issue #1583: kombinasi ambigu — drainBody menolaknya, readForm
        // harus menolak juga di kedua cabangnya (multipart + urlencoded).
        assertTrue(isSmugglingLength(100, mapOf("transfer-encoding" to "chunked")))
        assertTrue(isSmugglingLength(1, mapOf("Transfer-Encoding" to "gzip, chunked")))
        assertFalse(isSmugglingLength(100, emptyMap()))
        assertFalse(isSmugglingLength(100, mapOf("transfer-encoding" to "identity")))
        // Nol/negatif bukan ranah predikat ini (ditangani
        // isUnsafeMultipartLength di jalur multipart).
        assertFalse(isSmugglingLength(0, mapOf("transfer-encoding" to "chunked")))
        assertFalse(isSmugglingLength(-5, mapOf("transfer-encoding" to "chunked")))
    }

    @Test
    fun `unsafe multipart ditolak sebelum parseBody`() {
        // Negatif = invalid; nol + chunked = tmp tanpa batas sampai EOF.
        assertTrue(isUnsafeMultipartLength(-5, emptyMap()))
        assertTrue(isUnsafeMultipartLength(0, mapOf("transfer-encoding" to "chunked")))
        // Nol non-chunked (form kosong) dan panjang valid tetap diproses.
        assertFalse(isUnsafeMultipartLength(0, emptyMap()))
        assertFalse(isUnsafeMultipartLength(0, mapOf("content-length" to "0")))
        assertFalse(isUnsafeMultipartLength(100, emptyMap()))
    }
}
