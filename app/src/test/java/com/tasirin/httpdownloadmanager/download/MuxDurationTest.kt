package com.tasirin.httpdownloadmanager.download

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MuxDurationTest {

    @Test
    fun `durasi lengkap dan dalam toleransi - true`() {
        // Berkas utuh: sampel terakhir hanya tertinggal satu durasi
        // sampel dari ujung yang dinyatakan.
        assertTrue(isTrackComplete(writtenUs = 299_000_000, declaredUs = 300_000_000))
        assertTrue(isTrackComplete(writtenUs = 298_000_000, declaredUs = 300_000_000))
        // Tepat di batas toleransi 2 detik untuk klip 10 detik.
        assertTrue(isTrackComplete(writtenUs = 8_000_000, declaredUs = 10_000_000))
    }

    @Test
    fun `terpotong jauh - false`() {
        // Issue #1606: video 300 detik yang hanya tersalin 30 detik
        // (total tak diketahui, EOF prematur tanpa exception) harus gagal,
        // bukan terbit COMPLETED sebagai video pendek.
        assertFalse(isTrackComplete(writtenUs = 30_000_000, declaredUs = 300_000_000))
        assertFalse(isTrackComplete(writtenUs = 7_900_000, declaredUs = 10_000_000))
        assertFalse(isTrackComplete(writtenUs = 0, declaredUs = 10_000_000))
        assertFalse(isTrackComplete(writtenUs = -1, declaredUs = 10_000_000))
    }

    @Test
    fun `durasi tak dinyatakan - tak ada yang diperiksa`() {
        assertTrue(isTrackComplete(writtenUs = 0, declaredUs = 0))
        assertTrue(isTrackComplete(writtenUs = 0, declaredUs = -5))
    }
}
