package com.tasirin.httpdownloadmanager.remote

import android.Manifest
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.annotation.SuppressLint
import androidx.core.net.toUri
import androidx.core.content.ContextCompat
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.util.Log
import com.tasirin.httpdownloadmanager.App
import com.tasirin.httpdownloadmanager.util.CrashLog
import com.tasirin.httpdownloadmanager.data.DownloadItem
import com.tasirin.httpdownloadmanager.data.DownloadItemCodec
import com.tasirin.httpdownloadmanager.data.DownloadState
import com.tasirin.httpdownloadmanager.download.AddDownloadResult
import com.tasirin.httpdownloadmanager.download.AddRejection
import com.tasirin.httpdownloadmanager.download.MAX_ACTIVE_QUEUE_ITEMS
import com.tasirin.httpdownloadmanager.download.isBlockedRedirectHost
import com.tasirin.httpdownloadmanager.download.urlHostOf
import com.tasirin.httpdownloadmanager.util.FileSaver
import com.tasirin.httpdownloadmanager.util.openClaimedNoFollowOutput
import com.tasirin.httpdownloadmanager.util.openNewNoFollowOutput
import com.tasirin.httpdownloadmanager.util.openNoFollowInput
import com.tasirin.httpdownloadmanager.util.dirStillCanonical
import com.tasirin.httpdownloadmanager.util.MediaLibrary
import com.tasirin.httpdownloadmanager.util.FileNames
import com.tasirin.httpdownloadmanager.util.Formats
import com.tasirin.httpdownloadmanager.util.Hex
import com.tasirin.httpdownloadmanager.util.sha256Digest
import com.tasirin.httpdownloadmanager.util.MimeTypes
import com.tasirin.httpdownloadmanager.util.Permissions
import com.tasirin.httpdownloadmanager.util.StoragePrefs
import com.tasirin.httpdownloadmanager.util.SocialMediaExtractor
import com.tasirin.httpdownloadmanager.util.versionCodeCompat
import com.tasirin.httpdownloadmanager.util.packageInfoCompat
import fi.iki.elonen.NanoHTTPD
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.io.FileInputStream
import java.io.InputStream
import java.io.RandomAccessFile
import java.io.FileOutputStream
import java.io.BufferedOutputStream
import java.net.Inet4Address
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.zip.ZipOutputStream
import java.net.NetworkInterface
import java.security.MessageDigest
import java.util.Locale
import java.util.Collections

class HttpControlServer(appContext: Context) : NanoHTTPD(StoragePrefs.serverPort(appContext)) {
    // Object ini hidup seumur proses (disimpan statis di App.httpServer):
    // simpan Application context saja, jangan pernah Activity (anti-leak).
    @SuppressLint("StaticFieldLeak")
    private val context: Context = appContext.applicationContext

    // Runner HTTP berbatas koneksi global (issue #1563): dipasang
    // sekali saat konstruksi, sebelum start() mana pun.
    init {
        setAsyncRunner(BoundedHttpRunner())
    }

    /** Bungkus stream soket klien dengan penjaga tenggat baca
     *  (issue #2868, diperluas #2988): loop baca body
     *  mendaftarkan anggarannya di thread worker, pembungkus
     *  memasang soTimeout sebesar sisa anggaran sebelum tiap
     *  bacaan soket sehingga klien yang mengirim 1 byte lalu
     *  diam gugur di tenggat form 15 detik, bukan di timeout
     *  soket bawaan 60 detik; di luar loop body pembungkus
     *  menegakkan anggaran total fase header supaya tetesan
     *  header pra-auth/keep-alive tak menahan worker tanpa
     *  batas. */
    override fun createClientHandler(
        acceptSocket: java.net.Socket,
        inputStream: InputStream
    ): NanoHTTPD.ClientHandler =
        super.createClientHandler(
            acceptSocket,
            DeadlineSocketInputStream(inputStream, acceptSocket)
        )

    @Volatile
    var lastError: String? = null
        private set

    private var cacheCleanupDone = false
    private val serverScope = CoroutineScope(
        SupervisorJob() + Dispatchers.IO + CoroutineExceptionHandler { _, e ->
            runCatching { Log.w("HttpControlServer", "coroutine error", e) }
        })

    private var periodicCleanupJob: Job? = null
    private val sseClients = CopyOnWriteArrayList<SseStream>()
    @Volatile private var sseJob: Job? = null
    @Volatile private var sseLastFrameHash = 0L
    @Volatile private var sseLastPushAt = 0L
    private val shareTokens = ConcurrentHashMap<String, ShareEntry>()
    private val shareLock = Any()
    /** Token unduh ZIP sekali-pakai untuk navigasi anchor fallback (tak bisa
     *  membawa header XHR): terikat SATU target ZIP persis (issue
     *  #3056) + kedaluwarsa ms. Pemakaian pertama range apa pun
     *  mengonsumsinya lalu hangus ke peta terbakar. */
    private class ZipDlToken(val expiresAt: Long, val targetKey: String)
    private val zipDlTokens = ConcurrentHashMap<String, ZipDlToken>()

    /** Token zt yang sudah terbakar oleh request pertamanya (issue
     *  #1240, diikat target issue #3056): tetap dikenali sampai
     *  kedaluwarsa HANYA untuk request Range lanjutan target yang
     *  sama. Inisiasi baru atau target lain ditolak. */
    private val zipDlBurnedTokens = ConcurrentHashMap<String, ZipDlToken>()
    private val lifecycleLock = Any()
    // Penanda generasi stop: startServer berjalan sebagian di LUAR
    // lifecycleLock (tidur antar-retry tak boleh memblokir request),
    // jadi stopServer menaikkan penanda ini di dalam kunci dan
    // startServer membatalkan dirinya bila penanda berubah (#311).
    @Volatile
    private var stopGeneration = 0L
    private val itemsCacheLock = Any()
    @Volatile private var galleryCache: Triple<Long, List<String>, MediaLibrary.MediaScanResult>? = null
    // Generasi cache galeri (issue #2679): naik setiap invalidasi.
    // Scan berjalan lambat di luar kunci, jadi hasilnya hanya boleh
    // dipasang bila generasi belum berubah sejak scan dimulai —
    // kalau tidak, daftar pra-upload/hapus hidup lagi dan menimpa
    // cache segar sampai TTL habis. Pola yang sama dengan cache
    // durasi video. Keduanya hanya disentuh di bawah kunci ini
    // (baca cache tetap @Volatile tanpa kunci).
    private val galleryCacheLock = Any()
    private var galleryCacheGeneration = 0L
    // Nomor urut mulai scan galeri (issue #2745): dua scan paralel
    // tanpa invalidasi di antaranya sama-sama lolos syarat
    // generasi, jadi yang selesai terakhir bisa menimpa hasil scan
    // yang mulai lebih baru dengan potret lebih tua. Hanya scan
    // berurutan mulai tertinggi yang boleh memasang. Keduanya
    // hanya disentuh di bawah galleryCacheLock.
    private var galleryScanSeq = 0L
    private var galleryCacheScanSeq = 0L
    // Throttle log "galeri kosong karena filter folder" (maks 1x / 5 menit per
    // sesi server) supaya LogActivity tidak kebanjiran saat pengguna menatap
    // galeri kosong.
    @Volatile private var lastGalleryEmptyLog = 0L
    private val loginAttempts = ConcurrentHashMap<String, LoginAttempt>()
    // Cache vonis izin URI media (issue #1299): cabang MediaStore
    // menjalankan query RELATIVE_PATH + pindai izin persisten untuk
    // SETIAP request media/thumb (termasuk zap galeri), jadi vonis
    // per-URI disimpan sebentar. TTL pendek membatasi jeda pencabutan.
    // Issue #1455: cakupan diperluas ke authority dokumen SAF (jalur
    // SAF membayar IPC persistedUriPermissions + membangun ulang
    // daftar izin tiap request) dan ke vonis writable (cache terpisah:
    // izin baca dan tulis adalah vonis yang berbeda). Risiko basi
    // setara jalur MediaStore lama — tertahan TTL 5 detik yang sama.
    private val mediaUriAllowedCache = ConcurrentHashMap<String, Pair<Boolean, Long>>()
    private val mediaUriWritableCache = ConcurrentHashMap<String, Pair<Boolean, Long>>()
    private val mediaUriAllowedCacheTtlMs = 5_000L
    // TTL cache root FS (issue #1917): sama 5 detik dengan vonis URI
    // MediaStore di atas, supaya pencabutan izin All files access saat
    // server jalan tanpa UI menutup akses FS paling lambat 5 detik —
    // bukan tanpa batas waktu seperti sebelumnya.
    private val fsRootsCacheTtlMs = 5_000L

    private val fsStatsCache = ConcurrentHashMap<String, Pair<Long, Triple<Int, Long, Boolean>>>()
    private val fsStatsCacheTtlMs = 60_000L
    // Cache listing folder media per root (MediaStore): membrowse halaman demi
    // halaman tidak perlu me-query ulang seluruh koleksi tiap request. Isinya
    // kini HANYA nama subfolder + jumlah berkas langsung (issue #1581):
    // berkas halaman diambil per halaman lewat LIMIT/OFFSET, jadi daftar
    // berkas penuh tak pernah ditahan di RAM. Dibatalkan saat ada perubahan
    // media (upload/aksi fs) atau kedaluwarsa 5 dtk.
    private val fsMediaCache = ConcurrentHashMap<String, Pair<Long, Triple<List<String>, Int, Boolean>>>()
    // Cache listing folder biasa untuk pagination: tanpa ini, tiap offset
    // membaca dan mengurutkan ulang folder besar. Satu slot saja agar RAM tetap
    // kecil di device kelas bawah; aksi tulis langsung membuangnya.
    private class FsFileListing(val path: String, val entries: List<File>, val total: Int)
    @Volatile private var fsFileListingCache: Pair<Long, FsFileListing>? = null
    // completedUploads / finalizingUploads / failedUploads hidup di
    // companion (proses), BUKAN per instance — lihat catatan di sana
    // (issue #736).
    private val uploadLocks = ConcurrentHashMap<String, UploadLock>()
    private val finalizingGate = Any()
    private val uploadLockGate = Any()
    // Serialisasi klaim-nama rename/move dalam proses (lihat fsActionFiles).
    private val fsModifyGate = Any()
    private val singleUploadNameGate = Any()
    private val reservedUploadBytes = java.util.concurrent.atomic.AtomicLong()
    private val uploadBufferReservation = Any()
    @Volatile private var cachedUploadBufferBytes = 0L
    @Volatile private var cachedUploadBufferAt = 0L
    // Probe & cache durasi video galeri (di-extract ke helper terpisah,
    // pola ServerThumbnail: context + lambda izin akses). Metadata tidak
    // berubah, jadi cukup di-hold di memori; dibuat malas agar konstruktor
    // server tidak menyentuh disk.
    private val videoDurations by lazy {
        ServerVideoDurations(context, ::isFsPathAllowed, ::isMediaUriAllowed)
    }
    // Cache itemsJson berdasarkan signature; satu Pair agar sig & JSON tidak
    // pernah terbaca sebagai versi campuran saat request server paralel.
    @Volatile private var cachedItems: Pair<Long, JSONArray>? = null
    // Cache statusObject: jarang berubah (port, readOnly, versi).
    @Volatile private var cachedStatusJson: JSONObject? = null
    // Nilai weakCredentials yang dipakai membangun cache di atas
    // (issue #1873): keadaan penyimpanan lemah berubah saat
    // re-enkripsi start/simpan berhasil — tanpa pembanding ini cache
    // menyajikan chip peringatan basi sampai read-only berubah.
    @Volatile private var cachedStatusWeak: Boolean? = null
    // Statistik folder dihitung paralel: listing folder dengan banyak subfolder
    // tidak lagi menunggu N listFiles() berurutan (lambat di storage TV box).
    // Pool bisa mati saat stopServer() lalu startServer() pada instance yang
    // sama (toggle server di Settings) — liveStatPool() membuat pool baru
    // otomatis supaya listing subfolder tidak gagal setelah restart server.
    @Volatile private var statPool: ThreadPoolExecutor = newStatPool()
    @Volatile private var statPoolEnabled = true
    // Rate limiter per-IP untuk /api/snapshot: cegah client hammered dengan
    // polling cepat (1 req/detik/IP sudah cukup untuk UI responsif).
    private val snapshotLastHit = ConcurrentHashMap<String, Long>()
    // Rate limiter per-IP untuk probe /api/social_options (issue #1578):
    // satu probe menahan 1 worker HTTP sampai 20 detik, jadi tanpa
    // throttle satu IP bisa menghabiskan seluruh pool 32 worker.
    private val socialLastHit = ConcurrentHashMap<String, Long>()
    // Cache allowedFsRoots: dibangun ulang saat settings berubah ATAU
    // saat TTL 5 detik habis (issue #1917), bukan setiap request (16x
    // per request file manager). Varian canonical di-cache sejajar agar
    // cek path tak membayar canonicalize N root per panggilan (satu I/O
    // per root) — invalidasi ikut yang sama.
    @Volatile private var cachedFsRoots: List<File>? = null
    @Volatile private var cachedFsRootsCanonical: List<String>? = null
    // Kunci balapan cache root FS (issue #2004): urutan baca-rebuild-
    // tulis di allowedFsRoots() harus atomik terhadap pengosongan
    // field di invalidateFsRootsCache() — tanpa kunci, invalidasi
    // yang menyelinap di tengah rebuild membuat rebuild menimpa cache
    // segar sementara penanda akses-penuh tetap null, dan jaring
    // pengaman onResume (invalidateFsRootsCacheIfFullAccessChanged)
    // menjadi no-op sampai invalidasi + rebuild-dari-kosong
    // berikutnya. Satu kunci ini juga menutup penugasan kanonik di
    // canonicalFsRoots() (balapan kembar yang sama: kanonik basi bisa
    // bangkit lagi sesudah invalidasi) dan pembacaan penanda di
    // invalidateFsRootsCacheIfFullAccessChanged().
    private val fsRootsLock = Any()
    // Akses penuh yang dipakai saat cachedFsRoots dibangun (issue
    // #1887): pencabutan izin sistem di luar aplikasi tak memicu
    // invalidasi lain, jadi onResume membandingkan nilai ini dengan
    // yang berlaku kini dan baru membuang cache bila berubah.
    // Rebuild karena TTL habis TIDAK menimpa penanda ini (issue
    // #1944): penanda dipertahankan supaya onResume tetap bisa
    // mendeteksi perubahan dan membuang seluruh cache.
    @Volatile private var cachedFsRootsFullAccess: Boolean? = null
    // Jam monotonik (elapsedRealtime) saat cachedFsRoots dibangun
    // (issue #1917): tanpa cap waktu, cache hidup selamanya dan
    // pencabutan izin di luar UI tak pernah menutup akses FS.
    @Volatile private var cachedFsRootsBuiltAtMs = 0L

    private fun newStatPool(): ThreadPoolExecutor {
        val pool = Executors.newFixedThreadPool(
            Runtime.getRuntime().availableProcessors().coerceIn(2, 4)
        ) as ThreadPoolExecutor
        // Auto-heal: bila pool di-shutdownNow() saat request sedang jalan
        // (race antara liveStatPool() dan stopServer()), pool baru otomatis
        // dibuat supaya request berikutnya tidak selalu gagal dengan
        // RejectedExecutionException.
        pool.rejectedExecutionHandler =
            java.util.concurrent.RejectedExecutionHandler { task, _ ->
                // Tugas dari submit() adalah FutureTask: batalkan agar .get()
                // pemanggil langsung gagal (fallback statistik nol), bukan
                // menggantung selamanya dan membocorkan thread NanoHTTPD
                // saat stop-server beradu dengan listing file manager.
                runCatching { (task as? java.util.concurrent.Future<*>)?.cancel(false) }
                // Jangan execute ulang di sini: bila pool tetap shutdown,
                // handler terpanggil rekursif sampai StackOverflow. Buang
                // tugas + catat; request berikutnya memakai pool baru lewat
                // liveStatPool() yang auto-heal.
                runCatching { appendLog("stat task rejected (pool restarting/stopped)") }
            }
        return pool
    }

    private fun liveStatPool(): ThreadPoolExecutor {
        synchronized(lifecycleLock) {
            if (statPoolEnabled && statPool.isShutdown) statPool = newStatPool()
            return statPool
        }
    }

    /** Pool pekerja HTTP global (issue #1563): thread tetap + antrean
     *  terbatas. Tak pernah di-shutdown (preseden ProbePool) agar
     *  stop/start pada instance yang sama tetap aman — closeAll pada
     *  runner hanya menutup handler yang sedang berjalan. Thread
     *  inti boleh kedaluwarsa saat menganggur (issue #2807):
     *  instance yang diganti saat ganti port tak lagi meninggalkan
     *  sampai 32 thread yatim seumur proses, sedangkan pool yang
     *  sama tetap menerima tugas sesudah stop/start karena ia
     *  tidak di-shutdown, hanya thread menganggurnya yang mati
     *  dan dibuat lagi saat tugas berikutnya datang. */
    private val httpWorkerPool = ThreadPoolExecutor(
        HTTP_WORKER_THREADS, HTTP_WORKER_THREADS,
        HTTP_WORKER_KEEP_ALIVE_MS, TimeUnit.MILLISECONDS,
        java.util.concurrent.ArrayBlockingQueue(HTTP_WORKER_QUEUE_MAX),
        { r -> Thread(r, "http-worker").apply { isDaemon = true } }
    ).apply { allowCoreThreadTimeOut(true) }

    /** AsyncRunner NanoHTTPD berbatas koneksi (issue #1563): runner
     *  bawaan membuat thread baru per koneksi tanpa batas, jadi banjir
     *  koneksi dari LAN bisa menguras thread + memori HP kelas bawah.
     *  Runner ini mencatat tiap ClientHandler selama hidupnya (untuk
     *  closeAll saat stop, meniru DefaultAsyncRunner) dan menjalankannya
     *  di pool terbatas; submit yang ditolak (pool + antrean penuh)
     *  menutup handler agar soket koneksi berlebih langsung lepas. */
    private inner class BoundedHttpRunner : NanoHTTPD.AsyncRunner {
        private val running =
            Collections.synchronizedList(mutableListOf<NanoHTTPD.ClientHandler>())

        override fun exec(clientHandler: NanoHTTPD.ClientHandler) {
            running.add(clientHandler)
            try {
                httpWorkerPool.execute(clientHandler)
            } catch (e: RejectedExecutionException) {
                running.remove(clientHandler)
                runCatching { clientHandler.close() }
            }
        }

        override fun closed(clientHandler: NanoHTTPD.ClientHandler) {
            running.remove(clientHandler)
        }

        override fun closeAll() {
            // Salin dulu: closed() mengubah daftar selama iterasi.
            for (handler in ArrayList(running)) {
                runCatching { handler.close() }
            }
        }
    }
    private var cachedHtml: String? = null
    private val appVersion: String by lazy {
        // SDK 35 menandai versionName nullable — paksa non-null supaya by lazy aman.
        runCatching {
            context.packageManager.packageInfoCompat(context.packageName).versionName
        }.getOrNull() ?: "?"
    }
    private val appBuild: Int by lazy {
        runCatching {
            context.packageManager.packageInfoCompat(context.packageName).versionCodeCompat().toInt()
        }.getOrDefault(0)
    }
    private val serverLog = ServerLog()
    private val mediaMetaCache = ConcurrentHashMap<String, Pair<Long, MediaMeta>>()

    // Cache snapshot terakhir untuk throttle: throttled request mengembalikan
    // JSON yang sama tanpa rebuild, sehingga UI tetap responsif.
    @Volatile private var lastSnapshotJson = "{}"

    /** Bangun snapshot baru DAN update cache. */
    private fun buildSnapshot(): JSONObject {
        val payload = JSONObject()
            .put("items", itemsJson())
            .put("status", statusObject())
        lastSnapshotJson = payload.toString()
        return payload
    }

    /** Kembalikan JSON snapshot cache untuk throttle request. */
    private fun snapshotPayloadCached(): String = lastSnapshotJson

    /** Pintu masuk NanoHTTPD: setiap respons yang keluar
     *  dibungkus penjaga macet tulis (issue #3032) agar klien
     *  yang berhenti membaca tak menahan worker tanpa batas. */
    override fun serve(session: IHTTPSession): Response =
        guardResponseWriteStall(serveInternal(session))

    /** Dispatch + penjaga desync body tak terbaca (issue
     *  #3057): respons untuk request ber-body yang handlernya
     *  tak mengonsumsi body wajib menutup koneksi, apa pun
     *  cabang dispatch yang menjawabnya. */
    private fun serveInternal(session: IHTTPSession): Response {
        val response = serveDispatch(session)
        if (shouldCloseForUnreadBody(
                session.method.name, session.uri, session.headers
            )
        ) {
            response.closeConnection()
        }
        return response
    }

    private fun serveDispatch(session: IHTTPSession): Response {
        // Header request ini utuh terbaca (issue #2988): anggaran
        // header keep-alive berikutnya meng-arm ulang dari bacaan
        // pertamanya, tak mewarisi sisa anggaran request ini.
        markCurrentRequestHeaderComplete()
        // NanoHTTPD internal pool bisa terminated saat stop/start server;
        // tangkap RejectedExecutionException supaya tidak crash.
        if (!isAlive) {
            val restarting = newFixedLengthResponse(
                Response.Status.SERVICE_UNAVAILABLE,
                "text/plain; charset=utf-8", "Server restarting"
            )
            secureHeaders(restarting)
            return restarting
        }
        val startedAt = System.currentTimeMillis()
        // Anti DNS-rebinding (issue #2266): Host domain publik ditolak
        // sebelum dispatch apa pun, termasuk login/share.
        if (!ServerSecurity.isHostHeaderAllowed(session.headers["host"])) {
            val denied = newFixedLengthResponse(
                Response.Status.FORBIDDEN,
                "text/plain; charset=utf-8",
                "Forbidden"
            )
            secureHeaders(denied)
            appendRequestLog(session, denied, System.currentTimeMillis() - startedAt)
            return denied.closeConnection()
        }
        if (!ServerSecurity.isStateChangeAllowed(
                session.method.name, session.uri, session.headers["x-requested-with"]
            ) && !peekZipDlTokenFor(session)
        ) {
            val denied = newFixedLengthResponse(
                Response.Status.FORBIDDEN,
                "text/plain; charset=utf-8",
                "Forbidden"
            )
            secureHeaders(denied)
            appendRequestLog(session, denied, System.currentTimeMillis() - startedAt)
            // Body POST tak dibaca di jalur tolak ini: tutup koneksi agar sisa
            // body tak terbaca sebagai request berikutnya (desync keep-alive).
            return denied.closeConnection()
        }
        // Rate-limit per-IP untuk endpoint polling/cache yang sering: mencegah
        // klien/script hammering menguras CPU server saat banyak device meloop.
        // pinOk untuk snapshot dinilai SEKALI per request (issue #1383):
        // hasilnya dipakai gerbang throttle ini DAN cabang dispatch di
        // bawah — dulu fungsi yang sama (baca prefs + cek sesi) dipanggil
        // dua kali untuk request yang sama.
        val isSnapshot = session.method == Method.GET && session.uri == "/api/snapshot"
        var snapshotPinOk = false
        if (isSnapshot) {
            snapshotPinOk = pinOk(session)
            if (!snapshotPinOk) {
                val un = unauthorized()
                secureHeaders(un)
                appendRequestLog(session, un, System.currentTimeMillis() - startedAt)
                return un
            }
            // Kunci throttle = IP mentah (bukan X-Forwarded-For): header itu
            // hanya dipercaya dari loopback sehingga app lokal bisa memutar
            // nilainya untuk lolos rate-limit; konsisten dengan throttle login.
            val ip = session.remoteIpAddress.ifEmpty { "unknown" }
            val now = System.currentTimeMillis()
            // getOrPut Kotlin tidak atomik di ConcurrentHashMap: dua request
            // paralel dari IP sama bisa sama-sama lolos throttle. Kunci eksplisit.
            val throttledPayload: String? = synchronized(snapshotLastHit) {
                val last = snapshotLastHit.getOrDefault(ip, 0L)
                // Cache awal "{}" belum pernah dibangun (start/restart + request
                // paralel): sajikan fresh agar klien tak dapat daftar kosong sekedip.
                if (now - last < SNAPSHOT_RATE_MS && lastSnapshotJson != "{}") snapshotPayloadCached()
                else {
                    snapshotLastHit[ip] = now
                    null
                }
            }
            if (throttledPayload != null) {
                // Throttle: kembalikan snapshot cache terakhir tanpa rebuild.
                val throttled = newFixedLengthResponse(
                    Response.Status.OK,
                    "application/json; charset=utf-8",
                    throttledPayload
                )
                secureHeaders(throttled)
                appendRequestLog(session, throttled, System.currentTimeMillis() - startedAt)
                return throttled
            }
        }
        val response = try {
            when {
                session.method == Method.POST && session.uri == "/api/login" -> login(session)
                session.method == Method.GET && session.uri.startsWith("/share/") ->
                    serveShare(session)
                session.method == Method.GET && session.uri.startsWith("/stream_part/") ->
                    servePartial(session)
                // Snapshot memakai nilai pinOk yang sudah dinilai di
                // gerbang throttle (issue #1383); route lain menilai di sini.
                (isSnapshot && snapshotPinOk) || pinOk(session) -> when {
                    session.method == Method.GET && session.uri == "/" -> htmlPage()
                    session.method == Method.GET && session.uri == "/api/pin_enabled" ->
                        jsonResponse(JSONObject().put("enabled", pinEnabled()))
                    session.method == Method.GET && session.uri == "/api/downloads" -> downloadsJson()
                    session.method == Method.GET && session.uri == "/api/snapshot" -> snapshotJson()
                    session.method == Method.GET && session.uri == "/api/events" -> sseResponse()
                    session.method == Method.POST && session.uri == "/api/share" -> createShare(session)
                    session.method == Method.POST && session.uri == "/api/share_revoke" -> revokeShare(session)
                    session.method == Method.GET && session.uri == "/api/shares" -> listShares(session)
                    session.method == Method.POST && session.uri == "/api/share_revoke_id" -> revokeShareById(session)
                    session.method == Method.GET && session.uri == "/api/gallery" -> galleryJson(session)
                    session.method == Method.GET && session.uri == "/api/fs" -> fsList(session)
                    session.method == Method.GET && session.uri == "/api/thumb" -> serveThumb(session)
                    session.method == Method.GET && session.uri == "/api/media" -> serveMedia(session)
                    session.method == Method.POST && session.uri == "/api/add" -> addDownload(session)
                    session.method == Method.GET && session.uri.startsWith("/api/social_options") -> socialOptions(session)
                    session.method == Method.POST && session.uri == "/api/upload" -> handleUpload(session)
                    session.method == Method.GET && session.uri == "/api/upload_verify" -> uploadVerify(session)
                    session.method == Method.POST && session.uri == "/api/action" -> runAction(session)
                    session.method == Method.POST && session.uri == "/api/fs_action" -> fsAction(session)
                    session.method == Method.GET && session.uri == "/api/fs_zip" -> fsZip(session)
                    session.method == Method.GET && session.uri == "/api/media_zip" -> mediaZip(session)
                    session.method == Method.GET && session.uri == "/api/zip_token" -> mintZipDlToken(session)
                    session.method == Method.GET && session.uri.startsWith("/file/") -> serveFile(session)
                    session.method == Method.POST && session.uri == "/api/logout" -> logout()
                    else -> newFixedLengthResponse(
                        Response.Status.NOT_FOUND,
                        "text/plain; charset=utf-8",
                        "Not found"
                    )
                }
                session.method == Method.GET && session.uri == "/" ->
                    loginPage("", loginNonceFor(session.remoteIpAddress.ifEmpty { "unknown" }))
                else -> unauthorized()
            }
        } catch (e: RejectedExecutionException) {
            appendLog("Server pool terminated, request rejected")
            // Tutup koneksi juga di sini (issue #816): dua cabang error
            // lain di serve() sudah menutupnya (#705/#782) — penolakan
            // bisa datang sesudah body terbaca sebagian, dan menyisakan
            // koneksi keep-alive terbuka membuka lagi desync yang sama.
            newFixedLengthResponse(
                Response.Status.SERVICE_UNAVAILABLE,
                "text/plain; charset=utf-8",
                "Server restarting, try again"
            ).closeConnection()
        } catch (_: BodyTooLargeException) {
            newFixedLengthResponse(
                Response.Status.PAYLOAD_TOO_LARGE,
                "text/plain; charset=utf-8",
                "Request body too large"
            ).closeConnection()
        } catch (e: Exception) {
            logError(e)
            // Koneksi WAJIB ditutup (issue #782, kelas yang sama dengan
            // #705): handler bisa melempar di tengah pembacaan body
            // (readForm), menyisakan byte body yang akan dibaca sebagai
            // awal request berikutnya pada koneksi keep-alive yang sama.
            newFixedLengthResponse(
                Response.Status.INTERNAL_ERROR,
                "text/plain; charset=utf-8",
                "Internal server error"
            ).closeConnection()
        }
        secureHeaders(response)
        appendRequestLog(session, response, System.currentTimeMillis() - startedAt)
        return response
    }

    private fun appendRequestLog(session: IHTTPSession, response: Response, elapsedMs: Long) {
        // Endpoint polling/thumb dipanggil terus saat halaman aktif;
        // tanpa filter ini buffer hanya berisi request rutin. Akses
        // berkas/media sukses (/api/fs, /api/media, /api/gallery*)
        // sengaja TIDAK difilter (issue #1594): jejak forensik.
        if (shouldSkipRequestLog(
                session.method.name, response.status.requestStatus, session.uri,
                session.param("chunk")?.toIntOrNull(),
                session.param("chunks")?.toIntOrNull()
            )
        ) {
            return
        }
        val remote = session.remoteIpAddress.orEmpty()
        val query = ServerSecurity.redactQueryForLog(session.queryParameterString?.take(160))
        // Path ikut disensor: /share/<token> setara password dan tak boleh
        // masuk buffer log / ekspor TXT (query token= sudah disensor).
        // URI dipotong sebelum redaksi (issue #2866): buffer log
        // hanya menyimpan 400 char, URI raksasa tak perlu diproses
        // utuh; token rute /share/ berada di awal path.
        val safeUri = ServerSecurity.redactUriForLog(session.uri.take(512))
        appendLog(
            "${session.method.name} $safeUri$query -> HTTP ${response.status.requestStatus} " +
                "(${elapsedMs}ms) $remote"
        )
    }

    /** Tidur interupsi yang aman main-thread: start/stop server bisa dipanggil
     *  dari toggle Settings (main thread); Thread.sleep di sana = ANR. Di main
     *  thread lewati jeda (retry langsung), di background tetap jeda normal. */
    private fun sleepInterruptibly(ms: Long) {
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) return
        try { Thread.sleep(ms) } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    fun startServer() {
        var startGeneration = 0L
        synchronized(lifecycleLock) {
            if (isAlive) return
            // Retry loop: NanoHTTPD internal pool bisa belum ready setelah stop();
            // tunggu & coba lagi sampai 3x (total ~600ms) supaya tidak crash.
            invalidateFsRootsCache()
            invalidateStatusCache()
            statPoolEnabled = true
            // Bila statPool shutdown (stopServer() sebelumnya), buat baru supaya
            // request pertama setelah restart tidak gagal dengan RejectedExecutionException.
            // Pakai isShutdown: pool yang sedang shutdown tapi belum terminated
            // tetap menolak submit baru.
            if (statPool.isShutdown) statPool = newStatPool()
            // Tangkap generasi DI DALAM kunci yang sama dengan setup:
            // stop yang mendarat di antara setup dan tangkapan pun
            // terdeteksi, bukan tertutup tangkapan yang lebih baru.
            startGeneration = stopGeneration
        }
        var lastEx: IOException? = null
        for (attempt in 1..3) {
            // Stop mendarat selama start berjalan di luar kunci:
            // batalkan start daripada server berakhir MENYALA
            // bertentangan dengan aksi stop terakhir (#311).
            if (stopGeneration != startGeneration) {
                appendLog("SERVER START ABORTED: stop requested during start")
                return
            }
            try {
                super.start(SERVER_SOCKET_TIMEOUT_MS)
                if (stopGeneration != startGeneration) {
                    // Stop tiba tepat sesudah socket menyala: matikan
                    // lagi sekarang juga, jangan biarkan menyala.
                    runCatching { super.stop() }
                    appendLog("SERVER START ABORTED: stop requested during start")
                    return
                }
                lastError = null
                cleanupCache()
                startPeriodicCleanup()
                // Panaskan cache scan galeri di background supaya request
                // /api/gallery pertama tidak menunggu scan penuh (fallback
                // filesystem di TV box dengan MediaStore kosong ~2-3 dtk).
                runCatching {
                    liveStatPool().submit {
                        MediaLibrary.prewarm(context)
                    }
                }
                appendLog(
                    "SERVER STARTED on port $listeningPort (Android ${Build.VERSION.RELEASE} " +
                        "API ${Build.VERSION.SDK_INT}, ${Build.MANUFACTURER} ${Build.MODEL}, " +
                        "free storage ${Formats.bytes(App.engine.freeSpaceBytes())})"
                )
                return
            } catch (e: IOException) {
                lastEx = e
                if (attempt < 3) {
                    appendLog("SERVER START RETRY $attempt/3: ${e.message}")
                    // Tidur di luar lifecycleLock agar request itemsJson tak ikut terblokir.
                    // Aman main-thread (skip) agar toggle Settings tak ANR.
                    sleepInterruptibly(SERVER_RETRY_DELAY_MS)
                }
            }
        }
        lastError = lastEx?.message
        appendLog("SERVER FAILED TO START: ${lastEx?.message}")
        throw lastEx ?: IOException("Unknown server startup failure")
    }

    private fun cleanupCache() {
        if (cacheCleanupDone) return
        cacheCleanupDone = true
        pruneThumbCache()
        runCatching {
            val now = System.currentTimeMillis()
            val tmpMaxAge = 24L * 60 * 60 * 1000
            context.cacheDir.listFiles()?.forEach { f ->
                if (f.isFile && now - f.lastModified() > tmpMaxAge &&
                    (f.name.startsWith("up_") || f.name.startsWith("fszip"))
                ) {
                    f.delete()
                }
            }
        }
    }

    /** Pangkas folder thumbs (issue #1599): 300 terbaru / umur 7 hari.
     *  Dipanggil sekali saat start (cleanupCache) DAN tiap 5 menit
     *  (periodicCleanup) — dulu hanya saat start, jadi server yang
     *  jalan berminggu-minggu menumpuk thumbnail tanpa batas. Berkas
     *  staging ".tmp" yang sedang ditulis aman: mtime-nya terbaru
     *  sehingga selalu masuk 300 yang dipertahankan; rename sesudahnya
     *  mengganti target lama apa pun yang terhapus lebih dulu. */
    private fun pruneThumbCache() {
        runCatching {
            val thumbs = File(context.cacheDir, "thumbs")
            if (!thumbs.isDirectory) return
            // Satu stat per file: sortedByDescending memanggil lastModified()
            // di tiap perbandingan (O(n log n) stat). Petakan dulu ke Pair.
            val files = thumbs.listFiles()?.mapNotNull { f ->
                if (!f.isFile) null else f to f.lastModified()
            } ?: return
            // Hapus lewat kunci per-thumbnail (issue #2463), bukan
            // delete() langsung: hapus-vs-buka terserialisasi seperti
            // jalur pembersih lain (#1649). Placeholder dikecualikan:
            // satu berkas bersama yang dibuka di bawah kunci video
            // mana pun, jadi tak ada kunci tunggal yang menserialisasi
            // hapusnya — dan ukurannya satu berkas kecil.
            val modifiedByFile = files.toMap()
            thumbPruneVictims(files, System.currentTimeMillis())
                .filter { !isThumbPlaceholderFile(it) }
                .forEach { deleteThumbCacheFileLocked(it, modifiedByFile[it] ?: 0L) }
        }
    }

    /** Periodic cleanup: bersihkan ConcurrentHashMap yang tidak dibersihkan
     *  oleh request handler saat server idle (5 menit sekali). */
    private fun startPeriodicCleanup() {
        periodicCleanupJob?.cancel()
        periodicCleanupJob = serverScope.launch {
            while (true) {
                delay(PERIODIC_CLEANUP_MS)
                runCatching { periodicCleanup() }
            }
        }
    }

    private fun periodicCleanup() {
        val now = System.currentTimeMillis()
        // snapshotLastHit: entry > 60 detik
        if (snapshotLastHit.size > 32) {
            val cutoff60 = now - 60_000L
            snapshotLastHit.entries.removeIf { it.value < cutoff60 }
        }
        // socialLastHit (issue #1578): entry > 60 detik
        if (socialLastHit.size > 32) {
            val cutoff60 = now - 60_000L
            socialLastHit.entries.removeIf { it.value < cutoff60 }
        }
        // loginAttempts: entry > 15 menit (konstanta yang sama dengan
        // pruneLoginAttempts, issue #1030)
        if (loginAttempts.size > 16) {
            // Predikat + kunci yang sama dengan pruneLoginAttempts
            // (issue #2460): tanpa pengecualian lockedUntil, cleanup
            // berkala membuang entri terkunci progresif (16 menit >
            // decay 15 menit) dan me-reset backoff-nya.
            synchronized(loginAttempts) {
                loginAttempts.entries.removeIf {
                    ServerSecurity.isLoginAttemptPrunable(
                        it.value.lockedUntil, it.value.updatedAt, now, LOGIN_ATTEMPT_DECAY_MS
                    )
                }
            }
        }
        // uploadSessionBindings: diam > 1 jam sejak AKTIVITAS TERAKHIR
        // pengirim sah (seumur completedUploads, issue #2464 + #2510)
        // agar peta ikatan tak tumbuh tanpa batas tanpa memangkas
        // upload panjang yang masih aktif.
        if (uploadSessionBindings.size > 8) {
            uploadSessionBindings.entries.removeIf {
                // Chunk yang sedang ditulis melindungi ikatannya
                // (issue #2810, penanda aktif yang sama dengan
                // perlindungan lock upload).
                ServerSecurity.isUploadSessionBindingExpired(
                    it.value.second, now, 3_600_000L,
                    uploadLocks[it.key]?.active?.get() ?: 0
                )
            }
        }
        // completedUploads: entry > 1 jam
        if (completedUploads.size > 8) {
            completedUploads.entries.removeIf { now - it.value.second > 3_600_000L }
        }
        // failedUploads: entry > 1 jam
        if (failedUploads.size > 8) {
            failedUploads.entries.removeIf { now - it.value.second > 3_600_000L }
        }
        // uploadLocks: entry diam > retensi sesi (#252)
        if (uploadLocks.size > 4) {
            uploadLocks.entries.removeIf {
                ServerSecurity.isUploadLockPrunable(
                        it.value.lastUse.get(), it.value.active.get(),
                        now, UPLOAD_IDLE_RETENTION_MS
                    )
            }
        }
        // Berkas tmp upload yatim (#218): upload yang ditinggalkan (browser
        // ditutup/jaringan mati) lock-nya sudah gugur di atas atau tak
        // pernah ada — hapus berkasnya sekarang agar tidak menahan kuota
        // buffer upload global sampai pembersihan 24 jam. Upload aktif
        // selalu memegang lock segar (lastUse disentuh tiap chunk).
        // Finalisasi yang sedang berjalan dikecualikan (#251): chunk
        // terakhir menghentikan penyegaran lock, jadi finalisasi berkas
        // besar yang lambat bisa tampak "yatim" padahal tmp-nya sedang
        // disalin — menghapusnya menggagalkan upload yang sudah lengkap.
        // Umur berkas ikut disyaratkan (issue #737): lock TIDAK terbawa
        // lintas restart instance, jadi sesudah restart semua upload yang
        // sedang berjalan tampak "tanpa lock" — tanpa syarat mtime, tick
        // pertama instance baru menghapus tmp milik upload yang kliennya
        // hanya macet beberapa menit dan progres giganya hangus. Syarat
        // diam > retensi sesi menyelaraskan umur tmp dengan umur lock
        // (#252): sesi yang masih boleh dilanjutkan tak boleh kehilangan
        // tmp-nya.
        runCatching {
            context.cacheDir.listFiles()?.forEach { f ->
                if (f.isFile && f.name.startsWith("up_") &&
                    f.name.endsWith(".tmp")
                ) {
                    val id = f.name.removePrefix("up_").removeSuffix(".tmp")
                    // Cek + hapus di dalam gerbang pembuatan lock
                    // yang sama (issue #3058): chunk 0 ID yang
                    // dipakai ulang membuat/menyegarkan lock-nya di
                    // uploadLockFor di bawah gerbang ini, jadi
                    // penulis yang lebih dulu membuat lock segar/
                    // aktif dan vonis menolak hapus, sedangkan
                    // penyapu yang lebih dulu menghapus yatim
                    // sebelum lock lahir dan chunk 0 sesudahnya
                    // membuat tmp baru. Umur mtime dinilai ulang
                    // di dalam gerbang, bukan dari potret awal tick.
                    synchronized(uploadLockGate) {
                        val freshNow = System.currentTimeMillis()
                        val lock = uploadLocks[id]
                        val lockAbsentOrPrunable = lock == null ||
                            ServerSecurity.isUploadLockPrunable(
                                lock.lastUse.get(), lock.active.get(),
                                freshNow, UPLOAD_IDLE_RETENTION_MS
                            )
                        if (ServerSecurity.isOrphanUploadTmpDeletable(
                                lockAbsentOrPrunable,
                                finalizingUploads.containsKey(id),
                                freshNow - f.lastModified(),
                                UPLOAD_IDLE_RETENTION_MS
                            )
                        ) {
                            f.delete()
                        }
                    }
                }
            }
        }
        // shareTokens: entry > 24 jam
        if (shareTokens.size > 8) {
            shareTokens.entries.removeIf {
                now > it.value.expiresAt
            }
        }
        // zipDlTokens + token terbakar: entry kedaluwarsa (TTL 120 dtk)
        if (zipDlTokens.isNotEmpty() || zipDlBurnedTokens.isNotEmpty()) {
            val nowZip = System.currentTimeMillis()
            zipDlTokens.entries.removeIf { it.value.expiresAt < nowZip }
            zipDlBurnedTokens.entries.removeIf { it.value.expiresAt < nowZip }
        }
        // mediaMetaCache: entry melewati MEDIA_META_TTL_MS (60 dtk).
        // Komentar menyebut nama konstantanya, bukan angka lepas, agar
        // tak basi lagi saat TTL berubah (issue #1063: dulu tertulis
        // '15 menit' padahal konstantanya 60 detik).
        if (mediaMetaCache.size > 8) {
            mediaMetaCache.entries.removeIf { now - it.value.first > MEDIA_META_TTL_MS }
        }
        // cachedItems TIDAK dibuang berkala di sini (issue #1380):
        // signature itemsJson sudah mencakup bytesDownloaded/speedBps/
        // etaSeconds, jadi cache membatalkan dirinya tepat saat nilai
        // dinamis berubah. Blok pembuangan 30 detik lama membaca
        // lastDynamicUpdate yang tak pernah diperbarui jalur mana pun
        // (selalu 0), sehingga syaratnya selalu benar dan cache dibuang
        // di setiap siklus cleanup — memaksa bangun ulang tanpa perubahan.
        // Folder thumbs (issue #1599): pangkas tiap tick, bukan hanya
        // saat start — server yang jalan lama menumpuk JPEG tanpa batas.
        pruneThumbCache()
    }

    /** Snapshot tautan share aktif untuk dibawa ke instance baru saat ganti
     *  port (restartHttpServer): tanpa ini link `/share` 24 jam mati tiap
     *  ganti port karena stopServer mengosongkan peta token. */
    internal fun snapshotShares(): Map<String, ShareEntry> = synchronized(shareLock) {
        pruneShares()
        shareTokens.toMap()
    }

    internal fun restoreShares(entries: Map<String, ShareEntry>) {
        if (entries.isEmpty()) return
        synchronized(shareLock) {
            pruneShares()
            val now = System.currentTimeMillis()
            entries.forEach { (token, entry) ->
                if (!ServerSecurity.isShareExpired(entry.expiresAt, now)) {
                    shareTokens.putIfAbsent(token, entry)
                }
            }
        }
    }

    /** Snapshot upload selesai (<1 jam) agar jawaban cepat "already done"
     *  tetap ada setelah ganti port. Upload yang masih berjalan sembuh
     *  sendiri: tmp di cacheDir lestari dan klien retry dari chunk 0. */
    internal fun snapshotCompletedUploads(): Map<String, Pair<String, Long>> =
        completedUploads.toMap()

    internal fun restoreCompletedUploads(entries: Map<String, Pair<String, Long>>) {
        if (entries.isEmpty()) return
        val now = System.currentTimeMillis()
        entries.forEach { (id, done) ->
            if (now - done.second <= 3_600_000L) completedUploads.putIfAbsent(id, done)
        }
    }

    /** Cabut SEMUA tautan share + token ZIP (issue #1934, keputusan pemilik):
     *  logout dan ganti PIN harus mematikan semua yang berbau sesi —
     *  tautan `/share/<token>` adalah bearer tanpa PIN 24 jam, jadi
     *  tanpa ini PIN yang diganti karena bocor tak menutup tautan yang
     *  sempat dicetak penyerang. Token ZIP ikut dicabut (jendelanya
     *  memang hanya ≤120 detik dan sekali pakai) beserta token
     *  terbakarnya, supaya tak ada sisa jalur unduh tanpa PIN.
     *  Tiap peta dikosongkan di bawah monitor yang sama dengan jalur
     *  pencetakannya (shareLock / zipDlTokens / zipDlBurnedTokens),
     *  sehingga pencetakan paralel tak bisa menyelinap di antara cek
     *  dan pengosongan. stopServer memakai helper ini juga (dulu tiga
     *  clear() tersebar di sana). */
    internal fun revokeAllShareTokens() {
        synchronized(shareLock) { shareTokens.clear() }
        synchronized(zipDlTokens) { zipDlTokens.clear() }
        synchronized(zipDlBurnedTokens) { zipDlBurnedTokens.clear() }
    }

    fun stopServer() {
        synchronized(lifecycleLock) {
            stopGeneration++
            periodicCleanupJob?.cancel()
            periodicCleanupJob = null
            if (!isAlive && statPool.isShutdown) return
            statPoolEnabled = false
            // Batal + null di kunci yang sama dengan ensureSsePump dan
            // jalur keluar pump: tanpa ini stop bisa meng-null-kan job pump
            // baru yang lahir di tengah shutdown (pump yatim / ganda).
            val pump = synchronized(ssePumpLock) { sseJob.also { sseJob = null } }
            runCatching { pump?.cancel() }
            runCatching { statPool.shutdownNow() }
        }
        appendLog("SERVER STOPPED (port $listeningPort)")
        // upload finalization coroutine yang berjalan di serverScope akan
        // selesai secara natural (beberapa ms saja) — jangan cancel scope
        // karena bisa memutus operasi tulis file tengah jalan.
        val frame = "data: {\"shutdown\":true}\n\n"
        // pushUrgent, bukan push biasa: frame ini tak boleh kalah
        // oleh antrean penuh klien lambat (#327).
        sseClients.forEach { it.pushUrgent(frame) }
        sseClients.forEach { it.closeStream() }
        sseClients.clear()
        revokeAllShareTokens()
        // Server bisa dimatikan lalu dinyalakan ulang (ganti port / stop-start
        // di Settings) — pool statistik ikut dihentikan; liveStatPool()
        // membuat pool baru otomatis saat dibutuhkan lagi.
        super.stop()
        // Tunggu di luar lifecycleLock supaya request tak terblokir monitor.
        // Tunggu sebentar supaya NanoHTTPD internal pool benar-benar terminated
        // sebelum client request berikutnya datang (cegah RejectedExecutionException).
        // Aman main-thread (skip) agar toggle Settings tak ANR.
        sleepInterruptibly(SERVER_STOP_GRACE_MS)
    }

    private fun pinEnabled(): Boolean =
        !StoragePrefs.getServerPin(context).isNullOrEmpty()

    /** PIN tersimpan sebagai hash PBKDF2 (lihat StoragePrefs/PinHash);
     *  cookie sesi berisi token acak yang dibandingkan timing-konstan. */
    private fun storedPinHash(): String? = StoragePrefs.storedPinHash(context)

    /** Cache secret cookie sesi agar prefs tidak dibaca pada tiap request. */
    private val sessionSecretLock = Any()
    @Volatile private var cachedSessionSecret: Pair<String, ByteArray>? = null

    private fun pinOk(session: IHTTPSession): Boolean {
        if (storedPinHash() == null) return true
        val expected = StoragePrefs.serverSessionSecret(context)
        val cached = cachedSessionSecret
        val expectedBytes = if (cached != null && cached.first == expected) {
            cached.second
        } else {
            expected.toByteArray(Charsets.UTF_8).also {
                synchronized(sessionSecretLock) {
                    cachedSessionSecret = expected to it
                }
            }
        }
        // Parse per nama cookie (bukan indexOf mentah) agar tidak cocok
        // di dalam nama/nilai cookie lain.
        val pin = ServerSecurity.sessionCookieValue(session.headers["cookie"], "dm_pin")
            ?: return false
        return MessageDigest.isEqual(pin.toByteArray(Charsets.UTF_8), expectedBytes)
    }

    // getOrPut Kotlin tidak atomik di ConcurrentHashMap sehingga brute-force
    // paralel bisa membuat dua instans dan merusak hitungan throttle; kunci
    // eksplisit di bawah lock (aman minSdk 23, tanpa API 24+).
    /** Entri throttle [ip], dibuat bila belum ada; null bila peta
     *  sudah di plafon keras dan alamat ini belum tercatat
     *  (issue #2804) — pemanggil menolak percobaan itu tanpa
     *  membuat entri baru. Cek plafon + buat di bawah kunci yang
     *  sama agar banjir paralel tak sama-sama lolos plafon. */
    private fun loginAttempt(ip: String): LoginAttempt? {
        val key = ip.ifEmpty { "unknown" }
        loginAttempts[key]?.let { return it }
        synchronized(loginAttempts) {
            loginAttempts[key]?.let { return it }
            if (!ServerSecurity.canCreateLoginAttempt(
                    existing = false,
                    size = loginAttempts.size,
                    hardCap = MAX_LOGIN_ATTEMPT_ENTRIES_HARD
                )
            ) {
                return null
            }
            return loginAttempts.getOrPut(key) { LoginAttempt() }
        }
    }

    private fun pruneLoginAttempts(now: Long) {
        // Satu lock dengan loginAttempt: minBy+remove di luar lock bisa
        // membuang entry yang baru dibuat thread login paralel (throttle lolos).
        synchronized(loginAttempts) {
            if (loginAttempts.isEmpty()) return
            loginAttempts.entries.removeIf {
                ServerSecurity.isLoginAttemptPrunable(
                    it.value.lockedUntil, it.value.updatedAt, now, LOGIN_ATTEMPT_DECAY_MS
                )
            }
            while (loginAttempts.size > MAX_LOGIN_ATTEMPT_ENTRIES) {
                // Entri yang sedang terkunci TIDAK boleh terbuang (#219):
                // membuangnya menghapus masa kunci + penghitung gagal, jadi
                // banjir entri dari alamat lain bisa mengencerkan throttle
                // PIN. Request terkunci ditolak sebelum updatedAt diperbarui,
                // jadi entri terkunci justru paling tua dan pertama terbuang
                // bila tak dikecualikan. Bila semua entri terkunci, peta
                // dibiarkan melebihi batas sementara daripada melepas kunci.
                // Hanya entri polos yang boleh dieviksi (issue
                // #2741): entri ber-gagal, ber-reservasi berjalan,
                // atau ber-riwayat kunci ikut terlindung seperti
                // entri terkunci — membuangnya me-reset throttle.
                val oldest = loginAttempts.entries
                    .filter {
                        ServerSecurity.isLoginAttemptEvictable(
                            it.value.lockedUntil, it.value.failures,
                            it.value.inFlight, it.value.lockCount, now
                        )
                    }
                    .minByOrNull { it.value.updatedAt } ?: break
                loginAttempts.remove(oldest.key)
            }
        }
    }

    private fun login(session: IHTTPSession): Response {
        val ip = session.remoteIpAddress.ifEmpty { "unknown" }
        var now = System.currentTimeMillis()
        pruneLoginAttempts(now)
        // Entri throttle TIDAK dibuat di sini (issue #2741): request
        // tanpa nonce sah sebelumnya ikut melahirkan entri, jadi
        // banjir alamat lain bisa menggeser entri ber-gagal korban
        // keluar plafon. Cek kunci cukup mengintip entri yang ada;
        // entri baru lahir sesudah nonce sah di bawah.
        val existing = loginAttempts[ip]
        if (existing != null && ServerSecurity.isPinLocked(now, existing.lockedUntil)) {
            val waitSec = ((existing.lockedUntil - now) / 1000) + 1
            // Body POST tak dibaca saat terkunci: tutup koneksi agar tak desync.
            return loginPage(
                "Too many attempts. Try again in $waitSec seconds.", loginNonceFor(ip)
            ).closeConnection()
        }
        val params = readForm(session, allowMultipart = false)
        // Jam disegarkan sesudah body terbaca (issue #2743): nonce,
        // reservasi, dan hitung masa kunci dinilai dengan waktu
        // sekarang, bukan waktu mulai yang bisa basi selama body
        // lambat terkirim.
        now = System.currentTimeMillis()
        // Kredensial tak boleh datang dari query string (issue #1743):
        // readForm menggabungkan parameter query ke peta form
        // (terdokumentasi untuk endpoint lain), jadi sebelum ini
        // POST /api/login?pin=...&nonce=... tanpa body adalah login
        // sah — PIN/nonce bisa bocor lewat URL (riwayat browser, log
        // proksi). Form resmi mengirim keduanya lewat body POST, jadi
        // kemunculan kunci itu di query ditolak seperti nonce tak sah
        // (tidak dihitung sebagai kegagalan PIN). Body sudah dikonsumsi
        // readForm di atas, jadi penolakan ini tak men-desync koneksi.
        val queryKeys = queryStringKeys(session.queryParameterString)
        if ("pin" in queryKeys || "nonce" in queryKeys) {
            appendLog("LOGIN REJECTED: credentials in query string (from $ip)")
            return loginPage("Session expired, try again.", loginNonceFor(ip))
        }
        // Nonce CSRF (issue #1219): tanpa nonce sah request ditolak
        // SEBELUM verifikasi PIN, jadi auto-submit lintas-origin dari
        // halaman jahat tak bisa menggerus throttle dan mengunci IP
        // pemilik sendiri. Penolakan nonce tidak dihitung sebagai
        // kegagalan PIN.
        if (!ServerSecurity.isLoginNonceValid(
                params["nonce"], ip, now, StoragePrefs.serverSessionSecret(context)
            )
        ) {
            appendLog("LOGIN REJECTED: missing/invalid nonce (from $ip)")
            return loginPage("Session expired, try again.", loginNonceFor(ip))
        }
        val pin = params["pin"].orEmpty()
        val attempt = loginAttempt(ip) ?: run {
            // Plafon keras peta throttle (issue #2804): alamat baru
            // ditolak sampai decay membebaskan ruang, bukan membuat
            // entri ke-2049 yang terlindung eviksi. Body sudah
            // dibaca, jadi penolakan ini tak men-desync koneksi.
            appendLog("LOGIN REJECTED: throttle table full (from $ip)")
            return loginPage(
                "Too many attempts. Try again in a few minutes.", loginNonceFor(ip)
            )
        }
        // Reservasi slot verifikasi atomik (issue #2677): cek kunci
        // di awal fungsi tak cukup karena batch paralel dari satu IP
        // semuanya melewatinya sebelum kegagalan kelima tercatat.
        // Slot dihitung bersama kegagalan tercatat, jadi satu siklus
        // paling banyak memverifikasi MAX_LOGIN_ATTEMPTS tebakan.
        // Reservasi sesudah nonce sah: penolakan nonce/query di atas
        // tak menggerus throttle pemilik. Body sudah dibaca, jadi
        // penolakan ini tak men-desync koneksi.
        val reserved = synchronized(attempt) {
            if (ServerSecurity.canReserveLoginAttempt(
                    now, attempt.lockedUntil, attempt.failures,
                    attempt.inFlight, MAX_LOGIN_ATTEMPTS
                )
            ) {
                attempt.inFlight += 1
                attempt.updatedAt = now
                true
            } else {
                false
            }
        }
        if (!reserved) {
            appendLog("LOGIN REJECTED: too many parallel attempts (from $ip)")
            return loginPage(
                "Too many attempts. Try again in a few seconds.", loginNonceFor(ip)
            )
        }
        // Slot wajib dilepas tepat sekali: di blok hasil sukses/gagal
        // di bawah, atau di finally bila verifikasi melempar.
        var settled = false
        try {
            val stored = storedPinHash()
            return if (stored != null && StoragePrefs.pinMatches(context, pin)) {
                val sessionSecret = StoragePrefs.serverSessionSecret(context)
                synchronized(attempt) {
                    attempt.inFlight -= 1
                    settled = true
                    attempt.failures = 0
                    attempt.lockedUntil = 0L
                    attempt.updatedAt = now
                    attempt.lockCount = 0
                }
                appendLog("LOGIN OK ($ip)")
                val r = newFixedLengthResponse(
                    Response.Status.REDIRECT,
                    "text/html",
                    "<html><body>OK</body></html>"
                )
                r.addHeader(
                    "Set-Cookie",
                    "dm_pin=$sessionSecret; Max-Age=604800; Path=/; HttpOnly; SameSite=Strict"
                )
                r.addHeader("Location", "/")
                r
            } else {
                val failures = synchronized(attempt) {
                    attempt.inFlight -= 1
                    settled = true
                    attempt.failures += 1
                    attempt.updatedAt = now
                    val lockUntil = ServerSecurity.pinLockUntilAfter(
                        attempt.failures, MAX_LOGIN_ATTEMPTS, LOGIN_LOCK_MS, now,
                        attempt.lockCount
                    )
                    if (lockUntil > 0) {
                        attempt.lockedUntil = lockUntil
                        attempt.failures = 0
                        // Backoff progresif (issue #1577): penguncian
                        // berikutnya lebih lama; direset saat login berhasil.
                        attempt.lockCount += 1
                    }
                    attempt.failures
                }
                if (attempt.lockedUntil > now) {
                    appendLog("LOGIN LOCKED ${attempt.lockedUntil - now} ms (too many attempts, from $ip)")
                } else {
                    appendLog("LOGIN FAILED: wrong PIN (attempt $failures, from $ip)")
                }
                loginPage("Wrong PIN, try again.", loginNonceFor(ip))
            }
        } finally {
            if (!settled) {
                synchronized(attempt) {
                    if (attempt.inFlight > 0) attempt.inFlight -= 1
                }
            }
        }
    }

    private fun logout(): Response {
        // Rotasi secret bersama di SEMUA mode, termasuk read-only
        // (keputusan pemilik issue #1860): logout yang tidak mencabut
        // sesi bukan logout — cookie lama yang sempat disalin tetap
        // berlaku untuk baca bila secret tidak dirotasi. Pengecualian
        // eksplisit atas penahanan mutasi global #694: rotasi saat
        // logout diizinkan pemilik, dan logout sendiri sudah lolos
        // penegakan read-only #694. Sesi pemanggil ini tetap diakhiri
        // lewat penghapusan cookie di bawah — kunci idle otomatis
        // klien bergantung padanya; tanpa ini, arahan ke / sesudah
        // "logout" yang ditolak langsung menyajikan halaman penuh
        // lagi dan kunci idle menjadi no-op.
        val readOnly = StoragePrefs.isServerReadOnly(context)
        appendLog(if (readOnly) "LOGOUT (read-only)" else "LOGOUT")
        // Kedua secret dirotasi dalam SATU commit (issue #1920):
        // secret sesi bersama (#1860) + secret stream parsial (#1889,
        // token stream parsial TTL 10 menit dan token verifikasi upload
        // 24 jam). Dulu dua pemanggilan rotasi terpisah — proses yang
        // mati di antaranya meninggalkan pasangan setengah-jadi. Pola
        // yang sama dengan setServerPin (issue #1677).
        // Gagal tulis (issue #2017): rotasi tak mendarat di disk,
        // jadi secret lama masih berlaku — JANGAN diam: catat di log
        // server supaya kegagalan logout ini terlihat, bukan tampak
        // berhasil. Cookie pemanggil tetap dihapus di bawah, dan
        // tautan share tetap dicabut; yang tak bisa dipastikan tanpa
        // storage yang bisa ditulis hanyalah matinya sesi lama.
        if (!StoragePrefs.rotateAllSessionSecrets(context)) {
            appendLog("LOGOUT FAILED: session secret rotation was not saved (storage full?) — old session still valid")
        }
        // Cabut semua tautan share + token ZIP (issue #1934): tautan
        // /share adalah bearer tanpa PIN — logout yang tak mencabutnya
        // membiarkan tautan cetakan sesi lama mengunduh sampai TTL 24 jam.
        // Lewat App agar berjalan di bawah kunci siklus hidup server yang
        // sama (#260): restart ganti-port yang sedang mengambil snapshot
        // lalu me-restore ke instance baru bisa menghidupkan kembali
        // token yang baru dicabut bila pencabutan lolos di antaranya.
        App.revokeAllShareTokens()
        synchronized(sessionSecretLock) { cachedSessionSecret = null }
        // Stream SSE yang sudah terbuka ikut ditutup segera (dulu hanya
        // jalur read-only, issue #1742): rotasi di atas juga mencabutnya
        // lewat pump #731 dalam satu tick, tetapi penutupan langsung
        // menutup jendela satu tick itu — tab yang ditinggalkan tak
        // sempat menerima snapshot lagi sesudah logout.
        val open = sseClients.toList()
        if (open.isNotEmpty()) {
            open.forEach { it.closeStream() }
            sseClients.removeAll(open)
        }
        val r = newFixedLengthResponse(
            Response.Status.REDIRECT,
            "text/html",
            "<html><body>OK</body></html>"
        )
        r.addHeader("Set-Cookie", "dm_pin=; Max-Age=0; Path=/; HttpOnly; SameSite=Strict")
        r.addHeader("Location", "/")
        return r
    }

    /** Cetak nonce CSRF untuk halaman login dari [ip] peminta
     *  (issue #1219). */
    private fun loginNonceFor(ip: String): String =
        ServerSecurity.createLoginNonce(
            ip,
            System.currentTimeMillis() + LOGIN_NONCE_TTL_MS,
            StoragePrefs.serverSessionSecret(context)
        )

    private fun loginPage(error: String, nonce: String): Response {
        // Escape di titik tenggelam (issue #1031): semua pemanggil hari
        // ini mengisi konstanta/angka server sehingga belum ada XSS
        // aktif, tetapi interpolasi mentah berarti satu pemanggil masa
        // depan yang meneruskan teks request langsung jadi XSS
        // terefleksi di halaman pra-auth. Escape di sini menutup
        // kelasnya untuk semua pemanggil.
        // Input PIN SENGAJA tanpa maxlength (issue #1181): PIN native
        // hanya punya panjang minimum 4 tanpa batas atas, jadi cap 10
        // yang dulu ada di form membuat PIN 11+ karakter mustahil
        // diketik utuh dan login web selalu gagal sampai IP terkunci.
        val safeError = error
            .replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
            .replace("\"", "&quot;")
        val html = """<!DOCTYPE html>
<html lang="en">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<title>PIN Required</title>
<style>
  * { box-sizing: border-box; }
  html, body { height: 100%; }
  body {
    font-family: system-ui, -apple-system, "Segoe UI", Roboto, sans-serif;
    margin: 0;
    min-height: 100vh;
    display: flex;
    align-items: center;
    justify-content: center;
    padding: 24px;
    background: linear-gradient(135deg, #0D47A1 0%, #1565C0 45%, #1976D2 100%);
    color: #1c1c1c;
  }
  body::before {
    content: "";
    position: fixed;
    inset: 0;
    background:
      radial-gradient(600px 300px at 15% 8%, rgba(255,255,255,.16), transparent 60%),
      radial-gradient(520px 280px at 85% 92%, rgba(255,255,255,.10), transparent 60%);
    pointer-events: none;
  }
  .card {
    position: relative;
    width: 100%;
    max-width: 384px;
    background: #fff;
    border-radius: 22px;
    padding: 36px 32px 28px;
    box-shadow: 0 24px 60px rgba(0, 18, 55, .38);
    animation: rise .5s cubic-bezier(.2, .8, .3, 1);
  }
  @keyframes rise {
    from { opacity: 0; transform: translateY(18px) scale(.98); }
    to   { opacity: 1; transform: translateY(0) scale(1); }
  }
  .icon {
    width: 64px;
    height: 64px;
    margin: 0 auto 16px;
    display: flex;
    align-items: center;
    justify-content: center;
    border-radius: 18px;
    color: #fff;
    background: linear-gradient(135deg, #0D47A1, #1976D2);
    box-shadow: 0 10px 22px rgba(13, 71, 161, .35);
  }
  .icon svg { width: 32px; height: 32px; }
  h1 { font-size: 22px; margin: 0 0 4px; text-align: center; color: #0d2040; }
  .sub { margin: 0 0 24px; font-size: 14px; color: #6b7a90; text-align: center; }
  label {
    display: block;
    font-size: 13px;
    font-weight: 600;
    color: #33415c;
    margin-bottom: 6px;
  }
  .field { margin-bottom: 18px; }
  .field input {
    width: 100%;
    font-size: 20px;
    letter-spacing: 12px;
    text-align: center;
    padding: 14px;
    border: 2px solid #dbe2ee;
    border-radius: 14px;
    outline: none;
    background: #f7f9fc;
    color: #0d2040;
    font-variant-numeric: tabular-nums;
    transition: border-color .15s, box-shadow .15s, background .15s;
  }
  .field input:focus {
    border-color: #1565C0;
    background: #fff;
    box-shadow: 0 0 0 4px rgba(21, 101, 192, .15);
  }
  button {
    width: 100%;
    font-size: 16px;
    font-weight: 700;
    padding: 14px;
    border: none;
    border-radius: 14px;
    color: #fff;
    background: linear-gradient(135deg, #0D47A1, #1976D2);
    cursor: pointer;
    box-shadow: 0 10px 20px rgba(13, 71, 161, .30);
    transition: transform .12s, box-shadow .12s, filter .12s;
  }
  button:hover { filter: brightness(1.08); transform: translateY(-1px); }
  button:active { transform: translateY(1px); box-shadow: 0 4px 10px rgba(13, 71, 161, .25); }
  .err {
    display: none;
    margin: 16px 0 0;
    padding: 10px 12px;
    border-radius: 12px;
    background: #fdecea;
    color: #b00020;
    font-size: 13px;
    text-align: center;
  }
  .err.show { display: block; animation: shake .35s; }
  @keyframes shake {
    0%, 100% { transform: translateX(0); }
    20% { transform: translateX(-6px); }
    40% { transform: translateX(6px); }
    60% { transform: translateX(-4px); }
    80% { transform: translateX(4px); }
  }
  .foot { margin-top: 20px; font-size: 12px; color: #9aa7bb; text-align: center; }
  @media (max-width: 420px) {
    .card { padding: 28px 22px 24px; }
    body { padding: 16px; }
  }
</style>
</head>
<body>
<div class="card">
  <div class="icon">
    <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><path d="M21 15v4a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2v-4"/><polyline points="7 10 12 15 17 10"/><line x1="12" y1="15" x2="12" y2="3"/></svg>
  </div>
  <h1>Tasirin Download Manager</h1>
  <p class="sub">Remote server locked &middot; enter the PIN to continue</p>
  <form method="POST" action="/api/login" autocomplete="off">
    <input type="hidden" name="nonce" value="$nonce">
    <label for="pin">PIN</label>
    <div class="field">
      <input type="password" id="pin" name="pin" placeholder="&#9679;&#9679;&#9679;&#9679;" inputmode="numeric" autofocus>
    </div>
    <button type="submit">Log in &rarr;</button>
  </form>
  <div class="err ${if (error.isEmpty()) "" else "show"}">&#9888;&#65039; $safeError</div>
  <div class="foot">Tasirin Download Manager &middot; your local network access</div>
</div>
</body>
</html>"""
        return newFixedLengthResponse(
            Response.Status.OK, "text/html; charset=utf-8", html
        )
    }

    // Koneksi ditutup: 401 bisa menjawab POST tanpa membaca body-nya,
    // dan sisa body meracuni request berikutnya di koneksi yang sama.
    private fun unauthorized(): Response = newFixedLengthResponse(
        Response.Status.UNAUTHORIZED,
        "application/json; charset=utf-8",
        JSONObject().put("ok", false).put("error", "PIN required").toString()
    ).closeConnection()

    // Catatan ukuran: nanohttpd 2.3.1 otomatis gzip untuk mime text/* dan
    // application/json (useGzipWhenAccepted) selama client kirim Accept-Encoding: gzip —
    // jadi halaman remote, JSON API, dan login page sudah terkompresi tanpa kode manual.
    // SSE (chunked) sengaja tidak di-gzip agar streaming tetap realtime.
    private fun htmlPage(): Response {
        val html = cachedHtml ?: runCatching {
            context.assets.open("remote.html").bufferedReader().use { it.readText() } // audit-ignore: unbounded_read_text (aset bundel 241KB di bawah MAX_FILE_BYTES)
        }.getOrDefault("<h1>Remote page unavailable</h1>").also { cachedHtml = it }
        return newFixedLengthResponse(
            Response.Status.OK,
            "text/html; charset=utf-8",
            html
        ).also { it.addHeader("Cache-Control", "no-store, must-revalidate") }
    }

    private fun downloadsJson(): Response {
        return jsonResponse(downloadsPayload())
    }

    /** Gabungan daftar download + status: satu request untuk polling pengaman. */
    private fun snapshotJson(): Response {
        val payload = buildSnapshot()
        return jsonResponse(payload)
    }

    private fun downloadsPayload(): JSONObject {
        return JSONObject().put("items", itemsJson())
    }

    /** Signature ringkas daftar item: tanpa alokasi JSON, dipakai SSE untuk
     *  memutuskan apakah payload perlu di-build ulang (hemat GC di tick 2x/detik). */
    // Satu holder Pair volatil (bukan dua field): dua tulis volatil terpisah
    // bisa terjalin antar thread (A tulis items, B tulis items+hash, A tulis
    // hash basi) sehingga pasangan sobek — request berikutnya memakai hash
    // milik daftar lain dan snapshot/SSE basi sampai instance daftar berganti.
    @Volatile private var lastSig: Pair<List<DownloadItem>, Long>? = null

    private fun itemsSignature(items: List<DownloadItem>): Long {
        // Baca cache tanpa menahan lock selama hash loop (request 1-2x/detik).
        lastSig?.let { (cached, h) -> if (cached === items) return h }
        // Akumulator 64-bit: ruang Int 32-bit tabrakan jauh lebih mudah pada
        // daftar besar sehingga request bisa memakai JSON basi satu siklus poll.
        var h = items.size.toLong()
        items.forEach { item ->
            h = h * 31 + item.id.hashCode().toLong() * 7 + item.state.hashCode().toLong() * 13 +
                // fileName/url/totalBytes/speedLimit ikut signature: rename, ganti URL
                // (mis. hasil resolveFinalName dari Content-Disposition), atau ubah
                // batas kecepatan wajib memicu rebuild cache JSON remote.
                item.fileName.hashCode().toLong() * 17 + item.url.hashCode().toLong() * 23 +
                item.totalBytes.hashCode().toLong() * 21 +
                item.bytesDownloaded.hashCode().toLong() * 19 + item.speedBps.hashCode().toLong() * 29 +
                item.etaSeconds.hashCode().toLong() * 31 + item.finishedAt.hashCode().toLong() * 41 +
                item.priority.hashCode().toLong() * 43 + item.retryCount.hashCode().toLong() * 53 +
                item.speedLimitKbps.hashCode().toLong() * 67 +
                (if (item.checksumVerified) 1 else 0) * 59 +
                item.progressPercentOverride.hashCode().toLong() * 61 +
                // Terbit jatuh ke lokasi lain (issue #2125): flag ini
                // ikut tanda tangan supaya cache JSON remote dibangun
                // ulang saat flag berubah, seperti checksumVerified.
                (if (item.publishedToFallback) 1 else 0) * 71 +
                (item.error?.hashCode() ?: 0).toLong() * 47
        }
        // Tulis tunggal objek immutable: publikasi atomik, tak pernah sobek.
        lastSig = items to h
        return h
    }

    private fun itemsJson(): JSONArray {
        val items = App.engine.items.value
        val sig = itemsSignature(items)
        // Kunci hanya untuk membaca/menyimpan cache (issue #1378):
        // pembangunan JSONArray di bawah berjalan DI LUAR kunci — menahan
        // kunci selama seluruh bangun menyeret semua thread server lain
        // yang butuh cache (poll snapshot 1-2x/detik) di belakang satu
        // bangun penuh. Objek cache lama tak pernah dimutasi in-place,
        // jadi membacanya di luar kunci aman.
        val oldCache = synchronized(itemsCacheLock) { cachedItems }
        if (oldCache != null && oldCache.first == sig) return oldCache.second
        // Satu jalur bangun untuk semua item (issue #1379): dua blok put()
        // lama (reuse-cache vs dari-nol) menulis himpunan field yang sama
        // persis — satu-satunya beda adalah addedAt yang di jalur reuse
        // dibaca kembali dari objek cache. addedAt kini selalu langsung
        // dari item (nilainya tak berubah seumur item), jadi blok ganda
        // dan pembacaan cache per indeks tak diperlukan lagi.
        val arr = JSONArray()
        for (item in items) {
            val o = JSONObject()
            o.put("id", item.id)
            o.put("fileName", item.fileName)
            o.put("url", item.url)
            o.put("addedAt", item.addedAt)
            o.put("state", item.state.name)
            o.put("bytesDownloaded", item.bytesDownloaded)
            o.put("totalBytes", item.totalBytes)
            o.put("progress", item.progressPercent)
            o.put("speedBps", item.speedBps)
            o.put("etaSeconds", item.etaSeconds)
            o.put("speedLimitKbps", item.speedLimitKbps)
            o.put("finishedAt", item.finishedAt)
            o.put("priority", item.priority)
            o.put("retryCount", item.retryCount)
            o.put("checksumVerified", item.checksumVerified)
            o.put("progressPercentOverride", item.progressPercentOverride)
            // Terbit jatuh ke lokasi lain (issue #2125): flag ini ada
            // di DownloadItem + codec + notifikasi (#1643) tetapi tak
            // pernah sampai ke JSON remote — daftar web tak bisa
            // menampilkannya, jadi fallback tetap diam-diam di UI
            // utama pemakaian harian. Hanya ditulis bila true,
            // mengikuti pola conditional `error` di bawah.
            if (item.publishedToFallback) o.put("publishedToFallback", true)
            if (item.error != null) {
                o.put("error", item.error)
            }
            arr.put(o)
        }
        // Simpan hanya bila cache belum bergerak ke signature lain selama
        // bangun (issue #1378): menimpa hasil thread lain yang lebih segar
        // dengan snapshot ini membuat cache mundur. Hasil bangun tetap
        // dikembalikan — isinya konsisten dengan signature snapshot ini.
        synchronized(itemsCacheLock) {
            val currentSig = cachedItems?.first
            if (currentSig == null || currentSig == oldCache?.first) {
                cachedItems = sig to arr
            }
        }
        return arr
    }

    private fun addDownload(session: IHTTPSession): Response {
        // Read-only ditegakkan di SEMUA endpoint mutasi (issue #694) —
        // sebelumnya hanya upload dan fs_action yang mengecek, jadi
        // tambah/aksi unduhan, share, dan logout lolos. Nama setelannya
        // "Read-only server": tak ada perubahan state apa pun.
        if (StoragePrefs.isServerReadOnly(context)) return readOnlyDenied().closeConnection()
        val params = readForm(session, allowMultipart = false)
        val url = params["url"]?.trim().orEmpty()
        if (url.isEmpty()) {
            return jsonResponse(JSONObject().put("ok", false).put("error", "empty url"))
        }
        // Engine hanya mendukung http(s); skema lain (file/ftp/…) ditolak
        // di sini agar klien dapat pesan jelas, bukan item FAILED misterius.
        if (!url.startsWith("http://", ignoreCase = true) &&
            !url.startsWith("https://", ignoreCase = true)
        ) {
            return jsonResponse(JSONObject().put("ok", false).put("error", "only http(s) URLs supported"))
        }
        // SSRF loopback (issue #1576): gerbang isBlockedRedirectHost
        // selama ini hanya dipanggil untuk target *redirect*; URL awal
        // tak pernah melewatinya, jadi /api/add bisa menyuruh HP
        // mengunduh dari layanan HTTP-nya sendiri (127.0.0.1, [::1],
        // 0, 2130706433, 169.254.169.254) lalu berkasnya dibaca lewat
        // File Manager — termasuk POST ber-header arbitrer ke layanan
        // internal itu. Terapkan gerbang yang sama di sini; LAN privat
        // (NAS 192.168.x/10.x) tetap lolos seperti redirect.
        if (isBlockedRedirectHost(urlHostOf(url))) {
            return jsonResponse(
                JSONObject().put("ok", false).put("error", "loopback or metadata host not allowed")
            )
        }
        val speed = params["speedLimitKbps"]?.toIntOrNull()?.coerceIn(0, 100_000) ?: 0
        val priority = params["priority"]?.toIntOrNull()?.coerceIn(-1, 1) ?: 0
        val checksum = params["checksum"]?.trim().orEmpty()
        val storage = params["storage"]?.trim().orEmpty()
        val folderPath = params["path"]?.trim().orEmpty()
        val method = params["method"]?.trim()?.uppercase(Locale.ROOT).orEmpty()
            .let { if (it == "POST") "POST" else "GET" }
        val postBody = params["postBody"]?.trim().orEmpty()
        val headers = params["headers"]?.trim().orEmpty()
        val preferredHeight = params["preferredHeight"]?.toIntOrNull()?.coerceIn(0, 4320) ?: 0
        if (!isRemoteDestinationAllowed(folderPath)) {
            return jsonResponse(
                JSONObject().put("ok", false).put("error", "Destination folder not allowed")
            ).closeConnection()
        }
        // Dedup + cap antrean ditegakkan engine (issue #1960): penolakan
        // dikembalikan sebagai error beralasan, bukan ok:true palsu —
        // sebelumnya hasil addDownload diabaikan sehingga klien mengira
        // URL ganda/antrean penuh berhasil ditambah.
        val added = App.engine.addDownloadDetailed(
            url = url,
            fileName = params["name"],
            headers = headers,
            method = method,
            postBody = postBody,
            speedLimitKbps = speed,
            priority = priority,
            checksum = checksum,
            destination = storage,
            folderPath = folderPath,
            preferredHeight = preferredHeight,
            // Ditambahkan dari remote (issue #1660): tak ikut auto-open.
            addedViaRemote = true
        )
        return when (added) {
            is AddDownloadResult.Added -> jsonResponse(JSONObject().put("ok", true))
            is AddDownloadResult.Rejected -> jsonResponse(
                JSONObject().put("ok", false).put(
                    "error",
                    when (added.reason) {
                        AddRejection.DUPLICATE -> "duplicate url already in queue"
                        AddRejection.QUEUE_FULL ->
                            "queue is full (max ${MAX_ACTIVE_QUEUE_ITEMS} downloads)"
                        AddRejection.BLOCKED_HOST -> "loopback or metadata host not allowed"
                        AddRejection.INVALID_URL -> "only http(s) URLs supported"
                        AddRejection.VALUE_TOO_LONG -> "value too long (max url ${DownloadItemCodec.MAX_ADD_URL_CHARS}, " +
                            "headers ${DownloadItemCodec.MAX_ADD_HEADERS_CHARS}, " +
                            "post body ${DownloadItemCodec.MAX_ADD_POST_BODY_CHARS} chars)"
                        AddRejection.INVALID_CHECKSUM ->
                            "invalid checksum format (expected MD5 32, SHA-1 40 or SHA-256 64 hex)"
                        AddRejection.QUEUE_LOADING ->
                            "queue still loading, retry shortly"
                    }
                )
            )
        }
    }


    /** Endpoint untuk opsi kualitas media sosial */
    private fun socialOptions(session: IHTTPSession): Response {
        val url = session.param("url")?.trim().orEmpty()
        if (url.isEmpty()) {
            return jsonResponse(JSONObject().put("ok", false).put("error", "empty url"))
        }
        // Berbasis host (issue #828, kembaran #818 di sisi web):
        // substring atas URL utuh salah mengklasifikasikan tautan
        // sosmed lain yang path/query-nya memuat youtube.com/.
        val isYouTube = SocialMediaExtractor.isYouTubeUrl(url)
        if (isYouTube) {
            // YouTube: daftar resolusi tetap (sesuai native app)
            val arr = JSONArray()
            val heights = intArrayOf(1080, 720, 480, 360, 240)
            for (h in heights) {
                arr.put(JSONObject()
                    .put("label", "${h}p")
                    .put("preferredHeight", h)
                )
            }
            return jsonResponse(
                JSONObject().put("ok", true).put("platform", "youtube").put("options", arr)
            )
        }
        // Hanya proses URL media sosial yang dikenal; tolak URL acak (SSRF guard)
        if (!SocialMediaExtractor.isSocialMediaUrl(url)) {
            return jsonResponse(
                JSONObject().put("ok", true).put("platform", "none").put("options", JSONArray())
            )
        }
        // Platform lain: ekstrak opsi dari social media extractor (blokir worker NanoHTTPD, bukan main thread).
        // Throttle per-IP (issue #1578): probe menahan 1 worker HTTP
        // sampai 20 detik; tanpa throttle ~32 request paralel (atau
        // ~2/detik berkelanjutan) menghabiskan seluruh pool 32 worker
        // dan semua endpoint macet. Satu IP kini hanya boleh memulai
        // satu probe per 5 detik — penyerang satu IP menahan maks ~4
        // worker — dan request yang ditolak dijawab instan tanpa
        // menyentuh probe. Cabang murah di atas (YouTube statis /
        // platform none) tidak ikut di-throttle.
        val socialIp = session.remoteIpAddress.ifEmpty { "unknown" }
        val socialNow = System.currentTimeMillis()
        val socialThrottled = synchronized(socialLastHit) {
            val last = socialLastHit.getOrDefault(socialIp, 0L)
            if (ServerSecurity.isSocialProbeThrottled(last, socialNow, SOCIAL_OPTIONS_RATE_MS)) true
            else {
                socialLastHit[socialIp] = socialNow
                false
            }
        }
        if (socialThrottled) {
            return jsonResponse(
                JSONObject().put("ok", false)
                    .put("error", "Too many requests, try again in a few seconds")
            )
        }
        val results = probeSocialOptionsBlocking(url)
        val photos = JSONArray()
        val videos = JSONArray()
        for (r in results) {
            val isVideo = r.mimeType.startsWith("video")
            val label = r.quality.takeIf { it.isNotBlank() }
                ?: r.mimeType.takeIf { it.isNotBlank() }
                ?: if (isVideo) "Video" else "Photo"
            val obj = JSONObject()
                .put("label", label)
                .put("url", r.directUrl)
                .put("fileName", r.fileName ?: "")
                .put("quality", r.quality)
                .put("mimeType", r.mimeType)
                .put("cookies", r.cookies)
            if (isVideo) videos.put(obj) else photos.put(obj)
        }
        return jsonResponse(
            JSONObject().put("ok", true)
                .put("platform", if (results.isNotEmpty()) "social" else "none")
                .put("photos", photos)
                .put("videos", videos)
        )
    }


    /** Probe opsi sosmed dari thread worker HTTP (runBlocking terisolasi di satu tempat). */
    private fun probeSocialOptionsBlocking(url: String): List<SocialMediaExtractor.Result> {
        return try {
            val future = probePool.liveExecutor().submit<List<SocialMediaExtractor.Result>> {
                kotlinx.coroutines.runBlocking {
                    SocialMediaExtractor.extractAll(url)
                }
            }
            try {
                future.get(20, java.util.concurrent.TimeUnit.SECONDS)
            } catch (_: java.util.concurrent.TimeoutException) {
                future.cancel(true)
                emptyList()
            }
        } catch (_: Exception) { emptyList() }
    }

    /** Probe durasi galeri dengan batas waktu (issue #783): probe MMR
     *  sinkron di thread HTTP bisa menggantung tanpa batas pada berkas
     *  rusak/storage lambat. Pola probeSocialOptionsBlocking: jalankan di
     *  pool probe bersama (ProbePool, penyembuhan-diri issue #2071) dan
     *  tunggu hanya sisa anggaran request.
     *  Hasil bertiga makna (issue #809): nilai > 0 = durasi; 0 = probe
     *  BENAR-BENAR berjalan dan tak menemukan durasi/gagal (pemanggil
     *  mencatatnya, shouldProbe menahan probe ulang dekat); null = TAK
     *  BISA DISIMPULKAN (timeout kehabisan sisa anggaran, submit ditolak
     *  pool jenuh, atau interupsi) — pemanggil TIDAK mencatatnya sebagai
     *  gagal, sebab menghukum berkas sehat yang hanya kehabisan giliran
     *  anggaran dengan kunci 10 menit adalah vonis yang salah. */
    private fun probeGalleryDuration(token: String, deadlineNanos: Long): Long? {
        val remainingMs = (deadlineNanos - System.nanoTime()) / 1_000_000
        if (remainingMs <= 0) return null
        return try {
            val future = probePool.liveExecutor().submit<Long> { videoDurations.probeDurationMs(token) }
            try {
                future.get(remainingMs, java.util.concurrent.TimeUnit.MILLISECONDS)
            } catch (_: java.util.concurrent.TimeoutException) {
                future.cancel(true)
                null
            } catch (_: java.util.concurrent.ExecutionException) {
                0L
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                null
            }
        } catch (_: Exception) { null }
    }

    private fun handleUpload(session: IHTTPSession): Response {
        if (StoragePrefs.isServerReadOnly(context)) {
            return readOnlyDenied().closeConnection()
        }
        // Separator nama upload sudah menjadi "_", jadi sisa ".." tak bisa traversal;
        // nama sah seperti "my..video.mp4" dipertahankan utuh (satu segmen path).
        // Nama tetap divalidasi isFileNameValid: tolak ".", "..", trailing dot/space
        // (tabrakan FAT/SD) dan fallback aman dengan ekstensi dipertahankan.
        // Selain kontrol ISO, buang pemformat arah Unicode (U+200E/F,
        // U+202A-202E, U+2066-2069): tak terlihat tapi bisa membalik tampilan
        // nama file (spoofing "video.mp4" yang sebenarnya berekstensi lain).
        val rawName = session.param("name")?.trim()?.filterNot { c ->
            c.isISOControl() || c in '\u200E'..'\u200F' || c in '\u202A'..'\u202E' ||
                c == '\u061C' || c in '\u200B'..'\u200D' ||
                c == '\uFEFF' || c in '\u2028'..'\u2029' ||
                c in '\u2066'..'\u2069'
        }?.take(180)
            ?.replace("/", "_")?.replace("\\", "_")?.replace("\"", "_")
            ?.takeIf { it.isNotEmpty() }
            ?: "upload_${System.currentTimeMillis()}"
        val name = if (ServerSecurity.isFileNameValid(rawName)) rawName else {
            val ext = rawName.substringAfterLast('.', "").take(5)
                .filter { it.isLetterOrDigit() }.lowercase(java.util.Locale.ROOT)
                .takeIf { it.isNotEmpty() }?.let { ".$it" } ?: ""
            "upload_${System.currentTimeMillis()}$ext"
        }
        val storage = session.param("storage")?.trim().orEmpty()
        val folderPath = session.param("path")?.trim().orEmpty()
        if (!isRemoteDestinationAllowed(folderPath)) {
            // Body unggahan mentah belum dibaca sama sekali di titik ini:
            // tutup koneksi agar sisanya tak dibaca sebagai request
            // keep-alive berikutnya (pola jalur read-only di atas).
            return jsonResponse(
                JSONObject().put("ok", false).put("error", "Destination folder not allowed")
            ).closeConnection()
        }
        val chunkIdx = session.param("chunk")?.toIntOrNull() ?: -1
        val chunks = (session.param("chunks")?.toIntOrNull() ?: 1).coerceAtLeast(1)
        // Indeks di luar rentang tak pernah finalisasi namun tetap menulis tmp:
        // tolak sejak awal agar tak jadi tmp yatim penahan disk.
        // Negatif selain -1 (mode single-shot) juga tak valid: tanpa ini
        // chunk=-5 jatuh diam-diam ke single-shot dan mengabaikan chunks.
        if (chunkIdx < -1 || chunkIdx >= chunks) {
            // Body gagal terdrain tuntas (terlalu besar/terputus): tutup koneksi
            // agar sisa byte tidak dibaca sebagai request keep-alive berikutnya.
            if (!drainBody(session)) {
                return jsonResponse(JSONObject().put("ok", false).put("error", "Invalid chunk index")).closeConnection()
            }
            return jsonResponse(JSONObject().put("ok", false).put("error", "Invalid chunk index"))
        }
        val length = (session.headers["content-length"]?.toLongOrNull() ?: 0L)
        // Tolak CL+chunked / CL negatif di pintu upload (issue #2467),
        // seperti jalur form: copyUploadBody membaca tepat sejumlah CL
        // dari stream mentah sehingga framing chunk tertulis ke berkas.
        if (isUnsafeUploadLength(length, session.headers)) {
            appendLog("UPLOAD REJECTED: ambiguous content-length/transfer-encoding")
            return jsonResponse(
                JSONObject().put("ok", false).put("error", "Invalid size (max ${MAX_UPLOAD_MB} MB)")
            ).closeConnection()
        }

        if (chunkIdx >= 0) {
            return handleUploadChunk(session, name, storage, folderPath, chunkIdx, chunks, length)
        }

        if (length > MAX_UPLOAD_BYTES) {
            return jsonResponse(
                JSONObject().put("ok", false)
                    .put("error", "Invalid size (max ${MAX_UPLOAD_MB} MB)")
            ).closeConnection()
        }
        if (length <= 0 && !isChunkedBody(session.headers)) {
            return jsonResponse(
                JSONObject().put("ok", false)
                    .put("error", "Invalid size (max ${MAX_UPLOAD_MB} MB)")
            ).closeConnection()
        }
        if (App.engine.freeSpaceBytesFor(folderPath) < length) {
            return jsonResponse(
                JSONObject().put("ok", false)
                    .put("error", "Not enough storage for upload")
            ).closeConnection()
        }
        val finalName = uploadUniqueName(name, folderPath)
        // Issue #1859: jalur single-shot dulu tanpa reservasi buffer
        // global — klien terautentikasi bisa mengirim banyak single-shot
        // paralel sampai disk penuh, padahal jalur chunk ditutup plafon
        // yang sama. Cadangkan dulu lewat gerbang yang sama dengan chunk.
        // length 0 = body chunked tanpa Content-Length, dibaca sampai EOF
        // dengan cap MAX_UPLOAD_BYTES (2 GB) per upload — cadangkan cap
        // penuhnya karena ukuran riil tak diketahui di awal; selama satu
        // upload chunked berjalan, upload lain ditolak plafon (aman, dan
        // sama seperti satu upload chunk 2 GB penuh).
        val reserveLength = if (length > 0) length else MAX_UPLOAD_BYTES
        if (!tryReserveUploadBuffer(reserveLength, folderPath)) {
            appendLog("UPLOAD single-shot REJECTED: upload buffer/storage limit ($finalName)")
            return jsonResponse(
                JSONObject().put("ok", false)
                    .put("error", "Upload buffer or storage limit reached")
            ).closeConnection()
        }
        return try {
            val published = App.engine.importStream(finalName, storage, folderPath, length) { out ->
                copyUploadBodyChecked(session, length, out, folderPath)
            }
            // Jalur single-shot dulu melewatkan invalidasi ini (#250):
            // ZIP/listing folder bisa basi sampai TTL tanpa berkas baru.
            invalidateAfterPublish(published.filePath)
            jsonResponse(JSONObject().put("ok", true).put("name", published.fileName ?: finalName)).closeConnection()
        } catch (e: Exception) {
            // Pesan exception bisa memuat path absolut internal: catat penuh di
            // log server, klien hanya dapat pesan generik.
            appendLog("UPLOAD single-shot FAILED: ${e.javaClass.simpleName}: ${e.message}")
            appendLog("UPLOAD single-shot SAF grants persisted: ${safGrantDocIds()}")
            appendLog(
                "UPLOAD single-shot secondary write diagnostics: " +
                    com.tasirin.httpdownloadmanager.util.FileSaver
                        .lastSecondaryWriteDiagnostics
            )
            if (e is IOException && e.message?.contains("Not enough storage") == true) {
                jsonResponse(
                    JSONObject().put("ok", false).put("error", "Not enough storage for upload")
                ).closeConnection()
            } else {
                jsonResponse(JSONObject().put("ok", false).put("error", "upload failed")).closeConnection()
            }
        } finally {
            releaseUploadBuffer(reserveLength)
        }
    }

    private fun uploadVerify(session: IHTTPSession): Response {
        val id = session.param("id")?.trim().orEmpty()
        val token = session.param("verify")?.trim()
        if (!ServerSecurity.isUploadVerifyTokenValid(
                token,
                id,
                System.currentTimeMillis(),
                StoragePrefs.partialStreamSecret(context)
            )
        ) {
            return jsonResponse(JSONObject().put("ok", false))
        }
        completedUploads[id]?.let {
            return jsonResponse(JSONObject().put("ok", true).put("name", it.first))
        }
        failedUploads[id]?.let {
            return jsonResponse(JSONObject().put("ok", false).put("error", it.first))
        }
        finalizingUploads[id]?.let {
            return jsonResponse(JSONObject().put("ok", false).put("pending", true).put("name", it))
        }
        // ID tak dikenal (server restart / entri kedaluwarsa): gagal cepat
        // dengan pesan jelas, bukan polling buta 5 menit lalu timeout.
        // Aman: entri hanya di-prune setelah 30 menit, klien poll maks 5 menit.
        return jsonResponse(
            JSONObject().put("ok", false)
                .put("error", "Upload session expired (server restarted?). Please upload again.")
        )
    }

    private fun pruneFsStats() {
        val cutoff = System.currentTimeMillis() - fsStatsCacheTtlMs
        fsStatsCache.entries.removeAll { it.value.first < cutoff }
    }

    private fun pruneCompletedUploads() {
        val cutoff = System.currentTimeMillis() - 30 * 60 * 1000L
        completedUploads.entries.removeIf { it.value.second < cutoff }
        failedUploads.entries.removeIf { it.value.second < cutoff }
        // Bila masih melebihi batas, pangkas kelebihan tertua sampai target.
        // Alokasi List hanya di jalur langka over-cap ini, bukan tiap panggilan.
        if (completedUploads.size > MAX_COMPLETED_UPLOADS) {
            val drop = completedUploads.entries
                .sortedBy { it.value.second }
                .take(completedUploads.size - TARGET_COMPLETED_UPLOADS)
                .map { it.key }
            drop.forEach { completedUploads.remove(it) }
        }
        if (failedUploads.size > MAX_FAILED_UPLOADS) {
            val drop = failedUploads.entries
                .sortedBy { it.value.second }
                .take(failedUploads.size - TARGET_FAILED_UPLOADS)
                .map { it.key }
            drop.forEach { failedUploads.remove(it) }
        }
    }

    private fun uploadUniqueName(name: String, folderPath: String): String {
        // Serialisasi check-then-act dalam proses: dua upload single-shot paralel
        // bernama sama tak lagi lolos cek exists() bersamaan lalu berebut nama.
        // Klaim atomik final tetap di FileSaver.uniqueTargetFile.
        synchronized(singleUploadNameGate) {
            val clean = folderPath.trim().removePrefix("f:")
            if (clean.isBlank() || clean.startsWith("m:")) return name
            // Tolak path dengan traversal (defense in depth); cek per segmen agar
            // nama folder sah seperti "my..video" tidak ikut ditolak.
            if (ServerSecurity.containsTraversalSegment(clean)) return name
            val dir = File(clean)
            if (!dir.isDirectory) return name
            return FileNames.unique(name) { File(dir, it).exists() }
        }
    }

    /** Salin body single-shot sambil menegakkan storage selama penulisan:
     *  Content-Length dari klien bisa bohong (lebih kecil dari body aktual),
     *  jadi cek freeSpace di awal saja tak cukup. Periksa sisa disk tiap 1 MB
     *  tulisan; habis di tengah -> IOException bertanda agar klien dapat pesan
     *  "Not enough storage", bukan "upload failed" generik. */
    private fun copyUploadBodyChecked(
        session: IHTTPSession,
        length: Long,
        out: OutputStream,
        folderPath: String = ""
    ) {
        var sinceCheck = 0L
        // Cek volume tujuan aktual (bisa SD card via `f:`), bukan angka global.
        fun checkTargetVolume() {
            if (App.engine.freeSpaceBytesFor(folderPath) < 1024 * 1024) {
                throw IOException("Not enough storage for upload")
            }
        }
        val checked = object : java.io.FilterOutputStream(out) {
            override fun write(b: Int) {
                out.write(b)
                sinceCheck += 1
                if (sinceCheck >= 1024 * 1024) {
                    sinceCheck = 0
                    checkTargetVolume()
                }
            }
            override fun write(buf: ByteArray, off: Int, len: Int) {
                out.write(buf, off, len)
                sinceCheck += len
                if (sinceCheck >= 1024 * 1024) {
                    sinceCheck = 0
                    checkTargetVolume()
                }
            }
        }
        copyUploadBody(session, length, checked)
        checked.flush()
    }

    /** Reservasi buffer upload global (issue #1859): satu-satunya gerbang
     *  klaim byte upload terhadap plafon MAX_UPLOAD_BUFFER_BYTES (2 GB).
     *  Mengembalikan true bila `length` berhasil dicadangkan (di bawah
     *  uploadBufferReservation), false bila total buffer (tmp chunk di
     *  cache + reservasi berjalan + length) melewati plafon atau ruang
     *  bebas volume tujuan kurang dari total itu. Pemanggil WAJIB
     *  melepas lewat releaseUploadBuffer(length) sesudah tulis selesai
     *  atau gagal — reservasi hanya klaim sementara, bukan byte di disk.
     *  Dipakai jalur chunk dan jalur single-shot agar keduanya tunduk
     *  pada plafon yang sama. */
    private fun tryReserveUploadBuffer(length: Long, folderPath: String): Boolean {
        synchronized(uploadBufferReservation) {
            val now = System.currentTimeMillis()
            // Murni berbasis waktu: buffer yang memang nol wajib di-cache 10 detik
            // juga (sebelumnya `<= 0` memindai ulang disk tiap chunk). Invalidasi
            // tetap jalan via releaseUploadBuffer yang menulis 0L ke penanda waktu.
            if (cachedUploadBufferAt == 0L || now - cachedUploadBufferAt > 10_000) {
                cachedUploadBufferBytes = context.cacheDir.listFiles()
                    ?.filter { it.isFile && it.name.startsWith("up_") }
                    ?.sumOf { it.length() } ?: 0L
                cachedUploadBufferAt = now
            }
            val totalUploadBytes = cachedUploadBufferBytes + reservedUploadBytes.get() + length
            if (totalUploadBytes > MAX_UPLOAD_BUFFER_BYTES ||
                App.engine.freeSpaceBytesFor(folderPath) < totalUploadBytes
            ) return false
            reservedUploadBytes.addAndGet(length)
            return true
        }
    }

    /** Lepas reservasi dari tryReserveUploadBuffer dan tandai cache basi
     *  agar hitungan berikutnya dipindai ulang dari disk. Jangan tambah
     *  length ke cache secara buta: chunk gagal atau retry yang menimpa
     *  offset sama tidak menambah ukuran file di disk sehingga penambahan
     *  buta membuat overcount (upload berikutnya ditolak palsu sampai
     *  cache refresh). */
    private fun releaseUploadBuffer(length: Long) {
        synchronized(uploadBufferReservation) {
            reservedUploadBytes.addAndGet(-length)
            cachedUploadBufferAt = 0L
        }
    }

    private fun handleUploadChunk(
        session: IHTTPSession,
        name: String,
        storage: String,
        folderPath: String,
        chunkIdx: Int,
        chunks: Int,
        length: Long
    ): Response {
        val rawId = session.param("id")?.trim().orEmpty()
        if (rawId.length > 64) {
            if (!drainBody(session)) {
                return jsonResponse(JSONObject().put("ok", false).put("error", "Invalid upload id")).closeConnection()
            }
            return jsonResponse(JSONObject().put("ok", false).put("error", "Invalid upload id"))
        }
        val id = rawId.takeIf { ServerSecurity.isUploadIdAllowed(it) }
        ?: run {
                if (!drainBody(session)) {
                    return jsonResponse(JSONObject().put("ok", false).put("error", "Invalid upload id")).closeConnection()
                }
                return jsonResponse(JSONObject().put("ok", false).put("error", "Invalid upload id"))
            }
        if (!canAcceptUploadLock(id)) {
            val drained = drainBody(session)
            appendLog("UPLOAD #$id REJECTED: too many active upload locks")
            val resp = jsonResponse(JSONObject().put("ok", false).put("error", "Too many uploads in progress"))
            return if (drained) resp else resp.closeConnection()
        }
        if (chunkIdx < 0 || chunkIdx >= chunks || chunks > MAX_UPLOAD_CHUNKS) {
            if (!drainBody(session)) {
                return jsonResponse(JSONObject().put("ok", false).put("error", "Invalid chunk range")).closeConnection()
            }
            return jsonResponse(JSONObject().put("ok", false).put("error", "Invalid chunk range"))
        }
        // Cabang cepat wajib lolos ikatan sesi yang sama (issue #2464):
        // tanpa ini klien lain yang tahu ID bisa memanen nama hasil +
        // token verify finalisasi. Ikatan tak dikenal gagal tertutup.
        if ((completedUploads.containsKey(id) || finalizingUploads.containsKey(id)) &&
            !ServerSecurity.isUploadFastPathAllowed(
                uploadSessionBindings[id]?.first,
                session.remoteIpAddress.ifEmpty { "unknown" },
                name, storage, folderPath, chunks
            )
        ) {
            appendLog("UPLOAD #$id REJECTED: session mismatch on completed/finalizing fast path")
            val drained = drainBody(session)
            val resp = jsonResponse(
                JSONObject().put("ok", false).put("error", "Upload session mismatch")
            )
            return if (drained) resp else resp.closeConnection()
        }
        // Retry sah yang lolos gerbang di atas adalah aktivitas
        // pengirim terikat: segarkan stempel ikatan (issue #2510) agar
        // retry berikutnya tak kehilangan ikatan di tengah jendela
        // completed/finalizing.
        if (completedUploads.containsKey(id) || finalizingUploads.containsKey(id)) {
            uploadSessionBindings[id]?.let {
                uploadSessionBindings[id] = it.first to System.currentTimeMillis()
            }
        }
        // Upload sudah selesai / sedang difinalisasi: balas cepat. Body tetap
        // dibaca & dibuang supaya koneksi keep-alive tidak rusak dan browser
        // tidak menganggap permintaan gagal (menutup koneksi saat body masih
        // dikirim = XHR error di client).
        completedUploads[id]?.let { done ->
            val drained = drainBody(session)
            // Tanpa log per retry (issue #1454): penyelesaian upload ini
            // sudah tercatat baris COMPLETED saat finalisasi selesai.
            val resp = jsonResponse(JSONObject().put("ok", true).put("name", done.first))
            return if (drained) resp else resp.closeConnection()
        }
        finalizingUploads[id]?.let { pendingName ->
            val drained = drainBody(session)
            // Tanpa log per retry (issue #1454): finalisasi sudah
            // tercatat baris "last chunk received" + COMPLETED/FAILED.
            // Token verify WAJIB ikut (issue #1290): cabang ini terpicu
            // persis saat respons chunk terakhir hilang dan klien retry —
            // klien itu belum memegang token apa pun, dan tanpa token di
            // sini pollFinalize-nya ditolak gerbang uploadVerify selamanya
            // sampai vonis gagal palsu, padahal berkas selesai di server.
            // Token bersifat HMAC tanpa-state per id, aman diterbitkan ulang.
            val resp = jsonResponse(
                JSONObject().put("ok", true).put("pending", true).put("name", pendingName)
                    .put(
                        "verify",
                        ServerSecurity.createUploadVerifyToken(
                            id,
                            System.currentTimeMillis() + 24L * 60 * 60 * 1000L,
                            StoragePrefs.partialStreamSecret(context)
                        )
                    )
            )
            return if (drained) resp else resp.closeConnection()
        }
        if (length <= 0 || length > MAX_UPLOAD_BYTES) {
            appendLog("UPLOAD #$id chunk ${chunkIdx + 1}/$chunks REJECTED: invalid chunk length $length")
            drainBody(session)
            return jsonResponse(
                JSONObject().put("ok", false)
                    .put("error", "Invalid chunk length (max ${MAX_UPLOAD_MB} MB)")
            ).closeConnection()
        }
        if (!tryReserveUploadBuffer(length, folderPath)) {
            appendLog("UPLOAD #$id chunk ${chunkIdx + 1}/$chunks REJECTED: upload buffer/storage limit")
            return jsonResponse(
                JSONObject().put("ok", false)
                    .put("error", "Upload buffer or storage limit reached")
            ).closeConnection()
        }
        try {
            return writeReservedUploadChunk(
                session, id, name, storage, folderPath,
                chunkIdx, chunks, length
            )
        } finally {
            releaseUploadBuffer(length)
        }
    }

    private fun writeReservedUploadChunk(
        session: IHTTPSession,
        id: String,
        name: String,
        storage: String,
        folderPath: String,
        chunkIdx: Int,
        chunks: Int,
        length: Long
    ): Response {
        // Offset wajib eksplisit dari klien (klien kini selalu mengirimnya):
        // fallback chunkIdx*2MB berasumsi ukuran chunk tetap sehingga chunk beda
        // ukuran / retry menulis di lubang salah (sparse-hole, file korup).
        val offset = session.param("offset")?.toLongOrNull()
            ?: run {
                appendLog("UPLOAD #$id chunk ${chunkIdx + 1}/$chunks REJECTED: missing offset")
                drainBody(session)
                return jsonResponse(JSONObject().put("ok", false).put("error", "missing offset"))
                    .closeConnection()
            }
        if (!ServerSecurity.isChunkOffsetAllowed(offset, MAX_UPLOAD_BYTES)) {
            appendLog("UPLOAD #$id chunk ${chunkIdx + 1}/$chunks REJECTED: invalid offset")
            // Kuras body dulu seperti jalur tetangga: tanpa ini koneksi keep-alive
            // langsung ditutup (reconnect sia-sia) dan klien berisiko tak membaca
            // JSON error dengan bersih.
            if (!drainBody(session)) {
                return jsonResponse(JSONObject().put("ok", false).put("error", "invalid offset"))
                    .closeConnection()
            }
            return jsonResponse(JSONObject().put("ok", false).put("error", "invalid offset"))
        }
        if (length > 0 && offset > MAX_UPLOAD_BYTES - length) {
            appendLog("UPLOAD #$id chunk ${chunkIdx + 1}/$chunks REJECTED: invalid upload range")
            // Kuras body dulu seperti jalur tetangga (lihat alasan di atas).
            if (!drainBody(session)) {
                return jsonResponse(JSONObject().put("ok", false).put("error", "invalid upload range"))
                    .closeConnection()
            }
            return jsonResponse(JSONObject().put("ok", false).put("error", "invalid upload range"))
        }
        // Chunk 0 wajib ber-offset 0 (issue #1888): penjaga #1741 hanya
        // hidup di cabang tmp sudah ada di writeUploadChunk, sehingga
        // chunk 0 ber-offset bukan 0 lolos bila tmp belum ada dan
        // mendarat di byte 0 — berkas terbit korup tanpa error. Tolak
        // di sini (satu-satunya pintu masuk, sebelum lock/tmp disentuh).
        if (!ServerSecurity.isFirstChunkOffsetValid(chunkIdx, offset)) {
            appendLog("UPLOAD #$id chunk ${chunkIdx + 1}/$chunks REJECTED: chunk 0 with non-zero offset")
            if (!drainBody(session)) {
                return jsonResponse(JSONObject().put("ok", false).put("error", "invalid offset"))
                    .closeConnection()
            }
            return jsonResponse(JSONObject().put("ok", false).put("error", "invalid offset"))
        }
        // Log tonggak saja (issue #1454): dulu baris ini tertulis untuk
        // SETIAP chunk (per 2 MB) dan membanjiri ring buffer 300 baris —
        // kini hanya chunk pertama sebagai tanda mulai; selesai dicatat
        // baris finalisasi/COMPLETED, gagal oleh baris FAILED/REJECTED.
        if (chunkIdx == 0) {
            appendLog("UPLOAD #$id START: $name ($chunks chunk(s), first ${length}B offset=$offset)")
        }
        // Klaim atomik: batas lock ditegakkan di dalam uploadLockFor agar dua
        // ID baru paralel tak sama-sama lolos cek lalu melebihi MAX_UPLOAD_LOCKS.
        val lock = uploadLockFor(id) ?: run {
            appendLog("UPLOAD #$id chunk ${chunkIdx + 1}/$chunks REJECTED: too many active upload locks")
            // Hasil drain dihormati (issue #1590): dulu diabaikan dan
            // respons dikembalikan tanpa closeConnection — bila body tak
            // terdrain (mis. CL negatif), byte sisa dibaca sebagai
            // request berikutnya. Pola yang sama seperti cabang retry
            // di atas (drained ? resp : resp.closeConnection()).
            val drained = drainBody(session)
            val resp = jsonResponse(JSONObject().put("ok", false).put("error", "Too many uploads in progress"))
            return if (drained) resp else resp.closeConnection()
        }
        // Penanda aktif (issue #2744): selama chunk ditulis atau
        // menunggu lock ini, cleanup tak boleh membuang entrinya
        // walau lastUse menua melewati retensi.
        lock.active.incrementAndGet()
        try {
        synchronized(lock.lock) {
            // Finalisasi ID ini sedang berjalan membaca tmp: chunk baru
            // (termasuk chunk 0 mulai ulang yang memotong tmp) akan merusak
            // berkas yang sedang diterbitkan — tolak sampai finalisasi
            // selesai dan entrinya terhapus (issue #173).
            if (finalizingUploads.containsKey(id)) {
                appendLog("UPLOAD #$id chunk ${chunkIdx + 1}/$chunks REJECTED: finalization in progress")
                // Hasil drain dihormati (issue #1590): sama seperti cabang
                // lock di atas — jangan pakai ulang koneksi bila body tak
                // terdrain.
                val drained = drainBody(session)
                val resp = jsonResponse(
                    JSONObject().put("ok", false).put("error", "Upload is being finalized")
                )
                return if (drained) resp else resp.closeConnection()
            }
            // Ikatan sesi upload (issue #1575): chunk pertama yang
            // terlihat untuk ID ini mengikatnya ke pengirim itu (IP +
            // nama/storage/folder/jumlah chunk); chunk susulan dari
            // pengirim lain — atau yang membelokkan nama/folder tujuan
            // finalisasi — ditolak SEBELUM tmp disentuh, jadi chunk 0
            // penyerang tak lagi bisa memotong tmp korban dan tmp korban
            // tak bisa diterbitkan ke folder pilihan penyerang. Ikatan
            // hilang bersama lock-nya (restart server / idle > 4 jam):
            // tmp yatim yang tersisa diklaim pengirim pertama sesudahnya
            // — jendela sempit itu dicatat, bukan ditutup; menutupnya
            // butuh ikatan persisten di disk.
            val ip = session.remoteIpAddress.ifEmpty { "unknown" }
            val bound = lock.binding
            if (bound == null) {
                val fresh = ServerSecurity.UploadSessionBinding(
                    ip, name, storage, folderPath, chunks
                )
                lock.binding = fresh
                uploadSessionBindings[id] = fresh to System.currentTimeMillis()
            } else if (!ServerSecurity.isUploadSessionMatch(
                    bound, ip, name, storage, folderPath, chunks
                )
            ) {
                appendLog("UPLOAD #$id chunk ${chunkIdx + 1}/$chunks REJECTED: session mismatch (from $ip)")
                drainBody(session)
                return jsonResponse(
                    JSONObject().put("ok", false).put("error", "Upload session mismatch")
                ).closeConnection()
            }
            // Chunk yang lolos cocok sesi = aktivitas terakhir pengirim
            // sah: segarkan stempel ikatan (issue #2510), bukan hanya
            // saat chunk pertama membuatnya.
            lock.binding?.let {
                uploadSessionBindings[id] = it to System.currentTimeMillis()
            }
            val chunkResponse = writeUploadChunk(
                session, id, name, storage, folderPath,
                chunkIdx, chunks, length, offset, lock.chunkTracker
            )
            // Selesai menulis chunk = aktivitas terakhir pengirim
            // sah (issue #2810): segarkan (atau hidupkan lagi)
            // stempel ikatan sesudah chunk yang sangat lambat,
            // supaya jendela completed/finalizing tak mewarisi
            // stempel awal chunk yang sudah melewati TTL.
            lock.binding?.let {
                uploadSessionBindings[id] = it to System.currentTimeMillis()
            }
            return chunkResponse
        }
        } finally {
            lock.active.decrementAndGet()
            lock.lastUse.set(System.currentTimeMillis())
        }
    }

    private fun uploadLockFor(id: String): UploadLock? {
        synchronized(uploadLockGate) {
            uploadLocks[id]?.also { it.lastUse.set(System.currentTimeMillis()) }?.let { return it }
            val now = System.currentTimeMillis()
            if (uploadLocks.size > 256) {
                uploadLocks.entries.removeIf {
                    ServerSecurity.isUploadLockPrunable(
                        it.value.lastUse.get(), it.value.active.get(),
                        now, UPLOAD_IDLE_RETENTION_MS
                    )
                }
            }
            // Tegakkan batas di lock yang sama dengan pembuatan: cek-terpisah
            // di canAcceptUploadLock bisa lolos ganda untuk dua ID baru paralel.
            if (uploadLocks.size >= MAX_UPLOAD_LOCKS) {
                uploadLocks.entries.removeIf { ServerSecurity.isUploadLockPrunable(
                        it.value.lastUse.get(), it.value.active.get(),
                        now, UPLOAD_IDLE_RETENTION_MS
                    ) }
                if (uploadLocks.size >= MAX_UPLOAD_LOCKS) return null
            }
            return uploadLocks.getOrPut(id) { UploadLock() }.also { it.lastUse.set(now) }
        }
    }

    private fun canAcceptUploadLock(id: String): Boolean {
        synchronized(uploadLockGate) {
            if (uploadLocks.containsKey(id)) return true
            val now = System.currentTimeMillis()
            if (uploadLocks.size >= MAX_UPLOAD_LOCKS) {
                uploadLocks.entries.removeIf { ServerSecurity.isUploadLockPrunable(
                        it.value.lastUse.get(), it.value.active.get(),
                        now, UPLOAD_IDLE_RETENTION_MS
                    ) }
            }
            return uploadLocks.size < MAX_UPLOAD_LOCKS
        }
    }

    private fun writeUploadChunk(
        session: IHTTPSession,
        id: String,
        name: String,
        storage: String,
        folderPath: String,
        chunkIdx: Int,
        chunks: Int,
        length: Long,
        offset: Long,
        tracker: UploadChunkTracker
    ): Response {
        val tmp = File(context.cacheDir, "up_$id.tmp")
        return runCatching {
            when {
                chunkIdx == 0 && !tmp.isFile -> {
                    // Potongan pertama: buat file baru.
                    tmp.parentFile?.mkdirs()
                    // Sesi baru: bukti kelengkapan mulai dari nol (#1036),
                    // dibatalkan SEBELUM salin (issue #2462) agar salin
                    // yang gagal di tengah tak menyisakan bukti lama.
                    tracker.reset(chunks)
                    RandomAccessFile(tmp, "rw").use { raf ->
                        raf.setLength(0)
                        copyUploadBody(session, length, RandomAccessOutputStream(raf))
                    }
                    tracker.record(0, length)
                }
                !tmp.isFile -> {
                    appendLog("UPLOAD #$id chunk ${chunkIdx + 1}/$chunks FAILED: must start from the first chunk")
                    return jsonResponse(
                        JSONObject().put("ok", false).put("error", "Upload must start from the first chunk")
                    ).closeConnection()
                }
                else -> {
                    // Chunk 0 wajib ber-offset 0 (issue #1741): validasi
                    // SEBELUM tmp disentuh — urutan lama memotong tmp via
                    // setLength(0) lebih dulu, sehingga chunk 0 ber-offset
                    // bukan 0 yang akhirnya DITOLAK tetap menghancurkan
                    // progres sesi upload yang sedang berjalan, sementara
                    // tracker tak ikut ter-reset dan sesi mati senyap.
                    if (chunkIdx == 0 && offset != 0L) {
                        drainBody(session)
                        appendLog("UPLOAD #$id chunk ${chunkIdx + 1}/$chunks REJECTED: chunk 0 with non-zero offset")
                        return jsonResponse(
                            JSONObject().put("ok", false).put("error", "invalid offset")
                        ).closeConnection()
                    }
                    // Tulis di offset persis: retry potongan sama tidak menggandakan data.
                    // Tolak offset melampaui EOF: seek melewati ujung membuat lubang
                    // sparse berisi nol (file korup) saat ukuran chunk tak seragam.
                    // Bukti kelengkapan (#1036): samakan sesi di sini; awalan
                    // pra-restart ditanam SESUDAH validasi offset di bawah
                    // (issue #1895) — dulu seedPrefix berjalan sebelum cek
                    // offset, sehingga request yang akhirnya ditolak
                    // "offset beyond EOF" tetap memutasi tracker tanpa
                    // rollback. Panjang tmp dibaca dari raf yang sama.
                    tracker.ensureSession(chunks)
                    RandomAccessFile(tmp, "rw").use { raf ->
                        // Chunk 0 pada tmp yang SUDAH ada = unggahan dimulai
                        // ulang memakai ID sama: potong dulu, sisa ekor
                        // percobaan lama (total lebih besar) tak boleh ikut
                        // terbit menjadi file korup (issue #160).
                        if (chunkIdx == 0) raf.setLength(0)
                        if (offset > raf.length()) {
                            drainBody(session)
                            appendLog("UPLOAD #$id chunk ${chunkIdx + 1}/$chunks REJECTED: offset beyond EOF")
                            return jsonResponse(
                                JSONObject().put("ok", false).put("error", "invalid offset")
                            ).closeConnection()
                        }
                        if (chunkIdx > 0) tracker.seedPrefix(chunkIdx, offset, raf.length())
                        // Bukti lama dibatalkan SEBELUM menimpa
                        // (issue #2462): chunk 0 = mulai ulang (#160,
                        // tmp sudah dipotong di atas) jadi sesi dari
                        // nol; chunk lain hanya buktinya sendiri yang
                        // gugur. Salin yang putus di tengah sesudah ini
                        // tak lagi menyisakan catatan diterima-utuh.
                        if (chunkIdx == 0) tracker.reset(chunks) else tracker.invalidate(chunkIdx)
                        raf.seek(offset)
                        copyUploadBody(session, length, RandomAccessOutputStream(raf))
                    }
                    // Tulis berhasil: catat chunk ini.
                    tracker.record(chunkIdx, length)
                }
            }
            // Baca panjang sekali: stat ganda untuk file yang sama hanya
            // membuang syscall, dan nilai tunggal menjamin cek kelengkapan,
            // cek ruang, dan impor memakai ukuran yang sama.
            val tmpLen = tmp.length()
            // Finalisasi dinilai saat chunk terakhir tiba ATAU saat chunk
            // mana pun melengkapi set (issue #1168): pengirim tak
            // berurutan yang chunk terakhirnya sudah ditolak "incomplete"
            // bisa melengkapi sesi lewat chunk susulan — tanpa penilaian
            // ulang di sini sesi lengkap tak pernah terbit sampai chunk
            // terakhir dikirim ulang. Klien resmi berurutan tak berubah:
            // chunk bukan-terakhir tak pernah melengkapi set lebih dulu.
            if (chunkIdx == chunks - 1 || tracker.isComplete(tmpLen)) {
                if (tmpLen > MAX_UPLOAD_BYTES) {
                    tmp.delete()
                    return jsonResponse(
                        JSONObject().put("ok", false).put("error", "File too large (max ${MAX_UPLOAD_MB} MB)")
                    )
                }
                if (App.engine.freeSpaceBytesFor(folderPath) < tmpLen) {
                    tmp.delete()
                    return jsonResponse(
                        JSONObject().put("ok", false).put("error", "Not enough storage for upload")
                    )
                }
                // Gerbang kelengkapan (issue #1036): chunk terakhir tiba
                // BUKAN bukti semua chunk tiba — tanpa ini berkas yang
                // potongan tengahnya hilang terbit sebagai sukses. Tmp
                // SENGAJA tak dihapus: klien masih bisa mengirim chunk
                // yang kurang; yang ditolak hanya penerbitannya.
                if (!tracker.isComplete(tmpLen)) {
                    appendLog(
                        "UPLOAD #$id chunk ${chunkIdx + 1}/$chunks REJECTED: " +
                            "incomplete upload (${tracker.missingCount()} chunk(s) missing)"
                    )
                    return jsonResponse(
                        JSONObject().put("ok", false).put("error", "Upload incomplete: missing chunk(s)")
                    )
                }
                val finalName = uploadUniqueName(name, folderPath)
                pruneCompletedUploads()
                val verifyToken = ServerSecurity.createUploadVerifyToken(
                    id,
                    System.currentTimeMillis() + 24L * 60 * 60 * 1000L,
                    StoragePrefs.partialStreamSecret(context)
                )
                val accepted = synchronized(finalizingGate) {
                    // ID yang sama tidak boleh finalisasi dua kali: entri
                    // ditimpa akan membuat dua penyalinan membaca tmp yang
                    // sama (issue #173).
                    if (finalizingUploads.size >= MAX_UPLOAD_FINALIZING ||
                        finalizingUploads.containsKey(id)
                    ) {
                        false
                    } else {
                        finalizingUploads[id] = finalName
                        true
                    }
                }
                if (!accepted) {
                    return jsonResponse(
                        JSONObject().put("ok", false)
                            .put("error", "Server busy finalizing uploads")
                    )
                }
                // Data sudah diterima semua. Balas instan, lalu salin file ke
                // tujuan di background supaya client tidak menunggu lama dan
                // tidak memicu retry (sebelumnya: potongan terakhir lambat ->
                // timeout -> kirim ulang -> proses ganda -> "coba lagi" terus).
                appendLog("UPLOAD #$id last chunk received -> finalizing as $finalName")
                serverScope.launch {
                    try {
                        val published = App.engine.importStream(
                            finalName, storage, folderPath, tmpLen
                        ) { out ->
                            tmp.inputStream().use { it.copyTo(out, SERVER_IO_BUF) }
                        }
                        invalidateAfterPublish(published.filePath)
                        // Nama AKTUAL hasil terbit (issue #659): saveToMediaStore
                        // bisa mengunikkkan nama, jadi completedUploads dan log
                        // wajib memakai published.fileName — menyimpan finalName
                        // pra-terbit membuat uploadVerify menjawab nama yang
                        // salah. Selaras jalur single-shot.
                        val doneName = published.fileName ?: finalName
                        completedUploads[id] = doneName to System.currentTimeMillis()
                        // Umur ikatan diselaraskan dengan completedUploads
                        // (issue #2510): finalisasi berkas besar bisa
                        // berjalan lama sesudah chunk terakhir.
                        uploadSessionBindings[id]?.let {
                            uploadSessionBindings[id] = it.first to System.currentTimeMillis()
                        }
                        appendLog("UPLOAD #$id COMPLETED -> $doneName")
                    } catch (e: Exception) {
                        // Pesan mentah exception (bisa memuat path absolut
                        // internal) hanya untuk log server; yang disimpan
                        // untuk klien lewat uploadVerify adalah teks generik,
                        // konsisten dengan jalur single-shot (issue #157).
                        // Tujuan volume sekunder yang gagal finalisasi
                        // hampir selalu soal hibah folder SAF yang belum
                        // tercatat (issue #2424) — beri sebab yang bisa
                        // ditindaklanjuti, tanpa membocorkan path.
                        failedUploads[id] = (
                            if (com.tasirin.httpdownloadmanager.util.VolumePaths
                                    .isSecondaryVolumePath(folderPath.removePrefix("f:"))
                            ) {
                                "destination folder needs permission: re-pick it in Settings > Extra folders"
                            } else {
                                "finalization failed"
                            }
                            ) to System.currentTimeMillis()
                        appendLog("UPLOAD #$id finalization FAILED: ${e.message}")
                        appendLog(
                            "UPLOAD #$id SAF grants persisted: ${safGrantDocIds()}"
                        )
                        appendLog(
                            "UPLOAD #$id secondary write diagnostics: " +
                                com.tasirin.httpdownloadmanager.util.FileSaver
                                    .lastSecondaryWriteDiagnostics
                        )
                        logError(e)
                    } finally {
                        tmp.delete()
                        finalizingUploads.remove(id)
                    }
                }
                return jsonResponse(
                    JSONObject()
                        .put("ok", true)
                        .put("pending", true)
                        .put("name", finalName)
                        .put("verify", verifyToken)
                )
            }
            // Tanpa baris OK per chunk (issue #1454): progres yang sama
            // sudah terlihat klien dari respons chunk ini sendiri.
            jsonResponse(
                JSONObject()
                    .put("ok", true)
                    .put("name", name)
                    .put(
                        "verify",
                        ServerSecurity.createUploadVerifyToken(
                            id,
                            System.currentTimeMillis() + 24L * 60 * 60 * 1000L,
                            StoragePrefs.partialStreamSecret(context)
                        )
                    )
            )
        }.getOrElse {
            // Simpan jejak biar bisa dicek lewat Ekspor Log Error.
            appendLog("UPLOAD #$id chunk ${chunkIdx + 1}/$chunks FAILED: ${it.message}")
            (it as? Exception)?.let { e -> logError(e) }
            // Body bisa baru terbaca setengah saat gagal (putus di tengah):
            // tutup koneksi agar sisa byte tak dibaca sebagai request
            // keep-alive berikutnya (semua jalur error lain drain/close).
            jsonResponse(JSONObject().put("ok", false).put("error", "upload failed"))
                .closeConnection()
        }
    }

    private fun fsZip(session: IHTTPSession): Response {
        // Token zt hanya menggerbang request yang BERGANTUNG padanya
        // (tanpa sesi): request bersesi sah selalu dilayani, termasuk
        // request Range lanjutan/resume sesudah token terpakai —
        // gerbang konsumsi tanpa kecuali di sini menolaknya 403 dan
        // mematahkan unduhan ZIP multi-request (regresi #1190,
        // issue #1210). Replay tanpa sesi tetap tertolak karena
        // konsumsi kedua gagal.
        if (!zipServeAllowed(session)) return forbiddenResponse()
        val raw = session.param("path").orEmpty()
        if (raw.isEmpty()) return notFound()
        // Path tanpa awalan f:/m: bukan bentuk yang pernah dikirim klien
        // sah (issue #1138): penjaga di bawah hanya berlaku untuk path
        // berawalan, jadi path absolut polos dulu lolos penjaga endpoint
        // dan dijawab 200 + ZIP kosong (isi berkas tetap tertahan cek
        // kanonik ZipCreator, tetapi responsnya tidak jujur dan siklus
        // pembuatan ZIP terbuang). Kini 404 seperti path terlarang lain.
        if (!raw.startsWith(FS_PREFIX) && !raw.startsWith(MS_PREFIX)) return notFound()
        if (raw.startsWith(FS_PREFIX) && !isFsPathAllowed(raw.removePrefix(FS_PREFIX))) {
            return notFound()
        }
        // Relatif m: dinormalkan SEKALI (issue #2508) dan hasil yang
        // sama dipakai izin, penolakan akar, nama folder, kunci cache,
        // cap, pra-cek ukuran, dan kreasi — ejaan whitespace varian
        // tak lagi dinilai folder lain oleh kreasi.
        val msRelative = if (raw.startsWith(MS_PREFIX)) {
            ServerSecurity.normalizeMediaRelativePath(raw.removePrefix(MS_PREFIX))
        } else {
            ""
        }
        if (raw.startsWith(MS_PREFIX) && !isMediaStorePathAllowed(msRelative)) {
            return notFound()
        }
        // Akar MediaStore (m: kosong/whitespace) ditolak jujur
        // (issue #2465 + #2508), sebelum cap/pra-cek/kreasi: dulu ZIP
        // kosong tersaji sukses.
        if (raw.startsWith(MS_PREFIX) &&
            ServerSecurity.isMediaZipRootRejected(msRelative)
        ) {
            return jsonResponse(
                JSONObject().put("ok", false)
                    .put("error", "ZIP of the media root is not supported")
            )
        }
        // Folder MediaStore di API < 29 ditolak jujur (issue #2681),
        // sejajar penolakan akar di atas dan sebelum cap/pra-cek/
        // kreasi: zipMedia tak menjalankan query RELATIVE_PATH di
        // API lama sehingga ZIP kosong tersaji sukses ter-cache.
        if (raw.startsWith(MS_PREFIX) &&
            ServerSecurity.isMediaZipUnsupportedSdk(Build.VERSION.SDK_INT)
        ) {
            return jsonResponse(
                JSONObject().put("ok", false)
                    .put("error", "ZIP of media folders requires Android 10 or newer")
            )
        }
        val folderName = when {
            raw.startsWith(MS_PREFIX) -> msRelative.substringAfterLast('/')
            else -> File(raw.removePrefix(FS_PREFIX)).name
        }.ifEmpty { "folder" }
        // Kunci cache memakai path KANONIK untuk berkas biasa: izin sudah
        // menilai path kanonik, jadi ejaan varian dari klien (//, /../,
        // beda huruf) harus berbagi satu entri dan cocok dengan
        // perbandingan invalidasi terarah — kunci mentah membuat entri
        // varian lolos terbuang dan ZIP basi tersaji (issue #675).
        // Cap sumber menempel di ekor kunci (issue #961): perubahan
        // EKSTERNAL (aplikasi lain/USB) tak melewati invalidasi server,
        // jadi kunci path saja menyajikan ZIP basi sampai TTL 60 detik.
        // Parser kunci di invalidateZipCacheFor memotong segmen ini.
        // Generasi ditangkap SEBELUM cap dihitung (issue #2739):
        // invalidasi di jendela cap/pra-cek/antre slot membuat
        // pemasangan ditolak, bukan isi baru di kunci cap lama.
        val zipGeneration = currentZipStampGeneration()
        val key = if (raw.startsWith(MS_PREFIX)) {
            // Kunci dari ejaan ternormalisasi: varian whitespace/slash
            // folder yang sama berbagi satu entri cache (issue #2508).
            val msRaw = MS_PREFIX + msRelative
            "fs:" + msRaw + "|s:" + memoizedZipStamp("ms:$msRaw") {
                zipMediaFolderStamp(msRelative)
            }
        } else {
            val canon = runCatching {
                File(raw.removePrefix(FS_PREFIX)).canonicalPath
            }.getOrNull()
            val base = if (canon != null) "fs:" + FS_PREFIX + canon else "fs:" + raw
            base + "|s:" + memoizedZipStamp(base) {
                // Cap dihitung dari ejaan KANONIK yang sama dengan
                // kunci (issue #980): path mentah klien bisa memuat
                // varian /../ yang path absolut lipatannya berbeda
                // untuk folder yang sama.
                ZipCreator.zipFsSourceStamp(
                    if (canon != null) File(canon) else File(raw.removePrefix(FS_PREFIX))
                )
            }
        }
        // Pra-cek ukuran sumber (issue #1579): tanpa ini folder raksasa
        // selalu membayar kreasi ZIP penuh (sampai 256 MB tulis) sebelum
        // ditolak/di-prune — penjaga "ZIP too large" hanya ada di klien.
        // Cerminan ambang klien (200 MB sumber): fsStats di-cache 10 detik
        // dan biasanya sudah terisi dari listing yang dipakai memilih
        // folder, jadi pra-cek ini murah (stat saja, tanpa baca/kompres).
        // Angka tak pasti (terpotong plafon) ditolak seperti klien —
        // undercount senyap adalah celah yang ditutup #415. Berkas
        // tunggal dinilai dari panjangnya sendiri (fsStats atas berkas
        // melaporkan gagal-list).
        if (raw.startsWith(FS_PREFIX)) {
            val srcFile = File(raw.removePrefix(FS_PREFIX))
            val (_, totalSize, truncated) = if (srcFile.isFile) {
                Triple(1, srcFile.length(), false)
            } else {
                fsStats(srcFile.absolutePath)
            }
            if (ServerSecurity.isZipSourceTooLarge(totalSize, truncated, ZIP_SOURCE_MAX_BYTES)) {
                appendLog(
                    "ZIP REJECTED: source too large ($folderName, ${Formats.bytes(totalSize)}" +
                        (if (truncated) ", truncated" else "") + ")"
                )
                return jsonResponse(
                    JSONObject().put("ok", false)
                        .put("error", "ZIP too large (max ${ZIP_SOURCE_MAX_MB} MB source)")
                )
            }
        } else if (raw.startsWith(MS_PREFIX)) {
            // Pra-cek ukuran sumber MediaStore (issue #1890): cabang
            // f: di atas menolak folder di atas ambang sebelum menulis
            // apa pun, tetapi cabang m: ini langsung membuat ZIP sampai
            // BoundedOutputStream melempar di 256 MB. Kueri ukuran
            // memakai kolom SIZE yang sama dengan zipMedia (stat saja,
            // tanpa buka/kompres); null = ukuran tak bisa dibaca, pra-cek
            // dilewati dan ZIP gagal alami seperti sebelumnya.
            val mediaSize = zipMediaFolderSize(msRelative)
            if (mediaSize != null &&
                ServerSecurity.isZipSourceTooLarge(mediaSize.first, mediaSize.second, ZIP_SOURCE_MAX_BYTES)
            ) {
                appendLog(
                    "ZIP REJECTED: source too large ($folderName, ${Formats.bytes(mediaSize.first)}" +
                        (if (mediaSize.second) ", truncated" else "") + ")"
                )
                return jsonResponse(
                    JSONObject().put("ok", false)
                        .put("error", "ZIP too large (max ${ZIP_SOURCE_MAX_MB} MB source)")
                )
            }
        }
        val (input, total, zipCreated) = try {
            openZipStream(key, zipGeneration) {
                val created = createTempZip { zos ->
                    // Hitungan kedua cabang dicatat dengan mekanisme yang
                    // sama seperti mediaZip (issue #886): ditulis di dalam
                    // lambda pembuat, dibaca untuk header/log di bawah.
                    val counts = if (raw.startsWith(MS_PREFIX)) {
                        ZipCreator.zipMedia(zos, msRelative, context)
                    } else {
                        ZipCreator.zipFile(
                            zos, File(raw.removePrefix(FS_PREFIX)), "",
                            isFileAllowed = ::isFsPathAllowed
                        )
                    }
                    zipWrittenCounts[key] = counts
                    zipWrittenCounts.keys.retainAll(zipCache.keys + zipInFlight + key)
                }
                created
            }
        } catch (_: ZipBusyException) {
            return jsonResponse(
                JSONObject().put("ok", false)
                    .put("error", "Server busy creating ZIPs, try again")
            )
        } ?: return notFound()
        val fsSkipped = zipWrittenCounts[key]?.second ?: 0
        // Log pembuatan hanya saat ZIP benar-benar dibuat request ini
        // (issue #1384): cache hit dan request Range lanjutan dulu ikut
        // mencatat "ZIP CREATED" sehingga log mengklaim pembuatan ulang
        // yang tak pernah terjadi.
        if (zipCreated) {
            appendLog(
                "ZIP CREATED: $folderName.zip (${Formats.bytes(total)})" +
                    if (fsSkipped > 0) " — $fsSkipped skipped" else ""
            )
        }
        val response = streamMedia(
            name = "$folderName.zip",
            mime = "application/zip",
            input = input,
            total = total,
            rangeHeader = session.headers["range"],
            download = true
        )
        if (fsSkipped > 0) response.addHeader("X-Zip-Skipped", fsSkipped.toString())
        return response
    }

    /** ZIP folder/daftar token dibuat sekali lalu dipakai ulang dalam 60 detik.
     *  Browser mengunduh lewat beberapa request Range (206); tanpa cache ini
     *  folder di-zip ulang untuk tiap request (boros CPU + disk di Android TV). */
    // Nilai = Triple(createdAt, file, size): ukuran disimpan saat insert agar
    // prune tak perlu file.length() (stat syscall) per entri per pembuatan ZIP.
    private val zipCache = java.util.concurrent.ConcurrentHashMap<String, Triple<Long, File, Long>>()

    // Kunci cache ZIP yang pembuatannya sedang berjalan (issue #885):
    // hitungannya sudah ditulis pembuat tetapi entrinya belum tersimpan.
    private val zipInFlight = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    // Pasangan (entri tertulis, item terlewat) per kunci cache ZIP
    // (issue #864/#874): cache hit tidak menjalankan pembuatnya, jadi
    // hitungan aktual disimpan di sini — ditulis dari dalam lambda
    // pembuat (di bawah kunci cache) dan dibatasi ke kunci yang
    // cachenya hidup (issue #875/#876).
    private val zipWrittenCounts = java.util.concurrent.ConcurrentHashMap<String, Pair<Int, Int>>()
    private val zipLocks = Array(8) { Any() }
    private val zipEvictionLock = Any()

    /** Kreasi ZIP ditolak karena semua slot kreasi paralel terisi (issue #1579). */
    private class ZipBusyException : Exception("too many concurrent ZIP creations")

    /** Batas kreasi ZIP paralel (issue #1579): 8 strip lock mengizinkan
     *  8 kreasi paralel × 256 MB = ~2 GB tulis sebelum prune berjalan.
     *  Semaphore global 2 izin membatasi tulis bersamaan ke ~512 MB. */
    private val zipCreationSlots = java.util.concurrent.Semaphore(2)

    private fun zipLockFor(key: String): Any =
        zipLocks[(key.hashCode() and Int.MAX_VALUE) % zipLocks.size]

    /** Buka stream ZIP dari cache, total dibaca dari FD yang terbuka
     *  (#234). Balapan eviction/invalidasi bisa menghapus berkas di antara
     *  zipCached() dan FileInputStream: entri basi dibuang (hanya bila
     *  masih memetakan berkas yang sama, bukan pemetaan yang lebih baru)
     *  lalu pembuatan dicoba sekali lagi. Total dari channel FD kebal
     *  unlink; null berarti tak ada ZIP atau ZIP sungguh kosong. */
    /** Stream ZIP + total + apakah ZIP-nya dibuat oleh request ini
     *  (komponen ketiga, diteruskan dari zipCached — issue #1384). */
    private fun openZipStream(
        key: String, generation: Long, create: () -> File?
    ): Triple<java.io.InputStream, Long, Boolean>? {
        repeat(2) {
            val (tmp, created, installed) = zipCached(key, generation, create) ?: return null
            val input = runCatching { FileInputStream(tmp) }.getOrNull()
            if (input == null) {
                // Berkas selalu dihapus (issue #2745): entri
                // terpasang pun dibuang di bawah, jadi membiarkan
                // berkasnya hanya mengyatimkannya di cacheDir.
                runCatching { tmp.delete() }
                zipCache.entries.removeIf {
                    it.key == key && it.value.second == tmp
                }
                // Entri rusak terbuang = memo cap ikut (issue #990).
                clearZipStampMemo()
                return@repeat
            }
            val total = runCatching { input.channel.size() }.getOrDefault(-1L)
            if (total <= 0L) {
                runCatching { input.close() }
                zipCache.entries.removeIf {
                    it.key == key && it.value.second == tmp
                }
                // Entri rusak terbuang = memo cap ikut (issue #990).
                clearZipStampMemo()
                runCatching { tmp.delete() }
                return null
            }
            // Hasil kreasi pra-invalidasi tak terpasang di cache
            // (issue #2680): unlink sesudah stream terbuka — FD
            // tetap sah di Linux dan berkas tak yatim di cacheDir.
            if (!installed) runCatching { tmp.delete() }
            return Triple(input, total, created)
        }
        return null
    }

    // Memo cap sumber ZIP (issue #970): cap dihitung sebelum lookup
    // cache, dan unduhan ZIP dilayani banyak sub-request Range —
    // tanpa memo, jalan kaki stat penuh dibayar per sub-request.
    // TTL pendek melipat ledakan sub-request menjadi satu hitungan;
    // harga kejujurannya terbatas: cap bisa basi sampai TTL ini di
    // atas jendela TTL cache ZIP itu sendiri.
    private val zipStampMemo = ConcurrentHashMap<String, Pair<Long, String>>()

    // Generasi memo cap (issue #2680): naik setiap pembersihan memo
    // lewat clearZipStampMemo. Hitungan cap dan kreasi ZIP berjalan
    // lambat di luar kunci, jadi hasil yang dimulai sebelum mutasi
    // hanya boleh dipasang (memo maupun entri cache) bila generasi
    // belum berubah — kalau tidak, cap/entri pra-mutasi hidup lagi
    // sesudah invalidasi dan ZIP basi bisa tersaji di kunci lama.
    private val zipStampMemoLock = Any()
    private var zipStampGeneration = 0L

    /** Satu-satunya corong pembersihan memo cap: kosongkan memo dan
     *  naikkan generasi agar hitungan/kreasi yang sedang berjalan
     *  tak memasang hasil pra-invalidasi (issue #2680). */
    /** Generasi memo cap saat ini (issue #2739): handler menangkapnya
     *  sebelum menghitung cap kunci lalu meneruskannya ke zipCached,
     *  agar invalidasi sesudah cap tak terlihat sebagai generasi baru. */
    private fun currentZipStampGeneration(): Long =
        synchronized(zipStampMemoLock) { zipStampGeneration }

    private fun clearZipStampMemo() {
        synchronized(zipStampMemoLock) {
            zipStampGeneration++
            zipStampMemo.clear()
        }
    }

    private fun memoizedZipStamp(id: String, compute: () -> String): String {
        val now = System.currentTimeMillis()
        zipStampMemo[id]?.let { (at, stamp) ->
            if (now - at < ZIP_STAMP_MEMO_TTL_MS) return stamp
        }
        val generation = synchronized(zipStampMemoLock) { zipStampGeneration }
        val stamp = compute()
        synchronized(zipStampMemoLock) {
            if (generation == zipStampGeneration) {
                if (zipStampMemo.size > 64) zipStampMemo.clear()
                zipStampMemo[id] = now to stamp
            }
        }
        return stamp
    }

    /** Cap sumber satu URI media (issue #961): SIZE + DATE_MODIFIED
     *  dari provider; kolom tak tersedia menghasilkan nilai stabil -1
     *  (cap melemah untuk token itu, cache tetap berguna). */
    private fun zipUriSourceStamp(uri: android.net.Uri): String = runCatching {
        val projection = arrayOf(
            MediaStore.MediaColumns.SIZE,
            MediaStore.MediaColumns.DATE_MODIFIED
        )
        context.contentResolver.query(uri, projection, null, null, null)?.use { c ->
            if (c.moveToFirst()) {
                val iSize = c.getColumnIndex(MediaStore.MediaColumns.SIZE)
                val iMod = c.getColumnIndex(MediaStore.MediaColumns.DATE_MODIFIED)
                val size = if (iSize >= 0) {
                    runCatching { c.getLong(iSize) }.getOrDefault(-1L)
                } else {
                    -1L
                }
                val mod = if (iMod >= 0) {
                    runCatching { c.getLong(iMod) }.getOrDefault(-1L)
                } else {
                    -1L
                }
                "u$size:$mod"
            } else {
                "u-missing"
            }
        } ?: "u-null"
    }.getOrDefault("u-err")

    /** Cap sumber folder MediaStore (issue #961, diperkuat #1167):
     *  jumlah baris + jumlah SIZE + DATE_MODIFIED terbesar + JUMLAH
     *  DATE_MODIFIED + campuran _ID di bawah folder, dari satu kueri
     *  dengan seleksi LIKE yang sama seperti zipMedia. Agregat lama
     *  (count:sum:maxMod) buta terhadap penggantian berkas yang
     *  mempertahankan ketiganya — mis. berkas hasil pemulihan
     *  berstempel lama mengganti berkas bukan-termuda: sumMod menangkap
     *  perubahan stempel baris mana pun dan idMix menangkap
     *  hapus-buat-ulang. Granularitas DATE_MODIFIED detik: perubahan
     *  isi berukuran sama dalam detik yang sama masih bisa lolos —
     *  jendela basi menyusut dari 60 detik menjadi sekitar satu detik. */
    private fun zipMediaFolderStamp(relative: String): String {
        if (Build.VERSION.SDK_INT < 29) return "pre29"
        val base = ServerSecurity.normalizeMediaRelativePath(relative)
        val folder = base + "/"
        val collection = MediaLibrary.mediaCollectionForRoot(base)
        val projection = arrayOf(
            MediaStore.MediaColumns._ID,
            MediaStore.MediaColumns.SIZE,
            MediaStore.MediaColumns.DATE_MODIFIED
        )
        val selection = "${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ? ESCAPE '\\'"
        val args = arrayOf(ServerSecurity.escapeLike(folder) + "%")
        return runCatching {
            context.contentResolver.query(collection, projection, selection, args, null)
                ?.use { c ->
                    val iId = c.getColumnIndex(MediaStore.MediaColumns._ID)
                    val iSize = c.getColumnIndex(MediaStore.MediaColumns.SIZE)
                    val iMod = c.getColumnIndex(MediaStore.MediaColumns.DATE_MODIFIED)
                    var count = 0
                    var sum = 0L
                    var maxMod = 0L
                    var sumMod = 0L
                    var idMix = 0L
                    var truncated = false
                    while (c.moveToNext()) {
                        // Plafon baris (issue #2461): cap berhenti di
                        // MEDIA_SCAN_MAX_ROWS dan ditandai ":t" agar tak
                        // menyamar sebagai cap seluruh subtree.
                        if (count >= MEDIA_SCAN_MAX_ROWS) {
                            truncated = true
                            break
                        }
                        count++
                        if (iId >= 0) {
                            val id = runCatching { c.getLong(iId) }.getOrDefault(0L)
                            idMix = idMix * 31 + id
                        }
                        if (iSize >= 0) {
                            sum += runCatching { c.getLong(iSize) }.getOrDefault(0L)
                        }
                        if (iMod >= 0) {
                            val m = runCatching { c.getLong(iMod) }.getOrDefault(0L)
                            sumMod += m
                            if (m > maxMod) maxMod = m
                        }
                    }
                    "m$count:$sum:$maxMod:$sumMod:$idMix" + if (truncated) ":t" else ""
                } ?: "m-null"
        }.getOrDefault("m-err")
    }

    /** Total ukuran sumber folder MediaStore + apakah angkanya tak pasti
     *  (issue #1890): satu kueri atas kolom SIZE dengan seleksi LIKE
     *  yang sama seperti zipMedia/zipMediaFolderStamp — stat saja, tanpa
     *  membuka stream maupun mengompres. Baris yang sama dengan yang
     *  dilewati zipMedia (RELATIVE_PATH tak cocok peka-huruf, nama
     *  kosong) tidak dijumlah agar pra-cek tidak menolak ZIP yang
     *  sebenarnya kecil. null = ukuran tak bisa dibaca (kueri gagal /
     *  kolom tak ada / API < 29): pra-cek dilewati, ZIP berjalan seperti
     *  sebelumnya dan gagal alami bila kuerinya memang rusak. Ukuran
     *  baris yang gagal dibaca (-1) membuat total tak pasti (terpotong),
     *  bukan 0. */
    private fun zipMediaFolderSize(relative: String): Pair<Long, Boolean>? {
        if (Build.VERSION.SDK_INT < 29) return null
        val base = ServerSecurity.normalizeMediaRelativePath(relative)
        val folder = base + "/"
        val collection = MediaLibrary.mediaCollectionForRoot(base)
        val projection = arrayOf(
            MediaStore.MediaColumns.SIZE,
            MediaStore.MediaColumns.RELATIVE_PATH,
            MediaStore.MediaColumns.DISPLAY_NAME
        )
        val selection = "${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ? ESCAPE '\\'"
        val args = arrayOf(ServerSecurity.escapeLike(folder) + "%")
        val cursor = runCatching {
            context.contentResolver.query(collection, projection, selection, args, null)
        }.getOrNull() ?: return null
        cursor.use { c ->
            val iSize = c.getColumnIndex(MediaStore.MediaColumns.SIZE)
            val iRel = c.getColumnIndex(MediaStore.MediaColumns.RELATIVE_PATH)
            val iName = c.getColumnIndex(MediaStore.MediaColumns.DISPLAY_NAME)
            if (iSize < 0 || iRel < 0 || iName < 0) return null
            val sizes = sequence {
                var scannedRows = 0
                while (c.moveToNext()) {
                    // Plafon baris terpindai (issue #2461) termasuk
                    // baris tersaring: sentinel -1 membuat total
                    // ditandai tak pasti oleh sumZipSourceSizes.
                    if (++scannedRows > MEDIA_SCAN_MAX_ROWS) {
                        yield(-1L)
                        break
                    }
                    val relPath = runCatching { c.getString(iRel) }.getOrNull()
                    val name = runCatching { c.getString(iName) }.getOrNull()
                    if (relPath == null || name == null || !relPath.startsWith(folder)) continue
                    yield(runCatching { c.getLong(iSize) }.getOrDefault(-1L))
                }
            }
            return ZipCreator.sumZipSourceSizes(sizes, ZIP_SOURCE_MAX_BYTES)
        }
    }

    /** Total ukuran sumber daftar token mediaZip + apakah angkanya tak
     *  pasti (issue #1890). Token sudah divalidasi pemanggil, jadi
     *  decode di sini tak pernah gagal; bila pun gagal, token itu
     *  dilewati (zipTokens juga melewatinya). Penjumlahan berhenti
     *  begitu ambang terlampaui. */
    private fun zipTokensSourceSize(tokens: List<String>): Pair<Long, Boolean> {
        var total = 0L
        var truncated = false
        for (token in tokens) {
            val raw = MediaLibrary.decodeToken(token, StoragePrefs.serverSessionSecret(context))
                ?: continue
            when {
                raw.startsWith(FS_PREFIX) -> {
                    val f = File(raw.removePrefix(FS_PREFIX))
                    if (f.isFile) {
                        // Penjumlahan jenuh (issue #2806): total
                        // folder fsStats bisa Long.MAX_VALUE, dan
                        // penjumlahan biasa sesudah token kecil
                        // meluap negatif sehingga pra-cek lolos.
                        total = ServerSecurity.saturatingAddSizes(total, f.length())
                    } else if (f.isDirectory) {
                        val (_, folderTotal, folderTruncated) = fsStats(f.absolutePath)
                        total = ServerSecurity.saturatingAddSizes(total, folderTotal)
                        if (folderTruncated) truncated = true
                    }
                    // Path hilang di antara validasi dan pra-cek: zipTokens
                    // melewatinya, pra-cek ikut melewati (bukan menolak
                    // seluruh batch dengan pesan yang salah).
                }
                raw.startsWith("u:") -> {
                    val size = ZipCreator.mediaUriSize(context, raw.removePrefix("u:").toUri())
                    if (size < 0) {
                        truncated = true
                    } else {
                        total = ServerSecurity.saturatingAddSizes(total, size)
                    }
                }
            }
            if (total > ZIP_SOURCE_MAX_BYTES) break
        }
        return total to truncated
    }

    /** File ZIP untuk [key] + apakah request ini yang MEMBUATnya
     *  (issue #1384) + apakah entrinya terpasang di cache (issue
     *  #2680): komponen kedua false berarti cache hit — pemanggil
     *  yang mencatat log pembuatan wajib membedakannya agar log tak
     *  mengklaim ZIP dibuat ulang pada tiap request Range/cache hit.
     *  Komponen ketiga false berarti kreasi dimulai sebelum
     *  invalidasi sehingga hasilnya tak dipasang di kunci lama;
     *  pemanggil menyajikannya lalu meng-unlink berkasnya sesudah
     *  stream terbuka. */
    private fun zipCached(key: String, generation: Long, create: () -> File?): Triple<File, Boolean, Boolean>? {
        val now = System.currentTimeMillis()
        synchronized(zipLockFor(key)) {
            zipCache[key]?.let { (createdAt, file, _) ->
                if (now - createdAt < ZIP_CACHE_TTL_MS && file.isFile && file.length() > 0) {
                    return Triple(file, false, true)
                }
                zipCache.remove(key)
                runCatching { file.delete() }
                // Entri terbuang = memo cap ikut dibuang (issue #990),
                // sejajar corong invalidasi #974/#986.
                clearZipStampMemo()
            }
            // Tandai sedang-dibuat (issue #885): retainAll hitungan di
            // mediaZip mempertahankan kunci yang entrinya belum sempat
            // tersimpan di zipCache selama pembuatan berjalan. Penanda
            // dilepas di finally (issue #891): jalan keluar pengecualian
            // dari create() sebelumnya bocor karena hanya tertutup
            // sifat penelan-total createTempZip milik pemanggil.
            zipInFlight.add(key)
            try {
                // Batasi kreasi paralel (issue #1579): tanpa ini 8 kunci
                // berbeda membuat ZIP bersamaan sampai ~2 GB sebelum
                // prune berjalan. Menunggu izin di bawah strip lock aman
                // dari deadlock: pemegang izin tak butuh lock ini (ia
                // melepas izin sesudah create, sebelum kembali). Timeout
                // 60 detik: yang menunggu lebih lama gagal cepat (503)
                // daripada menahan worker tanpa batas.
                val acquired = try {
                    zipCreationSlots.tryAcquire(60, java.util.concurrent.TimeUnit.SECONDS)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    false
                }
                if (!acquired) throw ZipBusyException()
                try {
                    // Generasi dari handler (sebelum cap, issue #2739),
                    // BUKAN ditangkap di sini sesudah antre slot.
                    val file = create() ?: run {
                        // Hitungan yang ditulis lambda pembuat tak
                        // boleh tertinggal tanpa entri (issue #2745).
                        zipWrittenCounts.remove(key)
                        return null
                    }
                    // Satu stat saja: dipakai untuk guard ukuran dan disimpan agar
                    // prune berikutnya tak perlu stat ulang tiap entri cache.
                    val size = file.length()
                    if (size > ZIP_CACHE_MAX_BYTES) {
                        runCatching { file.delete() }
                        zipWrittenCounts.remove(key)
                        return null
                    }
                    // Browser dapat membuka beberapa request Range sekaligus. Kunci per
                    // key benar-benar mencegah ZIP yang sama dibuat dua kali; cukup 8
                    // strip lock agar map kunci tidak tumbuh tanpa batas.
                    // Pasang hanya bila tak ada invalidasi selama kreasi
                    // (issue #2680): entri pra-mutasi di kunci cap lama
                    // bisa HIT lagi bila cap kembali ke nilai semula.
                    val installed = synchronized(zipStampMemoLock) {
                        if (generation == zipStampGeneration) {
                            zipCache[key] = Triple(now, file, size)
                            true
                        } else {
                            false
                        }
                    }
                    // Kreasi tak terpasang (generasi berubah) tak
                    // boleh meninggalkan hitungan basi di kunci ini
                    // untuk dibaca HIT berikutnya (issue #2745);
                    // masih di bawah strip lock kunci yang sama.
                    if (!installed) zipWrittenCounts.remove(key)
                    if (installed) pruneZipCache(now, key)
                    return Triple(file, true, installed)
                } finally {
                    zipCreationSlots.release()
                }
            } finally {
                zipInFlight.remove(key)
            }
        }
    }

    private fun pruneZipCache(now: Long, keepKey: String) {
        synchronized(zipEvictionLock) {
            // Kumpulkan dulu, lalu CAS per entri seperti loop eviksi
            // ukuran di bawah: pola removeIf lama menghapus berkas di
            // dalam predikat, sebelum remove iteratornya sendiri
            // berjalan, sehingga entri yang diganti zipCached di sela
            // itu bisa ikut jatuh dan berkas barunya yatim (issue #683).
            var removedAny = false
            val expiredEntries = zipCache.entries.filter { (_, value) ->
                now - value.first >= ZIP_CACHE_TTL_MS
            }
            expiredEntries.forEach { (key, value) ->
                if (zipCache.remove(key, value)) {
                    removedAny = true
                    runCatching { value.second.delete() }
                }
            }
            // Ukuran dari nilai tersimpan: tanpa stat disk per entri (sebelumnya
            // sumOf { length() } + length() per eviksi = 2N syscall per prune).
            var totalBytes = zipCache.values.sumOf { it.third }
            val oldest = zipCache.entries.sortedBy { it.value.first }
            for (entry in oldest) {
                if (zipCache.size <= ZIP_CACHE_MAX && totalBytes <= ZIP_CACHE_MAX_BYTES) break
                if (entry.key == keepKey && zipCache.size == 1) continue
                if (!zipCache.remove(entry.key, entry.value)) continue
                removedAny = true
                val file = entry.value.second
                runCatching { file.delete() }
                totalBytes -= entry.value.third
            }
            // Prune yang benar-benar membuang entri ikut membuang
            // memo cap (issue #990); prune tanpa buangan tak menyentuh
            // memo agar hemat cap #970 tak terkikis percuma.
            if (removedAny) clearZipStampMemo()
        }
    }

    /** Mutasi filesystem (hapus/pindah/ganti nama/upload) membatalkan
     *  seluruh cache ZIP (#217): arsip adalah salinan byte utuh, jadi entri
     *  basi akan menghidupkan lagi file yang sudah dihapus. Stream yang
     *  sudah terbuka selamat dari unlink di Linux. */
    private fun invalidateZipCache() {
        // Memo cap ikut dibuang (issue #974): tanpa ini, ZIP pasca-
        // mutasi tersimpan di bawah label cap lama dan perubahan
        // eksternal yang mengembalikan keadaan semula bisa HIT pada
        // isi yang sudah ditinggalkan sampai TTL cache penuh.
        clearZipStampMemo()
        // Per entri dengan CAS, bukan clear() menyeluruh: entri segar yang
        // dipasang zipCached di sela invalidasi tak ikut terbuang dan
        // berkasnya tak yatim (issue #676).
        zipCache.entries.toList().forEach { (key, entry) ->
            if (zipCache.remove(key, entry)) {
                runCatching { entry.second.delete() }
            }
        }
    }

    private fun createTempZip(fill: (ZipOutputStream) -> Unit): File? = try {
        File.createTempFile("fszip", ".zip", context.cacheDir).also { tmpFile ->
            try {
                FileOutputStream(tmpFile).use { raw ->
                    BoundedOutputStream(
                        BufferedOutputStream(raw),
                        ZIP_CACHE_MAX_BYTES
                    ).use { bounded ->
                        ZipOutputStream(bounded).use(fill)
                    }
                }
            } catch (e: Exception) {
                runCatching { tmpFile.delete() }
                throw e
            }
        }
    } catch (e: Exception) {
        logError(e)
        null
    }

    private class BoundedOutputStream(
        private val delegate: java.io.OutputStream,
        private val maxBytes: Long
    ) : java.io.OutputStream() {
        private var written = 0L

        override fun write(byte: Int) {
            if (written + 1 > maxBytes) throw IOException("ZIP exceeds cache limit")
            delegate.write(byte)
            written += 1
        }

        override fun write(buffer: ByteArray, offset: Int, length: Int) {
            if (written + length > maxBytes) throw IOException("ZIP exceeds cache limit")
            delegate.write(buffer, offset, length)
            written += length
        }

        override fun flush() = delegate.flush()

        override fun close() = delegate.close()
    }

    /** Token media wajib melewati validasi yang sama dengan endpoint stream:
     * client tidak boleh membungkus path/URI sembarang menjadi token ZIP. */
    private fun isMediaTokenAllowed(token: String): Boolean {
        val raw = MediaLibrary.decodeToken(token, StoragePrefs.serverSessionSecret(context)) ?: return false
        return when {
            raw.startsWith(FS_PREFIX) -> isFsPathAllowed(raw.removePrefix(FS_PREFIX))
            raw.startsWith("u:") -> isMediaUriAllowed(raw.substring(2).toUri())
            else -> false
        }
    }

    private fun mediaZip(session: IHTTPSession): Response {
        // Token zt hanya menggerbang request yang BERGANTUNG padanya
        // (tanpa sesi): request bersesi sah selalu dilayani, termasuk
        // request Range lanjutan/resume sesudah token terpakai —
        // gerbang konsumsi tanpa kecuali di sini menolaknya 403 dan
        // mematahkan unduhan ZIP multi-request (regresi #1190,
        // issue #1210). Replay tanpa sesi tetap tertolak karena
        // konsumsi kedua gagal.
        if (!zipServeAllowed(session)) return forbiddenResponse()
        val requestedTokens = session.param("tokens").orEmpty()
            .split(",").filter { it.isNotBlank() }.distinct()
        // Path tiba sebagai parameter berulang (issue #849): format
        // lama join/split koma ambigu untuk nama folder berkoma.
        val paths = session.parameters["paths"].orEmpty().filter { it.isNotBlank() }
        if (requestedTokens.size + paths.size > MAX_MEDIA_ZIP_TOKENS) return notFound()
        // Satu distinct di akhir (bukan distinct-clear-addAll): requestedTokens
        // sudah distinct, path sah ditambah lalu didedup sekali jalan.
        val pathTokens = paths.mapNotNull { p ->
            if (!p.startsWith(FS_PREFIX)) return@mapNotNull null
            val f = File(p.removePrefix(FS_PREFIX))
            if (f.exists() && isFsPathAllowed(f.absolutePath)) {
                MediaLibrary.tokenForPath(f.absolutePath, StoragePrefs.serverSessionSecret(context))
            } else null
        }
        val tokens = (requestedTokens.filter(::isMediaTokenAllowed) + pathTokens).distinct()
        if (tokens.isEmpty()) return notFound()
        // Pra-cek ukuran sumber (issue #1890): seperti cabang f: di
        // fsZip — tolak sebelum createTempZip menulis apa pun, bukan
        // sesudah membayar kompresi sampai batas 256 MB. Token f:
        // berkas dinilai dari length(), folder dari fsStats (cache 10
        // detik); token u: dari kolom SIZE provider. Ukuran tak
        // diketahui membuat total tak pasti dan ditolak.
        val tokenSize = zipTokensSourceSize(tokens)
        if (ServerSecurity.isZipSourceTooLarge(tokenSize.first, tokenSize.second, ZIP_SOURCE_MAX_BYTES)) {
            appendLog(
                "ZIP REJECTED: source too large (media, ${Formats.bytes(tokenSize.first)}" +
                    (if (tokenSize.second) ", truncated" else "") + ")"
            )
            return jsonResponse(
                JSONObject().put("ok", false)
                    .put("error", "ZIP too large (max ${ZIP_SOURCE_MAX_MB} MB source)")
            )
        }
        // Cap sumber per token (issue #961), dilipat dalam urutan
        // terurut yang sama dengan kunci agar deterministik. Token
        // WAJIB di-decode dulu (issue #968): token yang beredar adalah
        // segel "v1." (MediaLibrary.sealMediaToken, #1645) dan alfabet
        // Base64 tak memuat ':' — memeriksa awalan pada string
        // tersegel membuat kedua cabang tak pernah tercapai dan cap
        // selalu 'x'. Pola sama dengan isMediaTokenAllowed.
        val sortedTokens = tokens.sorted()
        // Generasi sebelum cap token (issue #2739, pola fsZip).
        val zipGeneration = currentZipStampGeneration()
        val tokenStamp = sortedTokens.joinToString(";") { token ->
            memoizedZipStamp("tok:$token") {
                val raw = MediaLibrary.decodeToken(token, StoragePrefs.serverSessionSecret(context))
                when {
                    raw != null && raw.startsWith(FS_PREFIX) -> {
                        // Kanonikkan seperti fsZip (issue #992):
                        // folder yang sama berejaan varian menghasilkan
                        // cap yang sama.
                        val plain = File(raw.removePrefix(FS_PREFIX))
                        val canon = runCatching { plain.canonicalFile }.getOrNull()
                        ZipCreator.zipFsSourceStamp(canon ?: plain)
                    }
                    raw != null && raw.startsWith("u:") ->
                        zipUriSourceStamp(raw.removePrefix("u:").toUri())
                    else -> "x"
                }
            }
        }
        val key = "tokens:" + sortedTokens.joinToString(",") + "|s:" + tokenStamp
        val (input, total, zipCreated) = try {
            openZipStream(key, zipGeneration) {
                val created = createTempZip { zos ->
                    val r = ZipCreator.zipTokens(zos, tokens, context, ::isFsPathAllowed, ::isMediaUriAllowed)
                    // Hitungan ditulis DI DALAM lambda pembuat (issue
                    // #875/#876): lambda ini berjalan di dalam kunci
                    // zipCached, jadi tulisan tak bisa ditimpa tulisan
                    // basi dari permintaan yang lebih lambat, dan umurnya
                    // terikat pembuatan entri cache itu sendiri. Peta
                    // dibatasi ke kunci yang cachenya hidup (+ kunci ini)
                    // agar tak tumbuh sendiri.
                    zipWrittenCounts[key] = r.entriesWritten to r.skippedItems
                    zipWrittenCounts.keys.retainAll(zipCache.keys + zipInFlight + key)
                }
                created
            }
        } catch (_: ZipBusyException) {
            return jsonResponse(
                JSONObject().put("ok", false)
                    .put("error", "Server busy creating ZIPs, try again")
            )
        } ?: return notFound()
        // Hitungan aktual arsip (issue #864, diperdalam #874): entri
        // yang sungguh tertulis + item terlewat sampai granularitas
        // anak folder, dibaca dari peta pendamping berkunci cache yang
        // sama. Tanpa catatan (tak seharusnya terjadi) jatuh ke
        // perkiraan dari jumlah token yang diminta.
        val counts = zipWrittenCounts[key]
        val written = counts?.first ?: tokens.size
        val skippedInZip = counts?.second ?: (tokens.size - written)
        // Log hanya saat ZIP benar-benar dibuat request ini (issue
        // #1416, pola #1384 di fsZip): cache hit dan tiap sub-request
        // Range dulu ikut mencatat baris yang sama berulang kali.
        if (zipCreated) {
            appendLog("ZIP MEDIA: $written file (${Formats.bytes(total)})")
        }
        val response = streamMedia(
            name = "gallery-$written-files.zip",
            mime = "application/zip",
            input = input,
            total = total,
            rangeHeader = session.headers["range"],
            download = true
        )
        // Pilihan yang gugur — path pra-tokenisasi (#849) maupun item
        // yang gugur di dalam zipTokens (#864/#874) — tidak boleh
        // hilang diam-diam: klien menampilkannya dari header ini.
        val skippedTotal = (paths.size - pathTokens.size) + skippedInZip
        if (skippedTotal > 0) response.addHeader("X-Zip-Skipped", skippedTotal.toString())
        return response
    }


    private fun runAction(session: IHTTPSession): Response {
        if (StoragePrefs.isServerReadOnly(context)) return readOnlyDenied().closeConnection()
        val params = readForm(session, allowMultipart = false)
        val id = params["id"].orEmpty()
        // Aksi no-op (id tak dikenal / state tak cocok / rename gagal) dibalas
        // ok:false supaya klien tahu tidak ada yang berubah — bukan sukses palsu.
        when (params["action"]) {
            "pause" -> {
                if (id.isEmpty() || !App.engine.pause(id)) {
                    return jsonResponse(JSONObject().put("ok", false)
                        .put("error", "This action is not available for the item's current state"))
                }
            }
            "resume" -> {
                if (id.isEmpty() || !App.engine.resume(id)) {
                    return jsonResponse(JSONObject().put("ok", false)
                        .put("error", "This action is not available for the item's current state"))
                }
            }
            "cancel" -> {
                if (id.isEmpty() || !App.engine.cancel(id)) {
                    return jsonResponse(JSONObject().put("ok", false)
                        .put("error", "This action is not available for the item's current state"))
                }
            }
            "delete" -> {
                if (id.isEmpty() || !App.engine.remove(id)) {
                    return jsonResponse(JSONObject().put("ok", false)
                        .put("error", "This action is not available for the item's current state"))
                }
            }
            "rename" -> {
                if (id.isEmpty()) return jsonResponse(JSONObject().put("ok", false))
                val name = params["name"]?.trim().orEmpty()
                if (!ServerSecurity.isFileNameValid(name)) {
                    return jsonResponse(JSONObject().put("ok", false).put("error", "invalid name"))
                }
                if (!App.engine.rename(id, name)) {
                    return jsonResponse(JSONObject().put("ok", false).put("error", "rename failed"))
                }
            }
            "limit_priority" -> {
                if (id.isEmpty()) return jsonResponse(JSONObject().put("ok", false))
                val speed = params["speedLimitKbps"]?.toIntOrNull()
                    ?.coerceIn(0, 100_000) ?: 0
                // Prioritas ABSEN != prioritas 0 (issue #1494): dialog
                // Speed limit hanya mengirim field ini bila pengguna
                // mengetiknya; tanpa pembeda ini, mengubah kecepatan
                // saja diam-diam me-reset prioritas High/Low item ke
                // Normal. Bila absen, pertahankan prioritas item kini.
                val priority = params["priority"]?.toIntOrNull()?.coerceIn(-1, 1)
                    ?: App.engine.items.value.find { it.id == id }?.priority ?: 0
                // Id tak dikenal = no-op (issue #2057): balas ok:false
                // seperti lima aksi lain, bukan sukses palsu.
                if (!App.engine.setLimitAndPriority(id, speed, priority)) {
                    return jsonResponse(JSONObject().put("ok", false)
                        .put("error", "This action is not available for the item's current state"))
                }
            }
            "pause_all" -> App.engine.pauseAll()
            "resume_all" -> App.engine.resumeAll()
            "retry_failed" -> App.engine.retryFailed()
            "clear_completed" -> App.engine.clearCompleted()
            else -> return jsonResponse(
                JSONObject().put("ok", false).put("error", "unknown action")
            )
        }
        return jsonResponse(JSONObject().put("ok", true))
    }

    /** Buka stream item berbasis contentUri beserta totalnya (issue #1382):
     *  blok ini dulu ditulis dua kali (serveFile + serveShare) dengan isi
     *  yang sama persis. null = URI tak diizinkan/basi/gagal dibuka —
     *  pemanggil menjawab 404; invalidasi cache galeri untuk URI basi
     *  sudah dilakukan di sini seperti kedua jalur lama. */
    private fun openContentUriStream(item: DownloadItem): Pair<InputStream, Long>? {
        val uri = item.contentUri?.toUri() ?: return null
        if (!isMediaUriAllowed(uri)) return null
        val resolver = context.contentResolver
        // URI MediaStore basi (file dihapus di luar app saat kolom DATA null
        // sehingga lolos scan): openInputStream melempar, bukan null —
        // jadikan 404 + invalidasi cache galeri agar entri basi hilang saat
        // daftar dimuat ulang (tanpa probe per-baris saat scan).
        val rawStream = runCatching { resolver.openInputStream(uri) }.getOrNull()
            ?: run { invalidateGalleryCache(); return null }
        // AFD bisa melempar setelah stream terbuka (URI basi): tanpa ini
        // descriptor input bocor + respons jadi 500, bukan 404.
        var len = runCatching { resolver.openAssetFileDescriptor(uri, "r")?.use { it.length } ?: -1L }.getOrElse {
            runCatching { rawStream.close() }
            invalidateGalleryCache()
            return null
        }
        if (len < 0) {
            len = runCatching {
                resolver.query(uri, arrayOf(android.provider.OpenableColumns.SIZE), null, null, null)?.use { c ->
                    if (c.moveToFirst()) c.getLong(0) else -1L
                }
            }.getOrNull() ?: -1L
        }
        return rawStream to len
    }

    /** Buka contentUri item sebagai stream TERPOSISI untuk serveFile
     *  (issue #1443, pola serveMedia): Range di-parse lebih dulu, lalu
     *  PositionedAssetInputStream mulai tepat pada offset FD-nya.
     *  Mengembalikan stream + total + rentang terparse (pola #1381).
     *  Null bila jalur terposisi tak tersedia — AFD gagal dibuka,
     *  panjang FD tak diketahui (jalur lama punya cadangan query SIZE),
     *  atau FD tak bisa diposisikan (mis. pipe provider) — pemanggil
     *  jatuh ke jalur stream mentah lama. */
    private fun openPositionedContentStream(
        item: DownloadItem,
        rangeHeader: String?
    ): Triple<InputStream, Long, Pair<Long, Long>?>? {
        val uri = item.contentUri?.toUri() ?: return null
        if (!isMediaUriAllowed(uri)) return null
        val descriptor = runCatching {
            context.contentResolver.openAssetFileDescriptor(uri, "r")
        }.getOrNull() ?: return null
        val len = descriptor.length
        if (len < 0) {
            runCatching { descriptor.close() }
            return null
        }
        val range = parseRange(rangeHeader, len)
        val stream = try {
            PositionedAssetInputStream(descriptor, range?.first ?: 0L)
        } catch (e: Exception) {
            runCatching { descriptor.close() }
            return null
        }
        return Triple(stream, len, range)
    }

    private fun serveFile(session: IHTTPSession): Response {
        val id = session.uri.removePrefix("/file/")
        val item = App.engine.items.value.find {
            it.id == id && it.state == DownloadState.COMPLETED
        } ?: return notFound()
        val download = session.param("dl") == "1"
        val mime = MimeTypes.forFile(item.fileName)
        val total: Long
        val stream: InputStream
        if (!item.filePath.isNullOrEmpty()) {
            val file = File(item.filePath)
            // Validasi path kanonikal (bukan absolut): symlink di dalam root
            // yang menunjuk ke luar root lolos cek absolutePath lalu isinya
            // ikut ter-serve ke remote.
            val canon = runCatching { file.canonicalPath }.getOrNull()
            if (!file.exists() || !file.isFile || canon == null || !isFsPathAllowed(canon)) {
                return notFound()
            }
            // Kanonikal induk tepercaya (issue #2078): O_NOFOLLOW hanya
            // menjaga komponen akhir — induk yang ditukar symlink di
            // antara vonis kanonik dan open membuat open mengikuti
            // induk baru ke berkas korban. Tangkap kanonikal induk
            // sebelum open, verifikasi ulang sesudah open: penukaran
            // sebelum open tertangkap (kanonikal segar berbeda), dan
            // penukaran sesudah open tak berpengaruh karena stream
            // sudah terikat ke fd berkas yang benar.
            val parent = file.parentFile
            // (issue #2265) Turunkan dari canon yang SUDAH dinilai,
            // bukan tangkapan ulang sesudah vonis: tangkapan ulang
            // bisa menangkap induk korban hasil penukaran, lalu
            // verifikasi ulang membandingkan korban dengan korban.
            val parentCanon = File(canon).parent ?: return notFound()
            // Open terbungkus (issue #827): berkas terhapus di antara
            // cek dan open dulu lolos sebagai 500 + CrashLog, bukan 404.
            // Bukaan atomik tanpa-follow (issue #2003, pola #1945):
            // symlink yang ditanam pada komponen akhir di antara vonis
            // kanonik dan open membuat open gagal (ELOOP), bukan
            // menyajikan isi target ke remote seperti FileInputStream
            // polos — menutup jendela cek-lalu-buka di serveFile.
            stream = try { openNoFollowInput(file) } catch (_: Exception) { return notFound() }
            if (!dirStillCanonical(parent, parentCanon)) {
                runCatching { stream.close() }
                return notFound()
            }
            // Total dari FD yang dibuka (issue #1044, pola #792/#815):
            // stat path bisa memberi total versi baru untuk byte versi
            // lama bila berkas ditimpa di antara open dan length().
            total = runCatching { stream.channel.size() }.getOrElse {
                runCatching { stream.close() }
                return notFound()
            }
        } else if (!item.contentUri.isNullOrEmpty()) {
            // Jalur terposisi seperti serveMedia (issue #1443): Range
            // dilayani dari offset FD, bukan skip baca-buang di atas
            // stream mentah. Tak tersedia -> jalur mentah lama di bawah.
            val positioned = openPositionedContentStream(item, session.headers["range"])
            if (positioned != null) {
                return try {
                    streamMedia(
                        name = item.fileName,
                        mime = mime,
                        input = positioned.first,
                        total = positioned.second,
                        rangeHeader = session.headers["range"],
                        download = download,
                        prepositioned = true,
                        parsedRange = positioned.third,
                        rangeParsed = true
                    )
                } catch (e: Exception) {
                    runCatching { positioned.first.close() }
                    throw e
                }
            }
            val opened = openContentUriStream(item) ?: return notFound()
            stream = opened.first
            total = opened.second
        } else {
            return notFound()
        }

        return try {
            streamMedia(
                name = item.fileName,
                mime = mime,
                input = stream,
                total = total,
                rangeHeader = session.headers["range"],
                download = download
            )
        } catch (e: Exception) {
            runCatching { stream.close() }
            throw e
        }
    }

    fun createPartialStreamUrl(itemId: String): String {
        val expiresAt = System.currentTimeMillis() + PARTIAL_STREAM_TTL_MS
        val secret = partialStreamSecret()
        val token = ServerSecurity.createPartialToken(itemId, expiresAt, secret)
        return "/stream_part/$itemId?token=$token&expires=$expiresAt"
    }

    private fun partialStreamSecret(): String =
        StoragePrefs.partialStreamSecret(context)

    /** Buka .part untuk pratinjau HANYA bila lolos dua lapis (issue #1945):
     *  (1) kanonik + root FS seperti `serveFile`/`serveShare` — symlink
     *  di komponen mana pun yang menunjuk ke luar root ditolak; (2)
     *  bukaan atomik [openNoFollowInput] (`O_RDONLY|O_NOFOLLOW`) — symlink
     *  komponen akhir ke target mana pun (termasuk di dalam root) membuat
     *  open gagal (`ELOOP`), menutup jendela cek-lalu-buka antara vonis
     *  kanonik dan `FileInputStream` polos. Pola yang sama kini dipakai
     *  juga di `serveFile`/`serveShare` (issue #2003) — dulu jendela itu
     *  masih ada di sana (pola #1892/#1942). Null = tak ada /
     *  bukan berkas / di luar root / symlink — pemanggil menjawab 404.
     *  Lokasi .part yang sah selalu di dalam root saat ini: folder
     *  unduhan internal atau folder tujuan yang lolos
     *  `isRemoteDestinationAllowed` saat item dibuat — jadi penolakan
     *  di sini fail-closed, bukan regresi pratinjau; folder tujuan
     *  yang root-nya menyusut (folder teks diganti / akses penuh
     *  dicabut) ikut tertutup seperti #1944. */
    private fun openAllowedPartial(file: File): FileInputStream? {
        val canon = runCatching { file.canonicalPath }.getOrNull()
        if (!file.isFile || canon == null || !isFsPathAllowed(canon)) return null
        // Jendela penukaran induk (issue #2078, pola serveFile):
        // kanonikal induk ditangkap sebelum open, diverifikasi ulang
        // sesudah open — penukaran sebelum open tertangkap, penukaran
        // sesudah open tak berpengaruh karena stream terikat ke fd.
        val parent = file.parentFile ?: return null
        // (issue #2265) Dari canon yang sudah dinilai, bukan tangkapan ulang.
        val parentCanon = File(canon).parent ?: return null
        val stream = runCatching { openNoFollowInput(file) }.getOrNull() ?: return null
        if (!dirStillCanonical(parent, parentCanon)) {
            runCatching { stream.close() }
            return null
        }
        return stream
    }

    private fun servePartial(session: IHTTPSession): Response {
        val id = session.uri.removePrefix("/stream_part/")
        // Token hanya pernah diterbitkan untuk pemutar di perangkat ini
        // (URL 127.0.0.1 — issue #1586): tolak
        // dari LAN SEBELUM cek token, supaya token yang bocor ke
        // histori/share tak bisa dipakai perangkat lain — dan penyerang
        // LAN tak mendapat oracle valid/tidaknya token.
        val ip = session.remoteIpAddress.ifEmpty { "unknown" }
        if (!ServerSecurity.isLoopbackAddress(ip)) return notFound()
        val now = System.currentTimeMillis()
        val secret = partialStreamSecret()
        val token = session.param("token").orEmpty()
        if (!ServerSecurity.isPartialTokenValid(token, id, now, secret)) return notFound()
        val item = App.engine.items.value.find { it.id == id } ?: return notFound()
        if (item.state == DownloadState.COMPLETED) return notFound()
        // Lokasi .part dari resolver yang sama dengan engine (fitur
        // .part folder tujuan): partial tak lagi selalu di internal.
        val saver = FileSaver(context)
        // Stream file parsial (.part) yang masih berjalan; dukung Range biar
        // player eksternal bisa memutar progresif dan seek dalam batas terunduh.
        val mime = MimeTypes.forFile(item.fileName)
        if (item.segments.isNotEmpty()) {
            // Sejak issue #1427 unduhan segmen menulis SATU berkas .part
            // terpadu pra-alokasi, jadi perakitan berkas per-segmen di
            // bawah tak pernah menemukan apa pun dan endpoint ini selalu
            // 404 (issue #1459). Layani berkas terpadu seperti cabang
            // non-segmen, tetapi total yang diumumkan DIBATASI ke awalan
            // terunduh yang kontinu menurut catatan segmen: byte
            // sesudah awalan itu adalah nol pra-alokasi / segmen yang
            // melompat — menyajikannya berarti korupsi senyap ke player.
            val unified = saver.partialFile(item)
            if (unified.isFile) {
                // Total dari FD yang dibuka (pola #792 cabang non-segmen:
                // snapshot satu inode), lalu dijepit ke awalan terunduh.
                // (issue #1945) Bukaan lewat openAllowedPartial: symlink
                // .part ke luar root / ke target mana pun ditolak (404),
                // bukan disajikan ke pemutar.
                val raw = openAllowedPartial(unified) ?: return notFound()
                val fdSize = runCatching { raw.channel.size() }.getOrElse {
                    runCatching { raw.close() }
                    return notFound()
                }
                val total = minOf(downloadedPrefixLength(item.segments), fdSize)
                if (total <= 0) {
                    runCatching { raw.close() }
                    return notFound()
                }
                return streamMedia(
                    name = item.fileName,
                    mime = mime,
                    input = LimitedInputStream(raw, total),
                    total = total,
                    rangeHeader = session.headers["range"],
                    download = false
                )
            }
            // Fallback warisan pra-#1427 (unduhan lama yang belum start
            // ulang): gabungkan potongan per-segmen yang sudah terunduh
            // secara berurutan agar tetap bisa distream (Range relatif
            // ke gabungan).
            // Ambil hanya prefix kontinu dari indeks 0: segmen yang belum
            // mulai (gap) membuat gabungan tak-kontinu sehingga Range dihitung
            // dari total yang salah dan player menerima byte korup.
            val parts = mutableListOf<File>()
            for (seg in item.segments.sortedBy { it.index }) {
                val part = saver.partialFile(item, seg.index)
                if (!part.isFile) break
                parts.add(part)
            }
            if (parts.isEmpty()) return notFound()
            // (issue #1945) Tiap potongan dibuka dulu lewat
            // openAllowedPartial (kanonik + root + O_NOFOLLOW atomik),
            // lalu dirangkai dari stream yang sudah dibuka — konstruktor
            // ChainInputStream(List<File>) membuka sendiri dengan
            // FileInputStream polos dan akan mengikuti symlink yang
            // ditanam di antara cek isFile dan bukaan. Potongan yang
            // ditolak menutup stream yang sudah dibuka lalu 404.
            val opened = mutableListOf<FileInputStream>()
            for (part in parts) {
                val stream = openAllowedPartial(part)
                if (stream == null) {
                    opened.forEach { runCatching { it.close() } }
                    return notFound()
                }
                opened.add(stream)
            }
            // Total diambil dari snapshot stream yang sama (#232): stream
            // membekukan segmen saat dibuka, jadi total yang diumumkan dan
            // byte yang mengalir selalu dari versi yang sama.
            val chain = runCatching { ChainInputStream.fromOpenedStreams(opened) }.getOrNull()
            if (chain == null) {
                opened.forEach { runCatching { it.close() } }
                return notFound()
            }
            return streamMedia(
                name = item.fileName,
                mime = mime,
                input = chain,
                total = chain.totalLength,
                rangeHeader = session.headers["range"],
                download = false
            )
        }
        val partial = saver.partialFile(item)
        // (issue #1945) Tanpa cek exists/isFile terpisah: openAllowedPartial
        // menolak berkas tak ada, symlink .part, dan target di luar root
        // — FileInputStream(partial) polos sebelumnya menyajikan isi
        // target symlink ke pemutar lokal.
        val input = openAllowedPartial(partial) ?: return notFound()
        // Total dibaca dari FD yang dibuka, bukan path hidup (issue #792,
        // pola snapshot #232 di cabang segmen): reset unduhan (ETag
        // berubah) mengganti .part dengan inode baru di tengah request —
        // partial.length() dari path bisa mengumumkan panjang berkas baru
        // sementara FD mengalirkan inode lama, sehingga Content-Length
        // tak terpenuhi dan pemutar klien menggantung sampai timeout.
        val total = runCatching { input.channel.size() }.getOrElse {
            runCatching { input.close() }
            return notFound()
        }
        return streamMedia(
            name = item.fileName,
            mime = mime,
            input = input,
            total = total,
            rangeHeader = session.headers["range"],
            download = false
        )
    }

    private fun serveThumb(session: IHTTPSession): Response {
        val token = session.param("token").orEmpty()
        if (token.isEmpty()) return notFound()
        val raw = MediaLibrary.decodeToken(token, StoragePrefs.serverSessionSecret(context)) ?: return notFound()
        return safeRun("serveThumb") {
            // Stream DIBUKA di dalam kunci per-thumbnail (issue #1649):
            // getOrCreateThumb melepas kunci saat mengembalikan File,
            // sehingga pembersih thumbnail bisa menghapus berkas tepat
            // sebelum FileInputStream dibuka -> 404 sesaat. withThumbFile
            // membuka stream + membaca ukuran FD di dalam kunci yang sama
            // dengan cek/generate cache, dan cleanupOldThumbs menghapus
            // di bawah kunci yang sama — hapus-vs-buka terserialisasi:
            // hapus dulu -> generate ulang di dalam kunci; buka dulu ->
            // FD sudah terbuka dan hapus nama berkas tak mengganggu
            // stream yang sedang mengalir.
            val opened = withThumbFile(context, raw, ::isFsPathAllowed, ::isMediaUriAllowed) { thumb ->
                // Total dari FD yang dibuka (issue #1385, pola #792/#815/
                // #1044 di jalur serve lain): thumb.length() adalah stat
                // path terpisah dari stream yang disajikan — berkas yang
                // ditimpa di antara keduanya membuat Content-Length tak
                // cocok dengan byte yang mengalir. Gagal baca ukuran FD:
                // tutup stream, jawab 404.
                runCatching { FileInputStream(thumb) }.getOrNull()?.let { input ->
                    val total = runCatching { input.channel.size() }.getOrDefault(-1L)
                    if (total < 0) {
                        runCatching { input.close() }
                        null
                    } else {
                        // Penanda placeholder dinilai dari berkas yang
                        // benar-benar dibuka (issue #2805) agar header
                        // cache di bawah tak menyamakan placeholder
                        // dengan thumbnail asli.
                        Triple(input, total, isThumbPlaceholderFile(thumb))
                    }
                }
            }
            if (opened == null) {
                notFound()
            } else {
                val (input, total, isPlaceholder) = opened
                newFixedLengthResponse(
                    Response.Status.OK,
                    "image/jpeg",
                    input,
                    total
                    // max-age pendek (issue #755): URL thumbnail adalah
                    // fungsi murni path, jadi cache peramban 24 jam
                    // mengalahkan invalidasi sisi server (#399/#735) saat
                    // berkas di path yang sama diganti isinya — galeri
                    // menampilkan thumbnail lama sampai sehari. 300 detik
                    // tetap menghemat request dalam satu sesi telusur.
                    // private, bukan public (issue #2747): endpoint
                    // ber-PIN, jadi cache bersama/proksi LAN tak boleh
                    // menyimpan salinannya melewati logout/rotasi.
                    // Placeholder no-store (issue #2805) supaya
                    // request berikut mengulang decode aslinya.
                    ).also {
                        it.addHeader("Cache-Control", thumbCacheControl(isPlaceholder))
                    }
            }
        } ?: notFound()
    }





    private data class MediaMeta(val name: String, val mime: String?)


    /** Nama/MIME media stabil dalam sesi pemutaran; cache pendek menghindari
     *  query ContentResolver/DocumentFile pada setiap permintaan HTTP 206. */
    private fun cachedMediaMeta(raw: String): MediaMeta {
        val now = System.currentTimeMillis()
        mediaMetaCache[raw]?.let { (at, meta) ->
            if (now - at < MEDIA_META_TTL_MS) return meta
            mediaMetaCache.remove(raw)
        }
        val meta = when {
            raw.startsWith("f:") -> {
                val file = File(raw.substring(2))
                MediaMeta(file.name, null)
            }
            raw.startsWith("u:") -> {
                val uri = raw.substring(2).toUri()
                val resolver = context.contentResolver
                val name = runCatching {
                    resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                        ?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
                }.getOrNull()
                MediaMeta(name ?: "media", runCatching { resolver.getType(uri) }.getOrNull())
            }
            else -> MediaMeta("media", null)
        }
        if (mediaMetaCache.size > MEDIA_META_CACHE_MAX) {
            // Iterator ConcurrentHashMap tak dukung remove (UnsupportedOperationException):
            // hapus lewat snapshot kunci agar eviksi tak melempar 500.
            val toRemove = mediaMetaCache.size / 2
            var removed = 0
            for (key in mediaMetaCache.keys.toList()) {
                if (removed >= toRemove) break
                if (mediaMetaCache.remove(key) != null) removed++
            }
        }
        mediaMetaCache[raw] = now to meta
        return meta
    }

    private fun serveMedia(session: IHTTPSession): Response {
        val token = session.param("token").orEmpty()
        if (token.isEmpty()) return notFound()
        val raw = MediaLibrary.decodeToken(token, StoragePrefs.serverSessionSecret(context)) ?: return notFound()
        val download = session.param("dl") == "1"
        val rangeHeader = session.headers["range"]
        val total: Long
        when {
            raw.startsWith("f:") -> {
                val file = File(raw.substring(2))
                val canon = runCatching { file.canonicalPath }.getOrNull()
                if (!file.isFile || canon == null || !isFsPathAllowed(canon)) return notFound()
                // Kanonikal induk tepercaya (issue #2078, pola serveFile):
                // isFsPathAllowed meng-kanonikkan di dalam
                // isPathAllowedFast, tetapi induk yang ditukar symlink
                // sesudah vonis itu tetap diikuti open — tangkap
                // kanonikal induk sebelum open, verifikasi ulang
                // sesudah open.
                val parent = file.parentFile
                // (issue #2265) Dari canon yang sudah dinilai.
                val parentCanon = File(canon).parent ?: return notFound()
                // Total dari FD yang dibuka (issue #815, pola #792):
                // stat path lebih dulu bisa memberi total versi lama
                // untuk byte versi baru bila berkas ditimpa di antara
                // stat dan open — berkas galeri bisa sedang ditulis
                // aplikasi lain, tak seperti berkas unduhan COMPLETED.
                // Open-nya sendiri terbungkus (issue #827): terhapus di
                // antara cek isFile dan open = 404, bukan 500.
                // Bukaan atomik tanpa-follow (issue #2033, pola #2003/#1945):
                // symlink yang ditanam pada komponen akhir di antara vonis
                // kanonik (isFsPathAllowed meng-kanonikkan di dalam
                // isPathAllowedFast) dan open membuat open gagal (ELOOP),
                // bukan menyajikan isi target luar root ke remote seperti
                // FileInputStream polos — menutup jendela cek-lalu-buka
                // di serveMedia, saudara serveFile/serveShare #2003.
                val stream = try { openNoFollowInput(file) } catch (_: Exception) { return notFound() }
                if (!dirStillCanonical(parent, parentCanon)) {
                    runCatching { stream.close() }
                    return notFound()
                }
                total = try {
                    stream.channel.size()
                } catch (_: Exception) {
                    runCatching { stream.close() }
                    return notFound()
                }
                val range = parseRange(rangeHeader, total)
                val seekTo = range?.first ?: 0L
                if (seekTo > 0) {
                    val positioned = runCatching { stream.channel.position(seekTo); true }.getOrDefault(false)
                    if (!positioned) {
                        runCatching { stream.close() }
                        return newFixedLengthResponse(
                            Response.Status.INTERNAL_ERROR,
                            "text/plain; charset=utf-8",
                            "Streaming error"
                        )
                    }
                }
                val meta = cachedMediaMeta(raw)
                return try {
                    streamMedia(
                        name = meta.name,
                        mime = meta.mime ?: MimeTypes.forFile(meta.name),
                        input = stream,
                        total = total,
                        rangeHeader = rangeHeader,
                        download = download,
                        prepositioned = true,
                        // Hasil parse di atas diteruskan (issue #1381):
                        // streamMedia tak mem-parse ulang header yang sama.
                        parsedRange = range,
                        rangeParsed = true
                    )
                } catch (e: Exception) {
                    runCatching { stream.close() }
                    throw e
                }
            }
            raw.startsWith("u:") -> {
                val uri = raw.substring(2).toUri()
                if (!isMediaUriAllowed(uri)) return notFound()
                // AFD melempar untuk URI basi (berkas dihapus di luar
                // app), bukan mengembalikan null (issue #1744): bungkus
                // seperti openContentUriStream agar jadi 404, bukan 500.
                val descriptor = runCatching {
                    context.contentResolver.openAssetFileDescriptor(uri, "r")
                }.getOrNull() ?: return notFound()
                total = descriptor.length
                val range = parseRange(rangeHeader, total)
                // Konstruktor bisa melempar sebelum stream terpegang (fd tak
                // valid): descriptor yang sudah terbuka wajib ditutup di sini.
                val stream = try {
                    PositionedAssetInputStream(descriptor, range?.first ?: 0L)
                } catch (e: Exception) {
                    runCatching { descriptor.close() }
                    throw e
                }
                val meta = cachedMediaMeta(raw)
                return try {
                    streamMedia(
                        name = meta.name,
                        mime = meta.mime ?: MimeTypes.forFile(meta.name),
                        input = stream,
                        total = total,
                        rangeHeader = rangeHeader,
                        download = download,
                        prepositioned = true,
                        // Hasil parse di atas diteruskan (issue #1381):
                        // streamMedia tak mem-parse ulang header yang sama.
                        parsedRange = range,
                        rangeParsed = true
                    )
                } catch (e: Exception) {
                    runCatching { stream.close() }
                    throw e
                }
            }
            else -> return notFound()
        }
    }

    private fun galleryJson(session: IHTTPSession): Response {
        val q = session.param("q")?.trim()?.lowercase(java.util.Locale.ROOT).orEmpty()
        val type = session.param("type")?.trim().orEmpty()
        // Penampil foto sudah dihapus; permintaan foto tidak perlu menyentuh disk.
        if (type == "image") {
            return jsonResponse(
                JSONObject().put("items", JSONArray()).put("hasMore", false).put("total", 0)
            )
        }
        // Helper murni di ServerSecurity agar clamp/batas tak diduplikasi antar endpoint.
        // Batas atas: page Int raksasa membuat page*SIZE overflow (negatif)
        // sehingga halaman pertama terbalas dengan hasMore/total yang salah.
        val page = ServerSecurity.clampGalleryPage(session.param("page"))
            .coerceAtMost(MediaLibrary.GALLERY_MAX_ENTRIES)
        val start = page * GALLERY_PAGE_SIZE
        val pageEnd = start + GALLERY_PAGE_SIZE
        // Scanner sudah video-only; type=video bukan filter tambahan. Pencarian
        // nama tetap memakai batas penuh supaya jumlah hasil dan hasMore akurat.
        val scanLimit = ServerSecurity.galleryScanLimit(
            page, GALLERY_PAGE_SIZE, MediaLibrary.GALLERY_MAX_ENTRIES, q.isNotEmpty()
        )
        val arr = JSONArray()
        var extracted = 0
        // Durasi baru yang BENAR-BENAR tercache pada request ini
        // (issue #1386): penentu saveAsync di akhir — bukan jumlah
        // percobaan probe.
        var newCachedDurations = 0
        var matched = 0
        var pageCount = 0
        // Anggaran probe durasi bersama seluruh request (issue #783):
        // item yang probenya tak kebagian anggaran dilewati tanpa dicatat
        // gagal, agar throttle shouldProbe tak menghukum berkas sehat.
        val probeDeadline = System.nanoTime() + GALLERY_PROBE_BUDGET_MS * 1_000_000L
        val scan = scannedGallery(scanLimit)
        for (e in scan.items) {
            if (q.isNotEmpty() && e.name.indexOf(q, ignoreCase = true) < 0) continue
            if (matched >= start && matched < pageEnd) {
                val o = JSONObject()
                    .put("name", e.name)
                    .put("size", e.size)
                    .put("modified", e.modified)
                    .put("isVideo", true)
                    .put("token", e.token)
                if (!e.isPartial) {
                    // Kunci cache bercap ubah (#417): berkas yang diganti
                    // di luar aplikasi pada path yang sama tak mewarisi
                    // durasi lama. probeDurationMs tetap menerima token
                    // polos (ia mengurai token menjadi path/URI).
                    val dKey = ServerVideoDurations.keyFor(e.token, e.modified, e.size)
                    var d = videoDurations.of(dKey)
                    if (d <= 0 && e.durationMs > 0) d = e.durationMs
                    if (d <= 0 && extracted < 20 && System.nanoTime() < probeDeadline && videoDurations.shouldProbe(dKey)) {
                        // Generasi ditangkap SEBELUM probe lambat:
                        // invalidate yang mendarat di tengah probe
                        // membuat hasil ini basi — jangan tulis lagi
                        // ke cache, lihat #326. Tampilan request ini tetap
                        // memakai d apa adanya.
                        val gen = videoDurations.currentGeneration()
                        // null = tak bisa disimpulkan (#809): jangan
                        // catat gagal — throttle 10 menit hanya untuk
                        // probe yang benar-benar berjalan dan gagal.
                        val probed = probeGalleryDuration(e.token, probeDeadline)
                        if (probed != null) {
                            // Hanya probe yang menyimpulkan yang memakan
                            // jatah extracted (issue #1386): hasil null
                            // (tak bisa disimpulkan, #809) dulu ikut
                            // menghitung sehingga jatah 20 cepat habis
                            // oleh probe yang tak menghasilkan apa pun,
                            // dan extracted>0 memicu saveAsync walau tak
                            // ada durasi baru yang tercache.
                            extracted++
                            if (probed > 0) {
                                d = probed
                                if (videoDurations.cacheDurationIfCurrent(dKey, probed, gen)) {
                                    newCachedDurations++
                                }
                            } else {
                                videoDurations.recordProbeFailureIfCurrent(dKey, gen)
                            }
                        }
                    }
                    o.put("durationMs", d)
                }
                arr.put(o)
                pageCount++
            }
            matched++
        }
        // Async (issue #817): tulis disk cache durasi tak menahan respons.
        // Hanya bila request ini sungguh mencache durasi baru (issue
        // #1386): probe gagal/null tak mengubah cache disk, jadi
        // menulis ulang berkas cache-nya mubazir.
        if (newCachedDurations > 0) videoDurations.saveAsync()
        // Filter nama (param legacy q): matched = hitungan yang cocok, bukan
        // hitungan scan — bandingkan dengan pageEnd agar halaman terakhir hasil
        // filter tak mengklaim hasMore lalu memicu fetch halaman kosong sia-sia.
        val hasMore = pageCount >= GALLERY_PAGE_SIZE &&
            (if (q.isNotEmpty()) matched > pageEnd
             else matched < scan.total || scan.items.size < scan.total)
        return jsonResponse(
            JSONObject()
                .put("items", arr)
                .put("hasMore", hasMore)
                .put("total", if (q.isNotEmpty()) matched else scan.total)
        )
    }

    /** Galeri berubah (hapus/upload/pindah media) — buang snapshot 15 detik
     *  supaya request berikutnya langsung scan ulang, tidak tampil basi.
     *  internal (issue #558): penyelesaian unduhan di engine ikut
     *  membuang snapshot ini lewat App.invalidateServerDownloadCaches. */
    internal fun invalidateGalleryCache() {
        synchronized(galleryCacheLock) {
            galleryCacheGeneration++
            galleryCache = null
        }
    }

    /** Bagian invalidasi cache dari invalidateAfterPublish (issue #660):
     *  galeri + listing media + ZIP (ZIP terarah sejak issue #668).
     *  Penyelesaian unduhan biasa di engine
     *  ikut membuangnya lewat App.invalidateServerDownloadCaches — dulu
     *  publishItem hanya membuang galeri (#558), jadi berkas unduhan yang
     *  baru selesai tak muncul di listing media (TTL 15 dtk) dan ZIP
     *  folder (TTL 60 dtk) sampai cache menua sendiri. */
    internal fun invalidateDownloadCachesFor(publishedFilePath: String?) {
        invalidateGalleryCache()
        fsMediaCache.clear()
        invalidateZipCacheFor(publishedFilePath)
    }

    /** Buang entri ZIP folder berkas terbit dan leluhurnya saja (issue
     *  #668): kunci cache berbentuk "fs:" + raw dan raw berkas biasa
     *  adalah "f:" + path absolut folder (lihat fsZip), jadi folder ZIP
     *  bisa dibandingkan langsung dengan folder berkas terbit. Kunci
     *  "m:" (MediaStore) raw-nya URI media, bukan folder — tak disentuh
     *  jalur terarah ini; terbitan MediaStore sendiri ber-path null dan
     *  jatuh ke invalidasi global. */
    private fun invalidateZipCacheFor(publishedFilePath: String?) {
        // Memo cap ikut dibuang seperti di invalidasi global (issue
        // #974): memo tak mengenal cakupan folder, jadi dibersihkan
        // utuh — biayanya hanya hitung ulang cap berikutnya.
        clearZipStampMemo()
        // Bandingkan dalam ejaan KANONIK di kedua sisi: kunci cache sudah
        // kanonik sejak #675, jadi path terbit pun dikanonikkan di sini —
        // folder ketikan alias (mis. /sdcard/... sebagai alias
        // /storage/emulated/0/...) kalau tidak tak pernah cocok dengan
        // kuncinya dan ZIP folder itu lolos terbuang (issue #681).
        val canonPath = publishedFilePath?.let {
            runCatching { File(it).canonicalPath }.getOrNull() ?: it
        }
        val dir = canonPath?.let { File(it).parentFile?.absolutePath }
        if (dir == null) {
            invalidateZipCache()
            return
        }
        val doomed = zipCache.entries.filter { (key, _) ->
            // Potong segmen cap sumber #961 di ekor kunci sebelum
            // sisa kunci ditafsirkan sebagai path. Wajib kemunculan
            // TERAKHIR (issue #1745): nama folder sendiri bisa memuat
            // rangkaian "|s:", dan substringBefore biasa memotong di
            // tengah path sehingga folder itu tak pernah cocok dan
            // ZIP-nya lolos terbuang. Cap selalu numerik/hash (tak
            // pernah memuat "|s:"), jadi pemisah sejati adalah
            // kemunculan terakhir.
            val raw = key.removePrefix("fs:").substringBeforeLast("|s:")
            if (!raw.startsWith(FS_PREFIX)) return@filter false
            val folder = raw.removePrefix(FS_PREFIX).trimEnd('/')
            // folder == publishedFilePath menangkap ZIP SATU-BERKAS: kunci
            // ZIP berkas adalah path berkas itu sendiri, yang tak pernah
            // sama dengan folder induknya (issue #675).
            folder.isNotEmpty() && (folder == dir || folder == canonPath ||
                dir.startsWith("$folder/"))
        }
        doomed.forEach { (key, entry) ->
            // CAS (remove berkunci nilai): berkas hanya dihapus bila entri
            // di map masih entri dari potret ini. remove tanpa syarat bisa
            // membuang entri SEGAR yang baru dibangun ulang zipCached di
            // sela invalidasi dan mengyatimkan berkas barunya (issue #676).
            if (zipCache.remove(key, entry)) {
                runCatching { entry.second.delete() }
            }
        }
    }

    /** Hapus cache MediaStore setelah perubahan file; cache kecil dan event
     *  jarang, sementara pemetaan path fisik ke key relatif rawan salah.
     *  Cache durasi video ikut dibuang lewat corong yang sama (#325):
     *  token durasi diturunkan dari path, jadi mutasi apa pun yang
     *  mengubah isi di suatu path (hapus/rename/pindah/aksi media —
     *  semua jalurnya lewat sini) membuat durasi tersimpan untuk path
     *  itu basi; dulu hanya jalur terbit yang menginvalidasinya,
     *  sehingga video pengganti di path yang sama menampilkan durasi
     *  video lama selamanya. */
    private fun invalidateFsMediaCache() {
        fsMediaCache.clear()
        // Statistik subtree ikut dibuang (issue #586): corong ini adalah
        // titik invalidasi semua mutasi File Manager, tetapi fsStatsCache
        // dulu hanya menua lewat TTL 10 dtk/prune 60 dtk sehingga listing
        // induk dan penjaga ukuran ZIP membaca jumlah/ukuran basi
        // sesudah hapus/pindah folder.
        fsStatsCache.clear()
        invalidateZipCache()
        videoDurations.invalidate()
    }

    /** Invalidate fsRoots cache saat settings berubah. */
    fun invalidateFsRootsCache() {
        // Memo cap ikut dibuang (issue #986): corong ini membuang
        // seluruh zipCache (blok CAS di bawah) dan merupakan
        // satu-satunya invalidasi ZIP dari DownloadEngine.move() —
        // tanpa ini rantai salah-saji #974 hidup lagi lewat jalur
        // pindah berkas native.
        clearZipStampMemo()
        // (issue #2004) Keempat field cache root dikosongkan di bawah
        // fsRootsLock yang sama dengan rebuild — invalidasi tak lagi
        // bisa menyelinap di tengah rebuild dan membuat penanda
        // akses-penuh hilang. Kerja turunan (listing/galeri/ZIP) tetap
        // di luar kunci supaya penghapusan berkas tak menahan rebuild.
        synchronized(fsRootsLock) {
            cachedFsRoots = null
            cachedFsRootsCanonical = null
            cachedFsRootsFullAccess = null
            cachedFsRootsBuiltAtMs = 0L
        }
        fsFileListingCache = null
        fsMediaCache.clear()
        invalidateGalleryCache()
        synchronized(zipEvictionLock) {
            // Per entri dengan CAS seperti invalidateZipCache (#676):
            // zipCached memasang entri di bawah kunci strip per-key, bukan
            // kunci eviksi ini, jadi clear() menyeluruh bisa membuang entri
            // segar yang terpasang di sela-sela dan mengyatimkan berkasnya
            // (issue #682).
            zipCache.entries.toList().forEach { (key, entry) ->
                if (zipCache.remove(key, entry)) {
                    runCatching { entry.second.delete() }
                }
            }
        }
    }

    /** Buang cache root FS hanya bila akses penuh yang berlaku kini
     *  berbeda dari yang dipakai saat cache dibangun (issue #1887):
     *  dipanggil onResume MainActivity & SettingsActivity — pencabutan
     *  (atau pemberian diam-diam) izin sistem di luar aplikasi tak
     *  melewati syncFullAccessAfterGrant, jadi tanpa ini root basi
     *  tetap tersaji sampai ada perubahan settings lain. Tanpa
     *  perubahan, cache (termasuk ZIP) tak disentuh. */
    fun invalidateFsRootsCacheIfFullAccessChanged() {
        // (issue #2004) Baca penanda + bandingkan di bawah fsRootsLock:
        // tanpa ini rebuild yang berjalan di antara pembacaan dan
        // invalidasi bisa membuat vonis basi. Invalidasi sendiri
        // dijalankan di luar kunci supaya kerja turunan (penghapusan
        // berkas ZIP) tak menahan rebuild; yang dijaga atomik di sini
        // hanyalah vonis berubah/tidak — bila berubah, invalidasi
        // tetap jalan walau rebuild sempat menyela.
        val changed = synchronized(fsRootsLock) {
            val built = cachedFsRootsFullAccess ?: return
            built != Permissions.hasFullAccess(context)
        }
        if (changed) invalidateFsRootsCache()
    }

    /** Invalidate statusObject cache saat port/readOnly berubah. */
    fun invalidateStatusCache() {
        cachedStatusJson = null
    }

    private fun scannedGallery(maxEntries: Int): MediaLibrary.MediaScanResult {
        // Jam monotonik seperti MediaLibrary: lompatan jam dinding (NTP/zona)
        // tak boleh membuat cache 15 dtk basi lama atau refresh prematur.
        val now = android.os.SystemClock.elapsedRealtime()
        val folders = StoragePrefs.getGalleryFolders(context)
        val cached = galleryCache
        if (cached != null && cached.second == folders &&
            MediaLibrary.scanCacheUsable(
                now - cached.first, GALLERY_SCAN_TTL_MS,
                cached.third.items.size, cached.third.total, maxEntries
            )
        ) return cached.third
        val (generation, scanSeq) = synchronized(galleryCacheLock) {
            galleryCacheGeneration to ++galleryScanSeq
        }
        val result = MediaLibrary.scan(context, maxEntries = maxEntries, selectedFolders = folders)
        // Pasang hanya bila tak ada invalidasi selama scan berjalan
        // (issue #2679) dan tak ada scan yang mulai lebih baru
        // sudah terpasang (issue #2745); hasil tetap dikembalikan
        // ke pemanggil ini. Cap TTL memakai waktu pasang, bukan
        // waktu mulai scan, agar cache tak lahir sudah tua
        // sebanding lama scan.
        synchronized(galleryCacheLock) {
            if (generation == galleryCacheGeneration && scanSeq > galleryCacheScanSeq) {
                galleryCacheScanSeq = scanSeq
                galleryCache = Triple(
                    android.os.SystemClock.elapsedRealtime(), folders, result
                )
            }
        }
        // Diagnostik galeri kosong (throttle 5 menit): bedakan "filter tidak
        // cocok" (folder salah/mismatch path) vs "storage kosong/tanpa izin"
        // (permission Android 5-9) supaya penyebabnya langsung terlihat.
        if (result.items.isEmpty()) {
            val t = System.currentTimeMillis()
            if (t - lastGalleryEmptyLog > 300_000L) {
                lastGalleryEmptyLog = t
                val storageOk = if (Build.VERSION.SDK_INT >= 23) {
                    ContextCompat.checkSelfPermission(
                        context, Manifest.permission.WRITE_EXTERNAL_STORAGE
                    ) == PackageManager.PERMISSION_GRANTED
                } else {
                    true
                }
                if (folders.isNotEmpty()) {
                    App.logEvent(
                        "GALLERY FILTER EMPTY: folders=${folders.joinToString("|")}, storagePermission=$storageOk"
                    )
                } else {
                    App.logEvent("GALLERY EMPTY (no filter): storagePermission=$storageOk")
                }
            }
        }
        return result
    }

    // ---------- File manager ----------

    private fun fsList(session: IHTTPSession): Response {
        val raw = session.param("path").orEmpty()
        val offset = (session.param("offset")?.toIntOrNull() ?: 0).coerceAtLeast(0)
        val limit = (session.param("limit")?.toIntOrNull() ?: FS_PAGE_SIZE)
            .coerceIn(1, FS_PAGE_MAX)
        // Paginasi kursor (keyset): klien boleh mengirim nama entri terakhir
        // halaman sebelumnya; offset posisional tetap didukung untuk klien
        // lama. Kursor menang bila keduanya ada (issue #169).
        val after = session.param("after")
        val afterDir = session.param("afterDir") == "1"
        return when {
            raw.isEmpty() -> fsRoots()
            raw.startsWith(MS_PREFIX) -> fsListMedia(raw.removePrefix(MS_PREFIX), offset, limit)
            else -> fsListFiles(raw.removePrefix(FS_PREFIX), offset, limit, after, afterDir)
        }
    }

    private fun fsRoots(): Response {
        val items = JSONArray()
        fun add(name: String, path: String) {
            val obj = JSONObject()
                .put("name", name)
                .put("path", path)
                .put("kind", "dir")
            // Kapasitas media untuk kartu root di remote web (total & bebas).
            val realPath = path.removePrefix(FS_PREFIX)
            runCatching {
                val stat = android.os.StatFs(realPath)
                obj.put("totalBytes", stat.totalBytes)
                obj.put("freeBytes", stat.availableBytes)
            }
            items.put(obj)
        }
        // Root file manager hanya menampilkan folder yang diatur di Pengaturan:
        // folder tujuan (Folder teks) + folder tambahan. Folder aplikasi dan
        // folder standar device tidak lagi ditampilkan biar bersih.
        var any = false
        // Validasi ulang saat dipakai (issue #1995, sama seperti #1918
        // untuk Extra folder): folder teks dinilai ulang lewat
        // serveTextFolder terhadap akses penuh yang berlaku — akar
        // volume yang tersimpan saat akses penuh aktif hilang dari
        // kartu root begitu akses itu mati, tanpa menghapus nilai
        // tersimpan. Sebelumnya folder teks ditelan mentah (hanya
        // isDirectory), jadi kartu root-nya tetap tampil.
        ServerSecurity.serveTextFolder(
            StoragePrefs.getTextFolder(context),
            Permissions.hasFullAccess(context)
        )?.let { f ->
            if (f.isDirectory) {
                add(f.name, FS_PREFIX + f.absolutePath)
                any = true
            }
        }
        // Validasi ulang saat dipakai (issue #1918, sama seperti #1887):
        // Extra folder dinilai ulang lewat serveExtraFolders terhadap
        // akses penuh yang berlaku — akar volume yang tersimpan saat
        // akses penuh aktif hilang dari kartu root begitu akses itu
        // mati, tanpa menghapus baris tersimpan.
        ServerSecurity.serveExtraFolders(
            StoragePrefs.getExtraFolders(context),
            Permissions.hasFullAccess(context)
        ).forEach { f ->
            if (f.isDirectory) {
                add(f.name, FS_PREFIX + f.absolutePath)
                any = true
            }
        }
        // Fallback kalau belum ada folder diatur: tampilkan folder Download
        // bawaan hanya bila benar-benar bisa dilayani (issue #1946).
        // Download publik hanya menjadi root yang diizinkan di API < 29,
        // atau bila akses penuh aktif (di bawah /storage/emulated/0);
        // di API 29+ tanpa akses penuh kartu ini dulu tampil lengkap
        // dengan total/free bytes tetapi fsListFiles mengembalikan daftar
        // kosong karena path itu bukan root yang diizinkan dan bukan
        // induk browse-only. Vonisnya memakai sumber kebenaran yang
        // sama dengan penegakan (isFsPathAllowed / isFsBrowseAncestor)
        // supaya iklan dan penegakan tak pernah berbeda lagi.
        if (!any) {
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)?.let { d ->
                if (d.isDirectory && (isFsPathAllowed(d.absolutePath) || isFsBrowseAncestor(d.absolutePath))) {
                    add(d.name, FS_PREFIX + d.absolutePath)
                }
            }
        }
        return jsonResponse(JSONObject().put("items", items))
    }

    /** Listing terurut untuk halaman aktif. Folder sangat besar tidak disimpan
     *  di cache — cukup dipakai sekali — supaya slot cache tidak menahan RAM. */
    private fun cachedDirectoryListing(path: String): Pair<Int, List<File>>? {
        val normalized = File(path).absolutePath.trimEnd('/')
        val now = System.currentTimeMillis()
        fsFileListingCache?.let { (at, listing) ->
            if (listing.path == normalized && now - at < FS_LISTING_TTL_MS) {
                return listing.total to listing.entries
            }
        }
        val dir = File(path)
        if (!dir.isDirectory) return null
        var seenEntries = 0
        val entries = runCatching {
            dir.listFiles { _, _ -> ++seenEntries <= FS_LISTING_MAX }
        }.getOrNull()
            ?.sortedWith(
                // Kelompok folder = isDirectory (bukan !isFile): harus sama
                // dengan field kind dan predikat kursor keyset, kalau tidak
                // entri bukan-berkas-bukan-folder (symlink rusak/FIFO)
                // terurut di kelompok folder tetapi tercatat berkas
                // (issue #186).
                compareBy<File> { !it.isDirectory }.thenComparator { a, b ->
                    a.name.compareTo(b.name, ignoreCase = true)
                }.thenComparator { a, b ->
                    // Pemutus seri peka huruf (issue #1169): tanpa ini
                    // pasangan nama beda kapital (Clip.mp4/clip.mp4 di
                    // FS peka huruf) urutannya tak tentu dan predikat
                    // kursor keyset tak bisa membedakan posisinya.
                    a.name.compareTo(b.name)
                }
            ) ?: return null
        if (seenEntries > FS_LISTING_MAX) {
            App.logEvent("FS LISTING TRUNCATED: $seenEntries entries over cap $FS_LISTING_MAX (#2351)")
        }
        if (entries.size <= FS_LISTING_CACHE_MAX) {
            fsFileListingCache = now to FsFileListing(normalized, entries, entries.size)
        } else {
            fsFileListingCache = null
        }
        return entries.size to entries
    }

    /** Invalidasi sesudah berkas baru terbit ke folder terlayani (dipakai
     *  finalisasi upload chunk DAN single-shot — #250 menyamakan keduanya):
     *  tanpa ini ZIP/listing/galeri basi sampai TTL. Snapshot galeri,
     *  cache listing media, dan cache ZIP tak bergantung path (issue
     *  #558, #643) sehingga terbitan MediaStore ber-filePath null pun
     *  ikut membuangnya; sisanya khusus terbitan ber-path. */
    private fun invalidateAfterPublish(filePath: String?) {
        // Cache listing media (TTL 15 dtk) tak bergantung path dan ZIP
        // (TTL 60 dtk) kini terarah ke folder terbit (issue #668),
        // jatuh ke global hanya bila path null: dulu keduanya di dalam
        // filePath?.let sehingga terbitan MediaStore tidak pernah
        // membuangnya — berkas baru tak muncul di listing folder
        // media dan ZIP folder media basi sampai TTL habis (issue #643).
        invalidateDownloadCachesFor(filePath)
        filePath?.let {
            // Statistik folder ikut dibuang (issue #611): corong ini
            // adalah finalisasi terbit upload, tetapi fsStatsCache
            // hanya dibuang corong mutasi File Manager (#586) —
            // statistik induk dan penjaga ukuran ZIP membaca angka
            // pra-upload sampai TTL 10 dtk.
            fsStatsCache.clear()
            // Hanya cache listing yang dibuang di sini (issue #668):
            // invalidateFsListingCache ikut membuang SEMUA cache ZIP,
            // padahal ZIP corong terbit ini sudah terarah di atas.
            fsFileListingCache = null
            videoDurations.invalidate()
            MediaLibrary.notifyMediaChanged(context, it)
        }
    }

    private fun invalidateFsListingCache() {
        fsFileListingCache = null
        invalidateZipCache()
    }

    private fun fsListFiles(
        path: String, offset: Int, limit: Int,
        after: String? = null, afterDir: Boolean = false
    ): Response {
        val items = JSONArray()
        val dir = File(path)
        var total = 0
        // Bila folder bukan root yang sah tetapi induk dari salah satu root
        // (mis. /storage/emulated/0 di atas folder tujuan), listing tetap
        // dibolehkan dalam mode browse-only: tanpa statistik subfolder, token,
        // dan tanpa aksi (delete/rename/move/upload tetap ditolak keamanan).
        val allowed = isFsPathAllowed(path)
        val browseOnly = !allowed && isFsBrowseAncestor(path)
        if (dir.isDirectory && (allowed || browseOnly)) {
            val listing = cachedDirectoryListing(path)
            // Mode browse-only (issue #1585): total + halaman hanya
            // berisi folder — berkas di luar root disembunyikan beserta
            // nama/ukuran/mtime-nya. Total dihitung dari entri yang
            // tampil, bukan dari listing penuh, supaya paginasi konsisten.
            val visible = ServerSecurity.visibleFsEntries(allowed, listing?.second.orEmpty())
            total = if (allowed) listing?.first ?: 0 else visible.size
            // Hanya halaman aktif yang dibangun JSON-nya; statistik subfolder
            // (itemCount/totalSize) dihitung paralel untuk halaman itu saja.
            // Kursor keyset: posisi mulai = entri pertama yang urutannya
            // SESUDAH (jenis, nama) kursor dalam urutan listing yang sama
            // (folder dulu, lalu nama abaikan huruf besar/kecil). Isi folder
            // yang berubah antar-halaman tidak lagi menggeser jendela —
            // entri tidak terlewat/terduplikasi seperti offset (issue #169).
            // Kursor yang sudah terhapus pun tetap menunjuk posisi sisip
            // yang benar. Nama beda huruf besar/kecil semata BUKAN posisi
            // yang sama (issue #1169): urutan totalnya diputuskan
            // perbandingan peka huruf sebagai pemutus seri — sama
            // seperti sortir di cachedDirectoryListing — jadi pasangan
            // Clip.mp4/clip.mp4 yang terbelah batas halaman tak ada
            // yang hilang dari semua halaman.
            val start = if (after != null) {
                visible.indexOfFirst { e ->
                    // Kelompok yang sama dengan sortir + kind: folder dulu,
                    // lalu kelompok berkas (issue #186).
                    val grupE = if (e.isDirectory) 0 else 1
                    val grupKursor = if (afterDir) 0 else 1
                    if (grupE != grupKursor) {
                        grupE > grupKursor
                    } else {
                        val cmpNama = e.name.compareTo(after, ignoreCase = true)
                        if (cmpNama != 0) {
                            cmpNama > 0
                        } else {
                            e.name.compareTo(after) > 0
                        }
                    }
                }?.let { if (it < 0) total else it } ?: 0
            } else {
                offset
            }
            val page = visible.drop(start).take(limit)
            val statFutures = if (allowed) {
                page.filter { it.isDirectory }.associateWith { f ->
                    runCatching { liveStatPool().submit<Triple<Int, Long, Boolean>> { fsStats(f.absolutePath) } }
                        .getOrNull()
                }
            } else {
                emptyMap()
            }
            // Anggaran waktu statistik berlaku untuk SELURUH halaman,
            // bukan per-folder: tanpa ini halaman berisi banyak folder
            // lambat menahan worker sampai jumlah-folder x timeout
            // walau klien sudah menyerah (issue #451). Folder yang
            // kehabisan anggaran jatuh ke triple tak-diketahui #439.
            val statDeadlineNs = System.nanoTime() +
                TimeUnit.SECONDS.toNanos(STAT_FUTURE_TIMEOUT_SEC)
            // Daftar root kanonik dipakai vonis tiap entri halaman di
            // bawah (issue #2058): dihitung sekali, bukan per entri.
            val fsRoots = canonicalFsRoots()
            try {
                page.forEach { f ->
                    val o = JSONObject()
                    o.put("name", f.name)
                    o.put("path", FS_PREFIX + f.absolutePath)
                    o.put("kind", if (f.isDirectory) "dir" else "file")
                    // Entri yang target kanoniknya di luar root (issue
                    // #2058): symlink berkas/direktori ke luar root
                    // sebelumnya mencetak length()/lastModified()
                    // target — ukuran dan mtime folder privat aplikasi
                    // lain — beserta token media (yang mati di
                    // serveMedia, tetapi tetap tak pantas dicetak).
                    // Nama/path/kind tetap tampil: nama itu berada di
                    // dalam folder yang diizinkan. Nilai 0 adalah
                    // sentinel "tak diketahui" yang sudah dipakai klien
                    // (remote.html hanya menampilkan tanggal bila
                    // modified > 0). Symlink ke DALAM root tetap
                    // mencetak metadata normal — targetnya memang isi
                    // yang diizinkan. Canonicalize yang gagal (entri
                    // terhapus di tengah listing) jatuh ke bukan
                    // pelarian: length()/lastModified() atas entri
                    // hilang sudah 0.
                    val escapesRoot = runCatching { f.canonicalFile }.getOrNull()?.let {
                        !ServerSecurity.isFsEntryMetadataAllowed(it.path, fsRoots)
                    } ?: false
                    o.put("size", if (f.isFile && !escapesRoot) f.length() else 0L)
                    o.put("modified", if (escapesRoot) 0L else f.lastModified())
                    if (f.isDirectory) {
                        val (itemCount, totalSize, sizeTruncated) = if (allowed) {
                            // Timeout/gagal mengambil statistik berarti ukuran
                            // TAK DIKETAHUI: tandai terpotong (issue #439) agar
                            // tidak menyamar sebagai folder kosong — ini celah
                            // jalur waktu dari undercount yang ditutup #415.
                            runCatching {
                                val sisaNs = statDeadlineNs - System.nanoTime()
                                if (sisaNs <= 0L) null
                                else statFutures[f]?.get(sisaNs, TimeUnit.NANOSECONDS)
                            }.getOrNull() ?: Triple(0, 0L, true)
                        } else {
                            Triple(0, 0L, false)
                        }
                        o.put("itemCount", itemCount)
                        o.put("totalSize", totalSize)
                        if (sizeTruncated) o.put("sizeTruncated", true)
                    } else if (allowed && !escapesRoot) {
                        o.put("token", MediaLibrary.tokenForPath(f.absolutePath, StoragePrefs.serverSessionSecret(context)))
                    }
                    items.put(o)
                }
            } finally {
                // Batalkan Future statistik yang belum selesai (issue #466),
                // di finally (issue #479) agar jaminan ini tak bergantung
                // pada isi loop halaman yang kebetulan tak melempar:
                // tanpa ini tugas fsStats yang melewati deadline tetap
                // mengantre sebagai pemindaian yatim dan menjenuhi pool
                // kecil, sehingga refresh berikutnya kehabisan anggaran di
                // antrean. cancel(false) membuang yang masih mengantre;
                // yang sedang berjalan dibiarkan tuntas (hasilnya masuk
                // cache fsStats dan berguna bagi request berikut).
                statFutures.values.forEach { fut ->
                    if (fut != null && !fut.isDone) fut.cancel(false)
                }
            }
        }
        return jsonResponse(
            JSONObject().put("path", path).put("items", items).put("total", total)
                // Penanda browse-only untuk picker Move (issue #1965): folder
                // induk root yang diizinkan (#1585) bisa dijelajahi tetapi
                // bukan tujuan tulis yang sah — klien menonaktifkan
                // "Move here" di sana. Hanya dikirim bila benar, supaya
                // respons folder biasa tak berubah.
                .apply { if (browseOnly) put("browseOnly", true) }
        )
    }

    /** Tambah header Connection: close (dipakai saat response error). */
    private fun Response.closeConnection(): Response {
        addHeader("Connection", "close")
        return this
    }

    /** Validasi nama file: satu definisi di ServerSecurity. */
    private fun isNameValid(name: String): Boolean = ServerSecurity.isFileNameValid(name)

    /** Path berada di atas (induk dari) salah satu root yang sah? Hanya untuk
     *  listing browse-only — aksi tulis tetap butuh isFsPathAllowed. */
    private fun isFsBrowseAncestor(path: String): Boolean =
        ServerSecurity.isBrowseableAncestorFast(path, canonicalFsRoots())

    private fun fsListMedia(relative: String, offset: Int, limit: Int): Response {
        val items = JSONArray()
        var total = 0
        var totalTruncated = false
        // Penjaga jalur MediaStore: panggil Fast langsung seperti helper
        // privat isMediaStorePathAllowed itu sendiri (yang mendelegasikan
        // ke Fast dengan argumen yang sama) — tanpa perantara.
        if (!ServerSecurity.isMediaStorePathAllowedFast(
                relative, canonicalFsRoots(),
                Permissions.hasFullAccess(context)
            )
        ) return jsonResponse(
            JSONObject().put("items", items).put("total", total)
        )
        if (Build.VERSION.SDK_INT >= 29) {
            val base = ServerSecurity.normalizeMediaRelativePath(relative)
            val folder = if (base.isEmpty()) "" else base + "/"
            val now = System.currentTimeMillis()
            // Nama subfolder + jumlah berkas langsung (issue #1581):
            // di-cache karena pindai satu kolom atas subtree tetap
            // O(subtree) — tetapi tanpa objek entri dan tanpa sortir,
            // jauh lebih murah daripada pindai penuh lama yang membangun
            // + mengurutkan SEMUA entri tiap request. Berkas halamannya
            // TIDAK di-cache: jendela LIMIT/OFFSET di bawah murah dan
            // selalu segar.
            val cached = fsMediaCache[base]
            val dirNames: List<String>
            val fileCount: Int
            if (cached != null && now - cached.first < FS_MEDIA_CACHE_TTL_MS) {
                dirNames = cached.second.first
                fileCount = cached.second.second
                totalTruncated = cached.second.third
            } else {
                val scanned = scanMediaSubtreeCounts(folder)
                    ?: return fsListMediaFullScan(relative, offset, limit)
                dirNames = scanned.first
                fileCount = scanned.second
                totalTruncated = scanned.third
                fsMediaCache[base] = now to Triple(dirNames, fileCount, totalTruncated)
                if (fsMediaCache.size > FS_MEDIA_CACHE_MAX_ENTRIES) {
                    val toRemove = fsMediaCache.size / 2
                    var removed = 0
                    val iter = fsMediaCache.keys.iterator()
                    while (iter.hasNext() && removed < toRemove) { iter.next(); iter.remove(); removed++ }
                }
            }
            val totalCount = dirNames.size + fileCount
            total = totalCount
            val pageStart = offset
            val pageEnd = (offset + limit).coerceAtMost(totalCount)
            if (pageStart < dirNames.size) {
                val dirEnd = pageEnd.coerceAtMost(dirNames.size)
                for (i in pageStart until dirEnd) {
                    val sub = dirNames[i]
                    items.put(
                        JSONObject()
                            .put("name", sub)
                            .put("path", "$MS_PREFIX$base/$sub")
                            .put("kind", "dir")
                    )
                }
            }
            // Jendela berkas diambil dari provider dengan LIMIT/OFFSET
            // (issue #1581): dulu seluruh subtree dimaterialkan +
            // di-sort di memori tiap request, dan hasilnya hanya
            // di-cache bila <= 2.000 berkas — folder di atas itu
            // membayar pindai penuh di tiap halaman. Urutan jendela
            // adalah urutan SQL yang sama (nama abaikan-kapital, lalu
            // _ID) — deterministik antar-kueri seperti tuntutan #1191,
            // jadi jendela tak bergeser; pemutus seri peka-kapital/uri
            // lama hanya berlaku di dalam sortir memori dan tak lagi
            // dipakai agar sortir jendela tak menggeser batas halaman.
            val (fileStart, fileLimit) = ServerSecurity.mediaFileWindow(
                offset, limit, dirNames.size, fileCount
            )
            if (fileLimit > 0) {
                val window = queryMediaFileWindow(folder, fileStart, fileLimit)
                    ?: return fsListMediaFullScan(relative, offset, limit)
                for (f in window) {
                    items.put(
                        JSONObject()
                            .put("name", f.name)
                            .put("path", f.path)
                            .put("kind", "file")
                            .put("size", f.size)
                            .put("modified", f.modified)
                            .put("token", MediaLibrary.tokenForUri(f.uri, StoragePrefs.serverSessionSecret(context)))
                    )
                }
            }
        }
        return jsonResponse(
            JSONObject().put("path", relative).put("items", items).put("total", total)
                .put("totalTruncated", totalTruncated)
        )
    }

    /** Pindai SATU kolom (RELATIVE_PATH) atas subtree media: nama-nama
     *  subfolder langsung + jumlah berkas langsung. Tanpa objek entri,
     *  tanpa sortir berkas — untuk total + direktori halaman. Null bila
     *  kueri gagal (pemanggil jatuh ke pindai penuh lama). Komponen
     *  ketiga = terpotong plafon baris (issue #2461): total/direktori
     *  sesudah plafon tak dihitung dan wajib ditandai, bukan pasti. */
    private fun scanMediaSubtreeCounts(folder: String): Triple<List<String>, Int, Boolean>? {
        val resolver = context.contentResolver
        val collection = MediaLibrary.mediaCollectionForRoot(folder.trim('/'))
        val selection = if (folder.isEmpty()) null else "${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ? ESCAPE '\\'"
        val selArgs = if (folder.isEmpty()) null else arrayOf(ServerSecurity.escapeLike(folder) + "%")
        return runCatching {
            resolver.query(
                collection, arrayOf(MediaStore.MediaColumns.RELATIVE_PATH),
                selection, selArgs, null
            )?.use { c ->
                val iRel = c.getColumnIndexOrThrow(MediaStore.MediaColumns.RELATIVE_PATH)
                val dirs = LinkedHashSet<String>()
                var files = 0
                var scannedRows = 0
                var truncated = false
                while (c.moveToNext()) {
                    if (++scannedRows > MEDIA_SCAN_MAX_ROWS) {
                        truncated = true
                        break
                    }
                    val relPath = c.getString(iRel) ?: continue
                    if (folder.isNotEmpty() && !relPath.startsWith(folder)) continue
                    val rest = relPath.removePrefix(folder).trim('/')
                    if (rest.isEmpty()) files++ else dirs.add(rest.substringBefore('/'))
                }
                Triple(dirs.sortedWith(String.CASE_INSENSITIVE_ORDER), files, truncated)
            }
        }.getOrNull()
    }

    /** Jendela berkas langsung satu folder dari provider (LIMIT/OFFSET
     *  di sortOrder — MediaStore berbasis SQLite menghormatinya).
     *  Seleksi kesetaraan RELATIVE_PATH: hanya berkas langsung folder
     *  ini, jadi OFFSET menghitung berkas (bukan baris subtree seperti
     *  LIKE). Null bila kueri gagal (pemanggil jatuh ke pindai penuh). */
    private fun queryMediaFileWindow(folder: String, start: Int, count: Int): List<FsMediaEntry>? {
        val resolver = context.contentResolver
        val collection = MediaLibrary.mediaCollectionForRoot(folder.trim('/'))
        val projection = arrayOf(
            MediaStore.MediaColumns._ID,
            MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.SIZE,
            MediaStore.MediaColumns.DATE_MODIFIED,
            MediaStore.MediaColumns.RELATIVE_PATH
        )
        val sortOrder = "${MediaStore.MediaColumns.DISPLAY_NAME} COLLATE NOCASE ASC, " +
            "${MediaStore.MediaColumns._ID} ASC LIMIT $count OFFSET $start"
        return runCatching {
            resolver.query( // audit-ignore: sql_injection_sink (sortOrder hanya menginterpolasi Int LIMIT/OFFSET dari mediaFileWindow — Int tak bisa membawa sintaks SQL; seleksi berparameter `?`, issue #2223)
                collection, projection,
                "${MediaStore.MediaColumns.RELATIVE_PATH} = ?", arrayOf(folder),
                sortOrder
            )?.use { c ->
                val iId = c.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)
                val iName = c.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME)
                val iSize = c.getColumnIndexOrThrow(MediaStore.MediaColumns.SIZE)
                val iMod = c.getColumnIndexOrThrow(MediaStore.MediaColumns.DATE_MODIFIED)
                val found = mutableListOf<FsMediaEntry>()
                while (c.moveToNext()) {
                    val name = c.getString(iName) ?: continue
                    val uri = ContentUris.withAppendedId(collection, c.getLong(iId)).toString()
                    found.add(
                        FsMediaEntry(
                            name = name,
                            path = MS_PREFIX + uri,
                            size = c.getLong(iSize),
                            modified = c.getLong(iMod) * 1000L,
                            uri = uri
                        )
                    )
                }
                found
            }
        }.getOrNull()
    }

    /** Jalur lama fsListMedia (pindai penuh subtree + sortir memori):
     *  hanya dipakai sebagai fallback bila kueri paginasi di atas gagal
     *  (provider yang menolak LIMIT di sortOrder) — perilaku identik
     *  dengan sebelum #1581. Tanpa cache: jalur ini jarang terpanggil.
     *  (Issue #1581.) */
    private fun fsListMediaFullScan(relative: String, offset: Int, limit: Int): Response {
        val items = JSONArray()
        var total = 0
        // Penanda terpotong yang sama dengan jalur utama (issue #2461,
        // residu #2509): fallback ini berhenti di plafon yang sama,
        // jadi totalnya wajib ditandai tak pasti, bukan tampak final.
        var totalTruncated = false
        // Penjaga jalur MediaStore: panggil Fast langsung seperti helper
        // privat isMediaStorePathAllowed itu sendiri (yang mendelegasikan
        // ke Fast dengan argumen yang sama) — tanpa perantara.
        if (!ServerSecurity.isMediaStorePathAllowedFast(
                relative, canonicalFsRoots(),
                Permissions.hasFullAccess(context)
            )
        ) return jsonResponse(
            JSONObject().put("items", items).put("total", total)
        )
        if (Build.VERSION.SDK_INT >= 29) {
            val base = ServerSecurity.normalizeMediaRelativePath(relative)
            val folder = if (base.isEmpty()) "" else base + "/"
            val resolver = context.contentResolver
            val collection = MediaLibrary.mediaCollectionForRoot(base)
            val projection = arrayOf(
                MediaStore.MediaColumns._ID,
                MediaStore.MediaColumns.DISPLAY_NAME,
                MediaStore.MediaColumns.SIZE,
                MediaStore.MediaColumns.DATE_MODIFIED,
                MediaStore.MediaColumns.RELATIVE_PATH
            )
            val selection = if (folder.isEmpty()) null else "${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ? ESCAPE '\\'"
            val selArgs = if (folder.isEmpty()) null else arrayOf(ServerSecurity.escapeLike(folder) + "%")
            val sortOrder = "${MediaStore.MediaColumns.DISPLAY_NAME} COLLATE NOCASE ASC, " +
                "${MediaStore.MediaColumns._ID} ASC"
            val dirs = LinkedHashSet<String>()
            val found = mutableListOf<FsMediaEntry>()
            val scanOutcome = runCatching {
                val cursor = resolver.query(collection, projection, selection, selArgs, sortOrder)
                // Kursor null = kueri gagal: total tak diketahui,
                // tandai terpotong (bukan folder kosong pasti).
                if (cursor == null) totalTruncated = true
                cursor?.use { c ->
                    val iId = c.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)
                    val iName = c.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME)
                    val iSize = c.getColumnIndexOrThrow(MediaStore.MediaColumns.SIZE)
                    val iMod = c.getColumnIndexOrThrow(MediaStore.MediaColumns.DATE_MODIFIED)
                    val iRel = c.getColumnIndexOrThrow(MediaStore.MediaColumns.RELATIVE_PATH)
                    var scannedRows = 0
                    while (c.moveToNext()) {
                        // Plafon full-scan (issue #2351): berhenti
                        // mematerialkan sesudah FS_LISTING_MAX entri/
                        // baris terpindai — fallback ini justru jalan
                        // saat provider bermasalah. Break di sini berarti
                        // baris ini belum terproses: total terpotong
                        // (issue #2509). Pindai yang tuntas persis di
                        // plafon tanpa baris sisa tak ditandai.
                        if (found.size + dirs.size >= FS_LISTING_MAX) {
                            totalTruncated = true
                            break
                        }
                        if (++scannedRows > FS_LISTING_MAX * 4) {
                            totalTruncated = true
                            break
                        }
                        val relPath = c.getString(iRel) ?: continue
                        if (folder.isNotEmpty() && !relPath.startsWith(folder)) continue
                        val rest = relPath.removePrefix(folder).trim('/')
                        if (rest.isEmpty()) {
                            val name = c.getString(iName) ?: continue
                            val uri = ContentUris.withAppendedId(collection, c.getLong(iId)).toString()
                            found.add(
                                FsMediaEntry(
                                    name = name,
                                    path = MS_PREFIX + uri,
                                    size = c.getLong(iSize),
                                    modified = c.getLong(iMod) * 1000L,
                                    uri = uri
                                )
                            )
                        } else {
                            dirs.add(rest.substringBefore('/'))
                        }
                    }
                }
            }
            // Kueri/iterasi melempar di tengah: hasil sebagian, total
            // tak pasti — tandai seperti kena plafon (issue #2509).
            if (scanOutcome.isFailure) totalTruncated = true
            val dirNames = dirs.sortedWith(String.CASE_INSENSITIVE_ORDER)
            val files = found.sortedWith(
                compareBy<FsMediaEntry, String>(String.CASE_INSENSITIVE_ORDER) { it.name }
                    .thenBy { it.name }
                    .thenBy { it.uri }
            )
            val totalCount = dirNames.size + files.size
            total = totalCount
            val pageStart = offset
            val pageEnd = (offset + limit).coerceAtMost(totalCount)
            if (pageStart < dirNames.size) {
                val dirEnd = pageEnd.coerceAtMost(dirNames.size)
                for (i in pageStart until dirEnd) {
                    val sub = dirNames[i]
                    items.put(
                        JSONObject()
                            .put("name", sub)
                            .put("path", "$MS_PREFIX$base/$sub")
                            .put("kind", "dir")
                    )
                }
            }
            if (pageEnd > dirNames.size) {
                val fStart = (pageStart - dirNames.size).coerceAtLeast(0)
                val fEnd = (pageEnd - dirNames.size).coerceAtMost(files.size)
                for (i in fStart until fEnd) {
                    val f = files[i]
                    items.put(
                        JSONObject()
                            .put("name", f.name)
                            .put("path", f.path)
                            .put("kind", "file")
                            .put("size", f.size)
                            .put("modified", f.modified)
                            .put("token", MediaLibrary.tokenForUri(f.uri, StoragePrefs.serverSessionSecret(context)))
                    )
                }
            }
        }
        return jsonResponse(
            JSONObject().put("path", relative).put("items", items).put("total", total)
                .put("totalTruncated", totalTruncated)
        )
    }

    private class FsMediaEntry(
        val name: String,
        val path: String,
        val size: Long,
        val modified: Long,
        val uri: String
    )

    /** Statistik subtree: (jumlah entri, total byte, TERPOTONG). Bendera
     *  terpotong WAJIB ada (issue #415): hasil yang berhenti di plafon
     *  entri tidak boleh di-cache/disajikan sebagai angka pasti, karena
     *  penjaga "ZIP too large" klien menjumlah totalSize — undercount
     *  senyap meloloskan folder raksasa persis seperti sebelum #398. */
    private fun fsStats(path: String): Triple<Int, Long, Boolean> {
        val now = System.currentTimeMillis()
        // Kunci cache SELALU path kanonikal (issue #437): lookup sebelumnya
        // memakai path absolut apa adanya, sedangkan memo hasil samping
        // ditulis berkanonikal — untuk path yang mengandung komponen
        // symlink, lookup tak pernah kena dan subtree dipindai ulang
        // penuh. Akar dihitung sekali di sini dan dipakai ulang untuk
        // frame awal.
        val rootFile = runCatching { File(path).canonicalFile }.getOrNull()
        val cacheKey = rootFile?.path ?: path
        // Akar di luar root yang diizinkan (issue #2058): fsStats dulu
        // meng-kanonikkan akar tetapi tak pernah menilainya — symlink
        // direktori di dalam folder unduhan yang menunjuk ke luar root
        // (mis. /storage/emulated/0/Android/data/<paket-lain>/) ikut
        // dipindai sampai plafon 50.000 entri, terhitung ke statistik
        // induk, dan ter-memo di cache dengan kunci kanonikal luar-root
        // itu — berbeda dengan anak-anaknya yang dicek dan dilewati
        // (#1587). Kembalikan statistik TAK DIKETAHUI (semantik #439:
        // penjaga ZIP menolak angka tak pasti) tanpa menulis cache, dan
        // buang entri basi berkunci sama bila ada — tanpa ini hasil
        // memo pra-perbaikan ikut tersaji ke request berikut. Vonis
        // memakai akar yang sudah dikanonikkan (tanpa canonicalize
        // kedua, pola #1115). Kedua pemanggil ZIP (pra-cek ukuran
        // sumber ZIP dan zipTokensSourceSize) tetap aman:
        // truncated=true ditolak isZipSourceTooLarge.
        if (!ServerSecurity.isFsEntryMetadataAllowed(cacheKey, canonicalFsRoots())) {
            fsStatsCache.remove(cacheKey)
            return Triple(0, 0L, true)
        }
        val cached = fsStatsCache[cacheKey]
        if (cached != null && now - cached.first < FS_STATS_TTL_MS) return cached.second
        var itemCount = 0
        var totalSize = 0L
        var truncated = false
        // Ada direktori yang gagal dibaca di tengah pindai (issue #791):
        // statistiknya tak pasti dan tak boleh di-cache sebagai angka
        // pasti — pola taint #435 yang sama, khusus kegagalan list.
        // Akar yang gagal dikanonikkan juga tak pasti (issue
        // #2746): tanpa ini hasilnya statistik kosong pasti yang
        // ikut ter-cache.
        var listingFailed = rootFile == null
        // Rekursif ke seluruh subtree (issue #398): versi dangkal
        // sebelumnya hanya menjumlah berkas langsung, jadi folder yang
        // isinya bersarang tampil berukuran 0/kecil dan penjaga klien
        // "ZIP too large" bisa diloloskan folder besar bersarang.
        // Dibatasi jumlah entri + himpunan path kanonikal direktori yang
        // sudah dikunjungi (anti siklus symlink); hasil tetap di-cache
        // per path dan dihitung di pool latar.
        val visitedDirs = HashSet<String>()
        // Lintasan PASCA-URUT dengan tumpukan frame (issue #416): statistik
        // tiap subdirektori yang selesai dihitung menjadi hasil samping
        // yang ikut di-cache, jadi membuka folder induk mengisi cache
        // folder anak (dan sebaliknya permintaan anak sesudahnya tak
        // memindai ulang subtree yang sama). Sebelumnya tiap folder pada
        // halaman listing memindai subtree penuh sendiri-sendiri tanpa
        // memo antar-folder. Hasil samping hanya ditulis bila TIDAK
        // terpotong — angka parsial plafon tak boleh menyamar sebagai
        // statistik pasti direktori mana pun (#415).
        class FsFrame(val dir: File, val canonPath: String) {
            var expanded = false
            var ownCount = 0
            var ownSize = 0L
            var hadSkip = false
            val childCanons = mutableListOf<String>()
        }
        val localStats = HashMap<String, Triple<Int, Long, Boolean>>()
        // Direktori yang statistik lokalnya TIDAK setara pindai segar
        // (issue #435): visitedDirs dibagi satu pemindaian, jadi frame
        // yang melewati direktori karena sudah dikunjungi cabang lain
        // kekurangan isi direktori itu, padahal fsStats(dir) segar akan
        // menghitungnya. Frame seperti itu — dan leluhurnya, yang
        // agregatnya dibangun dari angka lokal sang frame — tidak boleh
        // di-memo sebagai angka pasti. Hasil akar sendiri selalu setara
        // pindai segar untuk path itu, jadi cache akar tak terpengaruh.
        val tainted = HashSet<String>()
        val stack = ArrayDeque<FsFrame>()
        rootFile?.let { root ->
            visitedDirs.add(root.path)
            stack.addLast(FsFrame(root, root.path))
        }
        while (!stack.isEmpty()) {
            val frame = stack.last()
            if (!frame.expanded) {
                frame.expanded = true
                if (truncated) continue
                // Plafon alokasi anak (issue #2351): filter hanya
                // menerima sisa anggaran entri; kelebihan menandai
                // truncated seperti plafon hitung di bawah.
                var seenChildren = 0
                val childBudget = (FS_STATS_MAX_ENTRIES - itemCount).coerceAtLeast(0)
                val children = runCatching {
                    frame.dir.listFiles { _, _ -> ++seenChildren <= childBudget }
                }.getOrNull()
                if (children != null && seenChildren > children.size) truncated = true
                if (children == null) {
                    // listFiles gagal (folder terhapus bersamaan, izin
                    // berubah, I/O error): frame ini selesai dengan
                    // hitungan 0 palsu bila dibiarkan — tandai gagal +
                    // taint agar tak ter-memo dan hasil akar tak di-cache
                    // (issue #791).
                    listingFailed = true
                    frame.hadSkip = true
                    continue
                }
                for (c in children) {
                    if (itemCount >= FS_STATS_MAX_ENTRIES) {
                        truncated = true
                        break
                    }
                    itemCount++
                    frame.ownCount++
                    if (c.isDirectory) {
                        val canon = runCatching { c.canonicalFile }.getOrNull()
                        if (canon == null) {
                            // Canonical gagal (issue #2746): isi
                            // subpohon tak terhitung — tandai tak
                            // pasti, jangan diam sebagai angka pasti.
                            listingFailed = true
                            frame.hadSkip = true
                        } else if (!isFsPathAllowed(canon.path)) {
                            // Symlink direktori ke luar root yang diizinkan
                            // (issue #1587): jangan telusuri isinya — dulu
                            // pohon luar ikut dipindai sampai plafon 50 ribu
                            // entri, terhitung ke statistik induk, dan
                            // ter-memo di cache dengan kunci kanonikal
                            // luar-root itu. Entri symlink-nya sendiri
                            // tetap terhitung (1 item, 0 byte). Tandai
                            // skip seperti #435: statistik lokal frame ini
                            // tak lagi setara pindai segar bila root yang
                            // diizinkan berubah.
                            frame.hadSkip = true
                        } else if (canon != null && visitedDirs.add(canon.path)) {
                            frame.childCanons.add(canon.path)
                            stack.addLast(FsFrame(canon, canon.path))
                        } else if (canon != null) {
                            // Sudah dikunjungi cabang lain: entri ini
                            // terhitung, isinya tidak — statistik lokal
                            // frame ini tak lagi setara pindai segar (#435).
                            frame.hadSkip = true
                        }
                    } else if (c.isFile) {
                        // Symlink berkas ke luar root (issue #2077): cabang
                        // ini dulu menjumlah length() target luar-root ke
                        // totalSize induk — celah yang sama dengan yang
                        // ditutup #2058 untuk ukuran per-entri listing.
                        // Kanonikkan dan nilai seperti cabang direktori
                        // #1587: entri tetap terhitung 1 item, ukurannya 0.
                        // Symlink ke DALAM root tetap dihitung normal.
                        // Kanonik yang gagal fail-closed sejak #2746
                        // (di bawah). Tandai skip seperti #1587:
                        // statistik lokal frame ini tak lagi setara pindai
                        // segar bila root yang diizinkan berubah.
                        val canonFile = runCatching { c.canonicalFile }.getOrNull()
                        val escapesRoot = canonFile?.let {
                            !ServerSecurity.isFsEntryMetadataAllowed(it.path, canonicalFsRoots())
                        } ?: true
                        if (escapesRoot) {
                            // Canonical gagal ikut fail-closed
                            // (issue #2746): ukuran tak dihitung dan
                            // hasil ditandai tak pasti, bukan dihitung
                            // sebagai bukan pelarian.
                            if (canonFile == null) listingFailed = true
                            frame.hadSkip = true
                        } else {
                            val len = c.length()
                            totalSize = ServerSecurity.saturatingAddSizes(totalSize, len)
                            frame.ownSize = ServerSecurity.saturatingAddSizes(frame.ownSize, len)
                        }
                    }
                }
            } else {
                var count = frame.ownCount
                var size = frame.ownSize
                for (childCanon in frame.childCanons) {
                    val child = localStats[childCanon] ?: continue
                    count += child.first
                    size = ServerSecurity.saturatingAddSizes(size, child.second)
                }
                localStats[frame.canonPath] = Triple(count, size, truncated)
                if (frame.hadSkip || frame.childCanons.any { it in tainted }) {
                    tainted.add(frame.canonPath)
                }
                stack.removeLast()
            }
        }
        // Hasil yang memuat kegagalan list ditandai tak pasti (elemen
        // ketiga, semantik #415: penjaga ZIP klien menolak angka tak
        // pasti) dan TIDAK ditulis ke cache akar maupun memo (issue #791).
        val result = Triple(itemCount, totalSize, truncated || listingFailed)
        if (!listingFailed) fsStatsCache[cacheKey] = now to result
        if (!truncated && !listingFailed) {
            for ((childPath, stats) in localStats) {
                if (childPath != cacheKey && childPath !in tainted) fsStatsCache[childPath] = now to stats
            }
        }
        if (fsStatsCache.size > 300) {
            // Pangkas SAMPAI batas, bukan membagi dua (issue #436): satu
            // pemindaian besar kini bisa menyisipkan puluhan ribu entri
            // memo (#416), dan membuang separuh saja menyisakan puluhan
            // ribu entri menetap di memori jauh di atas batas ~300 yang
            // dimaksudkan.
            var toRemove = fsStatsCache.size - 300
            val iter = fsStatsCache.keys.iterator()
            while (iter.hasNext() && toRemove > 0) { iter.next(); iter.remove(); toRemove-- }
        }
        return result
    }

    /** Info tambahan hasil fs action untuk respons (#253): sumber pindah
     *  yang tertinggal harus sampai ke UI, bukan tenggelam di Boolean. */
    private class FsActionOutcome {
        var sourceLeft = false
    }

    /** Alasan gagal fsAction untuk klien (issue #1965): dulu respons hanya
     *  {"ok": false} sehingga klien mengarang "HTTP 200" — alasan sebenarnya
     *  (mis. tujuan browse-only) hilang. Vonis memakai predikat yang sama
     *  dengan penegakan (isFsPathAllowed untuk f:, isMediaStorePathAllowed
     *  untuk m:), jadi alasan dan penolakan tak pernah berbeda; teksnya
     *  Inggris karena tampil di UI. */
    private fun fsActionError(action: String, path: String, dest: String): String {
        if (path.isEmpty()) return "No file selected"
        if (action == "move") {
            if (dest.isBlank()) return "No destination folder"
            if (!dest.startsWith(MS_PREFIX)) {
                val destDir = File(dest.removePrefix(FS_PREFIX))
                if (!destDir.isDirectory) return "Destination folder does not exist"
                if (!isFsPathAllowed(destDir.absolutePath)) {
                    return "Destination is read-only (browse-only folder)"
                }
            } else if (!isMediaStorePathAllowed(dest.removePrefix(MS_PREFIX))) {
                // Tujuan m: di luar root yang diizinkan (issue #2005): tanpa
                // cabang ini penolakan yang benar di fsActionMedia /
                // moveFileToMediaStore hanya sampai ke klien sebagai
                // "Could not move the file" generik.
                return "Destination is not in an allowed folder"
            }
        }
        if (!path.startsWith(MS_PREFIX) &&
            !isFsPathAllowed(path.removePrefix(FS_PREFIX))
        ) return "File is not in an allowed folder"
        return when (action) {
            "delete" -> "Could not delete the file"
            "rename" -> "Could not rename the file"
            "move" -> "Could not move the file"
            else -> "Operation failed"
        }
    }

    private fun fsAction(session: IHTTPSession): Response {
        // Body form belum dibaca di titik ini: tutup koneksi pada penolakan
        // read-only agar sisa byte tak merusak request keep-alive berikutnya.
        if (StoragePrefs.isServerReadOnly(context)) return readOnlyDenied().closeConnection()
        val params = readForm(session, allowMultipart = false)
        val action = params["action"].orEmpty()
        val path = params["path"].orEmpty()
        val name = params["name"]?.trim().orEmpty()
        val dest = params["dest"]?.trim().orEmpty()
        val outcome = FsActionOutcome()
        val ok = when {
            path.isEmpty() -> false
            path.startsWith(MS_PREFIX) -> fsActionMedia(action, path.removePrefix(MS_PREFIX), name, dest)
            else -> fsActionFiles(action, path.removePrefix(FS_PREFIX), name, dest, outcome)
        }
        if (ok) invalidateFsListingCache()
        appendLog("FS ${action.uppercase(java.util.Locale.ROOT)}: $path -> ${if (ok) "OK" else "FAILED"}")
        val resp = JSONObject().put("ok", ok)
        if (!ok) resp.put("error", fsActionError(action, path, dest))
        if (outcome.sourceLeft) resp.put("sourceLeft", true)
        return jsonResponse(resp)
    }

    /** Salin satu berkas tanpa mengikuti symlink (issue #2109, pola
     *  #2060): sumber dibuka `O_NOFOLLOW`, tujuan dibuat
     *  `O_CREAT|O_EXCL|O_NOFOLLOW`. Symlink apa pun — termasuk ke
     *  DALAM root — membuat salinan gagal, jadi isi target tautan
     *  tidak pernah tersalin sebagai berkas biasa; tujuan yang muncul
     *  di sela cek tetap melempar `FileAlreadyExistsException` seperti
     *  `copyTo(overwrite = false)`. Dipakai sebagai penyalin
     *  [ServerSecurity.copyTreeVerified] di fallback salin `move`. */
    private fun copyFileNoFollow(src: File, dst: File): Boolean = runCatching {
        openNewNoFollowOutput(dst).use { out ->
            openNoFollowInput(src).use { inp ->
                inp.copyTo(out, SERVER_IO_BUF)
            }
        }
        true
    }.getOrDefault(false)

    private fun fsActionFiles(
        action: String, path: String, name: String, dest: String,
        outcome: FsActionOutcome
    ): Boolean {
        if (!isFsPathAllowed(path)) return false
        val file = File(path)
        return when (action) {
            "delete" -> synchronized(fsModifyGate) {
                // Cek + hapus kini atomik dalam proses (issue #1580):
                // dulu pra-cek symlink berjalan di LUAR gate sementara
                // rename/move (di dalam gate) bisa memindahkan direktori
                // berisi symlink ke dalam target di sela cek dan hapus,
                // lalu deleteRecursively mengikuti symlink itu ke luar
                // root. Kini tak ada operasi pindah yang bisa menyela
                // antara vonis aman dan penghapusan.
                // Kanonikal tepercaya (issue #2078): ditangkap SEBELUM
                // vonis symlink yang bisa lama (telusur folder besar)
                // — penukaran induk selama vonis tertangkap oleh
                // verifikasi ulang tepat sebelum penghapusan di bawah.
                // Untuk direktori, kanonikal dirinya sendiri sudah
                // mengurai induknya; untuk berkas, kanonikal induknya.
                val trustedSelfCanon =
                    if (file.isDirectory) runCatching { file.canonicalPath }.getOrNull() else null
                val trustedParentCanon = file.parentFile?.let {
                    runCatching { it.canonicalFile.absolutePath }.getOrNull()
                }
                // (issue #2265) Hasil tangkapan wajib dinilai terhadap
                // root: tangkapan sesudah vonis pintu masuk bisa sudah
                // menangkap induk korban hasil penukaran.
                if (trustedParentCanon == null || !isFsPathAllowed(trustedParentCanon)) {
                    return@synchronized false
                }
                if (file.isDirectory &&
                    (trustedSelfCanon == null || !isFsPathAllowed(trustedSelfCanon))
                ) {
                    return@synchronized false
                }
                runCatching {
                if (file.isDirectory) {
                    // Pra-cek kanonikal: symlink-direktori di dalam root bisa
                    // menyeret deleteRecursively ke target di luar root.
                    val canon = runCatching { file.canonicalPath }.getOrNull()
                    if (canon == null || !isFsPathAllowed(canon)) return@runCatching false
                    // Root yang diizinkan itu sendiri tak boleh dihapus utuh
                    // lewat satu panggilan (issue #158).
                    if (ServerSecurity.isAllowedRootItself(canon, canonicalFsRoots())) {
                        return@runCatching false
                    }
                    // Symlink direktori BERSARANG ikut diperiksa: cek teratas
                    // saja tak cukup karena deleteRecursively mengikuti
                    // symlink anak ke luar root (issue #159).
                    if (ServerSecurity.hasEscapingSymlink(file, canonicalFsRoots())) {
                        return@runCatching false
                    }
                }
                // Verifikasi ulang sebelum hapus (issue #2078): induk
                // yang ditukar symlink selama vonis di atas membuat
                // deleteRecursively/delete mendarat di folder korban.
                if (file.isDirectory) {
                    if (trustedSelfCanon == null || !dirStillCanonical(file, trustedSelfCanon)) {
                        return@runCatching false
                    }
                } else {
                    val parent = file.parentFile
                    if (parent == null || trustedParentCanon == null ||
                        !dirStillCanonical(parent, trustedParentCanon)
                    ) {
                        return@runCatching false
                    }
                }
                // Hapus terverifikasi per-anak (issue #2109): vonis
                // pra-cek di atas tidak cukup bila anak ditukar symlink
                // di antara vonis dan hapus — deleteTreeVerified
                // memvonis kanonikal ulang tiap simpul saat dikunjungi
                // dan tak pernah mengikuti symlink.
                val gone = if (file.isDirectory) {
                    ServerSecurity.deleteTreeVerified(file, canonicalFsRoots())
                } else {
                    file.delete()
                }
                if (gone) {
                    invalidateFsMediaCache()
                    invalidateGalleryCache()
                    MediaLibrary.notifyMediaChanged(context, file.absolutePath)
                }
                gone
                }.getOrDefault(false)
            }
            "rename" -> {
                if (!isNameValid(name)) return false
                // Root yang diizinkan itu sendiri tak boleh diganti namanya:
                // rename memindahkan seluruh isi keluar dari folder yang
                // dikenal aplikasi (penjaga yang sama seperti delete, #166).
                if (file.isDirectory) {
                    val canon = runCatching { file.canonicalPath }.getOrNull() ?: return false
                    if (ServerSecurity.isAllowedRootItself(canon, canonicalFsRoots())) {
                        return false
                    }
                }
                // Kanonikal induk tepercaya (issue #2078): ditangkap
                // sebelum gerbang — penukaran induk selama cek
                // hasEscapingSymlink di dalam gerbang tertangkap oleh
                // verifikasi ulang tepat sebelum renameTo di bawah.
                val trustedParentCanon = file.parentFile?.let {
                    runCatching { it.canonicalFile.absolutePath }.getOrNull()
                }
                // (issue #2265) Nilai tangkapan terhadap root.
                if (trustedParentCanon == null || !isFsPathAllowed(trustedParentCanon)) {
                    return false
                }
                // Klaim-nama atomik bersama publish engine (issue #2168):
                // exists() diganti klaim createNewFile SEBELUM cek apa pun —
                // klaim engine yang mendarat di sela cek dan rename kini
                // tertahan: klaim kami membuat uniqueTargetFile engine
                // memilih nama bersufiks, dan renameTo kami menimpa klaim
                // kosong MILIK SENDIRI, bukan klaim engine. Tanpa ini
                // renameTo POSIX menimpa klaim kosong engine
                // (FileSaver.kt:1552, DownloadEngine.kt:4350). fsModifyGate
                // saja tak cukup: ia hanya menyerialkan aksi FS server,
                // bukan publish engine.
                synchronized(fsModifyGate) {
                    runCatching {
                        val target = File(file.parentFile, name)
                        if (!claimExactTarget(target, trustedParentCanon)) return@runCatching false
                        var ok = false
                        try {
                            // Symlink lepas (issue #1580): rename tak pernah
                            // memeriksa symlink — direktori berisi symlink ke
                            // luar root bisa dipindah ke mana pun di dalam
                            // root, lalu operasi berikutnya (mis. delete atas
                            // induk barunya) mengikuti symlink itu. Tolak
                            // sebelum renameTo, di dalam gate yang sama.
                            if (file.isDirectory &&
                                ServerSecurity.hasEscapingSymlink(file, canonicalFsRoots())
                            ) return@runCatching false
                            // Verifikasi ulang sebelum rename (issue #2078):
                            // induk yang ditukar symlink selama cek di atas
                            // membuat renameTo memindahkan berkas korban.
                            val parent = file.parentFile
                            if (parent == null || trustedParentCanon == null ||
                                !dirStillCanonical(parent, trustedParentCanon)
                            ) return@runCatching false
                            // Symlink berkas tunggal (issue #2161): jalur
                            // cepat ini tak pernah memeriksa symlink —
                            // renameTo memindahkan tautannya sendiri ke
                            // nama baru di dalam root. renameRegularFile
                            // mencegat symlink sumber (lstat) dan
                            // memverifikasi target sesudah rename, seperti
                            // jalur pendahulu engine.
                            ok = FileSaver(context).renameRegularFile(file, target)
                            if (!ok && target.isFile && target.length() == 0L) {
                                // renameTo di sebagian filesystem menolak
                                // menimpa klaim (issue #719, pola
                                // publishFileIntoDir): hapus klaim milik
                                // sendiri lalu coba sekali lagi. Jendela
                                // mikrodetik antara hapus klaim dan rename
                                // ulang adalah residu yang dicatat (lihat
                                // CHANGELOG): klaim engine yang mendarat
                                // tepat di sela itu masih bisa tertimpa.
                                runCatching { target.delete() }
                                ok = FileSaver(context).renameRegularFile(file, target)
                            }
                        } finally {
                            // Klaim milik sendiri yang gagal dipakai wajib
                            // dibersihkan (issue #2168): cek gagal / rename
                            // gagal tak boleh meninggalkan berkas kosong
                            // bernama tujuan — publish berikutnya akan
                            // menilainya sebagai nama terpakai.
                            if (!ok) runCatching { if (target.isFile && target.length() == 0L) target.delete() }
                        }
                        if (ok) {
                            invalidateFsMediaCache()
                            invalidateGalleryCache()
                            MediaLibrary.notifyMediaChanged(
                                context, file.absolutePath, target.absolutePath
                            )
                        }
                        ok
                    }.getOrDefault(false)
                }
            }
            "move" -> {
                if (dest.isBlank()) return false
                if (dest.startsWith(MS_PREFIX)) {
                    return runCatching {
                        val r = moveFileToMediaStore(file, dest.removePrefix(MS_PREFIX))
                        if (r == MsMoveOutcome.MOVED_SOURCE_LEFT) outcome.sourceLeft = true
                        r != MsMoveOutcome.FAILED
                    }.getOrDefault(false)
                }
                val destDir = File(dest.removePrefix(FS_PREFIX))
                if (!destDir.isDirectory || !isFsPathAllowed(destDir.absolutePath)) return false
                // Root yang diizinkan itu sendiri tak boleh dipindahkan
                // keluar dari tempatnya (penjaga yang sama seperti delete
                // dan rename, issue #166).
                if (file.isDirectory) {
                    val canon = runCatching { file.canonicalPath }.getOrNull() ?: return false
                    if (ServerSecurity.isAllowedRootItself(canon, canonicalFsRoots())) {
                        return false
                    }
                }
                // Bandingkan path kanonikal (bukan absolut): destDir symlink
                // menembus perbandingan string di bawah dan menjebak
                // copyRecursively ke dalam sumber itu sendiri.
                val parentCanon = runCatching { file.parentFile?.canonicalPath }.getOrNull()
                val destCanon = runCatching { destDir.canonicalPath }.getOrNull()
                // (issue #2265) Nilai kedua tangkapan terhadap root:
                // penukaran sebelum tangkapan tak boleh menjadikan
                // folder korban patokan tepercaya.
                if (parentCanon == null || !isFsPathAllowed(parentCanon) ||
                    destCanon == null || !isFsPathAllowed(destCanon)
                ) return false
                // Kanonikal tepercaya (issue #2078): parentCanon/destCanon
                // ditangkap di sini — sebelum telusur hasEscapingSymlink
                // dan sebelum rename/salin — lalu diverifikasi ulang tepat
                // sebelum tiap operasi yang memakai path. Kanonikal tujuan
                // yang tak terbaca gagal-tertutup.
                if (destCanon == null) return false
                // Sumber yang sudah hilang tak boleh dilaporkan berhasil:
                // canonicalPath tidak gagal untuk path yang hilang, jadi
                // parentCanon == destCanon tetap terhitung dan sama
                // (issue #2035).
                if (!file.exists()) return false
                if (parentCanon != null && parentCanon == destCanon) return true
                // Folder tak boleh dipindah ke dalam dirinya sendiri:
                // copyRecursively rekursi tanpa akhir + sampah dalam.
                if (file.isDirectory) {
                    val srcCanon = runCatching { file.canonicalPath }.getOrNull() ?: return false
                    val dstCanon =
                        runCatching { File(destDir, FileNames.safe(file.name)).canonicalPath }.getOrNull()
                            ?: return false
                    if (dstCanon == srcCanon || dstCanon.startsWith(srcCanon + File.separator)) return false
                }
                val target = File(destDir, FileNames.safe(file.name))
                // Cek + rename atomik dalam proses (lihat cabang rename):
                // renameTo(2) menimpa target yang muncul di sela cek.
                // Target yang SUDAH ADA harus dibedakan dari renameTo yang
                // gagal: yang pertama wajib berhenti di sini — jatuh ke
                // fallback salin akan melempar FileAlreadyExistsException
                // dan pembersihan di catch menghapus berkas tujuan yang sah
                // (issue #177).
                var targetSudahAda = false
                val renamed = synchronized(fsModifyGate) {
                    // Klaim-nama atomik bersama publish engine (issue #2168,
                    // pola cabang rename): exists() diganti klaim createNewFile
                    // sebelum cek apa pun — klaim engine yang mendarat di sela
                    // cek dan rename tertahan seperti di cabang rename.
                    // (issue #2265) Verifikasi induk SEBELUM klaim:
                    // klaim tak boleh mendarat di folder korban.
                    val srcParent = file.parentFile
                    if (srcParent == null || parentCanon == null ||
                        !dirStillCanonical(srcParent, parentCanon) ||
                        !dirStillCanonical(destDir, destCanon)
                    ) return false
                    if (!claimExactTarget(target, destCanon)) {
                        targetSudahAda = true
                        false
                    } else {
                        var ok = false
                        try {
                            // Verifikasi ulang sebelum rename (issue #2078):
                            // induk sumber atau tujuan yang ditukar symlink
                            // selama cek di atas membuat renameTo memindahkan
                            // berkas korban ke/dari folder korban.
                            val parent = file.parentFile
                            if (parent == null || parentCanon == null ||
                                !dirStillCanonical(parent, parentCanon) ||
                                !dirStillCanonical(destDir, destCanon)
                            ) return false
                            if (file.isDirectory &&
                                ServerSecurity.hasEscapingSymlink(file, canonicalFsRoots())
                            ) {
                                // Symlink lepas (issue #1580): jalur cepat renameTo
                                // tak pernah memeriksa symlink (cek itu hanya ada
                                // di fallback salin, #172) — direktori berisi
                                // symlink ke luar root tak boleh dipindah lewat
                                // sini. Tolak langsung dari fungsi (fallback akan
                                // menolak juga, jadi tak perlu jatuh ke sana).
                                return false
                            }
                            // Symlink berkas tunggal (issue #2161): sama
                            // seperti cabang rename — jalur cepat ini tak
                            // memeriksa symlink, padahal cek symlink
                            // berkas tunggal hanya ada di fallback salin.
                            // renameRegularFile mencegat symlink sumber
                            // dan memverifikasi target sesudah rename.
                            ok = FileSaver(context).renameRegularFile(file, target)
                            if (!ok && target.isFile && target.length() == 0L) {
                                // renameTo di sebagian filesystem menolak
                                // menimpa klaim (issue #719, pola
                                // publishFileIntoDir): hapus klaim milik
                                // sendiri lalu coba sekali lagi (residu
                                // jendela mikrodetik, lihat CHANGELOG).
                                runCatching { target.delete() }
                                ok = FileSaver(context).renameRegularFile(file, target)
                            }
                            ok
                        } finally {
                            // Klaim milik sendiri yang gagal dipakai wajib
                            // dibersihkan (issue #2168): bila tidak, berkas
                            // kosong bernama tujuan tertinggal dan publish
                            // berikutnya menilainya sebagai nama terpakai.
                            // (return false non-lokal di atas tetap
                            // menjalankan finally ini.)
                            if (!ok) runCatching { if (target.isFile && target.length() == 0L) target.delete() }
                        }
                    }
                }
                if (targetSudahAda) return false
                if (renamed) {
                    invalidateFsMediaCache()
                    invalidateGalleryCache()
                    MediaLibrary.notifyMediaChanged(context, file.absolutePath, target.absolutePath)
                    return true
                }
                // Seluruh fallback kini di dalam fsModifyGate (issue #669):
                // dulu hanya renameTo yang digerbang, jadi dua move
                // paralel atas sumber yang sama ke tujuan yang sama
                // lintas volume bisa saling menghapus hasil salinan
                // lewat catch pembersihan di bawah.
                synchronized(fsModifyGate) {
                    // renameTo gagal lintas volume: salin dulu baru hapus sumber.
                    // Direktori disalin rekursif (sebelumnya langsung false).
                    // Symlink direktori bersarang yang lepas ke luar root wajib
                    // ditolak dulu: copyRecursively akan membaca isi target luar
                    // dan deleteRecursively pada sumber menghapusnya — pola #159
                    // yang di jalur fallback ini belum dijaga (issue #172).
                    if (file.isDirectory &&
                        ServerSecurity.hasEscapingSymlink(file, canonicalFsRoots())
                    ) {
                        return false
                    }
                    // Symlink FILE bersarang (issue #1582): guard di atas
                    // hanya memeriksa direktori — copyRecursively/copyTo
                    // mengikuti symlink file, jadi isi target luar ikut
                    // tersalin sebagai berkas biasa di dalam root dan bisa
                    // diunduh lewat remote. Tolak sebelum menyalin.
                    if (file.isDirectory &&
                        ServerSecurity.hasEscapingFileSymlink(file, canonicalFsRoots())
                    ) {
                        return false
                    }
                    // Symlink BERKAS TUNGGAL (issue #2060): kedua penjaga
                    // di atas dijaga file.isDirectory, jadi tak pernah
                    // berjalan untuk berkas tunggal — symlink berkas ke
                    // luar root lolos sampai copyTo yang mengikuti tautan.
                    // Vonis kanonikal berkas itu sendiri, di dalam gate
                    // yang sama dengan salin di bawah.
                    if (!file.isDirectory &&
                        ServerSecurity.isSingleFileEscaping(file, canonicalFsRoots())
                    ) {
                        return false
                    }
                    // Verifikasi ulang sebelum salin (issue #2078, pola
                    // jalur cepat di atas): induk sumber atau tujuan yang
                    // ditukar symlink selama vonis di atas membuat salin
                    // membaca/menulis folder korban.
                    val parent = file.parentFile
                    if (parent == null || parentCanon == null ||
                        !dirStillCanonical(parent, parentCanon) ||
                        !dirStillCanonical(destDir, destCanon)
                    ) return false
                    runCatching {
                        try {
                            if (file.isDirectory) {
                                // Salin + hapus terverifikasi per-anak
                                // (issue #2109): copyRecursively/
                                // deleteRecursively polos mengikuti symlink
                                // anak yang ditukar di antara vonis dan
                                // operasi. copyTreeVerified memvonis
                                // kanonikal ulang tiap simpul saat
                                // dikunjungi dan menyalin berkas lewat
                                // copyFileNoFollow tanpa-follow; hapus
                                // sumbernya pun terverifikasi per-anak.
                                // Rekonsiliasi salin-vs-hapus (issue
                                // #2129): salin mengembalikan himpunan
                                // path relatif yang tersalin — hapus hanya
                                // menghapus yang ada di himpunan itu.
                                // Berkas yang lahir di sumber SELAMA salin
                                // (mis. .part unduhan lain) tidak ada di
                                // himpunan, jadi tertinggal di sumber
                                // bersama folder induknya yang tak kosong
                                // — tidak hilang diam-diam, dan move tetap
                                // dilaporkan sukses atas yang terpindah.
                                val copied = ServerSecurity.copyTreeVerified(
                                    file, target, canonicalFsRoots(), ::copyFileNoFollow
                                ) ?: throw java.io.IOException("Failed to copy source")
                                if (!ServerSecurity.deleteTreeVerified(file, canonicalFsRoots(), copied)) {
                                    throw java.io.IOException("Failed to remove source")
                                }
                            } else {
                                // Salin tanpa-follow (issue #2060): copyTo
                                // membuka sumber lewat FileInputStream yang
                                // mengikuti symlink — symlink yang ditanam
                                // di antara vonis di atas dan salin menyalin
                                // isi target luar root sebagai berkas biasa,
                                // lalu sumber (tautan) ikut terhapus. Kini
                                // sumber dibuka atomik lewat openNoFollowInput
                                // (O_NOFOLLOW: symlink apa pun — termasuk ke
                                // DALAM root — membuat open gagal ELOOP,
                                // jadi move lintas volume atas symlink
                                // memang gagal-tertutup; jalur cepat renameTo
                                // tetap memindahkan tautannya sendiri) dan
                                // target dibuat atomik lewat
                                // openNewNoFollowOutput (O_CREAT|O_EXCL:
                                // target yang muncul di sela cek tetap
                                // melempar FileAlreadyExistsException seperti
                                // copyTo(overwrite = false), jadi catch #177
                                // di bawah tetap melindunginya).
                                openNewNoFollowOutput(target).use { dst ->
                                    openNoFollowInput(file).use { src ->
                                        src.copyTo(dst, SERVER_IO_BUF)
                                    }
                                }
                                // Verifikasi ulang sebelum hapus sumber
                                // (issue #2199): salinan panjang di atas
                                // memberi jendela penukaran induk — hapus
                                // tanpa verifikasi ulang mendarat di berkas
                                // korban senama di folder korban. Gagal
                                // verifikasi = sumber dibiarkan dan move
                                // dilaporkan gagal, seperti hapus yang
                                // gagal biasa.
                                if (parent == null || parentCanon == null ||
                                    !dirStillCanonical(parent, parentCanon)
                                ) throw java.io.IOException("Failed to remove source")
                                if (!file.delete()) throw java.io.IOException("Failed to remove source")
                            }
                        } catch (e: kotlin.io.FileAlreadyExistsException) {
                            // Target muncul di sela cek (bukan hasil salinan
                            // operasi ini) — jangan pernah dihapus (issue #177).
                            // Kelasnya kotlin.io (yang dilempar copyTo/
                            // copyRecursively); java.io tidak punya kelas ini
                            // sehingga build gagal compile sejak 4e71cb8.
                            throw e
                        } catch (e: Exception) {
                            // Salin separuh jalan jangan tertinggal sebagai data ganda.
                            // Pembersihan pun terverifikasi (issue #2109, #2199):
                            // deleteRecursively polos di sini mengikuti
                            // symlink yang ditanam di target selama salin.
                            // Cabang berkas ikut terverifikasi (#2199):
                            // klaim lama "terverifikasi" hanya benar untuk
                            // cabang direktori (deleteTreeVerified) —
                            // target.delete() polos di bawah tidak
                            // memverifikasi apa pun.
                            runCatching {
                                if (target.isDirectory) {
                                    ServerSecurity.deleteTreeVerified(target, canonicalFsRoots())
                                } else if (destCanon != null && dirStillCanonical(destDir, destCanon)) {
                                    target.delete()
                                }
                            }
                            throw e
                        }
                        invalidateFsMediaCache()
                        invalidateGalleryCache()
                        MediaLibrary.notifyMediaChanged(context, file.absolutePath, target.absolutePath)
                        true
                    }.getOrDefault(false)
                }
            }
            "mkdir" -> {
                if (!isNameValid(name)) return false
                // Satu folder di folder aktif yang SUDAH ada
                // (issue #3054): path yang belum ada sebelumnya
                // menciptakan seluruh rantai perantara sekaligus
                // lewat mkdirs(), bukan satu folder seperti UI
                // janjikan. Pembuatan satu tingkatnya diverifikasi
                // per komponen di dalam gerbang yang sama (pola
                // cabang delete) agar induk yang ditukar symlink
                // tak mengarahkan pembuatan keluar root.
                synchronized(fsModifyGate) {
                    if (!file.isDirectory) {
                        false
                    } else {
                        val target = File(file, name)
                        val created = !target.exists() &&
                            createDirChainVerified(target)
                        if (created) {
                            invalidateFsMediaCache()
                            invalidateGalleryCache()
                        }
                        created
                    }
                }
            }
            else -> false
        }
    }

    private fun fsActionMedia(action: String, uriStr: String, name: String, dest: String): Boolean {
        val resolver = context.contentResolver
        return runCatching {
            val uri = uriStr.toUri()
            if (!isMediaUriWritable(uri)) return@runCatching false
            val ok = when (action) {
                "delete" -> resolver.delete(uri, null, null) > 0
                "rename" -> {
                    if (!isNameValid(name)) return false
                    val rel = mediaStoreRelativePath(uri)?.trim('/')
                    // Klaim nama + update terkunci (issue #658): tanpa kunci, dua
                    // rename/move paralel ke nama sama sama-sama membaca nama
                    // bebas lalu sama-sama berhasil update (DISPLAY_NAME kembar).
                    FileSaver(context).withMediaStoreClaimLock(name) {
                        val finalName = if (rel != null) {
                            // Koleksi dari URI berkas yang di-rename (issue
                            // #459), BUKAN mime nama BARU: rename tak berpindah
                            // koleksi, jadi menilai dari ekstensi baru membuat
                            // cek unik menilai koleksi yang salah — sisa pola
                            // lama yang ditutup #444 di rename sisi aplikasi.
                            val collection = MediaLibrary.mediaCollectionForUri(uri)
                            FileSaver(context).uniqueMediaStoreName(name, rel, collection)
                        } else {
                            name
                        }
                        val values = ContentValues().apply {
                            put(MediaStore.Downloads.DISPLAY_NAME, finalName)
                        }
                        resolver.update(uri, values, null, null) > 0
                    }
                }
                "move" -> {
                    if (dest.isBlank()) return false
                if (dest.startsWith(FS_PREFIX)) {
                    return moveMediaToFile(uri, dest.removePrefix(FS_PREFIX))
                }
                val relative = dest.removePrefix(MS_PREFIX)
                // Tujuan m: mendarat di volume ASAL berkas (update
                // RELATIVE_PATH tak berpindah volume), jadi vonisnya
                // sadar volume yang sama (issue #2507) — folder tujuan
                // senama di primer tak meloloskan pindah di SD.
                val destAllowed = if (Build.VERSION.SDK_INT >= 29) {
                    ServerSecurity.isMediaStoreUriPathAllowedFast(
                        relative, mediaUriVolumeName(uri), canonicalFsRoots(),
                        Permissions.hasFullAccess(context)
                    )
                } else {
                    isMediaStorePathAllowed(relative)
                }
                if (!destAllowed) return false
                // Tulis ejaan yang sama dengan yang dinilai vonis
                // (issue #2571, residu #2508): trim('/') saja
                // membiarkan `Download ` (spasi ekor) lolos sebagai
                // folder saudara di luar root yang dinilai.
                val relativeNorm = ServerSecurity.normalizeMediaRelativePath(relative)
                val rel = relativeNorm + "/"
                    // Nama ikut diunikkkan di folder tujuan (issue #459):
                    // pindah dulu lolos tanpa cek apa pun, sehingga berkas
                    // bisa mendarat persis di atas nama yang sudah dipakai
                    // berkas lain di koleksi yang sama (DISPLAY_NAME
                    // kembar). Koleksi dinilai dari URI berkas sendiri.
                    val currentName = mediaStoreName(uri)
                    val sameFolder = mediaStoreRelativePath(uri)
                        ?.let { ServerSecurity.normalizeMediaRelativePath(it) }
                        ?.equals(relativeNorm, ignoreCase = true) == true
                    // Klaim nama tujuan + update terkunci (issue #658); nama
                    // sumber null = tak ada nama diklaim, kunci kosong hanya
                    // menyerialkan jalur langka itu.
                    FileSaver(context).withMediaStoreClaimLock(currentName ?: "") {
                        val unique = if (sameFolder) {
                            currentName
                        } else {
                            currentName?.let {
                                FileSaver(context).uniqueMediaStoreName(
                                    it, relativeNorm,
                                    MediaLibrary.mediaCollectionForUri(uri)
                                )
                            }
                        }
                        val values = ContentValues().apply {
                            put(MediaStore.MediaColumns.RELATIVE_PATH, rel)
                            if (unique != null && unique != currentName) {
                                put(MediaStore.MediaColumns.DISPLAY_NAME, unique)
                            }
                        }
                        resolver.update(uri, values, null, null) > 0
                    }
                }
                else -> false
            }
            if (ok) {
                // MediaStore berubah: buang cache listing folder media & snapshot
                // galeri supaya nama/hapus/pindah langsung terlihat (bukan 5-15 dtk).
                invalidateFsMediaCache()
                invalidateGalleryCache()
            }
            ok
        }.getOrDefault(false)
    }

    /** Hasil pindah berkas ke MediaStore (#253): salinan terbit saja tidak
     *  cukup dibedakan dari pindah utuh — sumber yang gagal terhapus harus
     *  terlihat di respons agar UI tidak melaporkan sukses penuh. */
    private enum class MsMoveOutcome { FAILED, MOVED, MOVED_SOURCE_LEFT }

    private fun moveFileToMediaStore(file: File, relative: String): MsMoveOutcome {
        if (Build.VERSION.SDK_INT < 29) return MsMoveOutcome.FAILED
        if (!isFsPathAllowed(file.absolutePath)) return MsMoveOutcome.FAILED
        if (!isMediaStorePathAllowed(relative)) return MsMoveOutcome.FAILED
        // Kanonikal induk tepercaya (issue #2126, pola #2078): ditangkap
        // SEBELUM jendela klaim-nama + insert MediaStore (IPC) di bawah —
        // tanpa patokan ini, induk yang ditukar symlink selama IPC membuat
        // salin membaca berkas korban senama dan hapus sumber di akhir
        // menghapus berkas korban itu. Tangkap di sini, bukan sesudah
        // insert: vonis isFsPathAllowed di atas sudah meng-kanonikkan,
        // tetapi tidak menyimpan patokan induk untuk diverifikasi ulang.
        val parent = file.parentFile
        val parentCanon = parent?.let {
            runCatching { it.canonicalFile.absolutePath }.getOrNull()
        } ?: return MsMoveOutcome.FAILED
        // (issue #2265) Nilai tangkapan terhadap root.
        if (!isFsPathAllowed(parentCanon)) return MsMoveOutcome.FAILED
        // Ejaan tulis = ejaan vonis (issue #2571, residu #2508).
        val rel = ServerSecurity.normalizeMediaRelativePath(relative)
        val resolver = context.contentResolver
        val mime = MimeTypes.forFile(file.name)
        val collection = MediaLibrary.mediaCollectionFor(rel, mime)
        // Klaim nama + insert di dalam kunci klaim yang sama dengan
        // FileSaver.saveToMediaStore (issue #644): tanpa itu klaim
        // paralel bernama sama menghasilkan DISPLAY_NAME kembar di
        // folder tujuan (MediaStore tak menolak nama duplikat).
        val nameSaver = FileSaver(context)
        val uri = nameSaver.withMediaStoreClaimLock(file.name) {
            val claimedName = nameSaver.uniqueMediaStoreName(file.name, rel, collection)
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, claimedName)
                put(MediaStore.Downloads.MIME_TYPE, mime)
                put(MediaStore.Downloads.RELATIVE_PATH, "$rel/")
            }
            resolver.insert(collection, values)
        } ?: return MsMoveOutcome.FAILED
        // Wajib return@runCatching, BUKAN return fungsi (#268): runCatching
        // itu inline, jadi return polos keluar dari moveFileToMediaStore
        // dan melewati resolver.delete di bawah — entri MediaStore yang
        // baru dibuat tertinggal sebagai berkas 0-byte yatim bernama final.
        // Wajib return@runCatching, BUKAN return fungsi (#268): runCatching
        // itu inline, jadi return polos keluar dari moveFileToMediaStore
        // dan melewati resolver.delete di bawah — entri MediaStore yang
        // baru dibuat tertinggal sebagai berkas 0-byte yatim bernama final.
        // Salin sumber lewat bukaan atomik tanpa-follow (issue #2033,
        // pola #2003/#1945): symlink yang ditanam pada komponen akhir
        // di antara vonis isFsPathAllowed (yang meng-kanonikkan di dalam
        // isPathAllowedFast) dan salin membuat open gagal (ELOOP) —
        // runCatching di bawah mengubahnya jadi FAILED dan entri
        // MediaStore yang baru dibuat ikut dihapus, bukan menyalin isi
        // target luar root seperti file.inputStream() polos.
        // Verifikasi ulang SEBELUM salin (issue #2126, pola #2078):
        // penukaran induk selama klaim-nama + insert di atas tertangkap
        // di sini — entri MediaStore yang baru dibuat ikut dihapus dan
        // operasi gagal-tertutup sebelum satu byte korban tersalin.
        if (!dirStillCanonical(parent, parentCanon)) {
            resolver.delete(uri, null, null)
            return MsMoveOutcome.FAILED
        }
        // Salin + hapus sumber di dalam gerbang yang sama dengan aksi FS
        // server lain (pola #2109/#2110): gerbang saja tidak menutup
        // penukaran oleh aplikasi lain — verifikasi ulang di bawah yang
        // menangkapnya — tetapi tanpa gerbang, dua aksi server paralel
        // atas induk yang sama bisa saling menyalip vonis dan hapus.
        val outcome = synchronized(fsModifyGate) {
            val written = runCatching {
                val out = resolver.openOutputStream(uri) ?: return@runCatching false
                // Verifikasi ulang sesudah IPC kembali (issue #2166, pola
                // serveFile): openOutputStream adalah IPC — induk yang
                // ditukar selama IPC membuat openNoFollowInput di bawah
                // mengikuti folder korban. Gagal di sini = FAILED; entri
                // MediaStore yang baru dibuat dihapus pemanggil di bawah
                // seperti kegagalan salin.
                if (!dirStillCanonical(parent, parentCanon)) {
                    runCatching { out.close() }
                    return@runCatching false
                }
                out.use { dst -> openNoFollowInput(file).use { src -> src.copyTo(dst, SERVER_IO_BUF) } }
                true
            }.getOrDefault(false)
            if (!written) {
                resolver.delete(uri, null, null)
                return@synchronized MsMoveOutcome.FAILED
            }
            // Invalidasi cache setelah copy ke MediaStore berhasil, supaya
            // listing media langsung mendeteksi file baru walau delete asli gagal.
            invalidateFsMediaCache()
            invalidateGalleryCache()
            // Verifikasi ulang SEBELUM hapus sumber (issue #2126):
            // induk yang ditukar sesudah salin membuat file.delete()
            // mendarat di berkas korban senama — sumber dibiarkan dan
            // operasi dilaporkan MOVED_SOURCE_LEFT seperti kegagalan hapus
            // biasa (#253), bukan menghapus berkas yang tak terverifikasi.
            val gone = if (dirStillCanonical(parent, parentCanon)) {
                runCatching { file.delete() }.getOrDefault(false)
            } else {
                false
            }
            if (!gone) {
                // Copy sukses tapi file asli gagal dihapus: data duplikasi
                // tidak bisa dihindari (file sudah ada di MediaStore), tapi
                // setidaknya cache sudah di-refresh dan file asli masih ada.
                MediaLibrary.notifyMediaChanged(context, file.absolutePath)
            }
            if (gone) MsMoveOutcome.MOVED else MsMoveOutcome.MOVED_SOURCE_LEFT
        }
        // Laporkan SUKSES begitu salinan terbit (#231): dulu kegagalan
        // menghapus sumber dilaporkan sebagai kegagalan operasi, padahal
        // salinan sudah hidup — pengguna mengira pindah gagal, mencoba
        // lagi, dan setiap percobaan menambah salinan bernama unik baru.
        // #253: suksesnya tetap sukses, tetapi sumber yang tertinggal kini
        // dibedakan (MOVED_SOURCE_LEFT) agar batch tidak melapor bersih.
        return outcome
    }

    /** Klaim nama tujuan PERSIS secara atomik (issue #2168): mekanisme
     *  klaim bersama antara jalur cepat rename/move server (`fsActionFiles`)
     *  dan publish engine (`FileSaver.uniqueTargetFile`). `createNewFile`
     *  atomik (`O_CREAT|O_EXCL`): false bila nama sudah dipakai — berkas
     *  nyata maupun klaim kosong engine — jadi kedua pihak tak pernah
     *  menilai nama yang sama bebas. Klaim ini BUKAN nama bersufiks:
     *  pemanggil yang kalah (nama sudah ada) gagal, bukan memilih nama
     *  lain. Klaim milik pemanggil yang gagal dipakai wajib dibersihkan
     *  pemanggil (berkas kosong 0 byte) agar publish berikutnya tidak
     *  menilainya sebagai nama terpakai. */
    /** Klaim nama persis terverifikasi induk (issue #2265): induk
     *  diverifikasi terhadap patokan tepercaya SEBELUM klaim dibuat
     *  dan sesudahnya — klaim yang mendarat di folder korban hasil
     *  penukaran dibuang dan dilaporkan gagal, bukan dipakai. */
    private fun claimExactTarget(target: File, trustedParentCanon: String): Boolean {
        val parent = target.parentFile ?: return false
        if (!dirStillCanonical(parent, trustedParentCanon)) return false
        if (!runCatching { target.createNewFile() }.getOrDefault(false)) return false
        if (!dirStillCanonical(parent, trustedParentCanon)) {
            runCatching { target.delete() }
            return false
        }
        return true
    }

    /** Klaim berkas target secara atomik dengan createNewFile (pola yang
     *  sama dengan FileSaver.uniqueTargetFile): berkas klaim kosong TIDAK
     *  dihapus — pemanggil menimpanya via openClaimedNoFollowOutput, jadi
     *  klaim berlaku sampai tulis selesai tanpa jendela cek-lalu-pakai. Null = direktori
     *  tak bisa ditulisi atau 1000 tabrakan nama. Kanonikal induk
     *  diverifikasi seperti uniqueTargetFile (issue #2078, pola #2006):
     *  [trustedParentCanon] — bila pemanggil sudah menangkapnya SEBELUM
     *  jendela lebar (query IPC di moveMediaToFile) — dipakai sebagai
     *  patokan; bila null, ditangkap segar di sini. Induk yang ditukar
     *  symlink di antara patokan dan klaim membuat klaim dibuang dan
     *  fungsi mengembalikan null sebelum byte apa pun ditulis. */
    private fun claimFileTarget(dir: File, fileName: String, trustedParentCanon: String? = null): File? {
        val expectedParent = trustedParentCanon
            ?: runCatching { dir.canonicalFile.absolutePath }.getOrNull()
        // Patokan yang sudah tertukar sebelum klaim tak boleh dipakai
        // untuk membuat berkas di folder korban — gagal cepat.
        // (issue #2265) Patokan wajib ada dan berada di root.
        if (expectedParent == null || !isFsPathAllowed(expectedParent) ||
            !dirStillCanonical(dir, expectedParent)
        ) return null
        var candidate = File(dir, fileName)
        repeat(1000) {
            if (!candidate.exists()) {
                if (runCatching { candidate.createNewFile() }.getOrDefault(false)) {
                    // Verifikasi klaim (issue #2078, pola #2006): induk
                    // harus masih menunjuk tempat yang sama seperti saat
                    // patokan ditangkap — klaim yang mendarat di folder
                    // korban dibuang sebelum dipakai.
                    if (expectedParent == null || !dirStillCanonical(dir, expectedParent)) {
                        runCatching { candidate.delete() }
                        return null
                    }
                    return candidate
                }
                if (!candidate.exists()) return null
            }
            candidate = File(dir, FileNames.unique(candidate.name) { File(dir, it).exists() })
        }
        return null
    }

    /** Buat rantai direktori [dir] satu komponen sekali jalan
     *  dengan verifikasi per komponen (issue #3054): `mkdirs()`
     *  polos menciptakan seluruh rantai sekaligus dan komponen
     *  tengah yang ditukar symlink keluar root di antara cek
     *  leluhur dan pembuatan membuat direktori perantara
     *  tercipta di luar root, sedangkan pembersihan lama hanya
     *  menghapus daun. Di sini tiap komponen dibuat dengan
     *  `mkdir()` satu tingkat: induk diverifikasi ulang terhadap
     *  kanonikal harapan sebelum membuat, dan kanonikal hasil
     *  wajib persis kanonikal-induk + nama komponen serta di
     *  dalam root sebelum komponen berikut dibuat — penukaran
     *  hanya bisa mengenai komponen yang sedang dibuat, dan
     *  kegagalan menghapus komponen kosong buatan operasi ini
     *  terbalik (daun dulu) sehingga tak ada perantara yatim.
     *  Direktori yang sudah ada diterima hanya bila kanonikalnya
     *  di dalam root. Algoritma dibuktikan port Python 1:1
     *  (port-3054-mkdir-chain.py). */
    private fun createDirChainVerified(dir: File): Boolean {
        if (dir.isDirectory) {
            val canon = runCatching { dir.canonicalPath }.getOrNull()
            return canon != null && isFsPathAllowed(canon)
        }
        val missing = mutableListOf<File>()
        var cur: File? = dir
        while (cur != null && !cur.isDirectory) {
            // Komponen tengah yang ada tapi bukan direktori
            // (berkas/symlink rusak) tak boleh dilewati.
            if (cur.exists()) return false
            missing.add(cur)
            cur = cur.parentFile
        }
        val ancestor = cur ?: return false
        val ancestorCanon = runCatching {
            ancestor.canonicalFile.absolutePath
        }.getOrNull() ?: return false
        if (!isFsPathAllowed(ancestorCanon) ||
            !dirStillCanonical(ancestor, ancestorCanon)
        ) {
            return false
        }
        val created = mutableListOf<File>()
        fun fail(): Boolean {
            // Hanya direktori kosong buatan operasi ini yang
            // dihapus (delete gagal pada yang tak kosong).
            for (component in created.asReversed()) {
                runCatching { component.delete() }
            }
            return false
        }
        var expectedParentCanon = ancestorCanon
        for (component in missing.asReversed()) {
            val parent = component.parentFile ?: return fail()
            if (!dirStillCanonical(parent, expectedParentCanon)) {
                return fail()
            }
            if (component.mkdir()) {
                created.add(component)
            } else if (!component.isDirectory) {
                return fail()
            }
            val canon = runCatching {
                component.canonicalFile.absolutePath
            }.getOrNull() ?: return fail()
            val expected = expectedParentCanon.trimEnd('/') +
                "/" + component.name
            if (canon != expected || !isFsPathAllowed(canon)) {
                return fail()
            }
            expectedParentCanon = canon
        }
        return dir.isDirectory
    }

    private fun moveMediaToFile(uri: Uri, dest: String): Boolean {
        if (!isFsPathAllowed(dest)) return false
        val dir = File(dest)
        // Rantai tujuan dibuat per komponen terverifikasi
        // (issue #3054), bukan mkdirs() polos.
        if (!createDirChainVerified(dir)) return false
        // Kanonikal induk tepercaya (issue #2078): ditangkap SEBELUM
        // query IPC DISPLAY_NAME di bawah — jendela lebar tempat
        // penanam bisa menukar folder tujuan dengan symlink ke folder
        // korban. Klaim nanti memverifikasi patokan ini, jadi penukaran
        // selama IPC tertangkap sebelum byte apa pun ditulis.
        val trustedDirCanon = runCatching { dir.canonicalFile.absolutePath }.getOrNull() ?: return false
        // (issue #2265) Nilai tangkapan terhadap root: pembuatan
        // rantai di atas adalah jendela penukaran terlebar di
        // situs ini.
        if (!isFsPathAllowed(trustedDirCanon)) return false
        val sourceName = mediaStoreName(uri) ?: return false
        // DISPLAY_NAME dari provider tak boleh dipercaya mentah: separator
        // di dalamnya membuat File(dir, name) lolos keluar folder tujuan.
        val resolver = context.contentResolver
        // Klaim nama + salin di dalam gerbang yang sama dengan pindah/
        // rename filesystem (issue #644): tanpa serialisasi, dua pindah
        // paralel bernama sama sama-sama menilai nama itu bebas, menulis
        // menimpa target yang sama (byte tercampur), lalu menghapus
        // kedua sumbernya — satu berkas korup/hilang tanpa error.
        // Klaimnya sendiri ATOMIK via createNewFile (issue #649): gerbang
        // hanya menyerialkan aksi server, sedangkan jalur terbit upload
        // (FileSaver.saveStream) berada di luar gerbang — cek exists()
        // saja menyisakan jendela di mana penerbit mengklaim nama yang
        // sama lebih dulu, lalu openClaimedNoFollowOutput di sini menimpa
        // inode yang sama dan byte kedua penulis tercampur.
        val target = synchronized(fsModifyGate) {
            val claimed = claimFileTarget(dir, FileNames.safe(sourceName), trustedDirCanon) ?: return false
            // Verifikasi ulang sebelum bukaan tulis (issue #2078):
            // penukaran induk di antara klaim dan openClaimedNoFollowOutput
            // membuat bukaan mengikuti induk baru ke folder korban;
            // klaim dibuang dan operasi gagal-tertutup sebelum byte ditulis.
            if (!dirStillCanonical(dir, trustedDirCanon)) {
                runCatching { claimed.delete() }
                return false
            }
            val written = runCatching {
                // return@runCatching, BUKAN return polos (issue #667): return
                // polos adalah return non-lokal dari fungsi ini (runCatching
                // inline) sehingga melewati penghapusan berkas klaim di
                // bawah — sejak #649 klaim dibuat lebih dulu via
                // createNewFile, stream null akan meninggalkan berkas kosong
                // yatim di folder tujuan. Pola yang sama dengan #268.
                val input = resolver.openInputStream(uri) ?: return@runCatching false
                // Verifikasi ulang sesudah IPC kembali (issue #2166):
                // openInputStream adalah IPC — induk yang ditukar selama
                // IPC membuat openClaimedNoFollowOutput (O_TRUNC, tanpa
                // O_EXCL) menimpa berkas korban senama. Gagal di sini =
                // klaim dibuang pemanggil di bawah seperti kegagalan salin.
                if (!dirStillCanonical(dir, trustedDirCanon)) {
                    runCatching { input.close() }
                    return@runCatching false
                }
                input.use { src -> openClaimedNoFollowOutput(claimed).use { dst -> src.copyTo(dst, SERVER_IO_BUF) } }
                true
            }.getOrDefault(false)
            // Salin gagal: target kosong/setengah wajib dibuang (yatim di folder user).
            // Verifikasi ulang sebelum hapus (issue #2199): salinan panjang
            // di atas memberi jendela penukaran induk — hapus tanpa
            // verifikasi ulang mendarat di berkas korban senama; gagal
            // verifikasi = klaim dibiarkan (yatim, tersapu seperti klaim
            // gagal lain) dan operasi dilaporkan gagal.
            if (!written) {
                if (dirStillCanonical(dir, trustedDirCanon)) {
                    runCatching { claimed.delete() }
                }
                return false
            }
            claimed
        }
        val gone = resolver.delete(uri, null, null) > 0
        if (!gone) {
            // Rollback: hapus file yang sudah dicopy supaya tidak ada duplikasi data.
            // Verifikasi ulang sebelum hapus (issue #2199): resolver.delete
            // di atas adalah IPC — induk bisa ditukar selama IPC, dan hapus
            // tanpa verifikasi ulang mendarat di berkas korban senama.
            // Gagal verifikasi = salinan dibiarkan (duplikat, bukan hapus
            // korban) dan operasi dilaporkan gagal.
            if (dirStillCanonical(dir, trustedDirCanon)) {
                runCatching { target.delete() }
            }
            return false
        }
        invalidateFsMediaCache()
        invalidateGalleryCache()
        return true
    }

    private fun mediaStoreName(uri: Uri): String? = runCatching {
        context.contentResolver.query(
            uri, arrayOf(MediaStore.Downloads.DISPLAY_NAME), null, null, null
        )?.use { c ->
            if (c.moveToFirst()) c.getString(c.getColumnIndexOrThrow(MediaStore.Downloads.DISPLAY_NAME)) else null
        }
    }.getOrNull()

    private fun mediaStoreRelativePath(uri: Uri): String? = runCatching {
        context.contentResolver.query(
            uri, arrayOf(MediaStore.Downloads.RELATIVE_PATH), null, null, null
        )?.use { c ->
            if (c.moveToFirst()) c.getString(c.getColumnIndexOrThrow(MediaStore.Downloads.RELATIVE_PATH)) else null
        }
    }.getOrNull()

    /** Kolom MediaStore satu URI untuk gerbang folder galeri (#1644):
     *  DATA + RELATIVE_PATH + VOLUME_NAME — masukan yang sama dengan
     *  saringan scan (inSelectedFoldersPrecomputed). Sejak issue #2507
     *  VOLUME_NAME-nya juga dipakai vonis baca/tulis koleksi non-video
     *  lewat [mediaUriVolumeName]. */
    private data class MediaStoreRow(
        val dataPath: String?,
        val relativePath: String?,
        val volumeName: String?
    )

    private fun mediaStoreRow(uri: Uri): MediaStoreRow? = runCatching {
        val projection = if (Build.VERSION.SDK_INT >= 29) {
            arrayOf(
                MediaStore.MediaColumns.DATA,
                MediaStore.MediaColumns.RELATIVE_PATH,
                MediaStore.MediaColumns.VOLUME_NAME
            )
        } else {
            arrayOf(MediaStore.MediaColumns.DATA)
        }
        context.contentResolver.query(uri, projection, null, null, null)?.use { c ->
            if (!c.moveToFirst()) return@runCatching null
            val iData = c.getColumnIndexOrThrow(MediaStore.MediaColumns.DATA)
            val iRel = c.getColumnIndex(MediaStore.MediaColumns.RELATIVE_PATH)
            val iVol = c.getColumnIndex(MediaStore.MediaColumns.VOLUME_NAME)
            MediaStoreRow(
                dataPath = c.getString(iData)?.takeIf { it.isNotBlank() },
                relativePath = if (iRel >= 0) c.getString(iRel) else null,
                volumeName = if (iVol >= 0) c.getString(iVol) else null
            )
        }
    }.getOrNull()

    /** Nama volume asal baris MediaStore satu URI (issue #2507):
     *  HANYA dari kolom VOLUME_NAME baris itu sendiri, bukan segmen
     *  volume URI tempaan klien — segmen bisa menyebut primer untuk
     *  ID berkas volume sekunder. Baris/kolom tak terbaca = null =
     *  vonis gagal tertutup di ServerSecurity. */
    private fun mediaUriVolumeName(uri: Uri): String? =
        mediaStoreRow(uri)?.volumeName

    // ---------- Keamanan FS: hanya izinkan path di dalam root yang sah ----------

    private fun allowedFsRoots(): List<File> {
        // (issue #2004) Seluruh urutan baca-rebuild-tulis di bawah
        // fsRootsLock: tanpa ini invalidateFsRootsCache() bisa berjalan
        // di antara pembacaan `cached` dan penugasan ulang, sehingga
        // rebuild menimpa cache segar sementara penanda akses-penuh
        // tetap null. Penanda #1944 (hanya dipasang bila dibangun dari
        // kosong) tetap dipertahankan di dalam kunci ini.
        synchronized(fsRootsLock) {
        val cached = cachedFsRoots
        val now = android.os.SystemClock.elapsedRealtime()
        // TTL 5 detik (issue #1917): cache yang masih segar dipakai
        // ulang; yang basi dibangun ulang lewat allowedFsRoots() yang
        // menilai Permissions.hasFullAccess live — pencabutan izin All
        // files access saat server jalan tanpa UI menutup akses FS
        // paling lambat satu TTL, tanpa menunggu onResume Activity.
        if (cached != null &&
            ServerSecurity.isFsRootsCacheFresh(cachedFsRootsBuiltAtMs, now, fsRootsCacheTtlMs)
        ) return cached
        val roots = ServerSecurity.allowedFsRoots(context)
        cachedFsRoots = roots
        // (issue #1944) Kanonik ikut dibuang saat root dibangun ulang:
        // tanpa ini canonicalFsRoots() terus menyajikan daftar kanonik
        // lama (dibangun saat akses penuh masih aktif) walau root File
        // sudah dibangun ulang tanpa /storage/emulated/0.
        cachedFsRootsCanonical = null
        // (issue #1944) Penanda akses-penuh HANYA dipasang saat cache
        // dibangun dari kosong — JANGAN ditimpa saat rebuild karena TTL
        // habis. Penanda ini pembanding jaring pengaman onResume
        // (invalidateFsRootsCacheIfFullAccessChanged): bila ditimpa
        // nilai baru (sudah dicabut), onResume membandingkan
        // false==false dan melewatkan invalidasi penuh (termasuk cache
        // listing/galeri/ZIP), jadi jaring pengaman lumpuh permanen.
        // Dengan penanda dipertahankan, onResume tetap melihat
        // true != false dan membuang seluruh cache.
        if (cached == null) {
            cachedFsRootsFullAccess = Permissions.hasFullAccess(context)
        }
        cachedFsRootsBuiltAtMs = now
        return roots
        }
    }

    /** Root di-canonical SEKALI per perubahan settings / habis TTL
     *  (issue #1917, diperbaiki #1944), bukan per request. */
    private fun canonicalFsRoots(): List<String> {
        // (issue #2004) Di bawah fsRootsLock yang sama: tanpa ini
        // penugasan kanonik bisa bangkit lagi sesudah invalidasi yang
        // berjalan di antara penilaian TTL dan penugasan, menyajikan
        // daftar kanonik dari root yang sudah dibuang.
        synchronized(fsRootsLock) {
        // (issue #1944) Jalankan dulu penilaian TTL lewat
        // allowedFsRoots(): sebelumnya fungsi ini mengembalikan cache
        // kanonik apa adanya tanpa pernah memanggil allowedFsRoots(),
        // jadi rebuild TTL di sana tak pernah jalan (satu-satunya
        // pemanggil allowedFsRoots() adalah fungsi ini) dan pencabutan
        // izin saat server background tak pernah menutup akses FS.
        // Bila cache masih segar, allowedFsRoots() langsung
        // mengembalikan cache tanpa I/O — panggilan ini murah.
        allowedFsRoots()
        cachedFsRootsCanonical?.let { return it }
        val canonical = ServerSecurity.canonicalRootPaths(allowedFsRoots())
        cachedFsRootsCanonical = canonical
        return canonical
        }
    }

    private fun isFsPathAllowed(path: String): Boolean =
        ServerSecurity.isPathAllowedFast(path, canonicalFsRoots())

    private fun isRemoteDestinationAllowed(path: String): Boolean {
        if (!ServerSecurity.isRemoteDestinationAllowedFast(path, canonicalFsRoots())) return false
        if (!path.startsWith(MS_PREFIX)) return true
        return ServerSecurity.isMediaStorePathAllowedFast(
            path.removePrefix(MS_PREFIX), canonicalFsRoots(),
            Permissions.hasFullAccess(context)
        )
    }

    private fun isMediaStorePathAllowed(relativePath: String): Boolean =
        ServerSecurity.isMediaStorePathAllowedFast(
            relativePath,
            canonicalFsRoots(),
            Permissions.hasFullAccess(context)
        )

    /** URI konten hanya sah bila berasal dari MediaStore (koleksi video yang
     *  sama dengan yang ditampilkan galeri) atau dokumen SAF yang memang diberi
     *  izin oleh pengguna. Batasan top-folder lama (Download/Pictures/Movies/
     *  DCIM) dihapus — tetapi filter folder galeri pilihan pemilik TETAP
     *  berlaku di serve (#1644, keputusan pemilik): video di luar folder
     *  terpilih ditolak walau tokennya valid, karena token u: Base64 polos
     *  + ID berurutan membuat filter daftar tak ada artinya bila serve
     *  meloloskan semuanya. Tanpa folder terpilih, galeri memindai semua
     *  video (A1, disengaja) dan serve ikut meloloskan semuanya. Endpoint
     *  ini sudah di belakang login PIN ([pinOk]), jadi menyajikan video
     *  yang memang terdaftar di galeri adalah perilaku yang benar. */
    /** URI koleksi video MediaStore: segmen koleksi "video" pada
     *  content://media/<volume>/video/... (galeri perangkat). */
    private fun isVideoCollectionUri(uri: Uri): Boolean =
        uri.pathSegments.getOrNull(1) == "video"

    /** Vonis izin URI lewat cache TTL bersama (issue #1455): authority
     *  yang boleh di-cache dinilai segar hanya saat entri tak ada/basi;
     *  authority lain selalu dinilai segar (cabang else-nya statis
     *  false, tak ada IPC yang bisa dihemat). */
    private fun cachedUriVerdict(
        cache: ConcurrentHashMap<String, Pair<Boolean, Long>>,
        uri: Uri,
        fresh: () -> Boolean
    ): Boolean {
        if (!isUriVerdictCacheable(uri.authority)) return fresh()
        val key = uri.toString()
        val now = System.currentTimeMillis()
        cache[key]?.let { (verdict, at) ->
            if (now - at < mediaUriAllowedCacheTtlMs) return verdict
        }
        val verdict = fresh()
        if (cache.size > 1024) cache.clear()
        cache[key] = verdict to now
        return verdict
    }

    private fun isMediaUriAllowed(uri: Uri): Boolean =
        cachedUriVerdict(mediaUriAllowedCache, uri) { isMediaUriAllowedFresh(uri) }

    private fun isMediaUriAllowedFresh(uri: Uri): Boolean {
        return runCatching {
            when (uri.authority) {
                MediaStore.AUTHORITY -> {
                    if (Build.VERSION.SDK_INT >= 29) {
                        // Koleksi video galeri DITEGAKKAN filter foldernya
                        // (#1644, keputusan pemilik): daftar galeri
                        // mematuhi folder terpilih, serve sebelumnya
                        // meloloskan semua video — token u: Base64 polos
                        // + ID berurutan membuat batas itu tak ada
                        // artinya. Validasi baca penuh tetap malas saat
                        // serve/thumbnail (openInputStream gagal ->
                        // notFound + invalidasi cache galeri).
                        val relative = mediaStoreRelativePath(uri)
                            ?: return@runCatching false
                        if (isVideoCollectionUri(uri)) {
                            // Baris tak terbaca = folder tak bisa
                            // dibuktikan -> tolak (fail-closed).
                            val row = mediaStoreRow(uri)
                                ?: return@runCatching false
                            return@runCatching MediaLibrary.isGalleryVideoAllowed(
                                StoragePrefs.getGalleryFolders(context),
                                row.dataPath, relative, row.volumeName,
                                MediaLibrary.externalRootPath()
                            )
                        }
                        // Koleksi LAIN (gambar/audio/unduhan) TIDAK ikut
                        // dilonggarkan (issue #1289): token u: hanya Base64
                        // polos sehingga klien bersesi bisa menempa token
                        // untuk URI pribadi apa pun — koleksi lain wajib
                        // di dalam root yang sama seperti jalur tulis,
                        // atau tercakup izin baca persisten (berkas yang
                        // dipilih pengguna untuk dibagikan).
                        // Sadar volume (issue #2507): RELATIVE_PATH
                        // relatif terhadap volume asal, bukan selalu
                        // primer — berkas SD berfolder senama tak boleh
                        // lolos lewat root primer.
                        ServerSecurity.isMediaStoreUriPathAllowedFast(
                            relative.trim('/'), mediaUriVolumeName(uri),
                            canonicalFsRoots(),
                            Permissions.hasFullAccess(context)
                        ) ||
                            context.contentResolver.persistedUriPermissions.any {
                                it.isReadPermission && it.uri == uri
                            }
                    } else {
                        // Di bawah API 29 MediaStore.Downloads belum ada; file sah
                        // aplikasi disimpan lewat path/SAF. Token u: MediaStore
                        // buatan = akses baca media umum -> wajib cocok dengan root.
                        val data = mediaStoreData(uri) ?: return@runCatching false
                        if (isVideoCollectionUri(uri)) {
                            // Saringan yang sama dengan scan API <29:
                            // DATA absolut (alias root + case-insensitive).
                            return@runCatching MediaLibrary.isGalleryVideoAllowed(
                                StoragePrefs.getGalleryFolders(context),
                                data, null, null,
                                MediaLibrary.externalRootPath()
                            )
                        }
                        isFsPathAllowed(data)
                    }
                }
                "com.android.externalstorage.documents",
                "com.android.providers.downloads.documents" -> ServerSecurity.isSafUriAllowed(
                    uri.authority,
                    uri.encodedPath,
                    context.contentResolver.persistedUriPermissions
                        .filter { it.isReadPermission }
                        .map { it.uri.authority.orEmpty() to it.uri.encodedPath.orEmpty() }
                )
                else -> false
            }
        }.getOrDefault(false)
    }

    /** Aksi destruktif MediaStore memakai batas root yang sama dengan FS;
     *  galeri boleh membaca koleksi umum, tapi tidak otomatis boleh menghapusnya. */
    private fun isMediaUriWritable(uri: Uri): Boolean =
        cachedUriVerdict(mediaUriWritableCache, uri) { isMediaUriWritableFresh(uri) }

    private fun isMediaUriWritableFresh(uri: Uri): Boolean {
        return runCatching {
            when (uri.authority) {
                MediaStore.AUTHORITY -> {
                    val fullAccess = Permissions.hasFullAccess(context)
                    if (Build.VERSION.SDK_INT >= 29) {
                        val relative = mediaStoreRelativePath(uri) ?: return@runCatching false
                        // Sadar volume (issue #2507), pola yang sama
                        // dengan vonis baca koleksi non-video.
                        ServerSecurity.isMediaStoreUriPathAllowedFast(
                            relative.trim('/'), mediaUriVolumeName(uri),
                            canonicalFsRoots(), fullAccess
                        )
                    } else {
                        val data = mediaStoreData(uri) ?: return@runCatching false
                        isFsPathAllowed(data)
                    }
                }
                "com.android.externalstorage.documents",
                "com.android.providers.downloads.documents" -> ServerSecurity.isSafUriAllowed(
                    uri.authority,
                    uri.encodedPath,
                    context.contentResolver.persistedUriPermissions
                        .filter { it.isWritePermission }
                        .map { it.uri.authority.orEmpty() to it.uri.encodedPath.orEmpty() }
                )
                else -> false
            }
        }.getOrDefault(false)
    }

    @Suppress("DEPRECATION")
    private fun mediaStoreData(uri: Uri): String? = runCatching {
        context.contentResolver.query(
            uri, arrayOf(MediaStore.MediaColumns.DATA), null, null, null
        )?.use { c ->
            if (c.moveToFirst()) c.getString(c.getColumnIndexOrThrow(MediaStore.MediaColumns.DATA)) else null
        }
    }.getOrNull()

    private fun statusObject(): JSONObject {
        // weakCredentials TIDAK ikut cache beku (issue #1873): keadaan
        // penyimpanan lemah berubah saat re-enkripsi start/simpan
        // berhasil — cache yang dibangun sebelum itu akan menyajikan
        // chip peringatan basi sampai read-only berubah.
        val weak = App.engine.hasWeakCredentialStorage()
        cachedStatusJson?.let { if (cachedStatusWeak == weak) return it }
        val obj = JSONObject()
        obj.put("port", listeningPort)
        obj.put("readOnly", StoragePrefs.isServerReadOnly(context))
        obj.put("weakCredentials", weak)
        obj.put("appVersion", appVersion)
        obj.put("appBuild", appBuild)
        cachedStatusJson = obj
        cachedStatusWeak = weak
        return obj
    }

    private fun readOnlyDenied(): Response =
        jsonResponse(JSONObject().put("ok", false).put("error", "Server is read-only"))

    // ---------- SSE: update real-time ----------

    private fun sseResponse(): Response {
        // Cap koneksi SSE: tiap koneksi menahan satu thread server seumur
        // koneksi; tanpa batas, klien di LAN bisa menguras thread/memori.
        // Semua subsistem lain di server ini sudah dibatasi (issue #162).
        // Klien resmi jatuh ke polling berkala bila SSE ditolak.
        val stream = SseStream(StoragePrefs.serverSessionSecret(context))
        synchronized(sseClients) {
            if (sseClients.size >= MAX_SSE_CLIENTS) {
                return jsonResponse(JSONObject().put("ok", false).put("error", "Too many event streams"))
            }
            sseClients.add(stream)
        }
        ensureSsePump()
        stream.push("data: ${downloadsPayload()}\n\n")
        val res = newChunkedResponse(
            Response.Status.OK,
            "text/event-stream; charset=utf-8",
            stream
        )
        res.addHeader("Cache-Control", "no-cache, no-transform")
        res.addHeader("Connection", "keep-alive")
        res.addHeader("X-Accel-Buffering", "no")
        return res
    }

    private val ssePumpLock = Any()

    /** Hash 64-bit FNV-1a untuk dedup frame SSE: hashCode() 32-bit bisa
     *  tabrakan sehingga update daftar tertunda sampai heartbeat berikutnya. */
    private fun frameHash64(s: String): Long {
        var h = -3750763034362895579L
        for (i in 0 until s.length) {
            h = h xor s[i].code.toLong()
            h *= 1099511628211L
        }
        return h
    }

    private fun ensureSsePump() {
        // Beberapa koneksi SSE datang bersamaan (tab/device ganda) bisa sama-
        // sama melewati cek `isActive` sebelum sseJob terisi -> dua pump kembar
        // yang push frame ganda ke semua klien. Kunci membuat hanya SATU pump.
        synchronized(ssePumpLock) {
            if (sseJob?.isActive == true) return
            sseJob = serverScope.launch {
                val me = coroutineContext[Job]
                val buildPayload = { withStatus: Boolean ->
                    val payload = JSONObject().put("items", itemsJson())
                    if (withStatus) payload.put("status", statusObject())
                    payload.toString()
                }
                val pushHeartbeat = {
                    runCatching {
                        // Heartbeat murni (issue #1442): frame komentar
                        // ringan tanpa membangun payload sama sekali.
                        sseLastPushAt = System.currentTimeMillis()
                        val closed = sseClients.filter { it.isClosed }
                        if (closed.isNotEmpty()) sseClients.removeAll(closed)
                        sseClients.forEach { it.push(": hb\n\n") }
                        val newlyClosed = sseClients.filter { it.isClosed }
                        if (newlyClosed.isNotEmpty()) sseClients.removeAll(newlyClosed)
                    }
                }
                val pushFrame = { payloadText: String ->
                    runCatching {
                        val now = System.currentTimeMillis()
                        val frameHash = frameHash64(payloadText)
                        val changed = frameHash != sseLastFrameHash
                        if (changed || now - sseLastPushAt > SSE_HEARTBEAT_MS) {
                            sseLastFrameHash = frameHash
                            sseLastPushAt = now
                            // Heartbeat tanpa perubahan memakai frame
                            // komentar SSE ringan (issue #1307): payload
                            // penuh (daftar item + status) sebelumnya
                            // dikirim ulang utuh tiap 3 detik ke semua
                            // klien walau identik. Frame komentar
                            // diabaikan EventSource secara spesifikasi,
                            // cukup untuk menjaga koneksi tetap hidup.
                            val frame = if (changed) "data: $payloadText\n\n" else ": hb\n\n"
                            val closed = sseClients.filter { it.isClosed }
                            if (closed.isNotEmpty()) sseClients.removeAll(closed)
                            sseClients.forEach { it.push(frame) }
                            val newlyClosed = sseClients.filter { it.isClosed }
                            if (newlyClosed.isNotEmpty()) sseClients.removeAll(newlyClosed)
                        }
                    }
                }
                try {
                    // Tick 1 detik hanya membangun JSON setelah throttle terpenuhi.
                    // Ini menutup celah lama: perubahan yang tertahan throttle tidak
                    // perlu menunggu ticker status 10 dtk.
                    var tick = 0
                    var lastBuiltSig = 0L
                    while (true) {
                        delay(1_000)
                        tick++
                        val pruneTick = tick % 10 == 0
                        if (pruneTick) {
                            runCatching { pruneCompletedUploads() }
                            runCatching { pruneFsStats() }
                        }
                        // Cabut stream yang secret sesinya sudah tak berlaku
                        // (issue #731): pinOk hanya memeriksa saat koneksi
                        // dibuka, jadi rotasi secret (logout / ganti PIN)
                        // tak pernah mencapai stream yang sudah terbuka dan
                        // klien lama terus menerima snapshot unduhan. Secret
                        // kini dibandingkan tiap tick; stream yang secret
                        // tangkapannya berbeda ditutup dan dibuang. Baca
                        // prefs yang gagal menunda pencabutan ke tick
                        // berikutnya, bukan membunuh pump.
                        val currentSecret = runCatching {
                            StoragePrefs.serverSessionSecret(context)
                        }.getOrNull()
                        if (currentSecret != null) {
                            val revoked = sseClients.filter {
                                it.authorizedSecret != currentSecret
                            }
                            if (revoked.isNotEmpty()) {
                                revoked.forEach { it.closeStream() }
                                sseClients.removeAll(revoked)
                            }
                        }
                        if (sseClients.isEmpty()) {
                            delay(1_000)
                            // Cek kosong kedua + null atomik dalam satu kunci
                            // (issue #2059): cek di luar lock membiarkan klien
                            // baru tiba di jendela cek-kunci — ia masuk
                            // sseClients lalu ensureSsePump melihat sseJob
                            // masih aktif dan tak memulai pump baru, lalu
                            // pump lama me-null-kan sseJob dan keluar; klien
                            // itu tertinggal tanpa update live sampai ada
                            // klien lain atau muat ulang. Di dalam kunci
                            // yang sama dengan ensureSsePump, klien yang
                            // tiba sebelum kunci dipegang terlihat tidak
                            // kosong (pump bertahan), dan yang tiba sesudah
                            // kunci dilepas melihat sseJob sudah null lalu
                            // memulai pump baru. Cek identitas tetap dijaga:
                            // null polos di luar lock bisa menghapus job pump
                            // BARU yang baru ditugaskan thread lain (pump
                            // yatim jalan tanpa terlacak + pump ganda saat
                            // ensureSsePump dipanggil lagi).
                            val keluar = synchronized(ssePumpLock) {
                                if (sseJob === me && sseClients.isEmpty()) {
                                    sseJob = null
                                    true
                                } else {
                                    false
                                }
                            }
                            if (keluar) return@launch
                        }
                        val nowThrottle = System.currentTimeMillis()
                        if (nowThrottle - sseLastPushAt < SSE_MIN_INTERVAL_MS) continue
                        // Signature daftar tick ini adalah bukti berubah
                        // (issue #1442): keputusan heartbeat dan berubah
                        // tak lagi membayar serialisasi JSON penuh + hash
                        // string — payload hanya dibangun saat item berubah
                        // atau pada tick status (statusObject bisa berubah
                        // tanpa item berubah; di sana hash frame tetap
                        // menjadi pembanding, 10 detik sekali saja).
                        val currentSig = itemsSignature(App.engine.items.value)
                        val heartbeatDue = nowThrottle - sseLastPushAt > SSE_HEARTBEAT_MS
                        if (currentSig != lastBuiltSig) {
                            pushFrame(buildPayload(pruneTick))
                            lastBuiltSig = currentSig
                        } else if (pruneTick) {
                            pushFrame(buildPayload(true))
                        } else if (heartbeatDue) {
                            pushHeartbeat()
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                }
            }
        }
    }

    /** Terbitkan token unduh ZIP sekali-pakai (120 detik) untuk fallback anchor.
     *  Dipanggil via XHR ber-header + cookie sesi valid (di dalam cabang pinOk),
     *  sehingga CSRF tag-img tak bisa mencetaknya; tokennya pun tak terbaca
     *  lintas-origin tanpa CORS. */
    private fun mintZipDlToken(session: IHTTPSession): Response {
        // Token terikat target yang dinyatakan klien saat mencetak
        // (issue #3056): tanpa target sah tak ada token, supaya
        // token tak bisa dipakai memicu ZIP path mana pun.
        val targetKey = ServerSecurity.zipTokenTargetKeyForUrl(
            session.param("for").orEmpty()
        ) ?: return jsonResponse(
            JSONObject().put("ok", false).put("error", "ZIP target required")
        )
        val token = UUID.randomUUID().toString().replace("-", "")
        // Penuh sesudah prune = tolak pencetakan baru (issue #899),
        // meniru token share #235: token yang sudah diterbitkan dan
        // belum kedaluwarsa tak boleh dibunuh diam-diam oleh pencetakan
        // lain. Cek + sisip atomik dalam satu monitor peta agar dua
        // pencetakan paralel tak sama-sama lolos melewati kuota.
        val full = synchronized(zipDlTokens) {
            pruneZipDlTokens()
            if (zipDlTokens.size >= MAX_ZIP_DL_TOKENS) {
                true
            } else {
                zipDlTokens[token] = ZipDlToken(
                    System.currentTimeMillis() + ZIP_DL_TTL_MS, targetKey
                )
                false
            }
        }
        if (full) {
            return jsonResponse(
                JSONObject().put("ok", false)
                    .put("error", "Too many active ZIP download tokens. Try again shortly.")
            )
        }
        return jsonResponse(JSONObject().put("ok", true).put("zt", token))
    }

    private fun forbiddenResponse(): Response = newFixedLengthResponse(
        Response.Status.FORBIDDEN, "text/plain; charset=utf-8", "Forbidden"
    )

    /** Kunci target ZIP request ini untuk ikatan token `zt`
     *  (issue #3056), dari parameter sesi yang sama dengan yang
     *  dinyatakan klien saat mencetak token. */
    private fun zipSessionTargetKey(session: IHTTPSession): String? =
        ServerSecurity.zipTokenTargetKey(session.uri, session.parameters)

    /** Intip token `zt` tanpa mengonsumsi: dipakai gerbang awal serve()
     *  (issue #1190). Konsumsi sungguhan baru terjadi di titik sajian
     *  ZIP, jadi token tidak hangus oleh penolakan PIN (401) yang
     *  dinilai sesudah gerbang. Token hanya mengintip lolos untuk
     *  target ikatannya (issue #3056); token terbakar hanya untuk
     *  Range lanjutan target yang sama. */
    private fun peekZipDlTokenFor(session: IHTTPSession): Boolean {
        if (session.method != Method.GET || !ServerSecurity.isZipSideEffectUri(session.uri)) return false
        val token = session.param("zt")?.trim().orEmpty()
        if (token.isEmpty()) return false
        val targetKey = zipSessionTargetKey(session) ?: return false
        val now = System.currentTimeMillis()
        val live = zipDlTokens[token]
        if (live != null) {
            return now <= live.expiresAt && live.targetKey == targetKey
        }
        // Token terbakar (issue #1240): hanya request Range lanjutan
        // target yang sama yang boleh lewat — inisiasi unduhan baru
        // atau ZIP path lain dengannya ditolak di sini, sehingga zt
        // yang bocor tak bisa memulai unduhan (issue #3056).
        val burned = zipDlBurnedTokens[token] ?: return false
        if (now > burned.expiresAt || burned.targetKey != targetKey) return false
        // Lanjutan sungguhan berarti offset > 0 (issue #1266): Range
        // bytes=0- adalah unduhan utuh dari awal, bukan lanjutan.
        return zipRangeStart(session) > 0
    }

    /** Offset awal header Range sesi (semantik di zipRangeStartOf,
     *  MediaStream.kt). Dipakai gerbang token ZIP agar "lanjutan"
     *  dinilai dari offset, bukan sekadar keberadaan header
     *  (issue #1266). */
    private fun zipRangeStart(session: IHTTPSession): Long =
        zipRangeStartOf(session.headers["range"])

    /** Gerbang titik sajian ZIP (issue #1240, diikat target dan
     *  dikonsumsi pemakaian pertama issue #3056): handler hanya
     *  terjangkau dari cabang pinOk dispatch, jadi request tanpa
     *  zt (jalur sesi XHR) selalu lolos. Token hidup yang dibawa
     *  request PERTAMA range apa pun — termasuk Range offset > 0
     *  yang dulu membiarkannya hidup untuk memicu ZIP berulang —
     *  dikonsumsi dan dipindah ke peta terbakar dengan ikatan
     *  target yang sama; sesudah itu hanya Range lanjutan target
     *  itu yang dikenali sampai kedaluwarsa. Target yang tak
     *  cocok ditolak TANPA membakar token sah pemiliknya. */
    private fun zipServeAllowed(session: IHTTPSession): Boolean {
        val token = session.param("zt")?.trim().orEmpty()
        if (token.isEmpty()) return true
        val targetKey = zipSessionTargetKey(session) ?: return false
        val now = System.currentTimeMillis()
        val live = zipDlTokens[token]
        if (live != null) {
            if (now > live.expiresAt || live.targetKey != targetKey) {
                return false
            }
            // Konsumsi atomik: hanya pemenang remove yang membakar;
            // request paralel target sama yang kalah melihat token
            // terbakar di bawah (lanjutan range-nya tetap sah).
            if (!zipDlTokens.remove(token, live)) {
                val burned = zipDlBurnedTokens[token]
                return burned != null && now <= burned.expiresAt &&
                    burned.targetKey == targetKey &&
                    zipRangeStart(session) > 0
            }
            // Peta terbakar ikut dibatasi (issue #1267): prune yang
            // kedaluwarsa dulu, lalu buang yang paling cepat
            // kedaluwarsa sampai di bawah cap — siklus cetak-bakar
            // sesi sah tak boleh menumbuhkannya tanpa batas di
            // jendela TTL.
            synchronized(zipDlBurnedTokens) {
                pruneZipDlTokens()
                while (zipDlBurnedTokens.size >= MAX_ZIP_DL_BURNED_TOKENS) {
                    val oldest = zipDlBurnedTokens.entries
                        .minByOrNull { it.value.expiresAt } ?: break
                    zipDlBurnedTokens.remove(oldest.key)
                }
                zipDlBurnedTokens[token] = live
            }
            return true
        }
        val burned = zipDlBurnedTokens[token] ?: return false
        return now <= burned.expiresAt && burned.targetKey == targetKey &&
            zipRangeStart(session) > 0
    }

    private fun pruneZipDlTokens() {
        val now = System.currentTimeMillis()
        zipDlTokens.entries.removeIf { it.value.expiresAt < now }
        zipDlBurnedTokens.entries.removeIf { it.value.expiresAt < now }
    }

    // ---------- Berbagi file via tautan sementara ----------

    /** Cap isi berkas untuk tautan share (issue #1588, diperkuat
     *  #2870): inode:ukuran:mtime:ctime via
     *  ServerSecurity.shareContentStamp, seluruhnya dari SATU
     *  stat (issue #2949) -- mengambil ukuran/mtime terpisah
     *  dari stat bisa melahirkan cap hibrida dua isi berbeda.
     *  mtime/ctime beresolusi nanodetik di API 27+ (st_mtim/
     *  st_ctim), detik di bawahnya -- di API <27 pemanggil
     *  menempelkan hash sampel isi (issue #2991) supaya timpa
     *  di tempat dalam detik yang sama tetap mengubah cap;
     *  stat gagal -> inode/ctime null dan cap gagal-tertutup
     *  di isShareStampMatch. */
    private fun shareStampFromStat(stat: android.system.StructStat): String {
        val mtime: Long
        val ctime: Long
        if (android.os.Build.VERSION.SDK_INT >=
            android.os.Build.VERSION_CODES.O_MR1
        ) {
            mtime = stat.st_mtim.tv_sec * 1_000L +
                stat.st_mtim.tv_nsec / 1_000_000L
            ctime = stat.st_ctim.tv_sec * 1_000_000_000L +
                stat.st_ctim.tv_nsec
        } else {
            mtime = stat.st_mtime * 1_000L
            ctime = stat.st_ctime * 1_000_000_000L
        }
        return ServerSecurity.shareContentStamp(
            stat.st_ino, stat.st_size, mtime, ctime
        )
    }

    private fun shareStampFor(file: File): String {
        val stat = runCatching {
            android.system.Os.stat(file.absolutePath)
        }.getOrNull()
        val base = if (stat != null) {
            shareStampFromStat(stat)
        } else {
            ServerSecurity.shareContentStamp(
                null, file.length(), file.lastModified(), null
            )
        }
        if (android.os.Build.VERSION.SDK_INT >=
            android.os.Build.VERSION_CODES.O_MR1
        ) {
            return base
        }
        // API <27 (issue #2991): cap stat hanya beresolusi
        // detik, jadi tempelkan hash sampel isi dari FD yang
        // dibuka tanpa-follow; gagal membuka/meng-hash menjadi
        // sentinel gagal-tertutup, bukan cap detik polos.
        val opened = runCatching { openNoFollowInput(file) }.getOrNull()
            ?: return ServerSecurity.shareStampWithSampleHash(base, null)
        return opened.use { input ->
            val fdStamp = shareStampForFd(input.fd)
            if (fdStamp == null) {
                ServerSecurity.shareStampWithSampleHash(base, null)
            } else {
                ServerSecurity.shareStampWithSampleHash(
                    fdStamp.first,
                    shareSampleHash(input.channel, fdStamp.second)
                )
            }
        }
    }

    /** Hash SHA-256 sampel isi kepala/tengah/ekor (issue
     *  #2991) lewat bacaan posisional kanal: posisi stream
     *  sajian tak bergerak, jadi aman dihitung dari FD yang
     *  akan disajikan. Null bila bacaan gagal/berkas menyusut
     *  di tengah -- pemanggil menjadikannya sentinel
     *  gagal-tertutup. */
    private fun shareSampleHash(
        channel: java.nio.channels.FileChannel,
        size: Long
    ): String? = runCatching {
        val digest = sha256Digest()
        val buffer = java.nio.ByteBuffer.allocate(64 * 1024)
        for ((offset, length) in ServerSecurity.shareSampleRanges(size)) {
            var done = 0L
            while (done < length) {
                buffer.clear()
                buffer.limit(
                    minOf(buffer.capacity().toLong(), length - done).toInt()
                )
                val read = channel.read(buffer, offset + done)
                if (read <= 0) return null
                buffer.flip()
                digest.update(buffer)
                done += read
            }
        }
        Hex.encode(digest.digest()).take(32)
    }.getOrNull()

    /** Cap kini dalam bentuk yang sama dengan cap tersimpan
     *  (issue #2991): bila cap tersimpan ber-hash sampel,
     *  hitung hash yang sama dari kanal FD yang dibuka;
     *  cap lama 4 komponen dibandingkan polos seperti
     *  sebelumnya. */
    private fun shareCurrentStamp(
        stored: String,
        fdStamp: Pair<String, Long>,
        channel: java.nio.channels.FileChannel
    ): String =
        if (ServerSecurity.shareStampHasSampleHash(stored)) {
            ServerSecurity.shareStampWithSampleHash(
                fdStamp.first,
                shareSampleHash(channel, fdStamp.second)
            )
        } else {
            fdStamp.first
        }

    /** Cap isi + ukuran dari FD yang SUDAH dibuka (issue #2949):
     *  fstat mengikat cap ke inode yang benar-benar akan
     *  disajikan, bukan ke path yang bisa diganti via rename di
     *  antara cek cap dan open. Null bila fstat gagal atau FD
     *  bukan berkas reguler -- pemanggil gagal-tertutup. */
    private fun shareStampForFd(
        fd: java.io.FileDescriptor
    ): Pair<String, Long>? {
        val stat = runCatching { android.system.Os.fstat(fd) }.getOrNull()
            ?: return null
        if (!android.system.OsConstants.S_ISREG(stat.st_mode)) return null
        return shareStampFromStat(stat) to stat.st_size
    }

    /** Cap isi contentUri dari FD provider saat tautan dibuat
     *  (issue #2949): berkas reguler di balik AFD diikat cap
     *  inode yang sama seperti berkas path, supaya penyajian
     *  bisa memverifikasi FD yang dibuka. Null bila provider
     *  tak memberi AFD berkas reguler utuh -- pemanggil jatuh
     *  ke cap URI query lama. */
    private fun shareFdStampForUri(contentUri: String): String? {
        val uri = contentUri.toUri()
        if (!isMediaUriAllowed(uri)) return null
        val afd = runCatching {
            context.contentResolver.openAssetFileDescriptor(uri, "r")
        }.getOrNull() ?: return null
        return afd.use {
            val stamp = shareStampForFd(it.fileDescriptor)
            // AFD irisan (length != ukuran berkas) tak diikat cap
            // berkas utuh: total sajian dan cap harus seisi.
            if (stamp == null ||
                (it.length >= 0 && it.length != stamp.second)
            ) {
                null
            } else if (android.os.Build.VERSION.SDK_INT >=
                android.os.Build.VERSION_CODES.O_MR1
            ) {
                stamp.first
            } else {
                // API <27 (issue #2991): tempelkan hash sampel
                // isi seperti cap berkas path. Pembungkus
                // FileInputStream sengaja tak ditutup -- FD-nya
                // milik AFD yang ditutup use{} ini.
                ServerSecurity.shareStampWithSampleHash(
                    stamp.first,
                    shareSampleHash(
                        FileInputStream(it.fileDescriptor).channel,
                        stamp.second
                    )
                )
            }
        }
    }

    /** Cap isi item contentUri (issue #2352): query SIZE/DISPLAY_NAME/
     *  DATE_MODIFIED provider; kolom yang tak disediakan provider
     *  jatuh ke sentinel -1 yang gagal-tertutup di vonis cap
     *  (issue #3052), bukan ikatan ukuran+nama saja. */
    private fun shareStampForUri(contentUri: String): String {
        val uri = contentUri.toUri()
        var size = -1L
        var mtime = -1L
        var name = ""
        runCatching {
            context.contentResolver.query(
                uri,
                arrayOf(
                    android.provider.OpenableColumns.SIZE,
                    android.provider.OpenableColumns.DISPLAY_NAME,
                    MediaStore.MediaColumns.DATE_MODIFIED
                ),
                null, null, null
            )?.use { c ->
                if (c.moveToFirst()) {
                    val iSize = c.getColumnIndex(android.provider.OpenableColumns.SIZE)
                    if (iSize >= 0 && !c.isNull(iSize)) size = c.getLong(iSize)
                    val iName = c.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                    if (iName >= 0) name = c.getString(iName).orEmpty()
                    val iMod = c.getColumnIndex(MediaStore.MediaColumns.DATE_MODIFIED)
                    if (iMod >= 0 && !c.isNull(iMod)) mtime = c.getLong(iMod)
                }
            }
        }
        if (size < 0) {
            size = runCatching {
                context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { it.length } ?: -1L
            }.getOrDefault(-1L)
        }
        return ServerSecurity.shareUriStamp(contentUri, size, mtime, name)
    }

    private fun createShare(session: IHTTPSession): Response {
        if (StoragePrefs.isServerReadOnly(context)) return readOnlyDenied().closeConnection()
        val params = readForm(session, allowMultipart = false)
        val id = params["id"].orEmpty()
        val item = App.engine.items.value.find {
            it.id == id && it.state == DownloadState.COMPLETED
        } ?: return jsonResponse(JSONObject().put("ok", false).put("error", "file not found"))
        // Berkas path yang sudah hilang/di luar root hanya akan
        // menghasilkan tautan mati 404 saat dibuka (issue #3052):
        // tolak saat dibuat, sejajar vonis serveShare.
        if (!item.filePath.isNullOrEmpty()) {
            val file = File(item.filePath)
            val canon = runCatching { file.canonicalPath }.getOrNull()
            if (!file.isFile || canon == null || !isFsPathAllowed(canon)) {
                return jsonResponse(
                    JSONObject().put("ok", false).put("error", "file not found")
                )
            }
        }
        synchronized(shareLock) { pruneShares() }
        val token = UUID.randomUUID().toString().replace("-", "")
        val expiresAt = System.currentTimeMillis() + SHARE_TTL_MS
        // Ikat tautan ke ISI saat dibuat (issue #1588): cap
        // inode:ukuran:mtime:ctime dari berkas saat ini; item
        // contentUri diikat cap URI (issue #2352), bukan cap kosong.
        val stamp = when {
            !item.filePath.isNullOrEmpty() -> shareStampFor(File(item.filePath))
            !item.contentUri.isNullOrEmpty() ->
                shareFdStampForUri(item.contentUri)
                    ?: shareStampForUri(item.contentUri)
            else -> ""
        }
        // Cap yang tak bisa cocok dengan dirinya sendiri = item
        // tanpa ikatan isi yang bisa diverifikasi (cap kosong,
        // stat gagal, query URI sentinel -1; issue #3052): tolak
        // pembuatan, jangan cetak tautan 24 jam yang mati saat
        // dibuka atau menyajikan isi tanpa ikatan.
        if (!ServerSecurity.isShareStampMatch(stamp, stamp)) {
            return jsonResponse(
                JSONObject().put("ok", false)
                    .put("error", "file has no shareable location")
            )
        }
        // Penuh sesudah prune = tolak pembuatan baru (#235): dulu entri
        // ber-expiresAt terdekat dibuang diam-diam, jadi mencetak share
        // sampah bisa mematikan tautan sah yang sedang beredar.
        val full = synchronized(shareLock) {
            if (shareTokens.size >= MAX_SHARE_TOKENS) {
                true
            } else {
                shareTokens[token] = ShareEntry(item.id, expiresAt, stamp)
                false
            }
        }
        if (full) {
            return jsonResponse(
                JSONObject().put("ok", false)
                    .put("error", "Too many active share links. Revoke one or wait for expiry.")
            )
        }
        appendLog("SHARE CREATED: ${item.fileName} (valid for $SHARE_TTL_HOURS hours)")
        return jsonResponse(
            JSONObject().put("ok", true)
                .put("token", token)
                .put("expiresInHours", SHARE_TTL_HOURS)
        )
    }

    /** Cabut satu tautan share per token (#235): sebelumnya pemilik tak
     *  punya cara membatalkan tautan yang terlanjur tersebar selain
     *  menunggu kedaluwarsa 24 jam. Token adalah rahasia pembawa —
     *  jangan dicatat ke log. */
    private fun revokeShare(session: IHTTPSession): Response {
        if (StoragePrefs.isServerReadOnly(context)) return readOnlyDenied().closeConnection()
        val params = readForm(session, allowMultipart = false)
        val token = params["token"].orEmpty()
        if (token.isEmpty()) {
            return jsonResponse(JSONObject().put("ok", false).put("error", "token required"))
        }
        val removed = synchronized(shareLock) { shareTokens.remove(token) != null }
        if (removed) appendLog("SHARE REVOKED")
        return jsonResponse(JSONObject().put("ok", removed))
    }

    /** Daftar share aktif untuk UI (#259): hanya metadata + id pendek
     *  turunan hash — token pembawa tidak pernah keluar lewat endpoint
     *  ini. Tanpa daftar ini pemilik tidak bisa mencabut tautan lama
     *  sesudah reload halaman, dan kuota 256 terkunci sampai semua
     *  token kedaluwarsa sendiri. */
    private fun listShares(session: IHTTPSession): Response {
        synchronized(shareLock) { pruneShares() }
        val items = App.engine.items.value.associateBy { it.id }
        val arr = JSONArray()
        synchronized(shareLock) {
            shareTokens.entries.sortedBy { it.value.expiresAt }.forEach { (token, entry) ->
                arr.put(
                    JSONObject()
                        .put("sid", ServerSecurity.shareShortId(token))
                        .put("name", items[entry.itemId]?.fileName ?: "(file no longer listed)")
                        .put("expiresAt", entry.expiresAt)
                )
            }
        }
        // "now" = jam server dalam epoch yang sama dengan expiresAt,
        // agar klien menghitung sisa waktu terhadap jam yang benar
        // (issue #1035) — jam perangkat pembuka halaman bisa meleset.
        return jsonResponse(
            JSONObject().put("ok", true).put("shares", arr)
                .put("now", System.currentTimeMillis())
        )
    }

    /** Cabut share per id pendek dari daftar (#259): pasangan
     *  revokeShare untuk token yang dibuat pada sesi halaman lain.
     *  Id yang cocok ke lebih dari satu token ditolak (tabrakan hash
     *  tak boleh mencabut tautan yang salah). */
    private fun revokeShareById(session: IHTTPSession): Response {
        if (StoragePrefs.isServerReadOnly(context)) return readOnlyDenied().closeConnection()
        val params = readForm(session, allowMultipart = false)
        val sid = params["sid"].orEmpty()
        if (sid.isEmpty()) {
            return jsonResponse(JSONObject().put("ok", false).put("error", "id required"))
        }
        val removed = synchronized(shareLock) {
            val matches = shareTokens.keys.filter {
                ServerSecurity.shareShortId(it) == sid
            }
            if (matches.size == 1) shareTokens.remove(matches[0]) != null else false
        }
        if (removed) appendLog("SHARE REVOKED")
        return jsonResponse(JSONObject().put("ok", removed))
    }

    private fun pruneShares() {
        val now = System.currentTimeMillis()
        val iter = shareTokens.entries.iterator()
        while (iter.hasNext()) {
            if (ServerSecurity.isShareExpired(iter.next().value.expiresAt, now)) iter.remove()
        }
    }


    private fun serveShare(session: IHTTPSession): Response {
        val token = session.uri.removePrefix("/share/").trim()
        if (token.isEmpty()) return notFound()
        // Satu lock dengan createShare/snapshotShares: prune + baca di luar
        // lock bisa beradu dengan eviksi tertua paralel (entri baru terbuang).
        val entry = synchronized(shareLock) {
            pruneShares()
            shareTokens[token]
        } ?: return notFound()
        val item = App.engine.items.value.find {
            it.id == entry.itemId && it.state == DownloadState.COMPLETED
        } ?: return notFound()
        val input: InputStream
        val total: Long
        if (!item.filePath.isNullOrEmpty()) {
            val file = File(item.filePath)
            // Validasi kanonikal seperti serveFile: symlink ke luar root tak
            // boleh bocor lewat tautan share (berlaku 24 jam, tanpa PIN).
            val canon = runCatching { file.canonicalPath }.getOrNull()
            if (!file.exists() || !file.isFile || canon == null || !isFsPathAllowed(canon)) {
                return notFound()
            }
            // Kanonikal induk tepercaya (issue #2078, pola serveFile):
            // induk yang
            // ditukar symlink di antara cap dan open membuat open
            // menyajikan berkas korban lewat tautan share 24 jam tanpa
            // PIN — tangkap kanonikal induk sebelum open, verifikasi
            // ulang sesudah open.
            val parent = file.parentFile
            // (issue #2265) Turunkan dari canon yang SUDAH dinilai,
            // bukan tangkapan ulang sesudah vonis: tangkapan ulang
            // bisa menangkap induk korban hasil penukaran, lalu
            // verifikasi ulang membandingkan korban dengan korban.
            val parentCanon = File(canon).parent ?: return notFound()
            // Ikatan isi (issue #1588, diikat FD issue #2949):
            // tautan dibuat untuk ISI saat itu -- berkas yang
            // tertimpa/diganti di path yang sama tak boleh tersaji
            // lewat tautan lama. Cap TIDAK dicek di path sebelum
            // open (cek-lalu-open: rename di jendelanya menyajikan
            // isi baru); cap diverifikasi dari fstat FD yang
            // sudah dibuka di bawah.
            // Open terbungkus (issue #827): berkas terhapus di antara
            // cek dan open dulu lolos sebagai 500 + CrashLog, bukan 404.
            // Bukaan atomik tanpa-follow (issue #2003, pola #1945):
            // symlink yang ditanam pada komponen akhir membuat open
            // gagal (ELOOP), bukan menyajikan isi target lewat
            // tautan share 24 jam tanpa PIN.
            val openedFile = try {
                openNoFollowInput(file)
            } catch (_: Exception) {
                return notFound()
            }
            input = openedFile
            if (!dirStillCanonical(parent, parentCanon)) {
                runCatching { openedFile.close() }
                return notFound()
            }
            val fdStamp = shareStampForFd(openedFile.fd)
            if (fdStamp == null ||
                !ServerSecurity.isShareStampMatch(
                    entry.stamp,
                    shareCurrentStamp(
                        entry.stamp, fdStamp, openedFile.channel
                    )
                )
            ) {
                runCatching { openedFile.close() }
                return notFound()
            }
            // Total dari FD yang dibuka (issue #1044, pola #792/#815):
            // tautan share hidup 24 jam tanpa PIN — jendela timpaannya
            // paling lebar di antara semua jalur serve. Ukuran kanal
            // wajib sama dengan ukuran fstat cap: berubah di antara
            // keduanya berarti isi sedang ditimpa, gagal-tertutup.
            total = runCatching { openedFile.channel.size() }.getOrElse {
                runCatching { openedFile.close() }
                return notFound()
            }
            if (total != fdStamp.second) {
                runCatching { openedFile.close() }
                return notFound()
            }
        } else if (!item.contentUri.isNullOrEmpty()) {
            // Ikatan isi contentUri (issue #2352, diikat FD issue
            // #2949): AFD dibuka DULU, cap diverifikasi sesudahnya
            // -- cap berkas dari fstat FD itu sendiri, cap URI
            // lama dari query sesudah open (isi yang tertukar
            // sesudah open tak mengubah FD yang disajikan; yang
            // tertukar sebelumnya membuat query tak cocok).
            val uri = item.contentUri.toUri()
            if (!isMediaUriAllowed(uri)) return notFound()
            val afd = runCatching {
                context.contentResolver.openAssetFileDescriptor(uri, "r")
            }.getOrNull()
            val fdStamp = afd?.let { shareStampForFd(it.fileDescriptor) }
            if (afd != null && (afd.length >= 0 || fdStamp != null)) {
                val stampOk = when {
                    // Cap kosong gagal-tertutup (issue #2991):
                    // tak ada ikatan isi yang bisa diverifikasi.
                    entry.stamp.isEmpty() -> false
                    entry.stamp.startsWith("uri:") ->
                        ServerSecurity.isShareStampMatch(
                            entry.stamp, shareStampForUri(item.contentUri)
                        )
                    else -> fdStamp != null &&
                        ServerSecurity.isShareStampMatch(
                            entry.stamp,
                            shareCurrentStamp(
                                entry.stamp, fdStamp,
                                // Pembungkus tak ditutup: FD milik
                                // AFD; bacaan posisional tak
                                // menggeser posisi sajian.
                                FileInputStream(afd.fileDescriptor)
                                    .channel
                            )
                        )
                }
                if (!stampOk) {
                    runCatching { afd.close() }
                    return notFound()
                }
                input = try {
                    afd.createInputStream()
                } catch (_: Exception) {
                    runCatching { afd.close() }
                    return notFound()
                }
                total = if (afd.length >= 0) afd.length else fdStamp!!.second
            } else {
                // Provider tanpa AFD terukur: cap berkas tak bisa
                // diikat FD, gagal-tertutup; cap URI lama memakai
                // jalur stream lama sesudah cek query.
                runCatching { afd?.close() }
                if (entry.stamp.isNotEmpty() &&
                    !entry.stamp.startsWith("uri:")
                ) {
                    return notFound()
                }
                if (!ServerSecurity.isShareStampMatch(
                        entry.stamp, shareStampForUri(item.contentUri)
                    )
                ) {
                    return notFound()
                }
                val opened = openContentUriStream(item) ?: return notFound()
                input = opened.first
                total = opened.second
            }
        } else {
            return notFound()
        }
        return try {
            streamMedia(
                name = item.fileName,
                mime = MimeTypes.forFile(item.fileName),
                input = input,
                total = total,
                rangeHeader = session.headers["range"],
                download = true
            )
        } catch (e: Exception) {
            runCatching { input.close() }
            throw e
        }
    }

    /** Jalur thumbnail bersama untuk remote dan galeri native agar decode,
     * lock per-file, dan cache disk tidak diduplikasi dua implementasi. */
    fun galleryThumbFile(raw: String): File? = safeRun("galleryThumb") {
        getOrCreateThumb(context, raw, ::isFsPathAllowed, ::isMediaUriAllowed)
    }

    /** ID dokumen hibah tulis SAF persisten untuk diagnostik log
     *  server (issue #2424): membedakan hibah belum tercatat dari
     *  hibah ada tetapi tak menaungi folder tujuan. */
    private fun safGrantDocIds(): List<String> = runCatching {
        context.contentResolver.persistedUriPermissions
            .filter { it.isWritePermission }
            .mapNotNull {
                runCatching {
                    android.provider.DocumentsContract.getTreeDocumentId(it.uri)
                }.getOrNull()
            }
    }.getOrDefault(emptyList())

    fun appendLog(message: String) = serverLog.append(
        // Sensor rahasia di SEMUA baris log (issue #1658): pesan error
        // mentah (URL bertanda tangan, path) masuk lewat logEvent dari
        // banyak jalur — redaksi di corong ini menutup semuanya
        // sekaligus, termasuk jalur yang akan datang. Idempotent atas
        // baris yang sudah teredaksi di appendRequestLog; buffer log
        // adalah sumber ekspor TXT yang sama (dipakai juga #1657).
        ServerSecurity.redactLogMessageForAppend(message).replace(LOG_SANITIZE_RE, " ")
    )

    fun logVersion(): Long = serverLog.version()

    fun snapshotLog(): String = serverLog.snapshot()

    /** Baris log untuk dibawa ke instance baru saat restart (issue
     *  #533). Baris tidak pernah memuat newline (appendLog
     *  menyanitasinya), jadi membelah snapshot aman. */
    internal fun snapshotLogLines(): List<String> =
        serverLog.snapshot().split('\n').filter { it.isNotEmpty() }

    internal fun restoreLogLines(lines: List<String>) = serverLog.restore(lines)

    fun clearLog() = serverLog.clear()

    private fun logError(e: Throwable) {
        // Redaksi baris log server: pesan exception bisa memuat URL
        // bertanda tangan / token — appendLog meredaksi (dan memotong
        // sebelum redaksi, issue #2866) semua baris yang masuk buffer,
        // jadi tak perlu redaksi terpisah atas pesan utuh di sini.
        appendLog("ERROR ${e.message}")
        // Throttle crash.log per tanda tangan (issue #1689): exception
        // serve yang berulang (mis. endpoint rusak dihantam loop)
        // menulis stack trace lengkap tiap kali dan mengusir bukti
        // crash sungguhan dari jendela 100 KB.
        val signature = serveCrashSignature(e)
        val now = System.currentTimeMillis()
        if (shouldLogServeCrash(signature, now, serveCrashLastLogged)) {
            if (!serveCrashLastLogged.containsKey(signature) &&
                serveCrashLastLogged.size >= MAX_SERVE_CRASH_SIGNATURES
            ) {
                serveCrashLastLogged.minByOrNull { it.value }?.key?.let {
                    serveCrashLastLogged.remove(it)
                }
            }
            serveCrashLastLogged[signature] = now
            CrashLog.append(context, "serve", e)
        }
    }

    /** Wrapper runCatching + logError: supaya error tidak hilang diam-diam. */
    private inline fun <T> safeRun(tag: String = "", crossinline block: () -> T): T? {
        return runCatching { block() }.onFailure { e ->
            logError(e)
            if (tag.isNotEmpty()) appendLog("  \u2193 $tag")
        }.getOrNull()
    }

    private fun jsonResponse(obj: JSONObject): Response {
        return newFixedLengthResponse(
            Response.Status.OK,
            "application/json; charset=utf-8",
            obj.toString()
        )
    }

    private fun secureHeaders(response: Response) {
        response.addHeader("X-Content-Type-Options", "nosniff")
        response.addHeader("Referrer-Policy", "no-referrer")
        response.addHeader("Permissions-Policy", "camera=(), microphone=(), geolocation=()")
        // CSP untuk SEMUA respons HTML (issue #1864): dulu hanya "/",
        // sehingga halaman login (POST /api/login yang gagal
        // mengembalikan loginPage) dan redirect login/logout ber-body
        // HTML tak mendapatkannya. Halaman login hanya memakai <style>
        // inline (diizinkan 'unsafe-inline') + form POST ke /api/login
        // (form-action 'self'), tanpa skrip inline maupun resource
        // luar — jadi CSP yang sama aman di sana. 'unsafe-inline'
        // tetap dipertahankan: remote web satu file dengan skrip
        // inline, menghapusnya merusak aplikasi. object-src 'none'
        // dan base-uri 'none' sudah ada sejak lama.
        if (cspAppliesTo(response.mimeType)) {
            response.addHeader(
                "Content-Security-Policy",
                "default-src 'self'; img-src 'self' data:; style-src 'unsafe-inline'; " +
                    "script-src 'unsafe-inline'; media-src 'self'; connect-src 'self'; " +
                    "object-src 'none'; base-uri 'none'; form-action 'self'; frame-ancestors 'none'"
            )
        }
    }

    private class UploadLock {
        val lock = Any()
        val lastUse = AtomicLong(System.currentTimeMillis())
        /** Chunk yang sedang menulis/menunggu lock ini (issue
         *  #2744); cleanup hanya membuang lock ber-aktif nol. */
        val active = AtomicInteger(0)

        // Ikatan sesi upload (issue #1575): identitas pengirim pertama
        // ID ini; hanya disentuh di bawah lock di atas.
        var binding: ServerSecurity.UploadSessionBinding? = null

        // Bukti kelengkapan chunk sesi ini (issue #1036); hanya disentuh
        // di bawah lock di atas.
        val chunkTracker = UploadChunkTracker()
    }

    private class LoginAttempt {
        @Volatile var failures = 0
        /** Verifikasi PIN yang slotnya sudah direservasi tetapi
         *  hasilnya belum tercatat (issue #2677); hanya disentuh di
         *  bawah synchronized(attempt). */
        @Volatile var inFlight = 0
        @Volatile var lockedUntil = 0L
        // Diisi sejak lahir (issue #2460): updatedAt = 0 membuat entri
        // segar langsung memenuhi syarat prune "kuno" sebelum kegagalan
        // pertamanya tercatat, menyebar hitungan throttle ke objek yatim.
        @Volatile var updatedAt = System.currentTimeMillis()
        /** Jumlah penguncian beruntun (issue #1577): penggerak backoff
         *  progresif; direset saat login berhasil. */
        @Volatile var lockCount = 0
    }

    companion object {
        // Status upload bersifat PROSES, bukan per instance (issue #736):
        // finalisasi berjalan di serverScope instance yang membuatnya, dan
        // restart server (ganti port) menukar instance di tengah finalisasi
        // itu — status yang ditulis instance lama ke petanya sendiri hilang
        // dari instance baru, sehingga uploadVerify menjawab "expired,
        // upload again" yang salah fakta untuk berkas yang sebenarnya
        // terbit. Di companion, penulisan instance lama mendarat di peta
        // yang sama dengan yang dibaca instance baru. (Snapshot/restore
        // completedUploads di App.restartHttpServer menjadi tak wajib,
        // tetapi dipertahankan: tak berbahaya dan menutup jendela
        // snapshot->stop yang sama seperti sebelumnya.)
        private val completedUploads = ConcurrentHashMap<String, Pair<String, Long>>()
        private val finalizingUploads = ConcurrentHashMap<String, String>()
        // Salinan ikatan sesi per ID (issue #2464) di companion seperti
        // completed/finalizing: cabang cepat selesai/finalisasi berjalan
        // sebelum lock per-ID diambil (dan lock-nya per-instance),
        // jadi penilaian ikatan di sana butuh salinan seumur proses.
        // Nilai kedua = waktu ikatan dibuat, untuk prune berkala.
        private val uploadSessionBindings =
            ConcurrentHashMap<String, Pair<ServerSecurity.UploadSessionBinding, Long>>()
        private val failedUploads = ConcurrentHashMap<String, Pair<String, Long>>()

        /** Waktu tulis crash.log terakhir per tanda tangan exception
         *  serve (issue #1689): satu tanda tangan yang sama dibatasi
         *  sekali per 5 menit agar exception serve yang berulang tak
         *  membanjiri jendela 100 KB crash.log. Proses-wide (companion,
         *  pola #736): restart server tak boleh mereset throttle. */
        private val serveCrashLastLogged = ConcurrentHashMap<String, Long>()

        /** Regex sanitasi log — dihoist agar tidak dikompilasi ulang per panggilan log. */
        private const val SERVER_IO_BUF = 64 * 1024
        private val LOG_SANITIZE_RE = Regex("[\r\n\t]+")
        private const val SERVER_SOCKET_TIMEOUT_MS = DEFAULT_SOCKET_TIMEOUT_MS
        /** Batas pekerja HTTP (issue #1563): 32 pekerja + antrean 32
         *  jauh di atas kebutuhan remote satu pengguna (browser ±6
         *  koneksi + SSE + streaming Range), dan menjadi plafon keras
         *  jumlah thread/koneksi yang bisa ditahan satu server. */
        private const val HTTP_WORKER_THREADS = 32
        private const val HTTP_WORKER_QUEUE_MAX = 32
        /** Umur menganggur thread inti pool HTTP sebelum mati
         *  (issue #2807): cukup panjang agar burst request tak
         *  membuat ulang thread terus-menerus, cukup pendek agar
         *  pool instance lama tak bocor seumur proses. */
        private const val HTTP_WORKER_KEEP_ALIVE_MS = 60_000L
        private const val FS_PREFIX = "f:"
        private const val MS_PREFIX = "m:"
        private const val MAX_UPLOAD_BYTES = 2L * 1024 * 1024 * 1024
        private const val MAX_UPLOAD_BUFFER_BYTES = 2L * 1024 * 1024 * 1024
        private const val MAX_UPLOAD_MB = 2048
        private const val MAX_UPLOAD_CHUNKS = 1024
        private const val MAX_UPLOAD_LOCKS = 512
        private const val MAX_UPLOAD_FINALIZING = 8
        /** Retensi diam sesi upload (#252): jeda yang disengaja (laptop
         *  tidur, istirahat, jaringan putus) lazim melewati 30 menit —
         *  ambang #218 itu membuang seluruh progres upload besar yang
         *  sebenarnya bisa dilanjutkan. 4 jam adalah jalan tengah yang
         *  dinyatakan: cukup untuk jeda wajar, tetap 6x lebih cepat
         *  membebaskan buffer daripada retensi 24 jam lama. */
        private const val UPLOAD_IDLE_RETENTION_MS = 4L * 60 * 60 * 1000
        /** Cap klien SSE (issue #2459): tiap koneksi SSE menahan satu
         *  worker HTTP seumur koneksi, jadi cap-nya wajib jauh di bawah
         *  HTTP_WORKER_THREADS — cap lama 32 sama persis dengan jumlah
         *  worker sehingga 32 koneksi /api/events menghabiskan seluruh
         *  pool dan request lain hanya mengantre lalu ditolak. 8 cukup
         *  untuk beberapa tab/perangkat satu pengguna dan menyisakan
         *  24 worker untuk request biasa; klien berlebih jatuh ke
         *  polling berkala. */
        private const val MAX_SSE_CLIENTS = 8
        private const val MAX_COMPLETED_UPLOADS = 400
        private const val TARGET_COMPLETED_UPLOADS = 300
        private const val MAX_FAILED_UPLOADS = 50
        private const val TARGET_FAILED_UPLOADS = 40
        private const val SHARE_TTL_HOURS = 24
        /** Umur token stream parsial (issue #1664): token ini diserahkan
         *  ke pemutar eksternal lewat intent ACTION_VIEW — pemutar mana
         *  pun (atau pencegat chooser) bisa mencatat/membagikan URL-nya
         *  dan membaca ulang berkas parsial selama token berlaku. 1 jam
         *  terlalu panjang untuk itu; 10 menit — sama dengan nonce
         *  login yang juga diserahkan ke pihak tak tepercaya
         *  (LOGIN_NONCE_TTL_MS) — cukup untuk pemutar mulai mengambil
         *  + seek selama pratinjau. Sesi lebih panjang dari itu
         *  mengetuk lagi videonya di galeri (token baru dicetak tiap
         *  ketuk). Batas lain tetap: hanya loopback (#1586), per-item,
         *  dan 404 begitu unduhan selesai. */
        private const val PARTIAL_STREAM_TTL_MS = 10 * 60 * 1000L
        private const val SHARE_TTL_MS = SHARE_TTL_HOURS * 60L * 60 * 1000
        private const val PERIODIC_CLEANUP_MS = 5 * 60 * 1000L
        private const val SNAPSHOT_RATE_MS = 1_000L
        /** Jeda minimum antar probe /api/social_options per IP (issue
         *  #1578): 5 detik membatasi satu IP menahan maks ~4 dari 32
         *  worker HTTP (probe maks 20 detik). */
        private const val SOCIAL_OPTIONS_RATE_MS = 5_000L
        private const val SERVER_RETRY_DELAY_MS = 200L
        private const val SERVER_STOP_GRACE_MS = 200L
        private const val STAT_FUTURE_TIMEOUT_SEC = 15L
        private const val GALLERY_SCAN_TTL_MS = 30_000L
        private const val GALLERY_PAGE_SIZE = 100
        private const val FS_LISTING_TTL_MS = 3_000L
        private const val FS_LISTING_CACHE_MAX = 5_000
        // Plafon entri listing/full-scan (issue #2351): folder raksasa
        // tak mengalokasi+mengurutkan ratusan ribu entri per request;
        // total yang dilaporkan ikut terplafon agar paginasi jujur.
        private const val FS_LISTING_MAX = 50_000
        // Plafon baris terpindai kursor MediaStore jalur utama
        // (issue #2461): sama dengan plafon baris full-scan fallback
        // (#2351) agar koleksi raksasa tak menahan worker tanpa batas;
        // hasil yang menyentuh plafon ditandai terpotong, bukan pasti.
        private const val MEDIA_SCAN_MAX_ROWS = FS_LISTING_MAX * 4
        // Listing file manager di-paginate: maks 1000 entri per request, klien
        // memuat halaman berikutnya lewat tombol "Load more". Folder raksasa
        // tidak lagi membangun JSON semua entri + statistik semua subfolder
        // sekaligus di memori.
        private const val FS_PAGE_SIZE = 300
        private const val FS_PAGE_MAX = 5000
        private const val FS_MEDIA_CACHE_TTL_MS = 15_000L
        // Pool probe durasi + sosmed kini ProbePool (remote/ProbePool.kt,
        //  issue #2071): 3 thread + antrean terbatas seperti dulu (issue
        //  #631), tetapi generasi yang menggantung di MMR natif diganti
        //  pool segar berbatas, bukan dibiarkan habis selamanya.
        // Anggaran total probe durasi MMR per request galeri (issue #783).
        private const val GALLERY_PROBE_BUDGET_MS = 3_000L

        private const val FS_MEDIA_CACHE_MAX_ENTRIES = 50
        // Ukuran chunk protokol upload klien (remote.src.html UPLOAD_CHUNK = 2MB).
        // Offset kini wajib eksplisit dari klien; konstanta dihapus agar tak unused.
        private const val ZIP_CACHE_TTL_MS = 60_000L
        private const val ZIP_STAMP_MEMO_TTL_MS = 3_000L
        private const val ZIP_CACHE_MAX = 8
        private const val ZIP_CACHE_MAX_BYTES = 256L * 1024 * 1024
        /** Ambang pra-cek ukuran SUMBER zip (issue #1579): cerminan
         *  penjaga klien (200 MB sumber) — sumber di atas ini ditolak
         *  sebelum kreasi ZIP dimulai, bukan sesudah 256 MB tertulis. */
        private const val ZIP_SOURCE_MAX_BYTES = 200L * 1024 * 1024
        private const val ZIP_SOURCE_MAX_MB = 200
        private const val MAX_LOGIN_ATTEMPTS = 5
        private const val LOGIN_LOCK_MS = 30_000L

        /** Umur menganggur sebelum penghitung gagal login sebuah entri
         *  diluruhkan (issue #1030): wajib JAUH lebih panjang dari masa
         *  kunci — sebelumnya prune memakai LOGIN_LOCK_MS (30 detik)
         *  sehingga tebakan yang dijeda >30 detik tak pernah terakumulasi
         *  mencapai ambang kunci (serangan tetes-lambat). Nilai yang sama
         *  dipakai periodicCleanup untuk peta yang sama. */
        private const val LOGIN_ATTEMPT_DECAY_MS = 15 * 60 * 1000L
        private const val MAX_LOGIN_ATTEMPT_ENTRIES = 512
        /** Plafon keras entri throttle login (issue #2804): empat
         *  kali plafon lunak eviksi — entri terlindung (ber-gagal/
         *  terkunci) boleh melewati plafon lunak sampai decay,
         *  tetapi jumlah total tak pernah melewati angka ini. */
        private const val MAX_LOGIN_ATTEMPT_ENTRIES_HARD = 2048
        private const val MAX_SHARE_TOKENS = 256
        private const val ZIP_DL_TTL_MS = 120_000L
        /** Umur nonce CSRF halaman login (issue #1219). */
        private const val LOGIN_NONCE_TTL_MS = 600_000L
        private const val MAX_ZIP_DL_TOKENS = 16
        private const val MAX_ZIP_DL_BURNED_TOKENS = 64
        private const val MAX_MEDIA_ZIP_TOKENS = 256
        private const val FS_STATS_TTL_MS = 10_000L
        /** Plafon entri yang dihitung fsStats rekursif (issue #398):
         *  pohon raksasa berhenti di angka ini agar satu request daftar
         *  tak menggantungkan pool statistik. */
        private const val FS_STATS_MAX_ENTRIES = 50_000
        private const val SSE_MIN_INTERVAL_MS = 1_000L
        // Heartbeat: tetap kirim walau tidak ada perubahan, supaya klien tahu
        // koneksi hidup (dan fallback polling klien tidak ikut jalan).
        private const val SSE_HEARTBEAT_MS = 3_000L
        private const val MEDIA_META_TTL_MS = 60_000L
        private const val MEDIA_META_CACHE_MAX = 256

        fun ipv4Addresses(): List<String> = runCatching {
            NetworkInterface.getNetworkInterfaces().toList().flatMap { ni ->
                // Lewati interface yang mati (VPN putus, P2P idle, IMS): IP-nya
                // tak terjangkau sehingga URL remote mati bila kepilih firstOrNull
                // (urutan enumerasi acak; era multi-network Android 8+ makin ramai).
                // Link-local (169.254.x.x) tak bisa dijangkau perangkat lain,
                // string kosong merusak URL (http://:port/), duplikat + urutan
                // acak bikin pilihan firstOrNull lotre — distinct+sorted.
                if (runCatching { !ni.isUp }.getOrDefault(false)) emptyList()
                else ni.inetAddresses.toList()
                    .filter { it is Inet4Address && !it.isLoopbackAddress && !it.isLinkLocalAddress }
                    .mapNotNull { it.hostAddress?.takeIf { h -> h.isNotEmpty() } }
            }.distinct().sorted()
        }.getOrDefault(emptyList())
    }
}

/** True bila respons ber-MIME ini mendapat header CSP (issue #1864):
 *  semua respons HTML — halaman remote ("/"), halaman login, dan
 *  redirect login/logout ber-body HTML — bukan hanya "/". JSON, teks
 *  polos, SSE, dan media tak memakai CSP. Murni agar bisa di-unit-test. */
internal fun cspAppliesTo(mimeType: String): Boolean =
    mimeType.startsWith("text/html")

/** Authority yang vonis izin URI-nya boleh di-cache TTL (issue #1455):
 *  MediaStore + dua authority dokumen SAF — ketiganya membayar query /
 *  IPC izin persisten per penilaian segar. Authority lain jatuh ke
 *  cabang else statis (false tanpa IPC), jadi tak ada yang dihemat
 *  dengan meng-cache-nya. Murni; dibuktikan port Python 1:1
 *  (audit-dm-r15/port-1455.py). */
internal fun isUriVerdictCacheable(authority: String?): Boolean =
    authority == MediaStore.AUTHORITY ||
        authority == "com.android.externalstorage.documents" ||
        authority == "com.android.providers.downloads.documents"

/** Jeda minimum antar tulis crash.log untuk satu tanda tangan
 *  exception serve (issue #1689): 5 menit. */
internal const val SERVE_CRASH_COOLDOWN_MS = 5L * 60 * 1000

/** Batas jumlah tanda tangan exception serve yang diingat (issue
 *  #1689): peta throttle tak boleh tumbuh tanpa batas. */
internal const val MAX_SERVE_CRASH_SIGNATURES = 64

/** Tanda tangan satu exception serve (issue #1689): kelas + bingkai
 *  stack teratas (tempat throw). Pesan sengaja TAK masuk tanda
 *  tangan: pesan bisa memuat nilai yang berubah-ubah (path, jumlah)
 *  sehingga tanda tangan yang sama tak pernah berulang dan throttle
 *  tak berpengaruh. Murni agar bisa di-unit-test. */
internal fun serveCrashSignature(e: Throwable): String {
    val top = e.stackTrace.firstOrNull()?.toString() ?: "?"
    return e.javaClass.name + "@" + top
}

/** True bila exception bertanda tangan ini boleh ditulis ke crash.log
 *  (issue #1689): satu tanda tangan yang sama dibatasi sekali per
 *  [SERVE_CRASH_COOLDOWN_MS]. Jam mundur (now < last) berarti jangan
 *  tulis — arah aman. Murni agar bisa di-unit-test. */
internal fun shouldLogServeCrash(
    signature: String,
    nowMs: Long,
    lastLogged: Map<String, Long>
): Boolean {
    val last = lastLogged[signature] ?: return true
    return nowMs - last >= SERVE_CRASH_COOLDOWN_MS
}
