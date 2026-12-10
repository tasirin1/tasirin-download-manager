package com.tasirin.httpdownloadmanager.download

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ConnectErrorTest {

    @Test
    fun `fase connect - true`() {
        // Host tak terjangkau sama sekali: pindah mirror masuk akal.
        assertTrue(isConnectError("failed to connect to /1.2.3.4 (port 443)"))
        assertTrue(isConnectError("Unable to resolve host \"example.com\": No address associated with hostname"))
        assertTrue(isConnectError("java.net.UnknownHostException: example.com"))
        assertTrue(isConnectError("connect timed out"))
        assertTrue(isConnectError("Connection timed out"))
        assertTrue(isConnectError("Connection refused"))
        assertTrue(isConnectError("Network is unreachable"))
    }

    @Test
    fun `read timeout di tengah unduhan - false (issue 1614)`() {
        // Di Android, HttpURLConnection (okio) melempar read-timeout
        // sebagai SocketTimeoutException("timeout") telanjang — pesan
        // yang sama dengan connect-timeout. Hostnya sehat dan partial
        // resume-able, jadi ini BUKAN alasan pindah mirror + buang
        // partial; ia harus lewat cabang retry biasa.
        assertFalse(isConnectError("timeout"))
        assertFalse(isConnectError("SocketTimeoutException: timeout"))
        assertFalse(isConnectError("Read timed out"))
        assertFalse(isConnectError("java.net.SocketTimeoutException: Read timed out"))
    }

    @Test
    fun `galat tengah-aliran dan sintetis - false`() {
        assertFalse(isConnectError("connection reset"))
        assertFalse(isConnectError("broken pipe"))
        assertFalse(isConnectError("Size mismatch: expected 500000000, got 499000000"))
        assertFalse(isConnectError("Playlist fetch timed out"))
        assertFalse(isConnectError("speed too low"))
        assertFalse(isConnectError(null))
        assertFalse(isConnectError(""))
    }

    @Test
    fun `galat DNS sintetis 2170 - bukan connect error, tak boleh bakar mirror (issue 2201)`() {
        // DNS mati adalah gangguan transien perangkat, bukan kesalahan
        // host: pindah mirror + outageLocal (keduanya memakai
        // isConnectError) wajib tetap false — hanya isNetworkError
        // (PAUSED auto-resume) yang mengenalinya, lewat
        // isDnsFailureMessage di bawah.
        assertFalse(isConnectError("DNS failed for host — refusing to connect"))
        assertFalse(isConnectError("DNS returned no address — refusing to connect"))
        assertFalse(isConnectError("Host resolves to loopback — refusing to connect"))
    }

    @Test
    fun `isDnsFailureMessage - hanya pesan DNS sintetis 2170 (issue 2201)`() {
        assertTrue(isDnsFailureMessage("DNS failed for host — refusing to connect"))
        assertTrue(isDnsFailureMessage("DNS returned no address — refusing to connect"))
        // Vonis loopback definitif bukan galat DNS: tetap FAILED
        // terminal, bukan PAUSED.
        assertFalse(isDnsFailureMessage("Host resolves to loopback — refusing to connect"))
        assertFalse(isDnsFailureMessage("Host resolves to loopback or link-local address — refusing to connect"))
        // UnknownHost lawas bukan pesan sintetis #2170 — ia dikenali
        // isNetworkError lewat frasa lain ("unable to resolve host").
        assertFalse(isDnsFailureMessage("Unable to resolve host \"example.com\""))
        assertFalse(isDnsFailureMessage(null))
        assertFalse(isDnsFailureMessage(""))
    }
}
