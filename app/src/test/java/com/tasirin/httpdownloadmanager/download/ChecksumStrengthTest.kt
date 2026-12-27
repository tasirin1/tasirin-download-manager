package com.tasirin.httpdownloadmanager.download

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChecksumStrengthTest {

    @Test
    fun `hanya SHA-256 yang cukup kuat untuk lencana terverifikasi`() {
        // Issue #1605: MD5/SHA-1 rentan collision — cocoknya bukan bukti
        // integritas. Ketidakcocokan tetap menggagalkan unduhan (aturan
        // itu ada di verifyChecksum, bukan di sini).
        assertTrue(isStrongChecksumAlgo("SHA-256"))
        assertTrue(isStrongChecksumAlgo("sha-256"))
        assertFalse(isStrongChecksumAlgo("MD5"))
        assertFalse(isStrongChecksumAlgo("SHA-1"))
        assertFalse(isStrongChecksumAlgo("sha1"))
        assertFalse(isStrongChecksumAlgo("sha256"))
        assertFalse(isStrongChecksumAlgo(""))
    }

    @Test
    fun `checksum berlencana dipertahankan sesudah selesai (issue 2660)`() {
        val sha = "a".repeat(64)
        // Bukti lencana: decode menuntut checksum SHA-256 sah
        // tersimpan, jadi nilai terverifikasi tak boleh dibuang.
        assertEquals(sha, retainedChecksumOnComplete(sha, true))
        // Belum terverifikasi / MD5 tanpa lencana: muatan mati dibuang.
        assertEquals("", retainedChecksumOnComplete(sha, false))
        assertEquals("", retainedChecksumOnComplete("b".repeat(32), false))
        assertEquals("", retainedChecksumOnComplete("", true))
        assertEquals("", retainedChecksumOnComplete("", false))
        // Lencana true di atas MD5/SHA-1/rusak dari blob lama tak
        // mempertahankan apa pun (issue #2670).
        assertEquals("", retainedChecksumOnComplete("b".repeat(32), true))
        assertEquals("", retainedChecksumOnComplete("c".repeat(40), true))
        assertEquals("", retainedChecksumOnComplete("rusak", true))
        assertEquals("", retainedChecksumOnComplete("md5: " + "b".repeat(32), true))
        // SHA-256 berlabel/berhuruf besar dipertahankan kanonis.
        assertEquals(sha, retainedChecksumOnComplete("sha256: " + "A".repeat(64), true))
    }

    @Test
    fun `digest zero-read beruntun mencapai plafon gagal (issue 3046)`() {
        // Ekspektasi dibuktikan port Python 1:1
        // (audit-dm-20261227-2/port-download-maraton10.py).
        assertFalse(digestZeroReadFailed(63, 64))
        assertTrue(digestZeroReadFailed(64, 64))
        assertTrue(digestZeroReadFailed(65, 64))
    }
}
