package com.tasirin.httpdownloadmanager.remote

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ServerThumbnailTest {

    @Test
    fun `prune thumbs hanya membuang di luar 300 terbaru atau 7 hari`() {
        // Issue #1599: kebijakan pemangkasan — peringkat + umur.
        val now = 1_000_000_000L
        val day = 24L * 60 * 60 * 1000
        fun f(name: String, ageDays: Long) =
            java.io.File(name) to (now - ageDays * day)
        // keep 3, maxAge 2 hari: tepat 2 hari TIDAK lebih tua (batas
        // eksklusif, sama seperti kode lama: now - modified > maxAge).
        val files = listOf(f("a", 0), f("b", 1), f("c", 2), f("d", 3), f("e", 4))
        assertEquals(
            listOf(java.io.File("d"), java.io.File("e")),
            thumbPruneVictims(files, now, keep = 3, maxAgeMs = 2 * day)
        )
        // Hanya peringkat yang bicara (semua baru): di luar keep dibuang.
        assertEquals(
            listOf(java.io.File("c"), java.io.File("d"), java.io.File("e")),
            thumbPruneVictims(files, now, keep = 2, maxAgeMs = 365 * day)
        )
        // Hanya umur yang bicara (keep besar): yang tua dibuang.
        assertEquals(
            listOf(java.io.File("d"), java.io.File("e")),
            thumbPruneVictims(files, now, keep = 99, maxAgeMs = 2 * day)
        )
        assertEquals(emptyList<java.io.File>(), thumbPruneVictims(emptyList(), now))
        // Default: 300 terbaru / 7 hari.
        assertEquals(300, THUMB_CACHE_KEEP)
        assertEquals(7 * day, THUMB_CACHE_MAX_AGE_MS)
    }

    @Test
    fun `oom thumbnail tidak dicatat sebagai kegagalan permanen`() {
        // Issue #1584: OOM = tekanan memori sesaat, bukan video korup.
        // Hanya gagal decode permanen pada berkas diam yang dicatat
        // (aturan #1419 untuk berkas bertumbuh tetap berlaku).
        assertTrue(shouldRecordThumbFailure(ThumbDecode.Failed, growing = false))
        assertFalse(shouldRecordThumbFailure(ThumbDecode.Failed, growing = true))
        assertFalse(shouldRecordThumbFailure(ThumbDecode.OutOfMemory, growing = false))
        assertFalse(shouldRecordThumbFailure(ThumbDecode.OutOfMemory, growing = true))
    }

    @Test
    fun `kegagalan thumbnail masih dalam TTL - tidak dicoba ulang`() {
        val ttl = 30L * 60 * 1000
        val now = System.currentTimeMillis()
        assertTrue(isThumbFailureFresh(now - 1000, now, ttl))
        assertTrue(isThumbFailureFresh(now - ttl + 1, now, ttl))
    }

    @Test
    fun `cap segar berarti masih bertumbuh`() {
        val now = 1_000_000L
        // #418: mtime dalam jendela 20 dtk (termasuk sedikit di masa
        // depan karena jam tak sinkron) = bertumbuh; di luar = diam.
        // #440: masa depan hanya ditoleransi sampai batas skew 60 dtk —
        // mtime jauh di masa depan adalah cap salah, bukan pertumbuhan.
        assertTrue(isThumbStampGrowing("${now - 5_000}:100", now))
        assertTrue(isThumbStampGrowing("${now + 5_000}:100", now))
        assertTrue(isThumbStampGrowing("${now + 30_000}:100", now))
        assertFalse(isThumbStampGrowing("${now + 120_000}:100", now))
        assertFalse(isThumbStampGrowing("${now + 86_400_000}:100", now))
        assertFalse(isThumbStampGrowing("${now - 25_000}:100", now))
        assertFalse(isThumbStampGrowing("", now))
        assertFalse(isThumbStampGrowing("bukan-angka:100", now))
    }

    @Test
    fun `kegagalan thumbnail kedaluwarsa - boleh dicoba ulang`() {
        val ttl = 30L * 60 * 1000
        val now = System.currentTimeMillis()
        assertFalse(isThumbFailureFresh(now - ttl, now, ttl))
        assertFalse(isThumbFailureFresh(now - ttl - 5000, now, ttl))
        assertFalse(isThumbFailureFresh(0, now, ttl))
    }

    @Test
    fun `stempel kegagalan di masa depan tidak segar`() {
        // Issue #1389; nilai harapan dibuktikan port Python 1:1
        // (maraton 12, port-1389). Jam mundur sesudah stempel ditulis
        // tak boleh menahan percobaan ulang.
        val ttl = 30L * 60 * 1000
        val now = 10_000_000L
        assertFalse(isThumbFailureFresh(now + 1, now, ttl))
        assertFalse(isThumbFailureFresh(now + 60_000, now, ttl))
        assertFalse(isThumbFailureFresh(now + 86_400_000, now, ttl))
        assertTrue(isThumbFailureFresh(now, now, ttl))
    }
}
