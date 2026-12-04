package com.tasirin.httpdownloadmanager.util

import android.content.Context
import com.tasirin.httpdownloadmanager.R
import java.security.KeyStore
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

/**
 * Android 6-7 tidak menyimpan root CA Let's Encrypt (ISRG Root X1) dan
 * DigiCert Global Root G2, jadi HTTPS ke GitHub (release-assets, api,
 * dll) gagal dengan "Trust anchor for certification path not found".
 * Util ini menambah kedua root itu sebagai anchor tambahan. Hostname
 * verification tetap aktif — hanya menambah trust anchor, tidak
 * menonaktifkan verifikasi apa pun.
 *
 * Residual yang disadari (issue #1686): kedua root ini pun secara
 * teknis mengesampingkan root yang sengaja dimatikan pengguna di
 * Trusted credentials — API publik tak bisa membedakan "root belum ada
 * di perangkat lama" dari "root sengaja dimatikan", jadi pembedaan itu
 * tak mungkin. Root Sectigo R46 sengaja TIDAK di-bundle (#1686):
 * unduhan dari CDN berantai Sectigo R46 kini gagal validasi di
 * Android 6-7; ISRG X1 + DigiCert G2 dipertahankan karena kanal
 * update GitHub aplikasi sendiri membutuhkannya.
 */
object TlsCompat {

    private val EXTRA_ROOTS = listOf(
        R.raw.isrg_root_x1,
        R.raw.digicert_global_root_g2
    )

    @Volatile
    private var sslContext: SSLContext? = null

    /** Waktu build SSLContext yang sedang di-cache (issue #1686). */
    @Volatile
    private var sslContextBuiltAtMs = 0L

    /** Stempel kegagalan build terakhir untuk jeda coba ulang (#692). */
    @Volatile
    private var sslBuildFailedAtMs = 0L

    private const val SSL_BUILD_RETRY_MS = 60_000L

    /** Umur maksimum SSLContext hasil build (issue #1686): cache
     *  selamanya berarti perubahan trust store sistem (mis. root
     *  dimatikan pengguna) tak berlaku sampai proses mati. */
    internal const val SSL_CONTEXT_MAX_AGE_MS = 24L * 60 * 60 * 1000

    /** Murni agar bisa di-unit-test: true bila umur cache masih segar.
     *  Umur negatif (jam mundur) dianggap basi — lebih aman membangun
     *  ulang daripada memperpanjang kepercayaan. */
    internal fun isCacheFresh(ageMs: Long): Boolean =
        ageMs in 0 until SSL_CONTEXT_MAX_AGE_MS

    fun apply(conn: HttpsURLConnection, context: Context) {
        val ctx = sslContext(context) ?: return
        conn.sslSocketFactory = ctx.socketFactory
    }

    private fun sslContext(context: Context): SSLContext? {
        sslContext?.let { ctx ->
            if (isCacheFresh(System.currentTimeMillis() - sslContextBuiltAtMs)) return ctx
        }
        synchronized(this) {
            sslContext?.let { ctx ->
                if (isCacheFresh(System.currentTimeMillis() - sslContextBuiltAtMs)) return ctx
            }
            // Kegagalan build ikut di-cache sesaat (issue #692): hasil
            // null tak pernah disimpan, jadi perangkat yang TLS-nya
            // rusak membangun ulang KeyStore penuh di SETIAP koneksi.
            // Jeda coba ulang memberi jalan pulih tanpa badai bangun.
            // Bila ada ctx basi, tetap pakai itu selama jeda (issue
            // #1686) — lebih baik daripada tanpa anchor ekstra.
            val failedAt = sslBuildFailedAtMs
            if (failedAt != 0L &&
                System.currentTimeMillis() - failedAt < SSL_BUILD_RETRY_MS
            ) return sslContext
            val built = build(context)
            if (built == null) {
                sslBuildFailedAtMs = System.currentTimeMillis()
            } else {
                sslContext = built
                sslContextBuiltAtMs = System.currentTimeMillis()
            }
            return sslContext
        }
    }

    // Sengaja: gabung trust anchor sistem + root lama (Android 6-7) dalam SATU
    // store sehingga rantai cross-signed yang butuh kedua sisi tetap lolos.
    // (Sebelumnya: coba-sistem-lalu-ekstra; rantai gabungan selalu gagal dan
    // exception asli sistem tertutup exception ekstra.)
    private fun build(context: Context): SSLContext? = runCatching {
        val systemTmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
        systemTmf.init(null as KeyStore?)
        val systemTm = systemTmf.trustManagers.filterIsInstance<X509TrustManager>()
            .firstOrNull() ?: return@runCatching null

        val cf = CertificateFactory.getInstance("X.509")
        val ks = KeyStore.getInstance(KeyStore.getDefaultType()).apply { load(null, null) }
        systemTm.acceptedIssuers.forEachIndexed { i, cert ->
            runCatching { ks.setCertificateEntry("sys-$i", cert) }
        }
        var loaded = 0
        for (resId in EXTRA_ROOTS) {
            runCatching {
                val cert = context.resources.openRawResource(resId).use {
                    cf.generateCertificate(it) as X509Certificate
                }
                ks.setCertificateEntry("root-$resId", cert)
                loaded++
            }
        }
        if (loaded == 0) return@runCatching null

        val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
        tmf.init(ks)
        val tm = tmf.trustManagers.filterIsInstance<X509TrustManager>()
            .firstOrNull() ?: return@runCatching null
        val ctx = SSLContext.getInstance("TLS")
        ctx.init(null, arrayOf<X509TrustManager>(tm), null)
        ctx
    }.getOrNull()
}
