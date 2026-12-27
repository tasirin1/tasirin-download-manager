package com.tasirin.httpdownloadmanager.remote

import com.tasirin.httpdownloadmanager.SourceLocator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Pengunci call-site pratinjau .part tanpa-follow-symlink (issue #1945).
 *
 * `servePartial` membuka berkas `.part` dengan `FileInputStream`
 * polos di tiga situs (terpadu segmen, rantai per-segmen warisan,
 * non-segmen) tanpa cek kanonik/root — berbeda dengan `serveFile` dan
 * `serveShare` yang memeriksa kanonik + root. `.part` yang diganti
 * symlink ke berkas luar root tersaji isinya ke pemutar lokal.
 *
 * Yang dikunci di sini adalah WIRING-nya: ketiga situs harus membuka
 * lewat `openAllowedPartial` (kanonik + `isFsPathAllowed`, lalu buka
 * atomik `openNoFollowInput` ber-`O_RDONLY|O_NOFOLLOW`), dan rantai
 * per-segmen harus dirangkai dari stream yang sudah dibuka lewat
 * `ChainInputStream.fromOpenedStreams` — bukan lewat konstruktor
 * berkas yang membuka sendiri dengan `FileInputStream` polos.
 * `Os.open` adalah stub di unit test JVM, jadi perilaku `open` itu
 * sendiri tidak bisa dieksekusi di sini — yang dijaga adalah posisi
 * dan bentuk pemakaiannya di sumber, mengikuti preseden
 * `StagingNoFollowTest` (#1892) dan `MoveMediaNoFollowTest` (#1942).
 */
class ServePartialNoFollowTest {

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

    private fun serverStripped(): String {
        val rel = "src/main/java/com/tasirin/httpdownloadmanager/remote/HttpControlServer.kt"
        return stripNonCode(source(rel))
    }

    private fun saverStripped(): String {
        val rel = "src/main/java/com/tasirin/httpdownloadmanager/util/FileSaver.kt"
        return stripNonCode(source(rel))
    }

    private fun streamsStripped(): String {
        val rel = "src/main/java/com/tasirin/httpdownloadmanager/remote/ServerStreams.kt"
        return stripNonCode(source(rel))
    }

    @Test
    fun `servePartial tidak lagi membuka part dengan FileInputStream polos`() {
        val body = bodyOf(serverStripped(), "fun servePartial(")
        assertEquals(
            "servePartial tak boleh membuka .part dengan FileInputStream polos",
            0, countOccurrences(body, "FileInputStream(")
        )
        assertEquals(
            "servePartial tak boleh merangkai potongan lewat konstruktor berkas ChainInputStream",
            0, countOccurrences(body, "ChainInputStream(parts)")
        )
    }

    @Test
    fun `servePartial membuka ketiga situs part lewat openAllowedPartial`() {
        val body = bodyOf(serverStripped(), "fun servePartial(")
        assertEquals(
            "servePartial harus membuka .part terpadu, tiap potongan segmen, dan .part non-segmen lewat openAllowedPartial",
            3, countOccurrences(body, "openAllowedPartial(")
        )
        assertEquals(
            "potongan segmen harus dirangkai dari stream yang sudah dibuka",
            1, countOccurrences(body, "ChainInputStream.fromOpenedStreams(opened)")
        )
    }

    @Test
    fun `serveFile tidak lagi membuka berkas selesai dengan FileInputStream polos`() {
        val body = bodyOf(serverStripped(), "fun serveFile(")
        assertEquals(
            "serveFile tak boleh membuka berkas selesai dengan FileInputStream polos (issue #2003)",
            0, countOccurrences(body, "FileInputStream(")
        )
        assertEquals(
            "serveFile harus membuka berkas selesai lewat openNoFollowInput (issue #2003)",
            1, countOccurrences(body, "openNoFollowInput(file)")
        )
    }

    @Test
    fun `serveShare tidak lagi membuka berkas selesai dengan FileInputStream polos`() {
        val body = bodyOf(serverStripped(), "fun serveShare(")
        assertEquals(
            "serveShare tak boleh membuka berkas selesai dengan FileInputStream polos (issue #2003)",
            0, countOccurrences(body, "FileInputStream(file)")
        )
        assertEquals(
            "serveShare harus membuka berkas selesai lewat openNoFollowInput (issue #2003)",
            1, countOccurrences(body, "openNoFollowInput(file)")
        )
    }

    @Test
    fun `serveMedia tidak lagi membuka berkas galeri dengan FileInputStream polos`() {
        val body = bodyOf(serverStripped(), "fun serveMedia(")
        assertEquals(
            "serveMedia tak boleh membuka berkas galeri dengan FileInputStream polos (issue #2033)",
            0, countOccurrences(body, "FileInputStream(")
        )
        assertEquals(
            "serveMedia harus membuka berkas galeri lewat openNoFollowInput (issue #2033)",
            1, countOccurrences(body, "openNoFollowInput(file)")
        )
    }

    @Test
    fun `moveFileToMediaStore tidak lagi menyalin sumber dengan inputStream polos`() {
        val body = bodyOf(serverStripped(), "fun moveFileToMediaStore(")
        assertEquals(
            "moveFileToMediaStore tak boleh menyalin sumber dengan inputStream polos (issue #2033)",
            0, countOccurrences(body, "file.inputStream()")
        )
        assertEquals(
            "moveFileToMediaStore harus menyalin sumber lewat openNoFollowInput (issue #2033)",
            1, countOccurrences(body, "openNoFollowInput(file)")
        )
    }

    @Test
    fun `openAllowedPartial memeriksa kanonik dan root lalu membuka NO_FOLLOW`() {
        val body = bodyOf(serverStripped(), "fun openAllowedPartial(")
        assertTrue(
            "openAllowedPartial harus membaca canonicalPath",
            body.contains("canonicalPath")
        )
        assertTrue(
            "openAllowedPartial harus memeriksa root FS",
            body.contains("isFsPathAllowed(canon)")
        )
        assertTrue(
            "openAllowedPartial harus membuka tanpa mengikuti symlink",
            body.contains("openNoFollowInput(file)")
        )
    }

    @Test
    fun `openNoFollowInput memakai O_RDONLY dan O_NOFOLLOW`() {
        val body = bodyOf(saverStripped(), "fun openNoFollowInput(")
        assertTrue(
            "openNoFollowInput harus membuka baca saja",
            body.contains("O_RDONLY")
        )
        assertTrue(
            "openNoFollowInput harus menolak symlink",
            body.contains("O_NOFOLLOW")
        )
        assertTrue(
            "openNoFollowInput harus mengembalikan FileInputStream dari FD",
            body.contains("FileInputStream(fd)")
        )
    }

    @Test
    fun `HttpControlServer mengimpor openNoFollowInput dari util`() {
        assertTrue(
            "HttpControlServer harus mengimpor openNoFollowInput",
            serverStripped().contains(
                "import com.tasirin.httpdownloadmanager.util.openNoFollowInput"
            )
        )
    }

    @Test
    fun `ChainInputStream menyediakan fromOpenedStreams dan konstruktor berkas tetap ada`() {
        val src = streamsStripped()
        assertTrue(
            "ChainInputStream harus menyediakan fromOpenedStreams",
            src.contains("fun fromOpenedStreams(")
        )
        assertTrue(
            "konstruktor berkas ChainInputStream harus tetap ada untuk pemanggil lama dan tes",
            src.contains("constructor(files: List<File>)")
        )
        assertTrue(
            "konstruktor berkas harus mendelegasikan pembukaan ke openChainFiles",
            src.contains("constructor(files: List<File>) : this(openChainFiles(files))")
        )
    }
}
