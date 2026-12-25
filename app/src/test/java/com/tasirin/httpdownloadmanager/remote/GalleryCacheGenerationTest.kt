package com.tasirin.httpdownloadmanager.remote

import com.tasirin.httpdownloadmanager.SourceLocator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Penjaga struktural generasi cache galeri (issue #2679): scan lama
 * yang selesai sesudah invalidasi tak boleh menghidupkan daftar basi
 * atau menimpa cache segar. Yang dijaga: invalidasi menaikkan
 * generasi di bawah kunci, scan menangkap generasi sebelum berjalan
 * dan hanya memasang hasil bila generasi belum berubah, serta tak
 * ada penugasan cache galeri di luar kedua jalur itu.
 */
class GalleryCacheGenerationTest {

    private fun serverSource(): String {
        val found = SourceLocator.findSource(
            "src/main/java/com/tasirin/httpdownloadmanager/remote/HttpControlServer.kt"
        )
        assertTrue("HttpControlServer.kt tidak ditemukan", found != null)
        val src = found!!.readText()
        val noBlock = src.replace(Regex("/\\*.*?\\*/", RegexOption.DOT_MATCHES_ALL), "")
        return noBlock.lines().joinToString("\n") { line ->
            val idx = line.indexOf("//")
            if (idx >= 0) line.substring(0, idx) else line
        }
    }

    private fun functionBody(src: String, signature: String): String {
        val start = src.indexOf(signature)
        assertTrue("fungsi $signature tidak ditemukan", start >= 0)
        val end = src.indexOf("\n    private ", start + signature.length)
        return if (end >= 0) src.substring(start, end) else src.substring(start)
    }

    @Test
    fun `invalidasi menaikkan generasi dan scan memasang bersyarat`() {
        val src = serverSource()
        val invalidate = functionBody(src, "internal fun invalidateGalleryCache()")
        assertTrue(
            "invalidasi tanpa kenaikan generasi",
            invalidate.contains("galleryCacheGeneration++")
        )
        val scan = functionBody(src, "private fun scannedGallery")
        val capture = scan.indexOf("val (generation, scanSeq) = synchronized(galleryCacheLock)")
        val run = scan.indexOf("MediaLibrary.scan(")
        val install = scan.indexOf("if (generation == galleryCacheGeneration)")
        assertTrue("generasi tak ditangkap sebelum scan", capture in 0 until run)
        assertTrue("hasil scan dipasang tanpa syarat generasi", install > run)
        // Issue #2745: scan yang mulai lebih tua tak menimpa hasil
        // scan lebih baru, dan cap TTL dari waktu pasang.
        assertTrue(
            "pemasangan tanpa syarat nomor urut scan",
            scan.contains("scanSeq > galleryCacheScanSeq")
        )
        assertTrue(
            "cap TTL masih dari waktu mulai scan",
            !scan.contains("Triple(now, folders, result)")
        )
    }

    @Test
    fun `tak ada penugasan cache galeri di luar jalur generasi`() {
        val src = serverSource()
        // Tepat dua penugasan: pengosongan saat invalidasi dan
        // pemasangan bersyarat sesudah scan.
        assertEquals(2, Regex("galleryCache = ").findAll(src).count())
    }
}
