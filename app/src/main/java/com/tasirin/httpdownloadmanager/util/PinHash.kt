package com.tasirin.httpdownloadmanager.util

import java.security.SecureRandom
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

/** Hash PIN memakai PBKDF2 agar nilai disk tidak cepat di-brute-force. */
object PinHash {

    // Varian SHA-1 tersedia di semua versi yang didukung aplikasi
    // (minSdk 23); kekuatan datang dari salt acak dan iterasi tinggi,
    // bukan memakai API yang lebih baru dari lantai itu.
    private const val ALGORITHM = "PBKDF2WithHmacSHA1"
    private const val KEY_LENGTH_BITS = 256
    private const val SALT_BYTES = 16
    // Naik bertahap 100k -> 150k (hash lama 10k..500k tetap diverifikasi via parse).
    const val ITERATIONS = 150_000
    private const val MAX_PARSED_ITERATIONS = 500_000
    private const val MIN_ITERATIONS = 10_000
    private val HEX_RE = Regex("^[0-9a-f]+$")

    fun hash(pin: String): String {
        val salt = ByteArray(SALT_BYTES).also(SecureRandom()::nextBytes)
        return hash(pin, salt, ITERATIONS)
    }

    internal fun hash(pin: String, salt: ByteArray, iterations: Int = ITERATIONS): String {
        require(pin.isNotEmpty()) { "PIN must not be empty" }
        // Sejajar parse (issue #2552): salt bukan 16 byte dulu bisa
        // dibuat tetapi tak pernah terverifikasi.
        require(salt.size == SALT_BYTES) { "Salt must be $SALT_BYTES bytes" }
        // Sejajar parse (issue #2480): hash beriterasi <10.000 dulu
        // bisa dibuat tetapi tak pernah terverifikasi.
        require(iterations in MIN_ITERATIONS..MAX_PARSED_ITERATIONS) {
            "Invalid iteration count"
        }
        val digest = derive(pin, salt, iterations)
        return "$PREFIX_V2$iterations\$${Hex.encode(salt)}\$${Hex.encode(digest)}"
    }

    fun verify(pin: String, stored: String): Boolean {
        val parts = parse(stored) ?: return false
        val actual = runCatching {
            derive(pin, parts.salt, parts.iterations, parts.version)
        }.getOrNull() ?: return false
        return StoragePrefs.constantEquals(Hex.encode(actual), parts.digest)
    }

    /** Hash perlu ditulis ulang format/standar kini (issue #2480):
     *  format v1 (PIN non-ASCII bisa bertabrakan) atau iterasi di
     *  bawah standar. */
    fun needsRehash(stored: String): Boolean {
        val parts = parse(stored) ?: return false
        return parts.version < 2 || parts.iterations < ITERATIONS
    }

    fun isModern(stored: String): Boolean = parse(stored) != null

    /** Iterasi hash tersimpan (0 bila format tak dikenal): dipakai
     *  rehash naik-kelas pinMatches (issue #1799). */
    fun iterationsOf(stored: String): Int = parse(stored)?.iterations ?: 0

    private class Parsed(
        val iterations: Int,
        val salt: ByteArray,
        val digest: String,
        val version: Int
    )

    private fun parse(stored: String): Parsed? {
        val version = when {
            stored.startsWith(PREFIX_V2) -> 2
            stored.startsWith(PREFIX) -> 1
            else -> return null
        }
        val fields = stored.removePrefix(
            if (version == 2) PREFIX_V2 else PREFIX
        ).split('$')
        if (fields.size != 3) return null
        val iterations = fields[0].toIntOrNull()
            ?.takeIf { it in MIN_ITERATIONS..MAX_PARSED_ITERATIONS }
            ?: return null
        val salt = fields[1].hexToBytesOrNull() ?: return null
        // Panjang salt wajib persis SALT_BYTES (issue #1799): hash()
        // selalu menulis 16 byte, jadi salt lain berarti nilai itu
        // bukan terbitan aplikasi (ubahan tangan/korup) — dulu parse
        // menerimanya dan verify menghitung PBKDF2 di atas salt
        // lemah/asing itu.
        if (salt.size != SALT_BYTES) return null
        val digest = fields[2]
        if (digest.length != KEY_LENGTH_BITS / 4 || !HEX_RE.matches(digest)) return null
        return Parsed(iterations, salt, digest, version)
    }

    private fun derive(
        pin: String,
        salt: ByteArray,
        iterations: Int,
        version: Int = 2
    ): ByteArray {
        // PBKDF2WithHmacSHA1 memampatkan tiap char ke byte rendah
        // (issue #2480): PIN non-ASCII berbeda bisa bertabrakan.
        // Format v2 mengumpan hex SHA-256 atas byte UTF-8 PIN,
        // jadi seluruh titik kode ikut menentukan hash; v1 tetap
        // diverifikasi cara lama lalu di-rehash sesudah login sah.
        val material = if (version >= 2) {
            sha256Hex(pin)
        } else {
            pin
        }
        val spec = PBEKeySpec(material.toCharArray(), salt, iterations, KEY_LENGTH_BITS)
        val digest = SecretKeyFactory.getInstance(ALGORITHM).generateSecret(spec).encoded
        spec.clearPassword()
        return digest
    }

    private fun String.hexToBytesOrNull(): ByteArray? {
        if (isEmpty() || length % 2 != 0) return null
        // Validasi + konversi sekali jalan: versi lama menyapukan regex ke
        // seluruh string lalu alokasi substring per byte (tiap verify login).
        val out = ByteArray(length / 2)
        for (i in out.indices) {
            val hi = hexNibble(this[i * 2]) ?: return null
            val lo = hexNibble(this[i * 2 + 1]) ?: return null
            out[i] = ((hi shl 4) or lo).toByte()
        }
        return out
    }

    // Salt/digest kami selalu hex huruf kecil (Hex.encode): huruf besar
    // ditolak seperti HEX_RE agar penerimaan byte-identik dengan sebelumnya.
    private fun hexNibble(c: Char): Int? = when (c) {
        in '0'..'9' -> c - '0'
        in 'a'..'f' -> c - 'a' + 10
        else -> null
    }

    private const val PREFIX = "\$pbkdf2-sha1\$"
    private const val PREFIX_V2 = "\$pbkdf2-sha1-v2\$"
}
