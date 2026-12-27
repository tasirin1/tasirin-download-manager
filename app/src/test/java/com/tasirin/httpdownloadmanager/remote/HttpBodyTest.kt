package com.tasirin.httpdownloadmanager.remote

import fi.iki.elonen.NanoHTTPD
import java.io.ByteArrayInputStream
import java.io.InputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Sesi HTTP palsu untuk menguji drainBody: header + body mentah. */
private class FakeSession(
    private val headers: Map<String, String>,
    body: ByteArray
) : NanoHTTPD.IHTTPSession {
    val input = ByteArrayInputStream(body)
    override fun execute() {}
    override fun getCookies(): NanoHTTPD.CookieHandler? = null
    override fun getHeaders(): Map<String, String> = headers
    override fun getInputStream(): InputStream = input
    override fun getMethod(): NanoHTTPD.Method = NanoHTTPD.Method.POST
    override fun getParms(): Map<String, String> = emptyMap()
    override fun getParameters(): Map<String, List<String>> = emptyMap()
    override fun getQueryParameterString(): String? = null
    override fun getRemoteIpAddress(): String = "127.0.0.1"
    override fun getRemoteHostName(): String = "localhost"
    override fun getUri(): String = "/api/x"
    override fun parseBody(files: MutableMap<String, String>) {}
}

class HttpBodyTest {
    @Test
    fun `tenggat laju baca body menggugurkan tetesan slow-loris`() {
        // Issue #2742: ekspektasi dibuktikan port Python 1:1.
        assertFalse(isBodyReadTooSlow(30_000, 0))
        assertTrue(isBodyReadTooSlow(59_000, 1))
        assertFalse(isBodyReadTooSlow(59_000, 60_000))
        assertTrue(isBodyReadTooSlow(120_000, 60_000))
        assertFalse(isBodyReadTooSlow(3_600_000, 500L * 1024 * 1024))
        // Multipart ditolak secara BAWAAN (issue #2869): pemanggil
        // yang lupa argumen tak menghidupkan lagi jalur parseBody
        // tanpa tenggat; penolakan sebelum parseBody membaca apa pun.
        val s = FakeSession(
            mapOf(
                "content-type" to "multipart/form-data; boundary=x",
                "content-length" to "5"
            ),
            "HELLO".toByteArray()
        )
        try {
            readForm(s)
            throw AssertionError("harusnya IOException")
        } catch (_: java.io.IOException) {
            // diharapkan
        }
        assertEquals(5, s.input.available())
    }

    @Test
    fun `tenggat form memotong slow-loris pra-auth dan multipart ditolak semua endpoint`() {
        // Issue #2803: ekspektasi dibuktikan port-maraton6-remote.py.
        assertFalse(isFormBodyTooSlow(15_000, 0))
        assertTrue(isFormBodyTooSlow(15_001, 0))
        assertTrue(isFormBodyTooSlow(59_000, 1))
        assertFalse(isFormBodyTooSlow(18_662, 60_000))
        assertTrue(isFormBodyTooSlow(18_663, 60_000))
        // Plafon absolut: form 4 MiB tak lagi menahan worker 68 menit.
        assertFalse(isFormBodyTooSlow(180_000, 4L * 1024 * 1024))
        assertTrue(isFormBodyTooSlow(180_001, 4L * 1024 * 1024))
        assertTrue(isFormBodyTooSlow(4_096_000, 4L * 1024 * 1024))
        // Form maksimum pada 32 KiB/detik tetap selesai.
        assertFalse(isFormBodyTooSlow(128_000, 4L * 1024 * 1024))
        // Wiring: tak ada endpoint form yang mengizinkan multipart
        // (parseBody tanpa titik cek tenggat), dan loop urlencoded
        // readForm memakai tenggat form, bukan tenggat unggahan.
        val server = com.tasirin.httpdownloadmanager.SourceLocator.findSource(
            "src/main/java/com/tasirin/httpdownloadmanager/remote/HttpControlServer.kt"
        )!!.readText()
        assertFalse(server.contains("readForm(session)"))
        assertEquals(
            7,
            server.split("readForm(session, allowMultipart = false)").size - 1
        )
        val body = com.tasirin.httpdownloadmanager.SourceLocator.findSource(
            "src/main/java/com/tasirin/httpdownloadmanager/remote/HttpBody.kt"
        )!!.readText()
        assertTrue(body.contains("isFormBodyTooSlow(bodyElapsedMs(startedAt)"))
        // Bawaan allowMultipart adalah false (issue #2869).
        assertTrue(body.contains("allowMultipart: Boolean = false"))
    }

    @Test
    fun `timeout soket per-baca mengikuti sisa anggaran tenggat`() {
        // Issue #2868: vonis sesudah read() saja membiarkan klien
        // 1-byte-lalu-diam menahan worker sampai timeout soket
        // 60 detik. Anggaran bentuk baru setara rumus lama dan
        // timeout per-baca adalah sisa anggaran ter-clamp;
        // ekspektasi dibuktikan port Python 1:1.
        assertEquals(15_000L, formBodyBudgetMs(0))
        assertEquals(15_000L, formBodyBudgetMs(1))
        assertEquals(18_662L, formBodyBudgetMs(60_000))
        assertEquals(180_000L, formBodyBudgetMs(4L * 1024 * 1024))
        assertEquals(30_000L, bodyReadBudgetMs(0))
        assertEquals(88_593L, bodyReadBudgetMs(60_000))
        assertEquals(1, socketTimeoutForRemainingMs(-5))
        assertEquals(1, socketTimeoutForRemainingMs(0))
        assertEquals(15_000, socketTimeoutForRemainingMs(15_000))
        assertEquals(60_000, socketTimeoutForRemainingMs(180_000))

        // Pembungkus stream memasang soTimeout dari tenggat
        // terdaftar; tanpa tenggat body ia menegakkan anggaran
        // total fase header (issue #2988), dan menolak membaca
        // bila tenggat sudah lewat.
        val recorded = mutableListOf<Int>()
        val fakeSocket = object : java.net.Socket() {
            override fun setSoTimeout(timeout: Int) {
                recorded.add(timeout)
            }
        }
        val stream = DeadlineSocketInputStream(
            ByteArrayInputStream("HELLO".toByteArray()), fakeSocket
        )
        val buf = ByteArray(2)
        assertEquals(2, stream.read(buf, 0, 2))
        assertEquals(1, recorded.size)
        assertTrue(recorded[0] in 29_000..30_000)
        val deadline = BodyReadDeadline(System.nanoTime(), ::formBodyBudgetMs)
        withBodyReadDeadline(deadline) {
            assertEquals(2, stream.read(buf, 0, 2))
        }
        assertEquals(2, recorded.size)
        assertTrue(recorded[1] in 14_000..15_000)
        val expired = BodyReadDeadline(
            System.nanoTime() - 20_000_000_000L, ::formBodyBudgetMs
        )
        try {
            withBodyReadDeadline(expired) { stream.read(buf, 0, 1) }
            throw AssertionError("harusnya SocketTimeoutException")
        } catch (_: java.net.SocketTimeoutException) {
            // diharapkan: tenggat lewat sebelum byte dibaca
        }
        // Wiring server: stream klien dibungkus penjaga tenggat.
        val server = com.tasirin.httpdownloadmanager.SourceLocator.findSource(
            "src/main/java/com/tasirin/httpdownloadmanager/remote/HttpControlServer.kt"
        )!!.readText()
        assertTrue(server.contains("DeadlineSocketInputStream(inputStream, acceptSocket)"))
    }

    @Test
    fun `anggaran total fase header menggugurkan tetesan slow-loris`() {
        // Issue #2988: tenggat body hanya terdaftar saat loop
        // baca body berjalan, jadi tetesan byte header pra-auth
        // dan header keep-alive berikutnya sebelumnya me-reset
        // soTimeout 60 detik per bacaan tanpa batas total.
        // Ekspektasi dibuktikan port-2988-header-deadline.py.
        assertEquals(30_000L, headerReadRemainingMs(0))
        assertEquals(1L, headerReadRemainingMs(29_999))
        assertEquals(0L, headerReadRemainingMs(30_000))
        assertEquals(-60_000L, headerReadRemainingMs(90_000))

        val recorded = mutableListOf<Int>()
        val fakeSocket = object : java.net.Socket() {
            override fun setSoTimeout(timeout: Int) {
                recorded.add(timeout)
            }
        }
        var nowMs = 0L
        val stream = DeadlineSocketInputStream(
            ByteArrayInputStream("HELLOHELLO".toByteArray()),
            fakeSocket
        ) { nowMs * 1_000_000L }
        val buf = ByteArray(1)
        // Tetesan 1 byte tiap 10 detik: soTimeout menyusut
        // mengikuti sisa anggaran total, bukan reset per bacaan.
        assertEquals(1, stream.read(buf, 0, 1))
        nowMs = 10_000
        assertEquals(1, stream.read(buf, 0, 1))
        nowMs = 20_000
        assertEquals(1, stream.read(buf, 0, 1))
        nowMs = 29_999
        assertEquals(1, stream.read(buf, 0, 1))
        assertEquals(listOf(30_000, 20_000, 10_000, 1), recorded)
        nowMs = 30_000
        try {
            stream.read(buf, 0, 1)
            throw AssertionError("harusnya SocketTimeoutException")
        } catch (_: java.net.SocketTimeoutException) {
            // diharapkan: anggaran header habis sebelum byte dibaca
        }

        // Header utuh (serve masuk) + bacaan body bertenggat tak
        // mengonsumsi anggaran header: header keep-alive berikut
        // meng-arm segar walau unggahan berjalan lama.
        stream.markHeaderComplete()
        val deadline = BodyReadDeadline(System.nanoTime(), ::bodyReadBudgetMs)
        nowMs = 600_000
        withBodyReadDeadline(deadline) {
            assertEquals(1, stream.read(buf, 0, 1))
        }
        assertTrue(recorded.last() in 29_000..30_000)
        nowMs = 605_000
        assertEquals(1, stream.read(buf, 0, 1))
        assertEquals(30_000, recorded.last())
        nowMs = 635_000
        try {
            stream.read(buf, 0, 1)
            throw AssertionError("harusnya SocketTimeoutException")
        } catch (_: java.net.SocketTimeoutException) {
            // diharapkan
        }
        // Wiring: serve() menandai header utuh di thread worker.
        val server = com.tasirin.httpdownloadmanager.SourceLocator.findSource(
            "src/main/java/com/tasirin/httpdownloadmanager/remote/HttpControlServer.kt"
        )!!.readText()
        assertTrue(server.contains("markCurrentRequestHeaderComplete()"))
    }

    @Test
    fun `macet tulis respons divonis sesudah anggaran progres`() {
        // Issue #3032: ekspektasi dibuktikan port Python 1:1
        // (port-3032-write-stall.py).
        assertFalse(isWriteStalled(0L, 59_999_000_000L))
        assertFalse(isWriteStalled(0L, 60_000_000_000L))
        assertTrue(isWriteStalled(0L, 60_000_000_001L))
        assertFalse(isWriteStalled(10_000_000_000L, 70_000_000_000L))
        assertTrue(isWriteStalled(10_000_000_000L, 70_001_000_000L))

        // Pembungkus data mencatat progres tiap bacaan berbyte
        // dan mencabut pendaftaran watchdog saat ditutup.
        var nowNanos = 1_000_000_000L
        val stream = WriteProgressInputStream(
            ByteArrayInputStream("HELLO".toByteArray())
        ) { nowNanos }
        assertEquals(1_000_000_000L, stream.lastProgressNanos)
        val fakeSocket = object : java.net.Socket() {}
        val before = WriteStallWatchdog.registeredCount()
        WriteStallWatchdog.register(stream, fakeSocket)
        assertEquals(before + 1, WriteStallWatchdog.registeredCount())
        nowNanos = 30_000_000_000L
        assertEquals(2, stream.read(ByteArray(2), 0, 2))
        assertEquals(30_000_000_000L, stream.lastProgressNanos)
        // Bacaan EOF bukan progres: jangkar tak maju.
        nowNanos = 40_000_000_000L
        assertEquals(3, stream.read(ByteArray(8), 0, 8))
        assertEquals(40_000_000_000L, stream.lastProgressNanos)
        nowNanos = 50_000_000_000L
        assertEquals(-1, stream.read(ByteArray(8), 0, 8))
        assertEquals(40_000_000_000L, stream.lastProgressNanos)
        stream.close()
        assertEquals(before, WriteStallWatchdog.registeredCount())

        // Wiring: serve() membungkus setiap respons keluar.
        val server = com.tasirin.httpdownloadmanager.SourceLocator.findSource(
            "src/main/java/com/tasirin/httpdownloadmanager/remote/HttpControlServer.kt"
        )!!.readText()
        assertTrue(server.contains("guardResponseWriteStall(serveInternal(session))"))
    }

    @Test
    fun `body tak terbaca menutup koneksi agar keep-alive tak desync`() {
        // Issue #3057: ekspektasi dibuktikan port Python 1:1
        // (port-3057-unread-body-close.py).
        val cl = mapOf("content-length" to "5")
        assertTrue(shouldCloseForUnreadBody("GET", "/api/downloads", cl))
        assertTrue(shouldCloseForUnreadBody("GET", "/", cl))
        assertTrue(shouldCloseForUnreadBody("POST", "/api/salah-ketik", cl))
        assertTrue(shouldCloseForUnreadBody("PUT", "/api/action", cl))
        assertTrue(shouldCloseForUnreadBody("POST", "/api/logout", cl))
        assertTrue(
            shouldCloseForUnreadBody(
                "GET", "/api/fs", mapOf("transfer-encoding" to "chunked")
            )
        )
        assertTrue(
            shouldCloseForUnreadBody(
                "GET", "/api/fs", mapOf("content-length" to "abc")
            )
        )
        assertTrue(
            shouldCloseForUnreadBody(
                "GET", "/api/fs", mapOf("content-length" to "-1")
            )
        )
        // Tanpa body keep-alive utuh; POST pengonsumsi body
        // dihabiskan handlernya sendiri.
        assertFalse(shouldCloseForUnreadBody("GET", "/api/downloads", emptyMap()))
        assertFalse(
            shouldCloseForUnreadBody(
                "GET", "/", mapOf("content-length" to "0")
            )
        )
        for (route in listOf(
            "/api/login", "/api/share", "/api/share_revoke",
            "/api/share_revoke_id", "/api/add", "/api/upload",
            "/api/action", "/api/fs_action"
        )) {
            assertFalse(
                "route pengonsumsi body tak boleh ditutup paksa: $route",
                shouldCloseForUnreadBody("POST", route, cl)
            )
        }
        // Wiring: serveInternal menerapkan vonis ke semua cabang.
        val server = com.tasirin.httpdownloadmanager.SourceLocator.findSource(
            "src/main/java/com/tasirin/httpdownloadmanager/remote/HttpControlServer.kt"
        )!!.readText()
        assertTrue(server.contains("shouldCloseForUnreadBody("))
        assertTrue(server.contains("val response = serveDispatch(session)"))
    }

    @Test
    fun `chunked body detected case-insensitively`() {
        assertTrue(isChunkedBody(mapOf("transfer-encoding" to "chunked")))
        assertTrue(isChunkedBody(mapOf("Transfer-Encoding" to "Chunked")))
        assertTrue(isChunkedBody(mapOf("transfer-encoding" to "gzip, chunked")))
        assertFalse(isChunkedBody(mapOf("transfer-encoding" to "identity")))
        assertFalse(isChunkedBody(mapOf("content-length" to "100")))
        assertFalse(isChunkedBody(emptyMap()))
    }

    @Test
    fun `copyUploadBody menolak length di atas batas sebelum membaca`() {
        // Issue #1591: cabang length > 0 dulu menulis length byte apa
        // pun — batas 2 GB hanya ditegakkan cabang chunked/EOF dan
        // pemanggil. Kini helper sendiri yang menolak.
        val out = java.io.ByteArrayOutputStream()
        val s = FakeSession(mapOf("content-length" to "5"), "HELLO".toByteArray())
        try {
            copyUploadBody(s, 2L * 1024 * 1024 * 1024 + 1, out)
            throw AssertionError("harusnya BodyTooLargeException")
        } catch (_: BodyTooLargeException) {
            // diharapkan
        }
        assertEquals(0, out.size())
        assertEquals(5, s.input.available()) // tak satu byte pun dibaca
        // Perilaku normal kedua cabang tetap jalan.
        copyUploadBody(FakeSession(mapOf("content-length" to "5"), "HELLO".toByteArray()), 5, out)
        assertEquals("HELLO", out.toString(Charsets.UTF_8))
        val out2 = java.io.ByteArrayOutputStream()
        copyUploadBody(FakeSession(emptyMap(), "HE".toByteArray()), 0, out2)
        assertEquals("HE", out2.toString(Charsets.UTF_8))
    }

    @Test
    fun `drainBody menolak content-length negatif`() {
        // Issue #1590: CL -5 bukan "sudah terdrain" — byte body masih ada
        // di stream dan akan dibaca sebagai request berikutnya bila
        // koneksi dipakai ulang (NanoHTTPD tak menolak CL negatif lebih
        // dulu: getBodySize = Long.parseLong mentah).
        val body = "HELLO".toByteArray()
        val s = FakeSession(mapOf("content-length" to "-5"), body)
        assertFalse(drainBody(s))
        assertEquals(5, s.input.available()) // tak satu byte pun dikonsumsi
        // CL 0 tanpa chunked = tak ada body -> terdrain.
        assertTrue(drainBody(FakeSession(mapOf("content-length" to "0"), ByteArray(0))))
        // CL 5 + 5 byte -> terdrain; CL 5 + 2 byte lalu EOF -> gagal.
        assertTrue(drainBody(FakeSession(mapOf("content-length" to "5"), "HELLO".toByteArray())))
        assertFalse(drainBody(FakeSession(mapOf("content-length" to "5"), "HE".toByteArray())))
        // CL 5 + chunked = ambigu -> tutup koneksi.
        assertFalse(
            drainBody(
                FakeSession(
                    mapOf("content-length" to "5", "transfer-encoding" to "chunked"),
                    "HELLO".toByteArray()
                )
            )
        )
    }

    @Test
    fun `content-length plus chunked ditolak sebagai smuggling`() {
        // Issue #1583: kombinasi ambigu — drainBody menolaknya, readForm
        // harus menolak juga di kedua cabangnya (multipart + urlencoded).
        assertTrue(isSmugglingLength(100, mapOf("transfer-encoding" to "chunked")))
        assertTrue(isSmugglingLength(1, mapOf("Transfer-Encoding" to "gzip, chunked")))
        assertFalse(isSmugglingLength(100, emptyMap()))
        assertFalse(isSmugglingLength(100, mapOf("transfer-encoding" to "identity")))
        // Nol/negatif bukan ranah predikat ini (ditangani
        // isUnsafeMultipartLength di jalur multipart).
        assertFalse(isSmugglingLength(0, mapOf("transfer-encoding" to "chunked")))
        assertFalse(isSmugglingLength(-5, mapOf("transfer-encoding" to "chunked")))
    }

    @Test
    fun `panjang upload ambigu ditolak di pintu`() {
        // Issue #2467: ekspektasi dibuktikan port2467.py (port 1:1).
        assertTrue(isUnsafeUploadLength(100, mapOf("transfer-encoding" to "chunked")))
        assertTrue(isUnsafeUploadLength(-5, mapOf("transfer-encoding" to "chunked")))
        assertTrue(isUnsafeUploadLength(-5, emptyMap()))
        // Chunked murni tanpa CL tetap sah (single-shot), CL sah sah.
        assertFalse(isUnsafeUploadLength(0, mapOf("transfer-encoding" to "chunked")))
        assertFalse(isUnsafeUploadLength(100, emptyMap()))
        assertFalse(isUnsafeUploadLength(0, emptyMap()))
        // Wiring: gerbang hidup di handleUpload sebelum cabang chunk.
        val src = com.tasirin.httpdownloadmanager.SourceLocator.findSource(
            "src/main/java/com/tasirin/httpdownloadmanager/remote/HttpControlServer.kt"
        )!!.readText()
        val gate = src.indexOf("isUnsafeUploadLength(length, session.headers)")
        val chunk = src.indexOf("return handleUploadChunk(", gate)
        assertTrue(gate >= 0 && chunk > gate)
    }

    @Test
    fun `unsafe multipart ditolak sebelum parseBody`() {
        // Negatif = invalid; nol + chunked = tmp tanpa batas sampai EOF.
        assertTrue(isUnsafeMultipartLength(-5, emptyMap()))
        assertTrue(isUnsafeMultipartLength(0, mapOf("transfer-encoding" to "chunked")))
        // Nol non-chunked (form kosong) dan panjang valid tetap diproses.
        assertFalse(isUnsafeMultipartLength(0, emptyMap()))
        assertFalse(isUnsafeMultipartLength(0, mapOf("content-length" to "0")))
        assertFalse(isUnsafeMultipartLength(100, emptyMap()))
    }

    @Test
    fun `kunci query string diekstrak dan di-decode`() {
        // Nilai harapan dibuktikan port Python 1:1 (audit-dm-20261205/port-1743.py).
        assertEquals(emptySet<String>(), queryStringKeys(null))
        assertEquals(emptySet<String>(), queryStringKeys(""))
        assertEquals(setOf("pin", "nonce"), queryStringKeys("pin=1234&nonce=abc"))
        assertEquals(setOf("pin"), queryStringKeys("pin"))
        assertEquals(setOf("a", "b"), queryStringKeys("a=1&b=2&a=3"))
        // Kunci ter-encode tetap dikenali sebagai kunci aslinya.
        assertEquals(setOf("pin"), queryStringKeys("p%69n=x"))
        assertEquals(setOf("a b"), queryStringKeys("a+b=1"))
        assertEquals(setOf("x"), queryStringKeys("x=%zz"))
        assertEquals(setOf("next", "pin"), queryStringKeys("next=/files&pin="))
        assertEquals(emptySet<String>(), queryStringKeys("&&&"))
    }
}
