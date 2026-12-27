package com.tasirin.httpdownloadmanager.download

import android.annotation.SuppressLint
import android.content.Context
import android.net.Uri
import android.os.Looper
import android.os.SystemClock
import android.util.Base64
import androidx.core.content.edit
import androidx.core.net.toUri
import com.tasirin.httpdownloadmanager.App
import com.tasirin.httpdownloadmanager.data.DownloadItem
import com.tasirin.httpdownloadmanager.data.DownloadItemCodec
import com.tasirin.httpdownloadmanager.data.DownloadRepository
import com.tasirin.httpdownloadmanager.data.DownloadSegment
import com.tasirin.httpdownloadmanager.data.DownloadState
import com.tasirin.httpdownloadmanager.remote.ServerSecurity
import com.tasirin.httpdownloadmanager.util.FileNames
import com.tasirin.httpdownloadmanager.util.FileSaver
import com.tasirin.httpdownloadmanager.util.Formats
import com.tasirin.httpdownloadmanager.util.Hex
import com.tasirin.httpdownloadmanager.util.dirStillCanonical
import com.tasirin.httpdownloadmanager.util.isPlantedSymlink
import com.tasirin.httpdownloadmanager.util.openNoFollowInput
import com.tasirin.httpdownloadmanager.util.openNoFollowRandomAccess
import com.tasirin.httpdownloadmanager.util.openPartNoFollowOutput
import com.tasirin.httpdownloadmanager.util.MimeTypes
import com.tasirin.httpdownloadmanager.util.StorageCleanup
import com.tasirin.httpdownloadmanager.util.NotificationHelper
import com.tasirin.httpdownloadmanager.util.Crypto
import com.tasirin.httpdownloadmanager.util.StoragePrefs
import com.tasirin.httpdownloadmanager.util.TlsCompat
import com.tasirin.httpdownloadmanager.util.PinnedSniSocketFactory
import com.tasirin.httpdownloadmanager.util.SocialMediaExtractor
import com.tasirin.httpdownloadmanager.util.adaptiveTempBase
import com.tasirin.httpdownloadmanager.util.adaptiveTempsDisposable
import com.tasirin.httpdownloadmanager.util.decodePercentEncoded
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlin.random.Random
import kotlin.coroutines.coroutineContext
import java.io.BufferedOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.math.BigInteger
import java.net.HttpURLConnection
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.HttpsURLConnection
import java.net.URL
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

import java.net.HttpCookie
import java.net.CookieManager
import java.net.CookiePolicy
import java.net.URI
import org.json.JSONArray
import org.json.JSONObject
class DownloadEngine(appContext: Context) {
    // Engine hidup seumur proses (disimpan statis di App.engine): simpan
    // Application context saja, jangan pernah Activity (anti-leak).
    @SuppressLint("StaticFieldLeak")
    private val context: Context = appContext.applicationContext
        .also { SocialMediaExtractor.init(it) }
    private val fileSaver by lazy { FileSaver(context) }

    // Penjaga ruang agregat antar unduhan paralel (issue #2736).
    private val aggregateSpaceGuard = AggregateSpaceGuard(MIN_FREE_BYTES)

    /** Catat tulis [bytes] ke volume [volumeKey]; lempar bila
     *  ruang segar volume itu sudah di bawah cadangan. */
    private fun noteAggregateWritten(
        volumeKey: String,
        bytes: Long,
        freeBytes: () -> Long?
    ) {
        if (aggregateSpaceGuard.noteWritten(volumeKey, bytes, freeBytes)) {
            throw IOException("Storage almost full (aggregate guard)")
        }
    }

    // Cookie manager in-memory: store per-host cookies so subsequent requests
    // can carry server-set session cookies (helps sites that require cookies,
    // but does not bypass Cloudflare JS challenges).
    // Asal cookie per kunci nama+domain+path (issue #2026, #2501): CookieStore
    // platform tidak menyimpan host pemasang — tanpa catatan ini blob
    // persisten tak bisa membedakan cookie sah dari cookie racun
    // lintas-domain pra-#1956. Dicatat saat put(), dipakai persist
    // untuk menulis kunci "origin" ke blob, dan dipakai muat untuk
    // memvonis scope dengan kebijakan yang sama seperti put().
    private val cookieOrigins = ConcurrentHashMap<String, String>()

    // Skema pasang tiap cookie (issue #2028): true bila terakhir
    // dipasang lewat https — dipakai gerbang turun-skema #1924 di
    // sisi kirim (cookie yang dipasang lewat https tak boleh turun ke
    // http polos). Kunci sama dengan cookieOrigins (nama+domain+path).
    // Dipersist ke blob bersama cookie dan dipulihkan saat muat
    // (issue #2082) — tanpanya gerbang ini mati sesudah restart.
    private val cookieSetHttps = ConcurrentHashMap<String, Boolean>()

    // Jejak host-only tiap cookie (issue #2137): true bila
    // `Set-Cookie` pemasangnya TANPA atribut Domain — menurut RFC
    // 6265 §5.4 cookie itu hanya boleh ke host persis pemasangnya,
    // bukan ke subdomain. `HttpCookie` sendiri tak punya jejak ini:
    // `acceptedResponseCookies` mengisi `domain` dengan host peminta
    // sehingga bentuk tersimpannya tak bisa dibedakan dari cookie
    // ber-`Domain` — tanpa peta ini `jarCookieHeaderFor` menilai
    // kirim dengan suffix-match dan cookie sesi host-only bocor ke
    // subdomain mana pun. Kunci sama dengan cookieOrigins
    // (nama+domain+path); dipersist ke blob dan dipulihkan saat muat
    // seperti cookieSetHttps, supaya gerbang ini hidup lintas
    // restart. Blob lama tanpa kunci "hostOnly" dipulihkan
    // gagal-tertutup lewat restoredCookieHostOnly.
    private val cookieHostOnly = ConcurrentHashMap<String, Boolean>()

    // Waktu kedaluwarsa absolut cookie (issue #2444): HttpCookie.maxAge
    // adalah durasi asal dari Set-Cookie, bukan sisa umur, dan waktu
    // buatnya tak bisa dibaca — persist yang menulis expAt = sekarang +
    // maxAge penuh memperpanjang umur cookie tiap unduhan selesai,
    // sehingga cookie tak pernah mati lintas restart. Kedaluwarsa
    // absolut dicatat sekali saat cookie dipasang (recordCookieOrigins)
    // atau dimuat dari blob, lalu persist menulis nilai yang sama persis.
    // Kunci sama dengan cookieOrigins (nama+domain+path).
    private val cookieExpiresAt = ConcurrentHashMap<String, Long>()

    // Kebijakan ber-scope (issue #1956), BUKAN CookiePolicy.ACCEPT_ALL:
    // put() bawaan java.net.CookieManager tidak memeriksa Domain sama
    // sekali sebelum shouldAccept, jadi ACCEPT_ALL membiarkan server mana
    // pun menanam cookie untuk domain mana pun / akhiran publik (.co.uk,
    // .github.io) yang lalu terkirim ke host korban. Kebijakan ini hanya
    // menerima cookie host-only atau Domain yang suffix host peminta dan
    // bukan akhiran publik; pengecualian apa pun gagal-tertutup (cookie
    // dibuang, bukan diterima).
    private val cookieManager = object : CookieManager(null, CookiePolicy { uri, cookie ->
        runCatching {
            SocialMediaExtractor.isDownloadCookieDomainAcceptable(uri?.host, cookie?.domain)
        }.getOrDefault(false)
    }) {
        // Catat asal sebelum super.put() memvonis (issue #2026): asal
        // adalah satu-satunya bukti scope yang hilang di CookieStore,
        // jadi harus ditangkap di sini — sesudah masuk store, cookie
        // tak lagi bisa dibedakan dari cookie ber-Domain sama yang
        // ditanam host lain. Hanya cookie yang lolos kebijakan yang
        // dicatat: yang ditolak tak pernah masuk store, jadi asalnya
        // tak boleh menimpa entri sah berkunci sama.
        // URI literal IP DIBUANG (issue #2028): koneksi engine dibuka
        // ke URL literal hasil pinning, jadi put() platform selalu
        // menerima URI ber-host IP literal — handler tak bisa
        // membedakan stand-in pin (a-contoh.com) dari host literal
        // asli. Menyimpan di bawah IP berarti cookie sesi host-only
        // terkunci ke IP itu lalu terkirim ke host LAIN yang berbagi
        // IP yang sama, dan kebijakan Domain dinilai terhadap IP
        // (Domain= sah dibuang diam-diam). Panen Set-Cookie yang sah
        // dilakukan eksplisit di openAuthenticatedConnection lewat
        // storeResponseCookies (hostname asal dikenal di sana).
        override fun put(uri: URI?, responseHeaders: Map<String, List<String>>) {
            val host = uri?.host?.trim()?.lowercase(Locale.ROOT)?.trimEnd('.').orEmpty()
            if (host.isEmpty() || isIpLiteral(host)) return
            val beforeIdentities = runCatching {
                cookieStore.cookies.map {
                    cookieIdentityKey(it.name, it.domain.orEmpty(), it.path.orEmpty())
                }.toSet()
            }.getOrDefault(emptySet())
            recordCookieOrigins(host, responseHeaders, uri?.scheme, uri?.path.orEmpty())
            super.put(uri, responseHeaders)
            // Plafon jar (issue #2500): super.put platform menyimpan
            // tanpa batas jumlah/ukuran, jadi kelebihan dibuang di
            // sini (cookie lama dipertahankan) dan peta metadata
            // dipangkas ke cookie yang benar-benar hidup.
            enforceCookieJarCaps(beforeIdentities)
            // Cookie ber-atribut Secure yang dipasang lewat http polos
            // ditolak (issue #2449, RFC 6265bis): origin tak-aman tak
            // boleh menanam/menimpa cookie Secure — recordCookieOrigins
            // sudah menolak mencatatnya, tetapi super.put platform tetap
            // menyimpannya, jadi entri Secure berkunci sama dibuang dari
            // store di sini. Cookie Secure sah lama berkunci sama ikut
            // terbuang bila ditimpa tanaman http: gagal-tertutup, sesi
            // login ulang lebih murah daripada fiksasi sesi.
            if (uri?.scheme.equals("http", ignoreCase = true)) {
                val planted = acceptedResponseCookies(
                    host, responseHeaders, requestPath = uri?.path.orEmpty()
                )
                    .filter { it.secure }
                    .map {
                        cookieIdentityKey(it.name, it.domain.orEmpty(), it.path.orEmpty())
                    }
                    .toSet()
                if (planted.isNotEmpty()) {
                    cookieStore.cookies
                        .filter {
                            it.secure &&
                                cookieIdentityKey(
                                    it.name, it.domain.orEmpty(), it.path.orEmpty()
                                ) in planted
                        }
                        .forEach { runCatching { cookieStore.remove(null, it) } }
                    retainCookieMetadata()
                }
            }
        }

        // Kirim ter-scope (issue #2028): get() bawaan mengirim cookie
        // store yang domain-nya cocok dengan URI — untuk koneksi
        // ter-pin URI itu ber-host IP literal, jadi cookie sesi
        // a-contoh.com terkirim ke evil.com yang berbagi IP yang sama
        // (termasuk lewat http polos), melewati gerbang #2000/#1924
        // yang hanya menutup header manual. URI literal IP selalu
        // kosong: pengiriman jar untuk koneksi ter-pin dilakukan
        // eksplisit di applyAuthHeaders lewat jarCookieValuesFor
        // (hostname asal + skema + path dinilai di sana). URI
        // hostname (koneksi tak ter-pin) tetap memakai store, dengan
        // saringan turun-skema #1924: cookie yang dipasang lewat
        // https tak boleh turun ke http. Saringan host-only #2137
        // berlaku untuk SEMUA skema: get() bawaan memakai
        // suffix-match platform sehingga cookie host-only ikut
        // terkirim ke subdomain — nama yang bocor itu disaring di
        // sini, mengikuti pola yang sama dengan saringan https.
        override fun get(uri: URI?, requestHeaders: Map<String, List<String>>): Map<String, List<String>> {
            val host = uri?.host?.trim()?.lowercase(Locale.ROOT)?.trimEnd('.').orEmpty()
            if (host.isEmpty() || isIpLiteral(host)) return emptyMap()
            val scheme = uri?.scheme.orEmpty()
            val out = super.get(uri, requestHeaders)
            val hostOnlyNames = hostOnlyCookieNamesFor(host, cookieHostOnly)
            if (!scheme.equals("http", ignoreCase = true)) {
                if (hostOnlyNames.isEmpty()) return out
                return stripCookieNames(out, hostOnlyNames)
            }
            val httpsNames = httpsSetCookieNamesFor(host, cookieSetHttps)
            val stripNames = httpsNames + hostOnlyNames
            if (stripNames.isEmpty()) return out
            return stripCookieNames(out, stripNames)
        }

        // Buang pasangan cookie yang namanya ada di [stripNames] dari
        // nilai header `Cookie`/`Cookie2` hasil get() bawaan — dipakai
        // saringan turun-skema #1924 dan saringan host-only #2137.
        // Pasangan malformed (tanpa '=') dipertahankan apa adanya,
        // bukan dibuang (pola yang sama dengan
        // stripHttpsSetCookies di jalur jar).
        private fun stripCookieNames(
            headers: Map<String, List<String>>,
            stripNames: Set<String>
        ): Map<String, List<String>> {
            val filtered = HashMap<String, List<String>>()
            for ((key, values) in headers) {
                if (key.equals("Cookie", ignoreCase = true) ||
                    key.equals("Cookie2", ignoreCase = true)
                ) {
                    val kept = values.map { stripHttpsSetCookies(it, stripNames) }
                        .filter { it.isNotEmpty() }
                    if (kept.isNotEmpty()) filtered[key] = kept
                } else {
                    filtered[key] = values
                }
            }
            return filtered
        }
    }.also {
        // Jangan menimpa CookieHandler global bila sudah dipegang pihak lain
        // (mis. WebView/test); klaim hanya bila belum ada atau milik sendiri.
        val current = runCatching { java.net.CookieHandler.getDefault() }.getOrNull()
        if (current == null || current === it) {
            runCatching { java.net.CookieHandler.setDefault(it) }
        }
        // loadPersistedCookies() TIDAK lagi di sini: baca + parse cookie
        // persisten ikut muatan latar di init (#242), bukan main thread.
    }

    /** Buka koneksi; untuk https tambahkan trust anchor CA lama (Android 6-7).
     *  Pinning IP (issue #2001): koneksi TIDAK dibuka dari hostname —
     *  [openPinnedConnection] me-resolve SEKALI, memvonis hasilnya, lalu
     *  membuka koneksi ke alamat yang sudah divonis itu, jadi jawaban DNS
     *  tak bisa berganti antara cek dan konek (TOCTOU DNS-rebinding).
     *  Bila pemanggil sudah memvonis lewat [loopbackVerdictWithAddresses]
     *  (issue #2236), alamat hasil vonis itu diteruskan lewat [pinnedAddrs]
     *  supaya host yang sama tak di-resolve kedua kalinya — alamat
     *  terusan sudah lolos vonis yang sama, jadi vonisnya tak melemah.
     *  Pemanggil tetap memakai URL hostname (Referer/origin/kredensial
     *  dinilai dari nama itu); penulisan ulang ke literal hanya terjadi
     *  di dalam koneksi ini. */
    private fun openConn(
        url: String,
        pinnedAddrs: List<java.net.InetAddress>? = null
    ): HttpURLConnection {
        return openPinnedConnection(url, pinnedAddrs = pinnedAddrs) { conn ->
            if (conn is HttpsURLConnection) TlsCompat.apply(conn, context)
        }
    }

    private val repository = DownloadRepository(context)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val jobs = ConcurrentHashMap<String, Job>()

    // Nama berkas attempt terdaftar per id (issue #2857): partial
    // diturunkan dari nama, jadi attempt baru bernama sama (id baru
    // sesudah cancel + tambah ulang) tak boleh jalan selagi attempt
    // lama bernama sama masih unwind. Isinya SEMUA nama yang pernah
    // dipakai attempt itu (issue #2929): klaim nama tengah attempt
    // (claimUniqueFileName/settleClaimedFileName/publish) menambah
    // nama efektifnya, nama awal tak dibuang karena partial lama
    // bisa masih dibaca/ditulis selagi unwind. Dicabut utuh dari
    // invokeOnCompletion job pemiliknya, sejajar jobs.
    private val attemptFileNames =
        ConcurrentHashMap<String, MutableSet<String>>()

    /** Catat nama efektif attempt yang sedang berjalan (issue
     *  #2929). Hanya menambah bila registrasi launch masih ada:
     *  klaim di luar attempt tak boleh membuat entri yatim yang tak
     *  ada invokeOnCompletion-nya untuk mencabut. */
    private fun registerAttemptFileName(itemId: String, name: String) {
        attemptFileNames[itemId]?.add(name)
    }

    /** Batalkan job attempt TANPA mencabut registrasinya (issue
     *  #2857): pembatalan coroutine tidak menginterupsi seksi
     *  blocking (DNS, publish, checksum, remux), jadi job lama bisa
     *  masih menulis partial/publish sesudah pause/cancel. Entri
     *  jobs yang dipertahankan membuat launchItem menolak attempt
     *  kedua sampai invokeOnCompletion job lama benar-benar jalan
     *  (yang lalu memanggil startQueued untuk item PENDING hasil
     *  resume cepat). */
    private fun cancelAttemptJob(id: String) {
        jobs[id]?.cancel()
    }

    // Penerus monitor yang menunggu hasil verifikasi checksum (#215):
    // id penerus -> penggantian terparkir. Dipensiunkan commitReplacement,
    // dipulihkan rollbackReplacement.
    private data class PendingReplacement(
        val predecessor: DownloadItem,
        /** Berkas byte pendahulu asli (nama .replaced); null bila
         *  pendahulu murni URI MediaStore tanpa berkas lokal yang bisa
         *  digeser (issue #2448) — pendahulunya tetap diparkir dan baru
         *  dihapus commitReplacement sesudah penerus terbukti. */
        val backup: File?,
        /** Byte percobaan finalisasi sebelumnya yang belum terverifikasi
         *  (#249): ada hanya bila .replaced asli sudah ada saat publishItem
         *  berjalan lagi — dibuang di commit maupun rollback. */
        val stale: File? = null
    )

    private val pendingReplacements =
        ConcurrentHashMap<String, PendingReplacement>()
    /** Id penerus yang penggantiannya SUDAH di-commit (cadangan +
     *  entri pendahulu sudah dibuang) tetapi finalisasinya belum
     *  ditandai COMPLETED (issue #2661): berkas terbit penerus kini
     *  satu-satunya salinan versi mana pun, jadi remove()/cancel() pada
     *  jendela ini (organize auto-sort bisa berdetik-detik) ditolak
     *  alih-alih menghapus kedua versi sekaligus — finalisasi
     *  dituntaskan menjadi COMPLETED (pola #780), sesudah itu
     *  remove sah lagi. Penanda dicabut completePublished sesudah
     *  penulisan COMPLETED dan handleFailure bila finalisasi gagal
     *  sesudah commit. Murni memori: proses mati di jendela ini
     *  kembali ke keadaan lama (penerus belum COMPLETED, berkas
     *  terbit ada di disk). */
    private val committedReplacements: MutableSet<String> =
        Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())
    private val retryAttempts = ConcurrentHashMap<String, Int>()


    // Throttle attempt yang sedang berjalan per item (issue #747):
    // setLimitAndPriority mendorong batas baru ke throttle aktif agar
    // perubahan limit per-item berlaku langsung di tengah unduhan.
    // Entri dicabut berpasangan-nilai dari invokeOnCompletion job
    // attempt yang mendaftarkannya.
    private val activeThrottles = ConcurrentHashMap<String, SpeedThrottle>()
    // Set concurrent via newSetFromMap (bukan ConcurrentHashMap.newKeySet):
    // newKeySet/KeySetView butuh API 24 — di Android 6 (minSdk 23) lempar
    // NoSuchMethodError saat engine dibangun (crash tiap startup); Set polos
    // aman di semua API.
    // Penanda retry tertunda membawa TOKEN GENERASI per jadwal (issue
    // #865): job tunda hanya boleh bertindak bila tokennya masih yang
    // terdaftar — job basi tak boleh mencabut penanda jadwal lebih baru.
    private val pendingRetryTokens = ConcurrentHashMap<String, Long>()
    private val retryTokenSeq = java.util.concurrent.atomic.AtomicLong(0)
    /** Id pendahulu yang flag monitor-nya DISENTUH eksplisit pengguna
     *  selama jendela penerusnya (issue #521): sentuhan pengguna selalu
     *  menang atas pemulihan otomatis #512/#518/#520. Murni memori —
     *  proses mati mengembalikannya ke perilaku pulih-standar, bukan
     *  regresi. */
    private val monitorSentuhanPengguna: MutableSet<String> =
        Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())

    /** Kursor rotasi tick monitor berbasis IDENTITAS (issue
     *  #2671): id target tertunda pertama tick sebelumnya, plus
     *  indeks terakhirnya sebagai fallback bila item itu hilang
     *  dari daftar. Hanya disentuh monitorLoop (satu coroutine).
     *  Murni memori — proses mati mulai dari kepala lagi, bukan
     *  regresi kelaparan (rotasi berjalan lagi sejak tick pertama). */
    private var monitorCursorId: String? = null
    private var monitorCursorFallback = 0

    /** URL sosial media original per item (YouTube/TikTok/etc) — disimpan saat ekstraksi
     *  menghasilkan URL langsung; dipakai untuk re-extract saat URL CDN kedaluwarsa. */
    private val originalSocialUrls = ConcurrentHashMap<String, String>()
    private val activeConns = ConcurrentHashMap<String, MutableSet<HttpURLConnection>>()
    // Serialisasi operasi berkas item selesai (issue #2456): rename
    // dulu @Synchronized (monitor engine) sedangkan move/remove tidak
    // terserialisasi terhadapnya — remove yang menyela rename bisa
    // menghapus berkas/catatan di tengah rename dan meninggalkan
    // berkas hasil rename yatim, move+rename bersamaan mencatat
    // nama/path dari operasi yang kalah. Ketiganya kini berbagi kunci
    // sempit ini (bukan monitor engine: salin berkas move tak perlu
    // memblokir updateItem/progres selama penyalinan).
    private val fileOpsLock = Any()
    private val speedTracker = SpeedTracker()
    private var saveJob: Job? = null
    private var progressSaveJob: Job? = null
    private var lastProgressSaveAt = 0L
    // URL yang pernah gagal di sesi ini, PER ITEM (issue #953): cadangan
    // yang sama tidak dicoba berulang-ulang oleh item yang sama (hemat
    // waktu saat ISP/proxy menolak beberapa host), tetapi kegagalan
    // transien satu item tidak boleh membuang mirror item lain yang
    // berbagi URL cermin yang sama — kunci entri adalah id item + URL.
    // LinkedHashMap(accessOrder=true) = LRU otomatis — akses terakhir dipindah
    // ke akhir, sehingga eviction selalu membuang entry paling tua.
    // Dipakai dari multiple coroutines (handleFailure + runDownload).
    private val failedUrlLock = Any()
    private val failedUrls = LinkedHashMap<String, Boolean>(0, 0.75f, true)
    private val FAILED_URLS_MAX = 256

    private fun rememberFailedUrl(itemId: String, url: String) {
        synchronized(failedUrlLock) {
            failedUrls["$itemId\n$url"] = true
            // Evict LRU: bila melebihi batas, buang setengah yang paling tua
            if (failedUrls.size > FAILED_URLS_MAX) {
                val iter = failedUrls.keys.iterator()
                var drop = failedUrls.size / 2
                while (iter.hasNext() && drop > 0) { iter.next(); iter.remove(); drop-- }
            }
        }
    }

    private fun isFailedUrl(itemId: String, url: String): Boolean = synchronized(failedUrlLock) {
        failedUrls.containsKey("$itemId\n$url")
    }

    // Cached maxConcurrent — hindari recompute dari SharedPreferences tiap cek.
    // Ditulis jalur pengaturan dan dibaca thread IO: wajib terlihat lintas
    // thread, jadi @Volatile (issue #369).
    @Volatile private var cachedMaxConcurrent: Int = StoragePrefs.maxConcurrent(context)

    fun refreshMaxConcurrent() {
        cachedMaxConcurrent = StoragePrefs.maxConcurrent(context)
        // Batas yang NAIK wajib langsung menggerakkan antrean (issue
        // #503): tanpa pemicu ini item PENDING tak pernah dinilai ulang
        // terhadap batas baru dan slot tambahan menganggur sampai ada
        // unduhan aktif yang selesai sendiri. startQueued aman dan
        // idempoten — ia menilai ulang slot dan melewati item yang
        // sedang backoff retry.
        startQueued()
    }

    // Cached timeout values — hindari recompute dari SharedPreferences tiap koneksi
    @Volatile private var connectTimeoutMs: Int = StoragePrefs.getConnectTimeoutSec(context) * 1000
    @Volatile private var readTimeoutMs: Int = StoragePrefs.getReadTimeoutSec(context) * 1000

    fun refreshTimeouts() {
        connectTimeoutMs = StoragePrefs.getConnectTimeoutSec(context) * 1000
        readTimeoutMs = StoragePrefs.getReadTimeoutSec(context) * 1000
    }

    // Cached User-Agent — baca SharedPreferences tiap koneksi (segmen x retry)
    // hanya membuang lock + lookup; pola sama seperti timeout di atas.
    @Volatile private var cachedUserAgent: String = StoragePrefs.getUserAgent(context)

    fun refreshUserAgent() {
        cachedUserAgent = StoragePrefs.getUserAgent(context)
    }

    @Volatile
    private var interruptedResumed = false

    /** Gerbang muatan awal (#242): selesai sesudah antrean + cookie
     *  persisten terpasang dari latar. Simpan/resume/cleanup menunggu
     *  gerbang ini agar daftar yang belum utuh tidak menimpa data
     *  tersimpan atau membersihkan partial milik item yang belum termuat. */
    private val loadGate = CompletableDeferred<Unit>()
    // Antrean aksi yang ditunda sampai gerbang muat terbuka (#318):
    // dulu tiap pemanggil pre-gate melepas launch await sendiri —
    // resumeAll yang dipanggil berkali-kali selama start melepas
    // banyak coroutine yang bangun bersamaan dan urutannya tak
    // dijamin. Kini satu job penunggu menjalankan aksi terdaftar
    // berurutan; kunci yang sama terdaftar dua kali digabung.
    private val deferredGateLock = Any()
    private val deferredGateQueue = ArrayDeque<Pair<String, () -> Unit>>()
    private var deferredGateJobActive = false

    private fun deferUntilLoaded(key: String, action: () -> Unit) {
        val startJob = synchronized(deferredGateLock) {
            // Kunci yang sama didaftarkan ulang: entri lama dibuang dan
            // pendaftaran baru masuk di ekor (issue #960) — niat TERAKHIR
            // pengguna yang menang. Dulu pendaftaran ulang dibuang,
            // sehingga pola Jeda-Lanjut-Jeda selama muatan awal berakhir
            // Lanjut. Penggabungan panggilan identik beruntun tetap
            // terjaga: antrean tak pernah memuat dua entri berkunci sama.
            deferredGateQueue.removeIf { it.first == key }
            deferredGateQueue.addLast(key to action)
            if (deferredGateJobActive) {
                false
            } else {
                deferredGateJobActive = true
                true
            }
        }
        if (!startJob) return
        scope.launch {
            loadGate.await()
            while (true) {
                val next = synchronized(deferredGateLock) {
                    if (deferredGateQueue.isEmpty()) {
                        deferredGateJobActive = false
                        null
                    } else {
                        deferredGateQueue.removeFirst()
                    }
                } ?: break
                // Satu aksi yang melempar tak boleh membunuh drain
                // (issue #390): coroutine yang mati di sini meninggalkan
                // deferredGateJobActive=true selamanya sehingga semua
                // aksi tunda berikutnya hilang diam-diam. Tangkap, catat,
                // dan lanjutkan ke aksi berikutnya.
                runCatching { next.second() }
                    .onFailure { App.logEvent("Deferred action failed (${next.first}): ${it.message?.take(60)}") }
            }
        }
    }
    // True bila ada mutasi yang meminta simpan selama gerbang muat
    // masih tertutup (scheduleSave/flushSave teredam diam-diam):
    // flush penutup init wajib menghormatinya, kalau tidak mutasi
    // pre-gate seperti remove() hilang tak tersimpan (#304).
    @Volatile
    private var saveDeferredPreGate = false

    /** Tunggu sampai muatan awal antrean terpasang (gerbang #242). */
    suspend fun awaitInitialLoad() = loadGate.await()
    /** True sesudah muatan awal terpasang. Sebelum itu daftar belum
     *  boleh dinilai: masih bisa kosong palsu selama muatan latar
     *  berjalan (#319). */
    fun isInitialLoadComplete(): Boolean = loadGate.isCompleted

    private val _items = MutableStateFlow<List<DownloadItem>>(emptyList())
    val items: StateFlow<List<DownloadItem>> = _items.asStateFlow()

    // True selama ada kredensial tersimpan lemah (plaintext eksplisit
    // `plain:` atau legacy tanpa prefix) — kredensial item DAN blob
    // cookie (issue #1873). UI (native + remote) menampilkannya sebagai
    // peringatan menetap sampai re-enkripsi berhasil; StateFlow hanya
    // meng-emit saat nilainya berubah.
    private val _weakCredentialStorage = MutableStateFlow(false)
    val weakCredentialStorage: StateFlow<Boolean> = _weakCredentialStorage.asStateFlow()

    /** Keadaan peringatan saat ini (dipakai status remote). */
    fun hasWeakCredentialStorage(): Boolean = _weakCredentialStorage.value

    /** True bila blob cookie tersimpan lemah (diisi saat muat). */
    @Volatile private var weakCookieStorage = false
    // Blob cookie v1: tak terdekripsi saat muat (issue #2999):
    // cookie persisten hilang, dan penulisan ulang re-enkripsi
    // saat init tak boleh langsung memadamkan peringatannya
    // sebelum pengguna sempat melihatnya. Latch ini hanya
    // lepas sesudah cookie baru benar-benar terpersist sehat.
    @Volatile private var cookieDecryptFailure = false
    fun hasWeakStoredCookies(): Boolean =
        weakCookieStorage || cookieDecryptFailure

    /** Samakan StateFlow peringatan dengan keadaan simpanan saat ini.
     *  Latch kegagalan decrypt cookie ikut dinilai lewat
     *  hasWeakStoredCookies (issue #3043): menilai weakCookieStorage
     *  mentah membuat tulis ulang jar kosong saat init memadamkan
     *  peringatan menetap sebelum pengguna sempat melihatnya. */
    private fun refreshWeakCredentialStorage() {
        _weakCredentialStorage.value = weakCredentialWarning(
            repository.hasWeakStoredCredentials(),
            weakCookieStorage,
            cookieDecryptFailure
        )
    }

    // Progres segmen per item (indeks segmen -> byte): segmen menulis di sini
    // tiap detik TANPA emisi StateFlow; flush berkala menggabungkannya menjadi
    // SATU updateItem per item (sebelumnya 1 salinan daftar + 1 emisi per
    // segmen per detik) — hemat CPU/GC saat banyak segmen paralel.
    private val segProgress = ConcurrentHashMap<String, java.util.concurrent.atomic.AtomicLongArray>()
    private val segFlushJobs = ConcurrentHashMap<String, Job>()
    /** Sampel kecepatan/ETA terakhir per item (throttle 1 dtk saat flush 500ms). */
    // Satu holder (waktu, sampel) agar baca/tulis/replace atomik: dua map terpisah
    // bisa sobek (waktu baru + sampel lama) saat flush dan clear balapan.
    private val lastSpeedSample = ConcurrentHashMap<String, Pair<Long, Pair<Long, Long>>>()
    // Total byte bersama untuk speed limiter multi-segmen; menghindari pencarian
    // item + penjumlahan segmen di setiap chunk saat batas kecepatan aktif.
    private val throttleTotals = ConcurrentHashMap<String, AtomicLong>()

    init {
        // Muat antrean + cookie persisten di LATAR (#242): dulu
        // repository.load() (parse JSON seluruh antrean + dekripsi
        // Keystore per item) dan loadPersistedCookies() berjalan sinkron
        // di main thread dari App.onCreate — jank start sebanding ukuran
        // antrean di perangkat lemah. _items mulai kosong dan terisi
        // sekali di sini; loadGate menahan simpan/resume/cleanup sampai
        // muatan pertama terpasang.
        scope.launch {
            try {
                val loadedRaw = runCatching { repository.load() }
                    .getOrDefault(emptyList())
                // Gerbang literal #1862 hanya ada di addDownload (issue
                // #1896): item loopback/metadata pra-#1862 di blob tetap
                // dimuat lalu di-resume/di-probe tiap start. Terapkan
                // gerbang yang sama di sini, sebelum daftar dipasang —
                // resumeInterrupted dan checkForUpdates hanya melihat
                // _items, jadi sesudah ini tak ada lagi item loopback
                // yang bisa diunduh/diprobe dari antrean tersimpan.
                val (sanitized, droppedLoopback) = sanitizeLoadedQueue(loadedRaw)
                if (droppedLoopback > 0) {
                    App.logEvent("LOAD: dropped $droppedLoopback loopback/metadata item(s) from stored queue (#1896)")
                }
                // Plafon riwayat (issue #2204): blob pra-perbaikan bisa
                // memuat riwayat tanpa batas — pangkas ke 200 terbaru
                // saat muat supaya blob menyusut pada save berikutnya
                // (kondisi `loaded != loadedRaw` di bawah sudah memicu
                // flush itu). Item aktif + termonitor tak tersentuh.
                val loaded = pruneHistory(sanitized)
                if (loaded.size < sanitized.size) {
                    App.logEvent(
                        "LOAD: pruned ${sanitized.size - loaded.size} oldest history item(s) " +
                            "over cap $MAX_HISTORY_ITEMS (#2204)"
                    )
                }
                runCatching { loadPersistedCookies() }
                // Item yang ditambahkan selama jendela muat tidak hilang:
                // gabungkan yang belum ada di hasil muatan.
                // Penggabungan wajib atomik terhadap mutasi lain (#263):
                // snapshot extras + penetapan daftar berjalan di dalam
                // monitor yang sama dengan update()/updateItem
                // (@Synchronized), supaya penambahan dari UI/remote yang
                // masuk di antara keduanya tidak tertimpa salinan gabungan
                // lalu hilang dari daftar dan penyimpanan sekaligus.
                // Bungkus seperti tetangga init lain (issue #1753,
                // pola #349/#368): blok gabungan ini satu-satunya
                // langkah init yang belum terbungkus — eksepsinya
                // keluar dari launch (finally hanya membuka loadGate)
                // dan startBackgroundLoops() sesudah blok try tak
                // pernah tercapai, mematikan monitorLoop untuk
                // seluruh sesi proses.
                val extras = runCatching {
                    synchronized(this) {
                        val ex = _items.value.filter { cur ->
                            loaded.none { it.id == cur.id }
                        }
                        // Urutan blob ADALAH urutan pengguna (issue #1060):
                        // encode menulis urutan daftar apa adanya dan
                        // moveUp/moveDown mempersist tukarannya lewat
                        // scheduleSave — mengurutkan ulang menurut addedAt
                        // di sini membuang susunan manual itu tiap restart
                        // proses. Extras (ditambahkan selama jendela muat)
                        // adalah yang terbaru dan sudah berurutan tampil
                        // di _items, jadi mereka tetap di depan tanpa sortir.
                        _items.value = ex + loaded
                        ex
                    }
                }.onFailure {
                    App.logEvent("LOAD MERGE: failed at startup: ${it.message}")
                }.getOrDefault(emptyList())
                // Rekonsiliasi cadangan .replaced yatim (issue #237):
                // proses yang mati di jendela verifikasi checksum
                // meninggalkan penggantian terparkir (pendingReplacements
                // hanya hidup di memori). Wajib SEBELUM loadGate dibuka
                // (#262): penunggu gerbang (resume/cleanup) tidak boleh
                // berjalan bersamaan dengan penukaran berkas di sini.
                // Bungkus seperti tetangga init lain (issue #368):
                // eksepsi rekonsiliasi tidak boleh keluar dari launch
                // init dan melewatkan startBackgroundLoops().
                val reconciled = runCatching { reconcileOrphanedReplacements() }
                    .onFailure {
                        App.logEvent("REPLACE RECONCILE: failed at startup: ${it.message}")
                    }
                    .getOrDefault(false)
                loadGate.complete(Unit)
                // Migrasi penyimpanan lemah (issue #209 + #1873): kredensial
                // plaintext warisan/fallback ditulis ulang terenkripsi
                // SEKARANG saat start, bukan menunggu persist penuh
                // berikutnya yang entah kapan. Cookie ikut: blob cookie
                // `plain:`/legacy sebelumnya hanya dibaca apa adanya dan
                // bertahan plaintext sampai cookie berubah — kini ditulis
                // ulang dari cookie store yang baru dimuat.
                // Kedua flush penutup init dibungkus runCatching
                // (issue #349): eksepsi persist di sini tidak boleh
                // keluar dari launch init, karena startBackgroundLoops()
                // sesudah blok ini adalah satu-satunya penjalan
                // monitorLoop -- kegagalan simpan sesaat tidak boleh
                // mematikan monitor untuk seluruh sesi proses.
                if (repository.hasWeakStoredCredentials() || hasWeakStoredCookies()) {
                    App.logEvent(
                        "STORAGE: weak credential storage found, re-encrypting"
                    )
                    if (repository.hasWeakStoredCredentials()) {
                        runCatching { flushSave() }
                            .onFailure { App.logEvent("STORAGE: re-encrypt flush failed: ${it.message}") }
                    }
                    if (hasWeakStoredCookies()) {
                        runCatching { persistCookiesImmediate() }
                            .onFailure { App.logEvent("STORAGE: re-encrypt cookies failed: ${it.message}") }
                    }
                    refreshWeakCredentialStorage()
                } else if (extras.isNotEmpty() || reconciled || saveDeferredPreGate || loaded != loadedRaw) {
                    // Simpan yang teredam gerbang selama jendela muat
                    // (termasuk hasil rekonsiliasi: flushSave internalnya
                    // ikut teredam selama gerbang masih tertutup). Bila
                    // sanitasi #1896 membuang/mengubah item, blob lama
                    // ikut ditulis ulang supaya item loopback itu tak
                    // muncul lagi di muatan berikut.
                    runCatching { flushSave() }
                        .onFailure { App.logEvent("STORAGE: deferred flush failed: ${it.message}") }
                }
            } finally {
                loadGate.complete(Unit)
            }
            startBackgroundLoops()
        }
    }

    private fun startBackgroundLoops() {
        scope.launch { monitorLoop() }
    }

    private val cancelledConns = ConcurrentHashMap<String, Long>()
    private fun disconnectActive(id: String) {
        cancelledConns[id] = System.currentTimeMillis()
        // Map tak terbatas bila item dihapus tanpa pernah start lagi; eviksi
        // entri tertua (bukan acak) agar cancel yang masih aktif tak hidup lagi.
        if (cancelledConns.size > 512) {
            runCatching {
                val oldest = cancelledConns.entries.minByOrNull { it.value }?.key
                if (oldest != null) cancelledConns.remove(oldest)
            }
        }
        activeConns.remove(id)?.forEach { connection ->
            runCatching { connection.disconnect() }
        }
    }

    /** Lacak koneksi yang BARU selesai dibuka. Job yang dibatalkan selama
     *  connect/redirect (operasi soket blocking tidak langsung patuh
     *  pembatalan coroutine) wajib membuang koneksinya di sini: tanpa cek
     *  ini, koneksi yatim job lama bisa terdaftar ke job baru sesudah
     *  pause-resume cepat menghapus bendera cancelledConns di launchItem,
     *  lalu ikut menulis file parsial segmen yang sama (issue #200).
     *  Cek ensureActive memakai identitas job coroutine itu sendiri,
     *  jadi tidak bergantung pada bendera sama sekali. */
    private suspend fun trackOpenedConnection(
        id: String,
        connection: HttpURLConnection
    ): HttpURLConnection {
        try {
            coroutineContext.ensureActive()
        } catch (e: CancellationException) {
            runCatching { connection.disconnect() }
            throw e
        }
        return trackConnection(id, connection)
    }

    private fun trackConnection(id: String, connection: HttpURLConnection): HttpURLConnection {
        if (cancelledConns.containsKey(id)) {
            runCatching { connection.disconnect() }
            return connection
        }
        // getOrPut Kotlin tidak atomik di ConcurrentHashMap: dua segmen yang
        // mulai bersamaan bisa membuat dua set dan satu set hilang (koneksi
        // bocor saat pause/cancel). Kunci eksplisit (aman minSdk 23).
        synchronized(activeConns) {
            activeConns.getOrPut(id) { Collections.newSetFromMap(ConcurrentHashMap()) }.add(connection)
        }
        if (cancelledConns.containsKey(id)) {
            untrackConnection(id, connection)
        }
        return connection
    }

    private fun untrackConnection(id: String, connection: HttpURLConnection) {
        // Kunci yang sama dengan trackConnection (issue #1370): tanpa ini
        // pelepasan bisa menyela getOrPut di dalam kunci sehingga koneksi
        // yang baru terdaftar mendarat di set yatim yang sudah tak terdaftar
        // di map — disconnectActive tak akan pernah menemukannya.
        val wasCancelled = synchronized(activeConns) {
            activeConns[id]?.remove(connection)
            activeConns.remove(id, emptySet())
            // Bendera batal dibuang saat koneksi terakhir id ini lepas, TANPA
            // memindai seluruh daftar item seperti sebelumnya (issue #373):
            // jalur panas per-segmen tidak boleh membayar O(jumlah item).
            // Aman karena perlindungan koneksi yatim job yang dibatalkan
            // tidak lagi bergantung pada bendera ini — trackOpenedConnection
            // menilai identitas job coroutine lewat ensureActive (#200), dan
            // launchItem selalu membersihkan bendera sebelum job baru mulai.
            val cancelled = cancelledConns.containsKey(id)
            if (activeConns[id] == null) cancelledConns.remove(id)
            cancelled
        }
        // Sukses jangan disconnect: biarkan socket keep-alive dipakai ulang.
        // Cancel/pause tetap diputus via disconnectActive().
        if (wasCancelled) runCatching { connection.disconnect() }
    }

    @Synchronized
    fun addDownload(
        url: String,
        fileName: String?,
        username: String = "",
        password: String = "",
        headers: String = "",
        method: String = "GET",
        postBody: String = "",
        speedLimitKbps: Int = 0,
        priority: Int = 0,
        checksum: String = "",
        destination: String = "",
        folderPath: String = "",
        mirrors: List<String> = emptyList(),
        monitor: Boolean = false,
        replacesItemId: String = "",
        preferredHeight: Int = 0,
        preferredAudioLang: String = "",
        addedViaRemote: Boolean = false
    ): String = when (
        val result = addDownloadDetailed(
            url = url,
            fileName = fileName,
            username = username,
            password = password,
            headers = headers,
            method = method,
            postBody = postBody,
            speedLimitKbps = speedLimitKbps,
            priority = priority,
            checksum = checksum,
            destination = destination,
            folderPath = folderPath,
            mirrors = mirrors,
            monitor = monitor,
            replacesItemId = replacesItemId,
            preferredHeight = preferredHeight,
            preferredAudioLang = preferredAudioLang,
            addedViaRemote = addedViaRemote
        )
    ) {
        is AddDownloadResult.Added -> result.id
        is AddDownloadResult.Rejected -> ""
    }

    /** Varian terperinci addDownload (issue #1960): sama seperti
     *  addDownload, tetapi penolakan membawa alasannya agar endpoint
     *  remote dan dialog tambah bisa menjawab dengan jelas, bukan
     *  diam-diam. */
    @Synchronized
    fun addDownloadDetailed(
        url: String,
        fileName: String?,
        username: String = "",
        password: String = "",
        headers: String = "",
        method: String = "GET",
        postBody: String = "",
        speedLimitKbps: Int = 0,
        priority: Int = 0,
        checksum: String = "",
        destination: String = "",
        folderPath: String = "",
        mirrors: List<String> = emptyList(),
        monitor: Boolean = false,
        replacesItemId: String = "",
        preferredHeight: Int = 0,
        preferredAudioLang: String = "",
        addedViaRemote: Boolean = false
    ): AddDownloadResult {
        // Gerbang muatan awal (issue #2732): dedup, cap antrean,
        // dan nama unik di bawah dinilai terhadap _items yang
        // selama jendela muat latar (#242) belum memuat antrean
        // tersimpan — menambah di jendela itu bisa melahirkan
        // duplikat URL/nama (.part bersama) sesudah merge, dan
        // attemptStart bahkan meluncurkannya sebelum merge.
        // Tolak eksplisit agar pemanggil mencoba lagi; sejajar
        // aksi massal lain yang menunggu loadGate.
        addLoadGateRejection(loadGate.isCompleted)?.let { gate ->
            App.logEvent("DOWNLOAD REJECTED: queue still loading, retry shortly")
            return AddDownloadResult.Rejected(gate)
        }
        val cleanUrl = url.trim()
        // Hanya http(s) yang didukung engine; skema lain (file/ftp/…) hanya
        // gagal obscure di openConnection — tolak sejak antre (defense in depth
        // bersama validasi endpoint remote).
        if (cleanUrl.isEmpty() ||
            (!cleanUrl.startsWith("http://", ignoreCase = true) &&
                !cleanUrl.startsWith("https://", ignoreCase = true))
        ) {
            return AddDownloadResult.Rejected(AddRejection.INVALID_URL)
        }
        // Plafon panjang (issue #2169, checksum #2202, username/password
        // #2235): URL/header/postBody/checksum/kredensial raksasa
        // dulu lolos admission lalu tersimpan verbatim di blob antrean
        // (ditulis ulang tiap flushSave) dan dialokasi ulang tiap
        // retry POST. Ditolak di sini — sebelum item dibuat — supaya
        // berlaku untuk semua jalur masuk (remote, dialog, share
        // intent, WebExtract); jalur native tak melewati readForm
        // (plafon form 4 MB), jadi gerbang inilah satu-satunya batasnya.
        // Log hanya panjangnya, bukan nilainya (bisa memuat token).
        val tooLong = checkAddLengthLimits(
            cleanUrl, headers, postBody, checksum,
            username = username, password = password,
            destination = destination, folderPath = folderPath
        )
        if (tooLong != null) {
            App.logEvent(
                "DOWNLOAD REJECTED: value too long " +
                    "(url=${cleanUrl.length}, headers=${headers.length}, postBody=${postBody.length}, checksum=${checksum.length}, username=${username.length}, password=${password.length})"
            )
            return AddDownloadResult.Rejected(tooLong)
        }
        // Format checksum divonis saat tambah (issue #2445): dulu
        // checksum cacat (mis. SHA-256 terpotong 63 hex) diterima,
        // berkas diunduh penuh lalu diterbitkan dan DIHAPUS oleh
        // verifyChecksum — kuota/waktu terbuang untuk kesalahan yang
        // bisa ditolak seketika. Gerbang yang sama dengan vonis akhir
        // (isMalformedUserChecksum) agar keduanya tak pernah berbeda
        // pendapat; kosong tetap sah (tanpa checksum).
        if (isMalformedUserChecksum(checksum)) {
            App.logEvent("DOWNLOAD REJECTED: invalid checksum format")
            return AddDownloadResult.Rejected(AddRejection.INVALID_CHECKSUM)
        }
        // SSRF loopback/metadata (issue #1862): URL awal literal-IP
        // (127.x, 0.0.0.0, 169.254.169.254, bentuk numerik, [::1])
        // selama ini lolos admission — redirectTarget hanya menjaga
        // hop redirect, dan hostResolvesToLoopbackNow di titik konek
        // melewatkan literal. Gerbang literal murni (tanpa DNS) di
        // sini: addDownload dipanggil dari thread UI (dialog, share
        // intent, hasil WebExtract), dan resolve DNS di thread UI
        // berisiko jank/ANR; hostname yang me-resolve ke loopback
        // tetap diblokir fail-closed di titik konek. LAN privat (NAS)
        // tetap lolos seperti redirect. Mirror manual yang
        // literal-berbahaya ikut dibuang: failover-nya memakai
        // koneksi yang sama, jadi lubangnya sama. Skema ikut dinilai
        // (issue #1897): hanya http(s) yang didukung openConn —
        // mirror ftp/file/... yang lolos admission gagal obscure
        // (ClassCastException) saat failover, bukan ditolak di awal.
        if (isBlockedLiteralHost(urlHostOf(cleanUrl))) {
            App.logEvent("DOWNLOAD REJECTED: loopback or metadata host (${urlHostOf(cleanUrl)})")
            return AddDownloadResult.Rejected(AddRejection.BLOCKED_HOST)
        }
        // Mirror raksasa ikut dibuang (issue #2169): mirror adalah
        // cadangan opsional, jadi membuang yang lewat plafon URL tak
        // merusak penambahan — sejajar mirror non-http / literal
        // berbahaya yang sudah dibuang filter ini.
        // Jumlah mirror dicap (issue #2233): filter dulu baru take —
        // 16 mirror sah pertama dipertahankan, sisanya dibuang.
        val safeMirrors = mirrors.filter {
            it.length <= DownloadItemCodec.MAX_ADD_URL_CHARS &&
                isHttpUrl(it) && !isBlockedLiteralHost(urlHostOf(it))
        }.take(DownloadItemCodec.MAX_MIRRORS_PER_ITEM)
        val customName = fileName?.trim().orEmpty()
        // Nama + item dibuat dan disisipkan di DALAM monitor
        // (updateTransformed): membaca _items.value di luar kunci lalu
        // update() berbasis salinan itu membuat dua addDownload yang
        // berjalan bersamaan saling menimpa — satu unduhan hilang
        // dari daftar (pola #274).
        var addedItem: DownloadItem? = null
        var rejection: AddRejection? = null
        updateTransformed { cur ->
            // Dedup + cap antrean (issue #1960): dinilai terhadap daftar
            // terkini di dalam kunci agar dua penambahan bersamaan tak
            // lolos berdua (pola #274 yang sama dengan nama unik di bawah).
            rejection = checkAddAdmission(cur, cleanUrl, replacesItemId, originalUrls = originalSocialUrls)
            if (rejection != null) return@updateTransformed cur
            // Nama dipakai sebagai kunci file partial (.part): dua item bernama
            // sama (mis. fallback timestamp sedetik yang sama) akan menulis file
            // yang sama dan saling merusak. Unikkan saat antre, dinilai
            // terhadap daftar terkini di dalam kunci.
            val name = FileNames.unique(FileNames.safe(customName.ifEmpty { guessFileName(cleanUrl) })) { n ->
                // Penerus monitor (#199) mengambil alih nama pendahulunya —
                // pendahulu dikecualikan dari tabrakan agar nama tidak
                // bersufiks " (1)".
                cur.any {
                    FileNames.sameName(it.fileName, n) &&
                        it.id != replacesItemId
                }
            }
            val newItem = DownloadItem(
                id = UUID.randomUUID().toString(),
                url = cleanUrl,
                fileName = name,
                state = DownloadState.PENDING,
                bytesDownloaded = 0,
                totalBytes = 0,
                nameIsCustom = customName.isNotEmpty(),
                autoResume = true,
                username = username,
                password = password,
                headers = headers,
                method = method,
                postBody = postBody,
                destination = destination,
                folderPath = folderPath,
                speedLimitKbps = speedLimitKbps,
                priority = priority,
                checksum = checksum,
                mirrors = safeMirrors,
                monitor = monitor,
                replacesItemId = replacesItemId,
                preferredHeight = preferredHeight,
                preferredAudioLang = preferredAudioLang,
                addedViaRemote = addedViaRemote
            )
            addedItem = newItem
            ArrayList<DownloadItem>(cur.size + 1).apply { add(newItem); addAll(cur) }
        }
        // Penolakan dicatat di log agar terlihat, bukan hilang diam-diam.
        val reason = rejection
        if (reason != null) {
            val why = when (reason) {
                AddRejection.DUPLICATE -> "duplicate URL already in queue"
                AddRejection.QUEUE_FULL -> "queue full (max $MAX_ACTIVE_QUEUE_ITEMS active downloads)"
                AddRejection.VALUE_TOO_LONG -> "value too long (max url ${DownloadItemCodec.MAX_ADD_URL_CHARS}, " +
                    "headers ${DownloadItemCodec.MAX_ADD_HEADERS_CHARS}, " +
                    "post body ${DownloadItemCodec.MAX_ADD_POST_BODY_CHARS}, " +
                    "username/password ${DownloadItemCodec.MAX_ADD_AUTH_CHARS} chars)"
                else -> "rejected"
            }
            // URL penolakan dicatat teredaksi (issue #2039): URL mentah
            // bisa membawa token bertanda tangan / userinfo, dan baris
            // log ini masuk buffer yang bisa diekspor pengguna.
            App.logEvent("DOWNLOAD REJECTED: $why (${ServerSecurity.redactUrlForLog(cleanUrl)})")
            return AddDownloadResult.Rejected(reason)
        }
        // Tanpa penolakan, transform di atas selalu menambah item; bila
        // ini tercapai berarti invarian internal rusak — jangan
        // mengembalikan sukses palsu.
        val item = checkNotNull(addedItem) { "addDownload: item not added without rejection" }
        flushSave()
        val host = runCatching { URL(cleanUrl).host }.getOrDefault("")
        App.logEvent("DOWNLOAD ADDED: ${item.fileName} (${host.ifEmpty { "custom URL" }})")
        attemptStart(item.id)
        return AddDownloadResult.Added(item.id)
    }

    fun pause(id: String): Boolean {
        val target = _items.value.find { it.id == id } ?: return false
        // Hanya antrean aktif yang bisa dijeda: tanpa guard, item COMPLETED/
        // FAILED yang ter-pause (mis. via /api/action) kehilangan statusnya.
        if (target.state != DownloadState.DOWNLOADING && target.state != DownloadState.PENDING) return false
        // Vonis status SEGAR dulu, efek samping sesudahnya (issue
        // #2675): finalisasi (COMPLETED) yang mendarat di antara
        // find() di atas dan updateItem ini tidak boleh ditimpa copy
        // PAUSED (pola #220/#1616) — dan pause yang kalah balapan
        // itu tak boleh sudah membatalkan job/memutus koneksi serta
        // memasang bendera cancelledConns yang tak ada lagi yang
        // mencabutnya (koneksi sudah ter-untrack sebelum finalisasi).
        val paused = updateItem(id) {
            if (isPausableState(it.state)) {
                it.copy(state = DownloadState.PAUSED, autoResume = false, speedBps = 0, etaSeconds = 0, retryCount = 0)
            } else {
                it
            }
        }
        if (paused?.state != DownloadState.PAUSED) return false
        retryAttempts.remove(id)
        pendingRetryTokens.remove(id)
        speedTracker.reset(id)
        cancelAttemptJob(id)
        disconnectActive(id)
        App.logEvent("DOWNLOAD PAUSED: ${target.fileName}")
        clearSegProgress(id)
        // Persist segera (issue #1558): transisi yang dipacu pengguna tak
        // boleh hilang bila proses mati sebelum debounce scheduleSave
        // jalan — pola yang sama seperti add/import.
        flushSave()
        return true
    }

    fun resume(id: String): Boolean {
        val item = _items.value.find { it.id == id } ?: return false
        // Zombie DOWNLOADING (proses mati saat aktif, tanpa job berjalan):
        // antrekan ulang supaya tidak macet selamanya dan tombol resume
        // bisa dipakai lagi. DOWNLOADING dengan job aktif sudah berjalan —
        // anggap sukses idempoten.
        if (item.state == DownloadState.DOWNLOADING) {
            if (jobs[item.id]?.isActive == true) return true
        } else if (item.state != DownloadState.PAUSED && item.state != DownloadState.FAILED &&
            item.state != DownloadState.CANCELLED
        ) return false
        // Vonis status SEGAR dulu, efek samping sesudahnya (issue
        // #2735, pola #2675): membersihkan retry/token/progres
        // sebelum transform membuat resume yang kalah balapan
        // tetap mencabut penahan backoff yang baru didaftarkan
        // handleFailure. Blok synchronized yang sama dengan
        // registrasi token handleFailure membuat vonis +
        // pembersihan atomik terhadap pendaftaran token itu.
        val resumed = synchronized(this) {
            val verdict = updateItem(id) {
                if (isResumableState(it.state, jobs[it.id]?.isActive == true)) {
                    // Siklus baru (issue #1623): counter retry dan
                    // tampilan retryCount sama-sama direset supaya
                    // tak menunjukkan hitungan siklus lama.
                    it.copy(state = DownloadState.PENDING, autoResume = true, networkPauseCycles = 0, networkPauseBytes = 0, retryCount = 0)
                } else {
                    it
                }
            }
            if (verdict?.state == DownloadState.PENDING) {
                retryAttempts.remove(id)
                pendingRetryTokens.remove(id)
                clearSegProgress(id)
            }
            verdict
        }
        if (resumed?.state != DownloadState.PENDING) return false
        App.logEvent("DOWNLOAD RESUMED: ${item.fileName}")
        flushSave()
        attemptStart(id)
        return true
    }

    fun resumeInterrupted() {
        if (interruptedResumed) return
        interruptedResumed = true
        // Antrean belum termuat (muatan latar #242): tunda sampai gerbang
        // terbuka agar resume tidak menilai daftar kosong lalu selesai.
        if (!loadGate.isCompleted) {
            scope.launch { loadGate.await(); doResumeInterrupted() }
            return
        }
        doResumeInterrupted()
    }

    private fun doResumeInterrupted() {
        // DOWNLOADING ikut dipulihkan: state ini terpersist saat proses mati
        // mendadak sehingga tanpa ini item zombie macet selamanya (tidak
        // auto-lanjut dan tombol resume menolaknya).
        // Batch: satu salinan list + satu emisi StateFlow, bukan N kali
        // updateItem (pola sama seperti resumeAutoPaused/pauseAll).
        // DOWNLOADING ber-job aktif tidak disentuh (issue #3050,
        // sejajar resumeAll): latch sekali-pakai direset pauseAll
        // timeout FGS, jadi panggilan ini bisa mendarat saat unduhan
        // baru berjalan — mem-flip-nya ke PENDING membekukan tick
        // progres selama attempt berjalan.
        val ids = _items.value.filter {
            it.autoResume && isResumeInterruptedTarget(
                it.state, jobs[it.id]?.isActive == true
            )
        }.map { it.id }
        if (ids.isNotEmpty()) {
            val idSet = ids.toSet()
            updateTransformed { daftar ->
                daftar.map { item ->
                    // Cek ulang status SEGAR di dalam kunci (pola #220):
                    // item yang berubah sejak filter snapshot (mis. baru
                    // selesai/di-pause pengguna) tidak dipaksa PENDING.
                    val stillTarget = item.id in idSet && item.autoResume &&
                        isResumeInterruptedTarget(
                            item.state, jobs[item.id]?.isActive == true
                        )
                    if (stillTarget) {
                        // Siklus baru sesudah restart (issue #1623):
                        // counter retry direset, tampilan ikut direset.
                        item.copy(state = DownloadState.PENDING, autoResume = true, retryCount = 0)
                    } else {
                        item
                    }
                }
            }
        }
        startQueued()
    }

    // Ikut fileOpsLock seperti remove/commitReplacement (issue
    // #2664): vonis penanda commit + penghapusan item wajib atomik
    // terhadap commitReplacement, kalau tidak cancel bisa menyela
    // di antara ensurePresentForCommit dan commit lalu menghapus
    // penerus sesudah cadangan pendahulu dibuang.
    fun cancel(id: String): Boolean = synchronized(fileOpsLock) { cancelLocked(id) }

    private fun cancelLocked(id: String): Boolean {
        val target = _items.value.find { it.id == id } ?: return false
        // Penggantian penerus sudah di-commit (issue #2664, celah
        // #2661): cadangan + entri pendahulu sudah dibuang dan
        // berkas terbit penerus satu-satunya salinan; cancel di
        // jendela organize menghapus item sehingga
        // ensurePublishedKept membuang terbitan itu sebagai yatim
        // — kedua versi hilang. Tolak sampai finalisasi menandai
        // COMPLETED (atau gagal lewat handleFailure), sejajar
        // removeLocked; sesudah itu cancel/remove berjalan normal.
        if (id in committedReplacements) {
            App.logEvent(
                "DOWNLOAD CANCEL DEFERRED: ${target.fileName} " +
                    "(replacement committed, finalizing)"
            )
            return false
        }
        // COMPLETED tidak bisa di-cancel: status selesai bukan sesuatu yang
        // bisa dibatalkan (hapus memakai remove/delete).
        if (target.state == DownloadState.COMPLETED) return false
        // Cancel langsung menghapus progres + item dari daftar (tidak lagi
        // menyisakan status CANCELLED): tombol Cancel terasa instan walau
        // coroutine segmen masih menyelesaikan pembatalan di background.
        // State CANCELLED dipertahankan di enum untuk item lama yang tersimpan.
        // Penghapusan berstatus SEGAR dulu, efek samping sesudahnya
        // (issue #2675, pola pause): finalisasi yang mendarat di
        // antara find() di atas dan penghapusan ini tak boleh membuat
        // berkas yang baru saja selesai ikut terhapus oleh deleteFiles
        // di bawah (pola #220/#1616) — dan cancel yang kalah balapan
        // tak boleh sudah membuang retry/URL sosial serta memasang
        // bendera cancelledConns yang bocor.
        var removedTarget: DownloadItem? = null
        updateTransformed { daftar ->
            val fresh = daftar.find { it.id == id }
            if (fresh == null || !isCancellableState(fresh.state)) {
                daftar
            } else {
                removedTarget = fresh
                daftar.filterNot { it.id == id }
            }
        }
        if (removedTarget == null) return false
        retryAttempts.remove(id)
        pendingRetryTokens.remove(id)
        originalSocialUrls.remove(id)
        speedTracker.reset(id)
        clearSegProgress(id)
        cancelAttemptJob(id)
        disconnectActive(id)
        App.logEvent("DOWNLOAD CANCELLED: ${target.fileName}")
        if (activeConns[id] == null) cancelledConns.remove(id)
        // Temp adaptif SELALU dibuang saat batal (diagnosis bug-99 B1):
        // nama temp terikat id item yang baru saja dibuang dari daftar,
        // jadi temp itu tak akan pernah bisa dipakai resume oleh siapa
        // pun — menahannya di balik toggle hanya menumpuk data aplikasi
        // sampai sapuan yatim berumur >2 jam berjalan, dan menambah
        // ulang video yang sama melahirkan temp BARU. Partial
        // segmen/.part biasa tetap mengikuti toggle di bawah.
        runCatching { fileSaver.deleteAdaptiveTemps(target) }
        // Opsi "Delete partial file when cancelled": tanpa ini toggle
        // Pengaturan tidak berpengaruh (partial menumpuk sampai cleanup).
        if (StoragePrefs.isDeletePartialOnCancel(context)) {
            // Penjaga nama sama (issue #1825): partial dihitung dari
            // NAMA berkas, jadi item LAIN yang kini terdaftar dengan
            // fileName yang sama berbagi path partial yang sama —
            // menghapus "partial milik item yang dibatalkan" akan
            // membuang byte unduhan item lain itu. Lewati penghapusan
            // berbasis nama ini bila nama itu masih dipakai; temp
            // adaptif di atas terikat id dan tetap dibuang.
            val namaDipakaiItemLain = _items.value.any {
                it.id != id &&
                    FileNames.sameName(it.fileName, target.fileName)
            }
            if (!namaDipakaiItemLain) {
                runCatching { fileSaver.deleteFiles(target) }
            }
        }
        // Cancel atas penerus monitor (issue #520): flag pendahulu
        // dimatikan saat penerus dibuat sebagai detail implementasi,
        // bukan keputusan pengguna tentang pemantauan — hidupkan lagi
        // agar membatalkan unduhan pembaruan tidak membunuh langganan
        // pemantauan secara diam-diam. No-op untuk item biasa.
        hidupkanLagiMonitorPendahulu(target)
        flushSave()
        return true
    }

    fun remove(id: String): Boolean = synchronized(fileOpsLock) { removeLocked(id) }

    private fun removeLocked(id: String): Boolean {
        val item = _items.value.find { it.id == id } ?: return false
        // Penggantian penerus sudah di-commit (issue #2661): versi
        // lama + cadangannya sudah dibuang commitReplacement dan
        // berkas terbit penerus adalah satu-satunya salinan —
        // remove di sini menghapusnya sebagai yatim di
        // ensurePublishedKept/completePublished sehingga kedua
        // versi hilang sekaligus. Tolak sampai finalisasi
        // menandai COMPLETED (atau gagal lewat handleFailure);
        // sesudah itu remove berjalan normal.
        if (id in committedReplacements) {
            App.logEvent(
                "DOWNLOAD DELETE DEFERRED: ${item.fileName} " +
                    "(replacement committed, finalizing)"
            )
            return false
        }
        App.logEvent("DOWNLOAD DELETED: ${item.fileName}")
        retryAttempts.remove(id)
        pendingRetryTokens.remove(id)
        originalSocialUrls.remove(id)
        speedTracker.reset(id)
        clearSegProgress(id)
        cancelAttemptJob(id)
        disconnectActive(id)
        // Keputusan parkiran diserialkan terhadap commitReplacement
        // lewat monitor yang sama (issue #1377): commit menahan monitor
        // dari pengambilan parkiran sampai pendahulu terhapus dari
        // daftar, jadi di dalam blok ini vonis "parkiran tak ada" hanya
        // punya dua arti yang bisa dibedakan — memang tak pernah ada
        // parkiran (item masih di daftar), atau commit sudah selesai
        // lebih dulu (item sudah dibuang commit dari daftar dan berkas
        // di path bersama kini milik penerus terverifikasi). Keduanya
        // menuntut perlakuan berbeda.
        // EKSEKUSI penghapusan berkasnya berjalan SESUDAH item keluar
        // dari daftar (issue #1824, meniru cancel): selama item masih
        // terdaftar, pembaca lain (sapuan yatim, resume, finalisasi)
        // bisa bertindak atas item yang berkasnya sedang dihapus di
        // bawahnya. Yang di dalam monitor hanya vonis + varian
        // penghapusan yang dipilih; tindakannya ditangkap sebagai
        // lambda dan dijalankan sesudah updateTransformed di bawah.
        var deleteAction: () -> Unit = {}
        synchronized(pendingReplacements) {
            // Penghapusan pendahulu yang penggantiannya sedang terparkir
            // (issue #1287): berkas di path pendahulu saat ini milik PENERUS
            // yang belum terverifikasi — menghapusnya di sini merusak
            // finalisasi penerus (penerus COMPLETED menunjuk berkas hilang,
            // atau rollback memulihkan berkas yang entri-nya sudah dibuang).
            // Byte pendahulu yang sebenarnya adalah cadangan .replaced:
            // hapus cadangan itu, lepas parkirannya (commit/rollback penerus
            // menjadi no-op bersih), dan bersihkan sisanya lewat salinan
            // tanpa filePath (pola commitReplacement) agar berkas terbit
            // bersama + sidecar penerus tak tersentuh; parsial dan baris
            // MediaStore pendahulu tetap terhapus.
            val parkedKey = pendingReplacements.entries
                .firstOrNull { it.value.predecessor.id == id }?.key
            val parked = parkedKey?.let { pendingReplacements.remove(it) }
            when {
                parked != null -> {
                    deleteAction = {
                        parked.backup?.let { b -> runCatching { b.delete() } }
                        parked.stale?.let { st -> runCatching { st.delete() } }
                        // Penjaga nama sama (issue #1837, pola #1825):
                        // penghapusan berbasis nama dinilai ulang di
                        // daftar SEGAR saat lambda berjalan (item sudah
                        // keluar) — nama yang kini dipakai item lain
                        // berbagi path partial yang sama, jadi lewati;
                        // cadangan/stale terikat parkiran ini tetap
                        // dibuang di atas.
                        if (_items.value.none {
                                it.id != id &&
                                    FileNames.sameName(it.fileName, item.fileName)
                            }) {
                            fileSaver.deleteFiles(item.copy(filePath = null))
                        }
                    }
                }
                _items.value.none { it.id == id } -> {
                    // Commit selesai lebih dulu (kasus kedua di atas):
                    // bersihkan seperti jalur parkiran, tanpa filePath.
                    // Penjaga nama sama #1837 berlaku sama di sini.
                    deleteAction = {
                        if (_items.value.none {
                                it.id != id &&
                                    FileNames.sameName(it.fileName, item.fileName)
                            }) {
                            fileSaver.deleteFiles(item.copy(filePath = null))
                        }
                    }
                }
                else -> {
                    // Penjaga nama sama (issue #1837, pola #1825):
                    // deleteFiles di sini juga menghapus berkas terbit
                    // lewat filePath — nama/path yang sama bisa kini
                    // milik item lain yang masih terdaftar.
                    deleteAction = {
                        if (_items.value.none {
                                it.id != id &&
                                    FileNames.sameName(it.fileName, item.fileName)
                            }) {
                            fileSaver.deleteFiles(item)
                        }
                    }
                }
            }
        }
        updateTransformed { daftar -> daftar.filterNot { it.id == id } }
        deleteAction()
        if (activeConns[id] == null) cancelledConns.remove(id)
        // Persist segera (issue #1558); clearAll di bawah tetap kata
        // terakhir bila daftar menjadi kosong.
        flushSave()
        // Sama seperti cancel (issue #520): menghapus penerus monitor
        // menghidupkan lagi pemantauan pendahulu. Pause sengaja tidak
        // (penerus ter-pause + pendahulu hidup melahirkan penerus
        // duplikat di tick berikut).
        hidupkanLagiMonitorPendahulu(item)
        // Tanpa scheduleSave tambahan (issue #1489): updateTransformed
        // di atas sudah mempersist lewat update() — panggilan eksplisit
        // hanya membatalkan + meluncurkan ulang job debounce yang sama.
        // Hapus eksplisit item terakhir: niat antrean kosong jelas — tulis
        // blob kosong agar sisa blob korup (degraded) tak menetap selamanya.
        // Wajib menunggu loadGate (#261): sebelum muatan awal terpasang,
        // daftar yang kosong belum tentu antrean memang kosong — clearAll
        // di jendela itu menimpa blob antrean tersimpan yang belum dibaca.
        if (shouldWipeBlobAfterClear(1, _items.value.size, loadGate.isCompleted)) repository.clearAll()
        return true
    }

    // Ikut fileOpsLock (issue #2503): clearCompleted yang menyela
    // rename/move yang sedang berjalan membuang entri COMPLETED di
    // tengah operasi berkasnya, sehingga operasi itu lapor sukses
    // atas item yang sudah tak tercatat.
    fun clearCompleted() {
        // Aksi massal wajib menunggu muatan awal (issue #2737,
        // pola #264): menilai daftar yang belum termuat membuat
        // ketukan di jendela muat hilang diam-diam dan daftar
        // lama muncul utuh sesudah merge.
        if (!loadGate.isCompleted) {
            deferUntilLoaded("clearCompleted") { clearCompleted() }
            return
        }
        synchronized(fileOpsLock) { clearCompletedLocked() }
    }

    private fun clearCompletedLocked() {
        // Pendahulu terparkir dilewati (issue #2564): membuang
        // entrinya di jendela verifikasi penerus membuat rollback
        // memulihkan berkas pendahulu tanpa entri yang menunjuknya
        // (yatim); commit memensiunkan entri itu sendiri, rollback
        // mengembalikannya ke daftar selesai biasa untuk dibersihkan
        // pada sapuan berikut.
        val parkedPredecessorIds = synchronized(pendingReplacements) {
            pendingReplacements.values.map { it.predecessor.id }.toSet()
        }
        // Hanya membersihkan daftar; file hasil download TIDAK dihapus.
        // State per-ID ikut dibersihkan seperti clearFailed agar tak ada
        // sisa retry/progres/url-sosial dari item yang sudah dibuang.
        // #2348: daftar terhapus diputuskan atomik di dalam
        // updateTransformed (pola clearFailed #1617), bukan snapshot
        // terpisah — item yang menjadi COMPLETED di antara snapshot
        // dan transform dulu ikut terhapus tanpa cleanup per-id dan
        // tanpa terhitung flushSave/shouldWipeBlobAfterClear.
        val removed = mutableListOf<DownloadItem>()
        updateTransformed { daftar ->
            removed.addAll(daftar.filter {
                it.state == DownloadState.COMPLETED && it.id !in parkedPredecessorIds
            })
            daftar.filterNot {
                it.state == DownloadState.COMPLETED && it.id !in parkedPredecessorIds
            }
        }
        removed.forEach {
            retryAttempts.remove(it.id)
            pendingRetryTokens.remove(it.id)
            originalSocialUrls.remove(it.id)
            speedTracker.reset(it.id)
            clearSegProgress(it.id)
            cancelAttemptJob(it.id)
            disconnectActive(it.id)
            // Seperti clearFailed: flag koneksi dipertahankan bila masih ada
            // koneksi aktif (segmen yang datang terlambat tetap diputus).
            if (activeConns[it.id] == null) cancelledConns.remove(it.id)
        }
        // scheduleSave sudah terjadi di dalam updateTransformed (#1489).
        // flushSave hanya bila benar-benar ada transisi (issue #1558).
        if (removed.isNotEmpty()) flushSave()
        // Tap no-op tak boleh menimpa blob (issue #1673): dulu clearAll
        // jalan walau removed kosong — blob korup yang membuat daftar
        // tampak kosong terhapus permanen oleh ketukan "bersihkan" yang
        // secara semantik tak menghapus apa pun. Hanya penghapusan
        // nyata yang boleh menyatakan antrean kosong.
        if (shouldWipeBlobAfterClear(removed.size, _items.value.size, loadGate.isCompleted)) repository.clearAll()
    }

    fun clearFailed() {
        // Gerbang muatan awal yang sama (issue #2737).
        if (!loadGate.isCompleted) {
            deferUntilLoaded("clearFailed") { clearFailed() }
            return
        }
        // Hanya membersihkan daftar item gagal; file parsial ikut dibersihkan.
        // CANCELLED ikut (issue #556): sejajar grup seksi "Failed".
        // Efek samping (cancel job, disconnect, hapus partial) HANYA untuk
        // item yang benar-benar terhapus (issue #1617): dulu semuanya
        // berjalan dari snapshot — item FAILED yang di-resume (→ PENDING
        // → DOWNLOADING, job baru berjalan) di antara snapshot dan
        // forEach/deleteFiles kehilangan job barunya, koneksinya diputus,
        // DAN partialnya dihapus di tengah unduhan berjalan. Kini daftar
        // yang terhapus diputuskan atomik di dalam updateTransformed
        // (pola #220), baru efek samping berjalan untuk daftar itu.
        // Seleksi + penghapusan memakai satu predikat yang sama sehingga
        // keduanya tak bisa meleset lagi (pelajaran #566).
        val removed = mutableListOf<DownloadItem>()
        updateTransformed { daftar ->
            removed.addAll(daftar.filter { isClearFailedState(it.state) })
            daftar.filterNot { isClearFailedState(it.state) }
        }
        removed.forEach { item ->
            retryAttempts.remove(item.id)
            pendingRetryTokens.remove(item.id)
            originalSocialUrls.remove(item.id)
            speedTracker.reset(item.id)
            clearSegProgress(item.id)
            cancelAttemptJob(item.id)
            disconnectActive(item.id)
            if (activeConns[item.id] == null) cancelledConns.remove(item.id)
            App.logEvent("DOWNLOAD DELETED: ${item.fileName}")
        }
        // Penjaga nama sama (issue #1837, pola #1825 versi batch):
        // item gagal yang fileName-nya masih dipakai item yang
        // TERSISA di daftar segar berbagi path partial yang sama —
        // keluarkan dari penghapusan berbasis nama (itemnya tetap
        // keluar dari daftar; berkasnya dinilai ulang sapuan yatim).
        val namaTerpakaiItemTersisa = _items.value.map { it.fileName }
        val amanDihapus = removed.filter { item ->
            namaTerpakaiItemTersisa.none {
                FileNames.sameName(it, item.fileName)
            }
        }
        // Batch delete: varian massal FileSaver — satu listing folder
        // bersama untuk semua item (issue #1452), bukan satu per item.
        fileSaver.deleteFiles(amanDihapus)
        // Penerus monitor yang ikut terhapus massal (issue #530):
        // hidupkan lagi pemantauan pendahulunya, sama seperti
        // cancel/remove per item (#520) — membersihkan daftar gagal
        // tidak boleh membuang langganan pemantauan diam-diam.
        // Helper menghormati tanda sentuhan pengguna #521/#528.
        // Hanya untuk yang benar-benar terhapus: penerus yang sempat
        // di-resume masih hidup dan mengurus pendahulunya sendiri.
        removed.forEach { hidupkanLagiMonitorPendahulu(it) }
        // scheduleSave sudah terjadi di dalam updateTransformed (#1489).
        // flushSave hanya bila benar-benar ada transisi (issue #1558).
        if (removed.isNotEmpty()) flushSave()
        // Sama seperti clearCompleted (issue #1673): tap no-op tak boleh
        // menimpa blob korup yang membuat daftar tampak kosong.
        if (shouldWipeBlobAfterClear(removed.size, _items.value.size, loadGate.isCompleted)) repository.clearAll()
    }

    fun importStream(
        fileName: String,
        destination: String = "",
        folderPath: String = "",
        length: Long,
        writer: (OutputStream) -> Unit
    ): FileSaver.PublishResult {
        val name = sanitizeFileName(fileName)
        val saver = fileSaver
        val published = saver.saveStream(name, destination, folderPath, writer)
        val finalName = published.fileName ?: name
        // Ukuran riil hasil tulis, bukan angka deklarasi: upload chunked
        // (length 0) atau Content-Length yang meleset membuat daftar tampil
        // 0 byte / salah. Stat file dulu, fallback ke angka deklarasi.
        val actualSize = published.filePath?.let { path ->
            runCatching { File(path).length() }.getOrDefault(-1L)
        }?.takeIf { it >= 0 }
            ?: published.contentUri?.let { uri ->
                runCatching {
                    context.contentResolver.openAssetFileDescriptor(uri.toUri(), "r")
                        ?.use { it.length } ?: -1L
                }.getOrDefault(-1L)
            }?.takeIf { it >= 0 }
        val size = actualSize ?: length.coerceAtLeast(0L)
        val item = DownloadItem(
            id = UUID.randomUUID().toString(),
            url = "upload://$finalName",
            fileName = finalName,
            state = DownloadState.COMPLETED,
            bytesDownloaded = size,
            totalBytes = size,
            contentUri = published.contentUri,
            filePath = published.filePath,
            nameIsCustom = true,
            autoResume = false,
            publishedToFallback = published.fellBack,
            finishedAt = System.currentTimeMillis()
        )
        // #2345: upload remote menambah item COMPLETED sama seperti
        // completePublished — plafon riwayat #2204 wajib berlaku di
        // sini juga, bukan menunggu restart/unduhan berikutnya.
        updateTransformed { cur ->
            pruneHistory(ArrayList<DownloadItem>(cur.size + 1).apply { add(item); addAll(cur) })
        }
        flushSave()
        return published
    }

    fun probeUrl(
        url: String,
        username: String = "",
        password: String = "",
        headers: String = ""
    ): UrlProbe? {
        val clean = url.trim()
        if (clean.isEmpty()) return null
        if (!clean.startsWith("http://", ignoreCase = true) && !clean.startsWith("https://", ignoreCase = true)) return null
        // HEAD dinilai dalam runCatching SENDIRI (issue #2865):
        // kegagalan membuka/membaca HEAD (timeout, reset, server
        // menolak HEAD di tingkat koneksi) dulu keluar ke
        // runCatching terluar dan probe pulang null tanpa mencoba
        // fallback GET Range yang mungkin berhasil.
        var headCode = 0
        var headProbe: UrlProbe? = null
        val headFailure = runCatching {
            val conn = openAuthenticatedConnection(
                clean, method = "HEAD",
                username = username, password = password, headers = headers
            )
            try {
                headCode = conn.responseCode
                if (headCode in 200..299) {
                    headProbe = UrlProbe(
                        fileName = contentDispositionName(conn.getHeaderField("Content-Disposition")),
                        sizeBytes = contentLength(conn),
                        contentType = conn.getHeaderField("Content-Type"),
                        etag = conn.getHeaderField("ETag")
                    )
                }
            } finally {
                releaseProbeConnection(conn, headCode in 200..299)
            }
        }.exceptionOrNull()
        if (headProbe != null) return headProbe
        if (headCode in 200..299) return null
        if (headFailure != null && !probeHeadFailureFallsBack(headFailure.message)) {
            return null
        }
        return runCatching {
            val fallback = openAuthenticatedConnection(
                clean, method = "GET", username = username, password = password, headers = headers
            ) { c, _, _ -> c.setRequestProperty("Range", "bytes=0-0") }
            try {
                val fcode = fallback.responseCode
                if (fcode != 200 && fcode != 206) return null
                UrlProbe(
                    fileName = contentDispositionName(fallback.getHeaderField("Content-Disposition")),
                    sizeBytes = probeFallbackSizeBytes(
                        fcode,
                        fallback.getHeaderField("Content-Range"),
                        contentLength(fallback)
                    ),
                    contentType = fallback.getHeaderField("Content-Type"),
                    etag = fallback.getHeaderField("ETag")
                )
            } finally {
                fallback.disconnect()
            }
        }.getOrNull()
    }

    /** Buka koneksi dengan redirect manual. Kredensial dan header sensitif
     *  hanya dikirim bila target tetap satu origin dengan [authAnchorUrl]
     *  (bawaan: URL awal koneksi ini). Pemanggil meneruskan URL item
     *  sebagai jangkar agar kredensial tidak ikut ke host lain mana pun
     *  yang ditunjuk isi respons (issue #340). */
    private fun openAuthenticatedConnection(
        url: String,
        method: String,
        username: String,
        password: String,
        headers: String,
        presetRange: Long? = null,
        authAnchorUrl: String = url,
        // URL efektif hop terakhir dalam bentuk HOSTNAME (issue
        // #2797): conn.url koneksi ter-pin adalah literal IP hasil
        // pinning — menangkapnya sebagai URL efektif membuat koneksi
        // berikutnya kehilangan Host/SNI/verifikasi hostname (POST
        // https gagal terminal, HTTP bisa kena vhost salah). Nilai
        // yang benar adalah `current` rantai redirect ini.
        onEffectiveUrl: ((String) -> Unit)? = null,
        configure: (HttpURLConnection, String, String) -> Unit = { _, _, _ -> }
    ): HttpURLConnection {
        var current = url
        // Metode efektif per hop (issue #504): redirect 301/302/303 atas
        // POST berubah menjadi GET tanpa body di hop berikutnya
        // (semantik RFC 9110 dan perilaku browser); 307/308 hanya
        // mempertahankan metode+body bila target tetap satu host dengan
        // skema yang sama — lintas-host atau turun skema https -> http
        // ikut menjadi GET tanpa body (issue #2029, pola yang sama
        // dengan ekstraktor #1901). configure menerima metode efektif
        // hop ini agar penulis body bisa melewati hop yang sudah GET.
        var effectiveMethod = method
        // Anggaran permintaan = redirect yang boleh diikuti + satu
        // permintaan final ke targetnya (issue #2864): repeat
        // sejumlah MAX_REDIRECTS saja membuat rantai sah tepat 5
        // redirect divonis "Too many redirects" pada hop kelima
        // tanpa pernah meminta targetnya.
        repeat(redirectRequestBudget(MAX_REDIRECTS)) {
            // Gerbang SSRF per hop (#1638): URL awal hanya dicek sekali
            // di sisi ekstraktor/admission, dan hop redirect dijaga
            // redirectTarget yang fail-open saat DNS gagal — DNS bisa
            // berubah (rebinding TTL pendek) atau sempat gagal di antara
            // cek itu dan koneksi ini. Vonis DNS segar + fail-closed
            // di sini (fail-fast, milidetik sebelum tiap konek), dan
            // PENEGAKAN sesungguhnya adalah pinning di openConn (issue
            // #2001): koneksi dibuka ke alamat hasil resolve+vonis
            // tunggal, bukan ke hostname yang bisa berganti jawaban.
            // Literal IP dilewati (lihat loopbackVerdict).
            // Vonis DNS dipisah dari vonis loopback (issue #2201):
            // DNS gagal = pesan #2170 yang dikenali isNetworkError
            // (PAUSED + auto-resume); loopback = vonis definitif yang
            // tetap FAILED terminal. Pesan gabungan lama ("... loopback
            // or DNS failed ...") tak bisa diklasifikasi benar di
            // handleFailure.
            // Resolve SEKALI per hop (issue #2236): vonis di bawah sudah
            // me-resolve + memvonis host ini — alamat hasilnya diteruskan
            // ke openConn supaya openPinnedConnection tak me-resolve host
            // yang sama kedua kalinya (biaya #2170 digandakan: sampai
            // ~2x timeout DNS per hop). Alamat terusan sudah lolos vonis
            // yang sama, jadi vonis fail-closed-nya tak melemah; literal
            // mengembalikan null (tak perlu pinning) dan vonis gagal
            // sudah dilempar di bawah sebelum konek.
            val (hopVerdict, hopAddrs) = loopbackVerdictWithAddresses(urlHostOf(current))
            when (hopVerdict) {
                LoopbackVerdict.DNS_FAILED ->
                    throw IOException("DNS failed for host — refusing to connect")
                LoopbackVerdict.LOOPBACK ->
                    throw IOException("Host resolves to loopback — refusing to connect")
                LoopbackVerdict.OK -> {}
            }
            // Satu percobaan hop ke SATU alamat ter-pin (issue #2446):
            // alamat pertama hasil resolve bisa tak terjangkau (AAAA
            // IPv6 di jaringan tanpa rute v6, satu edge CDN mati)
            // sedangkan alamat berikutnya sehat — dulu koneksi langsung
            // gagal dan retry mengulang urutan yang sama. Kini kegagalan
            // KONEK (TCP belum terbentuk, request dipastikan belum
            // terkirim — aman juga untuk POST) jatuh ke alamat ter-vonnis
            // berikutnya dari resolve yang sama, tanpa resolve ulang.
            fun attemptHop(addr: List<java.net.InetAddress>?): Pair<HttpURLConnection, Int> {
                val conn = openConn(current, addr)
                conn.instanceFollowRedirects = false
                conn.requestMethod = effectiveMethod
                conn.connectTimeout = if (effectiveMethod == "HEAD") 8_000 else connectTimeoutMs
                conn.readTimeout = if (effectiveMethod == "HEAD") 8_000 else readTimeoutMs
                val ua = cachedUserAgent.ifEmpty { DEFAULT_USER_AGENT }
                conn.setRequestProperty("User-Agent", ua)
                conn.setRequestProperty("Accept", "*/*")
                conn.setRequestProperty("Accept-Language", "en-US,en;q=0.9,id;q=0.8")
                // Referer asal otomatis (issue #1488): port non-bawaan ikut
                // ditulis — bentuk lama membuangnya sehingga server yang
                // memvalidasi Referer ketat (host:port) menolak unduhan
                // dari origin berport kustom. Referer tetap opsional: URL
                // tak ter-parse menghasilkan null dan header dilewati.
                originRefererOf(current)?.let { conn.setRequestProperty("Referer", it) }
                // YouTube/Instagram CDN butuh Referer + Origin agar HTTP 403 tidak muncul.
                // Klasifikasi berbasis host ter-parse (issue #844): substring
                // atas URL utuh — terutama 'scontent' tanpa konteks host —
                // mengirim Referer platform ke host asing yang path/query-nya
                // kebetulan memuat string itu. Host scontent Instagram selalu
                // berlabel pertama 'scontent' di fbcdn.net
                // (scontent.fxxx.fna.fbcdn.net dst) atau di cdninstagram.com —
                // awalan longgar 'scontent' juga meloloskan scontent.evil.com
                // (issue #1854), jadi klasifikasi diketatkan di
                // isInstagramCdnHost.
                val reqHost = urlHostOf(current)
                if (reqHost == "googlevideo.com" || reqHost.endsWith(".googlevideo.com") ||
                    reqHost == "youtube.com" || reqHost.endsWith(".youtube.com")
                ) {
                    conn.setRequestProperty("Referer", "https://www.youtube.com/")
                    conn.setRequestProperty("Origin", "https://www.youtube.com")
                } else if (isInstagramCdnHost(reqHost)) {
                    conn.setRequestProperty("Referer", "https://www.instagram.com/")
                    conn.setRequestProperty("Origin", "https://www.instagram.com")
                } else if (reqHost == "phncdn.com" || reqHost.endsWith(".phncdn.com") ||
                    reqHost == "pornhub.com" || reqHost.endsWith(".pornhub.com")
                ) {
                    conn.setRequestProperty("Referer", "https://www.pornhub.com/")
                    conn.setRequestProperty("Origin", "https://www.pornhub.com")
                }
                if (current == authAnchorUrl || isSameOrigin(authAnchorUrl, current)) {
                    // Kredensial Basic Auth tak boleh lewat plaintext (issue
                    // #1604): Base64 = plaintext yang tinggal di-decode —
                    // pengamat Wi-Fi publik/ISP/proxy bisa membacanya di tiap
                    // request, retry, probe, dan mirror. Hanya HTTPS atau
                    // loopback (trafik tak pernah keluar perangkat) yang boleh
                    // membawa Authorization. HTTP lain gagal cepat dengan pesan
                    // jelas — sebelum kredensial terkirim — bukan 401 yang
                    // membingungkan sesudahnya.
                    if (username.isNotEmpty() && !isBasicAuthAllowed(current)) {
                        conn.disconnect()
                        throw IOException(
                            "Basic auth requires HTTPS — refusing credentials over plain http"
                        )
                    }
                    applyAuthHeaders(conn, username, password, headers, isBasicAuthAllowed(current), current)
                }
                // Header Range resume wajib di-set SEBELUM connect/responseCode:
                // setRequestProperty setelah konek melempar IllegalStateException
                // di HttpURLConnection (Android maupun JDK).
                if (presetRange != null && presetRange > 0) {
                    conn.setRequestProperty("Range", "bytes=$presetRange-")
                }
                // Koneksi hop ini belum lolos ke pemanggil: kegagalan
                // configure (tulis body POST) atau baca kode respons di
                // tengah hop wajib melepaskannya, kalau tidak soket
                // terhubungnya bocor menunggu timeout/GC (issue #1112).
                val code = try {
                    configure(conn, current, effectiveMethod)
                    conn.responseCode
                } catch (e: Exception) {
                    conn.disconnect()
                    throw e
                }
                // Panen Set-Cookie hop ini di bawah hostname asal (issue
                // #2028): handler global hanya melihat URI literal pin,
                // jadi tanpa panen eksplisit di sini cookie sesi tak pernah
                // tercatat ber-scope hostname. Best-effort — gagal panen
                // tak boleh menggagalkan hop yang sudah tersambung.
                runCatching { storeResponseCookies(current, conn.headerFields) }
                return conn to code
            }
            val attemptAddrs: List<List<java.net.InetAddress>?> =
                if (hopAddrs.isNullOrEmpty()) listOf(hopAddrs)
                else pinnedAddressAttempts(hopAddrs).map { listOf(it) }
            var hopResult: Pair<HttpURLConnection, Int>? = null
            for ((addrIndex, addr) in attemptAddrs.withIndex()) {
                try {
                    hopResult = attemptHop(addr)
                    break
                } catch (e: Exception) {
                    if (addrIndex == attemptAddrs.lastIndex ||
                        !isPinnedConnectFailure(e)
                    ) throw e
                }
            }
            val (conn, code) = checkNotNull(hopResult)
            // Hanya redirect asli yang diikuti: 304 (Not Modified) serta
            // 305/306 (proxy/unused) bukan redirect dan tidak punya Location.
            if (code != 301 && code != 302 && code != 303 && code != 307 && code != 308) {
                onEffectiveUrl?.invoke(current)
                return conn
            }

            val location = conn.getHeaderField("Location")
            conn.disconnect()
            val next = redirectTarget(current, location)
                ?: throw IOException("Invalid redirect")
            // Gerbang body POST (issue #2029): 307/308 yang pindah host
            // atau menurunkan skema menulis ulang body yang sama ke
            // pihak ketiga / plaintext — samakan dengan gerbang
            // ekstraktor (issue #1901): buang POST-nya, lanjut GET.
            if (effectiveMethod == "POST" &&
                redirectDropsEnginePostPayload(
                    code,
                    crossHost = urlHostOf(current) != urlHostOf(next),
                    schemeDowngrade = isSchemeDowngrade(current, next)
                )
            ) {
                effectiveMethod = "GET"
            }
            current = next
        }
        throw IOException("Too many redirects")
    }

    /** Akhiri koneksi probe HEAD (issue #1449): HEAD tidak berbadan,
     *  jadi probe yang BERHASIL cukup menutup stream-nya agar soket
     *  kembali ke pool keep-alive dan bisa dipakai ulang koneksi
     *  berikutnya pada attempt yang sama — disconnect tanpa syarat
     *  membuangnya. Probe GAGAL (kode non-2xx / pengecualian) tetap
     *  di-disconnect: keadaannya tak terverifikasi bersih. */
    private fun releaseProbeConnection(conn: HttpURLConnection, success: Boolean) {
        if (success) {
            runCatching { conn.inputStream.close() }
        } else {
            runCatching { conn.disconnect() }
        }
    }

    /** Buka koneksi attempt dari URL efektif tangkapan probe (issue
     *  #1446): [startUrl] adalah URL final rantai redirect [anchorUrl]
     *  yang baru saja dibuktikan koneksi pertama attempt ini. Jangkar
     *  autentikasi tetap [anchorUrl] agar gerbang kredensial beda-origin
     *  (issue #340) menilai persis seperti penelusuran dari URL item —
     *  melompat langsung ke hop terakhir tidak boleh melebarkan siapa
     *  yang menerima kredensial. Bila membuka dari [startUrl] gagal
     *  (mis. signed URL kedaluwarsa di antara probe dan koneksi ini),
     *  jatuh kembali ke [anchorUrl] dan telusuri ulang rantainya utuh
     *  seperti sebelum #1446 — tetapi HANYA bila attempt masih hidup:
     *  putus-paksa batal/jeda dari disconnectActive membuat percobaan
     *  pertama gagal dengan SocketException biasa, dan menelusuri ulang
     *  rantai penuh untuk job yang sudah mati hanya membuang satu
     *  rantai redirect utuh (issue #1480). Pengecualian POST (issue
     *  #1618): POST tak idempotent — fallback hanya bila body dipastikan
     *  belum terkirim (lihat isAnchorFallbackAllowed). */
    private suspend fun openAttemptConnection(
        startUrl: String,
        anchorUrl: String,
        method: String,
        username: String,
        password: String,
        headers: String,
        presetRange: Long? = null,
        configure: (HttpURLConnection, String, String) -> Unit = { _, _, _ -> }
    ): HttpURLConnection {
        if (startUrl == anchorUrl) {
            return openAuthenticatedConnection(
                startUrl, method, username, password, headers, presetRange,
                configure = configure
            )
        }
        // POST tak idempotent (issue #1618): configure hop POST menulis
        // body — bila hop pertama sudah selesai, server mungkin sudah
        // mengeksekusi aksinya, dan fallback ke anchor akan mengirim
        // ulang body itu (aksi ganda: form/order ganda). Bendera ini
        // naik hanya sesudah configure hop POST kembali normal; gagal
        // DI DALAM configure (mis. DNS saat outputStream connect) tak
        // menaikkannya — body dipastikan belum keluar.
        var postBodySent = false
        val guardedConfigure: (HttpURLConnection, String, String) -> Unit =
            { conn, url, hopMethod ->
                configure(conn, url, hopMethod)
                if (method == "POST" && hopMethod == "POST") postBodySent = true
            }
        return try {
            openAuthenticatedConnection(
                startUrl, method, username, password, headers, presetRange,
                authAnchorUrl = anchorUrl, configure = guardedConfigure
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Job sudah dibatalkan (batal/jeda): kegagalan ini akibat
            // putus-paksa soket, bukan vonis atas URL efektif — jangan
            // fallback, sampaikan sebagai pembatalan (pola penilaian
            // identitas job #200, bukan bendera bersama).
            if (!coroutineContext.isActive) throw CancellationException()
            if (!isAnchorFallbackAllowed(method, postBodySent, e)) throw e
            openAuthenticatedConnection(
                anchorUrl, method, username, password, headers, presetRange,
                configure = configure
            )
        }
    }

    /** [keepAutoResume] untuk jeda paksa SISTEM (issue #1218): jeda
     *  inten pengguna mencabut autoResume (semantik jeda permanen),
     *  tetapi timeout FGS bukan inten pengguna — item harus lanjut
     *  sendiri pada start berikutnya seperti jalur proses mati. */
    fun pauseAll(keepAutoResume: Boolean = false) {
        // Jeda paksa sistem adalah GANGGUAN BARU (issue #1295): segarkan
        // gerbang sekali-pakai resumeInterrupted. Tanpa ini, korban
        // timeout FGS di proses yang masih hidup tak pernah lanjut
        // sendiri — resumeInterrupted pada start berikutnya no-op karena
        // gerbangnya sudah terpakai di start pertama proses ini, dan
        // resumeAutoPaused hanya berjalan dari callback jaringan.
        // Aman: doResumeInterrupted hanya menghidupkan item ber-autoResume
        // yang masih PAUSED/PENDING/DOWNLOADING (cek segar di dalam kunci).
        if (keepAutoResume) interruptedResumed = false
        // Aksi massal wajib menunggu muatan awal (#264): menilai daftar
        // kosong di jendela muat membuat aksi pengguna batal diam-diam.
        if (!loadGate.isCompleted) {
            deferUntilLoaded("pauseAll") { doPauseAll(keepAutoResume) }
            return
        }
        doPauseAll(keepAutoResume)
    }

    private fun doPauseAll(keepAutoResume: Boolean = false) {
        val targets = _items.value.filter {
            it.state == DownloadState.DOWNLOADING || it.state == DownloadState.PENDING
        }
        if (targets.isEmpty()) return

        // Batch: satu salinan list + satu emisi StateFlow + satu penyimpanan,
        // bukan N kali update/save saat pengguna menekan Pause All.
        // Vonis segar dulu (issue #2675): efek samping hanya untuk
        // item yang BENAR-BENAR ter-pause di transform — item yang
        // selesai di antara filter dan transform tak boleh sudah
        // dibatalkan job-nya/dipasangi bendera cancelledConns bocor.
        val ids = targets.map { it.id }.toSet()
        val pausedItems = ArrayList<DownloadItem>()
        updateTransformed { daftar ->
            daftar.map { item ->
                // Cek ulang status SEGAR (pola #220): item yang selesai
                // atau sudah ter-pause di antara filter dan transform
                // tidak dipaksa dari snapshot basi.
                val stillTarget = item.id in ids &&
                    (item.state == DownloadState.DOWNLOADING ||
                        item.state == DownloadState.PENDING)
                if (stillTarget) {
                    pausedItems += item
                    item.copy(
                        state = DownloadState.PAUSED,
                        autoResume = keepAutoResume && item.autoResume,
                        speedBps = 0,
                        etaSeconds = 0,
                        // Siklus baru bila dilanjutkan lagi (issue #1623).
                        retryCount = 0
                    )
                } else {
                    item
                }
            }
        }
        pausedItems.forEach { item ->
            App.logEvent("DOWNLOAD PAUSED: ${item.fileName}")
            retryAttempts.remove(item.id)
            pendingRetryTokens.remove(item.id)
            speedTracker.reset(item.id)
            cancelAttemptJob(item.id)
            disconnectActive(item.id)
            clearSegProgress(item.id)
        }
        // Persist segera (issue #1739, pola #1558): transisi massal yang
        // dipacu pengguna (termasuk jalur timeout keepAutoResume=true,
        // yang memang harus menyimpan keadaan ter-pause) tak boleh hilang
        // bila proses mati sebelum debounce scheduleSave jalan.
        flushSave()
    }

    fun resumeAll() {
        // Aksi massal wajib menunggu muatan awal (#264): menilai daftar
        // kosong di jendela muat membuat aksi pengguna batal diam-diam.
        if (!loadGate.isCompleted) {
            deferUntilLoaded("resumeAll") { doResumeAll() }
            return
        }
        doResumeAll()
    }

    private fun doResumeAll() {
        // Batch: satu filter + satu update, bukan N kali find() di resume().
        // DOWNLOADING zombie (tanpa job aktif) ikut diantrekan ulang —
        // selaras resume(id); DOWNLOADING ber-job aktif memang sedang
        // berjalan dan tidak disentuh (issue #203).
        val targets = _items.value.filter {
            it.state == DownloadState.PAUSED || it.state == DownloadState.FAILED ||
                it.state == DownloadState.CANCELLED ||
                (it.state == DownloadState.DOWNLOADING && jobs[it.id]?.isActive != true)
        }
        if (targets.isEmpty()) return
        val ids = targets.map { it.id }.toSet()
        // Efek samping hanya untuk item yang benar-benar bertransisi
        // pada vonis segar (issue #2735), atomik terhadap registrasi
        // token handleFailure di monitor yang sama.
        synchronized(this) {
            val transitioned = mutableListOf<String>()
            updateTransformed { daftar ->
                daftar.map { item ->
                    // Periksa ulang status di daftar SEGAR (#220): item yang berubah
                    // di antara filter dan update (selesai lewat resume per-item atau
                    // baru di-pause) tidak boleh dipaksa kembali ke PENDING.
                    val stillTarget = item.id in ids &&
                        (item.state == DownloadState.PAUSED ||
                            item.state == DownloadState.FAILED ||
                            item.state == DownloadState.CANCELLED ||
                            (item.state == DownloadState.DOWNLOADING &&
                                jobs[item.id]?.isActive != true))
                    if (stillTarget) {
                        transitioned.add(item.id)
                        item.copy(state = DownloadState.PENDING, autoResume = true, networkPauseCycles = 0, networkPauseBytes = 0, retryCount = 0)
                    } else {
                        item
                    }
                }
            }
            transitioned.forEach { id ->
                retryAttempts.remove(id)
                pendingRetryTokens.remove(id)
                clearSegProgress(id)
            }
        }
        // Persist segera (issue #1810, pola doPauseAll #1739/#1558):
        // transisi massal ini hanya mengandalkan debounce scheduleSave
        // — proses yang mati dalam jendela 400 ms itu kehilangan
        // transisinya permanen (item tersimpan tetap PAUSED dengan
        // autoResume=false, tak swasembuh saat start berikutnya).
        flushSave()
        startQueued()
    }

    /** Pindahkan item satu posisi ke atas daftar (daftar tampil terbaru
     *  di atas). Pertukaran berlaku untuk item berstatus apa pun yang
     *  diberikan pemanggil: urutan daftar hanya menentukan giliran
     *  antrean item PENDING, dan job yang sedang berjalan terikat ID —
     *  bukan posisi — jadi pertukaran tak mengganggu unduhan aktif.
     *  Pembatasan "item yang sedang mengunduh tak ditawari pindah"
     *  ditegakkan pemanggil UI (menu MainActivity), bukan fungsi ini
     *  (KDoc lama mengklaim sebaliknya — issue #1487). */
    fun moveUp(id: String): Boolean {
        // Pertukaran dinilai + diterapkan di dalam monitor (#274):
        // indeks dari snapshot luar kunci bisa basi saat daftar berubah
        // bersamaan (item terhapus/bertambah) -> tukar salah sasaran
        // atau IndexOutOfBounds.
        var movedName: String? = null
        updateTransformed { cur ->
            val idx = cur.indexOfFirst { it.id == id }
            if (idx <= 0) {
                cur
            } else {
                movedName = cur[idx].fileName
                val items = cur.toMutableList()
                items[idx] = items[idx - 1]
                items[idx - 1] = cur[idx]
                items
            }
        }
        // Nilai balik jujur (issue #935): false = no-op (sudah di
        // tepi), agar pemanggil tidak mengklaim berhasil pindah.
        val name = movedName ?: return false
        App.logEvent("DOWNLOAD MOVED UP: $name")
        return true
    }

    /** Pindahkan item satu posisi ke bawah daftar — pasangan
     *  [moveUp], semantik dan pembatasan pemanggil yang sama. */
    fun moveDown(id: String): Boolean {
        var movedName: String? = null
        updateTransformed { cur ->
            val idx = cur.indexOfFirst { it.id == id }
            if (idx < 0 || idx >= cur.size - 1) {
                cur
            } else {
                movedName = cur[idx].fileName
                val items = cur.toMutableList()
                items[idx] = items[idx + 1]
                items[idx + 1] = cur[idx]
                items
            }
        }
        val name = movedName ?: return false
        App.logEvent("DOWNLOAD MOVED DOWN: $name")
        return true
    }

    fun retryFailed() {
        // Aksi massal wajib menunggu muatan awal (#264, issue #863):
        // retryFailed adalah satu-satunya yang belum bergerbang —
        // ketukan dari halaman remote tepat sesudah proses restart
        // menilai daftar kosong dan hilang diam-diam.
        if (!loadGate.isCompleted) {
            deferUntilLoaded("retryFailed") { doRetryFailed() }
            return
        }
        doRetryFailed()
    }

    private fun doRetryFailed() {
        // Batch: satu salinan daftar + satu emisi StateFlow, bukan N kali
        // updateItem saat pengguna menekan Retry Failed (sama seperti pauseAll).
        // CANCELLED ikut (issue #556): grup seksi "Failed" di daftar
        // memang menampung FAILED + CANCELLED, jadi aksi massalnya
        // harus menjangkau isi grup yang sama.
        val ids = _items.value.filter {
            it.state == DownloadState.FAILED || it.state == DownloadState.CANCELLED
        }.map { it.id }
        if (ids.isEmpty()) return
        val idSet = ids.toSet()
        // Efek samping sesudah vonis segar (issue #2735).
        synchronized(this) {
            val transitioned = mutableListOf<String>()
            updateTransformed { daftar ->
                daftar.map { item ->
                    // Cek ulang status SEGAR (pola #220): item FAILED dari
                    // snapshot yang sudah di-resume manual lalu selesai
                    // tidak boleh dipaksa PENDING lagi (unduh ulang ganda).
                    val stillTarget = item.id in idSet &&
                        (item.state == DownloadState.FAILED ||
                            item.state == DownloadState.CANCELLED)
                    if (stillTarget) {
                        transitioned.add(item.id)
                        // Retry manual = awal baru oleh pengguna (issue #1613):
                        // hitungan siklus jeda-jaringan ikut direset supaya
                        // item yang pernah zombie tidak langsung FAILED lagi
                        // pada jeda jaringan pertamanya sesudah retry.
                        // Tampilan retryCount ikut direset (issue #1623).
                        item.copy(state = DownloadState.PENDING, autoResume = true, error = null, networkPauseCycles = 0, networkPauseBytes = 0, retryCount = 0)
                    } else {
                        item
                    }
                }
            }
            transitioned.forEach { id ->
                retryAttempts.remove(id)
                pendingRetryTokens.remove(id)
            }
        }
        // Persist segera (issue #1810, pola doPauseAll #1739/#1558):
        // sama seperti doResumeAll — transisi FAILED/CANCELLED ->
        // PENDING tak boleh bergantung pada debounce scheduleSave
        // saja; proses mati dalam jendelanya menghilangkan transisi.
        flushSave()
        startQueued()
    }

    fun resumeAutoPaused() {
        // Callback jaringan wajib menunggu muatan awal (#264):
        // onAvailable tidak menembak ulang sampai jaringan berubah
        // lagi, jadi no-op di jendela muat membuat unduhan yang
        // ter-auto-pause macet tanpa pemicu berikutnya.
        if (!loadGate.isCompleted) {
            deferUntilLoaded("resumeAutoPaused") { doResumeAutoPaused() }
            return
        }
        doResumeAutoPaused()
    }

    private fun doResumeAutoPaused() {
        if (!StoragePrefs.isBackgroundEnabled(context)) return
        val ids = _items.value.filter {
            it.autoResume && it.state == DownloadState.PAUSED
        }.map { it.id }
        if (ids.isEmpty()) return
        // Batch: satu salinan list + satu emisi StateFlow, bukan N kali
        // updateItem saat NetworkCallback.onAvailable menembak berulang
        // (sama seperti pauseAll/resumeAll/retryFailed).
        val idSet = ids.toSet()
        // Efek samping sesudah vonis segar (issue #2735).
        synchronized(this) {
            val transitioned = mutableListOf<String>()
            updateTransformed { daftar ->
                daftar.map { item ->
                    // Cek ulang status SEGAR (pola #220): pemicu otomatis
                    // NetworkCallback tidak boleh menghidupkan lagi item
                    // yang sudah selesai/diambil alih sejak snapshot.
                    val stillTarget = item.id in idSet && item.autoResume &&
                        item.state == DownloadState.PAUSED
                    if (stillTarget) {
                        transitioned.add(item.id)
                        // Siklus baru (issue #1623): counter retry dan
                        // tampilan retryCount sama-sama direset.
                        item.copy(state = DownloadState.PENDING, autoResume = true, error = null, retryCount = 0)
                    } else {
                        item
                    }
                }
            }
            transitioned.forEach { id ->
                retryAttempts.remove(id)
                pendingRetryTokens.remove(id)
                clearSegProgress(id)
            }
        }
        startQueued()
    }

    fun cleanupOrphans() {
        // Antrean belum termuat (muatan latar #242): tunda — menilai
        // partial sebagai yatim dari daftar kosong akan menghapus berkas
        // milik item yang belum sempat termuat.
        if (!loadGate.isCompleted) {
            deferUntilLoaded("cleanupOrphans") { cleanupOrphans() }
            return
        }
        // Load terdegradasi (blob antrean corrupt): daftar kosong bukan
        // berarti tak ada partial aktif — lewati agar file user tak terhapus.
        if (shouldSkipOrphanCleanup(_items.value.size, repository.hadStoredItems())) {
            App.logEvent("ORPHAN CLEANUP SKIPPED: stored queue unreadable, keeping partial files")
            return
        }
        // Start dingin hanya menyapu folder staging internal (issue
        // #1445): listFiles folder Download pengguna + folder induk item
        // dan traversal pohon SAF ditunda ke sapuan terjadwal di bawah.
        fileSaver.cleanupOrphanPartials(_items.value, includeExternalDirs = false)
        scheduleDeferredExternalSweep()
    }

    private val externalSweepScheduled = AtomicBoolean(false)

    /** Sapuan folder luar tertunda (issue #1445), sekali per proses:
     *  staging publish yatim di folder tujuan luar + pohon SAF tetap
     *  dibersihkan — hanya tidak di jalur start dingin. Sapuan tekanan
     *  storage (StorageCleanup) tetap menjalankan sapuan penuh seketika
     *  seperti sebelumnya. */
    private fun scheduleDeferredExternalSweep() {
        if (!externalSweepScheduled.compareAndSet(false, true)) return
        scope.launch {
            delay(EXTERNAL_SWEEP_DELAY_MS)
            runCatching { fileSaver.cleanupOrphanPartials(_items.value) }
        }
    }

    fun freeSpaceBytes(): Long = fileSaver.destinationFreeBytes()

    /** Sisa ruang dengan mempertimbangkan volume tujuan aktual (SD card /
     *  folder custom `f:` bisa beda volume dengan penyimpanan internal). */
    fun freeSpaceBytesFor(folderPath: String): Long = fileSaver.destinationFreeBytes(folderPath)

    /** Nama AKTUAL hasil rename/move diunikkkan FileSaver terhadap
     *  berkas di disk, bukan terhadap fileName item lain (issue
     *  #2346): nama aktual bisa sama dengan item terdaftar lain di
     *  folder berbeda, membuat penjaga nama-sama deleteFiles salah
     *  vonis dan kunci partial berbagi. Bila tabrakan, rename sekali
     *  lagi ke nama unik-daftar; gagal rename kedua = catat nama
     *  aktual apa adanya (jujur soal berkas di disk). */
    private fun uniquifyActualName(
        id: String,
        item: DownloadItem,
        result: FileSaver.PublishResult
    ): FileSaver.PublishResult {
        var current = result
        repeat(3) {
            val actual = current.fileName ?: return current
            val others = _items.value.filter { it.id != id }.map { it.fileName }
            if (others.none { FileNames.sameName(it, actual) }) return current
            val target = FileNames.unique(actual) { n ->
                others.any { FileNames.sameName(it, n) }
            }
            val probe = item.copy(
                fileName = actual,
                contentUri = current.contentUri ?: item.contentUri,
                filePath = current.filePath ?: item.filePath
            )
            val renamed = fileSaver.rename(probe, target) ?: return current
            current = renamed.copy(
                contentUri = renamed.contentUri ?: current.contentUri,
                filePath = renamed.filePath ?: current.filePath,
                sourceLeft = current.sourceLeft || renamed.sourceLeft,
                sidecarFailed = current.sidecarFailed || renamed.sidecarFailed
            )
        }
        return current
    }

    fun rename(id: String, newName: String): Boolean =
        synchronized(fileOpsLock) { renameLocked(id, newName) }

    /** Pendahulu yang penggantiannya sedang terparkir (issue #2564):
     *  berkas di path pendahulu saat ini milik PENERUS yang belum
     *  terverifikasi (byte pendahulu asli ada di cadangan .replaced),
     *  jadi rename/move atas pendahulu akan memindahkan berkas
     *  penerus dan commitReplacement sesudahnya meninggalkan
     *  penerus COMPLETED menunjuk path yang sudah tidak ada.
     *  Operasi berkas atas pendahulu ditolak selama parkiran hidup;
     *  sesudah commit entri pendahulu memang pensiun, sesudah
     *  rollback berkasnya pulih dan operasi sah lagi. Urutan kunci
     *  fileOpsLock -> pendingReplacements, sama dengan remove(). */
    private fun isParkedPredecessor(id: String): Boolean =
        synchronized(pendingReplacements) {
            pendingReplacements.values.any { it.predecessor.id == id }
        }

    private fun renameLocked(id: String, newName: String): Boolean {
        val item = _items.value.find { it.id == id } ?: return false
        if (item.state != DownloadState.COMPLETED) return false
        if (isParkedPredecessor(id)) return false
        // Unikkan terhadap item lain agar file hasil rename tidak menimpa
        // milik item lain (renameTo Linux menggantikan target diam-diam).
        val clean = FileNames.unique(FileNames.safe(newName.trim())) { n ->
            _items.value.any {
                it.id != id && FileNames.sameName(it.fileName, n)
            }
        }
        // Validator nama bersama (issue #1165, residu #1139): jalur
        // remote sudah menolak kontrol ISO + pemformat arah Unicode
        // lewat ServerSecurity.isFileNameValid, tetapi rename native
        // hanya memakai FileNames.safe (buang C0+DEL saja) sehingga
        // U+202E dkk. dan kontrol C1 tetap lolos ke nama tersimpan.
        // Satu definisi nama untuk semua jalur: tolak di sini juga.
        if (!ServerSecurity.isFileNameValid(clean)) return false
        if (clean.isBlank() || clean == item.fileName) return false
        val renamedRaw = fileSaver.rename(item, clean)
        val renamed = renamedRaw?.let { uniquifyActualName(id, item, it) }
        if (renamed != null) {
            // FileSaver.rename mengembalikan URI untuk item MediaStore/SAF dan
            // path untuk file: salah kolom membuat serveFile gagal (File("content://…")
            // tak ada -> notFound tanpa mencoba contentUri). Nama yang dicatat
            // adalah nama AKTUAL hasil rename (bisa diunikkkan lagi di dalam
            // FileSaver terhadap berkas asing), bukan nama yang diminta
            // (issue #458).
            val actualName = renamed.fileName ?: clean
            updateItem(id) {
                // Kedua locator diperbarui dari hasil rename: item rute
                // ESP/MediaStore DATA memegang pasangan contentUri +
                // filePath, memperbarui salah satu saja membuat yang
                // lain menunjuk nama lama (issue #2426).
                it.copy(
                    fileName = actualName,
                    contentUri = renamed.contentUri ?: it.contentUri,
                    filePath = renamed.filePath ?: it.filePath
                )
            }
            return true
        }
        return false
    }

    fun setLimitAndPriority(id: String, speedLimitKbps: Int, priority: Int): Boolean {
        // updateItem mengembalikan null bila id tak dikenal (issue
        // #2057): pulang false supaya pemanggil (remote) tahu tidak
        // ada yang berubah, bukan sukses palsu seperti lima aksi lain.
        if (updateItem(id) { it.copy(speedLimitKbps = speedLimitKbps, priority = priority) } == null) return false
        // Dorong batas baru ke throttle attempt yang sedang berjalan
        // (issue #747): tanpa ini limit per-item baru berlaku sesudah
        // attempt berikutnya — tak seperti limit global yang langsung
        // berlaku. Bila limit per-item dikosongkan, throttle kembali ke
        // mode global (limiter bersama mengikuti prefs saat ini).
        activeThrottles[id]?.let { throttle ->
            if (speedLimitKbps > 0) {
                throttle.updateLimit(speedLimitKbps, null)
            } else {
                throttle.updateLimit(StoragePrefs.speedLimitKbps(context), globalRateLimiter())
            }
        }
        return true
    }

    fun setMonitor(id: String, enabled: Boolean) {
        if (_items.value.none { it.id == id }) return
        // Catat sentuhan eksplisit (issue #521): bila item ini sedang
        // menjadi pendahulu penerus yang berjalan, pemulihan otomatis
        // tidak boleh membatalkan keputusan terakhir pengguna ini.
        if (monitorSentuhanPengguna.size >= 256) monitorSentuhanPengguna.clear()
        monitorSentuhanPengguna.add(id)
        // Status dinilai dari item segar di dalam transform (pola
        // #220), bukan snapshot sebelum pemanggilan: status yang
        // berubah di antaranya membuat flag gagal terpasang pada item
        // yang baru COMPLETED (issue #882).
        updateItem(id) { it.copy(monitor = enabled && it.state == DownloadState.COMPLETED) }
    }

    private fun shouldInvalidateResume(item: DownloadItem, currentEtag: String?): Boolean {
        if (item.bytesDownloaded <= 0 || currentEtag.isNullOrBlank()) return false
        // Provenans tak terverifikasi (issue #552): byte parsial
        // sudah ada tetapi etag tersimpan kosong — warisan versi
        // pra-#543 yang tak pernah merekam etag, atau item yang
        // baru pindah mirror (etag host asal dikosongkan saat
        // pindah). Perlakukan sebagai tak terpercaya: mulai segar
        // sekali ini agar byte lama tak terstempel buta sebagai
        // milik resource yang sedang diprobe.
        if (item.etag.isBlank()) return true
        // Batas yang diterima: bila server/probe tak mengirim ETag
        // sama sekali, perbandingan mustahil dan resume berjalan
        // tanpa verifikasi identitas (kondisi di atas sudah pulang
        // false lebih dulu untuk currentEtag kosong).
        // Bandingkan lewat normalisasi (issue #1958): `W/"abc"` dan
        // `"abc"` adalah validator yang sama untuk perbandingan lemah
        // (RFC 9110) — server/probe yang berganti bentuk tak boleh
        // membuang partial yang sah. Kedua sisi dijamin tak blank di
        // titik ini, jadi hasil normalisasi tak pernah null.
        return normalizeEtagForCompare(currentEtag) != normalizeEtagForCompare(item.etag)
    }

    /** Hitung offset resume + selaraskan file parsial dengan catatan bytes.
     *  Idempoten: aman dipanggil dua kali untuk item yang sama (panggilan
     *  kedua selalu KEEP). Dipanggil SEBELUM membuka koneksi agar header
     *  Range bisa di-preset (lihat presetRange). */
    private fun prepareResumeOffset(item: DownloadItem, saver: FileSaver): Long {
        val partialFile = saver.partialFile(item)
        return alignPartialToRecord(partialFile, item.bytesDownloaded)
    }

    /** Selaraskan satu berkas partial dengan catatan byte (issue #1628):
     *  pangkas bila berkas lebih maju dari catatan, buang + kembali 0
     *  bila data hilang atau pangkas gagal. Dipakai prepareResumeOffset
     *  untuk partial LAMA dan runSingle untuk partial TUJUAN sesudah
     *  rename — keduanya wajib memakai vonis yang sama (resumeAction),
     *  kalau tidak byte yatim di tujuan lolos tanpa terlihat. */
    private fun alignPartialToRecord(partialFile: File, downloaded: Long): Long {
        // .part ditanam sebagai symlink (#1921): hapus TAUTANNYA saja
        // (delete() pada symlink tak menyentuh target) lalu mulai dari
        // nol — tanpa ini length() di bawah membaca panjang target dan
        // pangkas mengikuti tautan. Cek di sini menutup kedua pemanggil
        // (prepareResumeOffset + runSingle).
        if (isPlantedSymlink(partialFile)) {
            runCatching { partialFile.delete() }
            return 0
        }
        var aligned = downloaded
        when (resumeAction(downloaded, partialFile.length())) {
            ResumeAction.TRUNCATE_TO_RECORD -> {
                val truncated = runCatching {
                    openNoFollowRandomAccess(partialFile).use { it.setLength(aligned) }
                    true
                }.getOrDefault(false)
                if (!truncated) {
                    aligned = 0
                    partialFile.delete()
                }
            }
            ResumeAction.RESTART -> {
                aligned = 0
                partialFile.delete()
            }
            ResumeAction.KEEP -> Unit
        }
        return aligned
    }

    private suspend fun invalidateChangedResume(item: DownloadItem, etag: String?) {
        if (!shouldInvalidateResume(item, etag)) return
        clearResumeState(item)
    }

    /** Batalkan resume bila ukuran resource berubah (issue #1608): probe
     *  HEAD tahu total segar, tetapi runSegmented dipanggil dengan total
     *  LAMA — resource yang membesar tanpa ETag lalu di-resume memakai
     *  partisi lama dan terbit sebagai prefix terpotong berstatus
     *  COMPLETED (verifySize hanya membandingkan terhadap total lama).
     *  Perlakukan seperti ETag berubah: buang partial + rencana segmen,
     *  jatuh ke jalur segar yang membuat partisi dari total segar. */
    private suspend fun invalidateChangedTotal(item: DownloadItem, freshTotal: Long) {
        if (freshTotal <= 0 || item.totalBytes <= 0 || freshTotal == item.totalBytes) return
        App.logEvent(
            "DOWNLOAD ${item.fileName}: resource size changed " +
                "(${Formats.bytes(item.totalBytes)} -> ${Formats.bytes(freshTotal)}) — discarding resume"
        )
        clearResumeState(item)
    }

    /** Buang state resume (partial + rencana segmen + total + etag) —
     *  dipakai bersama invalidateChangedResume dan invalidateChangedTotal. */
    private suspend fun clearResumeState(item: DownloadItem) {
        val saver = fileSaver
        saver.deletePartialFiles(item)
        updateItem(item.id) {
            it.copy(
                bytesDownloaded = 0,
                totalBytes = 0,
                segments = emptyList(),
                speedBps = 0,
                etaSeconds = 0,
                etag = ""
            )
        }
        clearSegProgress(item.id)
        // Batalkan progres basi (issue #1857): penghapusan progres di
        // writePrepared hanya melihat versi saat encode snapshot — job
        // progres terakhir attempt lama yang mendarat di antara encode
        // dan commit membuat penghapusan dilewati, lalu blob basi itu
        // membangkitkan lagi total/byte lama lewat overlayProgress
        // saat load. Epoch yang naik di sini membuat tulis basi itu
        // ditolak, dan blob yang tersimpan dihapus sekarang juga.
        repository.invalidateProgress()
    }

    private suspend fun monitorLoop() {
        while (true) {
            delay(MONITOR_INTERVAL_MS)
            // CancellationException tak boleh tertelan runCatching
            // (issue #1132): scope yang dibatalkan harus berhenti di
            // putaran ini, bukan satu putaran terlambat.
            runCatching { checkForUpdates() }
                .onFailure { if (it is CancellationException) throw it }
        }
    }

    private suspend fun checkForUpdates() {
        val targets = _items.value.filter {
            it.monitor && it.state == DownloadState.COMPLETED &&
                // Skema tak peka huruf (issue #475): URL kapital yang
                // ditempel persis dari dialog tetap terpantau, selaras
                // pemeriksaan skema probeUrl yang ignoreCase.
                (it.url.startsWith("http://", ignoreCase = true) ||
                    it.url.startsWith("https://", ignoreCase = true))
        }
        // Batas waktu total satu tick (issue #1621): probe berurutan
        // (HEAD 8 dtk + fallback GET per item, sampai 5 hop) membuat
        // satu tick molor berjam-jam untuk puluhan item — delay 30 menit
        // dihitung SESUDAH cek selesai, jadi interval efektif jauh
        // lebih panjang dan server yang lambat menahan semua item
        // sesudahnya. Tick berhenti di batas ini; item yang belum
        // terprobe ikut tick berikutnya. Jam monotonik (kebal lompatan
        // jam dinding) seperti penghitung progres.
        val deadline = monotonicNow() + MONITOR_TICK_BUDGET_MS
        // Rotasi antartick (issue #2663) berbasis identitas item
        // (issue #2671): mulai dari item tertunda tick sebelumnya
        // di posisi barunya pada daftar yang mungkin berubah,
        // bukan indeks lama yang kini menunjuk item berbeda.
        // Kursor diperbarui di kepala tiap iterasi ke item saat
        // ini, jadi break anggaran maupun pembatalan scope
        // sama-sama melanjutkan dari item yang belum terprobe;
        // tick yang tuntas kembali ke kepala.
        val start = monitorStartIndex(
            targets.map { it.id }, monitorCursorId, monitorCursorFallback
        )
        val ordered = rotateFrom(targets, start)
        var deferred = false
        for ((index, item) in ordered.withIndex()) {
            monitorCursorId = item.id
            monitorCursorFallback =
                if (targets.isEmpty()) 0 else (start + index) % targets.size
            if (monotonicNow() >= deadline) {
                App.logEvent(
                    "MONITOR: tick budget ${MONITOR_TICK_BUDGET_MS / 1000}s reached, " +
                        "${ordered.size - index} item(s) deferred to next tick"
                )
                deferred = true
                break
            }
            // Pembatalan scope harus menghentikan tick di antara item
            // (pola #1132): probeUrl sendiri blocking, jadi tanpa ini
            // tick yang dibatalkan tetap menghabiskan semua item.
            coroutineContext.ensureActive()
            runCatching {
                // Snapshot target bisa basi oleh probe item
                // sebelumnya (issue #2504): vonis ulang keadaan
                // terkini sebelum mem-probe.
                if (!isMonitorTargetStillValid(_items.value.find { it.id == item.id })) {
                    return@runCatching
                }
                // Jangan tumpuk bila versi baru sudah sedang
                // diunduh/diantre/ter-pause (issue #2452: penerus
                // ter-pause yang tak dihitung membuat tick ini
                // mem-probe + ditolak DUPLICATE selamanya).
                if (hasActiveMonitorSuccessor(_items.value, item)) {
                    return@runCatching
                }
                val probe = probeUrl(item.url, item.username, item.password, item.headers) ?: return@runCatching
                val sizeChanged = item.totalBytes > 0 && probe.sizeBytes > 0 &&
                    probe.sizeBytes != item.totalBytes
                // ETag dibandingkan sesudah normalisasi (issue #1621):
                // `W/"abc"` dan `"abc"` adalah validator yang sama untuk
                // perbandingan lemah (RFC 9110) — server yang berganti
                // bentuk tak boleh memicu "versi baru" + unduh ulang tiap
                // tick.
                val etagChanged = item.etag.isNotBlank() && !probe.etag.isNullOrBlank() &&
                    normalizeEtagForCompare(probe.etag) != normalizeEtagForCompare(item.etag)
                if (sizeChanged || etagChanged) {
                    // Vonis ulang sesudah probe (issue #2504):
                    // pendahulu yang dihapus/dimatikan monitornya
                    // selama probe tak dibuatkan penerus, dan
                    // penerus memakai data pendahulu TERKINI.
                    val fresh = _items.value.find { it.id == item.id }
                    if (!isMonitorTargetStillValid(fresh) || fresh?.url != item.url ||
                        hasActiveMonitorSuccessor(_items.value, item)
                    ) {
                        return@runCatching
                    }
                    val predecessor = fresh!!
                    App.logEvent(
                        "MONITOR: new version detected for ${item.fileName} " +
                            "(${Formats.bytes(probe.sizeBytes)})"
                    )
                    // Monitoring diteruskan ke item baru; item lama dimatikan
                    // agar tick berikutnya tidak mengantre duplikat penuh lagi.
                    val newId = addDownload(
                        url = predecessor.url,
                        fileName = predecessor.fileName,
                        username = predecessor.username,
                        password = predecessor.password,
                        headers = predecessor.headers,
                        method = predecessor.method,
                        postBody = predecessor.postBody,
                        // Mirror pendahulu ikut diwarisi (issue #519):
                        // tanpa ini unduhan pembaruan tak punya jalur
                        // cadangan yang dikonfigurasi pengguna untuk
                        // berkas yang sama.
                        mirrors = predecessor.mirrors,
                        speedLimitKbps = predecessor.speedLimitKbps,
                        priority = predecessor.priority,
                        // Checksum TIDAK diwarisi (issue #512): checksum
                        // pendahulu adalah sidik jari isi versi LAMA,
                        // sedangkan pemicu penerus justru perubahan isi —
                        // mewarisinya membuat verifikasi penerus mustahil
                        // lolos. Checksum header server tidak lagi
                        // diisi otomatis (issue #1605); penerus hanya
                        // terverifikasi bila pengguna mengisi checksum
                        // baru atau ada sidecar — tanpa itu terbit tanpa
                        // verifikasi, seperti unduhan biasa.
                        checksum = "",
                        destination = predecessor.destination,
                        folderPath = predecessor.folderPath,
                        monitor = true,
                        replacesItemId = predecessor.id,
                        // Asal diwarisi (issue #1660): penerus adalah
                        // versi baru unduhan yang sama — bila pendahulu
                        // dari remote, penerusnya pun tak ikut auto-open.
                        addedViaRemote = predecessor.addedViaRemote
                    )
                    if (newId.isNotEmpty()) {
                        updateItem(item.id) { it.copy(monitor = false) }
                        // Jendela penerus BARU dibuka (issue #528):
                        // tanda sentuhan #521 yang lebih tua dari
                        // jendela ini — termasuk tanda dari tindakan
                        // MENGAKTIFKAN monitor itu sendiri — harus
                        // gugur; yang dihitung hanya sentuhan SELAMA
                        // jendela penerus ini berjalan. Tanpa ini
                        // pemulihan #512/#518/#520 terblokir pada
                        // kegagalan penerus pertama.
                        monitorSentuhanPengguna.remove(item.id)
                    }
                }
            }.onFailure { e ->
                // Kegagalan probe per item dulu ditelan diam-diam (issue
                // #1621): tanpa log, tick yang molor/macet tak bisa
                // didiagnosis. CancellationException diteruskan (pola
                // #1132) supaya pembatalan scope menghentikan tick.
                if (e is CancellationException) throw e
                App.logEvent("MONITOR: probe failed for ${item.fileName}: ${e.message?.take(120)}")
            }
        }
        // Tick tuntas tanpa tertunda: tick berikut mulai dari
        // kepala lagi (issue #2663).
        if (!deferred) {
            monitorCursorId = null
            monitorCursorFallback = 0
        }
    }

    @Volatile private var sharedLimiter: GlobalRateLimiter? = null
    private val limiterLock = Any()

    private fun globalRateLimiter(): GlobalRateLimiter? {
        val limit = StoragePrefs.speedLimitKbps(context)
        if (limit <= 0) {
            // Batalkan throttle global bila pengguna mematikan limit
            // supaya download baru tidak terkena throttle sisa sesi lama.
            synchronized(limiterLock) { sharedLimiter = null }
            return null
        }
        synchronized(limiterLock) {
            val current = sharedLimiter
            // Samakan nilai bila prefs berubah tanpa lewat refreshSpeedLimit
            // (mis. ganti 512->2048 yang sebelumnya diam-diam tetap 512).
            if (current != null) {
                current.setLimit(limit)
                return current
            }
            val created = GlobalRateLimiter(limit)
            sharedLimiter = created
            return created
        }
    }

    /** Samakan limiter global dengan prefs setelah spinner limit diubah:
     *  instance dipegang bersama (termasuk download yang sedang jalan),
     *  jadi setLimit langsung berlaku tanpa restart. Pola sama seperti
     *  refreshMaxConcurrent/refreshTimeouts/refreshUserAgent. */
    fun refreshSpeedLimit() {
        val limit = StoragePrefs.speedLimitKbps(context)
        // Ambil/buat instance limiter bersama di dalam kunci (pola
        // globalRateLimiter): tanpa kunci, dua pemanggil bisa membuat dua
        // instance dan throttle baru terikat ke instance yang berbeda.
        val limiter = synchronized(limiterLock) {
            if (limit <= 0) {
                sharedLimiter = null
                null
            } else {
                sharedLimiter?.apply { setLimit(limit) }
                    ?: GlobalRateLimiter(limit).also { sharedLimiter = it }
            }
        }
        // Ikat ulang throttle yang sedang berjalan (issue #1622): klaim
        // "langsung berlaku" hanya benar bila limiter sudah ada — bila
        // limit sebelumnya 0, throttle attempt berjalan memegang
        // (limitKbps=0, shared=null) dan pembuatan instance baru di atas
        // tak terlihat olehnya, jadi unduhan besar tetap full-speed
        // sampai attempt berikutnya. Pola sama seperti setLimitAndPriority
        // (#747) untuk limit per-item. Arah sebaliknya ikut: limit global
        // yang dimatikan melepas throttle mode-global ke full-speed.
        // Hanya item TANPA limit per-item yang diikat ulang (mode
        // global); limit per-item menang atas global dan tak disentuh.
        val currentItems = _items.value
        activeThrottles.forEach { (id, throttle) ->
            val itemLimit = currentItems.find { it.id == id }?.speedLimitKbps ?: return@forEach
            refreshedGlobalThrottle(itemLimit, limit)?.let { effective ->
                throttle.updateLimit(effective, limiter)
            }
        }
    }

    /** Hasil pindah berkas (issue #2232): pindah yang meninggalkan
     *  sumber/sidecar BUKAN sukses penuh — pemanggil wajib membedakannya
     *  (toast + penanda item), bukan hanya `Boolean`. Padanan
     *  `MsMoveOutcome.MOVED_SOURCE_LEFT` jalur remote. Bila kedua
     *  penanda menyala, `MOVED_SOURCE_LEFT` yang dilaporkan (duplikat di
     *  lokasi lama lebih berat daripada sidecar hilang); kedua fakta
     *  tetap tersimpan di item (`movedSourceLeft`/`movedSidecarFailed`). */
    enum class MoveOutcome { MOVED, MOVED_SOURCE_LEFT, MOVED_SIDECAR_FAILED, FAILED }

    /** Mengembalikan hasil pindah (issue #999, diperketat #2232):
     *  FileSaver.move menelan semua kegagalan menjadi null, jadi tanpa
     *  nilai kembalian ini pemanggil tak bisa memberi tahu pengguna bahwa
     *  pemindahan gagal dan berkas tetap di lokasi lama. Sejak #2232
     *  nilai kembalian bukan lagi Boolean: `result != null` saja berarti
     *  berkas SUDAH di lokasi baru dan item tetap di-repoint ke sana —
     *  tetapi bila penanda `sourceLeft`/`sidecarFailed` menyala,
     *  hasilnya `MOVED_SOURCE_LEFT`/`MOVED_SIDECAR_FAILED` dan penanda
     *  itu dicatat di item, bukan dilaporkan sebagai sukses penuh. */
    fun move(id: String, destTreeUri: Uri): MoveOutcome =
        synchronized(fileOpsLock) { moveLocked(id, destTreeUri) }

    private fun moveLocked(id: String, destTreeUri: Uri): MoveOutcome {
        val item = _items.value.find { it.id == id } ?: return MoveOutcome.FAILED
        if (item.state != DownloadState.COMPLETED) return MoveOutcome.FAILED
        // Pendahulu terparkir (issue #2564): berkas di path-nya milik
        // penerus belum terverifikasi -- pola renameLocked.
        if (isParkedPredecessor(id)) return MoveOutcome.FAILED
        val moved = fileSaver.move(item, destTreeUri) ?: return MoveOutcome.FAILED
        val result = uniquifyActualName(id, item, moved)
        updateItem(id) {
            it.copy(
                contentUri = result.contentUri,
                filePath = result.filePath,
                fileName = result.fileName ?: item.fileName,
                movedSourceLeft = result.sourceLeft,
                movedSidecarFailed = result.sidecarFailed
            )
        }
        // Invalidasi cache galeri supaya file yang dipindah langsung terdeteksi.
        com.tasirin.httpdownloadmanager.App.httpServer.invalidateFsRootsCache()
        return when {
            result.sourceLeft -> MoveOutcome.MOVED_SOURCE_LEFT
            result.sidecarFailed -> MoveOutcome.MOVED_SIDECAR_FAILED
            else -> MoveOutcome.MOVED
        }
    }

    /** Watchdog satu aliran item [id] (issue #2859): limit dinilai
     *  TERKINI tiap check (#1509, per-item segar menang atas global),
     *  jumlah aliran berbagi limit itu dihitung dari koneksi aktif
     *  (per-item: koneksi item ini; global: semua koneksi), dan byte
     *  agregat item dari penghitung throttle bersama. */
    private fun watchdogFor(id: String, fallbackPerItemKbps: Int): DownloadHealthWatchdog {
        fun perItemNow(): Int =
            _items.value.find { it.id == id }?.speedLimitKbps ?: fallbackPerItemKbps
        return DownloadHealthWatchdog(
            limitSupplier = {
                val perItem = perItemNow()
                if (perItem > 0) perItem else StoragePrefs.speedLimitKbps(context)
            },
            streamsSupplier = {
                if (perItemNow() > 0) {
                    activeConns[id]?.size ?: 1
                } else {
                    activeConns.values.sumOf { it.size }
                }
            },
            aggregateSupplier = { throttleTotals[id]?.get() ?: -1L }
        )
    }

    private fun attemptStart(id: String) {
        val item = _items.value.find { it.id == id } ?: return
        if (item.state != DownloadState.PENDING) return
        if (canStartNow()) {
            ensureServiceRunning()
            StorageCleanup.runIfLow(context, _items.value)
            launchItem(item)
        }
    }

    private fun canStartNow(): Boolean {
        if (jobs.size < cachedMaxConcurrent) return true
        return jobs.values.count { it.isActive } < cachedMaxConcurrent
    }

    private fun startQueued() {
        val max = cachedMaxConcurrent
        val smallFirst = StoragePrefs.isSmallFirstEnabled(context)
        val pending = _items.value
            .filter { it.state == DownloadState.PENDING }
            .sortedWith(downloadQueueOrder(smallFirst))
        var active = jobs.values.count { it.isActive }
        if (active < max && pending.isNotEmpty()) {
            ensureServiceRunning()
        }
        StorageCleanup.runIfLow(context, _items.value)
        for (item in pending) {
            if (active >= max) break
            if (pendingRetryTokens.containsKey(item.id)) continue
            if (launchItem(item)) active++
        }
    }

    private fun launchItem(item: DownloadItem): Boolean {
        // Nilai ulang state SEGAR (issue #2282): snapshot antrean
        // bisa basi — pause/cancel yang mendarat sebelum job
        // terdaftar dulu ditimpa DOWNLOADING oleh coroutine di
        // bawah sehingga unduhan jalan lagi melawan perintah user.
        val fresh = _items.value.find { it.id == item.id } ?: return false
        if (fresh.state != DownloadState.PENDING) return false
        synchronized(jobs) {
            // Job yang sedang unwind sesudah cancel (isActive false,
            // isCompleted false) tetap memblokir attempt kedua untuk
            // id yang sama maupun nama partial yang sama (issue
            // #2857); item tetap PENDING dan diluncurkan
            // startQueued dari invokeOnCompletion job lama.
            if (launchBlockedByExistingJob(
                    jobs.containsKey(item.id),
                    jobs[item.id]?.isCompleted == true
                )
            ) return false
            if (hasBlockingSameNameAttempt(
                    attemptFileNames.entries.flatMap { (id, names) ->
                        names.map { name ->
                            Triple(id, name, jobs[id]?.isCompleted == true)
                        }
                    },
                    item.id,
                    fresh.fileName
                )
            ) return false
            if (jobs.size >= cachedMaxConcurrent && jobs.values.count { it.isActive } >= cachedMaxConcurrent) {
                return false
            }
            // Bendera batal hanya dibersihkan bila attempt benar-benar
            // meluncur (issue #2857): percobaan launch yang terblokir
            // unwind job lama tak boleh membuka gerbang koneksi job
            // lama itu.
            cancelledConns.remove(item.id)
            // Registrasi nama SEBELUM coroutine diluncurkan (issue
            // #2929): coroutine di Dispatchers.IO bisa mengklaim nama
            // baru sebelum baris sesudah scope.launch sempat jalan,
            // dan klaim itu wajib mendarat di himpunan ini.
            // Instance himpunannya ditangkap handler completion
            // (issue #2985) agar pencabutan bisa memeriksa
            // IDENTITAS pemiliknya, bukan sekadar kunci.
            // newKeySet menuntut API 24; minSdk 23 memakai
            // setFromMap yang setara.
            val attemptNames: MutableSet<String> =
                Collections.newSetFromMap(
                    ConcurrentHashMap<String, Boolean>()
                ).apply { add(fresh.fileName) }
            attemptFileNames[item.id] = attemptNames
            val job = scope.launch {
                try {
                    // Transisi bersyarat di dalam kunci updateItem
                    // (issue #2282): pause/cancel sesudah job
                    // terdaftar tetapi sebelum coroutine jalan tak
                    // boleh ditimpa DOWNLOADING.
                    val started = updateItem(item.id) {
                        if (it.state == DownloadState.PENDING) {
                            it.copy(state = DownloadState.DOWNLOADING)
                        } else {
                            it
                        }
                    }
                    if (started?.state != DownloadState.DOWNLOADING) {
                        return@launch
                    }
                    App.logEvent("DOWNLOAD STARTED: ${started.fileName}")
                    runDownload(started)
                } catch (e: CancellationException) {
                    // Attempt mati terbatalkan: parkiran penggantian yang
                    // belum commit tak boleh yatim (issue #908) — jalur ini
                    // melewati handleFailure seluruhnya. No-op murah bila
                    // tak ada parkiran. Bergerbang pemilik (issue #911):
                    // attempt yang lebih baru untuk id yang sama memiliki
                    // parkirannya sendiri.
                    rollbackReplacementIfOwner(item.id, coroutineContext[Job])
                    throw e
                } catch (e: Throwable) {
                    // Error runtime (mis. NoSuchMethodError) diubah jadi status FAILED,
                    // bukan force close.
                    // Kegagalan yang muncul sesudah job dibatalkan (pause/cancel
                    // menutup soket -> SocketException) BUKAN kegagalan unduhan:
                    // tanpa konversi ini handleFailure bisa menimpa status
                    // PAUSED yang baru ditulis pause() (issue #743).
                    // Rollback parkiran SEBELUM konversi (issue #908):
                    // cabang konversi tak mencapai handleFailure, dan
                    // rollback di sana bersifat no-op murah. Bergerbang
                    // pemilik (issue #911) seperti jalur batal di atas.
                    if (!coroutineContext.isActive) {
                        rollbackReplacementIfOwner(item.id, coroutineContext[Job])
                        throw CancellationException()
                    }
                    handleFailure(item.id, e.message)
                }
            }
            jobs[item.id] = job
            job.invokeOnCompletion {
                // Hapus hanya bila masih job ini (berpasangan-nilai):
                // remove() buta bisa menendang registrasi job lain
                // untuk id yang sama. Registrasi dipertahankan selama
                // unwind (issue #2857), jadi handler inilah yang
                // membuka gerbang attempt berikutnya lewat
                // startQueued.
                // Registrasi nama dicabut utuh (semua nama attempt,
                // issue #2929) hanya bila job ini masih pemilik
                // registrasi jobs-nya; job penerus untuk id yang
                // sama tak boleh kehilangan registrasinya.
                // Handler ini tak memegang synchronized(jobs), jadi
                // attempt BARU id yang sama bisa memasang
                // registrasinya di antara jobs.remove di bawah dan
                // pencabutan nama (issue #2985): remove buta atas
                // kunci akan menghapus registrasi attempt baru itu
                // dan membuka gerbang anti-tabrakan partial.
                // Remove berpasangan-nilai pun tak cukup — himpunan
                // {nama} lama dan baru yang isinya sama dinilai
                // equal. Pencabutan wajib memeriksa identitas
                // instance di bawah kunci yang sama dengan pemasang
                // registrasi (launchItem).
                if (jobs.remove(item.id, job)) {
                    synchronized(jobs) {
                        if (attemptFileNames[item.id] === attemptNames) {
                            attemptFileNames.remove(item.id)
                        }
                    }
                }
                startQueued()
            }
            return true
        }
    }

    private fun publishItem(
        saver: FileSaver,
        partial: File,
        fileName: String,
        item: DownloadItem
    ): FileSaver.PublishResult =
        // Publish penerus monitor ikut fileOpsLock (issue #2564):
        // backup pendahulu -> parkiran -> tulis berkas penerus ke
        // path pendahulu wajib atomik terhadap rename/move/remove/
        // clearCompleted pendahulu. Tanpa kunci bersama, move yang
        // mulai lebih dulu (salin lama di bawah fileOpsLock) bisa
        // menghapus sumbernya sesudah publish menulis penerus di
        // path yang sama, dan rename yang menyela sesudah backup
        // memindahkan berkas penerus. Publish item biasa tak
        // menyentuh berkas item lain, jadi tak ikut mengunci.
        // Jendela sesudah publishItem kembali (checksum/organize
        // sampai commit/rollback) dijaga isParkedPredecessor di
        // rename/move/clearCompleted.
        if (item.replacesItemId.isNotEmpty()) {
            synchronized(fileOpsLock) { publishItemLocked(saver, partial, fileName, item) }
        } else {
            publishItemLocked(saver, partial, fileName, item)
        }

    /** Ruang bebas tujuan publish deterministik (issue #2860):
     *  folderPath path polos/f: dinilai StatFs path itu, m: dan
     *  tujuan download/internal volume utama; kaskade bawaan tak
     *  deterministik = null (tanpa pra-cek, catatan agregat saja). */
    private fun publishDestinationFreeBytes(
        saver: FileSaver,
        item: DownloadItem
    ): Long? {
        val fp = item.folderPath.trim()
        return when {
            fp.startsWith("m:") -> saver.freeBytesOrNull()
            fp.isNotEmpty() -> runCatching {
                android.os.StatFs(fp.removePrefix("f:")).availableBytes
            }.getOrNull()
            item.destination == "download" || item.destination == "internal" ->
                saver.freeBytesOrNull()
            else -> null
        }
    }

    private fun publishItemLocked(
        saver: FileSaver,
        partial: File,
        fileName: String,
        item: DownloadItem
    ): FileSaver.PublishResult {
        val cleanName = FileNames.safe(fileName)
        val publishBytes = runCatching { partial.length() }.getOrDefault(0L)
        // Salinan publish dicatat SEBELUM penyalinan berjalan (issue
        // #2860, residu #2799): mencatat sesudahnya membuat penulis
        // paralel baru menilai ruang segar sesudah salinan besar
        // selesai, bukan selama salinan menggerus ruang. Vonis
        // catatan diabaikan seperti sebelumnya — yang berhenti
        // adalah tulis berikutnya, bukan publish ini.
        if (publishBytes > 0) {
            val buckets = publishAggregateBuckets(
                item.folderPath, item.destination,
                StoragePrefs.getTextFolder(context)
            )
            // Salin lintas volume yang jelas tak muat digagalkan
            // SEBELUM menyalin (partial utuh untuk retry), bukan
            // ENOSPC di tengah salin: hanya bila tujuan deterministik
            // (satu ember) dan embernya beda dari ember partial —
            // sevolume bisa rename tanpa byte baru.
            val partialBucket = aggregateVolumeKey(
                partial.absoluteFile.parent ?: ""
            )
            if (buckets.size == 1 && buckets[0] != partialBucket) {
                val destFree = publishDestinationFreeBytes(saver, item)
                if (destFree != null && destFree < publishBytes + MIN_FREE_BYTES) {
                    throw IOException(
                        "Storage almost full at destination " +
                            "(free ${Formats.bytes(destFree)}, " +
                            "need ${Formats.bytes(publishBytes)})"
                    )
                }
            }
            for (bucket in buckets) {
                aggregateSpaceGuard.noteWritten(bucket, publishBytes) {
                    saver.freeBytesOrNull()
                }
            }
        }
        // Penerus monitor (#199, diperketat #215): berkas terbit pendahulu
        // TIDAK dihapus di muka — versi lama adalah satu-satunya salinan
        // bagus sampai penerus terbukti terbit DAN lolos checksum. Bila
        // path-nya berkas biasa, berkas itu digeser ke nama cadangan
        // (nama tujuan bebas, byte utuh); publish yang melempar di sini
        // memulihkan cadangan sendiri. Bila geser cadangan GAGAL, publish
        // DIBATALKAN (issue #1615) — jangan hapus pendahulu tanpa
        // cadangan. Pendahulu murni URI MediaStore (tanpa path) tidak
        // bisa digeser, jadi diparkir tanpa cadangan dan baru dihapus
        // commitReplacement sesudah penerus terbit + lolos checksum
        // (issue #2448) — menghapusnya di muka menghilangkan versi lama
        // bila publish/checksum penerus kemudian gagal.
        val predecessor = item.replacesItemId.takeIf { it.isNotEmpty() }
            ?.let { pid -> _items.value.find { it.id == pid } }
        var backup: File? = null
        var stale: File? = null
        if (predecessor != null) {
            val predFile = predecessor.filePath
                ?.takeIf { it.isNotEmpty() }?.let { File(it) }
            if (predFile != null && predFile.isFile) {
                val aside = File(predFile.parentFile, predFile.name + ".replaced")
                if (aside.isFile) {
                    // Cadangan dari finalisasi terputus masih ada: byte ASLI
                    // pendahulu ada di dalamnya dan TIDAK boleh dihapus
                    // sebelum ada yang terverifikasi (#249 — dulu aside lama
                    // dihapus di sini sehingga rollback memulihkan byte
                    // percobaan, bukan versi bagus asli). Aside lama tetap
                    // cadangan resmi; berkas yang kini menempati path (byte
                    // percobaan) digeser ke .stale untuk dibuang nanti.
                    val staleFile = File(
                        predFile.parentFile, predFile.name + ".replaced.stale"
                    )
                    runCatching { if (staleFile.isFile) staleFile.delete() }
                    if (runCatching { saver.renameRegularFile(predFile, staleFile) }
                            .getOrDefault(false)
                    ) {
                        backup = aside
                        stale = staleFile
                    } else if (runCatching { saver.renameRegularFile(predFile, aside) }
                            .getOrDefault(false)
                    ) {
                        // Geser .stale gagal (kasus IO eksotik): kembali ke
                        // perilaku lama agar alur tetap satu cadangan.
                        // renameTo menimpa aside secara atomik, jadi aside
                        // lama TIDAK dihapus dulu (issue #1615): bila
                        // rename ini ikut gagal, byte ASLI di aside lama
                        // tetap utuh dan publish dibatalkan di bawah.
                        backup = aside
                    }
                } else if (runCatching { saver.renameRegularFile(predFile, aside) }
                        .getOrDefault(false)
                ) {
                    backup = aside
                }
                val b = backup
                if (b == null) {
                    // Cadangan gagal diamankan (berkas terkunci / FS
                    // read-only sesaat) dan tak ada .replaced lama:
                    // JANGAN hapus pendahulu di muka (issue #1615).
                    // Tanpa cadangan, publish yang kemudian gagal (disk
                    // penuh) akan menghilangkan satu-satunya salinan
                    // bagus — dan catch publish hanya memulihkan bila
                    // backup != null. Batalkan publish; partial penerus
                    // tetap tersimpan (desain #1434) untuk percobaan
                    // ulang saat kunci lepas.
                    throw IOException(
                        "Cannot back up predecessor before publish: ${predecessor.fileName}"
                    )
                }
                // Entri pendahulu + berkas cadangan DIPARKIR sekarang —
                // SEBELUM publish berjalan (issue #1408). Dulu parkiran
                // baru dipasang sesudah publish kembali, tetapi publish
                // menulis byte penerus tepat ke path pendahulu yang baru
                // dibebaskan dan salinan antarvolume bisa berjalan
                // berdetik-detik: remove() pendahulu di jendela itu tak
                // menemukan parkiran, menilai pendahulu item biasa, dan
                // menghapus berkas yang sedang ditulis penerus. Dengan
                // parkiran terpasang di sini, remove() jatuh ke jalur
                // parkiran #1287 (berkas terbit bersama tak tersentuh,
                // commit/rollback penerus menjadi no-op bersih).
                // Kegagalan publish melepaskan parkiran ini di catch di
                // bawah karena rollback-nya ditangani langsung di sana.
                // Pemasangan parkiran lewat monitor yang sama dengan
                // remove()/commit/rollback (issue #1619).
                synchronized(pendingReplacements) {
                    pendingReplacements[item.id] =
                        PendingReplacement(predecessor, b, stale)
                }
            } else {
                // Pendahulu tanpa berkas lokal (murni URI MediaStore,
                // atau path-nya sudah hilang): tak ada yang bisa digeser
                // ke cadangan, tetapi menghapusnya di muka (perilaku
                // lama) menghilangkan satu-satunya versi bagus bila
                // publish penerus gagal atau checksumnya tak cocok
                // (issue #2448). Parkir tanpa cadangan seperti jalur
                // berkas-biasa: publish menerbitkan penerus dengan nama
                // unik bila bentrok, commitReplacement menghapus baris
                // MediaStore pendahulu + memensiunkan entrinya sesudah
                // verifikasi lolos, dan rollback cukup melepas parkiran
                // karena pendahulu tak pernah disentuh.
                synchronized(pendingReplacements) {
                    pendingReplacements[item.id] =
                        PendingReplacement(predecessor, null, null)
                }
            }
        }
        val result = try {
            if (item.folderPath.isNotBlank()) {
                saver.publishToPath(partial, cleanName, item.folderPath)
                    ?: throw IOException("Destination folder is invalid or not writable: ${item.folderPath}")
            } else {
                saver.publish(partial, cleanName, item.destination)
            }
        } catch (e: Exception) {
            // Publish gagal: rollback ditangani langsung di sini
            // (cadangan dipulihkan ke path tujuan di bawah), jadi
            // parkiran yang dipasang sebelum publish (issue #1408)
            // dilepas — tanpa ini rollbackReplacement pemanggil akan
            // menilai ulang parkiran yang cadangannya sudah berpindah
            // dan bisa menghapus berkas pendahulu yang baru dipulihkan.
            // Lepas-parkiran + pemulihan diserialkan terhadap remove()
            // lewat monitor yang sama seperti rollback/commit (issue
            // #1619): remove(pendahulu) yang menyela di antara keduanya
            // akan menilai "parkiran tak ada" lalu menghapus berkas di
            // path bersama yang baru dipulihkan.
            synchronized(pendingReplacements) {
                if (predecessor != null) pendingReplacements.remove(item.id)
                val b = backup
                val target = predecessor?.filePath
                    ?.takeIf { it.isNotEmpty() }?.let { File(it) }
                if (b != null && target != null && !target.exists()) {
                    // (issue #2111): pulihkan lewat renameRegularFile —
                    // cadangan yang ditukar symlink tak boleh pindah
                    // sebagai tautan ke path pendahulu.
                    runCatching { saver.renameRegularFile(b, target) }
                }
                stale?.let { s -> runCatching { s.delete() } }
            }
            throw e
        }
        // Pendahulu (bercadangan maupun murni MediaStore, issue #2448)
        // TIDAK dipensiunkan di sini: pensiun sebelum penjaga
        // keberadaan #881 membuat menghapus penerus di jendela publish
        // menghilangkan kedua versi (issue #890). Entri + parkiran
        // tetap terpasang (sebelum publish, issue #1408) sampai
        // pemanggil mencapai commit/rollbackReplacement; corong
        // publishCommitOrganize selalu mencapai salah satunya, dan
        // handleFailure menjadi jaring pengaman rollback-nya.
        // Buang snapshot galeri server (issue #558): publishItem
        // adalah corong terbit semua jalur unduhan, dan galleryCache
        // server tak tersentuh notifikasi FileSaver/MediaLibrary.
        // Listing media + ZIP ikut dibuang (issue #660): keduanya hanya
        // terinvalidasi finalisasi upload, jadi unduhan biasa yang
        // selesai tak muncul di sana sampai TTL berakhir.
        App.invalidateServerDownloadCaches(result.filePath)
        // Salinan publish ikut terhitung penjaga agregat (issue
        // #2799): byte-nya dicatat ke ember volume TUJUAN agar
        // penulis paralel berikutnya menilai ruang segar lebih
        // awal. Vonisnya sengaja diabaikan — publish sudah sukses,
        // melempar di sini akan memvonis unduhan terbit sebagai
        // gagal; yang berhenti adalah tulis berikutnya.
        val publishedParent = result.filePath
            ?.takeIf { it.startsWith("/") }
            ?.let { File(it).parent }
        if (publishBytes > 0) {
            // Publish MediaStore/SAF murni ber-filePath null tetap
            // tercatat (issue #2860): ember internal sebagai
            // pendekatan volume utama; catatan berlebih hanya
            // memajukan cek segar penulis paralel.
            aggregateSpaceGuard.noteWritten(
                publishedParent?.let { aggregateVolumeKey(it) } ?: "internal",
                publishBytes
            ) {
                if (publishedParent != null) {
                    runCatching {
                        android.os.StatFs(publishedParent).availableBytes
                    }.getOrNull()
                } else {
                    saver.freeBytesOrNull()
                }
            }
        }
        return result
    }

    /** Pulihkan penggantian terparkir yang ditinggal mati proses (#237).
     *  publishItem menggeser berkas pendahulu ke "<nama>.replaced" selama
     *  checksum penerus diverifikasi; commit menghapus cadangan itu dan
     *  rollback menamainya kembali. Bila proses mati di antaranya, cadangan
     *  masih ada saat start dan keputusan yang aman adalah rollback: byte
     *  penerus yang belum terverifikasi dibuang, byte pendahulu dipulihkan,
     *  dan entri penerus kehilangan penunjuk berkas terbitnya — tanpa itu,
     *  menghapus entri pendahulu/penerus dari UI bisa menghapus berkas
     *  yang salah karena keduanya menunjuk path yang sama. */
    private fun reconcileOrphanedReplacements(): Boolean {
        // Snapshot hanya INPUT keputusan berkas; hasil akhirnya
        // diterapkan ke daftar TERKINI di dalam monitor di bawah —
        // penetapan langsung _items.value dari salinan ini menimpa
        // mutasi pengguna (pause/resume/remove/add) yang mendarat
        // selama loop berkas berjalan (#304).
        val snapshot = _items.value
        val clearedIds = mutableSetOf<String>()
        for (successor in snapshot.filter { it.replacesItemId.isNotEmpty() }) {
            val predecessor = snapshot.find { it.id == successor.replacesItemId }
            // Path target bisa juga diturunkan dari penerus sendiri
            // (#317): pendahulu yang sudah dihapus pengguna (atau
            // filePath-nya kosong) membuat loop lama berhenti SEBELUM
            // cabang pembersih stale, jadi .replaced.stale di sebelah
            // path terbit penerus menetap selamanya. Penerus terbit
            // di path yang sama dengan pendahulunya, jadi filePath
            // penerus adalah petunjuk yang sah.
            val path = predecessor?.filePath?.takeIf { it.isNotEmpty() }
                ?: successor.filePath?.takeIf { it.isNotEmpty() }
                ?: continue
            val target = File(path)
            val aside = File(target.parentFile, target.name + ".replaced")
            if (!aside.isFile) {
                // Tanpa cadangan, .replaced.stale di sebelahnya yatim
                // (#276): sisa proses yang mati di antara dua penghapusan
                // commitReplacement (cadangan terhapus, stale belum).
                // Byte percobaan tidak dirujuk item mana pun dan tidak
                // bisa menjadi pasangan finalisasi berjalan (finalisasi
                // selalu memegang cadangannya) — buang agar tidak menetap
                // sebesar berkas penuh di folder terbit pengguna.
                runCatching {
                    File(target.parentFile, target.name + ".replaced.stale").delete()
                }
                continue
            }
            // Pendahulu sudah tidak ada di daftar: cadangannya JANGAN
            // dipulihkan (itu menghidupkan lagi berkas yang sengaja
            // dihapus pengguna). Stale-nya sudah dibuang di cabang
            // tanpa cadangan bila tak ada; bila cadangan masih ada,
            // biarkan apa adanya untuk keputusan jalur lain.
            if (predecessor == null) {
                // Stale tetap byte percobaan gagal: buang juga di sini.
                runCatching {
                    File(target.parentFile, target.name + ".replaced.stale").delete()
                }
                continue
            }
            // Target JANGAN dihapus tanpa memeriksa isinya (issue #1620):
            // sesudah proses mati, pengguna/aplikasi lain bisa menulis
            // berkas baru yang sah ke path ini (unduh ulang manual nama
            // sama) — memulihkan versi lama di atasnya menghilangkan
            // berkas baru itu permanen. Lewati pemulihan bila target
            // tampak bukan byte penerus yang gagal (milik item hidup
            // lain, atau ukurannya tak sama dengan total tercatat);
            // cadangan (.replaced) tetap ada untuk percobaan ulang
            // penerus, dan keputusan ini dicatat di log server.
            if (target.exists()) {
                val ownedByOther = snapshot.any {
                    it.id != predecessor.id && it.id != successor.id &&
                        it.filePath?.takeIf { p -> p.isNotEmpty() } == path
                }
                if (!shouldRestorePredecessor(
                        target.exists(), target.length(), successor.totalBytes,
                        fileSaver.hasAdaptiveTemps(successor), ownedByOther
                    )
                ) {
                    App.logEvent(
                        "REPLACE RECONCILE: skip restore ${target.name} — target " +
                            "looks like a newer file, keeping backup ${aside.name}"
                    )
                    continue
                }
                runCatching { target.delete() }
            }
            // (issue #2111): pulihkan lewat renameRegularFile — cadangan
            // yang ditukar symlink tak boleh pindah sebagai tautan ke
            // path pendahulu; gagal-tertutup, cadangan tetap terparkir
            // untuk percobaan pemulihan berikutnya.
            val restored = runCatching { fileSaver.renameRegularFile(aside, target) }
                .getOrDefault(false)
            if (!restored) continue
            // Byte percobaan finalisasi sebelumnya (#249) ikut dibuang:
            // rollback berarti kembali ke byte pendahulu asli.
            runCatching {
                File(target.parentFile, target.name + ".replaced.stale").delete()
            }
            clearedIds += successor.id
            App.logEvent(
                "REPLACE RECONCILE: restored ${target.name} from backup " +
                    "after process death"
            )
        }
        if (clearedIds.isEmpty()) return false
        // Penerus tidak pernah selesai (commit selalu mendahului
        // penandaan COMPLETED): kosongkan penunjuk berkas terbitnya,
        // dinilai atas daftar terkini di dalam kunci. flushSave tidak
        // dipanggil di sini: satu-satunya pemanggil (init) berjalan
        // pre-gate sehingga panggilan itu selalu no-op — persistensi
        // ditanggung flush penutup init (lewat saveDeferredPreGate
        // yang ditandai scheduleSave di updateTransformed ini).
        updateTransformed { cur ->
            cur.map {
                if (it.id in clearedIds) {
                    it.copy(filePath = null, contentUri = null)
                } else {
                    it
                }
            }
        }
        return true
    }

    /** Verifikasi penerus lolos: pensiunkan pendahulu (#215).
     *  Ikut fileOpsLock (issue #2564): pelepasan parkiran + pensiun
     *  entri pendahulu wajib atomik terhadap rename/move/
     *  clearCompleted pendahulu -- tanpa itu operasi berkas yang
     *  snapshot-nya diambil sebelum commit bisa lolos cek
     *  isParkedPredecessor sesudah parkiran lepas lalu memindahkan
     *  berkas penerus di path bersama. Urutan kunci
     *  fileOpsLock -> pendingReplacements, sama dengan remove(). */
    private fun commitReplacement(successorId: String) =
        synchronized(fileOpsLock) { commitReplacementLocked(successorId) }

    private fun commitReplacementLocked(successorId: String) {
        // Monitor yang sama dengan keputusan parkiran di remove()
        // (issue #1377): ditahan dari pengambilan parkiran sampai
        // pendahulu terhapus dari daftar, agar remove() tak bisa menyela
        // di tengah dan salah vonis "parkiran tak ada" lalu menghapus
        // berkas penerus di path bersama.
        synchronized(pendingReplacements) {
            val pending = pendingReplacements.remove(successorId) ?: return
            // Tandai SEBELUM cadangan dibuang (issue #2661): sejak
            // titik ini remove penerus wajib ditolak sampai
            // finalisasi tuntas. Di bawah fileOpsLock yang sama
            // dengan remove(), jadi tak ada jendela di antaranya.
            committedReplacements.add(successorId)
            val predecessor = pending.predecessor
            pending.backup?.let { b -> runCatching { b.delete() } }
            pending.stale?.let { s -> runCatching { s.delete() } }
            // Baris MediaStore pendahulu menunjuk path lama yang kini ditempati
            // penerus; hapus HANYA baris URI-nya (filePath dikosongkan agar
            // berkas penerus tidak ikut terhapus).
            if (!predecessor.contentUri.isNullOrEmpty()) {
                deletePublished(
                    FileSaver.PublishResult(
                        contentUri = predecessor.contentUri,
                        filePath = null,
                        fileName = predecessor.fileName
                    )
                )
            }
            updateTransformed { daftar -> daftar.filterNot { it.id == predecessor.id } }
        }
    }

    /** Verifikasi penerus gagal: pulihkan berkas pendahulu (#215). */
    /**
     * Rollback parkiran dari jalur pembatalan sebuah attempt (issue #911):
     * hanya bila belum ada attempt yang LEBIH BARU terdaftar untuk id ini.
     * Attempt baru memiliki parkirannya sendiri di bawah kunci yang sama;
     * rollback buta dari unwind job lama bisa mengonsumsi entri attempt
     * baru (kasus terburuk tanpa checksum: commit attempt baru jadi
     * no-op sementara penerus ditandai COMPLETED berisi byte pendahulu).
     * Parkiran basi milik attempt lama yang dilewati di sini ditangani
     * attempt baru secara koheren lewat cabang aside di publishItem.
     */
    private fun rollbackReplacementIfOwner(successorId: String, self: Job?) {
        val registered = synchronized(jobs) { jobs[successorId] }
        if (registered == null || registered === self) {
            rollbackReplacement(successorId)
        }
    }

    // Ikut fileOpsLock seperti commitReplacement (issue #2564):
    // pelepasan parkiran + pemulihan berkas pendahulu atomik
    // terhadap rename/move/clearCompleted pendahulu.
    private fun rollbackReplacement(successorId: String) =
        synchronized(fileOpsLock) { rollbackReplacementLocked(successorId) }

    private fun rollbackReplacementLocked(successorId: String) {
        // Pengambilan parkiran + pemulihan berkas diserialkan terhadap
        // remove()/commitReplacement lewat monitor yang sama (issue
        // #1619): tanpa ini remove(pendahulu) bisa menyela di antara
        // lepas-parkiran dan renameTo pemulihan, menilai "parkiran tak
        // ada" lalu menghapus berkas di path bersama yang baru
        // dipulihkan — sementara entri pendahulu tetap menunjuk berkas
        // hilang. Di dalam monitor, vonis remove() tak ambigu: parkiran
        // ada (rollback belum jalan) atau pemulihan sudah tuntas (hapus
        // pendahulu yang baru dipulihkan memang niat pengguna).
        synchronized(pendingReplacements) {
            val pending = pendingReplacements.remove(successorId) ?: return
            // Tanpa cadangan (pendahulu murni MediaStore, issue #2448):
            // pendahulu tak pernah disentuh selama publish/verifikasi,
            // jadi rollback selesai dengan melepas parkiran — baris
            // MediaStore + entri versi lama tetap utuh.
            val backupFile = pending.backup ?: return
            val target = pending.predecessor.filePath
                ?.takeIf { it.isNotEmpty() }?.let { File(it) } ?: return
            // Target yang masih ada di titik ini memuat byte penerus yang
            // GAGAL verifikasi — pemanggil sudah mencoba deletePublished,
            // tetapi kegagalannya ditelan diam-diam (#275). Singkirkan dulu
            // agar cadangan bisa dipulihkan; tanpa ini byte korup bertahan
            // menyamar sebagai versi lama yang bagus.
            // (issue #2250): target JANGAN dihapus tanpa memeriksa
            // isinya — jangkar yang sama dengan rekonsiliasi #1620:
            // selama jendela verifikasi checksum, pengguna/aplikasi
            // lain bisa menulis berkas baru yang sah ke path ini, dan
            // menghapusnya lalu memulihkan versi lama menghilangkan
            // berkas baru itu permanen. Jangkar tak terpenuhi (penerus
            // tak ditemukan, path milik item hidup lain, atau ukuran
            // tak sama dengan total tercatat) = JANGAN hapus, hanya
            // catat; cadangan tetap ada untuk rekonsiliasi start
            // berikutnya (#237). Bila hapus dilewati, alur di bawah
            // berlanjut apa adanya: pemulihan batal (target masih
            // ada) dan stale dipertahankan karena cadangan ada.
            if (target.exists()) {
                val successor = _items.value.find { it.id == successorId }
                val ownedByOther = _items.value.any {
                    it.id != pending.predecessor.id && it.id != successorId &&
                        it.filePath?.takeIf { p -> p.isNotEmpty() } == target.path
                }
                val restoreOk = successor != null && shouldRestorePredecessor(
                    target.exists(), target.length(), successor.totalBytes,
                    fileSaver.hasAdaptiveTemps(successor), ownedByOther
                )
                if (!restoreOk) {
                    App.logEvent(
                        "REPLACE ROLLBACK: skip delete ${target.name} — target " +
                            "looks like a newer file, keeping backup ${backupFile.name}"
                    )
                } else {
                    runCatching { target.delete() }
                }
            }
            val restored = if (!target.exists()) {
                // (issue #2111): pulihkan lewat renameRegularFile —
                // cadangan yang ditukar symlink tak boleh pindah sebagai
                // tautan ke path pendahulu; gagal-tertutup, cadangan
                // tetap ada untuk rekonsiliasi start berikutnya (#237).
                runCatching { fileSaver.renameRegularFile(backupFile, target) }
                    .getOrDefault(false)
            } else {
                false
            }
            // Berkas percobaan (.stale) hanya dibuang bila pemulihan tuntas
            // atau cadangan memang sudah hilang; bila cadangan masih ada
            // (pemulihan gagal), keduanya dipertahankan agar rekonsiliasi
            // start berikutnya (#237) masih bisa memulihkan versi lama.
            if (restored || !backupFile.exists()) {
                pending.stale?.let { s -> runCatching { s.delete() } }
            }
        }
    }

    private fun organizeIfEnabled(
        saver: FileSaver,
        result: FileSaver.PublishResult,
        fileName: String,
        bytes: Long = 0L
    ): FileSaver.PublishResult {
        if (!StoragePrefs.isAutoSortEnabled(context)) return result
        // Relokasi auto-sort bisa menyalin penuh lintas folder/volume
        // (issue #2860): catat byte-nya ke ember tujuan SEBELUM
        // relokasi berjalan, sejajar catatan publish. Vonis
        // diabaikan — yang berhenti tulis berikutnya.
        if (bytes > 0) {
            val parent = result.filePath
                ?.takeIf { it.startsWith("/") }
                ?.let { File(it).parent }
            aggregateSpaceGuard.noteWritten(
                parent?.let { aggregateVolumeKey(it) } ?: "internal",
                bytes
            ) { saver.freeBytesOrNull() }
        }
        val organized = saver.organizeByType(result, fileName)
        // Relokasi ke subfolder jenis terjadi SESUDAH invalidasi ZIP
        // terarah publishItem (#668): ZIP subfolder tujuan adalah
        // keturunan folder terbit, bukan leluhur, jadi tak ikut terbuang
        // dan menyajikan isi basi sampai TTL-nya habis. Invalidasi ulang
        // dengan path final menutup celah itu (issue #674).
        val newPath = organized.filePath
        if (newPath != null && newPath != result.filePath) {
            App.invalidateServerDownloadCaches(newPath)
        } else if (organized.moved) {
            // Perpindahan berbasis contentUri (MediaStore/SAF): tak ada path
            // berkas untuk invalidasi terarah, dan contentUri MediaStore
            // bahkan tak berubah saat RELATIVE_PATH pindah — penanda moved
            // dari organizeByType yang memicu invalidasi global di sini
            // (issue #677).
            App.invalidateServerDownloadCaches(null)
        }
        return organized
    }

    // Penerus monitor yang berakhir FAILED terminal: hidupkan lagi
    // monitor pendahulunya (issue #512). Byte versi lama utuh
    // (rollback penggantian), jadi pemantauan bisa mencoba lagi di
    // tick berikut — tanpa ini monitor mati diam-diam: pendahulu
    // monitor=false sejak penerus dibuat, dan penerus yang tidak
    // COMPLETED tidak dinilai filter monitor siapa pun lagi.
    private fun hidupkanLagiMonitorPendahulu(item: DownloadItem) {
        // replacesItemId non-null (bawaan ""): penjaga kosong harus
        // eksplisit — Elvis pada String non-null tak pernah terpicu,
        // jadi item biasa dulu tetap mengalir ke updateItem("") yang
        // no-op (issue #1129).
        if (item.replacesItemId.isEmpty()) return
        val predId = item.replacesItemId
        // Pengguna menyentuh flag pendahulu selama jendela penerus ini
        // (issue #521): keputusan terakhirnya menang — jangan hidupkan
        // paksa. Tanda dikonsumsi agar jendela penerus berikutnya
        // dinilai segar.
        if (monitorSentuhanPengguna.remove(predId)) return
        updateItem(predId) { p ->
            if (p.state == DownloadState.COMPLETED && !p.monitor) {
                p.copy(monitor = true)
            } else {
                p
            }
        }
    }

    /** Hapus temp adaptif bila item SESUDAH update status mendarat di
     *  status yang membuat temp itu tak terpakai lagi (FAILED terminal
     *  — diagnosis bug-99 B2): temp dipertahankan antar-attempt sebagai
     *  bahan resume (#1434), tetapi attempt terakhir yang habis tak
     *  akan melanjutkannya; retry manual mengekstrak URL segar dan
     *  mengunduh ulang. Item yang sudah hilang dari daftar (null) atau
     *  berstatus lain tidak disentuh. Partial segmen/.part TIDAK ikut:
     *  keputusan bersih-bersih ini khusus temp adaptif. */
    private fun cleanAdaptiveTempsIfDisposable(finished: DownloadItem?) {
        if (finished != null && adaptiveTempsDisposable(finished.state)) {
            runCatching { fileSaver.deleteAdaptiveTemps(finished) }
        }
    }

    private fun handleFailure(id: String, message: String?) {
        // Penanda commit penggantian baru dicabut SESUDAH seluruh
        // pemrosesan gagal selesai (issue #2731): mencabutnya di
        // awal membuka lagi jendela cancel/remove yang ditutup
        // #2661/#2664 selama item masih DOWNLOADING dan berkas
        // terbit penerus masih satu-satunya salinan. finally
        // menjamin pencabutan di semua cabang (FAILED/PENDING/
        // PAUSED/mirror/item hilang) sesudah transisi statusnya
        // tertulis, sejajar completePublished.
        try {
            handleFailureInner(id, message)
        } finally {
            committedReplacements.remove(id)
        }
    }

    private fun handleFailureInner(id: String, message: String?) {
        // Jaring pengaman parkiran penggantian (issue #896) berjalan
        // SEBELUM penilaian item (issue #908): rollback tak bergantung
        // pada item, dan item yang sudah terhapus dari daftar (dihapus
        // pengguna selama verifikasi berjalan) tak boleh membuat
        // rollback terlewat — parkiran yatim bersifat permanen.
        // Jalur yang dirancang selalu commit/rollback sebelum melempar;
        // ini menangkap lemparan tak-terancang di jendela
        // publish->commit. No-op murah bila tak ada parkiran.
        rollbackReplacement(id)
        val item = _items.value.find { it.id == id } ?: return
        speedTracker.reset(id)
        // Buang sampel speed/ETA + penyangga segmen agar retry tidak memakai
        // angka basi sesaat (≤1 dtk) dari attempt yang gagal.
        lastSpeedSample.remove(id)
        clearSegProgress(id)
        val maxRetries = StoragePrefs.maxRetries(context)
        val attempts = (retryAttempts[id] ?: 0) + 1
        val rangeRejected = isRangeRejectError(message)
        val slowRejected = isSlowError(message)
        rememberFailedUrl(item.id, item.url)
        // YouTube CDN (googlevideo.com) menolak URL yang butuh n-signature dengan
        // HTTP 403 permanen — retry tidak akan pernah berhasil, jadi gagalkan
        // segera dengan pesan yang jelas (mirror/URL lain juga sia-sia).
        // Klasifikasi berbasis host (issue #843): substring atas URL
        // utuh menggagalkan permanen URL asing yang query-nya memuat
        // string itu padahal 403-nya bisa sesaat.
        val itemHost = urlHostOf(item.url)
        val ytSignatureBlocked = message?.contains("HTTP 403") == true &&
            (itemHost == "googlevideo.com" || itemHost.endsWith(".googlevideo.com") ||
                SocialMediaExtractor.isYouTubeUrl(item.url))
        // Pesan error mentah bisa memuat URL bertanda tangan / path
        // absolut (issue #1658): sensor SEBELUM disimpan ke kolom error
        // maupun ditulis ke log. Klasifikasi di atas sudah selesai
        // memakai pesan mentah; redaksi tak mengubah frasa
        // klasifikasinya ("HTTP 403", "HTTP 416", ...). Pesan juga
        // dipangkas ke plafon codec (issue #1675): header server
        // malformed bisa sepanjang puluhan KB dan dulu tersimpan utuh
        // di prefs + tampil di UI/log.
        val safeMessage = cappedErrorMessage(message)
        if (ytSignatureBlocked) {
            retryAttempts.remove(id)
            App.logEvent(
                "DOWNLOAD FAILED: ${item.fileName} — YouTube blocked this URL (n-signature). " +
                "Try again later or use another downloader."
            )
            val finished = updateItem(id) {
                // Penjaga status segar (issue #1769): pause/cancel yang
                // menang balapan tak boleh ditimpa FAILED di sini.
                if (isFailureOverwritableState(it.state)) {
                    it.copy(
                        state = DownloadState.FAILED,
                        error = safeMessage,
                        autoResume = false,
                        speedBps = 0,
                        etaSeconds = 0
                    )
                } else {
                    it
                }
            }
            flushSave()
            cleanAdaptiveTempsIfDisposable(finished)
            // Monitor pendahulu hanya hidup lagi bila penerus benar-
            // benar FAILED terminal (issue #2453): pause/cancel yang
            // memenangkan balapan membuat item tetap PAUSED/CANCELLED
            // dan penerusnya masih ada — menghidupkan monitor di sini
            // memicu siklus probe duplikat.
            if (shouldRevivePredecessorMonitor(finished?.state)) {
                hidupkanLagiMonitorPendahulu(item)
            }
            // Item terhapus di tengah pemrosesan gagal -> jangan kirim
            // notifikasi untuk unduhan yang sudah tidak ada (issue #392).
            // finished.state wajib FAILED (issue #1769): item yang
            // dimenangkan jeda/batal pengguna bukan kegagalan.
            if (finished != null && finished.state == DownloadState.FAILED) {
                NotificationHelper.notifyItemFinished(context, finished)
            }
            return
        }
        // Fitur mirror: gagal dari URL aktif -> pindah ke URL cadangan berikutnya.
        // Auto-mirror GitHub ke proxy pihak ketiga DIHAPUS (issue #1602,
        // keputusan pemilik): engine tidak lagi membuat mirror otomatis ke
        // ghfast.top/gh-proxy.com/ghproxy.net dan tidak lagi menimpa
        // item.url dengan URL proxy. Hanya mirror MANUAL (host yang
        // dipilih pengguna sendiri di item.mirrors) yang boleh dipakai.
        val allMirrors = failoverMirrors(item.mirrors) { isFailedUrl(item.id, it) }
        // Error Range pasti gagal lagi di URL yang sama, dan mirror yang pernah
        // gagal tidak perlu dicoba ulang: langsung coba cadangan berikutnya.
        // Kegagalan HTTP per-URL (issue #544) ikut memicu: skenario utama
        // mirror adalah link mati di host asal, yang dulu tak pernah sampai
        // ke cabang ini karena pesan "HTTP <kode>" tak cocok klasifikasi mana pun.
        // Outage lokal tidak boleh membakar rantai mirror (issue #952):
        // error connect saat jaringan PERANGKAT sendiri mati bukan
        // kesalahan host mana pun — switch akan menghapus partial dan
        // menghabiskan mirror satu per satu. Lewati cabang ini dan
        // biarkan retry biasa (partial utuh) yang bekerja; NetworkCallback
        // melanjutkan unduhan saat koneksi pulih.
        // Klasifikasi lambat/macet ikut ditahan (issue #959): pesan
        // stall dari watchdog tak memuat substring connect mana pun,
        // tetapi pada jaringan menetes ia bisa tiba saat bendera
        // konektivitas sudah turun — menahannya di sini tak mengubah
        // perilaku apa pun saat jaringan perangkat naik.
        val outageLocal = (isConnectError(message) || slowRejected) && !App.networkUp
        // Pindah mirror ikut memakai anggaran retry yang sama (issue
        // #1612): tanpa gerbang ini, rantai mirror tak berbatas anggaran
        // — maxRetries=0 pun tetap mencoba semua mirror, dan tiap switch
        // dihitung di luar budget. Syaratnya sama dengan cabang retry di
        // bawah (attempts <= maxRetries).
        if (allMirrors.isNotEmpty() && !outageLocal && maxRetries > 0 && attempts <= maxRetries &&
            (rangeRejected || slowRejected || isConnectError(message) ||
                isHttpMirrorFailoverError(message))
        ) {
            val next = allMirrors.first()
            // URL mirror dicatat TEREDAKSI (issue #1611): URL bertanda
            // tangan (mis. release-asset GitHub) membawa token di query —
            // mencetak $next mentah membocorkannya ke log server yang
            // bisa diekspor ke TXT. Host + path jinak tetap tampil.
            App.logEvent("DOWNLOAD FAILED: ${item.fileName} — ${safeMessage ?: "?"} (switching to mirror: ${ServerSecurity.redactUrlForLog(next)})")
            // Ketidakpercayaan pada byte host asal ditegakkan SEKARANG
            // (issue #572): dulu ia digantungkan ke probe mirror lewat
            // aturan provenans shouldInvalidateResume, tetapi gerbang
            // fungsi itu pulang false lebih dulu bila mirror tidak
            // mengirim ETag — byte lama lalu terpakai buta terhadap
            // resource mirror. Buang state parsial di tempat, persis
            // efek invalidateChangedResume.
            // Penjaga status segar (issue #1823, pola #1769): penghapusan
            // ini destruktif dan tak bisa dibatalkan, jadi hanya berjalan
            // bila status SEGAR item masih bisa ditimpa kegagalan. Bila
            // pause/cancel sudah menang balapan, transform pindah-mirror
            // di bawah pun batal — menghapus part di sini akan membuang
            // byte unduhan yang itemnya ternyata bertahan terjedakan.
            // Cek status + hapus partial + pindah mirror atomik di
            // monitor engine yang sama dengan updateItem pause/cancel
            // (issue #2505): pause yang menyela di antara cek dan
            // penghapusan dulu membuat partial terhapus sedangkan
            // pindah mirror ditolak penjaga status — item PAUSED
            // ber-URL lama dengan progres nol.
            // Token jeda mirror didaftarkan DI DALAM monitor yang
            // sama dengan transisinya (issue #2802, pola token retry
            // #2735): registrasi di luar monitor membuat resume
            // manual yang menyela membersihkan token yang belum ada
            // lalu token yatim menahan startQueued, atau pause
            // meninggalkan token atas item PAUSED.
            val mirrorToken = synchronized(this) {
                val freshForMirror = _items.value.find { it.id == id }
                if (freshForMirror == null ||
                    !isFailureOverwritableState(freshForMirror.state)
                ) {
                    null
                } else {
                    fileSaver.deletePartialFiles(item)
                    clearSegProgress(id)
                    // Simpan hitungan attempt ke peta persisten SEBELUM pindah
                    // (issue #1760): cabang ini sebelumnya hanya menulis tampilan
                    // retryCount ke item, sehingga attempt berikutnya membaca
                    // nilai basi dari retryAttempts dan tiap switch mirror
                    // terhitung attempt 1 lagi — total attempt bisa 7 untuk
                    // maxRetries=3 + 3 mirror, melanggar anggaran bersama #1612.
                    // Sejajar penulisan di cabang retry di bawah.
                    retryAttempts[id] = attempts
                    // Penjaga status segar (issue #1769): pause/cancel yang menang
                    // balapan tak boleh ditimpa PENDING mirror — token peluncuran
                    // di bawah memeriksa PENDING segar sebelum attemptStart.
                    val switched = updateItem(id) {
                        if (isFailureOverwritableState(it.state)) {
                            it.copy(
                                url = next,
                                mirrors = allMirrors.drop(1),
                                state = DownloadState.PENDING,
                                error = null,
                                autoResume = true,
                                bytesDownloaded = 0,
                                totalBytes = 0,
                                segments = emptyList(),
                                // Counter retry TIDAK di-reset saat pindah mirror
                                // (issue #1612): budget maxRetries pengguna adalah
                                // SATU anggaran untuk origin + semua mirror — reset
                                // tiap switch memberi tiap mirror jatah penuh lagi
                                // (origin + 3 mirror ≈ 12 attempt + backoff sampai
                                // 5 menit tiap attempt). Counter jalan terus DAN
                                // switch digerbangi attempts <= maxRetries (sama
                                // dengan cabang retry), jadi total attempt tetap
                                // 1 + maxRetries apa pun jumlah mirrornya. Tampilan
                                // ikut jujur (bagian dari #1623): retryCount memakai
                                // hitungan attempt yang sama.
                                retryCount = attempts,
                                // Host baru = riwayat jeda baru (issue #1613): siklus
                                // jeda-jaringan milik host asal tak berlaku di mirror.
                                networkPauseCycles = 0,
                                networkPauseBytes = 0,
                                speedBps = 0,
                                etaSeconds = 0,
                                // Etag host asal tak berlaku di host baru (issue
                                // #552): kosongkan; byte parsial host asal sudah
                                // dibuang di atas (issue #572) sehingga resume di
                                // mirror selalu mulai segar.
                                etag = ""
                            )
                        } else {
                            it
                        }
                    }
                    // Token hanya bila transisi PENDING mirror
                    // benar-benar mendarat (pola #2735).
                    if (switched?.state != DownloadState.PENDING ||
                        switched.url != next
                    ) {
                        null
                    } else {
                        retryTokenSeq.incrementAndGet().also { token ->
                            pendingRetryTokens[id] = token
                        }
                    }
                }
            }
            // Pause/cancel menang: tak ada token/retry yang
            // didaftarkan untuk pindah mirror yang batal.
            if (mirrorToken == null) return
            // Jeda 1,5 dtk WAJIB didaftarkan sebagai token retry (issue
            // #1372): cabang ini berjalan di dalam job attempt yang gagal,
            // dan begitu handleFailure kembali, invokeOnCompletion langsung
            // memanggil startQueued — tanpa token, item PENDING ini mulai
            // seketika dan launch tertunda menjadi no-op. Pola generasi
            // sama dengan retry biasa (#865): token hanya dicabut oleh
            // jadwal yang mendaftarkannya.
            scope.launch {
                delay(1_500)
                if (pendingRetryTokens.remove(id, mirrorToken) &&
                    _items.value.find { it.id == id }?.state == DownloadState.PENDING
                ) {
                    attemptStart(id)
                }
            }
            return
        }
        if (rangeRejected) {
            // Server/proxy menolak resume (HTTP 403/501/416): mengulang URL yang
            // sama hanya membuang waktu, jadi tandai gagal tanpa percobaan ulang.
            retryAttempts.remove(id)
            App.logEvent("DOWNLOAD FAILED: ${item.fileName} — ${safeMessage ?: "?"} (server refused resume; try another URL/mirror)")
            val finishedRange = updateItem(id) {
                // Penjaga status segar (issue #1769) seperti cabang lain.
                if (isFailureOverwritableState(it.state)) {
                    it.copy(
                        state = DownloadState.FAILED,
                        error = safeMessage,
                        autoResume = false,
                        speedBps = 0,
                        etaSeconds = 0
                    )
                } else {
                    it
                }
            }
            flushSave()
            cleanAdaptiveTempsIfDisposable(finishedRange)
            // Cabang terminal ketiga (issue #518): pemulihan monitor
            // #512 dulu hanya terpasang di dua cabang terminal lain —
            // penerus yang gagal di sini (mis. resume ditolak 416 oleh
            // server yang isinya berubah) membunuh monitor diam-diam
            // dengan cara yang sama. Penjaga FAILED terminal yang sama
            // seperti cabang lain (issue #2453).
            if (shouldRevivePredecessorMonitor(finishedRange?.state)) {
                hidupkanLagiMonitorPendahulu(item)
            }
            if (finishedRange != null && finishedRange.state == DownloadState.FAILED) {
                NotificationHelper.notifyItemFinished(context, finishedRange)
            }
            return
        }
        if (maxRetries > 0 && attempts <= maxRetries && item.autoResume) {
            val baseBackoff = (RETRY_DELAY_1_MS shl (attempts - 1))
                .coerceAtMost(RETRY_DELAY_MAX_MS)
            // Jitter 0-25% agar beberapa item tidak retry serentak (thundering herd).
            val backoff = baseBackoff + Random.nextLong(0, (baseBackoff / 4) + 1)
            val retryInfo = "Failed (attempt $attempts/$maxRetries) — retrying in ${Formats.eta(backoff / 1000)}"
            App.logEvent("DOWNLOAD FAILED: ${item.fileName} — ${safeMessage ?: "?"} ($retryInfo)")
            // Satu updateItem gabungan (issue #1464): dulu retryCount dan
            // state/error ditulis lewat dua updateItem berurutan — dua
            // salinan daftar + dua emisi StateFlow + dua peluncuran ulang
            // debounce simpan untuk satu transisi yang sama.
            // Token penahan hanya didaftarkan bila transisi PENDING
            // benar-benar mendarat (issue #2735): transform yang
            // kalah balapan (PAUSED/CANCELLED/hilang) dulu tetap
            // meninggalkan token yatim yang menahan startQueued
            // sampai backoff habis. Registrasi atomik terhadap
            // pembersihan token resume di monitor yang sama.
            val retryToken = synchronized(this) {
                val retried = updateItem(id) {
                    // Penjaga status segar (issue #1769): tanpa ini, retry
                    // menimpa PAUSED pengguna menjadi PENDING dan jadwal di
                    // bawah menghidupkan lagi unduhan yang baru dijeda.
                    if (isFailureOverwritableState(it.state)) {
                        it.copy(retryCount = attempts, state = DownloadState.PENDING, error = retryInfo)
                    } else {
                        it
                    }
                }
                if (retried?.state != DownloadState.PENDING ||
                    retried.retryCount != attempts
                ) {
                    null
                } else {
                    retryAttempts[id] = attempts
                    retryTokenSeq.incrementAndGet().also { token ->
                        pendingRetryTokens[id] = token
                    }
                }
            }
            if (retryToken != null) scope.launch {
                delay(backoff)
                // remove(id, token) atomik: hanya bertindak bila jadwal
                // ini masih yang terdaftar (issue #865).
                if (pendingRetryTokens.remove(id, retryToken) &&
                    _items.value.find { it.id == id }?.state == DownloadState.PENDING
                ) {
                    updateItem(id) { it.copy(error = null) }
                    attemptStart(id)
                }
            }
        } else if (item.autoResume && (isNetworkError(message) || isTailIncompleteError(message))) {
            // Gagal karena jaringan/ekor terpotong (Size mismatch, segmen
            // incomplete): partial tetap valid, jadi jangan FAILED — biarkan
            // PAUSED agar otomatis lanjut saat koneksi pulih. TAPI dengan
            // batas total (issue #1613): tiap siklus PAUSED→resume otomatis
            // membersihkan counter retry, jadi tanpa penghitung siklus host
            // yang mati permanen tak pernah FAILED — unduhan zombie yang
            // retry tanpa henti tiap jaringan berkedip.
            val cycles = nextNetworkPauseCycles(
                item.bytesDownloaded, item.networkPauseBytes, item.networkPauseCycles
            )
            if (cycles > MAX_NETWORK_PAUSE_CYCLES) {
                // Host mati permanen / ekor selalu terpotong di titik yang
                // sama: N siklus tanpa progres → FAILED terminal (pola
                // cleanup sama dengan cabang else di bawah), autoResume
                // mati supaya NetworkCallback/startup tak menghidupkannya
                // lagi. Pengguna tetap bisa Retry Failed manual.
                retryAttempts.remove(id)
                App.logEvent("DOWNLOAD FAILED: ${item.fileName} — ${safeMessage ?: "?"} (network failed $cycles cycles without progress)")
                val finishedNoProgress = updateItem(id) {
                    // Penjaga status segar (issue #1769) seperti cabang lain.
                    if (isFailureOverwritableState(it.state)) {
                        it.copy(
                            state = DownloadState.FAILED,
                            error = safeMessage,
                            autoResume = false,
                            speedBps = 0,
                            etaSeconds = 0
                        )
                    } else {
                        it
                    }
                }
                flushSave()
                cleanAdaptiveTempsIfDisposable(finishedNoProgress)
                // Monitor pendahulu hanya hidup lagi bila penerus benar-
                // benar FAILED terminal (issue #2453): pause/cancel yang
                // memenangkan balapan membuat item tetap PAUSED/CANCELLED
                // dan penerusnya masih ada — menghidupkan monitor di sini
                // memicu siklus probe duplikat.
                if (shouldRevivePredecessorMonitor(finishedNoProgress?.state)) {
                    hidupkanLagiMonitorPendahulu(item)
                }
                if (finishedNoProgress != null && finishedNoProgress.state == DownloadState.FAILED) {
                    NotificationHelper.notifyItemFinished(context, finishedNoProgress)
                }
            } else {
                retryAttempts.remove(id)
                App.logEvent("DOWNLOAD PAUSED (network): ${item.fileName} — ${safeMessage ?: "?"} (cycle $cycles/$MAX_NETWORK_PAUSE_CYCLES)")
                updateItem(id) {
                    // Penjaga status segar (issue #1769): jeda-jaringan
                    // tak boleh menulis ulang PAUSED pengguna dengan
                    // autoResume=true (itu akan menghidupkannya lagi
                    // saat jaringan pulih walau dijeda eksplisit).
                    if (isFailureOverwritableState(it.state)) {
                        it.copy(
                            state = DownloadState.PAUSED,
                            error = safeMessage,
                            autoResume = true,
                            networkPauseCycles = cycles,
                            networkPauseBytes = item.bytesDownloaded,
                            // Tampilan ikut direset bersama counter (issue
                            // #1623): tanpa ini daftar menunjukkan "attempt
                            // 2/2" padahal siklus baru mulai dari attempt 1.
                            // Cabang FAILED terminal di atas sengaja TIDAK
                            // mereset — hitungan terakhir di sana adalah
                            // riwayat, bukan awal siklus baru.
                            retryCount = 0,
                            speedBps = 0,
                            etaSeconds = 0
                        )
                    } else {
                        it
                    }
                }
                flushSave()
            }
        } else {
            retryAttempts.remove(id)
            App.logEvent("DOWNLOAD FAILED: ${item.fileName} — ${safeMessage ?: "?"}")
            val finishedElse = updateItem(id) {
                // Penjaga status segar (issue #1769) seperti cabang lain.
                if (isFailureOverwritableState(it.state)) {
                    it.copy(
                        state = DownloadState.FAILED,
                        error = safeMessage,
                        autoResume = false,
                        speedBps = 0,
                        etaSeconds = 0
                    )
                } else {
                    it
                }
            }
            flushSave()
            cleanAdaptiveTempsIfDisposable(finishedElse)
            // Monitor pendahulu hanya hidup lagi bila penerus benar-
            // benar FAILED terminal (issue #2453): pause/cancel yang
            // memenangkan balapan membuat item tetap PAUSED/CANCELLED
            // dan penerusnya masih ada — menghidupkan monitor di sini
            // memicu siklus probe duplikat.
            if (shouldRevivePredecessorMonitor(finishedElse?.state)) {
                hidupkanLagiMonitorPendahulu(item)
            }
            if (finishedElse != null && finishedElse.state == DownloadState.FAILED) {
                NotificationHelper.notifyItemFinished(context, finishedElse)
            }
        }
    }

    private fun isSlowError(message: String?): Boolean {
        if (message.isNullOrEmpty()) return false
        return message.contains("speed too low", ignoreCase = true) ||
            message.contains("connection stalled", ignoreCase = true) ||
            // Varian zero-read tulisan tangan di jalur adaptive
            // (issue #971): "adaptive file stalled (zero reads)" tidak
            // memuat frasa di atas, jadi klasifikasinya timpang antarjalur.
            message.contains("stalled (zero reads)", ignoreCase = true)
    }

    private fun isNetworkError(message: String?): Boolean {
        if (message.isNullOrBlank()) return false
        // Veto refused (issue #988): pesan refused sungguhan di
        // Android berbentuk komposit ("failed to connect to ...
        // ECONNREFUSED (Connection refused)") yang MEMUAT frasa
        // positif "failed to connect" — tanpa veto yang didahulukan
        // ini, niat #976 (refused = FAILED terminal) kalah oleh
        // pencocokan substring dan item berakhir PAUSED abadi.
        if (message.contains("connection refused", ignoreCase = true)) return false
        return message.contains("unknownhost", ignoreCase = true) ||
            message.contains("timeout", ignoreCase = true) ||
            message.contains("failed to connect", ignoreCase = true) ||
            message.contains("connect exception", ignoreCase = true) ||
            message.contains("network", ignoreCase = true) ||
            message.contains("socket", ignoreCase = true) ||
            // Badan terpotong di tengah jalan (EOF prematur) adalah gangguan
            // jaringan transien: pesan "truncated" dari unduhan berkas
            // wajib lolos klasifikasi ini agar retry benar-benar
            // berjalan (issue #167).
            message.contains("truncated", ignoreCase = true) ||
            // Stall/lambat dan frasa connect yang TRANSIEN LOKAL
            // (issue #969, disaring issue #976): klasifikasi ini
            // menentukan PAUSED-vs-FAILED terminal dan retry level
            // segmen — kegagalan jaringan menetes (watchdog stall)
            // dan DNS ("Unable to resolve host") sebelumnya lolos
            // dari keduanya dan berakhir FAILED permanen. Delegasi
            // utuh ke isConnectError TIDAK dipakai: ia ikut memuat
            // "connection refused", penolakan definitif sisi server
            // yang harus tetap FAILED terminal, bukan PAUSED abadi
            // yang bangkit lagi tiap jaringan berkedip.
            isSlowError(message) ||
            message.contains("unable to resolve host", ignoreCase = true) ||
            message.contains("network is unreachable", ignoreCase = true) ||
            // Frasa transien yang lolos dari semua pola di atas
            // (issue #987): "connect timed out" tak memuat "timeout"
            // ("timed" != "timeout") dan ikut tersapu penyaringan
            // #976; "connection reset" (putus di tengah aliran) dan
            // "broken pipe" (sisi tulisnya) tak memuat satu pun
            // substring klasifier — ketiganya kegagalan jaringan
            // sesaat yang harus berakhir PAUSED, bukan FAILED.
            message.contains("connect timed out", ignoreCase = true) ||
            message.contains("connection reset", ignoreCase = true) ||
            message.contains("broken pipe", ignoreCase = true) ||
            // Pola umum saudara frasa di atas (issue #1002): "timed
            // out" telanjang mencakup Read/Connection timed out dan
            // pesan sintetis repo ("Playlist fetch timed out") yang
            // tak memuat "timeout"; "connection abort" adalah pesan
            // baku ECONNABORTED, pasangan reset dari sisi penerima.
            message.contains("timed out", ignoreCase = true) ||
            message.contains("connection abort", ignoreCase = true) ||
            // Galat DNS sintetis #2170 (issue #2201): "DNS failed for
            // host" / "DNS returned no address" adalah gangguan
            // transien seperti UnknownHostException lama — PAUSED +
            // auto-resume, bukan FAILED terminal. SENGAJA hanya di
            // sini, bukan isConnectError: isConnectError menggerakkan
            // pindah-mirror + outageLocal, dan DNS mati tak boleh
            // membakar rantai mirror (issue #952).
            isDnsFailureMessage(message)
    }

    private suspend fun runDownload(item: DownloadItem, skipSocial: Boolean = false) {
        // Social media: ekstrak direct URL menggunakan API publik
        // (tikwm.com untuk TikTok, embed page JSON untuk Instagram, vxtwitter untuk Twitter)
        // skipSocial=true dipakai saat URL sudah hasil ekstraksi (mis. URL CDN
        // hasil ekstraksi media sosial) — jangan di-extract ulang karena bisa salah deteksi.
        if (!skipSocial && SocialMediaExtractor.isSocialMediaUrl(item.url)) {
            val host = runCatching { java.net.URL(item.url).host }.getOrDefault("?")
            App.logEvent("SOCIAL: extracting direct URL from $host ...")
            val result = SocialMediaExtractor.extract(item.url, item.headers)
            if (result != null && result.directUrl != item.url) {
                // URL direct bertanda tangan TIDAK dicatat (issue #951):
                // log server bisa diekspor ke TXT publik dan kebijakan
                // repo menyamakan URL bertanda tangan dengan rahasia di
                // log (LOG_SECRET_RE). Host hasil ekstraksi cukup.
                val directHost = runCatching { java.net.URL(result.directUrl).host }.getOrDefault("?")
                App.logEvent("SOCIAL: extracted direct URL from $host → $directHost")
                App.logEvent("SOCIAL: fileName=${result.fileName}, cookies=${result.cookies.length} chars")
                // Simpan URL sosial media original untuk semua hasil ekstraksi:
                // URL CDN langsung bertanda-tangan (mis.
                // xvideos-cdn) bisa kedaluwarsa di tengah unduhan — retry butuh
                // re-extract URL segar dari halaman asli agar progres puluhan
                // MB tidak dibuang (lihat refreshExpiredCdnUrl).
                originalSocialUrls[item.id] = item.url
                // Jalur berkas langsung / pasangan adaptif dari hasil ekstraksi.
                val newName = sanitizeFileName(result.fileName ?: item.fileName)
                // Gabung cookies dari extraction ke headers untuk CDN download
                // (#238: cookie user tidak ditimpa cookie ekstraksi).
                // Plafon (issue #2234): mergeCookiesIntoHeaders membuang
                // cookie ekstraksi bila hasil gabungan melewati plafon
                // header admission 8192 char — header raksasa tak pernah
                // tersimpan lewat updateItem di bawah ini.
                val mergedHeaders = SocialMediaExtractor.mergeCookiesIntoHeaders(
                    item.headers, result.cookies
                )
                // Nama hasil ekstraksi diklaim unik atomik (issue
                // #2280): menimpakannya mentah ke fileName membuat
                // dua item hasil ekstraksi bernama sama berbagi satu
                // .part (byte tercampur) — jalur adaptif memakai
                // nama ini langsung tanpa klaim runSingle.
                val effectiveName = if (!item.nameIsCustom) {
                    claimUniqueFileName(item.id, newName)
                } else {
                    item.fileName
                }
                updateItem(item.id) { it.copy(
                    url = result.directUrl,
                    fileName = effectiveName,
                    headers = mergedHeaders
                ) }
                val resultItem = item.copy(url = result.directUrl, fileName = effectiveName, headers = mergedHeaders)
                if (result.audioUrl.isNotEmpty()) {
                    App.logEvent("SOCIAL: adaptive pair → merging video+audio into MP4")
                    downloadAdaptiveMuxed(resultItem, result.videoUrl, result.audioUrl, effectiveName)
                    return
                }
                return runDownload(resultItem, skipSocial = true)
            }
            // Ekstraksi gagal — post mungkin private/deleted atau platform memblokir.
            // HentaiHaven memakai challenge Cloudflare: arahkan ke browser
            // ekstraksi dalam aplikasi (tombol di dialog tambah URL).
            throw IOException(
                if (SocialMediaExtractor.isHentaiHavenUrl(item.url)) {
                    "Cannot download from $host (Cloudflare protection). " +
                    "Use 'Open in app browser' in the add-download dialog to extract the video first."
                } else {
                    "Cannot download from $host. " +
                    "This post may be private, deleted, or temporarily unavailable. " +
                    "Try opening the post in your browser first."
                }
            )
        }
        val saver = fileSaver
        // Volume partial item ini (fitur .part folder tujuan): byte
        // mendarat di folder tujuan, bukan selalu volume internal.
        val freeNow = saver.partialFreeBytes(item)
        if (freeNow < MIN_FREE_BYTES) {
            throw IOException(
                "Storage almost full (free ${Formats.bytes(freeNow)})"
            )
        }
        coroutineContext.ensureActive()
        val globalLimit = StoragePrefs.speedLimitKbps(context)
        val limit = if (item.speedLimitKbps > 0) item.speedLimitKbps else globalLimit
        // Limit global dipakai bersama antar item (total throughput global),
        // limit per-item tetap dihitung per item.
        val throttle = if (item.speedLimitKbps > 0) {
            SpeedThrottle(limit, null)
        } else {
            SpeedThrottle(limit, globalRateLimiter())
        }
        // Daftarkan throttle attempt ini (issue #747); dicabut
        // berpasangan-nilai saat job attempt ini selesai.
        activeThrottles[item.id] = throttle
        coroutineContext[Job]?.invokeOnCompletion { activeThrottles.remove(item.id, throttle) }

        // Hasil HEAD blok segmen disimpan untuk dipakai ulang jalur segar
        // (issue #1373): diisi hanya bila probe segmen menjawab 2xx.
        var segFreshHeaders: ServerHeaders? = null
        // URL efektif rantai redirect item.url pada attempt ini (issue
        // #1446): ditangkap koneksi pertama yang berhasil (probe), lalu
        // dipakai ulang koneksi berikutnya — rantai yang sama tidak
        // ditelusuri ulang oleh tiap segmen / koneksi tunggal.
        var capturedAttemptUrl: String? = null
        var segFreshTotal = -1L
        var segFreshRanges = false
        if (item.segments.isNotEmpty()) {
            // Verifikasi identitas resource dulu (issue #543): jalur
            // resume segmen dulu langsung menggabung segmen lokal
            // tanpa pernah bertanya ke server — bila berkas di URL
            // yang sama sudah diganti penerbit, segmen lama + baru
            // tercampur menjadi berkas korup berstatus COMPLETED.
            // Pembukaan probe dibungkus runCatching (issue #1505):
            // openAuthenticatedConnection ikut menyambung + membaca
            // responseCode saat redirect, jadi kegagalan MEMBUKA koneksi
            // (server menolak HEAD di tingkat koneksi, blip jaringan)
            // harus berarti "probe tak ok" — sama seperti kegagalan
            // membaca respons di try bawah — bukan menggagalkan seluruh
            // attempt. Pola yang sama seperti refreshExpiredCdnUrl.
            var segProbeEffectiveUrl: String? = null
            val segProbe = runCatching {
                openAuthenticatedConnection(
                    item.url, method = "HEAD",
                    username = item.username, password = item.password, headers = item.headers,
                    onEffectiveUrl = { segProbeEffectiveUrl = it }
                )
            }.getOrNull()
            var segHeaders: ServerHeaders? = null
            var segProbeOk = false
            if (segProbe != null) {
                try {
                    if (segProbe.responseCode in 200..299) {
                        capturedAttemptUrl = segProbeEffectiveUrl
                        val h = headersOf(segProbe)
                        segHeaders = h
                        segFreshHeaders = h
                        segFreshTotal = contentLength(segProbe)
                        segFreshRanges = segProbe.getHeaderField("Accept-Ranges")
                            .equals("bytes", ignoreCase = true)
                        invalidateChangedResume(_items.value.find { it.id == item.id } ?: item, h.etag)
                        invalidateChangedTotal(_items.value.find { it.id == item.id } ?: item, segFreshTotal)
                        val probedEtag = h.etag?.takeIf { it.isNotBlank() }
                        if (probedEtag != null) {
                            updateItem(item.id) { it.copy(etag = probedEtag) }
                        }
                        segProbeOk = true
                    }
                } catch (_: Exception) { // audit-ignore: file_scoped_catch_all, kotlin_empty_catch (HEAD tak didukung adalah hasil sah: lanjut resume apa adanya)
                    // HEAD tidak didukung; lanjut resume apa adanya.
                } finally {
                    releaseProbeConnection(segProbe, segProbeOk)
                }
            }
            val currentSeg = _items.value.find { it.id == item.id } ?: item
            if (currentSeg.segments.isNotEmpty()) {
                // segHeaders diteruskan agar etag hasil probe tidak
                // terhapus lagi oleh penulisan penyelesaian runSegmented.
                runSegmented(
                    currentSeg, saver, throttle, currentSeg.totalBytes, segHeaders,
                    capturedAttemptUrl
                )
                return
            }
            // Resource berubah dan segmen sudah dibatalkan oleh
            // invalidateChangedResume: jatuh ke jalur segar di bawah.
        }

        var useSegments = false
        var segmentedTotal = 0L
        var probeHeaders: ServerHeaders? = null
        var freshTotal = -1L
        var freshRanges = false
        if (segFreshHeaders != null) {
            // HEAD kedua dilewati (issue #1373): segmen dibatalkan oleh
            // invalidateChangedResume sesudah resource berubah, tetapi
            // hasil HEAD segmen di atas BARU saja dibaca pada attempt dan
            // URL yang sama (item.url tak berubah di antara kedua blok),
            // jadi etag/total/Accept-Ranges/checksum-nya identik dengan
            // yang akan dibaca ulang — membuka HEAD kedua hanya membuang
            // satu RTT + koneksi terautentikasi (dengan redirect penuh).
            probeHeaders = segFreshHeaders
            freshTotal = segFreshTotal
            freshRanges = segFreshRanges
        } else {
            // Pembukaan probe dibungkus runCatching (issue #1505),
            // sama seperti blok segmen di atas: kegagalan membuka
            // koneksi HEAD berarti "probe tak ok" (lanjut GET biasa),
            // bukan menggagalkan seluruh attempt.
            var probeEffectiveUrl: String? = null
            val probe = runCatching {
                openAuthenticatedConnection(
                    item.url, method = "HEAD",
                    username = item.username,
                    password = item.password,
                    headers = item.headers,
                    onEffectiveUrl = { probeEffectiveUrl = it }
                )
            }.getOrNull()
            var probeOk = false
            if (probe != null) {
                try {
                    val code = probe.responseCode
                    if (code in 200..299) {
                        capturedAttemptUrl = probeEffectiveUrl
                        probeHeaders = headersOf(probe)
                        freshTotal = contentLength(probe)
                        freshRanges = probe.getHeaderField("Accept-Ranges")
                            .equals("bytes", ignoreCase = true)
                        probeOk = true
                    }
                } catch (_: Exception) { // audit-ignore: file_scoped_catch_all, kotlin_empty_catch (HEAD tak didukung adalah hasil sah: lanjut dengan GET biasa)
                    // HEAD tidak didukung; lanjut dengan GET biasa
                } finally {
                    releaseProbeConnection(probe, probeOk)
                }
            }
        }
        val freshHeaders = probeHeaders
        if (freshHeaders != null) {
            // Invalidasi ditelan bila melempar (issue #1424, memulihkan
            // perilaku pra-#1373): #1373 memindahkan pemanggilan ini ke
            // luar try probe agar hasil probe bisa dipakai ulang, tetapi
            // pengecualian non-pembatalan dari badan invalidasi kini
            // menggagalkan attempt dan masuk retry, padahal dulu
            // tertelan dan unduhan segar berlanjut. CancellationException
            // tetap dilempar (pola #1132).
            try {
                invalidateChangedResume(_items.value.find { it.id == item.id } ?: item, freshHeaders.etag)
                invalidateChangedTotal(_items.value.find { it.id == item.id } ?: item, freshTotal)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) { // audit-ignore: file_scoped_catch_all, kotlin_empty_catch (invalidasi gagal tak boleh menggagalkan attempt)
                // Lanjut dengan jalur segar di bawah, seperti pra-#1373.
            }
            // Rekam ETag probe ke item SEKARANG (issue #543):
            // dulu etag hanya ditulis saat COMPLETED, jadi selama
            // unduhan pertama berjalan penjaga invalidateChangedResume
            // tidak pernah bersenjata (etag tersimpan selalu kosong)
            // dan resume pertama selalu lolos tanpa perbandingan.
            val probedEtag = freshHeaders.etag?.takeIf { it.isNotBlank() }
            if (probedEtag != null) {
                updateItem(item.id) { it.copy(etag = probedEtag) }
            }
            // Mirror (proxy GitHub) umumnya tidak mendukung Range, jadi
            // lewati multi-segmen untuk URL cadangan. Item POST juga
            // dilewati: segmen selalu GET dan tak pernah mengirim
            // postBody, jadi berkas hasilnya bukan respons POST —
            // POST tetap jalur tunggal yang menghormati method+body
            // (issue #1130).
            if (freshRanges && freshTotal >= SEGMENT_MIN_BYTES &&
                StoragePrefs.segmentCount(context) > 1 && item.mirrors.isEmpty() &&
                item.method != "POST"
            ) {
                useSegments = true
                segmentedTotal = freshTotal
            }
        }
        coroutineContext.ensureActive()

        if (useSegments) {
            // Item segar dari store (issue #563): invalidateChangedResume
            // pada probe di atas bisa sudah mengosongkan segmen + totalBytes;
            // snapshot item masih membawa tata segmen lama sehingga
            // runSegmented akan melewatkan cabang pembuatan segmen
            // (satu-satunya penulis totalBytes) dan verifySize jadi buta.
            val freshItem = _items.value.find { it.id == item.id } ?: item
            runSegmented(freshItem, saver, throttle, segmentedTotal, probeHeaders, capturedAttemptUrl)
            return
        }

        // Offset resume dihitung dulu (sekaligus truncate/selaraskan file
        // parsial): header Range harus sudah terpasang saat koneksi dibuka.
        val resumeFrom = prepareResumeOffset(item, saver)
        // Berkas sudah utuh menurut catatan (issue #650): membuka koneksi
        // dengan Range bytes=<total>- hanya memancing 416 yang divonis
        // FAILED terminal oleh penangan Range-reject, padahal yang tersisa
        // hanya verifikasi + terbitkan — lewati koneksi sepenuhnya, pola
        // yang sama dengan gerbang segmen utuh #630.
        if (isResumeAlreadyComplete(resumeFrom, item.totalBytes)) {
            App.logEvent(
                "DOWNLOAD ${item.fileName}: partial already complete " +
                    "(${Formats.bytes(resumeFrom)}) - finalizing without connection"
            )
            finishSingle(
                item, saver, saver.partialFile(item), item.fileName,
                resumeFrom, item.totalBytes, ""
            )
            return
        }
        val conn = openAttemptConnection(
            attemptConnectionUrl(item.url, item.url, capturedAttemptUrl),
            anchorUrl = item.url,
            method = if (item.method == "POST") "POST" else "GET",
            username = item.username,
            password = item.password,
            headers = item.headers,
            presetRange = resumeFrom.takeIf { it > 0 }
        ) { connection, _, hopMethod ->
            // Body hanya ditulis pada hop yang metodenya masih POST
            // (issue #504): hop hasil konversi 301/302/303 sudah GET.
            if (item.method == "POST" && hopMethod == "POST" && item.postBody.isNotEmpty()) {
                connection.doOutput = true
                connection.outputStream.use { it.write(item.postBody.toByteArray(Charsets.UTF_8)) }
            }
        }
        // Tanpa disconnect di sini (issue #1447): runSingle melepas
        // soket ke pool keep-alive bila badannya teronsumsi penuh, dan
        // men-disconnect sendiri bila terpotong.
        runSingle(item, conn, saver, throttle)
    }

    private class MuxProgress {
        // Dua penghitung ini disentuh thread unduh dan callback progres
        // secara bersamaan (issue #1374): baca-tulis
        // Long polos bisa kehilangan imbuhan dan check-then-set lastNotify
        // bisa lolos ganda, jadi atomik.
        // Mesin estimasi segmen warisan HLS (totalSegments/avgSegBytes/
        // exactTotal/estimateTotalBytes dkk.) dihapus di issue #1428:
        // penulisnya hanya jalur HLS, jadi sesudah HLS dibuang field itu
        // tak pernah terisi dan cabang fallback-nya mengunci progres
        // adaptif tanpa Content-Length di 0% permanen.
        val downloaded = AtomicLong(0)
        // Posisi berkas per sisi yang SELALU mutakhir (issue #1484):
        // diisi downloadAdaptiveFile tiap chunk, agar laporan progres
        // bisa menerbitkan byte GABUNGAN kedua sisi — bukan byte sisi
        // yang kebetulan melapor saja. downloaded di atas hanya
        // bertambah saat satu sisi TUNTAS, jadi rumus lama
        // (downloaded + byte pelapor) membuat byte tampil mundur-mundur
        // dan kecepatan/ETA rusak selama dua sisi konkuren.
        val videoBytes = AtomicLong(0)
        val audioBytes = AtomicLong(0)
        val lastNotify = AtomicLong(0)
        // Total Content-Length per sisi (diagnosis bug-99 A3): diisi
        // downloadAdaptiveFile begitu total sisinya dikenal, agar
        // penyebut persen gabungan bisa dikunci ke jumlah kedua berkas
        // oleh muxEffectiveTotal — bukan total berkas yang kebetulan
        // sedang melapor saja (persen melonjak/mundur antar pelapor).
        val videoTotal = AtomicLong(0)
        val audioTotal = AtomicLong(0)
        // Persen tampilan tertinggi yang sudah diterbitkan attempt ini
        // (issue #1481): lantai monoton lapisan pelaporan — penyebut
        // yang melonjak saat total sisi kedua terdaftar tak boleh
        // menurunkan persen yang sudah dilihat pengguna.
        val peakPercent = AtomicInteger(0)
        // Throttle laporan fase gabung (remux) — terpisah dari lastNotify
        // fase unduh agar flush final unduhan tak menelan laporan gabung
        // pertama, dan sebaliknya.
        val lastMergeNotify = AtomicLong(0)
    }

    /** Unduh satu file adaptive (audio M4A / video MP4) dari URL VISIONOS ke
     *  file temp. Mengembalikan false bila HTTP gagal atau file kosong.
     *  Temp attempt sebelumnya DILANJUTKAN dengan Range bila server
     *  mengizinkan (issue #1434) — keputusan APPEND/FRESH/COMPLETE/
     *  RESTART/FAIL dari fungsi murni adaptiveResumeAction.
     *  Jangkar auth bawaan adalah URL item, tetapi pemanggil adaptif
     *  meneruskan URL kaki ini sendiri (issue #1954): video dan audio
     *  kerap berada di shard berbeda host (mis. rr1 vs rr2 googlevideo),
     *  dan gerbang origin eksak di openAuthenticatedConnection dulu
     *  membuang header item (termasuk Cookie) di kaki yang host-nya
     *  beda dari item.url — padahal kedua host dipilih ekstraktor
     *  untuk satu unduhan ini. Redirect tiap kaki tetap digerbang ke
     *  origin kaki itu (semantik #340 tak berubah). */
    private suspend fun downloadAdaptiveFile(
        item: DownloadItem,
        url: String,
        target: File,
        buffer: ByteArray,
        throttle: SpeedThrottle,
        progress: MuxProgress,
        mayResume: Boolean = true,
        totalSink: AtomicLong? = null,
        // Penghitung posisi berkas sisi ini (issue #1484): di-set ke
        // posisi berkas mutakhir agar reportMuxProgress menjumlah
        // kedua sisi; null untuk pemanggil tanpa pasangan konkuren.
        bytesSink: AtomicLong? = null,
        // Ruang bebas volume tujuan yang dihitung SEKALI oleh
        // downloadAdaptiveMuxed per attempt (issue #1457): kedua sisi
        // memakai folderPath yang sama, jadi evaluasi per sisi (hingga
        // 4x StatFs + baca prefs per evaluasi) mubazir. Null = nilai
        // belum disediakan pemanggil, evaluasi segar di tempat.
        destFreeBytes: Long? = null,
        // Anggaran ruang BERSAMA kedua sisi paralel (issue #2667):
        // snapshot ruang yang sama tak boleh dipakai penuh oleh
        // video DAN audio masing-masing. Null = pemanggil tanpa
        // pasangan, cek per-sisi lama yang menilai.
        sharedBudget: AdaptiveSharedBudget? = null,
        // Jangkar auth kaki ini (issue #1954): bawaan URL item, tetapi
        // downloadAdaptiveMuxed meneruskan URL kaki sendiri agar header
        // item (termasuk Cookie) sampai ke kedua shard.
        authAnchorUrl: String = item.url
    ): Boolean {
        if (url.isBlank()) return false
        val existing = if (mayResume && target.isFile) target.length() else 0L
        val conn = trackOpenedConnection(
            item.id,
            openAuthenticatedConnection(
                url, method = "GET",
                username = item.username,
                password = item.password,
                headers = item.headers,
                authAnchorUrl = authAnchorUrl,
                presetRange = existing.takeIf { it > 0 }
            )
        )
        // Kepemilikan soket di ujung alur (issue #1609, pola runSingle
        // #1447): hanya badan yang teronsumsi PENUH (loop berakhir di
        // read == -1) yang soketnya boleh kembali ke pool keep-alive —
        // keluar loop lewat `toWrite < read` (budget Content-Range habis,
        // badan belum habis) wajib disconnect, kalau tidak byte sisa
        // respons meracuni pemakai soket berikutnya di host yang sama.
        var bodyFullyConsumed = false
        try {
            val code = conn.responseCode
            val cr = conn.getHeaderField("Content-Range")
            val rangeStart = parseContentRangeStart(cr)
            if (code == 206 && cr != null && rangeStart == null) {
                throw IOException("Malformed Content-Range: $cr")
            }
            val rangeTotal = cr?.substringAfter('/')?.trim()?.toLongOrNull()?.takeIf { it > 0 }
            // Identitas resource temp (issue #2858): vonis APPEND/
            // COMPLETE atas temp lama wajib cocok dengan sidecar
            // identitas attempt yang menulis temp itu — URL kaki
            // ekstraksi ulang bisa menunjuk encode lain yang totalnya
            // lebih besar sehingga lolos vonis rentang saja. Tak cocok
            // / tak terverifikasi = RESTART (buang temp, dari nol).
            val identityFile = File(target.absoluteFile.parentFile, target.name + ".id")
            val respEtag = cappedEtag(conn.getHeaderField("ETag"))
            val respLenEarly = contentLength(conn)
            val respTotal = rangeTotal ?: when {
                respLenEarly <= 0 -> 0L
                code == 206 && rangeStart == existing && existing > 0 ->
                    existing + respLenEarly
                else -> respLenEarly
            }
            val baseAction = adaptiveResumeAction(existing, code, rangeStart, rangeTotal)
            val action = if (
                existing > 0 &&
                (baseAction == AdaptiveResumeAction.APPEND ||
                    baseAction == AdaptiveResumeAction.COMPLETE)
            ) {
                val stored = runCatching {
                    identityFile.takeIf { it.isFile && it.length() in 1..4096 }
                        ?.readText()
                        ?.let { parseAdaptiveIdentity(it) }
                }.getOrNull()
                if (stored != null && adaptiveIdentityMatches(
                        stored.etag, stored.total, respEtag, respTotal
                    )
                ) {
                    baseAction
                } else {
                    App.logEvent(
                        "DOWNLOAD ${item.fileName}: adaptive temp identity " +
                            "changed or unverifiable — restarting from zero"
                    )
                    AdaptiveResumeAction.RESTART
                }
            } else {
                baseAction
            }
            when (action) {
                AdaptiveResumeAction.COMPLETE -> {
                    // 416 + total server == ukuran temp: berkas sudah
                    // utuh dari attempt sebelumnya, tak ada yang diunduh.
                    // Totalnya tetap mengklaim anggaran tujuan bersama
                    // (issue #2667): hasil mux sebesar jumlah kedua
                    // sisi harus muat, bukan sisi ini saja.
                    if (sharedBudget != null && !sharedBudget.claimTotal(existing)) {
                        runCatching { conn.disconnect() }
                        throw IOException(
                            "Not enough storage at destination for adaptive files: " +
                                "combined ${Formats.bytes(sharedBudget.claimedTotalBytes())}, " +
                                "available ${Formats.bytes(sharedBudget.destFreeBytes)}"
                        )
                    }
                    // Salinan ketiga hasil mux tinggal di volume temp
                    // yang sama (issue #2730): total sisi ini ikut
                    // mengklaim anggaran temp, bukan hanya tujuan.
                    if (sharedBudget != null && !sharedBudget.claimMuxBytes(existing)) {
                        runCatching { conn.disconnect() }
                        throw IOException(
                            "Not enough storage for adaptive merge: combined need " +
                                "${Formats.bytes(sharedBudget.claimedNewBytes())}, " +
                                "available ${Formats.bytes(sharedBudget.tempFreeBytes)}"
                        )
                    }
                    runCatching { conn.disconnect() }
                    totalSink?.set(existing)
                    bytesSink?.set(existing)
                    progress.downloaded.addAndGet(existing)
                    return existing > 0
                }
                AdaptiveResumeAction.RESTART -> {
                    // 416 atas temp yang tak cocok (resource berubah /
                    // temp basi): buang temp dan ulangi SEKALI dari nol
                    // tanpa Range dalam panggilan yang sama. Byte resume
                    // sisi ini sudah terhitung di baseline throttle
                    // gabungan (#1460): kurangi dari penghitung bersama
                    // agar byte yang dibuang tidak ditagih dua kali
                    // (pola penyesuaian segmen #1369).
                    if (existing > 0) addThrottleTotal(item.id, -existing)
                    runCatching { conn.disconnect() }
                    target.delete()
                    identityFile.delete()
                    return downloadAdaptiveFile(
                        item, url, target, buffer, throttle, progress,
                        mayResume = false, totalSink = totalSink,
                        bytesSink = bytesSink,
                        destFreeBytes = destFreeBytes,
                        sharedBudget = sharedBudget,
                        authAnchorUrl = authAnchorUrl
                    )
                }
                AdaptiveResumeAction.FAIL -> {
                    // Badan galat tak dibaca (issue #1243): soket tak bisa
                    // kembali ke pool keep-alive — putuskan eksplisit.
                    runCatching { conn.disconnect() }
                    return false
                }
                AdaptiveResumeAction.APPEND, AdaptiveResumeAction.FRESH -> Unit
            }
            // Append mengikuti VONIS, bukan kode mentah (issue #1560):
            // 206 yang memulai dari byte 0 ber-vonis FRESH — menempelkan
            // badannya ke temp akan mengkorup berkas.
            val append = action == AdaptiveResumeAction.APPEND
            if (!append && existing > 0) {
                // Range diabaikan server: restart dari nol eksplisit
                // (pola runSingle) — FileOutputStream tanpa append di
                // bawah memotong berkas, progres lama dicatat dibuang.
                // Kurangi byte terbuang ini dari penghitung throttle
                // bersama (issue #1460): baseline gabungan di
                // downloadAdaptiveMuxed sudah menghitungnya sebagai
                // byte di disk, tanpa penyesuaian ia ditagih dua kali.
                addThrottleTotal(item.id, -existing)
                App.logEvent(
                    "DOWNLOAD ${item.fileName}: server does not support adaptive resume " +
                        "(HTTP $code, ignoring Range) — restarting from zero, " +
                        "${Formats.bytes(existing)} discarded"
                )
            }
            // Content-Length respons = byte yang ditulis attempt INI
            // (pada 206 hanya sisanya); total penuh untuk progres dan
            // verifikasi akhir berasal dari Content-Range bila ada.
            val respLen = contentLength(conn)
            val total = when {
                append -> rangeTotal ?: if (respLen > 0) existing + respLen else 0L
                respLen > 0 -> respLen
                else -> 0L
            }
            // Daftarkan total sisi ini begitu dikenal (diagnosis bug-99
            // A3): penyebut progres gabungan dikunci dari kedua total.
            if (total > 0) totalSink?.set(total)
            // Anggaran byte sadar ruang kosong (issue #702): plafon
            // lama 512MB mentah menolak video adaptif panjang yang sah
            // padahal ruang sehat. Batas kini mengikuti ruang bebas
            // volume target dikurangi cadangan MIN_FREE_BYTES, dan
            // Content-Length yang dikenal dicek di muka dengan pesan
            // ruang yang jelas — bukan lagi "too large" yang keliru.
            val freeAtStart = target.absoluteFile.parentFile?.usableSpace ?: Long.MAX_VALUE
            // Volume temp hanya menanggung byte BARU attempt ini: pada
            // resume 206 itu sisanya saja (pola needBytes runSingle) —
            // total penuh akan menolak resume besar yang sebenarnya muat.
            // Dengan pasangan paralel klaim dinilai GABUNGAN (issue
            // #2667): snapshot yang sama tak boleh lolos penuh dua kali.
            if (sharedBudget != null) {
                if (!sharedBudget.claimNewBytes(respLen)) {
                    throw IOException(
                        "Not enough storage for adaptive files: combined need " +
                            "${Formats.bytes(sharedBudget.claimedNewBytes())}, " +
                            "available ${Formats.bytes(sharedBudget.tempFreeBytes)}"
                    )
                }
            } else if (respLen > 0 && respLen > freeAtStart - MIN_FREE_BYTES) {
                throw IOException(
                    "Not enough storage for adaptive file: need " +
                        "${Formats.bytes(respLen)}, available ${Formats.bytes(freeAtStart)}"
                )
            }
            // Volume TUJUAN terbit ikut dicek di muka (issue #1160):
            // tiga jalur lain memakai destinationFreeBytes lintas
            // volume, jalur adaptive dulu hanya volume temp — folder
            // tujuan di volume lain (SD card) yang sempit baru ketahuan
            // ENOSPC sesudah unduh+remux tuntas. Cek ini memakai total
            // PENUH (bukan sisa resume): berkas terbit menempati ukuran
            // utuhnya di volume tujuan.
            if (total > 0) {
                // Nilai bersama per attempt dari downloadAdaptiveMuxed
                // (issue #1457); fallback evaluasi segar untuk pemanggil
                // yang tak menyediakannya. Dengan pasangan paralel
                // total dinilai GABUNGAN terhadap snapshot tujuan yang
                // sama (issue #2667) — hasil mux ~jumlah kedua sisi,
                // jadi lolos per-sisi saja bisa gagal publish sesudah
                // kedua unduhan tuntas.
                if (sharedBudget != null) {
                    if (!sharedBudget.claimTotal(total)) {
                        throw IOException(
                            "Not enough storage at destination for adaptive files: " +
                                "combined need " +
                                "${Formats.bytes(sharedBudget.claimedTotalBytes())}, " +
                                "available ${Formats.bytes(sharedBudget.destFreeBytes)}"
                        )
                    }
                    // Hasil remux adalah salinan ketiga sebesar total
                    // gabungan di volume temp (issue #2730): klaim
                    // mux berbagi penghitung temp dengan byte baru,
                    // jadi jejak temp+mux dinilai di muka, bukan
                    // ENOSPC di tengah remux sesudah unduhan tuntas.
                    if (!sharedBudget.claimMuxBytes(total)) {
                        throw IOException(
                            "Not enough storage for adaptive merge: combined need " +
                                "${Formats.bytes(sharedBudget.claimedNewBytes())}, " +
                                "available ${Formats.bytes(sharedBudget.tempFreeBytes)}"
                        )
                    }
                } else {
                    val destFree = destFreeBytes ?: fileSaver.destinationFreeBytes(item.folderPath)
                    if (total > destFree - MIN_FREE_BYTES) {
                        throw IOException(
                            "Not enough storage at destination for adaptive file: need " +
                                "${Formats.bytes(total)}, available ${Formats.bytes(destFree)}"
                        )
                    }
                }
            }
            val byteCap = (freeAtStart - MIN_FREE_BYTES).coerceAtLeast(0)
            // Temp adaptif tinggal di dir internal aplikasi (paparan
            // lebih rendah: hanya proses ini/root yang bisa menanam
            // symlink di sana), tetapi bukaan yang sama tetap dipakai
            // — satu baris, tanpa perilaku khusus (#1921).
            BufferedOutputStream(openPartNoFollowOutput(target, append), BUFFER_SIZE).use { out ->
                // Sidecar identitas ditulis SESUDAH temp dibuka
                // (jalur FRESH sudah memotong byte lama di bukaan
                // itu) tetapi SEBELUM byte pertama attempt ini
                // mendarat (issue #2946): urutan lama menulis
                // identitas baru di atas temp lama yang belum
                // terpotong, jadi proses yang mati di antara tulis
                // sidecar dan buka output meninggalkan prefix
                // resource lama beridentitas baru dan resume
                // berikutnya menempelkan byte baru ke prefix lama.
                // Mati di antara potong dan tulis sidecar kini
                // meninggalkan temp kosong/pendek beridentitas lama
                // — vonis identitas resume menolaknya dan mengulang
                // dari nol. Kegagalan tulis sidecar tak menggagalkan
                // unduhan — resume berikutnya saja yang tak
                // terverifikasi dan mengulang dari nol.
                runCatching {
                    identityFile.writeText(encodeAdaptiveIdentity(respEtag, total))
                }
                val input = conn.inputStream
                try {
                    // bytes = posisi berkas (resume menghitung byte lama);
                    // written = byte baru attempt ini (untuk byteCap).
                    var bytes = if (append) existing else 0L
                    var written = 0L
                    var zeroStreak = 0
                    // Watchdog macet/lambat seperti tiga jalur streaming
                    // lain (issue #597): tanpa ini, koneksi yang menetes
                    // di berkas adaptive (bisa ratusan MB untuk muxing)
                    // tak pernah divonis — hanya guard zero-read dan
                    // read-timeout per-baca yang membatasi.
                    val health = watchdogFor(item.id, item.speedLimitKbps)
                    var adaptiveIters = 0
                    var lastAdaptiveCheckBytes = bytes
                    var lastAdaptiveCheckAt = monotonicNow()
                    while (true) {
                        val read = input.read(buffer)
                        if (read == -1) {
                            bodyFullyConsumed = true
                            break
                        }
                        // Guard zero-read (issue #389), pola yang sama
                        // seperti loop streaming lain di berkas ini.
                        if (read == 0) {
                            if (++zeroStreak >= MAX_ZERO_READS) {
                                throw IOException("adaptive file stalled (zero reads)")
                            }
                            continue
                        }
                        zeroStreak = 0
                        // Resume 206 bertotal Content-Range otoritatif:
                        // tulis dipangkas ke sisa rentang (pola runSingle,
                        // issue #1369) — byte ekstra server tak menempel.
                        val toWrite = if (append && total > 0) {
                            cappedSegmentWrite(read, total - bytes)
                        } else {
                            read
                        }
                        bytes += toWrite
                        written += toWrite
                        // Plafon tulis GABUNGAN kedua sisi (issue
                        // #2667): klaim chunked/overrun yang tak
                        // terdaftar di claimNewBytes tetap berhenti
                        // sebelum jumlah tulis melewati cadangan.
                        if (sharedBudget != null) {
                            if (!sharedBudget.tryWrite(toWrite.toLong())) {
                                throw IOException("adaptive files exceed available storage")
                            }
                        } else if (written > byteCap) {
                            throw IOException("adaptive file exceeds available storage")
                        }
                        out.write(buffer, 0, toWrite)
                        noteAggregateWritten(
                            aggregateVolumeKey(target.absoluteFile.parent ?: ""),
                            toWrite.toLong()
                        ) { fileSaver.freeBytesOrNull() }
                        // Penagihan throttle lewat penghitung bersama
                        // per item (issue #1460, pola segmen): kedua
                        // sisi adaptif berbagi SATU anggaran kecepatan —
                        // pemasok per-aliran lama membuat tiap sisi
                        // menagih anggaran penuhnya sendiri.
                        val sharedTotal = addThrottleTotal(item.id, toWrite.toLong())
                        if (toWrite < read) break
                        throttle.sleepIfNeeded { sharedTotal }
                        bytesSink?.set(bytes)
                        reportMuxProgress(item, progress, total)
                        if ((adaptiveIters++ and 7) == 0) {
                            // Pembatalan (jeda / sisi pasangan gagal,
                            // issue #1435) dihormati di antara chunk —
                            // bukan hanya saat soket tertutup.
                            coroutineContext.ensureActive()
                            val now = monotonicNow()
                            if (now - lastAdaptiveCheckAt >= 1000) {
                                val speed = if (now > lastAdaptiveCheckAt) {
                                    ((bytes - lastAdaptiveCheckBytes) * 1000L) / (now - lastAdaptiveCheckAt)
                                } else 0L
                                lastAdaptiveCheckBytes = bytes
                                lastAdaptiveCheckAt = now
                                // Penjaga ruang berjalan (issue #1624):
                                // pola yang sama dengan runSingle dan
                                // downloadSegment. byteCap di atas hanya
                                // snapshot awal attempt — dua attempt
                                // adaptif konkuren (atau adaptif + unduhan
                                // lain) yang menghitung cap dari snapshot
                                // ruang yang sama bisa mendorong volume
                                // ke 0; ENOSPC baru muncul mentah saat
                                // flush. Berhenti rapi di MIN_FREE_BYTES;
                                // partial dipertahankan untuk resume.
                                // Baca gagal (null) = lewati cek tick ini.
                                val freeNow = fileSaver.freeBytesOrNullMemoized()
                                if (isStorageAlmostFull(freeNow, MIN_FREE_BYTES)) {
                                    throw IOException("Storage almost full (free ${Formats.bytes(freeNow ?: 0)})")
                                }
                                health.check(now, bytes, total, speed)
                            }
                        }
                    }
                } finally {
                    runCatching { input.close() }
                }
            }
            // Verifikasi panjang terhadap Content-Length (issue #651),
            // pola yang sama dengan verifikasi segmen (#170): EOF prematur
            // pada respons chunked bisa tiba tanpa exception sehingga
            // berkas terpotong lolos sebagai sukses — audio adaptive cukup
            // >= 1000 byte untuk ikut ter-remux dan terbit COMPLETED.
            // Hanya kekurangan byte yang digagalkan; kelebihan ditoleransi
            // karena klaim Content-Length bisa basi (gzip/proxy).
            val writtenBytes = target.length()
            if (total > 0 && writtenBytes < total) {
                throw IOException("adaptive file truncated: got $writtenBytes of $total bytes")
            }
            // Overrun sisi adaptif (issue #1629): jalur ini dulu bahkan
            // tanpa baris log — kelebihan byte kini diperingatkan ke
            // pengguna sama seperti jalur single/segmen (recordSizeOverrun).
            recordSizeOverrun(item.id, writtenBytes, total, item.fileName)
            bytesSink?.set(target.length())
            progress.downloaded.addAndGet(target.length())
            return target.length() > 0L
        } catch (e: Exception) {
            // Jalur galat (issue #1243): badan respons belum tentu
            // terbaca habis, jadi soket tak layak pool — putuskan
            // sebelum lepas. Sukses penuh tak diputus (keep-alive).
            runCatching { conn.disconnect() }
            throw e
        } finally {
            // Keluar loop tanpa EOF (budget habis, `toWrite < read`) juga
            // menyisakan byte badan — soket kotor yang sama (issue #1609).
            if (!bodyFullyConsumed) runCatching { conn.disconnect() }
            untrackConnection(item.id, conn)
        }
    }

    /** Unduh video MP4 + audio M4A adaptive lalu remux jadi satu MP4 bersuara.
     *  Dipakai untuk hasil ekstraksi berpasangan video+audio terpisah. */
    private suspend fun downloadAdaptiveMuxed(
        item: DownloadItem,
        adaptiveVideoUrl: String,
        adaptiveAudioUrl: String,
        outName: String
    ) {
        val saver = fileSaver
        val baseName = buangSufiksEkstensi(outName, ".mp4", ".webm").ifBlank { outName }
        // Temp unik per item lewat potongan id di DEPAN, karena baseName
        // tanpa ekstensi bertabrakan antar item dan pembeda di ekor bisa
        // terpotong untuk nama sangat panjang (#171). Potongannya 16 hex
        // (issue #3047): 8 hex lama bertabrakan antar-item berjudul sama.
        val tempBase = adaptiveTempBase(item.id, baseName)
        // Temp video/audio TIDAK dihapus di awal (issue #1434): byte
        // attempt sebelumnya adalah bahan resume Range di
        // downloadAdaptiveFile. Keluaran mux tetap dibuang — hasil remux
        // setengah jadi tak bisa dilanjutkan.
        val videoMp4 = saver.partialFile("$tempBase.videoMp4", segment = null)
        val audioM4a = saver.partialFile("$tempBase.audioM4a", segment = null)
        val mp4 = saver.partialFile("$tempBase.muxed", segment = null).apply { delete() }
        val progress = MuxProgress()
        val globalLimit = StoragePrefs.speedLimitKbps(context)
        val limit = if (item.speedLimitKbps > 0) item.speedLimitKbps else globalLimit
        val throttle = if (item.speedLimitKbps > 0) {
            SpeedThrottle(limit, null)
        } else {
            SpeedThrottle(limit, globalRateLimiter())
        }
        // Daftarkan throttle attempt ini (issue #747); dicabut
        // berpasangan-nilai saat job attempt ini selesai.
        activeThrottles[item.id] = throttle
        coroutineContext[Job]?.invokeOnCompletion { activeThrottles.remove(item.id, throttle) }
        // Baseline throttle attempt adaptif (issue #1460): samakan
        // dengan awal attempt segmen — penghitung bersama per item dan
        // baseline SpeedThrottle sama-sama di-reset ke byte resume
        // GABUNGAN kedua temp. Tanpa ini throttle tak pernah di-reset di
        // jalur adaptif: byte resume dinilai terkirim seketika pada
        // detik pertama attempt (resume merangkak jauh di bawah batas),
        // dan loop tulis menagih total per-aliran sehingga dua sisi
        // konkuren bisa menembus batas hingga ±2x.
        val adaptiveResumeBytes =
            (if (videoMp4.isFile) videoMp4.length() else 0L) +
                (if (audioM4a.isFile) audioM4a.length() else 0L)
        resetThrottleTotal(item.id, adaptiveResumeBytes)
        throttle.reset(adaptiveResumeBytes)
        // Satu sisi adaptif (issue #1435): buffer per-sisi (buffer bersama
        // akan saling menimpa antar-coroutine); kegagalan sisi ini memutus
        // koneksi item agar sisi lain berhenti segera — bukan menunggu
        // read-timeout soketnya — lalu coroutineScope membatalkan job-nya.
        // Ruang bebas tujuan dihitung SEKALI per attempt untuk kedua
        // sisi (issue #1457): folderPath-nya sama, dan nilai di awal
        // attempt cukup mutakhir untuk cek di muka kedua sisi.
        val attemptDestFreeBytes = saver.destinationFreeBytes(item.folderPath)
        // Anggaran ruang bersama kedua sisi (issue #2667): snapshot
        // temp (kedua temp satu direktori) + tujuan yang sama hanya
        // boleh dipakai SEKALI berdua, bukan penuh oleh tiap sisi.
        val sharedBudget = AdaptiveSharedBudget(
            tempFreeBytes = videoMp4.absoluteFile.parentFile?.usableSpace
                ?: Long.MAX_VALUE,
            destFreeBytes = attemptDestFreeBytes,
            minFreeBytes = MIN_FREE_BYTES
        )
        suspend fun fetchAdaptive(
            url: String, target: File, label: String,
            totalSink: AtomicLong, bytesSink: AtomicLong
        ) {
            try {
                // Jangkar auth = URL kaki ini sendiri (issue #1954):
                // kaki audio di shard host berbeda dari item.url dulu
                // kehilangan header item (termasuk Cookie) karena
                // gerbang origin eksak — kini kedua kaki diperlakukan
                // seperti unduhan tunggal yang dijangkarkan di URL-nya
                // sendiri, dan redirect tiap kaki tetap digerbang ke
                // origin kaki itu.
                val ok = downloadAdaptiveFile(
                    item, url, target, ByteArray(BUFFER_SIZE), throttle, progress,
                    totalSink = totalSink, bytesSink = bytesSink,
                    destFreeBytes = attemptDestFreeBytes,
                    sharedBudget = sharedBudget,
                    authAnchorUrl = url
                )
                if (!ok) throw IOException("adaptive $label download failed")
            } catch (e: Exception) {
                if (e !is CancellationException) disconnectActive(item.id)
                throw e
            }
        }
        try {
            // Video + audio diunduh KONKUREN (issue #1435): dulu sekuensial
            // sehingga total waktu = jumlah keduanya. Progres gabungan
            // tetap atomik lewat MuxProgress.downloaded yang sama, dan
            // throttle bersama memang dirancang untuk pemakai konkuren
            // (kunci internal, pola segmen). Gagal satu sisi membatalkan
            // sisi lain lewat coroutineScope.
            coroutineScope {
                launch {
                    fetchAdaptive(
                        adaptiveVideoUrl, videoMp4, "video",
                        progress.videoTotal, progress.videoBytes
                    )
                }
                launch {
                    fetchAdaptive(
                        adaptiveAudioUrl, audioM4a, "audio",
                        progress.audioTotal, progress.audioBytes
                    )
                }
            }
            coroutineContext.ensureActive()
            // Pancarkan byte final fase unduh TANPA throttle sebelum remux
            // (diagnosis bug-99 A1): laporan per-chunk terakhir hampir
            // selalu tertelan throttle 1 detik, jadi tanpa flush ini
            // tampilan membeku di ±99% selama remux berjalan — dan di
            // perangkat lambat remux bisa ber menit-menit.
            // Total tak dikenal (chunked) tak pernah mengklaim mux di
            // muka (issue #2730): nilai salinan ketiga terhadap ruang
            // temp SEGAR sebelum remux menulis, gagal jelas di sini
            // (temp dipertahankan) bukan ENOSPC di tengah muxer.
            val muxBytes = videoMp4.length() + audioM4a.length()
            val tempFreeNow = mp4.absoluteFile.parentFile?.usableSpace ?: Long.MAX_VALUE
            if (!muxOutputFitsTemp(tempFreeNow, muxBytes, MIN_FREE_BYTES)) {
                throw IOException(
                    "Not enough storage for adaptive merge: need " +
                        "${Formats.bytes(muxBytes)}, available ${Formats.bytes(tempFreeNow)}"
                )
            }
            val mergeStartPercent = flushMuxProgress(item, progress)
            // Keluaran MediaMuxer ikut penjaga agregat (issue #2799):
            // delta byte tersalin dilaporkan per progres; vonis
            // berhenti melempar dari callback dan remux gagal jelas
            // dengan temp dipertahankan, bukan ENOSPC diam-diam.
            var muxNotedBytes = 0L
            val muxParentPath = mp4.absoluteFile.parent ?: ""
            // Job ditangkap di badan coroutine: coroutineContext tidak sah
            // diakses dari lambda non-suspend isCancelled milik muxer.
            val mergeJob = coroutineContext[Job]
            try {
                AdaptiveMp4Muxer.remuxMp4s(
                    videoMp4, audioM4a, mp4,
                    onProgress = { copied, total ->
                        val delta = copied - muxNotedBytes
                        if (delta > 0) {
                            muxNotedBytes = copied
                            noteAggregateWritten(
                                aggregateVolumeKey(muxParentPath), delta
                            ) {
                                runCatching {
                                    android.os.StatFs(muxParentPath).availableBytes
                                }.getOrNull()
                            }
                        }
                        reportMuxMergeProgress(item, progress, copied, total, mergeStartPercent)
                    },
                    isCancelled = { mergeJob?.isActive != true }
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Kegagalan remux tak lagi ditelan boolean bisu (diagnosis
                // bug-99 A2): penyebab masuk log server DAN menjadi pesan
                // gagal item yang terlihat pengguna. Retry handleFailure
                // tetap boleh mencoba ulang, tetapi tiap kegagalan kini
                // tercatat — bukan siklus remux bisu yang berputar di 99%.
                App.logEvent(
                    "SOCIAL: adaptive remux failed for ${item.fileName}: ${e.message?.take(180)}"
                )
                updateItem(item.id, persist = false) { it.copy(progressPercentOverride = -1) }
                throw IOException("Adaptive merge failed: ${e.message ?: "muxer error"}")
            }
            val fileName = "$baseName.mp4"
            ensureItemPresent(item.id, namePartial = false, mp4)
            val (published, finalName) = publishCommitOrganize(item, saver, mp4, fileName)
            // Temp video/audio baru dibuang SESUDAH publish sukses
            // (issue #1507): penghapusan sebelum publish membuat
            // kegagalan publish (izin SAF dicabut, ruang tujuan habis)
            // membuang bahan resume #1434, sehingga retry mengunduh
            // ulang kedua sisi dari nol. Pada jalur gagal, catch di
            // bawah mempertahankan temp seperti desain #1434.
            videoMp4.delete()
            audioM4a.delete()
            // Sidecar identitas kedua temp ikut dibuang (issue
            // #2947): tanpa ini tiap unduhan adaptif sukses
            // meninggalkan dua yatim .part.id tanpa batas.
            File(videoMp4.absoluteFile.parentFile, videoMp4.name + ".id")
                .delete()
            File(audioM4a.absoluteFile.parentFile, audioM4a.name + ".id")
                .delete()
            finishMuxed(item, progress.downloaded.get(), published, finalName)
        } catch (e: Exception) {
            // Temp video/audio SENGAJA dipertahankan saat gagal/jeda
            // (issue #1434): keduanya bahan resume attempt berikutnya,
            // terlindungi dari sapuan yatim lewat protectedPartialNames,
            // dan dibersihkan deleteFiles saat item dihapus. Hanya
            // keluaran remux setengah jadi yang dibuang.
            runCatching { mp4.delete() }
            // Pause membatalkan job + menutup soket: SocketException dari
            // downloadAdaptiveFile harus jadi pembatalan, bukan kegagalan
            // (pola runSingle/downloadSegment; issue #743).
            if (e is IOException && !coroutineContext.isActive) throw CancellationException()
            throw e
        }
    }

    private fun reportMuxProgress(
        item: DownloadItem,
        progress: MuxProgress,
        total: Long = 0
    ) {
        // Byte terbit = GABUNGAN posisi mutakhir kedua sisi (issue
        // #1484), seperti pembilang gabungan throttle #1460: rumus lama
        // (byte sisi tuntas + byte pelapor) menghilangkan byte sisi
        // konkuren yang sedang berjalan, jadi byte tampil
        // mundur-mundur saat pelapor berganti dan sampel
        // kecepatan/ETA dari speedTracker ikut rusak.
        val totalNow = muxCombinedBytes(progress.videoBytes.get(), progress.audioBytes.get())
        val now = monotonicNow()
        val lastNotifySeen = progress.lastNotify.get()
        if (now - lastNotifySeen >= 1000 &&
            progress.lastNotify.compareAndSet(lastNotifySeen, now)
        ) {
            // Total gabungan hanya dari Content-Length riil (issue #1428):
            // byte berkas yang sudah selesai + Content-Length berkas yang
            // sedang diunduh; begitu KEDUA total sisi dikenal, penyebut
            // dikunci ke jumlah keduanya (diagnosis bug-99 A3). Tanpa
            // Content-Length total dibiarkan 0 = tak diketahui secara
            // jujur: UI menampilkan byte terunduh saja (persen dari
            // byte/total hanya bila total dikenal), bukan estimasi palsu
            // yang mengunci tampilan di 0%.
            val effTotal = muxEffectiveTotal(
                progress.downloaded.get(), total,
                progress.videoTotal.get(), progress.audioTotal.get()
            )
            // Lantai monoton persen tampilan (issue #1481): persen
            // diterbitkan lewat override agar tak mundur saat penyebut
            // melonjak di jendela registrasi total sisi kedua; total
            // yang diterbitkan tetap angka sebenarnya. Total tak
            // dikenal (0) mempertahankan perilaku lama (override -1).
            val displayPercent = if (effTotal > 0) {
                muxMonotonicPercent(totalNow, effTotal, progress.peakPercent.get())
                    .also { pct ->
                        progress.peakPercent.updateAndGet { old -> maxOf(old, pct) }
                    }
            } else {
                -1
            }
            val (speed, eta) = speedTracker.sample(item.id, totalNow, effTotal)
            updateItem(item.id, persist = false) {
                if (!isProgressTickState(it.state)) it else it.copy(
                    state = DownloadState.DOWNLOADING,
                    bytesDownloaded = totalNow,
                    totalBytes = effTotal,
                    progressPercentOverride = displayPercent,
                    totalBytesEstimated = false,
                    speedBps = speed,
                    etaSeconds = eta
                )
            }
            scheduleProgressSave()
        }
    }

    /** Pancarkan progres fase unduh FINAL jalur muxed tanpa throttle,
     *  tepat sebelum remux mulai (diagnosis bug-99 A1): byte terakhir
     *  kedua sisi sudah lengkap di [MuxProgress.downloaded], tetapi
     *  laporan per-chunk terakhir hampir selalu tertelan throttle
     *  1 detik reportMuxProgress sehingga UI tak pernah melihatnya.
     *  Mengembalikan persen tampilan di akhir fase unduh sebagai titik
     *  awal pita persen fase gabung (muxMergePercent). */
    private fun flushMuxProgress(item: DownloadItem, progress: MuxProgress): Int {
        val downloaded = progress.downloaded.get()
        val effTotal = muxEffectiveTotal(
            downloaded, 0, progress.videoTotal.get(), progress.audioTotal.get()
        )
        // Titik awal pita fase gabung ikut lantai monoton (issue #1481):
        // persen akhir fase unduh yang diterbitkan tak boleh lebih
        // rendah dari yang sudah ditampilkan selama fase unduh.
        val displayPercent = muxMonotonicPercent(
            downloaded, effTotal, progress.peakPercent.get()
        ).also { pct ->
            progress.peakPercent.updateAndGet { old -> maxOf(old, pct) }
        }
        val (speed, eta) = speedTracker.sample(item.id, downloaded, effTotal)
        updateItem(item.id, persist = false) {
            if (!isProgressTickState(it.state)) it else it.copy(
                state = DownloadState.DOWNLOADING,
                bytesDownloaded = downloaded,
                totalBytes = effTotal,
                progressPercentOverride = if (effTotal > 0) displayPercent else -1,
                totalBytesEstimated = false,
                speedBps = speed,
                etaSeconds = eta
            )
        }
        scheduleProgressSave()
        progress.lastNotify.set(monotonicNow())
        return displayPercent
    }

    /** Laporan progres fase gabung (remux) jalur muxed: persen dipetakan
     *  fungsi murni muxMergePercent ke pita [startPercent..99] dan
     *  dipasang lewat progressPercentOverride — mekanisme penanda persen
     *  yang sama yang sudah dibaca UI native, remote, dan codec. Tanpa
     *  ini fase remux bisu total (diagnosis bug-99 A1): tampilan membeku
     *  di persen akhir unduhan selama remux berjalan. Throttle 500 ms
     *  terpisah dari throttle fase unduh. */
    private fun reportMuxMergeProgress(
        item: DownloadItem,
        progress: MuxProgress,
        copiedBytes: Long,
        totalBytes: Long,
        startPercent: Int
    ) {
        val now = monotonicNow()
        val lastSeen = progress.lastMergeNotify.get()
        if (now - lastSeen < 500) return
        if (!progress.lastMergeNotify.compareAndSet(lastSeen, now)) return
        updateItem(item.id, persist = false) {
            if (!isProgressTickState(it.state)) it else it.copy(
                state = DownloadState.DOWNLOADING,
                progressPercentOverride = muxMergePercent(copiedBytes, totalBytes, startPercent),
                speedBps = 0,
                etaSeconds = 0
            )
        }
    }

    /** Protokol terbit bersama ketiga jalur finalisasi (issue #1463):
     *  publish -> verifikasi checksum (gagal: buang terbitan + rollback
     *  penggantian + lempar) -> penjaga commit -> commit penggantian ->
     *  organize -> penjaga terbitan yatim. Dulu disalin tangan di jalur
     *  adaptif, single-stream, dan multi-segmen, sehingga perbaikan di
     *  satu situs berulang kali tidak menular ke situs lain. Mengembalikan
     *  hasil organize + nama final dari terbitan awal. */
    private suspend fun publishCommitOrganize(
        item: DownloadItem,
        saver: FileSaver,
        source: File,
        fileName: String
    ): Pair<FileSaver.PublishResult, String> {
        // Ukuran sumber ditangkap sebelum publish memindahkannya,
        // untuk catatan agregat relokasi organize (issue #2860).
        val sourceBytes = runCatching { source.length() }.getOrDefault(0L)
        val published0 = publishItem(saver, source, fileName, item)
        val finalName = published0.fileName ?: fileName
        // Nama aktual hasil publish bisa beda dari nama klaim
        // (diunikkkan terhadap berkas di disk); daftarkan juga
        // (issue #2929) selagi checksum/organize masih menyentuh
        // berkas terbit itu.
        registerAttemptFileName(item.id, finalName)
        verifyChecksum(item.id, published0, saver)?.let {
            deletePublished(published0)
            rollbackReplacement(item.id)
            throw IOException(it)
        }
        // Cek-kehadiran + commit satu kunci (issue #2664):
        // cancel/remove (fileOpsLock) yang menyela di antara
        // keduanya menghapus item sesudah cek lolos tetapi sebelum
        // penanda commit terpasang, lalu commit membuang cadangan
        // pendahulu dan ensurePublishedKept membuang terbitan.
        // Di bawah kunci yang sama hanya dua urutan mungkin:
        // penghapusan lebih dulu (cek melempar + rollback) atau
        // commit lebih dulu (penanda menolak penghapusan).
        // synchronized Java reentrant: commitReplacement mengambil
        // kunci yang sama lagi di dalamnya.
        synchronized(fileOpsLock) {
            ensurePresentForCommit(item.id, published0)
            commitReplacement(item.id)
        }
        val published = organizeIfEnabled(saver, published0, finalName, sourceBytes)
        published.fileName?.let { registerAttemptFileName(item.id, it) }
        ensurePublishedKept(item.id, published0, published)
        return published to finalName
    }

    /** Ekor selesai bersama ketiga jalur finalisasi (issue #1463):
     *  buang pelacak kecepatan/retry item (issue #574), tandai COMPLETED
     *  lewat [buildCompleted] milik pemanggil (field per-jalur tetap
     *  diputuskan pemanggil), simpan + persisten cookie, jalankan
     *  [afterPersist] (pembersihan/log per-jalur), lalu notifikasi. */
    private fun completePublished(
        item: DownloadItem,
        published: FileSaver.PublishResult,
        afterPersist: () -> Unit = {},
        buildCompleted: (DownloadItem) -> DownloadItem
    ): DownloadItem? {
        speedTracker.reset(item.id)
        // Entri retry/sampel kecepatan item yang selesai ikut dibuang
        // (issue #574): dulu hanya dibersihkan di jalur jeda/batal/
        // gagal, sehingga menetap seumur proses untuk item COMPLETED.
        retryAttempts.remove(item.id)
        lastSpeedSample.remove(item.id)
        // Entri throttle bersama juga dibuang di corong yang sama
        // (issue #1527): peta throttleTotals lahir belakangan (era
        // #1460) dan satu-satunya penghapusnya ada di clearSegProgress
        // yang tak pernah dipanggil jalur selesai ADAPTIF, sehingga
        // entri item adaptif COMPLETED menetap seumur proses. Pola
        // synchronized yang sama dengan clearSegProgress.
        synchronized(throttleTotals) { throttleTotals.remove(item.id) }
        // Muatan mati dibersihkan saat COMPLETED (issue #2204):
        // postBody hanya dipakai saat attempt berjalan (tulis body
        // POST) dan checksum hanya dipakai verifyChecksum — keduanya
        // sudah lewat saat corong ini dipanggil (verifikasi berjalan
        // di publishCommitOrganize SEBELUM ini), jadi menyimpannya di
        // riwayat hanya membengkakkan blob (postBody sampai 64 KiB/
        // item, base64 4/3×) tanpa guna. Pengecualian: item termonitor
        // MEMPERTAHANKAN postBody — suksesor monitor mewarisinya
        // untuk POST ulang versi baru; checksum tak diwarisi suksesor
        // (#512), jadi dibuang — KECUALI checksum SHA-256 yang
        // sudah terbukti cocok (issue #2660): nilainya adalah
        // bukti yang dituntut decode untuk mempercayai lencana
        // checksumVerified sesudah restart (issue #2597), jadi
        // membuangnya membuat lencana sah selalu hilang. Ukurannya
        // tetap 64 hex, bukan muatan mati tak berbatas.
        val finished = updateItem(item.id, transform = { current ->
            val completed = buildCompleted(current)
            val retained = retainedChecksumOnComplete(
                completed.checksum, completed.checksumVerified
            )
            completed.copy(
                postBody = if (completed.monitor) completed.postBody else "",
                checksum = retained,
                // Lencana tanpa bukti SHA-256 sah ikut dicabut di
                // sini (issue #2670), bukan menunggu gerbang decode
                // sesudah restart: badge tak boleh tampil atas
                // checksum MD5/rusak dari blob lama.
                checksumVerified = retained.isNotEmpty()
            )
        })
        // Item dihapus sesudah ensurePublishedKept tetapi sebelum
        // penulisan COMPLETED ini (issue #2506): remove() menghapus
        // entri menurut snapshot lama yang belum memuat path
        // terbitan, jadi terbitan dibuang di sini agar tak yatim.
        // Penulisan COMPLETED sudah mendarat (atau item memang
        // sudah hilang): penanda commit #2661 dicabut di sini,
        // bukan di awal corong — mencabut lebih awal membuka lagi
        // jendela remove sebelum COMPLETED tertulis.
        committedReplacements.remove(item.id)
        if (finished == null) {
            deletePublished(published)
            return null
        }
        // Plafon riwayat (issue #2204): riwayat bertambah tepat di
        // sini (item baru COMPLETED) — pangkas kelebihan tertua
        // supaya blob tak tumbuh tanpa batas di dalam satu sesi
        // (prune saat load hanya menutup blob pra-perbaikan).
        val sizeBeforePrune = _items.value.size
        updateTransformed { pruneHistory(it) }
        val pruned = sizeBeforePrune - _items.value.size
        if (pruned > 0) {
            App.logEvent("HISTORY: pruned $pruned oldest item(s) over cap $MAX_HISTORY_ITEMS (#2204)")
        }
        flushSave()
        // Cookie sesi dari unduhan yang selesai ikut dipersists
        // (issue #391): semua jalur finalisasi wajib mencapainya.
        persistCookies()
        afterPersist()
        if (finished != null) NotificationHelper.notifyItemFinished(context, finished)
        return finished
    }

    private fun finishMuxed(
        item: DownloadItem,
        downloaded: Long,
        published: FileSaver.PublishResult,
        finalName: String
    ) {
        // Ukuran final dari berkas terbit sebenarnya bila terukur
        // (issue #348): jumlah byte segmen MPEG-TS bukan ukuran MP4
        // hasil remux (beda header MP4 dan padding TS), jadi memakai
        // angka segmen membuat ukuran tampil tidak sama dengan berkas
        // aslinya. Terbit MediaStore/SAF tanpa path lokal terukur
        // jatuh kembali ke jumlah byte segmen.
        val actualSize = published.filePath?.let { path ->
            runCatching { File(path).takeIf { it.isFile }?.length() }.getOrNull()
        }?.takeIf { it > 0 } ?: downloaded
        completePublished(item, published) {
            it.copy(
                state = DownloadState.COMPLETED,
                fileName = published.fileName ?: finalName,
                bytesDownloaded = actualSize,
                totalBytes = actualSize,
                contentUri = published.contentUri,
                filePath = published.filePath,
                autoResume = false,
                speedBps = 0,
                etaSeconds = 0,
                progressPercentOverride = -1,
                totalBytesEstimated = false,
                publishedToFallback = published.fellBack,
                finishedAt = System.currentTimeMillis()
            )
        }
    }


    /** Batalkan finalize bila item sudah hilang dari antrean (cancel/remove/
     *  clear tepat di tengah merge/remux/publish yang blocking sehingga tak
     *  bisa diinterupsi): tanpa ini file tetap terbit yatim — ada di folder
     *  tujuan tapi tanpa entri daftar, tanpa notifikasi, dan tak terkelola.
     *  Scrap ikut dibuang langsung agar tak jadi yatim di downloadDir. */
    private suspend fun ensureItemPresent(
        id: String,
        namePartial: Boolean = false,
        vararg scrap: File
    ) {
        coroutineContext.ensureActive()
        if (_items.value.none { it.id == id }) {
            deleteFinalizeScrap(namePartial, scrap)
            throw CancellationException("item $id removed during finalize")
        }
    }

    /** Buang scrap finalisasi item yang hilang (issue #3049):
     *  partial berbasis nama mengikuti toggle "hapus partial saat
     *  cancel" — cancel di jendela finalisasi tak boleh membuang
     *  progres terbesar pengguna yang memilih mempertahankannya.
     *  Temp terikat id (adaptif) selalu dibuang: tak bisa dipakai
     *  resume siapa pun sesudah item hilang. */
    private fun deleteFinalizeScrap(namePartial: Boolean, scrap: Array<out File>) {
        if (shouldDeleteFinalizeScrap(
                StoragePrefs.isDeletePartialOnCancel(context), namePartial
            )
        ) {
            scrap.forEach { runCatching { it.delete() } }
        }
    }

    /** Seperti ensurePublishedKept tetapi untuk berkas mentah unduhan
     *  SEBELUM publish (issue #1038): progres segmen sudah menyatu di
     *  berkas .part (dulu: hasil merge yang sudah menghapus semua parts),
     *  jadi ensureActive() di jendela finalisasi->publish membuat pause
     *  membuang seluruh progres 100% — berkas utuh tertinggal yatim tak
     *  terpakai resume segmen dan tiap segmen kena RESTART.
     *  Finalisasi dituntaskan bila item masih ada (pola #780); item hilang
     *  tetap membuang scrap + batal, persis ensureItemPresent. */
    private fun ensureItemKept(
        id: String,
        namePartial: Boolean = false,
        vararg scrap: File
    ) {
        if (_items.value.none { it.id == id }) {
            deleteFinalizeScrap(namePartial, scrap)
            throw CancellationException("item $id removed during finalize")
        }
    }

    /** Buang hasil publish yang yatim bila item hilang tepat di jendela
     *  publish/organize yang blocking (cancel/remove sudah lewat sehingga
     *  deleteFiles tak melihat file final): tanpa ini file tetap mendarat di
     *  folder tujuan tanpa entri daftar dan tak terkelola. */
    private suspend fun ensurePublishedKept(id: String, vararg published: FileSaver.PublishResult) {
        if (_items.value.none { it.id == id }) {
            published.forEach { deletePublished(it) }
            throw CancellationException("item $id removed after publish")
        }
        // Item masih ada tetapi job dibatalkan = pause yang mendarat di
        // jendela finalisasi (issue #780): berkas SUDAH terbit penuh dan
        // partial sudah berpindah, jadi tidak ada sisa yang bisa di-resume.
        // Finalisasi dituntaskan (item menjadi COMPLETED — sama seperti
        // pause yang mendarat sesudah langkah ini) alih-alih melempar
        // ensureActive() di sini, yang meninggalkan berkas terbit yatim
        // tak terujuk dan memaksa resume mengunduh ulang dari nol.
    }

    private suspend fun runSingle(
        item: DownloadItem,
        conn: HttpURLConnection,
        saver: FileSaver,
        throttle: SpeedThrottle
    ) {
        // Koneksi dilacak SEBELUM apa pun (issue #2450): koneksi sudah
        // terhubung + header respons terbaca di openAuthenticatedConnection
        // tetapi belum terdaftar di activeConns, jadi pause/cancel yang
        // mendarat di jendela ini tak menemukannya di disconnectActive dan
        // ensureActive lama melempar sebelum try/finally pen-disconnect —
        // soket + badan belum terbaca bocor sampai timeout/GC.
        // trackOpenedConnection (pola jalur adaptif) men-disconnect saat
        // job sudah batal, dan prepareResumeOffset tak lagi berjalan
        // sesudah pause memangkas/menghapus partial.
        trackOpenedConnection(item.id, conn)
        var fileName = item.fileName
        var partialFile = saver.partialFile(item, fileName)
        val health = watchdogFor(item.id, item.speedLimitKbps)
        // Resume anti-korup: selaraskan file parsial dengan catatan bytes
        // (pangkas bila file lebih maju, buang bila data hilang). Idempoten:
        // pemanggil runDownload sudah memanggilnya dulu untuk preset Range.
        // Koneksi sudah terdaftar di atas: kegagalan menyelaraskan
        // partial wajib melepasnya lagi, bukan meninggalkannya di
        // activeConns tanpa pemilik (issue #2450).
        var downloaded = try {
            prepareResumeOffset(item, saver)
        } catch (e: Exception) {
            runCatching { conn.disconnect() }
            untrackConnection(item.id, conn)
            throw e
        }
        // Kepemilikan soket di ujung alur (issue #1447): hanya badan yang
        // teronsumsi PENUH (loop berakhir di read == -1) yang soketnya
        // boleh kembali ke pool keep-alive — input yang ditutup di
        // finally loop mengembalikannya. Badan terpotong (galat, batal,
        // atau budget Content-Range habis lebih dulu) wajib disconnect
        // seperti pola #1243, kalau tidak byte sisa respons meracuni
        // pemakai soket berikutnya. Pemanggil tidak lagi disconnect.
        var bodyFullyConsumed = false
        try {
        // JANGAN setRequestProperty di sini: koneksi dari
        // openAuthenticatedConnection sudah connected (responseCode dibaca
        // untuk deteksi redirect) dan itu melempar IllegalStateException.
        // Header Range resume sudah di-preset sebelum connect.
        conn.connect()

        val code = conn.responseCode
        // Hanya 200/206 yang mengirim badan berkas (issue #2497):
        // 2xx lain (204 tanpa badan, 201/202 halaman proksi) ditolak
        // SEBELUM partial disentuh, agar resume tak hancur dan berkas
        // kosong/kecil tak diterbitkan COMPLETED.
        if (!isSingleStreamBodyCode(code)) throw IOException("HTTP $code")

        // Klaim atomik (issue #1955): nama diklaim + dicatat di daftar
        // dalam satu kunci — resolver unduhan lain melihatnya terpakai.
        val resolvedName = claimUniqueFileName(item.id, resolveFinalName(item, headersOf(conn)))
        if (resolvedName != fileName) {
            val newPartial = saver.partialFile(item, resolvedName)
            val keepOld = downloaded > 0 && partialFile.exists()
            // Rename gagal sementara byte lama ada: batalkan klaim dan
            // pertahankan nama lama agar byte tetap nyambung ke file yang
            // benar (tanpa ini: file lama yatim + retry mengunduh ulang
            // penuh dari nol). Bila nama lama sudah diklaim item lain
            // selama klaim, pertahankan nama klaim dan mulai dari nol di
            // partial baru — partial lama jadi yatim, tanpa byte tercampur
            // (vonis 206 di bawah menggagalkan resume yang tak cocok).
            // Rename .part lewat renameRegularFile (issue #2128,
            // residu #2111): renameTo polos memindahkan symlink yang
            // ditanam di path .part lama ke nama baru — helper ini
            // mencegat symlink sumber (lstat) dan memverifikasi target
            // sesudah rename, lalu membatalkan pindahan bila yang
            // dipindah ternyata tautan.
            if (keepOld && !saver.renameRegularFile(partialFile, newPartial)) {
                val settled = settleClaimedFileName(item.id, fileName, resolvedName)
                if (settled == fileName) {
                    App.logEvent("DOWNLOAD ${item.fileName}: keeping partial name (rename failed)")
                } else {
                    partialFile = newPartial
                    downloaded = 0
                    fileName = resolvedName
                    App.logEvent(
                        "DOWNLOAD ${item.fileName}: keeping claimed name " +
                            "(rename failed, old name taken)"
                    )
                }
            } else {
                if (!keepOld) partialFile.delete()
                partialFile = newPartial
                fileName = resolvedName
            }
        }
        // Periksa ulang panjang partial TUJUAN (issue #1628):
        // prepareResumeOffset di atas hanya menyelaraskan partial LAMA.
        // Sesudah rename/pindah nama, tujuan bisa berupa berkas yatim
        // dari item lain (atau sisa attempt yang crash antara rename dan
        // updateItem): byte yatim itu BUKAN prefix kita. Tanpa cek ini,
        // FileOutputStream(..., append) di bawah menempelkan unduhan baru
        // di belakang byte yatim sementara penghitung `downloaded` dan
        // verifySize tak melihatnya — berkas final berawalan sampah lolos
        // COMPLETED. Vonis sama seperti partial lama (resumeAction):
        // catatan 0 + yatim N byte = RESTART (yatim dibuang); tujuan
        // lebih panjang dari catatan = pangkas; sama = lanjut.
        // renameTo POSIX yang menimpa tujuan membuat cek ini no-op
        // (KEEP) pada jalur rename-sukses — ia hanya menggigit saat
        // tujuan memang bukan berkas kita.
        downloaded = alignPartialToRecord(partialFile, downloaded)

        val lengthHeader = contentLength(conn)
        var total = if (lengthHeader > 0) lengthHeader else 0L
        var rangeBudget: Long? = null
        if (code == 206) {
            // Verifikasi server benar-benar melanjutkan dari posisi kita.
            // 206 tanpa Content-Range tak bisa diverifikasi (issue #1603):
            // badan bisa isi penuh dari byte 0 atau sisa — menempelkannya
            // ke partial mengkorup berkas. Tolak seperti CR malformed.
            val cr = conn.getHeaderField("Content-Range")
            val actualStart = parseContentRangeStart(cr)
            if (actualStart == null) {
                throw IOException(
                    if (cr == null) "206 without Content-Range"
                    else "Malformed Content-Range: $cr"
                )
            }
            if (actualStart != null && actualStart != downloaded) {
                throw IOException("Server resumed from byte $actualStart, not $downloaded")
            }
            val crTotal = cr?.substringAfter('/')?.trim()?.toLongOrNull()?.takeIf { it > 0 }
            total = crTotal ?: (total + downloaded)
            rangeBudget = singleStreamRangeBudget(code, crTotal, downloaded)
        }
        // Server tidak mendukung resume (minta lanjut, dikirim dari
        // awal): progres terpaksa dibuang, tetapi pemotongan partial
        // DITUNDA sampai cek ruang tujuan di bawah lolos (issue
        // #2987). Urutan lama memotong partial lebih dulu, jadi
        // vonis "Not enough storage" membuang progres resume
        // permanen padahal attempt tak menulis satu byte pun —
        // sesudah ruang dilegakan resume lama tak lagi mungkin.
        val restartFromZero = code != 206 && downloaded > 0
        // Resume 206: byte terunduh sudah di disk, jadi yang dibutuhkan hanya
        // sisanya (total penuh menolak resume besar yang sebenarnya muat).
        val needBytes = if (code == 206) (total - downloaded).coerceAtLeast(0) else total
        if (needBytes > 0) {
            // Sekali baca untuk vonis + pesan (issue #1436): dua panggilan
            // terpisah bisa berbeda nilai di antaranya sehingga pesan
            // menyangkal vonisnya sendiri.
            val destFree = saver.destinationFreeBytes(item.folderPath)
            if (destFree < needBytes) {
                throw IOException(
                    "Not enough storage: need ${Formats.bytes(needBytes)}, " +
                        "available ${Formats.bytes(destFree)}"
                )
            }
        }
        if (restartFromZero && needBytes == 0L) {
            // Residu cek ruang di atas (issue #3045): respons chunked
            // tanpa Content-Length memberi needBytes 0 sehingga cek
            // dilewati dan partial dipotong, baru plafon byte menilai
            // volume tujuan di bawah cadangan dan attempt langsung
            // gagal — progres resume terbuang permanen. Vonis ruang
            // tujuan terhadap cadangan SEBELUM memotong; pemotongan
            // sevolume membebaskan byte partial itu sendiri, jadi
            // hanya tujuan beda volume yang sempit yang memblokir.
            val destBuckets = publishAggregateBuckets(
                item.folderPath, item.destination,
                StoragePrefs.getTextFolder(context)
            )
            val partialBucket = aggregateVolumeKey(
                partialFile.absoluteFile.parent ?: ""
            )
            val destFree = publishDestinationFreeBytes(saver, item)
                ?: saver.destinationFreeBytesOrNull(item.folderPath)
            if (restartChunkedBlocked(
                    destFree, downloaded, MIN_FREE_BYTES,
                    sameVolume = partialBucket in destBuckets
                )
            ) {
                throw IOException(
                    "Storage almost full at destination " +
                        "(${Formats.bytes(destFree ?: 0L)} free) — " +
                        "partial kept for resume"
                )
            }
        }
        if (restartFromZero) {
            // Catat eksplisit agar tidak terlihat seperti "download
            // ulang misterius" di log.
            App.logEvent(
                "DOWNLOAD ${item.fileName}: server does not support resume " +
                    "(HTTP $code, ignoring Range) — restarting from zero, " +
                    "${Formats.bytes(downloaded)} discarded"
            )
            downloaded = 0
            // Kosongkan TANPA mengikuti symlink (#1921): writeBytes
            // polos memotong TARGET tautan jadi 0 byte. Buka
            // O_TRUNC|O_NOFOLLOW lalu tutup — penolakan atomik bila
            // .part ternyata tautan.
            openPartNoFollowOutput(partialFile, false).use { }
            // throttle.reset(downloaded) di bawah memakai nilai 0 ini,
            // jadi baseline batas kecepatan ikut benar setelah fallback.
        }

        // Plafon byte attempt ini (issue #2666): cek pra-unduh di
        // atas hanya menilai klaim total, sedangkan loop dulu
        // menulis tanpa batas (200/chunked tanpa rangeBudget)
        // sampai penjaga berkala 1 detik menyadari ruang habis —
        // koneksi cepat bisa melewati cadangan ratusan MB.
        // Snapshot ruang tersempit volume partial+tujuan dikurangi
        // cadangan menjadi plafon tulis per-baca; klaim yang sah
        // tetap boleh ditulis penuh walau ruang sempit (cap tak
        // pernah di bawah needBytes). Baca ruang gagal total =
        // tanpa plafon snapshot, penjaga berkala tetap jalan.
        val freeAtStart = listOfNotNull(
            saver.partialFreeBytesOrNullMemoized(item),
            saver.destinationFreeBytesOrNull(item.folderPath)
        ).minOrNull()
        val byteCap = singleStreamByteCap(freeAtStart, needBytes, MIN_FREE_BYTES)
        var writtenThisAttempt = 0L
        throttle.reset(downloaded)
        val input = conn.inputStream
        // Tulis TANPA mengikuti symlink (#1921): FileOutputStream polos
        // menempelkan byte ke TARGET tautan. O_APPEND|O_NOFOLLOW atomik.
        val output = BufferedOutputStream(openPartNoFollowOutput(partialFile, true), BUFFER_SIZE)
        val buffer = ByteArray(BUFFER_SIZE)
        var lastNotify = 0L
        var iters = 0
        var zeroStreak = 0
        try {
            while (true) {
                val read = input.read(buffer)
                if (read == -1) {
                    bodyFullyConsumed = true
                    break
                }
                // Guard zero-read seperti downloadSegment di atas.
                if (read == 0) {
                    if (++zeroStreak >= MAX_ZERO_READS) {
                        throw IOException("Connection stalled (zero reads) — retrying")
                    }
                    continue
                }
                zeroStreak = 0
                // Resume 206 bertotal Content-Range otoritatif: pangkas
                // tulis ke sisa rentang dan berhenti bersih saat rentang
                // habis — byte ekstra server tak boleh menempel ke berkas
                // final (issue #1369). Tanpa budget (klaim Content-Length)
                // tulis penuh seperti sebelumnya.
                val budget = rangeBudget
                val toWrite = if (budget == null) read else cappedSegmentWrite(read, budget)
                // Plafon snapshot per-baca (issue #2666): chunk yang
                // melewati plafon tak ditulis sama sekali, partial
                // dipertahankan untuk resume sesudah ruang lega.
                if (byteCap != null && writtenThisAttempt > byteCap - toWrite) {
                    throw IOException(
                        "Storage almost full (single-stream cap " +
                            "${Formats.bytes(byteCap)} reached)"
                    )
                }
                writtenThisAttempt += toWrite
                output.write(buffer, 0, toWrite)
                noteAggregateWritten(
                    aggregateVolumeKey(partialFile.absoluteFile.parent ?: ""),
                    toWrite.toLong()
                ) { saver.partialFreeBytesOrNull(item) }
                downloaded += toWrite
                if (budget != null) {
                    rangeBudget = budget - toWrite
                    if (rangeBudget <= 0L) break
                }
                throttle.sleepIfNeeded { downloaded }
                // Cek jam tiap 8 chunk (512KB): baca jam per iterasi boros.
                if ((iters++ and 7) != 0) continue
                val now = monotonicNow()
                // Progres di-throttle 1x/detik: salinan daftar + emisi StateFlow
                // (ke UI, notifikasi, SSE) tidak perlu 2x/detik — hemat CPU/GC
                // saat banyak download paralel, UI tetap terasa halus.
                if (now - lastNotify >= 1000) {
                    lastNotify = now
                    coroutineContext.ensureActive()
                    // Penjaga ruang berjalan (issue #781): jalur single-stream
                    // dulunya satu-satunya jalur streaming tanpa anggaran —
                    // respons chunked melewati cek pra-unduh (total=0) dan
                    // overrun ditoleransi verifySize, jadi loop menulis
                    // sampai disk benar-benar habis. Pola pra-terbang:
                    // berhenti begitu ruang volume partial menyentuh cadangan.
                    // freeBytesOrNull (issue #810): kegagalan StatFs
                    // sesaat tak boleh terbaca ruang 0 — unduhan sehat
                    // bisa dibatalkan palsu 'Storage almost full'.
                    // Baca gagal = lewati cek tick ini; kesalahan tulis
                    // sungguhan tetap muncul dari jalur tulisnya sendiri.
                    // Varian memo ±1 detik (issue #1458): vonis ruang
                    // dalam jendela singkat dipakai bersama antar item.
                    // Volume partial item ini (fitur .part folder
                    // tujuan), bukan selalu volume internal.
                    val freeNow = saver.partialFreeBytesOrNullMemoized(item)
                    if (freeNow != null && freeNow < MIN_FREE_BYTES) {
                        throw IOException("Storage almost full (free ${Formats.bytes(freeNow)})")
                    }
                    val (speed, eta) = speedTracker.sample(item.id, downloaded, total)
                    health.check(now, downloaded, total, speed)
                    // Progress tick: updateItem buat copy baru supaya StateFlow
                    // emit ke UI & SSE (in-place mutation tanpa copy tidak
                    // trigger emission karena StateFlow pakai equals-based dedup).
                    updateItem(item.id, persist = false) {
                        if (!isProgressTickState(it.state)) it else it.copy(
                            state = DownloadState.DOWNLOADING,
                            bytesDownloaded = downloaded,
                            totalBytes = total,
                            speedBps = speed,
                            etaSeconds = eta
                        )
                    }
                }
            }
            output.flush()
            coroutineContext.ensureActive()
        } finally {
            runCatching { input.close() }
            runCatching { output.close() }
        }

        finishSingle(item, saver, partialFile, fileName, downloaded, total, cappedEtag(conn.getHeaderField("ETag")).orEmpty())
        } catch (e: IOException) {
            if (!coroutineContext.isActive) throw CancellationException()
            throw e
        } finally {
            if (!bodyFullyConsumed) runCatching { conn.disconnect() }
            untrackConnection(item.id, conn)
        }
    }


    /** Finalisasi unduhan single-stream: verifikasi ukuran -> terbitkan ->
     *  checksum -> tandai COMPLETED. Dipakai runSingle sesudah streaming dan
     *  jalur berkas-sudah-utuh issue #650 (parsial lengkap dari catatan:
     *  koneksi dilewati agar server tak menjawab 416 yang divonis FAILED
     *  terminal oleh penangan Range-reject). */
    private suspend fun finishSingle(
        item: DownloadItem,
        saver: FileSaver,
        partialFile: File,
        fileName: String,
        downloaded: Long,
        total: Long,
        serverEtag: String
    ) {
        ensureItemPresent(item.id, namePartial = true, partialFile)
        verifySize(item.id, downloaded, total, fileName, partialFile.length())

        val (published, finalName) = publishCommitOrganize(item, saver, partialFile, fileName)
        completePublished(item, published, afterPersist = {
            App.logEvent("DOWNLOAD COMPLETED: $finalName (${Formats.bytes(downloaded)})")
        }) {
            it.copy(
                state = DownloadState.COMPLETED,
                fileName = published.fileName ?: finalName,
                bytesDownloaded = downloaded,
                totalBytes = if (total > 0) total else downloaded,
                contentUri = published.contentUri,
                filePath = published.filePath,
                // Rencana segmen basi dibuang (issue #1852): fallback
                // Range -> single-stream menyelesaikan unduhan tanpa
                // segmen, jadi item COMPLETED tidak boleh menyimpan
                // rencana segmen lama yang jumlah downloaded-nya tak
                // sama dengan byte/total final single-stream (ekor
                // runSegmented yang sukses sudah membersihkannya).
                segments = emptyList(),
                autoResume = false,
                speedBps = 0,
                etaSeconds = 0,
                // Respons akhir tanpa ETag tidak menghapus etag yang
                // sudah terstempel probe (issue #573): monitor perubahan
                // berbasis etag buta untuk item yang etag-nya terhapus.
                etag = serverEtag.ifBlank { it.etag },
                publishedToFallback = published.fellBack,
                finishedAt = System.currentTimeMillis()
            )
        }
    }

    /** Siapkan berkas tunggal pra-alokasi untuk jalur segmen (issue #1427)
     *  dan kembalikan segmen yang catatannya mungkin terkoreksi:
     *  - Part warisan per-segmen (`.part.<idx>`, model pra-#1427) dimigrasi
     *    sekali: byte tiap part disalin ke offset segmennya di berkas
     *    tunggal, catatan segmen yang melebihi isi part dipangkas ke isi
     *    part (pola truncate-to-record lama), lalu part dihapus.
     *  - Ada catatan progres tetapi berkas tunggal hilang atau panjangnya
     *    tak sama dengan total: isi berkas tak bisa dipercaya per-wilayah,
     *    jadi catatan di-nol-kan dan berkas dibuat ulang — menerbitkan
     *    berkas berlubang (nol pra-alokasi) berstatus COMPLETED jauh lebih
     *    buruk daripada mengulang unduhan.
     *  - Panjang berkas selalu dinormalkan ke total (setLength) agar
     *    berkas yang diterbitkan persis sebesar total, sama seperti hasil
     *    merge lama. */
    private fun prepareSegmentedFile(
        id: String,
        fileName: String,
        segments: List<DownloadSegment>,
        total: Long,
        saver: FileSaver
    ): List<DownloadSegment> {
        // Lokasi .part sadar-item (fitur .part folder tujuan): item
        // dicari dari id karena fungsi ini hanya menerima id + nama;
        // tak ditemukan (tak seharusnya terjadi) jatuh ke partial
        // internal bernama polos.
        val owner = _items.value.find { it.id == id }
        fun partFile(segment: Int? = null): File =
            if (owner != null) saver.partialFile(owner, fileName, segment)
            else saver.partialFile(fileName, segment)
        val unified = partFile()
        // .part tunggal ditanam sebagai symlink (#1921): hapus TAUTANNYA
        // saja (target tak tersentuh) lalu lanjut seperti berkas hilang
        // — cabang di bawah menol-kan catatan progres karena byte lama
        // memang tak ada, dan pra-alokasi membuatnya ulang. Tanpa ini
        // RAF di bawah mengikuti tautan.
        if (isPlantedSymlink(unified)) runCatching { unified.delete() }
        val segTotal = segments.maxOfOrNull { it.end }?.let { end ->
            if (end == Long.MAX_VALUE) total else end + 1
        } ?: total
        val effectiveTotal = maxOf(total, segTotal)
        // Bukti migrasi pernah jalan (issue #3048): berkas tunggal
        // SUDAH berukuran effectiveTotal sebelum cabang migrasi
        // mempra-alokasinya — byte segmen sehat sudah di dalamnya.
        val unifiedSizedBefore = unified.isFile && effectiveTotal > 0 &&
            unified.length() == effectiveTotal
        if (segments.any { partFile(it.index).isFile }) {
            var result = segments
            openNoFollowRandomAccess(unified).use { raf ->
                if (effectiveTotal > 0) raf.setLength(effectiveTotal)
                result = segments.map { seg ->
                    val part = partFile(seg.index)
                    // Part hilang (dihapus di luar aplikasi): byte segmen
                    // ini TIDAK pernah disalin ke berkas tunggal, jadi
                    // catatan downloaded-nya tak bisa dipercaya — nol-kan
                    // agar segmen diunduh ulang, jangan diterbitkan sebagai
                    // lubang nol berstatus COMPLETED (issue #1759).
                    // Part warisan yang ternyata symlink (#1921):
                    // isFile mengikuti tautan — tanpa penjaga, baca
                    // part-nya akan menyalin isi TARGET ke berkas
                    // tunggal. Perlakukan seperti part hilang: segmen
                    // diunduh ulang, jangan terbitkan byte asing.
                    // Cek ini hanya jalan pintas: tautan yang ditanam
                    // sesudah cek tetap ditolak bukaan atomik di bawah
                    // (issue #1959).
                    // Part hilang sesudah migrasi pertama (issue
                    // #3048): part segmen sehat sudah dihapus migrasi
                    // sebelumnya dan byte-nya ada di berkas tunggal,
                    // tetapi satu part symlink/tak terbuka membuat
                    // cabang ini jalan lagi tiap attempt dan menolkan
                    // segmen sehat itu selamanya. Segmen tanpa part
                    // mempertahankan catatannya bila berkas tunggal
                    // terbukti sudah berukuran penuh; part symlink
                    // tetap dinolkan (byte-nya tak pernah disalin).
                    if (!part.isFile) {
                        return@map seg.copy(
                            downloaded = legacyMissingPartDownloaded(
                                seg.downloaded, unifiedSizedBefore
                            )
                        )
                    }
                    if (isPlantedSymlink(part)) return@map seg.copy(downloaded = 0L)
                    val keep = segmentResumeBytes(
                        seg.downloaded, part.length(), segmentLength(seg.start, seg.end)
                    )
                    // Salinan terputus dini (issue #1853): bila stream
                    // part putus sebelum keep tercapai, hanya byte yang
                    // benar-benar tersalin yang dicatat — bukan keep
                    // penuh — supaya catatan segmen tak mengklaim byte
                    // yang sebenarnya masih nol pra-alokasi.
                    var copied = 0L
                    if (keep > 0) {
                        raf.seek(seg.start)
                        // Migrasi part warisan membaca via inputStream()
                        // polos (issue #1959): cek isPlantedSymlink di
                        // atas meninggalkan jendela TOCTOU — tautan yang
                        // ditanam di antara cek dan buka membuat isi
                        // TARGET tersalin ke berkas tunggal. Bukaan
                        // atomik openNoFollowInput (O_RDONLY|O_NOFOLLOW,
                        // #1945) menolak tautan itu dengan ELOOP;
                        // perlakukan seperti part hilang — segmen diunduh
                        // ulang, jangan salin byte asing, dan jangan
                        // hapus part-nya (tautan yang ditanam bukan
                        // milik kita).
                        val opened = runCatching { openNoFollowInput(part) }.getOrNull()
                            ?: return@map seg.copy(downloaded = 0L)
                        opened.use { input ->
                            copied = copyLegacyPartBytes(input, raf, keep, ByteArray(BUFFER_SIZE))
                        }
                    }
                    runCatching { part.delete() }
                    if (copied != seg.downloaded) seg.copy(downloaded = copied) else seg
                }
            }
            if (result != segments) {
                val corrected = result
                updateItem(id) {
                    it.copy(
                        segments = corrected,
                        bytesDownloaded = corrected.sumOf { s -> s.downloaded }
                    )
                }
            }
            return result
        }
        var result = segments
        val recorded = segments.sumOf { it.downloaded }
        if (recorded > 0 &&
            (!unified.isFile || (effectiveTotal > 0 && unified.length() != effectiveTotal))
        ) {
            result = segments.map { it.copy(downloaded = 0L) }
            val zeroed = result
            updateItem(id) {
                it.copy(segments = zeroed, bytesDownloaded = 0, speedBps = 0, etaSeconds = 0)
            }
            runCatching { unified.delete() }
        }
        if (effectiveTotal > 0 && (!unified.isFile || unified.length() != effectiveTotal)) {
            openNoFollowRandomAccess(unified).use { it.setLength(effectiveTotal) }
        }
        return result
    }

    private suspend fun runSegmented(
        item: DownloadItem,
        saver: FileSaver,
        throttle: SpeedThrottle,
        total: Long,
        headers: ServerHeaders?,
        capturedAttemptUrl: String? = null
    ) {
        coroutineContext.ensureActive()
        var fileName = item.fileName
        var segments = item.segments
        if (segments.isNotEmpty() && total > 0 && !isSegmentPartitionValid(segments, total)) {
            // Partisi segmen tak menutupi [0, total) utuh (issue #1608):
            // gap/tumpang-tindih/ujung salah dari rencana tersimpan (blob
            // korup/migrasi) — byte lama tak bisa dipercaya posisinya dan
            // lubang akan terbit sebagai nol pra-alokasi berstatus
            // COMPLETED. Buang partial + rencana, buat ulang dari total.
            App.logEvent(
                "DOWNLOAD ${item.fileName}: segment partition invalid for total " +
                    "${Formats.bytes(total)} — discarding resume"
            )
            saver.deletePartialFiles(item)
            updateItem(item.id) {
                it.copy(segments = emptyList(), bytesDownloaded = 0, totalBytes = 0, speedBps = 0, etaSeconds = 0)
            }
            segments = emptyList()
        }
        if (segments.isEmpty()) {
            // Klaim atomik (issue #1955): seperti runSingle — nama
            // dicatat sebelum segmen dibuat, jadi unduhan bersamaan
            // tak bisa resolve ke nama yang sama.
            fileName = claimUniqueFileName(item.id, resolveFinalName(item, headers))
            segments = createSegments(total)
            if (total > 0) {
                // Sekali baca untuk vonis + pesan (issue #1436).
                val destFree = saver.destinationFreeBytes(item.folderPath)
                if (destFree < total) {
                    throw IOException(
                        "Not enough storage: need ${Formats.bytes(total)}, " +
                            "available ${Formats.bytes(destFree)}"
                    )
                }
            }
            updateItem(item.id) {
                it.copy(
                    fileName = fileName,
                    totalBytes = total,
                    segments = segments,
                    bytesDownloaded = 0,
                    speedBps = 0,
                    etaSeconds = 0
                )
            }
        }

        // Normalisasi rencana warisan (issue #1740): segmen terakhir
        // ber-end Long.MAX_VALUE / melewati total dijepit ke total - 1
        // sebelum dipakai mengunduh, dan koreksinya dipersist agar
        // resume berikutnya memakai rencana yang sudah waras. Rencana
        // segar dari createSegments memang sudah persis total sehingga
        // langkah ini no-op untuknya.
        val clamped = clampSegmentEndsToTotal(segments, total)
        if (clamped != segments) {
            segments = clamped
            updateItem(item.id) {
                it.copy(
                    segments = clamped,
                    bytesDownloaded = clamped.sumOf { s -> s.downloaded }
                )
            }
        }

        // Berkas tunggal pra-alokasi (issue #1427): semua segmen menulis
        // pada offset absolutnya di SATU berkas .part — tak ada lagi
        // berkas per-segmen + merge salinan-penuh di garis finis.
        // Persiapan memvalidasi keadaan di disk (dan memigrasi part
        // warisan pra-#1427) sebelum segmen diluncurkan; catatan segmen
        // bisa terkoreksi olehnya.
        segments = prepareSegmentedFile(item.id, fileName, segments, total, saver)

        // Sisa penyangga/flush dari percobaan sebelumnya dibuang: segmen baru
        // menulis ulang dari state item saat ini (nilai basi tidak boleh
        // menimpa progres percobaan baru).
        clearSegProgress(item.id)
        val initialDone = segments.sumOf { it.downloaded }
        resetThrottleTotal(item.id, initialDone)
        throttle.reset(initialDone)
        try {
            coroutineScope {
                segments.forEach { seg ->
                    launch {
                        downloadSegment(
                            item.id, fileName, seg, saver, throttle,
                            item.url, capturedAttemptUrl, total
                        )
                    }
                }
            }
        } catch (e: IOException) {
            if (isRangeRejectError(e.message)) {
                // Siram progres segmen tertunda DULU (issue #1625):
                // byte per-chunk hanya masuk penyangga segProgress dan
                // diterbitkan ke item.segments oleh job flush 500 ms —
                // keptBytes dari item.segments bisa tertinggal ~0,5–1,5
                // dtk dari byte yang sudah di disk. Bila penolakan Range
                // mendarat sebelum flush pertama, keptBytes == 0 lalu
                // vonis "server memang tak dukung Range" salah: semua
                // partial dihapus + unduh ulang penuh, padahal refresh
                // URL segar + resume adalah jalur yang benar. Flush ini
                // sinkron dan monoton (tak pernah memundurkan progres),
                // jadi vonis di bawah memakai byte yang benar-benar ada.
                // Bila state sudah bukan DOWNLOADING (jeda/batal
                // bersamaan) flush dilewati dan vonis memakai nilai lama
                // — sama seperti sebelum perbaikan, tanpa regresi.
                flushSegmentProgress(item.id)
                val current = _items.value.find { it.id == item.id }
                val keptBytes = (current?.segments ?: item.segments).sumOf { it.downloaded }
                if (shouldKeepPartialOnRangeReject(keptBytes)) {
                    // URL ini sebelumnya MELAYANI Range (progres sudah masuk)
                    // lalu tiba-tiba menolak — ciri khas signed CDN URL yang
                    // kedaluwarsa di tengah jalan (kasus nyata: xvideos-cdn77,
                    // 60,8/61,1 MB masuk lalu size-mismatch → retry 6 detik
                    // kemudian kena HTTP 200). Coba re-extract URL segar lalu
                    // resume dari progres yang ada.
                    rememberFailedUrl(item.id, item.url)
                    val fresh = refreshExpiredCdnUrl(item.id)
                    // Item bisa dijeda/dihapus selama refresh URL
                    // yang lama (issue #2283): jangan lanjut ke
                    // retry/fallback melawan perintah user.
                    coroutineContext.ensureActive()
                    val sesudahRefresh = _items.value.find { it.id == item.id }
                    if (sesudahRefresh == null ||
                        sesudahRefresh.state != DownloadState.DOWNLOADING
                    ) {
                        throw CancellationException(
                            "item paused/removed during URL refresh"
                        )
                    }
                    if (fresh != null) {
                        App.logEvent(
                            "DOWNLOAD ${item.fileName}: link expired, refreshed URL — " +
                                "resuming from ${Formats.bytes(keptBytes)}"
                        )
                        updateItem(item.id) { it.copy(url = fresh) }
                        // Pesan ini SENGAJA tidak match isRangeRejectError agar
                        // handleFailure memberi retry ke URL segar, bukan FAILED.
                        throw IOException(
                            "Server stopped supporting Range (link may have expired) — " +
                                "retrying resume from ${Formats.bytes(keptBytes)}"
                        )
                    }
                    // Tidak ada URL segar (bukan link kedaluwarsa atau re-extract
                    // menghasilkan URL yang sama, mis. CDN transien HTTP 501):
                    // mengulang Range hanya gagal lagi, jadi jatuh ke fallback
                    // satu-alur di bawah sebagai upaya terakhir — ekor 99%
                    // tetap selesai walau harus unduh ulang, bukan FAILED.
                    App.logEvent(
                        "DOWNLOAD ${item.fileName}: Range rejected after " +
                            "${Formats.bytes(keptBytes)} (${e.message}) — " +
                            "no fresh URL, re-downloading in one pass"
                    )
                } else {
                    // Tanpa progres sama sekali = server memang tak dukung Range
                    // (mis. proxy transparan ISP): semua percobaan Range akan gagal
                    // selamanya, jadi buang segmen lalu unduh sekali jalan tanpa
                    // Range (partial lama ikut dibuang).
                    rememberFailedUrl(item.id, item.url)
                    App.logEvent(
                        "DOWNLOAD ${item.fileName}: Range rejected (${e.message}), " +
                            "downloading again in one pass"
                    )
                }
                // Koneksi fallback dibuka dan dibuktikan DULU, partial
                // dihapus belakangan (issue #2447): urutan lama menghapus
                // seluruh progres segmen sebelum koneksi fallback terbukti
                // bisa dibuka, jadi kegagalan fallback (DNS, 403, jaringan
                // putus sesaat) menghilangkan semua byte yang sudah
                // terunduh dan retry mulai dari nol. URL-nya pun URL
                // jangkar item, bukan tangkapan probe: tangkapan itulah
                // yang baru saja menolak Range (penyebab tersering tautan
                // CDN kedaluwarsa), sedangkan jangkar me-redirect ke
                // tautan segar. Respons galat bukan eksepsi di
                // openAuthenticatedConnection, jadi vonisnya eksplisit di
                // sini — pesan "HTTP <kode>" yang sama seperti runSingle
                // agar klasifikasi retry/mirror handleFailure tak berubah,
                // tetapi partial tetap utuh untuk retry tersegmen.
                // Wajib lewat koneksi terautentikasi: redirect manual dengan
                // strip kredensial beda-origin + blokir SSRF (seperti jalur
                // utama). openConn mentah mengikuti redirect otomatis sistem
                // dan mengirim ulang Authorization/Cookie ke host asing.
                // UA/Accept/Referer/YouTube-Instagram sudah dipasang di dalam.
                val fallbackConn = openAttemptConnection(
                    item.url,
                    anchorUrl = item.url,
                    method = "GET",
                    username = item.username, password = item.password, headers = item.headers
                )
                val fallbackCode = fallbackConn.responseCode
                val fallbackRangeStart =
                    parseContentRangeStart(fallbackConn.getHeaderField("Content-Range"))
                if (!rangeFallbackAcceptable(fallbackCode, fallbackRangeStart)) {
                    fallbackConn.disconnect()
                    throw IOException("HTTP $fallbackCode")
                }
                // Gerbang terakhir sebelum partial dihapus +
                // fallback jalan (issue #2283): item yang dijeda/
                // dihapus selama refresh/membuka koneksi tak boleh
                // kehilangan partialnya dan diunduh ulang diam-diam.
                try {
                    coroutineContext.ensureActive()
                } catch (e: CancellationException) {
                    fallbackConn.disconnect()
                    throw e
                }
                val sebelumFallback = _items.value.find { it.id == item.id }
                if (sebelumFallback == null ||
                    sebelumFallback.state != DownloadState.DOWNLOADING
                ) {
                    fallbackConn.disconnect()
                    throw CancellationException(
                        "item paused/removed before Range fallback"
                    )
                }
                saver.deletePartialFiles(sebelumFallback)
                updateItem(item.id) {
                    it.copy(
                        segments = emptyList(),
                        bytesDownloaded = 0,
                        speedBps = 0,
                        etaSeconds = 0
                    )
                }
                clearSegProgress(item.id)
                // JANGAN set header/timeout di sini: koneksi sudah connected
                // (setRequestProperty melempar IllegalStateException). Auth,
                // cookie (via CookieHandler global), timeout, dan UA sudah
                // dipasang di dalam openAuthenticatedConnection; kredensial
                // juga sengaja TIDAK dipaksa ulang agar tidak bocor ke host
                // redirect beda-origin.
                // Tanpa disconnect di sini (issue #1447): runSingle
                // yang memutuskan nasib soket dari konsumsi badannya.
                runSingle(item, fallbackConn, saver, throttle)
                return
            }
            throw e
        }

        ensureItemPresent(item.id)
        val current = _items.value.find { it.id == item.id } ?: return
        // Berkas .part tunggal diambil dulu agar verifySize bisa menilai
        // panjang riil di disk (issue #1851), bukan hanya penghitung byte
        // segmen — berkas yang dipotong pihak luar sesudah
        // prepareSegmentedFile memvalidasinya tetap terdeteksi di sini.
        val merged = saver.partialFile(item, fileName)
        verifySize(current.id, current.bytesDownloaded, current.totalBytes, current.fileName, merged.length())

        // Tak ada merge (issue #1427): berkas .part tunggal yang ditulis
        // segmen pada offset absolutnya SUDAH merupakan berkas utuh —
        // terbitkan langsung. Objek File ini persis yang dulu dihasilkan
        // tahap penggabungan, jadi jalur publish/MediaStore/SAF tak berubah.
        ensureItemKept(item.id, namePartial = true, merged)
        val (published, finalName) = publishCommitOrganize(item, saver, merged, fileName)
        completePublished(item, published, afterPersist = {
            clearSegProgress(item.id)
            App.logEvent("DOWNLOAD COMPLETED: $finalName (${Formats.bytes(current.bytesDownloaded)})")
        }) {
            it.copy(
                state = DownloadState.COMPLETED,
                fileName = published.fileName ?: finalName,
                bytesDownloaded = current.bytesDownloaded,
                totalBytes = current.totalBytes,
                contentUri = published.contentUri,
                filePath = published.filePath,
                segments = emptyList(),
                autoResume = false,
                speedBps = 0,
                etaSeconds = 0,
                // Sama seperti runSingle (issue #573): headers null
                // (probe HEAD segmen gagal) tak menghapus etag tersimpan.
                etag = headers?.etag?.takeIf { e -> e.isNotBlank() } ?: it.etag,
                publishedToFallback = published.fellBack,
                finishedAt = System.currentTimeMillis()
            )
        }
    }

    /** Minta URL CDN segar saat link kedaluwarsa di tengah unduhan:
     *  re-extract dari halaman sosial asli (disimpan saat ekstraksi pertama),
     *  lalu validasi ukuran via HEAD supaya resume segmen tidak menggabung
     *  file beda. Kembalikan URL baru bila layak resume, else null. */
    private suspend fun refreshExpiredCdnUrl(id: String): String? {
        val item = _items.value.find { it.id == id } ?: return null
        val original = originalSocialUrls[id] ?: return null
        coroutineContext.ensureActive()
        val result = runCatching { SocialMediaExtractor.extract(original, item.headers) }.getOrNull()
            ?: return null
        // Result ber-audioUrl juga ditolak (issue #545): directUrl-nya
        // stream video-only dari pasangan adaptif (#537) — memakai
        // nya sebagai URL resume polos menggabung segmen progresif
        // awal dengan segmen bisu. Pemanggil jatuh ke fallback
        // satu-alur yang aman.
        if (result.directUrl == item.url || result.audioUrl.isNotEmpty()) return null
        // Validasi URL segar DI trust boundary ini (issue #1607):
        // perlindungan per-jalur ekstraktor bersifat insidental — refresh
        // wajib menegakkannya sendiri sebelum URL dipakai: hanya http(s),
        // bukan loopback/metadata. Host LAN privat sengaja tetap lolos
        // (unduhan NAS); perbandingan host dengan URL lama tak dipaksakan
        // karena host CDN sah berotasi antar subdomain.
        if (!isFreshCdnUrlAllowed(result.directUrl)) return null
        // Validasi HEAD kini selalu jalan (issue #1607): dulu dilewati
        // bila total tak diketahui, sehingga URL segar diterima tanpa
        // pemeriksaan apa pun. Probe memakai anchor autentikasi URL LAMA
        // (item.url): kredensial/header item hanya terkirim ke hop yang
        // se-origin dengan URL lama — tanpa anchor, anchor default adalah
        // URL segar itu sendiri dan Basic auth + Cookie terkirim ke host
        // segar tanpa syarat. Validasi HEAD tak boleh melempar:
        // openAuthenticatedConnection ikut menyambung + membaca
        // responseCode saat redirect, sehingga blip jaringan di sini
        // harus berarti "tak ada URL segar" (jatuh ke fallback satu-alur
        // di pemanggil), bukan meledak keluar dan melewatkan fallback
        // lalu retry-Range berulang sampai FAILED.
        val probe = runCatching {
            openAuthenticatedConnection(
                result.directUrl, method = "HEAD",
                username = item.username, password = item.password, headers = item.headers,
                authAnchorUrl = item.url
            )
        }.getOrNull() ?: return null
        var probeOk = false
        try {
            if (probe.responseCode !in 200..299) return null
            if (!isFreshResumeSizeValid(item.totalBytes, contentLength(probe))) return null
            // ETag: ukuran sama tak menjamin resource sama — bila kedua
            // sisi mengirim ETag dan berbeda, resource berganti; tolak
            // agar resume tak menggabung file beda berukuran sama.
            if (!isFreshResumeEtagValid(item.etag, probe.getHeaderField("ETag"))) return null
            probeOk = true
        } catch (_: Exception) {
            return null
        } finally {
            releaseProbeConnection(probe, probeOk)
        }
        return result.directUrl
    }

    private suspend fun downloadSegment(
        id: String,
        fileName: String,
        segment: DownloadSegment,
        saver: FileSaver,
        throttle: SpeedThrottle,
        attemptOriginUrl: String,
        capturedAttemptUrl: String?,
        plannedTotal: Long
    ) {
        val item = _items.value.find { it.id == id } ?: return
        val partial = saver.partialFile(item, fileName)
        val health = watchdogFor(id, item.speedLimitKbps)
        var downloaded = segment.downloaded
        var lastSegBytes = downloaded
        var lastSegAt = monotonicNow()
        // Resume model berkas tunggal (issue #1427): catatan segmen adalah
        // sumber kebenaran — berkas .part tunggal sudah divalidasi utuh
        // oleh prepareSegmentedFile sebelum segmen diluncurkan (panjang
        // persis total; part warisan termigrasi dan catatannya terpangkas
        // ke isi part). Di sini catatan hanya dipangkas ke rentang segmen
        // (paranoia nilai basi/rusak): menulis ulang byte pada offset yang
        // sama bersifat idempoten karena byte resource yang sama menimpa
        // posisi yang sama, jadi tak ada lagi truncate/buang per segmen.
        val segLen = segmentLength(segment.start, segment.end)
        val clamped = segmentResumeBytes(downloaded, segLen, segLen)
        if (clamped != downloaded) {
            if (clamped < downloaded) addThrottleTotal(id, -(downloaded - clamped))
            downloaded = clamped
            lastSegBytes = downloaded
            updateSegment(id, segment.index, downloaded)
        }
        // Segmen yang sudah utuh dilewati tanpa koneksi (issue #630):
        // memintanya ulang menghasilkan Range tidak valid dan memicu
        // pembuangan seluruh progres oleh penangan penolakan Range.
        // Nilai downloaded di sini sudah direkonsiliasi di atas: catatan
        // yang terpangkas ke 0 membuat segmen tetap diminta ulang secara
        // sah di bawah.
        if (isSegmentComplete(segment.start, segment.end, downloaded)) {
            updateSegment(id, segment.index, downloaded)
            return
        }
        coroutineContext.ensureActive()
        // URL efektif tangkapan probe attempt (issue #1446): dipakai
        // hanya bila URL item belum berubah sejak awal attempt. Jangkar
        // autentikasi mengikuti URL awal koneksi: tangkapan dinilai
        // terhadap origin attempt; URL item yang sudah berganti memakai
        // jangkar dirinya sendiri seperti sebelum #1446.
        val segStartUrl = attemptConnectionUrl(item.url, attemptOriginUrl, capturedAttemptUrl)
        val conn = openAttemptConnection(
            segStartUrl,
            anchorUrl = if (segStartUrl == capturedAttemptUrl) attemptOriginUrl else segStartUrl,
            method = "GET",
            username = item.username,
            password = item.password,
            headers = item.headers
        ) { connection, _, _ ->
            connection.setRequestProperty("Range", "bytes=${segment.start + downloaded}-${segment.end}")
        }
        trackOpenedConnection(id, conn)
        // Aliran respons belum dibuka = galat pra-aliran (issue #1260):
        // badan galat tak pernah dibaca sehingga soket tak bisa dipakai
        // ulang — putus eksplisit di finally (pola #1243), jangan
        // menunggu GC. Sesudah aliran dibuka, penutupan aliran di loop
        // dan untrackConnection yang mengatur.
        var streamOpened = false
        // Kepemilikan soket di ujung alur (issue #1609, pola runSingle
        // #1447): hanya badan yang teronsumsi PENUH (loop berakhir di
        // read == -1) yang soketnya boleh kembali ke pool — keluar lewat
        // lemparan (`capped < read`, macet, ruang habis) menyisakan byte
        // badan dan wajib disconnect di finally, bukan hanya saat
        // `!streamOpened`.
        var segBodyFullyConsumed = false
        try {
            val code = conn.responseCode
            if (code != 206) throw IOException("Server does not support Range (HTTP $code)")
            // Verifikasi server melanjutkan dari offset segmen yang benar
            // (seperti runSingle). 206 tanpa Content-Range DITOLAK
            // (issue #1603): awal tak diketahui, badan tak terverifikasi —
            // offset salah berarti byte korup bila diteruskan.
            val segStart = segment.start + downloaded
            val segCr = conn.getHeaderField("Content-Range")
            if (segCr == null) {
                throw IOException("Segment ${segment.index} 206 without Content-Range")
            }
            val segActual = parseContentRangeStart(segCr)
            if (segActual == null) throw IOException("Malformed Content-Range: $segCr")
            if (segActual != segStart) {
                throw IOException("Segment ${segment.index} resumed from byte $segActual, not $segStart")
            }
            // Ujung respons tak boleh melebihi yang diminta: server yang
            // mengirim di luar Range (body lebih panjang) akan korup bila
            // diserap — loop tulis di bawah dibatasi budget yang sama.
            // Ujung lebih kecil ditoleransi (kekurangan tertangkap cek
            // incomplete lalu retry mengisi sisa).
            val segEnd = segCr?.substringAfter("-")?.substringBefore("/")?.substringBefore(";")
                ?.trim()?.toLongOrNull()
            if (!isSegmentEndAllowed(segEnd, segment.end)) {
                throw IOException("Segment ${segment.index} returned range ending at $segEnd, not ${segment.end}")
            }
            // Total resource pada Content-Range wajib cocok rencana
            // attempt (issue #2863): awal+ujung yang cocok saja tak
            // membuktikan byte berasal dari resource yang sama
            // dengan yang diprobe.
            val segRangeTotal = parseContentRangeTotal(segCr)
            if (!isSegmentRangeTotalAllowed(segRangeTotal, plannedTotal)) {
                throw IOException(
                    "Segment ${segment.index} returned total $segRangeTotal, " +
                        "not planned $plannedTotal"
                )
            }

            val input = conn.inputStream
            streamOpened = true
            // Tulis terposisi pada berkas tunggal (issue #1427): tiap
            // segmen memegang RandomAccessFile sendiri — offset bersifat
            // per-deskriptor sehingga segmen paralel tak saling geser —
            // dan seek sekali ke offset absolut segmen ini. Tulis RAF tak
            // memakai buffer perantara: byte yang terhitung progres sudah
            // di tangan OS, tak pernah mendahului isi berkas.
            val buffer = ByteArray(BUFFER_SIZE)
            var lastNotify = 0L
            var segIters = 0
            var zeroStreak = 0
            // Sisa byte yang boleh ditulis untuk segmen ini; server nakal yang
            // mengabaikan batas akhir Range tak boleh menumpuk byte ekstra ke
            // file parsial (merge korup lolos verifySize yang membolehkan overrun).
            var budget = segmentLength(segment.start, segment.end) - downloaded
            // Konstruksi RAF + seek berada DI DALAM try (issue #1528):
            // sebelumnya keduanya di luar try batin, jadi kegagalannya
            // (FD habis, media tercabut, parsial terhapus bersamaan)
            // keluar tanpa menutup input — soket menggantung karena
            // finally luar melewatkan disconnect (streamOpened sudah
            // true) dan untrackConnection tak memutus jalur normal.
            // output ditugaskan SEBELUM seek agar finally tetap
            // menutupnya bila seek yang gagal.
            var output: RandomAccessFile? = null
            try {
                // Tulis TANPA mengikuti symlink (#1921): .part yang
                // ditanam sebagai symlink sesudah prepareSegmentedFile
                // memvalidasinya akan diikuti RAF polos — tolak sebelum
                // seek/tulis apa pun; retry berikutnya menyembuhkan
                // lewat gerbang prepareSegmentedFile.
                val raf = openNoFollowRandomAccess(partial)
                output = raf
                raf.seek(segment.start + downloaded)
                while (true) {
                    val read = input.read(buffer)
                    if (read == -1) {
                        segBodyFullyConsumed = true
                        break
                    }
                    // Kontrak InputStream membolehkan read() = 0 (bukan EOF):
                    // tanpa guard, socket macet membuat loop busy-spin CPU
                    // sampai watchdog 30 dtk. Gagal cepat agar retry/mirror
                    // segera jalan (pola MAX_ZERO_READS di Streams/HttpBody).
                    if (read == 0) {
                        if (++zeroStreak >= MAX_ZERO_READS) {
                            throw IOException("Segment ${segment.index} connection stalled (zero reads)")
                        }
                        continue
                    }
                    zeroStreak = 0
                    val capped = cappedSegmentWrite(read, budget)
                    if (capped < read) {
                        throw IOException("Segment ${segment.index} exceeded requested range")
                    }
                    raf.write(buffer, 0, capped)
                    noteAggregateWritten(
                        aggregateVolumeKey(partial.absoluteFile.parent ?: ""),
                        capped.toLong()
                    ) { fileSaver.partialFreeBytesOrNull(item) }
                    downloaded += capped
                    budget -= capped
                    val sharedTotal = addThrottleTotal(id, capped.toLong())
                    throttle.sleepIfNeeded { sharedTotal }
                    if ((segIters++ and 7) != 0) continue
                    val now = monotonicNow()
                    if (now - lastNotify >= 1000) {
                        lastNotify = now
                        coroutineContext.ensureActive()
                        val segTotal = segmentLength(segment.start, segment.end)
                        val speed = if (now > lastSegAt) {
                            ((downloaded - lastSegBytes) * 1000L) / (now - lastSegAt)
                        } else 0L
                        lastSegBytes = downloaded
                        lastSegAt = now
                        // Penjaga ruang berjalan yang sama dengan jalur
                        // single-stream (#781): jalur segmen sebelumnya
                        // hanya bertumpu pada pra-cek awal attempt,
                        // sehingga ENOSPC di tengah unduhan tampil
                        // sebagai pesan OS mentah dan volume bisa
                        // terdorong ke 0 byte (issue #926). Baca gagal
                        // (freeBytesOrNull null) = lewati cek tick ini.
                        // Varian memo ±1 detik (issue #1458): hingga 8
                        // segmen item yang sama berbagi satu StatFs.
                        // Volume partial item ini (fitur .part folder
                        // tujuan), bukan selalu volume internal.
                        val freeNow = saver.partialFreeBytesOrNullMemoized(item)
                        if (freeNow != null && freeNow < MIN_FREE_BYTES) {
                            throw IOException(
                                "Storage almost full (free ${Formats.bytes(freeNow)})"
                            )
                        }
                        health.check(now, downloaded, segTotal, speed)
                        // Progres ke penyangga; updateItem nyata dilakukan flush.
                        recordSegmentProgress(id, segment.index, downloaded, item.segments.size)
                    }
                }
                // Tak ada flush: tulis RandomAccessFile langsung ke OS.
                coroutineContext.ensureActive()
            } finally {
                runCatching { input.close() }
                runCatching { output?.close() }
            }
            if (downloaded < segmentLength(segment.start, segment.end)) {
                throw IOException("Segment ${segment.index} incomplete")
            }
            updateSegment(id, segment.index, downloaded)
        } catch (e: IOException) {
            if (!coroutineContext.isActive) throw CancellationException()
            throw e
        } finally {
            if (!streamOpened || !segBodyFullyConsumed) runCatching { conn.disconnect() }
            untrackConnection(id, conn)
        }
    }

    @Synchronized
    private fun updateSegment(id: String, index: Int, downloaded: Long) {
        updateItem(id, persist = false) { item ->
            val segs = item.segments.map { if (it.index == index) it.copy(downloaded = downloaded) else it }
            val totalDone = segs.sumOf { it.downloaded }
            // Sampel kecepatan/ETA maks 1x/detik (EMA + format ETA mahal bila
            // N item aktif x flush 500ms); byte/segmen tetap update tiap flush.
            val nowMs = monotonicNow()
            val prev = lastSpeedSample[id]
            // #2344: segmen yang tuntas bersamaan pause/gagal tetap
            // mencatat byte (bahan resume) tetapi tak boleh menempelkan
            // speed/ETA non-nol ke item yang sudah berhenti.
            val (speed, eta) = if (!isProgressTickState(item.state)) {
                0L to 0L
            } else if (prev != null && nowMs - prev.first < 1000) {
                prev.second
            } else {
                val sampled = speedTracker.sample(id, totalDone, item.totalBytes)
                lastSpeedSample[id] = nowMs to sampled
                sampled
            }
            item.copy(
                segments = segs,
                bytesDownloaded = totalDone,
                speedBps = speed,
                etaSeconds = eta
            )
        }
        scheduleProgressSave()
    }

    /** Tulis progres segmen ke penyangga (tanpa emisi StateFlow). Setiap indeks
     *  hanya ditulis oleh segmen yang sama, jadi aman tanpa kunci tambahan. */
    // segCount diteruskan pemanggil agar hot-path tiap detik tidak memindai
    // _items O(n) hanya untuk tahu ukuran array.
    private fun recordSegmentProgress(id: String, index: Int, downloaded: Long, segCount: Int) {
        if (segCount <= 0 || index < 0 || index >= segCount) return
        // Pembuatan/penggantian array wajib atomik di bawah satu lock yang sama
        // dengan clearSegProgress/flush: tanpa ini remove paralel bisa yatim
        // (tulis ke array yang sudah dibuang) dan baca flush bisa basi
        // (elemen LongArray bukan volatile). Ukuran beda = percobaan baru,
        // ganti array agar indeks tak terbuang diam-diam.
        val arr = synchronized(segProgress) {
            val existing = segProgress[id]
            if (existing == null || existing.length() != segCount) {
                val fresh = java.util.concurrent.atomic.AtomicLongArray(segCount)
                for (i in 0 until segCount) fresh.set(i, -1L)
                segProgress[id] = fresh
                fresh
            } else {
                existing
            }
        }
        if (index >= arr.length()) return
        arr.set(index, downloaded)
        scheduleSegFlush(id)
    }

    /** Jadwalkan penggabungan progres; paling banyak SATU job flush per item
     *  (tick 1 dtk dari banyak segmen tidak menumpuk job). */
    private fun scheduleSegFlush(id: String) {
        if (segFlushJobs.containsKey(id)) return
        // Kunci sempit pada map (bukan synchronized(this)): lock engine global
        // dipakai semua @Synchronized (updateItem/flush) sehingga tiap tick
        // segmen memblokir seluruh engine dan bikin jank saat banyak unduhan.
        synchronized(segFlushJobs) {
            if (segFlushJobs.containsKey(id)) return
            segFlushJobs[id] = scope.launch {
                delay(SEG_FLUSH_INTERVAL_MS)
                // Hapus SEBELUM flush: record yang datang setelah snapshot tapi
                // sebelum remove lama hilang tanpa flush susulan (progress basi
                // sampai tick berikutnya). Hapus dulu agar record susulan
                // menjadwalkan job baru; overlap flush aman (flush @Synchronized).
                segFlushJobs.remove(id)
                runCatching { flushSegmentProgress(id) }
            }
        }
    }

    /** Gabungkan semua progres segmen tertunda menjadi SATU updateItem (satu
     *  salinan daftar + satu emisi StateFlow per interval per item). */
    @Synchronized
    private fun flushSegmentProgress(id: String) {
        // Snapshot di bawah lock agar baca tak balapan dengan tulis segmen/clear.
        val pending = synchronized(segProgress) {
            segProgress[id]?.let { arr -> LongArray(arr.length()) { i -> arr.get(i) } }
        } ?: return
        val current = _items.value.find { it.id == id } ?: return
        // Jangan menimpa item yang sudah pause/gagal/selesai.
        if (current.state != DownloadState.DOWNLOADING) return
        // Monoton WAJIB: buffer adalah snapshot berkala, sedangkan nilai final
        // segmen ditulis langsung oleh updateSegment. Menerapkan snapshot yang
        // lebih kecil dari nilai sekarang memundurkan progres dan membuat
        // verifikasi akhir mengira segmen belum lengkap (unduhan 100% sempat
        // berubah PAUSED). Pola sama seperti overlayProgress di codec.
        val dirty = current.segments.any { seg ->
            seg.index < pending.size && pending[seg.index] > seg.downloaded
        }
        if (!dirty) return
        updateItem(id, persist = false) { item ->
            var totalDone = 0L
            val segs = item.segments.map { seg ->
                val p = if (seg.index < pending.size) pending[seg.index] else -1L
                val next = if (p > seg.downloaded) seg.copy(downloaded = p) else seg
                totalDone += next.downloaded
                next
            }
            // Sampel kecepatan/ETA maks 1x/detik (EMA + format ETA mahal bila
            // N item aktif x flush 500ms); byte/segmen tetap update tiap flush.
            val nowMs = monotonicNow()
            val prev = lastSpeedSample[id]
            val (speed, eta) = if (prev != null && nowMs - prev.first < 1000) {
                prev.second
            } else {
                val sampled = speedTracker.sample(id, totalDone, item.totalBytes)
                lastSpeedSample[id] = nowMs to sampled
                sampled
            }
            item.copy(
                segments = segs,
                bytesDownloaded = totalDone,
                speedBps = speed,
                etaSeconds = eta
            )
        }
        scheduleProgressSave()
    }

    /** Buang penyangga progres + batalkan flush job (download selesai/gagal/
     *  ulang dari awal). Nilai final tetap sudah ditulis via updateSegment. */
    private fun resetThrottleTotal(id: String, value: Long) {
        // Satu lock dengan addThrottleTotal: put polos balapan dengan
        // getOrPut+add paralel sehingga hitungan hilang (over-throttle)
        // atau reset tertimpa counter basi (bypass throttle).
        synchronized(throttleTotals) { throttleTotals[id] = AtomicLong(value) }
    }

    private fun addThrottleTotal(id: String, delta: Long): Long =
        // getOrPut tidak atomik: pembuatan counter + addAndGet wajib satu lock
        // agar reset paralel tidak membuang hitungan (bypass/over-throttle).
        synchronized(throttleTotals) {
            throttleTotals.getOrPut(id) {
                val current = _items.value.find { it.id == id }?.bytesDownloaded ?: 0L
                AtomicLong(current)
            }.addAndGet(delta)
        }

    private fun clearSegProgress(id: String) {
        synchronized(segProgress) { segProgress.remove(id) }
        // Lock sama dengan add/reset: remove polos bisa menghapus setelah
        // add membuat ulang (counter yatim) atau sebelum reset (reset basi).
        synchronized(throttleTotals) { throttleTotals.remove(id) }
        lastSpeedSample.remove(id)
        segFlushJobs.remove(id)?.cancel()
    }

    private fun verifySize(itemId: String, downloaded: Long, total: Long, label: String, actualLength: Long? = null) {
        // total = klaim Content-Length. Underrun sekecil apa pun berarti file
        // terpotong dan tidak boleh dilaporkan COMPLETED (toleransi lama
        // menutupi video korup). Overrun tetap diterima (klaim bisa basi,
        // mis. gzip/proxy) tapi dicatat + diperingatkan ke pengguna
        // (issue #1629): tanpa checksum, kelebihan byte injeksi tak
        // terdeteksi sehingga layak terlihat di luar log.
        if (total > 0 && downloaded < total) {
            throw IOException("Size mismatch: expected $total (Content-Length), received $downloaded")
        }
        // Cek panjang di disk (issue #1851): penghitung byte di atas
        // hanya mencatat apa yang (katanya) ditulis — berkas .part yang
        // dipotong pihak luar sesudah penghitung dicatat tetap lolos
        // bila hanya penghitung yang dinilai. Panjang riil yang lebih
        // pendek dari total menggagalkan finalisasi sama seperti underrun
        // penghitung. Tanpa actualLength (pemanggil lama) cek ini dilewati.
        if (actualLength != null && isFileShortOfTotal(actualLength, total)) {
            throw IOException("Size mismatch: file on disk is $actualLength bytes, expected $total (Content-Length)")
        }
        recordSizeOverrun(itemId, downloaded, total, label)
    }

    /** Catat overrun ukuran ke log + ke item (issue #1629): kelebihan byte
     *  tetap diterima (klaim bisa basi) tetapi kini terlihat pengguna
     *  sebagai peringatan pada item COMPLETED — `error` dirender untuk
     *  COMPLETED di UI native maupun remote — bukan hanya baris log.
     *  Peringatan bersifat sementara: checksum yang cocok mencabutnya
     *  di verifyChecksum; retry berikutnya menghapusnya (error = null). */
    private fun recordSizeOverrun(itemId: String, downloaded: Long, total: Long, label: String) {
        val warning = sizeOverrunWarning(downloaded, total) ?: return
        App.logEvent("SIZE OVERRUN: $label — received $downloaded > claimed $total (kept, no checksum)")
        updateItem(itemId) { it.copy(error = warning) }
    }

    private fun applyAuthHeaders(
        conn: HttpURLConnection,
        username: String,
        password: String,
        headers: String,
        allowBasicAuth: Boolean,
        requestUrl: String
    ) {
        if (username.isNotEmpty() && allowBasicAuth) {
            val raw = "$username:$password"
            val encoded = Base64.encodeToString(raw.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
            conn.setRequestProperty("Authorization", "Basic $encoded")
        }
        // Cookie manual + jar (issue #1957): platform TIDAK pernah
        // menimpa Cookie manual — AOSP OkHeaders.addCookies memakai
        // addHeader (bukan set), dan CookieManager.get mengabaikan
        // header request — tetapi kabel membawa DUA baris Cookie
        // (manual dulu, jar sesudahnya; Http1xStream menulis tiap
        // entri sebagai baris sendiri), melanggar RFC 6265 §5.4.
        // Server yang hanya membaca baris pertama kehilangan cookie
        // jar; yang hanya membaca baris terakhir kehilangan cookie
        // manual (403 varian #1928). Jadi gabungkan cookie jar ke
        // nilai Cookie manual di sini (manual menang bila nama sama,
        // pola #238) — baris pertama kini memuat semuanya. Hanya
        // bila handler default memang jar milik engine; gagal apa
        // pun (URI tak ter-parse, jar kosong) → manual apa adanya,
        // jangan pernah buang cookie manual. Tanpa Cookie manual,
        // jar ditempel eksplisit sesudah loop (di bawah) — dulu jar
        // terkirim otomatis oleh platform, kini get() kosong untuk
        // URI literal sehingga tanpa tempelan ini unduhan sesi tanpa
        // Cookie manual kehilangan cookie jar-nya.
        // Residu #1957 (baris kedua jar saja dari platform) kini
        // tertutup untuk koneksi ter-pin: get() mengembalikan kosong
        // untuk URI literal, jadi satu-satunya baris Cookie adalah
        // yang ditempel eksplisit di sini.
        // (issue #2028): sumber jar BUKAN lagi cookieManager.get
        // atas conn.url — URL itu literal IP hasil pinning dan
        // get() kini mengembalikan kosong untuknya. Jar dibaca
        // lewat jarCookieValuesFor(requestUrl): hostname ASAL yang
        // dinilai (domain + path + skema), jadi cookie sesi
        // a-contoh.com tak pernah ikut ke host lain berbagi IP.
        var jarOnlyCookie: String? = null
        val mergedCookie: String? = runCatching {
            if (java.net.CookieHandler.getDefault() !== cookieManager) null
            else {
                val manual = SocialMediaExtractor.extractCookieValue(headers)
                val jarValues = jarCookieValuesFor(requestUrl)
                jarOnlyCookie = jarValues.firstOrNull()
                if (manual == null) return@runCatching null
                SocialMediaExtractor.mergeJarCookiesIntoManual(manual, jarValues)
            }
        }.getOrNull()
        // Loop tanpa split() — hindari alokasi List<String> per request.
        // (issue #2028): catat apakah baris Cookie benar-benar
        // terpasang — bila Cookie manual dibuang gerbang #2000/CRLF,
        // jar tetap harus ditempel eksplisit sesudah loop (bukan
        // hanya bila tak ada Cookie manual sama sekali).
        var cookieHeaderSet = false
        var start = 0
        while (start <= headers.length) {
            val nl = headers.indexOf('\n', start)
            val end = if (nl >= 0) nl else headers.length
            if (end > start) {
                val line = headers.substring(start, end)
                val idx = line.indexOf(':')
                if (idx > 0) {
                    val key = line.substring(0, idx).trim()
                    val value = line.substring(idx + 1).trim()
                    // Header Authorization tempelan pengguna sama
                    // berbahayanya dengan Basic hasil generate (issue
                    // #1604): jangan kirim lewat plaintext walau
                    // username kosong. Header kustom lain tak berubah.
                    // (issue #2000): gerbang yang sama kini berlaku
                    // untuk SEMUA header kredensial — Cookie tempelan
                    // pengguna sebelumnya lolos tanpa syarat di sini,
                    // padahal #1964 hanya menutup sisi ekstraktor.
                    if (shouldSendCustomHeader(key, allowBasicAuth)) {
                        // Validasi header defensif (issue #1856/#2673):
                        // nama bukan token RFC 9110 atau nilai ber-
                        // kontrol dibuang sebelum setRequestProperty —
                        // jangan mengandalkan platform menolaknya
                        // (lemparan platform menggagalkan seluruh
                        // attempt dan di-retry dengan header sama);
                        // bila platform tak menolak, injeksi tertutup.
                        if (isSafeCustomHeader(key, value)) {
                            // (issue #1957): baris Cookie memakai nilai
                            // gabungan manual+jar; bila nilai gabungan
                            // tak lolos validasi CRLF, pakai nilai
                            // manual mentah (perilaku lama) — jangan
                            // pernah buang Cookie manual gara-gara jar.
                            val effectiveValue =
                                if (key.equals("Cookie", ignoreCase = true) &&
                                    mergedCookie != null &&
                                    isSafeCustomHeader(key, mergedCookie)
                                ) mergedCookie else value
                            if (key.equals("Cookie", ignoreCase = true)) cookieHeaderSet = true
                            conn.setRequestProperty(key, effectiveValue)
                        } else {
                            App.logEvent("HEADER: custom header dropped, invalid name/value")
                        }
                    } else if (key.isNotEmpty()) {
                        // (issue #2000): header kredensial di atas http
                        // polos dibuang sebelum terkirim plaintext —
                        // hanya nama yang dicatat, nilainya tak pernah
                        // masuk log.
                        App.logEvent("HEADER: credential header dropped over plain http: $key")
                    }
                }
            }
            if (nl < 0) break
            start = nl + 1
        }
        // (issue #2028): tanpa baris Cookie terpasang, jar tetap
        // harus terkirim (sesi antar-segmen/probe) — dulu otomatis
        // via platform, kini ditempel eksplisit di sini, ter-scope
        // hostname asal + skema (turun https->http sudah disaring
        // di jarCookieValuesFor). Bila baris Cookie manual terpasang,
        // nilainya sudah gabungan manual+jar di atas. Lolos validasi
        // CRLF seperti header lain.
        val jarOnly = jarOnlyCookie
        if (!cookieHeaderSet && jarOnly != null &&
            isSafeCustomHeader("Cookie", jarOnly)
        ) {
            conn.setRequestProperty("Cookie", jarOnly)
        }
    }

    // Didelegasikan ke SegmentPlanner murni agar mudah diuji (lihat SegmentPlannerTest).
    private fun createSegments(total: Long): List<DownloadSegment> =
        SegmentPlanner.plan(total, StoragePrefs.segmentCount(context))


    /** Hapus file yang baru terpublish bila checksum gagal: tanpa ini file korup
     *  tertinggal di pustaka dan retry membuat duplikat "nama (1)"
     *  via uniqueTargetFile. Penjaga induk (issue #2231) tinggal di
     *  [FileSaver.deletePublished]: hapus filePath hanya bila induk
     *  masih kanonikal terhadap jangkar publish (atau vonis segar pola
     *  #2127 bila tanpa jangkar) — bukan `File(path).delete()` polos. */
    private fun deletePublished(published: FileSaver.PublishResult) {
        fileSaver.deletePublished(published)
    }

    private fun verifyChecksum(
        itemId: String,
        published: FileSaver.PublishResult,
        saver: FileSaver
    ): String? {
        val current = _items.value.find { it.id == itemId } ?: return null
        // Sumber ekspektasi dicatat (issue #1630): checksum yang diketik
        // pengguna = niat eksplisit → mismatch menggagalkan; sidecar di
        // folder tujuan = tanpa provenans → mismatch hanya diperingatkan.
        // Checksum yang DIISI tapi tak bisa di-parse (issue #1679) BUKAN
        // "tanpa checksum": typo satu karakter dulu membuat parseChecksum
        // mengembalikan null, verifyChecksum mengembalikan null, dan
        // unduhan ditandai selesai seolah terverifikasi — tanpa peringatan
        // apa pun (satu-satunya petunjuk: tak ada lencana ✓, yang sama
        // persis dengan unduhan yang memang tanpa checksum). Kini gagal
        // eksplisit SEBELUM sidecar sempat menutupi: niat eksplisit yang
        // cacat tak boleh ditambal ekspektasi tanpa provenans.
        if (isMalformedUserChecksum(current.checksum)) {
            return "Invalid checksum format — expected MD5 (32 hex), SHA-1 (40 hex) or " +
                "SHA-256 (64 hex), optionally labeled (e.g. sha256: <hex>)"
        }
        val userChecksum = parseChecksum(current.checksum)
        val expected = userChecksum ?: saver.sidecarChecksum(
            current.copy(
                contentUri = published.contentUri ?: current.contentUri,
                filePath = published.filePath ?: current.filePath
            )
        ) ?: return null
        val fromSidecar = userChecksum == null
        val (algo, hex) = expected
        val digest = computeDigest(published, algo, saver)
            ?: return "Cannot read file for checksum verification"
        if (!digest.equals(hex, ignoreCase = true)) {
            when (checksumMismatchAction(fromSidecar)) {
                ChecksumMismatchAction.FAIL ->
                    return "Checksum $algo mismatch (expected $hex, got $digest)"
                ChecksumMismatchAction.WARN_AND_KEEP -> {
                    // Sidecar bisa tanaman/basi (siapa pun berakses tulis
                    // ke folder tujuan bisa menanam <nama>.sha256 berisi
                    // hash salah): ekspektasi tanpa provenans tak boleh
                    // menggagalkan permanen unduhan sah — berkas dihapus
                    // + retry + FAILED tiap percobaan. Berkas dipertahankan
                    // dan mismatch diperingatkan ke pengguna (menimpa
                    // peringatan overrun #1629 bila ada — yang ini lebih
                    // spesifik: berkas sempat diperiksa dan tak cocok).
                    App.logEvent(
                        "SIDECAR CHECKSUM MISMATCH: $algo mismatch for ${current.fileName} " +
                            "(expected $hex, got $digest) — file kept, sidecar not trusted"
                    )
                    updateItem(itemId) { it.copy(error = sidecarMismatchWarning(algo)) }
                    return null
                }
            }
        }
        // Checksum cocok = byte terbit terbukti sesuai yang dimaksud
        // penulis checksum — klaim Content-Length yang basi bukan masalah
        // lagi, jadi peringatan overrun #1629 dicabut bila error saat ini
        // memang peringatan itu (error lain tak disentuh).
        updateItem(itemId) {
            if (it.error?.startsWith(SIZE_OVERRUN_WARNING_PREFIX) == true) it.copy(error = null) else it
        }
        // MD5/SHA-1 rentan collision (issue #1605): cocoknya bukan bukti
        // integritas — ketidakcocokan di atas tetap menggagalkan unduhan,
        // tetapi lencana "Checksum verified" hanya untuk SHA-256.
        if (isStrongChecksumAlgo(algo)) {
            // Hex yang terbukti cocok ikut disimpan kanonis bersama
            // lencana (issue #2660): decode blob hanya mempercayai
            // lencana item COMPLETED ber-checksum SHA-256 sah
            // (issue #2597), sedangkan jalur sidecar tak pernah
            // mengisi item.checksum dan corong selesai dulu
            // mengosongkannya — lencana sah selalu hilang sesudah
            // restart. Nilai ini bukti verifikasi, bukan ekspektasi
            // unduhan berikut (penerus monitor tak mewarisinya, #512).
            updateItem(itemId) {
                it.copy(
                    checksumVerified = true,
                    checksum = hex.lowercase(Locale.ROOT)
                )
            }
            flushSave()
        }
        return null
    }

    /** Penjaga commit sesudah verifikasi checksum (issue #881): digest
     *  adalah pembacaan sinkron yang tak terinterupsi pembatalan, dan
     *  verifyChecksum sendiri mengembalikan null (lolos) bila item
     *  sudah hilang saat ia mulai. Bila pengguna menghapus penerus di
     *  jendela itu, commitReplacement tetap memensiunkan pendahulu
     *  yang bagus untuk penerus yang tak lagi diinginkan — versi lama
     *  hilang permanen, melanggar janji #215. Item hilang = hasil
     *  publish dibuang + rollback, persis jalur checksum gagal. */
    private fun ensurePresentForCommit(
        itemId: String,
        published: FileSaver.PublishResult
    ) {
        if (_items.value.none { it.id == itemId }) {
            deletePublished(published)
            rollbackReplacement(itemId)
            throw CancellationException("item $itemId removed during finalize")
        }
    }

    private fun computeDigest(
        published: FileSaver.PublishResult,
        algo: String,
        saver: FileSaver
    ): String? {
        val file = published.filePath?.takeIf { it.isNotEmpty() }?.let { File(it) }
        // Pra-cek jangkar (issue #2231): induk yang sudah ditukar
        // SEBELUM digest dibaca membuat digest itu milik berkas korban
        // — gagal-tertutup sebelum satu byte pun dibaca.
        if (file != null && published.parentCanon != null) {
            val parent = file.parentFile
            if (parent == null || !dirStillCanonical(parent, published.parentCanon)) return null
        }
        val digest = runCatching {
            val input = when {
                // (issue #2231): buka TANPA mengikuti symlink
                // (O_RDONLY|O_NOFOLLOW atomik) — `inputStream()` polos
                // mengikuti tautan ke berkas korban selama jendela
                // digest berdetik-detik; openNoFollowInput menolaknya
                // dengan ELOOP alih-alih menyajikan isi korban.
                file != null -> openNoFollowInput(file)
                !published.contentUri.isNullOrEmpty() ->
                    context.contentResolver.openInputStream(published.contentUri.toUri())
                else -> null
            } ?: return null
            input.use { stream ->
                // SHA-256 streaming via digest per-thread (sekali per file selesai).
                val md = if (algo.equals("SHA-256", ignoreCase = true)) {
                    com.tasirin.httpdownloadmanager.util.sha256Digest()
                } else {
                    MessageDigest.getInstance(algo)
                }
                val buf = ByteArray(BUFFER_SIZE)
                var zeroStreak = 0
                while (true) {
                    val read = stream.read(buf)
                    if (read == -1) break
                    // Guard zero-read (issue #3046), pola loop
                    // streaming lain: provider SAF yang mengembalikan
                    // 0 berulang untuk buffer non-kosong membuat
                    // digest sinkron ini spin tanpa batas menahan
                    // finalisasi. Nol beruntun mencapai plafon =
                    // digest gagal (null lewat runCatching).
                    if (read == 0) {
                        if (digestZeroReadFailed(++zeroStreak, MAX_ZERO_READS)) {
                            throw IOException("digest stalled (zero reads)")
                        }
                        continue
                    }
                    zeroStreak = 0
                    md.update(buf, 0, read)
                }
                Hex.encode(md.digest())
            }
        }.getOrNull() ?: return null
        // Pasca-cek jangkar (issue #2231): digest berkas besar dibaca
        // berdetik-detik, dan O_NOFOLLOW hanya menjaga komponen AKHIR —
        // induk yang ditukar di TENGAH pembacaan membuat byte yang
        // dibaca milik korban. Digest yang dihitung atas induk yang
        // sudah berubah dibuang (pemanggil memperlakukannya sebagai
        // "Cannot read file", lalu deletePublished yang terjaga
        // jangkarnya membuang terbitan tanpa menyentuh korban).
        if (file != null && published.parentCanon != null) {
            val parent = file.parentFile
            if (parent == null || !dirStillCanonical(parent, published.parentCanon)) return null
        }
        return digest
    }

    private fun contentLength(conn: HttpURLConnection): Long {
        return conn.getHeaderField("Content-Length")?.trim()?.toLongOrNull() ?: -1L
    }

    private fun headersOf(conn: HttpURLConnection): ServerHeaders {
        return ServerHeaders(
            contentDisposition = conn.getHeaderField("Content-Disposition"),
            contentType = conn.getHeaderField("Content-Type"),
            // ETag raksasa dibuang di sini (issue #2203): semua
            // penyimpanan etag ke item mengalir lewat headersOf —
            // kecuali pemanggil finishSingle di bawah.
            etag = cappedEtag(conn.getHeaderField("ETag"))
        )
    }

    /** Klaim nama final unik + catat di daftar secara atomik (issue #1955):
     *  unique() terhadap _items.value lalu updateItem() terpisah adalah
     *  check-then-act — dua unduhan yang start bersamaan bisa resolve ke
     *  nama yang sama dan berbagi satu .part (byte tercampur, berkas
     *  campuran berpanjang wajar lolos verifySize). Keduanya berjalan di
     *  sini di dalam monitor yang sama dengan updateItem() (pola #274),
     *  jadi nama yang dikembalikan sudah tercatat dan resolver berikut
     *  melihatnya sebagai terpakai. Dipakai runSingle + runSegmented. */
    @Synchronized
    private fun claimUniqueFileName(itemId: String, candidate: String): String {
        // Pendahulu penerus monitor dikecualikan dari tabrakan
        // (issue #2662, pola admission #199): penerus mengambil
        // alih nama pendahulunya, bukan terbit bersufiks " (1)".
        val resolved = FileNames.unique(candidate) { n ->
            isClaimedNameTaken(_items.value, itemId, n)
        }
        // Nama efektif hasil klaim ikut terdaftar (issue #2929):
        // partial attempt diturunkan dari nama ini, jadi gerbang
        // anti-tabrakan wajib mengenalnya walau item kemudian
        // dihapus dari daftar selagi job masih unwind.
        registerAttemptFileName(itemId, resolved)
        updateItem(itemId) { it.copy(fileName = resolved) }
        return resolved
    }

    /** Batalkan klaim nama sesudah rename partial gagal (issue #1955):
     *  kembalikan nama lama hanya bila masih bebas bagi pengklaim
     *  (pendahulu penerus dikecualikan, issue #2669); bila item ketiga
     *  sudah mengklaimnya selama klaim berjalan, pertahankan nama
     *  klaim — pemanggil wajib mulai dari nol di partial baru
     *  (partial lama jadi yatim, tanpa byte tercampur). */
    @Synchronized
    private fun settleClaimedFileName(itemId: String, oldName: String, claimedName: String): String {
        val settled = settledClaimedName(_items.value, itemId, oldName, claimedName)
        // Nama hasil settle ikut terdaftar (issue #2929), sejajar
        // klaim awalnya.
        registerAttemptFileName(itemId, settled)
        updateItem(itemId) { it.copy(fileName = settled) }
        return settled
    }

    private fun resolveFinalName(item: DownloadItem, headers: ServerHeaders?): String {
        var name = item.fileName
        if (!item.nameIsCustom) {
            val dispositionName = headers?.contentDisposition?.let { contentDispositionName(it) }
            if (!dispositionName.isNullOrBlank()) {
                name = sanitizeFileName(dispositionName)
            }
            if (name.isBlank()) {
                name = guessFileName(item.url)
            }
            val contentType = headers?.contentType?.substringBefore(';')?.trim().orEmpty()
            val ext = MimeTypes.extensionFor(contentType)
            if (ext != null && name.substringAfterLast('.', "").isEmpty() && !name.endsWith('.')) {
                name += ext
            }
            name = sanitizeFileName(name)
        }
        return name.takeIf { it.isNotBlank() } ?: item.fileName
    }

    private fun contentDispositionName(header: String?): String? {
        if (header.isNullOrBlank()) return null
        val star = CONTENT_DISPOSITION_STAR.find(header)
        if (star != null) {
            val value = star.groupValues[1].trim()
            val idx = value.indexOf("''")
            if (idx >= 0) {
                // RFC 5987 (issue #1242): charset dari label nilai,
                // '+' literal — URLDecoder salah untuk keduanya.
                val charsetName = value.substring(0, idx)
                    .ifBlank { "UTF-8" }
                val decoded = decodePercentEncoded(
                    value.substring(idx + 2), charsetName
                )
                if (!decoded.isNullOrBlank()) return decoded
            }
        }
        val plain = CONTENT_DISPOSITION_PLAIN.find(header)
        return plain?.groupValues?.get(1)?.trim()?.takeIf { it.isNotEmpty() }
    }

    private fun sanitizeFileName(name: String): String = FileNames.safe(name)

    private fun ensureServiceRunning() {
        // Badan start tunggal di DownloadService.ensureRunning (#1028):
        // bila foreground service gagal dimulai (mis. pembatasan
        // Android 12+ saat di latar belakang), unduhan tetap dijalankan
        // di proses aplikasi. Kegagalan itu kini ditandai ke pengguna
        // (issue #1631): item yang sedang/akan berjalan dan belum
        // membawa peringatan lain mendapat peringatan sementara — tanpa
        // menimpa peringatan berkas (#1629/#1630). resumeInterrupted()
        // saat aplikasi dibuka tetap menjadi jaring pengaman.
        if (DownloadService.ensureRunning(context)) return
        _items.value.forEach { item ->
            updateItem(item.id) {
                if (shouldWarnForegroundStart(it.state, it.error)) {
                    it.copy(error = FOREGROUND_START_WARNING)
                } else {
                    it
                }
            }
        }
    }

    @Synchronized
    private fun updateItem(
        id: String,
        persist: Boolean = true,
        transform: (DownloadItem) -> DownloadItem
    ): DownloadItem? {
        // Salin per-indeks + lewati emit bila sama: hindari map O(n) dengan
        // transform untuk semua item pada tiap tick progres 1 detik.
        // Kembalikan item baru supaya pemanggil tak perlu find() ulang O(n).
        val cur = _items.value
        val idx = cur.indexOfFirst { it.id == id }
        if (idx < 0) return null
        val next = transform(cur[idx])
        if (next == cur[idx]) return cur[idx]
        val copy = ArrayList(cur)
        copy[idx] = next
        update(copy, persist)
        // URL sosial asli hanya dibaca untuk item yang masih bisa
        // berjalan ulang; sesudah COMPLETED ia tidak dibaca lagi dan
        // tidak boleh menetap seumur proses (issue #364).
        if (next.state == DownloadState.COMPLETED) originalSocialUrls.remove(id)
        return next
    }

    /** Terapkan [transform] ke daftar TERKINI secara atomik (#274):
     *  baca-ubah-tulis berjalan di dalam monitor yang sama dengan
     *  update()/updateItem(), bukan membaca _items.value di luar kunci
     *  lalu menulis hasil berbasis salinan basi — mutasi konkuren
     *  (finalisasi paralel vs aksi pengguna) bisa tertimpa dan hilang. */
    @Synchronized
    private fun updateTransformed(
        transform: (List<DownloadItem>) -> List<DownloadItem>
    ) {
        update(transform(_items.value))
    }

    @Synchronized
    private fun update(items: List<DownloadItem>, persist: Boolean = true) {
        _items.value = items
        if (persist) scheduleSave()
    }

    @Synchronized
    private fun scheduleSave() {
        // Sebelum muatan pertama terpasang, daftar belum utuh: simpan
        // sekarang bisa menimpa antrean tersimpan dengan daftar kosong
        // (#242). Penambahan selama jendela muat disimpan flushSave
        // penutup muatan.
        if (!loadGate.isCompleted) {
            saveDeferredPreGate = true
            return
        }
        saveJob?.cancel()
        saveJob = scope.launch {
            delay(SAVE_DEBOUNCE_MS)
            // #2349: baca snapshot + tulis di dalam monitor engine
            // yang sama dengan flushSave/update. Tanpa ini job yang
            // membaca v1 lalu terblokir di kunci repository bisa
            // meng-encode v1 SESUDAH flushSave menulis v2 — nomor
            // urut repository ditetapkan saat encode, jadi snapshot
            // basi itu justru mendapat seq terbaru dan menimpa v2.
            synchronized(this@DownloadEngine) {
                repository.save(_items.value)
            }
            logEncryptFallbackIfUsed()
        }
    }

    /** Progres ringan: JSON kecil (id -> bytes/total + downloaded per segmen,
     *  issue #648) tanpa enkripsi, disimpan paling cepat tiap 2 detik selama
     *  download aktif. */
    @Synchronized
    private fun scheduleProgressSave() {
        if (!loadGate.isCompleted) return
        val now = monotonicNow()
        if (now - lastProgressSaveAt < PROGRESS_SAVE_INTERVAL_MS) return
        lastProgressSaveAt = now
        progressSaveJob?.cancel()
        // Epoch ditangkap DI SINI (issue #1857), di dalam monitor yang
        // sama dengan updateItem/clearResumeState — bukan di dalam
        // coroutine: job yang dijadwalkan sebelum clearResumeState
        // membawa epoch lama dan tulisnya ditolak saveProgress, job
        // sesudah pembatalan membawa epoch baru dengan daftar segar.
        val epoch = repository.currentProgressEpoch()
        progressSaveJob = scope.launch {
            repository.saveProgress(_items.value, epoch)
        }
    }

    @Synchronized
    private fun flushSave() {
        // Sama seperti scheduleSave: jangan persist daftar belum utuh.
        if (!loadGate.isCompleted) {
            saveDeferredPreGate = true
            return
        }
        saveJob?.cancel()
        saveJob = null
        // Sinkron: state pause/cancel/selesai/add tidak boleh hilang bila
        // proses mati sebelum antrean apply() SharedPreferences jalan.
        // Tapi commit() sinkron di main thread = ANR saat daftar besar,
        // jadi di main thread tulis apply dulu lalu commit di IO.
        if (Looper.myLooper() == Looper.getMainLooper()) {
            // Encode SEKALI, tulis dua cara (issue #370): apply dulu
            // supaya antrean tulis segera berjalan, lalu commit hasil
            // encode yang sama di latar — bukan encode ulang penuh.
            // Seluruh rantai pernah dipindah ke coroutine lepas (#790,
            // demi melepas encode dari main thread) dan itu REGRESI
            // (issue #813): proses yang mati sebelum coroutine IO
            // sempat jalan kehilangan transisi ini seluruhnya, padahal
            // jaminan flushSave justru 'state terantre sebelum fungsi
            // kembali'. flushSave adalah jalur transisi yang dipacu
            // pengguna (add/pause/cancel/selesai), bukan per-tick —
            // biaya encode di sini memang harga jaminannya.
            val prepared = repository.prepareSave(_items.value)
            if (prepared != null) {
                repository.applyPrepared(prepared)
                scope.launch { repository.commitPrepared(prepared) }
            }
        } else {
            repository.saveImmediate(_items.value)
        }
        logEncryptFallbackIfUsed()
    }

    /** Konsumsi sinyal fallback enkripsi (issue #209): flag ini sebelumnya
     *  write-only — tak ada yang tahu kredensial jatuh ke plaintext saat
     *  keystore bermasalah. Dipanggil dari flushSave DAN simpan debounce
     *  (#222: jalur debounce dulu memanggil repository.save langsung,
     *  melewati konsumsi ini, jadi kejadian fallback di sesi panjang bisa
     *  tak pernah tercatat). */
    private fun logEncryptFallbackIfUsed() {
        if (Crypto.consumeEncryptFallbackUsed()) {
            App.logEvent("STORAGE: encryption fallback used during save (keystore issue?)")
        }
        // Keadaan peringatan ikut diperbarui tiap save (issue #1873):
        // save yang jatuh ke fallback menyalakannya, save yang berhasil
        // mengenkripsi ulang memadamkannya (flag repository dihitung
        // ulang di preparePersist).
        refreshWeakCredentialStorage()
    }

    private fun guessFileName(url: String): String {
        val noQuery = url.substringBefore('?').substringBefore('#')
        val path = noQuery.toUri().lastPathSegment.orEmpty()
        val candidate = path.trim()
        // Segmen path seperti "file=123.mp4" adalah nama valid (punya ekstensi);
        // tolak '=' hanya bila tanpa titik (kunci query nyasar ke path).
        if (candidate.isNotEmpty() && (!candidate.contains('=') || candidate.contains('.'))) return candidate
        return "download_${DEFAULT_NAME_FORMAT.get().format(Date())}"
    }

    private val cookiePrefs by lazy {
        context.getSharedPreferences("cookies", android.content.Context.MODE_PRIVATE)
    }
    // Debounce cookie write: hindari I/O berlebih saat banyak download selesai simultan
    @Volatile private var cookieWriteJob: Job? = null
    private val cookieWriteLock = Any()

    /** Catat host pemasang tiap `Set-Cookie` yang lolos kebijakan
     *  ber-scope (issue #2026). Kunci memuat path (issue #2501):
     *  path default platform ditiru cookieDefaultPath agar kunci di
     *  sini cocok dengan kunci saat persist, dan cookie se-nama
     *  beda path tak saling menimpa metadata. Pencatatan yang
     *  digerbang kebijakan membuat host asing tak bisa menimpa
     *  asal entri yang tak bisa
     *  ia tanam. Header dicari case-insensitive seperti put() bawaan;
     *  baris malformed dilewati, bukan menggagalkan put().
     *  Mengembalikan cookie yang lolos (issue #2028): domain
     *  dinormalisasi (host-only -> host peminta, tanpa titik tepi)
     *  dan path default platform — dipakai panen literal-IP yang menulis
     *  langsung ke store (put() platform menolak URI literal).
     *  [scheme] dicatat per kunci ke cookieSetHttps untuk gerbang
     *  turun-skema #1924 di sisi kirim. Jejak host-only (issue
     *  #2137) dicatat per kunci ke cookieHostOnly dengan kunci yang
     *  sama: `Set-Cookie` tanpa Domain hanya boleh ke host persis
     *  pemasangnya — tanpa catatan ini jejak itu hilang begitu
     *  `acceptedResponseCookies` mengisi domain dengan host peminta.
     *  Cookie ber-Domain ditulis false secara eksplisit (menimpa
     *  jejak host-only lama berkunci sama bila cookie yang sama
     *  dipasang ulang dengan Domain). */
    private fun recordCookieOrigins(
        host: String?,
        responseHeaders: Map<String, List<String>>,
        scheme: String? = null,
        requestPath: String = "/"
    ): List<HttpCookie> {
        val origin = host?.trim()?.lowercase(Locale.ROOT)?.trimEnd('.').orEmpty()
        if (origin.isEmpty()) return emptyList()
        val accepted = acceptedResponseCookies(origin, responseHeaders, scheme, requestPath)
        val hostOnlyKeys = hostOnlyResponseCookieKeys(origin, responseHeaders, requestPath)
        for (cookie in accepted) {
            // Kunci memuat path (issue #2501): cookie se-nama beda
            // path adalah cookie berbeda; metadata-nya tak boleh
            // saling menimpa.
            val key = cookieIdentityKey(
                cookie.name, cookie.domain.orEmpty(), cookie.path.orEmpty()
            )
            cookieOrigins[key] = origin
            cookieHostOnly[key] = key in hostOnlyKeys
            // Kedaluwarsa absolut dicatat saat pasang (issue #2444):
            // pemasangan ulang memang memulai TTL baru dari server,
            // jadi nilai lama ditimpa; cookie sesi/penghapus
            // (maxAge <= 0) membuang catatan lama berkunci sama.
            val expAt = cookieExpiryAtMillis(System.currentTimeMillis(), cookie.maxAge, null)
            if (expAt > 0) cookieExpiresAt[key] = expAt else cookieExpiresAt.remove(key)
            if (scheme != null) {
                cookieSetHttps[key] = scheme.equals("https", ignoreCase = true)
            }
        }
        return accepted
    }

    /** Panen `Set-Cookie` jawaban di bawah hostname asal (issue
     *  #2028): satu-satunya tempat yang mengenal BERSAMAAN hostname
     *  asal hop ini dan header jawabannya — handler global hanya
     *  menerima URI literal hasil pinning. Tanpa ini cookie `Domain=`
     *  sah dinilai terhadap IP literal lalu dibuang diam-diam, dan
     *  cookie host-only tersimpan di bawah IP lalu bocor ke host lain
     *  berbagi IP. Hostname asal: put() platform seperti biasa
     *  (kebijakan scope + simpan di bawah hostname). Literal IP
     *  adalah identitas asal itu sendiri (bukan pin — URL yang
     *  diketik pengguna memang ber-host IP), jadi cookie yang lolos
     *  ditulis langsung ke store; put() platform tetap menolak URI
     *  literal karena tak bisa membedakan keduanya. Best-effort:
     *  gagal panen tak boleh menggagalkan unduhan (pemanggil
     *  membungkus runCatching). */
    private fun storeResponseCookies(requestUrl: String, responseHeaders: Map<String, List<String>>) {
        val uri = runCatching { URI(requestUrl) }.getOrNull() ?: return
        val host = uri.host?.trim()?.lowercase(Locale.ROOT)?.trimEnd('.').orEmpty()
        if (host.isEmpty()) return
        if (isIpLiteral(host)) {
            val beforeIdentities = runCatching {
                cookieManager.cookieStore.cookies.map {
                    cookieIdentityKey(it.name, it.domain.orEmpty(), it.path.orEmpty())
                }.toSet()
            }.getOrDefault(emptySet())
            val accepted = recordCookieOrigins(host, responseHeaders, uri.scheme, uri.path.orEmpty())
            for (cookie in accepted) {
                runCatching { cookieManager.cookieStore.add(uri, cookie) }
            }
            enforceCookieJarCaps(beforeIdentities)
            return
        }
        runCatching { cookieManager.put(uri, responseHeaders) }
    }

    /** Tegakkan plafon jar cookie (issue #2500) sesudah put/panen:
     *  cookie kegedean dan kelebihan per-domain/total dibuang dari
     *  store (yang sudah ada sebelum respons ini dipertahankan
     *  lebih dulu), lalu peta metadata dipangkas ke yang hidup
     *  agar nama acak server jahat tak membengkakkan peta walau
     *  cookie-nya sendiri ditolak plafon. Best-effort. */
    private fun enforceCookieJarCaps(beforeIdentities: Set<String>) {
        runCatching {
            val evict = cookiesToEvictForCaps(
                cookieManager.cookieStore.cookies, beforeIdentities
            )
            evict.forEach { runCatching { cookieManager.cookieStore.remove(null, it) } }
        }
        retainCookieMetadata()
    }

    /** Pangkas peta metadata cookie ke kunci cookie yang hidup di
     *  store (issue #2500, pola retainAll persist #2281). */
    private fun retainCookieMetadata() {
        runCatching {
            val liveKeys = cookieManager.cookieStore.cookies
                .filter { !it.hasExpired() }
                .map {
                    cookieIdentityKey(it.name, it.domain.orEmpty(), it.path.orEmpty())
                }
                .toSet()
            cookieOrigins.keys.retainAll(liveKeys)
            cookieHostOnly.keys.retainAll(liveKeys)
            cookieSetHttps.keys.retainAll(liveKeys)
            cookieExpiresAt.keys.retainAll(liveKeys)
        }
    }

    /** Nilai `Cookie` jar untuk URL asal [requestUrl] (issue #2028):
     *  dibaca langsung dari store lalu disaring kebijakan kirim
     *  milik sendiri (domain + path + kedaluwarsa + turun-skema) —
     *  BUKAN lewat `cookieManager.get(conn.url)` yang ber-URI
     *  literal IP dan (sejak perbaikan ini) selalu kosong di sana.
     *  Hostname asal + skema + path diambil dari URL asal, bukan
     *  dari koneksi ter-pin. */
    private fun jarCookieValuesFor(requestUrl: String): List<String> {
        val uri = runCatching { URI(requestUrl) }.getOrNull() ?: return emptyList()
        val host = uri.host?.trim()?.lowercase(Locale.ROOT)?.trimEnd('.').orEmpty()
        if (host.isEmpty()) return emptyList()
        val header = jarCookieHeaderFor(
            cookieManager.cookieStore.cookies,
            host,
            uri.scheme.orEmpty(),
            uri.path.orEmpty().ifEmpty { "/" },
            cookieSetHttps,
            cookieHostOnly
        )
        return if (header.isEmpty()) emptyList() else listOf(header)
    }

    /** Simpan cookie ke SharedPreferences agar persist antar restart. */
    private fun persistCookies() {
        // Cancel+pasang di bawah satu kunci (issue #1320): persistCookies
        // dipanggil dari banyak thread penyelesaian unduhan; tanpa kunci,
        // dua panggilan bisa saling timpa referensi job — job yang kalah
        // tak terbatalkan dan debounce kalah oleh tulis ganda.
        synchronized(cookieWriteLock) {
            cookieWriteJob?.cancel()
            cookieWriteJob = scope.launch {
                delay(COOKIE_WRITE_DEBOUNCE_MS)
                persistCookiesImmediate()
            }
        }
    }

    private fun persistCookiesImmediate() {
        try {
            val arr = JSONArray()
            val now = System.currentTimeMillis()
            val liveKeys = HashSet<String>()
            // Plafon blob persist (issue #2500): pertahanan kedua
            // bila store terisi lewat jalur asing di luar plafon jar.
            var persistedTotal = 0
            val persistedPerDomain = HashMap<String, Int>()
            cookieManager.cookieStore.cookies.forEach { c ->
                if (c.hasExpired()) return@forEach
                // Kunci hidup = SEMUA cookie belum kedaluwarsa di
                // store, termasuk cookie sesi (issue #2281):
                // retainAll di bawah dulu hanya memakai kunci
                // cookie ter-persist sehingga jejak host-only
                // cookie sesi terbuang tengah sesi dan gerbang
                // #2137 mati selagi cookie-nya masih hidup.
                liveKeys.add(cookieIdentityKey(c.name, c.domain.orEmpty(), c.path.orEmpty()))
                // Cookie sesi tak dipersist (issue #1855): cookie tanpa
                // maxAge (<= 0) semestinya mati bersama proses — memberi
                // TTL fallback 7 hari justru menghidupkannya sampai
                // seminggu dan mengirimnya lagi di unduhan berikutnya.
                // Hanya cookie dengan maxAge > 0 yang disimpan, memakai
                // TTL-nya sendiri. Cookie sesi tetap hidup di memori
                // (CookieStore) selama proses berjalan.
                if (!shouldPersistCookie(c.maxAge)) return@forEach
                if (!isCookieSizeAllowed(c.name, c.value.orEmpty())) return@forEach
                val persistDomain = c.domain.orEmpty().trim().lowercase(Locale.ROOT)
                    .trimStart('.').trimEnd('.')
                if (persistedTotal >= MAX_COOKIES_TOTAL ||
                    (persistedPerDomain[persistDomain] ?: 0) >= MAX_COOKIES_PER_DOMAIN
                ) return@forEach
                persistedTotal++
                persistedPerDomain[persistDomain] =
                    (persistedPerDomain[persistDomain] ?: 0) + 1
                // expAt absolut yang tercatat saat pasang/muat (issue
                // #2444), BUKAN sekarang + maxAge penuh: yang terakhir
                // memperpanjang umur cookie tiap persist. Cookie yang
                // masuk store tanpa catatan (jalur asing) dicatat sekali
                // di sini agar persist berikutnya tak memperpanjangnya.
                val expKey = cookieIdentityKey(c.name, c.domain.orEmpty(), c.path.orEmpty())
                val expAt = cookieExpiresAt[expKey]
                    ?: cookieExpiryAtMillis(now, c.maxAge, null).also {
                        if (it > 0) cookieExpiresAt.putIfAbsent(expKey, it)
                    }
                // Asal pemasang (issue #2026): ditulis bila dikenal —
                // tanpanya entri ini tak bisa divonis scope-nya saat
                // muat dan akan dibuang di sana. Kunci hidup ikut
                // dicatat agar peta asal tak menumpuk entri cookie
                // yang sudah kedaluwarsa/dihapus.
                val originKey = cookieIdentityKey(c.name, c.domain.orEmpty(), c.path.orEmpty())
                val origin = cookieOrigins[originKey]
                arr.put(JSONObject().apply {
                    put("name", c.name)
                    put("value", c.value)
                    put("domain", c.domain.orEmpty())
                    put("path", c.path.orEmpty())
                    put("maxAge", c.maxAge)
                    put("expAt", expAt)
                    if (origin != null) put("origin", origin)
                    // Flag skema pasang (issue #2082): tanpa ini gerbang
                    // turun-skema #1924 mati sesudah restart — peta
                    // cookieSetHttps kosong saat muat dan cookie https
                    // terkirim plaintext lewat http. Tak dikenal (= tak
                    // tercatat saat put) ditulis true: gagal-tertutup,
                    // cookie itu tak turun ke http sampai dipasang ulang
                    // lewat http secara eksplisit.
                    put("httpsSet", cookieSetHttps[originKey] ?: true)
                    // Jejak host-only (issue #2137): tanpa ini gerbang
                    // host-only mati sesudah restart — peta
                    // cookieHostOnly kosong saat muat dan cookie sesi
                    // host-only terkirim lagi ke subdomain. Tak dikenal
                    // ditulis true: gagal-tertutup, cookie itu hanya ke
                    // host persisnya sampai dipasang ulang dengan
                    // Domain secara eksplisit.
                    put("hostOnly", cookieHostOnly[originKey] ?: true)
                    // Atribut Secure ikut dipersist (issue #2449): tanpa
                    // ini flag-nya hilang sesudah restart dan gerbang
                    // jar manual hanya bertumpu pada httpsSet.
                    put("secure", c.secure)
                })
            }
            cookieOrigins.keys.retainAll(liveKeys)
            cookieHostOnly.keys.retainAll(liveKeys)
            // cookieSetHttps ikut dipangkas (issue #2281): dulu
            // tak pernah di-retainAll sehingga tumbuh tak terbatas.
            cookieSetHttps.keys.retainAll(liveKeys)
            cookieExpiresAt.keys.retainAll(liveKeys)
            // Cookie (termasuk cookie sesi) dienkripsi seperti kredensial
            // item — bukan plaintext di SharedPreferences (issue #204).
            // Blob yang ditulis dicatat kelemahannya (issue #1873):
            // bila Keystore masih rusak, encrypt jatuh ke `plain:` dan
            // peringatan pengguna harus tetap menyala; bila pulih, blob
            // kini `v1:` dan peringatan padam.
            val blob = Crypto.encrypt(arr.toString())
            cookiePrefs.edit { putString("cookies", blob) }
            weakCookieStorage = Crypto.isWeakStorage(blob)
            // Cookie baru terpersist sehat = sesi sudah
            // dibangun ulang; latch kegagalan muat lepas
            // (issue #2999). Tulis ulang jar kosong saat init
            // tak melepasnya.
            if (arr.length() > 0 && !weakCookieStorage) {
                cookieDecryptFailure = false
            }
            refreshWeakCredentialStorage()
        } catch (_: Exception) { /* cookie persist is best-effort */ } // audit-ignore: file_scoped_catch_all, kotlin_empty_catch (persist cookie best-effort: gagal tulis tak boleh menggagalkan unduhan)
    }

    /** Muat cookie dari SharedPreferences; yang kedaluwarsa dibuang. */
    private fun loadPersistedCookies() {
        try {
            // Decrypt menoleransi data lama: payload plaintext pra-#204
            // (JSON tanpa prefix Crypto) dikembalikan apa adanya.
            val raw = cookiePrefs.getString("cookies", null) ?: return
            // Kelemahan blob dicatat (issue #1873): init menindaklanjuti
            // dengan tulis ulang terenkripsi, dan peringatan pengguna
            // menyala sampai tulis ulang itu berhasil.
            val plain = Crypto.decrypt(raw)
            // Blob v1: sah bentuknya tetapi tak terdekripsi
            // ikut lemah (issue #2999): isWeakStorage saja
            // mengembalikan false untuknya, jadi peringatan
            // tak pernah menyala walau cookie dibuang.
            weakCookieStorage = Crypto.isWeakStorage(raw) ||
                Crypto.hasDecryptFailureAmong(listOf(raw))
            if (plain.isEmpty() && Crypto.isEncrypted(raw)) {
                cookieDecryptFailure = true
                // Blob v1: tak terdekripsi (kunci Keystore ter-invalidasi
                // dsb, #221): seluruh cookie persisten hilang — catat agar
                // tidak lenyap diam-diam tanpa jejak diagnosis.
                App.logEvent("COOKIES: stored cookies undecryptable, dropped")
            }
            // Blob terdekripsi tetapi JSON-nya korup (issue #3044):
            // decrypt tak gagal sehingga latch di atas tak menyala dan
            // JSONArray melempar ke catch-all senyap — cookie hilang
            // tanpa log/peringatan dan blob korup bertahan. Kegagalan
            // parse diperlakukan sama seperti decrypt gagal: latch +
            // log, lalu init menulis ulang jar sehat. Plaintext kosong
            // non-enkripsi berarti memang tak ada cookie, bukan korup.
            val arr = runCatching { JSONArray(plain) }.getOrNull()
            if (arr == null) {
                if (storedCookieBlobCorrupt(
                        plain.isBlank(), Crypto.isEncrypted(raw), parseOk = false
                    ) && !cookieDecryptFailure
                ) {
                    cookieDecryptFailure = true
                    App.logEvent("COOKIES: stored cookies corrupt, dropped")
                }
                return
            }
            val now = System.currentTimeMillis()
            // Plafon muat blob (issue #2500): blob warisan/racun yang
            // membengkak tak dihidupkan utuh ke jar.
            var loadedTotal = 0
            val loadedPerDomain = HashMap<String, Int>()
            for (i in 0 until arr.length()) {
                runCatching {
                    val obj = arr.getJSONObject(i)
                    // Sisa blob lama (issue #1855): cookie sesi yang
                    // sempat tersimpan sebelum perbaikan membawa maxAge
                    // <= 0 — buang saat muat, jangan dihidupkan lagi
                    // dengan TTL legacy 7 hari. Entri format lama TANPA
                    // kunci maxAge tetap memakai fallback legacy di bawah.
                    if (isStoredSessionCookie(obj.has("maxAge"), obj.optLong("maxAge", -1))) return@runCatching
                    val expAt = obj.optLong("expAt", 0L)
                    if (expAt > 0 && expAt <= now) return@runCatching
                    // Cookie racun pra-#1956 (issue #1956): blob lama bisa
                    // memuat cookie ber-Domain akhiran publik yang
                    // disimpan sebelum kebijakan ber-scope — buang saat
                    // muat, jangan hidupkan lagi. Cookie host-only
                    // (domain = host peminta) bukan akhiran publik.
                    if (SocialMediaExtractor.isPublicSuffix(obj.getString("domain"))) return@runCatching
                    // Racun ber-Domain non-PSL (issue #2026): purge PSL
                    // saja tak cukup — `Domain=victim.com` dari host
                    // asing lolos dan terkirim ke korban. Blob warisan
                    // tak mencatat asal, jadi entri TANPA kunci origin
                    // tak bisa dibuktikan sah dan dibuang sekali ini
                    // (fail-closed; sesi sah perlu login ulang sekali).
                    // Entri ber-origin divonis dengan kebijakan scope
                    // yang sama seperti put() (#1956).
                    val domain = obj.getString("domain")
                    val origin = if (obj.has("origin")) obj.optString("origin", "") else ""
                    if (!isStoredCookieOriginAcceptable(origin.ifEmpty { null }, domain)) return@runCatching
                    if (!isCookieSizeAllowed(
                            obj.getString("name"), obj.getString("value")
                        )
                    ) return@runCatching
                    val loadDomain = domain.trim().lowercase(Locale.ROOT)
                        .trimStart('.').trimEnd('.')
                    if (loadedTotal >= MAX_COOKIES_TOTAL ||
                        (loadedPerDomain[loadDomain] ?: 0) >= MAX_COOKIES_PER_DOMAIN
                    ) return@runCatching
                    val cookie = HttpCookie(obj.getString("name"), obj.getString("value"))
                    cookie.domain = domain
                    cookie.path = obj.getString("path")
                    // Atribut Secure dipulihkan (issue #2449); blob lama
                    // tanpa kunci ini false — cookie lama tetap tertahan
                    // dari http oleh httpsSet gagal-tertutup (#2082).
                    cookie.secure = obj.optBoolean("secure", false)
                    if (expAt > 0) {
                        cookie.maxAge = ((expAt - now) / 1000L).coerceAtLeast(1L)
                    } else {
                        val storedAge = obj.optLong("maxAge", COOKIE_LEGACY_MAX_AGE_SEC)
                        cookie.maxAge = if (storedAge < 0) COOKIE_LEGACY_MAX_AGE_SEC else storedAge
                    }
                    if (cookie.hasExpired()) return@runCatching
                    loadedTotal++
                    loadedPerDomain[loadDomain] =
                        (loadedPerDomain[loadDomain] ?: 0) + 1
                    cookieManager.cookieStore.add(null, cookie)
                    // Kedaluwarsa absolut ikut dicatat (issue #2444):
                    // persist berikutnya menulis expAt yang sama, bukan
                    // sekarang + sisa TTL yang dibulatkan ke atas.
                    cookieExpiresAt[cookieIdentityKey(cookie.name, domain, cookie.path.orEmpty())] =
                        if (expAt > 0) expAt
                        else cookieExpiryAtMillis(now, cookie.maxAge, null)
                    // Asal ikut dicatat kembali (issue #2026): tanpa ini
                    // persist berikutnya menulis entri tanpa origin dan
                    // muat berikutnya membuang cookie sah ini.
                    cookieOrigins[cookieIdentityKey(cookie.name, domain, cookie.path.orEmpty())] = origin
                    // Flag skema ikut dipulihkan (issue #2082): tanpa ini
                    // gerbang turun-skema #1924 mati sesudah restart.
                    // Blob lama tanpa kunci "httpsSet" dianggap dipasang
                    // lewat https (gagal-tertutup, lihat
                    // restoredCookieSetHttps): cookie lama tak terkirim
                    // lewat http sampai dipasang ulang lewat http secara
                    // eksplisit — sesi sah yang memang dipasang lewat
                    // http perlu login ulang sekali.
                    cookieSetHttps[cookieIdentityKey(cookie.name, domain, cookie.path.orEmpty())] =
                        restoredCookieSetHttps(obj.has("httpsSet"), obj.optBoolean("httpsSet", true))
                    // Jejak host-only ikut dipulihkan (issue #2137):
                    // tanpa ini gerbang host-only mati sesudah restart
                    // (lihat restoredCookieHostOnly: blob lama tanpa
                    // kunci "hostOnly" dipulihkan gagal-tertutup —
                    // domain==origin dianggap host-only, karena
                    // bentuk itu tak bisa dibedakan dari cookie
                    // ber-Domain yang Domain-nya sama persis dengan
                    // host pemasangnya; cookie ber-Domain yang
                    // Domain-nya lebih pendek dari origin sudah pasti
                    // bukan host-only).
                    cookieHostOnly[cookieIdentityKey(cookie.name, domain, cookie.path.orEmpty())] =
                        restoredCookieHostOnly(
                            obj.has("hostOnly"), obj.optBoolean("hostOnly", true),
                            domain, origin
                        )
                }
            }
        } catch (_: Exception) { /* cookie persist is best-effort */ } // audit-ignore: file_scoped_catch_all, kotlin_empty_catch (persist cookie best-effort: gagal tulis tak boleh menggagalkan unduhan)
    }

    companion object {
        private val CONTENT_DISPOSITION_STAR = Regex("filename\\*=([^;]+)")
        private val DEFAULT_NAME_FORMAT: ThreadLocal<SimpleDateFormat> = ThreadLocal.withInitial {
            SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US)
        }
        private val CONTENT_DISPOSITION_PLAIN = Regex("filename=\"?([^\";]+)\"?")
        private const val BUFFER_SIZE = 64 * 1024
        private const val MAX_ZERO_READS = 64
        private const val MAX_REDIRECTS = 5

        private const val SEGMENT_MIN_BYTES = 5L * 1024 * 1024
        private const val RETRY_DELAY_1_MS = 5_000L
        private const val RETRY_DELAY_MAX_MS = 300_000L
        // Batas siklus jeda-jaringan tanpa progres (issue #1613): item
        // yang 3x berturut-turut masuk PAUSED jaringan/ekor-terpotong
        // tanpa byte baru dinyatakan FAILED terminal. Satu siklus =
        // sampai 1 + maxRetries attempt, jadi 3 siklus ≈ 9 attempt
        // (default) sebelum host mati permanen tampil gagal.
        internal const val MAX_NETWORK_PAUSE_CYCLES = 3
        private const val MIN_FREE_BYTES = 2L * 1024 * 1024
        private const val SAVE_DEBOUNCE_MS = 400L
        private const val PROGRESS_SAVE_INTERVAL_MS = 2_000L
        private const val EXTERNAL_SWEEP_DELAY_MS = 60_000L
        private const val SEG_FLUSH_INTERVAL_MS = 500L
        private const val COOKIE_WRITE_DEBOUNCE_MS = 2_000L
        /** Umur fallback cookie format lama (tanpa maxAge tersimpan). */
        private const val COOKIE_LEGACY_MAX_AGE_SEC = 7L * 24 * 60 * 60
        /** Lewati cleanup yatim bila antrean kosong tapi prefs menyimpan
         *  blob (tanda load terdegradasi, bukan fresh install). */
        internal fun shouldSkipOrphanCleanup(itemCount: Int, hadStored: Boolean): Boolean =
            itemCount == 0 && hadStored

        private const val MONITOR_INTERVAL_MS = 30 * 60 * 1000L
        // Batas waktu total satu tick monitor (issue #1621): 10 menit
        // dari interval 30 menit — cukup untuk puluhan probe normal
        // (HEAD 8 dtk), tetapi tick tak bisa molor berjam-jam oleh
        // segelintir server lambat. Item yang belum terprobe ikut tick
        // berikutnya.
        internal const val MONITOR_TICK_BUDGET_MS = 10 * 60 * 1000L
        // User-Agent realistis agar situs download tidak memblokir koneksi.
        private const val DEFAULT_USER_AGENT =
            "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"
    }
}

/** Jam monotonik untuk interval (throttle/watchdog/progres): jam dinding bisa
 *  melompat (NTP/ubah jam manual) dan membuat throttle macet berjam-jam atau
 *  watchdog salah vonis stall. Fallback ke currentTimeMillis di JVM unit test. */
/** Hasil penambahan unduhan (issue #1960): pemanggil yang butuh alasan
 *  penolakan (endpoint remote, dialog tambah) memakai varian terperinci
 *  ini; `addDownload` lama tetap ada sebagai pembungkus yang mengembalikan
 *  id atau "" agar pemanggil lama tak berubah. */
sealed class AddDownloadResult {
    data class Added(val id: String) : AddDownloadResult()
    data class Rejected(val reason: AddRejection) : AddDownloadResult()
}

/** Ujung Content-Range respons segmen valid: tak dikirim (null) atau tidak
 *  melebihi ujung yang diminta. Murni agar bisa di-unit-test. */
internal fun isSegmentEndAllowed(returnedEnd: Long?, requestedEnd: Long): Boolean =
    returnedEnd == null || returnedEnd <= requestedEnd

/** Awal rentang dari Content-Range (`bytes a-b/<total>`); null
 *  bila header hilang, unitnya bukan bytes, atau awalnya rusak.
 *  Unit range adalah token RFC 9110 dan perbandingan token tidak
 *  peka kapital (issue #2986): `Bytes`/`BYTES` dari server/CDN
 *  adalah respons 206 yang sah, bukan malformed — parse lama
 *  substringAfter("bytes ") memvonisnya rusak di jalur adaptif,
 *  runSingle, fallback Range-reject, dan segmen. Murni agar bisa
 *  di-unit-test. */
internal fun parseContentRangeStart(contentRange: String?): Long? {
    val cr = contentRange?.trim() ?: return null
    if (!cr.startsWith("bytes ", ignoreCase = true)) return null
    return cr.substring(6).substringBefore("-").trim().toLongOrNull()
        ?.takeIf { it >= 0 }
}

/** Total resource dari Content-Range (`bytes a-b/<total>`); null
 *  bila tak dinyatakan (`*`), tak ada garis miring, atau rusak.
 *  Murni agar bisa di-unit-test. */
internal fun parseContentRangeTotal(contentRange: String): Long? {
    if (!contentRange.contains('/')) return null
    return contentRange.substringAfter('/')
        .substringBefore(';')
        .trim()
        .toLongOrNull()
        ?.takeIf { it > 0 }
}

/** Total Content-Range respons segmen cocok dengan total rencana
 *  attempt (issue #2863)? Total yang dinyatakan wajib sama persis:
 *  resource yang berganti sesudah probe ETag/total (atau varian
 *  lain dari server) mengisi wilayah segmen dari berkas berbeda
 *  dan tetap lolos verifySize karena panjang gabungan cocok
 *  rencana lama. Total tak dinyatakan (`*`) dan rencana tak
 *  dikenal ditoleransi seperti sebelumnya. Murni agar bisa
 *  di-unit-test. */
internal fun isSegmentRangeTotalAllowed(returnedTotal: Long?, plannedTotal: Long): Boolean =
    returnedTotal == null || plannedTotal <= 0 || returnedTotal == plannedTotal

/** Pesan error yang layak disimpan ke kolom error / prefs / log
 *  (issue #1675): sensor dulu (#1658), lalu pangkas ke plafon codec —
 *  urutan penting, redaksi bisa sedikit mengubah panjang. Null tetap
 *  null. Murni agar bisa di-unit-test. */
internal fun cappedErrorMessage(message: String?): String? =
    message?.let {
        FileNames.take(
            ServerSecurity.redactLogTextForExport(it),
            DownloadItemCodec.MAX_ERROR_CHARS
        )
    }

/** True bila penghapusan massal/per-item boleh menyatakan antrean kosong
 *  dengan menimpa blob via clearAll (issue #1673): hanya bila ada yang
 *  benar-benar terhapus, daftar kini kosong, DAN muatan awal selesai.
 *  Tap "bersihkan" yang no-op (removed = 0) tak boleh menimpa blob —
 *  daftar yang tampak kosong bisa jadi blob korup (degraded), dan
 *  clearAll akan menghapus satu-satunya salinan blob itu selamanya.
 *  Murni agar bisa di-unit-test. */
internal fun shouldWipeBlobAfterClear(removed: Int, remaining: Int, loadComplete: Boolean): Boolean =
    removed > 0 && remaining == 0 && loadComplete

/** Porsi baca yang boleh ditulis ke file parsial segmen: tak pernah melebihi
 *  sisa budget Range. Nol/negatif berarti budget habis — pemanggil wajib gagal
 *  eksplisit, bukan menyerap byte korup. Murni agar bisa di-unit-test. */
internal fun cappedSegmentWrite(read: Int, budgetLeft: Long): Int =
    minOf(read.toLong(), budgetLeft.coerceAtLeast(0)).toInt()

/** Budget tulis resume single-stream (issue #1369): hanya respons 206 yang
 *  totalnya berasal dari Content-Range yang bersifat otoritatif — sisanya
 *  (total - sudah terunduh) boleh ditulis, selebihnya byte ekstra server.
 *  Respons lain / 206 tanpa total rentang -> null (tanpa budget rentang):
 *  total di sana diturunkan dari klaim Content-Length yang bisa basi dan
 *  verifySize memang mentoleransinya — plafon ruangnya dijaga terpisah
 *  oleh singleStreamByteCap (issue #2666). Murni agar bisa di-unit-test. */
/** Plafon byte tulis satu attempt single-stream (issue #2666):
 *  ruang bebas snapshot dikurangi cadangan, tetapi tak pernah di
 *  bawah [needBytes] klaim sah attempt ini (ruang sempit yang
 *  masih memuat klaim tak boleh menggagalkan unduhan pas).
 *  Chunked tanpa klaim (needBytes 0) berplafon ruang-cadangan.
 *  Snapshot tak terbaca (null) = tanpa plafon — penjaga ruang
 *  berkala tetap menilai, kegagalan StatFs tak memvonis palsu
 *  (issue #810). Murni agar bisa di-unit-test. */
internal fun singleStreamByteCap(
    freeAtStart: Long?,
    needBytes: Long,
    minFreeBytes: Long
): Long? = freeAtStart?.let {
    maxOf(needBytes, (it - minFreeBytes).coerceAtLeast(0))
}

/** Restart-from-zero chunked terblokir ruang tujuan (issue #3045):
 *  total tak diketahui (needBytes 0) melewati cek klaim, jadi ruang
 *  tujuan dinilai terhadap cadangan sebelum partial dipotong.
 *  Pemotongan sevolume membebaskan byte partial itu sendiri;
 *  tujuan beda volume tidak terbantu pemotongan. Ruang tak terbaca
 *  (null) tak memvonis. Murni agar bisa di-unit-test; ekspektasi
 *  dibuktikan port Python 1:1
 *  (audit-dm-20261227-2/port-download-maraton10.py). */
internal fun restartChunkedBlocked(
    destFreeBytes: Long?,
    downloadedBytes: Long,
    minFreeBytes: Long,
    sameVolume: Boolean
): Boolean {
    if (destFreeBytes == null) return false
    val effective = destFreeBytes + if (sameVolume) downloadedBytes else 0L
    return effective < minFreeBytes
}

internal fun singleStreamRangeBudget(
    responseCode: Int,
    contentRangeTotal: Long?,
    alreadyDownloaded: Long
): Long? =
    if (responseCode == 206 && contentRangeTotal != null && contentRangeTotal > 0) {
        (contentRangeTotal - alreadyDownloaded).coerceAtLeast(0)
    } else {
        null
    }

/** Partial dipertahankan bila Range ditolak SETELAH ada progres: penolakan di
 *  tengah jalan = link kedaluwarsa/transien, bukan server tanpa-Range.
 *  Murni agar bisa di-unit-test. */
internal fun shouldKeepPartialOnRangeReject(keptBytes: Long): Boolean = keptBytes > 0

/** Respons koneksi fallback Range-reject layak menggantikan partial
 *  tersegmen (issue #2447)? Hanya 200, atau 206 yang badannya mulai
 *  dari byte 0: fallback mengunduh ulang satu-alur dari nol, jadi 206
 *  berawal bukan 0 (atau tanpa Content-Range yang bisa diverifikasi)
 *  akan ditolak runSingle sesudah partial terhapus, dan 2xx lain
 *  (204 tanpa badan, 201) bukan pengiriman berkas. Vonis ini
 *  dijalankan SEBELUM partial dihapus; yang tak layak melempar
 *  "HTTP <kode>" dengan partial utuh untuk retry tersegmen. Murni
 *  agar bisa di-unit-test. */
/** Kode respons yang benar-benar mengirim badan berkas di jalur
 *  single-stream (issue #2497): hanya 200 (isi penuh) dan 206
 *  (sisa resume). 2xx lain bukan pengiriman berkas. Murni agar
 *  bisa di-unit-test. */
internal fun isSingleStreamBodyCode(code: Int): Boolean = code == 200 || code == 206

internal fun rangeFallbackAcceptable(code: Int, contentRangeStart: Long?): Boolean {
    if (code == 200) return true
    if (code == 206) return contentRangeStart == 0L
    return false
}

/** Segmen sudah utuh: byte tercatat (sesudah rekonsiliasi resume) menutup
 *  seluruh rentang [start, end]. Segmen seperti ini TIDAK boleh diminta
 *  ulang: Range-nya menjadi bytes=<end+1>-<end> yang tidak valid, server
 *  patuh menjawab 416, dan penangan penolakan Range membuang seluruh
 *  progres unduhan (issue #630). Murni agar bisa di-unit-test. */
/** True bila catatan resume single-stream sudah mencapai total yang
 *  diketahui (issue #650): koneksi Range untuk berkas utuh hanya memancing
 *  416 terminal, jadi pemanggil melewati koneksi dan langsung finalisasi. */
internal fun isResumeAlreadyComplete(resumeFrom: Long, totalBytes: Long): Boolean =
    totalBytes > 0 && resumeFrom >= totalBytes

/** Panjang segmen [start, end] inklusif, JENUH di Long.MAX_VALUE
 *  (issue #812): `end - start + 1` polos membungkus ke Long.MIN_VALUE
 *  untuk segmen terbuka ber-end Long.MAX_VALUE (yang memang diterima
 *  parseSegments) — segmen divonis tuntas tanpa diunduh, atau budget
 *  tulis jadi negatif. Pola jenuh yang sama dengan codec (#748/#789). */
internal fun segmentLength(start: Long, end: Long): Long {
    val len = end - start
    return if (len == Long.MAX_VALUE) Long.MAX_VALUE else len + 1
}

internal fun isSegmentComplete(start: Long, end: Long, downloaded: Long): Boolean =
    downloaded >= segmentLength(start, end)

/** Salin byte part warisan (`.part.<idx>`) ke berkas tunggal segmen
 *  (issue #1853): kembalikan jumlah byte yang BENAR-BENAR tersalin.
 *  Bila stream putus dini (read <= 0 sebelum keep tercapai — part
 *  terpangkas/dirusak bersamaan saat migrasi), sisanya TIDAK dihitung:
 *  pemanggil mencatat hasil ini, bukan keep penuh, supaya catatan segmen
 *  tak mengklaim byte yang sebenarnya masih nol pra-alokasi. Buffer
 *  diserahkan pemanggil agar ukuran buffer mengikuti BUFFER_SIZE engine.
 *  Murni agar bisa di-unit-test. */
internal fun copyLegacyPartBytes(
    input: InputStream,
    out: RandomAccessFile,
    keep: Long,
    buf: ByteArray
): Long {
    var left = keep
    var copied = 0L
    while (left > 0) {
        val n = input.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
        if (n <= 0) break
        out.write(buf, 0, n)
        left -= n
        copied += n
    }
    return copied
}

/** Partisi segmen menutupi [0, total) utuh tanpa gap/tumpang-tindih (issue
 *  #1608): rencana segmen tersimpan (blob korup/migrasi) yang berlubang
 *  akan menerbitkan berkas berlubang — nol pra-alokasi di celah — yang
 *  lolos verifySize karena byte tercatat dijumlah, bukan cakupan.
 *  Segmen terbuka (end == Long.MAX_VALUE, warisan #748) diterima hanya
 *  sebagai segmen TERAKHIR — ia menutupi sampai EOF. Murni agar bisa
 *  di-unit-test. */
internal fun isSegmentPartitionValid(segments: List<DownloadSegment>, total: Long): Boolean {
    if (total <= 0 || segments.isEmpty()) return false
    val sorted = segments.sortedBy { it.start }
    if (sorted.first().start != 0L) return false
    for (i in sorted.indices) {
        val seg = sorted[i]
        if (seg.start < 0 || seg.end < seg.start) return false
        if (i > 0) {
            val prev = sorted[i - 1]
            if (prev.end == Long.MAX_VALUE) return false // terbuka bukan terakhir
            if (seg.start != prev.end + 1) return false
        }
        if (i == sorted.lastIndex && seg.end != Long.MAX_VALUE && seg.end != total - 1) {
            return false
        }
    }
    return true
}

/** Normalisasi rencana segmen warisan terhadap total yang diketahui
 *  (issue #1740): segmen ber-end terbesar yang melewati total — bentuk
 *  ekstremnya segmen terakhir ber-end Long.MAX_VALUE yang diterima
 *  parseSegments — tak pernah bisa divonis tuntas oleh downloadSegment
 *  (panjangnya jenuh di Long.MAX_VALUE), jadi unduhannya gagal permanen
 *  walau byte-nya utuh. Bila total diketahui, end segmen itu dijepit ke
 *  total - 1; progres byte-nya dipertahankan (hanya dijepit ke panjang
 *  barunya). Total tak diketahui / rencana sudah pas / start segmen
 *  sudah di luar total -> daftar dikembalikan apa adanya. Murni agar
 *  bisa di-unit-test; nilai harapan dibuktikan port Python 1:1
 *  (audit-dm-20261205/port-1740.py). */
internal fun clampSegmentEndsToTotal(
    segments: List<DownloadSegment>,
    total: Long
): List<DownloadSegment> {
    if (total <= 0 || segments.isEmpty()) return segments
    val lastEnd = total - 1
    val idx = segments.indices.maxByOrNull { segments[it].end } ?: return segments
    val seg = segments[idx]
    if (seg.end <= lastEnd) return segments
    val newLen = segmentLength(seg.start, lastEnd)
    if (newLen <= 0) return segments
    val fixed = seg.copy(end = lastEnd, downloaded = minOf(seg.downloaded, newLen))
    return segments.mapIndexed { i, s -> if (i == idx) fixed else s }
}

/** Byte resume segmen yang boleh dipercaya (issue #1427): catatan tak
 *  pernah negatif, tak melebihi byte yang sungguh tersedia ([available] =
 *  isi part warisan saat migrasi; panjang segmen pada jalur normal karena
 *  berkas tunggal sudah divalidasi utuh di persiapan), dan tak melebihi
 *  panjang segmennya. Murni agar bisa di-unit-test; nilai harapan
 *  dibuktikan port Python 1:1 (audit-dm-r14/port-1427.py). */
internal fun segmentResumeBytes(recorded: Long, available: Long, segLen: Long): Long =
    minOf(
        recorded.coerceAtLeast(0L),
        available.coerceAtLeast(0L),
        segLen.coerceAtLeast(0L)
    )

/** Catatan segmen yang part warisannya hilang (issue #3048):
 *  dipertahankan hanya bila berkas tunggal sudah berukuran penuh
 *  sebelum migrasi berjalan (bukti byte segmen sudah tersalin ke
 *  dalamnya pada migrasi sebelumnya); tanpa bukti itu catatan tak
 *  bisa dipercaya dan dinolkan. Murni agar bisa di-unit-test;
 *  ekspektasi dibuktikan port Python 1:1
 *  (audit-dm-20261227-2/port-download-maraton10.py). */
internal fun legacyMissingPartDownloaded(
    recorded: Long,
    unifiedSizedBefore: Boolean
): Long = if (unifiedSizedBefore) recorded else 0L

/** Keputusan resume adaptif (issue #1434) dari keadaan temp + respons:
 *  APPEND = lanjutkan temp pada offsetnya (206 dengan awal cocok);
 *  206 TANPA Content-Range = FAIL (issue #1603, keputusan pemilik):
 *  badan tak terverifikasi — bisa isi penuh dari byte 0 atau sisa —
 *  jadi jangan dipercaya sebagai resume-append, tolak seperti CR
 *  malformed; FRESH = tulis respons ini dari nol (Range diabaikan
 *  server / unduhan baru / 206 yang memulai dari byte 0 walau temp
 *  berisi — badan adalah isi penuh dari awal, issue #1560); COMPLETE
 *  = temp sudah utuh (416 dengan total == ukuran temp); RESTART =
 *  temp tak cocok (416 lain) — buang temp, ulangi tanpa Range; FAIL =
 *  respons tak bisa dipakai. Murni agar bisa di-unit-test; nilai
 *  harapan dibuktikan port Python 1:1 (audit-dm-r14/port-1434.py;
 *  tabel #1560 di audit-dm-20261204/port-1560.py). */
internal enum class AdaptiveResumeAction { APPEND, FRESH, COMPLETE, RESTART, FAIL }

internal fun adaptiveResumeAction(
    existing: Long,
    code: Int,
    rangeStart: Long?,
    rangeTotal: Long?
): AdaptiveResumeAction = when {
    code == 206 ->
        when {
            // 206 tanpa Content-Range: awal tak diketahui — badan bisa
            // isi penuh atau sisa; menempelkannya mengkorup temp
            // (issue #1603). Tolak seperti CR malformed.
            rangeStart == null -> AdaptiveResumeAction.FAIL
            // 206 yang mengklaim total LEBIH KECIL dari awal Range
            // (issue #1627): server menyetujui resume dari byte
            // `existing` atas resource yang katanya hanya `rangeTotal`
            // — klaim yang bertentangan dengan dirinya sendiri.
            // Server patuh menjawab 416 untuk Range di luar EOF; yang
            // menjawab 206 begini berperilaku salah (resource menyusut).
            // Temp tak mungkin prefix resource sekarang, jadi buang dan
            // unduh ulang dari nol — vonis yang sama dengan temp basi
            // pada 416 (RESTART), bukan APPEND yang mempertahankan
            // prefix basi lalu lolos cek underrun satu arah
            // (`writtenBytes >= total` selalu benar karena
            // `total = rangeTotal` yang kecil).
            rangeStart == existing && rangeTotal != null && rangeTotal < existing ->
                AdaptiveResumeAction.RESTART
            rangeStart == existing -> AdaptiveResumeAction.APPEND
            // Server menghormati Range tetapi memulai dari byte 0:
            // badan = isi penuh, bisa ditulis segar seperti pola 200
            // (issue #1560). Offset menyimpang lain tetap FAIL.
            rangeStart == 0L -> AdaptiveResumeAction.FRESH
            else -> AdaptiveResumeAction.FAIL
        }
    code == 416 -> when {
        existing <= 0L -> AdaptiveResumeAction.FAIL
        rangeTotal != null && rangeTotal == existing -> AdaptiveResumeAction.COMPLETE
        else -> AdaptiveResumeAction.RESTART
    }
    // Hanya 200 yang berarti server mengabaikan Range dan mengirim
    // isi penuh (issue #2454): 2xx lain (204/205 tanpa badan, 201 dari
    // proksi aneh) bukan pengiriman berkas — memperlakukannya FRESH
    // menimpa temp resume menjadi kosong lalu gagal, menghancurkan
    // progres yang bisa dilanjutkan. FAIL mempertahankan temp.
    code == 200 -> AdaptiveResumeAction.FRESH
    else -> AdaptiveResumeAction.FAIL
}

/** Identitas resource temp adaptif yang disimpan di sidecar
 *  `<temp>.id` (issue #2858): ETag + total respons yang menghasilkan
 *  byte temp. Temp dipertahankan antar-attempt (#1434) tetapi URL
 *  kaki hasil ekstraksi ulang bisa menunjuk encode/bitrate lain —
 *  tanpa pembanding ini byte encode baru menempel ke prefix encode
 *  lama. Murni agar bisa di-unit-test. */
internal data class AdaptiveTempIdentity(val etag: String?, val total: Long)

/** Boleh menempelkan byte respons ini ke temp lama (issue #2858)?
 *  ETag kedua pihak ada = ETag yang memutuskan (total boleh beda
 *  klaim); selain itu total kedua pihak dikenal wajib sama persis.
 *  Tak ada pembanding yang bisa dinilai (temp warisan tanpa
 *  sidecar, server tanpa ETag/total) = TIDAK boleh — temp dibuang
 *  dan diunduh ulang dari nol daripada menempel buta. Murni agar
 *  bisa di-unit-test. */
internal fun adaptiveIdentityMatches(
    storedEtag: String?,
    storedTotal: Long,
    respEtag: String?,
    respTotal: Long
): Boolean {
    val stored = normalizeEtagForCompare(storedEtag)
    val resp = normalizeEtagForCompare(respEtag)
    if (stored != null && resp != null) return stored == resp
    if (storedTotal > 0 && respTotal > 0) return storedTotal == respTotal
    return false
}

/** Serialisasi sidecar identitas: baris total lalu ETag mentah
 *  (boleh kosong). Murni agar bisa di-unit-test. */
internal fun encodeAdaptiveIdentity(etag: String?, total: Long): String =
    "$total\n${etag?.trim().orEmpty()}"

/** Baca sidecar identitas; bentuk rusak = null (tak terverifikasi,
 *  vonis adaptiveIdentityMatches menolak tempel). Murni agar bisa
 *  di-unit-test. */
internal fun parseAdaptiveIdentity(text: String): AdaptiveTempIdentity? {
    val lines = text.split("\n", limit = 2)
    val total = lines[0].trim().toLongOrNull() ?: return null
    if (total < 0) return null
    val etag = lines.getOrNull(1)?.trim()?.takeIf { it.isNotEmpty() }
    return AdaptiveTempIdentity(etag, total)
}

/** Total efektif progres adaptif (issue #1428, diperluas diagnosis
 *  bug-99 A3): bila total KEDUA berkas (video + audio) sudah dikenal,
 *  penyebut dikunci ke jumlah keduanya — laporan dari sisi mana pun
 *  tak lagi membuat persen melonjak/mundur karena penyebut berganti
 *  per pelapor, dan byte selesai tak dihitung ganda. Bila baru satu
 *  sisi yang dikenal, perilaku #1428 berlaku: byte berkas selesai +
 *  Content-Length berkas yang sedang diunduh. Content-Length tak
 *  dikenal (0/-1) menghasilkan 0 = total tak diketahui secara jujur —
 *  bukan estimasi. Murni agar bisa di-unit-test; nilai harapan
 *  dibuktikan port Python 1:1 (bug-99/port-mux-progress.py). */
/** Byte terunduh gabungan fase unduh adaptif (issue #1484): jumlah
 *  posisi berkas mutakhir KEDUA sisi (video + audio), dijepit tak
 *  negatif dan jenuh. Pengganti rumus lama "byte sisi tuntas + byte
 *  pelapor" yang menghilangkan sisi konkuren yang sedang berjalan —
 *  byte tampil mundur-mundur saat pelapor berganti dan turunan
 *  kecepatan/ETA ikut rusak. Persen tetap ditahan monoton oleh
 *  muxMonotonicPercent (#1481) dan penyebut oleh muxEffectiveTotal.
 *  Murni agar bisa di-unit-test; nilai harapan dibuktikan port
 *  Python 1:1 (audit-dm-r17/port_1484.py). */
internal fun muxCombinedBytes(videoBytes: Long, audioBytes: Long): Long =
    saturatingAdd(videoBytes.coerceAtLeast(0), audioBytes.coerceAtLeast(0))

internal fun muxEffectiveTotal(
    completedBytes: Long,
    currentFileTotal: Long,
    videoTotal: Long,
    audioTotal: Long
): Long = when {
    // Jumlah jenuh (issue #2674): Content-Length raksasa dari
    // server tak boleh membungkus total gabungan jadi negatif.
    videoTotal > 0 && audioTotal > 0 -> saturatingAdd(videoTotal, audioTotal)
    currentFileTotal > 0 ->
        saturatingAdd(completedBytes.coerceAtLeast(0), currentFileTotal)
    else -> 0L
}

/** Persen tampilan fase unduh adaptif yang monoton (issue #1481):
 *  persen mentah dari byte/total efektif dijepit [0, 99] (100 hanya
 *  dari state COMPLETED), lalu ditahan pada [peakPercent] — persen
 *  tertinggi yang sudah diterbitkan attempt ini. Tanpa lantai ini,
 *  jendela registrasi total sisi kedua membuat penyebut melonjak
 *  (mis. 400 -> 800) dan persen yang sudah tampil mundur sesaat
 *  (25% -> 12,5%) tanpa satu byte pun hilang — sisa gejala bug-99 A3.
 *  Murni agar bisa di-unit-test; nilai harapan dibuktikan port
 *  Python 1:1 (audit-dm-r16/port_mux_monotonic.py). */
internal fun muxMonotonicPercent(
    downloaded: Long,
    effTotal: Long,
    peakPercent: Int
): Int {
    val raw = if (effTotal > 0 && downloaded > 0) {
        // BigInteger agar downloaded*100 tak meluap untuk total
        // raksasa klaim server (issue #2674); safeMulDiv jenuh ke
        // MAX pada bentuk ini (sisa besar x 100) sehingga persen
        // setengah jalan terbaca 99. Tick progres 1x/detik, alokasi
        // kecil ini tak berarti dibanding jaringan.
        (BigInteger.valueOf(downloaded) * BigInteger.valueOf(100) /
            BigInteger.valueOf(effTotal)).toInt().coerceIn(0, 99)
    } else {
        0
    }
    return maxOf(raw, peakPercent.coerceIn(0, 99))
}

/** Persen tampilan fase gabung (remux) adaptif: byte sampel tersalin
 *  dipetakan linear ke pita [startPercent..99] — persen tak pernah
 *  mundur dari akhir fase unduh, dan 100 hanya lahir dari state
 *  COMPLETED (finishMuxed). Total sumber tak dikenal menghasilkan
 *  startPercent: fase gabung tampil diam di persen awalnya, bukan
 *  angka palsu. Murni agar bisa di-unit-test; nilai harapan dibuktikan
 *  port Python 1:1 (bug-99/port-mux-progress.py). */
internal fun muxMergePercent(copiedBytes: Long, totalBytes: Long, startPercent: Int): Int {
    val start = startPercent.coerceIn(0, 99)
    if (totalBytes <= 0) return start
    val copied = copiedBytes.coerceIn(0L, totalBytes)
    return start + safeMulDiv(copied, (99 - start).toLong(), totalBytes).toInt()
}

/** URL koneksi untuk attempt berjalan (issue #1446): URL efektif hasil
 *  redirect yang ditangkap koneksi pertama attempt (probe) dipakai ulang
 *  koneksi-koneksi berikutnya pada attempt yang sama, supaya rantai
 *  redirect yang sama tidak dipecahkan ulang oleh probe + tiap segmen +
 *  tiap retry. Tangkapan hanya berlaku selama URL item belum berubah
 *  sejak awal attempt ([currentItemUrl] masih sama dengan
 *  [attemptOriginUrl]) — URL item yang diganti di tengah attempt (mis.
 *  re-extract URL segar) membuat tangkapan basi dan harus dibuang.
 *  Tangkapan literal IP dari asal ber-hostname juga dibuang: itu
 *  literal pinning, bukan URL efektif (issue #2797).
 *  Murni agar bisa di-unit-test; nilai harapan dibuktikan port Python
 *  1:1 (audit-dm-r15/port-1446.py, audit-dm-20261225-6/port-2797.py). */
internal fun attemptConnectionUrl(
    currentItemUrl: String,
    attemptOriginUrl: String,
    capturedUrl: String?
): String {
    if (capturedUrl.isNullOrEmpty() || currentItemUrl != attemptOriginUrl) {
        return currentItemUrl
    }
    // Tangkapan literal IP dari asal ber-hostname adalah literal
    // hasil pinning (conn.url), bukan URL efektif (issue #2797):
    // memakainya membuang Host/SNI/verifikasi hostname. Asal yang
    // memang literal IP tetap boleh menangkap literal lain.
    val capturedHost = urlHostOf(capturedUrl)
    val originHost = urlHostOf(attemptOriginUrl)
    if (capturedHost.isNotEmpty() && originHost.isNotEmpty() &&
        isIpLiteral(capturedHost) && !isIpLiteral(originHost)
    ) {
        return currentItemUrl
    }
    return capturedUrl
}

/** Penolakan resume sejati dari lapis koneksi (server/proxy tak layani Range).
 *  SENGAJA tidak mencakup "stopped supporting Range" — itu pesan retry-able
 *  internal (URL segar sudah dipasang, tinggal coba lagi); bila ikut match,
 *  handleFailure langsung FAILED tanpa memberi kesempatan pada URL segar.
 *  Murni agar bisa di-unit-test. */
internal fun isRangeRejectError(message: String?): Boolean {
    if (message.isNullOrBlank()) return false
    return message.contains("does not support Range", ignoreCase = true) ||
        message.contains("HTTP 416", ignoreCase = true) ||
        message.contains("refused resume", ignoreCase = true)
}

/** Kegagalan HTTP yang bersifat per-URL (issue #544): URL ini
 *  sendiri yang mati/ditolak — 404/410 (hilang permanen), 403
 *  (hotlink; 403 googlevideo sudah ditangani cabang khusus sebelum
 *  gerbang mirror), dan 5xx (sisi server host ini) — jadi mirror
 *  layak dicoba. Kode lain (401/407 kredensial, 429 batas laju)
 *  sengaja tidak ikut: akan sama saja di mirror. Murni agar bisa
 *  di-unit-test. */
internal fun isHttpMirrorFailoverError(message: String?): Boolean {
    if (message.isNullOrBlank()) return false
    val code = Regex("""HTTP (\d{3})""").find(message)?.groupValues?.get(1)?.toIntOrNull()
        ?: return false
    return code == 404 || code == 410 || code == 403 || code in 500..599
}

/** Ekor terpotong (server menutup koneksi sebelum Content-Length terpenuhi):
 *  transient seperti putus jaringan — partial tetap valid, jadi setelah retry
 *  habis jangan FAILED melainkan PAUSED agar auto-lanjut saat koneksi pulih.
 *  Murni agar bisa di-unit-test. */
/** Pola pesan segmen terpotong milik sendiri (issue #1213). */
private val SEGMENT_INCOMPLETE_RE = Regex("Segment \\d+ incomplete")

internal fun isTailIncompleteError(message: String?): Boolean {
    if (message.isNullOrBlank()) return false
    // Berjangkar pada dua bentuk pesan produsen sendiri (issue #1213,
    // kelas #1186): substring telanjang "incomplete" atas seluruh
    // pesan ikut mengubah galat asing yang kebetulan memuat kata itu
    // menjadi PAUSED auto-lanjut, sehingga kegagalan permanen tak
    // pernah tampil sebagai FAILED.
    return message.startsWith("Size mismatch") ||
        SEGMENT_INCOMPLETE_RE.containsMatchIn(message)
}

/** Layakkah rekonsiliasi startup memulihkan cadangan pendahulu ke
 *  target (issue #1620)? Target yang dihapus tanpa periksa berarti
 *  berkas baru yang sah (ditulis sesudah proses mati — mis. unduh
 *  ulang manual nama sama) ikut hilang permanen. Pulihkan hanya bila
 *  target masih tampak seperti byte penerus yang gagal:
 *  - tak ada item hidup lain yang menunjuk path ini sebagai berkas
 *    terbitnya (unduh ulang via aplikasi yang sudah selesai), dan
 *  - bila total tercatat bermakna (total > 0, jalur bukan muxed),
 *    ukuran target sama dengan total itu — berkas terbitan penerus
 *    yang gagal ukurannya == total (verifySize lolos sebelum publish).
 *  Tanpa sinyal (total tak diketahui / muxed — remux mengubah ukuran),
 *  perilaku lama dipertahankan (pulihkan). Bila ragu, JANGAN hapus:
 *  melewatkan pemulihan hanya menunda (cadangan tetap ada untuk
 *  percobaan ulang penerus), sementara menghapus berkas baru tak bisa
 *  diurungkan. Murni agar bisa di-unit-test. */
internal fun shouldRestorePredecessor(
    targetExists: Boolean,
    targetLength: Long,
    successorTotalBytes: Long,
    successorIsMuxed: Boolean,
    pathOwnedByOtherLiveItem: Boolean
): Boolean {
    // Kepemilikan menang duluan: path milik item hidup lain JANGAN
    // dipulihkan apa pun kondisi target — bila target tak ada pun
    // pemulihan tak punya arti, dan bila ada itu berkas item lain
    // yang sah (issue #1620). Cek !targetExists baru sesudahnya.
    if (pathOwnedByOtherLiveItem) return false
    if (!targetExists) return true
    if (!successorIsMuxed && successorTotalBytes > 0 && targetLength != successorTotalBytes) {
        return false
    }
    return true
}

/** Samakan ETag untuk perbandingan lemah (issue #1621): prefix `W/`
 *  (weak validator, RFC 9110) dicopot + spasi dipangkas — `W/"abc"`
 *  dan `"abc"` adalah validator yang sama untuk perbandingan lemah,
 *  jadi server yang berganti-ganti bentuk tak boleh memicu "versi
 *  baru" (dan unduh ulang) tiap tick. Tanda kutip dipertahankan:
 *  `"abc"` vs `abc` tanpa kutip adalah nilai yang berbeda. Blank
 *  (null/kosong) tetap null — pemanggil sudah menjaga sisi blank
 *  dengan isNotBlank/isNullOrBlank. Murni agar bisa di-unit-test. */
internal fun normalizeEtagForCompare(etag: String?): String? {
    val t = etag?.trim() ?: return null
    if (t.isEmpty()) return null
    return if (t.startsWith("W/", ignoreCase = true)) t.substring(2).trim() else t
}

/** ETag yang layak disimpan (issue #2203): nilai di atas plafon
 *  [DownloadItemCodec.MAX_ETAG_CHARS] dibuang (null = tak ada ETag),
 *  bukan dipangkas — ETag terpotong tak akan pernah cocok saat
 *  perbandingan resume/monitor, sehingga resume yang sah malah
 *  diinvalidasi dan unduhan diulang dari nol. Dipakai di semua situs
 *  yang menyimpan ETag ke item (headersOf + pemanggil finishSingle);
 *  UrlProbe sengaja tak dicap — nilainya transien (hanya perbandingan
 *  monitor) dan tak pernah masuk blob. Murni agar bisa di-unit-test. */
internal fun cappedEtag(raw: String?): String? =
    raw?.takeIf { it.length <= DownloadItemCodec.MAX_ETAG_CHARS }

/** Batas efektif throttle sesudah limit global berubah (issue #1622):
 *  item ber-limit per-item (>0) tak tersentuh — mode per-item menang
 *  atas global, jadi kembalikan null (pemanggil melewatinya). Item
 *  tanpa limit per-item mengikuti limit global (mode global, atau 0 =
 *  mati bila global dimatikan). Murni agar bisa di-unit-test. */
internal fun refreshedGlobalThrottle(itemLimitKbps: Int, globalLimitKbps: Int): Int? =
    if (itemLimitKbps > 0) null else globalLimitKbps

/** Terapkan limit/prioritas ke satu item dalam daftar (issue #2057):
 *  kembalikan null bila id tak dikenal, daftar baru dengan item itu
 *  diubah bila ketemu (daftar asal tak disentuh, item lain tak berubah).
 *  Cermin murni dari keputusan `setLimitAndPriority` — yang memakai
 *  `updateItem` dengan semantik cari-atau-null yang sama (`indexOfFirst`
 *  lalu null bila < 0) — supaya perilaku "id tak dikenal = no-op yang
 *  dilaporkan" terkunci di tes JVM: engine butuh Context sehingga tak
 *  bisa diinstansiasi tanpa Robolectric (yang tidak dipakai repo ini). */
internal fun applyLimitAndPriority(
    items: List<DownloadItem>,
    id: String,
    speedLimitKbps: Int,
    priority: Int
): List<DownloadItem>? {
    val idx = items.indexOfFirst { it.id == id }
    if (idx < 0) return null
    val copy = ArrayList(items)
    copy[idx] = items[idx].copy(speedLimitKbps = speedLimitKbps, priority = priority)
    return copy
}

/** Berhenti menulis karena ruang berjalan menipis (issue #1624)?
 *  Aturan yang sama dengan penjaga di runSingle dan downloadSegment:
 *  berhenti begitu ruang bebas volume tulis menyentuh cadangan
 *  MIN_FREE_BYTES. Baca gagal (null) = lewati cek tick ini
 *  — kegagalan StatFs sesaat tak boleh terbaca ruang 0 (issue #810).
 *  Murni agar bisa di-unit-test. */
internal fun isStorageAlmostFull(freeBytes: Long?, minFreeBytes: Long): Boolean =
    freeBytes != null && freeBytes < minFreeBytes

/** Hasil mux sebesar [muxBytes] muat di ruang temp segar
 *  [freeBytes] sesudah cadangan (issue #2730)? Dinilai sebelum
 *  remux untuk total tak dikenal yang tak mengklaim di muka.
 *  Murni agar bisa di-unit-test. */
internal fun muxOutputFitsTemp(freeBytes: Long, muxBytes: Long, minFreeBytes: Long): Boolean =
    muxBytes <= (freeBytes - minFreeBytes).coerceAtLeast(0)

/** Kunci ember penjaga ruang agregat dari path direktori tulis
 *  (issue #2799): per VOLUME, bukan per direktori — kunci lama
 *  path induk membuat lima unduhan di lima folder sevolume
 *  masing-masing berember sendiri dan overshoot cadangan membengkak
 *  sebanding jumlah folder. Internal (emulated/self/sdcard/data,
 *  satu partisi userdata) satu ember; volume sekunder per segmen
 *  /storage/<id> (termasuk pandangan /mnt/media_rw dan
 *  /mnt/runtime); path tak dikenal per dua segmen pertama.
 *  Murni agar bisa di-unit-test; nilai harapan dibuktikan port
 *  Python 1:1 (audit-dm-20261225-6/port-2799.py). */
internal fun aggregateVolumeKey(path: String): String {
    val seg = path.trim().trimEnd('/').split('/').filter { it.isNotEmpty() }
    if (seg.isEmpty()) return ""
    if (seg[0] == "storage" && seg.size >= 2) {
        return if (seg[1] == "emulated" || seg[1] == "self") "internal"
        else "storage:" + seg[1].lowercase(Locale.ROOT)
    }
    if (seg[0] == "sdcard" || seg[0] == "data") return "internal"
    if (seg[0] == "mnt" && seg.size >= 2) {
        if (seg[1] == "media_rw" && seg.size >= 3) {
            return "storage:" + seg[2].lowercase(Locale.ROOT)
        }
        if (seg[1] == "sdcard" || seg[1] == "emulated") return "internal"
        if (seg[1] == "runtime" && seg.size >= 4) {
            val tail = seg.drop(3)
            return if (tail[0] == "emulated" || tail[0] == "self") "internal"
            else "storage:" + tail[0].lowercase(Locale.ROOT)
        }
        // Pandangan per-pengguna (issue #2860): /mnt/user/<uid>/
        // emulated/<uid> adalah volume internal yang sama, dan
        // /mnt/user/<uid>/<id-volume> volume sekunder yang sama —
        // tanpa ini keduanya berember sendiri dari pandangan
        // /storage-nya.
        if (seg[1] == "user" && seg.size >= 4) {
            val tail = seg.drop(3)
            return if (tail[0] == "emulated" || tail[0] == "self") "internal"
            else "storage:" + tail[0].lowercase(Locale.ROOT)
        }
    }
    return "path:/" + seg.take(2).joinToString("/")
}

/** Ember volume tujuan publish SEBELUM salinan berjalan (issue
 *  #2860): folderPath eksplisit menentukan embernya (m: = MediaStore
 *  volume utama); tujuan download/internal = internal; kaskade
 *  bawaan bisa mendarat di folder teks atau internal (folder kustom
 *  SAF tak dikenal volumenya dari sini) jadi kedua kandidat dicatat
 *  — catatan berlebih hanya memajukan cek ruang segar penulis
 *  paralel, vonis berhenti tetap mensyaratkan ruang segar sungguhan
 *  di bawah cadangan. Murni agar bisa di-unit-test. */
internal fun publishAggregateBuckets(
    folderPath: String,
    destination: String,
    textFolder: String?
): List<String> {
    val fp = folderPath.trim()
    if (fp.isNotEmpty()) {
        if (fp.startsWith("m:")) return listOf("internal")
        return listOf(aggregateVolumeKey(fp.removePrefix("f:")))
    }
    if (destination == "download" || destination == "internal") {
        return listOf("internal")
    }
    val buckets = mutableListOf<String>()
    textFolder?.takeIf { it.isNotBlank() }?.let {
        buckets += aggregateVolumeKey(it.trim().removePrefix("f:"))
    }
    buckets += "internal"
    return buckets.distinct()
}

/** Penjaga ruang AGREGAT antar unduhan paralel (issue #2736):
 *  plafon snapshot per-attempt tak dijumlah antar attempt, jadi
 *  lima unduhan chunked/segmen dari server cepat masing-masing
 *  berplafon ruang-cadangan yang sama dan penjaga berkala
 *  1 detik adalah satu-satunya rem gabungan — agregat tulis
 *  cepat bisa melewati cadangan jauh sebelum tick berikutnya.
 *  Penjaga ini menghitung byte tertulis gabungan per volume;
 *  tiap [thresholdBytes] byte agregat, ruang bebas SEGAR volume
 *  itu dinilai sekali dan tulis berhenti bila sudah di bawah
 *  cadangan. Overshoot melewati cadangan dengan demikian
 *  terikat ±satu ambang + chunk berjalan, berapa pun kecepatan
 *  dan jumlah unduhan paralelnya. Baca ruang gagal (null) tak
 *  memvonis (pola #810). Murni agar bisa di-unit-test. */
internal class AggregateSpaceGuard(
    private val minFreeBytes: Long,
    private val thresholdBytes: Long = 4L * 1024 * 1024
) {
    private val sinceCheckByVolume = HashMap<String, Long>()

    /** True bila tulis harus berhenti: ambang agregat tercapai
     *  dan ruang segar di bawah cadangan. */
    @Synchronized
    fun noteWritten(
        volumeKey: String,
        bytes: Long,
        freeBytes: () -> Long?
    ): Boolean {
        val total = (sinceCheckByVolume[volumeKey] ?: 0L) + bytes
        if (total < thresholdBytes) {
            sinceCheckByVolume[volumeKey] = total
            return false
        }
        sinceCheckByVolume[volumeKey] = 0L
        val free = freeBytes()
        return free != null && free < minFreeBytes
    }
}

/** Anggaran ruang BERSAMA video+audio adaptif paralel (issue
 *  #2667): kedua sisi dulu masing-masing menilai klaimnya terhadap
 *  snapshot ruang bebas penuh yang sama, jadi 600+600 MB lolos pada
 *  ruang 1 GB dan bersama mengisi disk melewati cadangan; hasil
 *  mux (~jumlah keduanya) pun dinilai per-sisi terhadap snapshot
 *  tujuan yang sama. Kini klaim byte-baru (volume temp), klaim
 *  total penuh (volume tujuan hasil mux), dan tulis aktual
 *  gabungan (chunked/overrun tanpa klaim) masing-masing dijumlah
 *  atomik dan dibatasi snapshot dikurangi cadangan. Klaim
 *  nonpositif (tak dikenal) tak menolak — tulis aktual yang
 *  menjaganya. Murni agar bisa di-unit-test. */
internal class AdaptiveSharedBudget(
    val tempFreeBytes: Long,
    val destFreeBytes: Long,
    minFreeBytes: Long
) {
    private val tempCap = (tempFreeBytes - minFreeBytes).coerceAtLeast(0)
    private val destCap = (destFreeBytes - minFreeBytes).coerceAtLeast(0)
    private val claimedNew = AtomicLong(0)
    private val claimedTotal = AtomicLong(0)
    private val written = AtomicLong(0)

    // Klaim CAS tanpa overflow: klaim raksasa dekat Long.MAX_VALUE
    // tak boleh membungkus jumlah gabungan jadi negatif lalu lolos.
    fun claimNewBytes(bytes: Long): Boolean = claim(claimedNew, bytes, tempCap)

    /** Klaim salinan hasil mux di volume temp (issue #2730):
     *  berbagi penghitung yang sama dengan byte baru, karena jejak
     *  temp saat remux = temp video+audio + hasil mux. */
    fun claimMuxBytes(bytes: Long): Boolean = claim(claimedNew, bytes, tempCap)

    fun claimTotal(bytes: Long): Boolean = claim(claimedTotal, bytes, destCap)

    private fun claim(counter: AtomicLong, bytes: Long, cap: Long): Boolean {
        if (bytes <= 0) return true
        while (true) {
            val current = counter.get()
            // Klaim yang gagal tetap tercatat agar pesan gabungan
            // pemanggil menunjukkan jumlah sebenarnya; jenuh di
            // Long.MAX_VALUE, bukan membungkus.
            val next = if (bytes > Long.MAX_VALUE - current) {
                Long.MAX_VALUE
            } else {
                current + bytes
            }
            if (counter.compareAndSet(current, next)) return next <= cap
        }
    }

    fun tryWrite(bytes: Long): Boolean {
        while (true) {
            val current = written.get()
            if (bytes > tempCap - current) return false
            if (written.compareAndSet(current, current + bytes)) return true
        }
    }

    fun claimedNewBytes(): Long = claimedNew.get()
    fun claimedTotalBytes(): Long = claimedTotal.get()
}

/** Awalan peringatan overrun ukuran (issue #1629) — dipakai
 *  verifyChecksum untuk mencabut peringatan hanya bila error saat ini
 *  memang peringatan itu. */
internal const val SIZE_OVERRUN_WARNING_PREFIX = "Warning: received "

/** Berkas di disk lebih pendek dari klaim Content-Length (issue #1851):
 *  penghitung byte segmen/single-stream saja tidak cukup — berkas bisa
 *  dipotong pihak luar sesudah penghitung dicatat (atau wilayah segmen
 *  ternyata nol pra-alokasi). Total tak dikenal (<= 0) tidak dinilai.
 *  Murni agar bisa di-unit-test. */
internal fun isFileShortOfTotal(actualLength: Long, total: Long): Boolean =
    total > 0 && actualLength < total

/** Cookie ini boleh dipersist (issue #1855): hanya cookie dengan maxAge
 *  > 0 (punya TTL eksplisit). Cookie sesi (maxAge <= 0, tanpa
 *  Expires/Max-Age) semestinya mati bersama proses — mempersistnya
 *  dengan TTL fallback 7 hari memperpanjang umur sesi yang direbut
 *  sampai seminggu. Murni agar bisa di-unit-test. */
internal fun shouldPersistCookie(maxAge: Long): Boolean = maxAge > 0

/** Peringatan penyimpanan kredensial lemah (issue #3043): latch
 *  kegagalan decrypt cookie ikut menyalakan peringatan walau blob
 *  cookie kini sudah tertulis ulang sehat — cookie persistennya
 *  tetap hilang dan pengguna wajib tahu. Murni agar bisa
 *  di-unit-test; ekspektasi dibuktikan port Python 1:1
 *  (audit-dm-20261227-2/port-download-maraton10.py). */
internal fun weakCredentialWarning(
    repositoryWeak: Boolean,
    weakCookieStorage: Boolean,
    cookieDecryptFailure: Boolean
): Boolean = repositoryWeak || weakCookieStorage || cookieDecryptFailure

/** Blob cookie tersimpan korup (issue #3044): parse JSON gagal
 *  sesudah decrypt — plaintext bukan array sah (korupsi isi/format
 *  asing hasil restore) — diperlakukan sama seperti decrypt gagal.
 *  Plaintext kosong non-enkripsi berarti memang tak ada cookie,
 *  bukan korup. Murni agar bisa di-unit-test; ekspektasi
 *  dibuktikan port Python 1:1
 *  (audit-dm-20261227-2/port-download-maraton10.py). */
internal fun storedCookieBlobCorrupt(
    plainBlank: Boolean,
    encrypted: Boolean,
    parseOk: Boolean
): Boolean = !parseOk && !(plainBlank && !encrypted)

/** Waktu kedaluwarsa absolut cookie dalam milidetik (issue #2444):
 *  [knownExpAt] yang sudah tercatat saat cookie dipasang/dimuat selalu
 *  menang — persist berikutnya tak boleh memperpanjang umur cookie
 *  dengan menulis sekarang + maxAge penuh (maxAge adalah durasi asal
 *  Set-Cookie, bukan sisa umur). Tanpa catatan, kedaluwarsa dihitung
 *  dari [now] + [maxAgeSec] detik dengan clamp anti-overflow untuk
 *  maxAge raksasa; maxAge <= 0 (cookie sesi/penghapus) menghasilkan 0.
 *  Murni agar bisa di-unit-test. */
internal fun cookieExpiryAtMillis(now: Long, maxAgeSec: Long, knownExpAt: Long?): Long {
    if (knownExpAt != null && knownExpAt > 0) return knownExpAt
    if (maxAgeSec <= 0) return 0L
    val maxSec = (Long.MAX_VALUE - now) / 1000L
    return now + minOf(maxAgeSec, maxSec) * 1000L
}

/** Flag skema cookie yang dipulihkan dari blob (issue #2082): blob
 *  baru membawa kunci "httpsSet" — pakai nilainya apa adanya; blob
 *  lama tanpa kunci itu dianggap dipasang lewat https
 *  (gagal-tertutup), jadi cookie lama tak terkirim plaintext lewat
 *  http sesudah restart. Harga yang dibayar: cookie lama yang
 *  memang dipasang lewat http ikut tertahan dari http sampai
 *  dipasang ulang lewat http — sesi https (kasus umum) tetap jalan
 *  normal. Murni agar bisa di-unit-test. */
internal fun restoredCookieSetHttps(hasFlag: Boolean, storedFlag: Boolean): Boolean =
    if (hasFlag) storedFlag else true

/** Jejak host-only cookie yang dipulihkan dari blob (issue #2137),
 *  cermin restoredCookieSetHttps (issue #2082): blob baru membawa
 *  kunci "hostOnly" — pakai nilainya apa adanya; blob lama tanpa
 *  kunci itu dipulihkan gagal-tertutup dari pasangan
 *  domain/origin yang tersimpan. Cookie host-only lama tersimpan
 *  dengan domain == origin (acceptedResponseCookies mengisi domain
 *  dengan host peminta), jadi domain==origin tak bisa dibedakan
 *  dari cookie ber-`Domain` yang Domain-nya sama persis dengan
 *  host pemasangnya — keduanya dianggap host-only: cookie itu
 *  hanya terkirim ke host persisnya sampai dipasang ulang dengan
 *  Domain secara eksplisit. Sebaliknya domain!=origin sudah pasti
 *  cookie ber-Domain (host-only lama tak pernah tersimpan dengan
 *  domain lebih pendek dari origin), jadi bukan host-only. Harga
 *  yang dibayar: cookie ber-`Domain=host` lama kehilangan kirim
 *  ke subdomain sampai dipasang ulang — sesi https (kasus umum)
 *  tetap jalan karena host persisnya tetap menerima. Murni agar
 *  bisa di-unit-test. */
internal fun restoredCookieHostOnly(
    hasFlag: Boolean,
    storedFlag: Boolean,
    domain: String,
    origin: String
): Boolean =
    if (hasFlag) storedFlag else domain == origin

/** Entri cookie tersimpan dari blob lama adalah cookie sesi (issue
 *  #1855): kunci maxAge ADA dan nilainya <= 0 — buang saat muat,
 *  jangan dihidupkan lagi dengan TTL legacy 7 hari. Entri format lama
 *  TANPA kunci maxAge bukan cookie sesi (fallback legacy tetap berlaku).
 *  Murni agar bisa di-unit-test. */
internal fun isStoredSessionCookie(hasMaxAge: Boolean, storedMaxAge: Long): Boolean =
    hasMaxAge && storedMaxAge <= 0

// Plafon jar cookie engine (issue #2500).
internal const val MAX_COOKIE_NAME_VALUE_CHARS = 4096
internal const val MAX_COOKIES_PER_DOMAIN = 50
internal const val MAX_COOKIES_TOTAL = 500
internal const val MAX_COOKIE_HEADER_CHARS = 16_384

/** Ukuran satu cookie layak simpan (issue #2500): nama+nilai
 *  dibatasi 4096 karakter (plafon per-cookie RFC 6265bis).
 *  Murni agar bisa di-unit-test. */
internal fun isCookieSizeAllowed(name: String, value: String): Boolean =
    name.length + value.length <= MAX_COOKIE_NAME_VALUE_CHARS

/** Identitas cookie nama+domain+path ternormalisasi (issue
 *  #2500): path kosong berarti "/". Murni agar bisa di-unit-test. */
internal fun cookieIdentityKey(name: String, domain: String, path: String): String =
    cookieOriginKey(name, domain) + "\u0000" + path.ifEmpty { "/" }

/** Cookie yang harus dibuang agar jar mematuhi plafon (issue
 *  #2500): yang kegedean selalu dibuang; sisanya dipertahankan
 *  sampai [MAX_COOKIES_PER_DOMAIN] per domain dan
 *  [MAX_COOKIES_TOTAL] total, dengan cookie yang sudah ada
 *  sebelum respons ini ([beforeIdentities]) dipertahankan lebih
 *  dulu daripada tanaman baru — server jahat tak bisa menggeser
 *  sesi sah yang sudah tersimpan. Murni agar bisa di-unit-test. */
internal fun cookiesToEvictForCaps(
    cookies: List<HttpCookie>,
    beforeIdentities: Set<String>
): List<HttpCookie> {
    val kept = BooleanArray(cookies.size)
    val keptPerDomain = HashMap<String, Int>()
    var keptTotal = 0
    for (pass in 0..1) {
        for (i in cookies.indices) {
            if (kept[i]) continue
            val cookie = cookies[i]
            if (!isCookieSizeAllowed(cookie.name, cookie.value.orEmpty())) continue
            val identity = cookieIdentityKey(
                cookie.name, cookie.domain.orEmpty(), cookie.path.orEmpty()
            )
            if ((pass == 0) != (identity in beforeIdentities)) continue
            val domain = cookie.domain.orEmpty().trim().lowercase(Locale.ROOT)
                .trimStart('.').trimEnd('.')
            if (keptTotal >= MAX_COOKIES_TOTAL ||
                (keptPerDomain[domain] ?: 0) >= MAX_COOKIES_PER_DOMAIN
            ) continue
            kept[i] = true
            keptTotal++
            keptPerDomain[domain] = (keptPerDomain[domain] ?: 0) + 1
        }
    }
    return cookies.filterIndexed { i, _ -> !kept[i] }
}

/** Kunci peta asal cookie (issue #2026): nama + domain ternormalisasi
 *  (huruf kecil, tanpa titik di depan/belakang) — bentuk yang sama
 *  dipakai saat mencatat asal di put(), saat persist, dan saat muat
 *  kembali, agar ketiganya cocok walau `Set-Cookie` menulis domain
 *  dengan huruf besar atau titik di depan. Murni agar bisa di-unit-test. */
internal fun cookieOriginKey(name: String, domain: String): String =
    name + "\u0000" + domain.trim().lowercase(Locale.ROOT).trimStart('.').trimEnd('.')

/** Parse + vonis `Set-Cookie`/`Set-Cookie2` atas host peminta
 *  (issue #2028): hanya cookie yang lolos kebijakan ber-scope #1956
 *  yang dikembalikan, dengan domain dinormalisasi (host-only ->
 *  host peminta; tanpa titik tepi — bentuk yang sama dengan
 *  [cookieIdentityKey]) dan path default platform bila tak disebut.
 *  Baris malformed dilewati, bukan menggagalkan panen. Jejak
 *  host-only (ada/tidaknya atribut Domain) TIDAK dibawa nilai
 *  kembalian ini — `HttpCookie` tak punya kolomnya — melainkan
 *  dicatat terpisah lewat [hostOnlyResponseCookieKeys] (issue
 *  #2137). Murni agar bisa di-unit-test. */
// Path default cookie tanpa atribut Path (issue #2501), meniru
// CookieManager.put platform: direktori URI permintaan dengan
// slash akhir ("/app/file" -> "/app/", "/file" -> "/").
// Murni agar bisa di-unit-test.
internal fun cookieDefaultPath(requestPath: String): String {
    if (requestPath.endsWith("/")) return requestPath
    val i = requestPath.lastIndexOf('/')
    return if (i > 0) requestPath.substring(0, i + 1) else "/"
}

internal fun acceptedResponseCookies(
    requestHost: String,
    responseHeaders: Map<String, List<String>>,
    scheme: String? = null,
    requestPath: String = "/"
): List<HttpCookie> {
    val origin = requestHost.trim().lowercase(Locale.ROOT).trimEnd('.')
    if (origin.isEmpty()) return emptyList()
    val accepted = ArrayList<HttpCookie>()
    for ((key, values) in responseHeaders) {
        if (key == null) continue
        if (!key.equals("Set-Cookie", ignoreCase = true) &&
            !key.equals("Set-Cookie2", ignoreCase = true)
        ) continue
        for (raw in values) {
            runCatching { HttpCookie.parse(raw) }.getOrNull()?.forEach { cookie ->
                // Tanpa Domain: domain efektif adalah host peminta.
                val domain = cookie.domain?.trim().orEmpty().ifEmpty { origin }
                    .trimStart('.').trimEnd('.')
                if (!SocialMediaExtractor.isDownloadCookieDomainAcceptable(origin, cookie.domain)) return@forEach
                // Secure dari origin http ditolak (issue #2449): atribut
                // itu perintah eksplisit "hanya https", dan origin
                // tak-aman yang memasangnya adalah server salah
                // konfigurasi atau MITM menanam fiksasi sesi.
                if (cookie.secure && scheme.equals("http", ignoreCase = true)) return@forEach
                // Plafon ukuran per-cookie (issue #2500).
                if (!isCookieSizeAllowed(cookie.name, cookie.value.orEmpty())) return@forEach
                cookie.domain = domain
                // Path default platform (issue #2501): direktori
                // URI permintaan, bukan selalu "/" — kunci metadata
                // ber-path harus cocok dengan path yang benar-benar
                // disimpan CookieManager.put.
                if (cookie.path.isNullOrEmpty()) {
                    cookie.path = cookieDefaultPath(requestPath)
                }
                accepted += cookie
            }
        }
    }
    return accepted
}

/** Pencocokan Path cookie ala RFC 6265 §5.1.4 (issue #2084):
 *  cocok bila request-path sama dengan cookie-path, atau
 *  cookie-path berujung `/` dan menjadi prefiks request-path,
 *  atau request-path diawali cookie-path + `/`. Prefiks mentah
 *  (`startsWith` saja) salah: cookie `Path=/app` ikut terkirim
 *  ke `/application` dan `/app-evil` di host yang sama. Klausul
 *  ujung-`/` dipertahankan agar cookie `Path=/app/` tetap
 *  terkirim ke `/app/x` — aturan singkat "sama atau diawali
 *  cookie-path + `/`" saja akan mematahkannya. Murni agar bisa
 *  di-unit-test. */
internal fun cookiePathMatches(requestPath: String, cookiePath: String): Boolean {
    if (requestPath == cookiePath) return true
    if (cookiePath.endsWith("/")) return requestPath.startsWith(cookiePath)
    return requestPath.startsWith(cookiePath + "/")
}

/** Nilai header `Cookie` dari store untuk target [targetHost]
 *  (issue #2028): saringan kirim milik sendiri, bukan perilaku
 *  `CookieManager.get` platform atas URI literal — domain dinilai
 *  kebijakan scope #1956 terhadap host ASAL (bukan IP pin), path
 *  harus cocok batas segmen RFC 6265 atas path target (issue #2084),
 *  kedaluwarsa dibuang, dan cookie yang
 *  dipasang lewat https tak boleh turun ke http (aturan #1924,
 *  lewat peta [httpsSet] berkunci [cookieIdentityKey]). Cookie
 *  ber-domain IP literal hanya cocok dengan target IP yang sama
 *  persis — tak pernah dengan hostname lain, walau berbagi IP.
 *  Murni agar bisa di-unit-test. */
internal fun jarCookieHeaderFor(
    cookies: List<HttpCookie>,
    targetHost: String,
    targetScheme: String,
    targetPath: String,
    httpsSet: Map<String, Boolean>,
    hostOnly: Map<String, Boolean> = emptyMap()
): String {
    val host = targetHost.trim().lowercase(Locale.ROOT).trimEnd('.')
    if (host.isEmpty()) return ""
    val path = targetPath.ifEmpty { "/" }
    val downgrade = targetScheme.equals("http", ignoreCase = true)
    val parts = ArrayList<String>()
    var headerChars = 0
    for (cookie in cookies) {
        if (cookie.hasExpired()) continue
        val domain = cookie.domain?.trim().orEmpty().trimStart('.').trimEnd('.')
        if (domain.isEmpty()) continue
        if (!SocialMediaExtractor.isDownloadCookieDomainAcceptable(host, domain)) continue
        // Host-only (issue #2137): `Set-Cookie` tanpa Domain hanya
        // boleh ke host persis pemasangnya (RFC 6265 §5.4) — suffix
        // -match di atas berlaku untuk cookie ber-Domain saja, jadi
        // di sini cookie host-only yang targetnya bukan host persis
        // dibuang. Bentuk `host.local` (host tanpa titik, lihat
        // isDownloadCookieDomainAcceptable) adalah host itu sendiri,
        // bukan subdomain, jadi tetap terkirim. Tanpa jejak di peta
        // [hostOnly] (pemanggil lama / cookie yang tak tercatat)
        // cookie diperlakukan sebagai ber-Domain — perilaku lama;
        // jalur engine selalu memasok peta yang dicatat
        // recordCookieOrigins, dan blob lama dipulihkan
        // gagal-tertutup lewat restoredCookieHostOnly.
        val originKey = cookieIdentityKey(cookie.name, domain, cookie.path.orEmpty())
        if (hostOnly[originKey] == true && domain != host &&
            !(!host.contains('.') && domain == "$host.local")
        ) continue
        val cookiePath = cookie.path.orEmpty().ifEmpty { "/" }
        if (!cookiePathMatches(path, cookiePath)) continue
        if (downgrade && httpsSet[originKey] == true) continue
        // Atribut Secure dihormati apa adanya (issue #2449): cookie
        // Secure yang tercatat httpsSet=false (dipasang lewat http
        // sebelum penolakan #2449, atau blob lama) tetap tak boleh
        // terkirim plaintext lewat http.
        if (downgrade && cookie.secure) continue
        // Plafon header kirim (issue #2500): jar yang terisi penuh
        // tak boleh menghasilkan header raksasa yang ditolak server
        // (431) untuk semua unduhan berikutnya ke domain itu.
        val part = cookie.name + "=" + cookie.value
        val addedChars = part.length + if (parts.isEmpty()) 0 else 2
        if (headerChars + addedChars > MAX_COOKIE_HEADER_CHARS) continue
        headerChars += addedChars
        parts += part
    }
    return parts.joinToString("; ")
}

/** Kunci cookie host-only dari `Set-Cookie` jawaban (issue #2137):
 *  kunci identitas nama+domain+path (lihat [cookieIdentityKey]) untuk
 *  tiap cookie yang lolos kebijakan ber-scope #1956 DAN dipasang
 *  TANPA atribut Domain — bentuk yang `acceptedResponseCookies`
 *  simpan dengan domain = host peminta sehingga jejaknya hilang.
 *  Parse-nya cermin `acceptedResponseCookies` (header dicari
 *  case-insensitive, baris malformed dilewati, vonis kebijakan
 *  yang sama) supaya kedua fungsi tak pernah berbeda pendapat
 *  tentang cookie mana yang diterima. Dipakai recordCookieOrigins
 *  untuk mengisi peta cookieHostOnly. Murni agar bisa
 *  di-unit-test. */
internal fun hostOnlyResponseCookieKeys(
    requestHost: String,
    responseHeaders: Map<String, List<String>>,
    requestPath: String = "/"
): Set<String> {
    val origin = requestHost.trim().lowercase(Locale.ROOT).trimEnd('.')
    if (origin.isEmpty()) return emptySet()
    val keys = HashSet<String>()
    for ((key, values) in responseHeaders) {
        if (key == null) continue
        if (!key.equals("Set-Cookie", ignoreCase = true) &&
            !key.equals("Set-Cookie2", ignoreCase = true)
        ) continue
        for (raw in values) {
            runCatching { HttpCookie.parse(raw) }.getOrNull()?.forEach { cookie ->
                // Tanpa Domain (null/kosong sesudah trim): host-only.
                // `Domain=` kosong ditolak kebijakan di bawah (bukan
                // host-only yang sah) sehingga tak masuk kunci.
                if (!cookie.domain.isNullOrBlank()) return@forEach
                if (!isCookieSizeAllowed(cookie.name, cookie.value.orEmpty())) return@forEach
                if (!SocialMediaExtractor.isDownloadCookieDomainAcceptable(origin, cookie.domain)) return@forEach
                keys += cookieIdentityKey(
                    cookie.name, origin,
                    cookie.path.orEmpty().ifEmpty { cookieDefaultPath(requestPath) }
                )
            }
        }
    }
    return keys
}

/** Nama cookie host-only yang get() bawaan akan bocor ke [host]
 *  (issue #2137): nama cookie yang jejaknya host-only DAN domainnya
 *  adalah suffix host target tanpa sama persis dengannya — persis
 *  cookie yang platform kirim ke subdomain lewat suffix-match
 *  padahal RFC 6265 §5.4 melarangnya. Cookie host-only untuk host
 *  target sendiri (termasuk bentuk `host.local` untuk host tanpa
 *  titik) TIDAK masuk — ia memang boleh terkirim ke sana. Dipakai
 *  get() CookieManager untuk menyaring nama itu dari header hasil
 *  platform, mengikuti pola httpsSetCookieNamesFor. Murni agar bisa
 *  di-unit-test. */
internal fun hostOnlyCookieNamesFor(
    host: String,
    hostOnly: Map<String, Boolean>
): Set<String> {
    val target = host.trim().lowercase(Locale.ROOT).trimEnd('.')
    if (target.isEmpty()) return emptySet()
    val names = HashSet<String>()
    for ((key, isHostOnly) in hostOnly) {
        if (!isHostOnly) continue
        val sep = key.indexOf('\u0000')
        if (sep < 0) continue
        val name = key.substring(0, sep)
        val domain = key.substring(sep + 1).substringBefore('\u0000')
        if (name.isEmpty() || domain.isEmpty()) continue
        if (domain == target) continue
        if (!target.contains('.') && domain == "$target.local") continue
        if (target.endsWith(".$domain")) names += name
    }
    return names
}

/** Buang pasangan cookie yang namanya ada di [httpsSetNames] dari
 *  satu nilai header `Cookie` ("nama=nilai; nama2=nilai2", issue
 *  #2028 — saringan turun-skema #1924 untuk `get()`). Pasangan
 *  malformed (tanpa '=') dipertahankan apa adanya, bukan dibuang;
 *  nilai berkutip ber-';' tak terpotong (issue #2672).
 *  Murni agar bisa di-unit-test. */
internal fun stripHttpsSetCookies(headerValue: String, httpsSetNames: Set<String>): String {
    if (httpsSetNames.isEmpty()) return headerValue
    val kept = ArrayList<String>()
    for (pair in splitCookiePairs(headerValue)) {
        val trimmed = pair.trim()
        if (trimmed.isEmpty()) continue
        val name = trimmed.substringBefore('=').trim()
        if (name.isNotEmpty() && name in httpsSetNames) continue
        kept += trimmed
    }
    return kept.joinToString("; ")
}

/** Pecah nilai header Cookie menjadi pasangan nama=nilai sadar
 *  kutip (issue #2672): nilai berkutip boleh mengandung ';'
 *  (sess="a;b") — split(';') naif memotong nilai itu dan
 *  membuang/mengubah pasangan berikutnya sehingga cookie sesi
 *  terkirim rusak. Titik koma di dalam kutip (termasuk sesudah
 *  kutip ter-escape \") bukan pemisah. Murni agar bisa
 *  di-unit-test. */
internal fun splitCookiePairs(headerValue: String): List<String> {
    val pairs = ArrayList<String>()
    val current = StringBuilder()
    var inQuotes = false
    var i = 0
    while (i < headerValue.length) {
        val c = headerValue[i]
        when {
            c == '\\' && inQuotes && i + 1 < headerValue.length -> {
                current.append(c)
                current.append(headerValue[i + 1])
                i += 2
                continue
            }
            c == '"' -> {
                inQuotes = !inQuotes
                current.append(c)
            }
            c == ';' && !inQuotes -> {
                pairs += current.toString()
                current.setLength(0)
            }
            else -> current.append(c)
        }
        i++
    }
    pairs += current.toString()
    return pairs
}

/** Nama cookie yang tercatat dipasang lewat https dan scope-nya
 *  mencakup [host] (issue #2028): kunci peta [httpsSet] adalah
 *  `nama + \u0000 + domain`, jadi nama hanya diambil bila
 *  domain-nya lolos kebijakan scope terhadap host ini — nama yang
 *  sama di domain lain tak boleh menular. Murni agar bisa
 *  di-unit-test. */
internal fun httpsSetCookieNamesFor(host: String, httpsSet: Map<String, Boolean>): Set<String> {
    val target = host.trim().lowercase(Locale.ROOT).trimEnd('.')
    if (target.isEmpty()) return emptySet()
    val names = HashSet<String>()
    for ((key, isHttps) in httpsSet) {
        if (!isHttps) continue
        val sep = key.indexOf('\u0000')
        if (sep < 0) continue
        val name = key.substring(0, sep)
        val domain = key.substring(sep + 1).substringBefore('\u0000')
        if (name.isEmpty() || domain.isEmpty()) continue
        if (SocialMediaExtractor.isDownloadCookieDomainAcceptable(target, domain)) {
            names += name
        }
    }
    return names
}

/** Entri cookie tersimpan boleh dimuat (issue #2026): asal pemasang
 *  harus ada DAN domain-nya lolos kebijakan ber-scope #1956 terhadap
 *  asal itu — aturan yang sama seperti put(). Entri warisan tanpa asal
 *  (blob pra-perbaikan ini) tak bisa dibuktikan sah: racun
 *  `Domain=victim.com` dari host asing tak bisa dibedakan dari cookie
 *  sah ber-Domain sama, jadi gagal-tertutup (dibuang). Murni agar bisa
 *  di-unit-test. */
internal fun isStoredCookieOriginAcceptable(origin: String?, domain: String): Boolean {
    val host = origin?.trim()?.lowercase(Locale.ROOT)?.trimEnd('.').orEmpty()
    if (host.isEmpty()) return false
    // Asal IP literal tak bisa dibuktikan (issue #2028): blob
    // pra-perbaikan menyimpan cookie host-only di bawah IP pin
    // (a-contoh.com tercatat ber-asal 1.2.3.4), tak bisa dibedakan
    // dari cookie sah host yang memang ber-IP itu — gagal-tertutup
    // (dibuang). Cookie host literal-IP tetap hidup di memori selama
    // proses berjalan (panen menyimpannya di bawah IP itu sebagai
    // identitas asal); hanya ketahanan lintas-restart yang hilang
    // dan sesi perlu login ulang sekali.
    if (isIpLiteral(host)) return false
    return SocialMediaExtractor.isDownloadCookieDomainAcceptable(host, domain)
}

/** Header kustom aman dipasang (issue #1856/#2673): nama wajib
 *  token RFC 9110 tak-kosong (huruf/angka + !#$%&'*+-.^_`|~) —
 *  nama ber-spasi/titik-dua/kontrol/non-ASCII membuat
 *  setRequestProperty platform melempar dan menggagalkan seluruh
 *  attempt yang lalu di-retry dengan header sama, alih-alih header
 *  itu saja yang dibuang. Nilai hanya HTAB/SP/VCHAR: kontrol
 *  lain (termasuk CR/LF penyuntik header), DEL, dan non-ASCII
 *  ditolak (issue #2963) — obs-text sah menurut RFC 9110
 *  tetapi implementasi header platform menolaknya dengan
 *  lemparan yang menggagalkan seluruh attempt.
 *  Murni agar bisa di-unit-test. */
internal fun isSafeCustomHeader(key: String, value: String): Boolean =
    key.isNotEmpty() && key.all {
        it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' ||
            it in "!#$%&'*+-.^_`|~"
    } && value.all { it == '\t' || it.code in 32..126 }

/** Peringatan overrun ukuran untuk pengguna (issue #1629): bila byte yang
 *  diterima melebihi klaim Content-Length, kembalikan kalimat peringatan;
 *  bila tidak (pas / kurang / total tak dikenal), null. Underrun bukan
 *  peringatan — ia digagalkan langsung oleh verifySize. Murni agar bisa
 *  di-unit-test. */
internal fun sizeOverrunWarning(downloaded: Long, total: Long): String? =
    if (total > 0 && downloaded > total) {
        SIZE_OVERRUN_WARNING_PREFIX +
            "${Formats.bytes(downloaded)}, server claimed ${Formats.bytes(total)} — " +
            "kept without checksum verification"
    } else {
        null
    }

/** Peringatan perlindungan latar gagal (issue #1631). */
internal const val FOREGROUND_START_WARNING =
    "Warning: foreground service failed to start — download may stall in background"

/** Item ini perlu ditandai saat perlindungan latar gagal (issue #1631)?
 *  Hanya item yang sedang/akan berjalan (PENDING/DOWNLOADING) dan yang
 *  belum membawa peringatan/galat lain — jangan menimpa peringatan
 *  berkas (#1629 overrun / #1630 sidecar) dengan peringatan lingkungan
 *  yang sementara. Murni agar bisa di-unit-test. */
internal fun shouldWarnForegroundStart(state: DownloadState, error: String?): Boolean =
    (state == DownloadState.PENDING || state == DownloadState.DOWNLOADING) &&
        error.isNullOrBlank()

/** Aksi atas mismatch checksum (issue #1630). */
internal enum class ChecksumMismatchAction { FAIL, WARN_AND_KEEP }

/** Aksi atas mismatch checksum menurut sumber ekspektasi (issue #1630):
 *  checksum yang diketik pengguna = niat eksplisit → gagalkan unduhan
 *  (FAIL, perilaku lama); sidecar di folder tujuan = tanpa provenans —
 *  siapa pun berakses tulis ke folder itu bisa menanam hash salah, dan
 *  sidecar basi dari versi lama berkas yang sama pun membingungkan —
 *  → peringatkan + pertahankan berkas (WARN_AND_KEEP). Murni agar bisa
 *  di-unit-test. */
internal fun checksumMismatchAction(fromSidecar: Boolean): ChecksumMismatchAction =
    if (fromSidecar) ChecksumMismatchAction.WARN_AND_KEEP else ChecksumMismatchAction.FAIL

/** Loop digest gagal karena zero-read beruntun (issue #3046):
 *  streak nol mencapai plafon yang sama dengan loop streaming
 *  lain. Murni agar bisa di-unit-test; ekspektasi dibuktikan
 *  port Python 1:1 (audit-dm-20261227-2/port-download-maraton10.py). */
internal fun digestZeroReadFailed(zeroStreak: Int, maxZeroReads: Int): Boolean =
    zeroStreak >= maxZeroReads

/** Peringatan mismatch sidecar untuk pengguna (issue #1630): berkas
 *  dipertahankan walau tak cocok dengan sidecar, karena sidecar bukan
 *  ekspektasi tepercaya. Murni agar bisa di-unit-test. */
internal fun sidecarMismatchWarning(algo: String): String =
    "Warning: sidecar checksum $algo mismatch — file kept (sidecar not trusted)"

/** Parse checksum yang diketik pengguna (issue #342/#925/#927/#928).
 *  Dipindah dari member privat ke top-level internal (issue #1679)
 *  agar keputusan malformed-vs-absent bisa diuji unit: null = tak
 *  ada checksum ATAU nilai cacat — pemanggil (verifyChecksum) wajib
 *  membedakan keduanya lewat isMalformedUserChecksum di bawah.
 *  Murni agar bisa di-unit-test. */
// Dikompilasi sekali: parseChecksum dipanggil per verifikasi
// (advis gerbang pola-boros atas Regex per-panggil, putaran 62).
private val CHECKSUM_LABEL_RE =
    Regex("^(md5|sha-?1|sha-?256)\\s*:\\s*", RegexOption.IGNORE_CASE)
private val WHITESPACE_RE = Regex("\\s+")

internal fun parseChecksum(raw: String): Pair<String, String>? {
    val clean = raw.trim()
    if (clean.isEmpty()) return null
    // Label longgar (issue #925): md5:/sha1:/sha-1:/sha256:/sha-256:
    // dengan spasi di sekitar titik dua ikut diterima — label
    // 'SHA-256: <hex>' itulah yang ditampilkan banyak situs, dan
    // sebelumnya gugur diam-diam menjadi "tanpa checksum".
    val labelMatch = CHECKSUM_LABEL_RE.find(clean)
    val labeledAlgo: String?
    val rest0: String
    if (labelMatch != null) {
        labeledAlgo = when (
            labelMatch.groupValues[1].lowercase(Locale.ROOT).replace("-", "")
        ) {
            "md5" -> "MD5"
            "sha1" -> "SHA-1"
            else -> "SHA-256"
        }
        rest0 = clean.substring(labelMatch.value.length)
    } else {
        labeledAlgo = null
        rest0 = clean
    }
    // Token pertama ala keluaran sha256sum ('<hex>  file.zip' /
    // '<hex> *file.zip', issue #925; pola yang sama dengan
    // sidecarChecksum #347). Hex berkelompok-spasi diterima hanya
    // bila SEMUA token hex dan gabungannya berpanjang sah.
    val tokens = rest0.trim().split(WHITESPACE_RE).filter { it.isNotEmpty() }
    if (tokens.isEmpty()) return null
    var candidate = tokens[0]
    // Token pertama yang sudah utuh (panjang sah sendirian) selalu
    // menang: gabungan hanya untuk hex yang memang terpotong
    // kelompok, bukan untuk menelan nama berkas hex sesudah hash
    // yang sudah lengkap (issue #927). Berlabel pun gabungan
    // diizinkan, dengan syarat panjang gabungan persis panjang
    // algoritma labelnya (issue #928).
    if (tokens.size > 1) {
        val labeledLen = when (labeledAlgo) {
            "MD5" -> 32
            "SHA-1" -> 40
            "SHA-256" -> 64
            else -> null
        }
        val joinWanted = if (labeledLen != null) {
            candidate.length != labeledLen
        } else {
            candidate.length != 32 && candidate.length != 40 &&
                candidate.length != 64
        }
        if (joinWanted) {
            val joined = tokens.joinToString("")
            val lenOk = if (labeledLen != null) {
                joined.length == labeledLen
            } else {
                joined.length == 32 || joined.length == 40 ||
                    joined.length == 64
            }
            if (lenOk &&
                joined.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }
            ) {
                candidate = joined
            }
        }
    }
    // Tanpa label: tebak algoritma dari panjang hex polos
    // (MD5 32, SHA-1 40, SHA-256 64). Sebelumnya nilai polos
    // selalu ditafsir MD5 sehingga hash SHA polos mustahil
    // cocok dan unduhan utuh terhapus (issue #342).
    val algo = labeledAlgo ?: when (candidate.length) {
        32 -> "MD5"
        40 -> "SHA-1"
        64 -> "SHA-256"
        else -> return null
    }
    val value = candidate.lowercase(Locale.ROOT)
    val expectedLen = when (algo) {
        "MD5" -> 32
        "SHA-1" -> 40
        else -> 64
    }
    // Validasi format eksak per algoritma: nilai cacat/non-hex
    // mengembalikan null (issue #342) — verifyChecksum membedakan
    // null ini dari "tak ada checksum" lewat isMalformedUserChecksum
    // (#1679) dan menggagalkannya, bukan meloloskannya.
    if (value.length != expectedLen ||
        !value.all { it in '0'..'9' || it in 'a'..'f' }
    ) return null
    return algo to value
}

/** True bila pengguna mengisi checksum tetapi nilainya tak bisa
 *  di-parse (issue #1679): typo satu karakter / label tak dikenal /
 *  panjang salah. Nilai seperti ini dulu dianggap "tanpa checksum"
 *  dan unduhan lolos tanpa verifikasi; kini verifyChecksum
 *  menggagalkannya eksplisit. Murni agar bisa di-unit-test. */
internal fun isMalformedUserChecksum(raw: String): Boolean =
    raw.isNotBlank() && parseChecksum(raw) == null

/** Siklus jeda-jaringan berikutnya (issue #1613): jeda yang datang
 *  sesudah progres nyata (byte bertambah sejak jeda terakhir) membuka
 *  hitungan baru (siklus 1) — unduhan besar di jaringan berkedip tak
 *  boleh mati karena jedanya. Jeda tanpa progres (host mati permanen,
 *  atau ekor selalu terpotong di titik yang sama sehingga byte yang
 *  sama diunduh ulang tiap siklus) menaikkan hitungan. */
internal fun nextNetworkPauseCycles(bytesNow: Long, bytesAtLastPause: Long, cyclesSoFar: Int): Int =
    if (bytesNow > bytesAtLastPause) 1 else cyclesSoFar + 1

/** Status yang boleh dijeda (issue #1616, pola #220): hanya antrean
 *  aktif. Dipakai pause() di dalam transform updateItem agar finalisasi
 *  yang mendarat di antara find() dan updateItem tak bisa ditimpa
 *  copy PAUSED. */
internal fun isPausableState(state: DownloadState): Boolean =
    state == DownloadState.DOWNLOADING || state == DownloadState.PENDING

/** Tick progres hanya boleh menulis item yang masih DOWNLOADING
 *  (issue #2343): pause yang mendarat antara ensureActive dan
 *  updateItem tak boleh ditimpa kembali DOWNLOADING (zombie tanpa
 *  job). Penjaga dinilai di dalam transform updateItem yang
 *  berjalan di bawah kunci engine, jadi atomik terhadap pause. */
internal fun isProgressTickState(state: DownloadState): Boolean =
    state == DownloadState.DOWNLOADING

/** Status yang boleh ditimpa penulisan kegagalan (issue #1769, pola
 *  #1616): hanya antrean aktif. handleFailure berjalan sinkron di
 *  dalam job attempt yang sedang dibatalkan — pause() yang mendarat
 *  di jendela itu menetapkan PAUSED + flushSave, tetapi kode
 *  non-suspend handleFailure yang terlanjur berjalan tak berhenti
 *  oleh cancel. Tanpa penjaga ini, cabang mirror/retry/terminal
 *  menimpa PAUSED menjadi PENDING/FAILED (token peluncuran ulang lalu
 *  menghidupkan lagi unduhan yang baru dijeda eksplisit) atau
 *  membangkitkan notifikasi gagal untuk unduhan yang dijeda. */
internal fun isFailureOverwritableState(state: DownloadState): Boolean =
    state == DownloadState.DOWNLOADING || state == DownloadState.PENDING

/** Monitor pendahulu boleh dihidupkan lagi dari handleFailure (issue
 *  #2453)? Hanya bila penerus benar-benar mendarat FAILED terminal.
 *  Pause/cancel pengguna yang memenangkan balapan kegagalan membuat
 *  updateItem mempertahankan PAUSED/CANCELLED (penjaga
 *  isFailureOverwritableState) — penerus masih ada, jadi monitor
 *  pendahulu yang hidup lagi memicu siklus probe duplikat; cancel/
 *  remove punya jalur pemulihan monitornya sendiri. Item hilang
 *  (null) juga bukan kegagalan terminal di sini. Murni agar bisa
 *  di-unit-test. */
internal fun shouldRevivePredecessorMonitor(finishedState: DownloadState?): Boolean =
    finishedState == DownloadState.FAILED

/** Status yang boleh di-resume (issue #1616, pola #220): PAUSED/FAILED/
 *  CANCELLED, plus DOWNLOADING zombie (tanpa job aktif). COMPLETED tak
 *  pernah boleh dipaksa PENDING lagi. */
internal fun isResumableState(state: DownloadState, hasActiveJob: Boolean): Boolean =
    state == DownloadState.PAUSED || state == DownloadState.FAILED ||
        state == DownloadState.CANCELLED ||
        (state == DownloadState.DOWNLOADING && !hasActiveJob)

/** Scrap finalisasi item hilang boleh dibuang (issue #3049)?
 *  Partial berbasis nama mengikuti toggle hapus-partial-saat-cancel;
 *  temp terikat id selalu dibuang karena tak bisa dipakai resume
 *  sesudah item hilang. Murni agar bisa di-unit-test; ekspektasi
 *  dibuktikan port Python 1:1
 *  (audit-dm-20261227-2/port-download-maraton10.py). */
internal fun shouldDeleteFinalizeScrap(
    deletePartialOnCancel: Boolean,
    namePartial: Boolean
): Boolean = !namePartial || deletePartialOnCancel

/** Target resumeInterrupted (issue #3050): PAUSED/PENDING
 *  ber-autoResume dihidupkan, DOWNLOADING hanya zombie tanpa job
 *  aktif — yang ber-job aktif memang sedang berjalan dan flip ke
 *  PENDING membekukan progresnya. Murni agar bisa di-unit-test;
 *  ekspektasi dibuktikan port Python 1:1
 *  (audit-dm-20261227-2/port-download-maraton10.py). */
internal fun isResumeInterruptedTarget(
    state: DownloadState,
    hasActiveJob: Boolean
): Boolean = state == DownloadState.PAUSED ||
    state == DownloadState.PENDING ||
    (state == DownloadState.DOWNLOADING && !hasActiveJob)

/** Attempt lama memblokir peluncuran attempt baru (issue #2857)?
 *  Job yang dibatalkan tetapi masih unwind (seksi blocking tak
 *  terinterupsi cancel) berstatus tidak aktif namun belum
 *  completed — attempt kedua untuk item yang sama harus menunggu
 *  invokeOnCompletion-nya. Murni agar bisa di-unit-test. */
internal fun launchBlockedByExistingJob(hasJob: Boolean, jobCompleted: Boolean): Boolean =
    hasJob && !jobCompleted

/** Attempt lain bernama berkas sama yang belum completed memblokir
 *  peluncuran (issue #2857): partial diturunkan dari nama, jadi
 *  cancel lalu tambah ulang nama yang sama (id baru) selagi job
 *  lama unwind berarti dua attempt menulis partial yang sama.
 *  [attempts] = (id, fileName, jobCompleted). Murni agar bisa
 *  di-unit-test. */
internal fun hasBlockingSameNameAttempt(
    attempts: List<Triple<String, String, Boolean>>,
    itemId: String,
    fileName: String
): Boolean = attempts.any { (id, name, completed) ->
    id != itemId && FileNames.sameName(name, fileName) && !completed
}

/** Status yang boleh di-cancel (issue #1616, pola #220): semua kecuali
 *  COMPLETED — berkas selesai hanya boleh dihapus lewat remove/delete,
 *  bukan lewat cancel yang memakai snapshot basi untuk deleteFiles. */
internal fun isCancellableState(state: DownloadState): Boolean =
    state != DownloadState.COMPLETED

/** Status yang dibersihkan clearFailed (issue #1617): FAILED + CANCELLED
 *  (sejajar grup seksi "Failed", #556). COMPLETED tak ikut — itu urusan
 *  clearCompleted; status lain (PENDING/DOWNLOADING/PAUSED) adalah item
 *  yang sempat di-resume sesudah snapshot dan wajib dipertahankan
 *  beserta job + partialnya. Satu predikat untuk seleksi DAN penghapusan
 *  supaya keduanya tak bisa meleset lagi (pelajaran #566). */
internal fun isClearFailedState(state: DownloadState): Boolean =
    state == DownloadState.FAILED || state == DownloadState.CANCELLED

/** True bila pesan galat menunjuk kegagalan fase CONNECT (host tak
 *  terjangkau sama sekali) — gerbang pindah mirror (issue #1614).
 *  Hanya frasa fase-connect yang dipercaya: substring telanjang
 *  "timeout" DILARANG di sini karena di Android HttpURLConnection
 *  (okio) melempar read-timeout di TENGAH unduhan sebagai
 *  SocketTimeoutException("timeout") — pesan yang sama persis dengan
 *  connect-timeout, sehingga tak bisa dibedakan lewat pesan. Read
 *  timeout adalah host yang sehat + partial yang resume-able: ia harus
 *  lewat cabang retry biasa (URL sama, lanjutkan partial), bukan
 *  membakar mirror + membuang puluhan MB partial. Frasa "connection
 *  timed out" (ETIMEDOUT saat connect) tetap diterima — berbeda dari
 *  "Read timed out". Murni agar bisa di-unit-test. */
internal fun isConnectError(message: String?): Boolean {
    if (message.isNullOrEmpty()) return false
    return message.contains("failed to connect", ignoreCase = true) ||
        message.contains("unable to resolve host", ignoreCase = true) ||
        message.contains("unknownhost", ignoreCase = true) ||
        message.contains("connect timed out", ignoreCase = true) ||
        message.contains("connection timed out", ignoreCase = true) ||
        message.contains("connection refused", ignoreCase = true) ||
        message.contains("network is unreachable", ignoreCase = true)
}

/** True bila pesan adalah galat DNS sintetis #2170 (issue #2201):
 *  "DNS failed for host" (resolve timeout) atau "DNS returned no
 *  address" (jawaban kosong). Keduanya gangguan transien seperti
 *  UnknownHostException lama — dikenali isNetworkError (PAUSED +
 *  auto-resume), tetapi BUKAN isConnectError: isConnectError
 *  menggerakkan pindah-mirror + outageLocal, dan DNS mati tak
 *  boleh membakar rantai mirror (issue #952). Pesan loopback
 *  ("Host resolves to loopback ...") sengaja false di sini:
 *  vonis definitif itu tetap FAILED terminal seperti
 *  connection refused. Murni agar bisa di-unit-test. */
internal fun isDnsFailureMessage(message: String?): Boolean {
    if (message.isNullOrBlank()) return false
    return message.contains("dns failed", ignoreCase = true) ||
        message.contains("dns returned no address", ignoreCase = true)
}

/** True bila galat terjadi SEBELUM byte body bisa terkirim (issue
 *  #1618): DNS/connect — kegagalan fase-connect, termasuk yang muncul
 *  di dalam configure saat outputStream connect. Galat tengah-aliran
 *  (read timeout, reset, broken pipe — body mungkin sudah terkirim
 *  sebagian) mengembalikan false. Tipe UnknownHost/ConnectException
 *  ikut diterima karena pesannya bisa hanya berupa hostname (tanpa
 *  frasa isConnectError); SocketTimeoutException TIDAK — pesannya yang
 *  memutuskan (connect vs read timeout). */
internal fun isPreBodyFailure(e: Exception): Boolean =
    e is java.net.UnknownHostException || e is java.net.ConnectException ||
        isConnectError(e.message)

/** Bolehkah fallback anchor di openAttemptConnection (issue #1618)?
 *  GET/HEAD idempotent: selalu boleh. POST tak idempotent: hanya bila
 *  body dipastikan belum terkirim (tak ada configure hop POST yang
 *  selesai) DAN galatnya pra-body. Bila body sudah terkirim (penuh
 *  atau sebagian) atau galatnya tengah-aliran, fallback akan mengirim
 *  ulang body ke URL lain — aksi server ganda — jadi lempar galat
 *  asal dan biarkan handleFailure yang memutuskan (retry/PAUSED/
 *  FAILED dalam anggaran pengguna). */
internal fun isAnchorFallbackAllowed(
    method: String,
    postBodySent: Boolean,
    failure: Exception
): Boolean =
    if (method == "POST") !postBodySent && isPreBodyFailure(failure) else true

/** Ukuran file hasil re-extract wajib sama dengan file lama agar resume segmen
 *  tidak korup; freshTotal <= 0 = server tak memberi tahu (izinkan resume
 *  best-effort). Murni agar bisa di-unit-test. */
internal fun isFreshResumeSizeValid(storedTotal: Long, freshTotal: Long): Boolean =
    freshTotal <= 0 || storedTotal <= 0 || freshTotal == storedTotal

/** URL segar hasil re-extract layak dipakai (issue #1607): gerbang trust
 *  boundary refresh — hanya http(s) dan bukan loopback/metadata
 *  (isExtractRedirectAllowed). Host LAN privat sengaja tetap lolos
 *  (unduhan NAS); host CDN sah berotasi, jadi tak ada syarat host sama
 *  dengan URL lama. Murni agar bisa di-unit-test. */
internal fun isFreshCdnUrlAllowed(freshUrl: String): Boolean =
    SocialMediaExtractor.isExtractRedirectAllowed(freshUrl)

/** ETag resource segar cocok dengan yang tersimpan (issue #1607): ukuran
 *  sama tak menjamin resource sama — bila kedua sisi mengirim ETag dan
 *  berbeda, resource berganti dan resume segmen akan menggabung file
 *  beda. Kosong di salah satu sisi = tak ada yang dibandingkan (perilaku
 *  lama). Perbandingan dinormalisasi (issue #1958): prefix `W/` dicopot
 *  lewat normalizeEtagForCompare (#1621) — `W/"abc"` vs `"abc"` adalah
 *  validator yang sama, jadi URL segar yang sah tak lagi ditolak hanya
 *  karena bentuk ETag berganti. Murni agar bisa di-unit-test. */
internal fun isFreshResumeEtagValid(storedEtag: String?, freshEtag: String?): Boolean =
    storedEtag.isNullOrBlank() || freshEtag.isNullOrBlank() ||
        normalizeEtagForCompare(storedEtag) == normalizeEtagForCompare(freshEtag)

internal fun monotonicNow(): Long =
    runCatching { SystemClock.elapsedRealtime() }.getOrDefault(System.currentTimeMillis())

/** (a*b)/div tanpa overflow Long: bagi dulu baru kali, sisa dihitung
 *  terpisah. Jenuh di Long.MAX bila operan raksasa (BANDWIDTH playlist
 *  jahat). Murni agar bisa di-unit-test. */
internal fun safeMulDiv(a: Long, b: Long, div: Long): Long {
    if (a <= 0 || b <= 0 || div <= 0) return 0L
    val q = a / div
    val r = a % div
    // q*b / r*b masih bisa meluap bila b raksasa: jenuh, jangan bungkus negatif.
    val hi = if (q > 0 && b > Long.MAX_VALUE / q) return Long.MAX_VALUE else q * b
    val lo = if (r > 0 && b > Long.MAX_VALUE / r) return Long.MAX_VALUE else (r * b) / div
    return if (hi > Long.MAX_VALUE - lo) Long.MAX_VALUE else hi + lo
}

/** Jumlah jenuh: dua estimasi yang sudah dijepit MAX tak boleh bungkus
 *  negatif saat dijumlah. Murni agar bisa di-unit-test. */
internal fun saturatingAdd(a: Long, b: Long): Long =
    if (b > 0 && a > Long.MAX_VALUE - b) Long.MAX_VALUE else (a + b).coerceAtLeast(0L)

/** Jumlah permintaan untuk mengikuti sampai [maxRedirects]
 *  redirect: tiap redirect satu permintaan, ditambah permintaan
 *  final ke target terakhir (issue #2864). Murni agar bisa
 *  di-unit-test. */
internal fun redirectRequestBudget(maxRedirects: Int): Int =
    maxRedirects.coerceAtLeast(0) + 1

internal fun redirectTarget(base: String, location: String?): String? {
    if (location.isNullOrBlank()) return null
    return runCatching {
        val target = URL(URL(base), location)
        if (target.protocol != "http" && target.protocol != "https") return null
        if (isBlockedRedirectHost(target.host.orEmpty())) return null
        target.toString()
    }.getOrNull()
}

internal fun urlHostOf(url: String): String =
    runCatching {
        java.net.URL(url).host?.trim()?.trimEnd('.')?.lowercase(Locale.ROOT) ?: ""
    }.getOrDefault("")

/** Redirect yang menurunkan skema https -> http (issue #2029): body
 *  POST yang aman di hop https menjadi plaintext di hop http — cermin
 *  `isExtractSchemeDowngrade` ekstraktor (issue #1924). Murni agar bisa
 *  di-unit-test. */
internal fun isSchemeDowngrade(from: String, to: String): Boolean {
    return try {
        URL(from).protocol.equals("https", ignoreCase = true) &&
            URL(to).protocol.equals("http", ignoreCase = true)
    } catch (_: Exception) { false }
}

/** Redirect yang membuang method POST + body di jalur engine (issue
 *  #2029): pola yang sama dengan `redirectDropsPostPayload` ekstraktor
 *  (issue #1901). 301/302/303 selalu (semantiknya memang begitu),
 *  307/308 hanya bila lintas-host — body POST (bisa berisi token/form/
 *  kredensial) tak boleh ditulis ulang ke host yang dipilih server
 *  redirect — atau bila skema turun https -> http walau host sama
 *  (body itu akan terkirim plaintext). Redirect 307/308 ke host yang
 *  SAMA dengan skema yang sama tetap POST (pengalihan internal sah).
 *  Murni agar bisa di-unit-test. */
internal fun redirectDropsEnginePostPayload(code: Int, crossHost: Boolean, schemeDowngrade: Boolean = false): Boolean {
    return code == 301 || code == 302 || code == 303 ||
        ((crossHost || schemeDowngrade) && (code == 307 || code == 308))
}

/** Host CDN Instagram sungguhan (issue #1854): `cdninstagram.com` dan
 *  subdomainnya, atau host `scontent.<...>.fbcdn.net` (label pertama
 *  persis `scontent`, mis. scontent.fxxx.fna.fbcdn.net). Awalan longgar
 *  `startsWith("scontent")` sebelumnya juga meloloskan host asing
 *  seperti `scontent.evil.com` atau `scontentx.attacker.test` sehingga
 *  mereka menerima Referer/Origin Instagram. Murni agar bisa di-unit-test. */
internal fun isInstagramCdnHost(host: String): Boolean =
    host == "cdninstagram.com" || host.endsWith(".cdninstagram.com") ||
        (host.startsWith("scontent.") && host.endsWith(".fbcdn.net"))

/** True bila kredensial Basic Auth boleh dikirim ke URL ini (issue #1604):
 *  hanya lewat HTTPS, atau ke loopback (localhost/127.x/[::1] — trafik tak
 *  pernah keluar perangkat). HTTP ke host lain = plaintext di jaringan:
 *  Base64 tinggal di-decode pengamat. Murni agar bisa di-unit-test. */
internal fun isBasicAuthAllowed(url: String): Boolean {
    if (url.startsWith("https://", ignoreCase = true)) return true
    if (!url.startsWith("http://", ignoreCase = true)) return false
    val host = urlHostOf(url)
    if (host == "localhost" || host.endsWith(".localhost")) return true
    // 127.x.x.x persis empat oktet numerik — "127.0.0.1.evil.com"
    // bukan loopback dan tak boleh lolos lewat startsWith.
    val parts = host.split('.')
    if (parts.size == 4 && parts[0] == "127" &&
        parts.all { it.isNotEmpty() && it.all { c -> c.isDigit() } }
    ) return true
    if (host == "::1" || host == "[::1]") return true
    return false
}

/** Header tempelan pengguna boleh dikirim pada hop ini (issue #2000):
 *  bila Basic Auth diizinkan (https/loopback) semua header lolos seperti
 *  semula; bila tidak (http polos), header kredensial — Cookie,
 *  Authorization, Proxy-Authorization, X-Api-Key, dst — dibuang sebelum
 *  terkirim plaintext. Klasifikasi kredensial dipakai ulang dari
 *  ekstraktor (#1564/#1964) agar satu daftar saja yang dirawat; header
 *  standar (Referer, User-Agent, Range, ...) tak tersentuh. Murni agar
 *  bisa di-unit-test. */
internal fun shouldSendCustomHeader(key: String, allowBasicAuth: Boolean): Boolean {
    if (key.isEmpty()) return false
    if (allowBasicAuth) return true
    return !SocialMediaExtractor.isExtractCredentialHeader(key)
}

/** True bila URL memakai skema yang didukung engine (issue #1897):
 *  hanya http(s) yang bisa dibuka `openConn` sebagai HttpURLConnection;
 *  skema lain (ftp/file/...) melempar ClassCastException di sana. Murni
 *  agar bisa di-unit-test; dipakai gerbang mirror di addDownload dan
 *  sanitizeLoadedQueue. */
internal fun isHttpUrl(url: String): Boolean {
    val clean = url.trim()
    return clean.startsWith("http://", ignoreCase = true) ||
        clean.startsWith("https://", ignoreCase = true)
}

/** Host literal yang tidak boleh dituju: loopback, unspecified, dan
 *  metadata cloud — termasuk bentuk numerik IPv4 (desimal penuh/okt/heks)
 *  dan IPv6 bentuk penuh/mapped. Murni, tanpa resolve DNS (getByName
 *  pada literal hanya parse lokal, tak memicu lookup): aman dipanggil
 *  dari thread UI, mis. gerbang admission addDownload (issue #1862).
 *  Bukan blokir DNS umum agar unduhan LAN (NAS 192.168.x/10.x) tetap
 *  jalan; hanya literal berbahaya yang ditolak. Prefiks NAT64 yang
 *  dipakai untuk vonis (issue #2064): bawaan adalah yang SUDAH
 *  ditemukan (peek, tanpa DNS); pemanggil titik konek boleh meneruskan
 *  hasil discovery segar (issue #2083). */
internal fun isBlockedLiteralHost(host: String, nat64Prefix: Nat64Prefix? = cachedNat64PrefixOrNull()): Boolean {
    val h = host.trim().trimEnd('.').lowercase(Locale.ROOT)
    if (h.isEmpty()) return true
    if (h == "localhost" || h.endsWith(".localhost")) return true
    if (h == "0.0.0.0" || h == "::" || h == "::1" || h == "[::1]" || h == "[::]") return true
    if (h == "169.254.169.254" || h == "metadata.google.internal" || h == "100.100.100.200") return true
    if (h.startsWith("127.")) return true
    if (h.startsWith("[::ffff:127.")) return true
    // Bentuk numerik IPv4 (desimal penuh/okt/heks, mis. 2130706433 = 127.0.0.1):
    // tolak bila oktet pertama 127 atau link-local 169.254.x.x.
    // Zone-id (RFC 6874, mis. "%25eth0" — issue #2114): kupas sebelum
    // vonis. Tanpanya literal ber-zone gagal regex IPv6 (tak mengenal
    // '%') sehingga seluruh cabang mapped/compatible/NAT64/getByName
    // tak pernah jalan dan loopback ber-zone lolos semua gerbang.
    // Vonis dijatuhkan atas alamat dasarnya: loopback ber-zone tetap
    // loopback, dan link-local ber-zone tetap link-local yang SENGAJA
    // lolos seperti LAN (tanpa zone, fe80:: memang tak bisa tersambung
    // — soket butuh scope-id — jadi mengupas zone tak merusak alur
    // sah apa pun). Satu-satunya produsen zone-id di aplikasi ini
    // adalah rewriteUrlHost atas alamat hasil resolve, dan URL hasil
    // pin itu tak pernah lewat gerbang ini.
    val numeric = h.removePrefix("[").removeSuffix("]").substringBefore('%')
    // Unspecified IPv6 panjang (0:0:...:0) dan mapped-IPv4 wildcard
    // (::ffff:0.0.0.0): setara 0.0.0.0 — tolak seperti bentuk ringkas "::".
    if (numeric == "0:0:0:0:0:0:0:0" || numeric == "::ffff:0.0.0.0") return true
    // Mapped-IPv4 loopback tanpa kurung (mis. dari URL yang tak dinormalisasi).
    if (numeric.startsWith("::ffff:127.")) return true
    // IPv6 literal bentuk penuh (mis. 0:0:0:0:0:0:0:1 = ::1): host URL bisa
    // tak ternormalisasi sehingga lolos semua cabang string di atas yang
    // hanya kenal bentuk ringkas. getByName pada literal tak memicu DNS;
    // guard regex memastikan hanya literal valid yang diparse (tanpa ini
    // string sampah memicu lookup DNS tanpa timeout di thread worker).
    // Link-local (fe80::/10) SENGAJA lolos seperti LAN IPv4 — hanya loopback
    // dan unspecified yang ditolak.
    if (numeric.contains(':') && IPV6_LITERAL_RE.matches(numeric)) {
        // IPv4-mapped/compatible bentuk heks/panjang (#1636): urai
        // deterministik dulu — jangan hanya bertumpu pada
        // InetAddress.isLoopbackAddress di bawah, yang tak dijamin
        // mengenali alamat mapped sebagai loopback di semua
        // JVM/Android. Mapped yang tak berbahaya diputus di sini
        // (ia tak lebih dari IPv4 itu sendiri: publik/LAN lolos
        // seperti biasa); compatible yang tak berbahaya jatuh ke
        // getByName agar bentuk penuh ::1 tetap tertangkap.
        val mapped = ipv4MappedOf(numeric)
        if (mapped != null) return isDangerousEmbeddedIpv4(mapped)
        val compatible = ipv4CompatibleOf(numeric)
        if (compatible != null && isDangerousEmbeddedIpv4(compatible)) return true
        // IPv4 tertanam lewat 6to4 `2002::/16` (RFC 3056, issue
        // #2241): sama seperti mapped — alamat ini tak lebih dari
        // IPv4 itu sendiri, jadi vonisnya langsung diputus di sini.
        // 6to4 berisi IPv4 publik/LAN lolos seperti mapped
        // publik/LAN (pemakaian 6to4 sah tak rusak); hanya yang
        // membungkus loopback/0/8/link-local yang ditolak.
        val sixToFour = ipv4SixToFourOf(numeric)
        if (sixToFour != null) return isDangerousEmbeddedIpv4(sixToFour)
        // IPv4 tertanam lewat prefiks NAT64 well-known 64:ff9b::/96
        // (RFC 6052, issue #2040): sama seperti mapped — alamat ini
        // tak lebih dari IPv4 itu sendiri, jadi vonisnya langsung
        // diputus di sini. NAT64 berisi IPv4 publik/LAN lolos seperti
        // mapped publik/LAN (pemakaian NAT64 sah di jaringan IPv6-only
        // tak rusak); hanya yang membungkus loopback/0/8/link-local
        // yang ditolak. Prefiks NAT64 khusus-jaringan (PREF64 dari
        // RA/DNS64, issue #2064): dikenali lewat [nat64Prefix] —
        // bawaan (pemanggil admission) adalah yang SUDAH ditemukan
        // (cachedNat64PrefixOrNull — peek tanpa lookup DNS, supaya
        // gerbang yang bisa dipanggil dari thread UI ini tak pernah
        // memicu DNS); pemanggil titik konek
        // (assertLiteralHostAllowedAtConnect, issue #2083) meneruskan
        // hasil discovery RFC 7050 yang baru dijalankan, sehingga
        // literal operator yang buta di admission tertangkap di sana.
        // Blok local-use 64:ff9b:1::/48 divonis konservatif tanpa
        // discovery (lihat ipv4UnderAmbiguousLocalNat64).
        val nat64 = ipv4Nat64Of(numeric, nat64Prefix)
        if (nat64 != null) return isDangerousEmbeddedIpv4(nat64)
        val addr = runCatching { java.net.InetAddress.getByName(numeric) }.getOrNull()
        if (addr != null && (addr.isLoopbackAddress || addr.isAnyLocalAddress)) return true
        // Metadata IPv6 AWS fd00:ec2::254 (issue #2140, defensif —
        // keterjangkauannya dari perangkat belum dibuktikan, tapi
        // alamat ini khusus metadata dan tak ada unduhan sah yang
        // menujunya): bandingkan byte hasil parse supaya bentuk
        // penuh maupun ringkas tertangkap.
        if (addr != null && addr.address.contentEquals(AWS_EC2_METADATA_IPV6_BYTES)) return true
    }
    val parts = numeric.split('.')
    if (parts.size == 4) {
        val first = parseIpv4Part(parts[0])
        val second = parseIpv4Part(parts[1])
        if (first == 127) return true
        if (first == 169 && second == 254) return true
        // Metadata Alibaba 100.100.100.200 (issue #2140): setara
        // 169.254.169.254 untuk AWS/GCP/Azure — tolak persis alamat
        // itu (bentuk dotted biasa; bentuk numerik lain di bawah).
        if (first == 100 && second == 100 &&
            parseIpv4Part(parts[2]) == 100 && parseIpv4Part(parts[3]) == 200
        ) return true
        // 0.0.0.0/8 ("this host" di kernel Linux — konek ke 0.1.2.3
        // berperilaku seperti loopback, issue #1962/#2011): tolak bila
        // oktet pertama 0, bukan hanya 0.0.0.0 persis/tersamar.
        if (first == 0) return true
    } else if (parts.size == 3) {
        // Bentuk ringkas a.b.c (c 16-bit, mis. 127.0.1 = 127.0.0.1):
        // tanpa ini, redirect ke 127.0.0.1 lolos sebagai "127.0.1".
        val first = parseIpv4Part(parts[0])
        val second = parseIpv4Part(parts[1])
        if (first == 127) return true
        if (first == 169 && second == 254) return true
        // 0/8: oktet pertama 0 sudah cukup (0.0.1 = 0.0.0.1).
        if (first == 0) return true
        // Metadata Alibaba sebagai a.b.c (c 16-bit: 100.100.25800
        // = 100.100.100.200, issue #2140).
        if (first == 100 && second == 100 && parseIpv4Part(parts[2]) == 25800) return true
    } else if (parts.size == 2) {
        // Bentuk ringkas a.b (b 24-bit, mis. 127.1 = 127.0.0.1).
        val first = parseIpv4Part(parts[0])
        if (first == 127) return true
        // 0/8: oktet pertama 0 sudah cukup (0.1 = 0.0.0.1).
        if (first == 0) return true
        // Metadata Alibaba sebagai a.b (b 24-bit: 100.6579400
        // = 100.100.100.200, issue #2140).
        if (first == 100 && parseIpv4Part(parts[1]) == 6579400) return true
        if (first == 169) {
            // 169.254.0.0/16 sebagai satu angka 24-bit di bagian kedua.
            val second = parseIpv4Part(parts[1])
            if (second != null && second in (254 shl 16)..((254 shl 16) or 0xFFFF)) return true
        }
    } else if (parts.size == 1) {
        val long = parseIpv4Part(numeric)
        if (long != null) {
            // Angka tunggal 0 ("http://0/") = 0.0.0.0; angka tunggal
            // lain beroktet-pertama 0 (mis. 1 = 0.0.0.1, 66051 =
            // 0.1.2.3) sama berbahayanya — 0/8, bukan hanya 0 persis.
            if ((long ushr 24) == 0) return true
            if ((long ushr 24) == 127) return true
            if ((long ushr 16) == ((169 shl 8) or 254)) return true
            // Metadata Alibaba sebagai angka tunggal (1684301000
            // = 100.100.100.200, issue #2140).
            if (long == 1684301000) return true
        }
    }
    return false
}

/** Hasil sanitasi antrean tersimpan saat muat (issue #1896): daftar yang
 *  bertahan + jumlah item loopback/metadata yang dibuang. */
internal data class SanitizedLoadedQueue(
    val items: List<DownloadItem>,
    val dropped: Int
)

/** Terapkan gerbang literal #1862 pada antrean TERSIMPAN (issue #1896):
 *  gerbang itu hanya hidup di addDownload, sehingga item loopback/metadata
 *  (127.x, 0.0.0.0, 169.254.169.254, bentuk numerik, [::1]) yang terlanjur
 *  ada di blob sebelum #1862 tetap dimuat lalu di-resume tiap start
 *  (resumeInterrupted) dan diprobe monitor tiap 30 menit (checkForUpdates)
 *  — lengkap dengan kredensial Basic Auth/header tersimpan yang jangkarnya
 *  URL itu sendiri. Item ber-URL literal-berbahaya dibuang; item yang
 *  bertahan kehilangan mirror literal-berbahayanya (seperti safeMirrors
 *  di addDownload). Mirror non-http(s) ikut dibuang (issue #1897): mirror
 *  ftp/file/... yang terlanjur tersimpan gagal obscure saat failover.
 *  URL utama non-http(s) dibiarkan: importStream menyimpan
 *  item COMPLETED ber-URL `upload://` yang sah, dan addDownload hanya
 *  pernah menerima http(s) — jadi skema lain di blob bukan URL unduhan.
 *  Murni agar bisa di-unit-test. */
internal fun sanitizeLoadedQueue(items: List<DownloadItem>): SanitizedLoadedQueue {
    var dropped = 0
    val kept = ArrayList<DownloadItem>(items.size)
    for (item in items) {
        val url = item.url.trim()
        if ((url.startsWith("http://", ignoreCase = true) ||
                url.startsWith("https://", ignoreCase = true)) &&
            isBlockedLiteralHost(urlHostOf(url))
        ) {
            dropped++
            continue
        }
        // Jumlah mirror dicap (issue #2233, pola yang sama dengan
        // admission): antrean lama/hand-edit yang lolos sebelum plafon
        // dipangkas ke 16 mirror sah pertama saat dimuat.
        val safeMirrors = item.mirrors.filter { isHttpUrl(it) && !isBlockedLiteralHost(urlHostOf(it)) }
            .take(DownloadItemCodec.MAX_MIRRORS_PER_ITEM)
        kept.add(if (safeMirrors.size == item.mirrors.size) item else item.copy(mirrors = safeMirrors))
    }
    return SanitizedLoadedQueue(kept, dropped)
}

/** True bila alamat hasil resolve DNS [addr] berbahaya bagi gerbang SSRF:
 *  loopback, unspecified, atau link-local IPv4 169.254.0.0/16 (issue
 *  #1923 — hostname yang me-resolve ke 169.254.169.254 lolos kedua gerbang
 *  karena keduanya hanya memeriksa isLoopbackAddress/isAnyLocalAddress).
 *  Ditambah (issue #1962): IPv4-mapped/compatible (::ffff:a.b.c.d,
 *  ::a.b.c.d) yang IPv4 tertanamnya berbahaya, dan 0.0.0.0/8 ("this
 *  host" di kernel Linux — konek ke 0.1.2.3 berperilaku seperti
 *  loopback). Ditambah (issue #2040): IPv4 tertanam lewat prefiks
 *  NAT64 well-known 64:ff9b::/96 (RFC 6052) — jalur yang sama,
 *  lewat embeddedIpv4OfAddressBytes. isLoopbackAddress tak dijamin mengenali bentuk mapped
 *  sebagai loopback di semua JVM/Android, dan isAnyLocalAddress hanya
 *  mengenal 0.0.0.0 persis — jadi keduanya diurai deterministik dari
 *  byte alamat, pola yang sama dengan gerbang literal #1636 (yang
 *  mengurai tertanamnya eksplisit via ipv4MappedOf). Asimetri literal
 *  vs hasil-resolve itu yang ditutup di sini. Ditambah (issue #2064):
 *  IPv4 tertanam lewat prefiks NAT64 khusus-jaringan (PREF64 operator)
 *  yang ditemukan discovery RFC 7050 — [nat64Prefix] adalah hasil
 *  discovery itu (null = belum/tak ditemukan; blok local-use
 *  64:ff9b:1::/48 tetap divonis konservatif tanpa discovery, lihat
 *  ipv4UnderAmbiguousLocalNat64). Ditambah (issue #2241): IPv4
 *  tertanam lewat 6to4 `2002::/16` (RFC 3056) — jalur yang sama,
 *  lewat embeddedIpv4OfAddressBytes; byte pertamanya `0x20`
 *  menggagalkan cabang "10 byte nol" mapped/compatible, jadi tanpa
 *  cabang sendiri hostname yang me-resolve ke `2002:7f00:1::` lolos.
 *  Pemanggil di titik konek
 *  (resolvePinnedAddresses) meneruskan hasil discoveredNat64Prefix();
 *  pemanggil tes boleh meneruskan prefiks rakitan agar vonisnya
 *  deterministik tanpa DNS.
 *  Link-local IPv6 (fe80::/10) SENGAJA lolos seperti LAN IPv4 — gerbang
 *  literal (isBlockedLiteralHost) juga membiarkannya — jadi
 *  isLinkLocalAddress bawaan (yang mencakup fe80::/10) tidak dipakai di
 *  sini. Murni agar bisa di-unit-test. */
internal fun isDangerousResolvedAddress(
    addr: java.net.InetAddress,
    nat64Prefix: Nat64Prefix? = null
): Boolean {
    if (addr.isLoopbackAddress || addr.isAnyLocalAddress) return true
    val bytes = addr.address
    if (bytes.size == 4) {
        val first = bytes[0].toInt() and 0xFF
        // 0.0.0.0/8: hanya 0.0.0.0 persis yang tertangkap
        // isAnyLocalAddress di atas; 0.1.2.3 dan kawan-kawan lolos
        // padahal kernel memperlakukannya sebagai this-host.
        if (first == 0) return true
        // Metadata Alibaba 100.100.100.200 (issue #2140).
        if (first == 100 && (bytes[1].toInt() and 0xFF) == 100 &&
            (bytes[2].toInt() and 0xFF) == 100 && (bytes[3].toInt() and 0xFF) == 200
        ) return true
        return first == 169 && (bytes[1].toInt() and 0xFF) == 254
    }
    if (bytes.size == 16) {
        // Metadata IPv6 AWS fd00:ec2::254 (issue #2140, defensif):
        // dicek sebelum vonis embedded — alamat ini tak membungkus
        // IPv4, jadi tanpa cek ini ia jatuh ke `return false`.
        if (bytes.contentEquals(AWS_EC2_METADATA_IPV6_BYTES)) return true
        // IPv4 tertanam (mapped/compatible): vonis dengan aturan IPv4
        // yang sama — isDangerousEmbeddedIpv4 kini mengenal 0/8
        // (issue #2011), jadi baris berikut hanya penahan ganda.
        val embedded = embeddedIpv4OfAddressBytes(bytes, nat64Prefix) ?: return false
        if (isDangerousEmbeddedIpv4(embedded)) return true
        return ((embedded ushr 24) and 0xFF) == 0
    }
    return false
}

/** Host yang tidak boleh dituju redirect/admission: gerbang literal
 *  (isBlockedLiteralHost) ditambah resolve DNS untuk hostname. */
internal fun isBlockedRedirectHost(host: String): Boolean {
    if (isBlockedLiteralHost(host)) return true
    val h = host.trim().trimEnd('.').lowercase(Locale.ROOT)
    if (h.isEmpty()) return true
    val numeric = h.removePrefix("[").removeSuffix("]")
    // Hostname yang lolos semua cek literal: resolve DNS dan tolak bila
    // menunjuk loopback/unspecified/link-local IPv4 (DNS-rebinding:
    // evil.com -> 127.0.0.1 atau -> 169.254.169.254, issue #1923).
    // LAN privat (192.168.x/10.x) SENGAJA lolos agar unduhan NAS tetap jalan.
    // Literal IP tak perlu resolve (sudah diputus di atas); DNS gagal =
    // lolos (fail-open: konek pun akan gagal sendiri, dan guard ini tak boleh
    // memblokir redirect sah saat DNS tersendat).
    // CATATAN #1638: fail-open di sini sengaja DIPERTAHANKAN — guard ini
    // adalah gerbang admission/penawaran (ekstraktor, /api/add), dan
    // fixture tes repo memakai host `.example` yang memang tak ter-resolve;
    // fail-closed di sini memerahkan tes + menahan penawaran sah saat DNS
    // tersendat. Penegakannya ada di titik konek: pinning IP di
    // openPinnedConnection (issue #2001) — koneksi dibuka ke alamat hasil
    // resolve+vonis tunggal yang fail-closed, jadi hostname yang menunjuk
    // loopback tak bisa lolos lewat jendela DNS-gagal-sesaat + rebinding
    // ini; hostResolvesToLoopbackNow di tiap hop hanya gerbang fail-fast
    // sebelum pinning itu. Tanpa pinning, hostname yang menunjuk loopback
    // bisa lolos lewat jendela tersebut.
    if (!isIpLiteral(numeric)) {
        // Audit #1925: hostname bergaris bawah/non-ASCII dulu gagal
        // HOSTNAME_RE sehingga tak pernah di-resolve dan lolos semua
        // lapis. Kini label `_` diterima regex (di bawah) dan label
        // non-ASCII dinormalisasi ke punycode (toAsciiHostname) —
        // resolve tetap jadi penentu, DNS gagal tetap fail-open di
        // sini (#1638), penegakan fail-closed-nya di titik konek.
        // Audit #1963: nama yang gagal toAsciiHostname (label kosong
        // / >63 karakter) atau HOSTNAME_RE (label berawalan/berakhiran
        // `-`) dulu dilewati TANPA resolve — padahal HttpURLConnection
        // tetap mencoba me-resolve-nya, dan resolver menjawab nama
        // semacam itu (probe: `x-.tidak-ada.invalid` ter-resolve).
        // Bila namanya hanya berisi karakter yang resolver mau
        // teruskan (isDnsTransmittableHostname), resolve bentuk
        // mentahnya: jawaban loopback tetap tertangkap di sini.
        // Sampah berkarakter lain (spasi, `!`, ...) ditolak resolver
        // sebelum menyentuh jaringan, jadi tetap dilewati.
        val ascii = toAsciiHostname(h)
        val toResolve: String
        if (ascii == null) {
            if (!isDnsTransmittableHostname(h)) return false
            toResolve = h
        } else if (!HOSTNAME_RE.matches(ascii)) {
            if (!isDnsTransmittableHostname(ascii)) return false
            toResolve = ascii
        } else {
            toResolve = ascii
        }
        // Resolve berbatas waktu (issue #2170): gerbang ini juga
        // memanggil getAllByName tanpa batas — klien remote / penawaran
        // ekstraktor ikut tertahan saat DNS menggantung. Timeout tetap
        // fail-open di sini (return false) seperti DNS gagal — semantik
        // fail-open #1638 tak berubah; penegakan fail-closed-nya di
        // titik konek (#2001).
        val addrs = resolveWithTimeout(toResolve) ?: return false
        // Prefiks NAT64 perangkat (issue #2064, #2116): hanya hasil
        // sukses yang di-cache; gagal dicoba lagi sesudah jeda minimum
        // — di sini DNS sudah sukses, jadi satu lookup tambahan
        // berbatas waktu tak menambah kelas biaya.
        val nat64Prefix = discoveredNat64Prefix()
        if (addrs.any { isDangerousResolvedAddress(it, nat64Prefix) }) return true
    }
    return false
}

/** Nama yang diteruskan ke resolver untuk [host], atau null bila host
 *  ini dilewati tanpa resolve: kosong, literal IP (tak bisa berubah
 *  antara cek dan konek), atau sampah yang resolver tolak sebelum
 *  menyentuh jaringan. Audit #1925: seperti gerbang admission — garis
 *  bawah diterima HOSTNAME_RE dan non-ASCII dinormalisasi ke punycode
 *  sebelum match + resolve. Audit #1963: nama yang gagal dinormalisasi
 *  (label kosong / >63 karakter) atau HOSTNAME_RE (label
 *  berawalan/berakhiran `-`) dulu dilewati TANPA resolve — padahal
 *  HttpURLConnection tetap mencoba me-resolve-nya dan resolver
 *  menjawab nama semacam itu. Bila hanya berisi karakter yang
 *  resolver mau teruskan (isDnsTransmittableHostname), resolve bentuk
 *  mentahnya; DNS gagal tetap fail-closed di pemakai (konek pun akan
 *  gagal sendiri). Sampah berkarakter lain (spasi, `!`, ...) tetap
 *  dilewati — resolver menolaknya sebelum menyentuh jaringan, dan tes
 *  lama mengunci perilaku itu. Murni agar bisa di-unit-test (kecuali
 *  resolve-nya sendiri). */
internal fun resolvableHostName(host: String): String? {
    val h = host.trim().trimEnd('.').lowercase(Locale.ROOT)
    if (h.isEmpty()) return null
    if (isIpLiteral(h)) return null
    val ascii = toAsciiHostname(h)
    if (ascii == null) {
        if (!isDnsTransmittableHostname(h)) return null
        return h
    }
    if (!HOSTNAME_RE.matches(ascii)) {
        if (!isDnsTransmittableHostname(ascii)) return null
        return ascii
    }
    return ascii
}

/** Batas waktu satu resolve DNS di jalur konek (issue #2170): 10 detik.
 *  Dipilih di antara konstanta timeout yang sudah ada di codebase —
 *  HEAD 8 detik, default connectTimeout 15 detik (StoragePrefs,
 *  rentang 5-120 detik), discovery NAT64 3 detik: DNS sah menjawab
 *  dalam milidetik-2 detik, jadi 10 detik memberi ruang kepala besar
 *  untuk DNS lambat tanpa membiarkan satu attempt membayar resolve
 *  tak berbatas (dulu: sampai resolver OS menyerah, per hop redirect
 *  — sampai ~10 resolve per attempt). Sengaja plafon TETAP, bukan
 *  mengikuti connectTimeoutMs pengguna: pengguna yang menyetel 120
 *  detik akan membuka lagi jendela 20 menit per attempt. Murni
 *  kecuali resolve-nya sendiri. */
internal const val DNS_RESOLVE_TIMEOUT_MS = 10_000L

/** Gerbang jumlah thread resolve DNS yang hidup bersamaan (issue
 *  #2455): `getAllByName` yang menggantung di resolver sistem tidak
 *  merespons interrupt, jadi tiap resolve timeout meninggalkan satu
 *  thread daemon terblokir sampai resolver menyerah sendiri. Retry +
 *  probe monitor + banyak segmen selama DNS mati menumpuk puluhan
 *  thread semacam itu. Izin gerbang dipegang pekerja sampai lookup
 *  benar-benar selesai (timeout pemanggil tak melepasnya), sehingga
 *  jumlah thread menggantung tercap [maxConcurrent]; resolve
 *  berikutnya gagal-cepat. Resolve normal selesai dalam milidetik,
 *  jadi cap ini tak terasa di jaringan sehat. */
internal class DnsResolveGate(maxConcurrent: Int) {
    private val permits = java.util.concurrent.Semaphore(maxConcurrent)

    fun tryAcquire(): Boolean = permits.tryAcquire()

    fun release() {
        permits.release()
    }
}

/** Gerbang bersama resolve DNS + discovery NAT64 (issue #2455). */
internal val dnsResolveGate = DnsResolveGate(16)

/** Resolve [host] dengan batas waktu (issue #2170): `getAllByName`
 *  dijalankan di thread daemon terpisah lalu ditunggu `join(timeoutMs)`
 *  — pola yang sama dengan discovery NAT64 (#2131). Batas ditegakkan
 *  SISI PEMANGGIL (join habis = gagal): resolver platform boleh
 *  mengabaikan interupsi (#2131), jadi `interrupt()` di bawah hanya
 *  pengaman terbaik, bukan yang diandalkan. Timeout / gagal resolve /
 *  jawaban kosong = null (pemanggil yang fail-closed melempar, yang
 *  fail-open lolos — semantik masing-masing tak berubah). Thread
 *  pekerja dibuat per resolve dan daemon: resolve berjalan berurutan
 *  per attempt (tiap hop: fail-fast + pinning), jadi thread yang
 *  tertinggal menggantung paling banyak sejumlah unduhan aktif
 *  bersamaan, dan tak pernah menahan keluarnya proses. [lookup] bisa
 *  diinjeksi untuk unit test (mensimulasikan resolve menggantung
 *  tanpa jaringan). Murni kecuali resolve-nya sendiri. */
internal fun resolveWithTimeout(
    host: String,
    timeoutMs: Long = DNS_RESOLVE_TIMEOUT_MS,
    lookup: (String) -> Array<java.net.InetAddress> = { java.net.InetAddress.getAllByName(it) },
    gate: DnsResolveGate = dnsResolveGate,
    threadStarter: (Thread) -> Unit = { it.start() }
): Array<java.net.InetAddress>? {
    // Gerbang thread resolve (issue #2455): izin dipegang pekerja
    // sampai lookup BENAR-BENAR selesai — timeout pemanggil tidak
    // melepasnya — jadi thread yang menggantung di resolver sistem
    // (tak merespons interrupt) tercap jumlahnya. Gerbang penuh =
    // gagal-cepat null (semantik pemanggil fail-closed/fail-open tak
    // berubah) alih-alih menelurkan thread menggantung berikutnya.
    if (!gate.tryAcquire()) return null
    var hasil: Array<java.net.InetAddress>? = null
    var gagal: Throwable? = null
    // Buat/start thread melempar (OOM/tak bisa buat thread) tak
    // boleh membocorkan izin gerbang (issue #2502): finally badan
    // thread tak pernah jalan, jadi izin dilepas di sini dan
    // resolve gagal-cepat seperti gerbang penuh.
    val pekerja = try {
        Thread({
            try {
                runCatching { lookup(host) }
                    .onSuccess { hasil = it }
                    .onFailure { gagal = it }
            } finally {
                gate.release()
            }
        }, "dns-resolve").also {
            it.isDaemon = true
            threadStarter(it)
        }
    } catch (t: Throwable) {
        gate.release()
        return null
    }
    // join(0) = tunggu selamanya: jepit ke >= 1 ms supaya timeout
    // non-positif tak pernah membuka lagi jendela tak berbatas.
    runCatching { pekerja.join(timeoutMs.coerceAtLeast(1L)) }
    if (pekerja.isAlive) {
        // Batas habis tapi pekerja masih jalan (DNS menggantung,
        // issue #2170): interupsi supaya thread daemon tak tertinggal
        // menumpuk — satu per resolve yang timeout. Interupsi tak
        // menjamin getAllByName berhenti (resolver platform boleh
        // mengabaikannya, #2131), tapi batas untuk pemanggil sudah
        // ditegakkan di sini: null, bukan menunggu pekerja.
        pekerja.interrupt()
        return null
    }
    if (gagal != null) return null
    return hasil
}

/** Resolve [host] SEKALI dan vonis SEMUA jawabannya (issue #2001) —
 *  separuh pinning DNS-rebinding. DNS gagal = lempar (fail-closed:
 *  konek pun akan gagal UnknownHost, jadi tak ada unduhan sah yang
 *  dikorbankan). SATU jawaban berbahaya saja = lempar: jawaban
 *  campuran aman+berbahaya ditolak utuh karena dalam skenario
 *  rebinding DNS dikuasai penyerang. Null = host dilewati tanpa
 *  resolve (literal IP/kosong/sampah — lihat resolvableHostName);
 *  literal tak bisa berubah antara cek dan konek, jadi tak perlu
 *  pinning. Pemanggil WAJIB memakai alamat kembalian inilah untuk
 *  konek, bukan me-resolve ulang — resolve kedua adalah TOCTOU-nya.
 *  Murni agar bisa di-unit-test (kecuali resolve-nya sendiri). */
internal fun resolvePinnedAddresses(host: String): List<java.net.InetAddress>? {
    val toResolve = resolvableHostName(host) ?: return null
    // Resolve berbatas waktu (issue #2170): dulu getAllByName di sini
    // menggantung tanpa batas saat DNS mati — pause/cancel tak bisa
    // menyela karena belum ada koneksi yang bisa diputus
    // (disconnectActive) dan pembatalan coroutine tak menginterupsi
    // getAllByName yang blokir. Kini pemanggil menunggu paling lama
    // DNS_RESOLVE_TIMEOUT_MS; sesudah itu IOException dilempar dan
    // penanganan attempt (openAttemptConnection) mengubahnya menjadi
    // CancellationException bila job sudah dibatalkan — jeda/batal
    // akhirnya direspons, paling lambat sesudah satu timeout resolve.
    val addrs = resolveWithTimeout(toResolve)
        ?: throw IOException("DNS failed for host — refusing to connect")
    if (addrs.isEmpty()) {
        throw IOException("DNS returned no address — refusing to connect")
    }
    // Prefiks NAT64 perangkat (issue #2064, #2116): hanya hasil sukses
    // yang di-cache; gagal dicoba lagi sesudah jeda minimum. Vonis
    // embedding di bawah prefiks itu ikut menentukan penolakan di bawah.
    val nat64Prefix = discoveredNat64Prefix()
    if (addrs.any { isDangerousResolvedAddress(it, nat64Prefix) }) {
        throw IOException("Host resolves to loopback or link-local address — refusing to connect")
    }
    return addrs.toList()
}

/** Hasil vonis resolve [resolvePinnedAddresses] (issue #2201):
 *  OK = aman dikonek; DNS_FAILED = resolve gagal/timeout (transien —
 *  PAUSED + auto-resume seperti UnknownHostException lama);
 *  LOOPBACK = jawaban loopback/link-local (vonis definitif — FAILED
 *  terminal seperti connection refused). Pemisahan ini perlu karena
 *  hostResolvesToLoopbackNow yang lama menelan penyebabnya menjadi
 *  Boolean, sehingga dua situs lemparnya memakai satu pesan gabungan
 *  ("... loopback or DNS failed ...") yang tak bisa diklasifikasi
 *  benar: DNS mati ikut divonis FAILED terminal, dan loopback ikut
 *  divonis PAUSED. */
internal enum class LoopbackVerdict { OK, DNS_FAILED, LOOPBACK }

/** Hasil [loopbackVerdictWithAddresses] (issue #2236): vonis + alamat
 *  hasil resolve yang sudah lolos vonis itu. [addresses] null bila
 *  host dilewati tanpa resolve (literal IP/kosong/sampah — lihat
 *  [resolvableHostName]) atau bila vonis bukan OK; non-null berarti
 *  tak-kosong (resolvePinnedAddresses melempar bila jawabannya kosong). */
internal data class VerdictWithAddresses(
    val verdict: LoopbackVerdict,
    val addresses: List<java.net.InetAddress>?
)

/** Vonis resolve host BESERTA alamat hasilnya (issue #2201 + #2236):
 *  memanggil [resolvePinnedAddresses] lalu membedakan penyebab
 *  IOException-nya lewat pesan sintetis #2170 — satu-satunya tempat
 *  penyebab itu masih diketahui. IOException berpesan non-DNS (vonis
 *  loopback / link-local) jatuh ke LOOPBACK. Alamat kembalian HANYA
 *  ada bila vonis OK — alamat itu sudah lolos vonis yang sama, jadi
 *  pemanggil WAJIB memakainya untuk konek (diteruskan ke
 *  [pinnedTarget]/[openPinnedConnection]) dan TAK BOLEH me-resolve
 *  ulang host yang sama: resolve kedua adalah biaya #2236 (sampai
 *  2x timeout DNS per hop) sekaligus TOCTOU yang ditutup #2001.
 *  Murni agar bisa di-unit-test (kecuali resolve-nya sendiri). */
internal fun loopbackVerdictWithAddresses(host: String): VerdictWithAddresses {
    return try {
        val addrs = resolvePinnedAddresses(host)
        VerdictWithAddresses(LoopbackVerdict.OK, addrs)
    } catch (e: IOException) {
        val verdict = if (isDnsFailureMessage(e.message)) LoopbackVerdict.DNS_FAILED
        else LoopbackVerdict.LOOPBACK
        VerdictWithAddresses(verdict, null)
    }
}

/** Vonis resolve host (issue #2201): delegasi ke
 *  [loopbackVerdictWithAddresses] — alamat hasil resolve-nya dibuang
 *  di sini (pemakaian lama yang hanya butuh vonisnya). Pemanggil yang
 *  lalu membuka koneksi WAJIB memakai varian WithAddresses (issue
 *  #2236), bukan fungsi ini + resolve kedua. Murni agar bisa
 *  di-unit-test (kecuali resolve-nya sendiri). */
internal fun loopbackVerdict(host: String): LoopbackVerdict =
    loopbackVerdictWithAddresses(host).verdict

/** True bila hostname [host] saat ini me-resolve ke loopback/unspecified/
 *  link-local IPv4 (#1638, #1923, #1925): vonis segar milidetik sebelum konek.
 *  Sejak issue #2001 fungsi ini hanya gerbang fail-fast (defense in depth);
 *  PENEGAKAN sesungguhnya adalah pinning di [openPinnedConnection] — pemanggil
 *  yang hanya memakai fungsi ini lalu membuka koneksi tanpa meneruskan
 *  alamat vonisnya akan memakai DUA lookup terpisah, jadi tanpa pinning
 *  jawaban DNS masih bisa berganti di antaranya (sejak issue #2236 kedua
 *  pemanggil konek — hop engine dan openTlsConn ekstraktor — meneruskan
 *  alamat hasil [loopbackVerdictWithAddresses], bukan fungsi ini). DNS gagal DI SINI =
 *  diblokir (fail-closed): konek pun akan gagal sendiri dengan UnknownHost,
 *  jadi tak ada unduhan sah yang dikorbankan. Literal IP dilewati: literal
 *  tak bisa berubah antara cek dan konek, dan loopback literal yang diketik
 *  pemilik di UI native tetap jalurnya sendiri (blokir literal adalah
 *  urusan admission #1576, bukan koneksi). Sejak issue #2201 fungsi ini
 *  mendelegasikan ke [loopbackVerdict] — penyebabnya (DNS vs loopback)
 *  kini dibedakan di sana. Murni agar bisa di-unit-test
 *  (kecuali resolve-nya sendiri). */
internal fun hostResolvesToLoopbackNow(host: String): Boolean =
    loopbackVerdict(host) != LoopbackVerdict.OK

/** Target koneksi ter-pin untuk satu URL (issue #2001): URL yang sama
 *  dengan host diganti literal alamat hasil [resolvePinnedAddresses],
 *  beserta hostname asal yang wajib dipertahankan koneksi (header Host,
 *  verifikasi TLS, SNI). */
internal data class PinnedTarget(
    /** URL string dengan host diganti literal alamat pin. */
    val url: String,
    /** Hostname asal — untuk header Host, verifikasi TLS, dan SNI. */
    val originalHost: String,
    /** Nilai header Host: hostname asal (+ :port non-bawaan). */
    val hostHeader: String
)

/** Target ter-pin untuk [url], atau null bila host [url] sudah literal
 *  IP (tak perlu pinning — literal tak bisa berubah antara cek dan
 *  konek). Melempar IOException bila DNS gagal atau ada jawaban
 *  berbahaya (lihat [resolvePinnedAddresses]). [pinnedAddrs] (issue
 *  #2236): alamat hasil resolve+vonis dari pemanggil — bila non-null
 *  dipakai apa adanya TANPA resolve ulang; null = belum ada alamat
 *  terusan, resolve + vonis di sini seperti sebelumnya. */
internal fun pinnedTarget(
    url: URL,
    pinnedAddrs: List<java.net.InetAddress>? = null
): PinnedTarget? {
    val addrs = pinnedAddrs ?: resolvePinnedAddresses(url.host) ?: return null
    if (addrs.isEmpty()) {
        throw IOException("DNS returned no address — refusing to connect")
    }
    return PinnedTarget(
        url = rewriteUrlHost(url, addrs.first()),
        originalHost = url.host,
        hostHeader = pinnedHostHeader(url)
    )
}

/** Alamat ter-pin yang dicoba berurutan untuk satu hop (issue #2446):
 *  urutan resolver dipertahankan (pilihan sistem sendiri, RFC 6724),
 *  duplikat dibuang, dan jumlah percobaan dicap [maxAttempts] agar host
 *  beralamat banyak tak menghabiskan connectTimeout berkali-kali lipat
 *  sebelum vonis gagal. Semua alamat sudah lolos vonis yang sama di
 *  [resolvePinnedAddresses], jadi mencoba alamat berikutnya tak
 *  melemahkan pinning anti-rebinding. Murni agar bisa di-unit-test. */
internal fun pinnedAddressAttempts(
    addrs: List<java.net.InetAddress>,
    maxAttempts: Int = 4
): List<java.net.InetAddress> {
    val seen = HashSet<String>()
    val out = ArrayList<java.net.InetAddress>()
    for (addr in addrs) {
        if (!seen.add(addr.hostAddress)) continue
        out += addr
        if (out.size >= maxAttempts) break
    }
    return out
}

/** Kegagalan ini terjadi saat KONEK, sebelum request terkirim (issue
 *  #2446)? Hanya kegagalan semacam itu yang boleh jatuh ke alamat
 *  ter-pin berikutnya: TCP belum terbentuk sehingga server dipastikan
 *  belum menerima apa pun (aman juga untuk POST tak-idempotent).
 *  Timeout konek Android berbentuk SocketTimeoutException berpesan
 *  "failed to connect ... after Nms" — dibedakan dari read timeout
 *  ("Read timed out") yang terjadi sesudah request terkirim dan tak
 *  boleh diulang ke alamat lain. Murni agar bisa di-unit-test. */
internal fun isPinnedConnectFailure(e: Throwable): Boolean = when (e) {
    is java.net.ConnectException,
    is java.net.NoRouteToHostException,
    is java.net.UnknownHostException,
    is java.net.PortUnreachableException -> true
    is java.net.SocketTimeoutException ->
        e.message?.contains("failed to connect", ignoreCase = true) == true
    else -> false
}

/** Tulis ulang [url] dengan host diganti literal [pinned] (murni,
 *  tanpa DNS — alamatnya sudah hasil resolve+vonis pemanggil).
 *  Skema, userInfo, port, path, query, dan fragment dipertahankan;
 *  IPv6 dibungkus `[]`, dan zone id (`%eth0`) dienkode `%25` (RFC 6874)
 *  agar parser URL menerimanya. Panjang byte mentah (bukan jenis
 *  kelas) yang menentukan IPv6 — pelajaran #1962: getByName/
 *  getByAddress menormalisasi IPv4-mapped menjadi Inet4Address,
 *  jadi `is Inet6Address` tak bisa dipercaya. */
internal fun rewriteUrlHost(url: URL, pinned: java.net.InetAddress): String {
    val raw = pinned.hostAddress
    val hostPart = if (pinned.address.size == 16) {
        "[" + raw.replace("%", "%25") + "]"
    } else {
        raw
    }
    val sb = StringBuilder()
    sb.append(url.protocol).append("://")
    url.userInfo?.let { sb.append(it).append('@') }
    sb.append(hostPart)
    if (url.port != -1) sb.append(':').append(url.port)
    sb.append(url.file)
    url.ref?.let { sb.append('#').append(it) }
    return sb.toString()
}

/** Nilai header Host untuk koneksi ter-pin ke [url]: hostname asal,
 *  ditambah `:port` hanya bila port eksplisit dan bukan port bawaan
 *  skema. Murni (tanpa DNS). */
internal fun pinnedHostHeader(url: URL): String {
    val host = url.host
    val port = url.port
    return if (port != -1 && port != url.defaultPort) "$host:$port" else host
}

/** Vonis literal di titik konek (issue #2083): gerbang admission
 *  [isBlockedLiteralHost] sengaja peek-only — ia boleh dipanggil dari
 *  thread UI, jadi ia hanya memakai prefiks NAT64 yang SUDAH ditemukan
 *  dan buta terhadap PREF64 operator bila discovery RFC 7050 belum
 *  pernah jalan. Literal IPv6 di bawah prefiks operator yang
 *  membungkus loopback pun lolos admission DAN lolos titik konek,
 *  karena [resolvePinnedAddresses] mengembalikan null untuk literal
 *  (tak perlu pinning) sehingga [pinnedTarget] null dan koneksi dibuka
 *  langsung tanpa vonis apa pun. Fungsi ini menutup celah itu di titik
 *  konek — satu-satunya tempat yang boleh memicu DNS:
 *  [discoveredNat64Prefix] dijalankan di sini (thread worker, batas 3
 *  detik per percobaan — biaya yang sama dengan yang sudah dibayar
 *  jalur hostname di [resolvePinnedAddresses]; hanya sukses yang
 *  di-cache, gagal dicoba lagi sesudah jeda, lihat #2116) lalu gerbang
 *  literal dijalankan ulang dengan prefiks hasil discovery itu.
 *  Literal IPv4 ikut divonis ulang di sini (tanpa DNS — NAT64 hanya
 *  soal IPv6, jadi cukup prefiks yang sudah di-cache) sebagai penahan
 *  ganda atas admission: [resolvePinnedAddresses] mengembalikan null
 *  untuk SEMUA literal, jadi tanpa vonis ini literal loopback yang
 *  lolos admission — mis. URL ekstraksi yang tak melewati gerbang
 *  admission — juga mencapai konek tanpa vonis. Host bukan-literal
 *  dilewati (jalur hostname sudah divonis [resolvePinnedAddresses]).
 *  Melempar IOException bila literal itu berbahaya — persis seperti
 *  [resolvePinnedAddresses] untuk hostname. Murni kecuali
 *  discovery-nya sendiri. */
internal fun assertLiteralHostAllowedAtConnect(host: String) {
    if (!isIpLiteral(host)) return
    // IPv6: discovery boleh jalan di sini (thread worker) — prefiks
    // operator yang belum dikenal admission tertangkap di sini.
    // IPv4: NAT64 tak relevan; cukup vonis ulang dengan prefiks yang
    // sudah di-cache (tanpa DNS) sebagai penahan ganda atas admission.
    val prefix = if (host.contains(':')) discoveredNat64Prefix() else cachedNat64PrefixOrNull()
    if (isBlockedLiteralHost(host, prefix)) {
        throw IOException("Literal host is loopback or link-local — refusing to connect")
    }
}

/** Buka koneksi HTTP(S) yang ter-pin ke SATU hasil resolve (issue
 *  #2001) — penutup TOCTOU DNS-rebinding. Alurnya: [resolvePinnedAddresses]
 *  me-resolve SEKALI + memvonis semua jawaban (DNS gagal / satu jawaban
 *  berbahaya = tolak fail-closed), lalu koneksi dibuka ke alamat pertama
 *  yang sudah divonis itu — URL hostname TIDAK pernah di-resolve kedua
 *  kalinya oleh koneksi ini, jadi jawaban DNS tak bisa berganti antara
 *  cek dan konek. Yang dipertahankan dari hostname asal: header Host
 *  (virtual hosting), verifikasi hostname TLS (verifier bawaan dipanggil
 *  dengan nama asal, bukan literal IP), dan SNI ([PinnedSniSocketFactory]
 *  — dipasang sesudah [applyTls] agar membungkus factory akhir,
 *  termasuk floor TLS TlsCompat). Host literal IP dilewati tanpa
 *  pinning: literal tak bisa berubah antara cek dan konek — tetapi
 *  host literal tetap divonis di sini sebelum konek
 *  ([assertLiteralHostAllowedAtConnect], issue #2083): gerbang
 *  admission hanya memakai prefiks NAT64 yang sudah ditemukan, jadi
 *  literal di bawah PREF64 operator yang membungkus loopback lolos
 *  admission bila discovery belum pernah jalan, dan satu-satunya
 *  penutupnya adalah vonis ulang di titik konek ini dengan prefiks
 *  hasil discovery.
 *  Fungsi ini membuka koneksi ke alamat pertama; jatuh-ke-alamat-
 *  berikutnya saat konek gagal adalah urusan pemanggil yang memegang
 *  daftar alamatnya (engine: attemptHop di openAuthenticatedConnection,
 *  issue #2446). Resolver sistem (getAllByName) sudah mengurutkan
 *  jawaban mengikuti kemampuan alamat perangkat (RFC 6724), jadi yang
 *  pertama adalah pilihan sistem sendiri. [applyTls] dipanggil
 *  pemanggil untuk trust anchor / factory TLS mereka sebelum
 *  pembungkus SNI dipasang. [pinnedAddrs] (issue #2236): alamat hasil
 *  resolve+vonis dari pemanggil ([loopbackVerdictWithAddresses]) —
 *  bila non-null dipakai tanpa resolve kedua; null = resolve di sini. */
internal fun openPinnedConnection(
    urlStr: String,
    pinnedAddrs: List<java.net.InetAddress>? = null,
    applyTls: (HttpURLConnection) -> Unit = {}
): HttpURLConnection {
    val url = URL(urlStr)
    val target = pinnedTarget(url, pinnedAddrs)
    if (target == null) assertLiteralHostAllowedAtConnect(url.host)
    val connUrl = if (target == null) url else URL(target.url)
    val conn = connUrl.openConnection() as HttpURLConnection
    if (target != null) {
        conn.setRequestProperty("Host", target.hostHeader)
        if (conn is HttpsURLConnection) {
            conn.hostnameVerifier = HostnameVerifier { _, session ->
                HttpsURLConnection.getDefaultHostnameVerifier().verify(target.originalHost, session)
            }
        }
    }
    applyTls(conn)
    if (target != null && conn is HttpsURLConnection) {
        conn.sslSocketFactory = PinnedSniSocketFactory(conn.sslSocketFactory, target.originalHost)
    }
    return conn
}

/** True bila host adalah literal IP (bukan nama yang butuh resolve DNS).
 *  Murni agar bisa di-unit-test. */
internal fun isIpLiteral(host: String): Boolean {
    // Zone-id (RFC 6874, issue #2114): kupas seperti
    // isBlockedLiteralHost — tanpanya "::1%25eth0" bukan literal di
    // mata gerbang ini, sehingga resolvableHostName mengembalikannya
    // sebagai "bukan-literal" dan assertLiteralHostAllowedAtConnect
    // langsung return tanpa vonis.
    val s = host.trim().trimEnd('.').lowercase(Locale.ROOT)
        .removePrefix("[").removeSuffix("]").substringBefore('%')
    if (s.contains(':')) return IPV6_LITERAL_RE.matches(s)
    val parts = s.split('.')
    if (parts.size == 1) return parseIpv4Part(s) != null
    return parts.size in 2..4 && parts.all { parseIpv4Part(it) != null }
}

/** Normalisasi hostname ke bentuk ASCII (IDNA/punycode) untuk
 *  dicocokkan HOSTNAME_RE + di-resolve: label non-ASCII diubah per
 *  label via IDN.toASCII, label ASCII murni dipertahankan apa adanya
 *  (garis bawah utuh — perilaku IDN atas `_` tak diandalkan). Null
 *  bila ada label kosong/lebih dari 63 karakter/tak valid. Null
 *  BUKAN berarti nama itu tak ter-resolve (audit #1963): kedua
 *  gerbang tetap mencoba me-resolve bentuk mentahnya bila hanya
 *  berisi karakter yang resolver mau teruskan
 *  (isDnsTransmittableHostname) — resolver menjawab nama semacam
 *  itu. Murni agar bisa di-unit-test. */
internal fun toAsciiHostname(host: String): String? {
    if (host.isEmpty()) return null
    val labels = host.split('.')
    val ascii = ArrayList<String>(labels.size)
    for (label in labels) {
        if (label.isEmpty() || label.length > 63) return null
        if (label.all { it <= '\u007f' }) {
            ascii.add(label)
        } else {
            val converted = runCatching {
                java.net.IDN.toASCII(label, java.net.IDN.ALLOW_UNASSIGNED)
            }.getOrNull() ?: return null
            if (converted.isEmpty() || converted.length > 63) return null
            ascii.add(converted)
        }
    }
    return ascii.joinToString(".")
}

/** True bila [host] hanya berisi karakter yang resolver DNS mau teruskan
 *  ke server (huruf/angka/strip/garis bawah/titik): bentuk yang gagal
 *  HOSTNAME_RE/toAsciiHostname karena label berawalan/berakhiran `-`,
 *  label kosong, atau label >63 karakter, tapi masih mungkin dijawab
 *  resolver — probe (issue #1963): `x-.tidak-ada.invalid` ter-resolve
 *  di resolver glibc, jadi nama semacam itu tak boleh dilewati tanpa
 *  resolve. Sampah berkarakter lain (spasi, `!`, ...) ditolak resolver
 *  sebelum menyentuh jaringan, jadi tak perlu di-resolve — koneksi
 *  gagal sendiri. Murni agar bisa di-unit-test. */
internal fun isDnsTransmittableHostname(host: String): Boolean =
    host.isNotEmpty() && host.all {
        it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '-' || it == '_' || it == '.'
    }

/** Hostname valid (label alfanumerik + strip + garis bawah, tanpa
 *  spasi): guard sebelum resolve agar sampah tak memicu lookup DNS.
 *  Garis bawah SENGAJA diterima (issue #1925): `a_b.evil.test` yang
 *  dulu gagal regex — lalu lolos tanpa resolve — kini masuk jalur
 *  resolve dan ditolak bila menunjuk loopback/link-local. Label
 *  non-ASCII tidak dicocokkan langsung di sini; kedua gerbang
 *  menormalisasikannya dulu ke punycode via toAsciiHostname. */
internal val HOSTNAME_RE = Regex(
    "^[a-z0-9_]([a-z0-9_-]{0,61}[a-z0-9_])?(\\.[a-z0-9_]([a-z0-9_-]{0,61}[a-z0-9_])?)*$",
    RegexOption.IGNORE_CASE
)

internal fun parseIpv4Part(part: String): Int? {
    val p = part.trim().lowercase(Locale.ROOT)
    if (p.isEmpty()) return null
    return runCatching {
        when {
            p.startsWith("0x") -> p.substring(2).toLong(16)
            p.length > 1 && p.startsWith("0") && p.all { it in '0'..'7' } -> p.toLong(8)
            p.all { it.isDigit() } -> p.toLong(10)
            else -> return null
        }.takeIf { it in 0..4294967295L }?.toInt()
    }.getOrNull()
}


/** Literal IPv6 valid (grup heks dipisah ':', satu '::' kompresi diizinkan,
 *  IPv4-embedded bertitik diizinkan): guard sebelum InetAddress.getByName
 *  agar hostname/sampah tak memicu lookup DNS. */
internal val IPV6_LITERAL_RE = Regex(
    "^([0-9a-fA-F]{0,4}:){2,7}[0-9a-fA-F:.]{0,45}$|^::[0-9a-fA-F:.]{0,45}$"
)

/** Byte alamat metadata IPv6 AWS `fd00:ec2::254` (issue #2140):
 *  fd00:0ec2:0000:0000:0000:0000:0000:0254. Dibandingkan per-byte
 *  supaya bentuk penuh maupun ringkas tertangkap. */
internal val AWS_EC2_METADATA_IPV6_BYTES = byteArrayOf(
    0xfd.toByte(), 0x00, 0x0e.toByte(), 0xc2.toByte(),
    0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0x02, 0x54.toByte()
)

/** Urai literal IPv6 menjadi 8 grup 16-bit; null bila tak valid.
 *  Menangani kompresi "::" dan ekor dotted-quad (IPv4-embedded).
 *  Murni. */
internal fun expandIpv6Groups(ipv6: String): List<Int>? {
    val s = ipv6.trim()
    if (s.isEmpty()) return null
    // Pisahkan ekor dotted-quad bila ada (mis. ::ffff:127.0.0.1).
    var dottedGroups: List<Int>? = null
    var head = s
    val lastColon = s.lastIndexOf(':')
    val tail = if (lastColon >= 0) s.substring(lastColon + 1) else s
    if ('.' in tail) {
        val octets = tail.split('.')
        if (octets.size != 4) return null
        val vals = octets.map { parseIpv4Part(it) ?: return null }
        if (vals.any { it !in 0..255 }) return null
        dottedGroups = listOf((vals[0] shl 8) or vals[1], (vals[2] shl 8) or vals[3])
        head = s.substring(0, lastColon)
        // Quad langsung sesudah "::" (mis. "::127.0.0.1"): satu titik
        // dua dari "::" ikut terpotong — kembalikan.
        if (head.endsWith(':')) head += ":"
    }
    val doubleColon = head.contains("::")
    if (doubleColon && head.indexOf("::") != head.lastIndexOf("::")) return null
    fun parseGroups(seg: String): List<Int>? {
        if (seg.isEmpty()) return emptyList()
        return seg.split(':').map { g ->
            if (g.isEmpty() || g.length > 4 ||
                !g.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }
            ) return null
            g.toInt(16)
        }
    }
    val totalGroups = 8 - (dottedGroups?.size ?: 0)
    val groups: List<Int> = if (!doubleColon) {
        val g = parseGroups(head) ?: return null
        if (g.size != totalGroups) return null
        g
    } else {
        val parts = head.split("::")
        val left = parseGroups(parts[0]) ?: return null
        val right = parseGroups(parts[1]) ?: return null
        val missing = totalGroups - left.size - right.size
        if (missing < 1) return null // "::" wajib mengembang >= 1 grup
        left + List(missing) { 0 } + right
    }
    return groups + (dottedGroups ?: emptyList())
}

/** IPv4 tertanam dalam literal IPv6 bentuk mapped (::ffff:a.b.c.d),
 *  sebagai Int 32-bit (network order); null bila bukan bentuk mapped.
 *  Bentuk heks/panjang (::ffff:7f00:1, 0:0:0:0:0:ffff:127.0.0.1) diurai
 *  deterministik di sini (#1636) — jangan bertumpu pada
 *  InetAddress.isLoopbackAddress yang tak dijamin mengenali alamat
 *  mapped sebagai loopback di semua JVM/Android. Murni. */
internal fun ipv4MappedOf(ipv6: String): Int? {
    val groups = expandIpv6Groups(ipv6) ?: return null
    if (!groups.subList(0, 5).all { it == 0 } || groups[5] != 0xFFFF) return null
    return (groups[6] shl 16) or groups[7]
}

/** IPv4 tertanam dalam literal IPv6 bentuk compatible (::a.b.c.d),
 *  sebagai Int 32-bit; null bila bukan bentuk compatible. Murni. */
internal fun ipv4CompatibleOf(ipv6: String): Int? {
    val groups = expandIpv6Groups(ipv6) ?: return null
    if (!groups.subList(0, 6).all { it == 0 }) return null
    return (groups[6] shl 16) or groups[7]
}

/** IPv4 tertanam dalam literal IPv6 bentuk 6to4 (`2002::/16`, RFC 3056,
 *  issue #2241), sebagai Int 32-bit (network order); null bila bukan
 *  bentuk 6to4. Grup pertama `0x2002` adalah prefiksnya, IPv4 tertanam
 *  di 32 bit berikutnya (grup 1-2) — `2002:7f00:1::` = 127.0.0.1.
 *  Diurai deterministik lewat expandIpv6Groups seperti mapped/
 *  compatible — jangan bertumpu pada InetAddress.isLoopbackAddress
 *  yang tak dijamin mengenali alamat 6to4 sebagai loopback. Murni. */
internal fun ipv4SixToFourOf(ipv6: String): Int? {
    val groups = expandIpv6Groups(ipv6) ?: return null
    if (groups[0] != 0x2002) return null
    return (groups[1] shl 16) or groups[2]
}

/** Prefiks NAT64 (RFC 6052): byte awalan + panjangnya dalam bit.
 *  Panjang yang sah hanya 32/40/48/56/64/96 — semuanya kelipatan byte,
 *  jadi byte awalan = panjang/8 byte pertama alamat. Kelas biasa,
 *  bukan data class: ByteArray tak punya equals isi, jadi kesetaraan
 *  tak boleh diandalkan dari data class. */
internal class Nat64Prefix(val prefixBytes: ByteArray, val prefixLength: Int)

/** Panjang prefiks NAT64 yang sah (RFC 6052 pasal 2.2). */
internal val NAT64_PREFIX_LENGTHS = listOf(32, 40, 48, 56, 64, 96)

/** Dua IPv4 terkenal yang disintesis `ipv4only.arpa` (RFC 7050
 *  pasal 2.2): 192.0.0.170 dan 192.0.2.1 — dari keduanya prefiks +
 *  panjangnya bisa diturunkan tanpa tahu dulu panjangnya. */
internal val NAT64_KNOWN_IPV4_A: Int = (192 shl 24) or 170
internal val NAT64_KNOWN_IPV4_B: Int = (192 shl 24) or (2 shl 8) or 1

/** IPv4 tertanam dalam alamat IPv6 16-byte di bawah prefiks NAT64
 *  [prefix] (RFC 6052 pasal 2.2), sebagai Int 32-bit (network order);
 *  null bila alamat tak cocok dengan prefiks itu. Letak IPv4 ditentukan
 *  panjang prefiks: bit IPv4 mengisi berurutan sesudah prefiks,
 *  melompati u-octet (bit 64-71, wajib 0) bila rentangnya melewatinya,
 *  dan semua bit sesudah IPv4 (sufiks) wajib 0:
 *  /32 jadi byte 4-7; /40 jadi byte 5,6,7,9; /48 jadi byte 6,7,9,10;
 *  /56 jadi byte 7,9,10,11; /64 jadi byte 9-12; /96 jadi byte 12-15.
 *  Murni, bekerja pada array byte mentah (issue #2064). */
internal fun ipv4UnderNat64Prefix(bytes: ByteArray, prefix: Nat64Prefix): Int? {
    if (bytes.size != 16) return null
    val n = prefix.prefixLength / 8
    if (prefix.prefixBytes.size != n) return null
    for (i in 0 until n) {
        if (bytes[i] != prefix.prefixBytes[i]) return null
    }
    fun v4(a: Int, b: Int, c: Int, d: Int): Int =
        ((bytes[a].toInt() and 0xFF) shl 24) or
            ((bytes[b].toInt() and 0xFF) shl 16) or
            ((bytes[c].toInt() and 0xFF) shl 8) or
            (bytes[d].toInt() and 0xFF)
    fun sufiksNol(dari: Int): Boolean = (dari until 16).all { bytes[it] == 0.toByte() }
    return when (prefix.prefixLength) {
        32 -> if (sufiksNol(8)) v4(4, 5, 6, 7) else null
        40 -> if (bytes[8] == 0.toByte() && sufiksNol(10)) v4(5, 6, 7, 9) else null
        48 -> if (bytes[8] == 0.toByte() && sufiksNol(11)) v4(6, 7, 9, 10) else null
        56 -> if (bytes[8] == 0.toByte() && sufiksNol(12)) v4(7, 9, 10, 11) else null
        64 -> if (bytes[8] == 0.toByte() && sufiksNol(13)) v4(9, 10, 11, 12) else null
        96 -> v4(12, 13, 14, 15)
        else -> null
    }
}

/** Turunkan prefiks NAT64 perangkat dari alamat-alamat hasil sintesis
 *  `ipv4only.arpa` (RFC 7050): tiap alamat sintesis mengandung salah
 *  satu dari dua IPv4 terkenal di atas. Tiap panjang kandidat
 *  (32/40/48/56/64/96) dicoba: panjang itu benar hanya bila SEMUA
 *  alamat mengekstrak ke salah satu IPv4 terkenal itu dan byte
 *  prefiksnya sama di semua alamat — dan bila dua alamat tersedia,
 *  keduanya harus terwakili (dua alamat yang mengekstrak ke nilai yang
 *  sama tak membuktikan apa-apa selain satu alamat). Prefiks
 *  dikembalikan hanya bila TEPAT SATU panjang yang cocok; nol atau
 *  lebih dari satu = tak diketahui (null), bukan tebakan. Murni. */
internal fun deriveNat64PrefixFromSynthesized(addresses: List<ByteArray>): Nat64Prefix? {
    val v6 = ArrayList<ByteArray>()
    for (addr in addresses) {
        if (addr.size == 16 && v6.none { it.contentEquals(addr) }) v6.add(addr)
    }
    if (v6.isEmpty()) return null
    var cocok: Nat64Prefix? = null
    var jumlahCocok = 0
    for (panjang in NAT64_PREFIX_LENGTHS) {
        val n = panjang / 8
        val kandidat = Nat64Prefix(v6[0].copyOf(n), panjang)
        val tertanam = ArrayList<Int>()
        var ok = true
        for (addr in v6) {
            val v4 = ipv4UnderNat64Prefix(addr, kandidat)
            if (v4 == null || (v4 != NAT64_KNOWN_IPV4_A && v4 != NAT64_KNOWN_IPV4_B)) {
                ok = false
                break
            }
            tertanam.add(v4)
        }
        if (!ok) continue
        if (v6.size >= 2 && tertanam.toSet().size < 2) continue
        cocok = kandidat
        jumlahCocok++
    }
    return if (jumlahCocok == 1) cocok else null
}

/** IPv4 tertanam di bawah blok local-use 64:ff9b:1::/48 (RFC 8215):
 *  operator boleh memakai /96 (IPv4 di 32 bit terbawah) atau /48 itu
 *  sendiri (IPv4 terbelah u-octet) — alamat saja tak bisa membedakan
 *  keduanya. Karena itu vonisnya konservatif: bila salah satu tafsir
 *  menghasilkan IPv4 berbahaya, kembalikan yang berbahaya itu; bila
 *  keduanya aman, kembalikan tafsir /96 (deterministik). Null bila
 *  alamat tak berada di blok itu. Hanya dipakai bila prefiks perangkat
 *  TAK ditemukan — bila discovery membuktikan panjangnya, tafsir
 *  terbukti itu yang dipakai dan fungsi ini tak dipanggil. Murni. */
internal fun ipv4UnderAmbiguousLocalNat64(bytes: ByteArray): Int? {
    if (bytes.size != 16) return null
    if (!(bytes[0] == 0.toByte() && bytes[1] == 0x64.toByte() &&
            bytes[2] == 0xFF.toByte() && bytes[3] == 0x9B.toByte() &&
            bytes[4] == 0.toByte() && bytes[5] == 1.toByte())
    ) return null
    val sebagai96 = ((bytes[12].toInt() and 0xFF) shl 24) or
        ((bytes[13].toInt() and 0xFF) shl 16) or
        ((bytes[14].toInt() and 0xFF) shl 8) or
        (bytes[15].toInt() and 0xFF)
    val sebagai48 = ipv4UnderNat64Prefix(
        bytes,
        Nat64Prefix(
            byteArrayOf(0, 0x64.toByte(), 0xFF.toByte(), 0x9B.toByte(), 0, 1),
            48
        )
    )
    if (sebagai48 != null && isDangerousEmbeddedIpv4(sebagai48)) return sebagai48
    if (isDangerousEmbeddedIpv4(sebagai96)) return sebagai96
    return sebagai96
}

/** Hasil discovery prefiks NAT64 perangkat (RFC 7050): null = tak
 *  ditemukan / tak ada DNS64 / lookup gagal. Discovery-nya satu query
 *  AAAA `ipv4only.arpa` — resolver di jaringan ber-DNS64 menjawab
 *  dengan AAAA sintesis yang mengandung 192.0.0.170 / 192.0.2.1, lalu
 *  deriveNat64PrefixFromSynthesized menurunkan prefiks + panjangnya.
 *  Lookup jalan di thread daemon dengan batas 3 detik: gagal atau
 *  lambat TAK PERNAH menggagalkan unduhan — pemanggil jatuh ke vonis
 *  well-known + konservatif 64:ff9b:1::/48.
 *  Hanya hasil SUKSES yang di-cache (issue #2116): kegagalan/timeout
 *  dulu di-cache bersama null selama proses hidup, sehingga pindah
 *  dari jaringan tanpa DNS64 ke seluler NAT64 tak pernah menemukan
 *  PREF64 operator — literal/hostname di bawah prefiks itu yang
 *  membungkus loopback/link-local lolos vonis titik konek. Kini gagal
 *  dicoba lagi di panggilan berikut, dibatasi jeda minimum antar
 *  percobaan supaya jaringan tanpa DNS64 tak membayar blokir 3 detik
 *  di tiap konek, dan cache dihapus saat jaringan berganti
 *  (invalidateNat64DiscoveryCache, dipanggil NetworkCallback di App).
 *  Discovery TIDAK dipicu di admission (keputusan #2083): gerbang UI
 *  tetap peek-only, penutupnya tetap vonis ulang di titik konek.
 *  Parameter [lookup]/[sekarangMillis] hanya seam tes (lookup palsu
 *  + jam palsu, tanpa DNS); pemanggil produksi memanggil tanpa argumen. */
@Volatile
private var cachedDiscoveredNat64Prefix: Nat64Prefix? = null

@Volatile
private var nat64DiscoveryDone: Boolean = false

/** Cap waktu (epoch millis) percobaan discovery terakhir yang
 *  gagal/timeout — 0 bila belum pernah gagal. Dipakai gerbang
 *  jeda-ulang supaya kegagalan tak dicoba lagi di tiap konek. */
@Volatile
private var nat64DiscoveryLastFailureMillis: Long = 0L

/** Jeda minimum antar percobaan discovery yang gagal (issue #2116):
 *  5 menit — cukup lama supaya antrean unduhan di jaringan tanpa
 *  DNS64 tak membayar blokir 3 detik berulang, cukup singkat supaya
 *  DNS yang sempat lambat pulih dalam hitungan menit walau
 *  NetworkCallback tak melaporkan pergantian. */
internal val NAT64_DISCOVERY_RETRY_MIN_INTERVAL_MILLIS: Long = 5 * 60 * 1000L

private val nat64DiscoveryLock = Any()

/** True bila percobaan discovery boleh jalan lagi pada [sekarangMillis]
 *  sesudah kegagalan terakhir di [terakhirGagalMillis] (0 = belum pernah
 *  gagal). Murni agar bisa di-unit-test tanpa DNS. Jam yang mundur
 *  (selisih negatif) dihitung boleh-coba: yang dipertaruhkan hanya
 *  satu lookup berbatas waktu, bukan vonis yang salah. */
internal fun nat64DiscoveryBolehCobaLagi(
    terakhirGagalMillis: Long,
    sekarangMillis: Long
): Boolean {
    if (terakhirGagalMillis == 0L) return true
    val selisih = sekarangMillis - terakhirGagalMillis
    return selisih < 0 || selisih >= NAT64_DISCOVERY_RETRY_MIN_INTERVAL_MILLIS
}

/** Hapus seluruh cache discovery NAT64 (issue #2116): dipanggil saat
 *  jaringan berganti — NetworkCallback.onAvailable di App — supaya
 *  prefiks jaringan lama (atau null hasil jaringan lama) tak
 *  dipertahankan di jaringan baru. Hanya mengosongkan penanda; tak
 *  menyentuh jaringan dan tak memicu discovery baru. Aman dipanggil
 *  dari thread mana pun, termasuk saat discovery sedang berjalan
 *  (tulis berikutnya di bawah lock menang seperti biasa). */
internal fun invalidateNat64DiscoveryCache() {
    synchronized(nat64DiscoveryLock) {
        cachedDiscoveredNat64Prefix = null
        nat64DiscoveryDone = false
        nat64DiscoveryLastFailureMillis = 0L
    }
}

/** Lookup discovery bawaan (RFC 7050): satu query AAAA `ipv4only.arpa`
 *  lalu turunkan prefiksnya. Dipisah dari discoveredNat64Prefix supaya
 *  tes bisa menyuntikkan lookup palsu tanpa DNS. */
internal fun nat64DiscoveryLookupDefault(): Nat64Prefix? {
    val jawaban = java.net.InetAddress.getAllByName("ipv4only.arpa")
    return deriveNat64PrefixFromSynthesized(jawaban.map { it.address })
}

internal fun discoveredNat64Prefix(
    lookup: () -> Nat64Prefix? = ::nat64DiscoveryLookupDefault,
    sekarangMillis: Long = System.currentTimeMillis(),
    gate: DnsResolveGate = dnsResolveGate,
    threadStarter: (Thread) -> Unit = { it.start() }
): Nat64Prefix? {
    if (nat64DiscoveryDone) return cachedDiscoveredNat64Prefix
    synchronized(nat64DiscoveryLock) {
        if (nat64DiscoveryDone) return cachedDiscoveredNat64Prefix
        if (!nat64DiscoveryBolehCobaLagi(nat64DiscoveryLastFailureMillis, sekarangMillis)) {
            return null
        }
        // Discovery ikut gerbang thread resolve (issue #2455): DNS
        // mati total berarti gerbang penuh thread menggantung —
        // jangan tambah satu lagi. Gerbang penuh BUKAN kegagalan
        // discovery (issue #2502): cap gagal tak dicatat, jadi
        // panggilan berikutnya sesudah gerbang bebas langsung
        // mencoba lagi, bukan menunggu jeda minimum 5 menit.
        if (!gate.tryAcquire()) {
            return null
        }
        var ditemukan: Nat64Prefix? = null
        // Buat/start thread melempar tak boleh membocorkan izin
        // gerbang (issue #2502) dan bukan kegagalan discovery.
        val pekerja = try {
            Thread({
                try {
                    ditemukan = runCatching { lookup() }.getOrNull()
                } finally {
                    gate.release()
                }
            }, "nat64-discovery").also {
                it.isDaemon = true
                threadStarter(it)
            }
        } catch (t: Throwable) {
            gate.release()
            return null
        }
        // Batas waktu: DNS lambat menahan jalur unduh paling lama 3
        // detik per percobaan. Bila pekerja belum selesai saat
        // batas habis, hasilnya tetap null untuk panggilan ini.
        runCatching { pekerja.join(3000) }
        // Batas habis tapi pekerja masih jalan (DNS menggantung,
        // issue #2131): interupsi supaya thread daemon tak
        // tertinggal menumpuk — satu per percobaan gagal. Interupsi
        // tak menjamin getAllByName berhenti (resolver platform
        // boleh mengabaikannya), tapi ini pengaman terbaik dari
        // sini; thread tetap daemon sehingga tak menahan keluarnya
        // proses.
        if (ditemukan == null && pekerja.isAlive) pekerja.interrupt()
        if (ditemukan != null) {
            cachedDiscoveredNat64Prefix = ditemukan
            nat64DiscoveryDone = true
        } else {
            // Gagal/timeout TAK di-cache (issue #2116): hanya cap
            // waktunya dicatat supaya percobaan berikutnya menunggu
            // jeda minimum — vonis pemanggil tetap fallback
            // well-known + konservatif 64:ff9b:1::/48.
            nat64DiscoveryLastFailureMillis = sekarangMillis
        }
        return ditemukan
    }
}

/** Prefiks yang SUDAH ditemukan, tanpa memicu discovery: untuk gerbang
 *  literal yang bisa dipanggil dari thread UI — lookup DNS tak boleh
 *  dipicu dari sana. Null bila discovery belum pernah berhasil (belum
 *  jalan / gagal — kegagalan tak di-cache, issue #2116). */
internal fun cachedNat64PrefixOrNull(): Nat64Prefix? =
    if (nat64DiscoveryDone) cachedDiscoveredNat64Prefix else null

/** IPv4 tertanam dalam literal IPv6 bentuk NAT64 well-known
 *  (64:ff9b::a.b.c.d, RFC 6052), sebagai Int 32-bit (network order);
 *  null bila bukan bentuk itu. Prefiks 96-bit = 0064 ff9b 0000 0000
 *  0000 0000; IPv4 tertanam di 2 grup terakhir. Bentuk heks
 *  (64:ff9b::7f00:1) dan dotted (64:ff9b::127.0.0.1) sama-sama diurai
 *  deterministik lewat expandIpv6Groups — jangan bertumpu pada
 *  InetAddress.isLoopbackAddress yang tak dijamin mengenali alamat
 *  NAT64 sebagai loopback (issue #2040). Ditambah (issue #2064):
 *  [nat64Prefix] yang ditemukan discovery RFC 7050 ikut dikenali
 *  (semua panjang /32-/96), dan blok local-use 64:ff9b:1::/48 divonis
 *  konservatif tanpa discovery (lihat ipv4UnderAmbiguousLocalNat64).
 *  Murni. */
internal fun ipv4Nat64Of(ipv6: String, nat64Prefix: Nat64Prefix? = null): Int? {
    val groups = expandIpv6Groups(ipv6) ?: return null
    val bytes = ByteArray(16)
    for (i in 0 until 8) {
        bytes[i * 2] = (groups[i] ushr 8).toByte()
        bytes[i * 2 + 1] = groups[i].toByte()
    }
    // Well-known (perilaku lama, #2040): 00 64 ff 9b + 8 byte nol.
    if (bytes[0] == 0.toByte() && bytes[1] == 0x64.toByte() &&
        bytes[2] == 0xFF.toByte() && bytes[3] == 0x9B.toByte() &&
        (4 until 12).all { bytes[it] == 0.toByte() }
    ) {
        return ((bytes[12].toInt() and 0xFF) shl 24) or
            ((bytes[13].toInt() and 0xFF) shl 16) or
            ((bytes[14].toInt() and 0xFF) shl 8) or
            (bytes[15].toInt() and 0xFF)
    }
    // Prefiks perangkat yang ditemukan (issue #2064): bila cocok,
    // tafsirnya deterministik — pakai itu, bukan tebakan.
    if (nat64Prefix != null) {
        ipv4UnderNat64Prefix(bytes, nat64Prefix)?.let { return it }
    }
    // Blok local-use 64:ff9b:1::/48 (RFC 8215): konservatif.
    ipv4UnderAmbiguousLocalNat64(bytes)?.let { return it }
    return null
}

/** IPv4 tertanam dalam alamat IPv6 16-byte bentuk mapped
 *  (::ffff:a.b.c.d), compatible (::a.b.c.d), 6to4 (`2002::/16`, RFC 3056,
 *  issue #2241), atau NAT64 well-known
 *  (64:ff9b::a.b.c.d, RFC 6052), sebagai Int 32-bit (network order);
 *  null bila bukan keempatnya. Varian berbasis byte
 *  dari ipv4MappedOf/ipv4CompatibleOf/ipv4SixToFourOf/ipv4Nat64Of untuk alamat HASIL
 *  resolve (issue #1962, #2040): byte InetAddress sudah kanonik, jadi
 *  tak perlu mengurai ulang teks hostAddress yang bentuk ringkasnya
 *  bisa beragam. Mapped = 80 bit nol + 0xFFFF; compatible = 96 bit
 *  nol; 6to4 = 16 bit pertama `0x2002` + IPv4 di 32 bit berikutnya;
 *  NAT64 = 00 64 ff 9b + 64 bit nol (::1/:: sudah ditangkap
 *  isLoopbackAddress/isAnyLocalAddress sebelum pemanggil sampai ke
 *  sini). Ditambah (issue #2064): [nat64Prefix] dari discovery RFC 7050
 *  ikut dikenali (semua panjang /32-/96), dan blok local-use
 *  64:ff9b:1::/48 divonis konservatif tanpa discovery. Murni. */
internal fun embeddedIpv4OfAddressBytes(bytes: ByteArray, nat64Prefix: Nat64Prefix? = null): Int? {
    if (bytes.size != 16) return null
    val tail = ((bytes[12].toInt() and 0xFF) shl 24) or
        ((bytes[13].toInt() and 0xFF) shl 16) or
        ((bytes[14].toInt() and 0xFF) shl 8) or
        (bytes[15].toInt() and 0xFF)
    // NAT64 well-known (issue #2040): 00 64 ff 9b + 8 byte nol.
    // Bukan mapped/compatible, jadi pemeriksaan 10 byte nol di bawah
    // tak berlaku untuknya — cabangnya berdiri sendiri di sini.
    if (bytes[0] == 0.toByte() && bytes[1] == 0x64.toByte() &&
        bytes[2] == 0xFF.toByte() && bytes[3] == 0x9B.toByte() &&
        (4 until 12).all { bytes[it] == 0.toByte() }
    ) return tail
    // Prefiks NAT64 perangkat yang ditemukan via RFC 7050 (issue
    // #2064): bila cocok, tafsirnya deterministik — pakai itu.
    if (nat64Prefix != null) {
        ipv4UnderNat64Prefix(bytes, nat64Prefix)?.let { return it }
    }
    // Blok local-use 64:ff9b:1::/48 (RFC 8215): tanpa discovery, kedua
    // tafsir panjangnya mungkin — vonis konservatif (lihat helper).
    ipv4UnderAmbiguousLocalNat64(bytes)?.let { return it }
    // IPv4 tertanam lewat 6to4 `2002::/16` (RFC 3056, issue #2241):
    // 16 bit pertama `0x2002`, IPv4 di 32 bit berikutnya (byte 2-5).
    // Byte pertamanya `0x20` menggagalkan cabang "10 byte nol"
    // mapped/compatible di bawah, jadi cabang ini berdiri sendiri
    // di sini — seperti NAT64 well-known di atas. Tafsir prefiks
    // discovery (bila ada) tetap didahulukan di atas, mengikuti
    // prinsip berkas ini: tafsir yang terbukti menang atas tebakan.
    if (bytes[0] == 0x20.toByte() && bytes[1] == 0x02.toByte()) {
        return ((bytes[2].toInt() and 0xFF) shl 24) or
            ((bytes[3].toInt() and 0xFF) shl 16) or
            ((bytes[4].toInt() and 0xFF) shl 8) or
            (bytes[5].toInt() and 0xFF)
    }
    for (i in 0 until 10) {
        if (bytes[i] != 0.toByte()) return null
    }
    val isMapped = bytes[10] == 0xFF.toByte() && bytes[11] == 0xFF.toByte()
    val isCompatible = bytes[10] == 0.toByte() && bytes[11] == 0.toByte()
    if (!isMapped && !isCompatible) return null
    return tail
}

/** True bila IPv4 32-bit adalah loopback/0.0.0.0/8/link-local yang
 *  wajib ditolak (aturan yang sama dengan cabang IPv4 dotted).
 *  Murni. */
internal fun isDangerousEmbeddedIpv4(v: Int): Boolean {
    val first = (v ushr 24) and 0xFF
    if (first == 127) return true
    // 0.0.0.0/8 (issue #2011): oktet pertama 0 — v == 0 hanya kasus
    // khususnya; 0.0.0.1 / 0.1.2.3 tertanam sama berbahayanya dengan
    // 0.0.0.0 persis.
    if (first == 0) return true
    if (first == 169 && ((v ushr 16) and 0xFF) == 254) return true
    // Metadata Alibaba 100.100.100.200 (issue #2140): tolak persis
    // alamat itu — menutup bentuk mapped/compatible/NAT64-nya
    // (mis. ::ffff:100.100.100.200, 64:ff9b::6464:64c8) di semua
    // gerbang yang memakai fungsi ini.
    if (first == 100 && ((v ushr 16) and 0xFF) == 100 &&
        ((v ushr 8) and 0xFF) == 100 && (v and 0xFF) == 200
    ) return true
    return false
}


/**
 * Buang sufiks ekstensi dari nama dasar tanpa peka huruf besar/kecil
 * (issue #522). removeSuffix bawaan Kotlin peka kapital, jadi nama
 * kustom pengguna berakhiran .MP4/.TS/.WEBM tidak terbuang dan nama
 * terbit berujung ekstensi ganda (Film.MP4.mp4). Sufiks dicoba
 * berurutan seperti rantai removeSuffix yang digantikannya.
 */
internal fun buangSufiksEkstensi(nama: String, vararg sufiks: String): String {
    var hasil = nama
    for (s in sufiks) {
        if (hasil.lowercase().endsWith(s)) hasil = hasil.dropLast(s.length)
    }
    return hasil
}


/** Referer asal otomatis untuk koneksi unduhan (issue #1488):
 *  "skema://host[:port]/" — port hanya ditulis bila dinyatakan
 *  eksplisit di URL dan BUKAN port bawaan skemanya (80 http /
 *  443 https). Bentuk lama membuang port sepenuhnya, sehingga
 *  server yang memvalidasi Referer secara ketat terhadap host:port
 *  bisa menolak unduhan dari origin berport kustom. Null bila URL
 *  tak ter-parse — Referer opsional dan tak boleh menggagalkan
 *  koneksi. Murni agar bisa di-unit-test; nilai harapan dibuktikan
 *  port Python 1:1 (audit-dm-r17/port_1488.py). */
internal fun originRefererOf(url: String): String? = runCatching {
    val u = URL(url)
    if (u.host.isNullOrEmpty()) return@runCatching null
    val defaultPort = if (u.protocol == "https") 443 else 80
    val portPart = if (u.port >= 0 && u.port != defaultPort) ":${u.port}" else ""
    // #2347: host IPv6 wajib berkurung siku agar Referer tak
    // malformed (http://::1/). URL.host di JVM sudah membawa
    // kurungnya, jadi kupas dulu sebelum memasang — tanpa itu
    // hasilnya kurung ganda ([[::1]]).
    val bareHost = u.host.removeSurrounding("[", "]")
    val hostPart = if (bareHost.contains(':')) "[$bareHost]" else bareHost
    "${u.protocol}://$hostPart$portPart/"
}.getOrNull()

internal fun isSameOrigin(first: String, second: String): Boolean = runCatching {
    val firstUrl = URL(first)
    val secondUrl = URL(second)
    firstUrl.protocol == secondUrl.protocol &&
        firstUrl.host.equals(secondUrl.host, ignoreCase = true) &&
        firstUrl.effectivePort() == secondUrl.effectivePort()
}.getOrDefault(false)

private fun URL.effectivePort(): Int =
    port.takeIf { it >= 0 } ?: if (protocol == "https") 443 else 80

/** Keputusan resume anti-korup: apa yang dilakukan terhadap file parsial
 *  sebelum melanjutkan unduhan. Dipisah jadi fungsi murni agar bisa
 *  di-unit-test (lihat ResumeActionTest). */
internal enum class ResumeAction {
    /** File lebih panjang dari catatan: pangkas ke posisi catatan, lanjut. */
    TRUNCATE_TO_RECORD,

    /** Data hilang / sisa tanpa catatan: mulai dari nol (file dibuang). */
    RESTART,

    /** File sudah sinkron dengan catatan: tidak ada yang perlu dilakukan. */
    KEEP
}

internal fun resumeAction(recorded: Long, fileLength: Long): ResumeAction = when {
    recorded <= 0L -> if (fileLength > 0L) ResumeAction.RESTART else ResumeAction.KEEP
    fileLength < recorded -> ResumeAction.RESTART
    fileLength > recorded -> ResumeAction.TRUNCATE_TO_RECORD
    else -> ResumeAction.KEEP
}

private data class ServerHeaders(
    val contentDisposition: String?,
    val contentType: String?,
    val etag: String? = null
)

data class UrlProbe(
    val fileName: String?,
    val sizeBytes: Long,
    val contentType: String?,
    val etag: String? = null
)

/** Ukuran dari probe fallback GET Range bytes=0-0 (issue #2665):
 *  pada 206 Content-Length adalah panjang rentang (=1), BUKAN
 *  ukuran berkas — total hanya sah dari Content-Range
 *  `bytes 0-0/<total>`. Bentuk sah total bintang (total tak
 *  diketahui), header hilang/rusak, atau total nonpositif wajib
 *  -1 (tak diketahui; monitor mengabaikannya), bukan jatuh ke
 *  Content-Length 1 yang membuat monitor mengira versi baru dan
 *  mengunduh ulang tiap tick. Pada 200 (Range diabaikan server)
 *  Content-Length adalah ukuran penuh. Murni agar bisa
 *  di-unit-test. */
internal fun probeFallbackSizeBytes(
    code: Int,
    contentRange: String?,
    contentLength: Long
): Long = if (code == 206) {
    contentRange?.substringAfter('/')?.trim()?.toLongOrNull()
        ?.takeIf { it > 0 } ?: -1L
} else {
    contentLength.takeIf { it > 0 } ?: -1L
}

/** Kegagalan membuka/membaca HEAD probe jatuh ke fallback GET
 *  Range (issue #2865)? Server yang memutus koneksi HEAD tetapi
 *  melayani GET normal dulu membuat probe selalu null. Penolakan
 *  definitif yang sama persis untuk GET (host loopback, kredensial
 *  Basic lewat http polos) tidak diulang — hanya membuang satu
 *  timeout lagi. Murni agar bisa di-unit-test. */
internal fun probeHeadFailureFallsBack(message: String?): Boolean {
    val m = message ?: return true
    return !m.contains("loopback", ignoreCase = true) &&
        !m.contains("Basic auth requires HTTPS", ignoreCase = true)
}

// Irisan tidur throttle (issue #2499): utang byte ditagih PENUH,
// tetapi tidur dijalankan per irisan ini lalu divonis ulang, agar
// perubahan limit di tengah tidur tetap responsif tanpa cap yang
// membiarkan laju menetap di atas limit minimum.
private const val THROTTLE_SLEEP_SLICE_MS = 2_000L

/** Tidur throttle per-item dalam milidetik (issue #2451): byte yang
 *  sudah melewati jatah [limitKbps] selama [elapsedMs] sejak
 *  [startBytes] ditagih sebagai waktu tunggu PENUH tanpa cap
 *  (issue #2499: cap 2 detik membuat lantai laju segmen paralel
 *  melampaui limit minimum secara menetap).
 *  Limit nonpositif = tanpa batas = 0 — vonis ini wajib ada di sini
 *  karena limit bisa dimatikan pengguna di tengah attempt sesudah cek
 *  awal sleepIfNeeded lolos, dan aritmetika lamanya membagi dengan
 *  limit itu. Murni agar bisa di-unit-test. */
internal fun throttleDelayMs(
    total: Long,
    startBytes: Long,
    elapsedMs: Long,
    limitKbps: Int
): Long {
    if (limitKbps <= 0) return 0L
    val limit = limitKbps * 1024L
    val expected = startBytes + (elapsedMs * limit) / 1000L
    return if (total > expected) {
        ((total - expected) * 1000L) / limit
    } else {
        0L
    }
}

// Internal (bukan private) agar bisa di-unit-test langsung.
internal class SpeedThrottle(
    limitKbps: Int,
    shared: GlobalRateLimiter?
) {
    // Volatile + bisa diganti di tengah attempt (issue #747): perubahan
    // limit per-item harus berlaku langsung ke unduhan yang sedang jalan,
    // seperti limit global lewat GlobalRateLimiter.setLimit.
    @Volatile private var limitKbps: Int = limitKbps
    @Volatile private var shared: GlobalRateLimiter? = shared

    /** Terapkan batas baru di tengah attempt. Mode per-item (shared
     *  null) dan mode global (shared terisi) bisa bertukar mengikuti
     *  nilai limit per-item terbaru, jadi keduanya diganti bersama. */
    fun updateLimit(kbps: Int, newShared: GlobalRateLimiter?) {
        // Pasangan limit+shared diganti atomik terhadap pembaca di
        // sleepIfNeeded (issue #2451): tanpa kunci yang sama, pembaca
        // bisa melihat limit baru 0 bersama shared lama null lalu
        // membagi dengan nol.
        synchronized(lock) {
            // Limit baru berlaku MULAI SEKARANG, bukan retroaktif
            // (issue #2856): basis penagihan (startTime/startBytes
            // per-item, lastSeen global) di-rebase ke posisi saat
            // perubahan pada panggilan delayFor berikutnya, jadi byte
            // yang sah terunduh sebelum limit dipasang/diturunkan
            // tidak ditagih sebagai utang. Pasangan yang sama persis
            // (refresh berulang) tidak me-rebase — utang sah yang
            // sedang berjalan tidak dimaafkan.
            if (kbps != limitKbps || newShared !== shared) {
                rebasePending = true
            }
            limitKbps = kbps
            shared = newShared
        }
    }

    private val lock = Any()
    private var startTime = monotonicNow()
    private var startBytes = 0L
    private var lastSeen = 0L
    private var rebasePending = false

    fun reset(start: Long) = reset(start, monotonicNow())

    internal fun reset(start: Long, nowMs: Long) {
        synchronized(lock) {
            startTime = nowMs
            startBytes = start
            lastSeen = start
            rebasePending = false
        }
    }

    /** Vonis tidur untuk [total] saat [nowMs]; memutasi basis
     *  penagihan. Dipisah dari sleepIfNeeded agar teruji tanpa
     *  coroutine. Internal agar bisa di-unit-test. */
    internal fun delayFor(total: Long, nowMs: Long): Long =
        synchronized(lock) {
            if (limitKbps <= 0) return@synchronized 0L
            if (rebasePending) {
                // Basis baru = posisi persis saat limit berubah
                // (issue #2856); panggilan ini sendiri tanpa utang.
                startTime = nowMs
                startBytes = total
                lastSeen = total
                rebasePending = false
                return@synchronized 0L
            }
            // Total yang MUNDUR tak boleh menggerakkan lastSeen mundur
            // (issue #1296): total gabungan beberapa aliran (segmen
            // paralel) bisa terlihat mundur antar-panggilan, dan lastSeen
            // yang mundur membuat rentang yang sama ditagih dua kali ke
            // limiter global (delta positif palsu di panggilan berikutnya).
            val delta = if (total > lastSeen) {
                val d = total - lastSeen
                lastSeen = total
                d
            } else {
                0L
            }
            val g = shared
            if (g != null) {
                // Delta 0 pada irisan berikutnya tetap menanyakan
                // sisa utang global (issue #2499), bukan lolos.
                g.waitFor(delta)
            } else {
                // Limit dibaca di dalam kunci (issue #2451): cek
                // limitKbps <= 0 di luar kunci bisa basi bila pengguna
                // mematikan batas tepat di antaranya — vonis di atas
                // memulangkan 0, bukan membagi dengan nol.
                throttleDelayMs(total, startBytes, nowMs - startTime, limitKbps)
            }
        }

    suspend fun sleepIfNeeded(totalDownloaded: () -> Long) {
        // Utang ditagih penuh tetapi tidur per irisan + vonis ulang
        // (issue #2499): cap sekali-tidur lama membiarkan segmen
        // paralel membaca chunk berikutnya sesudah 2 detik berapa
        // pun utangnya, jadi laju menetap di atas limit minimum.
        // Irisan menjaga perubahan limit tetap responsif; delay
        // tetap bisa dibatalkan pause/cancel.
        while (true) {
        if (limitKbps <= 0) return
        // Total dihitung SEBELUM lock: pemindaian daftar item di dalam lock
        // menahan segmen lain dan memperlebar window kontensi tiap chunk.
        // Early-return di atas menjaga download tanpa batas tetap tanpa biaya scan.
        val total = totalDownloaded()
        val delayMs = delayFor(total, monotonicNow())
        if (delayMs <= 0) return
        delay(minOf(delayMs, THROTTLE_SLEEP_SLICE_MS))
        }
    }
}

/** Algoritma checksum yang cukup kuat untuk lencana "Checksum verified"
 *  (issue #1605): hanya SHA-256. MD5/SHA-1 rentan collision — cocoknya
 *  bukan bukti integritas (ketidakcocokannya tetap menggagalkan unduhan,
 *  karena beda isi terbukti apa pun algoritmanya). Internal agar bisa
 *  di-unit-test. */
internal fun isStrongChecksumAlgo(algo: String): Boolean =
    algo.equals("SHA-256", ignoreCase = true)

/** Checksum yang dipertahankan item COMPLETED (issue #2660):
 *  hanya SHA-256 sah yang sudah terbukti cocok dan berlencana
 *  checksumVerified — nilainya bukti yang dituntut
 *  decodedChecksumVerified (issue #2597) agar lencana sah tak
 *  hilang sesudah restart. Lencana saja tak cukup (issue #2670):
 *  blob lama bisa membawa lencana true di atas checksum
 *  MD5/SHA-1/kosong/rusak, dan mempertahankannya membuat muatan
 *  basi menetap + janji fungsi ini tak ditegakkan. Nilai yang
 *  dipertahankan bentuk kanonis hex-nya (label/kelompok spasi
 *  dilucuti parseChecksum). Checksum lain tetap dibuang sebagai
 *  muatan mati (issue #2204). Murni agar bisa di-unit-test. */
internal fun retainedChecksumOnComplete(
    checksum: String,
    checksumVerified: Boolean
): String {
    if (!checksumVerified) return ""
    val parsed = parseChecksum(checksum) ?: return ""
    return if (isStrongChecksumAlgo(parsed.first)) parsed.second else ""
}

/** Mirror yang boleh dipakai saat attempt gagal (issue #1602): HANYA mirror
 *  manual yang dipilih pengguna (item.mirrors), dikurangi URL yang sudah
 *  gagal. Auto-mirror GitHub ke proxy pihak ketiga dihapus atas keputusan
 *  pemilik — daftar kosong tetap kosong, tak ada URL proxy yang dibuat.
 *  Internal agar bisa di-unit-test. */
internal fun failoverMirrors(manualMirrors: List<String>, isFailed: (String) -> Boolean): List<String> =
    manualMirrors.filterNot(isFailed)

// Internal (bukan private) agar bisa di-unit-test langsung (lihat WatchdogTest).
/** Watchdog per-unduhan: mendeteksi koneksi macet (tanpa byte baru) atau
 *  kecepatan anjlok (di bawah ambang minimum terus-menerus), lalu melempar
 *  IOException supaya handleFailure bisa pindah mirror / retry. Vonis
 *  lambat nonaktif bila pengguna memasang batas kecepatan di bawah
 *  ambang. Batas itu dinilai dari [limitSupplier] pada TIAP check
 *  (issue #1509), bukan dibekukan saat konstruksi: fitur #747 membuat
 *  perubahan limit berlaku langsung di tengah attempt, jadi watchdog
 *  yang memegang limit lama bisa memvonis "Speed too low" palsu
 *  sesudah pengguna menurunkan limit ke <=2 KB/s (atau sebaliknya,
 *  melewatkan vonis sesudah limit dihapus). */
internal class DownloadHealthWatchdog(
    private val limitSupplier: () -> Int,
    // Jumlah aliran yang BERBAGI limit itu (issue #2859): watchdog
    // menilai byte per-aliran (segmen/sisi adaptif), sedangkan limit
    // per-item/global adalah limit gabungan — pembebasan limit
    // rendah harus menilai jatah per aliran, bukan limit utuh.
    private val streamsSupplier: () -> Int = { 1 },
    // Byte agregat item (semua aliran) untuk vonis tetesan (issue
    // #2859): segmen tersepi tak divonis macet selagi agregat item
    // masih bergerak berguna; -1 = tak diketahui.
    private val aggregateSupplier: () -> Long = { -1L }
) {
    /** Limit tetap (pola lama): pemasok konstan. */
    constructor(limitKbps: Int) : this({ limitKbps })

    private fun limitedLowNow(): Boolean =
        isLimitedLow(limitSupplier(), streamsSupplier())

    private var lastBytes = 0L
    private var lastAt = monotonicNow()
    private var slowSince = 0L
    // Jendela laju byte mentah (issue #2733): tetesan 1 byte per
    // 29 detik mereset vonis macet (byte bergerak) dan vonis
    // lambat (slowSince dibersihkan, speed terhitung 0) selamanya.
    private var dripWindowStartAt = 0L
    private var dripWindowStartBytes = 0L
    // Limit rendah pernah terpasang SELAMA jendela tetesan berjalan
    // (issue #2801): vonis menilai riwayat jendela, bukan limit
    // saat check penutup — menaikkan/menghapus limit di akhir
    // jendela tak boleh memvonis byte yang ditahan throttle sah.
    private var dripWindowLimitedLow = false
    private var dripWindowStartAggregate = -1L

    /** Vonis macet (issue #1898): byte beku selama STALL_TIMEOUT_MS.
     *  Dinilai dari GERAK BYTE (`lastAt` hanya maju saat byte baru
     *  tiba), bukan dari `speed == 0L` semata — jalur single-stream
     *  memberi watchdog kecepatan EMA SpeedTracker yang dipertahankan
     *  saat aliran macet (tak pernah turun ke 0 sesudah sempat jalan),
     *  sehingga syarat speed-nol melumpuhkan vonis ini. `speed == 0L`
     *  tetap memvonis seperti sebelumnya; tanpa limit, byte beku +
     *  speed berapa pun (mis. EMA basi 500 KB/s) ikut memvonis.
     *  Limit pengguna <= 2 KB/s tetap membebaskan bila speed tak nol:
     *  throttle sah membuat byte jarang (kunci tes
     *  limitTurunKeRendahDiTengah_membebaskanVonisLambat). */
    private fun isStalled(now: Long, speed: Long): Boolean =
        now - lastAt >= STALL_TIMEOUT_MS &&
            (speed == 0L || !limitedLowNow())

    fun check(now: Long, downloaded: Long, total: Long, speed: Long) {
        if (total > 0 && downloaded == total) return
        // Total terbukti salah (issue #618): server menyatakan
        // Content-Length LEBIH KECIL dari isi sebenarnya (kelebihan
        // byte ditoleransi by-design, kebijakan #170) — begitu byte
        // melewati total, gerbang lama mematikan SEMUA vonis untuk
        // sisa aliran, jadi koneksi yang kemudian macet total hanya
        // dibatasi read-timeout socket. Perlakukan sebagai total tak
        // diketahui (mode macet-saja di bawah): vonis macet hidup
        // lagi, vonis lambat tetap mati karena totalnya tak dipercaya.
        val totalEfektif = if (total > 0 && downloaded > total) 0L else total
        // Vonis tetesan (issue #2733): nilai byte yang benar-benar
        // tiba dalam satu jendela, bukan proksi speed pemanggil.
        // Ambang jauh di bawah laju berguna 2G stabil (<2 KB/s
        // yang dimaafkan di bawah): <4 KiB per 60 detik bukan laju
        // berguna untuk berkas apa pun, tetapi menahan slot +
        // wake lock tanpa batas. Limit pengguna rendah tetap
        // dibebaskan seperti vonis lain; byte mundur (restart)
        // hanya mereset jendela.
        if (dripWindowStartAt == 0L) {
            dripWindowStartAt = now
            dripWindowStartBytes = downloaded
            dripWindowStartAggregate = aggregateSupplier()
            dripWindowLimitedLow = limitedLowNow()
        } else if (now - dripWindowStartAt >= DRIP_WINDOW_MS) {
            val gain = downloaded - dripWindowStartBytes
            // Agregat item masih bergerak berguna (issue #2859):
            // aliran ini hanya yang tersepi pembagian byte (limit
            // gabungan / server per-koneksi), bukan koneksi mati —
            // vonis menunggu jendela agregat ikut diam.
            val aggregateNow = aggregateSupplier()
            val aggregateGain = if (aggregateNow >= 0 && dripWindowStartAggregate >= 0) {
                aggregateNow - dripWindowStartAggregate
            } else {
                -1L
            }
            if (gain in 0 until MIN_DRIP_WINDOW_BYTES &&
                aggregateGain < MIN_DRIP_WINDOW_BYTES &&
                !dripWindowLimitedLow &&
                !limitedLowNow()
            ) {
                throw IOException(
                    "Connection stalled: only ${Formats.bytes(gain)} in " +
                        "${(now - dripWindowStartAt) / 1000} seconds — retrying"
                )
            }
            dripWindowStartAt = now
            dripWindowStartBytes = downloaded
            dripWindowStartAggregate = aggregateNow
            dripWindowLimitedLow = limitedLowNow()
        } else if (limitedLowNow()) {
            dripWindowLimitedLow = true
        }
        if (downloaded != lastBytes) {
            lastBytes = downloaded
            lastAt = now
            // Byte bergerak = koneksi hidup: maafkan lambat. Tanpa ini,
            // unduhan di jaringan lemah (mis. 2G, <2 KB/s tapi stabil)
            // divonis mati tiap 20 detik lalu retry gagal terus — padahal
            // yang boleh divonis hanya byte yang macet total.
            slowSince = 0L
        }
        if (totalEfektif <= 0) {
            // Total tak diketahui (unknown-length): hanya vonis macet
            // total, bukan vonis lambat — kecepatan unduhan segmen
            // memang burst sehingga ambang 2 KB/s memberi vonis palsu.
            if (isStalled(now, speed)) {
                throw IOException(
                    "Connection stalled: no data for ${STALL_TIMEOUT_MS / 1000} seconds — retrying"
                )
            }
            return
        }
        if (speed > 0 && !limitedLowNow() && speed < MIN_GOOD_SPEED_BPS) {
            if (slowSince == 0L) slowSince = now
            if (now - slowSince >= LOW_SPEED_TIMEOUT_MS) {
                throw IOException(
                    "Speed too low (${Formats.bytes(speed)}/s) — try mirror/retry"
                )
            }
        } else if (isStalled(now, speed)) {
            throw IOException(
                "Connection stalled: no data for ${STALL_TIMEOUT_MS / 1000} seconds — retrying"
            )
        } else {
            slowSince = 0L
        }
    }

    companion object {
        private const val MIN_GOOD_SPEED_BPS = 2L * 1024
        private const val LOW_SPEED_TIMEOUT_MS = 20_000L
        private const val STALL_TIMEOUT_MS = 30_000L
        private const val DRIP_WINDOW_MS = 60_000L
        private const val MIN_DRIP_WINDOW_BYTES = 4L * 1024

        /** Limit pengguna di bawah/sama ambang kecepatan minimum:
         *  kecepatan rendah sesudahnya adalah akibat limit yang sah,
         *  bukan koneksi sakit. Murni agar teruji langsung. */
        internal fun isLimitedLow(limitKbps: Int): Boolean =
            isLimitedLow(limitKbps, streams = 1)

        /** Varian per-aliran (issue #2859): limit gabungan yang
         *  terbagi ke [streams] aliran membebaskan vonis bila jatah
         *  per aliran di bawah/sama ambang — limit global 3 KB/s
         *  atas puluhan segmen sah membuat tiap aliran menetes di
         *  bawah ambang tetesan. Murni agar teruji langsung. */
        internal fun isLimitedLow(limitKbps: Int, streams: Int): Boolean =
            limitKbps > 0 &&
                limitKbps * 1024L <= MIN_GOOD_SPEED_BPS * streams.coerceAtLeast(1)
    }
}

/** Pembatas kecepatan bersama antar item: sliding window 10 dtk.
 *  Window di-reset saat idle > 10 dtk, jadi pause/resume tidak menghentikan
 *  throttle (akumulasi sejak dibuat membuat throttle mati setelah jeda lama). */
// Internal (bukan private) agar bisa di-unit-test langsung.
internal class GlobalRateLimiter(@Volatile private var limitKbps: Int) {
    private val lock = Any()
    private var windowStart = monotonicNow()
    private var windowBytes = 0L

    /** Ganti batas: download yang sedang jalan langsung ikut nilai
     *  baru mulai sekarang. Window di-rebase saat nilai benar-benar
     *  berubah (issue #2856): byte jendela yang terunduh sah pada
     *  limit lama tidak ditagih ulang pada limit baru yang lebih
     *  rendah. Nilai sama (refresh berulang) tidak me-rebase. */
    fun setLimit(kbps: Int) {
        val coerced = kbps.coerceAtLeast(1)
        synchronized(lock) {
            if (coerced != limitKbps) {
                limitKbps = coerced
                windowStart = monotonicNow()
                windowBytes = 0L
            }
        }
    }

    fun waitFor(bytes: Long): Long {
        synchronized(lock) {
            val now = monotonicNow()
            val limit = limitKbps * 1024L
            // Window kedaluwarsa hanya di-reset bila utangnya sudah
            // lunas (issue #2499): reset membabi buta memaafkan sisa
            // utang >10 detik dan membuka burst baru di atas limit.
            if (now - windowStart > GLOBAL_WINDOW_MS &&
                (windowBytes * 1000L) / limit <= now - windowStart
            ) {
                windowStart = now
                windowBytes = 0
            }
            windowBytes += bytes
            val elapsed = now - windowStart
            val targetMs = (windowBytes * 1000L) / limit
            // Utang penuh tanpa cap (issue #2499); pemanggil tidur
            // per irisan lalu menanyakan sisa lewat waitFor(0).
            return if (targetMs > elapsed) targetMs - elapsed else 0L
        }
    }

    companion object {
        private const val GLOBAL_WINDOW_MS = 10_000L
    }
}
