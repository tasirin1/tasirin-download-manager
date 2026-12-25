package com.tasirin.httpdownloadmanager.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SpeedOptionsTest {

    @Test
    fun `daftar opsi tidak kosong dan 0 berarti tanpa batas`() {
        assertTrue(SpeedOptions.SPEED_KBPS.isNotEmpty())
        assertEquals(0, SpeedOptions.SPEED_KBPS.first())
    }

    @Test
    fun `simpan limit priority tak menimpa field tak disentuh`() {
        // Ekspektasi port Python 1:1 port-2889.py (7 kasus OK,
        // issue #2889). Snapshot: speed idx2=256, prio idx1=0.
        val prio = intArrayOf(-1, 0, 1)
        fun resolve(
            selSpeed: Int, freshSpeed: Int?,
            selPrio: Int, freshPrio: Int?,
            initSpeed: Int = 2, snapSpeed: Int = 256
        ) = SpeedOptions.resolveLimitPrioritySave(
            initSpeed, selSpeed, snapSpeed, freshSpeed,
            1, selPrio, prio, 0, freshPrio
        )
        // Tak disentuh: perubahan remote utuh dua-duanya.
        assertEquals(5120 to 1, resolve(2, 5120, 1, 1))
        // Prioritas disentuh: limit remote tetap utuh.
        assertEquals(5120 to 1, resolve(2, 5120, 2, 1))
        // Limit disentuh: prioritas remote tetap utuh.
        assertEquals(512 to -1, resolve(3, 5120, 1, -1))
        // Item hilang dari engine: snapshot.
        assertEquals(256 to 0, resolve(2, null, 1, null))
        // Opsi custom tak disentuh: nilai segar custom.
        assertEquals(
            777 to 0,
            resolve(7, 777, 1, 0, initSpeed = 7, snapSpeed = 999)
        )
        assertEquals(
            0 to 0,
            resolve(0, 777, 1, 0, initSpeed = 7, snapSpeed = 999)
        )
        // Seleksi tak sah: nilai segar.
        assertEquals(5120 to 1, resolve(-1, 5120, -1, 1))
    }

    @Test
    fun `opsi terurut naik agar spinner konsisten`() {
        val opts = SpeedOptions.SPEED_KBPS
        assertEquals(opts.sortedArray().toList(), opts.toList())
    }
}
