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
    fun `pause dan cancel berefek samping sesudah vonis segar (issue 2675)`() {
        // Penjaga struktural urutan: vonis status segar (updateItem/
        // updateTransformed) wajib mendahului jobs.cancel +
        // disconnectActive, agar aksi yang kalah balapan melawan
        // finalisasi tak memasang bendera cancelledConns bocor.
        val rel = "src/main/java/com/tasirin/httpdownloadmanager/download/DownloadEngine.kt"
        val src = SourceLocator.findSource(rel)?.readText()
        assertTrue("DownloadEngine.kt tidak ditemukan", src != null)
        val body = src!!
        val pauseAt = body.indexOf("fun pause(id: String): Boolean")
        assertTrue(pauseAt >= 0)
        val pauseVerdict = body.indexOf("val paused = updateItem(id)", pauseAt)
        val pauseReject = body.indexOf(
            "if (paused?.state != DownloadState.PAUSED) return false", pauseAt
        )
        val pauseDisconnect = body.indexOf("disconnectActive(id)", pauseAt)
        assertTrue(pauseVerdict > pauseAt && pauseReject > pauseVerdict)
        assertTrue("efek samping pause harus sesudah vonis", pauseDisconnect > pauseReject)

        val cancelAt = body.indexOf("private fun cancelLocked(id: String): Boolean")
        assertTrue(cancelAt >= 0)
        val cancelVerdict = body.indexOf("var removedTarget", cancelAt)
        val cancelReject = body.indexOf(
            "if (removedTarget == null) return false", cancelAt
        )
        val cancelDisconnect = body.indexOf("disconnectActive(id)", cancelAt)
        assertTrue(cancelVerdict > cancelAt && cancelReject > cancelVerdict)
        assertTrue("efek samping cancel harus sesudah vonis", cancelDisconnect > cancelReject)

        val pauseAllAt = body.indexOf("private fun doPauseAll(")
        assertTrue(pauseAllAt >= 0)
        val pauseAllVerdict = body.indexOf("val pausedItems", pauseAllAt)
        val pauseAllDisconnect = body.indexOf("disconnectActive(item.id)", pauseAllAt)
        assertTrue(pauseAllVerdict > pauseAllAt)
        assertTrue(
            "efek samping pauseAll harus sesudah vonis",
            pauseAllDisconnect > pauseAllVerdict
        )
    }

    @Test
    fun `resume dan token retry berefek samping sesudah vonis segar (issue 2735)`() {
        val rel = "src/main/java/com/tasirin/httpdownloadmanager/download/DownloadEngine.kt"
        val src = SourceLocator.findSource(rel)?.readText()
        assertTrue("DownloadEngine.kt tidak ditemukan", src != null)
        val body = src!!
        // resume per-item: pembersihan token sesudah vonis PENDING.
        val resumeAt = body.indexOf("fun resume(id: String): Boolean")
        val resumeVerdict = body.indexOf("val verdict = updateItem(id)", resumeAt)
        val resumeCleanup = body.indexOf("pendingRetryTokens.remove(id)", resumeAt)
        assertTrue(resumeAt >= 0 && resumeVerdict > resumeAt)
        assertTrue("pembersihan resume harus sesudah vonis", resumeCleanup > resumeVerdict)
        // Batch resume/retry/auto-paused: hanya id bertransisi
        // yang dibersihkan, sesudah updateTransformed.
        for (fn in listOf("private fun doResumeAll()", "private fun doRetryFailed()",
            "private fun doResumeAutoPaused()")) {
            val at = body.indexOf(fn)
            assertTrue(fn, at >= 0)
            val transform = body.indexOf("updateTransformed", at)
            val cleanup = body.indexOf("transitioned.forEach", at)
            assertTrue(fn, transform > at && cleanup > transform)
        }
        // Token retry handleFailure hanya bila transisi mendarat.
        val failureAt = body.indexOf("private fun handleFailureInner")
        val tokenGuard = body.indexOf("retried?.state != DownloadState.PENDING", failureAt)
        val tokenRegister = body.indexOf("pendingRetryTokens[id] = token", tokenGuard)
        assertTrue(failureAt >= 0 && tokenGuard > failureAt)
        assertTrue("registrasi token harus sesudah vonis", tokenRegister > tokenGuard)
        // Token jeda mirror juga di dalam monitor transisinya
        // (issue #2802): vonis switched mendahului registrasi dan
        // tak ada registrasi telanjang sesudah keluar monitor.
        val mirrorAt = body.indexOf("val mirrorToken = synchronized(this)", failureAt)
        val mirrorGuard = body.indexOf("switched?.state != DownloadState.PENDING", failureAt)
        val mirrorRegister = body.indexOf("pendingRetryTokens[id] = token", mirrorAt)
        assertTrue(mirrorAt > failureAt && mirrorGuard > mirrorAt)
        assertTrue("registrasi token mirror harus sesudah vonis", mirrorRegister > mirrorGuard)
        assertTrue(
            "registrasi token mirror di luar monitor harus hilang",
            !body.contains("pendingRetryTokens[id] = mirrorToken")
        )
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
        val lock = src!!.indexOf("val mirrorToken = synchronized(this) {")
        assertTrue("blok atomik mirror hilang", lock >= 0)
        val delete = src.indexOf("fileSaver.deletePartialFiles(item)", lock)
        val token = src.indexOf("pendingRetryTokens[id] = token", lock)
        assertTrue("hapus partial harus di dalam blok atomik", delete > lock)
        assertTrue("token didaftarkan di dalam blok atomik", token > delete)
        assertTrue(src.contains("if (mirrorToken == null) return"))
    }

    @Test
    fun `job unwind memblokir attempt kedua - selesai membuka (issue 2857)`() {
        // Dibatalkan tetapi belum completed = masih unwind seksi
        // blocking; attempt kedua harus menunggu.
        assertTrue(launchBlockedByExistingJob(hasJob = true, jobCompleted = false))
        assertFalse(launchBlockedByExistingJob(hasJob = true, jobCompleted = true))
        assertFalse(launchBlockedByExistingJob(hasJob = false, jobCompleted = false))
    }

    @Test
    fun `attempt nama sama yang unwind memblokir id baru (issue 2857)`() {
        val attempts = listOf(
            Triple("old", "film.mp4", false),
            Triple("x", "lain.mp4", false)
        )
        assertTrue(hasBlockingSameNameAttempt(attempts, "new", "film.mp4"))
        assertFalse(
            hasBlockingSameNameAttempt(
                listOf(Triple("old", "film.mp4", true)), "new", "film.mp4"
            )
        )
        // Attempt sendiri tidak memblokir dirinya.
        assertFalse(hasBlockingSameNameAttempt(attempts, "old", "film.mp4"))
    }

    @Test
    fun `semua nama satu attempt memblokir id baru (issue 2929)`() {
        // Satu attempt yang mengklaim nama baru di tengah jalan
        // terdaftar dengan nama awal DAN nama klaimnya (diratakan
        // launchItem dari himpunan per id): keduanya memblokir
        // attempt id baru selagi job lama belum completed.
        val attempts = listOf(
            Triple("old", "awal.mp4", false),
            Triple("old", "klaim.mp4", false)
        )
        assertTrue(hasBlockingSameNameAttempt(attempts, "new", "awal.mp4"))
        assertTrue(hasBlockingSameNameAttempt(attempts, "new", "klaim.mp4"))
        assertFalse(hasBlockingSameNameAttempt(attempts, "new", "lain.mp4"))
        // Beda kapital saja ikut memblokir (issue #2930).
        assertTrue(hasBlockingSameNameAttempt(attempts, "new", "KLAIM.MP4"))
    }

    @Test
    fun `scrap finalisasi partial nama mengikuti toggle cancel (issue 3049)`() {
        // Ekspektasi dibuktikan port Python 1:1
        // (audit-dm-20261227-2/port-download-maraton10.py).
        assertFalse(shouldDeleteFinalizeScrap(false, namePartial = true))
        assertTrue(shouldDeleteFinalizeScrap(true, namePartial = true))
        assertTrue(shouldDeleteFinalizeScrap(false, namePartial = false))
        assertTrue(shouldDeleteFinalizeScrap(true, namePartial = false))
    }

    @Test
    fun `resumeInterrupted - DOWNLOADING ber-job aktif tidak disentuh (issue 3050)`() {
        // Ekspektasi dibuktikan port Python 1:1
        // (audit-dm-20261227-2/port-download-maraton10.py).
        assertFalse(isResumeInterruptedTarget(DownloadState.DOWNLOADING, true))
        assertTrue(isResumeInterruptedTarget(DownloadState.DOWNLOADING, false))
        assertTrue(isResumeInterruptedTarget(DownloadState.PAUSED, true))
        assertTrue(isResumeInterruptedTarget(DownloadState.PENDING, false))
        assertFalse(isResumeInterruptedTarget(DownloadState.COMPLETED, false))
        assertFalse(isResumeInterruptedTarget(DownloadState.FAILED, false))
    }
}
