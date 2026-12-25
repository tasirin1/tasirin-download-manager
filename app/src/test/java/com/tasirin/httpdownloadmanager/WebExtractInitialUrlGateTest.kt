package com.tasirin.httpdownloadmanager

import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Penjaga struktural gerbang URL awal WebExtract (issue #2012).
 *
 * Latar: `WebExtractActivity.onCreate` hanya memeriksa skema http(s) +
 * host tak kosong, lalu `loadUrl(watchUrl)` — URL awal literal
 * loopback/metadata (127.x, 0/8, [::1], 169.254.169.254, bentuk
 * numerik) dimuat di WebView ber-JS sebelum gerbang hilir hasil grab
 * (#1899) sempat bekerja. Yang dijaga di sini: URL awal melewati
 * gerbang literal #1862 (`isBlockedLiteralHost`) sebelum `loadUrl`,
 * dan batch episode melewati episode ber-host literal berbahaya tanpa
 * meluncurkan WebExtract (tanpa ini satu link jahat menggugurkan
 * seluruh batch lewat RESULT_CANCELED). Logika Activity tak bisa
 * jalan di unit test JVM tanpa Robolectric, jadi wiring-nya dikunci
 * struktural (pola WebExtractGrabGateTest); semantik gerbangnya
 * sendiri sudah dikunci `RedirectSafetyTest` / `LoadedQueueSanitizeTest`.
 */
class WebExtractInitialUrlGateTest {

    private fun source(rel: String): String {
        val found = SourceLocator.findSource(rel)
        assertTrue("$rel tidak ditemukan", found != null)
        return found!!.readText()
    }

    // Buang komentar blok (/** ... */) dan baris (// ...): komentar di
    // atas gerbang menyebut nomor issue — itu bukan pemakaian kode.
    private fun stripComments(src: String): String {
        val noBlock = src.replace(Regex("/\\*.*?\\*/", RegexOption.DOT_MATCHES_ALL), "")
        return noBlock.lines().joinToString("\n") { line ->
            val idx = line.indexOf("//")
            if (idx >= 0) line.substring(0, idx) else line
        }
    }

    // Badan satu fungsi: dari tanda tangannya sampai fungsi berikutnya
    // di indentasi yang sama.
    private fun functionBody(src: String, signature: String, nextMarker: String): String {
        val start = src.indexOf(signature)
        assertTrue("fungsi $signature tidak ditemukan", start >= 0)
        val end = src.indexOf(nextMarker, start + signature.length)
        return if (end >= 0) src.substring(start, end) else src.substring(start)
    }

    private fun webExtractSource(): String =
        stripComments(source("src/main/java/com/tasirin/httpdownloadmanager/WebExtractActivity.kt"))

    private fun mainSource(): String =
        stripComments(source("src/main/java/com/tasirin/httpdownloadmanager/MainActivity.kt"))

    @Test
    fun `URL awal melewati gerbang literal sebelum loadUrl`() {
        val body = functionBody(webExtractSource(), "override fun onCreate", "\n    private fun grabScript")
        val gate = body.indexOf("isBlockedLiteralHost(allowedHost)")
        assertTrue("onCreate tidak memanggil isBlockedLiteralHost(allowedHost)", gate >= 0)
        val load = body.indexOf("webView.loadUrl(watchUrl)")
        assertTrue("onCreate tidak memanggil webView.loadUrl(watchUrl)", load >= 0)
        assertTrue("gerbang literal harus mendahului loadUrl", gate < load)
    }

    @Test
    fun `URL awal yang ditolak gerbang menutup activity sebelum loadUrl`() {
        val body = functionBody(webExtractSource(), "override fun onCreate", "\n    private fun grabScript")
        val gate = body.indexOf("isBlockedLiteralHost(allowedHost)")
        val finish = body.indexOf("finish()")
        assertTrue("onCreate tidak memanggil finish() untuk URL ditolak", finish >= 0)
        assertTrue("gerbang literal harus mendahului finish()", gate < finish)
    }

    @Test
    fun `batch episode melewati URL literal berbahaya tanpa meluncurkan WebExtract`() {
        val body = functionBody(mainSource(), "fun runEpisodeBatch(", "\n        fun offerEpisodeBatch(")
        val gate = body.indexOf("isBlockedLiteralHost(urlHostOf(next.url))")
        assertTrue("runEpisodeBatch tidak memeriksa isBlockedLiteralHost(urlHostOf(next.url))", gate >= 0)
        val launch = body.indexOf("webExtractLauncher.launch(")
        assertTrue("runEpisodeBatch tidak meluncurkan WebExtract", launch >= 0)
        assertTrue("gerbang batch harus mendahului peluncuran WebExtract", gate < launch)
    }

    @Test
    fun `penolakan hasil WebExtract pulih memakai pesan khusus tiap alasan`() {
        // Issue #2586: else generik web_extract_failed menyuruh Grab
        // lagi padahal video ditemukan tetapi ditolak admission.
        val body = functionBody(
            mainSource(),
            "private fun handleRestoredWebExtractResult",
            "\n    override fun onSaveInstanceState"
        )
        assertTrue(body.contains("AddRejection.INVALID_URL -> R.string.add_invalid_url"))
        assertTrue(body.contains("AddRejection.BLOCKED_HOST -> R.string.add_blocked_host"))
        assertTrue(body.contains("AddRejection.VALUE_TOO_LONG -> R.string.add_value_too_long"))
        assertTrue(body.contains("AddRejection.INVALID_CHECKSUM -> R.string.add_invalid_checksum"))
        // web_extract_failed hanya untuk cabang tanpa video sama sekali.
        assertTrue(body.indexOf("R.string.web_extract_failed") ==
            body.lastIndexOf("R.string.web_extract_failed"))
    }

    @Test
    fun `episode yang dilewati batch melanjutkan ke episode berikutnya`() {
        val body = functionBody(mainSource(), "fun runEpisodeBatch(", "\n        fun offerEpisodeBatch(")
        val gate = body.indexOf("isBlockedLiteralHost(urlHostOf(next.url))")
        val recurse = body.indexOf("runEpisodeBatch(remaining, total, added)", gate)
        assertTrue("episode yang ditolak gerbang harus melanjutkan batch lewat rekursi", recurse > gate)
    }
}
