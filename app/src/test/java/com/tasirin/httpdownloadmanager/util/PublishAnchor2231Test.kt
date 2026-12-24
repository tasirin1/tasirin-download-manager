package com.tasirin.httpdownloadmanager.util

import com.tasirin.httpdownloadmanager.SourceLocator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Pengunci jangkar kanonikal induk rantai publish -> verify ->
 * organize/delete (issue #2231, residu #2200(1)).
 *
 * `PublishResult` dulu tak membawa kanonikal induk, jadi tiap langkah
 * menangkap kanonikal segar — bila induk sudah ditukar symlink
 * sebelum langkah itu, tangkapan segar menunjuk folder korban dan
 * pasca-cek lolos tautologis. Kini kanonikal induk ditangkap saat
 * publish (`parentCanon`), dibawa `PublishResult`, dipakai
 * `organizeByType` sebagai patokan, dipakai `computeDigest` sebagai
 * pra/pasca-cek di sekeliling pembacaan digest yang berdetik-detik,
 * dan dipakai `deletePublished` sebagai syarat hapus.
 *
 * `Os` adalah stub di unit test JVM, jadi wiring dikunci lewat tes
 * call-site mengikuti preseden `PublishParentSwapTest`; perilaku
 * penjaganya sendiri dibuktikan port Python 1:1 (12/12).
 */
class PublishAnchor2231Test {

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
     *  (Salinan penstrip `PublishParentSwapTest`.) */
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

    private fun fileSaverRaw(): String {
        val rel = "src/main/java/com/tasirin/httpdownloadmanager/util/FileSaver.kt"
        return source(rel)
    }

    private fun engineStripped(): String {
        val rel = "src/main/java/com/tasirin/httpdownloadmanager/download/DownloadEngine.kt"
        return stripNonCode(source(rel))
    }

    @Test
    fun `PublishResult membawa parentCanon`() {
        assertTrue(
            "PublishResult harus membawa jangkar kanonikal induk",
            fileSaverStripped().contains("val parentCanon: String? = null")
        )
    }

    @Test
    fun `publishFileIntoDir mengisi parentCanon dari trustedDir`() {
        val body = bodyOf(fileSaverStripped(), "fun publishFileIntoDir(")
        assertEquals(
            "publishFileIntoDir harus mengembalikan jangkar induk tepercaya",
            1, countOccurrences(body, "parentCanon = trustedDir")
        )
    }

    @Test
    fun `organizeByType memakai jangkar publish bukan tangkapan segar`() {
        val body = bodyOf(fileSaverStripped(), "fun organizeByType(")
        assertEquals(
            "organizeByType harus memakai parentCanon dari hasil publish sebagai patokan induk sumber",
            1, countOccurrences(body, "result.parentCanon")
        )
        // Jangkar sesudah rename diambil dari subDir hasil
        // preparedWriteDir yang tepercaya saat validasi (issue
        // #2365), bukan tangkapan kanonikal segar sesudah rename.
        assertTrue(
            "jangkar induk tujuan harus dari subDir hasil preparedWriteDir",
            body.contains("val newParentCanon = subDir.absolutePath")
        )
        assertTrue(
            "organizeByType harus jatuh ke tangkapan segar hanya bila hasil tanpa jangkar",
            body.contains("?: runCatching { parent.canonicalFile.absolutePath }.getOrNull()")
        )
        assertEquals(
            "organizeByType harus memperbarui jangkar ke induk tujuan sesudah rename",
            1, countOccurrences(body, "parentCanon = newParentCanon")
        )
    }

    @Test
    fun `deletePublished hanya menghapus bila induk masih kanonikal terhadap jangkar`() {
        val body = bodyOf(fileSaverStripped(), "fun deletePublished(")
        assertTrue(
            "deletePublished harus membaca jangkar dari hasil publish",
            body.contains("published.parentCanon")
        )
        assertTrue(
            "deletePublished tanpa jangkar harus memakai vonis segar pola hapus terjaga",
            body.contains("isPublishedFileAllowed(file, knownPublishDirs(emptyList()))")
        )
        assertEquals(
            "deletePublished harus memverifikasi ulang induk terhadap jangkar sebelum hapus",
            1, countOccurrences(body, "dirStillCanonical(parent, trustedParentCanon)")
        )
        val recheckAt = body.indexOf("dirStillCanonical(parent, trustedParentCanon)")
        val deleteAt = body.indexOf("file.delete()")
        assertTrue(
            "pemeriksaan ulang harus berdiri sebelum file.delete()",
            recheckAt >= 0 && deleteAt >= 0 && recheckAt < deleteAt
        )
        assertTrue(
            "deletePublished harus mencatat hapus yang dilewati karena induk berubah",
            bodyOf(fileSaverRaw(), "fun deletePublished(")
                .contains("DELETE SKIPPED: published parent directory changed for")
        )
        assertTrue(
            "deletePublished cabang contentUri harus memeriksa kepemilikan lewat isOwnedContentUri (issue #2248)",
            body.contains("isOwnedContentUri(")
        )
        val ownedAt = body.indexOf("isOwnedContentUri(")
        val uriDeleteAt = body.indexOf("contentResolver.delete")
        assertTrue(
            "pemeriksaan kepemilikan harus berdiri sebelum contentResolver.delete",
            ownedAt >= 0 && uriDeleteAt >= 0 && ownedAt < uriDeleteAt
        )
        assertTrue(
            "deletePublished harus mencatat hapus contentUri yang dilewati karena bukan milik aplikasi",
            bodyOf(fileSaverRaw(), "fun deletePublished(")
                .contains("DELETE SKIPPED: contentUri not owned by app")
        )
    }

    @Test
    fun `computeDigest membuka tanpa-follow dan memeriksa jangkar sebelum dan sesudah baca`() {
        val body = bodyOf(engineStripped(), "fun computeDigest(")
        assertTrue(
            "computeDigest harus membuka berkas tanpa mengikuti symlink",
            body.contains("openNoFollowInput(file)")
        )
        assertFalse(
            "computeDigest tak boleh lagi memakai inputStream() polos yang mengikuti symlink",
            body.contains(".inputStream()")
        )
        assertEquals(
            "computeDigest harus memeriksa jangkar sebelum DAN sesudah pembacaan digest",
            2, countOccurrences(body, "dirStillCanonical(parent, published.parentCanon)")
        )
    }

    @Test
    fun `rute runtime dan media_rw menulis ulang parentCanon bersama filePath`() {
        // Issue #2425: dulu hanya filePath yang ditulis ulang ke
        // /storage sedangkan parentCanon tetap path view, sehingga
        // checksum/organize/delete selalu menilai induk berubah.
        for (anchor in listOf("fun writeViaRuntimePath(", "fun writeViaMediaRwPath(")) {
            val body = bodyOf(fileSaverStripped(), anchor)
            assertTrue(
                "$anchor harus menulis ulang locator lewat withSecondaryFilePath",
                body.contains("result.withSecondaryFilePath(folderPath)")
            )
            assertFalse(
                "$anchor tak boleh menulis ulang filePath sendirian",
                body.contains("filePath = File(folderPath")
            )
        }
        val stripped = fileSaverStripped()
        val helperStart = stripped.indexOf("fun PublishResult.withSecondaryFilePath(")
        val helper = stripped.substring(helperStart, stripped.indexOf("fun writeCustomFolder(", helperStart))
        assertTrue(helper.contains("parentCanon = rewrittenParentCanon("))
    }

    @Test
    fun `rewrittenParentCanon memilih kanonikal folder tujuan`() {
        assertEquals(
            "/storage/ABCD/Film",
            rewrittenParentCanon("/storage/ABCD/Film", "/storage/ABCD/Film")
        )
        assertEquals(
            "/mnt/media_rw/ABCD/Film",
            rewrittenParentCanon("/storage/ABCD/Film", "/mnt/media_rw/ABCD/Film")
        )
        assertEquals("/storage/ABCD/Film", rewrittenParentCanon("/storage/ABCD/Film/", null))
        assertEquals("/storage/ABCD/Film", rewrittenParentCanon(" /storage/ABCD/Film/ ", ""))
    }

    @Test
    fun `DownloadEngine deletePublished mendelegasikan ke FileSaver`() {
        val body = bodyOf(engineStripped(), "fun deletePublished(")
        assertTrue(
            "DownloadEngine.deletePublished harus mendelegasikan ke FileSaver.deletePublished",
            body.contains("fileSaver.deletePublished(published)")
        )
        assertFalse(
            "DownloadEngine.deletePublished tak boleh lagi menghapus polos",
            body.contains("File(path).delete()")
        )
    }
}
