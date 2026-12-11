package com.tasirin.httpdownloadmanager.remote

import com.tasirin.httpdownloadmanager.SourceLocator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pengunci call-site jalur cepat rename/move remote tanpa-follow
 * (issue #2161).
 *
 * `fsActionFiles` memeriksa symlink hanya untuk direktori
 * (`hasEscapingSymlink` dijaga `file.isDirectory`) dan hanya di
 * fallback salin `move` (`isSingleFileEscaping` + bukaan
 * `O_NOFOLLOW`) — sedangkan kedua jalur cepat `renameTo` (cabang
 * `rename` dan jalur cepat cabang `move`) memindahkan symlink
 * berkas tunggal tanpa cek apa pun: tautan ke luar root bisa
 * dipindah nama / dipindah folder lewat remote lalu menetap di
 * dalam root sebagai tautan ke luar root. Kedua jalur cepat kini
 * memakai `FileSaver.renameRegularFile`, yang mencegat symlink
 * sumber dengan `lstat` tepat sebelum rename dan memverifikasi
 * target sesudah rename (membatalkan pindahan bila yang dipindah
 * ternyata tautan). `Os.lstat` adalah stub di unit test JVM, jadi
 * perilaku `lstat` itu sendiri tidak bisa dieksekusi di sini — yang
 * dijaga adalah posisi dan bentuk pemakaiannya di sumber, mengikuti
 * preseden `MoveFallbackNoFollowTest` (#2060) dan
 * `PredecessorRenameNoFollowTest` (#2111).
 *
 * Catatan dugaan di body issue (apakah tautan hasil rename bisa
 * dibaca lewat endpoint mana pun): jalur baca yang dicek
 * meng-kanonikalkan ulang (`serveFile` lewat `openNoFollowInput`,
 * `isFsPathAllowed` memakai kanonikal), jadi temuan ini ditutup
 * sebagai celah laten — tautan tak lagi bisa menetap lewat jalur
 * cepat, tanpa mengubah semantik baca.
 */
class RemoteFastRenameNoFollowTest {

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
     *  (Salinan penstrip `MoveFallbackNoFollowTest`.) */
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

    @Test
    fun `jalur cepat rename dan move remote memakai renameRegularFile bukan renameTo langsung`() {
        val body = bodyOf(serverStripped(), "fun fsActionFiles(")
        assertEquals(
            "fsActionFiles tak boleh lagi renameTo langsung (tautan berkas tunggal ikut pindah, #2161)",
            0, countOccurrences(body, ".renameTo(")
        )
        // Empat situs: percobaan pertama + coba ulang sesudah klaim
        // kosong milik sendiri dihapus, di masing-masing cabang
        // rename dan move (pola klaim target). Semuanya wajib lewat
        // renameRegularFile, tak satu pun renameTo langsung di atas.
        assertEquals(
            "kedua jalur cepat (rename + move) harus lewat renameRegularFile (#2161)",
            4, countOccurrences(body, "renameRegularFile(file, target)")
        )
    }

    @Test
    fun `cek symlink direktori di jalur cepat tetap ada di samping renameRegularFile`() {
        val body = bodyOf(serverStripped(), "fun fsActionFiles(")
        assertTrue(
            "penjaga hasEscapingSymlink untuk direktori di jalur cepat jangan hilang saat ganti rename (#2161)",
            body.contains("hasEscapingSymlink(file, canonicalFsRoots())")
        )
    }
}
