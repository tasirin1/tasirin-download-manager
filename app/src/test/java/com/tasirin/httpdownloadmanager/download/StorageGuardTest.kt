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
    fun `anggaran adaptif bersama menolak jumlah kedua sisi (issue 2667)`() {
        // 600+600 pada ruang 1000: sisi kedua ditolak klaim temp
        // maupun tujuan, walau masing-masing lolos sendirian.
        val temp = AdaptiveSharedBudget(1000L, 1000L, 2L)
        assertTrue(temp.claimNewBytes(600L))
        assertFalse(temp.claimNewBytes(600L))
        val dest = AdaptiveSharedBudget(1000L, 1000L, 2L)
        assertTrue(dest.claimTotal(600L))
        assertFalse(dest.claimTotal(600L))
        // Pas muat sesudah cadangan: kedua sisi lolos.
        val pas = AdaptiveSharedBudget(1002L, 1002L, 2L)
        assertTrue(pas.claimNewBytes(500L) && pas.claimNewBytes(500L))
        assertTrue(pas.claimTotal(500L) && pas.claimTotal(500L))
        // Klaim tak dikenal tak menolak.
        val nol = AdaptiveSharedBudget(0L, 0L, 2L)
        assertTrue(nol.claimNewBytes(0L) && nol.claimTotal(-1L))
    }

    @Test
    fun `klaim mux adaptif berbagi anggaran temp (issue 2730)`() {
        // Contoh audit: bebas 1000, cadangan 2, total gabungan 600.
        // Byte baru lolos, salinan mux ketiga harus ditolak di muka.
        val budget = AdaptiveSharedBudget(1000L, 1000L, 2L)
        assertTrue(budget.claimNewBytes(600L))
        assertFalse(budget.claimMuxBytes(600L))
        // Resume penuh: byte baru 0, mux 600 muat di bebas segar.
        val resume = AdaptiveSharedBudget(1000L, 1000L, 2L)
        assertTrue(resume.claimNewBytes(0L) && resume.claimMuxBytes(600L))
        // Pas muat: 499 + 499 = 998 = plafon.
        val pas = AdaptiveSharedBudget(1000L, 1000L, 2L)
        assertTrue(pas.claimNewBytes(499L) && pas.claimMuxBytes(499L))
        // Cek segar pra-remux (chunked tanpa klaim muka).
        assertTrue(muxOutputFitsTemp(1000L, 998L, 2L))
        assertFalse(muxOutputFitsTemp(1000L, 999L, 2L))
        assertFalse(muxOutputFitsTemp(1L, 1L, 2L))
        assertTrue(muxOutputFitsTemp(1000L, 0L, 2L))
    }

    @Test
    fun `tulis adaptif gabungan dibatasi plafon bersama (issue 2667)`() {
        val budget = AdaptiveSharedBudget(1000L, 1000L, 2L)
        assertTrue(budget.tryWrite(600L))
        assertFalse(budget.tryWrite(600L))
        assertTrue(budget.tryWrite(398L))
        assertFalse(budget.tryWrite(1L))
    }

    @Test
    fun `penjaga ruang agregat menilai tiap ambang gabungan (issue 2736)`() {
        var checks = 0
        val guard = AggregateSpaceGuard(minFreeBytes = 2L, thresholdBytes = 4L)
        // Lima penulis paralel 1 byte: cek segar tepat pada
        // agregat ke-4, bukan per penulis.
        repeat(5) {
            assertFalse(guard.noteWritten("vol", 1L) { checks++; 100L })
        }
        assertEquals(1, checks)
        // Ruang di bawah cadangan: berhenti pada ambang berikut
        // (sisa penghitung 1 dari putaran pertama).
        val verdicts = (1..4).map { guard.noteWritten("vol", 1L) { 1L } }
        assertEquals(listOf(false, false, true, false), verdicts)
        // Volume lain berpenghitung sendiri; baca gagal tak memvonis.
        val other = AggregateSpaceGuard(minFreeBytes = 2L, thresholdBytes = 4L)
        assertFalse(other.noteWritten("a", 3L) { 0L })
        assertFalse(other.noteWritten("b", 3L) { 0L })
        assertFalse(other.noteWritten("a", 1L) { null })
    }

    @Test
    fun `kunci ember agregat per volume bukan per direktori (issue 2799)`() {
        // Nilai harapan dibuktikan port Python 1:1
        // (audit-dm-20261225-6/port-2799.py). Lima folder internal
        // berbeda = satu ember yang sama.
        for (dir in listOf(
            "/storage/emulated/0/Download", "/storage/emulated/0/Movies/Action",
            "/data/user/0/com.tasirin.app/files/downloads", "/sdcard/Download",
            "/storage/self/primary/Download",
            "/mnt/runtime/default/emulated/0/Download"
        )) {
            assertEquals(dir, "internal", aggregateVolumeKey(dir))
        }
        // Volume sekunder sama lewat pandangan path mana pun.
        assertEquals("storage:6ec3-c749", aggregateVolumeKey("/storage/6EC3-C749/Download"))
        assertEquals("storage:6ec3-c749", aggregateVolumeKey("/storage/6EC3-C749/Movies"))
        assertEquals("storage:6ec3-c749", aggregateVolumeKey("/mnt/media_rw/6EC3-C749/Download"))
        assertEquals(
            "storage:6ec3-c749",
            aggregateVolumeKey("/mnt/runtime/default/6EC3-C749/Download")
        )
        // Volume lain ember lain; path tak dikenal per dua segmen.
        assertEquals("storage:abcd-1234", aggregateVolumeKey("/storage/ABCD-1234/Download"))
        assertEquals("path:/custom/folder", aggregateVolumeKey("/custom/folder/sub"))
        assertEquals("", aggregateVolumeKey(""))
        assertEquals("", aggregateVolumeKey("/"))
        // Pandangan /mnt/user (issue #2860): volume yang sama dengan
        // pandangan /storage-nya, bukan ember sendiri.
        assertEquals("internal", aggregateVolumeKey("/mnt/user/0/emulated/0/Download"))
        assertEquals(
            "storage:6ec3-c749",
            aggregateVolumeKey("/mnt/user/0/6EC3-C749/Download")
        )
    }

    @Test
    fun `ember tujuan publish sebelum salinan berjalan (issue 2860)`() {
        assertEquals(
            listOf("internal"),
            publishAggregateBuckets("m:Download", "", null)
        )
        assertEquals(
            listOf("storage:6ec3-c749"),
            publishAggregateBuckets("f:/storage/6EC3-C749/DL", "", null)
        )
        assertEquals(
            listOf("internal"),
            publishAggregateBuckets("", "download", "/storage/6EC3-C749/DL")
        )
        // Kaskade bawaan: kandidat folder teks + internal.
        assertEquals(
            listOf("storage:6ec3-c749", "internal"),
            publishAggregateBuckets("", "", "/storage/6EC3-C749/DL")
        )
        assertEquals(
            listOf("internal"),
            publishAggregateBuckets("", "", null)
        )
    }

    @Test
    fun `baca ruang gagal - lewati cek, jangan vonis palsu`() {
        // Kegagalan StatFs sesaat tak boleh terbaca ruang 0 (issue #810).
        assertFalse(isStorageAlmostFull(null, minFree))
    }

    @Test
    fun `restart chunked dinilai ruang tujuan sebelum partial dipotong (issue 3045)`() {
        // Ekspektasi dibuktikan port Python 1:1
        // (audit-dm-20261227-2/port-download-maraton10.py);
        // cadangan disederhanakan 200.
        assertTrue(restartChunkedBlocked(100, 5000, 200, sameVolume = false))
        assertFalse(restartChunkedBlocked(100, 5000, 200, sameVolume = true))
        assertTrue(restartChunkedBlocked(100, 50, 200, sameVolume = true))
        assertFalse(restartChunkedBlocked(200, 0, 200, sameVolume = false))
        assertTrue(restartChunkedBlocked(199, 0, 200, sameVolume = false))
        assertFalse(restartChunkedBlocked(null, 5000, 200, sameVolume = false))
    }
}
