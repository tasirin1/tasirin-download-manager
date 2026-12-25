package com.tasirin.httpdownloadmanager.download

import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress

/** Resolve DNS berbatas waktu di jalur konek (issue #2170). */
class DnsResolveTimeoutTest {

    @Test
    fun `lookup cepat mengembalikan alamat`() {
        // localhost ter-resolve lewat /etc/hosts, tanpa jaringan.
        val addrs = resolveWithTimeout("localhost", timeoutMs = 5_000)
        assertTrue(addrs != null && addrs.isNotEmpty())
    }

    @Test
    fun `lookup menggantung kembali null sesudah timeout, bukan menunggu lookup`() {
        val start = System.currentTimeMillis()
        val addrs = resolveWithTimeout(
            "example.com",
            timeoutMs = 100,
            lookup = {
                // Mensimulasikan resolver yang menggantung (DNS mati):
                // tanpa batas, pemanggil menunggu 10 detik penuh ini.
                Thread.sleep(10_000)
                InetAddress.getAllByName("localhost")
            }
        )
        val elapsed = System.currentTimeMillis() - start
        assertNull(addrs)
        assertTrue(
            "resolve menggantung harus kembali ~100ms, nyatanya ${elapsed}ms",
            elapsed < 5_000
        )
    }

    @Test
    fun `lookup gagal mengembalikan null`() {
        val addrs = resolveWithTimeout(
            "example.com",
            timeoutMs = 5_000,
            lookup = { throw java.io.IOException("boom") }
        )
        assertNull(addrs)
    }

    @Test
    fun `timeout nol atau negatif tak menunggu selamanya`() {
        // join(0) = tunggu selamanya: timeout non-positif wajib dijepit,
        // bukan membuka lagi jendela tak berbatas.
        val start = System.currentTimeMillis()
        val addrs = resolveWithTimeout(
            "example.com",
            timeoutMs = 0,
            lookup = {
                Thread.sleep(10_000)
                InetAddress.getAllByName("localhost")
            }
        )
        val elapsed = System.currentTimeMillis() - start
        assertNull(addrs)
        assertTrue(
            "timeout 0 harus kembali segera, nyatanya ${elapsed}ms",
            elapsed < 5_000
        )
    }

    @Test
    fun `gerbang penuh - resolve berikutnya gagal-cepat tanpa thread baru (issue 2455)`() {
        // Cap 1: lookup pertama menggantung memegang satu-satunya izin
        // walau pemanggilnya sudah timeout — resolve kedua wajib
        // kembali null segera, bukan menelurkan thread menggantung
        // berikutnya. Sesudah lookup pertama selesai, gerbang terbuka.
        val gate = DnsResolveGate(1)
        val started = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val first = resolveWithTimeout(
            "example.com",
            timeoutMs = 100,
            lookup = {
                started.countDown()
                // Resolver sistem mengabaikan interrupt (issue #2455):
                // tunggu sampai dilepas, interupsi timeout tak membebaskan.
                var released = false
                while (!released) {
                    try {
                        released = release.await(10, java.util.concurrent.TimeUnit.SECONDS)
                    } catch (_: InterruptedException) {
                        // abaikan, seperti getAllByName
                    }
                }
                InetAddress.getAllByName("localhost")
            },
            gate = gate
        )
        assertNull(first)
        assertTrue(started.await(5, java.util.concurrent.TimeUnit.SECONDS))
        val start = System.currentTimeMillis()
        val second = resolveWithTimeout(
            "example.com",
            timeoutMs = 5_000,
            lookup = { InetAddress.getAllByName("localhost") },
            gate = gate
        )
        assertNull(second)
        assertTrue(
            "gerbang penuh harus gagal-cepat, nyatanya ${System.currentTimeMillis() - start}ms",
            System.currentTimeMillis() - start < 2_000
        )
        release.countDown()
        // Pekerja pertama melepas izin saat lookup-nya selesai.
        var third: Array<InetAddress>? = null
        repeat(50) {
            if (third == null) {
                third = resolveWithTimeout(
                    "localhost",
                    timeoutMs = 5_000,
                    lookup = { InetAddress.getAllByName("localhost") },
                    gate = gate
                )
                if (third == null) Thread.sleep(100)
            }
        }
        assertTrue(third != null && third!!.isNotEmpty())
    }

    @Test
    fun `start thread gagal melepas izin gerbang (issue 2502)`() {
        val gate = DnsResolveGate(1)
        val gagal = resolveWithTimeout(
            "localhost",
            timeoutMs = 5_000,
            lookup = { InetAddress.getAllByName("localhost") },
            gate = gate,
            threadStarter = { throw OutOfMemoryError("tak bisa buat thread") }
        )
        assertNull(gagal)
        // Izin kembali: resolve berikutnya jalan normal.
        val sesudah = resolveWithTimeout(
            "localhost",
            timeoutMs = 5_000,
            lookup = { InetAddress.getAllByName("localhost") },
            gate = gate
        )
        assertTrue(sesudah != null && sesudah.isNotEmpty())
    }
}
