package com.tasirin.httpdownloadmanager.remote

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ServerLogTest {

    @Test
    fun `buffer dibatasi - baris terlama dibuang`() {
        val log = ServerLog(maxLines = 3)
        log.append("satu")
        log.append("dua")
        log.append("tiga")
        log.append("empat")
        val lines = log.snapshot().lines()
        assertEquals(3, lines.size)
        assertEquals("dua", lines[0].substringAfter(' '))
        assertEquals("empat", lines[2].substringAfter(' '))
    }

    @Test
    fun `baris panjang dipotong dengan ellipsis`() {
        val log = ServerLog(maxLineLength = 10)
        log.append("12345678901234567890")
        val line = log.snapshot().lines().single()
        assertTrue(line.endsWith("…"))
        // timestamp HH:mm:ss.SSS = 12 karakter + spasi
        assertEquals(12 + 1 + 10 + 1, line.length)
    }

    @Test
    fun `snapshot memakai format timestamp`() {
        val log = ServerLog()
        log.append("halo")
        val line = log.snapshot().lines().single()
        assertTrue(Regex("^\\d{2}:\\d{2}:\\d{2}\\.\\d{3} halo$").matches(line))
    }

    @Test
    fun `clear mengosongkan buffer`() {
        val log = ServerLog()
        log.append("halo")
        log.clear()
        assertEquals("", log.snapshot())
    }

    @Test
    fun `request rutin polling dan thumb - tidak dicatat`() {
        listOf(
            "/api/snapshot", "/api/events", "/api/pin_enabled",
            "/api/thumb"
        ).forEach { uri ->
            assertTrue(shouldSkipRequestLog("GET", 200, uri))
            assertFalse(shouldSkipRequestLog("GET", 500, uri))
        }
    }

    @Test
    fun `akses file dan media sukses - dicatat sebagai jejak`() {
        // Issue #1594: dulu GET 200 ke /api/fs, /api/media, /api/gallery
        // dibuang semua — penjelajahan dengan PIN bocor tak berjejak.
        // Ketiganya user-paced (bukan polling mesin), jadi dicatat.
        listOf(
            "/api/media", "/api/fs",
            "/api/gallery?page=0&type=video"
        ).forEach { uri ->
            assertFalse(shouldSkipRequestLog("GET", 200, uri))
            assertFalse(shouldSkipRequestLog("GET", 500, uri))
        }
    }

    @Test
    fun `aksi penting dan request gagal - tetap dicatat`() {
        assertFalse(shouldSkipRequestLog("POST", 200, "/api/action"))
        assertFalse(shouldSkipRequestLog("GET", 404, "/api/media"))
        assertFalse(shouldSkipRequestLog("GET", 200, "/api/downloads"))
    }

    @Test
    fun `chunk upload tengah dilewati - tonggak awal akhir tetap dicatat`() {
        // Issue #1454; nilai harapan dibuktikan port Python 1:1
        // (audit-dm-r15/port-1454.py).
        assertTrue(shouldSkipRequestLog("POST", 200, "/api/upload", 500, 1024))
        assertFalse(shouldSkipRequestLog("POST", 200, "/api/upload", 0, 1024))
        assertFalse(shouldSkipRequestLog("POST", 200, "/api/upload", 1023, 1024))
        assertFalse(shouldSkipRequestLog("POST", 500, "/api/upload", 500, 1024))
        // Single-shot (tanpa parameter chunk) tetap tercatat utuh.
        assertFalse(shouldSkipRequestLog("POST", 200, "/api/upload"))
        assertFalse(shouldSkipRequestLog("POST", 200, "/api/upload", 1, 2))
    }
}
