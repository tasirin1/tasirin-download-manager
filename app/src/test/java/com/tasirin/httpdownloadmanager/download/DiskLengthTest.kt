package com.tasirin.httpdownloadmanager.download

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Panjang berkas di disk vs klaim Content-Length (issue #1851). */
class DiskLengthTest {

    @Test
    fun `pendek - berkas di disk kurang dari total`() {
        assertTrue(isFileShortOfTotal(actualLength = 999, total = 1000))
        assertTrue(isFileShortOfTotal(actualLength = 0, total = 1000))
    }

    @Test
    fun `pas dan lebih - bukan kekurangan`() {
        assertFalse(isFileShortOfTotal(actualLength = 1000, total = 1000))
        assertFalse(isFileShortOfTotal(actualLength = 1500, total = 1000))
    }

    @Test
    fun `total tak dikenal - tidak dinilai`() {
        assertFalse(isFileShortOfTotal(actualLength = 0, total = 0))
        assertFalse(isFileShortOfTotal(actualLength = 0, total = -1))
    }
}
