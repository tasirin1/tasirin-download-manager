package com.tasirin.httpdownloadmanager.remote

import com.tasirin.httpdownloadmanager.SourceLocator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Pengunci call-site pindah media tanpa-follow-symlink (issue #1942).
 *
 * `moveMediaToFile` mengklaim berkas target secara atomik via
 * `createNewFile` (`claimFileTarget`) — itu hanya menutup lubang
 * pra-tanam — lalu menulis lewat `claimed.outputStream()` polos
 * sesudah panggilan binder `resolver.openInputStream(uri)`. Di
 * jendela klaim→buka itu symlink bisa ditukar: byte media ditulis
 * mengikuti tautan ke luar folder tujuan, lalu sumber dihapus.
 * Kelas ancaman yang sama dengan staging #1892, yang sudah ditutup
 * dengan `openClaimedNoFollowOutput` (O_WRONLY|O_NOFOLLOW|O_TRUNC).
 *
 * Yang dikunci di sini adalah WIRING-nya: `moveMediaToFile` harus
 * membuka klaim lewat `openClaimedNoFollowOutput(claimed)`, dan
 * bila bukaan itu ditolak (symlink ditanam di jendela), salinan
 * harus gagal tertutup — klaim dibuang, sumber TIDAK dihapus.
 * `Os.open` adalah stub di unit test JVM, jadi perilaku `open` itu
 * sendiri tidak bisa dieksekusi di sini — yang dijaga adalah posisi
 * dan bentuk pemakaiannya di sumber, mengikuti preseden
 * `StagingNoFollowTest` (#1892).
 */
class MoveMediaNoFollowTest {

    private fun source(rel: String): String {
        val found = SourceLocator.findSource(rel)
        assertTrue(
            "$rel tidak ditemukan (user.dir=" + System.getProperty("user.dir") + ")",
            found != null
        )
        return found!!.readText()
    }

    /** Buang komentar + literal string/char: komentar di call-site
     *  menyebut nama helper sehingga hitungan mentah bohong.
     *  (Salinan penstrip `StagingNoFollowTest`.) */
    private fun stripNonCode(src: String): String {
        val out = StringBuilder(src.length)
        var i = 0
        val n = src.length
        while (i < n) {
            val c = src[i]
            when {
                c == '/' && i + 1 < n && src[i + 1] == '/' -> {
                    while (i < n && src[i] != '\n') i++
                }
                c == '/' && i + 1 < n && src[i + 1] == '*' -> {
                    i += 2
                    var depth = 1
                    while (i < n && depth > 0) {
                        if (src[i] == '/' && i + 1 < n && src[i + 1] == '*') {
                            depth++; i += 2
                        } else if (src[i] == '*' && i + 1 < n && src[i + 1] == '/') {
                            depth--; i += 2
                        } else {
                            i++
                        }
                    }
                    out.append(' ')
                }
                c == '"' && i + 2 < n && src[i + 1] == '"' && src[i + 2] == '"' -> {
                    i += 3
                    while (i < n && !(src[i] == '"' && i + 2 < n && src[i + 1] == '"' && src[i + 2] == '"')) i++
                    i = minOf(n, i + 3)
                    out.append("\"\"")
                }
                c == '"' -> {
                    i++
                    while (i < n && src[i] != '"') {
                        if (src[i] == '\\') i++
                        i++
                    }
                    i = minOf(n, i + 1)
                    out.append("\"\"")
                }
                c == '\'' -> {
                    i++
                    while (i < n && src[i] != '\'') {
                        if (src[i] == '\\') i++
                        i++
                    }
                    i = minOf(n, i + 1)
                    out.append("''")
                }
                else -> {
                    out.append(c)
                    i++
                }
            }
        }
        return out.toString()
    }

    private fun bodyOf(src: String, funAnchor: String): String {
        val decl = src.indexOf(funAnchor)
        assertTrue("deklarasi $funAnchor tidak ditemukan", decl >= 0)
        val open = src.indexOf('{', decl)
        assertTrue("badan $funAnchor tidak ditemukan", open >= 0)
        var depth = 0
        var i = open
        while (i < src.length) {
            when (src[i]) {
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) return src.substring(open, i + 1)
                }
            }
            i++
        }
        fail("kurung kurawal $funAnchor tak seimbang")
        error("unreachable")
    }

    private fun countOccurrences(src: String, needle: String): Int {
        var count = 0
        var i = src.indexOf(needle)
        while (i >= 0) {
            count++
            i = src.indexOf(needle, i + needle.length)
        }
        return count
    }

    private fun serverStripped(): String {
        val rel = "src/main/java/com/tasirin/httpdownloadmanager/remote/HttpControlServer.kt"
        return stripNonCode(source(rel))
    }

    @Test
    fun `moveMediaToFile membuka klaim tanpa mengikuti symlink`() {
        val body = bodyOf(serverStripped(), "fun moveMediaToFile(")
        assertEquals(
            "moveMediaToFile tak boleh membuka klaim dengan outputStream polos",
            0, countOccurrences(body, "claimed.outputStream()")
        )
        assertEquals(
            "moveMediaToFile harus membuka klaim tepat sekali lewat openClaimedNoFollowOutput",
            1, countOccurrences(body, "openClaimedNoFollowOutput(claimed)")
        )
    }

    @Test
    fun `moveMediaToFile gagal tertutup bila bukaan klaim ditolak`() {
        val body = bodyOf(serverStripped(), "fun moveMediaToFile(")
        // Bukaan NO_FOLLOW yang gagal melempar di dalam runCatching,
        // sehingga written=false dan cabang ini yang berjalan.
        assertTrue(
            "moveMediaToFile harus memeriksa hasil salin sebelum menghapus sumber",
            body.contains("if (!written)")
        )
        assertTrue(
            "salinan gagal harus membuang berkas klaim",
            body.contains("claimed.delete()")
        )
        // Urutan gagal-tertutup: klaim dibuang + return false SEBELUM
        // sumber disentuh — sumber media tidak boleh terhapus bila
        // byte-nya tidak pernah sampai ke tujuan.
        val claimDelete = body.indexOf("claimed.delete()")
        val sourceDelete = body.indexOf("resolver.delete(uri")
        assertTrue("resolver.delete(uri tidak ditemukan", sourceDelete >= 0)
        assertTrue(
            "klaim harus dibuang sebelum sumber dihapus",
            claimDelete >= 0 && claimDelete < sourceDelete
        )
        val failedBranch = body.substring(body.indexOf("if (!written)"), sourceDelete)
        assertTrue(
            "salinan gagal harus mengembalikan false tanpa menyentuh sumber",
            failedBranch.contains("return false")
        )
    }

    @Test
    fun `HttpControlServer mengimpor openClaimedNoFollowOutput dari util`() {
        assertTrue(
            "HttpControlServer harus mengimpor openClaimedNoFollowOutput",
            serverStripped().contains(
                "import com.tasirin.httpdownloadmanager.util.openClaimedNoFollowOutput"
            )
        )
    }
}
