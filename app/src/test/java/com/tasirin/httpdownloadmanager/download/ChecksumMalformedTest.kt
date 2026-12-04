package com.tasirin.httpdownloadmanager.download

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
