package com.tasirin.httpdownloadmanager

import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Penjaga struktural gerbang host hasil grab WebExtract (issue #1899).
 *
 * Latar: `runGrabScript` menerima `src` dari skrip JS hanya dengan cek
 * skema `src.startsWith("http")` — URL video ke loopback/metadata yang
 * ditanam DOM halaman tontonan (atau iklan di dalamnya) diteruskan ke
 * `onVideoFound` tanpa gerbang host apa pun; satu-satunya penahan adalah
 * engine di hilir (`addDownload`). Yang dijaga di sini: penerimaan hasil
 * grab melewati `isExtractRedirectAllowed` — gerbang yang sama dengan
 * semua jalur ekstraktor lain (#1559) — sebelum `onVideoFound`, dan
 * `src` yang ditolak gerbang tetap jatuh ke jalur gagal grab manual
 * (bukan ditelan diam-diam). Logika Activity tak bisa jalan di unit
 * test JVM tanpa Robolectric, jadi wiring-nya dikunci struktural
 * (pola DialogListItemTest / PickedFolderDiagTest); semantik gerbangnya
 * sendiri sudah dikunci `SocialMediaExtractorTest`.
 */
class WebExtractGrabGateTest {

    private fun source(rel: String): String {
        val found = SourceLocator.findSource(rel)
        assertTrue("$rel tidak ditemukan", found != null)
        return found!!.readText()
    }

    // Buang komentar blok (/** ... */) dan baris (// ...): komentar di
    // atas kondisi penerimaan menyebut gerbang #1559 — itu bukan
    // pemakaian kode. (Definisi helper satu baris, pola
    // DialogListItemTest: gerbang verifikasi-path membaca perubahan
    // baris definisi di berkas tes sebagai "fungsi dihapus tapi masih
    // dipanggil".)
    private fun stripComments(src: String): String {
        val noBlock = src.replace(Regex("/\\*.*?\\*/", RegexOption.DOT_MATCHES_ALL), "")
        return noBlock.lines().joinToString("\n") { line ->
            val idx = line.indexOf("//")
            if (idx >= 0) line.substring(0, idx) else line
        }
    }

    // Badan satu fungsi: dari tanda tangannya sampai "private " berikutnya
    // di indentasi yang sama (pola PickedFolderDiagTest).
    private fun functionBody(src: String, signature: String): String {
        val start = src.indexOf(signature)
        assertTrue("fungsi $signature tidak ditemukan", start >= 0)
        val end = src.indexOf("\n    private ", start + signature.length)
        return if (end >= 0) src.substring(start, end) else src.substring(start)
    }

    private fun grabSource(): String =
        stripComments(source("src/main/java/com/tasirin/httpdownloadmanager/WebExtractActivity.kt"))

    @Test
    fun `skema http https persis menolak skema asing sehost`() {
        // Ekspektasi port Python 1:1 port-2891.py (12 kasus OK,
        // issue #2891): awalan "http" saja meloloskan httpx://.
        assertTrue(isHttpOrHttpsUrl("https://host/v"))
        assertTrue(isHttpOrHttpsUrl("http://host/v"))
        assertTrue(isHttpOrHttpsUrl("HTTPS://host/v"))
        assertTrue(isHttpOrHttpsUrl("Http://host/v"))
        assertTrue(!isHttpOrHttpsUrl("httpx://host/v"))
        assertTrue(!isHttpOrHttpsUrl("httpsx://host/v"))
        assertTrue(!isHttpOrHttpsUrl("http:host"))
        assertTrue(!isHttpOrHttpsUrl("https:/host"))
        assertTrue(!isHttpOrHttpsUrl("javascript:alert(1)"))
        assertTrue(!isHttpOrHttpsUrl("about:blank"))
        assertTrue(!isHttpOrHttpsUrl(""))
        assertTrue(!isHttpOrHttpsUrl(" http://host/v"))
    }

    @Test
    fun `hasil grab melewati gerbang host sebelum onVideoFound`() {
        val body = functionBody(grabSource(), "private fun runGrabScript")
        val gate = body.indexOf("isExtractRedirectAllowed(src)")
        assertTrue("runGrabScript tidak memanggil isExtractRedirectAllowed(src)", gate >= 0)
        val found = body.indexOf("onVideoFound(src")
        assertTrue("runGrabScript tidak memanggil onVideoFound(src)", found >= 0)
        assertTrue("gerbang host harus mendahului onVideoFound", gate < found)
    }

    @Test
    fun `kondisi terima src menggabungkan cek skema dengan gerbang host`() {
        val body = functionBody(grabSource(), "private fun runGrabScript")
        assertTrue(body.contains("isHttpOrHttpsUrl(src) && SocialMediaExtractor.isExtractRedirectAllowed(src)"))
    }

    @Test
    fun `src yang ditolak gerbang tetap jatuh ke jalur gagal grab manual`() {
        val body = functionBody(grabSource(), "private fun runGrabScript")
        val gate = body.indexOf("isExtractRedirectAllowed(src)")
        val manual = body.indexOf("else if (manual)")
        assertTrue("jalur manual hilang dari runGrabScript", manual >= 0)
        assertTrue("jalur manual harus sesudah kondisi gerbang", manual > gate)
    }

    @Test
    fun `ketukan manual gagal di gerbang mana pun memberi umpan balik`() {
        // Issue #2587: gerbang host, payload raksasa, gagal parse, dan
        // skrip tak terbaca sebelumnya kembali senyap untuk ketukan
        // manual; keempatnya kini lewat noteManualGrabFailed.
        val body = functionBody(grabSource(), "private fun runGrabScript")
        assertTrue(body.split("noteManualGrabFailed(manual)").size - 1 >= 4)
        val helper = functionBody(grabSource(), "private fun noteManualGrabFailed")
        assertTrue(helper.contains("if (manual)"))
        assertTrue(helper.contains("R.string.web_extract_failed"))
    }

    @Test
    fun `plafon payload grab url dan judul`() {
        // Issue #2312.
        assertTrue(capGrabUrl("x".repeat(8192)).isNotEmpty())
        assertTrue(capGrabUrl("x".repeat(8193)).isEmpty())
        assertTrue(capGrabTitle("y".repeat(999)).length == 512)
        // Jalur kehabisan rantai meneruskan webView.title mentah
        // (issue #2759): plafon wajib di kedua titik putExtra
        // hasil, bukan hanya di pemanggil yang ingat memangkas.
        val src = grabSource()
        assertTrue(
            functionBody(src, "private fun onVideoFound")
                .contains("capGrabTitle(title)")
        )
        assertTrue(
            functionBody(src, "private fun onEpisodesOnly")
                .contains("capGrabTitle(title)")
        )
    }

    @Test
    fun `plafon payload menghitung escape json dan cookie`() {
        // Ekspektasi port Python 1:1 port-2689.py (10 kasus OK).
        assertTrue(jsonEscapedLength("abc") == 3)
        assertTrue(jsonEscapedLength("a\"b") == 4)
        assertTrue(jsonEscapedLength("a\\b") == 4)
        assertTrue(jsonEscapedLength("a\nb") == 4)
        assertTrue(jsonEscapedLength("a\u0001b") == 8)
        assertTrue(jsonEscapedLength("\"".repeat(100)) == 200)
        // Garis miring ikut ter-escape org.json (issue #2938,
        // ekspektasi port-2938.py 10 kasus OK).
        assertTrue(jsonEscapedLength("a/b") == 4)
        assertTrue(jsonEscapedLength("/") == 2)
        assertTrue(jsonEscapedLength("https://h/watch/ep1") == 23)
        assertTrue(jsonEscapedLength("/".repeat(8192)) == 16384)
        assertTrue(capGrabCookies("a=1; b=2") == "a=1; b=2")
        assertTrue(capGrabCookies("x".repeat(20_000)).isEmpty())
        assertTrue(
            capGrabCookies(
                "a=" + "x".repeat(100) + "; b=" + "y".repeat(20_000)
            ) == "a=" + "x".repeat(100)
        )
        assertTrue(capGrabCookies("a=1; ".repeat(10_000)).length <= 16_384)
        // Pasangan pertama raksasa tak lagi membuang pasangan
        // sesi kecil sesudahnya (issue #2765, port-2765.py).
        assertTrue(
            capGrabCookies(
                "big=" + "x".repeat(20_000) + "; sess=abc; theme=dark"
            ) == "sess=abc; theme=dark"
        )
    }
}
