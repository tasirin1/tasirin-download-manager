package com.tasirin.httpdownloadmanager.data

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DownloadItemCodecTest {

    private fun fullItem() = DownloadItem(
        id = "abc-123",
        url = "https://example.com/video.mp4",
        fileName = "video.mp4",
        state = DownloadState.COMPLETED,
        bytesDownloaded = 1_024,
        totalBytes = 10_000,
        error = "jaringan putus",
        contentUri = "content://media/123",
        filePath = "/storage/emulated/0/Download/video.mp4",
        addedAt = 1_700_000_000_000,
        finishedAt = 1_700_000_100_000,
        nameIsCustom = true,
        autoResume = true,
        username = "user",
        password = "pass",
        headers = "X-Token: abc\nReferer: https://x/",
        destination = "downloads",
        folderPath = "/sdcard/Musik",
        speedLimitKbps = 250,
        priority = 1,
        checksum = "sha256:" + "a".repeat(64),
        checksumVerified = true,
        mirrors = listOf("https://mirror1/file", "https://mirror2/file"),
        monitor = true,
        etag = "\"abc123\"",
        segments = listOf(
            DownloadSegment(index = 0, start = 0, end = 4_999, downloaded = 1_024),
            DownloadSegment(index = 1, start = 5_000, end = 9_999, downloaded = 0)
        ),
        speedBps = 12_345,
        etaSeconds = 7,
        preferredHeight = 720,
        totalBytesEstimated = true,
        publishedToFallback = true,
        addedViaRemote = true
    )

    @Test
    fun `roundtrip - semua field utuh`() {
        val item = fullItem()
        val decoded = DownloadItemCodec.decode(
            DownloadItemCodec.encode(listOf(item)), coerceActiveToPaused = false
        )
        assertEquals(1, decoded.size)
        // speedBps/etaSeconds sengaja transient (tidak dipersist, dihitung ulang
        // saat download berjalan) — konsisten dengan perilaku lama.
        assertEquals(item.copy(speedBps = 0, etaSeconds = 0), decoded[0])
    }


    @Test
    fun `roundtrip - flag totalBytesEstimated utuh`() {
        val item = DownloadItem(
            id = "hls-1",
            url = "https://x/playlist.m3u8",
            fileName = "a.ts",
            state = DownloadState.DOWNLOADING,
            bytesDownloaded = 100,
            totalBytes = 5_000_000,
            totalBytesEstimated = true
        )
        val decoded = DownloadItemCodec.decode(
            DownloadItemCodec.encode(listOf(item)), coerceActiveToPaused = false
        )
        assertEquals(item.copy(speedBps = 0, etaSeconds = 0), decoded[0])
    }

    @Test
    fun `decode - tanpa flag totalBytesEstimated = false`() {
        val raw = "[{\"id\":\"1\",\"url\":\"https://a/x\",\"fileName\":\"x\",\"state\":\"PAUSED\",\"bytesDownloaded\":0,\"totalBytes\":0}]"
        val item = DownloadItemCodec.decode(raw, coerceActiveToPaused = false)[0]
        assertTrue(!item.totalBytesEstimated)
    }

    @Test
    fun `decode - tanpa flag publishedToFallback = false (kompatibel data lama)`() {
        val raw = "[{\"id\":\"1\",\"url\":\"https://a/x\",\"fileName\":\"x\",\"state\":\"PAUSED\",\"bytesDownloaded\":0,\"totalBytes\":0}]"
        val item = DownloadItemCodec.decode(raw, coerceActiveToPaused = false)[0]
        assertTrue(!item.publishedToFallback)
    }

    @Test
    fun `decode - tanpa flag addedViaRemote = false (kompatibel data lama)`() {
        val raw = "[{\"id\":\"1\",\"url\":\"https://a/x\",\"fileName\":\"x\",\"state\":\"PAUSED\",\"bytesDownloaded\":0,\"totalBytes\":0}]"
        val item = DownloadItemCodec.decode(raw, coerceActiveToPaused = false)[0]
        assertTrue(!item.addedViaRemote)
    }

    @Test
    fun `roundtrip - siklus jeda-jaringan utuh (issue 1613)`() {
        val item = DownloadItem(
            id = "net-1",
            url = "https://mati.example/f.bin",
            fileName = "f.bin",
            state = DownloadState.PAUSED,
            bytesDownloaded = 50_000,
            totalBytes = 10_000_000,
            autoResume = true,
            networkPauseCycles = 2,
            networkPauseBytes = 50_000
        )
        val decoded = DownloadItemCodec.decode(
            DownloadItemCodec.encode(listOf(item)), coerceActiveToPaused = false
        )
        assertEquals(item.copy(speedBps = 0, etaSeconds = 0), decoded[0])
    }

    @Test
    fun `decode - tanpa field siklus jeda-jaringan = 0 (kompatibel data lama)`() {
        val raw = "[{\"id\":\"1\",\"url\":\"https://a/x\",\"fileName\":\"x\",\"state\":\"PAUSED\",\"bytesDownloaded\":0,\"totalBytes\":0}]"
        val item = DownloadItemCodec.decode(raw, coerceActiveToPaused = false)[0]
        assertEquals(0, item.networkPauseCycles)
        assertEquals(0L, item.networkPauseBytes)
    }

    @Test
    fun `roundtrip - daftar kosong`() {
        assertEquals(
            emptyList<DownloadItem>(),
            DownloadItemCodec.decode(DownloadItemCodec.encode(emptyList()))
        )
    }

    @Test
    fun `decode - JSON korup menghasilkan daftar kosong`() {
        assertEquals(emptyList<DownloadItem>(), DownloadItemCodec.decode("bukan json"))
        assertEquals(emptyList<DownloadItem>(), DownloadItemCodec.decode(""))
    }

    @Test
    fun `decode - satu entry korup tidak menghapus daftar`() {
        val raw = """
            [{"id":"1","url":"https://a/x","fileName":"x","state":"BOGUS","bytesDownloaded":0,"totalBytes":0},
             {"id":"2","url":"https://a/y","fileName":"y","state":"COMPLETED","bytesDownloaded":10,"totalBytes":10}]
        """.trimIndent()
        val decoded = DownloadItemCodec.decode(raw)
        assertEquals(1, decoded.size) // entry korup dilewati, bukan seluruh daftar
        assertEquals("2", decoded[0].id)
    }

    @Test
    fun `decode - byte progres absurd di blob utama dinolkan`() {
        // Issue #1095: plafon #1058 (2^40) berlaku juga di parseItem,
        // bukan hanya overlayProgress — nilai raksasa dari blob korup
        // yang tetap lolos parse JSON tak boleh lolos ke item.
        val raw = """
            [{"id":"1","url":"https://a/x","fileName":"x","state":"PAUSED","bytesDownloaded":9223372036854775807,"totalBytes":9223372036854775807},
             {"id":"2","url":"https://a/y","fileName":"y","state":"PAUSED","bytesDownloaded":500,"totalBytes":1000}]
        """.trimIndent()
        val decoded = DownloadItemCodec.decode(raw)
        assertEquals(2, decoded.size)
        assertEquals(0L, decoded[0].bytesDownloaded)
        assertEquals(0L, decoded[0].totalBytes)
        // Nilai wajar di entri sebelahnya tidak ikut tersapu.
        assertEquals(500L, decoded[1].bytesDownloaded)
        assertEquals(1_000L, decoded[1].totalBytes)
    }

    @Test
    fun `decode - id duplikat hanya entri pertama yang dipertahankan`() {
        // Issue #942: duplikat dari blob korup/asing akan membeku di
        // engine (first-match per id) dan remove-nya yatim berkas.
        val raw = """
            [{"id":"1","url":"https://a/x","fileName":"x","state":"PAUSED","bytesDownloaded":5,"totalBytes":10},
             {"id":"1","url":"https://a/x2","fileName":"x2","state":"COMPLETED","bytesDownloaded":10,"totalBytes":10},
             {"id":"2","url":"https://a/y","fileName":"y","state":"COMPLETED","bytesDownloaded":10,"totalBytes":10}]
        """.trimIndent()
        val decoded = DownloadItemCodec.decode(raw)
        assertEquals(2, decoded.size)
        assertEquals("x", decoded[0].fileName)
        assertEquals(5L, decoded[0].bytesDownloaded)
        assertEquals("2", decoded[1].id)
    }

    @Test
    fun `decode - entry null di tengah tidak menghapus daftar`() {
        val raw = """
            [{"id":"1","url":"https://a/x","fileName":"x","state":"COMPLETED","bytesDownloaded":1,"totalBytes":1},
             null,
             {"id":"3","url":"https://a/z","fileName":"z","state":"COMPLETED","bytesDownloaded":3,"totalBytes":3}]
        """.trimIndent()
        val decoded = DownloadItemCodec.decode(raw)
        assertEquals(2, decoded.size)
        assertEquals("1", decoded[0].id)
        assertEquals("3", decoded[1].id)
    }

    @Test
    fun `decode - state aktif dikonversi ke PAUSED saat restart`() {
        val item = DownloadItem(
            id = "1", url = "https://a/x", fileName = "x",
            state = DownloadState.DOWNLOADING, bytesDownloaded = 5, totalBytes = 100
        )
        val decoded = DownloadItemCodec.decode(DownloadItemCodec.encode(listOf(item)))
        assertEquals(DownloadState.PAUSED, decoded[0].state)
    }

    @Test
    fun `decode - state aktif tetap dipertahankan bila tanpa koersi`() {
        val item = DownloadItem(
            id = "1", url = "https://a/x", fileName = "x",
            state = DownloadState.PENDING, bytesDownloaded = 0, totalBytes = 0
        )
        val decoded = DownloadItemCodec.decode(
            DownloadItemCodec.encode(listOf(item)), coerceActiveToPaused = false
        )
        assertEquals(DownloadState.PENDING, decoded[0].state)
    }

    @Test
    fun `decode - field opsional yang hilang memakai nilai default`() {
        val raw = """
            [{"id":"1","url":"https://a/x","fileName":"x",
              "state":"PAUSED","bytesDownloaded":0,"totalBytes":0}]
        """.trimIndent()
        val decoded = DownloadItemCodec.decode(raw)
        assertEquals(1, decoded.size)
        val it = decoded[0]
        assertEquals("", it.checksum)
        assertTrue(it.mirrors.isEmpty())
        assertTrue(it.segments.isEmpty())
        assertEquals(false, it.monitor)
        // addedAt yang hilang tak lagi 0 sejak issue #1391 — diuji
        // khusus di tes addedAt di bawah.
    }

    @Test
    fun `decode - addedAt hilang atau tak positif diganti waktu sekarang`() {
        // Issue #1391: default model adalah System.currentTimeMillis();
        // codec lama mengembalikan 0 sehingga item tampil berumur
        // sejak epoch.
        val before = System.currentTimeMillis()
        val missing = DownloadItemCodec.decode(
            """[{"id":"1","url":"https://a/x","fileName":"x","state":"PAUSED"}]"""
        )[0]
        val negative = DownloadItemCodec.decode(
            """[{"id":"1","url":"https://a/x","fileName":"x","state":"PAUSED","addedAt":-5}]"""
        )[0]
        val after = System.currentTimeMillis()
        assertTrue(missing.addedAt in before..after)
        assertTrue(negative.addedAt in before..after)
        // Nilai positif yang sah dipertahankan apa adanya.
        val kept = DownloadItemCodec.decode(
            """[{"id":"1","url":"https://a/x","fileName":"x","state":"PAUSED","addedAt":12345}]"""
        )[0]
        assertEquals(12345L, kept.addedAt)
    }

    @Test
    fun `decode - finishedAt speedLimitKbps retryCount negatif dijepit ke nol`() {
        // Issue #1752: blob korup/hand-edit bisa memuat negatif pada
        // tiga field ini; nilai sah (termasuk 0) dipertahankan.
        val neg = DownloadItemCodec.decode(
            """[{"id":"1","url":"https://a/x","fileName":"x","state":"PAUSED",""" +
                """"finishedAt":-99,"speedLimitKbps":-5,"retryCount":-2}]"""
        )[0]
        assertEquals(0L, neg.finishedAt)
        assertEquals(0, neg.speedLimitKbps)
        assertEquals(0, neg.retryCount)
        val kept = DownloadItemCodec.decode(
            """[{"id":"1","url":"https://a/x","fileName":"x","state":"PAUSED",""" +
                """"finishedAt":777,"speedLimitKbps":250,"retryCount":3}]"""
        )[0]
        assertEquals(777L, kept.finishedAt)
        assertEquals(250, kept.speedLimitKbps)
        assertEquals(3, kept.retryCount)
    }

    @Test
    fun `decode - networkPauseCycles dan networkPauseBytes negatif dijepit ke nol`() {
        // Issue #1774: dua field siklus jeda-jaringan luput dari
        // penjepitan #1752 — cycles negatif membuat ambang FAILED
        // terminal #1613 tak pernah tercapai (zombie), bytes negatif
        // merusak perbandingan progres siklus berikutnya.
        val neg = DownloadItemCodec.decode(
            """[{"id":"1","url":"https://a/x","fileName":"x","state":"PAUSED",""" +
                """"networkPauseCycles":-3,"networkPauseBytes":-12345}]"""
        )[0]
        assertEquals(0, neg.networkPauseCycles)
        assertEquals(0L, neg.networkPauseBytes)
        val kept = DownloadItemCodec.decode(
            """[{"id":"1","url":"https://a/x","fileName":"x","state":"PAUSED",""" +
                """"networkPauseCycles":4,"networkPauseBytes":987654}]"""
        )[0]
        assertEquals(4, kept.networkPauseCycles)
        assertEquals(987654L, kept.networkPauseBytes)
    }

    @Test
    fun `decode - sapuan mirror invalid dibatasi, mirror sah awal tetap terbaca`() {
        // #2373: mirror sah sesudah 10000 entri kosong tak disapu.
        val kosong = List(10_000) { "\"\"" }.joinToString(",")
        val raw = "[{\"id\":\"1\",\"url\":\"https://a/x\",\"fileName\":\"x\"," +
            "\"state\":\"PAUSED\",\"mirrors\":[$kosong,\"https://m/x\"]}]"
        assertEquals(emptyList<String>(),
            DownloadItemCodec.decode(raw)[0].mirrors)
        val raw2 = "[{\"id\":\"1\",\"url\":\"https://a/x\",\"fileName\":\"x\"," +
            "\"state\":\"PAUSED\",\"mirrors\":[\"\",\"https://m/x\"]}]"
        assertEquals(listOf("https://m/x"),
            DownloadItemCodec.decode(raw2)[0].mirrors)
    }

    private fun decodeSegments(segmentsJson: String): List<DownloadSegment> {
        val raw = """[{"id":"1","url":"https://a/x","fileName":"x","state":"PAUSED",""" +
            """"bytesDownloaded":0,"totalBytes":200,"segments":$segmentsJson}]"""
        return DownloadItemCodec.decode(raw)[0].segments
    }

    @Test
    fun `countDropped - entri korup dan duplikat dihitung, entri sehat nol`() {
        // Issue #1673: penjaga degradasi sebagian — satu entri korup
        // (tanpa url) + satu id duplikat dari tiga entri = 2 hilang.
        val arr = org.json.JSONArray(
            """[{"id":"1","url":"https://a/x","fileName":"x","state":"PAUSED"},""" +
                """{"id":"2","fileName":"y","state":"PAUSED"},""" +
                """{"id":"1","url":"https://a/z","fileName":"z","state":"PAUSED"}]"""
        )
        assertEquals(2, DownloadItemCodec.countDropped(arr))
        val sehat = org.json.JSONArray(
            """[{"id":"1","url":"https://a/x","fileName":"x","state":"PAUSED"}]"""
        )
        assertEquals(0, DownloadItemCodec.countDropped(sehat))
        assertEquals(0, DownloadItemCodec.countDropped(org.json.JSONArray("[]")))
    }

    @Test
    fun `decode - jumlah item dan sapuan berplafon, pemangkasan bukan degradasi (issue 2594)`() {
        // Ekspektasi dibuktikan port Python 1:1
        // (audit-dm-20261225-2/port_2594_decode_cap.py).
        fun entry(id: Int) =
            """{"id":"$id","url":"https://a/$id","fileName":"f$id","state":"PAUSED"}"""
        val big = org.json.JSONArray(
            (0 until 5000).joinToString(",", "[", "]") { entry(it) }
        )
        assertEquals(
            DownloadItemCodec.MAX_DECODED_ITEMS,
            DownloadItemCodec.decode(big).size
        )
        // Di atas plafon = pemangkasan sengaja, bukan dropped:
        // degradasi akan memblokir save yang menyusutkan blob.
        assertEquals(0, DownloadItemCodec.countDropped(big))
        // Sapu berhenti di MAX_SCANNED_ITEMS entri korup.
        val wall = org.json.JSONArray(
            (0 until DownloadItemCodec.MAX_SCANNED_ITEMS)
                .joinToString(",", "[", ",") { """{"id":"$it","state":"PAUSED"}""" } +
                entry(99999) + "]"
        )
        assertTrue(DownloadItemCodec.decode(wall).isEmpty())
        assertEquals(
            DownloadItemCodec.MAX_SCANNED_ITEMS,
            DownloadItemCodec.countDropped(wall)
        )
    }

    @Test
    fun `decode - rencana segmen partisi persis dipertahankan dan diurutkan`() {
        // Urutan blob terbalik pun diterima: validasi menilai himpunan,
        // hasil dikembalikan terurut menurut indeks.
        val segs = decodeSegments(
            """[{"index":1,"start":100,"end":199,"downloaded":5},""" +
                """{"index":0,"start":0,"end":99,"downloaded":40}]"""
        )
        assertEquals(2, segs.size)
        assertEquals(0, segs[0].index)
        assertEquals(40L, segs[0].downloaded)
        assertEquals(1, segs[1].index)
    }

    @Test
    fun `decode - entri segmen bertipe salah dilewati per entri`() {
        // Issue #1057: satu entri sampah (bukan objek / index teks) tak
        // boleh membuang rencana yang utuh di sebelahnya.
        val segs = decodeSegments(
            """[{"index":0,"start":0,"end":99,"downloaded":40},123,""" +
                """{"index":1,"start":100,"end":199,"downloaded":5}]"""
        )
        assertEquals(2, segs.size)
        val onlyJunk = decodeSegments("""[123]""")
        assertTrue(onlyJunk.isEmpty())
        val textIndex = decodeSegments(
            """[{"index":"nol","start":0,"end":99,"downloaded":0}]"""
        )
        assertTrue(textIndex.isEmpty())
    }

    @Test
    fun `decode - pesan error raksasa dipangkas ke plafon saat load`() {
        // Issue #1675: error 2000 char dari blob lama tak boleh
        // ter-encode ulang utuh selamanya.
        val longError = "x".repeat(2000)
        val item = DownloadItemCodec.decode(
            """[{"id":"1","url":"https://a/x","fileName":"x","state":"FAILED","error":"$longError"}]"""
        )[0]
        assertEquals(DownloadItemCodec.MAX_ERROR_CHARS, item.error?.length)
        val reencoded = DownloadItemCodec.decode(DownloadItemCodec.encode(listOf(item)))[0]
        assertEquals(DownloadItemCodec.MAX_ERROR_CHARS, reencoded.error?.length)
    }

    @Test
    fun `decode - error disanitasi dari kontrol dan bidi (issue 2709)`() {
        assertEquals(
            "gagal abc def",
            DownloadItemCodec.decodedError("gagal\u202Eabc\ndef")
        )
        assertEquals(null, DownloadItemCodec.decodedError("\u2060\u0001"))
        // Variation selector + pemformat lain (issue #2738).
        assertEquals(
            "gagal abc def",
            DownloadItemCodec.decodedError("gagal\uFE0Fabc\u202Fdef")
        )
        assertEquals("biasa", DownloadItemCodec.decodedError("biasa"))
        assertEquals(null, DownloadItemCodec.decodedError(""))
        // Issue #2769: sapuan berhenti di plafon — hasil sama
        // dengan sapu penuh untuk error raksasa, termasuk yang
        // 500 char pertamanya spasi/kontrol semua.
        assertEquals(
            "x".repeat(DownloadItemCodec.MAX_ERROR_CHARS),
            DownloadItemCodec.decodedError("x".repeat(100_000))
        )
        assertEquals(null, DownloadItemCodec.decodedError(" ".repeat(600) + "abc"))
        assertEquals(
            "a".repeat(499),
            DownloadItemCodec.decodedError("a".repeat(499) + "\n" + "b".repeat(100))
        )
    }

    @Test
    fun `decode - entri url header postBody raksasa dilewati, mirror raksasa dibuang (issue 2169)`() {
        // "https://example.com/" = 20 char, jadi 2029 'a' = 2049 char.
        val longUrl = "https://example.com/" + "a".repeat(2029)
        assertEquals(DownloadItemCodec.MAX_ADD_URL_CHARS + 1, longUrl.length)
        assertTrue(
            DownloadItemCodec.decode(
                """[{"id":"1","url":"$longUrl","fileName":"x","state":"PAUSED"}]"""
            ).isEmpty()
        )
        val longBody = "x".repeat(DownloadItemCodec.MAX_ADD_POST_BODY_CHARS + 1)
        assertTrue(
            DownloadItemCodec.decode(
                """[{"id":"1","url":"https://a/x","fileName":"x","state":"PAUSED","postBody":"$longBody"}]"""
            ).isEmpty()
        )
        val longHeaders = "x".repeat(DownloadItemCodec.MAX_ADD_HEADERS_CHARS + 1)
        assertTrue(
            DownloadItemCodec.decode(
                """[{"id":"1","url":"https://a/x","fileName":"x","state":"PAUSED","headers":"$longHeaders"}]"""
            ).isEmpty()
        )
        // Issue #2202: checksum raksasa ikut dilewati utuh; tepat di
        // plafon (512) tetap lolos beserta nilainya.
        val longChecksum = "x".repeat(DownloadItemCodec.MAX_ADD_CHECKSUM_CHARS + 1)
        assertTrue(
            DownloadItemCodec.decode(
                """[{"id":"1","url":"https://a/x","fileName":"x","state":"PAUSED","checksum":"$longChecksum"}]"""
            ).isEmpty()
        )
        val edgeChecksum = "x".repeat(DownloadItemCodec.MAX_ADD_CHECKSUM_CHARS)
        val edgeKept = DownloadItemCodec.decode(
            """[{"id":"1","url":"https://a/x","fileName":"x","state":"PAUSED","checksum":"$edgeChecksum"}]"""
        )
        assertEquals(1, edgeKept.size)
        assertEquals(edgeChecksum, edgeKept[0].checksum)
        // Mirror raksasa dibuang per entri, itemnya tetap terbaca.
        val kept = DownloadItemCodec.decode(
            """[{"id":"1","url":"https://a/x","fileName":"x","state":"PAUSED","mirrors":["$longUrl","https://mirror.ok/x"]}]"""
        )
        assertEquals(1, kept.size)
        assertEquals(listOf("https://mirror.ok/x"), kept[0].mirrors)
        // Tepat di plafon tetap lolos.
        val edgeUrl = "https://example.com/" + "a".repeat(2028)
        assertEquals(DownloadItemCodec.MAX_ADD_URL_CHARS, edgeUrl.length)
        val edge = DownloadItemCodec.decode(
            """[{"id":"1","url":"$edgeUrl","fileName":"x","state":"PAUSED"}]"""
        )
        assertEquals(1, edge.size)
    }

    @Test
    fun `decode - jumlah mirror dicap, 16 pertama dipertahankan (issue 2233)`() {
        // 20 mirror sah dari blob hand-edit: hanya 16 pertama yang
        // terbaca, sisanya dibuang — itemnya tetap terbaca utuh.
        val mirrors = (1..20).joinToString(",") { "\"https://m$it.example/x\"" }
        val decoded = DownloadItemCodec.decode(
            """[{"id":"1","url":"https://a/x","fileName":"x","state":"PAUSED","mirrors":[$mirrors]}]"""
        )
        assertEquals(1, decoded.size)
        assertEquals(DownloadItemCodec.MAX_MIRRORS_PER_ITEM, decoded[0].mirrors.size)
        assertEquals(
            (1..DownloadItemCodec.MAX_MIRRORS_PER_ITEM).map { "https://m$it.example/x" },
            decoded[0].mirrors
        )
        // Tepat di plafon tetap utuh.
        val edgeMirrors = (1..DownloadItemCodec.MAX_MIRRORS_PER_ITEM)
            .joinToString(",") { "\"https://m$it.example/x\"" }
        val edge = DownloadItemCodec.decode(
            """[{"id":"1","url":"https://a/x","fileName":"x","state":"PAUSED","mirrors":[$edgeMirrors]}]"""
        )
        assertEquals(1, edge.size)
        assertEquals(DownloadItemCodec.MAX_MIRRORS_PER_ITEM, edge[0].mirrors.size)
    }

    @Test
    fun `decode - username password raksasa dibuang, tepat plafon dipertahankan (issue 2235)`() {
        // Kredensial terpotong tak pernah mengautentikasi — dibuang
        // (dianggap tak ada kredensial), bukan dipangkas (pola #2203).
        val longAuth = "x".repeat(DownloadItemCodec.MAX_ADD_AUTH_CHARS + 1)
        val dropped = DownloadItemCodec.decode(
            """[{"id":"1","url":"https://a/x","fileName":"x","state":"PAUSED","username":"$longAuth","password":"$longAuth"}]"""
        )
        assertEquals(1, dropped.size)
        assertEquals("", dropped[0].username)
        assertEquals("", dropped[0].password)
        val edgeAuth = "x".repeat(DownloadItemCodec.MAX_ADD_AUTH_CHARS)
        val kept = DownloadItemCodec.decode(
            """[{"id":"1","url":"https://a/x","fileName":"x","state":"PAUSED","username":"$edgeAuth","password":"$edgeAuth"}]"""
        )
        assertEquals(1, kept.size)
        assertEquals(edgeAuth, kept[0].username)
        assertEquals(edgeAuth, kept[0].password)
    }

    @Test
    fun `decode - ciphertext field terenkripsi tepat plafon tersimpan lolos (issue 2468)`() {
        // Nilai tersimpan adalah ciphertext Crypto ("v1:" + Base64),
        // bukan plaintext: plafon decode harus menampung hasil
        // enkripsi plaintext maksimum yang sah, bukan plafon
        // admission plaintext itu sendiri.
        fun blob(field: String, value: String) =
            """[{"id":"1","url":"https://a/x","fileName":"x","state":"PAUSED","$field":"$value"}]"""
        val headersCipher = "v1:" + "x".repeat(
            DownloadItemCodec.maxStoredEncryptedChars(DownloadItemCodec.MAX_ADD_HEADERS_CHARS) - 3
        )
        assertEquals(1, DownloadItemCodec.decode(blob("headers", headersCipher)).size)
        assertTrue(DownloadItemCodec.decode(blob("headers", headersCipher + "x")).isEmpty())
        val bodyCipher = "v1:" + "x".repeat(
            DownloadItemCodec.maxStoredEncryptedChars(DownloadItemCodec.MAX_ADD_POST_BODY_CHARS) - 3
        )
        assertEquals(1, DownloadItemCodec.decode(blob("postBody", bodyCipher)).size)
        assertTrue(DownloadItemCodec.decode(blob("postBody", bodyCipher + "x")).isEmpty())
        // Fallback plain: menampung plaintext tepat plafon + prefix.
        val plainEdge = "plain:" + "x".repeat(DownloadItemCodec.MAX_ADD_HEADERS_CHARS)
        assertEquals(1, DownloadItemCodec.decode(blob("headers", plainEdge)).size)
        assertTrue(DownloadItemCodec.decode(blob("headers", plainEdge + "x")).isEmpty())
        // Auth terenkripsi tepat plafon tersimpan dipertahankan utuh,
        // lewat plafon dibuang seperti sebelumnya.
        val authCipher = "v1:" + "x".repeat(
            DownloadItemCodec.maxStoredEncryptedChars(DownloadItemCodec.MAX_ADD_AUTH_CHARS) - 3
        )
        val kept = DownloadItemCodec.decode(blob("username", authCipher))
        assertEquals(authCipher, kept[0].username)
        val dropped = DownloadItemCodec.decode(blob("username", authCipher + "x"))
        assertEquals("", dropped[0].username)
    }

    @Test
    fun `decode - etag raksasa dibuang, etag wajar dipertahankan (issue 2203)`() {
        // ETag dipangkas akan jadi validator yang tak pernah cocok —
        // jadi dibuang (dianggap tak ada ETag), bukan dipangkas.
        val longEtag = "x".repeat(DownloadItemCodec.MAX_ETAG_CHARS + 1)
        val dropped = DownloadItemCodec.decode(
            """[{"id":"1","url":"https://a/x","fileName":"x","state":"PAUSED","etag":"$longEtag"}]"""
        )
        assertEquals(1, dropped.size)
        assertEquals("", dropped[0].etag)
        val edgeEtag = "x".repeat(DownloadItemCodec.MAX_ETAG_CHARS)
        val kept = DownloadItemCodec.decode(
            """[{"id":"1","url":"https://a/x","fileName":"x","state":"PAUSED","etag":"$edgeEtag"}]"""
        )
        assertEquals(1, kept.size)
        assertEquals(edgeEtag, kept[0].etag)
        val quoted = DownloadItemCodec.decode(
            """[{"id":"1","url":"https://a/x","fileName":"x","state":"PAUSED","etag":"\"abc\""}]"""
        )
        assertEquals("\"abc\"", quoted[0].etag)
    }

    @Test
    fun `decode - field string lain dicap dan method asing dinormalkan`() {
        // Issue #2299.
        val longName = "x".repeat(600)
        val longPath = "y".repeat(DownloadItemCodec.MAX_PATH_CHARS + 1)
        val item = DownloadItemCodec.decode(
            """[{"id":"1","url":"https://a/x","fileName":"$longName","state":"PAUSED",""" +
                """"contentUri":"$longPath","filePath":"$longPath","destination":"$longPath",""" +
                """"folderPath":"$longPath","method":"DELETE","replacesItemId":"$longPath"}]"""
        )[0]
        assertEquals(255, item.fileName.length) // plafon byte filesystem #2643
        assertEquals(null, item.contentUri)
        assertEquals(null, item.filePath)
        assertEquals("", item.destination)
        assertEquals("", item.folderPath)
        assertEquals("GET", item.method)
        assertEquals("", item.replacesItemId)
        val longId = "z".repeat(DownloadItemCodec.MAX_ID_CHARS + 1)
        assertTrue(
            DownloadItemCodec.decode(
                """[{"id":"$longId","url":"https://a/x","fileName":"x","state":"PAUSED"}]"""
            ).isEmpty()
        )
    }

    @Test
    fun `decode - nama kosong dan method huruf kecil dinormalkan (issue 2478)`() {
        val item = DownloadItemCodec.decode(
            """[{"id":"1","url":"https://a/x","fileName":"","state":"PAUSED","method":"post"}]"""
        )[0]
        assertEquals("unknown", item.fileName)
        assertEquals("POST", item.method)
        // Path gabungan tujuan+nama di atas 4096 tetap terbaca.
        val longPath = "y".repeat(5000)
        val kept = DownloadItemCodec.decode(
            """[{"id":"1","url":"https://a/x","fileName":"x","state":"COMPLETED","filePath":"$longPath"}]"""
        )[0]
        assertEquals(longPath, kept.filePath)
    }

    @Test
    fun `decode - nama bidi kontrol dinetralkan dan lencana palsu dibuang (issue 2597)`() {
        // Ekspektasi dibuktikan port Python 1:1
        // (audit-dm-20261225-2/port_2597_decode_name_verified.py).
        assertEquals("video.mp4", DownloadItemCodec.decodedFileName("video.mp4"))
        assertEquals(
            "film.mp4_apk",
            DownloadItemCodec.decodedFileName("film.mp4\u202Eapk")
        )
        assertEquals(
            "baris_baru.mp4",
            DownloadItemCodec.decodedFileName("baris\nbaru.mp4")
        )
        assertEquals("unknown", DownloadItemCodec.decodedFileName(".."))
        assertEquals("_CON.mp4", DownloadItemCodec.decodedFileName("CON.mp4"))
        // Nama sah sesudah sufiks unik s.d. 255 byte tidak
        // dipangkas 200; lewat plafon byte dipangkas basisnya
        // dengan ekstensi utuh (issue #2643). Ekspektasi
        // dibuktikan port Python 1:1
        // (audit-dm-20261225-3/port-2643.py).
        val longName = "x".repeat(251) + ".mp4"
        assertEquals(longName, DownloadItemCodec.decodedFileName(longName))
        assertEquals(
            longName,
            DownloadItemCodec.decodedFileName("x".repeat(300) + ".mp4")
        )
        assertTrue(
            DownloadItemCodec.decodedFileName("\u6f22".repeat(512))
                .toByteArray(Charsets.UTF_8).size <= 255
        )
        // Issue #2838: basis emoji terpotong habis tak menjadi
        // nama hanya-ekstensi tersembunyi. Port Python 1:1.
        assertEquals(
            "_." + "a".repeat(253),
            DownloadItemCodec.decodedFileName(
                "\uD83D\uDE00." + "a".repeat(253)
            )
        )
        // Pemformat tak terlihat tambahan ikut dinetralkan.
        assertEquals(
            "a_b_c_d_e_f.mp4",
            DownloadItemCodec.decodedFileName(
                "a\u061Cb\u200Bc\uFEFFd\u2028e\u2029f.mp4"
            )
        )
        // Variation selector (termasuk suplementer) + U+180E/
        // U+202F/U+205F (issue #2738).
        assertEquals(
            "a_b_c_d_e_f.mp4",
            DownloadItemCodec.decodedFileName(
                "a\uFE0Fb\uDB40\uDD00c\u180Ed\u202Fe\u205Ff.mp4"
            )
        )
        val hash = "a".repeat(64)
        assertTrue(
            DownloadItemCodec.decodedChecksumVerified(
                true, DownloadState.COMPLETED, "sha256: $hash"
            )
        )
        assertFalse(
            DownloadItemCodec.decodedChecksumVerified(
                true, DownloadState.COMPLETED, ""
            )
        )
        assertFalse(
            DownloadItemCodec.decodedChecksumVerified(
                true, DownloadState.COMPLETED, "md5:" + "b".repeat(32)
            )
        )
        assertFalse(
            DownloadItemCodec.decodedChecksumVerified(
                true, DownloadState.PAUSED, hash
            )
        )
        // Lewat decode utuh: flag palsu di blob tak jadi lencana.
        val item = DownloadItemCodec.decode(
            """[{"id":"1","url":"https://a/x","fileName":"x","state":"COMPLETED","checksumVerified":true}]"""
        )[0]
        assertFalse(item.checksumVerified)
    }

    @Test
    fun `overlayProgress - item terminal tak disentuh dan total boleh menyusut (issue 2478)`() {
        val done = listOf(
            DownloadItem(
                id = "a", url = "https://a/x", fileName = "a",
                state = DownloadState.COMPLETED,
                bytesDownloaded = 100, totalBytes = 100
            )
        )
        val outDone = DownloadItemCodec.overlayProgress(
            done, """{"a":{"b":500,"t":500}}"""
        )
        assertEquals(100L, outDone[0].bytesDownloaded)
        assertEquals(100L, outDone[0].totalBytes)
        val paused = listOf(
            DownloadItem(
                id = "a", url = "https://a/x", fileName = "a",
                state = DownloadState.PAUSED,
                bytesDownloaded = 110, totalBytes = 200
            )
        )
        val outPaused = DownloadItemCodec.overlayProgress(
            paused, """{"a":{"b":180,"t":150}}"""
        )
        assertEquals(150L, outPaused[0].totalBytes)
        assertEquals(150L, outPaused[0].bytesDownloaded)
        // Bytes item di atas total tak dimundurkan overlay.
        val over = listOf(
            DownloadItem(
                id = "a", url = "https://a/x", fileName = "a",
                state = DownloadState.PAUSED,
                bytesDownloaded = 210, totalBytes = 200
            )
        )
        val outOver = DownloadItemCodec.overlayProgress(
            over, """{"a":{"b":180,"t":200}}"""
        )
        assertEquals(210L, outOver[0].bytesDownloaded)
    }

    @Test
    fun `decode - rencana segmen wajib menutup total, underrun dan overrun dibuang`() {
        // Issue #1674: total 200 — rencana yang berhenti di 99 (underrun)
        // atau melampaui 199 (overrun) bukan partisi [0,total) dan dibuang
        // seluruhnya; resume membuat rencana baru, bukan pra-alokasi
        // .part raksasa lalu gagal Range.
        val underrun = decodeSegments(
            """[{"index":0,"start":0,"end":99,"downloaded":0}]"""
        )
        assertTrue(underrun.isEmpty())
        val overrun = decodeSegments(
            """[{"index":0,"start":0,"end":99,"downloaded":0},""" +
                """{"index":1,"start":100,"end":299,"downloaded":0}]"""
        )
        assertTrue(overrun.isEmpty())
        // Segmen terakhir terbuka (end raksasa warisan #748) diterima —
        // sejajar gerbang engine isSegmentPartitionValid (#1608).
        val openEnded = decodeSegments(
            """[{"index":0,"start":0,"end":99,"downloaded":0},""" +
                """{"index":1,"start":100,"end":9223372036854775807,"downloaded":0}]"""
        )
        assertEquals(2, openEnded.size)
    }

    @Test
    fun `decode - indeks segmen duplikat membuang seluruh rencana`() {
        // Issue #1042: dua entri index 0 = dua coroutine menulis
        // .part.0 yang sama saat resume.
        val segs = decodeSegments(
            """[{"index":0,"start":0,"end":99,"downloaded":0},""" +
                """{"index":0,"start":0,"end":99,"downloaded":0}]"""
        )
        assertTrue(segs.isEmpty())
    }

    @Test
    fun `decode - indeks segmen hilang membuang seluruh rencana`() {
        val segs = decodeSegments(
            """[{"index":1,"start":100,"end":199,"downloaded":0},""" +
                """{"index":2,"start":200,"end":299,"downloaded":0}]"""
        )
        assertTrue(segs.isEmpty())
    }

    @Test
    fun `decode - rentang segmen tumpang tindih atau bercelah dibuang`() {
        val overlap = decodeSegments(
            """[{"index":0,"start":0,"end":99,"downloaded":0},""" +
                """{"index":1,"start":50,"end":199,"downloaded":0}]"""
        )
        assertTrue(overlap.isEmpty())
        val gap = decodeSegments(
            """[{"index":0,"start":0,"end":99,"downloaded":0},""" +
                """{"index":1,"start":150,"end":199,"downloaded":0}]"""
        )
        assertTrue(gap.isEmpty())
    }

    @Test
    fun `encodeProgress - hanya menyimpan item aktif atau berprogres`() {
        val items = listOf(
            DownloadItem(id = "a", url = "https://a/x", fileName = "a", state = DownloadState.DOWNLOADING, bytesDownloaded = 10, totalBytes = 100),
            DownloadItem(id = "b", url = "https://a/y", fileName = "b", state = DownloadState.PAUSED, bytesDownloaded = 0, totalBytes = 100),
            DownloadItem(id = "c", url = "https://a/z", fileName = "c", state = DownloadState.COMPLETED, bytesDownloaded = 100, totalBytes = 100)
        )
        val o = JSONObject(DownloadItemCodec.encodeProgress(items))
        assertTrue(o.has("a"))
        assertTrue(!o.has("b"))
        assertTrue(!o.has("c"))
    }

    @Test
    fun `encodeProgress - generasi blob terbaca kembali (issue 3051)`() {
        val item = DownloadItem(
            id = "a", url = "https://a/x", fileName = "a",
            state = DownloadState.DOWNLOADING,
            bytesDownloaded = 10, totalBytes = 100
        )
        val raw = DownloadItemCodec.encodeProgress(listOf(item), "gen-1")
        assertEquals("gen-1", DownloadItemCodec.progressGenerationOf(raw))
        // Blob warisan tanpa generasi dan blob rusak: null.
        assertEquals(
            null,
            DownloadItemCodec.progressGenerationOf(
                DownloadItemCodec.encodeProgress(listOf(item))
            )
        )
        assertEquals(null, DownloadItemCodec.progressGenerationOf("rusak"))
        assertEquals(null, DownloadItemCodec.progressGenerationOf(null))
        // Kunci generasi tak mengganggu overlay progres item.
        val out = DownloadItemCodec.overlayProgress(
            listOf(item.copy(bytesDownloaded = 0)), raw
        )
        assertEquals(10L, out[0].bytesDownloaded)
    }

    @Test
    fun `encodeProgress - segmen ikut tersimpan menurut index`() {
        val item = DownloadItem(
            id = "a", url = "https://a/x", fileName = "a", state = DownloadState.DOWNLOADING,
            bytesDownloaded = 140, totalBytes = 200,
            segments = listOf(
                DownloadSegment(0, 0, 99, 40),
                DownloadSegment(1, 100, 199, 100)
            )
        )
        val o = JSONObject(DownloadItemCodec.encodeProgress(listOf(item)))
        val segArr = o.getJSONObject("a").getJSONArray("s")
        assertEquals(40L, segArr.getLong(0))
        assertEquals(100L, segArr.getLong(1))
    }

    @Test
    fun `encodeProgress - indeks segmen di luar rentang dibuang (issue 2559)`() {
        val item = DownloadItem(
            id = "a", url = "https://a/x", fileName = "a",
            state = DownloadState.DOWNLOADING,
            bytesDownloaded = 40, totalBytes = 200,
            segments = listOf(
                DownloadSegment(-1, 0, 99, 999),
                DownloadSegment(0, 0, 99, 40),
                DownloadSegment(Int.MAX_VALUE, 100, 199, 999)
            )
        )
        val o = JSONObject(DownloadItemCodec.encodeProgress(listOf(item)))
        val segArr = o.getJSONObject("a").getJSONArray("s")
        assertEquals(1, segArr.length())
        assertEquals(40L, segArr.getLong(0))
    }

    @Test
    fun `overlayProgress - segmen diterapkan monoton dan dijepit panjang segmen`() {
        val items = listOf(
            DownloadItem(
                id = "a", url = "https://a/x", fileName = "a", state = DownloadState.PAUSED,
                bytesDownloaded = 110, totalBytes = 200,
                segments = listOf(
                    DownloadSegment(0, 0, 99, 10),
                    DownloadSegment(1, 100, 199, 100)
                )
            )
        )
        // s[0]=80 menaikkan 10 -> 80; s[1]=500 dijepit ke panjang segmen (100).
        val raw = "{\"a\":{\"b\":180,\"t\":200,\"s\":[80,500]}}"
        val out = DownloadItemCodec.overlayProgress(items, raw)
        assertEquals(80L, out[0].segments[0].downloaded)
        assertEquals(100L, out[0].segments[1].downloaded)
        // Nilai segmen lebih kecil diabaikan (tidak mundur).
        val raw2 = "{\"a\":{\"b\":180,\"t\":200,\"s\":[5,90]}}"
        val out2 = DownloadItemCodec.overlayProgress(items, raw2)
        assertEquals(10L, out2[0].segments[0].downloaded)
        assertEquals(100L, out2[0].segments[1].downloaded)
    }

    @Test
    fun `overlayProgress - nilai progres tak layak fisik diabaikan`() {
        // Issue #1058: blob korup b=Long.MAX_VALUE dengan total tak
        // diketahui (t=0) dulu lolos utuh ke daftar + encode ulang.
        val items = listOf(
            DownloadItem(
                id = "a", url = "https://a/x", fileName = "a", state = DownloadState.PAUSED,
                bytesDownloaded = 110, totalBytes = 0
            )
        )
        val raw = """{"a":{"b":${Long.MAX_VALUE},"t":0}}"""
        val out = DownloadItemCodec.overlayProgress(items, raw)
        assertEquals(110L, out[0].bytesDownloaded)
        assertEquals(0L, out[0].totalBytes)
        // Nilai besar yang masih layak (di bawah plafon) tetap diterapkan.
        val raw2 = """{"a":{"b":5000,"t":0}}"""
        val out2 = DownloadItemCodec.overlayProgress(items, raw2)
        assertEquals(5000L, out2[0].bytesDownloaded)
    }

    @Test
    fun `overlayProgress - segmen ber-end Long MAX tidak meluap cap`() {
        // Issue #789: cap end-start+1 polos membungkus ke Long.MIN_VALUE
        // untuk end ekstrem sehingga progres segmen tak pernah diterapkan.
        // Cap jenuh (seperti parseSegments #748) membuat s=500 diterapkan.
        // Ekspektasi dibuktikan port Python 1:1 sebelum ditulis.
        val items = listOf(
            DownloadItem(
                id = "a", url = "https://a/x", fileName = "a", state = DownloadState.PAUSED,
                bytesDownloaded = 10, totalBytes = 200,
                segments = listOf(DownloadSegment(0, 0, Long.MAX_VALUE, 10))
            )
        )
        val raw = "{\"a\":{\"b\":10,\"t\":200,\"s\":[500]}}"
        val out = DownloadItemCodec.overlayProgress(items, raw)
        assertEquals(500L, out[0].segments[0].downloaded)
    }

    @Test
    fun `overlayProgress - format lama tanpa segmen tidak menyentuh segmen`() {
        val items = listOf(
            DownloadItem(
                id = "a", url = "https://a/x", fileName = "a", state = DownloadState.PAUSED,
                bytesDownloaded = 10, totalBytes = 200,
                segments = listOf(DownloadSegment(0, 0, 199, 10))
            )
        )
        val raw = "{\"a\":{\"b\":90,\"t\":200}}"
        val out = DownloadItemCodec.overlayProgress(items, raw)
        assertEquals(90L, out[0].bytesDownloaded)
        assertEquals(10L, out[0].segments[0].downloaded)
    }

    @Test
    fun `overlayProgress - nilai lebih besar diterapkan, lebih kecil diabaikan`() {
        val items = listOf(
            DownloadItem(id = "a", url = "https://a/x", fileName = "a", state = DownloadState.PAUSED, bytesDownloaded = 10, totalBytes = 100),
            DownloadItem(id = "b", url = "https://a/y", fileName = "b", state = DownloadState.PAUSED, bytesDownloaded = 50, totalBytes = 100)
        )
        val raw = """{"a":{"b":90,"t":100},"b":{"b":5,"t":100}}"""
        val out = DownloadItemCodec.overlayProgress(items, raw)
        assertEquals(90L, out[0].bytesDownloaded)
        assertEquals(50L, out[1].bytesDownloaded) // 5 < 50 -> diabaikan
    }

    @Test
    fun `overlayProgress - bytes basi tidak melebihi total (clamp persen)`() {
        val items = listOf(
            DownloadItem(id = "a", url = "https://a/x", fileName = "a", state = DownloadState.PAUSED, bytesDownloaded = 0, totalBytes = 100)
        )
        // Progres basi 500 byte dari sesi sebelum reset tidak boleh membuat persen >100%.
        val raw = "{\"a\":{\"b\":500,\"t\":100}}"
        val out = DownloadItemCodec.overlayProgress(items, raw)
        assertEquals(100L, out[0].bytesDownloaded)
        assertEquals(100L, out[0].totalBytes)
    }

    @Test
    fun `decode array terparse setara dengan decode string (satu parse load)`() {
        val item = DownloadItem(
            id = "1", url = "https://a/x", fileName = "x",
            state = DownloadState.PAUSED, bytesDownloaded = 7, totalBytes = 70
        )
        val raw = DownloadItemCodec.encode(listOf(item))
        val arr = org.json.JSONArray(raw)
        val viaArr = DownloadItemCodec.decode(arr)
        assertEquals(DownloadItemCodec.decode(raw), viaArr)
        assertEquals("1", viaArr[0].id)
        assertEquals(7L, viaArr[0].bytesDownloaded)
    }

    @Test
    fun `overlayProgress - bytes lama tidak mundur saat hanya total yang tumbuh`() {
        val items = listOf(
            DownloadItem(id = "a", url = "https://a/x", fileName = "a", state = DownloadState.PAUSED, bytesDownloaded = 100, totalBytes = 500)
        )
        val raw = "{\"a\":{\"b\":50,\"t\":1000}}"
        val out = DownloadItemCodec.overlayProgress(items, raw)
        assertEquals(100L, out[0].bytesDownloaded) // 50 tidak boleh menimpa mundur
        assertEquals(1000L, out[0].totalBytes)
    }

    @Test
    fun `field waktu dan hitungan korup dijepit saat decode (issue 2558)`() {
        assertEquals(0L, DownloadItemCodec.cappedTimestamp(0, 1_000))
        assertEquals(0L, DownloadItemCodec.cappedTimestamp(-5, 1_000))
        assertEquals(500L, DownloadItemCodec.cappedTimestamp(500, 1_000))
        assertEquals(1_000L, DownloadItemCodec.cappedTimestamp(Long.MAX_VALUE, 1_000))
        val blob = org.json.JSONArray(
            """[{"id":"x","url":"https://a/f","fileName":"f","state":"COMPLETED",""" +
                """"addedAt":${Long.MAX_VALUE},"finishedAt":${Long.MAX_VALUE},""" +
                """"speedLimitKbps":${Int.MAX_VALUE},"priority":${Int.MAX_VALUE},""" +
                """"retryCount":${Int.MAX_VALUE},"networkPauseCycles":${Int.MAX_VALUE},""" +
                """"networkPauseBytes":${Long.MAX_VALUE},"progressPercentOverride":9999}]"""
        )
        val decoded = DownloadItemCodec.decode(blob)
        assertEquals(1, decoded.size)
        val item = decoded[0]
        assertTrue(item.addedAt <= System.currentTimeMillis())
        assertTrue(item.finishedAt <= System.currentTimeMillis())
        assertEquals(100_000, item.speedLimitKbps)
        assertEquals(1, item.priority)
        assertEquals(10_000, item.retryCount)
        assertEquals(10_000, item.networkPauseCycles)
        assertEquals(0L, item.networkPauseBytes)
        assertEquals(100, item.progressPercentOverride)
    }
}
