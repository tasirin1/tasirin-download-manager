package com.tasirin.httpdownloadmanager.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RepositoryCredsTest {

    @Test
    fun `simpanan terenkripsi gagal decrypt - pulihkan`() {
        // Issue #1676: hanya payload v1: yang bisa gagal decrypt
        // (encrypt("") tak pernah menghasilkan v1:), jadi polos kosong
        // + simpanan v1: = kegagalan decrypt — pertahankan simpanan.
        assertTrue(shouldRestoreStored("", "v1:abc"))
    }

    @Test
    fun `simpanan plaintext dikosongkan - jangan bangkitkan lagi`() {
        // Issue #1676: plaintext/legacy lolos decrypt apa adanya, jadi
        // polos kosong di sini hanya bisa berarti pengosongan eksplisit
        // (atau memang kosong) — menghormatinya.
        assertFalse(shouldRestoreStored("", "plain:user"))
        assertFalse(shouldRestoreStored("", "legacy-plaintext"))
        assertFalse(shouldRestoreStored("", "plain:"))
    }

    @Test
    fun `terdegradasi tanpa clear - blokir tulis apa pun`() {
        // Issue #1610: dulu hanya save kosong yang diblokir — save
        // non-empty pertama menimpa blob mentah dan menghapus antrean.
        assertTrue(shouldBlockDegradedSave(true, false))
    }

    @Test
    fun `terdegradasi via clear eksplisit - tulis`() {
        assertFalse(shouldBlockDegradedSave(true, true))
    }

    @Test
    fun `sehat - tulis`() {
        assertFalse(shouldBlockDegradedSave(false, false))
        assertFalse(shouldBlockDegradedSave(false, true))
    }

    @Test
    fun `field sehat - jangan timpa simpanan`() {
        assertFalse(shouldRestoreStored("user", "v1:abc"))
        assertFalse(shouldRestoreStored("", ""))
        assertFalse(shouldRestoreStored("", null))
        assertFalse(shouldRestoreStored("user", ""))
    }

    @Test
    fun `isWeakCredentialQuad menandai plaintext dan legacy di field mana pun`() {
        // Issue #1873: predikat penghitung-ulang flag penyimpanan lemah.
        assertTrue(isWeakCredentialQuad(DownloadRepository.Quad("plain:u", "v1:p:q", "", "")))
        assertTrue(isWeakCredentialQuad(DownloadRepository.Quad("", "", "", "legacy-token")))
        assertFalse(isWeakCredentialQuad(DownloadRepository.Quad(
            "v1:AAAAAAAAAAAAAAAA:AAAA", "v1:AAAAAAAAAAAAAAAA:AAAA",
            "v1:AAAAAAAAAAAAAAAA:AAAA", "v1:AAAAAAAAAAAAAAAA:AAAA"
        )))
        assertFalse(isWeakCredentialQuad(DownloadRepository.Quad("", "", "", "")))
    }

    @Test
    fun `quad dienkripsi ulang sampai generasi stabil berplafon`() {
        // Issue #2545: invalidasi kedua di tengah ulangan tak boleh
        // menghasilkan pair basi; plafon mencegah loop tak berujung.
        assertTrue(shouldRetryCredEncryption(1, 1L, 2L))
        assertTrue(shouldRetryCredEncryption(3, 2L, 3L))
        assertFalse(shouldRetryCredEncryption(4, 3L, 4L))
        assertFalse(shouldRetryCredEncryption(1, 2L, 2L))
    }

    @Test
    fun `snapshot disiapkan sebelum invalidasi wajib encode ulang (issue 2635)`() {
        // Ekspektasi dibuktikan port Python 1:1
        // (audit-dm-20261225-3/port-2635.py).
        assertTrue(shouldRepreparePreparedSave(1L, 2L))
        assertFalse(shouldRepreparePreparedSave(2L, 2L))
        assertTrue(shouldRepreparePreparedSave(2L, 1L))
    }

    @Test
    fun `kredensial tersimpan berasal dari item decode (issue 2644)`() {
        // Blob: entri invalid ber-id x lebih dulu, lalu entri
        // valid ber-id sama — decode mengambil yang valid, dan
        // peta kredensial wajib dari entri yang sama, bukan
        // entri pertama ber-id itu. Ekspektasi dibuktikan port
        // Python 1:1 (audit-dm-20261225-3/port-2644.py).
        val blob = org.json.JSONArray(
            "[" +
                "{\"id\":\"x\",\"url\":\"https://a/1\",\"state\":\"RUSAK\"," +
                "\"username\":\"lama\"}," +
                "{\"id\":\"x\",\"url\":\"https://a/2\",\"state\":\"PAUSED\"," +
                "\"username\":\"sah\",\"headers\":\"h\"}" +
                "]"
        )
        val decoded = DownloadItemCodec.decode(blob)
        assertEquals(1, decoded.size)
        val creds = storedCredsOf(decoded)
        assertEquals("sah", creds["x"]?.first)
        assertEquals("h", creds["x"]?.third)
    }

    @Test
    fun `auth di atas plafon decode dipertahankan blobnya (issue 2708)`() {
        val bigUser = "v1:" + "x".repeat(2000)
        val bigPass = "plain:" + "y".repeat(300)
        val blob = org.json.JSONArray(
            "[{\"id\":\"x\",\"url\":\"https://a/1\",\"state\":\"PAUSED\"," +
                "\"username\":\"" + bigUser + "\",\"password\":\"" + bigPass + "\"}]"
        )
        val (decoded, overflow) =
            DownloadItemCodec.decodeWithStoredAuthOverflow(blob)
        assertEquals(1, decoded.size)
        assertEquals("", decoded[0].username)
        assertEquals("", decoded[0].password)
        val creds = storedCredsOf(decoded, overflow)
        assertEquals(bigUser, creds["x"]?.first)
        assertEquals(bigPass, creds["x"]?.second)
        assertTrue(shouldRestoreStored("", bigUser, DownloadItemCodec.MAX_ADD_AUTH_CHARS))
        assertTrue(shouldRestoreStored("", bigPass, DownloadItemCodec.MAX_ADD_AUTH_CHARS))
        assertFalse(shouldRestoreStored("", "plain:secret", DownloadItemCodec.MAX_ADD_AUTH_CHARS))
    }

    @Test
    fun `plaintext warisan di atas plafon dienkripsi ulang bukan verbatim (issue 2768)`() {
        // Ekspektasi dibuktikan port Python 1:1
        // (audit-dm-20261225-5/port-2768.py).
        val cap = DownloadItemCodec.MAX_ADD_AUTH_CHARS
        assertEquals(
            RestoredFieldAction.KEEP_STORED,
            restoredFieldAction("", "v1:" + "x".repeat(2000), cap)
        )
        assertEquals(
            RestoredFieldAction.REENCRYPT_STORED,
            restoredFieldAction("", "plain:" + "y".repeat(300), cap)
        )
        assertEquals(
            RestoredFieldAction.REENCRYPT_STORED,
            restoredFieldAction("", "z".repeat(300), cap)
        )
        assertEquals(
            RestoredFieldAction.ENCRYPT_CURRENT,
            restoredFieldAction("", "plain:secret", cap)
        )
        assertEquals(
            RestoredFieldAction.ENCRYPT_CURRENT,
            restoredFieldAction("user", "plain:" + "y".repeat(300), cap)
        )
    }

    @Test
    fun `cache kredensial dibuang saat generasi kunci berubah`() {
        // Issue #2301.
        assertTrue(shouldClearCredCache(1L, 2L))
        assertFalse(shouldClearCredCache(2L, 2L))
    }

    @Test
    fun `cache-hit hanya dikembalikan bila generasi stabil selama lookup (issue 2595)`() {
        // Ekspektasi dibuktikan port Python 1:1
        // (audit-dm-20261225-2/port_2595_cred_cache_hit.py).
        assertTrue(shouldReturnCachedCreds(7L, 7L))
        assertFalse(shouldReturnCachedCreds(7L, 8L))
        assertTrue(shouldReturnCachedCreds(0L, 0L))
        assertFalse(shouldReturnCachedCreds(8L, 7L))
        // Wiring: encryptedCreds menilai ulang generasi sesudah
        // lookup, bukan mengembalikan cache-hit tanpa cek kedua.
        val rel =
            "src/main/java/com/tasirin/httpdownloadmanager/data/DownloadRepository.kt"
        val found = com.tasirin.httpdownloadmanager.SourceLocator.findSource(rel)
        assertTrue("DownloadRepository.kt tidak ditemukan", found != null)
        val src = found!!.readText()
        assertTrue(
            src.contains(
                "shouldReturnCachedCreds(generationAtLookup, Crypto.keyGeneration)"
            )
        )
        assertFalse(src.contains("credCache[cacheKey]?.let { return it }"))
    }
}
