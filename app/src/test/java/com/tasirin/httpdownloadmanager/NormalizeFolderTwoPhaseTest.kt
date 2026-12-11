package com.tasirin.httpdownloadmanager

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Penjaga dua fase + rollback normalisasi daftar folder (issue #2180).
 *
 * Latar: `normalizeFolderPaths` membuat direktori per baris (`mkdirs()`)
 * di loop yang sama dengan validasi — saat baris berikutnya gagal,
 * ia `return` tanpa rollback dan direktori kosong sampah tertinggal di
 * disk walau kategorinya tidak tersimpan (mis. Extra =
 * `[/storage/emulated/0/Download/Baru, /storage/emulated/0/Android/data/x]`
 * menciptakan folder `Baru` lalu gagal). Yang dijaga di sini: fase 1
 * memvalidasi SEMUA baris tanpa efek samping (tanpa mkdirs), fase 2
 * baru membuat direktori + probe, dan bila satu baris gagal di fase 2,
 * direktori yang panggilan ini sempat buat dihapus lagi — hanya yang
 * benar-benar baru dibuat panggilan ini (leluhur yang belum ada
 * dicatat sebelum mkdirs), terdalam dulu, dan hanya bila masih kosong
 * (`delete()` pada direktori tak-kosong gagal).
 *
 * Activity tak bisa diuji JVM tanpa Robolectric, jadi wiring-nya
 * dikunci di sini secara struktural (pola StaleFolderRowTest).
 */
class NormalizeFolderTwoPhaseTest {

    private fun source(rel: String): String {
        val found = SourceLocator.findSource(rel)
        assertTrue("$rel tidak ditemukan", found != null)
        return found!!.readText()
    }

    // Buang komentar blok (/** ... */) dan baris (// ...): KDoc di atas
    // normalizeFolderPaths menyebut mkdirs/rollback — itu bukan
    // pemakaian kode (pola StaleFolderRowTest).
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
    fun `validasi semua baris jalan sebelum satu mkdirs pun`() {
        val body = functionBody(settingsSource(), "private fun normalizeFolderPaths")
        // Fase 1 (validasi: admission) harus mendahului fase 2 (mkdirs).
        val admissionIdx = body.indexOf("isUserFolderPathAllowed(normalized, fullAccess)")
        val mkdirsIdx = body.indexOf("dir.mkdirs()")
        assertTrue(admissionIdx >= 0 && mkdirsIdx > admissionIdx)
        // Seluruh daftar tervalidasi dulu, disimpan untuk fase 2.
        assertTrue(body.contains("validated.add(Triple(path, normalized, dir))"))
        assertTrue(body.contains("for ((path, normalized, dir) in validated)"))
    }

    @Test
    fun `gagal mkdirs dan gagal probe sama-sama me-rollback direktori yang baru dibuat`() {
        val body = functionBody(settingsSource(), "private fun normalizeFolderPaths")
        assertTrue(body.contains("rollbackCreatedDirs(created)"))
        // Dua situs rollback: kegagalan mkdirs dan kegagalan probe.
        assertEquals(2, body.split("rollbackCreatedDirs(created)").size - 1)
        // Hasil gagal probe kini multilini + failedCanonical;
        // yang dikunci tetap notWritableRaw terisi path gagal.
        assertTrue(body.contains("notWritableRaw = path,"))
    }

    @Test
    fun `rollback hanya menghapus direktori yang panggilan ini buat, terdalam dulu`() {
        val body = functionBody(settingsSource(), "private fun rollbackCreatedDirs")
        // Leluhur yang belum ada dicatat sebelum mkdirs, supaya
        // rollback tahu induk mana yang baru (mkdirs membuat rantai).
        val normalize = functionBody(settingsSource(), "private fun normalizeFolderPaths")
        assertTrue(normalize.contains("while (ancestor != null && !ancestor.exists())"))
        assertTrue(normalize.contains("created.addAll(missing)"))
        // Terdalam dulu (kedalaman path) + delete() yang gagal untuk
        // direktori tak-kosong, jadi isi pengguna tak pernah terhapus.
        assertTrue(body.contains("sortedByDescending"))
        assertTrue(body.contains("dir.delete()"))
    }
}
