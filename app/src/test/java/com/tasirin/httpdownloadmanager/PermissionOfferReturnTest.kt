package com.tasirin.httpdownloadmanager

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Penjaga struktural tindak lanjut tombol OK pada dialog tawaran izin
 * "All files access" saat Simpan (issue #2118).
 *
 * Latar: kedua dialog Simpan (cabang folder #1970, path utama #2013)
 * hanya menandai baris Extra yang gagal karena izin lewat onCancel —
 * tombol OK hanya membuka halaman sistem tanpa penandaan apa pun, dan
 * onResume tak menandai ulang. Sesudah memberi izin lewat dialog
 * Simpan, baris Extra itu tetap tak bertanda merah dan tetap tak
 * tersimpan; satu-satunya sinyal adalah toast sementara "Some folders
 * were not saved" yang tak menyebut baris mana. Perbaikan: OK pada
 * kedua dialog menaikkan permissionOfferAccepted; onResume lalu
 * menindaklanjutinya sekali jalan — izin kini ada berarti baris yang
 * dulu gagal karena izin kini sah dan disimpan ulang otomatis (path
 * utama + Extra + Galeri), izin tetap tak ada berarti baris ditandai
 * + disebut seperti saat dialog dibatalkan. Pengecualian Galeri
 * #2014 tetap berlaku karena penandaan ulang memakai
 * planFolderSaveFeedback yang sama dengan Simpan.
 *
 * Activity tak bisa diuji JVM tanpa Robolectric, jadi wiring-nya
 * dikunci di sini secara struktural (pola ExtraFolderAllFilesAccessTest).
 */
class PermissionOfferReturnTest {

    private fun source(rel: String): String {
        val found = SourceLocator.findSource(rel)
        assertTrue("$rel tidak ditemukan", found != null)
        return found!!.readText()
    }

    // Buang komentar blok (/** ... */) dan baris (// ...): KDoc di atas
    // handler menyebut nama fungsi — itu bukan pemakaian kode.
    private fun stripComments(src: String): String {
        val noBlock = src.replace(Regex("/\\*.*?\\*/", RegexOption.DOT_MATCHES_ALL), "")
        return noBlock.lines().joinToString("\n") { line ->
            val idx = line.indexOf("//")
            if (idx >= 0) line.substring(0, idx) else line
        }
    }

    // Badan satu anggota: dari tanda tangannya sampai anggota
    // berikutnya di indentasi yang sama (pola DialogListItemTest:
    // contains di seluruh berkas terlalu longgar — mis.
    // markCancelledPermissionRows sudah dipakai jalur batal).
    private fun memberBody(src: String, signature: String): String {
        val start = src.indexOf(signature)
        assertTrue("anggota $signature tidak ditemukan", start >= 0)
        val from = start + signature.length
        val ends = listOf("\n    private ", "\n    override ", "\n    internal ", "\n    public ")
            .map { src.indexOf(it, from) }
            .filter { it >= 0 }
        val end = ends.minOrNull()
        return if (end != null) src.substring(start, end) else src.substring(start)
    }

    private fun settingsSource(): String =
        stripComments(source("src/main/java/com/tasirin/httpdownloadmanager/SettingsActivity.kt"))

    private fun countOccurrences(haystack: String, needle: String): Int =
        haystack.split(needle).size - 1

    @Test
    fun `onResume menindaklanjuti tawaran izin Simpan`() {
        val body = memberBody(settingsSource(), "override fun onResume()")
        assertTrue(body.contains("handlePermissionOfferReturn()"))
    }

    @Test
    fun `tombol OK dialog tawaran memanggil onConfirm hanya bila halaman sistem terbuka`() {
        val src = settingsSource()
        val body = memberBody(src, "private fun offerSystemAllFilesAccess(")
        assertTrue(body.contains("Permissions.requestAllFilesAccess(this)"))
        assertTrue(body.contains("onConfirm?.invoke()"))
        // onConfirm hanya jalan bila halaman terbuka (bukan di cabang
        // gagal-buka yang menampilkan toast): pemanggilan wajib berada
        // di dalam cabang if yang sama dengan requestAllFilesAccess.
        val requestIdx = body.indexOf("if (Permissions.requestAllFilesAccess(this))")
        assertTrue(requestIdx >= 0)
        val confirmIdx = body.indexOf("onConfirm?.invoke()")
        assertTrue(confirmIdx > requestIdx)
        // Urutan parameter dijaga (onConfirm sebelum onCancel) supaya
        // trailing lambda di pemanggil lama tetap terikat ke onCancel.
        val signature = src.substring(
            src.indexOf("private fun offerSystemAllFilesAccess("),
            src.indexOf(") {", src.indexOf("private fun offerSystemAllFilesAccess("))
        )
        assertTrue(signature.indexOf("onConfirm") >= 0)
        assertTrue(signature.indexOf("onCancel") >= 0)
        assertTrue(signature.indexOf("onConfirm") < signature.indexOf("onCancel"))
    }

    @Test
    fun `kedua dialog Simpan menandai OK ditekan`() {
        val src = settingsSource()
        // Cabang folder (di saveSettings) dan path utama (di
        // applyStoragePathRaw) masing-masing satu — tidak boleh ada
        // dialog lain yang menaikkan bendera ini.
        assertEquals(
            1,
            countOccurrences(
                memberBody(src, "private suspend fun saveSettings"),
                "onConfirm = { permissionOfferAccepted = true }"
            )
        )
        assertEquals(
            1,
            countOccurrences(
                memberBody(src, "private suspend fun applyStoragePathRaw"),
                "onConfirm = { permissionOfferAccepted = true }"
            )
        )
        assertEquals(
            2,
            countOccurrences(src, "permissionOfferAccepted = true")
        )
    }

    @Test
    fun `feedback tawaran izin disimpan untuk kedua dialog`() {
        val body = memberBody(settingsSource(), "private suspend fun saveSettings")
        // Dulu hanya bila path utama sudah menawar (mainOffered) —
        // jalur OK cabang folder jadi tak punya apa pun untuk diolah
        // di onResume. Kini disimpan bila ada tawaran izin, dari
        // dialog mana pun tawaran itu datang.
        assertTrue(body.contains("if (feedback.offerPermission) mainOfferFeedback = feedback"))
        assertFalse(body.contains("if (mainOffered) mainOfferFeedback = feedback"))
    }

    @Test
    fun `bendera OK direset di awal tiap Simpan`() {
        val body = memberBody(settingsSource(), "private suspend fun saveSettings")
        assertTrue(body.contains("permissionOfferAccepted = false"))
    }

    @Test
    fun `kembali dengan izin menyimpan ulang, kembali tanpa izin menandai seperti batal`() {
        val body = memberBody(settingsSource(), "private fun handlePermissionOfferReturn()")
        assertTrue(body.contains("if (!permissionOfferAccepted) return"))
        // #2141: tak ada lagi early-return mentah pada feedback null —
        // cabang path-utama-saja (feedback null + tawaran utama
        // tertunda) ditindak di cabangnya sendiri.
        assertTrue(body.contains("val feedback = mainOfferFeedback"))
        assertFalse(body.contains("val feedback = mainOfferFeedback ?: return"))
        assertTrue(body.contains("if (!mainPathOfferPending) return"))
        assertTrue(body.contains("hasFullStorageAccess()"))
        assertTrue(body.contains("retryPendingFolderSaveAfterGrant()"))
        assertTrue(body.contains("markCancelledPermissionRows(feedback)"))
        assertTrue(body.contains("markMainPathPermissionDenied()"))
    }

    @Test
    fun `penanda tawaran dikonsumsi sekali jalan di onResume`() {
        val body = memberBody(settingsSource(), "private fun handlePermissionOfferReturn()")
        // Tiga kali masing-masing cabang konsumsi: path-utama-saja
        // (#2141), feedback tak-menawar, dan jalur utama — bila
        // dibiarkan, onResume berikut bisa menyimpan-ulang nilai
        // kolom yang sudah diedit pengguna tanpa Simpan.
        assertEquals(3, countOccurrences(body, "permissionOfferAccepted = false"))
        assertEquals(2, countOccurrences(body, "mainOfferFeedback = null"))
        assertEquals(3, countOccurrences(body, "mainPathOfferPending = false"))
    }

    @Test
    fun `batal dialog tawaran izin path utama menandai kolom utama`() {
        // #2176: onCancel dulu hanya menaikkan mainOfferCancelled +
        // menandai lewat mainOfferFeedback — yang hanya berisi baris
        // Extra/Galeri (galleryPermissionRow selalu null); bila
        // keduanya sah, batal tak meninggalkan jejak di kolom utama.
        // Kini kolom utama ditandai langsung lewat
        // markMainPathPermissionDenied (error + toast yang menyebut
        // pathnya), sejajar #1970/#2013 untuk baris Extra/Galeri.
        val body = memberBody(settingsSource(), "private suspend fun applyStoragePathRaw")
        assertTrue(body.contains("mainOfferCancelled = true"))
        assertTrue(body.contains("markMainPathPermissionDenied()"))
        val cancelIdx = body.indexOf("mainOfferCancelled = true")
        val markIdx = body.indexOf("markMainPathPermissionDenied()")
        assertTrue(cancelIdx >= 0 && markIdx > cancelIdx)
    }

    @Test
    fun `tawaran izin path utama dicatat dan direset tiap Simpan`() {
        // #2141: feedback cabang folder tak pernah dihitung bila hanya
        // path utama yang gagal, jadi tawaran dialog utama butuh
        // penandanya sendiri untuk onResume.
        val applyBody = memberBody(settingsSource(), "private suspend fun applyStoragePathRaw")
        assertTrue(applyBody.contains("mainPathOfferPending = true"))
        val saveBody = memberBody(settingsSource(), "private suspend fun saveSettings")
        assertTrue(saveBody.contains("mainPathOfferPending = false"))
    }

    @Test
    fun `penanda kolom utama menandai error dan menyebut barisnya`() {
        // #2141: penolakan izin path utama dulu tanpa penanda apa pun
        // (berbeda dengan baris Extra lewat markCancelledPermissionRows).
        // Cerminnya untuk kolom utama: error pada input + toast yang
        // menyebut nilai barisnya, dan dibersihkan saat kolom ditulis
        // ulang dari prefs.
        val body = memberBody(settingsSource(), "private fun markMainPathPermissionDenied()")
        assertTrue(body.contains("findViewById<EditText>(R.id.input_storage_path)"))
        assertTrue(body.contains("input.error = getString(R.string.storage_text_folder_invalid_row, raw)"))
        assertTrue(body.contains("Toast.makeText("))
        val refreshBody = memberBody(settingsSource(), "private fun refreshActiveStorageUi()")
        assertTrue(refreshBody.contains("input.error = null"))
    }

    @Test
    fun `simpan ulang membaca nilai kolom kini dan memakai izin penuh`() {
        val body = memberBody(settingsSource(), "private suspend fun retryPendingFolderSaveAfterGrant()")
        assertTrue(body.contains("folderInputValues(R.id.extra_folders_container)"))
        assertTrue(body.contains("folderInputValues(R.id.gallery_folders_container)"))
        assertTrue(body.contains("normalizeFolderPaths("))
        assertTrue(body.contains("hasFullStorageAccess()"))
        assertTrue(body.contains("StoragePrefs.setExtraFolders("))
        assertTrue(body.contains("StoragePrefs.setGalleryFolders("))
    }

    @Test
    fun `simpan ulang ikut mencoba path utama dan menegakkan sukses penuh`() {
        val body = memberBody(settingsSource(), "private suspend fun retryPendingFolderSaveAfterGrant()")
        assertTrue(body.contains("applyStoragePathRaw("))
        assertTrue(body.contains("R.string.settings_saved"))
    }

    @Test
    fun `simpan ulang tidak mengklaim Settings saved bila hanya path utama yang gagal`() {
        // #2142: cabang sukses retry dulu menampilkan settings_saved
        // tanpa memeriksa mainPathSaveFailed yang dinaikkan
        // applyStoragePathRaw — dua toast bertentangan, pengguna
        // mengira semua tersimpan. Kini penanda direset sebelum retry
        // menilai ulang, dan kegagalan path utama menutup retry dengan
        // toast folders-not-saved seperti rantai akhir saveSettings.
        val body = memberBody(settingsSource(), "private suspend fun retryPendingFolderSaveAfterGrant()")
        assertTrue(body.contains("mainPathSaveFailed = false"))
        assertTrue(body.contains("R.string.settings_folders_not_saved"))
        val foldersIdx = body.indexOf("settings_folders_not_saved")
        val savedIdx = body.indexOf("R.string.settings_saved")
        assertTrue(foldersIdx >= 0 && savedIdx >= 0 && foldersIdx < savedIdx)
        val resetIdx = body.indexOf("mainPathSaveFailed = false")
        val applyIdx = body.indexOf("applyStoragePathRaw(")
        assertTrue(resetIdx >= 0 && applyIdx >= 0 && resetIdx < applyIdx)
    }

    @Test
    fun `tawaran izin path utama hanya bila admission lolos dengan akses penuh`() {
        // #2142: dialog izin dulu ditawarkan untuk path apa pun di
        // volume sekunder — termasuk subtree Android/ yang ditolak
        // admission apa pun izinnya, sehingga pengguna memutar ke
        // halaman sistem tanpa hasil lalu retry tetap gagal. Kini
        // tawaran memakai cek murni yang sama dengan
        // planFolderSaveFeedback: admission dengan akses penuh.
        val body = memberBody(settingsSource(), "private suspend fun applyStoragePathRaw")
        assertTrue(body.contains("ServerSecurity.isUserFolderPathAllowed("))
        assertTrue(body.contains("VolumePaths.normalizeLexically("))
        assertTrue(body.contains("fullAccess = true"))
    }

    @Test
    fun `simpan ulang membekukan baris dan membaca snapshot sebelum hop IO`() {
        // #2143: retry dulu membaca mainRaw sebelum hop IO
        // applyStoragePathRaw tetapi extraRaws/galleryRaws baru
        // sesudahnya — ketikan di baris Extra selama hop ikut
        // tersimpan tanpa Simpan — dan tak pernah membekukan baris
        // atau menyalakan savingSettings, sehingga Simpan biasa pun
        // bisa ditekan bersamaan retry. Kini cermin wireSave: beku +
        // kunci di awal, join hasil pemilih yang masih resolving,
        // lalu SEMUA nilai mentah dibaca sebelum hop pertama, dan
        // beku dilepas di finally.
        val body = memberBody(settingsSource(), "private suspend fun retryPendingFolderSaveAfterGrant()")
        assertTrue(body.contains("setFolderRowsEnabled(false)"))
        assertTrue(body.contains("savingSettings = true"))
        val mainIdx = body.indexOf("val mainRaw = ")
        val extraIdx = body.indexOf("folderInputValues(R.id.extra_folders_container)")
        val galleryIdx = body.indexOf("folderInputValues(R.id.gallery_folders_container)")
        val applyIdx = body.indexOf("applyStoragePathRaw(")
        assertTrue(mainIdx >= 0 && extraIdx >= 0 && galleryIdx >= 0 && applyIdx >= 0)
        assertTrue(extraIdx < applyIdx && galleryIdx < applyIdx)
        val joinIdx = body.indexOf("for (job in extraFolderPickerJobs.toList()) job.join()")
        assertTrue(joinIdx >= 0 && joinIdx < extraIdx)
        val finallyIdx = body.indexOf("} finally {")
        assertTrue(finallyIdx >= 0)
        assertTrue(body.indexOf("setFolderRowsEnabled(true)", finallyIdx) >= 0)
        assertTrue(body.indexOf("savingSettings = false", finallyIdx) >= 0)
    }

    @Test
    fun `simpan ulang berjalan NonCancellable seperti Simpan utama`() {
        // #2177: retry dulu diluncurkan tanpa NonCancellable, padahal
        // Simpan utama dilindungi (pola #902/#823) — Back di antara
        // hop IO meninggalkan sebagian kategori tertulis tanpa sinyal.
        // Kini join + apply + tulis IO ketiganya berada di dalam
        // withContext(NonCancellable); umpan balik toast sesudahnya
        // sengaja tetap di luar (hanya UI, bukan tulis).
        val body = memberBody(settingsSource(), "private suspend fun retryPendingFolderSaveAfterGrant()")
        val nonCancellableIdx = body.indexOf("withContext(NonCancellable)")
        val joinIdx = body.indexOf("for (job in extraFolderPickerJobs.toList()) job.join()")
        val applyIdx = body.indexOf("applyStoragePathRaw(")
        val ioIdx = body.indexOf("withContext(Dispatchers.IO)")
        assertTrue(nonCancellableIdx >= 0 && joinIdx > nonCancellableIdx)
        assertTrue(applyIdx > nonCancellableIdx && ioIdx > nonCancellableIdx)
    }

    @Test
    fun `simpan ulang menandai baris yang tetap gagal lewat penilai yang sama`() {
        val body = memberBody(settingsSource(), "private suspend fun retryPendingFolderSaveAfterGrant()")
        // Penilai yang sama dengan Simpan (planFolderSaveFeedback) —
        // inilah yang menjaga pengecualian Galeri #2014: Galeri selalu
        // ditandai langsung, bukan ditahan menunggu izin.
        assertTrue(body.contains("planFolderSaveFeedback("))
        assertTrue(body.contains("markInvalidFolderRow("))
        assertTrue(body.contains("clearInvalidFolderRowErrors("))
    }

    @Test
    fun `simpan ulang menunggu Simpan asal sebelum mengklaim kunci`() {
        // Issue #2482: kembali dari halaman izin bisa mendarat
        // selagi Simpan asal masih berjalan; retry yang langsung
        // menaikkan savingSettings berjalan paralel dengannya dan
        // finally yang selesai duluan melepas kunci selagi yang
        // lain masih jalan. Retry wajib menunggu kunci bebas dulu,
        // baru mengklaimnya.
        val body = memberBody(settingsSource(), "private suspend fun retryPendingFolderSaveAfterGrant()")
        val waitIdx = body.indexOf("while (savingSettings) delay(50L)")
        val claimIdx = body.indexOf("savingSettings = true")
        assertTrue(waitIdx >= 0 && claimIdx > waitIdx)
    }

    @Test
    fun `tawaran izin tertahan dialog lain diantrekan bukan batal`() {
        // Issue #2696: showOnce null berarti dialog Settings
        // lain sedang tampil, bukan pengguna menekan Cancel.
        val src = settingsSource()
        val start = src.indexOf("private fun offerSystemAllFilesAccess")
        assertTrue(start >= 0)
        val body = src.substring(
            start, src.indexOf("private fun markCancelledPermissionRows", start)
        )
        assertTrue(body.contains("pendingDialogRetries.add"))
        assertTrue(!body.contains(".showOnce() ?: onCancel"))
        assertTrue(src.contains("pendingDialogRetries.removeFirstOrNull()"))
    }
}
