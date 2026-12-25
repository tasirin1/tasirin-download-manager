package com.tasirin.httpdownloadmanager.util

import android.content.Context
import android.os.Build
import androidx.annotation.RequiresApi
import com.tasirin.httpdownloadmanager.R
import java.net.InetAddress
import java.net.Socket
import java.security.KeyStore
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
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
        // Floor TLS 1.2 (issue #1687): factory apa adanya masih
        // membiarkan perangkat lama menegosiasikan TLS 1.0/1.1 bila
        // server menawarkannya — bungkus agar tiap soket membatasi
        // protokol enabled ke 1.2/1.3.
        if (!tlsCompatNeedsManualTrustStore(Build.VERSION.SDK_INT)) {
            // API 24+ (issue #2548): network-security-config sudah
            // menegakkan trust-anchors system + dua root bundle yang
            // sama lewat factory platform bawaan koneksi ini.
            // Menggantinya dengan keystore manual dari
            // acceptedIssuers melewati NSC itu — CA yang dipasang
            // pengguna (yang NSC sengaja tak percayai) ikut terpercaya.
            // Jadi factory bawaan hanya dibungkus floor, trust-nya
            // tak disentuh.
            conn.sslSocketFactory = TlsFloorSocketFactory(conn.sslSocketFactory)
            return
        }
        // API 23: NSC belum ada, jadi store gabungan manual adalah
        // satu-satunya jalan menambah root yang hilang. Build yang
        // gagal (issue #2303) jatuh ke factory sistem ber-floor,
        // bukan factory platform polos tanpa lantai (downgrade
        // senyap); anchor ekstra saja yang hilang, bukan floor-nya.
        val ctx = sslContext(context)
        if (ctx == null) {
            android.util.Log.w(
                "TlsCompat", "SSLContext build failed; system factory with TLS floor"
            )
        }
        conn.sslSocketFactory = tlsFloorFactory(ctx?.socketFactory)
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
            // Jam mundur (issue #2480): selisih negatif bukan jeda
            // yang masih berjalan — coba bangun lagi.
            if (failedAt != 0L &&
                System.currentTimeMillis() - failedAt in 0 until SSL_BUILD_RETRY_MS
            ) return sslContext
            val built = build(context)
            if (built == null) {
                sslBuildFailedAtMs = System.currentTimeMillis()
            } else {
                sslContext = built.first
                // Build parsial (sebagian root gagal dimuat, issue
                // #2480) hanya segar selama jeda coba ulang, bukan
                // 24 jam: root yang hilang dicoba lagi semenit lagi.
                sslContextBuiltAtMs = if (built.second) {
                    System.currentTimeMillis()
                } else {
                    System.currentTimeMillis() -
                        SSL_CONTEXT_MAX_AGE_MS + SSL_BUILD_RETRY_MS
                }
            }
            return sslContext
        }
    }

    // Sengaja: gabung trust anchor sistem + root lama (Android 6-7) dalam SATU
    // store sehingga rantai cross-signed yang butuh kedua sisi tetap lolos.
    // (Sebelumnya: coba-sistem-lalu-ekstra; rantai gabungan selalu gagal dan
    // exception asli sistem tertutup exception ekstra.)
    /** Konteks + lengkap-tidaknya seluruh anchor yang termuat
     *  (sistem + root ekstra, issue #2560). */
    private fun build(context: Context): Pair<SSLContext, Boolean>? = runCatching {
        val systemTmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
        systemTmf.init(null as KeyStore?)
        val systemTm = systemTmf.trustManagers.filterIsInstance<X509TrustManager>()
            .firstOrNull() ?: return@runCatching null

        val cf = CertificateFactory.getInstance("X.509")
        val ks = KeyStore.getInstance(KeyStore.getDefaultType()).apply { load(null, null) }
        val systemIssuers = systemTm.acceptedIssuers
        var systemLoaded = 0
        systemIssuers.forEachIndexed { i, cert ->
            // Kegagalan memuat cert sistem ikut dihitung (issue
            // #2560): dulu build parsial semacam itu divonis
            // lengkap dan di-cache 24 jam.
            runCatching { ks.setCertificateEntry("sys-$i", cert) }
                .onSuccess { systemLoaded++ }
        }
        // Anchor sistem parsial/kosong: build ditolak (issue
        // #2598) agar apply() jatuh ke factory sistem ber-floor
        // yang sehat. Konteks gabungan yang kehilangan root
        // sistem membuat HTTPS ke host berantai root itu gagal
        // selama jeda coba ulang, padahal factory polos berhasil;
        // acceptedIssuers kosong juga bukan "lengkap" — konteks
        // ber-dua-root-bundle saja tak boleh di-cache 24 jam.
        if (!tlsSystemAnchorsUsable(systemLoaded, systemIssuers.size)) {
            return@runCatching null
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
        ctx to tlsBuildComplete(
            systemLoaded, systemIssuers.size, loaded, EXTRA_ROOTS.size
        )
    }.getOrNull()
}

/** Protokol TLS yang diizinkan (issue #1687): hanya 1.2/1.3. Tanpa
 *  floor ini, SSLContext("TLS") membiarkan perangkat lama
 *  menegosiasikan TLS 1.0/1.1 bila server menawarkannya. */
internal val TLS_FLOOR_PROTOCOLS = arrayOf("TLSv1.2", "TLSv1.3")

/** Potong daftar protokol yang diminta ke yang didukung soket
 *  (issue #1687): irisan dengan supported, dengan urutan yang
 *  diminta dipertahankan. Bila irisan kosong (perangkat tanpa 1.2/1.3
 *  — semestinya tak ada di minSdk 23), kembalikan default soket agar
 *  koneksi tetap bisa jalan daripada gagal total. Murni agar bisa
 *  di-unit-test. */
internal fun floorTlsProtocols(requested: Array<String>, supported: Array<String>): Array<String> {
    val ok = requested.filter { it in supported }
    return if (ok.isEmpty()) supported else ok.toTypedArray()
}

/** Factory ber-floor dari [delegate], atau factory sistem bila
 *  delegate null (build konteks gagal, issue #2303). */
internal fun tlsFloorFactory(delegate: SSLSocketFactory?): SSLSocketFactory =
    TlsFloorSocketFactory(
        delegate ?: SSLSocketFactory.getDefault() as SSLSocketFactory
    )

/** SSLSocketFactory yang memaksa floor TLS 1.2 (issue #1687):
 *  setiap soket yang dibuat membatasi protokol enabled ke irisan
 *  {TLSv1.2, TLSv1.3} ∩ supported. Mendelegasikan seluruh create ke
 *  factory asal; cipher suite dan hostname verification tak disentuh. */
internal class TlsFloorSocketFactory(
    private val delegate: SSLSocketFactory
) : SSLSocketFactory() {
    override fun getDefaultCipherSuites(): Array<String> = delegate.defaultCipherSuites
    override fun getSupportedCipherSuites(): Array<String> = delegate.supportedCipherSuites
    override fun createSocket(s: Socket, host: String, port: Int, autoClose: Boolean): Socket =
        floor(delegate.createSocket(s, host, port, autoClose))

    override fun createSocket(host: String, port: Int): Socket =
        floor(delegate.createSocket(host, port))

    override fun createSocket(host: String, port: Int, localHost: InetAddress, localPort: Int): Socket =
        floor(delegate.createSocket(host, port, localHost, localPort))

    override fun createSocket(host: InetAddress, port: Int): Socket =
        floor(delegate.createSocket(host, port))

    override fun createSocket(address: InetAddress, port: Int, localAddress: InetAddress, localPort: Int): Socket =
        floor(delegate.createSocket(address, port, localAddress, localPort))

    private fun floor(socket: Socket): Socket {
        if (socket is SSLSocket) {
            socket.enabledProtocols = floorTlsProtocols(TLS_FLOOR_PROTOCOLS, socket.supportedProtocols)
        }
        return socket
    }
}

/** SSLSocketFactory yang memaksa SNI = hostname asal untuk koneksi
 *  ter-pin (issue #2001): URL koneksi memakai literal IP hasil
 *  resolve, jadi tanpa ini SNI yang terkirim adalah literal IP (atau
 *  tak ada sama sekali) dan host yang memakai SNI untuk memilih
 *  sertifikat menyajikan sertifikat bawaan yang gagal verifikasi
 *  hostname. Semua pembuatan soket didelegasikan ke factory asal —
 *  hanya SNI yang ditambahkan, dan createSocket tak memulai handshake,
 *  jadi SNI dipasang sebelum handshake dimulai. Verifikasi hostname
 *  TIDAK disentuh di sini (urusan HostnameVerifier koneksi, yang
 *  memverifikasi nama asal). */
internal class PinnedSniSocketFactory(
    private val delegate: SSLSocketFactory,
    private val sniHost: String
) : SSLSocketFactory() {
    override fun getDefaultCipherSuites(): Array<String> = delegate.defaultCipherSuites
    override fun getSupportedCipherSuites(): Array<String> = delegate.supportedCipherSuites
    override fun createSocket(s: Socket, host: String, port: Int, autoClose: Boolean): Socket =
        withSni(delegate.createSocket(s, host, port, autoClose))

    override fun createSocket(host: String, port: Int): Socket =
        withSni(delegate.createSocket(host, port))

    override fun createSocket(host: String, port: Int, localHost: InetAddress, localPort: Int): Socket =
        withSni(delegate.createSocket(host, port, localHost, localPort))

    override fun createSocket(host: InetAddress, port: Int): Socket =
        withSni(delegate.createSocket(host, port))

    override fun createSocket(address: InetAddress, port: Int, localAddress: InetAddress, localPort: Int): Socket =
        withSni(delegate.createSocket(address, port, localAddress, localPort))

    private fun withSni(socket: Socket): Socket {
        if (socket is SSLSocket) {
            // API 24+ punya jalan publik (SSLParameters + SNIHostName);
            // API 23 (minSdk) tak punya — jalannya metode tersembunyi
            // setHostname (lihat applySniByReflection). Bila jalan
            // pertama gagal (mis. nama bergaris bawah ditolak
            // SNIHostName), jalan kedua dicoba sebagai cadangan;
            // bila keduanya gagal, koneksi tetap jalan tanpa SNI
            // eksplisit — host yang tak butuh SNI tetap lolos, host
            // SNI-dependent gagal verifikasi (gagal-tertutup secara
            // fungsi, bukan lubang: tak ada byte yang terkirim ke
            // host yang salah).
            if (Build.VERSION.SDK_INT >= 24) {
                if (!applySniParameters(socket, sniHost)) {
                    applySniByReflection(socket, sniHost)
                }
            } else {
                applySniByReflection(socket, sniHost)
            }
        }
        return socket
    }
}

/** Pasang SNI [host] pada [socket] lewat API publik SSLParameters
 *  (API 24+). True bila terpasang. False bila nama tak valid untuk SNI
 *  (SNIHostName menolak garis bawah, mis. `foo_bar.example` — padahal
 *  gerbang hostname repo sengaja menerima label bergaris bawah, issue
 *  #1925) atau soket menolak parameternya. Murni agar bisa
 *  di-unit-test (di JVM, tanpa Build.VERSION). */
@RequiresApi(24)
internal fun applySniParameters(socket: SSLSocket, host: String): Boolean = runCatching {
    val params = socket.sslParameters
    params.serverNames = listOf(SNIHostName(host))
    socket.sslParameters = params
    true
}.getOrDefault(false)

/** Pasang SNI [host] pada [socket] lewat metode tersembunyi
 *  `setHostname(String)` — metode yang sama dipakai tumpukan HTTP
 *  platform sendiri (OkHttp AndroidPlatform.configureTlsExtensions)
 *  untuk SNI di API 23, saat belum ada API publiknya. Hanya dipakai
 *  di API < 24 atau sebagai cadangan jalan publik; di API 23 akses
 *  metode tersembunyi tak dibatasi. True bila terpanggil. Murni agar
 *  bisa di-unit-test. */
internal fun applySniByReflection(socket: SSLSocket, host: String): Boolean = runCatching {
    val method = socket.javaClass.getMethod("setHostname", String::class.java)
    method.invoke(socket, host)
    true
}.getOrDefault(false)

/** Store trust manual hanya perlu di API 23 (issue #2548): mulai
 *  API 24 network-security-config menegakkan anchor system + root
 *  bundle lewat factory platform, dan menggantinya dengan keystore
 *  manual melewati penolakan CA pengguna di NSC. Murni. */
internal fun tlsCompatNeedsManualTrustStore(sdkInt: Int): Boolean = sdkInt < 24

/** Anchor sistem hasil gabungan hanya layak dipakai bila
 *  SELURUHNYA termuat dan memang ada (issue #2598); parsial atau
 *  kosong wajib jatuh ke factory sistem. Murni; ekspektasi
 *  dibuktikan port Python 1:1. */
internal fun tlsSystemAnchorsUsable(loaded: Int, total: Int): Boolean =
    total > 0 && loaded == total

/** Build konteks TLS lengkap hanya bila SELURUH anchor sistem dan
 *  root ekstra termuat (issue #2560); build parsial sisi ekstra
 *  hanya segar selama jeda coba ulang, parsial sisi sistem
 *  ditolak sama sekali (issue #2598). Murni. */
internal fun tlsBuildComplete(
    systemLoaded: Int,
    systemTotal: Int,
    extraLoaded: Int,
    extraTotal: Int
): Boolean = tlsSystemAnchorsUsable(systemLoaded, systemTotal) &&
    extraTotal > 0 && extraLoaded == extraTotal
