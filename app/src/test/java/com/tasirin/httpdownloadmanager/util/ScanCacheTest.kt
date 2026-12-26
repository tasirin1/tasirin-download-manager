package com.tasirin.httpdownloadmanager.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ScanCacheTest {

    private val ttl = 15_000L

    @Test
    fun `scan tuntas - cache terpakai untuk limit berapa pun dalam TTL`() {
        // Galeri kecil: 77 item, total 77 — scan sebelumnya tuntas.
        assertTrue(MediaLibrary.scanCacheUsable(1_000, ttl, 77, 77, 200))
        assertTrue(MediaLibrary.scanCacheUsable(1_000, ttl, 77, 77, 3_000))
    }

    @Test
    fun `scan memuat cukup entry - cache terpakai`() {
        assertTrue(MediaLibrary.scanCacheUsable(1_000, ttl, 3_000, 5_000, 3_000))
        assertTrue(MediaLibrary.scanCacheUsable(1_000, ttl, 200, 5_000, 200))
    }

    @Test
    fun `cache kedaluwarsa - tidak terpakai`() {
        assertFalse(MediaLibrary.scanCacheUsable(15_000, ttl, 77, 77, 200))
        assertFalse(MediaLibrary.scanCacheUsable(20_000, ttl, 3_000, 5_000, 3_000))
    }

    @Test
    fun `scan terpotong dan belum cukup - tidak terpakai`() {
        // Scan lama terpotong (100 dari 5000) dan limit minta lebih banyak.
        assertFalse(MediaLibrary.scanCacheUsable(1_000, ttl, 100, 5_000, 3_000))
    }

    @Test
    fun `TTL scan - semua hasil 30 detik, fallback tak lagi panjang`() {
        // Issue #1400: hasil "kosong karena gagal" tidak boleh di-cache
        // 10 menit seperti fallback bersih. Issue #1648: TTL panjang
        // fallback bersih juga dihapus — sumber fallback (walk filesystem,
        // folder SAF/teks) tak diawasi ContentObserver, jadi 10 menit
        // menyembunyikan perubahan aplikasi lain selama itu.
        assertEquals(30_000L, MediaLibrary.scanTtlMs(usedFallback = true, hadError = false))
        assertEquals(30_000L, MediaLibrary.scanTtlMs(usedFallback = true, hadError = true))
        assertEquals(30_000L, MediaLibrary.scanTtlMs(usedFallback = false, hadError = false))
        assertEquals(30_000L, MediaLibrary.scanTtlMs(usedFallback = false, hadError = true))
    }

    @Test
    fun `entry media store basi - tidak ditampilkan`() {
        assertFalse(MediaLibrary.isMediaEntryReadable("/sdcard/gone.mp4", "u:stale", { false }))
        assertTrue(MediaLibrary.isMediaEntryReadable("/sdcard/live.mp4", "u:live", { true }))
        assertTrue(MediaLibrary.isMediaEntryReadable(null, "content://media/external/video/media/1", { false }))
        assertFalse(MediaLibrary.isMediaEntryReadable(null, "u:saf-only", { false }))
        assertFalse(MediaLibrary.isMediaEntryReadable(null, null, { true }))
    }

    @Test
    fun `penunggu scan berdeadline tidak menggantung selamanya`() {
        // Issue #2897, ekspektasi port Python 1:1.
        assertEquals(60_000L, MediaLibrary.SCAN_WAIT_TIMEOUT_MS)
        assertEquals(60_000L, MediaLibrary.scanWaitRemainingMs(60_000L, 0L))
        assertEquals(0L, MediaLibrary.scanWaitRemainingMs(60_000L, 60_000L))
        assertTrue(MediaLibrary.scanWaitRemainingMs(60_000L, 61_000L) < 0L)
        // Issue #2935 (port2935.py): deadline bersama dijangkar
        // ke awal scan pemilik -- penunggu telat tak membayar
        // 60 detik penuh lagi selama scan yang sama macet.
        assertEquals(
            10_000L, MediaLibrary.scanWaitRemainingForOwnerMs(0L, 50_000L)
        )
        assertEquals(
            0L, MediaLibrary.scanWaitRemainingForOwnerMs(0L, 60_000L)
        )
        assertTrue(
            MediaLibrary.scanWaitRemainingForOwnerMs(0L, 300_000L) < 0L
        )
        assertEquals(
            50_000L,
            MediaLibrary.scanWaitRemainingForOwnerMs(300_000L, 310_000L)
        )
    }

    @Test
    fun `debounce observer menjadwalkan invalidasi ekor`() {
        // Issue #2916: di dalam jendela = sisa + 1, lewat = sekarang.
        assertEquals(0L, MediaLibrary.observerDebounceDelayMs(20_001L, 10_000L))
        assertEquals(5_001L, MediaLibrary.observerDebounceDelayMs(15_000L, 10_000L))
        assertEquals(1L, MediaLibrary.observerDebounceDelayMs(20_000L, 10_000L))
        // Issue #2959 (port2959.py): perubahan pertama sesudah
        // boot (sentinel belum-pernah) invalidasi sekarang.
        assertEquals(0L, MediaLibrary.observerDebounceDelayMs(5_000L, -1L))
        assertEquals(0L, MediaLibrary.observerDebounceDelayMs(0L, -1L))
    }
}
