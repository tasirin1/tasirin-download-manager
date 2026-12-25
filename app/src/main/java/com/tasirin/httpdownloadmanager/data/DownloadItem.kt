package com.tasirin.httpdownloadmanager.data

enum class DownloadState {
    PENDING, DOWNLOADING, PAUSED, COMPLETED, FAILED, CANCELLED
}

data class DownloadSegment(
    val index: Int,
    val start: Long,
    val end: Long,
    val downloaded: Long
)

data class DownloadItem(
    val id: String,
    val url: String,
    val fileName: String,
    val state: DownloadState,
    val bytesDownloaded: Long,
    val totalBytes: Long,
    val error: String? = null,
    val contentUri: String? = null,
    val filePath: String? = null,
    val addedAt: Long = System.currentTimeMillis(),
    val finishedAt: Long = 0,
    val nameIsCustom: Boolean = false,
    val autoResume: Boolean = false,
    val username: String = "",
    val password: String = "",
    val headers: String = "",
    val destination: String = "",
    val folderPath: String = "",
    val speedLimitKbps: Int = 0,
    val priority: Int = 0,
    val checksum: String = "",
    val checksumVerified: Boolean = false,
    val mirrors: List<String> = emptyList(),
    val monitor: Boolean = false,
    // Id item pendahulu yang digantikan item ini (penerus monitor, #199):
    // nama pendahulu boleh diambil alih dan berkas terbitnya dihapus saat
    // item ini publish. Kosong = bukan penerus.
    val replacesItemId: String = "",
    val etag: String = "",
    val method: String = "GET",
    val postBody: String = "",
    val segments: List<DownloadSegment> = emptyList(),
    val speedBps: Long = 0,
    val etaSeconds: Long = 0,
    val preferredHeight: Int = 0,
    val preferredAudioLang: String = "",
    val progressPercentOverride: Int = -1,
    val retryCount: Int = 0,
    // Penghitung siklus jeda-jaringan (issue #1613): berapa kali item ini
    // masuk PAUSED lewat cabang jaringan/ekor-terpotong sesudah retry
    // habis, dan berapa byte saat jeda terakhir. Tanpa penghitung ini,
    // tiap jaringan pulih memulai satu siklus retry penuh lagi dan host
    // yang mati permanen tak pernah FAILED (unduhan zombie). Progres
    // nyata antar-jeda mereset hitungan (lihat nextNetworkPauseCycles).
    val networkPauseCycles: Int = 0,
    val networkPauseBytes: Long = 0,
    val totalBytesEstimated: Boolean = false,
    // Terbit jatuh ke lokasi lain (#1643): folder yang diminta gagal
    // dan berkas mendarat di kaskade berikutnya (lihat
    // PublishResult.fellBack). Dicatat di item agar pengguna diberitahu
    // lewat notifikasi selesai, bukan diam-diam.
    val publishedToFallback: Boolean = false,
    // Pindah tak-sempurna (issue #2232, lihat PublishResult.sourceLeft /
    // sidecarFailed): sumber masih ada di lokasi lama dan/atau sidecar
    // checksum gagal tersalin. Dicatat di item (pola publishedToFallback)
    // agar penandanya menetap di baris daftar, bukan hanya toast sesaat.
    val movedSourceLeft: Boolean = false,
    val movedSidecarFailed: Boolean = false,
    // Ditambahkan lewat remote web /api/add (issue #1660): unduhan
    // dari sesi remote TIDAK ikut auto-open (installer/pemutar tak
    // boleh muncul sendiri atas berkas yang dipilih sesi remote,
    // bukan pemilik HP). Default false = ditambahkan di aplikasi
    // (atau antrean lama sebelum flag ini ada).
    val addedViaRemote: Boolean = false
) {
    val progressPercent: Int
        // Bila total asli tidak diketahui, persentase dihitung dari
        // estimasi progres (via progressPercentOverride); jangan pakai total palsu.
        get() = if (state == DownloadState.COMPLETED) {
            // Server kadang melaporkan Content-Length lebih besar dari byte
            // yang benar-benar diterima (mis. CDN Instagram) — download sudah
            // selesai, jadi tampilan harus 100%, bukan 90-95% yang "mentok".
            100
        } else if (progressPercentOverride >= 0) {
            // Server kadang under-report total sehingga hitungan bisa >100.
            progressPercentOverride.coerceIn(0, 100)
        } else if (totalBytes > 0) {
            ((bytesDownloaded * 100) / totalBytes).toInt().coerceIn(0, 100)
        } else {
            0
        }
}

/** True bila ada field tampil/aksi baris yang berbeda antara
 *  daftar terakhir yang diserahkan ke adapter dan daftar baru
 *  (issue #2885). Perbandingan per komponen, BUKAN hash gabungan:
 *  signature hash 31-bit lama bertabrakan (rename "Aa" -> "BB",
 *  hashCode sama-sama 2112) sehingga emisi dinilai tak berubah,
 *  submitList tak jalan, trailing pun tak dijadwalkan, dan baris
 *  item diam basi tanpa batas waktu — kelas yang sama dengan
 *  kartu summary. Daftar field = persis yang dulu
 *  ditandatangani progressSig, termasuk penanda lokasi,
 *  limit/prioritas, dan override persen. Murni agar bisa
 *  di-unit-test. */
internal fun displayFieldsChanged(
    old: List<DownloadItem>,
    new: List<DownloadItem>
): Boolean {
    if (old.size != new.size) return true
    for (i in old.indices) {
        val a = old[i]
        val b = new[i]
        if (a === b) continue
        if (a.id != b.id ||
            a.state != b.state ||
            a.progressPercent != b.progressPercent ||
            a.speedBps != b.speedBps ||
            a.etaSeconds != b.etaSeconds ||
            a.bytesDownloaded != b.bytesDownloaded ||
            a.totalBytes != b.totalBytes ||
            a.fileName != b.fileName ||
            a.error != b.error ||
            a.finishedAt != b.finishedAt ||
            a.contentUri != b.contentUri ||
            a.progressPercentOverride != b.progressPercentOverride ||
            a.filePath != b.filePath ||
            a.checksumVerified != b.checksumVerified ||
            a.monitor != b.monitor ||
            a.totalBytesEstimated != b.totalBytesEstimated ||
            a.speedLimitKbps != b.speedLimitKbps ||
            a.priority != b.priority ||
            a.publishedToFallback != b.publishedToFallback ||
            a.movedSourceLeft != b.movedSourceLeft ||
            a.movedSidecarFailed != b.movedSidecarFailed
        ) {
            return true
        }
    }
    return false
}

/** Progres gabungan notifikasi: hanya item yang totalnya diketahui yang
 *  dihitung; null = semua tak diketahui sehingga tampil indeterminate.
 *  Byte per item dijepit ke totalnya agar over-report satu CDN tak
 *  mendongkrak persen gabungan di atas 100. Murni agar bisa di-unit-test. */
internal fun aggregateDownloadProgress(items: List<DownloadItem>): Int? {
    val known = items.filter { it.totalBytes > 0 }
    if (known.isEmpty()) return null
    // Jumlah jenuh saja tak cukup (issue #2784): dua total
    // mendekati Long.MAX meluap negatif dan progres jadi
    // indeterminate, sedangkan saturasi kedua sisi merusak
    // rasio. Jalur cepat Long eksak; luapan jatuh ke
    // BigInteger yang eksak untuk klaim Content-Length
    // ekstrem server nakal.
    return runCatching {
        var total = 0L
        var done = 0L
        for (item in known) {
            total = Math.addExact(total, item.totalBytes)
            done = Math.addExact(
                done, item.bytesDownloaded.coerceIn(0L, item.totalBytes)
            )
        }
        (Math.multiplyExact(done, 100L) / total).toInt()
    }.getOrElse {
        var total = java.math.BigInteger.ZERO
        var done = java.math.BigInteger.ZERO
        for (item in known) {
            total += java.math.BigInteger.valueOf(item.totalBytes)
            done += java.math.BigInteger.valueOf(
                item.bytesDownloaded.coerceIn(0L, item.totalBytes)
            )
        }
        (done * java.math.BigInteger.valueOf(100L) / total).toInt()
    }.coerceIn(0, 100)
}

/** Progres galeri per nama file (#1647): nama HANYA dipetakan bila
 *  dipakai SATU unduhan aktif. Dua unduhan berbeda yang kebetulan
 *  bernama sama (mis. `video.mp4` dari dua URL/folder berbeda — bisa
 *  terjadi lewat rename/import/restore yang lolos uniquifikasi saat
 *  antre) dulu dipetakan ke progres TERTINGGI (`maxOf`), sehingga
 *  unduhan yang macet di 5% tampil 80% karena kembarannya — galeri
 *  tak bisa membedakan keduanya dari nama saja. Kini nama yang
 *  bertabrakan TIDAK masuk peta: sel parsialnya tampil tanpa persen
 *  (konsumen sudah menangani kunci hilang sebagai -1), bukan angka
 *  tebak-tebakan. Progres per-item yang benar tetap tampil di daftar
 *  unduhan utama (dikunci id item, bukan nama). Item selesai
 *  dikecualikan — galeri memakai entry file asli, bukan parsial.
 *  Murni agar bisa di-unit-test. */
internal fun fileProgressByName(items: List<DownloadItem>): Map<String, Int> =
    items.filter { it.state != DownloadState.COMPLETED }
        .groupBy { it.fileName }
        .filterValues { group -> group.size == 1 }
        .mapValues { (_, group) -> group.single().progressPercent }
