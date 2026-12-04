package com.tasirin.httpdownloadmanager.util

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Issue #1686: SSLContext dulu di-cache selamanya — perubahan trust
 *  store sistem (mis. root dimatikan pengguna) tak berlaku sampai
 *  proses mati. Kini TTL 24 jam. */
class TlsCompatTest {

    @Test
    fun `cache segar di bawah 24 jam`() {
        assertTrue(TlsCompat.isCacheFresh(0L))
        assertTrue(TlsCompat.isCacheFresh(60_000L))
        assertTrue(TlsCompat.isCacheFresh(TlsCompat.SSL_CONTEXT_MAX_AGE_MS - 1))
    }

    @Test
    fun `cache basi tepat di dan lewat 24 jam`() {
        assertFalse(TlsCompat.isCacheFresh(TlsCompat.SSL_CONTEXT_MAX_AGE_MS))
        assertFalse(TlsCompat.isCacheFresh(TlsCompat.SSL_CONTEXT_MAX_AGE_MS + 1))
        assertFalse(TlsCompat.isCacheFresh(Long.MAX_VALUE))
    }

    @Test
    fun `umur negatif dianggap basi`() {
        // Jam mundur tak boleh memperpanjang kepercayaan.
        assertFalse(TlsCompat.isCacheFresh(-1L))
    }

    @Test
    fun `floor tls memotong ke irisan yang didukung`() {
        // Issue #1687: TLS 1.0/1.1 yang ditawarkan server tak boleh
        // ternegosiasi — hanya 1.2/1.3 yang didukung soket.
        assertArrayEquals(
            arrayOf("TLSv1.2"),
            floorTlsProtocols(
                TLS_FLOOR_PROTOCOLS,
                arrayOf("TLSv1", "TLSv1.1", "TLSv1.2")
            )
        )
        assertArrayEquals(
            arrayOf("TLSv1.2", "TLSv1.3"),
            floorTlsProtocols(
                TLS_FLOOR_PROTOCOLS,
                arrayOf("TLSv1", "TLSv1.1", "TLSv1.2", "TLSv1.3")
            )
        )
    }

    @Test
    fun `floor tls tanpa irisan jatuh ke default soket`() {
        // Perangkat tanpa 1.2/1.3 (semestinya tak ada di minSdk 23):
        // koneksi tetap jalan dengan default soket, bukan gagal total.
        assertArrayEquals(
            arrayOf("TLSv1", "TLSv1.1"),
            floorTlsProtocols(TLS_FLOOR_PROTOCOLS, arrayOf("TLSv1", "TLSv1.1"))
        )
    }
}
