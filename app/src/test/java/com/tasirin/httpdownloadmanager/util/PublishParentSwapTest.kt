package com.tasirin.httpdownloadmanager.util

import com.tasirin.httpdownloadmanager.SourceLocator
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Pengunci penjaga induk publish/tulis tanpa-follow-symlink (issue #2006).
 *
 * `preparedWriteDir` mengkanonikkan + memvalidasi direktori tujuan
 * SEKALI, lalu semua operasi berikut (`mkdirs`, `createNewFile`,
 * `openClaimedNoFollowOutput`, `renameTo`) memakai string path itu.
 * `O_NOFOLLOW` di bukaan hanya menjaga komponen AKHIR — symlink pada
 * komponen INDUK tetap diikuti kernel, jadi aplikasi lain yang
 * menukar folder induk (mis. `Download` -> symlink ke folder korban)
 * di antara validasi dan tulis membuat byte unduhan/upload mendarat
 * di folder korban.
 *
 * Perbaikan: kanonikal induk dibaca ulang dan dibandingkan dengan
 * jalur kanonikal saat validasi (a) segera sesudah klaim
 * `uniqueTargetFile`, (b) sesudah tiap salinan panjang sebelum
 * rename/hapus/buka, dan (c) sebelum bukaan staging upload — jadi
 * penukaran yang bertahan sampai titik mana pun tertangkap SEBELUM
 * byte ditulis atau berkas final dipindah. `Os` publik Android tak
 * punya `openat`/`openat2`, jadi traversal berbasis fd tidak
 * tersedia; jendela sisa hanyalah celah antar-syscall antara cek
 * terakhir dan syscall berikutnya (pola yang sama dengan penjaga
 * komponen akhir #1921), bukan lagi seluruh durasi salinan.
 *
 * `dirStillCanonical` murni JVM sehingga diuji dengan symlink
 * sungguhan di sini; wiring di `FileSaver` dikunci lewat tes
 * call-site mengikuti preseden `StagingNoFollowTest` (Os adalah
 * stub di unit test JVM).
 */
class PublishParentSwapTest {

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
     *  (Salinan penstrip `Issue1733CallSiteLocksTest`.) */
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
    fun `dirStillCanonical menerima direktori yang tidak berubah`() {
        val base = Files.createTempDirectory("dirStillCanonicalBase").toFile()
        try {
            val dir = File(base, "tujuan").apply { mkdirs() }
            val trusted = dir.canonicalFile.absolutePath
            assertTrue(dirStillCanonical(dir, trusted))
        } finally {
            base.deleteRecursively()
        }
    }

    @Test
    fun `dirStillCanonical menolak direktori yang diganti symlink ke folder lain`() {
        val base = Files.createTempDirectory("dirStillCanonicalSwap").toFile()
        try {
            val dir = File(base, "tujuan").apply { mkdirs() }
            val korban = File(base, "korban").apply { mkdirs() }
            val trusted = dir.canonicalFile.absolutePath
            assertTrue(dirStillCanonical(dir, trusted))
            // Penukar menukar folder tujuan dengan symlink ke korban.
            assertTrue(dir.delete())
            Files.createSymbolicLink(dir.toPath(), korban.toPath())
            assertFalse(
                "kanonikal segar harus menunjuk korban, bukan jalur tepercaya",
                dirStillCanonical(dir, trusted)
            )
            // Penukar mengembalikan folder asli: penjaga menerima lagi.
            Files.delete(dir.toPath())
            assertTrue(dir.mkdirs())
            assertTrue(dirStillCanonical(dir, trusted))
        } finally {
            base.deleteRecursively()
        }
    }

    @Test
    fun `dirStillCanonical gagal tertutup bila direktori hilang`() {
        val base = Files.createTempDirectory("dirStillCanonicalGone").toFile()
        try {
            val dir = File(base, "tujuan").apply { mkdirs() }
            val trusted = dir.canonicalFile.absolutePath
            assertTrue(dir.delete())
            assertFalse(dirStillCanonical(dir, trusted))
        } finally {
            base.deleteRecursively()
        }
    }

    @Test
    fun `dirStillCanonical membandingkan dengan kanonikal segar bukan path mentah`() {
        val body = bodyOf(fileSaverStripped(), "fun dirStillCanonical(")
        assertTrue(
            "dirStillCanonical harus membaca kanonikal segar",
            body.contains("canonicalFile")
        )
        assertTrue(
            "dirStillCanonical harus membandingkan dengan jalur tepercaya",
            body.contains("== trustedCanonicalPath")
        )
        assertTrue(
            "dirStillCanonical harus gagal-tertutup bila kanonik gagal",
            body.contains("getOrNull() ?: return false")
        )
    }

    @Test
    fun `uniqueTargetFile memverifikasi kanonikal induk sesudah klaim`() {
        val body = bodyOf(fileSaverStripped(), "fun uniqueTargetFile(")
        assertEquals(
            "uniqueTargetFile harus menangkap kanonikal induk sebelum klaim dan membacanya ulang sesudah klaim",
            2, countOccurrences(body, "canonicalFile")
        )
        assertEquals(
            "uniqueTargetFile harus menolak klaim bila induk berubah (dua throw lama + satu throw penjaga baru)",
            3, countOccurrences(body, "throw IOException(")
        )
        assertTrue(
            "uniqueTargetFile harus membuang klaim bila induk berubah",
            body.contains("candidate.delete()")
        )
    }

    @Test
    fun `publishFileIntoDir memeriksa kestabilan induk sesudah klaim dan sesudah tiap salinan`() {
        val body = bodyOf(fileSaverStripped(), "fun publishFileIntoDir(")
        assertEquals(
            "publishFileIntoDir harus memakai jalur kanonikal tepercaya dari validasi, bukan kanonik ulang",
            2, countOccurrences(body, "dir.absolutePath")
        )
        // Delapan: definisi lokal + sesudah klaim + tiga per cabang
        // (sesudah salinan, sebelum rename, sebelum jalan terakhir).
        assertEquals(
            "publishFileIntoDir harus memeriksa induk sesudah klaim, sesudah tiap salinan, sebelum rename, dan sebelum salinan jalan terakhir di kedua cabang (termasuk definisi lokalnya)",
            8, countOccurrences(body, "requireDirStable()")
        )
        // Enam: definisi lokal + lupa klaim gagal catat + dua hapus
        // klaim-ulang 0 byte + hapus partial lintas dir + catch luar
        // (issue #2971); pembersihan lain lewat deleteIfDirStable.
        assertEquals(
            "publishFileIntoDir harus menilai penjaga lewat dirStillCanonical",
            6, countOccurrences(body, "dirStillCanonical(dir, trustedDir)")
        )
        assertEquals(
            "pembersihan publishFileIntoDir harus lewat deleteIfDirStable (issue #2971)",
            9, countOccurrences(body, "deleteIfDirStable(")
        )
    }

    @Test
    fun `deleteFilesInternal memeriksa ulang kanonikal induk sebelum hapus terbitan dan sidecar`() {
        val body = bodyOf(fileSaverStripped(), "fun deleteFilesInternal(")
        assertTrue(
            "deleteFilesInternal harus menyimpan kanonikal induk tepercaya dari vonis isPublishedFileAllowed (issue #2127)",
            body.contains("isPublishedFileAllowed(published, knownDirs)")
        )
        assertEquals(
            "deleteFilesInternal harus memeriksa ulang induk sebelum hapus terbitan dan sebelum hapus sidecar (issue #2127)",
            2, countOccurrences(body, "dirStillCanonical(parent, trustedParentCanon)")
        )
        val deleteAt = body.indexOf("published.delete()")
        val firstRecheckAt = body.indexOf("dirStillCanonical(parent, trustedParentCanon)")
        assertTrue(
            "pemeriksaan ulang pertama harus berdiri sebelum published.delete()",
            firstRecheckAt >= 0 && deleteAt >= 0 && firstRecheckAt < deleteAt
        )
        val sidecarAt = body.indexOf("published.name + ext")
        val secondRecheckAt = body.indexOf(
            "dirStillCanonical(parent, trustedParentCanon)", deleteAt
        )
        assertTrue(
            "pemeriksaan ulang kedua harus berdiri sesudah hapus utama dan sebelum hapus sidecar",
            secondRecheckAt >= 0 && sidecarAt >= 0 && secondRecheckAt < sidecarAt
        )
    }

    @Test
    fun `writePlainFileStaged memeriksa kestabilan induk sebelum tulis dan sebelum terbit`() {
        val body = bodyOf(fileSaverStripped(), "fun writePlainFileStaged(")
        // Lima: definisi lokal + sebelum bukaan staging, sesudah
        // tulis, sebelum rename, dan sebelum jalan terakhir.
        assertEquals(
            "writePlainFileStaged harus memeriksa induk sebelum bukaan staging, sesudah tulis, sebelum rename, dan sebelum salinan jalan terakhir (termasuk definisi lokalnya)",
            5, countOccurrences(body, "requireDirStable()")
        )
        // Empat: definisi lokal + lupa klaim gagal catat + hapus
        // klaim-ulang 0 byte + finally (issue #2971).
        assertEquals(
            "writePlainFileStaged harus menilai penjaga lewat dirStillCanonical",
            4, countOccurrences(body, "dirStillCanonical(dir, trustedDir)")
        )
        assertEquals(
            "pembersihan writePlainFileStaged harus lewat deleteIfDirStable (issue #2971)",
            14, countOccurrences(body, "deleteIfDirStable(")
        )
    }

    @Test
    fun `deleteIfDirStable menghapus hanya bila induk masih tepercaya`() {
        val base = Files.createTempDirectory("deleteIfDirStable").toFile()
        try {
            val dir = File(base, "tujuan").apply { mkdirs() }
            val korban = File(base, "korban").apply { mkdirs() }
            val trusted = dir.canonicalFile.absolutePath
            val milikSendiri = File(dir, "film.mp4").apply { writeText("x") }
            assertTrue(deleteIfDirStable(milikSendiri, dir, trusted))
            assertFalse(milikSendiri.exists())
            // Induk ditukar symlink ke korban: berkas senama korban
            // tak boleh terhapus pembersihan (issue #2971).
            val berkasKorban = File(korban, "film.mp4").apply { writeText("sah") }
            assertTrue(dir.delete())
            Files.createSymbolicLink(dir.toPath(), korban.toPath())
            assertFalse(deleteIfDirStable(File(dir, "film.mp4"), dir, trusted))
            assertTrue(berkasKorban.exists())
            assertEquals("sah", berkasKorban.readText())
        } finally {
            base.deleteRecursively()
        }
    }

    @Test
    fun `deleteEmptyClaimIfDirStable hanya menghapus klaim kosong berinduk stabil`() {
        // Issue #3030, ekspektasi port-storage-maraton10.py.
        val base = Files.createTempDirectory("deleteEmptyClaim").toFile()
        try {
            val dir = File(base, "tujuan").apply { mkdirs() }
            val korban = File(base, "korban").apply { mkdirs() }
            val trusted = dir.canonicalFile.absolutePath
            val klaim = File(dir, "film.mp4").apply { createNewFile() }
            assertTrue(deleteEmptyClaimIfDirStable(klaim, dir, trusted))
            assertFalse(klaim.exists())
            // Berkas berisi tak pernah dibuang helper ini.
            val berisi = File(dir, "isi.mp4").apply { writeText("x") }
            assertTrue(deleteEmptyClaimIfDirStable(berisi, dir, trusted))
            assertTrue(berisi.exists())
            // Induk tertukar symlink: berkas 0-byte senama korban utuh.
            val berkasKorban = File(korban, "film.mp4").apply { createNewFile() }
            assertTrue(dir.deleteRecursively())
            Files.createSymbolicLink(dir.toPath(), korban.toPath())
            assertFalse(
                deleteEmptyClaimIfDirStable(File(dir, "film.mp4"), dir, trusted)
            )
            assertTrue(berkasKorban.exists())
            assertFalse(deleteEmptyClaimIfDirStable(berkasKorban, null, trusted))
        } finally {
            base.deleteRecursively()
        }
    }

    @Test
    fun `rename dan organize membersihkan klaim kosong lewat penjaga induk`() {
        // Issue #3030: tiga jalan gagal rename + tiga organize
        // tak boleh lagi delete() berbasis path tanpa cek induk.
        val renameBody = bodyOf(fileSaverStripped(), "fun rename(")
        assertEquals(
            "rename harus membersihkan klaim kosong lewat deleteEmptyClaimIfDirStable",
            3, countOccurrences(renameBody, "deleteEmptyClaimIfDirStable(")
        )
        assertEquals(
            "rename tak boleh menghapus target tanpa penjaga induk",
            0, countOccurrences(renameBody, "target.delete()")
        )
        val organizeBody = bodyOf(fileSaverStripped(), "fun organizeByType(")
        assertEquals(
            "organize harus membersihkan klaim kosong lewat deleteEmptyClaimIfDirStable",
            3, countOccurrences(organizeBody, "deleteEmptyClaimIfDirStable(")
        )
        assertEquals(
            "organize tak boleh menghapus target tanpa penjaga induk",
            0, countOccurrences(organizeBody, "target.delete()")
        )
    }

    @Test
    fun `hapus partial pasca salin publish berjangkar klaim`() {
        // Issue #3030: enam situs pasca-salin MediaStore/SAF/
        // sekunder lewat deletePartialAfterPublish; partial.delete()
        // mentah tersisa hanya di helper itu (2) dan cabang
        // publishFileIntoDir yang sudah tergerbang dirStillCanonical.
        val stripped = fileSaverStripped()
        assertEquals(
            "enam situs pasca-salin + definisi helper",
            7, countOccurrences(stripped, "deletePartialAfterPublish(")
        )
        assertEquals(
            "partial.delete() mentah hanya di helper dan cabang tergerbang",
            3, countOccurrences(stripped, "partial.delete()")
        )
        val helperBody = bodyOf(stripped, "fun deletePartialAfterPublish(")
        assertTrue(
            "helper wajib menilai klaim tercatat",
            helperBody.contains("matchingClaim(partial.absolutePath, claims)")
        )
        assertTrue(
            "helper wajib memverifikasi induk klaim",
            helperBody.contains("partialDirStillClaimed(parent, claim)")
        )
    }
}
