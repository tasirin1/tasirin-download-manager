package com.tasirin.httpdownloadmanager

import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Penjaga struktural balapan Simpan vs hasil pemilih folder Extra
 * (issue #2056, residu #2041).
 *
 * Latar: `onExtraFolderPicked` menerapkan hasil pilih (`setText`) baru
 * SESUDAH hop IO (canonicalPath + StorageManager, bisa ratusan ms di
 * STB Android 6), sementara `saveSettings` membaca nilai mentah baris
 * folder sekali di awal lalu berjalan lewat hop IO-nya sendiri. Simpan
 * yang ditekan selama hop IO pemilih membaca nilai LAMA baris tujuan;
 * hasil pilih mendarat sesudah snapshot — prefs berisi nilai lama
 * sementara layar menampilkan path baru dan toast akhir berkata
 * "Settings saved". Perbaikan Maraton 7 untuk #2041 hanya mengganti
 * konteks Toast, bukan balapannya. Yang dijaga di sini: tiap job
 * resolusi pemilih didaftarkan saat diluncurkan, dan Simpan menunggu
 * (join) semua job itu selesai SEBELUM snapshot folder dibaca —
 * jadi hasil pilih selalu mendarat sebelum snapshot, di kedua arah:
 * pemilih yang kembali sebelum Simpan ditekan, maupun yang kembali
 * selama Simpan berjalan (hasil pilih itu pasti berasal dari job yang
 * sudah ada sebelum Simpan ditekan, karena tombol Pilih dibekukan
 * selama Simpan sehingga pemilih baru tak bisa mulai).
 */
class SaveWaitsForPickerTest {

    private fun source(rel: String): String {
        val found = SourceLocator.findSource(rel)
        assertTrue("$rel tidak ditemukan", found != null)
        return found!!.readText()
    }

    // Buang komentar blok (/** ... */) dan baris (// ...): KDoc di atas
    // wireSave dan onExtraFolderPicked menyebut helper ini — itu bukan
    // pemakaian kode. (Pola StaleFolderRowTest.)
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
    fun `Simpan menunggu job pemilih selesai sebelum saveSettings`() {
        val body = functionBody(settingsSource(), "private fun wireSave")
        val join = body.indexOf("job.join()")
        val save = body.indexOf("saveSettings(")
        assertTrue("wireSave harus menunggu job pemilih (join)", join >= 0)
        assertTrue("wireSave harus memanggil saveSettings", save >= 0)
        assertTrue("join harus terjadi sebelum saveSettings membaca snapshot", join < save)
    }

    @Test
    fun `menunggu terjadi di dalam NonCancellable supaya rotasi selama menunggu tak membatalkan Simpan`() {
        // #2178: dulu join berada SEBELUM withContext(NonCancellable)
        // — rotasi tepat selama join membatalkan seluruh Simpan
        // diam-diam (editan tetap tampil di kolom sesudah rotasi,
        // settingsSaveEpoch tak naik). Kini join ikut di dalam
        // perlindungan NonCancellable, tetap sebelum saveSettings
        // membaca snapshot.
        val body = functionBody(settingsSource(), "private fun wireSave")
        val join = body.indexOf("job.join()")
        val save = body.indexOf("saveSettings(")
        val nonCancellable = body.indexOf("withContext(NonCancellable)")
        assertTrue("join harus ada di dalam NonCancellable", join >= 0 && nonCancellable >= 0 && join > nonCancellable)
        assertTrue("join harus terjadi sebelum saveSettings membaca snapshot", save >= 0 && join < save)
    }

    @Test
    fun `hasil pemilih didaftarkan sebagai job saat diluncurkan`() {
        val body = functionBody(settingsSource(), "private fun onExtraFolderPicked")
        assertTrue(
            "launch resolusi pemilih harus ditangkap sebagai job",
            body.contains("val pickerJob = lifecycleScope.launch")
        )
        assertTrue(
            "job pemilih harus didaftarkan supaya Simpan bisa menunggunya",
            body.contains("extraFolderPickerJobs.add(pickerJob)")
        )
    }

    @Test
    fun `daftar job menampung lebih dari satu hasil pilih sekaligus`() {
        val src = settingsSource()
        assertTrue(
            "daftar job pemilih harus berupa koleksi Job, bukan satu slot — tombol Pilih baris lain tetap aktif selama hop IO baris pertama",
            src.contains("extraFolderPickerJobs = mutableSetOf<Job>()")
        )
    }

    @Test
    fun `Simpan menunggu semua job di daftar lalu membersihkan job yang selesai`() {
        val body = functionBody(settingsSource(), "private fun wireSave")
        assertTrue(
            "Simpan harus menunggu tiap job di daftar",
            body.contains("for (job in extraFolderPickerJobs.toList()) job.join()")
        )
        assertTrue(
            "job yang sudah selesai harus dibersihkan dari daftar supaya tak menumpuk",
            body.contains("extraFolderPickerJobs.removeAll { it.isCompleted }")
        )
    }
}
