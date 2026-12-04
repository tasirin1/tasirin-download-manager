package com.tasirin.httpdownloadmanager.download

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReconcileRestoreTest {

    @Test
    fun `target tak ada - pulihkan`() {
        assertTrue(shouldRestorePredecessor(false, 0, 10_000, false, false))
    }

    @Test
    fun `target ukuran sama dengan total - pulihkan`() {
        // Kasus normal: byte penerus yang gagal (verifySize lolos
        // sebelum publish, ukuran == total).
        assertTrue(shouldRestorePredecessor(true, 10_000, 10_000, false, false))
    }

    @Test
    fun `target milik item hidup lain - jangan pulihkan (issue 1620)`() {
        // Unduh ulang manual via aplikasi yang sudah selesai: path ini
        // kini berkas terbit item lain — menghapusnya menghilangkan
        // berkas baru yang sah.
        assertFalse(shouldRestorePredecessor(true, 10_000, 10_000, false, true))
        assertFalse(shouldRestorePredecessor(false, 0, 10_000, false, true))
    }

    @Test
    fun `target ukuran beda dan total bermakna - jangan pulihkan`() {
        // Berkas baru yang sah (aplikasi lain / unduh manual) jarang
        // berukuran persis sama dengan total tercatat penerus.
        assertFalse(shouldRestorePredecessor(true, 9_999, 10_000, false, false))
        assertFalse(shouldRestorePredecessor(true, 0, 10_000, false, false))
    }

    @Test
    fun `tanpa sinyal ukuran - perilaku lama dipertahankan`() {
        // Total tak diketahui (0): tak ada yang bisa diperiksa.
        assertTrue(shouldRestorePredecessor(true, 12_345, 0, false, false))
        // Muxed: remux mengubah ukuran berkas terbit, jadi ukuran tak
        // bisa dipakai sebagai sinyal — pulihkan seperti dulu (temp
        // adaptif masih ada di jendela verifikasi sebagai penanda).
        assertTrue(shouldRestorePredecessor(true, 9_999, 10_000, true, false))
        // ...kecuali bila path dimiliki item hidup lain.
        assertFalse(shouldRestorePredecessor(true, 9_999, 10_000, true, true))
    }
}
