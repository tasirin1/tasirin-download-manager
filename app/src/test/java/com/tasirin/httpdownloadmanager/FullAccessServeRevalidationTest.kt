package com.tasirin.httpdownloadmanager

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pengunci kabel issue #1887: akar volume full-access harus hilang dari
 * daftar serve begitu akses penuh mati (saklar OFF / izin sistem
 * dicabut) — tanpa menghapus baris tersimpan di pengaturan.
 *
 * Akar masalahnya: vonis serve membaca pref mentah
 * `isFsFullAccessEnabled`, yang basi ke dua arah (saklar OFF di API 30+
 * tidak mencabut izin sistem; pencabutan izin sistem tidak mematikan
 * pref). Perbaikan: semua vonis serve lewat
 * `Permissions.hasFullAccess(context)` (izin sistem live + pref), Extra
 * folder dinilai ulang lewat `ServerSecurity.serveExtraFolders`, dan
 * cache root dibuang di onResume bila akses penuh berubah di luar
 * aplikasi. Yang dijaga di sini: tidak ada lagi pembacaan pref mentah
 * di jalur serve, dan kabel invalidasi onResume tetap terpasang.
 */
class FullAccessServeRevalidationTest {

    private fun source(rel: String): String {
        val found = SourceLocator.findSource(rel)
        assertTrue("$rel tidak ditemukan", found != null)
        return found!!.readText()
    }

    // Buang komentar blok (/** ... */) dan baris (// ...): KDoc di atas
    // allowedFsRoots menyebut pref mentah — itu bukan pemakaian kode.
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
    // di indentasi yang sama (pola ExtraFolderAllFilesAccessTest).
    private fun functionBody(src: String, signature: String): String {
        val start = src.indexOf(signature)
        assertTrue("fungsi $signature tidak ditemukan", start >= 0)
        val end = src.indexOf("\n    private ", start + signature.length)
        return if (end >= 0) src.substring(start, end) else src.substring(start)
    }

    private fun serverSecuritySource(): String = stripComments(source("src/main/java/com/tasirin/httpdownloadmanager/remote/ServerSecurity.kt"))

    private fun httpServerSource(): String = stripComments(source("src/main/java/com/tasirin/httpdownloadmanager/remote/HttpControlServer.kt"))

    @Test
    fun `allowedFsRoots menilai ulang Extra folder lewat serveExtraFolders`() {
        val body = functionBody(serverSecuritySource(), "fun allowedFsRoots(context: Context): List<File>")
        assertTrue(body.contains("serveExtraFolders("))
        assertTrue(body.contains("Permissions.hasFullAccess(context)"))
        assertFalse(serverSecuritySource().contains("isFsFullAccessEnabled"))
    }

    @Test
    fun `fsRoots menampilkan Extra folder hanya yang lolos validasi ulang`() {
        // Pengunci issue #1918: fsRoots() menelan Extra folder mentah
        // (hanya isDirectory), sehingga akar volume tersimpan saat
        // akses penuh aktif tetap tampil sebagai kartu root beserta
        // total/free bytes sesudah akses penuh mati — padahal
        // allowedFsRoots() sudah menilainya ulang sejak #1887.
        // Perbaikan: fsRoots() memakai sumber kebenaran yang sama,
        // serveExtraFolders terhadap akses penuh yang berlaku.
        val server = httpServerSource()
        val body = functionBody(server, "private fun fsRoots(): Response")
        assertTrue(body.contains("serveExtraFolders("))
        assertTrue(body.contains("Permissions.hasFullAccess(context)"))
        assertFalse(body.contains("getExtraFolders(context).forEach"))
    }

    @Test
    fun `jalur serve media memakai akses penuh yang berlaku bukan pref mentah`() {
        val src = httpServerSource()
        assertFalse(src.contains("isFsFullAccessEnabled"))
        assertTrue(src.contains("Permissions.hasFullAccess(context)"))
    }

    @Test
    fun `validasi tulis FileSaver memakai akses penuh yang berlaku`() {
        val src = stripComments(source("src/main/java/com/tasirin/httpdownloadmanager/util/FileSaver.kt"))
        assertFalse(src.contains("isFsFullAccessEnabled"))
        assertTrue(src.contains("Permissions.hasFullAccess(appContext)"))
    }

    @Test
    fun `onResume membuang cache root bila akses penuh berubah di luar aplikasi`() {
        val main = stripComments(source("src/main/java/com/tasirin/httpdownloadmanager/MainActivity.kt"))
        val settings = stripComments(source("src/main/java/com/tasirin/httpdownloadmanager/SettingsActivity.kt"))
        assertTrue(main.contains("invalidateFsRootsCacheIfFullAccessChanged()"))
        assertTrue(settings.contains("invalidateFsRootsCacheIfFullAccessChanged()"))
        val server = httpServerSource()
        assertTrue(server.contains("fun invalidateFsRootsCacheIfFullAccessChanged()"))
        assertTrue(server.contains("cachedFsRootsFullAccess"))
    }

    @Test
    fun `allowedFsRoots memakai TTL 5 detik agar pencabutan izin tanpa UI menutup akses FS`() {
        // Pengunci issue #1917: root yang dibangun saat akses penuh
        // aktif tidak lagi dipakai selamanya — allowedFsRoots menilai
        // kesegaran cache lewat predikat TTL dan mencap waktu bangun
        // tiap rebuild; invalidateFsRootsCache ikut mereset capnya.
        val server = httpServerSource()
        val body = functionBody(server, "private fun allowedFsRoots(): List<File>")
        assertTrue(body.contains("isFsRootsCacheFresh("))
        assertTrue(body.contains("cachedFsRootsBuiltAtMs"))
        assertTrue(body.contains("fsRootsCacheTtlMs"))
        assertTrue(body.contains("elapsedRealtime()"))
        assertTrue(server.contains("private val fsRootsCacheTtlMs = 5_000L"))
        assertTrue(server.contains("\n        cachedFsRootsBuiltAtMs = 0L"))
    }
}
