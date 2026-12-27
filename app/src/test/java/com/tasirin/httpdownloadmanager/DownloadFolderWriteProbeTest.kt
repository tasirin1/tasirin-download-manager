package com.tasirin.httpdownloadmanager

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Penjaga struktural probe tulis folder unduhan + penanda fallback
 * (issue #2125).
 *
 * Latar: di STB pemilik (API 23), Download folder disetel ke USB
 * `/storage/6EC3-C749/Download` dan Save diterima, tetapi unduhan baru
 * tetap mendarat di `/storage/emulated/0/Download`. Validasi Save
 * (`normalizeFolderPaths`) hanya memeriksa bentuk/kebijakan dan
 * `dir.isDirectory` — tidak pernah mengetes tulis — dan di API 23
 * path mentah `java.io.File` memang tak bisa menulis volume sekunder.
 * Publish lalu jatuh diam-diam ke folder publik (`fellBack=true`),
 * dan flag itu tak pernah sampai ke JSON remote, jadi daftar web tak
 * bisa menampilkannya. Yang dijaga di sini:
 *  (1) Simpan folder utama mem-probe tulis (buat + hapus berkas uji)
 *      dan MENOLAK folder yang tak bisa ditulisi dengan toast yang
 *      menyebut foldernya, bukan toast generik;
 *  (2) Extra/Galeri TIDAK ikut di-probe — Extra adalah akar jelajah
 *      yang sah read-only, Galeri hanya dipindai;
 *  (3) flag `publishedToFallback` diekspos ke JSON remote + tanda
 *      tangan cache + `structSig`, dan daftar web + daftar native
 *      menampilkannya sebagai lencana/penanda lokasi.
 */
class DownloadFolderWriteProbeTest {

    private fun source(rel: String): String {
        val found = SourceLocator.findSource(rel)
        assertTrue("$rel tidak ditemukan", found != null)
        return found!!.readText()
    }

    // Buang komentar blok (/** ... */) dan baris (// ...): KDoc di atas
    // normalizeFolderPaths menyebut soal probe tulis — itu bukan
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

    private fun serverSource(): String =
        stripComments(source("src/main/java/com/tasirin/httpdownloadmanager/remote/HttpControlServer.kt"))

    @Test
    fun `normalisasi folder utama mem-probe tulis dan melaporkan folder yang tak bisa ditulisi`() {
        val body = functionBody(settingsSource(), "private fun normalizeFolderPaths")
        assertTrue(body.contains("probeWritable: Boolean = false"))
        assertTrue(body.contains("if (probeWritable && !isFolderWritable(dir))"))
        // Bentuk multilini + failedCanonical dari perbaikan
        // umpan balik folder: yang dikunci adalah notWritableRaw
        // terisi path yang gagal probe, bukan tata letaknya.
        assertTrue(body.contains("notWritableRaw = path,"))
        assertTrue(body.contains("failedCanonical = normalized,"))
        val probe = functionBody(settingsSource(), "private fun isFolderWritable")
        assertTrue(probe.contains("createTempFile"))
        assertTrue(probe.contains(".write-test-"))
        assertTrue(probe.contains("probe?.delete()"))
        assertTrue(probe.contains("probe.exists()"))
    }

    @Test
    fun `jalur utama memakai probe dan menolak folder tak-tulis dengan toast khusus`() {
        val body = functionBody(settingsSource(), "private suspend fun applyStoragePathRaw")
        assertTrue(body.contains("normalizeFolderPaths(listOf(raw)"))
        assertTrue(body.contains("probeWritable = true"))
        assertTrue(body.contains("folderResult.notWritableRaw"))
        assertTrue(body.contains("R.string.storage_text_folder_not_writable"))
        assertTrue(body.contains("mainPathSaveFailed = true"))
    }

    @Test
    fun `nilai tersimpan yang tak diedit sesi ini tetap di-probe tulis saat Simpan`() {
        // #2175 (sebagian #2125): cabang `!storagePathEdited` dulu
        // langsung `return false` sebelum probe tercapai, sehingga
        // path utama tak-bisa-tulis dari versi sebelum #2125 lolos
        // Simpan tanpa pernah di-probe. Kini cabang itu mem-probe
        // nilai tersimpan (probeWritable = true kedua di fungsi ini)
        // dan menolaknya dengan toast yang sama bila tak bisa
        // ditulisi — tanpa menulis ulang nilai atau menawar dialog
        // izin untuk nilai yang tak diedit.
        val body = functionBody(settingsSource(), "private suspend fun applyStoragePathRaw")
        assertEquals(2, body.split("probeWritable = true").size - 1)
        val uneditedIdx = body.indexOf("if (!storagePathEdited)")
        val firstProbeIdx = body.indexOf("probeWritable = true")
        assertTrue(uneditedIdx >= 0 && firstProbeIdx > uneditedIdx)
        assertTrue(body.contains("storedResult.notWritableRaw"))
        assertTrue(body.contains("R.string.storage_text_folder_not_writable"))
    }

    @Test
    fun `path ketikan gagal probe tulis dipertahankan di kolom`() {
        // Issue #2997: cabang notWritable path yang DIEDIT dulu
        // memanggil refreshActiveStorageUi yang menulis ulang
        // kolom dari prefs + mereset storagePathEdited, sehingga
        // path ketikan hilang dan Simpan berikutnya menyimpan
        // path lama. Kini teks dipertahankan + ditandai error,
        // sejajar cabang path tak-sah.
        val body = functionBody(settingsSource(), "private suspend fun applyStoragePathRaw")
        val branchStart = body.indexOf("if (folderResult.notWritableRaw != null)")
        assertTrue(branchStart >= 0)
        val branch = body.substring(
            branchStart, body.indexOf("if (normalized == null)", branchStart)
        )
        assertFalse(branch.contains("refreshActiveStorageUi()"))
        assertTrue(branch.contains("activeStorageInput?.error"))
        assertTrue(branch.contains("mainPathSaveFailed = true"))
    }

    @Test
    fun `Extra dan Galeri tidak ikut di-probe tulis`() {
        val save = functionBody(settingsSource(), "private suspend fun saveSettings")
        assertTrue(save.contains("normalizeFolderPaths(extraRaws, createMissing = true, fullAccess = fullAccess, rejectNewline = true)"))
        assertTrue(save.contains("normalizeFolderPaths(galleryRaws, createMissing = false, fullAccess = fullAccess, rejectNewline = true)"))
        assertFalse(save.contains("probeWritable"))
        val retry = functionBody(settingsSource(), "private suspend fun retryPendingFolderSaveAfterGrant")
        assertTrue(retry.contains("normalizeFolderPaths(extraRaws, createMissing = true, fullAccess = fullAccess, rejectNewline = true)"))
        assertTrue(retry.contains("normalizeFolderPaths(galleryRaws, createMissing = false, fullAccess = fullAccess, rejectNewline = true)"))
        assertFalse(retry.contains("probeWritable"))
    }

    @Test
    fun `string folder tak-tulis berbahasa Inggris dan menyebut akibat fallback`() {
        val xml = source("src/main/res/values/strings.xml")
        assertTrue(xml.contains("name=\"storage_text_folder_not_writable\""))
        assertTrue(xml.contains("cannot be written to"))
        assertTrue(xml.contains("default folder instead"))
        assertTrue(xml.contains("name=\"location_saved_elsewhere\""))
        assertTrue(xml.contains("different folder than requested"))
    }

    @Test
    fun `JSON remote mengekspos publishedToFallback dan tanda tangan cache memuatnya`() {
        val items = functionBody(serverSource(), "private fun itemsJson()")
        assertTrue(items.contains("if (item.publishedToFallback) o.put(\"publishedToFallback\", true)"))
        val sig = functionBody(serverSource(), "private fun itemsSignature")
        assertTrue(sig.contains("item.publishedToFallback"))
    }

    @Test
    fun `daftar web menampilkan lencana Saved elsewhere untuk item fallback`() {
        val remote = source("remote.src.html")
        assertTrue(remote.contains(".fallback-badge {"))
        assertTrue(remote.contains("(it.publishedToFallback ? 1 : 0)"))
        assertTrue(remote.contains("it.publishedToFallback ? '<span class=\"fallback-badge\""))
        assertTrue(remote.contains("Saved elsewhere"))
        assertTrue(remote.contains("fallbackBadge"))
    }

    @Test
    fun `daftar native menandai lokasi item fallback`() {
        val adapter = stripComments(
            source("src/main/java/com/tasirin/httpdownloadmanager/ui/DownloadAdapter.kt")
        )
        val body = functionBody(adapter, "private fun bindStatic")
        assertTrue(body.contains("item.publishedToFallback"))
        assertTrue(body.contains("R.string.location_saved_elsewhere"))
    }

    @Test
    fun `tombol aksi cepat beridentitas berkas untuk pembaca layar`() {
        // Issue #2890: tanpa contentDescription bernama berkas,
        // navigasi TalkBack per kontrol hanya mendengar
        // "Pause", "Cancel" berurutan tanpa tahu milik siapa.
        val adapter = stripComments(
            source("src/main/java/com/tasirin/httpdownloadmanager/ui/DownloadAdapter.kt")
        )
        val body = functionBody(adapter, "private fun bindStatic")
        assertTrue(body.contains("b.btnQuickPrimary.contentDescription"))
        assertTrue(body.contains("b.btnQuickSecondary.contentDescription"))
        assertTrue(body.contains("R.string.quick_action_file_desc"))
        assertTrue(body.contains("item.fileName"))
    }

    @Test
    fun `penanda lokasi ikut signature daftar dan payload adapter`() {
        // Issue #2489: field yang dibaca bindStatic wajib ikut
        // perbandingan tampil gerbang submitList dan perbandingan
        // payload adapter, atau flip penanda saja tak pernah
        // ter-render. Gerbangnya kini per komponen
        // displayFieldsChanged, bukan hash gabungan (issue #2885).
        val data = stripComments(
            source("src/main/java/com/tasirin/httpdownloadmanager/data/DownloadItem.kt")
        )
        val sig = functionBody(data, "internal fun displayFieldsChanged")
        assertTrue(sig.contains("a.publishedToFallback != b.publishedToFallback"))
        assertTrue(sig.contains("a.movedSourceLeft != b.movedSourceLeft"))
        assertTrue(sig.contains("a.movedSidecarFailed != b.movedSidecarFailed"))
        val adapter = stripComments(
            source("src/main/java/com/tasirin/httpdownloadmanager/ui/DownloadAdapter.kt")
        )
        val payload = functionBody(adapter, "override fun getChangePayload")
        assertTrue(payload.contains("a.publishedToFallback == b.publishedToFallback"))
        assertTrue(payload.contains("a.movedSourceLeft == b.movedSourceLeft"))
        assertTrue(payload.contains("a.movedSidecarFailed == b.movedSidecarFailed"))
    }
}
