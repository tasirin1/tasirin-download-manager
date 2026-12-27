package com.tasirin.httpdownloadmanager.util

import com.tasirin.httpdownloadmanager.SourceLocator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Pengunci wiring validasi kepemilikan contentUri di rename/move
 * (issue #1913, residu #1867).
 *
 * Cabang filePath rename/move sudah dijaga `isPublishedFileAllowed`
 * (#1867) dan hapus sudah dijaga `isOwnedContentUri`, tetapi cabang
 * contentUri rename (`update` MediaStore / `renameDocument` SAF)
 * dan kedua situs baca move (`openInputStream` atas contentUri
 * tanaman) berjalan tanpa satu pun cek kepemilikan — item dari daftar
 * impor/rusak yang menunjuk media aplikasi lain bisa diganti namanya
 * dan disalin utuh ke folder tujuan.
 *
 * `FileSaver` butuh Context Android sehingga perilaku provider itu
 * sendiri tidak bisa dieksekusi di unit test JVM — yang dijaga
 * adalah posisi dan bentuk pemakaiannya di sumber, mengikuti preseden
 * `StagingNoFollowTest` / `OrganizeByTypeTest`: rename menolak URI
 * tak dimiliki SEBELUM menyentuh provider, dan move hanya membuka
 * stream dari URI yang sudah lolos penjaga yang sama dengan hapus.
 */
class MoveRenameContentUriOwnershipTest {

    private fun source(rel: String): String {
        val found = SourceLocator.findSource(rel)
        assertTrue("$rel tidak ditemukan (user.dir=" + System.getProperty("user.dir") + ")", found != null)
        return found!!.readText()
    }

    /** Buang komentar + literal string/char: komentar di call-site menyebut nama helper sehingga hitungan mentah bohong. (Salinan penstrip `StagingNoFollowTest`.) */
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
    fun `rename menolak contentUri tak dimiliki sebelum menyentuh provider`() {
        val body = bodyOf(fileSaverStripped(), "fun rename(")
        assertEquals("rename harus memeriksa kepemilikan contentUri tepat sekali", 1, countOccurrences(body, "isOwnedContentUri(uri,"))
        val gate = body.indexOf("isOwnedContentUri(uri,")
        assertTrue("gerbang rename harus sebelum update MediaStore", gate >= 0 && gate < body.indexOf("contentResolver.update("))
        assertTrue("gerbang rename harus sebelum renameDocument SAF", gate < body.indexOf("renameDocument("))
        assertTrue("rename yang ditolak harus kembali null", body.indexOf("return null", gate) in gate + 1 until body.indexOf("contentResolver.update("))
    }

    @Test
    fun `move hanya membuka stream dari contentUri yang sudah lolos penjaga`() {
        val body = bodyOf(fileSaverStripped(), "fun move(")
        assertEquals("move tak boleh lagi membuka stream dari item.contentUri mentah", 0, countOccurrences(body, "openInputStream(item.contentUri"))
        assertEquals("situs baca move harus memakai URI yang sudah terjaga", 1, countOccurrences(body, "openInputStream(srcContentUri.toUri())"))
        // Issue #2537: contentUri basi jatuh ke filePath.
        assertTrue(body.contains("attemptMoveCopy(preferFile = true)"))
        assertTrue("move harus memeriksa kepemilikan contentUri", body.contains("isOwnedContentUri(it.toUri(), knownDirs)"))
        val gate = body.indexOf("val srcContentUri")
        assertTrue("gerbang move harus sebelum situs baca pertama", gate >= 0 && gate < body.indexOf("openInputStream(srcContentUri.toUri())"))
    }

    @Test
    fun `dokumen ESP tanpa hibah dimiliki bila induknya direktori terbit dikenal`() {
        // Issue #2426: rute ESP tak punya hibah persisten, jadi
        // kepemilikan dibuktikan path docId-nya, bukan hibah.
        val known = setOf("/storage/ABCD/Film")
        val roots = listOf("/storage/emulated/0/Download")
        assertTrue(isEspDocPathOwned("/storage/ABCD/Film/a.mp4", known, roots))
        assertFalse(isEspDocPathOwned("/storage/ABCD/Film2/a.mp4", known, roots))
        assertFalse(isEspDocPathOwned("/storage/ABCD/Lain/a.mp4", known, roots))
        assertTrue(isEspDocPathOwned("/storage/emulated/0/Download/Sub/a.mp4", known, roots))
        assertFalse(isEspDocPathOwned("/storage/emulated/0/DownloadSaya/a.mp4", known, roots))
        assertFalse(isEspDocPathOwned("a.mp4", known, roots))
        val body = bodyOf(fileSaverStripped(), "fun isOwnedContentUri(")
        assertTrue(
            "cabang ESP harus menerima bukti path selain hibah",
            body.contains("isUnderPersistedTree(uri) || isEspDocOwned(uri, knownDirs)")
        )
    }

    @Test
    fun `organize SAF mempertahankan filePath pasangan`() {
        val body = bodyOf(fileSaverStripped(), "fun organizeByType(")
        assertEquals(
            "kedua hasil organize SAF harus membawa filePath pasangan ke subfolder",
            2, countOccurrences(body, "filePath = organizedSiblingPath(result.filePath, sub,")
        )
    }

    @Test
    fun `move membaca filePath tanpa mengikuti symlink di kedua situs baca`() {
        val body = bodyOf(fileSaverStripped(), "fun move(")
        assertTrue("move harus tetap menjaga sumber filePath", body.contains("isPublishedFileAllowed(File(it), knownDirs)"))
        // (issue #1953): validasi meng-kanonikkan saat dicek, tetapi
        // File(...).inputStream() mengikuti symlink yang ditanam
        // sesudahnya — kedua situs baca kini memakai openNoFollowInput
        // (O_RDONLY|O_NOFOLLOW atomik, #1945) sehingga tautan yang
        // ditanam di jendela dalam-panggilan membuat open gagal (ELOOP).
        assertEquals("move tak boleh lagi membaca filePath lewat inputStream polos", 0, countOccurrences(body, "File(srcFilePath).inputStream()"))
        assertEquals("move harus membuka stream filePath yang terjaga lewat helper bersama", 1, countOccurrences(body, "openNoFollowInput(File(srcFilePath))"))
    }

    @Test
    fun `gerbang folder SAF fail-closed saat mime tak terbaca`() {
        // Issue #2977, ekspektasi port-2977.py.
        assertFalse(safDocMayBeOwned("vnd.android.document/directory", true))
        assertTrue(safDocMayBeOwned("video/mp4", false))
        assertTrue(safDocMayBeOwned("application/octet-stream", false))
        assertFalse(safDocMayBeOwned(null, false))
        assertTrue(safDocMayBeOwned(null, true))
    }

    @Test
    fun `sidecar mengikuti rename dan organize SAF MediaStore`() {
        // Issue #2537.
        val rename = bodyOf(fileSaverStripped(), "fun rename(")
        assertEquals(2, countOccurrences(rename, "followSidecars("))
        val organize = bodyOf(fileSaverStripped(), "fun organizeByType(")
        assertEquals(3, countOccurrences(organize, "followSidecars("))
    }
}
