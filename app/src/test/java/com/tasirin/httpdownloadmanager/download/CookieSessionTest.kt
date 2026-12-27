package com.tasirin.httpdownloadmanager.download

import java.net.HttpCookie
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Cookie sesi tidak dipersist (issue #1855). */
class CookieSessionTest {

    @Test
    fun `simpan - hanya cookie ber-TTL yang dipersist`() {
        assertTrue(shouldPersistCookie(maxAge = 3600))
        assertTrue(shouldPersistCookie(maxAge = 1))
        assertFalse(shouldPersistCookie(maxAge = 0))
        assertFalse(shouldPersistCookie(maxAge = -1))
    }

    @Test
    fun `muat - entri blob lama bermaxAge nonpositif adalah cookie sesi`() {
        assertTrue(isStoredSessionCookie(hasMaxAge = true, storedMaxAge = -1))
        assertTrue(isStoredSessionCookie(hasMaxAge = true, storedMaxAge = 0))
        assertFalse(isStoredSessionCookie(hasMaxAge = true, storedMaxAge = 3600))
    }

    @Test
    fun `muat - entri format lama tanpa kunci maxAge bukan cookie sesi`() {
        assertFalse(isStoredSessionCookie(hasMaxAge = false, storedMaxAge = -1))
        assertFalse(isStoredSessionCookie(hasMaxAge = false, storedMaxAge = 0))
    }

    @Test
    fun `kunci asal - domain dinormalisasi huruf kecil tanpa titik tepi`() {
        assertTrue(cookieOriginKey("sess", ".Example.COM") == cookieOriginKey("sess", "example.com"))
        assertFalse(cookieOriginKey("sess", "example.com") == cookieOriginKey("other", "example.com"))
        assertFalse(cookieOriginKey("sess", "example.com") == cookieOriginKey("sess", "victim.com"))
    }

    @Test
    fun `muat - blob baru ber-flag httpsSet dipulihkan apa adanya (issue 2082)`() {
        assertTrue(restoredCookieSetHttps(hasFlag = true, storedFlag = true))
        assertFalse(restoredCookieSetHttps(hasFlag = true, storedFlag = false))
    }

    @Test
    fun `muat - blob lama tanpa flag skema dianggap dipasang lewat https (issue 2082)`() {
        // Gagal-tertutup: tanpa kunci "httpsSet", cookie lama tak boleh
        // turun ke http sesudah restart.
        assertTrue(restoredCookieSetHttps(hasFlag = false, storedFlag = false))
        assertTrue(restoredCookieSetHttps(hasFlag = false, storedFlag = true))
    }

    @Test
    fun `muat - cookie blob lama tanpa flag tidak turun ke http tapi tetap terkirim lewat https (issue 2082)`() {
        // Peta gerbang hasil pemulihan blob lama (tanpa flag -> https).
        val httpsSet = mapOf(
            cookieIdentityKey("sess", "example.com", "/") to
                restoredCookieSetHttps(hasFlag = false, storedFlag = false)
        )
        val c = HttpCookie("sess", "abc")
        c.domain = "example.com"
        c.path = "/"
        c.maxAge = 3600
        assertEquals("", jarCookieHeaderFor(listOf(c), "example.com", "http", "/", httpsSet))
        assertEquals("sess=abc", jarCookieHeaderFor(listOf(c), "example.com", "https", "/", httpsSet))
    }

    @Test
    fun `persist - expAt tercatat tidak diperpanjang persist berikutnya (issue 2444)`() {
        val now = 1_700_000_000_000L
        // Persist pertama: kedaluwarsa = sekarang + TTL penuh.
        val expAt = cookieExpiryAtMillis(now, maxAgeSec = 3600, knownExpAt = null)
        assertEquals(now + 3_600_000L, expAt)
        // Persist 50 menit kemudian memakai expAt tercatat apa adanya,
        // bukan sekarang + 1 jam lagi.
        assertEquals(
            expAt,
            cookieExpiryAtMillis(now + 50 * 60_000L, maxAgeSec = 3600, knownExpAt = expAt)
        )
        // Menit ke-70 expAt sudah lewat: muat membuang cookie itu.
        assertTrue(expAt <= now + 70 * 60_000L)
    }

    @Test
    fun `persist - maxAge raksasa tidak overflow dan sesi menghasilkan nol (issue 2444)`() {
        val now = 1_700_000_000_000L
        assertTrue(cookieExpiryAtMillis(now, maxAgeSec = 1_000_000_000_000_000L, knownExpAt = null) > now)
        assertEquals(0L, cookieExpiryAtMillis(now, maxAgeSec = 0, knownExpAt = null))
        assertEquals(0L, cookieExpiryAtMillis(now, maxAgeSec = -1, knownExpAt = 0L))
    }

    @Test
    fun `secure - cookie Secure tidak turun ke http walau httpsSet false (issue 2449)`() {
        val c = HttpCookie("sess", "abc")
        c.domain = "example.com"
        c.path = "/"
        c.maxAge = 3600
        c.secure = true
        val httpsSet = mapOf(cookieIdentityKey("sess", "example.com", "/") to false)
        assertEquals("", jarCookieHeaderFor(listOf(c), "example.com", "http", "/", httpsSet))
        assertEquals("sess=abc", jarCookieHeaderFor(listOf(c), "example.com", "https", "/", httpsSet))
    }

    @Test
    fun `secure - Set-Cookie Secure lewat http ditolak, lewat https diterima (issue 2449)`() {
        val headers = mapOf(
            "Set-Cookie" to listOf("sess=abc; Secure; Max-Age=3600; Path=/")
        )
        assertTrue(acceptedResponseCookies("example.com", headers, "http").isEmpty())
        val viaHttps = acceptedResponseCookies("example.com", headers, "https")
        assertEquals(1, viaHttps.size)
        assertTrue(viaHttps[0].secure)
        // Tanpa Secure, http tetap diterima seperti sebelumnya.
        val plain = mapOf("Set-Cookie" to listOf("sess=abc; Max-Age=3600; Path=/"))
        assertEquals(1, acceptedResponseCookies("example.com", plain, "http").size)
    }

    @Test
    fun `muat - entri tanpa asal dibuang walau domain bukan akhiran publik (issue 2026)`() {
        // Racun pra-1956 ber-Domain registrable tak bisa dibedakan dari
        // cookie sah tanpa asal — gagal-tertutup.
        assertFalse(isStoredCookieOriginAcceptable(origin = null, domain = "victim.com"))
        assertFalse(isStoredCookieOriginAcceptable(origin = "", domain = "victim.com"))
        assertFalse(isStoredCookieOriginAcceptable(origin = "   ", domain = "example.com"))
    }

    @Test
    fun `muat - entri ber-asal divonis kebijakan scope yang sama seperti put (issue 2026)`() {
        // Sah: asal sama dengan domain, atau domain suffix asal.
        assertTrue(isStoredCookieOriginAcceptable(origin = "example.com", domain = "example.com"))
        assertTrue(isStoredCookieOriginAcceptable(origin = "www.example.com", domain = "example.com"))
        // Racun: domain bukan suffix asal.
        assertFalse(isStoredCookieOriginAcceptable(origin = "evil.example", domain = "victim.com"))
        // Racun: domain suffix asal tetapi akhiran publik.
        assertFalse(isStoredCookieOriginAcceptable(origin = "tenant.co.uk", domain = "co.uk"))
        // Asal dinormalisasi seperti kunci (huruf besar / titik akhir).
        assertTrue(isStoredCookieOriginAcceptable(origin = "WWW.Example.COM.", domain = "example.com"))
    }

    @Test
    fun `plafon jar - ukuran nama plus nilai dibatasi 4096 (issue 2500)`() {
        assertTrue(isCookieSizeAllowed("a", "x".repeat(4095)))
        assertFalse(isCookieSizeAllowed("a", "x".repeat(4096)))
        val headers = mapOf(
            "Set-Cookie" to listOf("big=" + "x".repeat(5000) + "; Max-Age=3600; Path=/")
        )
        assertTrue(acceptedResponseCookies("example.com", headers, "https").isEmpty())
    }

    @Test
    fun `plafon jar - kelebihan per domain dibuang, cookie lama dipertahankan (issue 2500)`() {
        fun cookie(name: String, domain: String = "example.com"): HttpCookie =
            HttpCookie(name, "v").apply { this.domain = domain; path = "/" }
        // 51 tanaman baru satu domain: yang ke-51 dibuang.
        val many = (0..50).map { cookie("c$it") }
        assertEquals(listOf("c50"), cookiesToEvictForCaps(many, emptySet()).map { it.name })
        // Cookie lama di ekor daftar menang atas tanaman baru di kepala.
        val mixed = (0 until 50).map { cookie("n$it") } + cookie("old")
        val evicted = cookiesToEvictForCaps(
            mixed, setOf(cookieIdentityKey("old", "example.com", "/"))
        )
        assertEquals(listOf("n49"), evicted.map { it.name })
        // Kegedean selalu dibuang; domain lain tak ikut kena.
        val big = HttpCookie("big", "x".repeat(5000)).apply {
            domain = "example.com"; path = "/"
        }
        assertEquals(
            listOf("big"),
            cookiesToEvictForCaps(listOf(big, cookie("ok", "other.com")), emptySet())
                .map { it.name }
        )
    }

    @Test
    fun `plafon jar - header kirim dibatasi 16 KiB (issue 2500)`() {
        val cookies = (0 until 5).map { i ->
            HttpCookie("c$i", "x".repeat(4000)).apply {
                domain = "example.com"; path = "/"; maxAge = 3600
            }
        }
        val header = jarCookieHeaderFor(cookies, "example.com", "https", "/", emptyMap())
        assertEquals(16_018, header.length)
        assertTrue(header.contains("c3="))
        assertFalse(header.contains("c4="))
    }

    @Test
    fun `kunci metadata - path membedakan cookie se-nama (issue 2501)`() {
        assertFalse(
            cookieIdentityKey("sid", "example.com", "/app") ==
                cookieIdentityKey("sid", "example.com", "/")
        )
        assertTrue(
            cookieIdentityKey("sid", ".Example.COM", "/app") ==
                cookieIdentityKey("sid", "example.com", "/app")
        )
        // Path default platform: direktori URI permintaan.
        assertEquals("/", cookieDefaultPath(""))
        assertEquals("/", cookieDefaultPath("/file"))
        assertEquals("/app/", cookieDefaultPath("/app/file"))
        assertEquals("/app/", cookieDefaultPath("/app/"))
        assertEquals("/a/b/", cookieDefaultPath("/a/b/c"))
        // Tanpa Path dari /app/file: path tersimpan /app/, bukan /.
        val accepted = acceptedResponseCookies(
            "example.com",
            mapOf("Set-Cookie" to listOf("sid=abc; Max-Age=3600")),
            "https", "/app/file"
        )
        assertEquals("/app/", accepted[0].path)
    }

    @Test
    fun `kirim - flag httpsSet per path tidak menular ke cookie se-nama (issue 2501)`() {
        fun sid(value: String, path: String): HttpCookie =
            HttpCookie("sid", value).apply {
                domain = "example.com"; this.path = path; maxAge = 3600
            }
        val cookies = listOf(sid("app", "/app"), sid("root", "/"))
        val httpsSet = mapOf(
            cookieIdentityKey("sid", "example.com", "/app") to true,
            cookieIdentityKey("sid", "example.com", "/") to false
        )
        // Turun ke http di /app/x: hanya sid root yang boleh terkirim.
        assertEquals(
            "sid=root",
            jarCookieHeaderFor(cookies, "example.com", "http", "/app/x", httpsSet)
        )
        assertEquals(
            "sid=app; sid=root",
            jarCookieHeaderFor(cookies, "example.com", "https", "/app/x", httpsSet)
        )
    }

    @Test
    fun `peringatan kredensial lemah - latch decrypt cookie ikut menyalakan (issue 3043)`() {
        // Ekspektasi dibuktikan port Python 1:1
        // (audit-dm-20261227-2/port-download-maraton10.py).
        assertTrue(weakCredentialWarning(false, false, true))
        assertTrue(weakCredentialWarning(false, true, false))
        assertTrue(weakCredentialWarning(true, false, false))
        assertFalse(weakCredentialWarning(false, false, false))
    }

    @Test
    fun `muat - blob cookie korup sesudah decrypt dinilai korup (issue 3044)`() {
        // Ekspektasi dibuktikan port Python 1:1
        // (audit-dm-20261227-2/port-download-maraton10.py).
        assertTrue(storedCookieBlobCorrupt(false, true, parseOk = false))
        assertTrue(storedCookieBlobCorrupt(false, false, parseOk = false))
        assertTrue(storedCookieBlobCorrupt(true, true, parseOk = false))
        assertFalse(storedCookieBlobCorrupt(true, false, parseOk = false))
        assertFalse(storedCookieBlobCorrupt(false, true, parseOk = true))
    }
}
