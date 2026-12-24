package com.tasirin.httpdownloadmanager.download

import com.tasirin.httpdownloadmanager.SourceLocator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChecksumMalformedTest {

    @Test
    fun `checksum sah - dikenali, kosong - bukan malformed`() {
        assertEquals("SHA-256" to "a".repeat(64), parseChecksum("a".repeat(64)))
        assertEquals("SHA-256" to "b".repeat(64), parseChecksum("sha256: " + "b".repeat(64)))
        assertNull(parseChecksum(""))
        assertNull(parseChecksum("   "))
        assertFalse(isMalformedUserChecksum(""))
        assertFalse(isMalformedUserChecksum("   "))
        assertFalse(isMalformedUserChecksum("c".repeat(64)))
    }

    @Test
    fun `digit Unicode non-ASCII - malformed, bukan hex`() {
        // Issue #1700 (E13 #1680): `toHex` lama memakai `Char.isDigit()`
        // yang true untuk digit Unicode — string 64 digit semacam itu
        // lolos sebagai "hex". Validator yang tersisa (parseChecksum di
        // sini, sidecarChecksum, PinHash.hexNibble) memakai rentang
        // ASCII eksplisit; tes ini mengunci penolakan itu.
        assertTrue('٣'.isDigit()) // jebakan: digit Arab-Indic memang isDigit
        assertTrue('３'.isDigit()) // digit fullwidth juga isDigit
        assertTrue('३'.isDigit()) // digit Devanagari juga isDigit
        // Satu digit Unicode di tengah hash 64 char → malformed.
        assertNull(parseChecksum("a".repeat(63) + "٣"))
        assertTrue(isMalformedUserChecksum("a".repeat(63) + "٣"))
        assertNull(parseChecksum("a".repeat(32) + "３" + "a".repeat(31)))
        assertTrue(isMalformedUserChecksum("a".repeat(32) + "３" + "a".repeat(31)))
        assertNull(parseChecksum("a".repeat(63) + "३"))
        assertTrue(isMalformedUserChecksum("a".repeat(63) + "३"))
        // Panjang MD5 (32) dengan digit Unicode juga malformed.
        assertNull(parseChecksum("b".repeat(31) + "٣"))
        assertTrue(isMalformedUserChecksum("b".repeat(31) + "٣"))
        // Hex berkelompok-spasi dengan digit Unicode tak boleh digabung
        // menjadi hash sah (jalur join di parseChecksum): token pertama
        // 31 char memaksa percobaan gabung, tetapi gabungan 64 char
        // mengandung '٣' sehingga ditolak.
        assertNull(parseChecksum("a".repeat(31) + " " + "٣" + "a".repeat(32)))
        assertTrue(isMalformedUserChecksum("a".repeat(31) + " " + "٣" + "a".repeat(32)))
    }

    @Test
    fun `format Digest RFC 9530 - malformed fail-closed, bukan hex`() {
        // Issue #1700 (E13 #1680): format `Digest: sha-256=:base64:`
        // (tanda `:` pembungkus) dan nilai ber-quote RFC 3230 bukan
        // format kolom checksum pengguna — kolom itu hanya menerima
        // hex. Auto-trust header server sudah dihapus (#1605), jadi
        // format ini wajib MALFORMED (unduhan digagalkan eksplisit
        // oleh verifyChecksum) dan TIDAK BOLEH lolos diam-diam sebagai
        // "tanpa checksum". Base64 di bawah = 32 byte nol.
        val b64 = "A".repeat(43) + "="
        assertNull(parseChecksum("sha-256=:$b64:"))
        assertTrue(isMalformedUserChecksum("sha-256=:$b64:"))
        assertNull(parseChecksum("sha-256=\"$b64\""))
        assertTrue(isMalformedUserChecksum("sha-256=\"$b64\""))
        assertNull(parseChecksum("sha-256 = $b64"))
        assertTrue(isMalformedUserChecksum("sha-256 = $b64"))
    }

    @Test
    fun `checksum malformed - gerbang verifyChecksum menggagalkan sebelum sidecar`() {
        // Issue #1700: skenario ujung-ke-ujung "checksum tak terp-parse
        // → unduhan lolos tanpa verifikasi" dulu terjadi karena
        // parseChecksum null disamakan "tanpa checksum". Kini
        // verifyChecksum memeriksa isMalformedUserChecksum LEBIH DULU
        // (sebelum sidecar sempat menutupi) dan mengembalikan galat
        // eksplisit — tes ini mengunci titik keputusan itu untuk semua
        // bentuk malformed: typo, label salah, panjang salah, digit
        // Unicode, dan format Digest.
        for (raw in listOf(
            "d".repeat(63),
            "e".repeat(63) + "z",
            "sha512: " + "f".repeat(64),
            "a".repeat(63) + "٣",
            "sha-256=:" + "A".repeat(43) + "=:"
        )) {
            assertNull("parseChecksum harus null untuk: $raw", parseChecksum(raw))
            assertTrue(
                "isMalformedUserChecksum harus true untuk: $raw",
                isMalformedUserChecksum(raw)
            )
        }
        // Sebaliknya: kosong/blank tetap "tanpa checksum" (bukan malformed),
        // dan hash sah tetap lolos gerbang ini.
        assertFalse(isMalformedUserChecksum(""))
        assertFalse(isMalformedUserChecksum("c".repeat(64)))
    }

    @Test
    fun `tambah - checksum cacat ditolak sebelum item dibuat (issue 2445)`() {
        // Penjaga struktural: gerbang format harus ada di
        // addDownloadDetailed SEBELUM item disisipkan (updateTransformed),
        // bukan hanya vonis akhir verifyChecksum sesudah unduhan tuntas.
        val rel = "src/main/java/com/tasirin/httpdownloadmanager/download/DownloadEngine.kt"
        val src = SourceLocator.findSource(rel)?.readText()
        assertTrue("DownloadEngine.kt tidak ditemukan", src != null)
        val addStart = src!!.indexOf("fun addDownloadDetailed(")
        assertTrue(addStart >= 0)
        val gate = src.indexOf("isMalformedUserChecksum(checksum)", addStart)
        val insert = src.indexOf("updateTransformed { cur ->", addStart)
        assertTrue("gerbang checksum saat tambah hilang", gate > addStart)
        assertTrue("gerbang harus sebelum penyisipan item", insert > gate)
        assertTrue(src.contains("AddRejection.INVALID_CHECKSUM"))
    }

    @Test
    fun `checksum typo satu karakter - malformed`() {
        // Issue #1679: SHA-256 yang satu karakternya typo (63 hex)
        // dulu dianggap "tanpa checksum" dan unduhan lolos tanpa
        // verifikasi; kini wajib digagalkan eksplisit.
        assertNull(parseChecksum("d".repeat(63)))
        assertTrue(isMalformedUserChecksum("d".repeat(63)))
        // Satu karakter non-hex di tengah hash 64 char.
        assertTrue(isMalformedUserChecksum("e".repeat(63) + "z"))
        // Label tak dikenal + panjang salah.
        assertTrue(isMalformedUserChecksum("sha512: " + "f".repeat(64)))
        assertTrue(isMalformedUserChecksum("sha-256: " + "a".repeat(63)))
        // Label sah tapi nilai bukan hex.
        assertTrue(isMalformedUserChecksum("md5: " + "g".repeat(32)))
    }
}
