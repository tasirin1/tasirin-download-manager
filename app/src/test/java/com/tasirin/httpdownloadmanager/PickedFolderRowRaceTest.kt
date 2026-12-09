package com.tasirin.httpdownloadmanager

import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Penjaga struktural balapan hasil pemilih folder vs hapus/edit baris
 * (issue #2041).
 *
 * Latar: `onExtraFolderPicked` menangkap EditText baris tujuan lalu
 * berjalan lewat hop IO (canonicalPath + resolvePickedVolume) sebelum
 * `setText`; selama jendela itu baris TIDAK dibekukan — tidak seperti
 * Simpan (#1972). Pengguna yang mengetuk Hapus (atau mengubah ketikan)
 * pada baris itu di jendela tersebut membuat setText mendarat pada
 * EditText yang sudah dilepas dari kontainer: hasil pilih hilang
 * diam-diam tanpa toast/dialog. Yang dijaga di sini: baris tujuan
 * dibekukan selama hop IO dan dilepas sesudahnya (dengan menghormati
 * Simpan yang sedang berjalan), dan setText hanya jalan bila baris
 * masih hidup — bila tidak, pengguna diberitahu lewat toast supaya
 * memilih ulang.
 */
class PickedFolderRowRaceTest {

    private fun source(rel: String): String {
        val found = SourceLocator.findSource(rel)
        assertTrue("$rel tidak ditemukan", found != null)
        return found!!.readText()
    }

    // Buang komentar blok (/** ... */) dan baris (// ...): KDoc di atas
    // setFolderRowsEnabled dan onExtraFolderPicked menyebut helper ini —
    // itu bukan pemakaian kode. (Pola StaleFolderRowTest.)
    private fun stripComments(src: String): String {
        val noBlock = src.replace(Regex("/\\*.*?\\*/", RegexOption.DOT_MATCHES_ALL), "")
        return noBlock.lines().joinToString("\n") { line ->
            val idx = line.indexOf("//")
            if (idx >= 0) line.substring(0, idx) else line
        }
    }

    // Badan satu fungsi: dari tanda tangannya sampai "private " berikutnya
    // di indentasi yang sama (pola StaleFolderRowTest).
    private fun functionBody(src: String, signature: String): String {
        val start = src.indexOf(signature)
        assertTrue("fungsi $signature tidak ditemukan", start >= 0)
        val end = src.indexOf("\n    private ", start + signature.length)
        return if (end >= 0) src.substring(start, end) else src.substring(start)
    }

    private fun settingsSource(): String =
        stripComments(source("src/main/java/com/tasirin/httpdownloadmanager/SettingsActivity.kt"))

    @Test
    fun `baris tujuan dibekukan sebelum hop IO dan dilepas sesudahnya`() {
        val body = functionBody(settingsSource(), "private fun onExtraFolderPicked")
        val freeze = body.indexOf("setExtraFolderRowEnabled(input, false)")
        val io = body.indexOf("withContext(Dispatchers.IO)")
        val release = body.indexOf("setExtraFolderRowEnabled(input, true)")
        assertTrue("baris tujuan harus dibekukan sebelum hop IO", freeze >= 0 && freeze < io)
        assertTrue("beku baris harus dilepas sesudah hop IO", release > io)
    }

    @Test
    fun `pelepasan beku menghormati Simpan yang sedang berjalan`() {
        val body = functionBody(settingsSource(), "private fun onExtraFolderPicked")
        assertTrue(
            "pelepasan beku harus dilewati bila Simpan sedang berjalan (finally Simpan yang melepasnya)",
            body.contains("if (!savingSettings) setExtraFolderRowEnabled(input, true)")
        )
    }

    @Test
    fun `setText hanya bila baris masih hidup, bila tidak toast`() {
        val body = functionBody(settingsSource(), "private fun onExtraFolderPicked")
        val alive = body.indexOf("isExtraFolderRowAlive(input)")
        val setText = body.indexOf("input.setText(resolved.path)")
        assertTrue("setText harus didahului cek keaktifan baris", alive >= 0 && alive < setText)
        assertTrue(
            "baris yang sudah hilang harus diberitahu lewat toast, bukan hilang diam-diam",
            body.contains("R.string.storage_pick_row_gone")
        )
    }

    @Test
    fun `helper beku menyentuh kolom dan kedua tombol baris`() {
        val body = functionBody(settingsSource(), "private fun setExtraFolderRowEnabled")
        assertTrue(body.contains("input.isEnabled = enabled"))
        assertTrue(body.contains("R.id.btn_pick_folder"))
        assertTrue(body.contains("R.id.btn_remove_folder"))
        assertTrue(body.contains("isEnabled = enabled"))
    }

    @Test
    fun `helper keaktifan mencocokkan instans di kontainer Extra`() {
        val body = functionBody(settingsSource(), "private fun isExtraFolderRowAlive")
        assertTrue(body.contains("R.id.extra_folders_container"))
        assertTrue(
            "keaktifan harus dicocokkan per instans, bukan per nilai teks",
            body.contains("=== input")
        )
    }
}
