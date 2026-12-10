package com.tasirin.httpdownloadmanager

import com.tasirin.httpdownloadmanager.remote.ServerSecurity
import com.tasirin.httpdownloadmanager.util.VolumePaths
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Penjaga struktural penawaran "All files access" saat folder USB/SD
 * yang dipilih tak terlihat aplikasi (issue #1849).
 *
 * Latar: pemilik memilih Download di "Drive USB ADATA SU" lewat pemilih
 * folder (v1.2.377, rekaman 8 Des 13:53 WIB) — izin SAF diberikan, tapi
 * baris tetap kosong dengan toast "Path is not valid or not a folder".
 * Toast itu cabang File(path).isDirectory == false di onExtraFolderPicked,
 * bukan cabang admission: path hasil konversi lolos validator, tapi tak
 * terlihat lewat java.io.File tanpa MANAGE_EXTERNAL_STORAGE (izin URI SAF
 * tidak memberi akses File). Perbaikan: di titik gagal itu — dan di
 * Simpan untuk path volume sekunder yang gagal — tawarkan halaman izin
 * sistem lewat offerSystemAllFilesAccess, bukan toast generik. Toast
 * generik hanya untuk path yang memang tak valid di Simpan/path utama;
 * di pemilih, cabang izin-sudah-ada kini menampilkan dialog diagnostik
 * berisi tree ID + path (issue #1850), karena dugaan izin gugur di
 * v1.2.379. Yang dijaga di sini: konversi tree ID USB terbukti benar
 * (hipotesis kedua gugur), admission lolos, dan ketiga titik gagal
 * memanggil penawaran izin dengan pesan sebabnya.
 */
class ExtraFolderAllFilesAccessTest {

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
    fun `tree ID USB pemilik diubah ke path yang benar`() {
        assertEquals(
            "/storage/F311-15F1/Download",
            VolumePaths.treeDocumentIdToPath("F311-15F1:Download")
        )
        assertEquals(
            "/storage/F311-15F1/Download",
            VolumePaths.treeDocumentIdToPath("F311-15F1:Download/")
        )
    }

    @Test
    fun `path USB pemilik lolos admission validator`() {
        assertTrue(ServerSecurity.isUserFolderPathAllowed("/storage/F311-15F1/Download"))
    }

    @Test
    fun `pemilih folder menawarkan All files access saat isDirectory gagal`() {
        val body = functionBody(settingsSource(), "private fun onExtraFolderPicked")
        assertTrue(body.contains("Permissions.needsAllFilesAccess(this@SettingsActivity)"))
        // #2247: panggilan tawaran izin multi-baris (argumen di baris
        // sendiri sejak #1849), jadi dicocokkan per bagian, bukan
        // satu baris utuh (pola tes #2243).
        val offer = body.indexOf("offerSystemAllFilesAccess(")
        assertTrue(offer >= 0)
        val offerArg = body.indexOf("R.string.storage_pick_needs_all_files", offer)
        assertTrue(offerArg in offer..offer + 120)
        // #1850: toast generik di cabang izin-sudah-ada diganti dialog
        // diagnostik (tree ID + path) — dugaan izin gugur di v1.2.379.
        assertTrue(body.contains("showPickedFolderDiag("))
    }

    @Test
    fun `Simpan menawarkan All files access untuk volume sekunder yang gagal`() {
        val body = functionBody(settingsSource(), "private suspend fun saveSettings")
        // #1931: penilaian volume sekunder pindah ke
        // VolumePaths.planFolderSaveFeedback — Simpan hanya memakai
        // keputusannya (feedback.offerPermission) dan menahan tawaran
        // bila path utama sudah menawar (mainOffered).
        assertTrue(body.contains("planFolderSaveFeedback("))
        assertTrue(body.contains("Permissions.needsAllFilesAccess(this)"))
        assertTrue(body.contains("feedback.offerPermission && !mainOffered"))
        // #2118: pemanggilan kini multi-baris dengan onConfirm, jadi
        // nama panggil dan pesan ditegaskan terpisah (bukan satu
        // literal satu baris seperti dulu).
        assertTrue(body.contains("offerSystemAllFilesAccess("))
        assertTrue(body.contains("R.string.storage_pick_needs_all_files"))
        assertTrue(body.contains("R.string.storage_text_folder_invalid"))
        val planner = functionBody(source("src/main/java/com/tasirin/httpdownloadmanager/util/VolumePaths.kt"), "fun planFolderSaveFeedback(")
        assertTrue(planner.contains("isSecondaryVolumePath(extraFailedRaw)"))
        assertTrue(planner.contains("isSecondaryVolumePath(galleryFailedRaw)"))
    }

    @Test
    fun `Simpan menilai sebab gagal dari baris yang gagal, bukan sembarang baris`() {
        val body = functionBody(settingsSource(), "private suspend fun saveSettings")
        // #1902: daftar campuran path sekunder sah + path tak sah lain
        // (mis. /storage/emulated/0/Android) dulu selalu jatuh ke
        // penawaran izin karena penilai memakai any atas SELURUH baris
        // mentah — baris yang benar-benar salah tak pernah ditunjuk.
        // Kini penilai memakai baris pertama yang gagal
        // (extraFailedRaw/galleryFailedRaw dari normalizeFolderPaths #1885).
        // #1931: penilai per baris gagal itu kini hidup di
        // planFolderSaveFeedback — Simpan meneruskan baris pertama yang
        // gagal per kategori ke sana, bukan menilai sendiri.
        assertTrue(body.contains("planFolderSaveFeedback("))
        assertTrue(body.contains("extraFailedRaw"))
        assertTrue(body.contains("galleryFailedRaw"))
        val planner = functionBody(source("src/main/java/com/tasirin/httpdownloadmanager/util/VolumePaths.kt"), "fun planFolderSaveFeedback(")
        assertTrue(planner.contains("isSecondaryVolumePath(extraFailedRaw)"))
        assertTrue(planner.contains("isSecondaryVolumePath(galleryFailedRaw)"))
        assertFalse(body.contains("extraRaws.any { isSecondaryVolumePath(it) }"))
        assertFalse(body.contains("galleryRaws.any { isSecondaryVolumePath(it) }"))
    }

    @Test
    fun `string penawaran memakai bahasa Inggris dan menyebut izinnya`() {
        val xml = source("src/main/res/values/strings.xml")
        assertTrue(xml.contains("name=\"storage_pick_needs_all_files\""))
        assertTrue(xml.contains("All files access"))
    }
}
