package com.tasirin.httpdownloadmanager

import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Penjaga struktural wiring pemilih folder Extra folders (issue #1846).
 *
 * Logika murni (tree URI -> path, akar volume, ID volume) diuji
 * VolumePathsTest; yang dijaga di sini adalah WIRING-nya di UI: tombol
 * Browse ada di baris folder, launcher SAF terdaftar di SettingsActivity,
 * dan hasil pemilih dialirkan lewat VolumePaths. Menghapus salah satu
 * sambungan menggagalkan uji ini sementara uji murni tetap hijau.
 */
class ExtraFolderPickerWiringTest {

    // Buang komentar baris saja (pola ringkas GatePlacementTest): nama
    // helper di komentar KDoc tak boleh ikut terhitung sebagai pemakaian.
    private fun stripLineComments(src: String): String =
        src.lines().joinToString("\n") { line ->
            val idx = line.indexOf("//")
            if (idx >= 0) line.substring(0, idx) else line
        }

    private fun settingsSource(): String {
        val rel = "src/main/java/com/tasirin/httpdownloadmanager/SettingsActivity.kt"
        val found = SourceLocator.findSource(rel)
        assertTrue("SettingsActivity.kt tidak ditemukan", found != null)
        return stripLineComments(found!!.readText())
    }

    private fun rowLayout(): String {
        val rel = "src/main/res/layout/row_extra_folder.xml"
        val found = SourceLocator.findSource(rel)
        assertTrue("row_extra_folder.xml tidak ditemukan", found != null)
        return found!!.readText()
    }

    @Test
    fun `baris folder punya tombol Browse`() {
        assertTrue(rowLayout().contains("@+id/btn_pick_folder"))
        val src = settingsSource()
        assertTrue(src.contains("R.id.btn_pick_folder"))
    }

    @Test
    fun `launcher SAF terdaftar dan hasil dialirkan lewat VolumePaths`() {
        val src = settingsSource()
        assertTrue(src.contains("ActivityResultContracts.OpenDocumentTree()"))
        assertTrue(src.contains("VolumePaths.treeDocumentIdToPath("))
        assertTrue(src.contains("VolumePaths.volumeRootOf("))
        assertTrue(src.contains("VolumePaths.volumeIdOf("))
    }

    @Test
    fun `fungsi pemilih terdaftar di SettingsActivity`() {
        // Kunci nama fungsi wiring-nya (bukan cuma pemakaian helper):
        // menghapus salah satu fungsi di bawah menggagalkan uji ini.
        val src = settingsSource()
        assertTrue(src.contains("private fun listMountedVolumes("))
        assertTrue(src.contains("private fun showVolumeChooser("))
        assertTrue(src.contains("private fun launchExtraFolderPicker("))
        assertTrue(src.contains("private fun volumeInitialUri("))
        assertTrue(src.contains("private fun onExtraFolderPicked("))
    }
}
