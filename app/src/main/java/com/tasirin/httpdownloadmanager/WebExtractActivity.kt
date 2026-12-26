package com.tasirin.httpdownloadmanager

import android.annotation.SuppressLint
import android.content.Intent
import android.graphics.Bitmap
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import androidx.core.net.toUri
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.isVisible
import com.tasirin.httpdownloadmanager.download.isBlockedLiteralHost
import com.tasirin.httpdownloadmanager.util.SocialMediaExtractor
import com.tasirin.httpdownloadmanager.util.applyEdgeToEdge
import com.tasirin.httpdownloadmanager.util.readBounded
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/** Browser ekstraksi video dalam aplikasi (WebView sistem, tanpa dependensi).
 *  Dipakai untuk situs yang memblokir fetch server langsung (challenge
 *  Cloudflare, mis. HentaiHaven): WebView mewarisi tantangan + cookie browser
 *  asli sehingga halaman lolos, lalu URL video + cookie dikembalikan ke
 *  pemanggil untuk diunduh engine seperti unduhan biasa. */
class WebExtractActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_URL = "extra_url"
        const val EXTRA_VIDEO_URL = "extra_video_url"
        const val EXTRA_COOKIES = "extra_cookies"
        const val EXTRA_TITLE = "extra_title"
        const val EXTRA_WATCH_URL = "extra_watch_url"
        const val EXTRA_EPISODES_JSON = "extra_episodes_json"
        private const val GRAB_INTERVAL_MS = 1500L
        private const val MAX_GRAB_TRIES = 40
        private const val MAX_EPISODES = 50
        // Plafon payload titipan halaman (issue #2312): extract.js
        // memangkas lebih dulu, batas yang sama ditegakkan ulang di
        // sini agar halaman yang mengutak-atik hasil skrip tetap tak
        // bisa membebani parse/intent.
        private const val MAX_GRAB_URL_CHARS = 8192
        private const val MAX_GRAB_TITLE_CHARS = 512
        // 262144 char = +-512 KB parcel UTF-16; plafon lama
        // 400 ribu char saja sudah +-800 KB sebelum cookie
        // dan extra lain, nyaris batas binder (issue #2689).
        private const val MAX_EPISODES_JSON_CHARS = 262_144
    }

    private lateinit var webView: WebView
    private lateinit var progress: ProgressBar
    private lateinit var statusText: TextView
    private lateinit var grabButton: Button

    private var watchUrl = ""
    private var grabTries = 0
    private var finished = false
    private var loopStarted = false
    // Polling dijeda selama activity tak terlihat (issue #1397):
    // startGrabLoop menolak mulai selama flag ini menyala, dan onStart
    // yang membersihkannya sekaligus menjadwalkan kelanjutannya.
    private var grabSuspended = false
    private var lastEpisodesJson = ""
    private var allowedHost = ""
    // Host kecil dipakai tiap cek navigasi/redirect: hitung sekali saat URL
    // awal ditetapkan, bukan lowercase ulang per callback shouldOverride.
    private var allowedHostLower = ""
    private var cachedGrabScript: String? = null
    private val handler = Handler(Looper.getMainLooper())

    // Jaring pengaman mulai polling (dijadwalkan di onCreate): WAJIB
    // bernama agar bisa dibatalkan di onDestroy (issue #1079) — lambda
    // anonim postDelayed tak bisa di-removeCallbacks, jadi instance
    // activity ter-retain Handler s.d. +/-4,5 detik sesudah hancur.
    private val safetyStartGrab = Runnable { startGrabLoop() }

    private val grabLoop = object : Runnable {
        override fun run() {
            if (finished) return
            loopStarted = true
            if (grabTries >= MAX_GRAB_TRIES) {
                // Rantai habis: bebaskan kait loop + reset hitungan
                // (issue #1422). Tanpa ini loopStarted tetap true dan
                // grabTries tetap penuh, jadi onPageFinished berikutnya
                // (mis. muat-ulang sesudah challenge lolos belakangan)
                // ditolak startGrabLoop dan ekstraksi otomatis mati
                // permanen untuk sisa umur activity.
                loopStarted = false
                grabTries = 0
                if (lastEpisodesJson.isNotBlank() && lastEpisodesJson != "[]") {
                    onEpisodesOnly(lastEpisodesJson, webView.title.orEmpty())
                } else {
                    statusText.text = getString(R.string.web_extract_failed)
                    progress.isVisible = false
                }
                return
            }
            grabTries++
            runGrabScript()
            handler.postDelayed(this, GRAB_INTERVAL_MS)
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_web_extract)
        applyEdgeToEdge(findViewById(R.id.web_extract_root))
        watchUrl = intent.getStringExtra(EXTRA_URL).orEmpty()
        // Kunci masuk: hanya URL http(s) dengan host. WebView ekstraksi bukan
        // browser umum (tidak ada address bar), jadi jangan muat skema aneh
        // (intent:, file:, javascript:) yang bisa disalahgunakan pemanggil.
        // Gerbang literal #1862 (issue #2012): host literal loopback /
        // metadata (127.x, 0/8, [::1], 169.254.169.254, bentuk numerik)
        // ditolak SEBELUM loadUrl — gerbang hilir di hasil grab (#1899)
        // tak menahan GET awal + eksekusi JS halaman itu sendiri.
        // Murni (tanpa resolve DNS) sehingga aman di thread UI.
        allowedHost = runCatching { watchUrl.toUri() }.getOrNull()?.host.orEmpty()
        allowedHostLower = allowedHost.lowercase(Locale.ROOT)
        val blockedLiteral = allowedHost.isNotEmpty() && isBlockedLiteralHost(allowedHost)
        if (watchUrl.isBlank() ||
            !isHttpOrHttpsUrl(watchUrl) ||
            allowedHost.isEmpty() ||
            blockedLiteral
        ) {
            // Beri tahu pemanggil kenapa ditutup: tanpa ini URL loopback
            // ketikan user menutup activity diam-diam tanpa jejak.
            if (blockedLiteral) {
                Toast.makeText(this, R.string.web_extract_blocked_host, Toast.LENGTH_LONG).show()
            }
            setResult(RESULT_CANCELED)
            finish()
            return
        }
        webView = findViewById(R.id.web_extract_view)
        progress = findViewById(R.id.web_extract_progress)
        statusText = findViewById(R.id.web_extract_status)
        grabButton = findViewById(R.id.btn_web_grab)
        val closeButton: Button = findViewById(R.id.btn_web_close)
        statusText.text = getString(R.string.web_extract_loading)
        val settings = webView.settings
        settings.javaScriptEnabled = true // audit-ignore: webview_javascript_enabled (ekstraksi butuh JS; tanpa JS bridge — lihat komentar di bawah)
        // domStorage tetap aktif: challenge Cloudflare + player video butuh
        // localStorage/sessionStorage; tanpa JS bridge sehingga JS halaman
        // tak bisa memanggil kode aplikasi (hanya dibaca via evaluateJavascript).
        settings.domStorageEnabled = true
        // Akses file/konten lokal dimatikan eksplisit (issue #1081):
        // WebView ini memuat situs pihak ketiga anti-bot dengan
        // JavaScript aktif, dan default allowFileAccess adalah true
        // pada API 23-29. Navigasi sudah dibatasi isAllowedTarget,
        // tetapi pertahanan berlapisnya tak boleh bergantung pada
        // satu gerbang: halaman asing tak punya urusan sah membaca
        // file:/content: dari perangkat.
        settings.allowFileAccess = false
        settings.allowContentAccess = false
        settings.loadsImagesAutomatically = false
        settings.setSupportMultipleWindows(false)
        settings.cacheMode = WebSettings.LOAD_DEFAULT
        CookieManager.getInstance().setAcceptThirdPartyCookies(webView, false)
        webView.webChromeClient = WebChromeClient()
        webView.webViewClient = object : WebViewClient() {
            // true = host sama atau subdomain host awal (challenge Cloudflare
            // sering pindah subdomain; iklan/host asing tetap diblokir).
            // Definisi tunggalnya isAllowedHostUrl di activity (issue
            // #1839) agar jalur timer/penerimaan hasil menilai persis sama.
            fun isAllowedTarget(url: String): Boolean = isAllowedHostUrl(url)

            // Signature lama hanya terpanggil di API 23 (minSdk 23); versi request melayani 24+.
            // Blokir navigasi keluar host (iklan/redirect): ekstraksi cukup
            // membaca DOM halaman awal, tak perlu menjelajah situs lain.
            @Suppress("DEPRECATION")
            override fun shouldOverrideUrlLoading(view: WebView, url: String): Boolean =
                !isAllowedTarget(url)

            @SuppressLint("NewApi") // Override API 24+; aman di minSdk 23 (tak pernah dipanggil di bawah 24).
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
                !isAllowedTarget(request.url.toString())

            override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
                // Redirect server 3xx untuk frame utama TIDAK melewati
                // shouldOverrideUrlLoading (issue #1569): gerbang di atas
                // hanya menyaring navigasi klien. Periksa host URL yang
                // benar-benar mulai dimuat di sini; halaman yang mendarat
                // di host asing dihentikan sebelum DOM-nya sempat dibaca
                // ekstraksi. URL non-http (about:blank dari pemblokiran
                // ini sendiri) dilewati agar tak berputar.
                if (isHttpOrHttpsUrl(url) && !isAllowedTarget(url)) {
                    view.stopLoading()
                    view.loadUrl("about:blank")
                    statusText.text = getString(R.string.web_extract_failed)
                    progress.isVisible = false
                }
            }

            override fun onPageFinished(view: WebView, url: String) {
                // Pasangan gerbang #1569: halaman asing/non-http yang
                // tetap selesai dimuat tak boleh memulai loop ekstraksi.
                if (!isHttpOrHttpsUrl(url) || !isAllowedTarget(url)) {
                    return
                }
                // Batas halaman = batas akumulasi episode (issue
                // #1533): lastEpisodesJson tak pernah direset, jadi
                // navigasi dalam-WebView ke halaman LAIN pada host
                // yang sama (diizinkan isAllowedTarget) bisa
                // menempelkan daftar episode halaman sebelumnya ke
                // hasil halaman baru lewat penerusan #1512. Reset di
                // sini aman untuk satu halaman: akumulasi memang
                // dimulai dari tick sesudah halaman termuat.
                lastEpisodesJson = ""
                statusText.text = getString(R.string.web_extract_ready)
                // Progres dinyalakan lagi sejajar status siap + mulai
                // polling (issue #1549): jalur error mematikan progres,
                // jadi tanpa ini halaman yang pulih (muat ulang /
                // challenge lolos) berstatus siap dan polling berjalan
                // tetapi indikatornya tetap mati. Jalur terminal tetap
                // mematikannya: rantai habis di grabLoop, error di
                // onReceivedError, dan hasil ditemukan menutup activity.
                progress.isVisible = true
                startGrabLoop()
            }

            // Signature lama (deprecated di 23) sengaja dipakai agar aman minSdk 23:
            // hanya error main frame yang dilaporkan, error sub-frame (iklan) diabaikan.
            @Suppress("DEPRECATION")
            override fun onReceivedError(
                view: WebView,
                errorCode: Int,
                description: String?,
                failingUrl: String?
            ) {
                if (failingUrl != null && failingUrl == view.url) {
                    statusText.text = getString(R.string.web_extract_failed)
                    progress.isVisible = false
                }
            }

            // Callback API 23+: tanpa ini error main frame di perangkat modern
            // tak pernah tampil dan status macet di "loading".
            @SuppressLint("NewApi")
            override fun onReceivedError(
                view: WebView,
                request: WebResourceRequest,
                error: WebResourceError
            ) {
                if (request.isForMainFrame) {
                    statusText.text = getString(R.string.web_extract_failed)
                    progress.isVisible = false
                }
            }
        }
        grabButton.setOnClickListener { runGrabScript(manual = true) }
        closeButton.setOnClickListener {
            setResult(RESULT_CANCELED)
            finish()
        }
        webView.loadUrl(watchUrl)
        // Jaring pengaman: mulai polling walau onPageFinished telat (halaman berat).
        handler.postDelayed(safetyStartGrab, GRAB_INTERVAL_MS * 3)
    }

    /** Muat skrip grab sekali dari assets (gagal -> null, polling mencoba lagi).
     *  Baca dibatasi 64KB via readBounded (file ~3KB; tanpa batas = warning audit). */
    private fun grabScript(): String? {
        cachedGrabScript?.let { return it }
        val js = runCatching {
            assets.open("extract.js").use { readBounded(it, 64 * 1024) }
        }.getOrNull()?.trim()
        if (js.isNullOrEmpty()) return null
        cachedGrabScript = js
        return js
    }

    /** Gerbang host bersama (issue #1569 + #1839): host sama atau
     *  subdomain host awal (challenge Cloudflare sering pindah
     *  subdomain; iklan/host asing tetap diblokir); non-http selalu
     *  ditolak. Satu-satunya definisi — dipakai WebViewClient,
     *  startGrabLoop, dan penerimaan hasil grab. */
    private fun isAllowedHostUrl(url: String): Boolean {
        if (!isHttpOrHttpsUrl(url)) return false
        val host = runCatching { url.toUri() }.getOrNull()?.host.orEmpty()
        if (host.isEmpty() || allowedHost.isEmpty()) return false
        if (host.equals(allowedHost, ignoreCase = true)) return true
        return host.lowercase(Locale.ROOT).endsWith("." + allowedHostLower)
    }

    /** Satu rantai polling saja (onPageFinished + timer pengaman bisa berlomba). */
    private fun startGrabLoop() {
        // grabSuspended menahan callback WebView yang tiba saat latar
        // (issue #1397): polling hanya boleh hidup saat terlihat.
        if (finished || loopStarted || grabSuspended) return
        // Gerbang host jalur timer (issue #1839): timer pengaman dan
        // jalur lanjut onStart memanggil fungsi ini TANPA melewati
        // onPageFinished, jadi tanpa cek ini loop bisa mulai di
        // halaman yang mendarat di host asing lewat redirect yang
        // tak terkejar gerbang navigasi. URL halaman saat ini wajib
        // lolos gerbang yang sama; halaman berat di host yang benar
        // tak terpengaruh karena WebView.url sudah berisi URL tujuan
        // sejak loadUrl dimulai, dan onPageFinished tetap memulai
        // loop lewat jalur biasa bila URL belum terisi.
        if (!::webView.isInitialized) return
        if (!isAllowedHostUrl(webView.url.orEmpty())) return
        loopStarted = true
        handler.post(grabLoop)
    }

    override fun onStop() {
        // Hentikan rantai polling + timer pengaman saat tak terlihat
        // (issue #1397): tanpa ini Handler terus menembakkan
        // evaluateJavascript ke WebView latar sampai MAX_GRAB_TRIES
        // atau activity hancur. onDestroy tetap membersihkan juga.
        grabSuspended = true
        handler.removeCallbacks(grabLoop)
        handler.removeCallbacks(safetyStartGrab)
        // Jeda WebView juga (issue #1665): tanpa ini timer JS,
        // animasi, dan media halaman terus jalan di latar sesudah
        // pengguna pindah aplikasi — audio video halaman bisa terus
        // berbunyi, dan halaman mendapat waktu eksekusi latar gratis.
        // onPause() menjeda pemrosesan WebView ini; pauseTimers()
        // menjeda timer JS (dan media) — pendamping standarnya.
        if (::webView.isInitialized) {
            webView.onPause()
            webView.pauseTimers()
        }
        super.onStop()
    }

    override fun onStart() {
        super.onStart()
        // Lanjutkan WebView yang dijeda onStop (issue #1665): urutan
        // penting — WebView hidup dulu sebelum loop grab dimulai lagi
        // di bawah, supaya timer JS halaman sudah berjalan saat grab
        // pertama menembak.
        if (::webView.isInitialized) {
            webView.onResume()
            webView.resumeTimers()
        }
        val wasSuspended = grabSuspended
        grabSuspended = false
        if (finished) return
        if (wasSuspended && loopStarted) {
            // Loop yang dijeda onStop dilanjutkan sekarang.
            loopStarted = false
            startGrabLoop()
        } else if (!loopStarted) {
            // Loop belum pernah mulai (halaman masih dimuat / safety
            // keburu dibatalkan onStop): jadwalkan ulang jaring
            // pengamannya — onPageFinished yang datang belakangan
            // tetap memulai loop lebih dulu lewat jalur biasa.
            handler.removeCallbacks(safetyStartGrab)
            handler.postDelayed(safetyStartGrab, GRAB_INTERVAL_MS * 3)
        }
    }

    /** Umpan balik ketukan manual yang gagal di gerbang mana pun
     *  (issue #2587): tick otomatis tetap senyap karena polling
     *  berlanjut, tetapi ketukan Grab video tak boleh tanpa reaksi. */
    private fun noteManualGrabFailed(manual: Boolean) {
        if (manual) statusText.text = getString(R.string.web_extract_failed)
    }

    /** Cari URL video di DOM utama + iframe: tag video/source (termasuk
     *  `data-src` lazy-load), meta og:video/twitter stream, lalu pindaian
     *  `.mp4` pada HTML + pola JS `file:`/`src:`. */
    // manual adalah sifat panggilan ini sendiri (issue #2311),
    // bukan bendera bersama: callback yang pulang lewat gerbang
    // host/gagal parse tak meninggalkan bendera basi untuk tick
    // otomatis berikutnya, dan callback tick lama tak bisa
    // mengonsumsi ketukan manual yang datang sesudahnya.
    private fun runGrabScript(manual: Boolean = false) {
        if (finished) return
        // Skrip dibaca dari assets/extract.js (bukan string inline): dex tak lagi
        // memuat blob skrip terpaket yang memicu heuristik antivirus (Wacatac).
        val js = grabScript() ?: run {
            noteManualGrabFailed(manual)
            return
        }
        webView.evaluateJavascript(js) { raw ->
            if (finished) return@evaluateJavascript
            // Gerbang host penerimaan hasil (issue #1839): halaman
            // bisa berpindah host sesudah loop mulai (redirect klien
            // yang lolos gerbang navigasi); hasil grab dari host
            // asing dibuang di sini, bukan diterima sebagai
            // ekstraksi halaman yang diminta.
            if (!isAllowedHostUrl(webView.url.orEmpty())) {
                noteManualGrabFailed(manual)
                return@evaluateJavascript
            }
            // raw adalah string JSON (evaluateJavascript meng-encode
            // hasil skrip sebagai literal string JSON): urai sebagai
            // JSON sungguhan, bukan bedah string manual (issue #802) —
            // urutan replace lama merusak nilai yang memuat backslash
            // tepat sebelum tanda kutip, sehingga JSONObject di bawah
            // gagal dan hasil grab terbuang diam-diam.
            // Payload raksasa tak di-parse di main thread sama
            // sekali (issue #2312).
            if ((raw?.length ?: 0) > MAX_EPISODES_JSON_CHARS + 65_536) {
                noteManualGrabFailed(manual)
                return@evaluateJavascript
            }
            val payload = raw?.let {
                runCatching { JSONArray("[$it]").getString(0) }.getOrNull()
            }.orEmpty()
            val obj = runCatching { JSONObject(payload) }.getOrNull()
            if (obj == null) {
                noteManualGrabFailed(manual)
                return@evaluateJavascript
            }
            val episodesJson = trimEpisodes(obj.optJSONArray("episodes"))
            if (episodesJson.isNotBlank() && episodesJson != "[]") lastEpisodesJson = episodesJson
            val src = capGrabUrl(obj.optString("src").replace("\\/", "/"))
            // Gerbang host hasil grab (issue #1899): URL video dari DOM
            // wajib lolos gerbang yang sama dengan semua jalur ekstraktor
            // lain (#1559) — loopback/metadata ditolak di sini, bukan
            // hanya di engine hilir. LAN privat sengaja tetap lolos
            // (unduhan NAS); kredensial tontonan tetap dibatasi host
            // sama persis (#1651) di pemanggil.
            if (isHttpOrHttpsUrl(src) && SocialMediaExtractor.isExtractRedirectAllowed(src)) {
                // Akumulasi yang diteruskan, bukan tangkapan tick ini
                // saja (issue #1512): daftar episode bisa terlihat di
                // tick awal lalu hilang dari DOM saat player termuat —
                // jalur kehabisan rantai di bawah sudah memakai
                // lastEpisodesJson untuk alasan yang sama.
                onVideoFound(src, capGrabTitle(obj.optString("title")), lastEpisodesJson)
            } else if (manual) {
                if (lastEpisodesJson.isNotBlank() && lastEpisodesJson != "[]") {
                    onEpisodesOnly(lastEpisodesJson, capGrabTitle(obj.optString("title")))
                } else {
                    statusText.text = getString(R.string.web_extract_failed)
                }
            } else if (obj.optBoolean("hasVideo") || obj.optBoolean("hasBlob")) {
                statusText.text = getString(R.string.web_extract_ready)
            }
        }
    }

    private fun onVideoFound(videoUrl: String, title: String, episodesJson: String) {
        finished = true
        handler.removeCallbacks(grabLoop)
        statusText.text = getString(R.string.web_extract_found)
        setResult(
            RESULT_OK,
            Intent()
                .putExtra(EXTRA_VIDEO_URL, videoUrl)
                .putExtra(EXTRA_COOKIES, extractCookies())
                .putExtra(EXTRA_TITLE, capGrabTitle(title))
                .putExtra(EXTRA_WATCH_URL, watchUrl)
                .putExtra(EXTRA_EPISODES_JSON, episodesJson)
        )
        finish()
    }

    /** Halaman tanpa video tapi berisi daftar episode (mis. halaman seri):
     *  kembalikan daftarnya agar pemanggil bisa menawarkan unduh batch.
     *  Judul dipangkas di titik putExtra kedua fungsi hasil (issue
     *  #2759): jalur kehabisan rantai meneruskan webView.title mentah,
     *  dan judul raksasa membuat parcel hasil meledak di binder. */
    private fun onEpisodesOnly(episodesJson: String, title: String) {
        finished = true
        handler.removeCallbacks(grabLoop)
        statusText.text = getString(R.string.web_extract_found)
        setResult(
            RESULT_OK,
            Intent()
                .putExtra(EXTRA_VIDEO_URL, "")
                .putExtra(EXTRA_COOKIES, extractCookies())
                .putExtra(EXTRA_TITLE, capGrabTitle(title))
                .putExtra(EXTRA_WATCH_URL, watchUrl)
                .putExtra(EXTRA_EPISODES_JSON, episodesJson)
        )
        finish()
    }

    /** Cookie WebView halaman aktif (diteruskan sebagai header `Cookie`).
     *  Pakai URL aktif WebView dulu: setelah redirect Cloudflare/login, cookie
     *  menempel di host final, bukan URL awal sehingga unduhan tak lagi 403. */
    private fun extractCookies(): String = runCatching {
        val cm = CookieManager.getInstance()
        val current = if (::webView.isInitialized) {
            runCatching { webView.url }.getOrNull().orEmpty()
        } else ""
        current.takeIf { isHttpOrHttpsUrl(it) }?.let { cm.getCookie(it) }?.takeIf { it.isNotEmpty() }
            ?: cm.getCookie(watchUrl)
    }.getOrNull().orEmpty().let { capGrabCookies(it) }

    /** Batasi daftar episode titipan JS agar intent hasil tetap
     *  ringan (issue #2312): jumlah, panjang URL/judul per entri,
     *  dan total serialisasi semuanya berplafon; entri dibangun
     *  ulang hanya dari url+title agar field titipan lain tak ikut. */
    private fun trimEpisodes(arr: JSONArray?): String {
        if (arr == null) return ""
        val out = JSONArray()
        var total = 2
        for (i in 0 until arr.length()) {
            if (out.length() >= MAX_EPISODES) break
            val ep = arr.optJSONObject(i) ?: continue
            val url = ep.optString("url")
            if (url.isEmpty() || url.length > MAX_GRAB_URL_CHARS) continue
            val title = capGrabTitle(ep.optString("title"))
            // Panjang serialisasi, bukan mentah: escape JSON
            // bisa menggandakan lebih (issue #2689).
            val entryChars = jsonEscapedLength(url) +
                jsonEscapedLength(title) + 24
            if (total + entryChars > MAX_EPISODES_JSON_CHARS) break
            total += entryChars
            out.put(JSONObject().put("url", url).put("title", title))
        }
        return out.toString()
    }

    override fun onDestroy() {
        finished = true
        handler.removeCallbacks(grabLoop)
        handler.removeCallbacks(safetyStartGrab)
        if (::webView.isInitialized) {
            runCatching { webView.stopLoading() }
            (webView.parent as? android.view.ViewGroup)?.removeView(webView)
            webView.destroy()
        }
        super.onDestroy()
    }

}

/** Skema http/https persis (issue #2891): awalan "http" saja
 *  meloloskan skema asing sehost seperti httpx:// lewat
 *  gerbang host. Murni agar bisa di-unit-test. */
internal fun isHttpOrHttpsUrl(url: String): Boolean =
    url.startsWith("http://", ignoreCase = true) ||
        url.startsWith("https://", ignoreCase = true)

/** URL hasil grab berplafon (issue #2312): yang melewati plafon
 *  dibuang utuh, bukan dipangkas jadi URL rusak. Murni. */
internal fun capGrabUrl(url: String): String =
    if (url.length <= 8192) url else ""

/** Judul hasil grab berplafon (issue #2312). Murni. */
internal fun capGrabTitle(title: String): String = title.take(512)

/** Panjang string sesudah escape JSON org.json (issue #2689):
 *  kutip/backslash/garis miring/kontrol bernama jadi 2 char
 *  (org.json Android meng-escape '/' menjadi '\\/', issue
 *  #2938), kontrol lain jadi \\uXXXX 6 char. Murni. */
internal fun jsonEscapedLength(s: String): Int {
    var total = 0
    for (c in s) {
        total += when {
            c == '"' || c == '\\' || c == '/' || c == '\b' ||
                c == '\u000C' || c == '\n' || c == '\r' ||
                c == '\t' -> 2
            c < ' ' -> 6
            else -> 1
        }
    }
    return total
}

/** Cookie hasil grab berplafon 16 ribu char (issue #2689):
 *  pasangan yang muat dipertahankan utuh berurutan, pasangan
 *  yang melewati sisa plafon dilewati (issue #2765) — dulu
 *  pasangan pertama yang raksasa membuang SELURUH cookie,
 *  termasuk pasangan sesi kecil sesudahnya, dan unduhan
 *  hasil grab kena 403 tanpa petunjuk. Murni. */
internal fun capGrabCookies(cookies: String): String {
    if (cookies.length <= 16_384) return cookies
    val out = StringBuilder()
    for (pair in cookies.split("; ")) {
        if (pair.isEmpty()) continue
        val need = pair.length + if (out.isEmpty()) 0 else 2
        if (out.length + need > 16_384) continue
        if (out.isNotEmpty()) out.append("; ")
        out.append(pair)
    }
    return out.toString()
}
