package com.tasirin.httpdownloadmanager.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PinUtilTest {

    @Test
    fun verifyStoredPin_modernDiterima_warisanDitolak() {
        // Issue #1678 + T2 #1694 (keputusan pemilik 4 Des 2026): hash
        // PIN warisan (SHA-256 tanpa salt / plaintext lama) DITOLAK
        // walau PIN-nya benar — instalasi lama wajib menyetel ulang PIN.
        val modern = PinHash.hash("123456")
        assertTrue(StoragePrefs.verifyStoredPin(modern, "123456"))
        // Spasi tepi tempelan di-trim sejajar setServerPin
        // (issue #3007).
        assertTrue(StoragePrefs.verifyStoredPin(modern, " 123456 "))
        assertFalse(StoragePrefs.verifyStoredPin(modern, " 123457 "))
        assertFalse(StoragePrefs.verifyStoredPin(modern, "123457"))
        // Warisan: hash SHA-256 polos dan plaintext lama sama-sama
        // ditolak — dulu keduanya terverifikasi (tes ini menguncinya).
        assertFalse(StoragePrefs.verifyStoredPin(sha256Hex("1234"), "1234"))
        assertFalse(StoragePrefs.verifyStoredPin("1234", "1234"))
        assertFalse(StoragePrefs.verifyStoredPin(sha256Hex("1234"), "9999"))
        assertFalse(StoragePrefs.verifyStoredPin("", "1234"))
    }

    @Test
    fun isStrongStoredSecret_bentukPersisSaja() {
        // Issue #2302.
        assertTrue(StoragePrefs.isStrongStoredSecret("A".repeat(43)))
        assertTrue(StoragePrefs.isStrongStoredSecret("aB3-_x".repeat(7) + "Z"))
        assertFalse(StoragePrefs.isStrongStoredSecret("abc"))
        assertFalse(StoragePrefs.isStrongStoredSecret("A".repeat(42)))
        assertFalse(StoragePrefs.isStrongStoredSecret("A".repeat(44)))
        assertFalse(StoragePrefs.isStrongStoredSecret("A".repeat(42) + "="))
        assertFalse(StoragePrefs.isStrongStoredSecret(null))
    }

    @Test
    fun isServerStartAllowedFor_pinWarisanDitolak() {
        // #2375: PIN warisan tak boleh menghidupkan server otomatis.
        assertFalse(StoragePrefs.isServerStartAllowedFor(true, "1234"))
        assertFalse(StoragePrefs.isServerStartAllowedFor(true, null))
        assertTrue(StoragePrefs.isServerStartAllowedFor(
            true, PinHash.hash("123456")))
        assertTrue(StoragePrefs.isServerStartAllowedFor(false, null))
    }

    @Test
    fun constantEquals_sama_true() {
        assertTrue(StoragePrefs.constantEquals("abc", "abc"))
    }

    @Test
    fun constantEquals_beda_false() {
        assertFalse(StoragePrefs.constantEquals("abc", "abd"))
        assertFalse(StoragePrefs.constantEquals("abc", "abcd"))
        assertFalse(StoragePrefs.constantEquals("", "x"))
    }

    @Test
    fun pinHash_menghasilkanSaltDanVerifikasiBenar() {
        val stored = PinHash.hash("123456")
        assertTrue(stored.startsWith("\$pbkdf2-sha1-v2\$"))
        assertTrue(PinHash.isModern(stored))
        assertTrue(PinHash.verify("123456", stored))
        assertFalse(PinHash.verify("123457", stored))
        assertNotEquals(PinHash.hash("123456"), stored)
    }

    @Test
    fun pinHash_nonAsciiTakBertabrakanDanIterasiRendahDitolak() {
        // Issue #2480: char yang byte rendahnya sama tak lagi
        // menghasilkan hash yang sama di format v2.
        val salt = ByteArray(16) { it.toByte() }
        val a = PinHash.hash("pin\u0100", salt, 10_000)
        val b = PinHash.hash("pin\u0200", salt, 10_000)
        assertNotEquals(a, b)
        assertTrue(PinHash.verify("pin\u0100", a))
        assertFalse(PinHash.verify("pin\u0200", a))
        // Iterasi uji 10.000 di bawah standar kini: tetap perlu rehash;
        // format v2 pada iterasi standar tidak.
        assertTrue(PinHash.needsRehash(a))
        assertFalse(PinHash.needsRehash(PinHash.hash("pin\u0100", salt, PinHash.ITERATIONS)))
        var rejected = false
        try {
            PinHash.hash("1234", salt, 9_999)
        } catch (_: IllegalArgumentException) {
            rejected = true
        }
        assertTrue(rejected)
    }

    @Test
    fun pinHash_deterministikPadaSaltSama() {
        val salt = ByteArray(16) { it.toByte() }
        assertEquals(PinHash.hash("1234", salt, 10_000), PinHash.hash("1234", salt, 10_000))
    }

    @Test
    fun pinHash_menolakHexHurufBesar() {
        val salt = ByteArray(16) { it.toByte() }
        val valid = PinHash.hash("1234", salt, 10_000)
        assertTrue(PinHash.verify("1234", valid))
        // Huruf-besarkan HANYA salt+digest (prefix/iterasi utuh): memastikan
        // penolakan datang dari parser hex, bukan dari prefix yang rusak.
        val last = valid.lastIndexOf('$')
        val prev = valid.lastIndexOf('$', last - 1)
        val upper = valid.substring(0, prev + 1) + valid.substring(prev + 1).uppercase()
        assertFalse(PinHash.verify("1234", upper))
    }

    @Test
    fun pinHash_menolakFormatRusak() {
        assertFalse(PinHash.isModern(""))
        assertFalse(PinHash.isModern("plain"))
        assertFalse(PinHash.verify("1234", "bukan-token"))
    }

    @Test
    fun pinHash_menolakSaltBukan16Byte() {
        // Issue #1799: nilai tersimpan bersalt lain bukan terbitan
        // aplikasi dan wajib ditolak parse. Issue #2552: hash()
        // internal sendiri kini menolak membuat hash semacam itu
        // (dulu bisa dibuat tetapi tak pernah terverifikasi).
        for (size in listOf(0, 8, 32)) {
            var rejected = false
            try {
                PinHash.hash("1234", ByteArray(size) { it.toByte() }, 10_000)
            } catch (_: IllegalArgumentException) {
                rejected = true
            }
            assertTrue("salt $size byte wajib ditolak hash()", rejected)
        }
        // Nilai tersimpan rakitan tangan bersalt pendek tetap
        // ditolak parse/verify.
        val pendek = "\$pbkdf2-sha1-v2\$10000\$" + "00".repeat(8) + "\$" + "0".repeat(64)
        assertFalse(PinHash.isModern(pendek))
        assertFalse(PinHash.verify("1234", pendek))
        // Kontrol: salt 16 byte pada iterasi lama tetap diterima
        // (jalur rehash naik-kelas pinMatches bergantung padanya).
        val sah = PinHash.hash("1234", ByteArray(16) { it.toByte() }, 10_000)
        assertTrue(PinHash.isModern(sah))
        assertTrue(PinHash.verify("1234", sah))
        assertEquals(10_000, PinHash.iterationsOf(sah))
        assertEquals(PinHash.ITERATIONS, PinHash.iterationsOf(PinHash.hash("1234")))
    }
}
