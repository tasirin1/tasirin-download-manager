package com.tasirin.httpdownloadmanager.util

import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import android.util.Base64
import java.io.File
import java.security.MessageDigest
import java.security.SecureRandom
import androidx.core.content.edit
import androidx.core.net.toUri

object StoragePrefs {

    const val DEFAULT_PORT = 8080

    /** Panjang minimum PIN server (issue #1678, keputusan pemilik
     *  4 Des 2026): PIN 1-5 digit memberi perlindungan praktis nol
     *  (PBKDF2 tak menyelamatkan PIN pendek dari brute-force offline
     *  bila prefs bocor). Nilai ini dijaga di [setServerPin]
     *  (issue #2046) — bukan hanya di UI Settings — supaya pemanggil
     *  non-UI pun tak bisa menyimpan PIN pendek. */
    const val MIN_SERVER_PIN_LENGTH = 6

    /** Plafon baris folder Extra/Galeri (issue #2829): tanpa
     *  plafon, ratusan ketukan Tambah atau daftar warisan
     *  besar membuat Settings membeku (deskripsi TalkBack
     *  kuadratik) dan onSaveInstanceState memarcel daftar
     *  tanpa batas. 64 jauh di atas kebutuhan wajar. */
    const val MAX_FOLDER_ROWS = 64

    /** Plafon iterasi KONSUMEN daftar folder (issue #2934):
     *  getter dan penyimpanan tetap tanpa plafon supaya overflow
     *  warisan lestari dan inventaris hibah SAF menilai SELURUH
     *  entri (memangkas inventaris akan melepas hibah entri
     *  ke-65+ yang masih terkonfigurasi). Konsumen mahal --
     *  probe diagnostik, konstruksi AllowedFolder/walk galeri,
     *  prefilter SQL, kanonikalisasi root serve -- hanya
     *  memproses entri pertama sebanyak ini; sisanya tetap
     *  tersimpan dan naik saat baris di atasnya dihapus. */
    const val MAX_FOLDER_CONSUMER_ENTRIES = 256

    /** Entri daftar folder yang boleh diiterasi konsumen mahal
     *  (issue #2934, murni): urutan dipertahankan, data
     *  tersimpan tak disentuh. */
    internal fun folderConsumerEntries(
        folders: List<String>
    ): List<String> = folders.take(MAX_FOLDER_CONSUMER_ENTRIES)

    /** Plafon panjang satu path folder (issue #2829),
     *  sejajar plafon admission path codec 4096. */
    const val MAX_FOLDER_PATH_CHARS = 4096

    private const val PREFS = "storage_settings"
    private val prefsLock = Any()
    @Volatile private var cachedPrefs: android.content.SharedPreferences? = null

    /** Cache SharedPreferences instance untuk menghindari 58x getSharedPreferences call.
     *  Init dijaga lock agar tidak membuat duplikat dari thread paralel.
     *  Wajib applicationContext: instance statis seumur proses, Activity context akan bocor. */
    private fun prefs(context: Context): android.content.SharedPreferences {
        cachedPrefs?.let { return it }
        synchronized(prefsLock) {
            cachedPrefs?.let { return it }
            val appCtx = context.applicationContext ?: context
            return appCtx.getSharedPreferences(PREFS, android.content.Context.MODE_PRIVATE)
                .also { cachedPrefs = it }
        }
    }
    // Pembaca aman bertipe (issue #906): SharedPreferences.getX
    // melempar ClassCastException bila nilai tersimpan bertipe tak
    // cocok (data korup, restore, atau warisan versi lama). Di jalur
    // start aplikasi (konstruktor HttpControlServer + field awal
    // DownloadEngine) lemparan itu menggugurkan App.onCreate dan
    // aplikasi crash setiap kali dibuka, tanpa jalur pulih dari
    // dalam aplikasi. Semua getter di objek ini membaca lewat
    // helper berikut dan jatuh ke nilai default pada tipe tak cocok.
    private fun SharedPreferences.safeBoolean(key: String, def: Boolean): Boolean =
        try { getBoolean(key, def) } catch (e: ClassCastException) { def }

    private fun SharedPreferences.safeInt(key: String, def: Int): Int =
        try { getInt(key, def) } catch (e: ClassCastException) { def }

    private fun SharedPreferences.safeLong(key: String, def: Long): Long =
        try { getLong(key, def) } catch (e: ClassCastException) { def }

    private fun SharedPreferences.safeString(key: String, def: String?): String? =
        try { getString(key, def) } catch (e: ClassCastException) { def }

    private fun SharedPreferences.safeStringSet(key: String, def: Set<String>?): Set<String>? =
        try { getStringSet(key, def) } catch (e: ClassCastException) { def }

    private const val KEY_FOLDER_URI = "folder_uri"
    private const val KEY_BACKGROUND = "background_download"
    private const val KEY_AUTOSTART = "auto_start_boot"
    private const val KEY_SERVER_BACKGROUND = "server_background"
    private const val KEY_SERVER_AUTOSTART = "server_autostart_boot"
    private const val KEY_SERVER_READ_ONLY = "server_read_only"
    private const val KEY_TEXT_FOLDER = "text_folder_path"
    private const val KEY_INTENT_SIG = "last_intent_sig"
    private const val KEY_PENDING_MEDIASTORE_ROWS = "pending_mediastore_rows"
    private const val KEY_PENDING_FINAL_CLAIMS = "pending_final_claims"
    private const val KEY_EXTERNAL_STAGING_CLAIMS = "external_staging_claims"
    private const val KEY_RECENT_SAF_GRANTS = "recent_saf_grants"
    /** Batas catatan klaim staging eksternal (issue #1682): klaim
     *  dilupakan di semua jalan normal (rename sukses / dibuang /
     *  tersapu), jadi yang menetap hanyalah yatim akibat proses mati —
     *  batas ini hanya pengaman bila sesuatu bocor. */
    private const val MAX_EXTERNAL_STAGING_CLAIMS = 256
    /** Plafon catatan klaim final/pending (issue #2754), sejajar
     *  plafon staging eksternal di atas: kebocoran entri akibat
     *  proses mati berulang di tengah publish tak menumpuk permanen
     *  di prefs. */
    private const val MAX_FINAL_AND_PENDING_CLAIMS = 256
    /** Plafon catatan hibah SAF terakhir (issue #2895). */
    private const val MAX_RECENT_SAF_GRANTS = 256
    private const val KEY_AUTO_OPEN_COMPLETE = "auto_open_on_complete"
    private const val KEY_BATTERY_EXEMPT = "battery_exempt"
    private const val KEY_SERVER_PIN = "server_pin"
    private const val KEY_MAX_CONCURRENT = "max_concurrent"
    private const val KEY_SPEED_LIMIT = "speed_limit_kbps"
    private const val KEY_MAX_RETRIES = "max_retries"
    private const val KEY_SERVER_PORT = "server_port"
    private const val KEY_SEGMENTS = "segments"
    private const val KEY_AUTO_SORT = "auto_sort"
    private const val KEY_SMALL_FIRST = "small_first"
    private const val KEY_DELETE_PARTIAL_ON_CANCEL = "delete_partial_on_cancel"
    private const val KEY_PIN_ENFORCED = "pin_enforced"
    private const val KEY_FS_FULL_ACCESS = "fs_full_access"
    private const val KEY_FS_FULL_ACCESS_PENDING = "fs_full_access_pending"
    private const val KEY_FS_FULL_ACCESS_PENDING_AT = "fs_full_access_pending_at"
    private const val KEY_EXTRA_FOLDERS = "extra_folders"
    private const val KEY_CONNECT_TIMEOUT_SEC = "connect_timeout_sec"
    private const val KEY_READ_TIMEOUT_SEC = "read_timeout_sec"
    private const val KEY_COLLAPSED_SECTIONS = "collapsed_sections"
    private const val KEY_THUMB_CLEANUP_LAST = "thumb_cleanup_last"
    private const val KEY_THUMB_CLEANUP_CURSOR = "thumb_cleanup_cursor"
    private const val KEY_THUMB_CLEANUP_FAILURES = "thumb_cleanup_failures"
    private const val MAX_THUMB_CLEANUP_CURSOR = 1_000_000
    private const val KEY_PARTIAL_STREAM_SECRET = "partial_stream_secret"
    private const val KEY_SERVER_SESSION_SECRET = "server_session_secret"
    private const val KEY_USER_AGENT = "user_agent"
    /** Batas panjang User-Agent kustom (issue #1973): tanpa cap, UA
     *  sepanjang apa pun tersimpan mentah ke prefs dan dipakai sebagai
     *  header request — prefs membengkak, header bisa ditolak server. */
    const val MAX_USER_AGENT_LENGTH = 512
    private const val KEY_GALLERY_FOLDERS = "gallery_folders"

    // Cache set section collapsed: getStringSet mengembalikan salinan baru
    // setiap panggilan, jadi cache mencegah alokasi berulang pada pembacaan
    // status lipatan kartu (Settings + status header dulu).
    @Volatile private var collapsedCache: Set<String>? = null

    /** Seksi pengaturan yang sedang dilipat (kartu bisa dibuka/tutup). */
    fun isSectionCollapsed(context: Context, key: String): Boolean {
        val cached = collapsedCache
        if (cached != null) return key in cached
        // Pengisian cache wajib di dalam prefsLock (issue #690):
        // setSectionCollapsed memakai cache yang sama sebagai basis
        // read-modify-write di dalam kunci ini — pengisian di luar
        // kunci bisa menimpa cache yang baru diperbarui penulis dengan
        // nilai prefs lama dan membuatnya basi permanen.
        synchronized(prefsLock) {
            val filled = collapsedCache
                ?: (prefs(context).safeStringSet(KEY_COLLAPSED_SECTIONS, emptySet()) ?: emptySet())
                    .also { collapsedCache = it }
            return key in filled
        }
    }

    fun setSectionCollapsed(context: Context, key: String, collapsed: Boolean) {
        // Sinkron: dua toggle paralel bisa read-modify-write dan saling menimpa.
        synchronized(prefsLock) {
            val stored = collapsedCache ?: prefs(context).safeStringSet(KEY_COLLAPSED_SECTIONS, emptySet())
            val set = (stored ?: emptySet()).toMutableSet()
            if (collapsed) set.add(key) else set.remove(key)
            collapsedCache = set
            prefs(context)
                .edit {
                    putStringSet(KEY_COLLAPSED_SECTIONS, set)
                }
        }
    }

    /** Bentuk URI pohon SAF yang sah (issue #2437, murni):
     *  content://<authority>/tree/<docId>[/...] -- persis syarat
     *  DocumentsContract.isTreeUri yang dituntut
     *  DocumentFile.fromTreeUri. Nilai warisan/rusak di luar bentuk
     *  ini membuat fromTreeUri melempar IllegalArgumentException. */
    internal fun isValidTreeUriString(raw: String?): Boolean {
        val value = raw?.trim().orEmpty()
        if (!value.startsWith("content://")) return false
        val rest = value.removePrefix("content://")
        val authority = rest.substringBefore('/')
        if (authority.isEmpty()) return false
        val segments = rest.substringAfter('/', "")
            .split('/').filter { it.isNotEmpty() }
        return segments.size >= 2 && segments[0] == "tree" &&
            segments[1].isNotEmpty()
    }

    /** Bentuk bersih URI pohon tersimpan (issue #2950, murni):
     *  validasi menilai bentuk ter-trim, jadi yang dikembalikan
     *  wajib bentuk ter-trim yang sama -- nilai warisan ber-spasi
     *  tepi dulu lolos validasi lalu menjadi URI tanpa skema dan
     *  folder kustom senyap tak dipakai. */
    internal fun cleanTreeUriString(raw: String?): String? =
        raw?.trim()?.takeIf { isValidTreeUriString(it) }

    fun getFolderUri(context: Context): Uri? {
        val raw = prefs(context)
            .safeString(KEY_FOLDER_URI, null)
        // Nilai warisan/rusak bukan tree URI sah diperlakukan tak
        // terkonfigurasi (issue #2437): dulu ia lolos ke
        // fromTreeUri di kepala kaskade publish dan melempar,
        // menggugurkan seluruh kaskade folder teks/MediaStore/
        // internal sehingga semua unduhan gagal di garis finis.
        return cleanTreeUriString(raw)?.let { it.toUri() }
    }

    fun isBackgroundEnabled(context: Context): Boolean =
        prefs(context)
            .safeBoolean(KEY_BACKGROUND, true)

    fun setBackgroundEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit {
            putBoolean(KEY_BACKGROUND, enabled)
        }
    }

    // Default mati: aplikasi tidak bangun sendiri saat boot sebelum pengguna
    // mengaktifkan (kurangi sinyal persistence ala malware bagi Play Protect).
    fun isAutoStartEnabled(context: Context): Boolean =
        prefs(context)
            .safeBoolean(KEY_AUTOSTART, false)

    fun setAutoStartEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit {
            putBoolean(KEY_AUTOSTART, enabled)
        }
    }

    /** Sembuhkan keadaan divergen warisan kedua pasangan
     *  autostart/background (server #916, unduhan #1209): autostart
     *  true + background false membuat autostart mati senyap sesudah
     *  boot. Arah sembuh mengikuti janji yang terlihat pengguna —
     *  mencentang autostart memang mengaktifkan background (#914).
     *  Dipanggil App.onCreate agar jalur boot ikut sembuh (issue
     *  #1237): dulu rekonsiliasi ini hanya hidup di renderChecks
     *  SettingsActivity, jadi divergensi tak pernah sembuh sampai
     *  pengguna membuka Settings sekali. */
    fun healDivergedTogglePairs(context: Context) {
        if (isServerAutoStartEnabled(context) &&
            !isServerBackgroundEnabled(context)
        ) {
            setServerBackgroundEnabled(context, true)
        }
        if (isAutoStartEnabled(context) && !isBackgroundEnabled(context)) {
            setBackgroundEnabled(context, true)
        }
    }

    fun isServerBackgroundEnabled(context: Context): Boolean =
        prefs(context)
            .safeBoolean(KEY_SERVER_BACKGROUND, false)

    fun setServerBackgroundEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit {
            putBoolean(KEY_SERVER_BACKGROUND, enabled)
        }
    }

    /** Sidik intent peluncur terakhir yang ditangani MainActivity
     *  (issue #845/#854). Dulu disimpan di berkas prefs terpisah
     *  "main_intent" yang dibaca mentah via getSharedPreferences di
     *  main thread saat onCreate (issue #1076); kini lewat cache prefs
     *  bersama di sini. Konsekuensi migrasi: sidik lama tak terbawa,
     *  jadi tepat sesudah upgrade satu intent redeliver bisa tertangani
     *  sekali lagi sebelum sidik baru tersimpan. */
    fun lastIntentSig(context: Context): String? =
        prefs(context).safeString(KEY_INTENT_SIG, null)

    fun storeIntentSig(context: Context, sig: String) {
        // Tulis sinkron (issue #1570): apply() asinkron bisa kehilangan
        // sidik ini bila proses mati cepat sesudah intent ditangani,
        // sehingga intent yang sama tertangani dua kali (dialog tambah
        // muncul lagi). Frekuensi panggilnya rendah, biaya commit kecil.
        prefs(context).edit().putString(KEY_INTENT_SIG, sig).commit()
    }

    fun getTextFolder(context: Context): String? =
        cleanTextFolder(prefs(context).safeString(KEY_TEXT_FOLDER, null))

    /** Validasi folder teks tunggal sama seperti daftar folder
     *  (issue #2900): relatif, akar, ber-newline, atau kepanjangan
     *  dari nilai warisan dibuang, alias dikanonikalisasi --
     *  konsumen publish/sweep/diagnostik tak lagi membaca nilai
     *  mentah yang tak pernah melewati pembersih daftar. Murni. */
    internal fun cleanTextFolder(raw: String?): String? =
        raw?.let { cleanFolderList(listOf(it)).firstOrNull() }

    /** Folder ekstra (issue #2016): baca lewat cleanFolderList supaya
     *  duplikat warisan sembuh saat dibaca, sama seperti galeri. */
    fun getExtraFolders(context: Context): List<String> =
        cachedCleanFolderList(
            KEY_EXTRA_FOLDERS,
            prefs(context).safeString(KEY_EXTRA_FOLDERS, null)
        )

    /** Pola ID volume FAT/exFAT (issue #2016): segmen volume sekunder
     *  berbentuk 4 heksa-dash-4 heksa, mis. "6EC3-C749". */
    private val FAT_VOLUME_ID_RE = Regex("^[0-9A-Fa-f]{4}-[0-9A-Fa-f]{4}$")

    /** true bila path berada di volume sekunder ber-ID FAT/exFAT
     *  (issue #2016): volume lepas (USB/SD) berformat FAT/exFAT yang
     *  lookup namanya tak peka kapital, jadi dua ejaan yang hanya beda
     *  kapital menunjuk folder yang sama. Primer (/storage/emulated/0,
     *  ext4/f2fs) peka kapital — dua ejaan di sana adalah dua folder
     *  berbeda yang sah dan wajib dipertahankan. Pola ID dibatasi ke
     *  XXXX-XXXX (serial FAT) supaya volume adopsi ber-UUID panjang
     *  (ext4, peka kapital) tak ikut terlipat. */
    internal fun isFatVolumePath(path: String): Boolean {
        val rest = path.removePrefix("/storage/")
        if (rest == path) return false
        val seg = rest.substringBefore('/')
        return seg.isNotEmpty() && seg != "emulated" && FAT_VOLUME_ID_RE.matches(seg)
    }

    /** Bersihkan daftar folder sebelum disimpan (issue #1933): trim +
     *  buang baris kosong + de-duplikasi. Pola yang sama dipakai
     *  setExtraFolders dan setGalleryFolders, supaya folder yang sama
     *  (termasuk varian sesudah trim) tersimpan sekali, bukan ganda.
     *  De-duplikasi tak peka kapital hanya di volume FAT/exFAT (issue
     *  #2016): kunci huruf kecil untuk path di volume itu, ejaan persis
     *  di tempat lain — di penyimpanan primer yang peka kapital, dua
     *  ejaan adalah dua folder berbeda yang sah. Ejaan kemunculan
     *  pertama dipertahankan.
     *  #2145: buang juga entri berisi newline (`\n`/`\r`) — daftar
     *  disimpan digabung "\n", jadi satu path bernilai newline pecah
     *  jadi dua entri palsu saat dibaca kembali dan keduanya gagal
     *  validasi di Simpan berikut (seluruh kategori tak tersimpan).
     *  Trim dulu: newline di ujung terbuang trim dan entrinya sah,
     *  hanya newline di TENGAH yang dibuang. Pembuangan di sini
     *  pertahanan terakhir — Simpan menolak entri itu lebih dulu di
     *  validasi (normalizeFolderPaths) supaya barisnya ditandai,
     *  bukan hilang diam-diam. */
    // Plafon baris hanya saat MENYIMPAN (issue #2874): getter
    // membaca tanpa plafon (cap Int.MAX_VALUE) supaya daftar
    // warisan >64 tetap utuh bagi inventaris hibah SAF.
    internal fun cleanFolderList(
        folders: List<String>,
        cap: Int = Int.MAX_VALUE
    ): List<String> {
        // Berhenti dini saat plafon tercapai (issue #3008):
        // rantai map/filter/distinct/take lama membersihkan
        // SELURUH daftar warisan raksasa sebelum take, walau
        // pemanggil hanya butuh cap entri pertama. Semantik
        // per entri sama persis, dibuktikan port Python 1:1.
        if (cap <= 0) return emptyList()
        val out = ArrayList<String>()
        val seen = HashSet<String>()
        for (raw in folders) {
            val trimmed = raw.trim()
            if (trimmed.isEmpty() || trimmed.contains('\n') ||
                trimmed.contains('\r')
            ) continue
            // Entri relatif warisan dibuang (issue #2817).
            if (!trimmed.startsWith("/")) continue
            // Normalkan bentuk path (issue #2756); segmen ".."
            // tak diselesaikan leksikal (issue #2817).
            val canonical =
                if (trimmed.split('/').any { seg -> seg == ".." }) {
                    trimmed.trimEnd('/').ifEmpty { "/" }
                } else {
                    VolumePaths.canonicalGrantPath(trimmed)
                }
            // Plafon panjang sesudah kanonikalisasi (#2899).
            if (canonical.length > MAX_FOLDER_PATH_CHARS) continue
            // Entri akar-lewat-.. dibuang (issue #2958).
            if (folderEntryTooBroad(canonical)) continue
            if (seen.add(folderDedupeKey(canonical))) {
                out += canonical
                if (out.size >= cap) break
            }
        }
        return out
    }

    // Cache hasil pembersihan daftar folder per kunci prefs
    // (issue #3008): getter tanpa plafon wajib utuh bagi
    // inventaris hibah dan pelestarian overflow, tetapi
    // membersihkan ulang daftar warisan raksasa (split, trim,
    // kanonikalisasi, dedupe per entri) pada tiap panggilan
    // getter yang berjumlah belasan titik adalah kerja
    // berulang murni selama nilai mentah tak berubah. Kunci
    // cache adalah nilai mentah persisnya; salinan daftar
    // dikembalikan agar pemanggil tak mengubah cache.
    private val folderListCache =
        mutableMapOf<String, Pair<String?, List<String>>>()

    private fun cachedCleanFolderList(
        key: String,
        raw: String?
    ): List<String> {
        synchronized(prefsLock) {
            folderListCache[key]?.let { (cachedRaw, cached) ->
                if (cachedRaw == raw) return ArrayList(cached)
            }
        }
        val cleaned = cleanFolderList(
            raw?.split("\n").orEmpty(), Int.MAX_VALUE
        )
        synchronized(prefsLock) {
            folderListCache[key] = raw to cleaned
        }
        return ArrayList(cleaned)
    }


    /** Entri folder terlalu lebar sesudah segmen ".."
     *  diselesaikan leksikal (issue #2958, murni): akar
     *  filesystem, anak langsung akar, dan /storage/emulated
     *  bukan folder pengguna yang sah -- admission Simpan
     *  menilai bentuk kanonikal, jadi ini gerbang terakhir
     *  nilai warisan di getter. Akar volume (/storage/<uuid>,
     *  /storage/emulated/0) tetap lolos; gerbang akses penuh
     *  di hilir yang menilai pemakaiannya. Penyelesaian
     *  leksikal di sini hanya untuk vonis lebar, entri yang
     *  lolos tetap dipertahankan apa adanya agar OS
     *  menyelesaikan .. menembus symlink. */
    internal fun folderEntryTooBroad(entry: String): Boolean {
        // Kedalaman segmen akar volume/user yang tak boleh
        // di-pop ".." (issue #2982/#3041): penyeberangan batas
        // lewat bentuk alias mount sama berbahayanya dengan
        // bentuk /storage -- /data/media/0/Download/../../10
        // mendarat di folder user lain, /mnt/media_rw/<uuid>/
        // Download/../../Download keluar volume. Folder pertama
        // di dalam akar (satu segmen sesudah kedalaman ini)
        // boleh di-pop.
        fun protectedDepth(resolved: List<String>): Int = when {
            resolved.isEmpty() -> 0
            resolved[0] == "storage" ->
                if (resolved.size >= 2 &&
                    resolved[1] in listOf("emulated", "self")
                ) 3 else 2
            resolved.take(2) == listOf("data", "media") ||
                resolved.take(2) == listOf("data", "user") -> 3
            resolved.take(2) == listOf("mnt", "media_rw") -> 3
            resolved.take(2) == listOf("mnt", "sdcard") -> 2
            resolved.size >= 3 &&
                resolved.take(2) == listOf("mnt", "runtime") &&
                resolved[2] in listOf("default", "read", "write") ->
                if (resolved.size >= 4 && resolved[3] == "emulated") {
                    5
                } else {
                    4
                }
            resolved.take(2) == listOf("mnt", "user") ->
                if (resolved.size >= 4 && resolved[3] == "emulated") {
                    5
                } else {
                    3
                }
            else -> 1
        }
        val resolved = mutableListOf<String>()
        for (segment in entry.split('/')) {
            when (segment) {
                "", "." -> Unit
                ".." -> {
                    if (resolved.size <= protectedDepth(resolved)) {
                        return true
                    }
                    resolved.removeAt(resolved.lastIndex)
                }
                else -> resolved.add(segment)
            }
        }
        return resolved.size <= 1 ||
            resolved == listOf("storage", "emulated") ||
            resolved == listOf("data", "media") ||
            resolved == listOf("mnt", "media_rw") ||
            resolved == listOf("mnt", "sdcard") ||
            (resolved.size == 3 &&
                resolved.take(2) == listOf("mnt", "runtime")) ||
            (resolved.size == 4 &&
                resolved.take(2) == listOf("mnt", "runtime") &&
                resolved[3] == "emulated") ||
            (resolved.size == 4 &&
                resolved.take(2) == listOf("mnt", "user") &&
                resolved[3] == "emulated")
    }

    /** Gabung daftar baru dengan overflow warisan tersimpan
     *  (issue #2887): entri di atas plafon baris tak tampil di
     *  UI Settings, jadi Simpan dari baris tampil saja dulu
     *  menghapusnya permanen tanpa pernah ditampilkan.
     *  Overflow kini lestari di belakang daftar baru — begitu
     *  baris tampil berkurang, entri overflow berikutnya
     *  masuk 64 pertama dan tampil untuk dikelola. Murni agar
     *  bisa di-unit-test. */
    internal fun mergeFolderOverflow(
        folders: List<String>,
        stored: List<String>
    ): List<String> = cleanFolderList(
        folders + cleanFolderList(stored, Int.MAX_VALUE)
            .drop(MAX_FOLDER_ROWS),
        Int.MAX_VALUE
    )

    /** Daftar folder tersimpan mentah per kunci (belum
     *  dibersihkan/diplafon) untuk pelestarian overflow. */
    private fun storedFolderEntries(
        context: Context,
        key: String
    ): List<String> =
        prefs(context).safeString(key, null)?.split("\n").orEmpty()

    /** Overflow folder Extra warisan di atas plafon baris
     *  (issue #2887): tak tampil di UI, wajib diberitahukan
     *  dan dilestarikan saat Simpan. */
    fun getExtraFoldersOverflow(context: Context): List<String> =
        cachedCleanFolderList(
            KEY_EXTRA_FOLDERS,
            prefs(context).safeString(KEY_EXTRA_FOLDERS, null)
        ).drop(MAX_FOLDER_ROWS)

    /** Overflow folder Galeri warisan, sejajar Extra. */
    fun getGalleryFoldersOverflow(context: Context): List<String> =
        cachedCleanFolderList(
            KEY_GALLERY_FOLDERS,
            prefs(context).safeString(KEY_GALLERY_FOLDERS, null)
        ).drop(MAX_FOLDER_ROWS)
    /** Kunci dedupe daftar folder (issue #2899): alias primer
     *  dinormalkan TANPA menyelesaikan ".." leksikal, jadi
     *  /sdcard/link/../Movies dan
     *  /storage/emulated/0/link/../Movies ter-dedupe, sedangkan
     *  bentuk ber-.. tak pernah menyatu dengan bentuk leksikal
     *  tanpa .. (target symlink bisa berbeda). Segmen kosong
     *  dan "." dilipat; volume FAT tak peka kapital. Murni. */
    internal fun folderDedupeKey(path: String): String {
        var p = path
        for (alias in listOf(
            "/storage/self/primary", "/storage/emulated/legacy",
            "/mnt/sdcard", "/sdcard"
        )) {
            if (p == alias) {
                p = "/storage/emulated/0"
                break
            }
            if (p.startsWith("$alias/")) {
                p = "/storage/emulated/0" + p.substring(alias.length)
                break
            }
        }
        val key = "/" + p.split('/')
            .filter { it.isNotEmpty() && it != "." }
            .joinToString("/")
        // Kunci lipat naik-turun (issue #3042): lowercase
        // membiarkan ſ tak cocok dengan S di volume FAT.
        return if (isFatVolumePath(key)) {
            VolumePaths.fatCaseFoldKey(key)
        } else {
            key
        }
    }

    fun setExtraFolders(context: Context, folders: List<String>) {
        prefs(context).edit {
            putString(
                KEY_EXTRA_FOLDERS,
                mergeFolderOverflow(
                    folders,
                    storedFolderEntries(context, KEY_EXTRA_FOLDERS)
                ).joinToString("\n")
            )
        }
    }

    /** Tulis path teks + bersihkan folder SAF dalam SATU transaksi
     *  (issue #905): pasangan penulisan path teks + saveFolder(null)
     *  yang terpisah bisa tertinggal setengah oleh kematian proses —
     *  path teks baru tersimpan tetapi folder_uri lama masih ada dan
     *  MENANG di prioritas publish FileSaver, jadi UI dan tujuan
     *  terbit berpisah selamanya. (Fungsi penulisan path teks saja
     *  yang lama dihapus pada issue #1022: tak pernah dipanggil lagi
     *  sesudah fungsi gabungan ini menggantikannya.) */
    fun setTextFolderAndClearFolderUri(context: Context, path: String?) {
        prefs(context).edit {
            putString(KEY_TEXT_FOLDER, cleanTextFolder(path))
            putString(KEY_FOLDER_URI, null)
            remove("folder_name")
        }
    }

    // Default mati: jangan meminta "abaikan optimasi baterai" saat pertama
    // dibuka (permintaan otomatis = sinyal persistence ala malware bagi
    // Play Protect); hanya diminta setelah pengguna menyalakan toggle.
    fun isBatteryExemptEnabled(context: Context): Boolean =
        prefs(context)
            .safeBoolean(KEY_BATTERY_EXEMPT, false)

    fun setBatteryExemptEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit {
            putBoolean(KEY_BATTERY_EXEMPT, enabled)
        }
    }

    fun isAutoOpenComplete(context: Context): Boolean =
        prefs(context).safeBoolean(KEY_AUTO_OPEN_COMPLETE, false)

    fun setAutoOpenComplete(context: Context, enabled: Boolean) {
        prefs(context).edit {
            putBoolean(KEY_AUTO_OPEN_COMPLETE, enabled)
        }
    }

    fun getServerPin(context: Context): String? =
        prefs(context)
            .safeString(KEY_SERVER_PIN, null)?.takeIf { it.isNotBlank() }

    /** Simpan PIN sebagai PBKDF2-HMAC-SHA1 (lihat PinHash); nilai kosong menghapus PIN.
     *  Mengembalikan false bila PIN berubah tetapi commit() gagal (issue #2017):
     *  pemanggil JANGAN mencatat "PIN SET"/"PIN REMOVED" — PIN lama masih
     *  tersimpan di disk dan tetap berlaku. true bila tak berubah (no-op)
     *  atau commit berhasil. PIN 1-5 digit juga ditolak dengan false
     *  (issue #2046): batas minimum 6 digit dijaga di sini, bukan
     *  hanya di UI. */
    @Synchronized
    fun setServerPin(context: Context, pin: String?): Boolean {
        val clean = pin?.trim()?.takeIf { it.isNotEmpty() }
        val old = getServerPin(context)
        // PIN tak berubah (termasuk kosong->kosong): jangan rotate secret sesi —
        // tanpanya tiap simpan Pengaturan menendang semua sesi remote dan
        // memaksa login ulang padahal PIN sama. Ceknya wajib MURNI
        // (verifyStoredPin, tanpa efek samping — pola #375).
        val unchanged = (clean == null && old == null) ||
            (clean != null && old != null && verifyStoredPin(old, clean))
        if (unchanged) return true
        // Batas minimum PIN (issue #2046, keputusan #1678): panjang
        // minimum 6 digit sebelumnya hanya dijaga UI Settings
        // (pinTooShort) — pemanggil non-UI bisa menyimpan PIN 1-5
        // digit yang langsung diterima pinMatches. Tolak fail-closed:
        // false, tanpa tulis dan tanpa rotasi secret. PIN kosong/null
        // tetap berarti hapus PIN (jalur removeServerPin). Cek
        // tak-berubah di atas tetap didahulukan: mengetik ulang PIN
        // warisan pendek yang sama persis adalah no-op (tak ada yang
        // baru tersimpan), bukan kegagalan simpan.
        if (clean != null && clean.length < MIN_SERVER_PIN_LENGTH) return false
        val hash = clean?.let { PinHash.hash(it) }
        // Rotasi secret + tulis PIN dalam SATU commit() (issue #1677):
        // dulu dua apply() terpisah (rotate lalu tulis PIN) — proses
        // yang mati di antara keduanya meninggalkan pasangan
        // setengah-jadi: PIN baru tersimpan tapi sesi lama tetap valid,
        // atau sebaliknya. Satu transaksi commit menjamin keduanya
        // mendarat bersama atau tak satu pun. Secret parsial ikut
        // dirotasi di transaksi yang sama (issue #1889): token stream
        // parsial dan token verifikasi upload 24 jam yang diterbitkan
        // sebelum ganti PIN harus mati bersama sesi lama.
        // Editor eksplisit + @Synchronized (issue #1762): fungsi ini
        // kini memegang monitor yang sama dengan
        // rotateServerSessionSecret agar balapan ganti-PIN vs
        // logout/rotasi tak bisa membuat cache beda dari disk, dan
        // cache sesi hanya diperbarui bila commit() benar-benar
        // berhasil — pola edit(commit = true) membuang hasil commit,
        // sehingga kegagalan tulis (mis. disk penuh) sebelumnya
        // meninggalkan cache berisi secret baru padahal disk masih
        // secret lama, divergen tanpa jejak.
        val newSecret = newRandomSecret()
        val newPartialSecret = newRandomSecret()
        // Tangkapan nilai lama SEBELUM editor (issue #2684) untuk
        // pemulihan memori bila commit gagal.
        val oldRawPin = prefs(context).safeString(KEY_SERVER_PIN, null)
        val oldSessionSecret =
            prefs(context).safeString(KEY_SERVER_SESSION_SECRET, null)
        val oldPartialSecret =
            prefs(context).safeString(KEY_PARTIAL_STREAM_SECRET, null)
        val editor = prefs(context).edit()
        editor.putString(KEY_SERVER_PIN, hash)
        editor.putString(KEY_SERVER_SESSION_SECRET, newSecret)
        editor.putString(KEY_PARTIAL_STREAM_SECRET, newPartialSecret)
        if (editor.commit()) {
            sessionSecretCache = newSecret
            partialSecretCache = newPartialSecret
            return true
        }
        // Gagal tulis (issue #2017): PIN + secret baru tak satu pun
        // mendarat di disk — cache sengaja tak disentuh, dan memori
        // prefs dipulihkan ke nilai lama (issue #2684: commit yang
        // gagal sudah menimpa memori dengan PIN/secret baru, jadi
        // tanpa pemulihan PIN baru efektif dalam proses ini walau
        // pemanggil menerima false). False memberitahu pemanggil
        // agar tak mencatat "PIN SET"/"PIN REMOVED".
        restorePrefsValuesAfterFailedCommit(
            context,
            KEY_SERVER_PIN to oldRawPin,
            KEY_SERVER_SESSION_SECRET to oldSessionSecret,
            KEY_PARTIAL_STREAM_SECRET to oldPartialSecret
        )
        return false
    }

    /** Verifikasi MURNI PIN terhadap nilai tersimpan (tanpa migrasi,
     *  tanpa rotate): HANYA format modern PBKDF2 yang diterima (issue
     *  #1678, keputusan pemilik 4 Des 2026). Nilai warisan — plaintext
     *  era lama / SHA-256 64-hex tanpa salt — DITOLAK sebagai kredensial,
     *  walau PIN-nya benar: untuk PIN 4 digit, SHA-256 tanpa salt bisa
     *  di-brute-force offline dalam hitungan detik bila prefs bocor.
     *  Instalasi lama yang PIN-nya masih format warisan wajib menyetel
     *  ulang PIN di Settings (PIN baru minimal 6 digit). */
    internal fun verifyStoredPin(stored: String, pin: String): Boolean {
        if (!PinHash.isModern(stored)) return false
        // Trim yang sama dengan setServerPin (issue #3007):
        // PIN yang disetel dari tempelan ber-spasi tepi
        // tersimpan ter-trim, jadi login dengan tempelan
        // yang sama persis wajib diterima.
        return PinHash.verify(pin.trim(), stored)
    }

    /** Nilai kredensial tersimpan; cukup untuk cek ada/tidaknya PIN. */
    fun storedPinHash(context: Context): String? {
        return getServerPin(context)
    }

    /** Cek PIN yang dimasukkan terhadap yang tersimpan dengan pembandingan
     *  constant-time (anti timing attack lewat perbedaan panjang loop).
     *  Hanya format modern PBKDF2 yang diterima (issue #1678): nilai
     *  warisan ditolak — migrasi otomatis sesudah login benar (#1514)
     *  DIHAPUS, karena justru itulah yang membuat hash warisan tetap
     *  berlaku selamanya sampai pengguna kebetulan login remote sekali.
     *  Pemilik PIN warisan wajib menyetel ulang PIN di Settings.
     *  `@Synchronized` pada monitor yang sama dengan setServerPin
     *  (issue #1804): baca-verify-tulis-rehash di bawah wajib atomik
     *  terhadap ganti PIN — tanpa kunci ini, rehash yang berjalan
     *  selama verifikasi PBKDF2 bisa mendarat SESUDAH setServerPin
     *  meng-commit PIN baru dan menimpanya dengan hash PIN lama
     *  (PIN lama hidup lagi, PIN baru tertolak). */
    @Synchronized
    fun pinMatches(context: Context, pin: String): Boolean {
        val stored = getServerPin(context) ?: return false
        if (!PinHash.isModern(stored)) return false
        // Trim sejajar setServerPin (issue #3007).
        val cleanPin = pin.trim()
        if (!PinHash.verify(cleanPin, stored)) return false
        // Rehash naik-kelas (issue #1799): hash sah ber-iterasi di
        // bawah standar kini ditulis ulang pada standar kini selagi
        // PIN plaintext-nya sedang terverifikasi di tangan — tanpa
        // ini, kenaikan ITERATIONS hanya berlaku bagi PIN yang
        // diganti manual. Tulis LANGSUNG ke kunci PIN, BUKAN lewat
        // setServerPin: jalur itu merotasi secret sesi (menendang
        // semua sesi remote) yang tak boleh terjadi hanya karena
        // login berhasil. Gagal tulis tak menggagalkan login sah.
        if (PinHash.needsRehash(stored)) {
            runCatching {
                prefs(context).edit { putString(KEY_SERVER_PIN, PinHash.hash(cleanPin)) }
            }
        }
        return true
    }

    /** Secret tersimpan kuat = bentuk persis hasil newRandomSecret:
     *  32 byte Base64 URL-safe tanpa padding (43 char). Nilai pendek/
     *  berformat lain dari restore/hand-edit/warisan ditolak dan
     *  dirotasi saat dibaca (issue #2302) — token sesi/stream tak
     *  boleh ditempa dengan menebak secret lemah. Murni. */
    internal fun isStrongStoredSecret(value: String?): Boolean =
        value != null && value.length == 43 &&
            value.all { it in 'A'..'Z' || it in 'a'..'z' || it in '0'..'9' || it == '-' || it == '_' }

    /** Cache in-memory secret stream parsial (issue #1456), pola yang
     *  sama dengan sessionSecretCache di bawah. Aman di-cache karena
     *  SEMUA penulisan lewat fungsi ini sendiri (tulis pertama, hanya
     *  saat belum ada), rotatePartialStreamSecret (issue #1889), atau
     *  rotateAllSessionSecrets (issue #1920) — ketiganya memperbarui
     *  cache; jadi nilai tak bisa basi. */
    @Volatile private var partialSecretCache: String? = null

    /** Secret acak untuk tanda tangan URL stream parsial; tidak memakai nama package. */
    @Synchronized
    fun partialStreamSecret(context: Context): String {
        partialSecretCache?.let { return it }
        // Tangkapan sebelum editor (issue #2684).
        val oldStored =
            prefs(context).safeString(KEY_PARTIAL_STREAM_SECRET, null)
        oldStored?.takeIf { isStrongStoredSecret(it) }?.let {
            partialSecretCache = it
            return it
        }
        val bytes = ByteArray(32)
        SecureRandom().nextBytes(bytes)
        val value = Base64.encodeToString(
            bytes,
            Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING
        )
        // Penulisan pertama sinkron (issue #1571): secret ini harus
        // mendarat sebelum URL stream parsial pertama diterbitkan —
        // apply() asinkron yang hilang karena proses mati cepat akan
        // membuat secret tergenerasi ulang dan semua URL stream parsial
        // bertanda tangan lama mati. Cabang ini hanya berjalan sekali
        // (sesudahnya nilai sudah tersimpan; rotasi lewat
        // rotatePartialStreamSecret, issue #1889). Editor eksplisit +
        // `if (editor.commit())` (issue #1976, pola #1762): cache
        // hanya diperbarui bila commit() benar-benar berhasil — pola
        // edit(commit = true) membuang hasil commit, sehingga
        // kegagalan tulis (mis. disk penuh) sebelumnya meninggalkan
        // cache berisi secret baru padahal disk masih kosong/lama.
        val editor = prefs(context).edit()
        editor.putString(KEY_PARTIAL_STREAM_SECRET, value)
        if (editor.commit()) {
            partialSecretCache = value
            return value
        }
        // Gagal tulis (issue #2017): JANGAN kembalikan nilai baru —
        // disk masih kosong/lama, dan nilai baru yang dipakai pemanggil
        // akan membuat URL stream parsial yang tak cocok dengan secret
        // sesudah restart (atau berbeda tiap panggilan, karena cabang
        // ini membangkitkan nilai baru setiap kali). Kembalikan secret
        // lama yang masih sah; bila belum ada sama sekali, nilai baru
        // dipakai hanya di memori agar proses ini konsisten.
        val effective = fallbackSecretAfterFailedWrite(
            partialSecretCache, oldStored, value
        )
        if (effective != value) {
            restorePrefsValuesAfterFailedCommit(
                context, KEY_PARTIAL_STREAM_SECRET to oldStored
            )
        }
        partialSecretCache = effective
        return effective
    }

    /** Pulihkan nilai lama ke memori prefs sesudah commit gagal
     *  (issue #2684): Editor.commit() memperbarui peta MEMORI lebih
     *  dulu baru menulis disk, jadi hasil false meninggalkan nilai
     *  BARU efektif dalam proses walau disk masih nilai lama --
     *  rotasi/ganti PIN tampak berlaku lalu nilai lama hidup lagi
     *  sesudah restart, dan commit tak terkait berikutnya bahkan
     *  mempersist nilai baru itu diam-diam. Menulis ulang nilai
     *  tangkapan sebelum editor dibuat menyamakan memori dengan
     *  disk; apply() cukup karena yang dipulihkan adalah memori
     *  (tulis disknya, bila berhasil, menulis nilai yang sama
     *  dengan yang sudah di disk). */
    private fun restorePrefsValuesAfterFailedCommit(
        context: Context,
        vararg values: Pair<String, String?>
    ) {
        val editor = prefs(context).edit()
        for ((key, value) in values) editor.putString(key, value)
        editor.apply()
    }

    /** Commit saklar keamanan dengan hasil diperiksa (issue
     *  #2753): pola edit(commit = true) membuang Boolean hasil
     *  commit, jadi disk penuh saat menyalakan PIN-enforced /
     *  mematikan full-access / menyalakan read-only tampak berlaku
     *  dalam proses lalu nilai lama yang lebih longgar hidup lagi
     *  sesudah restart tanpa jejak. Gagal = memori prefs dipulihkan
     *  ke nilai tangkapan lama (pola kredensial), jejak log, dan
     *  false ke pemanggil. Pemanggil wajib memegang prefsLock dan
     *  menangkap nilai lama sebelum editor dibuat. */
    private fun commitSecuritySwitchLocked(
        context: Context,
        label: String,
        editor: SharedPreferences.Editor,
        restoreOld: (SharedPreferences.Editor) -> Unit
    ): Boolean {
        if (editor.commit()) return true
        val restore = prefs(context).edit()
        restoreOld(restore)
        restore.apply()
        com.tasirin.httpdownloadmanager.App.logEvent(
            "STORAGE security switch commit failed: $label"
        )
        return false
    }

    /** Cadangan saat tulis secret gagal (issue #2017): kembalikan secret
     *  lama yang masih tersimpan (cache dulu, lalu tangkapan nilai
     *  lama) supaya nilai yang dipakai pemanggil sama dengan yang
     *  dibaca sesudah restart. Nilai lama WAJIB ditangkap sebelum
     *  editor dibuat (issue #2684): membaca ulang prefs sesudah
     *  commit gagal mengembalikan nilai BARU dari memori yang sudah
     *  tertimpa, bukan secret lama di disk. Bila belum ada secret
     *  tersimpan sama sekali, nilai baru dipakai hanya di memori —
     *  restart akan membangkitkan yang baru karena disk tetap
     *  kosong, dan itu tak ada jalan lain: tak ada nilai persisten
     *  yang bisa dipertahankan. */
    private fun fallbackSecretAfterFailedWrite(
        cache: String?,
        oldStored: String?,
        generated: String
    ): String {
        cache?.takeIf { isStrongStoredSecret(it) }?.let { return it }
        oldStored?.takeIf { isStrongStoredSecret(it) }?.let { return it }
        return generated
    }

    /** Cache in-memory secret sesi: pinOk() server memanggil ini tiap request.
     *  Aman di-cache karena SEMUA penulisan lewat rotateServerSessionSecret,
     *  rotateAllSessionSecrets (issue #1920), atau transaksi PIN+secret
     *  di setServerPin yang ikut memperbarui cache — tak ada basi. */
    @Volatile private var sessionSecretCache: String? = null

    /** Bangkitkan nilai secret acak baru (32 byte) TANPA menulis:
     *  dipakai setServerPin agar rotasi + tulis PIN bisa satu commit,
     *  rotatePartialStreamSecret, dan rotateAllSessionSecrets (issue #1920). */
    private fun newRandomSecret(): String {
        val bytes = ByteArray(32)
        SecureRandom().nextBytes(bytes)
        return Base64.encodeToString(
            bytes,
            Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING
        )
    }

    /** Cookie sesi remote harus token acak, bukan turunan langsung dari PIN. */
    fun serverSessionSecret(context: Context): String {
        sessionSecretCache?.let { return it }
        synchronized(this) {
            sessionSecretCache?.let { return it }
            prefs(context).safeString(KEY_SERVER_SESSION_SECRET, null)
                ?.takeIf { isStrongStoredSecret(it) }?.let {
                sessionSecretCache = it
                return it
            }
            return rotateServerSessionSecret(context)
        }
    }

    @Synchronized
    fun rotateServerSessionSecret(context: Context): String {
        val value = newRandomSecret()
        // Tangkapan sebelum editor (issue #2684).
        val oldStored =
            prefs(context).safeString(KEY_SERVER_SESSION_SECRET, null)
        // Tulis sinkron (issue #1677): rotasi ini membatalkan semua sesi
        // remote (logout / ganti PIN) — apply() asinkron yang hilang
        // karena proses mati cepat membuat sesi lama tetap valid padahal
        // pengguna sudah logout/ganti PIN. Frekuensi panggilnya rendah.
        // Editor eksplisit + `if (editor.commit())` (issue #1976,
        // pola #1762): cache hanya diperbarui bila commit() benar-benar
        // berhasil, supaya cache tak divergen dari disk bila tulis
        // gagal (mis. disk penuh) — secret lama di disk bisa hidup
        // lagi sesudah restart bila cache memakai secret baru.
        val editor = prefs(context).edit()
        editor.putString(KEY_SERVER_SESSION_SECRET, value)
        if (editor.commit()) {
            sessionSecretCache = value
            return value
        }
        // Gagal tulis (issue #2017): JANGAN kembalikan nilai baru —
        // disk masih menyimpan secret lama, jadi cookie sesi yang
        // diterbitkan dari nilai baru akan lolos selama proses hidup
        // tetapi secret lama hidup lagi sesudah restart (cookie lama
        // yang sempat disalin penyerang valid lagi). Kembalikan secret
        // lama yang masih sah; bila belum ada sama sekali, nilai baru
        // dipakai hanya di memori agar proses ini konsisten.
        val effective = fallbackSecretAfterFailedWrite(
            sessionSecretCache, oldStored, value
        )
        if (effective != value) {
            restorePrefsValuesAfterFailedCommit(
                context, KEY_SERVER_SESSION_SECRET to oldStored
            )
        }
        sessionSecretCache = effective
        return effective
    }

    /** Rotasi secret stream parsial (issue #1889): logout / ganti PIN
     *  harus mematikan token stream parsial (TTL 10 menit) dan token
     *  verifikasi upload 24 jam yang memakai secret yang sama —
     *  keputusan pemilik, konsisten dengan #1860 yang merotasi shared
     *  session secret saat logout di semua mode. Tulis sinkron seperti
     *  rotateServerSessionSecret (issue #1677) agar rotasi tak hilang
     *  bila proses mati cepat sesudah logout. */
    @Synchronized
    fun rotatePartialStreamSecret(context: Context): String {
        val value = newRandomSecret()
        // Tangkapan sebelum editor (issue #2684).
        val oldStored =
            prefs(context).safeString(KEY_PARTIAL_STREAM_SECRET, null)
        // Editor eksplisit + `if (editor.commit())` (issue #1976,
        // pola #1762): cache hanya diperbarui bila commit() benar-benar berhasil.
        val editor = prefs(context).edit()
        editor.putString(KEY_PARTIAL_STREAM_SECRET, value)
        if (editor.commit()) {
            partialSecretCache = value
            return value
        }
        // Gagal tulis (issue #2017): sama seperti
        // rotateServerSessionSecret — kembalikan secret lama yang masih
        // sah, bukan nilai baru yang gagal tersimpan.
        val effective = fallbackSecretAfterFailedWrite(
            partialSecretCache, oldStored, value
        )
        if (effective != value) {
            restorePrefsValuesAfterFailedCommit(
                context, KEY_PARTIAL_STREAM_SECRET to oldStored
            )
        }
        partialSecretCache = effective
        return effective
    }

    /** Rotasi KEDUA secret sesi dalam SATU commit (issue #1920):
     *  secret sesi bersama (#1860) + secret stream parsial (#1889).
     *  `logout()` dulu memanggil rotateServerSessionSecret lalu
     *  rotatePartialStreamSecret — dua commit terpisah — sehingga
     *  proses yang mati di antaranya meninggalkan pasangan
     *  setengah-jadi: sesi sudah baru tapi token stream parsial lama
     *  tetap valid sampai TTL habis (atau sebaliknya). Pola yang sama
     *  dengan setServerPin (issue #1677): satu editor eksplisit +
     *  `if (editor.commit())`, cache hanya diperbarui bila commit
     *  benar-benar berhasil (issue #1762). Mengembalikan false bila
     *  commit() gagal (issue #2017): pemanggil (logout) wajib mencatat
     *  kegagalan itu, bukan menganggap sesi lama sudah mati — secret
     *  lama masih tersimpan di disk dan tetap berlaku. */
    @Synchronized
    fun rotateAllSessionSecrets(context: Context): Boolean {
        val newSecret = newRandomSecret()
        val newPartialSecret = newRandomSecret()
        // Tangkapan sebelum editor (issue #2684).
        val oldSessionSecret =
            prefs(context).safeString(KEY_SERVER_SESSION_SECRET, null)
        val oldPartialSecret =
            prefs(context).safeString(KEY_PARTIAL_STREAM_SECRET, null)
        val editor = prefs(context).edit()
        editor.putString(KEY_SERVER_SESSION_SECRET, newSecret)
        editor.putString(KEY_PARTIAL_STREAM_SECRET, newPartialSecret)
        if (editor.commit()) {
            sessionSecretCache = newSecret
            partialSecretCache = newPartialSecret
            return true
        }
        // Memori prefs dipulihkan ke secret lama (issue #2684):
        // tanpa ini sesi lama mati dalam proses ini tetapi hidup
        // lagi sesudah restart, persis yang hendak dicegah logout.
        restorePrefsValuesAfterFailedCommit(
            context,
            KEY_SERVER_SESSION_SECRET to oldSessionSecret,
            KEY_PARTIAL_STREAM_SECRET to oldPartialSecret
        )
        return false
    }

    fun isPinEnforced(context: Context): Boolean =
        prefs(context)
            .safeBoolean(KEY_PIN_ENFORCED, true)

    fun setPinEnforced(context: Context, enabled: Boolean): Boolean =
        synchronized(prefsLock) {
            // Saklar keamanan ditulis commit sinkron (issue #2374):
            // apply() asinkron bisa hilang bila proses mati paksa
            // sebelum flush, menghidupkan nilai lama yang lebih
            // longgar. Hasil commit diperiksa (issue #2753).
            val old = prefs(context).safeBoolean(KEY_PIN_ENFORCED, true)
            val editor = prefs(context).edit()
            editor.putBoolean(KEY_PIN_ENFORCED, enabled)
            commitSecuritySwitchLocked(context, "pin enforced", editor) {
                it.putBoolean(KEY_PIN_ENFORCED, old)
            }
        }

    fun isFsFullAccessEnabled(context: Context): Boolean =
        prefs(context)
            .safeBoolean(KEY_FS_FULL_ACCESS, false)

    fun setFsFullAccessEnabled(context: Context, enabled: Boolean): Boolean =
        synchronized(prefsLock) {
            // Saklar keamanan ditulis commit sinkron (issue #2374),
            // hasil commit diperiksa (issue #2753).
            val old = prefs(context).safeBoolean(KEY_FS_FULL_ACCESS, false)
            val oldPending =
                prefs(context).safeBoolean(KEY_FS_FULL_ACCESS_PENDING, false)
            val oldPendingAt =
                prefs(context).safeLong(KEY_FS_FULL_ACCESS_PENDING_AT, 0L)
            val editor = prefs(context).edit()
            editor.putBoolean(KEY_FS_FULL_ACCESS, enabled)
            // Niat pending selesai pada kedua arah dalam commit
            // yang sama (issue #2442/#2883): mematikan membatalkan
            // niat, mengaktifkan memenuhinya. Pembersihan terpisah
            // sesudah aktivasi yang commit-nya gagal dulu membuat
            // sinkron mengulang aktivasi tiap resume.
            editor.putBoolean(KEY_FS_FULL_ACCESS_PENDING, false)
            editor.remove(KEY_FS_FULL_ACCESS_PENDING_AT)
            commitSecuritySwitchLocked(context, "fs full access", editor) {
                it.putBoolean(KEY_FS_FULL_ACCESS, old)
                it.putBoolean(KEY_FS_FULL_ACCESS_PENDING, oldPending)
                if (oldPendingAt > 0L) {
                    it.putLong(KEY_FS_FULL_ACCESS_PENDING_AT, oldPendingAt)
                } else {
                    it.remove(KEY_FS_FULL_ACCESS_PENDING_AT)
                }
            }
        }

    /** true = user baru saja menekan Enable (halaman izin sistem dibuka); dipakai
     *  untuk auto-aktifkan "Full access to main storage" setelah izin diberikan. */
    fun isFullAccessPending(context: Context): Boolean =
        prefs(context).safeBoolean(KEY_FS_FULL_ACCESS_PENDING, false)

    fun setFullAccessPending(context: Context, pending: Boolean): Boolean =
        synchronized(prefsLock) {
            // Commit sinkron (issue #2543, pola saklar keamanan
            // #2374), hasil commit diperiksa (issue #2753): niat
            // ditulis sebelum halaman izin sistem dibuka; apply()
            // asinkron bisa hilang bila proses mati di halaman itu.
            val oldPending =
                prefs(context).safeBoolean(KEY_FS_FULL_ACCESS_PENDING, false)
            val oldPendingAt =
                prefs(context).safeLong(KEY_FS_FULL_ACCESS_PENDING_AT, 0L)
            val editor = prefs(context).edit()
            editor.putBoolean(KEY_FS_FULL_ACCESS_PENDING, pending)
            // Stempel waktu niat (issue #2442) agar pending bisa
            // kedaluwarsa; tanpa stempel pending warisan dianggap
            // sudah kedaluwarsa oleh pembaca umur di bawah.
            if (pending) {
                editor.putLong(
                    KEY_FS_FULL_ACCESS_PENDING_AT, System.currentTimeMillis()
                )
            } else {
                editor.remove(KEY_FS_FULL_ACCESS_PENDING_AT)
            }
            commitSecuritySwitchLocked(context, "full access pending", editor) {
                it.putBoolean(KEY_FS_FULL_ACCESS_PENDING, oldPending)
                if (oldPendingAt > 0L) {
                    it.putLong(KEY_FS_FULL_ACCESS_PENDING_AT, oldPendingAt)
                } else {
                    it.remove(KEY_FS_FULL_ACCESS_PENDING_AT)
                }
            }
        }

    /** Umur pending full-access (ms), atau null bila tak ada
     *  stempel (pending warisan versi lama). */
    fun fullAccessPendingAgeMs(context: Context): Long? =
        pendingAgeMs(
            prefs(context).safeLong(KEY_FS_FULL_ACCESS_PENDING_AT, 0L),
            System.currentTimeMillis()
        )

    /** Umur pending dari stempelnya (issue #2543, murni): stempel
     *  masa depan (jam dinding dimundurkan) dianggap kedaluwarsa,
     *  bukan umur 0 yang tak pernah habis TTL-nya. */
    internal fun pendingAgeMs(at: Long, nowMs: Long): Long? = when {
        at <= 0L -> null
        at > nowMs -> Long.MAX_VALUE
        else -> nowMs - at
    }

    /** Server remote read-only: upload, ubah file, dan hapus media ditolak. */
    fun isServerReadOnly(context: Context): Boolean =
        prefs(context)
            .safeBoolean(KEY_SERVER_READ_ONLY, false)

    fun setServerReadOnly(context: Context, enabled: Boolean): Boolean =
        synchronized(prefsLock) {
            // Saklar keamanan ditulis commit sinkron (issue #2374),
            // hasil commit diperiksa (issue #2753).
            val old = prefs(context).safeBoolean(KEY_SERVER_READ_ONLY, false)
            val editor = prefs(context).edit()
            editor.putBoolean(KEY_SERVER_READ_ONLY, enabled)
            commitSecuritySwitchLocked(context, "server read only", editor) {
                it.putBoolean(KEY_SERVER_READ_ONLY, old)
            }
        }

    fun isServerAutoStartEnabled(context: Context): Boolean =
        prefs(context)
            .safeBoolean(KEY_SERVER_AUTOSTART, false)

    /** Server hanya boleh start otomatis bila PIN wajib sudah
     *  disetel dalam format modern (issue #2375): PIN warisan
     *  plaintext/SHA-256 ditolak login (#1678), jadi server yang
     *  bangkit dengannya tak bisa dimasuki siapa pun. */
    fun isServerStartAllowed(context: Context): Boolean =
        isServerStartAllowedFor(isPinEnforced(context), getServerPin(context))

    internal fun isServerStartAllowedFor(
        pinEnforced: Boolean,
        storedPin: String?
    ): Boolean =
        !pinEnforced || (storedPin != null && PinHash.isModern(storedPin))

    fun setServerAutoStartEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit {
            putBoolean(KEY_SERVER_AUTOSTART, enabled)
        }
    }

    fun maxConcurrent(context: Context): Int =
        prefs(context)
            .safeInt(KEY_MAX_CONCURRENT, 2).coerceIn(1, 5)

    fun setMaxConcurrent(context: Context, value: Int) {
        prefs(context).edit {
            putInt(KEY_MAX_CONCURRENT, value.coerceIn(1, 5))
        }
    }

    fun speedLimitKbps(context: Context): Int =
        prefs(context)
            .safeInt(KEY_SPEED_LIMIT, 0).coerceIn(0, 100_000)

    fun setSpeedLimitKbps(context: Context, value: Int) {
        prefs(context).edit {
            putInt(KEY_SPEED_LIMIT, value.coerceIn(0, 100_000))
        }
    }

    fun maxRetries(context: Context): Int =
        prefs(context)
            .safeInt(KEY_MAX_RETRIES, 2).coerceIn(0, 5)

    fun setMaxRetries(context: Context, value: Int) {
        prefs(context).edit {
            putInt(KEY_MAX_RETRIES, value.coerceIn(0, 5))
        }
    }

    fun isAutoSortEnabled(context: Context): Boolean =
        prefs(context)
            .safeBoolean(KEY_AUTO_SORT, false)

    fun setAutoSortEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit {
            putBoolean(KEY_AUTO_SORT, enabled)
        }
    }

    fun isSmallFirstEnabled(context: Context): Boolean =
        prefs(context)
            .safeBoolean(KEY_SMALL_FIRST, false)

    fun setSmallFirstEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit {
            putBoolean(KEY_SMALL_FIRST, enabled)
        }
    }

    fun isDeletePartialOnCancel(context: Context): Boolean =
        prefs(context)
            .safeBoolean(KEY_DELETE_PARTIAL_ON_CANCEL, false)

    fun setDeletePartialOnCancel(context: Context, enabled: Boolean) {
        prefs(context).edit {
            putBoolean(KEY_DELETE_PARTIAL_ON_CANCEL, enabled)
        }
    }


    fun serverPort(context: Context): Int =
        prefs(context)
            .safeInt(KEY_SERVER_PORT, DEFAULT_PORT).coerceIn(1024, 65535)

    fun setServerPort(context: Context, value: Int) {
        prefs(context).edit {
            putInt(KEY_SERVER_PORT, value.coerceIn(1024, 65535))
        }
    }

    fun segmentCount(context: Context): Int =
        prefs(context)
            .safeInt(KEY_SEGMENTS, 4).coerceIn(1, 8)

    fun setSegmentCount(context: Context, value: Int) {
        prefs(context).edit {
            putInt(KEY_SEGMENTS, value.coerceIn(1, 8))
        }
    }

    fun getConnectTimeoutSec(context: Context): Int =
        prefs(context)
            // Nilai lama/korup (0/hiperbesar) tanpa clamp membuat connect
            // langsung gagal atau menggantung: fail-closed ke rentang valid.
            .safeInt(KEY_CONNECT_TIMEOUT_SEC, 15).coerceIn(5, 120)

    fun setConnectTimeoutSec(context: Context, sec: Int) {
        prefs(context).edit {
            putInt(KEY_CONNECT_TIMEOUT_SEC, sec.coerceIn(5, 120))
        }
    }

    fun getReadTimeoutSec(context: Context): Int =
        prefs(context)
            .safeInt(KEY_READ_TIMEOUT_SEC, 30).coerceIn(10, 300)

    fun setReadTimeoutSec(context: Context, sec: Int) {
        prefs(context).edit {
            putInt(KEY_READ_TIMEOUT_SEC, sec.coerceIn(10, 300))
        }
    }

    /** Terakhir kali thumbnail cache dibersihkan otomatis (0 = belum pernah). */
    fun lastThumbCleanup(context: Context): Long =
        prefs(context)
            .safeLong(KEY_THUMB_CLEANUP_LAST, 0L)

    fun setThumbCleanupDone(context: Context, timeMs: Long) {
        prefs(context)
            .edit { putLong(KEY_THUMB_CLEANUP_LAST, timeMs) }
    }

    /** Kursor indeks cleanup thumbs (issue #2770): posisi
     *  enumerasi berikutnya agar cleanup satu lintasan tanpa
     *  lintasan hitung seluruh folder. */
    fun thumbCleanupCursor(context: Context): Int =
        // Kursor raksasa warisan dibatasi (issue #2917):
        // lintasan pertama tak melewati semua entri hanya
        // untuk membungkus di siklus yang sama.
        prefs(context).safeInt(KEY_THUMB_CLEANUP_CURSOR, 0)
            .coerceIn(0, MAX_THUMB_CLEANUP_CURSOR)

    fun setThumbCleanupCursor(context: Context, cursor: Int) {
        val coerced = cursor.coerceIn(0, MAX_THUMB_CLEANUP_CURSOR)
        // Kursor tak berubah tak perlu fsync commit (issue
        // #2957): cleanup yang berhenti di titik yang sama
        // dulu membayar commit() tiap run.
        if (thumbCleanupCursor(context) == coerced) return
        // commit(), bukan apply() (issue #2917): kematian
        // proses sesudah cleanup tak boleh mengulang jendela
        // yang sama karena kursor belum tertulis ke disk.
        prefs(context).edit()
            .putInt(KEY_THUMB_CLEANUP_CURSOR, coerced)
            .commit()
    }

    /** Streak kegagalan enumerasi cleanup thumbs nol-progres
     *  beruntun (issue #2957), persisten agar kegagalan
     *  deterministik yang sama lintas restart tetap terhitung. */
    fun thumbCleanupFailureStreak(context: Context): Int =
        prefs(context).safeInt(KEY_THUMB_CLEANUP_FAILURES, 0)
            .coerceIn(0, 1000)

    fun setThumbCleanupFailureStreak(context: Context, streak: Int) {
        val coerced = streak.coerceIn(0, 1000)
        if (thumbCleanupFailureStreak(context) == coerced) return
        prefs(context).edit()
            .putInt(KEY_THUMB_CLEANUP_FAILURES, coerced)
            .commit()
    }

    /** Bersihkan User-Agent kustom (issue #2913, murni):
     *  karakter kontrol termasuk CR/LF dibuang — tempelan
     *  multi-baris dulu membuat setRequestProperty melempar
     *  pada semua unduhan atau menyuntikkan header tambahan.
     *  Non-ASCII juga dibuang (issue #2963): implementasi
     *  header platform menolak nilai di atas ASCII terlihat
     *  dengan kelas kegagalan yang sama, dan membuangnya
     *  sebelum plafon mencegah take() membelah pasangan
     *  surrogate. Plafon diterapkan sesudah pembersihan. */
    internal fun sanitizeUserAgent(value: String): String =
        value.replace(Regex("\\r\\n|\\r|\\n"), " ")
            .filter { it.code in 32..126 }
            .trim()
            .take(MAX_USER_AGENT_LENGTH)

    fun getUserAgent(context: Context): String =
        // Nilai warisan yang tersimpan sebelum cap (issue
        // #1973) dan pembersihan CRLF ikut dibersihkan saat
        // dibaca, supaya engine tak pernah memakai header
        // berbahaya walau belum disimpan ulang.
        sanitizeUserAgent(
            prefs(context).safeString(KEY_USER_AGENT, "").orEmpty()
        )

    fun setUserAgent(context: Context, value: String) {
        prefs(context).edit {
            putString(KEY_USER_AGENT, sanitizeUserAgent(value))
        }
    }

    /** Folder yang disertakan di galeri (path absolut, e.g. "/storage/emulated/0/DCIM/Camera").
     *  String kosong = semua folder (default). Disimpan sebagai baris per folder.
     *  Baca lewat cleanFolderList (issue #2016) supaya duplikat warisan
     *  (tersimpan sebelum #1933, termasuk varian kapital di volume
     *  FAT/exFAT) sembuh saat dibaca, tanpa menunggu Simpan berikutnya. */
    fun getGalleryFolders(context: Context): List<String> =
        cachedCleanFolderList(
            KEY_GALLERY_FOLDERS,
            prefs(context).safeString(KEY_GALLERY_FOLDERS, null)
        )

    fun setGalleryFolders(context: Context, folders: List<String>) {
        prefs(context).edit {
            putString(
                KEY_GALLERY_FOLDERS,
                mergeFolderOverflow(
                    folders,
                    storedFolderEntries(context, KEY_GALLERY_FOLDERS)
                ).joinToString("\n")
            )
        }
    }

    /** Entri baris MediaStore yang sedang IS_PENDING=1 milik aplikasi ini,
     *  format per baris "uri|epochMs" (issue #734): dicatat oleh
     *  FileSaver.saveToMediaStore saat insert dan dibuang saat baris
     *  diterbitkan/dihapus, agar baris yatim akibat proses mati di tengah
     *  tulis bisa disapu persis milik sendiri — baris aplikasi lain tak
     *  pernah ditebak dari isi koleksi. */
    fun pendingMediaStoreRowEntries(context: Context): List<String> =
        prefs(context).safeString(KEY_PENDING_MEDIASTORE_ROWS, null)
            ?.split("\n")?.map { it.trim() }?.filter { it.isNotEmpty() }
            ?: emptyList()

    /** Kunci catatan klaim yang commit terakhirnya gagal (issue
     *  #2682), dijaga prefsLock: memori prefs sudah memuat nilai
     *  baru tetapi disk masih nilai lama, jadi catatan bisa
     *  hilang (note) atau bangkit lagi (forget) sesudah proses
     *  mati. Kunci kotor dicoba commit ulang pada operasi klaim
     *  berikutnya dan pada sapuan berkala -- disk yang sempat
     *  penuh kerap lega lagi sesudah bersih-bersih, dan commit
     *  ulang nilai memori terkini mempersist keadaan terakhir
     *  apa adanya. */
    private val dirtyClaimKeys = mutableSetOf<String>()

    /** Cap percobaan commit terakhir per kunci kotor (issue
     *  #2750), dijaga prefsLock: coba-ulang tanpa backoff membuat
     *  tiap operasi klaim -- termasuk segarkan catatan pending per
     *  potong tulis -- membayar fsync prefs yang gagal, persis
     *  saat disk penuh. */
    private val dirtyClaimLastAttemptMs = mutableMapOf<String, Long>()

    /** Coba commit ulang kunci klaim kotor; pemanggil wajib
     *  memegang prefsLock. Gagal lagi = tetap kotor, tanpa log
     *  berulang (kegagalan pertama sudah berjejak). Percobaan
     *  berikutnya per kunci menunggu backoff
     *  [DIRTY_CLAIM_RETRY_BACKOFF_MS] (issue #2750). */
    private fun retryDirtyClaimCommitsLocked(context: Context) {
        if (dirtyClaimKeys.isEmpty()) return
        val now = System.currentTimeMillis()
        for (key in dirtyClaimKeys.toList()) {
            if (!dirtyClaimRetryDue(dirtyClaimLastAttemptMs[key] ?: 0L, now)) {
                continue
            }
            dirtyClaimLastAttemptMs[key] = now
            val editor = prefs(context).edit()
            editor.putString(key, prefs(context).safeString(key, null))
            if (editor.commit()) {
                dirtyClaimKeys.remove(key)
                dirtyClaimLastAttemptMs.remove(key)
            }
        }
    }

    /** Titik coba-ulang berkala untuk kunci klaim kotor (issue
     *  #2682), dipanggil sapuan yatim FileSaver. */
    fun retryPendingClaimCommits(context: Context) {
        synchronized(prefsLock) { retryDirtyClaimCommitsLocked(context) }
    }

    /** Commit catatan klaim/hibah dengan hasil diperiksa (issue
     *  #2627): pola edit(commit = true) membuang Boolean hasil
     *  commit, sehingga kegagalan tulis (disk penuh -- persis
     *  keadaan pemicu sapuan low-storage) tak terdeteksi pemanggil
     *  dan yatim hasil kematian proses tak pernah tersapu karena
     *  tak tercatat. Gagal = jejak diagnostik di log server +
     *  false ke pemanggil + kunci ditandai kotor untuk coba ulang
     *  (issue #2682), sejajar pola secret di berkas ini. Pemanggil
     *  wajib memegang prefsLock. */
    private fun commitClaimNote(
        editor: SharedPreferences.Editor,
        label: String,
        key: String
    ): Boolean {
        if (editor.commit()) {
            dirtyClaimKeys.remove(key)
            dirtyClaimLastAttemptMs.remove(key)
            return true
        }
        val wasDirty = key in dirtyClaimKeys
        dirtyClaimKeys.add(key)
        dirtyClaimLastAttemptMs[key] = System.currentTimeMillis()
        // Log hanya kegagalan pertama per kunci (issue #2750):
        // kegagalan berikutnya selama kunci masih kotor dulu
        // membanjiri log realtime per potong tulis saat disk penuh.
        if (shouldLogClaimCommitFailure(wasDirty)) {
            com.tasirin.httpdownloadmanager.App.logEvent(
                "STORAGE claim note commit failed: $label"
            )
        }
        return false
    }

    fun notePendingMediaStoreRow(context: Context, uri: String): Boolean {
        // Seluruh baca-ubah-tulis di dalam prefsLock (issue #751, pola
        // setSectionCollapsed #690): dua terbitan MediaStore paralel bisa
        // saling menimpa hasil suntingan — catatan baris pending hilang
        // (yatim tak tersapu) atau yang sudah dilupakan bangkit lagi.
        return synchronized(prefsLock) {
            retryDirtyClaimCommitsLocked(context)
            // Entri yang sudah ada DITIMPA cap waktunya, bukan dipertahankan
            // (issue #745): umur sapuan harus mengukur aktivitas tulis
            // terakhir, bukan insert pertama — penulis yang masih aktif
            // menyegarkan catatan ini berkala lewat aliran tulisnya.
            val kept = pruneStaleClaimEntries(
                pendingMediaStoreRowEntries(context)
                    .filterNot { it.substringBeforeLast('|') == uri },
                System.currentTimeMillis(), MAX_FINAL_AND_PENDING_CLAIMS
            )
            val entry = uri + "|" + System.currentTimeMillis()
            // Commit sinkron (issue #2574): catatan klaim ini ada
            // untuk menyapu yatim sesudah proses mati di tengah
            // tulis -- apply() yang belum flush kalah oleh kematian
            // proses yang justru ingin ditangani catatan ini.
            val editor = prefs(context).edit()
            editor.putString(
                KEY_PENDING_MEDIASTORE_ROWS, (kept + entry).joinToString("\n")
            )
            commitClaimNote(
                editor, "pending MediaStore row", KEY_PENDING_MEDIASTORE_ROWS
            )
        }
    }

    fun forgetPendingMediaStoreRow(context: Context, uri: String): Boolean {
        return synchronized(prefsLock) {
            retryDirtyClaimCommitsLocked(context)
            val entries = pendingMediaStoreRowEntries(context)
            val kept = entries.filterNot { it.substringBeforeLast('|') == uri }
            if (kept.size == entries.size) {
                return@synchronized KEY_PENDING_MEDIASTORE_ROWS !in dirtyClaimKeys
            }
            // Commit sinkron (issue #2621): catatan klaim kini
            // dijamin mendarat (#2574), jadi penghapusannya wajib
            // sama-sama sinkron -- apply() yang belum flush kalah
            // oleh kematian proses sesudah publish dan menghidupkan
            // kembali klaim atas berkas final yang sudah terbit,
            // yang lalu dihapus sapuan yatim sebagai staging basi.
            // Hasil commit diperiksa (issue #2682): gagal = kunci
            // kotor dicoba ulang, bukan bangkit diam-diam.
            val editor = prefs(context).edit()
            editor.putString(
                KEY_PENDING_MEDIASTORE_ROWS, kept.joinToString("\n")
            )
            commitClaimNote(
                editor, "forget pending MediaStore row",
                KEY_PENDING_MEDIASTORE_ROWS
            )
        }
    }

    /** Catatan klaim nama final berkas polos (issue #749), format per
     *  baris "path|epochMs" — pasangan pola catatan baris pending
     *  MediaStore di atas: dicatat FileSaver.writePlainFileStaged saat
     *  klaim dibuat dan dilupakan saat klaim terbit/gagal, agar klaim
     *  0 byte yatim akibat proses mati di tengah tulis bisa disapu
     *  persis milik sendiri oleh sweepStaleFinalClaims. Baca-ubah-tulis
     *  di dalam prefsLock sejak lahir (pelajaran issue #751). */
    fun finalClaimEntries(context: Context): List<String> =
        prefs(context).safeString(KEY_PENDING_FINAL_CLAIMS, null)
            ?.split("\n")?.map { it.trim() }?.filter { it.isNotEmpty() }
            ?: emptyList()

    /** Bentuk entri klaim final berjangkar ter-encode (issue
     *  #2540, pola staging #2439): "u:<len>:<indukTerencode>|
     *  <pathTerencode>|<epochMs>". URL-encode membuat path/induk
     *  ber-newline (folder ext4) tak memecah format per-baris
     *  catatan; awalan panjang induk terencode tetap membuat
     *  pemisahan persis. Entri warisan berjangkar mentah
     *  ("<len>:<induk>|<path>|<epochMs>") dan tanpa jangkar
     *  ("path|epochMs") tetap terurai di pembaca di bawah. */
    internal fun makeFinalClaimEntry(path: String, parentCanon: String, epochMs: Long): String {
        val encParent = java.net.URLEncoder.encode(parentCanon, "UTF-8")
        val encPath = java.net.URLEncoder.encode(path, "UTF-8")
        return "u:" + encParent.length + ":" + encParent + "|" +
            encPath + "|" + epochMs
    }

    private fun decodeFinalClaimPart(raw: String): String =
        runCatching { java.net.URLDecoder.decode(raw, "UTF-8") }
            .getOrDefault(raw)

    /** Pasangan (path, jangkar induk) dari entri klaim final,
     *  bentuk ter-encode maupun warisan. */
    private fun parseFinalClaimEntry(entry: String): Pair<String, String?> {
        val rest = entry.substringBeforeLast('|')
        val encoded = rest.startsWith("u:")
        val body = if (encoded) rest.substring(2) else rest
        val colon = body.indexOf(':')
        if (colon > 0) {
            val len = body.substring(0, colon).toIntOrNull()
            // Panjang induk korup dinilai tanpa penjumlahan yang
            // bisa meluber (issue #3064): len raksasa/negatif dari
            // entri rusak dulu membuat indeks negatif dan
            // melempar, menggagalkan semua operasi klaim final.
            if (len != null && len >= 0 &&
                len < body.length - colon - 1 &&
                body[colon + 1 + len] == '|'
            ) {
                val parent = body.substring(colon + 1, colon + 1 + len)
                val path = body.substring(colon + 2 + len)
                return if (encoded) {
                    decodeFinalClaimPart(path) to decodeFinalClaimPart(parent)
                } else {
                    path to parent
                }
            }
        }
        return rest to null
    }

    /** Path dari entri klaim final, bentuk baru maupun warisan. */
    internal fun finalClaimPathOf(entry: String): String =
        parseFinalClaimEntry(entry).first

    /** Jangkar kanonikal induk dari entri klaim final; null untuk
     *  entri warisan tanpa jangkar (issue #2290). */
    internal fun finalClaimParentCanonOf(entry: String): String? =
        parseFinalClaimEntry(entry).second

    fun noteFinalClaim(context: Context, path: String, parentCanon: String): Boolean {
        return synchronized(prefsLock) {
            retryDirtyClaimCommitsLocked(context)
            val kept = pruneStaleClaimEntries(
                finalClaimEntries(context)
                    .filterNot { finalClaimPathOf(it) == path },
                System.currentTimeMillis(), MAX_FINAL_AND_PENDING_CLAIMS
            )
            val entry = makeFinalClaimEntry(path, parentCanon, System.currentTimeMillis())
            // Commit sinkron (issue #2574): catatan klaim ini ada
            // untuk menyapu yatim sesudah proses mati di tengah
            // tulis -- apply() yang belum flush kalah oleh kematian
            // proses yang justru ingin ditangani catatan ini.
            val editor = prefs(context).edit()
            editor.putString(
                KEY_PENDING_FINAL_CLAIMS, (kept + entry).joinToString("\n")
            )
            commitClaimNote(
                editor, "final claim", KEY_PENDING_FINAL_CLAIMS
            )
        }
    }

    fun forgetFinalClaim(context: Context, path: String): Boolean {
        return synchronized(prefsLock) {
            retryDirtyClaimCommitsLocked(context)
            val entries = finalClaimEntries(context)
            val kept = entries.filterNot { finalClaimPathOf(it) == path }
            if (kept.size == entries.size) {
                return@synchronized KEY_PENDING_FINAL_CLAIMS !in dirtyClaimKeys
            }
            // Commit sinkron (issue #2621): catatan klaim kini
            // dijamin mendarat (#2574), jadi penghapusannya wajib
            // sama-sama sinkron -- apply() yang belum flush kalah
            // oleh kematian proses sesudah publish dan menghidupkan
            // kembali klaim atas berkas final yang sudah terbit,
            // yang lalu dihapus sapuan yatim sebagai staging basi.
            val editor = prefs(context).edit()
            editor.putString(
                KEY_PENDING_FINAL_CLAIMS, kept.joinToString("\n")
            )
            commitClaimNote(
                editor, "forget final claim",
                KEY_PENDING_FINAL_CLAIMS
            )
        }
    }

    /** Catatan klaim staging publish eksternal (issue #1682), format
     *  per baris "kunci|epochMs" — pola yang sama seperti klaim nama
     *  final di atas. Kunci = path absolut staging File (folder
     *  berkas polos) atau "uriPohon|nama.part" (SAF, bentuk yang sama
     *  seperti kunci in-flight stageIntoDoc). Dicatat FileSaver saat
     *  staging dibuat (publishFileIntoDir, writePlainFileStaged,
     *  stageIntoDoc) dan dilupakan saat staging hilang (rename sukses
     *  / dibuang / tersapu), agar sapuan folder luar hanya menghapus
     *  staging yang kuncinya TERCATAT: berkas .part asing (mis. partial
     *  browser) yang kebetulan bernama sama dengan item dikenal tidak
     *  pernah tercatat, sehingga tidak lagi ikut terhapus. */
    fun externalStagingClaimEntries(context: Context): List<String> =
        prefs(context).safeString(KEY_EXTERNAL_STAGING_CLAIMS, null)
            ?.split("\n")?.map { it.trim() }?.filter { it.isNotEmpty() }
            ?: emptyList()

    fun noteExternalStagingClaim(context: Context, key: String): Boolean {
        return synchronized(prefsLock) {
            retryDirtyClaimCommitsLocked(context)
            val existing = externalStagingClaimEntries(context)
            // Klaim sama yang masih segar tak ditulis ulang (issue
            // #2439): partialFile() memanggil ini per segmen/attempt
            // dan dulu tiap panggilan membaca-ubah-menulis seluruh
            // daftar klaim. Segarkan hanya bila stempelnya sudah
            // melewati separuh ambang sapuan, agar perlindungan
            // unduhan panjang tetap hidup tanpa tulis berulang.
            val nowMs = System.currentTimeMillis()
            val fresh = existing.any { entry ->
                stagingClaimKey(entry) == key &&
                    nowMs - (entry.substringAfterLast('|', "").toLongOrNull() ?: 0L) <
                    EXTERNAL_STAGING_MIN_AGE_MS / 2
            }
            // Klaim segar yang sudah tercatat = sukses tanpa tulis,
            // kecuali kunci masih kotor (issue #2682): tercatat di
            // memori saja bukan vonis sukses ke pemanggil kritis.
            if (fresh) {
                return@synchronized KEY_EXTERNAL_STAGING_CLAIMS !in dirtyClaimKeys
            }
            var kept = existing.filterNot { stagingClaimKey(it) == key }
            if (kept.size >=
                MAX_EXTERNAL_STAGING_CLAIMS * CLAIM_HARD_CAP_MULTIPLIER
            ) {
                // Klaim atas berkas yang sudah hilang dibuang
                // lebih dulu (issue #3009): plafon keras dulu
                // mengorbankan klaim tertua yang berkasnya
                // masih ada, membuatnya yatim permanen, padahal
                // klaim mati bisa dibuang tanpa risiko.
                kept = dropMissingFileClaimEntries(
                    kept,
                    MAX_EXTERNAL_STAGING_CLAIMS *
                        CLAIM_HARD_CAP_MULTIPLIER
                ) { File(it).exists() }
            }
            if (kept.size >= MAX_EXTERNAL_STAGING_CLAIMS) {
                // Pangkas HANYA entri basi (issue #1778): takeLast lama
                // membuang klaim SEGAR diam-diam saat daftar penuh —
                // staging yang masih hidup lalu hilang perlindungannya
                // dan bisa disapu sebagai yatim. Ambang sama dengan
                // ambang pangkas plafon (issue #2815, 30 hari --
                // BUKAN ambang sapuan 2 jam: klaim aktif publish/
                // unduhan panjang berumur >2 jam masih hidup).
                // Bila semua entri belum melewati ambang itu,
                // daftar DIBIARKAN melewati cap — klaim segar tak boleh
                // dikorbankan demi batas administratif.
                kept = pruneStaleClaimEntries(
                    kept, System.currentTimeMillis(),
                    MAX_EXTERNAL_STAGING_CLAIMS
                )
            }
            val entry = stagingClaimEntry(key, System.currentTimeMillis())
            // Commit sinkron (issue #2574): catatan klaim ini ada
            // untuk menyapu yatim sesudah proses mati di tengah
            // tulis -- apply() yang belum flush kalah oleh kematian
            // proses yang justru ingin ditangani catatan ini.
            val editor = prefs(context).edit()
            editor.putString(
                KEY_EXTERNAL_STAGING_CLAIMS, (kept + entry).joinToString("\n")
            )
            commitClaimNote(
                editor, "external staging claim", KEY_EXTERNAL_STAGING_CLAIMS
            )
        }
    }

    fun forgetExternalStagingClaim(context: Context, key: String): Boolean {
        return synchronized(prefsLock) {
            retryDirtyClaimCommitsLocked(context)
            val entries = externalStagingClaimEntries(context)
            val kept = entries.filterNot { stagingClaimKey(it) == key }
            if (kept.size == entries.size) {
                return@synchronized KEY_EXTERNAL_STAGING_CLAIMS !in dirtyClaimKeys
            }
            // Commit sinkron (issue #2621): catatan klaim kini
            // dijamin mendarat (#2574), jadi penghapusannya wajib
            // sama-sama sinkron -- apply() yang belum flush kalah
            // oleh kematian proses sesudah publish dan menghidupkan
            // kembali klaim atas berkas final yang sudah terbit,
            // yang lalu dihapus sapuan yatim sebagai staging basi.
            val editor = prefs(context).edit()
            editor.putString(
                KEY_EXTERNAL_STAGING_CLAIMS, kept.joinToString("\n")
            )
            commitClaimNote(
                editor, "forget external staging claim",
                KEY_EXTERNAL_STAGING_CLAIMS
            )
        }
    }

    /** Lupakan banyak klaim staging sekaligus dalam satu commit
     *  (issue #2750), persis ENTRI snapshot sapuan (issue #2813):
     *  klaim BARU senama yang dicatat selama sapuan berjalan
     *  ber-cap waktu beda sehingga tak ikut terhapus batch ini.
     *  Sapuan dulu memanggil forget per entri --
     *  tiap entri menulis ulang seluruh daftar + fsync, kuadratik
     *  terhadap jumlah entri basi dan membanjiri I/O saat disk
     *  penuh. Proses mati sebelum batch ini mendarat aman: klaim
     *  menetap dan sapuan berikutnya menilai ulang berkas yang
     *  sudah hilang. */
    fun forgetExternalStagingClaimEntries(
        context: Context,
        dropEntries: Collection<String>
    ): Boolean {
        if (dropEntries.isEmpty()) return true
        return synchronized(prefsLock) {
            retryDirtyClaimCommitsLocked(context)
            val entries = externalStagingClaimEntries(context)
            val kept = filterForgottenClaimEntries(entries, dropEntries)
            if (kept.size == entries.size) {
                return@synchronized KEY_EXTERNAL_STAGING_CLAIMS !in dirtyClaimKeys
            }
            val editor = prefs(context).edit()
            editor.putString(
                KEY_EXTERNAL_STAGING_CLAIMS, kept.joinToString("\n")
            )
            commitClaimNote(
                editor, "forget external staging claims",
                KEY_EXTERNAL_STAGING_CLAIMS
            )
        }
    }

    /** Pasangan batch [forgetFinalClaim] untuk sapuan (issue
     *  #2750): satu commit untuk semua entri basi. */
    fun forgetFinalClaimEntries(
        context: Context,
        dropEntries: Collection<String>
    ): Boolean {
        if (dropEntries.isEmpty()) return true
        return synchronized(prefsLock) {
            retryDirtyClaimCommitsLocked(context)
            val entries = finalClaimEntries(context)
            val kept = filterForgottenClaimEntries(entries, dropEntries)
            if (kept.size == entries.size) {
                return@synchronized KEY_PENDING_FINAL_CLAIMS !in dirtyClaimKeys
            }
            val editor = prefs(context).edit()
            editor.putString(
                KEY_PENDING_FINAL_CLAIMS, kept.joinToString("\n")
            )
            commitClaimNote(
                editor, "forget final claims", KEY_PENDING_FINAL_CLAIMS
            )
        }
    }

    /** Pasangan batch [forgetPendingMediaStoreRow] untuk sapuan
     *  (issue #2750): satu commit untuk semua baris basi. */
    fun forgetPendingMediaStoreRowEntries(
        context: Context,
        dropEntries: Collection<String>
    ): Boolean {
        if (dropEntries.isEmpty()) return true
        return synchronized(prefsLock) {
            retryDirtyClaimCommitsLocked(context)
            val entries = pendingMediaStoreRowEntries(context)
            val kept = filterForgottenClaimEntries(entries, dropEntries)
            if (kept.size == entries.size) {
                return@synchronized KEY_PENDING_MEDIASTORE_ROWS !in dirtyClaimKeys
            }
            val editor = prefs(context).edit()
            editor.putString(
                KEY_PENDING_MEDIASTORE_ROWS, kept.joinToString("\n")
            )
            commitClaimNote(
                editor, "forget pending MediaStore rows",
                KEY_PENDING_MEDIASTORE_ROWS
            )
        }
    }

    /** Catatan hibah SAF yang baru diambil, format "uri|epochMs"
     *  (issue #2531): dicatat SEBELUM takePersistableUriPermission
     *  agar sapuan prune yang balapan tak melepas hibah yang
     *  foldernya belum tersimpan (picker Extra belum di-Simpan /
     *  tujuan move belum diterapkan). Ditulis commit() sinkron —
     *  apply() yang belum flush kalah balapan dengan prune di
     *  thread lain/proses mati. Entri basi (>7 hari) dipangkas
     *  saat mencatat. */
    fun noteRecentSafGrant(context: Context, uri: String): Boolean {
        return synchronized(prefsLock) {
            retryDirtyClaimCommitsLocked(context)
            val now = System.currentTimeMillis()
            val noted = recentSafGrantEntries(context).filter { entry ->
                val notedAt =
                    entry.substringAfterLast('|', "").toLongOrNull() ?: 0L
                entry.substringBeforeLast('|') != uri &&
                    // Cap masa depan jauh tak abadi (issue #2895).
                    notedAt <= now + CLAIM_FUTURE_SKEW_MS &&
                    now - notedAt < 7L * 24 * 60 * 60 * 1000
            }
            // Plafon jumlah (issue #2895): dulu hanya prune umur,
            // jadi daftar hibah bisa tumbuh tanpa batas dalam 7 hari.
            val kept = capClaimEntries(
                noted, MAX_RECENT_SAF_GRANTS - 1, now
            )
            val editor = prefs(context).edit()
            editor.putString(
                KEY_RECENT_SAF_GRANTS,
                (kept + "$uri|$now").joinToString("\n")
            )
            commitClaimNote(
                editor, "recent SAF grant", KEY_RECENT_SAF_GRANTS
            )
        }
    }

    fun recentSafGrantEntries(context: Context): List<String> =
        prefs(context).safeString(KEY_RECENT_SAF_GRANTS, null)
            ?.split("\n")?.map { it.trim() }?.filter { it.isNotEmpty() }
            ?: emptyList()

    /** Stempel catatan hibah [uri], atau null bila tak tercatat. */
    fun recentSafGrantNotedAt(context: Context, uri: String): Long? =
        recentSafGrantEntries(context)
            .lastOrNull { it.substringBeforeLast('|') == uri }
            ?.substringAfterLast('|', "")?.toLongOrNull()

    /** Bandingkan dua string tanpa short-circuit (constant-time). */
    internal fun constantEquals(a: String, b: String): Boolean =
        MessageDigest.isEqual(
            a.toByteArray(Charsets.UTF_8),
            b.toByteArray(Charsets.UTF_8)
        )
}

/** Backoff coba-ulang commit kunci klaim kotor (issue #2750). */
internal const val DIRTY_CLAIM_RETRY_BACKOFF_MS = 60_000L

/** Coba-ulang commit kunci kotor sudah jatuh tempo (issue #2750):
 *  belum pernah dicoba, atau backoff sejak percobaan terakhir
 *  sudah lewat. Jam yang mundur tak membuat coba-ulang banjir.
 *  Murni agar bisa di-unit-test. */
internal fun dirtyClaimRetryDue(lastAttemptMs: Long, nowMs: Long): Boolean =
    lastAttemptMs <= 0L ||
        nowMs - lastAttemptMs >= DIRTY_CLAIM_RETRY_BACKOFF_MS

/** Kegagalan commit catatan klaim layak berjejak log (issue
 *  #2750): hanya kegagalan pertama per kunci; berikutnya selama
 *  kunci masih kotor senyap agar log tak banjir saat disk penuh.
 *  Murni agar bisa di-unit-test. */
internal fun shouldLogClaimCommitFailure(wasDirty: Boolean): Boolean =
    !wasDirty

/** Umur minimum entri klaim boleh dipangkas plafon (issue
 *  #2815): jauh di atas ambang sapuan 2 jam karena klaim final
 *  publish salinan raksasa, baris pending penulis macet, dan
 *  klaim .part unduhan panjang dicatat sekali lalu tetap aktif
 *  berjam-jam -- memangkasnya hanya karena >2 jam menghilangkan
 *  catatan yang masih hidup. Sapuan berkala tetap melupakan
 *  yatim sungguhan jauh sebelum ambang ini; plafon hanya
 *  pengaman kebocoran permanen. */
internal const val CLAIM_PRUNE_MIN_AGE_MS =
    30L * 24 * 60 * 60 * 1000

/** Toleransi cap waktu masa depan entri klaim (issue #2895):
 *  beda jam wajar ditoleransi, cap jauh di masa depan dinilai
 *  rusak dan dipangkas saat plafon tercapai -- dulu selisih
 *  negatif selalu di bawah ambang umur sehingga entri seperti
 *  itu praktis abadi. */
internal const val CLAIM_FUTURE_SKEW_MS = 24L * 60 * 60 * 1000

/** Pengali plafon keras daftar klaim (issue #2895): di atas
 *  plafon lunak entri segar tetap dilindungi, tetapi daftar tak
 *  boleh tumbuh tanpa batas -- melewati plafon keras, entri
 *  tertua yang dikorbankan. */
internal const val CLAIM_HARD_CAP_MULTIPLIER = 4

/** Pangkas entri klaim basi saat plafon tercapai (issue #2754):
 *  di bawah plafon daftar utuh; mencapai plafon, hanya entri yang
 *  cap waktunya (segmen sesudah '|' terakhir) sudah melewati
 *  [CLAIM_PRUNE_MIN_AGE_MS] yang dibuang -- entri yang mungkin
 *  masih aktif tak pernah dikorbankan demi batas administratif,
 *  daftar boleh melewati plafon. Cap waktu tak terbaca dinilai
 *  basi. Murni agar bisa di-unit-test. */
internal fun pruneStaleClaimEntries(
    entries: List<String>,
    nowMs: Long,
    cap: Int
): List<String> {
    if (entries.size < cap) return entries
    val kept = entries.filter { entry ->
        val notedAt = entry.substringAfterLast('|', "").toLongOrNull() ?: 0L
        notedAt <= nowMs + CLAIM_FUTURE_SKEW_MS &&
            nowMs - notedAt < CLAIM_PRUNE_MIN_AGE_MS
    }
    return capClaimEntries(kept, cap * CLAIM_HARD_CAP_MULTIPLIER, nowMs)
}

/** Plafon keras daftar klaim (issue #2895): pertahankan
 *  [hardCap] entri bercap waktu terbaru, urutan asli daftar
 *  dipertahankan; sisanya (tertua) dibuang. Cap masa depan
 *  tak memenangkan peringkat (issue #2952/#2981): melewati
 *  toleransi skew ia berperingkat terbawah, di dalam
 *  toleransi ia di bawah SEMUA cap nyata (dijepit ke [nowMs]
 *  sebelumnya membuatnya berperingkat tertinggi dan
 *  sekelompoknya mengusir klaim aktif sungguhan di plafon).
 *  Murni; ekspektasi dibuktikan port Python 1:1. */
/** Buang entri klaim berkas polos yang berkasnya sudah
 *  hilang, hanya saat daftar mencapai plafon keras (issue
 *  #3009/#3028, murni): kunci dinilai lewat stagingClaimKey
 *  agar bentuk produksi ter-encode "u:" ikut terbaca --
 *  memotong entri mentah membuat kuncinya tak pernah berawalan
 *  "/" sehingga klaim mati bentuk itu tak pernah dibuang dan
 *  plafon tetap mengorbankan klaim hidup. Kunci URI SAF dan
 *  entri di bawah plafon utuh. Tepat di plafon ikut
 *  dibersihkan: entri baru yang akan ditambah pemanggil
 *  membuatnya melewati plafon. */
internal fun dropMissingFileClaimEntries(
    entries: List<String>,
    hardCap: Int,
    fileExists: (String) -> Boolean
): List<String> {
    if (entries.size < hardCap) return entries
    return entries.filter { entry ->
        val key = stagingClaimKey(entry)
        !key.startsWith("/") || fileExists(key)
    }
}

internal fun capClaimEntries(
    entries: List<String>,
    hardCap: Int,
    nowMs: Long
): List<String> {
    if (hardCap <= 0 || entries.size <= hardCap) return entries
    // Kelas peringkat: cap nyata > masa depan dalam skew >
    // masa depan jauh; di dalam kelas, cap terbaru menang.
    fun rankClass(index: Int): Int {
        val notedAt =
            entries[index].substringAfterLast('|', "").toLongOrNull() ?: 0L
        return when {
            notedAt > nowMs + CLAIM_FUTURE_SKEW_MS -> 0
            notedAt > nowMs -> 1
            else -> 2
        }
    }
    fun rank(index: Int): Long {
        val notedAt =
            entries[index].substringAfterLast('|', "").toLongOrNull() ?: 0L
        return minOf(notedAt, nowMs)
    }
    val keepIndices = entries.indices
        .sortedWith(
            compareByDescending<Int> { rankClass(it) }
                .thenByDescending { rank(it) }
                .thenByDescending { it }
        )
        .take(hardCap).toSet()
    return entries.filterIndexed { index, _ -> index in keepIndices }
}

/** Saring entri klaim yang dilupakan batch sapuan (issue #2813):
 *  hanya entri PERSIS snapshot awal sapuan yang dibuang; entri
 *  senama ber-cap waktu baru (klaim segar selama sapuan) selamat.
 *  Murni agar bisa di-unit-test. */
internal fun filterForgottenClaimEntries(
    entries: List<String>,
    dropEntries: Collection<String>
): List<String> {
    val drop = dropEntries.toSet()
    return entries.filterNot { it in drop }
}
