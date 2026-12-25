package com.tasirin.httpdownloadmanager.download

import com.tasirin.httpdownloadmanager.SourceLocator
import com.tasirin.httpdownloadmanager.data.DownloadState
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PauseResumeStateTest {

    @Test
    fun `pausable - hanya antrean aktif`() {
        assertTrue(isPausableState(DownloadState.DOWNLOADING))
        assertTrue(isPausableState(DownloadState.PENDING))
        // Issue #1616: finalisasi yang mendarat di antara find() dan
        // updateItem tak boleh ditimpa PAUSED.
        assertFalse(isPausableState(DownloadState.COMPLETED))
        assertFalse(isPausableState(DownloadState.PAUSED))
        assertFalse(isPausableState(DownloadState.FAILED))
        assertFalse(isPausableState(DownloadState.CANCELLED))
    }

    @Test
    fun `resumable - PAUSED FAILED CANCELLED dan zombie tanpa job`() {
        assertTrue(isResumableState(DownloadState.PAUSED, false))
        assertTrue(isResumableState(DownloadState.FAILED, false))
        assertTrue(isResumableState(DownloadState.CANCELLED, false))
        // Zombie DOWNLOADING (proses mati saat aktif, tanpa job berjalan).
        assertTrue(isResumableState(DownloadState.DOWNLOADING, false))
        // DOWNLOADING dengan job aktif sudah berjalan — bukan resume.
        assertFalse(isResumableState(DownloadState.DOWNLOADING, true))
        // Issue #1616: COMPLETED tak pernah boleh dipaksa PENDING lagi.
        assertFalse(isResumableState(DownloadState.COMPLETED, false))
        assertFalse(isResumableState(DownloadState.COMPLETED, true))
        assertFalse(isResumableState(DownloadState.PENDING, false))
    }

    @Test
    fun `failureOverwritable - hanya antrean aktif`() {
        // Nilai harapan dibuktikan port Python 1:1
        // (audit-dm-20261205-2/port-1769.py).
        assertTrue(isFailureOverwritableState(DownloadState.DOWNLOADING))
        assertTrue(isFailureOverwritableState(DownloadState.PENDING))
        // Issue #1769: pause/cancel/finalisasi yang menang balapan
        // melawan handleFailure tak boleh ditimpa PENDING/FAILED.
        assertFalse(isFailureOverwritableState(DownloadState.PAUSED))
        assertFalse(isFailureOverwritableState(DownloadState.COMPLETED))
        assertFalse(isFailureOverwritableState(DownloadState.FAILED))
        assertFalse(isFailureOverwritableState(DownloadState.CANCELLED))
    }

    @Test
    fun `progressTick - hanya DOWNLOADING (issue #2343)`() {
        assertTrue(isProgressTickState(DownloadState.DOWNLOADING))
        assertFalse(isProgressTickState(DownloadState.PAUSED))
        assertFalse(isProgressTickState(DownloadState.FAILED))
        assertFalse(isProgressTickState(DownloadState.PENDING))
        assertFalse(isProgressTickState(DownloadState.COMPLETED))
        assertFalse(isProgressTickState(DownloadState.CANCELLED))
    }

    @Test
    fun `cancellable - semua kecuali COMPLETED`() {
        assertTrue(isCancellableState(DownloadState.DOWNLOADING))
        assertTrue(isCancellableState(DownloadState.PENDING))
        assertTrue(isCancellableState(DownloadState.PAUSED))
        assertTrue(isCancellableState(DownloadState.FAILED))
        assertTrue(isCancellableState(DownloadState.CANCELLED))
        // Issue #1616: cancel atas COMPLETED (dari snapshot basi) tak
        // boleh menghapus berkas yang baru selesai diterbitkan.
        assertFalse(isCancellableState(DownloadState.COMPLETED))
    }

    @Test
    fun `runSingle melacak koneksi sebelum menyelaraskan partial (issue 2450)`() {
        // Penjaga struktural: trackOpenedConnection wajib mendahului
        // prepareResumeOffset di runSingle agar pause/cancel di jendela
        // sesudah koneksi dibuka menemukan soketnya di disconnectActive.
        val rel = "src/main/java/com/tasirin/httpdownloadmanager/download/DownloadEngine.kt"
        val src = SourceLocator.findSource(rel)?.readText()
        assertTrue("DownloadEngine.kt tidak ditemukan", src != null)
        val runSingle = src!!.indexOf("private suspend fun runSingle(")
        assertTrue(runSingle >= 0)
        val track = src.indexOf("trackOpenedConnection(item.id, conn)", runSingle)
        val prepare = src.indexOf("prepareResumeOffset(item, saver)", runSingle)
        assertTrue("trackOpenedConnection hilang dari runSingle", track > runSingle)
        assertTrue("pelacakan harus sebelum prepareResumeOffset", prepare > track)
    }

    @Test
    fun `monitor pendahulu hanya hidup lagi sesudah FAILED terminal (issue 2453)`() {
        assertTrue(shouldRevivePredecessorMonitor(DownloadState.FAILED))
        // Pause/cancel yang memenangkan balapan: penerus masih ada.
        assertFalse(shouldRevivePredecessorMonitor(DownloadState.PAUSED))
        assertFalse(shouldRevivePredecessorMonitor(DownloadState.CANCELLED))
        assertFalse(shouldRevivePredecessorMonitor(DownloadState.PENDING))
        assertFalse(shouldRevivePredecessorMonitor(DownloadState.DOWNLOADING))
        assertFalse(shouldRevivePredecessorMonitor(DownloadState.COMPLETED))
        assertFalse(shouldRevivePredecessorMonitor(null))
    }

    @Test
    fun `pindah mirror atomik terhadap pause (issue 2505)`() {
        // Cek status + hapus partial + pindah mirror wajib dalam satu
        // monitor engine (kunci updateItem pause/cancel): pause yang
        // menyela di antaranya dulu menghapus partial sedangkan
        // pindah mirror ditolak.
        val rel = "src/main/java/com/tasirin/httpdownloadmanager/download/DownloadEngine.kt"
        val src = SourceLocator.findSource(rel)?.readText()
        assertTrue("DownloadEngine.kt tidak ditemukan", src != null)
        val lock = src!!.indexOf("val mirrorSwitched = synchronized(this) {")
        assertTrue("blok atomik mirror hilang", lock >= 0)
        val delete = src.indexOf("fileSaver.partialFiles(item)", lock)
        val token = src.indexOf("val mirrorToken", lock)
        assertTrue("hapus partial harus di dalam blok atomik", delete > lock)
        assertTrue("token hanya sesudah blok atomik", token > delete)
        assertTrue(src.contains("if (!mirrorSwitched) return"))
    }
}
