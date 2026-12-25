package com.tasirin.httpdownloadmanager.download

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RangeRejectResumeTest {
    @Test fun keepsPartialWhenProgressExists() {
        assertTrue(shouldKeepPartialOnRangeReject(1))
        assertTrue(shouldKeepPartialOnRangeReject(60_856_461))
    }

    @Test fun restartsFromZeroWhenNoProgress() {
        assertFalse(shouldKeepPartialOnRangeReject(0))
        assertFalse(shouldKeepPartialOnRangeReject(-5))
    }

    @Test fun freshUrlSizeMustMatchStored() {
        assertTrue(isFreshResumeSizeValid(61_147_728, 61_147_728))
        assertFalse(isFreshResumeSizeValid(61_147_728, 60_000_000))
    }

    @Test fun unknownSizeAllowsBestEffortResume() {
        assertTrue(isFreshResumeSizeValid(61_147_728, -1))
        assertTrue(isFreshResumeSizeValid(0, 61_147_728))
    }

    @Test fun freshCdnUrlMustPassRedirectGuard() {
        // Issue #1607: validasi URL segar di trust boundary refresh —
        // hanya http(s), bukan loopback/metadata. Host CDN sah berotasi,
        // jadi host lain dari URL lama tetap boleh; LAN privat sengaja
        // lolos (unduhan NAS).
        assertTrue(isFreshCdnUrlAllowed("https://cdn.example.com/v.mp4?sig=abc"))
        assertTrue(isFreshCdnUrlAllowed("http://192.168.1.1/v.mp4"))
        assertFalse(isFreshCdnUrlAllowed("http://127.0.0.1:8080/api/snapshot"))
        assertFalse(isFreshCdnUrlAllowed("http://localhost/v.mp4"))
        assertFalse(isFreshCdnUrlAllowed("ftp://cdn.example.com/v.mp4"))
        assertFalse(isFreshCdnUrlAllowed(""))
    }

    @Test fun freshEtagMismatchRejectsChangedResource() {
        // Issue #1607: ukuran sama tak menjamin resource sama.
        assertTrue(isFreshResumeEtagValid("\"abc\"", "\"abc\""))
        assertFalse(isFreshResumeEtagValid("\"abc\"", "\"def\""))
        assertTrue(isFreshResumeEtagValid("\"abc\"", null))
        assertTrue(isFreshResumeEtagValid("", "\"def\""))
        assertTrue(isFreshResumeEtagValid(null, null))
    }

    @Test fun freshEtagWeakAndStrongFormsAreSameValidator() {
        // Issue #1958: `W/"abc"` vs `"abc"` adalah validator yang sama
        // untuk perbandingan lemah (RFC 9110) — pergantian bentuk di
        // antara attempt tak boleh membuang resume / menolak URL segar.
        assertTrue(isFreshResumeEtagValid("\"abc\"", "W/\"abc\""))
        assertTrue(isFreshResumeEtagValid("W/\"abc\"", "\"abc\""))
        assertTrue(isFreshResumeEtagValid("W/\"abc\"", "W/\"abc\""))
        assertTrue(isFreshResumeEtagValid("w/\"abc\"", "\"abc\""))
        // Nilai beda tetap ditolak walau sama-sama bentuk lemah.
        assertFalse(isFreshResumeEtagValid("W/\"abc\"", "W/\"def\""))
        assertFalse(isFreshResumeEtagValid("W/\"abc\"", "\"def\""))
    }

    @Test fun rangeRejectMatchesRawErrorsOnly() {
        assertTrue(isRangeRejectError("Server does not support Range (HTTP 200)"))
        assertTrue(isRangeRejectError("Server does not support Range (HTTP 501)"))
        assertTrue(isRangeRejectError("HTTP 416"))
        assertTrue(isRangeRejectError("server refused resume; try another URL/mirror"))
        assertFalse(isRangeRejectError(null))
        assertFalse(isRangeRejectError(""))
    }

    @Test fun httpMirrorFailoverMatchesPerUrlFailuresOnly() {
        // Issue #544: kegagalan HTTP per-URL memicu failover mirror.
        assertTrue(isHttpMirrorFailoverError("HTTP 404"))
        assertTrue(isHttpMirrorFailoverError("HTTP 410"))
        assertTrue(isHttpMirrorFailoverError("HTTP 403"))
        assertTrue(isHttpMirrorFailoverError("HTTP 500"))
        assertTrue(isHttpMirrorFailoverError("HTTP 503"))
        assertFalse(isHttpMirrorFailoverError("HTTP 401"))
        assertFalse(isHttpMirrorFailoverError("HTTP 429"))
        assertFalse(isHttpMirrorFailoverError("HTTP 416"))
        assertFalse(isHttpMirrorFailoverError("failed to connect"))
        assertFalse(isHttpMirrorFailoverError(null))
        assertFalse(isHttpMirrorFailoverError(""))
    }

    @Test fun rangeFallbackOnlyAcceptsBodyFromZero() {
        // Issue #2447: partial hanya boleh dihapus sesudah koneksi
        // fallback terbukti mengirim berkas dari byte 0.
        assertTrue(rangeFallbackAcceptable(200, null))
        assertTrue(rangeFallbackAcceptable(206, 0))
        assertFalse(rangeFallbackAcceptable(206, 1024))
        assertFalse(rangeFallbackAcceptable(206, null))
        assertFalse(rangeFallbackAcceptable(204, null))
        assertFalse(rangeFallbackAcceptable(201, null))
        assertFalse(rangeFallbackAcceptable(403, null))
        assertFalse(rangeFallbackAcceptable(404, null))
        assertFalse(rangeFallbackAcceptable(500, null))
    }

    @Test fun singleStreamOnlyAccepts200And206() {
        // Issue #2497: 204/201/202 bukan pengiriman berkas.
        assertTrue(isSingleStreamBodyCode(200))
        assertTrue(isSingleStreamBodyCode(206))
        assertFalse(isSingleStreamBodyCode(201))
        assertFalse(isSingleStreamBodyCode(202))
        assertFalse(isSingleStreamBodyCode(204))
        assertFalse(isSingleStreamBodyCode(205))
        assertFalse(isSingleStreamBodyCode(299))
        assertFalse(isSingleStreamBodyCode(404))
        assertFalse(isSingleStreamBodyCode(416))
    }

    @Test fun retryResumeMessageIsNotFinalReject() {
        assertFalse(
            isRangeRejectError(
                "Server stopped supporting Range (link may have expired) — " +
                    "retrying resume from 85.5 MB"
            )
        )
    }

    @Test fun tailIncompleteDetected() {
        assertTrue(isTailIncompleteError("Size mismatch: expected 90474052 (Content-Length), received 89618157"))
        assertTrue(isTailIncompleteError("Segment 3 incomplete"))
        assertFalse(isTailIncompleteError("Gateway returned an incomplete response"))
        assertFalse(isTailIncompleteError("Server does not support Range (HTTP 200)"))
        assertFalse(isTailIncompleteError(null))
    }
}
