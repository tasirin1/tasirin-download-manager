package com.tasirin.httpdownloadmanager.util

import com.tasirin.httpdownloadmanager.SourceLocator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Pengunci call-site sidecar checksum tanpa-follow-symlink dan
 * rename sidecar yang melewati symlink (issue #2061, tindak lanjut
 * #2036 sisi sidecar).
 *
 * `sidecarChecksum` membaca sidecar lewat `readBoundedBytes` ->
 * `file.inputStream()` yang MENGIKUTI symlink — berbeda dengan
 * salinan sidecar `move()` yang sudah memakai `openNoFollowInput`
 * (#2008). Pembacanya (`DownloadEngine.verifyChecksum`) dipanggil
 * SESUDAH publish dengan `published.filePath`, jadi sidecar dibaca
 * dari folder tujuan bersama: aplikasi lain berakses tulis ke folder
 * itu bisa menanam symlink `Film.mp4.sha256` ke berkas korban, dan
 * saat berkas di-rename, `renameSidecars` memindah tautan itu lewat
 * `renameTo` polos ke nama baru — lalu terbaca sebagai ekspektasi
 * checksum (peringatan mismatch palsu, WARN_AND_KEEP).
 *
 * Yang dikunci di sini adalah WIRING-nya: `sidecarChecksum` harus
 * membuka sidecar lewat `openNoFollowInput(side)` (O_RDONLY|O_NOFOLLOW
 * atomik — symlink membuat open GAGAL/ELOOP) dan membaca berbatas
 * lewat `readBoundedInput`; `renameSidecars` harus mencegat sidecar
 * symlink dengan `lstat` (`isPlantedSymlink`) SEBELUM rename maupun
 * hapus (tautan ditinggalkan di nama lama), lalu memverifikasi target
 * sesudah rename dan membatalkan pindahan bila yang dipindah ternyata
 * tautan — seperti berkas utama (`renameRegularFile`, #2036).
 * `Os.lstat`/`Os.open` adalah stub di unit test JVM, jadi perilaku
 * keduanya tidak bisa dieksekusi di sini — yang dijaga adalah posisi
 * dan bentuk pemakaiannya di sumber, mengikuti preseden
 * `RenameSymlinkTest` (#2036) dan `MoveSidecarNoFollowTest` (#2008).
 */
class SidecarSymlinkTest {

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

    private fun fileSaverStripped(): String {
        val rel = "src/main/java/com/tasirin/httpdownloadmanager/util/FileSaver.kt"
        return stripNonCode(source(rel))
    }

    @Test
    fun `sidecarChecksum membaca sidecar lewat openNoFollowInput bukan readBoundedBytes`() {
        val body = bodyOf(fileSaverStripped(), "fun sidecarChecksum(item:")
        assertEquals(
            "sidecarChecksum tak boleh lagi memakai readBoundedBytes yang mengikuti symlink",
            0, countOccurrences(body, "readBoundedBytes(side")
        )
        assertEquals(
            "sidecarChecksum tak boleh memakai side inputStream polos yang mengikuti symlink",
            0, countOccurrences(body, "side.inputStream()")
        )
        assertEquals(
            "sidecarChecksum harus membuka sidecar tepat sekali lewat openNoFollowInput(side)",
            1, countOccurrences(body, "openNoFollowInput(side)")
        )
        assertEquals(
            "sidecarChecksum harus membaca berbatas lewat readBoundedInput",
            1, countOccurrences(body, "readBoundedInput(ins, SIDECAR_MAX_BYTES)")
        )
    }

    @Test
    fun `renameSidecars melewati sidecar symlink sebelum rename atau hapus`() {
        val body = bodyOf(fileSaverStripped(), "fun renameSidecars(from:")
        val gate = body.indexOf("isPlantedSymlink(src)")
        val rename = body.indexOf("src.renameTo(dst)")
        val delete = body.indexOf("src.delete()")
        assertTrue(
            "renameSidecars harus mencegat sidecar symlink sebelum rename",
            gate >= 0 && rename >= 0 && gate < rename
        )
        assertTrue(
            "renameSidecars harus mencegat sidecar symlink sebelum hapus (tautan ditinggal di nama lama)",
            gate >= 0 && delete >= 0 && gate < delete
        )
    }

    @Test
    fun `renameSidecars membatalkan pindahan bila target ternyata symlink`() {
        val body = bodyOf(fileSaverStripped(), "fun renameSidecars(from:")
        val rename = body.indexOf("src.renameTo(dst)")
        val verify = body.indexOf("isPlantedSymlink(dst)")
        assertTrue(
            "renameSidecars harus memverifikasi target sesudah rename",
            rename >= 0 && verify >= 0 && verify > rename
        )
        assertTrue(
            "target sidecar yang ternyata symlink harus direname kembali ke sumber (pindahan dibatalkan)",
            body.contains("dst.renameTo(src)")
        )
    }
}
