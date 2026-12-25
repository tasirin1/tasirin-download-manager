package com.tasirin.httpdownloadmanager.remote

import com.tasirin.httpdownloadmanager.SourceLocator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pengunci call-site ZIP tanpa-follow-symlink (issue #2034).
 *
 * `zipFile`/`zipTokens` memeriksa `canonicalPath` + `isFileAllowed`
 * lalu membuka lewat `File.inputStream()` polos — symlink yang
 * ditukar di antara cek dan buka ikut ter-zip isinya. Kini keduanya
 * membuka lewat `openInput` yang bawaannya `openNoFollowInput`
 * (`O_RDONLY|O_NOFOLLOW` atomik, pola #1945/#2003/#2033): symlink
 * membuat open gagal (ELOOP) dan berkas/token terlewat (#866/#857).
 *
 * Yang dikunci di sini adalah WIRING-nya: tidak ada lagi bukaan
 * `inputStream()` polos atas berkas ZIP, kedua jalur memakai
 * `openInput`, dan bawaan keduanya adalah `openNoFollowInput`.
 * `Os.open` adalah stub di unit test JVM, jadi perilaku `open` itu
 * sendiri tidak bisa dieksekusi di sini — yang dijaga adalah posisi
 * dan bentuk pemakaiannya di sumber, mengikuti preseden
 * `ServePartialNoFollowTest` (#1945/#2003/#2033). Perilaku pelepas
 * reservasi dedup saat buka gagal diuji eksekusi di `ZipCreatorTest`
 * (pembuka suntikan yang meniru penolakan symlink).
 */
class ZipNoFollowTest {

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
     *  (Salinan penstrip `ServePartialNoFollowTest`.) */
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

    private fun countOccurrences(src: String, needle: String): Int {
        var count = 0
        var i = src.indexOf(needle)
        while (i >= 0) {
            count++
            i = src.indexOf(needle, i + needle.length)
        }
        return count
    }

    private fun zipStripped(): String {
        val rel = "src/main/java/com/tasirin/httpdownloadmanager/remote/ZipCreator.kt"
        return stripNonCode(source(rel))
    }

    @Test
    fun `ZipCreator tidak lagi membuka berkas ZIP dengan inputStream polos`() {
        val src = zipStripped()
        assertEquals(
            "ZipCreator tak boleh membuka berkas dengan inputStream() polos (issue #2034)",
            0, countOccurrences(src, ".inputStream()")
        )
    }

    @Test
    fun `zipFile dan zipTokens membuka berkas lewat openInput`() {
        val src = zipStripped()
        assertEquals(
            "zipFile harus membuka berkas lewat openInput(file) (issue #2034)",
            1, countOccurrences(src, "openInput(file)")
        )
        assertEquals(
            "zipTokens harus membuka berkas token datar lewat openInput(f) (issue #2034)",
            1, countOccurrences(src, "openInput(f)")
        )
        assertEquals(
            "rekursi zipFile dan cabang direktori zipTokens harus meneruskan openInput (issue #2034)",
            2, countOccurrences(src, "openInput = openInput")
        )
    }

    @Test
    fun `induk ZIP dinilai ulang sesudah buka bukan sebelumnya`() {
        // Issue #2867: cek induk sebelum buka menyisakan jendela
        // balapan parent-swap; kedua jalur wajib membuka dulu
        // baru menilai ulang induk (pola jalur serve), menutup
        // stream dan melewati entri/token bila induk berubah.
        val src = zipStripped()
        val openFileAt = src.indexOf("openInput(file)")
        val checkFileAt = src.indexOf("dirStillCanonical(parent, parentCanon)")
        assertTrue("zipFile harus membuka sebelum cek induk", openFileAt >= 0)
        assertTrue(
            "cek induk zipFile harus sesudah openInput(file) (issue #2867)",
            checkFileAt > openFileAt
        )
        val openTokenAt = src.indexOf("openInput(f)")
        val checkTokenAt = src.indexOf("dirStillCanonical(tokenParent, tokenParentCanon)")
        assertTrue("zipTokens harus membuka sebelum cek induk", openTokenAt >= 0)
        assertTrue(
            "cek induk zipTokens harus sesudah openInput(f) (issue #2867)",
            checkTokenAt > openTokenAt
        )
    }

    @Test
    fun `bawaan openInput adalah openNoFollowInput`() {
        val src = zipStripped()
        assertEquals(
            "kedua bawaan openInput (zipFile + zipTokens) harus openNoFollowInput (issue #2034)",
            2, countOccurrences(
                src,
                "openInput: (File) -> InputStream = { f -> openNoFollowInput(f) }"
            )
        )
        assertTrue(
            "ZipCreator harus mengimpor openNoFollowInput dari util",
            src.contains("import com.tasirin.httpdownloadmanager.util.openNoFollowInput")
        )
    }
}
