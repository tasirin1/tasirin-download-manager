package com.tasirin.httpdownloadmanager

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Penjaga pemulihan baris Extra/Galeri KOSONG saat rotasi (issue #2179).
 *
 * Latar: `onSaveInstanceState` hanya menyimpan nilai tak-kosong
 * (`folderInputValues` membuang baris kosong), jadi baris Extra/Galeri
 * kosong (belum diisi) lenyap saat rotasi — hanya baris penunggu
 * pemilih yang dipulihkan khusus (#1932). Yang dijaga di sini: jumlah
 * baris per kategori ikut disimpan (`STATE_*_FOLDER_COUNT`) dan
 * kekurangannya dibuat ulang sebagai baris kosong saat pulih, di kedua
 * kategori, tanpa mengubah pemulihan baris penunggu #1932 (baris itu
 * sudah masuk hitungan saat top-up dihitung).
 */
class EmptyFolderRowRestoreTest {

    private fun source(rel: String): String {
        val found = SourceLocator.findSource(rel)
        assertTrue("$rel tidak ditemukan", found != null)
        return found!!.readText()
    }

    // Buang komentar blok (/** ... */) dan baris (// ...): KDoc di atas
    // onSaveInstanceState menyebut helper ini — itu bukan pemakaian kode
    // (pola PendingExtraFolderRestoreTest).
    private fun stripComments(src: String): String {
        val noBlock = src.replace(Regex("/\\*.*?\\*/", RegexOption.DOT_MATCHES_ALL), "")
        return noBlock.lines().joinToString("\n") { line ->
            val idx = line.indexOf("//")
            if (idx >= 0) line.substring(0, idx) else line
        }
    }

    // Badan satu fungsi: dari tanda tangannya sampai "private " berikutnya
    // di indentasi yang sama (pola PendingExtraFolderRestoreTest).
    private fun functionBody(src: String, signature: String): String {
        val start = src.indexOf(signature)
        assertTrue("fungsi $signature tidak ditemukan", start >= 0)
        val end = src.indexOf("\n    private ", start + signature.length)
        return if (end >= 0) src.substring(start, end) else src.substring(start)
    }

    private fun settingsSource(): String =
        stripComments(source("src/main/java/com/tasirin/httpdownloadmanager/SettingsActivity.kt"))

    @Test
    fun `penyegaran deskripsi baris folder mulai dari posisi sisip`() {
        // Ekspektasi port Python 1:1 port-2886.py (7 kasus OK):
        // tambah di akhir hanya baris baru, sisipan menyegarkan
        // dari posisinya ke akhir, atIndex tak sah = akhir.
        assertEquals(0, folderRowRefreshFrom(0, -1))
        assertEquals(63, folderRowRefreshFrom(63, -1))
        assertEquals(5, folderRowRefreshFrom(5, 5))
        assertEquals(2, folderRowRefreshFrom(5, 2))
        assertEquals(0, folderRowRefreshFrom(5, 0))
        assertEquals(5, folderRowRefreshFrom(5, 99))
        assertEquals(5, folderRowRefreshFrom(5, -3))
    }

    @Test
    fun `tanpa bundle tak ada baris yang dibuat ulang`() {
        assertEquals(0, emptyRowsToRestore(-1, 0))
        assertEquals(0, emptyRowsToRestore(-1, 2))
    }

    @Test
    fun `selisih jumlah tersimpan dan baris yang ada dibuat ulang`() {
        assertEquals(2, emptyRowsToRestore(2, 0))
        assertEquals(2, emptyRowsToRestore(3, 1))
        assertEquals(1, emptyRowsToRestore(4, 3))
    }

    @Test
    fun `hitungan tersimpan yang tak lebih besar tak menambah atau menghapus baris`() {
        assertEquals(0, emptyRowsToRestore(2, 2))
        assertEquals(0, emptyRowsToRestore(1, 3))
        assertEquals(0, emptyRowsToRestore(0, 0))
        // Plafon baris folder (issue #2829, port-ui6.py).
        assertEquals(64, emptyRowsToRestore(1_000_000_000, 0))
        assertEquals(4, emptyRowsToRestore(1_000_000_000, 60))
        assertEquals(0, emptyRowsToRestore(10, 64))
    }

    @Test
    fun `onSaveInstanceState menyimpan jumlah baris kedua kategori`() {
        val body = functionBody(settingsSource(), "override fun onSaveInstanceState")
        assertTrue(body.contains("STATE_EXTRA_FOLDER_COUNT"))
        assertTrue(body.contains("STATE_GALLERY_FOLDER_COUNT"))
        assertTrue(body.contains("putInt("))
        assertTrue(body.contains("R.id.extra_folders_container).childCount"))
        assertTrue(body.contains("R.id.gallery_folders_container).childCount"))
    }

    @Test
    fun `onCreate membaca jumlah baris kedua kategori`() {
        val body = functionBody(settingsSource(), "override fun onCreate(savedInstanceState: Bundle?)")
        assertTrue(body.contains("restoredExtraFolderCount"))
        assertTrue(body.contains("restoredGalleryFolderCount"))
        assertTrue(body.contains("STATE_EXTRA_FOLDER_COUNT"))
        assertTrue(body.contains("STATE_GALLERY_FOLDER_COUNT"))
    }

    @Test
    fun `onCreate membuat ulang baris Galeri kosong yang hilang`() {
        val body = functionBody(settingsSource(), "override fun onCreate(savedInstanceState: Bundle?)")
        assertTrue(body.contains("emptyRowsToRestore(restoredGalleryFolderCount, galleryBox.childCount)"))
        assertTrue(body.contains("addGalleryFolderRow(galleryBox, \"\")"))
    }

    @Test
    fun `wireStorageSection membuat ulang baris Extra kosong yang hilang`() {
        val body = functionBody(settingsSource(), "private fun wireStorageSection()")
        assertTrue(body.contains("emptyRowsToRestore(restoredExtraFolderCount, box.childCount)"))
        assertTrue(body.contains("addExtraFolderRow(box, \"\")"))
    }

    @Test
    fun `bendera kotor port hanya padam bila teks sama snapshot`() {
        // Issue #2308.
        assertTrue(shouldClearPortDirty(false, "8081", 8081))
        assertTrue(!shouldClearPortDirty(false, "8082", 8081))
        assertTrue(!shouldClearPortDirty(true, "8081", 8081))
        assertTrue(!shouldClearPortDirty(false, "", null))
    }
}
