package com.tasirin.httpdownloadmanager.download

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Peringatan overrun ukuran (issue #1629). */
class SizeOverrunTest {

    @Test
    fun `overrun - peringatan berisi angka klaim dan terima`() {
        assertEquals(
            "Warning: received 1.5 KB, server claimed 1000 B — kept without checksum verification",
            sizeOverrunWarning(downloaded = 1500, total = 1000)
        )
    }

    @Test
    fun `pas - tanpa peringatan`() {
        assertNull(sizeOverrunWarning(downloaded = 1000, total = 1000))
    }

    @Test
    fun `kurang - tanpa peringatan (underrun digagalkan verifySize)`() {
        assertNull(sizeOverrunWarning(downloaded = 999, total = 1000))
    }

    @Test
    fun `total tak dikenal - tanpa peringatan`() {
        assertNull(sizeOverrunWarning(downloaded = 1500, total = 0))
        assertNull(sizeOverrunWarning(downloaded = 1500, total = -1))
    }

    @Test
    fun `peringatan memakai prefix pencabutan`() {
        val warning = sizeOverrunWarning(downloaded = 2000, total = 1000)
        assertTrue(warning!!.startsWith(SIZE_OVERRUN_WARNING_PREFIX))
    }
}
