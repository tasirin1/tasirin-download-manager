package com.tasirin.httpdownloadmanager.util

import com.tasirin.httpdownloadmanager.data.DownloadItemCodec
import com.tasirin.httpdownloadmanager.download.LoopbackVerdict
import com.tasirin.httpdownloadmanager.download.cookiePathMatches
import com.tasirin.httpdownloadmanager.download.loopbackVerdictWithAddresses
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import android.content.Context
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.TimeZone
import java.util.Locale
import java.util.Collections
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Future
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.HttpsURLConnection

object SocialMediaExtractor {

    /** Context aplikasi untuk trust anchor tambahan (TlsCompat) pada
     *  API 21-23 yang mengabaikan network-security-config. Diisi sekali dari
     *  [App.onCreate] / [DownloadEngine]; null = pakai trust bawaan sistem. */
    @Volatile
    private var appContext: Context? = null

    fun init(context: Context) {
        appContext = context.applicationContext
    }

    /** Buka koneksi HTTP; untuk HTTPS terapkan trust anchor bundle bila ada
     *  context (tanpa ini halaman watch + API di perangkat lama gagal
     *  dengan Trust anchor not found). Cek SSRF saat konek (issue #1870):
     *  gerbang admission (isExtractRedirectAllowed) fail-open saat DNS
     *  gagal/rebinding, dan penegakan titik-konek hostResolvesToLoopbackNow
     *  selama ini hanya ada di jalur unduh engine — ekstraktor GET tanpa
     *  cek ini. Satu titik cekik di sini menutup kelima pemanggil helper
     *  HTTP (httpGetWithCookies, httpPostJson, fetchDrive, isUrlForbidden,
     *  resolveInvidiousLatest); semuanya membungkus pemanggilan dalam
     *  try/catch yang mengembalikan null/false, jadi lemparan ini hanya
     *  menggugurkan hop itu. DNS gagal = tolak (fail-closed): konek pun
     *  akan gagal sendiri dengan UnknownHost. Literal IP dilewati fungsi
     *  itu sendiri (urusannya admission, bukan koneksi). Pinning IP
     *  (issue #2001): koneksi di bawah dibuka openPinnedConnection ke
     *  alamat hasil resolve+vonis tunggal — dan sejak issue #2236 alamat
     *  itu adalah hasil vonis di atas sendiri (diteruskan, bukan
     *  resolve kedua), jadi cek dan konek memakai SATU lookup.
     *  TlsCompat.apply tetap di sini (context
     *  ekstraktor bisa null) supaya pembungkus SNI dipasang sesudahnya
     *  di dalam helper. */
    private fun openTlsConn(urlStr: String): HttpURLConnection {
        val host = runCatching { URL(urlStr).host }.getOrNull().orEmpty()
        // Vonis DNS dipisah dari vonis loopback (issue #2201, pola
        // yang sama dengan gerbang per-hop engine): pesan gabungan
        // lama tak bisa diklasifikasi benar bila sampai ke
        // handleFailure. Lemparan di sini ditelan pembungkus helper
        // (null/false), tetapi pesannya kini jujur soal penyebabnya.
        // Resolve SEKALI (issue #2236, pola yang sama dengan hop
        // engine): alamat hasil vonis diteruskan ke openPinnedConnection
        // supaya host yang sama tak di-resolve kedua kalinya.
        val (tlsVerdict, tlsAddrs) = loopbackVerdictWithAddresses(host)
        when (tlsVerdict) {
            LoopbackVerdict.DNS_FAILED ->
                throw java.io.IOException("DNS failed for host — refusing to connect")
            LoopbackVerdict.LOOPBACK ->
                throw java.io.IOException("Host resolves to loopback — refusing to connect")
            LoopbackVerdict.OK -> {}
        }
        val ctx = appContext
        return com.tasirin.httpdownloadmanager.download.openPinnedConnection(urlStr, pinnedAddrs = tlsAddrs) { conn ->
            if (ctx != null && conn is HttpsURLConnection) {
                runCatching { TlsCompat.apply(conn, ctx) }
            }
        }
    }

    /** Batas total waktu ekstraksi media sosial (ms). */
    private const val EXTRACT_TOTAL_TIMEOUT_MS = 60_000L

    // Anggaran total probe 403 opsi YouTube (issue #805): probe malas
    // sekuensial dari kandidat teratas (issue #1431), tiap HEAD
    // connect+read 6+6 dtk, plus margin.
    private const val FORBIDDEN_PROBE_BUDGET_MS = 15_000L

    // Anggaran tahap halaman YouTube (issue #824): WAJIB sama dengan
    // runStageCapped(30_000L) di kedua pemanggil extractYouTubeFromPage.
    // Dari cap itu disisakan cadangan untuk rantai fallback
    // Piped/Invidious/Cobalt; di bawah MIN, probe dilewati sama sekali.
    private const val STAGE_CAP_MS = 30_000L
    private const val FALLBACK_RESERVE_MS = 8_000L
    private const val MIN_PROBE_BUDGET_MS = 2_000L

    // Balapan fallback lapis ketiga (issue #1430): tiga layanan dicoba
    // konkuren; batas total + interval sapuan prioritasnya.
    private const val FALLBACK_RACE_BUDGET_MS = 20_000L
    private const val FALLBACK_RACE_POLL_MS = 50L

    // Cadangan perakitan antar-tahap untuk cap balapan strategi 3 (#1634,
    // pola #1525): hasil balapan yang tiba sesudah cap total 60 dtk
    // dibuang timeout luar, jadi balapan tak dijalankan bila sisanya
    // sudah di bawah cadangan ini.
    private const val FALLBACK_ASSEMBLY_RESERVE_MS = 4_000L

    /** Timeout HTTP halaman/API per request (dipakai 5+ situs, satu tempat). */
    private const val PAGE_TIMEOUT_MS = 20000

    /* Konstanta User-Agent — string UA diulang 7x+ di file ini; satu tempat. */
    private const val YT_PAGE_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
    private const val YT_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 Chrome/131.0.0.0"
    private const val YT_LANG = "en-US,en;q=0.9"
    private const val VISIONOS_UA =
        "Mozilla/5.0 (Macintosh; Intel Mac OS X 15_7_3) AppleWebKit/605.1.15"
    private const val API_UA = "Mozilla/5.0"
    private const val DEFAULT_UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36"
    private const val MIME_MP4 = "video/mp4"

    /** Regex X/Twitter — x.com harus host (awal string atau setelah skema),
     *  bukan substring (mis. fbsbx.com mengandung "x.com/"). */
    private val X_URL_RE = Regex("""\A(?:https?://)?(?:www\.)?x\.com/""")
    /** Regex presisi untuk deteksi domain — mencegah false-positive (mis. notyoutube.com).
     *  SEMUA regex host di bawah berjangkar \A (awal string) sejak #245:
     *  tanpa jangkar, URL pembungkus host lain yang menyematkan teks URL
     *  platform di query (evil.example/?next=https://facebook.com/...)
     *  lolos deteksi dan halaman pembungkus diambil dengan header user —
     *  Cookie akun bisa terkirim ke host pembungkus. */
    private val YT_HOST_RE = Regex("""\A(?:https?://)(?:(?:www\.|m\.|music\.)?youtube\.com/|youtu\.be/)""")
    private val TT_HOST_RE = Regex("""\A(?:https?://)(?:(?:www\.|m\.)?tiktok\.com/|vm\.tiktok\.com/|vt\.tiktok\.com/)""")
    private val IG_HOST_RE = Regex("""\A(?:https?://)(?:(?:www\.)?instagram\.com/(?:p|reel|tv)/|instagr\.am/(?:p|reel)/)""")
    private val TW_HOST_RE = Regex("""\A(?:https?://)(?:www\.)?twitter\.com/""")
    private val IG_BROAD_HOST_RE = Regex("""\A(?:https?://)(?:(?:www\.)?instagram\.com/|instagr\.am/)""")
    private val XV_HOST_RE = Regex("""\A(?:https?://)(?:www\.|m\.|mobile\.)?xvideos\.com/""")
    private val XN_HOST_RE = Regex("""\A(?:https?://)(?:(?:www\.|m\.|mobile\.)?xnxx\.com/|(?:www\.)?xnxxvideos\.me/)""")
    private val PH_HOST_RE = Regex("""\A(?:https?://)(?:(?:www\.|m\.|mobile\.)?pornhub\.com/|(?:www\.)?pornhubpremium\.com/)""")
    /** Google Drive: hanya link berkas (file/d/, open?id=, uc?id=) — link
     *  folder dan halaman Drive lain tidak diekstrak. */
    private val GD_HOST_RE = Regex("""\A(?:https?://)(?:www\.)?drive\.google\.com/(?:drive/u/\d+/)?(?:file/d/|open\?|uc\?)""")
    /** Facebook: regex host presisi agar CDN fbsbx.com/fbcdn.net (media
     *  hasil ekstraksi) tidak ikut dikenali sebagai halaman. */
    private val FB_HOST_RE = Regex("""\A(?:https?://)(?:(?:www\.|m\.|mbasic\.)?facebook\.com/|fb\.watch/)""")
    /** HentaiHaven: halaman watch (`/watch/<slug>/`) dilindungi challenge
     *  Cloudflare sehingga fetch server pasti 403; ekstraksi memakai WebView
     *  (`WebExtractActivity`) + parser murni di bawah sebagai fallback. */
    // audit-ignore-next: maintenance_marker (nama domain resmi situs, bukan marker)
    private val HH_HOST_RE = Regex("""\A(?:https?://)(?:www\.)?hentaihaven\.xxx/""")

    /* Regex tetap — dihoist agar tidak dikompilasi ulang di jalur ekstraksi
     * (Instagram & YouTube) yang dipanggil berulang saat unduh. */
    // Plafon panjang shortcode (issue #2604, pola ID Facebook/Drive
    // #2556): shortcode nyata belasan karakter; lookahead negatif
    // menolak tempelan raksasa utuh, bukan memotongnya jadi
    // shortcode lain yang mengalir ke URL fetch/nama berkas.
    private val IG_SHORTCODE_RE =
        Regex("/(?:p|reel|tv)/([A-Za-z0-9_-]{1,64})(?![A-Za-z0-9_-])")
    private val IG_IMG_INDEX_RE = Regex("[?&]img_index=(\\d+)")
    // Semua segmen dibatasi (issue #1874, pola #350): `[^"]*` tak terbatas
    // bersifat kuadratik pada HTML berisi bentangan panjang tanpa kutip +
    // banyak kemunculan `http` (tiap posisi awal findAll memindai ulang
    // jauh ke depan, dan withTimeoutOrNull tak bisa menginterupsi loop
    // regex). Batas 2000 per segmen jauh di atas URL gambar Instagram
    // nyata (host + path + query umumnya < 1000 karakter; penanda media
    // lain di repo memakai plafon URL 2000) dan hasil pindai terbukti
    // setara untuk halaman realistis.
    private val IG_IMG_URL_RE =
        Regex("https?://[^\"]{0,2000}scontent[^\"]{0,2000}cdninstagram\\.com[^\"]{0,2000}\\.(?:jpg|jpeg|png|webp)[^\"]{0,2000}")
    // Pola cadangan scontent tanpa cdninstagram kini dipindai
    // linear scanIgImageUrls (issue #3000), bukan regex.
    private val IG_FILE_ID_RE = Regex("/(\\d+_\\d+_\\d+)_[a-z0-9]+\\.(?:jpg|jpeg|png|webp)")
    private val IG_SIZE_MARKER_RE = Regex("""s(\d+)x(\d+)""")
    private val IG_VIDEO_URL_RE = Regex("\"url\"\\s{0,64}:\\s{0,64}\"(https?://[^\"]{1,2048}?\\.mp4[^\"]{0,2048})\"")
    private val IG_CONTEXT_OR_TOKEN_RE = Regex("contextJSON\\s{0,64}=\\s{0,64}\"|\"token\"\\s{0,64}:\\s{0,64}\"")
    // Regex cadangan player response dihapus (issue #3000):
    // pola malasnya kuadratik pada marker berulang tanpa
    // penutup; extractBalancedPlayerResponse kini menilai
    // kemunculan berikutnya secara linear.
    // Plafon tangkapan visitorData (issue #2605): nilai sah
    // base64-ish puluhan karakter; tangkapan tak terbatas
    // mengizinkan backslash/CR/LF menyuntik JSON body youtubei
    // dan header X-Goog-Visitor-Id. Kutip penutup ditulis
    // kelas karakter (perbaikan CI #2605): kutip polos di ujung
    // pola tertelan delimiter raw string sehingga tangkapan
    // 513 karakter terpotong diam-diam menjadi 512 yang sah.
    private val YT_VISITOR_DATA_RE =
        Regex("""VISITOR_DATA"\s{0,64}:\s{0,64}"([^"]{1,512})["]""")
    private val YT_VISITOR_DATA_LOW_RE =
        Regex("""visitorData"\s{0,64}:\s{0,64}"([^"]{1,512})["]""")
    private val YT_VISITOR_SAH_RE = Regex("""\A[A-Za-z0-9._~%=-]{1,512}\z""")

    /** visitorData sah (issue #2605): charset base64-ish + plafon
     *  512, tanpa backslash/kutip/CR/LF/spasi yang bisa merusak
     *  JSON atau header. Murni. */
    internal fun validVisitorData(raw: String?): String? =
        raw?.takeIf { YT_VISITOR_SAH_RE.matches(it) }

    /** visitorData pertama yang sah dari halaman watch (issue
     *  #2605): kemunculan tak sah dilewati, pindai diplafon.
     *  Murni. */
    internal fun extractVisitorData(body: String): String? {
        for (regex in listOf(YT_VISITOR_DATA_RE, YT_VISITOR_DATA_LOW_RE)) {
            var examined = 0
            for (match in regex.findAll(body)) {
                if (++examined > 20) break
                validVisitorData(match.groupValues.getOrNull(1))?.let {
                    return it
                }
            }
        }
        return null
    }
    /** Pindai URL media generik mp4/m3u8 satu lintasan linear
     *  (issue #3000): regex lama mencoba ulang dari tiap awal
     *  https rapat dan memindai jendela 512 char per awal gagal,
     *  sehingga body 16 MB tanpa match membakar belasan detik
     *  CPU yang tak bisa dibatalkan coroutine. Antrean awal
     *  skema hanya menahan jendela 520 char terakhir. Semantik
     *  sama dengan regex lama (skema + 1..512 char non-pembatas
     *  + ekstensi + ekor <=2048), dibuktikan port Python 1:1
     *  terhadap regex itu. Murni. */
    internal fun scanGenericMediaUrls(
        html: String,
        limit: Int
    ): List<String> {
        val out = ArrayList<String>()
        val https = ArrayDeque<Int>()
        var i = 0
        val n = html.length
        while (i < n && out.size < limit) {
            while (https.isNotEmpty() && i - https.first() > 520) {
                https.removeFirst()
            }
            val c = html[i]
            when {
                c.isWhitespace() || c == '"' || c == '\'' ||
                    c == '<' || c == '>' -> {
                    https.clear()
                    i++
                }
                c == 'h' && (html.startsWith("https://", i) ||
                    html.startsWith("http://", i)) -> {
                    https.addLast(i)
                    i++
                }
                c == '.' && https.isNotEmpty() -> {
                    val extLen = when {
                        html.startsWith(".mp4", i) -> 4
                        html.startsWith(".m3u8", i) -> 5
                        else -> 0
                    }
                    var best = -1
                    if (extLen > 0) {
                        for (h in https) {
                            val schemeLen =
                                if (html.startsWith("https://", h)) 8 else 7
                            if (i - (h + schemeLen) in 1..512) {
                                best = h
                                break
                            }
                        }
                    }
                    if (best >= 0) {
                        var end = i + extLen
                        val cap = minOf(n, end + 2048)
                        while (end < cap && !html[end].isWhitespace() &&
                            html[end] != '"' && html[end] != '\'' &&
                            html[end] != '<' && html[end] != '>'
                        ) end++
                        out += html.substring(best, end)
                        https.clear()
                        i = end
                    } else {
                        i++
                    }
                }
                else -> i++
            }
        }
        return out
    }

    /** Pindai URL gambar scontent satu lintasan linear
     *  (issue #3000, pola scanGenericMediaUrls): segmen regex
     *  lama dibatasi 2000 per potong tetapi awal https rapat
     *  tetap mengulang pindai jendelanya. Antrean awal skema
     *  dan scontent hanya menahan jendela yang masih mungkin
     *  cocok. Semantik sama (skema + <=2000 + scontent +
     *  <=2000 + ekstensi gambar + ekor <=2000, tak menyeberang
     *  kutip), dibuktikan port Python 1:1 terhadap regex lama.
     *  Pasangan terbaik (awal skema paling awal yang punya
     *  scontent saksi) dipertahankan sebagai cache best/witness
     *  (issue #3033): loop bersarang https x scontent per
     *  ekstensi membakar +-312 operasi/char pada halaman jahat.
     *  Saksi dipilih yang paling akhir agar kedaluwarsanya
     *  membunuh best itu permanen; hitung ulang dua-pointer
     *  hanya malas saat ekstensi berikutnya dan sesudahnya
     *  selalu cocok-clear atau keadaan none yang stabil sampai
     *  scontent baru. Awal skema yang scontent barunya sudah
     *  melewati jendelanya mati permanen dan pointer kandidat
     *  tak pernah mundur, jadi kerja total linear. Murni. */
    internal fun scanIgImageUrls(
        html: String,
        limit: Int = 2000
    ): List<String> {
        val out = ArrayList<String>()
        val https = ArrayList<Int>()
        var httpsHead = 0
        var candHead = 0
        val scontents = ArrayList<Int>()
        var sHead = 0
        var best = -1
        var witness = -1
        var known = true
        fun schemeLen(h: Int): Int =
            if (html.startsWith("https://", h)) 8 else 7
        fun recompute() {
            best = -1
            witness = -1
            known = true
            var p = sHead
            while (candHead < https.size) {
                val h = https[candHead]
                while (p < scontents.size && scontents[p] <= h) p++
                if (p >= scontents.size) return
                val hi = h + schemeLen(h) + 2000
                if (scontents[p] > hi) {
                    candHead++
                    continue
                }
                var q = p
                while (q + 1 < scontents.size &&
                    scontents[q + 1] <= hi
                ) {
                    q++
                }
                best = h
                witness = scontents[q]
                return
            }
        }
        var i = 0
        val n = html.length
        while (i < n && out.size < limit) {
            while (httpsHead < https.size &&
                i - https[httpsHead] > 4016
            ) {
                httpsHead++
            }
            if (candHead < httpsHead) candHead = httpsHead
            while (sHead < scontents.size &&
                i - scontents[sHead] > 2008
            ) {
                sHead++
            }
            if (best >= 0 && (i - best > 4016 || i - witness > 2008)) {
                best = -1
                witness = -1
                known = false
            }
            val c = html[i]
            when {
                c == '"' -> {
                    https.clear()
                    scontents.clear()
                    httpsHead = 0
                    candHead = 0
                    sHead = 0
                    best = -1
                    witness = -1
                    known = true
                    i++
                }
                c == 'h' && (html.startsWith("https://", i) ||
                    html.startsWith("http://", i)) -> {
                    https.add(i)
                    i++
                }
                c == 's' && httpsHead < https.size &&
                    html.startsWith("scontent", i) -> {
                    scontents.add(i)
                    if (best >= 0) {
                        if (i <= best + schemeLen(best) + 2000) {
                            witness = i
                        }
                    } else if (known) {
                        // Keadaan none sebelumnya: hanya scontent
                        // baru ini yang bisa menciptakan best,
                        // dan awal skema yang jendelanya sudah
                        // dilewatinya mati untuk scontent berikut.
                        while (candHead < https.size) {
                            val h = https[candHead]
                            if (h >= i) break
                            if (i <= h + schemeLen(h) + 2000) {
                                best = h
                                witness = i
                                break
                            }
                            candHead++
                        }
                    }
                    i++
                }
                c == '.' && sHead < scontents.size -> {
                    val extLen = when {
                        html.startsWith(".jpg", i) -> 4
                        html.startsWith(".jpeg", i) -> 5
                        html.startsWith(".png", i) -> 4
                        html.startsWith(".webp", i) -> 5
                        else -> 0
                    }
                    if (extLen > 0 && !known) recompute()
                    if (extLen > 0 && best >= 0) {
                        var end = i + extLen
                        val cap = minOf(n, end + 2000)
                        while (end < cap && html[end] != '"') end++
                        out += html.substring(best, end)
                        https.clear()
                        scontents.clear()
                        httpsHead = 0
                        candHead = 0
                        sHead = 0
                        best = -1
                        witness = -1
                        known = true
                        i = end
                    } else {
                        i++
                    }
                }
                else -> i++
            }
        }
        return out
    }

    // Spasi dan pemutus baris persis kelas regex Java yang
    // digantikan scanner judul di bawah (issue #3066).
    private fun isTitleSpace(c: Char): Boolean =
        c == ' ' || c == '\t' || c == '\n' || c == '\u000B' ||
            c == '\u000C' || c == '\r'

    private fun isTitleNewline(c: Char): Boolean =
        c == '\n' || c == '\r' || c == '\u0085' ||
            c == '\u2028' || c == '\u2029'

    /** Judul setVideoTitle(...) satu lintasan linear (issue
     *  #3066): regex malas lama memindai sampai 2048 char dari
     *  tiap kemunculan awal yang gagal, dan kemunculan itu bisa
     *  rapat pada halaman jahat tanpa judul sah. Antrean awal
     *  tangkapan yang masih mungkin cocok dinilai terhadap
     *  penutup kutip+kurung pertama yang menjangkaunya; awal
     *  yang dilewati pemutus baris atau jendela 2048 gugur
     *  permanen. Semantik regex lama dipertahankan persis
     *  (awal paling awal menang, tangkapan terpendek untuk
     *  awal itu, apostrof di dalam judul utuh), dibuktikan
     *  port Python 1:1 acak terhadap regex lama. Murni. */
    internal fun extractSetVideoTitle(html: String): String? {
        val pending = ArrayDeque<Int>()
        var i = 0
        val n = html.length
        while (i < n) {
            while (pending.isNotEmpty() &&
                pending.first() < i - 2048
            ) {
                pending.removeFirst()
            }
            val c = html[i]
            when {
                isTitleNewline(c) -> {
                    // Hanya tangkapan yang sudah mulai sebelum
                    // pemutus ini yang gugur; pemutus di spasi
                    // prefix belum masuk tangkapan.
                    while (pending.isNotEmpty() &&
                        pending.first() <= i
                    ) {
                        pending.removeFirst()
                    }
                    i++
                }
                html.startsWith("setVideoTitle", i) -> {
                    var j = i + 13
                    var k = 0
                    while (j < n && k < 64 && isTitleSpace(html[j])) {
                        j++
                        k++
                    }
                    if (j < n && html[j] == '(') {
                        j++
                        k = 0
                        while (j < n && k < 64 &&
                            isTitleSpace(html[j])
                        ) {
                            j++
                            k++
                        }
                        if (j < n &&
                            (html[j] == '\'' || html[j] == '"')
                        ) {
                            pending.addLast(j + 1)
                        }
                    }
                    i++
                }
                c == '\'' || c == '"' -> {
                    var j = i + 1
                    var k = 0
                    while (j < n && k < 64 && isTitleSpace(html[j])) {
                        j++
                        k++
                    }
                    if (j < n && html[j] == ')') {
                        while (pending.isNotEmpty() &&
                            i - pending.first() > 2048
                        ) {
                            pending.removeFirst()
                        }
                        if (pending.isNotEmpty() &&
                            pending.first() <= i - 1
                        ) {
                            return html.substring(pending.first(), i)
                        }
                    }
                    i++
                }
                else -> i++
            }
        }
        return null
    }

    /** Judul tag title satu lintasan linear (issue #3066),
     *  pola antrean awal yang sama dengan extractSetVideoTitle:
     *  penutup pertama yang menjangkau awal paling awal yang
     *  masih sah adalah tangkapan regex malas lama, termasuk
     *  tag kosong yang tangkapannya menyeberangi penutupnya
     *  sendiri ke penutup berikutnya. Murni. */
    internal fun extractTitleTag(html: String): String? {
        val pending = ArrayDeque<Int>()
        var i = 0
        val n = html.length
        while (i < n) {
            while (pending.isNotEmpty() &&
                pending.first() < i - 2048
            ) {
                pending.removeFirst()
            }
            val c = html[i]
            when {
                isTitleNewline(c) -> {
                    while (pending.isNotEmpty() &&
                        pending.first() <= i
                    ) {
                        pending.removeFirst()
                    }
                    i++
                }
                html.startsWith("</title>", i) -> {
                    while (pending.isNotEmpty() &&
                        i - pending.first() > 2048
                    ) {
                        pending.removeFirst()
                    }
                    if (pending.isNotEmpty() &&
                        pending.first() <= i - 1
                    ) {
                        return html.substring(pending.first(), i)
                    }
                    i++
                }
                html.startsWith("<title>", i) -> {
                    pending.addLast(i + 7)
                    i++
                }
                else -> i++
            }
        }
        return null
    }

    /** Ambil objek JSON `ytInitialPlayerResponse` dengan pencocokan kurung
     *  seimbang (hormati string '"..."' dan escape): regex malas berhenti di
     *  kurung tutup pertama sehingga JSON bersarang selalu terpotong. Murni. */
    internal fun extractBalancedPlayerResponse(pageHtml: String): String? {
        // Kemunculan berikutnya dinilai bila yang pertama bukan
        // penugasan sah (issue #3000): regex cadangan lama yang
        // menangani kasus itu kuadratik pada marker berulang
        // tanpa penutup. Percobaan diplafon 64 dan pemindaian
        // kurung yang mencapai EOF tak seimbang berhenti di
        // situ, jadi kerja total tetap linear terhadap halaman.
        val key = "ytInitialPlayerResponse"
        var pos = 0
        var attempts = 0
        while (attempts < 64) {
            val keyIdx = pageHtml.indexOf(key, pos)
            if (keyIdx < 0) return null
            attempts++
            val afterKey = keyIdx + key.length
            pos = afterKey
            // Jangan cocok prefix identifier lebih panjang
            // (mis. ...ResponseFoo).
            if (afterKey < pageHtml.length) {
                val c = pageHtml[afterKey]
                if (c.isLetterOrDigit() || c == '_' || c == '$') continue
            }
            var i = afterKey
            while (i < pageHtml.length && pageHtml[i].isWhitespace()) i++
            if (i >= pageHtml.length || pageHtml[i] != '=') continue
            i++
            while (i < pageHtml.length && pageHtml[i].isWhitespace()) i++
            if (i >= pageHtml.length || pageHtml[i] != '{') continue
            var depth = 0
            var inString = false
            var escaped = false
            val start = i
            while (i < pageHtml.length) {
                val c = pageHtml[i]
                if (inString) {
                    if (escaped) escaped = false
                    else if (c == '\\') escaped = true
                    else if (c == '"') inString = false
                } else {
                    if (c == '"') inString = true
                    else if (c == '{') depth++
                    else if (c == '}') {
                        depth--
                        if (depth == 0) {
                            return pageHtml.substring(start, i + 1)
                        }
                    }
                }
                i++
            }
            return null
        }
        return null
    }

    // Pembatas sesudah 11 karakter (issue #1876): tanpa `(?![A-Za-z0-9_-])`,
    // nilai `v=` / segmen path yang lebih dari 11 karakter cocok pada 11
    // karakter pertamanya dan diekstrak sebagai video lain (bila prefix itu
    // kebetulan ID sah) atau gagal tanpa penjelasan. ID sah diikuti `?`,
    // `&`, `/`, atau akhir string — semuanya bukan karakter ID, jadi aman.
    private val YT_ID_SHORTS_RE = Regex("\\A/shorts/([A-Za-z0-9_-]{11})(?![A-Za-z0-9_-])")
    // Bentuk path lain yang membawa ID langsung (issue #1291): tautan
    // Share siaran langsung/premiere (/live/), sematan (/embed/), dan
    // bentuk lama (/v/) — tanpa ini host lolos deteksi tetapi ekstraksi
    // langsung kosong dan unduhan gagal total tanpa penjelasan.
    private val YT_ID_PATH_RE = Regex("\\A/(?:live|embed|v)/([A-Za-z0-9_-]{11})(?![A-Za-z0-9_-])")
    private val YT_ID_VALUE_RE = Regex("\\A([A-Za-z0-9_-]{11})\\z")
    private val YT_ID_YOUTU_RE = Regex("\\A/([A-Za-z0-9_-]{11})(?![A-Za-z0-9_-])")
    // Semua rentang parser di bawah dibatasi (issue #2601, pola
    // #1874/#350): dua rentang tak terbatas bersifat kuadratik pada
    // halaman berisi ribuan tag tanpa penutup, dan
    // withTimeoutOrNull tak bisa menginterupsi loop regex. Rentang
    // dalam tag juga mengecualikan '<' agar tag berikutnya tak
    // dipindai ulang dari tag sebelumnya; batasnya jauh di atas
    // tag/URL nyata (URL hasil memang diplafon 2000 di jalur FB).
    private val HP_URL_HIGH_RE = Regex("""setVideoUrlHigh\s{0,64}\(\s{0,64}['"](https?://[^'"]{1,2048})['"]""")
    private val HP_URL_LOW_RE = Regex("""setVideoUrlLow\s{0,64}\(\s{0,64}['"](https?://[^'"]{1,2048})['"]""")
    private val HP_OG_VIDEO_RE = Regex("""<meta[^><]{1,1024}property\s{0,64}=\s{0,64}["']og:video["'][^><]{1,1024}content\s{0,64}=\s{0,64}["'](https?://[^"']{1,2048})["']""")
    private val HP_OG_TITLE_RE = Regex("""<meta[^><]{1,1024}property\s{0,64}=\s{0,64}["']og:title["'][^><]{1,1024}content\s{0,64}=\s{0,64}["'](.{1,2048}?)["']""")
    private val PH_MEDIA_VIDEO_URL_RE = Regex("\"videoUrl\"\\s{0,64}:\\s{0,64}\"(https?:[^\"]{1,2048})\"")
    private val PH_MEDIA_QUALITY_RE = Regex("\"quality\"\\s{0,64}:\\s{0,64}\"?(\\d{1,10})")
    private val PH_FLASHVARS_Q_RE = Regex("\"quality_(\\d{1,10})p\"\\s{0,64}:\\s{0,64}\"(https?:[^\"]{1,2048})\"")
    private val PH_VIDEO_URL_RE = Regex("\"video_url\"\\s{0,64}:\\s{0,64}\"(https?:[^\"]{1,2048})\"")
    private val HH_RES_TAG_RE = Regex(
        """(?<![0-9])(2160|1440|1080|720|480|360|240)p(?![0-9A-Za-z])""",
        RegexOption.IGNORE_CASE
    )
    private val HH_DIM_TAG_RE = Regex("""(?<![0-9])([0-9]{3,4})x([0-9]{3,4})(?![0-9])""")
    private val HH_HOST_TAG_RE = Regex("""://([^/?#]{1,512})""")
    private val HH_VIDEO_TAG_RE = Regex("""<video[^><]{1,1024}src\s{0,64}=\s{0,64}["'](https?://[^"']{1,2048})["']""")
    private val HH_SOURCE_TAG_RE = Regex("""<source[^><]{1,1024}src\s{0,64}=\s{0,64}["'](https?://[^"']{1,2048})["']""")
    private val HH_DATA_SRC_RE = Regex("""<(?:video|source)[^><]{1,1024}data-(?:src|video|source)\s{0,64}=\s{0,64}["'](https?://[^"']{1,2048})["']""")
    private val HH_JWPLAYER_RE = Regex("""(?:file|src|source)\s{0,64}:\s{0,64}["'](https?://[^"']{1,2048}?\.(?:mp4|m3u8)[^"']{0,2048})["']""")
    private val HH_TWITTER_STREAM_RE = Regex("""<meta[^><]{1,1024}(?:name|property)\s{0,64}=\s{0,64}["']twitter:player:stream["'][^><]{1,1024}content\s{0,64}=\s{0,64}["'](https?://[^"']{1,2048})["']""")
    private val HH_PRELOAD_RE = Regex("""<link[^><]{1,1024}href\s{0,64}=\s{0,64}["'](https?://[^"']{1,2048}?\.(?:mp4|m3u8)[^"']{0,2048})["']""")
    // URL media generik kini dipindai linear
    // scanGenericMediaUrls (issue #3000), bukan regex.
    private val SANITIZE_BAD_CHARS_RE = Regex("[^A-Za-z0-9_\\-. ]")
    private val SANITIZE_WS_RE = Regex("\\s+")

    data class Result(
        val directUrl: String,
        val fileName: String?,
        val title: String?,
        val quality: String = "",
        val mimeType: String = "",
        val cookies: String = "",
        val audioUrl: String = "",
        val videoUrl: String = ""
    )

    /** Panjang maksimum SATU nilai cookie ekstraksi yang disimpan di jar
     *  (issue #2234): RFC 6265 §6.1 mewajibkan dukungan minimum 4096
     *  byte per cookie — nilai di atas itu tak pernah bisa jadi cookie
     *  sah, hanya beban yang diteruskan ke header hasil merge. Nilai
     *  raksasa dibuang saat parse (entri lama bernama sama dipertahankan,
     *  bukan ditimpa). */
    internal const val MAX_EXTRACT_COOKIE_VALUE_CHARS = 4096

    /** Plafon jumlah entri jar ekstraksi (issue #2296): satu respons
     *  dengan ribuan Set-Cookie tak boleh membengkakkan jar/header
     *  hop berikutnya tanpa batas. Entri yang sudah ada tetap boleh
     *  ditimpa saat plafon penuh. */
    internal const val MAX_EXTRACT_JAR_ENTRIES = 256

    // Plafon daftar opsi ekstraksi (issue #2470): body halaman/API
    // pihak ketiga dibaca sampai 16 MB, jadi parser tanpa cap bisa
    // menghasilkan puluhan ribu Result (masing-masing membawa salinan
    // cookie) yang diteruskan utuh ke dialog pilihan dan JSON remote.
    // 50 sejajar plafon episode HentaiHaven dan jauh di atas jumlah
    // rendisi sah satu video; kandidat mentah parser besar dibatasi
    // 4x-nya agar memori konstruksi ikut terbatas, bukan hanya hasil.
    internal const val MAX_EXTRACT_RESULTS = 50
    private const val MAX_EXTRACT_CANDIDATES = MAX_EXTRACT_RESULTS * 4

    /** Judul hasil diplafon 120 (issue #2604): judul TikTok/
     *  Twitter/YouTube dari respons API pihak ketiga sebelumnya
     *  diteruskan apa adanya ke dialog pilihan/JSON remote per
     *  opsi, sejajar plafon judul PH/HH/XV/XN yang sudah ada.
     *  Murni. */
    internal fun capExtractTitle(title: String?): String =
        FileNames.take(title?.trim().orEmpty(), 120)

    /** Shortcode Instagram dari URL tempelan (issue #2604). Murni. */
    internal fun instagramShortcode(url: String): String? =
        IG_SHORTCODE_RE.find(url)?.groupValues?.get(1)

    /** Label kualitas hasil diplafon 64 (issue #2641): label
     *  API pihak ketiga bisa ratusan KB dan diteruskan ke
     *  dialog/JSON remote per opsi. Murni. */
    internal fun capExtractQuality(quality: String): String =
        FileNames.take(quality.trim(), 64)

    /** Mime hasil diplafon 128 (issue #2641). Murni. */
    internal fun capExtractMime(mime: String): String =
        FileNames.take(mime.trim(), 128)

    /** Nama berkas hasil diplafon 240 byte UTF-8, ekstensi
     *  dipertahankan (issue #2641): tag/host raksasa dari API
     *  tak menjadi nama berkas raksasa sebelum admission hilir.
     *  Murni; ekspektasi dibuktikan port Python 1:1. */
    internal fun capExtractFileName(name: String?): String? =
        // Basis terpotong habis diganti '_' (issue #2838).
        name?.let { FileNames.capNameBytes(it, 240) }

    /** Plafon URL hasil ekstraksi (issue #2701): URL tak boleh
     *  dipangkas di tengah (jadi URL lain), jadi directUrl yang
     *  melewati plafon menggugurkan hasil, sedangkan URL
     *  audio/video opsional yang raksasa dibuang sendiri. */
    internal const val MAX_EXTRACT_URL_CHARS = 8192

    /** Plafon satu hasil di pintu keluar (issue #2701): judul/
     *  quality/mime/fileName seperti sebelumnya, kini URL dan
     *  cookies ikut — cookies dipangkas per pasangan utuh ke
     *  plafon header bersama. Null bila directUrl raksasa. */
    internal fun capExtractResult(r: Result): Result? {
        if (r.directUrl.length > MAX_EXTRACT_URL_CHARS) return null
        return r.copy(
            title = if ((r.title?.length ?: 0) > 120) {
                capExtractTitle(r.title)
            } else {
                r.title
            },
            quality = capExtractQuality(r.quality),
            mimeType = capExtractMime(r.mimeType),
            fileName = capExtractFileName(r.fileName),
            cookies = joinCookiePairsCapped(
                splitResultCookiePairs(r.cookies),
                DownloadItemCodec.MAX_ADD_HEADERS_CHARS
            ),
            audioUrl = r.audioUrl.takeIf { it.length <= MAX_EXTRACT_URL_CHARS }
                .orEmpty(),
            videoUrl = r.videoUrl.takeIf { it.length <= MAX_EXTRACT_URL_CHARS }
                .orEmpty()
        )
    }

    /** Pangkas daftar opsi ke plafon bersama (issue #2470) dan
     *  plafon judul tiap opsi (issue #2604) di pintu keluar;
     *  quality/mime/fileName ikut diplafon (issue #2641),
     *  URL/cookies sejak issue #2701. */
    internal fun capExtractResults(results: List<Result>): List<Result> =
        // Saring dulu baru potong (issue #2775): memotong 50
        // sebelum menyaring membuang hasil sah ke-51 bila 50
        // pertama gugur plafon URL. Sequence malas berhenti
        // sesudah 50 hasil sah terkumpul.
        results.asSequence().mapNotNull { capExtractResult(it) }
            .take(MAX_EXTRACT_RESULTS).toList()

    /** Plafon konstruksi kandidat tercapai (issue #2546): loop parser
     *  berhenti SEBELUM membangun Result + cookie per entri, bukan
     *  hanya memangkas di pintu keluar. Sejak issue #2640 plafon
     *  yang sama juga membatasi entri yang DIPERIKSA (valid maupun
     *  invalid) agar array raksasa berisi entri invalid tak
     *  dipindai seluruhnya. Murni. */
    internal fun extractCandidateCapReached(size: Int): Boolean =
        size >= MAX_EXTRACT_CANDIDATES

    internal fun isExtractJarEntryCapAllowed(existing: Boolean, size: Int): Boolean =
        existing || size < MAX_EXTRACT_JAR_ENTRIES

    /** Belah nilai Cookie hasil menjadi pasangan (issue
     *  #2776): pemisah ';' tanpa spasi sesudahnya sah dan
     *  umum dari tempelan pengguna — belah "; " lama membuat
     *  seluruhnya satu pasangan raksasa yang dibuang utuh.
     *  Sadar kutip: ';' di dalam nilai berkutip bukan pemisah.
     *  Murni; ekspektasi dibuktikan port Python 1:1
     *  (audit-dm-20261225-5/port-2776.py). */
    internal fun splitResultCookiePairs(cookies: String): List<String> {
        val out = mutableListOf<String>()
        val cur = StringBuilder()
        var inQuote = false
        var escaped = false
        var seenEquals = false
        var valueStarted = false
        for ((index, c) in cookies.withIndex()) {
            when {
                escaped -> {
                    cur.append(c)
                    escaped = false
                }
                c == '\\' && inQuote -> {
                    cur.append(c)
                    escaped = true
                }
                c == '"' && inQuote -> {
                    inQuote = false
                    cur.append(c)
                }
                c == '"' && seenEquals && !valueStarted &&
                    hasClosingQuote(cookies, index) -> {
                    // Kutip hanya membuka nilai berkutip di awal
                    // nilai dan bila penutupnya ada (issue #2841):
                    // kutip mentah di tengah nilai atau tak
                    // berpasangan tak boleh menelan ';' pemisah
                    // pasangan berikutnya.
                    inQuote = true
                    valueStarted = true
                    cur.append(c)
                }
                c == ';' && !inQuote -> {
                    cur.toString().trim().takeIf { it.isNotEmpty() }
                        ?.let { out.add(it) }
                    cur.setLength(0)
                    seenEquals = false
                    valueStarted = false
                }
                else -> {
                    cur.append(c)
                    if (c == '=' && !seenEquals) {
                        seenEquals = true
                    } else if (seenEquals && !c.isWhitespace() && c != '=') {
                        // '=' di awal nilai (issue #2901) belum
                        // memulai nilai: a=="x;y" nilai berkutipnya
                        // sesudah '=' kedua.
                        valueStarted = true
                    }
                }
            }
        }
        cur.toString().trim().takeIf { it.isNotEmpty() }?.let { out.add(it) }
        return out
    }

    /** Ada kutip penutup tak ter-escape sesudah [from] sebelum
     *  batas pasangan berikutnya (issue #2841 + #2901, murni):
     *  pada a="x; b="y" kutip pembuka nilai b bukan penutup
     *  nilai a -- ';' yang diikuti pola nama=" adalah batas
     *  pasangan, jadi kutip sesudahnya milik pasangan itu.
     *  Tetapi ';' diikuti nama=nilai polos bisa berada di
     *  dalam nilai berkutip sah (a="x; b=c"; d=e, issue
     *  #2964): pemindaian lanjut mencari kutip penutupnya,
     *  dan tanpa penutup nilai itu memang tak tertutup. */
    private fun hasClosingQuote(text: String, from: Int): Boolean {
        var escaped = false
        for (i in from + 1 until text.length) {
            val c = text[i]
            when {
                escaped -> escaped = false
                c == '\\' -> escaped = true
                c == '"' -> return true
                c == ';' -> {
                    var j = i + 1
                    while (j < text.length && text[j] == ' ') j++
                    var k = j
                    while (k < text.length &&
                        text[k] != '=' && text[k] != ';' &&
                        text[k] != '"' && !text[k].isWhitespace()
                    ) k++
                    // Spasi di sekitar '=' batas pasangan tetap
                    // batas (issue #3004): b= "y" dan b = "y"
                    // dulu tak dikenali, jadi kutip pembuka nilai
                    // b dinilai penutup nilai a dan pasangan b
                    // tertelan utuh ke nilai a.
                    var eq = k
                    while (eq < text.length && text[eq] == ' ') eq++
                    if (k > j && eq < text.length && text[eq] == '=') {
                        var m = eq + 1
                        while (m < text.length &&
                            (text[m] == '=' || text[m] == ' ')
                        ) m++
                        if (m < text.length && text[m] == '"') {
                            return false
                        }
                    }
                }
            }
        }
        return false
    }

    /** Gabung pasangan cookie "nama=nilai" dengan plafon panjang total
     *  (issue #2234): pasangan yang tak muat dibuang utuh, bukan
     *  dipangkas di tengah — pasangan terpotong tak pernah cocok di
     *  server (pola buang #2203, bukan pangkas). Murni. */
    internal fun joinCookiePairsCapped(pairs: List<String>, maxChars: Int): String {
        val gabung = StringBuilder()
        for (pair in pairs) {
            val tambahan = if (gabung.isEmpty()) pair.length else pair.length + 2
            // Lewati pasangan raksasa, jangan berhenti (issue
            // #2776): pasangan kecil sesudahnya masih bisa muat.
            if (gabung.length + tambahan > maxChars) continue
            if (gabung.isNotEmpty()) gabung.append("; ")
            gabung.append(pair)
        }
        return gabung.toString()
    }

    /** Gabungkan cookie hasil ekstraksi ke blok header unduhan (#238).
     *  Baris Cookie milik user TIDAK boleh ditimpa: applyAuthHeaders memakai
     *  setRequestProperty per baris sehingga baris Cookie yang muncul
     *  terakhir menang — menempelkan baris "Cookie: ..." baru di akhir
     *  diam-diam membuang cookie akun yang ditempel user (berkas Drive
     *  berbagi-terbatas langsung 403 walau ekstraksi sukses). Pasangan user
     *  dipertahankan dan didahulukan; pasangan hasil ekstraksi hanya
     *  ditambahkan bila namanya belum ada. Murni.
     *  Plafon header admission (issue #2234, #2169): hasil merge yang
     *  melewati 8192 char DIBUANG utuh (cookie ekstraksi tak jadi
     *  ditempel, header asal dipertahankan) — bukan dipangkas, karena
     *  nilai Cookie terpotong tak pernah cocok di server (pola buang
     *  #2203, bukan pangkas); dan bukan ditolak seperti admission,
     *  karena penolakan di sini akan menggugurkan unduhan yang URL-nya
     *  sudah sah — cookie hanya pelengkap. */
    internal fun mergeCookiesIntoHeaders(existing: String, cookies: String): String {
        val extra = cookies.trim()
        if (extra.isEmpty()) return existing
        val userPairs = mutableListOf<String>()
        val others = mutableListOf<String>()
        for (rawLine in existing.split("\n")) {
            val line = rawLine.trim()
            if (line.isEmpty()) continue
            val key = line.substringBefore(':', "").trim()
            if (key.equals("Cookie", ignoreCase = true)) {
                userPairs += splitResultCookiePairs(
                    line.substringAfter(':', "")
                )
            } else {
                others += line
            }
        }
        val merged = mergeCookiePairs(userPairs.joinToString("; "), extra)
        // Kurung wajib: tanpa itu '+' pada List menempelkan "Cookie: "
        // dan isi gabungan sebagai DUA elemen terpisah, menghasilkan
        // baris "Cookie: " kosong + baris sampah tanpa nama header
        // (uji mergeCookiesIntoHeaders menangkapnya di CI).
        val mergedHeaders = (others + ("Cookie: " + merged)).joinToString("\n")
        // Plafon (issue #2234): hasil merge di atas plafon header
        // admission dibuang utuh — lihat KDoc di atas.
        if (mergedHeaders.length > DownloadItemCodec.MAX_ADD_HEADERS_CHARS) return existing
        return mergedHeaders
    }

    /** Gabung dua nilai Cookie: pasangan [user] dipertahankan dan
     *  didahulukan; pasangan [extra] hanya ditambahkan bila namanya belum
     *  ada. Murni. */
    internal fun mergeCookiePairs(user: String, extra: String): String {
        // Pembelahan sadar kutip yang sama di semua jalur
        // cookie (issue #2841).
        val merged = splitResultCookiePairs(user).toMutableList()
        // Nama cookie peka huruf besar/kecil (RFC 6265, issue #2473):
        // "Session" dan "session" adalah dua cookie berbeda, dedup
        // lowercase membuang salah satunya.
        val seen = merged
            .map { it.substringBefore('=').trim() }
            .toMutableSet()
        for (pair in splitResultCookiePairs(extra)) {
            val name = pair.substringBefore('=').trim()
            if (seen.add(name)) merged += pair
        }
        return merged.joinToString("; ")
    }

    /** Hasil gabungan cookie beserta scope pemenang per nama
     *  (issue #2906). */
    internal data class MergedCookieScope(
        val cookies: String,
        val hostOnlyNames: Set<String>,
        val cookieDomains: Map<String, String>
    )

    /** Gabung cookie dua tahap dengan scope mengikuti pasangan
     *  PEMENANG per nama (issue #2906): pasangan primer menang
     *  atas ekstra bernama sama, jadi host-only/Domain yang
     *  berlaku adalah milik sumber pemenang -- bukan union
     *  kedua sumber yang membuat cookie ber-Domain tercopot
     *  sebagai host-only, atau cookie host-only dinilai
     *  ber-Domain milik pasangan yang kalah. Murni. */
    internal fun mergeScopedCookies(
        primaryCookies: String,
        primaryHostOnly: Set<String>,
        primaryDomains: Map<String, String>,
        extraCookies: String,
        extraHostOnly: Set<String>,
        extraDomains: Map<String, String>
    ): MergedCookieScope {
        fun namesOf(cookies: String): List<String> =
            splitResultCookiePairs(cookies)
                .map { it.substringBefore('=').trim() }
        val primaryNames = namesOf(primaryCookies).toSet()
        val extraWinnerNames = namesOf(extraCookies)
            .filter { it !in primaryNames }.toSet()
        val hostOnly = primaryHostOnly.filter { it in primaryNames }.toSet() +
            extraHostOnly.filter { it in extraWinnerNames }
        val domains = extraDomains.filterKeys { it in extraWinnerNames } +
            primaryDomains.filterKeys { it in primaryNames }
        return MergedCookieScope(
            mergeCookiePairs(primaryCookies, extraCookies),
            hostOnly,
            domains
        )
    }

    /** Peta header memuat [name] dengan kapitalisasi apa pun (issue
     *  #2473): nama header HTTP tak peka huruf, jadi cek containsKey
     *  persis "User-Agent" melewatkan "user-agent" tempelan gaya curl
     *  lalu UA bawaan menimpanya lewat setRequestProperty. Murni. */
    internal fun hasHeaderIgnoreCase(
        headers: Map<String, String>,
        name: String
    ): Boolean = headers.keys.any { it.equals(name, ignoreCase = true) }

    /** Ambil nilai `Cookie` dari blok header multi-baris (issue #1957):
     *  semua baris `Cookie:` digabung dengan "; " (bila ada dua baris,
     *  nilai gabungan tetap memuat keduanya); tanpa baris Cookie atau
     *  hanya baris kosong → null. Murni. */
    internal fun extractCookieValue(headers: String): String? {
        val parts = mutableListOf<String>()
        for (rawLine in headers.split("\n")) {
            val line = rawLine.trim()
            if (line.isEmpty()) continue
            val key = line.substringBefore(':', "").trim()
            if (key.equals("Cookie", ignoreCase = true)) {
                val value = line.substringAfter(':', "").trim()
                if (value.isNotEmpty()) parts += value
            }
        }
        return parts.joinToString("; ").takeIf { it.isNotEmpty() }
    }

    /** Gabung cookie jar ke nilai `Cookie` manual (issue #1957):
     *  pasangan manual dipertahankan dan didahulukan (menang bila nama
     *  sama); pasangan jar hanya ditambahkan bila namanya belum ada —
     *  sama seperti [mergeCookiePairs]. Daftar jar adalah nilai-nilai
     *  mentah `Cookie` dari `CookieManager.get` (satu "nama=nilai" per
     *  elemen, digabung seperti `OkHeaders.buildCookieHeader` platform).
     *  Jar kosong → manual apa adanya. Murni. */
    internal fun mergeJarCookiesIntoManual(manual: String, jarValues: List<String>): String {
        val jar = jarValues.map { it.trim() }.filter { it.isNotEmpty() }.joinToString("; ")
        if (jar.isEmpty()) return manual
        return mergeCookiePairs(manual, jar)
    }

    /** Cookie yang dipasang [setHost] boleh dikirim ke [targetHost] hanya
     *  bila host sama atau berbagi domain TEREGISTRASI yang sama
     *  (mis. drive.google.com -> drive.usercontent.google.com).
     *  Tanpa scoping ini jar fetchDrive mengirim cookie ke host redirect
     *  mana pun (#239). Murni. */
    internal fun cookieJarVisible(setHost: String, targetHost: String): Boolean {
        // Trailing dot (#1927): host FQDN root (mis. a.com.) dinormalisasi
        // dulu — tanpa ini registrableDomainOf memetakan semua host
        // *.com. ke "com." yang sama dan cookie tenant A terkirim ke
        // tenant B; IP bertitik pun lolos dari gerbang IP-like
        // (lima label) lalu dipetakan ke "7." yang sama. Satu sumber
        // kebenaran di sini: kesetaraan, gerbang IP, dan pemetaan domain
        // semuanya menerima host yang sudah ternormalisasi.
        val s = setHost.trim().lowercase(Locale.ROOT).trimEnd('.')
        val t = targetHost.trim().lowercase(Locale.ROOT).trimEnd('.')
        if (s.isEmpty() || t.isEmpty()) return false
        if (s == t) return true
        // Alamat IP tidak punya domain induk (#285): dua IP berbeda yang
        // dua oktet terakhirnya sama (10.0.0.7 vs 192.168.0.7) dulu
        // dianggap satu induk oleh potongan dua label.
        if (isIpLikeHost(s) || isIpLikeHost(t)) return false
        val sd = registrableDomainOf(s)
        val td = registrableDomainOf(t)
        return sd == td && sd.contains('.')
    }

    /** Cookie halaman hanya boleh ditempel ke Result yang host-nya satu
     *  domain teregistrasi dengan halaman (issue #1871): cookie sesi
     *  YouTube sebelumnya ikut ke Result ber-URL googlevideo.com dan
     *  cookie Instagram ke scontent…cdninstagram.com. URL hasil dari
     *  platform itu bertanda tangan dan bisa diunduh tanpa cookie sesi;
     *  yang butuh cookie hanyalah halaman/API platform itu sendiri
     *  (jalur fetch tetap memakai jar ter-scope). Cookie kosong atau
     *  URL hasil tak ter-parse menghasilkan "" (aman). Murni. */
    /** Buang pasangan cookie yang namanya ada di [names] dari satu nilai
     *  header `Cookie` (issue #2239): dipakai [scopedResultCookies]
     *  untuk mencopot cookie host-only saat URL hasil beda host dengan
     *  halaman pemasang. Cermin [stripHttpsSetCookies] engine:
     *  tiap pasangan di-trim, yang kosong dibuang, pasangan malformed
     *  (tanpa '=') dipertahankan kecuali teksnya persis nama yang
     *  dicopot. Murni agar bisa di-unit-test. */
    internal fun stripNamedCookiePairs(cookies: String, names: Set<String>): String {
        if (names.isEmpty() || cookies.isEmpty()) return cookies
        val kept = ArrayList<String>()
        for (pair in splitResultCookiePairs(cookies)) {
            val trimmed = pair
            val name = trimmed.substringBefore('=').trim()
            if (name.isNotEmpty() && name in names) continue
            kept += trimmed
        }
        return kept.joinToString("; ")
    }

    /** Cookie halaman hanya boleh ditempel ke Result yang host-nya satu
     *  domain teregistrasi dengan halaman (issue #1871) — DAN (issue
     *  #2239) cookie host-only di dalam [cookies] hanya boleh ikut
     *  bila host hasil SAMA PERSIS dengan halaman pemasang: nama yang
     *  tercantum di [hostOnlyNames] dicopot saat host hasil berbeda
     *  (RFC 6265 §5.4), sementara cookie ber-`Domain` tetap boleh
     *  mengikuti domain teregistrasi. Tanpa [hostOnlyNames] (pemanggil
     *  lama / cookie yang tak tercatat) perilaku lama dipertahankan.
     *  Murni. */
    /** Domain-match RFC 6265: [targetHost] sama dengan atribut
     *  Domain [domain] atau subdomainnya. Domain sempit
     *  (sub.example.com) TIDAK terlihat dari sibling/parent
     *  (issue #2268) — kesetaraan domain teregistrasi terlalu lebar.
     *  Murni. */
    internal fun cookieDomainMatches(domain: String, targetHost: String): Boolean {
        val d = domain.trim().lowercase(Locale.ROOT).trim('.')
        val target = targetHost.trim().lowercase(Locale.ROOT).trimEnd('.')
        if (d.isEmpty() || target.isEmpty()) return false
        return target == d || target.endsWith(".$d")
    }

    internal fun scopedResultCookies(
        pageHost: String,
        resultUrl: String,
        cookies: String,
        hostOnlyNames: Set<String> = emptySet(),
        cookieDomains: Map<String, String> = emptyMap()
    ): String {
        if (cookies.isEmpty()) return ""
        // Skema/port hasil dinilai juga (issue #2636): cookie
        // halaman tak menempel ke hasil http/port non-standar.
        if (!isStandardHttpsUrl(resultUrl)) return ""
        val resultHost = runCatching { URL(resultUrl).host }.getOrNull().orEmpty()
        if (!cookieJarVisible(pageHost, resultHost)) return ""
        val page = pageHost.trim().lowercase(Locale.ROOT).trimEnd('.')
        val target = resultHost.trim().lowercase(Locale.ROOT).trimEnd('.')
        if (page == target) return cookies
        // Host hasil berbeda: copot host-only DAN cookie ber-Domain
        // sempit yang tak domain-match host hasil (issue #2268).
        val strip = hostOnlyNames + cookieDomains
            .filterValues { !cookieDomainMatches(it, target) }.keys
        if (strip.isEmpty()) return cookies
        return stripNamedCookiePairs(cookies, strip)
    }

    /** Layanan AWS yang akhirannya multi-penyewa (#1961): tiap tenant
     *  adalah subdomain langsung di bawah akhiran regional layanan itu
     *  (`<bucket>.s3.<region>.amazonaws.com`,
     *  `<api>.execute-api.<region>.amazonaws.com`,
     *  `<nama>.<region>.elb/compute/rds.amazonaws.com`), jadi domain
     *  teregistrasinya mencakup akhiran regional itu. `s3-website`
     *  punya dua bentuk: `s3-website.<region>` (label layanan polos)
     *  dan `s3-website-<region>` (region menempel di label layanan).
     *  Murni. */
    private fun isAwsMultiTenantService(service: String): Boolean {
        return service == "s3" || service == "execute-api" ||
            service == "elb" || service == "compute" || service == "rds" ||
            service == "s3-website" || service.startsWith("s3-website-")
    }

    /** Region ngrok.io yang dientri PSL (#1961): tunnel regional
     *  `<id>.<region>.ngrok.io` memakai akhiran tiga lapis; tunnel
     *  global `<id>.ngrok.io` tetap domain teregistrasi tiga label. */
    private val NGROK_REGIONS = setOf("ap", "au", "eu", "in", "jp", "sa", "us")

    /** Domain [domain] adalah akhiran publik (public suffix): cookie
     *  yang Domain-nya akhiran publik tak boleh diterima (issue #1956).
     *  Satu sumber kebenaran dengan [registrableDomainOf]: daftar kurasi
     *  dua/tiga/empat lapis yang sama, pola regional AWS yang sama, dan
     *  aturan fail-closed #1900 untuk akhiran dua lapis tak dikenal di
     *  bawah ccTLD. Label tunggal (TLD telanjang, mis. `com`) juga
     *  akhiran publik; domain kosong diperlakukan sebagai akhiran
     *  (gagal-tertutup). Bandingkan SELURUH domain dengan daftar —
     *  `evil.co.uk` berakhiran `co.uk` tetapi BUKAN akhiran publik.
     *  Murni. */
    internal fun isPublicSuffix(domain: String): Boolean {
        val d = domain.trim().lowercase(Locale.ROOT).trimStart('.').trimEnd('.')
        if (d.isEmpty()) return true
        val labels = d.split('.')
        if (labels.size == 1) return true
        if (d in TWO_LEVEL_PUBLIC_SUFFIXES) return true
        if (d in THREE_LEVEL_PUBLIC_SUFFIXES) return true
        if (d in FOUR_LEVEL_PUBLIC_SUFFIXES) return true
        // Akhiran regional AWS: `s3.<region>.amazonaws.com` dan
        // `<api>.execute-api.<region>.amazonaws.com` (4 label) adalah
        // akhiran; label kelima (bucket / id API) sudah domain
        // teregistrasi, bukan akhiran. Bentuk kedua (#1961):
        // `<region>.elb/compute/rds.amazonaws.com` — layanan adalah
        // label kedua, region label pertama — juga akhiran (semua tenant
        // layanan itu di region tersebut berbagi akhiran ini); kecuali
        // `s3` di posisi kedua, karena `foo.s3.amazonaws.com` adalah
        // bucket (domain teregistrasi), bukan akhiran.
        if (labels.size == 4 && labels[2] == "amazonaws" && labels[3] == "com" &&
            (isAwsMultiTenantService(labels[0]) ||
                labels[1] == "elb" || labels[1] == "compute" || labels[1] == "rds")
        ) return true
        // Akhiran S3 website regional (#1961): region menempel di label
        // layanan (`s3-website-us-east-1.amazonaws.com`, 3 label) adalah
        // akhiran; bucket di bawahnya domain teregistrasi. Bentuk
        // titiknya (`s3-website.<region>.amazonaws.com`, 4 label)
        // sudah tertutup cabang di atas (`s3-website` di posisi pertama).
        if (labels.size == 3 && labels[1] == "amazonaws" && labels[2] == "com" &&
            (labels[0] == "s3-website" || labels[0].startsWith("s3-website-"))
        ) return true
        // Akhiran tiga lapis berpola (#1961): `<region>.elasticbeanstalk.com`
        // adalah akhiran publik (PSL memuat tiap region satu-per-satu),
        // begitu pula `<region>.ngrok.io` untuk region ngrok. Di bawah
        // Elastic Beanstalk hanya ada region di lapis ketiga, jadi host
        // tiga label apa pun di bawahnya adalah akhiran; di bawah
        // ngrok.io lapis ketiga bisa juga tunnel global (`<id>.ngrok.io`
        // — domain teregistrasi, bukan akhiran), jadi dicek ke daftar
        // region. Dasar `elasticbeanstalk.com` sendiri juga akhiran
        // (PSL); `ngrok.io` sudah tertutup daftar dua lapis.
        if (d == "elasticbeanstalk.com") return true
        if (labels.size == 3 && labels[1] == "elasticbeanstalk" && labels[2] == "com") return true
        if (labels.size == 3 && labels[1] == "ngrok" && labels[2] == "io" &&
            labels[0] in NGROK_REGIONS
        ) return true
        // Akhiran tiga lapis wildcard (#2002): `<x>.run.app`,
        // `<x>.replit.dev`, `<x>.azurecontainer.io` adalah akhiran
        // publik (PSL `*.run.app`, `*.replit.dev`,
        // `*.azurecontainer.io`); `#2030` menambah `<x>.gateway.dev`
        // (PSL `*.gateway.dev`). Berbeda dengan ngrok.io, di sini
        // SEMUA lapis ketiga adalah akhiran, bukan hanya region —
        // jadi tidak dicek ke daftar region. Dasarnya sendiri
        // (dua label) bukan akhiran.
        if (labels.size == 3 &&
            labels.takeLast(2).joinToString(".") in WILDCARD_THREE_LEVEL_BASES
        ) return true
        // Akhiran empat lapis wildcard (#2002): `<x>.r.appspot.com`
        // dan `<x>.compute.herokuapp.com` adalah akhiran publik (PSL
        // `*.r.appspot.com`, `*.compute.herokuapp.com`); dasar tiga
        // lapisnya sendiri bukan akhiran.
        if (labels.size == 4 &&
            labels.takeLast(3).joinToString(".") in FOUR_LEVEL_SUFFIX_BASES
        ) return true
        // Fail-closed (#1900): dua label di bawah ccTLD yang tak dikenal
        // (co.th, com.sg, ...) diperlakukan sebagai akhiran publik.
        if (labels.size == 2 && labels.last().length == 2 &&
            labels.last().all { it.isLetter() }
        ) return true
        return false
    }

    /** Terima `Set-Cookie` dari host [requestHost] dengan Domain
     *  [cookieDomain] (issue #1956)? Kebijakan pengganti
     *  `CookiePolicy.ACCEPT_ALL` untuk jar unduhan engine. `put()` bawaan
     *  `java.net.CookieManager` TIDAK memeriksa Domain sama sekali —
     *  hanya mengisi default (host peminta bila kosong) lalu memanggil
     *  `shouldAccept` — jadi dengan ACCEPT_ALL server mana pun bisa
     *  menanam cookie untuk domain mana pun, dan di sisi kirim
     *  `InMemoryCookieStore` hanya memakai `netscapeDomainMatches`
     *  (suffix-match tanpa PSL): `Domain=.co.uk` dari satu tenant
     *  terkirim ke semua tenant `.co.uk`, dan `Domain=victim.com` dari
     *  host asing terkirim ke `victim.com`. `Domain=.com` sendiri sudah
     *  ditolak platform saat kirim (tanpa embedded dot), tetapi tetap
     *  disimpan + dipersist — kebijakan ini menolaknya di pintu masuk.
     *  Terima hanya bila: Domain persis host peminta (cookie host-only,
     *  termasuk bentuk default `host.local` untuk host tanpa titik),
     *  atau Domain adalah suffix host peminta (batas titik — menutup
     *  tanam lintas-domain dan `.com`) DAN bukan akhiran publik
     *  ([isPublicSuffix] — menutup `.co.uk`/`.github.io`/`.com.au`).
     *  Host IP literal hanya boleh cookie persis hostnya — begitu pula
     *  Domain IP literal (issue #2063, residu #2028): domain cookie
     *  yang sendiri IP literal hanya cocok dengan host peminta yang
     *  sama persis, tak pernah dengan hostname ber-sufiks numerik
     *  (mis. `x.192.168.1.1`).
     *  Sengaja TIDAK memakai `HttpCookie.domainMatches`: aturan ketat
     *  RFC 2965-nya (bagian H tak boleh mengandung titik) menolak cookie
     *  sah gaya RFC 6265 seperti `Domain=.example.com` dari
     *  `a.b.example.com` — cookie yang platform sendiri tetap kirim.
     *  Murni. */
    internal fun isDownloadCookieDomainAcceptable(
        requestHost: String?,
        cookieDomain: String?
    ): Boolean {
        val host = requestHost?.trim()?.lowercase(Locale.ROOT)?.trimEnd('.')
            .orEmpty()
        if (host.isEmpty()) return false
        // Tanpa Domain: cookie host-only — put() sudah mengisinya dengan
        // host peminta sebelum shouldAccept dipanggil.
        if (cookieDomain == null) return true
        val domain = cookieDomain.trim().lowercase(Locale.ROOT)
            .trimStart('.').trimEnd('.')
        // `Domain=` kosong: mati saat kirim (tanpa embedded dot), buang.
        if (domain.isEmpty()) return false
        // Domain eksplisit persis host peminta adalah cookie DOMAIN,
        // bukan host-only: platform mengirimnya ke host itu DAN semua
        // subdomainnya (issue #2472). Bila host peminta sendiri
        // akhiran publik (apex github.io/pages.dev/co.uk), cookie itu
        // terkirim ke semua tenant — ditolak seperti cabang suffix.
        // Bentuk host-only tanpa Domain sudah lolos di atas (null);
        // IP literal dan host satu label bukan akhiran publik tenant.
        if (domain == host) {
            return !isPublicSuffix(domain) || isIpLikeHost(domain) ||
                !domain.contains('.')
        }
        // Host tanpa titik: put() mengisi default Domain=`host.local`
        // untuk cookie host-only-nya; bentuk itu tetap host-only.
        if (!host.contains('.') && domain == "$host.local") return true
        // IP literal tak punya domain induk: hanya kecocokan persis.
        // Domain IP literal pun ditolak bila bukan host peminta
        // (issue #2063, residu #2028): gerbang di bawah hanya memeriksa
        // host peminta, jadi domain `192.168.1.1` lolos ke hostname
        // ber-sufiks numerik `x.192.168.1.1` lewat `endsWith` — cookie
        // sesi NAS/router terkirim ke server penyerang. Domain yang
        // mengandung ':' (literal IPv6) ditolak dengan aturan yang
        // sama, mengikuti `cookieJarVisible` yang memeriksa kedua
        // sisi. Kecocokan persis di atas sudah lolos, jadi yang
        // ditolak di sini hanya domain IP yang bukan host peminta.
        if (isIpLikeHost(domain) || isIpLikeHost(host)) return false
        // Bukan suffix host peminta (tanam lintas-domain, `.com` tanpa
        // embedded dot, `Domain=` host asing) → tolak.
        if (!host.endsWith(".$domain")) return false
        // Suffix host peminta tetapi akhiran publik (`.co.uk`,
        // `.github.io`, ...) → milik semua tenant, bukan penyetel. Tolak.
        if (isPublicSuffix(domain)) return false
        // Domain lebih lebar dari domain teregistrasi host juga
        // ditolak (issue #2240): induk dasar wildcard (mis.
        // `appwrite.run` dari `*.appwrite.run`) BUKAN akhiran publik,
        // jadi cek di atas meloloskannya, padahal cookie
        // `Domain=.appwrite.run` dari satu tenant terkirim ke semua
        // tenant di bawah dasar itu. Domain wajib selebar domain
        // teregistrasi host atau lebih sempit; keduanya suffix host
        // peminta, jadi cukup bandingkan jumlah labelnya.
        if (domain.count { it == '.' } <
            registrableDomainOf(host).count { it == '.' }
        ) return false
        return true
    }

    /** Domain eksplisit `<host>.local` dari host tanpa titik
     *  (issue #2372): bentuk ini tak bisa dibedakan dari default
     *  platform untuk cookie host-only, jadi jar ekstraktor wajib
     *  memperlakukannya host-only (kunci = host pemasang), bukan
     *  cookie ber-Domain yang terlihat subdomain mDNS
     *  `sub.<host>.local`. Murni. */
    internal fun isDotlessLocalCookieDomain(
        host: String,
        domain: String?
    ): Boolean {
        val h = host.trim().lowercase(Locale.ROOT).trimEnd('.')
        return domain != null && !h.contains('.') && domain == "$h.local"
    }

    /** Akhiran publik dua lapis yang umum: di bawah akhiran ini domain
     *  teregistrasi adalah TIGA label (a.co.uk dan b.co.uk adalah dua
     *  pemilik berbeda; example.co.uk satu pemilik). Daftar kurasi
     *  sebagian, bukan daftar suffix publik lengkap. */
    private val TWO_LEVEL_PUBLIC_SUFFIXES = setOf(
        "co.uk", "org.uk", "ac.uk", "gov.uk",
        "com.au", "net.au", "org.au",
        "co.id", "or.id", "ac.id", "go.id", "web.id",
        "co.in", "co.jp", "co.kr", "com.br", "com.cn", "com.tw",
        "co.nz", "co.za", "github.io",
        // Akhiran multi-penyewa (#322): tiap penyewa adalah subdomain
        // langsung dan pemilik berbeda, jadi domain teregistrasi
        // adalah tiga label (a.blogspot.com vs b.blogspot.com tidak
        // boleh saling melihat cookie).
        "blogspot.com", "wordpress.com", "tumblr.com", "livejournal.com",
        "gitlab.io", "netlify.app", "vercel.app", "pages.dev",
        "web.app", "firebaseapp.com", "azurewebsites.net",
        "herokuapp.com", "glitch.me", "surge.sh", "onrender.com",
        "fly.dev", "pythonanywhere.com",
        // Akhiran multi-penyewa yang sama (#1637): tenant App Engine,
        // distribusi CloudFront, dan bucket S3 adalah pemilik berbeda.
        "appspot.com", "cloudfront.net",
        // Akhiran dua lapis di bawah gTLD yang multi-penyewa (#1926,
        // residu #1900): keluarga CentralNic — nama independen
        // didaftarkan di bawah suffix ini — + eu.org (penyedia
        // subdomain gratis) + co.com/us.org. Diambil dari Mozilla
        // Public Suffix List (blok CentralNic dan entri sekitarnya +
        // EU.org). Entri di bawah ccTLD (com.de, com.se, za.bz)
        // sengaja tak dientri — sudah tertutup cabang fail-closed
        // #1900. Tanpa ini a.uk.com dan b.uk.com sama-sama dipetakan
        // ke uk.com dan cookie tenant A terkirim ke tenant B.
        // Daftar kurasi sebagian: suffix baru yang belum dikenal tetap
        // lolos (batasan yang sama seperti #1637/#1872).
        "ae.org", "africa.com", "ar.com", "br.com", "cn.com",
        "co.com", "de.com", "eu.com", "eu.org", "gb.com", "gb.net",
        "gr.com", "hu.com", "hu.net", "in.net", "jp.net", "jpn.com",
        "kr.com", "mex.com", "no.com", "qc.com", "ru.com", "sa.com",
        "se.net", "uk.com", "uk.net", "us.com", "us.org", "uy.com",
        "za.com",
        // Akhiran multi-penyewa di bawah gTLD (#1961, residu #1926):
        // Cloudflare Workers, DuckDNS, ngrok, dan Replit — tiap
        // subdomain langsung adalah tenant berbeda, jadi domain
        // teregistrasinya tiga label (diambil dari Mozilla Public
        // Suffix List, diverifikasi terhadap daftar resmi 2026-12-08:
        // keempatnya entri persis). Elastic Beanstalk SENGAJA tak
        // dientri di sini: nama environment-nya `<nama>.<region>.`
        // (empat label), jadi akhirannya tiga label
        // (`<region>.elasticbeanstalk.com`) dan ditangani pola khusus
        // di `registrableDomainOf`/`isPublicSuffix` — entri dua lapis
        // akan memetakan semua environment satu region ke satu domain
        // teregistrasi yang sama. Tunnel ngrok regional
        // (`<id>.<region>.ngrok.io`) juga tiga lapis dan ditangani
        // pola yang sama (`THREE_LEVEL_SUFFIX_BASES`).
        "workers.dev", "duckdns.org", "ngrok.io", "repl.co",
        // Akhiran multi-penyewa dari Mozilla Public Suffix List
        // (#2002, diverifikasi terhadap daftar resmi versi
        // 2026-12-08): tunnel/SaaS/PaaS — tiap subdomain langsung
        // adalah tenant berbeda, jadi domain teregistrasinya tiga
        // label. `webflow.io`, `pantheonsite.io`, `bubbleapps.io`,
        // dan `supabase.co` sebelumnya sudah tertutup cabang
        // fail-closed ccTLD (#1900), tetapi dientri eksplisit di sini
        // supaya ketergantungan pada PSL-nya terlihat.
        "trycloudflare.com", "myshopify.com", "wixsite.com",
        "webflow.io", "notion.site", "supabase.co", "hf.space",
        "streamlit.app", "ngrok-free.app", "ngrok-free.dev",
        "deno.dev", "azurestaticapps.net", "pantheonsite.io",
        "bubbleapps.io", "square.site", "replit.app",
        "cloudfunctions.net",
        // Akhiran multi-penyewa di bawah gTLD dari Mozilla Public
        // Suffix List (#2030, diverifikasi terhadap daftar resmi
        // versi 2026-12-09): Framer, Codeberg, Zeabur, EdgeCompute,
        // dan Cloud Run — tiap subdomain langsung adalah tenant
        // berbeda, jadi domain teregistrasinya tiga label.
        // `my.canva.site` (juga entri PSL) TIDAK dientri di sini:
        // ia tiga lapis, jadi tempatnya `THREE_LEVEL_PUBLIC_SUFFIXES`
        // (seperti `up.railway.app` #2002) — entri dua lapis tak
        // pernah dibaca `registrableDomainOf` untuk host empat label.
        // `*.gateway.dev` (juga entri PSL) juga bukan di sini:
        // bentuk wildcard tiga lapisnya ditangani
        // `WILDCARD_THREE_LEVEL_BASES` di bawah.
        "framer.website", "framer.app", "codeberg.page",
        "zeabur.app", "edgecompute.app", "cloud.run",
        // Akhiran multi-penyewa di bawah gTLD dari Mozilla Public
        // Suffix List (#2055, susulan #2030, diverifikasi terhadap
        // daftar resmi versi 2026-12-08): Amplify, js.org,
        // Traffic Manager, R2, Convex, Hasura, Deno, Streamlit,
        // hopto/altervista, Bear Blog, Strapi, Typedream,
        // FlutterFlow, OutSystems, Sellfy, WP Engine — tiap subdomain
        // langsung adalah tenant berbeda, jadi domain teregistrasinya
        // tiga label. Entri tiga lapis dari kelompok yang sama
        // (`servicebus.windows.net`, `*.convex.site/cloud` regional,
        // `sandbox.deno.net`, `media.strapiapp.com`,
        // `js.wpenginepowered.com`, `static.observableusercontent.com`)
        // BUKAN di sini: tempatnya `THREE_LEVEL_PUBLIC_SUFFIXES`
        // (alasan yang sama seperti `my.canva.site` #2030).
        // `file/web.core.windows.net` juga BUKAN di sini maupun di
        // daftar tiga lapis: keduanya empat label, jadi tempatnya
        // `FOUR_LEVEL_PUBLIC_SUFFIXES` bersama
        // `blob.core.windows.net`. Yang SENGAJA tak dientri (dicek
        // TIDAK ada di PSL 2026-12-08): `framer.site`, `budibase.app`,
        // `cloudapp.azure.com`, `queue/table.core.windows.net`, dan
        // `observableusercontent.com` telanjang (hanya bentuk
        // `static.`-nya yang masuk PSL).
        "amplifyapp.com", "js.org", "trafficmanager.net",
        "r2.dev", "convex.site", "hasura.app", "deno.net",
        "streamlitapp.com", "hopto.org", "altervista.org",
        "bearblog.dev", "strapiapp.com", "typedream.app",
        "flutterflow.app", "outsystemscloud.com", "sellfy.store",
        "wpenginepowered.com", "convex.cloud",
        // Akhiran multi-penyewa di bawah gTLD dari Mozilla Public
        // Suffix List (#2079, susulan #2055, diverifikasi terhadap
        // daftar resmi versi 2026-12-08): Azure Front Door, Azure
        // CDN, API Management, Mobile Apps, dan Cloud Services —
        // tiap subdomain langsung adalah tenant berbeda, jadi domain
        // teregistrasinya tiga label. Kelimanya DUA label, jadi
        // tempatnya di sini, BUKAN `THREE_LEVEL_PUBLIC_SUFFIXES`
        // (alasan yang sama seperti `my.canva.site` #2030).
        // `usgovcloudapp.net` (juga entri PSL) dientri di sini
        // (issue #2174): alasan pengecualian Maraton 11 ("di luar
        // daftar final issue") tidak berlaku — tidak seperti
        // `azurewebsites.us` yang tertutup fail-closed #1900 karena
        // `.us` ccTLD, `.net` adalah gTLD sehingga fail-closed
        // tidak berlaku; tanpa entri ini `a.usgovcloudapp.net`
        // vs `b.usgovcloudapp.net` dipetakan ke
        // `usgovcloudapp.net` yang sama.
        "azurefd.net", "azureedge.net", "azure-api.net",
        "azure-mobile.net", "cloudapp.net", "usgovcloudapp.net",
        // Akhiran multi-penyewa di bawah gTLD dari Mozilla Public
        // Suffix List (#2081, susulan #1961/#2002, diverifikasi
        // terhadap daftar resmi versi 2026-12-08 — COMMIT
        // 46320cb23b6d1c992705ca025e47ff1ec3e2e3a5): ngrok — tiap
        // subdomain langsung adalah tenant berbeda, jadi domain
        // teregistrasinya tiga label. Keempatnya DUA label, jadi
        // tempatnya di sini, BUKAN `THREE_LEVEL_PUBLIC_SUFFIXES`
        // (alasan yang sama seperti `my.canva.site` #2030).
        // `ngrok.io` dan `ngrok-free.app`/`ngrok-free.dev` SUDAH
        // dientri (#1961/#2002); tunnel regional ngrok.io
        // (`<region>.ngrok.io`, entri PSL tiga lapis) sudah tertutup
        // `THREE_LEVEL_SUFFIX_BASES`.
        "ngrok.app", "ngrok.dev", "ngrok.pizza", "ngrok.pro",
        // Akhiran multi-penyewa di bawah gTLD dari Mozilla Public
        // Suffix List (#2115, susulan #2081, diverifikasi terhadap
        // daftar resmi versi 2026-12-08 — COMMIT
        // 46320cb23b6d1c992705ca025e47ff1ec3e2e3a5): CodeSandbox,
        // Convex, DigitalOcean App Platform, CodePen, DeployAgent,
        // Draftbit, DrayTek DDNS, DreamHost, Durumis, Tunk, Crbts,
        // CoreSpeed, dan Codigate — tiap subdomain langsung adalah
        // tenant berbeda, jadi domain teregistrasinya tiga label.
        // Keempat belasnya DUA label, jadi tempatnya di sini, BUKAN
        // `THREE_LEVEL_PUBLIC_SUFFIXES` (alasan yang sama seperti
        // `my.canva.site` #2030). Yang SENGAJA tak dientri (dicek
        // TIDAK ada di PSL 2026-12-08): `stackblitz.io`,
        // `serveo.net`, `localtunnel.me`, `anvil.app`,
        // `statically.io`, `zrok.io`, `pinggy.io`, `bore.pub`,
        // `cloudwaysapps.com`, `azurecontainerapps.io`, `fleek.co`,
        // `cyclic.app`, `cloudapp.azure.com`, dan `railway.app`
        // (hanya `up.railway.app` yang ada di PSL — sudah dientri
        // #2002). `gitbook.io`, `dedyn.io`, `ctfd.io`, dan `dy.fi`
        // juga SENGAJA tak dientri: sudah tertutup cabang fail-closed
        // ccTLD #1900 (TLD dua huruf).
        "csb.app", "convex.app", "ondigitalocean.app", "codepen.app",
        "codepen.dev", "deployagent.com", "draftbit.dev", "drayddns.com",
        "dreamhosters.com", "durumis.com", "tunk.org", "crbts.app",
        "corespeed.app", "codigate.app",
        // Akhiran multi-penyewa di bawah gTLD dari Mozilla Public
        // Suffix List (#2139, susulan #2115, diverifikasi terhadap
        // daftar resmi yang diambil 2026-12-10): Akamai EdgeKey dan
        // EdgeSuite — tiap subdomain langsung adalah pelanggan CDN
        // berbeda, jadi domain teregistrasinya tiga label. Keduanya
        // DUA label, jadi tempatnya di sini, BUKAN
        // `THREE_LEVEL_PUBLIC_SUFFIXES` (alasan yang sama seperti
        // `my.canva.site` #2030). Yang SENGAJA tak dientri (bukan
        // entri PSL / di luar daftar final issue): `fastly.net`
        // telanjang saja — klaim #2139 bahwa `akamai.net` juga bukan
        // entri PSL SALAH (ia entri PSL, L11357); koreksinya di
        // #2254 di bawah. Ketujuh entri Fastly itu TIGA lapis, jadi
        // tempatnya `THREE_LEVEL_PUBLIC_SUFFIXES`.
        "edgekey.net", "edgesuite.net",
        // Akhiran multi-penyewa di bawah gTLD dari Mozilla Public
        // Suffix List (#2254, susulan #2139, diverifikasi terhadap
        // daftar resmi versi 2026-12-08): Akamai + Fastly — tiap
        // subdomain langsung adalah pelanggan CDN berbeda, jadi domain
        // teregistrasinya tiga label. Komentar #2139 yang menyebut
        // `akamai.net` "bukan entri PSL" SALAH: ia entri PSL (L11357),
        // begitu pula empat entri Akamai lain (L11359-L11365) dan
        // `fastly-edge.com`/`fastly-terrarium.com`/`fastlylb.net`
        // (L13812-L13821) — kesembilan entri itu kini dientri di
        // sini. Lima varian staging Akamai (`*-staging.net`) juga
        // entri PSL dan ikut dientri (keputusan maraton: lubang yang
        // sama bentuknya; over-blocking-nya jinak, staging bukan
        // konten pengguna). `fastly.net` telanjang tetap SENGAJA tak
        // dientri: bagian klaim #2139 itu benar, ia memang bukan
        // entri PSL. Ke-13-nya DUA label, jadi tempatnya di sini,
        // BUKAN `THREE_LEVEL_PUBLIC_SUFFIXES` (alasan yang sama
        // seperti `my.canva.site` #2030). `map.fastlylb.net` tiga
        // lapis, jadi tempatnya `THREE_LEVEL_PUBLIC_SUFFIXES`.
        "akamai.net", "akamaiedge.net", "akamaihd.net",
        "akamaiorigin.net", "akamaized.net",
        "akamai-staging.net", "akamaiedge-staging.net",
        "akamaihd-staging.net", "akamaiorigin-staging.net",
        "akamaized-staging.net",
        "fastly-edge.com", "fastly-terrarium.com", "fastlylb.net",
        // Akhiran multi-penyewa di bawah gTLD dari Mozilla Public
        // Suffix List (#2208, susulan #2174/#2139, diverifikasi
        // terhadap daftar resmi yang diambil 2026-12-10 — blok
        // "Lovable : https://lovable.dev" L27862-L27870,
        // `bolt.host` L30757, `vusercontent.net` L31450): Lovable,
        // Bolt.new, dan pratinjau v0/Vercel — tiap proyek/aplikasi
        // di bawahnya tenant berbeda, jadi domain teregistrasinya
        // tiga label. Keenamnya DUA label, jadi tempatnya di sini,
        // BUKAN `THREE_LEVEL_PUBLIC_SUFFIXES` (alasan yang sama
        // seperti `my.canva.site` #2030). `lovable.sh` sudah
        // tertutup cabang fail-closed #1900 (`.sh` ccTLD dua huruf)
        // di kedua gerbang, tetapi dientri eksplisit di sini supaya
        // ketergantungan pada PSL-nya terlihat dan tidak bergantung
        // pada cabang itu. `auth.lovable.app` (juga entri PSL) BUKAN
        // di sini: ia tiga lapis, jadi tempatnya
        // `THREE_LEVEL_PUBLIC_SUFFIXES`.
        "lovable.app", "lovableproject.com", "lovable.run",
        "lovable.sh", "bolt.host", "vusercontent.net",
        // Akhiran multi-penyewa di bawah gTLD dari Mozilla Public
        // Suffix List (#2240, susulan #2208, diverifikasi terhadap
        // daftar resmi yang diambil 2026-12-10): Vercel, Supabase,
        // StackBlitz, Appwrite, Val Town, Anthropic, Canva, Clerk —
        // tiap proyek/aplikasi di bawahnya tenant berbeda, jadi domain
        // teregistrasinya tiga label. Ke-19-nya DUA label, jadi
        // tempatnya di sini, BUKAN `THREE_LEVEL_PUBLIC_SUFFIXES`
        // (alasan yang sama seperti `my.canva.site` #2030).
        // `vercel.app` dan `supabase.co` SUDAH dientri (#2002/#2030);
        // `now.sh` sudah tertutup cabang fail-closed #1900 (`.sh`
        // ccTLD dua huruf) sehingga sengaja TIDAK dientri.
        "v0.build", "vercel.dev", "vercel.run", "tmp.now",
        "supabase.net", "w-staticblitz.com",
        "w-corp-staticblitz.com", "w-credentialless-staticblitz.com",
        "appwrite.global", "appwrite.network", "val.run",
        "claudeusercontent.com", "claude.app", "canva.run",
        "canva-apps.com", "canvacode.com", "canva-hosted-embed.com",
        "clerk.app", "clerkstage.app",
        // Akhiran multi-penyewa di bawah gTLD dari Mozilla Public
        // Suffix List (#2255, batch populer, diverifikasi terhadap
        // daftar resmi versi 2026-12-08): AI-builder/PaaS/konten
        // pengguna — Figma, Framer, Mocha, Same, Magic Patterns,
        // Puter, Retool, Wix, STACKIT, Replit, GitHub, Expo,
        // Observable, Fleek, Aiven, Beget, Magento — tiap
        // proyek/aplikasi di bawahnya tenant berbeda, jadi domain
        // teregistrasinya tiga label. Ke-18-nya DUA label, jadi
        // tempatnya di sini, BUKAN `THREE_LEVEL_PUBLIC_SUFFIXES`
        // (alasan yang sama seperti `my.canva.site` #2030).
        // Tak satu pun tertutup cabang fail-closed #1900 (semua di
        // bawah gTLD `.site`/`.app`/`.com`/`.run`/`.dev`/`.cloud`).
        "figma.site", "frmr.app", "mocha.app", "same-app.com",
        "same-preview.com", "magicpatterns.app", "puter.app",
        "retool.app", "wixstudio.com", "stackit.run", "repl.run",
        "githubpreview.dev", "expo.app", "observablehq.cloud",
        "on-fleek.app", "aivencloud.com", "beget.app",
        "magentosite.cloud"
    )

    /** Akhiran publik TIGA lapis yang multi-penyewa (#1637):
     *  `s3.amazonaws.com` — bucket adalah subdomain langsung
     *  (`mybucket.s3.amazonaws.com`), jadi domain teregistrasi
     *  adalah EMPAT label. Dipisah dari daftar dua lapis karena
     *  `registrableDomainOf` menghitung dari dua label terakhir. */
    private val THREE_LEVEL_PUBLIC_SUFFIXES = setOf(
        "s3.amazonaws.com",
        // Akhiran tiga lapis multi-penyewa (#2002): `up.railway.app`
        // adalah entri persis PSL (bukan wildcard) — tiap deployment
        // di bawahnya tenant berbeda, jadi domain teregistrasinya
        // empat label.
        "up.railway.app",
        // Akhiran tiga lapis multi-penyewa (#2030, entri persis PSL,
        // diverifikasi terhadap daftar resmi versi 2026-12-09):
        // tiap situs Canva di bawah `my.canva.site` tenant berbeda,
        // jadi domain teregistrasinya empat label. BUKAN di daftar
        // dua lapis: `registrableDomainOf` hanya membandingkan dua
        // label terakhir dengan daftar itu, sehingga entri tiga lapis
        // di sana tak pernah memotong host empat label.
        "my.canva.site",
        // Akhiran tiga lapis multi-penyewa (#2055, susulan #2030,
        // entri persis PSL, diverifikasi terhadap daftar resmi versi
        // 2026-12-08): Service Bus, Convex regional (site + cloud),
        // sandbox Deno, media Strapi, js WP Engine, dan konten statis
        // Observable — tiap deployment/situs di bawahnya tenant
        // berbeda, jadi domain teregistrasinya empat label.
        // `file/web.core.windows.net` BUKAN di sini: keduanya empat
        // label, jadi tempatnya `FOUR_LEVEL_PUBLIC_SUFFIXES`.
        "servicebus.windows.net",
        "eu-west-1.convex.site", "us-east-1.convex.site",
        "sandbox.deno.net", "media.strapiapp.com",
        "js.wpenginepowered.com",
        "eu-west-1.convex.cloud", "us-east-1.convex.cloud",
        "static.observableusercontent.com",
        // Akhiran tiga lapis multi-penyewa (#2080, susulan #2055,
        // entri persis PSL, diverifikasi terhadap daftar resmi
        // versi 2026-12-08 — COMMIT 46320cb23b6d1c992705ca025e47ff1ec3e2e3a5):
        // Static Web Apps Azure bernomor (1.-7.) dan regional —
        // tiap aplikasi di bawah satu stamp adalah tenant berbeda,
        // jadi domain teregistrasinya empat label. `azurestaticapps.net`
        // sendiri SUDAH di daftar dua lapis; kedua belas entri di
        // sini tiga label, jadi tempatnya di sini (alasan yang sama
        // seperti `my.canva.site` #2030).
        "1.azurestaticapps.net", "2.azurestaticapps.net", "3.azurestaticapps.net",
        "4.azurestaticapps.net", "5.azurestaticapps.net", "6.azurestaticapps.net",
        "7.azurestaticapps.net", "centralus.azurestaticapps.net", "eastasia.azurestaticapps.net",
        "eastus2.azurestaticapps.net", "westeurope.azurestaticapps.net", "westus2.azurestaticapps.net",
        // Stamp regional App Service `<region>-01.azurewebsites.net`
        // (71 entri PSL) — tiap aplikasi di bawah satu stamp adalah
        // tenant berbeda, jadi domain teregistrasinya empat label.
        // Dientri satu-per-satu seperti region Convex #2055, BUKAN
        // pola `-01`: pola akan ikut menganggap akhiran nama aplikasi
        // `<nama>-01.azurewebsites.net` yang BUKAN stamp PSL (aplikasi
        // bernama `<nama>-01` adalah tenant langsung di bawah
        // `azurewebsites.net`). `azurewebsites.us` (juga entri PSL)
        // SENGAJA tak dientri: di luar daftar final issue — entri
        // baru hanya bila ada issue yang memintanya.
        "australiacentral-01.azurewebsites.net", "australiacentral2-01.azurewebsites.net", "australiaeast-01.azurewebsites.net",
        "australiasoutheast-01.azurewebsites.net", "austriaeast-01.azurewebsites.net", "belgiumcentral-01.azurewebsites.net",
        "brazilsouth-01.azurewebsites.net", "brazilsoutheast-01.azurewebsites.net", "canadacentral-01.azurewebsites.net",
        "canadaeast-01.azurewebsites.net", "centralindia-01.azurewebsites.net", "centralus-01.azurewebsites.net",
        "centraluseuap-01.azurewebsites.net", "chilecentral-01.azurewebsites.net", "denmarkeast-01.azurewebsites.net",
        "eastasia-01.azurewebsites.net", "eastasiastage-01.azurewebsites.net", "eastus-01.azurewebsites.net",
        "eastus2-01.azurewebsites.net", "eastus2euap-01.azurewebsites.net", "eastus3-01.azurewebsites.net",
        "francecentral-01.azurewebsites.net", "francesouth-01.azurewebsites.net", "germanynorth-01.azurewebsites.net",
        "germanywestcentral-01.azurewebsites.net", "indiasouthcentral-01.azurewebsites.net", "indonesiacentral-01.azurewebsites.net",
        "israelcentral-01.azurewebsites.net", "israelnorthwest-01.azurewebsites.net", "italynorth-01.azurewebsites.net",
        "japaneast-01.azurewebsites.net", "japanwest-01.azurewebsites.net", "jioindiacentral-01.azurewebsites.net",
        "jioindiawest-01.azurewebsites.net", "koreacentral-01.azurewebsites.net", "koreasouth-01.azurewebsites.net",
        "malaysiawest-01.azurewebsites.net", "mexicocentral-01.azurewebsites.net", "newzealandnorth-01.azurewebsites.net",
        "northcentralus-01.azurewebsites.net", "northcentralusstage-01.azurewebsites.net", "northeastus5-01.azurewebsites.net",
        "northeurope-01.azurewebsites.net", "norwayeast-01.azurewebsites.net", "norwaywest-01.azurewebsites.net",
        "polandcentral-01.azurewebsites.net", "qatarcentral-01.azurewebsites.net", "southafricanorth-01.azurewebsites.net",
        "southafricawest-01.azurewebsites.net", "southcentralus-01.azurewebsites.net", "southcentralus2-01.azurewebsites.net",
        "southeastasia-01.azurewebsites.net", "southeastus5-01.azurewebsites.net", "southindia-01.azurewebsites.net",
        "spaincentral-01.azurewebsites.net", "swedencentral-01.azurewebsites.net", "swedensouth-01.azurewebsites.net",
        "switzerlandnorth-01.azurewebsites.net", "switzerlandwest-01.azurewebsites.net", "taiwannorth-01.azurewebsites.net",
        "taiwannorthwest-01.azurewebsites.net", "uaecentral-01.azurewebsites.net", "uaenorth-01.azurewebsites.net",
        "uksouth-01.azurewebsites.net", "ukwest-01.azurewebsites.net", "westcentralus-01.azurewebsites.net",
        "westeurope-01.azurewebsites.net", "westindia-01.azurewebsites.net", "westus-01.azurewebsites.net",
        "westus2-01.azurewebsites.net", "westus3-01.azurewebsites.net",
        // Akhiran tiga lapis multi-penyewa (#2115, susulan #2080,
        // entri persis PSL, diverifikasi terhadap daftar resmi versi
        // 2026-12-08 — COMMIT 46320cb23b6d1c992705ca025e47ff1ec3e2e3a5):
        // Databricks Apps (AWS, GCP, AWS Gov) dan pratinjau
        // CodeSandbox — tiap deployment di bawahnya tenant berbeda,
        // jadi domain teregistrasinya empat label. Keempatnya TIGA
        // label, jadi tempatnya di sini (alasan yang sama seperti
        // `my.canva.site` #2030).
        "aws.databricksapps.com", "gcp.databricksapps.com",
        "aws-gov.databricksapps.us", "preview.csb.app",
        // Akhiran tiga lapis multi-penyewa (#2139, susulan #2115,
        // entri persis PSL, diverifikasi terhadap daftar resmi yang
        // diambil 2026-12-10): dua subdomain Fastly — tiap tenant
        // di bawahnya pelanggan CDN berbeda, jadi domain
        // teregistrasinya empat label. Keduanya TIGA lapis, jadi
        // tempatnya di sini, BUKAN `TWO_LEVEL_PUBLIC_SUFFIXES`:
        // `registrableDomainOf` hanya membandingkan dua label
        // terakhir dengan daftar itu, sehingga entri tiga lapis di
        // sana tak pernah memotong host empat label (alasan yang sama
        // seperti `my.canva.site` #2030). Lima entri Fastly lainnya
        // (`a/global.prod`, `a/b/global.ssl.fastly.net`) EMPAT
        // lapis, jadi tempatnya `FOUR_LEVEL_PUBLIC_SUFFIXES` —
        // `registrableDomainOf` hanya membandingkan empat label
        // terakhir dengan daftar itu; di daftar ini keduanya tak
        // pernah memotong host lima label dan `cookieJarVisible`
        // tetap memetakan dua tenant ke `fastly.net` yang sama.
        // `fastly.net` telanjang SENGAJA tak dientri: ia bukan entri
        // PSL (hanya ketujuh subdomain ini yang masuk PSL).
        "freetls.fastly.net", "map.fastly.net",
        // Akhiran tiga lapis multi-penyewa (#2254, susulan #2139,
        // entri persis PSL, diverifikasi terhadap daftar resmi versi
        // 2026-12-08 — L13822): `map.fastlylb.net` — tiap tenant di
        // bawahnya pelanggan CDN berbeda, jadi domain teregistrasinya
        // empat label. TIGA lapis, jadi tempatnya di sini, BUKAN
        // `TWO_LEVEL_PUBLIC_SUFFIXES` (alasan yang sama seperti
        // `my.canva.site` #2030). Induk dua lapisnya (`fastlylb.net`)
        // ikut dientri #2254 di daftar dua lapis.
        "map.fastlylb.net",
        // Akhiran tiga lapis multi-penyewa (#2174, susulan #2139,
        // entri persis PSL, diverifikasi terhadap daftar resmi
        // versi 2026-12-08 — COMMIT
        // 46320cb23b6d1c992705ca025e47ff1ec3e2e3a5): Realtime dan
        // Storage Supabase serta identitas Replit — tiap proyek/
        // deployment di bawahnya tenant berbeda, jadi domain
        // teregistrasinya empat label. `supabase.co` dan
        // `replit.app` sendiri SUDAH di daftar dua lapis; ketiga
        // entri di sini tiga label, jadi tempatnya di sini
        // (alasan yang sama seperti `my.canva.site` #2030).
        "realtime.supabase.co", "storage.supabase.co",
        "id.replit.app",
        // Akhiran tiga lapis multi-penyewa (#2208, susulan #2174,
        // entri persis PSL, diverifikasi terhadap daftar resmi
        // yang diambil 2026-12-10 — blok "Lovable" L27864):
        // otentikasi Lovable — tiap workspace di bawahnya tenant
        // berbeda, jadi domain teregistrasinya empat label.
        // `lovable.app` sendiri SUDAH di daftar dua lapis; entri
        // ini tiga label, jadi tempatnya di sini (alasan yang sama
        // seperti `my.canva.site` #2030).
        "auth.lovable.app",
        // Akhiran tiga lapis multi-penyewa (#2240, susulan #2208,
        // entri persis PSL, diverifikasi terhadap daftar resmi yang
        // diambil 2026-12-10): frame Claude, web Val Town, runs
        // Stackit, web ERP — tiap deployment di bawahnya tenant
        // berbeda, jadi domain teregistrasinya empat label.
        // Keempatnya TIGA label, jadi tempatnya di sini (alasan yang
        // sama seperti `my.canva.site` #2030). `claudeusercontent.com`
        // dan `val.run` sendiri ada di daftar dua lapis.
        "frame.claudeusercontent.com", "web.val.run",
        "runs.onstackit.cloud", "web.erp.dev",
        // Akhiran tiga lapis multi-penyewa (#2255, batch populer,
        // entri persis PSL, diverifikasi terhadap daftar resmi versi
        // 2026-12-08): Mistral AI dan Render — tiap deployment di
        // bawahnya tenant berbeda, jadi domain teregistrasinya empat
        // label. Keduanya TIGA label, jadi tempatnya di sini (alasan
        // yang sama seperti `my.canva.site` #2030).
        "apps.mistral.run", "app.render.com"
    )

    /** Dasar dua lapis yang akhiran publiknya tiga lapis (#1961):
     *  `<region>.elasticbeanstalk.com` dan `<region>.ngrok.io` (PSL
     *  memuat tiap region satu-per-satu); region baru yang belum
     *  dientri PSL tetap tertutup karena polanya yang dicek, bukan
     *  daftar regionnya. Domain teregistrasi di bawah dasar ini
     *  empat label — kecuali tunnel ngrok global, yang lapis
     *  ketiganya nama tunnel sehingga domain teregistrasinya tiga
     *  label (lihat `registrableDomainOf`). */
    private val THREE_LEVEL_SUFFIX_BASES = setOf(
        "elasticbeanstalk.com", "ngrok.io"
    )

    /** Dasar dua lapis yang akhiran publiknya tiga lapis lewat wildcard
     *  PSL (#2002): `*.run.app`, `*.replit.dev`, `*.azurecontainer.io`
     *  — SEMUA lapis ketiga di bawah dasar ini adalah akhiran publik,
     *  bukan hanya region seperti ngrok.io/elasticbeanstalk.com;
     *  domain teregistrasi di bawahnya empat label. Dasarnya sendiri
     *  (`run.app`, `replit.dev`, `azurecontainer.io`) BUKAN akhiran.
     *  `#2030` menambah `*.gateway.dev` (entri PSL, diverifikasi
     *  terhadap daftar resmi versi 2026-12-09): lapis ketiga mana pun
     *  di bawah `gateway.dev` adalah akhiran publik; `gateway.dev`
     *  sendiri BUKAN akhiran. `#2115` menambah
     *  `*.digitaloceanspaces.com` dan `*.devinapps.com` (entri PSL,
     *  diverifikasi terhadap daftar resmi versi 2026-12-08): lapis
     *  ketiga mana pun di bawah kedua dasar itu adalah akhiran
     *  publik; dasarnya sendiri BUKAN akhiran. */
    private val WILDCARD_THREE_LEVEL_BASES = setOf(
        "run.app", "replit.dev", "azurecontainer.io", "gateway.dev",
        // Wildcard PSL (#2115, entri persis `*.digitaloceanspaces.com`
        // dan `*.devinapps.com`, diverifikasi terhadap daftar resmi
        // versi 2026-12-08): tiap `<x>.digitaloceanspaces.com` dan
        // `<x>.devinapps.com` adalah akhiran publik tiga lapis, jadi
        // domain teregistrasinya empat label. Dasarnya sendiri BUKAN
        // akhiran.
        "digitaloceanspaces.com", "devinapps.com",
        // Wildcard PSL (#2240, entri persis `*.appwrite.run`,
        // `*.cursorusercontent.com`, `*.snowflake.app`, diverifikasi
        // terhadap daftar resmi yang diambil 2026-12-10): tiap
        // `<x>.appwrite.run`, `<x>.cursorusercontent.com`, dan
        // `<x>.snowflake.app` adalah akhiran publik tiga lapis, jadi
        // domain teregistrasinya empat label. Dasarnya sendiri BUKAN
        // akhiran.
        "appwrite.run", "cursorusercontent.com", "snowflake.app",
        // Wildcard PSL (#2255, batch populer, entri persis
        // `*.oaiusercontent.com`, `*.metaaiusercontent.com`,
        // `*.usercontent.goog`, `*.awsapprunner.com`,
        // `*.oraclecloudapps.com`, `*.platformsh.site`, `*.upsun.app`,
        // `*.northflank.app`, `*.build.run`, `*.code.run`,
        // `*.zerops.app`, `*.telebit.xyz`, diverifikasi terhadap
        // daftar resmi versi 2026-12-08): tiap `<x>.<dasar>` adalah
        // akhiran publik tiga lapis, jadi domain teregistrasinya
        // empat label. Dasarnya sendiri BUKAN akhiran. Tak satu pun
        // tertutup cabang fail-closed #1900 (semua di bawah gTLD).
        "oaiusercontent.com", "metaaiusercontent.com",
        "usercontent.goog", "awsapprunner.com", "oraclecloudapps.com",
        "platformsh.site", "upsun.app", "northflank.app",
        "build.run", "code.run", "zerops.app", "telebit.xyz"
    )

    /** Dasar tiga lapis yang akhiran publiknya empat lapis lewat
     *  wildcard PSL (#2002): `*.r.appspot.com`,
     *  `*.compute.herokuapp.com` — domain teregistrasi di bawahnya
     *  lima label. Dasarnya sendiri (`r.appspot.com`,
     *  `compute.herokuapp.com`) BUKAN akhiran: domain teregistrasi
     *  di bawah appspot.com / herokuapp.com. `#2115` menambah
     *  `*.azure.databricksapps.com` (entri PSL, diverifikasi terhadap
     *  daftar resmi versi 2026-12-08): tiap
     *  `<x>.azure.databricksapps.com` adalah akhiran publik empat
     *  lapis; dasarnya sendiri BUKAN akhiran. */
    private val FOUR_LEVEL_SUFFIX_BASES = setOf(
        "r.appspot.com", "compute.herokuapp.com",
        // Wildcard PSL (#2080, entri persis `*.p.azurewebsites.net`,
        // diverifikasi terhadap daftar resmi versi 2026-12-08):
        // tiap `<x>.p.azurewebsites.net` adalah akhiran publik
        // empat lapis, jadi domain teregistrasinya lima label.
        // Dasarnya sendiri (`p.azurewebsites.net`) BUKAN akhiran.
        "p.azurewebsites.net",
        // Wildcard PSL (#2115, entri persis `*.azure.databricksapps.com`,
        // diverifikasi terhadap daftar resmi versi 2026-12-08):
        // tiap `<x>.azure.databricksapps.com` adalah akhiran publik
        // empat lapis, jadi domain teregistrasinya lima label.
        // Dasarnya sendiri (`azure.databricksapps.com`) BUKAN akhiran.
        "azure.databricksapps.com",
        // Wildcard PSL (#2240, entri persis `*.apps.grok.bot`,
        // `*.pages.grok.bot`, `*.c.ts.net`, `*.teams.replit.dev`,
        // diverifikasi terhadap daftar resmi yang diambil
        // 2026-12-10): tiap `<x>.apps.grok.bot`,
        // `<x>.pages.grok.bot`, `<x>.c.ts.net`, dan
        // `<x>.teams.replit.dev` adalah akhiran publik empat lapis,
        // jadi domain teregistrasinya lima label. Dasarnya sendiri
        // BUKAN akhiran. `teams.replit.dev` butuh cabang ini walau
        // `replit.dev` sudah di `WILDCARD_THREE_LEVEL_BASES`:
        // tanpa ini `t1.x.teams.replit.dev` terpotong jadi empat
        // label (`x.teams.replit.dev`), bukan lima.
        "apps.grok.bot", "pages.grok.bot", "c.ts.net",
        "teams.replit.dev"
    )

    /** Akhiran publik EMPAT lapis yang multi-penyewa (#1872):
     *  `blob.core.windows.net` — akun storage adalah subdomain
     *  langsung (`akun.blob.core.windows.net`), jadi domain
     *  teregistrasi adalah LIMA label. */
    private val FOUR_LEVEL_PUBLIC_SUFFIXES = setOf(
        "blob.core.windows.net",
        // Akhiran empat lapis multi-penyewa (#2055, susulan #2030,
        // entri persis PSL, diverifikasi terhadap daftar resmi versi
        // 2026-12-08): File dan Web di Azure Storage — akun adalah
        // subdomain langsung, jadi domain teregistrasinya LIMA label,
        // sama seperti `blob.core.windows.net` di atas. Keduanya
        // empat label, jadi BUKAN di `THREE_LEVEL_PUBLIC_SUFFIXES`:
        // `registrableDomainOf` hanya membandingkan tiga label
        // terakhir dengan daftar itu, sehingga entri empat label di
        // sana tak pernah memotong host lima label.
        "file.core.windows.net", "web.core.windows.net",
        // Akhiran empat lapis multi-penyewa (#2139, susulan #2115,
        // entri persis PSL, diverifikasi terhadap daftar resmi yang
        // diambil 2026-12-10): lima subdomain Fastly — tiap tenant
        // di bawahnya pelanggan CDN berbeda, jadi domain
        // teregistrasinya LIMA label. Kelimanya EMPAT lapis, jadi
        // tempatnya di sini, BUKAN `THREE_LEVEL_PUBLIC_SUFFIXES`
        // (alasan yang sama seperti `file/web.core.windows.net`
        // #2055). Dua entri Fastly lainnya (`freetls`/`map`) TIGA
        // lapis, jadi tempatnya `THREE_LEVEL_PUBLIC_SUFFIXES`.
        "a.prod.fastly.net", "global.prod.fastly.net",
        "a.ssl.fastly.net", "b.ssl.fastly.net", "global.ssl.fastly.net"
    )

    /** Domain teregistrasi [host]: dua label terakhir, atau tiga bila
     *  dua label terakhirnya akhiran publik dua lapis (#285), atau
     *  empat bila tiga label terakhirnya akhiran publik tiga lapis
     *  (#1637), atau lima bila empat label terakhirnya akhiran publik
     *  empat lapis (#1872) atau akhiran regional AWS
     *  (`s3.<region>.amazonaws.com`,
     *  `<api-id>.execute-api.<region>.amazonaws.com` — region
     *  bervariasi sehingga tak dientri satu-per-satu; pola labelnya
     *  yang dicek; #1961 menambah `elb`/`compute`/`rds`/`s3-website`
     *  — layanan bisa di label ketiga dari belakang, bukan hanya
     *  keempat — dan RDS enam label), atau empat bila dua label
     *  terakhirnya dasar akhiran tiga lapis berpola
     *  (`<region>.elasticbeanstalk.com`, `<region>.ngrok.io` — #1961;
     *  tunnel ngrok global tiga label, lihat badan fungsi) atau dasar
     *  wildcard (`run.app`, `replit.dev`, `azurecontainer.io` —
     *  #2002; `gateway.dev` — #2030), atau lima bila tiga label terakhirnya dasar akhiran
     *  empat lapis wildcard (`r.appspot.com`,
     *  `compute.herokuapp.com` — #2002).
     *  Fail-closed (#1900): di bawah ccTLD (label terakhir
     *  dua huruf), dua label terakhir yang TAK dikenal diperlakukan
     *  sebagai akhiran publik sehingga domain teregistrasinya tiga
     *  label — daftar kurasi tak pernah lengkap, jadi yang tak dikenal
     *  tidak boleh dianggap domain teregistrasi yang aman dibagi antar
     *  subdomain (`a.co.th` vs `b.co.th` adalah dua pemilik berbeda).
     *  Biaya yang disengaja: cookie host telanjang di bawah ccTLD yang
     *  akhirannya tak dikenal (mis. `example.th`) tidak lagi mengalir
     *  ke subdomainnya. Perluasan kurasi (#1926): suffix dua lapis
     *  multi-penyewa di bawah gTLD (keluarga CentralNic, eu.org,
     *  co.com) dientri di `TWO_LEVEL_PUBLIC_SUFFIXES` agar domain
     *  teregistrasinya tiga label — tanpa itu a.uk.com vs b.uk.com
     *  dipetakan ke uk.com yang sama. Sharing sah tak kena: google.com
     *  bukan suffix publik, jadi drive.google.com ->
     *  drive.usercontent.google.com tetap satu domain teregistrasi.
     *  Titik akhir dinormalisasi di pintu masuk (#1927): host FQDN
     *  root (mis. `a.com.`) tanpa ini ter-split dengan label kosong
     *  terakhir sehingga `last2` = `"com."` untuk semua host
     *  `*.com.` — fungsi ini harus benar berdiri sendiri walau
     *  pemanggilnya lupa menormalisasi. */
    private fun registrableDomainOf(host: String): String {
        val labels = host.trimEnd('.').split('.')
        // Label kosong (issue #2773): host tak valid seperti
        // a..com dulu dipetakan ke ".com" yang sama untuk
        // b..com sehingga tenant berbeda disamakan. Fail-closed:
        // kembalikan host utuh, hanya kecocokan persis yang sama.
        if (labels.any { it.isEmpty() }) return host.trimEnd('.')
        val last4 = labels.takeLast(4).joinToString(".")
        if (last4 in FOUR_LEVEL_PUBLIC_SUFFIXES) {
            return labels.takeLast(5).joinToString(".")
        }
        // Akhiran tiga lapis (#1637) dicek SEBELUM cabang regional AWS
        // (#1961): `x.y.s3.amazonaws.com` berakhiran `s3.amazonaws.com`
        // tetapi label ketiganya (`s3`) juga layanan AWS — tanpa urutan
        // ini cabang regional akan memotongnya jadi lima label.
        val last3 = labels.takeLast(3).joinToString(".")
        if (last3 in THREE_LEVEL_PUBLIC_SUFFIXES) {
            return labels.takeLast(4).joinToString(".")
        }
        // Akhiran regional AWS (#1872, diperluas #1961): layanan bisa
        // di label keempat dari belakang (`s3` / `execute-api`:
        // `<bucket>.s3.<region>.amazonaws.com`) atau label ketiga
        // (`elb` / `compute` / `rds` / `s3-website`:
        // `<nama>.<region>.<layanan>.amazonaws.com`). Host akhiran
        // telanjang (4 label) memetakan ke dirinya sendiri, sejajar
        // perlakuan `s3.amazonaws.com` di daftar tiga lapis. RDS
        // enam label (`<instance>.<hash>.<region>.rds.amazonaws.com` —
        // akhiran publiknya lima label) sehingga domain
        // teregistrasinya enam label, bukan lima seperti layanan lain.
        if (labels.size >= 4 && labels[labels.size - 2] == "amazonaws" && labels.last() == "com") {
            val service4 = labels[labels.size - 4]
            val service3 = labels[labels.size - 3]
            if (service3 == "rds" || service4 == "rds") {
                return labels.takeLast(6).joinToString(".")
            }
            // Bentuk hyphen s3-website (#1961): region menempel di
            // label layanan (`s3-website-us-east-1`), jadi akhirannya
            // tiga label dan domain teregistrasinya empat — bukan lima
            // seperti bentuk titiknya (`s3-website.<region>.`).
            if (service3.startsWith("s3-website-")) {
                return labels.takeLast(4).joinToString(".")
            }
            if (isAwsMultiTenantService(service4) || isAwsMultiTenantService(service3)) {
                return labels.takeLast(5).joinToString(".")
            }
        }
        // Akhiran empat lapis wildcard (#2002): di bawah dasar tiga
        // lapis (`r.appspot.com` / `compute.herokuapp.com`) tiap lapis
        // keempat adalah akhiran publik, jadi domain teregistrasinya
        // lima label. Dicek SEBELUM cabang dasar tiga lapis / dua
        // lapis: `appspot.com` dan `herokuapp.com` sendiri ada di
        // daftar dua lapis, dan tanpa urutan ini `a.x.r.appspot.com`
        // terpotong jadi `r.appspot.com`.
        if (last3 in FOUR_LEVEL_SUFFIX_BASES) {
            return labels.takeLast(5).joinToString(".")
        }
        // Akhiran tiga lapis berpola (#1961): di bawah dasar ini
        // (`<region>.` elasticbeanstalk.com / ngrok.io) tiap region
        // adalah akhiran publik, jadi domain teregistrasinya empat
        // label — bukan tiga seperti entri dua lapis biasa. Aturan ini
        // benar untuk kedua bentuk ngrok.io regional; tunnel global
        // ditangani pengecualian di dalam (lapis ketiganya nama tunnel,
        // bukan region). Pola yang sama berlaku untuk dasar wildcard
        // #2002 (`run.app` / `replit.dev` / `azurecontainer.io`) dan
        // #2030 (`gateway.dev`):
        // tiap lapis ketiga adalah akhiran, jadi domain
        // teregistrasinya juga empat label.
        val last2 = labels.takeLast(2).joinToString(".")
        if (last2 in THREE_LEVEL_SUFFIX_BASES || last2 in WILDCARD_THREE_LEVEL_BASES) {
            // ngrok.io: hanya tunnel regional yang empat label —
            // label ketiganya harus region ngrok; tunnel global
            // (`www.a.ngrok.io`) lapis ketiganya nama tunnel sehingga
            // domain teregistrasinya tiga label.
            if (last2 == "ngrok.io" && labels.size >= 3 &&
                labels[labels.size - 3] !in NGROK_REGIONS
            ) {
                return labels.takeLast(3).joinToString(".")
            }
            return labels.takeLast(4).joinToString(".")
        }
        return if (last2 in TWO_LEVEL_PUBLIC_SUFFIXES) {
            labels.takeLast(3).joinToString(".")
        } else if (labels.last().length == 2 && labels.last().all { it.isLetter() }) {
            // Fail-closed (#1900): akhiran dua lapis tak dikenal di bawah
            // ccTLD (co.th, com.sg, ...) diperlakukan sebagai akhiran
            // publik — domain teregistrasi adalah tiga label, bukan dua.
            labels.takeLast(3).joinToString(".")
        } else {
            last2
        }
    }

    /** Host IP-like (issue #2368): literal IPv6 (mengandung ':',
     *  termasuk bentuk mapped `::ffff:127.0.0.1`) atau label terakhir
     *  numerik desimal/heksa (`x.192.168.1.1`, `127.1`, `0x7f.0.0.1`,
     *  Domain parsial `168.1.1`). Host semacam itu tak punya domain
     *  induk: hanya kecocokan persis yang boleh berbagi cookie,
     *  karena pemetaan registrable memotong label titik dan membuat
     *  alamat berbeda berbagi dua label terakhir yang sama. Murni. */
    private fun isIpLikeHost(host: String): Boolean {
        if (host.contains(':')) return true
        val last = host.substringAfterLast('.')
        if (last.isEmpty()) return false
        if (last.all { it.isDigit() }) return true
        return last.length > 2 && last.startsWith("0x") &&
            last.substring(2).all { it.isDigit() || it in 'a'..'f' }
    }

    /** Kanonisasi bentuk URL tempelan manual sebelum regex host
     *  dinilai (issue #2474): skema hilang dilengkapi https, userinfo
     *  dan port eksplisit dibuang, titik akhir host dibuang — bentuk
     *  sah itu sebelumnya bukan "sosmed" dan halaman HTML diunduh apa
     *  adanya. Userinfo dibuang dari authority sungguhan, jadi
     *  "youtube.com@evil.example" tetap host evil (bukan YouTube).
     *  Path/query tak disentuh. Murni. */
    /** URL yang benar-benar di-fetch ekstraktor (issue #2561):
     *  skema dilengkapi; port non-standar dan titik akhir host
     *  tempelan pengguna dipertahankan apa adanya. Userinfo DIBUANG
     *  (issue #2600): ia kredensial, dan URL fetch diteruskan utuh
     *  ke API pihak ketiga (tikwm untuk TikTok, Cobalt untuk
     *  Facebook) sehingga user:pass tempelan bocor ke log mereka.
     *  Kanonisasi pembuang port hanya untuk penilaian regex host
     *  (canonicalSocialUrl), bukan target fetch. Murni. */
    internal fun socialFetchUrl(url: String): String {
        var u = url.trim()
        if (u.startsWith("//")) {
            u = "https:$u"
        } else if (!SCHEME_PREFIX_RE.containsMatchIn(u)) {
            val first = u.split('/', '?', '#').firstOrNull().orEmpty()
            if (first.contains('.')) u = "https://$u"
        }
        val schemeEnd = u.indexOf("://")
        if (schemeEnd >= 0) {
            val authStart = schemeEnd + 3
            var authEnd = u.length
            for (i in authStart until u.length) {
                if (u[i] == '/' || u[i] == '?' || u[i] == '#') {
                    authEnd = i
                    break
                }
            }
            val authority = u.substring(authStart, authEnd)
            val at = authority.lastIndexOf('@')
            if (at >= 0) {
                u = u.substring(0, authStart) + authority.substring(at + 1) +
                    u.substring(authEnd)
            }
        }
        return u
    }

    /** URL memakai port eksplisit non-standar (issue #2600)? Layanan
     *  di port itu belum tentu operator host yang sama, jadi header
     *  kredensial user tak boleh ikut ke sana. Murni. */
    internal fun hasNonstandardPort(urlStr: String): Boolean = runCatching {
        val u = URL(urlStr)
        u.port > 0 && u.port != u.defaultPort
    }.getOrDefault(false)

    /** Header user untuk fetch [fetchUrl] (issue #2600): kredensial
     *  dibuang bila target berport non-standar. Murni. */
    internal fun userHeadersForFetch(
        fetchUrl: String,
        headers: Map<String, String>
    ): Map<String, String> =
        if (hasNonstandardPort(fetchUrl)) stripExtractCredentials(headers) else headers

    internal fun canonicalSocialUrl(url: String): String {
        val u = socialFetchUrl(url)
        val schemeEnd = u.indexOf("://")
        if (schemeEnd < 0) return u
        val authStart = schemeEnd + 3
        var authEnd = u.length
        for (i in authStart until u.length) {
            if (u[i] == '/' || u[i] == '?' || u[i] == '#') {
                authEnd = i
                break
            }
        }
        var authority = u.substring(authStart, authEnd)
        val at = authority.lastIndexOf('@')
        if (at >= 0) authority = authority.substring(at + 1)
        if (!authority.startsWith("[")) {
            val colon = authority.lastIndexOf(':')
            if (colon >= 0 && authority.substring(colon + 1)
                    .all { it.isDigit() } &&
                authority.substring(colon + 1).isNotEmpty()
            ) {
                authority = authority.substring(0, colon)
            }
            authority = authority.trimEnd('.')
        }
        return u.substring(0, authStart) + authority + u.substring(authEnd)
    }

    private val SCHEME_PREFIX_RE = Regex("""\A[a-zA-Z][a-zA-Z0-9+.-]*://""")

    fun isSocialMediaUrl(url: String): Boolean {
        val lower = canonicalSocialUrl(url).lowercase(Locale.ROOT)
        // Jalur cepat: URL file langsung (kasus umum) gugur tanpa regex.
        if (!lower.contains("tiktok.com") && !lower.contains("instagram.com") &&
            !lower.contains("twitter.com") && !lower.contains("x.com/") &&
            !lower.contains("youtube.com") && !lower.contains("youtu.be") &&
            !lower.contains("instagr.am") && !lower.contains("xvideos.com") &&
            !lower.contains("xnxx.com") && !lower.contains("xnxxvideos.me") &&
            !lower.contains("pornhub.com") && !lower.contains("pornhubpremium.com") &&
            !lower.contains("hentaihaven") && !lower.contains("drive.google.com") &&
            !lower.contains("facebook.com") && !lower.contains("fb.watch")
        ) return false
        // Varian ".com" tak perlu disebut terpisah (issue #1155):
        // "cdninstagram.com" selalu mengandung "cdninstagram".
        if (lower.contains("cdninstagram")) return false
        if (lower.contains("tiktokcdn")) return false
        return TT_HOST_RE.containsMatchIn(lower) ||
                IG_HOST_RE.containsMatchIn(lower) ||
                TW_HOST_RE.containsMatchIn(lower) ||
                X_URL_RE.containsMatchIn(lower) ||
                YT_HOST_RE.containsMatchIn(lower) ||
                XV_HOST_RE.containsMatchIn(lower) ||
                XN_HOST_RE.containsMatchIn(lower) ||
                PH_HOST_RE.containsMatchIn(lower) ||
                HH_HOST_RE.containsMatchIn(lower) ||
                GD_HOST_RE.containsMatchIn(lower) ||
                FB_HOST_RE.containsMatchIn(lower)
    }

    /** True bila URL adalah halaman HentaiHaven (butuh ekstraksi WebView). */
    fun isHentaiHavenUrl(url: String): Boolean =
        HH_HOST_RE.containsMatchIn(canonicalSocialUrl(url).lowercase(Locale.ROOT))

    /** True bila URL adalah halaman YouTube — host ketat memakai
     *  YT_HOST_RE yang sama dengan penentu isSocialMediaUrl dan
     *  dispatch extract, agar server (socialOptions) dan ekstraktor
     *  tak pernah berbeda vonis (issue #828). */
    fun isYouTubeUrl(url: String): Boolean =
        YT_HOST_RE.containsMatchIn(canonicalSocialUrl(url).lowercase(Locale.ROOT))

    /** Ekstrak URL terbaik (satu opsi). */
    suspend fun extract(url: String, headers: String = ""): Result? = withContext(Dispatchers.IO) {
        // Batas keras total seperti extractAll: rantai fallback (page/API
        // pihak ketiga) masing-masing punya timeout, tapi jumlahnya bisa
        // menahan slot worker/retry puluhan detik tanpa cap ini.
        withTimeoutOrNull(EXTRACT_TOTAL_TIMEOUT_MS) {
        try {
            // Header user (Cookie/Referer dari WebExtract) wajib ikut saat
            // fetch halaman first-party; tanpa ini re-extract situs ber-cookie
            // tak pernah mereproduksi hasil pertama. TikTok/Twitter hanya
            // memakai API pihak ketiga sehingga tak menerima header user
            // (cookie tak boleh bocor ke host lain).
            // Dispatch dinilai dari bentuk kanonis; fetch memakai
            // port/titik akhir tempelan, userinfo dibuang, dan
            // kredensial user tak ikut ke port non-standar (#2600).
            val lower = canonicalSocialUrl(url).lowercase(Locale.ROOT)
            val fetchUrl = socialFetchUrl(url)
            val user = userHeadersForFetch(fetchUrl, parseUserHeaders(headers))
            // Plafon pintu keluar yang sama dengan extractAll
            // (issue #2701): jalur tunggal ini yang dipakai
            // engine untuk unduh + refresh CDN.
            capExtractResults(listOfNotNull(when {
                TT_HOST_RE.containsMatchIn(lower) -> extractTikTok(fetchUrl)
                IG_BROAD_HOST_RE.containsMatchIn(lower) -> extractInstagram(fetchUrl, user)
                TW_HOST_RE.containsMatchIn(lower) || X_URL_RE.containsMatchIn(lower) ->
                    extractTwitter(fetchUrl)
                YT_HOST_RE.containsMatchIn(lower) -> extractYouTube(fetchUrl, user)
                XV_HOST_RE.containsMatchIn(lower) -> extractXVideos(fetchUrl, user)
                XN_HOST_RE.containsMatchIn(lower) -> extractXnxx(fetchUrl, user)
                PH_HOST_RE.containsMatchIn(lower) -> extractPornhub(fetchUrl, user)
                HH_HOST_RE.containsMatchIn(lower) -> extractHentaiHaven(fetchUrl, user)
                GD_HOST_RE.containsMatchIn(lower) -> extractGoogleDrive(fetchUrl, user)
                FB_HOST_RE.containsMatchIn(lower) -> extractFacebook(fetchUrl, user)
                else -> null
            })).firstOrNull()
        } catch (e: Exception) { if (e is kotlinx.coroutines.CancellationException) throw e; null }
        catch (_: StackOverflowError) { null }
        }
    }

    /** Ekstrak semua opsi resolusi yang tersedia. */
    suspend fun extractAll(url: String, headers: String = ""): List<Result> = withContext(Dispatchers.IO) {
        // Batas keras total ekstraksi: rantai fallback (piped/invidious/embed)
        // punya timeout sendiri, tapi jangan sampai menahan thread server atau
        // dialog probe terlalu lama bila semua mirror lambat/gagal.
        withTimeoutOrNull(EXTRACT_TOTAL_TIMEOUT_MS) {
            try {
                // Dispatch kanonis; userinfo dibuang dari fetch dan
                // kredensial user tak ikut ke port non-standar (#2600).
                val lower = canonicalSocialUrl(url).lowercase(Locale.ROOT)
                val fetchUrl = socialFetchUrl(url)
                val user = userHeadersForFetch(fetchUrl, parseUserHeaders(headers))
                // Cap bersama di pintu keluar (issue #2470): semua
                // situs terplafon sekaligus, termasuk jalur yang
                // parsernya belum bercap sendiri.
                capExtractResults(when {
                    TT_HOST_RE.containsMatchIn(lower) -> extractAllTikTok(fetchUrl)
                    IG_BROAD_HOST_RE.containsMatchIn(lower) -> extractAllInstagram(fetchUrl, user)
                    TW_HOST_RE.containsMatchIn(lower) || X_URL_RE.containsMatchIn(lower) ->
                        extractAllTwitter(fetchUrl)
                    YT_HOST_RE.containsMatchIn(lower) -> extractAllYouTube(fetchUrl, user)
                    XV_HOST_RE.containsMatchIn(lower) -> extractAllXVideos(fetchUrl, user)
                    XN_HOST_RE.containsMatchIn(lower) -> extractAllXnxx(fetchUrl, user)
                    PH_HOST_RE.containsMatchIn(lower) -> extractAllPornhub(fetchUrl, user)
                    HH_HOST_RE.containsMatchIn(lower) -> extractAllHentaiHaven(fetchUrl, user)
                    GD_HOST_RE.containsMatchIn(lower) -> extractAllGoogleDrive(fetchUrl, user)
                    FB_HOST_RE.containsMatchIn(lower) -> extractAllFacebook(fetchUrl, user)
                    else -> emptyList()
                })
            } catch (e: Exception) { if (e is kotlinx.coroutines.CancellationException) throw e; emptyList() }
            catch (_: StackOverflowError) { emptyList() }
        } ?: emptyList()
    }

    /** JSON bersarang lebih dalam dari [maxDepth] (issue #2371)?
     *  Parser org.json rekursif: array/objek puluhan ribu tingkat
     *  melempar StackOverflowError (Error, lolos catch Exception).
     *  Pindai sadar-string agar kurung di dalam string tak terhitung.
     *  Murni agar bisa di-unit-test. */
    internal fun jsonNestingTooDeep(text: String, maxDepth: Int = 512): Boolean {
        var depth = 0
        var inString = false
        var escaped = false
        for (c in text) {
            if (inString) {
                when {
                    escaped -> escaped = false
                    c == '\\' -> escaped = true
                    c == '"' -> inString = false
                }
                continue
            }
            when (c) {
                '"' -> inString = true
                '{', '[' -> if (++depth > maxDepth) return true
                '}', ']' -> if (depth > 0) depth--
            }
        }
        return false
    }

    /** Parse JSONObject yang gagal-tertutup untuk JSON terlalu
     *  dalam / tak sah (issue #2371). */
    internal fun parseJsonObjectOrNull(text: String): JSONObject? =
        if (jsonNestingTooDeep(text)) null
        else runCatching { JSONObject(text) }.getOrNull()

    /** Parse JSONArray dengan gerbang kedalaman yang sama
     *  (issue #2903). */
    internal fun parseJsonArrayOrNull(text: String): JSONArray? =
        if (jsonNestingTooDeep(text)) null
        else runCatching { JSONArray(text) }.getOrNull()

    // ── TikTok ───────────────────────────────────────────────────────────

    private fun extractTikTok(url: String): Result? {
        val options = extractAllTikTok(url)
        return options.firstOrNull { it.quality.contains("HD", ignoreCase = true) }
            ?: options.firstOrNull()
    }

    private fun extractAllTikTok(url: String): List<Result> {
        val encoded = URLEncoder.encode(url, "UTF-8")
        // tikwm.com punya beberapa host; coba www dulu lalu tanpa www sebagai cadangan
        // (salah satu bisa diblokir sesaat oleh ISP atau throttling API).
        val hosts = listOf("https://www.tikwm.com", "https://tikwm.com")
        // Cap tahap (#266): dua host x rantai redirect helper bisa menduduki
        // thread IO jauh melewati batas total bila keduanya menggantung.
        // Anggaran PER HOST (issue #1492): satu rantai httpGet bisa
        // menggantung sampai 30 dtk, lebih besar dari cap tahap 20 dtk —
        // host pertama yang menggantung (mode blokir ISP: paket dibuang)
        // memakan seluruh cap sehingga host cadangan tak pernah dicoba.
        // Anggaran yang menyadari SISA tahap (issue #1517): cap datar
        // 9 dtk per host dari #1492 juga membunuh host lambat-tapi-hidup
        // (respons sah tikwm bisa 10-18 dtk), jadi host pertama kini
        // mendapat jatah lebih besar (tikTokHostBudgetMs: sampai 12 dtk
        // dengan 6 dtk selalu dicadangkan untuk host berikutnya) dan
        // host berikutnya memakai min(9 dtk, sisa tahap). Host
        // menggantung tetap terpotong dan cadangan sungguh dapat
        // giliran; cap luar 20 dtk tetap penjaga totalnya.
        // Tanpa submit bersarang (issue #1518): httpGet dipanggil
        // LANGSUNG di benang tahap luar — cap bersarang #1492/#1517
        // menduduki DUA benang stageExecutor (pool plafon 8 bersama)
        // per panggilan host dan benang dalamnya tetap berjalan
        // sesudah cap luar lewat. Timeout per hop dan deadline rantai
        // httpGet sama-sama diikat ke anggaran host (chainBudgetMs),
        // jadi total satu host sejalan anggarannya tanpa benang kedua.
        val obj = runStageCapped(20_000L) {
            var found: JSONObject? = null
            val stageStartNanos = System.nanoTime()
            for ((index, host) in hosts.withIndex()) {
                val remainingMs = 20_000L - (System.nanoTime() - stageStartNanos) / 1_000_000L
                if (remainingMs <= 0L) break
                val budgetMs = tikTokHostBudgetMs(index, remainingMs)
                // Sisa di bawah 1 dtk tak cukup untuk satu percobaan
                // HTTP bermakna (lantai timeout hop helper) — berhenti
                // sama seperti sisa habis.
                if (budgetMs < 1_000L) break
                val json = httpGet(
                    "$host/api/?url=$encoded&hd=1",
                    timeoutMs = budgetMs.toInt(),
                    chainBudgetMs = budgetMs
                ) ?: continue
                val parsed = parseJsonObjectOrNull(json) ?: continue
                if (parsed.optInt("code", -1) == 0) {
                    found = parsed
                    break
                }
            }
            found
        }
        val data = obj?.optJSONObject("data") ?: return emptyList()
        val title = capExtractTitle(data.optString("title", ""))
        // optJSONObject/optString tak pernah melempar (try/catch lama kode
        // mati, issue #1466); objek author yang absen menghasilkan null
        // yang dulu ter-render harfiah "null" ke nama berkas.
        val author = data.optJSONObject("author")?.optString("unique_id", "")
        val id = data.optString("id", "")
        val namePrefix = tikTokNamePrefix(author, id)
        val options = mutableListOf<Result>()

        // Nama berkas memuat label kualitas (issue #1522): HD dan SD
        // dulu bernama persis sama ("$namePrefix.mp4") sehingga dua
        // unduhan dari video yang sama tak terbedakan dari namanya —
        // kelas cacat yang sudah ditutup situs lain (#1461/#1511).
        // URL dari respons API pihak ketiga wajib lolos saringan host
        // yang sama seperti redirect (issue #1559): cek startsWith("http")
        // saja membiarkan URL loopback/metadata menjadi opsi unduhan.
        val hdUrl = data.optString("hdplay", "")
        if (isExtractRedirectAllowed(hdUrl)) {
            options.add(Result(hdUrl, "${namePrefix}_HD.mp4", title, "HD", MIME_MP4))
        }
        val sdUrl = data.optString("play", "")
        if (isExtractRedirectAllowed(sdUrl)) {
            options.add(Result(sdUrl, "${namePrefix}_SD.mp4", title, "SD", MIME_MP4))
        }
        val wmUrl = data.optString("wmplay", "")
        if (isExtractRedirectAllowed(wmUrl) && wmUrl != sdUrl) {
            options.add(Result(wmUrl, "${namePrefix}_wm.mp4", title, "SD (watermark)", MIME_MP4))
        }
        // Posting foto/slideshow (issue #1469): field images respons
        // tikwm dulu diabaikan total sehingga tautan foto selalu tanpa
        // hasil; kini menjadi opsi gambar seperti jalur foto situs lain.
        options.addAll(tikTokImageResults(data, namePrefix, title))
        return options
    }

    /** Anggaran waktu per host tikwm dari sisa anggaran tahap
     *  (murni, issue #1517). Host pertama: min(12 dtk, sisa - 6 dtk
     *  cadangan untuk host berikutnya) dengan lantai min(3 dtk, sisa)
     *  agar sisa kecil tetap dicoba; host berikutnya: min(9 dtk,
     *  sisa). Sisa <= 0 menghasilkan 0 (pemanggil berhenti). Host
     *  lambat-tapi-hidup 10-12 dtk di host pertama kini bisa tuntas
     *  (cap datar 9 dtk #1492 membunuhnya), sementara host menggantung
     *  tetap terpotong dan cadangan selalu kebagian sisa. */
    internal fun tikTokHostBudgetMs(hostIndex: Int, remainingStageMs: Long): Long {
        if (remainingStageMs <= 0L) return 0L
        return if (hostIndex <= 0) {
            minOf(12_000L, remainingStageMs - 6_000L)
                .coerceAtLeast(minOf(3_000L, remainingStageMs))
        } else {
            minOf(9_000L, remainingStageMs)
        }
    }

    /** Hasil gambar dari field `images` respons tikwm (murni, issue
     *  #1469): tiap entri http menjadi Result "Photo <n>" bernama
     *  "<prefix>_<n>.jpg"; nomor berurutan atas hasil yang diterima
     *  (entri tak valid tak meninggalkan lubang nomor). */
    internal fun tikTokImageResults(
        data: JSONObject,
        namePrefix: String,
        title: String
    ): List<Result> {
        val images = data.optJSONArray("images") ?: return emptyList()
        val out = mutableListOf<Result>()
        for (i in 0 until minOf(images.length(), MAX_EXTRACT_CANDIDATES)) {
            if (out.size >= MAX_EXTRACT_RESULTS) break
            val img = images.optString(i, "")
            if (!isExtractRedirectAllowed(img)) continue
            val n = out.size + 1
            out.add(Result(img, "${namePrefix}_$n.jpg", title, "Photo $n", "image/jpeg"))
        }
        return out
    }

    /** Awalan nama berkas TikTok (murni, issue #1466): komponen kosong/
     *  absen dibuang sehingga nama tak memuat literal "null" dan tak
     *  meninggalkan underscore ganda; author + id lengkap menghasilkan
     *  bentuk lama "TikTok_<author>_<id>". Author/id berasal dari
     *  respons API pihak ketiga (tikwm) sehingga disanitasi di sumber
     *  dengan sanitizeFileName seperti jalur Twitter (issue #1566);
     *  untuk unique_id/id sah (huruf/angka/titik/underscore) hasilnya
     *  identik dengan bentuk lama. */
    internal fun tikTokNamePrefix(author: String?, id: String): String {
        fun clean(s: String?): String {
            val t = s?.trim().orEmpty()
            return if (t.isEmpty()) "" else sanitizeFileName(t)
        }
        return listOf("TikTok", clean(author), clean(id))
            .filter { it.isNotBlank() }
            .joinToString("_")
    }

    // ── Instagram ────────────────────────────────────────────────────────

    private val IG_HEADERS = mapOf(
        "User-Agent" to "Mozilla/5.0 (compatible; Googlebot/2.1; +http://www.google.com/bot.html)",
        "Accept" to "text/html"
    )

    private fun extractInstagram(url: String, user: Map<String, String> = emptyMap()): Result? {
        val options = extractAllInstagram(url, user)
        return options.firstOrNull()
    }

    private fun extractAllInstagram(url: String, user: Map<String, String> = emptyMap()): List<Result> {
        val shortcode = instagramShortcode(url) ?: return emptyList()
        val options = mutableListOf<Result>()

        // Kedua strategi dibungkus cap tahap (issue #1526, pola #246):
        // tanpa cap, dua rantai fetch ber-deadline 30 dtk berurutan
        // bisa memakan seluruh cap total ekstraksi 60 dtk sehingga
        // strategi kedua terpotong timeout luar di tengah jalan.
        // Jatah 24+24 = 48 dtk menyisakan ruang parse di bawah cap
        // total; cap membungkus fetch saja, parse tetap di luar
        // (sama seperti jalur Facebook).

        // Strategi 1: embed page — data carousel presisi (hanya foto/video milik post ini)
        // Format contextJSON":"{...}" berisi edge_sidecar_to_children lengkap.
        val embedResult = runStageCapped(24_000L) {
            httpGetWithCookies(
                "https://www.instagram.com/p/$shortcode/embed/captioned/", IG_HEADERS + user
            )
        }
        val embedHtml = embedResult?.body
        val igCookies = embedResult?.cookies.orEmpty()
        val igHostOnly = embedResult?.hostOnlyNames.orEmpty()
        val igDomains = embedResult?.cookieDomains.orEmpty()
        if (embedHtml != null && embedHtml.length > 1000) {
            val media = extractContextJson(embedHtml)
            if (media != null) {
                val all = extractAllFromMedia(media, shortcode, igCookies, igHostOnly, igDomains)
                if (all.isNotEmpty()) {
                    options.addAll(all)
                }
            }
        }

        // img_index dihitung SEBELUM strategi 2 (issue #1180): strategi
        // itu membutuhkannya untuk memutuskan posisi video (lihat bawah).
        val imgIndex = IG_IMG_INDEX_RE.find(url)?.groupValues?.get(1)?.toIntOrNull()

        // Strategi 2: halaman utama via Googlebot — hanya bila embed gagal
        if (options.isEmpty()) {
            val httpResult = runStageCapped(24_000L) {
                httpGetWithCookies("https://www.instagram.com/p/$shortcode/", IG_HEADERS + user)
            }
            val pageCookies = httpResult?.cookies.orEmpty()
            val pageHostOnly = httpResult?.hostOnlyNames.orEmpty()
            val pageDomains = httpResult?.cookieDomains.orEmpty()
            val pageHtml = httpResult?.body
            if (pageHtml != null && pageHtml.length > 1000) {
                // Konteks post pada halaman utama (bila ter-parse) menjadi
                // daftar putih ID berkas untuk pindai di bawah (issue
                // #1568): foto scontent milik kiriman lain yang kebetulan
                // ada di halaman yang sama tak lagi teratribusi ke post ini.
                val contextIds = extractContextJson(pageHtml)
                    ?.let { igContextFileIds(it) }.orEmpty()
                val displayUrls = extractAllDisplayUrlsFromPage(pageHtml, contextIds)
                displayUrls.forEachIndexed { idx, imgUrl ->
                    options.add(Result(imgUrl, "Instagram_${shortcode}_${idx+1}.jpg",
                        "Instagram $shortcode", "Photo ${idx+1}", "image/jpeg", cookies = scopedResultCookies("www.instagram.com", imgUrl, pageCookies, pageHostOnly, pageDomains)))
                }
                val videoUrl = extractVideoFromPage(pageHtml)
                if (videoUrl != null && isExtractRedirectAllowed(videoUrl)) {
                    val videoResult = Result(videoUrl, "Instagram_${shortcode}.mp4",
                        "Instagram $shortcode", "Video", MIME_MP4, cookies = scopedResultCookies("www.instagram.com", videoUrl, pageCookies, pageHostOnly, pageDomains))
                    // Video disisipkan di depan HANYA bila tak ada
                    // img_index (issue #1180): img_index menomori item
                    // carousel, dan sisipan di indeks 0 menggeser nomor
                    // semua foto sesudahnya sehingga pilihan pengguna
                    // meleset satu. Dengan img_index, video ditambahkan
                    // di akhir agar nomor foto hasil pindai halaman —
                    // satu-satunya penomoran yang strategi ini punya —
                    // tetap sejajar posisi carousel untuk foto.
                    if (imgIndex == null) {
                        options.add(0, videoResult)
                    } else {
                        options.add(videoResult)
                    }
                }
            }
        }

        // Dukungan img_index dari URL: pilih item tertentu di carousel
        if (imgIndex != null && imgIndex > 0 && imgIndex <= options.size) {
            val selected = options[imgIndex - 1]
            return listOf(selected)
        }
        return options
    }

    /** ID berkas milik post dari objek media contextJSON (issue #1568):
     *  display_url/video_url media utama + semua node sidecar, dipetakan
     *  lewat pola ID yang sama seperti dedup pindai halaman. Murni. */
    internal fun igContextFileIds(media: JSONObject): Set<String> {
        val urls = mutableListOf<String>()
        fun collect(obj: JSONObject?) {
            if (obj == null) return
            obj.optString("display_url").takeIf { it.isNotEmpty() }?.let { urls.add(it) }
            obj.optString("video_url").takeIf { it.isNotEmpty() }?.let { urls.add(it) }
        }
        collect(media)
        val edges = media.optJSONObject("edge_sidecar_to_children")?.optJSONArray("edges")
        if (edges != null) {
            // Plafon pindai (issue #2603): carousel sah <= 20 node;
            // edges raksasa dari respons pihak ketiga tak dipindai
            // seluruhnya.
            for (i in 0 until minOf(edges.length(), MAX_EXTRACT_CANDIDATES)) {
                collect(edges.optJSONObject(i)?.optJSONObject("node"))
            }
        }
        val ids = mutableSetOf<String>()
        for (u in urls) {
            IG_FILE_ID_RE.find(u)?.groupValues?.get(1)?.let { ids.add(it) }
        }
        return ids
    }

    // internal agar bisa di-unit-test (issue #1568).
    internal fun extractAllDisplayUrlsFromPage(
        html: String,
        onlyFileIds: Set<String> = emptySet()
    ): List<String> {
        // Semua URL gambar dari CDN Instagram (scontent*.cdninstagram.com).
        // Path CDN bervariasi (t39.30808-6, t51.82787-15, t51.82787-19, dst),
        // jadi jangan dikunci ke satu pola path. Buang profil pic (t51.2885-*),
        // dedup per ID file, lalu utamakan versi resolusi penuh.
        // Satu lintasan pola longgar (issue #1441): pola utama adalah
        // subhimpunan pola cadangan (span sama untuk URL cdninstagram —
        // keduanya rakus sampai kutip penutup), jadi tiap kecocokan
        // diklasifikasikan per string pendeknya: yang memenuhi pola
        // utama masuk keranjang utama, sisanya cadangan. Pilihan akhir
        // persis perilaku lama: utama bila tak kosong, selain itu
        // cadangan — tanpa memindai halaman dua kali.
        // Dedup per ID file SELAMA pindai dengan plafon konstruksi
        // (issue #2603): halaman 16 MB berisi ratusan ribu URL
        // scontent dulu membangun ratusan ribu String + peta dedup
        // sebelum take(20). Kini distinct per keranjang diplafon
        // MAX_EXTRACT_CANDIDATES dan kecocokan yang diperiksa
        // diplafon 2000; ID konteks (onlyFileIds) selalu diterima
        // agar pembatasan atribusi #1568 tak kehilangan targetnya,
        // dan varian ID yang sudah ada tetap boleh menang.
        // Pemenang per ID adalah varian berdimensi terbesar (issue
        // #1414) — tanpa penanda (resolusi penuh) selalu terbesar,
        // seri mempertahankan kemunculan pertama.
        val primary = linkedMapOf<String, String>()
        val fallback = linkedMapOf<String, String>()
        for (match in scanIgImageUrls(html)) {
            val raw = unescapePlayer(match)
            if (!raw.startsWith("http") || !isExtractRedirectAllowed(raw) ||
                raw.contains("/t51.2885-")) continue
            val bucket = if (IG_IMG_URL_RE.containsMatchIn(match)) {
                primary
            } else {
                fallback
            }
            val fid = IG_FILE_ID_RE.find(raw)?.groupValues?.get(1) ?: raw
            if (fid in bucket || bucket.size < MAX_EXTRACT_CANDIDATES ||
                fid in onlyFileIds) {
                bucket[fid] = pickIgVariant(bucket[fid], raw)
            }
        }
        val byFileId = if (primary.isNotEmpty()) primary else fallback
        val all = byFileId.values.take(20).toList()
        // Pembatasan atribusi (issue #1568): bila ID milik post dari
        // konteks tersedia dan beririsan dengan hasil pindai, hanya ID
        // itu yang menjadi opsi — foto kiriman terkait/pratinjau lain
        // di halaman yang sama gugur. Irisan kosong berarti bentuk ID
        // konteks tak sejajar pindai; daftar penuh dipertahankan agar
        // strategi cadangan ini tak patah.
        if (onlyFileIds.isEmpty()) return all
        val restricted = byFileId.entries
            .filter { it.key in onlyFileIds }
            .map { it.value }
        return if (restricted.isNotEmpty()) restricted.take(20) else all
    }

    /** Luas varian foto Instagram dari penanda sNNNxNNN (issue #1414);
     *  tanpa penanda = resolusi penuh, dinilai terbesar. Dimensi
     *  dijepit agar perkalian tak meluap pada penanda absurd. */
    internal fun igVariantArea(url: String): Long {
        val m = IG_SIZE_MARKER_RE.find(url) ?: return Long.MAX_VALUE
        // Penanda absurd yang gagal parse dinilai nol, bukan
        // resolusi penuh (issue #2782): URL-nya kemungkinan
        // mati dan tak boleh memenangkan dedupe varian.
        val w = m.groupValues[1].toLongOrNull() ?: return 0L
        val h = m.groupValues[2].toLongOrNull() ?: return 0L
        return w.coerceAtMost(1_000_000L) * h.coerceAtMost(1_000_000L)
    }

    /** Pemenang dedup varian per ID berkas (issue #1414): kandidat hanya
     *  menggantikan bila dimensinya lebih besar; seri mempertahankan
     *  yang pertama. Logika lama berbasis substring membiarkan varian
     *  s150 menimpa s640 yang sudah tersimpan. internal agar bisa
     *  di-unit-test. */
    internal fun pickIgVariant(existing: String?, candidate: String): String =
        if (existing == null || igVariantArea(candidate) > igVariantArea(existing)) candidate
        else existing

    private fun extractVideoFromPage(html: String): String? {
        val idx = html.indexOf("video_versions")
        if (idx < 0) return null
        val raw = html.substring(idx, minOf(idx + 5000, html.length))
        val unescaped = unescapePlayer(raw)
        val videoRegex = IG_VIDEO_URL_RE
        val match = videoRegex.find(unescaped) ?: return null
        // Pass kedua via helper (semantik identik dengan rantai lama:
        // amankan sisa escape ganda seperti `&amp;amp;` di URL hasil match).
        return unescapePlayer(match.groupValues[1])
    }

    /** Pindai isi string JS ter-escape mulai dari [from] (tepat sesudah
     *  kutip pembuka) sampai kutip penutup TAK ter-escape pertama; null
     *  bila string tak berujung. Pola yang sama dengan pemindai format 1
     *  di extractContextJson — regex tangkap seperti (.+?)" tidak bisa
     *  dipakai di sini karena berhenti di kutip ter-escape pertama
     *  (issue #635). internal agar bisa di-unit-test. */
    internal fun scanEscapedJsString(
        html: String,
        from: Int,
        maxChars: Int = Int.MAX_VALUE
    ): String? {
        var i = from
        // Plafon adalah panjang token maksimum: kutip penutup tepat
        // sesudah token sebesar plafon harus ikut terlihat, jadi
        // batas pindai satu char lebih jauh dari plafon isi.
        val limit = minOf(html.length.toLong(), from.toLong() + maxChars + 1).toInt()
        while (i < limit) {
            val c = html[i]
            if (c == '\\' && i + 1 < html.length) { i += 2; continue }
            if (c == '"') return html.substring(from, i)
            i++
        }
        return null
    }

    // internal agar bisa di-unit-test (pola yang sama dengan scanEscapedJsString).
    internal fun extractContextJson(html: String): JSONObject? {
        // Plafon kerja (issue #2295): kandidat contextJSON/token tak
        // terbatas dan tiap kandidat memindai+menyalin sisa dokumen
        // membuat halaman jahat kuadratik. Jumlah kandidat yang
        // dicoba dan total char yang dipindai dibatasi; token sah
        // Instagram jauh di bawah plafon ini.
        var candidatesLeft = 64
        var scanBudget = 16_000_000
        // Format 1 (embed page): contextJSON":"{escaped JSON}"
        val embedKey = "contextJSON\":\""
        // Semua kemunculan dicoba (issue #666): kemunculan pertama yang
        // rusak/decoy tidak lagi membatalkan seluruh format 1 — pola yang
        // sama dengan iterasi findAll format 2/3 pada issue #652.
        var searchFrom = 0
        while (candidatesLeft > 0 && scanBudget > 0) {
            val embedIdx = html.indexOf(embedKey, searchFrom)
            if (embedIdx < 0) break
            candidatesLeft--
            val start = embedIdx + embedKey.length
            var i = start
            val scanLimit = minOf(html.length, start + scanBudget)
            while (i < scanLimit) {
                val c = html[i]
                if (c == '\\' && i + 1 < html.length) { i += 2; continue }
                if (c == '"') break
                i++
            }
            scanBudget -= (i - start)
            if (i > start && i < html.length) {
                val token = unescapeJsToken(html.substring(start, i)).replace("\\\\", "\\")
                try {
                    val obj = parseJsonObjectOrNull(token)
                    val gql = obj?.optJSONObject("gql_data")
                    val media = gql?.optJSONObject("shortcode_media")
                    if (media != null) return media
                    val context = obj?.optJSONObject("context")
                    val ctxMedia = context?.optJSONObject("media")
                    if (ctxMedia != null) return ctxMedia
                } catch (_: Exception) { /* lanjut */ } // audit-ignore: file_scoped_catch_all, kotlin_empty_catch (kandidat media tak ter-parse: lanjut ke kandidat berikut)
            }
            // Maju melewati kemunculan ini; token kosong (i == start)
            // pun tetap harus memajukan kursor agar loop berhenti.
            searchFrom = if (i > start) i else start + 1
        }
        // Format 2: contextJSON = "..." (JS assignment)
        // Format 3: "token": "..."
        // Satu lintasan gabungan atas halaman (issue #1441): pola
        // gabungan menemukan kedua format dalam SATU findAll; kandidat
        // format 2 dicoba langsung sesuai urutan halaman, kandidat
        // format 3 ditampung dan dicoba sesudahnya — urutan coba persis
        // perilaku lama (semua format 2 sebelum format 3), string hanya
        // berjalan sekali. SEMUA kecocokan per format tetap dicoba
        // (issue #652).
        val tokenCandidates = mutableListOf<MatchResult>()
        // Plafon kecocokan yang diperiksa (issue #2640): token
        // ke-65 dst tak lagi membuat findAll berjalan sampai
        // akhir dokumen; konteks sah jauh di bawah plafon ini.
        var matchesExamined = 0
        for (match in IG_CONTEXT_OR_TOKEN_RE.findAll(html)) {
            if (++matchesExamined > MAX_EXTRACT_CANDIDATES * 2) break
            if (candidatesLeft <= 0 && tokenCandidates.size >= 64) break
            if (match.value.startsWith("contextJSON")) {
                if (candidatesLeft <= 0 || scanBudget <= 0) break
                candidatesLeft--
                val budget = intArrayOf(scanBudget)
                val media = igTokenMedia(html, match, budget)
                scanBudget = budget[0]
                media?.let { return it }
            } else if (tokenCandidates.size < 64) {
                tokenCandidates.add(match)
            }
        }
        for (match in tokenCandidates) {
            if (candidatesLeft <= 0 || scanBudget <= 0) break
            candidatesLeft--
            val budget = intArrayOf(scanBudget)
            val media = igTokenMedia(html, match, budget)
            scanBudget = budget[0]
            media?.let { return it }
        }
        return null
    }

    /** Coba satu kandidat token format 2/3: regex hanya MELACAK kutip
     *  pembuka; isi token dipindai sadar-escape (issue #635) — tangkapan
     *  regex berhenti di kutip ter-escape pertama dan tak pernah lolos
     *  parse JSON. Mengembalikan objek media bila token memuatnya. */
    private fun igTokenMedia(
        html: String,
        match: MatchResult,
        scanBudget: IntArray
    ): JSONObject? {
        val from = match.range.last + 1
        val raw = scanEscapedJsString(html, from, scanBudget[0])
        // Kurangi anggaran sebesar yang benar-benar dipindai
        // (kandidat gagal pindai menghabiskan sisanya).
        scanBudget[0] -= raw?.length ?: minOf(scanBudget[0], html.length - from)
        if (raw == null) return null
        val token = unescapeJsToken(raw)
        try {
            val obj = parseJsonObjectOrNull(token)
            val gql = obj?.optJSONObject("gql_data")
            if (gql != null) {
                val media = gql.optJSONObject("shortcode_media")
                if (media != null) return media
            }
            val context = obj?.optJSONObject("context")
            if (context != null) {
                val media = context.optJSONObject("media")
                if (media != null) return media
            }
        } catch (_: Exception) { /* lanjut */ } // audit-ignore: file_scoped_catch_all, kotlin_empty_catch (kandidat media tak ter-parse: lanjut ke kandidat berikut)
        return null
    }

    private fun extractAllFromMedia(
        media: JSONObject,
        shortcode: String,
        cookies: String,
        hostOnlyNames: Set<String> = emptySet(),
        cookieDomains: Map<String, String> = emptyMap()
    ): List<Result> {
        val results = mutableListOf<Result>()
        // Cek carousel dulu
        val sidecar = media.optJSONObject("edge_sidecar_to_children")
        val edges = sidecar?.optJSONArray("edges")
        if (edges != null && edges.length() > 0) {
            for (i in 0 until minOf(edges.length(), MAX_EXTRACT_CANDIDATES)) {
                if (extractCandidateCapReached(results.size)) break
                val node = edges.optJSONObject(i)?.optJSONObject("node") ?: continue
                if (node.optBoolean("is_video", false)) {
                    val cv = node.optString("video_url", "")
                    if (isExtractRedirectAllowed(cv)) {
                        // Berindeks seperti node foto di loop yang sama:
                        // carousel berisi >=2 video sebelumnya menghasilkan
                        // nama + label yang persis sama (issue #432).
                        results.add(Result(cv, "Instagram_${shortcode}_${i+1}.mp4", "Instagram $shortcode", "Video ${i+1}", MIME_MP4, cookies = scopedResultCookies("www.instagram.com", cv, cookies, hostOnlyNames, cookieDomains)))
                    }
                } else {
                    val img = node.optString("display_url", "")
                    if (isExtractRedirectAllowed(img)) {
                        results.add(Result(img, "Instagram_${shortcode}_${i+1}.jpg", "Instagram $shortcode", "Photo ${i+1}", "image/jpeg", cookies = scopedResultCookies("www.instagram.com", img, cookies, hostOnlyNames, cookieDomains)))
                    }
                }
            }
        }
        if (results.isEmpty()) {
            // Single video atau foto
            val videoUrl = media.optString("video_url", "")
            if (isExtractRedirectAllowed(videoUrl)) {
                results.add(Result(videoUrl, "Instagram_${shortcode}.mp4", "Instagram $shortcode", "Video", MIME_MP4, cookies = scopedResultCookies("www.instagram.com", videoUrl, cookies, hostOnlyNames, cookieDomains)))
            }
            val displayUrl = media.optString("display_url", "")
            if (isExtractRedirectAllowed(displayUrl) && results.isEmpty()) {
                results.add(Result(displayUrl, "Instagram_${shortcode}.jpg", "Instagram $shortcode", "Photo", "image/jpeg", cookies = scopedResultCookies("www.instagram.com", displayUrl, cookies, hostOnlyNames, cookieDomains)))
            }
        }
        return results
    }

    // ── YouTube ────────────────────────────────────────────────────────

    private fun extractYouTube(url: String, user: Map<String, String> = emptyMap()): Result? {
        val options = extractAllYouTube(url, user)
        return options.firstOrNull()
    }

    private fun extractAllYouTube(url: String, user: Map<String, String> = emptyMap()): List<Result> {
        val videoId = extractYouTubeId(url) ?: return emptyList()
        // Jam tahap untuk strategi 3 (#1634): cap balapan dihitung dari
        // sisa anggaran total, bukan angka tetap.
        val ytStartNanos = System.nanoTime()

        // Strategi 1: VISIONOS player API — URL stream tanpa n-signature.
        // URL adaptif dari client ini bisa langsung di-download (tidak 403).
        // Kedua strategi dibungkus cap tahap (#266): fetch pemblokir tidak
        // patuh withTimeoutOrNull, jadi tanpa cap satu strategi bisa
        // menduduki thread IO jauh melewati batas total 60 detik.
        val (vision, visionPage) = runStageCapped(24_000L) {
            extractYouTubeViaVisionos(videoId, user)
        } ?: (null to null)
        if (vision != null) {
            return listOf(vision)
        }

        // Strategi 2: halaman WEB (ytInitialPlayerResponse) + fallback Piped/Invidious.
        // Halaman yang sudah diunduh strategi VISIONOS untuk visitorData
        // dipasok sebagai prefetchedPage (issue #1429, memasok seam
        // #1413): satu unduhan halaman per ekstraksi bila isinya cukup;
        // strategi halaman tetap mengunduh halaman watch sendiri bila
        // halaman pakai-ulang tak memuat player response.
        val page = runStageCapped(30_000L) {
            extractYouTubeFromPage(url, videoId, user, prefetchedPage = visionPage)
        } ?: emptyList()
        if (page.isNotEmpty()) return page

        // Strategi 3: balapan Piped/Invidious/Cobalt (#1634). Dulu balapan
        // ini hanya jalan dari DALAM strategi halaman bila opsi halaman
        // ada tapi semua 403 (:1072) — halaman gagal-parse/kosong
        // (age-gate/consent/region-block, format halaman berubah) langsung
        // gagal total walau ketiga layanan ini tersedia. Kini halaman
        // kosong pun jatuh ke balapan; cap-nya sisa anggaran total supaya
        // hasilnya tak dibuang timeout luar (#1525).
        val elapsedMs = (System.nanoTime() - ytStartNanos) / 1_000_000
        val raceCapMs = youtubeFallbackRaceCapMs(elapsedMs)
        if (raceCapMs <= 0L) return emptyList()
        return runStageCapped(raceCapMs) {
            extractYouTubeViaFallbackRace(videoId)
        } ?: emptyList()
    }

    /** Cap tahap balapan fallback YouTube strategi 3 (#1634): sisa
     *  anggaran total 60 dtk dikurangi yang sudah terbakar strategi 1+2,
     *  minus cadangan perakitan, dibatasi anggaran balapan sendiri
     *  (20 dtk). Nol = jangan jalankan balapan: hasilnya pasti dibuang
     *  timeout luar (pelajaran #1525). Murni. */
    internal fun youtubeFallbackRaceCapMs(elapsedMs: Long): Long =
        (EXTRACT_TOTAL_TIMEOUT_MS - elapsedMs - FALLBACK_ASSEMBLY_RESERVE_MS)
            .coerceIn(0L, FALLBACK_RACE_BUDGET_MS)

    /** ytInitialPlayerResponse dari HTML halaman lewat
     *  ekstraksi kurung seimbang linear (issue #3000).
     *  Null bila tak ditemukan. */
    private fun findPlayerResponseJson(pageHtml: String): String? =
        extractBalancedPlayerResponse(pageHtml)

    private fun extractYouTubeFromPage(
        url: String,
        videoId: String,
        user: Map<String, String> = emptyMap(),
        prefetchedPage: HttpResult? = null
    ): List<Result> {
        // Awal tahap untuk anggaran probe #824: kedua pemanggil
        // membungkus fungsi ini dengan runStageCapped(30_000L).
        val stageStartNanos = System.nanoTime()
        fun downloadWatchPage(): HttpResult? = httpGetWithCookies(
            "https://www.youtube.com/watch?v=$videoId",
            mapOf(
                "User-Agent" to YT_PAGE_UA,
                "Accept-Language" to YT_LANG
            ) + user,
            timeoutMs = PAGE_TIMEOUT_MS
        )
        // Halaman hasil unduhan strategi sebelumnya dipakai ulang bila
        // diberikan (issue #1413): unduhan ratusan KB itu tak perlu
        // diulang. Bila halaman pakai-ulang tak memuat player response
        // (issue #1429: sumbernya halaman shorts VISIONOS yang bisa
        // bervarian ringkas), halaman watch tetap diunduh sekali sebagai
        // cadangan agar strategi ini tak kehilangan peluang lamanya.
        var httpResult = prefetchedPage ?: downloadWatchPage() ?: return emptyList()
        var playerJson = findPlayerResponseJson(httpResult.body)
        if (playerJson == null && prefetchedPage != null) {
            httpResult = downloadWatchPage() ?: return emptyList()
            playerJson = findPlayerResponseJson(httpResult.body)
        }
        val pageHtml = httpResult.body
        val ytCookies = httpResult.cookies
        val ytHostOnly = httpResult.hostOnlyNames
        val ytDomains = httpResult.cookieDomains
        val playerJsonText = playerJson ?: return emptyList()

        try {
            val data = parseJsonObjectOrNull(playerJsonText) ?: return emptyList()
            // Judul TIDAK ada di level atas player response — ia di
            // videoDetails (atau microformat); membaca "title" di level
            // atas selalu jatuh ke nama generik (issue #433).
            val title = capExtractTitle(
                data.optJSONObject("videoDetails")?.optString("title")?.takeIf { it.isNotBlank() }
                    ?: data.optJSONObject("microformat")?.optJSONObject("playerMicroformatRenderer")
                        ?.optJSONObject("title")?.optString("simpleText")?.takeIf { it.isNotBlank() }
                    ?: "YouTube_$videoId"
            )
            val streamingData = data.optJSONObject("streamingData") ?: return emptyList()
            // Baca both formats (muxed) AND adaptiveFormats (separate video/audio)
            val muxedFormats = streamingData.optJSONArray("formats")
            val adaptiveFormats = streamingData.optJSONArray("adaptiveFormats")
            val allFormats = mutableListOf<JSONObject>()
            muxedFormats?.let {
                for (i in 0 until minOf(it.length(), MAX_EXTRACT_CANDIDATES)) {
                    if (extractCandidateCapReached(allFormats.size)) break
                    it.optJSONObject(i)?.let { f -> allFormats.add(f) }
                }
            }
            if (allFormats.isEmpty() && adaptiveFormats == null) return emptyList()
            val options = mutableListOf<Result>()
            // Nama aman dihitung SEKALI di luar loop (issue #1178):
            // sanitasi judul yang sama tak perlu diulang per format
            // dan per stream adaptif.
            val safeName = sanitizeFileName(title)

            for (fmt in allFormats) {
                if (extractCandidateCapReached(options.size)) break
                val videoUrl = fmt.optString("url", "")
                if (isExtractRedirectAllowed(videoUrl)) {
                    val quality = fmt.optString("qualityLabel", "Unknown")
                    val mimeType = fmt.optString("mimeType", MIME_MP4)
                    val ext = if (mimeType.contains("webm")) "webm" else "mp4"
                    options.add(Result(videoUrl, youtubeFileName(safeName, quality, ext), title, quality, mimeType, cookies = scopedResultCookies("www.youtube.com", videoUrl, ytCookies, ytHostOnly, ytDomains)))
                }
            }
            // Entri adaptiveFormats dinilai terpisah (issue #537):
            // format video-only di sana dulu dicampur setara dengan
            // formats progresif sehingga ditawarkan sebagai unduhan
            // utuh yang bisu. Kini video-only hanya masuk sebagai
            // pasangan adaptif dengan audio terbaik dari daftar yang
            // sama; tanpa pasangan, ia dilewati. Entri audio-only juga
            // dilewati sebagai opsi mandiri (issue #1324): tempatnya
            // hanya sebagai pasangan adaptif — menawarkannya sebagai
            // unduhan "video" .mp4 yang isinya hanya suara adalah
            // jebakan untuk pengguna.
            if (adaptiveFormats != null) {
                val audioAd = bestAdaptivePair(streamingData).second
                for (i in 0 until minOf(adaptiveFormats.length(), MAX_EXTRACT_CANDIDATES)) {
                    if (extractCandidateCapReached(options.size)) break
                    val fmt = adaptiveFormats.optJSONObject(i) ?: continue
                    val videoUrl = fmt.optString("url", "")
                    if (!isExtractRedirectAllowed(videoUrl)) continue
                    val quality = fmt.optString("qualityLabel", "Unknown")
                    val mimeType = fmt.optString("mimeType", MIME_MP4)
                    val ext = if (mimeType.contains("webm")) "webm" else "mp4"
                    if (isVideoOnlyMime(mimeType)) {
                        if (audioAd.isEmpty()) continue
                        options.add(
                            Result(
                                videoUrl, youtubeFileName(safeName, quality, ext), title, quality, mimeType,
                                cookies = scopedResultCookies("www.youtube.com", videoUrl, ytCookies, ytHostOnly, ytDomains), videoUrl = videoUrl, audioUrl = audioAd
                            )
                        )
                    } else if (!isAudioOnlyMime(mimeType)) {
                        options.add(Result(videoUrl, youtubeFileName(safeName, quality, ext), title, quality, mimeType, cookies = scopedResultCookies("www.youtube.com", videoUrl, ytCookies, ytHostOnly, ytDomains)))
                    }
                }
            }
            // If the page-derived URLs are all n-transformed (403 on the CDN),
            // fall back to Piped instances which return pre-resolved download URLs.
            // Probe 403 berjalan malas dari kandidat teratas (issue
            // #1431, menyempurnakan #805): kandidat terbukti 403 sebelum
            // kandidat sehat pertama disaring keluar; fallback hanya
            // berjalan bila tak ada opsi sehat tersisa. Anggaran probe menyadari
            // SISA tahap (issue #824): cap tahap 30 dtk dikurangi waktu
            // yang sudah terbakar fetch halaman dan cadangan rantai
            // fallback — anggaran tetap 15 dtk bisa membuat total
            // melewati cap dan runStageCapped membuang seluruh hasil
            // tahap termasuk opsi sehat. Sisa terlalu kecil = jangan
            // probe sama sekali; opsi apa adanya lebih baik daripada
            // tahap yang dibuang.
            val elapsedMs = (System.nanoTime() - stageStartNanos) / 1_000_000
            val probeBudgetMs = minOf(
                FORBIDDEN_PROBE_BUDGET_MS,
                STAGE_CAP_MS - elapsedMs - FALLBACK_RESERVE_MS
            )
            val alive = if (probeBudgetMs < MIN_PROBE_BUDGET_MS) options
                else filterForbidden(options, probeBudgetMs)
            if (alive.isEmpty()) {
                val raced = extractYouTubeViaFallbackRace(videoId)
                if (raced.isNotEmpty()) {
                    return raced
                }
                // Semua fallback kosong: kembalikan opsi halaman apa
                // adanya sebagai upaya terakhir (perilaku lama) —
                // dengan penomoran tabrakan nama (issue #1524).
                return withNumberedFileNames(options)
            }
            // Daftar final dinomori tabrakan namanya (issue #1524):
            // varian codec sesama label (AVC vs AV1 1080p, adaptif vs
            // progresif 720p) menghasilkan nama identik dari
            // youtubeFileName yang murni (judul, label, ekstensi).
            return withNumberedFileNames(alive)
        } catch (_: Exception) { // audit-ignore: file_scoped_catch_all, kotlin_empty_catch (gagal parse halaman YouTube: lanjut ke balapan fallback strategi 3 di extractAllYouTube, #1634)
            // Gagal mem-parse halaman/response YouTube — extractAllYouTube
            // melanjutkan ke balapan fallback (strategi 3, #1634).
        }
        return emptyList()
    }

    /** Tag kualitas untuk nama berkas opsi YouTube (issue #1511):
     *  hanya [A-Za-z0-9] dari label kualitas mentah yang dipertahankan
     *  ("720p", "1080p60", "hd720"); label kosong atau bawaan tak
     *  dikenal ("Unknown" saat qualityLabel absen) menghasilkan string
     *  kosong = tanpa akhiran. Murni agar teruji langsung. */
    internal fun qualityFileTag(qualityLabel: String): String {
        val tag = qualityLabel.filter {
            it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9'
        }
        // Tag diplafon 32 (issue #2641): label raksasa tak
        // menjadi nama berkas raksasa.
        val capped = FileNames.take(tag, 32)
        return if (capped.isEmpty() || capped.equals("Unknown", ignoreCase = true)) "" else capped
    }

    /** Nama berkas opsi YouTube (issue #1511): "<judul>[_<tag>].<ext>"
     *  — tag kualitas dari [qualityFileTag]; tanpa tag, bentuknya
     *  persis nama lama. Sebelumnya semua kualitas dalam satu daftar
     *  berbagi nama yang sama sehingga berkas 360p dan 1080p dari
     *  video yang sama tak terbedakan dari namanya (kelas cacat yang
     *  diperbaiki Pornhub lewat #1461/#1491). */
    internal fun youtubeFileName(safeName: String, qualityLabel: String, ext: String): String {
        val tag = qualityFileTag(qualityLabel)
        return if (tag.isEmpty()) "$safeName.$ext" else "${safeName}_$tag.$ext"
    }

    /** Penomoran tabrakan nama berkas di dalam SATU daftar opsi
     *  (murni, pola #1491; dipakai Facebook #1523 dan YouTube #1524):
     *  nama pertama dipertahankan apa adanya; kemunculan ke-2 dst dari
     *  nama yang sama persis diberi akhiran "-2"/"-3" SEBELUM ekstensi
     *  ("Judul_1080p.mp4" -> "Judul_1080p-2.mp4"). Nama tanpa ekstensi
     *  (tak ada titik, atau titik hanya di awal) diberi akhiran di
     *  ujung. Urutan dan panjang daftar dipertahankan. */
    internal fun numberFileNameCollisions(names: List<String>): List<String> {
        val used = mutableMapOf<String, Int>()
        // Nama hasil penomoran tak boleh bertabrakan dengan
        // nama literal lain di daftar asal (issue #2712):
        // [a, a, a-2] menjadi [a, a-3, a-2], bukan dua a-2.
        val reserved = names.toSet()
        val assigned = mutableSetOf<String>()
        fun numbered(name: String, k: Int): String {
            val dot = name.lastIndexOf('.')
            return if (dot > 0) {
                name.substring(0, dot) + "-" + k + name.substring(dot)
            } else {
                "$name-$k"
            }
        }
        return names.map { name ->
            val n = (used[name] ?: 0) + 1
            used[name] = n
            val candidate = if (n == 1) {
                name
            } else {
                var k = n
                var cand = numbered(name, k)
                while (cand in reserved || cand in assigned) {
                    k++
                    cand = numbered(name, k)
                }
                cand
            }
            assigned.add(candidate)
            candidate
        }
    }

    /** Terapkan [numberFileNameCollisions] ke daftar hasil (issue
     *  #1524): hasil bernama null dibiarkan apa adanya (bukan kandidat
     *  penomoran); hasil lain yang namanya berubah diganti salinannya
     *  yang bernama hasil penomoran. Urutan dan field lain utuh. */
    internal fun withNumberedFileNames(options: List<Result>): List<Result> {
        val numbered = numberFileNameCollisions(
            options.map { it.fileName ?: "" }
        )
        return options.mapIndexed { i, r ->
            val name = r.fileName
            if (name != null && numbered[i] != name) {
                r.copy(fileName = numbered[i])
            } else {
                r
            }
        }
    }

    /** Hasil mentah player VISIONOS: data streaming terparse + judul
     *  + cookie halaman sumber (untuk ditempel ke Result pemanggil). */
    private data class VisionosPlayer(
        val streamingData: JSONObject?,
        val title: String,
        val cookies: String,
        // Nama cookie host-only di dalam [cookies] (issue #2239).
        val hostOnlyNames: Set<String> = emptySet(),
        val cookieDomains: Map<String, String> = emptyMap()
    )

    /** Hasil fetch VISIONOS lengkap: player terparse (null bila strategi
     *  ini gagal di tahap mana pun) + halaman sumber visitorData, yang
     *  tetap berguna sebagai prefetchedPage strategi halaman walau
     *  player-nya gagal (issue #1429). */
    private data class VisionosFetch(
        val player: VisionosPlayer?,
        val page: HttpResult?
    )

    /** Ambil visitorData dari [pageUrl] lalu POST ke player API
     *  VISIONOS (#281). */
    private fun fetchVisionosPlayer(
        pageUrl: String,
        videoId: String,
        user: Map<String, String>
    ): VisionosFetch {
        // Butuh visitorData + cookies dari halaman agar API tidak LOGIN_REQUIRED.
        val page = httpGetWithCookies(
            pageUrl,
            mapOf(
                "User-Agent" to YT_UA,
                "Accept-Language" to YT_LANG
            ) + user,
            timeoutMs = PAGE_TIMEOUT_MS
        ) ?: return VisionosFetch(null, null)
        val visitor = extractVisitorData(page.body)
            ?: return VisionosFetch(null, page)

        val body = buildString {
            append("{\"context\":{\"client\":{")
            append("\"clientName\":\"VISIONOS\",")
            append("\"clientVersion\":\"1.02\",")
            append("\"deviceMake\":\"Apple\",")
            append("\"deviceModel\":\"RealityDevice17,1\",")
            append("\"userAgent\":\"$VISIONOS_UA\",")
            append("\"osName\":\"visionOS\",")
            append("\"osVersion\":\"26.5.23O471\",")
            append("\"hl\":\"en\",")
            // JSONObject.quote sebagai lapis kedua sesudah validasi
            // charset (issue #2605): interpolasi mentah dilarang.
            append("\"visitorData\":")
            append(JSONObject.quote(visitor))
            append("}},\"videoId\":\"$videoId\"}")
        }
        val json = httpPostJson(
            "https://www.youtube.com/youtubei/v1/player",
            body,
            (mapOf(
                "User-Agent" to YT_UA,
                "Origin" to "https://www.youtube.com",
                "Referer" to "https://www.youtube.com/",
                "X-Goog-Visitor-Id" to visitor,
                "X-YouTube-Client-Name" to "101",
                "X-YouTube-Client-Version" to "1.02"
            ) + user),
            timeoutMs = PAGE_TIMEOUT_MS
        ) ?: return VisionosFetch(null, page)
        val player = runCatching {
            val obj = parseJsonObjectOrNull(json) ?: return@runCatching null
            if (obj.optJSONObject("playabilityStatus")?.optString("status") != "OK") {
                return@runCatching null
            }
            val title = capExtractTitle(
                obj.optJSONObject("videoDetails")?.optString("title")
                    ?: "YouTube_$videoId"
            )
            VisionosPlayer(obj.optJSONObject("streamingData"), title, page.cookies, page.hostOnlyNames, page.cookieDomains)
        }.getOrNull()
        return VisionosFetch(player, page)
    }

    /** Strategi VISIONOS: player API mengembalikan URL adaptif tanpa
     *  n-signature, sehingga bisa langsung di-download (tidak HTTP 403).
     *  Mengembalikan hasil + halaman sumber visitorData (untuk dipakai
     *  ulang strategi halaman sebagai prefetchedPage, issue #1429). */
    private fun extractYouTubeViaVisionos(
        videoId: String,
        user: Map<String, String> = emptyMap()
    ): Pair<Result?, HttpResult?> {
        val fetch = fetchVisionosPlayer(
            "https://www.youtube.com/shorts/$videoId", videoId, user
        )
        val player = fetch.player ?: return null to fetch.page
        val result = runCatching {
            val title = player.title
            val streamingData = player.streamingData
            val safeName = sanitizeFileName(title)
            // adaptiveFormats langsung — TV client
            // biasanya mengembalikan URL langsung tanpa n-signature.
            val adaptive = streamingData?.optJSONArray("adaptiveFormats")
            if (adaptive != null && adaptive.length() > 0) {
                val (videoAd, audioAd) = bestAdaptivePair(streamingData)
                val best = adaptiveFormatByUrl(adaptive, videoAd)
                if (best != null) {
                    // optString: kunci url kadang absen di respons TV client;
                    // jangan lempar agar fallback adaptif lain tetap jalan.
                    val url = best.optString("url", "")
                    if (url.isEmpty()) return@runCatching null
                    // Pasangan audio WAJIB ada (issue #1412, rasional
                    // #537): format adaptive selalu video-only, jadi
                    // audioAd kosong (audio hanya WebM/opus yang tak bisa
                    // di-mux) akan menghasilkan unduhan bisu yang tampak
                    // utuh — lewati strategi ini, samakan dengan
                    // penolakan jalur halaman.
                    if (audioAd.isEmpty()) return@runCatching null
                    val mime = best.optString("mimeType", MIME_MP4)
                    val quality = best.optString("qualityLabel", "Unknown")
                    val ext = if (mime.contains("webm")) "webm" else "mp4"
                    return@runCatching Result(
                        url, "YouTube_${youtubeFileName(safeName, quality, ext)}", title, quality, mime,
                        cookies = scopedResultCookies("www.youtube.com", url, player.cookies, player.hostOnlyNames, player.cookieDomains), videoUrl = url, audioUrl = audioAd
                    )
                }
            }
            null
        }.getOrNull()
        return result to fetch.page
    }

/** Cari objek format adaptive berdasarkan URL (untuk mengambil mime/quality
 *  dari hasil `bestAdaptivePair`). */
    private fun adaptiveFormatByUrl(adaptive: JSONArray?, url: String): JSONObject? {
        if (adaptive == null || url.isEmpty()) return null
        // Plafon pindai entri (issue #2603), sejajar bestAdaptivePair.
        for (i in 0 until minOf(adaptive.length(), MAX_EXTRACT_CANDIDATES)) {
            val fmt = adaptive.optJSONObject(i) ?: continue
            if (fmt.optString("url", "") == url) return fmt
        }
        return null
    }

/** Pilih pasangan video+audio adaptive terbaik dari streamingData VISIONOS
 *  (URL langsung, tanpa n-transform). Prioritas video: MP4/AVC (bisa diremux
 *  ke MP4 mulus), lalu MP4 lain, lalu WebM. Prioritas audio: MP4/M4A AAC
 *  (itag 140, lalu 139), lalu audio MP4 lain. Audio WebM (opus) dikembalikan
 *  kosong karena muxer MP4 tidak menerima opus. */
    internal fun bestAdaptivePair(streamingData: JSONObject?): Pair<String, String> {
        val adaptive = streamingData?.optJSONArray("adaptiveFormats") ?: return "" to ""
        var videoUrl = ""
        var audioUrl = ""
        var videoRank = Int.MAX_VALUE
        var videoHeight = -1
        var videoBitrate = -1
        var audioRank = Int.MAX_VALUE
        var audioBitrate = -1
        // Plafon pindai entri (issue #2603): adaptiveFormats sah
        // puluhan entri; array raksasa respons API tak dipindai utuh.
        for (i in 0 until minOf(adaptive.length(), MAX_EXTRACT_CANDIDATES)) {
            val fmt = adaptive.optJSONObject(i) ?: continue
            val mime = fmt.optString("mimeType", "")
            val url = fmt.optString("url", "")
            if (!isExtractRedirectAllowed(url)) continue
            when {
                mime.contains("video/") -> {
                    val rank = when {
                        mime.contains("mp4") && mime.contains("avc1") -> 0
                        mime.contains("mp4") -> 1
                        else -> 2
                    }
                    // Seri peringkat codec dimenangkan kualitas tertinggi
                    // (issue #388): sebelumnya format PERTAMA per peringkat
                    // yang menang, dan adaptiveFormats terurut itag menaik
                    // sehingga cadangan VISIONOS berisi 144p walau 720p/1080p
                    // AVC tersedia. Kelas codec tetap utama (kompatibilitas
                    // remux), height lalu bitrate menjadi penentu dalam kelas.
                    val height = fmt.optInt("height", 0)
                    val bitrate = fmt.optInt("bitrate", 0)
                    if (rank < videoRank ||
                        (rank == videoRank && (height > videoHeight ||
                            (height == videoHeight && bitrate > videoBitrate)))
                    ) {
                        videoRank = rank
                        videoHeight = height
                        videoBitrate = bitrate
                        videoUrl = url
                    }
                }
                mime.contains("audio/mp4") -> {
                    val itag = fmt.optInt("itag", 0)
                    val rank = when (itag) {
                        140 -> 0
                        139 -> 1
                        else -> 2
                    }
                    // Seri peringkat itag dimenangkan bitrate tertinggi
                    // (issue #421, menyelaraskan sisi audio dengan #388):
                    // semua audio di luar 139/140 berbagi peringkat 2,
                    // sehingga tanpa tie-break ini pemenang ditentukan
                    // urutan array, bukan kualitas.
                    val bitrate = fmt.optInt("bitrate", 0)
                    if (rank < audioRank || (rank == audioRank && bitrate > audioBitrate)) {
                        audioRank = rank
                        audioBitrate = bitrate
                        audioUrl = url
                    }
                }
            }
        }
        return videoUrl to audioUrl
    }

    /** Saring opsi yang URL langsungnya menjawab 403 (issue #805).
     *  Probe HEAD kini MALAS (issue #1431): kandidat dinilai dari
     *  teratas dan probe BERHENTI pada kandidat pertama yang tidak
     *  403 — sebelumnya semua opsi (30-45 request) di-probe paralel
     *  padahal hanya satu opsi yang akhirnya diunduh. Kandidat yang
     *  terbukti 403 sebelum kandidat sehat itu dibuang; kandidat
     *  sesudahnya dipertahankan TANPA probe (status tak diketahui,
     *  perlakuan yang sama seperti probe gagal/timeout selama ini:
     *  hanya 403 yang terbukti yang dibuang, sejalan isUrlForbidden
     *  yang getOrDefault false). [budgetMs] dihitung pemanggil dari
     *  SISA waktu tahapnya (issue #824), bukan konstanta buta: tahap
     *  halaman dicap 30 dtk oleh runStageCapped dan fetch halaman
     *  sendiri bisa memakan belasan detik; anggaran habis di tengah
     *  probe = sisa kandidat dipertahankan apa adanya. */
    private fun filterForbidden(options: List<Result>, budgetMs: Long): List<Result> =
        filterForbiddenProbe(options, budgetMs, { System.nanoTime() }) { url, cookies, remainingMs ->
            isUrlForbidden(url, cookies, remainingMs)
        }

    /** Inti [filterForbidden] dengan probe + jam yang disuntik agar
     *  bisa di-unit-test tanpa jaringan. Sesudah video kandidat lolos,
     *  audioUrl pasangan adaptifnya ikut di-probe (issue #1467): audio
     *  yang terbukti 403 membuang pasangan sama seperti video 403 —
     *  sebelumnya pasangan bisa terkunci dengan video sehat dan audio
     *  mati, kegagalannya baru ketahuan saat unduhan audio berjalan.
     *  Probe tetap malas: hanya kandidat yang akan dikunci yang
     *  audionya diperiksa, dan hanya selama anggaran belum habis
     *  (anggaran habis = kandidat dipertahankan apa adanya). */
    internal fun filterForbiddenProbe(
        options: List<Result>,
        budgetMs: Long,
        nanoTime: () -> Long,
        isForbidden: (String, String, Long) -> Boolean
    ): List<Result> {
        if (options.isEmpty()) return options
        val deadline = nanoTime() + budgetMs * 1_000_000L
        val kept = ArrayList<Result>(options.size)
        var confirmedAlive = false
        for (opt in options) {
            if (confirmedAlive) {
                kept.add(opt)
                continue
            }
            if (nanoTime() >= deadline) {
                kept.add(opt)
                continue
            }
            // Sisa anggaran diteruskan ke probe (issue #2774):
            // satu HEAD tak boleh berjalan 12 dtk melewati sisa
            // 2 dtk lalu membuat seluruh tahap dibuang cap.
            val remainingMs = (deadline - nanoTime()) / 1_000_000L
            if (remainingMs <= 0L) {
                kept.add(opt)
                continue
            }
            if (isForbidden(opt.directUrl, opt.cookies, remainingMs)) {
                // Terbukti 403: buang, lanjut probe kandidat berikutnya.
                continue
            }
            val audioRemainingMs = (deadline - nanoTime()) / 1_000_000L
            if (opt.audioUrl.isNotBlank() && audioRemainingMs > 0L &&
                isForbidden(opt.audioUrl, opt.cookies, audioRemainingMs)
            ) {
                // Audio pasangan terbukti 403: buang pasangan, lanjut
                // probe kandidat berikutnya (issue #1467).
                continue
            }
            kept.add(opt)
            confirmedAlive = true
        }
        return kept
    }

    /** Cookie halaman untuk probe 403 (issue #2370): hanya ke URL
     *  https — URL hasil berskema http tak boleh menerima cookie sesi
     *  plaintext. Murni agar bisa di-unit-test. */
    internal fun probeCookiesForUrl(url: String, cookies: String): String =
        // Port non-standar juga ditolak (issue #2636).
        if (isStandardHttpsUrl(url)) cookies else ""

    /** Timeout connect/read satu probe dari sisa anggaran
     *  (issue #2774, murni): masing-masing separuh sisa,
     *  diplafon 6 dtk seperti sebelumnya, sehingga jumlahnya
     *  tak melewati sisa. Sisa di bawah 2 ms mengembalikan
     *  sentinel 0 to 0 = jangan probe sama sekali (issue
     *  #2834): dulu sisa 1 ms menjadi 1+1 ms melewati sisa,
     *  dan 0 pada HttpURLConnection berarti tak terbatas
     *  sehingga tak boleh dipasang sebagai timeout. Ekspektasi
     *  dibuktikan port Python 1:1. */
    internal fun probeTimeoutsMs(remainingMs: Long): Pair<Int, Int> {
        if (remainingMs < 2L) return 0 to 0
        val each = (remainingMs / 2).coerceIn(1L, 6000L).toInt()
        return each to each
    }

    // Pool probe 403 (issue #2834): probe berjalan di benang
    // sendiri agar deadline TOTAL sisa anggaran bisa ditegakkan
    // pemanggil — readTimeout HttpURLConnection hanya batas
    // inaktivitas per-read (server drip-header meneteskan byte
    // di bawahnya tanpa batas), dan resolusi DNS di openTlsConn
    // terjadi sebelum timeout apa pun dipasang. Plafon 4 benang
    // daemon: probe yang macet di DNS tak menumpuk tanpa batas,
    // submit berlebih ditolak dan kandidat dipertahankan.
    private val probeExecutor: ExecutorService by lazy {
        ThreadPoolExecutor(
            0,
            4,
            60L,
            TimeUnit.SECONDS,
            SynchronousQueue(),
            ThreadFactory { r ->
                Thread(r, "probe-403").apply { isDaemon = true }
            }
        )
    }

    private fun isUrlForbidden(url: String, cookies: String, remainingMs: Long): Boolean {
        if (remainingMs < 2L) return false
        val connRef = AtomicReference<HttpURLConnection?>()
        val expired = AtomicBoolean(false)
        val future = try {
            probeExecutor.submit(Callable {
                runCatching {
                    val startNanos = System.nanoTime()
                    val conn = openTlsConn(url)
                    connRef.set(conn)
                    try {
                        // Resolve DNS di openTlsConn ikut menagih sisa
                        // anggaran (issue #2774); deadline totalnya
                        // ditegakkan Future.get pemanggil (#2834).
                        val leftMs = remainingMs -
                            (System.nanoTime() - startNanos) / 1_000_000L
                        val (connectMs, readMs) = probeTimeoutsMs(leftMs)
                        if (connectMs <= 0 || expired.get()) {
                            return@runCatching false
                        }
                        conn.requestMethod = "HEAD"
                        conn.connectTimeout = connectMs
                        conn.readTimeout = readMs
                        // Jangan ikuti redirect otomatis: Cookie hanya untuk host asal,
                        // redirect manual di sini tidak diteruskan agar tak bocor lintas origin.
                        conn.instanceFollowRedirects = false
                        conn.setRequestProperty("User-Agent",
                            YT_UA)
                        conn.setRequestProperty("Referer", "https://www.youtube.com/")
                        val probeCookies = probeCookiesForUrl(url, cookies)
                        if (probeCookies.isNotEmpty()) {
                            conn.setRequestProperty("Cookie", probeCookies)
                        }
                        if (expired.get()) return@runCatching false
                        conn.responseCode == 403
                    } finally { conn.disconnect() }
                }.getOrDefault(false)
            })
        } catch (_: Exception) {
            // Pool penuh = probe dilewati, kandidat dipertahankan.
            return false
        }
        return try {
            future.get(remainingMs, TimeUnit.MILLISECONDS)
        } catch (_: TimeoutException) {
            // Deadline total tercapai (drip-header/DNS lambat):
            // putuskan koneksi agar benang probe bebas, kandidat
            // dipertahankan apa adanya seperti probe gagal lain.
            expired.set(true)
            connRef.get()?.disconnect()
            future.cancel(true)
            false
        } catch (_: Exception) {
            expired.set(true)
            connRef.get()?.disconnect()
            future.cancel(true)
            false
        }
    }

    /** Kendali berhenti balapan fallback (issue #1448): Future.cancel(true)
     *  saja tidak menghentikan tugas yang kalah — tidak ada pemeriksaan
     *  interupsi di jalur ini dan I/O HttpURLConnection yang memblokir
     *  tidak menanggapi interupsi thread, jadi tugas kalah terus
     *  mengiterasi instansnya dan menduduki stageExecutor jauh melampaui
     *  anggaran balapan. Kontrol ini adalah registry bersama per balapan:
     *  tiap koneksi yang dibuka tugas balapan didaftarkan; [stop]
     *  membalik bendera (diperiksa tiap iterasi instans + tiap hop) DAN
     *  men-disconnect semua koneksi terdaftar — disconnect-lah yang
     *  menembus read/connect yang sedang memblokir. */
    internal class FallbackRaceControl(
        // Seam uji (issue #1482): disconnect pada koneksi yang belum
        // terhubung tak teramati di JVM, jadi uji menyuntik pencatat
        // untuk mengunci perilaku inti #1448 (stop MEMUTUS koneksi),
        // bukan hanya bendera stopped. Produksi memakai disconnect()
        // sungguhan persis seperti sebelumnya.
        private val disconnectAction: (HttpURLConnection) -> Unit = { it.disconnect() }
    ) {
        @Volatile
        var stopped: Boolean = false
            private set

        private val connections: MutableSet<HttpURLConnection> =
            Collections.newSetFromMap(ConcurrentHashMap<HttpURLConnection, Boolean>())

        fun register(conn: HttpURLConnection) {
            connections.add(conn)
            // Balapan sudah berhenti sebelum koneksi ini sempat
            // terdaftar: putuskan segera agar tak menggantung.
            if (stopped) runCatching { disconnectAction(conn) }
        }

        fun unregister(conn: HttpURLConnection) {
            connections.remove(conn)
        }

        fun stop() {
            stopped = true
            for (conn in connections) runCatching { disconnectAction(conn) }
        }
    }

    /** Balapan fallback lapis ketiga (issue #1430): Piped, Invidious,
     *  dan Cobalt dicoba KONKUREN — satu tugas per layanan di
     *  stageExecutor (pola yang sama dengan probe filterForbidden);
     *  tiap layanan tetap mengiterasi instansnya sendiri secara
     *  sekuensial. Sebelumnya rantai sekuensial 5+6+1 instans bisa
     *  membayar belasan timeout berurutan sebelum menyerah.
     *  Hasil sah PERTAMA yang tiba menang dan tugas lain dibatalkan;
     *  bila beberapa hasil tiba pada sapuan periksa yang sama, urutan
     *  prioritas Piped > Invidious > Cobalt yang menentukan. Balapan
     *  dibatasi FALLBACK_RACE_BUDGET_MS; cap tahap pemanggil tetap
     *  menjadi pagar terluar. */
    private fun extractYouTubeViaFallbackRace(videoId: String): List<Result> {
        // Satu kontrol per balapan (issue #1448): pemenang/anggaran habis
        // menghentikan yang kalah sungguhan lewat stop() — bukan hanya
        // cancel(true) yang tak menembus I/O memblokir.
        val race = FallbackRaceControl()
        val racers: List<() -> List<Result>> = listOf(
            { extractYouTubeViaPiped(videoId, race) },
            { extractYouTubeViaInvidious(videoId, race)?.let { listOf(it) } ?: emptyList() },
            { extractYouTubeViaCobalt(videoId, race)?.let { listOf(it) } ?: emptyList() }
        )
        // Tipe ditulis EKSPLISIT penuh di blok ini (perbaikan
        // kompilasi): submit(Callable<T>) di dalam map + try/catch
        // tanpa tipe harapan dari konteks membuat inferensi generik
        // kompilator runtuh (NewConstraintError atas Future<T>),
        // sehingga isDone/get/cancel ikut tak ter-resolve.
        val futures = ArrayList<Future<List<Result>>?>(racers.size)
        for (racer in racers) {
            val future: Future<List<Result>>? = try {
                stageExecutor.submit(
                    Callable<List<Result>> {
                        runCatching { racer() }.getOrDefault(emptyList<Result>())
                    }
                )
            } catch (_: Exception) {
                null
            }
            futures.add(future)
        }
        fun stopLosers() {
            race.stop()
            for (other in futures) other?.cancel(true)
        }
        val deadline = System.nanoTime() + FALLBACK_RACE_BUDGET_MS * 1_000_000L
        val settled = BooleanArray(futures.size) { futures[it] == null }
        var settledCount = settled.count { it }
        while (System.nanoTime() < deadline) {
            // Sapuan prioritas: periksa dari prioritas tertinggi, jadi
            // hasil yang tiba bersamaan dimenangkan prioritasnya; hasil
            // sah pertama pada sapuan mana pun langsung menang.
            for (i in futures.indices) {
                val f: Future<List<Result>> = futures[i] ?: continue
                if (settled[i] || !f.isDone) continue
                settled[i] = true
                settledCount++
                val result: List<Result> = try {
                    f.get()
                } catch (_: Exception) {
                    emptyList<Result>()
                }
                if (result.isNotEmpty()) {
                    stopLosers()
                    return result
                }
            }
            if (settledCount >= futures.size) return emptyList()
            try {
                Thread.sleep(FALLBACK_RACE_POLL_MS)
            } catch (_: InterruptedException) {
                stopLosers()
                return emptyList()
            }
        }
        stopLosers()
        return emptyList()
    }

    // Urutan = urutan coba; instans terverifikasi hidup didahulukan.
    // Probe 2026-11-08 (issue #1326): projectsegfau.lt menjawab 200,
    // adminforge.de 301 (hidup); kavin.rocks menjawab 526 dan instans
    // utamanya memang sudah ditutup — dibuang dari daftar. leptons.xyz
    // (502 sesaat), founderweb.com, dan api.piped.yt (tak terjangkau
    // dari jaringan probe) dipertahankan: satu probe tak cukup untuk
    // memvonis mati dan cap tahap membatasi biaya instans yang gagal.
    private val PIPED_INSTANCES = listOf(
        "pipedapi.in.projectsegfau.lt/streams/",
        "pipedapi.adminforge.de/streams/",
        "pipedapi.leptons.xyz/streams/",
        "pipedapi.video.founderweb.com/streams/",
        "api.piped.yt/streams/"
    )

    /** URL audio terbaik dari audioStreams Piped untuk dipasangkan
     *  ke stream video-only (issue #537): hanya keluarga MP4/M4A yang
     *  diterima muxer (opus/WebM ditolak, sejajar bestAdaptivePair);
     *  di dalam keluarga itu bitrate tertinggi menang. String kosong
     *  = tidak ada pasangan yang bisa dimux. */
    internal fun bestPipedAudioUrl(audioStreams: JSONArray?): String {
        if (audioStreams == null) return ""
        var best = ""
        var bestBitrate = -1
        // Plafon pindai entri (issue #2603), sejajar bestAdaptivePair.
        for (i in 0 until minOf(audioStreams.length(), MAX_EXTRACT_CANDIDATES)) {
            val a = audioStreams.optJSONObject(i) ?: continue
            val u = a.optString("url", "")
            if (!isExtractRedirectAllowed(u)) continue
            val mime = a.optString("mimeType", "")
            val codec = a.optString("codec", "")
            if (!mime.contains("mp4") && !codec.startsWith("mp4a")) continue
            val br = a.optInt("bitrate", 0)
            if (br > bestBitrate) {
                bestBitrate = br
                best = u
            }
        }
        return best
    }

    /** Format video tanpa komponen audio pada daftar codecs
     *  mimeType-nya = video-only (issue #537). mimeType tanpa daftar
     *  codecs tidak ditebak (false: perlakukan sebagai utuh). */
    /** Mime audio murni: entri adaptiveFormats berjenis ini hanya
     *  berguna sebagai pasangan video adaptif (bestAdaptivePair). */
    internal fun isAudioOnlyMime(mimeType: String): Boolean =
        mimeType.startsWith("audio/")

    internal fun isVideoOnlyMime(mimeType: String): Boolean {
        if (!mimeType.startsWith("video/")) return false
        val codecs = mimeType.substringAfter("codecs=", "").trim().trim('"')
        if (codecs.isEmpty()) return false
        return listOf("mp4a", "opus", "vorbis", "aac", "mp3", "ac-3", "ec-3")
            .none { codecs.contains(it, ignoreCase = true) }
    }

    private fun extractYouTubeViaPiped(
        videoId: String,
        race: FallbackRaceControl? = null
    ): List<Result> {
        for (instance in PIPED_INSTANCES) {
            // Bendera berhenti balapan (issue #1448): tugas yang kalah
            // berhenti di instans berikutnya, bukan mengiterasi semua.
            if (race?.stopped == true) return emptyList()
            val result = runCatching {
                val http = httpGetWithCookies(
                    "https://$instance$videoId",
                    mapOf("User-Agent" to API_UA, "Accept" to "application/json"),
                    timeoutMs = 4000,
                    race = race
                ) ?: return@runCatching null
                val obj = parseJsonObjectOrNull(http.body) ?: return@runCatching null
                val title = capExtractTitle(obj.optString("title", "YouTube_$videoId"))
                val streams = obj.optJSONArray("videoStreams") ?: return@runCatching null
                // Pasangan audio untuk stream video-only (issue #537):
                // videoStreams Piped mencampur stream progresif
                // bersuara dengan stream adaptif video-only (1080p+
                // hampir selalu video-only) — menawarkan yang bisu
                // sebagai unduhan utuh menghasilkan video tanpa suara
                // berstatus COMPLETED.
                val audioPair = bestPipedAudioUrl(obj.optJSONArray("audioStreams"))
                val options = mutableListOf<Result>()
                val safeName = sanitizeFileName(title)
                for (i in 0 until minOf(streams.length(), MAX_EXTRACT_CANDIDATES)) {
                    if (extractCandidateCapReached(options.size)) break
                    val s = streams.optJSONObject(i) ?: continue
                    val u = s.optString("url", "")
                    if (isExtractRedirectAllowed(u)) {
                        val mime = s.optString("mimeType", MIME_MP4)
                        val ext = if (mime.contains("webm")) "webm" else "mp4"
                        val quality = s.optString("quality", "Unknown")
                        // mimeType harus mime stream itu sendiri: ekstensi
                        // sudah diturunkan darinya, jadi berkas .webm yang
                        // tercatat video/mp4 salah label (issue #434).
                        if (s.optBoolean("videoOnly", false)) {
                            // Bisu: hanya ditawarkan sebagai pasangan
                            // adaptif video+audio; tanpa pasangan yang
                            // bisa dimux, lewati sama sekali.
                            if (audioPair.isEmpty()) continue
                            options.add(
                                Result(
                                    u, youtubeFileName(safeName, quality, ext), title, quality, mime,
                                    videoUrl = u, audioUrl = audioPair
                                )
                            )
                        } else {
                            options.add(Result(u, youtubeFileName(safeName, quality, ext), title, quality, mime))
                        }
                    }
                }
                // Penomoran tabrakan nama daftar final (issue #1524):
                // rendisi codec berbeda pada kualitas + ekstensi sama
                // menghasilkan nama identik tanpa ini.
                withNumberedFileNames(options)
            }.getOrNull()
            if (!result.isNullOrEmpty()) {
                return result
            }
        }
        return emptyList()
    }

    // Instance Invidious publik — /latest_version menyelesaikan transformasi
    // n-signature di sisi server lalu me-redirect ke stream googlevideo.
    private val INVIDIOUS_INSTANCES = listOf(
        "invidious.nerdvpn.de",
        "invidious.f5.si",
        "inv.nadeko.net",
        "vid.puffyan.us",
        "yewtu.be",
        "invidious.privacyredirect.com"
    )

    private fun extractYouTubeViaInvidious(
        videoId: String,
        race: FallbackRaceControl? = null
    ): Result? {
        for (instance in INVIDIOUS_INSTANCES) {
            if (race?.stopped == true) return null
            val resolved = resolveInvidiousLatest(instance, videoId, "18", race)
            if (resolved != null) {
                return Result(resolved, null, "YouTube_$videoId", "360p", MIME_MP4)
            }
        }
        return null
    }

    // ── Cobalt.tools ────────────────────────────────────────────────────────
    // Cobalt adalah service open-source yang resolve n-signature YouTube di
    // sisi server sehingga URL yang dikembalikan bisa langsung di-download.
    private val COBALT_INSTANCES = listOf(
        "https://api.cobalt.tools"
    )

    private fun extractYouTubeViaCobalt(
        videoId: String,
        race: FallbackRaceControl? = null
    ): Result? {
        val watchUrl = "https://www.youtube.com/watch?v=$videoId"
        val body = """{"url":"$watchUrl","filenameStyle":"pretty","downloadMode":"auto"}"""
        for (instance in COBALT_INSTANCES) {
            if (race?.stopped == true) return null
            val resp = httpPostJson(
                "$instance/",
                body,
                mapOf("User-Agent" to API_UA, "Accept" to "application/json"),
                timeoutMs = 15000,
                race = race
            )
            if (resp == null) {
                continue
            }
            // Pola seperti Piped di atas: null = lanjut ke instance berikut.
            // (Sebelumnya `return ...?.let { return it }` membuat parse tanpa URL
            // langsung me-return null dari fungsi sehingga loop tak pernah lanjut.)
            val result = runCatching {
                val obj = parseJsonObjectOrNull(resp) ?: return@runCatching null
                val status = obj.optString("status", "")
                val url = obj.optString("url", "")
                if (status.isNotEmpty() && isExtractRedirectAllowed(url)) {
                    // Nama dari server pihak ketiga disanitasi di sumber
                    // seperti jalur lain (issue #1565), bukan diteruskan
                    // mentah — default tetap bila field absen.
                    val fileName = sanitizeFileName(obj.optString("filename", "YouTube_$videoId.mp4"))
                    Result(url, fileName, "YouTube_$videoId", "Auto", MIME_MP4)
                } else {
                    null
                }
            }.getOrNull()
            if (result != null) return result
        }
        return null
    }

    /** Ikuti redirect /latest_version dan kembalikan URL stream final non-HTML.
     *  Pengecualian jaringan (SocketTimeoutException, IOException) TIDAK
     *  boleh menghentikan rantai fallback YouTube — instance ini dianggap
     *  gagal dan pemanggil lanjut ke instance lain (issue #546: dulu
     *  pengecualian tertelan loop sehingga URL yang sama dicoba sampai
     *  6x sebelum failover). Hanya redirect yang melanjutkan loop. */
    private fun resolveInvidiousLatest(
        instance: String,
        videoId: String,
        itag: String,
        race: FallbackRaceControl? = null
    ): String? {
        val start = "https://$instance/latest_version?id=$videoId&itag=$itag"
        var current = start
        for (i in 0 until 6) {
            if (race?.stopped == true) return null
            try {
                val conn = openTlsConn(current)
                race?.register(conn)
                try {
                    conn.instanceFollowRedirects = false
                    conn.connectTimeout = 4000
                    conn.readTimeout = 4000
                    conn.setRequestProperty("User-Agent",
                        YT_UA)
                    conn.setRequestProperty("Accept", "$MIME_MP4,*/*")
                    val code = conn.responseCode
                    // Hanya redirect sungguhan (304/305/306 bukan redirect bertarget):
                    // samakan daftar dengan httpGetWithCookies/httpPostJson.
                    if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                        val loc = conn.getHeaderField("Location")
                        if (loc.isNullOrBlank()) return null
                        val next = try {
                            java.net.URI(current).resolve(loc).toString()
                        } catch (_: Exception) { return null }
                        // Instance pihak ketiga tak boleh mengarahkan ke host
                        // terlarang (loopback/metadata) seperti helper HTTP lain.
                        if (!isExtractRedirectAllowed(next)) return null
                        current = next
                        continue
                    }
                    val type = conn.contentType ?: ""
                    if (code in 200..299 && type.contains("video", ignoreCase = true)) {
                        return current
                    }
                    return null
                } finally {
                    race?.unregister(conn)
                    runCatching { conn.disconnect() }
                }
            } catch (_: Exception) {
                // Pengecualian jaringan: instance ini gagal — jangan
                // ulang URL yang sama; serahkan failover ke pemanggil.
                return null
            }
        }
        return null
    }

    /** Pecah URL menjadi (host, path, query) sesudah kanonisasi
     *  (issue #2475): ID hanya boleh diambil dari komponen yang
     *  memang membawanya, bukan find bebas di seluruh string —
     *  "?next=/shorts/<id-lain>" tak boleh mengalahkan ID path/query
     *  kanonis. Fragmen dibuang. Murni. */
    private fun urlHostPathQuery(url: String): Triple<String, String, String> {
        val canonical = canonicalSocialUrl(url).substringBefore('#')
        val schemeEnd = canonical.indexOf("://")
        val rest = if (schemeEnd >= 0) canonical.substring(schemeEnd + 3)
            else canonical
        val slash = rest.indexOf('/')
        val authority = if (slash >= 0) rest.substring(0, slash) else rest
        val host = authority.substringAfterLast('@')
            .substringBefore(':').lowercase(Locale.ROOT)
        val pathQuery = if (slash >= 0) rest.substring(slash) else ""
        return Triple(
            host,
            pathQuery.substringBefore('?'),
            pathQuery.substringAfter('?', "")
        )
    }

    /** Nilai parameter query bernama persis [name] (issue #2475):
     *  parameter lain yang nilainya memuat "v="/"id=" tak ikut cocok. */
    private fun queryParamValue(query: String, name: String): String? {
        for (pair in query.split('&')) {
            val eq = pair.indexOf('=')
            if (eq > 0 && pair.substring(0, eq) == name) {
                return pair.substring(eq + 1)
            }
        }
        return null
    }

    // Internal agar bentuk-bentuk ID teruji langsung (pola parser murni).
    internal fun extractYouTubeId(url: String): String? {
        val (host, path, query) = urlHostPathQuery(url)
        // Bentuk path kanonis menang atas query: shorts/live/embed/v
        // dan youtu.be/<id> adalah ID video itu sendiri.
        YT_ID_SHORTS_RE.find(path)
            ?.groupValues?.get(1)?.let { return it }
        YT_ID_PATH_RE.find(path)
            ?.groupValues?.get(1)?.let { return it }
        if (host == "youtu.be") {
            YT_ID_YOUTU_RE.find(path)
                ?.groupValues?.get(1)?.let { return it }
        }
        val v = queryParamValue(query, "v") ?: return null
        return YT_ID_VALUE_RE.find(v)?.groupValues?.get(1)
    }

    private fun sanitizeFileName(name: String): String {
        // FileNames.safe menangani slash/trim/nama kosong; aturan ketat sosmed lanjut di sini.
        val cleaned = FileNames.safe(name).replace(SANITIZE_BAD_CHARS_RE, "_")
            .replace(SANITIZE_WS_RE, "_")
        // Potongan 80 lewat safeCut (issue #1206): take(80) polos bisa
        // membelah pasangan surrogate tepat di batas, menyisakan
        // surrogate yatim di nama berkas (FileNames.safe sendiri sudah
        // sadar-pasangan sejak #941; potongan terakhir ini yang polos).
        return cleaned.take(FileNames.safeCut(cleaned, minOf(80, cleaned.length)))
    }

    // ── XVideos & XNXX ────────────────────────────────────────────────────
    // Kedua situs satu grup (player `html5player.*` sama) sehingga fetch dan
    // parser halaman watch dipakai bersama; beda hanya prefix nama file, judul
    // default, dan header Referer. Domain mirror xnxxvideos.me didukung
    // best-effort (struktur tak resmi, bisa berubah sewaktu-waktu).

    private val XV_HEADERS = mapOf(
        "User-Agent" to DEFAULT_UA,
        "Accept" to "text/html,application/xhtml+xml",
        "Referer" to "https://www.xvideos.com/"
    )

    private val XN_HEADERS = mapOf(
        "User-Agent" to DEFAULT_UA,
        "Accept" to "text/html,application/xhtml+xml",
        "Referer" to "https://www.xnxx.com/"
    )

    private fun extractBestPlayerOption(options: List<Result>): Result? {
        return options.firstOrNull { it.quality == "HD" }
            ?: options.firstOrNull()
    }

    private fun fetchWatchHtml(url: String, headers: Map<String, String>): String? {
        val html = httpGet(url, headers, timeoutMs = PAGE_TIMEOUT_MS) ?: return null
        if (html.length < 1000) return null
        return html
    }

    private fun extractXVideos(url: String, user: Map<String, String> = emptyMap()): Result? =
        extractBestPlayerOption(extractAllXVideos(url, user))

    private fun extractAllXVideos(url: String, user: Map<String, String> = emptyMap()): List<Result> {
        val html = fetchWatchHtml(url, XV_HEADERS + user) ?: return emptyList()
        return parseXVideosPage(html)
    }

    private fun extractXnxx(url: String, user: Map<String, String> = emptyMap()): Result? =
        extractBestPlayerOption(extractAllXnxx(url, user))

    private fun extractAllXnxx(url: String, user: Map<String, String> = emptyMap()): List<Result> {
        val html = fetchWatchHtml(url, XN_HEADERS + user) ?: return emptyList()
        return parseXnxxPage(html)
    }

    /** Parser murni halaman watch XVideos (tanpa I/O) agar bisa di-unit-test. */
    internal fun parseXVideosPage(html: String): List<Result> =
        parseHtml5PlayerPage(html, "XVideos", "XVideos_video", " - XVIDEOS")

    /** URL manifes HLS (issue #2839, murni): dinilai tanpa
     *  membedakan kapital di SEMUA jalur parser — filter
     *  case-sensitive di og-video/Pornhub/HentaiHaven dulu
     *  meloloskan video.M3U8 berlabel MP4 progresif. */
    internal fun isManifestUrl(url: String): Boolean =
        url.contains(".m3u8", ignoreCase = true)

    /** Parser murni halaman watch XNXX (tanpa I/O) agar bisa di-unit-test. */
    internal fun parseXnxxPage(html: String): List<Result> =
        parseHtml5PlayerPage(html, "XNXX", "XNXX_video", " - XNXX")

    /** Parser bersama player html5player (XVideos & XNXX). */
    private fun parseHtml5PlayerPage(html: String, namePrefix: String, defaultTitle: String, titleSuffix: String): List<Result> {
        var title = extractSetVideoTitle(html)
            ?: HP_OG_TITLE_RE.find(html)?.groupValues?.get(1)
            ?: extractTitleTag(html)?.substringBefore(titleSuffix)
            ?: defaultTitle
        title = FileNames.take(unescapePlayer(title.trim()), 120)
        if (title.isBlank()) title = defaultTitle
        val safeName = sanitizeFileName(title)
        val options = mutableListOf<Result>()
        // Manifes m3u8 dibuang di semua jalur (issue #2781):
        // jalur high/low dulu menawarkannya berlabel MP4
        // progresif sehingga unduhan menyimpan teks playlist.
        val high = HP_URL_HIGH_RE.find(html)?.groupValues?.get(1)?.let(::unescapePlayer)
        if (!high.isNullOrEmpty() && isExtractRedirectAllowed(high) &&
            !isManifestUrl(high)
        ) {
            options.add(Result(high, "${namePrefix}_${safeName}_HD.mp4", title, "HD", MIME_MP4))
        }
        val low = HP_URL_LOW_RE.find(html)?.groupValues?.get(1)?.let(::unescapePlayer)
        if (!low.isNullOrEmpty() && isExtractRedirectAllowed(low) && low != high &&
            !isManifestUrl(low)
        ) {
            options.add(Result(low, "${namePrefix}_${safeName}_SD.mp4", title, "SD", MIME_MP4))
        }
        if (options.isEmpty()) {
            val ogVideo = HP_OG_VIDEO_RE.find(html)?.groupValues?.get(1)?.let(::unescapePlayer)
            if (!ogVideo.isNullOrEmpty() && isExtractRedirectAllowed(ogVideo)) {
                if (!isManifestUrl(ogVideo)) {
                    options.add(Result(ogVideo, "${namePrefix}_${safeName}.mp4", title, "Video", MIME_MP4))
                }
            }
        }
        return options
    }

    /** Unescape URL/judul dari JS/HTML (`\\/`, `\\u0026`, `&amp;`) — dipakai
     *  bersama ekstraktor Instagram & Pornhub/XNXX agar satu definisi. */
    private fun unescapePlayer(raw: String): String {
        return decodeUnicodeEscapes(raw.replace("\\/", "/"))
            .replace("&amp;", "&")
    }

    /** Unescape token JSON ber-escape (`\\u002F`, `\\u0026`, `\\"`, `\\/`)
     *  untuk `contextJSON`/`token` Instagram — satu definisi untuk 3 format.
     *  Internal agar logika murni ini teruji langsung (Murni). */
    internal fun unescapeJsToken(raw: String): String {
        return decodeUnicodeEscapes(raw)
            .replace("\\\"", "\"")
            .replace("\\/", "/")
    }

    private val UNICODE_ESCAPE_RE = Regex("\\\\u([0-9a-fA-F]{4})")

    // Dekode escape unicode JSON/JS secara umum (issue #1325):
    // penggantian harfiah lama hanya mengenal dua kode dalam ejaan
    // huruf besar, padahal heksa JSON tak peka huruf — encoder yang
    // memancarkan ejaan huruf kecil membiarkan escape-nya utuh di
    // URL/token hasil. Pola yang sama seperti unescapeFb (#283).
    // Internal agar teruji langsung.
    internal fun decodeUnicodeEscapes(raw: String): String =
        UNICODE_ESCAPE_RE.replace(raw) { m ->
            m.groupValues[1].toInt(16).toChar().toString()
        }

    // ── Pornhub ─────────────────────────────────────────────────────
    // Halaman watch (`/view_video.php?viewkey=...`) memuat varian di JSON
    // `mediaDefinitions` (`"videoUrl"` + `"quality"`) dan fallback `flashvars`
    // (`"quality_720p"`, `"video_url"`). Unduhan langsung yang sebelumnya hanya
    // menyimpan halaman HTML kini diekstrak jadi MP4 seperti XNXX/XVideos.

    private val PH_HEADERS = mapOf(
        "User-Agent" to DEFAULT_UA,
        "Accept" to "text/html,application/xhtml+xml",
        "Referer" to "https://www.pornhub.com/"
    )

    private fun extractPornhub(url: String, user: Map<String, String> = emptyMap()): Result? =
        preferProgressiveMp4(extractAllPornhub(url, user))

    /** MP4 progresif diutamakan.
     *  Opsi sudah urut kualitas menurun sehingga MP4 pertama = MP4 terbaik. */
    internal fun preferProgressiveMp4(options: List<Result>): Result? {
        return options.firstOrNull()
    }

    private fun extractAllPornhub(url: String, user: Map<String, String> = emptyMap()): List<Result> {
        val result = httpGetWithCookies(url, PH_HEADERS + user, PAGE_TIMEOUT_MS) ?: return emptyList()
        if (result.body.length < 1000) return emptyList()
        return parsePornhubPage(result.body, result.cookies, result.hostOnlyNames, result.cookieDomains)
    }

    /** Parser murni halaman watch Pornhub (tanpa I/O) agar bisa di-unit-test. */
    internal fun parsePornhubPage(
        html: String,
        cookies: String = "",
        hostOnlyNames: Set<String> = emptySet(),
        cookieDomains: Map<String, String> = emptyMap()
    ): List<Result> {
        var title = HP_OG_TITLE_RE.find(html)?.groupValues?.get(1)
            ?: extractTitleTag(html)?.substringBefore(" - Pornhub")
            ?: "Pornhub_video"
        title = FileNames.take(unescapePlayer(title.trim()), 120)
        if (title.isBlank()) title = "Pornhub_video"
        val safeName = sanitizeFileName(title)
        val found = LinkedHashMap<String, Int>()
        fun addCandidate(raw: String?, quality: Int) {
            if (raw.isNullOrBlank()) return
            val url = unescapePlayer(raw.trim())
            if (!isExtractRedirectAllowed(url)) return
            val prev = found[url]
            // Kandidat baru berhenti di plafon mentah (issue #2470);
            // entri yang sudah ada tetap boleh naik kualitasnya.
            if (prev == null && found.size >= MAX_EXTRACT_CANDIDATES) return
            if (prev == null || quality > prev) found[url] = quality
        }
        // Jangan menjodohkan videoUrl dan quality dengan satu regex
        // berentang [^}]*?: setiap videoUrl tanpa quality dalam objek
        // yang sama memindai ulang sisa objek (kuadratik, issue #360).
        // Cari URL satu lintasan, lalu quality hanya pada sisa objek itu
        // sendiri (berhenti di kurung tutup atau videoUrl berikutnya).
        // Cache pindai maju (issue #2294): afterUrl naik monoton,
        // jadi hasil indexOf sebelumnya yang masih di depan dipakai
        // ulang dan -1 tak dipindai lagi — tanpa ini tiap kandidat
        // tanpa '}' sesudahnya memindai sisa dokumen (kuadratik).
        var braceCache = -2
        var nextVideoCache = -2
        var phExamined = 0
        for (match in PH_MEDIA_VIDEO_URL_RE.findAll(html)) {
            // Berhenti memindai sesudah plafon kandidat (issue
            // #2603): addCandidate saja tak menghentikan findAll.
            // Kandidat tanpa quality ikut menagih plafon periksa
            // (issue #2640), bukan hanya yang valid.
            if (found.size >= MAX_EXTRACT_CANDIDATES) break
            if (++phExamined > MAX_EXTRACT_CANDIDATES) break
            val afterUrl = match.range.last + 1
            if (braceCache != -1 && braceCache < afterUrl) {
                braceCache = html.indexOf('}', afterUrl)
            }
            val braceEnd = braceCache.takeIf { it >= 0 } ?: html.length
            if (nextVideoCache != -1 && nextVideoCache < afterUrl) {
                nextVideoCache = html.indexOf("\"videoUrl\"", afterUrl)
            }
            val nextVideo = nextVideoCache
            val segmentEnd = if (nextVideo >= 0) minOf(braceEnd, nextVideo) else braceEnd
            // Cari HANYA di irisan segmen (issue #636): find(html,
            // afterUrl) tanpa batas memindai sisa dokumen untuk tiap
            // kandidat tanpa quality — kuadratik pada HTML besar.
            // Jendela penerimaan tak berubah (dulu disaring takeIf
            // range.first < segmentEnd); kini jendela yang sama menjadi
            // batas pindai itu sendiri.
            // Jendela salinan segmen diplafon (issue #2640):
            // segmen tanpa kurung tutup tak menyalin sisa dokumen
            // per kandidat; quality objek yang sama dekat URL-nya.
            val qualityMatch = PH_MEDIA_QUALITY_RE.find(
                html.substring(afterUrl, minOf(segmentEnd, afterUrl + 8192))
            )
            if (qualityMatch != null) {
                addCandidate(
                    match.groupValues.getOrNull(1),
                    qualityMatch.groupValues.getOrNull(1)?.toIntOrNull() ?: 0
                )
            }
        }
        var flashExamined = 0
        for (m in PH_FLASHVARS_Q_RE.findAll(html)) {
            if (found.size >= MAX_EXTRACT_CANDIDATES) break
            if (++flashExamined > MAX_EXTRACT_CANDIDATES) break
            addCandidate(m.groupValues.getOrNull(2), m.groupValues.getOrNull(1)?.toIntOrNull() ?: 0)
        }
        if (found.isEmpty()) {
            addCandidate(PH_VIDEO_URL_RE.find(html)?.groupValues?.getOrNull(1), 0)
        }
        if (found.isEmpty()) {
            addCandidate(HP_OG_VIDEO_RE.find(html)?.groupValues?.getOrNull(1), 0)
        }
        if (found.isEmpty()) {
            addCandidate(HH_TWITTER_STREAM_RE.find(html)?.groupValues?.getOrNull(1), 0)
        }
        // Fallback generik (#1635): hanya jalan bila semua sumber
        // terstruktur kosong — URL mp4 apa pun di HTML mentah (iklan,
        // komentar, konten pihak ketiga) bisa masuk, jadi hasilnya
        // TIDAK membawa cookie sesi.
        var fromGenericFallback = false
        if (found.isEmpty()) {
            for (url in scanGenericMediaUrls(
                html, MAX_EXTRACT_CANDIDATES
            )) {
                if (found.size >= MAX_EXTRACT_CANDIDATES) break
                addCandidate(url, 0)
            }
            fromGenericFallback = found.isNotEmpty()
        }
        // Kandidat manifes (m3u8) dibuang: aplikasi hanya mengunduh
        // yang ditawarkan hanya berkas MP4 progresif langsung.
        val usedLabels = mutableMapOf<String, Int>()
        return capExtractResults(found.entries.sortedByDescending { it.value }
            .filter { (url, _) -> !isManifestUrl(url) }
            .map { (url, quality) ->
                // Label selalu memuat tinggi aktual (issue #1461):
                // label "HD" bersama untuk semua >= 720 membuat 720p
                // dan 1080p tak terbedakan di daftar opsi maupun nama
                // berkas.
                val baseLabel = when {
                    quality > 0 -> "${quality}p"
                    else -> "Video"
                }
                // Tabrakan label dalam daftar yang sama (issue #1491):
                // dua URL berbeda bisa berkualitas sama (lintasan
                // mediaDefinitions vs flashvars, atau cadangan generik
                // kualitas-0) — label + nama berkas adalah fungsi murni
                // kualitas, jadi tanpa penomoran keduanya persis sama
                // dan tak terbedakan. Kemunculan ke-2 dst diberi
                // akhiran -2/-3, pola penomoran #1465 di HentaiHaven.
                val n = (usedLabels[baseLabel] ?: 0) + 1
                usedLabels[baseLabel] = n
                val label = if (n > 1) "$baseLabel-$n" else baseLabel
                // Cookie sesi hanya untuk hasil terstruktur (#1635)
                // dan hanya bila host hasil satu domain teregistrasi
                // dengan halaman (#1928, pola #1871): CDN/host asing
                // yang dinominasikan halaman tak boleh menerima cookie
                // sesi pengguna.
                Result(url, "Pornhub_${safeName}_${label}.mp4", title, label, MIME_MP4, cookies = if (fromGenericFallback) "" else scopedResultCookies("www.pornhub.com", url, cookies, hostOnlyNames, cookieDomains))
            })
    }

    // ── HentaiHaven ─────────────────────────────────────────────────────
    // Halaman watch di balik challenge Cloudflare: fetch server langsung
    // hampir selalu 403. Alur utama adalah WebView (`WebExtractActivity`)
    // yang mewarisi challenge + cookie browser asli; fungsi di sini mencoba
    // fetch biasa dulu (berhasil bila challenge longgar) lewat parser murni.

    private val HH_HEADERS = mapOf(
        "User-Agent" to DEFAULT_UA,
        "Accept" to "text/html,application/xhtml+xml",
        // audit-ignore-next: maintenance_marker (nama domain resmi situs, bukan marker)
        "Referer" to "https://hentaihaven.xxx/"
    )

    private fun extractHentaiHaven(url: String, user: Map<String, String> = emptyMap()): Result? {
        val options = extractAllHentaiHaven(url, user)
        return options.firstOrNull()
    }

    private fun extractAllHentaiHaven(url: String, user: Map<String, String> = emptyMap()): List<Result> {
        val html = fetchWatchHtml(url, HH_HEADERS + user) ?: return emptyList()
        return parseHentaiHavenPage(html)
    }

    /** Parser murni halaman watch HentaiHaven (tanpa I/O) agar bisa di-unit-test. */
    internal fun parseHentaiHavenPage(html: String): List<Result> {
        var title = HP_OG_TITLE_RE.find(html)?.groupValues?.get(1)
            // Potong pada akhiran situs spesifik (issue #1493), bukan
            // " - " generik kemunculan pertama: judul seri yang sendiri
            // memuat " - " (pemisah judul-episode) terpotong di tengah
            // dan penanda episodenya hilang — nama berkas antar-episode
            // satu seri bisa bertabrakan. Parser saudara (Pornhub,
            // XVideos, XNXX) semuanya memakai akhiran situs spesifik.
            ?: extractTitleTag(html)?.substringBefore(" - Hentai Haven")
            ?: "HentaiHaven_video"
        title = FileNames.take(unescapePlayer(title.trim()), 120)
        if (title.isBlank()) title = "HentaiHaven_video"
        val safeName = sanitizeFileName(title)
        val candidates = mutableListOf<String>()
        fun addCandidate(raw: String?) {
            val url = cleanHentaiHavenUrl(raw) ?: return
            // Kandidat manifes (m3u8) dibuang: aplikasi hanya mengunduh
            // yang ditawarkan hanya berkas media langsung.
            if (isManifestUrl(url)) return
            if (candidates.size >= MAX_EXTRACT_CANDIDATES) return
            candidates.add(url)
        }
        // Tiap lintasan berhenti memindai sesudah plafon kandidat
        // (issue #2603), bukan hanya berhenti menambah.
        for (regex in listOf(HH_VIDEO_TAG_RE, HH_SOURCE_TAG_RE,
                             HH_DATA_SRC_RE, HH_JWPLAYER_RE)) {
            var hhExamined = 0
            for (m in regex.findAll(html)) {
                if (candidates.size >= MAX_EXTRACT_CANDIDATES) break
                if (++hhExamined > MAX_EXTRACT_CANDIDATES) break
                addCandidate(m.groupValues.getOrNull(1))
            }
            if (candidates.size >= MAX_EXTRACT_CANDIDATES) break
        }
        if (candidates.isEmpty()) {
            addCandidate(HP_OG_VIDEO_RE.find(html)?.groupValues?.getOrNull(1))
        }
        if (candidates.isEmpty()) {
            addCandidate(HH_TWITTER_STREAM_RE.find(html)?.groupValues?.getOrNull(1))
        }
        if (candidates.isEmpty()) {
            var preloadExamined = 0
            for (m in HH_PRELOAD_RE.findAll(html)) {
                if (candidates.size >= MAX_EXTRACT_CANDIDATES) break
                if (++preloadExamined > MAX_EXTRACT_CANDIDATES) break
                addCandidate(m.groupValues.getOrNull(1))
            }
        }
        if (candidates.isEmpty()) {
            for (url in scanGenericMediaUrls(
                html, MAX_EXTRACT_CANDIDATES
            )) {
                if (candidates.size >= MAX_EXTRACT_CANDIDATES) break
                addCandidate(url)
            }
        }
        val seen = mutableSetOf<String>()
        val distinct = candidates
            .filter { url -> isExtractRedirectAllowed(url) && seen.add(url) }
            .take(MAX_EXTRACT_RESULTS)
        if (distinct.size <= 1) {
            return distinct.map { url ->
                Result(url, "HentaiHaven_${safeName}.mp4", title, "Video", MIME_MP4)
            }
        }
        // Lebih dari satu rendisi (issue #1465): dulu semua kandidat
        // bernama + berlabel persis sama sehingga tak terbedakan di
        // daftar opsi dan bisa saling menimpa nama berkas. Beri pembeda
        // rendisi dari URL (resolusi, lalu host); tag yang bertabrakan
        // diberi nomor urut. Kandidat tunggal tak berubah (terkunci uji).
        val usedTags = mutableMapOf<String, Int>()
        return distinct.map { url ->
            val base = hhRenditionTag(url)
            val n = (usedTags[base] ?: 0) + 1
            usedTags[base] = n
            val tag = if (n > 1) "$base-$n" else base
            Result(url, "HentaiHaven_${safeName}_$tag.mp4", title, "Video $tag", MIME_MP4)
        }
    }

    /** Pembeda rendisi kandidat HentaiHaven dari URL-nya (murni):
     *  pola resolusi baku "<n>p", lalu pola WxH (pakai tinggi), lalu
     *  host (port ':' menjadi '_' agar aman di nama berkas). */
    internal fun hhRenditionTag(url: String): String {
        HH_RES_TAG_RE.find(url)?.let { return it.groupValues[1] + "p" }
        HH_DIM_TAG_RE.find(url)?.let { return it.groupValues[2] + "p" }
        val host = HH_HOST_TAG_RE.find(url)?.groupValues?.get(1) ?: "cdn"
        // Host diplafon 64 (issue #2641).
        return FileNames.take(host.replace(':', '_'), 64)
    }

    /** Bersihkan URL media HH: unescape JS/HTML + pangkas buntut sintaks. */
    private fun cleanHentaiHavenUrl(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        var url = unescapePlayer(raw.trim())
        url = url.trimEnd('.', ',', ';', ')', ']', '}', '!', '"', '\'')
        if (!url.startsWith("http")) return null
        return url
    }

    /** Batas daftar episode per halaman agar intent hasil tetap ringan. */
    private const val HH_MAX_EPISODES = 50

    /** Tautan episode HentaiHaven dari WebView (JSON `[{url,title}]`). */
    data class EpisodeLink(val url: String, val title: String)

    /** Parse daftar episode titipan WebView: hanya http(s) ber-path `/watch/`,
     *  buang halaman aktif & duplikat (tanpa I/O sehingga bisa di-unit-test).
     *  Bila excludeUrl tersedia, host-nya menjadi jangkar (issue #1567):
     *  tautan hanya diterima bila host-nya sama dengan host halaman
     *  sumber atau subdomainnya (semantik yang sama seperti gerbang
     *  WebExtract) — halaman yang dimanipulasi tak bisa menanam episode
     *  /watch/ dari host asing. Tanpa jangkar, perilaku lama berlaku. */
    internal fun parseEpisodeLinks(json: String, excludeUrl: String = ""): List<EpisodeLink> {
        val arr = parseJsonArrayOrNull(json) ?: return emptyList()
        val anchorHost = runCatching { URL(excludeUrl).host }
            .getOrDefault("").lowercase(Locale.ROOT)
        val seen = LinkedHashSet<String>()
        val out = mutableListOf<EpisodeLink>()
        for (i in 0 until minOf(arr.length(), HH_MAX_EPISODES * 4)) {
            if (out.size >= HH_MAX_EPISODES) break
            val obj = arr.optJSONObject(i) ?: continue
            var url = obj.optString("url").trim()
            if (url.startsWith("//")) url = "https:$url"
            if (!url.startsWith("http://") && !url.startsWith("https://")) continue
            if (!url.contains("/watch/")) continue
            if (anchorHost.isNotEmpty()) {
                val host = runCatching { URL(url).host }
                    .getOrDefault("").lowercase(Locale.ROOT)
                if (host != anchorHost && !host.endsWith(".$anchorHost")) continue
            }
            if (url == excludeUrl) continue
            if (!seen.add(url)) continue
            out.add(EpisodeLink(url, FileNames.take(obj.optString("title").trim(), 80)))
        }
        return out
    }

    // ── Twitter/X ────────────────────────────────────────────────────────

    private fun extractTwitter(url: String): Result? {
        val options = extractAllTwitter(url)
        return options.firstOrNull()
    }

    /** Path Twitter yang boleh ditempel ke endpoint
     *  vxtwitter (issue #2783, murni): segmen titik (termasuk
     *  bentuk ter-encode) ditolak agar normalisasi server
     *  tak bisa menggeser permintaan keluar /twitter/...
     *  Decode persen diulang per segmen (issue #2840):
     *  encoded-slash, double-encoding, dan parameter titik
     *  koma sesudah segmen titik ikut ditolak, bukan hanya
     *  bentuk titik persis. Ekspektasi port Python 1:1. */
    internal fun twitterApiPath(path: String): String? {
        if (!path.startsWith("/") || path.contains('\\')) return null
        for (segment in path.split('/')) {
            var decoded = segment
            // Decode sampai stabil berplafon (issue #2902):
            // encoding lima lapis dulu lolos karena decode
            // berhenti di empat; masih berubah sesudah plafon
            // dinilai tak sah, bukan diloloskan.
            var layers = 0
            while (layers < 16) {
                val next = percentDecodeSegment(decoded)
                if (next == decoded) break
                decoded = next
                layers++
                // Overlong UTF-8 (issue #2902): %c0%af adalah
                // bentuk overlong '/' yang server agresif bisa
                // normalisasi menjadi pemisah.
                if (hasOverlongUtf8(decoded)) return null
            }
            if (percentDecodeSegment(decoded) != decoded) return null
            if (decoded.any { it == '/' || it == '\\' || it == '?' || it == '#' }) {
                return null
            }
            val bare = decoded.substringBefore(';')
            if (bare == "." || bare == "..") return null
        }
        return path
    }

    /** Decode %XX satu lintasan; % tak valid dibiarkan
     *  harfiah (issue #2840, murni). */
    private fun percentDecodeSegment(segment: String): String {
        if (!segment.contains('%')) return segment
        val sb = StringBuilder(segment.length)
        var i = 0
        while (i < segment.length) {
            val c = segment[i]
            val hi = if (c == '%' && i + 2 < segment.length) {
                Character.digit(segment[i + 1], 16)
            } else {
                -1
            }
            val lo = if (hi >= 0) Character.digit(segment[i + 2], 16) else -1
            if (hi >= 0 && lo >= 0) {
                sb.append((hi * 16 + lo).toChar())
                i += 3
            } else {
                sb.append(c)
                i++
            }
        }
        return sb.toString()
    }

    /** Bentuk overlong/invalid UTF-8 pada byte hasil decode
     *  persen (issue #2902, murni): lead C0/C1 dan F5+ selalu
     *  overlong/invalid, E0/F0 dengan byte kedua terlalu kecil
     *  overlong, ED A0+ adalah surrogate. UTF-8 sah (mis.
     *  C3 A9) tak tertolak. */
    private fun hasOverlongUtf8(decoded: String): Boolean {
        for (i in decoded.indices) {
            val b = decoded[i].code
            if (b > 0xFF) continue
            if (b == 0xC0 || b == 0xC1 || b >= 0xF5) return true
            if (i + 1 < decoded.length) {
                val next = decoded[i + 1].code
                if (next <= 0xFF &&
                    ((b == 0xE0 && next < 0xA0) ||
                        (b == 0xF0 && next < 0x90) ||
                        (b == 0xED && next >= 0xA0))
                ) return true
            }
        }
        return false
    }

    private fun extractAllTwitter(url: String): List<Result> {
        // Deteksi rute menerima x.com TANPA skema (X_URL_RE membuat
        // skema opsional), tetapi URL() melempar tanpa skema dan
        // pengecualiannya tertelan pemanggil menjadi daftar kosong —
        // tempelan "x.com/user/status/..." selalu gagal diam-diam
        // (issue #1177). Samakan di pintu masuk: beri skema bila
        // belum ada, petakan juga varian www.x.com seperti detektor.
        val withScheme = if (url.startsWith("http://", ignoreCase = true) ||
            url.startsWith("https://", ignoreCase = true)
        ) {
            url
        } else {
            "https://" + url
        }
        val cleanUrl = withScheme
            .replace("https://www.x.com/", "https://twitter.com/")
            .replace("https://x.com/", "https://twitter.com/")
        val path = twitterApiPath(URL(cleanUrl).path) ?: return emptyList()
        val json = httpGet("https://api.vxtwitter.com/twitter$path") ?: return emptyList()
        val obj = parseJsonObjectOrNull(json) ?: return emptyList()
        val tweet = obj.optJSONObject("tweet") ?: return emptyList()
        val user = tweet.optJSONObject("user")?.optString("name") ?: "Twitter"
        val text = capExtractTitle(tweet.optString("text", ""))
        val media = tweet.optJSONArray("media") ?: return emptyList()
        val options = mutableListOf<Result>()
        // Sanitasi nama pengguna sekali di luar loop (issue #1205,
        // kelas #1178): inputnya sama untuk semua item media.
        val safeUser = sanitizeFileName(user)

        // Tweet multi-media: beri nomor urut pada nama (issue #397) —
        // sebelumnya semua video/foto satu tweet bernama persis sama dan
        // tak bisa dibedakan di daftar pilihan (Instagram sudah memberi
        // indeks). Media tunggal mempertahankan nama lama tanpa nomor.
        for (i in 0 until minOf(media.length(), MAX_EXTRACT_CANDIDATES)) {
            if (extractCandidateCapReached(options.size)) break
            val item = media.optJSONObject(i) ?: continue
            val suffix = if (media.length() > 1) "_${i + 1}" else ""
            when (item.optString("type")) {
                // "gif" (issue #420): vxtwitter melaporkan GIF sebagai tipe
                // tersendiri dengan URL berkas MP4 di video.twimg.com.
                // Tanpa cabang ini item terlewat diam-diam dan tweet
                // khusus GIF gagal diekstrak total (daftar opsi kosong).
                "video", "gif" -> {
                    val directUrl = item.optString("url")
                    if (isExtractRedirectAllowed(directUrl)) {
                        options.add(Result(directUrl, "Twitter_${safeUser}$suffix.mp4", text, "Video", MIME_MP4))
                    }
                }
                "photo" -> {
                    val directUrl = item.optString("url")
                    if (isExtractRedirectAllowed(directUrl)) {
                        options.add(Result(directUrl, "Twitter_${safeUser}$suffix.jpg", text, "Photo", "image/jpeg"))
                    }
                }
            }
        }
        return options
    }

    /** Parse header user format "Key: value" per baris (sama seperti
     *  applyAuthHeaders engine): baris kosong/tanpa ':' dibuang, user menang
     *  atas default platform. Murni agar bisa di-unit-test. */
    internal fun parseUserHeaders(headers: String): Map<String, String> {
        if (headers.isBlank()) return emptyMap()
        val out = LinkedHashMap<String, String>()
        var start = 0
        while (start <= headers.length) {
            val nl = headers.indexOf('\n', start)
            val end = if (nl >= 0) nl else headers.length
            if (end > start) {
                val line = headers.substring(start, end)
                val idx = line.indexOf(':')
                if (idx > 0) {
                    val key = line.substring(0, idx).trim()
                    val value = line.substring(idx + 1).trim()
                    // Validasi + plafon (issue #2904): nama wajib
                    // token HTTP, nilai ASCII terlihat/tab saja
                    // (CR maupun non-ASCII, issue #2963, membuat
                    // setRequestProperty melempar dan
                    // menggagalkan seluruh ekstraksi), duplikat
                    // beda kapital dimenangkan yang terakhir
                    // secara deterministik.
                    if (key.isNotEmpty() && value.isNotEmpty() &&
                        key.length <= 128 && value.length <= 8192 &&
                        key.all { isHttpTokenChar(it) } &&
                        isSafeHeaderValue(value)
                    ) {
                        val existing = out.keys.firstOrNull {
                            it.equals(key, ignoreCase = true)
                        }
                        if (existing != null) out.remove(existing)
                        if (out.size < 64) out[key] = value
                    }
                }
            }
            if (nl < 0) break
            start = nl + 1
        }
        return out
    }

    /** Nilai header aman dipasang (issue #2963, murni): hanya
     *  tab dan ASCII terlihat 32..126 — kontrol, DEL, dan
     *  non-ASCII ditolak platform header. */
    internal fun isSafeHeaderValue(value: String): Boolean =
        value.all { it == '\t' || it.code in 32..126 }

    /** Karakter token nama header HTTP (issue #2904, murni). */
    private fun isHttpTokenChar(c: Char): Boolean =
        c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' ||
            c in "!#$%&'*+-.^_`|~"

    // ── Google Drive ─────────────────────────────────────────────────────

    /** ID berkas Drive hanya memakai huruf, angka, '-' dan '_' (umumnya
     *  28-44 karakter); ambang 12 membuang fragmen path yang bukan ID. */
    // Plafon panjang ID (issue #2556): ID raksasa hasil tempelan/
    // parse halaman mengalir ke URL unduh; lookahead negatif
    // memastikan ID kepanjangan ditolak utuh, bukan terpotong
    // menjadi ID lain. ID Drive nyata 28-44 char.
    private val GD_FILE_ID_RE =
        Regex("""\A/(?:drive/u/\d+/)?file/d/([A-Za-z0-9_-]{12,128})(?![A-Za-z0-9_-])""")
    private val GD_ID_VALUE_RE = Regex("""\A([A-Za-z0-9_-]{12,128})\z""")

    /** Ambil ID berkas dari URL berbagi Drive (bentuk file/d/, open?id=,
     *  uc?id=). Link folder dan halaman Drive lain mengembalikan null.
     *  Host dinilai terpisah oleh GD_HOST_RE sebelum fungsi ini dipanggil.
     *  Murni agar bisa di-unit-test. */
    internal fun parseDriveFileId(url: String): String? {
        val (_, path, query) = urlHostPathQuery(url)
        GD_FILE_ID_RE.find(path)?.let { return it.groupValues[1] }
        val id = queryParamValue(query, "id") ?: return null
        return GD_ID_VALUE_RE.find(id)?.groupValues?.get(1)
    }

    /** URL unduh awal Drive: berkas kecil langsung terunduh/ter-redirect
     *  dari sini; berkas besar menjawab halaman konfirmasi HTML. */
    internal fun driveDownloadUrl(fileId: String): String =
        "https://drive.google.com/uc?export=download&id=$fileId"

    // Pemindaian form konfirmasi Drive (issue #2941): regex blok
    // lama tetap kuadratik walau rentangnya dibatasi — findAll
    // mencoba ulang dari tiap "<form" dan tiap percobaan gagal
    // memindai badan sampai 16.384 char, sedangkan plafon form
    // hanya menghitung kecocokan. Kini pemindaian manual berurutan
    // (driveConfirmFormBlocks) dengan plafon PERCOBAAN 64 form:
    // tiap percobaan hanya menyentuh tag <=8.192 char + jendela
    // badan <=16.384 char, jadi kerja total berplafon tetap berapa
    // pun ukuran HTML (body bisa 16 MB) dan withTimeoutOrNull yang
    // tak bisa menginterupsi loop regex tak lagi jadi sandaran.
    // Regex tag hanya jalan di atas potongan tag yang sudah
    // berplafon itu. Batas jauh di atas form perantara Drive nyata
    // (tag < 1KB, isi hanya beberapa field tersembunyi); hasil
    // setara regex lama untuk halaman realistis (port Python 1:1).
    private val GD_FORM_TAG_RE =
        Regex(
            "<form[^>]{0,1024}?action=\"([^\"]+)\"[^>]{0,1024}?>",
            RegexOption.IGNORE_CASE
        )
    private val GD_FORM_FIELD_A_RE =
        Regex("<input[^><]{1,1024}name=\"([^\"]{1,256})\"[^><]{1,1024}value=\"([^\"]{0,4096})\"", RegexOption.IGNORE_CASE)
    private val GD_FORM_FIELD_B_RE =
        Regex("<input[^><]{1,1024}value=\"([^\"]{0,4096})\"[^><]{1,1024}name=\"([^\"]{1,256})\"", RegexOption.IGNORE_CASE)

    /** Action form konfirmasi Drive yang sah (#1633): URL absolut
     *  https port standar tanpa userinfo ke host
     *  `drive.usercontent.google.com` dengan path persis
     *  `/download` (issue #2846: http/userinfo/port lain dulu
     *  lolos dan parameter konfirmasi terkirim plaintext atau
     *  ke layanan lain sehost). Cek substring lama lolos untuk
     *  host menipu yang menempelkan
     *  `usercontent.google.com/download` di path/query. Murni;
     *  ekspektasi dibuktikan port Python 1:1. */
    internal fun isDriveConfirmAction(action: String): Boolean = runCatching {
        val u = URL(action)
        u.protocol.equals("https", ignoreCase = true) &&
            u.userInfo.isNullOrEmpty() &&
            (u.port == -1 || u.port == 443) &&
            u.host.equals("drive.usercontent.google.com", ignoreCase = true) &&
            u.path == "/download"
    }.getOrDefault(false)

    /** Rakit URL unduh terkonfirmasi dari halaman perantara Drive
     *  (peringatan pemindaian virus untuk berkas besar): form GET ke
     *  drive.usercontent.google.com dengan field id/export/confirm/uuid.
     *  Action form divalidasi host+path persis (#1633): cek substring
     *  lama menerima action menipu seperti
     *  `https://evil.example/usercontent.google.com/download` atau
     *  `http://127.0.0.1/usercontent.google.com/download`.
     *  Mengembalikan null bila form unduh tidak ada (halaman kuota habis,
     *  wajib masuk, atau berkas tidak ditemukan). Murni. */
    /** Decode entitas HTML satu lintasan (issue #2905, murni):
     *  bernama dasar + numerik desimal/heksa; entitas tak
     *  dikenal dibiarkan harfiah dan hasil decode tak di-decode
     *  ulang (&amp;amp; menjadi &amp;, bukan &). */
    internal fun decodeHtmlEntities(text: String): String {
        if (!text.contains('&')) return text
        return HTML_ENTITY_RE.replace(text) { m ->
            val entity = m.groupValues[1]
            when (entity) {
                "amp" -> "&"
                "lt" -> "<"
                "gt" -> ">"
                "quot" -> "\""
                "apos" -> "'"
                else -> {
                    val codePoint = when {
                        entity.startsWith("#x") || entity.startsWith("#X") ->
                            entity.substring(2).toIntOrNull(16)
                        entity.startsWith("#") ->
                            entity.substring(1).toIntOrNull()
                        else -> null
                    }
                    if (codePoint != null && codePoint in 1..0x10FFFF &&
                        codePoint !in 0xD800..0xDFFF
                    ) {
                        String(Character.toChars(codePoint))
                    } else {
                        m.value
                    }
                }
            }
        }
    }

    private val HTML_ENTITY_RE =
        Regex("""&(#x[0-9a-fA-F]+|#X[0-9a-fA-F]+|#[0-9]+|[a-zA-Z]+);""")

    /** Blok form (action mentah, badan) dari HTML perantara Drive
     *  (issue #2941): pemindaian manual berurutan, bukan findAll
     *  regex blok yang kuadratik pada banyak "<form" tanpa
     *  penutup. Plafon 64 form ber-action yang dinilai dan
     *  4096 kemunculan form mentah (issue #3003: kemunculan
     *  di komentar/script/atribut dan tag mirip-form tak
     *  menghabiskan plafon), tiap tag disentuh sekali dan
     *  jendela badan berplafon 16.384 char. Badan berhenti di
     *  "</form>" pertama dalam jendela atau akhir dokumen
     *  dalam jendela, sama seperti regex lama. Murni;
     *  ekspektasi dibuktikan port Python 1:1. */
    internal fun driveConfirmFormBlocks(html: String): List<Pair<String, String>> {
        // Pemindaian tag demi tag sadar komentar, teks mentah
        // script/style/textarea/title, dan kutip atribut
        // (issue #3003): kemunculan "<form" di dalam komentar,
        // script, atau nilai atribut bukan form sungguhan dan
        // tak boleh menghabiskan plafon 64 percobaan, dan tag
        // mirip-form seperti <formx> bukan form. Plafon 64
        // hanya menghitung form ber-action yang dinilai;
        // kemunculan form mentah tetap diplafon 4096 dan tiap
        // tag hanya disentuh sekali, jadi kerja total linear.
        val blocks = ArrayList<Pair<String, String>>()
        var pos = 0
        var examined = 0
        var rawForms = 0
        val n = html.length
        while (pos < n && examined < 64 && rawForms < 4096) {
            val lt = html.indexOf('<', pos)
            if (lt < 0) break
            if (html.startsWith("<!--", lt)) {
                val end = html.indexOf("-->", lt + 4)
                if (end < 0) break
                pos = end + 3
                continue
            }
            var j = lt + 1
            val closing = j < n && html[j] == '/'
            if (closing) j++
            val nameStart = j
            while (j < n && (html[j].isLetterOrDigit() || html[j] == '-')) j++
            val name = html.substring(nameStart, j).lowercase(Locale.ROOT)
            // Akhir tag sadar kutip: '>' dan "<form" di dalam
            // nilai atribut berkutip bukan penanda tag.
            var k = j
            var quote = '\u0000'
            while (k < n) {
                val c = html[k]
                if (quote != '\u0000') {
                    if (c == quote) quote = '\u0000'
                } else if (c == '"' || c == '\'') {
                    quote = c
                } else if (c == '>') {
                    break
                }
                k++
            }
            if (k >= n) break
            val tagEnd = k
            if (!closing && name in setOf(
                    "script", "style", "textarea", "title"
                )
            ) {
                val close = html.indexOf(
                    "</$name", tagEnd + 1, ignoreCase = true
                )
                if (close < 0) break
                pos = close
                continue
            }
            if (closing || name != "form") {
                pos = tagEnd + 1
                continue
            }
            rawForms++
            val action = if (tagEnd - lt <= 8192) {
                GD_FORM_TAG_RE.find(html.substring(lt, tagEnd + 1))
                    ?.groupValues?.get(1)
            } else {
                null
            }
            if (action == null) {
                pos = tagEnd + 1
                continue
            }
            examined++
            val bodyStart = tagEnd + 1
            val closeRel = html.substring(
                bodyStart, minOf(n, bodyStart + 16384 + 7)
            ).indexOf("</form>", ignoreCase = true)
            when {
                closeRel in 0..16384 -> {
                    blocks += action to
                        html.substring(bodyStart, bodyStart + closeRel)
                    pos = bodyStart + closeRel + 7
                }
                n - bodyStart <= 16384 -> {
                    blocks += action to html.substring(bodyStart)
                    pos = n
                }
                else -> pos = tagEnd + 1
            }
        }
        return blocks
    }

    internal fun parseDriveConfirmUrl(html: String): String? {
        // Form yang dipakai adalah form UNDUH-nya, bukan form pertama
        // dokumen (#247): halaman perantara bisa memuat form lain lebih
        // dulu. Field juga hanya dibaca dari DALAM form itu — field asing
        // bernama sama (mis. id) di luar form tidak boleh mencemari query
        // atau menimpa nilai aslinya.
        for ((rawAction, body) in driveConfirmFormBlocks(html)) {
            val action = decodeHtmlEntities(rawAction)
            if (!isDriveConfirmAction(action)) continue
            val fields = LinkedHashMap<String, String>()
            // Nilai field di-decode entitas HTML (issue #2905)
            // seperti action: uuid ber-&amp; terkirim sebagai &
            // sesudah encode, bukan %26amp%3B. Duplikat field
            // dimenangkan kemunculan pertama, bukan terakhir.
            for (m in GD_FORM_FIELD_A_RE.findAll(body)) {
                if (fields.size >= 64) break
                fields.putIfAbsent(
                    decodeHtmlEntities(m.groupValues[1]),
                    decodeHtmlEntities(m.groupValues[2])
                )
            }
            for (m in GD_FORM_FIELD_B_RE.findAll(body)) {
                if (fields.size >= 64) break
                fields.putIfAbsent(
                    decodeHtmlEntities(m.groupValues[2]),
                    decodeHtmlEntities(m.groupValues[1])
                )
            }
            if (fields["id"].isNullOrBlank() || fields["uuid"].isNullOrBlank()) {
                // Form unduh tak lengkap tidak menggugurkan form unduh
                // sah BERIKUTNYA (#284): dulu langsung return null.
                continue
            }
            val query = fields.entries.joinToString("&") { (k, v) ->
                "${URLEncoder.encode(k, "UTF-8")}=${URLEncoder.encode(v, "UTF-8")}"
            }
            // Query wajib SEBELUM fragmen (#324): action yang memuat
            // '#' (fragmen di akhir action form) membuat gabungan
            // mentah menempelkan ?id=... SESUDAH fragmen, sehingga
            // server tidak pernah menerima parameternya.
            val hashIdx = action.indexOf('#')
            val base = if (hashIdx >= 0) action.substring(0, hashIdx) else action
            val fragment = if (hashIdx >= 0) action.substring(hashIdx) else ""
            val sep = if (base.contains('?')) "&" else "?"
            return "$base$sep$query$fragment"
        }
        return null
    }

    private val GD_NAME_RE =
        Regex("""<span class="uc-name-size"[^><]{0,1024}>\s{0,64}<a[^><]{0,1024}>([^<]{1,512})</a>""", RegexOption.IGNORE_CASE)

    /** Nama berkas yang ditampilkan halaman perantara Drive. Murni.
     *  Ini nama berkas ASLI (bukan judul halaman), jadi dibersihkan
     *  FileNames.safe seperti nama unduhan biasa — spasi/unicode utuh,
     *  bukan sanitizeFileName judul yang mengubah spasi jadi garis bawah. */
    internal fun parseDriveDisplayName(html: String): String? =
        GD_NAME_RE.find(html)?.groupValues?.get(1)?.trim()
            ?.takeIf { it.isNotEmpty() }?.let { FileNames.safe(it) }

    // filename* RFC 5987: charset'bahasa'nilai — charset apa pun
    // dihormati, bukan hanya UTF-8 (issue #2476).
    private val GD_CD_STAR_RE =
        Regex("""filename\*\s{0,64}=\s{0,64}([^';\s]{1,64})'[^']{0,64}'([^;]{1,512})""")
    private val GD_CD_NAME_RE = Regex("""filename\s{0,64}=\s{0,64}"([^"]{1,512})"|filename\s{0,64}=\s{0,64}([^;\s]{1,512})""")

    /** Nama berkas dari header Content-Disposition (bentuk filename*=
     *  RFC 5987 didahulukan dari filename= biasa). Murni. Nama asli dari
     *  server: dibersihkan FileNames.safe seperti unduhan biasa. */
    internal fun parseContentDispositionFileName(cd: String?): String? {
        if (cd.isNullOrBlank()) return null
        GD_CD_STAR_RE.find(cd)?.let { m ->
            // RFC 5987 bukan form-encoding (issue #2476): '+' literal,
            // bukan spasi — pakai decoder persen repo yang menghormati
            // label charset, bukan URLDecoder.
            decodePercentEncoded(
                m.groupValues[2].trim().trim('"'), m.groupValues[1].trim()
            )?.takeIf { it.isNotBlank() }
                ?.let { return FileNames.safe(it) }
        }
        val raw = GD_CD_NAME_RE.find(cd)?.let { m ->
            m.groupValues[1].ifEmpty { m.groupValues[2] }
        }?.trim() ?: return null
        return raw.takeIf { it.isNotEmpty() }?.let { FileNames.safe(it) }
    }

    /** Hasil fetch Drive: header respons akhir + body hanya bila HTML. */
    private data class DriveFetch(
        val finalUrl: String,
        val contentType: String,
        val contentDisposition: String?,
        val cookies: String,
        val html: String?,
        // Nama cookie host-only di dalam [cookies] (issue #2253,
        // pola #2239): nama yang dipasang TANPA atribut Domain oleh
        // host final rantai ini — dipakai pemanggil
        // (scopedResultCookies) untuk mencopotnya bila URL hasil
        // beda host dengan halaman pemasang.
        val hostOnlyNames: Set<String> = emptySet(),
        val cookieDomains: Map<String, String> = emptyMap()
    )

    /** GET URL Drive mengikuti redirect manual dengan aturan redirect
     *  ekstraktor (hanya http(s) ke host yang diizinkan, kredensial dibuang
     *  saat host berubah) sambil mengakumulasi cookie antar-hop — halaman
     *  konfirmasi Drive memerlukannya. Body hanya dibaca bila respons HTML;
     *  berkas media besar tidak pernah dimuat ke memori. */
    private fun fetchDrive(urlStr: String, headers: Map<String, String>): DriveFetch? {
        var current = urlStr
        // Hop pertama http polos tak boleh membawa kredensial user
        // (issue #2000, residu #1964): seperti httpGetWithCookies,
        // pangkas dulu lewat initialExtractHeaders — pemanggil saat ini
        // memang https semua, tapi satu pemanggil http di masa depan
        // tak boleh mengulang kebocoran yang sama.
        var activeHeaders = initialExtractHeaders(urlStr, headers)
        // Jar per nama -> (nilai, host pemasang): cookie hanya dikirim ke
        // host/domain induk yang sama (#239), bukan ke host redirect mana
        // pun seperti jar polos sebelumnya.
        // Jar berkunci (nama, host) seperti httpGetWithCookies (issue
        // #396): kunci nama saja membuat cookie bernama sama dari host
        // kedua menimpa entri + tag host host pertama, sehingga saringan
        // visibilitas menilai dari host pemasang yang salah.
        val cookieJar = LinkedHashMap<Triple<String, String, String>, Pair<String, String>>()
        // Kunci jar yang dipasang lewat https (issue #1924): cookie sesi
        // dari hop https tak boleh dikirim ulang lewat http polos.
        val secureJarKeys = mutableSetOf<Triple<String, String, String>>()
        // Kunci jar yang dipasang TANPA atribut Domain (issue
        // #2239): host-only, hanya ke host persis pemasangnya.
        val hostOnlyJarKeys = mutableSetOf<Triple<String, String, String>>()
        // Path tiap entri jar (issue #2239): tanpa atribut Path
        // berarti "/" (pola acceptedResponseCookies engine).
        val jarPaths = mutableMapOf<Triple<String, String, String>, String>()
        // Asal (skema, port eksplisit) tiap entri jar (issue
        // #2636): cookie tak menyeberang ke port efektif lain.
        val jarOrigins = mutableMapOf<Triple<String, String, String>, Pair<String, Int>>()
        // Deadline total rantai hop (#246): 6 hop x 20 dtk bisa 120 dtk,
        // melampaui anggaran ekstraksi 60 dtk dan membuat tahap ini
        // ditinggal withTimeoutOrNull tanpa hasil. Hop berhenti di 45 dtk
        // dan timeout per hop menyusut mengikuti sisa waktu.
        val deadline = android.os.SystemClock.elapsedRealtime() + 45_000L
        repeat(6) {
            val remainingMs = deadline - android.os.SystemClock.elapsedRealtime()
            if (remainingMs <= 0L) return null
            // Vonis DNS/loopback openTlsConn = hop ini gagal,
            // bukan membatalkan fallback pemanggil (issue #2798):
            // kontrak helper null = coba host/strategi berikutnya.
            val conn = try {
                openTlsConn(current)
            } catch (_: Exception) { return null }
            try {
                val hopTimeout = remainingMs.coerceIn(1_000L, PAGE_TIMEOUT_MS.toLong()).toInt()
                conn.connectTimeout = hopTimeout
                conn.readTimeout = hopTimeout
                conn.instanceFollowRedirects = false
                val currentHost = runCatching { java.net.URI(current).host }
                    .getOrNull().orEmpty()
                val currentScheme = runCatching { java.net.URI(current).scheme }
                    .getOrNull().orEmpty()
                val currentPath = runCatching { java.net.URI(current).path }
                    .getOrNull().orEmpty().ifEmpty { "/" }
                val currentPort = runCatching { java.net.URI(current).port }
                    .getOrNull() ?: -1
                // Pisahkan Cookie user (kunci huruf apa pun): cek
                // containsKey("Cookie") yang peka huruf dulu membuat jar
                // menimpa cookie: huruf kecil milik user.
                var userCookie = ""
                val sendHeaders = LinkedHashMap<String, String>()
                for ((k, v) in activeHeaders) {
                    if (k.equals("Cookie", ignoreCase = true)) {
                        userCookie = v
                    } else {
                        sendHeaders[k] = v
                    }
                }
                val jarVisible = joinCookiePairsCapped(
                    cookieJar.entries
                    .filter { isExtractJarEntryVisible(
                        hostOnlyJarKeys.contains(it.key), it.value.second,
                        currentHost, jarPaths[it.key] ?: "/", currentPath
                    ) && isJarEntrySendable(secureJarKeys.contains(it.key), currentScheme) &&
                        jarOrigins[it.key]?.let { origin ->
                            isJarEntryPortSendable(
                                origin.first, origin.second, currentScheme, currentPort
                            )
                        } == true }
                    .map { "${it.key.first}=${it.value.first}" },
                    DownloadItemCodec.MAX_ADD_HEADERS_CHARS
                )
                val effectiveCookie = mergeCookiePairs(userCookie, jarVisible)
                if (effectiveCookie.isNotEmpty()) {
                    sendHeaders["Cookie"] = effectiveCookie
                }
                sendHeaders.forEach { (k, v) -> conn.setRequestProperty(k, v) }
                if (!hasHeaderIgnoreCase(sendHeaders, "User-Agent")) {
                    conn.setRequestProperty("User-Agent", DEFAULT_UA)
                }
                val code = conn.responseCode
                conn.headerFields.entries
                    .filter { it.key?.equals("set-cookie", ignoreCase = true) == true }
                    .flatMap { it.value }
                    .forEach { raw ->
                        // Parse atribut Domain/Path/Secure/Max-Age
                        // (issue #2239): tanpa Domain = host-only,
                        // dengan Domain harus lolos gerbang scope
                        // (suffix host peminta, bukan akhiran publik)
                        // atau tak disimpan sama sekali (fail-closed,
                        // pola acceptedResponseCookies engine).
                        // Kunci jar memakai domain efektif (Domain
                        // atau host pemasang) supaya pemasangan ulang
                        // dari host se-domain menimpa entri yang sama.
                        val parsed = parseExtractSetCookie(raw)
                            ?: return@forEach
                        // Domain=<host>.local eksplisit dari host
                        // tanpa titik = host-only (#2372), bukan
                        // cookie ber-Domain untuk subdomain mDNS.
                        val hostOnlyCookie = parsed.domain == null ||
                            isDotlessLocalCookieDomain(
                                currentHost, parsed.domain
                            )
                        val effectiveDomain =
                            if (hostOnlyCookie) currentHost
                            else parsed.domain!!
                        // Tanpa atribut Path: default-path RFC 6265
                        // dari path permintaan (issue #3005),
                        // bukan "/" untuk semua path sehost.
                        val effectivePath = effectiveExtractCookiePath(
                            parsed.path, currentPath
                        )
                        val key = extractJarKey(
                            parsed.name, effectiveDomain, effectivePath
                        )
                        if (parsed.delete) {
                            if (!isExtractCookieDeleteAllowed(
                                    currentHost, parsed.domain,
                                    secureJarKeys.any {
                                        it.first == key.first && it.second == key.second
                                    }, currentScheme
                                )
                            ) return@forEach
                            // Hapus hanya Path penghapus ini
                            // (issue #2842): cookie nama sama
                            // di Path lain adalah cookie berbeda.
                            for (dead in extractJarDeleteKeys(
                                cookieJar.keys + secureJarKeys +
                                    hostOnlyJarKeys + jarPaths.keys +
                                    jarOrigins.keys,
                                key.first, key.second,
                                parsed.path, currentPath
                            )) {
                                cookieJar.remove(dead)
                                secureJarKeys.remove(dead)
                                hostOnlyJarKeys.remove(dead)
                                jarPaths.remove(dead)
                                jarOrigins.remove(dead)
                            }
                            return@forEach
                        }
                        // Nilai raksasa (issue #2234) tak disimpan:
                        // di atas 4096 char tak bisa jadi cookie sah
                        // (RFC 6265 §6.1) — entri lama bernama sama
                        // dipertahankan, bukan ditimpa.
                        if (parsed.value.length > MAX_EXTRACT_COOKIE_VALUE_CHARS) {
                            return@forEach
                        }
                        if (parsed.domain != null &&
                            !isDownloadCookieDomainAcceptable(
                                currentHost, parsed.domain
                            )
                        ) return@forEach
                        if (!isExtractCookieStoreAllowed(
                                parsed.name, parsed.domain, parsed.path,
                                parsed.secure, secureJarKeys.any {
                                    it.first == key.first && it.second == key.second
                                },
                                currentScheme
                            )
                        ) return@forEach
                        if (!isExtractJarEntryCapAllowed(
                                cookieJar.containsKey(key), cookieJar.size
                            )
                        ) return@forEach
                        cookieJar[key] = parsed.value to effectiveDomain
                        if (hostOnlyCookie) {
                            hostOnlyJarKeys.add(key)
                        } else {
                            hostOnlyJarKeys.remove(key)
                        }
                        jarPaths[key] = effectivePath
                        jarOrigins[key] = currentScheme to currentPort
                        if (currentScheme.equals("https", ignoreCase = true) ||
                            parsed.secure
                        ) {
                            secureJarKeys.add(key)
                        } else {
                            secureJarKeys.remove(key)
                        }
                    }
                if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                    val loc = conn.getHeaderField("Location") ?: return null
                    val next = try {
                        java.net.URI(current).resolve(loc).toString()
                    } catch (_: Exception) { return null }
                    if (!isExtractRedirectAllowed(next)) return null
                    if (redirectDropsExtractCredentials(current, next)) {
                        activeHeaders = stripExtractCredentials(activeHeaders)
                    }
                    current = next
                    return@repeat
                }
                if (code !in 200..299) return null
                val type = conn.contentType.orEmpty()
                val cd = conn.getHeaderField("Content-Disposition")
                // Cookie hasil untuk unduhan: hanya yang ter-scope ke host
                // final (bukan seluruh jar lintas host). Gabungan dicap
                // (issue #2234): pasangan yang tak muat dibuang utuh,
                // bukan dipangkas — string raksasa tak pernah lolos ke
                // merge/persist.
                val finalVisible = cookieJar.entries
                    .filter { isExtractJarEntryVisibleForResult(
                        hostOnlyJarKeys.contains(it.key), it.value.second,
                        currentHost
                    ) && isJarEntrySendable(secureJarKeys.contains(it.key), currentScheme) &&
                        jarOrigins[it.key]?.let { origin ->
                            isJarEntryPortSendable(
                                origin.first, origin.second, currentScheme, currentPort
                            )
                        } == true }
                val cookiesStr = joinCookiePairsCapped(
                    finalVisible.map { "${it.key.first}=${it.value.first}" },
                    DownloadItemCodec.MAX_ADD_HEADERS_CHARS
                )
                // Nama host-only di antara yang terkirim (issue #2253,
                // pola #2239): pemanggil (scopedResultCookies)
                // mencopotnya bila URL hasil beda host dengan halaman
                // pemasang.
                val hostOnlyNames = finalVisible
                    .filter { hostOnlyJarKeys.contains(it.key) }
                    .map { it.key.first }.toSet()
                val cookieDomains = finalVisible
                    .filter { !hostOnlyJarKeys.contains(it.key) }
                    .associate { it.key.first to it.value.second }
                val html = if (type.contains("text/html", ignoreCase = true)) {
                    readBodyLimited(conn, deadline)
                } else {
                    null
                }
                return DriveFetch(current, type, cd, cookiesStr, html, hostOnlyNames, cookieDomains)
            } catch (_: Exception) { return null } finally { conn.disconnect() }
        }
        return null
    }

    private fun extractGoogleDrive(url: String, user: Map<String, String>): Result? {
        val options = extractAllGoogleDrive(url, user)
        return options.firstOrNull()
    }

    private fun extractAllGoogleDrive(url: String, user: Map<String, String>): List<Result> {
        val id = parseDriveFileId(url) ?: return emptyList()
        val first = fetchDrive(driveDownloadUrl(id), user) ?: return emptyList()
        val html = first.html
        if (html != null) {
            // Berkas .html yang memang dibagikan sebagai berkas dilayani
            // sebagai text/html + Content-Disposition: attachment — itu
            // BERKAS, bukan halaman perantara (#248). Periksa disposition
            // sebelum memperlakukan body sebagai halaman konfirmasi.
            val cdName = parseContentDispositionFileName(first.contentDisposition)
            if (cdName != null) {
                val mime = first.contentType.substringBefore(';').trim()
                return listOf(
                    Result(first.finalUrl, cdName, cdName, "Original", mime, first.cookies)
                )
            }
            // Halaman perantara: hanya berguna bila memuat form konfirmasi
            // unduh; halaman kuota/masuk/tidak-ditemukan gagal dengan jujur.
            val confirmUrl = parseDriveConfirmUrl(html) ?: return emptyList()
            // Gerbang yang sama seperti semua Result lain (#1559, #1633):
            // confirmUrl rakitan wajib lolos guard host sebelum jadi opsi
            // unduh — host action sudah dipin di parseDriveConfirmUrl,
            // ini lapis keduanya.
            if (!isExtractRedirectAllowed(confirmUrl)) return emptyList()
            val name = parseDriveDisplayName(html)
            // Cookie host-only halaman final tak boleh ikut ke host
            // konfirmasi (issue #2253, pola #2239): host hasil
            // (drive.usercontent.google.com) beda dengan host final
            // pemasang (drive.google.com), jadi scopedResultCookies
            // mencopotnya; cookie ber-Domain tetap mengikuti domain
            // teregistrasi. Dua cabang langsung di atas aman tanpa ini:
            // host hasilnya = host final itu sendiri.
            val finalHost = runCatching { URL(first.finalUrl).host }.getOrNull().orEmpty()
            return listOf(
                Result(
                    confirmUrl, name, name, "Original", "",
                    scopedResultCookies(finalHost, confirmUrl, first.cookies, first.hostOnlyNames, first.cookieDomains)
                )
            )
        }
        val mime = first.contentType.substringBefore(';').trim()
        val name = parseContentDispositionFileName(first.contentDisposition)
        return listOf(Result(first.finalUrl, name, name, "Original", mime, first.cookies))
    }

    // ── Facebook ─────────────────────────────────────────────────────────
    // Dihidupkan lagi atas permintaan owner (sempat dihapus total).
    // Pelajaran iterasi lama yang dipertahankan: halaman video WAJIB diminta
    // dengan UA browser asli — UA Googlebot hanya menerima halaman redirect
    // JS lookaside (bukan file media); URL lookaside crawler + fragmen DASH
    // disaring isValidFacebookMediaUrl; cookie halaman diteruskan ke hasil
    // untuk konten terbatas. Cadangan terakhir kini Cobalt.

    /** Header browser asli untuk halaman Facebook (Googlebot = cadangan). */
    private val FB_HEADERS = mapOf(
        "User-Agent" to YT_PAGE_UA,
        "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
        "Accept-Language" to "en-US,en;q=0.9,id;q=0.8"
    )

    private val FB_HD_SRC_RE = Regex("\"hd_src\"\\s{0,64}:\\s{0,64}\"([^\"]{1,2048})\"")
    private val FB_BROWSER_HD_RE = Regex("\"browser_native_hd_url\"\\s{0,64}:\\s{0,64}\"([^\"]{1,2048})\"")
    private val FB_PLAYABLE_HD_RE = Regex("\"playable_url_quality_hd\"\\s{0,64}:\\s{0,64}\"([^\"]{1,2048})\"")
    private val FB_SD_SRC_RE = Regex("\"sd_src\"\\s{0,64}:\\s{0,64}\"([^\"]{1,2048})\"")
    private val FB_BROWSER_SD_RE = Regex("\"browser_native_sd_url\"\\s{0,64}:\\s{0,64}\"([^\"]{1,2048})\"")
    private val FB_PLAYABLE_RE = Regex("\"playable_url\"\\s{0,64}:\\s{0,64}\"([^\"]{1,2048})\"")
    private val FB_BROWSER_URL_RE = Regex("\"browser_native_url\"\\s{0,64}:\\s{0,64}\"([^\"]{1,2048})\"")
    // Plafon panjang ID Facebook (issue #2556): ID numerik nyata
    // belasan digit; tanpa plafon, v= ribuan digit menjadi nama
    // berkas mustahil. Lookahead negatif menolak ID kepanjangan
    // utuh, bukan memotongnya menjadi ID lain.
    private val FB_VIDEO_ID_JSON_RE =
        Regex("\"(?:video_id|videoID|videoId)\"\\s*:\\s*\"([0-9]{1,32})\"")
    private val FB_VIDEO_ID_ATTR_RE = Regex("data-video-id=\"([0-9]{1,32})\"")
    private val FB_OG_VIDEO_RE = Regex("<meta[^><]{1,1024}property=\"og:video[^\"]{0,64}\"[^><]{1,1024}content=\"([^\"]{1,2048})\"")
    private val FB_URL_V_RE = Regex("[?&]v=([0-9]{1,32})(?![0-9])")
    private val FB_URL_PATH_ID_RE = Regex("/(?:videos|reel)/([0-9]{1,32})(?![0-9])")
    private val FB_SHARE_ID_RE = Regex("/v/([A-Za-z0-9_-]{1,64})(?![A-Za-z0-9_-])")

    private fun extractFacebook(url: String, user: Map<String, String>): Result? {
        val options = extractAllFacebook(url, user)
        return options.firstOrNull { it.quality.contains("HD", ignoreCase = true) }
            ?: options.firstOrNull()
    }

    /** Executor tahap ekstraksi berjangkar waktu (#246): fetch pemblokir
     *  (soket) tidak patuh pembatalan coroutine, jadi withTimeoutOrNull
     *  saja tidak bisa memotong tahap yang menggantung. Tahap dijalankan
     *  di thread daemon pool ini dan ditunggu dengan batas keras; benang
     *  yang terlambat selesai sendiri (timeout soketnya terbatas) dan
     *  hasilnya dibuang. Jumlah thread berbatas maksimum 8 (#267): tahap
     *  yang menggantung tidak bisa dibunuh (cancel tidak menginterupsi
     *  soket), jadi pola cached pool (core 0 + SynchronousQueue +
     *  keepAlive 60 dtk) dipertahankan polanya tetapi diberi plafon;
     *  submit berlebih ditolak dan dianggap tahap gagal. */
    private val stageExecutor: ExecutorService by lazy {
        ThreadPoolExecutor(
            0,
            8,
            60L,
            TimeUnit.SECONDS,
            SynchronousQueue(),
            ThreadFactory { r ->
                Thread(r, "extract-stage").apply { isDaemon = true }
            }
        )
    }

    /** Jalankan [block] dengan batas tunggu [capMs]; null bila lewat. */
    private fun <T> runStageCapped(capMs: Long, block: () -> T?): T? {
        // Pool penuh (#267) = tahap gagal, bukan pengecualian ke pemanggil.
        val future = try {
            stageExecutor.submit(Callable { runCatching { block() }.getOrNull() })
        } catch (_: Exception) {
            return null
        }
        return try {
            future.get(capMs, TimeUnit.MILLISECONDS)
        } catch (_: Exception) {
            future.cancel(false)
            null
        }
    }

    private fun extractAllFacebook(url: String, user: Map<String, String>): List<Result> {
        // Tiap strategi punya jatah waktu sendiri (#246): tanpa jatah,
        // tahap pertama yang lambat menghabiskan seluruh anggaran total
        // 60 detik dan cadangan tidak pernah dicoba. Jumlah cap tahap
        // WAJIB di bawah cap total EXTRACT_TOTAL_TIMEOUT_MS (issue
        // #1525): 20+12+12+12 = 56 dtk menyisakan ±4 dtk untuk parse +
        // perakitan antar-tahap yang berjalan di luar cap tahap tetapi
        // di dalam cap total — sebelumnya 24+12+12+12 = tepat 60 dtk
        // sehingga hasil strategi terakhir yang sah di dalam cap-nya
        // sendiri bisa dibuang timeout luar. Pola cadangan yang sama
        // dengan FALLBACK_RESERVE_MS jalur YouTube (#824).
        val fbPage = runStageCapped(20_000L) {
            facebookPage(url, FB_HEADERS + user)
        } ?: HttpResult("")
        val html = fbPage.body
        val cookies = fbPage.cookies
        val fbHostOnly = fbPage.hostOnlyNames
        val fbDomains = fbPage.cookieDomains
        val videoId = parseFacebookVideoId(url, html)
        val nameId = videoId ?: FB_SHARE_ID_RE.find(url)?.groupValues?.get(1) ?: "video"
        if (html.isNotEmpty()) {
            val options = parseFacebookPage(html, nameId, cookies, fbHostOnly, fbDomains)
            if (options.isNotEmpty()) return options
        }
        // Strategi 2: halaman plugin embed — sering memuat hd_src/sd_src
        // walau halaman utama tidak.
        val pluginRes = runStageCapped(12_000L) {
            httpGetWithCookies(
                "https://www.facebook.com/plugins/video.php?href=" +
                    URLEncoder.encode(url, "UTF-8") + "&show_text=false",
                FB_HEADERS + user, PAGE_TIMEOUT_MS
            )
        }
        val plugin = pluginRes?.body.orEmpty()
        if (plugin.isNotEmpty()) {
            // Cookie halaman plugin DIGABUNG dengan cookie tahap 1
            // (#278 + perbaikannya): versi #278 memakai cookie plugin
            // sebagai PENGGANTI total, jadi satu cookie pelacak dari
            // plugin membuang seluruh cookie sesi tahap 1. Nama yang
            // dipasang plugin menang (lebih segar/spesifik halaman),
            // sisanya diisi tahap 1 lewat mergeCookiePairs.
            val pluginScope = mergeScopedCookies(
                pluginRes?.cookies.orEmpty(),
                pluginRes?.hostOnlyNames.orEmpty(),
                pluginRes?.cookieDomains.orEmpty(),
                cookies, fbHostOnly, fbDomains
            )
            val fromPlugin = parseFacebookPage(
                plugin, nameId,
                pluginScope.cookies,
                pluginScope.hostOnlyNames,
                pluginScope.cookieDomains
            )
            if (fromPlugin.isNotEmpty()) return fromPlugin
        }
        // Strategi 3: halaman embed lama — butuh ID numerik.
        if (videoId != null) {
            val embedRes = runStageCapped(12_000L) {
                httpGetWithCookies(
                    "https://www.facebook.com/video/embed?video_id=$videoId",
                    FB_HEADERS + user, PAGE_TIMEOUT_MS
                )
            }
            val embed = embedRes?.body.orEmpty()
            if (embed.isNotEmpty()) {
                // Sama seperti plugin: cookie halaman embed digabung
                // dengan cookie tahap 1, bukan menggantikannya.
                val embedScope = mergeScopedCookies(
                    embedRes?.cookies.orEmpty(),
                    embedRes?.hostOnlyNames.orEmpty(),
                    embedRes?.cookieDomains.orEmpty(),
                    cookies, fbHostOnly, fbDomains
                )
                val fromEmbed = parseFacebookPage(
                    embed, nameId,
                    embedScope.cookies,
                    embedScope.hostOnlyNames,
                    embedScope.cookieDomains
                )
                if (fromEmbed.isNotEmpty()) return fromEmbed
            }
        }
        // Strategi 4: Cobalt — tanpa header user (cookie tak boleh bocor ke
        // pihak ketiga, pola yang sama dengan Twitter).
        val cobalt = runStageCapped(12_000L) { extractFacebookViaCobalt(url) }
        return if (cobalt != null) listOf(cobalt) else emptyList()
    }

    /** Ambil halaman video Facebook. Browser asli dicoba dulu; bila kosong/
     *  gagal, fallback ke Googlebot (kadang tetap memberi URL media).
     *  Fallback bot SENGAJA tanpa header user dan hanya untuk konten
     *  publik: cookie pengguna tidak menolong video yang butuh login di
     *  jalur crawler dan tidak boleh tercampur ke sesi bot. */
    private fun facebookPage(url: String, headers: Map<String, String>): HttpResult {
        val page = httpGetWithCookies(url, headers, PAGE_TIMEOUT_MS)
        if (page != null && page.body.isNotEmpty()) {
            return page
        }
        val bot = httpGetWithCookies(url, IG_HEADERS, PAGE_TIMEOUT_MS)
        // Cookie sesi BOT tidak diteruskan (#279): cookie itu bukan
        // cookie halaman watch, jadi tidak boleh menempel ke Result
        // seolah cookie sesi pengguna. URL media dari tampilan crawler
        // adalah URL publik bertanda tangan yang tidak membutuhkannya.
        if (bot != null) return HttpResult(bot.body, "", emptySet())
        return HttpResult("")
    }

    /** ID video numerik dari URL (watch?v=, /videos/<id>, /reel/<id>) atau
     *  dari JSON/atribut/og halaman. Null bila tidak ditemukan. Murni. */
    internal fun parseFacebookVideoId(url: String, html: String): String? {
        // ID path (/videos/<id>, /reel/<id>) menang atas query dan
        // hanya dicari di path; v= hanya parameter query persis
        // (issue #2475) — nilai parameter lain tak boleh menyamar.
        val (_, path, query) = urlHostPathQuery(url)
        FB_URL_PATH_ID_RE.find(path)?.groupValues?.get(1)?.let { return it }
        queryParamValue(query, "v")
            ?.takeIf {
                it.isNotEmpty() && it.length <= 32 && it.all { c -> c.isDigit() }
            }
            ?.let { return it }
        FB_VIDEO_ID_JSON_RE.find(html)?.groupValues?.get(1)?.let { return it }
        FB_VIDEO_ID_ATTR_RE.find(html)?.groupValues?.get(1)?.let { return it }
        FB_OG_VIDEO_RE.find(html)?.groupValues?.get(1)?.let { og ->
            FB_URL_V_RE.find(og)?.groupValues?.get(1)?.let { return it }
        }
        return null
    }

    /** Parse halaman Facebook menjadi opsi unduhan (HD dulu, lalu SD).
     *  Murni agar bisa di-unit-test. */
    internal fun parseFacebookPage(
        html: String,
        videoId: String,
        cookies: String,
        hostOnlyNames: Set<String> = emptySet(),
        cookieDomains: Map<String, String> = emptyMap()
    ): List<Result> {
        if (html.length < 200) return emptyList()
        val found = linkedMapOf<String, String>()
        val candidates = listOf(
            FB_HD_SRC_RE to "HD",
            FB_BROWSER_HD_RE to "HD",
            FB_PLAYABLE_HD_RE to "HD",
            FB_SD_SRC_RE to "SD",
            FB_BROWSER_SD_RE to "SD",
            FB_PLAYABLE_RE to "SD",
            FB_BROWSER_URL_RE to ""
        )
        // Entri invalid ikut menagih plafon pemeriksaan
        // (issue #2702, pola #2640): tanpa itu halaman penuh
        // pola hd_src tak sah dipindai utuh tujuh kali.
        var examined = 0
        for ((regex, label) in candidates) {
            for (m in regex.findAll(html)) {
                if (found.size >= MAX_EXTRACT_CANDIDATES) break
                if (extractCandidateCapReached(examined)) break
                examined++
                val mediaUrl = unescapeFb(m.groupValues[1])
                if (isValidFacebookMediaUrl(mediaUrl) && mediaUrl.length in 20..2000) {
                    found.putIfAbsent(mediaUrl, label)
                }
            }
            // Henti-dini HD (issue #1439): HD adalah pilihan pertama
            // pemanggil — begitu satu URL HD sah terkumpul dari lintasan
            // HD, sisa lintasan (dan pindai .mp4 di bawah) tak mengubah
            // pilihan itu, jadi halaman utuh tak dipindai 7x percuma.
            // Urutan kandidat HD-dulu menjaga firstOrNull{HD} identik.
            if (label == "HD" && found.values.any { it == "HD" }) break
            if (extractCandidateCapReached(examined)) break
        }
        // Cadangan: URL mp4 langsung yang diapit tanda kutip di halaman.
        // Hanya bila belum ada HD — temuan HD dari sini pun tak akan
        // menggeser HD regex yang sudah terkumpul lebih dulu.
        // (#1635) URL dari pindai mentah ini tak membawa cookie sesi:
        // sumbernya HTML mentah, bukan field media terstruktur situs —
        // cookie sesi pengguna tak boleh terkirim ke host sebarang yang
        // tertanam di halaman (iklan/komentar). URL yang sudah lebih
        // dulu ditemukan lewat regex terstruktur tetap ber-cookie.
        val genericUrls = mutableSetOf<String>()
        if (found.values.none { it == "HD" }) {
            extractFacebookMp4Urls(html).forEach { mediaUrl ->
                val q = if (mediaUrl.contains("quality=hd") || mediaUrl.contains("_hd")) "HD" else "SD"
                if (found.putIfAbsent(mediaUrl, q) == null) genericUrls.add(mediaUrl)
            }
        }
        // Nama berkas memuat label kualitas + penomoran tabrakan
        // (issue #1523): dulu SEMUA opsi bernama persis sama
        // "Facebook_<id>.mp4" walau kualitasnya berbeda, sehingga
        // unduhan multi-opsi dari video yang sama tak terbedakan.
        // Tag dari qualityFileTag (label "" -> tanpa akhiran, persis
        // nama lama); nama yang masih sama dalam daftar ini diberi
        // nomor -2/-3 oleh numberFileNameCollisions (pola #1491).
        // Hasil akhir terplafon sebelum penamaan/cookie per hasil
        // dibangun (issue #2470).
        val cappedFound = found.entries.take(MAX_EXTRACT_RESULTS)
        val baseNames = cappedFound.map { (_, quality) ->
            val tag = qualityFileTag(quality)
            if (tag.isEmpty()) "Facebook_$videoId.mp4" else "Facebook_${videoId}_$tag.mp4"
        }
        val names = numberFileNameCollisions(baseNames)
        return cappedFound.mapIndexed { i, (mediaUrl, quality) ->
            // Cookie sesi hanya untuk hasil terstruktur (#1635) dan
            // hanya bila host hasil satu domain teregistrasi dengan
            // halaman (#1928, pola #1871).
            Result(mediaUrl, names[i], "Facebook $videoId", quality, MIME_MP4, if (mediaUrl in genericUrls) "" else scopedResultCookies("www.facebook.com", mediaUrl, cookies, hostOnlyNames, cookieDomains))
        }
    }

    /** Pindai URL mp4 yang diapit tanda kutip di halaman (menangani escape
     *  JSON \/); dedup dilakukan pemanggil. */
    private fun extractFacebookMp4Urls(html: String): List<String> {
        val out = mutableListOf<String>()
        var idx = html.indexOf(".mp4")
        var guard = 0
        while (idx >= 0 && guard++ < 100) {
            // Batasi jendela mentah di kedua sisi .mp4 (issue #361):
            // tanpa batas, tiap .mp4 dalam teks panjang tanpa kutip
            // memindai ulang wilayah yang sama sampai awal/akhir dokumen
            // (kuadratik). URL ter-decode maksimum 2000 karakter dan satu
            // karakter hasil escape JSON terpanjang memakai 6 karakter
            // mentah, jadi 12.000 per sisi adalah plafon yang aman.
            val maxRawSide = 12_000
            val startLimit = maxOf(0, idx - maxRawSide)
            var start = idx
            while (start > startLimit && html[start - 1] != '"') start--
            if (start == 0 || html[start - 1] != '"') {
                idx = html.indexOf(".mp4", idx + 4)
                continue
            }
            var end = idx + 4
            val endLimit = minOf(html.length, end + maxRawSide)
            while (end < endLimit && html[end] != '"') end++
            if (end < html.length && html[end] == '"' && end > idx + 4) {
                val mediaUrl = unescapeFb(html.substring(start, end))
                if (isValidFacebookMediaUrl(mediaUrl) && mediaUrl.contains(".mp4") &&
                    mediaUrl.length in 20..2000
                ) {
                    out.add(mediaUrl)
                }
            }
            idx = html.indexOf(".mp4", idx + 4)
            if (out.size >= 8) break
        }
        return out
    }

    /** URL media Facebook yang masih bisa diunduh. Redirect JS lookaside
     *  crawler dan fragmen DASH (BaseURL/SegmentBase) bukan file media —
     *  buang. Murni. */
    internal fun isValidFacebookMediaUrl(url: String): Boolean {
        if (!url.startsWith("http") || url.length > 2000) return false
        // Host literal berbahaya (loopback/metadata) ditolak seperti URL
        // hasil ekstrak lain (issue #1559): halaman yang dimanipulasi tak
        // boleh mengarahkan unduhan ke server lokal pengguna.
        if (!isExtractRedirectAllowed(url)) return false
        // Hasil dekode unescapeFb bisa memuat karakter hasil escape yang
        // tidak sah di URL sungguhan (issue #351): tanda kutip dari
        // u0022 serta karakter kontrol dari u0000-u001F/u007F. Validator
        // lama hanya menangkap "<"; URL berkutip/kontrol lolos lalu
        // gagal dipakai engine tanpa penjelasan.
        if (url.any { it == '"' || it.code < 0x20 || it.code == 0x7F }) return false
        if (url.contains("/lookaside/crawler/")) return false
        if (url.contains("\\u") || url.contains("<") ||
            url.contains("BaseURL") || url.contains("SegmentBase")
        ) {
            return false
        }
        return true
    }

    /** URL media di JSON Facebook memakai escape JSON (\/, \u0026, \x26,
     *  dst) — unescape. Murni. */
    // SATU pola gabungan untuk semua bentuk escape (#323): lintasan
    // terpisah per bentuk memindai ulang hasil dekode lintasan
    // sebelumnya, jadi \\u005c (backslash hasil dekode) + 'x26'
    // sesudahnya ter-dekode lagi menjadi '&' (dekode ganda), sementara
    // \\u005cu0026 berhenti sebagai literal — asimetris. Satu
    // lintasan Regex.replace tidak pernah memindai keluaran sendiri.
    private val FB_ESCAPE_RE = Regex(
        """\\u([0-9a-fA-F]{4})|\\x([0-9a-fA-F]{2})|\\/|&amp;"""
    )

    internal fun unescapeFb(s: String): String {
        // Dekode umum escape heksadesimal JSON (\u(4 digit hex), huruf hex bebas
        // besar/kecil) dan \x 2-digit hex (#283): daftar replace literal lama
        // hanya mengenal beberapa kode terpilih dalam satu ejaan huruf,
        // jadi URL sah bervarian \u002f / \u003D / \u003a tidak
        // ter-dekode lalu ditolak isValidFacebookMediaUrl sebagai URL
        // rusak. Satu lintasan regex: hasil dekode tidak dipindai ulang.
        return FB_ESCAPE_RE.replace(s) { m ->
            when {
                m.groupValues[1].isNotEmpty() ->
                    m.groupValues[1].toInt(16).toChar().toString()
                m.groupValues[2].isNotEmpty() ->
                    m.groupValues[2].toInt(16).toChar().toString()
                m.value == "&amp;" -> "&"
                else -> "/"
            }
        }
    }

    /** Cadangan Cobalt untuk Facebook: API yang sama dengan cadangan
     *  YouTube; body dibangun via JSONObject agar aman dari karakter
     *  khusus di URL. */
    private fun extractFacebookViaCobalt(url: String): Result? {
        val body = JSONObject()
            .put("url", url)
            .put("filenameStyle", "pretty")
            .put("downloadMode", "auto")
            .toString()
        for (instance in COBALT_INSTANCES) {
            val resp = httpPostJson(
                "$instance/", body,
                mapOf("User-Agent" to API_UA, "Accept" to "application/json"),
                timeoutMs = 15000
            ) ?: continue
            val result = runCatching {
                val obj = parseJsonObjectOrNull(resp) ?: return@runCatching null
                val status = obj.optString("status", "")
                val mediaUrl = obj.optString("url", "")
                if (status.isNotEmpty() && isExtractRedirectAllowed(mediaUrl)) {
                    // Sama seperti jalur Cobalt YouTube (issue #1565).
                    val fileName = sanitizeFileName(obj.optString("filename", "Facebook.mp4"))
                    Result(mediaUrl, fileName, "Facebook", "Auto", MIME_MP4)
                } else {
                    null
                }
            }.getOrNull()
            if (result != null) return result
        }
        return null
    }

    // ── HTTP ─────────────────────────────────────────────────────────────

    data class HttpResult(
        val body: String,
        val cookies: String = "",
        // Nama cookie host-only di dalam [cookies] (issue #2239):
        // nama yang dipasang TANPA atribut Domain oleh host final
        // rantai ini — dipakai pemanggil (scopedResultCookies) untuk
        // mencopotnya bila URL hasil beda host dengan halaman.
        val hostOnlyNames: Set<String> = emptySet(),
        val cookieDomains: Map<String, String> = emptyMap()
    )

    /** Batas max body response (16 MB) supaya redirect ke HTML raksasa tidak OOM. */
    private const val MAX_RESPONSE_BYTES = 16L * 1024 * 1024

    /** Baca body response terbatas ukuran DAN deadline total
     *  rantai (issue #2637): readTimeout disusutkan ke sisa
     *  anggaran agar satu read memblokir pun tak melewatinya,
     *  dan readBounded menilai deadline sebelum tiap read
     *  agar slow-drip berhenti di anggaran. */
    private fun readBodyLimited(
        conn: HttpURLConnection,
        deadlineElapsedMs: Long
    ): String {
        val remainingMs = deadlineElapsedMs -
            android.os.SystemClock.elapsedRealtime()
        if (remainingMs <= 0L) return ""
        conn.readTimeout = remainingMs.coerceIn(1L, Int.MAX_VALUE.toLong()).toInt()
        return readBounded(
            conn.inputStream, MAX_RESPONSE_BYTES.toInt(),
            System.nanoTime() + remainingMs * 1_000_000L
        )
    }

    /** Redirect manual ekstraktor: HttpURLConnection mengirim ulang header Cookie/
     *  Authorization ke host redirect bila instanceFollowRedirects=true, jadi
     *  cookie user bisa bocor lintas origin. Ikuti pola jalur unduh utama
     *  (openAuthenticatedConnection): redirect manual + buang kredensial saat
     *  host berubah. */
    /** Redirect ekstraktor hanya boleh ke http(s) dan bukan host literal
     *  berbahaya (loopback/metadata), selaras `redirectTarget` jalur unduh
     *  utama. Tanpa ini fetch halaman bisa dibelokkan ke server lokal sendiri
     *  atau skema aneh. Murni agar bisa di-unit-test. Sejak issue #1559
     *  fungsi ini juga menjadi gerbang URL HASIL ekstrak dari respons API
     *  perantara/halaman pihak ketiga sebelum URL itu menjadi opsi unduhan
     *  (bukan hanya target redirect). */
    internal fun isExtractRedirectAllowed(target: String): Boolean {
        return try {
            val u = URL(target)
            val scheme = u.protocol.lowercase(Locale.ROOT)
            if (scheme != "http" && scheme != "https") return false
            // Userinfo ditolak (issue #2646): URL hasil/redirect
            // pihak ketiga ber-userinfo akan tersimpan sebagai
            // item.url tak terenkripsi, tampil di UI/log, dan
            // dikirim sebagai Basic auth oleh stack HTTP.
            if (u.userInfo != null) return false
            !com.tasirin.httpdownloadmanager.download.isBlockedRedirectHost(u.host.orEmpty())
        } catch (_: Exception) { false }
    }

    private fun isExtractSameHost(from: String, to: String): Boolean {
        return try {
            URL(from).host.equals(URL(to).host, ignoreCase = true)
        } catch (_: Exception) { false }
    }

    /** Redirect yang menurunkan skema https -> http (issue #1924):
     *  kredensial + body POST yang aman di hop https menjadi plaintext
     *  di hop http — selaras `isSameOrigin` engine yang membandingkan
     *  `protocol` juga. Murni agar bisa di-unit-test. */
    internal fun isExtractSchemeDowngrade(from: String, to: String): Boolean {
        return try {
            URL(from).protocol.equals("https", ignoreCase = true) &&
                URL(to).protocol.equals("http", ignoreCase = true)
        } catch (_: Exception) { false }
    }

    /** Kredensial ekstraktor wajib dibuang saat redirect pindah host,
     *  menurunkan skema https -> http (issue #1924), atau pindah port
     *  efektif (issue #2600: layanan port lain belum tentu operator
     *  yang sama). Murni agar bisa di-unit-test. */
    internal fun redirectDropsExtractCredentials(from: String, to: String): Boolean {
        if (!isExtractSameHost(from, to) || isExtractSchemeDowngrade(from, to)) return true
        return runCatching {
            val a = URL(from)
            val b = URL(to)
            val pa = if (a.port > 0) a.port else a.defaultPort
            val pb = if (b.port > 0) b.port else b.defaultPort
            pa != pb
        }.getOrDefault(true)
    }

    /** Header hop PERTAMA tak boleh membawa kredensial bila URL awal
     *  berskema http (issue #1964): #1924 hanya menutup redirect
     *  https -> http, tetapi URL awal yang ditempel user sudah http
     *  membuat Cookie/Authorization user terkirim plaintext pada GET
     *  pertama — pengamat jaringan bisa menyadap sesi itu. Port
     *  non-standar juga membuang kredensial (issue #2600). URL https
     *  berport standar (atau yang tak terbaca skemanya) memakai
     *  header apa adanya. Murni agar bisa di-unit-test. */
    internal fun initialExtractHeaders(urlStr: String, headers: Map<String, String>): Map<String, String> {
        val scheme = runCatching { URL(urlStr).protocol }.getOrNull().orEmpty()
        return if (scheme.equals("http", ignoreCase = true) || hasNonstandardPort(urlStr)) {
            stripExtractCredentials(headers)
        } else {
            headers
        }
    }

    /** Redirect yang membuang method POST + payload (issue #1901): 301/302/
     *  303 selalu (semantiknya memang begitu), 307/308 hanya bila lintas-host
     *  — body POST youtubei berisi `visitorData` + `videoId` dan header
     *  `X-Goog-Visitor-Id` tak boleh ditulis ulang ke host yang dipilih
     *  server redirect. Redirect 307/308 ke host yang SAMA tetap POST
     *  (pengalihan internal sah, mis. di dalam youtube.com). Issue #1924:
     *  307/308 juga membuang payload bila skema turun https -> http walau
     *  host sama — body itu akan terkirim plaintext. Issue #2638:
     *  pindah port efektif juga membuang payload, selaras header
     *  kredensial — layanan port lain belum tentu operator sama,
     *  dan body memuat visitorData/URL yang sama sensitifnya.
     *  Murni agar bisa di-unit-test. */
    internal fun redirectDropsPostPayload(
        code: Int,
        crossHost: Boolean,
        schemeDowngrade: Boolean = false,
        portChanged: Boolean = false
    ): Boolean {
        return code == 301 || code == 302 || code == 303 ||
            ((crossHost || schemeDowngrade || portChanged) &&
                (code == 307 || code == 308))
    }

    /** Port efektif berubah antar-hop (issue #2638)? Tak
     *  ter-parse = berubah (fail-closed). Murni. */
    internal fun extractPortChanged(from: String, to: String): Boolean =
        runCatching {
            val a = URL(from)
            val b = URL(to)
            extractEffectivePort(a.protocol, a.port) !=
                extractEffectivePort(b.protocol, b.port)
        }.getOrDefault(true)

    /** Entri jar boleh dikirim ke hop berskema [targetScheme] (issue #1924):
     *  cookie yang dipasang lewat https tak boleh turun ke http polos —
     *  `cookieJarVisible` hanya membandingkan host, tanpa skema. Murni agar
     *  bisa di-unit-test. */
    internal fun isJarEntrySendable(secure: Boolean, targetScheme: String): Boolean {
        return !secure || !targetScheme.equals("http", ignoreCase = true)
    }

    /** Port efektif hop (issue #2636): port eksplisit, atau
     *  bawaan skema; -1 bila skema tak dikenal. Murni. */
    internal fun extractEffectivePort(scheme: String, explicitPort: Int): Int =
        if (explicitPort > 0) explicitPort else when {
            scheme.equals("https", ignoreCase = true) -> 443
            scheme.equals("http", ignoreCase = true) -> 80
            else -> -1
        }

    /** Entri jar hanya ke port efektif yang sama dengan hop
     *  pemasangnya (issue #2636, model ancaman port lain =
     *  operator lain): pengecualian hanya pasangan port bawaan
     *  kedua skema (upgrade http:80 -> https:443 tetap sah,
     *  downgrade tetap ditolak isJarEntrySendable). Murni;
     *  ekspektasi dibuktikan port Python 1:1. */
    internal fun isJarEntryPortSendable(
        originScheme: String,
        originPort: Int,
        targetScheme: String,
        targetPort: Int
    ): Boolean {
        val origin = extractEffectivePort(originScheme, originPort)
        val target = extractEffectivePort(targetScheme, targetPort)
        if (origin <= 0 || target <= 0) return false
        if (origin == target) return true
        return origin == extractEffectivePort(originScheme, -1) &&
            target == extractEffectivePort(targetScheme, -1)
    }

    /** URL https berport standar (issue #2636): cookie halaman
     *  hanya menempel ke Result/probe seperti ini — http dan
     *  port non-standar belum tentu operator yang sama. Murni. */
    internal fun isStandardHttpsUrl(url: String): Boolean = runCatching {
        val u = URL(url)
        u.protocol.equals("https", ignoreCase = true) &&
            extractEffectivePort(u.protocol, u.port) == 443
    }.getOrDefault(false)

    /** Penghapusan cookie jar (Max-Age=0 / nilai kosong) wajib lolos
     *  gerbang yang sama dengan penanaman (issue #2292): Domain harus
     *  dapat diterima dari host pengirim, dan entri Secure tak boleh
     *  dihapus hop http polos. Tanpa ini host redirect asing bisa
     *  menghapus cookie sesi host lain. Murni. */
    internal fun isExtractCookieDeleteAllowed(
        currentHost: String,
        parsedDomain: String?,
        existingSecure: Boolean,
        currentScheme: String
    ): Boolean {
        if (parsedDomain != null &&
            !isDownloadCookieDomainAcceptable(currentHost, parsedDomain)
        ) return false
        if (existingSecure && currentScheme.equals("http", ignoreCase = true)) {
            return false
        }
        return true
    }

    /** Penanaman/penimpaan cookie jar dari hop ini (issue #2293):
     *  entri Secure yang sudah ada tak boleh ditimpa hop http polos
     *  (session fixation), atribut Secure tak diterima dari http,
     *  dan awalan __Secure-/__Host- ditegakkan (Secure+https;
     *  __Host- juga host-only + Path=/). Murni. */
    internal fun isExtractCookieStoreAllowed(
        name: String,
        parsedDomain: String?,
        parsedPath: String?,
        parsedSecure: Boolean,
        existingSecure: Boolean,
        currentScheme: String
    ): Boolean {
        val https = currentScheme.equals("https", ignoreCase = true)
        if (existingSecure && !https) return false
        if (parsedSecure && !https) return false
        val lower = name.lowercase(Locale.ROOT)
        if (lower.startsWith("__secure-") && !(parsedSecure && https)) return false
        if (lower.startsWith("__host-") &&
            !(parsedSecure && https && parsedDomain == null && parsedPath == "/")
        ) return false
        return true
    }

    /** Hasil parse satu baris `Set-Cookie` (issue #2239): nama + nilai
     *  + atribut `Domain`/`Path`/`Secure`/`Max-Age` yang selama ini
     *  diabaikan (parse lama hanya `substringBefore(';')`). `domain`
     *  null = tanpa atribut Domain → host-only (RFC 6265 §5.4);
     *  `Domain=` kosong pun null (RFC 6265 §5.2.3: atribut kosong
     *  diabaikan). `path` null = tanpa atribut Path, atau Path tak
     *  berawalan `/` → default "/". `delete` = nilai kosong atau
     *  Max-Age=0 — dulu `raw.contains("max-age=0")` mentah, kini
     *  hanya atribut Max-Age yang dinilai (substring itu di dalam
     *  nilai cookie tak lagi menghapus). Baris malformed (tanpa
     *  '=') → null. Murni agar bisa di-unit-test. */
    /** Karakter token nama cookie RFC 6265 (issue #3004). */
    private val COOKIE_NAME_TOKEN_CHARS: Set<Char> =
        ("!#$%&'*+-.^_`|~" +
            "0123456789" +
            "abcdefghijklmnopqrstuvwxyz" +
            "ABCDEFGHIJKLMNOPQRSTUVWXYZ").toSet()

    internal data class ExtractSetCookie(
        val name: String,
        val value: String,
        val domain: String?,
        val path: String?,
        val secure: Boolean,
        val delete: Boolean
    )

    /** Atribut `Expires` sudah lewat (issue #2369)? Tiga format
     *  tanggal cookie RFC 6265 dicoba; tak ter-parse = false
     *  (atribut diabaikan, perilaku lama). Murni kecuali jam. */
    internal fun isCookieExpiresPast(
        value: String,
        nowMillis: Long = System.currentTimeMillis()
    ): Boolean {
        for (pattern in listOf(
            "EEE, dd MMM yyyy HH:mm:ss zzz",
            "EEEE, dd-MMM-yy HH:mm:ss zzz",
            "EEE MMM d HH:mm:ss yyyy"
        )) {
            val parsed = runCatching {
                SimpleDateFormat(pattern, Locale.US).apply {
                    isLenient = false
                    timeZone = TimeZone.getTimeZone("GMT")
                }.parse(value.trim())
            }.getOrNull() ?: continue
            return parsed.time <= nowMillis
        }
        return false
    }

    internal fun parseExtractSetCookie(raw: String): ExtractSetCookie? {
        val eq = raw.indexOf('=')
        if (eq <= 0) return null
        val name = raw.substring(0, eq).trim()
        // Nama wajib token RFC 6265 (issue #3004): nama
        // ber-spasi/pemisah hasil parse miring tak boleh
        // dirangkai ulang ke header Cookie.
        if (name.isEmpty() || !name.all { it in COOKIE_NAME_TOKEN_CHARS }) {
            return null
        }
        // Nilai berkutip boleh memuat ';' (issue #3004):
        // pasangan pertama berakhir di kutip penutupnya,
        // bukan di ';' pertama di dalam nilai.
        val rest = raw.substring(eq + 1)
        val stripped = rest.trimStart(' ', '\t')
        val value: String
        val attrText: String
        if (stripped.startsWith('"')) {
            var close = -1
            var escaped = false
            for (i in 1 until stripped.length) {
                val c = stripped[i]
                if (escaped) {
                    escaped = false
                } else if (c == '\\') {
                    escaped = true
                } else if (c == '"') {
                    close = i
                    break
                }
            }
            if (close >= 0) {
                value = stripped.substring(0, close + 1)
                attrText = stripped.substring(close + 1)
            } else {
                value = stripped.substringBefore(';').trim()
                attrText = ";" + stripped.substringAfter(';', "")
            }
        } else {
            value = rest.substringBefore(';').trim()
            attrText = ";" + rest.substringAfter(';', "")
        }
        var domain: String? = null
        var path: String? = null
        var secure = false
        var maxAge: Long? = null
        var expiresPast = false
        for (attr in attrText.split(';')) {
            val a = attr.trim()
            if (a.isEmpty()) continue
            val aEq = a.indexOf('=')
            val aName = (if (aEq >= 0) a.substring(0, aEq) else a)
                .trim().lowercase(Locale.ROOT)
            val aValue = if (aEq >= 0) a.substring(aEq + 1).trim() else ""
            when (aName) {
                "domain" -> domain = aValue.lowercase(Locale.ROOT)
                    .trimStart('.').trimEnd('.').takeIf { it.isNotEmpty() }
                "path" -> path = aValue.takeIf { it.startsWith("/") }
                "secure" -> secure = true
                // Max-Age <= 0 = hapus segera (RFC 6265); negatif
                // dulu lolos dan cookie kedaluwarsa tetap disimpan.
                "max-age" -> aValue.toLongOrNull()?.let { maxAge = it }
                "expires" -> expiresPast = isCookieExpiresPast(aValue)
            }
        }
        // Max-Age mengalahkan Expires bila keduanya ada (RFC 6265).
        val delete = value.isEmpty() || value == "\"\"" ||
            if (maxAge != null) maxAge!! <= 0 else expiresPast
        return ExtractSetCookie(name, value, domain, path, secure, delete)
    }

    /** Entri jar ekstraktor boleh dikirim ke hop [targetHost]/
     *  [targetPath] (issue #2239, pola jar engine #2137): cookie
     *  host-only (tanpa atribut `Domain`) hanya ke host persis
     *  pemasangnya (RFC 6265 §5.4) — bukan ke subdomain satu domain
     *  teregistrasi seperti cookie ber-`Domain`, yang tetap memakai
     *  [cookieJarVisible]. `Path` dicocokkan batas segmen RFC 6265
     *  §5.1.4 lewat [cookiePathMatches] (pola #2084): `Path=/admin`
     *  tak ikut ke `/other` maupun `/application`. Murni agar bisa
     *  di-unit-test. */
    internal fun isExtractJarEntryVisible(
        hostOnly: Boolean,
        setHost: String,
        targetHost: String,
        cookiePath: String,
        targetPath: String
    ): Boolean {
        val visible = if (hostOnly) {
            val s = setHost.trim().lowercase(Locale.ROOT).trimEnd('.')
            val t = targetHost.trim().lowercase(Locale.ROOT).trimEnd('.')
            s.isNotEmpty() && s == t
        } else {
            // setHost di sini adalah Domain efektif entri jar:
            // wajib domain-match, bukan sekadar satu registrable
            // (issue #2268).
            cookieDomainMatches(setHost, targetHost)
        }
        if (!visible) return false
        return cookiePathMatches(targetPath.ifEmpty { "/" }, cookiePath.ifEmpty { "/" })
    }

    /** Kunci jar cookie (issue #2711): nama + domain efektif
     *  + Path — cookie nama+domain sama dengan Path berbeda
     *  hidup berdampingan (RFC 6265), tak saling menimpa.
     *  Murni; dibuktikan port Python 1:1. */
    internal fun extractJarKey(
        name: String,
        effectiveDomain: String,
        path: String?
    ): Triple<String, String, String> =
        Triple(name, effectiveDomain, path ?: "/")

    /** Default-path RFC 6265 §5.1.4 dari path permintaan
     *  (issue #2842, murni). */
    internal fun cookieDefaultPath(requestPath: String): String {
        if (!requestPath.startsWith("/") ||
            requestPath.count { it == '/' } <= 1
        ) return "/"
        return requestPath.substringBeforeLast('/')
    }

    /** Path efektif cookie jar (issue #3005, murni): Path
     *  eksplisit apa adanya; tanpa atribut Path memakai
     *  default-path RFC 6265 dari path permintaan, bukan
     *  "/" yang mengirim cookie endpoint sempit ke semua
     *  path host yang sama. */
    internal fun effectiveExtractCookiePath(
        parsedPath: String?,
        requestPath: String
    ): String = parsedPath ?: cookieDefaultPath(requestPath)

    /** Kunci jar yang wajib ikut terhapus oleh Set-Cookie
     *  penghapus (issue #2842): identitas cookie adalah
     *  nama+domain+Path, jadi penghapus ber-Path eksplisit
     *  hanya membuang Path itu — cookie sah nama sama di
     *  Path lain tetap hidup. Penghapus tanpa Path membuang
     *  entri "/" warisan bentuk simpan lama dan
     *  entri default-path permintaannya, bukan semua Path
     *  seperti perbaikan #2772 yang terlalu lebar.
     *  Murni; ekspektasi dibuktikan port Python 1:1. */
    internal fun extractJarDeleteKeys(
        keys: Collection<Triple<String, String, String>>,
        name: String,
        effectiveDomain: String,
        path: String?,
        requestPath: String
    ): List<Triple<String, String, String>> {
        val allowedPaths = if (path != null) {
            setOf(path)
        } else {
            setOf("/", cookieDefaultPath(requestPath))
        }
        return keys.filter {
            it.first == name && it.second == effectiveDomain &&
                it.third in allowedPaths
        }.distinct()
    }

    /** Visibilitas cookie untuk HASIL ekstraksi (issue #2711):
     *  path halaman final tak menyaring — cookie ber-Path
     *  media (mis. /download) yang dipasang halaman /watch
     *  justru dibutuhkan URL unduhan di path itu; scoping
     *  host tetap berlaku. Murni. */
    internal fun isExtractJarEntryVisibleForResult(
        hostOnly: Boolean,
        setHost: String,
        targetHost: String
    ): Boolean = isExtractJarEntryVisible(
        hostOnly, setHost, targetHost, "/", "/"
    )

    /** Kredensial tontonan WebExtract (Cookie + Referer) hanya boleh
     *  dikirim bila host video SAMA PERSIS dengan host situs tontonan
     *  (issue #1651): cookie WebView (termasuk HttpOnly seperti
     *  `cf_clearance`, yang JS halaman sendiri tak bisa baca) sebelumnya
     *  diteruskan aplikasi ke host video mana pun yang dinominasikan DOM
     *  halaman — penyerang yang menguasai halaman tontonan bisa me-replay
     *  sesi itu ke situs tontonan. Subdomain/CDN pihak ketiga SENGAJA tak
     *  diloloskan (berbeda dengan `cookieJarVisible` yang mengizinkan
     *  satu domain teregistrasi): bila itu memutus ekstraksi CDN sah,
     *  pemilik yang memutuskan daftar host yang diizinkan, bukan
     *  perbaikan ini. Murni agar bisa di-unit-test. */
    internal fun watchCredentialsAllowed(videoUrl: String, watchUrl: String): Boolean {
        // Skema/port video dinilai juga (issue #2700): host sama
        // saja tak cukup — cookie tak boleh menempel ke URL http
        // polos atau layanan port non-standar sehost. Sisi situs
        // tontonan dinilai sama (issue #2777): cookie yang
        // dipanen dari layanan https port non-standar tak boleh
        // ditempel ke layanan port standar sehost, operatornya
        // bisa berbeda.
        return isExtractSameHost(videoUrl, watchUrl) &&
            isStandardHttpsUrl(videoUrl) && isStandardHttpsUrl(watchUrl)
    }

    /** Nama header yang berbau kredensial (issue #1564): tiga nama pasti
     *  lama + pola nonstandar yang ditempel pengguna lewat parseUserHeaders
     *  (X-Api-Key, X-Auth-Token, dst). Header standar yang dibutuhkan
     *  fetch/cek hotlink dikecualikan lebih dulu agar tak ikut terbuang
     *  hanya karena namanya kebetulan memuat pola. Murni. */
    internal fun isExtractCredentialHeader(name: String): Boolean {
        val n = name.lowercase(Locale.ROOT)
        if (n in EXTRACT_HEADER_KEEP) return false
        if (n == "cookie" || n == "authorization" || n == "proxy-authorization") return true
        return EXTRACT_CREDENTIAL_HEADER_PARTS.any { n.contains(it) }
    }

    private val EXTRACT_HEADER_KEEP = setOf(
        "user-agent", "accept", "accept-language", "accept-encoding", "range", "referer"
    )
    // cookie/credential/signature/bearer menutup ejaan nonstandar
    // Cookie2/Cookies/X-Cookie/Set-Cookie/Bearer/X-Credential/
    // X-Signature yang lolos daftar lama (issue #2639).
    private val EXTRACT_CREDENTIAL_HEADER_PARTS = listOf(
        "key", "token", "auth", "secret", "session", "password", "visitor",
        "cookie", "credential", "signature", "bearer"
    )

    // internal agar bisa di-unit-test (issue #1564).
    internal fun stripExtractCredentials(headers: Map<String, String>): Map<String, String> {
        var out = headers.filterKeys { k -> !isExtractCredentialHeader(k) }
        // Referer lintas-host: turunkan ke origin saja (seperti browser
        // strict-origin-when-cross-origin) — URL watch penuh tak bocor ke
        // pihak ketiga, tapi cek hotlink berbasis origin/host tetap lolos.
        val refKey = out.keys.firstOrNull { it.equals("Referer", ignoreCase = true) }
        if (refKey != null) {
            val origin = refKey.let { out[it] }?.let { refererOrigin(it) }
            out = out.filterKeys { !it.equals("Referer", ignoreCase = true) }
            if (origin != null) out = out + (refKey to "$origin/")
        }
        return out
    }

    /** Origin (skema://host[:port]) dari nilai Referer; null bila bukan
     *  http(s) valid. Murni agar bisa di-unit-test. */
    internal fun refererOrigin(ref: String): String? = runCatching {
        val u = URL(ref.trim())
        if (u.protocol != "http" && u.protocol != "https") return null
        val port = if (u.port > 0 && u.port != u.defaultPort) ":${u.port}" else ""
        "${u.protocol}://${u.host}$port"
    }.getOrNull()

    private fun httpGetWithCookies(urlStr: String, headers: Map<String, String> = emptyMap(), timeoutMs: Int = 15000, race: FallbackRaceControl? = null, chainBudgetMs: Long? = null): HttpResult? {
        var current = urlStr
        // Hop pertama http polos tak boleh membawa kredensial user
        // (issue #1964): URL awal http yang ditempel user membuat
        // Cookie/Authorization terkirim plaintext sebelum redirect
        // mana pun sempat membuangnya.
        var activeHeaders = initialExtractHeaders(urlStr, headers)
        // Jar per (nama, host pemasang) -> (nilai, host pemasang),
        // diakumulasi TIAP hop (#280, pola fetchDrive #239): versi
        // lama hanya membaca Set-Cookie respons akhir, jadi cookie
        // sesi yang dipasang hop redirect perantara hilang dari
        // hasil. Kunci memuat host (#321): nama generik yang sama
        // (mis. session) dari host kedua tidak boleh menimpa milik
        // host pertama beserta tag hostnya.
        val cookieJar = LinkedHashMap<Triple<String, String, String>, Pair<String, String>>()
        // Kunci jar yang dipasang lewat https (issue #1924): cookie sesi
        // dari hop https tak boleh dikirim ulang lewat http polos.
        val secureJarKeys = mutableSetOf<Triple<String, String, String>>()
        // Kunci jar yang dipasang TANPA atribut Domain (issue
        // #2239): host-only, hanya ke host persis pemasangnya.
        val hostOnlyJarKeys = mutableSetOf<Triple<String, String, String>>()
        // Path tiap entri jar (issue #2239): tanpa atribut Path
        // berarti "/" (pola acceptedResponseCookies engine).
        val jarPaths = mutableMapOf<Triple<String, String, String>, String>()
        // Asal (skema, port eksplisit) tiap entri jar (issue
        // #2636): cookie tak menyeberang ke port efektif lain.
        val jarOrigins = mutableMapOf<Triple<String, String, String>, Pair<String, Int>>()
        // Deadline total rantai (#307, pola fetchDrive #246): timeout
        // per hop yang dipasang ulang PENUH membuat satu rantai 6 hop
        // bisa 90-120 dtk — jauh melampaui cap tahap pemanggil — dan
        // benang tahap yang sudah dicap (cancel tak menginterupsi
        // soket) tetap menduduki stageExecutor selama itu, menolak
        // tahap sehat berikutnya. Anggaran rantai dibatasi dan
        // timeout tiap hop menyusut mengikuti sisa waktu.
        // chainBudgetMs (issue #1518) mengganti rumus bawaan untuk
        // pemanggil yang harus mengikat TOTAL rantai ke anggaran
        // tahapnya sendiri (loop host TikTok); null = rumus lama.
        val chainDeadline = android.os.SystemClock.elapsedRealtime() +
            (chainBudgetMs ?: maxOf(timeoutMs * 2L, 30_000L))
        repeat(6) {
            if (race?.stopped == true) return null
            val remainingMs = chainDeadline -
                android.os.SystemClock.elapsedRealtime()
            if (remainingMs <= 0L) return null
            // Vonis DNS/loopback openTlsConn = hop ini gagal,
            // bukan membatalkan fallback pemanggil (issue #2798):
            // kontrak helper null = coba host/strategi berikutnya.
            val conn = try {
                openTlsConn(current)
            } catch (_: Exception) { return null }
            race?.register(conn)
            try {
                val hopTimeout = remainingMs
                    .coerceIn(1_000L, timeoutMs.toLong()).toInt()
                conn.connectTimeout = hopTimeout
                conn.readTimeout = hopTimeout
                conn.instanceFollowRedirects = false
                val currentHost = runCatching { java.net.URI(current).host }
                    .getOrNull().orEmpty()
                val currentScheme = runCatching { java.net.URI(current).scheme }
                    .getOrNull().orEmpty()
                val currentPath = runCatching { java.net.URI(current).path }
                    .getOrNull().orEmpty().ifEmpty { "/" }
                val currentPort = runCatching { java.net.URI(current).port }
                    .getOrNull() ?: -1
                // Cookie jar WAJIB ikut dikirim ke hop berikutnya
                // (pola fetchDrive): versi lama hanya MENGUMPULKAN
                // Set-Cookie tiap hop untuk hasil akhir, tetapi tidak
                // pernah mengirimkannya — hop lanjutan (endpoint
                // youtubei, watch, plugin) berjalan tanpa cookie sesi
                // yang dipasang hop perantara. Cookie user dipisah
                // dulu (kunci huruf apa pun) lalu digabung, bukan
                // ditimpa.
                var userCookie = ""
                val sendHeaders = LinkedHashMap<String, String>()
                for ((k, v) in activeHeaders) {
                    if (k.equals("Cookie", ignoreCase = true)) {
                        userCookie = v
                    } else {
                        sendHeaders[k] = v
                    }
                }
                val jarVisible = joinCookiePairsCapped(
                    cookieJar.entries
                    .filter { isExtractJarEntryVisible(
                        hostOnlyJarKeys.contains(it.key), it.value.second,
                        currentHost, jarPaths[it.key] ?: "/", currentPath
                    ) && isJarEntrySendable(secureJarKeys.contains(it.key), currentScheme) &&
                        jarOrigins[it.key]?.let { origin ->
                            isJarEntryPortSendable(
                                origin.first, origin.second, currentScheme, currentPort
                            )
                        } == true }
                    .map { "${it.key.first}=${it.value.first}" },
                    DownloadItemCodec.MAX_ADD_HEADERS_CHARS
                )
                val effectiveCookie = mergeCookiePairs(userCookie, jarVisible)
                if (effectiveCookie.isNotEmpty()) {
                    sendHeaders["Cookie"] = effectiveCookie
                }
                sendHeaders.forEach { (k, v) -> conn.setRequestProperty(k, v) }
                if (!hasHeaderIgnoreCase(sendHeaders, "User-Agent")) {
                    conn.setRequestProperty("User-Agent",
                        DEFAULT_UA)
                }
                val code = conn.responseCode
                conn.headerFields.entries
                    .filter { it.key?.equals("set-cookie", ignoreCase = true) == true }
                    .flatMap { it.value }
                    .forEach { raw ->
                        // Parse atribut Domain/Path/Secure/Max-Age
                        // (issue #2239): tanpa Domain = host-only,
                        // dengan Domain harus lolos gerbang scope
                        // (suffix host peminta, bukan akhiran publik)
                        // atau tak disimpan sama sekali (fail-closed,
                        // pola acceptedResponseCookies engine).
                        // Kunci jar memakai domain efektif (Domain
                        // atau host pemasang) supaya pemasangan ulang
                        // dari host se-domain menimpa entri yang sama.
                        val parsed = parseExtractSetCookie(raw)
                            ?: return@forEach
                        // Domain=<host>.local eksplisit dari host
                        // tanpa titik = host-only (#2372), bukan
                        // cookie ber-Domain untuk subdomain mDNS.
                        val hostOnlyCookie = parsed.domain == null ||
                            isDotlessLocalCookieDomain(
                                currentHost, parsed.domain
                            )
                        val effectiveDomain =
                            if (hostOnlyCookie) currentHost
                            else parsed.domain!!
                        // Tanpa atribut Path: default-path RFC 6265
                        // dari path permintaan (issue #3005),
                        // bukan "/" untuk semua path sehost.
                        val effectivePath = effectiveExtractCookiePath(
                            parsed.path, currentPath
                        )
                        val key = extractJarKey(
                            parsed.name, effectiveDomain, effectivePath
                        )
                        if (parsed.delete) {
                            if (!isExtractCookieDeleteAllowed(
                                    currentHost, parsed.domain,
                                    secureJarKeys.any {
                                        it.first == key.first && it.second == key.second
                                    }, currentScheme
                                )
                            ) return@forEach
                            // Hapus hanya Path penghapus ini
                            // (issue #2842): cookie nama sama
                            // di Path lain adalah cookie berbeda.
                            for (dead in extractJarDeleteKeys(
                                cookieJar.keys + secureJarKeys +
                                    hostOnlyJarKeys + jarPaths.keys +
                                    jarOrigins.keys,
                                key.first, key.second,
                                parsed.path, currentPath
                            )) {
                                cookieJar.remove(dead)
                                secureJarKeys.remove(dead)
                                hostOnlyJarKeys.remove(dead)
                                jarPaths.remove(dead)
                                jarOrigins.remove(dead)
                            }
                            return@forEach
                        }
                        // Nilai raksasa (issue #2234) tak disimpan:
                        // di atas 4096 char tak bisa jadi cookie sah
                        // (RFC 6265 §6.1) — entri lama bernama sama
                        // dipertahankan, bukan ditimpa.
                        if (parsed.value.length > MAX_EXTRACT_COOKIE_VALUE_CHARS) {
                            return@forEach
                        }
                        if (parsed.domain != null &&
                            !isDownloadCookieDomainAcceptable(
                                currentHost, parsed.domain
                            )
                        ) return@forEach
                        if (!isExtractCookieStoreAllowed(
                                parsed.name, parsed.domain, parsed.path,
                                parsed.secure, secureJarKeys.any {
                                    it.first == key.first && it.second == key.second
                                },
                                currentScheme
                            )
                        ) return@forEach
                        if (!isExtractJarEntryCapAllowed(
                                cookieJar.containsKey(key), cookieJar.size
                            )
                        ) return@forEach
                        cookieJar[key] = parsed.value to effectiveDomain
                        if (hostOnlyCookie) {
                            hostOnlyJarKeys.add(key)
                        } else {
                            hostOnlyJarKeys.remove(key)
                        }
                        jarPaths[key] = effectivePath
                        jarOrigins[key] = currentScheme to currentPort
                        if (currentScheme.equals("https", ignoreCase = true) ||
                            parsed.secure
                        ) {
                            secureJarKeys.add(key)
                        } else {
                            secureJarKeys.remove(key)
                        }
                    }
                if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                    val loc = conn.getHeaderField("Location") ?: return null
                    val next = try {
                        java.net.URI(current).resolve(loc).toString()
                    } catch (_: Exception) { return null }
                    if (!isExtractRedirectAllowed(next)) return null
                    if (redirectDropsExtractCredentials(current, next)) {
                        activeHeaders = stripExtractCredentials(activeHeaders)
                    }
                    current = next
                    return@repeat
                }
                if (code !in 200..299) return null
                // Cookie hasil: seluruh jar yang ter-scope ke host final
                // — cookie hop awal yang seinduk ikut terbawa; cookie
                // lintas induk tidak (scoping cookieJarVisible #239).
                // Gabungan dicap (issue #2234, pola yang sama dengan
                // fetchDrive di atas).
                val finalVisible = cookieJar.entries
                    .filter { isExtractJarEntryVisibleForResult(
                        hostOnlyJarKeys.contains(it.key), it.value.second,
                        currentHost
                    ) && isJarEntrySendable(secureJarKeys.contains(it.key), currentScheme) &&
                        jarOrigins[it.key]?.let { origin ->
                            isJarEntryPortSendable(
                                origin.first, origin.second, currentScheme, currentPort
                            )
                        } == true }
                val cookies = joinCookiePairsCapped(
                    finalVisible.map { "${it.key.first}=${it.value.first}" },
                    DownloadItemCodec.MAX_ADD_HEADERS_CHARS
                )
                // Nama host-only di antara yang terkirim (issue #2239):
                // pemanggil (scopedResultCookies) mencopotnya bila URL
                // hasil beda host dengan halaman pemasang.
                val hostOnlyNames = finalVisible
                    .filter { hostOnlyJarKeys.contains(it.key) }
                    .map { it.key.first }.toSet()
                val cookieDomains = finalVisible
                    .filter { !hostOnlyJarKeys.contains(it.key) }
                    .associate { it.key.first to it.value.second }
                // Baca terbatas: hindari OOM dari body redirect/HTML raksasa.
                val body = readBodyLimited(conn, chainDeadline)
                return HttpResult(body, cookies, hostOnlyNames, cookieDomains)
            } catch (_: Exception) { return null } finally {
                race?.unregister(conn)
                conn.disconnect()
            }
        }
        return null
    }

    private fun httpGet(urlStr: String, headers: Map<String, String> = emptyMap(), timeoutMs: Int = 15000, chainBudgetMs: Long? = null): String? {
        return httpGetWithCookies(urlStr, headers, timeoutMs, null, chainBudgetMs)?.body
    }

    private fun httpPostJson(
        urlStr: String,
        body: String,
        headers: Map<String, String> = emptyMap(),
        timeoutMs: Int = 15000,
        race: FallbackRaceControl? = null
    ): String? {
        var current = urlStr
        var method = "POST"
        var payload: ByteArray? = body.toByteArray(Charsets.UTF_8)
        // Hop pertama http polos tak boleh membawa kredensial user
        // (issue #2000, residu #1964): seperti httpGetWithCookies,
        // pangkas dulu lewat initialExtractHeaders — pemanggil saat ini
        // memang https semua (youtubei/Cobalt), tapi satu pemanggil http
        // di masa depan tak boleh mengulang kebocoran yang sama.
        var activeHeaders = initialExtractHeaders(urlStr, headers)
        // Deadline total rantai yang sama dengan httpGetWithCookies
        // (#307): rantai POST youtubei juga berjalan di benang tahap
        // yang slotnya terbatas.
        val chainDeadline = android.os.SystemClock.elapsedRealtime() +
            maxOf(timeoutMs * 2L, 30_000L)
        repeat(6) {
            if (race?.stopped == true) return null
            val remainingMs = chainDeadline -
                android.os.SystemClock.elapsedRealtime()
            if (remainingMs <= 0L) return null
            // Vonis DNS/loopback openTlsConn = hop ini gagal,
            // bukan membatalkan fallback pemanggil (issue #2798):
            // kontrak helper null = coba host/strategi berikutnya.
            val conn = try {
                openTlsConn(current)
            } catch (_: Exception) { return null }
            race?.register(conn)
            try {
                conn.requestMethod = method
                val hopTimeout = remainingMs
                    .coerceIn(1_000L, timeoutMs.toLong()).toInt()
                conn.connectTimeout = hopTimeout
                conn.readTimeout = hopTimeout
                conn.instanceFollowRedirects = false
                if (method == "POST") {
                    conn.setRequestProperty("Content-Type", "application/json")
                }
                conn.setRequestProperty("Accept", "application/json")
                activeHeaders.forEach { (k, v) -> conn.setRequestProperty(k, v) }
                val body = payload
                if (body != null) {
                    conn.doOutput = true
                    conn.outputStream.use { it.write(body) }
                }
                val code = conn.responseCode
                if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                    val loc = conn.getHeaderField("Location") ?: return null
                    val next = try {
                        java.net.URI(current).resolve(loc).toString()
                    } catch (_: Exception) { return null }
                    if (!isExtractRedirectAllowed(next)) return null
                    val crossHost = !isExtractSameHost(current, next)
                    val downgrade = isExtractSchemeDowngrade(current, next)
                    val portChanged = extractPortChanged(current, next)
                    if (redirectDropsExtractCredentials(current, next)) {
                        activeHeaders = stripExtractCredentials(activeHeaders)
                    }
                    current = next
                    if (redirectDropsPostPayload(
                            code, crossHost, downgrade,
                            portChanged
                        )
                    ) {
                        method = "GET"
                        payload = null
                    }
                    return@repeat
                }
                if (code !in 200..299) return null
                return readBodyLimited(conn, chainDeadline)
            } catch (_: Exception) { return null } finally {
                race?.unregister(conn)
                conn.disconnect()
            }
        }
        return null
    }
}
