package com.tasirin.httpdownloadmanager.remote

import fi.iki.elonen.NanoHTTPD
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URLDecoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

private const val MAX_BODY_SIZE = 4L * 1024 * 1024
private const val MAX_UPLOAD_BYTES = 2L * 1024 * 1024 * 1024
/** Batas baca 0-byte beruntun: kontrak InputStream membolehkan read() = 0
 *  (bukan EOF), dan loop tanpa penanganan ini busy-loop selamanya menahan
 *  thread HTTP. Socket blocking praktis tak pernah 0; puluhan kali
 *  beruntun = stream macet, wajib gagal cepat. */
private const val MAX_ZERO_READS = 32

/** Anggaran dasar baca body (issue #2742): timeout soket NanoHTTPD
 *  bersifat per-baca, jadi klien yang meneteskan 1 byte tiap <60
 *  detik menahan worker tanpa batas total (slow-loris pra-auth di
 *  /api/login). Loop baca kini punya tenggat berbasis laju:
 *  [BODY_BASE_BUDGET_MS] ditambah jatah [BODY_MIN_BYTES_PER_SEC]
 *  per byte yang sudah diterima — unggahan besar yang mengalir
 *  wajar tak terpotong, tetesan gugur sesudah anggaran dasar. */
private const val BODY_BASE_BUDGET_MS = 30_000L
private const val BODY_MIN_BYTES_PER_SEC = 1024L

/** Anggaran total baca body unggahan/drain untuk [receivedBytes]
 *  byte yang sudah diterima (issue #2868): bentuk anggaran dari
 *  rumus tenggat yang sama, dipakai memasang timeout soket
 *  per-baca sebesar sisa anggaran. Murni agar bisa di-unit-test;
 *  kesetaraan dengan rumus lama dibuktikan port Python 1:1. */
internal fun bodyReadBudgetMs(receivedBytes: Long): Long =
    BODY_BASE_BUDGET_MS + receivedBytes * 1000L / BODY_MIN_BYTES_PER_SEC

/** True bila baca body sudah melewati tenggat laju minimum
 *  (issue #2742). Murni agar bisa di-unit-test; pemanggil menilai
 *  sesudah tiap baca dengan jam monotonik. */
internal fun isBodyReadTooSlow(elapsedMs: Long, receivedBytes: Long): Boolean =
    elapsedMs > bodyReadBudgetMs(receivedBytes)

/** Tenggat khusus body FORM (issue #2803): form resmi paling besar
 *  4 MiB dan dikirim browser di LAN, jadi lajunya dituntut jauh
 *  lebih tinggi daripada unggahan berkas dan totalnya diplafon
 *  absolut. Rumus lama (1 KiB/detik) membiarkan satu body login
 *  pra-auth 4 MiB menahan worker ±68 menit; kini tetesan kecil
 *  gugur sesudah anggaran dasar 15 detik dan body form apa pun
 *  gugur sesudah 180 detik, sedangkan form maksimum pada
 *  32 KiB/detik (selesai 128 detik) tetap lolos. */
private const val FORM_BASE_BUDGET_MS = 15_000L
private const val FORM_MIN_BYTES_PER_SEC = 16_384L
private const val FORM_MAX_BUDGET_MS = 180_000L

/** Anggaran total baca body form untuk [receivedBytes] byte yang
 *  sudah diterima (issue #2868): bentuk anggaran dari rumus
 *  tenggat form yang sama. Murni agar bisa di-unit-test. */
internal fun formBodyBudgetMs(receivedBytes: Long): Long = minOf(
    FORM_MAX_BUDGET_MS,
    FORM_BASE_BUDGET_MS + receivedBytes * 1000L / FORM_MIN_BYTES_PER_SEC
)

/** True bila baca body form melewati tenggatnya (issue #2803).
 *  Murni agar bisa di-unit-test; nilai harapan dibuktikan port
 *  Python 1:1 (port-maraton6-remote.py). */
internal fun isFormBodyTooSlow(elapsedMs: Long, receivedBytes: Long): Boolean =
    elapsedMs > formBodyBudgetMs(receivedBytes)

private fun bodyElapsedMs(startNanos: Long): Long =
    (System.nanoTime() - startNanos) / 1_000_000L

/** Timeout soket bawaan server (samakan SERVER_SOCKET_TIMEOUT_MS
 *  di HttpControlServer): plafon timeout per-baca di luar loop
 *  body beranggaran. */
internal const val DEFAULT_SOCKET_TIMEOUT_MS = 60_000

/** Anggaran TOTAL fase header satu request (issue #2988):
 *  tenggat laju body (#2742/#2803/#2868) hanya terdaftar saat
 *  loop baca body berjalan, jadi tahap membaca request
 *  line/header NanoHTTPD sebelum serve() dan header request
 *  berikutnya pada keep-alive sebelumnya hanya dijaga
 *  soTimeout per-baca 60 detik yang ter-reset tiap byte --
 *  tetesan 1 byte tiap <60 detik menahan worker pra-auth
 *  tanpa batas total (slow-loris header). Kini fase header
 *  punya anggaran absolut sejak bacaan soket pertamanya;
 *  header sah di LAN jauh di bawah anggaran ini. */
internal const val HEADER_READ_BUDGET_MS = 30_000L

/** Sisa anggaran fase header sesudah [elapsedMs] berjalan
 *  (issue #2988). Murni agar bisa di-unit-test; nilai harapan
 *  dibuktikan port Python 1:1 (port-2988-header-deadline.py). */
internal fun headerReadRemainingMs(elapsedMs: Long): Long =
    HEADER_READ_BUDGET_MS - elapsedMs

/** Timeout soket untuk satu bacaan body dengan sisa anggaran
 *  [remainingMs] (issue #2868): sisa anggaran itu sendiri,
 *  diplafon timeout bawaan dan dilantai 1 ms (0 berarti tanpa
 *  batas di API soket, tak boleh terjadi). Murni agar bisa
 *  di-unit-test; nilai harapan dibuktikan port Python 1:1. */
internal fun socketTimeoutForRemainingMs(remainingMs: Long): Int =
    remainingMs.coerceIn(1L, DEFAULT_SOCKET_TIMEOUT_MS.toLong()).toInt()

/** Tenggat baca body yang sedang berjalan di thread worker ini
 *  (issue #2868). Vonis tenggat sesudah `read()` kembali saja tak
 *  cukup: klien yang mengirim 1 byte lalu diam membuat `read()`
 *  memblokir sampai timeout soket bawaan 60 detik, jauh melewati
 *  anggaran dasar form 15 detik. Loop baca mendaftarkan tenggat
 *  ini selama berjalan; [DeadlineSocketInputStream] memasang
 *  `soTimeout` sebesar sisa anggaran sebelum tiap bacaan soket,
 *  jadi bacaan yang menggantung gugur tepat di tenggatnya.
 *  [received] diperbarui loop sesudah tiap bacaan sehingga
 *  anggaran tumbuh mengikuti byte yang benar-benar diterima. */
internal class BodyReadDeadline(
    private val startedAtNanos: Long,
    private val budgetMs: (Long) -> Long
) {
    @Volatile
    var received: Long = 0L

    fun remainingMs(): Long =
        budgetMs(received) - bodyElapsedMs(startedAtNanos)
}

private val currentBodyDeadline = ThreadLocal<BodyReadDeadline?>()

/** Jalankan [block] dengan [deadline] terdaftar sebagai tenggat
 *  baca body thread ini; pendaftaran lama dipulihkan sesudahnya
 *  agar bacaan di luar loop (header request berikutnya di
 *  koneksi keep-alive yang sama) kembali ke anggaran header. */
internal inline fun <T> withBodyReadDeadline(
    deadline: BodyReadDeadline,
    block: () -> T
): T {
    val previous = currentBodyDeadline.get()
    currentBodyDeadline.set(deadline)
    try {
        return block()
    } finally {
        currentBodyDeadline.set(previous)
    }
}

/** Stream soket klien yang sedang dibaca thread worker ini
 *  (issue #2988): serve() berjalan di thread yang sama dengan
 *  bacaan header NanoHTTPD, jadi penanda header-utuh bisa
 *  disampaikan ke stream koneksi itu tanpa peta per-koneksi.
 *  Referensi basi sesudah koneksi tutup tertimpa bacaan
 *  koneksi berikutnya di thread yang sama. */
private val currentSocketStream =
    ThreadLocal<DeadlineSocketInputStream?>()

/** Tandai header request yang sedang dilayani thread ini utuh
 *  terbaca (issue #2988): dipanggil serve() HttpControlServer
 *  begitu NanoHTTPD selesai mem-parse header, supaya anggaran
 *  header request berikutnya pada keep-alive meng-arm ulang
 *  dari bacaan pertamanya -- bukan mewarisi sisa anggaran
 *  request ini dan bukan terpotong lama respons/unggahan. */
internal fun markCurrentRequestHeaderComplete() {
    currentSocketStream.get()?.markHeaderComplete()
}

/** Pembungkus stream soket klien (issue #2868, diperluas
 *  #2988): tiap bacaan memasang `soTimeout` sebelum menyentuh
 *  soket --
 *  - selama loop baca body mendaftarkan tenggatnya, sebesar
 *    sisa anggaran body, sehingga `read()` yang menggantung
 *    karena klien diam gugur di tenggat anggaran, bukan di
 *    timeout soket bawaan 60 detik;
 *  - di luar loop body (fase header sebelum serve() dan
 *    header request berikutnya pada keep-alive), sebesar sisa
 *    anggaran TOTAL fase header yang dijangkar pada bacaan
 *    soket pertama fase itu, sehingga tetesan byte header
 *    tak bisa me-reset batasnya.
 *  Dipasang HttpControlServer lewat createClientHandler;
 *  NanoHTTPD membungkusnya lagi dengan BufferedInputStream,
 *  jadi bacaan dari buffer tak menyentuh soket dan vonis
 *  sesudah-baca di loop body tetap penjaga keduanya. Byte
 *  header yang sudah ter-buffer dari bacaan sebelumnya tak
 *  butuh anggaran (sudah tiba); sisa tetesannya terikat
 *  sejak bacaan soket pertama yang menagihnya. */
internal class DeadlineSocketInputStream(
    delegate: InputStream,
    private val socket: Socket,
    private val nowNanos: () -> Long = System::nanoTime
) : FilterInputStream(delegate) {
    /** Awal fase header yang sedang berjalan; null = fase
     *  berikut wajib meng-arm pada bacaan soket pertamanya
     *  (koneksi baru, atau header sebelumnya sudah utuh dan
     *  serve() menandainya lewat [markHeaderComplete]).
     *  Bacaan body bertenggat tak meng-arm/mengonsumsi fase
     *  ini, jadi unggahan/respons lama tak membasikan header
     *  keep-alive berikutnya. Hanya disentuh thread worker
     *  pemilik koneksi. */
    private var headerPhaseStartedAtNanos: Long? = null

    fun markHeaderComplete() {
        headerPhaseStartedAtNanos = null
    }

    /** Soket koneksi ini, untuk watchdog macet tulis (issue #3032). */
    fun clientSocket(): Socket = socket

    /** Pasang timeout soket untuk bacaan berikutnya: sisa
     *  anggaran tenggat body terdaftar bila ada, selain itu
     *  sisa anggaran total fase header (issue #2988).
     *  Anggaran yang sudah lewat melempar
     *  [SocketTimeoutException] sebelum satu byte pun dibaca. */
    private fun applyBodyReadSocketTimeout() {
        currentSocketStream.set(this)
        val deadline = currentBodyDeadline.get()
        if (deadline != null) {
            val remaining = deadline.remainingMs()
            if (remaining <= 0L) {
                throw SocketTimeoutException("Request body too slow")
            }
            socket.soTimeout = socketTimeoutForRemainingMs(remaining)
            return
        }
        val startedAt = headerPhaseStartedAtNanos
            ?: nowNanos().also { headerPhaseStartedAtNanos = it }
        val remaining = headerReadRemainingMs(
            (nowNanos() - startedAt) / 1_000_000L
        )
        if (remaining <= 0L) {
            throw SocketTimeoutException("Request header too slow")
        }
        socket.soTimeout = socketTimeoutForRemainingMs(remaining)
    }

    override fun read(): Int {
        applyBodyReadSocketTimeout()
        return super.read()
    }

    override fun read(b: ByteArray): Int {
        applyBodyReadSocketTimeout()
        return super.read(b)
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        applyBodyReadSocketTimeout()
        return super.read(b, off, len)
    }
}

/** Anggaran macet TULIS respons (issue #3032): seluruh tenggat
 *  lama adalah tenggat baca, sedangkan `write()` soket yang
 *  memblokir saat buffer kirim TCP penuh tak dibatasi
 *  `soTimeout` (itu hanya untuk `read()`). Klien unduhan berkas
 *  besar yang berhenti membaca sambil menahan soket menahan
 *  satu worker HTTP tanpa batas; 32 koneksi begitu menghabiskan
 *  pool. Kini progres tulis diukur dari bacaan data respons
 *  oleh NanoHTTPD (chunk berikutnya hanya dibaca sesudah chunk
 *  sebelumnya selesai ditulis): tak ada progres selama anggaran
 *  ini berarti klien berhenti membaca, soket ditutup watchdog
 *  dan worker bebas. Klien lambat yang tetap mengalir me-reset
 *  jangkar tiap chunk, dan heartbeat SSE 25 detik selalu di
 *  bawah anggaran ini. */
internal const val WRITE_STALL_BUDGET_MS = 60_000L

/** Jeda pindai watchdog macet tulis; jauh di bawah anggaran
 *  macet agar vonis tak terlambat berarti. */
private const val WRITE_WATCHDOG_SCAN_MS = 5_000L

/** True bila tak ada progres tulis sejak [lastProgressNanos]
 *  melewati anggaran macet (issue #3032). Murni agar bisa
 *  di-unit-test; nilai harapan dibuktikan port Python 1:1
 *  (port-3032-write-stall.py). */
internal fun isWriteStalled(lastProgressNanos: Long, nowNanos: Long): Boolean =
    nowNanos - lastProgressNanos > WRITE_STALL_BUDGET_MS * 1_000_000L

/** Soket klien yang sedang dilayani thread worker ini, bila
 *  bacaan headernya sudah menyentuh soket (issue #3032). */
internal fun currentClientSocket(): Socket? =
    currentSocketStream.get()?.clientSocket()

/** Pembungkus data respons yang mencatat progres tulis
 *  (issue #3032): tiap bacaan berbyte oleh NanoHTTPD berarti
 *  chunk sebelumnya selesai ditulis ke soket, jadi cap
 *  progresnya maju. Menutup stream ini (NanoHTTPD menutup data
 *  sesudah respons terkirim) mencabut pendaftaran watchdog. */
internal class WriteProgressInputStream(
    delegate: InputStream,
    private val nowNanos: () -> Long = System::nanoTime
) : FilterInputStream(delegate) {
    @Volatile
    var lastProgressNanos: Long = nowNanos()
        private set

    private fun markProgress() {
        lastProgressNanos = nowNanos()
    }

    override fun read(): Int {
        val b = super.read()
        if (b >= 0) markProgress()
        return b
    }

    override fun read(b: ByteArray): Int {
        val n = super.read(b)
        if (n > 0) markProgress()
        return n
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        val n = super.read(b, off, len)
        if (n > 0) markProgress()
        return n
    }

    override fun skip(n: Long): Long {
        val skipped = super.skip(n)
        if (skipped > 0) markProgress()
        return skipped
    }

    override fun close() {
        WriteStallWatchdog.unregister(this)
        super.close()
    }
}

/** Watchdog macet tulis respons (issue #3032): satu thread
 *  daemon memindai respons yang sedang terkirim dan menutup
 *  soket yang progres tulisnya melewati anggaran, sehingga
 *  `write()` worker yang memblokir melempar dan worker kembali
 *  ke pool. Tak pernah di-shutdown (preseden pool worker HTTP):
 *  satu thread daemon seumur proses, pindai atas peta kosong
 *  nyaris gratis. */
internal object WriteStallWatchdog {
    private val entries = ConcurrentHashMap<WriteProgressInputStream, Socket>()

    @Volatile
    private var started = false

    fun register(stream: WriteProgressInputStream, socket: Socket) {
        entries[stream] = socket
        ensureStarted()
    }

    fun unregister(stream: WriteProgressInputStream) {
        entries.remove(stream)
    }

    /** Jumlah respons terdaftar; untuk unit test. */
    internal fun registeredCount(): Int = entries.size

    private fun ensureStarted() {
        if (started) return
        synchronized(this) {
            if (started) return
            started = true
            Executors.newSingleThreadScheduledExecutor { r ->
                Thread(r, "http-write-watchdog").apply { isDaemon = true }
            }.scheduleWithFixedDelay(
                { runCatching { scan() } },
                WRITE_WATCHDOG_SCAN_MS, WRITE_WATCHDOG_SCAN_MS,
                TimeUnit.MILLISECONDS
            )
        }
    }

    private fun scan() {
        val now = System.nanoTime()
        for ((stream, socket) in entries) {
            if (socket.isClosed) {
                entries.remove(stream)
                continue
            }
            if (isWriteStalled(stream.lastProgressNanos, now)) {
                entries.remove(stream)
                runCatching { socket.close() }
            }
        }
    }
}

/** Bungkus data [response] dengan pencatat progres tulis dan
 *  daftarkan soket koneksi thread ini ke watchdog (issue
 *  #3032). Respons tanpa data atau tanpa soket terdeteksi
 *  (pemanggil di luar thread worker) diteruskan apa adanya. */
internal fun guardResponseWriteStall(
    response: NanoHTTPD.Response
): NanoHTTPD.Response {
    val socket = currentClientSocket() ?: return response
    val data = response.data ?: return response
    if (data is WriteProgressInputStream) return response
    val wrapped = WriteProgressInputStream(data)
    response.setData(wrapped)
    WriteStallWatchdog.register(wrapped, socket)
    return response
}

/** Body POST melebihi batas; koneksi harus ditutup agar sisa body tidak
 * terbaca sebagai request HTTP berikutnya pada keep-alive. */
internal class BodyTooLargeException : IOException("Request body too large")

/** Body chunked tanpa Content-Length terpakai: panjang tak bisa dihitung di
 *  muka, jadi pemanggil tak boleh mengasumsikan body sudah habis (desync
 *  keep-alive) atau mengabaikannya diam-diam (form terpotong). Murni agar
 *  bisa di-unit-test tanpa sesi HTTP. */
/** Panjang body multipart yang tak boleh masuk parseBody: negatif berarti
 *  invalid, nol + chunked berarti tmp tanpa batas sampai EOF (DoS disk).
 *  Nol non-chunked (form kosong) tetap diproses seperti sebelumnya.
 *  Murni agar bisa di-unit-test tanpa sesi HTTP. */
internal fun isUnsafeMultipartLength(declared: Long, headers: Map<String, String>): Boolean =
    declared < 0 || (declared == 0L && isChunkedBody(headers))

/** Content-Length + Transfer-Encoding: chunked sekaligus (issue #1583):
 *  request ambigu (smuggling) — drainBody sudah menolak kombinasi ini,
 *  tetapi readForm selama ini meloloskan di kedua cabangnya (multipart
 *  maupun urlencoded). Tolak sebelum parseBody/baca body: pemanggil
 *  menutup koneksi, jadi sisa byte tak terbaca sebagai request berikut.
 *  Murni agar bisa di-unit-test tanpa sesi HTTP.
 *
 *  Catatan: skenario "CL kecil + body raksasa membengkak tmp" dari issue
 *  yang sama GUGUR — parseBody NanoHTTPD 2.3.1 membaca paling banyak
 *  Content-Length byte (loop `size` atas header itu), jadi tmp tak pernah
 *  melewati deklarasi; yang ditutup di sini hanya kombinasi ambigu ini. */
internal fun isSmugglingLength(declared: Long, headers: Map<String, String>): Boolean =
    declared > 0 && isChunkedBody(headers)

/** Panjang upload yang wajib ditolak di pintu (issue #2467): kombinasi
 *  CL + chunked (smuggling, framing chunk ikut tertulis ke berkas dan
 *  sisa byte tertinggal di koneksi) dan CL negatif apa pun — negatif
 *  + chunked dulu lolos cek length <= 0 single-shot lalu diperlakukan
 *  sebagai body chunked tanpa batas deklarasi. Chunked murni tanpa CL
 *  (declared 0) tetap sah untuk single-shot. Murni agar bisa diuji. */
internal fun isUnsafeUploadLength(declared: Long, headers: Map<String, String>): Boolean =
    declared < 0 || isSmugglingLength(declared, headers)

internal fun isChunkedBody(headers: Map<String, String>): Boolean {
    val encoding = headers.entries
        .firstOrNull { it.key.equals("transfer-encoding", ignoreCase = true) }
        ?.value.orEmpty()
    return encoding.contains("chunked", ignoreCase = true)
}

/** Request mendeklarasikan body (issue #3057): chunked, atau
 *  Content-Length bukan nol. Nilai tak terurai/negatif dibaca
 *  ada body (gagal-tertutup). Murni agar bisa di-unit-test. */
internal fun hasDeclaredRequestBody(headers: Map<String, String>): Boolean {
    if (isChunkedBody(headers)) return true
    val raw = headers.entries
        .firstOrNull { it.key.equals("content-length", ignoreCase = true) }
        ?.value?.trim() ?: return false
    val length = raw.toLongOrNull() ?: return true
    return length != 0L
}

/** Route POST yang handlernya menghabiskan body (membaca form/
 *  upload) atau menutup koneksi pada penolakan dini (issue
 *  #3057). Logout sengaja tak termasuk: handlernya tak membaca
 *  body sama sekali. */
private val BODY_CONSUMING_POST_ROUTES = setOf(
    "/api/login", "/api/share", "/api/share_revoke",
    "/api/share_revoke_id", "/api/add", "/api/upload",
    "/api/action", "/api/fs_action"
)

/** True bila respons wajib menutup koneksi karena body request
 *  tak akan terbaca handler (issue #3057): GET ber-body yang
 *  sukses, halaman login, route tak dikenal, dan metode lain
 *  sebelumnya membalas tanpa membaca body dan tanpa menutup
 *  koneksi, sehingga sisa body dibaca NanoHTTPD sebagai awal
 *  request keep-alive berikutnya (desync). Murni; nilai
 *  harapan dibuktikan port Python 1:1. */
internal fun shouldCloseForUnreadBody(
    method: String,
    uri: String,
    headers: Map<String, String>
): Boolean {
    if (!hasDeclaredRequestBody(headers)) return false
    if (method.equals("POST", ignoreCase = true) &&
        uri in BODY_CONSUMING_POST_ROUTES
    ) {
        return false
    }
    return true
}

/** Himpunan kunci parameter dari query string MENTAH (issue #1743):
 *  tiap potongan `kunci[=nilai]` yang dipisah '&', kunci di-decode
 *  URL (kegagalan decode -> kunci mentah apa adanya). Dipakai login
 *  untuk menolak kredensial yang datang dari URL, karena readForm
 *  menggabungkan parameter query ke peta form. Murni agar bisa
 *  di-unit-test; nilai harapan dibuktikan port Python 1:1
 *  (audit-dm-20261205/port-1743.py). */
internal fun queryStringKeys(query: String?): Set<String> {
    if (query.isNullOrEmpty()) return emptySet()
    val out = mutableSetOf<String>()
    for (pair in query.split('&')) {
        if (pair.isEmpty()) continue
        val rawKey = pair.substringBefore('=')
        out.add(runCatching { URLDecoder.decode(rawKey, "UTF-8") }.getOrDefault(rawKey))
    }
    return out
}

/** Baca form POST (x-www-form-urlencoded) dari body sesi NanoHTTPD,
 *  gabung dengan parameter query. Dibatasi 4 MB. Multipart ditolak
 *  secara bawaan (issue #2869): cabang parseBody tak punya titik
 *  cek tenggat laju, jadi jalur aman haruslah jalur yang didapat
 *  pemanggil yang lupa argumen — mengizinkan multipart wajib
 *  eksplisit per pemanggil. */
internal fun readForm(
    session: NanoHTTPD.IHTTPSession,
    allowMultipart: Boolean = false
): Map<String, String> {
    val map = mutableMapOf<String, String>()
    session.getParameters().forEach { (k, v) ->
        v.firstOrNull()?.let { map[k] = it }
    }
    val contentType = session.headers["content-type"].orEmpty()
    if (contentType.startsWith("multipart/form-data", ignoreCase = true)) {
        // parseBody membaca di dalam NanoHTTPD tanpa titik cek
        // tenggat laju (issue #2742), dan semua formulir resmi
        // klien remote berbentuk urlencoded, jadi SEMUA endpoint
        // form menolak multipart di pintu (issue #2803) daripada
        // membiarkan tetesan tanpa tenggat menahan worker.
        if (!allowMultipart) throw IOException("Multipart body not allowed here")
        // parseBody NanoHTTPD menulis file tmp tanpa batas internal — tolak
        // sejak awal bila Content-Length deklarasi melebihi batas form.
        val declared = session.headers["content-length"]?.toLongOrNull() ?: 0L
        if (isUnsafeMultipartLength(declared, session.headers)) {
            // Tanpa Content-Length valid (negatif/chunked), parseBody menyedot
            // body sampai EOF ke tmp tanpa batas: POST chunked raksasa ke
            // /api/login (pra-auth) bisa memenuhi disk sebelum cek ukuran tmp
            // di bawah berjalan. Tolak eksplisit seperti cabang urlencoded.
            if (declared < 0) throw IOException("Invalid content length")
            throw BodyTooLargeException()
        }
        if (declared > MAX_BODY_SIZE) throw BodyTooLargeException()
        // CL + chunked sekaligus = smuggling (issue #1583): tolak di
        // sini seperti drainBody, bukan sesudah parseBody membaca
        // framing chunked sebagai badan multipart.
        if (isSmugglingLength(declared, session.headers)) throw BodyTooLargeException()
        // parseBody melempar saat body rusak/terpotong: teruskan sebagai
        // IOException agar pemanggil menutup koneksi, bukan diam-diam memakai
        // parameter query saja sebagai form valid (fail-open).
        val files = mutableMapOf<String, String>()
        try {
            session.parseBody(files)
            session.getParameters().forEach { (k, v) -> v.firstOrNull()?.let { map[k] = it } }
            // parseBody menulis tmp tanpa batas bila Content-Length tak ada
            // (chunked): tolak bila jumbo agar disk tak penuh diam-diam.
            val oversized = files.values.any { tmp ->
                runCatching { java.io.File(tmp).length() }.getOrDefault(0L) > MAX_BODY_SIZE
            }
            if (oversized) throw BodyTooLargeException()
        } catch (e: BodyTooLargeException) {
            files.values.forEach { tmp -> runCatching { java.io.File(tmp).delete() } }
            throw e
        } catch (e: Exception) {
            files.values.forEach { tmp -> runCatching { java.io.File(tmp).delete() } }
            throw IOException("Malformed multipart body")
        }
        files.values.forEach { tmp -> runCatching { java.io.File(tmp).delete() } }
        return map
    }
    val rawLength = session.headers["content-length"]?.toLongOrNull() ?: 0L
    if (rawLength < 0) throw IOException("Invalid content length")
    if (rawLength > MAX_BODY_SIZE) throw BodyTooLargeException()
    // CL + chunked sekaligus = smuggling (issue #1583): sama seperti
    // cabang multipart di atas — tolak sebelum membaca body.
    if (isSmugglingLength(rawLength, session.headers)) throw BodyTooLargeException()
    if (rawLength == 0L && isChunkedBody(session.headers)) {
        // Body chunked tak bisa dibaca terbatas di sini: tolak eksplisit
        // (413 + tutup koneksi) agar form tak diparse diam-diam dari query saja.
        throw BodyTooLargeException()
    }
    val length = rawLength.toInt()
    if (length > 0) {
        // Kumpulkan byte dulu, decode UTF-8 sekali di akhir: decode per chunk
        // membelah karakter multi-byte di batas 8KB menjadi mojibake
        // (mis. postBody/URL beraksen rusak diam-diam).
        val buf = ByteArray(8192)
        val collected = java.io.ByteArrayOutputStream(length.coerceAtMost(65536))
        var remaining = length
        var zeroStreak = 0
        val startedAt = System.nanoTime()
        // Tenggat terdaftar (issue #2868): bacaan yang menggantung
        // gugur di sisa anggaran lewat soTimeout, bukan menunggu
        // timeout soket bawaan 60 detik.
        val deadline = BodyReadDeadline(startedAt, ::formBodyBudgetMs)
        try {
            withBodyReadDeadline(deadline) {
                while (remaining > 0) {
                    val toRead = minOf(buf.size, remaining)
                    val read = session.inputStream.read(buf, 0, toRead)
                    // Byte bacaan terakhir ikut dihitung sebelum
                    // vonis (issue #2868).
                    if (read > 0) {
                        remaining -= read
                        deadline.received = (length - remaining).toLong()
                    }
                    if (isFormBodyTooSlow(bodyElapsedMs(startedAt), deadline.received)) {
                        throw IOException("Request body too slow")
                    }
                    // Stream putus sebelum Content-Length terpenuhi: jangan parse
                    // parsial sebagai form valid (bisa jadi login/pin terpotong).
                    if (read == -1) throw IOException("Request body truncated")
                    // Baca 0 bukan EOF: tanpa guard loop busy-loop selamanya.
                    if (read == 0) {
                        if (++zeroStreak >= MAX_ZERO_READS) throw IOException("Request body stalled")
                        continue
                    }
                    zeroStreak = 0
                    collected.write(buf, 0, read)
                }
            }
        } catch (_: SocketTimeoutException) {
            throw IOException("Request body too slow")
        }
        // Loop tanpa split("&") — hindari alokasi List<String> per request POST.
        val body = String(collected.toByteArray(), Charsets.UTF_8)
        var start = 0
        while (start <= body.length) {
            val amp = body.indexOf('&', start)
            val end = if (amp >= 0) amp else body.length
            if (end > start) {
                val eq = body.indexOf('=', start)
                if (eq > start && eq < end) {
                    val key = runCatching { URLDecoder.decode(body.substring(start, eq), "UTF-8") }.getOrNull()
                    val value = runCatching { URLDecoder.decode(body.substring(eq + 1, end), "UTF-8") }.getOrNull()
                    if (key != null && value != null) map[key] = value
                }
            }
            if (amp < 0) break
            start = amp + 1
        }
    }
    return map
}

/** Parameter query/form sesi — pengganti `parms` yang deprecated di
 *  NanoHTTPD 2.3.1. Mengembalikan nilai pertama per key (null bila kosong). */
internal fun NanoHTTPD.IHTTPSession.param(key: String): String? =
    getParameters()[key]?.firstOrNull()

/** Habiskan body sesi tanpa memprosesnya (untuk request yang body-nya
 *  sengaja diabaikan) supaya koneksi bisa dipakai ulang.
 *  Kembalikan true bila body habis terdrain; false bila body melebihi batas
 *  atau stream terputus lebih awal — pemanggil wajib menutup koneksi
 *  (closeConnection) agar sisa byte tidak dibaca sebagai request berikutnya. */
internal fun drainBody(session: NanoHTTPD.IHTTPSession): Boolean {
    val declared = session.headers["content-length"]?.toLongOrNull() ?: 0L
    if (declared < 0) {
        // Content-Length negatif = header tak valid (issue #1590):
        // readForm menolaknya, dan NanoHTTPD (getBodySize =
        // Long.parseLong mentah, tanpa validasi) tidak menolak lebih
        // dulu — jadi klaim "sudah terdrain" di sini akan membiarkan
        // byte body dibaca sebagai request berikutnya di keep-alive.
        // Tutup koneksi seperti stream terputus.
        return false
    }
    if (declared == 0L) {
        // Tanpa Content-Length (mis. chunked) sisa body tak bisa dihitung:
        // paksa tutup koneksi agar byte body tak terbaca sebagai request berikutnya.
        if (isChunkedBody(session.headers)) return false
        return true
    }
    // Content-Length + chunked sekaligus = request ambigu (smuggling);
    // klien normal tak pernah mengirim keduanya: tutup koneksi.
    if (isChunkedBody(session.headers)) return false
    if (declared > MAX_UPLOAD_BYTES) return false
    val buffer = ByteArray(64 * 1024)
    var remaining = declared
    var zeroStreak = 0
    val startedAt = System.nanoTime()
    // Tenggat terdaftar (issue #2868): bacaan menggantung gugur
    // di sisa anggaran; timeout soket diterjemahkan false (tutup
    // koneksi) sesuai kontrak drainBody.
    val deadline = BodyReadDeadline(startedAt, ::bodyReadBudgetMs)
    try {
        withBodyReadDeadline(deadline) {
            while (remaining > 0) {
                val chunk = minOf(buffer.size.toLong(), remaining).toInt()
                val read = session.inputStream.read(buffer, 0, chunk)
                if (read > 0) {
                    remaining -= read
                    deadline.received = declared - remaining
                }
                // Tenggat laju (issue #2742): false = tutup koneksi.
                if (isBodyReadTooSlow(bodyElapsedMs(startedAt), deadline.received)) return false
                if (read == -1) return false
                // Baca 0 bukan EOF: tanpa guard loop busy-loop selamanya; false =
                // pemanggil menutup koneksi seperti stream terputus.
                if (read == 0) {
                    if (++zeroStreak >= MAX_ZERO_READS) return false
                    continue
                }
                zeroStreak = 0
            }
        }
    } catch (_: SocketTimeoutException) {
        return false
    }
    return true
}

/** Salin body upload ke OutputStream tanpa menutup session.inputStream
 *  (NanoHTTPD menutupnya sendiri setelah serve() selesai).
 *  length <= 0 (chunked tanpa Content-Length): baca sampai EOF dengan batas
 *  MAX_UPLOAD_BYTES agar body tidak tertinggal di stream keep-alive. */
internal fun copyUploadBody(session: NanoHTTPD.IHTTPSession, length: Long, out: OutputStream) {
    val input = session.inputStream
    val buffer = ByteArray(64 * 1024)
    if (length <= 0) {
        var total = 0L
        var zeroStreak = 0
        val startedAt = System.nanoTime()
        // Tenggat terdaftar (issue #2868) seperti loop form/drain.
        val deadline = BodyReadDeadline(startedAt, ::bodyReadBudgetMs)
        try {
            withBodyReadDeadline(deadline) {
                while (true) {
                    val read = input.read(buffer)
                    if (read > 0) {
                        total += read
                        deadline.received = total
                    }
                    if (isBodyReadTooSlow(bodyElapsedMs(startedAt), total)) {
                        throw IOException("Upload body too slow")
                    }
                    if (read == -1) break
                    // Baca 0 bukan EOF: tanpa guard loop busy-loop selamanya.
                    if (read == 0) {
                        if (++zeroStreak >= MAX_ZERO_READS) throw IOException("Upload body stalled")
                        continue
                    }
                    zeroStreak = 0
                    if (total > MAX_UPLOAD_BYTES) throw BodyTooLargeException()
                    out.write(buffer, 0, read)
                }
            }
        } catch (_: SocketTimeoutException) {
            throw IOException("Upload body too slow")
        }
        return
    }
    // Batas ditegakkan di sini juga (issue #1591): dulu hanya cabang
    // length <= 0 yang memeriksa MAX_UPLOAD_BYTES, sedangkan cabang ini
    // menulis length byte apa pun yang diminta — pemanggil baru yang lupa
    // memvalidasi bisa memenuhi disk. Tolak sebelum satu byte pun dibaca;
    // pemanggil hari ini sudah memvalidasi, jadi ini pertahanan lapis
    // kedua (laten).
    if (length > MAX_UPLOAD_BYTES) throw BodyTooLargeException()
    var remaining = length
    var zeroStreak = 0
    val startedAt = System.nanoTime()
    // Tenggat terdaftar (issue #2868) seperti loop form/drain.
    val deadline = BodyReadDeadline(startedAt, ::bodyReadBudgetMs)
    try {
        withBodyReadDeadline(deadline) {
            while (remaining > 0) {
                val chunk = minOf(buffer.size.toLong(), remaining).toInt()
                val read = input.read(buffer, 0, chunk)
                if (read > 0) {
                    remaining -= read
                    deadline.received = length - remaining
                }
                if (isBodyReadTooSlow(bodyElapsedMs(startedAt), deadline.received)) {
                    throw IOException("Upload body too slow")
                }
                if (read == -1) break
                // Baca 0 bukan EOF: tanpa guard loop busy-loop selamanya.
                if (read == 0) {
                    if (++zeroStreak >= MAX_ZERO_READS) throw IOException("Upload body stalled")
                    continue
                }
                zeroStreak = 0
                out.write(buffer, 0, read)
            }
        }
    } catch (_: SocketTimeoutException) {
        throw IOException("Upload body too slow")
    }
    if (remaining > 0) {
        throw IOException(
            "Connection lost: only ${length - remaining} of $length bytes received"
        )
    }
}
