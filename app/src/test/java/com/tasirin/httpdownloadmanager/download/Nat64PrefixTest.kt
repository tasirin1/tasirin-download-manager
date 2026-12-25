package com.tasirin.httpdownloadmanager.download

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean

class Nat64PrefixTest {

    // Prefiks operator contoh (bukan well-known): 12 byte pertama
    // dipakai sebagai awalan untuk semua panjang /32-/96.
    private val prefixOperator = byteArrayOf(
        0x20, 0x01, 0x0D, 0xB8.toByte(), 0xAB.toByte(), 0xCD.toByte(),
        0x12, 0x34, 0x56, 0x78, 0x9A.toByte(), 0xBC.toByte()
    )

    private val ipv4TerkenalA: Int = (192 shl 24) or 170 // 192.0.0.170
    private val ipv4TerkenalB: Int = (192 shl 24) or (2 shl 8) or 1 // 192.0.2.1
    private val ipv4Loopback: Int = (127 shl 24) or 1 // 127.0.0.1
    private val ipv4Publik: Int = (8 shl 24) or (8 shl 16) or (8 shl 8) or 8 // 8.8.8.8

    // Rakit alamat sintesis NAT64 (RFC 6052) secara independen dari
    // tabel when() produksi: bit IPv4 diletakkan satu per satu sesudah
    // prefiks, melompati u-octet (bit 64-71) bila prefiks belum
    // menutupnya (panjang <= 64). Aturan yang sama dibuktikan lewat
    // port Python 1:1 sebelum tes ini ditulis.
    private fun sintesisNat64(prefix: ByteArray, panjang: Int, v4: Int): ByteArray {
        val hasil = ByteArray(16)
        prefix.copyInto(hasil, 0, 0, panjang / 8)
        for (i in 0 until 32) {
            val bit = (v4 ushr (31 - i)) and 1
            var bitAlamat = panjang + i
            if (panjang <= 64 && bitAlamat >= 64) bitAlamat += 8
            val idx = bitAlamat / 8
            hasil[idx] = (hasil[idx].toInt() or (bit shl (7 - bitAlamat % 8))).toByte()
        }
        return hasil
    }

    private fun alamatV6(bytes: ByteArray): java.net.InetAddress =
        // Inet6Address.getByAddress + array byte mentah: kebal
        // normalisasi mapped seperti InetAddress.getByAddress
        // (pelajaran #1962) — byte yang divonis adalah byte ini.
        java.net.Inet6Address.getByAddress(null, bytes, 0)

    @Test
    fun `derivasi prefiks dari sintesis ipv4only arpa untuk semua panjang`() {
        // Issue #2064 (RFC 7050): dari dua AAAA sintesis
        // (192.0.0.170 + 192.0.2.1) prefiks + panjangnya harus
        // diturunkan tepat — satu-satunya panjang yang cocok.
        for (panjang in listOf(32, 40, 48, 56, 64, 96)) {
            val a = sintesisNat64(prefixOperator, panjang, ipv4TerkenalA)
            val b = sintesisNat64(prefixOperator, panjang, ipv4TerkenalB)
            val hasil = deriveNat64PrefixFromSynthesized(listOf(a, b))
            assertEquals(
                "panjang untuk prefiks operator /$panjang",
                panjang,
                hasil?.prefixLength
            )
            assertTrue(
                "byte prefiks untuk /$panjang",
                prefixOperator.copyOf(panjang / 8).contentEquals(hasil?.prefixBytes)
            )
        }
    }

    @Test
    fun `derivasi dari satu alamat sintesis saja tetap tepat`() {
        // Bila resolver hanya mengembalikan satu AAAA sintesis,
        // panjangnya tetap bisa diturunkan: nilai IPv4 terkenal itu
        // khas sehingga hanya panjang yang benar yang mengekstraknya.
        for (panjang in listOf(32, 40, 48, 56, 64, 96)) {
            val a = sintesisNat64(prefixOperator, panjang, ipv4TerkenalA)
            val hasil = deriveNat64PrefixFromSynthesized(listOf(a))
            assertEquals(panjang, hasil?.prefixLength)
        }
    }

    @Test
    fun `derivasi mengenali prefiks well-known`() {
        // DNS64 yang memakai 64:ff9b::/96 menghasilkan sintesis yang
        // diturunkan ke prefiks itu sendiri — bukan null.
        val wellKnown = byteArrayOf(
            0, 0x64.toByte(), 0xFF.toByte(), 0x9B.toByte(),
            0, 0, 0, 0, 0, 0, 0, 0
        )
        val a = sintesisNat64(wellKnown, 96, ipv4TerkenalA)
        val b = sintesisNat64(wellKnown, 96, ipv4TerkenalB)
        val hasil = deriveNat64PrefixFromSynthesized(listOf(a, b))
        assertEquals(96, hasil?.prefixLength)
        assertTrue(wellKnown.contentEquals(hasil?.prefixBytes))
    }

    @Test
    fun `derivasi gagal bila sintesis tak konsisten`() {
        // Dua alamat dari prefiks berbeda, hanya jawaban IPv4, dan
        // daftar kosong — semuanya tak diketahui, bukan tebakan.
        val a = sintesisNat64(prefixOperator, 48, ipv4TerkenalA)
        val lain = byteArrayOf(
            0x20, 0x01, 0x0D, 0xB8.toByte(), 0xAB.toByte(), 0xCE.toByte()
        )
        val bBeda = sintesisNat64(lain, 48, ipv4TerkenalB)
        assertNull(deriveNat64PrefixFromSynthesized(listOf(a, bBeda)))
        assertNull(
            deriveNat64PrefixFromSynthesized(
                listOf(byteArrayOf(192.toByte(), 0, 0, 170.toByte()))
            )
        )
        assertNull(deriveNat64PrefixFromSynthesized(emptyList()))
    }

    @Test
    fun `embedding di bawah prefiks operator terdeteksi untuk semua panjang`() {
        // Issue #2064: skenario pemicu — DNS64 mensintesis AAAA di
        // bawah PREF64 operator untuk A 127.0.0.1; CLAT menerjemahkannya
        // ke loopback. Vonis harus menolaknya di semua panjang.
        for (panjang in listOf(32, 40, 48, 56, 64, 96)) {
            val prefix = Nat64Prefix(prefixOperator.copyOf(panjang / 8), panjang)
            val loopback = sintesisNat64(prefixOperator, panjang, ipv4Loopback)
            val publik = sintesisNat64(prefixOperator, panjang, ipv4Publik)
            assertEquals(
                "IPv4 tertanam /$panjang",
                ipv4Loopback,
                embeddedIpv4OfAddressBytes(loopback, prefix)
            )
            assertEquals(
                "IPv4 publik tertanam /$panjang",
                ipv4Publik,
                embeddedIpv4OfAddressBytes(publik, prefix)
            )
            assertTrue(
                "loopback di bawah prefiks operator /$panjang ditolak",
                isDangerousResolvedAddress(alamatV6(loopback), prefix)
            )
            assertFalse(
                "publik di bawah prefiks operator /$panjang tetap lolos",
                isDangerousResolvedAddress(alamatV6(publik), prefix)
            )
            // Alamat biasa yang bukan di bawah prefiks itu tetap null
            // walau prefiks diteruskan (prefiks lain tak ikut divonis).
            val biasa = java.net.InetAddress.getByName("2001:db8::1").address
            assertNull(embeddedIpv4OfAddressBytes(biasa, prefix))
        }
    }

    @Test
    fun `embedding ditolak bila u-octet atau sufiks tak nol`() {
        // RFC 6052: u-octet (byte 8) dan sufiks sesudah IPv4 wajib 0 —
        // alamat yang melanggarnya bukan embedding NAT64 yang sah.
        val prefix48 = Nat64Prefix(prefixOperator.copyOf(6), 48)
        val sah = sintesisNat64(prefixOperator, 48, ipv4Loopback)
        assertEquals(ipv4Loopback, embeddedIpv4OfAddressBytes(sah, prefix48))
        val uOctet = sah.copyOf().also { it[8] = 1 }
        assertNull(embeddedIpv4OfAddressBytes(uOctet, prefix48))
        val sufiks = sah.copyOf().also { it[15] = 1 }
        assertNull(embeddedIpv4OfAddressBytes(sufiks, prefix48))
    }

    @Test
    fun `ipv4Nat64Of mengenali literal di bawah prefiks operator`() {
        // Literal "2001:db8:abcd:7f00:0:100:0:0" = prefiks operator
        // /48 (2001:db8:abcd::/48) + 127.0.0.1 terbelah u-octet
        // (vektor dibuktikan port Python 1:1).
        val prefix48 = Nat64Prefix(prefixOperator.copyOf(6), 48)
        assertEquals(
            ipv4Loopback,
            ipv4Nat64Of("2001:db8:abcd:7f00:0:100:0:0", prefix48)
        )
        // Tanpa prefiks (discovery belum jalan), literal operator itu
        // tak dikenali — bukan well-known, bukan blok local-use.
        assertNull(ipv4Nat64Of("2001:db8:abcd:7f00:0:100:0:0"))
        // Well-known tetap dikenali seperti sebelumnya.
        assertEquals(ipv4Loopback, ipv4Nat64Of("64:ff9b::7f00:1"))
        assertEquals(ipv4Publik, ipv4Nat64Of("64:ff9b::8.8.8.8"))
    }

    @Test
    fun `blok local-use ditolak konservatif tanpa discovery`() {
        // Issue #2064 (RFC 8215): 64:ff9b:1::/48 boleh dipakai sebagai
        // /96 (IPv4 di 32 bit terbawah) atau /48 (IPv4 terbelah) —
        // tanpa discovery, kedua tafsir berbahaya di sini harus
        // ditolak. Tafsir /96: "64:ff9b:1::7f00:1" = 127.0.0.1.
        assertEquals(ipv4Loopback, ipv4Nat64Of("64:ff9b:1::7f00:1"))
        assertEquals(
            ipv4Loopback,
            embeddedIpv4OfAddressBytes(
                byteArrayOf(
                    0, 0x64.toByte(), 0xFF.toByte(), 0x9B.toByte(),
                    0, 1, 0, 0, 0, 0, 0, 0,
                    127, 0, 0, 1
                )
            )
        )
        val alamat96 = alamatV6(
            byteArrayOf(
                0, 0x64.toByte(), 0xFF.toByte(), 0x9B.toByte(),
                0, 1, 0, 0, 0, 0, 0, 0,
                127, 0, 0, 1
            )
        )
        assertTrue(isDangerousResolvedAddress(alamat96))
        // Tafsir belahan /48: "64:ff9b:1:7f00:0:100:0:0" = 127.0.0.1
        // terbelah (byte 6-7 = 7f00, byte 9-10 = 0001) — vonisnya
        // mengembalikan yang berbahaya itu, bukan tafsir /96-nya
        // (0.0.0.0, sama berbahayanya tetapi bukan nilai tertanamnya).
        assertEquals(ipv4Loopback, ipv4Nat64Of("64:ff9b:1:7f00:0:100:0:0"))
        // Yang aman tetap aman: 64:ff9b:1::8.8.8.8 = 8.8.8.8 di bawah
        // tafsir /96, dan tafsir /48-nya tak sah (sufiks tak nol).
        assertEquals(ipv4Publik, ipv4Nat64Of("64:ff9b:1::8.8.8.8"))
        val alamatPublik = alamatV6(
            byteArrayOf(
                0, 0x64.toByte(), 0xFF.toByte(), 0x9B.toByte(),
                0, 1, 0, 0, 0, 0, 0, 0,
                8, 8, 8, 8
            )
        )
        assertFalse(isDangerousResolvedAddress(alamatPublik))
        // Gerbang literal ikut menutup blok ini tanpa discovery.
        assertTrue(isBlockedLiteralHost("[64:ff9b:1::127.0.0.1]"))
        assertFalse(isBlockedLiteralHost("[64:ff9b:1::8.8.8.8]"))
    }

    @Test
    fun `well-known tetap terdeteksi tanpa prefiks discovery`() {
        // Perilaku #2040 tak berubah bila discovery belum/tak jalan.
        val nat64 = alamatV6(
            byteArrayOf(
                0, 0x64.toByte(), 0xFF.toByte(), 0x9B.toByte(),
                0, 0, 0, 0, 0, 0, 0, 0,
                127, 0, 0, 1
            )
        )
        assertTrue(isDangerousResolvedAddress(nat64))
        val publik = alamatV6(
            byteArrayOf(
                0, 0x64.toByte(), 0xFF.toByte(), 0x9B.toByte(),
                0, 0, 0, 0, 0, 0, 0, 0,
                8, 8, 8, 8
            )
        )
        assertFalse(isDangerousResolvedAddress(publik))
    }

    @Test
    fun `gerbang literal dengan prefiks discovery menutup literal operator`() {
        // Issue #2083: skenario pemicu — unduhan PERTAMA dalam proses
        // berupa literal IPv6 di bawah PREF64 operator yang membungkus
        // 127.0.0.1; discovery belum pernah jalan sehingga gerbang
        // admission (peek-only) buta terhadap prefiks itu. Vonis yang
        // sama dengan prefiks discovery diteruskan menutupnya — inilah
        // jahitan yang dipakai vonis titik konek.
        val prefix48 = Nat64Prefix(prefixOperator.copyOf(6), 48)
        val prefix96 = Nat64Prefix(prefixOperator.copyOf(12), 96)
        // /48: "2001:db8:abcd:7f00:0:100:0:0" = 127.0.0.1 terbelah
        // u-octet (vektor yang sama dengan tes ipv4Nat64Of di atas).
        assertTrue(
            "literal operator /48 pembungkus loopback ditolak dengan prefiks discovery",
            isBlockedLiteralHost("[2001:db8:abcd:7f00:0:100:0:0]", prefix48)
        )
        // Tanpa prefiks (admission sebelum discovery) ia tetap lolos —
        // itu disengaja (gerbang UI tak boleh memicu DNS); penutupnya
        // adalah vonis ulang di titik konek dengan prefiks discovery.
        assertFalse(
            "admission peek-only tetap buta tanpa prefiks",
            isBlockedLiteralHost("[2001:db8:abcd:7f00:0:100:0:0]")
        )
        // /96: IPv4 di 32 bit terbawah.
        assertTrue(
            "literal operator /96 pembungkus loopback ditolak dengan prefiks discovery",
            isBlockedLiteralHost("[2001:db8:abcd:1234:5678:9abc:7f00:1]", prefix96)
        )
        assertFalse(
            "admission peek-only tetap buta tanpa prefiks (/96)",
            isBlockedLiteralHost("[2001:db8:abcd:1234:5678:9abc:7f00:1]")
        )
        // Yang aman tetap aman: 8.8.8.8 di bawah kedua prefiks itu
        // lolos seperti mapped publik — pemakaian NAT64 sah tak rusak.
        assertFalse(
            "literal operator /48 pembungkus publik tetap lolos",
            isBlockedLiteralHost("[2001:db8:abcd:808:8:800:0:0]", prefix48)
        )
        assertFalse(
            "literal operator /96 pembungkus publik tetap lolos",
            isBlockedLiteralHost("[2001:db8:abcd:1234:5678:9abc:808:808]", prefix96)
        )
    }

    @Test
    fun `discovery gagal tidak di-cache lalu dicoba lagi sesudah jeda minimum`() {
        // Issue #2116: kegagalan/timeout dulu dikunci bersama null
        // selama proses hidup; kini hanya cap waktunya dicatat dan
        // percobaan berikutnya menunggu jeda minimum (5 menit), lalu
        // jalan lagi. Lookup palsu + jam palsu: tanpa DNS.
        invalidateNat64DiscoveryCache()
        try {
            var panggilan = 0
            val gagalSelalu: () -> Nat64Prefix? = { panggilan++; null }
            val t0 = 1_000_000L
            val jeda = NAT64_DISCOVERY_RETRY_MIN_INTERVAL_MILLIS
            assertNull(discoveredNat64Prefix(gagalSelalu, t0))
            assertEquals(1, panggilan)
            // Di dalam jeda: tak ada lookup baru — jaringan tanpa
            // DNS64 tak membayar blokir 3 detik di tiap konek.
            assertNull(discoveredNat64Prefix(gagalSelalu, t0))
            assertEquals(1, panggilan)
            assertNull(discoveredNat64Prefix(gagalSelalu, t0 + jeda - 1))
            assertEquals(1, panggilan)
            // Tepat sesudah jeda: lookup jalan lagi.
            assertNull(discoveredNat64Prefix(gagalSelalu, t0 + jeda))
            assertEquals(2, panggilan)
            // Gagal kedua mencatat cap baru: jeda dihitung dari sana.
            assertNull(discoveredNat64Prefix(gagalSelalu, t0 + jeda))
            assertEquals(2, panggilan)
            assertNull(discoveredNat64Prefix(gagalSelalu, t0 + 2 * jeda))
            assertEquals(3, panggilan)
        } finally {
            invalidateNat64DiscoveryCache()
        }
    }

    @Test
    fun `discovery yang kehabisan batas menginterupsi thread pekerja`() {
        // Issue #2131: lookup DNS yang menggantung (blackhole) dulu
        // ditinggalkan tanpa interupsi — satu thread daemon tertinggal
        // per percobaan gagal. Kini pekerja diinterupsi sesudah join
        // 3 detik habis; lookup yang merespons interupsi mati.
        // (Resolver platform boleh mengabaikan interupsi — tes ini
        // mengunci interupsinya, bukan matinya resolver.)
        invalidateNat64DiscoveryCache()
        try {
            val terinterupsi = AtomicBoolean(false)
            val menggantung: () -> Nat64Prefix? = {
                try {
                    Thread.sleep(60_000)
                } catch (e: InterruptedException) {
                    terinterupsi.set(true)
                }
                null
            }
            val mulai = System.currentTimeMillis()
            assertNull(discoveredNat64Prefix(menggantung, 1_000_000L))
            val durasi = System.currentTimeMillis() - mulai
            assertTrue("kembali sekitar batas 3 detik, bukan 60 detik", durasi < 10_000)
            // Beri pekerja sejenak untuk memproses interupsi.
            var menunggu = 0
            while (!terinterupsi.get() && menunggu < 20) {
                Thread.sleep(100)
                menunggu++
            }
            assertTrue("pekerja diinterupsi sesudah batas habis", terinterupsi.get())
        } finally {
            invalidateNat64DiscoveryCache()
        }
    }

    @Test
    fun `discovery sukses di-cache dan lookup tak diulang`() {
        // Issue #2116: hanya hasil sukses yang di-cache — kebalikan
        // dari tes gagal di atas. Lookup kedua yang mengembalikan
        // null (seolah jaringan berganti) tak boleh menggusur hasil
        // sukses yang sudah di-cache.
        invalidateNat64DiscoveryCache()
        try {
            var panggilan = 0
            val prefix48 = Nat64Prefix(prefixOperator.copyOf(6), 48)
            val sukses: () -> Nat64Prefix? = { panggilan++; prefix48 }
            assertEquals(prefix48, discoveredNat64Prefix(sukses, 1_000_000L))
            assertEquals(1, panggilan)
            assertEquals(prefix48, cachedNat64PrefixOrNull())
            var panggilanKedua = 0
            val gagal: () -> Nat64Prefix? = { panggilanKedua++; null }
            assertEquals(prefix48, discoveredNat64Prefix(gagal, 2_000_000L))
            assertEquals(0, panggilanKedua)
            assertEquals(1, panggilan)
        } finally {
            invalidateNat64DiscoveryCache()
        }
    }

    @Test
    fun `gerbang jeda-ulang discovery menahan percobaan di dalam jeda`() {
        // Issue #2116: batas-batas gerbang murni, tanpa DNS.
        val jeda = NAT64_DISCOVERY_RETRY_MIN_INTERVAL_MILLIS
        val t0 = 1_000_000L
        assertTrue(nat64DiscoveryBolehCobaLagi(0L, t0))
        assertFalse(nat64DiscoveryBolehCobaLagi(t0, t0))
        assertFalse(nat64DiscoveryBolehCobaLagi(t0, t0 + jeda - 1))
        assertTrue(nat64DiscoveryBolehCobaLagi(t0, t0 + jeda))
        assertTrue(nat64DiscoveryBolehCobaLagi(t0, t0 + jeda + 1))
        // Jam mundur: boleh-coba (yang dipertaruhkan hanya satu
        // lookup berbatas waktu, dan NetworkCallback tetap
        // menginvalidasi saat jaringan berganti).
        assertTrue(nat64DiscoveryBolehCobaLagi(t0, t0 - 1))
    }

    @Test
    fun `invalidasi cache menghapus hasil sukses dan memicu discovery ulang`() {
        // Issue #2116: pemicu jaringan — NetworkCallback.onAvailable
        // di App memanggil fungsi yang sama; di sini dibuktikan
        // efeknya pada cache (callback Android-nya sendiri tak bisa
        // diuji JVM, dan pemanggilannya di App diverifikasi lewat
        // baca kode).
        invalidateNat64DiscoveryCache()
        try {
            var panggilan = 0
            val prefix48 = Nat64Prefix(prefixOperator.copyOf(6), 48)
            val sukses: () -> Nat64Prefix? = { panggilan++; prefix48 }
            assertEquals(prefix48, discoveredNat64Prefix(sukses, 1_000_000L))
            assertEquals(prefix48, cachedNat64PrefixOrNull())
            invalidateNat64DiscoveryCache()
            assertNull(cachedNat64PrefixOrNull())
            // Sesudah invalidasi, discovery jalan lagi di panggilan
            // berikutnya — prefiks jaringan baru bisa ditemukan.
            assertEquals(prefix48, discoveredNat64Prefix(sukses, 2_000_000L))
            assertEquals(2, panggilan)
        } finally {
            invalidateNat64DiscoveryCache()
        }
    }

    @Test
    fun `penjaga konek literal menolak loopback dan melewatkan yang sah tanpa DNS`() {
        // Issue #2083: vonis titik konek untuk literal IPv4 tak butuh
        // discovery (NAT64 hanya soal IPv6) sehingga bisa diuji murni:
        // loopback IPv4 ditolak, publik dan hostname dilewati tanpa
        // lookup. Literal IPv6 pembungkus loopback di bawah prefiks
        // operator diuji lewat gerbang ber-prefiks di atas — penjaga
        // ini hanya meneruskannya dengan prefiks hasil discovery.
        var tertolak = false
        try {
            assertLiteralHostAllowedAtConnect("127.0.0.1")
        } catch (e: IOException) {
            tertolak = true
        }
        assertTrue("literal loopback IPv4 ditolak di titik konek", tertolak)
        assertLiteralHostAllowedAtConnect("8.8.8.8")
        assertLiteralHostAllowedAtConnect("example.com")
    }

    @Test
    fun `discovery gerbang penuh dan start gagal bukan kegagalan (issue 2502)`() {
        invalidateNat64DiscoveryCache()
        try {
            val gate = DnsResolveGate(1)
            var panggilan = 0
            val prefix48 = Nat64Prefix(prefixOperator.copyOf(6), 48)
            val sukses: () -> Nat64Prefix? = { panggilan++; prefix48 }
            // Gerbang penuh: null tanpa lookup, dan cap gagal tak
            // dicatat — panggilan berikutnya di waktu yang sama
            // langsung mencoba lagi sesudah gerbang bebas.
            assertTrue(gate.tryAcquire())
            assertNull(discoveredNat64Prefix(sukses, 1_000_000L, gate))
            assertEquals(0, panggilan)
            gate.release()
            // Start thread gagal: izin dilepas, cap gagal tak dicatat.
            assertNull(
                discoveredNat64Prefix(
                    sukses, 1_000_000L, gate,
                    threadStarter = { throw OutOfMemoryError("tak bisa buat thread") }
                )
            )
            assertEquals(0, panggilan)
            assertEquals(prefix48, discoveredNat64Prefix(sukses, 1_000_000L, gate))
            assertEquals(1, panggilan)
        } finally {
            invalidateNat64DiscoveryCache()
        }
    }
}
