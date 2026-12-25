package com.tasirin.httpdownloadmanager.remote

import com.tasirin.httpdownloadmanager.SourceLocator
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Penjaga struktural pra-cek ukuran sumber ZIP MediaStore (issue #1890).
 *
 * Latar: pra-cek "ZIP too large" hanya hidup di cabang filesystem
 * `/api/fs_zip` — folder media (`m:`) dan `/api/media_zip` langsung
 * membuat ZIP sampai batas 256 MB baru gagal. Yang dijaga di sini:
 * kedua jalur media itu menjumlah ukuran sumbernya dulu (lewat
 * `zipMediaFolderSize` / `zipTokensSourceSize`) dan menolak lewat
 * gerbang yang sama SEBELUM `openZipStream` dipanggil, serta pemakaian
 * `mediaUriSize` di `zipTokens` tetap utuh sesudah rename `sizeFor`.
 */
class ZipPrecheckWiringTest {

    private fun source(rel: String): String {
        val found = SourceLocator.findSource(rel)
        assertTrue("$rel tidak ditemukan", found != null)
        return found!!.readText()
    }

    // Buang komentar blok (/** ... */) dan baris (// ...): KDoc di atas
    // fungsi menyebut nama helper — itu bukan pemakaian kode.
    // (Definisi helper satu baris, pola DialogListItemTest: gerbang
    // verifikasi-path membaca perubahan baris definisi di berkas tes
    // sebagai "fungsi dihapus tapi masih dipanggil".)
    private fun stripComments(src: String): String {
        val noBlock = src.replace(Regex("/\\*.*?\\*/", RegexOption.DOT_MATCHES_ALL), "")
        return noBlock.lines().joinToString("\n") { line ->
            val idx = line.indexOf("//")
            if (idx >= 0) line.substring(0, idx) else line
        }
    }

    // Badan satu fungsi: dari tanda tangannya sampai "private " berikutnya
    // di indentasi yang sama (pola DialogListItemTest: contains di seluruh
    // berkas terlalu longgar — openZipStream dipakai dua jalur).
    private fun functionBody(src: String, signature: String): String {
        val start = src.indexOf(signature)
        assertTrue("fungsi $signature tidak ditemukan", start >= 0)
        val end = src.indexOf("\n    private ", start + signature.length)
        return if (end >= 0) src.substring(start, end) else src.substring(start)
    }

    private fun serverSource(): String =
        stripComments(source("src/main/java/com/tasirin/httpdownloadmanager/remote/HttpControlServer.kt"))

    private fun zipCreatorSource(): String =
        stripComments(source("src/main/java/com/tasirin/httpdownloadmanager/remote/ZipCreator.kt"))

    @Test
    fun `fsZip cabang media memakai pra-cek ukuran sebelum membuat ZIP`() {
        val body = functionBody(serverSource(), "private fun fsZip")
        val precheck = body.indexOf("zipMediaFolderSize(")
        val create = body.indexOf("openZipStream(")
        assertTrue("fsZip m: tanpa pra-cek zipMediaFolderSize", precheck >= 0)
        assertTrue("fsZip tanpa openZipStream", create >= 0)
        assertTrue("pra-cek fsZip m: harus sebelum openZipStream", precheck < create)
        assertTrue(body.contains("isZipSourceTooLarge("))
        assertTrue(body.contains("ZIP too large"))
    }

    @Test
    fun `mediaZip memakai pra-cek ukuran token sebelum membuat ZIP`() {
        val body = functionBody(serverSource(), "private fun mediaZip")
        val precheck = body.indexOf("zipTokensSourceSize(")
        val create = body.indexOf("openZipStream(")
        assertTrue("mediaZip tanpa pra-cek zipTokensSourceSize", precheck >= 0)
        assertTrue("mediaZip tanpa openZipStream", create >= 0)
        assertTrue("pra-cek mediaZip harus sebelum openZipStream", precheck < create)
        assertTrue(body.contains("isZipSourceTooLarge("))
        assertTrue(body.contains("ZIP too large"))
    }

    @Test
    fun `zipTokens tetap memakai mediaUriSize sesudah rename sizeFor`() {
        val src = zipCreatorSource()
        assertTrue(src.contains("internal fun mediaUriSize("))
        assertTrue(src.contains("mediaUriSize(context, uri)"))
    }

    @Test
    fun `pindai kursor MediaStore jalur utama berplafon baris`() {
        // Issue #2461: fallback full-scan sudah berplafon (#2351),
        // jalur utama yang selalu dipakai lebih dulu belum. Keempat
        // situs wajib berhenti di plafon baris terpindai.
        val src = serverSource()
        for (sig in listOf(
            "private fun scanMediaSubtreeCounts",
            "private fun zipMediaFolderStamp",
            "private fun zipMediaFolderSize"
        )) {
            assertTrue(
                "$sig tanpa plafon MEDIA_SCAN_MAX_ROWS",
                functionBody(src, sig).contains("MEDIA_SCAN_MAX_ROWS")
            )
        }
        // Penanda terpotong listing diteruskan ke respons, bukan diam.
        assertTrue(functionBody(src, "private fun fsListMedia").contains("totalTruncated"))
        // Issue #2509 (port2509.py): fallback full-scan berhenti di
        // plafon yang sama, jadi ia wajib menandai totalnya sendiri
        // dan meneruskannya ke respons seperti jalur utama.
        val fullScan = functionBody(src, "private fun fsListMediaFullScan")
        assertTrue(fullScan.contains("FS_LISTING_MAX"))
        assertTrue(fullScan.contains("totalTruncated = true"))
        assertTrue(fullScan.contains("\"totalTruncated\""))
        val zip = zipCreatorSource()
        assertTrue(
            "zipMedia tanpa plafon MAX_ZIP_SCAN_ROWS",
            zip.contains("MAX_ZIP_SCAN_ROWS")
        )
    }
}
