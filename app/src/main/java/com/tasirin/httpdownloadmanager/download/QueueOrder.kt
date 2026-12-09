package com.tasirin.httpdownloadmanager.download

import com.tasirin.httpdownloadmanager.data.DownloadItem
import com.tasirin.httpdownloadmanager.data.DownloadState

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
    QUEUE_FULL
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

/** Gerbang admission tambah unduhan (issue #1960, murni, bisa diuji JVM):
 *  URL yang sama persis (sesudah trim) dengan item yang masih
 *  antre/aktif ditolak sebagai DUPLICATE; antrean aktif yang sudah
 *  mencapai cap ditolak sebagai QUEUE_FULL. Item COMPLETED/FAILED/
 *  CANCELLED dengan URL sama BOLEH ditambah lagi (unduh ulang yang
 *  disengaja). Item yang digantikan penerus monitor (`replacesItemId`)
 *  dikecualikan dari dedup — penerus memang memakai URL pendahulunya.
 *  Dipanggil di dalam transform addDownload agar vonis atomik terhadap
 *  penambahan bersamaan; DUPLICATE diperiksa dulu supaya antrean yang
 *  sudah penuh tetap memberi alasan yang tepat untuk URL ganda. */
fun checkAddAdmission(
    items: List<DownloadItem>,
    cleanUrl: String,
    replacesItemId: String = ""
): AddRejection? {
    if (items.any {
            it.id != replacesItemId && it.url == cleanUrl &&
                isActiveQueueState(it.state)
        }
    ) return AddRejection.DUPLICATE
    if (items.count { isActiveQueueState(it.state) } >= MAX_ACTIVE_QUEUE_ITEMS) {
        return AddRejection.QUEUE_FULL
    }
    return null
}
