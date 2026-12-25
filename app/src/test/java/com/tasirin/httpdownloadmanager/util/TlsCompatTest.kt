package com.tasirin.httpdownloadmanager.util

import android.annotation.SuppressLint
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.Socket
import javax.net.ssl.HandshakeCompletedListener
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLParameters
import javax.net.ssl.SSLSession
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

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
    fun `store manual hanya api 23, api 24 ke atas lewat nsc (issue 2548)`() {
        assertTrue(tlsCompatNeedsManualTrustStore(23))
        assertFalse(tlsCompatNeedsManualTrustStore(24))
        assertFalse(tlsCompatNeedsManualTrustStore(36))
        // Wiring: cabang API 24+ membungkus factory bawaan koneksi
        // dengan floor saja, bukan mengganti trust manager-nya.
        val rel = "src/main/java/com/tasirin/httpdownloadmanager/util/TlsCompat.kt"
        val found = com.tasirin.httpdownloadmanager.SourceLocator.findSource(rel)
        assertTrue("TlsCompat.kt tidak ditemukan", found != null)
        val src = found!!.readText()
        assertTrue(
            src.contains(
                "conn.sslSocketFactory = TlsFloorSocketFactory(conn.sslSocketFactory)"
            )
        )
    }

    @Test
    fun `build tls parsial sistem atau ekstra tak lengkap (issue 2560)`() {
        assertTrue(tlsBuildComplete(100, 100, 2, 2))
        assertFalse(tlsBuildComplete(99, 100, 2, 2))
        assertFalse(tlsBuildComplete(100, 100, 1, 2))
        // Anchor sistem kosong bukan lengkap (issue #2598).
        assertFalse(tlsBuildComplete(0, 0, 2, 2))
    }

    @Test
    fun `anchor sistem parsial atau kosong tak layak pakai (issue 2598)`() {
        // Ekspektasi dibuktikan port Python 1:1
        // (audit-dm-20261225-2/port_2598_tls_partial.py).
        assertTrue(tlsSystemAnchorsUsable(100, 100))
        assertFalse(tlsSystemAnchorsUsable(99, 100))
        assertFalse(tlsSystemAnchorsUsable(0, 100))
        assertFalse(tlsSystemAnchorsUsable(0, 0))
        // Wiring: build menolak konteks parsial sisi sistem
        // sehingga apply() jatuh ke factory sistem ber-floor.
        val rel = "src/main/java/com/tasirin/httpdownloadmanager/util/TlsCompat.kt"
        val found = com.tasirin.httpdownloadmanager.SourceLocator.findSource(rel)
        assertTrue("TlsCompat.kt tidak ditemukan", found != null)
        val src = found!!.readText()
        assertTrue(
            src.contains(
                "if (!tlsSystemAnchorsUsable(systemLoaded, systemIssuers.size))"
            )
        )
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
    fun `factory floor tetap ada saat konteks gagal dibangun`() {
        // Issue #2303.
        assertTrue(tlsFloorFactory(null) is TlsFloorSocketFactory)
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

    @Test
    @SuppressLint("NewApi")
    fun `sni parameters terpasang lewat api publik`() {
        // Issue #2001: SNI = hostname asal, bukan literal IP pin.
        // SuppressLint: fungsi yang diuji memang API 24+; di JVM unit
        // test kelas SNI-nya tersedia.
        val socket = FakeSslSocket()
        assertTrue(applySniParameters(socket, "example.com"))
        assertEquals(
            listOf(SNIHostName("example.com")),
            socket.storedParams.serverNames
        )
    }

    @Test
    @SuppressLint("NewApi")
    fun `sni parameters menolak nama bergaris bawah`() {
        // Issue #2001: SNIHostName menolak garis bawah (padahal gerbang
        // hostname repo menerimanya, #1925) — penolakan ini yang
        // memicu cadangan reflection di factory.
        assertFalse(applySniParameters(FakeSslSocket(), "foo_bar.example"))
    }

    @Test
    fun `sni reflection memanggil setHostname`() {
        // Issue #2001: jalan API 23 — metode tersembunyi yang dipakai
        // tumpukan HTTP platform sendiri.
        val socket = FakeSslSocketWithHostname()
        assertTrue(applySniByReflection(socket, "example.com"))
        assertEquals("example.com", socket.hostnameSet)
    }

    @Test
    fun `sni reflection gagal tanpa metode setHostname`() {
        // Issue #2001: soket tanpa setHostname — false, bukan lemparan;
        // factory melanjutkan tanpa SNI eksplisit.
        assertFalse(applySniByReflection(FakeSslSocket(), "example.com"))
    }

    @Test
    fun `factory pinning memasang sni pada soket buatan delegate`() {
        // Issue #2001: kabel factory — tiap createSocket meneruskan
        // soket delegate sesudah SNI dipasang. Di JVM unit test,
        // Build.VERSION.SDK_INT = 0 sehingga yang jalan adalah
        // cadangan reflection; di perangkat API 24+ jalan publik
        // yang dipakai — keduanya diterima di sini.
        val socket = FakeSslSocketWithHostname()
        val delegate = object : SSLSocketFactory() {
            override fun getDefaultCipherSuites(): Array<String> = emptyArray()
            override fun getSupportedCipherSuites(): Array<String> = emptyArray()
            override fun createSocket(s: Socket, host: String, port: Int, autoClose: Boolean): Socket = socket
            override fun createSocket(host: String, port: Int): Socket = socket
            override fun createSocket(host: String, port: Int, localHost: InetAddress, localPort: Int): Socket = socket
            override fun createSocket(host: InetAddress, port: Int): Socket = socket
            override fun createSocket(address: InetAddress, port: Int, localAddress: InetAddress, localPort: Int): Socket = socket
        }
        val factory = PinnedSniSocketFactory(delegate, "example.com")
        assertTrue(factory.createSocket(Socket(), "93.184.216.34", 443, true) === socket)
        assertTrue(
            socket.hostnameSet == "example.com" ||
                socket.storedParams.serverNames == listOf(SNIHostName("example.com"))
        )
    }

    /** Soket SSL palsu untuk menguji pemasangan SNI tanpa jaringan:
     *  menyimpan SSLParameters yang dipasang. Sengaja TANPA metode
     *  setHostname — untuk menguji jalan reflection yang gagal. */
    private open class FakeSslSocket : SSLSocket() {
        var storedParams: SSLParameters = SSLParameters()

        override fun getSupportedCipherSuites(): Array<String> = emptyArray()
        override fun getEnabledCipherSuites(): Array<String> = emptyArray()
        override fun setEnabledCipherSuites(suites: Array<String>) {}
        override fun getSupportedProtocols(): Array<String> = emptyArray()
        override fun getEnabledProtocols(): Array<String> = emptyArray()
        override fun setEnabledProtocols(protocols: Array<String>) {}
        override fun getSession(): SSLSession = throw UnsupportedOperationException()
        override fun startHandshake() {}
        override fun addHandshakeCompletedListener(listener: HandshakeCompletedListener) {}
        override fun removeHandshakeCompletedListener(listener: HandshakeCompletedListener) {}
        override fun setUseClientMode(mode: Boolean) {}
        override fun getUseClientMode(): Boolean = true
        override fun setNeedClientAuth(need: Boolean) {}
        override fun getNeedClientAuth(): Boolean = false
        override fun setWantClientAuth(want: Boolean) {}
        override fun getWantClientAuth(): Boolean = false
        override fun setEnableSessionCreation(flag: Boolean) {}
        override fun getEnableSessionCreation(): Boolean = false
        override fun getSSLParameters(): SSLParameters = storedParams
        override fun setSSLParameters(params: SSLParameters) {
            storedParams = params
        }
    }

    /** Varian palsu DENGAN metode tersembunyi setHostname (yang dipakai
     *  Conscrypt/OkHttp untuk SNI) — untuk menguji jalan reflection. */
    private class FakeSslSocketWithHostname : FakeSslSocket() {
        var hostnameSet: String? = null

        fun setHostname(hostname: String) {
            hostnameSet = hostname
        }
    }
}
