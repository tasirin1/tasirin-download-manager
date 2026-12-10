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
}
