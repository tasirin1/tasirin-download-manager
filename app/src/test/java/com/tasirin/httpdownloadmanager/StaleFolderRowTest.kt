package com.tasirin.httpdownloadmanager

import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Penjaga struktural penunjuk baris folder yang gagal saat Simpan
 * (issue #1885).
 *
 * Latar: di STB pemilik, baris Extra folders pertama adalah akar volume
 * `/storage/emulated/0` yang sah tersimpan sebelum gerbang #1655. Simpan
 * memvalidasi semua baris sekaligus lewat normalizeFolderPaths yang
 * mengembalikan null untuk SELURUH daftar bila satu baris gagal, lalu
 * saveSettings hanya menampilkan toast generik "Path is not valid or
 * not a folder" tanpa menyebut baris mana — pengguna tak tahu baris
 * mana yang harus dihapus, padahal path USB yang diketik sudah benar.
 * Sesudah baris basi itu dihapus (X), Simpan langsung lolos. Yang
 * dijaga di sini: normalisasi kini mengembalikan baris pertama yang
 * gagal, Simpan menyebut nilai baris itu di toast dan menandai kolomnya
 * (error tetap terlihat sesudah toast hilang), sementara toast generik
 * tetap ada sebagai fallback dan cabang penawaran izin #1849 tetap
 * utuh. Gerbang #1655 sendiri tidak diubah: akar volume tetap ditolak
 * tanpa akses penuh (keputusan #1886).
 */
class StaleFolderRowTest {

    private fun source(rel: String): String {
        val found = SourceLocator.findSource(rel)
        assertTrue("$rel tidak ditemukan", found != null)
        return found!!.readText()
    }

    // Buang komentar blok (/** ... */) dan baris (// ...): KDoc di atas
    // normalizeFolderPaths menyebut soal baris gagal — itu bukan pemakaian kode.
    // (Definisi helper satu baris, pola DialogListItemTest: gerbang
    // verifikasi-path membaca perubahan baris definisi di berkas tes
    // sebagai "fungsi dihapus tapi masih dipanggil".)
    private fun stripComments(src: String): String {
        val noBlock = src.replace(Regex("/\\*.*?\\*/", RegexOption.DOT_MATCHES_ALL), "")
        return noBlock.lines().joinToString("\n") { line ->
            val idx = line.indexOf("//")
            if (idx >= 0) line.substring(0, idx) else line
        }
    }

    // Badan satu fungsi: dari tanda tangannya sampai "private " berikutnya
    // di indentasi yang sama (pola DialogListItemTest: contains di seluruh
    // berkas terlalu longgar — normalizeFolderPaths sudah dipakai di tempat
    // lain, mis. jalur utama dan Simpan).
    private fun functionBody(src: String, signature: String): String {
        val start = src.indexOf(signature)
        assertTrue("fungsi $signature tidak ditemukan", start >= 0)
        val end = src.indexOf("\n    private ", start + signature.length)
        return if (end >= 0) src.substring(start, end) else src.substring(start)
    }

    private fun settingsSource(): String =
        stripComments(source("src/main/java/com/tasirin/httpdownloadmanager/SettingsActivity.kt"))

    @Test
    fun `normalisasi mengembalikan baris pertama yang gagal, bukan null buta`() {
        val body = functionBody(settingsSource(), "private fun normalizeFolderPaths")
        assertTrue(body.contains("FolderPathsResult(null, path)"))
        assertTrue(body.contains("FolderPathsResult(paths, null)"))
    }

    @Test
    fun `Simpan menyebut baris yang gagal di toast`() {
        val body = functionBody(settingsSource(), "private suspend fun saveSettings")
        assertTrue(body.contains("extraFailedRaw"))
        assertTrue(body.contains("galleryFailedRaw"))
        assertTrue(body.contains("R.string.storage_text_folder_invalid_row"))
    }

    @Test
    fun `Simpan menandai baris yang gagal di kedua daftar folder`() {
        val body = functionBody(settingsSource(), "private suspend fun saveSettings")
        // #1931: baris yang ditandai kini datang dari rencana per
        // kategori (feedback.extraRowToMark/galleryRowToMark).
        assertTrue(body.contains("feedback.extraRowToMark"))
        assertTrue(body.contains("feedback.galleryRowToMark"))
        assertTrue(body.contains("markInvalidFolderRow(R.id.extra_folders_container, it)"))
        assertTrue(body.contains("markInvalidFolderRow(R.id.gallery_folders_container, it)"))
        val marker = functionBody(settingsSource(), "private fun markInvalidFolderRow")
        assertTrue(marker.contains("R.id.extra_folder_path"))
        assertTrue(marker.contains("input.error"))
    }

    @Test
    fun `toast generik tetap ada sebagai fallback dan cabang penawaran izin #1849 tetap utuh`() {
        val body = functionBody(settingsSource(), "private suspend fun saveSettings")
        assertTrue(body.contains("R.string.storage_text_folder_invalid"))
        // #2118: pemanggilan kini multi-baris dengan onConfirm, jadi
        // nama panggil dan pesan ditegaskan terpisah (bukan satu
        // literal satu baris seperti dulu).
        assertTrue(body.contains("offerSystemAllFilesAccess("))
        assertTrue(body.contains("R.string.storage_pick_needs_all_files"))
    }

    @Test
    fun `string penunjuk baris berbahasa Inggris dan menyebut barisnya`() {
        val xml = source("src/main/res/values/strings.xml")
        assertTrue(xml.contains("name=\"storage_text_folder_invalid_row\""))
        assertTrue(xml.contains("Invalid folder path: %1\$s"))
        assertTrue(xml.contains("Remove this row"))
    }

    @Test
    fun `jalur utama tetap memakai hasil normalisasi baru`() {
        val body = functionBody(settingsSource(), "private suspend fun applyStoragePathRaw")
        assertTrue(body.contains("normalizeFolderPaths(listOf(raw)"))
        assertTrue(body.contains(".paths?.firstOrNull()"))
    }
}
