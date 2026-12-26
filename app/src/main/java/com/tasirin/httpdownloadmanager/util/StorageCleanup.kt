package com.tasirin.httpdownloadmanager.util

import android.content.Context
import com.tasirin.httpdownloadmanager.App
import com.tasirin.httpdownloadmanager.data.DownloadItem

/** Pembersihan otomatis saat storage menipis, supaya download tidak mati
 *  di tengah jalan karena "storage penuh". */
object StorageCleanup {

    /** Ambang free space (byte) yang memicu pembersihan. */
    const val LOW_THRESHOLD_BYTES = 512L * 1024 * 1024

    /** Jarak antar pembersihan minimum (menghindari I/O boros). */
    private const val MIN_INTERVAL_MS = 5 * 60 * 1000L

    /** Jarak antar cek StatFs minimum (issue #2912). */
    internal const val CHECK_INTERVAL_MS = 30_000L

    /** Umur maksimal sisa upload chunk (up_*.tmp) di cache. */
    private const val UPLOAD_TMP_MAX_AGE_MS = 24L * 60 * 60 * 1000

    // Throttle memakai jam monotonik agar lompatan jam dinding (NTP/zona)
    // tidak merusak interval; dipasang di bawah lock agar dua pemanggil
    // paralel tidak lolos dan membersihkan ganda.
    private val throttleLock = Any()
    // Nilai awal = "sudah lama berjalan": 0 berarti "baru jalan saat boot"
    // sehingga 5 menit pertama setelah reboot pembersihan selalu ter-throttle
    // padahal belum pernah jalan — tepat saat autostart-boot paling butuh.
    @Volatile private var lastRunElapsed = -MIN_INTERVAL_MS
    // Throttle cek StatFs terpisah (issue #2912): runIfLow
    // dipanggil tiap item mulai/selesai, dan dulu StatFs semua
    // folder tujuan dibayar sebelum throttle cleanup dinilai.
    @Volatile private var lastCheckElapsed = -CHECK_INTERVAL_MS
    // Kegagalan sapuan beruntun (issue #2951, dijaga
    // throttleLock): menentukan backoff percobaan ulang.
    private var consecutiveCleanupFailures = 0

    /** Murni agar bisa diuji unit: true bila jarak sejak run terakhir cukup. */
    internal fun isThrottleOpen(nowElapsed: Long, lastRun: Long): Boolean =
        nowElapsed - lastRun >= MIN_INTERVAL_MS

    /** Murni: true bila cek StatFs boleh dibayar lagi. */
    internal fun isCheckThrottleOpen(nowElapsed: Long, lastCheck: Long): Boolean =
        nowElapsed - lastCheck >= CHECK_INTERVAL_MS

    /** Jeda percobaan ulang sesudah kegagalan sapuan ke-[failures]
     *  beruntun (issue #2951, murni): kegagalan pertama dicoba
     *  lagi sesudah throttle cek (transien), kegagalan
     *  deterministik yang sama mundur berlipat sampai interval
     *  penuh -- bukan mengulang listing folder tiap 30 detik
     *  selama storage rendah. */
    internal fun cleanupFailureRetryDelayMs(failures: Int): Long {
        val shift = (failures - 1).coerceIn(0, 4)
        return minOf(MIN_INTERVAL_MS, CHECK_INTERVAL_MS shl shift)
    }

    /** Murni agar bisa diuji unit: true bila sapuan low-storage boleh
     *  jalan (issue #1683). Ruang bebas harus TERBACA dan di bawah
     *  ambang; bila tak terbaca (null), jangan sapu — StatFs yang gagal
     *  bukan bukti ruang habis, dan sapuan di sini destruktif (partial
     *  yatim + thumbnail lama + sisa upload dihapus). */
    internal fun shouldRunLowStorageCleanup(freeBytes: Long?, thresholdBytes: Long): Boolean =
        freeBytes != null && freeBytes <= thresholdBytes

    /** Jalankan bila free space di bawah ambang; kembalikan byte yang dibebaskan. */
    fun runIfLow(context: Context, items: List<DownloadItem>): Long {
        // Klaim slot cek sebelum StatFs mana pun (issue
        // #2912): antrean besar tak lagi membayar StatFs tiap
        // folder pada tiap penyelesaian item.
        synchronized(throttleLock) {
            val now = android.os.SystemClock.elapsedRealtime()
            if (!isCheckThrottleOpen(now, lastCheckElapsed)) return 0L
            lastCheckElapsed = now
        }
        val saver = FileSaver(context)
        // Ruang tak terbaca = JANGAN sapu (issue #1683): dulu
        // destinationFreeBytes() gagal-tertutup ke 0 bila StatFs
        // downloadDir gagal, sehingga glitch baca sesaat langsung
        // memicu sapuan destruktif walau storage sebenarnya lega.
        // Volume tujuan item ikut dinilai (issue #2438): SSD hampir
        // penuh dulu tak memicu sapuan karena hanya volume
        // internal/teks yang dinilai, padahal .part item hidup di
        // folder aplikasi SSD itu. StatFs folder tujuan menilai
        // filesystem yang sama dengan folder aplikasinya.
        var free = saver.destinationFreeBytesOrNull()
        items.mapNotNull { it.folderPath?.takeIf { path -> path.isNotBlank() } }
            .distinct()
            .forEach { folderPath ->
                free = minFreeBytes(free, saver.destinationFreeBytesOrNull(folderPath))
            }
        if (!shouldRunLowStorageCleanup(free, LOW_THRESHOLD_BYTES)) return 0L
        // Di sini free pasti non-null (helper memastikan); penegas
        // untuk compiler agar baris log di bawah tak perlu `?: 0L`.
        val freeKnown = free ?: return 0L
        val runStartedElapsed: Long
        synchronized(throttleLock) {
            val now = android.os.SystemClock.elapsedRealtime()
            if (!isThrottleOpen(now, lastRunElapsed)) return 0L
            runStartedElapsed = now
            lastRunElapsed = now
        }
        // Tiap sub-cleanup terisolasi (issue #2912):
        // exception satu bagian dulu berpropagasi ke engine
        // dan mengonsumsi jendela throttle 5 menit. Kini
        // bagian lain tetap jalan; kegagalan menjadwalkan
        // percobaan ulang ber-backoff (issue #2951), bukan
        // mengembalikan throttle penuh ke nilai sebelumnya.
        var freed = 0L
        var failed = false
        listOf<() -> Long>(
            { saver.cleanupOrphanPartials(items) },
            { MediaLibrary.cleanupOldThumbs(context) },
            { cleanupUploadTemps(context) }
        ).forEach { part ->
            runCatching { freed += part() }.onFailure { failed = true }
        }
        synchronized(throttleLock) {
            if (failed) {
                consecutiveCleanupFailures++
                // Jangkar digeser agar throttle terbuka lagi
                // sesudah jeda backoff dari awal run ini.
                lastRunElapsed = runStartedElapsed - MIN_INTERVAL_MS +
                    cleanupFailureRetryDelayMs(consecutiveCleanupFailures)
            } else {
                consecutiveCleanupFailures = 0
            }
        }
        if (freed > 0) {
            App.logEvent(
                "STORAGE LOW (${Formats.bytes(freeKnown)} free) — freed ${Formats.bytes(freed)}"
            )
        }
        return freed
    }

    /** Hapus sisa upload chunk (up_*.tmp) yang sudah basi dari cacheDir. */
    private fun cleanupUploadTemps(
        context: Context,
        maxAgeMs: Long = UPLOAD_TMP_MAX_AGE_MS
    ): Long {
        val dir = context.cacheDir
        if (!dir.isDirectory) return 0L
        val now = System.currentTimeMillis()
        var freed = 0L
        runCatching {
            dir.listFiles()?.forEach { f ->
                val name = f.name
                if (f.isFile && name.startsWith("up_") && name.endsWith(".tmp") &&
                    now - f.lastModified() > maxAgeMs
                ) {
                    runCatching {
                        val size = f.length()
                        if (f.delete()) freed += size
                    }
                }
            }
        }
        return freed
    }
}
