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
    VALUE_TOO_LONG
}

/** Cap antrean aktif (issue #1960): jumlah item PENDING/DOWNLOADING/
 *  PAUSED. 200 cukup untuk pemakaian berat (batch episode/carousel)
 *  sekaligus membatasi blob antrean yang bisa dibengkakkan klien
 *  remote yang bug/loop. Riwayat (COMPLETED/FAILED/CANCELLED) tidak
 *  dihitung — pengguna dengan riwayat panjang tetap bisa menambah. */
internal const val MAX_ACTIVE_QUEUE_ITEMS = 200

/** Status yang dihitung sebagai "masih antre/aktif" (issue #1960). */
internal fun isActiveQueueState(state: DownloadState): Boolean =
    state == DownloadState.PENDING ||
        state == DownloadState.DOWNLOADING ||
        state == DownloadState.PAUSED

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
 *  beban blob. Dipanggil di awal addDownloadDetailed — SEBELUM dedup/cap antrean
 *  dan sebelum item dibuat — sehingga berlaku untuk semua jalur masuk
 *  (remote /api/add, dialog native, share intent, WebExtract):
 *  jalur native tak melewati readForm (plafon form 4 MB), jadi tanpa
 *  gerbang ini ia tanpa batas sama sekali. Penolakan, bukan pemangkasan:
 *  nilai yang dipangkas diam-diam akan merusak permintaan. */
fun checkAddLengthLimits(
    url: String,
    headers: String = "",
    postBody: String = "",
    checksum: String = ""
): AddRejection? =
    if (url.length > DownloadItemCodec.MAX_ADD_URL_CHARS ||
        headers.length > DownloadItemCodec.MAX_ADD_HEADERS_CHARS ||
        postBody.length > DownloadItemCodec.MAX_ADD_POST_BODY_CHARS ||
        checksum.length > DownloadItemCodec.MAX_ADD_CHECKSUM_CHARS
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
