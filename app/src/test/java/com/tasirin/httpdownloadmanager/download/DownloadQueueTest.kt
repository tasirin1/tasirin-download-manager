package com.tasirin.httpdownloadmanager.download

import com.tasirin.httpdownloadmanager.data.DownloadItem
import com.tasirin.httpdownloadmanager.data.DownloadState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DownloadQueueTest {

    private fun item(id: String, priority: Int = 0, totalBytes: Long = 0) = DownloadItem(
        id = id,
        url = "https://example.com/$id",
        fileName = id,
        state = DownloadState.PENDING,
        bytesDownloaded = 0,
        totalBytes = totalBytes,
        priority = priority
    )

    @Test
    fun `prioritas tertinggi didahulukan`() {
        val sorted = listOf(item("a", priority = 1), item("b", priority = 5), item("c", priority = 3))
            .sortedWith(downloadQueueOrder(smallFirst = false))
        assertEquals(listOf("b", "c", "a"), sorted.map { it.id })
    }

    @Test
    fun `smallFirst - file kecil didahulukan`() {
        val sorted = listOf(
            item("big", totalBytes = 500),
            item("small", totalBytes = 10),
            item("mid", totalBytes = 100)
        ).sortedWith(downloadQueueOrder(smallFirst = true))
        assertEquals(listOf("small", "mid", "big"), sorted.map { it.id })
    }

    @Test
    fun `smallFirst - ukuran belum diketahui dimajukan ke akhir`() {
        val sorted = listOf(item("unknown"), item("known", totalBytes = 50))
            .sortedWith(downloadQueueOrder(smallFirst = true))
        assertEquals(listOf("known", "unknown"), sorted.map { it.id })
    }

    @Test
    fun `smallFirst mati - urutan awal dipertahankan (stabil)`() {
        val items = listOf(item("x", totalBytes = 500), item("y", totalBytes = 10), item("z", totalBytes = 100))
        val sorted = items.sortedWith(downloadQueueOrder(smallFirst = false))
        assertEquals(listOf("x", "y", "z"), sorted.map { it.id })
    }

    @Test
    fun `prioritas menang atas smallFirst`() {
        val sorted = listOf(
            item("p1-big", priority = 2, totalBytes = 999),
            item("p0-small", priority = 0, totalBytes = 1)
        ).sortedWith(downloadQueueOrder(smallFirst = true))
        assertEquals(listOf("p1-big", "p0-small"), sorted.map { it.id })
    }

    @Test
    fun `penerus monitor ter-pause menahan probe tick berikutnya (issue 2452)`() {
        val predecessor = item("pred").copy(
            fileName = "file.mp4", state = DownloadState.COMPLETED, monitor = true
        )
        fun successor(state: DownloadState) = item("succ").copy(
            fileName = "file.mp4", state = state, replacesItemId = "pred"
        )
        assertTrue(hasActiveMonitorSuccessor(listOf(predecessor, successor(DownloadState.PAUSED)), predecessor))
        assertTrue(hasActiveMonitorSuccessor(listOf(predecessor, successor(DownloadState.PENDING)), predecessor))
        assertTrue(hasActiveMonitorSuccessor(listOf(predecessor, successor(DownloadState.DOWNLOADING)), predecessor))
        // Penerus terminal tak lagi menahan: monitor boleh mencoba lagi.
        assertFalse(hasActiveMonitorSuccessor(listOf(predecessor, successor(DownloadState.FAILED)), predecessor))
        assertFalse(hasActiveMonitorSuccessor(listOf(predecessor), predecessor))
        // Item bernama sama yang ter-pause tetapi bukan penerus tak menahan.
        val unrelated = item("lain").copy(
            fileName = "file.mp4", state = DownloadState.PAUSED
        )
        assertFalse(hasActiveMonitorSuccessor(listOf(predecessor, unrelated), predecessor))
        // Item bernama sama yang sedang berjalan tetap menahan (perilaku lama).
        val running = unrelated.copy(state = DownloadState.DOWNLOADING)
        assertTrue(hasActiveMonitorSuccessor(listOf(predecessor, running), predecessor))
    }

    @Test
    fun `target monitor divonis ulang sesudah probe (issue 2504)`() {
        val predecessor = item("pred").copy(
            state = DownloadState.COMPLETED, monitor = true
        )
        assertTrue(isMonitorTargetStillValid(predecessor))
        // Dihapus selama probe.
        assertFalse(isMonitorTargetStillValid(null))
        // Monitor dimatikan pengguna selama probe.
        assertFalse(isMonitorTargetStillValid(predecessor.copy(monitor = false)))
        // Status berubah selama probe.
        assertFalse(
            isMonitorTargetStillValid(predecessor.copy(state = DownloadState.FAILED))
        )
    }

    @Test
    fun `klaim nama penerus mengecualikan pendahulu (issue 2662)`() {
        val predecessor = item("pred").copy(
            fileName = "file.mp4", state = DownloadState.COMPLETED
        )
        val successor = item("succ").copy(
            fileName = "file.mp4", replacesItemId = "pred"
        )
        // Penerus mengambil alih nama pendahulu: bebas.
        assertFalse(
            isClaimedNameTaken(listOf(predecessor, successor), "succ", "file.mp4")
        )
        // Item ketiga bernama sama tetap membuat nama terpakai.
        val other = item("lain").copy(fileName = "file.mp4")
        assertTrue(
            isClaimedNameTaken(
                listOf(predecessor, successor, other), "succ", "file.mp4"
            )
        )
        // Penerus kedua pendahulu yang sama terhalang penerus pertama.
        val successor2 = item("succ2").copy(
            fileName = "file.mp4", replacesItemId = "pred"
        )
        assertTrue(
            isClaimedNameTaken(
                listOf(predecessor, successor, successor2), "succ2", "file.mp4"
            )
        )
        // Item biasa tanpa pendahulu: nama sama tetap terpakai.
        assertTrue(isClaimedNameTaken(listOf(other, item("a")), "a", "file.mp4"))
        // Nama berbeda bebas; pengklaim tak terdaftar tak dikecualikan.
        assertFalse(
            isClaimedNameTaken(listOf(predecessor, successor), "succ", "lain.mp4")
        )
        assertTrue(isClaimedNameTaken(listOf(predecessor), "x", "file.mp4"))
        // Beda kapital saja tetap terpakai (issue #2930): partial
        // di folder FAT/exFAT adalah berkas yang sama.
        val kapital = item("kap").copy(fileName = "File.MP4")
        assertTrue(
            isClaimedNameTaken(listOf(kapital, item("a")), "a", "file.mp4")
        )
    }

    @Test
    fun `pemulihan nama lama penerus mengecualikan pendahulu (issue 2669)`() {
        val predecessor = item("pred").copy(
            fileName = "file.mp4", state = DownloadState.COMPLETED
        )
        // Sesudah klaim nama disposition, penerus tercatat bernama baru.
        val successor = item("succ").copy(
            fileName = "baru.mp4", replacesItemId = "pred"
        )
        // Rename partial gagal: nama lama sah diambil alih, progres
        // partial dipertahankan (bukan mulai dari nol).
        assertEquals(
            "file.mp4",
            settledClaimedName(
                listOf(predecessor, successor), "succ", "file.mp4", "baru.mp4"
            )
        )
        // Item ketiga bernama sama tetap memaksa nama klaim.
        val other = item("lain").copy(fileName = "file.mp4")
        assertEquals(
            "baru.mp4",
            settledClaimedName(
                listOf(predecessor, successor, other), "succ", "file.mp4", "baru.mp4"
            )
        )
        // Item biasa: nama lama terpakai item lain -> nama klaim.
        assertEquals(
            "baru.mp4",
            settledClaimedName(
                listOf(other, item("a").copy(fileName = "baru.mp4")),
                "a", "file.mp4", "baru.mp4"
            )
        )
    }

    @Test
    fun `rotasi tick monitor tak membuat ekor kelaparan (issue 2663)`() {
        assertEquals(listOf(1, 2, 3, 4), rotateFrom(listOf(1, 2, 3, 4), 0))
        assertEquals(listOf(3, 4, 1, 2), rotateFrom(listOf(1, 2, 3, 4), 2))
        // Kursor di luar rentang (daftar menyusut) dilipat modulo.
        assertEquals(listOf(1, 2, 3, 4), rotateFrom(listOf(1, 2, 3, 4), 4))
        assertEquals(listOf(4, 1, 2, 3), rotateFrom(listOf(1, 2, 3, 4), 7))
        assertEquals(emptyList<Int>(), rotateFrom(emptyList<Int>(), 3))
        assertEquals(listOf(9), rotateFrom(listOf(9), 5))
        // Simulasi: 10 item, anggaran 3 per tick — 4 tick
        // mencakup semuanya, tak ada ekor yang kelaparan.
        var cursor = 0
        val seen = mutableListOf<Int>()
        repeat(4) {
            seen += rotateFrom((0 until 10).toList(), cursor).take(3)
            cursor = (cursor + 3) % 10
        }
        assertEquals((0 until 10).toSet(), seen.toSet())
    }

    @Test
    fun `kursor monitor berbasis identitas item (issue 2671)`() {
        // Item baru masuk kepala: kursor id tetap menunjuk item
        // tertunda yang sama di posisi barunya (indeks lama 2
        // kini menunjuk b, membuat c terlewat).
        assertEquals(
            3,
            monitorStartIndex(listOf("x", "a", "b", "c", "d"), "c", 2)
        )
        // Item sebelum kursor dihapus: posisi baru tetap ketemu.
        assertEquals(1, monitorStartIndex(listOf("b", "c", "d"), "c", 2))
        // Item kursor hilang: fallback indeks dilipat modulo.
        assertEquals(2, monitorStartIndex(listOf("a", "b", "c"), "hilang", 5))
        assertEquals(0, monitorStartIndex(emptyList(), "c", 3))
        assertEquals(0, monitorStartIndex(listOf("a"), null, 0))
    }
}
