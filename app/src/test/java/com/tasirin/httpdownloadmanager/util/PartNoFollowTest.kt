package com.tasirin.httpdownloadmanager.util

import com.tasirin.httpdownloadmanager.SourceLocator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Pengunci call-site tulis `.part` tanpa-follow-symlink (issue #1921).
 *
 * Ketujuh situs tulis `.part` di `DownloadEngine` membuka berkas polos
 * (`RandomAccessFile` pangkas resume/migrasi/pra-alokasi/segmen,
 * `FileOutputStream` single-stream dan temp adaptif, `writeBytes`
 * fallback 200) — `RandomAccessFile`/`FileOutputStream` mengikuti
 * symlink, sehingga symlink `<nama>.part` yang ditanam membuat byte
 * unduhan menimpa/menambah/memotong berkas lain yang bisa ditulis
 * aplikasi ini. Perbaikan #1892 hanya menutup staging publish di
 * `FileSaver`, bukan jalur tulis `.part` engine.
 *
 * Yang dikunci di sini adalah WIRING-nya: tulis stream harus lewat
 * `openPartNoFollowOutput` (`O_CREAT|O_NOFOLLOW` + `O_APPEND`/`O_TRUNC`
 * atomik) dan tulis `RandomAccessFile` harus lewat
 * `openNoFollowRandomAccess` (`lstat` dulu + verifikasi `fstat`
 * sesudah buka, sebelum tulis apa pun). `Os.open`/`Os.lstat` adalah
 * stub di unit test JVM, jadi perilaku `open` itu sendiri tidak bisa
 * dieksekusi di sini — yang dijaga adalah posisi dan bentuk
 * pemakaiannya di sumber, mengikuti preseden
 * `StagingNoFollowTest` (issue #1892).
 */
class PartNoFollowTest {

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

    private fun engineStripped(): String {
        val rel = "src/main/java/com/tasirin/httpdownloadmanager/download/DownloadEngine.kt"
        return stripNonCode(source(rel))
    }

    @Test
    fun `openPartNoFollowOutput memakai O_NOFOLLOW dan O_CREAT dengan O_APPEND atau O_TRUNC`() {
        val body = bodyOf(fileSaverStripped(), "fun openPartNoFollowOutput(")
        assertTrue(
            "openPartNoFollowOutput harus membuka lewat Os.open",
            body.contains("Os.open(")
        )
        assertTrue(
            "openPartNoFollowOutput harus memakai O_NOFOLLOW",
            body.contains("O_NOFOLLOW")
        )
        assertTrue(
            "openPartNoFollowOutput harus memakai O_CREAT (resume segar membuat berkas)",
            body.contains("O_CREAT")
        )
        assertTrue(
            "openPartNoFollowOutput harus memakai O_APPEND untuk jalur append",
            body.contains("O_APPEND")
        )
        assertTrue(
            "openPartNoFollowOutput harus memakai O_TRUNC untuk jalur segar",
            body.contains("O_TRUNC")
        )
        assertEquals(
            "openPartNoFollowOutput tak boleh memakai O_EXCL (.part resume memang sudah ada)",
            0, countOccurrences(body, "O_EXCL")
        )
    }

    @Test
    fun `openNoFollowRandomAccess memeriksa symlink sebelum dan sesudah buka`() {
        val body = bodyOf(fileSaverStripped(), "fun openNoFollowRandomAccess(")
        assertTrue(
            "openNoFollowRandomAccess harus menolak symlink lewat lstat dulu",
            body.contains("isPlantedSymlink(target)")
        )
        assertTrue(
            "openNoFollowRandomAccess harus membuka RandomAccessFile",
            body.contains("RandomAccessFile(")
        )
        assertTrue(
            "openNoFollowRandomAccess harus memverifikasi fd lewat fstat sesudah buka",
            body.contains("Os.fstat(")
        )
        assertTrue(
            "openNoFollowRandomAccess harus membandingkan dengan lstat segar sesudah buka",
            body.contains("Os.lstat(")
        )
        assertTrue(
            "openNoFollowRandomAccess harus menolak bila lstat segar adalah symlink",
            body.contains("S_ISLNK")
        )
        assertTrue(
            "openNoFollowRandomAccess harus menutup berkas bila verifikasi gagal",
            body.contains("raf.close()")
        )
    }

    @Test
    fun `isPlantedSymlink memakai lstat tanpa mengikuti tautan`() {
        val body = bodyOf(fileSaverStripped(), "fun isPlantedSymlink(")
        assertTrue(
            "isPlantedSymlink harus memakai Os.lstat",
            body.contains("Os.lstat(")
        )
        assertTrue(
            "isPlantedSymlink harus menilai S_ISLNK",
            body.contains("S_ISLNK")
        )
        assertEquals(
            "isPlantedSymlink tak boleh memakai canonicalFile (mengikuti symlink)",
            0, countOccurrences(body, "canonicalFile")
        )
    }

    @Test
    fun `alignPartialToRecord menolak symlink sebelum membaca panjang`() {
        val body = bodyOf(engineStripped(), "fun alignPartialToRecord(")
        assertEquals(
            "alignPartialToRecord harus memeriksa symlink pada partial-nya",
            1, countOccurrences(body, "isPlantedSymlink(partialFile)")
        )
        assertTrue(
            "alignPartialToRecord harus mulai dari nol bila .part adalah symlink",
            body.contains("return 0")
        )
        assertEquals(
            "alignPartialToRecord harus memangkas lewat openNoFollowRandomAccess",
            1, countOccurrences(body, "openNoFollowRandomAccess(partialFile)")
        )
        assertEquals(
            "alignPartialToRecord tak boleh membuka RandomAccessFile polos",
            0, countOccurrences(body, "RandomAccessFile(")
        )
    }

    @Test
    fun `runSingle menulis partial tanpa mengikuti symlink`() {
        val body = bodyOf(engineStripped(), "fun runSingle(")
        assertEquals(
            "runSingle harus menulis single-stream lewat openPartNoFollowOutput append",
            1, countOccurrences(body, "openPartNoFollowOutput(partialFile, true)")
        )
        assertEquals(
            "runSingle harus mengosongkan fallback 200 lewat openPartNoFollowOutput truncate",
            1, countOccurrences(body, "openPartNoFollowOutput(partialFile, false)")
        )
        assertEquals(
            "runSingle tak boleh mengosongkan partial dengan writeBytes polos",
            0, countOccurrences(body, "writeBytes(")
        )
        assertEquals(
            "runSingle tak boleh membuka FileOutputStream polos",
            0, countOccurrences(body, "FileOutputStream(")
        )
    }

    @Test
    fun `prepareSegmentedFile menolak symlink pada berkas tunggal dan part warisan`() {
        val body = bodyOf(engineStripped(), "fun prepareSegmentedFile(")
        assertEquals(
            "prepareSegmentedFile harus memeriksa symlink pada berkas tunggal",
            1, countOccurrences(body, "isPlantedSymlink(unified)")
        )
        assertEquals(
            "prepareSegmentedFile harus membuka berkas tunggal lewat openNoFollowRandomAccess di migrasi dan pra-alokasi",
            2, countOccurrences(body, "openNoFollowRandomAccess(unified)")
        )
        assertEquals(
            "prepareSegmentedFile harus melewatkan part warisan yang ternyata symlink",
            1, countOccurrences(body, "isPlantedSymlink(part)")
        )
        assertEquals(
            "prepareSegmentedFile harus membaca part warisan lewat openNoFollowInput (issue #1959)",
            1, countOccurrences(body, "openNoFollowInput(part)")
        )
        assertEquals(
            "prepareSegmentedFile tak boleh membaca part warisan lewat inputStream polos (issue #1959)",
            0, countOccurrences(body, "part.inputStream()")
        )
        assertEquals(
            "prepareSegmentedFile tak boleh membuka RandomAccessFile polos",
            0, countOccurrences(body, "RandomAccessFile(")
        )
    }

    @Test
    fun `downloadSegment membuka partial lewat penjaga no-follow`() {
        val body = bodyOf(engineStripped(), "fun downloadSegment(")
        assertEquals(
            "downloadSegment harus membuka partial lewat openNoFollowRandomAccess",
            1, countOccurrences(body, "openNoFollowRandomAccess(partial)")
        )
        assertEquals(
            "downloadSegment tak boleh membuka RandomAccessFile polos",
            0, countOccurrences(body, "RandomAccessFile(")
        )
    }

    @Test
    fun `downloadAdaptiveFile membuka temp lewat penjaga no-follow`() {
        val body = bodyOf(engineStripped(), "fun downloadAdaptiveFile(")
        assertEquals(
            "downloadAdaptiveFile harus membuka temp lewat openPartNoFollowOutput",
            1, countOccurrences(body, "openPartNoFollowOutput(target, append)")
        )
        assertEquals(
            "downloadAdaptiveFile tak boleh membuka FileOutputStream polos",
            0, countOccurrences(body, "FileOutputStream(")
        )
    }

    @Test
    fun `resolvePartialDir kanonikkan folder tujuan terhadap root tulis, bukan hanya lstat komponen akhir`() {
        val body = bodyOf(fileSaverStripped(), "fun resolvePartialDir(")
        assertEquals(
            "resolvePartialDir varian tulis harus menyiapkan folder lewat preparedWriteDir (kanonikkan, buat, validasi ulang)",
            1, countOccurrences(body, "preparedWriteDir(")
        )
        assertEquals(
            "resolvePartialDir varian baca-saja harus memvalidasi folder lewat validatedWriteDir tanpa membuat folder",
            1, countOccurrences(body, "validatedWriteDir(")
        )
        assertEquals(
            "resolvePartialDir tak boleh lagi hanya lstat komponen akhir (isPlantedSymlink buta terhadap induk symlink)",
            0, countOccurrences(body, "isPlantedSymlink(destDir)")
        )
    }

    @Test
    fun `writePublicDir dan publishToPublicDir kanonikkan Downloads publik terhadap root tulis`() {
        val writeBody = bodyOf(fileSaverStripped(), "fun writePublicDir(")
        assertEquals(
            "writePublicDir harus menyiapkan folder Downloads lewat preparedWriteDir (kanonikkan, buat, validasi ulang)",
            1, countOccurrences(writeBody, "preparedWriteDir(publicDir)")
        )
        assertEquals(
            "writePublicDir tak boleh lagi mkdirs mentah atas folder publik yang belum divalidasi",
            0, countOccurrences(writeBody, "publicDir.mkdirs()")
        )
        assertEquals(
            "writePublicDir harus menulis ke direktori kanonikal hasil validasi, bukan publicDir mentah",
            1, countOccurrences(writeBody, "writePlainFileStaged(dir, fileName, writer)")
        )
        val publishBody = bodyOf(fileSaverStripped(), "fun publishToPublicDir(")
        assertEquals(
            "publishToPublicDir harus menyiapkan folder Downloads lewat preparedWriteDir (kanonikkan, buat, validasi ulang)",
            1, countOccurrences(publishBody, "preparedWriteDir(publicDir)")
        )
        assertEquals(
            "publishToPublicDir tak boleh lagi mkdirs mentah atas folder publik yang belum divalidasi",
            0, countOccurrences(publishBody, "publicDir.mkdirs()")
        )
        assertEquals(
            "publishToPublicDir harus menerbitkan ke direktori kanonikal hasil validasi, bukan publicDir mentah",
            1, countOccurrences(publishBody, "publishFileIntoDir(partial, dir, fileName)")
        )
    }

    @Test
    fun `seluruh DownloadEngine tak lagi membuka berkas tulis dengan konstruktor polos`() {
        val engine = engineStripped()
        assertEquals(
            "tak boleh ada sisa RandomAccessFile polos di DownloadEngine",
            0, countOccurrences(engine, "RandomAccessFile(")
        )
        assertEquals(
            "tak boleh ada sisa FileOutputStream polos di DownloadEngine",
            0, countOccurrences(engine, "FileOutputStream(")
        )
        assertEquals(
            "tak boleh ada sisa writeBytes polos di DownloadEngine",
            0, countOccurrences(engine, "writeBytes(")
        )
        assertEquals(
            "keempat situs RandomAccessFile harus lewat openNoFollowRandomAccess",
            4, countOccurrences(engine, "openNoFollowRandomAccess(")
        )
        assertEquals(
            "ketiga situs stream harus lewat openPartNoFollowOutput",
            3, countOccurrences(engine, "openPartNoFollowOutput(")
        )
        assertEquals(
            "ketiga cek symlink file harus ada di engine",
            3, countOccurrences(engine, "isPlantedSymlink(")
        )
    }
}
