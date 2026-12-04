package com.tasirin.httpdownloadmanager.download

import com.tasirin.httpdownloadmanager.data.DownloadSegment
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SegmentPartitionTest {

    private fun seg(index: Int, start: Long, end: Long) =
        DownloadSegment(index = index, start = start, end = end, downloaded = 0)

    @Test
    fun `partisi utuh - true`() {
        assertTrue(isSegmentPartitionValid(listOf(seg(0, 0, 99)), 100))
        assertTrue(isSegmentPartitionValid(listOf(seg(0, 0, 49), seg(1, 50, 99)), 100))
        assertTrue(isSegmentPartitionValid(
            listOf(seg(0, 0, 32), seg(1, 33, 65), seg(2, 66, 99)), 100))
        // Urutan acak tetap valid sesudah diurutkan.
        assertTrue(isSegmentPartitionValid(listOf(seg(1, 50, 99), seg(0, 0, 49)), 100))
        // Segmen terbuka warisan (#748) hanya sebagai yang terakhir.
        assertTrue(isSegmentPartitionValid(
            listOf(seg(0, 0, 49), seg(1, 50, Long.MAX_VALUE)), 100))
        assertTrue(isSegmentPartitionValid(listOf(seg(0, 0, Long.MAX_VALUE)), 100))
    }

    @Test
    fun `gap tumpang-tindih ujung salah - false`() {
        // Issue #1608: lubang di partisi = nol pra-alokasi terbit COMPLETED.
        assertFalse(isSegmentPartitionValid(listOf(seg(0, 0, 49), seg(1, 51, 99)), 100))
        assertFalse(isSegmentPartitionValid(listOf(seg(0, 0, 60), seg(1, 50, 99)), 100))
        assertFalse(isSegmentPartitionValid(listOf(seg(0, 5, 99)), 100))
        assertFalse(isSegmentPartitionValid(listOf(seg(0, 0, 98)), 100))
        assertFalse(isSegmentPartitionValid(listOf(seg(0, 0, 100)), 100))
        assertFalse(isSegmentPartitionValid(listOf(seg(0, 0, Long.MAX_VALUE), seg(1, 50, 99)), 100))
        assertFalse(isSegmentPartitionValid(listOf(seg(0, 0, 49), seg(1, 49, 99)), 100))
    }

    @Test
    fun `kosong dan total tak diketahui - false`() {
        assertFalse(isSegmentPartitionValid(emptyList(), 100))
        assertFalse(isSegmentPartitionValid(listOf(seg(0, 0, 99)), 0))
        assertFalse(isSegmentPartitionValid(listOf(seg(0, 0, 99)), -1))
        assertFalse(isSegmentPartitionValid(listOf(seg(0, -1, 99)), 100))
        assertFalse(isSegmentPartitionValid(listOf(seg(0, 50, 49)), 100))
    }
}
