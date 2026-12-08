package com.tasirin.httpdownloadmanager.data

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Epoch progres vs tulis basi (issue #1857): job progres yang
 *  dijadwalkan sebelum clearResumeState membawa epoch lama dan
 *  tulisnya wajib ditolak, supaya blob progres basi tidak
 *  membangkitkan lagi total/byte lama lewat overlayProgress. */
class RepositoryProgressEpochTest {

    @Test
    fun `epoch sama - tulis segar diterima`() {
        assertTrue(isProgressWriteFresh(writeEpoch = 3, currentEpoch = 3))
        assertTrue(isProgressWriteFresh(writeEpoch = 0, currentEpoch = 0))
    }

    @Test
    fun `epoch lama sesudah pembatalan - tulis basi ditolak`() {
        // clearResumeState menaikkan epoch 3 -> 4; job lama (epoch 3)
        // yang baru jalan sesudahnya membawa daftar item pra-pembatalan.
        assertFalse(isProgressWriteFresh(writeEpoch = 3, currentEpoch = 4))
    }

    @Test
    fun `epoch baru sesudah pembatalan - tulis segar diterima`() {
        assertTrue(isProgressWriteFresh(writeEpoch = 4, currentEpoch = 4))
    }

    @Test
    fun `epoch masa depan - ditolak`() {
        assertFalse(isProgressWriteFresh(writeEpoch = 5, currentEpoch = 4))
    }
}
