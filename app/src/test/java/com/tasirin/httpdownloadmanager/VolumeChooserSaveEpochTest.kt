package com.tasirin.httpdownloadmanager

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Penjaga balapan Simpan vs pemilih volume Extra folders (issue #2117,
 * residu #2087).
 *
 * Latar: gerbang #2087 hanya menahan dialog bila hop IO pemuatan volume
 * selesai SELAMA Simpan berjalan. Bila hop selesai SESUDAH Simpan
 * tuntas, dialog tetap tampil dan folder pilihan mendarat lewat setText
 * tanpa masuk prefs — tanpa toast, tanpa tanda. Yang dijaga di sini,
 * dua lapis: (a) Simpan membatalkan coroutine pemilih volume yang masih
 * berjalan saat ditekan, dan (b) generasi Simpan (naik tiap Simpan
 * berhasil) dicatat saat ketuk Pilih lalu dicek sesudah tiap hop —
 * hasil dari generasi lama ditolak dengan toast, bukan setText.
 * Generasi naik saat Simpan SELESAI, bukan saat ditekan: hasil pilih
 * yang kembali selama Simpan berjalan masih ditunggu join #2056 dan
 * mendarat sebelum snapshot, jadi ia sah dan tak boleh ditolak.
 */
class VolumeChooserSaveEpochTest {

    // Buang komentar baris saja (pola VolumeChooserSingleFlightTest):
    // nama field di komentar tak boleh ikut terhitung sebagai pemakaian.
    private fun stripLineComments(src: String): String =
        src.lines().joinToString("\n") { line ->
            val idx = line.indexOf("//")
            if (idx >= 0) line.substring(0, idx) else line
        }

    private fun settingsRawSource(): String {
        val rel = "src/main/java/com/tasirin/httpdownloadmanager/SettingsActivity.kt"
        val found = SourceLocator.findSource(rel)
        assertTrue("SettingsActivity.kt tidak ditemukan", found != null)
        return found!!.readText()
    }

    private fun settingsSource(): String = stripLineComments(settingsRawSource())

    // Badan satu fungsi: dari tanda tangannya sampai "private " berikutnya
    // di indentasi yang sama (pola VolumeChooserSingleFlightTest).
    private fun functionBody(src: String, signature: String): String {
        val start = src.indexOf(signature)
        assertTrue("fungsi $signature tidak ditemukan", start >= 0)
        val end = src.indexOf("\n    private ", start + signature.length)
        return if (end >= 0) src.substring(start, end) else src.substring(start)
    }

    @Test
    fun `generasi Simpan dan generasi permintaan pilih dideklarasikan`() {
        val src = settingsSource()
        assertTrue(src.contains("private var settingsSaveEpoch = 0"))
        assertTrue(src.contains("private var pendingExtraFolderEpoch = 0"))
    }

    @Test
    fun `job pemilih volume disimpan supaya Simpan bisa membatalkannya`() {
        assertTrue(settingsSource().contains("private var volumeChooserJob: Job? = null"))
        val body = functionBody(settingsSource(), "private fun showVolumeChooser()")
        assertTrue(body.contains("volumeChooserJob = lifecycleScope.launch"))
    }

    @Test
    fun `ketuk Pilih mencatat generasi Simpan saat itu sebelum pemilih jalan`() {
        val body = functionBody(settingsSource(), "private fun addExtraFolderRow(")
        val arm = body.indexOf("volumeChooserInFlight = true")
        val epoch = body.indexOf("pendingExtraFolderEpoch = settingsSaveEpoch")
        val launch = body.indexOf("showVolumeChooser()", epoch)
        assertTrue(arm >= 0 && epoch > arm && launch > epoch)
    }

    @Test
    fun `Simpan membatalkan pemuatan volume yang masih berjalan sebelum menyimpan`() {
        val body = functionBody(settingsSource(), "private fun wireSave")
        val cancel = body.indexOf("volumeChooserJob?.cancel()")
        val slotNull = body.indexOf("pendingExtraFolderInput = null")
        val saving = body.indexOf("savingSettings = true")
        assertTrue("wireSave harus membatalkan job pemilih volume", cancel >= 0)
        assertTrue("slot penunggu harus dikosongkan saat job dibatalkan", slotNull > cancel)
        assertTrue("pembatalan harus terjadi sebelum Simpan dimulai", saving > slotNull)
        assertTrue(body.contains("volumeChooserInFlight = false"))
        assertTrue(body.contains("R.string.storage_picker_saving"))
    }

    @Test
    fun `generasi Simpan naik sesudah saveSettings berhasil, bukan di finally`() {
        val body = functionBody(settingsSource(), "private fun wireSave")
        val save = body.indexOf("saveSettings(")
        val epoch = body.indexOf("settingsSaveEpoch++")
        val finally = body.indexOf("} finally {")
        assertTrue("saveSettings harus dipanggil di wireSave", save >= 0)
        assertTrue("generasi harus naik sesudah Simpan berhasil", epoch > save)
        assertTrue("generasi tak boleh naik di finally (Simpan batal/gagal tak menaikkan)", finally > epoch)
        assertTrue(body.indexOf("settingsSaveEpoch++", finally) < 0)
    }

    @Test
    fun `showVolumeChooser menolak hop yang selesai sesudah Simpan tuntas`() {
        val body = functionBody(settingsSource(), "private fun showVolumeChooser()")
        val gate = body.indexOf("pendingExtraFolderEpoch != settingsSaveEpoch")
        val dialogShow = body.lastIndexOf(".show()")
        assertTrue("gerbang generasi harus ada sesudah hop IO", gate >= 0)
        assertTrue("gerbang generasi harus sebelum dialog ditampilkan", dialogShow > gate)
        assertTrue(body.contains("R.string.storage_pick_after_save"))
    }

    @Test
    fun `komentar lama yang mengklaim celah sudah menutup tak ada lagi`() {
        assertFalse(settingsRawSource().contains("sudah menutup celah"))
    }

    @Test
    fun `onExtraFolderPicked menolak hasil basi saat kembali`() {
        val body = functionBody(settingsSource(), "private fun onExtraFolderPicked(")
        val gate = body.indexOf("pendingExtraFolderEpoch != settingsSaveEpoch")
        val treeId = body.indexOf("VolumePaths.treeDocumentIdToPath")
        assertTrue("gerbang generasi harus ada saat hasil kembali", gate >= 0)
        assertTrue("gerbang generasi harus sebelum path diolah", treeId > gate)
        assertTrue(body.contains("R.string.storage_pick_after_save"))
    }

    @Test
    fun `onExtraFolderPicked menolak hasil basi tepat sebelum setText`() {
        val body = functionBody(settingsSource(), "private fun onExtraFolderPicked(")
        val gates = body.split("pendingExtraFolderEpoch != settingsSaveEpoch").size - 1
        assertTrue("harus ada gerbang saat kembali dan gerbang sebelum setText", gates >= 2)
        val setText = body.indexOf("input.setText(resolved.path)")
        val lastGate = body.lastIndexOf("pendingExtraFolderEpoch != settingsSaveEpoch")
        assertTrue(setText >= 0 && lastGate >= 0 && lastGate < setText)
    }
}
