package com.tasirin.httpdownloadmanager.download

import com.tasirin.httpdownloadmanager.data.DownloadItem
import com.tasirin.httpdownloadmanager.data.DownloadItemCodec
import com.tasirin.httpdownloadmanager.data.DownloadState
import java.util.Locale

/** Urutan antrean download (murni, bisa diuji JVM):
 *  prioritas tertinggi dulu; bila smallFirst aktif, ukuran terkecil dulu
 *  (ukuran belum diketahui dimajukan paling akhir). */
fun downloadQueueOrder(smallFirst: Boolean): Comparator<DownloadItem> =
    compareByDescending<DownloadItem> { it.priority }
        .thenBy {
            if (smallFirst && it.totalBytes > 0) it.totalBytes else Long.MAX_VALUE
        }

/** Alasan penolakan penambahan unduhan (issue #1960). */
enum class AddRejection {
    INVALID_URL,
    BLOCKED_HOST,
    DUPLICATE,
    QUEUE_FULL,
    VALUE_TOO_LONG,
    INVALID_CHECKSUM
}

/** Cap antrean aktif (issue #1960): jumlah item PENDING/DOWNLOADING/
 *  PAUSED. 200 cukup untuk pemakaian berat (batch episode/carousel)
 *  sekaligus membatasi blob antrean yang bisa dibengkakkan klien
 *  remote yang bug/loop. Riwayat (COMPLETED/FAILED/CANCELLED) tidak
 *  dihitung — pengguna dengan riwayat panjang tetap bisa menambah. */
internal const val MAX_ACTIVE_QUEUE_ITEMS = 200

/** Cap riwayat antrean (issue #2204): jumlah item COMPLETED/FAILED/
 *  CANCELLED yang dipertahankan. 200 sejajar cap antrean aktif di
 *  atas: riwayat lebih panjang tak lagi menambah guna — pengguna
 *  membersihkannya manual via clearCompleted/clearFailed — tetapi
 *  tanpa plafon, postBody 64 KiB per item (yang tak pernah dibersihkan
 *  saat COMPLETED sebelum #2204) + header/URL menumpuk blob sampai
 *  belasan MB, dan encode + commit SharedPreferences tiap transisi
 *  menjadi beban detik-an. Hitungan kasar plafon: item riwayat
 *  terburuk ~12 KiB (URL 2048 + header 8192 + error 500 +
 *  lain-lain) → 200 item ≈ 2,4 MB UTF-8, ≈ 3,2 MB sesudah base64
 *  4/3× — kecil dibanding antrean aktif yang plafon #2169-nya
 *  sendiri ~17 MB worst-case, jadi total blob kini berbatas, bukan
 *  tak berbatas. */
internal const val MAX_HISTORY_ITEMS = 200

/** Pangkas riwayat ke [maxHistory] entri terbaru (issue #2204,
 *  murni, bisa diuji JVM): semua item aktif dipertahankan; item
 *  riwayat yang dimonitor dipertahankan dan tak dihitung — memangkasnya
 *  mematikan monitor diam-diam; sisanya hanya [maxHistory] yang
 *  terbaru — kunci keterkinian finishedAt (COMPLETED) jatuh ke
 *  addedAt (FAILED/CANCELLED tak selalu mengisi finishedAt). Urutan
 *  daftar dipertahankan (issue #1060: urutan blob adalah urutan
 *  pengguna). Tanpa efek bila riwayat sudah di bawah plafon. */
internal fun pruneHistory(
    items: List<DownloadItem>,
    maxHistory: Int = MAX_HISTORY_ITEMS
): List<DownloadItem> {
    val history = items.filter { !isActiveQueueState(it.state) && !it.monitor }
    if (history.size <= maxHistory) return items
    val keepIds = history
        .sortedByDescending { if (it.finishedAt > 0) it.finishedAt else it.addedAt }
        .take(maxHistory)
        .map { it.id }
        .toSet()
    return items.filter { isActiveQueueState(it.state) || it.monitor || it.id in keepIds }
}

/** Status yang dihitung sebagai "masih antre/aktif" (issue #1960). */
internal fun isActiveQueueState(state: DownloadState): Boolean =
    state == DownloadState.PENDING ||
        state == DownloadState.DOWNLOADING ||
        state == DownloadState.PAUSED

/** Penerus monitor [predecessor] sudah ada dan masih aktif (issue
 *  #2452)? Penerus yang di-PAUSE pengguna tetap penerus: tick monitor
 *  yang tak menghitungnya mem-probe pendahulu tiap interval, mendeteksi
 *  versi baru yang sama, lalu addDownload ditolak DUPLICATE oleh
 *  penerus ter-pause itu — siklus probe+penolakan tanpa henti.
 *  Item bernama sama yang sedang antre/berjalan juga menahan probe
 *  (perilaku lama anti-duplikat), tetapi item bernama sama yang
 *  ter-pause BUKAN penerus pendahulu ini tak ikut menahan. Murni agar
 *  bisa di-unit-test. */
internal fun hasActiveMonitorSuccessor(
    items: List<DownloadItem>,
    predecessor: DownloadItem
): Boolean = items.any {
    it.id != predecessor.id && (
        (it.replacesItemId == predecessor.id && isActiveQueueState(it.state)) ||
            (it.fileName == predecessor.fileName &&
                (it.state == DownloadState.PENDING ||
                    it.state == DownloadState.DOWNLOADING))
        )
}

/** Normalisasi URL untuk dedup (issue #2010): skema dan host dilipat
 *  ke huruf kecil, port default (:80 http / :443 https) dibuang,
 *  fragmen dibuang, garis miring akhir path dibuang (`/a/` == `/a`,
 *  `/` == tanpa path), dan titik akhir host dibuang. Path dan query
 *  dibiarkan apa adanya — path peka huruf-besar di kebanyakan server,
 *  dan query (mis. token tanda tangan CDN) membedakan resource.
 *  URL yang tak terurai jatuh ke string mentah sesudah trim. */
internal fun normalizeUrlForDedup(url: String): String {
    val clean = url.trim()
    return runCatching {
        val parsed = java.net.URL(clean)
        val scheme = parsed.protocol.lowercase(Locale.ROOT)
        if (scheme != "http" && scheme != "https") return@runCatching clean
        val host = parsed.host.lowercase(Locale.ROOT).trimEnd('.')
        val port = parsed.port
        val defaultPort = if (scheme == "http") 80 else 443
        val portPart = if (port != -1 && port != defaultPort) ":$port" else ""
        val hostPart = if (host.contains(':')) "[$host]" else host
        val userPart = parsed.userInfo?.let { "$it@" } ?: ""
        val path = parsed.path.let { if (it.length > 1) it.trimEnd('/') else "" }
        val queryPart = parsed.query?.let { "?$it" } ?: ""
        "$scheme://$userPart$hostPart$portPart$path$queryPart"
    }.getOrDefault(clean)
}

/** Gerbang panjang admission tambah unduhan (issue #2169, murni,
 *  bisa diuji JVM): URL/header/postBody di atas plafon codec
 *  (DownloadItemCodec.MAX_ADD_*) ditolak sebagai VALUE_TOO_LONG.
 *  Checksum ikut sejak issue #2202 (sisa #2169): parseChecksum
 *  hanya membaca token pertama (maks 64 hex + label), jadi nilai
 *  di atas 512 char tak pernah bisa jadi checksum sah — hanya
 *  beban blob. Username/password ikut sejak issue #2235: keduanya
 *  tanpa plafon di admission maupun decode, ikut dienkripsi di blob
 *  dan di-encode Base64 tiap attempt — nilai di atas 256 char
 *  ditolak sama seperti field lain. Dipanggil di awal addDownloadDetailed — SEBELUM dedup/cap antrean
 *  dan sebelum item dibuat — sehingga berlaku untuk semua jalur masuk
 *  (remote /api/add, dialog native, share intent, WebExtract):
 *  jalur native tak melewati readForm (plafon form 4 MB), jadi tanpa
 *  gerbang ini ia tanpa batas sama sekali. Penolakan, bukan pemangkasan:
 *  nilai yang dipangkas diam-diam akan merusak permintaan. */
fun checkAddLengthLimits(
    url: String,
    headers: String = "",
    postBody: String = "",
    checksum: String = "",
    username: String = "",
    password: String = ""
): AddRejection? =
    if (url.length > DownloadItemCodec.MAX_ADD_URL_CHARS ||
        headers.length > DownloadItemCodec.MAX_ADD_HEADERS_CHARS ||
        postBody.length > DownloadItemCodec.MAX_ADD_POST_BODY_CHARS ||
        checksum.length > DownloadItemCodec.MAX_ADD_CHECKSUM_CHARS ||
        username.length > DownloadItemCodec.MAX_ADD_AUTH_CHARS ||
        password.length > DownloadItemCodec.MAX_ADD_AUTH_CHARS
    ) {
        AddRejection.VALUE_TOO_LONG
    } else {
        null
    }

/** Gerbang admission tambah unduhan (issue #1960, murni, bisa diuji JVM):
 *  URL yang sama (sesudah normalisasi, lihat normalizeUrlForDedup)
 *  dengan item yang masih antre/aktif ditolak sebagai DUPLICATE;
 *  antrean aktif yang sudah mencapai cap ditolak sebagai QUEUE_FULL.
 *  Item COMPLETED/FAILED/CANCELLED dengan URL sama BOLEH ditambah
 *  lagi (unduh ulang yang disengaja). Item yang digantikan penerus
 *  monitor (`replacesItemId`) dikecualikan dari dedup — penerus memang
 *  memakai URL pendahulunya. `originalUrls` (issue #2010) memetakan
 *  id item ke URL sosial asalnya: item yang sudah terekstraksi
 *  ber-`url` CDN, jadi penambahan ulang URL halaman sosialnya hanya
 *  tertangkap bila URL asal itu ikut dibandingkan. Dipanggil di dalam
 *  transform addDownload agar vonis atomik terhadap penambahan
 *  bersamaan; DUPLICATE diperiksa dulu supaya antrean yang sudah penuh
 *  tetap memberi alasan yang tepat untuk URL ganda. */
fun checkAddAdmission(
    items: List<DownloadItem>,
    cleanUrl: String,
    replacesItemId: String = "",
    originalUrls: Map<String, String> = emptyMap()
): AddRejection? {
    val normalized = normalizeUrlForDedup(cleanUrl)
    if (items.any {
            it.id != replacesItemId && isActiveQueueState(it.state) &&
                (normalizeUrlForDedup(it.url) == normalized ||
                    originalUrls[it.id]?.let { normalizeUrlForDedup(it) == normalized } == true)
        }
    ) return AddRejection.DUPLICATE
    if (items.count { isActiveQueueState(it.state) } >= MAX_ACTIVE_QUEUE_ITEMS) {
        return AddRejection.QUEUE_FULL
    }
    return null
}
