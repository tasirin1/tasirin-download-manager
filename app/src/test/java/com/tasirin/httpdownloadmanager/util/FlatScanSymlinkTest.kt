package com.tasirin.httpdownloadmanager.util

import com.tasirin.httpdownloadmanager.SourceLocator
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Pengunci penjaga pindai datar (issue #1950).
 *
 * Blok pindai 1 (folder teks) dan 5 (Download publik) memakai
 * `listFiles` datar tanpa penjaga `isInsideRoot` seperti walk blok
 * 4b/6 — symlink video di dalam folder pindai yang menunjuk ke luar
 * folder ikut terindeks lalu tersaji di galeri, dan (saat full access
 * aktif) lolos serve karena target kanoniknya masih di bawah root.
 * Perbaikan: `addFile` menolak berkas yang kanoniknya keluar dari
 * root kanonikal folder pindai (`staysInScanRoot`, pola #1866).
 *
 * Predikat murninya dikunci di sini dengan symlink sungguhan
 * (TemporaryFolder + `Files.createSymbolicLink`, preseden
 * `ZipCreatorTest`); wiring-nya — blok 1 dan 5 benar-benar
 * meneruskan root ke `addFile` — dikunci lewat sumber mengikuti
 * preseden `PartNoFollowTest`, karena `scanUncached` butuh Context
 * Android sehingga tak bisa diuji unit JVM.
 */
class FlatScanSymlinkTest {

    @get:Rule
    val temp = TemporaryFolder()

    private fun source(rel: String): String {
        val found = SourceLocator.findSource(rel)
        assertTrue(
            "$rel tidak ditemukan (user.dir=${System.getProperty("user.dir")})",
            found != null
        )
        return found!!.readText()
    }

    /** Buang komentar + literal string/char: komentar di call-site
     *  menyebut nama guard sehingga hitungan mentah bohong.
     *  (Salinan penstrip `PartNoFollowTest`.) */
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

    private fun countOccurrences(src: String, needle: String): Int {
        var count = 0
        var i = src.indexOf(needle)
        while (i >= 0) {
            count++
            i = src.indexOf(needle, i + needle.length)
        }
        return count
    }

    private fun mediaLibraryStripped(): String {
        val rel = "src/main/java/com/tasirin/httpdownloadmanager/util/MediaLibrary.kt"
        return stripNonCode(source(rel))
    }

    @Test
    fun `berkas biasa di dalam root pindai lolos`() {
        val root = temp.newFolder("pindai")
        val video = File(root, "a.mp4").apply { writeText("isi") }
        assertTrue(MediaLibrary.staysInScanRoot(video, root.canonicalPath))
    }

    @Test
    fun `symlink di dalam root ke target di dalam root lolos`() {
        val root = temp.newFolder("pindai")
        val target = File(root, "asli.mp4").apply { writeText("isi") }
        val link = root.toPath().resolve("tautan.mp4")
        Files.createSymbolicLink(link, target.toPath())
        assertTrue(MediaLibrary.staysInScanRoot(link.toFile(), root.canonicalPath))
    }

    @Test
    fun `symlink di dalam root ke target di luar root ditolak - skenario 1950`() {
        // Folder pindai (mis. folder teks terpilih) berisi symlink video
        // ke video di luar folder (mis. Android/data): kanoniknya keluar
        // dari root pindai sehingga tak boleh terindeks ke galeri.
        val root = temp.newFolder("pindai")
        val luar = temp.newFolder("luar")
        val target = File(luar, "rahasia.mp4").apply { writeText("isi") }
        val link = root.toPath().resolve("tautan.mp4")
        Files.createSymbolicLink(link, target.toPath())
        assertFalse(MediaLibrary.staysInScanRoot(link.toFile(), root.canonicalPath))
    }

    @Test
    fun `symlink menggantung ditolak fail-closed`() {
        val root = temp.newFolder("pindai")
        val link = root.toPath().resolve("putus.mp4")
        Files.createSymbolicLink(link, root.toPath().resolve("tak-ada.mp4"))
        assertFalse(MediaLibrary.staysInScanRoot(link.toFile(), root.canonicalPath))
    }

    @Test
    fun `target mirip awalan root ditolak - batas segmen`() {
        val root = temp.newFolder("pindai")
        val jahat = File(temp.root, "pindai-evil").apply { mkdirs() }
        val target = File(jahat, "a.mp4").apply { writeText("isi") }
        val link = root.toPath().resolve("tautan.mp4")
        Files.createSymbolicLink(link, target.toPath())
        assertFalse(MediaLibrary.staysInScanRoot(link.toFile(), root.canonicalPath))
    }

    @Test
    fun `wiring - blok pindai datar 1 dan 5 meneruskan root kanonikal ke addFile`() {
        val src = mediaLibraryStripped()
        // Dua situs listFiles datar (folder teks blok 1, Download
        // publik blok 5) wajib memanggil addFile dengan rootCanon;
        // walk blok 4b/6 sudah memfilter sendiri dan tak memakai
        // parameter ini, jadi hitungan tepat dua mengunci keduanya.
        assertEquals(
            "blok 1 dan 5 wajib meneruskan rootCanon ke addFile",
            2, countOccurrences(src, "addFile(child, rootCanon = rootCanon)")
        )
        assertTrue(
            "addFile wajib memakai staysInScanRoot saat root diberikan",
            src.contains("if (rootCanon != null && !staysInScanRoot(f, rootCanon)) return")
        )
    }

    @Test
    fun `wiring - pindai datar API di bawah 26 mengalir lewat opendir`() {
        // Issue #2579: cabang API <26 (STB Android 6) wajib
        // mengalirkan anak lewat Os.opendir/readdir/closedir agar
        // anggaran kunjungan menghentikan enumerasi itu sendiri;
        // listFiles hanya fallback bila enumerasi refleksi gagal
        // sebelum handle terbuka, sebelum anak pertama terkumpul,
        // atau karena refleksi ROM menyimpang (issue #2625).
        // Penstrip mengosongkan isi
        // literal string, jadi struktur dinilai dari penanda yang
        // bertahan sesudah kupas (getMethod/Class.forName dengan
        // string kosong) dan nama metode refleksinya dinilai dari
        // sumber mentah dengan bentuk panggilan persisnya.
        val src = mediaLibraryStripped()
        val raw = source(
            "src/main/java/com/tasirin/httpdownloadmanager/util/MediaLibrary.kt"
        )
        assertTrue(raw.contains("getMethod(\"opendir\", String::class.java)"))
        assertTrue(raw.contains("getMethod(\"readdir\", dirClass)"))
        assertTrue(raw.contains("\"closedir\""))
        assertTrue(src.contains("osClass = Class.forName(\"\")"))
        assertTrue(src.contains("val dirClass = Class.forName(\"\")"))
        assertTrue(src.contains("val readdir = osClass.getMethod(\"\", dirClass)"))
        assertTrue(src.contains("oc.getMethod("))
        val opendirAt = src.indexOf(
            "handle = osClass.getMethod(\"\", String::class.java)"
        )
        assertTrue("panggilan opendir refleksi tidak ditemukan", opendirAt >= 0)
        val catchAt = src.indexOf("catch (e: Exception)", opendirAt)
        val listAt = src.indexOf("dir.listFiles", opendirAt)
        assertTrue(
            "listFiles datar hanya boleh sesudah catch enumerasi refleksi",
            catchAt > opendirAt && listAt > catchAt
        )
        assertTrue(
            "fallback listFiles bila handle belum terbuka, belum ada " +
                "anak terkumpul, atau refleksi gagal (issue #2625)",
            src.indexOf(
                "if (handle == null || delivered == 0 || reflectionFailed)",
                catchAt
            ) in (catchAt + 1) until listAt
        )
        assertTrue(
            "anak terkumpul dihitung sebelum action dipanggil",
            src.indexOf("delivered++", opendirAt) in (opendirAt + 1) until catchAt
        )
    }
}
