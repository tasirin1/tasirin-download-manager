package com.tasirin.httpdownloadmanager.remote

import com.tasirin.httpdownloadmanager.SourceLocator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files

/**
 * `fsStats` mengikuti symlink direktori ke luar root saat menjadi akar
 * pindai; listing membocorkan metadata target luar (issue #2058).
 *
 * `fsStats` dulu meng-kanonikkan akar tetapi tak pernah menilai akar
 * itu — berbeda dengan anak-anaknya yang dicek dan dilewati bila di
 * luar root (#1587). Symlink direktori di dalam folder unduhan yang
 * menunjuk ke `/storage/emulated/0/Android/data/<paket-lain>/` ikut
 * dipindai sampai plafon 50.000 entri, terhitung ke statistik induk,
 * dan ter-memo di cache dengan kunci kanonikal luar-root itu. Listing
 * juga mencetak `length()`/`lastModified()` dan token media untuk
 * entri berkas-symlink luar-root (tokennya mati di `serveMedia`, jadi
 * yang bocor hanya metadata).
 *
 * Kini: (1) `fsStats` menolak akar kanonik di luar root — mengembalikan
 * statistik TAK DIKETAHUI `Triple(0, 0L, true)` (semantik #439: penjaga
 * ZIP menolak angka tak pasti) tanpa menulis cache, dan membuang entri
 * basi berkunci sama bila ada; (2) tiap entri halaman listing yang
 * target kanoniknya di luar root mencetak ukuran 0, mtime 0 (sentinel
 * "tak diketahui" yang sudah dipakai klien: tanggal hanya tampil bila
 * `modified > 0`), dan tanpa token media — nama/path/kind tetap tampil.
 *
 * Susulan (issue #2077): cabang BERKAS `fsStats` dulu menjumlah
 * `length()` target luar-root ke `totalSize` induk — celah yang sama
 * dengan yang ditutup #2058 untuk ukuran per-entri listing, sementara
 * cabang direktori sudah dijaga #1587. Kini cabang berkas mengkanonikkan
 * target dan menilainya dengan `isFsEntryMetadataAllowed` yang sama:
 * symlink pelarian tetap terhitung 1 item, ukurannya 0, dan frame
 * ditandai skip (`hadSkip`) agar statistik lokalnya tak ter-memo sebagai
 * angka pasti bila root yang diizinkan berubah; symlink ke dalam root
 * tetap dihitung normal.
 *
 * `HttpControlServer` butuh Context/server hidup sehingga jalur ini
 * tak bisa diuji unit tanpa Robolectric (yang tidak dipakai repo ini).
 * Yang dikunci di sini: (1) vonis murni `isFsEntryMetadataAllowed`
 * atas symlink sungguhan di filesystem; (2) secara struktural, gerbang
 * akar di `fsStats` berdiri SEBELUM lookup cache dan pengembalian
 * tak-diketahui itu, serta listing benar-benar menggerbangi
 * ukuran/mtime/token dengan flag pelarian — mengikuti preseden
 * `ShareTokenRevokeTest`.
 */
class FsStatsEscapingRootTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun rootsOf(root: File): List<String> =
        listOf(root.canonicalFile.absolutePath)

    @Test
    fun `target kanonik di dalam root - metadata diizinkan`() {
        val root = tmp.newFolder("root")
        val sub = File(root, "sub").apply { mkdir() }
        assertTrue(ServerSecurity.isFsEntryMetadataAllowed(sub.canonicalPath, rootsOf(root)))
        assertTrue(ServerSecurity.isFsEntryMetadataAllowed(root.canonicalPath, rootsOf(root)))
    }

    @Test
    fun `target kanonik di luar root - metadata tidak diizinkan`() {
        val root = tmp.newFolder("root")
        val luar = tmp.newFolder("luar")
        assertFalse(ServerSecurity.isFsEntryMetadataAllowed(luar.canonicalPath, rootsOf(root)))
    }

    @Test
    fun `awalan nama root bukan batas segmen - tidak diizinkan`() {
        val root = tmp.newFolder("root")
        // /tmp/.../rootEvil bukan di bawah /tmp/.../root.
        assertFalse(
            ServerSecurity.isFsEntryMetadataAllowed(
                root.canonicalPath + "Evil", rootsOf(root)
            )
        )
    }

    @Test
    fun `symlink direktori ke luar root - target kanoniknya tidak diizinkan`() {
        val root = tmp.newFolder("root")
        val luar = tmp.newFolder("luar")
        File(luar, "rahasia.bin").writeBytes(ByteArray(1234))
        val tautan = root.toPath().resolve("tautan-luar")
        Files.createSymbolicLink(tautan, luar.toPath())
        val kanonik = tautan.toFile().canonicalFile.absolutePath
        assertEquals(luar.canonicalPath, kanonik)
        assertFalse(ServerSecurity.isFsEntryMetadataAllowed(kanonik, rootsOf(root)))
    }

    @Test
    fun `symlink direktori ke dalam root - target kanoniknya diizinkan`() {
        val root = tmp.newFolder("root")
        val sub = File(root, "sub").apply { mkdir() }
        val tautan = root.toPath().resolve("tautan-dalam")
        Files.createSymbolicLink(tautan, sub.toPath())
        assertTrue(
            ServerSecurity.isFsEntryMetadataAllowed(
                tautan.toFile().canonicalFile.absolutePath, rootsOf(root)
            )
        )
    }

    @Test
    fun `symlink berkas ke luar root - target kanoniknya tidak diizinkan`() {
        val root = tmp.newFolder("root")
        val luar = tmp.newFolder("luar")
        val target = File(luar, "rahasia.bin").apply { writeBytes(ByteArray(1234)) }
        val tautan = root.toPath().resolve("tautan.bin")
        Files.createSymbolicLink(tautan, target.toPath())
        // length() lewat tautan membocorkan ukuran target (1234).
        assertEquals(1234L, tautan.toFile().length())
        assertFalse(
            ServerSecurity.isFsEntryMetadataAllowed(
                tautan.toFile().canonicalFile.absolutePath, rootsOf(root)
            )
        )
    }

    private fun readHttpServerSource(): String {
        val found = SourceLocator.findSource(
            "src/main/java/com/tasirin/httpdownloadmanager/remote/HttpControlServer.kt"
        )
        assertTrue("HttpControlServer.kt tidak ditemukan", found != null)
        return found!!.readText()
    }

    /** Tubuh satu fungsi privat: dari penanda awal sampai `private fun`
     *  berikutnya pada indentasi yang sama. */
    private fun functionBody(src: String, signature: String): String {
        val start = src.indexOf(signature)
        assertTrue("fungsi $signature tidak ditemukan", start >= 0)
        val end = src.indexOf("\n    private fun ", start + signature.length)
        assertTrue("akhir fungsi $signature tidak ditemukan", end >= 0)
        return src.substring(start, end)
    }

    @Test
    fun `struktural - gerbang akar fsStats berdiri sebelum lookup cache`() {
        val body = functionBody(readHttpServerSource(), "private fun fsStats(path: String)")
        val gerbang = body.indexOf("isFsEntryMetadataAllowed")
        assertTrue("fsStats harus menilai akar kanoniknya", gerbang >= 0)
        val lookup = body.indexOf("val cached = fsStatsCache[cacheKey]")
        assertTrue("lookup cache fsStats tak ditemukan", lookup >= 0)
        assertTrue("gerbang akar harus SEBELUM lookup cache", gerbang < lookup)
        // Hasil luar-root tak boleh ter-memo: entri basi dibuang dan
        // fungsi kembali dengan statistik tak diketahui.
        assertTrue(
            "entri cache basi berkunci luar-root harus dibuang",
            body.contains("fsStatsCache.remove(cacheKey)")
        )
        val kembali = body.indexOf("return Triple(0, 0L, true)")
        assertTrue("akar luar-root harus kembali tak diketahui", kembali >= 0)
        assertTrue("pengembalian tak diketahui harus SEBELUM lookup cache", kembali < lookup)
    }

    @Test
    fun `struktural - cabang berkas fsStats menggerbangi ukuran symlink pelarian`() {
        val body = functionBody(readHttpServerSource(), "private fun fsStats(path: String)")
        val cabangBerkas = body.indexOf("else if (c.isFile)")
        assertTrue("cabang berkas fsStats tak ditemukan", cabangBerkas >= 0)
        val gerbang = body.indexOf("isFsEntryMetadataAllowed", cabangBerkas)
        assertTrue("cabang berkas harus menilai target kanoniknya", gerbang >= 0)
        val lenTambah = body.indexOf("saturatingAddSizes(totalSize, len)", cabangBerkas)
        assertTrue("cabang berkas harus tetap menjumlah berkas biasa", lenTambah >= 0)
        assertTrue("gerbang pelarian harus SEBELUM penambahan ukuran", gerbang < lenTambah)
        assertTrue(
            "symlink pelarian harus ditandai skip agar statistik lokal tak ter-memo sebagai angka pasti",
            body.indexOf("frame.hadSkip = true", cabangBerkas) >= 0
        )
    }

    @Test
    fun `struktural - listing menggerbangi ukuran mtime dan token entri pelarian`() {
        val body = functionBody(
            readHttpServerSource(),
            "private fun fsListFiles("
        )
        assertTrue("listing harus menghitung flag pelarian per entri", body.contains("escapesRoot"))
        assertTrue(
            "ukuran entri pelarian harus 0, bukan length() target",
            body.contains("if (f.isFile && !escapesRoot) f.length()")
        )
        assertTrue(
            "mtime entri pelarian harus 0, bukan lastModified() target",
            body.contains("if (escapesRoot) 0L else f.lastModified()")
        )
        assertTrue(
            "token media tak boleh dicetak untuk entri pelarian",
            body.contains("else if (allowed && !escapesRoot)")
        )
    }

    @Test
    fun `penjumlahan ukuran jenuh tak meluap negatif`() {
        // Issue #2746: ekspektasi dibuktikan port Python 1:1.
        assertEquals(12L, ServerSecurity.saturatingAddSizes(5, 7))
        assertEquals(
            Long.MAX_VALUE,
            ServerSecurity.saturatingAddSizes(Long.MAX_VALUE - 5, 10)
        )
        assertEquals(
            Long.MAX_VALUE,
            ServerSecurity.saturatingAddSizes(Long.MAX_VALUE, Long.MAX_VALUE)
        )
        assertEquals(0L, ServerSecurity.saturatingAddSizes(0, 0))
    }

    @Test
    fun `struktural - canonical gagal di fsStats fail-closed`() {
        // Issue #2746: cabang direktori dan berkas yang canonical-nya
        // gagal menandai hasil tak pasti, bukan diam/fail-open.
        val body = functionBody(readHttpServerSource(), "private fun fsStats(path: String)")
        assertTrue(body.contains("var listingFailed = rootFile == null"))
        assertTrue(body.contains("if (canon == null)"))
        assertTrue(body.contains("if (canonFile == null) listingFailed = true"))
        assertFalse(body.contains("?: false"))
    }
}
