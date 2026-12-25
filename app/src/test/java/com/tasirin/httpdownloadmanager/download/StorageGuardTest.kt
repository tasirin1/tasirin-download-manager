package com.tasirin.httpdownloadmanager.download

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Penjaga ruang berjalan jalur adaptif (issue #1624). */
class StorageGuardTest {

    // MIN_FREE_BYTES = 2 MB (companion DownloadEngine).
    private val minFree = 2L * 1024 * 1024

    @Test
    fun `ruang di bawah cadangan - berhenti`() {
        assertTrue(isStorageAlmostFull(0, minFree))
        assertTrue(isStorageAlmostFull(minFree - 1, minFree))
    }

    @Test
    fun `ruang tepat di cadangan - lanjut`() {
        // Batasnya `<`, bukan `<=`: sama seperti runSingle/segmen —
        // berhenti begitu MENYENTUH cadangan, bukan di bawahnya.
        assertFalse(isStorageAlmostFull(minFree, minFree))
        assertFalse(isStorageAlmostFull(minFree + 1, minFree))
    }

    @Test
    fun `ruang lega - lanjut`() {
        assertFalse(isStorageAlmostFull(512L * 1024 * 1024, minFree))
    }

    @Test
    fun `plafon byte single-stream dari snapshot ruang (issue 2666)`() {
        // Longgar: plafon = ruang - cadangan, overrun klaim berhenti di sana.
        assertEquals(10_000_000L - minFree, singleStreamByteCap(10_000_000L, 1_000_000L, minFree))
        // Sempit tetapi klaim muat: plafon pas klaim, tak menggagalkan unduhan sah.
        assertEquals(1_000_000L, singleStreamByteCap(1_500_000L, 1_000_000L, minFree))
        // Chunked tanpa klaim: plafon ruang-cadangan (0 bila di bawah cadangan).
        assertEquals(10_000_000L - minFree, singleStreamByteCap(10_000_000L, 0L, minFree))
        assertEquals(0L, singleStreamByteCap(500_000L, 0L, minFree))
        // Snapshot tak terbaca: tanpa plafon, penjaga berkala yang menilai.
        assertNull(singleStreamByteCap(null, 1_000_000L, minFree))
    }

    @Test
    fun `baca ruang gagal - lewati cek, jangan vonis palsu`() {
        // Kegagalan StatFs sesaat tak boleh terbaca ruang 0 (issue #810).
        assertFalse(isStorageAlmostFull(null, minFree))
    }
}
