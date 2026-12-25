package com.tasirin.httpdownloadmanager.util

import com.tasirin.httpdownloadmanager.SourceLocator

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Logika murni unduh update langsung (keputusan owner
 *  2026-12-25); ekspektasi dibuktikan port Python 1:1
 *  port_update_download.py (22 kasus OK). */
class UpdateDownloadTest {

    @Test
    fun `redirect hanya host asset github https`() {
        assertTrue(
            UpdateDownload.isAllowedRedirectUrl(
                "https://github.com/tasirin1/x/releases/download/v1/a.apk"
            )
        )
        assertTrue(
            UpdateDownload.isAllowedRedirectUrl(
                "https://objects.githubusercontent.com/" +
                    "github-production-release-asset/1/a?sig=x"
            )
        )
        assertTrue(
            UpdateDownload.isAllowedRedirectUrl(
                "https://release-assets.githubusercontent.com/a"
            )
        )
        assertFalse(
            UpdateDownload.isAllowedRedirectUrl("https://evil.example/a.apk")
        )
        assertFalse(
            UpdateDownload.isAllowedRedirectUrl(
                "http://objects.githubusercontent.com/a"
            )
        )
        assertFalse(
            UpdateDownload.isAllowedRedirectUrl(
                "https://x@objects.githubusercontent.com/a"
            )
        )
        assertFalse(
            UpdateDownload.isAllowedRedirectUrl(
                "https://objects.githubusercontent.com:8443/a"
            )
        )
        assertFalse(
            UpdateDownload.isAllowedRedirectUrl(
                "https://objects.githubusercontent.com\\@evil.example/a"
            )
        )
    }

    @Test
    fun `ukuran unduhan wajib persis dan tak diketahui gagal`() {
        // Ekspektasi port Python 1:1 port-2633.py (14 kasus OK).
        assertEquals(
            100L, UpdateDownload.effectiveExpectedSize(100, 100)
        )
        assertEquals(
            100L, UpdateDownload.effectiveExpectedSize(100, 90)
        )
        assertEquals(90L, UpdateDownload.effectiveExpectedSize(0, 90))
        assertEquals(90L, UpdateDownload.effectiveExpectedSize(-1, 90))
        assertEquals(0L, UpdateDownload.effectiveExpectedSize(0, 0))
        assertEquals(0L, UpdateDownload.effectiveExpectedSize(0, -1))
        assertTrue(UpdateDownload.isDownloadSizeOk(100, 100))
        assertFalse(UpdateDownload.isDownloadSizeOk(99, 100))
        assertFalse(UpdateDownload.isDownloadSizeOk(101, 100))
        // Ukuran tak diketahui tak lagi meloloskan apa pun.
        assertFalse(UpdateDownload.isDownloadSizeOk(100, 0))
        assertFalse(UpdateDownload.isDownloadSizeOk(0, 0))
        assertFalse(UpdateDownload.isDownloadSizeOk(0, 100))
        assertTrue(
            UpdateDownload.isDownloadSizeOk(
                UpdateDownload.MAX_APK_BYTES,
                UpdateDownload.MAX_APK_BYTES
            )
        )
        assertFalse(
            UpdateDownload.isDownloadSizeOk(
                UpdateDownload.MAX_APK_BYTES + 1,
                UpdateDownload.MAX_APK_BYTES + 1
            )
        )
    }

    @Test
    fun `sidik sertifikat lineage rotasi diterima multi persis`() {
        // Ekspektasi port Python 1:1 port-2690.py (9 kasus OK).
        assertTrue(
            UpdateDownload.certDigestsMatch(setOf("aa"), setOf("aa"))
        )
        assertFalse(
            UpdateDownload.certDigestsMatch(setOf("aa"), setOf("bb"))
        )
        assertFalse(
            UpdateDownload.certDigestsMatch(emptySet(), setOf("aa"))
        )
        assertTrue(
            UpdateDownload.certDigestsMatch(
                setOf("aa", "bb"), setOf("bb", "aa")
            )
        )
        // Lompatan rotasi pertama: lineage arsip memuat kunci lama.
        assertTrue(
            UpdateDownload.certDigestsMatch(
                setOf("aa", "bb"), setOf("aa")
            )
        )
        assertFalse(
            UpdateDownload.certDigestsMatch(
                setOf("aa"), setOf("aa", "bb")
            )
        )
        assertFalse(
            UpdateDownload.certDigestsMatch(setOf("aa"), emptySet())
        )
        // Multi-penandatangan tetap wajib sama persis.
        assertTrue(
            UpdateDownload.certDigestsMatch(
                setOf("aa", "bb"), setOf("bb", "aa"),
                archiveMultipleSigners = true,
                installedMultipleSigners = true
            )
        )
        assertFalse(
            UpdateDownload.certDigestsMatch(
                setOf("aa", "bb"), setOf("aa"),
                archiveMultipleSigners = true
            )
        )
        assertFalse(
            UpdateDownload.certDigestsMatch(
                setOf("aa"), setOf("aa", "bb"),
                installedMultipleSigners = true
            )
        )
    }

    @Test
    fun `gerbang single-flight menolak unduhan kedua`() {
        // Ekspektasi port Python 1:1 port-2628.py (9 kasus OK).
        val gate = UpdateDownload.SingleFlightGate()
        assertFalse(gate.isBusy)
        assertTrue(gate.tryAcquire())
        assertTrue(gate.isBusy)
        assertFalse(gate.tryAcquire())
        assertFalse(gate.tryAcquire())
        gate.release()
        assertFalse(gate.isBusy)
        assertTrue(gate.tryAcquire())
        gate.release()
        gate.release()
        assertTrue(gate.tryAcquire())
        gate.release()
    }

    @Test
    fun `batal selama verifikasi menang atas vonis apa pun`() {
        // Ekspektasi port Python 1:1 port-2632.py (4 kasus OK).
        assertNull(UpdateDownload.verdictAfterVerify(false, null))
        assertEquals(
            UpdateDownload.Result.Failed("signature mismatch"),
            UpdateDownload.verdictAfterVerify(false, "signature mismatch")
        )
        assertEquals(
            UpdateDownload.Result.Cancelled,
            UpdateDownload.verdictAfterVerify(true, null)
        )
        assertEquals(
            UpdateDownload.Result.Cancelled,
            UpdateDownload.verdictAfterVerify(true, "signature mismatch")
        )
    }

    @Test
    fun `deadline total dan stall memutus drip`() {
        // Ekspektasi port Python 1:1 port-2688.py (11 kasus OK).
        assertEquals(300_000L, UpdateDownload.downloadDeadlineMs(0))
        assertEquals(
            300_000L, UpdateDownload.downloadDeadlineMs(1024L * 1024)
        )
        assertEquals(
            1_024_000L,
            UpdateDownload.downloadDeadlineMs(16L * 1024 * 1024)
        )
        assertEquals(
            1_500_000L,
            UpdateDownload.downloadDeadlineMs(200L * 1024 * 1024)
        )
        assertEquals(300_000L, UpdateDownload.downloadDeadlineMs(-5))
        assertFalse(UpdateDownload.isDownloadStalled(89_999, 0))
        assertTrue(UpdateDownload.isDownloadStalled(90_000, 0))
        assertTrue(UpdateDownload.isDownloadStalled(90_000, 3))
        assertTrue(
            UpdateDownload.isDownloadStalled(90_000, 16L * 1024 - 1)
        )
        assertFalse(
            UpdateDownload.isDownloadStalled(90_000, 16L * 1024)
        )
        assertFalse(
            UpdateDownload.isDownloadStalled(600_000, 1024L * 1024)
        )
    }

    @Test
    fun `watchdog header dibatasi sembilan puluh detik dan sisa deadline`() {
        // Ekspektasi port Python 1:1 port-2758.py (7 kasus OK).
        assertEquals(90_000L, UpdateDownload.headerWatchdogDelayMs(0, 0))
        assertEquals(
            50_000L, UpdateDownload.headerWatchdogDelayMs(250_000, 0)
        )
        assertEquals(1L, UpdateDownload.headerWatchdogDelayMs(300_000, 0))
        assertEquals(1L, UpdateDownload.headerWatchdogDelayMs(400_000, 0))
        assertEquals(
            90_000L,
            UpdateDownload.headerWatchdogDelayMs(0, 200L * 1024 * 1024)
        )
        assertEquals(
            50_000L,
            UpdateDownload.headerWatchdogDelayMs(
                1_450_000, 200L * 1024 * 1024
            )
        )
        assertEquals(90_000L, UpdateDownload.headerWatchdogDelayMs(-5, 0))
    }

    @Test
    fun `watchdog cas satu pemenang dan badan cek ikut deadline`() {
        // Issue #2824: cek-lalu-disconnect lama tak atomik
        // terhadap penghenti, dan watchdog cek update berhenti
        // sesudah header sehingga read badan bisa melewati
        // deadline. CAS + watchdog sampai badan selesai.
        val dl = SourceLocator.findSource(
            "src/main/java/com/tasirin/httpdownloadmanager/" +
                "util/UpdateDownload.kt"
        )?.readText()
        assertTrue("UpdateDownload.kt tidak ditemukan", dl != null)
        assertTrue(dl!!.contains("state.compareAndSet(0, 1)"))
        assertTrue(!dl.contains("if (!done.get())"))
        val up = SourceLocator.findSource(
            "src/main/java/com/tasirin/httpdownloadmanager/" +
                "util/Updater.kt"
        )?.readText()
        assertTrue("Updater.kt tidak ditemukan", up != null)
        val get = up!!.substring(up.indexOf("private fun get("))
        assertTrue(
            get.indexOf("conn.responseCode") <
                get.indexOf("stopWatchdog()")
        )
        assertTrue(
            get.contains(
                "conn.readTimeout = checkTimeoutMs(deadlineMs - nowMs())"
            )
        )
    }

    @Test
    fun `watchdog header satu pemenang cas stop atau fire`() {
        // Issue #2844: stop yang menang menjamin watchdog tak
        // memutus sesudah header tiba; watchdog yang menang
        // dilaporkan fungsi stop itu sendiri.
        fun fakeConn(disconnected: java.util.concurrent.atomic.AtomicBoolean) =
            object : java.net.HttpURLConnection(
                java.net.URL("https://example.com/")
            ) {
                override fun disconnect() { disconnected.set(true) }
                override fun connect() {}
                override fun usingProxy(): Boolean = false
            }
        val disconnected1 =
            java.util.concurrent.atomic.AtomicBoolean(false)
        val stopFirst = UpdateDownload.disconnectAfter(
            fakeConn(disconnected1), 60_000L
        )
        assertFalse(stopFirst())
        Thread.sleep(50L)
        assertFalse(disconnected1.get())
        val disconnected2 =
            java.util.concurrent.atomic.AtomicBoolean(false)
        val fired = java.util.concurrent.atomic.AtomicBoolean(false)
        val stopLate = UpdateDownload.disconnectAfter(
            fakeConn(disconnected2), 30L
        ) { fired.set(true) }
        Thread.sleep(300L)
        assertTrue(fired.get())
        assertTrue(disconnected2.get())
        assertTrue(stopLate())
    }

    @Test
    fun `hanya redirect bertarget yang menuntut Location`() {
        for (code in listOf(301, 302, 303, 307, 308)) {
            assertTrue(UpdateDownload.isTargetRedirectCode(code))
        }
        for (code in listOf(200, 300, 304, 305, 306, 404)) {
            assertFalse(UpdateDownload.isTargetRedirectCode(code))
        }
    }

    @Test
    fun `persen progres terkurung nol sampai seratus`() {
        assertEquals(25, UpdateDownload.percentOf(50, 200))
        assertEquals(100, UpdateDownload.percentOf(300, 200))
        assertEquals(0, UpdateDownload.percentOf(10, 0))
        assertEquals(0, UpdateDownload.percentOf(0, 200))
    }

    @Test
    fun `kunci folder updates menolak pihak kedua`() {
        // Issue #2693: selagi satu pihak memegang kunci folder,
        // pihak lain tak boleh menyapu/menghapus isinya.
        val held = CountDownLatch(1)
        val release = CountDownLatch(1)
        val owner = Thread {
            UpdateDownload.tryWithUpdatesDirLock {
                held.countDown()
                release.await(5, TimeUnit.SECONDS)
            }
        }
        owner.start()
        assertTrue(held.await(5, TimeUnit.SECONDS))
        assertNull(UpdateDownload.tryWithUpdatesDirLock { "sapu" })
        release.countDown()
        owner.join(5_000)
        assertEquals(
            "sapu", UpdateDownload.tryWithUpdatesDirLock { "sapu" }
        )
    }
}
