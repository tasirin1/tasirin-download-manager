package com.tasirin.httpdownloadmanager.util

import com.tasirin.httpdownloadmanager.SourceLocator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Pengunci call-site penolakan symlink di rename() / organizeByType
 * (issue #2007).
 *
 * `renameTo` memindahkan tautannya sendiri, bukan isinya: berkas
 * terbitan yang ditukar symlink ke berkas lain tepat sebelum rename
 * membuat item menunjuk isi berkas yang salah. `rename()` hanya
 * memeriksa `isFile` + `isPublishedFileAllowed` — keduanya mengikuti
 * symlink — dan jendela di antara cek itu dan `renameTo` dilebarkan
 * I/O `uniqueTargetFile`; `organizeByType` cabang filePath bahkan
 * memanggil `renameTo` tanpa validasi apa pun pada sumbernya.
 *
 * Yang dikunci di sini adalah WIRING-nya: kedua cabang harus memindah
 * lewat `renameRegularFile`, dan helper itu harus (1) mencegat symlink
 * sumber dengan `lstat` tepat sebelum rename, lalu (2) memverifikasi
 * target sesudah rename dan membatalkan pindahan (rename kembali ke
 * sumber) bila yang dipindah ternyata tautan — penukaran yang menang
 * di antara cek dan rename tetap tertangkap. `Os.lstat` adalah stub di
 * unit test JVM, jadi perilaku `lstat` itu sendiri tidak bisa
 * dieksekusi di sini — yang dijaga adalah posisi dan bentuk
 * pemakaiannya di sumber, mengikuti preseden `PublishNoFollowTest`
 * (#1947) dan `StagingNoFollowTest` (#1892).
 */
class RenameSymlinkTest {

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

    private fun fileSaverStripped(): String {
        val rel = "src/main/java/com/tasirin/httpdownloadmanager/util/FileSaver.kt"
        return stripNonCode(source(rel))
    }

    @Test
    fun `rename cabang filePath memindah lewat renameRegularFile bukan renameTo langsung`() {
        val body = bodyOf(fileSaverStripped(), "fun rename(item:")
        assertEquals(
            "rename cabang filePath tak boleh lagi renameTo langsung (tautan ikut pindah)",
            0, countOccurrences(body, "file.renameTo(target)")
        )
        assertEquals(
            "rename cabang filePath harus memindah lewat renameRegularFile",
            1, countOccurrences(body, "renameRegularFile(file, target)")
        )
    }

    @Test
    fun `organizeByType cabang filePath memindah lewat renameRegularFile bukan renameTo langsung`() {
        val body = bodyOf(fileSaverStripped(), "fun organizeByType(result:")
        assertEquals(
            "organizeByType cabang filePath tak boleh lagi renameTo langsung (tautan ikut pindah)",
            0, countOccurrences(body, "file.renameTo(target)")
        )
        assertEquals(
            "organizeByType cabang filePath harus memindah lewat renameRegularFile",
            1, countOccurrences(body, "renameRegularFile(file, target)")
        )
    }

    @Test
    fun `renameRegularFile mencegat symlink sumber sebelum rename`() {
        val body = bodyOf(fileSaverStripped(), "fun renameRegularFile(source:")
        val gate = body.indexOf("isPlantedSymlink(source)")
        val rename = body.indexOf("source.renameTo(target)")
        assertTrue(
            "renameRegularFile harus mencegat symlink sumber sebelum rename",
            gate >= 0 && rename >= 0 && gate < rename
        )
    }

    @Test
    fun `renameRegularFile memverifikasi target sesudah rename dan membatalkan pindahan symlink`() {
        val body = bodyOf(fileSaverStripped(), "fun renameRegularFile(source:")
        val rename = body.indexOf("source.renameTo(target)")
        val verify = body.indexOf("isPlantedSymlink(target)")
        assertTrue(
            "renameRegularFile harus memverifikasi target sesudah rename",
            rename >= 0 && verify >= 0 && verify > rename
        )
        assertTrue(
            "target yang ternyata symlink harus direname kembali ke sumber (pindahan dibatalkan)",
            body.contains("target.renameTo(source)")
        )
    }
}
