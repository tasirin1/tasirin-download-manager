package com.tasirin.httpdownloadmanager

import com.tasirin.httpdownloadmanager.util.VolumePaths
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Penjaga keputusan umpan balik Simpan per kategori folder (issue #1931,
 * residu #1902 lintas kategori).
 *
 * Latar: Simpan menilai sebab gagal dengan OR lintas kategori — satu
 * kegagalan sekunder (mis. Galeri di /storage/ABCD-1234/Movies tanpa
 * "All files access") membuat SELURUH Simpan jatuh ke dialog tawaran
 * izin, sehingga baris tak-sah di kategori lain (mis. Extra di
 * /storage/emulated/0/Android/data/...) tak ditandai dan tak disebut
 * sama sekali; bila dialog dibatalkan, layar tak menunjukkan baris mana
 * pun yang gagal. Efek sampingnya: path utama yang sudah menawar izin
 * di applyStoragePathRaw lalu ditawar lagi oleh cabang folder — dua
 * dialog identik bertumpuk dalam satu Simpan.
 *
 * Perbaikan: sebab gagal dinilai PER kategori lewat predikat murni
 * VolumePaths.planFolderSaveFeedback — baris tak-sah yang bukan soal
 * izin selalu ditandai di kategorinya sendiri walau kategori lain
 * menawar izin, dan tawaran izin hanya sekali per Simpan (path utama
 * yang sudah menawar menahan tawaran cabang folder). Yang dijaga di
 * sini: keputusan murninya (tujuh kasus) + wiring struktural di
 * saveSettings/applyStoragePathRaw.
 */
class FolderSaveFeedbackTest {

    private fun source(rel: String): String {
        val found = SourceLocator.findSource(rel)
        assertTrue("$rel tidak ditemukan", found != null)
        return found!!.readText()
    }

    // Buang komentar blok (/** ... */) dan baris (// ...): KDoc di atas
    // saveSettings menyebut soal izin — itu bukan pemakaian kode.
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
    // berkas terlalu longgar — offerSystemAllFilesAccess sudah dipakai di
    // tempat lain, mis. tombol izin penyimpanan dan pemilih folder).
    private fun functionBody(src: String, signature: String): String {
        val start = src.indexOf(signature)
        assertTrue("fungsi $signature tidak ditemukan", start >= 0)
        val end = src.indexOf("\n    private ", start + signature.length)
        return if (end >= 0) src.substring(start, end) else src.substring(start)
    }

    private fun settingsSource(): String = stripComments(source("src/main/java/com/tasirin/httpdownloadmanager/SettingsActivity.kt"))

    @Test
    fun `baris Extra tak sah tetap ditandai walau Galeri gagal sekunder`() {
        val feedback = VolumePaths.planFolderSaveFeedback(
            "/storage/emulated/0/Android/data/com.contoh",
            "/storage/ABCD-1234/Movies",
            true
        )
        assertTrue(feedback.offerPermission)
        assertEquals("/storage/emulated/0/Android/data/com.contoh", feedback.extraRowToMark)
        assertNull(feedback.galleryRowToMark)
    }

    @Test
    fun `baris Galeri tak sah tetap ditandai walau Extra gagal sekunder`() {
        val feedback = VolumePaths.planFolderSaveFeedback(
            "/storage/ABCD-1234/Movies",
            "/storage/emulated/0/Android/data/com.contoh",
            true
        )
        assertTrue(feedback.offerPermission)
        assertNull(feedback.extraRowToMark)
        assertEquals("/storage/emulated/0/Android/data/com.contoh", feedback.galleryRowToMark)
    }

    @Test
    fun `dua kategori tak sah sama sama ditandai tanpa tawaran izin`() {
        val feedback = VolumePaths.planFolderSaveFeedback(
            "/storage/emulated/0/Android/data/com.a",
            "/storage/emulated/0/Android/data/com.b",
            true
        )
        assertFalse(feedback.offerPermission)
        assertEquals("/storage/emulated/0/Android/data/com.a", feedback.extraRowToMark)
        assertEquals("/storage/emulated/0/Android/data/com.b", feedback.galleryRowToMark)
    }

    @Test
    fun `dua kegagalan sekunder hanya menawar izin tanpa menandai`() {
        val feedback = VolumePaths.planFolderSaveFeedback(
            "/storage/ABCD-1234/Movies",
            "/storage/ABCD-1234/Photos",
            true
        )
        assertTrue(feedback.offerPermission)
        assertNull(feedback.extraRowToMark)
        assertNull(feedback.galleryRowToMark)
    }

    @Test
    fun `kegagalan sekunder ditandai bila izin sudah ada`() {
        val feedback = VolumePaths.planFolderSaveFeedback(
            "/storage/ABCD-1234/Movies",
            null,
            false
        )
        assertFalse(feedback.offerPermission)
        assertEquals("/storage/ABCD-1234/Movies", feedback.extraRowToMark)
        assertNull(feedback.galleryRowToMark)
    }

    @Test
    fun `tak ada kegagalan tak ada umpan balik`() {
        val feedback = VolumePaths.planFolderSaveFeedback(null, null, true)
        assertFalse(feedback.offerPermission)
        assertNull(feedback.extraRowToMark)
        assertNull(feedback.galleryRowToMark)
    }

    @Test
    fun `predikat volume sekunder hanya mengenali segmen non emulated`() {
        assertTrue(VolumePaths.isSecondaryVolumePath("/storage/ABCD-1234/Movies"))
        assertTrue(VolumePaths.isSecondaryVolumePath("  /storage/ABCD-1234/Movies  "))
        assertFalse(VolumePaths.isSecondaryVolumePath("/storage/emulated/0/Android/data/com.contoh"))
        assertFalse(VolumePaths.isSecondaryVolumePath("/storage/emulated/0/Download"))
        assertFalse(VolumePaths.isSecondaryVolumePath("/data/data/com.contoh"))
    }

    @Test
    fun `Simpan memakai keputusan per kategori bukan OR lintas kategori`() {
        val body = functionBody(settingsSource(), "private suspend fun saveSettings")
        assertTrue(body.contains("planFolderSaveFeedback("))
        assertTrue(body.contains("extraRowToMark"))
        assertTrue(body.contains("galleryRowToMark"))
        assertFalse(body.contains("val secondaryFailed"))
    }

    @Test
    fun `Simpan tak menawar izin kedua bila path utama sudah menawar`() {
        val body = functionBody(settingsSource(), "private suspend fun saveSettings")
        assertTrue(body.contains("mainOffered"))
        assertTrue(body.contains("feedback.offerPermission && !mainOffered"))
    }

    @Test
    fun `path utama melaporkan bila ia sudah menawar izin`() {
        val body = functionBody(settingsSource(), "private suspend fun applyStoragePathRaw")
        assertTrue(body.contains("): Boolean"))
        assertTrue(body.contains("return true"))
    }
}
