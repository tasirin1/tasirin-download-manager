package com.tasirin.httpdownloadmanager.data

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RepositoryCredsTest {

    @Test
    fun `simpanan tak kosong tapi polos kosong - pulihkan`() {
        assertTrue(shouldRestoreStored("", "v1:abc"))
        assertTrue(shouldRestoreStored("", "plain:user"))
        assertTrue(shouldRestoreStored("", "legacy-plaintext"))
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
