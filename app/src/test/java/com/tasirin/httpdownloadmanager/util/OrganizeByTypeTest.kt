package com.tasirin.httpdownloadmanager.util

import com.tasirin.httpdownloadmanager.SourceLocator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Pengunci call-site validasi kanonik cabang filePath organizeByType
 * (issue #1893, lolos dari #1639).
 *
 * Cabang filePath `organizeByType` dulu membangun `File(parent, sub)`
 * lalu `mkdirs()`/`renameTo` tanpa satu pun pemeriksaan — symlink
 * bernama `Videos` yang ditanam di folder terbitan bersama membuat
 * berkas yang baru diterbitkan (dan klaim kosong `uniqueTargetFile`)
 * mendarat di target symlink di luar folder yang dimaksud. Semua jalur
 * publish/tulis lain sudah memakai `preparedWriteDir` (#1639:
 * kanonikkan segar + nilai ulang terhadap root tulis saat ini, buat
 * bila belum ada, lalu kanonikkan + nilai ULANG).
 *
 * Yang dikunci di sini adalah WIRING-nya: cabang filePath harus
 * melewati `preparedWriteDir` dan gagal-tertutup (`return result`,
 * berkas tetap di folder asal) bila validasi menolak. `FileSaver`
 * butuh Context Android sehingga perilaku symlink itu sendiri tidak
 * bisa dieksekusi di unit test JVM — yang dijaga adalah posisi dan
 * bentuk pemakaiannya di sumber, mengikuti preseden
 * `StagingNoFollowTest`.
 */
class OrganizeByTypeTest {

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

    private fun fileSaverStripped(): String {
        val rel = "src/main/java/com/tasirin/httpdownloadmanager/util/FileSaver.kt"
        return stripNonCode(source(rel))
    }

    @Test
    fun `cabang filePath organizeByType memakai preparedWriteDir untuk subfolder`() {
        val body = bodyOf(fileSaverStripped(), "fun organizeByType(")
        assertEquals(
            "cabang filePath organizeByType harus membangun subfolder tepat sekali lewat preparedWriteDir",
            1, countOccurrences(body, "preparedWriteDir(File(parent, sub))")
        )
        assertEquals(
            "cabang filePath organizeByType tak boleh lagi membangun subfolder mentah File(parent, sub)",
            0, countOccurrences(body, "val subDir = File(parent, sub)")
        )
        assertEquals(
            "cabang filePath organizeByType tak boleh lagi mkdirs() sendiri di luar preparedWriteDir",
            0, countOccurrences(body, "subDir.mkdirs()")
        )
    }

    @Test
    fun `cabang filePath organizeByType gagal-tertutup bila validasi kanonik menolak`() {
        val body = bodyOf(fileSaverStripped(), "fun organizeByType(")
        assertTrue(
            "subfolder yang ditolak validasi kanonik harus mengembalikan result tak berubah (berkas tetap di folder asal)",
            body.contains("preparedWriteDir(File(parent, sub)) ?: return result")
        )
    }

    @Test
    fun `klaim target filePath dibuat di dalam subfolder yang sudah divalidasi`() {
        val body = bodyOf(fileSaverStripped(), "fun organizeByType(")
        assertEquals(
            "uniqueTargetFile cabang filePath harus memakai subDir hasil preparedWriteDir",
            1, countOccurrences(body, "uniqueTargetFile(File(subDir, file.name))")
        )
    }

    @Test
    fun `cabang filePath organizeByType membersihkan subfolder baru bila pasca-cek induk gagal`() {
        val body = bodyOf(fileSaverStripped(), "fun organizeByType(")
        assertTrue(
            "organizeByType harus mencatat keberadaan subfolder sebelum preparedWriteDir (issue #2249)",
            body.contains("val subDirExisted = File(parent, sub).isDirectory")
        )
        // Dua helper pembersihan (issue #2364): cabang SAF dan
        // cabang filePath, masing-masing hanya menghapus subfolder
        // yang baru dibuat panggilan ini dan masih kosong.
        assertEquals(
            "organizeByType hanya boleh menghapus subfolder tujuan di dua helper pembersihan",
            2, countOccurrences(body, "subDir.delete()")
        )
        assertTrue(
            "subfolder hanya dihapus bila baru dibuat dan kosong",
            body.contains("!subDirExisted") && body.contains("subDir.list()?.isEmpty() == true")
        )
        assertTrue(
            "cabang SAF hanya menghapus subfolder yang baru dibuatnya",
            body.contains("existingSubDir == null")
        )
        val claimAt = body.lastIndexOf("deleteEmptyClaimIfDirStable(")
        val cleanupAt = body.lastIndexOf("cleanupNewSubDir()")
        assertTrue(
            "pembersihan subfolder harus dipanggil sesudah klaim target kosong dibuang",
            claimAt >= 0 && cleanupAt >= 0 && claimAt < cleanupAt
        )
    }

    @Test
    fun `preparedWriteDir memvalidasi ulang sesudah mkdirs`() {
        val body = bodyOf(fileSaverStripped(), "fun preparedWriteDir(")
        assertEquals(
            "preparedWriteDir harus memanggil validatedWriteDir dua kali (sebelum + sesudah mkdirs)",
            2, countOccurrences(body, "validatedWriteDir(")
        )
        assertTrue(
            "preparedWriteDir harus membuat direktori bila belum ada",
            body.contains("mkdirs()")
        )
    }
}
