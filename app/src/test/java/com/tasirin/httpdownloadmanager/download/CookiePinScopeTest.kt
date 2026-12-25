package com.tasirin.httpdownloadmanager.download

import java.net.HttpCookie
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Jar cookie ter-scope hostname asal, bukan IP literal pin (issue #2028). */
class CookiePinScopeTest {

    private fun cookie(
        name: String,
        value: String,
        domain: String?,
        path: String? = "/",
        maxAge: Long = 3600
    ): HttpCookie {
        val c = HttpCookie(name, value)
        if (domain != null) c.domain = domain
        if (path != null) c.path = path
        c.maxAge = maxAge
        return c
    }

    @Test
    fun `kirim - cookie host-only terkirim ke host yang sama (issue 2028)`() {
        val header = jarCookieHeaderFor(
            listOf(cookie("sess", "abc", "example.com")),
            "example.com", "https", "/", emptyMap()
        )
        assertEquals("sess=abc", header)
    }

    @Test
    fun `kirim - cookie Domain terkirim ke subdomain yang sama (issue 2028)`() {
        val header = jarCookieHeaderFor(
            listOf(cookie("sess", "abc", "example.com")),
            "api.example.com", "https", "/", emptyMap()
        )
        assertEquals("sess=abc", header)
    }

    @Test
    fun `kirim - cookie host A tidak terkirim ke host B (issue 2028)`() {
        val header = jarCookieHeaderFor(
            listOf(cookie("sess", "abc", "example.com")),
            "evil.com", "https", "/", emptyMap()
        )
        assertEquals("", header)
    }

    @Test
    fun `kirim - cookie ber-domain IP literal tidak terkirim ke hostname berbagi IP (issue 2028)`() {
        // Bentuk bocor #2028: cookie sesi a-contoh tersimpan di bawah
        // IP pin, lalu host lain yang me-resolve ke IP yang sama
        // menerimanya lewat get() platform. Saringan kirim milik
        // sendiri menilainya terhadap hostname target, bukan IP.
        val header = jarCookieHeaderFor(
            listOf(cookie("sess", "abc", "93.184.216.34")),
            "evil.com", "https", "/", emptyMap()
        )
        assertEquals("", header)
    }

    @Test
    fun `kirim - cookie ber-domain IP literal terkirim ke IP yang sama persis (issue 2028)`() {
        // Host yang memang ber-IP itu adalah identitas asal itu
        // sendiri (URL diketik sebagai literal IP, bukan pin).
        val header = jarCookieHeaderFor(
            listOf(cookie("sess", "abc", "93.184.216.34")),
            "93.184.216.34", "https", "/", emptyMap()
        )
        assertEquals("sess=abc", header)
    }

    @Test
    fun `kirim - cookie ber-domain IP literal tidak terkirim ke hostname ber-sufiks numerik (issue 2063)`() {
        // Residu #2028: gerbang kirim hanya memeriksa host peminta,
        // jadi domain 192.168.1.1 lolos ke x.192.168.1.1 lewat
        // endsWith — cookie sesi NAS/router terkirim ke penyerang.
        val header = jarCookieHeaderFor(
            listOf(cookie("sess", "abc", "192.168.1.1")),
            "x.192.168.1.1", "https", "/", emptyMap()
        )
        assertEquals("", header)
    }

    @Test
    fun `kirim - cookie host-only tidak terkirim ke subdomain (issue 2137)`() {
        // Skenario issue: server victim.example.com memasang sess
        // TANPA Domain (host-only, RFC 6265 §5.4) — cookie itu
        // sebelumnya tersimpan dengan domain victim.example.com dan
        // suffix-match mengirimnya ke evil.victim.example.com.
        // Dengan jejak host-only, subdomain ditolak, host persis
        // tetap menerima, dan cookie ber-Domain tetap boleh ke
        // subdomain (kontrol: perilaku #2028 tak berubah).
        val hostOnly = mapOf(
            cookieIdentityKey("sess", "victim.example.com", "/") to true
        )
        val cookies = listOf(cookie("sess", "abc", "victim.example.com"))
        assertEquals(
            "",
            jarCookieHeaderFor(cookies, "evil.victim.example.com", "https", "/", emptyMap(), hostOnly)
        )
        assertEquals(
            "sess=abc",
            jarCookieHeaderFor(cookies, "victim.example.com", "https", "/", emptyMap(), hostOnly)
        )
        assertEquals(
            "sess=abc",
            jarCookieHeaderFor(
                cookies, "api.victim.example.com", "https", "/", emptyMap(),
                mapOf(cookieIdentityKey("sess", "victim.example.com", "/") to false)
            )
        )
        // Tanpa jejak (pemanggil lama): perilaku lama dipertahankan.
        assertEquals(
            "sess=abc",
            jarCookieHeaderFor(cookies, "api.victim.example.com", "https", "/", emptyMap())
        )
    }

    @Test
    fun `kirim - cookie host-only host tanpa titik tetap terkirim ke host itu (issue 2137)`() {
        // Bentuk `host.local` (host tanpa titik) adalah host itu
        // sendiri, bukan subdomain — jangan sampai gerbang host-only
        // membuang cookie sesi host dotless yang sah.
        val hostOnly = mapOf(cookieIdentityKey("sess", "nas.local", "/") to true)
        assertEquals(
            "sess=abc",
            jarCookieHeaderFor(
                listOf(cookie("sess", "abc", "nas.local")),
                "nas", "https", "/", emptyMap(), hostOnly
            )
        )
    }

    @Test
    fun `panen - cookie tanpa Domain tercatat host-only, cookie ber-Domain tidak (issue 2137)`() {
        val hostOnlyKeys = hostOnlyResponseCookieKeys(
            "victim.example.com",
            mapOf(
                "Set-Cookie" to listOf(
                    "sess=abc123",
                    "pref=dark; Domain=.example.com; Path=/",
                    "bad=1; Domain=.evil.com"
                )
            )
        )
        assertEquals(
            setOf(cookieIdentityKey("sess", "victim.example.com", "/")),
            hostOnlyKeys
        )
        // Sepakat dengan acceptedResponseCookies: yang diterima hanya
        // sess (host-only) dan pref (Domain sah); bad ditolak.
        val accepted = acceptedResponseCookies(
            "victim.example.com",
            mapOf(
                "Set-Cookie" to listOf(
                    "sess=abc123",
                    "pref=dark; Domain=.example.com; Path=/",
                    "bad=1; Domain=.evil.com"
                )
            )
        )
        assertEquals(2, accepted.size)
    }

    @Test
    fun `saring host-only - nama cookie host-only yang bocor ke subdomain diambil untuk get() (issue 2137)`() {
        val hostOnly = mapOf(
            cookieIdentityKey("sess", "victim.example.com", "/") to true,
            cookieIdentityKey("pref", "victim.example.com", "/") to false
        )
        // Subdomain: hanya sess (host-only) yang bocor lewat
        // suffix-match platform — pref ber-Domain bukan urusan
        // saringan ini.
        assertEquals(
            setOf("sess"),
            hostOnlyCookieNamesFor("evil.victim.example.com", hostOnly)
        )
        // Host persis: tak ada yang bocor, tak ada yang disaring.
        assertEquals(
            emptySet<String>(),
            hostOnlyCookieNamesFor("victim.example.com", hostOnly)
        )
        // Host lain yang tak se-suffix: tak ada yang bocor.
        assertEquals(
            emptySet<String>(),
            hostOnlyCookieNamesFor("example.com", hostOnly)
        )
    }

    @Test
    fun `muat - jejak host-only blob lama dipulihkan gagal-tertutup (issue 2137)`() {
        // Blob baru: nilai tersimpan dipakai apa adanya.
        assertTrue(restoredCookieHostOnly(true, true, "example.com", "www.example.com"))
        assertFalse(restoredCookieHostOnly(true, false, "example.com", "www.example.com"))
        // Blob lama tanpa kunci: domain==origin tak bisa dibedakan
        // dari host-only → host-only (fail-closed); domain!=origin
        // sudah pasti cookie ber-Domain → bukan host-only.
        assertTrue(restoredCookieHostOnly(false, false, "example.com", "example.com"))
        assertFalse(restoredCookieHostOnly(false, false, "example.com", "www.example.com"))
    }

    @Test
    fun `kirim - cookie host-only IP literal tetap terkirim ke IP yang sama persis (issue 2063)`() {
        val header = jarCookieHeaderFor(
            listOf(cookie("sess", "abc", "192.168.1.1")),
            "192.168.1.1", "https", "/", emptyMap()
        )
        assertEquals("sess=abc", header)
    }

    @Test
    fun `kirim - cookie ber-domain IPv6 literal tidak terkirim ke host lain (issue 2063)`() {
        val dropped = jarCookieHeaderFor(
            listOf(cookie("sess", "abc", "::1")),
            "example.com", "https", "/", emptyMap()
        )
        assertEquals("", dropped)
        val kept = jarCookieHeaderFor(
            listOf(cookie("sess", "abc", "::1")),
            "::1", "https", "/", emptyMap()
        )
        assertEquals("sess=abc", kept)
    }

    @Test
    fun `kirim - cookie yang dipasang lewat https tidak turun ke http (issue 2028)`() {
        val httpsSet = mapOf(cookieIdentityKey("sess", "example.com", "/") to true)
        val dropped = jarCookieHeaderFor(
            listOf(cookie("sess", "abc", "example.com")),
            "example.com", "http", "/", httpsSet
        )
        assertEquals("", dropped)
        val kept = jarCookieHeaderFor(
            listOf(cookie("sess", "abc", "example.com")),
            "example.com", "https", "/", httpsSet
        )
        assertEquals("sess=abc", kept)
    }

    @Test
    fun `kirim - cookie yang dipasang lewat http tetap terkirim lewat http (issue 2028)`() {
        val httpsSet = mapOf(cookieIdentityKey("sess", "example.com", "/") to false)
        val header = jarCookieHeaderFor(
            listOf(cookie("sess", "abc", "example.com")),
            "example.com", "http", "/", httpsSet
        )
        assertEquals("sess=abc", header)
    }

    @Test
    fun `kirim - path cookie dihormati (issue 2028)`() {
        val cookies = listOf(cookie("sess", "abc", "example.com", path = "/app"))
        assertEquals(
            "",
            jarCookieHeaderFor(cookies, "example.com", "https", "/other", emptyMap())
        )
        assertEquals(
            "sess=abc",
            jarCookieHeaderFor(cookies, "example.com", "https", "/app/x", emptyMap())
        )
    }

    @Test
    fun `kirim - path cookie cocok batas segmen bukan prefiks mentah (issue 2084)`() {
        // Skenario issue: cookie Path=/app dulu ikut terkirim ke
        // /application dan /app-evil lewat startsWith mentah.
        val cookies = listOf(cookie("sess", "abc", "example.com", path = "/app"))
        assertEquals(
            "",
            jarCookieHeaderFor(cookies, "example.com", "https", "/application/x", emptyMap())
        )
        assertEquals(
            "",
            jarCookieHeaderFor(cookies, "example.com", "https", "/app-evil", emptyMap())
        )
        // Kontrol: sama persis dan anak segmen tetap terkirim.
        assertEquals(
            "sess=abc",
            jarCookieHeaderFor(cookies, "example.com", "https", "/app", emptyMap())
        )
        assertEquals(
            "sess=abc",
            jarCookieHeaderFor(cookies, "example.com", "https", "/app/", emptyMap())
        )
        // Klausul RFC 6265 ujung-`/` : cookie Path=/app/ tetap
        // terkirim ke /app/x (aturan "cookie-path + /" saja akan
        // menuntut /app// dan mematahkannya).
        val slashCookies = listOf(cookie("sess", "abc", "example.com", path = "/app/"))
        assertEquals(
            "sess=abc",
            jarCookieHeaderFor(slashCookies, "example.com", "https", "/app/x", emptyMap())
        )
        assertEquals(
            "",
            jarCookieHeaderFor(slashCookies, "example.com", "https", "/app", emptyMap())
        )
    }

    @Test
    fun `kirim - cookie kedaluwarsa dibuang (issue 2028)`() {
        val header = jarCookieHeaderFor(
            listOf(cookie("sess", "abc", "example.com", maxAge = 0)),
            "example.com", "https", "/", emptyMap()
        )
        assertEquals("", header)
    }

    @Test
    fun `kirim - beberapa cookie digabung dengan pemisah titik koma (issue 2028)`() {
        val header = jarCookieHeaderFor(
            listOf(
                cookie("sess", "abc", "example.com"),
                cookie("pref", "dark", "example.com")
            ),
            "example.com", "https", "/", emptyMap()
        )
        assertEquals("sess=abc; pref=dark", header)
    }

    @Test
    fun `saring https - nama yang tercatat dipasang lewat https dibuang dari header (issue 2028)`() {
        assertEquals(
            "other=2",
            stripHttpsSetCookies("sess=1; other=2", setOf("sess"))
        )
        assertEquals("", stripHttpsSetCookies("sess=1", setOf("sess")))
        assertEquals(
            "sess=1; other=2",
            stripHttpsSetCookies("sess=1; other=2", emptySet())
        )
    }

    @Test
    fun `saring https - nilai berkutip ber titik koma tak terpotong (issue 2672)`() {
        assertEquals(
            "sess=\"a;b\"",
            stripHttpsSetCookies("sess=\"a;b\"; other=2", setOf("other"))
        )
        assertEquals(
            "other=2",
            stripHttpsSetCookies("sess=\"a;b\"; other=2", setOf("sess"))
        )
        assertEquals(
            "a=1; b=2",
            stripHttpsSetCookies("a=1; sess=\"x;y;z\"; b=2", setOf("sess"))
        )
        // Kutip ter-escape di dalam nilai tak menutup kutip.
        assertEquals(
            "sess=\"a\\\";b\"",
            stripHttpsSetCookies("sess=\"a\\\";b\"; other=2", setOf("other"))
        )
    }

    @Test
    fun `saring https - nama hanya diambil bila domainnya mencakup host target (issue 2028)`() {
        val httpsSet = mapOf(
            cookieIdentityKey("sess", "example.com", "/") to true,
            cookieIdentityKey("other", "victim.com", "/") to true,
            cookieIdentityKey("plain", "example.com", "/") to false
        )
        assertEquals(setOf("sess"), httpsSetCookieNamesFor("www.example.com", httpsSet))
        assertEquals(emptySet<String>(), httpsSetCookieNamesFor("evil.com", httpsSet))
    }

    @Test
    fun `panen - cookie Domain sah diterima bila host peminta hostname (issue 2028)`() {
        // Inti perbaikan (b): put() platform dulu menilai Domain
        // terhadap IP literal sehingga cookie sah ini dibuang
        // diam-diam; panen kini menilai terhadap hostname asal.
        val accepted = acceptedResponseCookies(
            "www.example.com",
            mapOf("Set-Cookie" to listOf("sess=abc123; Domain=.example.com; Path=/"))
        )
        assertEquals(1, accepted.size)
        assertEquals("example.com", accepted[0].domain)
    }

    @Test
    fun `panen - cookie Domain ditolak bila host peminta IP literal (issue 2028)`() {
        val accepted = acceptedResponseCookies(
            "93.184.216.34",
            mapOf("Set-Cookie" to listOf("sess=abc123; Domain=.example.com; Path=/"))
        )
        assertTrue(accepted.isEmpty())
    }

    @Test
    fun `panen - cookie host-only diterima dengan domain default host peminta (issue 2028)`() {
        val accepted = acceptedResponseCookies(
            "example.com",
            mapOf("Set-Cookie" to listOf("sess=abc123"))
        )
        assertEquals(1, accepted.size)
        assertEquals("example.com", accepted[0].domain)
        assertEquals("/", accepted[0].path)
    }

    @Test
    fun `panen - cookie host-only dari IP literal diterima di bawah IP itu (issue 2028)`() {
        val accepted = acceptedResponseCookies(
            "93.184.216.34",
            mapOf("Set-Cookie" to listOf("sess=abc123"))
        )
        assertEquals(1, accepted.size)
        assertEquals("93.184.216.34", accepted[0].domain)
    }

    @Test
    fun `panen - tanam lintas-domain dan akhiran publik ditolak (issue 2028)`() {
        assertTrue(
            acceptedResponseCookies(
                "example.com",
                mapOf("Set-Cookie" to listOf("sess=abc123; Domain=.victim.com"))
            ).isEmpty()
        )
        assertTrue(
            acceptedResponseCookies(
                "tenant.co.uk",
                mapOf("Set-Cookie" to listOf("sess=abc123; Domain=.co.uk"))
            ).isEmpty()
        )
    }

    @Test
    fun `muat - entri ber-asal IP literal dibuang (issue 2028)`() {
        // Blob pra-perbaikan menyimpan cookie host-only di bawah IP
        // pin — tak bisa dibedakan dari cookie sah host ber-IP itu.
        assertFalse(isStoredCookieOriginAcceptable("93.184.216.34", "93.184.216.34"))
        assertFalse(isStoredCookieOriginAcceptable("192.168.1.10", "192.168.1.10"))
        // Kontrol: asal hostname tetap lolos seperti sebelumnya.
        assertTrue(isStoredCookieOriginAcceptable("example.com", "example.com"))
    }
}
