package com.tasirin.httpdownloadmanager.util

import androidx.annotation.RequiresApi
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

object Crypto {

    private const val ALIAS = "httpdm_cred_v1"
    private const val PREFIX = "v1:"
    // Penanda eksplisit penyimpanan plaintext (fallback saat enkripsi
    // gagal) agar bisa diaudit dan dimigrasi, bukan plaintext diam-diam
    // yang dikira terenkripsi.
    internal const val PLAIN_PREFIX = "plain:"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private val KEY_LOCK = Any()
    @Volatile private var cachedKey: SecretKey? = null
    // Generasi kunci (issue #2301): naik tiap kunci lama dibuang
    // karena invalidasi, agar cache ciphertext di repository tahu
    // entri lamanya tak lagi bisa didekripsi dan membuangnya.
    @Volatile var keyGeneration: Long = 0L
        private set
    // Penghapusan entri kunci invalid gagal (issue #2647):
    // alias lama tak boleh dimuat lagi sebagai kunci sehat;
    // key() mencoba menghapusnya lagi tiap pemanggilan sampai
    // berhasil, baru membangkitkan kunci baru.
    @Volatile private var keyDeletePending: Boolean = false

    /** True bila enkripsi terakhir jatuh ke plaintext. Pemanggil bisa
     *  memutar ulang enkripsi setelah kunci pulih agar kredensial tak
     *  plaintext selamanya. */
    @Volatile var encryptFallbackUsed: Boolean = false
        private set

    /** Kunci pasangan set/konsumsi sinyal fallback (issue #691). */
    private val fallbackLock = Any()

    /** Konsumsi sinyal fallback: kembalikan nilai saat ini lalu reset.
     *  Setter properti di atas sengaja private — pemanggil (engine saat
     *  flushSave) memakai ini agar kejadian fallback tercatat sekali. */
    fun consumeEncryptFallbackUsed(): Boolean {
        // Baca-lalu-reset wajib atomik (issue #691): tanpa kunci, set
        // dari fallbackPlain bisa jatuh di sela baca dan reset lalu
        // hilang, atau dua pengonsumsi sama-sama membaca true.
        synchronized(fallbackLock) {
            val was = encryptFallbackUsed
            if (was) encryptFallbackUsed = false
            return was
        }
    }

    /** Enkripsi nilai dengan kunci Android Keystore (AES-GCM).
     *  minSdk 23 menjamin Keystore AES selalu tersedia; plaintext hanya
     *  menjadi fallback bila enkripsi sungguhan gagal (lihat
     *  fallbackPlain). */
    fun encrypt(plain: String): String {
        if (plain.isEmpty()) return ""
        // Seluruh urutan gagal -> invalidasi -> coba lagi wajib atomik
        // di KEY_LOCK (issue #2545): tanpa itu, thread kedua yang
        // kegagalan pertamanya mendahului invalidasi thread pertama
        // bisa membuang kunci BARU hasil invalidasi pertama, dan
        // ciphertext yang baru dibuat dengannya yatim permanen.
        // Monitor reentrant: encryptOnce/invalidateKey/key di dalam
        // mengunci objek yang sama.
        synchronized(KEY_LOCK) {
            encryptOnce(plain).onSuccess { return it }
                .onFailure { e ->
                    // Hanya kunci invalid yang boleh dibuang: gagal sesaat dengan
                    // kunci sehat (Cipher hiccup/OOM) lalu kunci dibuang justru
                    // menyatimkan SEMUA kredensial tersimpan (kunci baru tak bisa
                    // membuka blob lama) — lebih parah dari satu fallback.
                    if (!isKeyInvalidated(e)) return fallbackPlain(plain)
                }
            // Kunci invalid (ganti/hapus lockscreen): buang entri rusak,
            // bangkitkan kunci baru, coba sekali lagi sebelum menyerah.
            if (invalidateKey()) encryptOnce(plain).getOrNull()?.let { return it }
            return fallbackPlain(plain)
        }
    }

    private fun fallbackPlain(plain: String): String {
        synchronized(fallbackLock) { encryptFallbackUsed = true }
        runCatching {
            android.util.Log.e("Crypto", "encrypt failed twice, storing plaintext temporarily")
        }
        return PLAIN_PREFIX + plain
    }

    private fun encryptOnce(plain: String): Result<String> = runCatching {
        // KEY_LOCK dipegang selama init+enkripsi (issue #2477):
        // invalidateKey thread lain tak boleh menghapus entri
        // Keystore di antara key() dan cipher.init — ciphertext dari
        // kunci yang sudah terhapus bisa tak pernah terdekripsi.
        // Monitor Java reentrant, jadi key() di dalam aman.
        synchronized(KEY_LOCK) {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, key())
            PREFIX + b64(cipher.iv) + ":" +
                b64(cipher.doFinal(plain.toByteArray(Charsets.UTF_8)))
        }
    }

    /** True bila rantai penyebab memuat kunci-invalid permanen. Internal agar
     *  bisa di-unit-test. */
    internal fun isKeyInvalidated(e: Throwable?): Boolean {
        var cur = e
        while (cur != null) {
            if (cur is android.security.keystore.KeyPermanentlyInvalidatedException) return true
            if (cur === cur.cause) break
            cur = cur.cause
        }
        return false
    }

    /** Hasil invalidasi kunci (issue #2647, murni): generasi
     *  SELALU naik — cache ciphertext kunci lama yatim walau
     *  penghapusan entri gagal — dan kegagalan hapus menjadi
     *  utang pending, bukan kunci invalid yang dimuat ulang
     *  sebagai sehat. Ekspektasi dibuktikan port Python 1:1. */
    internal data class InvalidateOutcome(
        val generationBump: Boolean,
        val deletePending: Boolean,
        val retryWorthwhile: Boolean
    )

    internal fun invalidateOutcome(deleteOk: Boolean): InvalidateOutcome =
        InvalidateOutcome(
            generationBump = true,
            deletePending = !deleteOk,
            retryWorthwhile = deleteOk
        )

    /** Buang entri kunci rusak + cache agar `key()` membangkitkan yang baru.
     *  True bila reset jalan (percobaan ulang layak), false bila reset
     *  sendiri gagal — generasi tetap naik dan penghapusan menjadi
     *  pending (issue #2647). */
    private fun invalidateKey(): Boolean {
        synchronized(KEY_LOCK) {
            cachedKey = null
            val deleteOk = runCatching {
                val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
                if (ks.containsAlias(ALIAS)) ks.deleteEntry(ALIAS)
            }.isSuccess
            val outcome = invalidateOutcome(deleteOk)
            if (outcome.generationBump) keyGeneration++
            keyDeletePending = outcome.deletePending
            return outcome.retryWorthwhile
        }
    }

    /** Invalidasi sesudah decrypt gagal hanya sah bila generasi
     *  kunci yang gagal masih generasi aktif (issue #2698):
     *  generasi naik berarti encrypt lain sudah membuang kunci
     *  lama dan mungkin membuat kunci baru yang tak boleh ikut
     *  dibuang invalidasi basi ini. Murni, dibuktikan port Python. */
    internal fun shouldInvalidateAfterDecrypt(
        failedGeneration: Long,
        currentGeneration: Long
    ): Boolean = failedGeneration == currentGeneration

    /** Cek generasi + invalidasi atomik di KEY_LOCK (issue #2698). */
    private fun invalidateKeyIfGeneration(failedGeneration: Long) {
        synchronized(KEY_LOCK) {
            if (shouldInvalidateAfterDecrypt(failedGeneration, keyGeneration)) {
                invalidateKey()
            }
        }
    }

    // Kegagalan decrypt payload v1: pada proses ini (issue
    // #2919): blob rusak/kunci invalid dulu kembali "" tanpa
    // menandai penyimpanan lemah, jadi tak ada peringatan dan
    // pengguna hanya melihat 401 generik berulang. Flag TIDAK
    // lagi lengket seumur proses (issue #2962): yang dicatat
    // hash payload yang gagal, dan hasDecryptFailureAmong
    // menilainya terhadap payload yang MASIH tersimpan —
    // blob dihapus/dimasukkan ulang dalam proses yang sama
    // membersihkan peringatan item tanpa restart, blob gagal
    // yang dipertahankan verbatim tetap memperingatkan.
    // Query itu TIDAK destruktif (issue #2999): pemangkasan
    // ke subset satu pemanggil dulu menghapus catatan blob
    // cookie persisten yang gagal decrypt, sehingga
    // peringatan cookie tak pernah menyala.
    @Volatile var decryptFailureFound: Boolean = false
        private set

    private val decryptFailureLock = Any()
    private val decryptFailureHashes = LinkedHashSet<String>()

    /** Hash payload gagal decrypt (issue #2962, murni): payload
     *  kredensialnya sendiri tak ditahan di memori. */
    internal fun decryptFailureHash(payload: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(payload.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    /** Pangkas himpunan hash gagal ke yang masih tersimpan
     *  (issue #2962, murni; dibuktikan port Python 1:1). */
    internal fun pruneDecryptFailures(
        failedHashes: Set<String>,
        storedPayloadHashes: Set<String>
    ): Set<String> = failedHashes intersect storedPayloadHashes

    private fun recordDecryptFailure(payload: String) {
        synchronized(decryptFailureLock) {
            decryptFailureHashes += decryptFailureHash(payload)
            // Plafon ingatan: buang yang tertua.
            while (decryptFailureHashes.size > 4096) {
                decryptFailureHashes.remove(decryptFailureHashes.first())
            }
            decryptFailureFound = true
        }
    }

    /** True bila ada kegagalan decrypt yang payload-nya masih
     *  termasuk [storedPayloads] (issue #2962). Query murni
     *  tanpa efek samping (issue #2999): himpunan global tak
     *  dipangkas ke subset pemanggil, karena payload gagal
     *  milik jalur lain (blob cookie persisten) tak ada di
     *  subset kredensial item dan catatannya wajib bertahan
     *  untuk peringatan jalur itu. Flag global tetap berarti
     *  "pernah ada kegagalan dalam proses ini". */
    fun hasDecryptFailureAmong(storedPayloads: Collection<String>): Boolean {
        val storedHashes = storedPayloads.mapTo(HashSet()) { decryptFailureHash(it) }
        synchronized(decryptFailureLock) {
            return pruneDecryptFailures(
                decryptFailureHashes, storedHashes
            ).isNotEmpty()
        }
    }

    internal fun resetDecryptFailureForTest() {
        synchronized(decryptFailureLock) {
            decryptFailureHashes.clear()
            decryptFailureFound = false
        }
    }

    /** True bila payload v1: rusak struktural (issue #2919,
     *  murni): pemisah IV hilang, bagian kosong, atau bukan
     *  Base64 berpadding sah — payload semacam itu tak akan
     *  pernah terdekripsi. */
    internal fun isMalformedEncrypted(payload: String?): Boolean {
        if (payload == null || !payload.startsWith(PREFIX)) return false
        val body = payload.removePrefix(PREFIX)
        val idx = body.indexOf(':')
        if (idx <= 0 || idx == body.length - 1) return true
        val iv = body.substring(0, idx)
        val ct = body.substring(idx + 1)
        return !isBase64Shaped(iv) || !isBase64Shaped(ct)
    }

    private fun isBase64Shaped(value: String): Boolean {
        if (value.isEmpty() || value.length % 4 != 0) return false
        val padding = value.takeLastWhile { it == '=' }.length
        if (padding > 2) return false
        return value.dropLast(padding).all {
            it in 'A'..'Z' || it in 'a'..'z' || it in '0'..'9' ||
                it == '+' || it == '/'
        }
    }

    /** True bila payload tersimpan lemah: plaintext eksplisit,
     *  legacy tanpa prefix, atau v1: rusak yang tak akan
     *  pernah terdekripsi (issue #2919). */
    fun isWeakStorage(payload: String?): Boolean {
        if (payload.isNullOrEmpty()) return false
        if (payload.startsWith(PLAIN_PREFIX)) return true
        if (!payload.startsWith(PREFIX)) return true
        return isMalformedEncrypted(payload)
    }

    /** True bila payload berformat terenkripsi v1: (bukan plaintext/plain:). */
    fun isEncrypted(payload: String?): Boolean =
        payload?.startsWith(PREFIX) == true

    /** Dekripsi; nilai lama tanpa prefix dianggap plaintext (data lama).
     *  Ambiguitas warisan yang tak bisa dibedakan (issue #2477):
     *  plaintext pra-enkripsi yang kebetulan berawalan "plain:" akan
     *  kehilangan prefixnya dan yang berawalan "v1:" dianggap
     *  ciphertext — hanya data pra-enkripsi, format tersimpan kini
     *  selalu berprefix eksplisit dari encrypt(). */
    fun decrypt(payload: String?): String {
        if (payload.isNullOrEmpty()) return ""
        if (payload.startsWith(PLAIN_PREFIX)) return payload.removePrefix(PLAIN_PREFIX)
        if (!payload.startsWith(PREFIX)) return payload
        // Generasi kunci yang benar-benar dipakai decrypt ini,
        // dicatat di dalam KEY_LOCK (issue #2698).
        var failedGeneration = -1L
        return runCatching {
            val body = payload.removePrefix(PREFIX)
            val idx = body.indexOf(':')
            if (idx <= 0) {
                // Format v1: rusak (pemisah IV hilang): catat agar bisa
                // dibedakan dari 'memang tak ada kredensial' (issue
                // #1077). Payload TIDAK ikut dicatat (kredensial).
                runCatching {
                    android.util.Log.w(
                        "Crypto",
                        "decrypt: malformed v1 payload (missing IV separator)"
                    )
                }
                recordDecryptFailure(payload.orEmpty())
                return@runCatching ""
            }
            val iv = Base64.decode(body.substring(0, idx), Base64.NO_WRAP)
            val ct = Base64.decode(body.substring(idx + 1), Base64.NO_WRAP)
            // Sama seperti encryptOnce (issue #2477): kunci tak boleh
            // terinvalidasi di antara key() dan cipher.init.
            synchronized(KEY_LOCK) {
                failedGeneration = keyGeneration
                val cipher = Cipher.getInstance(TRANSFORMATION)
                cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, iv))
                String(cipher.doFinal(ct), Charsets.UTF_8)
            }
        }.getOrElse { e ->
            // Kegagalan dekripsi (blob korup, IV cacat, kunci Keystore
            // terinvalidasi) dulu ditelan senyap menjadi "" sehingga
            // pemanggil tak bisa membedakannya dari kredensial kosong
            // dan unduhan berautentikasi gagal sebagai 401 generik
            // tanpa jejak (issue #1077; sejajar log encrypt di berkas
            // ini dan jalur cookie #221). Kontrak "" dipertahankan;
            // yang berubah hanya jejaknya — kelas galat saja, tanpa
            // payload.
            android.util.Log.w(
                "Crypto",
                "decrypt failed (" + e.javaClass.simpleName + "), treating as empty"
            )
            // Kunci invalid permanen: invalidasi sekarang juga
            // (issue #2647), jangan menunggu encrypt berikutnya
            // untuk penyembuhan — ciphertext ini memang tak akan
            // pernah terdekripsi lagi, dan repository mempertahankan
            // blob tersimpan untuk field yang gagal.
            if (isKeyInvalidated(e)) invalidateKeyIfGeneration(failedGeneration)
            recordDecryptFailure(payload.orEmpty())
            ""
        }
    }

    /** AES AndroidKeyStore tersedia sejak API 23 = minSdk aplikasi. */
    @RequiresApi(Build.VERSION_CODES.M)
    private fun key(): SecretKey {
        cachedKey?.let { return it }
        synchronized(KEY_LOCK) {
            cachedKey?.let { return it }
            val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            if (keyDeletePending) {
                // Coba lagi penghapusan yang gagal (issue #2647);
                // masih gagal = jangan muat kunci invalid lama.
                if (ks.containsAlias(ALIAS)) ks.deleteEntry(ALIAS)
                keyDeletePending = false
            }
            val existing = (ks.getEntry(ALIAS, null) as? KeyStore.SecretKeyEntry)?.secretKey
            val k = existing ?: run {
                val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
                gen.init(
                    KeyGenParameterSpec.Builder(
                        ALIAS,
                        KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
                    )
                        .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                        .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                        .build()
                )
                gen.generateKey()
            }
            cachedKey = k
            return k
        }
    }

    private fun b64(bytes: ByteArray): String =
        Base64.encodeToString(bytes, Base64.NO_WRAP)
}
