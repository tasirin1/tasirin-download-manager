package com.tasirin.httpdownloadmanager.remote

import com.tasirin.httpdownloadmanager.SourceLocator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pengunci call-site fallback salin move berkas tunggal tanpa-follow
 * (issue #2060).
 *
 * `copyTo` mengikuti symlink, dan kedua penjaga fallback salin
 * (`hasEscapingSymlink`, `hasEscapingFileSymlink`) dijaga
 * `file.isDirectory` — symlink berkas tunggal ke luar root lolos
 * sampai `copyTo`, isi target luar tersalin sebagai berkas biasa di
 * dalam root lalu bisa diunduh lewat remote, dan sumber (tautan)
 * ikut terhapus. Jalur cepat `renameTo` memindahkan tautannya
 * sendiri (aman) dan tidak disentuh di sini.
 *
 * Yang dikunci di sini adalah WIRING-nya: fallback berkas tunggal
 * harus (1) memvonis kanonikal berkas itu sendiri lewat
 * `isSingleFileEscaping` sebelum menyalin, dan (2) menyalin lewat
 * bukaan atomik tanpa-follow — sumber lewat `openNoFollowInput`
 * (symlink apa pun membuat open gagal ELOOP) dan target lewat
 * `openNewNoFollowOutput` (O_CREAT|O_EXCL: target yang muncul di
 * sela cek tetap melempar FileAlreadyExistsException seperti
 * `copyTo(overwrite = false)`, jadi catch #177 tetap melindunginya).
 * `Os.open` adalah stub di unit test JVM, jadi perilaku `open` itu
 * sendiri tidak bisa dieksekusi di sini — yang dijaga adalah posisi
 * dan bentuk pemakaiannya di sumber, mengikuti preseden
 * `StagingNoFollowTest` (#1892) dan `MoveMediaNoFollowTest` (#1942).
 */
class MoveFallbackNoFollowTest {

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
                    out.append("\"\"\"")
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
        error("kurung kurawal $funAnchor tak seimbang")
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

    private fun fileSaverStripped(): String {
        val rel = "src/main/java/com/tasirin/httpdownloadmanager/util/FileSaver.kt"
        return stripNonCode(source(rel))
    }

    @Test
    fun `fallback salin move berkas tunggal tak lagi memakai copyTo yang mengikuti symlink`() {
        val body = bodyOf(serverStripped(), "fun fsActionFiles(")
        assertEquals(
            "fsActionFiles tak boleh menyalin berkas tunggal lewat file copyTo yang mengikuti symlink",
            0, countOccurrences(body, "file.copyTo(")
        )
    }

    @Test
    fun `fallback salin move berkas tunggal membuka sumber dan target tanpa mengikuti symlink`() {
        val body = bodyOf(serverStripped(), "fun fsActionFiles(")
        assertTrue(
            "fallback berkas tunggal harus membuka sumber lewat openNoFollowInput",
            body.contains("openNoFollowInput(file)")
        )
        assertTrue(
            "fallback berkas tunggal harus membuat target lewat openNewNoFollowOutput",
            body.contains("openNewNoFollowOutput(target)")
        )
    }

    @Test
    fun `fallback salin move berkas tunggal memvonis kanonikal sebelum menyalin`() {
        val body = bodyOf(serverStripped(), "fun fsActionFiles(")
        assertTrue(
            "fallback berkas tunggal harus memvonis symlink lewat isSingleFileEscaping",
            body.contains("isSingleFileEscaping(file, canonicalFsRoots())")
        )
        // Urutan gagal-tertutup: vonis berdiri SEBELUM bukaan salin —
        // symlink yang sudah ada di path sumber ditolak tanpa menyentuh
        // target.
        val vonis = body.indexOf("isSingleFileEscaping(file, canonicalFsRoots())")
        val salin = body.indexOf("openNoFollowInput(file)")
        assertTrue(
            "vonis isSingleFileEscaping harus berdiri sebelum bukaan salin",
            vonis >= 0 && salin >= 0 && vonis < salin
        )
    }

    @Test
    fun `HttpControlServer mengimpor openNewNoFollowOutput dari util`() {
        assertTrue(
            "HttpControlServer harus mengimpor openNewNoFollowOutput",
            serverStripped().contains(
                "import com.tasirin.httpdownloadmanager.util.openNewNoFollowOutput"
            )
        )
    }

    @Test
    fun `openNewNoFollowOutput membuat target atomik tanpa menimpa dan tanpa mengikuti symlink`() {
        val body = bodyOf(fileSaverStripped(), "fun openNewNoFollowOutput(")
        assertTrue(
            "openNewNoFollowOutput harus memakai O_CREAT",
            body.contains("O_CREAT")
        )
        assertTrue(
            "openNewNoFollowOutput harus memakai O_EXCL agar target yang sudah ada tak tertimpa",
            body.contains("O_EXCL")
        )
        assertTrue(
            "openNewNoFollowOutput harus memakai O_NOFOLLOW agar symlink target tak diikuti",
            body.contains("O_NOFOLLOW")
        )
        assertTrue(
            "openNewNoFollowOutput harus memetakan EEXIST ke FileAlreadyExistsException agar catch 177 tetap melindungi target sah",
            body.contains("EEXIST") && body.contains("FileAlreadyExistsException")
        )
    }
}
