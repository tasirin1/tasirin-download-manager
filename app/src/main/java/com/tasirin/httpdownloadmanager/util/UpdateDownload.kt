package com.tasirin.httpdownloadmanager.util

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import com.tasirin.httpdownloadmanager.download.openPinnedConnection
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.ReentrantLock
import javax.net.ssl.HttpsURLConnection

/**
 * Unduh APK update langsung (keputusan owner 2026-12-25, gaya
 * SmartTube): menekan cek update dan ada versi lebih baru =
 * APK rilis resmi langsung diunduh, lalu pemasangan ditawarkan
 * lewat installer sistem. Ini membalik keputusan lama cek-saja
 * anti pola dropper Play Protect atas perintah eksplisit owner.
 *
 * Jalur khusus (bukan antrean DownloadEngine): berkas update tak
 * mengotori daftar unduhan pengguna dan tak menyentuh mesin
 * segmen/resume. Keamanan berlapis: URL awal wajib rilis resmi
 * repo ini (validasi [Updater.isOfficialReleaseDownloadUrl]
 * yang sama), redirect hanya ke host asset GitHub, ukuran wajib
 * persis apkSize, dan tanda tangan APK wajib sama dengan
 * aplikasi terpasang sebelum install ditawarkan.
 */
object UpdateDownload {

    /** Plafon keras ukuran APK update bila apkSize tak diketahui. */
    internal const val MAX_APK_BYTES = 200L * 1024 * 1024

    private const val MAX_REDIRECTS = 5
    private const val UA = "TasirinDownloadManager"

    /** Host tujuan redirect asset rilis GitHub yang sah. */
    private val REDIRECT_HOSTS = setOf(
        "github.com",
        "objects.githubusercontent.com",
        "release-assets.githubusercontent.com"
    )

    sealed class Result {
        data class Ok(val file: File) : Result()
        object Cancelled : Result()
        object Busy : Result()
        data class Failed(val reason: String) : Result()
    }

    /** Gerbang single-flight unduhan update (issue #2628):
     *  hanya satu unduhan boleh menyapu/menulis folder updates
     *  pada satu waktu. Murni agar bisa di-unit-test. */
    internal class SingleFlightGate {
        private val busy = AtomicBoolean(false)
        fun tryAcquire(): Boolean = busy.compareAndSet(false, true)
        fun release() { busy.set(false) }
        val isBusy: Boolean get() = busy.get()
    }

    private val gate = SingleFlightGate()

    /** Pemilik terkunci folder cache/updates (issue #2693):
     *  unduhan memegang kunci ini selama menyapu/menulis,
     *  pembersih lain hanya boleh menyentuh folder bila
     *  tryLock berhasil — cek-lalu-hapus tanpa kunci bersama
     *  bisa meng-unlink .part yang baru mulai ditulis. */
    private val updatesDirLock = ReentrantLock()

    /** Jalankan [block] hanya bila folder updates tak sedang
     *  dimiliki pihak lain; null bila sibuk. */
    internal fun <T> tryWithUpdatesDirLock(block: () -> T): T? {
        if (!updatesDirLock.tryLock()) return null
        try {
            return block()
        } finally {
            updatesDirLock.unlock()
        }
    }

    /** True bila unduhan update sedang berjalan (termasuk
     *  winding-down sesudah Cancel/rotasi). */
    internal fun isDownloading(): Boolean = gate.isBusy

    /** True bila URL redirect unduhan update boleh diikuti: https,
     *  tanpa userinfo/port asing, host persis asset GitHub.
     *  Murni agar bisa di-unit-test. */
    internal fun isAllowedRedirectUrl(url: String): Boolean {
        if (url.any { it == '\\' || it <= ' ' }) return false
        val parsed = runCatching { URL(url) }.getOrNull() ?: return false
        if (!parsed.protocol.equals("https", ignoreCase = true)) return false
        if (parsed.userInfo != null) return false
        if (parsed.port != -1 && parsed.port != 443) return false
        return parsed.host.lowercase(java.util.Locale.ROOT) in REDIRECT_HOSTS
    }

    /** Ukuran yang wajib dicapai persis (issue #2633): apkSize
     *  resmi utama, Content-Length respons cadangan, keduanya
     *  tak diketahui = 0. Murni agar bisa di-unit-test. */
    internal fun effectiveExpectedSize(
        apkSize: Long,
        contentLength: Long
    ): Long = when {
        apkSize > 0L -> apkSize
        contentLength > 0L -> contentLength
        else -> 0L
    }

    /** Vonis ukuran hasil unduhan: tak kosong, di bawah plafon,
     *  dan persis ukuran yang diharapkan. Ukuran tak diketahui
     *  (expected 0) selalu gagal — gerbang ukuran persis tak
     *  boleh mati diam-diam (issue #2633). Murni. */
    internal fun isDownloadSizeOk(downloaded: Long, expected: Long): Boolean {
        if (downloaded <= 0L || downloaded > MAX_APK_BYTES) return false
        return expected > 0L && downloaded == expected
    }

    /** Vonis sidik sertifikat (issue #2690): penandatangan
     *  terpasang wajib termasuk lineage arsip (subset), agar
     *  lompatan rotasi kunci pertama yang sah tak ditolak;
     *  APK multi-penandatangan tetap wajib sama persis seperti
     *  installer sistem. Keduanya wajib tak kosong. Murni. */
    internal fun certDigestsMatch(
        archive: Set<String>,
        installed: Set<String>,
        archiveMultipleSigners: Boolean = false,
        installedMultipleSigners: Boolean = false
    ): Boolean {
        if (archive.isEmpty() || installed.isEmpty()) return false
        if (archiveMultipleSigners || installedMultipleSigners) {
            return archive == installed
        }
        return archive.containsAll(installed)
    }

    /** Vonis akhir sesudah verifyApk (issue #2632): batal yang
     *  ditekan selama verifikasi menang atas vonis apa pun;
     *  null = lanjut Ok. Murni agar bisa di-unit-test. */
    internal fun verdictAfterVerify(
        cancelled: Boolean,
        verdict: String?
    ): Result? = when {
        cancelled -> Result.Cancelled
        verdict != null -> Result.Failed(verdict)
        else -> null
    }

    /** Deadline total unduhan update (issue #2688): readTimeout
     *  hanya batas per-read, jadi drip 1 byte per <30 detik tak
     *  pernah timeout dan mengunci single-flight + wake lock.
     *  Rata-rata minimum 16 KiB/detik, dikurung 5..25 menit
     *  (di bawah wake lock 30 menit). Murni. */
    internal fun downloadDeadlineMs(totalBytes: Long): Long =
        (totalBytes * 1000L / 16_384L).coerceIn(300_000L, 1_500_000L)

    /** Stall (issue #2688): dalam jendela 90 detik byte yang
     *  bergerak di bawah 16 KiB = drip/menggantung, bukan
     *  unduhan lambat yang sah. Murni. */
    internal fun isDownloadStalled(
        elapsedWindowMs: Long,
        gainedBytes: Long
    ): Boolean =
        elapsedWindowMs >= 90_000L && gainedBytes < 16L * 1024L

    /** Jeda watchdog fase header unduhan (issue #2758):
     *  responseCode memblokir membaca header dan readTimeout
     *  hanya batas per-read, jadi drip byte header di bawah
     *  readTimeout menahan single-flight melewati deadline
     *  total tanpa batas. Watchdog memutus koneksi sesudah
     *  paling lama 90 detik fase header, atau sisa deadline
     *  total bila lebih pendek. Murni. */
    internal fun headerWatchdogDelayMs(
        elapsedMs: Long,
        totalBytes: Long
    ): Long = minOf(
        90_000L, downloadDeadlineMs(totalBytes) - elapsedMs
    ).coerceAtLeast(1L)

    /** Putus [conn] sesudah [delayMs] dari thread daemon bila
     *  belum dibatalkan lewat fungsi yang dikembalikan (issue
     *  #2758): satu-satunya cara menembus responseCode yang
     *  terblokir di drip header, pola yang sama dengan Cancel
     *  #2632. [onFire] ditandai sebelum disconnect agar
     *  pemanggil bisa memvonis timeout, bukan pesan socket.
     *  Balapan watchdog vs stop diputuskan SATU CAS (issue
     *  #2844): fungsi stop mengembalikan true bila watchdog
     *  yang menang (sudah/akan memutus), false bila stop
     *  menang dan watchdog tak akan pernah memutus — cek
     *  done-lalu-aksi lama bisa memutus sesudah header tiba
     *  dan pemanggil melihat bendera belum terpasang. */
    internal fun disconnectAfter(
        conn: HttpURLConnection,
        delayMs: Long,
        onFire: () -> Unit = {}
    ): () -> Boolean {
        // 0 = menunggu, 1 = watchdog menang, 2 = stop menang.
        val state = AtomicInteger(0)
        val watchdog = Thread {
            try {
                Thread.sleep(delayMs.coerceAtLeast(1L))
            } catch (e: InterruptedException) {
                return@Thread
            }
            if (state.compareAndSet(0, 1)) {
                onFire()
                runCatching { conn.disconnect() }
            }
        }
        watchdog.isDaemon = true
        watchdog.name = "update-header-watchdog"
        watchdog.start()
        return {
            val stopped = state.compareAndSet(0, 2)
            watchdog.interrupt()
            !stopped
        }
    }

    /** Kode redirect bertarget Location (issue #2918,
     *  murni): 304/305/306 bukan redirect bertarget dan
     *  wajib dilaporkan sebagai HTTP code-nya, bukan
     *  "redirect without location". */
    internal fun isTargetRedirectCode(code: Int): Boolean =
        code == 301 || code == 302 || code == 303 ||
            code == 307 || code == 308

    /** Persen progres 0..100, total tak diketahui = 0. Murni. */
    internal fun percentOf(done: Long, total: Long): Int {
        if (total <= 0L) return 0
        return (done * 100 / total).coerceIn(0L, 100L).toInt()
    }

    /**
     * Unduh APK [info] ke cacheDir/updates (sudah tercakup
     * file_paths.xml cache-path "updates"), verifikasi ukuran +
     * paket + versi + tanda tangan. [onProgress] dipanggil dari
     * thread pemanggil (wajib latar); [isCancelled] dinilai tiap
     * potongan. [onConnection] menerima koneksi aktif (null saat
     * lepas) agar Cancel bisa memutusnya seketika, bukan
     * menunggu timeout (issue #2632). Berkas parsial/gagal
     * selalu dibersihkan.
     */
    fun download(
        context: Context,
        info: UpdateInfo,
        isCancelled: () -> Boolean,
        onProgress: (done: Long, total: Long) -> Unit,
        onConnection: (HttpURLConnection?) -> Unit = {}
    ): Result {
        // Single-flight (issue #2628): penjaga klik pemanggil
        // dilepas sebelum unduhan selesai dan Cancel menutup
        // dialog selagi thread lama winding-down, jadi gerbang
        // wajib hidup di sini — unduhan kedua tak boleh menyapu
        // folder/menulis .part yang sama dengan yang pertama.
        if (!gate.tryAcquire()) return Result.Busy
        updatesDirLock.lock()
        try {
            return downloadLocked(
                context, info, isCancelled, onProgress, onConnection
            )
        } finally {
            updatesDirLock.unlock()
            gate.release()
        }
    }

    /** APK update terverifikasi yang sudah tinggal di cache
     *  untuk versi persis [info], atau null (issue #2630):
     *  rotasi/proses mati sesudah unduh tak memaksa unduh
     *  ulang. Berkas dinilai ulang penuh (ukuran + paket +
     *  versi + tanda tangan) sebelum dipercaya lagi. */
    internal fun verifiedCachedFile(
        context: Context,
        info: UpdateInfo
    ): File? = tryWithUpdatesDirLock {
        if (gate.isBusy) return@tryWithUpdatesDirLock null
        val target = File(
            File(context.cacheDir, "updates"),
            "update-${info.versionCode}.apk"
        )
        if (!target.isFile || target.length() <= 0L) {
            return@tryWithUpdatesDirLock null
        }
        // Tanpa apkSize resmi tak ada gerbang ukuran persis
        // untuk berkas cache: unduh ulang agar Content-Length
        // yang menilai (issue #2633).
        if (info.apkSize <= 0L || target.length() != info.apkSize) {
            return@tryWithUpdatesDirLock null
        }
        target.takeIf { verifyApk(context, it, info) == null }
    }

    private fun downloadLocked(
        context: Context,
        info: UpdateInfo,
        isCancelled: () -> Boolean,
        onProgress: (done: Long, total: Long) -> Unit,
        onConnection: (HttpURLConnection?) -> Unit
    ): Result {
        if (!Updater.isOfficialReleaseDownloadUrl(info.apkUrl)) {
            return Result.Failed("update URL is not an official release")
        }
        val dir = File(context.cacheDir, "updates")
        if (!dir.isDirectory && !dir.mkdirs()) {
            return Result.Failed("cannot create update folder")
        }
        // Sisa update lama dibersihkan: hanya satu APK update
        // yang boleh tinggal di cache.
        dir.listFiles()?.forEach { runCatching { it.delete() } }
        val partial = File(dir, "update-${info.versionCode}.apk.part")
        val target = File(dir, "update-${info.versionCode}.apk")
        var total = if (info.apkSize > 0L) info.apkSize else 0L
        // Deadline total sejak mulai (issue #2688); dinilai di
        // tiap putaran redirect dan tiap read (readTimeout 30
        // detik membatasi granularitas pemeriksaannya).
        val startMs = System.nanoTime() / 1_000_000L
        val headerWatchdogFired = AtomicBoolean(false)
        fun elapsedMs(): Long =
            System.nanoTime() / 1_000_000L - startMs
        try {
            var url = info.apkUrl
            var redirects = 0
            while (true) {
                if (isCancelled()) return cancelled(partial)
                if (elapsedMs() > downloadDeadlineMs(total)) {
                    return failed(partial, "download timed out")
                }
                val conn = openPinnedConnection(url) { c ->
                    if (c is HttpsURLConnection) TlsCompat.apply(c, context)
                }
                conn.instanceFollowRedirects = false
                conn.connectTimeout = 20_000
                conn.readTimeout = 30_000
                conn.setRequestProperty("User-Agent", UA)
                // Daftarkan koneksi SEBELUM memblokir di
                // responseCode/read agar Cancel bisa
                // disconnect() seketika (issue #2632); cek batal
                // sesudah registrasi menutup race cancel yang
                // datang sebelum koneksi terdaftar.
                onConnection(conn)
                try {
                    if (isCancelled()) return cancelled(partial)
                    // Fase header di bawah watchdog (issue #2758):
                    // drip header tak lagi menahan melewati
                    // deadline total/90 detik.
                    val stopWatchdog = disconnectAfter(
                        conn,
                        headerWatchdogDelayMs(elapsedMs(), total)
                    ) { headerWatchdogFired.set(true) }
                    var watchdogWon = false
                    val code = try {
                        conn.responseCode
                    } catch (e: Exception) {
                        // Watchdog bisa memenangkan CAS tetapi
                        // onFire belum terpasang saat
                        // responseCode melempar (issue #2918):
                        // vonis stop adalah sumber kebenaran,
                        // tandai timeout sebelum melempar ulang
                        // agar catch luar tak melaporkan pesan
                        // socket mentah.
                        if (stopWatchdog()) headerWatchdogFired.set(true)
                        throw e
                    }
                    watchdogWon = stopWatchdog()
                    if (watchdogWon || headerWatchdogFired.get()) {
                        return failed(partial, "download timed out")
                    }
                    if (isTargetRedirectCode(code)) {
                        val location = conn.getHeaderField("Location")
                            ?: return failed(partial, "redirect without location")
                        val next = runCatching {
                            URL(URL(url), location).toString()
                        }.getOrNull() ?: return failed(partial, "bad redirect")
                        if (!isAllowedRedirectUrl(next)) {
                            return failed(partial, "redirect to untrusted host")
                        }
                        if (++redirects > MAX_REDIRECTS) {
                            return failed(partial, "too many redirects")
                        }
                        url = next
                        continue
                    }
                    if (code != 200) return failed(partial, "HTTP $code")
                    // Gerbang ukuran persis wajib punya angka
                    // sebelum body dibaca (issue #2633): apkSize
                    // resmi, atau Content-Length bila API/cache
                    // tak memberi ukuran. Keduanya absen =
                    // gagal-tertutup, bukan diterima diam-diam.
                    val contentLength = conn
                        .getHeaderField("Content-Length")
                        ?.toLongOrNull() ?: -1L
                    if (info.apkSize > 0L && contentLength > 0L &&
                        contentLength != info.apkSize
                    ) {
                        return failed(
                            partial,
                            "size mismatch: header $contentLength, " +
                                "expected ${info.apkSize}"
                        )
                    }
                    total = effectiveExpectedSize(
                        info.apkSize, contentLength
                    )
                    if (total <= 0L) {
                        return failed(partial, "release size unknown")
                    }
                    if (total > MAX_APK_BYTES) {
                        return failed(
                            partial, "download larger than release size"
                        )
                    }
                    var done = 0L
                    var windowStartMs = elapsedMs()
                    var windowStartBytes = 0L
                    conn.inputStream.use { input ->
                        partial.outputStream().use { output ->
                            val buf = ByteArray(64 * 1024)
                            while (true) {
                                if (isCancelled()) return cancelled(partial)
                                val n = input.read(buf)
                                if (n < 0) break
                                done += n
                                // Deadline total + stall (issue
                                // #2688): drip yang tak pernah
                                // memicu readTimeout tetap mati.
                                val nowMs = elapsedMs()
                                if (nowMs > downloadDeadlineMs(total)) {
                                    return failed(
                                        partial, "download timed out"
                                    )
                                }
                                val gained = done - windowStartBytes
                                if (isDownloadStalled(
                                        nowMs - windowStartMs, gained
                                    )
                                ) {
                                    return failed(
                                        partial, "download stalled"
                                    )
                                }
                                if (gained >= 16L * 1024L) {
                                    windowStartMs = nowMs
                                    windowStartBytes = done
                                }
                                // Lewat ukuran resmi/plafon = berhenti
                                // sekarang, jangan penuhi cache.
                                if (done > MAX_APK_BYTES ||
                                    (total > 0L && done > total)
                                ) {
                                    return failed(partial, "download larger than release size")
                                }
                                output.write(buf, 0, n)
                                onProgress(done, total)
                            }
                        }
                    }
                    if (!isDownloadSizeOk(done, total)) {
                        return failed(
                            partial,
                            "size mismatch: got $done, expected $total"
                        )
                    }
                } finally {
                    onConnection(null)
                    conn.disconnect()
                }
                break
            }
            if (isCancelled()) return cancelled(partial)
            if (!partial.renameTo(target)) {
                return failed(partial, "cannot finalize update file")
            }
            val verdict = verifyApk(context, target, info)
            val afterVerify = verdictAfterVerify(isCancelled(), verdict)
            if (afterVerify != null) {
                runCatching { target.delete() }
                return afterVerify
            }
            return Result.Ok(target)
        } catch (e: Exception) {
            // Exception sesudah renameTo (mis. di verifyApk)
            // meninggalkan target belum-terverifikasi bila hanya
            // partial yang dihapus (issue #2631).
            runCatching { partial.delete() }
            runCatching { target.delete() }
            return when {
                isCancelled() -> Result.Cancelled
                headerWatchdogFired.get() ->
                    Result.Failed("download timed out")
                else -> Result.Failed(
                    e.message ?: e.javaClass.simpleName
                )
            }
        }
    }

    private fun cancelled(partial: File): Result {
        runCatching { partial.delete() }
        return Result.Cancelled
    }

    private fun failed(partial: File, reason: String): Result {
        runCatching { partial.delete() }
        return Result.Failed(reason)
    }

    /** Null bila APK sah dipasang: paket sama, versi persis info
     *  dan lebih baru dari terpasang, tanda tangan sama. Selain
     *  itu alasan penolakan jujur untuk ditampilkan. */
    private fun verifyApk(context: Context, file: File, info: UpdateInfo): String? {
        val pm = context.packageManager
        val archive = archiveInfo(pm, file.absolutePath)
            ?: return "downloaded file is not a readable APK"
        if (archive.packageName != context.packageName) {
            return "APK package does not match this app"
        }
        if (archive.versionCodeCompat().toInt() != info.versionCode) {
            return "APK version does not match the release"
        }
        val installed = installedInfo(pm, context.packageName)
            ?: return "cannot read installed app info"
        if (archive.versionCodeCompat() <= installed.versionCodeCompat()) {
            return "APK is not newer than the installed version"
        }
        val archiveCerts = certDigests(archive)
        val installedCerts = certDigests(installed)
        if (!certDigestsMatch(
                archiveCerts.first, installedCerts.first,
                archiveCerts.second, installedCerts.second
            )
        ) {
            return "APK signature does not match the installed app"
        }
        return null
    }

    @Suppress("DEPRECATION")
    private fun archiveInfo(pm: PackageManager, path: String): PackageInfo? {
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            PackageManager.GET_SIGNING_CERTIFICATES
        } else {
            PackageManager.GET_SIGNATURES
        }
        return runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getPackageArchiveInfo(
                    path,
                    PackageManager.PackageInfoFlags.of(flags.toLong())
                )
            } else {
                pm.getPackageArchiveInfo(path, flags)
            }
        }.getOrNull()
    }

    /** Info terpasang wajib dibaca dengan flag tanda tangan yang
     *  sama; packageInfoCompat memakai flag 0 jadi tak cukup. */
    @Suppress("DEPRECATION")
    private fun installedInfo(pm: PackageManager, packageName: String): PackageInfo? {
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            PackageManager.GET_SIGNING_CERTIFICATES
        } else {
            PackageManager.GET_SIGNATURES
        }
        return runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getPackageInfo(
                    packageName,
                    PackageManager.PackageInfoFlags.of(flags.toLong())
                )
            } else {
                pm.getPackageInfo(packageName, flags)
            }
        }.getOrNull()
    }

    /** Sidik sertifikat + bendera multi-penandatangan. Untuk
     *  penandatangan tunggal yang dinilai adalah riwayat
     *  lineage-nya (issue #2690); multi-penandatangan dinilai
     *  dari penandatangan isi saat ini. */
    @Suppress("DEPRECATION")
    private fun certDigests(info: PackageInfo): Pair<Set<String>, Boolean> {
        var multiple = false
        val certs: List<ByteArray> = if (
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.P
        ) {
            val signing = info.signingInfo
                ?: return emptySet<String>() to false
            multiple = signing.hasMultipleSigners()
            val all = if (multiple) {
                signing.apkContentsSigners
            } else {
                signing.signingCertificateHistory
            }
            all?.map { it.toByteArray() } ?: emptyList()
        } else {
            val sigs = info.signatures?.map { it.toByteArray() }
                ?: emptyList()
            multiple = sigs.size > 1
            sigs
        }
        val digests = certs.map { bytes ->
            MessageDigest.getInstance("SHA-256").digest(bytes)
                .joinToString("") { "%02x".format(it) }
        }.toSet()
        return digests to multiple
    }
}
