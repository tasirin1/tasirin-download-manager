package com.tasirin.httpdownloadmanager.util

import android.annotation.SuppressLint
import android.content.ContentUris
import android.content.Context
import android.database.ContentObserver
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.util.Base64
import androidx.documentfile.provider.DocumentFile
import com.tasirin.httpdownloadmanager.remote.ServerSecurity
import com.tasirin.httpdownloadmanager.remote.deleteThumbCacheFileIfOld
import java.io.File
import kotlin.concurrent.withLock

object MediaLibrary {

    private const val SCAN_TTL_MS = 30_000L
    /** Batas tunggu penunggu scan galeri (issue #2897): scan
     *  pemilik giliran yang macet di IPC provider tak boleh
     *  mengunci semua permintaan galeri berikutnya selamanya. */
    internal const val SCAN_WAIT_TIMEOUT_MS = 60_000L
    // TTL fallback panjang (dulu 600_000L) DIHAPUS — issue #1648: ia
    // dibenarkan dengan "perubahan MediaStore membatalkan cache via
    // ContentObserver", tetapi isi hasil fallback BUKAN dari MediaStore —
    // ia dari walk filesystem + folder SAF/teks, yang justru TIDAK
    // diawasi observer. Akibatnya video yang dihapus aplikasi lain dari
    // folder SAF tetap tercantum sampai 10 menit. Kini fallback memakai
    // TTL yang sama (30 dtk); walk ~2-3 dtk hanya berjalan saat
    // MediaStore kosong dan paling sering sekali per 30 dtk.
    /** Batas absolut entry yang di-hold di memori (galeri + remote web). */
    const val GALLERY_MAX_ENTRIES = 3000
    /** Batas baris kursor MediaStore yang DIPERIKSA per scan (issue
     *  #1479): plafon entri diterima saja tidak membatasi kerja loop —
     *  di API <29 tanpa pra-saring SQL, baris di luar folder pilihan
     *  bisa berjumlah jauh lebih besar dan semuanya ikut di-stat.
     *  4x plafon entri memberi ruang bagi baris basi/luar-folder tanpa
     *  kerja yang tak terbatas. */
    private const val MAX_SCAN_EXAMINED_ROWS = GALLERY_MAX_ENTRIES * 4

    /** Daftar pindai sudah mencapai plafon entri (issue #2298):
     *  blok datar folder teks/internal/Download publik dulu tanpa
     *  plafon — semua video dimaterialkan + token disegel per
     *  berkas sebelum take akhir. Murni. */
    internal fun isGalleryScanFull(size: Int): Boolean = size >= GALLERY_MAX_ENTRIES

    /** Penambahan blok folder terpilih boleh melewati plafon global
     *  (issue #2535): anggaran blok itu sendiri (issue #446) yang
     *  membatasinya, bukan sisa global yang bisa nol. Murni. */
    internal fun galleryAddAllowed(size: Int, bypassGlobalCap: Boolean): Boolean =
        bypassGlobalCap || !isGalleryScanFull(size)

    /** Ambang modified kandidat blok folder terpilih (issue #2582,
     *  murni): daftar final berplafon [cap] dan tersortir modified
     *  menurun stabil, jadi kandidat hanya bisa masuk bila daftar
     *  distinct tersaring belum penuh (ambang Long.MIN_VALUE) atau
     *  modified-nya melewati modified terkecil di antara [cap]
     *  teratas yang sudah ada. Kandidat di bawah ambang tak pernah
     *  tampil -- mematerialkannya (entri + token tersegel) hanya
     *  menggandakan daftar sebelum dedupe+sort+take akhir. */
    internal fun selectedScanCutoff(
        modifieds: List<Long>,
        cap: Int = GALLERY_MAX_ENTRIES
    ): Long {
        val limit = cap.coerceAtLeast(1)
        if (modifieds.size < limit) return Long.MIN_VALUE
        return modifieds.sortedDescending()[limit - 1]
    }

    internal fun selectedScanCandidateAllowed(
        modified: Long,
        cutoff: Long
    ): Boolean = modified > cutoff
    /** Batas baris LUAR-folder yang dilewati per scan saat saringan
     *  folder aktif (issue #1503): baris luar-folder murah (pencocokan
     *  string saja, tanpa stat sejak #1479), jadi plafonnya jauh lebih
     *  longgar daripada plafon baris relevan di atas — fungsinya
     *  jaring pengaman kerja untuk pustaka patologis, bukan pemotong
     *  hasil folder terpilih. */
    private const val MAX_SCAN_SKIPPED_ROWS = MAX_SCAN_EXAMINED_ROWS * 8

    /** Plafon baris dilewati tercapai (issue #2645): baris
     *  DISPLAY_NAME null ikut menagih plafon longgar ini —
     *  dulu continue sebelum kedua penghitung, jadi kursor
     *  jutaan baris null-name dipindai seluruhnya. Murni. */
    internal fun scanSkippedCapReached(skipped: Int): Boolean =
        skipped > MAX_SCAN_SKIPPED_ROWS

    /** Anggaran berkas thumbs yang diperiksa per cleanup
     *  (issue #2645); sisanya dibersihkan startup berikut. */
    private const val MAX_THUMB_CLEANUP_EXAMINED = 4096

    /** Kursor cleanup berikutnya (issue #2770, murni;
     *  benih waktu lama dibuang issue #2771 karena selaras
     *  cadence mingguan dan ekor bisa starvation permanen —
     *  kursor maju per run, tak peduli jarak antar-run):
     *  lintasan pertama berhenti karena anggaran -> lanjut dari
     *  start+terperiksa; mencapai EOF lalu membungkus -> lanjut
     *  dari jumlah terperiksa sesudah bungkus, atau 0 bila
     *  seluruh folder sudah terperiksa. Ekspektasi dibuktikan
     *  port Python 1:1 (audit-dm-20261225-5/port-2770.py). */
    internal fun nextThumbCleanupCursor(
        start: Int,
        examinedFirst: Int,
        firstCompleted: Boolean,
        wrapExamined: Int,
        wrapCompleted: Boolean
    ): Int = when {
        !firstCompleted -> start + examinedFirst
        start == 0 -> 0
        wrapCompleted -> 0
        else -> wrapExamined
    }

    /** Lintasan bungkus cleanup tuntas (issue #2835, murni):
     *  enumerate mengembalikan false BAIK saat anggaran habis
     *  MAUPUN saat lambda menghentikannya sesudah seluruh
     *  entri sebelum kursor terperiksa — yang kedua adalah
     *  cakupan penuh dan kursor wajib reset 0, bukan menetap
     *  di start. [wrapIndex] menghitung entri yang terlihat
     *  di lintasan bungkus termasuk entri penghenti sesudah
     *  start; EOF enumerate (folder menyusut di bawah start)
     *  juga tuntas. Ekspektasi dibuktikan port Python 1:1. */
    internal fun thumbWrapCompleted(
        wrapIndex: Int,
        start: Int,
        enumerateCompleted: Boolean
    ): Boolean = enumerateCompleted || wrapIndex > start

    /** Kursor sesudah enumerasi cleanup gagal (issue #2836,
     *  murni): lewati satu titik gagalnya. Kegagalan
     *  deterministik di posisi tetap (entri rusak/izin
     *  berubah) dulu memacetkan kursor selamanya — API >= 26
     *  exception keluar sebelum kursor disimpan, API < 26
     *  kegagalan saat melewati entri sebelum kursor
     *  mengembalikan kursor yang sama. [seen] = entri yang
     *  sudah terlihat di lintasan yang gagal; entri yang
     *  terlewati dinilai lagi pada siklus bungkus berikut.
     *  Ekspektasi dibuktikan port Python 1:1. */
    /** Batas kegagalan enumerasi nol-progres beruntun sebelum
     *  kursor cleanup dipaksa maju satu titik (issue #2957). */
    internal const val THUMB_CLEANUP_FAILURE_LIMIT = 3

    internal fun thumbCleanupCursorAfterError(
        seen: Int,
        examined: Int,
        fallback: Int,
        failureStreak: Int = 0
    ): Int = when {
        examined > 0 -> seen + 1
        // Gagal tanpa progres BERUNTUN (issue #2957):
        // kegagalan deterministik di titik yang sama dulu
        // memacetkan kursor selamanya dan ekor folder tak
        // pernah dibersihkan. Sesudah batas beruntun, lewati
        // satu titik itu; entri terlewati dinilai lagi pada
        // siklus bungkus berikut.
        // Kegagalan di fase lewati-sebelum-kursor (issue
        // #3002): seen berhenti sebelum fallback, jadi maju
        // ke fallback + 1 tak pernah melewati titik gagal
        // dan kursor tumbuh tanpa mencapai ekor. Sesudah
        // streak, kursor direset ke awal agar entri kepala
        // benar-benar terperiksa lagi pada run berikutnya;
        // kegagalan tepat di titik kursor tetap maju satu.
        failureStreak >= THUMB_CLEANUP_FAILURE_LIMIT ->
            if (seen in 1 until fallback) 0 else fallback + 1
        // Gagal tanpa satu pun entri terperiksa (issue
        // #2917) adalah direktori tak terbaca sesaat, bukan
        // entri rusak deterministik: kursor tetap di titik
        // mulai agar jendela yang sama dicoba lagi, bukan
        // maju melewatinya dan membuang satu siklus bungkus.
        else -> fallback
    }

    /** Streak kegagalan nol-progres termasuk cleanup ini
     *  (issue #2957, murni): hanya kegagalan tanpa entri
     *  terperiksa yang menaikkan streak. */
    internal fun thumbCleanupFailureStreakNow(
        previous: Int,
        failed: Boolean,
        examined: Int
    ): Int = if (failed && examined == 0) previous + 1 else 0

    /** Anggaran simpul yang DIKUNJUNGI per scan (issue #2440):
     *  plafon entri diterima saja tak membatasi traversal -- pohon
     *  SAF/folder raksasa berisi sedikit video ditelusuri penuh
     *  tiap cache-miss (IPC listFiles per direktori SAF). Anggaran
     *  bersama seluruh blok traversal satu scan; hasil terpotong
     *  tetap sah sebagian, scan berikut melanjutkan dari cache
     *  yang sama seperti plafon entri. */
    internal const val MAX_SCAN_VISITED_NODES = 20_000
    internal fun scanVisitBudgetExhausted(visited: Int): Boolean =
        visited >= MAX_SCAN_VISITED_NODES

    /** Berapa anak satu direktori boleh diambil dari sisa anggaran
     *  kunjungan (issue #2539, murni): direktori raksasa tak boleh
     *  dimaterialkan/diproses melewati anggaran bersama. */
    internal fun scanVisitTake(visited: Int, childCount: Int): Int =
        minOf(childCount, (MAX_SCAN_VISITED_NODES - visited).coerceAtLeast(0))

    /** Berapa baris ekstra nama-saja pencarian .nomedia satu
     *  direktori SAF boleh dibaca (issue #2936, murni): plafon
     *  longgar 8x jendela anak per direktori (#2645) kini juga
     *  berbagi anggaran GLOBAL per scan sebesar anggaran
     *  kunjungan, jadi subdirektori raksasa berikutnya tak
     *  mengulang sampai 160 ribu moveToNext IPC masing-masing.
     *  Anggaran ekstra terpisah dari visitedNodes agar satu
     *  folder raksasa tak membakar anggaran blok berikutnya
     *  (#2704); total baris kursor pohon SAF per scan kini
     *  terikat 2x anggaran kunjungan. */
    internal fun nomediaExtraTake(limit: Int, extraUsed: Int): Int =
        minOf(
            limit * 8,
            (MAX_SCAN_VISITED_NODES - extraUsed).coerceAtLeast(0)
        )
    private const val THUMB_MAX_AGE_MS = 7L * 24 * 60 * 60 * 1000

    // TTL disimpan per-cache: cache fallback (600 dtk) yang masih valid
    // tak boleh memakai TTL 600 dtk bila MediaStore sudah pulih (30 dtk).
    private data class ScanCache(
        val ts: Long,
        val items: List<MediaEntry>,
        val total: Int,
        val ttlMs: Long,
        val usedFallback: Boolean,
        val hadError: Boolean = false
    )
    @Volatile
    private var scanCache: ScanCache? = null
    private var scanCacheFolderKey: List<String> = emptyList()

    // Kunci cache scan adalah ReentrantLock + Condition, BUKAN monitor
    // yang ditahan selama scan (issue #1051): scan tak-tercache bisa
    // berjalan detik-detik (walk filesystem TV box), dan invalidasi
    // murah (notifyMediaChanged/invalidateScanCache dari jalur unduhan
    // selesai) tak boleh mengantre di belakangnya. Scan berjalan di
    // LUAR kunci; kunci hanya menjaga cache + giliran scan (Condition
    // menunggu scan lain selesai agar dedupe tetap berlaku untuk
    // sesama pemindai). scanCacheGeneration naik di tiap invalidasi:
    // hasil scan yang dimulai sebelum invalidasi tak boleh diterbitkan
    // sesudahnya (akan menghidupkan lagi cache yang baru dikosongkan).
    private val scanLock = java.util.concurrent.locks.ReentrantLock()
    private val scanDone = scanLock.newCondition()
    private var scanInProgress = false
    /** Awal scan pemilik giliran (elapsedRealtime, dijaga
     *  scanLock): jangkar deadline BERSAMA penunggu (issue
     *  #2935) agar scan macet yang sama tak memungut 60 detik
     *  dari tiap pemanggil berikutnya. */
    private var scanOwnerStartedElapsedMs = 0L
    private var scanCacheGeneration = 0L
    @Volatile private var observerRegistered = false
    // Tahan ContentObserver seumur proses: observer lokal yang tak direferensikan
    // bisa dikumpulkan GC sehingga onChange berhenti dipanggil diam-diam dan
    // cache galeri basi sampai TTL habis (pola sama seperti NetworkCallback di App).
    @Volatile private var mediaObserver: ContentObserver? = null
    /** Tree URI SAF yang sudah didaftarkan ke [mediaObserver]
     *  (issue #1648). Berganti folder mendaftarkan ulang observer
     *  secara penuh (issue #2916) agar URI lama terlepas, bukan
     *  menumpuk registrasi aditif seumur proses. */
    @Volatile private var observedSafUri: Uri? = null
    @Volatile private var safRegisterAttemptUri: Uri? = null
    @Volatile private var safRegisterAttemptElapsed = 0L

    /** Hasil scan galeri: [items] = daftar lengkap hingga GALLERY_MAX_ENTRIES
     *  (cache; pemotongan per halaman dilakukan di scanCached/scan),
     *  [total] = jumlah entry unik sebenarnya — dipakai server untuk
     *  menghitung `hasMore` tanpa menahan daftar penuh. */
    class MediaScanResult(
        val items: List<MediaEntry>,
        val total: Int,
        /** true bila hasil berasal dari fallback scan filesystem (MediaStore
         *  kosong) — cache harus lebih lama karena traversal-nya mahal. */
        val usedFallback: Boolean = false,
        /** true bila kueri MediaStore melempar atau walk fallback gagal
         *  selama scan ini (issue #1400): hasilnya bisa "kosong karena
         *  gagal", jadi TTL panjang fallback tidak berlaku untuknya. */
        val hadError: Boolean = false
    )

    /** Koleksi MediaStore untuk root folder media (dipakai saat browsing). */
    // Escape LIKE lokal (duplikat disengaja 10 baris agar util tak bergantung ke remote;
    // ServerSecurity punya versi sendiri untuk jalur server).
    private fun escapeLike(s: String): String {
        val sb = StringBuilder(s.length)
        for (c in s) {
            if (c == '\\' || c == '%' || c == '_') sb.append('\\')
            sb.append(c)
        }
        return sb.toString()
    }

    // Samakan segmen pertama path tanpa alokasi trim/substring/lowercase.
    private fun firstSegmentEquals(path: String, vararg names: String): Boolean {
        var s = 0
        val n = path.length
        while (s < n && path[s] == '/') s++
        var e = s
        while (e < n && path[e] != '/') e++
        for (name in names) {
            if (e - s != name.length) continue
            if (path.regionMatches(s, name, 0, name.length, ignoreCase = true)) return true
        }
        return false
    }

    fun mediaCollectionForRoot(root: String): Uri {
        return when {
            firstSegmentEquals(root, "pictures", "dcim") -> MediaStore.Images.Media.EXTERNAL_CONTENT_URI
            firstSegmentEquals(root, "movies") -> MediaStore.Video.Media.EXTERNAL_CONTENT_URI
            else -> downloadsCollection()
        }
    }

    /** Koleksi MediaStore untuk menyimpan file; fallback ke Downloads bila
     *  MIME tidak cocok dengan koleksi media (mis. APK ke Pictures). */
    fun mediaCollectionFor(relativePath: String?, mime: String): Uri {
        val root = relativePath.orEmpty()
        return when {
            firstSegmentEquals(root, "pictures", "dcim") ->
                if (mime.startsWith("image/")) MediaStore.Images.Media.EXTERNAL_CONTENT_URI
                else downloadsCollection()
            firstSegmentEquals(root, "movies") ->
                if (mime.startsWith("video/")) MediaStore.Video.Media.EXTERNAL_CONTENT_URI
                else downloadsCollection()
            else -> downloadsCollection()
        }
    }

    /** Koleksi tempat sebuah URI MediaStore BENAR-BENAR hidup, dibaca
     *  dari segmen path URI-nya sendiri (issue #444) — bukan dari mime
     *  nama berkas saat ini: sesudah rename lintas-ekstensi (video
     *  .mp4 -> .bin) mime nama berjalan tak lagi mencerminkan koleksi
     *  tempat berkas diterbitkan, dan kueri keunikan ke koleksi yang
     *  salah membuat duplikat nama di folder asal lolos lagi. */
    fun mediaCollectionForUri(uri: Uri): Uri {
        val seg = uri.pathSegments
        return when {
            seg.contains("video") -> MediaStore.Video.Media.EXTERNAL_CONTENT_URI
            seg.contains("images") -> MediaStore.Images.Media.EXTERNAL_CONTENT_URI
            seg.contains("audio") -> MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
            else -> downloadsCollection()
        }
    }

    /** Koleksi Downloads (API 29+); fallback aman "Files" untuk Android 6-9.
     *  Pemanggil sudah guard API 29, jadi fallback tidak pernah terpakai. */
    private fun downloadsCollection(): Uri =
        if (Build.VERSION.SDK_INT >= 29) MediaStore.Downloads.EXTERNAL_CONTENT_URI
        else MediaStore.Files.getContentUri("external")

    data class MediaEntry(
        val name: String,
        val size: Long,
        val modified: Long,
        val isVideo: Boolean,
        val token: String,
        val filePath: String? = null,
        val contentUri: String? = null,
        val isPartial: Boolean = false,
        val progressPercent: Int = -1,
        val durationMs: Long = 0L,
        val relativePath: String? = null,
        // Nama volume MediaStore asal entri (API 29+; "external_primary"
        // untuk penyimpanan internal). Dipakai kunci dedupe (issue
        // #532): RELATIVE_PATH relatif terhadap volume ASAL, bukan
        // selalu root primer.
        val volumeName: String? = null
    )

    /** Turunkan (relativePath, volumeName) dari URI dokumen SAF
     *  externalstorage (#1646), murni: document ID "primary:Movies/a.mp4"
     *  -> ("Movies/", "external_primary"); "1234-ABCD:Movies/a.mp4" ->
     *  ("Movies/", "1234-ABCD"). URI lain (provider SAF lain, tanpa
     *  segmen /document/, ID tanpa ':') -> null (tak terurai — entri
     *  tetap berkunci uri: seperti dulu). Segmen terakhir URI di-decode
     *  %XX lewat URLDecoder (murni JVM — Uri.decode adalah stub di
     *  unit test); '+' mentah dipertahankan harfiah seperti Uri.decode
     *  (bukan spasi). relativePath memakai format RELATIVE_PATH
     *  MediaStore (diakhiri '/'; "" = akar volume). */
    internal fun safExternalRelative(docUri: String): Pair<String, String>? {
        val prefix = "content://com.android.externalstorage.documents/"
        if (!docUri.startsWith(prefix)) return null
        val marker = "/document/"
        val idx = docUri.lastIndexOf(marker)
        if (idx < 0) return null
        val seg = docUri.substring(idx + marker.length)
        if (seg.isEmpty() || seg.contains('/')) return null
        val docId = runCatching {
            java.net.URLDecoder.decode(seg.replace("+", "%2B"), "UTF-8")
        }.getOrNull() ?: return null
        val colon = docId.indexOf(':')
        if (colon <= 0) return null
        val volume = docId.substring(0, colon)
        val path = docId.substring(colon + 1)
        if (path.isEmpty()) return null
        val slash = path.lastIndexOf('/')
        val relative = if (slash < 0) "" else path.substring(0, slash + 1)
        val volumeName = if (volume == "primary") "external_primary" else volume
        return relative to volumeName
    }

    /** Petakan path absolut volume sekunder /storage/<UUID>/... ke
     *  (volume, path-relatif) (#1646), murni: UUID pola 4-heks-'-'4-heks
     *  (SD card / USB / adopted). Segmen lain ("emulated", "self", ...)
     *  -> null (tetap abs: seperti dulu). */
    private val VOLUME_UUID_RE = Regex("[0-9A-Fa-f]{4}-[0-9A-Fa-f]{4}")

    internal fun secondaryVolumeRelative(path: String): Pair<String, String>? {
        if (!path.startsWith("/storage/")) return null
        val rest = path.removePrefix("/storage/")
        val slash = rest.indexOf('/')
        if (slash < 0) return null
        val vol = rest.substring(0, slash)
        if (!VOLUME_UUID_RE.matches(vol)) return null
        val rel = rest.substring(slash + 1)
        if (rel.isEmpty()) return null
        return vol to rel
    }

    /** Kunci identitas lintas sumber untuk dedupe scan (issue #515).
     *  Entri MediaStore ber-DATA null dulu berkunci contentUri sedangkan
     *  pasangan filesystem-nya berkunci path absolut — kunci berbeda,
     *  video yang sama tampil dua kali. Kini keduanya diturunkan ke
     *  path relatif terhadap [galleryRoot] bila memungkinkan: entri
     *  ber-filePath memakai path relatifnya, entri tanpa filePath
     *  memakai relativePath MediaStore + nama. Di luar itu (API < 29
     *  tanpa relativePath, atau path di luar root) jatuh ke identitas
     *  lama. Murni agar bisa di-unit-test. */
    internal fun kunciDedupeGaleri(
        filePath: String?,
        relativePath: String?,
        name: String,
        contentUri: String?,
        token: String,
        galleryRoot: String,
        volumeName: String? = null
    ): String {
        if (filePath != null) {
            // Alias root primer dinormalkan (issue #2779):
            // kandidat folder terpilih /sdcard/Movies/x.mp4 dan
            // baris MediaStore /storage/emulated/0/Movies/x.mp4
            // adalah berkas sama dan wajib satu kunci.
            val canonicalPath = canonicalPrimaryFolder(filePath)
            val root = canonicalPrimaryFolder(galleryRoot).trimEnd('/')
            if (canonicalPath.startsWith("$root/")) {
                return "rel:" + canonicalPath.substring(root.length + 1)
            }
            // Volume sekunder (#1646): DATA /storage/<UUID>/... dipetakan
            // ke kunci berlingkup volume agar menyatu dengan pasangan SAF /
            // MediaStore ber-DATA null di volume yang sama — dan tak pernah
            // menabrak berkas senama di volume lain (lindungan #532).
            secondaryVolumeRelative(canonicalPath)?.let { (vol, rel) ->
                return "vol:$vol:$rel"
            }
            return "abs:$canonicalPath"
        }
        // Volume non-primer (issue #532): relativePath entri ini
        // relatif terhadap volume ASALNYA (mis. SD card), bukan
        // galleryRoot primer — menyatukannya ke rel: akan menabrak
        // berkas BERBEDA senama di akar/subfolder primer. Sejak #1646
        // kuncinya berlingkup volume (vol:<uuid>:...) sehingga pasangan
        // lintas sumber di volume yang sama tetap menyatu, tanpa
        // menabrak primer. Tanpa relativePath tetap jatuh ke uri:.
        if (volumeName != null && volumeName != "external_primary") {
            if (relativePath != null) {
                val rel = relativePath.trim('/')
                return if (rel.isEmpty()) "vol:$volumeName:$name" else "vol:$volumeName:$rel/$name"
            }
            return "uri:" + (contentUri ?: token)
        }
        if (relativePath != null) {
            val rel = relativePath.trim('/')
            // Kosong sesudah trim = berkas tepat di AKAR volume
            // (issue #525): kuncinya rel:<nama>, sama seperti pasangan
            // filesystem <root>/<nama> — bukan jatuh ke uri:.
            return if (rel.isEmpty()) "rel:$name" else "rel:$rel/$name"
        }
        return "uri:" + (contentUri ?: token)
    }

    /** Dedupe hasil scan per kunci (issue #1423): entri PERTAMA per
     *  kunci dipertahankan (identik distinctBy), tetapi durationMs-nya
     *  diadopsi dari duplikat bila entri pertama tak punya durasi dan
     *  duplikat punya. Durasi hanya dibawa baris MediaStore, sedangkan
     *  blok filesystem yang mengisi daftar lebih dulu selalu
     *  ber-durationMs 0 — distinctBy polos membuang baris MediaStore
     *  beserta durasinya untuk berkas yang ditemukan filesystem lebih
     *  dulu, melanggar niat desain blok 6. Urutan hasil = urutan
     *  kemunculan pertama per kunci. Murni agar bisa di-unit-test. */
    internal fun dedupeGaleri(
        entries: List<MediaEntry>,
        keyOf: (MediaEntry) -> String
    ): List<MediaEntry> {
        val byKey = LinkedHashMap<String, MediaEntry>()
        for (e in entries) {
            val k = keyOf(e)
            val existing = byKey[k]
            if (existing == null) {
                byKey[k] = e
            } else if (existing.durationMs <= 0 && e.durationMs > 0) {
                byKey[k] = existing.copy(durationMs = e.durationMs)
            }
        }
        return byKey.values.toList()
    }

    /** Petakan folder terpilih ke (nama volume MediaStore, path
     *  relatif di volume itu) (issue #2436, murni): folder di bawah
     *  root primer -> ("external_primary", rel); folder volume
     *  sekunder /storage/<volume>/... -> (<volume>, rel). Rel kosong
     *  = akar volume itu. Null bila bentuk folder tak dikenal --
     *  pemanggil pre-filter wajib tak membatasi kueri, bukan
     *  menebak rel dari potongan string root primer (dulu folder
     *  SSD menghasilkan rel "storage/<uuid>/Movies" yang tak
     *  pernah cocok dengan RELATIVE_PATH baris SSD "Movies/").
     *  Batas segmen ditegakkan: sibling berawalan sama
     *  (/storage/emulated/0evil) bukan di bawah root. */
    /** Folder alias primer (/sdcard, /storage/self/primary,
     *  /mnt/sdcard, /storage/emulated/legacy) ke bentuk kanonik
     *  /storage/emulated/0 (issue #2542, murni). */
    internal fun canonicalPrimaryFolder(folder: String): String {
        // Segmen ".." sesudah symlink wajib diselesaikan OS, bukan
        // leksikal (issue #2893): link/../Movies dengan link ->
        // Private/Sub adalah Private/Movies (yang di-walk blok
        // filesystem), sedangkan penyelesaian string menunjuk
        // Movies senama yang tak dipilih. canonicalPath mengikuti
        // symlink; awalan internal/alias mount hasil resolusi
        // dipetakan balik ke bentuk /storage agar cocok dengan
        // RELATIVE_PATH/DATA MediaStore -- termasuk alias
        // sekunder /mnt/media_rw/<uuid> (issue #2953), yang
        // dulu membuat folderVolumeRelative menolak folder
        // volume sekunder ber-.. yang sah. Tanpa ".." tak ada
        // I/O; bentuk alias yang ditulis langsung pun dipetakan
        // di bawah. partialDirMountKey adalah pemetaan yang
        // sama dengan verifikasi induk klaim partial (#2937).
        val trimmed = folder.trim()
        val resolved = if (trimmed.split('/').any { it == ".." }) {
            runCatching { File(trimmed).canonicalPath }.getOrNull()
                ?: trimmed
        } else {
            trimmed
        }
        val clean = VolumePaths.canonicalGrantPath(
            partialDirMountKey(resolved)
        )
        val legacy = "/storage/emulated/legacy"
        return when {
            clean == legacy -> "/storage/emulated/0"
            clean.startsWith("$legacy/") ->
                "/storage/emulated/0" + clean.substring(legacy.length)
            else -> clean
        }
    }

    internal fun folderVolumeRelative(
        folder: String,
        galleryRoot: String
    ): Pair<String, String>? {
        val clean = canonicalPrimaryFolder(folder).trimEnd('/')
        val root = galleryRoot.trim().trimEnd('/')
        if (clean.isEmpty()) return null
        if (clean == root) return "external_primary" to ""
        if (clean.startsWith("$root/")) {
            return "external_primary" to clean.substring(root.length + 1)
        }
        if (!VolumePaths.isSecondaryVolumePath(clean)) return null
        val segments = clean.trim('/').split('/').filter { it.isNotEmpty() }
        if (segments.size < 2 || segments[0] != "storage") return null
        return segments[1] to segments.drop(2).joinToString("/")
    }

    /** Plafon argumen selection SQL galeri (issue #3001):
     *  di bawah batas bind variable SQLite lama 999 dengan
     *  margin untuk argumen lain di kueri yang sama. */
    internal const val MAX_SELECTION_ARGS = 900

    /** Bangun pre-filter SQL (selection + args) kueri MediaStore dari
     *  folder terpilih. Mengembalikan null bila pre-filter TIDAK boleh
     *  membatasi kueri: daftar kosong, folder berbentuk tak dikenal,
     *  atau seluruh root primer dipilih (issue #945 -- sebelumnya
     *  folder root dilewati `continue` tetapi klausa subfolder lain
     *  tetap membatasi, sehingga baris MediaStore di luar subfolder
     *  tak pernah termuat dan durasinya hilang di galeri native).
     *  Tiap klausa mengikat VOLUME_NAME + RELATIVE_PATH (issue
     *  #2436): RELATIVE_PATH relatif terhadap volume asalnya, jadi
     *  folder SSD hanya cocok dengan baris volume SSD itu, dan
     *  folder primer tak menarik baris SSD senama. Murni agar bisa
     *  di-unit-test seperti filter final. */
    internal fun bangunSelectionFolder(
        selectedFolders: List<String>,
        galleryRoot: String,
        relCol: String,
        volCol: String = "volume_name"
    ): Pair<String, Array<String>>? {
        val clauses = mutableListOf<String>()
        val args = mutableListOf<String>()
        // Plafon konsumen (issue #2934): klausa SQL per folder
        // tak boleh tumbuh tanpa batas dari daftar warisan;
        // sejajar plafon allowedFoldersFor agar prefilter dan
        // saringan final menilai himpunan folder yang sama.
        for (folder in StoragePrefs.folderConsumerEntries(selectedFolders)) {
            val (volume, rel) = folderVolumeRelative(folder, galleryRoot)
                ?: return null
            if (rel.isEmpty()) {
                // Seluruh root primer: tanpa batasan (perilaku lama).
                if (volume == "external_primary") return null
                clauses += "($volCol = ?)"
                args += volume
                continue
            }
            if (volume == "external_primary") {
                // Volume primer case-sensitive (issue #2898): LIKE
                // SQLite tak peka kapital ASCII sehingga sibling
                // movies/ ikut tertarik dan menggerus anggaran
                // pindai sebelum ditolak saringan final. Awalan
                // eksak substr membandingkan persis kapitalnya;
                // nama ber-%/_ tak butuh escape di bentuk ini.
                clauses += "(($volCol = ?) AND " +
                    "(substr($relCol, 1, ?) = ? OR $relCol = ?))"
                args += volume
                // substr() SQLite menghitung karakter (code point),
                // bukan unit UTF-16 Kotlin (issue #2933): folder
                // ber-emoji kelebihan panjang dan tak pernah cocok.
                args += (rel.codePointCount(0, rel.length) + 1).toString()
                args += "$rel/"
                args += "$rel/"
            } else {
                // Volume sekunder FAT tak membedakan kapital:
                // LIKE longgar memang semantiknya. Nama folder
                // asli bisa mengandung "%"/"_" (mis. "100%"):
                // escape agar LIKE tidak melebar ke folder lain.
                clauses += "(($volCol = ?) AND " +
                    "($relCol LIKE ? ESCAPE '\\' OR $relCol = ?))"
                args += volume
                args += escapeLike(rel) + "/%"
                args += "$rel/"
            }
        }
        if (clauses.isEmpty()) return null
        // Plafon bind variable SQLite (issue #3001): tiap
        // folder primer non-root memakai 4 argumen, jadi
        // plafon konsumen 256 folder = 1024 argumen melewati
        // SQLITE_MAX_VARIABLE_NUMBER 999 di SQLite sebelum
        // 3.32 (Android API 29-30) dan kueri MediaStore gagal
        // utuh. Di atas plafon aman ini prefilter dilepas
        // (null = tanpa batasan SQL) dan saringan final
        // pathMatchesFolder yang menilai, sama seperti jalur
        // API <29 -- lebih lambat, tetapi baris tak hilang.
        if (args.size > MAX_SELECTION_ARGS) return null
        return clauses.joinToString(" OR ") to args.toTypedArray()
    }

    private val IMAGE_EXTS = setOf("jpg", "jpeg", "png", "gif", "webp", "bmp")
    private val VIDEO_EXTS = setOf("mp4", "mkv", "webm", "avi", "mov", "3gp", "m4v", "mpg", "mpeg", "ts", "m2ts")

    // Cek akhiran tanpa alokasi substring+lowercase per file saat scan ribuan file.
    private fun hasExt(name: String, ext: String): Boolean {
        if (name.length <= ext.length + 1) return false
        if (name[name.length - ext.length - 1] != '.') return false
        return name.endsWith(ext, ignoreCase = true)
    }

    private fun hasAnyExt(name: String, exts: Set<String>): Boolean {
        for (e in exts) if (hasExt(name, e)) return true
        return false
    }

    private fun isGalleryVideo(name: String): Boolean = hasAnyExt(name, VIDEO_EXTS)

    fun mediaKind(name: String): String? {
        return when {
            hasAnyExt(name, IMAGE_EXTS) -> "image"
            hasAnyExt(name, VIDEO_EXTS) -> "video"
            else -> null
        }
    }

    // Memo token: scan ulang tiap 30 dtk meng-encode path yang sama berulang-ulang.
    private val tokenCache: MutableMap<String, String> =
        java.util.Collections.synchronizedMap(object : LinkedHashMap<String, String>(4096, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>): Boolean = size > 4000
        })

    /** Secret yang menyegel isi tokenCache (#1645): ganti PIN/logout
     *  me-rotate secret sesi, jadi token lama yang tersimpan di memo
     *  wajib dibuang — kalau tidak galeri menyajikan token mati sampai
     *  proses restart / eviksi LRU. */
    private var tokenCacheSecret: String? = null

    private fun cachedToken(raw: String, secret: String): String {
        synchronized(tokenCache) {
            if (tokenCacheSecret != secret) {
                tokenCache.clear()
                tokenCacheSecret = secret
            }
            tokenCache[raw]?.let { return it }
            val v = sealMediaToken(secret, raw)
            tokenCache[raw] = v
            return v
        }
    }

    fun tokenForPath(path: String, secret: String): String = cachedToken("f:$path", secret)

    fun tokenForUri(uri: String, secret: String): String = cachedToken("u:$uri", secret)

    /** Awalan token media tersegel (#1645): token lama Base64 polos
     *  (tanpa awalan) DITOLAK — itulah yang mematikan token yang sudah
     *  beredar saat PIN diganti / secret di-rotate. */
    private const val MEDIA_TOKEN_PREFIX = "v1."

    /** Segel satu token media (#1645): AES-256-GCM atas kunci turunan
     *  secret sesi (ServerSecurity.aesGcmSeal) — isi (path absolut /
     *  URI) tak lagi terbaca dari token, dan token tak bisa ditempa
     *  tanpa secret. IV acak per token; memo di cachedToken menjaga
     *  satu target satu token selama secret sama. */
    internal fun sealMediaToken(secret: String, raw: String): String =
        MEDIA_TOKEN_PREFIX + Base64.encodeToString(
            ServerSecurity.aesGcmSeal(secret, raw),
            Base64.NO_WRAP or Base64.URL_SAFE or Base64.NO_PADDING
        )

    /** Token query terpanjang yang masih di-decode (issue
     *  #2780): plafon lama 4096 menolak token yang dibuat
     *  sendiri untuk path/URI sah panjang (path 8192 char
     *  BMP = 24576 byte UTF-8; segel IV+tag 28 byte; Base64
     *  tanpa padding + awalan v1. = 32811 char), sehingga
     *  entri tampil di galeri tetapi tak pernah bisa
     *  disajikan. Plafon kini di atas turunan terburuk itu;
     *  token raksasa di luar itu tetap ditolak sebelum
     *  decode agar tak menjadi byte[] raksasa di RAM. */
    const val MAX_TOKEN_LENGTH = 36_864

    /** Panjang token tersegel untuk payload mentah sejumlah
     *  byte (issue #2780, murni): awalan v1. + Base64 tanpa
     *  padding atas IV 12 + ciphertext + tag GCM 16. */
    internal fun sealedTokenLength(rawByteCount: Int): Int {
        val blob = 12 + rawByteCount + 16
        return 3 + (blob * 8 + 5) / 6
    }

    /** Buka token media (#1645): hanya token tersegel "v1." yang
     *  diterima, dibuka dengan secret sesi SAAT INI — token lama
     *  (Base64 polos), token hasil secret lama, dan token yang
     *  dirusak semuanya null (fail-closed). */
    fun decodeToken(token: String, secret: String): String? {
        if (token.length > MAX_TOKEN_LENGTH) return null
        if (!token.startsWith(MEDIA_TOKEN_PREFIX)) return null
        val blob = runCatching {
            Base64.decode(
                token.removePrefix(MEDIA_TOKEN_PREFIX),
                Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING
            )
        }.getOrNull() ?: return null
        return ServerSecurity.aesGcmUnseal(secret, blob)
    }

    /** Scan dengan cache 30 detik + auto-invalidasi saat MediaStore berubah.
     *  [maxEntries] membatasi berapa entry di-hold di memori; galeri mulai dari
     *  halaman kecil lalu menaikkan limit saat pengguna scroll (load-more). */
    fun scan(
        context: Context,
        partialProgress: Map<String, Int> = emptyMap(),
        maxEntries: Int = GALLERY_MAX_ENTRIES,
        selectedFolders: List<String> = emptyList()
    ): MediaScanResult {
        val base = scanCached(context, maxEntries, selectedFolders)
        if (partialProgress.isEmpty()) return base
        val items = base.items.map { entry ->
            if (entry.isPartial) {
                val p = partialProgress[entry.name]
                if (p != null) entry.copy(progressPercent = p) else entry
            } else {
                entry
            }
        }
        // Teruskan flag fallback: scanCached memilih TTL dari flag ini dan
        // konsumen masa depan tak boleh mengira hasil fallback itu MediaStore.
        return MediaScanResult(items, base.total, base.usedFallback, base.hadError)
    }

    /** Isi cache scan galeri di background (dipanggil server saat start) supaya
     *  request galeri pertama tidak menunggu scan penuh — terutama saat fallback
     *  filesystem berjalan (~2-3 dtk di TV box dengan MediaStore kosong). */
    fun prewarm(context: Context) {
        runCatching {
            scan(
                context,
                maxEntries = GALLERY_MAX_ENTRIES,
                selectedFolders = StoragePrefs.getGalleryFolders(context)
            )
        }
    }

    /** Beri tahu MediaStore ada file baru/berubah + invalidasi cache scan,
     *  supaya galeri langsung mendeteksi file yang baru ditulis aplikasi
     *  (download selesai, upload, pindah/rename dari file manager). */
    fun notifyMediaChanged(context: Context, vararg paths: String) {
        scanLock.withLock { scanCache = null; scanCacheGeneration++ }
        val valid = paths.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        if (valid.isEmpty()) return
        runCatching {
            MediaScannerConnection.scanFile(
                context.applicationContext, valid.toTypedArray(), null, null
            )
        }
    }

    /** Kosongkan cache scan saja (issue #548): untuk terbitan
     *  MediaStore yang tidak punya path filesystem untuk dipindai
     *  MediaScannerConnection. Tanpa kait ini, invalidasi galeri
     *  sesudah unduhan selesai lewat jalur MediaStore hanya
     *  bergantung pada ContentObserver yang ter-debounce 10 detik,
     *  jadi berkas baru bisa tak terlihat sampai TTL cache berakhir. */
    fun invalidateScanCache() {
        scanLock.withLock { scanCache = null; scanCacheGeneration++ }
    }

    /** Kondisi cache scan terpakai: masih dalam TTL dan (hasil lama memuat
     *  cukup entry untuk limit ini ATAU scan lama tuntas). Dipisah jadi fungsi
     *  murni supaya bisa di-unit-test. */
    fun scanCacheUsable(ageMs: Long, ttlMs: Long, itemsSize: Int, total: Int, limit: Int): Boolean =
        ageMs < ttlMs && (itemsSize >= limit || itemsSize == total)

    /** TTL cache untuk satu hasil scan (issue #1400, #1648), fungsi murni
     *  agar bisa di-unit-test: sejak #1648 SEMUA hasil memakai TTL biasa
     *  30 detik — TTL panjang khusus fallback (dulu 10 menit) dihapus
     *  karena sumber fallback (walk filesystem, folder SAF/teks) tidak
     *  diawasi ContentObserver, jadi TTL 10 menit menyembunyikan
     *  perubahan dari aplikasi lain selama itu. Parameter dipertahankan
     *  agar pemanggil dan tes tak berubah bila suatu hari ada sumber
     *  fallback yang terawasi. */
    internal fun scanTtlMs(usedFallback: Boolean, hadError: Boolean): Long = SCAN_TTL_MS

    /** Sisa waktu tunggu scan (issue #2897); <= 0 berarti
     *  deadline lewat dan penunggu wajib berhenti menunggu.
     *  Murni. */
    internal fun scanWaitRemainingMs(deadlineMs: Long, nowMs: Long): Long =
        deadlineMs - nowMs

    /** Sisa tunggu penunggu terhadap deadline bersama yang
     *  dijangkar ke AWAL scan pemilik (issue #2935, murni):
     *  penunggu yang datang sesudah jendela pemilik lewat
     *  langsung menyajikan cache basi/kosong, bukan menunggu
     *  60 detik penuh lagi selama provider yang sama macet. */
    internal fun scanWaitRemainingForOwnerMs(
        ownerStartedMs: Long,
        nowMs: Long
    ): Long = scanWaitRemainingMs(
        ownerStartedMs + SCAN_WAIT_TIMEOUT_MS, nowMs
    )

    /** MediaStore bisa menyimpan baris lama setelah file dihapus/dipindah
     *  langsung oleh filesystem. Galeri hanya percaya URI bila file fisiknya
     *  tetap ada atau item memang hanya memiliki content URI. */
    fun isMediaEntryReadable(
        filePath: String?,
        contentUri: String?,
        fileExists: (String) -> Boolean = { path -> File(path).isFile }
    ): Boolean = when {
        // DATA null (umum di Android 11+) bukan bukti file ada: wajib skema
        // content:// yang valid; keberadaan penuh divalidasi malas saat
        // serve/thumbnail (openInputStream gagal -> notFound), bukan saat scan.
        filePath.isNullOrBlank() -> contentUri?.startsWith("content://") == true
        else -> fileExists(filePath)
    }

    /** Root storage eksternal utama (sama dengan yang dipakai SettingsActivity
     *  saat normalisasi folder galeri). RELATIVE_PATH MediaStore dihitung
     *  relatif terhadap root ini. */
    fun externalRootPath(): String =
        if (Build.VERSION.SDK_INT >= 29) "/storage/emulated/0"
        else runCatching { Environment.getExternalStorageDirectory().absolutePath }
            .getOrDefault("/storage/emulated/0")

    /** Alias root penyimpanan primer Android 6: kolom DATA MediaStore kadang
     *  memakai symlink lama (/sdcard, /mnt/sdcard, /storage/emulated/legacy)
     *  padahal folder galeri disimpan dengan externalRoot (/storage/emulated/0).
     *  Suppress SdCardPath: daftar ini hanya dipakai untuk PENCARIAN prefix
     *  pada string path, bukan untuk I/O langsung ke /sdcard. */
    @SuppressLint("SdCardPath")
    private val PRIMARY_STORAGE_ALIASES = arrayOf(
        "/storage/emulated/0", "/storage/emulated/legacy", "/sdcard", "/mnt/sdcard"
    )

    /** Folder izin dengan bentuk turunan yang dihitung SEKALI per scan:
     *  loop per-entry (ribuan baris MediaStore) sebelumnya mengalokasi
     *  `lowercase()` untuk tiap folder di tiap baris — boros GC di HP kentang.
     *  Perbandingan case-insensitive (volume sekunder saja, issue
     *  #2833) memakai regionMatches agar tanpa alokasi. */
    internal class AllowedFolder(val raw: String, root: String) {
        val cleanRoot: String = root.trim().trimEnd('/')
        val prefix: String = "$raw/"
        // Folder alias primer dinilai dari bentuk kanoniknya
        // (issue #2542): /sdcard/Movies adalah folder primer yang
        // sama dengan /storage/emulated/0/Movies.
        val canonRaw: String =
            canonicalPrimaryFolder(raw).trimEnd('/')
        // Batas segmen (issue #2436): sibling berawalan sama
        // (/storage/emulated/0evil) bukan di bawah root.
        val relExact: String? = when {
            canonRaw == cleanRoot -> ""
            canonRaw.startsWith("$cleanRoot/") ->
                canonRaw.substring(cleanRoot.length + 1)
            else -> null
        }
        val relLc: String? = relExact?.lowercase(java.util.Locale.ROOT)
        val isWholeRoot: Boolean = canonRaw == cleanRoot
        // Volume + rel folder ini (issue #2436): saringan final
        // baris DATA-null menilai RELATIVE_PATH terhadap volume
        // folder terpilih, bukan selalu root primer.
        private val volumeRelative: Pair<String, String>? =
            folderVolumeRelative(canonRaw, cleanRoot)
        val volumeName: String? = volumeRelative?.first
        val volumeRelExact: String? = volumeRelative?.second
        val volumeRelLc: String? = volumeRelative?.second
            ?.lowercase(java.util.Locale.ROOT)
        // Volume primer (ext4/f2fs) case-SENSITIVE (issue #2833):
        // folder Movies dan movies adalah folder berbeda, jadi
        // pencocokan longgar mengekspos sibling yang tak dipilih.
        // Hanya volume sekunder (FAT/exFAT, memang tak membedakan
        // kapital) yang tetap longgar; folder tak dikenal dinilai
        // sensitif (fail-closed untuk batas privasi pilihan folder).
        val caseSensitive: Boolean = volumeName == null ||
            volumeName == "external_primary"
        val isWholeVolumeRoot: Boolean = volumeRelative?.second?.isEmpty() == true
    }

    // Penjaga batas walk (issue #1866): symlink di dalam root bisa
    // menunjuk ke luar root — kanonikal yang keluar dari root
    // ditolak, baik direktori (onEnter) maupun berkas (filter).
    // Batas segmen wajib: "/storage/emulated/0-evil" bukan di dalam
    // "/storage/emulated/0". Murni, bisa diuji.
    internal fun isInsideRoot(canonical: String, rootCanon: String): Boolean =
        rootCanon == "/" || canonical == rootCanon ||
            canonical.startsWith("$rootCanon/")

    // Penjaga pindai datar (issue #1950): blok pindai 1 (folder teks)
    // dan 5 (Download publik) memakai listFiles datar tanpa penjaga
    // isInsideRoot seperti walk blok 4b/6 — symlink video di dalam
    // folder pindai yang menunjuk ke luar folder ikut terindeks lalu
    // tersaji di galeri. Kanonikkan berkas lalu minta kanoniknya tetap
    // di dalam root kanonikal folder pindai; gagal kanonikkan = tolak
    // (fail-closed, pola yang sama dengan filter walk #1866).
    // "Gagal kanonikkan = tolak" saja TIDAK cukup: File.canonicalPath
    // di JVM menyelesaikan symlink menggantung secara tekstual tanpa
    // memeriksa keberadaan target, jadi kanonik tautan putus
    // (/root/tak-ada.mp4) tetap di dalam root dan lolos. Karena itu
    // berkas yang tak merujuk ke sesuatu yang ada ditolak dulu —
    // exists() mengikuti symlink, jadi false untuk tautan menggantung
    // dan true untuk berkas biasa maupun symlink ke target yang ada.
    // Murni, bisa diuji.
    internal fun staysInScanRoot(file: File, rootCanon: String): Boolean {
        if (!file.exists()) return false
        return runCatching { file.canonicalPath }.getOrNull()
            ?.let { isInsideRoot(it, rootCanon) } == true
    }

    // True bila [dir] — atau leluhur mana pun sampai [rootCanon]
    // (inklusif) — memuat berkas `.nomedia` (issue #2237, semantik
    // Android: `.nomedia` di suatu folder menyembunyikan folder itu
    // dan seluruh subfoldernya, jadi pengecekan naik sampai root
    // pindai; `.nomedia` di ATAS root pindai tak dihitung — root lain
    // bukan urusan pindai ini). Dipakai onEnter walk blok 4b/6
    // (pangkas subtree) dan penjaga listFiles datar blok 1/5.
    // Hanya berkas bernama `.nomedia` yang dihitung (isFile) — direktori
    // bernama sama tak menyembunyikan apa pun. Murni, bisa diuji.
    internal fun hasNomediaAncestor(dir: File, rootCanon: String): Boolean {
        var cur: File? = runCatching { dir.canonicalFile }.getOrNull() ?: dir.absoluteFile
        while (cur != null) {
            if (File(cur, ".nomedia").isFile) return true
            if (cur.path == rootCanon) return false
            val parent = cur.parentFile ?: return false
            if (parent.path != rootCanon && !isInsideRoot(parent.path, rootCanon)) return false
            cur = parent
        }
        return false
    }

    // Root pindai untuk cek `.nomedia` satu baris MediaStore (issue
    // #2251): `hasNomediaAncestor` butuh root tempat pendakian
    // berhenti. Jalur primer (termasuk alias /sdcard, /mnt/sdcard,
    // /storage/emulated/legacy) kanoniknya jatuh di bawah root galeri,
    // jadi rootnya = root galeri; jalur volume lain
    // (/storage/<id-volume>/..., /mnt/media_rw/<id>/...) rootnya =
    // dua segmen pertama path itu. Murni, bisa diuji.
    internal fun scanRootCanonFor(
        filePath: String,
        galleryRoot: String,
        galleryRootCanon: String
    ): String {
        if (filePath.equals(galleryRoot, ignoreCase = true)) return galleryRootCanon
        for (alias in PRIMARY_STORAGE_ALIASES) {
            if (filePath.length > alias.length &&
                filePath.regionMatches(0, alias, 0, alias.length, ignoreCase = true) &&
                filePath[alias.length] == '/'
            ) return galleryRootCanon
        }
        val parts = filePath.trim('/').split('/')
        if (parts.size >= 2) return "/" + parts[0] + "/" + parts[1]
        return galleryRootCanon
    }

    // Vonis `.nomedia` untuk satu baris MediaStore (issue #2251):
    // blok 4 — sumber utama galeri — dulu satu-satunya blok pindai
    // yang tak memeriksa `.nomedia` (#2237), sehingga baris basi di
    // bawah folder ber-.nomedia tetap tampil sampai MediaStore
    // me-rescan (umum di Android 6 saat berkas dicolok via USB/PC).
    // Kasus DATA absolut: folder induk berkas, root pindai = root
    // volume path itu (primer atau volume lain). Kasus DATA null
    // (Android 11+): folder = akar volume baris itu +
    // RELATIVE_PATH (primer maupun sekunder, issue #2542).
    // Murni kecuali stat filesystem lewat `hasNomediaAncestor`.
    internal fun isMediaStoreRowNomediaHidden(
        filePath: String?,
        relativePath: String?,
        volumeName: String?,
        galleryRoot: String,
        galleryRootCanon: String
    ): Boolean {
        if (!filePath.isNullOrBlank()) {
            val dir = File(filePath).parentFile ?: File(filePath)
            return hasNomediaAncestor(
                dir, scanRootCanonFor(filePath, galleryRoot, galleryRootCanon)
            )
        }
        val rel = relativePath?.trim('/')?.trimEnd('/').orEmpty()
        // Issue #2542: baris volume sekunder DATA-null terpetakan
        // langsung ke /storage/<volume>/<rel> (volume FAT), jadi
        // .nomedia di sana wajib dihormati seperti primer. Nama
        // volume tak sah (memuat pemisah/traversal) tak divonis.
        val vol = volumeName?.trim().orEmpty()
        if (vol.isEmpty() || vol == "external" ||
            vol == "external_primary"
        ) {
            return hasNomediaAncestor(File(galleryRoot, rel), galleryRootCanon)
        }
        if (vol.contains('/') || vol == "." || vol == "..") return false
        val volumeRoot = "/storage/$vol"
        return hasNomediaAncestor(File(volumeRoot, rel), volumeRoot)
    }

    // internal (bukan private) agar uji galeri menyusun jalur produksi
    // yang sama persis, bukan wrapper khusus uji (issue #684).
    /** Segmen ".." persis di path baris MediaStore (issue
     *  #2896); nama yang hanya memuat titik tak ikut tertolak.
     *  Murni. */
    internal fun hasDotDotSegment(path: String): Boolean =
        path.split('/').any { it == ".." }

    internal fun allowedFoldersFor(selectedFolders: List<String>, externalRoot: String): List<AllowedFolder> =
        // Plafon konsumen (issue #2934): konstruksi AllowedFolder
        // (termasuk canonicalPath entri ber-..) dan walk per
        // folder berhenti di entri pertama berplafon; daftar
        // tersimpan dan inventaris hibah SAF tetap utuh.
        StoragePrefs.folderConsumerEntries(selectedFolders)
            .map { it.trim().trimEnd('/') }.filter { it.isNotEmpty() }
            .map { AllowedFolder(it, externalRoot) }

    internal fun inSelectedFoldersPrecomputed(
        dataPath: String?,
        relativePath: String?,
        allowed: List<AllowedFolder>,
        volumeName: String? = null
    ): Boolean {
        val fp = dataPath?.trim()?.trimEnd('/').orEmpty()
        if (fp.isNotEmpty()) {
            // Baris ber-segmen ".." ditolak fail-closed (issue
            // #2896): prefix mentah Movies/ meloloskan
            // Movies/../Secret/x.mp4 padahal berkas sebenarnya di
            // folder tak terpilih; MediaStore normal tak pernah
            // menyimpan bentuk itu.
            if (hasDotDotSegment(fp)) return false
            return allowed.any { pathMatchesFolder(fp, it) }
        }
        // Baris DATA-null dinilai terhadap volume folder terpilih
        // (issue #2436, memperluas #538): RELATIVE_PATH relatif
        // terhadap volume ASAL baris, jadi ia hanya cocok dengan
        // folder terpilih di volume yang sama -- folder SSD kini
        // bisa meloloskan baris SSD-nya, dan baris SSD tetap tak
        // lolos lewat folder primer senama.
        val rowVolume = volumeName ?: "external_primary"
        val rel = relativePath?.trim('/')?.trimEnd('/').orEmpty()
        // RELATIVE_PATH ber-".." sama ditolaknya (issue #2896).
        if (hasDotDotSegment(rel)) return false
        if (rel.isEmpty()) {
            // Video tepat di akar volume (issue #2297): DATA null +
            // RELATIVE_PATH kosong adalah bentuk sah baris akar;
            // ia hanya cocok bila seluruh akar volume itu dipilih.
            // relativePath null (tak ada info sama sekali) tetap
            // ditolak.
            return relativePath != null && allowed.any {
                it.isWholeVolumeRoot && it.volumeName == rowVolume
            }
        }
        return allowed.any { folder ->
            if (folder.volumeName != rowVolume) return@any false
            if (folder.isWholeVolumeRoot) return@any true
            if (folder.caseSensitive) {
                val relFolder = folder.volumeRelExact ?: return@any false
                relFolder.isEmpty() || rel == relFolder ||
                    rel.startsWith("$relFolder/")
            } else {
                val relFolderLc = folder.volumeRelLc ?: return@any false
                relFolderLc.isEmpty() || rel.equals(relFolderLc, ignoreCase = true) ||
                    rel.regionMatches(0, relFolderLc, 0, relFolderLc.length, ignoreCase = true) &&
                    rel.length > relFolderLc.length && rel[relFolderLc.length] == '/'
            }
        }
        return false
    }

    /** Vonis serve untuk satu video galeri (#1644, keputusan pemilik:
     *  TEGAKKAN), murni: tanpa folder terpilih semua video lolos (A1 —
     *  galeri memindai semua video); bila ada, video wajib berada di
     *  dalam folder terpilih. Memakai fungsi yang SAMA dengan saringan
     *  scan (inSelectedFoldersPrecomputed) atas kolom MediaStore yang
     *  sama (DATA + RELATIVE_PATH + VOLUME_NAME), supaya daftar dan
     *  serve tak pernah berselisih. Dipakai isMediaUriAllowedFresh —
     *  satu gerbang untuk serveMedia, serveThumb, dan mediaZip. */
    internal fun isGalleryVideoAllowed(
        selectedFolders: List<String>,
        dataPath: String?,
        relativePath: String?,
        volumeName: String?,
        externalRoot: String
    ): Boolean {
        if (selectedFolders.isEmpty()) return true
        return inSelectedFoldersPrecomputed(
            dataPath, relativePath, allowedFoldersFor(selectedFolders, externalRoot), volumeName
        )
    }

    /** Cocokkan path absolut file dengan folder galeri. Tiga strategi:
     *  1) awalan langsung (kasus standar);
     *  2) case-insensitive HANYA volume sekunder FAT/SD — volume
     *     primer case-sensitive, sibling beda kapital adalah folder
     *     lain yang tak dipilih pemilik (issue #2833);
     *  3) bila path memakai alias root primer (/sdcard, /mnt/sdcard, ...),
     *     bandingkan bagian relatifnya terhadap folder — menutup DATA Android
     *     5-6 yang memakai symlink lama.
     *  Whole-root (seluruh root dipilih) hanya menerima path di volume yang
     *  sama (issue #2070): awalan root itu sendiri atau alias root primer
     *  bila rootnya memang primer — path volume lain ditolak, konsisten
     *  dengan cabang relativePath yang menolak volume non-primer. */
    private fun pathMatchesFolder(fp: String, folder: AllowedFolder): Boolean {
        if (fp == folder.raw || fp.startsWith(folder.prefix)) return true
        // Bentuk kanonik hasil resolusi OS (issue #2893): DATA baris
        // target sebenarnya (Private/Movies/...) wajib cocok walau
        // ejaan folder terpilih memuat symlink + "..".
        if (folder.canonRaw.isNotEmpty() &&
            (fp == folder.canonRaw ||
                fp.startsWith(folder.canonRaw + "/"))
        ) return true
        // Awalan case-insensitive tanpa alokasi lowercase (panas: per baris scan),
        // hanya untuk volume sekunder FAT (issue #2833).
        if (!folder.caseSensitive && fp.length >= folder.raw.length &&
            fp.regionMatches(0, folder.raw, 0, folder.raw.length, ignoreCase = true) &&
            (fp.length == folder.raw.length || fp[folder.raw.length] == '/')
        ) return true
        val relLc = folder.relLc ?: return false
        val relExact = folder.relExact ?: return false
        if (folder.isWholeRoot) {
            // Seluruh root dipilih (issue #2070): awalan root sudah
            // diperiksa di atas (tepat + case-insensitive), jadi yang
            // tersisa hanyalah alias root primer. Alias hanya sah bila
            // root folder memang root primer; path volume lain
            // (/storage/<id-volume>/...) ditolak di sini.
            if (!folder.cleanRoot.equals(PRIMARY_STORAGE_ALIASES[0], ignoreCase = true)) return false
            for (alias in PRIMARY_STORAGE_ALIASES) {
                if (fp.length > alias.length &&
                    fp.regionMatches(0, alias, 0, alias.length, ignoreCase = true) &&
                    fp[alias.length] == '/'
                ) return true
            }
            return false
        }
        for (alias in PRIMARY_STORAGE_ALIASES) {
            // Prefix alias wajib case-insensitive seperti kode lama (DATA Android 6
            // kadang "/SDCARD/..."): regionMatches tanpa alokasi "$alias/" per entry.
            if (fp.length > alias.length &&
                fp.regionMatches(0, alias, 0, alias.length, ignoreCase = true) &&
                fp[alias.length] == '/'
            ) {
                val rel = fp.substring(alias.length + 1)
                // Awalan alias sistem boleh beda kapital, tetapi bagian
                // folder primer sesudahnya wajib eksak (issue #2833).
                if (folder.caseSensitive) {
                    return rel == relExact || rel.startsWith("$relExact/")
                }
                if (rel.length < relLc.length) return false
                return rel.regionMatches(0, relLc, 0, relLc.length, ignoreCase = true) &&
                    (rel.length == relLc.length || rel[relLc.length] == '/')
            }
        }
        return false
    }

    private fun scanCached(context: Context, maxEntries: Int, selectedFolders: List<String> = emptyList()): MediaScanResult {
        ensureObserver(context)
        val limit = maxEntries.coerceIn(1, GALLERY_MAX_ENTRIES)
        // Fase kunci singkat: sajikan cache ATAU ambil giliran scan.
        // Pemindai lain yang sedang berjalan ditunggu lewat Condition
        // (dedupe tetap berlaku sesama pemindai); invalidasi tak pernah
        // menunggu karena kuncinya hanya dipegang sesaat (issue #1051).
        var genAtStart = -1L
        var ownScan = false
        scanLock.withLock {
            while (true) {
                // Jam monotonik: TTL cache tidak goyah bila jam dinding berubah.
                val now = android.os.SystemClock.elapsedRealtime()
                // Cache hanya valid bila folder selection sama (kosong = semua)
                scanCache?.let { cached ->
                    if (scanCacheFolderKey == selectedFolders &&
                        scanCacheUsable(now - cached.ts, cached.ttlMs, cached.items.size, cached.total, limit)) {
                        // usedFallback ikut diteruskan dari cache — issue
                        // #405: sebelumnya cache-hit mengembalikannya false
                        // walau data yang sama datang dari fallback, membuat
                        // kontrak hasil tak konsisten antar panggilan.
                        return MediaScanResult(
                            cached.items.take(limit), cached.total,
                            cached.usedFallback, cached.hadError
                        )
                    }
                }
                if (!scanInProgress) {
                    scanInProgress = true
                    scanOwnerStartedElapsedMs = now
                    ownScan = true
                    genAtStart = scanCacheGeneration
                    break
                }
                // Tunggu berdeadline BERSAMA (issue #2897 +
                // #2935): jendela dijangkar ke awal scan pemilik,
                // bukan kedatangan tiap penunggu -- lewat batas,
                // sajikan cache basi/kosong ber-error seperti jalur
                // interupsi, dan pemanggil berikutnya selama scan
                // yang sama macet langsung menyerah tanpa menahan
                // thread-nya 60 detik lagi.
                val remainingMs = scanWaitRemainingForOwnerMs(
                    scanOwnerStartedElapsedMs, now
                )
                if (remainingMs <= 0L) {
                    val stale = scanCache
                    return if (stale != null && scanCacheFolderKey == selectedFolders) {
                        MediaScanResult(
                            stale.items.take(limit), stale.total,
                            stale.usedFallback, hadError = true
                        )
                    } else {
                        MediaScanResult(emptyList(), 0, hadError = true)
                    }
                }
                try {
                    scanDone.await(
                        remainingMs, java.util.concurrent.TimeUnit.MILLISECONDS
                    )
                } catch (_: InterruptedException) {
                    // Terinterupsi saat menunggu giliran (issue
                    // #2440): JANGAN menjalankan scan berat kedua
                    // bersamaan dengan pemilik giliran. Sajikan cache
                    // basi bila ada, selain itu hasil kosong ber-error
                    // -- pemilik scan segera menerbitkan hasil segar.
                    Thread.currentThread().interrupt()
                    val stale = scanCache
                    return if (stale != null && scanCacheFolderKey == selectedFolders) {
                        MediaScanResult(
                            stale.items.take(limit), stale.total,
                            stale.usedFallback, hadError = true
                        )
                    } else {
                        MediaScanResult(emptyList(), 0, hadError = true)
                    }
                }
            }
        }
        try {
            // Scan berjalan di LUAR kunci: invalidasi + penyelesaian
            // unduhan tak mengantre di belakangnya lagi.
            val result = scanUncached(context, selectedFolders)
            if (ownScan) {
                scanLock.withLock {
                    // Terbitkan hanya bila tak ada invalidasi selama
                    // scan berjalan (lihat scanCacheGeneration).
                    if (scanCacheGeneration == genAtStart) {
                        val now = android.os.SystemClock.elapsedRealtime()
                        scanCache = ScanCache(
                            now, result.items, result.total,
                            scanTtlMs(result.usedFallback, result.hadError),
                            result.usedFallback, result.hadError
                        )
                        scanCacheFolderKey = selectedFolders
                    }
                }
            }
            return MediaScanResult(
                result.items.take(limit), result.total,
                result.usedFallback, result.hadError
            )
        } finally {
            if (ownScan) {
                scanLock.withLock {
                    scanInProgress = false
                    scanOwnerStartedElapsedMs = 0L
                    scanDone.signalAll()
                }
            }
        }
    }

    /** Sisa jendela debounce observer (issue #2916, murni):
     *  0 = invalidasi sekarang, positif = jadwalkan invalidasi
     *  ekor sesudah sisa ini agar perubahan di dalam jendela
     *  tak dibuang tanpa invalidasi susulan. */
    internal fun observerDebounceDelayMs(
        nowElapsed: Long,
        lastInvalidate: Long,
        windowMs: Long = 10_000L
    ): Long {
        // Belum pernah invalidasi (sentinel negatif, issue
        // #2959): jam elapsedRealtime mulai dari boot, jadi
        // lastInvalidate awal 0 membuat perubahan pertama
        // dalam 10 detik pertama sesudah boot dinilai di
        // dalam jendela debounce dan ditunda.
        if (lastInvalidate < 0L) return 0L
        val elapsed = nowElapsed - lastInvalidate
        return if (elapsed > windowMs) 0L else windowMs - elapsed + 1
    }

    /** Invalidasi cache saat ada foto/video/file baru atau terhapus. */
    private fun ensureObserver(context: Context) {
        synchronized(this) {
            val appContext = context.applicationContext
            val safUri = runCatching {
                StoragePrefs.getFolderUri(appContext)
            }.getOrNull()
            if (!observerRegistered) {
                // Flag HANYA setelah sukses + pembersihan parsial
                // (#1777): gagal di tengah membatalkan registrasi
                // parsial lebih dulu, baru retry boleh mendaftar
                // bersih — tanpa keduanya observer ganda menumpuk.
                val handler = Handler(Looper.getMainLooper())
                val observer = object : ContentObserver(handler) {
                    // Sentinel belum-pernah (issue #2959), bukan
                    // 0 yang berarti "invalidasi saat boot".
                    private var lastInvalidate = -1L
                    private var pending: Runnable? = null
                    override fun onChange(selfChange: Boolean) {
                        val now = android.os.SystemClock.elapsedRealtime()
                        val delay = observerDebounceDelayMs(now, lastInvalidate)
                        if (delay == 0L) {
                            pending?.let { handler.removeCallbacks(it) }
                            pending = null
                            lastInvalidate = now
                            scanLock.withLock {
                                scanCache = null; scanCacheGeneration++
                            }
                        } else if (pending == null) {
                            // Invalidasi ekor (issue #2916):
                            // perubahan di dalam jendela debounce
                            // dulu dibuang, dan scan sesudah
                            // invalidasi pertama bisa menerbitkan
                            // cache basi sampai TTL habis.
                            val task = Runnable {
                                pending = null
                                lastInvalidate =
                                    android.os.SystemClock.elapsedRealtime()
                                scanLock.withLock {
                                    scanCache = null; scanCacheGeneration++
                                }
                            }
                            pending = task
                            handler.postDelayed(task, delay)
                        }
                    }
                }
                var ok = runCatching {
                    registerObserverUris(appContext, observer, safUri)
                }.isSuccess
                if (ok) {
                    mediaObserver = observer
                    observedSafUri = safUri
                } else if (safUri != null) {
                    // URI SAF rusak tak boleh mematikan observer
                    // MediaStore: pasang tanpa folder, percobaan
                    // folder berikutnya dibatasi throttle di
                    // jalur pergantian folder.
                    ok = runCatching {
                        registerObserverUris(appContext, observer, null)
                    }.isSuccess
                    if (ok) {
                        mediaObserver = observer
                        observedSafUri = null
                        safRegisterAttemptUri = safUri
                        safRegisterAttemptElapsed =
                            android.os.SystemClock.elapsedRealtime()
                    }
                }
                observerRegistered = ok
                return
            }
            // Folder kustom SAF berganti (issue #1648/#2916):
            // daftarkan ulang observer secara penuh — unregister
            // melepas SEMUA URI termasuk yang lama, lalu URI
            // MediaStore + folder baru dipasang lagi. Registrasi
            // aditif lama menumpuk URI basi seumur proses.
            val observer = mediaObserver ?: return
            if (safUri == observedSafUri) return
            val now = android.os.SystemClock.elapsedRealtime()
            if (safUri == safRegisterAttemptUri &&
                now - safRegisterAttemptElapsed < 60_000L
            ) return
            safRegisterAttemptUri = safUri
            safRegisterAttemptElapsed = now
            runCatching {
                appContext.contentResolver.unregisterContentObserver(observer)
            }
            val ok = runCatching {
                registerObserverUris(appContext, observer, safUri)
            }.isSuccess
            if (ok) {
                observedSafUri = safUri
            } else {
                // Pulihkan pengawasan MediaStore saja agar
                // kegagalan folder baru tak mematikan invalidasi
                // seluruhnya; percobaan folder dibatasi di atas.
                observerRegistered = runCatching {
                    registerObserverUris(appContext, observer, null)
                }.isSuccess
                if (observerRegistered) observedSafUri = null
            }
        }
    }

    /** Daftarkan [observer] ke URI MediaStore + tree SAF
     *  [safUri] bila ada; kegagalan parsial dibersihkan
     *  (issue #1777) lalu dilempar ke pemanggil. */
    private fun registerObserverUris(
        appContext: Context,
        observer: ContentObserver,
        safUri: Uri?
    ) {
        val resolver = appContext.contentResolver
        var registeredAny = false
        try {
            resolver.registerContentObserver(
                MediaStore.Video.Media.EXTERNAL_CONTENT_URI, true, observer
            )
            registeredAny = true
            if (Build.VERSION.SDK_INT >= 29) {
                resolver.registerContentObserver(
                    MediaStore.Downloads.EXTERNAL_CONTENT_URI, true, observer
                )
            }
            if (safUri != null) {
                resolver.registerContentObserver(safUri, true, observer)
            }
        } catch (e: Exception) {
            if (registeredAny) {
                runCatching { resolver.unregisterContentObserver(observer) }
            }
            throw e
        }
    }

    private fun scanUncached(context: Context, selectedFolders: List<String> = emptyList()): MediaScanResult {
        val list = mutableListOf<MediaEntry>()
        // Anggaran kunjungan traversal bersama (issue #2440).
        var visitedNodes = 0
        // Anggaran global baris ekstra pencarian .nomedia pohon
        // SAF (issue #2936), terpisah dari visitedNodes (#2704).
        var nomediaExtraNodes = 0
        // Secret sesi SEKALI per scan (#1645): semua token galeri
        // disegel dengan secret ini; ganti PIN/logout me-rotate-nya
        // sehingga token lama mati (memo ikut dibuang di cachedToken).
        val secret = StoragePrefs.serverSessionSecret(context)

        fun addFile(
            f: File,
            isPartial: Boolean = false,
            rootCanon: String? = null,
            bypassGlobalCap: Boolean = false
        ): Boolean {
            if (!galleryAddAllowed(list.size, bypassGlobalCap)) return false
            if (!f.isFile) return false
            // (issue #1950): bila root kanonikal folder pindai diberikan
            // (blok 1 dan 5), tolak berkas yang kanoniknya keluar dari
            // root — symlink video ke luar folder tak boleh terindeks.
            // Tanpa root (blok 3 internal, walk 4b/6 yang sudah memfilter
            // sendiri) perilaku lama dipertahankan.
            if (rootCanon != null && !staysInScanRoot(f, rootCanon)) return false
            val name = if (isPartial) f.name.removeSuffix(".part") else f.name
            if (!isGalleryVideo(name)) return false
            list.add(
                MediaEntry(
                    name = name,
                    size = f.length(),
                    modified = f.lastModified(),
                    isVideo = true,
                    token = tokenForPath(f.absolutePath, secret),
                    filePath = f.absolutePath,
                    isPartial = isPartial,
                    progressPercent = -1
                )
            )
            return true
        }

        fun addDoc(df: DocumentFile) {
            if (isGalleryScanFull(list.size)) return
            if (!df.isFile) return
            val name = df.name ?: return
            if (!isGalleryVideo(name)) return
            val uri = df.uri.toString()
            // Turunkan folder asal dari URI dokumen (#1646): tanpa ini
            // entri SAF berkunci uri: dan tak pernah menyatu dengan baris
            // MediaStore yang sama (duplikat di galeri); tanpa
            // relativePath, saringan folder aktif juga membuang entri SAF
            // ini di retainAll. Provider non-externalstorage tetap null
            // (perilaku lama dipertahankan).
            val safRel = safExternalRelative(uri)
            list.add(
                MediaEntry(
                    name = name,
                    size = runCatching { df.length() }.getOrDefault(0L),
                    modified = runCatching { df.lastModified() }.getOrDefault(0L),
                    isVideo = true,
                    token = tokenForUri(uri, secret),
                    contentUri = uri,
                    relativePath = safRel?.first,
                    volumeName = safRel?.second
                )
            )
        }

        // Iterasi anak datar beranggaran (issue #2539): API 26+
        // memakai DirectoryStream yang mengalir, API <26 memakai
        // Os.opendir/readdir yang sama-sama mengalir (issue #2579:
        // listFiles mematerialkan seluruh anak direktori datar
        // sebagai array sebelum anggaran sempat dihitung, persis di
        // STB Android 6 pemilik). Keduanya berhenti di anggaran
        // kunjungan bersama; action mengembalikan false untuk
        // berhenti (daftar penuh).
        fun forEachFlatChild(
            dir: File,
            videoOnly: Boolean,
            action: (File) -> Boolean
        ) {
            if (Build.VERSION.SDK_INT >= 26) {
                runCatching {
                    java.nio.file.Files.newDirectoryStream(dir.toPath()).use { stream ->
                        for (path in stream) {
                            if (scanVisitBudgetExhausted(++visitedNodes)) break
                            val child = path.toFile()
                            if (videoOnly && !isGalleryVideo(child.name)) continue
                            if (!action(child)) break
                        }
                    }
                }
            } else {
                // Os.opendir/readdir/closedir ada sejak API 21 tetapi
                // @hide di SDK publik, jadi dipanggil lewat refleksi:
                // anak dibaca satu per satu dan anggaran kunjungan
                // menghentikan enumerasi itu sendiri, bukan hanya
                // iterasi sesudah array penuh termaterialkan. Cabang
                // ini hanya API <26, sebelum pembatasan hidden API.
                var handle: Any? = null
                var osClass: Class<*>? = null
                var delivered = 0
                try {
                    osClass = Class.forName("android.system.Os")
                    handle = osClass.getMethod("opendir", String::class.java)
                        .invoke(null, dir.absolutePath)
                    val dirClass = Class.forName("android.system.DIR")
                    val readdir = osClass.getMethod("readdir", dirClass)
                    while (true) {
                        val entry = readdir.invoke(null, handle) ?: break
                        // Anggaran ditagih sebelum nama dinilai
                        // (issue #2703): entri yang dilewati
                        // karena tipe d_name menyimpang tak boleh
                        // melewati anggaran kunjungan.
                        if (scanVisitBudgetExhausted(++visitedNodes)) break
                        val name = entry.javaClass.getField("d_name")
                            .get(entry) as? String
                            // Tipe menyimpang = kegagalan refleksi
                            // ROM (issue #2703): jatuh ke fallback
                            // listFiles di catch, bukan continue
                            // senyap yang mengosongkan folder.
                            ?: throw NoSuchFieldException("d_name bukan String")
                        if (name == "." || name == "..") continue
                        if (videoOnly && !isGalleryVideo(name)) continue
                        delivered++
                        if (!action(File(dir, name))) break
                    }
                } catch (e: Exception) {
                    // Folder tak terbaca/hilang di tengah enumerasi
                    // (ErrnoException terbungkus InvocationTargetException)
                    // atau ROM tanpa opendir: jatuh ke listFiles lama,
                    // iterasinya tetap beranggaran kunjungan. Anak yang
                    // sudah terkumpul bisa terulang di fallback; dedupe
                    // pemanggil menelan pengulangan itu. Gerbangnya
                    // keberhasilan enumerasi, bukan handle (issue
                    // #2625): kegagalan refleksi sesudah opendir
                    // berhasil (readdir/d_name menyimpang di ROM) atau
                    // kegagalan sebelum anak pertama terkumpul wajib
                    // fallback juga, atau folder itu tak dipindai sama
                    // sekali. Kegagalan I/O sesudah sebagian anak
                    // terkumpul berhenti di hasil sebagian itu.
                    val reflectionFailed = e is NoSuchMethodException ||
                        e is NoSuchFieldException ||
                        e is ClassNotFoundException
                    if (handle == null || delivered == 0 || reflectionFailed) {
                        val children = if (videoOnly) {
                            dir.listFiles(java.io.FilenameFilter { _, name ->
                                isGalleryVideo(name)
                            }).orEmpty()
                        } else {
                            dir.listFiles().orEmpty()
                        }
                        for (child in children) {
                            if (scanVisitBudgetExhausted(++visitedNodes)) break
                            if (!action(child)) break
                        }
                    }
                } finally {
                    val h = handle
                    val oc = osClass
                    if (h != null && oc != null) {
                        runCatching {
                            oc.getMethod(
                                "closedir",
                                Class.forName("android.system.DIR")
                            ).invoke(null, h)
                        }
                    }
                }
            }
        }

        // 1) Folder teks (Android 6-7 / folder kustom lewat path)
        // Validasi ulang saat dipakai (issue #2037, residu #1995):
        // folder teks dinilai ulang lewat serveTextFolder terhadap
        // akses penuh yang BERLAKU — sumber kebenaran yang sama
        // dengan jalur serve remote sejak #1995. Sebelumnya folder
        // teks ditelan mentah dari pref, sehingga folder yang ditukar
        // symlink ke folder korban (atau akar volume yang tersimpan
        // saat akses penuh aktif) tetap dipindai sesudah akses penuh
        // dicabut; penjaga staysInScanRoot pun lolos tautologis
        // karena kanonik folder itu sendiri adalah folder korban.
        // serveTextFolder sudah mengembalikan File kanonikal, jadi
        // rootCanon tinggal absolutePath-nya; nilai tersimpan tidak
        // dihapus, dan penjaga #1950 untuk symlink video di dalam
        // folder tetap dipertahankan.
        ServerSecurity.serveTextFolder(
            StoragePrefs.getTextFolder(context),
            Permissions.hasFullAccess(context)
        )?.let { f ->
            // (issue #1950): listFiles datar wajib memakai penjaga yang
            // sama dengan walk blok 4b/6 — symlink video di folder ini
            // yang menunjuk ke luar folder ditolak addFile.
            val rootCanon = f.absolutePath
            // (issue #2237): folder teks berisi .nomedia (atau di bawah
            // leluhur ber-.nomedia) disembunyikan Android — jangan pindai.
            if (!hasNomediaAncestor(f, rootCanon)) {
                runCatching {
                    forEachFlatChild(f, videoOnly = true) { child ->
                        if (isGalleryScanFull(list.size)) false
                        else { addFile(child, rootCanon = rootCanon); true }
                    }
                }
            }
        }

        // 2) Folder kustom (SAF tree)
        StoragePrefs.getFolderUri(context)?.let { uri ->
            runCatching {
                // Anak dibaca lewat kursor DocumentsContract dan
                // berhenti di sisa anggaran kunjungan (issue #2539):
                // DocumentFile.listFiles mematerialkan seluruh anak
                // direktori raksasa lewat IPC sebelum anggaran sempat
                // dihitung.
                fun addDocTree(docId: String, depth: Int) {
                    if (list.size >= GALLERY_MAX_ENTRIES || depth > 16) return
                    if (scanVisitBudgetExhausted(visitedNodes)) return
                    val childrenUri =
                        DocumentsContract.buildChildDocumentsUriUsingTree(
                            uri, docId
                        )
                    val children = mutableListOf<Triple<String, String?, Boolean>>()
                    val cursor = runCatching {
                        context.contentResolver.query(
                            childrenUri,
                            arrayOf(
                                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                                DocumentsContract.Document.COLUMN_MIME_TYPE
                            ),
                            null, null, null
                        )
                    }.getOrNull() ?: return
                    var examined = 0
                    var nomediaFound = false
                    cursor.use { c ->
                        val limit = scanVisitTake(visitedNodes, Int.MAX_VALUE)
                        while (examined < limit && c.moveToNext()) {
                            examined++
                            val childName = c.getString(1)
                            if (childName == ".nomedia") nomediaFound = true
                            children.add(
                                Triple(
                                    c.getString(0) ?: continue,
                                    childName,
                                    c.getString(2) ==
                                        DocumentsContract.Document.MIME_TYPE_DIR
                                )
                            )
                        }
                        // .nomedia di luar jendela anggaran tetap
                        // dicari nama-saja berplafon longgar (issue
                        // #2645): tanpa ini folder tersembunyi
                        // raksasa tetap ditelusuri subtree-nya.
                        // Plafonnya berbagi anggaran global per
                        // scan (issue #2936): direktori raksasa
                        // berikutnya tak mengulang 160 ribu baris.
                        var extra = 0
                        val extraLimit = nomediaExtraTake(
                            limit, nomediaExtraNodes
                        )
                        while (!nomediaFound && extra < extraLimit &&
                            c.moveToNext()
                        ) {
                            extra++
                            if (c.getString(1) == ".nomedia") {
                                nomediaFound = true
                            }
                        }
                        nomediaExtraNodes += extra
                        // Baris ekstra nama-saja SENGAJA tak
                        // dibebankan ke visitedNodes (issue
                        // #2704): pencarian .nomedia satu folder
                        // raksasa tak boleh membakar anggaran
                        // blok scan berikutnya; ia dibebankan ke
                        // anggaran globalnya sendiri di atas.
                    }
                    visitedNodes += examined
                    // (issue #2237): folder berisi .nomedia disembunyikan
                    // Android — jangan turun ke subtree-nya.
                    if (nomediaFound) {
                        return
                    }
                    for ((childId, _, isDir) in children) {
                        if (list.size >= GALLERY_MAX_ENTRIES) return
                        if (isDir) {
                            addDocTree(childId, depth + 1)
                        } else {
                            val childUri = DocumentsContract
                                .buildDocumentUriUsingTree(uri, childId)
                            DocumentFile.fromSingleUri(context, childUri)
                                ?.let { addDoc(it) }
                        }
                    }
                }
                val rootDocId = runCatching {
                    DocumentsContract.getTreeDocumentId(uri)
                }.getOrNull() ?: return@runCatching
                addDocTree(rootDocId, 0)
            }
        }

        // 3) Folder internal aplikasi (termasuk file .part yang masih berjalan)
        //    Selalu disertakan (bukan MediaStore) — partial download harus terlihat.
        runCatching {
            val dir = File(context.filesDir, "downloads")
            forEachFlatChild(dir, videoOnly = false) { f ->
                if (isGalleryScanFull(list.size)) {
                    false
                } else {
                    if (f.isFile && f.name.endsWith(".part")) {
                        addFile(f, isPartial = true)
                    } else {
                        addFile(f)
                    }
                    true
                }
            }
        }

        // 3b) Folder aplikasi volume sekunder (issue #2438): .part
        // unduhan ke SSD hidup di Android/data/<paket>/files pada
        // volume itu, yang tak terindeks MediaStore dan bukan
        // folder internal -- tanpa blok ini entri partial + persen
        // progres hilang dari galeri selama unduhan ke SSD. Hanya
        // .part yang diambil: berkas final tak pernah terbit di
        // folder aplikasi volume sekunder.
        runCatching {
            val appDirs = context.getExternalFilesDirs(null).filterNotNull()
            for (dir in appDirs) {
                if (isGalleryScanFull(list.size)) break
                forEachFlatChild(dir, videoOnly = false) { f ->
                    if (isGalleryScanFull(list.size)) {
                        false
                    } else {
                        if (f.isFile && f.name.endsWith(".part")) {
                            addFile(f, isPartial = true)
                        }
                        true
                    }
                }
            }
        }

        // 4) Hanya video dari MediaStore. Penampil foto sengaja dihapus, jadi
        //    query Images tidak perlu dan hanya memboroskan RAM/CPU.
        //    Filter berdasarkan selectedFolders (relative path) bila ada.
        //    Root + folder ternormalisasi dihitung SEKALI untuk scan ini
        //    (query loop & retainAll memanggil filter per-entry; galeri bisa
        //    berisi ribuan video, jadi hindari alokasi string berulang).
        val galleryRoot = externalRootPath()
        // Kanonik root galeri (issue #2251): `hasNomediaAncestor`
        // butuh root kanonikal — pola yang sama dengan blok 4b/5/6.
        val galleryRootCanon = runCatching { File(galleryRoot).canonicalPath }.getOrNull()
            ?: galleryRoot
        val folderFilterActive = selectedFolders.isNotEmpty()
        val allowedFolders = if (folderFilterActive) {
            allowedFoldersFor(selectedFolders, galleryRoot)
        } else {
            emptyList()
        }
        // Penghitung baris MediaStore yang LOLOS saringan keterbacaan
        // dan benar-benar masuk daftar — memicu fallback scan
        // filesystem. Dulu baris MENTAH kursor yang dihitung (issue
        // #516): indeks berisi baris basi semua (setiap baris gugur di
        // isMediaEntryReadable) tidak pernah memicu fallback sehingga
        // galeri kosong padahal walk filesystem bisa menemukan
        // berkasnya.
        var mediaStoreAccepted = 0
        // Cache vonis `.nomedia` per folder induk (issue #2251): satu
        // folder bisa memuat ratusan baris MediaStore — tanpa cache,
        // tiap baris membayar stat `.nomedia` di tiap leluhur sampai
        // root. Kunci = path induk mentah (alias boleh dobel entri;
        // hanya boros stat, bukan salah vonis).
        val nomediaDirVerdicts = mutableMapOf<String, Boolean>()
        // Penanda kegagalan scan (issue #1400): kueri MediaStore yang
        // melempar atau walk fallback yang gagal membuat hasil bisa
        // "kosong karena gagal", bukan kosong beneran — hasil seperti
        // itu tak boleh menikmati TTL fallback panjang (lihat scanTtlMs).
        var scanHadError = false
        runCatching {
            val resolver = context.contentResolver
            val collection = MediaStore.Video.Media.EXTERNAL_CONTENT_URI
            val projection = buildList {
                add(MediaStore.MediaColumns._ID)
                add(MediaStore.MediaColumns.DISPLAY_NAME)
                add(MediaStore.MediaColumns.SIZE)
                add(MediaStore.MediaColumns.DATE_MODIFIED)
                add(MediaStore.MediaColumns.DATA)
                if (Build.VERSION.SDK_INT >= 29) add(MediaStore.MediaColumns.RELATIVE_PATH)
                if (Build.VERSION.SDK_INT >= 29) add(MediaStore.MediaColumns.VOLUME_NAME)
                add(MediaStore.Video.Media.DURATION)
            }.toTypedArray()
            // Bangun selection SQL untuk filter folder. API 29+ memakai
            // RELATIVE_PATH (kolom diindeks; DATA deprecated & sering null di
            // Android 11+ — LIKE di kolom null tidak menjaring apa pun dan
            // membuat video di luar folder terpilih ikut tampil). API < 29
            // TIDAK memakai pre-filter SQL: kolom DATA di Android 6 kadang
            // memakai alias root (/sdcard, /mnt/sdcard) yang tidak cocok dengan
            // LIKE path absolut, jadi semua baris video diambil dan filter
            // final diserahkan ke pathMatchesFolder (alias + case-insensitive).
            val selection: String?
            val selectionArgs: Array<String>?
            if (selectedFolders.isNotEmpty()) {
                val relCol: String? =
                    if (Build.VERSION.SDK_INT >= 29) MediaStore.MediaColumns.RELATIVE_PATH else null
                val built = if (relCol != null) {
                    bangunSelectionFolder(
                        selectedFolders, galleryRoot, relCol,
                        MediaStore.MediaColumns.VOLUME_NAME
                    )
                } else {
                    null
                }
                selection = built?.first
                selectionArgs = built?.second
            } else {
                selection = null
                selectionArgs = null
            }
            resolver.query(
                collection, projection, selection, selectionArgs,
                "${MediaStore.MediaColumns.DATE_MODIFIED} DESC"
            )?.use { c ->
                val iId = c.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)
                val iName = c.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME)
                val iSize = c.getColumnIndexOrThrow(MediaStore.MediaColumns.SIZE)
                val iMod = c.getColumnIndexOrThrow(MediaStore.MediaColumns.DATE_MODIFIED)
                val iData = c.getColumnIndexOrThrow(MediaStore.MediaColumns.DATA)
                val iDur = c.getColumnIndex(MediaStore.Video.Media.DURATION)
                val iRel = if (Build.VERSION.SDK_INT >= 29) {
                    c.getColumnIndexOrThrow(MediaStore.MediaColumns.RELATIVE_PATH)
                } else {
                    -1
                }
                val iVol = if (Build.VERSION.SDK_INT >= 29) {
                    c.getColumnIndex(MediaStore.MediaColumns.VOLUME_NAME)
                } else {
                    -1
                }
                var mediaStoreExamined = 0
                var mediaStoreSkipped = 0
                while (c.moveToNext()) {
                    // Plafon materialisasi (issue #752): blok sumber lain
                    // semua beranggaran, tetapi loop kursor ini dulu
                    // memuat seluruh hasil MediaStore sebelum dedupe +
                    // take akhir — lonjakan memori/CPU per cache-miss di
                    // perpustakaan video raksasa. Kursor terurut
                    // DATE_MODIFIED DESC, jadi yang tertahan adalah
                    // entri terbaru, selaras potongan akhir.
                    if (list.size >= GALLERY_MAX_ENTRIES) break
                    // Baris nama null menagih plafon skipped
                    // (issue #2645), bukan lolos kedua plafon.
                    val rawName = c.getString(iName)
                    if (rawName == null) {
                        if (scanSkippedCapReached(++mediaStoreSkipped)) break
                        continue
                    }
                    val name = rawName
                    val filePath = c.getString(iData)?.takeIf { it.isNotBlank() }
                    // Nilai mentah dipertahankan (issue #525): string
                    // kosong berarti berkas di akar volume dan harus
                    // sampai ke kunci dedupe sebagai akar, bukan null.
                    // Konsumen lain (saringan folder, mediaCollectionFor)
                    // memperlakukan "" dan null setara.
                    val relativePath = if (iRel >= 0) {
                        c.getString(iRel)
                    } else {
                        null
                    }
                    val uri = ContentUris.withAppendedId(collection, c.getLong(iId)).toString()
                    val volumeName = if (iVol >= 0) c.getString(iVol) else null
                    // Saringan folder (murni pencocokan string atas kolom
                    // kursor) berjalan SEBELUM stat keterbacaan (issue
                    // #1479): baris di luar folder pilihan tak perlu
                    // membayar File.isFile satu per satu.
                    if (folderFilterActive && !inSelectedFoldersPrecomputed(filePath, relativePath, allowedFolders, volumeName)) {
                        // Baris luar-folder TIDAK memakan plafon baris
                        // relevan (issue #1503): plafon #1479 yang
                        // menghitung semua baris bisa habis sebelum
                        // kursor mencapai baris folder terpilih yang
                        // terurut belakangan (berkas lama), sehingga
                        // galeri folder itu tampil tak lengkap di
                        // API <29. Baris yang dilewati dihitung plafon
                        // longgarnya sendiri (MAX_SCAN_SKIPPED_ROWS).
                        if (scanSkippedCapReached(++mediaStoreSkipped)) break
                        continue
                    }
                    // Batas baris RELEVAN yang diperiksa (issue #1479):
                    // hanya baris yang lolos saringan folder (atau
                    // semua baris bila saringan tak aktif) yang memakan
                    // plafon ini — merekalah yang membayar stat
                    // keterbacaan di bawah.
                    if (++mediaStoreExamined > MAX_SCAN_EXAMINED_ROWS) break
                    if (!isMediaEntryReadable(filePath, uri)) continue
                    // (issue #2251): baris MediaStore basi di bawah
                    // folder ber-.nomedia — MediaStore baru memfilter
                    // .nomedia saat rescan, jadi barisnya bertahan
                    // sampai rescan. Cek di sini, sesudah keterbacaan
                    // (stat termurah dulu) dan sebelum baris diterima:
                    // baris tersembunyi tak menaikkan mediaStoreAccepted,
                    // jadi fallback 4b (yang juga menghormati .nomedia)
                    // tetap bisa jalan bila semua baris tersembunyi.
                    val nomediaKey = filePath?.let {
                        File(it).parentFile?.path ?: it
                    } ?: "rel:${volumeName ?: "external_primary"}:${relativePath?.trim('/') ?: ""}"
                    val nomediaHidden = nomediaDirVerdicts.getOrPut(nomediaKey) {
                        isMediaStoreRowNomediaHidden(
                            filePath, relativePath, volumeName, galleryRoot, galleryRootCanon
                        )
                    }
                    if (nomediaHidden) continue
                    mediaStoreAccepted++
                    list.add(
                        MediaEntry(
                            name = name,
                            size = c.getLong(iSize),
                            modified = c.getLong(iMod) * 1000L,
                            isVideo = true,
                            token = tokenForUri(uri, secret),
                            filePath = filePath,
                            contentUri = uri,
                            durationMs = if (iDur >= 0) c.getLong(iDur) else 0L,
                            relativePath = relativePath,
                            volumeName = volumeName
                        )
                    )
                }
            }
        }.onFailure { scanHadError = true }

        // 4b) MediaStore kosong/rusak (umum di Android 6 setelah file dicolok
        //     via USB/PC — indeks tidak pernah ter-scan): fallback scan
        //     filesystem seluruh storage primer supaya mode "scan semua" tetap
        //     menemukan video tanpa bergantung pada baris MediaStore.
        if (!folderFilterActive && mediaStoreAccepted == 0) {
            runCatching {
                val root = File(galleryRoot)
                if (root.isDirectory) {
                    val rootCanon = runCatching { root.canonicalPath }.getOrNull()
                        ?: root.absolutePath
                    val seenDirs = mutableSetOf<String>()
                    root.walkTopDown().maxDepth(24).onEnter { dir ->
                        val canonical = runCatching { dir.canonicalPath }.getOrNull() ?: return@onEnter false
                        // (issue #1866): direktori kanonis di luar root =
                        // symlink yang keluar — jangan ikuti subtree-nya.
                        if (!isInsideRoot(canonical, rootCanon)) return@onEnter false
                        // Direktori kanonis yang sudah dikunjungi = siklus
                        // symlink: pangkas subtree agar tidak fan-out eksponensial.
                        if (!seenDirs.add(canonical)) return@onEnter false
                        // (issue #2237): folder berisi .nomedia — atau di
                        // bawah leluhur ber-.nomedia — disembunyikan
                        // Android; jangan ikuti subtree-nya.
                        if (hasNomediaAncestor(dir, rootCanon)) return@onEnter false
                        true
                    }
                        // asSequence WAJIB (issue #718): tanpa ini filter
                        // di Iterable bersifat eager — seluruh pohon
                        // dimaterialkan dulu baru take() memotong, jadi
                        // anggaran #413 tak memangkas biaya traversal.
                        .asSequence()
                        .takeWhile { !scanVisitBudgetExhausted(++visitedNodes) }
                        .filter {
                            it.isFile && isGalleryVideo(it.name) &&
                                // (issue #1866): symlink BERKAS langsung
                                // ke luar root ikut ditolak — onEnter
                                // hanya menjaga direktori.
                                runCatching { it.canonicalPath }.getOrNull()
                                    ?.let { canon -> isInsideRoot(canon, rootCanon) } == true
                        }
                        // Anggaran sisa global, bukan 3000 penuh per
                        // sumber (issue #413): gabungan walk bisa
                        // mematerialkan 3000 x jumlah folder sebelum
                        // dipangkas di akhir.
                        .take((GALLERY_MAX_ENTRIES - list.size).coerceAtLeast(0))
                        .forEach { addFile(it) }
                }
            }.onFailure { scanHadError = true }
        }

        // 5) Folder Download publik (lama, untuk Android < 10 bila MediaStore
        //    tidak mengembalikan apa pun karena izin belum diberikan).
        if (Build.VERSION.SDK_INT < 29) {
            runCatching {
                val dir = Environment.getExternalStoragePublicDirectory(
                    Environment.DIRECTORY_DOWNLOADS
                )
                // (issue #1950): sama seperti blok 1 — listFiles datar
                // wajib memakai penjaga isInsideRoot; symlink video yang
                // menunjuk ke luar Download publik ditolak addFile.
                if (dir.isDirectory) {
                    val rootCanon = runCatching { dir.canonicalPath }.getOrNull()
                        ?: dir.absolutePath
                    // (issue #2237, pola yang sama dengan blok 1):
                    // folder Download berisi .nomedia disembunyikan.
                    if (!hasNomediaAncestor(dir, rootCanon)) {
                        forEachFlatChild(dir, videoOnly = false) { child ->
                            if (isGalleryScanFull(list.size)) false
                            else { addFile(child, rootCanon = rootCanon); true }
                        }
                    }
                }
            }
        }

        // 6) Folder galeri terpilih dipindai LANGSUNG dari filesystem
        //    (rekursif). MediaStore kadang tidak mengindeks file yang dicolok
        //    via USB/PC di Android 6, atau melaporkan kolom DATA dengan root
        //    berbeda dari folder yang diketik user — scan langsung menjamin
        //    video di folder pilihan tetap tampil apa pun isi MediaStore.
        //    Dedupe di bawah memakai filePath, jadi baris MediaStore yang sama
        //    tidak akan dobel (durasi dari MediaStore tetap menang karena
        //    section 4 lebih dulu). Dibatasi satu plafon GALLERY_MAX_ENTRIES
        //    bersama untuk seluruh tambahan blok ini (issue #413: sebelumnya
        //    take penuh PER folder, jadi N folder terpilih bisa mematerialkan
        //    3000 x N entri sebelum pangkas akhir) — tetapi dihitung dari
        //    tambahan blok ini SENDIRI, bukan sisa global (issue #446):
        //    sisa global bisa nol tepat saat baris MediaStore >= plafon,
        //    sehingga berkas tak-terindeks tak pernah masuk daftar dan
        //    janji blok ini gugur pada perpustakaan besar.
        if (folderFilterActive) {
            var addedByScan = 0
            // Gerbang materialisasi blok ini (issue #2582): kandidat
            // yang kuncinya sudah ada di daftar tersaring akan
            // dibuang dedupe akhir (entri pertama menang, kandidat
            // filesystem tak membawa durasi), dan kandidat yang
            // modified-nya tak melewati ambang daftar penuh tak bisa
            // masuk plafon final -- keduanya tak dimaterialkan.
            // Kandidat tak-terindeks yang lebih baru tetap bersaing
            // seperti janji blok ini; daftar belum penuh menerima
            // semua kandidat.
            fun existingKeyOf(entry: MediaEntry): String = kunciDedupeGaleri(
                entry.filePath, entry.relativePath, entry.name,
                entry.contentUri, entry.token, galleryRoot,
                volumeName = entry.volumeName
            )
            val filteredExisting = list.filter { entry ->
                inSelectedFoldersPrecomputed(
                    entry.filePath, entry.relativePath,
                    allowedFolders, entry.volumeName
                )
            }
            val existingKeys = filteredExisting
                .mapTo(mutableSetOf()) { existingKeyOf(it) }
            val scanCutoff = selectedScanCutoff(
                dedupeGaleri(filteredExisting) { existingKeyOf(it) }
                    .map { it.modified }
            )
            for (folder in allowedFolders) {
                val dir = File(folder.raw)
                if (!dir.isDirectory) continue
                runCatching {
                    val rootCanon = runCatching { dir.canonicalPath }.getOrNull()
                        ?: dir.absolutePath
                    val seenDirs = mutableSetOf<String>()
                    dir.walkTopDown().maxDepth(24).onEnter { d ->
                        val canonical = runCatching { d.canonicalPath }.getOrNull() ?: return@onEnter false
                        // (issue #1866): direktori kanonis di luar folder
                        // terpilih = symlink yang keluar — jangan ikuti.
                        if (!isInsideRoot(canonical, rootCanon)) return@onEnter false
                        if (!seenDirs.add(canonical)) return@onEnter false
                        // (issue #2237): folder berisi .nomedia — atau di
                        // bawah leluhur ber-.nomedia — disembunyikan
                        // Android; jangan ikuti subtree-nya.
                        if (hasNomediaAncestor(d, rootCanon)) return@onEnter false
                        true
                    }
                        .asSequence()
                        .takeWhile { !scanVisitBudgetExhausted(++visitedNodes) }
                        .filter {
                            it.isFile && isGalleryVideo(it.name) &&
                                // (issue #1866): symlink BERKAS langsung
                                // ke luar folder terpilih ikut ditolak.
                                runCatching { it.canonicalPath }.getOrNull()
                                    ?.let { canon -> isInsideRoot(canon, rootCanon) } == true
                        }
                        // Gerbang #2582 SEBELUM take (issue #2623):
                        // kandidat duplikat kunci / di bawah ambang
                        // modified yang ditolak gerbang tak boleh
                        // menghabiskan kuota periksa, atau video
                        // tak-terindeks di ekor walk tak pernah
                        // diperiksa pada pustaka besar. Sequence malas:
                        // kunci yang baru ditambah forEach ikut menolak
                        // duplikat walk berikutnya di filter ini.
                        // Anggaran kunjungan di atas tetap membatasi
                        // kerja walk-nya.
                        .map { file ->
                            file to kunciDedupeGaleri(
                                file.absolutePath, null, file.name, null, "",
                                galleryRoot
                            )
                        }
                        .filter { (file, candidateKey) ->
                            candidateKey !in existingKeys &&
                                selectedScanCandidateAllowed(
                                    file.lastModified(), scanCutoff
                                )
                        }
                        .take((GALLERY_MAX_ENTRIES - addedByScan).coerceAtLeast(0))
                        .forEach { (file, candidateKey) ->
                            // Anggaran blok sendiri (issue #2535):
                            // lewati plafon global, hitung hanya
                            // penambahan yang benar-benar masuk.
                            if (addFile(file, bypassGlobalCap = true)) {
                                existingKeys.add(candidateKey)
                                addedByScan++
                            }
                        }
                }
            }
        }

        // Hapus duplikat: file yang sama bisa muncul sebagai path (f:) dan
        // sebagai MediaStore (u:) — dedupe berdasar path file bila ada.
        // Filter folder (sebelum dedupe): item dengan path absolut dicocokkan
        // langsung; item SAF/MediaStore TANPA path (kolom DATA null pada
        // Android 11+) hanya lolos bila folder asalnya cocok via RELATIVE_PATH.
        // Item tanpa keduanya tidak ditampilkan saat filter aktif (bukan
        // dilewatkan seperti bug lama).
        if (folderFilterActive) {
            list.retainAll { entry ->
                inSelectedFoldersPrecomputed(entry.filePath, entry.relativePath, allowedFolders, entry.volumeName)
            }
        }
        // Simpan sampai GALLERY_MAX_ENTRIES (bukan hanya maxEntries halaman):
        // fallback scan filesystem mahal, jadi cache harus bisa melayani
        // load-more berikutnya tanpa scan ulang. Pemakaian aktual tetap
        // dipotong per halaman di scanCached/scan.
        // Total = distinct penuh SEBELUM take: total terpotong membuat
        // hasMore selalu false dan load-more berhenti di 3000 walau masih ada sisa.
        val allDistinct = dedupeGaleri(list) {
                kunciDedupeGaleri(
                    it.filePath, it.relativePath, it.name,
                    it.contentUri, it.token, galleryRoot,
                    volumeName = it.volumeName
                )
            }
            .sortedByDescending { it.modified }
        val deduped = allDistinct.take(GALLERY_MAX_ENTRIES)
        val usedFallback = !folderFilterActive && mediaStoreAccepted == 0
        return MediaScanResult(deduped, allDistinct.size, usedFallback, scanHadError)
    }

    /** Hapus thumbnail disk yang sudah lama tak terpakai (> 7 hari). Dipanggil
     *  saat aplikasi mulai; server remote punya pembersih serupa saat start.
     *  Kegagalan enumerasi/eksepsi luar dilempar sesudah kursor
     *  dan streak tersimpan (issue #3067): menelannya membuat
     *  App mencap bersih-bersih selesai 7 hari padahal kontraknya
     *  mengulang pada start berikutnya, dan StorageCleanup tak
     *  pernah melihat kegagalan untuk backoff-nya. */
    fun cleanupOldThumbs(context: Context, maxAgeMs: Long = THUMB_MAX_AGE_MS): Long {
        var freed = 0L
        var cleanupFailed = false
        var cleanupError: Throwable? = null
        runCatching {
            val dir = File(context.cacheDir, "thumbs")
            if (!dir.isDirectory) return freed
            val now = System.currentTimeMillis()
            // Anggaran periksa + enumerasi mengalir (issue
            // #2645): listFiles mematerialkan seluruh folder
            // thumbs tanpa batas sebelum satu pun dinilai.
            var examined = 0
            fun consider(f: File): Boolean {
                if (examined >= MAX_THUMB_CLEANUP_EXAMINED) return false
                examined++
                if (f.isFile) {
                    runCatching {
                        val size = f.length()
                        // Hapus DI DALAM kunci per-thumbnail (issue #1649):
                        // cek umur + hapus atomik terhadap generate/saji
                        // yang memegang kunci yang sama (lihat
                        // deleteThumbCacheFileIfOld).
                        if (deleteThumbCacheFileIfOld(f, now, maxAgeMs)) freed += size
                    }
                }
                return true
            }
            // Enumerasi mengalir di semua API (issue #2705):
            // API <26 memakai Os.opendir/readdir refleksi
            // seperti forEachFlatChild, bukan listFiles yang
            // mematerialkan seluruh folder thumbs di STB
            // Android 6. Kursor persisten di bawah menentukan
            // titik mulai agar ekor tak starvation.
            // True bila enumerasi mencapai EOF; false bila
            // action menghentikannya (anggaran penuh).
            var enumerateFailed = false
            fun enumerate(action: (File) -> Boolean): Boolean {
                if (Build.VERSION.SDK_INT >= 26) {
                    java.nio.file.Files.newDirectoryStream(dir.toPath())
                        .use { stream ->
                            for (path in stream) {
                                if (!action(path.toFile())) return false
                            }
                        }
                    return true
                } else {
                    var delivered = 0
                    var handle: Any? = null
                    var osClass: Class<*>? = null
                    try {
                        osClass = Class.forName("android.system.Os")
                        handle = osClass.getMethod("opendir", String::class.java)
                            .invoke(null, dir.absolutePath)
                        val dirClass = Class.forName("android.system.DIR")
                        val readdir = osClass.getMethod("readdir", dirClass)
                        while (true) {
                            val entry = readdir.invoke(null, handle) ?: break
                            val name = entry.javaClass.getField("d_name")
                                .get(entry) as? String
                                ?: throw NoSuchFieldException("d_name bukan String")
                            if (name == "." || name == "..") continue
                            delivered++
                            if (!action(File(dir, name))) return false
                        }
                        return true
                    } catch (e: Exception) {
                        // ROM menyimpang: fallback listFiles lama,
                        // tetap beranggaran consider. Bila sebagian
                        // entri sudah terkirim, JANGAN putar ulang
                        // dari awal (issue #2770): action yang sudah
                        // berjalan tak boleh diulang.
                        if (delivered > 0) {
                            // Kegagalan sebagian (issue #2836):
                            // bedakan dari berhenti-anggaran agar
                            // kursor maju melewati titik gagal.
                            enumerateFailed = true
                            return false
                        }
                        for (f in dir.listFiles().orEmpty()) {
                            if (!action(f)) return false
                        }
                        return true
                    } finally {
                        val h = handle
                        val oc = osClass
                        if (h != null && oc != null) {
                            runCatching {
                                oc.getMethod(
                                    "closedir",
                                    Class.forName("android.system.DIR")
                                ).invoke(null, h)
                            }
                        }
                    }
                }
            }
            // Satu lintasan dari kursor persisten (issue
            // #2770): tanpa lintasan hitung seluruh folder dan
            // tanpa enumerasi ulang jendela dari awal. Entri
            // sebelum kursor hanya dilewati readdir (tanpa
            // stat); berhenti begitu anggaran penuh. Bila EOF
            // tercapai sebelum anggaran habis, bungkus sekali
            // ke awal untuk sisa anggaran.
            val start = StoragePrefs.thumbCleanupCursor(context)
            var index = 0
            // Exception enumerasi ditangkap lokal (issue #2836)
            // agar penyimpanan kursor di bawah tetap berjalan
            // dan maju melewati titik gagal.
            enumerateFailed = false
            val firstCompleted = runCatching {
                enumerate { f ->
                        if (index++ < start) true else consider(f)
                    }
                }.getOrElse { enumerateFailed = true; false }
                val firstFailed = enumerateFailed
                val examinedFirst = examined
                var wrapExamined = 0
                var wrapCompleted = false
                var wrapFailed = false
                var wrapSeen = 0
                if (firstCompleted && start > 0 && examined < MAX_THUMB_CLEANUP_EXAMINED) {
                    var wrapIndex = 0
                    val before = examined
                    enumerateFailed = false
                    val wrapEnumerated = runCatching {
                        enumerate { f ->
                        // Berhenti tepat sesudah entri sebelum kursor
                        // habis terperiksa: jangan enumerasi ulang
                        // ekornya (issue #2835).
                        if (wrapIndex >= start) {
                            wrapIndex++
                            false
                        } else {
                            wrapIndex++
                            consider(f)
                        }
                    }
                }.getOrElse { enumerateFailed = true; false }
                wrapFailed = enumerateFailed
                wrapSeen = wrapIndex
                wrapCompleted = !wrapFailed && thumbWrapCompleted(
                    wrapIndex, start, wrapEnumerated
                )
                wrapExamined = examined - before
            }
            // Streak kegagalan nol-progres persisten (issue
            // #2957): kegagalan deterministik di titik yang
            // sama memajukan kursor sesudah batas beruntun,
            // lalu streak mulai lagi dari nol di titik baru.
            val failureStreak = thumbCleanupFailureStreakNow(
                StoragePrefs.thumbCleanupFailureStreak(context),
                failed = firstFailed || wrapFailed,
                examined = if (firstFailed) examinedFirst else wrapExamined
            )
            StoragePrefs.setThumbCleanupFailureStreak(
                context,
                if (failureStreak >= THUMB_CLEANUP_FAILURE_LIMIT) {
                    0
                } else {
                    failureStreak
                }
            )
            StoragePrefs.setThumbCleanupCursor(
                context,
                when {
                    firstFailed -> thumbCleanupCursorAfterError(
                        index, examinedFirst, start, failureStreak
                    )
                    wrapFailed -> thumbCleanupCursorAfterError(
                        wrapSeen, wrapExamined, wrapSeen, failureStreak
                    )
                    else -> nextThumbCleanupCursor(
                        start, examinedFirst, firstCompleted,
                        wrapExamined, wrapCompleted
                    )
                }
            )
            cleanupFailed = firstFailed || wrapFailed
        }.onFailure {
            cleanupFailed = true
            cleanupError = it
        }
        if (cleanupFailed) {
            throw cleanupError
                ?: IllegalStateException("thumb cleanup failed")
        }
        return freed
    }

}
