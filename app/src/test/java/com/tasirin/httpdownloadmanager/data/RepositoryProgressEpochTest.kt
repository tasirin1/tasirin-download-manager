package com.tasirin.httpdownloadmanager.data

import com.tasirin.httpdownloadmanager.SourceLocator
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Epoch progres vs tulis basi (issue #1857): job progres yang
 *  dijadwalkan sebelum clearResumeState membawa epoch lama dan
 *  tulisnya wajib ditolak, supaya blob progres basi tidak
 *  membangkitkan lagi total/byte lama lewat overlayProgress. */
class RepositoryProgressEpochTest {

    @Test
    fun `epoch sama - tulis segar diterima`() {
        assertTrue(isProgressWriteFresh(writeEpoch = 3, currentEpoch = 3))
        assertTrue(isProgressWriteFresh(writeEpoch = 0, currentEpoch = 0))
    }

    @Test
    fun `epoch lama sesudah pembatalan - tulis basi ditolak`() {
        // clearResumeState menaikkan epoch 3 -> 4; job lama (epoch 3)
        // yang baru jalan sesudahnya membawa daftar item pra-pembatalan.
        assertFalse(isProgressWriteFresh(writeEpoch = 3, currentEpoch = 4))
    }

    @Test
    fun `epoch baru sesudah pembatalan - tulis segar diterima`() {
        assertTrue(isProgressWriteFresh(writeEpoch = 4, currentEpoch = 4))
    }

    @Test
    fun `epoch masa depan - ditolak`() {
        assertFalse(isProgressWriteFresh(writeEpoch = 5, currentEpoch = 4))
    }

    @Test
    fun `commit progres gagal tidak menaikkan versi (issue 2547)`() {
        assertTrue(progressVersionAfterSave(3, commitOk = true) == 4L)
        assertTrue(progressVersionAfterSave(3, commitOk = false) == 3L)
    }

    @Test
    fun `utang penghapusan invalidate memaksa hapus blob dan lewati overlay`() {
        assertTrue(shouldClearProgressBlob(3, 3, invalidationPending = false))
        assertTrue(shouldClearProgressBlob(5, 3, invalidationPending = true))
        assertFalse(shouldClearProgressBlob(5, 3, invalidationPending = false))
        assertTrue(shouldOverlayStoredProgress(invalidationPending = false))
        assertFalse(shouldOverlayStoredProgress(invalidationPending = true))
    }
    @Test
    fun `reprepare tak menyalin progressVersion terkini (issue 2699)`() {
        val rel = "src/main/java/com/tasirin/httpdownloadmanager/data/DownloadRepository.kt"
        val src = SourceLocator.findSource(rel)!!.readText()
        assertFalse(src.contains("prepared.progressVersion = fresh.progressVersion"))
        // Versi lama 2 vs progres baru 3: blob tak boleh dihapus.
        assertFalse(shouldClearProgressBlob(3, 2, invalidationPending = false))
    }

    @Test
    fun `utang penghapusan lunas hanya bila blob dan penanda persisten terhapus`() {
        // Issue #2894: penanda dicatat di disk sebelum blob dihapus;
        // salah satu gagal = pending bertahan lintas restart.
        assertTrue(progressInvalidationSettled(clearOk = true, flagCleared = true))
        assertFalse(progressInvalidationSettled(clearOk = true, flagCleared = false))
        assertFalse(progressInvalidationSettled(clearOk = false, flagCleared = true))
        assertFalse(progressInvalidationSettled(clearOk = false, flagCleared = false))
        val rel = "src/main/java/com/tasirin/httpdownloadmanager/data/DownloadRepository.kt"
        val src = SourceLocator.findSource(rel)!!.readText()
        assertTrue(src.contains("KEY_PROGRESS_INVALIDATED"))
        assertTrue(src.contains("putBoolean(KEY_PROGRESS_INVALIDATED, true)"))
    }

    @Test
    fun `penanda utang tak dihapus bila penghapusan blob gagal (issue 2939)`() {
        // Blob gagal: clearFlag tak boleh jalan sama sekali, penanda
        // justru dicatat ulang agar utang bertahan lintas proses.
        val calls = mutableListOf<String>()
        assertFalse(
            settleProgressInvalidation(
                clearBlobs = { calls += "clear"; false },
                clearFlag = { calls += "clearFlag"; true },
                persistFlag = { calls += "persist"; true }
            )
        )
        assertTrue(calls == listOf("clear", "persist"))
        // Blob berhasil, penanda gagal dihapus: tetap pending.
        calls.clear()
        assertFalse(
            settleProgressInvalidation(
                clearBlobs = { calls += "clear"; true },
                clearFlag = { calls += "clearFlag"; false },
                persistFlag = { calls += "persist"; true }
            )
        )
        assertTrue(calls == listOf("clear", "clearFlag"))
        // Keduanya berhasil: lunas, tanpa pencatatan ulang.
        calls.clear()
        assertTrue(
            settleProgressInvalidation(
                clearBlobs = { calls += "clear"; true },
                clearFlag = { calls += "clearFlag"; true },
                persistFlag = { calls += "persist"; true }
            )
        )
        assertTrue(calls == listOf("clear", "clearFlag"))
    }

    @Test
    fun `flag utang bertipe korup dan marker berkas dinilai pending (issue 3006)`() {
        // Ekspektasi dibuktikan port Python 1:1
        // (port-util-maraton9.py).
        assertTrue(readProgressInvalidationFlag { true })
        assertFalse(readProgressInvalidationFlag { false })
        assertTrue(
            readProgressInvalidationFlag {
                throw ClassCastException("tipe salah")
            }
        )
        assertTrue(progressDebtPending(flag = false, markerExists = true))
        assertTrue(progressDebtPending(flag = true, markerExists = false))
        assertFalse(progressDebtPending(flag = false, markerExists = false))
        val rel = "src/main/java/com/tasirin/httpdownloadmanager/data/DownloadRepository.kt"
        val src = SourceLocator.findSource(rel)!!.readText()
        assertTrue(src.contains("progress_invalidated.marker"))
        assertTrue(src.contains("progressDebtMarker.writeText"))
    }

    @Test
    fun `marker utang basi tak menghapus blob progres segar (issue 3051)`() {
        // Ekspektasi dibuktikan port Python 1:1
        // (audit-dm-20261227-2/port-download-maraton10.py).
        assertTrue(progressDebtAppliesToBlob("gen-a", "gen-a"))
        assertFalse(progressDebtAppliesToBlob("gen-a", "gen-b"))
        assertFalse(progressDebtAppliesToBlob("", "gen-b"))
        assertFalse(progressDebtAppliesToBlob(null, "gen-b"))
        assertTrue(progressDebtAppliesToBlob("gen-a", null))
        assertTrue(progressDebtAppliesToBlob("", null))
        // Wiring: blob segar bergenerasi token baru, marker berisi
        // generasi blob yang dituduhnya.
        val rel = "src/main/java/com/tasirin/httpdownloadmanager/data/DownloadRepository.kt"
        val src = SourceLocator.findSource(rel)!!.readText()
        assertTrue(src.contains("UUID.randomUUID().toString()"))
        assertTrue(src.contains("refreshProgressDebtPending()"))
    }
}
