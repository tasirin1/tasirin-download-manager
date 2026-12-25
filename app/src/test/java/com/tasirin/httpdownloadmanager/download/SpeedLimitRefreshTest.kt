package com.tasirin.httpdownloadmanager.download

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SpeedLimitRefreshTest {

    @Test
    fun `tanpa limit per-item - ikuti limit global`() {
        // Issue #1622: limit global 0 -> 512 saat unduhan berjalan —
        // throttle (0, null) harus diikat ulang ke (512, limiter baru).
        assertEquals(512, refreshedGlobalThrottle(0, 512))
        // Global dimatikan: throttle mode-global dilepas ke full-speed.
        assertEquals(0, refreshedGlobalThrottle(0, 0))
    }

    @Test
    fun `limit per-item menang - tak disentuh`() {
        assertNull(refreshedGlobalThrottle(500, 512))
        assertNull(refreshedGlobalThrottle(500, 0))
        assertNull(refreshedGlobalThrottle(1, 2048))
    }

    @Test
    fun `limit dimatikan di tengah jalan - tanpa tidur, bukan bagi nol (issue 2451)`() {
        assertEquals(0L, throttleDelayMs(10_000_000, 0, 1000, limitKbps = 0))
        assertEquals(0L, throttleDelayMs(10_000_000, 0, 1000, limitKbps = -1))
    }

    @Test
    fun `tidur throttle - kelebihan byte ditagih penuh tanpa cap (issue 2499)`() {
        // 100 KiB/dtk, 1 dtk berlalu, sudah 200 KiB: tunggu 1000 ms.
        assertEquals(1000L, throttleDelayMs(200L * 1024, 0, 1000, limitKbps = 100))
        assertEquals(0L, throttleDelayMs(50L * 1024, 0, 1000, limitKbps = 100))
        // Utang besar tak lagi dicap 2 detik.
        assertEquals(9_765_625L, throttleDelayMs(10_000_000, 0, 0, limitKbps = 1))
        // Burst 8 segmen x 64 KiB pada limit minimum 128: utang 4
        // detik; sesudah irisan tidur 2 detik sisanya 2 detik, lalu lunas.
        assertEquals(4000L, throttleDelayMs(512L * 1024, 0, 0, limitKbps = 128))
        assertEquals(2000L, throttleDelayMs(512L * 1024, 0, 2000, limitKbps = 128))
        assertEquals(0L, throttleDelayMs(512L * 1024, 0, 4000, limitKbps = 128))
    }
}
