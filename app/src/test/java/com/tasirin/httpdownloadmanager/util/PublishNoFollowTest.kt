package com.tasirin.httpdownloadmanager.util

import com.tasirin.httpdownloadmanager.SourceLocator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Pengunci call-site publish `.part` tanpa-follow-symlink (issue #1947).
 *
 * Sisi tulis engine sudah tertutup (#1921): `.part` yang diganti symlink
 * tak bisa ditulis mengikuti tautan. Tetapi jalur publish masih membaca
 * `.part` dengan `FileInputStream` polos di sembilan situs — `publishToPath`
 * cabang `m:`, `publishToCustomFolder` (staging + jalan terakhir),
 * `publishToMediaStore`, `publishFileIntoDir` (dua cabang salin staging +
 * dua salinan fallback), dan salinan fallback `writePlainFileStaged` —
 * sehingga isi berkas korban tersalin ke terbitan lalu tampil di galeri /
 * file manager remote (pencucian akses). Cabang same-dir
 * `publishFileIntoDir` lebih parah: `partial.renameTo(target)` memindahkan
 * tautan itu sendiri sehingga berkas final MENJADI symlink ke korban.
 *
 * Yang dikunci di sini adalah WIRING-nya: semua situs baca `.part` /
 * staging publish harus lewat `openNoFollowInput` (`O_RDONLY|O_NOFOLLOW`
 * atomik, #1945), dan rename same-dir harus dicegat `isPlantedSymlink`
 * sebelum rename — sejak #2036 rename itu (dan semua rename staging
 * publish) wajib lewat `renameRegularFile`, yang juga memverifikasi
 * target SESUDAH rename: penukaran yang menang di antara cek dan
 * rename tetap tertangkap karena yang dipindah adalah tautan.
 * `Os.open`/`Os.lstat` adalah stub di unit test JVM,
 * jadi perilaku `open` itu sendiri tidak bisa dieksekusi di sini — yang
 * dijaga adalah posisi dan bentuk pemakaiannya di sumber, mengikuti
 * preseden `ServePartialNoFollowTest` (#1945) dan `StagingNoFollowTest`
 * (#1892).
 */
class PublishNoFollowTest {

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

    private fun saverStripped(): String {
        val rel = "src/main/java/com/tasirin/httpdownloadmanager/util/FileSaver.kt"
        return stripNonCode(source(rel))
    }

    @Test
    fun `publishToPath cabang m membaca dot-part tanpa mengikuti symlink`() {
        val body = bodyOf(saverStripped(), "fun publishToPath(")
        assertEquals(
            "publishToPath tak boleh membaca .part dengan FileInputStream polos",
            0, countOccurrences(body, "partial.inputStream()")
        )
        assertEquals(
            "publishToPath cabang m: + MediaStore DATA harus membaca .part lewat openNoFollowInput",
            2, countOccurrences(body, "openNoFollowInput(partial)")
        )
    }

    @Test
    fun `publishToCustomFolder membaca dot-part tanpa mengikuti symlink di kedua situs`() {
        // Badan publish SAF pindah ke publishToCustomTree (issue
        // #2424); publishToCustomFolder hanya mendelegasikan URI.
        val body = bodyOf(saverStripped(), "fun publishToCustomTree(")
        assertEquals(
            "publishToCustomTree tak boleh membaca .part dengan FileInputStream polos",
            0, countOccurrences(body, "partial.inputStream()")
        )
        assertEquals(
            "publishToCustomTree harus membaca .part lewat openNoFollowInput di staging dan jalan terakhir",
            2, countOccurrences(body, "openNoFollowInput(partial)")
        )
    }

    @Test
    fun `publishToMediaStore membaca dot-part tanpa mengikuti symlink`() {
        val body = bodyOf(saverStripped(), "fun publishToMediaStore(")
        assertEquals(
            "publishToMediaStore tak boleh membaca .part dengan FileInputStream polos",
            0, countOccurrences(body, "partial.inputStream()")
        )
        assertEquals(
            "publishToMediaStore harus membaca .part lewat openNoFollowInput",
            1, countOccurrences(body, "openNoFollowInput(partial)")
        )
    }

    @Test
    fun `publishFileIntoDir membaca dot-part dan staging tanpa mengikuti symlink`() {
        val body = bodyOf(saverStripped(), "fun publishFileIntoDir(")
        assertEquals(
            "publishFileIntoDir tak boleh membaca .part/staging dengan FileInputStream polos",
            0, countOccurrences(body, ".inputStream()")
        )
        assertEquals(
            "publishFileIntoDir harus membaca .part lewat openNoFollowInput di kedua cabang salin",
            2, countOccurrences(body, "openNoFollowInput(partial)")
        )
        assertEquals(
            "publishFileIntoDir harus membaca staging lewat openNoFollowInput di kedua salinan fallback",
            2, countOccurrences(body, "openNoFollowInput(staging)")
        )
    }

    @Test
    fun `publishFileIntoDir menolak rename dot-part symlink ke nama final`() {
        val body = bodyOf(saverStripped(), "fun publishFileIntoDir(")
        val gate = body.indexOf("isPlantedSymlink(partial)")
        val rename = body.indexOf("renameRegularFile(partial, target)")
        assertTrue(
            "publishFileIntoDir harus mencegat symlink sebelum rename same-dir",
            gate >= 0 && rename >= 0 && gate < rename
        )
        assertEquals(
            "publishFileIntoDir tak boleh lagi renameTo langsung untuk .part (tautan ikut pindah, #2036)",
            0, countOccurrences(body, "partial.renameTo(target)")
        )
        assertEquals(
            "publishFileIntoDir harus memindah .part lewat renameRegularFile (#2036)",
            1, countOccurrences(body, "renameRegularFile(partial, target)")
        )
    }

    @Test
    fun `publishFileIntoDir memindah staging lewat renameRegularFile bukan renameTo langsung`() {
        val body = bodyOf(saverStripped(), "fun publishFileIntoDir(")
        assertEquals(
            "publishFileIntoDir tak boleh lagi renameTo langsung untuk staging (tautan ikut pindah, #2036)",
            0, countOccurrences(body, "staging.renameTo(target)")
        )
        assertEquals(
            "publishFileIntoDir harus memindah staging lewat renameRegularFile di ketiga situs (#2036)",
            3, countOccurrences(body, "renameRegularFile(staging, target)")
        )
    }

    @Test
    fun `writePlainFileStaged membaca staging tanpa mengikuti symlink`() {
        val body = bodyOf(saverStripped(), "fun writePlainFileStaged(")
        assertEquals(
            "writePlainFileStaged tak boleh membaca staging dengan FileInputStream polos",
            0, countOccurrences(body, "staging.inputStream()")
        )
        assertEquals(
            "writePlainFileStaged harus membaca staging lewat openNoFollowInput di salinan fallback",
            1, countOccurrences(body, "openNoFollowInput(staging)")
        )
    }

    @Test
    fun `MediaStore DATA mengklaim nama berkunci dan mencatat klaim target`() {
        // Issue #2430.
        val body = bodyOf(saverStripped(), "fun writeViaMediaStoreData(")
        assertTrue(
            "klaim nama DATA harus di dalam kunci nama",
            body.contains("synchronized(mergeLockFor(lockKey))")
        )
        // Issue #2872: volume FAT tak peka kapital -- kunci dilipat,
        // klaim dinilai isPathClaimed, baris DATA COLLATE NOCASE.
        assertTrue(
            "kunci klaim DATA volume FAT harus dilipat huruf kecil",
            body.contains("it.lowercase(java.util.Locale.ROOT)")
        )
        assertTrue(
            "keunikan DATA harus menilai klaim sadar-kapital-FAT",
            body.contains("isPathClaimed(f.absolutePath, recorded)") &&
                body.contains("isPathClaimed(f.absolutePath, inFlightStagingNames)")
        )
        assertTrue(
            "kueri baris DATA volume FAT harus tak peka kapital",
            source(
                "src/main/java/com/tasirin/httpdownloadmanager/util/FileSaver.kt"
            ).contains("COLLATE NOCASE")
        )
        assertTrue(
            "keunikan DATA harus menilai baris DATA yang sudah ada",
            body.contains("dataRowExists(f)")
        )
        // Issue #2682: pencatatan klaim kini bergerbang Boolean
        // (gagal catat = rute ditolak), bentuknya multi-baris.
        assertTrue(
            "target DATA harus dicatat sebagai klaim staging sebelum insert",
            body.indexOf("if (!StoragePrefs.noteExternalStagingClaim(") in
                0 until body.indexOf("resolver.insert(")
        )
    }

    @Test
    fun `writePlainFileStaged memindah staging lewat renameRegularFile bukan renameTo langsung`() {
        val body = bodyOf(saverStripped(), "fun writePlainFileStaged(")
        assertEquals(
            "writePlainFileStaged tak boleh lagi renameTo langsung untuk staging (tautan ikut pindah, #2036)",
            0, countOccurrences(body, "staging.renameTo(target)")
        )
        assertEquals(
            "writePlainFileStaged harus memindah staging lewat renameRegularFile (#2036)",
            1, countOccurrences(body, "renameRegularFile(staging, target)")
        )
    }

    @Test
    fun `publishFileIntoDir mencatat klaim staging di dalam try finally-nya`() {
        // Issue #2871: cek catat klaim di luar try membocorkan staging
        // + penanda in-flight selamanya saat commit klaim gagal.
        val body = bodyOf(saverStripped(), "fun publishFileIntoDir(")
            .replace(Regex("\\s+"), "")
        assertEquals(
            "kedua cabang publishFileIntoDir harus mencatat klaim staging di dalam try",
            2, countOccurrences(
                body,
                "inFlightStagingNames.add(staging.absolutePath)try{" +
                    "if(!StoragePrefs.noteExternalStagingClaim("
            )
        )
    }

    @Test
    fun `partialFiles menilai klaim sadar kapital FAT`() {
        // Issue #2873 + #2937: klaim cocok sadar-kapital-FAT
        // DAN induk kanonikal segar masih direktori klaim itu.
        val body = bodyOf(saverStripped(), "fun partialFiles(")
        assertTrue(
            "partialFiles harus memakai matchingClaim",
            body.contains("matchingClaim(f.absolutePath, claims)")
        )
        assertTrue(
            "partialFiles harus memverifikasi induk klaim",
            body.contains("partialDirStillClaimed(dir, claim)")
        )
        assertEquals(
            "partialFiles tak boleh mencocokkan klaim secara persis",
            0, countOccurrences(body, "f.absolutePath in claims")
        )
        // Issue #3027: tanpa klaim tercatat tak ada vonis hapus
        // berdasar cap ubah/ukuran item -- bukti itu tak mengikat
        // .part asing senama ke item ini.
        assertEquals(
            "partialFiles tak boleh menilai bukti tanpa klaim",
            0, countOccurrences(body, "bytesDownloaded")
        )
        val deleteBody = bodyOf(saverStripped(), "fun deletePartialFiles(")
        assertEquals(
            "deletePartialFiles tak boleh menilai bukti tanpa klaim",
            0, countOccurrences(deleteBody, "bytesDownloaded")
        )
    }
}
