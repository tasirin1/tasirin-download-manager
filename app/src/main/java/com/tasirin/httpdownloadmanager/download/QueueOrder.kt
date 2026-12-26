package com.tasirin.httpdownloadmanager.download

import com.tasirin.httpdownloadmanager.data.DownloadItem
import com.tasirin.httpdownloadmanager.data.DownloadItemCodec
import com.tasirin.httpdownloadmanager.data.DownloadState
import com.tasirin.httpdownloadmanager.util.FileNames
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
    INVALID_CHECKSUM,
    QUEUE_LOADING
}

/** Penolakan gerbang muatan awal (issue #2732): selama antrean
 *  tersimpan belum termuat, dedup/cap/nama-unik tak bisa dinilai
 *  terhadap daftar yang belum utuh, jadi penambahan ditolak
 *  eksplisit (pengguna/remote mencoba lagi sesaat lagi) daripada
 *  melahirkan duplikat bernama sama sesudah merge. Murni. */
internal fun addLoadGateRejection(loadComplete: Boolean): AddRejection? =
    if (loadComplete) null else AddRejection.QUEUE_LOADING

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
            (FileNames.sameName(it.fileName, predecessor.fileName) &&
                (it.state == DownloadState.PENDING ||
                    it.state == DownloadState.DOWNLOADING))
        )
}

/** Target monitor dari snapshot tick masih sah pada keadaan
 *  TERKINI (issue #2504)? Probe berjalan berdetik-detik; pendahulu
 *  yang dihapus, dimatikan monitornya, atau berubah status selama
 *  probe tak boleh lagi dibuatkan penerus — tindakan eksplisit
 *  terakhir pengguna menang atas snapshot tick. Murni agar bisa
 *  di-unit-test. */
internal fun isMonitorTargetStillValid(fresh: DownloadItem?): Boolean =
    fresh != null && fresh.monitor && fresh.state == DownloadState.COMPLETED

/** Rotasi daftar mulai indeks [start] melingkar (issue #2663):
 *  tick monitor yang kehabisan anggaran melanjutkan dari item
 *  tertunda, bukan mengulang dari kepala — tanpa rotasi, item
 *  ekor kelaparan probe selamanya bila item terawal selalu
 *  timeout. [start] di luar rentang (daftar menyusut antar-tick)
 *  dilipat modulo. Murni agar bisa di-unit-test. */
internal fun <T> rotateFrom(items: List<T>, start: Int): List<T> {
    if (items.isEmpty()) return items
    val s = start % items.size
    return if (s == 0) items else items.subList(s, items.size) + items.subList(0, s)
}

/** Indeks mulai tick monitor dari IDENTITAS item tertunda
 *  (issue #2671, menggantikan kursor indeks #2663): daftar target
 *  berubah antar-tick (item selesai baru masuk kepala, item
 *  dihapus/dimatikan monitornya), jadi indeks lama menunjuk item
 *  berbeda — satu item terlewat seputaran atau ter-probe dua
 *  kali. [cursorId] yang masih ada di daftar selalu menang di
 *  posisi barunya; bila item kursor sudah hilang, [fallbackIndex]
 *  (posisi terakhirnya) dilipat modulo sebagai pendekatan
 *  terdekat. Daftar kosong 0. Murni agar bisa di-unit-test. */
internal fun monitorStartIndex(
    ids: List<String>,
    cursorId: String?,
    fallbackIndex: Int
): Int {
    if (ids.isEmpty()) return 0
    val byId = if (cursorId == null) -1 else ids.indexOf(cursorId)
    return if (byId >= 0) byId else fallbackIndex % ids.size
}

/** Nama [name] sudah terpakai item lain bagi pengklaim [itemId]
 *  (issue #2662)? Pendahulu yang digantikan pengklaim
 *  (replacesItemId) dikecualikan: penerus monitor mengambil alih
 *  nama pendahulunya (issue #199, pola admission addDownload) —
 *  tanpa pengecualian ini klaim nama saat unduhan mulai selalu
 *  menilai nama pendahulu terpakai sehingga penerus terbit
 *  bersufiks " (1)" dan sufiksnya menumpuk antargenerasi. Item
 *  ketiga bernama sama (termasuk penerus lain pendahulu yang
 *  sama) tetap membuat nama terpakai. Murni agar bisa diuji. */
internal fun isClaimedNameTaken(
    items: List<DownloadItem>,
    itemId: String,
    name: String
): Boolean {
    val replacesId = items.find { it.id == itemId }?.replacesItemId.orEmpty()
    // Beda kapital saja tetap terpakai (issue #2930): partial di
    // folder FAT/exFAT adalah berkas yang sama.
    return items.any {
        it.id != itemId && it.id != replacesId &&
            FileNames.sameName(it.fileName, name)
    }
}

/** Nama akhir sesudah rename partial ke nama klaim gagal (issue
 *  #2669): kembali ke [oldName] hanya bila nama itu bebas bagi
 *  pengklaim — dengan pengecualian pendahulu yang sama seperti
 *  klaim awal ([isClaimedNameTaken], issue #2662). Penerus monitor
 *  lahir bernama pendahulunya; tanpa pengecualian di jalur
 *  pemulihan ini, pendahulu yang masih terdaftar membuat nama lama
 *  dinilai terpakai, nama klaim dipertahankan, dan pemanggil
 *  membuang progres partial padahal nama lama sah diambil alih.
 *  Item ketiga bernama sama tetap memaksa nama klaim. Murni agar
 *  bisa diuji. */
internal fun settledClaimedName(
    items: List<DownloadItem>,
    itemId: String,
    oldName: String,
    claimedName: String
): String = if (isClaimedNameTaken(items, itemId, oldName)) claimedName else oldName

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
        // Bentuk numerik IPv4 (oktal/heksa/bagian pendek, issue
        // #2474) disamakan ke dotted-quad: 0177.0.0.1 dan 0x7f.1
        // adalah host yang sama dengan 127.0.0.1 bagi resolver.
        val host = canonicalNumericIpv4(
            parsed.host.lowercase(Locale.ROOT).trimEnd('.')
        ) ?: parsed.host.lowercase(Locale.ROOT).trimEnd('.')
        val port = parsed.port
        val defaultPort = if (scheme == "http") 80 else 443
        val portPart = if (port != -1 && port != defaultPort) ":$port" else ""
        // URL.host JVM sudah membawa kurung IPv6 (issue #2421):
        // kupas dulu sebelum memasang, jangan jadi [[::1]].
        val bareHost = host.removeSurrounding("[", "]")
        val hostPart = if (bareHost.contains(':')) "[$bareHost]" else bareHost
        val userPart = parsed.userInfo?.let { "$it@" } ?: ""
        // Persen-enkode karakter unreserved disamakan ke literalnya
        // (%7E == ~, issue #2474); persen lain dinormalkan huruf
        // heksanya saja, tak di-decode (mis. %2F bukan pemisah path).
        // Segmen dot diruntuhkan sesudahnya (issue #2599) sehingga
        // /a/../b, /a/./b, dan /%2e%2e/b dinilai resource yang sama
        // dengan /b — server menyajikannya identik.
        val path = removeDotSegmentsForDedup(normalizePercentUnreserved(parsed.path))
            .let { if (it.length > 1) it.trimEnd('/') else "" }
        // Query kosong (".../p?") sama dengan tanpa query (issue #2474).
        val queryPart = parsed.query?.takeIf { it.isNotEmpty() }
            ?.let { "?" + normalizePercentUnreserved(it) } ?: ""
        "$scheme://$userPart$hostPart$portPart$path$queryPart"
    }.getOrDefault(clean)
}

/** Runtuhkan segmen dot path untuk dedup (issue #2599, semantik
 *  RFC 3986 remove_dot_segments): "." dibuang, ".." memakan
 *  segmen sebelumnya dan tak naik di atas akar, segmen kosong
 *  dipertahankan. Garis miring akhir dipertahankan bila path
 *  berakhir '/', '/.', atau '/..' — pemanggil memangkasnya
 *  seperti sebelumnya. Murni; ekspektasi dibuktikan port
 *  Python 1:1. */
internal fun removeDotSegmentsForDedup(path: String): String {
    if (path.isEmpty()) return path
    val trailing = path.endsWith("/") || path.endsWith("/.") ||
        path.endsWith("/..")
    val out = ArrayDeque<String>()
    for (seg in path.split('/')) {
        when (seg) {
            "." -> Unit
            ".." -> if (out.isNotEmpty() && !(out.size == 1 && out.first().isEmpty())) {
                out.removeLast()
            }
            else -> out.addLast(seg)
        }
    }
    var result = out.joinToString("/")
    if (path.startsWith("/") && !result.startsWith("/")) result = "/$result"
    if (trailing && !result.endsWith("/")) result += "/"
    return result
}

/** Dotted-quad dari host IPv4 numerik bentuk inet_aton (issue
 *  #2474): 1-4 bagian desimal/oktal (awalan 0)/heksa (awalan 0x),
 *  bagian terakhir mengisi byte sisanya. Null bila bukan bentuk
 *  numerik sah (hostname biasa tak disentuh). Murni. */
internal fun canonicalNumericIpv4(host: String): String? {
    val parts = host.split('.')
    if (parts.size !in 1..4) return null
    val values = ArrayList<Long>(parts.size)
    for (part in parts) {
        if (part.isEmpty()) return null
        val value = when {
            part.startsWith("0x") -> part.substring(2)
                .takeIf { it.isNotEmpty() && it.all { c ->
                    c.isDigit() || c in 'a'..'f'
                } }?.toLongOrNull(16)
            part.length > 1 && part.startsWith("0") ->
                part.takeIf { it.all { c -> c in '0'..'7' } }
                    ?.toLongOrNull(8)
            part.all { it.isDigit() } -> part.toLongOrNull()
            else -> null
        } ?: return null
        values += value
    }
    if (values.dropLast(1).any { it > 255 }) return null
    val tailBytes = 4 - (values.size - 1)
    val last = values.last()
    if (last >= (1L shl (8 * tailBytes))) return null
    val bytes = values.dropLast(1).toMutableList()
    for (i in tailBytes - 1 downTo 0) {
        bytes += (last shr (8 * i)) and 0xFF
    }
    return bytes.joinToString(".")
}

/** Samakan persen-enkode karakter unreserved RFC 3986 ke literalnya
 *  dan huruf heksa persen lain ke huruf besar (issue #2474). Murni. */
internal fun normalizePercentUnreserved(text: String): String {
    if (!text.contains('%')) return text
    val out = StringBuilder(text.length)
    var i = 0
    while (i < text.length) {
        val c = text[i]
        if (c == '%' && i + 2 < text.length) {
            val hex = text.substring(i + 1, i + 3)
            val value = hex.toIntOrNull(16)
            if (value != null && hex.all {
                    it.isDigit() || it in 'a'..'f' || it in 'A'..'F'
                }
            ) {
                val decoded = value.toChar()
                // Unreserved RFC 3986 hanya ASCII (issue #2551):
                // isLetterOrDigit ikut menerima byte non-ASCII yang
                // "letter" (0xAA, 0xB2, 0xB5) sehingga %B2 terpetakan
                // ke literal yang ter-encode UTF-8 sebagai %C2%B2 —
                // dua URL berbeda dinilai duplikat.
                if (decoded in 'A'..'Z' || decoded in 'a'..'z' ||
                    decoded in '0'..'9' || decoded in "-._~"
                ) {
                    out.append(decoded)
                } else {
                    out.append('%').append(hex.uppercase(Locale.ROOT))
                }
                i += 3
                continue
            }
        }
        out.append(c)
        i++
    }
    return out.toString()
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
    password: String = "",
    // Tujuan/folder ikut dinilai (issue #2478): nilai di atas
    // plafon decode dulu masuk blob lalu dibuang senyap saat muat
    // berikutnya dan item pindah ke folder default.
    destination: String = "",
    folderPath: String = ""
): AddRejection? =
    if (url.length > DownloadItemCodec.MAX_ADD_URL_CHARS ||
        headers.length > DownloadItemCodec.MAX_ADD_HEADERS_CHARS ||
        postBody.length > DownloadItemCodec.MAX_ADD_POST_BODY_CHARS ||
        checksum.length > DownloadItemCodec.MAX_ADD_CHECKSUM_CHARS ||
        username.length > DownloadItemCodec.MAX_ADD_AUTH_CHARS ||
        password.length > DownloadItemCodec.MAX_ADD_AUTH_CHARS ||
        destination.length > DownloadItemCodec.MAX_ADD_PATH_CHARS ||
        folderPath.length > DownloadItemCodec.MAX_ADD_PATH_CHARS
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
