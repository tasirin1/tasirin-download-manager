package com.tasirin.httpdownloadmanager

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Penjaga umpan balik kegagalan pemetaan URI auto-open (issue #1914,
 * residu #1865).
 *
 * Latar: kedua cabang `autoOpenSingle` (APK dan video) memakai
 * `runCatching { fileUriForOpen(File(item.filePath)) }.getOrNull()
 * ?: return` — bila `FileProvider.getUriForFile` menolak berkas di
 * luar path provider (atau `filePath` null), unduhan selesai tak
 * dibuka dan tak ada toast/pesan apa pun, padahal `openDownload`
 * memakai toast `no_app_to_open` untuk jalur yang sama. Bagian
 * `startActivity` yang gagal sudah ber-toast sejak #1865; yang
 * diam hanya kegagalan pemetaan URI ini.
 *
 * Yang dikunci di sini adalah WIRING-nya: kedua cabang wajib
 * memakai helper `autoOpenUri`, dan helper itu wajib memberi toast
 * `no_app_to_open` bila URI-nya null. `FileProvider` dan `Toast`
 * adalah API Android sehingga perilaku runtime-nya tidak bisa
 * dieksekusi di unit test JVM — yang dijaga adalah posisi dan
 * bentuk pemakaiannya di sumber, mengikuti preseden
 * `ActivityFinishingGuardTest`.
 */
class AutoOpenUriToastTest {

    private fun source(rel: String): String {
        val found = SourceLocator.findSource(rel)
        assertTrue("$rel tidak ditemukan", found != null)
        return found!!.readText()
    }

    // Buang komentar blok (/** ... */) dan baris (// ...): komentar
    // di atas fungsi menyebut pola yang sama — itu bukan pemakaian
    // kode. (Salinan penstrip ActivityFinishingGuardTest.)
    private fun stripComments(src: String): String {
        val noBlock = src.replace(Regex("/\\*.*?\\*/", RegexOption.DOT_MATCHES_ALL), "")
        return noBlock.lines().joinToString("\n") { line ->
            val idx = line.indexOf("//")
            if (idx >= 0) line.substring(0, idx) else line
        }
    }

    // Badan satu fungsi: dari tanda tangannya sampai anggota
    // berikutnya di indentasi yang sama (private/override/fun).
    private fun functionBody(src: String, signature: String): String {
        val start = src.indexOf(signature)
        assertTrue("fungsi $signature tidak ditemukan", start >= 0)
        val rest = src.substring(start + signature.length)
        val ends = listOf("\n    private ", "\n    override ", "\n    internal ", "\n    fun ")
            .map { rest.indexOf(it) }.filter { it >= 0 }
        val end = if (ends.isEmpty()) rest.length else ends.min()
        return rest.substring(0, end)
    }

    @Test
    fun `autoOpenSingle tak lagi memetakan URI sendiri secara diam`() {
        val src = stripComments(source("src/main/java/com/tasirin/httpdownloadmanager/MainActivity.kt"))
        val body = functionBody(src, "private fun autoOpenSingle(item: DownloadItem)")
        assertTrue("autoOpenSingle masih memanggil fileUriForOpen langsung", !body.contains("fileUriForOpen"))
        assertTrue("autoOpenSingle masih memakai getOrNull diam", !body.contains("getOrNull()"))
        val calls = body.split("autoOpenUri(item) ?: return").size - 1
        assertEquals("kedua cabang autoOpenSingle harus memakai autoOpenUri", 2, calls)
        // Issue #2304: cabang APK wajib lewat openApk (cek izin
        // install), bukan intent installer langsung.
        assertTrue("cabang APK auto-open harus memakai openApk", body.contains("openApk(uri)"))
    }

    @Test
    fun `autoOpenUri memberi toast bila URI null`() {
        val src = stripComments(source("src/main/java/com/tasirin/httpdownloadmanager/MainActivity.kt"))
        val body = functionBody(src, "private fun autoOpenUri(item: DownloadItem): Uri?")
        assertTrue("autoOpenUri harus memakai contentUri bila ada", body.contains("item.contentUri.toUri()"))
        assertTrue("autoOpenUri harus memetakan filePath lewat fileUriForOpen", body.contains("runCatching { fileUriForOpen(File(item.filePath)) }.getOrNull()"))
        val nullCheck = body.indexOf("if (uri == null)")
        assertTrue("autoOpenUri harus memeriksa uri null", nullCheck >= 0)
        val toast = body.indexOf("Toast.makeText(this, R.string.no_app_to_open", nullCheck)
        assertTrue("autoOpenUri harus memberi toast no_app_to_open bila uri null", toast >= 0)
    }
}
