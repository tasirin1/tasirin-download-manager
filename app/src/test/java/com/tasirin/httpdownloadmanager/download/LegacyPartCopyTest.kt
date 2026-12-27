package com.tasirin.httpdownloadmanager.download

import java.io.ByteArrayInputStream
import java.io.File
import java.io.RandomAccessFile
import org.junit.Assert.assertEquals
import org.junit.Test

/** Salinan part warisan ke berkas tunggal (issue #1853): hanya byte yang
 *  benar-benar tersalin yang dihitung. */
class LegacyPartCopyTest {

    private fun copyFrom(bytes: ByteArray, keep: Long, bufSize: Int = 4): Pair<Long, ByteArray> {
        val target = File.createTempFile("legacy-part", ".bin").apply { deleteOnExit() }
        val copied = RandomAccessFile(target, "rw").use { raf ->
            copyLegacyPartBytes(ByteArrayInputStream(bytes), raf, keep, ByteArray(bufSize))
        }
        return copied to target.readBytes()
    }

    @Test
    fun `utuh - seluruh keep tersalin`() {
        val (copied, out) = copyFrom(byteArrayOf(1, 2, 3, 4, 5, 6), keep = 6)
        assertEquals(6L, copied)
        assertEquals(listOf<Byte>(1, 2, 3, 4, 5, 6), out.toList())
    }

    @Test
    fun `terputus dini - hanya byte yang terbaca yang dihitung`() {
        // Part terpangkas: hanya 3 byte tersedia padahal keep 6.
        val (copied, out) = copyFrom(byteArrayOf(7, 8, 9), keep = 6)
        assertEquals(3L, copied)
        assertEquals(listOf<Byte>(7, 8, 9), out.toList())
    }

    @Test
    fun `kosong - nol tersalin`() {
        val (copied, out) = copyFrom(byteArrayOf(), keep = 6)
        assertEquals(0L, copied)
        assertEquals(0, out.size)
    }

    @Test
    fun `keep nol - tidak membaca apa pun`() {
        val (copied, out) = copyFrom(byteArrayOf(1, 2, 3), keep = 0)
        assertEquals(0L, copied)
        assertEquals(0, out.size)
    }

    @Test
    fun `part hilang sesudah migrasi - catatan dipertahankan bila tunggal berukuran penuh (issue 3048)`() {
        // Ekspektasi dibuktikan port Python 1:1
        // (audit-dm-20261227-2/port-download-maraton10.py).
        assertEquals(700L, legacyMissingPartDownloaded(700, unifiedSizedBefore = true))
        assertEquals(0L, legacyMissingPartDownloaded(700, unifiedSizedBefore = false))
    }
}
