package com.tasirin.httpdownloadmanager.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Issue #1683: benih destinationFreeBytes dulu freeBytes() (= 0 bila
 *  StatFs downloadDir gagal), sehingga minOf sesudahnya tak pernah
 *  bisa menaikkan hasil — semua volume lega pun terbaca 0 dan memicu
 *  sapuan destruktif. minFreeBytes melewati bacaan gagal (null). */
class FreeBytesMinTest {

    private val gb = 1024L * 1024 * 1024

    @Test
    fun `bacaan pertama gagal lalu volume lega terbaca lega`() {
        // Skenario E16: StatFs downloadDir gagal, cacheDir lega 5 GB.
        assertEquals(5 * gb, minFreeBytes(null, 5 * gb))
    }

    @Test
    fun `bacaan volume gagal dilewati bukan jadi nol`() {
        assertEquals(5 * gb, minFreeBytes(5 * gb, null))
    }

    @Test
    fun `semua volume gagal berarti tidak tahu`() {
        assertNull(minFreeBytes(null, null))
    }

    @Test
    fun `nol sungguhan tetap nol`() {
        // Volume yang BENAR-BENAR terbaca 0 tetap fail-closed: jangan
        // jadikan "tidak tahu" hanya karena nilainya 0.
        assertEquals(0L, minFreeBytes(0L, 5 * gb))
        assertEquals(0L, minFreeBytes(5 * gb, 0L))
    }

    @Test
    fun `minimum dua bacaan berhasil`() {
        assertEquals(3 * gb, minFreeBytes(5 * gb, 3 * gb))
        assertEquals(3 * gb, minFreeBytes(3 * gb, 5 * gb))
    }

    @Test
    fun `lipat seluruh volume meniru destinationFreeBytesOrNull`() {
        val reads = listOf<Long?>(null, 5 * gb, 3 * gb, null)
        assertEquals(3 * gb, reads.fold(null as Long?, ::minFreeBytes))
        assertNull(listOf<Long?>(null, null).fold(null as Long?, ::minFreeBytes))
    }
}
