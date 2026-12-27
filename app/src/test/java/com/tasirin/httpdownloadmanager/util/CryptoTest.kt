package com.tasirin.httpdownloadmanager.util

import com.tasirin.httpdownloadmanager.SourceLocator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CryptoTest {

    @Test
    fun `decrypt penanda plain eksplisit dikupas`() {
        assertEquals("secret", Crypto.decrypt("plain:secret"))
        assertEquals("", Crypto.decrypt("plain:"))
    }

    @Test
    fun `isWeakStorage menandai plaintext dan legacy`() {
        assertTrue(Crypto.isWeakStorage("plain:secret"))
        assertTrue(Crypto.isWeakStorage("legacy-token"))
        assertTrue(!Crypto.isWeakStorage("v1:AAAAAAAAAAAAAAAA:AAAA"))
        // v1: rusak struktural ikut lemah (issue #2919).
        assertTrue(Crypto.isWeakStorage("v1:abc:def"))
        assertTrue(Crypto.isWeakStorage("v1:tanpapemisah"))
        assertTrue(Crypto.isWeakStorage("v1::AAAA"))
        assertTrue(Crypto.isWeakStorage("v1:AAAAAAAAAAAAAAAA:"))
        assertTrue(!Crypto.isWeakStorage(""))
        assertTrue(!Crypto.isWeakStorage(null))
    }

    @Test
    fun `decrypt legacy tanpa prefix tetap plaintext`() {
        assertEquals("legacy-token", Crypto.decrypt("legacy-token"))
    }

    @Test
    fun `encrypt kosong tetap kosong dan JVM tanpa keystore jatuh ke plain`() {
        assertEquals("", Crypto.encrypt(""))
        // Unit JVM: AndroidKeyStore tidak tersedia di JVM polos, jadi
        // enkripsi jatuh ke fallback plaintext DAN menaikkan flag-nya.
        // Jalur API 21-22 plain-by-design dari era minSdk 21 sudah tidak
        // ada sejak minSdk 23: encrypt selalu mencoba Keystore lebih
        // dulu. consume... juga me-reset flag agar uji lain bersih.
        assertEquals("plain:x", Crypto.encrypt("x"))
        assertTrue(Crypto.consumeEncryptFallbackUsed())
    }

    @Test
    fun `isKeyInvalidated hanya true untuk rantai kunci invalid`() {
        assertTrue(!Crypto.isKeyInvalidated(null))
        assertTrue(!Crypto.isKeyInvalidated(RuntimeException("cipher hiccup")))
        assertTrue(
            !Crypto.isKeyInvalidated(
                RuntimeException("bungkus", IllegalStateException("dalam"))
            )
        )
    }

    @Test
    fun `invalidasi gagal hapus tetap menaikkan generasi dan pending (issue 2647)`() {
        // Ekspektasi dibuktikan port Python 1:1
        // (audit-dm-20261225-3/port-2647.py).
        val ok = Crypto.invalidateOutcome(deleteOk = true)
        assertTrue(ok.generationBump)
        assertTrue(!ok.deletePending)
        assertTrue(ok.retryWorthwhile)
        val failed = Crypto.invalidateOutcome(deleteOk = false)
        assertTrue(failed.generationBump)
        assertTrue(failed.deletePending)
        assertTrue(!failed.retryWorthwhile)
    }

    @Test
    fun `urutan encrypt utuh atomik di KEY_LOCK`() {
        // Issue #2545: gagal -> invalidasi -> coba lagi tak boleh
        // disela thread lain yang membuang kunci baru.
        val rel = "src/main/java/com/tasirin/httpdownloadmanager/util/Crypto.kt"
        val found = SourceLocator.findSource(rel)
        assertTrue("Crypto.kt tidak ditemukan", found != null)
        val src = found!!.readText()
        val encryptStart = src.indexOf("fun encrypt(plain: String)")
        val lockAt = src.indexOf("synchronized(KEY_LOCK)", encryptStart)
        val onceAt = src.indexOf("encryptOnce(plain)", encryptStart)
        val invalidateAt = src.indexOf("invalidateKey()", encryptStart)
        assertTrue(encryptStart >= 0 && lockAt in encryptStart until onceAt)
        assertTrue(invalidateAt > onceAt)
    }
    @Test
    fun `invalidasi decrypt basi tak membuang kunci generasi baru (issue 2698)`() {
        assertTrue(Crypto.shouldInvalidateAfterDecrypt(3L, 3L))
        assertTrue(!Crypto.shouldInvalidateAfterDecrypt(3L, 4L))
    }

    @Test
    fun `decrypt v1 rusak menandai kegagalan decrypt`() {
        Crypto.resetDecryptFailureForTest()
        assertEquals("", Crypto.decrypt("v1:tanpapemisah"))
        assertTrue(Crypto.decryptFailureFound)
        Crypto.resetDecryptFailureForTest()
    }

    @Test
    fun `kegagalan decrypt bersih sesudah payload tak tersimpan lagi (issue 2962)`() {
        Crypto.resetDecryptFailureForTest()
        assertEquals("", Crypto.decrypt("v1:tanpapemisah"))
        // Masih tersimpan verbatim: peringatan hidup.
        assertTrue(Crypto.hasDecryptFailureAmong(listOf("v1:tanpapemisah", "v1:sehat")))
        assertTrue(Crypto.decryptFailureFound)
        // Dimasukkan ulang / blob dihapus: query subset itu
        // bersih tanpa restart.
        assertTrue(!Crypto.hasDecryptFailureAmong(listOf("v1:baru")))
        assertTrue(!Crypto.hasDecryptFailureAmong(emptyList()))
        // Query tak destruktif (issue #2999, port
        // port-util-maraton9.py): catatan kegagalan payload
        // lain (blob cookie) tak ter-prune oleh query subset
        // item, dan flag global tetap menyala.
        assertTrue(Crypto.hasDecryptFailureAmong(listOf("v1:tanpapemisah")))
        assertTrue(Crypto.decryptFailureFound)
        // Inti murninya: irisan hash gagal dengan hash tersimpan.
        val failed = setOf(
            Crypto.decryptFailureHash("v1:rusak"),
            Crypto.decryptFailureHash("v1:lain")
        )
        assertEquals(
            setOf(Crypto.decryptFailureHash("v1:rusak")),
            Crypto.pruneDecryptFailures(
                failed,
                setOf(Crypto.decryptFailureHash("v1:rusak"))
            )
        )
        Crypto.resetDecryptFailureForTest()
    }
}
