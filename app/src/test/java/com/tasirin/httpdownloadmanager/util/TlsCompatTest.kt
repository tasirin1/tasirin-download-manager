package com.tasirin.httpdownloadmanager.util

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
}
