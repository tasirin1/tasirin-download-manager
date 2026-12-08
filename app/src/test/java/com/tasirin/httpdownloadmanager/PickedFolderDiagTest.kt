package com.tasirin.httpdownloadmanager

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Penjaga struktural dialog diagnostik kegagalan pemilih folder
 * (issue #1850, tahap 1: diagnostik).
 *
 * Latar: dugaan izin dari #1849 gugur — pemilik sudah v1.2.379 dan
 * "All files access" sudah diberikan, tetapi uji ulang 14:36 WIB tetap
 * gagal dengan toast generik saat memilih Download di "Drive USB
 * ADATA SU". Jadi needsAllFilesAccess() sudah false, tetapi
 * File(path).isDirectory tetap false. Tanpa nilai persis yang dihitung
 * aplikasi (tree ID SAF + path hasil konversi), akar masalahnya hanya
 * tebakan: segmen volume tree ID bisa berbeda dari nama mount, atau
 * mount-nya yang tak ada. Yang dijaga di sini: cabang izin-sudah-ada
 * di onExtraFolderPicked menampilkan dialog diagnostik berisi kedua
 * nilai itu (bukan toast generik), dan cabang penawaran izin #1849
 * tetap utuh.
 */
class PickedFolderDiagTest {

    private fun source(rel: String): String {
        val found = SourceLocator.findSource(rel)
        assertTrue("$rel tidak ditemukan", found != null)
        return found!!.readText()
    }

    // Buang komentar blok (/** ... */) dan baris (// ...): KDoc di atas
    // onExtraFolderPicked menyebut soal izin — itu bukan pemakaian kode.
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
    // berkas terlalu longgar — needsAllFilesAccess sudah dipakai di tempat
    // lain, mis. tombol izin penyimpanan dan saklar Full access).
    private fun functionBody(src: String, signature: String): String {
        val start = src.indexOf(signature)
        assertTrue("fungsi $signature tidak ditemukan", start >= 0)
        val end = src.indexOf("\n    private ", start + signature.length)
        return if (end >= 0) src.substring(start, end) else src.substring(start)
    }

    private fun settingsSource(): String =
        stripComments(source("src/main/java/com/tasirin/httpdownloadmanager/SettingsActivity.kt"))

    @Test
    fun `cabang izin-sudah-ada menampilkan dialog diagnostik, bukan toast generik`() {
        val body = functionBody(settingsSource(), "private fun onExtraFolderPicked")
        assertTrue(body.contains("showPickedFolderDiag("))
        assertFalse(body.contains("R.string.storage_text_folder_invalid"))
    }

    @Test
    fun `cabang penawaran izin #1849 tetap utuh di pemilih`() {
        val body = functionBody(settingsSource(), "private fun onExtraFolderPicked")
        assertTrue(body.contains("Permissions.needsAllFilesAccess(this@SettingsActivity)"))
        assertTrue(body.contains("offerSystemAllFilesAccess(R.string.storage_pick_needs_all_files)"))
    }

    @Test
    fun `dialog diagnostik menampilkan tree ID dan path hasil konversi`() {
        val body = functionBody(settingsSource(), "private fun showPickedFolderDiag")
        assertTrue(body.contains("R.string.storage_pick_diag_title"))
        assertTrue(body.contains("R.string.storage_pick_diag_unseen"))
        assertTrue(body.contains("setPositiveButton(R.string.ok"))
    }

    @Test
    fun `string diagnostik berbahasa Inggris dengan dua placeholder`() {
        val xml = source("src/main/res/values/strings.xml")
        assertTrue(xml.contains("name=\"storage_pick_diag_title\""))
        assertTrue(xml.contains("name=\"storage_pick_diag_unseen\""))
        assertTrue(xml.contains("Tree ID: %1\$s"))
        assertTrue(xml.contains("Path: %2\$s"))
    }

    @Test
    fun `penjaga activity hancur sesudah hop IO di kedua pemilih folder`() {
        // Issue #1868: pola #300 — dialog/setText sesudah withContext IO
        // wajib didahului penjaga isFinishing/isDestroyed, sebelum
        // show() pertama di jalurnya.
        val src = settingsSource()
        val chooser = functionBody(src, "private fun showVolumeChooser")
        val picked = functionBody(src, "private fun onExtraFolderPicked")
        for (body in listOf(chooser, picked)) {
            val hop = body.indexOf("withContext(Dispatchers.IO)")
            val guard = body.indexOf("if (isFinishing || isDestroyed) return@launch")
            assertTrue(hop >= 0 && guard > hop)
        }
        val guardChooser = chooser.indexOf("if (isFinishing || isDestroyed) return@launch")
        assertTrue(guardChooser < chooser.indexOf(".show()"))
    }
}
