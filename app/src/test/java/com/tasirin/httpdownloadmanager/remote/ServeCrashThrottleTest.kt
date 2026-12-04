package com.tasirin.httpdownloadmanager.remote

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Issue #1689: exception serve yang berulang tak boleh membanjiri
 *  jendela 100 KB crash.log — satu tanda tangan dibatasi sekali per
 *  5 menit. */
class ServeCrashThrottleTest {

    private fun boom(msg: String): Throwable =
        runCatching { throw IllegalStateException(msg) }.exceptionOrNull()!!

    private fun boomElsewhere(msg: String): Throwable =
        runCatching { throw IllegalStateException(msg) }.exceptionOrNull()!!

    @Test
    fun `tanda tangan sama bila tempat throw sama walau pesan beda`() {
        // Pesan sengaja TAK masuk tanda tangan: pesan bisa memuat nilai
        // yang berubah-ubah sehingga throttle tak pernah berpengaruh.
        assertEquals(serveCrashSignature(boom("a")), serveCrashSignature(boom("b")))
    }

    @Test
    fun `tanda tangan beda bila tempat throw atau kelas beda`() {
        assertNotEquals(serveCrashSignature(boom("a")), serveCrashSignature(boomElsewhere("a")))
        val other = runCatching { throw IllegalArgumentException("a") }.exceptionOrNull()!!
        assertNotEquals(serveCrashSignature(boom("a")), serveCrashSignature(other))
    }

    @Test
    fun `tanda tangan baru selalu boleh ditulis`() {
        assertTrue(shouldLogServeCrash("sig", 1_000L, emptyMap()))
    }

    @Test
    fun `tanda tangan sama dibatasi sekali per 5 menit`() {
        val last = mapOf("sig" to 1_000L)
        assertFalse(shouldLogServeCrash("sig", 1_000L + SERVE_CRASH_COOLDOWN_MS - 1, last))
        assertTrue(shouldLogServeCrash("sig", 1_000L + SERVE_CRASH_COOLDOWN_MS, last))
        assertTrue(shouldLogServeCrash("sig", 1_000L + SERVE_CRASH_COOLDOWN_MS + 1, last))
        // Tanda tangan lain tak terpengaruh throttle ini.
        assertTrue(shouldLogServeCrash("lain", 1_000L + 1, last))
        // Jam mundur = jangan tulis.
        assertFalse(shouldLogServeCrash("sig", 999L, last))
    }
}
