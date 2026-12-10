package com.tasirin.httpdownloadmanager.download

import com.tasirin.httpdownloadmanager.data.DownloadItem
import com.tasirin.httpdownloadmanager.data.DownloadState
import org.junit.Assert.assertEquals
import org.junit.Test

/** Plafon riwayat antrean (issue #2204). */
class HistoryCapTest {

    private fun item(
        id: String,
        state: DownloadState,
        addedAt: Long = 1000,
        finishedAt: Long = 0,
        monitor: Boolean = false
    ) = DownloadItem(
        id = id,
        url = "https://example.com/$id",
        fileName = id,
        state = state,
        bytesDownloaded = 0,
        totalBytes = 0,
        addedAt = addedAt,
        finishedAt = finishedAt,
        monitor = monitor
    )

    @Test
    fun `plafon riwayat 200 sejajar cap antrean aktif`() {
        assertEquals(200, MAX_HISTORY_ITEMS)
        assertEquals(MAX_ACTIVE_QUEUE_ITEMS, MAX_HISTORY_ITEMS)
    }

    @Test
    fun `riwayat di bawah plafon dibiarkan utuh`() {
        val items = listOf(
            item("a", DownloadState.COMPLETED, finishedAt = 10),
            item("b", DownloadState.PENDING),
            item("c", DownloadState.FAILED, addedAt = 20)
        )
        assertEquals(items, pruneHistory(items, maxHistory = 3))
    }

    @Test
    fun `riwayat di atas plafon hanya yang terbaru dipertahankan, urutan dijaga`() {
        // Urutan blob adalah urutan pengguna (issue #1060): yang
        // dipertahankan tetap dalam urutan daftar asal, bukan
        // terurut ulang menurut waktu.
        val items = listOf(
            item("tua1", DownloadState.COMPLETED, finishedAt = 10),
            item("tua2", DownloadState.FAILED, addedAt = 20),
            item("baru1", DownloadState.COMPLETED, finishedAt = 30),
            item("baru2", DownloadState.CANCELLED, addedAt = 40),
            item("aktif", DownloadState.DOWNLOADING)
        )
        val pruned = pruneHistory(items, maxHistory = 2)
        assertEquals(listOf("baru1", "baru2", "aktif"), pruned.map { it.id })
    }

    @Test
    fun `item aktif dan termonitor tak pernah dipangkas dan tak dihitung`() {
        // Memangkas item termonitor mematikan monitor diam-diam,
        // jadi keduanya lolos di luar hitungan plafon.
        val items = listOf(
            item("m1", DownloadState.COMPLETED, finishedAt = 5, monitor = true),
            item("m2", DownloadState.COMPLETED, finishedAt = 6, monitor = true),
            item("tua", DownloadState.COMPLETED, finishedAt = 10),
            item("baru", DownloadState.COMPLETED, finishedAt = 30),
            item("aktif", DownloadState.PAUSED)
        )
        val pruned = pruneHistory(items, maxHistory = 1)
        assertEquals(listOf("m1", "m2", "baru", "aktif"), pruned.map { it.id })
    }

    @Test
    fun `finishedAt nol jatuh ke addedAt`() {
        // FAILED/CANCELLED tak selalu mengisi finishedAt — tanpa
        // fallback ini semuanya berumur 0 dan yang dipangkas
        // ditentukan urutan sortir yang tak stabil.
        val items = listOf(
            item("gagal-lama", DownloadState.FAILED, addedAt = 10),
            item("gagal-baru", DownloadState.FAILED, addedAt = 50),
            item("selesai", DownloadState.COMPLETED, finishedAt = 30)
        )
        val pruned = pruneHistory(items, maxHistory = 2)
        assertEquals(listOf("gagal-baru", "selesai"), pruned.map { it.id })
    }
}
