package com.tasirin.httpdownloadmanager.download

import com.tasirin.httpdownloadmanager.SourceLocator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException
import java.net.URL

class RedirectSafetyTest {
    @Test
    fun `anggaran permintaan redirect - lima hop sah sampai target (issue 2864)`() {
        // 5 redirect = 6 permintaan (termasuk final ke target);
        // anggaran lama 5 memvonis hop kelima tanpa meminta target.
        assertEquals(6, redirectRequestBudget(5))
        assertEquals(1, redirectRequestBudget(0))
    }

    @Test
    fun `referer asal menyertakan port non-bawaan saja`() {
        // Issue #1488: nilai harapan dibuktikan port Python 1:1
        // (audit-dm-r17/port_1488.py).
        assertEquals("http://example.com/", originRefererOf("http://example.com/file"))
        assertEquals("http://example.com/", originRefererOf("http://example.com:80/file"))
        assertEquals("http://example.com:8080/", originRefererOf("http://example.com:8080/file"))
        assertEquals("https://example.com/", originRefererOf("https://example.com/x"))
        assertEquals("https://example.com/", originRefererOf("https://example.com:443/x"))
        assertEquals("https://example.com:8443/", originRefererOf("https://example.com:8443/x"))
        assertEquals(
            "http://192.168.1.5:5000/",
            originRefererOf("http://192.168.1.5:5000/a/b?x=1")
        )
        // #2347: host IPv6 wajib berkurung siku di Referer.
        assertEquals(
            "http://[2001:db8::1]:8080/",
            originRefererOf("http://[2001:db8::1]:8080/file")
        )
        assertEquals("http://[::1]/", originRefererOf("http://[::1]/file"))
        assertNull(originRefererOf("bukan-url"))
        assertNull(originRefererOf(""))
    }

    @Test
    fun `redirect target resolves relative location and blocks non-http`() {
        assertEquals(
            "https://example.com/file.bin",
            redirectTarget("https://example.com/a", "/file.bin")
        )
        assertNull(redirectTarget("https://example.com/a", "ftp://example.com/file"))
        assertNull(redirectTarget("https://example.com/a", ""))
        assertNull(redirectTarget("https://example.com/a", null))
    }

    @Test
    fun `redirect target blocks loopback and metadata hosts`() {
        assertNull(redirectTarget("https://example.com/a", "http://127.0.0.1/x"))
        assertNull(redirectTarget("https://example.com/a", "http://localhost:8080/x"))
        assertNull(redirectTarget("https://example.com/a", "http://169.254.169.254/latest"))
        assertNull(redirectTarget("https://example.com/a", "http://2130706433/x"))
        // LAN privat tetap diizinkan (unduhan NAS lokal sah)
        assertEquals(
            "http://192.168.1.10/file.bin",
            redirectTarget("https://example.com/a", "http://192.168.1.10/file.bin")
        )
    }

    @Test
    fun `metadata alibaba dan aws ipv6 diblokir semua gerbang`() {
        // Issue #2140: 100.100.100.200 (metadata Alibaba, setara
        // 169.254.169.254) lolos gerbang literal + resolve; fd00:ec2::254
        // (metadata IPv6 AWS) juga lolos — keduanya kini ditolak di
        // semua lapis, termasuk bentuk numerik/samaran.
        // Gerbang literal: dotted biasa + bentuk numerik + mapped/NAT64.
        for (blocked in listOf(
            "100.100.100.200",
            "100.100.25800", // a.b.c, c 16-bit
            "100.6579400", // a.b, b 24-bit
            "1684301000", // angka tunggal
            "0x64.0x64.0x64.0xc8", // heks
            "[::ffff:100.100.100.200]", // mapped
            "[64:ff9b::6464:64c8]", // NAT64 well-known
            "[fd00:ec2::254]", // metadata IPv6 AWS, ringkas
            "[fd00:ec2:0:0:0:0:0:254]" // metadata IPv6 AWS, penuh
        )) {
            assertTrue(blocked, isBlockedLiteralHost(blocked))
            assertTrue(blocked, isBlockedRedirectHost(urlHostOf("http://$blocked/x")))
        }
        // Jalur resolve: A 100.100.100.200 + AAAA fd00:ec2::254 +
        // mapped/compatible/NAT64 yang membungkusnya.
        assertTrue(isDangerousResolvedAddress(java.net.InetAddress.getByName("100.100.100.200")))
        assertTrue(isDangerousResolvedAddress(java.net.InetAddress.getByName("fd00:ec2::254")))
        assertTrue(isDangerousResolvedAddress(mappedAddress(100, 100, 100, 200)))
        assertTrue(isDangerousResolvedAddress(compatibleAddress(100, 100, 100, 200)))
        assertTrue(isDangerousResolvedAddress(nat64Address(100, 100, 100, 200)))
        // Kontrol: tetangga + publik tetap lolos.
        assertFalse(isDangerousResolvedAddress(java.net.InetAddress.getByName("100.100.100.201")))
        assertFalse(isDangerousResolvedAddress(java.net.InetAddress.getByName("100.100.100.199")))
        assertFalse(isBlockedLiteralHost("100.100.100.201"))
        assertFalse(isBlockedLiteralHost("[fd00:ec2::253]"))
        // Redirect ke keduanya ditolak.
        assertNull(redirectTarget("https://example.com/a", "http://100.100.100.200/latest/meta-data/"))
        assertNull(redirectTarget("https://example.com/a", "http://[fd00:ec2::254]/latest/meta-data/"))
    }

    @Test
    fun `url awal api-add memakai gerbang host yang sama dengan redirect`() {
        // Issue #1576: /api/add kini menolak URL awal ke loopback/metadata
        // dengan gerbang yang sama seperti redirect (urlHostOf +
        // isBlockedRedirectHost); tanpa ini URL awal lolos begitu saja.
        for (blocked in listOf(
            "http://127.0.0.1:8080/api/snapshot",
            "http://169.254.169.254/latest/meta-data/",
            "http://0/",
            "http://2130706433/",
            "http://[::1]/x",
            "http://localhost:8080/x"
        )) {
            assertTrue(blocked, isBlockedRedirectHost(urlHostOf(blocked)))
        }
        // LAN privat + internet tetap lolos (unduhan NAS sah).
        for (allowed in listOf(
            "http://192.168.1.10/file.zip",
            "http://10.0.0.5:5000/f.bin",
            "https://example.com/file.bin"
        )) {
            assertFalse(allowed, isBlockedRedirectHost(urlHostOf(allowed)))
        }
    }

    @Test
    fun `blocked redirect host covers short ipv4 forms`() {
        // Bentuk ringkas inet_aton: 127.1 dan 127.0.1 = 127.0.0.1.
        assertTrue(isBlockedRedirectHost("127.1"))
        assertTrue(isBlockedRedirectHost("127.0.1"))
        assertTrue(isBlockedRedirectHost("0x7f.1"))
        assertTrue(isBlockedRedirectHost("0x7f.0.1"))
        assertNull(redirectTarget("https://example.com/a", "http://127.1/x"))
        assertNull(redirectTarget("https://example.com/a", "http://127.0.1/x"))
        // Bukan loopback: 2/3 bagian biasa tetap lolos.
        assertFalse(isBlockedRedirectHost("126.1"))
        assertFalse(isBlockedRedirectHost("example.com"))
    }

    @Test
    fun `blocked redirect host covers numeric and local variants`() {
        assertTrue(isBlockedRedirectHost("127.0.0.1"))
        assertTrue(isBlockedRedirectHost("localhost"))
        assertTrue(isBlockedRedirectHost("0.0.0.0"))
        assertTrue(isBlockedRedirectHost("169.254.169.254"))
        assertFalse(isBlockedRedirectHost("192.168.1.10"))
        assertFalse(isBlockedRedirectHost("example.com"))
    }

    @Test
    fun `blocked redirect host covers unspecified wildcard variants`() {
        // 0.0.0.0 tersamar desimal/oktal/heks = wildcard, wajib ditolak.
        assertTrue(isBlockedRedirectHost("0"))
        assertTrue(isBlockedRedirectHost("0x0"))
        assertTrue(isBlockedRedirectHost("0x0.0.0.0"))
        assertTrue(isBlockedRedirectHost("00.0.0.0"))
        assertTrue(isBlockedRedirectHost("0.0.0"))
        assertTrue(isBlockedRedirectHost("0.0"))
        assertNull(redirectTarget("https://example.com/a", "http://0/x"))
        assertNull(redirectTarget("https://example.com/a", "http://0x0.0.0.0/x"))
        // IPv6 unspecified panjang & mapped wildcard.
        assertTrue(isBlockedRedirectHost("[0:0:0:0:0:0:0:0]"))
        assertTrue(isBlockedRedirectHost("[::ffff:0.0.0.0]"))
        assertTrue(isBlockedRedirectHost("::ffff:127.0.0.1"))
        // 0.0.0.0/8 bukan wildcard semata (issue #2011): 0.0.0.1
        // berperilaku seperti loopback di kernel Linux, jadi ditolak.
        assertTrue(isBlockedRedirectHost("0.0.0.1"))
        assertNull(redirectTarget("https://example.com/a", "http://0.0.0.1:8080/api/x"))
        // Bukan 0/8: tetap lolos.
        assertFalse(isBlockedRedirectHost("10.0.0.1"))
    }

    @Test
    fun `blocked literal host covers zero slash eight in all forms`() {
        // Issue #2011 (residu #1962): jalur hasil-resolve sudah menolak
        // 0.0.0.0/8, tetapi jalur literal hanya menolak 0.0.0.0 persis
        // — 0.0.0.1, 0.1.2.3, dan samaran numeriknya lolos semua gerbang
        // (admission, redirect, mirror, antrean tersimpan) karena
        // semuanya bermuara di isBlockedLiteralHost. Kini oktet pertama
        // 0 sudah cukup, di semua bentuk penulisan.
        for (blocked in listOf(
            "0.0.0.1",
            "0.1.2.3",
            "0.255.255.255",
            "0x0.0.0.1",
            "00.0.0.1",
            "0.0.1",
            "0.1",
            "1",
            "0x1",
            "66051",
            "[::ffff:0.0.0.1]",
            "::ffff:0.0.0.1",
            "[::ffff:0.1.2.3]",
            "[::0.0.0.1]",
            "::0.1.2.3",
            "::ffff:0:1",
            "0:0:0:0:0:ffff:0.1.2.3"
        )) {
            assertTrue(blocked, isBlockedLiteralHost(blocked))
            assertTrue(blocked, isBlockedRedirectHost(blocked))
        }
        // Redirect ke layanan lokal lewat 0/8 ditolak (skenario issue).
        assertNull(redirectTarget("https://example.com/a", "http://0.0.0.1:8080/api/x"))
        assertNull(redirectTarget("https://example.com/a", "http://0.1.2.3:8080/api/x"))
        assertNull(redirectTarget("https://example.com/a", "http://1:8080/api/x"))
        assertNull(redirectTarget("https://example.com/a", "http://[::ffff:0.0.0.1]:8080/api/x"))
        // Helper tertanam: 0/8 kini berbahaya, bukan hanya 0 persis.
        assertTrue(isDangerousEmbeddedIpv4(1))
        assertTrue(isDangerousEmbeddedIpv4(0x00010203))
        assertTrue(isDangerousEmbeddedIpv4(0x00FFFFFF))
        // Bukan 0/8: oktet pertama 1 ke atas tetap lolos.
        assertFalse(isBlockedLiteralHost("1.0.0.1"))
        assertFalse(isBlockedLiteralHost("10.0.0.1"))
        assertFalse(isBlockedRedirectHost("1.0.0.1"))
        assertFalse(isDangerousEmbeddedIpv4(0x01000001))
    }

    @Test
    fun `blocked redirect host covers full-form ipv6 loopback`() {
        // Bentuk penuh tak ternormalisasi (0:0:0:0:0:0:0:1 = ::1) wajib
        // ditolak seperti bentuk ringkasnya.
        assertTrue(isBlockedRedirectHost("[0:0:0:0:0:0:0:1]"))
        assertTrue(isBlockedRedirectHost("0:0:0:0:0:0:0:1"))
        assertTrue(isBlockedRedirectHost("0000:0000:0000:0000:0000:0000:0000:0001"))
        assertTrue(isBlockedRedirectHost("[0:0:0:0:0:0:0:0]"))
        assertNull(redirectTarget("https://example.com/a", "http://[0:0:0:0:0:0:0:1]/x"))
        assertNull(redirectTarget("https://example.com/a", "http://[0:0:0:0:0:0:0:0]/x"))
        // Bukan loopback/unspecified: global unicast dan link-local (LAN)
        // tetap lolos seperti kebijakan LAN IPv4.
        assertFalse(isBlockedRedirectHost("[2001:db8::1]"))
        assertFalse(isBlockedRedirectHost("2001:db8::1"))
        assertFalse(isBlockedRedirectHost("[fe80::1]"))
        assertFalse(isBlockedRedirectHost("::ffff:192.168.1.1"))
    }

    @Test
    fun `blocked redirect host covers ipv6 loopback dengan zone-id`() {
        // Issue #2114: literal ber-zone-id (RFC 6874, "%25eth0") dulu
        // lolos SEMUA gerbang — IPV6_LITERAL_RE tak mengenal '%',
        // jadi cabang mapped/compatible/NAT64/getByName di
        // isBlockedLiteralHost tak pernah jalan, isIpLiteral false
        // sehingga assertLiteralHostAllowedAtConnect langsung return
        // dan koneksi dibuka mentah. Vonis kini dijatuhkan atas alamat
        // dasar sesudah zone dikupas, jadi semua bentuk berbahaya di
        // bawah ditolak di admission, redirect, DAN titik konek
        // (titik konek: isIpLiteral kini true untuk bentuk ber-zone
        // sehingga assert sampai ke isBlockedLiteralHost — prefiks
        // discovery di sana tak bisa menyelamatkan bentuk ini, karena
        // mapped/compatible diputus sebelum NAT64 dan "::1" tak cocok
        // prefiks NAT64 mana pun; assert sendiri tak dipanggil di sini
        // supaya uji tetap murni tanpa lookup DNS discovery).
        for (blocked in listOf(
            "::1%25eth0",
            "[::1%25eth0]",
            "::1%eth0",
            "::ffff:7f00:1%25eth0",
            "[::ffff:7f00:1%25eth0]",
            "::ffff:127.0.0.1%25eth0",
            "0:0:0:0:0:ffff:127.0.0.1%25eth0",
            "[0:0:0:0:0:0:0:1%25eth0]",
            "0:0:0:0:0:0:0:1%25eth0",
            "::ffff:7f00:0001%25eth0",
            "::7f00:1%25eth0",
            "64:ff9b::7f00:1%25eth0",
            "127.0.0.1%25eth0",
            "::ffff:0.0.0.1%25eth0"
        )) {
            assertTrue(blocked, isBlockedLiteralHost(blocked))
            assertTrue(blocked, isBlockedRedirectHost(blocked))
            assertTrue(blocked, isIpLiteral(blocked))
        }
        // Skenario issue: redirect server penyerang ke loopback ber-zone.
        assertNull(redirectTarget("https://example.com/a", "http://[::1%25eth0]:8080/api/snapshot"))
        assertNull(redirectTarget("https://example.com/a", "http://[::ffff:7f00:1%25eth0]:8080/x"))
        // Bukan loopback: link-local ber-zone tetap lolos seperti
        // [fe80::1] tanpa zone (kebijakan LAN), begitu pula global
        // unicast dan mapped publik ber-zone — mengupas zone tak boleh
        // mengubah vonis alamat dasarnya.
        for (allowed in listOf(
            "fe80::1%25eth0",
            "[fe80::1%25eth0]",
            "2001:db8::1%25eth0",
            "[2001:db8::1%25eth0]",
            "::ffff:8.8.8.8%25eth0"
        )) {
            assertFalse(allowed, isBlockedLiteralHost(allowed))
            assertFalse(allowed, isBlockedRedirectHost(allowed))
            assertTrue(allowed, isIpLiteral(allowed))
        }
        // Hostname biasa tetap bukan literal.
        assertFalse(isIpLiteral("example.com"))
    }

    @Test
    fun `blocked redirect host covers hex and long ipv4-mapped loopback`() {
        // #1636: bentuk heks/panjang mapped/compatible tak boleh hanya
        // bertumpu pada InetAddress.isLoopbackAddress (DUGAAN: perilaku
        // itu tak dijamin terdokumentasi di semua JVM/Android).
        // Mapped heks (127.0.0.1 = 7f00:0001).
        assertTrue(isBlockedRedirectHost("::ffff:7f00:1"))
        assertTrue(isBlockedRedirectHost("[::ffff:7f00:1]"))
        assertTrue(isBlockedRedirectHost("::ffff:7f00:0001"))
        assertTrue(isBlockedRedirectHost("::FFFF:7F00:1"))
        assertNull(redirectTarget("https://example.com/a", "http://[::ffff:7f00:1]/x"))
        // Mapped bentuk penuh + dotted.
        assertTrue(isBlockedRedirectHost("0:0:0:0:0:ffff:127.0.0.1"))
        assertTrue(isBlockedRedirectHost("[0:0:0:0:0:ffff:127.0.0.1]"))
        assertTrue(isBlockedRedirectHost("0:0:0:0:0:ffff:7f00:1"))
        // Mapped metadata / link-local.
        assertTrue(isBlockedRedirectHost("::ffff:a9fe:a9fe"))
        assertTrue(isBlockedRedirectHost("::ffff:169.254.169.254"))
        // Compatible (::/96) berbahaya.
        assertTrue(isBlockedRedirectHost("::127.0.0.1"))
        assertTrue(isBlockedRedirectHost("::7f00:1"))
        // Bukan loopback: mapped publik/LAN dan compatible publik lolos.
        assertFalse(isBlockedRedirectHost("::ffff:808:808"))
        assertFalse(isBlockedRedirectHost("::ffff:8.8.8.8"))
        assertFalse(isBlockedRedirectHost("::808:808"))
        // Bentuk penuh ::1 tetap ditolak (jalur getByName).
        assertTrue(isBlockedRedirectHost("0:0:0:0:0:0:0:1"))
        // Helper murni: nilai IPv4 tertanam.
        assertEquals(0x7f000001, ipv4MappedOf("::ffff:7f00:1"))
        assertEquals(0x7f000001, ipv4MappedOf("0:0:0:0:0:ffff:127.0.0.1"))
        assertNull(ipv4MappedOf("2001:db8::1"))
        assertNull(ipv4MappedOf("::1"))
        assertNull(ipv4MappedOf("::ffff:7f00:1:2"))
        assertEquals(0x7f000001, ipv4CompatibleOf("::7f00:1"))
        assertEquals(1, ipv4CompatibleOf("::1"))
        assertNull(ipv4CompatibleOf("::ffff:7f00:1"))
        assertTrue(isDangerousEmbeddedIpv4(0x7f000001))
        assertTrue(isDangerousEmbeddedIpv4((169 shl 24) or (254 shl 16) or (169 shl 8) or 254))
        assertTrue(isDangerousEmbeddedIpv4(0))
        assertFalse(isDangerousEmbeddedIpv4(0x08080808))
        assertFalse(isDangerousEmbeddedIpv4((192 shl 24) or (168 shl 16) or (1 shl 8) or 1))
    }

    @Test
    fun `blocked redirect host covers nat64 loopback`() {
        // Issue #2040: IPv4 tertanam lewat prefiks NAT64 well-known
        // 64:ff9b::/96 (RFC 6052) dulu lolos semua gerbang — hanya
        // mapped dan compatible yang dikenali. Bentuk heks, dotted,
        // penuh, dan berkurung wajib ditolak seperti mapped loopback.
        assertTrue(isBlockedRedirectHost("64:ff9b::127.0.0.1"))
        assertTrue(isBlockedRedirectHost("[64:ff9b::127.0.0.1]"))
        assertTrue(isBlockedRedirectHost("64:ff9b::7f00:1"))
        assertTrue(isBlockedRedirectHost("[64:ff9b::7f00:1]"))
        assertTrue(isBlockedRedirectHost("64:ff9b::7F00:0001"))
        assertTrue(isBlockedRedirectHost("0064:ff9b:0:0:0:0:7f00:1"))
        // Metadata / link-local / 0/8 tertanam lewat NAT64.
        assertTrue(isBlockedRedirectHost("64:ff9b::169.254.169.254"))
        assertTrue(isBlockedRedirectHost("64:ff9b::0.0.0.1"))
        assertTrue(isBlockedRedirectHost("64:ff9b::a9fe:a9fe"))
        // Redirect ke NAT64 loopback ditolak.
        assertNull(redirectTarget("https://example.com/a", "http://[64:ff9b::127.0.0.1]/x"))
        assertNull(redirectTarget("https://example.com/a", "http://[64:ff9b::7f00:1]/x"))
        // Bukan loopback: NAT64 berisi IPv4 publik/LAN tetap lolos —
        // pemakaian NAT64 sah di jaringan IPv6-only tak boleh rusak.
        assertFalse(isBlockedRedirectHost("64:ff9b::8.8.8.8"))
        assertFalse(isBlockedRedirectHost("64:ff9b::808:808"))
        assertFalse(isBlockedRedirectHost("64:ff9b::192.168.1.1"))
        // Helper murni: nilai IPv4 tertanam (ekspektasi dibuktikan
        // dulu lewat port Python 1:1, 27/27 lolos).
        assertEquals(0x7f000001, ipv4Nat64Of("64:ff9b::7f00:1"))
        assertEquals(0x7f000001, ipv4Nat64Of("64:ff9b::127.0.0.1"))
        assertEquals(0x08080808, ipv4Nat64Of("64:ff9b::8.8.8.8"))
        assertEquals(0x7f000001, ipv4Nat64Of("0064:ff9b:0:0:0:0:7f00:1"))
        assertNull(ipv4Nat64Of("2001:db8::1"))
        assertNull(ipv4Nat64Of("::ffff:7f00:1"))
        // Prefiks local-use 64:ff9b:1::/48 (RFC 8215) BUKAN /96 —
        // susunan byte-nya beda, jadi dulu sengaja tak dikenali
        // (residu #2040); sejak #2064 ia divonis konservatif: tafsir
        // /96 atas 64:ff9b:1::7f00:1 adalah 127.0.0.1 (tafsir /48-nya
        // 0.0.0.0, sama berbahayanya — lihat Nat64PrefixTest).
        assertEquals(0x7f000001, ipv4Nat64Of("64:ff9b:1::7f00:1"))
        assertNull(ipv4Nat64Of("64:ff9c::7f00:1"))
    }

    @Test
    fun `blocked redirect host covers 6to4 loopback and metadata`() {
        // Issue #2241: IPv4 tertanam lewat 6to4 `2002::/16` (RFC 3056)
        // dulu lolos semua gerbang — hanya mapped, compatible, dan
        // NAT64 yang dikenali. Bentuk ringkas, penuh, berkurung, dan
        // ekor dotted wajib ditolak seperti mapped loopback.
        assertTrue(isBlockedRedirectHost("2002:7f00:1::"))
        assertTrue(isBlockedRedirectHost("[2002:7f00:1::]"))
        assertTrue(isBlockedRedirectHost("2002:7f00:0001:0:0:0:0:0"))
        assertTrue(isBlockedRedirectHost("[2002:7f00:0001:0:0:0:0:0]"))
        // Metadata / link-local / 0/8 tertanam lewat 6to4.
        assertTrue(isBlockedRedirectHost("2002:a9fe:a9fe::"))
        assertTrue(isBlockedRedirectHost("2002:6464:64c8::"))
        assertTrue(isBlockedRedirectHost("2002::"))
        // Ekor dotted: IPv4 6to4-nya (grup 1-2) tetap 0.0.0.0 —
        // diblokir sebagai 0/8, walau ekornya 127.0.0.1.
        assertTrue(isBlockedRedirectHost("2002::127.0.0.1"))
        // Redirect ke 6to4 loopback/metadata ditolak.
        assertNull(redirectTarget("https://example.com/a", "http://[2002:7f00:1::]/x"))
        assertNull(redirectTarget("https://example.com/a", "http://[2002:a9fe:a9fe::]/latest/meta-data/"))
        // Bukan loopback: 6to4 berisi IPv4 publik/LAN tetap lolos —
        // pemakaian 6to4 sah tak boleh rusak.
        assertFalse(isBlockedRedirectHost("2002:0808:0808::"))
        assertFalse(isBlockedRedirectHost("2002:c0a8:0101::"))
        // Helper murni: nilai IPv4 tertanam.
        assertEquals(0x7f000001, ipv4SixToFourOf("2002:7f00:1::"))
        assertEquals(0x7f000001, ipv4SixToFourOf("2002:7f00:0001:0:0:0:0:0"))
        assertEquals(
            (169 shl 24) or (254 shl 16) or (169 shl 8) or 254,
            ipv4SixToFourOf("2002:a9fe:a9fe::")
        )
        assertEquals(0x08080808, ipv4SixToFourOf("2002:0808:0808::"))
        assertNull(ipv4SixToFourOf("2001:db8::1"))
        assertNull(ipv4SixToFourOf("::ffff:7f00:1"))
        // Jalur resolve: hostname yang AAAA-nya 6to4 loopback/
        // metadata berbahaya; 6to4 publik aman. Alamat dirakit
        // 16-byte eksplisit (helper di bawah) agar tak bergantung
        // pada normalisasi getByName.
        assertTrue(isDangerousResolvedAddress(sixToFourAddress(127, 0, 0, 1)))
        assertTrue(isDangerousResolvedAddress(sixToFourAddress(169, 254, 169, 254)))
        assertTrue(isDangerousResolvedAddress(sixToFourAddress(100, 100, 100, 200)))
        assertTrue(isDangerousResolvedAddress(sixToFourAddress(0, 1, 2, 3)))
        assertFalse(isDangerousResolvedAddress(sixToFourAddress(8, 8, 8, 8)))
        assertFalse(isDangerousResolvedAddress(sixToFourAddress(192, 168, 1, 1)))
        // Helper murni: IPv4 tertanam dari byte alamat.
        assertEquals(
            0x7f000001,
            embeddedIpv4OfAddressBytes(
                byteArrayOf(
                    0x20.toByte(), 0x02.toByte(), 127, 0, 0, 1,
                    0, 0, 0, 0, 0, 0, 0, 0, 0, 0
                )
            )
        )
        assertNull(
            embeddedIpv4OfAddressBytes(
                byteArrayOf(
                    0x20.toByte(), 0x01, 0x0d, 0xb8.toByte(), 0, 0, 0, 0,
                    0, 0, 0, 0, 0, 0, 0, 1
                )
            )
        )
    }

    @Test
    fun `blocked redirect host stays fail-open when dns fails - enforcement is at connect time`() {
        // #1638: guard admission/penawaran SENGAJA tetap fail-open saat
        // DNS gagal — fixture repo memakai host `.example` yang memang
        // tak ter-resolve (tes isExtractRedirectAllowed memakai
        // cdn.example.com), dan penawaran sah tak boleh tertahan saat
        // DNS tersendat. Penegakan fail-closed-nya ada di titik konek
        // engine (hostResolvesToLoopbackNow, diuji di bawah): di sana
        // DNS gagal memang berarti konek gagal juga.
        // Nama 263 karakter tak pernah ter-resolve di resolver mana pun
        // (batas 253 DNS): vonis fail-open-nya deterministik, bukan
        // bergantung pada perilaku resolver (`.invalid` pun gagal di
        // resolver standar, tetapi wildcard bisa menjawabnya).
        val unresolvable = ("a".repeat(63) + ".").repeat(4) + "invalid"
        assertFalse(isBlockedRedirectHost(unresolvable))
        assertFalse(isBlockedRedirectHost("tidak-ada.invalid"))
        assertFalse(isBlockedRedirectHost("sub.tidak-ada.invalid"))
        // Jalur sukses tak berubah: hostname sah tetap lolos.
        assertFalse(isBlockedRedirectHost("example.com"))
    }

    @Test
    fun `hostResolvesToLoopbackNow - vonis segar sebelum konek`() {
        // #1638: literal dilewati (tak ada TOCTOU DNS — literal tak bisa
        // berubah antara cek dan konek); hostname tak valid tak memicu
        // DNS; localhost selalu loopback; DNS gagal = diblokir
        // (fail-closed — di titik konek ini tak ada unduhan sah yang
        // dikorbankan, konek pun akan gagal UnknownHost).
        assertFalse(hostResolvesToLoopbackNow("127.0.0.1"))
        assertFalse(hostResolvesToLoopbackNow("::1"))
        assertFalse(hostResolvesToLoopbackNow("192.168.1.10"))
        assertFalse(hostResolvesToLoopbackNow(""))
        assertFalse(hostResolvesToLoopbackNow("bukan host!!"))
        assertTrue(hostResolvesToLoopbackNow("localhost"))
        // Nama 263 karakter = gagal resolve deterministik di semua
        // resolver (kasus `.invalid` yang setara di resolver standar).
        val unresolvable = ("a".repeat(63) + ".").repeat(4) + "invalid"
        assertTrue(hostResolvesToLoopbackNow(unresolvable))
    }

    @Test
    fun `loopbackVerdict - dns gagal dibedakan dari loopback (issue 2201)`() {
        // Boolean hostResolvesToLoopbackNow menelan penyebabnya,
        // sehingga gerbang per-hop engine melempar satu pesan gabungan
        // yang tak bisa diklasifikasi benar (DNS mati divonis FAILED
        // terminal). Verdict kini memisah: literal dilewati (OK),
        // localhost loopback, nama tak-ter-resolve = DNS_FAILED.
        assertEquals(LoopbackVerdict.OK, loopbackVerdict("127.0.0.1"))
        assertEquals(LoopbackVerdict.OK, loopbackVerdict("192.168.1.10"))
        assertEquals(LoopbackVerdict.OK, loopbackVerdict(""))
        assertEquals(LoopbackVerdict.LOOPBACK, loopbackVerdict("localhost"))
        // Nama 263 karakter = gagal resolve deterministik di semua
        // resolver (pola yang sama dengan tes hostResolvesToLoopbackNow).
        val unresolvable = ("a".repeat(63) + ".").repeat(4) + "invalid"
        assertEquals(LoopbackVerdict.DNS_FAILED, loopbackVerdict(unresolvable))
    }

    @Test
    fun `resolvePinnedAddresses menolak loopback dan dns gagal, melewati literal`() {
        // Issue #2001: pinning berangkat dari resolve+vonis tunggal —
        // localhost selalu loopback (via /etc/hosts, tanpa jaringan),
        // DNS gagal fail-closed, literal dilewati tanpa resolve.
        assertNull(resolvePinnedAddresses("127.0.0.1"))
        assertNull(resolvePinnedAddresses("::1"))
        assertNull(resolvePinnedAddresses("192.168.1.10"))
        assertNull(resolvePinnedAddresses(""))
        assertNull(resolvePinnedAddresses("bukan host!!"))
        try {
            resolvePinnedAddresses("localhost")
            fail("localhost harus ditolak: me-resolve ke loopback")
        } catch (e: IOException) {
            // diharapkan
        }
        // Nama 263 karakter = gagal resolve deterministik di semua
        // resolver (pola yang sama dengan tes hostResolvesToLoopbackNow).
        val unresolvable = ("a".repeat(63) + ".").repeat(4) + "invalid"
        try {
            resolvePinnedAddresses(unresolvable)
            fail("DNS gagal harus ditolak fail-closed")
        } catch (e: IOException) {
            // diharapkan
        }
    }

    @Test
    fun `rewriteUrlHost mengganti host dengan literal pin dan mempertahankan sisanya`() {
        // Issue #2001: penulisan ulang murni (tanpa DNS) — alamatnya
        // sudah hasil resolve+vonis pemanggil; diuji dengan alamat
        // rakitan byte mentah agar tak butuh jaringan.
        val ipv4 = java.net.InetAddress.getByAddress(byteArrayOf(93, 184.toByte(), 216.toByte(), 34))
        assertEquals(
            "http://93.184.216.34:8080/a/b?x=1",
            rewriteUrlHost(URL("http://example.com:8080/a/b?x=1"), ipv4)
        )
        assertEquals(
            "https://93.184.216.34",
            rewriteUrlHost(URL("https://example.com"), ipv4)
        )
        assertEquals(
            "http://user:pass@93.184.216.34/a",
            rewriteUrlHost(URL("http://user:pass@example.com/a"), ipv4)
        )
        assertEquals(
            "http://93.184.216.34/a#frag",
            rewriteUrlHost(URL("http://example.com/a#frag"), ipv4)
        )
        // IPv6 dibungkus [] — alamat dirakit lewat Inet6Address agar
        // tak dinormalisasi getByAddress (pelajaran #1962).
        val ipv6 = java.net.Inet6Address.getByAddress(
            null,
            byteArrayOf(
                0x20, 0x01, 0x0d, 0xb8.toByte(), 0, 0, 0, 0,
                0, 0, 0, 0, 0, 0, 0, 1
            ),
            0
        )
        // getByAddress(null, bytes, 0) tetap menandai scope: scope_id
        // 0 >= 0 membuat scope_id_set=true, jadi getHostAddress()
        // mengembalikan bentuk penuh tanpa kompresi + akhiran "%0"
        // (2001:db8:0:0:0:0:0:1%0); rewriteUrlHost mengenkode "%"
        // menjadi "%25" (RFC 6874). Konstruksi ber-scope ini sengaja
        // dipertahankan — sekaligus mengunci jalur enkode zone-id
        // produksi, bukan kebetulan.
        assertEquals(
            "http://[2001:db8:0:0:0:0:0:1%250]/x",
            rewriteUrlHost(URL("http://example.com/x"), ipv6)
        )
    }

    @Test
    fun `pinnedHostHeader menyertakan port non-bawaan saja`() {
        // Issue #2001: Host header memakai hostname asal, bukan literal
        // pin — pola yang sama dengan originRefererOf (#1488).
        assertEquals("example.com", pinnedHostHeader(URL("http://example.com/file")))
        assertEquals("example.com", pinnedHostHeader(URL("http://example.com:80/file")))
        assertEquals("example.com:8080", pinnedHostHeader(URL("http://example.com:8080/file")))
        assertEquals("example.com", pinnedHostHeader(URL("https://example.com/x")))
        assertEquals("example.com", pinnedHostHeader(URL("https://example.com:443/x")))
        assertEquals("example.com:8443", pinnedHostHeader(URL("https://example.com:8443/x")))
    }

    @Test
    fun `pinnedTarget melewati host literal dan menolak loopback`() {
        // Issue #2001: literal tak perlu pinning; hostname loopback
        // ditolak di resolve-nya (tanpa jaringan — localhost via
        // /etc/hosts).
        assertNull(pinnedTarget(URL("http://127.0.0.1:8080/x")))
        assertNull(pinnedTarget(URL("http://192.168.1.10/file.bin")))
        try {
            pinnedTarget(URL("http://localhost:8080/x"))
            fail("localhost harus ditolak sebelum konek")
        } catch (e: IOException) {
            // diharapkan
        }
    }

    @Test
    fun `pinnedTarget memakai alamat terusan tanpa resolve ulang (issue 2236)`() {
        // Alamat terusan sudah hasil resolve+vonis pemanggil: pinnedTarget
        // wajib memakainya apa adanya. Alamat TEST-NET 203.0.113.7 tak
        // pernah jadi jawaban DNS example.com — bila kode me-resolve
        // ulang, target memakai IP asli example.com dan tes ini gagal;
        // tanpa jaringan pun resolve ulang melempar, bukan lolos.
        val terusan = listOf(
            java.net.InetAddress.getByAddress(
                byteArrayOf(203.toByte(), 0.toByte(), 113.toByte(), 7.toByte())
            )
        )
        val target = pinnedTarget(URL("http://example.com:8080/x"), terusan)
        assertEquals("http://203.0.113.7:8080/x", target?.url)
        assertEquals("example.com", target?.originalHost)
        assertEquals("example.com:8080", target?.hostHeader)
        // Alamat terusan kosong = DNS tanpa jawaban: tolak fail-closed,
        // bukan crash NoSuchElementException di first().
        try {
            pinnedTarget(URL("http://example.com/x"), emptyList())
            fail("daftar alamat terusan kosong harus ditolak")
        } catch (e: IOException) {
            // diharapkan
        }
    }

    @Test
    fun `alamat ter-pin dicoba berurutan tanpa duplikat dan tercap (issue 2446)`() {
        fun addr(last: Int) = java.net.InetAddress.getByAddress(
            byteArrayOf(203.toByte(), 0.toByte(), 113.toByte(), last.toByte())
        )
        val attempts = pinnedAddressAttempts(
            listOf(addr(1), addr(2), addr(1), addr(3), addr(4), addr(5))
        )
        assertEquals(
            listOf("203.0.113.1", "203.0.113.2", "203.0.113.3", "203.0.113.4"),
            attempts.map { it.hostAddress }
        )
        assertEquals(emptyList<java.net.InetAddress>(), pinnedAddressAttempts(emptyList()))
        assertEquals(
            listOf("203.0.113.9"),
            pinnedAddressAttempts(listOf(addr(9))).map { it.hostAddress }
        )
    }

    @Test
    fun `hanya kegagalan konek yang jatuh ke alamat berikutnya (issue 2446)`() {
        // TCP belum terbentuk: request dipastikan belum terkirim.
        assertTrue(isPinnedConnectFailure(java.net.ConnectException("failed to connect")))
        assertTrue(isPinnedConnectFailure(java.net.NoRouteToHostException("no route")))
        assertTrue(isPinnedConnectFailure(java.net.UnknownHostException("host")))
        assertTrue(
            isPinnedConnectFailure(
                java.net.SocketTimeoutException(
                    "failed to connect to example.com/203.0.113.1 (port 443) after 15000ms"
                )
            )
        )
        // Sesudah request terkirim / vonis lain: tak boleh diulang.
        assertFalse(isPinnedConnectFailure(java.net.SocketTimeoutException("Read timed out")))
        assertFalse(isPinnedConnectFailure(IOException("HTTP 403")))
        assertFalse(
            isPinnedConnectFailure(
                javax.net.ssl.SSLHandshakeException("handshake failed")
            )
        )
    }

    @Test
    fun `loopbackVerdictWithAddresses membawa alamat yang sudah divonis (issue 2236)`() {
        // Literal dilewati tanpa resolve: vonis OK + alamat null.
        val literal = loopbackVerdictWithAddresses("127.0.0.1")
        assertEquals(LoopbackVerdict.OK, literal.verdict)
        assertNull(literal.addresses)
        // Loopback hostname: vonis LOOPBACK + alamat null (tak ada
        // alamat yang boleh diteruskan ke konek).
        val loopback = loopbackVerdictWithAddresses("localhost")
        assertEquals(LoopbackVerdict.LOOPBACK, loopback.verdict)
        assertNull(loopback.addresses)
        // Nama tak-ter-resolve: vonis DNS_FAILED + alamat null.
        val unresolvable = ("a".repeat(63) + ".").repeat(4) + "invalid"
        val dnsGagal = loopbackVerdictWithAddresses(unresolvable)
        assertEquals(LoopbackVerdict.DNS_FAILED, dnsGagal.verdict)
        assertNull(dnsGagal.addresses)
        // Delegasi lama tetap sejalan dengan varian baru.
        assertEquals(LoopbackVerdict.OK, loopbackVerdict("127.0.0.1"))
        assertEquals(LoopbackVerdict.LOOPBACK, loopbackVerdict("localhost"))
    }

    @Test
    fun `wiring 2236 - hop engine dan openTlsConn meneruskan alamat hasil vonis`() {
        // Perilaku pinnedTarget di atas membuktikan alamat terusan
        // dipakai tanpa resolve — tetapi hop engine dan openTlsConn
        // ekstraktor harus benar-benar MENERUSKANNYA (bukan memvonis
        // lalu membuang hasilnya seperti sebelum #2236). Dua situs
        // konek itu butuh jaringan sehingga tak bisa dieksekusi di
        // unit test JVM — yang dijaga adalah posisi dan bentuk
        // pemakaiannya di sumber, mengikuti preseden
        // PartialRenameNoFollowTest. String yang dicek adalah bentuk
        // kode (dengan argumen), bukan sebutan di komentar.
        val engine = source(
            "src/main/java/com/tasirin/httpdownloadmanager/download/DownloadEngine.kt"
        )
        assertTrue(engine.contains("openConn(current, addr)"))
        assertTrue(engine.contains("loopbackVerdictWithAddresses(urlHostOf(current))"))
        val extractor = source(
            "src/main/java/com/tasirin/httpdownloadmanager/util/SocialMediaExtractor.kt"
        )
        assertTrue(extractor.contains("pinnedAddrs = tlsAddrs"))
        assertTrue(extractor.contains("loopbackVerdictWithAddresses(host)"))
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
    fun `dangerous resolved address covers ipv4 link-local`() {
        // Issue #1923: hostname yang me-resolve ke 169.254.169.254 lolos
        // kedua gerbang SSRF karena predikatnya hanya loopback/
        // unspecified. Predikat murni diuji langsung dengan alamat hasil
        // parse lokal (tanpa DNS): kedua gerbang hanya memanggil
        // predikat ini atas hasil getAllByName.
        assertTrue(isDangerousResolvedAddress(java.net.InetAddress.getByName("169.254.169.254")))
        assertTrue(isDangerousResolvedAddress(java.net.InetAddress.getByName("169.254.0.1")))
        assertTrue(isDangerousResolvedAddress(java.net.InetAddress.getByName("169.254.255.255")))
        assertTrue(isDangerousResolvedAddress(java.net.InetAddress.getByName("127.0.0.1")))
        assertTrue(isDangerousResolvedAddress(java.net.InetAddress.getByName("0.0.0.0")))
        // Link-local IPv6 SENGAJA lolos seperti LAN IPv4 (konsisten
        // dengan gerbang literal: [fe80::1] diizinkan).
        assertFalse(isDangerousResolvedAddress(java.net.InetAddress.getByName("fe80::1")))
        // LAN privat + publik tetap lolos (unduhan NAS sah).
        assertFalse(isDangerousResolvedAddress(java.net.InetAddress.getByName("192.168.1.10")))
        assertFalse(isDangerousResolvedAddress(java.net.InetAddress.getByName("10.0.0.5")))
        assertFalse(isDangerousResolvedAddress(java.net.InetAddress.getByName("8.8.8.8")))
    }

    // Alamat IPv6 16-byte ASLI untuk tes jalur mapped/compatible
    // (issue #1962): InetAddress.getByName("::ffff:127.0.0.1") di
    // JVM/Android DINORMALISASI menjadi Inet4Address 4-byte
    // [127,0,0,1], bukan 16-byte — jadi ia tak pernah menguji jalur
    // 16-byte di isDangerousResolvedAddress/embeddedIpv4OfAddressBytes
    // (cabang 4-byte yang menguji, bukan cabang mapped). Koreksi
    // premis lama: InetAddress.getByAddress(byte[]) JUGA
    // menormalisasi mapped → Inet4Address (cek isIPv4MappedAddress
    // di dalamnya), jadi helper mapped memakai
    // Inet6Address.getByAddress(null, byteArray, 0) yang membangun
    // Inet6Address asli tanpa normalisasi. Compatible TIDAK
    // dinormalisasi getByAddress, jadi helper itu tetap memakai
    // factory lama. Bentuk byte: mapped = 10 byte nol + FF FF +
    // 4 byte IPv4, compatible = 12 byte nol + 4 byte IPv4.
    private fun mappedAddress(a: Int, b: Int, c: Int, d: Int): java.net.InetAddress =
        java.net.Inet6Address.getByAddress(
            null,
            byteArrayOf(
                0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
                0xFF.toByte(), 0xFF.toByte(),
                a.toByte(), b.toByte(), c.toByte(), d.toByte()
            ),
            0
        )

    private fun compatibleAddress(a: Int, b: Int, c: Int, d: Int): java.net.InetAddress =
        java.net.InetAddress.getByAddress(
            byteArrayOf(
                0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
                a.toByte(), b.toByte(), c.toByte(), d.toByte()
            )
        )

    // Alamat NAT64 well-known 16-byte ASLI (issue #2040): 00 64 ff 9b
    // + 8 byte nol + 4 byte IPv4. Dibangun lewat Inet6Address
    // .getByAddress seperti mappedAddress agar tak bergantung pada
    // normalisasi getByName (NAT64 sendiri tak dinormalisasi seperti
    // mapped, tetapi helper byte mentah membuat premisnya eksplisit).
    private fun nat64Address(a: Int, b: Int, c: Int, d: Int): java.net.InetAddress =
        java.net.Inet6Address.getByAddress(
            null,
            byteArrayOf(
                0, 0x64.toByte(), 0xFF.toByte(), 0x9B.toByte(),
                0, 0, 0, 0, 0, 0, 0, 0,
                a.toByte(), b.toByte(), c.toByte(), d.toByte()
            ),
            0
        )

    // Alamat 6to4 16-byte ASLI (issue #2241): 20 02 + 4 byte IPv4 +
    // 10 byte nol. Dibangun lewat Inet6Address.getByAddress seperti
    // mappedAddress agar tak bergantung pada normalisasi getByName.
    private fun sixToFourAddress(a: Int, b: Int, c: Int, d: Int): java.net.InetAddress =
        java.net.Inet6Address.getByAddress(
            null,
            byteArrayOf(
                0x20.toByte(), 0x02.toByte(), a.toByte(), b.toByte(),
                c.toByte(), d.toByte(),
                0, 0, 0, 0, 0, 0, 0, 0, 0, 0
            ),
            0
        )

    @Test
    fun `dangerous resolved address covers ipv4-mapped and zero slash 8`() {
        // Issue #1962: hostname yang AAAA-nya ::ffff:127.0.0.1 atau
        // A-nya 0.1.2.3 lolos kedua gerbang SSRF karena predikatnya
        // hanya memeriksa isLoopbackAddress/isAnyLocalAddress +
        // 169.254. Predikat murni diuji langsung dengan alamat hasil
        // parse lokal (tanpa DNS).
        // IPv4-mapped berbahaya: loopback, 0/8, metadata/link-local.
        // Alamat dirakit 16-byte eksplisit (helper di atas) — getByName
        // atas bentuk "::ffff:..." menormalisasi ke Inet4Address dan
        // tak pernah menyentuh jalur mapped 16-byte.
        assertTrue(isDangerousResolvedAddress(mappedAddress(127, 0, 0, 1)))
        assertTrue(isDangerousResolvedAddress(mappedAddress(0, 1, 2, 3)))
        assertTrue(isDangerousResolvedAddress(mappedAddress(0, 0, 0, 0)))
        assertTrue(isDangerousResolvedAddress(mappedAddress(169, 254, 169, 254)))
        // ::ffff:7f00:1 = byte yang sama dengan ::ffff:127.0.0.1.
        assertTrue(isDangerousResolvedAddress(mappedAddress(127, 0, 0, 1)))
        // IPv4-compatible berbahaya (::a.b.c.d).
        assertTrue(isDangerousResolvedAddress(compatibleAddress(127, 0, 0, 1)))
        assertTrue(isDangerousResolvedAddress(compatibleAddress(0, 1, 2, 3)))
        // 0.0.0.0/8 hasil resolve A: this-host di kernel Linux.
        // (Cabang 4-byte asli — getByName memang mengembalikan 4 byte.)
        assertTrue(isDangerousResolvedAddress(java.net.InetAddress.getByName("0.1.2.3")))
        assertTrue(isDangerousResolvedAddress(java.net.InetAddress.getByName("0.255.255.255")))
        // Bukan berbahaya: mapped/compatible publik dan LAN tetap lolos
        // (konsisten dengan gerbang literal: ::ffff:192.168.1.1 lolos).
        assertFalse(isDangerousResolvedAddress(mappedAddress(8, 8, 8, 8)))
        assertFalse(isDangerousResolvedAddress(mappedAddress(192, 168, 1, 1)))
        assertFalse(isDangerousResolvedAddress(compatibleAddress(8, 8, 8, 8)))
        assertFalse(isDangerousResolvedAddress(java.net.InetAddress.getByName("2001:db8::1")))
        // Helper murni: IPv4 tertanam dari byte alamat. Diuji langsung
        // dengan array byte mentah 16-byte — helper ini murni fungsi
        // atas ByteArray, jadi array mentah kebal normalisasi
        // InetAddress (mappedAddress(...).address dulu 4-byte karena
        // getByAddress menormalisasi mapped → Inet4Address).
        assertEquals(
            0x7f000001,
            embeddedIpv4OfAddressBytes(
                byteArrayOf(
                    0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
                    0xFF.toByte(), 0xFF.toByte(), 127, 0, 0, 1
                )
            )
        )
        assertEquals(
            0x00010203,
            embeddedIpv4OfAddressBytes(
                byteArrayOf(
                    0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
                    0xFF.toByte(), 0xFF.toByte(), 0, 1, 2, 3
                )
            )
        )
        assertEquals(
            0x7f000001,
            embeddedIpv4OfAddressBytes(
                byteArrayOf(
                    0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
                    127, 0, 0, 1
                )
            )
        )
        assertNull(
            embeddedIpv4OfAddressBytes(java.net.InetAddress.getByName("2001:db8::1").address)
        )
        assertNull(
            embeddedIpv4OfAddressBytes(java.net.InetAddress.getByName("fe80::1").address)
        )
        assertNull(
            embeddedIpv4OfAddressBytes(java.net.InetAddress.getByName("8.8.8.8").address)
        )
    }

    @Test
    fun `dangerous resolved address covers nat64 embedded ipv4`() {
        // Issue #2040: hostname yang AAAA-nya 64:ff9b::127.0.0.1 lolos
        // karena embeddedIpv4OfAddressBytes hanya kenal mapped/
        // compatible. NAT64 berbahaya: loopback, 0/8, metadata/
        // link-local — dirakit 16-byte eksplisit (helper nat64Address).
        assertTrue(isDangerousResolvedAddress(nat64Address(127, 0, 0, 1)))
        assertTrue(isDangerousResolvedAddress(nat64Address(0, 1, 2, 3)))
        assertTrue(isDangerousResolvedAddress(nat64Address(0, 0, 0, 0)))
        assertTrue(isDangerousResolvedAddress(nat64Address(169, 254, 169, 254)))
        // Bukan berbahaya: NAT64 berisi IPv4 publik/LAN tetap lolos
        // (konsisten dengan gerbang literal di atas).
        assertFalse(isDangerousResolvedAddress(nat64Address(8, 8, 8, 8)))
        assertFalse(isDangerousResolvedAddress(nat64Address(192, 168, 1, 1)))
        // Jalur parse nyata: getByName atas literal NAT64 TIDAK
        // dinormalisasi menjadi Inet4Address (bukan mapped) — 16 byte
        // dan langsung divonis berbahaya.
        val parsed = java.net.InetAddress.getByName("64:ff9b::127.0.0.1")
        assertEquals(16, parsed.address.size)
        assertTrue(isDangerousResolvedAddress(parsed))
        assertFalse(isDangerousResolvedAddress(java.net.InetAddress.getByName("64:ff9b::8.8.8.8")))
        // Helper murni: IPv4 tertanam dari byte alamat mentah.
        assertEquals(
            0x7f000001,
            embeddedIpv4OfAddressBytes(
                byteArrayOf(
                    0, 0x64.toByte(), 0xFF.toByte(), 0x9B.toByte(),
                    0, 0, 0, 0, 0, 0, 0, 0,
                    127, 0, 0, 1
                )
            )
        )
        assertEquals(
            0x00010203,
            embeddedIpv4OfAddressBytes(
                byteArrayOf(
                    0, 0x64.toByte(), 0xFF.toByte(), 0x9B.toByte(),
                    0, 0, 0, 0, 0, 0, 0, 0,
                    0, 1, 2, 3
                )
            )
        )
        // Prefiks local-use 64:ff9b:1::/48: byte ke-5 bukan nol — bukan
        // /96, jadi dulu sengaja null (residu #2040); sejak #2064 ia
        // divonis konservatif — tafsir /96-nya 127.0.0.1 (lihat
        // Nat64PrefixTest untuk tafsir belahan /48-nya).
        assertEquals(
            0x7f000001,
            embeddedIpv4OfAddressBytes(
                byteArrayOf(
                    0, 0x64.toByte(), 0xFF.toByte(), 0x9B.toByte(),
                    0, 1, 0, 0, 0, 0, 0, 0,
                    127, 0, 0, 1
                )
            )
        )
    }

    @Test
    fun `ip literal helper membedakan nama vs literal`() {
        assertTrue(isIpLiteral("127.0.0.1"))
        assertTrue(isIpLiteral("127.1"))
        assertTrue(isIpLiteral("0x7f.0.0.1"))
        assertTrue(isIpLiteral("2130706433"))
        assertTrue(isIpLiteral("::1"))
        assertTrue(isIpLiteral("192.168.1.10"))
        assertTrue(!isIpLiteral("example.com"))
        assertTrue(!isIpLiteral("localhost"))
        assertTrue(!isIpLiteral(""))
    }

    @Test
    fun `hostname guard menerima garis bawah dan menolak sampah`() {
        // Issue #1925: garis bawah sebelumnya membuat pra-filter gagal
        // sehingga hostname tak pernah di-resolve di kedua gerbang.
        assertTrue(HOSTNAME_RE.matches("example.com"))
        assertTrue(HOSTNAME_RE.matches("cdn-01.example.co.id"))
        assertTrue(HOSTNAME_RE.matches("a_b.com"))
        assertTrue(HOSTNAME_RE.matches("x_y.attacker.test"))
        assertTrue(HOSTNAME_RE.matches("_dmarc.example.com"))
        assertTrue(!HOSTNAME_RE.matches(""))
        assertTrue(!HOSTNAME_RE.matches("exa mple.com"))
        assertTrue(!HOSTNAME_RE.matches("bukan host!!"))
    }

    @Test
    fun `toAsciiHostname menormalisasi idn dan mempertahankan garis bawah`() {
        // Issue #1925: label non-ASCII jadi punycode agar lolos
        // HOSTNAME_RE + ter-resolve; label ASCII (termasuk garis
        // bawah) dipertahankan apa adanya.
        assertEquals("xn--mnchen-3ya.de", toAsciiHostname("münchen.de"))
        assertEquals("example.com", toAsciiHostname("example.com"))
        assertEquals("a_b.com", toAsciiHostname("a_b.com"))
        assertEquals("xn--mnchen-3ya.de", toAsciiHostname("xn--mnchen-3ya.de"))
        assertNull(toAsciiHostname("a..b"))
        assertNull(toAsciiHostname("a".repeat(64) + ".com"))
        assertNull(toAsciiHostname(""))
    }

    @Test
    fun `underscore dan idn hostname tidak lagi dilewati pra-filter kedua gerbang`() {
        // Issue #1925: nama 263+ karakter tak pernah ter-resolve di
        // resolver mana pun (batas 253 DNS) — vonisnya deterministik,
        // bukan bergantung pada perilaku resolver (`.invalid` pun
        // bisa dijawab wildcard). Label 63 karakter berisi garis
        // bawah: dulu HOSTNAME_RE gagal sehingga kedua gerbang
        // mengembalikan "tidak diblokir" tanpa resolve; kini nama itu
        // masuk jalur resolve — admission tetap fail-open saat DNS
        // gagal (#1638), tetapi titik konek fail-closed seperti
        // hostname valid yang tak ter-resolve.
        val underscoreUnresolvable = ("a_".repeat(31) + "a" + ".").repeat(4) + "invalid"
        assertFalse(isBlockedRedirectHost(underscoreUnresolvable))
        assertTrue(hostResolvesToLoopbackNow(underscoreUnresolvable))
        // Label non-ASCII ikut ternormalisasi lalu masuk jalur resolve
        // yang sama (bukan dilewati pra-filter): total >253 karakter
        // sehingga gagal resolve deterministik -> fail-closed di titik
        // konek, fail-open di admission.
        val idnUnresolvable = ("a".repeat(63) + ".").repeat(4) + "münchen.invalid"
        assertFalse(isBlockedRedirectHost(idnUnresolvable))
        assertTrue(hostResolvesToLoopbackNow(idnUnresolvable))
        // Hostname garis bawah biasa tetap lolos di admission bila tak
        // ter-resolve (fail-open #1638 — penegakannya di titik konek).
        assertFalse(isBlockedRedirectHost("a_b.tidak-ada.invalid"))
    }

    @Test
    fun `hostname malformed yang masih teruskan-resolver tidak lagi dilewati tanpa resolve`() {
        // Issue #1963: hostname yang gagal toAsciiHostname (label
        // kosong / >63 karakter) atau HOSTNAME_RE (label berawalan /
        // berakhiran `-`) dulu dilewati TANPA resolve di kedua gerbang
        // — padahal HttpURLConnection tetap mencoba me-resolve-nya,
        // dan resolver menjawab nama semacam itu (probe: label
        // berakhiran `-` ter-resolve di resolver glibc). Kini nama
        // yang hanya berisi karakter teruskan-resolver masuk jalur
        // resolve: admission tetap fail-open saat DNS gagal (#1638),
        // titik konek fail-closed seperti hostname valid yang tak
        // ter-resolve. Nama 263+ karakter dipakai agar gagal resolve
        // deterministik di semua resolver (batas 253 DNS) — pola yang
        // sama dengan tes #1638/#1925 di atas.
        val leadingHyphen = ("-x" + "a".repeat(61) + ".").repeat(4) + "invalid"
        val trailingHyphen = ("a".repeat(62) + "-.").repeat(4) + "invalid"
        val emptyLabel = ("a".repeat(63) + "..").repeat(4) + "invalid"
        val longLabel = ("a".repeat(64) + ".").repeat(4) + "invalid"
        for (host in listOf(leadingHyphen, trailingHyphen, emptyLabel, longLabel)) {
            assertFalse(isBlockedRedirectHost(host))
            assertTrue(hostResolvesToLoopbackNow(host))
        }
        // Sampah berkarakter lain tetap dilewati tanpa resolve (tes
        // lama di atas mengunci `bukan host!!`): resolver menolaknya
        // sebelum menyentuh jaringan, jadi koneksi gagal sendiri.
        assertFalse(hostResolvesToLoopbackNow("bukan host!!"))
        assertFalse(hostResolvesToLoopbackNow("exa mple.com"))
        // Helper bentuk-teruskan-resolver, murni:
        assertTrue(isDnsTransmittableHostname("-x.evil.test"))
        assertTrue(isDnsTransmittableHostname("x-.evil.test"))
        assertTrue(isDnsTransmittableHostname("a..b.com"))
        assertTrue(isDnsTransmittableHostname("a".repeat(64) + ".com"))
        assertTrue(!isDnsTransmittableHostname("bukan host!!"))
        assertTrue(!isDnsTransmittableHostname("exa mple.com"))
        assertTrue(!isDnsTransmittableHostname(""))
    }

    @Test
    fun `blocked literal host - gerbang admission addDownload tanpa DNS`() {
        // Issue #1862: addDownload kini memakai isBlockedLiteralHost —
        // separuh literal isBlockedRedirectHost, tanpa resolve DNS
        // (aman dari thread UI). Semua skenario issue harus tertolak:
        // loopback, metadata, bentuk numerik, [::1].
        for (blocked in listOf(
            "127.0.0.1",
            "127.1",
            "127.0.1",
            "0x7f.1",
            "2130706433",
            "0",
            "0.0.0.0",
            "0x0.0.0.0",
            "169.254.169.254",
            "localhost",
            "[::1]",
            "::1",
            "0:0:0:0:0:0:0:1",
            "::ffff:127.0.0.1",
            "metadata.google.internal",
            ""
        )) {
            assertTrue(blocked, isBlockedLiteralHost(blocked))
        }
        // LAN privat + internet tetap lolos (unduhan NAS sah).
        for (allowed in listOf(
            "192.168.1.10",
            "10.0.0.5",
            "8.8.8.8",
            "example.com",
            "[fe80::1]"
        )) {
            assertFalse(allowed, isBlockedLiteralHost(allowed))
        }
        // Separuh literal ini sama persis dengan vonis
        // isBlockedRedirectHost atas literal yang sama (refactor
        // pemisahan tak boleh mengubah satu pun vonis literal).
        for (host in listOf(
            "127.0.0.1",
            "127.1",
            "2130706433",
            "0",
            "169.254.169.254",
            "[::1]",
            "::ffff:7f00:1",
            "192.168.1.10",
            "10.0.0.1",
            "0.0.0.1"
        )) {
            assertEquals(host, isBlockedRedirectHost(host), isBlockedLiteralHost(host))
        }
    }

    @Test
    fun `same origin ignores default ports but rejects cross origin`() {
        assertTrue(isSameOrigin("https://example.com/a", "https://EXAMPLE.com/b"))
        assertTrue(isSameOrigin("http://example.com/a", "http://example.com:80/b"))
        assertFalse(isSameOrigin("https://example.com/a", "http://example.com/a"))
        assertFalse(isSameOrigin("https://example.com/a", "https://cdn.example.com/a"))
    }

    @Test
    fun `redirectDropsEnginePostPayload - 307-308 lintas-host atau downgrade buang payload, host sama tetap POST`() {
        // Issue #2029: pola yang sama dengan redirectDropsPostPayload
        // ekstraktor (issue #1901).
        assertTrue(redirectDropsEnginePostPayload(301, false))
        assertTrue(redirectDropsEnginePostPayload(302, true))
        assertTrue(redirectDropsEnginePostPayload(303, false))
        assertTrue(redirectDropsEnginePostPayload(307, true))
        assertTrue(redirectDropsEnginePostPayload(308, true))
        assertTrue(redirectDropsEnginePostPayload(307, false, schemeDowngrade = true))
        assertTrue(redirectDropsEnginePostPayload(308, false, schemeDowngrade = true))
        assertFalse(redirectDropsEnginePostPayload(307, false))
        assertFalse(redirectDropsEnginePostPayload(308, false))
        assertFalse(redirectDropsEnginePostPayload(200, true))
    }

    @Test
    fun `isSchemeDowngrade - hanya https ke http yang turun skema`() {
        // Issue #2029.
        assertTrue(isSchemeDowngrade("https://example.com/a", "http://example.com/b"))
        assertFalse(isSchemeDowngrade("http://example.com/a", "https://example.com/b"))
        assertFalse(isSchemeDowngrade("https://example.com/a", "https://example.com/b"))
        assertFalse(isSchemeDowngrade("http://example.com/a", "http://example.com/b"))
        assertFalse(isSchemeDowngrade("bukan-url", "http://example.com/b"))
    }

    @Test
    fun `hostResolvesToLoopbackNow - localhost diblokir, literal dan kosong dilewati`() {
        // Issue #1870: gerbang titik-konek yang kini dipakai openTlsConn
        // ekstraktor. localhost me-resolve ke loopback lewat /etc/hosts
        // (tanpa jaringan); literal IP dilewati fungsi itu sendiri
        // (urusannya admission) dan host kosong tidak diblokir.
        assertTrue(hostResolvesToLoopbackNow("localhost"))
        assertFalse(hostResolvesToLoopbackNow("127.0.0.1"))
        assertFalse(hostResolvesToLoopbackNow(""))
    }
}
