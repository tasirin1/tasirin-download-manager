package com.tasirin.httpdownloadmanager.util

import org.junit.Assert.assertNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MediaTokenTest {

    private val secret = "uji123"

    @Test
    fun `token raksasa - ditolak sebelum decode`() {
        // Guard panjang wajib bekerja tanpa menyentuh Base64 (tanpa alokasi besar).
        assertNull(MediaLibrary.decodeToken("a".repeat(MediaLibrary.MAX_TOKEN_LENGTH + 1), secret))
        assertNull(MediaLibrary.decodeToken("a".repeat(1_000_000), secret))
    }

    @Test
    fun `plafon token menampung path sah terpanjang (issue 2780)`() {
        // Path 8192 char BMP: payload f: + 24576 byte UTF-8.
        val worst = MediaLibrary.sealedTokenLength(2 + 8192 * 3)
        assertEquals(32811, worst)
        assertTrue(worst <= MediaLibrary.MAX_TOKEN_LENGTH)
    }

    @Test
    fun `token lama Base64 polos - ditolak (ganti PIN mematikan token beredar)`() {
        // Token era lama: Base64 polos "f:/..." tanpa awalan "v1.".
        // Literal dihitung di luar tes (android.util.Base64 adalah stub
        // di JVM, jadi tes tak boleh memakainya untuk membangun token).
        val legacy = "Zjovc3RvcmFnZS9lbXVsYXRlZC8wL1doYXRzQXBwL01lZGlhL3ZpZGVvLm1wNA=="
        assertNull(MediaLibrary.decodeToken(legacy, secret))
        assertNull(MediaLibrary.decodeToken("f:/storage/emulated/0/video.mp4", secret))
        assertNull(MediaLibrary.decodeToken("", secret))
    }

    @Test
    fun `awalan v1 tanpa isi sah - ditolak`() {
        // "v1." + base64 sampah: decode/unseal gagal -> null (di JVM,
        // android.util.Base64 adalah stub sehingga jalurnya null lewat
        // runCatching; di perangkat lewat gagal tag GCM).
        assertNull(MediaLibrary.decodeToken("v1.!!!bukan-base64!!!", secret))
        assertNull(MediaLibrary.decodeToken("v1.", secret))
        assertNull(MediaLibrary.decodeToken("V1.abc", secret))
    }
}
