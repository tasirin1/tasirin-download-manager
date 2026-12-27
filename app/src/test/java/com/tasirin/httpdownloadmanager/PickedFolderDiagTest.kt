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
        // #2247: panggilan tawaran izin multi-baris (argumen di baris
        // sendiri sejak #1849), jadi dicocokkan per bagian, bukan
        // satu baris utuh (pola tes #2243 di berkas ini).
        val offer = body.indexOf("offerSystemAllFilesAccess(")
        assertTrue(offer >= 0)
        val offerArg = body.indexOf("R.string.storage_pick_needs_all_files", offer)
        assertTrue(offerArg in offer..offer + 120)
    }

    @Test
    fun `tautan putus di pemilih jatuh ke dialog diagnostik, bukan tawaran izin (issue #2243)`() {
        // Jalur Simpan sudah benar sejak #2210 (tautan putus "tak
        // pernah soal izin"); cabang pemilih ini yang tertinggal —
        // penjaga isDanglingSymlinkPath wajib duduk SEBELUM tawaran
        // izin, dan jalurnya ke dialog diagnostik, bukan ke offer.
        // Panggilan tawaran izin multi-baris (argumen di baris
        // sendiri sejak #1849), jadi dicocokkan per bagian, bukan
        // satu baris utuh.
        val body = functionBody(settingsSource(), "private fun onExtraFolderPicked")
        val dangling = body.indexOf("ServerSecurity.isDanglingSymlinkPath(resolved.path)")
        assertTrue(dangling >= 0)
        val offer = body.indexOf("offerSystemAllFilesAccess(", dangling)
        assertTrue(offer > dangling)
        val offerArg = body.indexOf("R.string.storage_pick_needs_all_files", offer)
        assertTrue(offerArg in offer..offer + 120)
        val diag = body.indexOf("showPickedFolderDiag(", dangling)
        assertTrue(diag >= 0 && diag < offer)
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
            // Bentuk blok (drain dulu, issue #3061) sama sahnya
            // dengan bentuk satu baris: penjaga sesudah hop IO.
            val guard = body.indexOf("if (isFinishing || isDestroyed)")
            assertTrue(hop >= 0 && guard > hop)
        }
        val guardChooser = chooser.indexOf("if (isFinishing || isDestroyed)")
        assertTrue(guardChooser < chooser.indexOf(".show()"))
    }

    @Test
    fun `pemilih memakai pemetaan volume API sebelum menilai folder (issue #1850 tahap 2)`() {
        val body = functionBody(settingsSource(), "private fun onExtraFolderPicked")
        assertTrue(body.contains("resolvePickedVolume("))
        assertTrue(body.contains("VolumePaths.volumeSegmentOfPath("))
        assertTrue(body.contains("VolumePaths.relativeOfPath("))
        assertTrue(body.contains("VolumePaths.classifyUnseenFolder("))
    }

    @Test
    fun `volume tak ter-mount menampilkan dialog cabut-pasang (issue #1850 tahap 2)`() {
        val body = functionBody(settingsSource(), "private fun onExtraFolderPicked")
        assertTrue(body.contains("UnseenFolderCause.NOT_MOUNTED"))
        assertTrue(body.contains("showVolumeNotMountedDialog("))
        val dialog = functionBody(settingsSource(), "private fun showVolumeNotMountedDialog")
        assertTrue(dialog.contains("R.string.storage_pick_vol_not_mounted_title"))
        assertTrue(dialog.contains("R.string.storage_pick_vol_not_mounted"))
    }

    @Test
    fun `volume hantu yang terlihat direktori ditolak dialog tak-ter-mount di jalur isDir (issue #2065)`() {
        // Celah issue: dialog showVolumeNotMountedDialog hanya hidup di
        // cabang !isDir, sementara sinyal volumeMounted=false sudah
        // dihitung tapi terbuang di jalur isDir=true. Gerbang baru
        // harus duduk sesudah cabang !isDir dan sebelum setText —
        // di sanalah hasil pilih hantu dulu lolos tanpa peringatan.
        val body = functionBody(settingsSource(), "private fun onExtraFolderPicked")
        val gate = body.indexOf("VolumePaths.shouldAcceptPickedFolder(")
        assertTrue(gate >= 0)
        assertTrue(body.indexOf("showVolumeNotMountedDialog(", gate) >= 0)
        val notDirBranch = body.indexOf("if (!resolved.isDir)")
        assertTrue(notDirBranch >= 0 && gate > notDirBranch)
        val setText = body.indexOf("input.setText(resolved.path)")
        assertTrue(setText >= 0 && gate < setText)
        // Gerbang memakai sinyal yang sama dengan cabang !isDir, bukan
        // vonis baru yang berpisah: volumeMounted dari PickedResolution.
        assertTrue(body.substring(gate, gate + 120).contains("resolved.volumeMounted"))
    }

    @Test
    fun `volume ter-mount tapi tak terlihat menampilkan dialog restart (issue #1850 tahap 2)`() {
        val body = functionBody(settingsSource(), "private fun onExtraFolderPicked")
        assertTrue(body.contains("UnseenFolderCause.MOUNT_NOT_VISIBLE"))
        assertTrue(body.contains("showVolumeRestartDialog("))
        assertTrue(body.contains("UnseenFolderCause.FOLDER_NOT_VISIBLE"))
        val dialog = functionBody(settingsSource(), "private fun showVolumeRestartDialog")
        assertTrue(dialog.contains("R.string.storage_pick_vol_restart_title"))
        assertTrue(dialog.contains("R.string.storage_pick_vol_restart"))
    }

    @Test
    fun `resolvePickedVolume memakai StorageManager dengan guard API 24 (issue #1850 tahap 2)`() {
        val body = functionBody(settingsSource(), "private fun resolvePickedVolume")
        assertTrue(body.contains("Build.VERSION_CODES.N"))
        assertTrue(body.contains("StorageManager::class.java"))
        assertTrue(body.contains("storageVolumes"))
        assertTrue(body.contains("MEDIA_MOUNTED"))
        assertTrue(body.contains(".directory"))
        // StorageVolume.directory (getDirectory) baru API 30 — tanpa
        // guard R, lint NewApi gagal (CI 5f33f662): guard N saja tak cukup.
        assertTrue(body.contains("Build.VERSION_CODES.R"))
    }

    @Test
    fun `string dialog volume berbahasa Inggris (issue #1850 tahap 2)`() {
        val xml = source("src/main/res/values/strings.xml")
        assertTrue(xml.contains("name=\"storage_pick_vol_not_mounted_title\""))
        assertTrue(xml.contains("name=\"storage_pick_vol_not_mounted\""))
        assertTrue(xml.contains("name=\"storage_pick_vol_restart_title\""))
        assertTrue(xml.contains("name=\"storage_pick_vol_restart\""))
        assertTrue(xml.contains("Drive not mounted"))
        assertTrue(xml.contains("Drive mounted but not visible yet"))
        assertTrue(xml.contains("Tree ID: %1\$s"))
        assertTrue(xml.contains("Path: %2\$s"))
    }
}
