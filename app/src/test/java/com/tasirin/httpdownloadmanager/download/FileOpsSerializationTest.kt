package com.tasirin.httpdownloadmanager.download

import com.tasirin.httpdownloadmanager.SourceLocator
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Penjaga struktural serialisasi operasi berkas (issue #2456):
 * rename/move/remove/clearCompleted wajib berbagi fileOpsLock yang sama agar operasi
 * bersamaan atas item yang sama tak meninggalkan berkas yatim atau
 * catatan nama/path dari operasi yang kalah.
 */
class FileOpsSerializationTest {

    @Test
    fun `rename move remove berbagi fileOpsLock (issue 2456)`() {
        val rel = "src/main/java/com/tasirin/httpdownloadmanager/download/DownloadEngine.kt"
        val src = SourceLocator.findSource(rel)?.readText()
        assertTrue("DownloadEngine.kt tidak ditemukan", src != null)
        val body = src!!
        assertTrue(body.contains("private val fileOpsLock = Any()"))
        assertTrue(
            body.contains(
                "fun remove(id: String): Boolean = synchronized(fileOpsLock) { removeLocked(id) }"
            )
        )
        assertTrue(body.contains("synchronized(fileOpsLock) { renameLocked(id, newName) }"))
        assertTrue(
            body.contains("synchronized(fileOpsLock) { moveLocked(id, destTreeUri) }")
        )
        // Badan aslinya kini privat di balik pembungkus terkunci.
        assertTrue(body.contains("private fun removeLocked(id: String): Boolean"))
        assertTrue(body.contains("private fun renameLocked(id: String, newName: String): Boolean"))
        assertTrue(body.contains("private fun moveLocked(id: String, destTreeUri: Uri): MoveOutcome"))
        // clearCompleted ikut kunci yang sama (issue #2503).
        assertTrue(
            body.contains("synchronized(fileOpsLock) { clearCompletedLocked() }")
        )
        assertTrue(body.contains("private fun clearCompletedLocked()"))
    }

    @Test
    fun `clear massal menunggu muatan awal (issue 2737)`() {
        val rel = "src/main/java/com/tasirin/httpdownloadmanager/download/DownloadEngine.kt"
        val src = SourceLocator.findSource(rel)?.readText()
        assertTrue("DownloadEngine.kt tidak ditemukan", src != null)
        val body = src!!
        assertTrue(body.contains("deferUntilLoaded(\"clearCompleted\") { clearCompleted() }"))
        assertTrue(body.contains("deferUntilLoaded(\"clearFailed\") { clearFailed() }"))
    }

    @Test
    fun `publish penerus dan pendahulu terparkir terserialisasi (issue 2564)`() {
        val rel = "src/main/java/com/tasirin/httpdownloadmanager/download/DownloadEngine.kt"
        val src = SourceLocator.findSource(rel)?.readText()
        assertTrue("DownloadEngine.kt tidak ditemukan", src != null)
        val body = src!!
        // Publish penerus monitor (backup pendahulu -> parkiran ->
        // tulis ke path pendahulu) wajib di bawah fileOpsLock yang
        // sama dengan rename/move/remove/clearCompleted; publish
        // item biasa tetap tanpa kunci.
        assertTrue(
            body.contains(
                "synchronized(fileOpsLock) { publishItemLocked(saver, partial, fileName, item) }"
            )
        )
        assertTrue(body.contains("private fun publishItemLocked("))
        // Jendela checksum/organize sesudah publishItem kembali:
        // rename/move menolak pendahulu terparkir, clearCompleted
        // melewatinya (berkas di path pendahulu milik penerus).
        assertTrue(body.contains("private fun isParkedPredecessor(id: String): Boolean"))
        assertTrue(body.contains("if (isParkedPredecessor(id)) return false"))
        assertTrue(
            body.contains("if (isParkedPredecessor(id)) return MoveOutcome.FAILED")
        )
        assertTrue(body.contains("it.id !in parkedPredecessorIds"))
        // Pelepasan parkiran (commit/rollback) atomik terhadap
        // operasi berkas pendahulu di kunci yang sama.
        assertTrue(
            body.contains(
                "synchronized(fileOpsLock) { commitReplacementLocked(successorId) }"
            )
        )
        assertTrue(
            body.contains(
                "synchronized(fileOpsLock) { rollbackReplacementLocked(successorId) }"
            )
        )
    }

    @Test
    fun `remove penerus sesudah commit penggantian ditolak sampai finalisasi tuntas (issue 2661)`() {
        val rel = "src/main/java/com/tasirin/httpdownloadmanager/download/DownloadEngine.kt"
        val src = SourceLocator.findSource(rel)?.readText()
        assertTrue("DownloadEngine.kt tidak ditemukan", src != null)
        val body = src!!
        // Penanda commit ada dan dipasang commitReplacement sebelum
        // cadangan pendahulu dibuang.
        assertTrue(body.contains("private val committedReplacements: MutableSet<String>"))
        val commitAt = body.indexOf("committedReplacements.add(successorId)")
        val backupAt = body.indexOf("pending.backup?.let { b -> runCatching { b.delete() } }")
        assertTrue(commitAt >= 0 && backupAt > commitAt)
        // remove menolak penerus berpenanda commit.
        assertTrue(body.contains("if (id in committedReplacements) {"))
        // Penanda dicabut sesudah penulisan COMPLETED di
        // completePublished dan di handleFailure (finalisasi gagal
        // sesudah commit tak boleh mengunci item selamanya).
        assertTrue(body.contains("committedReplacements.remove(item.id)"))
        assertTrue(body.contains("committedReplacements.remove(id)"))
    }

    @Test
    fun `penanda commit dicabut sesudah handleFailure selesai (issue 2731)`() {
        val rel = "src/main/java/com/tasirin/httpdownloadmanager/download/DownloadEngine.kt"
        val src = SourceLocator.findSource(rel)?.readText()
        assertTrue("DownloadEngine.kt tidak ditemukan", src != null)
        val body = src!!
        // Pembungkus handleFailure menjalankan badan di try dan
        // mencabut penanda di finally: tak ada pencabutan di awal
        // badan yang membuka jendela cancel/remove sebelum status
        // berubah.
        val wrapperAt = body.indexOf("private fun handleFailure(id: String, message: String?) {")
        val innerAt = body.indexOf("private fun handleFailureInner(id: String, message: String?) {")
        assertTrue(wrapperAt >= 0 && innerAt > wrapperAt)
        val wrapper = body.substring(wrapperAt, innerAt)
        assertTrue(wrapper.contains("handleFailureInner(id, message)"))
        assertTrue(wrapper.indexOf("finally") < wrapper.indexOf("committedReplacements.remove(id)"))
        val innerHead = body.substring(innerAt, innerAt + 600)
        assertTrue(!innerHead.contains("committedReplacements.remove(id)"))
    }

    @Test
    fun `cancel penerus sesudah commit penggantian ditolak (issue 2664)`() {
        val rel = "src/main/java/com/tasirin/httpdownloadmanager/download/DownloadEngine.kt"
        val src = SourceLocator.findSource(rel)?.readText()
        assertTrue("DownloadEngine.kt tidak ditemukan", src != null)
        val body = src!!
        // Cancel berbagi fileOpsLock dengan commit/remove dan
        // menolak penerus berpenanda commit sebelum efek samping.
        assertTrue(
            body.contains(
                "fun cancel(id: String): Boolean = synchronized(fileOpsLock) { cancelLocked(id) }"
            )
        )
        assertTrue(body.contains("private fun cancelLocked(id: String): Boolean"))
        val cancelAt = body.indexOf("private fun cancelLocked(id: String): Boolean")
        val guardAt = body.indexOf("if (id in committedReplacements) {", cancelAt)
        val sideEffectAt = body.indexOf("retryAttempts.remove(id)", cancelAt)
        assertTrue(guardAt > cancelAt && sideEffectAt > guardAt)
        // Cek-kehadiran + commit atomik di kunci yang sama agar
        // cancel tak menyela di antara keduanya.
        assertTrue(
            body.contains(
                "synchronized(fileOpsLock) {\n" +
                    "            ensurePresentForCommit(item.id, published0)\n" +
                    "            commitReplacement(item.id)\n" +
                    "        }"
            )
        )
    }
}
