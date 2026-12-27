package com.tasirin.httpdownloadmanager.remote

import androidx.core.net.toUri
import android.content.ContentUris
import android.content.Context
import android.os.Build
import android.provider.MediaStore
import com.tasirin.httpdownloadmanager.util.MediaLibrary
import com.tasirin.httpdownloadmanager.util.StoragePrefs
import com.tasirin.httpdownloadmanager.util.dirStillCanonical
import com.tasirin.httpdownloadmanager.util.openNoFollowInput
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.text.Normalizer
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** Pembuat arsip ZIP (folder filesystem + folder media Android 10+). */
object ZipCreator {

    /** Kedalaman maksimum rekursi ZIP (anti symlink-cycle). */
    private const val MAX_ZIP_DEPTH = 64

    /** Buffer salin 64KB (default copyTo 8KB boros syscall untuk file besar). */
    private const val IO_BUF = 64 * 1024

    /** Batas total entri per arsip: folder raksasa di TV box bisa memblokir
     *  thread HTTP ber menit-menit / OOM bila tak dibatasi. */
    const val MAX_ZIP_ENTRIES = 5000

    /** Plafon baris kursor MediaStore yang dipindai zipMedia
     *  (issue #2461): baris tersaring/gagal-buka tidak memakan budget
     *  entri, jadi tanpa plafon baris koleksi raksasa tetap diiterasi
     *  sampai habis. Selaras plafon pindai server (50.000 x 4). */
    const val MAX_ZIP_SCAN_ROWS = 200_000

    /** Hasil zipTokens: entri yang sungguh tertulis + item terlewat
     *  (token yang tak menyumbang apa pun dan berkas yang terlewat di
     *  dalam folder token), untuk pelaporan jujur pemanggil (#874). */
    data class ZipTokensResult(val entriesWritten: Int, val skippedItems: Int)

    /** Akumulator jumlah entri yang sudah ditulis (diteruskan saat rekursi). */
    class ZipBudget(var count: Int = 0) {
        fun tryTake(): Boolean {
            if (count >= MAX_ZIP_ENTRIES) return false
            count++
            return true
        }
    }

    /** Ekstensi berkas yang isinya SUDAH terkompresi (video/audio modern,
     *  gambar, arsip): men-deflate-nya hanya membakar CPU untuk pengecilan
     *  ±0-2% (issue #1432). WAV sengaja di luar daftar — audio mentah
     *  masih mengecil banyak dengan deflate. */
    private val INCOMPRESSIBLE_ZIP_EXTS = setOf(
        "mp4", "m4v", "mkv", "webm", "avi", "mov", "3gp", "3g2", "ts", "m2ts",
        "mp3", "m4a", "aac", "ogg", "oga", "opus", "flac",
        "jpg", "jpeg", "png", "gif", "webp", "heic", "heif", "avif",
        "zip", "rar", "7z", "gz", "tgz", "bz2", "xz", "zst", "apk", "jar"
    )

    /** True bila entri bernama [name] berisi media/arsip terkompresi.
     *  Ekstensi = sesudah titik TERAKHIR (missingDelimiterValue "" agar
     *  nama tanpa titik tak dinilai dari nama utuhnya). Murni agar bisa
     *  di-unit-test; nilai harapan dibuktikan port Python 1:1
     *  (audit-dm-r14/port-1432.py). */
    internal fun isIncompressibleZipEntry(name: String): Boolean =
        name.substringAfterLast('.', "").lowercase(java.util.Locale.ROOT) in INCOMPRESSIBLE_ZIP_EXTS

    /** Bangun ZipEntry untuk satu berkas (issue #1432, kontrak diubah
     *  #1451): media terkompresi ditulis STORED (tanpa deflate) HANYA
     *  bila size + CRC-32-nya sudah tersedia dari sumber lain
     *  ([knownCrc]) — API ZipOutputStream mewajibkan keduanya lengkap
     *  SEBELUM putNextEntry. Versi #1432 memperoleh CRC lewat lintasan
     *  baca penuh terpisah atas berkas yang sama, sehingga tiap entri
     *  media besar dibaca dua kali per ZIP (baca CRC + baca salin);
     *  #1451 menghapus lintasan itu: tanpa CRC yang sudah diketahui,
     *  entri ditulis DEFLATED streaming (data descriptor, tanpa
     *  pra-baca). Saat ini belum ada sumber CRC lain di aplikasi, jadi
     *  STORED praktis nonaktif sampai sumber semacam itu ada — biaya
     *  yang kembali adalah CPU deflate per byte, bukan baca disk ganda.
     *  Berkas yang berubah di tengah salin tetap tertangkap verifikasi
     *  ukuran copyZipEntryVerified (doktrin #846/#958). Keputusan
     *  murni; nilai harapan dibuktikan port Python 1:1
     *  (audit-dm-r15/port-1451.py). */
    internal fun preparedZipEntry(
        name: String,
        knownSize: Long,
        knownCrc: Long? = null
    ): ZipEntry {
        if (knownSize >= 0 && knownCrc != null && isIncompressibleZipEntry(name)) {
            return ZipEntry(name).apply {
                method = ZipEntry.STORED
                size = knownSize
                compressedSize = knownSize
                crc = knownCrc
            }
        }
        // ZipEntry bawaan membawa method -1 (belum diset): putNextEntry
        // memang menambalnya menjadi DEFLATED, tetapi kontrak fungsi ini
        // adalah mengembalikan entri DEFLATED — tetapkan eksplisit agar
        // nilai method benar pada objeknya, bukan hasil tambalan hilir.
        return ZipEntry(name).apply { method = ZipEntry.DEFLATED }
    }

    /** Nama dari filesystem/MediaStore tidak boleh dipakai mentah sebagai
     *  path ZIP; normalisasi mencegah Zip Slip di extractor pihak ketiga. */
    internal fun safeEntryPath(path: String): String {
        // Satu pass StringBuilder: tanpa replace/split/map/join antara
        // (4 koleksi per file x 5000 entri). Hasil identik: '\\' -> '/',
        // segmen kosong/./.. dibuang, kontrol C0 -> '_'. Tambahan
        // (issue #1597): ':' -> '_' (segmen "C:" = drive letter absolut
        // di extractor Windows), titik/spasi AKHIR tiap segmen dipangkas
        // (Windows memangkasnya: "evil." ≡ "evil"), nama cadangan Windows
        // (CON/PRN/AUX/NUL/COM1-9/LPT1-9) diawali '_'.
        val out = StringBuilder(path.length)
        val n = path.length
        var i = 0
        while (i < n) {
            while (i < n && (path[i] == '/' || path[i] == '\\')) i++
            if (i >= n) break
            var j = i
            while (j < n && path[j] != '/' && path[j] != '\\') j++
            // Pangkas titik/spasi akhir segmen DULU: "..." -> kosong
            // (dibuang), ".. " -> ".." (dibuang), "evil. " -> "evil".
            var end = j
            while (end > i && (path[end - 1] == '.' || path[end - 1] == ' ')) end--
            val isDot = end - i == 1 && path[i] == '.'
            val isDotDot = end - i == 2 && path[i] == '.' && path[i + 1] == '.'
            if (!isDot && !isDotDot && end > i) {
                if (out.isNotEmpty()) out.append('/')
                if (isWindowsReservedStem(path, i, end)) out.append('_')
                var k = i
                while (k < end) {
                    val c = path[k]
                    out.append(if (c.code in 0x00..0x1F || c == ':') '_' else c)
                    k++
                }
            }
            i = j
        }
        return out.toString()
    }

    /** true bila segmen path [start, end) adalah nama cadangan Windows
     *  (issue #1597): CON/PRN/AUX/NUL atau COM1-9/LPT1-9, tanpa atau
     *  dengan ekstensi — dibandingkan case-insensitive atas stem
     *  (sebelum titik pertama). Murni. */
    internal fun isWindowsReservedStem(path: String, start: Int, end: Int): Boolean {
        var stemEnd = start
        while (stemEnd < end && path[stemEnd] != '.') stemEnd++
        val len = stemEnd - start
        if (len != 3 && len != 4) return false
        fun eq(a: Char, b: Char) = a.equals(b, ignoreCase = true)
        return when (len) {
            3 -> (eq(path[start], 'C') && eq(path[start + 1], 'O') && eq(path[start + 2], 'N')) ||
                (eq(path[start], 'P') && eq(path[start + 1], 'R') && eq(path[start + 2], 'N')) ||
                (eq(path[start], 'A') && eq(path[start + 1], 'U') && eq(path[start + 2], 'X')) ||
                (eq(path[start], 'N') && eq(path[start + 1], 'U') && eq(path[start + 2], 'L'))
            else -> ((eq(path[start], 'C') && eq(path[start + 1], 'O') && eq(path[start + 2], 'M')) ||
                (eq(path[start], 'L') && eq(path[start + 1], 'P') && eq(path[start + 2], 'T'))) &&
                path[start + 3] in '1'..'9'
        }
    }

    /** Identitas fisik berkas untuk dedup hardlink (issue #1894):
     *  "perangkat:inode" via Os.stat — hardlink berbagi inode yang sama
     *  walau canonical-nya berbeda; berkas berbeda di perangkat berbeda
     *  bisa berbagi nomor inode, jadi perangkat ikut dikunci. Stat gagal
     *  -> null (pemanggil jatuh ke dedup kanonik saja). Pola yang sama
     *  dengan thumbFileInode (ServerThumbnail) dan cap share
     *  (HttpControlServer): Os.stat dibungkus runCatching. Di uji JVM,
     *  Os.stat hanya stub yang melempar sehingga selalu null — uji
     *  memakai resolver suntikan (lihat ZipCreatorTest). */
    internal fun zipFileIdentity(file: File): String? = runCatching {
        val st = android.system.Os.stat(file.absolutePath)
        "${st.st_dev}:${st.st_ino}"
    }.getOrNull()

    // isFileAllowed wajib terakhir agar trailing lambda tetap jalan.
    // Mengembalikan (entri tertulis, berkas terlewat) agar pemanggil
    // bisa melaporkan isi arsip dengan jujur sampai granularitas anak
    // folder (issue #874). Penolakan penjaga (izin/kedalaman/siklus/
    // budget) adalah keputusan traversal, bukan 'terlewat', dan tidak
    // dihitung di sisi mana pun.
    fun zipFile(
        zos: ZipOutputStream,
        file: File,
        prefix: String,
        depth: Int = 0,
        seen: MutableSet<String> = mutableSetOf(),
        budget: ZipBudget = ZipBudget(),
        usedNames: MutableMap<String, Int> = mutableMapOf(),
        // Resolver identitas fisik disuntik (issue #1894): bawaan memakai
        // Os.stat (lihat zipFileIdentity); uji JVM menyuntik fileKey
        // karena Os.stat di JVM hanya stub yang melempar. Diletakkan
        // SEBELUM isFileAllowed agar pemanggil trailing-lambda yang ada
        // tetap mengikat ke isFileAllowed (parameter terakhir).
        fileIdentity: (File) -> String? = { f -> zipFileIdentity(f) },
        // Pembuka berkas disuntik (issue #2034): bawaan membuka atomik
        // O_RDONLY|O_NOFOLLOW lewat openNoFollowInput (pola #1945/#2003/
        // #2033) — symlink yang ditanam pada komponen akhir di antara
        // vonis kanonik dan buka membuat open gagal (ELOOP), bukan
        // menyajikan isi target luar root seperti File.inputStream()
        // polos. Uji JVM menyuntik { it.inputStream() } karena Os di
        // JVM hanya stub yang melempar (seperti fileIdentity di atas).
        // Diletakkan SEBELUM isFileAllowed agar pemanggil trailing-lambda
        // yang ada tetap mengikat ke isFileAllowed (parameter terakhir).
        openInput: (File) -> InputStream = { f -> openNoFollowInput(f) },
        isFileAllowed: (String) -> Boolean
    ): Pair<Int, Int> {
        // Izin dicek terhadap canonical path: symlink file di dalam root
        // yang menunjuk ke luar root lolos bila hanya absolutePath (lokasi
        // link) yang diperiksa, lalu inputStream() membaca target luar.
        val canonicalForAllow = runCatching { file.canonicalPath }.getOrNull()
        if (canonicalForAllow == null || !isFileAllowed(canonicalForAllow)) return 0 to 0
        // Symlink melingkar (folder menunjuk leluhurnya) membuat rekursi tak
        // berujung -> StackOverflow; hentikan via canonical + batas kedalaman.
        // Pakai ulang canonical di atas: resolusi kedua untuk File yang sama
        // hanya mengulang syscall tanpa informasi baru.
        if (depth > MAX_ZIP_DEPTH) return 0 to 0
        if (file.isDirectory) {
            if (!seen.add(canonicalForAllow)) return 0 to 0
        }
        // Dedupe seperti zipTokens/zipMedia: dua nama yang ternormalisasi
        // sama (kontrol C0 -> '_') membuat ZipException duplikat — cabang
        // file menelan diam-diam, cabang direktori menggugurkan seluruh ZIP.
        val entryPath = uniqueZipName(
            safeEntryPath(if (prefix.isEmpty()) file.name else "$prefix/${file.name}")
                .ifEmpty { return 0 to 0 },
            usedNames
        )
        // Budget diambil hanya saat entri SUNGGUH ditulis (issue #1062,
        // menyelaraskan jalur token): folder perantara tak-kosong tak
        // menjadi entri arsip, jadi mengambil budget untuknya membuat
        // plafon 5000 entri menyusut efektif dan hitungan budget tak
        // sebanding dengan entri tertulis yang dilaporkan.
        if (file.isDirectory) {
            // listFiles null = galat I/O, BUKAN folder kosong: menyamakan
            // keduanya mencatat folder berisi sebagai entri kosong
            // (issue #846). Gagalkan pembuatan ZIP secara terbuka.
            val children = try {
                file.listFiles()
            } catch (e: Exception) {
                throw IOException("Cannot list folder: " + file.name, e)
            } ?: throw IOException("Cannot list folder: " + file.name)
            if (children.isEmpty()) {
                if (!budget.tryTake()) return 0 to 0
                zos.putNextEntry(ZipEntry("$entryPath/"))
                zos.closeEntry()
                return 1 to 0
            }
            var written = 0
            var skipped = 0
            // Enumerasi dibatasi anggaran (issue #1596): dulu listFiles +
            // sortir atas SEMUA anak walau budget hampir habis — folder
            // 200 ribu berkas mengalokasikan + menyortir semuanya di
            // thread HTTP. Kini hanya sisa-anggaran terkecil yang diambil
            // (seleksi heap, pola #993); sisanya dihitung terlewat (#884)
            // tanpa pernah dikunjungi. Catatan: anak yang tak menulis
            // entri (mis. symlink ke luar root) tak memakan budget —
            // bila deretan awal penuh dengan anak seperti itu, ZIP bisa
            // memuat lebih sedikit dari kode lama; arahnya fail-closed
            // dan laporannya tetap jujur.
            val take = (MAX_ZIP_ENTRIES - budget.count).coerceAtLeast(0)
            val ordered = smallestChildren(children, take)
            skipped += children.size - ordered.size
            ordered.forEach { child ->
                // Anak sesudah plafon tak pernah dikunjungi rekursi:
                // hitung sebagai terlewat agar ekor budget tak hilang
                // dari laporan (issue #884).
                if (budget.count >= MAX_ZIP_ENTRIES) {
                    skipped++
                    return@forEach
                }
                val (w, s) = zipFile(zos, child, entryPath, depth + 1, seen, budget, usedNames, fileIdentity = fileIdentity, openInput = openInput, isFileAllowed = isFileAllowed)
                written += w
                skipped += s
            }
            return written to skipped
        } else if (file.isFile) {
            // Dedup isi (issue #1598): berkas yang kanonikalnya sudah
            // tertulis di arsip ini dilewati — dulu symlink ke berkas yang
            // sama menulis isinya N kali sampai plafon 256 MB lalu seluruh
            // ZIP gagal total. `seen` dipakai bersama direktori (siklus)
            // dan berkas: satu kanonikal = satu entri (yang pertama menang,
            // sisanya terlewat). Dicek SEBELUM buka + ambil budget supaya
            // duplikat tak memakan FD maupun jatah.
            if (!seen.add(canonicalForAllow)) return 0 to 1
            // Dedup hardlink (issue #1894): tiap hardlink punya canonical
            // berbeda sehingga cek di atas lolos, padahal isinya satu
            // berkas fisik yang sama — folder berisi 50 hardlink ke satu
            // video menulis isinya 50 kali. Identitas fisik
            // (perangkat+inode) ditanam ke `seen` yang sama dengan
            // prefiks "ino:": path kanonik selalu absolut berawalan '/',
            // jadi kunci ini tak bertabrakan dengan kunci direktori/
            // berkas. Dicek SEBELUM buka + ambil budget seperti cek
            // kanonik di atas. Stat gagal (identity null) jatuh ke
            // perilaku lama (dedup kanonik saja).
            val identity = fileIdentity(file)
            if (identity != null && !seen.add("ino:$identity")) return 0 to 1
            // Gagal MEMBUKA sumber = berkas terlewat (issue #866, selaras
            // #857 untuk token flat): berkas yang hilang di antara
            // listing dan buka tak boleh membunuh seluruh ZIP folder.
            // Bukaan lewat openInput (issue #2034): bawaan
            // openNoFollowInput (O_RDONLY|O_NOFOLLOW atomik, pola
            // #1945/#2003/#2033) — symlink yang ditukar di antara cek
            // kanonik di atas dan buka ini membuat open gagal (ELOOP)
            // dan berkas terlewat, bukan isi target luar root yang
            // ter-zip seperti File.inputStream() polos.
            val expected = file.length()
            // Verifikasi ulang kanonikal induk SESUDAH buka
            // (issue #2867, kelas parent-swap): O_NOFOLLOW hanya
            // menjaga komponen akhir; folder induk yang ditukar
            // symlink keluar root di antara cek dan buka membuat
            // buka membaca target luar. Pola sama dengan jalur
            // serve: buka dulu, nilai ulang induk, tutup + lewati
            // entri bila berubah — penukaran sebelum buka tertangkap
            // kanonikal segar yang berbeda, penukaran sesudah buka
            // tak berpengaruh karena stream terikat fd yang benar.
            // Induk tepercaya diturunkan dari kanonikal yang sudah
            // dinilai, bukan dihitung ulang dari path mentah.
            val parent = file.parentFile
            val parentCanon = File(canonicalForAllow).parent
            val opened = if (parent == null || parentCanon == null) {
                null
            } else {
                runCatching { openInput(file) }.getOrNull()
            }
            val input = if (opened != null && (parent == null ||
                    parentCanon == null ||
                    !dirStillCanonical(parent, parentCanon))
            ) {
                runCatching { opened.close() }
                null
            } else {
                opened
            }
            if (input == null) {
                // Lepas reservasi dedup yang sudah ditanam sebelum buka
                // (issue #2034): tanpa ini symlink yang terurut sebelum
                // berkas aslinya membayangi berkas itu — kanonik sudah
                // di `seen` tapi tak ada entri yang tertulis, sehingga
                // berkas yang sah ikut hilang dari arsip.
                seen.remove(canonicalForAllow)
                if (identity != null) seen.remove("ino:$identity")
                return 0 to 1
            }
            // Budget diambil sesudah sumber terbukti bisa dibuka:
            // berkas yang gagal buka (terlewat) tak menulis entri dan
            // tak boleh memakan jatah (issue #1062). Penolakan budget
            // adalah keputusan traversal (0 to 0), bukan terlewat.
            if (!budget.tryTake()) {
                runCatching { input.close() }
                return 0 to 0
            }
            // Kegagalan MENYALIN di tengah tetap TIDAK ditelan (issue
            // #846): entri tanpa ukuran/CRC di muka memakai data
            // descriptor, jadi salinan yang putus di tengah akan
            // difinalkan closeEntry sebagai berkas utuh bila ditelan.
            // Galat dibiarkan naik; createTempZip membuang seluruh ZIP
            // dan pemanggil menerima kegagalan yang jujur.
            // Entri ditulis DEFLATED streaming (issue #1451): STORED
            // hanya bila CRC sudah tersedia dari sumber lain — File
            // tidak menyediakannya, dan lintasan CRC terpisah #1432
            // dihapus karena membaca berkas besar dua kali.
            zos.putNextEntry(preparedZipEntry(entryPath, expected))
            try {
                input.use { copyZipEntryVerified(it, zos, expected, true, file.name) }
            } finally {
                runCatching { zos.closeEntry() }
            }
            return 1 to 0
        }
        // Bukan berkas maupun folder lagi (hilang di antara listing
        // dan gilirannya): terlewat, bukan fatal.
        return 0 to 1
    }

    /** ZIP daftar token media (dipakai /api/media_zip: unduh banyak foto/video,
     *  file, atau folder filesystem secara rekursif). */
    // Mengembalikan hitungan entri tertulis + item terlewat
    // (issue #864, diperdalam #874): keputusan lewati di dalam sini
    // (token rusak, tak diizinkan, gagal buka #857, budget habis,
    // berkas terlewat di dalam folder) sebelumnya hilang tanpa jejak
    // sehingga pemanggil tak bisa melaporkan yang gugur.
    fun zipTokens(
        zos: ZipOutputStream,
        tokens: List<String>,
        context: Context,
        isFileAllowed: (String) -> Boolean,
        isUriAllowed: (android.net.Uri) -> Boolean = { false },
        // Pembuka berkas disuntik (issue #2034): sama seperti openInput
        // di zipFile — bawaan openNoFollowInput (O_RDONLY|O_NOFOLLOW
        // atomik). Diletakkan TERAKHIR karena pemanggil produksi
        // (HttpControlServer.mediaZip) mengoper lima argumen pertama
        // secara posisional; uji JVM menyuntik { it.inputStream() }
        // karena Os di JVM hanya stub yang melempar.
        openInput: (File) -> InputStream = { f -> openNoFollowInput(f) }
    ): ZipTokensResult {
        val used = mutableMapOf<String, Int>()
        val budget = ZipBudget()
        var entriesWritten = 0
        var skippedItems = 0
        tokens.forEachIndexed { index, token ->
            if (budget.count >= MAX_ZIP_ENTRIES) {
                // Token sisa sesudah plafon tak pernah dikunjungi:
                // hitung semuanya sebagai terlewat (issue #884).
                skippedItems += tokens.size - index
                return ZipTokensResult(entriesWritten, skippedItems)
            }
            val raw = MediaLibrary.decodeToken(token, StoragePrefs.serverSessionSecret(context))
            if (raw == null) {
                skippedItems++
                return@forEachIndexed
            }
            // Galat I/O di dalam blok (baca sumber putus, listFiles gagal)
            // TIDAK ditelan runCatching ini: ia dilempar ulang sesudah
            // blok agar seluruh ZIP gagal secara terbuka (issue #846).
            // Keputusan lewati-token lain (izin, token rusak) tetap di
            // dalam blok seperti sebelumnya.
            val outcome = runCatching {
                val name: String
                val input: java.io.InputStream?
                var expectedSize = -1L
                var expectedStrictZero = false
                if (raw.startsWith("f:")) {
                    val f = File(raw.removePrefix("f:"))
                    val canon = runCatching { f.canonicalPath }.getOrNull()
                    if (canon == null || !isFileAllowed(canon)) {
                        skippedItems++
                        return@forEachIndexed
                    }
                    if (f.isDirectory) {
                        // Nama folder mentah tak boleh jadi prefix entri: folder
                        // bernama ".."/backslash/karakter kontrol lolos sebagai
                        // path traversal di extractor pihak ketiga (cabang file
                        // tunggal di bawah sudah lewat safeEntryPath).
                        val root = tokenDirRootName(f.name, used)
                        // listFiles gagal = galat I/O, bukan folder kosong
                        // (issue #846): lempar agar ditangkap outcome dan
                        // dilempar ulang sebagai kegagalan ZIP.
                        val children = try {
                            f.listFiles()
                        } catch (e: Exception) {
                            throw IOException("Cannot list folder: " + f.name, e)
                        } ?: throw IOException("Cannot list folder: " + f.name)
                        // seen + usedNames dipakai bersama seluruh sibling: map
                        // fresh per child membuat nama ternormalisasi kembar
                        // (kontrol C0 -> '_') menimpa entri duplikat sehingga
                        // ZipException lalu file hilang diam-diam, dan symlink
                        // ke target sama di-zip berulang sia-sia. Folder akar
                        // sendiri ditanam ke seen sejak awal: tanpa itu
                        // symlink di dalam yang menunjuk balik ke akar lolos
                        // sebagai belum-dikunjungi dan seluruh isi folder
                        // tersalin lagi satu tingkat (issue #454).
                        val dirSeen = mutableSetOf(canon)
                        val dirUsed = mutableMapOf<String, Int>()
                        var dirWritten = 0
                        // Folder kosong tetap menulis entri foldernya
                        // sendiri (issue #962), sejajar zipFile: tanpa
                        // ini token folder kosong menghasilkan ZIP
                        // 0-entri yang tersaji sebagai sukses.
                        if (children.isEmpty() && budget.tryTake()) {
                            zos.putNextEntry(ZipEntry("$root/"))
                            zos.closeEntry()
                            dirWritten = 1
                        }
                        // Enumerasi dibatasi anggaran (issue #1596):
                        // sama seperti zipFile — hanya sisa-anggaran
                        // terkecil yang diambil (seleksi heap); sisanya
                        // dihitung terlewat (#884) tanpa dikunjungi.
                        val take = (MAX_ZIP_ENTRIES - budget.count).coerceAtLeast(0)
                        val ordered = smallestChildren(children, take)
                        skippedItems += children.size - ordered.size
                        ordered.forEach { child ->
                            // Anak sesudah plafon: terlewat, dihitung
                            // (issue #884); label kembali ke loop anak
                            // ini, bukan loop token.
                            if (budget.count >= MAX_ZIP_ENTRIES) {
                                skippedItems++
                                return@forEach
                            }
                            val (w, s) = zipFile(zos, child, root, depth = 1, seen = dirSeen, isFileAllowed = isFileAllowed, budget = budget, usedNames = dirUsed, openInput = openInput)
                            dirWritten += w
                            skippedItems += s
                        }
                        entriesWritten += dirWritten
                        // Folder yang tak menulis satu entri pun (kosong
                        // atau seluruh anaknya gugur) adalah item
                        // terlewat, bukan kontributor (issue #873).
                        if (dirWritten == 0) skippedItems++
                        return@runCatching
                    }
                    // canon + izin sudah diverifikasi di atas untuk File yang
                    // sama: tanpa resolusi canonical dan cek izin kedua.
                    name = f.name
                    // Gagal MEMBUKA sumber = token terlewat (issue #857):
                    // berkas yang hilang di antara listing dan buka tak
                    // boleh membunuh seluruh batch. Yang menggagalkan
                    // ZIP hanya gagal MENYALIN di tengah (issue #846).
                    if (f.isFile) {
                        expectedSize = f.length()
                        expectedStrictZero = true
                    }
                    // Verifikasi ulang kanonikal induk SESUDAH buka
                    // (issue #2867): sama seperti zipFile — buka
                    // dulu, nilai ulang induk, tutup + lewati token
                    // bila berubah; induk tepercaya dari kanonikal
                    // yang sudah dinilai.
                    val tokenParent = f.parentFile
                    val tokenParentCanon = File(canon).parent
                    val openedToken = if (f.isFile && tokenParent != null &&
                        tokenParentCanon != null
                    ) {
                        // Bukaan lewat openInput (issue #2034): bawaan
                        // openNoFollowInput (O_RDONLY|O_NOFOLLOW atomik,
                        // pola #1945/#2003/#2033) — symlink yang ditukar
                        // di antara cek kanonik di atas dan buka ini
                        // membuat open gagal (ELOOP) dan token terlewat
                        // (#857), bukan isi target luar root yang ter-zip.
                        runCatching { openInput(f) }.getOrNull()
                    } else null
                    input = if (openedToken != null && (tokenParent == null ||
                            tokenParentCanon == null ||
                            !dirStillCanonical(tokenParent, tokenParentCanon))
                    ) {
                        runCatching { openedToken.close() }
                        null
                    } else {
                        openedToken
                    }
                } else {
                    if (!raw.startsWith("u:")) {
                        skippedItems++
                        return@forEachIndexed
                    }
                    val uri = raw.removePrefix("u:").toUri()
                    if (!isUriAllowed(uri)) {
                        skippedItems++
                        return@forEachIndexed
                    }
                    name = displayNameFor(context, uri)
                    expectedSize = mediaUriSize(context, uri)
                    input = runCatching {
                        context.contentResolver.openInputStream(uri)
                    }.getOrNull()
                }
                if (input == null) {
                    skippedItems++
                    return@runCatching
                }
                // Konsumsi budget juga di jalur file tunggal: tanpa ini guard
                // MAX_ZIP_ENTRIES mati untuk daftar token flat (hanya rekursi
                // direktori via zipFile yang memanggil tryTake). Stream yang
                // sudah dibuka wajib ditutup di jalur budget habis (#233):
                // return polos membocorkan satu FD per token sisa.
                if (!budget.tryTake()) {
                    runCatching { input.close() }
                    skippedItems++
                    return@forEachIndexed
                }
                val entry = uniqueZipName(safeEntryPath(name).ifEmpty { "file" }, used)
                // Tanpa runCatching: salinan yang putus harus menggagalkan
                // ZIP, bukan memfinalkan entri terpotong (issue #846).
                // Ukuran menurut semantik cabangnya: berkas = >= 0
                // otoritatif, provider = hanya > 0 (0 berarti tak
                // diketahui). Tanpa CRC dari sumber lain entri menjadi
                // DEFLATED streaming (issue #1451).
                val knownSize = if (expectedStrictZero) expectedSize
                    else if (expectedSize > 0) expectedSize else -1L
                zos.putNextEntry(preparedZipEntry(entry, knownSize))
                try {
                    input.use { copyZipEntryVerified(it, zos, expectedSize, expectedStrictZero, name) }
                } finally {
                    runCatching { zos.closeEntry() }
                }
                entriesWritten++
            }
            // Lempar ulang eksepsi APA PUN (issue #1156): saringan lama
            // yang hanya melempar IOException menelan eksepsi runtime
            // provider (DeadObjectException/SecurityException) di tengah
            // salin, sehingga finally tetap closeEntry dan entri
            // terpotong terfinalisasi sebagai sukses — melanggar doktrin
            // #846 di blok yang sama. Lewati-entri yang disengaja (gagal
            // buka per token) sudah terbungkus runCatching di dalam blok,
            // sejajar zipMedia.
            outcome.exceptionOrNull()?.let { throw it }
        }
        return ZipTokensResult(entriesWritten, skippedItems)
    }

    /** Salin isi satu entri lalu verifikasi jumlah byte tersalin
     *  terhadap ukuran sumber yang ditangkap sebelumnya (issue #958):
     *  berkas yang berubah ukuran di tengah salin berakhir pada EOF
     *  dini secara bersih dan dulu difinalkan sebagai entri utuh.
     *  Ketidakcocokan melempar IOException — ZIP gagal dengan jujur,
     *  selaras doktrin #846. Ukuran dianggap diketahui bila > 0, atau
     *  >= 0 bila [strictZero] (jalur berkas: File.length otoritatif,
     *  termasuk 0; provider MediaStore bisa melaporkan 0 untuk berkas
     *  valid sehingga 0 di sana berarti tak diketahui). */
    private fun copyZipEntryVerified(
        input: java.io.InputStream,
        zos: ZipOutputStream,
        expected: Long,
        strictZero: Boolean,
        name: String
    ) {
        val copied = input.copyTo(zos, IO_BUF)
        val known = if (strictZero) expected >= 0 else expected > 0
        if (known && copied != expected) {
            throw IOException("File changed while zipping: $name")
        }
    }

    /** Jumlah ukuran sumber ZIP dengan jalan-pintas ambang (issue #1890):
     *  penjaga pra-cek "ZIP too large" butuh total ukuran sumber SEBELUM
     *  satu byte pun ditulis — tanpa membaca/mengompres apa pun. Ukuran
     *  tak diketahui (-1) membuat total tak pasti: ditandai terpotong
     *  agar pemanggil menolak seperti angka terpotong plafon (doktrin
     *  #415), bukan menjumlahnya sebagai 0. Iterasi berhenti begitu
     *  total melewati ambang: folder raksasa tak perlu dipindai sampai
     *  habis hanya untuk membuktikan ia terlalu besar. Murni agar bisa
     *  di-unit-test. */
    internal fun sumZipSourceSizes(sizes: Sequence<Long>, maxBytes: Long): Pair<Long, Boolean> {
        var total = 0L
        var truncated = false
        for (size in sizes) {
            if (size < 0) {
                truncated = true
                continue
            }
            // Penjumlahan jenuh (issue #2806): ukuran sparse
            // Long.MAX_VALUE sesudah entri kecil tak boleh meluap
            // negatif dan meloloskan pra-cek ambang.
            total = ServerSecurity.saturatingAddSizes(total, size)
            if (total > maxBytes) break
        }
        return total to truncated
    }

    internal fun mediaUriSize(context: Context, uri: android.net.Uri): Long = runCatching {
        val projection = arrayOf(MediaStore.MediaColumns.SIZE)
        context.contentResolver.query(uri, projection, null, null, null)?.use { c ->
            if (c.moveToFirst()) {
                val idx = c.getColumnIndex(MediaStore.MediaColumns.SIZE)
                if (idx >= 0) c.getLong(idx) else -1L
            } else {
                -1L
            }
        } ?: -1L
    }.getOrDefault(-1L)

    private fun displayNameFor(context: Context, uri: android.net.Uri): String = runCatching {
        val projection = arrayOf(MediaStore.MediaColumns.DISPLAY_NAME)
        context.contentResolver.query(uri, projection, null, null, null)?.use { c ->
            if (c.moveToFirst()) {
                val idx = c.getColumnIndex(MediaStore.MediaColumns.DISPLAY_NAME)
                if (idx >= 0) c.getString(idx) else null
            } else {
                null
            }
        }
    }.getOrNull()?.takeIf { it.isNotBlank() }
        ?: uri.lastPathSegment?.substringAfterLast('/')
        ?: "file"

    /** Nama root arsip untuk token direktori: disanitasi seperti entri
     *  lain agar tak menjadi vektor traversal. Murni agar bisa di-unit-test. */
    internal fun tokenDirRootName(dirName: String, used: MutableMap<String, Int>): String =
        uniqueZipName(safeEntryPath(dirName).ifEmpty { "folder" }, used)

    /** Cap isi sumber ZIP filesystem (issue #961; dipindah dari
     *  HttpControlServer pada issue #979 agar terjangkau uji JVM —
     *  fungsi ini hanya bergantung java.io.File): berkas tunggal =
     *  ukuran+mtime; folder = lipatan (path, ukuran, mtime) seluruh isi
     *  yang terjangkau jalan kaki rekursif terbatas, dengan himpunan
     *  kanonik anti-putaran symlink seperti zipFile. Jalan kaki stat
     *  murni (tanpa baca isi) — jauh lebih murah daripada membuat ZIP,
     *  dan pada cache-hit ia menggantikan pembuatan ulang itu. */
    // Urutan total nama untuk semua sortir jalan kaki cap
    // (issue #1005): ignoreCase, seri dipecah case-sensitive —
    // tanpa pemecah seri, pasangan A.txt/a.txt mengikuti urutan
    // listFiles() yang tak dijamin API dan cap bisa berdenyut.
    private val stampNameOrder = Comparator<File> { a, b ->
        val c = a.name.compareTo(b.name, ignoreCase = true)
        if (c != 0) c else a.name.compareTo(b.name)
    }

    /** Anak direktori terkecil menurut urutan nama (issue #1596):
     *  seleksi heap terbatas (pola #993 di fase dangkal cap) — listFiles
     *  + sortir penuh atas SEMUA anak membebani thread HTTP walau budget
     *  entri sudah hampir habis. Hanya `limit` terkecil yang dipertahankan
     *  (terurut); sisanya dihitung terlewat oleh pemanggil. Murni
     *  (File polos) agar bisa di-unit-test. */
    internal fun smallestChildren(children: Array<File>, limit: Int): List<File> {
        if (limit <= 0) return emptyList()
        if (children.size <= limit) return children.sortedWith(stampNameOrder)
        val heap = java.util.PriorityQueue<File>(limit, stampNameOrder.reversed())
        for (child in children) {
            val top = heap.peek()
            if (heap.size < limit) {
                heap.add(child)
            } else if (top != null && stampNameOrder.compare(child, top) < 0) {
                heap.poll()
                heap.add(child)
            }
        }
        return heap.sortedWith(stampNameOrder)
    }

    internal fun zipFsSourceStamp(root: File): String {
        if (root.isFile) return "f" + root.length() + ":" + root.lastModified()
        if (!root.isDirectory) return "none"
        var hash = -3750763034362895579L
        var count = 0
        var truncated = false
        val seen = mutableSetOf<String>()
        val stack = ArrayDeque<File>()
        stack.add(root)
        while (stack.isNotEmpty() && !truncated) {
            val dir = stack.removeLast()
            val canon = runCatching { dir.canonicalPath }.getOrNull() ?: dir.absolutePath
            if (!seen.add(canon)) continue
            // Anak diurutkan lebih dulu (issue #980): listFiles tak
            // menjamin urutan dan lipatan hash peka-urutan — tanpa ini
            // cap folder yang diam bisa berdenyut antarpermintaan.
            // Pola pengurutan yang sama dengan zipFile. Enumerasi
            // dibatasi anggaran (issue #1596): sortir penuh atas semua
            // anak walau cap 8192 hampir habis diganti seleksi heap
            // atas sisa-anggaran terkecil — lipatannya identik (kode
            // lama berhenti melipat tepat di cap yang sama).
            val stampTake = (ZIP_STAMP_MAX_ENTRIES - count).coerceAtLeast(0)
            val children = dir.listFiles()?.let { smallestChildren(it, stampTake) } ?: continue
            for (child in children) {
                if (count >= ZIP_STAMP_MAX_ENTRIES) {
                    truncated = true
                    break
                }
                count++
                hash = zipStampFold(hash, child.absolutePath)
                hash = zipStampFold(hash, child.length().toString())
                hash = zipStampFold(hash, child.lastModified().toString())
                if (child.isDirectory) stack.add(child)
            }
            // Cap tercapai tepat di akhir lipatan (issue #1596): tanpa ini
            // putaran berikut memproses direktori terantre dengan take 0
            // tanpa pernah menandai truncated.
            if (count >= ZIP_STAMP_MAX_ENTRIES) truncated = true
        }
        if (truncated) {
            // Subpohon yang tak sempat dibuka tetap dilipat dangkal
            // (issue #972): path+ukuran+mtime direktori yang masih
            // terantre menangkap perubahan struktural di sana tanpa
            // biaya membukanya satu per satu. Anak langsung direktori
            // terantre ikut dilipat (issue #981, terbatas anggaran
            // yang sama) agar perubahan satu tingkat di bawahnya —
            // tambah/hapus berkas di sana — ikut menggerakkan cap;
            // perubahan isi berkas yang sudah ada di kedalaman itu
            // tetap di luar jangkauan cap dangkal.
            var shallowBudget = ZIP_STAMP_MAX_ENTRIES
            while (stack.isNotEmpty()) {
                val queued = stack.removeLast()
                hash = zipStampFold(hash, queued.absolutePath)
                hash = zipStampFold(hash, queued.length().toString())
                hash = zipStampFold(hash, queued.lastModified().toString())
                if (shallowBudget > 0) {
                    val kidArr = queued.listFiles()
                    if (kidArr != null) {
                        // Agregat atas SEMUA anak (issue #1223): seleksi
                        // nama-terkecil di bawah hanya melipat sebagian
                        // anak, jadi perubahan pada anak di luar seleksi
                        // (urutan nama besar) tak menggerakkan cap.
                        // Jumlah anak + total ukuran + mtime maksimum
                        // murah dihitung dari array yang sudah diambil
                        // ini (iterasi yang sama seperti seleksi heap)
                        // dan menutup celah itu; isi cucu di kedalaman
                        // >=2 tetap di luar jangkauan cap dangkal.
                        // Agregat dibatasi (issue #1861): loop ini dulu
                        // mengiterasi SELURUH isi direktori tanpa batas,
                        // padahal jalan kaki utama dibatasi
                        // ZIP_STAMP_MAX_ENTRIES — satu request atas folder
                        // raksasa memblokir worker hanya untuk menghitung
                        // cap. Agregat kini dihitung atas paling banyak
                        // ZIP_STAMP_MAX_ENTRIES anak, dipilih yang
                        // namanya TERBESAR (heap terbatas, pola yang sama
                        // dengan seleksi di bawah): anak terkecil sudah
                        // dilipat individual, jadi agregat harus menutup
                        // ekor urutan nama — di sanalah perubahan
                        // ukuran/mtime yang hanya tercakup agregat
                        // (#1223) tinggal. Cap mentah dalam urutan
                        // listFiles() TIDAK dipakai: urutan itu acak per
                        // filesystem, sehingga anak ekor bisa lolos dari
                        // agregat dan tes #1223 jadi gagal bergantung
                        // filesystem. Jumlah anak penuh tetap dilipat
                        // lewat kidArr.size (murah, tanpa iterasi), jadi
                        // tambah/hapus berkas di luar batas tetap
                        // menggerakkan cap; yang tak lagi tertangkap
                        // hanya perubahan ukuran/mtime anak di tengah
                        // urutan nama — tradeoff yang sama dengan jalan
                        // kaki utama.
                        val aggKids: List<File> = if (kidArr.size <= ZIP_STAMP_MAX_ENTRIES) {
                            kidArr.asList()
                        } else {
                            val order = stampNameOrder
                            val heap = java.util.PriorityQueue<File>(
                                ZIP_STAMP_MAX_ENTRIES, order
                            )
                            for (kid in kidArr) {
                                val top = heap.peek()
                                if (heap.size < ZIP_STAMP_MAX_ENTRIES) {
                                    heap.add(kid)
                                } else if (top != null && order.compare(kid, top) > 0) {
                                    heap.poll()
                                    heap.add(kid)
                                }
                            }
                            heap.sortedWith(order)
                        }
                        var sizeSum = 0L
                        var maxMtime = 0L
                        for (kid in aggKids) {
                            sizeSum += kid.length()
                            val mt = kid.lastModified()
                            if (mt > maxMtime) maxMtime = mt
                        }
                        hash = zipStampFold(hash, "kids:" + kidArr.size)
                        hash = zipStampFold(hash, sizeSum.toString())
                        hash = zipStampFold(hash, maxMtime.toString())
                        // Seleksi terbatas mengikuti sisa anggaran
                        // (issue #993): anak jauh melampaui anggaran
                        // jangan disortir penuh — cukup ambil yang
                        // terkecil menurut urutan nama (hasil lipatan
                        // identik dengan awalan sortir penuh, biaya
                        // terikat anggaran, bukan ukuran direktori).
                        val kids: List<File> = if (kidArr.size <= shallowBudget) {
                            kidArr.sortedWith(stampNameOrder)
                        } else {
                            val order = stampNameOrder
                            val heap = java.util.PriorityQueue<File>(
                                shallowBudget, order.reversed()
                            )
                            for (kid in kidArr) {
                                val top = heap.peek()
                                if (heap.size < shallowBudget) {
                                    heap.add(kid)
                                } else if (top != null && order.compare(kid, top) < 0) {
                                    heap.poll()
                                    heap.add(kid)
                                }
                            }
                            heap.sortedWith(order)
                        }
                        for (kid in kids) {
                            shallowBudget--
                            hash = zipStampFold(hash, kid.absolutePath)
                            hash = zipStampFold(hash, kid.length().toString())
                            hash = zipStampFold(hash, kid.lastModified().toString())
                        }
                    }
                }
            }
        }
        return "d" + count + ":" + hash + ":" + (if (truncated) "t" else "c") +
            ":" + root.lastModified()
    }

    private const val ZIP_STAMP_MAX_ENTRIES = 8192

    /** Satu langkah lipat hash FNV-1a 64 untuk cap sumber ZIP
     *  (issue #961); di sini — bukan di HttpControlServer — agar
     *  terjangkau uji JVM (issue #973). Murni: tanpa I/O/Android. */
    internal fun zipStampFold(hash: Long, text: String): Long {
        var h = hash
        for (ch in text) {
            h = h xor ch.code.toLong()
            h *= 1099511628211L
        }
        return h
    }

    /** Kunci keunikan nama entri (issue #3055): terlipat kapital
     *  + normalisasi NFC, karena arsip diekstrak ke filesystem
     *  tak peka kapital (Windows/FAT/exFAT) dan tak peka
     *  normalisasi (macOS) — `A.txt`/`a.txt`/`A.TXT` yang sah
     *  berdampingan di ext4/Android saling menimpa di sana dan
     *  satu berkas hilang diam-diam. */
    private fun zipNameFoldKey(name: String): String =
        Normalizer.normalize(name, Normalizer.Form.NFC)
            .lowercase(Locale.ROOT)

    internal fun uniqueZipName(base: String, used: MutableMap<String, Int>): String {
        val key = zipNameFoldKey(base)
        val count = used.getOrDefault(key, 0)
        used[key] = count + 1
        if (count == 0) return base
        var dot = base.lastIndexOf('.')
        // Titik di komponen folder bukan ekstensi berkas daun.
        if (dot < base.lastIndexOf('/')) dot = -1
        // Nama HASIL wajib ikut terdaftar (issue #912): tanpa ini berkas
        // literal bernama "movie (1).mp4" bertabrakan dengan hasil dedupe
        // "movie.mp4" kedua, dan putNextEntry melempar duplicate entry
        // yang menggagalkan seluruh ZIP. Nomor dinaikkan sampai kandidat
        // benar-benar bebas; urutan tanpa tabrakan menghasilkan nama
        // yang persis sama dengan perilaku lama.
        var n = count
        var candidate = suffixedZipName(base, dot, n)
        while (used.getOrDefault(zipNameFoldKey(candidate), 0) > 0) {
            n++
            candidate = suffixedZipName(base, dot, n)
        }
        used[zipNameFoldKey(candidate)] = 1
        return candidate
    }

    private fun suffixedZipName(base: String, dot: Int, n: Int): String =
        if (dot > 0) {
            base.substring(0, dot) + " ($n)" + base.substring(dot)
        } else {
            "$base ($n)"
        }

    // Mengembalikan (entri tertulis, entri terlewat) seperti zipFile
    // agar fsZip bisa melaporkan isi arsipnya dengan jujur (issue #886).
    fun zipMedia(zos: ZipOutputStream, relative: String, context: Context): Pair<Int, Int> {
        if (Build.VERSION.SDK_INT < 29) return 0 to 0
        // Normalisasi yang sama dengan penjaga izin/akar (issue #2508):
        // folder yang dicari wajib folder yang dinilai izin.
        val base = ServerSecurity.normalizeMediaRelativePath(relative)
        val folder = base + "/"
        val resolver = context.contentResolver
        val collection = MediaLibrary.mediaCollectionForRoot(base)
        val projection = arrayOf(
            MediaStore.MediaColumns._ID,
            MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.RELATIVE_PATH,
            MediaStore.MediaColumns.SIZE
        )
        // folder dari request: escape wildcard LIKE agar "%"/"_" di nama
        // folder tidak menjaring direktori lain di luar folder terpilih.
        val likeArg = ServerSecurity.escapeLike(folder) + "%"
        // Batas entri + dedup nama seperti zipTokens/zipFile: folder media
        // raksasa tanpa budget memblokir thread HTTP ber menit-menit, dan
        // DISPLAY_NAME duplikat (diizinkan MediaStore) membuat ZipException
        // duplikat sehingga file kedua hilang diam-diam.
        val used = mutableMapOf<String, Int>()
        val budget = ZipBudget()
        // Galat I/O dari salinan di dalam dilempar ulang sesudah blok
        // (issue #846). Kegagalan QUERY (provider melempar / cursor null)
        // kini juga menggagalkan ZIP (issue #858): sebelumnya ia
        // menghasilkan ZIP kosong 22 byte yang disajikan sebagai sukses
        // dan ter-cache 60 detik. Folder yang sungguh kosong tetap sah
        // (query sukses, nol baris cocok).
        var queryFailed = false
        var written = 0
        var skipped = 0
        val outcome = runCatching {
            val cursor = try {
                resolver.query(
                    collection, projection,
                    "${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ? ESCAPE '\\'",
                    arrayOf(likeArg), null
                )
            } catch (e: Exception) {
                null
            }
            if (cursor == null) queryFailed = true
            cursor?.use { c ->
                val iId = c.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)
                val iName = c.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME)
                val iRel = c.getColumnIndexOrThrow(MediaStore.MediaColumns.RELATIVE_PATH)
                val iSize = c.getColumnIndex(MediaStore.MediaColumns.SIZE)
                var scannedRows = 0
                while (c.moveToNext()) {
                    if (++scannedRows > MAX_ZIP_SCAN_ROWS) {
                        // Sisa baris terhitung terlewat (jujur), bukan
                        // diiterasi tanpa batas (issue #2461).
                        if (c.count > 0) skipped += c.count - c.position
                        break
                    }
                    // Baris tersaring dihitung terlewat dan TIDAK memakan
                    // budget (issue #1141, menyelaraskan doktrin #1062/
                    // #884 di jalur lain berkas ini): saringan ini nyata —
                    // LIKE SQL tak peka huruf sedangkan startsWith peka,
                    // jadi baris beda kapital dari folder selalu ada.
                    val relPath = c.getString(iRel)
                    val name = c.getString(iName)
                    if (relPath == null || name == null || !relPath.startsWith(folder)) {
                        skipped++
                        continue
                    }
                    val dirPart = relPath.removePrefix(folder).trimEnd('/')
                    val rawEntry = safeEntryPath(if (dirPart.isEmpty()) name else "$dirPart/$name")
                    if (rawEntry.isEmpty()) {
                        skipped++
                        continue
                    }
                    val entry = uniqueZipName(rawEntry, used)
                    // Gagal MEMBUKA entri = entri terlewat (selaras
                    // issue #857); gagal MENYALIN di tengah tetap fatal.
                    val itemUri = ContentUris.withAppendedId(collection, c.getLong(iId))
                    val input = runCatching {
                        resolver.openInputStream(itemUri)
                    }.getOrNull()
                    if (input == null) {
                        skipped++
                    } else {
                        // Budget diambil sesudah sumber terbukti bisa
                        // dibuka dan hanya untuk entri yang sungguh akan
                        // ditulis (pola zipFile, issue #1062). Penolakan
                        // budget: stream wajib ditutup, baris ini dan
                        // sisanya terhitung terlewat (issue #884).
                        if (!budget.tryTake()) {
                            runCatching { input.close() }
                            if (c.count > 0) skipped += c.count - c.position
                            break
                        }
                        val expected = if (iSize >= 0) {
                            runCatching { c.getLong(iSize) }.getOrDefault(-1L)
                        } else {
                            -1L
                        }
                        input.use {
                            // Tanpa runCatching: stream MediaStore yang putus
                            // di tengah tidak boleh memfinalkan entri
                            // terpotong sebagai berkas utuh (issue #846).
                            // Media galeri ditulis DEFLATED streaming
                            // (issue #1451): MediaStore tak menyediakan
                            // CRC, dan membuka stream URI kedua kali hanya
                            // untuk CRC adalah baca ganda yang dihapus.
                            zos.putNextEntry(
                                preparedZipEntry(entry, if (expected > 0) expected else -1L)
                            )
                            try {
                                copyZipEntryVerified(it, zos, expected, false, name)
                            } finally {
                                runCatching { zos.closeEntry() }
                            }
                        }
                        written++
                    }
                }
            }
        }
        if (queryFailed) throw IOException("MediaStore query failed for $folder")
        // Pengecualian APA PUN yang mengakhiri blok cursor secara
        // abnormal menggagalkan ZIP (issue #867): sebelumnya hanya
        // IOException yang dilempar ulang, jadi iterasi yang putus
        // (SQLiteException provider) menghasilkan arsip PARSIAL yang
        // disajikan sukses dan ter-cache, dan getColumnIndexOrThrow
        // yang gagal menghasilkan arsip KOSONG yang sama — bug asal
        // #858 lewat pintu lain. Lewati-entri yang disengaja (gagal
        // buka per entri) sudah terbungkus runCatching di dalam blok.
        outcome.exceptionOrNull()?.let { throw it }
        return written to skipped
    }
}
