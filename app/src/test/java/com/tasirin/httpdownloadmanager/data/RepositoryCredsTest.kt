package com.tasirin.httpdownloadmanager.data

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RepositoryCredsTest {

    @Test
    fun `simpanan terenkripsi gagal decrypt - pulihkan`() {
        // Issue #1676: hanya payload v1: yang bisa gagal decrypt
        // (encrypt("") tak pernah menghasilkan v1:), jadi polos kosong
        // + simpanan v1: = kegagalan decrypt — pertahankan simpanan.
        assertTrue(shouldRestoreStored("", "v1:abc"))
    }

    @Test
    fun `simpanan plaintext dikosongkan - jangan bangkitkan lagi`() {
        // Issue #1676: plaintext/legacy lolos decrypt apa adanya, jadi
        // polos kosong di sini hanya bisa berarti pengosongan eksplisit
        // (atau memang kosong) — menghormatinya.
        assertFalse(shouldRestoreStored("", "plain:user"))
        assertFalse(shouldRestoreStored("", "legacy-plaintext"))
        assertFalse(shouldRestoreStored("", "plain:"))
    }

    @Test
    fun `terdegradasi tanpa clear - blokir tulis apa pun`() {
        // Issue #1610: dulu hanya save kosong yang diblokir — save
        // non-empty pertama menimpa blob mentah dan menghapus antrean.
        assertTrue(shouldBlockDegradedSave(true, false))
    }

    @Test
    fun `terdegradasi via clear eksplisit - tulis`() {
        assertFalse(shouldBlockDegradedSave(true, true))
    }

    @Test
    fun `sehat - tulis`() {
        assertFalse(shouldBlockDegradedSave(false, false))
        assertFalse(shouldBlockDegradedSave(false, true))
    }

    @Test
    fun `field sehat - jangan timpa simpanan`() {
        assertFalse(shouldRestoreStored("user", "v1:abc"))
        assertFalse(shouldRestoreStored("", ""))
        assertFalse(shouldRestoreStored("", null))
        assertFalse(shouldRestoreStored("user", ""))
    }
}
