package com.tasirin.httpdownloadmanager.download

import com.tasirin.httpdownloadmanager.SourceLocator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Pengunci call-site penolakan symlink di jalur pendahulu
 * (issue #2111).
 *
 * `renameTo` memindahkan tautannya sendiri, bukan isinya: pendahulu
 * atau cadangan `.replaced` yang ditukar symlink ke berkas korban
 * tepat sebelum geser/pemulihan membuat entri pendahulu sesudah
 * rollback menunjuk tautan — bukan lagi berkas biasa milik pengguna —
 * dan unduhan monitor berikutnya yang gagal checksum lalu
 * "memulihkan" versi lama justru menghidupkan tautan itu sebagai
 * berkas terbit yang dipercaya. Kelima situs jalur pendahulu di
 * `DownloadEngine` (geser ke `.replaced`/`.stale` di `publishItemLocked`,
 * pemulihan cadangan saat publish gagal, pemulihan di
 * `rollbackReplacementLocked`) — ditambah situs keenam sekelas di
 * `reconcileOrphanedReplacements` (pemulihan cadangan sesudah proses
 * mati) — wajib memindah lewat `FileSaver.renameRegularFile`, yang
 * (1) mencegat symlink sumber dengan `lstat` tepat sebelum rename,
 * lalu (2) memverifikasi target sesudah rename dan membatalkan
 * pindahan (rename kembali ke sumber) bila yang dipindah ternyata
 * tautan. `Os.lstat` adalah stub di unit test JVM, jadi perilaku
 * `lstat` itu sendiri tidak bisa dieksekusi di sini — yang dijaga
 * adalah posisi dan bentuk pemakaiannya di sumber, mengikuti preseden
 * `RenameSymlinkTest` (#2007) dan `PublishNoFollowTest` (#1947).
 */
class PredecessorRenameNoFollowTest {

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
     *  (Salinan penstrip `RenameSymlinkTest`.) */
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

    private fun engineStripped(): String {
        val rel = "src/main/java/com/tasirin/httpdownloadmanager/download/DownloadEngine.kt"
        return stripNonCode(source(rel))
    }

    private fun engineRaw(): String {
        val rel = "src/main/java/com/tasirin/httpdownloadmanager/download/DownloadEngine.kt"
        return source(rel)
    }

    private fun fileSaverStripped(): String {
        val rel = "src/main/java/com/tasirin/httpdownloadmanager/util/FileSaver.kt"
        return stripNonCode(source(rel))
    }

    @Test
    fun `publishItemLocked menggeser pendahulu lewat renameRegularFile bukan renameTo langsung`() {
        val body = bodyOf(engineStripped(), "fun publishItemLocked(")
        assertEquals(
            "publishItemLocked tak boleh lagi renameTo langsung (tautan ikut pindah)",
            0, countOccurrences(body, ".renameTo(")
        )
        assertEquals(
            "publishItemLocked harus menggeser pendahulu ke .stale lewat renameRegularFile (#2111)",
            1, countOccurrences(body, "saver.renameRegularFile(predFile, staleFile)")
        )
        assertEquals(
            "publishItemLocked harus menggeser pendahulu ke .replaced lewat renameRegularFile di kedua situs (#2111)",
            2, countOccurrences(body, "saver.renameRegularFile(predFile, aside)")
        )
    }

    @Test
    fun `publishItemLocked memulihkan cadangan saat publish gagal lewat renameRegularFile`() {
        val body = bodyOf(engineStripped(), "fun publishItemLocked(")
        assertEquals(
            "pemulihan cadangan saat publish gagal harus lewat renameRegularFile (#2111)",
            1, countOccurrences(body, "saver.renameRegularFile(b, target)")
        )
    }

    @Test
    fun `rollbackReplacementLocked memulihkan cadangan lewat renameRegularFile bukan renameTo langsung`() {
        val body = bodyOf(engineStripped(), "fun rollbackReplacementLocked(successorId:")
        assertEquals(
            "rollbackReplacementLocked tak boleh lagi renameTo langsung (tautan ikut pindah)",
            0, countOccurrences(body, ".renameTo(")
        )
        assertEquals(
            "rollbackReplacementLocked harus memulihkan cadangan lewat renameRegularFile (#2111)",
            1, countOccurrences(body, "fileSaver.renameRegularFile(backupFile, target)")
        )
    }

    @Test
    fun `rollbackReplacementLocked menjangkarkan hapus target ke shouldRestorePredecessor`() {
        val body = bodyOf(engineStripped(), "fun rollbackReplacementLocked(successorId:")
        assertTrue(
            "rollbackReplacementLocked harus mencari penerus untuk jangkar ukuran (issue #2250)",
            body.contains("_items.value.find { it.id == successorId }")
        )
        assertTrue(
            "rollbackReplacementLocked harus memeriksa kepemilikan path oleh item hidup lain (issue #2250)",
            body.contains("it.id != pending.predecessor.id && it.id != successorId")
        )
        assertEquals(
            "rollbackReplacementLocked harus memakai shouldRestorePredecessor yang sama dengan rekonsiliasi #1620",
            1, countOccurrences(body, "shouldRestorePredecessor(")
        )
        val anchorAt = body.indexOf("shouldRestorePredecessor(")
        val deleteAt = body.indexOf("target.delete()")
        assertTrue(
            "jangkar harus berdiri sebelum target.delete()",
            anchorAt >= 0 && deleteAt >= 0 && anchorAt < deleteAt
        )
        assertTrue(
            "rollbackReplacementLocked harus mencatat hapus yang dilewati karena target tampak berkas baru",
            bodyOf(engineRaw(), "fun rollbackReplacementLocked(successorId:")
                .contains("REPLACE ROLLBACK: skip delete")
        )
    }

    @Test
    fun `reconcileOrphanedReplacements memulihkan cadangan lewat renameRegularFile bukan renameTo langsung`() {
        val body = bodyOf(engineStripped(), "fun reconcileOrphanedReplacements(")
        assertEquals(
            "reconcileOrphanedReplacements tak boleh lagi renameTo langsung (tautan ikut pindah)",
            0, countOccurrences(body, ".renameTo(")
        )
        assertEquals(
            "reconcileOrphanedReplacements harus memulihkan cadangan lewat renameRegularFile (#2111)",
            1, countOccurrences(body, "fileSaver.renameRegularFile(aside, target)")
        )
    }

    @Test
    fun `renameRegularFile dapat dipakai engine (internal bukan private)`() {
        assertTrue(
            "renameRegularFile harus internal agar jalur pendahulu engine bisa memakainya (#2111)",
            fileSaverStripped().contains("internal fun renameRegularFile(source:")
        )
    }
}
