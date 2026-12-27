package com.tasirin.httpdownloadmanager.util

import java.util.Locale

object FileNames {

    private const val UNIQUE_MAX_SUFFIX = 999

    /** Nama [fileName] bersufiks " ([suffix])" sebelum ekstensi,
     *  dipangkas agar muat batas byte filesystem 255 (issue #2480).
     *  Dipakai fallback keunikan yang tak bisa memeriksa kandidat ke
     *  provider: sufiks acak pemanggil membuat tabrakan praktis
     *  mustahil, tak seperti kandidat deterministik " (1)" yang bisa
     *  sudah dipakai (issue #2576). */
    fun suffixed(fileName: String, suffix: String): String =
        candidate(fileName, " ($suffix)")

    private fun candidate(fileName: String, suffix: String): String {
        val dot = fileName.lastIndexOf('.')
        val base = if (dot > 0) fileName.substring(0, dot) else fileName
        val ext = if (dot > 0) fileName.substring(dot) else ""
        val suffixBytes = suffix.toByteArray(Charsets.UTF_8).size
        val extBytes = ext.toByteArray(Charsets.UTF_8).size
        // Ekstensi yang sendirinya nyaris memenuhi batas byte
        // (issue #2550): budget basis negatif dan kandidat lama
        // " (1)" + ekstensi tetap >255 byte. Ekstensi raksasa
        // diperlakukan sebagai bagian nama biasa (sejajar safe()):
        // nama utuh dipangkas per byte lalu sufiks di ekor.
        if (extBytes + suffixBytes >= 255) {
            return truncateToBytes(fileName, 255 - suffixBytes) + suffix
        }
        return truncateToBytes(base, 255 - suffixBytes - extBytes) + suffix + ext
    }

    /** Dua nama berkas menunjuk berkas yang sama (issue #2930)?
     *  Folder tujuan bisa di kartu FAT/exFAT yang tak peka kapital:
     *  "Video.mp4" dan "video.mp4" di sana satu berkas, jadi semua
     *  gerbang keunikan nama (admission, klaim, attempt, penjaga
     *  hapus) wajib menilai keduanya nama yang sama — perbandingan
     *  eksak membuat dua item berbagi satu .part. Di penyimpanan
     *  peka kapital ini hanya berarti nama beda-kapital ikut
     *  terunikkkan bersufiks, tanpa kerusakan. */
    fun sameName(a: String, b: String): Boolean =
        a.equals(b, ignoreCase = true)

    fun unique(fileName: String, taken: (String) -> Boolean): String {
        if (!taken(fileName)) return fileName
        fun candidate(suffix: String): String = candidate(fileName, suffix)
        var i = 1
        while (i <= UNIQUE_MAX_SUFFIX && taken(candidate(" ($i)"))) i++
        if (i <= UNIQUE_MAX_SUFFIX) return candidate(" ($i)")
        val fallback = candidate(
            " (${java.util.UUID.randomUUID().toString().take(8)})"
        )
        if (!taken(fallback)) return fallback
        // Jalur terakhir pun WAJIB lolos taken() (issue #1398): dulu
        // kandidat nanoTime dikembalikan buta — satu-satunya jalur
        // yang melanggar kontrak unique. Kini kandidat acak dicoba
        // terbatas, masing-masing diverifikasi; sesudahnya penghitung
        // menaik (ruang nama tak terbatas, taken() menyatakan berkas
        // nyata yang jumlahnya terhingga — loop pasti berhenti).
        repeat(100) {
            val c = candidate(" (${System.nanoTime()})")
            if (!taken(c)) return c
        }
        var counter = 1
        while (true) {
            val c = candidate(" (u$counter)")
            if (!taken(c)) return c
            counter++
        }
    }

    /** Potong [text] ke paling banyak [budget] byte UTF-8 dalam
     *  satu lintasan, tanpa membelah pasangan surrogate (issue
     *  #2550; loop lama meng-encode ulang substring tiap decrement
     *  sehingga O(n^2) untuk basis sangat panjang). */
    internal fun truncateToBytes(text: String, budget: Int): String {
        if (budget <= 0) return ""
        var used = 0
        var cut = 0
        while (cut < text.length) {
            val c = text[cut]
            val w = if (Character.isHighSurrogate(c) && cut + 1 < text.length &&
                Character.isLowSurrogate(text[cut + 1])) 4
            else when {
                c <= '\u007F' -> 1
                c <= '\u07FF' -> 2
                else -> 3
            }
            if (used + w > budget) break
            used += w
            cut += if (w == 4) 2 else 1
        }
        return text.substring(0, cut)
    }

    /** Nama dipangkas ke [maxBytes] byte UTF-8, ekstensi
     *  dipertahankan (issue #2838, murni): basis yang terpotong
     *  habis (emoji 4 byte melawan budget 1) diganti '_' agar
     *  hasilnya bukan nama hanya-ekstensi berawalan titik
     *  (berkas tersembunyi), dan basis tak berakhir titik/spasi.
     *  Ekstensi yang sendirinya mencapai plafon diperlakukan
     *  sebagai bagian nama biasa. Satu helper untuk codec
     *  antrean dan hasil ekstraksi agar cermin perbaikan tak
     *  tertinggal di satu jalur. Ekspektasi port Python 1:1. */
    internal fun capNameBytes(name: String, maxBytes: Int): String {
        if (maxBytes <= 0) return ""
        val dot = name.lastIndexOf('.')
        var base = if (dot > 0) name.substring(0, dot) else name
        var ext = if (dot > 0) name.substring(dot) else ""
        // Ekstensi ikut dibersihkan ekor titik/spasinya
        // (issue #2910): dulu hanya basis yang di-trim
        // sehingga hasil bisa berakhir titik/spasi.
        ext = ext.trimEnd('.', ' ')
        if (ext == ".") ext = ""
        if (ext.toByteArray(Charsets.UTF_8).size >= maxBytes) {
            base = name
            ext = ""
        }
        val budget = maxBytes - ext.toByteArray(Charsets.UTF_8).size
        var stem = truncateToBytes(base, budget).trimEnd('.', ' ')
        if (stem.isEmpty()) stem = "_"
        // Truncasi bisa menyisakan basis reserved Windows
        // persis (issue #2910); awalan '_' dengan stem
        // dipangkas satu byte agar plafon tetap dihormati.
        val first = stem.substringBefore('.').trimEnd('.', ' ')
            .uppercase(Locale.ROOT)
        if (first in RESERVED_NAMES) {
            stem = "_" + truncateToBytes(stem, budget - 1).trimEnd('.', ' ')
        }
        return (stem + ext).trimEnd('.', ' ')
    }
    // Sanitasi nama file: buang separator, karakter kontrol, karakter
    // terlarang Windows (: * ? " < > |) dan nama reserved "." / ".." /
    // CON/PRN/AUX/NUL/COM1-9/LPT1-9; pangkas titik/spasi akhir dan batasi
    // panjang agar aman dipakai sebagai File(downloadDir, nama).
    fun safe(fileName: String): String {
        var clean = fileName.replace('/', '_').replace('\\', '_')
        val sb = StringBuilder(clean.length)
        var idx = 0
        while (idx < clean.length) {
            val cp = Character.codePointAt(clean, idx)
            val c = clean[idx]
            // Karakter yang diganti '_' — selaras validator
            // ServerSecurity.isFileNameValid (#1681): kontrol ISO C0+C1
            // (dulu hanya C0+DEL, sehingga kontrol C1 0x80-0x9F lolos)
            // plus pemformat arah Unicode yang tak terlihat tetapi bisa
            // membalik tampilan nama dan menyamarkan ekstensi
            // (U+200E-200F, U+202A-202E, U+2066-2069 — mis. server jahat
            // menamai unduhan "film.mp4<U+202E>apk" agar tampil seolah
            // video padahal APK).
            // Residu pemformat tak terlihat (issue #2710):
            // U+2060, U+00AD, U+034F, U+206A-206F, U+FFF9-FFFB,
            // dan tag chars U+E0001/U+E0020-E007F ikut
            // dinetralkan per titik kode. Variation selector
            // U+FE00-FE0F/U+E0100-E01EF, U+180B-180E, U+202F,
            // dan U+205F menyusul (issue #2738, cermin codec).
            if (c.isISOControl() || c in '\u200E'..'\u200F' ||
                c in '\u202A'..'\u202E' || c == '\u061C' || c in '\u200B'..'\u200D' ||
                c == '\uFEFF' || c in '\u2028'..'\u2029' ||
                c in '\u2066'..'\u206F' || c == '\u2060' ||
                c == '\u00AD' || c == '\u034F' ||
                c in '\uFFF9'..'\uFFFB' ||
                c in '\uFE00'..'\uFE0F' || cp in 0xE0100..0xE01EF ||
                c in '\u180B'..'\u180E' || c == '\u202F' || c == '\u205F' ||
                cp == 0xE0001 || cp in 0xE0020..0xE007F ||
                c == ':' || c == '*' || c == '?' || c == '"' || c == '<' || c == '>' || c == '|'
            ) sb.append('_')
            else sb.appendCodePoint(cp)
            idx += Character.charCount(cp)
        }
        clean = sb.toString().trim()
        clean = clean.trimEnd('.', ' ')
        if (clean.isEmpty() || clean == "." || clean == "..") return "download"
        // Awalan ".." (mis. "..mp4" dari server) dinetralkan dengan '_'
        // (issue #1681): sebagai anak File(dir, ...) ia satu komponen
        // path — bukan traversal — tetapi menyesatkan dan jalur rename
        // (FileSaver.rename) sampai harus menolaknya sendiri. Sejajar
        // perlakuan nama reserved Windows di bawah.
        // Awalan satu titik pun dinetralkan (issue #2710):
        // nama berawalan titik menjadi berkas tersembunyi.
        if (clean.startsWith(".")) clean = "_$clean"
        // Basis untuk cek reserved ikut dipangkas ekor '.'/' '-nya
        // (issue #1477): Windows menilai "con .mp4" sebagai perangkat
        // CON (ia memangkas spasi/titik ekor komponen nama), tetapi
        // "CON " tak cocok dengan set reserved sehingga lolos tanpa
        // awalan '_' dan bermasalah saat berkas disalin ke PC Windows.
        val base = clean.substringBefore('.').trimEnd('.', ' ').uppercase(Locale.ROOT)
        if (base in RESERVED_NAMES) clean = "_$clean"
        if (clean.length > 200) {
            // Pertahankan ekstensi utuh seperti jalur byte di bawah:
            // pangkas BASIS ke 200 - panjang ekstensi. Cara lama
            // (substring(0,190) + ekstensi) menggandakan fragmen
            // ekstensi dan bisa menghasilkan 240+ char, sedangkan
            // titik di posisi 191+ jatuh ke potongan polos yang
            // memotong ekstensi ('.mp4' -> '.mp') (issue #934).
            // Ekstensi raksasa (>= 200) diperlakukan sebagai nama
            // biasa, sejajar perlakuan jalur byte (#336). Kelayakan
            // ekstensi dinilai dari PANJANGNYA saja, bukan posisi
            // titik: basis yang sendiri >199 char (titik di indeks
            // 200+) tetap berhak mempertahankan ekstensinya (issue
            // #939, menyamai semantik unique() di berkas ini).
            val dot = clean.lastIndexOf('.')
            val ext = if (dot > 0) clean.substring(dot) else ""
            clean = if (ext.isNotEmpty() && ext.length < 200) {
                // Pangkas ekor '.'/' ' seperti cabang batas byte di bawah
                // (issue #1875): potongan bisa berakhir spasi/titik bila
                // karakter di batas potong adalah spasi/titik — Windows
                // memangkas ekor itu saat disalin sehingga nama berubah.
                // Basis yang terpotong habis diganti '_' (issue
                // #2778): hasil ekstensi saja berawalan titik
                // menjadi berkas tersembunyi.
                val basePart = clean.substring(0, safeCut(clean, 200 - ext.length))
                    .trimEnd('.', ' ')
                (if (basePart.isEmpty()) "_" else basePart) + ext
            } else {
                clean.substring(0, safeCut(clean, 200)).trimEnd('.', ' ')
            }
            if (clean.isEmpty()) clean = "download"
        }
        // Batas filesystem dalam byte (255): 200 char CJK = 600 byte sehingga
        // gagal ENAMETOOLONG. Pangkas per karakter (tak belah UTF-8) sambil
        // mempertahankan ekstensi.
        if (clean.toByteArray(Charsets.UTF_8).size > 240) {
            val dot = clean.lastIndexOf('.')
            val extRaw = if (dot in 1..239) clean.substring(dot) else ""
            // Ekstensi yang SENDIRINYA >= 240 byte (nama sampah dari
            // server, mis. "a." + 150 huruf CJK) tidak dipertahankan
            // (#336): budget lama menjadi negatif, loop potong berhenti
            // di cut=0, dan hasilnya ekstensi utuh >240 byte yang tetap
            // gagal ENAMETOOLONG. Ekstensi raksasa diperlakukan sebagai
            // bagian nama biasa lalu dipangkas per byte seperti sisanya.
            val ext = if (extRaw.toByteArray(Charsets.UTF_8).size < 240) extRaw else ""
            val base = if (ext.isNotEmpty()) clean.substring(0, dot) else clean
            val budget = 240 - ext.toByteArray(Charsets.UTF_8).size
            // Hitung per karakter sekali jalan (surrogate pair = 4 byte):
            // loop lama meng-encode ulang seluruh base tiap dropLast (O(n^2)).
            var used = 0
            var cut = 0
            while (cut < base.length) {
                val c = base[cut]
                val w = if (Character.isHighSurrogate(c) && cut + 1 < base.length &&
                    Character.isLowSurrogate(base[cut + 1])) 4
                else when {
                    c <= '\u007F' -> 1
                    c <= '\u07FF' -> 2
                    else -> 3
                }
                if (used + w > budget) break
                used += w
                cut += if (w == 4) 2 else 1
            }
            // Basis terpotong habis (cut=0, mis. emoji 4 byte
            // melawan budget 2) diganti '_' (issue #2778).
            val basePart = base.substring(0, cut).trimEnd('.', ' ')
            clean = ((if (basePart.isEmpty() && ext.isNotEmpty()) "_" else basePart) + ext)
                .trimEnd('.', ' ')
            if (clean.isEmpty()) clean = "download"
        }
        // Truncasi di atas bisa menyisakan komponen pertama
        // persis nama reserved Windows (issue #3065): basis
        // awal CONX bukan reserved, tetapi potongan 200 char
        // dari CONX. diikuti ekor panjang menjadi CON.<ekor>.
        // Cek ulang sesudah semua truncasi, sejajar capNameBytes;
        // awalan '_' dibayar dengan memangkas ekor satu titik
        // kode agar plafon char/byte tetap dihormati.
        val first = clean.substringBefore('.').trimEnd('.', ' ')
            .uppercase(Locale.ROOT)
        if (first in RESERVED_NAMES) {
            clean = "_$clean"
            while (clean.length > 200 ||
                clean.toByteArray(Charsets.UTF_8).size > 240
            ) {
                val drop = if (clean.length >= 2 &&
                    clean[clean.length - 2].isHighSurrogate() &&
                    clean[clean.length - 1].isLowSurrogate()
                ) {
                    2
                } else {
                    1
                }
                clean = clean.dropLast(drop).trimEnd('.', ' ')
            }
            if (clean.isEmpty()) clean = "download"
        }
        return clean
    }

    /** Titik potong yang tidak membelah pasangan surrogate: mundur
     *  satu satuan bila char tepat sebelum potong adalah surrogate
     *  tinggi (issue #941) — jalur byte di safe() sudah sadar-pasangan
     *  (bobot 4), jalur char kini menyamainya agar nama terbit tak
     *  memuat surrogate yatim yang menjadi '?' di disk. */
    fun safeCut(s: String, cut: Int): Int =
        if (cut > 0 && cut < s.length && s[cut - 1].isHighSurrogate()) {
            cut - 1
        } else {
            cut
        }

    /** Potong [text] sampai [max] satuan UTF-16 tanpa membelah
     *  pasangan surrogate di batas (issue #1234): take() polos pada
     *  judul kendali halaman/situs meninggalkan surrogate yatim yang
     *  lolos safe() sampai nama berkas final. */
    fun take(text: String, max: Int): String =
        if (max <= 0) "" else text.take(safeCut(text, minOf(max, text.length)))

    /** Folder untuk TAMPILAN (issue #1670): path absolut folder (mis.
     *  /storage/emulated/0/Download/...) tak boleh tampil di layar
     *  utama — terlihat siapa pun yang melihat layar/screenshot.
     *  Kembalikan path relatif terhadap root penyimpanan bersama
     *  (primer /storage/emulated/0 atau volume /storage/<id>):
     *  "Download", "Download/Musik". Tepat di root bersama ("",
     *  supaya pemanggil memakai label umum) atau di luar root bersama
     *  (mis. /data/.../files/downloads): nama segmen terakhir saja.
     *  Murni. */
    fun displayFolderPath(path: String): String {
        val clean = path.trim().trimEnd('/')
        if (clean.isEmpty()) return ""
        if (clean == "/storage/emulated/0" || clean == "/storage") return ""
        if (clean.startsWith("/storage/emulated/0/")) {
            return clean.removePrefix("/storage/emulated/0/")
        }
        if (clean.startsWith("/storage/")) {
            val rest = clean.removePrefix("/storage/")
            // Pengguna lain / alias self (issue #2480): label
            // "10/Download" atau "primary/Download" menyesatkan —
            // tampilkan segmen terakhir saja seperti di luar root.
            if (rest.startsWith("emulated/") || rest.startsWith("self/")) {
                return clean.substringAfterLast('/')
            }
            // "/storage/<vol>" (tepat di root volume) -> "".
            // "/storage/<vol>/<rel>" -> <rel>.
            return if ('/' in rest) rest.substringAfter('/') else ""
        }
        return clean.substringAfterLast('/')
    }

    private val RESERVED_NAMES = setOf(
        "CON", "PRN", "AUX", "NUL",
        "COM1", "COM2", "COM3", "COM4", "COM5", "COM6", "COM7", "COM8", "COM9",
        "LPT1", "LPT2", "LPT3", "LPT4", "LPT5", "LPT6", "LPT7", "LPT8", "LPT9"
    )
}
