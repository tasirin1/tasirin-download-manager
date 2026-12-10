package com.tasirin.httpdownloadmanager

import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Penjaga struktural pembersihan penanda error baris folder
 * (issue #1903, susulan #1885).
 *
 * Latar: markInvalidFolderRow (#1885) memasang `input.error` pada
 * baris folder yang gagal saat Simpan, tetapi tidak ada satu pun
 * situs yang membersihkannya di seluruh `app/src/main` — sesudah
 * pengguna memperbaiki baris itu dan Simpan berhasil, ikon/pesan
 * error merah tetap menempel sampai Activity dibuat ulang (mis.
 * rotasi), sehingga pengguna mengira barisnya masih salah padahal
 * sudah tersimpan. Yang dijaga di sini: Simpan yang berhasil
 * membersihkan penanda di kedua daftar folder, Simpan yang gagal
 * membersihkan penanda basi dulu sebelum menandai baris yang
 * gagal saat ini (termasuk bila jatuh ke cabang penawaran izin
 * #1849 yang tak menandai baris apa pun), sementara penanda #1885
 * dan cabang #1849/#1902 tetap utuh.
 */
class InvalidFolderRowErrorClearedTest {

    private fun source(rel: String): String {
        val found = SourceLocator.findSource(rel)
        assertTrue("$rel tidak ditemukan", found != null)
        return found!!.readText()
    }

    // Buang komentar blok (/** ... */) dan baris (// ...): KDoc di atas
    // markInvalidFolderRow menyebut soal penanda — itu bukan pemakaian kode.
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
    // berkas terlalu longgar — clearInvalidFolderRowErrors dipakai di
    // dua cabang saveSettings).
    private fun functionBody(src: String, signature: String): String {
        val start = src.indexOf(signature)
        assertTrue("fungsi $signature tidak ditemukan", start >= 0)
        val end = src.indexOf("\n    private ", start + signature.length)
        return if (end >= 0) src.substring(start, end) else src.substring(start)
    }

    private fun settingsSource(): String =
        stripComments(source("src/main/java/com/tasirin/httpdownloadmanager/SettingsActivity.kt"))

    @Test
    fun `pembersih menolkan error tiap baris di kontainer`() {
        val body = functionBody(settingsSource(), "private fun clearInvalidFolderRowErrors")
        assertTrue(body.contains("R.id.extra_folder_path"))
        assertTrue(body.contains("input.error = null"))
    }

    @Test
    fun `Simpan berhasil membersihkan penanda di kedua daftar folder`() {
        val body = functionBody(settingsSource(), "private suspend fun saveSettings")
        assertTrue(body.contains("clearInvalidFolderRowErrors(R.id.extra_folders_container)"))
        assertTrue(body.contains("clearInvalidFolderRowErrors(R.id.gallery_folders_container)"))
    }

    @Test
    fun `Simpan gagal membersihkan penanda basi sebelum menandai baris yang gagal`() {
        val body = functionBody(settingsSource(), "private suspend fun saveSettings")
        val clearIdx = body.indexOf("clearInvalidFolderRowErrors(R.id.extra_folders_container)")
        // #1931: penanda kini memakai baris dari rencana per kategori
        // (it = feedback.extraRowToMark), bukan langsung failedRaw.
        val markIdx = body.indexOf("markInvalidFolderRow(R.id.extra_folders_container, it)")
        assertTrue(clearIdx >= 0)
        assertTrue(markIdx >= 0)
        assertTrue(clearIdx < markIdx)
    }

    @Test
    fun `pembersih dipanggil di kedua hasil Simpan, bukan hanya satu`() {
        val body = functionBody(settingsSource(), "private suspend fun saveSettings")
        val extraCount = body.split("clearInvalidFolderRowErrors(R.id.extra_folders_container)").size - 1
        val galleryCount = body.split("clearInvalidFolderRowErrors(R.id.gallery_folders_container)").size - 1
        assertTrue(extraCount == 2)
        assertTrue(galleryCount == 2)
    }

    @Test
    fun `penanda baris gagal #1885 dan cabang penawaran izin #1849 tetap utuh`() {
        val body = functionBody(settingsSource(), "private suspend fun saveSettings")
        // #1931: baris yang ditandai kini datang dari rencana per
        // kategori (feedback.extraRowToMark), bukan langsung failedRaw.
        assertTrue(body.contains("feedback.extraRowToMark"))
        assertTrue(body.contains("markInvalidFolderRow(R.id.extra_folders_container, it)"))
        // #2118: pemanggilan kini multi-baris dengan onConfirm, jadi
        // nama panggil dan pesan ditegaskan terpisah (bukan satu
        // literal satu baris seperti dulu).
        assertTrue(body.contains("offerSystemAllFilesAccess("))
        assertTrue(body.contains("R.string.storage_pick_needs_all_files"))
        val marker = functionBody(settingsSource(), "private fun markInvalidFolderRow")
        assertTrue(marker.contains("input.error = getString(R.string.storage_text_folder_invalid_row, failedRaw)"))
    }
}
