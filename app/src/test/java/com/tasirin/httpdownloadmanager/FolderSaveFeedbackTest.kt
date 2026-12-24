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
 *
 * Issue #1970 (dua celah sesudah #1931): (a) baris yang gagal KARENA
 * izin ditahan selama dialog ditawarkan, lalu hilang tanpa jejak bila
 * dialog dibatalkan — kini baris itu disimpan sebagai *PermissionRow
 * dan ditandai (+ toast) lewat onCancel dialog; (b) subtree Android/
 * di volume sekunder dikira soal izin padahal admission menolaknya
 * walau akses penuh ada — kini sebab gagal dinilai lewat admission
 * dengan akses penuh, jadi baris begitu ditandai, bukan ditawari
 * dialog izin.
 *
 * Issue #2013 (residu #1970): dialog izin path utama dulu ditawarkan
 * tanpa onCancel — bila dibatalkan, baris Extra/Galeri yang gagal
 * karena izin tak ditandai dan tak ada toast, karena cabang folder
 * ditekan oleh mainOffered. Kini onCancel dialog utama menandai baris
 * izin lewat feedback yang disimpan saat dihitung, atau lewat bendera
 * bila batal datang lebih dulu dari hop IO.
 *
 * Issue #2014 (residu #1970(b)/#1931): baris Galeri sekunder yang
 * gagal dulu ditahan seperti Extra sampai dialog izin dibatalkan,
 * padahal Galeri (createMissing=false) gagal dengan cara yang sama
 * persis untuk folder tak-ada/berkas dan folder yang ada tapi tak
 * terlihat tanpa izin — dan izin takkan pernah memperbaiki folder
 * Galeri yang tak ada. Salah ketik di Galeri dulu membuka dialog
 * izin yang sia-sia dan baru ditandai sesudah Simpan kedua. Kini
 * baris Galeri yang gagal selalu ditandai langsung (dialog izin
 * tetap ditawarkan untuk folder yang memang ada tapi tak terlihat);
 * Extra tak berubah karena mkdirs sesudah izin memang memperbaiki
 * folder Extra yang hilang.
 *
 * Issue #2031: baris/path yang gagal tersimpan dulu tetap ditutup
 * toast akhir "Settings saved" — rantai toast akhir hanya mengenal
 * portInvalid/pinTooShort/pinSaveFailed, padahal toast invalid dan
 * dialog izin folder sudah tampil lebih dulu. Kini kegagalan folder
 * mana pun (Extra/Galeri/path utama, termasuk yang hanya ditawari
 * izin) menggantikan toast sukses dengan pesan gagalnya sendiri,
 * seperti port (#547) dan PIN (#2017).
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
        // Issue #2014: baris Galeri yang gagal karena izin langsung
        // ditandai (bukan ditahan) — lihat KDoc kelas.
        assertEquals("/storage/ABCD-1234/Movies", feedback.galleryRowToMark)
        assertNull(feedback.galleryPermissionRow)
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
    fun `dua kegagalan sekunder menawar izin dan Galeri langsung ditandai`() {
        val feedback = VolumePaths.planFolderSaveFeedback(
            "/storage/ABCD-1234/Movies",
            "/storage/ABCD-1234/Photos",
            true
        )
        assertTrue(feedback.offerPermission)
        assertNull(feedback.extraRowToMark)
        // Issue #2014: Galeri ditandai langsung walau dialog izin
        // ditawarkan; hanya Extra yang ditahan sebagai permissionRow.
        assertEquals("/storage/ABCD-1234/Photos", feedback.galleryRowToMark)
        assertNull(feedback.galleryPermissionRow)
        assertEquals("/storage/ABCD-1234/Movies", feedback.extraPermissionRow)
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
    fun `subtree Android sekunder bukan soal izin walau izin belum ada`() {
        // Issue #1970 (b): /storage/<uuid>/Android/data/... ditolak
        // admission walau akses penuh ada — izin takkan membuatnya
        // lolos, jadi bukan soal izin: ditandai, tanpa dialog izin.
        val feedback = VolumePaths.planFolderSaveFeedback(
            "/storage/ABCD-1234/Android/data/com.contoh",
            null,
            true
        )
        assertFalse(feedback.offerPermission)
        assertEquals("/storage/ABCD-1234/Android/data/com.contoh", feedback.extraRowToMark)
        assertNull(feedback.extraPermissionRow)
        assertNull(feedback.galleryRowToMark)
    }

    @Test
    fun `baris Android sekunder ditandai walau kategori lain menawar izin`() {
        val feedback = VolumePaths.planFolderSaveFeedback(
            "/storage/ABCD-1234/Android/data/com.contoh",
            "/storage/ABCD-1234/Movies",
            true
        )
        assertTrue(feedback.offerPermission)
        assertEquals("/storage/ABCD-1234/Android/data/com.contoh", feedback.extraRowToMark)
        // Issue #2014: baris Galeri ikut ditandai langsung, bukan
        // ditahan sebagai permissionRow.
        assertEquals("/storage/ABCD-1234/Movies", feedback.galleryRowToMark)
        assertNull(feedback.galleryPermissionRow)
    }

    @Test
    fun `baris Extra soal izin ditahan sedang Galeri langsung ditandai`() {
        // Issue #1970 (a): baris Extra yang ditahan selama dialog
        // ditawarkan disimpan terpisah supaya pembatalan dialog bisa
        // menandainya. Issue #2014: Galeri tak lagi ditahan — barisnya
        // langsung ditandai walau dialog izin ditawarkan.
        val feedback = VolumePaths.planFolderSaveFeedback(
            "/storage/ABCD-1234/Movies",
            "/storage/ABCD-1234/Photos",
            true
        )
        assertTrue(feedback.offerPermission)
        assertNull(feedback.extraRowToMark)
        assertEquals("/storage/ABCD-1234/Photos", feedback.galleryRowToMark)
        assertEquals("/storage/ABCD-1234/Movies", feedback.extraPermissionRow)
        assertNull(feedback.galleryPermissionRow)
    }

    @Test
    fun `salah ketik Galeri sekunder langsung ditandai walau dialog izin ditawar`() {
        // Issue #2014: skenario pemicu — /storage/6EC3-C749/FotoTypo
        // (salah ketik / sudah dihapus) tanpa All-files-access dulu
        // membuka dialog izin yang sia-sia dan baru ditandai sesudah
        // Simpan kedua. Kini barisnya ditandai pada Simpan pertama;
        // dialog tetap ditawarkan karena folder yang memang ada tapi
        // tak terlihat tanpa izin tak bisa dibedakan dari yang tak ada.
        val feedback = VolumePaths.planFolderSaveFeedback(
            null,
            "/storage/6EC3-C749/FotoTypo",
            true
        )
        assertTrue(feedback.offerPermission)
        assertEquals("/storage/6EC3-C749/FotoTypo", feedback.galleryRowToMark)
        assertNull(feedback.galleryPermissionRow)
        assertNull(feedback.extraRowToMark)
        assertNull(feedback.extraPermissionRow)
    }

    @Test
    fun `akar volume sekunder tanpa izin adalah soal izin`() {
        // Akar volume hanya lolos admission bila akses penuh ada
        // (#1886): tanpa izin, kegagalannya memang soal izin.
        val feedback = VolumePaths.planFolderSaveFeedback("/storage/ABCD-1234", null, true)
        assertTrue(feedback.offerPermission)
        assertNull(feedback.extraRowToMark)
        assertEquals("/storage/ABCD-1234", feedback.extraPermissionRow)
    }

    @Test
    fun `Simpan menandai baris izin saat dialog dibatalkan`() {
        val body = functionBody(settingsSource(), "private suspend fun saveSettings")
        assertTrue(body.contains("feedback.extraPermissionRow"))
        assertTrue(body.contains("feedback.galleryPermissionRow"))
        assertTrue(body.contains("markInvalidFolderRow(R.id.extra_folders_container, it)"))
        assertTrue(body.contains("markInvalidFolderRow(R.id.gallery_folders_container, it)"))
    }

    @Test
    fun `dialog izin meneruskan onCancel ke tombol batal dan cancel listener`() {
        val body = functionBody(settingsSource(), "private fun offerSystemAllFilesAccess(")
        assertTrue(body.contains("onCancel"))
        assertTrue(body.contains("setOnCancelListener"))
    }

    @Test
    fun `predikat volume sekunder hanya mengenali segmen non emulated`() {
        assertTrue(VolumePaths.isSecondaryVolumePath("/storage/ABCD-1234/Movies"))
        assertTrue(VolumePaths.isSecondaryVolumePath("  /storage/ABCD-1234/Movies  "))
        assertFalse(VolumePaths.isSecondaryVolumePath("/storage/emulated/0/Android/data/com.contoh"))
        assertFalse(VolumePaths.isSecondaryVolumePath("/storage/emulated/0/Download"))
        assertFalse(VolumePaths.isSecondaryVolumePath("/data/data/com.contoh"))
        // Issue #2428: primer tanpa /0 dan alias self bukan sekunder.
        assertFalse(VolumePaths.isSecondaryVolumePath("/storage/emulated"))
        assertFalse(VolumePaths.isSecondaryVolumePath("/storage/self/primary/Download"))
        assertFalse(VolumePaths.isSecondaryVolumePath("/storage/ABCD-1234/../../etc"))
        assertTrue(VolumePaths.isSecondaryVolumePath("/storage/ABCD-1234/Film/../Lain"))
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

    @Test
    fun `dialog izin path utama yang dibatalkan menandai baris izin`() {
        // Issue #2013: tawaran izin path utama dulu tanpa onCancel —
        // batalnya hilang tanpa jejak. Kini onCancel menaikkan bendera
        // dan menandai lewat feedback yang disimpan bila sudah ada.
        val body = functionBody(settingsSource(), "private suspend fun applyStoragePathRaw")
        assertTrue(body.contains("mainOfferCancelled = true"))
        assertTrue(body.contains("mainOfferFeedback?.let"))
        assertTrue(body.contains("markCancelledPermissionRows(it)"))
    }

    @Test
    fun `Simpan menandai baris izin bila dialog utama sudah dibatalkan`() {
        // Issue #2013: batal bisa datang saat hop IO, sebelum feedback
        // dihitung — saveSettings menyimpannya untuk onCancel dan
        // menandai langsung bila bendera batal sudah naik.
        val body = functionBody(settingsSource(), "private suspend fun saveSettings")
        assertTrue(body.contains("mainOfferFeedback = feedback"))
        assertTrue(body.contains("mainOffered && mainOfferCancelled"))
        assertTrue(body.contains("markCancelledPermissionRows(feedback)"))
    }

    @Test
    fun `toast akhir menyebut folder gagal bukan Settings saved`() {
        // Issue #2031: rantai toast akhir dulu hanya mengenal
        // portInvalid/pinTooShort/pinSaveFailed — folder Extra/
        // Galeri yang gagal (termasuk yang hanya ditawari izin)
        // tetap ditutup "Settings saved". Kini ada cabang folder
        // sebelum toast sukses, dan cabang itu mendahului
        // settings_saved di badan saveSettings.
        val body = functionBody(settingsSource(), "private suspend fun saveSettings")
        assertTrue(body.contains("val foldersNotSaved = extraInvalid || galleryInvalid || mainPathSaveFailed"))
        assertTrue(body.contains("settings_folders_not_saved"))
        assertTrue(body.contains("else if (foldersNotSaved)"))
        val foldersBranch = body.indexOf("settings_folders_not_saved")
        val savedBranch = body.indexOf("R.string.settings_saved")
        assertTrue(foldersBranch >= 0 && savedBranch >= 0 && foldersBranch < savedBranch)
    }

    @Test
    fun `path utama kosong dipulihkan ke nilai tersimpan bukan diam diam`() {
        // Issue #2066: kolom path utama dikosongkan lalu Simpan dulu
        // no-op diam-diam — prefs tetap memegang path lama, toast
        // akhir tetap "Settings saved", dan storagePathEdited macet
        // true sehingga onResume tak pernah lagi menyegarkan kolom.
        // Kini cabang kosongnya menaikkan mainPathSaveFailed (toast
        // akhir jadi "folders not saved"), memulihkan kolom dari
        // prefs, dan memberi toast khusus — semuanya di dalam cabang
        // kosong itu sendiri, sebelum normalisasi.
        val mainBody = functionBody(settingsSource(), "private suspend fun applyStoragePathRaw")
        val emptyIdx = mainBody.indexOf("if (raw.isEmpty())")
        assertTrue(emptyIdx >= 0)
        val nextIdx = mainBody.indexOf("val fullAccess", emptyIdx)
        assertTrue(nextIdx > emptyIdx)
        val emptyBranch = mainBody.substring(emptyIdx, nextIdx)
        assertTrue(emptyBranch.contains("mainPathSaveFailed = true"))
        assertTrue(emptyBranch.contains("refreshActiveStorageUi()"))
        assertTrue(emptyBranch.contains("storage_text_folder_empty_not_saved"))
        assertTrue(emptyBranch.contains("!isFinishing && !isDestroyed"))
        // refreshActiveStorageUi mereset penanda kotor — itulah yang
        // membuka lagi penyegaran onResume sesudah Simpan ini.
        val refreshBody = functionBody(settingsSource(), "private fun refreshActiveStorageUi()")
        assertTrue(refreshBody.contains("storagePathEdited = false"))
    }

    @Test
    fun `string path kosong tak tersimpan ada dan berbahasa Inggris`() {
        val strings = source("src/main/res/values/strings.xml")
        assertTrue(strings.contains("storage_text_folder_empty_not_saved"))
        assertTrue(strings.contains("restored to the previous path"))
    }

    @Test
    fun `path utama yang gagal menaikkan penanda gagal simpan folder`() {
        // Issue #2031: applyStoragePathRaw mengembalikan false untuk
        // path tak-sah non-izin maupun yang tersimpan — tanpa penanda,
        // saveSettings tak bisa membedakan "path utama gagal" dari
        // "tak diedit". Kini cabang gagalnya menaikkan
        // mainPathSaveFailed, dan saveSettings meresetnya tiap Simpan.
        val mainBody = functionBody(settingsSource(), "private suspend fun applyStoragePathRaw")
        assertTrue(mainBody.contains("mainPathSaveFailed = true"))
        val saveBody = functionBody(settingsSource(), "private suspend fun saveSettings")
        assertTrue(saveBody.contains("mainPathSaveFailed = false"))
        assertTrue(saveBody.contains("mainPathSaveFailed"))
    }

    @Test
    fun `symlink Extra ke Android bukan soal izin bila kanoniknya Android`() {
        // Issue #2210 (residu #1970(b)): baris mentahnya symlink di
        // volume sekunder (leksikal: bukan Android/), tetapi kanoniknya
        // mengarah ke subtree Android/ — admission menolaknya walau
        // akses penuh ada, jadi dialog izin sia-sia: ditandai, tanpa
        // tawaran izin. Sebelum perbaikan, klasifikasi leksikal berkata
        // "soal izin" dan dialog ditawarkan.
        val feedback = VolumePaths.planFolderSaveFeedback(
            "/storage/ABCD-1234/Movies",
            null,
            true,
            extraFailedCanonical = "/storage/ABCD-1234/Android/data/com.contoh"
        )
        assertFalse(feedback.offerPermission)
        assertEquals("/storage/ABCD-1234/Movies", feedback.extraRowToMark)
        assertNull(feedback.extraPermissionRow)
        assertNull(feedback.galleryRowToMark)
    }

    @Test
    fun `symlink Galeri ke Android bukan soal izin bila kanoniknya Android`() {
        val feedback = VolumePaths.planFolderSaveFeedback(
            null,
            "/storage/ABCD-1234/Photos",
            true,
            galleryFailedCanonical = "/storage/ABCD-1234/Android/data/com.contoh"
        )
        assertFalse(feedback.offerPermission)
        assertEquals("/storage/ABCD-1234/Photos", feedback.galleryRowToMark)
        assertNull(feedback.galleryPermissionRow)
        assertNull(feedback.extraRowToMark)
    }

    @Test
    fun `tautan putus tak pernah soal izin`() {
        // Issue #2210: izin apa pun takkan memperbaiki tautan yang
        // targetnya tak ada — kanoniknya pun tak bisa dipercaya, jadi
        // barisnya ditandai, bukan ditawari dialog (walau kanonik yang
        // diteruskan — path tautan itu sendiri — lolos admission).
        val feedback = VolumePaths.planFolderSaveFeedback(
            "/storage/ABCD-1234/Movies",
            null,
            true,
            extraFailedCanonical = "/storage/ABCD-1234/Movies",
            extraFailedIsDanglingSymlink = true
        )
        assertFalse(feedback.offerPermission)
        assertEquals("/storage/ABCD-1234/Movies", feedback.extraRowToMark)
        assertNull(feedback.extraPermissionRow)
    }

    @Test
    fun `kanonik tak diketahui jatuh ke leksikal seperti dulu`() {
        // Issue #2210: canonicalPath melempar (mis. folder volume
        // sekunder yang belum terlihat tanpa "All files access") —
        // kanonik null berarti penilaian leksikal lama (#1849): tawaran
        // izin tetap jalan, bukan gagal toast.
        val feedback = VolumePaths.planFolderSaveFeedback(
            "/storage/ABCD-1234/Movies",
            null,
            true,
            extraFailedCanonical = null
        )
        assertTrue(feedback.offerPermission)
        assertNull(feedback.extraRowToMark)
        assertEquals("/storage/ABCD-1234/Movies", feedback.extraPermissionRow)
    }

    @Test
    fun `Simpan meneruskan kanonik baris gagal ke planFolderSaveFeedback`() {
        val body = functionBody(settingsSource(), "private suspend fun saveSettings")
        assertTrue(body.contains("extraFailedCanonical"))
        assertTrue(body.contains("galleryFailedCanonical"))
        assertTrue(body.contains("extraFailedIsDanglingSymlink"))
        assertTrue(body.contains("galleryFailedIsDanglingSymlink"))
        assertTrue(body.contains("planFolderSaveFeedback("))
    }

    @Test
    fun `tawaran izin path utama memakai kanonik bukan leksikal`() {
        val body = functionBody(settingsSource(), "private suspend fun applyStoragePathRaw")
        assertTrue(body.contains("folderResult.failedCanonical"))
        assertTrue(body.contains("folderResult.failedIsDanglingSymlink"))
    }
}
