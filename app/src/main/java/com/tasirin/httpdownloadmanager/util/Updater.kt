package com.tasirin.httpdownloadmanager.util

import android.content.Context
import androidx.core.content.edit
import org.json.JSONObject
import java.net.URL
import javax.net.ssl.HttpsURLConnection

data class UpdateInfo(
    val versionCode: Int,
    val versionName: String,
    val apkUrl: String,
    val apkSize: Long,
    val pageUrl: String = ""
)

/** Cek rilis terbaru dari GitHub. Ada versi lebih baru saat
 *  pengguna menekan cek update = APK rilis resmi langsung
 *  diunduh dan pemasangan ditawarkan (keputusan owner
 *  2026-12-25 gaya SmartTube, membalik cek-saja lama);
 *  unduhan + verifikasi di [UpdateDownload], alur UI di
 *  [UpdateFlow]. */
object Updater {
    // Format asset baru (pendek): tasirin-download-manager-v<X>.<a>.<b>.apk.
    // Kode versi dibaca dari tag rilis: nomor lari = a*1000+b (skema
    // rollover keputusan owner 2026-10-28: komponen ketiga tak mencapai
    // 1000, v1.0.999 lanjut v1.1.0). Untuk mayor X=1, kode =
    // 100000+nomor lari; mayor X>=2 dipetakan ke pita X*100jt+lari
    // yang selalu di atas seluruh kode 1.x (issue #889). Tag lama
    // v1.0.<n> dengan n>999 tetap terbaca benar lewat rumus yang sama.
    // Format lama tasirin-download-manager-v1.0.<n>-<code>.apk tetap
    // diterima sebagai fallback (kode dari nama file).
    // Nama asset resmi persis (issue #2596): dulu syaratnya hanya
    // berakhiran .apk dan pola legacy -<digit>.apk memberi code
    // raksasa ke asset apa pun (mis. lain-2000000000.apk) di rilis
    // repo ini sehingga APK asing/uji menang atas APK resmi.
    private val ASSET_NAME_RE =
        Regex("^tasirin-download-manager-v(\\d+)\\.(\\d+)\\.(\\d+)(?:-(\\d+))?\\.apk$")
    private val TAG_RUN_RE = Regex("^v?(\\d+)\\.(\\d+)\\.(\\d+)$")
    private const val LATEST_API =
        "https://api.github.com/repos/tasirin1/tasirin-download-manager/releases/latest"
    private const val LIST_API =
        "https://api.github.com/repos/tasirin1/tasirin-download-manager/releases?per_page=5"
    private const val UA = "TasirinDownloadManager"

    fun checkLatest(context: Context): UpdateInfo? = runCatching {
        // Daftar dulu: rilis latest kadang mapping-only tanpa APK sehingga
        // cache basi tersaji sebagai update. Daftar 5 rilis (issue #1450:
        // per_page 20 mengunduh JSON jauh lebih besar dari yang pernah
        // dipakai dan byte-nya terbuang bila melewati plafon 512 KB)
        // menemukan APK terbaru yang sebenarnya; gagal jaringan baru
        // pakai cache.
        var listChecked = false
        // Deadline total bersama dua endpoint (issue #2697):
        // plafon 512 KB membatasi volume, bukan waktu — drip
        // 1 char per <15 detik menahan penjaga cek tanpa batas.
        val deadlineMs = System.nanoTime() / 1_000_000L + 60_000L
        get(context, LIST_API, deadlineMs)?.let { body ->
            // Satu parse: body bukan-array = respons aneh sehingga fallback
            // cache. Daftar sukses tapi tanpa APK BUKAN fakta final: rilis
            // teratas bisa penuh prerelease/draft/mapping-only,
            // jadi lanjut ke endpoint latest di bawah sebelum menyimpulkan
            // tak ada update (issue #1136) — tetap tanpa cache basi.
            // Sebelumnya body di-parse 2x (bestFromReleasesList + isReleasesList).
            val arr = runCatching { org.json.JSONArray(body) }.getOrNull()
                ?: return loadCached(context)
            listChecked = true
            val best = runCatching { bestFromReleasesList(arr) }.getOrNull()
            if (best != null) {
                saveCached(context, best)
                return best
            }
        }
        val body = get(context, LATEST_API, deadlineMs)
            ?: return if (listChecked) null else loadCached(context)
        val best = runCatching { bestFromRelease(JSONObject(body)) }.getOrNull()
        if (best != null) {
            saveCached(context, best)
            return best
        }
        // Rilis sukses dibaca tapi tanpa APK valid = tak ada update, bukan
        // alasan menyajikan cache basi. getOrElse (bukan getOrNull ?: ) agar
        // null sukses tak diubah jadi cache basi; cache hanya untuk exception.
        // Daftar DAN latest sama-sama terbukti tanpa APK (issue #2376):
        // cache lama dibersihkan agar kegagalan jaringan berikutnya tak
        // menyajikan lagi update yang sudah terbukti tak ada/ditarik.
        if (listChecked) clearCached(context)
        return null
    }.getOrElse { loadCached(context) }

    /** Hasil cek update yang sudah dinilai terhadap versi terpasang. */
    sealed class CheckOutcome {
        object Failed : CheckOutcome()
        object Latest : CheckOutcome()
        data class Available(val info: UpdateInfo) : CheckOutcome()
    }

    /** Cek rilis terbaru lalu nilai terhadap versi aplikasi terpasang
     *  (issue #1476): klasifikasi ini dulu diduplikasi di MainActivity
     *  (dialog About) dan SettingsActivity dan penjaganya sudah
     *  divergen — perbaikan #853/#856 hanya menular ke About, #524/#300
     *  hanya ke Settings. Kini satu di sini; tampilan hasil (dialog /
     *  teks status) dan penjaga umur activity tetap milik tiap layar. */
    fun checkLatestOutcome(context: Context): CheckOutcome {
        val info = checkLatest(context) ?: return CheckOutcome.Failed
        val current = runCatching {
            context.packageManager.packageInfoCompat(context.packageName)
                .versionCodeCompat().toInt()
        }.getOrDefault(0)
        return if (info.versionCode <= current) {
            CheckOutcome.Latest
        } else {
            CheckOutcome.Available(info)
        }
    }


    /** APK terbaik dalam satu objek rilis (tag + assets). Murni agar bisa di-unit-test. */
    internal fun bestFromRelease(release: JSONObject): UpdateInfo? {
        // Prerelease/draft tidak pernah ditawarkan sebagai update
        // (issue #637): daftar rilis GitHub memuat prerelease, berbeda
        // dari endpoint /releases/latest yang melompatinya — tanpa
        // saringan ini prerelease uji berkode lebih tinggi menang atas
        // rilis stabil di bestFromReleasesList dan ditawarkan ke semua
        // pengguna.
        if (release.optBoolean("prerelease") || release.optBoolean("draft")) return null
        val tag = release.optString("tag_name")
        // Halaman rilis tak resmi -> kosong, bukan ditolak mentah
        // (issue #1685): APK-nya mungkin sah, tetapi tautan yang
        // dibuka browser lewat ACTION_VIEW wajib halaman rilis resmi.
        // Pemanggil (dialog update) tak menampilkan tombol buka bila
        // pageUrl kosong.
        val page = release.optString("html_url").let {
            if (isOfficialReleasePageUrl(it)) it else ""
        }
        val assets = release.optJSONArray("assets") ?: return null
        var best: UpdateInfo? = null
        for (i in 0 until assets.length()) {
            val a = assets.optJSONObject(i) ?: continue
            val name = a.optString("name", "")
            if (!name.endsWith(".apk", ignoreCase = true)) continue
            val code = codeFromRelease(tag, name) ?: continue
            val url = a.optString("browser_download_url", "")
            if (!isOfficialReleaseDownloadUrl(url)) continue
            val info = UpdateInfo(code, tag, url, a.optLong("size"), page)
            if (best == null || code > best.versionCode) best = info
        }
        return best
    }

    /** True bila URL menunjuk ke lokasi resmi rilis repo ini (issue
     *  #1685): skema https, host persis github.com, dan path di bawah
     *  [pathPrefix]. Nilai html_url / browser_download_url datang dari
     *  badan respons API dan tak boleh dipercaya buta: URL ke host lain
     *  (atau repo lain) akan dibuka browser lewat ACTION_VIEW tanpa
     *  peringatan. Murni agar bisa di-unit-test. */
    internal fun isOfficialReleasePageUrl(url: String): Boolean =
        isOfficialReleaseUrl(url, "/tasirin1/tasirin-download-manager/releases/")

    internal fun isOfficialReleaseDownloadUrl(url: String): Boolean =
        isOfficialReleaseUrl(url, "/tasirin1/tasirin-download-manager/releases/download/")

    private fun isOfficialReleaseUrl(url: String, pathPrefix: String): Boolean {
        // Bentuk yang ditafsirkan browser (WHATWG) berbeda dari
        // java.net.URL ditolak mentah (issue #2469): browser
        // memperlakukan "\\" sebagai "/" pada skema khusus dan
        // membuang tab/newline sebelum parsing, jadi segmen
        // "..\\..\\penyerang" atau "\t../.." lolos cek prefix di
        // sini tetapi dinormalisasi browser keluar dari repo.
        // URL resmi GitHub tak pernah memuat karakter-karakter ini.
        if (url.any { it == '\\' || it <= ' ' }) return false
        // Pemisah terenkode persen ditolak mentah (issue #2555):
        // browser tak memperlakukan %2f sebagai pemisah, tetapi
        // routing server bisa men-decode-nya sebelum mencocokkan
        // path, sehingga segmen "%2e%2e%2fpenyerang" yang lolos
        // cek prefix di sini bisa mendarat di repo lain di server.
        // URL rilis resmi tak pernah memuat %2f/%5c (nama tag/asset
        // tak bisa memuat garis miring), jadi gagal-tertutup aman.
        val lowerUrl = url.lowercase(java.util.Locale.ROOT)
        if ("%2f" in lowerUrl || "%5c" in lowerUrl) return false
        val parsed = runCatching { URL(url) }.getOrNull() ?: return false
        if (!parsed.protocol.equals("https", ignoreCase = true)) return false
        if (!parsed.host.equals("github.com", ignoreCase = true)) return false
        // Userinfo dan port non-standar bukan bentuk URL resmi
        // (issue #2469): "https://x@github.com:8443/..." ditolak.
        if (parsed.userInfo != null) return false
        if (parsed.port != -1 && parsed.port != 443) return false
        // Path dinormalisasi dulu (issue #1975): URL.getPath()
        // mempertahankan segmen ".." mentah, jadi URL seperti
        // .../releases/download/../../../repo-lain/... lolos cek
        // startsWith prefix padahal browser menormalisasinya keluar
        // dari prefix repo. Cek prefix memakai path hasil normalisasi.
        return normalizeDotSegments(parsed.path).startsWith(pathPrefix)
    }

    /** Normalisasi leksikal segmen dot pada path URL (RFC 3986 §5.2.4):
     *  "." dibuang, ".." memakan segmen sebelumnya dan tak bisa naik di
     *  atas akar, segmen kosong dari "//" diruntuhkan. Bentuk terenkode
     *  "%2e" diperlakukan sama dengan "." karena browser menormalisasi
     *  keduanya. Garis miring akhir dipertahankan supaya URL yang
     *  berakhir persis di prefix (mis. halaman indeks releases/)
     *  tetap lolos. Murni agar bisa di-unit-test lewat
     *  isOfficialRelease*Url. */
    internal fun normalizeDotSegments(path: String): String {
        val segments = ArrayDeque<String>()
        for (seg in path.split('/')) {
            // "%2e" (huruf apa pun) = "." bagi normalisasi browser.
            val dot = seg.replace("%2e", ".", ignoreCase = true)
            when {
                dot == "." || seg.isEmpty() -> { /* buang */ }
                dot == ".." -> if (segments.isNotEmpty()) segments.removeLast()
                else -> segments.addLast(seg)
            }
        }
        var out = "/" + segments.joinToString("/")
        if (path.endsWith("/") && !out.endsWith("/")) out += "/"
        return out
    }

    /** APK terbaik lintas daftar rilis (terbaru menang bila kode sama tak mungkin).
     *  Murni agar bisa di-unit-test. */
    internal fun bestFromReleasesList(releases: org.json.JSONArray): UpdateInfo? {
        var best: UpdateInfo? = null
        for (i in 0 until releases.length()) {
            val r = releases.optJSONObject(i) ?: continue
            val cur = bestFromRelease(r) ?: continue
            if (best == null || cur.versionCode > best.versionCode) best = cur
        }
        return best
    }

    /** Kode versi dari tag rilis yang terikat ke nama asset resmi
     *  (issue #2596): nama wajib pola asset aplikasi ini, versi di
     *  nama wajib sama dengan tag, dan kode legacy di nama (bila
     *  ada) wajib sama dengan kode turunan tag — asset asing,
     *  asset versi lain, atau kode nama raksasa ditolak, bukan
     *  menang atas APK resmi. Murni (tanpa Android) agar bisa
     *  di-unit-test. */
    internal fun codeFromRelease(tag: String, assetName: String): Int? {
        val tagTriple = parseTagTriple(tag) ?: return null
        val assetMatch = ASSET_NAME_RE.find(assetName) ?: return null
        val assetTriple = Triple(
            assetMatch.groupValues[1].toLongOrNull() ?: return null,
            assetMatch.groupValues[2].toLongOrNull() ?: return null,
            assetMatch.groupValues[3].toLongOrNull() ?: return null
        )
        if (assetTriple != tagTriple) return null
        val code = codeFromTagTriple(tagTriple)
        val legacyCode = assetMatch.groupValues[4]
        if (legacyCode.isNotEmpty() && legacyCode.toLongOrNull() != code.toLong()) {
            return null
        }
        return code
    }

    /** Triple versi tag yang sah bentuk + rentangnya, atau null.
     *  Tag dipakai apa adanya sebagai versionName tampilan/cache,
     *  jadi bentuknya wajib ketat di semua jalur (issue #2596). */
    private fun parseTagTriple(tag: String): Triple<Long, Long, Long>? {
        val match = TAG_RUN_RE.find(tag.trim()) ?: return null
        val major = match.groupValues[1].toLongOrNull() ?: return null
        val minor = match.groupValues[2].toLongOrNull() ?: return null
        val patch = match.groupValues[3].toLongOrNull() ?: return null
        // Batas sebelum perkalian agar digit raksasa tak meluber Long.
        if (major !in 1..20 || minor !in 0..20_000 || patch !in 0..20_000_000) return null
        if (minor * 1000 + patch !in 0..20_000_000) return null
        return Triple(major, minor, patch)
    }

    private fun codeFromTagTriple(triple: Triple<Long, Long, Long>): Int {
        val (major, minor, patch) = triple
        val run = minor * 1000 + patch
        // Mayor 1 mempertahankan pemetaan warisan persis (100000+lari,
        // kode maksimum 20100000). Mayor >= 2 mendapat pita sendiri di
        // major*100jt+lari — selalu di atas seluruh kode 1.x yang
        // mungkin terbit, jadi rilis mayor baru tak pernah kalah
        // urutan dari 1.x (issue #889; sebelumnya regex mengunci
        // mayor '1' sehingga v2.x ditolak total dan tak pernah
        // ditawarkan).
        return if (major == 1L) {
            (100000L + run).toInt()
        } else {
            (major * 100_000_000L + run).toInt()
        }
    }

    /** Cache update sah hanya bila nama versi adalah tag yang sah
     *  dan kodenya persis kode turunan tag itu (issue #2596):
     *  cache lama/asing ber-code raksasa atau nama bebas tak boleh
     *  ditawarkan sebagai update saat jaringan gagal. Murni. */
    internal fun isValidCachedUpdate(code: Int, versionName: String): Boolean {
        val triple = parseTagTriple(versionName) ?: return false
        return codeFromTagTriple(triple) == code
    }

    /** Timeout per-operasi dari sisa deadline total (issue
     *  #2697), dikurung 1..15000 ms. Murni. */
    internal fun checkTimeoutMs(remainingMs: Long): Int =
        remainingMs.coerceIn(1L, 15_000L).toInt()

    /** Deadline total cek tercapai (issue #2697). Murni. */
    internal fun isCheckDeadlineExceeded(
        nowMs: Long,
        deadlineMs: Long
    ): Boolean = nowMs >= deadlineMs

    private fun get(
        context: Context,
        url: String,
        deadlineMs: Long
    ): String? = runCatching {
        fun nowMs(): Long = System.nanoTime() / 1_000_000L
        if (isCheckDeadlineExceeded(nowMs(), deadlineMs)) {
            return null
        }
        // Jalur cek update kini lewat pinning DNS #2001 (issue #2053):
        // dulu ini satu-satunya openConnection() mentah yang tersisa di
        // app/src/main — cek dan konek me-resolve dua kali sehingga
        // jawaban DNS bisa berganti di antaranya (TOCTOU
        // DNS-rebinding). openPinnedConnection me-resolve SEKALI,
        // memvonis semua jawaban (loopback/link-local = tolak
        // fail-closed), lalu konek ke alamat yang sudah divonis itu;
        // hostname asal dipertahankan untuk header Host, verifikasi
        // TLS, dan SNI. TlsCompat.apply tetap dipanggil lewat lambda
        // agar pembungkus SNI dipasang sesudah factory TLS akhir.
        // Redirect juga dimatikan: respons API GitHub semestinya 200
        // langsung — 302 lintas-host yang diikuti lalu di-parse sebagai
        // rilis adalah dugaan issue yang ditutup deterministik di sini
        // (gagal -> null -> fallback cache, bukan parse JSON asing).
        val conn = com.tasirin.httpdownloadmanager.download.openPinnedConnection(url) { c ->
            if (c is HttpsURLConnection) TlsCompat.apply(c, context)
        }
        conn.instanceFollowRedirects = false
        val timeoutMs = checkTimeoutMs(deadlineMs - nowMs())
        conn.connectTimeout = timeoutMs
        conn.readTimeout = timeoutMs
        conn.setRequestProperty("Accept", "application/vnd.github+json")
        conn.setRequestProperty("User-Agent", UA)
        // Header DAN badan di bawah watchdog deadline total
        // (issue #2758, diperluas #2824): drip byte di bawah
        // readTimeout tak lagi menahan penjaga cek melewati
        // deadline 60 detik — dulu watchdog berhenti sesudah
        // header, jadi satu read badan boleh memblokir sampai
        // readTimeout 15 detik melewati deadline. Disconnect
        // dari thread lain menembus responseCode/read yang
        // terblokir, pola Cancel unduhan update; CAS watchdog
        // memastikan penghenti yang menang tak ikut memutus.
        val stopWatchdog = UpdateDownload.disconnectAfter(
            conn, (deadlineMs - nowMs()).coerceAtLeast(1L)
        )
        var watchdogWon = false
        val bodyText = try {
            val responseCode = conn.responseCode
            if (isCheckDeadlineExceeded(nowMs(), deadlineMs)) {
                conn.disconnect()
                return null
            }
            if (responseCode != 200) {
                conn.disconnect()
                return null
            }
            // Sisa deadline sesudah header menjadi readTimeout
            // badan (issue #2824), bukan 15 detik penuh dari
            // sebelum header.
            conn.readTimeout = checkTimeoutMs(deadlineMs - nowMs())
            conn.inputStream.bufferedReader().use { r ->
                val sb = StringBuilder()
                val buf = CharArray(8192)
                var total = 0
                while (true) {
                    val n = r.read(buf)
                    if (n < 0) break
                    if (isCheckDeadlineExceeded(nowMs(), deadlineMs)) {
                        return null
                    }
                    total += n
                    // Respons > 512 KB ditolak agar JSON setengah jadi tak salah
                    // pilih asset: kembalikan null supaya pemanggil memakai cache
                    // parsed tervalidasi 24 jam, bukan body mentah setengah jadi.
                    if (total > 524_288) {
                        android.util.Log.w(UA, "GitHub releases response > 512KB, using cache")
                        return null
                    }
                    sb.append(buf, 0, n)
                }
                sb.toString()
            }
        } finally {
            // Watchdog menang = deadline tercapai di tengah
            // header/badan (issue #2844): badan parsial yang
            // kebetulan terbaca tak boleh diparse sebagai rilis.
            watchdogWon = stopWatchdog()
            conn.disconnect()
        }
        if (watchdogWon) null else bodyText
    }.getOrNull()

    private const val CACHE_PREFS = "updater_cache"
    private const val CACHE_MAX_AGE_MS = 24L * 60 * 60 * 1000

    private fun saveCached(context: Context, info: UpdateInfo) {
        runCatching {
            context.getSharedPreferences(CACHE_PREFS, Context.MODE_PRIVATE).edit {
                putInt("code", info.versionCode)
                putString("name", info.versionName)
                putString("url", info.apkUrl)
                putLong("size", info.apkSize)
                putString("page", info.pageUrl)
                putLong("at", System.currentTimeMillis())
            }
        }
    }

    private fun clearCached(context: Context) {
        runCatching {
            context.getSharedPreferences(CACHE_PREFS, Context.MODE_PRIVATE)
                .edit { clear() }
        }
    }

    private fun loadCached(context: Context): UpdateInfo? = runCatching {
        val p = context.getSharedPreferences(CACHE_PREFS, Context.MODE_PRIVATE)
        val at = p.getLong("at", 0L)
        // Umur negatif (jam mundur sesudah cache ditulis) juga basi
        // (issue #1776): pola yang sama dengan TlsCompat.isCacheFresh —
        // tanpa ini stempel masa depan membuat cache dianggap segar
        // sampai jam perangkat melewati stempel itu + 24 jam.
        val age = System.currentTimeMillis() - at
        if (at <= 0L || age < 0L || age > CACHE_MAX_AGE_MS) return null
        val code = p.getInt("code", 0)
        val url = p.getString("url", "").orEmpty()
        val name = p.getString("name", "").orEmpty()
        if (!isValidCachedUpdate(code, name) ||
            !isOfficialReleaseDownloadUrl(url)
        ) return null
        UpdateInfo(
            code,
            name,
            url,
            p.getLong("size", 0L),
            // Cache lama (sebelum validasi #1685) bisa menyimpan halaman
            // asing: kosongkan bila tak resmi, seperti bestFromRelease.
            p.getString("page", "").orEmpty().let {
                if (isOfficialReleasePageUrl(it)) it else ""
            }
        )
    }.getOrNull()

}
