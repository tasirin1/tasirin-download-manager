package com.tasirin.httpdownloadmanager.data

import org.json.JSONArray
import org.json.JSONObject
import com.tasirin.httpdownloadmanager.util.FileNames
import java.util.Locale

/** Serialisasi daftar unduhan ke/dari JSON — murni JVM (tanpa Android),
 *  supaya roundtrip bisa diuji unit di CI. Format JSON identik dengan versi
 *  lama agar data prefs tetap terbaca (tidak perlu migrasi). */
object DownloadItemCodec {

    // Plafon segmen yang diterima jalur muat (issue #733): rencana sah
    // paling banyak 8 segmen (jepit segmentCount di StoragePrefs), jadi
    // 64 memberi ruang kepala besar tanpa membuka alokasi raksasa.
    private const val MAX_DECODED_SEGMENT_INDEX = 64
    private const val MAX_DECODED_SEGMENTS = 64

    // Plafon entri yang DISAPU saat decode (issue #2373): plafon
    // hasil saja tak membatasi kerja — array invalid raksasa tetap
    // diiterasi penuh tiap muat. Sapu paling banyak 16x plafon hasil.
    private const val MAX_SCANNED_MIRRORS = 256
    private const val MAX_SCANNED_SEGMENTS = 1024

    // Plafon jumlah item hasil decode + entri yang disapu
    // (issue #2594): produsen sah membatasi antrean aktif 200 dan
    // riwayat non-monitor 200, tetapi item termonitor dikecualikan
    // dari prune dan blob pra-plafon bisa lebih besar — 1024
    // memberi ruang kepala >2x gabungan sah itu tanpa membiarkan
    // blob puluhan ribu entri di-parse tiga kali per load
    // (decode + countDropped + readStoredCreds) dan ditulis ulang
    // tiap save. Sapu 4096 = 4x plafon hasil, sejajar pola
    // mirror/segmen di atas: plafon hasil saja tak membatasi
    // kerja atas array invalid raksasa. Entri di atas plafon
    // dipangkas sengaja (bukan degradasi): countDropped tidak
    // menghitungnya, jadi save berikutnya menyusutkan blob
    // alih-alih terblokir selamanya.
    const val MAX_DECODED_ITEMS = 1024
    const val MAX_SCANNED_ITEMS = 4096

    // Plafon kelayakan byte progres tersimpan (issue #1058): 2^40.
    private const val MAX_PLAUSIBLE_PROGRESS_BYTES = 1L shl 40

    // Plafon panjang pesan error tersimpan (issue #1675): handleFailure
    // dulu menyimpan pesan exception APA ADANYA ke item.error dan codec
    // menulisnya verbatim ke blob JSON antrean — server nakal bisa
    // membalas Content-Range malformed puluhan KB yang lalu tersimpan
    // utuh dan ditulis ulang tiap save (termasuk flush sinkron di main
    // thread). 500 char jauh di atas pesan terpanjang buatan aplikasi
    // (~160 char untuk checksum mismatch) tapi membatasi gembung blob;
    // pemangkasan sadar-surrogate lewat FileNames.take.
    const val MAX_ERROR_CHARS = 500

    // Plafon panjang admission tambah unduhan (issue #2169): URL/
    // header/postBody raksasa dulu tersimpan verbatim di blob antrean
    // dan ditulis ulang tiap flushSave; tiap retry POST mengalokasi
    // ulang seluruh body di RAM (postBody.toByteArray di engine).
    // Angka dipilih sejajar preseden repo (cap error 500 char #1675,
    // cap nama file 200 char FileNames.kt:75) dan jauh di bawah
    // langit-langit jalur remote (total form 4 MB, HttpBody.kt):
    // URL 2048 char = batas praktis umum URL (server/browser), jauh
    // di atas URL unduhan sah termasuk token tanda tangan CDN
    // (ratusan char); header 8192 char total = ruang kepala besar
    // untuk Cookie/Referer hasil ekstraksi (biasanya < 4 KiB);
    // postBody 65536 char (64 KiB) = 10-100x body POST sah (form
    // kecil), dan worst-case UTF-8 ~256 KiB byte — satu item tak
    // pernah mendekati langit-langit form 4 MB sendirian.
    // Checksum 512 char (issue #2202, sisa #2169): checksum sah
    // paling panjang adalah label ("sha256:", 7 char) + 64 hex
    // SHA-256 = 71 char — 512 char berarti ~7x ruang kepala untuk
    // format berlabel/ber-spasi ala sha256sum, sementara string
    // MB-an dari klien remote yang bug/loop tak lagi bisa menanam
    // dirinya ke blob antrean.
    // ETag 512 char (issue #2203): ETag sah adalah validator
    // ber-tanda-kutip yang pendek (S3 ~32 hex + "-N", CDN opaque
    // biasanya < 200 char) — 512 char berarti >2x ruang kepala,
    // sementara header ETag MB-an dari server nakal/buggy tak lagi
    // tersimpan verbatim ke blob antrean.
    // Jumlah mirror 16 (issue #2233, residu #2204): mirror adalah
    // satu-satunya daftar tak berplafon — segmen dicap 64, failedUrls
    // dicap 256, riwayat dicap 200. 16 = 4x lipat kebutuhan wajar
    // (failover praktis memakai 1-3 mirror) namun worst-case per item
    // hanya 16 x 2048 char = 32 KiB, ~30x lebih kecil dari contoh
    // 500 mirror di issue. Kelebihan dibuang (bukan ditolak): mirror
    // adalah cadangan opsional, jadi membuang yang lewat plafon tak
    // merusak penambahan — sejajar mirror non-http / literal
    // berbahaya yang sudah dibuang filter admission.
    // Username/password 256 char (issue #2235, pola #2169/#2202):
    // kredensial sah pendek (nama pengguna + token < 100 char) —
    // 256 berarti >2x ruang kepala, sementara tempelan MB-an tak
    // lagi bisa menggembungkan blob (keduanya ikut dienkripsi
    // ≈ 4/3x di blob, dan di-encode Base64 tiap attempt).
    // Admission MENOLAK (bukan memangkas): pemangkasan diam-diam
    // akan merusak permintaan (URL terpotong = resource lain, body
    // terpotong = POST gagal). Dipakai checkAddLengthLimits
    // (QueueOrder.kt) dan baca defensif parseItem di bawah.
    const val MAX_ADD_URL_CHARS = 2048
    const val MAX_ADD_HEADERS_CHARS = 8_192
    const val MAX_ADD_POST_BODY_CHARS = 65_536
    const val MAX_ADD_CHECKSUM_CHARS = 512
    const val MAX_ADD_AUTH_CHARS = 256
    const val MAX_ETAG_CHARS = 512
    const val MAX_MIRRORS_PER_ITEM = 16
    // Plafon field string lain di decode (issue #2299, residu
    // #2235/#2233): id/replacesItemId UUID 36 char, nama berkas
    // sah <=255 byte, path/URI sah jauh di bawah 4096. Nilai lewat
    // plafon dibuang/dipangkas per field (pola auth/etag), bukan
    // menggugurkan item — kecuali id raksasa = entri korup.
    const val MAX_ID_CHARS = 128
    const val MAX_FILE_NAME_CHARS = 512
    // Plafon decode path/URI 8192 (issue #2478): destination
    // admission dibatasi 4096, tetapi filePath/contentUri hasil
    // gabungan tujuan + nama berkas bisa melewati 4096 dan dulu
    // dibuang senyap saat muat berikutnya.
    const val MAX_PATH_CHARS = 8192
    const val MAX_ADD_PATH_CHARS = 4096

    // Plafon DECODE field terenkripsi (issue #2468): yang tersimpan di
    // blob bukan plaintext melainkan hasil Crypto.encrypt — "v1:" +
    // Base64(IV 12 byte) + ":" + Base64(ciphertext+tag GCM 16 byte),
    // atau fallback "plain:" + plaintext. Menilai nilai tersimpan
    // dengan plafon admission plaintext membuang item sah (header
    // 6114+ byte, postBody 49122+ byte, auth 162+ byte) dan memicu
    // degradedLoad yang membekukan semua save. Plafon tersimpan
    // dihitung dari plaintext maksimum yang sah: UTF-8 terburuk
    // 3 byte/char (BMP; pasangan surrogate 2 byte/char), jadi
    // panjang v1: maksimum = 20 + 4*ceil((3*cap+16)/3). Nilai legacy
    // tanpa prefix tetap dinilai plafon plaintext apa adanya.
    // Aritmetika Long + saturasi (perbaikan CI maraton 4):
    // plafon default shouldRestoreStored adalah Int.MAX_VALUE,
    // dan plainCap + 6 / 3 * plainCap dalam Int meluap jadi
    // negatif sehingga plaintext pendek divonis melewati plafon
    // dan kredensial yang dikosongkan bangkit lagi (issue #2708).
    internal fun maxStoredEncryptedChars(plainCap: Int): Int =
        minOf(20L + 4L * ((3L * plainCap + 16L + 2L) / 3L), Int.MAX_VALUE.toLong())
            .toInt()

    internal fun storedFieldWithinCap(value: String, plainCap: Int): Boolean = when {
        value.startsWith("v1:") -> value.length <= maxStoredEncryptedChars(plainCap)
        value.startsWith("plain:") -> value.length.toLong() <= plainCap.toLong() + 6L
        else -> value.length <= plainCap
    }

    // Nilai progres blob utama di luar 0..plafon pasti korup (issue
    // #1095, menyelaraskan parseItem dengan overlayProgress #1058):
    // nolkan agar tak lolos ke tampilan/engine dan tak ikut ter-encode
    // ulang pada save berikutnya. Jalur resume sendiri sudah aman —
    // resumeAction memvonis RESTART bila berkas parsial nyata lebih
    // kecil dari catatan — jadi ini murni pengerasan parse.
    private fun plausibleProgress(raw: Long): Long =
        if (raw in 0..MAX_PLAUSIBLE_PROGRESS_BYTES) raw else 0

    /** Cap waktu tersimpan (issue #2558): stempel masa depan raksasa
     *  dari blob korup/hand-edit selalu menang sortir keterkinian
     *  prune riwayat dan mengusir riwayat sah selamanya. Waktu
     *  sesudah sekarang dijepit ke sekarang; tak positif tetap 0
     *  (pemanggil addedAt menggantinya dengan waktu decode).
     *  Murni; ekspektasi dibuktikan port Python 1:1. */
    internal fun cappedTimestamp(raw: Long, now: Long): Long = when {
        raw <= 0 -> 0
        raw > now -> now
        else -> raw
    }

    fun encode(items: List<DownloadItem>): String {
        val arr = JSONArray()
        items.forEach { item ->
            val o = JSONObject()
            o.put("id", item.id)
            o.put("url", item.url)
            o.put("fileName", item.fileName)
            o.put("state", item.state.name)
            o.put("bytesDownloaded", item.bytesDownloaded)
            o.put("totalBytes", item.totalBytes)
            item.error?.let { o.put("error", it) }
            item.contentUri?.let { o.put("contentUri", it) }
            item.filePath?.let { o.put("filePath", it) }
            o.put("addedAt", item.addedAt)
            o.put("finishedAt", item.finishedAt)
            o.put("nameIsCustom", item.nameIsCustom)
            o.put("autoResume", item.autoResume)
            o.put("username", item.username)
            o.put("password", item.password)
            o.put("headers", item.headers)
            o.put("destination", item.destination)
            o.put("folderPath", item.folderPath)
            o.put("speedLimitKbps", item.speedLimitKbps)
            o.put("priority", item.priority)
            o.put("checksum", item.checksum)
            o.put("checksumVerified", item.checksumVerified)
            val mirrorArr = JSONArray()
            item.mirrors.forEach { mirrorArr.put(it) }
            o.put("mirrors", mirrorArr)
            o.put("monitor", item.monitor)
            o.put("replacesItemId", item.replacesItemId)
            o.put("method", item.method)
            o.put("postBody", item.postBody)
            o.put("etag", item.etag)
            val segArr = JSONArray()
            item.segments.forEach { seg ->
                val so = JSONObject()
                so.put("index", seg.index)
                so.put("start", seg.start)
                so.put("end", seg.end)
                so.put("downloaded", seg.downloaded)
                segArr.put(so)
            }
            o.put("segments", segArr)
            o.put("preferredHeight", item.preferredHeight)
            if (item.preferredAudioLang.isNotEmpty()) o.put("preferredAudioLang", item.preferredAudioLang)
            o.put("progressPercentOverride", item.progressPercentOverride)
            if (item.retryCount > 0) o.put("retryCount", item.retryCount)
            if (item.networkPauseCycles > 0) o.put("networkPauseCycles", item.networkPauseCycles)
            if (item.networkPauseBytes > 0) o.put("networkPauseBytes", item.networkPauseBytes)
            if (item.totalBytesEstimated) o.put("totalBytesEstimated", true)
            if (item.publishedToFallback) o.put("publishedToFallback", true)
            if (item.movedSourceLeft) o.put("movedSourceLeft", true)
            if (item.movedSidecarFailed) o.put("movedSidecarFailed", true)
            if (item.addedViaRemote) o.put("addedViaRemote", true)
            arr.put(o)
        }
        return arr.toString()
    }

    /** Parse daftar dari JSON; satu entry korup tidak menghapus daftar
     *  (entry itu dilewati). Bila coerceActiveToPaused, download yang sedang
     *  berjalan saat proses restart dianggap dijeda. Antrean PENDING bukan
     *  status berjalan sehingga dibiarkan agar queue lanjut otomatis. */
    fun decode(raw: String, coerceActiveToPaused: Boolean = true): List<DownloadItem> {
        val arr = runCatching { JSONArray(raw) }.getOrNull() ?: return emptyList()
        return decode(arr, coerceActiveToPaused)
    }

    /** Varian array: pemanggil yang sudah memegang JSONArray terparse (mis.
     *  DownloadRepository.load yang butuh panjang + kredensial dari blob yang
     *  sama) tak perlu parse ulang blob besar yang sama berkali-kali. */
    fun decode(arr: JSONArray, coerceActiveToPaused: Boolean = true): List<DownloadItem> =
        decodeWithStoredAuthOverflow(arr, coerceActiveToPaused).first

    /** Decode + auth tersimpan yang melewati plafon decode
     *  (issue #2708): username/password raksasa dibuang dari
     *  item, tetapi blob tersimpannya wajib dipertahankan
     *  repository agar save pertama tak menghapusnya permanen.
     *  Hanya dari entri valid pertama per id yang sama dengan
     *  hasil decode (validitas/dedupe/plafon selaras #2644). */
    internal fun decodeWithStoredAuthOverflow(
        arr: JSONArray,
        coerceActiveToPaused: Boolean = true
    ): Pair<List<DownloadItem>, Map<String, Pair<String, String>>> {
        val items = mutableListOf<DownloadItem>()
        val overflow = mutableMapOf<String, Pair<String, String>>()
        val seenIds = HashSet<String>()
        for (i in 0 until minOf(arr.length(), MAX_SCANNED_ITEMS)) {
            if (items.size >= MAX_DECODED_ITEMS) break
            val obj = arr.optJSONObject(i)
            val item = parseItem(obj, coerceActiveToPaused) ?: continue
            // Id duplikat dari blob korup/asing (issue #942): engine
            // menilai per-id dengan first-match, jadi duplikat kedua
            // akan membeku permanen dan remove(id) menghapus daftarnya
            // tanpa menghapus berkasnya. Pertahankan entri pertama per
            // id — konsisten semantik engine — dan lewati sisanya,
            // sejajar postur defensif codec (#733/#748).
            if (!seenIds.add(item.id)) continue
            items.add(item)
            val rawUser = obj?.optString("username").orEmpty()
            val rawPass = obj?.optString("password").orEmpty()
            val userOver = !storedFieldWithinCap(rawUser, MAX_ADD_AUTH_CHARS)
            val passOver = !storedFieldWithinCap(rawPass, MAX_ADD_AUTH_CHARS)
            if (userOver || passOver) {
                overflow[item.id] =
                    (if (userOver) rawUser else "") to
                        (if (passOver) rawPass else "")
            }
        }
        return items to overflow
    }

    /** Jumlah entri blob yang hilang saat decode: gagal parse ATAU id
     *  duplikat (issue #1673). Dipakai load untuk menandai degradasi
     *  SEBAGIAN — sebelumnya hanya kehilangan TOTAL yang terdeteksi
     *  (`items.isEmpty() && arr.length() != 0`), sehingga satu entri
     *  korup hilang diam-diam dan save berikutnya menimpa blob. Duplikat
     *  ikut dihitung karena decode hanya mempertahankan entri pertama
     *  per id (#942), jadi entri kedua juga data yang hilang. */
    fun countDropped(arr: JSONArray): Int {
        var dropped = 0
        var kept = 0
        val seenIds = HashSet<String>()
        // Jendela sapu yang sama dengan decode (issue #2594):
        // entri di luar jendela / di atas plafon hasil adalah
        // pemangkasan sengaja, bukan kehilangan korup — menghitungnya
        // sebagai dropped menandai degradasi dan memblokir save
        // yang justru menyusutkan blob raksasa itu.
        for (i in 0 until minOf(arr.length(), MAX_SCANNED_ITEMS)) {
            if (kept >= MAX_DECODED_ITEMS) break
            val item = parseItem(arr.optJSONObject(i), coerceActiveToPaused = true)
            if (item == null) {
                dropped++
                continue
            }
            if (!seenIds.add(item.id)) dropped++ else kept++
        }
        return dropped
    }

    private fun parseItem(o: JSONObject?, coerceActiveToPaused: Boolean): DownloadItem? {
        if (o == null) return null
        return runCatching {
            // State tak dikenal berarti entri korup: lewati entri ini saja
            // (sesuai kontrak tes) agar tidak meracuni daftar dan lapisan hilir.
            val rawState = DownloadState.valueOf(o.getString("state"))
            // Hanya DOWNLOADING yang di-coerce: PENDING adalah antrean sah
            // yang harus lanjut otomatis setelah restart, bukan ikut dijeda.
            val state = if (coerceActiveToPaused && rawState == DownloadState.DOWNLOADING) {
                DownloadState.PAUSED
            } else {
                rawState
            }
            // Entri tanpa id/url atau byte negatif adalah data korup:
            // lewati agar tidak meracuni daftar dan lapisan hilir.
            val id = o.optString("id")
            val url = o.optString("url")
            if (id.isBlank() || id.length > MAX_ID_CHARS || url.isBlank()) return null
            // Nilai raksasa dari blob lama dilewati utuh (issue #2169):
            // memangkas URL/header/postBody akan merusak permintaannya
            // (URL terpotong = resource lain, body terpotong = POST
            // gagal), jadi entri seperti itu diperlakukan sebagai korup
            // dan dilewati — sejajar kebijakan entri korup di atas dan
            // plafon error #1675. Admission baru mencegah nilai sebesar
            // ini masuk lagi, jadi entri yang dilewati di sini hanya
            // bisa berasal dari blob pra-perbaikan / hand-edit.
            // Checksum ikut sejak issue #2202 (sisa #2169): nilai di
            // atas 512 char tak pernah bisa jadi checksum sah
            // (parseChecksum hanya membaca token pertama, maks 64 hex
            // + label), jadi entri ber-checksum raksasa dilewati utuh
            // seperti URL/header/postBody — bukan dipangkas, karena
            // checksum terpotong akan memverifikasi hash yang salah.
            if (url.length > MAX_ADD_URL_CHARS) return null
            val headers = o.optString("headers")
            val postBody = o.optString("postBody")
            val checksum = o.optString("checksum")
            // headers/postBody dinilai sebagai nilai TERSIMPAN
            // (ciphertext/plain:/legacy), bukan plaintext (issue
            // #2468); checksum tak terenkripsi, plafonnya apa adanya.
            if (!storedFieldWithinCap(headers, MAX_ADD_HEADERS_CHARS) ||
                !storedFieldWithinCap(postBody, MAX_ADD_POST_BODY_CHARS) ||
                checksum.length > MAX_ADD_CHECKSUM_CHARS
            ) return null
            // totalBytes dihitung dulu: parseSegments memakainya untuk
            // menilai ujung rencana (issue #1674).
            val totalBytes = plausibleProgress(o.optLong("totalBytes", 0))
            val decodeNow = System.currentTimeMillis()
            DownloadItem(
                id = id,
                url = url,
                // Nama dari blob diselaraskan seperti admission
                // (issue #2597): bidi/kontrol/separator dinetralkan
                // agar ekstensi tak tersamar dan log tak terinjeksi;
                // nama kosong tetap "unknown" (issue #2478).
                fileName = decodedFileName(o.optString("fileName", "unknown")),
                state = state,
                bytesDownloaded = plausibleProgress(o.optLong("bytesDownloaded", 0)),
                totalBytes = totalBytes,
                // Pesan error raksasa dari blob lama dipangkas saat decode
                // (issue #1675): tanpa ini nilai yang pernah tersimpan
                // utuh sebelum plafon ikut ter-encode ulang selamanya.
                error = decodedError(o.optString("error")),
                contentUri = o.optString("contentUri")
                    .takeIf { it.length <= MAX_PATH_CHARS }?.ifEmpty { null },
                filePath = o.optString("filePath")
                    .takeIf { it.length <= MAX_PATH_CHARS }?.ifEmpty { null },
                // Blob tanpa addedAt / bernilai tak positif (korup atau
                // format lama) diganti waktu decode (issue #1391):
                // default model adalah waktu pembuatan, jadi 0 di sini
                // membuat item tampil berumur sejak epoch di UI/sortir.
                addedAt = cappedTimestamp(o.optLong("addedAt", 0), decodeNow)
                    .takeIf { it > 0 } ?: decodeNow,
                // Tiga field hitungan/waktu dijepit minimal 0 (issue
                // #1752): blob korup/hand-edit bisa memuat negatif —
                // finishedAt negatif tampil sebagai selesai-sejak-epoch,
                // speedLimitKbps negatif dan retryCount negatif tak
                // bermakna; sejajar penjaga field byte #1095.
                finishedAt = cappedTimestamp(o.optLong("finishedAt", 0), decodeNow),
                nameIsCustom = o.optBoolean("nameIsCustom", false),
                autoResume = o.optBoolean("autoResume", false),
                // Username/password raksasa dari blob lama dibuang
                // (issue #2235, pola buang #2203): kredensial terpotong
                // tak pernah mengautentikasi, jadi dibuang = dianggap
                // tak ada kredensial — bukan dipangkas.
                username = o.optString("username")
                    .takeIf { storedFieldWithinCap(it, MAX_ADD_AUTH_CHARS) }.orEmpty(),
                password = o.optString("password")
                    .takeIf { storedFieldWithinCap(it, MAX_ADD_AUTH_CHARS) }.orEmpty(),
                headers = headers,
                destination = o.optString("destination")
                    .takeIf { it.length <= MAX_PATH_CHARS }.orEmpty(),
                folderPath = o.optString("folderPath")
                    .takeIf { it.length <= MAX_PATH_CHARS }.orEmpty(),
                // Plafon hitungan sejajar produsen sah (issue #2558):
                // speed limit admission/prefs 0..100_000, prioritas
                // hanya -1/0/1 di UI dan remote.
                speedLimitKbps = o.optInt("speedLimitKbps", 0).coerceIn(0, 100_000),
                priority = o.optInt("priority", 0).coerceIn(-1, 1),
                checksum = checksum,
                // Lencana verifikasi dari blob hanya dipercaya
                // bila item selesai dan checksum tersimpan adalah
                // SHA-256 sah (issue #2597): flag mentah tanpa
                // checksum kuat adalah lencana palsu.
                checksumVerified = decodedChecksumVerified(
                    o.optBoolean("checksumVerified", false), state, checksum
                ),
                mirrors = parseStringList(o.optJSONArray("mirrors")),
                // Method asing dari blob (issue #2299) dinormalkan:
                // engine hanya mengenal GET/POST.
                // Method huruf kecil dari blob lama/hand-edit tetap
                // POST (issue #2478), bukan berubah GET senyap.
                method = if (o.optString("method", "GET").trim()
                        .equals("POST", ignoreCase = true)
                ) "POST" else "GET",
                postBody = postBody,
                monitor = o.optBoolean("monitor", false),
                replacesItemId = o.optString("replacesItemId", "")
                    .takeIf { it.length <= MAX_ID_CHARS }.orEmpty(),
                // ETag raksasa dari blob lama dibuang (issue #2203):
                // ETag adalah validator — memangkasnya akan membuat
                // nilai itu tak pernah cocok saat perbandingan
                // resume/monitor, sehingga resume yang sah malah
                // diinvalidasi. Dibuang = dianggap tak ada ETag,
                // resume berjalan tanpa perbandingan seperti sebelum
                // ada ETag tersimpan.
                etag = o.optString("etag").takeIf { it.length <= MAX_ETAG_CHARS }.orEmpty(),
                segments = parseSegments(o, totalBytes),
                preferredHeight = o.optInt("preferredHeight", 0),
                preferredAudioLang = o.optString("preferredAudioLang"),
                progressPercentOverride = o.optInt("progressPercentOverride", -1)
                    .coerceIn(-1, 100),
                retryCount = o.optInt("retryCount", 0).coerceIn(0, 10_000),
                networkPauseCycles = o.optInt("networkPauseCycles", 0)
                    .coerceIn(0, 10_000),
                networkPauseBytes = plausibleProgress(
                    o.optLong("networkPauseBytes", 0)
                ),
                totalBytesEstimated = o.optBoolean("totalBytesEstimated", false),
                publishedToFallback = o.optBoolean("publishedToFallback", false),
                movedSourceLeft = o.optBoolean("movedSourceLeft", false),
                movedSidecarFailed = o.optBoolean("movedSidecarFailed", false),
                addedViaRemote = o.optBoolean("addedViaRemote", false)
            )
        }.getOrNull()
    }

    private val SHA256_LABEL_RE = Regex("^sha-?256\\s*:\\s*", RegexOption.IGNORE_CASE)
    private val WHITESPACE_RE = Regex("\\s+")
    private val RESERVED_NAMES = setOf(
        "CON", "PRN", "AUX", "NUL",
        "COM1", "COM2", "COM3", "COM4", "COM5", "COM6", "COM7", "COM8", "COM9",
        "LPT1", "LPT2", "LPT3", "LPT4", "LPT5", "LPT6", "LPT7", "LPT8", "LPT9"
    )

    /** Nama berkas dari blob diselaraskan ke aturan admission
     *  (issue #2597): separator, kontrol ISO C0/C1, pemformat arah
     *  Unicode, dan karakter terlarang Windows diganti '_'
     *  (cermin FileNames.safe), awalan ".." dan nama reserved
     *  dinetralkan. Sengaja TANPA pangkas 200 char safe(): nama
     *  sah sesudah sufiks unik bisa sampai 255 byte, dan
     *  memangkasnya saat muat memutus kaitan ke berkas/.part di
     *  disk. Plafon byte filesystem 255 tetap ditegakkan
     *  (issue #2643): 512 char CJK = 1536 byte dulu lolos dan
     *  gagal ENAMETOOLONG sebagai kunci .part/nama terbit.
     *  Murni; ekspektasi dibuktikan port Python 1:1. */
    /** Pesan error dari blob disanitasi (issue #2709):
     *  kontrol, newline, bidi, dan pemformat tak terlihat
     *  diganti spasi agar tak menypoofing tampilan status di
     *  UI/notifikasi/log; plafon panjang tetap berlaku.
     *  Murni; ekspektasi dibuktikan port Python 1:1. */
    internal fun decodedError(raw: String): String? {
        if (raw.isEmpty()) return null
        val sb = StringBuilder(minOf(raw.length, MAX_ERROR_CHARS))
        var i = 0
        // Berhenti begitu keluaran mencapai plafon (issue
        // #2769): hasil akhir hanya take(MAX) lalu trim, jadi
        // menyapu sisa string raksasa tak mengubah hasil —
        // dulu error MB-an disanitasi penuh dua kali per load.
        while (i < raw.length && sb.length < MAX_ERROR_CHARS) {
            val cp = Character.codePointAt(raw, i)
            val bad = cp < 0x20 || cp in 0x7F..0x9F ||
                cp == 0x061C || cp == 0xFEFF || cp == 0x2060 ||
                cp == 0x00AD || cp == 0x034F ||
                cp in 0x200B..0x200F || cp in 0x2028..0x202E ||
                cp in 0x2066..0x206F || cp in 0xFFF9..0xFFFB ||
                // Variation selector + pemformat tak terlihat
                // lain (issue #2738).
                cp in 0xFE00..0xFE0F || cp in 0xE0100..0xE01EF ||
                cp in 0x180B..0x180E || cp == 0x202F || cp == 0x205F ||
                cp == 0xE0001 || cp in 0xE0020..0xE007F
            if (bad) sb.append(' ') else sb.appendCodePoint(cp)
            i += Character.charCount(cp)
        }
        return FileNames.take(sb.toString(), MAX_ERROR_CHARS)
            .trim().ifEmpty { null }
    }

    internal fun decodedFileName(raw: String): String {
        val capped = FileNames.take(raw, MAX_FILE_NAME_CHARS)
        val sb = StringBuilder(capped.length)
        var idx = 0
        while (idx < capped.length) {
            val cp = Character.codePointAt(capped, idx)
            val c = capped[idx]
            if (c == '/' || c == '\\' || c.isISOControl() ||
                c in '\u200E'..'\u200F' || c in '\u202A'..'\u202E' ||
                c == '\u061C' || c in '\u200B'..'\u200D' ||
                c == '\uFEFF' || c in '\u2028'..'\u2029' ||
                c in '\u2066'..'\u206F' || c == '\u2060' ||
                c == '\u00AD' || c == '\u034F' ||
                c in '\uFFF9'..'\uFFFB' ||
                c in '\uFE00'..'\uFE0F' || cp in 0xE0100..0xE01EF ||
                c in '\u180B'..'\u180E' || c == '\u202F' || c == '\u205F' ||
                cp == 0xE0001 || cp in 0xE0020..0xE007F ||
                c == ':' || c == '*' || c == '?' || c == '"' ||
                c == '<' || c == '>' || c == '|'
            ) sb.append('_') else sb.appendCodePoint(cp)
            idx += Character.charCount(cp)
        }
        var clean = sb.toString().trim().trimEnd('.', ' ')
        if (clean.isEmpty() || clean == "." || clean == "..") return "unknown"
        if (clean.startsWith(".")) clean = "_$clean"
        val base = clean.substringBefore('.').trimEnd('.', ' ')
            .uppercase(Locale.ROOT)
        if (base in RESERVED_NAMES) clean = "_$clean"
        // Plafon byte 255, ekstensi dipertahankan (issue #2643);
        // basis terpotong habis diganti '_' (issue #2838).
        return FileNames.capNameBytes(clean, 255)
    }

    /** Checksum tersimpan adalah SHA-256 sah (issue #2597):
     *  cermin semantik parseChecksum engine untuk algoritma kuat
     *  saja — label sha256:/sha-256: opsional, token pertama 64
     *  hex (ekor nama berkas ala sha256sum diabaikan), atau hex
     *  berkelompok-spasi yang gabungannya 64. Murni. */
    internal fun isSha256Checksum(raw: String): Boolean {
        val clean = raw.trim()
        val rest = SHA256_LABEL_RE.find(clean)
            ?.let { clean.substring(it.value.length) } ?: clean
        val tokens = rest.trim().split(WHITESPACE_RE).filter { it.isNotEmpty() }
        if (tokens.isEmpty()) return false
        var candidate = tokens[0]
        if (tokens.size > 1 && candidate.length != 64) {
            val joined = tokens.joinToString("")
            if (joined.length == 64 && joined.all {
                    it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F'
                }
            ) candidate = joined
        }
        return candidate.length == 64 && candidate.all {
            it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F'
        }
    }

    /** Flag checksumVerified dari blob hanya dipercaya untuk item
     *  COMPLETED ber-checksum SHA-256 sah (issue #2597). Murni. */
    internal fun decodedChecksumVerified(
        flag: Boolean,
        state: DownloadState,
        checksum: String
    ): Boolean = flag && state == DownloadState.COMPLETED &&
        isSha256Checksum(checksum)

    private fun parseStringList(arr: JSONArray?): List<String> {
        if (arr == null) return emptyList()
        return runCatching {
            buildList {
                for (j in 0 until minOf(arr.length(), MAX_SCANNED_MIRRORS)) {
                    val v = arr.optString(j)
                    // Mirror raksasa dari blob lama dibuang per entri
                    // (issue #2169): mirror adalah cadangan opsional,
                    // jadi membuang yang lewat plafon tak merusak item
                    // — sejajar entri kosong yang dilewati di sini.
                    // Jumlah mirror dicap (issue #2233): blob hand-edit
                    // berisi ribuan mirror dipangkas ke 16 pertama yang
                    // sah — sisanya dibuang, itemnya tetap terbaca.
                    if (v.isNotBlank() && v.length <= MAX_ADD_URL_CHARS) add(v)
                    if (size >= MAX_MIRRORS_PER_ITEM) break
                }
            }
        }.getOrDefault(emptyList())
    }

    /** Parse SATU entri segmen; null = entri dilewati (tipe salah ATAU
     *  nilai invalid — semantik lewati yang sama, issue #1057). */
    private fun parseSegmentEntry(so: JSONObject): DownloadSegment? {
        val index = so.getInt("index")
        val start = so.getLong("start")
        val end = so.getLong("end")
        val downloaded = so.getLong("downloaded")
        // Entri segmen korup (negatif/terbalik) dilewati agar tidak
        // meracuni resume multi-segmen; segmen valid tetap dipakai.
        if (index < 0 || start < 0 || end < start || downloaded < 0) return null
        // Batas ketangguhan muat (issue #733): segmen buatan
        // aplikasi selalu <= 8 (jepit segmentCount di prefs),
        // jadi index/jumlah di luar plafon ini pasti blob korup
        // atau asing. Tanpa batas, encodeProgress mengalokasi
        // LongArray sebesar index terbesar + 1 di tiap tick
        // simpan progres (index raksasa = OOM / luapan negatif).
        // downloaded juga dijepit ke panjang segmennya sendiri,
        // sejajar jepit overlayProgress di berkas ini.
        if (index > MAX_DECODED_SEGMENT_INDEX) return null
        // Panjang segmen inklusif dihitung jenuh: end-start+1
        // polos meluap membungkus ke Long.MIN_VALUE untuk
        // end = Long.MAX_VALUE, dan coerceAtMost lalu
        // mengembalikan downloaded negatif raksasa (issue
        // #748, sisa sudut #733).
        val segLen = end - start
        val maxDownloaded =
            if (segLen == Long.MAX_VALUE) Long.MAX_VALUE else segLen + 1
        return DownloadSegment(
            index, start, end,
            downloaded.coerceAtMost(maxDownloaded)
        )
    }

    private fun parseSegments(o: JSONObject, total: Long): List<DownloadSegment> {
        val parsed = runCatching {
            val segArr = o.getJSONArray("segments")
            buildList {
                for (j in 0 until minOf(segArr.length(), MAX_SCANNED_SEGMENTS)) {
                    if (size >= MAX_DECODED_SEGMENTS) break
                    // runCatching PER ENTRI (issue #1057): getJSONObject/
                    // getInt/getLong melempar pada kesalahan tipe, dan
                    // satu runCatching luar membuat SATU entri bertipe
                    // salah membuang seluruh rencana — berbeda dengan
                    // nilai invalid yang memang dilewati per entri.
                    // Kini keduanya dilewati per entri; validasi
                    // keseluruhan #1042 di bawah tetap yang memutuskan
                    // rencana akhir utuh atau dibuang.
                    val seg = runCatching {
                        parseSegmentEntry(segArr.getJSONObject(j))
                    }.getOrNull() ?: continue
                    add(seg)
                }
            }
        }.getOrDefault(emptyList())
        // Validasi KESELURUHAN rencana (issue #1042): per-entri valid tak
        // cukup — indeks duplikat membuat dua coroutine menulis berkas
        // .part yang sama, indeks hilang/tak berurutan membuat merge
        // mengambil parts yang salah, dan rentang tumpang tindih/gap
        // menggandakan/menghilangkan byte di hasil gabungan. Rencana
        // segmen sah selalu partisi persis [0,total): indeks 0..n-1 dan
        // tiap segmen mulai tepat sesudah segmen sebelumnya berakhir.
        // Rencana yang gagal dibuang SELURUHNYA (bukan diperbaiki
        // sebagian): runSegmented memperlakukan daftar kosong sebagai
        // "buat rencana baru", jadi resume mulai dari rencana bersih
        // alih-alih menerbitkan berkas korup berstatus COMPLETED.
        return if (isSegmentPlanValid(parsed, total)) parsed.sortedBy { it.index } else emptyList()
    }

    /** Rencana segmen sah = partisi persis: sesudah diurutkan menurut
     *  indeks, indeksnya 0..n-1 tanpa celah/duplikat, segmen pertama
     *  mulai di 0, dan tiap segmen mulai tepat di end+1 pendahulunya
     *  (tanpa tumpang tindih, tanpa gap). */
    private fun isSegmentPlanValid(segments: List<DownloadSegment>, total: Long): Boolean {
        if (segments.isEmpty()) return true
        val sorted = segments.sortedBy { it.index }
        var expectedStart = 0L
        for ((pos, seg) in sorted.withIndex()) {
            if (seg.index != pos) return false
            if (seg.start != expectedStart) return false
            if (pos < sorted.lastIndex) {
                if (seg.end == Long.MAX_VALUE) return false
                expectedStart = seg.end + 1
            }
        }
        // Ujung rencana wajib menutup [0,total) (issue #1674): komentar
        // di atas mengklaim partisi persis, tetapi segmen terakhir dulu
        // boleh berakhir di mana saja — rencana [0-99] untuk total 1000
        // lolos, begitu pula [0-999999999] (yang membuat .part
        // di-prealokasi raksasa sebelum server menolak Range). Total tak
        // diketahui (<= 0) = tak bisa dinilai, perilaku lama dipertahankan.
        // Segmen terakhir TERBUKA (end == Long.MAX_VALUE, warisan #748)
        // diterima, sejajar gerbang engine isSegmentPartitionValid (#1608)
        // yang menilainya menutupi sampai EOF.
        if (total > 0) {
            val lastEnd = sorted.last().end
            if (lastEnd != Long.MAX_VALUE && lastEnd != total - 1) return false
        }
        return true
    }

    /** Progres kompak (id -> bytes/total + downloaded per segmen) untuk
     *  persistensi berkala tanpa membangun JSON besar; dipakai
     *  DownloadRepository.saveProgress. Rincian segmen ("s", larik menurut
     *  index segmen) wajib ikut (issue #648): tanpa itu proses yang mati di
     *  tengah attempt segmen hanya memulihkan total byte, dan resume
     *  membuang progres segmen satu attempt walau berkas parsialnya utuh. */
    fun encodeProgress(
        items: List<DownloadItem>,
        generation: String? = null
    ): String {
        val o = JSONObject()
        // Generasi blob (issue #3051): token unik per tulis agar
        // marker utang invalidasi bisa dinilai terhadap blob yang
        // dituduhnya — marker basi sesudah blob segar ter-commit
        // tak lagi menghapus progres segar. Kunci cadangan ini
        // bukan id item; overlayProgress mengabaikannya.
        if (generation != null) o.put(PROGRESS_GENERATION_KEY, generation)
        items.forEach { item ->
            if (item.state == DownloadState.DOWNLOADING || item.state == DownloadState.PENDING ||
                (item.bytesDownloaded > 0 && item.state == DownloadState.PAUSED)
            ) {
                val entry = JSONObject()
                    .put("b", item.bytesDownloaded)
                    .put("t", item.totalBytes)
                // Indeks segmen in-memory dinilai ulang (issue
                // #2559): jalur decode membatasi 0..64, tetapi rencana
                // segmen engine yang bug bisa membawa indeks negatif
                // (crash) atau raksasa (alokasi LongArray raksasa di
                // jalur simpan progres berkala). Entri di luar rentang
                // dibuang; segmen sah tetap tersimpan.
                val validSegments = item.segments.filter {
                    it.index in 0..MAX_DECODED_SEGMENT_INDEX
                }
                if (validSegments.isNotEmpty()) {
                    val perIndex = LongArray(validSegments.maxOf { it.index } + 1)
                    validSegments.forEach { seg -> perIndex[seg.index] = seg.downloaded }
                    val segArr = JSONArray()
                    perIndex.forEach { segArr.put(it) }
                    entry.put("s", segArr)
                }
                o.put(item.id, entry)
            }
        }
        return o.toString()
    }

    /** Kunci cadangan generasi blob progres (issue #3051). */
    internal const val PROGRESS_GENERATION_KEY = "__gen"

    /** Generasi blob progres mentah (issue #3051); null untuk blob
     *  warisan tanpa generasi / tak ter-parse. */
    fun progressGenerationOf(progressRaw: String?): String? {
        if (progressRaw.isNullOrBlank()) return null
        return runCatching {
            JSONObject(progressRaw).optString(PROGRESS_GENERATION_KEY)
        }.getOrNull()?.ifEmpty { null }
    }

    /** Terapkan progres ringan di atas snapshot terakhir; hanya nilai yang
     *  lebih besar yang dipakai (progres tidak pernah mundur). */
    fun overlayProgress(items: List<DownloadItem>, progressRaw: String?): List<DownloadItem> {
        if (progressRaw.isNullOrBlank()) return items
        val prog = runCatching { JSONObject(progressRaw) }.getOrNull() ?: return items
        return items.map { item ->
            // Item terminal tak disentuh progres basi (issue #2478):
            // entri yang tertinggal dari sebelum selesai/gagal tak
            // boleh menaikkan byte item selesai di atas byte nyata.
            if (item.state == DownloadState.COMPLETED ||
                item.state == DownloadState.FAILED ||
                item.state == DownloadState.CANCELLED
            ) return@map item
            val p = prog.optJSONObject(item.id) ?: return@map item
            // Nilai progres wajib layak fisik (issue #1058): blob korup
            // {"b": Long.MAX_VALUE, "t": 0} dulu lolos utuh karena jepit
            // ke total hanya berlaku bila total diketahui — angka absurd
            // tampil di daftar dan ikut ter-encode ulang pada save
            // berikutnya. Plafon 2^40 byte (1 TiB) jauh di atas unduhan
            // terbesar realistis di perangkat sasaran (HP/TV box);
            // nilai di luar 0..plafon pasti korup dan diabaikan
            // (kembali ke nilai item sendiri).
            val bRaw = p.optLong("b", item.bytesDownloaded)
            val tRaw = p.optLong("t", item.totalBytes)
            val b = if (bRaw in 0..MAX_PLAUSIBLE_PROGRESS_BYTES) bRaw else item.bytesDownloaded
            val t = if (tRaw in 0..MAX_PLAUSIBLE_PROGRESS_BYTES) tRaw else item.totalBytes
            // Total dari blob progres adalah koreksi terbaru server
            // dan boleh MENYUSUT (issue #2478), bukan hanya tumbuh;
            // total tak diketahui (0) mempertahankan total item.
            // Bytes tidak pernah mundur di bawah nilai item, dan
            // dijepit ke total kecuali nilai item sendiri sudah di
            // atas total (over-report CDN ditangani progressPercent).
            val nt = if (t > 0) t else item.totalBytes
            val nb = maxOf(b, item.bytesDownloaded).let {
                if (nt > 0) maxOf(item.bytesDownloaded, minOf(it, nt)) else it
            }
            // Segmen: monoton per index seperti byte, dijepit ke panjang
            // segmennya sendiri — progres dari segmentasi lama yang lebih
            // besar tak boleh membuat segmen tampak melebihi ukurannya
            // (resumeAction tetap mendamaikan ulang terhadap berkas nyata).
            val segArr = p.optJSONArray("s")
            val nsegs = if (segArr != null && item.segments.isNotEmpty()) {
                item.segments.map { seg ->
                    if (seg.index in 0 until segArr.length()) {
                        // Panjang segmen inklusif dihitung jenuh seperti
                        // parseSegments (issue #748): end = Long.MAX_VALUE
                        // membuat +1 polos membungkus ke Long.MIN_VALUE
                        // dan minOf menghasilkan nilai negatif (issue #789).
                        val segLen = seg.end - seg.start
                        val cap = if (segLen == Long.MAX_VALUE) Long.MAX_VALUE else segLen + 1
                        val sv = minOf(segArr.optLong(seg.index, seg.downloaded), cap)
                        if (sv > seg.downloaded) seg.copy(downloaded = sv) else seg
                    } else {
                        seg
                    }
                }
            } else {
                item.segments
            }
            if (nb != item.bytesDownloaded || nt != item.totalBytes || nsegs != item.segments) {
                item.copy(bytesDownloaded = nb, totalBytes = nt, segments = nsegs)
            } else {
                item
            }
        }
    }
}
