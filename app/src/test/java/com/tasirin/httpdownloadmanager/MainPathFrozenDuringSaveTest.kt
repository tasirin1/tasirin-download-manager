package com.tasirin.httpdownloadmanager

import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Penjaga struktural pembekuan kolom path utama selama Simpan
 * (issue #2015, residu #1972).
 *
 * Latar: `setFolderRowsEnabled` (issue #1972) hanya membekukan baris
 * Extra/Galeri + tombol Tambah — kolom path utama
 * (`input_storage_path` / `activeStorageInput`) tetap bisa diketik
 * selama Simpan berjalan. `saveSettings` membaca kolom itu di awal
 * lalu berjalan lewat hop IO; sesudah Simpan sukses,
 * `refreshActiveStorageUi` menulis kembali path tersimpan dan
 * menghapus ketikan yang dibuat persis di jendela itu, tanpa jejak.
 * Yang dijaga di sini: pembeku yang sama kini ikut menonaktifkan
 * kolom path utama, dipanggil sebelum `saveSettings` dan dilepas di
 * `finally` — jadi tak ada ketikan yang bisa tertimpa. `setText`
 * programatik tetap jalan pada kolom yang dinonaktifkan (pola #1972),
 * jadi `refreshActiveStorageUi` dan hasil pemilih folder yang kembali
 * di tengah Simpan tak hilang.
 */
class MainPathFrozenDuringSaveTest {

    private fun source(rel: String): String {
        val found = SourceLocator.findSource(rel)
        assertTrue("$rel tidak ditemukan", found != null)
        return found!!.readText()
    }

    // Buang komentar blok (/** ... */) dan baris (// ...): KDoc di atas
    // setFolderRowsEnabled menyebut soal kolom utama — itu bukan
    // pemakaian kode. (Pola StaleFolderRowTest.)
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
    fun `pembeku baris folder ikut menonaktifkan kolom path utama`() {
        val body = functionBody(settingsSource(), "private fun setFolderRowsEnabled")
        assertTrue(
            "setFolderRowsEnabled harus membekukan activeStorageInput (kolom path utama)",
            body.contains("activeStorageInput") && body.contains("isEnabled = enabled")
        )
    }

    @Test
    fun `wireSave membekukan sebelum saveSettings dan melepas di finally`() {
        val body = functionBody(settingsSource(), "private fun wireSave")
        val freeze = body.indexOf("setFolderRowsEnabled(false)")
        val save = body.indexOf("saveSettings(")
        val release = body.indexOf("setFolderRowsEnabled(true)")
        val finallyIdx = body.indexOf("finally")
        assertTrue("wireSave harus memanggil setFolderRowsEnabled(false)", freeze >= 0)
        assertTrue("wireSave harus memanggil saveSettings", save >= 0)
        assertTrue("pembekuan harus terjadi sebelum saveSettings", freeze < save)
        assertTrue("wireSave harus melepas beku di finally", finallyIdx >= 0 && release > finallyIdx)
    }
}
