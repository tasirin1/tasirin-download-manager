package com.tasirin.httpdownloadmanager.util

import com.tasirin.httpdownloadmanager.SourceLocator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pengunci format penyimpanan daftar folder terhadap newline (issue #2145).
 *
 * Latar: `setExtraFolders`/`setGalleryFolders` menyimpan daftar dengan
 * `joinToString("\n")` dan getter membacanya kembali dengan `split("\n")`,
 * sementara `cleanFolderList` hanya trim + buang kosong + dedup — satu
 * path berisi newline (sah di ext4, bisa sampai lewat `setText` hasil
 * pemilih SAF) pecah jadi dua entri palsu saat dibaca kembali, dan
 * keduanya gagal validasi di Simpan berikut sehingga kategori itu tak
 * tersimpan sama sekali. Perbaikan dua lapis: (1) `cleanFolderList`
 * membuang entri berisi newline di tengah (pertahanan terakhir supaya
 * format gabung-newline tak pernah menyimpan entri yang tak bisa
 * dibaca kembali utuh); (2) `normalizeFolderPaths` menolak entri itu
 * di validasi Simpan/simpan-ulang (`rejectNewline = true`, hanya untuk
 * daftar folder — kolom path utama disimpan sebagai satu string, bukan
 * gabung newline) supaya barisnya ditandai + disebut seperti baris
 * tak-sah lain, bukan hilang diam-diam.
 *
 * `cleanFolderList` murni sehingga diuji langsung; wiring validasi
 * dikunci struktural mengikuti preseden `StaleFolderRowTest` (Activity
 * tak bisa diuji JVM tanpa Robolectric).
 */
class FolderListNewlineTest {

    private val folder = "/storage/emulated/0/DCIM/Camera"
    private val other = "/storage/emulated/0/Movies"
    private val newlineFolder = "/storage/emulated/0/My\nFolder"
    private val crFolder = "/storage/emulated/0/My\rFolder"

    // --- Lapisan penyimpanan: cleanFolderList ---

    @Test
    fun `entri berisi newline di tengah - dibuang`() {
        assertEquals(listOf(folder), StoragePrefs.cleanFolderList(listOf(folder, newlineFolder)))
    }

    @Test
    fun `entri berisi carriage return - dibuang`() {
        assertEquals(listOf(folder), StoragePrefs.cleanFolderList(listOf(crFolder, folder)))
    }

    @Test
    fun `entri biasa tanpa newline - dipertahankan dan urutan dijaga`() {
        assertEquals(listOf(folder, other), StoragePrefs.cleanFolderList(listOf(folder, other)))
    }

    @Test
    fun `newline di ujung ter-trim jadi sah`() {
        // Trim jalan dulu: newline yang menempel di ujung bukan bagian
        // nama folder, jadi entri selamat — hanya newline di TENGAH
        // yang dibuang.
        assertEquals(listOf(folder, other), StoragePrefs.cleanFolderList(listOf("$folder\n", "  $other  ")))
    }

    @Test
    fun `campuran sah dan bernilai newline - hanya yang sah tersimpan`() {
        assertEquals(
            listOf(other, folder),
            StoragePrefs.cleanFolderList(listOf(newlineFolder, other, crFolder, folder))
        )
    }

    @Test
    fun `dedup tetap jalan sesudah buang newline`() {
        assertEquals(listOf(folder), StoragePrefs.cleanFolderList(listOf(folder, newlineFolder, folder)))
    }

    // --- Lapisan validasi: normalizeFolderPaths + pemakainya ---

    private fun source(rel: String): String {
        val found = SourceLocator.findSource(rel)
        assertTrue("$rel tidak ditemukan", found != null)
        return found!!.readText()
    }

    private fun stripComments(src: String): String {
        val noBlock = src.replace(Regex("/\\*.*?\\*/", RegexOption.DOT_MATCHES_ALL), "")
        return noBlock.lines().joinToString("\n") { line ->
            val idx = line.indexOf("//")
            if (idx >= 0) line.substring(0, idx) else line
        }
    }

    private fun functionBody(src: String, signature: String): String {
        val start = src.indexOf(signature)
        assertTrue("fungsi $signature tidak ditemukan", start >= 0)
        val end = src.indexOf("\n    private ", start + signature.length)
        return if (end >= 0) src.substring(start, end) else src.substring(start)
    }

    private fun settingsSource(): String =
        stripComments(source("src/main/java/com/tasirin/httpdownloadmanager/SettingsActivity.kt"))

    private fun countOccurrences(haystack: String, needle: String): Int =
        haystack.split(needle).size - 1

    @Test
    fun `normalizeFolderPaths menolak path bernilai newline bila diminta`() {
        val body = functionBody(settingsSource(), "private fun normalizeFolderPaths")
        assertTrue(body.contains("rejectNewline"))
        assertTrue(body.contains("contains('\\n')"))
        assertTrue(body.contains("contains('\\r')"))
        assertTrue(body.contains("FolderPathsResult(null, path)"))
    }

    @Test
    fun `Simpan memakai rejectNewline untuk kedua daftar folder`() {
        val body = functionBody(settingsSource(), "private suspend fun saveSettings")
        assertEquals(2, countOccurrences(body, "rejectNewline = true"))
    }

    @Test
    fun `simpan-ulang sesudah izin memakai rejectNewline untuk kedua daftar folder`() {
        val body = functionBody(settingsSource(), "private suspend fun retryPendingFolderSaveAfterGrant")
        assertEquals(2, countOccurrences(body, "rejectNewline = true"))
    }

    @Test
    fun `kolom path utama tak memakai rejectNewline`() {
        // Path utama disimpan sebagai satu string (bukan gabung
        // newline), jadi penolakan ini sengaja tak berlaku untuknya.
        val body = functionBody(settingsSource(), "private suspend fun applyStoragePathRaw")
        assertFalse(body.contains("rejectNewline"))
    }
}
