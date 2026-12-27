package com.tasirin.httpdownloadmanager.util

import com.tasirin.httpdownloadmanager.SourceLocator
import org.junit.Assert.assertNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

class SocialMediaExtractorTest {

    // audit-ignore-next: maintenance_marker (nama domain resmi situs, bukan marker)
    private val hhDomain = "hentaihaven.xxx"

    @Test
    fun `parseUserHeaders memparse format Key-value per baris`() {
        val parsed = SocialMediaExtractor.parseUserHeaders(
            "Cookie: session=abc; theme=dark\nReferer: https://example.com/watch\n"
        )
        assertEquals("session=abc; theme=dark", parsed["Cookie"])
        assertEquals("https://example.com/watch", parsed["Referer"])
        // Baris sampah dibuang, user boleh menimpa default platform.
        val dirty = SocialMediaExtractor.parseUserHeaders("\n\nTanpaColon\n: tanpaKey\nKeyTanpaValue:\nCookie: x=1\nCookie: y=2\n")
        assertEquals(mapOf("Cookie" to "y=2"), dirty)
        assertTrue(SocialMediaExtractor.parseUserHeaders("").isEmpty())
        assertTrue(SocialMediaExtractor.parseUserHeaders("   ").isEmpty())
        // Nilai boleh mengandung ':' (URL, waktu).
        val colon = SocialMediaExtractor.parseUserHeaders("Referer: https://example.com:8080/a?x=1:2")
        assertEquals("https://example.com:8080/a?x=1:2", colon["Referer"])
        // Issue #2904, ekspektasi port Python 1:1: CR tengah
        // nilai dan nama ber-spasi dibuang per header, duplikat
        // beda kapital dimenangkan terakhir, jumlah berplafon.
        assertEquals(
            mapOf("cookie" to "y=2"),
            SocialMediaExtractor.parseUserHeaders("Cookie: x=1\r\ncookie: y=2")
        )
        assertEquals(
            mapOf("Good" to "v"),
            SocialMediaExtractor.parseUserHeaders("Bad Key: v\nGood: v")
        )
        assertTrue(SocialMediaExtractor.parseUserHeaders("X: a\rb").isEmpty())
        // Issue #2963: nilai non-ASCII dibuang per header,
        // header ASCII lain tetap lolos.
        assertEquals(
            mapOf("Good" to "v"),
            SocialMediaExtractor.parseUserHeaders(
                "X-Name: caf\u00E9\nGood: v"
            )
        )
        assertTrue(SocialMediaExtractor.isSafeHeaderValue("a\tb"))
        assertTrue(!SocialMediaExtractor.isSafeHeaderValue("caf\u00E9"))
        assertEquals(
            64,
            SocialMediaExtractor.parseUserHeaders(
                (0 until 100).joinToString("\n") { "H$it: v" }
            ).size
        )
    }

    @Test
    fun `extractYouTubeId - bentuk live embed dan v dikenali`() {
        // Ekspektasi dibuktikan port Python 1:1 dari keempat regex (9 kasus).
        assertEquals("dQw4w9WgXcQ", SocialMediaExtractor.extractYouTubeId("https://www.youtube.com/live/dQw4w9WgXcQ?si=abc"))
        assertEquals("dQw4w9WgXcQ", SocialMediaExtractor.extractYouTubeId("https://www.youtube.com/embed/dQw4w9WgXcQ"))
        assertEquals("dQw4w9WgXcQ", SocialMediaExtractor.extractYouTubeId("https://youtube.com/v/dQw4w9WgXcQ?version=3"))
        assertEquals("dQw4w9WgXcQ", SocialMediaExtractor.extractYouTubeId("https://www.youtube.com/shorts/dQw4w9WgXcQ"))
        assertEquals("dQw4w9WgXcQ", SocialMediaExtractor.extractYouTubeId("https://www.youtube.com/watch?v=dQw4w9WgXcQ&t=1"))
        assertEquals("dQw4w9WgXcQ", SocialMediaExtractor.extractYouTubeId("https://youtu.be/dQw4w9WgXcQ"))
        assertNull(SocialMediaExtractor.extractYouTubeId("https://www.youtube.com/live/pendek"))
        assertNull(SocialMediaExtractor.extractYouTubeId("https://www.youtube.com/feed/subscriptions"))
    }

    @Test
    fun `extractYouTubeId - ID query lain tak mengalahkan ID kanonis (issue 2475)`() {
        assertEquals(
            "AAAAAAAAAAA",
            SocialMediaExtractor.extractYouTubeId(
                "https://www.youtube.com/watch?v=AAAAAAAAAAA&next=/shorts/BBBBBBBBBBB"
            )
        )
        assertEquals(
            "AAAAAAAAAAA",
            SocialMediaExtractor.extractYouTubeId(
                "https://youtu.be/AAAAAAAAAAA?x=/shorts/BBBBBBBBBBB"
            )
        )
        assertEquals(
            "BBBBBBBBBBB",
            SocialMediaExtractor.extractYouTubeId(
                "https://www.youtube.com/shorts/BBBBBBBBBBB?v=AAAAAAAAAAA"
            )
        )
        // Drive: id= di dalam nilai parameter lain bukan ID berkas.
        assertEquals(
            null,
            SocialMediaExtractor.parseDriveFileId(
                "https://drive.google.com/open?next=?id=ABCDEFGHIJKL"
            )
        )
        assertEquals(
            "ABCDEFGHIJKL",
            SocialMediaExtractor.parseDriveFileId(
                "https://drive.google.com/open?id=ABCDEFGHIJKL"
            )
        )
        // Facebook: ID path menang atas v= query.
        assertEquals(
            "456",
            SocialMediaExtractor.parseFacebookVideoId(
                "https://www.facebook.com/page/videos/456?v=123", ""
            )
        )
        assertEquals(
            "123",
            SocialMediaExtractor.parseFacebookVideoId(
                "https://www.facebook.com/watch?next=/videos/456&v=123", ""
            )
        )
    }

    @Test
    fun `extractYouTubeId - ID 12 karakter ditolak, bukan terpotong 11 (issue 1876)`() {
        // Tanpa lookahead, 11 karakter pertama ID 12 karakter diekstrak
        // sebagai video lain. ID 11 karakter sah yang diikuti pemisah
        // (`?`, `&`, `/`, akhir string) tetap dikenali.
        assertNull(SocialMediaExtractor.extractYouTubeId("https://www.youtube.com/watch?v=ABCDEFGHIJKL"))
        assertNull(SocialMediaExtractor.extractYouTubeId("https://www.youtube.com/shorts/ABCDEFGHIJKL"))
        assertNull(SocialMediaExtractor.extractYouTubeId("https://youtu.be/ABCDEFGHIJKL"))
        assertNull(SocialMediaExtractor.extractYouTubeId("https://www.youtube.com/live/ABCDEFGHIJKL?si=abc"))
        assertEquals("ABCDEFGHIJK", SocialMediaExtractor.extractYouTubeId("https://www.youtube.com/watch?v=ABCDEFGHIJK&t=1"))
    }

    @Test
    fun `isSocialMediaUrl - deteksi URL beranda sosial`() {
        assertTrue(SocialMediaExtractor.isSocialMediaUrl("https://www.youtube.com/watch?v=abc"))
        assertTrue(SocialMediaExtractor.isSocialMediaUrl("https://youtu.be/abc"))
        assertTrue(SocialMediaExtractor.isSocialMediaUrl("https://www.tiktok.com/@user/video/123"))
        assertTrue(SocialMediaExtractor.isSocialMediaUrl("https://vm.tiktok.com/abc/"))
        assertTrue(SocialMediaExtractor.isSocialMediaUrl("https://vt.tiktok.com/abc/"))
        assertTrue(SocialMediaExtractor.isSocialMediaUrl("https://www.instagram.com/p/abc/"))
        assertTrue(SocialMediaExtractor.isSocialMediaUrl("https://www.instagram.com/reel/abc/"))
        assertTrue(SocialMediaExtractor.isSocialMediaUrl("https://x.com/username/status/123"))
        // Facebook didukung lagi atas permintaan owner (sempat dihapus total).
        assertTrue(SocialMediaExtractor.isSocialMediaUrl("https://www.facebook.com/share/v/abc/"))
    }

    @Test
    fun `isSocialMediaUrl - port titik akhir userinfo dan tanpa skema (issue 2474)`() {
        assertTrue(SocialMediaExtractor.isSocialMediaUrl(
            "https://www.youtube.com:443/watch?v=abc"))
        assertTrue(SocialMediaExtractor.isSocialMediaUrl(
            "https://youtube.com./watch?v=abc"))
        assertTrue(SocialMediaExtractor.isSocialMediaUrl(
            "https://user@youtube.com/watch?v=abc"))
        assertTrue(SocialMediaExtractor.isSocialMediaUrl(
            "www.youtube.com/watch?v=abc"))
        assertTrue(SocialMediaExtractor.isYouTubeUrl(
            "youtube.com/watch?v=abc"))
        // Userinfo bukan host: authority sungguhan tetap evil.
        assertFalse(SocialMediaExtractor.isSocialMediaUrl(
            "https://youtube.com@evil.example/watch?v=abc"))
        // Domain telanjang tanpa path tetap bukan halaman sosial.
        assertFalse(SocialMediaExtractor.isSocialMediaUrl(
            "https://youtube.com:443"))
    }

    @Test
    fun `url fetch mempertahankan port membuang userinfo (issue 2600)`() {
        assertEquals(
            "https://www.facebook.com:8443/watch?v=1",
            SocialMediaExtractor.socialFetchUrl(
                "https://www.facebook.com:8443/watch?v=1"
            )
        )
        // Userinfo adalah kredensial: dibuang sebelum URL diteruskan
        // ke API pihak ketiga (tikwm/Cobalt) (issue #2600).
        assertEquals(
            "https://www.facebook.com/watch",
            SocialMediaExtractor.socialFetchUrl(
                "https://user:pass@www.facebook.com/watch"
            )
        )
        assertEquals(
            "https://www.tiktok.com/@x/video/1",
            SocialMediaExtractor.socialFetchUrl(
                "https://user:pass@www.tiktok.com/@x/video/1"
            )
        )
        assertEquals(
            "https://www.facebook.com/watch",
            SocialMediaExtractor.socialFetchUrl("//user@www.facebook.com/watch")
        )
        // @ di path/query bukan userinfo.
        assertEquals(
            "https://www.facebook.com/@user/watch?next=a@b",
            SocialMediaExtractor.socialFetchUrl(
                "https://www.facebook.com/@user/watch?next=a@b"
            )
        )
        assertEquals(
            "https://evil.example/watch",
            SocialMediaExtractor.socialFetchUrl(
                "https://youtube.com@evil.example/watch"
            )
        )
        // Skema tetap dilengkapi untuk tempelan tanpa skema.
        assertEquals(
            "https://www.facebook.com:8443/watch",
            SocialMediaExtractor.socialFetchUrl("www.facebook.com:8443/watch")
        )
        assertEquals(
            "https://www.facebook.com/watch",
            SocialMediaExtractor.socialFetchUrl("//www.facebook.com/watch")
        )
        // Bentuk kanonis untuk deteksi tetap membuang port/userinfo.
        assertEquals(
            "https://www.facebook.com/watch?v=1",
            SocialMediaExtractor.canonicalSocialUrl(
                "https://user@www.facebook.com:8443/watch?v=1"
            )
        )
    }

    @Test
    fun `shortcode Instagram dan judul hasil berplafon (issue 2604)`() {
        assertEquals(
            "C8abcDEF123",
            SocialMediaExtractor.instagramShortcode(
                "https://www.instagram.com/p/C8abcDEF123/"
            )
        )
        assertEquals(
            "a".repeat(64),
            SocialMediaExtractor.instagramShortcode(
                "https://www.instagram.com/reel/" + "a".repeat(64) + "/"
            )
        )
        // Kepanjangan ditolak utuh, bukan terpotong jadi shortcode lain.
        assertNull(SocialMediaExtractor.instagramShortcode(
            "https://www.instagram.com/p/" + "a".repeat(65) + "/"
        ))
        assertEquals("x".repeat(120), SocialMediaExtractor.capExtractTitle(
            "  " + "x".repeat(200)))
        assertEquals("Judul sah", SocialMediaExtractor.capExtractTitle("Judul sah"))
        val capped = SocialMediaExtractor.capExtractResults(listOf(
            SocialMediaExtractor.Result(
                "https://cdn.example.com/v.mp4", "v.mp4", "y".repeat(500)
            )
        ))
        assertEquals(120, capped[0].title!!.length)
        // Quality/mime/fileName raksasa diplafon (issue #2641);
        // ekspektasi nama dibuktikan port Python 1:1
        // (audit-dm-20261225-3/port-2641.py).
        val bloated = SocialMediaExtractor.capExtractResults(listOf(
            SocialMediaExtractor.Result(
                "https://cdn.example.com/v.mp4",
                "a".repeat(300) + ".mp4", "Judul",
                quality = "q".repeat(500),
                mimeType = "m".repeat(500)
            )
        ))[0]
        // URL/cookies raksasa diplafon (issue #2701).
        assertNull(SocialMediaExtractor.capExtractResult(
            SocialMediaExtractor.Result("x".repeat(8193), "v.mp4", "Judul")))
        val cappedUrls = SocialMediaExtractor.capExtractResult(
            SocialMediaExtractor.Result(
                "https://cdn.example.com/v.mp4", "v.mp4", "Judul",
                cookies = "k=" + "y".repeat(9000),
                audioUrl = "a".repeat(8193), videoUrl = "https://cdn.example.com/x.mp4"
            ))!!
        assertEquals("", cappedUrls.audioUrl)
        assertEquals("https://cdn.example.com/x.mp4", cappedUrls.videoUrl)
        assertEquals("", cappedUrls.cookies)
        // Saring sebelum potong (issue #2775): 50 hasil raksasa
        // tak membuang hasil sah ke-51.
        val fiftyFirst = SocialMediaExtractor.capExtractResults(
            List(50) {
                SocialMediaExtractor.Result("x".repeat(9000), "v.mp4", "Judul")
            } + SocialMediaExtractor.Result(
                "https://cdn.example.com/v.mp4", "v.mp4", "Judul"
            )
        )
        assertEquals(1, fiftyFirst.size)
        assertEquals("https://cdn.example.com/v.mp4", fiftyFirst[0].directUrl)
        assertEquals(64, bloated.quality.length)
        assertEquals(128, bloated.mimeType.length)
        assertEquals("a".repeat(236) + ".mp4", bloated.fileName)
        assertEquals(
            "pendek.mp4", SocialMediaExtractor.capExtractFileName("pendek.mp4")
        )
        assertTrue(
            SocialMediaExtractor.capExtractFileName(
                "\u6f22".repeat(200) + ".mp4"
            )!!.toByteArray(Charsets.UTF_8).size <= 240
        )
        // Issue #2838: cermin codec, basis terpotong habis
        // diganti garis bawah. Port Python 1:1.
        assertEquals(
            "_." + "a".repeat(238),
            SocialMediaExtractor.capExtractFileName(
                "\uD83D\uDE00." + "a".repeat(238)
            )
        )
    }

    @Test
    fun `isSocialMediaUrl - CDN media bukan URL sosial`() {
        // CDN media sudah di-extract; jangan salah deteksi ulang.
        assertFalse(SocialMediaExtractor.isSocialMediaUrl(
            "https://scontent-cdn1-1.cdninstagram.com/v/t51.2885-15/123.jpg"
        ))
        assertFalse(SocialMediaExtractor.isSocialMediaUrl(
            "https://v16m.tiktokcdn-us.com/video/tos/123.mp4"
        ))
        // CDN Facebook adalah media hasil ekstraksi, bukan URL halaman.
        assertFalse(SocialMediaExtractor.isSocialMediaUrl(
            "https://lookaside.fbsbx.com/lookaside/crawler/media/?media_id=1020806507787076"
        ))
        assertFalse(SocialMediaExtractor.isSocialMediaUrl(
            "https://video.fbcdn.net/v/t43.1/123.mp4"
        ))
    }

    @Test
    fun `isSocialMediaUrl - false positive mencegah domain mirip`() {
        // notyoutube.com seharusnya TIDAK terdeteksi sebagai YouTube
        assertFalse(SocialMediaExtractor.isSocialMediaUrl("https://notyoutube.com/video/123"))
        assertFalse(SocialMediaExtractor.isSocialMediaUrl("https://evil-tiktok.com/steal"))
        assertFalse(SocialMediaExtractor.isSocialMediaUrl("https://fakeinstagram.com/p/abc"))
        assertFalse(SocialMediaExtractor.isSocialMediaUrl("https://x-twitter.com/malicious"))
    }

    @Test
    fun `isSocialMediaUrl - path tanpa slashaman bukan URL sosial`() {
        // youtube.com tanpa pathslash (bare domain) tidak terdeteksi
        assertFalse(SocialMediaExtractor.isSocialMediaUrl("https://youtube.com"))
        assertFalse(SocialMediaExtractor.isSocialMediaUrl("https://youtu.be"))
        assertFalse(SocialMediaExtractor.isSocialMediaUrl("https://tiktok.com"))
        assertFalse(SocialMediaExtractor.isSocialMediaUrl("https://instagram.com"))
    }

    @Test
    fun `isSocialMediaUrl - subdomain mobile ikut terdeteksi`() {
        assertTrue(SocialMediaExtractor.isSocialMediaUrl("https://m.youtube.com/watch?v=abc"))
        assertTrue(SocialMediaExtractor.isSocialMediaUrl("https://music.youtube.com/watch?v=abc"))
        assertTrue(SocialMediaExtractor.isSocialMediaUrl("https://m.tiktok.com/@user/video/123"))
        // Subdomain asing tetap ditolak (bukan m./music./www.).
        assertFalse(SocialMediaExtractor.isSocialMediaUrl("https://evil.youtube.com/watch?v=abc"))
    }

    @Test
    fun `isSocialMediaUrl - HTTP juga terdeteksi`() {
        assertTrue(SocialMediaExtractor.isSocialMediaUrl("http://youtube.com/watch?v=abc"))
        assertTrue(SocialMediaExtractor.isSocialMediaUrl("http://tiktok.com/@user/video/123"))
    }

    @Test
    fun `isSocialMediaUrl - xvideos terdeteksi`() {
        assertTrue(SocialMediaExtractor.isSocialMediaUrl("https://www.xvideos.com/video.12345/judul-video"))
        assertTrue(SocialMediaExtractor.isSocialMediaUrl("http://m.xvideos.com/video.123/judul"))
        assertTrue(SocialMediaExtractor.isSocialMediaUrl("https://mobile.xvideos.com/video.123/judul"))
        assertFalse(SocialMediaExtractor.isSocialMediaUrl("https://notxvideos.com/video/123"))
        assertFalse(SocialMediaExtractor.isSocialMediaUrl("https://xvideos.com"))
    }

    @Test
    fun `isSocialMediaUrl - xnxx terdeteksi`() {
        assertTrue(SocialMediaExtractor.isSocialMediaUrl("https://www.xnxx.com/video-abc/judul"))
        assertTrue(SocialMediaExtractor.isSocialMediaUrl("http://m.xnxx.com/video-abc/judul"))
        assertTrue(SocialMediaExtractor.isSocialMediaUrl("https://www.xnxxvideos.me/video-abc/judul"))
        assertFalse(SocialMediaExtractor.isSocialMediaUrl("https://notxnxx.com/video/123"))
        assertFalse(SocialMediaExtractor.isSocialMediaUrl("https://xnxx.com"))
    }

    @Test
    fun `parseXnxxPage - prefix XNXX dan suffix judul`() {
        // Host CDN asli tak dipakai: vonis guard isBlockedRedirectHost
        // tergantung DNS resolver (domain dewasa disinkhole ke loopback);
        // cdn.example.com tak kena sinkhole itu sehingga deterministik.
        // Tes ini menguji judul/prefix, bukan host.
        val html = "<html><head><title>Great video - XNXX.COM</title></head><body>" +
            "<script>html5player.setVideoUrlHigh('https://cdn.example.com/high.mp4');" +
            "html5player.setVideoUrlLow('https://cdn.example.com/low.mp4');</script></body></html>"
        val opts = SocialMediaExtractor.parseXnxxPage(html)
        assertEquals(2, opts.size)
        assertEquals("Great video", opts[0].title)
        assertTrue(opts[0].fileName!!.startsWith("XNXX_"))
        assertTrue(opts[0].fileName!!.endsWith("_HD.mp4"))
        assertEquals("HD", opts[0].quality)
        assertEquals("SD", opts[1].quality)
    }

    @Test
    fun `parseXVideosPage - high low, setVideoHLS diabaikan`() {
        val html = "<html><head><title>Cool video - XVIDEOS.COM</title></head><body>" +
            "<script>html5player.setVideoTitle('Cool video');" +
            "html5player.setVideoUrlHigh('https://cdn77-vid.xvideos-cdn.com/abc-high.mp4');" +
            "html5player.setVideoUrlLow('https://cdn77-vid.xvideos-cdn.com/abc-low.mp4');" +
            "html5player.setVideoHLS('https://cdn77-vid.xvideos-cdn.com/hls/abc.m3u8');</script></body></html>"
        val opts = SocialMediaExtractor.parseXVideosPage(html)
        assertEquals(2, opts.size)
        assertEquals("HD", opts[0].quality)
        assertTrue(opts[0].directUrl.endsWith("-high.mp4"))
        assertEquals("SD", opts[1].quality)
    }

    @Test
    fun `parseXVideosPage - manifes m3u8 high low dibuang (issue 2781)`() {
        val html = "<html><head><title>Cool video - XVIDEOS.COM</title></head><body>" +
            "<script>html5player.setVideoUrlHigh('https://cdn.example.com/hls.m3u8');" +
            "html5player.setVideoUrlLow('https://cdn.example.com/low.mp4');</script></body></html>"
        val opts = SocialMediaExtractor.parseXVideosPage(html)
        assertEquals(1, opts.size)
        assertEquals("SD", opts[0].quality)
        val onlyManifest = "<html><head><title>Cool video - XVIDEOS.COM</title></head><body>" +
            "<script>html5player.setVideoUrlHigh('https://cdn.example.com/hls.M3U8?token=1');" +
            "</script></body></html>"
        assertTrue(SocialMediaExtractor.parseXVideosPage(onlyManifest).isEmpty())
        // Issue #2839: og-video manifes kapital ikut dibuang.
        val ogManifest = "<html><head>" +
            "<meta property=\"og:title\" content=\"OG\"/>" +
            "<meta property=\"og:video\" content=\"https://cdn.example.com/og.M3U8\"/>" +
            "</head><body></body></html>"
        assertTrue(SocialMediaExtractor.parseXVideosPage(ogManifest).isEmpty())
        assertTrue(SocialMediaExtractor.isManifestUrl("https://x/v.M3u8?t=1"))
        assertFalse(SocialMediaExtractor.isManifestUrl("https://x/v.mp4"))
    }

    @Test
    fun `parseXVideosPage - fallback og video`() {
        // Host CDN asli diganti cdn.example.com (alasan sama seperti tes
        // XNXX di atas); tes ini menguji jalur fallback og:video, bukan host.
        val html = "<html><head>" +
            "<meta property=\"og:title\" content=\"OG Title\"/>" +
            "<meta property=\"og:video\" content=\"https://cdn.example.com/og.mp4\"/>" +
            "</head><body>watch</body></html>"
        val opts = SocialMediaExtractor.parseXVideosPage(html)
        assertEquals(1, opts.size)
        assertEquals("OG Title", opts[0].title)
        assertTrue(opts[0].directUrl.endsWith("og.mp4"))
    }

    @Test
    fun `parseXVideosPage - kosong bila tak ada video`() {
        assertTrue(SocialMediaExtractor.parseXVideosPage("<html><body>hello</body></html>").isEmpty())
    }

    @Test
    fun `isSocialMediaUrl - hentaihaven terdeteksi`() {
        assertTrue(SocialMediaExtractor.isSocialMediaUrl("https://$hhDomain/watch/muchuu-no-tou/"))
        assertTrue(SocialMediaExtractor.isSocialMediaUrl("https://www.$hhDomain/watch/some-episode-1/"))
        assertTrue(SocialMediaExtractor.isHentaiHavenUrl("https://$hhDomain/watch/abc/"))
        assertFalse(SocialMediaExtractor.isSocialMediaUrl("https://not$hhDomain/watch/abc/"))
        assertFalse(SocialMediaExtractor.isSocialMediaUrl("https://$hhDomain"))
        // Host media situs yang sama bukan halaman watch tapi tetap satu domain;
        // tidak boleh salah deteksi sebagai CDN generik pihak ketiga.
        assertFalse(SocialMediaExtractor.isHentaiHavenUrl("https://img.$hhDomain/images/a.jpg"))
    }

    @Test
    fun `tikTokImageResults - field images jadi opsi foto bernomor rapat`() {
        val data = org.json.JSONObject(
            """{"images":["https://a/1.jpg","","relatif.jpg","https://a/2.jpg"]}"""
        )
        val out = SocialMediaExtractor.tikTokImageResults(data, "TikTok_9", "T")
        assertEquals(2, out.size)
        assertEquals("https://a/1.jpg", out[0].directUrl)
        assertEquals("TikTok_9_1.jpg", out[0].fileName)
        assertEquals("Photo 1", out[0].quality)
        assertEquals("image/jpeg", out[0].mimeType)
        assertEquals("https://a/2.jpg", out[1].directUrl)
        assertEquals("TikTok_9_2.jpg", out[1].fileName)
        assertEquals("Photo 2", out[1].quality)
        // Tanpa field images / bukan array -> kosong.
        assertTrue(SocialMediaExtractor.tikTokImageResults(org.json.JSONObject("{}"), "P", "T").isEmpty())
        assertTrue(
            SocialMediaExtractor.tikTokImageResults(
                org.json.JSONObject("""{"images":"bukan-array"}"""), "P", "T"
            ).isEmpty()
        )
    }

    @Test
    fun `daftar opsi ekstraksi terplafon 50 (issue 2470)`() {
        // Array images raksasa dari API pihak ketiga berhenti di
        // plafon bersama, bukan diteruskan utuh ke dialog/JSON.
        val images = (1..80).joinToString(",") { "\"https://a/$it.jpg\"" }
        val data = org.json.JSONObject("{\"images\":[$images]}")
        val out = SocialMediaExtractor.tikTokImageResults(data, "TikTok_9", "T")
        assertEquals(SocialMediaExtractor.MAX_EXTRACT_RESULTS, out.size)
        assertEquals("https://a/50.jpg", out.last().directUrl)
        // Halaman Facebook dengan puluhan sd_src unik ikut terplafon.
        val sd = (1..80).joinToString(",") {
            "\"sd_src\":\"https://video.xx.fbcdn.net/v/sd$it.mp4?oe=1\""
        }
        val html = "{$sd,\"pad\":\"" + "a".repeat(120) + "\"}"
        val fb = SocialMediaExtractor.parseFacebookPage(html, "123", "")
        assertEquals(SocialMediaExtractor.MAX_EXTRACT_RESULTS, fb.size)
    }

    @Test
    fun `plafon konstruksi kandidat ekstraksi 200 (issue 2546)`() {
        assertTrue(!SocialMediaExtractor.extractCandidateCapReached(0))
        assertTrue(!SocialMediaExtractor.extractCandidateCapReached(199))
        assertTrue(SocialMediaExtractor.extractCandidateCapReached(200))
        assertTrue(SocialMediaExtractor.extractCandidateCapReached(50_000))
        // Wiring: loop IG/YouTube/Piped/Twitter berhenti sebelum
        // konstruksi Result per entri (5 titik: edges, formats,
        // adaptiveFormats, streams Piped, media Twitter) ditambah
        // pengumpulan allFormats dan dua titik plafon entri yang
        // diperiksa pada parser Facebook (issue #2702).
        val rel = "src/main/java/com/tasirin/httpdownloadmanager/util/SocialMediaExtractor.kt"
        val found = com.tasirin.httpdownloadmanager.SourceLocator.findSource(rel)
        assertTrue("SocialMediaExtractor.kt tidak ditemukan", found != null)
        val src = found!!.readText()
        val uses = src.split("extractCandidateCapReached(").size - 1
        // 1 definisi + 8 pemakaian loop.
        assertEquals(9, uses)
    }

    @Test
    fun `url hasil ekstrak - host terblokir dibuang dari opsi`() {
        // Issue #1559: URL dari respons API perantara tak cukup dicek
        // startsWith("http") — loopback/metadata harus gugur di gerbang
        // yang sama seperti redirect (isExtractRedirectAllowed).
        val data = org.json.JSONObject(
            """{"images":["http://127.0.0.1:8080/a.jpg","https://a/1.jpg",""" +
                """"http://169.254.169.254/b.jpg","https://a/2.jpg"]}"""
        )
        val out = SocialMediaExtractor.tikTokImageResults(data, "TikTok_9", "T")
        assertEquals(2, out.size)
        assertEquals("https://a/1.jpg", out[0].directUrl)
        assertEquals("TikTok_9_1.jpg", out[0].fileName)
        assertEquals("https://a/2.jpg", out[1].directUrl)
        assertEquals("TikTok_9_2.jpg", out[1].fileName)
        // Parser halaman: satu-satunya kandidat loopback -> tanpa opsi.
        val html = "<html><head><title>Hot video - Pornhub.com</title></head><body><script>" +
            "{\\\"mediaDefinitions\\\":[{\\\"videoUrl\\\":\\\"http://127.0.0.1:8080/x.mp4\\\",\\\"quality\\\":\\\"720\\\"}]}" +
            "</script></body></html>"
        assertTrue(SocialMediaExtractor.parsePornhubPage(html).isEmpty())
        // Validator Facebook ikut menolak host terblokir.
        assertFalse(
            SocialMediaExtractor.isValidFacebookMediaUrl("http://169.254.169.254/v.mp4?x=1")
        )
    }

    @Test
    fun `filterForbiddenProbe - audio pasangan terbukti 403 ikut membuang kandidat`() {
        fun res(v: String, a: String = "") =
            SocialMediaExtractor.Result(v, "f.mp4", "t", audioUrl = a)
        var now = 0L
        val probed = mutableListOf<String>()
        fun runFilter(
            options: List<SocialMediaExtractor.Result>,
            forbidden: Set<String>,
            budgetMs: Long = 10_000L,
            probeCostNs: Long = 1_000_000L
        ): List<SocialMediaExtractor.Result> {
            now = 0L
            probed.clear()
            return SocialMediaExtractor.filterForbiddenProbe(
                options, budgetMs, { now }
            ) { url, _, remainingMs ->
                probed.add(url)
                // Sisa anggaran diteruskan (issue #2774): tak
                // pernah melebihi anggaran dan selalu positif.
                assertTrue(remainingMs in 1..budgetMs)
                now += probeCostNs
                url in forbidden
            }
        }

        val a = res("A.v")
        val b = res("B.v")
        // Video 403 terbukti dibuang, kandidat berikutnya yang dikunci.
        assertEquals(listOf(b), runFilter(listOf(a, b), setOf("A.v")))
        assertEquals(listOf("A.v", "B.v"), probed)

        // Pasangan dengan audio 403 terbukti dibuang walau videonya sehat.
        val deadAudio = res("Q.v", "Q.a")
        assertEquals(listOf(b), runFilter(listOf(deadAudio, b), setOf("Q.a")))
        assertEquals(listOf("Q.v", "Q.a", "B.v"), probed)

        // Pasangan sehat terkunci; kandidat sesudahnya dipertahankan tanpa probe.
        val pairOk = res("P.v", "P.a")
        assertEquals(listOf(pairOk, b), runFilter(listOf(pairOk, b), emptySet()))
        assertEquals(listOf("P.v", "P.a"), probed)

        // Anggaran habis sesudah probe video: audio tak di-probe,
        // pasangan dipertahankan apa adanya walau audionya 403.
        assertEquals(
            listOf(deadAudio),
            runFilter(listOf(deadAudio), setOf("Q.a"), budgetMs = 1L, probeCostNs = 2_000_000L)
        )
        assertEquals(listOf("Q.v"), probed)
        // Timeout probe dari sisa anggaran (issue #2774).
        assertEquals(1000 to 1000, SocialMediaExtractor.probeTimeoutsMs(2000L))
        assertEquals(6000 to 6000, SocialMediaExtractor.probeTimeoutsMs(15_000L))
        // Issue #2834: sisa <2 ms = sentinel jangan probe, jumlah
        // timeout tak pernah melewati sisa anggaran.
        assertEquals(0 to 0, SocialMediaExtractor.probeTimeoutsMs(1L))
        assertEquals(0 to 0, SocialMediaExtractor.probeTimeoutsMs(0L))
        assertEquals(1 to 1, SocialMediaExtractor.probeTimeoutsMs(2L))
        assertEquals(1 to 1, SocialMediaExtractor.probeTimeoutsMs(3L))
    }

    @Test
    fun `tikTokNamePrefix - author absen tak jadi literal null`() {
        assertEquals("TikTok_budi_123", SocialMediaExtractor.tikTokNamePrefix("budi", "123"))
        assertEquals("TikTok_123", SocialMediaExtractor.tikTokNamePrefix(null, "123"))
        assertEquals("TikTok_123", SocialMediaExtractor.tikTokNamePrefix("", "123"))
        assertEquals("TikTok_budi", SocialMediaExtractor.tikTokNamePrefix("budi", ""))
        assertEquals("TikTok", SocialMediaExtractor.tikTokNamePrefix(null, ""))
        assertEquals("TikTok_budi_123", SocialMediaExtractor.tikTokNamePrefix("  budi  ", " 123 "))
        // Issue #1566: komponen kotor dari respons tikwm disanitasi di
        // sumber (slash/karakter liar -> underscore, spasi -> underscore);
        // input bersih di atas identik dengan perilaku lama.
        assertEquals("TikTok_a_b_12_3", SocialMediaExtractor.tikTokNamePrefix("a/b", "12/3"))
        assertEquals("TikTok_a_b_c_123", SocialMediaExtractor.tikTokNamePrefix("a?b*c", "123"))
        assertEquals("TikTok_john_doe_123", SocialMediaExtractor.tikTokNamePrefix("john doe", "123"))
    }

    @Test
    fun `parseHentaiHavenPage - tag video dan judul`() {
        val html = "<html><head><title>Muchuu no Tou Episode 1 - Hentai Haven</title></head><body>" +
            "<video src=\"https://cdn.example.com/vid123.mp4\"></video></body></html>"
        val opts = SocialMediaExtractor.parseHentaiHavenPage(html)
        assertEquals(1, opts.size)
        assertEquals("Muchuu no Tou Episode 1", opts[0].title)
        assertTrue(opts[0].fileName!!.startsWith("HentaiHaven_"))
        assertTrue(opts[0].fileName!!.endsWith(".mp4"))
        assertEquals("Video", opts[0].quality)
        assertEquals("https://cdn.example.com/vid123.mp4", opts[0].directUrl)
    }

    @Test
    fun `parser halaman - tag tanpa penutup massal tidak kuadratik (issue 2601)`() {
        // Rentang regex parser kini dibatasi: halaman jahat berisi
        // ribuan tag tanpa '>' penutup menghasilkan kosong, bukan
        // mengunci benang ekstraksi (bukti waktu di port Python).
        val jahat = "<video a ".repeat(8000) + "<meta a ".repeat(8000) +
            "<input a ".repeat(8000) + "https://x".repeat(8000)
        assertTrue(SocialMediaExtractor.parseHentaiHavenPage(jahat).isEmpty())
        assertTrue(SocialMediaExtractor.parsePornhubPage(jahat).isEmpty())
        assertTrue(SocialMediaExtractor.parseXVideosPage(jahat).isEmpty())
        assertTrue(SocialMediaExtractor.parseXnxxPage(jahat).isEmpty())
        // Bentuk sah tetap terparse sesudah pembatasan rentang.
        val sah = "<meta property=\"og:video\" " +
            "content=\"https://cdn.example.com/v.mp4\">"
        assertEquals(1, SocialMediaExtractor.parseXVideosPage(sah).size)
    }

    @Test
    fun `parseHentaiHavenPage - judul seri berpemisah tidak terpotong di tengah`() {
        // Issue #1493: judul cadangan (tag <title> tanpa og:title)
        // dulu dipotong di " - " pertama sehingga penanda episode
        // hilang. Ekspektasi dibuktikan port_1493.py.
        val html = "<html><head><title>Kanojo - Kanojo Episode 2 - Hentai Haven</title></head><body>" +
            "<video src=\"https://cdn.example.com/vid9.mp4\"></video></body></html>"
        val opts = SocialMediaExtractor.parseHentaiHavenPage(html)
        assertEquals(1, opts.size)
        assertEquals("Kanojo - Kanojo Episode 2", opts[0].title)
    }

    @Test
    fun `parseHentaiHavenPage - banyak kandidat diberi pembeda rendisi`() {
        val html = "<html><head><title>Multi - Hentai Haven</title></head><body>" +
            "<video src=\"https://cdn1.example.com/v/720p/a.mp4\"></video>" +
            "<source src=\"https://cdn2.example.com/v/1080p/a.mp4\"/>" +
            "</body></html>"
        val opts = SocialMediaExtractor.parseHentaiHavenPage(html)
        assertEquals(2, opts.size)
        assertEquals("Video 720p", opts[0].quality)
        assertEquals("Video 1080p", opts[1].quality)
        assertTrue(opts[0].fileName!!.endsWith("_720p.mp4"))
        assertTrue(opts[1].fileName!!.endsWith("_1080p.mp4"))
    }

    @Test
    fun `hhRenditionTag - resolusi, dimensi, host, dan tabrakan`() {
        assertEquals("720p", SocialMediaExtractor.hhRenditionTag("https://cdn.example.com/v/720p/a.mp4"))
        assertEquals("1080p", SocialMediaExtractor.hhRenditionTag("https://cdn.example.com/vid_1920x1080.mp4"))
        assertEquals("720p", SocialMediaExtractor.hhRenditionTag("https://cdn.example.com/vid_1280x720.mp4"))
        assertEquals(
            "cdn-a.example.com",
            SocialMediaExtractor.hhRenditionTag("https://cdn-a.example.com/v.mp4")
        )
        assertEquals(
            "cdn.example.com_8443",
            SocialMediaExtractor.hhRenditionTag("https://cdn.example.com:8443/v.mp4")
        )
    }

    @Test
    fun `tikTokHostBudgetMs - host pertama lebih besar, cadangan terjaga`() {
        // Issue #1517: ekspektasi dibuktikan port Python 1:1
        // (port_1517_hostbudget.py).
        assertEquals(12_000L, SocialMediaExtractor.tikTokHostBudgetMs(0, 20_000L))
        assertEquals(9_000L, SocialMediaExtractor.tikTokHostBudgetMs(1, 20_000L))
        assertEquals(8_000L, SocialMediaExtractor.tikTokHostBudgetMs(1, 8_000L))
        assertEquals(9_000L, SocialMediaExtractor.tikTokHostBudgetMs(0, 15_000L))
        assertEquals(12_000L, SocialMediaExtractor.tikTokHostBudgetMs(0, 18_000L))
        assertEquals(9_000L, SocialMediaExtractor.tikTokHostBudgetMs(2, 20_000L))
    }

    @Test
    fun `tikTokHostBudgetMs - lantai dan sisa habis`() {
        assertEquals(3_000L, SocialMediaExtractor.tikTokHostBudgetMs(0, 7_000L))
        assertEquals(2_000L, SocialMediaExtractor.tikTokHostBudgetMs(0, 2_000L))
        assertEquals(0L, SocialMediaExtractor.tikTokHostBudgetMs(0, 0L))
        assertEquals(0L, SocialMediaExtractor.tikTokHostBudgetMs(1, 0L))
        assertEquals(0L, SocialMediaExtractor.tikTokHostBudgetMs(0, -500L))
        assertEquals(5_000L, SocialMediaExtractor.tikTokHostBudgetMs(1, 5_000L))
    }

    @Test
    fun `qualityFileTag - sanitasi label kualitas YouTube`() {
        // Issue #1511: hanya [A-Za-z0-9] dipertahankan; kosong atau
        // bawaan tak dikenal ("Unknown") = tanpa tag. Ekspektasi
        // dibuktikan port Python 1:1 (port_1511_qualitytag.py).
        assertEquals("720p", SocialMediaExtractor.qualityFileTag("720p"))
        assertEquals("1080p60", SocialMediaExtractor.qualityFileTag("1080p60"))
        assertEquals("hd720", SocialMediaExtractor.qualityFileTag("hd720"))
        assertEquals("720p60HDR", SocialMediaExtractor.qualityFileTag("720p60 HDR"))
        assertEquals("", SocialMediaExtractor.qualityFileTag("Unknown"))
        assertEquals("", SocialMediaExtractor.qualityFileTag("unknown"))
        assertEquals("", SocialMediaExtractor.qualityFileTag(""))
        assertEquals("", SocialMediaExtractor.qualityFileTag("???"))
        assertEquals(32, SocialMediaExtractor.qualityFileTag("9".repeat(500)).length)
    }

    @Test
    fun `youtubeFileName - nama memuat kualitas, tanpa tag sama dengan nama lama`() {
        assertEquals(
            "Judul_Video_720p.mp4",
            SocialMediaExtractor.youtubeFileName("Judul_Video", "720p", "mp4")
        )
        assertEquals(
            "Judul_Video_360p.mp4",
            SocialMediaExtractor.youtubeFileName("Judul_Video", "360p", "mp4")
        )
        assertEquals(
            "Judul_Video.mp4",
            SocialMediaExtractor.youtubeFileName("Judul_Video", "Unknown", "mp4")
        )
        assertEquals(
            "Judul_Video_1080p.webm",
            SocialMediaExtractor.youtubeFileName("Judul_Video", "1080p", "webm")
        )
    }

    @Test
    fun `twitterApiPath - segmen titik ditolak (issue 2783)`() {
        assertEquals(
            "/user/status/123",
            SocialMediaExtractor.twitterApiPath("/user/status/123")
        )
        assertNull(SocialMediaExtractor.twitterApiPath("/../../admin"))
        assertNull(SocialMediaExtractor.twitterApiPath("/%2e%2e/admin"))
        assertNull(SocialMediaExtractor.twitterApiPath("/user/./status/1"))
        assertNull(SocialMediaExtractor.twitterApiPath("user/status/1"))
        // Issue #2840: encoded-slash, double-encoding, dan
        // parameter titik koma ikut ditolak. Port Python 1:1.
        assertNull(SocialMediaExtractor.twitterApiPath("/%2e%2e%2fadmin"))
        assertNull(SocialMediaExtractor.twitterApiPath("/..%2fadmin"))
        assertNull(SocialMediaExtractor.twitterApiPath("/%252e%252e/admin"))
        assertNull(SocialMediaExtractor.twitterApiPath("/..;param/admin"))
        assertNull(SocialMediaExtractor.twitterApiPath("/user/%5c..%5cadmin"))
        // Issue #2902, ekspektasi port Python 1:1: overlong
        // UTF-8 dan encoding lima lapis ikut ditolak, UTF-8
        // sah tetap lolos.
        assertNull(SocialMediaExtractor.twitterApiPath("/u/..%c0%af/x"))
        assertNull(SocialMediaExtractor.twitterApiPath("/u/%252525252f/x"))
        assertEquals(
            "/u/%c3%a9/x",
            SocialMediaExtractor.twitterApiPath("/u/%c3%a9/x")
        )
    }

    @Test
    fun `parseHentaiHavenPage - data-src dan twitter stream`() {
        val html = "<html><head><title>Data Test - Hentai Haven</title>" +
            "<meta name=\"twitter:player:stream\" content=\"https://cdn.example.com/tw.mp4\"/>" +
            "</head><body>" +
            "<video><source data-src=\"https://cdn.example.com/lazy.mp4\"/></video>" +
            "</body></html>"
        val opts = SocialMediaExtractor.parseHentaiHavenPage(html)
        assertTrue(opts.isNotEmpty())
        // Lazy-load data-src diutamakan sebelum meta twitter stream.
        assertEquals("https://cdn.example.com/lazy.mp4", opts[0].directUrl)
        assertTrue(opts.any { it.directUrl.endsWith("tw.mp4") } || opts.size == 1)
    }

    @Test
    fun `parseHentaiHavenPage - kandidat m3u8 dibuang, mp4 dipertahankan`() {
        val html = "<html><head><title>Both - Hentai Haven</title></head><body>" +
            "<script>var p={file:'https://cdn.example.com/a.m3u8'};</script>" +
            "<video src=\"https://cdn.example.com/b.mp4\"></video></body></html>"
        val opts = SocialMediaExtractor.parseHentaiHavenPage(html)
        assertEquals(1, opts.size)
        assertTrue(opts[0].directUrl.endsWith(".mp4"))
    }

    @Test
    fun `parseHentaiHavenPage - og m3u8 dibuang`() {
        val html = "<html><head>" +
            "<meta property=\"og:title\" content=\"OG Title\"/>" +
            "<meta property=\"og:video\" content=\"https://cdn.example.com/og.M3U8\"/>" +
            "</head><body>watch</body></html>"
        val opts = SocialMediaExtractor.parseHentaiHavenPage(html)
        assertTrue(opts.isEmpty())
        assertTrue(SocialMediaExtractor.parseHentaiHavenPage("<html><body>hello</body></html>").isEmpty())
    }

    @Test
    fun `parseEpisodeLinks - saring watch, buang duplikat dan halaman aktif`() {
        val json = "[{\"url\":\"https://$hhDomain/watch/ep-2/\",\"title\":\"Ep 2\"}," +
            "{\"url\":\"https://$hhDomain/watch/ep-1/\",\"title\":\"Ep 1\"}," +
            "{\"url\":\"https://$hhDomain/watch/ep-2/\",\"title\":\"Ep 2 dup\"}," +
            "{\"url\":\"https://$hhDomain/about/\",\"title\":\"About\"}," +
            "{\"url\":\"not a url\",\"title\":\"Bad\"}]"
        val eps = SocialMediaExtractor.parseEpisodeLinks(json, "https://$hhDomain/watch/ep-1/")
        assertEquals(1, eps.size)
        assertEquals("https://$hhDomain/watch/ep-2/", eps[0].url)
        assertEquals("Ep 2", eps[0].title)
    }

    @Test
    fun `parseEpisodeLinks - host asing dibuang bila ada jangkar halaman`() {
        // Issue #1567: excludeUrl adalah URL halaman sumber; episode
        // /watch/ dari host lain tak boleh lolos, subdomain jangkar boleh.
        val json = "[{\"url\":\"https://$hhDomain/watch/ep-2/\",\"title\":\"Ep 2\"}," +
            "{\"url\":\"https://evil.example/watch/ep-9/\",\"title\":\"Asing\"}," +
            "{\"url\":\"https://cdn.$hhDomain/watch/ep-3/\",\"title\":\"Ep 3\"}," +
            "{\"url\":\"https://$hhDomain.evil.example/watch/ep-4/\",\"title\":\"Mirip\"}]"
        val eps = SocialMediaExtractor.parseEpisodeLinks(json, "https://$hhDomain/watch/ep-1/")
        assertEquals(2, eps.size)
        assertEquals("https://$hhDomain/watch/ep-2/", eps[0].url)
        assertEquals("https://cdn.$hhDomain/watch/ep-3/", eps[1].url)
    }

    @Test
    fun `parseEpisodeLinks - json rusak dan batas 50`() {
        assertTrue(SocialMediaExtractor.parseEpisodeLinks("bukan json").isEmpty())
        assertTrue(SocialMediaExtractor.parseEpisodeLinks("[]").isEmpty())
        val big = (1..60).joinToString(",", "[", "]") {
            "{\"url\":\"https://$hhDomain/watch/ep-$it/\",\"title\":\"Ep $it\"}"
        }
        assertEquals(50, SocialMediaExtractor.parseEpisodeLinks(big).size)
        // Plafon periksa (issue #2640): entri invalid ikut
        // menagih, jadi valid sesudah 200 invalid tak dipindai.
        // Ekspektasi dibuktikan port Python 1:1
        // (audit-dm-20261225-3/port-2640.py).
        val invalidFirst = (1..250).joinToString(",", "[", "]") {
            "{\"url\":\"https://$hhDomain/bukan-watch/$it\",\"title\":\"X\"}"
        }.dropLast(1) +
            ",{\"url\":\"https://$hhDomain/watch/ep-akhir/\",\"title\":\"Akhir\"}]"
        assertTrue(SocialMediaExtractor.parseEpisodeLinks(invalidFirst).isEmpty())
        val images = (1..250).joinToString(",") { "\"relatif$it.jpg\"" } +
            ",\"https://a/akhir.jpg\""
        val data = org.json.JSONObject("{\"images\":[$images]}")
        assertTrue(
            SocialMediaExtractor.tikTokImageResults(data, "TikTok_9", "T").isEmpty()
        )
    }

    @Test
    fun `isSocialMediaUrl - pornhub terdeteksi`() {
        assertTrue(SocialMediaExtractor.isSocialMediaUrl("https://www.pornhub.com/view_video.php?viewkey=abc123"))
        assertTrue(SocialMediaExtractor.isSocialMediaUrl("http://m.pornhub.com/view_video.php?viewkey=abc123"))
        assertTrue(SocialMediaExtractor.isSocialMediaUrl("https://www.pornhubpremium.com/view_video.php?viewkey=abc123"))
        assertFalse(SocialMediaExtractor.isSocialMediaUrl("https://notpornhub.com/view_video.php?viewkey=abc"))
        assertFalse(SocialMediaExtractor.isSocialMediaUrl("https://pornhub.com"))
    }

    @Test
    fun `parsePornhubPage - mediaDefinitions urut kualitas`() {
        val html = "<html><head><title>Hot video - Pornhub.com</title></head><body><script>" +
            "{\"mediaDefinitions\":[{\"videoUrl\":\"https://cdn.ph.com/low.mp4\",\"quality\":\"480\"},{\"videoUrl\":\"https://cdn.ph.com/high.mp4\",\"quality\":\"720\"}]}" +
            "</script></body></html>"
        val opts = SocialMediaExtractor.parsePornhubPage(html)
        assertEquals(2, opts.size)
        assertEquals("Hot video", opts[0].title)
        assertTrue(opts[0].fileName!!.startsWith("Pornhub_"))
        assertEquals("720p", opts[0].quality)
        assertTrue(opts[0].fileName!!.endsWith("_720p.mp4"))
        assertTrue(opts[0].directUrl.endsWith("high.mp4"))
        assertEquals("480p", opts[1].quality)
    }

    @Test
    fun `parsePornhubPage - kualitas sama diberi nomor tabrakan`() {
        // Issue #1491: dua URL berbeda berkualitas sama (mis.
        // mediaDefinitions + flashvars) dulu berlabel dan bernama
        // berkas persis sama. Ekspektasi dibuktikan port_1491.py.
        val html = "<html><head><title>Clip - Pornhub.com</title></head><body><script>" +
            "{\"mediaDefinitions\":[{\"videoUrl\":\"https://cdn.ph.com/a.mp4\",\"quality\":\"720\"}," +
            "{\"videoUrl\":\"https://cdn.ph.com/b.mp4\",\"quality\":\"720\"}," +
            "{\"videoUrl\":\"https://cdn.ph.com/c.mp4\",\"quality\":\"720\"}]}" +
            "</script></body></html>"
        val opts = SocialMediaExtractor.parsePornhubPage(html)
        assertEquals(3, opts.size)
        assertEquals("720p", opts[0].quality)
        assertEquals("720p-2", opts[1].quality)
        assertEquals("720p-3", opts[2].quality)
        assertTrue(opts[0].fileName!!.endsWith("_720p.mp4"))
        assertTrue(opts[1].fileName!!.endsWith("_720p-2.mp4"))
        assertTrue(opts[2].fileName!!.endsWith("_720p-3.mp4"))
        // Nama berkas ketiganya berbeda satu sama lain.
        assertEquals(3, opts.map { it.fileName }.toSet().size)
    }

    @Test
    fun `parsePornhubPage - kandidat banyak tanpa kurung tutup`() {
        // Issue #2294: pola ini dulu kuadratik (indexOf ulang per
        // kandidat); tanpa quality jalur terstruktur kosong dan
        // fallback generik menyisakan satu URL unik.
        val html = "<html><body>" +
            "\"videoUrl\":\"https://cdn.ph.com/x.mp4\",".repeat(2000) +
            "</body></html>"
        assertEquals(1, SocialMediaExtractor.parsePornhubPage(html).size)
    }

    @Test
    fun `parsePornhubPage - flashvars dan fallback og`() {
        val html = "<html><head>" +
            "<meta property=\"og:title\" content=\"OG Title\"/>" +
            "<meta property=\"og:video\" content=\"https://cdn.ph.com/og.mp4\"/>" +
            "</head><body><script>var flashvars={\"quality_480p\":\"https://cdn.ph.com/fv480.mp4\"};</script></body></html>"
        val opts = SocialMediaExtractor.parsePornhubPage(html)
        assertEquals(1, opts.size)
        assertTrue(opts[0].directUrl.endsWith("fv480.mp4"))
        val ogOnly = SocialMediaExtractor.parsePornhubPage("<html><head>" +
            "<meta property=\"og:title\" content=\"OG Title\"/>" +
            "<meta property=\"og:video\" content=\"https://cdn.ph.com/og.mp4\"/>" +
            "</head><body>watch</body></html>")
        assertEquals(1, ogOnly.size)
        assertTrue(ogOnly[0].directUrl.endsWith("og.mp4"))
        assertTrue(SocialMediaExtractor.parsePornhubPage("<html><body>hello</body></html>").isEmpty())
    }

    @Test
    fun `parsePornhubPage - quality angka tanpa kutip`() {
        val html = "<html><head><title>Clip - Pornhub.com</title></head><body><script>" +
            "{\"mediaDefinitions\":[{\"videoUrl\":\"https://cdn.ph.com/a.mp4\",\"quality\":480}]}" +
            "</script></body></html>"
        val opts = SocialMediaExtractor.parsePornhubPage(html)
        assertEquals(1, opts.size)
        assertTrue(opts[0].directUrl.endsWith("a.mp4"))
        assertEquals("480p", opts[0].quality)
    }

    @Test
    fun `parsePornhubPage - quality ber-akhiran p`() {
        val html = "<html><head><title>Clip - Pornhub.com</title></head><body><script>" +
            "{\"mediaDefinitions\":[{\"videoUrl\":\"https://cdn.ph.com/b.mp4\",\"quality\":\"720p\"}]}" +
            "</script></body></html>"
        val opts = SocialMediaExtractor.parsePornhubPage(html)
        assertEquals(1, opts.size)
        assertTrue(opts[0].directUrl.endsWith("b.mp4"))
        assertEquals("720p", opts[0].quality)
    }

    @Test
    fun `parsePornhubPage - quality campuran urut menurun`() {
        val html = "<html><head><title>Clip - Pornhub.com</title></head><body><script>" +
            "{\"mediaDefinitions\":[{\"videoUrl\":\"https://cdn.ph.com/a.mp4\",\"quality\":480}," +
            "{\"videoUrl\":\"https://cdn.ph.com/b.mp4\",\"quality\":\"720p\"}]}" +
            "</script></body></html>"
        val opts = SocialMediaExtractor.parsePornhubPage(html)
        assertEquals(2, opts.size)
        assertTrue(opts[0].directUrl.endsWith("b.mp4"))
        assertEquals("720p", opts[0].quality)
        assertTrue(opts[1].directUrl.endsWith("a.mp4"))
        assertEquals("480p", opts[1].quality)
    }

    @Test
    fun `parsePornhubPage - field panjang satu objek dan videoUrl tanpa quality dilewati`() {
        val longNote = "x".repeat(4096)
        val html = "<html><head><title>Clip - Pornhub.com</title></head><body><script>" +
            "{\"mediaDefinitions\":[{\"videoUrl\":\"https://cdn.ph.com/long.mp4\",\"note\":\"$longNote\",\"quality\":\"1080\"}," +
            "{\"videoUrl\":\"https://cdn.ph.com/no-quality.mp4\",\"format\":\"mp4\"}]}" +
            "</script></body></html>"
        val opts = SocialMediaExtractor.parsePornhubPage(html)
        assertEquals(1, opts.size)
        assertTrue(opts[0].directUrl.endsWith("long.mp4"))
        assertEquals("1080p", opts[0].quality)
        assertTrue(opts[0].fileName!!.endsWith("_1080p.mp4"))
    }

    @Test
    fun `parsePornhubPage - ratusan videoUrl tanpa quality tidak mencuri quality objek lain`() {
        // Kunci semantik jendela segmen (issue #636): quality hanya
        // boleh dari irisan objek pemilik videoUrl itu sendiri.
        val sb = StringBuilder("{\"mediaDefinitions\":[")
        for (i in 0 until 50) { // di bawah plafon periksa #2640
            sb.append("{\"videoUrl\":\"https://cdn.ph.com/n$i.mp4\",\"format\":\"mp4\"},")
        }
        sb.append("{\"videoUrl\":\"https://cdn.ph.com/last.mp4\",\"quality\":\"720\"}]}")
        val html = "<html><head><title>Clip - Pornhub.com</title></head><body><script>" +
            sb.toString() + "</script></body></html>"
        val opts = SocialMediaExtractor.parsePornhubPage(html)
        assertEquals(1, opts.size)
        assertTrue(opts[0].directUrl.endsWith("last.mp4"))
        assertEquals("720p", opts[0].quality)
    }

    @Test
    fun `parsePornhubPage - cookie hanya ke host satu domain teregistrasi`() {
        // #1928 (pola #1871): cookie sesi hanya menempel ke hasil yang
        // host-nya satu domain teregistrasi dengan halaman; CDN/host
        // asing yang dinominasikan halaman tidak menerimanya.
        val html = "<html><head><title>Clip - Pornhub.com</title></head><body><script>" +
            "{\"mediaDefinitions\":[{\"videoUrl\":\"https://cdn.ph.com/a.mp4\",\"quality\":\"480\"}]}" +
            "</script></body></html>"
        val opts = SocialMediaExtractor.parsePornhubPage(html, "ph=abc123")
        assertEquals(1, opts.size)
        assertEquals("", opts[0].cookies)
        // Host satu domain teregistrasi (subdomain pornhub.com) tetap ber-cookie.
        val sameDomain = "<html><head><title>Clip - Pornhub.com</title></head><body><script>" +
            "{\"mediaDefinitions\":[{\"videoUrl\":\"https://cdn.pornhub.com/a.mp4\",\"quality\":\"480\"}]}" +
            "</script></body></html>"
        val sdOpts = SocialMediaExtractor.parsePornhubPage(sameDomain, "ph=abc123")
        assertEquals(1, sdOpts.size)
        assertEquals("ph=abc123", sdOpts[0].cookies)
        assertEquals("", SocialMediaExtractor.parsePornhubPage(html)[0].cookies)
    }

    @Test
    fun `preferProgressiveMp4 - kandidat m3u8 dibuang parser, MP4 dipilih`() {
        val html = "<html><head><title>Clip - Pornhub.com</title></head><body><script>" +
            "{\"mediaDefinitions\":[{\"videoUrl\":\"https://cdn.ph.com/a.mp4\",\"quality\":\"480\"}," +
            "{\"videoUrl\":\"https://cdn.ph.com/master.M3U8\",\"quality\":\"1080\"}]}" +
            "</script></body></html>"
        val opts = SocialMediaExtractor.parsePornhubPage(html)
        assertEquals(1, opts.size)
        assertTrue(opts.none { it.directUrl.contains(".m3u8") })
        val best = SocialMediaExtractor.preferProgressiveMp4(opts)
        assertTrue(best!!.directUrl.endsWith("a.mp4"))
        assertEquals(null, SocialMediaExtractor.preferProgressiveMp4(emptyList()))
    }

    @Test
    fun `stripExtractCredentials - header kredensial nonstandar ikut dibuang`() {
        // Issue #1564; nilai harapan dibuktikan port Python 1:1
        // (audit-dm-20261204/port-1564.py). Issue #1901 menambahkan
        // X-Goog-Visitor-Id ke daftar yang dibuang (identifier pseudonim).
        val stripped = SocialMediaExtractor.stripExtractCredentials(
            mapOf(
                "Cookie" to "a", "Authorization" to "b", "Proxy-Authorization" to "c",
                "X-Api-Key" to "k", "X-Auth-Token" to "t", "X-Session-Id" to "s",
                "X-Secret" to "x", "Api-Token" to "y", "X-Password" to "z",
                "x-api-KEY" to "k2", "AUTHORIZATION" to "b2",
                "X-Goog-Visitor-Id" to "v"
            )
        )
        assertTrue(stripped.isEmpty())
        // Header standar yang dibutuhkan fetch/hotlink dipertahankan.
        val kept = SocialMediaExtractor.stripExtractCredentials(
            mapOf(
                "User-Agent" to "UA", "Accept" to "*/*", "Accept-Language" to "en",
                "Accept-Encoding" to "gzip", "Range" to "bytes=0-", "X-Custom" to "1"
            )
        )
        assertEquals(6, kept.size)
        assertEquals("UA", kept["User-Agent"])
        // Referer tetap diturunkan ke origin, bukan dibuang.
        val ref = SocialMediaExtractor.stripExtractCredentials(
            mapOf("Referer" to "https://a.com:8443/watch")
        )
        assertEquals("https://a.com:8443/", ref["Referer"])
        // Ejaan nonstandar (issue #2639): ekspektasi port Python
        // 1:1 (audit-dm-20261225-3/port-2639.py).
        val nonstandard = SocialMediaExtractor.stripExtractCredentials(
            mapOf(
                "Cookie2" to "a", "Cookies" to "b", "X-Cookie" to "c",
                "Set-Cookie" to "d", "Bearer" to "e",
                "X-Credential" to "f", "X-Signature" to "g",
                "Content-Type" to "application/json"
            )
        )
        assertEquals(mapOf("Content-Type" to "application/json"), nonstandard)
    }

    @Test
    fun `redirectDropsPostPayload - 307-308 lintas-host buang payload, host sama tetap POST`() {
        // Issue #1901: body POST youtubei (visitorData + videoId) tak boleh
        // ditulis ulang ke host yang dipilih server redirect.
        assertTrue(SocialMediaExtractor.redirectDropsPostPayload(301, false))
        assertTrue(SocialMediaExtractor.redirectDropsPostPayload(302, true))
        assertTrue(SocialMediaExtractor.redirectDropsPostPayload(303, false))
        assertTrue(SocialMediaExtractor.redirectDropsPostPayload(307, true))
        assertTrue(SocialMediaExtractor.redirectDropsPostPayload(308, true))
        assertFalse(SocialMediaExtractor.redirectDropsPostPayload(307, false))
        assertFalse(SocialMediaExtractor.redirectDropsPostPayload(308, false))
        assertFalse(SocialMediaExtractor.redirectDropsPostPayload(200, true))
    }

    @Test
    fun `redirectDropsPostPayload - 307-308 downgrade https ke http buang payload walau host sama`() {
        // Issue #1924: body POST youtubei tak boleh turun ke http polos.
        assertTrue(SocialMediaExtractor.redirectDropsPostPayload(307, false, true))
        assertTrue(SocialMediaExtractor.redirectDropsPostPayload(308, false, true))
        assertTrue(SocialMediaExtractor.redirectDropsPostPayload(307, true, true))
        assertFalse(SocialMediaExtractor.redirectDropsPostPayload(307, false, false))
        assertFalse(SocialMediaExtractor.redirectDropsPostPayload(308, false, false))
        assertTrue(SocialMediaExtractor.redirectDropsPostPayload(301, false, false))
        assertFalse(SocialMediaExtractor.redirectDropsPostPayload(200, false, true))
        // Pindah port efektif (issue #2638): ekspektasi port
        // Python 1:1 (audit-dm-20261225-3/port-2638.py).
        assertTrue(SocialMediaExtractor.extractPortChanged(
            "https://h.example/x", "https://h.example:8443/x"))
        assertFalse(SocialMediaExtractor.extractPortChanged(
            "https://h.example/x", "https://h.example:443/x"))
        assertTrue(SocialMediaExtractor.redirectDropsPostPayload(307, false, false, true))
        assertTrue(SocialMediaExtractor.redirectDropsPostPayload(308, false, false, true))
        assertFalse(SocialMediaExtractor.redirectDropsPostPayload(307, false, false, false))
        assertFalse(SocialMediaExtractor.redirectDropsPostPayload(200, false, false, true))
    }

    @Test
    fun `isExtractSchemeDowngrade - hanya https ke http`() {
        // Issue #1924.
        assertTrue(SocialMediaExtractor.isExtractSchemeDowngrade("https://a.com/x", "http://a.com/x"))
        assertTrue(SocialMediaExtractor.isExtractSchemeDowngrade("https://a.com/x", "http://b.com/x"))
        assertFalse(SocialMediaExtractor.isExtractSchemeDowngrade("https://a.com/x", "https://a.com/x"))
        assertFalse(SocialMediaExtractor.isExtractSchemeDowngrade("http://a.com/x", "http://a.com/x"))
        assertFalse(SocialMediaExtractor.isExtractSchemeDowngrade("http://a.com/x", "https://a.com/x"))
        assertFalse(SocialMediaExtractor.isExtractSchemeDowngrade("bukan url", "http://a.com/x"))
        assertFalse(SocialMediaExtractor.isExtractSchemeDowngrade("https://a.com/x", "bukan url"))
    }

    @Test
    fun `redirectDropsExtractCredentials - downgrade https ke http satu host buang kredensial`() {
        // Issue #1924: https->https satu host tetap membawa kredensial.
        assertTrue(SocialMediaExtractor.redirectDropsExtractCredentials("https://a.com/x", "http://a.com/x"))
        assertTrue(SocialMediaExtractor.redirectDropsExtractCredentials("https://a.com/x", "https://b.com/x"))
        assertFalse(SocialMediaExtractor.redirectDropsExtractCredentials("https://a.com/x", "https://a.com/x"))
        assertFalse(SocialMediaExtractor.redirectDropsExtractCredentials("http://a.com/x", "http://a.com/x"))
        // Pindah port efektif satu host juga membuang kredensial (#2600);
        // port standar eksplisit setara tanpa port.
        assertTrue(SocialMediaExtractor.redirectDropsExtractCredentials("https://a.com/x", "https://a.com:8443/x"))
        assertFalse(SocialMediaExtractor.redirectDropsExtractCredentials("https://a.com:443/x", "https://a.com/x"))
        assertTrue(SocialMediaExtractor.hasNonstandardPort("https://a.com:8443/x"))
        assertFalse(SocialMediaExtractor.hasNonstandardPort("https://a.com:443/x"))
        assertFalse(SocialMediaExtractor.hasNonstandardPort("https://a.com/x"))
    }

    @Test
    fun `initialExtractHeaders - URL awal http membuang kredensial, https mempertahankannya`() {
        // Issue #1964: hop pertama http polos tak boleh membawa
        // Cookie/Authorization user; header standar tetap jalan.
        val http = SocialMediaExtractor.initialExtractHeaders(
            "http://www.facebook.com/watch?v=1",
            mapOf(
                "Cookie" to "s=1", "Authorization" to "Bearer x",
                "X-Api-Key" to "k", "User-Agent" to "UA"
            )
        )
        assertFalse(http.containsKey("Cookie"))
        assertFalse(http.containsKey("Authorization"))
        assertFalse(http.containsKey("X-Api-Key"))
        assertEquals("UA", http["User-Agent"])
        // https: kredensial tetap terkirim.
        val https = SocialMediaExtractor.initialExtractHeaders(
            "https://www.facebook.com/watch?v=1",
            mapOf("Cookie" to "s=1", "User-Agent" to "UA")
        )
        assertEquals("s=1", https["Cookie"])
        assertEquals("UA", https["User-Agent"])
        // Skema huruf besar tetap dikenali; URL rusak tak diubah
        // (koneksi gagal sendiri sebelum header apa pun terkirim).
        val upper = SocialMediaExtractor.initialExtractHeaders(
            "HTTP://a.com/x",
            mapOf("Cookie" to "s=1")
        )
        assertTrue(upper.isEmpty())
        val broken = SocialMediaExtractor.initialExtractHeaders(
            "bukan url",
            mapOf("Cookie" to "s=1")
        )
        assertEquals("s=1", broken["Cookie"])
        // Port non-standar: kredensial tak ikut walau https (#2600).
        val oddPort = SocialMediaExtractor.initialExtractHeaders(
            "https://www.facebook.com:8443/watch?v=1",
            mapOf("Cookie" to "s=1", "User-Agent" to "UA")
        )
        assertFalse(oddPort.containsKey("Cookie"))
        assertEquals("UA", oddPort["User-Agent"])
        val userOdd = SocialMediaExtractor.userHeadersForFetch(
            "https://www.facebook.com:8443/watch",
            mapOf("Cookie" to "s=1", "User-Agent" to "UA")
        )
        assertFalse(userOdd.containsKey("Cookie"))
        val userStd = SocialMediaExtractor.userHeadersForFetch(
            "https://www.facebook.com/watch",
            mapOf("Cookie" to "s=1")
        )
        assertEquals("s=1", userStd["Cookie"])
    }

    @Test
    fun `isJarEntrySendable - cookie https tak boleh turun ke http`() {
        // Issue #1924.
        assertFalse(SocialMediaExtractor.isJarEntrySendable(true, "http"))
        assertTrue(SocialMediaExtractor.isJarEntrySendable(true, "https"))
        assertTrue(SocialMediaExtractor.isJarEntrySendable(false, "http"))
        assertTrue(SocialMediaExtractor.isJarEntrySendable(false, "https"))
        assertFalse(SocialMediaExtractor.isJarEntrySendable(true, "HTTP"))
        // Port asal jar (issue #2636): ekspektasi port Python 1:1
        // (audit-dm-20261225-3/port-2636.py).
        assertFalse(SocialMediaExtractor.isJarEntryPortSendable("https", -1, "https", 8443))
        assertTrue(SocialMediaExtractor.isJarEntryPortSendable("https", -1, "https", -1))
        assertTrue(SocialMediaExtractor.isJarEntryPortSendable("https", 8443, "https", 8443))
        assertFalse(SocialMediaExtractor.isJarEntryPortSendable("https", 8443, "https", -1))
        assertTrue(SocialMediaExtractor.isJarEntryPortSendable("http", -1, "https", -1))
        assertFalse(SocialMediaExtractor.isJarEntryPortSendable("http", 8080, "http", -1))
        assertTrue(SocialMediaExtractor.isJarEntryPortSendable("https", 443, "https", -1))
        assertFalse(SocialMediaExtractor.isJarEntryPortSendable("ftp", -1, "https", -1))
        // Cookie Result/probe hanya https port standar.
        assertEquals("", SocialMediaExtractor.scopedResultCookies(
            "www.youtube.com", "https://www.youtube.com:8443/watch?v=x", "SID=abc"))
        assertEquals("", SocialMediaExtractor.scopedResultCookies(
            "www.youtube.com", "http://www.youtube.com/watch?v=x", "SID=abc"))
        assertEquals("", SocialMediaExtractor.probeCookiesForUrl(
            "https://www.youtube.com:8443/x", "s=1"))
    }

    @Test
    fun `isExtractCookieDeleteAllowed - hapus lintas domain dan Secure dari http ditolak`() {
        // Issue #2292.
        assertFalse(
            SocialMediaExtractor.isExtractCookieDeleteAllowed(
                "evil.example", "example.com", false, "https"
            )
        )
        assertTrue(
            SocialMediaExtractor.isExtractCookieDeleteAllowed(
                "www.example.com", "example.com", false, "https"
            )
        )
        assertFalse(
            SocialMediaExtractor.isExtractCookieDeleteAllowed(
                "sub.example.com", "example.com", true, "http"
            )
        )
        assertTrue(
            SocialMediaExtractor.isExtractCookieDeleteAllowed(
                "sub.example.com", "example.com", true, "https"
            )
        )
        assertTrue(
            SocialMediaExtractor.isExtractCookieDeleteAllowed(
                "www.example.com", null, false, "http"
            )
        )
        assertFalse(
            SocialMediaExtractor.isExtractCookieDeleteAllowed(
                "www.example.com", null, true, "http"
            )
        )
    }

    @Test
    fun `isExtractCookieStoreAllowed - Secure tak ditimpa http dan awalan ditegakkan`() {
        // Issue #2293.
        assertFalse(SocialMediaExtractor.isExtractCookieStoreAllowed(
            "session", "example.com", "/", false, true, "http"))
        assertTrue(SocialMediaExtractor.isExtractCookieStoreAllowed(
            "session", "example.com", "/", true, true, "https"))
        assertFalse(SocialMediaExtractor.isExtractCookieStoreAllowed(
            "__Host-s", "example.com", "/", true, false, "https"))
        assertTrue(SocialMediaExtractor.isExtractCookieStoreAllowed(
            "__Host-s", null, "/", true, false, "https"))
        assertFalse(SocialMediaExtractor.isExtractCookieStoreAllowed(
            "__Host-s", null, null, true, false, "https"))
        assertFalse(SocialMediaExtractor.isExtractCookieStoreAllowed(
            "__Secure-s", null, "/", false, false, "https"))
        assertFalse(SocialMediaExtractor.isExtractCookieStoreAllowed(
            "__Secure-s", null, "/", true, false, "http"))
        assertTrue(SocialMediaExtractor.isExtractCookieStoreAllowed(
            "__Secure-s", "example.com", "/", true, false, "https"))
        assertTrue(SocialMediaExtractor.isExtractCookieStoreAllowed(
            "plain", null, null, false, false, "http"))
    }

    @Test
    fun `isExtractJarEntryCapAllowed - plafon entri jar`() {
        // Issue #2296.
        assertTrue(SocialMediaExtractor.isExtractJarEntryCapAllowed(false, 255))
        assertFalse(SocialMediaExtractor.isExtractJarEntryCapAllowed(false, 256))
        assertTrue(SocialMediaExtractor.isExtractJarEntryCapAllowed(true, 256))
    }

    @Test
    fun `isExtractRedirectAllowed - hanya http dan bukan loopback`() {
        assertTrue(SocialMediaExtractor.isExtractRedirectAllowed("https://cdn.example.com/v.mp4"))
        assertFalse(SocialMediaExtractor.isExtractRedirectAllowed("http://127.0.0.1:8080/api/snapshot"))
        assertFalse(SocialMediaExtractor.isExtractRedirectAllowed("http://localhost/x"))
        assertFalse(SocialMediaExtractor.isExtractRedirectAllowed("ftp://cdn.example.com/v.mp4"))
        assertFalse(SocialMediaExtractor.isExtractRedirectAllowed("file:///etc/passwd"))
        assertFalse(SocialMediaExtractor.isExtractRedirectAllowed("bukan url"))
        // Userinfo pihak ketiga ditolak (issue #2646);
        // ekspektasi dibuktikan port Python 1:1
        // (audit-dm-20261225-3/port-2646.py).
        assertFalse(SocialMediaExtractor.isExtractRedirectAllowed(
            "https://user:pass@cdn.example.com/v.mp4"))
        assertFalse(SocialMediaExtractor.isExtractRedirectAllowed(
            "https://user@cdn.example.com/v.mp4"))
    }

    @Test
    fun `isExtractRedirectAllowed - tolak metadata dan samaran loopback`() {
        // Guard validasi redirect resolveInvidiousLatest: instance pihak ketiga
        // tak boleh mengarahkan ke metadata cloud / wildcard / loopback samaran.
        assertFalse(SocialMediaExtractor.isExtractRedirectAllowed("http://169.254.169.254/latest/meta-data/"))
        assertFalse(SocialMediaExtractor.isExtractRedirectAllowed("http://0.0.0.0/x"))
        assertFalse(SocialMediaExtractor.isExtractRedirectAllowed("http://2130706433/x"))
        assertFalse(SocialMediaExtractor.isExtractRedirectAllowed("http://127.1/x"))
        // CDN video sah tetap lolos.
        assertTrue(SocialMediaExtractor.isExtractRedirectAllowed("https://rr1---sn.googlevideo.com/videoplayback?x=1"))
        assertTrue(SocialMediaExtractor.isExtractRedirectAllowed("http://192.168.1.10/nas/film.mp4"))
    }

    @Test
    fun `isExtractRedirectAllowed - batas #1899 - loopback DOM ditolak, LAN privat tetap lolos`() {
        // Skenario issue: DOM menanam URL video loopback — gerbang
        // ekstraksi menolaknya di sini, bukan hanya engine hilir.
        assertFalse(SocialMediaExtractor.isExtractRedirectAllowed("http://127.0.0.1:8080/reboot.cgi?x=.mp4"))
        assertFalse(SocialMediaExtractor.isExtractRedirectAllowed("http://169.254.169.254/reboot.cgi?x=.mp4"))
        // URL yang sama ke LAN privat SENGAJA tetap lolos (unduhan NAS):
        // gerbang ini hanya menutup loopback/metadata, bukan LAN.
        assertTrue(SocialMediaExtractor.isExtractRedirectAllowed("http://192.168.1.1/reboot.cgi?x=.mp4"))
    }

    @Test
    fun `refererOrigin - turun ke origin saja`() {
        assertEquals(
            "https://www.youtube.com",
            SocialMediaExtractor.refererOrigin("https://www.youtube.com/watch?v=abc123")
        )
        assertEquals(
            "http://example.com:8080",
            SocialMediaExtractor.refererOrigin("http://example.com:8080/a?x=1")
        )
        // Port default tak ditulis ulang; skema aneh/sampah = null (Referer dibuang).
        assertEquals("https://example.com", SocialMediaExtractor.refererOrigin("https://example.com:443/x"))
        assertEquals(null, SocialMediaExtractor.refererOrigin("ftp://example.com/x"))
        assertEquals(null, SocialMediaExtractor.refererOrigin("bukan url"))
        assertEquals(null, SocialMediaExtractor.refererOrigin(""))
    }

    @Test
    fun `decodeUnicodeEscapes - heksa huruf kecil dan campuran terdekode`() {
        // Ekspektasi dibuktikan port Python 1:1 dari regex yang sama (7 kasus;
        // kasus unescapeJsToken terakhir inputnya terkoreksi: dua escape
        // miring sesudah "https:", bukan satu — terbukti lewat port ulang).
        assertEquals("https://a.b/c/d", SocialMediaExtractor.decodeUnicodeEscapes("https://a.b/c\\u002fd"))
        assertEquals("https://a.b/c/d", SocialMediaExtractor.decodeUnicodeEscapes("https://a.b/c\\u002Fd"))
        assertEquals("x&y", SocialMediaExtractor.decodeUnicodeEscapes("x\\u0026y"))
        assertEquals("a=b", SocialMediaExtractor.decodeUnicodeEscapes("a\\u003db"))
        assertEquals("aAb", SocialMediaExtractor.decodeUnicodeEscapes("a\\u0041b"))
        assertEquals("tetap \\u12 dan \\uzzzz", SocialMediaExtractor.decodeUnicodeEscapes("tetap \\u12 dan \\uzzzz"))
        assertEquals("https://a.b/c", SocialMediaExtractor.unescapeJsToken("https:\\u002f\\u002fa.b\\u002fc"))
    }

    @Test
    fun `unescapeJsToken - unescape token contextJSON Instagram`() {
        assertEquals(
            "https://example.com/a/b?x=1&y=2",
            SocialMediaExtractor.unescapeJsToken("https:\\/\\/example.com\\/a\\/b?x=1\\u0026y=2")
        )
        assertEquals(
            "{\"a\":\"b/c\"}",
            SocialMediaExtractor.unescapeJsToken("{\\\"a\\\":\\\"b\\/c\\\"}")
        )
        assertEquals("", SocialMediaExtractor.unescapeJsToken(""))
    }

    @Test
    fun `pickIgVariant - varian terbesar menang, seri mempertahankan pertama`() {
        // Issue #1414: ekspektasi dibuktikan port-1414.py (port 1:1).
        val base = "https://scontent.cdninstagram.com/v/t51.82787-15/123_456_789_n.jpg"
        val full = "$base?stp=dst-jpg"
        val s640 = "$base?stp=dst-jpg_s640x640"
        val s640b = "$base?stp=dst-jpg_s640x640&oh=lain"
        val s150 = "$base?stp=dst-jpg_s150x150"
        val s320 = "$base?stp=dst-jpg_s320x240"
        assertEquals(s640, SocialMediaExtractor.pickIgVariant(null, s640))
        // Bug lama: s150 yang datang belakangan menimpa s640.
        assertEquals(s640, SocialMediaExtractor.pickIgVariant(s640, s150))
        assertEquals(s640, SocialMediaExtractor.pickIgVariant(s150, s640))
        // Tanpa penanda (resolusi penuh) selalu terbesar.
        assertEquals(full, SocialMediaExtractor.pickIgVariant(full, s640))
        assertEquals(full, SocialMediaExtractor.pickIgVariant(s640, full))
        // Seri -> yang pertama dipertahankan.
        assertEquals(s640, SocialMediaExtractor.pickIgVariant(s640, s640b))
        // Luas dibandingkan, bukan sisi saja: 320x240 > 150x150.
        assertEquals(s320, SocialMediaExtractor.pickIgVariant(s150, s320))
        assertEquals(s320, SocialMediaExtractor.pickIgVariant(s320, s150))
        // Penanda dimensi absurd dinilai nol (issue #2782).
        val absurd = "$base?stp=dst-jpg_s99999999999999999999x100"
        assertEquals(0L, SocialMediaExtractor.igVariantArea(absurd))
        assertEquals(s640, SocialMediaExtractor.pickIgVariant(s640, absurd))
        assertEquals(s640, SocialMediaExtractor.pickIgVariant(absurd, s640))
    }

    @Test
    fun `igContextFileIds - kumpulkan ID media utama dan sidecar`() {
        // Issue #1568: ekspektasi dibuktikan port-1568.py (port 1:1).
        val media = org.json.JSONObject(
            """{"display_url":"https://scontent.cdninstagram.com/v/t51.82787-15/111_222_333_n.jpg",""" +
                """"edge_sidecar_to_children":{"edges":[""" +
                """{"node":{"display_url":"https://scontent.cdninstagram.com/v/t51.82787-15/444_555_666_n.jpg"}},""" +
                """{"node":{"video_url":"https://scontent.cdninstagram.com/v/t50.2886-16/777_888_999_n.mp4",""" +
                """"display_url":"https://scontent.cdninstagram.com/v/t51.82787-15/777_888_999_n.jpg"}}]}}"""
        )
        assertEquals(
            setOf("111_222_333", "444_555_666", "777_888_999"),
            SocialMediaExtractor.igContextFileIds(media)
        )
    }

    @Test
    fun `extractAllDisplayUrlsFromPage - dibatasi ID konteks post`() {
        // Issue #1568: ekspektasi dibuktikan port-1568.py (port 1:1).
        val a = "https://scontent.cdninstagram.com/v/t51.82787-15/111_222_333_n.jpg"
        val b = "https://scontent.cdninstagram.com/v/t51.82787-15/444_555_666_n.jpg"
        val asing = "https://scontent.cdninstagram.com/v/t51.82787-15/999_000_111_n.jpg"
        val html = "x \"$a\" y \"$asing\" z \"$b\" w"
        // Tanpa konteks: semua URL halaman (perilaku lama).
        assertEquals(listOf(a, asing, b), SocialMediaExtractor.extractAllDisplayUrlsFromPage(html))
        // Dengan konteks post: foto milik kiriman lain gugur.
        assertEquals(
            listOf(a, b),
            SocialMediaExtractor.extractAllDisplayUrlsFromPage(
                html, setOf("111_222_333", "444_555_666")
            )
        )
        // Irisan kosong (bentuk ID tak sejajar): daftar penuh dipertahankan.
        assertEquals(
            listOf(a, asing, b),
            SocialMediaExtractor.extractAllDisplayUrlsFromPage(html, setOf("000_000_000"))
        )
    }

    @Test
    fun `pemindai linear extractor setara regex lama (issue 3000)`() {
        // Ekspektasi dibuktikan port Python 1:1 terhadap regex
        // lama (port-util-maraton9.py), termasuk awal https
        // rapat yang dulu memindai ulang jendela per awal gagal.
        assertEquals(
            listOf("https://cdn.x/v.mp4?tok=1", "https://a.b/c.m3u8"),
            SocialMediaExtractor.scanGenericMediaUrls(
                "<a href=\"https://cdn.x/v.mp4?tok=1\">x</a> " +
                    "https://a.b/c.m3u8 y", 99
            )
        )
        assertEquals(
            emptyList<String>(),
            SocialMediaExtractor.scanGenericMediaUrls(
                "https://".repeat(20000), 99
            )
        )
        assertEquals(
            1,
            SocialMediaExtractor.scanGenericMediaUrls(
                "https://".repeat(200) + "x.mp4", 99
            ).size
        )
        assertEquals(
            listOf(
                "https://scontent.cdninstagram.com/v/x.jpg?oh=1",
                "https://scontent.fbcdn.net/y.png"
            ),
            SocialMediaExtractor.scanIgImageUrls(
                "\"https://scontent.cdninstagram.com/v/x.jpg?oh=1\" " +
                    "\"https://scontent.fbcdn.net/y.png\""
            )
        )
        assertEquals(
            emptyList<String>(),
            SocialMediaExtractor.scanIgImageUrls("https://".repeat(20000))
        )
        // Pola jahat issue #3033: scontent di luar jangkauan
        // semua awal https dan ekstensi rapat tak pernah cocok;
        // cache best/witness membuat kerja per char konstan
        // kecil (port Python: 125 operasi lawan 1.999.500 lama).
        assertEquals(
            emptyList<String>(),
            SocialMediaExtractor.scanIgImageUrls(
                "https://".repeat(125) + "a".repeat(2008) +
                    "scontent".repeat(124) + ".jpg".repeat(600)
            )
        )
        // Awal skema paling awal yang punya saksi tetap menang.
        assertEquals(
            listOf("https://x/ https://scontent.cdn/y.jpg"),
            SocialMediaExtractor.scanIgImageUrls(
                "\"https://x/ https://scontent.cdn/y.jpg\""
            )
        )
        // Kemunculan player response tak sah pertama dilewati,
        // kurung di dalam string dihormati, marker berulang
        // tanpa penutup berhenti linear dengan null.
        assertEquals(
            "{\"a\":{\"b\":\"} \"}}".replace("} ", "}"),
            SocialMediaExtractor.extractBalancedPlayerResponse(
                "ytInitialPlayerResponseFoo = {\"x\":1}; " +
                    "ytInitialPlayerResponse = " +
                    "{\"a\":{\"b\":\"} \"}}; var z".replace("} ", "}")
            )
        )
        assertEquals(
            null,
            SocialMediaExtractor.extractBalancedPlayerResponse(
                "ytInitialPlayerResponse = {".repeat(5000)
            )
        )
        // Scanner judul linear (issue #3066): pola awal rapat
        // tanpa penutup sah berhenti linear dengan null, dan
        // semantik regex lama dipertahankan (apostrof utuh,
        // tag kosong menyeberang ke penutup berikutnya).
        assertEquals(
            null,
            SocialMediaExtractor.extractSetVideoTitle(
                "setVideoTitle('".repeat(8000) + "a".repeat(3000)
            )
        )
        assertEquals(
            null,
            SocialMediaExtractor.extractTitleTag("<title>".repeat(8000))
        )
        assertEquals(
            "It's ok",
            SocialMediaExtractor.extractSetVideoTitle(
                "setVideoTitle('It's ok');"
            )
        )
        assertEquals(
            "</title><title>X",
            SocialMediaExtractor.extractTitleTag(
                "<title></title><title>X</title>"
            )
        )
    }

    @Test
    fun `extractAllDisplayUrlsFromPage - plafon konstruksi dan ID konteks (issue 2603)`() {
        // Ratusan URL distinct: hasil tetap 20 pertama; ID konteks
        // yang muncul sesudah plafon distinct tetap diterima.
        val urls = (0 until 500).map {
            "https://scontent.cdninstagram.com/v/t51.82787-15/${1000 + it}_222_333_n.jpg"
        }
        val target =
            "https://scontent.cdninstagram.com/v/t51.82787-15/777_888_999_n.jpg"
        val html = (urls + target).joinToString(" ") { "\"$it\"" }
        assertEquals(
            urls.take(20),
            SocialMediaExtractor.extractAllDisplayUrlsFromPage(html)
        )
        assertEquals(
            listOf(target),
            SocialMediaExtractor.extractAllDisplayUrlsFromPage(
                html, setOf("777_888_999")
            )
        )
    }

    @Test
    fun `extractAllDisplayUrlsFromPage - URL dengan query panjang tetap terekstrak (issue 1874)`() {
        // Batas segmen 2000 jauh di atas query URL gambar nyata: URL
        // dengan query ~1500 karakter tetap cocok penuh (bukan terpotong
        // di tengah query sehingga gagal validasi/403).
        val url = "https://scontent.cdninstagram.com/v/t51.82787-15/111_222_333_n.jpg?stp=dst-jpg&" + "a".repeat(1500)
        val html = "x \"$url\" y"
        assertEquals(listOf(url), SocialMediaExtractor.extractAllDisplayUrlsFromPage(html))
    }

    @Test
    fun `scanEscapedJsString - berhenti di kutip tak ter-escape`() {
        // Bentuk format 2: contextJSON = "{...JSON ter-escape...}".
        // Ekspektasi dibuktikan port 1:1 sebelum uji ditulis.
        val html = "contextJSON = \"{\\\"gql_data\\\":{\\\"x\\\":1}}\""
        val start = html.indexOf("= \"") + 3
        val raw = SocialMediaExtractor.scanEscapedJsString(html, start)
        assertEquals("{\\\"gql_data\\\":{\\\"x\\\":1}}", raw)
        // Token hasil pindai lolos unescape + parse JSON sungguhan.
        val obj = JSONObject(SocialMediaExtractor.unescapeJsToken(raw!!))
        assertEquals(1, obj.getJSONObject("gql_data").getInt("x"))
        // String tak berujung -> null, bukan potongan paksa.
        assertNull(SocialMediaExtractor.scanEscapedJsString("\"{\\\"a", 1))
        // Kutip sesudah backslash ganda tetap penutup (semantik JS).
        assertEquals("a\\\\", SocialMediaExtractor.scanEscapedJsString("\"a\\\\\"b\"", 1))
    }

    @Test
    fun `extractContextJson - kecocokan locator kedua dicoba bila yang pertama bukan JSON`() {
        // Ekspektasi dibuktikan port 1:1 sebelum uji ditulis (issue #652):
        // perilaku lama (kecocokan pertama saja) menghasilkan null untuk
        // dua kasus pertama; iterasi semua kecocokan menemukan medianya.
        // "token" polos lebih dulu, token asli (format 3) di kecocokan kedua.
        val htmlA = "\"token\": \"a1b2c3d4\" x \"token\": \"{\\\"gql_data\\\":{\\\"shortcode_media\\\":{\\\"id\\\":\\\"42\\\"}}}\""
        assertEquals("42", SocialMediaExtractor.extractContextJson(htmlA)?.getString("id"))
        // contextJSON polos lebih dulu, assignment asli (format 2) kedua.
        val htmlB = "contextJSON = \"bukan json\"; contextJSON = \"{\\\"context\\\":{\\\"media\\\":{\\\"id\\\":\\\"7\\\"}}}\""
        assertEquals("7", SocialMediaExtractor.extractContextJson(htmlB)?.getString("id"))
        // Kontrol: token tunggal tetap ditemukan seperti sebelumnya.
        val htmlC = "\"token\": \"{\\\"gql_data\\\":{\\\"shortcode_media\\\":{\\\"id\\\":\\\"9\\\"}}}\""
        assertEquals("9", SocialMediaExtractor.extractContextJson(htmlC)?.getString("id"))
        // Tak ada token yang parse -> null, bukan potongan paksa.
        assertNull(SocialMediaExtractor.extractContextJson("\"token\": \"a1b2c3d4\""))
    }

    /** Bangun cuplikan format 1 (embed) dari JSON polos: escape seperti halaman. */
    private fun embedSnippet(json: String): String =
        "\"contextJSON\":\"" + json.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

    @Test
    fun `extractContextJson - format 1 mencoba kemunculan berikutnya bila yang pertama gagal`() {
        // Ekspektasi dibuktikan port 1:1 sebelum uji ditulis (issue #666):
        // perilaku lama (kemunculan pertama saja) menghasilkan null untuk
        // tiga kasus pertama; iterasi semua kemunculan menemukan medianya.
        val validGql = """{"gql_data":{"shortcode_media":{"id":"55"}}}"""
        val validCtx = """{"context":{"media":{"id":"77"}}}"""
        // Blob rusak lebih dulu, payload asli kedua.
        val htmlA = embedSnippet("{bukan json") + " filler " + embedSnippet(validGql)
        assertEquals("55", SocialMediaExtractor.extractContextJson(htmlA)?.getString("id"))
        // Blob valid tapi tanpa media lebih dulu, varian context kedua.
        val htmlB = embedSnippet("""{"gql_data":{}}""") + " x " + embedSnippet(validCtx)
        assertEquals("77", SocialMediaExtractor.extractContextJson(htmlB)?.getString("id"))
        // Token kosong lebih dulu tidak menggantungkan loop.
        val htmlC = "\"contextJSON\":\"\" y " + embedSnippet(validGql)
        assertEquals("55", SocialMediaExtractor.extractContextJson(htmlC)?.getString("id"))
        // Kontrol: kemunculan tunggal tetap ditemukan seperti sebelumnya.
        assertEquals("55", SocialMediaExtractor.extractContextJson(embedSnippet(validGql))?.getString("id"))
        // Semua kemunculan gagal -> null.
        assertNull(SocialMediaExtractor.extractContextJson(embedSnippet("{rusak")))
    }

    @Test
    fun `extractContextJson - kandidat token banyak tetap terbatas dan valid ditemukan`() {
        // Issue #2295: kandidat tak terbatas membuat parse kuadratik;
        // plafon kandidat/anggaran pindai tak boleh membuang token
        // sah yang masih dalam batas wajar.
        val decoys = "\"token\": \"bukan json\" ".repeat(20)
        val html = decoys +
            "\"token\": \"{\\\"gql_data\\\":{\\\"shortcode_media\\\":{\\\"id\\\":\\\"42\\\"}}}\""
        assertEquals("42", SocialMediaExtractor.extractContextJson(html)?.getString("id"))
        // Pindai berplafon: penutup di luar plafon = null.
        assertNull(SocialMediaExtractor.scanEscapedJsString("\"abcdef\"", 1, 3))
        assertEquals("abc", SocialMediaExtractor.scanEscapedJsString("\"abc\"", 1, 3))
    }

    @Test
    fun `isSocialMediaUrl - URL kosong dan bukan HTTP`() {
        assertFalse(SocialMediaExtractor.isSocialMediaUrl(""))
        assertFalse(SocialMediaExtractor.isSocialMediaUrl("ftp://youtube.com/watch"))
        assertFalse(SocialMediaExtractor.isSocialMediaUrl("file:///etc/passwd"))
    }

    @Test
    fun `isSocialMediaUrl - Google Drive hanya link berkas`() {
        assertTrue(SocialMediaExtractor.isSocialMediaUrl(
            "https://drive.google.com/file/d/1BxiMVs0XRA5nFMdKvBdBZjgmUUqptlbs/view?usp=sharing"
        ))
        assertTrue(SocialMediaExtractor.isSocialMediaUrl(
            "https://drive.google.com/open?id=1BxiMVs0XRA5nFMdKvBdBZjgmUUqptlbs"
        ))
        assertTrue(SocialMediaExtractor.isSocialMediaUrl(
            "https://drive.google.com/uc?id=1BxiMVs0XRA5nFMdKvBdBZjgmUUqptlbs&export=download"
        ))
        // Bentuk multi-akun /drive/u/<n>/ dari UI Drive (#243).
        assertTrue(SocialMediaExtractor.isSocialMediaUrl(
            "https://drive.google.com/drive/u/0/file/d/1BxiMVs0XRA5nFMdKvBdBZjgmUUqptlbs/view?usp=sharing"
        ))
        assertTrue(SocialMediaExtractor.isSocialMediaUrl(
            "https://drive.google.com/drive/u/12/open?id=1BxiMVs0XRA5nFMdKvBdBZjgmUUqptlbs"
        ))
        // Link folder dan beranda Drive bukan unduhan berkas.
        assertFalse(SocialMediaExtractor.isSocialMediaUrl(
            "https://drive.google.com/drive/folders/1BxiMVs0XRA5nFMdKvBdBZjgmUUqptlbs"
        ))
        assertFalse(SocialMediaExtractor.isSocialMediaUrl(
            "https://drive.google.com/drive/u/0/folders/1BxiMVs0XRA5nFMdKvBdBZjgmUUqptlbs"
        ))
        assertFalse(SocialMediaExtractor.isSocialMediaUrl("https://drive.google.com/"))
        // Domain mirip tidak boleh lolos.
        assertFalse(SocialMediaExtractor.isSocialMediaUrl(
            "https://drive.google.com.evil.com/file/d/1BxiMVs0XRA5nFMdKvBdBZjgmUUqptlbs/view"
        ))
        assertFalse(SocialMediaExtractor.isSocialMediaUrl(
            "https://notdrive.google.com/file/d/1BxiMVs0XRA5nFMdKvBdBZjgmUUqptlbs/view"
        ))
    }

    @Test
    fun `parseDriveFileId - tiga bentuk link berbagi`() {
        val id = "1BxiMVs0XRA5nFMdKvBdBZjgmUUqptlbs"
        assertEquals(id, SocialMediaExtractor.parseDriveFileId(
            "https://drive.google.com/file/d/$id/view?usp=sharing"))
        assertEquals(id, SocialMediaExtractor.parseDriveFileId(
            "https://drive.google.com/open?id=$id"))
        assertEquals(id, SocialMediaExtractor.parseDriveFileId(
            "https://drive.google.com/uc?id=$id&export=download"))
        assertEquals(id, SocialMediaExtractor.parseDriveFileId(
            "https://drive.google.com/drive/u/0/file/d/$id/view?usp=sharing"))
        assertEquals(null, SocialMediaExtractor.parseDriveFileId(
            "https://drive.google.com/drive/folders/$id"))
        assertEquals(null, SocialMediaExtractor.parseDriveFileId(
            "https://drive.google.com/file/d/pendek/view"))
    }

    @Test
    fun `driveDownloadUrl - URL awal unduh Drive`() {
        assertEquals(
            "https://drive.google.com/uc?export=download&id=1BxiMVs0XRA5nFMdKvBdBZjgmUUqptlbs",
            SocialMediaExtractor.driveDownloadUrl("1BxiMVs0XRA5nFMdKvBdBZjgmUUqptlbs")
        )
    }

    @Test
    fun `parseDriveConfirmUrl - rakit URL dari form halaman perantara`() {
        val html = """
            <form id="download-form" action="https://drive.usercontent.google.com/download" method="get">
            <input type="hidden" name="id" value="1BxiMVs0XRA5nFMdKvBdBZjgmUUqptlbs">
            <input type="hidden" name="export" value="download">
            <input type="hidden" name="confirm" value="t">
            <input type="hidden" name="uuid" value="12345678-1234-1234-1234-123456789abc">
            </form>
        """.trimIndent()
        val expected = "https://drive.usercontent.google.com/download" +
            "?id=1BxiMVs0XRA5nFMdKvBdBZjgmUUqptlbs&export=download&confirm=t" +
            "&uuid=12345678-1234-1234-1234-123456789abc"
        assertEquals(expected, SocialMediaExtractor.parseDriveConfirmUrl(html))
        // Urutan atribut value-sebelum-name tetap terbaca.
        val swapped = html.replace(
            "name=\"uuid\" value=\"12345678-1234-1234-1234-123456789abc\"",
            "value=\"12345678-1234-1234-1234-123456789abc\" name=\"uuid\""
        )
        assertEquals(expected, SocialMediaExtractor.parseDriveConfirmUrl(swapped))
        // Issue #2905: entitas HTML nilai field di-decode sebelum
        // encode query; duplikat field dimenangkan pertama.
        val entity = html
            .replace(
                "12345678-1234-1234-1234-123456789abc",
                "abc&amp;def&#38;ghi"
            )
            .replace(
                "</form>",
                "<input type=\"hidden\" name=\"uuid\" value=\"PENIMPA\"></form>"
            )
        assertEquals(
            expected.replace(
                "uuid=12345678-1234-1234-1234-123456789abc",
                "uuid=abc%26def%26ghi"
            ),
            SocialMediaExtractor.parseDriveConfirmUrl(entity)
        )
        assertEquals("&amp;", SocialMediaExtractor.decodeHtmlEntities("&amp;amp;"))
        // Form asing lebih dulu di dokumen tidak membuat menyerah, dan
        // field asing bernama sama di luar form unduh tidak mencemari (#247).
        val decoy = "<form action=\"https://example.com/search\">" +
            "<input name=\"id\" value=\"JAHAT\"></form>" + html +
            "<input name=\"id\" value=\"JAHAT2\">"
        assertEquals(expected, SocialMediaExtractor.parseDriveConfirmUrl(decoy))
        // Action berfragmen (#324): query ditempel SEBELUM '#',
        // bukan sesudah fragmen (server tak akan menerimanya).
        val frag = html.replace(
            "action=\"https://drive.usercontent.google.com/download\"",
            "action=\"https://drive.usercontent.google.com/download#frag\""
        )
        assertEquals(
            expected + "#frag",
            SocialMediaExtractor.parseDriveConfirmUrl(frag)
        )
        // Halaman kuota habis / tanpa form unduh = null.
        assertEquals(null, SocialMediaExtractor.parseDriveConfirmUrl(
            "<html><body>Too many users have viewed this file</body></html>"))
        // Form tanpa uuid tidak lengkap = null.
        assertEquals(null, SocialMediaExtractor.parseDriveConfirmUrl(
            html.replace("name=\"uuid\"", "name=\"bukanuuid\"")))
    }

    @Test
    fun `parseDriveConfirmUrl - form tak lengkap pertama dilewati`() {
        // Form unduh pertama yang field-nya tak lengkap tidak boleh
        // menggugurkan form unduh sah sesudahnya (#284).
        val good = """
            <form id="download-form" action="https://drive.usercontent.google.com/download" method="get">
            <input type="hidden" name="id" value="FILEID">
            <input type="hidden" name="export" value="download">
            <input type="hidden" name="uuid" value="UUID-1">
            </form>
        """.trimIndent()
        val incomplete = """
            <form action="https://drive.usercontent.google.com/download" method="get">
            <input type="hidden" name="id" value="FILEID">
            </form>
        """.trimIndent()
        assertEquals(
            "https://drive.usercontent.google.com/download?id=FILEID&export=download&uuid=UUID-1",
            SocialMediaExtractor.parseDriveConfirmUrl(incomplete + good)
        )
        // Action yang sudah membawa query digabung dengan &, bukan ? kedua.
        assertEquals(
            "https://drive.usercontent.google.com/download?at=xyz&id=FILEID&export=download&uuid=UUID-1",
            SocialMediaExtractor.parseDriveConfirmUrl(
                good.replace("/download\"", "/download?at=xyz\"")
            )
        )
    }

    @Test
    fun `parseDriveConfirmUrl - action menipu ditolak, form sah sesudahnya tetap dipakai`() {
        // #1633: cek substring lama menerima action yang menempelkan
        // "usercontent.google.com/download" di path/query host lain.
        fun form(action: String) = """
            <form action="$action" method="get">
            <input type="hidden" name="id" value="FILEID">
            <input type="hidden" name="export" value="download">
            <input type="hidden" name="uuid" value="UUID-1">
            </form>
        """.trimIndent()
        val good = form("https://drive.usercontent.google.com/download")
        // Host asing dengan path menipu.
        assertEquals(null, SocialMediaExtractor.parseDriveConfirmUrl(
            form("https://evil.example/usercontent.google.com/download?x=1")))
        // Loopback dengan path menipu.
        assertEquals(null, SocialMediaExtractor.parseDriveConfirmUrl(
            form("http://127.0.0.1/usercontent.google.com/download?id=x")))
        // Subdomain menipu (host berakhiran domain sah).
        assertEquals(null, SocialMediaExtractor.parseDriveConfirmUrl(
            form("https://drive.usercontent.google.com.evil.example/download")))
        // Path bukan /download persis.
        assertEquals(null, SocialMediaExtractor.parseDriveConfirmUrl(
            form("https://drive.usercontent.google.com/download/evil")))
        assertEquals(null, SocialMediaExtractor.parseDriveConfirmUrl(
            form("https://drive.usercontent.google.com/downloadx")))
        // Action relatif (bukan URL absolut) ditolak fail-closed.
        assertEquals(null, SocialMediaExtractor.parseDriveConfirmUrl(
            form("/download")))
        // Form menipu lebih dulu tidak menggugurkan form sah sesudahnya.
        assertEquals(
            "https://drive.usercontent.google.com/download?id=FILEID&export=download&uuid=UUID-1",
            SocialMediaExtractor.parseDriveConfirmUrl(
                form("https://evil.example/usercontent.google.com/download") + good)
        )
        // Predikatnya sendiri (issue #2846): hanya https port
        // standar tanpa userinfo yang lolos.
        assertEquals(false, SocialMediaExtractor.isDriveConfirmAction(
            "http://drive.usercontent.google.com/download?at=xyz"))
        assertEquals(true, SocialMediaExtractor.isDriveConfirmAction(
            "https://DRIVE.USERCONTENT.GOOGLE.COM/download"))
        assertEquals(true, SocialMediaExtractor.isDriveConfirmAction(
            "https://drive.usercontent.google.com:443/download"))
        assertEquals(false, SocialMediaExtractor.isDriveConfirmAction(
            "https://user@drive.usercontent.google.com/download"))
        assertEquals(false, SocialMediaExtractor.isDriveConfirmAction(
            "https://drive.usercontent.google.com:8443/download"))
        assertEquals(false, SocialMediaExtractor.isDriveConfirmAction(
            "https://drive.usercontent.google.com/dl#frag"))
    }

    @Test
    fun `driveConfirmFormBlocks - plafon percobaan, bukan hanya kecocokan (issue 2941)`() {
        // Banyak form tanpa penutup: pemindaian berhenti sesudah 64
        // percobaan, bukan memindai ulang badan 16.384 char dari
        // tiap posisi "<form" (kuadratik regex lama).
        val unit = "<form action=\"https://drive.usercontent.google.com/download\">"
        assertEquals(emptyList<Pair<String, String>>(),
            SocialMediaExtractor.driveConfirmFormBlocks(unit.repeat(5000)))
        assertEquals(null, SocialMediaExtractor.parseDriveConfirmUrl(unit.repeat(5000)))
        // Bentuk realistis tetap setara regex lama: form tertutup,
        // form tanpa penutup di akhir dokumen, form tanpa action
        // dilewati, badan kelewat besar dilewati ke form berikutnya.
        assertEquals(
            listOf("https://a/b" to "isi", "https://c/d" to "tanpa tutup"),
            SocialMediaExtractor.driveConfirmFormBlocks(
                "<form action=\"https://a/b\">isi</form>" +
                    "<form>tanpa action</form>" +
                    "<FORM ACTION=\"https://c/d\">tanpa tutup"
            )
        )
        assertEquals(
            listOf("https://c/d" to "ok"),
            SocialMediaExtractor.driveConfirmFormBlocks(
                "<form action=\"https://a/b\">" + "x".repeat(20000) +
                    "</form><form action=\"https://c/d\">ok</form>"
            )
        )
    }

    @Test
    fun `driveConfirmFormBlocks - form palsu tak menghabiskan plafon (issue 3003)`() {
        // Ekspektasi dibuktikan port Python 1:1
        // (port-util-maraton9.py).
        val good = "<form action=\"https://drive.usercontent.google.com/download\">" +
            "<input name=\"id\" value=\"1\"></form>"
        assertEquals(
            "https://drive.usercontent.google.com/download",
            SocialMediaExtractor.driveConfirmFormBlocks(
                "<!-- <form --> ".repeat(64) + good
            ).first().first
        )
        assertEquals(
            "https://drive.usercontent.google.com/download",
            SocialMediaExtractor.driveConfirmFormBlocks(
                "<script>var x='<form action=\"https://evil/\">';</script>"
                    .repeat(64) + good
            ).first().first
        )
        assertEquals(
            "https://drive.usercontent.google.com/download",
            SocialMediaExtractor.driveConfirmFormBlocks(
                "<div title=\"<form action=x>\"></div>".repeat(64) + good
            ).first().first
        )
        assertEquals(
            emptyList<Pair<String, String>>(),
            SocialMediaExtractor.driveConfirmFormBlocks(
                "<formx action=\"https://drive.usercontent.google.com/download\">" +
                    "</formx>"
            )
        )
    }

    @Test
    fun `youtubeFallbackRaceCapMs - cap balapan dari sisa anggaran total`() {
        // #1634: sisa besar dibatasi anggaran balapan sendiri (20 dtk).
        assertEquals(20_000L, SocialMediaExtractor.youtubeFallbackRaceCapMs(0L))
        assertEquals(20_000L, SocialMediaExtractor.youtubeFallbackRaceCapMs(30_000L))
        // Sisa di bawah anggaran balapan dipakai apa adanya (60-45-4).
        assertEquals(11_000L, SocialMediaExtractor.youtubeFallbackRaceCapMs(45_000L))
        // Sisa habis / negatif = jangan jalankan balapan (hasilnya pasti
        // dibuang timeout luar, #1525).
        assertEquals(0L, SocialMediaExtractor.youtubeFallbackRaceCapMs(56_000L))
        assertEquals(0L, SocialMediaExtractor.youtubeFallbackRaceCapMs(59_000L))
        assertEquals(0L, SocialMediaExtractor.youtubeFallbackRaceCapMs(70_000L))
    }

    @Test
    fun `parseDriveDisplayName - nama dari halaman perantara`() {
        val html = """<span class="uc-name-size"><a href="/open?id=x">My Video.mp4</a> (700M)</span>"""
        assertEquals("My Video.mp4", SocialMediaExtractor.parseDriveDisplayName(html))
        assertEquals(null, SocialMediaExtractor.parseDriveDisplayName("<html></html>"))
    }

    @Test
    fun `isSocialMediaUrl - URL pembungkus berisi teks platform ditolak`() {
        // Host sebenarnya evil.example; teks platform hanya di query (#245).
        assertFalse(SocialMediaExtractor.isSocialMediaUrl(
            "https://evil.example/?next=https://www.facebook.com/watch/?v=1020806507787076"))
        assertFalse(SocialMediaExtractor.isSocialMediaUrl(
            "https://evil.example/?u=https://www.tiktok.com/@user/video/7123456789"))
        assertFalse(SocialMediaExtractor.isSocialMediaUrl(
            "https://evil.example/?u=https://drive.google.com/file/d/1BxiMVs0XRA5nFMdKvBdBZjgmUUqptlbs/view"))
        assertFalse(SocialMediaExtractor.isSocialMediaUrl(
            "https://evil.example/?u=https://x.com/user/status/1234567890"))
    }

    @Test
    fun `isSocialMediaUrl - Facebook halaman video, reel, dan share`() {
        assertTrue(SocialMediaExtractor.isSocialMediaUrl(
            "https://www.facebook.com/watch/?v=1020806507787076"))
        assertTrue(SocialMediaExtractor.isSocialMediaUrl(
            "https://www.facebook.com/somepage/videos/1020806507787076/"))
        assertTrue(SocialMediaExtractor.isSocialMediaUrl(
            "https://www.facebook.com/reel/1020806507787076"))
        assertTrue(SocialMediaExtractor.isSocialMediaUrl("https://fb.watch/abcDEF123/"))
        assertTrue(SocialMediaExtractor.isSocialMediaUrl(
            "https://m.facebook.com/watch/?v=1020806507787076"))
        // Domain mirip tidak boleh lolos.
        assertFalse(SocialMediaExtractor.isSocialMediaUrl(
            "https://facebook.com.evil.com/watch/?v=1020806507787076"))
        assertFalse(SocialMediaExtractor.isSocialMediaUrl(
            "https://notfacebook.com/watch/?v=1020806507787076"))
    }

    @Test
    fun `parseFacebookVideoId - dari URL dan JSON halaman`() {
        val id = "1020806507787076"
        assertEquals(id, SocialMediaExtractor.parseFacebookVideoId(
            "https://www.facebook.com/watch/?v=$id", ""))
        assertEquals(id, SocialMediaExtractor.parseFacebookVideoId(
            "https://www.facebook.com/somepage/videos/$id/", ""))
        assertEquals(id, SocialMediaExtractor.parseFacebookVideoId(
            "https://www.facebook.com/reel/$id", ""))
        assertEquals(id, SocialMediaExtractor.parseFacebookVideoId(
            "https://www.facebook.com/share/v/abcDEF123/",
            "{\"video_id\":\"$id\"}"))
        assertEquals(null, SocialMediaExtractor.parseFacebookVideoId(
            "https://www.facebook.com/share/v/abcDEF123/", ""))
    }

    @Test
    fun `id facebook dan drive raksasa ditolak utuh (issue 2556)`() {
        val hugeDigits = "9".repeat(3000)
        assertEquals(null, SocialMediaExtractor.parseFacebookVideoId(
            "https://www.facebook.com/watch?v=$hugeDigits", ""))
        assertEquals(null, SocialMediaExtractor.parseFacebookVideoId(
            "https://www.facebook.com/page/videos/$hugeDigits", ""))
        assertEquals(null, SocialMediaExtractor.parseFacebookVideoId(
            "https://www.facebook.com/share/v/abc/",
            "{\"video_id\":\"$hugeDigits\"}"))
        val hugeDrive = "A".repeat(3000)
        assertEquals(null, SocialMediaExtractor.parseDriveFileId(
            "https://drive.google.com/file/d/$hugeDrive/view"))
        assertEquals(null, SocialMediaExtractor.parseDriveFileId(
            "https://drive.google.com/open?id=$hugeDrive"))
        // ID sah di bawah plafon tetap dikenali.
        assertEquals("1020806507787076", SocialMediaExtractor.parseFacebookVideoId(
            "https://www.facebook.com/watch?v=1020806507787076", ""))
    }

    @Test
    fun `parseFacebookPage - browser native HD dan SD ter-unescaping`() {
        val html = """{"require":[["VideoPlayer","video_id":"1020806507787076"]],"video":{"browser_native_hd_url":"https:\/\/video-jkt-1.xx.fbcdn.net\/o1\/v\/t2\/hd.mp4?_nc_cat=108\u0026oe=66F0","browser_native_sd_url":"https:\/\/video-jkt-1.xx.fbcdn.net\/o1\/v\/t2\/sd.mp4?_nc_cat=108\u0026oe=66F0"},"pad":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"}"""
        val options = SocialMediaExtractor.parseFacebookPage(html, "1020806507787076", "c_user=1")
        // Henti-dini HD (issue #1439): begitu HD ditemukan, lintasan SD
        // tak lagi dipindai — daftar hanya berisi HD.
        assertEquals(1, options.size)
        assertEquals(
            "https://video-jkt-1.xx.fbcdn.net/o1/v/t2/hd.mp4?_nc_cat=108&oe=66F0",
            options[0].directUrl
        )
        assertEquals("HD", options[0].quality)
        // Nama memuat label kualitas sejak issue #1523.
        assertEquals("Facebook_1020806507787076_HD.mp4", options[0].fileName)
        // #1928 (pola #1871): hasil ke fbcdn.net (host asing) tidak
        // lagi membawa cookie sesi.
        assertEquals("", options[0].cookies)
        // Unescape SD tetap terverifikasi lewat halaman SD-saja.
        // Pad dibuat cukup panjang agar halaman lolos penjaga produksi
        // html.length < 200 (halaman pendek ditolak): dengan pad 64
        // halaman ini hanya 184 karakter dan parser sah menolaknya
        // sebelum sempat memindai SD.
        val sdOnly = """{"video":{"browser_native_sd_url":"https:\/\/video-jkt-1.xx.fbcdn.net\/o1\/v\/t2\/sd.mp4?_nc_cat=108&oe=66F0"},"pad":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"}"""
        val sdOptions = SocialMediaExtractor.parseFacebookPage(sdOnly, "1020806507787076", "")
        assertEquals(1, sdOptions.size)
        assertEquals(
            "https://video-jkt-1.xx.fbcdn.net/o1/v/t2/sd.mp4?_nc_cat=108&oe=66F0",
            sdOptions[0].directUrl
        )
        assertEquals("SD", sdOptions[0].quality)
        assertEquals("Facebook_1020806507787076_SD.mp4", sdOptions[0].fileName)
        // Halaman hanya berisi redirect lookaside = tidak ada media sah.
        val lookasideOnly = """{"u":"https://lookaside.fbsbx.com/lookaside/crawler/media/?media_id=1020806507787076","pad":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"}"""
        assertTrue(SocialMediaExtractor.parseFacebookPage(lookasideOnly, "1", "").isEmpty())
        // Halaman terlalu pendek ditolak.
        assertTrue(SocialMediaExtractor.parseFacebookPage("{}", "1", "").isEmpty())
        // Entri invalid menagih plafon periksa (issue #2702):
        // 250 hd_src tak sah sebelum yang sah membuat lintasan
        // terstruktur berhenti; yang tersisa hanya fallback
        // generik berlabel SD, bukan HD terstruktur.
        val flooded = "{\"pad\":\"" + "a".repeat(200) + "\"," +
            (1..250).joinToString(",") { "\"hd_src\":\"x\"" } +
            ",\"hd_src\":\"https://video.xx.fbcdn.net/o1/hd.mp4?_nc_cat=108\"}"
        val floodedOptions = SocialMediaExtractor.parseFacebookPage(flooded, "1", "")
        assertTrue(floodedOptions.none { it.quality == "HD" })
    }

    @Test
    fun `parsePornhubPage - fallback generik tak membawa cookie sesi`() {
        // #1635: sumber terstruktur membawa cookie; fallback regex
        // generik (iklan/pihak ketiga di HTML mentah) tidak.
        val cookies = "session=abc123"
        val structured = "<html><head><title>Clip - Pornhub.com</title></head><body><script>" +
            "{\"mediaDefinitions\":[{\"videoUrl\":\"https://cdn.pornhub.com/a.mp4\",\"quality\":\"720\"}]}" +
            "</script></body></html>"
        val opts = SocialMediaExtractor.parsePornhubPage(structured, cookies)
        assertEquals(1, opts.size)
        assertEquals(cookies, opts[0].cookies)
        // Hanya URL mp4 mentah di HTML (tanpa sumber terstruktur) = generik.
        val generic = "<html><head><title>Clip - Pornhub.com</title></head><body>" +
            "<p>Lihat iklan ini https://cdn.example.com/promo.mp4 menarik</p>" +
            "</body></html>"
        val gOpts = SocialMediaExtractor.parsePornhubPage(generic, cookies)
        assertEquals(1, gOpts.size)
        assertTrue(gOpts[0].directUrl.endsWith("promo.mp4"))
        assertEquals("", gOpts[0].cookies)
    }

    @Test
    fun `parseFacebookPage - fallback mp4 mentah tak membawa cookie sesi`() {
        // #1635: URL dari pindai mentah (bukan field media terstruktur)
        // tidak membawa cookie sesi.
        val cookies = "c_user=1"
        // URL ber-query-string seperti URL CDN asli: pemindai mentah
        // mensyaratkan >=1 karakter sesudah ".mp4" sebelum kutip penutup
        // (gate pre-existing `end > idx + 4` di extractFacebookMp4Urls);
        // URL .mp4 polos tak pernah dikembalikan pemindai itu.
        val generic = """{"data":"https://cdn.example.com/ad.mp4?oh=abc123","pad":"${"x".repeat(200)}"}"""
        val opts = SocialMediaExtractor.parseFacebookPage(generic, "123", cookies)
        assertEquals(1, opts.size)
        assertTrue(opts[0].directUrl.startsWith("https://cdn.example.com/ad.mp4"))
        assertEquals("", opts[0].cookies)
        // Hasil terstruktur ke host asing (fbcdn.net) sejak #1928 tak
        // lagi ber-cookie — pola #1871; yang satu domain teregistrasi
        // dengan halaman tetap ber-cookie (lihat tes scoping di bawah).
        val structured = """{"video":{"browser_native_hd_url":"https:\/\/video-jkt-1.xx.fbcdn.net\/o1\/v\/t2\/hd.mp4"},"pad":"${"x".repeat(200)}"}"""
        val sOpts = SocialMediaExtractor.parseFacebookPage(structured, "123", cookies)
        assertEquals(1, sOpts.size)
        assertEquals("", sOpts[0].cookies)
    }

    @Test
    fun `parseFacebookPage - cookie hanya ke host satu domain teregistrasi`() {
        // #1928 (pola #1871): cookie sesi hanya menempel ke hasil yang
        // host-nya satu domain teregistrasi dengan halaman; CDN/host
        // asing yang dinominasikan halaman tidak menerimanya.
        val cookies = "c_user=1"
        val foreign = """{"video":{"browser_native_hd_url":"https:\/\/video-jkt-1.xx.fbcdn.net\/o1\/v\/t2\/hd.mp4"},"pad":"${"x".repeat(200)}"}"""
        val fOpts = SocialMediaExtractor.parseFacebookPage(foreign, "123", cookies)
        assertEquals(1, fOpts.size)
        assertEquals("", fOpts[0].cookies)
        val sameDomain = """{"video":{"browser_native_hd_url":"https:\/\/www.facebook.com\/v\/t2\/hd.mp4"},"pad":"${"x".repeat(200)}"}"""
        val sOpts = SocialMediaExtractor.parseFacebookPage(sameDomain, "123", cookies)
        assertEquals(1, sOpts.size)
        assertEquals(cookies, sOpts[0].cookies)
    }

    @Test
    fun `numberFileNameCollisions - nama pertama utuh, tabrakan bernomor sebelum ekstensi`() {
        // Nilai harapan dibuktikan port Python 1:1
        // (audit-dm-r19/port_number_collisions.py, 11 kasus cocok).
        assertEquals(emptyList<String>(), SocialMediaExtractor.numberFileNameCollisions(emptyList()))
        assertEquals(
            listOf("a.mp4"),
            SocialMediaExtractor.numberFileNameCollisions(listOf("a.mp4"))
        )
        assertEquals(
            listOf("a.mp4", "a-2.mp4", "a-3.mp4"),
            SocialMediaExtractor.numberFileNameCollisions(listOf("a.mp4", "a.mp4", "a.mp4"))
        )
        assertEquals(
            listOf("a.mp4", "b.mp4", "a-2.mp4"),
            SocialMediaExtractor.numberFileNameCollisions(listOf("a.mp4", "b.mp4", "a.mp4"))
        )
        assertEquals(
            listOf("Judul_1080p.mp4", "Judul_1080p-2.mp4"),
            SocialMediaExtractor.numberFileNameCollisions(
                listOf("Judul_1080p.mp4", "Judul_1080p.mp4")
            )
        )
        assertEquals(
            listOf("tanpa ekstensi", "tanpa ekstensi-2"),
            SocialMediaExtractor.numberFileNameCollisions(
                listOf("tanpa ekstensi", "tanpa ekstensi")
            )
        )
        assertEquals(
            listOf(".mp4", ".mp4-2"),
            SocialMediaExtractor.numberFileNameCollisions(listOf(".mp4", ".mp4"))
        )
        assertEquals(
            listOf("a.b.mp4", "a.b-2.mp4"),
            SocialMediaExtractor.numberFileNameCollisions(listOf("a.b.mp4", "a.b.mp4"))
        )
        // Peka huruf: nama berbeda kapital dianggap nama berbeda.
        assertEquals(
            listOf("A.mp4", "a.mp4"),
            SocialMediaExtractor.numberFileNameCollisions(listOf("A.mp4", "a.mp4"))
        )
        // Nama literal berakhiran -2 tak ditabrak penomoran
        // (issue #2712).
        assertEquals(
            listOf("a.mp4", "a-3.mp4", "a-2.mp4"),
            SocialMediaExtractor.numberFileNameCollisions(
                listOf("a.mp4", "a.mp4", "a-2.mp4")
            )
        )
        assertEquals(
            listOf("a-2.mp4", "a.mp4", "a-3.mp4"),
            SocialMediaExtractor.numberFileNameCollisions(
                listOf("a-2.mp4", "a.mp4", "a.mp4")
            )
        )
    }

    @Test
    fun `withNumberedFileNames - tabrakan dalam daftar hasil diberi nomor, null utuh`() {
        fun res(name: String?) =
            SocialMediaExtractor.Result("https://cdn.example/v.mp4", name, "Judul", "1080p")
        val out = SocialMediaExtractor.withNumberedFileNames(
            listOf(
                res("Judul_1080p.mp4"),
                res("Judul_720p.mp4"),
                res("Judul_1080p.mp4"),
                res(null),
                res("Judul_1080p.mp4")
            )
        )
        assertEquals(
            listOf("Judul_1080p.mp4", "Judul_720p.mp4", "Judul_1080p-2.mp4", null, "Judul_1080p-3.mp4"),
            out.map { it.fileName }
        )
        // Field lain dan urutan tidak berubah.
        assertEquals("1080p", out[2].quality)
        assertEquals("https://cdn.example/v.mp4", out[2].directUrl)
    }

    @Test
    fun `parseFacebookPage - banyak opsi sekualitas bernama berlabel dan bernomor`() {
        // Dua URL HD berbeda dari lintasan hd_src yang sama (issue
        // #1523): label sama -> nama kedua diberi nomor tabrakan.
        val html = """{"a":{"hd_src":"https:\/\/video-jkt-1.xx.fbcdn.net\/o1\/v\/t2\/hd1.mp4?_nc_cat=108\u0026oe=66F0"},"b":{"hd_src":"https:\/\/video-jkt-1.xx.fbcdn.net\/o1\/v\/t2\/hd2.mp4?_nc_cat=109\u0026oe=66F1"},"pad":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"}"""
        val options = SocialMediaExtractor.parseFacebookPage(html, "123", "")
        assertEquals(2, options.size)
        assertEquals("Facebook_123_HD.mp4", options[0].fileName)
        assertEquals("Facebook_123_HD-2.mp4", options[1].fileName)
        // Dua URL SD dari dua lintasan SD berbeda juga bernomor.
        val sdHtml = """{"a":{"sd_src":"https:\/\/video-jkt-1.xx.fbcdn.net\/o1\/v\/t2\/sd1.mp4?_nc_cat=108\u0026oe=66F0"},"b":{"browser_native_sd_url":"https:\/\/video-jkt-1.xx.fbcdn.net\/o1\/v\/t2\/sd2.mp4?_nc_cat=109\u0026oe=66F1"},"pad":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"}"""
        val sdOptions = SocialMediaExtractor.parseFacebookPage(sdHtml, "123", "")
        assertEquals(2, sdOptions.size)
        assertEquals("Facebook_123_SD.mp4", sdOptions[0].fileName)
        assertEquals("Facebook_123_SD-2.mp4", sdOptions[1].fileName)
    }

    @Test
    fun `parseFacebookPage - teks panjang tanpa kutip tidak menelan URL mp4 sah`() {
        val junk = "x".repeat(13_000) + ".mp4"
        val html = """{"pad":"$junk","u":"https://video.xx.fbcdn.net/v/valid.mp4?x=1","tail":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"}"""
        val options = SocialMediaExtractor.parseFacebookPage(html, "123", "")
        assertEquals(1, options.size)
        assertTrue(options[0].directUrl.endsWith("valid.mp4?x=1"))
    }

    @Test
    fun `isValidFacebookMediaUrl - lookaside dan fragmen DASH ditolak`() {
        assertTrue(SocialMediaExtractor.isValidFacebookMediaUrl(
            "https://video-jkt-1.xx.fbcdn.net/o1/v/t2/hd.mp4?_nc_cat=108&oe=66F0"))
        assertFalse(SocialMediaExtractor.isValidFacebookMediaUrl(
            "https://lookaside.fbsbx.com/lookaside/crawler/media/?media_id=1020806507787076"))
        assertFalse(SocialMediaExtractor.isValidFacebookMediaUrl(
            "https://video.xx.fbcdn.net/BaseURL/seg.mp4"))
        assertFalse(SocialMediaExtractor.isValidFacebookMediaUrl("bukan url"))
    }

    @Test
    fun `unescapeFb - escape JSON Facebook`() {
        assertEquals(
            "https://video.xx.fbcdn.net/v/a.mp4?x=1&y=2&z=3",
            SocialMediaExtractor.unescapeFb(
                "https:\\/\\/video.xx.fbcdn.net\\/v\\/a.mp4?x=1\\u0026y=2\\x26z=3"
            )
        )
    }

    @Test
    fun `unescapeFb - varian huruf hex dan titik dua`() {
        // \u002f (f kecil), \u003D (D besar), dan \u003a (titik dua)
        // wajib ter-dekode seperti ejaan lama (#283): escape \uXXXX
        // dalam JSON sah memakai hex tak peka huruf besar/kecil.
        assertEquals(
            "https://video.xx.fbcdn.net/v/a.mp4?x=1&y=2",
            SocialMediaExtractor.unescapeFb(
                "https\\u003a\\u002f\\u002fvideo.xx.fbcdn.net\\u002fv\\u002fa.mp4?x\\u003d1\\u0026y\\u003D2"
            )
        )
        // URL yang lolos dekode penuh juga harus lolos validasi media.
        assertTrue(SocialMediaExtractor.isValidFacebookMediaUrl(
            SocialMediaExtractor.unescapeFb(
                "https\\u003a\\u002f\\u002fvideo.xx.fbcdn.net\\u002fv\\u002fa.mp4"
            )
        ))
    }

    @Test
    fun `unescapeFb - satu lintasan tanpa dekode ganda`() {
        // \\u005c adalah backslash HASIL dekode: pasangan 'x26'
        // sesudahnya adalah data, bukan escape \\x yang baru —
        // lintasan terpisah lama mengubahnya menjadi '&' (#323).
        assertEquals(
            "\\x26",
            SocialMediaExtractor.unescapeFb("\\u005cx26")
        )
        // Simetris: \\u0026 sesudah backslash hasil dekode juga
        // berhenti sebagai literal, bukan ikut ter-dekode.
        assertEquals(
            "\\u0026",
            SocialMediaExtractor.unescapeFb("\\u005cu0026")
        )
    }

    @Test
    fun `mergeCookiesIntoHeaders - cookie user tidak ditimpa cookie ekstraksi`() {
        // Tanpa header lama: baris Cookie baru.
        assertEquals("Cookie: a=1; b=2",
            SocialMediaExtractor.mergeCookiesIntoHeaders("", "a=1; b=2"))
        // Header lain dipertahankan, Cookie ditambahkan di akhir.
        assertEquals("Referer: https://x/\nCookie: a=1",
            SocialMediaExtractor.mergeCookiesIntoHeaders("Referer: https://x/", "a=1"))
        // Nama yang sama: nilai user menang; nama baru dari ekstraksi ditambahkan.
        assertEquals("Cookie: session=U; NID=xyz",
            SocialMediaExtractor.mergeCookiesIntoHeaders(
                "Cookie: session=U", "session=J; NID=xyz"))
        // Kunci cookie huruf kecil tetap dikenali.
        assertEquals("Cookie: s=U; n=1",
            SocialMediaExtractor.mergeCookiesIntoHeaders("cookie: s=U", "n=1"))
        // Cookie ekstraksi kosong: header tidak berubah.
        assertEquals("Cookie: a=1",
            SocialMediaExtractor.mergeCookiesIntoHeaders("Cookie: a=1", ""))
        // Dua baris Cookie lama disatukan jadi satu baris.
        assertEquals("Cookie: a=1; b=2; c=3",
            SocialMediaExtractor.mergeCookiesIntoHeaders(
                "Cookie: a=1\nCookie: b=2", "c=3"))
    }

    @Test
    fun `mergeCookiesIntoHeaders - cookie WebExtract digabung saat submit (issue 1662)`() {
        // Dialog pasca-#1662: kolom hanya menampilkan Referer, cookie
        // sesi disimpan terpisah; submit menggabungkannya ke headers.
        assertEquals("Referer: https://watch.example/v\nCookie: session=abc123",
            SocialMediaExtractor.mergeCookiesIntoHeaders(
                "Referer: https://watch.example/v", "session=abc123"))
        // Gabung ganda (corong submit + cookie opsi sosial): pasangan
        // yang sudah ada tak digandakan, nama baru opsi ditambahkan.
        assertEquals("Referer: https://watch.example/v\nCookie: session=abc123; NID=xyz",
            SocialMediaExtractor.mergeCookiesIntoHeaders(
                "Referer: https://watch.example/v\nCookie: session=abc123", "NID=xyz"))
    }

    @Test
    fun `mergeCookiesIntoHeaders - hasil merge di atas plafon dibuang utuh, header asal dipertahankan (issue 2234)`() {
        // Plafon #2169 (8192 char) dilangkahi pasca-admission lewat merge
        // cookie ekstraksi: hasil merge yang melewati plafon DIBUANG utuh
        // (cookie ekstraksi tak ditempel), bukan dipangkas — nilai Cookie
        // terpotong tak pernah cocok di server (pola buang #2203).
        val raksasa = "s=" + "x".repeat(9000)
        assertEquals(
            "Cookie: a=1",
            SocialMediaExtractor.mergeCookiesIntoHeaders("Cookie: a=1", raksasa)
        )
        // Tepat di plafon tetap ditempel: "Cookie: " (8) + "a=" (2) +
        // 8182 'x' = 8192 char.
        val tepat = "a=" + "x".repeat(8182)
        assertEquals(
            8192,
            SocialMediaExtractor.mergeCookiesIntoHeaders("", tepat).length
        )
        assertEquals(
            "Cookie: $tepat",
            SocialMediaExtractor.mergeCookiesIntoHeaders("", tepat)
        )
        // Satu char di atas plafon dibuang utuh.
        val lewatSatu = "a=" + "x".repeat(8183)
        assertEquals(
            "",
            SocialMediaExtractor.mergeCookiesIntoHeaders("", lewatSatu)
        )
    }

    @Test
    fun `joinCookiePairsCapped - pasangan yang tak muat dibuang utuh (issue 2234)`() {
        // Pasangan raksasa dilewati, pasangan kecil sesudahnya
        // tetap dicoba (issue #2776) — gabungan tak pernah
        // melewati plafon.
        assertEquals(
            "a=1; c=3",
            SocialMediaExtractor.joinCookiePairsCapped(
                listOf("a=1", "b=" + "x".repeat(9000), "c=3"), 8192
            )
        )
        // Tanpa spasi sesudah ';' tetap terbelah; ';' berkutip
        // bukan pemisah (issue #2776).
        assertEquals(
            listOf("b=2"),
            SocialMediaExtractor.splitResultCookiePairs(
                "a=" + "x".repeat(9000) + ";b=2"
            ).drop(1)
        )
        assertEquals(
            listOf("a=\"x;y\"", "b=2"),
            SocialMediaExtractor.splitResultCookiePairs("a=\"x;y\"; b=2")
        )
        // Issue #2841: kutip mentah di tengah nilai dan kutip
        // tak berpasangan tak menelan pasangan berikutnya;
        // merge/strip memakai pembelahan yang sama.
        assertEquals(
            listOf("a=b\"c", "d=e"),
            SocialMediaExtractor.splitResultCookiePairs("a=b\"c;d=e")
        )
        assertEquals(
            listOf("a=\"b", "d=e"),
            SocialMediaExtractor.splitResultCookiePairs("a=\"b;d=e")
        )
        // Issue #2901, ekspektasi port Python 1:1: kutip pembuka
        // pasangan berikutnya bukan penutup nilai tak tertutup,
        // dan nilai diawali '=' lalu kutip tetap berkutip.
        assertEquals(
            listOf("a=\"x", "b=\"y\""),
            SocialMediaExtractor.splitResultCookiePairs("a=\"x; b=\"y\"")
        )
        assertEquals(
            listOf("a==\"x;y\"", "c=d"),
            SocialMediaExtractor.splitResultCookiePairs("a==\"x;y\"; c=d")
        )
        // Issue #2964: nilai berkutip sah berisi '; nama='
        // tak terbelah; tanpa kutip penutup tetap terbelah.
        assertEquals(
            listOf("a=\"x; b=c\"", "d=e"),
            SocialMediaExtractor.splitResultCookiePairs(
                "a=\"x; b=c\"; d=e"
            )
        )
        assertEquals(
            listOf("a=\"x", "b=c"),
            SocialMediaExtractor.splitResultCookiePairs("a=\"x; b=c")
        )
        // Issue #3004 (port-util-maraton9.py): spasi di
        // sekitar '=' pasangan berikutnya tetap batas, jadi
        // pasangan b tak tertelan nilai a.
        assertEquals(
            listOf("a=\"x", "b= \"y\"", "c=d"),
            SocialMediaExtractor.splitResultCookiePairs(
                "a=\"x; b= \"y\"; c=d"
            )
        )
        assertEquals(
            listOf("a=\"x", "b = \"y\"", "c=d"),
            SocialMediaExtractor.splitResultCookiePairs(
                "a=\"x; b = \"y\"; c=d"
            )
        )
        assertEquals(
            "a=\"x;y\"; b=2",
            SocialMediaExtractor.mergeCookiePairs("a=\"x;y\"", "b=2")
        )
        // Issue #2906, ekspektasi port Python 1:1: scope mengikuti
        // pasangan pemenang per nama, bukan union kedua tahap.
        val hostOnlyWins = SocialMediaExtractor.mergeScopedCookies(
            "session=p", setOf("session"), emptyMap(),
            "session=s; other=o", emptySet(),
            mapOf("session" to "facebook.com", "other" to "facebook.com")
        )
        assertEquals("session=p; other=o", hostOnlyWins.cookies)
        assertEquals(setOf("session"), hostOnlyWins.hostOnlyNames)
        assertEquals(
            mapOf("other" to "facebook.com"), hostOnlyWins.cookieDomains
        )
        val domainWins = SocialMediaExtractor.mergeScopedCookies(
            "session=p", emptySet(), mapOf("session" to "facebook.com"),
            "session=s", setOf("session"), emptyMap()
        )
        assertEquals(emptySet<String>(), domainWins.hostOnlyNames)
        assertEquals(
            mapOf("session" to "facebook.com"), domainWins.cookieDomains
        )
        assertEquals(
            "a=\"x;y\"",
            SocialMediaExtractor.stripNamedCookiePairs(
                "a=\"x;y\"; b=2", setOf("b")
            )
        )
        assertEquals(
            "b=2",
            SocialMediaExtractor.capExtractResult(
                SocialMediaExtractor.Result(
                    "https://cdn.example.com/v.mp4", "v.mp4", "Judul",
                    cookies = "a=" + "x".repeat(9000) + ";b=2"
                )
            )!!.cookies
        )
        // Tepat di plafon: "a=1" (3) + "; " (2) + "b=xx" (4) = 9.
        assertEquals(
            "a=1; b=xx",
            SocialMediaExtractor.joinCookiePairsCapped(listOf("a=1", "b=xx"), 9)
        )
        // Satu char di atas plafon: pasangan kedua dibuang.
        assertEquals(
            "a=1",
            SocialMediaExtractor.joinCookiePairsCapped(listOf("a=1", "b=xx"), 8)
        )
        assertEquals(
            "",
            SocialMediaExtractor.joinCookiePairsCapped(emptyList(), 8192)
        )
    }

    @Test
    fun `mergeCookiePairs - pasangan user menang, nama baru ditambahkan`() {
        assertEquals("session=U; NID=1",
            SocialMediaExtractor.mergeCookiePairs("session=U", "session=J; NID=1"))
        assertEquals("a=1", SocialMediaExtractor.mergeCookiePairs("", "a=1"))
        assertEquals("a=1", SocialMediaExtractor.mergeCookiePairs("a=1", ""))
        // Nama cookie peka huruf (issue #2473): Session dan session
        // dua cookie berbeda, keduanya dipertahankan.
        assertEquals(
            "Session=1; session=2",
            SocialMediaExtractor.mergeCookiePairs("Session=1", "session=2; Session=3")
        )
        // Header user huruf kecil tetap terdeteksi (issue #2473).
        assertTrue(SocialMediaExtractor.hasHeaderIgnoreCase(
            mapOf("user-agent" to "curl/8"), "User-Agent"))
        assertFalse(SocialMediaExtractor.hasHeaderIgnoreCase(
            mapOf("Accept" to "*/*"), "User-Agent"))
    }

    @Test
    fun `extractCookieValue - nilai Cookie diambil dari blok header (issue 1957)`() {
        // Tanpa baris Cookie: null.
        assertNull(SocialMediaExtractor.extractCookieValue("Referer: https://x/"))
        assertNull(SocialMediaExtractor.extractCookieValue(""))
        // Satu baris Cookie.
        assertEquals("a=1; b=2",
            SocialMediaExtractor.extractCookieValue("Cookie: a=1; b=2"))
        // Kunci huruf kecil tetap dikenali.
        assertEquals("s=U",
            SocialMediaExtractor.extractCookieValue("cookie: s=U"))
        // Dua baris Cookie digabung; baris kosong dilewati.
        assertEquals("a=1; b=2",
            SocialMediaExtractor.extractCookieValue("Cookie: a=1\nCookie: b=2"))
        assertNull(SocialMediaExtractor.extractCookieValue("Cookie:"))
        // Header lain tak ikut terbawa.
        assertEquals("a=1",
            SocialMediaExtractor.extractCookieValue(
                "Referer: https://x/\nCookie: a=1\nAccept: */*"))
    }

    @Test
    fun `mergeJarCookiesIntoManual - cookie jar ditambahkan, manual menang (issue 1957)`() {
        // Jar kosong: manual apa adanya.
        assertEquals("session=U",
            SocialMediaExtractor.mergeJarCookiesIntoManual("session=U", emptyList()))
        // Nama baru dari jar ditambahkan di belakang.
        assertEquals("session=U; NID=xyz",
            SocialMediaExtractor.mergeJarCookiesIntoManual(
                "session=U", listOf("NID=xyz")))
        // Nama sama: nilai manual menang (ekstraksi segar), jar dibuang.
        assertEquals("session=U; NID=xyz",
            SocialMediaExtractor.mergeJarCookiesIntoManual(
                "session=U", listOf("session=J", "NID=xyz")))
        // Nama cookie peka huruf (RFC 6265, issue #2473): keduanya hidup.
        assertEquals("Session=U; session=J",
            SocialMediaExtractor.mergeJarCookiesIntoManual(
                "Session=U", listOf("session=J")))
        // Elemen jar kosong/ber-spasi dibuang.
        assertEquals("a=1; b=2",
            SocialMediaExtractor.mergeJarCookiesIntoManual(
                "a=1", listOf("  ", "b=2")))
    }

    @Test
    fun `cookieJarVisible - hanya host sama atau domain induk sama`() {
        assertTrue(SocialMediaExtractor.cookieJarVisible(
            "drive.google.com", "drive.usercontent.google.com"))
        assertTrue(SocialMediaExtractor.cookieJarVisible(
            "google.com", "mail.google.com"))
        assertTrue(SocialMediaExtractor.cookieJarVisible(
            "EXAMPLE.com", "example.com"))
        assertFalse(SocialMediaExtractor.cookieJarVisible(
            "drive.google.com", "evil.com"))
        assertFalse(SocialMediaExtractor.cookieJarVisible(
            "google.com", "google.com.evil.com"))
        // Host IP-like (#2368): IPv6 mapped dan sufiks numerik beda
        // alamat tak saling terlihat walau dua label terakhir sama.
        assertFalse(SocialMediaExtractor.cookieJarVisible(
            "::ffff:127.0.0.1", "::ffff:10.0.0.1"))
        assertFalse(SocialMediaExtractor.cookieJarVisible(
            "x.192.168.1.1", "y.192.168.1.1"))
        assertTrue(SocialMediaExtractor.cookieJarVisible(
            "::ffff:127.0.0.1", "::ffff:127.0.0.1"))
        assertFalse(SocialMediaExtractor.cookieJarVisible("", "x.com"))
        // Label kosong (issue #2773): a..com dan b..com bukan
        // satu tenant walau dua label terakhirnya sama-sama
        // ["", "com"]; kecocokan persis tetap terlihat.
        assertFalse(SocialMediaExtractor.cookieJarVisible("a..com", "b..com"))
        assertFalse(SocialMediaExtractor.cookieJarVisible("a..com", "x.a..com"))
        assertTrue(SocialMediaExtractor.cookieJarVisible("a..com", "a..com"))
        assertFalse(SocialMediaExtractor.cookieJarVisible("x.com", ""))
        // Akhiran publik dua lapis (#285): a.co.uk dan b.co.uk adalah
        // dua pemilik berbeda; subdomain satu domain teregistrasi sama
        // tetap satu induk.
        assertFalse(SocialMediaExtractor.cookieJarVisible("a.co.uk", "b.co.uk"))
        // Akhiran multi-penyewa (#322): penyewa berbeda di bawah
        // suffix yang sama adalah pemilik berbeda.
        assertFalse(SocialMediaExtractor.cookieJarVisible(
            "a.blogspot.com", "b.blogspot.com"))
        assertFalse(SocialMediaExtractor.cookieJarVisible(
            "a.netlify.app", "b.netlify.app"))
        assertTrue(SocialMediaExtractor.cookieJarVisible(
            "www.a.blogspot.com", "a.blogspot.com"))
        assertTrue(SocialMediaExtractor.cookieJarVisible(
            "a.example.co.uk", "b.example.co.uk"))
        assertFalse(SocialMediaExtractor.cookieJarVisible(
            "tenant1.github.io", "tenant2.github.io"))
        // Akhiran multi-penyewa yang tertinggal (#1637): tenant App
        // Engine / distribusi CloudFront / bucket S3 adalah pemilik
        // berbeda — cookie tenant A tak boleh terlihat tenant B.
        assertFalse(SocialMediaExtractor.cookieJarVisible(
            "a.appspot.com", "b.appspot.com"))
        assertTrue(SocialMediaExtractor.cookieJarVisible(
            "www.a.appspot.com", "a.appspot.com"))
        assertFalse(SocialMediaExtractor.cookieJarVisible(
            "d111.cloudfront.net", "d222.cloudfront.net"))
        assertTrue(SocialMediaExtractor.cookieJarVisible(
            "www.d111.cloudfront.net", "d111.cloudfront.net"))
        // S3: suffix tiga lapis — domain teregistrasi empat label.
        assertFalse(SocialMediaExtractor.cookieJarVisible(
            "mybucket.s3.amazonaws.com", "other.s3.amazonaws.com"))
        assertTrue(SocialMediaExtractor.cookieJarVisible(
            "mybucket.s3.amazonaws.com", "cdn.mybucket.s3.amazonaws.com"))
        assertFalse(SocialMediaExtractor.cookieJarVisible(
            "s3.amazonaws.com", "mybucket.s3.amazonaws.com"))
        // S3 regional + API Gateway regional (#1872): region bervariasi,
        // tenant berbeda di bawah akhiran yang sama adalah pemilik berbeda.
        assertFalse(SocialMediaExtractor.cookieJarVisible(
            "bucket-a.s3.us-east-1.amazonaws.com", "bucket-b.s3.us-east-1.amazonaws.com"))
        assertTrue(SocialMediaExtractor.cookieJarVisible(
            "bucket.s3.us-east-1.amazonaws.com", "cdn.bucket.s3.us-east-1.amazonaws.com"))
        assertFalse(SocialMediaExtractor.cookieJarVisible(
            "abc123.execute-api.us-east-1.amazonaws.com", "xyz789.execute-api.us-east-1.amazonaws.com"))
        assertTrue(SocialMediaExtractor.cookieJarVisible(
            "abc123.execute-api.eu-west-1.amazonaws.com", "www.abc123.execute-api.eu-west-1.amazonaws.com"))
        // Azure Blob (#1872): suffix empat lapis — domain teregistrasi
        // lima label, akun berbeda adalah pemilik berbeda.
        assertFalse(SocialMediaExtractor.cookieJarVisible(
            "akun-a.blob.core.windows.net", "akun-b.blob.core.windows.net"))
        assertTrue(SocialMediaExtractor.cookieJarVisible(
            "akun.blob.core.windows.net", "www.akun.blob.core.windows.net"))
        // Akhiran dua lapis TAK dikenal di bawah ccTLD (#1900,
        // fail-closed): daftar kurasi tak pernah lengkap, jadi akhiran
        // yang tak dikenal diperlakukan sebagai akhiran publik — dua
        // tenant di bawah akhiran yang sama adalah pemilik berbeda.
        // Subdomain satu pemilik tetap berbagi domain teregistrasi.
        assertFalse(SocialMediaExtractor.cookieJarVisible("a.co.th", "b.co.th"))
        assertFalse(SocialMediaExtractor.cookieJarVisible("a.com.sg", "b.com.sg"))
        assertFalse(SocialMediaExtractor.cookieJarVisible("a.com.ph", "b.com.ph"))
        assertFalse(SocialMediaExtractor.cookieJarVisible("a.com.mx", "b.com.mx"))
        assertFalse(SocialMediaExtractor.cookieJarVisible("a.co.il", "b.co.il"))
        assertFalse(SocialMediaExtractor.cookieJarVisible("a.com.vn", "b.com.vn"))
        assertTrue(SocialMediaExtractor.cookieJarVisible("www.a.co.th", "a.co.th"))
        // Suffix dua lapis multi-penyewa di bawah gTLD (#1926,
        // residu #1900): keluarga CentralNic + eu.org + co.com —
        // tenant berbeda di bawah suffix yang sama adalah pemilik
        // berbeda; subdomain satu pemilik tetap berbagi cookie.
        // Sharing sah (drive.google.com -> drive.usercontent.google.com)
        // tetap jalan — sudah dikunci asersi pertama tes ini, karena
        // google.com bukan suffix publik.
        assertFalse(SocialMediaExtractor.cookieJarVisible("a.uk.com", "b.uk.com"))
        assertFalse(SocialMediaExtractor.cookieJarVisible("a.co.com", "b.co.com"))
        assertFalse(SocialMediaExtractor.cookieJarVisible("a.eu.org", "b.eu.org"))
        assertFalse(SocialMediaExtractor.cookieJarVisible("a.us.org", "b.us.org"))
        assertFalse(SocialMediaExtractor.cookieJarVisible("a.eu.com", "b.eu.com"))
        assertFalse(SocialMediaExtractor.cookieJarVisible("a.gb.net", "b.gb.net"))
        assertFalse(SocialMediaExtractor.cookieJarVisible("a.ru.com", "b.ru.com"))
        assertFalse(SocialMediaExtractor.cookieJarVisible("a.africa.com", "b.africa.com"))
        assertTrue(SocialMediaExtractor.cookieJarVisible("www.a.uk.com", "a.uk.com"))
        assertTrue(SocialMediaExtractor.cookieJarVisible("www.a.eu.org", "a.eu.org"))
        // Suffix multi-penyewa di bawah gTLD (#1961, residu #1926):
        // Workers, DuckDNS, ngrok, dan Replit — tenant berbeda di
        // bawah suffix yang sama adalah pemilik berbeda; subdomain
        // satu tenant tetap berbagi cookie.
        assertFalse(SocialMediaExtractor.cookieJarVisible("a.workers.dev", "b.workers.dev"))
        assertTrue(SocialMediaExtractor.cookieJarVisible("www.a.workers.dev", "a.workers.dev"))
        assertFalse(SocialMediaExtractor.cookieJarVisible("a.duckdns.org", "b.duckdns.org"))
        assertTrue(SocialMediaExtractor.cookieJarVisible("www.a.duckdns.org", "a.duckdns.org"))
        assertFalse(SocialMediaExtractor.cookieJarVisible("a.ngrok.io", "b.ngrok.io"))
        assertTrue(SocialMediaExtractor.cookieJarVisible("www.a.ngrok.io", "a.ngrok.io"))
        assertFalse(SocialMediaExtractor.cookieJarVisible("a.repl.co", "b.repl.co"))
        assertTrue(SocialMediaExtractor.cookieJarVisible("www.a.repl.co", "a.repl.co"))
        // Elastic Beanstalk (#1961): nama environment empat label —
        // environment berbeda di region yang sama adalah pemilik
        // berbeda; subdomain satu environment tetap berbagi cookie.
        assertFalse(SocialMediaExtractor.cookieJarVisible(
            "myapp.us-east-1.elasticbeanstalk.com", "other.us-east-1.elasticbeanstalk.com"))
        assertTrue(SocialMediaExtractor.cookieJarVisible(
            "www.myapp.us-east-1.elasticbeanstalk.com", "myapp.us-east-1.elasticbeanstalk.com"))
        // Tunnel ngrok regional (#1961): akhiran tiga lapis
        // (`<region>.ngrok.io`) — tunnel berbeda di region yang sama
        // adalah pemilik berbeda.
        assertFalse(SocialMediaExtractor.cookieJarVisible("aaa.us.ngrok.io", "bbb.us.ngrok.io"))
        assertTrue(SocialMediaExtractor.cookieJarVisible("www.aaa.us.ngrok.io", "aaa.us.ngrok.io"))
        // AWS non-s3/execute-api (#1961, residu #1926): ELB, EC2
        // (compute), RDS, dan S3 website — tenant berbeda di bawah
        // akhiran regional yang sama adalah pemilik berbeda; subdomain
        // satu tenant tetap berbagi cookie.
        assertFalse(SocialMediaExtractor.cookieJarVisible(
            "a.eu-west-1.elb.amazonaws.com", "b.eu-west-1.elb.amazonaws.com"))
        assertTrue(SocialMediaExtractor.cookieJarVisible(
            "www.a.eu-west-1.elb.amazonaws.com", "a.eu-west-1.elb.amazonaws.com"))
        assertFalse(SocialMediaExtractor.cookieJarVisible(
            "ec2-1-2-3-4.eu-west-1.compute.amazonaws.com", "ec2-5-6-7-8.eu-west-1.compute.amazonaws.com"))
        assertTrue(SocialMediaExtractor.cookieJarVisible(
            "www.ec2-1-2-3-4.eu-west-1.compute.amazonaws.com", "ec2-1-2-3-4.eu-west-1.compute.amazonaws.com"))
        assertFalse(SocialMediaExtractor.cookieJarVisible(
            "mydb.aaa.us-east-1.rds.amazonaws.com", "other.aaa.us-east-1.rds.amazonaws.com"))
        assertTrue(SocialMediaExtractor.cookieJarVisible(
            "www.mydb.aaa.us-east-1.rds.amazonaws.com", "mydb.aaa.us-east-1.rds.amazonaws.com"))
        assertFalse(SocialMediaExtractor.cookieJarVisible(
            "aaa.us-east-1.rds.amazonaws.com", "mydb.aaa.us-east-1.rds.amazonaws.com"))
        assertFalse(SocialMediaExtractor.cookieJarVisible(
            "bucket-a.s3-website-us-east-1.amazonaws.com", "bucket-b.s3-website-us-east-1.amazonaws.com"))
        assertTrue(SocialMediaExtractor.cookieJarVisible(
            "www.bucket.s3-website-us-east-1.amazonaws.com", "bucket.s3-website-us-east-1.amazonaws.com"))
        assertFalse(SocialMediaExtractor.cookieJarVisible(
            "bucket-a.s3-website.us-east-1.amazonaws.com", "bucket-b.s3-website.us-east-1.amazonaws.com"))
        assertTrue(SocialMediaExtractor.cookieJarVisible(
            "www.bucket.s3-website.us-east-1.amazonaws.com", "bucket.s3-website.us-east-1.amazonaws.com"))
        // Biaya fail-closed yang disengaja: cookie host telanjang di
        // bawah ccTLD yang akhirannya tak dikenal tidak mengalir ke
        // subdomainnya (akhiran itu bisa saja akhiran publik).
        assertFalse(SocialMediaExtractor.cookieJarVisible("www.example.th", "example.th"))
        // Alamat IP hanya terlihat oleh dirinya sendiri (#285).
        assertFalse(SocialMediaExtractor.cookieJarVisible("10.0.0.7", "192.168.0.7"))
        assertTrue(SocialMediaExtractor.cookieJarVisible("10.0.0.7", "10.0.0.7"))
    }

    @Test
    fun `parseExtractSetCookie - Domain Path Secure Max-Age diparse, malformed dilewati (issue 2239)`() {
        assertEquals(
            SocialMediaExtractor.ExtractSetCookie(
                "sessionid", "XYZ", "example.com", "/admin", true, false
            ),
            SocialMediaExtractor.parseExtractSetCookie(
                "sessionid=XYZ; Domain=example.com; Path=/admin; Secure"
            )
        )
        // Tanpa Domain = host-only (domain null); Domain= kosong pun null.
        assertEquals(
            SocialMediaExtractor.ExtractSetCookie("a", "b", null, null, false, false),
            SocialMediaExtractor.parseExtractSetCookie("a=b")
        )
        assertEquals(
            SocialMediaExtractor.ExtractSetCookie("a", "b", null, null, false, false),
            SocialMediaExtractor.parseExtractSetCookie("a=b; Domain=")
        )
        // Path tanpa garis miring awal diabaikan (default "/"); nama
        // atribut tak peka huruf, nilai Domain dinormalisasi.
        assertEquals(
            SocialMediaExtractor.ExtractSetCookie("a", "b", null, null, false, false),
            SocialMediaExtractor.parseExtractSetCookie("a=b; Path=admin")
        )
        assertEquals(
            SocialMediaExtractor.ExtractSetCookie("a", "b", "example.com", "/A", false, false),
            SocialMediaExtractor.parseExtractSetCookie("a=b; DOMAIN=EXAMPLE.COM; PATH=/A")
        )
        // Penghapusan: nilai kosong atau Max-Age=0 (termasuk ber-spasi).
        assertEquals(
            SocialMediaExtractor.ExtractSetCookie("a", "", null, "/x", false, true),
            SocialMediaExtractor.parseExtractSetCookie("a=; Path=/x")
        )
        assertEquals(
            SocialMediaExtractor.ExtractSetCookie("a", "b", null, null, false, true),
            SocialMediaExtractor.parseExtractSetCookie("a=b; Max-Age=0")
        )
        assertEquals(
            SocialMediaExtractor.ExtractSetCookie("a", "b", null, null, false, true),
            SocialMediaExtractor.parseExtractSetCookie("a=b; Max-Age = 0")
        )
        // Substring "max-age=0" di DALAM nilai bukan penghapusan
        // (dulu `raw.contains("max-age=0")` mentah ikut menghapus).
        assertEquals(
            SocialMediaExtractor.ExtractSetCookie("a", "max-age=0x", null, null, false, false),
            SocialMediaExtractor.parseExtractSetCookie("a=max-age=0x")
        )
        // Max-Age negatif & Expires lampau = penghapusan (#2369);
        // Max-Age positif mengalahkan Expires lampau.
        assertEquals(true, SocialMediaExtractor.parseExtractSetCookie(
            "a=b; Max-Age=-1")?.delete)
        assertEquals(true, SocialMediaExtractor.parseExtractSetCookie(
            "a=b; Expires=Wed, 21 Oct 2015 07:28:00 GMT")?.delete)
        assertEquals(false, SocialMediaExtractor.parseExtractSetCookie(
            "a=b; Expires=Fri, 01 Jan 2099 00:00:00 GMT")?.delete)
        assertEquals(false, SocialMediaExtractor.parseExtractSetCookie(
            "a=b; Max-Age=3600; Expires=Wed, 21 Oct 2015 07:28:00 GMT")?.delete)
        // Probe 403 (#2370): cookie hanya ke https.
        assertEquals("s=1", SocialMediaExtractor.probeCookiesForUrl(
            "https://www.youtube.com/x", "s=1"))
        assertEquals("", SocialMediaExtractor.probeCookiesForUrl(
            "http://www.youtube.com/x", "s=1"))
        // JSON bersarang dalam (#2371) ditolak sebelum parse rekursif.
        assertEquals(true, SocialMediaExtractor.jsonNestingTooDeep(
            "[".repeat(600)))
        assertEquals(false, SocialMediaExtractor.jsonNestingTooDeep(
            "{\"a\":\"[[[[[[[[[[\"}"))
        assertNull(SocialMediaExtractor.parseJsonObjectOrNull(
            "{\"a\":" + "[".repeat(600) + "]".repeat(600) + "}"))
        // Issue #2903: gerbang kedalaman yang sama untuk array
        // dan daftar episode titipan WebView.
        assertNull(SocialMediaExtractor.parseJsonArrayOrNull(
            "[".repeat(600) + "]".repeat(600)))
        assertEquals(
            emptyList<SocialMediaExtractor.EpisodeLink>(),
            SocialMediaExtractor.parseEpisodeLinks(
                "[".repeat(600) + "]".repeat(600))
        )
        // Domain=<host>.local eksplisit = host-only (#2372).
        assertEquals(true, SocialMediaExtractor
            .isDotlessLocalCookieDomain("nas", "nas.local"))
        assertEquals(false, SocialMediaExtractor
            .isDotlessLocalCookieDomain("nas.example.com", "nas.local"))
        assertEquals(false, SocialMediaExtractor
            .isDotlessLocalCookieDomain("nas", "other.local"))
        assertNull(SocialMediaExtractor.parseExtractSetCookie("tanpa-sama-dengan"))
        assertNull(SocialMediaExtractor.parseExtractSetCookie("=tanpa-nama"))
        // Issue #3004: nilai Set-Cookie berkutip berisi ';'
        // tak terpotong dan atribut sesudahnya tetap terbaca;
        // nama bukan token ditolak.
        val quoted = SocialMediaExtractor.parseExtractSetCookie(
            "a=\"x;y\"; Path=/admin; Secure"
        )
        assertEquals("\"x;y\"", quoted?.value)
        assertEquals("/admin", quoted?.path)
        assertEquals(true, quoted?.secure)
        assertNull(SocialMediaExtractor.parseExtractSetCookie("a b=c"))
    }

    @Test
    fun `isExtractJarEntryVisible - host-only hanya host persis, Path batas segmen (issue 2239)`() {
        // Skenario pemicu issue: host-only dari login.example.com
        // tak boleh ke cdn.example.com.
        assertTrue(SocialMediaExtractor.isExtractJarEntryVisible(
            true, "login.example.com", "login.example.com", "/", "/"))
        assertFalse(SocialMediaExtractor.isExtractJarEntryVisible(
            true, "login.example.com", "cdn.example.com", "/", "/"))
        assertFalse(SocialMediaExtractor.isExtractJarEntryVisible(
            true, "login.example.com", "evil.com", "/", "/"))
        // Normalisasi huruf besar + titik akhir.
        assertTrue(SocialMediaExtractor.isExtractJarEntryVisible(
            true, "Login.Example.COM.", "login.example.com", "/", "/"))
        // Cookie ber-Domain tetap mengikuti domain teregistrasi.
        assertTrue(SocialMediaExtractor.isExtractJarEntryVisible(
            false, "example.com", "cdn.example.com", "/", "/"))
        assertFalse(SocialMediaExtractor.isExtractJarEntryVisible(
            false, "example.com", "evil.com", "/", "/"))
        // Domain sempit tak diperlebar ke sibling/parent (issue #2268).
        assertFalse(SocialMediaExtractor.isExtractJarEntryVisible(
            false, "sub.example.com", "other.example.com", "/", "/"))
        assertFalse(SocialMediaExtractor.isExtractJarEntryVisible(
            false, "sub.example.com", "example.com", "/", "/"))
        assertTrue(SocialMediaExtractor.isExtractJarEntryVisible(
            false, "sub.example.com", "x.sub.example.com", "/", "/"))
        assertEquals(
            "b=2",
            SocialMediaExtractor.scopedResultCookies(
                "www.example.com", "https://other.example.com/v",
                "a=1; b=2", emptySet(),
                mapOf("a" to "www.example.com", "b" to "example.com")
            )
        )
        // Path: cocok sama / di bawahnya, bukan prefiks mentah.
        assertTrue(SocialMediaExtractor.isExtractJarEntryVisible(
            true, "login.example.com", "login.example.com", "/admin", "/admin"))
        assertTrue(SocialMediaExtractor.isExtractJarEntryVisible(
            true, "login.example.com", "login.example.com", "/admin", "/admin/x"))
        assertTrue(SocialMediaExtractor.isExtractJarEntryVisible(
            true, "login.example.com", "login.example.com", "/admin/", "/admin/x"))
        assertFalse(SocialMediaExtractor.isExtractJarEntryVisible(
            true, "login.example.com", "login.example.com", "/admin", "/other"))
        assertFalse(SocialMediaExtractor.isExtractJarEntryVisible(
            true, "login.example.com", "login.example.com", "/admin", "/application"))
        // Path default "/" berlaku ke semua path.
        assertTrue(SocialMediaExtractor.isExtractJarEntryVisible(
            true, "login.example.com", "login.example.com", "/", "/anything/deep"))
        assertTrue(SocialMediaExtractor.isExtractJarEntryVisible(
            true, "login.example.com", "login.example.com", "/", ""))
    }

    @Test
    fun `scopedResultCookies - host-only dicopot bila host hasil beda (issue 2239)`() {
        val cookies = "sessionid=XYZ; pref=1"
        val hostOnly = setOf("sessionid")
        // Host hasil sama persis: semua ikut.
        assertEquals(
            cookies,
            SocialMediaExtractor.scopedResultCookies(
                "login.example.com", "https://login.example.com/f.mp4", cookies, hostOnly
            )
        )
        // Host hasil beda (satu domain teregistrasi): host-only
        // dicopot, cookie ber-Domain tetap.
        assertEquals(
            "pref=1",
            SocialMediaExtractor.scopedResultCookies(
                "login.example.com", "https://cdn.example.com/f.mp4", cookies, hostOnly
            )
        )
        // Tanpa jejak host-only: perilaku lama (semua ikut).
        assertEquals(
            cookies,
            SocialMediaExtractor.scopedResultCookies(
                "login.example.com", "https://cdn.example.com/f.mp4", cookies
            )
        )
        // Domain teregistrasi beda: tetap "".
        assertEquals(
            "",
            SocialMediaExtractor.scopedResultCookies(
                "login.example.com", "https://evil.com/f.mp4", cookies, hostOnly
            )
        )
        // Drive (issue #2253): host-only drive.google.com dicopot
        // bila hasil ke drive.usercontent.google.com (satu domain
        // teregistrasi, host beda), tetapi tetap ikut bila hasil
        // tetap di drive.google.com.
        assertEquals(
            "pref=1",
            SocialMediaExtractor.scopedResultCookies(
                "drive.google.com",
                "https://drive.usercontent.google.com/download?id=x&confirm=y",
                cookies, hostOnly
            )
        )
        assertEquals(
            cookies,
            SocialMediaExtractor.scopedResultCookies(
                "drive.google.com", "https://drive.google.com/uc?export=download&id=x",
                cookies, hostOnly
            )
        )
        // stripNamedCookiePairs: nama dicopot, pasangan malformed
        // dipertahankan, yang kosong dibuang.
        assertEquals(
            "a=1; c=3",
            SocialMediaExtractor.stripNamedCookiePairs("a=1; b=2; c=3", setOf("b"))
        )
        assertEquals(
            "aneh; a=1",
            SocialMediaExtractor.stripNamedCookiePairs("b=2; aneh; a=1", setOf("b"))
        )
        assertEquals(
            "a=1; b=2",
            SocialMediaExtractor.stripNamedCookiePairs("a=1; b=2", emptySet())
        )
    }

    @Test
    fun `wiring 2239 - kedua jar memakai parse host-only dan Path`() {
        val src = source(
            "src/main/java/com/tasirin/httpdownloadmanager/util/SocialMediaExtractor.kt"
        )
        // Parse dipakai di kedua situs Set-Cookie (fetchDrive +
        // httpGetWithCookies); Domain asing/akhiran publik ditolak.
        assertEquals(
            2, src.split("val parsed = parseExtractSetCookie(raw)").size - 1
        )
        // Tiga situs gerbang Domain: kedua jar di atas + gerbang
        // penghapusan cookie (issue #2292).
        assertEquals(
            3, src.split("!isDownloadCookieDomainAcceptable(").size - 1
        )
        // Gerbang visibilitas di kedua situs kirim (Path ikut
        // menyaring) + definisinya + delegasi wrapper hasil.
        // Kedua situs akhir kini lewat isExtractJarEntryVisibleForResult
        // (issue #2711: Path halaman final tak menyaring cookie
        // hasil, scoping host tetap lewat gerbang yang sama).
        assertEquals(
            4, src.split("isExtractJarEntryVisible(").size - 1
        )
        assertEquals(
            3, src.split("isExtractJarEntryVisibleForResult(").size - 1
        )
        // Jejak host-only + peta Domain per cookie (issue #2268)
        // diteruskan ke HttpResult dan ke semua pemakaian
        // scopedResultCookies.
        assertTrue(src.contains("return HttpResult(body, cookies, hostOnlyNames, cookieDomains)"))
        assertTrue(src.contains(
            "scopedResultCookies(\"www.instagram.com\", imgUrl, pageCookies, pageHostOnly, pageDomains)"
        ))
        assertTrue(src.contains(
            "scopedResultCookies(\"www.youtube.com\", videoUrl, ytCookies, ytHostOnly, ytDomains)"
        ))
        assertTrue(src.contains(
            "scopedResultCookies(\"www.pornhub.com\", url, cookies, hostOnlyNames, cookieDomains)"
        ))
        // Drive (issue #2253): jejak host-only diteruskan DriveFetch
        // dan cabang konfirmasi memakai scopedResultCookies.
        assertTrue(src.contains(
            "return DriveFetch(current, type, cd, cookiesStr, html, hostOnlyNames, cookieDomains)"
        ))
        assertTrue(src.contains(
            "scopedResultCookies(finalHost, confirmUrl, first.cookies, first.hostOnlyNames, first.cookieDomains)"
        ))
        // Gerbang skema lama tak dirusak.
        assertTrue(src.contains("isJarEntrySendable(secureJarKeys.contains(it.key), currentScheme)"))
    }

    @Test
    fun `openTlsConn helper dibungkus try agar fallback hidup (issue 2798)`() {
        // Pengunci struktural: fetchDrive/httpGetWithCookies/
        // httpPostJson membuka koneksi di luar try badan hop,
        // sehingga lemparan vonis DNS openTlsConn lolos keluar
        // helper dan membatalkan fallback host/strategi pemanggil
        // (mis. host cadangan TikTok tak pernah dicoba). Ketiganya
        // wajib menangkapnya menjadi null.
        val src = source(
            "src/main/java/com/tasirin/httpdownloadmanager/util/SocialMediaExtractor.kt"
        )
        val wrapped = "val conn = try {\n                openTlsConn(current)"
        assertEquals(3, src.split(wrapped).size - 1)
        // Tak ada lagi pembukaan telanjang selevel helper.
        assertTrue(!src.contains("\n            val conn = openTlsConn(current)"))
    }

    private fun source(rel: String): String {
        val found = SourceLocator.findSource(rel)
        assertTrue(
            "$rel tidak ditemukan (user.dir=" + System.getProperty("user.dir") + ")",
            found != null
        )
        return found!!.readText()
    }

    @Test
    fun `isPublicSuffix - akhiran publik dikenali, domain teregistrasi bukan (issue 1956)`() {
        // TLD telanjang + akhiran kurasi dua/tiga/empat lapis.
        assertTrue(SocialMediaExtractor.isPublicSuffix("com"))
        assertTrue(SocialMediaExtractor.isPublicSuffix("co.uk"))
        assertTrue(SocialMediaExtractor.isPublicSuffix("github.io"))
        assertTrue(SocialMediaExtractor.isPublicSuffix("blogspot.com"))
        assertTrue(SocialMediaExtractor.isPublicSuffix("s3.amazonaws.com"))
        assertTrue(SocialMediaExtractor.isPublicSuffix("blob.core.windows.net"))
        // Akhiran regional AWS (4 label) adalah akhiran; label kelima
        // (bucket / id API) sudah domain teregistrasi.
        assertTrue(SocialMediaExtractor.isPublicSuffix("s3.us-east-1.amazonaws.com"))
        assertTrue(SocialMediaExtractor.isPublicSuffix("execute-api.eu-west-1.amazonaws.com"))
        // Suffix baru (#1961): akhiran dua lapis + akhiran regional.
        assertTrue(SocialMediaExtractor.isPublicSuffix("workers.dev"))
        assertTrue(SocialMediaExtractor.isPublicSuffix("duckdns.org"))
        assertTrue(SocialMediaExtractor.isPublicSuffix("ngrok.io"))
        assertTrue(SocialMediaExtractor.isPublicSuffix("repl.co"))
        assertTrue(SocialMediaExtractor.isPublicSuffix("elasticbeanstalk.com"))
        assertTrue(SocialMediaExtractor.isPublicSuffix("us-east-1.elasticbeanstalk.com"))
        assertTrue(SocialMediaExtractor.isPublicSuffix("eu-west-1.elb.amazonaws.com"))
        assertTrue(SocialMediaExtractor.isPublicSuffix("eu-west-1.compute.amazonaws.com"))
        assertTrue(SocialMediaExtractor.isPublicSuffix("us-east-1.rds.amazonaws.com"))
        assertTrue(SocialMediaExtractor.isPublicSuffix("s3-website-us-east-1.amazonaws.com"))
        assertTrue(SocialMediaExtractor.isPublicSuffix("s3-website.us-east-1.amazonaws.com"))
        assertTrue(SocialMediaExtractor.isPublicSuffix("us.ngrok.io"))
        // Fail-closed ccTLD (#1900): dua label tak dikenal di bawah ccTLD.
        assertTrue(SocialMediaExtractor.isPublicSuffix("co.th"))
        // Normalisasi: titik depan/belakang + huruf besar tak mengubah vonis.
        assertTrue(SocialMediaExtractor.isPublicSuffix(".co.uk"))
        assertTrue(SocialMediaExtractor.isPublicSuffix("CO.UK"))
        assertTrue(SocialMediaExtractor.isPublicSuffix(""))
        // BUKAN akhiran: domain teregistrasi (termasuk yang berakhiran
        // suffix kurasi) dan bucket/id API di bawah akhiran AWS.
        assertFalse(SocialMediaExtractor.isPublicSuffix("example.com"))
        assertFalse(SocialMediaExtractor.isPublicSuffix("evil.co.uk"))
        assertFalse(SocialMediaExtractor.isPublicSuffix("a.github.io"))
        assertFalse(SocialMediaExtractor.isPublicSuffix("mybucket.s3.us-east-1.amazonaws.com"))
        // BUKAN akhiran (#1961): tenant di bawah suffix baru + RDS.
        assertFalse(SocialMediaExtractor.isPublicSuffix("a.workers.dev"))
        assertFalse(SocialMediaExtractor.isPublicSuffix("a.ngrok.io"))
        assertFalse(SocialMediaExtractor.isPublicSuffix("a.repl.co"))
        assertFalse(SocialMediaExtractor.isPublicSuffix("myapp.us-east-1.elasticbeanstalk.com"))
        assertFalse(SocialMediaExtractor.isPublicSuffix("a.eu-west-1.elb.amazonaws.com"))
    }

    @Test
    fun `suffix PSL multi-penyewa baru - tenant berbeda tak saling melihat cookie (issue 2002)`() {
        // Issue #2002: 23 entri PSL (Mozilla Public Suffix List versi
        // 2026-12-08) hilang dari daftar kurasi — tenant penyerang di
        // suffix yang sama bisa menanam Domain=.<suffix> lalu cookie
        // itu terkirim ke tenant korban. Semua entri diverifikasi
        // terhadap daftar resmi sebelum diperbaiki; `webflow.io`,
        // `pantheonsite.io`, `bubbleapps.io`, dan `supabase.co`
        // sebelumnya sudah tertutup cabang fail-closed ccTLD (#1900).
        // Akhiran dua lapis: tenant berbeda = pemilik berbeda;
        // subdomain satu tenant tetap berbagi cookie.
        for (suffix in listOf(
            "trycloudflare.com", "myshopify.com", "wixsite.com",
            "webflow.io", "notion.site", "supabase.co", "hf.space",
            "streamlit.app", "ngrok-free.app", "ngrok-free.dev",
            "deno.dev", "azurestaticapps.net", "pantheonsite.io",
            "bubbleapps.io", "square.site", "replit.app",
            "cloudfunctions.net"
        )) {
            assertFalse(SocialMediaExtractor.cookieJarVisible(
                "a.$suffix", "b.$suffix"))
            assertTrue(SocialMediaExtractor.cookieJarVisible(
                "www.a.$suffix", "a.$suffix"))
            assertTrue(SocialMediaExtractor.isPublicSuffix(suffix))
            assertFalse(SocialMediaExtractor.isPublicSuffix("a.$suffix"))
        }
        // Skenario issue: penyerang di evil.trycloudflare.com menanam
        // Domain=.trycloudflare.com — jar engine kini menolaknya di
        // pintu masuk, dan cookie itu tak terlihat tenant korban.
        assertFalse(SocialMediaExtractor.isDownloadCookieDomainAcceptable(
            "evil.trycloudflare.com", ".trycloudflare.com"))
        assertFalse(SocialMediaExtractor.cookieJarVisible(
            "evil.trycloudflare.com", "app.trycloudflare.com"))
        // Cookie untuk domain teregistrasi sendiri tetap sah.
        assertTrue(SocialMediaExtractor.isDownloadCookieDomainAcceptable(
            "a.trycloudflare.com", ".a.trycloudflare.com"))
        // Domain numerik parsial (#2368) ditolak walau suffix host.
        assertFalse(SocialMediaExtractor.isDownloadCookieDomainAcceptable(
            "x.192.168.1.1", "168.1.1"))
        assertFalse(SocialMediaExtractor.isDownloadCookieDomainAcceptable(
            "0x7f.0.0.1", "0.0.1"))
        // Wildcard tiga lapis (`*.run.app`, `*.replit.dev`,
        // `*.azurecontainer.io`): lapis ketiga mana pun adalah akhiran;
        // bentuk regional 4-label `<svc>.<region>.run.app` adalah
        // domain teregistrasi sendiri, bukan dua label.
        assertTrue(SocialMediaExtractor.isPublicSuffix("x.run.app"))
        assertTrue(SocialMediaExtractor.isPublicSuffix("x.replit.dev"))
        assertTrue(SocialMediaExtractor.isPublicSuffix("x.azurecontainer.io"))
        assertFalse(SocialMediaExtractor.isPublicSuffix("run.app"))
        assertFalse(SocialMediaExtractor.isPublicSuffix("replit.dev"))
        assertFalse(SocialMediaExtractor.cookieJarVisible(
            "a.x.run.app", "b.x.run.app"))
        assertTrue(SocialMediaExtractor.cookieJarVisible(
            "www.a.x.run.app", "a.x.run.app"))
        assertFalse(SocialMediaExtractor.cookieJarVisible(
            "svc.region.run.app", "other.region.run.app"))
        assertTrue(SocialMediaExtractor.cookieJarVisible(
            "www.svc.region.run.app", "svc.region.run.app"))
        assertFalse(SocialMediaExtractor.cookieJarVisible(
            "a.replit.dev", "b.replit.dev"))
        assertTrue(SocialMediaExtractor.cookieJarVisible(
            "www.a.x.replit.dev", "a.x.replit.dev"))
        assertFalse(SocialMediaExtractor.cookieJarVisible(
            "a.x.azurecontainer.io", "b.x.azurecontainer.io"))
        assertTrue(SocialMediaExtractor.cookieJarVisible(
            "www.a.x.azurecontainer.io", "a.x.azurecontainer.io"))
        assertFalse(SocialMediaExtractor.isDownloadCookieDomainAcceptable(
            "a.x.run.app", ".x.run.app"))
        // `a.replit.dev` sendiri adalah akhiran, jadi
        // `www.a.replit.dev` adalah domain teregistrasi lain — bukan
        // subdomain satu pemilik (analog s3.amazonaws.com vs bucket).
        assertFalse(SocialMediaExtractor.cookieJarVisible(
            "www.a.replit.dev", "a.replit.dev"))
        // Wildcard empat lapis (`*.r.appspot.com`,
        // `*.compute.herokuapp.com`): kode sebelumnya hanya punya
        // `appspot.com` / `herokuapp.com`, sehingga `x.r.appspot.com`
        // terpotong jadi `r.appspot.com` dan semua tenant versi
        // regional berbagi satu domain teregistrasi.
        assertTrue(SocialMediaExtractor.isPublicSuffix("x.r.appspot.com"))
        assertTrue(SocialMediaExtractor.isPublicSuffix("x.compute.herokuapp.com"))
        assertFalse(SocialMediaExtractor.isPublicSuffix("r.appspot.com"))
        assertFalse(SocialMediaExtractor.isPublicSuffix("compute.herokuapp.com"))
        assertFalse(SocialMediaExtractor.cookieJarVisible(
            "a.x.r.appspot.com", "b.x.r.appspot.com"))
        assertTrue(SocialMediaExtractor.cookieJarVisible(
            "www.a.x.r.appspot.com", "a.x.r.appspot.com"))
        assertFalse(SocialMediaExtractor.cookieJarVisible(
            "a.x.compute.herokuapp.com", "b.x.compute.herokuapp.com"))
        assertTrue(SocialMediaExtractor.cookieJarVisible(
            "www.a.x.compute.herokuapp.com", "a.x.compute.herokuapp.com"))
        assertFalse(SocialMediaExtractor.isDownloadCookieDomainAcceptable(
            "a.x.r.appspot.com", ".x.r.appspot.com"))
        // Tiga lapis persis (`up.railway.app`): deployment berbeda di
        // bawahnya adalah pemilik berbeda.
        assertTrue(SocialMediaExtractor.isPublicSuffix("up.railway.app"))
        assertFalse(SocialMediaExtractor.isPublicSuffix("a.up.railway.app"))
        assertFalse(SocialMediaExtractor.cookieJarVisible(
            "a.up.railway.app", "b.up.railway.app"))
        assertTrue(SocialMediaExtractor.cookieJarVisible(
            "www.a.up.railway.app", "a.up.railway.app"))
    }

    @Test
    fun `suffix PSL multi-penyewa di bawah gTLD - tenant berbeda tak saling melihat cookie (issue 2030)`() {
        // Issue #2030: 8 entri PSL (Mozilla Public Suffix List versi
        // 2026-12-09) hilang dari daftar kurasi — tenant penyerang di
        // suffix yang sama bisa menanam Domain=.<suffix> lalu cookie
        // itu terkirim ke tenant korban. Semua entri diverifikasi
        // terhadap daftar resmi sebelum diperbaiki. Berbeda dengan
        // #2002, keenam suffix dua lapis ini TIDAK tertutup cabang
        // fail-closed ccTLD (#1900): label terakhirnya (`website`,
        // `page`, `app`, `run`) panjangnya 3-7 huruf.
        // Akhiran dua lapis: tenant berbeda = pemilik berbeda;
        // subdomain satu tenant tetap berbagi cookie.
        for (suffix in listOf(
            "framer.website", "framer.app", "codeberg.page",
            "zeabur.app", "edgecompute.app", "cloud.run"
        )) {
            assertFalse(SocialMediaExtractor.cookieJarVisible(
                "a.$suffix", "b.$suffix"))
            assertTrue(SocialMediaExtractor.cookieJarVisible(
                "www.a.$suffix", "a.$suffix"))
            assertTrue(SocialMediaExtractor.isPublicSuffix(suffix))
            assertFalse(SocialMediaExtractor.isPublicSuffix("a.$suffix"))
        }
        // Tiga lapis persis (`my.canva.site`): situs Canva berbeda di
        // bawahnya adalah pemilik berbeda — tempatnya daftar tiga
        // lapis, BUKAN dua lapis: `registrableDomainOf` hanya
        // membandingkan dua label terakhir dengan daftar dua lapis,
        // sehingga entri tiga lapis di sana tak pernah memotong host
        // empat label (`a.my.canva.site` vs `b.my.canva.site` tetap
        // dipetakan ke `canva.site` yang sama).
        assertTrue(SocialMediaExtractor.isPublicSuffix("my.canva.site"))
        assertFalse(SocialMediaExtractor.isPublicSuffix("a.my.canva.site"))
        assertFalse(SocialMediaExtractor.cookieJarVisible(
            "a.my.canva.site", "b.my.canva.site"))
        assertTrue(SocialMediaExtractor.cookieJarVisible(
            "www.a.my.canva.site", "a.my.canva.site"))
        assertFalse(SocialMediaExtractor.isDownloadCookieDomainAcceptable(
            "a.my.canva.site", ".my.canva.site"))
        // Skenario issue: penyerang di evil.framer.website menanam
        // Domain=.framer.website — jar engine kini menolaknya di
        // pintu masuk, dan cookie itu tak terlihat tenant korban.
        assertFalse(SocialMediaExtractor.isDownloadCookieDomainAcceptable(
            "evil.framer.website", ".framer.website"))
        assertFalse(SocialMediaExtractor.cookieJarVisible(
            "evil.framer.website", "victim.framer.website"))
        // Cookie untuk domain teregistrasi sendiri tetap sah.
        assertTrue(SocialMediaExtractor.isDownloadCookieDomainAcceptable(
            "a.framer.website", ".a.framer.website"))
        // Wildcard tiga lapis (`*.gateway.dev`): lapis ketiga mana pun
        // adalah akhiran; dasarnya sendiri BUKAN akhiran — pola yang
        // sama dengan `*.run.app` di #2002.
        assertTrue(SocialMediaExtractor.isPublicSuffix("x.gateway.dev"))
        assertFalse(SocialMediaExtractor.isPublicSuffix("gateway.dev"))
        assertFalse(SocialMediaExtractor.isPublicSuffix("a.x.gateway.dev"))
        assertFalse(SocialMediaExtractor.cookieJarVisible(
            "a.x.gateway.dev", "b.x.gateway.dev"))
        assertTrue(SocialMediaExtractor.cookieJarVisible(
            "www.a.x.gateway.dev", "a.x.gateway.dev"))
        assertFalse(SocialMediaExtractor.isDownloadCookieDomainAcceptable(
            "a.x.gateway.dev", ".x.gateway.dev"))
    }

    @Test
    fun `suffix PSL multi-penyewa susulan 2030 - entri baru dikenali, entri bukan PSL tetap tidak (issue 2055)`() {
        // Issue #2055 (susulan #2030): 18 entri dua lapis + 9 entri
        // tiga lapis + 2 entri empat lapis PSL (Mozilla Public Suffix
        // List versi 2026-12-08) masih hilang dari daftar kurasi —
        // tenant penyerang bisa menanam Domain=.<suffix> lalu cookie
        // itu terkirim ke tenant korban. Pola yang sama dengan #2030:
        // tenant berbeda tak saling melihat cookie, subdomain satu
        // tenant tetap berbagi cookie, dan jar menolak Domain suffix
        // di pintu masuk.
        // Akhiran dua lapis (18 entri).
        for (suffix in listOf(
            "amplifyapp.com", "js.org", "trafficmanager.net",
            "r2.dev", "convex.site", "hasura.app", "deno.net",
            "streamlitapp.com", "hopto.org", "altervista.org",
            "bearblog.dev", "strapiapp.com", "typedream.app",
            "flutterflow.app", "outsystemscloud.com", "sellfy.store",
            "wpenginepowered.com", "convex.cloud"
        )) {
            assertFalse(SocialMediaExtractor.cookieJarVisible(
                "a.$suffix", "b.$suffix"))
            assertTrue(SocialMediaExtractor.cookieJarVisible(
                "www.a.$suffix", "a.$suffix"))
            assertTrue(SocialMediaExtractor.isPublicSuffix(suffix))
            assertFalse(SocialMediaExtractor.isPublicSuffix("a.$suffix"))
        }
        // Akhiran tiga lapis persis (9 entri): situs/deployment
        // berbeda di bawahnya adalah pemilik berbeda.
        for (suffix in listOf(
            "servicebus.windows.net",
            "eu-west-1.convex.site", "us-east-1.convex.site",
            "sandbox.deno.net", "media.strapiapp.com",
            "js.wpenginepowered.com",
            "eu-west-1.convex.cloud", "us-east-1.convex.cloud",
            "static.observableusercontent.com"
        )) {
            assertTrue(SocialMediaExtractor.isPublicSuffix(suffix))
            assertFalse(SocialMediaExtractor.isPublicSuffix("a.$suffix"))
            assertFalse(SocialMediaExtractor.cookieJarVisible(
                "a.$suffix", "b.$suffix"))
            assertTrue(SocialMediaExtractor.cookieJarVisible(
                "www.a.$suffix", "a.$suffix"))
            assertFalse(SocialMediaExtractor.isDownloadCookieDomainAcceptable(
                "a.$suffix", ".$suffix"))
        }
        // Akhiran empat lapis persis (2 entri): `file`/`web` Azure
        // Storage — akun berbeda di bawahnya adalah pemilik berbeda.
        // Keduanya empat label, jadi tempatnya daftar empat lapis
        // bersama `blob.core.windows.net`, BUKAN daftar tiga lapis:
        // `registrableDomainOf` hanya membandingkan tiga label
        // terakhir dengan daftar tiga lapis.
        for (suffix in listOf(
            "file.core.windows.net", "web.core.windows.net"
        )) {
            assertTrue(SocialMediaExtractor.isPublicSuffix(suffix))
            assertFalse(SocialMediaExtractor.isPublicSuffix("a.$suffix"))
            assertFalse(SocialMediaExtractor.cookieJarVisible(
                "a.$suffix", "b.$suffix"))
            assertTrue(SocialMediaExtractor.cookieJarVisible(
                "www.a.$suffix", "a.$suffix"))
            assertFalse(SocialMediaExtractor.isDownloadCookieDomainAcceptable(
                "a.$suffix", ".$suffix"))
        }
        // Skenario issue: penyerang di evil.amplifyapp.com menanam
        // Domain=.amplifyapp.com — jar engine kini menolaknya di
        // pintu masuk, dan cookie itu tak terlihat tenant korban.
        assertFalse(SocialMediaExtractor.isDownloadCookieDomainAcceptable(
            "evil.amplifyapp.com", ".amplifyapp.com"))
        assertFalse(SocialMediaExtractor.cookieJarVisible(
            "evil.amplifyapp.com", "victim.amplifyapp.com"))
        // Cookie untuk domain teregistrasi sendiri tetap sah.
        assertTrue(SocialMediaExtractor.isDownloadCookieDomainAcceptable(
            "a.amplifyapp.com", ".a.amplifyapp.com"))
        // Dicek dan TIDAK ada di PSL 2026-12-08 — JANGAN dientri,
        // jadi tetap BUKAN akhiran publik: `observableusercontent.com`
        // telanjang (hanya bentuk `static.`-nya yang masuk PSL),
        // `queue`/`table.core.windows.net` (hanya
        // `blob`/`file`/`web.core.windows.net` yang masuk PSL).
        for (bukanSuffix in listOf(
            "framer.site", "budibase.app", "cloudapp.azure.com",
            "queue.core.windows.net", "table.core.windows.net",
            "observableusercontent.com"
        )) {
            assertFalse(SocialMediaExtractor.isPublicSuffix(bukanSuffix))
        }
    }

    @Test
    fun `suffix PSL Azure dua lapis - entri baru dikenali, tenant tak saling melihat cookie (issue 2079)`() {
        // Issue #2079 (susulan #2055): 5 entri dua lapis PSL (Mozilla
        // Public Suffix List versi 2026-12-08) masih hilang dari daftar
        // kurasi — tenant penyerang bisa menanam Domain=.<suffix> lalu
        // cookie itu terkirim ke tenant korban. Pola yang sama dengan
        // #2055: tenant berbeda tak saling melihat cookie, subdomain
        // satu tenant tetap berbagi cookie, dan jar menolak Domain
        // suffix di pintu masuk. Kelimanya DUA label (azurefd.net
        // dst.), jadi tempatnya daftar dua lapis — BUKAN tiga lapis
        // (alasan yang sama seperti `my.canva.site` #2030).
        for (suffix in listOf(
            "azurefd.net", "azureedge.net", "azure-api.net",
            "azure-mobile.net", "cloudapp.net"
        )) {
            assertFalse(SocialMediaExtractor.cookieJarVisible(
                "a.$suffix", "b.$suffix"))
            assertTrue(SocialMediaExtractor.cookieJarVisible(
                "www.a.$suffix", "a.$suffix"))
            assertTrue(SocialMediaExtractor.isPublicSuffix(suffix))
            assertFalse(SocialMediaExtractor.isPublicSuffix("a.$suffix"))
        }
        // Skenario issue: penyerang di penyerang.azurefd.net menanam
        // Domain=.azurefd.net — jar engine kini menolaknya di pintu
        // masuk, dan cookie itu tak terlihat tenant korban.
        assertFalse(SocialMediaExtractor.isDownloadCookieDomainAcceptable(
            "penyerang.azurefd.net", ".azurefd.net"))
        assertFalse(SocialMediaExtractor.cookieJarVisible(
            "penyerang.azurefd.net", "korban.azurefd.net"))
        // Cookie untuk domain teregistrasi sendiri tetap sah.
        assertTrue(SocialMediaExtractor.isDownloadCookieDomainAcceptable(
            "a.azurefd.net", ".a.azurefd.net"))
        // `usgovcloudapp.net` dulu di luar daftar final issue ini,
        // tetapi susulan berikutnya mengentrinya sebagai akhiran
        // publik dua lapis yang sama — kini dikenali, bukan lagi
        // pengecualian.
        assertTrue(SocialMediaExtractor.isPublicSuffix("usgovcloudapp.net"))
        assertFalse(SocialMediaExtractor.cookieJarVisible(
            "a.usgovcloudapp.net", "b.usgovcloudapp.net"))
    }


    @Test
    fun `suffix PSL Azure tiga lapis - stamp regional dan wildcard p dikenali, tenant tak saling melihat cookie (issue 2080)`() {
        // Issue #2080 (susulan #2055/#2079): suffix PSL tiga lapis Azure
        // masih lolos — tenant penyerang di stamp/region yang sama bisa
        // menanam Domain=.<stamp> lalu cookie itu terkirim ke tenant
        // korban. Semua entri di bawah diverifikasi terhadap Mozilla
        // Public Suffix List resmi versi 2026-12-08 (COMMIT
        // 46320cb23b6d1c992705ca025e47ff1ec3e2e3a5): 12 entri
        // `azurestaticapps.net` bernomor/regional + 71 stamp
        // `<region>-01.azurewebsites.net` + wildcard `*.p.azurewebsites.net`.
        // Ketiganya TIGA label (stamp/static) atau EMPAT label lewat
        // wildcard (p), jadi tempatnya `THREE_LEVEL_PUBLIC_SUFFIXES`
        // dan `FOUR_LEVEL_SUFFIX_BASES` — BUKAN daftar dua lapis
        // (alasan yang sama seperti `my.canva.site` #2030).
        // Stamp regional App Service: tenant berbeda = pemilik berbeda;
        // subdomain satu tenant tetap berbagi cookie.
        for (suffix in listOf(
            "australiacentral-01.azurewebsites.net", "australiacentral2-01.azurewebsites.net", "australiaeast-01.azurewebsites.net",
            "australiasoutheast-01.azurewebsites.net", "austriaeast-01.azurewebsites.net", "belgiumcentral-01.azurewebsites.net",
            "brazilsouth-01.azurewebsites.net", "brazilsoutheast-01.azurewebsites.net", "canadacentral-01.azurewebsites.net",
            "canadaeast-01.azurewebsites.net", "centralindia-01.azurewebsites.net", "centralus-01.azurewebsites.net",
            "centraluseuap-01.azurewebsites.net", "chilecentral-01.azurewebsites.net", "denmarkeast-01.azurewebsites.net",
            "eastasia-01.azurewebsites.net", "eastasiastage-01.azurewebsites.net", "eastus-01.azurewebsites.net",
            "eastus2-01.azurewebsites.net", "eastus2euap-01.azurewebsites.net", "eastus3-01.azurewebsites.net",
            "francecentral-01.azurewebsites.net", "francesouth-01.azurewebsites.net", "germanynorth-01.azurewebsites.net",
            "germanywestcentral-01.azurewebsites.net", "indiasouthcentral-01.azurewebsites.net", "indonesiacentral-01.azurewebsites.net",
            "israelcentral-01.azurewebsites.net", "israelnorthwest-01.azurewebsites.net", "italynorth-01.azurewebsites.net",
            "japaneast-01.azurewebsites.net", "japanwest-01.azurewebsites.net", "jioindiacentral-01.azurewebsites.net",
            "jioindiawest-01.azurewebsites.net", "koreacentral-01.azurewebsites.net", "koreasouth-01.azurewebsites.net",
            "malaysiawest-01.azurewebsites.net", "mexicocentral-01.azurewebsites.net", "newzealandnorth-01.azurewebsites.net",
            "northcentralus-01.azurewebsites.net", "northcentralusstage-01.azurewebsites.net", "northeastus5-01.azurewebsites.net",
            "northeurope-01.azurewebsites.net", "norwayeast-01.azurewebsites.net", "norwaywest-01.azurewebsites.net",
            "polandcentral-01.azurewebsites.net", "qatarcentral-01.azurewebsites.net", "southafricanorth-01.azurewebsites.net",
            "southafricawest-01.azurewebsites.net", "southcentralus-01.azurewebsites.net", "southcentralus2-01.azurewebsites.net",
            "southeastasia-01.azurewebsites.net", "southeastus5-01.azurewebsites.net", "southindia-01.azurewebsites.net",
            "spaincentral-01.azurewebsites.net", "swedencentral-01.azurewebsites.net", "swedensouth-01.azurewebsites.net",
            "switzerlandnorth-01.azurewebsites.net", "switzerlandwest-01.azurewebsites.net", "taiwannorth-01.azurewebsites.net",
            "taiwannorthwest-01.azurewebsites.net", "uaecentral-01.azurewebsites.net", "uaenorth-01.azurewebsites.net",
            "uksouth-01.azurewebsites.net", "ukwest-01.azurewebsites.net", "westcentralus-01.azurewebsites.net",
            "westeurope-01.azurewebsites.net", "westindia-01.azurewebsites.net", "westus-01.azurewebsites.net",
            "westus2-01.azurewebsites.net", "westus3-01.azurewebsites.net"
        )) {
            assertFalse(SocialMediaExtractor.cookieJarVisible(
                "a.$suffix", "b.$suffix"))
            assertTrue(SocialMediaExtractor.cookieJarVisible(
                "www.a.$suffix", "a.$suffix"))
            assertTrue(SocialMediaExtractor.isPublicSuffix(suffix))
            assertFalse(SocialMediaExtractor.isPublicSuffix("a.$suffix"))
        }
        // Static Web Apps bernomor (1.-7.) dan regional.
        for (suffix in listOf(
            "1.azurestaticapps.net", "2.azurestaticapps.net", "3.azurestaticapps.net",
            "4.azurestaticapps.net", "5.azurestaticapps.net", "6.azurestaticapps.net",
            "7.azurestaticapps.net", "centralus.azurestaticapps.net", "eastasia.azurestaticapps.net",
            "eastus2.azurestaticapps.net", "westeurope.azurestaticapps.net", "westus2.azurestaticapps.net"
        )) {
            assertFalse(SocialMediaExtractor.cookieJarVisible(
                "a.$suffix", "b.$suffix"))
            assertTrue(SocialMediaExtractor.cookieJarVisible(
                "www.a.$suffix", "a.$suffix"))
            assertTrue(SocialMediaExtractor.isPublicSuffix(suffix))
            assertFalse(SocialMediaExtractor.isPublicSuffix("a.$suffix"))
        }
        // Wildcard empat lapis (`*.p.azurewebsites.net`): lapis keempat
        // mana pun di bawah `p.azurewebsites.net` adalah akhiran publik;
        // dasarnya sendiri BUKAN akhiran (seperti `r.appspot.com`).
        assertTrue(SocialMediaExtractor.isPublicSuffix("x.p.azurewebsites.net"))
        assertTrue(SocialMediaExtractor.isPublicSuffix("eu.p.azurewebsites.net"))
        assertFalse(SocialMediaExtractor.isPublicSuffix("p.azurewebsites.net"))
        assertFalse(SocialMediaExtractor.cookieJarVisible(
            "app1.x.p.azurewebsites.net", "app2.x.p.azurewebsites.net"))
        assertTrue(SocialMediaExtractor.cookieJarVisible(
            "www.app1.x.p.azurewebsites.net", "app1.x.p.azurewebsites.net"))
        assertFalse(SocialMediaExtractor.isDownloadCookieDomainAcceptable(
            "app1.x.p.azurewebsites.net", ".x.p.azurewebsites.net"))
        // Skenario issue: penyerang di appjahat.eastus-01.azurewebsites.net
        // menanam Domain=.eastus-01.azurewebsites.net — jar engine kini
        // menolaknya di pintu masuk, dan cookie itu tak terlihat tenant
        // korban di appkorban.eastus-01.azurewebsites.net.
        assertFalse(SocialMediaExtractor.isDownloadCookieDomainAcceptable(
            "appjahat.eastus-01.azurewebsites.net", ".eastus-01.azurewebsites.net"))
        assertFalse(SocialMediaExtractor.cookieJarVisible(
            "appjahat.eastus-01.azurewebsites.net", "appkorban.eastus-01.azurewebsites.net"))
        // Cookie untuk domain teregistrasi sendiri tetap sah.
        assertTrue(SocialMediaExtractor.isDownloadCookieDomainAcceptable(
            "app.eastus-01.azurewebsites.net", ".app.eastus-01.azurewebsites.net"))
        assertTrue(SocialMediaExtractor.isDownloadCookieDomainAcceptable(
            "app.1.azurestaticapps.net", ".app.1.azurestaticapps.net"))
        // `azurewebsites.us` (juga entri PSL) SENGAJA tak dientri —
        // di luar daftar final issue. Ia tetap tertutup cabang fail-closed
        // ccTLD #1900 sebagai akhiran, jadi tidak diasersi di sini.
    }

    @Test
    fun `suffix PSL ngrok dua lapis - entri baru dikenali, tenant tak saling melihat cookie (issue 2081)`() {
        // Issue #2081 (susulan #1961/#2002): 4 entri dua lapis PSL
        // (Mozilla Public Suffix List resmi versi 2026-12-08, COMMIT
        // 46320cb23b6d1c992705ca025e47ff1ec3e2e3a5 — diverifikasi
        // langsung dari `public_suffix_list.dat`, baris 15293-15306)
        // masih hilang dari daftar kurasi — tenant penyerang di satu
        // tunnel ngrok bisa menanam Domain=.ngrok.app lalu cookie itu
        // terkirim ke tunnel korban. Pola yang sama dengan #2079:
        // tenant berbeda tak saling melihat cookie, subdomain satu
        // tenant tetap berbagi cookie, dan jar menolak Domain suffix
        // di pintu masuk. Keempatnya DUA label (ngrok.app dst.), jadi
        // tempatnya daftar dua lapis — BUKAN tiga lapis (alasan yang
        // sama seperti `my.canva.site` #2030). `.app`/`.dev`/`.pizza`/
        // `.pro` adalah gTLD, jadi cabang fail-closed ccTLD #1900
        // tidak menutup keempatnya — entri eksplisit ini satu-satunya
        // penutup.
        for (suffix in listOf(
            "ngrok.app", "ngrok.dev", "ngrok.pizza", "ngrok.pro"
        )) {
            assertFalse(SocialMediaExtractor.cookieJarVisible(
                "a.$suffix", "b.$suffix"))
            assertTrue(SocialMediaExtractor.cookieJarVisible(
                "www.a.$suffix", "a.$suffix"))
            assertTrue(SocialMediaExtractor.isPublicSuffix(suffix))
            assertFalse(SocialMediaExtractor.isPublicSuffix("a.$suffix"))
        }
        // Skenario issue: penyerang di penyerang.ngrok.app menanam
        // Domain=.ngrok.app — jar engine kini menolaknya di pintu
        // masuk, dan cookie itu tak terlihat tunnel korban.
        assertFalse(SocialMediaExtractor.isDownloadCookieDomainAcceptable(
            "penyerang.ngrok.app", ".ngrok.app"))
        assertFalse(SocialMediaExtractor.cookieJarVisible(
            "penyerang.ngrok.app", "korban.ngrok.app"))
        // Cookie untuk domain teregistrasi sendiri tetap sah.
        assertTrue(SocialMediaExtractor.isDownloadCookieDomainAcceptable(
            "a.ngrok.app", ".a.ngrok.app"))
        assertTrue(SocialMediaExtractor.isDownloadCookieDomainAcceptable(
            "a.ngrok.dev", ".a.ngrok.dev"))
        // `ngrok.io` dan `ngrok-free.app`/`ngrok-free.dev` sudah
        // dientri (#1961/#2002) — dikunci di sini supaya regresi
        // penghapusan ketahuan, bukan sebagai entri baru.
        assertTrue(SocialMediaExtractor.isPublicSuffix("ngrok.io"))
        assertTrue(SocialMediaExtractor.isPublicSuffix("ngrok-free.app"))
        assertTrue(SocialMediaExtractor.isPublicSuffix("ngrok-free.dev"))
    }

    @Test
    fun `suffix PSL susulan 2081 - 14 dua lapis + 4 tiga lapis + 3 wildcard dikenali, tenant tak saling melihat cookie (issue 2115)`() {
        // Issue #2115 (susulan #2081): 14 entri dua lapis + 4 entri
        // tiga lapis eksak + 3 wildcard PSL (Mozilla Public Suffix
        // List resmi versi 2026-12-08, COMMIT
        // 46320cb23b6d1c992705ca025e47ff1ec3e2e3a5) masih hilang dari
        // daftar kurasi — tenant penyerang di platform itu bisa
        // menanam Domain=.csb.app (dst.) lalu cookie sesi itu terkirim
        // ke tenant korban. Pola yang sama dengan #2081: tenant
        // berbeda tak saling melihat cookie, subdomain satu tenant
        // tetap berbagi cookie, dan jar menolak Domain suffix di
        // pintu masuk. Dua lapis ke `TWO_LEVEL_PUBLIC_SUFFIXES`,
        // tiga lapis eksak ke `THREE_LEVEL_PUBLIC_SUFFIXES`,
        // `*.digitaloceanspaces.com`/`*.devinapps.com` ke
        // `WILDCARD_THREE_LEVEL_BASES`, dan
        // `*.azure.databricksapps.com` ke `FOUR_LEVEL_SUFFIX_BASES`
        // (dasar tiga lapis — wildcard empat lapis seperti
        // `*.p.azurewebsites.net` #2080, BUKAN daftar tiga lapis).
        for (suffix in listOf(
            "csb.app", "convex.app", "ondigitalocean.app", "codepen.app",
            "codepen.dev", "deployagent.com", "draftbit.dev", "drayddns.com",
            "dreamhosters.com", "durumis.com", "tunk.org", "crbts.app",
            "corespeed.app", "codigate.app"
        )) {
            assertFalse(SocialMediaExtractor.cookieJarVisible(
                "a.$suffix", "b.$suffix"))
            assertTrue(SocialMediaExtractor.cookieJarVisible(
                "www.a.$suffix", "a.$suffix"))
            assertTrue(SocialMediaExtractor.isPublicSuffix(suffix))
            assertFalse(SocialMediaExtractor.isPublicSuffix("a.$suffix"))
        }
        // Tiga lapis eksak: Databricks Apps dan pratinjau CodeSandbox.
        for (suffix in listOf(
            "aws.databricksapps.com", "gcp.databricksapps.com",
            "aws-gov.databricksapps.us", "preview.csb.app"
        )) {
            assertFalse(SocialMediaExtractor.cookieJarVisible(
                "a.$suffix", "b.$suffix"))
            assertTrue(SocialMediaExtractor.cookieJarVisible(
                "www.a.$suffix", "a.$suffix"))
            assertTrue(SocialMediaExtractor.isPublicSuffix(suffix))
            assertFalse(SocialMediaExtractor.isPublicSuffix("a.$suffix"))
        }
        // Wildcard tiga lapis (`*.digitaloceanspaces.com`,
        // `*.devinapps.com`): lapis ketiga mana pun di bawah dasarnya
        // adalah akhiran publik; dasarnya sendiri BUKAN akhiran
        // (seperti `*.gateway.dev` #2030).
        for (base in listOf("digitaloceanspaces.com", "devinapps.com")) {
            assertTrue(SocialMediaExtractor.isPublicSuffix("x.$base"))
            assertTrue(SocialMediaExtractor.isPublicSuffix("eu-west-1.$base"))
            assertFalse(SocialMediaExtractor.isPublicSuffix(base))
            assertFalse(SocialMediaExtractor.isPublicSuffix("a.x.$base"))
            assertFalse(SocialMediaExtractor.cookieJarVisible(
                "app1.x.$base", "app2.x.$base"))
            assertTrue(SocialMediaExtractor.cookieJarVisible(
                "www.app1.x.$base", "app1.x.$base"))
        }
        // Wildcard empat lapis (`*.azure.databricksapps.com`): lapis
        // keempat mana pun di bawah `azure.databricksapps.com` adalah
        // akhiran publik; dasarnya sendiri BUKAN akhiran (seperti
        // `*.p.azurewebsites.net` #2080).
        assertTrue(SocialMediaExtractor.isPublicSuffix("x.azure.databricksapps.com"))
        assertTrue(SocialMediaExtractor.isPublicSuffix("eu.azure.databricksapps.com"))
        assertFalse(SocialMediaExtractor.isPublicSuffix("azure.databricksapps.com"))
        assertFalse(SocialMediaExtractor.isPublicSuffix("a.x.azure.databricksapps.com"))
        assertFalse(SocialMediaExtractor.cookieJarVisible(
            "app1.x.azure.databricksapps.com", "app2.x.azure.databricksapps.com"))
        assertTrue(SocialMediaExtractor.cookieJarVisible(
            "www.app1.x.azure.databricksapps.com", "app1.x.azure.databricksapps.com"))
        assertFalse(SocialMediaExtractor.isDownloadCookieDomainAcceptable(
            "app1.x.azure.databricksapps.com", ".x.azure.databricksapps.com"))
        // Skenario issue: penyerang di evil.csb.app menanam
        // Domain=.csb.app — jar engine kini menolaknya di pintu
        // masuk, dan cookie itu tak terlihat tenant korban di
        // korban.csb.app. Pola yang sama untuk wildcard: penyerang
        // di bucket penyerang menanam Domain=.x.digitaloceanspaces.com.
        assertFalse(SocialMediaExtractor.isDownloadCookieDomainAcceptable(
            "evil.csb.app", ".csb.app"))
        assertFalse(SocialMediaExtractor.cookieJarVisible(
            "evil.csb.app", "korban.csb.app"))
        assertFalse(SocialMediaExtractor.isDownloadCookieDomainAcceptable(
            "evil.aws.databricksapps.com", ".aws.databricksapps.com"))
        assertFalse(SocialMediaExtractor.isDownloadCookieDomainAcceptable(
            "app1.x.digitaloceanspaces.com", ".x.digitaloceanspaces.com"))
        assertFalse(SocialMediaExtractor.cookieJarVisible(
            "app1.x.digitaloceanspaces.com", "app2.x.digitaloceanspaces.com"))
        // Cookie untuk domain teregistrasi sendiri tetap sah.
        assertTrue(SocialMediaExtractor.isDownloadCookieDomainAcceptable(
            "a.csb.app", ".a.csb.app"))
        assertTrue(SocialMediaExtractor.isDownloadCookieDomainAcceptable(
            "a.aws.databricksapps.com", ".a.aws.databricksapps.com"))
        assertTrue(SocialMediaExtractor.isDownloadCookieDomainAcceptable(
            "app1.x.digitaloceanspaces.com", ".app1.x.digitaloceanspaces.com"))
        assertTrue(SocialMediaExtractor.isDownloadCookieDomainAcceptable(
            "app1.x.azure.databricksapps.com", ".app1.x.azure.databricksapps.com"))
        // Yang SENGAJA tak dientri tidak diasersi sebagai akhiran
        // di sini: `gitbook.io`, `dedyn.io`, `ctfd.io`, dan `dy.fi`
        // sudah tertutup cabang fail-closed ccTLD #1900 (TLD dua
        // huruf) — `isPublicSuffix` tetap true untuk keduanya lewat
        // cabang itu, jadi asersi `assertFalse` di sini akan salah;
        // yang tidak ada di PSL (`stackblitz.io` dst.) di luar
        // cakupan uji ini.
    }

    @Test
    fun `suffix PSL Akamai + Fastly - entri baru dikenali, tenant tak saling melihat cookie (issue 2139)`() {
        // Issue #2139 (susulan #2115): 2 entri dua lapis Akamai
        // (edgekey.net, edgesuite.net) + 7 entri Fastly (Mozilla
        // Public Suffix List resmi, diverifikasi terhadap daftar
        // yang diambil 2026-12-10) masih hilang dari daftar kurasi
        // — tenant penyerang di CDN itu bisa menanam
        // Domain=.edgekey.net / .a.ssl.fastly.net (dst.) lalu cookie
        // sesi itu terkirim ke tenant korban. Pola yang sama dengan
        // #2115: tenant berbeda tak saling melihat cookie, subdomain
        // satu tenant tetap berbagi cookie, dan jar menolak Domain
        // suffix di pintu masuk. Dua lapis ke
        // `TWO_LEVEL_PUBLIC_SUFFIXES`; tiga lapis Fastly
        // (`freetls`/`map`) ke `THREE_LEVEL_PUBLIC_SUFFIXES`;
        // lima lapis Fastly yang EMPAT label
        // (`a/global.prod`, `a/b/global.ssl`) ke
        // `FOUR_LEVEL_PUBLIC_SUFFIXES` — `registrableDomainOf` hanya
        // membandingkan empat label terakhir dengan daftar itu, jadi
        // di daftar tiga lapis keduanya tak pernah memotong host lima
        // label dan dua tenant tetap terpetakan ke `fastly.net`.
        for (suffix in listOf("edgekey.net", "edgesuite.net")) {
            assertFalse(SocialMediaExtractor.cookieJarVisible(
                "a.$suffix", "b.$suffix"))
            assertTrue(SocialMediaExtractor.cookieJarVisible(
                "www.a.$suffix", "a.$suffix"))
            assertTrue(SocialMediaExtractor.isPublicSuffix(suffix))
            assertFalse(SocialMediaExtractor.isPublicSuffix("a.$suffix"))
        }
        // Tiga lapis Fastly: tenant berbeda di bawahnya adalah
        // pemilik berbeda; satu tenant tetap berbagi cookie dengan
        // subdomainnya sendiri.
        for (suffix in listOf("freetls.fastly.net", "map.fastly.net")) {
            assertTrue(SocialMediaExtractor.isPublicSuffix(suffix))
            assertFalse(SocialMediaExtractor.isPublicSuffix("a.$suffix"))
            assertFalse(SocialMediaExtractor.cookieJarVisible(
                "a.$suffix", "b.$suffix"))
            assertTrue(SocialMediaExtractor.cookieJarVisible(
                "www.a.$suffix", "a.$suffix"))
            assertFalse(SocialMediaExtractor.isDownloadCookieDomainAcceptable(
                "a.$suffix", ".$suffix"))
        }
        // Empat lapis Fastly: pola yang sama, dengan satu label lagi.
        for (suffix in listOf(
            "a.prod.fastly.net", "global.prod.fastly.net",
            "a.ssl.fastly.net", "b.ssl.fastly.net", "global.ssl.fastly.net"
        )) {
            assertTrue(SocialMediaExtractor.isPublicSuffix(suffix))
            assertFalse(SocialMediaExtractor.isPublicSuffix("x.$suffix"))
            assertFalse(SocialMediaExtractor.cookieJarVisible(
                "x.$suffix", "y.$suffix"))
            assertTrue(SocialMediaExtractor.cookieJarVisible(
                "www.x.$suffix", "x.$suffix"))
            assertFalse(SocialMediaExtractor.isDownloadCookieDomainAcceptable(
                "x.$suffix", ".$suffix"))
        }
        // Skenario issue: penyerang di jahat.edgekey.net menanam
        // Domain=.edgekey.net — jar engine kini menolaknya di pintu
        // masuk, dan cookie itu tak terlihat tenant korban di
        // korban.edgekey.net. Pola yang sama untuk Fastly: penyerang
        // di x.a.ssl.fastly.net menanam Domain=.a.ssl.fastly.net.
        assertFalse(SocialMediaExtractor.isDownloadCookieDomainAcceptable(
            "jahat.edgekey.net", ".edgekey.net"))
        assertFalse(SocialMediaExtractor.cookieJarVisible(
            "jahat.edgekey.net", "korban.edgekey.net"))
        assertFalse(SocialMediaExtractor.isDownloadCookieDomainAcceptable(
            "jahat.edgesuite.net", ".edgesuite.net"))
        assertFalse(SocialMediaExtractor.isDownloadCookieDomainAcceptable(
            "x.a.ssl.fastly.net", ".a.ssl.fastly.net"))
        assertFalse(SocialMediaExtractor.cookieJarVisible(
            "x.a.ssl.fastly.net", "y.a.ssl.fastly.net"))
        // Cookie untuk domain teregistrasi sendiri tetap sah.
        assertTrue(SocialMediaExtractor.isDownloadCookieDomainAcceptable(
            "a.edgekey.net", ".a.edgekey.net"))
        assertTrue(SocialMediaExtractor.isDownloadCookieDomainAcceptable(
            "x.a.ssl.fastly.net", ".x.a.ssl.fastly.net"))
        // Yang SENGAJA tak dientri tetap BUKAN akhiran publik:
        // `fastly.net` telanjang bukan entri PSL. `akamai.net` DULU
        // diasersi di sini bukan entri PSL mengikuti komentar #2139
        // yang salah — koreksi #2254: ia entri PSL (L11357) dan kini
        // dientri, jadi asersinya pindah ke tes issue 2254 di bawah.
        assertFalse(SocialMediaExtractor.isPublicSuffix("fastly.net"))
    }

    @Test
    fun `suffix PSL Akamai-Fastly susulan - 9 entri + 5 staging dientri, tenant tak saling melihat cookie (issue 2254)`() {
        // Issue #2254 (susulan #2139): komentar #2139 yang menyebut
        // `akamai.net` "bukan entri PSL" salah terhadap PSL resmi
        // versi 2026-12-08 — `akamai.net` ADA di PSL (L11357),
        // begitu pula 4 entri Akamai lain dan 3 entri Fastly
        // (`fastly-edge.com`, `fastly-terrarium.com`, `fastlylb.net`),
        // plus `map.fastlylb.net` tiga lapis. Kelima varian staging
        // Akamai (`*-staging.net`) juga entri PSL dan ikut dientri
        // (keputusan maraton). Pola yang sama dengan #2139: tenant
        // berbeda tak saling melihat cookie, subdomain satu tenant
        // tetap berbagi cookie, dan jar menolak Domain suffix di
        // pintu masuk.
        for (suffix in listOf(
            "akamai.net", "akamaiedge.net", "akamaihd.net",
            "akamaiorigin.net", "akamaized.net",
            "akamai-staging.net", "akamaiedge-staging.net",
            "akamaihd-staging.net", "akamaiorigin-staging.net",
            "akamaized-staging.net",
            "fastly-edge.com", "fastly-terrarium.com", "fastlylb.net"
        )) {
            assertTrue(SocialMediaExtractor.isPublicSuffix(suffix))
            assertFalse(SocialMediaExtractor.isPublicSuffix("a.$suffix"))
            assertFalse(SocialMediaExtractor.cookieJarVisible(
                "a.$suffix", "b.$suffix"))
            assertTrue(SocialMediaExtractor.cookieJarVisible(
                "www.a.$suffix", "a.$suffix"))
            assertFalse(SocialMediaExtractor.isDownloadCookieDomainAcceptable(
                "a.$suffix", ".$suffix"))
            assertTrue(SocialMediaExtractor.isDownloadCookieDomainAcceptable(
                "a.$suffix", ".a.$suffix"))
        }
        // Tiga lapis Fastly: tenant berbeda di bawahnya adalah
        // pemilik berbeda; satu tenant tetap berbagi cookie dengan
        // subdomainnya sendiri.
        for (suffix in listOf("map.fastlylb.net")) {
            assertTrue(SocialMediaExtractor.isPublicSuffix(suffix))
            assertFalse(SocialMediaExtractor.isPublicSuffix("a.$suffix"))
            assertFalse(SocialMediaExtractor.cookieJarVisible(
                "a.$suffix", "b.$suffix"))
            assertTrue(SocialMediaExtractor.cookieJarVisible(
                "www.a.$suffix", "a.$suffix"))
            assertFalse(SocialMediaExtractor.isDownloadCookieDomainAcceptable(
                "a.$suffix", ".$suffix"))
        }
        // Skenario issue: penyerang di a.akamaihd.net menanam
        // Domain=.akamaihd.net — jar engine kini menolaknya di pintu
        // masuk, dan cookie itu tak terlihat tenant korban di
        // b.akamaihd.net. Pola yang sama untuk staging dan Fastly.
        assertFalse(SocialMediaExtractor.isDownloadCookieDomainAcceptable(
            "a.akamaihd.net", ".akamaihd.net"))
        assertFalse(SocialMediaExtractor.cookieJarVisible(
            "a.akamaihd.net", "b.akamaihd.net"))
        assertFalse(SocialMediaExtractor.isDownloadCookieDomainAcceptable(
            "a.akamai-staging.net", ".akamai-staging.net"))
        assertFalse(SocialMediaExtractor.cookieJarVisible(
            "a.fastlylb.net", "b.fastlylb.net"))
        assertFalse(SocialMediaExtractor.isDownloadCookieDomainAcceptable(
            "a.map.fastlylb.net", ".map.fastlylb.net"))
        assertFalse(SocialMediaExtractor.cookieJarVisible(
            "a.map.fastlylb.net", "b.map.fastlylb.net"))
        // Cookie untuk domain teregistrasi sendiri tetap sah.
        assertTrue(SocialMediaExtractor.isDownloadCookieDomainAcceptable(
            "a.akamaihd.net", ".a.akamaihd.net"))
        assertTrue(SocialMediaExtractor.isDownloadCookieDomainAcceptable(
            "a.map.fastlylb.net", ".a.map.fastlylb.net"))
        // Kontrol: `fastly.net` telanjang tetap BUKAN akhiran publik
        // (bagian klaim #2139 itu benar — ia memang bukan entri PSL),
        // dan entri #2139 tak berubah.
        assertFalse(SocialMediaExtractor.isPublicSuffix("fastly.net"))
        assertTrue(SocialMediaExtractor.isPublicSuffix("edgekey.net"))
        assertTrue(SocialMediaExtractor.isPublicSuffix("edgesuite.net"))
        assertTrue(SocialMediaExtractor.isPublicSuffix("map.fastly.net"))
        assertFalse(SocialMediaExtractor.cookieJarVisible(
            "a.edgekey.net", "b.edgekey.net"))
    }

    @Test
    fun `suffix PSL Supabase-Replit-AzureGov - entri baru dikenali, tenant tak saling melihat cookie (issue 2174)`() {
        // Issue #2174 (susulan #2139): diff terhadap PSL resmi
        // 2026-12-08 commit 46320cb2 menemukan 4 entri yang belum
        // dientri — domain teregistrasi dihitung terlalu pendek
        // dan cookie sesi tenant A bisa terkirim ke tenant B.
        // Akhiran tiga lapis: tenant berbeda = pemilik berbeda;
        // subdomain satu tenant tetap berbagi cookie.
        for (suffix in listOf(
            "realtime.supabase.co", "storage.supabase.co", "id.replit.app"
        )) {
            assertTrue(SocialMediaExtractor.isPublicSuffix(suffix))
            assertFalse(SocialMediaExtractor.isPublicSuffix("a.$suffix"))
            assertFalse(SocialMediaExtractor.cookieJarVisible(
                "a.$suffix", "b.$suffix"))
            assertTrue(SocialMediaExtractor.cookieJarVisible(
                "www.a.$suffix", "a.$suffix"))
            assertFalse(SocialMediaExtractor.isDownloadCookieDomainAcceptable(
                "a.$suffix", ".$suffix"))
        }
        // Skenario issue: penyerang di proyek Supabase Realtime
        // (`evil.realtime.supabase.co`) menanam
        // Domain=.realtime.supabase.co — jar engine kini menolaknya
        // di pintu masuk, dan cookie itu tak terlihat tenant korban
        // (`victim.realtime.supabase.co`). Sama untuk dua deployment
        // Replit di bawah `id.replit.app`.
        assertFalse(SocialMediaExtractor.isDownloadCookieDomainAcceptable(
            "evil.realtime.supabase.co", ".realtime.supabase.co"))
        assertFalse(SocialMediaExtractor.cookieJarVisible(
            "evil.realtime.supabase.co", "victim.realtime.supabase.co"))
        assertFalse(SocialMediaExtractor.isDownloadCookieDomainAcceptable(
            "evil.storage.supabase.co", ".storage.supabase.co"))
        assertFalse(SocialMediaExtractor.isDownloadCookieDomainAcceptable(
            "evil.id.replit.app", ".id.replit.app"))
        assertFalse(SocialMediaExtractor.cookieJarVisible(
            "evil.id.replit.app", "victim.id.replit.app"))
        // Cookie untuk domain teregistrasi sendiri tetap sah.
        assertTrue(SocialMediaExtractor.isDownloadCookieDomainAcceptable(
            "a.realtime.supabase.co", ".a.realtime.supabase.co"))
        assertTrue(SocialMediaExtractor.isDownloadCookieDomainAcceptable(
            "a.id.replit.app", ".a.id.replit.app"))
        // `usgovcloudapp.net` (dua lapis, #2174): alasan
        // pengecualian Maraton 11 tidak berlaku — tidak seperti
        // `azurewebsites.us` yang tertutup fail-closed #1900
        // karena `.us` ccTLD, `.net` adalah gTLD.
        assertTrue(SocialMediaExtractor.isPublicSuffix("usgovcloudapp.net"))
        assertFalse(SocialMediaExtractor.isPublicSuffix("a.usgovcloudapp.net"))
        assertFalse(SocialMediaExtractor.cookieJarVisible(
            "a.usgovcloudapp.net", "b.usgovcloudapp.net"))
        assertTrue(SocialMediaExtractor.cookieJarVisible(
            "www.a.usgovcloudapp.net", "a.usgovcloudapp.net"))
        assertFalse(SocialMediaExtractor.isDownloadCookieDomainAcceptable(
            "a.usgovcloudapp.net", ".usgovcloudapp.net"))
        assertTrue(SocialMediaExtractor.isDownloadCookieDomainAcceptable(
            "a.usgovcloudapp.net", ".a.usgovcloudapp.net"))
        // Kontrol: induk dua lapis yang sudah dientri tak berubah.
        assertTrue(SocialMediaExtractor.isPublicSuffix("supabase.co"))
        assertTrue(SocialMediaExtractor.isPublicSuffix("replit.app"))
        assertFalse(SocialMediaExtractor.cookieJarVisible(
            "a.supabase.co", "b.supabase.co"))
        assertFalse(SocialMediaExtractor.cookieJarVisible(
            "a.replit.app", "b.replit.app"))
    }

    @Test
    fun `suffix PSL Lovable-Bolt-v0 - entri baru dikenali, tenant tak saling melihat cookie (issue 2208)`() {
        // Issue #2208 (susulan #2174/#2139): diff terhadap PSL resmi
        // 2026-12-10 menemukan 7 entri yang belum dientri — domain
        // teregistrasi dihitung terlalu pendek dan cookie sesi tenant
        // A bisa terkirim ke tenant B.
        // Akhiran dua lapis: tenant berbeda = pemilik berbeda;
        // subdomain satu tenant tetap berbagi cookie.
        for (suffix in listOf(
            "lovable.app", "lovableproject.com", "lovable.run",
            "lovable.sh", "bolt.host", "vusercontent.net"
        )) {
            assertTrue(SocialMediaExtractor.isPublicSuffix(suffix))
            assertFalse(SocialMediaExtractor.isPublicSuffix("a.$suffix"))
            assertFalse(SocialMediaExtractor.cookieJarVisible(
                "a.$suffix", "b.$suffix"))
            assertTrue(SocialMediaExtractor.cookieJarVisible(
                "www.a.$suffix", "a.$suffix"))
            assertFalse(SocialMediaExtractor.isDownloadCookieDomainAcceptable(
                "a.$suffix", ".$suffix"))
        }
        // Skenario issue: penyerang di proyek Lovable
        // (`evil-app.lovable.app`) menanam Domain=lovable.app — jar
        // engine kini menolaknya di pintu masuk, dan cookie itu tak
        // terlihat tenant korban (`korban.lovable.app`). Sama untuk
        // Bolt.new dan pratinjau v0 di bawah `vusercontent.net`.
        assertFalse(SocialMediaExtractor.isDownloadCookieDomainAcceptable(
            "evil-app.lovable.app", ".lovable.app"))
        assertFalse(SocialMediaExtractor.cookieJarVisible(
            "evil-app.lovable.app", "korban.lovable.app"))
        assertFalse(SocialMediaExtractor.isDownloadCookieDomainAcceptable(
            "evil.bolt.host", ".bolt.host"))
        assertFalse(SocialMediaExtractor.cookieJarVisible(
            "evil.bolt.host", "victim.bolt.host"))
        assertFalse(SocialMediaExtractor.isDownloadCookieDomainAcceptable(
            "evil.vusercontent.net", ".vusercontent.net"))
        assertFalse(SocialMediaExtractor.cookieJarVisible(
            "evil.vusercontent.net", "victim.vusercontent.net"))
        // Cookie untuk domain teregistrasi sendiri tetap sah.
        assertTrue(SocialMediaExtractor.isDownloadCookieDomainAcceptable(
            "a.lovable.app", ".a.lovable.app"))
        assertTrue(SocialMediaExtractor.isDownloadCookieDomainAcceptable(
            "a.bolt.host", ".a.bolt.host"))
        assertTrue(SocialMediaExtractor.isDownloadCookieDomainAcceptable(
            "a.vusercontent.net", ".a.vusercontent.net"))
        // `auth.lovable.app` (tiga lapis, #2208): domain teregistrasi
        // empat label; dua workspace berbeda tak saling melihat cookie.
        assertTrue(SocialMediaExtractor.isPublicSuffix("auth.lovable.app"))
        assertFalse(SocialMediaExtractor.isPublicSuffix("a.auth.lovable.app"))
        assertFalse(SocialMediaExtractor.cookieJarVisible(
            "a.auth.lovable.app", "b.auth.lovable.app"))
        assertTrue(SocialMediaExtractor.cookieJarVisible(
            "www.a.auth.lovable.app", "a.auth.lovable.app"))
        assertFalse(SocialMediaExtractor.isDownloadCookieDomainAcceptable(
            "a.auth.lovable.app", ".auth.lovable.app"))
        assertTrue(SocialMediaExtractor.isDownloadCookieDomainAcceptable(
            "a.auth.lovable.app", ".a.auth.lovable.app"))
        // Kontrol: induk dua lapis yang sudah dientri tak berubah.
        assertTrue(SocialMediaExtractor.isPublicSuffix("vercel.app"))
        assertFalse(SocialMediaExtractor.cookieJarVisible(
            "a.vercel.app", "b.vercel.app"))
    }

    @Test
    fun `suffix PSL susulan Putaran 14 - 23 entri persis plus 7 dasar wildcard, tenant tak saling melihat cookie (issue 2240)`() {
        // Issue #2240 (susulan #2208): diff terhadap PSL resmi
        // 2026-12-10 menemukan 23 entri persis + 7 dasar wildcard
        // yang belum dientri — domain teregistrasi dihitung terlalu
        // pendek dan cookie sesi tenant A bisa terkirim ke tenant B.
        // Akhiran dua lapis: tenant berbeda = pemilik berbeda;
        // subdomain satu tenant tetap berbagi cookie.
        for (suffix in listOf(
            "v0.build", "vercel.dev", "vercel.run", "tmp.now",
            "supabase.net", "w-staticblitz.com",
            "w-corp-staticblitz.com", "w-credentialless-staticblitz.com",
            "appwrite.global", "appwrite.network", "val.run",
            "claudeusercontent.com", "claude.app", "canva.run",
            "canva-apps.com", "canvacode.com", "canva-hosted-embed.com",
            "clerk.app", "clerkstage.app"
        )) {
            assertTrue(SocialMediaExtractor.isPublicSuffix(suffix))
            assertFalse(SocialMediaExtractor.isPublicSuffix("a.$suffix"))
            assertFalse(SocialMediaExtractor.cookieJarVisible(
                "a.$suffix", "b.$suffix"))
            assertTrue(SocialMediaExtractor.cookieJarVisible(
                "www.a.$suffix", "a.$suffix"))
            assertFalse(SocialMediaExtractor.isDownloadCookieDomainAcceptable(
                "a.$suffix", ".$suffix"))
            assertTrue(SocialMediaExtractor.isDownloadCookieDomainAcceptable(
                "a.$suffix", ".a.$suffix"))
        }
        // Akhiran tiga lapis: domain teregistrasi empat label; dua
        // workspace berbeda tak saling melihat cookie. Kasus
        // `a.frame.claudeusercontent.com` dulu jatuh ke
        // `claudeusercontent.com` dan `a.web.val.run` ke `val.run`.
        for (suffix in listOf(
            "frame.claudeusercontent.com", "web.val.run",
            "runs.onstackit.cloud", "web.erp.dev"
        )) {
            assertTrue(SocialMediaExtractor.isPublicSuffix(suffix))
            assertFalse(SocialMediaExtractor.isPublicSuffix("a.$suffix"))
            assertFalse(SocialMediaExtractor.cookieJarVisible(
                "a.$suffix", "b.$suffix"))
            assertTrue(SocialMediaExtractor.cookieJarVisible(
                "www.a.$suffix", "a.$suffix"))
            assertFalse(SocialMediaExtractor.isDownloadCookieDomainAcceptable(
                "a.$suffix", ".$suffix"))
            assertTrue(SocialMediaExtractor.isDownloadCookieDomainAcceptable(
                "a.$suffix", ".a.$suffix"))
        }
        // Dasar wildcard dua lapis (`*.appwrite.run` dan kawan-kawan):
        // tiap `<x>.<dasar>` adalah akhiran publik tiga lapis, jadi
        // domain teregistrasi empat label; dasarnya sendiri BUKAN
        // akhiran.
        for (base in listOf(
            "appwrite.run", "cursorusercontent.com", "snowflake.app"
        )) {
            assertTrue(SocialMediaExtractor.isPublicSuffix("tenant.$base"))
            assertFalse(SocialMediaExtractor.isPublicSuffix(base))
            assertFalse(SocialMediaExtractor.cookieJarVisible(
                "a.tenant.$base", "b.tenant.$base"))
            assertTrue(SocialMediaExtractor.cookieJarVisible(
                "x.a.tenant.$base", "a.tenant.$base"))
            assertFalse(SocialMediaExtractor.isDownloadCookieDomainAcceptable(
                "a.tenant.$base", ".tenant.$base"))
            assertTrue(SocialMediaExtractor.isDownloadCookieDomainAcceptable(
                "a.tenant.$base", ".a.tenant.$base"))
        }
        // Dasar wildcard tiga lapis (`*.apps.grok.bot` dan
        // kawan-kawan): tiap `<x>.<dasar>` adalah akhiran publik
        // empat lapis, jadi domain teregistrasi lima label.
        for (base in listOf(
            "apps.grok.bot", "pages.grok.bot", "c.ts.net",
            "teams.replit.dev"
        )) {
            assertTrue(SocialMediaExtractor.isPublicSuffix("tenant.$base"))
            assertFalse(SocialMediaExtractor.cookieJarVisible(
                "a.tenant.$base", "b.tenant.$base"))
            assertTrue(SocialMediaExtractor.cookieJarVisible(
                "x.a.tenant.$base", "a.tenant.$base"))
            assertFalse(SocialMediaExtractor.isDownloadCookieDomainAcceptable(
                "a.tenant.$base", ".tenant.$base"))
            assertTrue(SocialMediaExtractor.isDownloadCookieDomainAcceptable(
                "a.tenant.$base", ".a.tenant.$base"))
        }
        // `teams.replit.dev` (issue #2240): `replit.dev` sudah di
        // `WILDCARD_THREE_LEVEL_BASES`, jadi tanpa entri
        // `FOUR_LEVEL_SUFFIX_BASES` host lima label terpotong jadi
        // empat (`x.teams.replit.dev`) — kini lima label utuh.
        assertTrue(SocialMediaExtractor.isPublicSuffix("x.teams.replit.dev"))
        assertFalse(SocialMediaExtractor.cookieJarVisible(
            "t1.x.teams.replit.dev", "t2.x.teams.replit.dev"))
        assertTrue(SocialMediaExtractor.cookieJarVisible(
            "y.t1.x.teams.replit.dev", "t1.x.teams.replit.dev"))
        assertFalse(SocialMediaExtractor.isDownloadCookieDomainAcceptable(
            "t1.x.teams.replit.dev", ".x.teams.replit.dev"))
        // Skenario issue: penyerang di proyek v0/Appwrite menanam
        // Domain selebar akhiran — jar kini menolaknya di pintu
        // masuk dan cookie itu tak terlihat tenant korban.
        assertFalse(SocialMediaExtractor.isDownloadCookieDomainAcceptable(
            "evil.v0.build", ".v0.build"))
        assertFalse(SocialMediaExtractor.cookieJarVisible(
            "evil.v0.build", "korban.v0.build"))
        assertFalse(SocialMediaExtractor.isDownloadCookieDomainAcceptable(
            "evil.appwrite.run", ".appwrite.run"))
        assertFalse(SocialMediaExtractor.cookieJarVisible(
            "evil.appwrite.run", "korban.appwrite.run"))
        // Kontrol: entri lama dan fail-closed #1900 tak berubah.
        assertTrue(SocialMediaExtractor.isPublicSuffix("lovable.app"))
        assertTrue(SocialMediaExtractor.isPublicSuffix("vercel.app"))
        assertTrue(SocialMediaExtractor.isPublicSuffix("supabase.co"))
        assertTrue(SocialMediaExtractor.isPublicSuffix("replit.app"))
        assertFalse(SocialMediaExtractor.cookieJarVisible(
            "a.vercel.app", "b.vercel.app"))
        assertTrue(SocialMediaExtractor.isPublicSuffix("now.sh"))
        assertTrue(SocialMediaExtractor.isPublicSuffix("supabase.in"))
        assertTrue(SocialMediaExtractor.isPublicSuffix("azurewebsites.us"))
        assertTrue(SocialMediaExtractor.isPublicSuffix("lovable.sh"))
        assertTrue(SocialMediaExtractor.isPublicSuffix("x.run.app"))
        assertTrue(SocialMediaExtractor.isPublicSuffix("x.replit.dev"))
        assertTrue(SocialMediaExtractor.isPublicSuffix("x.azurecontainer.io"))
        assertTrue(SocialMediaExtractor.isPublicSuffix("x.gateway.dev"))
        assertTrue(SocialMediaExtractor.isPublicSuffix("x.r.appspot.com"))
    }

    @Test
    fun `suffix PSL batch populer - 32 entri AI-builder-PaaS-konten-pengguna, tenant tak saling melihat cookie (issue 2255)`() {
        // Issue #2255: diff terhadap PSL resmi 2026-12-08 menemukan
        // 32 suffix populer yang belum dientri — semuanya multi-tenant
        // (tiap subdomain = pemilik berbeda) dan semuanya bolong di
        // ketiga gerbang cookie. Pola yang sama dengan #2240: tenant
        // berbeda tak saling melihat cookie, subdomain satu tenant
        // tetap berbagi cookie, dan jar menolak Domain suffix di
        // pintu masuk.
        for (suffix in listOf(
            "figma.site", "frmr.app", "mocha.app", "same-app.com",
            "same-preview.com", "magicpatterns.app", "puter.app",
            "retool.app", "wixstudio.com", "stackit.run", "repl.run",
            "githubpreview.dev", "expo.app", "observablehq.cloud",
            "on-fleek.app", "aivencloud.com", "beget.app",
            "magentosite.cloud"
        )) {
            assertTrue(SocialMediaExtractor.isPublicSuffix(suffix))
            assertFalse(SocialMediaExtractor.isPublicSuffix("a.$suffix"))
            assertFalse(SocialMediaExtractor.cookieJarVisible(
                "a.$suffix", "b.$suffix"))
            assertTrue(SocialMediaExtractor.cookieJarVisible(
                "www.a.$suffix", "a.$suffix"))
            assertFalse(SocialMediaExtractor.isDownloadCookieDomainAcceptable(
                "a.$suffix", ".$suffix"))
            assertTrue(SocialMediaExtractor.isDownloadCookieDomainAcceptable(
                "a.$suffix", ".a.$suffix"))
        }
        // Akhiran tiga lapis: domain teregistrasi empat label; dua
        // deployment berbeda tak saling melihat cookie.
        for (suffix in listOf("apps.mistral.run", "app.render.com")) {
            assertTrue(SocialMediaExtractor.isPublicSuffix(suffix))
            assertFalse(SocialMediaExtractor.isPublicSuffix("a.$suffix"))
            assertFalse(SocialMediaExtractor.cookieJarVisible(
                "a.$suffix", "b.$suffix"))
            assertTrue(SocialMediaExtractor.cookieJarVisible(
                "www.a.$suffix", "a.$suffix"))
            assertFalse(SocialMediaExtractor.isDownloadCookieDomainAcceptable(
                "a.$suffix", ".$suffix"))
            assertTrue(SocialMediaExtractor.isDownloadCookieDomainAcceptable(
                "a.$suffix", ".a.$suffix"))
        }
        // Dasar wildcard dua lapis (`*.oaiusercontent.com` dan
        // kawan-kawan): tiap `<x>.<dasar>` adalah akhiran publik tiga
        // lapis, jadi domain teregistrasi empat label; dasarnya
        // sendiri BUKAN akhiran.
        for (base in listOf(
            "oaiusercontent.com", "metaaiusercontent.com",
            "usercontent.goog", "awsapprunner.com", "oraclecloudapps.com",
            "platformsh.site", "upsun.app", "northflank.app",
            "build.run", "code.run", "zerops.app", "telebit.xyz"
        )) {
            assertTrue(SocialMediaExtractor.isPublicSuffix("tenant.$base"))
            assertFalse(SocialMediaExtractor.isPublicSuffix(base))
            assertFalse(SocialMediaExtractor.cookieJarVisible(
                "a.tenant.$base", "b.tenant.$base"))
            assertTrue(SocialMediaExtractor.cookieJarVisible(
                "x.a.tenant.$base", "a.tenant.$base"))
            assertFalse(SocialMediaExtractor.isDownloadCookieDomainAcceptable(
                "a.tenant.$base", ".tenant.$base"))
            assertTrue(SocialMediaExtractor.isDownloadCookieDomainAcceptable(
                "a.tenant.$base", ".a.tenant.$base"))
        }
        // Skenario issue: penyerang di evil.figma.site menanam
        // Domain=.figma.site — jar kini menolaknya di pintu masuk
        // dan cookie itu tak terlihat tenant korban di
        // korban.figma.site. Bentuk wildcard sama: penyerang di
        // evil.t.oaiusercontent.com menanam Domain=.t.oaiusercontent.com.
        assertFalse(SocialMediaExtractor.isDownloadCookieDomainAcceptable(
            "evil.figma.site", ".figma.site"))
        assertFalse(SocialMediaExtractor.cookieJarVisible(
            "evil.figma.site", "korban.figma.site"))
        assertFalse(SocialMediaExtractor.isDownloadCookieDomainAcceptable(
            "evil.t.oaiusercontent.com", ".t.oaiusercontent.com"))
        assertFalse(SocialMediaExtractor.cookieJarVisible(
            "evil.t.oaiusercontent.com", "korban.t.oaiusercontent.com"))
        assertFalse(SocialMediaExtractor.isDownloadCookieDomainAcceptable(
            "evil.app.render.com", ".app.render.com"))
        assertFalse(SocialMediaExtractor.cookieJarVisible(
            "evil.app.render.com", "korban.app.render.com"))
        // Cookie untuk domain teregistrasi sendiri tetap sah.
        assertTrue(SocialMediaExtractor.isDownloadCookieDomainAcceptable(
            "a.figma.site", ".a.figma.site"))
        assertTrue(SocialMediaExtractor.isDownloadCookieDomainAcceptable(
            "a.t.oaiusercontent.com", ".a.t.oaiusercontent.com"))
        // Kontrol: entri lama dan wildcard lama tak berubah.
        assertTrue(SocialMediaExtractor.isPublicSuffix("vercel.app"))
        assertTrue(SocialMediaExtractor.isPublicSuffix("supabase.co"))
        assertTrue(SocialMediaExtractor.isPublicSuffix("replit.app"))
        assertTrue(SocialMediaExtractor.isPublicSuffix("x.run.app"))
        assertTrue(SocialMediaExtractor.isPublicSuffix("x.replit.dev"))
        assertTrue(SocialMediaExtractor.isPublicSuffix("x.gateway.dev"))
        assertFalse(SocialMediaExtractor.cookieJarVisible(
            "a.vercel.app", "b.vercel.app"))
    }

    @Test
    fun `isDownloadCookieDomainAcceptable - host-only dan domain sah diterima, tanam lintas-domain dan PSL ditolak (issue 1956)`() {
        // Cookie sah: host-only (dengan/tanpa Domain) dan Domain yang
        // suffix host peminta — termasuk multi-level gaya RFC 6265.
        assertTrue(SocialMediaExtractor.isDownloadCookieDomainAcceptable(
            "www.example.com", "www.example.com"))
        assertTrue(SocialMediaExtractor.isDownloadCookieDomainAcceptable(
            "www.example.com", null))
        assertTrue(SocialMediaExtractor.isDownloadCookieDomainAcceptable(
            "www.example.com", ".example.com"))
        assertTrue(SocialMediaExtractor.isDownloadCookieDomainAcceptable(
            "a.b.example.com", ".example.com"))
        assertTrue(SocialMediaExtractor.isDownloadCookieDomainAcceptable(
            "drive.google.com", ".google.com"))
        // Normalisasi titik akhir + host tanpa titik (default put():
        // Domain=host.local untuk cookie host-only-nya).
        assertTrue(SocialMediaExtractor.isDownloadCookieDomainAcceptable(
            "www.example.com.", ".example.com."))
        assertTrue(SocialMediaExtractor.isDownloadCookieDomainAcceptable(
            "printer", "printer.local"))
        // Tanam lintas-domain: server asing menanam cookie untuk domain lain.
        assertFalse(SocialMediaExtractor.isDownloadCookieDomainAcceptable(
            "evil.com", "victim.com"))
        assertFalse(SocialMediaExtractor.isDownloadCookieDomainAcceptable(
            "evil.com", ".victim.com"))
        assertFalse(SocialMediaExtractor.isDownloadCookieDomainAcceptable(
            "www.example.com", "api.example.com"))
        // Akhiran publik: satu tenant menanam untuk semua tenant suffix itu.
        assertFalse(SocialMediaExtractor.isDownloadCookieDomainAcceptable(
            "evil.co.uk", ".co.uk"))
        assertFalse(SocialMediaExtractor.isDownloadCookieDomainAcceptable(
            "a.b.co.uk", ".co.uk"))
        assertFalse(SocialMediaExtractor.isDownloadCookieDomainAcceptable(
            "a.github.io", ".github.io"))
        assertFalse(SocialMediaExtractor.isDownloadCookieDomainAcceptable(
            "evil.com", ".com"))
        assertFalse(SocialMediaExtractor.isDownloadCookieDomainAcceptable(
            "evil.com", "com"))
        assertFalse(SocialMediaExtractor.isDownloadCookieDomainAcceptable(
            "printer", ".local"))
        // IP literal: hanya kecocokan persis.
        assertTrue(SocialMediaExtractor.isDownloadCookieDomainAcceptable(
            "192.168.0.7", "192.168.0.7"))
        assertFalse(SocialMediaExtractor.isDownloadCookieDomainAcceptable(
            "192.168.0.7", ".0.7"))
        assertFalse(SocialMediaExtractor.isDownloadCookieDomainAcceptable(
            "10.0.0.7", "192.168.0.7"))
        assertTrue(SocialMediaExtractor.isDownloadCookieDomainAcceptable("::1", "::1"))
        assertFalse(SocialMediaExtractor.isDownloadCookieDomainAcceptable("::1", ".1"))
        // Domain eksplisit persis apex akhiran publik (issue #2472):
        // cookie domain terkirim ke semua tenant, bukan host-only.
        assertFalse(SocialMediaExtractor.isDownloadCookieDomainAcceptable(
            "github.io", "github.io"))
        assertFalse(SocialMediaExtractor.isDownloadCookieDomainAcceptable(
            "co.uk", ".co.uk"))
        // Tanpa Domain dari apex yang sama tetap host-only sah.
        assertTrue(SocialMediaExtractor.isDownloadCookieDomainAcceptable(
            "github.io", null))
        // Tanpa host / Domain kosong: gagal-tertutup.
        assertFalse(SocialMediaExtractor.isDownloadCookieDomainAcceptable(
            null, "example.com"))
        assertFalse(SocialMediaExtractor.isDownloadCookieDomainAcceptable(
            "www.example.com", ""))
    }

    @Test
    fun `isDownloadCookieDomainAcceptable - domain IP literal ditolak ke hostname ber-sufiks numerik (issue 2063)`() {
        // Residu #2028: domain 192.168.1.1 lolos ke x.192.168.1.1
        // lewat endsWith karena gerbang hanya memeriksa host peminta.
        assertFalse(SocialMediaExtractor.isDownloadCookieDomainAcceptable(
            "x.192.168.1.1", "192.168.1.1"))
        assertFalse(SocialMediaExtractor.isDownloadCookieDomainAcceptable(
            "x.192.168.1.1", ".192.168.1.1"))
        // Host-only IP literal tetap terkirim ke IP yang sama persis.
        assertTrue(SocialMediaExtractor.isDownloadCookieDomainAcceptable(
            "192.168.1.1", "192.168.1.1"))
        // Domain IPv6 literal: hanya kecocokan persis.
        assertFalse(SocialMediaExtractor.isDownloadCookieDomainAcceptable(
            "example.com", "::1"))
        assertFalse(SocialMediaExtractor.isDownloadCookieDomainAcceptable(
            "2001:db8::2", "2001:db8::1"))
        assertTrue(SocialMediaExtractor.isDownloadCookieDomainAcceptable(
            "2001:db8::1", "2001:db8::1"))
        // Jalur ekstraktor yang sudah aman tetap terkunci.
        assertFalse(SocialMediaExtractor.cookieJarVisible(
            "192.168.1.1", "x.192.168.1.1"))
        assertTrue(SocialMediaExtractor.cookieJarVisible(
            "192.168.1.1", "192.168.1.1"))
    }

    @Test
    fun `cookieJarVisible - trailing dot tidak meruntuhkan pemetaan domain`() {
        // Issue #1927: host bertitik-akhir (FQDN root, mis. a.com.)
        // sebelumnya di-split dengan label kosong terakhir sehingga
        // last2 = "com." untuk semua host *.com. — tenant berbeda
        // saling melihat cookie.
        assertFalse(SocialMediaExtractor.cookieJarVisible("a.com.", "b.com."))
        assertFalse(SocialMediaExtractor.cookieJarVisible("a.foo.com.", "b.bar.com."))
        assertFalse(SocialMediaExtractor.cookieJarVisible("a.org.", "b.org."))
        assertFalse(SocialMediaExtractor.cookieJarVisible("a.com.", "b.com"))
        // Host yang sama, bertitik atau tidak, tetap satu pemilik.
        assertTrue(SocialMediaExtractor.cookieJarVisible("a.com.", "a.com"))
        assertTrue(SocialMediaExtractor.cookieJarVisible("a.com.", "www.a.com."))
        assertTrue(SocialMediaExtractor.cookieJarVisible("www.a.com.", "a.com"))
        // Suffix dua lapis multi-penyewa (#1926) tetap terpisah walau bertitik.
        assertFalse(SocialMediaExtractor.cookieJarVisible("a.uk.com.", "b.uk.com."))
        assertTrue(SocialMediaExtractor.cookieJarVisible("www.a.uk.com.", "a.uk.com."))
        // IP bertitik-akhir: tetap hanya terlihat oleh dirinya sendiri
        // (tanpa normalisasi, gerbang IPv4 lolos lalu keduanya dipetakan ke "7.").
        assertFalse(SocialMediaExtractor.cookieJarVisible("10.0.0.7.", "192.168.0.7."))
        assertTrue(SocialMediaExtractor.cookieJarVisible("10.0.0.7.", "10.0.0.7"))
    }

    @Test
    fun `scopedResultCookies - cookie halaman hanya ikut ke satu domain teregistrasi`() {
        // Issue #1871: cookie sesi YouTube tak boleh ikut ke googlevideo,
        // cookie Instagram tak boleh ikut ke cdninstagram; sesama domain
        // teregistrasi (Drive -> usercontent) tetap ikut.
        assertEquals("", SocialMediaExtractor.scopedResultCookies(
            "www.youtube.com", "https://rr1---sn-abc.googlevideo.com/videoplayback?x=1", "SID=abc"))
        assertEquals("", SocialMediaExtractor.scopedResultCookies(
            "www.instagram.com", "https://scontent.cdninstagram.com/v/t51/1_2_3_n.jpg", "sessionid=abc"))
        assertEquals("SID=abc", SocialMediaExtractor.scopedResultCookies(
            "www.youtube.com", "https://www.youtube.com/watch?v=dQw4w9WgXcQ", "SID=abc"))
        assertEquals("a=1", SocialMediaExtractor.scopedResultCookies(
            "drive.google.com", "https://drive.usercontent.google.com/download?id=1", "a=1"))
        assertEquals("", SocialMediaExtractor.scopedResultCookies(
            "www.youtube.com", "bukan-url", "SID=abc"))
        assertEquals("", SocialMediaExtractor.scopedResultCookies(
            "www.youtube.com", "https://rr1---sn-abc.googlevideo.com/videoplayback", ""))
    }

    @Test
        fun `kunci jar memuat path dan hasil tak disaring path halaman (issue 2711)`() {
        val root = SocialMediaExtractor.extractJarKey("session", "a.example", "/")
        val dl = SocialMediaExtractor.extractJarKey("session", "a.example", "/download")
        assertTrue(root != dl)
        assertEquals(
            Triple("session", "a.example", "/"),
            SocialMediaExtractor.extractJarKey("session", "a.example", null)
        )
        assertTrue(SocialMediaExtractor.isExtractJarEntryVisibleForResult(
            true, "a.example", "a.example"))
        assertFalse(SocialMediaExtractor.isExtractJarEntryVisibleForResult(
            true, "a.example", "cdn.a.example"))
        // Issue #2842: penghapusan ber-Path eksplisit hanya
        // membuang Path itu; tanpa Path membuang entri akar
        // dan default-path permintaan, bukan semua Path.
        val other = SocialMediaExtractor.extractJarKey("other", "a.example", "/")
        val foreign = SocialMediaExtractor.extractJarKey("session", "b.example", "/")
        val watch = SocialMediaExtractor.extractJarKey(
            "session", "a.example", "/watch"
        )
        assertEquals(
            listOf(watch),
            SocialMediaExtractor.extractJarDeleteKeys(
                listOf(dl, root, watch, other, foreign),
                "session", "a.example", "/watch", "/watch/page"
            )
        )
        assertEquals(
            listOf(root, watch),
            SocialMediaExtractor.extractJarDeleteKeys(
                listOf(dl, root, watch, other, foreign),
                "session", "a.example", null, "/watch/page"
            )
        )
        assertEquals(
            listOf(root),
            SocialMediaExtractor.extractJarDeleteKeys(
                listOf(dl, root, watch), "session", "a.example",
                null, "/"
            )
        )
        // Issue #3005 (port-util-maraton9.py): tanpa atribut
        // Path, path efektif adalah default-path permintaan.
        assertEquals(
            "/admin",
            SocialMediaExtractor.effectiveExtractCookiePath(
                null, "/admin/login"
            )
        )
        assertEquals(
            "/",
            SocialMediaExtractor.effectiveExtractCookiePath(
                null, "/login"
            )
        )
        assertEquals(
            "/a/b",
            SocialMediaExtractor.effectiveExtractCookiePath(
                null, "/a/b/c"
            )
        )
        assertEquals(
            "/x",
            SocialMediaExtractor.effectiveExtractCookiePath(
                "/x", "/admin/login"
            )
        )
    }

    @Test
    fun `watchCredentialsAllowed - hanya host video sama persis dengan host tontonan`() {
        // Host sama persis: Cookie + Referer boleh dikirim.
        assertTrue(SocialMediaExtractor.watchCredentialsAllowed(
            "https://watch.example.com/v.mp4", "https://watch.example.com/watch/1"))
        // Port standar eksplisit tetap sah.
        assertTrue(SocialMediaExtractor.watchCredentialsAllowed(
            "https://watch.example.com:443/v.mp4", "https://watch.example.com/watch/1"))
        // Http polos / port non-standar sehost: ditolak (issue #2700).
        assertFalse(SocialMediaExtractor.watchCredentialsAllowed(
            "http://watch.example.com/v.mp4", "https://watch.example.com/watch/1"))
        assertFalse(SocialMediaExtractor.watchCredentialsAllowed(
            "https://watch.example.com:8443/v.mp4", "https://watch.example.com/watch/1"))
        // Sisi tontonan port non-standar / http juga ditolak
        // (issue #2777).
        assertFalse(SocialMediaExtractor.watchCredentialsAllowed(
            "https://watch.example.com/v.mp4", "https://watch.example.com:8443/watch/1"))
        assertFalse(SocialMediaExtractor.watchCredentialsAllowed(
            "https://watch.example.com/v.mp4", "http://watch.example.com/watch/1"))
        // Host tak peka huruf besar-kecil.
        assertTrue(SocialMediaExtractor.watchCredentialsAllowed(
            "https://WATCH.example.com/v.mp4", "https://watch.example.com/"))
        // Host video lain (CDN/subdomain/penyerang pilihan DOM):
        // kredensial TIDAK dikirim — subdomain pun bukan host sama.
        assertFalse(SocialMediaExtractor.watchCredentialsAllowed(
            "https://cdn.watch.example.com/v.mp4", "https://watch.example.com/watch/1"))
        assertFalse(SocialMediaExtractor.watchCredentialsAllowed(
            "https://evil.example/v.mp4", "https://watch.example.com/watch/1"))
        // Akhiran menipu: watch.example.com.evil.com bukan host yang sama.
        assertFalse(SocialMediaExtractor.watchCredentialsAllowed(
            "https://watch.example.com.evil.com/v.mp4", "https://watch.example.com/"))
        // Tanpa URL tontonan / URL rusak: fail-closed.
        assertFalse(SocialMediaExtractor.watchCredentialsAllowed(
            "https://watch.example.com/v.mp4", ""))
        assertFalse(SocialMediaExtractor.watchCredentialsAllowed(
            "https://watch.example.com/v.mp4", "bukan-url"))
        assertFalse(SocialMediaExtractor.watchCredentialsAllowed(
            "bukan-url", "https://watch.example.com/"))
    }

    @Test
    fun `bestAdaptivePair - seri codec dimenangkan height lalu bitrate tertinggi`() {
        // Urutan itag menaik seperti respons Innertube nyata: 144p AVC
        // datang lebih dulu, tetapi 1080p AVC wajib menang (issue #388);
        // VP9 1080p tak mengalahkan kelas AVC; seri 1080p AVC dimenangkan
        // bitrate lebih besar.
        val sd = org.json.JSONObject(
            """{"adaptiveFormats":[
              {"itag":160,"mimeType":"video/mp4; codecs=\"avc1.42\"","url":"https://x/160","height":144,"bitrate":100},
              {"itag":136,"mimeType":"video/mp4; codecs=\"avc1.4d\"","url":"https://x/136","height":720,"bitrate":800},
              {"itag":248,"mimeType":"video/webm; codecs=\"vp9\"","url":"https://x/248","height":1080,"bitrate":2500},
              {"itag":299,"mimeType":"video/mp4; codecs=\"avc1.64\"","url":"https://x/299","height":1080,"bitrate":1500},
              {"itag":137,"mimeType":"video/mp4; codecs=\"avc1.64\"","url":"https://x/137","height":1080,"bitrate":2000},
              {"itag":139,"mimeType":"audio/mp4","url":"https://x/139"},
              {"itag":140,"mimeType":"audio/mp4","url":"https://x/140"}
            ]}"""
        )
        val (video, audio) = SocialMediaExtractor.bestAdaptivePair(sd)
        assertEquals("https://x/137", video)
        assertEquals("https://x/140", audio)
        assertEquals("" to "", SocialMediaExtractor.bestAdaptivePair(null))
    }

    @Test
    fun `bestAdaptivePair - seri peringkat audio dimenangkan bitrate tertinggi`() {
        // Tanpa itag 139/140 semua audio berbagi peringkat 2: bitrate
        // tertinggi wajib menang walau datang belakangan (issue #421);
        // ekspektasi dibuktikan lebih dulu lewat port Python 1:1.
        val sd = org.json.JSONObject(
            """{"adaptiveFormats":[
              {"itag":256,"mimeType":"audio/mp4","url":"https://x/256","bitrate":60000},
              {"itag":141,"mimeType":"audio/mp4","url":"https://x/141","bitrate":256000}
            ]}"""
        )
        assertEquals("https://x/141", SocialMediaExtractor.bestAdaptivePair(sd).second)
        // Peringkat itag tetap utama: 139 (peringkat 1) mengalahkan
        // peringkat 2 berbitrate lebih besar.
        val sd2 = org.json.JSONObject(
            """{"adaptiveFormats":[
              {"itag":141,"mimeType":"audio/mp4","url":"https://x/141","bitrate":256000},
              {"itag":139,"mimeType":"audio/mp4","url":"https://x/139","bitrate":48000}
            ]}"""
        )
        assertEquals("https://x/139", SocialMediaExtractor.bestAdaptivePair(sd2).second)
    }

    @Test
    fun `bestPipedAudioUrl - hanya keluarga MP4 bitrate tertinggi`() {
        // Issue #537: pasangan audio untuk stream video-only Piped.
        val streams = org.json.JSONArray(
            """[
              {"url":"https://x/opus","mimeType":"audio/webm","codec":"opus","bitrate":160000},
              {"url":"https://x/m4a-low","mimeType":"audio/mp4","codec":"mp4a.40.5","bitrate":48000},
              {"url":"https://x/m4a-high","mimeType":"audio/mp4","codec":"mp4a.40.2","bitrate":128000}
            ]"""
        )
        assertEquals("https://x/m4a-high", SocialMediaExtractor.bestPipedAudioUrl(streams))
        assertEquals("", SocialMediaExtractor.bestPipedAudioUrl(null))
        val opusOnly = org.json.JSONArray(
            """[{"url":"https://x/opus","mimeType":"audio/webm","codec":"opus","bitrate":160000}]"""
        )
        assertEquals("", SocialMediaExtractor.bestPipedAudioUrl(opusOnly))
    }

    @Test
    fun `isAudioOnlyMime - hanya mime audio murni`() {
        assertTrue(SocialMediaExtractor.isAudioOnlyMime("audio/mp4"))
        assertTrue(SocialMediaExtractor.isAudioOnlyMime("audio/webm; codecs=\"opus\""))
        assertFalse(SocialMediaExtractor.isAudioOnlyMime("video/mp4; codecs=\"avc1.64\""))
        assertFalse(SocialMediaExtractor.isAudioOnlyMime(""))
    }

    @Test
    fun `isVideoOnlyMime - codecs tanpa komponen audio`() {
        // Issue #537: deteksi video-only pada format adaptif halaman WEB.
        assertTrue(SocialMediaExtractor.isVideoOnlyMime("video/mp4; codecs=\"avc1.640028\""))
        assertTrue(SocialMediaExtractor.isVideoOnlyMime("video/webm; codecs=\"vp09.00.10.08\""))
        assertFalse(SocialMediaExtractor.isVideoOnlyMime("video/mp4; codecs=\"avc1.640028, mp4a.40.2\""))
        assertFalse(SocialMediaExtractor.isVideoOnlyMime("video/webm; codecs=\"vp9, opus\""))
        assertFalse(SocialMediaExtractor.isVideoOnlyMime("audio/mp4; codecs=\"mp4a.40.2\""))
        assertFalse(SocialMediaExtractor.isVideoOnlyMime("video/mp4"))
    }

    @Test
    fun `parseContentDispositionFileName - bentuk quoted, token, dan RFC 5987`() {
        assertEquals("clip final.mp4", SocialMediaExtractor.parseContentDispositionFileName(
            "attachment; filename=\"clip final.mp4\""))
        assertEquals("clip.mp4", SocialMediaExtractor.parseContentDispositionFileName(
            "attachment; filename=clip.mp4"))
        assertEquals("video baru.mp4", SocialMediaExtractor.parseContentDispositionFileName(
            "attachment; filename*=UTF-8''video%20baru.mp4"))
        // '+' literal di filename* dan charset non-UTF-8 dihormati
        // (issue #2476).
        assertEquals("a+b.txt", SocialMediaExtractor.parseContentDispositionFileName(
            "attachment; filename*=UTF-8''a+b.txt"))
        assertEquals("caf\u00E9.txt", SocialMediaExtractor.parseContentDispositionFileName(
            "attachment; filename*=ISO-8859-1''caf%E9.txt"))
        assertEquals(null, SocialMediaExtractor.parseContentDispositionFileName(null))
        assertEquals(null, SocialMediaExtractor.parseContentDispositionFileName("attachment"))
    }

    @Test
    fun `visitorData - charset dan plafon ditegakkan (issue 2605)`() {
        assertEquals(
            "CgtabcDEF123-_",
            SocialMediaExtractor.extractVisitorData(
                "{\"VISITOR_DATA\":\"CgtabcDEF123-_\"}"
            )
        )
        assertEquals(
            "abc%3D",
            SocialMediaExtractor.extractVisitorData(
                "{\"visitorData\":\"abc%3D\"}"
            )
        )
        // Backslash/CR/LF tak boleh menyuntik JSON/header.
        assertNull(SocialMediaExtractor.extractVisitorData(
            "{\"VISITOR_DATA\":\"a\\\\b\"}"))
        assertNull(SocialMediaExtractor.extractVisitorData(
            "{\"VISITOR_DATA\":\"a\rb\"}"))
        assertNull(SocialMediaExtractor.extractVisitorData(
            "{\"VISITOR_DATA\":\"a\nb\"}"))
        assertNull(SocialMediaExtractor.extractVisitorData(
            "{\"VISITOR_DATA\":\"" + "a".repeat(513) + "\"}"))
        // Kemunculan tak sah dilewati ke kemunculan sah berikutnya.
        assertEquals(
            "sah123",
            SocialMediaExtractor.extractVisitorData(
                "{\"VISITOR_DATA\":\"jahat\\\\\"x\"," +
                    "\"VISITOR_DATA\":\"sah123\"}"
            )
        )
        assertNull(SocialMediaExtractor.validVisitorData(""))
        assertNull(SocialMediaExtractor.validVisitorData(null))
    }

    @Test
    fun `extractBalancedPlayerResponse - kurung seimbang sadar string`() {
        // Issue #1283: pemindai jalur YouTube-dari-halaman ini logika
        // murni tanpa uji. Ekspektasi dibuktikan port Python 1:1.
        assertEquals("{\"a\":1}",
            SocialMediaExtractor.extractBalancedPlayerResponse("ytInitialPlayerResponse = {\"a\":1};"))
        // Bersarang dalam tak terpotong di kurung tutup pertama.
        assertEquals("{\"a\":{\"b\":{\"c\":1}},\"d\":2}",
            SocialMediaExtractor.extractBalancedPlayerResponse("x ytInitialPlayerResponse={\"a\":{\"b\":{\"c\":1}},\"d\":2}; var"))
        // Kurung di dalam string bukan penutup.
        assertEquals("{\"t\":\"} not end {\"}",
            SocialMediaExtractor.extractBalancedPlayerResponse("ytInitialPlayerResponse = {\"t\":\"} not end {\"};"))
        // Kutip ter-escape tak mengakhiri string.
        assertEquals("{\"t\":\"a\\\"}b\"}",
            SocialMediaExtractor.extractBalancedPlayerResponse("ytInitialPlayerResponse = {\"t\":\"a\\\"}b\"};"))
        // Identifier lebih panjang dengan awalan sama ditolak.
        assertEquals(null,
            SocialMediaExtractor.extractBalancedPlayerResponse("ytInitialPlayerResponseFoo = {\"a\":1};"))
        assertEquals(null,
            SocialMediaExtractor.extractBalancedPlayerResponse("no key here {\"a\":1}"))
        // Tak seimbang dan bukan objek: null.
        assertEquals(null,
            SocialMediaExtractor.extractBalancedPlayerResponse("ytInitialPlayerResponse = {\"a\":1;"))
        assertEquals(null,
            SocialMediaExtractor.extractBalancedPlayerResponse("ytInitialPlayerResponse = 42;"))
    }
}
