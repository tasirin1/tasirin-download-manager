package com.tasirin.httpdownloadmanager

import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Penjaga struktural ambang umur sapuan .part di Settings (issue #1869).
 *
 * cleanupJunkFiles dulu menghapus semua .part yang namanya tak ada di
 * snapshot item — tanpa cek umur, unduhan yang dibuat di antara snapshot
 * dan pemindaian kehilangan .part segarnya di tengah jalan. Kini .part
 * hanya dihapus bila berumur > 2 jam, ambang yang sama dengan
 * cleanupOrphanPartials di FileSaver.
 */
class CleanupJunkAgeTest {

    private fun source(rel: String): String = (SourceLocator.findSource(rel) ?: error("$rel tidak ditemukan")).readText()

    private fun settingsSource(): String =
        source("src/main/java/com/tasirin/httpdownloadmanager/SettingsActivity.kt")

    @Test
    fun `part hanya dihapus bila berumur lebih dari 2 jam`() {
        val src = settingsSource()
        val funStart = src.indexOf("private fun cleanupJunkFiles()")
        assertTrue(funStart >= 0)
        val funEnd = src.indexOf("private fun renderServer()", funStart)
        assertTrue(funEnd > funStart)
        val body = src.substring(funStart, funEnd)
        val ambang = body.indexOf("age > 2L * 60 * 60 * 1000")
        assertTrue(ambang >= 0)
        // deleteIf untuk .part berada di dalam cabang umur, bukan
        // langsung di bawah cek nama.
        assertTrue(body.indexOf("deleteIf(f)", ambang) > ambang)
    }
}
