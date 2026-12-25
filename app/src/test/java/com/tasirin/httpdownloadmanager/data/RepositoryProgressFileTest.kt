package com.tasirin.httpdownloadmanager.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RepositoryProgressFileTest {

    @Test
    fun `sumber progres - berkas baru menang, warisan hanya saat baru kosong`() {
        // Nilai harapan dibuktikan port Python 1:1 (audit 14, port-1433.py).
        assertEquals(ProgressSource.NEW_FILE, progressSource(newHas = true, legacyHas = true))
        assertEquals(ProgressSource.NEW_FILE, progressSource(newHas = true, legacyHas = false))
        assertEquals(ProgressSource.LEGACY_MIGRATE, progressSource(newHas = false, legacyHas = true))
        assertEquals(ProgressSource.NONE, progressSource(newHas = false, legacyHas = false))
    }

    @Test
    fun `hapus progres lunas hanya bila berkas baru dan legacy terhapus (issue 2593)`() {
        // Ekspektasi dibuktikan port Python 1:1
        // (audit-dm-20261225-2/port_2593_progress_clear.py).
        assertTrue(progressClearSucceeded(newOk = true, legacyOk = true))
        assertFalse(progressClearSucceeded(newOk = true, legacyOk = false))
        assertFalse(progressClearSucceeded(newOk = false, legacyOk = true))
        assertFalse(progressClearSucceeded(newOk = false, legacyOk = false))
        // Wiring: ketiga jalur penghapusan (load pending,
        // invalidate, snapshot) lewat clearProgressBlobs yang
        // menghapus kedua berkas; tak ada remove progres tunggal
        // yang tersisa di luar helper + migrasi.
        val rel =
            "src/main/java/com/tasirin/httpdownloadmanager/data/DownloadRepository.kt"
        val found = com.tasirin.httpdownloadmanager.SourceLocator.findSource(rel)
        assertTrue("DownloadRepository.kt tidak ditemukan", found != null)
        val src = found!!.readText()
        assertEquals(3, src.split("clearProgressBlobs(").size - 1 - 1)
        val helper = src.substring(
            src.indexOf("private fun clearProgressBlobs"),
            src.indexOf("private fun encryptedCreds")
        )
        assertTrue(helper.contains("progressPrefs.edit().remove(KEY_PROGRESS)"))
        assertTrue(helper.contains("prefs.edit().remove(KEY_PROGRESS)"))
    }
}
