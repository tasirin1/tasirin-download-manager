package com.tasirin.httpdownloadmanager.download

import org.junit.Assert.assertEquals
import org.junit.Test

class NetworkPauseCyclesTest {

    @Test
    fun `jeda pertama tanpa progres - siklus 1`() {
        assertEquals(1, nextNetworkPauseCycles(0, 0, 0))
    }

    @Test
    fun `jeda berulang tanpa progres - siklus naik`() {
        assertEquals(2, nextNetworkPauseCycles(0, 0, 1))
        assertEquals(3, nextNetworkPauseCycles(50_000, 50_000, 2))
        assertEquals(4, nextNetworkPauseCycles(50_000, 50_000, 3))
    }

    @Test
    fun `progres nyata antar jeda - hitungan dibuka baru`() {
        // Unduhan besar di jaringan berkedip: byte bertambah sejak jeda
        // terakhir -> siklus kembali 1, tak pernah mencapai batas.
        assertEquals(1, nextNetworkPauseCycles(80_000_000, 50_000_000, 3))
        assertEquals(1, nextNetworkPauseCycles(1, 0, 3))
    }

    @Test
    fun `byte menyusut sesudah partial dibuang - dihitung tanpa progres`() {
        // bytesDownloaded turun (mis. partial dibuang saat pindah mirror)
        // bukan progres: siklus naik, bukan direset.
        assertEquals(3, nextNetworkPauseCycles(0, 50_000, 2))
    }

    @Test
    fun `batas siklus - 3 siklus lalu FAILED pada yang ke-4`() {
        // Simulasi cabang PAUSED handleFailure: host mati permanen (0 byte
        // tiap siklus) -> siklus 1,2,3 PAUSED; siklus 4 > MAX -> FAILED.
        assertEquals(3, DownloadEngine.MAX_NETWORK_PAUSE_CYCLES)
        var cycles = 0
        var bytes = 0L
        repeat(3) {
            cycles = nextNetworkPauseCycles(bytes, bytes, cycles)
            assert(cycles <= DownloadEngine.MAX_NETWORK_PAUSE_CYCLES) { "siklus $cycles harus PAUSED" }
        }
        cycles = nextNetworkPauseCycles(bytes, bytes, cycles)
        assert(cycles > DownloadEngine.MAX_NETWORK_PAUSE_CYCLES) { "siklus $cycles harus FAILED" }
    }

    @Test
    fun `progres di tengah rangkaian zombie - hitungan direset`() {
        // Siklus 1,2 tanpa progres, lalu satu siklus berprogres (byte
        // naik) -> kembali 1; butuh 3 jeda tanpa progres lagi sebelum FAILED.
        var cycles = nextNetworkPauseCycles(0, 0, 0) // 1
        cycles = nextNetworkPauseCycles(0, 0, cycles) // 2
        cycles = nextNetworkPauseCycles(10_000, 0, cycles) // progres -> 1
        assertEquals(1, cycles)
        cycles = nextNetworkPauseCycles(10_000, 10_000, cycles) // 2
        cycles = nextNetworkPauseCycles(10_000, 10_000, cycles) // 3
        assertEquals(3, cycles)
        assert(cycles <= DownloadEngine.MAX_NETWORK_PAUSE_CYCLES)
        cycles = nextNetworkPauseCycles(10_000, 10_000, cycles) // 4 -> FAILED
        assert(cycles > DownloadEngine.MAX_NETWORK_PAUSE_CYCLES)
    }
}
