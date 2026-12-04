package com.tasirin.httpdownloadmanager.download

import org.junit.Assert.assertEquals
import org.junit.Test

/** Vonis mismatch checksum menurut sumber ekspektasi (issue #1630). */
class ChecksumMismatchTest {

    @Test
    fun `checksum pengguna mismatch - gagalkan`() {
        // Niat eksplisit pengguna: ekspektasi tepercaya, mismatch = gagal.
        assertEquals(ChecksumMismatchAction.FAIL, checksumMismatchAction(fromSidecar = false))
    }

    @Test
    fun `sidecar mismatch - peringatkan dan pertahankan berkas`() {
        // Sidecar tanpa provenans (tanaman/basi): tak boleh menggagalkan
        // permanen unduhan sah.
        assertEquals(ChecksumMismatchAction.WARN_AND_KEEP, checksumMismatchAction(fromSidecar = true))
    }

    @Test
    fun `peringatan sidecar menyebut algo dan bahwa berkas dipertahankan`() {
        assertEquals(
            "Warning: sidecar checksum SHA-256 mismatch — file kept (sidecar not trusted)",
            sidecarMismatchWarning("SHA-256")
        )
        assertEquals(
            "Warning: sidecar checksum MD5 mismatch — file kept (sidecar not trusted)",
            sidecarMismatchWarning("MD5")
        )
    }
}
