package com.tasirin.httpdownloadmanager.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DownloadItemTest {

    private fun item(bytesDownloaded: Long, totalBytes: Long) = DownloadItem(
        id = "1",
        url = "https://example.com/file.bin",
        fileName = "file.bin",
        state = DownloadState.DOWNLOADING,
        bytesDownloaded = bytesDownloaded,
        totalBytes = totalBytes
    )

    @Test
    fun `progressPercent - perhitungan normal`() {
        assertEquals(50, item(bytesDownloaded = 500, totalBytes = 1000).progressPercent)
        assertEquals(0, item(bytesDownloaded = 0, totalBytes = 1000).progressPercent)
        assertEquals(100, item(bytesDownloaded = 1000, totalBytes = 1000).progressPercent)
    }

    @Test
    fun `progressPercent - dijepit 0-100 saat server under-report total`() {
        assertEquals(100, item(bytesDownloaded = 1200, totalBytes = 1000).progressPercent)
        assertEquals(100, item(bytesDownloaded = 500, totalBytes = 1000)
            .copy(progressPercentOverride = 150).progressPercent)
    }

    @Test
    fun `progressPercent - ukuran tidak diketahui tidak crash`() {
        assertEquals(0, item(bytesDownloaded = 500, totalBytes = 0).progressPercent)
    }

    @Test
    fun `progressPercentOverride - unduhan termux memakai persen estimasi bukan total palsu`() {
        val mux = item(bytesDownloaded = 1_000_000, totalBytes = 0).copy(progressPercentOverride = 56)
        // Bar & persen memakai override, totalBytes 0 (tanpa denominator palsu).
        assertEquals(56, mux.progressPercent)
        assertEquals(0, mux.totalBytes)
    }

    @Test
    fun `progressPercentOverride - default -1 fallback ke perhitungan total`() {
        assertEquals(50, item(bytesDownloaded = 500, totalBytes = 1000).progressPercent)
        val mux = item(bytesDownloaded = 500, totalBytes = 0).copy(progressPercentOverride = -1)
        assertEquals(0, mux.progressPercent)
    }

    @Test
    fun `nilai default tidak mengubah perilaku`() {
        val item = item(bytesDownloaded = 0, totalBytes = 0)
        assertEquals(DownloadState.DOWNLOADING, item.state)
        assertNull(item.error)
        assertEquals(false, item.nameIsCustom)
        assertEquals(0, item.priority)
        assertEquals(0, item.speedLimitKbps)
    }

    // ── Tambahan: edge-case progress ────────────────────────────────


    @Test
    fun `progressPercent - COMPLETED selalu 100 walau ukuran server berlebih`() {
        // CDN (mis. Instagram) kadang melaporkan Content-Length lebih besar
        // dari byte yang diterima; item selesai harus tampil 100%, bukan 90-95%:
        val done = item(bytesDownloaded = 4_838_427, totalBytes = 5_332_192)
            .copy(state = DownloadState.COMPLETED)
        assertEquals(100, done.progressPercent)
        assertEquals(100, item(bytesDownloaded = 0, totalBytes = 0)
            .copy(state = DownloadState.COMPLETED).progressPercent)
        assertEquals(100, item(bytesDownloaded = 1500, totalBytes = 1000)
            .copy(state = DownloadState.COMPLETED).progressPercent)
    }

    @Test
    fun `progressPercent - overshoot dijepit 100`() {
        // bytesDownloaded > totalBytes (server under-report) dijepit ke 100
        assertEquals(100, item(bytesDownloaded = 1500, totalBytes = 1000).progressPercent)
    }

    @Test
    fun `progressPercentOverride - menang atas totalBytes`() {
        val overridden = item(bytesDownloaded = 500, totalBytes = 1000).copy(progressPercentOverride = 75)
        assertEquals(75, overridden.progressPercent)
    }

    @Test
    fun `aggregateDownloadProgress - hanya total diketahui yang dihitung`() {
        val known = item(bytesDownloaded = 500, totalBytes = 1000)
        val unknown = item(bytesDownloaded = 900, totalBytes = 0)
        assertEquals(50, aggregateDownloadProgress(listOf(known, unknown)))
        assertNull(aggregateDownloadProgress(listOf(unknown)))
        assertNull(aggregateDownloadProgress(emptyList()))
    }

    @Test
    fun `aggregateDownloadProgress - byte dijepit ke total per item`() {
        val over = item(bytesDownloaded = 5000, totalBytes = 1000)
        assertEquals(100, aggregateDownloadProgress(listOf(over)))
        // Total ekstrem tak meluap (issue #2784).
        val hugeA = item(
            bytesDownloaded = Long.MAX_VALUE / 2, totalBytes = Long.MAX_VALUE
        )
        val hugeB = item(
            bytesDownloaded = Long.MAX_VALUE / 2, totalBytes = Long.MAX_VALUE
        )
        assertEquals(49, aggregateDownloadProgress(listOf(hugeA, hugeB)))
        val hugeDone = item(
            bytesDownloaded = Long.MAX_VALUE, totalBytes = Long.MAX_VALUE
        )
        assertEquals(100, aggregateDownloadProgress(listOf(hugeDone, hugeDone)))
    }

    @Test
    fun `fileProgressByName - nama ganda tidak dipetakan (progres tak tertukar)`() {
        val a = item(bytesDownloaded = 200, totalBytes = 1000).copy(fileName = "video.mp4")
        val b = item(bytesDownloaded = 800, totalBytes = 1000).copy(fileName = "video.mp4")
        // #1647: dulu maxOf -> 80 (unduhan 20% tampil 80% karena
        // kembarannya). Kini nama bertabrakan tak masuk peta — sel
        // parsial tampil tanpa persen, bukan angka tebak-tebakan.
        assertNull(fileProgressByName(listOf(a, b))["video.mp4"])
        // Satu-satunya yang aktif (yang lain selesai) tetap dipetakan.
        val done = b.copy(state = DownloadState.COMPLETED)
        assertEquals(20, fileProgressByName(listOf(a, done))["video.mp4"])
        // Nama tunggal tetap dipetakan seperti dulu.
        assertEquals(80, fileProgressByName(listOf(b))["video.mp4"])
    }

    @Test
    fun `displayFieldsChanged - rename bertabrakan hash tetap tertangkap`() {
        // Ekspektasi port Python 1:1 port-2885.py (8 kasus OK,
        // issue #2885): hashCode "Aa" == "BB" == 2112, jadi
        // signature hash lama buta terhadap rename ini.
        val base = item(bytesDownloaded = 1000, totalBytes = 1000)
            .copy(state = DownloadState.COMPLETED, fileName = "Aa")
        assertTrue(displayFieldsChanged(listOf(base), listOf(base.copy(fileName = "BB"))))
        assertTrue(!displayFieldsChanged(listOf(base), listOf(base.copy())))
        assertTrue(displayFieldsChanged(listOf(base), listOf(base.copy(error = "BB"))))
        assertTrue(
            displayFieldsChanged(
                listOf(base),
                listOf(base.copy(speedBps = Int.MAX_VALUE.toLong()))
            )
        )
        assertTrue(displayFieldsChanged(listOf(base), emptyList()))
        assertTrue(
            displayFieldsChanged(
                listOf(base), listOf(base.copy(publishedToFallback = true))
            )
        )
        assertTrue(
            displayFieldsChanged(
                listOf(base), listOf(base.copy(speedLimitKbps = 64))
            )
        )
        assertTrue(!displayFieldsChanged(emptyList(), emptyList()))
    }

    @Test
    fun `progressPercentOverride - zero pakai totalBytes`() {
        // override=0 aktif (>=0), returns 0 (bukan 50 dari totalBytes)
        val overridden = item(bytesDownloaded = 500, totalBytes = 1000).copy(progressPercentOverride = 0)
        assertEquals(0, overridden.progressPercent)
    }
}
