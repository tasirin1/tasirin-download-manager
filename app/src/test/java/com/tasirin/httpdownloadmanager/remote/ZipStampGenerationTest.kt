package com.tasirin.httpdownloadmanager.remote

import com.tasirin.httpdownloadmanager.SourceLocator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Penjaga struktural generasi memo cap ZIP (issue #2680): hitungan
 * cap dan kreasi ZIP yang dimulai sebelum mutasi tak boleh memasang
 * memo/entri pra-invalidasi. Yang dijaga: semua pembersihan memo
 * lewat corong bergenerasi, pemasangan memo dan entri bersyarat
 * generasi, dan hasil kreasi tak terpasang di-unlink pemanggil
 * sesudah stream terbuka.
 */
class ZipStampGenerationTest {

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
    fun `pembersihan memo hanya lewat corong bergenerasi`() {
        val src = serverSource()
        val clear = functionBody(src, "private fun clearZipStampMemo()")
        assertTrue("corong tanpa kenaikan generasi", clear.contains("zipStampGeneration++"))
        // Tepat dua clear mentah: di corong itu sendiri dan
        // pembersihan kapasitas di dalam kunci memoizedZipStamp.
        assertEquals(2, Regex("zipStampMemo\\.clear\\(\\)").findAll(src).count())
    }

    @Test
    fun `pemasangan memo dan entri ZIP bersyarat generasi`() {
        val src = serverSource()
        val memo = functionBody(src, "private fun memoizedZipStamp")
        val capture = memo.indexOf("val generation = synchronized(zipStampMemoLock)")
        val compute = memo.indexOf("val stamp = compute()")
        val install = memo.indexOf("if (generation == zipStampGeneration)")
        assertTrue("generasi memo tak ditangkap sebelum hitung", capture in 0 until compute)
        assertTrue("memo dipasang tanpa syarat generasi", install > compute)

        // Issue #2739: generasi kreasi datang dari handler (ditangkap
        // sebelum cap kunci dihitung), bukan ditangkap zipCached
        // sesudah antre slot kreasi.
        val cached = functionBody(src, "private fun zipCached")
        assertTrue(
            "zipCached tak menerima generasi handler",
            cached.startsWith("private fun zipCached(key: String, generation: Long,")
        )
        assertTrue(
            "zipCached masih menangkap generasi sendiri",
            !cached.contains("val generation = synchronized(zipStampMemoLock)")
        )
        val create = cached.indexOf("val file = create()")
        val entryInstall = cached.indexOf("if (generation == zipStampGeneration)")
        assertTrue("entri ZIP dipasang tanpa syarat generasi", entryInstall > create)

        val fsZip = functionBody(src, "private fun fsZip")
        val fsCapture = fsZip.indexOf("val zipGeneration = currentZipStampGeneration()")
        val fsStamp = fsZip.indexOf("memoizedZipStamp(")
        assertTrue("fsZip menangkap generasi sesudah cap", fsCapture in 0 until fsStamp)
        assertTrue("fsZip tak meneruskan generasi", fsZip.contains("openZipStream(key, zipGeneration)"))

        val mediaZip = functionBody(src, "private fun mediaZip")
        val mediaCapture = mediaZip.indexOf("val zipGeneration = currentZipStampGeneration()")
        val mediaStamp = mediaZip.indexOf("val tokenStamp")
        assertTrue("mediaZip menangkap generasi sesudah cap", mediaCapture in 0 until mediaStamp)
        assertTrue(
            "mediaZip tak meneruskan generasi",
            mediaZip.contains("openZipStream(key, zipGeneration)")
        )

        // Issue #2745: kreasi tak terpasang tak meninggalkan
        // hitungan basi di kuncinya.
        assertTrue(
            "hitungan kreasi tak terpasang tak dibersihkan",
            cached.contains("if (!installed) zipWrittenCounts.remove(key)")
        )

        val open = functionBody(src, "private fun openZipStream")
        assertTrue(
            "hasil tak terpasang tak di-unlink sesudah stream terbuka",
            open.contains("if (!installed) runCatching { tmp.delete() }")
        )
        // Issue #2745: gagal membuka stream menghapus berkasnya
        // juga untuk entri terpasang, bukan hanya tak terpasang.
        val openFail = open.indexOf("if (input == null)")
        val openDelete = open.indexOf("runCatching { tmp.delete() }", openFail)
        assertTrue("berkas entri gagal-buka tak dihapus", openDelete > openFail
        )
    }
}
