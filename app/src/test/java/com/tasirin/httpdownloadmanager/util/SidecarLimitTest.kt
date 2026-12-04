package com.tasirin.httpdownloadmanager.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.nio.file.Files

class SidecarLimitTest {

    @Test
    fun `isSidecarWithinLimit - batas 8192 inklusif, di atasnya ditolak`() {
        assertTrue(isSidecarWithinLimit(0))
        assertTrue(isSidecarWithinLimit(64)) // token SHA-256
        assertTrue(isSidecarWithinLimit(SIDECAR_MAX_BYTES))
        assertFalse(isSidecarWithinLimit(SIDECAR_MAX_BYTES + 1))
        assertFalse(isSidecarWithinLimit(1_000_000))
    }

    @Test
    fun `readBoundedBytes - kecil utuh, tepat batas utuh, lewat batas null, jumbo tak dibaca penuh`() {
        val tmp = Files.createTempDirectory("boundedread").toFile()
        try {
            val kecil = File(tmp, "kecil").apply { writeText("abc123") }
            assertEquals("abc123", readBoundedBytes(kecil, 8192)?.toString(Charsets.UTF_8))
            val tepat = File(tmp, "tepat").apply { writeBytes(ByteArray(8192) { 'x'.code.toByte() }) }
            assertEquals(8192, readBoundedBytes(tepat, 8192)?.size)
            val lewat = File(tmp, "lewat").apply { writeBytes(ByteArray(8193) { 'y'.code.toByte() }) }
            assertNull(readBoundedBytes(lewat, 8192))
            // Jumbo (1 MB) tetap null tanpa membaca seluruhnya:
            // kembalian null membuktikan pembacaan berhenti di 8193 byte.
            val jumbo = File(tmp, "jumbo").apply { writeBytes(ByteArray(1_000_000) { 'z'.code.toByte() }) }
            assertNull(readBoundedBytes(jumbo, 8192))
            // Berkas hilang: melempar (pemanggil menelan via runCatching).
            try {
                readBoundedBytes(File(tmp, "tak-ada"), 8192)
                fail("berkas hilang harus melempar")
            } catch (e: java.io.IOException) {
                // Diharapkan.
            }
        } finally {
            runCatching { tmp.deleteRecursively() }
        }
    }
}
