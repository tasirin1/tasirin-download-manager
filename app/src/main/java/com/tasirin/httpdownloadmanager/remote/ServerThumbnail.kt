package com.tasirin.httpdownloadmanager.remote

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import androidx.core.net.toUri
import androidx.documentfile.provider.DocumentFile
import com.tasirin.httpdownloadmanager.util.MediaLibrary
import com.tasirin.httpdownloadmanager.util.dirStillCanonical
import com.tasirin.httpdownloadmanager.util.openNoFollowInput
import com.tasirin.httpdownloadmanager.util.sha256Hex
import com.tasirin.httpdownloadmanager.util.scaleDown
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/** Thumbnail generation & caching — di-extract dari HttpControlServer supaya
 *  file utama tidak terlalu panjang. Semua fungsi menerima [ctx] (app context)
 *  dan lambdas untuk mengecek izin akses file/URI. */

private class ThumbLock {
    val lastUse = AtomicLong(System.currentTimeMillis())

    /** Jumlah pemakai aktif: lock yang sedang menahan decode tidak
     *  boleh dieviksi walau lastUse-nya tua (issue #898). Dinaikkan
     *  oleh thumbLockFor di dalam kunci peta dan diturunkan pemanggil
     *  sesudah blok synchronized selesai. */
    val inUse = AtomicInteger(0)
}

private const val THUMB_FAILURE_TTL_MS = 30L * 60 * 1000

/** TTL cache kegagalan thumbnail untuk kunci TANPA cap isi (issue
 *  #2091): kunci path-saja tak membawa identitas isi, jadi isi yang
 *  berganti sesudah gagal tetap dianggap gagal sampai TTL habis —
 *  30 menit terlalu lama untuk vonis atas isi yang tak dikenal.
 *  5 menit tetap meredam decode ulang tiap scroll galeri untuk video
 *  yang memang korup, tetapi membatasi jendela buta itu. Kunci
 *  bercap (isi dikenal, mtime+ukuran/inode) tetap 30 menit. */
internal const val THUMB_FAILURE_TTL_UNSTAMPED_MS = 5L * 60 * 1000

/** Jumlah thumbnail terbaru yang dipertahankan + umur maksimum
 *  (issue #1599): dipakai cleanupCache saat start dan pruneThumbCache
 *  tiap 5 menit — satu definisi supaya kebijakannya tak menyimpang. */
internal const val THUMB_CACHE_KEEP = 300
internal const val THUMB_CACHE_MAX_AGE_MS = 7L * 24 * 60 * 60 * 1000

/** Berkas thumb yang harus dihapus (issue #1599): di luar [keep]
 *  terbaru atau lebih tua dari [maxAgeMs]. Murni atas pasangan
 *  (berkas, mtime) supaya bisa di-unit-test tanpa Context. */
internal fun thumbPruneVictims(
    files: List<Pair<File, Long>>,
    nowMs: Long,
    keep: Int = THUMB_CACHE_KEEP,
    maxAgeMs: Long = THUMB_CACHE_MAX_AGE_MS
): List<File> {
    val sorted = files.sortedByDescending { it.second }
    return sorted.mapIndexedNotNull { i, (f, modified) ->
        if (i >= keep || nowMs - modified > maxAgeMs) f else null
    }
}

/** Cache kegagalan generate thumbnail per file: video korup / format yang
 *  tidak bisa di-decode tidak perlu dicoba ulang pada tiap request galeri
 *  (sebelumnya tiap scroll memicu MediaMetadataRetriever + tidak ada hasil).
 *  TTL mencegah file rusak "mengunci" thumbnail selamanya bila sudah diperbaiki. */
private val thumbFailures = ConcurrentHashMap<String, Long>()

/** Inode sumber yang menghasilkan thumbnail di slot path-saja (issue #735):
 *  kunci slot itu cuma path, jadi tanpa identitas fisik, thumbnail berkas
 *  lama bisa tersaji untuk berkas BARU di path yang sama selama jendela
 *  bertumbuhnya. Inode stabil selama satu berkas bertumbuh dan selalu
 *  berubah saat berkas diganti (publish rename = inode baru). */
private val thumbSlotInodes = ConcurrentHashMap<String, Long>()

/** Nomor inode berkas sumber untuk raw "f:"; null bila tak bisa dibaca —
 *  pemanggil jatuh ke perilaku lama (sajikan slot apa adanya). */
private fun thumbFileInode(raw: String): Long? = runCatching {
    android.system.Os.stat(raw.substring(2)).st_ino
}.getOrNull()

/** true bila kegagalan thumbnail masih dalam masa TTL (belum perlu dicoba lagi).
 *  Selisih negatif (storedAt di masa depan — jam perangkat mundur sesudah
 *  stempel ditulis) dianggap TIDAK segar (issue #1389): bentuk lama
 *  `now - storedAt < ttl` selalu benar untuk selisih negatif, sehingga
 *  satu stempel masa depan menahan percobaan ulang sampai jam melewati
 *  storedAt + TTL. */
internal fun isThumbFailureFresh(
    storedAt: Long,
    now: Long,
    ttlMs: Long = THUMB_FAILURE_TTL_MS
): Boolean {
    val age = now - storedAt
    return age >= 0 && age < ttlMs
}

/** TTL cache kegagalan untuk satu kunci (issue #2091): kunci bercap
 *  memakai TTL penuh, kunci tanpa cap (identitas isi tak diketahui)
 *  memakai TTL pendek. Murni agar bisa di-unit-test. */
internal fun thumbFailureTtlMs(stamped: Boolean): Long =
    if (stamped) THUMB_FAILURE_TTL_MS else THUMB_FAILURE_TTL_UNSTAMPED_MS

/** Satu lock per media mencegah banyak permintaan thumbnail awal men-decode
 *  video yang sama secara paralel (hemat CPU/RAM di device kelas bawah).
 *  Lock tidak aktif dibuang agar browsing ribuan media tidak menumpuk RAM. */
private val thumbLocks = ConcurrentHashMap<String, ThumbLock>()

private fun thumbLockFor(key: String): ThumbLock {
    val now = System.currentTimeMillis()
    // Eviksi + getOrPut dalam satu lock yang sama: eviksi di luar lock bisa
    // membuang lock yang baru dibuat thread lain sehingga dua thread memegang
    // lock berbeda untuk key sama lalu decode paralel dan menulis cache JPEG
    // yang sama secara interleave (thumbnail korup tersaji permanen).
    return synchronized(thumbLocks) {
        if (thumbLocks.size > 512) {
            // Satu removeIf: buang lock menganggur >10 menit; lock yang
            // sedang dipakai tak pernah dibuang (issue #898) — decode
            // yang menggantung lama tampak menganggur dari lastUse.
            thumbLocks.entries.removeIf {
                it.key != key && it.value.inUse.get() == 0 &&
                    now - it.value.lastUse.get() > 600_000L
            }
            if (thumbLocks.size > 768) {
                val droppable = thumbLocks.entries
                    .filter { it.key != key && it.value.inUse.get() == 0 }
                    .sortedBy { it.value.lastUse.get() }
                val drop = minOf(thumbLocks.size - 512, droppable.size)
                for (i in 0 until drop) {
                    thumbLocks.remove(droppable[i].key)
                }
            }
        }
        thumbLocks.getOrPut(key) { ThumbLock() }.also {
            // Di dalam kunci peta: tak ada jendela di mana lock sudah
            // terambil tetapi belum terhitung dipakai.
            it.inUse.incrementAndGet()
        }
    }.also { it.lastUse.set(now) }
}

/** Jalankan [block] DI DALAM kunci per-thumbnail [key] (disiplin yang
 *  sama dengan getOrCreateThumb): ambil kunci lewat [thumbLockFor]
 *  (inUse naik — kunci tak bisa dieviksi selama dipakai, issue #898),
 *  perbarui lastUse sesudah blok, turunkan inUse di finally. Dipakai
 *  juga oleh pembersih thumbnail (issue #1649) supaya hapus-vs-saji
 *  terserialisasi pada kunci yang sama. */
private fun <T> withThumbLock(key: String, block: () -> T): T {
    val lock = thumbLockFor(key)
    try {
        return synchronized(lock) { block() }.also { lock.lastUse.set(System.currentTimeMillis()) }
    } finally {
        lock.inUse.decrementAndGet()
    }
}

/** Turunkan kunci cache thumbnail dari nama berkas di folder thumbs
 *  (issue #1649). Murni agar bisa di-unit-test: `<key>.jpg` dan
 *  `<key>.once.jpg` (u: tanpa cap, #1390/#1418) -> key; `<key>.jpg.tmp`
 *  (staging generate) -> key; nama lain -> nama apa adanya (kunci yang
 *  tak dipakai siapa pun — hapusnya tetap jalan seperti dulu). */
internal fun thumbKeyOfFile(fileName: String): String = when {
    fileName.endsWith(".jpg.tmp") -> fileName.removeSuffix(".jpg.tmp")
    fileName.endsWith(".once.jpg") -> fileName.removeSuffix(".once.jpg")
    fileName.endsWith(".jpg") -> fileName.removeSuffix(".jpg")
    else -> fileName
}

/** Hapus berkas cache thumbnail [file] bila lebih tua dari [maxAgeMs],
 *  dengan cek umur + hapus DI DALAM kunci per-thumbnail-nya (issue
 *  #1649): tanpa kunci, pembersih bisa menghapus berkas tepat di antara
 *  getOrCreateThumb mengembalikannya dan serveThumb membukanya -> 404
 *  sesaat. Di dalam kunci, hapus-vs-buka terserialisasi: hapus dulu
 *  berarti saji men-generate ulang di dalam kunci yang sama; buka dulu
 *  berarti FD sudah terbuka dan hapus nama berkas tak mengganggu
 *  stream yang sedang mengalir. */
internal fun deleteThumbCacheFileIfOld(file: File, nowMs: Long, maxAgeMs: Long): Boolean =
    withThumbLock(thumbKeyOfFile(file.name)) {
        if (file.isFile && nowMs - file.lastModified() > maxAgeMs) file.delete() else false
    }

/** Hapus berkas cache thumbnail korban prune DI DALAM kunci
 *  per-thumbnail-nya (issue #2463): pruneThumbCache dulu menghapus
 *  langsung tanpa kunci, regresi jaminan #1649 — thumbnail yang
 *  sedang disajikan bisa hilang di antara cek cache dan buka stream
 *  (404 sesaat). [expectedModified] adalah mtime saat korban dipilih:
 *  berkas yang sudah dibuat ulang sesudahnya (mtime berubah) tidak
 *  ikut terhapus. Placeholder dikecualikan pemanggil (satu berkas
 *  bersama, dibuka di bawah kunci video mana pun). */
internal fun deleteThumbCacheFileLocked(file: File, expectedModified: Long): Boolean =
    withThumbLock(thumbKeyOfFile(file.name)) {
        if (file.isFile && file.lastModified() == expectedModified) file.delete() else false
    }

/** Cap identitas isi sumber thumbnail: mtime+ukuran untuk path berkas,
 *  DATE_MODIFIED+SIZE MediaStore untuk URI media. Kosong bila tak bisa
 *  dibaca (kunci jatuh ke path saja seperti perilaku lama). */
private fun thumbSourceStamp(ctx: Context, raw: String): String = when {
    raw.startsWith("f:") -> runCatching {
        val f = File(raw.substring(2))
        if (f.isFile) "${f.lastModified()}:${f.length()}" else ""
    }.getOrDefault("")
    raw.startsWith("u:") -> runCatching {
        val uri = raw.substring(2).toUri()
        ctx.contentResolver.query(
            uri,
            arrayOf(
                android.provider.MediaStore.MediaColumns.DATE_MODIFIED,
                android.provider.MediaStore.MediaColumns.SIZE
            ),
            null, null, null
        )?.use { c ->
            // DATE_MODIFIED MediaStore dalam DETIK: samakan ke
            // milidetik seperti cap f: di atas (issue #1171) agar
            // penilaian jendela bertumbuh isThumbStampGrowing —
            // yang membandingkan dengan jam milidetik — bisa menilai
            // sumber u: juga. (Kunci cache u: berubah sekali karena
            // satuan cap berubah; thumbnail dibuat ulang sekali.)
            if (c.moveToFirst()) "${c.getLong(0) * 1000}:${c.getLong(1)}" else ""
        } ?: ""
    }.getOrDefault("")
    else -> ""
}

/** Jendela "masih bertumbuh": berkas yang mtime-nya dalam jendela ini
 *  dianggap sedang ditulis (unduhan berjalan). */
internal const val THUMB_GROWING_WINDOW_MS = 20_000L

/** Toleransi mtime masa depan (beda jam antar-perangkat): mtime sedikit
 *  di depan jam lokal masih wajar untuk berkas yang baru ditulis, tetapi
 *  mtime jauh di masa depan adalah cap yang salah, bukan pertumbuhan. */
internal const val THUMB_FUTURE_SKEW_MS = 60_000L

/** true bila cap [stamp] ("mtime:ukuran") menunjukkan berkas yang masih
 *  bertumbuh. Murni agar bisa di-unit-test. */
internal fun isThumbStampGrowing(stamp: String, nowMs: Long): Boolean {
    val mtime = stamp.substringBefore(':').toLongOrNull() ?: return false
    val age = nowMs - mtime
    // Tanpa batas masa depan, nowMs - mtime yang negatif selalu lolos
    // jendela: berkas bertanggal masa depan dianggap bertumbuh SELAMANYA
    // dan invalidasi thumbnail #399 tak pernah aktif untuknya (issue #440).
    return age < THUMB_GROWING_WINDOW_MS && age > -THUMB_FUTURE_SKEW_MS
}

/** Nama berkas placeholder thumbnail (issue #2069): satu berkas bersama
 *  di folder thumbs untuk SEMUA video yang decode-nya tak bisa
 *  disimpulkan — bukan per kunci video, supaya tak pernah dikira cache
 *  thumbnail asli dan tak menghalangi percobaan ulang. Pembersih folder
 *  thumbs boleh menghapusnya bila sudah tua (regenerasi otomatis saat
 *  dibutuhkan lagi). Ukuran 480x270 menyamai rasio 16:9 thumbnail
 *  galeri. */
internal const val THUMB_PLACEHOLDER_NAME = "placeholder.jpg"
internal const val THUMB_PLACEHOLDER_WIDTH = 480
internal const val THUMB_PLACEHOLDER_HEIGHT = 270

/** true bila [file] adalah placeholder thumbnail generik (issue
 *  #2069): dikenali dari namanya saja — berkasnya satu untuk semua
 *  video, jadi namanya tak pernah dipakai kunci cache video mana pun.
 *  Murni agar bisa di-unit-test. */
internal fun isThumbPlaceholderFile(file: File): Boolean =
    file.name == THUMB_PLACEHOLDER_NAME

/** Cache-Control respons thumbnail (issue #2805): thumbnail asli
 *  boleh di-cache privat peramban 300 detik, tetapi placeholder
 *  generik wajib no-store — URL thumbnail stabil untuk media yang
 *  sama, jadi placeholder yang ikut ter-cache menunda percobaan
 *  decode ulang sampai 5 menit walau pool sudah pulih, persis
 *  yang hendak dihindari desain placeholder. Murni agar bisa
 *  di-unit-test. */
internal fun thumbCacheControl(isPlaceholder: Boolean): String =
    if (isPlaceholder) "no-store" else "private, max-age=300"

/** Kunci pembuatan placeholder (issue #2069): berkasnya dipakai bersama
 *  semua video, jadi dua thread tak boleh menggambarnya bersamaan.
 *  Tak pernah dipegang bersama kunci per-thumbnail — pemanggilnya
 *  (withThumbFile) hanya memegang kunci per-thumbnail saat memanggil
 *  fungsi ini, jadi urutan kunci tak pernah terbalik. */
private val thumbPlaceholderLock = Any()

/** Berkas placeholder thumbnail (issue #2069): gambar generik (latar
 *  gelap + ikon putar, tanpa teks) yang disajikan saat decode MMR tak
 *  bisa disimpulkan — pool decode jenuh karena batas generasi pensiun
 *  #1952 menolak penggantian, antrean penuh, atau deadline 3 detik
 *  habis — supaya video sehat yang thumbnailnya belum ter-cache tidak
 *  tampil bolong (404 diam-diam) sampai satu generasi pool pulih.
 *  BUKAN cache thumbnail asli: tak ditulis di bawah kunci video, tak
 *  dicatat di cache kegagalan, dan galeri native tak menyimpannya di
 *  cache memori — request berikut mengulang decode aslinya (retry),
 *  dan thumbnail asli tersaji begitu pool pulih. Tanpa thread baru:
 *  batas thread #1952 utuh. null bila folder cache/gambar tak bisa
 *  dibuat — pemanggil jatuh ke 404 seperti dulu. */
internal fun thumbPlaceholderFile(ctx: Context): File? {
    val dir = File(ctx.cacheDir, "thumbs").apply { runCatching { mkdirs() } }
    if (!dir.isDirectory) return null
    val file = File(dir, THUMB_PLACEHOLDER_NAME)
    if (file.isFile && file.length() > 0) return file
    synchronized(thumbPlaceholderLock) {
        if (file.isFile && file.length() > 0) return file
        runCatching {
            val bmp = Bitmap.createBitmap(
                THUMB_PLACEHOLDER_WIDTH, THUMB_PLACEHOLDER_HEIGHT, Bitmap.Config.ARGB_8888
            )
            try {
                val canvas = Canvas(bmp)
                canvas.drawColor(0xFF37474F.toInt())
                val cx = THUMB_PLACEHOLDER_WIDTH / 2f
                val cy = THUMB_PLACEHOLDER_HEIGHT / 2f
                val r = minOf(THUMB_PLACEHOLDER_WIDTH, THUMB_PLACEHOLDER_HEIGHT) * 0.30f
                val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = 0xFFFFFFFF.toInt()
                    alpha = 48
                    style = Paint.Style.STROKE
                    strokeWidth = r * 0.08f
                }
                canvas.drawCircle(cx, cy, r, ring)
                val play = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = 0xFFFFFFFF.toInt()
                    style = Paint.Style.FILL
                }
                val triangle = Path().apply {
                    moveTo(cx - r * 0.30f, cy - r * 0.55f)
                    lineTo(cx - r * 0.30f, cy + r * 0.55f)
                    lineTo(cx + r * 0.60f, cy)
                    close()
                }
                canvas.drawPath(triangle, play)
                // Tulis via staging lalu rename (issue #2090): pola yang
                // sama dengan thumbnail biasa — proses yang mati di tengah
                // compress hanya menyisakan placeholder.jpg.tmp, dan
                // placeholder.jpg yang terlihat pembaca selalu utuh
                // (rename atomik); berkas setengah-tulis tak pernah lagi
                // lolos cek panjang > 0 lalu dianggap valid selamanya.
                // Berkas staging yatim dari proses mati ditimpa ulang
                // (FileOutputStream memotong isinya) saat placeholder
                // dibuat lagi, dan disapu pembersih 7 hari seperti
                // berkas thumbs lain. Berkas final lama yang masih valid
                // tak lagi dihapus saat tulis gagal — tulis gagal tak
                // pernah menyentuhnya.
                val staging = File(dir, "$THUMB_PLACEHOLDER_NAME.tmp")
                try {
                    FileOutputStream(staging).use { out ->
                        if (!bmp.compress(Bitmap.CompressFormat.JPEG, 72, out)) {
                            throw IOException("Thumbnail placeholder compress failed")
                        }
                    }
                    // Finalisasi atomik tanpa delete() pendahulu
                    // (issue #2162): rename POSIX menimpa target,
                    // jadi hapus-dulu tak pernah diperlukan — dan
                    // bila rename pertama gagal lalu proses mati di
                    // antara delete() dan rename kedua, placeholder
                    // lama yang masih sah hilang. Rename gagal kini
                    // membiarkan berkas lama utuh dan melempar;
                    // pemanggil menyajikan placeholder lama.
                    if (!staging.renameTo(file) || file.length() <= 0) {
                        throw IOException("Thumbnail placeholder finalize failed")
                    }
                } finally {
                    if (staging.exists()) runCatching { staging.delete() }
                }
            } finally {
                runCatching { bmp.recycle() }
            }
        }
        return if (file.isFile && file.length() > 0) file else null
    }
}

/** Jalur lama: kembalikan File thumbnail (dipakai galeri native).
 *  Pemanggil yang membuka stream dari File ini tetap menanggung
 *  jendela kecil antara kembali dan buka — untuk serve HTTP pakai
 *  [withThumbFile] supaya buka terjadi di dalam kunci. */
internal fun getOrCreateThumb(
    ctx: Context,
    raw: String,
    isFsPathAllowed: (String) -> Boolean,
    isMediaUriAllowed: (Uri) -> Boolean
): File? = withThumbFile(ctx, raw, isFsPathAllowed, isMediaUriAllowed) { it }

/** Resolve (atau generate) thumbnail lalu jalankan [block] atas berkas
 *  hasilnya DI DALAM kunci per-thumbnail (issue #1649): pemanggil yang
 *  butuh membuka stream (serveThumb) wajib membuka di dalam [block] —
 *  bila dibuka sesudah fungsi ini kembali, kunci sudah lepas dan
 *  pembersih thumbnail bisa menghapus berkas tepat sebelum dibuka
 *  (404 sesaat). Blok yang hanya butuh path (galeri native, lewat
 *  [getOrCreateThumb]) tak berubah perilakunya. Bila decode tak bisa
 *  disimpulkan (pool jenuh/deadline habis), [block] dijalankan atas
 *  placeholder generik (issue #2069), bukan null — video sehat tak
 *  tampil bolong, dan thumbnail asli dicoba lagi di request berikut. */
internal fun <T> withThumbFile(
    ctx: Context,
    raw: String,
    isFsPathAllowed: (String) -> Boolean,
    isMediaUriAllowed: (Uri) -> Boolean,
    block: (File) -> T
): T? {
    // Nama tampil sumber u: dihitung SEKALI di sini (issue #794) lalu
    // diteruskan ke kedua konsumennya — dulu isThumbSourceAllowed dan
    // generateThumb sama-sama me-resolusi (DocumentFile + query
    // DISPLAY_NAME) per cache-miss. Urutan izin dipertahankan: nama
    // hanya di-resolusi bila URI lolos isMediaUriAllowed.
    val mediaName: String? = if (raw.startsWith("u:")) {
        val uri = raw.substring(2).toUri()
        if (isMediaUriAllowed(uri)) resolveMediaDisplayName(ctx, uri) else null
    } else {
        null
    }
    if (!isThumbSourceAllowed(ctx, raw, isFsPathAllowed, isMediaUriAllowed, mediaName)) return null
    // Kunci cache memakai hash penuh 256-bit: 16 hex char (64 bit) bisa
    // tabrakan antar file dan menyajikan thumbnail milik video lain.
    // Cap isi (mtime+ukuran) ikut dikunci (issue #399): berkas yang
    // diganti di path yang sama — unduhan ulang bernama sama — mendapat
    // kunci baru sehingga thumbnail video lama tidak tersaji selamanya;
    // kelas perbaikan yang sama seperti invalidasi durasi #287/#325.
    // Pengecualian berkas yang MASIH BERTUMBUH (issue #418): cap-nya
    // berubah tiap potongan data, jadi kunci bercap tak pernah kena
    // cache dan meninggalkan satu .jpg yatim per cap. Selama mtime
    // masih dalam jendela bertumbuh, kunci jatuh ke path saja (satu
    // slot stabil); sesudah berkas diam, kunci bercap berlaku lagi dan
    // thumbnail dibuat ulang sekali dari isi final. Slot path-saja itu
    // dijaga inode (issue #735): berkas yang DIGANTI di path yang sama
    // berinode baru, jadi thumbnail berkas lama di slot tidak tersaji
    // untuknya — slot dibuat ulang sekali untuk inode baru.
    val stamp = thumbSourceStamp(ctx, raw)
    // Sumber u: ikut perlakuan bertumbuh sejak #1171 (dulu dibatasi
    // f:): video MediaStore yang sedang ditulis aplikasi lain
    // mengorbankan satu .jpg yatim per perubahan cap persis seperti
    // berkas. Slot path-saja untuk u: tanpa penjaga inode (tak ada
    // stat path) — hanya jendela 20 detik yang menjaganya; sesudah
    // berkas diam kunci bercap berlaku lagi dan thumbnail dibuat
    // ulang sekali dari isi final, sama seperti f:.
    val growing = isThumbStampGrowing(stamp, System.currentTimeMillis())
    val fileInode: Long? = if (raw.startsWith("f:")) thumbFileInode(raw) else null
    // Berkas diam pun membawa inode dalam capnya (issue #897):
    // mtime+ukuran saja bisa identik pada penggantian ber-cap
    // terpelihara, sehingga thumbnail lama tersaji untuk isi baru.
    // Inode membedakan penggantian itu; stat gagal jatuh ke cap lama.
    val effectiveStamp = when {
        growing -> ""
        stamp.isNotEmpty() && fileInode != null -> "$stamp:$fileInode"
        else -> stamp
    }
    val key = if (effectiveStamp.isEmpty()) sha256Hex(raw) else sha256Hex("$raw|$effectiveStamp")
    val slotInode: Long? = if (growing) fileInode else null
    // Vonis gagal atas kunci tanpa cap memakai TTL pendek (issue
    // #2091): isi di balik kunci path-saja bisa berganti tanpa
    // mengubah kunci, jadi menahannya 30 menit sama dengan menahan
    // isi baru yang sudah diperbaiki. Kunci bercap tetap TTL penuh.
    // (Kegagalan saat bertumbuh tak pernah dicatat — #1419 — jadi
    // TTL pendek di sini hanya menyentuh kunci tanpa cap yang diam.)
    val failureTtlMs = thumbFailureTtlMs(effectiveStamp.isNotEmpty())
    thumbFailures[key]?.let { at ->
        if (isThumbFailureFresh(at, System.currentTimeMillis(), failureTtlMs)) return null
    }
    val dir = File(ctx.cacheDir, "thumbs").apply { runCatching { mkdirs() } }
    if (!dir.isDirectory) return null
    val cached = File(dir, "$key.jpg")
    return withThumbLock(key) {
        // Slot path-saja basi bila inode sumbernya bukan yang menghasilkan
        // isi slot (issue #735): catatan hilang (proses baru) juga dianggap
        // basi — dibuat ulang sekali lebih aman daripada menyajikan
        // thumbnail berkas lain. slotInode null = stat gagal, sajikan
        // seperti perilaku lama.
        val slotStale = growing && slotInode != null && thumbSlotInodes[key] != slotInode
        if (cached.isFile && cached.length() > 0 && !slotStale) {
            block(cached)
        } else {
            // Cek ulang cache kegagalan DI DALAM kunci (issue #753):
            // thread pendahulu di kunci yang sama bisa baru saja
            // mencatat kegagalan segar untuk kunci ini — tanpa cek
            // ulang, burst paralel untuk video korup yang sama mengulang
            // decode MediaMetadataRetriever mahal satu per satu, persis
            // beban yang hendak dicegah cache kegagalan itu.
            thumbFailures[key]?.let { at ->
                if (isThumbFailureFresh(at, System.currentTimeMillis(), failureTtlMs)) return@withThumbLock null
            }
            // Decode MMR berbatas waktu (issue #1891): dulu generateThumb
            // berjalan sinkron di thread pemanggil (worker HTTP serveThumb
            // / galeri native) di dalam kunci per-thumbnail ini — satu
            // video korup yang menggantung MMR menahan worker itu
            // selamanya, dan kunci thumbnail itu ikut terkunci selamanya
            // bagi request lain. Kini decode berjalan di pool khusus dan
            // pemanggil hanya menunggu sampai deadline; habis deadline
            // kunci dilepas dan decode yatim itu tidak dicatat sebagai
            // kegagalan (lihat runThumbDecodeWithDeadline) — request
            // berikutnya boleh mencoba lagi, dan pool yang jenuh gagal
            // cepat. Sejak #2069 "gagal cepat" itu bukan lagi null (404
            // diam-diam): decode yang tak bisa disimpulkan — pool jenuh
            // karena batas generasi pensiun #1952, antrean penuh, atau
            // deadline habis — menyajikan placeholder generik lewat
            // thumbPlaceholderFile, supaya video sehat tak tampil bolong
            // sampai satu generasi pool pulih. Placeholder bukan cache
            // asli dan tak dicatat sebagai kegagalan, jadi request
            // berikut mengulang decode dan thumbnail asli tersaji begitu
            // pool pulih; tanpa thread baru, batas thread #1952 utuh.
            val decode = runThumbDecodeWithDeadline {
                generateThumb(ctx, raw, isFsPathAllowed, isMediaUriAllowed, mediaName)
            } ?: return@withThumbLock thumbPlaceholderFile(ctx)?.let(block)
            val bmp = when (decode) {
                is ThumbDecode.Ok -> decode.bitmap
                else -> {
                    // Kegagalan saat sumber MASIH BERTUMBUH tidak dicatat
                    // (issue #1419): kunci saat bertumbuh adalah kunci
                    // path-saja yang sama sepanjang masa bertumbuh, jadi
                    // satu kegagalan awal (header/moov belum lengkap)
                    // akan memblokir semua percobaan ulang selama sisa
                    // jendela + TTL 30 menit, padahal frame bisa sudah
                    // ter-decode jauh sebelum unduhan selesai. OOM juga
                    // tidak dicatat (issue #1584): tekanan memori sesaat,
                    // bukan video korup. Berkas diam yang gagal permanen
                    // tetap tercatat seperti biasa.
                    if (shouldRecordThumbFailure(decode, growing)) {
                        thumbFailures[key] = System.currentTimeMillis()
                        if (thumbFailures.size > 512) {
                            val cutoff = System.currentTimeMillis() - THUMB_FAILURE_TTL_MS
                            thumbFailures.entries.removeAll { it.value < cutoff }
                            // Bila semua masih fresh (mis. 1000 video korup
                            // sekaligus), pangkas tertua sampai batas agar map
                            // tidak tumbuh tanpa batas.
                            while (thumbFailures.size > 1024) {
                                val oldest = thumbFailures.entries.minByOrNull { it.value } ?: break
                                if (!thumbFailures.remove(oldest.key, oldest.value)) break
                            }
                        }
                    }
                    return@withThumbLock null
                }
            }
            thumbFailures.remove(key)
            if (growing && slotInode != null) {
                thumbSlotInodes[key] = slotInode
                if (thumbSlotInodes.size > 1024) {
                    // Pangkas entri LAIN sampai batas (issue #754):
                    // clear() polos ikut membuang entri yang barusan
                    // ditulis, sehingga request berikutnya menilai slot
                    // basi dan membuat thumbnail ulang sekali ekstra.
                    val keys = thumbSlotInodes.keys.iterator()
                    while (thumbSlotInodes.size > 1024 && keys.hasNext()) {
                        val k = keys.next()
                        if (k != key) thumbSlotInodes.remove(k)
                    }
                }
            }
            // Sumber u: TANPA cap yang terbaca tak boleh dipersist ke
            // kunci path-saja (issue #1390): cap kosong berarti identitas
            // isi tak diketahui, dan untuk u: tak ada penjaga inode
            // seperti f: — JPEG yang tersimpan di bawah kunci itu akan
            // tersaji walau isi di balik URI berganti, sampai pembersih
            // disk membuangnya. Hasil generate tetap disajikan lewat
            // berkas sekali-pakai per kunci (bukan kunci cache; jalur
            // baca di atas tak pernah menemukannya). Namanya kini
            // DETERMINISTIK per kunci (issue #1418) dan ditulis ulang
            // via staging+rename di bawah pada tiap request: nama unik
            // per request dulu menumpuk satu berkas yatim per sajian
            // sampai penyapu umur 7 hari berjalan. Pembersih disk
            // folder thumbs menyapu semua nama berdasar umur, jadi pola
            // .once ini tercakup sama seperti berkas cache lain.
            val serveTarget = if (raw.startsWith("u:") && stamp.isEmpty()) {
                File(dir, "$key.once.jpg")
            } else {
                cached
            }
            // Penanda target terganti (issue #2162): onFailure di bawah
            // hanya boleh menghapus serveTarget bila rename SUDAH
            // menggantikannya dengan berkas baru yang rusak — bila
            // compress/rename gagal SEBELUM itu, serveTarget masih
            // cache lama yang sah dan wajib dibiarkan utuh.
            var replacedTarget = false
            runCatching {
                // Tulis via staging lalu rename: gagal di tengah tak boleh
                // menyisakan file setengah jadi yang dikira cache valid.
                val staging = File(dir, "$key.jpg.tmp")
                try {
                    FileOutputStream(staging).use { out ->
                        if (!bmp.compress(Bitmap.CompressFormat.JPEG, 72, out)) {
                            throw IOException("Thumbnail compress failed")
                        }
                    }
                    // Finalisasi atomik tanpa delete() pendahulu
                    // (issue #2162): rename POSIX menimpa target,
                    // jadi hapus-dulu tak pernah diperlukan — dan
                    // bila rename pertama gagal lalu proses mati di
                    // antara delete() dan rename kedua, cache lama
                    // yang masih sah hilang.
                    val renamed = staging.renameTo(serveTarget)
                    if (renamed) replacedTarget = true
                    if (!renamed || serveTarget.length() <= 0) {
                        throw IOException("Thumbnail finalize failed")
                    }
                } finally {
                    runCatching { bmp.recycle() }
                    if (staging.exists()) runCatching { staging.delete() }
                }
                serveTarget
            }.fold(
                onSuccess = block,
                onFailure = {
                    if (replacedTarget) runCatching { serveTarget.delete() }
                    null
                }
            )
        }
    }
}

/** Resolusi nama tampil URI media (issue #794): DocumentFile bisa
 *  mengembalikan nama kosong untuk URI MediaStore di sebagian
 *  perangkat, jadi fallback ke kolom DISPLAY_NAME langsung. */
private fun resolveMediaDisplayName(ctx: Context, uri: Uri): String {
    var name = DocumentFile.fromSingleUri(ctx, uri)?.name.orEmpty()
    if (name.isBlank()) {
        name = runCatching {
            ctx.contentResolver.query(
                uri,
                arrayOf(android.provider.MediaStore.MediaColumns.DISPLAY_NAME),
                null, null, null
            )?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
        }.getOrNull().orEmpty()
    }
    return name
}

private fun isThumbSourceAllowed(
    ctx: Context,
    raw: String,
    isFsPathAllowed: (String) -> Boolean,
    isMediaUriAllowed: (Uri) -> Boolean,
    mediaName: String? = null
): Boolean {
    return when {
        raw.startsWith("f:") -> {
            val file = File(raw.substring(2))
            file.isFile && isFsPathAllowed(file.absolutePath) &&
                MediaLibrary.mediaKind(file.name) == "video"
        }
        raw.startsWith("u:") -> {
            val uri = raw.substring(2).toUri()
            if (!isMediaUriAllowed(uri)) return false
            MediaLibrary.mediaKind(mediaName ?: resolveMediaDisplayName(ctx, uri)) == "video"
        }
        else -> false
    }
}

/** Hasil decode thumbnail (issue #1584): OOM dibedakan dari gagal decode
 *  permanen — OOM itu tekanan memori sesaat, bukan video korup; mencatatnya
 *  di cache kegagalan 30 menit akan memblokir thumbnail video sehat hanya
 *  karena memori sempat penuh. */
internal sealed interface ThumbDecode {
    class Ok(val bitmap: Bitmap) : ThumbDecode
    object Failed : ThumbDecode
    object OutOfMemory : ThumbDecode
}

/** true bila kegagalan thumbnail boleh dicatat di cache kegagalan
 *  (issue #1584 + #1419): hanya gagal permanen pada berkas diam.
 *  OOM tidak dicatat (sesaat), begitu pula kegagalan saat berkas masih
 *  bertumbuh. Murni agar bisa di-unit-test. */
internal fun shouldRecordThumbFailure(decode: ThumbDecode, growing: Boolean): Boolean =
    decode == ThumbDecode.Failed && !growing

/** Batas waktu satu decode thumbnail MMR (issue #1891): setDataSource +
 *  getScaledFrameAtTime/getFrameAtTime sinkron bisa menggantung tanpa
 *  batas pada berkas rusak/storage lambat — premis yang sama dengan
 *  probe durasi galeri (issue #783). 3 detik menyamai anggaran probe
 *  galeri (GALLERY_PROBE_BUDGET_MS); decode video sehat umumnya jauh
 *  di bawah satu detik. */
internal const val THUMB_DECODE_TIMEOUT_MS = 3_000L
/** Pool decode thumbnail (issue #1891): cerminan ProbePool (#783) —
 *  3 thread + antrean terbatas, jadi decode yang menggantung hanya
 *  menghabiskan slot pool ini (request berikutnya gagal cepat), bukan
 *  32 worker HTTP. */
internal const val THUMB_DECODE_THREADS = 3
internal const val THUMB_DECODE_QUEUE_MAX = 8
/** Ambang gantung pool decode (issue #1922): tugas yang sudah berjalan
 *  2x deadline (6 detik) dianggap menggantung — pemanggilnya sudah
 *  menyerah di 3 detik, jadi 3 detik tenggang ini hanya memberi ruang
 *  bagi decode sehat yang sedikit melewati deadline sebelum pool
 *  dinyatakan menggantung dan diganti. */
internal const val THUMB_DECODE_STUCK_MS = THUMB_DECODE_TIMEOUT_MS * 2

/** Jumlah maksimum generasi pool pensiun yang dipertahankan (issue
 *  #1952): tiap generasi yang diganti meninggalkan sampai 3 thread
 *  daemon yang menggantung di MMR natif — tanpa batas, tiap batch
 *  decode korup menambah 3 thread sampai batas thread proses/OOM.
 *  Dengan batas ini jumlah thread decode thumbnail tak pernah melebihi
 *  (MAX_RETIRED + 1) * THUMB_DECODE_THREADS = 9: begitu batas
 *  tercapai dan semua generasi pensiun masih menggantung, penggantian
 *  ditolak dan request mengembalikan null tanpa menambah thread baru
 *  (langsung ditolak bila antrean penuh, atau sesudah deadline bila
 *  masih antre) sampai satu generasi pensiun pulih dan dipakai lagi. */
internal const val THUMB_DECODE_MAX_RETIRED_POOLS = 2

/** Umur tugas berjalan tertua dalam milidetik (issue #1922): selisih
 *  terbesar antara sekarang dan cap mulai tugas; -1 bila tak ada tugas
 *  berjalan. Murni agar bisa di-unit-test. */
internal fun oldestThumbDecodeRunningMs(startedAtNanos: Collection<Long>, nowNanos: Long): Long =
    startedAtNanos.maxOfOrNull { (nowNanos - it) / 1_000_000 } ?: -1L

/** true bila pool decode terbukti menggantung (issue #1922): semua
 *  thread sibuk DAN tugas tertua sudah berjalan melewati ambang.
 *  Satu thread sibuk saja bukan bukti — decode sehat memang memakai
 *  satu slot penuh sampai selesai. Murni agar bisa di-unit-test. */
internal fun isThumbDecodePoolStuck(activeCount: Int, oldestRunningMs: Long, stuckAfterMs: Long): Boolean =
    activeCount >= THUMB_DECODE_THREADS && oldestRunningMs >= stuckAfterMs

/** true bila pool decode thumbnail sudah pulih dan boleh dipakai lagi
 *  (issue #1952): tak ada thread yang masih men-decode, tak ada tugas
 *  antre, dan tak ada cap tugas berjalan yang tersisa. Murni agar bisa
 *  di-unit-test. */
internal fun isThumbDecodePoolRecovered(activeCount: Int, queuedCount: Int, runningTracked: Int): Boolean =
    activeCount == 0 && queuedCount == 0 && runningTracked == 0

/** Executor decode thumbnail dengan pelacak tugas berjalan (issue
 *  #1922): beforeExecute mencatat kapan satu tugas mulai di thread
 *  pekerjanya, afterExecute menghapusnya — tugas yang menggantung di
 *  MMR natif meninggalkan cap waktunya di [startedAt] sampai MMR
 *  kembali (atau proses mati). Peta ini milik SATU generasi pool:
 *  pool pengganti membawa peta kosong, jadi cap tugas yatim generasi
 *  lama tak pernah menuduh pool baru menggantung. */
internal class ThumbDecodeExecutor : ThreadPoolExecutor(
    THUMB_DECODE_THREADS, THUMB_DECODE_THREADS,
    0L, TimeUnit.MILLISECONDS,
    java.util.concurrent.ArrayBlockingQueue<Runnable>(THUMB_DECODE_QUEUE_MAX),
    { r -> Thread(r, "thumb-decode").apply { isDaemon = true } }
) {
    val startedAt = java.util.concurrent.ConcurrentHashMap<Thread, Long>()
    override fun beforeExecute(t: Thread, r: Runnable) {
        startedAt[t] = System.nanoTime()
        super.beforeExecute(t, r)
    }
    override fun afterExecute(r: Runnable, t: Throwable?) {
        startedAt.remove(Thread.currentThread())
        super.afterExecute(r, t)
    }

    /** true bila pool ini sudah pulih dari gantung MMR (issue #1952):
     *  semua thread bebas dan tak ada tugas antre/berjalan yang
     *  tercatat — pool pensiun seperti ini dipakai lagi oleh
     *  [ThumbDecodePool] sebelum pool baru dibuat. */
    internal fun isRecovered(): Boolean =
        isThumbDecodePoolRecovered(activeCount, queue.size, startedAt.size)
}

internal fun newThumbDecodeExecutor(): ThumbDecodeExecutor = ThumbDecodeExecutor()

/** Pemegang pool decode thumbnail yang menyembuhkan diri (issue
 *  #1922): pola liveStatPool() di HttpControlServer — pool diganti
 *  bila terbukti menggantung, bukan di-shutdown lalu dibiarkan mati
 *  (cacat #91). Sejak #1952 penggantian itu BERBATAS: generasi pensiun
 *  ditahan paling banyak [THUMB_DECODE_MAX_RETIRED_POOLS] dan generasi
 *  yang pulih (MMR natif akhirnya kembali, thread-nya bebas) dipakai
 *  lagi sebelum pool baru dibuat — jadi jumlah thread decode tak
 *  pernah melebihi (MAX_RETIRED + 1) * 3. Begitu batas tercapai dan
 *  semua generasi pensiun masih menggantung, penggantian ditolak dan
 *  request mengembalikan null tanpa menambah thread baru; itu harga
 *  yang disengaja supaya satu galeri video korup tak bisa menaikkan
 *  thread tanpa batas menuju OOM. Yang tetap
 *  tak bisa dipaksa: thread yang menggantung di MMR natif mengabaikan
 *  interupsi (cancel(true), #1891), jadi ia baru bebas bila MMR
 *  kembali — pool pensiun sengaja TIDAK di-shutdown supaya tugasnya
 *  yang akhirnya kembali itu menyelesaikan Future-nya sendiri dan
 *  pool-nya bisa dipakai lagi. */
internal class ThumbDecodePool(
    private val stuckAfterMs: Long = THUMB_DECODE_STUCK_MS,
    private val maxRetiredPools: Int = THUMB_DECODE_MAX_RETIRED_POOLS,
    private val newExecutor: () -> ThumbDecodeExecutor = ::newThumbDecodeExecutor
) {
    @Volatile private var executor: ThumbDecodeExecutor = newExecutor()
    private val lock = Any()
    /** Generasi pensiun yang masih menggantung di MMR natif (issue
     *  #1952): dijaga di dalam [lock] dan dibatasi [maxRetiredPools] —
     *  generasi yang pulih dipakai lagi sebelum pool baru dibuat, jadi
     *  thread tak bertambah tanpa batas. Antrean generasi pensiun
     *  mengosong sendiri: pemanggil yang menyerah lewat deadline sudah
     *  membatalkan Future-nya (future.cancel(true) menghapus tugas
     *  antre dari antrean), jadi tak perlu shutdownNow yang justru
     *  membuat pool itu tak bisa dipakai lagi. */
    private val retired = ArrayDeque<ThumbDecodeExecutor>()

    /** Jumlah generasi pensiun yang masih ditahan (issue #1952):
     *  dipakai tes untuk membuktikan batas penggantian. */
    internal fun retiredCount(): Int = synchronized(lock) { retired.size }

    /** Pool yang sehat untuk submit berikutnya: pool lama dipakai
     *  selama masih ada thread luang atau tugas tertuanya belum
     *  melewati ambang; bila semua thread sibuk melewati ambang (atau
     *  pool mati), diganti dengan pool baru di dalam kunci. */
    fun liveExecutor(): ExecutorService {
        val current = executor
        if (current.isShutdown || current.isTerminated) return replaceIfCurrent(current)
        val oldest = oldestThumbDecodeRunningMs(current.startedAt.values, System.nanoTime())
        if (!isThumbDecodePoolStuck(current.activeCount, oldest, stuckAfterMs)) return current
        return replaceIfCurrent(current)
    }

    private fun replaceIfCurrent(current: ThumbDecodeExecutor): ExecutorService {
        synchronized(lock) {
            val now = executor
            if (now !== current) return now
            // Cek ulang di dalam kunci: tugas bisa saja selesai (atau
            // pool sudah diganti) di celah antara cek luar dan kunci.
            val stuck = now.isShutdown || now.isTerminated ||
                isThumbDecodePoolStuck(now.activeCount, oldestThumbDecodeRunningMs(now.startedAt.values, System.nanoTime()), stuckAfterMs)
            if (!stuck) return now
            // Generasi pensiun yang sudah pulih dipakai lagi dulu
            // (issue #1952): thread-nya sudah bebas dari MMR natif,
            // jadi tak perlu thread baru. Generasi yang sedang
            // menggantung ini ikut dipensiunkan menggantikannya.
            val recovered = retired.firstOrNull { it.isRecovered() }
            if (recovered != null) {
                retired.remove(recovered)
                retired.addLast(now)
                executor = recovered
                return executor
            }
            // Batas tercapai dan semua generasi pensiun masih
            // menggantung (issue #1952): tolak penggantian — request
            // mengembalikan null tanpa menambah 3 thread yatim lagi
            // (langsung ditolak bila antrean penuh, atau sesudah
            // deadline bila masih antre). Begitu satu generasi
            // pensiun pulih, penggantian berikutnya memakainya lagi
            // (cabang di atas) dan thumbnail pulih.
            if (retired.size >= maxRetiredPools) return now
            retired.addLast(now)
            executor = newExecutor()
            return executor
        }
    }
}

/** Pool decode thumbnail (issue #1891, penyembuhan-diri #1922): MMR
 *  berjalan di pool ini, pemanggil (worker HTTP / galeri native)
 *  hanya menunggu sampai [THUMB_DECODE_TIMEOUT_MS]. Tak pernah
 *  di-shutdown (preseden ProbePool) agar ganti port tak
 *  membocorkan thread; bila menggantung, [ThumbDecodePool] mengganti
 *  generasinya (lihat liveExecutor) alih-alih membiarkan pool habis
 *  permanen — sejak #1952 penggantian itu berbatas
 *  ([THUMB_DECODE_MAX_RETIRED_POOLS] generasi pensiun) dan generasi
 *  yang pulih dipakai lagi, jadi thread tak tumbuh tanpa batas. */
internal val thumbDecodePool = ThumbDecodePool()

/** Jalankan [block] (satu decode MMR) dengan batas waktu (issue #1891).
 *  Hasil null = TAK BISA DISIMPULKAN — timeout, antrean pool jenuh,
 *  interupsi, atau block melempar — pemanggil TIDAK mencatatnya sebagai
 *  gagal permanen (doktrin yang sama dengan probeGalleryDuration #783:
 *  menghukum berkas sehat yang hanya kehabisan giliran/anggaran dengan
 *  kunci 30 menit adalah vonis yang salah). Sejak #1922, timeout tidak
 *  lagi berarti pool habis selamanya: bila ketiga thread pool terbukti
 *  menggantung melewati [THUMB_DECODE_STUCK_MS], submit berikutnya
 *  memakai pool pengganti yang segar (lihat [ThumbDecodePool]). */
internal fun <T> runThumbDecodeWithDeadline(
    executor: ExecutorService = thumbDecodePool.liveExecutor(),
    timeoutMs: Long = THUMB_DECODE_TIMEOUT_MS,
    block: () -> T
): T? {
    return try {
        val future = executor.submit<T> { block() }
        try {
            future.get(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (_: TimeoutException) {
            future.cancel(true)
            null
        } catch (_: java.util.concurrent.ExecutionException) {
            null
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            null
        }
    } catch (_: Exception) { null }
}

internal fun generateThumb(
    ctx: Context,
    raw: String,
    isFsPathAllowed: (String) -> Boolean,
    isMediaUriAllowed: (Uri) -> Boolean,
    mediaName: String? = null
): ThumbDecode {
    return runCatching {
        when {
            raw.startsWith("f:") -> {
                val file = File(raw.substring(2))
                if (!file.isFile || !isFsPathAllowed(file.absolutePath)) return ThumbDecode.Failed
                if (MediaLibrary.mediaKind(file.name) != "video") return ThumbDecode.Failed
                videoThumb(ctx, file = file, isFsPathAllowed = isFsPathAllowed)
            }
            raw.startsWith("u:") -> {
                val uri = raw.substring(2).toUri()
                if (!isMediaUriAllowed(uri)) return ThumbDecode.Failed
                if (MediaLibrary.mediaKind(mediaName ?: resolveMediaDisplayName(ctx, uri)) != "video") return ThumbDecode.Failed
                videoThumb(ctx, uri = uri)
            }
            else -> ThumbDecode.Failed
        }
    }.getOrElse { ThumbDecode.Failed }
}

/** Buka berkas video untuk decode MMR tanpa mengikuti symlink
 *  (issue #2466): vonis kanonik + izin dinilai dari path kanonik,
 *  berkas dibuka O_NOFOLLOW (komponen akhir ditukar symlink sesudah
 *  cek = open gagal), lalu kanonikal induk diverifikasi ulang
 *  (induk ditukar sebelum open tertangkap; sesudah open stream
 *  terikat FD berkas yang benar). Pemanggil memberi FD stream ini
 *  ke setDataSource dan menutupnya sesudah decode. Null = tolak. */
internal fun openVideoNoFollow(
    file: File,
    isFsPathAllowed: (String) -> Boolean
): FileInputStream? {
    val canon = runCatching { file.canonicalPath }.getOrNull() ?: return null
    if (!isFsPathAllowed(canon)) return null
    val parent = file.parentFile ?: return null
    val parentCanon = File(canon).parent ?: return null
    val stream = runCatching { openNoFollowInput(file) }.getOrNull() ?: return null
    if (!dirStillCanonical(parent, parentCanon)) {
        runCatching { stream.close() }
        return null
    }
    return stream
}

internal fun videoThumb(
    ctx: Context,
    file: File? = null,
    uri: Uri? = null,
    isFsPathAllowed: (String) -> Boolean = { false }
): ThumbDecode {
    if (file == null && uri == null) return ThumbDecode.Failed
    val mmr = MediaMetadataRetriever()
    // Stream FD wajib hidup selama decode (issue #2466).
    var opened: FileInputStream? = null
    return try {
        if (file != null) {
            opened = openVideoNoFollow(file, isFsPathAllowed)
                ?: return ThumbDecode.Failed
            mmr.setDataSource(opened.fd)
        } else {
            mmr.setDataSource(ctx, uri)
        }
        // Decode langsung ke ukuran thumbnail (issue #1584): dulu
        // getFrameAtTime mendekode frame RESOLUSI PENUH (4K ≈ 33 MB
        // ARGB_8888) baru scaleDown ke 480 — ditambah salinan scaleDown,
        // puncaknya dua bitmap besar sekaligus. API 27+ mendekode
        // langsung ke 480x480; API 23-26 memakai jalur lama + scaleDown.
        val frame: Bitmap = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            mmr.getScaledFrameAtTime(
                1_000_000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, 480, 480
            )
        } else {
            mmr.getFrameAtTime(1_000_000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
        } ?: return ThumbDecode.Failed
        try {
            val scaled = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) frame
                else scaleDown(frame, 480)
            ThumbDecode.Ok(scaled)
        } catch (_: OutOfMemoryError) {
            runCatching { frame.recycle() }
            ThumbDecode.OutOfMemory
        }
    } catch (_: OutOfMemoryError) {
        // Dulu catch (Exception) tak menangkap Error ini: OOM lolos dari
        // videoThumb tanpa frame di-recycle, lalu dicatat sebagai gagal
        // permanen 30 menit (issue #1584).
        ThumbDecode.OutOfMemory
    } catch (_: Exception) {
        ThumbDecode.Failed
    } finally {
        runCatching { mmr.release() }
        runCatching { opened?.close() }
    }
}
