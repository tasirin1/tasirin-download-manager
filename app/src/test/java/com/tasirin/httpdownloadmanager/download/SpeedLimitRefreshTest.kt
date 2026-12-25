package com.tasirin.httpdownloadmanager.download

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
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

    @Test
    fun `limit dipasang di tengah jalan - byte lama tak ditagih retroaktif (issue 2856)`() {
        // 100 MB terunduh tanpa limit, lalu limit per-item 100 KB/s
        // dipasang: panggilan pertama sesudahnya tanpa utang, byte
        // sesudahnya ditagih normal dari basis baru.
        val throttle = SpeedThrottle(0, null)
        assertEquals(0L, throttle.delayFor(100_000_000L, 10_000L))
        throttle.updateLimit(100, null)
        assertEquals(0L, throttle.delayFor(100_000_000L, 10_000L))
        assertEquals(1000L, throttle.delayFor(100_000_000L + 200L * 1024, 11_000L))
    }

    @Test
    fun `update limit sama tak memaafkan utang - yang berubah me-rebase (issue 2856)`() {
        val throttle = SpeedThrottle(100, null)
        throttle.reset(0L, 0L)
        assertEquals(1000L, throttle.delayFor(200L * 1024, 1000L))
        throttle.updateLimit(100, null)
        assertEquals(1000L, throttle.delayFor(200L * 1024, 1000L))
        throttle.updateLimit(50, null)
        assertEquals(0L, throttle.delayFor(200L * 1024, 1000L))
    }

    @Test
    fun `limit global dinyalakan di tengah jalan - delta hanya byte baru (issue 2856)`() {
        val limiter = GlobalRateLimiter(100)
        val throttle = SpeedThrottle(0, null)
        assertEquals(0L, throttle.delayFor(100_000_000L, 5000L))
        throttle.updateLimit(100, limiter)
        // Seluruh 100 MB lama tidak masuk limiter global.
        assertEquals(0L, throttle.delayFor(100_000_000L, 5000L))
        assertEquals(0L, limiter.waitFor(0L))
    }

    @Test
    fun `setLimit global menurunkan batas - window lama tak ditagih ulang (issue 2856)`() {
        val limiter = GlobalRateLimiter(100_000)
        assertTrue(limiter.waitFor(10_000_000L) in 0L..100L)
        limiter.setLimit(100)
        assertEquals(0L, limiter.waitFor(0L))
        // Byte baru tetap ditagih pada batas baru: 200 KiB pada
        // 100 KiB/dtk = tunggu sekitar 2 detik.
        val delay = limiter.waitFor(200L * 1024)
        assertTrue(delay in 1500L..2000L)
    }
}
