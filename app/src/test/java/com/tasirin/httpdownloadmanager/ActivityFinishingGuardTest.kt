package com.tasirin.httpdownloadmanager

import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Penjaga struktural Toast/startActivity sesudah hop IO (issue #1907).
 *
 * Latar: `openRemoteNow`/`copyRemoteUrl` (Settings), `openRemote`
 * (Main), dan toast hasil ekspor `exportLogTxt` (Log) memakai
 * `lifecycleScope.launch { withContext(Dispatchers.IO) { ... } ... }`
 * tanpa penjaga `isFinishing || isDestroyed` — pengguna yang menekan
 * Back tepat saat lookup IP/ekspor selesai bisa memicu
 * `BadTokenException` (Toast memakai token window activity di API
 * <30). Pola #300 sudah diterapkan untuk dialog di berkas yang sama
 * (#1868); yang dijaga di sini: keempat situs Toast/startActivity
 * itu memakai penjaga yang sama, segera sesudah hop IO dan sebelum
 * sentuhan UI pertama di jalurnya.
 *
 * Susulan #2067: tiga Toast pasca-hop IO di MainActivity yang sama
 * kelasnya — hasil move (`movePicker`), rename gagal
 * (`showRenameDialog`), dan open folder gagal (`openFolder`) —
 * kini dijaga dengan pola yang sama.
 */
class ActivityFinishingGuardTest {

    private fun source(rel: String): String {
        val found = SourceLocator.findSource(rel)
        assertTrue("$rel tidak ditemukan", found != null)
        return found!!.readText()
    }

    // Buang komentar blok (/** ... */) dan baris (// ...): komentar
    // penjaga di atas fungsi menyebut pola yang sama — itu bukan
    // pemakaian kode. (Definisi helper satu baris, pola
    // DialogListItemTest: gerbang verifikasi-path membaca perubahan
    // baris definisi di berkas tes sebagai "fungsi dihapus tapi
    // masih dipanggil".)
    private fun stripComments(src: String): String {
        val noBlock = src.replace(Regex("/\\*.*?\\*/", RegexOption.DOT_MATCHES_ALL), "")
        return noBlock.lines().joinToString("\n") { line ->
            val idx = line.indexOf("//")
            if (idx >= 0) line.substring(0, idx) else line
        }
    }

    // Badan satu fungsi: dari tanda tangannya sampai anggota
    // berikutnya di indentasi yang sama (private/override/internal/fun).
    // Berhenti di override juga: openRemote di MainActivity diikuti
    // onResume, bukan fungsi private.
    private fun functionBody(src: String, signature: String): String {
        val start = src.indexOf(signature)
        assertTrue("fungsi $signature tidak ditemukan", start >= 0)
        val rest = src.substring(start + signature.length)
        val ends = listOf("\n    private ", "\n    override ", "\n    internal ", "\n    fun ")
            .map { rest.indexOf(it) }.filter { it >= 0 }
        val end = if (ends.isEmpty()) rest.length else ends.min()
        return rest.substring(0, end)
    }

    // Penjaga wajib ada sesudah hop IO dan sebelum sentuhan UI
    // pertama (Toast/startActivity/pemanggilnya) di jalur itu.
    private fun assertGuardedAfterHop(body: String, firstUiTouch: String) {
        val hop = body.indexOf("withContext(Dispatchers.IO)")
        assertTrue("hop IO tidak ditemukan", hop >= 0)
        val afterHop = body.substring(hop)
        val guard = afterHop.indexOf("if (isFinishing || isDestroyed) return@launch")
        assertTrue("penjaga isFinishing/isDestroyed tidak ditemukan sesudah hop IO", guard >= 0)
        val ui = afterHop.indexOf(firstUiTouch)
        assertTrue("sentuhan UI $firstUiTouch tidak ditemukan sesudah hop IO", ui >= 0)
        assertTrue("penjaga harus sebelum sentuhan UI pertama ($firstUiTouch)", guard < ui)
    }

    // #1930: saveSettings/applyStoragePathRaw adalah suspend fun di
    // dalam NonCancellable — `return` akan menggugurkan sisa Simpan
    // (#902/#823), jadi penjaganya berbentuk kondisi
    // `!isFinishing && !isDestroyed` pada umpan balik UI, bukan
    // `return@launch` seperti jalur launch #1907.
    private fun assertSaveUiGuarded(afterHop: String, firstUiTouch: String) {
        val guard = afterHop.indexOf("!isFinishing && !isDestroyed")
        assertTrue("penjaga isFinishing/isDestroyed tidak ditemukan sesudah hop IO", guard >= 0)
        val ui = afterHop.indexOf(firstUiTouch)
        assertTrue("sentuhan UI $firstUiTouch tidak ditemukan sesudah hop IO", ui >= 0)
        assertTrue("penjaga harus sebelum sentuhan UI pertama ($firstUiTouch)", guard < ui)
    }

    private fun countOccurrences(text: String, needle: String): Int {
        var count = 0
        var from = 0
        while (true) {
            val found = text.indexOf(needle, from)
            if (found < 0) return count
            count++
            from = found + needle.length
        }
    }

    @Test
    fun `openRemoteNow dijaga sesudah hop IO sebelum startActivity dan Toast`() {
        val src = stripComments(source("src/main/java/com/tasirin/httpdownloadmanager/SettingsActivity.kt"))
        val body = functionBody(src, "private fun openRemoteNow()")
        assertGuardedAfterHop(body, "openRemoteUrl(")
        assertGuardedAfterHop(body, "Toast.makeText")
    }

    @Test
    fun `copyRemoteUrl dijaga sesudah hop IO sebelum salin dan Toast`() {
        val src = stripComments(source("src/main/java/com/tasirin/httpdownloadmanager/SettingsActivity.kt"))
        val body = functionBody(src, "private fun copyRemoteUrl()")
        assertGuardedAfterHop(body, "copyRemoteText(")
        assertGuardedAfterHop(body, "Toast.makeText")
    }

    @Test
    fun `openRemote Main dijaga sesudah hop IO sebelum Toast dan startActivity`() {
        val src = stripComments(source("src/main/java/com/tasirin/httpdownloadmanager/MainActivity.kt"))
        val body = functionBody(src, "private fun openRemote()")
        assertGuardedAfterHop(body, "Toast.makeText")
        assertGuardedAfterHop(body, "startActivity(")
    }

    @Test
    fun `toast hasil ekspor Log dijaga sesudah hop IO`() {
        val src = stripComments(source("src/main/java/com/tasirin/httpdownloadmanager/LogActivity.kt"))
        val body = functionBody(src, "private fun exportLogTxt()")
        assertGuardedAfterHop(body, "Toast.makeText")
    }

    @Test
    fun `saveSettings tawaran izin dan toast folder tak valid dijaga sesudah hop IO`() {
        val src = stripComments(source("src/main/java/com/tasirin/httpdownloadmanager/SettingsActivity.kt"))
        val body = functionBody(src, "private suspend fun saveSettings(requestedPort: Int?, requestedPin: String)")
        val hop = body.indexOf("withContext(Dispatchers.IO)")
        assertTrue("hop IO tidak ditemukan", hop >= 0)
        val segment = body.substring(hop, body.indexOf("invalidateFsRootsCache()"))
        // #2118: pemanggilan tawaran kini multi-baris dengan onConfirm —
        // nama panggil dan pesan dijaga terpisah, keduanya sesudah penjaga.
        assertSaveUiGuarded(segment, "offerSystemAllFilesAccess(")
        assertSaveUiGuarded(segment, "R.string.storage_pick_needs_all_files")
        // #1931: kedua penjaga #1930 (dialog + toast) kini satu penjaga
        // bersama yang menaungi tawaran, penanda, dan toast — toast tetap
        // terjaga, hanya tak lagi punya `if` sendiri. Yang dikunci di
        // sini: penjaga itu mendahului toast baris tak valid, bukan
        // jumlah kemunculannya.
        assertSaveUiGuarded(segment, "R.string.storage_text_folder_invalid_row")
    }

    @Test
    fun `toast akhir saveSettings dijaga sesudah hop IO`() {
        val src = stripComments(source("src/main/java/com/tasirin/httpdownloadmanager/SettingsActivity.kt"))
        val body = functionBody(src, "private suspend fun saveSettings(requestedPort: Int?, requestedPin: String)")
        val tail = body.substring(body.indexOf("renderServer()"))
        assertSaveUiGuarded(tail, "Toast.makeText")
    }

    @Test
    fun `applyStoragePathRaw tawaran izin dan toast dijaga sesudah hop IO`() {
        val src = stripComments(source("src/main/java/com/tasirin/httpdownloadmanager/SettingsActivity.kt"))
        val body = functionBody(src, "private suspend fun applyStoragePathRaw(raw: String)")
        val hop = body.indexOf("withContext(Dispatchers.IO)")
        assertTrue("hop IO tidak ditemukan", hop >= 0)
        val afterHop = body.substring(hop)
        // #2118: pemanggilan tawaran kini multi-baris dengan onConfirm —
        // nama panggil dan pesan dijaga terpisah, keduanya sesudah penjaga.
        assertSaveUiGuarded(afterHop, "offerSystemAllFilesAccess(")
        assertSaveUiGuarded(afterHop, "R.string.storage_pick_needs_all_files")
        val failSegment = afterHop.substring(0, afterHop.indexOf("setTextFolderAndClearFolderUri"))
        assertTrue("toast path tak valid butuh penjaga sendiri, bukan hanya penjaga dialog", countOccurrences(failSegment, "!isFinishing && !isDestroyed") >= 2)
        val tail = body.substring(body.indexOf("refreshActiveStorageUi()"))
        assertSaveUiGuarded(tail, "R.string.storage_text_folder_saved")
    }

    @Test
    fun `toast hasil move dijaga sesudah hop IO sebelum Toast`() {
        val src = stripComments(source("src/main/java/com/tasirin/httpdownloadmanager/MainActivity.kt"))
        val body = functionBody(src, "private val movePicker = registerForActivityResult(")
        assertGuardedAfterHop(body, "Toast.makeText")
    }

    @Test
    fun `toast rename gagal dijaga sesudah hop ke Main sebelum Toast`() {
        val src = stripComments(source("src/main/java/com/tasirin/httpdownloadmanager/MainActivity.kt"))
        val body = functionBody(src, "private fun showRenameDialog(item: DownloadItem)")
        // Jalur ini launch di Dispatchers.IO lalu hop balik ke Main
        // untuk Toast — penjaganya `return@withContext`, bukan
        // `return@launch` seperti jalur launch #1907.
        val hop = body.indexOf("withContext(Dispatchers.Main)")
        assertTrue("hop ke Main tidak ditemukan", hop >= 0)
        val afterHop = body.substring(hop)
        val guard = afterHop.indexOf("if (isFinishing || isDestroyed) return@withContext")
        assertTrue("penjaga isFinishing/isDestroyed tidak ditemukan sesudah hop ke Main", guard >= 0)
        val ui = afterHop.indexOf("Toast.makeText")
        assertTrue("Toast.makeText tidak ditemukan sesudah hop ke Main", ui >= 0)
        assertTrue("penjaga harus sebelum Toast.makeText", guard < ui)
    }

    @Test
    fun `toast open folder gagal dijaga sesudah hop IO sebelum Toast`() {
        val src = stripComments(source("src/main/java/com/tasirin/httpdownloadmanager/MainActivity.kt"))
        val body = functionBody(src, "private fun openFolder(item: DownloadItem)")
        assertGuardedAfterHop(body, "Toast.makeText")
    }

    @Test
    fun `layar fatal menghentikan kolektor daftar main`() {
        // Issue #2996: kolektor diluncurkan di dalam try onCreate;
        // bagian sesudahnya yang melempar menampilkan layar fatal
        // tetapi kolektor tetap hidup dan bisa auto-open berkas.
        val src = stripComments(
            source(
                "src/main/java/com/tasirin/httpdownloadmanager/" +
                    "MainActivity.kt"
            )
        )
        assertTrue(src.contains("listCollectorJob = lifecycleScope.launch"))
        assertTrue(
            src.contains("weakStorageCollectorJob = lifecycleScope.launch")
        )
        assertTrue(src.contains("if (fatalErrorShown) return@collect"))
        val fatal = functionBody(src, "private fun showFatalError")
        assertTrue(fatal.contains("fatalErrorShown = true"))
        assertTrue(fatal.contains("listCollectorJob?.cancel()"))
        assertTrue(fatal.contains("weakStorageCollectorJob?.cancel()"))
        assertTrue(fatal.contains("trailingSubmitJob?.cancel()"))
        assertTrue(fatal.contains("emptyGateJob?.cancel()"))
        // Pembatalan wajib sebelum konten diganti layar fatal.
        assertTrue(
            fatal.indexOf("listCollectorJob?.cancel()") <
                fatal.indexOf("setContentView(tv)")
        )
        // Layar fatal tak menerima dialog update/tambah dari
        // titik masuk lain (issue #3063): onResume tak
        // menempel sesi update, onNewIntent tak menangani
        // share/view (dan tak mencatat sidiknya terkonsumsi),
        // dan semua pintu showAddDialog tertutup.
        val resume = functionBody(src, "override fun onResume()")
        assertTrue(
            resume.indexOf("if (!fatalErrorShown)") in
                0 until resume.indexOf(".attachPending(this)")
        )
        val newIntent = functionBody(src, "override fun onNewIntent")
        assertTrue(
            newIntent.indexOf("if (fatalErrorShown) return") in
                0 until newIntent.indexOf("handleIncomingIntent(intent)")
        )
        assertTrue(
            newIntent.indexOf("if (fatalErrorShown) return") <
                newIntent.indexOf("storeIntentSig")
        )
        val add = functionBody(src, "private fun showAddDialog")
        assertTrue(
            add.indexOf("if (fatalErrorShown) return") in
                0 until add.indexOf("ContextThemeWrapper")
        )
    }
}
