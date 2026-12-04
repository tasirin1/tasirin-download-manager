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
}
