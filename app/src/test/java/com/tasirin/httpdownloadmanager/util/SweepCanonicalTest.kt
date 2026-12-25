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
 * Pengunci sapuan folder luar kanonikal (issue #2009, residu #1995).
 *
 * `cleanupOrphanPartials` menyapu staging `.part` di folder teks /
 * folder tujuan memakai path mentah: `listFiles()` mengikuti symlink
 * induk dan `f.delete()` menghapus berkas yang dicapai lewat path
 * itu, sementara penjaga klaim (`shouldSweepExternalStaging`)
 * membandingkan string path mentah dengan klaim tercatat. Bila
 * folder teks ditukar symlink ke folder korban, berkas korban yang
 * namanya kebetulan sama dengan klaim staging lama (>2 jam) cocok
 * dengan klaim dan terhapus — satu-satunya jalur hapus di area ini
 * yang lolos dari validasi kanonik (semua jalur TULIS sudah lewat
 * `preparedWriteDir`).
 *
 * Perbaikan: direktori sapu dikanonikkan segar sebelum `listFiles`,
 * sehingga `f.absolutePath` sudah kanonikal dan hanya cocok dengan
 * klaim tercatat (dicatat kanonikal saat tulis) bila berkas itu
 * memang staging milik aplikasi di folder aslinya; `protectedPaths`
 * dikanonikkan juga saat dibangun agar perlindungan item terdaftar
 * tetap cocok; dan sesaat sebelum hapus, kanonikal induk dibaca
 * ulang (pola #2006) agar penukaran di antara list dan hapus
 * tertangkap. Klaim TIDAK dikanonikkan ulang saat sapuan: kanonik
 * segar atas kunci tersimpan justru mengikuti symlink yang ditukar
 * dan membuat penjaga lolos tautologis (jebakan yang sama dengan
 * #2006) — klaim dibandingkan apa adanya seperti saat dicatat.
 *
 * `cleanupOrphanPartials` butuh Context sehingga tak bisa diuji
 * fungsional di JVM; keputusan sapunya (kanonikal kandidat vs klaim
 * tercatat) diuji di sini dengan symlink sungguhan lewat helper
 * murni, dan wiring-nya dikunci lewat tes call-site mengikuti
 * preseden `PublishParentSwapTest`.
 */
class SweepCanonicalTest {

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

    private fun indexOfNth(src: String, needle: String, n: Int): Int {
        var idx = -1
        var from = 0
        repeat(n) {
            idx = src.indexOf(needle, from)
            if (idx < 0) return -1
            from = idx + needle.length
        }
        return idx
    }

    private fun fileSaverStripped(): String {
        val rel = "src/main/java/com/tasirin/httpdownloadmanager/util/FileSaver.kt"
        return stripNonCode(source(rel))
    }

    @Test
    fun `sapuan menolak berkas korban senama sesudah folder teks ditukar symlink`() {
        val base = Files.createTempDirectory("sweepCanonicalSwap").toFile()
        try {
            val hour = 60L * 60 * 1000
            val teks = File(base, "teks").apply { mkdirs() }
            val korban = File(base, "korban").apply { mkdirs() }
            // Klaim dicatat kanonikal saat tulis, ketika folder teks
            // masih direktori asli.
            val claim = File(teks, "film.mp4.part").canonicalFile.absolutePath
            val recorded = setOf(claim)
            // Sebelum ditukar: kandidat di folder asli cocok dengan klaim.
            val sebelum = File(teks, "film.mp4.part").canonicalFile.absolutePath
            assertTrue(shouldSweepExternalStaging(sebelum, recorded, 3 * hour))
            // Penukar mengganti folder teks dengan symlink ke korban;
            // korban berisi berkas .part senama yang sudah tua.
            assertTrue(teks.delete())
            Files.createSymbolicLink(teks.toPath(), korban.toPath())
            File(korban, "film.mp4.part").apply { createNewFile() }
            // Sapuan mengkanonikkan direktori sapu dulu (seperti
            // cleanupOrphanPartials): kandidat kanonikal menunjuk
            // korban dan TIDAK cocok dengan klaim yang dicatat di
            // folder asli — berkas korban selamat.
            val sweepDir = teks.canonicalFile
            assertEquals(korban.canonicalFile.absolutePath, sweepDir.absolutePath)
            val kandidat = File(sweepDir, "film.mp4.part").canonicalFile.absolutePath
            assertFalse(
                "kandidat kanonikal di folder korban harus tak cocok dengan klaim folder asli",
                shouldSweepExternalStaging(kandidat, recorded, 3 * hour)
            )
        } finally {
            base.deleteRecursively()
        }
    }

    @Test
    fun `folder teks yang sah lewat alias symlink tetap tersapu`() {
        val base = Files.createTempDirectory("sweepCanonicalAlias").toFile()
        try {
            val hour = 60L * 60 * 1000
            val asli = File(base, "asli").apply { mkdirs() }
            // Jalur folder tersimpan lewat alias (mis. /sdcard) —
            // klaim dicatat kanonikal saat tulis.
            val alias = File(base, "alias")
            Files.createSymbolicLink(alias.toPath(), asli.toPath())
            val claim = File(asli, "film.mp4.part").canonicalFile.absolutePath
            val recorded = setOf(claim)
            // Kandidat yang dicapai lewat alias dikanonikkan ke folder
            // asli sehingga tetap cocok dengan klaim: sapuan yatim
            // yang sah tidak rusak oleh perbaikan ini.
            val kandidat = File(alias, "film.mp4.part").canonicalFile.absolutePath
            assertEquals(claim, kandidat)
            assertTrue(shouldSweepExternalStaging(kandidat, recorded, 3 * hour))
        } finally {
            base.deleteRecursively()
        }
    }

    @Test
    fun `sapuan folder luar mengkanonikkan direktori sapu sebelum listFiles`() {
        val body = bodyOf(fileSaverStripped(), "fun cleanupOrphanPartials(")
        // Tiga titik kanonikalisasi direktori mentah: pembangunan
        // protectedPaths, protectedVariants (issue #2812), dan
        // loop sapu direktori File.
        assertEquals(
            "protectedPaths dan loop sapu harus mengkanonikkan direktori mentahnya",
            3, countOccurrences(body, "rawDir.canonicalFile")
        )
        // Kanonikalisasi direktori sapu harus mendahului guard klaim
        // jalur File (guard kedua — yang pertama milik pohon SAF),
        // kalau tidak listFiles sudah menelusuri korban sebelum
        // penjaga sempat menilai.
        val sweepCanon = body.indexOf("rawDir.canonicalFile")
        val guardFile = indexOfNth(body, "shouldSweepExternalStaging(", 2)
        assertTrue("kanonikalisasi direktori sapu harus ada", sweepCanon >= 0)
        assertTrue("guard klaim jalur File harus ada", guardFile >= 0)
        assertTrue(
            "direktori sapu harus dikanonikkan sebelum guard klaim jalur File",
            sweepCanon < guardFile
        )
    }

    @Test
    fun `sapuan folder luar memeriksa ulang kanonikal induk sebelum hapus`() {
        val body = bodyOf(fileSaverStripped(), "fun cleanupOrphanPartials(")
        assertTrue(
            "hapus jalur File harus didahului baca ulang kanonikal induk kandidat",
            body.contains("f.canonicalFile.parentFile")
        )
        assertTrue(
            "baca ulang itu harus dibandingkan dengan direktori sapu kanonikal",
            body.contains("== dir")
        )
        // Penjaga pra-hapus harus berada sesudah guard klaim jalur
        // File (guard kedua) dan sebelum titik hapusnya (pola #2006).
        val guardFile = indexOfNth(body, "shouldSweepExternalStaging(", 3)
        val recheck = body.indexOf("f.canonicalFile.parentFile", guardFile)
        val hapus = body.indexOf(".delete()", guardFile)
        assertTrue("guard klaim jalur File harus ada", guardFile >= 0)
        assertTrue("pemeriksaan ulang harus ada", recheck >= 0)
        assertTrue("titik hapus jalur File harus ada", hapus >= 0)
        assertTrue("pemeriksaan ulang harus sesudah guard klaim", recheck > guardFile)
        assertTrue("pemeriksaan ulang harus sebelum hapus", recheck < hapus)
    }
}
