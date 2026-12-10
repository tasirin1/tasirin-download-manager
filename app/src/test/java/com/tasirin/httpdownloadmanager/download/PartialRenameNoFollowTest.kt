package com.tasirin.httpdownloadmanager.download

import com.tasirin.httpdownloadmanager.SourceLocator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pengunci call-site rename .part saat nama final berubah
 * (issue #2128, residu #2111).
 *
 * `runSingle` mengklaim nama final baru lalu memindahkan `.part`
 * lama ke `.part` baru. `renameTo` polos memindahkan symlink yang
 * ditanam di path `.part` lama (atau menimpa berkas biasa di path
 * `.part` baru) — satu-satunya pemakaian `renameTo` nyata yang
 * tersisa di `DownloadEngine` sesudah #2111 mengganti lima situs
 * jalur pendahulu/rollback. Situs ini wajib memakai
 * `FileSaver.renameRegularFile`, yang mencegat symlink sumber
 * dengan `lstat` tepat sebelum rename dan memverifikasi target
 * sesudah rename (membatalkan pindahan bila yang dipindah ternyata
 * tautan). `Os.lstat` adalah stub di unit test JVM, jadi perilaku
 * `lstat` itu sendiri tidak bisa dieksekusi di sini — yang dijaga
 * adalah posisi dan bentuk pemakaiannya di sumber, mengikuti
 * preseden `PredecessorRenameNoFollowTest` (#2111).
 */
class PartialRenameNoFollowTest {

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
     *  (Salinan penstrip `PredecessorRenameNoFollowTest`.) */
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

    private fun engineStripped(): String {
        val rel = "src/main/java/com/tasirin/httpdownloadmanager/download/DownloadEngine.kt"
        return stripNonCode(source(rel))
    }

    @Test
    fun `runSingle memindahkan part ke nama final lewat renameRegularFile bukan renameTo langsung`() {
        val body = bodyOf(engineStripped(), "fun runSingle(")
        assertEquals(
            "runSingle tak boleh lagi renameTo langsung (tautan ikut pindah, #2128)",
            0, countOccurrences(body, ".renameTo(")
        )
        assertEquals(
            "runSingle harus memindahkan .part ke nama final lewat renameRegularFile (#2128)",
            1, countOccurrences(body, "saver.renameRegularFile(partialFile, newPartial)")
        )
    }

    @Test
    fun `DownloadEngine tak lagi memakai renameTo langsung di mana pun`() {
        assertEquals(
            "satu-satunya renameTo nyata di DownloadEngine adalah situs #2128 yang kini diganti",
            0, countOccurrences(engineStripped(), ".renameTo(")
        )
    }
}
