package com.tasirin.httpdownloadmanager.download

import com.tasirin.httpdownloadmanager.SourceLocator
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Penjaga struktural pendahulu murni MediaStore (issue #2448): versi lama
 * tak boleh dihapus sebelum publish + verifikasi checksum penerus
 * terbukti — penghapusan pendahulu hanya di commitReplacement, dan
 * publishItem memarkirnya tanpa cadangan.
 */
class PredecessorMediaStoreTest {

    private fun engineSource(): String {
        val rel = "src/main/java/com/tasirin/httpdownloadmanager/download/DownloadEngine.kt"
        val found = SourceLocator.findSource(rel)
        assertTrue("DownloadEngine.kt tidak ditemukan", found != null)
        return found!!.readText()
    }

    @Test
    fun `publishItem memarkir pendahulu MediaStore tanpa menghapus di muka (issue 2448)`() {
        val src = engineSource()
        val publishStart = src.indexOf("private fun publishItem(")
        val publishEnd = src.indexOf("private fun reconcileOrphanedReplacements()")
        assertTrue(publishStart >= 0 && publishEnd > publishStart)
        val publishBody = src.substring(publishStart, publishEnd)
        // Parkiran tanpa cadangan terpasang...
        assertTrue(publishBody.contains("PendingReplacement(predecessor, null, null)"))
        // ...dan tak ada penghapusan terbitan pendahulu di dalam publishItem.
        assertFalse(publishBody.contains("deletePublished("))
    }

    @Test
    fun `commitReplacement menghapus pendahulu dan rollback melepas parkiran (issue 2448)`() {
        val src = engineSource()
        val commitStart = src.indexOf("private fun commitReplacement(")
        val rollbackStart = src.indexOf("private fun rollbackReplacement(successorId: String)")
        assertTrue(commitStart >= 0 && rollbackStart > commitStart)
        val commitBody = src.substring(commitStart, rollbackStart)
        assertTrue(commitBody.contains("deletePublished("))
        assertTrue(commitBody.contains("pending.backup?.let"))
        val rollbackEnd = src.indexOf("private fun organizeIfEnabled(", rollbackStart)
        assertTrue(rollbackEnd > rollbackStart)
        val rollbackBody = src.substring(rollbackStart, rollbackEnd)
        assertTrue(rollbackBody.contains("val backupFile = pending.backup ?: return"))
    }
}
