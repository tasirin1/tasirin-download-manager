package com.tasirin.httpdownloadmanager.remote

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class ProbePoolTest {

    /** Cerminan pola pemanggil probe (probeGalleryDuration #783):
     *  submit ke pool hidup, tunggu sampai deadline, batalkan bila
     *  timeout — tugas yang menggantung di MMR natif mengabaikan
     *  interupsi, jadi pool-lah yang harus diganti, bukan tugasnya
     *  yang dipaksa berhenti. */
    private fun <T> runProbeWithDeadline(pool: ProbePool, timeoutMs: Long, block: () -> T): T? {
        return try {
            val future = pool.liveExecutor().submit<T> { block() }
            try {
                future.get(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)
            } catch (_: java.util.concurrent.TimeoutException) {
                future.cancel(true)
                null
            } catch (_: java.util.concurrent.ExecutionException) {
                null
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                null
            }
        } catch (_: Exception) { null }
    }

    /** Tugas yang menggantung di MMR natif (di sini ditiru loop yang
     *  mengabaikan interupsi, seperti MMR): cancel(true) menginterupsi,
     *  tetapi tugas terus menggantung sampai batas tiruannya habis. */
    private fun hangLikeNativeMmr(): Int {
        val end = System.nanoTime() + 30_000_000_000L
        while (System.nanoTime() < end) {
            try {
                Thread.sleep(100L)
            } catch (_: InterruptedException) {
                // Abaikan, seperti MMR natif — lanjut menggantung.
            }
        }
        return 1
    }

    @Test
    fun `vonis pool menggantung hanya bila semua thread sibuk melewati ambang`() {
        // Issue #2071 (pola #1922): predikat murni di balik penggantian
        // pool — satu thread sibuk saja bukan bukti menggantung, probe
        // sehat memang memakai satu slot penuh sampai selesai.
        assertTrue(isProbePoolStuck(3, 6_000L, PROBE_STUCK_MS))
        assertTrue(isProbePoolStuck(3, 60_000L, PROBE_STUCK_MS))
        assertFalse(isProbePoolStuck(2, 60_000L, PROBE_STUCK_MS))
        assertFalse(isProbePoolStuck(3, 5_999L, PROBE_STUCK_MS))
        assertFalse(isProbePoolStuck(0, 0L, PROBE_STUCK_MS))
        // Ambang = 2x anggaran probe galeri (3 detik, issue #783).
        assertEquals(6_000L, PROBE_STUCK_MS)
    }

    @Test
    fun `umur tugas berjalan tertua dihitung dari cap mulai`() {
        // Issue #2071 (pola #1922): -1 bila tak ada tugas berjalan,
        // yang tertua menang.
        val now = 10_000_000_000L
        assertEquals(-1L, oldestProbeRunningMs(emptyList(), now))
        assertEquals(500L, oldestProbeRunningMs(listOf(now - 500_000_000L), now))
        val tiga = listOf(now - 500_000_000L, now - 2_000_000_000L, now - 100_000_000L)
        assertEquals(2_000L, oldestProbeRunningMs(tiga, now))
    }

    @Test
    fun `pool pensiun pulih hanya bila tak ada tugas berjalan antre atau tercatat`() {
        // Issue #2071 (pola #1952): predikat murni di balik pemakaian
        // ulang generasi pensiun — satu tugas tersisa saja (berjalan,
        // antre, atau cap startedAt yang belum dibersihkan) berarti
        // pool belum pulih.
        assertTrue(isProbePoolRecovered(0, 0, 0))
        assertFalse(isProbePoolRecovered(1, 0, 0))
        assertFalse(isProbePoolRecovered(0, 1, 0))
        assertFalse(isProbePoolRecovered(0, 0, 1))
        assertFalse(isProbePoolRecovered(3, 8, 3))
        assertEquals(2, PROBE_MAX_RETIRED_POOLS)
        // isRecovered() pada executor menganggur: tak ada tugas berjalan,
        // antre, maupun cap tercatat — benar-benar pulih.
        val idle = newProbeExecutor()
        try {
            assertTrue(idle.isRecovered())
        } finally {
            idle.shutdownNow()
        }
    }

    @Test
    fun `pool probe yang menggantung diganti - probe berikut lolos`() {
        // Issue #2071: inti perbaikan — 3 probe yang menggantung di MMR
        // natif tidak boleh menghabiskan durasi galeri selamanya; probe
        // berikut harus lolos lewat pool pengganti yang segar. Jalur yang
        // dilalui tes ini: liveExecutor() -> replaceIfCurrent() (pool
        // diganti), pool baru lewat newProbeExecutor(), dan
        // beforeExecute()/afterExecute() tugas cepat di pool pengganti.
        val pool = ProbePool(stuckAfterMs = 200L)
        repeat(PROBE_THREADS) {
            val start = System.nanoTime()
            val result = runProbeWithDeadline(pool, timeoutMs = 100L) { hangLikeNativeMmr() }
            val elapsedMs = (System.nanoTime() - start) / 1_000_000
            assertNull(result)
            assertTrue("pemanggil kembali sesudah deadline, bukan sesudah block: ${elapsedMs}ms", elapsedMs < 5_000L)
        }
        // Ketiga thread pool pertama kini menggantung melewati ambang 200ms,
        // tetapi penggantian baru terpicu saat liveExecutor() dipanggil
        // (kontrak lazy, pola #1922): saat submit probe ke-3 baru 2 thread
        // aktif, jadi vonis gantung belum terpenuhi, dan sesudah loop tak
        // ada lagi pemanggilan liveExecutor() sebelum asersi — panggil
        // eksplisit di sini supaya generasi lama dipensiunkan dulu.
        // (Pola yang sama dipakai tes penggantian-dibatasi di bawah.)
        pool.liveExecutor()
        assertEquals(1, pool.retiredCount())
        // Probe berikut harus lolos lewat pool pengganti, bukan null selamanya.
        assertEquals(7, runProbeWithDeadline(pool, timeoutMs = 2_000L) { 7 })
    }

    @Test
    fun `penggantian pool dibatasi - generasi yatim tak tumbuh tanpa batas`() {
        // Issue #2071 (pola #1952): inti perbaikan — tiap batch 3 probe
        // menggantung dulu menambah 3 thread daemon yatim tanpa batas
        // (pool lama tak pernah dihitung). Dengan maxRetiredPools = 1,
        // penggantian kedua ditolak: liveExecutor mengembalikan pool yang
        // sama dan request gagal cepat (null), bukan membuat pool ketiga.
        val pool = ProbePool(stuckAfterMs = 200L, maxRetiredPools = 1)
        repeat(PROBE_THREADS) {
            val result = runProbeWithDeadline(pool, timeoutMs = 100L) { hangLikeNativeMmr() }
            assertNull(result)
        }
        // Generasi pertama diganti sekali dan kini pensiun (1 = batas).
        val gen1 = pool.liveExecutor()
        assertEquals(1, pool.retiredCount())
        // Gantung ketiga thread generasi pengganti juga.
        repeat(PROBE_THREADS) {
            val result = runProbeWithDeadline(pool, timeoutMs = 100L) { hangLikeNativeMmr() }
            assertNull(result)
        }
        // Batas tercapai dan semua pensiun masih menggantung: penggantian
        // ditolak — pool yang sama, bukan pool baru; pensiun tetap 1.
        assertSame(gen1, pool.liveExecutor())
        assertEquals(1, pool.retiredCount())
        // Request berikut gagal cepat (null sesudah deadline), bukan
        // menambah thread baru.
        val start = System.nanoTime()
        assertNull(runProbeWithDeadline(pool, timeoutMs = 2_000L) { 7 })
        val elapsedMs = (System.nanoTime() - start) / 1_000_000
        assertTrue("gagal cepat sesudah deadline, bukan sesudah block: ${elapsedMs}ms", elapsedMs < 5_000L)
    }
}
