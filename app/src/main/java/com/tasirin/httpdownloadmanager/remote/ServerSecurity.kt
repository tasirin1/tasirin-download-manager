package com.tasirin.httpdownloadmanager.remote

import android.content.Context
import android.os.Build
import android.os.Environment
import com.tasirin.httpdownloadmanager.util.Hex
import com.tasirin.httpdownloadmanager.util.Permissions
import com.tasirin.httpdownloadmanager.util.StoragePrefs
import com.tasirin.httpdownloadmanager.util.dirStillCanonical
import com.tasirin.httpdownloadmanager.util.sha256Hex
import java.io.File
import java.net.URLDecoder
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** Logika keamanan & validasi server remote yang murni (bisa diuji tanpa Android). */
object ServerSecurity {

    private val UPLOAD_ID_RE = Regex("^[A-Za-z0-9_-]{8,64}$")

    /** Aksi POST dari remote wajib lewat fetch/XHR; header ini memaksa
     *  request lintas situs melewati preflight CORS sebelum sampai server.
     *  GET pembuat ZIP juga dijaga: file ZIP ditulis ke disk (efek samping),
     *  sehingga tanpa header ini bisa dipicu CSRF via tag img/media. */
    fun isStateChangeAllowed(method: String, uri: String, requestedWith: String?): Boolean {
        if (method.equals("POST", ignoreCase = true)) {
            // Login dikecualikan dari syarat header (form polos), tetapi
            // dilindungi nonce HMAC di handler-nya (issue #1219).
            if (uri == "/api/login") return true
            return requestedWith == "XMLHttpRequest"
        }
        if (method.equals("GET", ignoreCase = true) && isHeaderRequiredGetUri(uri)) {
            return requestedWith == "XMLHttpRequest"
        }
        return true
    }

    /** Validasi header Host anti DNS-rebinding (issue #2266): domain
     *  penyerang yang resolve ke IP ponsel membuat browser korban
     *  menganggap request same-origin, menembus seluruh pertahanan
     *  CSRF (header XHR bisa dipasang, respons bisa dibaca) — apalagi
     *  bila PIN mati. Host yang sah untuk server LAN ini hanya IP
     *  literal, localhost, nama satu label, atau nama lokal
     *  (.local/.lan/.home/.internal/.home.arpa); domain publik
     *  bertitik lain ditolak. Murni, bisa diuji. */
    fun isHostHeaderAllowed(hostHeader: String?): Boolean {
        val h = hostHeader?.trim()?.lowercase(java.util.Locale.ROOT).orEmpty()
        if (h.isEmpty() || h.any { it.isWhitespace() || it in "/@\\" }) return false
        if (h.startsWith("[")) {
            val end = h.indexOf(']')
            if (end < 0) return false
            val inner = h.substring(1, end)
            val rest = h.substring(end + 1)
            if (rest.isNotEmpty()) {
                if (!rest.startsWith(":")) return false
                val port = rest.substring(1).toIntOrNull() ?: return false
                if (port !in 1..65535) return false
            }
            return ':' in inner && inner.all { it in "0123456789abcdef:." }
        }
        var name = h
        if (':' in h) {
            name = h.substringBeforeLast(':')
            val port = h.substringAfterLast(':').toIntOrNull() ?: return false
            if (port !in 1..65535 || ':' in name) return false
        }
        if (name.endsWith(".")) name = name.dropLast(1)
        if (name.isEmpty()) return false
        val parts = name.split('.')
        if (parts.size == 4 && parts.all { p -> p.isNotEmpty() && p.all { it.isDigit() } }) {
            return parts.all { p ->
                val v = p.toIntOrNull()
                v != null && v in 0..255 && v.toString() == p
            }
        }
        if (parts.any { p ->
                p.isEmpty() || p.startsWith("-") || p.endsWith("-") ||
                    !p.all { it.isLetterOrDigit() || it == '-' }
            }
        ) return false
        if (parts.size == 1) return true
        return when (parts.last()) {
            "local", "lan", "home", "internal" -> true
            "arpa" -> parts[parts.size - 2] == "home"
            else -> false
        }
    }

    /** GET yang wajib membawa header XHR: pembuat ZIP (efek samping disk) dan
     *  penerbit token unduh ZIP (tanpanya CSRF bisa mencetak token — walau
     *  token tak bisa dibaca lintas-origin tanpa CORS, tolak sejak awal). */
    fun isHeaderRequiredGetUri(uri: String): Boolean {
        val path = uri.substringBefore('?').trimEnd('/')
        return isZipSideEffectUri(uri) || path == "/api/zip_token"
    }

    /** Endpoint GET yang menulis file ZIP ke cache disk. */
    fun isZipSideEffectUri(uri: String): Boolean {
        val path = uri.substringBefore('?').trimEnd('/')
        return path == "/api/fs_zip" || path == "/api/media_zip"
    }

    /** Kunci target unduhan ZIP untuk ikatan token `zt` (issue
     *  #3056): token dicetak untuk SATU target persis — folder
     *  fs_zip atau himpunan token/path media_zip — sehingga token
     *  yang bocor/terbakar tak bisa memicu pembuatan ZIP path
     *  lain. Himpunan media diurutkan agar urutan parameter tak
     *  mengubah kunci. Null bila uri bukan endpoint ZIP atau
     *  targetnya kosong. Murni; nilai harapan dibuktikan port
     *  Python 1:1 (port-3056-zip-token-bind.py). */
    fun zipTokenTargetKey(
        uri: String,
        params: Map<String, List<String>>
    ): String? {
        val path = uri.substringBefore('?').trimEnd('/')
        return when (path) {
            "/api/fs_zip" -> params["path"]?.firstOrNull()
                ?.takeIf { it.isNotEmpty() }?.let { "fs:$it" }
            "/api/media_zip" -> {
                val tokens = params["tokens"]?.firstOrNull().orEmpty()
                    .split(',').filter { it.isNotEmpty() }
                    .distinct().sorted()
                val paths = params["paths"].orEmpty()
                    .filter { it.isNotEmpty() }.sorted()
                if (tokens.isEmpty() && paths.isEmpty()) {
                    null
                } else {
                    "media:" + tokens.joinToString(",") + "|" +
                        paths.joinToString("\u0001")
                }
            }
            else -> null
        }
    }

    /** Kunci target dari URL relatif target yang dikirim klien
     *  saat mencetak token `zt` (issue #3056): query diurai dan
     *  di-URL-decode seperti parameter sesi NanoHTTPD, parameter
     *  `zt` sendiri diabaikan. Murni. */
    fun zipTokenTargetKeyForUrl(url: String): String? {
        val uri = url.substringBefore('?')
        val query = url.substringAfter('?', "")
        val params = mutableMapOf<String, MutableList<String>>()
        for (pair in query.split('&')) {
            if (pair.isEmpty()) continue
            val key = runCatching {
                URLDecoder.decode(pair.substringBefore('='), "UTF-8")
            }.getOrDefault(pair.substringBefore('='))
            if (key == "zt") continue
            val value = runCatching {
                URLDecoder.decode(pair.substringAfter('=', ""), "UTF-8")
            }.getOrDefault(pair.substringAfter('=', ""))
            params.getOrPut(key) { mutableListOf() }.add(value)
        }
        return zipTokenTargetKey(uri, params)
    }

    /** Redaksi secret pada query untuk log request: token sesi/media, PIN,
     *  token verifikasi upload, token unduh ZIP, dan kredensial generik
     *  disamarkan; ID item/upload bukan rahasia sehingga tetap tampil agar
     *  log bisa dikorelasikan saat debug. Delimiter wajib ([?&] atau awal):
     *  versi lama opsional sehingga `mytoken=x` ikut teredaksi.
     *  Delimiter `;`/`%3B` (issue #2207): pemisah `;` di query dan matrix
     *  param `;nama=nilai` di path — tanpa ini `?a=1;token=…` dan
     *  `/app;jsessionid=…/f.mp4` lolos mentah walau namanya sudah ada di
     *  allowlist; `redactUrlForLog` kini juga memindai tiap segmen path.
     *  Nama tanda tangan URL (sig/signature/hmac/X-Amz-Signature/dsb.)
     *  ikut disamarkan walau bersarang DI DALAM nilai parameter lain
     *  (#289: URL bertanda tangan yang ditempel ke `url=` di
     *  /api/social_options) — termasuk bentuk terenkode penuhnya
     *  (%3F/%26/%3D), dengan nilai berhenti di pemisah terenkode.
     *  Nama rahasia dikenali per KOMPONEN (issue #1974): satu kata
     *  kunci rahasia utuh sebagai segmen yang dipisah `_`/`-`/`.`
     *  (`refresh_token`, `client_secret`, `x-token`, `access_token`,
     *  `api_key` — dulu lolos karena pola hanya mengenal nama persis),
     *  ditambah segmen fused yang dikenal (`authorization`,
     *  `sessionid`, `authtoken`, `accesstoken`, `refreshtoken`,
     *  `apikey`, `clientsecret`, `appsecret`, `apisecret`,
     *  `consumersecret` — ejaan fused yang dipakai penyedia nyata).
     *  Penjaga nama hitung (issue #2044, residu #1997): nama yang
     *  berakhiran sufiks hitung (`count`/`counts`/`size`/`sizes`/
     *  `length`/`lengths`, dengan pemisah `_`/`-`/`.`/terenkode di
     *  depannya) TETAP TAMPIL — cerminan pengecualian hitung linter
     *  statik #2024 — supaya kata hitung (`session_count`,
     *  `SESSION_COUNT`, `token_size`, `user_session_count`) tak ikut
     *  tersamar. Penjaga menilai nama utuh dari delimiter: kata kunci
     *  + satu pemisah + sufiks hitung + `=`/`%3D`. Sufiks hitung
     *  HANYA dibebaskan sebagai segmen terakhir (`session_count`
     *  tampil, `session_count_total` tetap tersamar — segmen sesudah
     *  hitung bisa membawa rahasia); bentuk camelCase-nya
     *  (`sessionCount`) ditangani LOG_SECRET_CAMEL_RE di bawah.
     *  Nama diperluas (issue #2032): `passwd`/`passwds`/`pwd`/
     *  `pass`/`otp` sebagai kata kunci komponen (termasuk bentuk
     *  `user_pass`, `pass-through`) dan `accesskey` sebagai kata
     *  kunci komponen — bukan fused — supaya `user_accesskey` ikut
     *  tersamar; cerminan pola kunci linter statik #1997 yang
     *  sebelumnya hanya hidup di `security_audit.py`. Bentuk
     *  camelCase-nya (`userPasswd`, `passwdHash`, `otpCode`) di
     *  LOG_SECRET_CAMEL_RE di bawah.
     *  Bentuk fused huruf kecil (issue #2068): `passcode`/`otpcode`/
     *  `passphrase` (kata kunci + `code`/`phrase`), `userpwd`/
     *  `mypwd` (awalan menempel ke `pwd`), dan `accesskeyid`/
     *  `awsaccesskeyid` (ID kunci AWS) kini kata kunci komponen —
     *  bukan sekadar fused eksplisit — supaya bentuk berpemisah
     *  (`user_passcode`, `passcode_hash`) ikut tertutup, bukan
     *  hanya nama persisnya. Penjaga hitung yang sama berlaku
     *  (`passcode_count` tampil, seperti `pass_count`).
     *  Keputusan #2068: `sessioncount`/`tokencount` SENGAJA tetap
     *  tampil — keduanya nama hitung (sufiks `count`), bukan
     *  rahasia; cerminan pengecualian hitung #2044 yang mengunci
     *  `sessionCount`/`tokenCount` tampil. Yang disamarkan adalah
     *  inti rahasia (`pass`/`otp`/`pwd`/`accesskey`) + `code`/
     *  `phrase`, bukan `count`.
     *  Residu #2068 ditutup (issue #2085): 36 nama fused yang
     *  dibuktikan lolos oleh port Python 1:1 (`adminpwd`,
     *  `userpasscode`, `mypassword`, `dbpass`, `dbpassword`,
     *  `oldpassword`, `newpassword`, `userpass`, `masterpass`,
     *  `adminpass`, `loginpwd`, `rootpwd`, `userpasswd`,
     *  `dbpasswd`, `userotp`, `adminotp`, `userotpcode`,
     *  `userpassphrase`, `mysecret`, `usersecret`, `tokensecret`,
     *  `webhooksecret`, `signingsecret`, `myapisecret`,
     *  `myaccesstoken`, `mysessionid`, `myaccesskey`, `authkey`,
     *  `privatekey`, `secretkey`, `awssecretkey`, `apitoken`,
     *  `myapitoken`, `bottoken`, `userpin`, `adminpin`) kini
     *  masuk daftar fused eksplisit di LOG_SECRET_RE — perluasan
     *  allowlist, bukan generalisasi `*pwd`/`*passcode` (yang
     *  tetap sengaja tak dilakukan supaya `mytoken` tak ikut
     *  tersensor). Bentuk camelCase-nya sudah tertutup
     *  LOG_SECRET_CAMEL_RE (`userPin`, `adminPwd`, `dbPass`, …),
     *  jadi pola itu tak disentuh.
     *  Perluasan (issue #2171): 28 nama fused lagi yang dibuktikan
     *  lolos oleh port Python 1:1 (`userapikey`, `usertoken`,
     *  `admintoken`, `useraccesstoken`, `adminapikey`, `dbapikey`,
     *  `userauthtoken`, `usersessionid`, `sessiontoken`, `myapikey`,
     *  `idtoken`, `clientapikey`, `appapikey`, `serviceapikey`,
     *  `authsecret`, `apisecretkey`, `usertotp`, `adminkey`,
     *  `userkey`, `dbtoken`, `userapisecret`, `webhookkey`,
     *  `signingkey`, `adminsecret`, `usersecretcode`, `tokenkey`,
     *  `apikeyid`, `userpassword2`) kini masuk daftar fused di
     *  KEDUA pola — LOG_SECRET_RE (dua salinan: lookahead penjaga
     *  hitung + utama) maupun cabang kelima LOG_SECRET_CAMEL_RE —
     *  supaya invarian "daftar yang SAMA persis" dari #2135 tetap
     *  berlaku dan bentuk `userapikeyHash` pun tertutup. `userTotp`
     *  di issue ditulis kapital-T, tetapi entrinya huruf kecil
     *  (`usertotp`): LOG_SECRET_RE ber-IGNORE_CASE sehingga semua
     *  ejaan kapitalnya tertutup.
     *  Perluasan (issue #2206, batch lanjutan #2171): bentuk jamak
     *  kata kunci (`credentials`, `secrets`, `passwords`, `pins`,
     *  `keys`, `nonces`, `sessions`) dan keluarga kode (`totp`,
     *  `pincode`, `authcode`, `accesscode`, `verifycode`,
     *  `verificationcode`, `verificationtoken`, `verifytoken`,
     *  `recoverycode`, `backupcode`, `backupcodes`, `smscode`,
     *  `emailcode`) kini kata kunci komponen — jadi bentuk
     *  bersegmennya (`user_totp`, `totp_hash`, `smscode_value`)
     *  ikut tertutup — plus `verification` untuk bentuk
     *  `verification_code` yang bersegmen (padanannya
     *  `verify_code`/`auth_code`/`pin_code` sudah tertutup kata
     *  kunci singularnya). 75 nama fused lanjutan (`masterkey`,
     *  `servicekey`, `clientkey`, `serverkey`, `rootkey`,
     *  `sessionkey`, `consumerkey`, `encryptionkey`, `encryptkey`,
     *  `newpass`, `oldpass`, `confirmpass`, `changepass`,
     *  `loginpass`, `loginpassword`, `serverpass`,
     *  `serverpassword`, `rootpass`, `rootpassword`,
     *  `clientpassword`, `webhookpassword`, `webhooktoken`,
     *  `logintoken`, `clienttoken`, `apptoken`, `appkey`,
     *  `oauthtoken`, `oauthsecret`, `securetoken`, `securekey`,
     *  `privatetoken`, `slacktoken`, `botapikey`, `sessionsecret`,
     *  `refreshsecret`, `accesssecret`, `hmacsecret`, `hmackey`,
     *  `signkey`, `masterpwd`, `dbpwd`, `dbsecret`, `mysecretkey`,
     *  `clientsecretkey`, `password1`, `password2`,
     *  `confirmpassword`, `userpassword3`, `apikey2`,
     *  `admintoken2`, `accesstoken2`, `otpcode2`, `passcode2`,
     *  `userpwd2`, `loginpwd2`, `dbpass2`, `dbpassword2`,
     *  `userpasswd2`, `passphrase2`, `adminpassphrase`, `tokenid`,
     *  `keyid`, `secretid`, `secrettoken`, `bearertoken`,
     *  `jwttoken`, `jwtsecret`, `privateapikey`, `accesstokenid`,
     *  `refreshtokenid`, `jsessionid`, `phpsessid`,
     *  `aspsessionid`, `csrftoken`, `xsrftoken`) masuk daftar
     *  fused di KEDUA pola — LOG_SECRET_RE (dua salinan: lookahead
     *  penjaga hitung + utama) maupun cabang kelima
     *  LOG_SECRET_CAMEL_RE — supaya invarian "daftar yang SAMA
     *  persis" dari #2135 tetap berlaku dan bentuk `masterkeyHash`
     *  pun tertutup. Penjaga hitung yang sama berlaku
     *  (`credentials_count`, `totpCount` tampil). Catatan:
     *  `verification_code_count` tetap tersamar — `count` hanya
     *  dibebaskan sebagai segmen LANGSUNG sesudah kata kunci, dan
     *  di sini ada segmen `code` di tengah; sama seperti
     *  `session_foo_count`/`token_hash_count` (kata kunci lama)
     *  yang sudah begitu sejak dulu. Sengaja TIDAK ditambahkan:
     *  `mytoken`/`mytokenValue` (tampil per KDoc #2135),
     *  `client_id`/`clientid` dan `publickey` (pengenal/publik,
     *  bukan rahasia), `userapi`, `2fa`/`twofactor` (bukan nama
     *  pembawa nilai rahasia).
     *  Generalisasi sufiks + 9 nama fused (issue #2238): (a)
     *  digit apa pun sesudah batang kunci (`authtoken2`,
     *  `accesstoken3`, `password3`) dan (b) sufiks `value`/
     *  `hash` huruf kecil sesudah batang kunci (`tokenvalue`,
     *  `passwordhash`, `apikeyvalue`) kini ditutup SISTEMATIS,
     *  bukan daftar satu-per-satu — cabang komponen maupun
     *  cabang fused menerima sufiks opsional `[0-9]*` +
     *  `value`/`hash` + `[0-9]*` sesudah batang (`token2value`,
     *  `keyvalue2`, `tokenhash9` pun tertutup; LOG_SECRET_RE
     *  ber-IGNORE_CASE sehingga bentuk `token2Value` pun
     *  tertutup lewat cabang ini). Penjaga hitung diperluas
     *  dengan sufiks yang sama supaya pengecualian lama tetap
     *  tampil (`password2_count`, `apikey2_count`,
     *  `tokenvalue_count`, `token2_count`); (c) sembilan nama
     *  fused baru masuk daftar di KEDUA pola (`mykey`,
     *  `thekey`, `devicekey`, `accountkey`, `paymentkey`,
     *  `stripekey`, `githubtoken`, `gitlabtoken`, `bearer`)
     *  supaya invarian "daftar yang SAMA persis" dari #2135
     *  tetap berlaku. Cabang kelima LOG_SECRET_CAMEL_RE juga
     *  menerima `[0-9]*` sebelum `(?=[A-Z])` (`apikey2Value`,
     *  `authtoken2Value` tertutup). Residu yang dicatat: bentuk
     *  fused+digit+sufiks-kapital-bukan-value/hash
     *  (`authtoken2Salt`) masih lolos — di luar pola (a)/(b)
     *  issue ini; `mytoken2`/`mytoken2Value` tetap tampil
     *  karena `mytoken` tak ada di daftar fused.
     *  Perluasan + generalisasi sufiks (issue #2113): dua nama
     *  fused yang diakui lolos di atas (`userpassword`,
     *  `adminpassword`) kini masuk daftar, dan nama fused kini
     *  boleh diikuti sufiks segmen (`_hash`, `-salt`, `.value`,
     *  `%5Fhash`, berantai seperti `dbpass_hash_v2`) — nilainya
     *  tetap tersamar. Penjaga hitung yang sama berlaku untuk
     *  cabang fused ini: nama fused + SATU pemisah + sufiks
     *  hitung (`count`/`counts`/`size`/`sizes`/`length`/
     *  `lengths`) + `=`/`%3D` TETAP TAMPIL (`userpin_count`,
     *  `dbpass_count`, `userpassword_count`), dan bentuk tanpa
     *  pemisah (`userpincount`, `dbpassCount` lewat
     *  LOG_SECRET_CAMEL_RE) juga tetap tampil — cerminan
     *  pengecualian hitung #2044/#2068. Sufiks hitung HANYA
     *  dibebaskan sebagai segmen LANGSUNG sesudah nama fused
     *  dan sebagai segmen TERAKHIR (`userpin_count_total`,
     *  `userpin_hash_count`, `userpin_count_hash` tetap
     *  tersamar — sama seperti `session_count_total` di cabang
     *  komponen). Residu #2135 (dulu di sini): sufiks camelCase
     *  pada nama fused huruf kecil (`userpinHash`) lolos — cabang
     *  LOG_SECRET_CAMEL_RE hanya mengenal kata kunci di AWAL
     *  nama atau berhuruf kapital (`userPin`). Kini ditutup
     *  cabang kelima di pola itu: daftar nama fused yang SAMA
     *  persis (eksplisit, tanpa awalan bebas) diikuti huruf
     *  kapital — jadi `mytokenValue` tetap tampil karena
     *  `mytoken` tak ada di daftar, dan penjaga hitung yang sama
     *  berlaku (`userpinCount` tampil, `userpinHashCount` pun
     *  tampil seperti `passcodeHashCount` di cabang lama).
     *  Pemisah terenkode di dalam nama (issue #2018) dihitung sebagai
     *  pemisah juga: `%5F`/`%5f` (= `_`), `%2D`/`%2d` (= `-`),
     *  `%2E`/`%2e` (= `.`), jadi `auth%5Ftoken` dan
     *  `client%5Fsecret` ikut tersamar — query mentah NanoHTTPD
     *  (`queryParameterString`) sampai ke redaktor masih terenkode,
     *  dan jalur teks bebas pun memakai bentuk terenkode itu.
     *  Kata kunci baru (issue #2567): `cookie(s)`, `csrf`, `xsrf`,
     *  `jwt`, `code`, `refresh`, `access`, `oauth`, `ticket`,
     *  `remember` sebagai komponen — menutup `set-cookie`,
     *  `cookie_value`, `csrf_hash`, `remember_me`, dan bentuk
     *  bersegmen keluarga kode (`access_code`, `recovery_code`,
     *  `one_time_code`, …) yang fused-nya sudah ditutup #2206 —
     *  plus fused `sessioncookie`/`authcookie`/`securitycode` di
     *  ketiga salinan daftar fused. Penjaga hitung tetap berlaku
     *  (`cookie_count`/`code_count`/`access_count` tampil).
     *  Pemisah tak lazim (issue #2570): delimiter juga mengenal
     *  `,`/`|`/`#` dan bentuk ganda-terenkode `%2526`/`%253F`/
     *  `%253B`; tanda sama-dengan juga mengenal `%253D`, kolon
     *  (`token:…`/`token%3A…`), spasi terenkode (`token%20=%20…`),
     *  dan `token+=…` — rahasia pihak ketiga di URL bersarang
     *  yang ditempel pengguna tak lagi lolos lewat ejaan itu.
     *  Penjaga hitung memakai daftar sama-dengan yang sama.
     *  Whitespace literal di sekitar `:`/`=` ikut grup nama
     *  (perbaikan CI #2568) supaya spasi sesudah kolon header
     *  tak ikut tersamar saat tahap segmen URI memindai ulang
     *  teks yang sudah tersamar.
     *  Fused lain tanpa pemisah tak bisa digeneralisasi
     *  tanpa ikut menyensor `mytoken`, jadi hanya yang eksplisit ini.
     *  Repetisi segmen nama diplafon 64 (perbaikan CI #2566):
     *  repetisi grup tanpa plafon membuat mesin regex Java
     *  berekursi per segmen dan meledak StackOverflow pada
     *  pesan raksasa; nama kredensial nyata jauh di bawah itu.
     *  Bentuk camelCase (`accessToken`, `apiKey`) ditangani pola kedua
     *  yang case-sensitive — dengan IGNORE_CASE huruf kapital pembatas
     *  tak bisa dibedakan dari `mytoken`. */
    private val LOG_SECRET_RE =
        Regex(
            // Nilai berhenti hanya di & MENTAH atau akhir string:
            // berhenti di %26 menyisakan ekor nilai yang memuat &
            // terenkode sebagai data (bocor sebagian). Konsekuensinya
            // parameter jinak sesudah rahasia di dalam URL terenkode
            // ikut tersamar di log — aman untuk sebuah peredaksi.
            // Nama diperluas (#310): lsig (YouTube), oh (Facebook),
            // x-amz-credential, access_token, api_key, session.
            // Nama diperluas (issue #1589): tokens (token media jamak di
            // /api/media_zip — "token" saja tak cocok karena diikuti 's')
            // dan nonce (nonce login).
            // Nama diperluas (issue #1974): kata kunci `key` (api_key /
            // `?key=`) dan bentuk majemuk/camelCase — x-amz-signature,
            // x-goog-signature, x-amz-credential, access_token, api_key
            // kini tertutup bentuk komponen, bukan daftar nama persis.
            "(^|[?&;,|#]|%3F|%26|%3B|%2526|%253F|%253B)((?:(?!(?:[A-Za-z0-9]+(?:[_.-]|%5[Ff]|%2[Dd]|%2[Ee])){0,64}(?:tokens|token|pin|verify|zt|password|passwds|passwd|passcode|passphrase|pwd|userpwd|mypwd|pass|otpcode|otp|awsaccesskeyid|accesskeyid|accesskey|secret|auth|sig|signature|hmac|lsig|oh|credential|session|nonce|key|credentials|secrets|passwords|pins|keys|nonces|sessions|totp|pincode|authcode|accesscode|verifycode|verificationcode|verificationtoken|verification|verifytoken|recoverycode|backupcodes|backupcode|smscode|emailcode|cookies|cookie|csrf|xsrf|jwt|code|refresh|access|oauth|ticket|remember)(?:[0-9]*(?:value|hash)?[0-9]*)?(?:[_.-]|%5[Ff]|%2[Dd]|%2[Ee])(?:counts?|sizes?|lengths?)(?:\\s*[:=]\\s*|%3D|%253D|%3A|\\+=|(?:%20)?=(?:%20)?))(?:[A-Za-z0-9]+(?:[_.-]|%5[Ff]|%2[Dd]|%2[Ee])){0,64}(?:tokens|token|pin|verify|zt|password|passwds|passwd|passcode|passphrase|pwd|userpwd|mypwd|pass|otpcode|otp|awsaccesskeyid|accesskeyid|accesskey|secret|auth|sig|signature|hmac|lsig|oh|credential|session|nonce|key|credentials|secrets|passwords|pins|keys|nonces|sessions|totp|pincode|authcode|accesscode|verifycode|verificationcode|verificationtoken|verification|verifytoken|recoverycode|backupcodes|backupcode|smscode|emailcode|cookies|cookie|csrf|xsrf|jwt|code|refresh|access|oauth|ticket|remember)(?:[0-9]*(?:value|hash)?[0-9]*)?(?:(?:[_.-]|%5[Ff]|%2[Dd]|%2[Ee])[A-Za-z0-9]+){0,64}|(?:(?!(?:authorization|sessionid|authtoken|accesstoken|refreshtoken|apikey|clientsecret|appsecret|apisecret|consumersecret|adminpwd|loginpwd|rootpwd|userpasswd|dbpasswd|userpasscode|mypassword|dbpassword|oldpassword|newpassword|userpass|masterpass|adminpass|userotp|adminotp|userotpcode|userpassphrase|mysecret|usersecret|tokensecret|webhooksecret|signingsecret|myapisecret|myaccesstoken|mysessionid|myaccesskey|authkey|privatekey|secretkey|awssecretkey|apitoken|myapitoken|bottoken|userpin|adminpin|dbpass|userpassword|adminpassword|userapikey|usertoken|admintoken|useraccesstoken|adminapikey|dbapikey|userauthtoken|usersessionid|sessiontoken|myapikey|idtoken|clientapikey|appapikey|serviceapikey|authsecret|apisecretkey|usertotp|adminkey|userkey|dbtoken|userapisecret|webhookkey|signingkey|adminsecret|usersecretcode|tokenkey|apikeyid|userpassword2|masterkey|servicekey|clientkey|serverkey|rootkey|sessionkey|consumerkey|encryptionkey|encryptkey|newpass|oldpass|confirmpass|changepass|loginpass|loginpassword|serverpass|serverpassword|rootpass|rootpassword|clientpassword|webhookpassword|webhooktoken|logintoken|clienttoken|apptoken|appkey|oauthtoken|oauthsecret|securetoken|securekey|privatetoken|slacktoken|botapikey|sessionsecret|refreshsecret|accesssecret|hmacsecret|hmackey|signkey|masterpwd|dbpwd|dbsecret|mysecretkey|clientsecretkey|password1|password2|confirmpassword|userpassword3|apikey2|admintoken2|accesstoken2|otpcode2|passcode2|userpwd2|loginpwd2|dbpass2|dbpassword2|userpasswd2|passphrase2|adminpassphrase|tokenid|keyid|secretid|secrettoken|bearertoken|jwttoken|jwtsecret|privateapikey|accesstokenid|refreshtokenid|jsessionid|phpsessid|aspsessionid|csrftoken|xsrftoken|mykey|thekey|devicekey|accountkey|paymentkey|stripekey|githubtoken|gitlabtoken|bearer|sessioncookie|authcookie|securitycode)(?:[0-9]*(?:value|hash)?[0-9]*)?(?:[_.-]|%5[Ff]|%2[Dd]|%2[Ee])(?:counts?|sizes?|lengths?)(?:\\s*[:=]\\s*|%3D|%253D|%3A|\\+=|(?:%20)?=(?:%20)?))(?:authorization|sessionid|authtoken|accesstoken|refreshtoken|apikey|clientsecret|appsecret|apisecret|consumersecret|adminpwd|loginpwd|rootpwd|userpasswd|dbpasswd|userpasscode|mypassword|dbpassword|oldpassword|newpassword|userpass|masterpass|adminpass|userotp|adminotp|userotpcode|userpassphrase|mysecret|usersecret|tokensecret|webhooksecret|signingsecret|myapisecret|myaccesstoken|mysessionid|myaccesskey|authkey|privatekey|secretkey|awssecretkey|apitoken|myapitoken|bottoken|userpin|adminpin|dbpass|userpassword|adminpassword|userapikey|usertoken|admintoken|useraccesstoken|adminapikey|dbapikey|userauthtoken|usersessionid|sessiontoken|myapikey|idtoken|clientapikey|appapikey|serviceapikey|authsecret|apisecretkey|usertotp|adminkey|userkey|dbtoken|userapisecret|webhookkey|signingkey|adminsecret|usersecretcode|tokenkey|apikeyid|userpassword2|masterkey|servicekey|clientkey|serverkey|rootkey|sessionkey|consumerkey|encryptionkey|encryptkey|newpass|oldpass|confirmpass|changepass|loginpass|loginpassword|serverpass|serverpassword|rootpass|rootpassword|clientpassword|webhookpassword|webhooktoken|logintoken|clienttoken|apptoken|appkey|oauthtoken|oauthsecret|securetoken|securekey|privatetoken|slacktoken|botapikey|sessionsecret|refreshsecret|accesssecret|hmacsecret|hmackey|signkey|masterpwd|dbpwd|dbsecret|mysecretkey|clientsecretkey|password1|password2|confirmpassword|userpassword3|apikey2|admintoken2|accesstoken2|otpcode2|passcode2|userpwd2|loginpwd2|dbpass2|dbpassword2|userpasswd2|passphrase2|adminpassphrase|tokenid|keyid|secretid|secrettoken|bearertoken|jwttoken|jwtsecret|privateapikey|accesstokenid|refreshtokenid|jsessionid|phpsessid|aspsessionid|csrftoken|xsrftoken|mykey|thekey|devicekey|accountkey|paymentkey|stripekey|githubtoken|gitlabtoken|bearer|sessioncookie|authcookie|securitycode)(?:[0-9]*(?:value|hash)?[0-9]*)?(?:(?:[_.-]|%5[Ff]|%2[Dd]|%2[Ee])[A-Za-z0-9]+){0,64}))(?:\\s*[:=]\\s*|%3D|%253D|%3A|\\+=|(?:%20)?=(?:%20)?))[^&]*",
            RegexOption.IGNORE_CASE
        )

    /** Pasangan LOG_SECRET_RE untuk nama camelCase (issue #1974):
     *  kata kunci rahasia sebagai komponen berhuruf kapital sesudah
     *  awalan huruf kecil (`accessToken`, `apiKey`, `myToken`), atau
     *  kata kunci huruf kecil di awal yang diikuti huruf kapital
     *  (`sessionId`, `tokenValue`). SENGAJA tanpa IGNORE_CASE: batas
     *  komponennya adalah huruf kapital itu sendiri — dengan
     *  IGNORE_CASE `Token` juga cocok dengan `token` di `mytoken`.
     *  Delimiter/`=` ditulis `%3[Ff]`/`%3[Dd]` supaya heksadesimal
     *  huruf kecil tetap cocok tanpa IGNORE_CASE. Pola ini hanya
     *  berjalan sesudah LOG_SECRET_RE: nama yang tak cocok di sini
     *  tak menelan nilai (mesin regex maju ke `?`/`&` berikut di
     *  dalam nilai `url=`, seperti #289), jadi keduanya aman berurutan.
     *  Residu #2018 sudah ditutup di LOG_SECRET_RE (fused huruf kecil
     *  yang dikenal + pemisah terenkode); fused lain di luar daftar
     *  eksplisit tetap tak digeneralisasi supaya `mytoken` tak ikut
     *  tersensor (terkunci di tes).
     *  Kata kunci baru (issue #2032): `Passwd`/`Pwd`/`Pass`/`Otp`
     *  (kapital) dan `passwd`/`pwd`/`pass`/`otp` (huruf kecil +
     *  kapital berikut) sebagai cabang terpisah dengan penjaga
     *  nama-utuh: nama yang berakhiran sufiks hitung (`Count`/
     *  `Counts`/`Size`/`Sizes`/`Length`/`Lengths`) TETAP TAMPIL —
     *  cerminan pengecualian hitung linter statik #2024 — supaya
     *  perbaikan ini tak menambah false-positive baru atas kata
     *  hitung (`passCount`, `otpCount`, `PasswdCount`); penjaga
     *  menilai nama utuh dari delimiter, karena kata kunci bisa
     *  berupa prefiks kata kunci lain (`Pass` di dalam `Passwd`).
     *  Penjaga yang sama (issue #2044, residu #1997) kini juga
     *  menutup cabang kata kunci LAMA di bawah — cabang kapital
     *  (`SessionCount`, `TokenCount`) dan cabang huruf kecil +
     *  kapital (`sessionCount`, `pinCount`, `authLength`) — yang
     *  sebelumnya ikut tersensor; bentuk snake_case-nya
     *  (`session_count`) ditangani LOG_SECRET_RE di atas.
     *  Kata kunci baru (issue #2068): `Accesskey` (kapital) menutup
     *  `userAccesskey` — bentuk camelCase dari kata kunci komponen
     *  #2032 yang lolos karena cabang kapital lama tak mengenal
     *  `Access`; dan `passcode`/`otpcode`/`passphrase`/`accesskey`
     *  (huruf kecil + kapital berikut) menutup `passcodeHash`,
     *  `otpcodeValue`, `passphraseHash`, `accesskeyId` — turunan
     *  kata kunci komponen baru yang tanpa cabang ini lolos karena
     *  huruf sesudah kata kunci bukan pemisah. Penjaga hitung yang
     *  sama berlaku (`AccesskeyCount`, `passcodeCount` tampil).
     *  Cabang kelima (issue #2135, residu #2113): nama fused huruf
     *  kecil + sufiks camelCase (`userpinHash`, `dbpassValue`,
     *  `bottokenHash`, `authkeyValue`, `sessionidHash`,
     *  `userpassphraseHash`, `accesstokenHash`, `apikeyHash`,
     *  `userpasswordHash`, `adminpasswordSalt`) — daftar nama
     *  fused yang SAMA persis dengan cabang fused LOG_SECRET_RE
     *  di atas, diikuti huruf kapital (`(?=[A-Z])`). Daftar
     *  eksplisit inilah yang menjaga `mytokenValue` tetap tampil:
     *  awalan bebas akan menyensornya, tetapi `mytoken` tak ada
     *  di daftar ini. Penjaga hitung yang sama berlaku
     *  (`userpinCount` tampil; `userpinHashCount` pun tampil,
     *  seperti `passcodeHashCount` di cabang lama). Batas yang
     *  disadari: huruf kapital penuh (`USERPINHASH`) dan huruf
     *  awal kapital (`UserpinHash`) tetap lolos — di luar
     *  cakupan, seperti cabang camelCase lama lainnya.
     *  Kata kunci baru (issue #2172): `Apikey` dan `APIKey` di
     *  cabang pertama — ejaan `Apikey` (A kapital, k kecil) bukan
     *  kata kunci cabang 1/2, dan `APIKey` gagal karena prefiks
     *  cabang 1 wajib berakhir huruf kecil/digit sebelum `Key`,
     *  sehingga `userApikey`/`userAPIKey` (dan semua awalan bebas
     *  + ejaan itu) lolos. Keduanya kini kata kunci komponen
     *  seperti `Accesskey` (#2068): awalan bebas + `Apikey`/
     *  `APIKey` tersamar, penjaga hitung yang sama berlaku
     *  (`userApikeyCount`, `userAPIKeyCount` tampil). Batas yang
     *  disadari: generalisasi ini menyensor nama apa pun yang
     *  mengandung komponen `Apikey`/`APIKey` — fail-closed yang
     *  diterima, karena komponen itu sendiri berarti kunci API;
     *  nama huruf kecil penuh (`userapikey`) tetap ditangani
     *  LOG_SECRET_RE ber-IGNORE_CASE, bukan cabang ini.
     *  Kata kunci baru (issue #2206): `Totp`/`Accesscode`/
     *  `Recoverycode`/`Backupcode`/`Smscode`/`Emailcode`/
     *  `Verification` di cabang pertama, dan jamak + keluarga
     *  kode penuh di cabang ketiga (`credentialsHash`,
     *  `totpValue`, `verificationCode`, …) — `Verifycode`/
     *  `Verifytoken`/`Pincode`/`Authcode` tak perlu ditambah di
     *  cabang pertama karena tersubsamsi kata kunci kapital lama
     *  + ekor `[A-Za-z0-9]*` (`Verify`, `Pin`, `Auth`).
     *  Daftar fused cabang kelima bertambah 75 nama yang SAMA
     *  persis dengan LOG_SECRET_RE (invarian #2135).
     *  Kata kunci baru (issue #2567): `Cookie`/`Csrf`/`Xsrf`/`Jwt`/
     *  `Refresh`/`Access`/`Oauth`/`Ticket`/`Remember` di cabang
     *  pertama dan padanan huruf kecilnya (+ `cookies`/`code`) di
     *  cabang ketiga, sejajar kata kunci komponen LOG_SECRET_RE;
     *  fused cabang kelima bertambah tiga nama yang sama. */
    private val LOG_SECRET_CAMEL_RE =
        Regex(
            "(^|[?&;,|#]|%3[Ff]|%26|%3[Bb]|%2526|%253[Ff]|%253[Bb])((?:(?:(?![A-Za-z0-9]*(?:Counts?|Sizes?|Lengths?)(?:\\s*[:=]\\s*|%3[Dd]|%253[Dd]|%3[Aa]|\\+=|(?:%20)?=(?:%20)?))(?:[A-Za-z0-9]*[a-z0-9])?(?:Tokens|Token|Pin|Verify|Zt|Password|Secret|Auth|Sig|Signature|Hmac|Lsig|Oh|Credential|Session|Nonce|Key|Apikey|APIKey|Totp|Accesscode|Recoverycode|Backupcode|Smscode|Emailcode|Verification|Cookie|Csrf|Xsrf|Jwt|Refresh|Access|Oauth|Ticket|Remember)[A-Za-z0-9]*)|(?:(?![A-Za-z0-9]*(?:Counts?|Sizes?|Lengths?)(?:\\s*[:=]\\s*|%3[Dd]|%253[Dd]|%3[Aa]|\\+=|(?:%20)?=(?:%20)?))(?:[A-Za-z0-9]*[a-z0-9])?(?:Passwd|Pwd|Pass|Otp|Accesskey)[A-Za-z0-9]*)|(?:(?![A-Za-z0-9]*(?:Counts?|Sizes?|Lengths?)(?:\\s*[:=]\\s*|%3[Dd]|%253[Dd]|%3[Aa]|\\+=|(?:%20)?=(?:%20)?))(?:tokens|token|pin|verify|zt|password|secret|sig|signature|hmac|lsig|oh|credential|session|nonce|key|auth|credentials|secrets|passwords|pins|keys|nonces|sessions|totp|pincode|authcode|accesscode|verifycode|verificationcode|verificationtoken|verification|verifytoken|recoverycode|backupcodes|backupcode|smscode|emailcode|cookies|cookie|csrf|xsrf|jwt|code|refresh|access|oauth|ticket|remember)(?=[A-Z])[A-Za-z0-9]*)|(?:(?![A-Za-z0-9]*(?:Counts?|Sizes?|Lengths?)(?:\\s*[:=]\\s*|%3[Dd]|%253[Dd]|%3[Aa]|\\+=|(?:%20)?=(?:%20)?))(?:passwd|pwd|pass|otp|passcode|otpcode|passphrase|accesskey)(?=[A-Z])[A-Za-z0-9]*)|(?:(?![A-Za-z0-9]*(?:Counts?|Sizes?|Lengths?)(?:\\s*[:=]\\s*|%3[Dd]|%253[Dd]|%3[Aa]|\\+=|(?:%20)?=(?:%20)?))(?:authorization|sessionid|authtoken|accesstoken|refreshtoken|apikey|clientsecret|appsecret|apisecret|consumersecret|adminpwd|loginpwd|rootpwd|userpasswd|dbpasswd|userpasscode|mypassword|dbpassword|oldpassword|newpassword|userpass|masterpass|adminpass|userotp|adminotp|userotpcode|userpassphrase|mysecret|usersecret|tokensecret|webhooksecret|signingsecret|myapisecret|myaccesstoken|mysessionid|myaccesskey|authkey|privatekey|secretkey|awssecretkey|apitoken|myapitoken|bottoken|userpin|adminpin|dbpass|userpassword|adminpassword|userapikey|usertoken|admintoken|useraccesstoken|adminapikey|dbapikey|userauthtoken|usersessionid|sessiontoken|myapikey|idtoken|clientapikey|appapikey|serviceapikey|authsecret|apisecretkey|usertotp|adminkey|userkey|dbtoken|userapisecret|webhookkey|signingkey|adminsecret|usersecretcode|tokenkey|apikeyid|userpassword2|masterkey|servicekey|clientkey|serverkey|rootkey|sessionkey|consumerkey|encryptionkey|encryptkey|newpass|oldpass|confirmpass|changepass|loginpass|loginpassword|serverpass|serverpassword|rootpass|rootpassword|clientpassword|webhookpassword|webhooktoken|logintoken|clienttoken|apptoken|appkey|oauthtoken|oauthsecret|securetoken|securekey|privatetoken|slacktoken|botapikey|sessionsecret|refreshsecret|accesssecret|hmacsecret|hmackey|signkey|masterpwd|dbpwd|dbsecret|mysecretkey|clientsecretkey|password1|password2|confirmpassword|userpassword3|apikey2|admintoken2|accesstoken2|otpcode2|passcode2|userpwd2|loginpwd2|dbpass2|dbpassword2|userpasswd2|passphrase2|adminpassphrase|tokenid|keyid|secretid|secrettoken|bearertoken|jwttoken|jwtsecret|privateapikey|accesstokenid|refreshtokenid|jsessionid|phpsessid|aspsessionid|csrftoken|xsrftoken|mykey|thekey|devicekey|accountkey|paymentkey|stripekey|githubtoken|gitlabtoken|bearer|sessioncookie|authcookie|securitycode)[0-9]*(?=[A-Z])[A-Za-z0-9]*))(?:\\s*[:=]\\s*|%3[Dd]|%253[Dd]|%3[Aa]|\\+=|(?:%20)?=(?:%20)?))[^&]*"
        )

    /** Nama parameter terenkode-huruf (issue #2566): pola nama di
     *  atas hanya mengenal huruf literal (+ pemisah terenkode),
     *  padahal server men-decode nama parameter (`p%69n` dibaca
     *  `pin`, `tok%65n` dibaca `token` yang sah), jadi PIN/token
     *  mentah tercatat di log + ekspor TXT. Pra-pindai ini menangkap
     *  nama yang memuat `%XX`, men-decode-nya, lalu memvonis nama
     *  hasil decode dengan pola yang sama persis (termasuk penjaga
     *  hitung: `p%69n_count` tetap tampil) — bukan daftar kata kunci
     *  kedua yang bisa menyimpang. Nilai berhenti di `&` mentah,
     *  sama seperti LOG_SECRET_RE. Nama tanpa `%` tak disentuh di
     *  sini; pola utama yang menanganinya. Nama ditangkap kelas
     *  karakter tunggal (perbaikan CI #2566): bentuk grup
     *  alternasi berulang `(?:...|%XX)+` membuat mesin regex
     *  Java berekursi per karakter nama dan meledak
     *  StackOverflow pada pesan raksasa tanpa pemisah; `%` lepas
     *  yang ikut tertangkap disaring vonis nama hasil decode
     *  di bawah (wajib charset nama polos, jadi `%20` pemisah
     *  bukan bagian nama). */
    private val LOG_ENCODED_NAME_RE =
        Regex("(^|[?&;,|#]|%3F|%26|%3B|%2526|%253F|%253B)([A-Za-z0-9._%-]+)(\\s*[:=]\\s*|%3D|%253D|%3A|%20=%20|\\+=)([^&]*)", RegexOption.IGNORE_CASE)

    /** Vonis satu nama parameter utuh memakai kedua pola nama:
     *  probe sintetis `?nama=x` disamarkan = nama itu rahasia.
     *  Pemisah di tepi nama dipangkas dulu (issue #2611):
     *  `_token`/`__token`/`-token`/`token_` adalah nama CSRF/
     *  sesi baku yang komponen katanya tetap token — pola utama
     *  mewajibkan komponen alfanumerik sebelum pemisah pertama
     *  sehingga bentuk berawalan pemisah tak pernah cocok. */
    private fun isSecretNameForLog(name: String): Boolean {
        // Escape unicode JSON (issue #2614: `tok\u0065n` dibaca
        // parser penerima sebagai `token`) di-decode dulu, dan
        // spasi pada nama JSON (`api key`, `access token`)
        // dibaca pemisah komponen.
        val unescaped = StringBuilder(name.length)
        var i = 0
        while (i < name.length) {
            if (name[i] == '\\' && i + 5 < name.length &&
                name[i + 1] == 'u'
            ) {
                val code = name.substring(i + 2, i + 6).toIntOrNull(16)
                if (code != null) {
                    unescaped.append(code.toChar())
                    i += 6
                    continue
                }
            }
            unescaped.append(name[i])
            i++
        }
        // Kurung form bersarang (issue #2612: `user[token]`,
        // `token[]`) dibaca pemisah komponen, sama seperti
        // server PHP/Rails mem-parse parameter itu. Digit di
        // awal nama dipangkas seperti pemisah awal (issue
        // #3053: `9token` komponen katanya tetap token, pola
        // utama mewajibkan kata kunci di batas komponen).
        val trimmed = unescaped.toString()
            .replace('[', '_').replace(']', '_')
            .replace(' ', '_').replace('\t', '_')
            .trim('_', '.', '-')
            .trimStart { it.isDigit() }
            .trim('_', '.', '-')
        if (trimmed.isEmpty()) return false
        // Nama CSRF baku Django (issue #2619) yang fused-nya
        // tak dikenal pola utama.
        if (trimmed.lowercase().replace('-', '_') in
            setOf("csrfmiddlewaretoken", "x_csrftoken")
        ) {
            return true
        }
        // Parameter Digest (issue #2809): response adalah hash
        // kredensial, cnonce/opaque nilai sesi autentikasi —
        // ketiganya tak dikenal pola nama utama, jadi parameter
        // di baris lanjutan dump header terlipat bocor ke log.
        if (trimmed.lowercase() in setOf("response", "cnonce", "opaque")) {
            return true
        }
        // Komponen authorization di akhir nama (issue #2615:
        // `proxy_authorization`) — kata itu hanya ada di daftar
        // fused pola utama, jadi bentuk bersegmennya tak cocok.
        if (trimmed.lowercase().replace('-', '_')
                .endsWith("_authorization")
        ) {
            return true
        }
        val probe = "?$trimmed=x"
        val redacted = LOG_SECRET_CAMEL_RE.replace(
            LOG_SECRET_RE.replace(probe) { m ->
                m.groupValues[1] + m.groupValues[2] + "<redacted>"
            }
        ) { m -> m.groupValues[1] + m.groupValues[2] + "<redacted>" }
        return redacted.contains("<redacted>")
    }

    /** Decode `%XX` ASCII pada nama parameter; urutan tak sah atau
     *  byte non-ASCII dibiarkan apa adanya (nama kredensial server
     *  ini ASCII, dan yang tak ter-decode tak akan cocok pola). */
    private fun percentDecodeNameForLog(raw: String): String {
        val out = StringBuilder(raw.length)
        var i = 0
        while (i < raw.length) {
            if (raw[i] == '%' && i + 2 < raw.length) {
                val byte = raw.substring(i + 1, i + 3).toIntOrNull(16)
                if (byte != null && byte < 128) {
                    out.append(byte.toChar())
                    i += 3
                    continue
                }
            }
            out.append(raw[i])
            i++
        }
        return out.toString()
    }

    private fun redactEncodedSecretNames(text: String): String =
        LOG_ENCODED_NAME_RE.replace(text) { m ->
            val rawName = m.groupValues[2]
            val decoded = percentDecodeNameForLog(rawName)
            // Nama hasil decode wajib charset nama polos: `%20`
            // pemisah atau `%26` delimiter yang tertangkap kelas
            // nama bukan bagian nama kredensial — bentuk itu
            // ditangani pola utama (mis. `token%20=%20...`).
            if (!rawName.contains('%') ||
                !decoded.all {
                    it in 'A'..'Z' || it in 'a'..'z' || it in '0'..'9' ||
                        it == '_' || it == '.' || it == '-'
                } ||
                !isSecretNameForLog(decoded)
            ) {
                m.value
            } else {
                m.groupValues[1] + rawName + m.groupValues[3] + "<redacted>"
            }
        }

    /** Delimiter sebelum posisi [i] untuk pemindai tambahan:
     *  awal teks, delimiter literal pola utama, atau bentuk
     *  terenkode/ganda-terenkodenya yang berakhir tepat di [i]. */
    private fun hasLogDelimiterBefore(text: String, i: Int): Boolean {
        if (i == 0) return true
        if (text[i - 1] in "?&;,|# \t\r\n{[(\"'/\\=") return true
        // Hanya ekor 6 karakter yang dinilai (akhiran terpanjang
        // "&#x26;"/"\\u0026"): menyalin seluruh awalan membuat
        // ekspor log kuadratik pada segmen tanpa garis miring
        // (issue #2676).
        val before = text.substring(maxOf(0, i - 6), i).lowercase()
        return before.endsWith("%2526") || before.endsWith("%253f") ||
            before.endsWith("%253b") || before.endsWith("%252c") ||
            before.endsWith("%257c") || before.endsWith("%2523") ||
            before.endsWith("%252f") || before.endsWith("%255c") ||
            before.endsWith("%3f") || before.endsWith("%26") ||
            before.endsWith("%3b") || before.endsWith("%2f") ||
            before.endsWith("%5c") || before.endsWith("\\u0026") ||
            before.endsWith("&#38;") || before.endsWith("&#x26;")
    }

    /** Delimiter bersarang di dalam nilai query (issue #2616:
     *  `next=/cb/token=…`, `next=token=…`, `a=1%2Ftoken=…`) —
     *  nama polos sesudah delimiter ini adalah pemicu pemindai
     *  tambahan, karena pola utama tak mengenal delimiter itu. */
    private fun hasSupplementalLogDelimiterBefore(
        text: String,
        i: Int
    ): Boolean {
        if (i > 0 && text[i - 1] in "/\\=") return true
        // Ekor 6 karakter saja, sama seperti helper di atas
        // (issue #2676).
        val before = text.substring(maxOf(0, i - 6), i).lowercase()
        // Delimiter ganda-terenkode (issue #2617) sejajar bentuk
        // tunggalnya di atas.
        return before.endsWith("%2f") || before.endsWith("%5c") ||
            before.endsWith("%252c") || before.endsWith("%257c") ||
            before.endsWith("%2523") || before.endsWith("%252f") ||
            before.endsWith("%255c") || before.endsWith("\\u0026") ||
            before.endsWith("&#38;") || before.endsWith("&#x26;")
    }

    private fun isLogNameChar(c: Char): Boolean =
        c in 'A'..'Z' || c in 'a'..'z' || c in '0'..'9' ||
            c == '.' || c == '_' || c == '-' || c == '%' ||
            c == '[' || c == ']' || c == '+'

    /** Akhir pemisah nama/nilai yang mulai di [j], atau -1:
     *  whitespace literal/terenkode (`%20`/`%09`/`+`) opsional,
     *  inti `:`/`=`/`%3A`/`%3D`/`%253D`, whitespace opsional lagi. */
    private fun logSeparatorEnd(text: String, j: Int): Int {
        var k = j
        while (true) {
            when {
                k < text.length && text[k] in " \t\r\n+" -> k++
                text.substring(k, minOf(k + 5, text.length)).lowercase()
                    .let { it == "%2520" || it == "%2509" } -> k += 5
                text.substring(k, minOf(k + 3, text.length)).lowercase()
                    .let { it == "%20" || it == "%09" } -> k += 3
                else -> break
            }
        }
        val rest = text.substring(k, minOf(k + 8, text.length)).lowercase()
        // Pemisah entitas HTML/JSON (issue #2618): `&#61;`,
        // `&equals;`, `\u003d` dan padanan kolonnya.
        val entity = listOf(
            "&equals;", "&#61;", "&#x3d;", "&colon;", "&#58;",
            "&#x3a;", "\\u003d", "\\u003a"
        ).firstOrNull { rest.startsWith(it) }
        when {
            entity != null -> k += entity.length
            rest.startsWith("%253d") || rest.startsWith("%253a") -> k += 5
            rest.startsWith("%3d") || rest.startsWith("%3a") -> k += 3
            rest.startsWith("=>") || rest.startsWith(":=") -> k += 2
            k < text.length && text[k] in ":=" -> k++
            else -> return -1
        }
        while (true) {
            when {
                k < text.length && text[k] in " \t\r\n+" -> k++
                text.substring(k, minOf(k + 5, text.length)).lowercase()
                    .let { it == "%2520" || it == "%2509" } -> k += 5
                text.substring(k, minOf(k + 3, text.length)).lowercase()
                    .let { it == "%20" || it == "%09" } -> k += 3
                else -> break
            }
        }
        return k
    }

    /** Nilai yang sudah persis penanda redaksi (telanjang atau
     *  berkutip utuh) diikuti pemisah: hasil tahap sebelumnya
     *  (issue #2931 tahap nama-nilai) tak boleh disamarkan ulang
     *  pemindai tambahan sampai menelan ekor jinak sesudahnya
     *  (` end`, spasi sebelum path). Ekor yang menempel langsung
     *  pada penanda (`<redacted>SECRET`) bukan penanda utuh dan
     *  tetap tersamar fail-closed. */
    private fun isRedactedMarkerAt(text: String, v: Int): Boolean {
        if (text.startsWith("<redacted>", v)) {
            val e = v + "<redacted>".length
            return e >= text.length || text[e] in " \t\r\n&;,)]}>\"'"
        }
        if (v < text.length && text[v] in "\"'" &&
            text.startsWith("<redacted>", v + 1)
        ) {
            val e = v + 1 + "<redacted>".length
            if (e < text.length && text[e] == text[v]) {
                val after = e + 1
                return after >= text.length ||
                    text[after] in " \t\r\n&;,)]}>\"'."
            }
        }
        return false
    }

    /** Pemindai tambahan nama rahasia (issue #2610): nama
     *  terenkode + pemisah whitespace terenkode (`p%69n%20=…`,
     *  `token%20%3D…`, `token%09=…`) lolos pola regex karena
     *  kelas nama rakus menelan `%20` lalu vonis callback menolak
     *  nama ber-spasi tanpa mencoba nama yang lebih pendek.
     *  Pemindai manual ini mencoba tiap titik pisah nama/pemisah
     *  (terpendek dulu, sampai akhir run nama -- plafon 128
     *  karakter sebelumnya meloloskan nama rahasia yang lebih
     *  panjang dari itu, issue #2990) dan memvonis nama
     *  hasil decode dengan pola yang sama persis, jadi penjaga
     *  hitung tetap berlaku. Nama ber-spasi terenkode (issue
     *  #3053: `access%20token`, `api%09key`, ganda-terenkode
     *  `access%2520token`, dan bentuk form `access+token`/
     *  `api+key`) ikut dinilai di sini: `+` dibaca spasi seperti
     *  form encoding dan hasil decode ber-spasi diteruskan ke
     *  vonis yang memang membaca spasi sebagai pemisah
     *  komponen. Hanya bentuk ber-`%`/`+` yang
     *  disentuh; bentuk polos tetap urusan pola utama. Nilai
     *  berhenti di `&` mentah, sama seperti LOG_SECRET_RE.
     *  Nama yang tak rahasia tak menelan nilainya: pemindaian
     *  lanjut satu karakter, jadi nama bersarang di dalam nilai
     *  tetap terlihat tahap ini/tahap berikutnya. */
    private fun redactSupplementalSecretNames(text: String): String {
        val out = StringBuilder(text.length)
        val verdictCache = HashMap<String, Boolean>()
        var i = 0
        while (i < text.length) {
            var consumed = false
            if (isLogNameChar(text[i]) && hasLogDelimiterBefore(text, i)) {
                var runEnd = i
                while (runEnd < text.length && isLogNameChar(text[runEnd])) runEnd++
                var j = i + 1
                while (j <= runEnd && !consumed) {
                    val sepEnd = logSeparatorEnd(text, j)
                    if (sepEnd >= 0) {
                        val rawName = text.substring(i, j)
                        val sep = text.substring(j, sepEnd)
                        if (rawName.contains('%') || rawName.contains('+') ||
                            sep.contains('%') ||
                            sep.contains('+') || sep.contains('&') ||
                            sep.contains('\\') || sep.contains('>') ||
                            sep.contains(":=") ||
                            rawName.lowercase().replace('-', '_') in
                            setOf("csrfmiddlewaretoken", "x_csrftoken") ||
                            rawName.first() in "_.-" ||
                            rawName.last() in "_.-" ||
                            rawName.contains('[') ||
                            rawName.contains(']') ||
                            rawName.lowercase().replace('-', '_')
                                .endsWith("_authorization") ||
                            hasSupplementalLogDelimiterBefore(text, i)
                        ) {
                            // Decode dua kali (issue #2617): nama
                            // ganda-terenkode `p%2569n`/
                            // `access%255Ftoken` baru terbaca
                            // sesudah lapis kedua.
                            val decoded = percentDecodeNameForLog(
                                percentDecodeNameForLog(rawName)
                            ).replace('+', ' ')
                            if (decoded.isNotEmpty() && decoded.all {
                                    it in 'A'..'Z' || it in 'a'..'z' ||
                                        it in '0'..'9' || it == '_' ||
                                        it == '.' || it == '-' ||
                                        it == '[' || it == ']' ||
                                        it == ' ' || it == '\t'
                                } &&
                                verdictCache.getOrPut(decoded) {
                                    isSecretNameForLog(decoded)
                                }
                            ) {
                                var valueEnd = text.indexOf('&', sepEnd)
                                if (valueEnd < 0) valueEnd = text.length
                                if (valueEnd > sepEnd &&
                                    !isRedactedMarkerAt(text, sepEnd)
                                ) {
                                    out.append(text, i, sepEnd)
                                    out.append("<redacted>")
                                    i = valueEnd
                                    consumed = true
                                }
                            }
                        }
                    }
                    j++
                }
            }
            if (!consumed) {
                out.append(text[i])
                i++
            }
        }
        return out.toString()
    }

    /** Pindai nama rahasia `nama=nilai` pada satu potongan teks
     *  (query tanpa `?` awal, atau satu segmen path): nama
     *  terenkode-huruf dulu (#2566), lalu pola utama, lalu pola
     *  camelCase case-sensitive (#1974), terakhir pemindai
     *  tambahan bentuk terenkode yang tak terjangkau regex
     *  (#2610). */
    private fun redactSecretNames(text: String): String {
        val named = LOG_SECRET_RE.replace(redactEncodedSecretNames(text)) { m ->
            m.groupValues[1] + m.groupValues[2] + "<redacted>"
        }
        val camelRedacted = LOG_SECRET_CAMEL_RE.replace(named) { m ->
            m.groupValues[1] + m.groupValues[2] + "<redacted>"
        }
        return redactSupplementalSecretNames(camelRedacted)
    }

    // Segmen URL sesudah pemisah skema di dalam nilai query, untuk
    // penyamaran userinfo oleh maskUserinfo (issue #913, diperluas
    // #918): tangkap pemisah (:// atau %3A%2F%2F) + larian sesudahnya
    // sampai & mentah atau spasi.
    private val LOG_URL_RUN_RE =
        Regex("((?:%3A%2F%2F)|(?:://))([^&\\s]+)", RegexOption.IGNORE_CASE)

    /** Pola NILAI token modern (issue #2086, diperluas #2112):
     *  redaktor lama hanya mengenal NAMA parameter, sehingga token
     *  yang menumpang di parameter bernama generik (`?q=`, `?id=`,
     *  `?v=`) atau di segmen path URL (`/files/sk-proj-…/f.mp4`)
     *  lolos mentah ke log dan ekspor TXT. Pola ini menyamarkan
     *  nilai berbentuk token walau nama kuncinya tidak sensitif —
     *  dipakai di [redactQueryForLog] (nilai query),
     *  [redactUrlForLog] (segmen path), dan
     *  [redactLogTextForExport] (token telanjang di teks bebas
     *  log). Kurasi meniru aturan secret `security_audit.py`
     *  (awalan khas + panjang minimum) supaya prosa/nama berkas
     *  biasa tak ikut tersensor: `AIza` + 35 karakter (kunci API
     *  Google), `xox[baprse]-` + 10 karakter (token Slack,
     *  termasuk `xoxe-`), `(sk|rk)_(live|test)_` + 16 karakter
     *  (Stripe/OpenAI), `sk-proj-` + 20 karakter (kunci proyek
     *  OpenAI), `npm_` + 20 karakter, `glpat-` + 20 karakter,
     *  `whsec_` + 32 karakter. Perluasan #2112: `ghp_` + 36
     *  karakter (token klasik GitHub) dan `github_pat_` + 22
     *  karakter (token fine-grained GitHub — bentuk aslinya 22 +
     *  garis bawah + 59, batas 22 sengaja longgar supaya bentuk
     *  terpotong di log ikut tersamar), token bot Telegram (id
     *  numerik 5–16 digit + titik dua + 35 karakter — sama dengan
     *  aturan linter, kecuali batas bawah rahasianya 35 di sini
     *  mengikuti format Bot API, bukan 34), `sk-` + 48 karakter
     *  (kunci OpenAI lawas), dan `sk-ant-api03-` + 93 karakter
     *  (kunci Anthropic lawas). Perluasan #2132: `gho_`/`ghu_`/
     *  `ghs_`/`ghr_` + 36 karakter (token OAuth, user-to-server,
     *  server-to-server, dan refresh GitHub — cermin aturan linter
     *  `secret_github_token`, issue #847; runtime #2112 hanya
     *  mem-port `ghp_` + `github_pat_`). Perluasan #2138:
     *  `(AKIA|ASIA)` + 16 karakter (ID kunci akses AWS, cermin
     *  aturan linter `secret_aws_access_key`; pengenal, bukan
     *  rahasia penuh — butuh Secret Key untuk disalahgunakan —
     *  tapi disamarkan fail-closed seperti pola lain, ekor
     *  `{16,}` terbuka seperti `AIza`) dan `sk-ant-oat01-` +
     *  93 karakter (kunci Anthropic format lawas, saudara
     *  `sk-ant-api03-` dari #2112). Keduanya ikut dipotret ke
     *  pola terenkode-persen [LOG_TOKEN_VALUE_ENCODED_RE] di
     *  bawah (kedua keluarga cabang, seperti `api03`).
     *  Perluasan #2173: 12 keluarga token modern — DigitalOcean
     *  `dop_v1_` + 64 heks, Shopify `shpat_` + 32, Square
     *  `sq0atp-` + 22, HuggingFace `hf_` + 34, Groq `gsk_` + 52,
     *  SendGrid `SG.` + 22 + `.` + 43, xAI `xai-` + 48,
     *  Perplexity `pplx-` + 48, Google OAuth `ya29.` + 40,
     *  Google client secret `GOCSPX-` + 28, Google refresh
     *  `1//` + 40, dan JWT generik `eyJ` + tiga segmen
     *  base64url (masing-masing paling sedikit 10 karakter —
     *  lantai segmen supaya string bertitik pendek seperti
     *  `eyJabc.def` tak ikut tersensor). Semua ikut dipotret ke
     *  pola terenkode-persen di bawah (kedua keluarga cabang).
     *  Batas yang diterima: `1//` + 40 karakter juga cocok
     *  dengan segmen path URL berbentuk itu (fail-closed);
     *  `dop_v1_` dibatasi heksadesimal sesuai format resminya,
     *  keluarga lain memakai charset alfanumerik/`_-` longgar
     *  seperti pola lama.
     *  Perluasan #2205: 29 keluarga token modern — OpenAI
     *  `sk-svcacct-`/`sk-admin-` + 40 (format terverifikasi
     *  `sk-(proj|svcacct|admin)-[A-Za-z0-9_-]{40,}`), OpenRouter
     *  `sk-or-v1-` + 64 heks, Anthropic admin `sk-ant-admin01-` +
     *  93, Replicate `r8_` + 37, PyPI `pypi-` + 85, Docker
     *  `dckr_pat_` + 27, GitLab `gldt-`/`glrt-`/`glcbt-`/`glptt-`/
     *  `gloas-` + 20, Slack `xapp-` + 48 dan `xoxo-` + 20
     *  (cabang `xox[baprse]-` tak memuat `o`, jadi `xoxo-`
     *  cabang sendiri dengan `{20,}`, bukan perluasan kelas),
     *  Supabase `sbp_` + 40, Linear `lin_api_` + 40, Shopify
     *  `shppa_`/`shpca_`/`shpss_` + 32, Notion `ntn_` + 43,
     *  AWS `ABIA`/`ACCA` + 16 (perluasan `(AKIA|ASIA)`; `ACCA` =
     *  A-C-C-A tak muat di bentuk A-?-I-A sehingga cabang
     *  terenkode sendiri), Databricks `dapi` + 32 heks, Atlassian
     *  `ATATT3` + 40, Grafana `glsa_`/`glc_` + 32, Tavily `tvly-`
     *  + 48, Fireworks `fw_` + 36, Doppler `dp.pt.` + 43. Semua
     *  ikut dipotret ke pola terenkode-persen di bawah (kedua
     *  keluarga cabang). Catatan: bentuk terenkode `sk-svcacct-`/
     *  `sk-admin-`/`sk-or-v1-`/`sk-ant-admin01-` sebelumnya
     *  (kebetulan) sudah tertutup cabang `sk-` generik terenkode
     *  — grup `%XX` ikut dihitung ke ekor 48 karakter — tetapi
     *  cabang eksplisit tetap ditambahkan supaya perilaku itu
     *  terkunci, bukan kebetulan. `A3T`, DeepSeek (`sk-` + ekor
     *  belum terkonfirmasi), dan Netlify `nfp_` SENGAJA tidak
     *  ditambahkan: formatnya tak terverifikasi dari sumber
     *  primer (dugaan issue #2205). Perluasan #2230: 18 keluarga
     *  token modern — AWS key-ID `AIDA`/`AROA`/`AGPA`/`AIPA`/
     *  `ANPA`/`ANVA`/`APKA` + 16 (perluasan `(AKIA|ASIA|ABIA|
     *  ACCA)`; cabang terenkode difaktorkan eksak per prefiks
     *  supaya kombinasi silang seperti `ARDA` tak ikut
     *  tercakup), Twilio `SK`/`AC` + 32 heks (API Key SID /
     *  Account SID — pengenal, bukan rahasia penuh, tapi
     *  disamarkan fail-closed seperti `AKIA`), Brevo
     *  `xkeysib-` + 64 heks, Postman `PMAK-` + 24, PlanetScale
     *  `pscale_tkn_` + 32, Fly.io `fo1_` + 32, Tailscale
     *  `tskey-api-`/`tskey-auth-` + 40, Notion format lama
     *  `secret_` + 43, Airtable `pat` + 14 karakter + `.` +
     *  64 heks, dan Mailgun `key-` + 32 heks. Semua ikut
     *  dipotret ke pola terenkode-persen di bawah (kedua
     *  keluarga cabang). `secret_` Notion memang generik
     *  sebagai kata, tetapi ekor 43 karakter alfanumerik
     *  sesudah `\b` membuatnya cukup khas — prosa biasa tak
     *  memuatnya. Tidak ada keluarga dari batch ini yang
     *  sengaja tidak ditutup.
     *  Perluasan #2252 (residu #2211): 6 keluarga token
     *  modern — DeepSeek `sk-` + 32 heks (format kini
     *  terverifikasi, menutup catatan #2205 yang menundanya
     *  karena ekor belum terkonfirmasi; cabang generik `sk-`
     *  + 48 karakter TIDAK menutupnya, dibuktikan probe),
     *  Square `sq0csp-` + 40 (bentuk 40 dan 43 karakter
     *  terverifikasi bocor, batas `{40,}` menutup keduanya),
     *  DigitalOcean `doo_v1_`/`dor_v1_` + 64 heks (saudara
     *  `dop_v1_` dari #2173), token bot Discord tiga segmen
     *  24.6.27 base64url dengan segmen pertama berawalan
     *  `[MN]` (pola gitleaks, membatasi false-positive
     *  terhadap string tiga segmen biasa), dan URL webhook
     *  Slack `https://hooks.slack.com/services/T…/B…/` +
     *  24 karakter (segmen T/B 8 karakter, segmen ketiga
     *  `{24,}` terbuka). Semua ikut dipotret ke pola
     *  terenkode-persen di bawah (kedua keluarga cabang).
     *  Sengaja TIDAK ditambahkan: Netlify `nfp_` (format tak
     *  konsisten), `sq0idp-` (ID publik), dan token `EAAA`
     *  Square (panjang ekor belum terverifikasi). Perbaikan #2228: 12 cabang
     *  terenkode `\\b` warisan #2173 yang tertulis 1-backslash
     *  (di Kotlin berarti backspace, bukan word-boundary, jadi
     *  cabang itu mati) kini memakai `\\b` 2-backslash yang benar.
     *  `AIza` memakai `{35,}` terbuka
     *  (bukan `{35}` eksak seperti aturan audit): di log,
     *  fail-closed lebih aman — kunci yang lebih panjang dari 39
     *  karakter ikut tersamar penuh, bukan lolos karena batas kata
     *  akhir gagal. `\b` di depan menjaga awalan yang menempel
     *  pada kata lain (`myAIza…`, `prefixsk-proj-…`) tetap tampil.
     *  SENGAJA tanpa nama parameter `sk`: nilai berbentuk token
     *  sudah tertutup pola ini, sementara `?sk=` jinak (mis. kode
     *  bahasa) tetap tampil. Bentuk terenkode-persen ditutup pola
     *  kedua [LOG_TOKEN_VALUE_ENCODED_RE] di bawah. Pola ditulis
     *  SATU literal (tanpa konkatenasi `+` antar-literal) supaya
     *  aturan `secret_split_literal` di `security_audit.py` tak
     *  menuduh berkas ini sendiri. */
    /** Pola NILAI token terenkode-persen (issue #2112): pasangan
     *  [LOG_TOKEN_VALUE_RE] untuk nilai yang tiap karakternya
     *  boleh literal atau terenkode `%XX` — pengode URL mengubah
     *  `-` jadi `%2D`, `_` jadi `%5F`, dan `:` jadi `%3A`
     *  (huruf/angka tak berubah), sementara pengode agresif
     *  mengodekan tiap byte. Tiap awalan ditulis per karakter
     *  literal-atau-`%XX` (heksadesimal huruf besar/kecil
     *  diterima), dan ekornya campuran karakter literal + grup
     *  `%XX` dengan batas panjang yang sama dengan bentuk
     *  polosnya — satu grup `%XX` dihitung satu karakter, jadi
     *  token yang terenkode penuh tetap dikenali dari panjang
     *  aslinya. Dua keluarga cabang: yang berawalan `\b` untuk
     *  token yang karakter pertamanya literal (termasuk bentuk
     *  `sk%2D…` yang ekornya tercampur), dan yang tanpa `\b`
     *  untuk token yang karakter pertamanya terenkode (`%41…`,
     *  `%73…`) — `\b` gagal di depan `%` karena `%` bukan
     *  karakter kata, jadi cabang itu tak boleh memakainya. Tanpa
     *  `\b`, cabang berawalan `%` bisa cocok di tengah rangkaian
     *  terenkode yang lebih panjang (`%78%41…` = `xAIza…`): yang
     *  tersamar hanya bagian berbentuk tokennya, dan itu
     *  fail-closed yang diterima — sama seperti pola polos yang
     *  menyamar `sk-proj-…` sesudah `-`. Token bot Telegram
     *  terenkode ditutup dua cabang campuran (issue #2134): run
     *  digit yang tiap digitnya boleh literal atau `%XX` (total
     *  5–16 digit) + `:`/`%3A` — menutup bentuk terenkode
     *  sebagian seperti `12%33%34%35%36%3A…` yang dulu lolos
     *  penuh bila run literal <5 DAN run terenkode <5 sekaligus.
     *  Cabang campuran ini menggantikan dua cabang lama
     *  (digit-literal-saja dan digit-terenkode-penuh-saja) karena
     *  keduanya subsumsi darinya; cabang tanpa `\b` juga menerima
     *  `:` literal sesudah run terenkode (pelebaran fail-closed).
     *  Satu kelonggaran yang diterima: grup `%XX` di run digit
     *  tak dibatasi ke kode digit (`%3[0-9]`) — sama seperti
     *  cabang lama — jadi run campuran yang dekodenya bukan digit
     *  ikut tersamar. Seperti pola polosnya, ditulis SATU
     *  literal. */
    private val LOG_TOKEN_VALUE_RE =
        Regex("\\b(?:(?:AKIA|ASIA|ABIA|ACCA|AIDA|AROA|AGPA|AIPA|ANPA|ANVA|APKA)[0-9A-Z]{16,}|AIza[0-9A-Za-z_-]{35,}|xox[baprse]-[0-9A-Za-z-]{10,}|(?:sk|rk)_(?:live|test)_[0-9A-Za-z]{16,}|sk-ant-api03-[0-9A-Za-z_-]{93,}|sk-ant-oat01-[0-9A-Za-z_-]{93,}|sk-proj-[0-9A-Za-z_-]{20,}|sk-[0-9A-Za-z]{48,}|npm_[0-9A-Za-z]{20,}|glpat-[0-9A-Za-z_-]{20,}|whsec_[A-Za-z0-9]{32,}|ghp_[0-9A-Za-z]{36,}|gho_[0-9A-Za-z]{36,}|ghu_[0-9A-Za-z]{36,}|ghs_[0-9A-Za-z]{36,}|ghr_[0-9A-Za-z]{36,}|github_pat_[0-9A-Za-z_]{22,}|[0-9]{5,16}:[0-9A-Za-z_-]{35,}|dop_v1_[0-9a-fA-F]{64,}|shpat_[0-9A-Za-z]{32,}|sq0atp-[0-9A-Za-z_-]{22,}|hf_[0-9A-Za-z]{34,}|gsk_[0-9A-Za-z]{52,}|SG\\.[0-9A-Za-z_-]{22}\\.[0-9A-Za-z_-]{43,}|xai-[0-9A-Za-z_-]{48,}|pplx-[0-9A-Za-z_-]{48,}|ya29\\.[0-9A-Za-z_-]{40,}|GOCSPX-[0-9A-Za-z_-]{28,}|1//[0-9A-Za-z_-]{40,}|eyJ[0-9A-Za-z_-]{10,}\\.[0-9A-Za-z_-]{10,}\\.[0-9A-Za-z_-]{10,}|sk-svcacct-[0-9A-Za-z_-]{40,}|sk-admin-[0-9A-Za-z_-]{40,}|sk-or-v1-[0-9a-fA-F]{64,}|sk-ant-admin01-[0-9A-Za-z_-]{93,}|r8_[0-9A-Za-z]{37,}|pypi-[A-Za-z0-9_-]{85,}|dckr_pat_[0-9A-Za-z]{27,}|(?:gldt|glrt|glcbt|glptt|gloas)-[0-9A-Za-z_-]{20,}|xapp-[0-9A-Za-z-]{48,}|xoxo-[0-9A-Za-z-]{20,}|sbp_[0-9A-Za-z]{40,}|lin_api_[0-9A-Za-z]{40,}|(?:shppa|shpca|shpss)_[0-9A-Za-z]{32,}|ntn_[0-9A-Za-z]{43,}|dapi[0-9a-fA-F]{32,}|ATATT3[0-9A-Za-z]{40,}|(?:glsa|glc)_[0-9A-Za-z]{32,}|tvly-[0-9A-Za-z_-]{48,}|fw_[0-9A-Za-z]{36,}|dp\\.pt\\.[0-9A-Za-z]{43,}|SK[0-9a-fA-F]{32,}|AC[0-9a-fA-F]{32,}|xkeysib-[0-9a-fA-F]{64,}|PMAK-[0-9A-Za-z]{24,}|pscale_tkn_[0-9A-Za-z]{32,}|fo1_[0-9A-Za-z]{32,}|tskey-(?:api|auth)-[0-9A-Za-z_-]{40,}|secret_[0-9A-Za-z]{43,}|pat[0-9A-Za-z]{14}\\.[0-9a-fA-F]{64,}|key-[0-9a-fA-F]{32,}|sk-[0-9a-fA-F]{32,}|sq0csp-[0-9A-Za-z_-]{40,}|doo_v1_[0-9a-fA-F]{64,}|dor_v1_[0-9a-fA-F]{64,}|[MN][0-9A-Za-z_-]{23}\\.[0-9A-Za-z_-]{6}\\.[0-9A-Za-z_-]{27}|https://hooks\\.slack\\.com/services/T[0-9A-Za-z_]{8}/B[0-9A-Za-z_]{8}/[0-9A-Za-z_]{24,})")

    private val LOG_TOKEN_VALUE_ENCODED_RE =
        Regex("\\b(?:A|%41)(?:I|%49)(?:z|%7[Aa])(?:a|%61)(?:%[0-9A-Fa-f]{2}|[0-9A-Za-z_-]){35,}|\\b(?:A|%41)(?:K|%4[Bb]|S|%53|B|%42)(?:I|%49)(?:A|%41)(?:%[0-9A-Fa-f]{2}|[0-9A-Z]){16,}|\\b(?:s|%73)(?:k|%6[Bb])(?:-|%2[Dd])(?:p|%70)(?:r|%72)(?:o|%6[Ff])(?:j|%6[Aa])(?:-|%2[Dd])(?:%[0-9A-Fa-f]{2}|[0-9A-Za-z_-]){20,}|\\b(?:s|%73)(?:k|%6[Bb])(?:-|%2[Dd])(?:a|%61)(?:n|%6[Ee])(?:t|%74)(?:-|%2[Dd])(?:a|%61)(?:p|%70)(?:i|%69)(?:0|%30)(?:3|%33)(?:-|%2[Dd])(?:%[0-9A-Fa-f]{2}|[0-9A-Za-z_-]){93,}|\\b(?:s|%73)(?:k|%6[Bb])(?:-|%2[Dd])(?:a|%61)(?:n|%6[Ee])(?:t|%74)(?:-|%2[Dd])(?:o|%6[Ff])(?:a|%61)(?:t|%74)(?:0|%30)(?:1|%31)(?:-|%2[Dd])(?:%[0-9A-Fa-f]{2}|[0-9A-Za-z_-]){93,}|\\b(?:g|%67)(?:h|%68)(?:p|%70)(?:_|%5[Ff])(?:%[0-9A-Fa-f]{2}|[0-9A-Za-z]){36,}|\\b(?:g|%67)(?:h|%68)(?:o|%6[Ff])(?:_|%5[Ff])(?:%[0-9A-Fa-f]{2}|[0-9A-Za-z]){36,}|\\b(?:g|%67)(?:h|%68)(?:u|%75)(?:_|%5[Ff])(?:%[0-9A-Fa-f]{2}|[0-9A-Za-z]){36,}|\\b(?:g|%67)(?:h|%68)(?:s|%73)(?:_|%5[Ff])(?:%[0-9A-Fa-f]{2}|[0-9A-Za-z]){36,}|\\b(?:g|%67)(?:h|%68)(?:r|%72)(?:_|%5[Ff])(?:%[0-9A-Fa-f]{2}|[0-9A-Za-z]){36,}|\\b(?:g|%67)(?:i|%69)(?:t|%74)(?:h|%68)(?:u|%75)(?:b|%62)(?:_|%5[Ff])(?:p|%70)(?:a|%61)(?:t|%74)(?:_|%5[Ff])(?:%[0-9A-Fa-f]{2}|[0-9A-Za-z_]){22,}|\\b(?:s|%73)(?:k|%6[Bb])(?:-|%2[Dd])(?:%[0-9A-Fa-f]{2}|[0-9A-Za-z]){48,}|\\b(?:[0-9]|%[0-9A-Fa-f]{2}){5,16}(?:%3[Aa]|:)(?:%[0-9A-Fa-f]{2}|[0-9A-Za-z_-]){35,}|\\b(?:n|%6[Ee])(?:p|%70)(?:m|%6[Dd])(?:_|%5[Ff])(?:%[0-9A-Fa-f]{2}|[0-9A-Za-z]){20,}|\\b(?:g|%67)(?:l|%6[Cc])(?:p|%70)(?:a|%61)(?:t|%74)(?:-|%2[Dd])(?:%[0-9A-Fa-f]{2}|[0-9A-Za-z_-]){20,}|\\b(?:w|%77)(?:h|%68)(?:s|%73)(?:e|%65)(?:c|%63)(?:_|%5[Ff])(?:%[0-9A-Fa-f]{2}|[A-Za-z0-9]){32,}|\\b(?:x|%78)(?:o|%6[Ff])(?:x|%78)(?:b|%62|a|%61|p|%70|r|%72|s|%73|e|%65)(?:-|%2[Dd])(?:%[0-9A-Fa-f]{2}|[0-9A-Za-z-]){10,}|\\b(?:s|%73|r|%72)(?:k|%6[Bb])(?:_|%5[Ff])(?:(?:l|%6[Cc])(?:i|%69)(?:v|%76)(?:e|%65)|(?:t|%74)(?:e|%65)(?:s|%73)(?:t|%74))(?:_|%5[Ff])(?:%[0-9A-Fa-f]{2}|[0-9A-Za-z]){16,}|%41(?:I|%49)(?:z|%7[Aa])(?:a|%61)(?:%[0-9A-Fa-f]{2}|[0-9A-Za-z_-]){35,}|%41(?:K|%4[Bb]|S|%53|B|%42)(?:I|%49)(?:A|%41)(?:%[0-9A-Fa-f]{2}|[0-9A-Z]){16,}|%73(?:k|%6[Bb])(?:-|%2[Dd])(?:p|%70)(?:r|%72)(?:o|%6[Ff])(?:j|%6[Aa])(?:-|%2[Dd])(?:%[0-9A-Fa-f]{2}|[0-9A-Za-z_-]){20,}|%73(?:k|%6[Bb])(?:-|%2[Dd])(?:a|%61)(?:n|%6[Ee])(?:t|%74)(?:-|%2[Dd])(?:a|%61)(?:p|%70)(?:i|%69)(?:0|%30)(?:3|%33)(?:-|%2[Dd])(?:%[0-9A-Fa-f]{2}|[0-9A-Za-z_-]){93,}|%73(?:k|%6[Bb])(?:-|%2[Dd])(?:a|%61)(?:n|%6[Ee])(?:t|%74)(?:-|%2[Dd])(?:o|%6[Ff])(?:a|%61)(?:t|%74)(?:0|%30)(?:1|%31)(?:-|%2[Dd])(?:%[0-9A-Fa-f]{2}|[0-9A-Za-z_-]){93,}|%67(?:h|%68)(?:p|%70)(?:_|%5[Ff])(?:%[0-9A-Fa-f]{2}|[0-9A-Za-z]){36,}|%67(?:h|%68)(?:o|%6[Ff])(?:_|%5[Ff])(?:%[0-9A-Fa-f]{2}|[0-9A-Za-z]){36,}|%67(?:h|%68)(?:u|%75)(?:_|%5[Ff])(?:%[0-9A-Fa-f]{2}|[0-9A-Za-z]){36,}|%67(?:h|%68)(?:s|%73)(?:_|%5[Ff])(?:%[0-9A-Fa-f]{2}|[0-9A-Za-z]){36,}|%67(?:h|%68)(?:r|%72)(?:_|%5[Ff])(?:%[0-9A-Fa-f]{2}|[0-9A-Za-z]){36,}|%67(?:i|%69)(?:t|%74)(?:h|%68)(?:u|%75)(?:b|%62)(?:_|%5[Ff])(?:p|%70)(?:a|%61)(?:t|%74)(?:_|%5[Ff])(?:%[0-9A-Fa-f]{2}|[0-9A-Za-z_]){22,}|%73(?:k|%6[Bb])(?:-|%2[Dd])(?:%[0-9A-Fa-f]{2}|[0-9A-Za-z]){48,}|(?:%[0-9A-Fa-f]{2}|[0-9]){5,16}(?:%3[Aa]|:)(?:%[0-9A-Fa-f]{2}|[0-9A-Za-z_-]){35,}|%6[Ee](?:p|%70)(?:m|%6[Dd])(?:_|%5[Ff])(?:%[0-9A-Fa-f]{2}|[0-9A-Za-z]){20,}|%67(?:l|%6[Cc])(?:p|%70)(?:a|%61)(?:t|%74)(?:-|%2[Dd])(?:%[0-9A-Fa-f]{2}|[0-9A-Za-z_-]){20,}|%77(?:h|%68)(?:s|%73)(?:e|%65)(?:c|%63)(?:_|%5[Ff])(?:%[0-9A-Fa-f]{2}|[A-Za-z0-9]){32,}|%78(?:o|%6[Ff])(?:x|%78)(?:b|%62|a|%61|p|%70|r|%72|s|%73|e|%65)(?:-|%2[Dd])(?:%[0-9A-Fa-f]{2}|[0-9A-Za-z-]){10,}|(?:%73|%72)(?:k|%6[Bb])(?:_|%5[Ff])(?:(?:l|%6[Cc])(?:i|%69)(?:v|%76)(?:e|%65)|(?:t|%74)(?:e|%65)(?:s|%73)(?:t|%74))(?:_|%5[Ff])(?:%[0-9A-Fa-f]{2}|[0-9A-Za-z]){16,}|\\b(?:d|%64)(?:o|%6[Ff])(?:p|%70)(?:_|%5[Ff])(?:v|%76)(?:1|%31)(?:_|%5[Ff])(?:%[0-9A-Fa-f]{2}|[0-9a-fA-F]){64,}|\\b(?:s|%73)(?:h|%68)(?:p|%70)(?:a|%61)(?:t|%74)(?:_|%5[Ff])(?:%[0-9A-Fa-f]{2}|[0-9A-Za-z]){32,}|\\b(?:s|%73)(?:q|%71)(?:0|%30)(?:a|%61)(?:t|%74)(?:p|%70)(?:-|%2[Dd])(?:%[0-9A-Fa-f]{2}|[0-9A-Za-z_-]){22,}|\\b(?:h|%68)(?:f|%66)(?:_|%5[Ff])(?:%[0-9A-Fa-f]{2}|[0-9A-Za-z]){34,}|\\b(?:g|%67)(?:s|%73)(?:k|%6[Bb])(?:_|%5[Ff])(?:%[0-9A-Fa-f]{2}|[0-9A-Za-z]){52,}|\\b(?:S|%53)(?:G|%47)(?:\\.|%2[Ee])(?:%[0-9A-Fa-f]{2}|[0-9A-Za-z_-]){22}(?:\\.|%2[Ee])(?:%[0-9A-Fa-f]{2}|[0-9A-Za-z_-]){43,}|\\b(?:x|%78)(?:a|%61)(?:i|%69)(?:-|%2[Dd])(?:%[0-9A-Fa-f]{2}|[0-9A-Za-z_-]){48,}|\\b(?:p|%70)(?:p|%70)(?:l|%6[Cc])(?:x|%78)(?:-|%2[Dd])(?:%[0-9A-Fa-f]{2}|[0-9A-Za-z_-]){48,}|\\b(?:y|%79)(?:a|%61)(?:2|%32)(?:9|%39)(?:\\.|%2[Ee])(?:%[0-9A-Fa-f]{2}|[0-9A-Za-z_-]){40,}|\\b(?:G|%47)(?:O|%4[Ff])(?:C|%43)(?:S|%53)(?:P|%50)(?:X|%58)(?:-|%2[Dd])(?:%[0-9A-Fa-f]{2}|[0-9A-Za-z_-]){28,}|\\b(?:1|%31)(?:/|%2[Ff])(?:/|%2[Ff])(?:%[0-9A-Fa-f]{2}|[0-9A-Za-z_-]){40,}|\\b(?:e|%65)(?:y|%79)(?:J|%4[Aa])(?:%[0-9A-Fa-f]{2}|[0-9A-Za-z_-]){10,}(?:\\.|%2[Ee])(?:%[0-9A-Fa-f]{2}|[0-9A-Za-z_-]){10,}(?:\\.|%2[Ee])(?:%[0-9A-Fa-f]{2}|[0-9A-Za-z_-]){10,}|%64(?:o|%6[Ff])(?:p|%70)(?:_|%5[Ff])(?:v|%76)(?:1|%31)(?:_|%5[Ff])(?:%[0-9A-Fa-f]{2}|[0-9a-fA-F]){64,}|%73(?:h|%68)(?:p|%70)(?:a|%61)(?:t|%74)(?:_|%5[Ff])(?:%[0-9A-Fa-f]{2}|[0-9A-Za-z]){32,}|%73(?:q|%71)(?:0|%30)(?:a|%61)(?:t|%74)(?:p|%70)(?:-|%2[Dd])(?:%[0-9A-Fa-f]{2}|[0-9A-Za-z_-]){22,}|%68(?:f|%66)(?:_|%5[Ff])(?:%[0-9A-Fa-f]{2}|[0-9A-Za-z]){34,}|%67(?:s|%73)(?:k|%6[Bb])(?:_|%5[Ff])(?:%[0-9A-Fa-f]{2}|[0-9A-Za-z]){52,}|%53(?:G|%47)(?:\\.|%2[Ee])(?:%[0-9A-Fa-f]{2}|[0-9A-Za-z_-]){22}(?:\\.|%2[Ee])(?:%[0-9A-Fa-f]{2}|[0-9A-Za-z_-]){43,}|%78(?:a|%61)(?:i|%69)(?:-|%2[Dd])(?:%[0-9A-Fa-f]{2}|[0-9A-Za-z_-]){48,}|%70(?:p|%70)(?:l|%6[Cc])(?:x|%78)(?:-|%2[Dd])(?:%[0-9A-Fa-f]{2}|[0-9A-Za-z_-]){48,}|%79(?:a|%61)(?:2|%32)(?:9|%39)(?:\\.|%2[Ee])(?:%[0-9A-Fa-f]{2}|[0-9A-Za-z_-]){40,}|%47(?:O|%4[Ff])(?:C|%43)(?:S|%53)(?:P|%50)(?:X|%58)(?:-|%2[Dd])(?:%[0-9A-Fa-f]{2}|[0-9A-Za-z_-]){28,}|%31(?:/|%2[Ff])(?:/|%2[Ff])(?:%[0-9A-Fa-f]{2}|[0-9A-Za-z_-]){40,}|%65(?:y|%79)(?:J|%4[Aa])(?:%[0-9A-Fa-f]{2}|[0-9A-Za-z_-]){10,}(?:\\.|%2[Ee])(?:%[0-9A-Fa-f]{2}|[0-9A-Za-z_-]){10,}(?:\\.|%2[Ee])(?:%[0-9A-Fa-f]{2}|[0-9A-Za-z_-]){10,}|\\b(?:s|%73)(?:k|%6[Bb])(?:-|%2[Dd])(?:s|%73)(?:v|%76)(?:c|%63)(?:a|%61)(?:c|%63)(?:c|%63)(?:t|%74)(?:-|%2[Dd])(?:%[0-9A-Fa-f]{2}|[0-9A-Za-z_-]){40,}|%73(?:k|%6[Bb])(?:-|%2[Dd])(?:s|%73)(?:v|%76)(?:c|%63)(?:a|%61)(?:c|%63)(?:c|%63)(?:t|%74)(?:-|%2[Dd])(?:%[0-9A-Fa-f]{2}|[0-9A-Za-z_-]){40,}|\\b(?:s|%73)(?:k|%6[Bb])(?:-|%2[Dd])(?:a|%61)(?:d|%64)(?:m|%6[Dd])(?:i|%69)(?:n|%6[Ee])(?:-|%2[Dd])(?:%[0-9A-Fa-f]{2}|[0-9A-Za-z_-]){40,}|%73(?:k|%6[Bb])(?:-|%2[Dd])(?:a|%61)(?:d|%64)(?:m|%6[Dd])(?:i|%69)(?:n|%6[Ee])(?:-|%2[Dd])(?:%[0-9A-Fa-f]{2}|[0-9A-Za-z_-]){40,}|\\b(?:s|%73)(?:k|%6[Bb])(?:-|%2[Dd])(?:o|%6[Ff])(?:r|%72)(?:-|%2[Dd])(?:v|%76)(?:1|%31)(?:-|%2[Dd])(?:%[0-9A-Fa-f]{2}|[0-9a-fA-F]){64,}|%73(?:k|%6[Bb])(?:-|%2[Dd])(?:o|%6[Ff])(?:r|%72)(?:-|%2[Dd])(?:v|%76)(?:1|%31)(?:-|%2[Dd])(?:%[0-9A-Fa-f]{2}|[0-9a-fA-F]){64,}|\\b(?:s|%73)(?:k|%6[Bb])(?:-|%2[Dd])(?:a|%61)(?:n|%6[Ee])(?:t|%74)(?:-|%2[Dd])(?:a|%61)(?:d|%64)(?:m|%6[Dd])(?:i|%69)(?:n|%6[Ee])(?:0|%30)(?:1|%31)(?:-|%2[Dd])(?:%[0-9A-Fa-f]{2}|[0-9A-Za-z_-]){93,}|%73(?:k|%6[Bb])(?:-|%2[Dd])(?:a|%61)(?:n|%6[Ee])(?:t|%74)(?:-|%2[Dd])(?:a|%61)(?:d|%64)(?:m|%6[Dd])(?:i|%69)(?:n|%6[Ee])(?:0|%30)(?:1|%31)(?:-|%2[Dd])(?:%[0-9A-Fa-f]{2}|[0-9A-Za-z_-]){93,}|\\b(?:r|%72)(?:8|%38)(?:_|%5[Ff])(?:%[0-9A-Fa-f]{2}|[0-9A-Za-z]){37,}|%72(?:8|%38)(?:_|%5[Ff])(?:%[0-9A-Fa-f]{2}|[0-9A-Za-z]){37,}|\\b(?:p|%70)(?:y|%79)(?:p|%70)(?:i|%69)(?:-|%2[Dd])(?:%[0-9A-Fa-f]{2}|[A-Za-z0-9_-]){85,}|%70(?:y|%79)(?:p|%70)(?:i|%69)(?:-|%2[Dd])(?:%[0-9A-Fa-f]{2}|[A-Za-z0-9_-]){85,}|\\b(?:d|%64)(?:c|%63)(?:k|%6[Bb])(?:r|%72)(?:_|%5[Ff])(?:p|%70)(?:a|%61)(?:t|%74)(?:_|%5[Ff])(?:%[0-9A-Fa-f]{2}|[0-9A-Za-z]){27,}|%64(?:c|%63)(?:k|%6[Bb])(?:r|%72)(?:_|%5[Ff])(?:p|%70)(?:a|%61)(?:t|%74)(?:_|%5[Ff])(?:%[0-9A-Fa-f]{2}|[0-9A-Za-z]){27,}|\\b(?:g|%67)(?:l|%6[Cc])(?:d|%64)(?:t|%74)(?:-|%2[Dd])(?:%[0-9A-Fa-f]{2}|[0-9A-Za-z_-]){20,}|%67(?:l|%6[Cc])(?:d|%64)(?:t|%74)(?:-|%2[Dd])(?:%[0-9A-Fa-f]{2}|[0-9A-Za-z_-]){20,}|\\b(?:g|%67)(?:l|%6[Cc])(?:r|%72)(?:t|%74)(?:-|%2[Dd])(?:%[0-9A-Fa-f]{2}|[0-9A-Za-z_-]){20,}|%67(?:l|%6[Cc])(?:r|%72)(?:t|%74)(?:-|%2[Dd])(?:%[0-9A-Fa-f]{2}|[0-9A-Za-z_-]){20,}|\\b(?:g|%67)(?:l|%6[Cc])(?:c|%63)(?:b|%62)(?:t|%74)(?:-|%2[Dd])(?:%[0-9A-Fa-f]{2}|[0-9A-Za-z_-]){20,}|%67(?:l|%6[Cc])(?:c|%63)(?:b|%62)(?:t|%74)(?:-|%2[Dd])(?:%[0-9A-Fa-f]{2}|[0-9A-Za-z_-]){20,}|\\b(?:g|%67)(?:l|%6[Cc])(?:p|%70)(?:t|%74)(?:t|%74)(?:-|%2[Dd])(?:%[0-9A-Fa-f]{2}|[0-9A-Za-z_-]){20,}|%67(?:l|%6[Cc])(?:p|%70)(?:t|%74)(?:t|%74)(?:-|%2[Dd])(?:%[0-9A-Fa-f]{2}|[0-9A-Za-z_-]){20,}|\\b(?:g|%67)(?:l|%6[Cc])(?:o|%6[Ff])(?:a|%61)(?:s|%73)(?:-|%2[Dd])(?:%[0-9A-Fa-f]{2}|[0-9A-Za-z_-]){20,}|%67(?:l|%6[Cc])(?:o|%6[Ff])(?:a|%61)(?:s|%73)(?:-|%2[Dd])(?:%[0-9A-Fa-f]{2}|[0-9A-Za-z_-]){20,}|\\b(?:x|%78)(?:a|%61)(?:p|%70)(?:p|%70)(?:-|%2[Dd])(?:%[0-9A-Fa-f]{2}|[0-9A-Za-z-]){48,}|%78(?:a|%61)(?:p|%70)(?:p|%70)(?:-|%2[Dd])(?:%[0-9A-Fa-f]{2}|[0-9A-Za-z-]){48,}|\\b(?:x|%78)(?:o|%6[Ff])(?:x|%78)(?:o|%6[Ff])(?:-|%2[Dd])(?:%[0-9A-Fa-f]{2}|[0-9A-Za-z-]){20,}|%78(?:o|%6[Ff])(?:x|%78)(?:o|%6[Ff])(?:-|%2[Dd])(?:%[0-9A-Fa-f]{2}|[0-9A-Za-z-]){20,}|\\b(?:s|%73)(?:b|%62)(?:p|%70)(?:_|%5[Ff])(?:%[0-9A-Fa-f]{2}|[0-9A-Za-z]){40,}|%73(?:b|%62)(?:p|%70)(?:_|%5[Ff])(?:%[0-9A-Fa-f]{2}|[0-9A-Za-z]){40,}|\\b(?:l|%6[Cc])(?:i|%69)(?:n|%6[Ee])(?:_|%5[Ff])(?:a|%61)(?:p|%70)(?:i|%69)(?:_|%5[Ff])(?:%[0-9A-Fa-f]{2}|[0-9A-Za-z]){40,}|%6[Cc](?:i|%69)(?:n|%6[Ee])(?:_|%5[Ff])(?:a|%61)(?:p|%70)(?:i|%69)(?:_|%5[Ff])(?:%[0-9A-Fa-f]{2}|[0-9A-Za-z]){40,}|\\b(?:s|%73)(?:h|%68)(?:p|%70)(?:p|%70)(?:a|%61)(?:_|%5[Ff])(?:%[0-9A-Fa-f]{2}|[0-9A-Za-z]){32,}|%73(?:h|%68)(?:p|%70)(?:p|%70)(?:a|%61)(?:_|%5[Ff])(?:%[0-9A-Fa-f]{2}|[0-9A-Za-z]){32,}|\\b(?:s|%73)(?:h|%68)(?:p|%70)(?:c|%63)(?:a|%61)(?:_|%5[Ff])(?:%[0-9A-Fa-f]{2}|[0-9A-Za-z]){32,}|%73(?:h|%68)(?:p|%70)(?:c|%63)(?:a|%61)(?:_|%5[Ff])(?:%[0-9A-Fa-f]{2}|[0-9A-Za-z]){32,}|\\b(?:s|%73)(?:h|%68)(?:p|%70)(?:s|%73)(?:s|%73)(?:_|%5[Ff])(?:%[0-9A-Fa-f]{2}|[0-9A-Za-z]){32,}|%73(?:h|%68)(?:p|%70)(?:s|%73)(?:s|%73)(?:_|%5[Ff])(?:%[0-9A-Fa-f]{2}|[0-9A-Za-z]){32,}|\\b(?:n|%6[Ee])(?:t|%74)(?:n|%6[Ee])(?:_|%5[Ff])(?:%[0-9A-Fa-f]{2}|[0-9A-Za-z]){43,}|%6[Ee](?:t|%74)(?:n|%6[Ee])(?:_|%5[Ff])(?:%[0-9A-Fa-f]{2}|[0-9A-Za-z]){43,}|\\b(?:d|%64)(?:a|%61)(?:p|%70)(?:i|%69)(?:%[0-9A-Fa-f]{2}|[0-9a-fA-F]){32,}|%64(?:a|%61)(?:p|%70)(?:i|%69)(?:%[0-9A-Fa-f]{2}|[0-9a-fA-F]){32,}|\\b(?:A|%41)(?:T|%54)(?:A|%41)(?:T|%54)(?:T|%54)(?:3|%33)(?:%[0-9A-Fa-f]{2}|[0-9A-Za-z]){40,}|%41(?:T|%54)(?:A|%41)(?:T|%54)(?:T|%54)(?:3|%33)(?:%[0-9A-Fa-f]{2}|[0-9A-Za-z]){40,}|\\b(?:g|%67)(?:l|%6[Cc])(?:s|%73)(?:a|%61)(?:_|%5[Ff])(?:%[0-9A-Fa-f]{2}|[0-9A-Za-z]){32,}|%67(?:l|%6[Cc])(?:s|%73)(?:a|%61)(?:_|%5[Ff])(?:%[0-9A-Fa-f]{2}|[0-9A-Za-z]){32,}|\\b(?:g|%67)(?:l|%6[Cc])(?:c|%63)(?:_|%5[Ff])(?:%[0-9A-Fa-f]{2}|[0-9A-Za-z]){32,}|%67(?:l|%6[Cc])(?:c|%63)(?:_|%5[Ff])(?:%[0-9A-Fa-f]{2}|[0-9A-Za-z]){32,}|\\b(?:t|%74)(?:v|%76)(?:l|%6[Cc])(?:y|%79)(?:-|%2[Dd])(?:%[0-9A-Fa-f]{2}|[0-9A-Za-z_-]){48,}|%74(?:v|%76)(?:l|%6[Cc])(?:y|%79)(?:-|%2[Dd])(?:%[0-9A-Fa-f]{2}|[0-9A-Za-z_-]){48,}|\\b(?:f|%66)(?:w|%77)(?:_|%5[Ff])(?:%[0-9A-Fa-f]{2}|[0-9A-Za-z]){36,}|%66(?:w|%77)(?:_|%5[Ff])(?:%[0-9A-Fa-f]{2}|[0-9A-Za-z]){36,}|\\b(?:d|%64)(?:p|%70)(?:\\.|%2[Ee])(?:p|%70)(?:t|%74)(?:\\.|%2[Ee])(?:%[0-9A-Fa-f]{2}|[0-9A-Za-z]){43,}|%64(?:p|%70)(?:\\.|%2[Ee])(?:p|%70)(?:t|%74)(?:\\.|%2[Ee])(?:%[0-9A-Fa-f]{2}|[0-9A-Za-z]){43,}|\\b(?:A|%41)(?:C|%43)(?:C|%43)(?:A|%41)(?:%[0-9A-Fa-f]{2}|[0-9A-Z]){16,}|%41(?:C|%43)(?:C|%43)(?:A|%41)(?:%[0-9A-Fa-f]{2}|[0-9A-Z]){16,}|\\b(?:A|%41)(?:(?:I|%49)(?:D|%44|P|%50)|(?:R|%52)(?:O|%4[Ff])|(?:G|%47)(?:P|%50)|(?:N|%4[Ee])(?:P|%50|V|%56)|(?:P|%50)(?:K|%4[Bb]))(?:A|%41)(?:%[0-9A-Fa-f]{2}|[0-9A-Z]){16,}|%41(?:(?:I|%49)(?:D|%44|P|%50)|(?:R|%52)(?:O|%4[Ff])|(?:G|%47)(?:P|%50)|(?:N|%4[Ee])(?:P|%50|V|%56)|(?:P|%50)(?:K|%4[Bb]))(?:A|%41)(?:%[0-9A-Fa-f]{2}|[0-9A-Z]){16,}|\\b(?:S|%53)(?:K|%4[Bb])(?:%[0-9A-Fa-f]{2}|[0-9a-fA-F]){32,}|%53(?:K|%4[Bb])(?:%[0-9A-Fa-f]{2}|[0-9a-fA-F]){32,}|\\b(?:A|%41)(?:C|%43)(?:%[0-9A-Fa-f]{2}|[0-9a-fA-F]){32,}|%41(?:C|%43)(?:%[0-9A-Fa-f]{2}|[0-9a-fA-F]){32,}|\\b(?:x|%78)(?:k|%6[Bb])(?:e|%65)(?:y|%79)(?:s|%73)(?:i|%69)(?:b|%62)(?:-|%2[Dd])(?:%[0-9A-Fa-f]{2}|[0-9a-fA-F]){64,}|%78(?:k|%6[Bb])(?:e|%65)(?:y|%79)(?:s|%73)(?:i|%69)(?:b|%62)(?:-|%2[Dd])(?:%[0-9A-Fa-f]{2}|[0-9a-fA-F]){64,}|\\b(?:P|%50)(?:M|%4[Dd])(?:A|%41)(?:K|%4[Bb])(?:-|%2[Dd])(?:%[0-9A-Fa-f]{2}|[0-9A-Za-z]){24,}|%50(?:M|%4[Dd])(?:A|%41)(?:K|%4[Bb])(?:-|%2[Dd])(?:%[0-9A-Fa-f]{2}|[0-9A-Za-z]){24,}|\\b(?:p|%70)(?:s|%73)(?:c|%63)(?:a|%61)(?:l|%6[Cc])(?:e|%65)(?:_|%5[Ff])(?:t|%74)(?:k|%6[Bb])(?:n|%6[Ee])(?:_|%5[Ff])(?:%[0-9A-Fa-f]{2}|[0-9A-Za-z]){32,}|%70(?:s|%73)(?:c|%63)(?:a|%61)(?:l|%6[Cc])(?:e|%65)(?:_|%5[Ff])(?:t|%74)(?:k|%6[Bb])(?:n|%6[Ee])(?:_|%5[Ff])(?:%[0-9A-Fa-f]{2}|[0-9A-Za-z]){32,}|\\b(?:f|%66)(?:o|%6[Ff])(?:1|%31)(?:_|%5[Ff])(?:%[0-9A-Fa-f]{2}|[0-9A-Za-z]){32,}|%66(?:o|%6[Ff])(?:1|%31)(?:_|%5[Ff])(?:%[0-9A-Fa-f]{2}|[0-9A-Za-z]){32,}|\\b(?:t|%74)(?:s|%73)(?:k|%6[Bb])(?:e|%65)(?:y|%79)(?:-|%2[Dd])(?:(?:a|%61)(?:p|%70)(?:i|%69)|(?:a|%61)(?:u|%75)(?:t|%74)(?:h|%68))(?:-|%2[Dd])(?:%[0-9A-Fa-f]{2}|[0-9A-Za-z_-]){40,}|%74(?:s|%73)(?:k|%6[Bb])(?:e|%65)(?:y|%79)(?:-|%2[Dd])(?:(?:a|%61)(?:p|%70)(?:i|%69)|(?:a|%61)(?:u|%75)(?:t|%74)(?:h|%68))(?:-|%2[Dd])(?:%[0-9A-Fa-f]{2}|[0-9A-Za-z_-]){40,}|\\b(?:s|%73)(?:e|%65)(?:c|%63)(?:r|%72)(?:e|%65)(?:t|%74)(?:_|%5[Ff])(?:%[0-9A-Fa-f]{2}|[0-9A-Za-z]){43,}|%73(?:e|%65)(?:c|%63)(?:r|%72)(?:e|%65)(?:t|%74)(?:_|%5[Ff])(?:%[0-9A-Fa-f]{2}|[0-9A-Za-z]){43,}|\\b(?:p|%70)(?:a|%61)(?:t|%74)(?:%[0-9A-Fa-f]{2}|[0-9A-Za-z]){14}(?:\\.|%2[Ee])(?:%[0-9A-Fa-f]{2}|[0-9a-fA-F]){64,}|%70(?:a|%61)(?:t|%74)(?:%[0-9A-Fa-f]{2}|[0-9A-Za-z]){14}(?:\\.|%2[Ee])(?:%[0-9A-Fa-f]{2}|[0-9a-fA-F]){64,}|\\b(?:k|%6[Bb])(?:e|%65)(?:y|%79)(?:-|%2[Dd])(?:%[0-9A-Fa-f]{2}|[0-9a-fA-F]){32,}|%6[Bb](?:e|%65)(?:y|%79)(?:-|%2[Dd])(?:%[0-9A-Fa-f]{2}|[0-9a-fA-F]){32,}|\\b(?:s|%73)(?:k|%6[Bb])(?:-|%2[Dd])(?:%[0-9A-Fa-f]{2}|[0-9a-fA-F]){32,}|%73(?:k|%6[Bb])(?:-|%2[Dd])(?:%[0-9A-Fa-f]{2}|[0-9a-fA-F]){32,}|\\b(?:s|%73)(?:q|%71)(?:0|%30)(?:c|%63)(?:s|%73)(?:p|%70)(?:-|%2[Dd])(?:%[0-9A-Fa-f]{2}|[0-9A-Za-z_-]){40,}|%73(?:q|%71)(?:0|%30)(?:c|%63)(?:s|%73)(?:p|%70)(?:-|%2[Dd])(?:%[0-9A-Fa-f]{2}|[0-9A-Za-z_-]){40,}|\\b(?:d|%64)(?:o|%6[Ff])(?:o|%6[Ff])(?:_|%5[Ff])(?:v|%76)(?:1|%31)(?:_|%5[Ff])(?:%[0-9A-Fa-f]{2}|[0-9a-fA-F]){64,}|%64(?:o|%6[Ff])(?:o|%6[Ff])(?:_|%5[Ff])(?:v|%76)(?:1|%31)(?:_|%5[Ff])(?:%[0-9A-Fa-f]{2}|[0-9a-fA-F]){64,}|\\b(?:d|%64)(?:o|%6[Ff])(?:r|%72)(?:_|%5[Ff])(?:v|%76)(?:1|%31)(?:_|%5[Ff])(?:%[0-9A-Fa-f]{2}|[0-9a-fA-F]){64,}|%64(?:o|%6[Ff])(?:r|%72)(?:_|%5[Ff])(?:v|%76)(?:1|%31)(?:_|%5[Ff])(?:%[0-9A-Fa-f]{2}|[0-9a-fA-F]){64,}|\\b(?:M|%4[Dd]|N|%4[Ee])(?:%[0-9A-Fa-f]{2}|[0-9A-Za-z_-]){23}(?:\\.|%2[Ee])(?:%[0-9A-Fa-f]{2}|[0-9A-Za-z_-]){6}(?:\\.|%2[Ee])(?:%[0-9A-Fa-f]{2}|[0-9A-Za-z_-]){27}|(?:%4[Dd]|%4[Ee])(?:%[0-9A-Fa-f]{2}|[0-9A-Za-z_-]){23}(?:\\.|%2[Ee])(?:%[0-9A-Fa-f]{2}|[0-9A-Za-z_-]){6}(?:\\.|%2[Ee])(?:%[0-9A-Fa-f]{2}|[0-9A-Za-z_-]){27}|\\b(?:h|%68)(?:t|%74)(?:t|%74)(?:p|%70)(?:s|%73)(?:%3A|:)(?:/|%2[Ff])(?:/|%2[Ff])(?:h|%68)(?:o|%6[Ff])(?:o|%6[Ff])(?:k|%6[Bb])(?:s|%73)(?:\\.|%2[Ee])(?:s|%73)(?:l|%6[Cc])(?:a|%61)(?:c|%63)(?:k|%6[Bb])(?:\\.|%2[Ee])(?:c|%63)(?:o|%6[Ff])(?:m|%6[Dd])(?:/|%2[Ff])(?:s|%73)(?:e|%65)(?:r|%72)(?:v|%76)(?:i|%69)(?:c|%63)(?:e|%65)(?:s|%73)(?:/|%2[Ff])(?:T|%54)(?:%[0-9A-Fa-f]{2}|[0-9A-Za-z_]){8}(?:/|%2[Ff])(?:B|%42)(?:%[0-9A-Fa-f]{2}|[0-9A-Za-z_]){8}(?:/|%2[Ff])(?:%[0-9A-Fa-f]{2}|[0-9A-Za-z_]){24,}|%68(?:t|%74)(?:t|%74)(?:p|%70)(?:s|%73)(?:%3A|:)(?:/|%2[Ff])(?:/|%2[Ff])(?:h|%68)(?:o|%6[Ff])(?:o|%6[Ff])(?:k|%6[Bb])(?:s|%73)(?:\\.|%2[Ee])(?:s|%73)(?:l|%6[Cc])(?:a|%61)(?:c|%63)(?:k|%6[Bb])(?:\\.|%2[Ee])(?:c|%63)(?:o|%6[Ff])(?:m|%6[Dd])(?:/|%2[Ff])(?:s|%73)(?:e|%65)(?:r|%72)(?:v|%76)(?:i|%69)(?:c|%63)(?:e|%65)(?:s|%73)(?:/|%2[Ff])(?:T|%54)(?:%[0-9A-Fa-f]{2}|[0-9A-Za-z_]){8}(?:/|%2[Ff])(?:B|%42)(?:%[0-9A-Fa-f]{2}|[0-9A-Za-z_]){8}(?:/|%2[Ff])(?:%[0-9A-Fa-f]{2}|[0-9A-Za-z_]){24,}")

    /** Samarkan nilai berbentuk token modern di teks apa pun (issue
     *  #2086, diperluas #2112, #2132, #2133, #2134, #2138, #2252): ganti tiap kecocokan
     *  [LOG_TOKEN_VALUE_RE] dan [LOG_TOKEN_VALUE_ENCODED_RE] dengan
     *  `<redacted>`. Pola berbatas (awalan + panjang) sehingga aman
     *  dipakai pada teks bebas — tidak seperti LOG_SECRET_RE yang
     *  nilainya berjalan sampai `&` berikut. URUTAN PENTING:
     *  terenkode dulu — pola polos bisa cocok sebagian pada token
     *  campuran (awalan literal + ekor `%XX`, mis. `sk-proj-` +
     *  25 karakter lalu `%42…`) dan menyisakan ekor terenkode yang
     *  masih rahasia; pola terenkode mencocokkan token campuran
     *  itu utuh karena ekornya menerima grup `%XX`. */
    private fun redactTokenValues(text: String): String =
        LOG_TOKEN_VALUE_RE.replace(
            LOG_TOKEN_VALUE_ENCODED_RE.replace(text, "<redacted>"),
            "<redacted>"
        )

    fun redactQueryForLog(query: String?): String {
        if (query.isNullOrEmpty()) return ""
        // Nama terenkode-huruf (#2566) + pola utama + camelCase
        // (#1974) dalam satu pindai — lihat redactSecretNames.
        val camelRedacted = redactSecretNames(query.trimStart('?'))
        // Nilai token modern (issue #2086): samarkan nilai berbentuk
        // token walau nama parameternya generik (`?q=AIza…`) —
        // diterapkan sesudah maskUserinfo supaya userinfo yang sudah
        // tersamar tak diproses ulang.
        return "?" + redactTokenValues(
            LOG_URL_RUN_RE.replace(camelRedacted) { m ->
                maskUserinfo(m.groupValues[1], m.groupValues[2], m.value)
            }
        )
    }

    /**
     * Samarkan SELURUH userinfo sebuah URL di dalam nilai query:
     * semua yang mendahului @ terakhir di segmen otoritas diganti
     * <redacted>, host tetap tampil. Tanpa syarat titik dua pada
     * jalur biasa — token-sebagai-username adalah kredensial penuh —
     * dan berhenti di @ TERAKHIR agar kata sandi yang memuat @ tidak
     * bocor ekornya (issue #918; pola lazy #913 berhenti di @
     * pertama). URL tanpa @ di otoritas (termasuk yang ber-port, atau
     * @ hanya di path) dikembalikan utuh. Untuk flavor terenkode,
     * pembatasnya adalah %40 terakhir di run; garis miring terenkode
     * di dalam sandi ditangani oleh cabang khusus di bawah (#921,
     * #922, #923).
     */
    private fun maskUserinfo(sep: String, run: String, whole: String): String {
        if (!sep.contains('%')) {
            val cut = run.indexOf('/')
            val authority = if (cut >= 0) run.substring(0, cut) else run
            val at = authority.lastIndexOf('@')
            if (at < 0) return whole
            val rest = if (cut >= 0) run.substring(cut) else ""
            return sep + "<redacted>" + authority.substring(at, at + 1) +
                authority.substring(at + 1) + rest
        }
        // Flavor terenkode: pembatas userinfo adalah %40 TERAKHIR di
        // run (issue #922 — sandi yang memuat %40 sebelum %2F-nya kini
        // tersamar sampai %40 terakhir juga). Bila %2F pertama
        // mendahului %40 terakhir, garis miring itu bisa berada DI
        // DALAM userinfo (sandi ber-'/', issue #921) ATAU memang
        // pemisah path dengan %40 di path/query; bedakan lewat bukti
        // titik dua user:pass di segmen SEBELUM %2F pertama saja
        // (issue #923: jangkar di segmen itu, bukan seluruh awalan
        // run), dengan penjaga titik dua port (segmen sesudah %3A
        // semua digit = port, bukan userinfo).
        val lastAt = run.lastIndexOf("%40", ignoreCase = true)
        if (lastAt < 0) return whole
        val firstSlash = run.indexOf("%2F", ignoreCase = true)
        val cut: Int
        if (firstSlash < 0 || firstSlash > lastAt) {
            cut = firstSlash
        } else {
            val prefix = run.substring(0, firstSlash)
            val colon = prefix.indexOf("%3A", ignoreCase = true)
            if (colon < 0) return whole
            val afterColon = prefix.substring(colon + 3)
            if (afterColon.isNotEmpty() && afterColon.all { it.isDigit() }) {
                return whole
            }
            cut = run.indexOf("%2F", lastAt, ignoreCase = true)
        }
        val authority = if (cut >= 0) run.substring(0, cut) else run
        val rest = if (cut >= 0) run.substring(cut) else ""
        val at = authority.lastIndexOf("%40", ignoreCase = true)
        if (at < 0) return whole
        return sep + "<redacted>" + authority.substring(at, at + 3) +
            authority.substring(at + 3) + rest
    }

    /** Redaksi token pada path untuk log request: `/share/<token>` dan
     *  `/stream_part/<token>` setara password (berlaku 24 jam) sehingga URI
     *  mentah tidak boleh masuk buffer log / ekspor TXT. ID item biasa
     *  (`/file/<id>`) bukan rahasia dan tetap tampil untuk korelasi debug.
     *  Segmen path juga dipindai `nama=nilai` (issue #2569, sejajar
     *  matrix param URL eksternal #2207): `/token=…`,
     *  `/app;token=…/f`, `/cookie=…` pada request LAN mana pun
     *  (termasuk 404 tanpa sesi) sebelumnya masuk log mentah karena
     *  hanya dua rute token itu yang dikenal. Nilai berhenti di
     *  segmennya sendiri supaya segmen sesudahnya tetap tampil. */
    // Bentuk terenkode rute yang sama (issue #2620): tiap huruf
    // nama boleh %XX dan pemisah sesudahnya boleh %2F, supaya
    // URL share yang di-encode sekali di teks bebas tak lolos
    // ekspor sebagai tautan sah yang tinggal di-decode.
    private val LOG_PATH_TOKEN_RE =
        Regex("(^|/|%2[Ff]|%252[Ff])((?:s|%73|%53)(?:h|%68|%48)(?:a|%61|%41)(?:r|%72|%52)(?:e|%65|%45)|(?:s|%73|%53)(?:t|%74|%54)(?:r|%72|%52)(?:e|%65|%45)(?:a|%61|%41)(?:m|%6d|%4D)(?:_|%5[Ff])(?:p|%70|%50)(?:a|%61|%41)(?:r|%72|%52)(?:t|%74|%54))(?:/|%2[Ff]|%252[Ff])[^/?#\\s]+", RegexOption.IGNORE_CASE)

    fun redactUriForLog(uri: String): String {
        if (uri.isEmpty()) return uri
        val segmented = uri.split('/').joinToString("/") { segment ->
            redactSecretNames(segment)
        }
        return LOG_PATH_TOKEN_RE.replace(segmented, "$1$2/<redacted>")
    }

    /** Pindai pasangan nama rahasia tertanam di dalam nilai nama
     *  luar yang jinak (issue #2931): pemisah `=`/`:`/`:=`/`=>`,
     *  nama boleh berkutip, nilai boleh berkutip (penutup boleh
     *  hilang di ujung potongan) atau telanjang. Nama jinak tak
     *  menelan nilainya -- pemindaian lanjut sesudah pemisahnya,
     *  jadi pasangan bersarang lebih dalam tetap terlihat.
     *  Nilai yang sudah persis penanda redaksi dibiarkan, dan
     *  ekor sesudah `&`/pemisah lain dipertahankan. Batas awal
     *  nama adalah batas nama sejati -- karakter sebelumnya
     *  bukan huruf/digit (issue #2989): himpunan batas tetap
     *  sebelumnya lolos pada `)`/`>`/`+`, dan nilai telanjang
     *  yang berhenti di `<`/kutip menyisakan ekor rahasia
     *  sesudahnya, jadi nilai telanjang kini berjalan sampai
     *  pemisah lapangan sejati saja. Murni; nilai harapan
     *  dibuktikan port Python 1:1. */
    private fun redactEmbeddedSecretPair(inner: String): String {
        val out = StringBuilder(inner.length)
        var i = 0
        while (i < inner.length) {
            val c = inner[i]
            val prevOk = i == 0 || !inner[i - 1].isLetterOrDigit()
            if (!prevOk || !(c.isLetterOrDigit() || c in "_.-")) {
                out.append(c)
                i++
                continue
            }
            var j = i
            while (j < inner.length) {
                if (inner[j].isLetterOrDigit() || inner[j] in "_.-") {
                    j++
                    continue
                }
                // Escape unicode telanjang di dalam nama (issue
                // #3053: `tok\u0065n` dibaca penerima sebagai
                // `token`): tangkap utuh agar vonis nama yang
                // men-decode escape itu menerima nama lengkapnya,
                // bukan potongan sebelum backslash.
                if (inner[j] == '\\' && j + 5 < inner.length &&
                    inner[j + 1] == 'u' &&
                    inner.substring(j + 2, j + 6).all {
                        it.isDigit() || it in 'a'..'f' || it in 'A'..'F'
                    }
                ) {
                    j += 6
                    continue
                }
                break
            }
            val name = inner.substring(i, j)
            var k = j
            // Kutip penutup nama berkutip yang membuka sebelum
            // nama; kutip tak berpasangan (`'token"=…`, issue
            // #3053) tetap dibaca penutup agar pemisah sesudahnya
            // terlihat.
            if (k < inner.length && inner[k] in "\"'" && i > 0 &&
                inner[i - 1] in "\"'"
            ) {
                k++
            }
            var m = k
            while (m < inner.length && inner[m] in " \t") m++
            val sepEnd = when {
                inner.startsWith("=>", m) || inner.startsWith(":=", m) -> m + 2
                m < inner.length && inner[m] in ":=" -> m + 1
                else -> -1
            }
            if (sepEnd < 0) {
                out.append(name)
                i = j
                continue
            }
            var v = sepEnd
            while (v < inner.length && inner[v] in " \t") v++
            if (v >= inner.length) {
                out.append(inner, i, inner.length)
                i = inner.length
                continue
            }
            if (inner[v] in "\"'") {
                val q = inner[v]
                var e = v + 1
                while (e < inner.length) {
                    if (inner[e] == '\\' && e + 1 < inner.length) {
                        e += 2
                        continue
                    }
                    if (inner[e] == q) break
                    e++
                }
                val closed = e < inner.length
                val value = inner.substring(v + 1, e)
                val end = if (closed) e + 1 else e
                if (isSecretNameForLog(name) && value.isNotEmpty() &&
                    value != "<redacted>"
                ) {
                    out.append(inner, i, v)
                    out.append(q).append("<redacted>")
                    if (closed) out.append(q)
                } else {
                    out.append(inner, i, end)
                }
                i = end
                continue
            }
            var e = v
            while (e < inner.length && inner[e] !in " \t,;]}&|#") e++
            // Kutip penutup konteks berkutip bukan bagian
            // nilai: pertahankan, jangan ditelan.
            if (e > v &&
                (inner[e - 1].code == 34 || inner[e - 1].code == 39)
            ) {
                e--
            }
            val value = inner.substring(v, e)
            if (isSecretNameForLog(name) && value.isNotEmpty() &&
                value != "<redacted>"
            ) {
                out.append(inner, i, v).append("<redacted>")
                i = e
            } else {
                out.append(inner, i, sepEnd)
                i = sepEnd
            }
        }
        return out.toString()
    }

    /** Sensor ulang isi log sebelum diekspor ke TXT publik (issue
     *  #1657): baris log ditulis dari banyak jalur (request-log
     *  teredaksi, tetapi pesan error engine mentah dan crash log
     *  tidak), jadi redaksi tak boleh hanya mengandalkan titik tulis.
     *  Diterapkan ke SELURUH teks ekspor: token path server
     *  (`/share/`, `/stream_part/`) dan URL lengkap (query rahasia +
     *  userinfo disamarkan, fragmen dibuang) lewat helper yang sama
     *  dengan jalur log. Nilai token modern telanjang (issue #2086:
     *  `AIza…`, `sk-proj-…`, `npm_…` di pesan error/crash di luar
     *  URL) ikut disamarkan lewat [redactTokenValues] — pola
     *  nilainya berbatas sehingga aman di teks bebas, tidak seperti
     *  LOG_SECRET_RE. Dipakai juga di `appendLog` (issue #1658)
     *  — buffer log adalah sumber ekspor yang sama, jadi redaksi di
     *  corong itu menutup semua jalur log sekaligus. Path absolut dan IP klien SENGAJA dibiarkan
     *  — keduanya dibutuhkan untuk diagnosis dan sudah terlihat di
     *  layar log itu sendiri. Bentuk header/JSON/kolon (issue
     *  #2568) ikut disamarkan: header kredensial
     *  (`Authorization:`/`Cookie:`/`Set-Cookie:`/`X-Api-Key:` …)
     *  sampai akhir baris, pasangan JSON `"nama":"nilai"` dan
     *  `nama: nilai`/`nama=nilai` telanjang yang namanya divonis
     *  rahasia oleh pola nama yang sama — nilai bentuk-bentuk ini
     *  berhenti di whitespace/pemisah, tidak seperti LOG_SECRET_RE
     *  mentah yang nilainya berjalan sampai `&` berikut sehingga
     *  tetap tidak diterapkan ke teks bebas. URL skema apa pun
     *  (bukan hanya http) dan protocol-relative ikut dipindai
     *  supaya userinfo `ftp://user:sandi@host` tak lolos. Murni
     *  agar bisa di-unit-test. */
    fun redactLogTextForExport(text: String): String {
        if (text.isEmpty()) return text
        // Header kredensial dulu (issue #2568): nilainya sampai
        // akhir baris (Bearer/Basic dua token, Cookie ber-`;`),
        // jadi tak boleh dipotong pola nama:nilai di bawah.
        val headerRedacted = LOG_HEADER_RE.replace(text) { m ->
            m.groupValues[1] + m.groupValues[2] + "<redacted>"
        }
        // Skema dua token pada nama nonstandar / tanpa kolon
        // (issue #2678): `Auth: Bearer …` dan `Token: Bearer …`
        // sebelumnya hanya menyamarkan kata skemanya dan menyisakan
        // kredensialnya, `Authorization Bearer …` lolos utuh.
        val schemeHeaderRedacted = LOG_AUTH_SCHEME_HEADER_RE
            .replace(headerRedacted) { m ->
                m.groupValues[1] + m.groupValues[2] + "<redacted>"
            }
        // Digest bare (issue #2740): parameternya daftar
        // nama=nilai sampai akhir baris (response=<hash> tak
        // boleh tersisa), jadi disamarkan sebelum pola satu
        // token di bawah.
        val digestRedacted = LOG_AUTH_DIGEST_BARE_RE
            .replace(schemeHeaderRedacted) { m ->
                m.groupValues[1] + m.groupValues[2] +
                    m.groupValues[3] + m.groupValues[4] + "<redacted>"
            }
        // Fail-closed (issue #2740): nama + skema eksplisit berarti
        // token berikutnya kredensial apa pun bentuknya — heuristik
        // lama membocorkan token huruf-kecil/pendek sebagai prosa.
        val schemeRedacted = LOG_AUTH_SCHEME_BARE_RE
            .replace(digestRedacted) { m ->
                m.groupValues[1] + m.groupValues[2] +
                    m.groupValues[3] + m.groupValues[4] + "<redacted>"
            }
        // URUTAN PENTING: URL dulu, baru token path. redactUriForLog
        // menyisipkan "<redacted>" — kurung sudut itu memutus run URL
        // (LOG_URL_IN_TEXT_RE berhenti di < >), sehingga query token
        // sesudah token path yang sudah disensor lolos tak tersensor.
        val urlRedacted = LOG_URL_IN_TEXT_RE.replace(schemeRedacted) { m ->
            redactUrlForLog(m.value)
        }
        // JSON `"nama":"nilai"` lalu `nama: nilai`/`nama=nilai`
        // telanjang (issue #2568): nama divonis pola yang sama
        // (penjaga hitung berlaku), nilai berhenti di pemisah.
        val jsonRedacted = LOG_JSON_VALUE_RE.replace(urlRedacted) { m ->
            if (!isSecretNameForLog(m.groupValues[2])) {
                m.value
            } else {
                val rawValue = m.groupValues[4]
                val masked = if (rawValue.firstOrNull() == '"' ||
                    rawValue.firstOrNull() == '\''
                ) {
                    rawValue.first() + "<redacted>" + rawValue.first()
                } else {
                    "<redacted>"
                }
                m.groupValues[1] + m.groupValues[2] + m.groupValues[1] +
                    m.groupValues[3] + masked
            }
        }
        // Nama parameter Digest telanjang (issue #2809) disamarkan
        // eksplisit sebelum tahap nama-nilai umum: baris lanjutan
        // tak berindentasi dump terlipat tak boleh bergantung pada
        // vonis nama umum saja.
        val digestNamedRedacted = LOG_DIGEST_NAME_VALUE_RE
            .replace(jsonRedacted) { m ->
                m.groupValues[1] + m.groupValues[2] + "<redacted>"
            }
        val namedRedacted = LOG_NAME_VALUE_RE.replace(digestNamedRedacted) { m ->
            if (!isSecretNameForLog(m.groupValues[2])) {
                // Nilai bisa memuat pasangan nama rahasia tertanam
                // (issue #2931: bentuk berkolon, bernilai berkutip,
                // atau nama berkutip di dalam nilai nama luar):
                // pola menelan pasangan itu sebagai nilai nama
                // luar, jadi nilai dalam wajib dipindai sendiri
                // agar tak lolos mentah -- tahap URI sesudahnya
                // tak mengenal nama polos sesudah spasi/kutip.
                m.groupValues[1] + m.groupValues[2] +
                    m.groupValues[3] +
                    redactEmbeddedSecretPair(m.groupValues[4])
            } else {
                // Nilai berkutip (issue #2613) kutipnya dipertahankan,
                // sejajar tahap JSON di atas.
                val rawValue = m.groupValues[4]
                val masked = if (rawValue.firstOrNull() == '"' ||
                    rawValue.firstOrNull() == '\''
                ) {
                    rawValue.first() + "<redacted>" + rawValue.first()
                } else {
                    "<redacted>"
                }
                m.groupValues[1] + m.groupValues[2] + m.groupValues[3] + masked
            }
        }
        // Tahap URI per baris: pola nama rahasia nilainya berjalan
        // sampai & berikut/akhir string, jadi diterapkan ke teks
        // multi-baris ia menelan baris sesudah header yang sudah
        // tersamar (mis. "Cookie: <redacted>" + baris log berikut).
        val uriRedacted = namedRedacted.split('\n')
            .joinToString("\n") { redactUriForLog(it) }
        return redactTokenValues(uriRedacted)
    }

    /** Redaksi satu baris log sebelum masuk buffer (issue #2866):
     *  pesan dipotong 1.024 char SEBELUM pipa redaksi, bukan
     *  sesudahnya. Buffer log sendiri hanya menyimpan 400 char
     *  per baris, jadi memproses pesan utuh (URI ±100 KB dari
     *  LAN, path form sampai 4 MiB) hanya membakar worker.
     *  Potongan 1.024 > 400 yang disimpan memberi margin agar
     *  rahasia yang mulai di dalam jendela simpan tetap utuh
     *  bentuknya saat pola redaksi menilai. Ekspor teks utuh
     *  tetap memakai [redactLogTextForExport] tanpa potongan.
     *
     *  Potongan bisa memutus nilai JSON berkutip/array/objek
     *  panjang (issue #2948): pola JSON mewajibkan penutup,
     *  jadi awal rahasia di jendela simpan lolos mentah. Bila
     *  potongan berakhir di dalam kutip/kurung, penutup
     *  sintetis ditambah sebelum pipa -- sentinel langka
     *  tersisip di antara tiap penutup menandai persis awal
     *  sisa sintetis yang tak tertelan redaksi untuk dibuang
     *  dari hasil, tanpa menelan kutip/kurung asli. Bentuk
     *  telanjang/header/URL tak butuh penutup dan tak diubah. */
    fun redactLogMessageForAppend(message: String): String {
        if (message.length <= 1024) return redactLogTextForExport(message)
        val cut = message.take(1024)
        if (!logCutInsideQuoteOrBracket(cut)) {
            return redactLogTextForExport(cut)
        }
        val synthetic = listOf("", "x", "\"", "'", "]", "]", "}", "}", "")
            .joinToString(LOG_APPEND_SENTINEL)
        val redacted = redactLogTextForExport(cut + synthetic)
        val tail = redacted.indexOf(LOG_APPEND_SENTINEL)
        return if (tail < 0) redacted else redacted.substring(0, tail)
    }

    private val LOG_APPEND_SENTINEL = "\u0001\u0002\u0003"

    /** Benarkah potongan log berakhir di dalam kutip atau
     *  kurung yang belum tertutup (issue #2948). Escape di
     *  dalam kutip dilewati; kurung di dalam kutip tak dihitung. */
    private fun logCutInsideQuoteOrBracket(cut: String): Boolean {
        var inSingle = false
        var inDouble = false
        var depth = 0
        var i = 0
        while (i < cut.length) {
            val c = cut[i]
            if ((inSingle || inDouble) && c == '\\') {
                i += 2
                continue
            }
            when {
                inDouble -> if (c == '"') inDouble = false
                inSingle -> if (c == '\'') inSingle = false
                c == '"' -> inDouble = true
                c == '\'' -> inSingle = true
                c == '[' || c == '{' -> depth++
                c == ']' || c == '}' -> if (depth > 0) depth--
            }
            i++
        }
        return inSingle || inDouble || depth > 0
    }

    /** Header kredensial di teks bebas (issue #2568): nilai
     *  sampai akhir baris — `Authorization: Bearer …` dua token
     *  dan `Cookie: a=b; c=d` ber-`;` tak boleh tersisa sebagian.
     *  Bentuk env/underscore dan pemisah `=` ikut dikenal
     *  (issue #2615: `Authorization=Bearer …`,
     *  `proxy_authorization: …`, `x-auth: …`, `set_cookie: …`)
     *  supaya ekor sesudah kata skema tak tersisa. */
    private val LOG_HEADER_RE =
        Regex("\\b(authorization|proxy[-_]authorization|cookie|set[-_]cookie|x[-_]api[-_]key|x[-_]auth(?:[-_]token)?|x[-_]csrf[-_]?token|api[-_]key)(\\s*[:=]\\s*)(?:[^\\r\\n]*(?:\\r?\\n[ \\t]+[^\\r\\n]*)*)", RegexOption.IGNORE_CASE)

    /** Nama header nonstandar `auth`/`token` yang nilainya diawali
     *  skema autentikasi (issue #2678): diperlakukan sebagai header
     *  sampai akhir baris, sama seperti [LOG_HEADER_RE]. Tanpa ini
     *  tahap nama:nilai berhenti di whitespace sesudah kata skema
     *  dan kredensialnya tersisa. Nama hitung (`token_count:`)
     *  tak cocok karena pemisah wajib tepat sesudah nama. */
    private val LOG_AUTH_SCHEME_HEADER_RE =
        Regex("\\b(auth|token)(\\s*[:=]\\s*)(?:bearer|basic|token|digest|negotiate)\\b(?:[^\\r\\n]*(?:\\r?\\n[ \\t]+[^\\r\\n]*)*)", RegexOption.IGNORE_CASE)

    /** Dump header Digest tanpa kolon (issue #2740):
     *  `Authorization Digest username=… response=<hash>` —
     *  seluruh daftar parameter sampai akhir baris disamarkan,
     *  bukan hanya token pertama. Pemisah whitespace umum
     *  termasuk newline header terlipat, dan baris kelanjutan
     *  berindentasi ikut ditelan (issue #2809) — parameter di
     *  baris lanjutan tak berindentasi ditutup vonis nama
     *  response/cnonce/opaque di isSecretNameForLog. Pola
     *  header berkolon di atas memakai kelanjutan yang sama. */
    private val LOG_AUTH_DIGEST_BARE_RE =
        Regex("\\b(authorization|proxy[-_]authorization|auth|token)(\\s+)(digest)(\\s+)(?:[^\\r\\n]*(?:\\r?\\n[ \\t]+[^\\r\\n]*)*)", RegexOption.IGNORE_CASE)

    /** Dump header tanpa kolon (issue #2678, diperluas #2740):
     *  `Authorization Bearer …` — nama, skema, dan kredensial hanya
     *  dipisah whitespace (termasuk header terlipat ber-newline).
     *  Skema Negotiate ikut dikenal dan token sesudah skema selalu
     *  disamarkan (fail-closed): token huruf-kecil/pendek tak bisa
     *  dibedakan dari kata prosa. */
    private val LOG_AUTH_SCHEME_BARE_RE =
        Regex("\\b(authorization|proxy[-_]authorization|auth|token)(\\s+)(bearer|basic|token|negotiate)(\\s+)([^\\s,;\\]}\"'<>]+)", RegexOption.IGNORE_CASE)

    /** Pasangan JSON `"nama":"nilai"` / `'nama':123` di teks bebas
     *  (issue #2568); nama divonis [isSecretNameForLog]. Nilai
     *  string ditangkap per potongan kelas karakter (perbaikan
     *  CI #2568): grup alternasi per karakter berekursi di mesin
     *  regex Java pada nilai JSON raksasa. Nama boleh ber-spasi
     *  dan ber-escape unicode, nilai boleh array/objek bersarang
     *  dan angka negatif (issue #2614). */
    private val LOG_JSON_VALUE_RE =
        Regex("([\"'])((?:[A-Za-z_.-]|\\\\u[0-9A-Fa-f]{4})(?:[A-Za-z0-9_.\\- ]|\\\\u[0-9A-Fa-f]{4})*)\\1(\\s*(?:=>|:=|:)\\s*)(\"[^\"\\\\]*(?:\\\\.[^\"\\\\]*)*\"|'[^'\\\\]*(?:\\\\.[^'\\\\]*)*'|\\[(?:[^\\[\\]]|\\[[^\\]]*\\])*\\]|\\{(?:[^{}]|\\{[^{}]*\\})*\\}|-?[0-9]+(?:\\.[0-9]+)?(?:[eE][+-]?[0-9]+)?)", RegexOption.IGNORE_CASE)

    /** `nama: nilai` / `nama=nilai` telanjang di teks bebas
     *  (issue #2568); nilai berhenti di whitespace/pemisah supaya
     *  sisa kalimat log tetap tampil. Nilai tak boleh diawali
     *  `<` (perbaikan CI #2568): penanda hasil tahap sebelumnya
     *  tak boleh disamarkan ulang sampai menelan sisa path
     *  matrix param (nama berkas sesudahnya wajib tetap tampil);
     *  nilai rahasia berawalan `<` tetap tertutup tahap segmen URI.
     *  Nama boleh berawalan pemisah (issue #2611: `_token=…`,
     *  `-token: …`) — awalan ditangkap grup terpisah karena `\b`
     *  tak ada di depan `-`/`.`; vonis memangkas tepi pemisah.
     *  Nilai berkutip diterima (issue #2613: `token: '…'`,
     *  `{token: "…"}` dump objek JS/Python) dengan kutip
     *  dipertahankan callback; nilai boleh memuat satu potongan
     *  berkutip sesudah potongan telanjang/kutip awal (issue
     *  #2931) supaya pasangan tertanam bernilai berkutip tak
     *  terpotong di kutip pembukanya dan bocor di luar match;
     *  nilai telanjang tak boleh memuat
     *  `{[(` supaya nama bersarang di `headers={token: '…'}`
     *  tak tertelan match nama luar yang jinak. */
    /** Parameter Digest telanjang `response=`/`cnonce=`/`opaque=`
     *  (issue #2809): hash/nilai sesi autentikasi. */
    private val LOG_DIGEST_NAME_VALUE_RE =
        Regex("\\b(response|cnonce|opaque)(\\s*[:=]\\s*)[^\\s,;\\]}\"'<]+", RegexOption.IGNORE_CASE)

    private val LOG_NAME_VALUE_RE =
        Regex("(^|[^A-Za-z0-9_.-])([A-Za-z_.-][A-Za-z0-9_.-]*)(\\s*(?:=>|:=|[:=])\\s*)((?:\"[^\"\\\\]*(?:\\\\.[^\"\\\\]*)*\"?|'[^'\\\\]*(?:\\\\.[^'\\\\]*)*'?|[^\\s,;\\]}\"'<{\\[(][^\\s,;\\]}\"'{\\[(]*)(?:[^\\s,;\\]}\"'{\\[(]*(?:\"[^\"\\\\]*(?:\\\\.[^\"\\\\]*)*\"?|'[^'\\\\]*(?:\\\\.[^'\\\\]*)*'?)?[^\\s,;\\]}\"'{\\[(]*)?(?:\\s+(?:\"[^\"\\\\]*(?:\\\\.[^\"\\\\]*)*\"?|'[^'\\\\]*(?:\\\\.[^'\\\\]*)*'?|[^\\s,;\\]}\"'{\\[(]+)(?:\\s+(?:\"[^\"\\\\]*(?:\\\\.[^\"\\\\]*)*\"?|'[^'\\\\]*(?:\\\\.[^'\\\\]*)*'?|[^\\s,;\\]}\"'{\\[(]+))?)?)", RegexOption.IGNORE_CASE)

    /** URL di dalam teks bebas (issue #2568: skema apa pun +
     *  protocol-relative, bukan hanya http — userinfo
     *  `ftp://user:sandi@host`/`//user:sandi@host` sama
     *  rahasianya): berhenti di whitespace atau pembatas markup.
     *  Panjang skema dibatasi 32 char (issue #2866): tanpa batas,
     *  rentetan alfanumerik panjang tanpa `://` membuat pola ini
     *  kuadratik (di tiap posisi kelas skema rakus sampai ujung
     *  lalu mundur selangkah demi selangkah) sehingga satu URI
     *  ±100 KB dari LAN membakar worker puluhan detik hanya untuk
     *  redaksi log. Skema sah terpanjang jauh di bawah 32; skema
     *  lebih panjang tetap tertangkap mulai ≤32 char sebelum
     *  `://` sehingga userinfo/query-nya tetap tersamar. */
    private val LOG_URL_IN_TEXT_RE =
        Regex("(?:[A-Za-z][A-Za-z0-9+.-]{0,31}://|//)[^\\s\"'<>]+", RegexOption.IGNORE_CASE)

    /** Redaksi URL lengkap untuk log (issue #1611): query disamarkan
     *  seperti redactQueryForLog (token/sig/signature/hmac/X-Amz-Signature
     *  dsb.), userinfo otoritas disamarkan, fragmen dibuang. Path
     *  dibiarkan — segmen path tak bisa dibedakan generik dari nama
     *  berkas (rute token server sendiri ditangani redactUriForLog) —
     *  KECUALI segmen berbentuk nilai token modern (issue #2086:
     *  `AIza…`, `sk-proj-…`, `npm_…` dsb. lewat [redactTokenValues])
     *  dan segmen berbentuk `;nama=nilai` / `nama=nilai` (issue
     *  #2207: matrix param di path dipindai nama per segmen, nilai
     *  berhenti di `/` supaya nama berkas sesudahnya tetap tampil;
     *  segmen `nama=nilai` tanpa `;` pun tersamar — fail-closed).
     *  URL tanpa query/userinfo dikembalikan utuh. */
    fun redactUrlForLog(url: String): String {
        if (url.isEmpty()) return url
        val noFrag = url.substringBefore('#')
        val qIdx = noFrag.indexOf('?')
        val beforeQuery = if (qIdx >= 0) noFrag.substring(0, qIdx) else noFrag
        val query = if (qIdx >= 0) noFrag.substring(qIdx) else ""
        // Samarkan userinfo: semua sebelum '@' terakhir di otoritas.
        // Protocol-relative `//user:sandi@host` (issue #2568)
        // otoritasnya mulai sesudah `//` tanpa skema.
        val schemeIdx = beforeQuery.indexOf("://")
        val authStart = when {
            schemeIdx >= 0 -> schemeIdx + 3
            beforeQuery.startsWith("//") -> 2
            else -> -1
        }
        val maskedBase = if (authStart >= 0) {
            val afterScheme = authStart
            val slashIdx = beforeQuery.indexOf('/', afterScheme)
            val authority = if (slashIdx >= 0) {
                beforeQuery.substring(afterScheme, slashIdx)
            } else {
                beforeQuery.substring(afterScheme)
            }
            val at = authority.lastIndexOf('@')
            if (at >= 0) {
                beforeQuery.substring(0, afterScheme) + "<redacted>" + authority.substring(at) +
                    if (slashIdx >= 0) beforeQuery.substring(slashIdx) else ""
            } else {
                beforeQuery
            }
        } else {
            beforeQuery
        }
        // Matrix param di path (issue #2207): `;nama=nilai` di segmen
        // path — dan pemisah `;` di query — sebelumnya lolos karena
        // redactUrlForLog tak pernah memindai nama di path dan
        // LOG_SECRET_RE hanya mengenal delimiter `^|[?&]|%3F|%26`.
        // Tiap segmen path dipindai sendiri supaya nilai berhenti di
        // `/` (nama berkas sesudah `;nama=nilai` tetap tampil);
        // delimiter `;`/`%3B` kini dikenal kedua pola nama (di atas).
        // Segmen berbentuk `nama=nilai` tanpa `;` pun ikut tersamar
        // (jangkar `^`): segmen path berbentuk kredensial adalah
        // kredensial — fail-closed yang diterima.
        val maskedPath = maskedBase.split('/').joinToString("/") { segment ->
            redactSecretNames(segment)
        }
        return redactTokenValues(maskedPath) + if (query.isEmpty()) "" else redactQueryForLog(query)
    }

    /** True bila salah satu segmen path adalah ".." (traversal), tanpa menolak
     *  nama sah yang hanya mengandung titik ganda seperti "my..video".
     *  Pindai manual tanpa split/trim: dipanggil di jalur request upload
     *  sehingga alokasi daftar + string trim per panggilan hanya membebani GC. */
    fun containsTraversalSegment(path: String): Boolean {
        var i = 0
        val n = path.length
        while (i <= n) {
            var j = i
            while (j < n && path[j] != '/') j++
            // Samakan trim(): abaikan whitespace tepi (char <= spasi).
            var s = i
            var e = j
            while (s < e && path[s] <= ' ') s++
            while (e > s && path[e - 1] <= ' ') e--
            if (e - s == 2 && path[s] == '.' && path[s + 1] == '.') return true
            i = j + 1
        }
        return false
    }

    /** ID internal upload hanya boleh token aman; larang separator dan traversal. */
    fun isUploadIdAllowed(id: String): Boolean = UPLOAD_ID_RE.matches(id)

    /** Cache root FS segar hanya dalam TTL (issue #1917): predikat
     *  murni agar bisa di-unit-test. `builtAtMs` memakai jam yang
     *  sama dengan `nowMs` (pemanggil memakai elapsedRealtime, jadi
     *  lompatan jam dinding tak membuat cache basi lama atau segar
     *  prematur). Batas tegas `< ttlMs`: tepat di TTL cache sudah
     *  basi dan root dibangun ulang terhadap izin live. */
    fun isFsRootsCacheFresh(builtAtMs: Long, nowMs: Long, ttlMs: Long): Boolean =
        builtAtMs > 0 && ttlMs > 0 && nowMs >= builtAtMs && nowMs - builtAtMs < ttlMs

    /** Canonicalisasi daftar root SEKALI (satu I/O per root): hasilnya
     *  dipakai ulang oleh isPathAllowedFast agar request file manager tak
     *  membayar canonicalize N root di tiap dari belasan cek per request.
     *  Root yang gagal di-canonical dibuang (sama seperti cek per-panggilan). */
    fun canonicalRootPaths(roots: List<File>): List<String> =
        roots.mapNotNull { runCatching { it.canonicalFile.absolutePath }.getOrNull() }.distinct()

    /** Extra folder yang masih boleh jadi root serve SAAT INI (issue
     *  #1887): tiap baris tersimpan dikanonikkan lalu dinilai ulang
     *  terhadap [isUserFolderPathAllowed] dengan akses penuh yang
     *  berlaku — akar volume gugur begitu akses penuh mati (saklar OFF
     *  / izin sistem dicabut), begitu pula baris basi lain (mis.
     *  `Android/`). Baris tersimpan TIDAK dihapus/diubah: simpan ulang
     *  dengan akses penuh menyalakannya lagi. Murni agar bisa
     *  di-unit-test. */
    fun serveExtraFolders(extraFolders: List<String>, fullAccess: Boolean): List<File> =
        // Plafon konsumen (issue #2934): kanonikalisasi per
        // entri berhenti di entri pertama berplafon; baris
        // tersimpan dan inventaris hibah SAF tetap utuh.
        StoragePrefs.folderConsumerEntries(extraFolders).mapNotNull { raw ->
            val canonical = runCatching { File(raw).canonicalFile.absolutePath }.getOrNull()
                ?: return@mapNotNull null
            if (isUserFolderPathAllowed(canonical, fullAccess)) File(canonical) else null
        }

    /** Folder teks yang masih boleh jadi root serve SAAT INI (issue
     *  #1995): pola yang sama dengan [serveExtraFolders] — nilai
     *  tersimpan dikanonikkan lalu dinilai ulang terhadap
     *  [isUserFolderPathAllowed] dengan akses penuh yang berlaku, jadi
     *  akar volume yang disimpan saat akses penuh aktif hilang dari
     *  daftar serve begitu akses itu mati, tanpa menghapus nilai
     *  tersimpan. Sebelumnya folder teks ditelan mentah di
     *  [allowedFsRoots] dan di kartu root File Manager, sehingga
     *  celah yang ditutup #1887/#1918 untuk Extra folder tetap
     *  terbuka untuk folder teks. Murni agar bisa di-unit-test. */
    fun serveTextFolder(textFolder: String?, fullAccess: Boolean): File? {
        if (textFolder.isNullOrBlank()) return null
        val canonical = runCatching { File(textFolder).canonicalFile.absolutePath }.getOrNull()
            ?: return null
        return if (isUserFolderPathAllowed(canonical, fullAccess)) File(canonical) else null
    }

    /** Root filesystem yang diizinkan untuk tulis (#1639): SATU sumber
     *  untuk admission (HttpControlServer) dan validasi-ulang saat tulis
     *  (FileSaver) — keputusan keamanan ini tak boleh didupkan di dua
     *  tempat. Isinya: folder unduhan internal aplikasi, folder teks,
     *  folder ekstra, /storage/emulated/0 bila full access aktif, dan
     *  folder Downloads publik di API < 29. Butuh Context (bukan murni
     *  JVM); daftarnya di-canonical pemanggil lewat [canonicalRootPaths].
     *  Validasi ulang saat dipakai (issue #1887): Extra folder tidak
     *  lagi ditelan mentah — tiap baris dinilai ulang lewat
     *  [serveExtraFolders] terhadap akses penuh yang BERLAKU saat ini
     *  ([Permissions.hasFullAccess], bukan pref mentah), jadi akar
     *  volume yang tersimpan saat akses penuh aktif hilang dari daftar
     *  serve begitu akses itu mati, tanpa menghapus baris tersimpan.
     *  Folder teks dinilai ulang dengan cara yang sama (issue #1995)
     *  lewat [serveTextFolder] — sebelumnya ia ditelan mentah. */
    fun allowedFsRoots(context: Context): List<File> {
        val roots = mutableListOf<File>()
        roots.add(File(context.filesDir, "downloads"))
        val fullAccess = Permissions.hasFullAccess(context)
        serveTextFolder(StoragePrefs.getTextFolder(context), fullAccess)?.let { roots.add(it) }
        roots.addAll(serveExtraFolders(StoragePrefs.getExtraFolders(context), fullAccess))
        if (fullAccess) {
            roots.add(File("/storage/emulated/0"))
        }
        if (Build.VERSION.SDK_INT < 29) {
            @Suppress("DEPRECATION")
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                ?.let { roots.add(it) }
        }
        return roots
    }

    /** Path dalam jangkauan root yang diizinkan (menangkal path
     *  traversal), dengan root yang sudah di-canonical lewat
     *  [canonicalRootPaths]: hemat canonicalize N root per panggilan
     *  (target tetap di-canonical per panggilan — satu path). Wrapper
     *  varian List<File> dihapus pada issue #1017 karena tak pernah
     *  dipanggil produksi. Murni agar bisa di-unit-test. */
    fun isPathAllowedFast(path: String, canonicalRoots: List<String>): Boolean {
        if (path.isBlank()) return false
        val target = runCatching { File(path).canonicalFile.absolutePath }.getOrNull()
            ?: return false
        return isCanonicalAllowed(target, canonicalRoots)
    }

    /** Cek batas untuk path yang SUDAH kanonik: hasEscapingSymlink
     *  meng-kanonikkan tiap direktori anak sendiri, jadi memanggil
     *  isPathAllowedFast dari sana membayar canonicalize kedua yang
     *  identik per anak (issue #1115). */
    fun isCanonicalAllowed(canonicalTarget: String, canonicalRoots: List<String>): Boolean =
        canonicalRoots.any { rp -> canonicalTarget == rp || canonicalTarget.startsWith(rp + File.separator) }

    /** Metadata entri listing (ukuran/mtime/token) dan statistik subtree
     *  boleh dicetak hanya bila target KANONIKAL entri itu berada di
     *  dalam root yang diizinkan (issue #2058): symlink di dalam folder
     *  unduhan yang menunjuk ke luar root (mis. folder privat aplikasi
     *  lain) sebelumnya tampil di File Manager remote lengkap dengan
     *  itemCount/totalSize targetnya, karena `fsStats` meng-kanonikkan
     *  akar tetapi tak pernah menilai akar itu — berbeda dengan
     *  anak-anaknya yang dicek dan dilewati bila di luar root (#1587).
     *  Vonis yang sama dipakai akar `fsStats` dan tiap entri halaman
     *  listing; nama entri sendiri tetap tampil (namanya berada di
     *  dalam folder yang diizinkan). Murni, bisa diuji. */
    fun isFsEntryMetadataAllowed(canonicalEntryPath: String, canonicalRoots: List<String>): Boolean =
        isCanonicalAllowed(canonicalEntryPath, canonicalRoots)

    /** Penjumlahan ukuran jenuh (issue #2746): total statistik
     *  folder tak boleh meluap negatif oleh berkas sparse raksasa —
     *  angka negatif meloloskan pra-cek ukuran ZIP. Masukan
     *  negatif dijepit ke nol. Murni agar bisa diuji. */
    fun saturatingAddSizes(a: Long, b: Long): Long {
        val x = a.coerceAtLeast(0L)
        val y = b.coerceAtLeast(0L)
        return if (x > Long.MAX_VALUE - y) Long.MAX_VALUE else x + y
    }

    /** True bila [canonicalTarget] PERSIS salah satu root yang diizinkan.
     *  Root itu sendiri adalah batas wilayah, bukan isi yang boleh
     *  dimanipulasi: tanpa penjaga ini satu panggilan delete bisa menghapus
     *  utuh root (folder unduhan, atau /storage/emulated/0 saat Full access)
     *  karena isPathAllowedFast menerima target == root. Murni, bisa diuji. */
    fun isAllowedRootItself(canonicalTarget: String, canonicalRoots: List<String>): Boolean =
        canonicalRoots.any { it == canonicalTarget }

    /** True bila path KANONIKAL berada di penyimpanan eksternal
     *  bersama (di bawah `/storage/` atau alias `/sdcard/`). Path
     *  privat aplikasi — `/data/data/<paket>` dan sejenisnya — tak
     *  pernah lolos: pembeda ini dipakai jalur hapus FileSaver
     *  (issue #1811) untuk tetap bisa menghapus berkas TERBITAN
     *  SENDIRI di penyimpanan eksternal walau root settings saat ini
     *  sudah tak mencakupnya (pref full-access dimatikan, folder teks
     *  diganti), tanpa membuka penghapusan ke wilayah privat aplikasi
     *  lain. Awalan wajib batas segmen (`/storageevil` bukan
     *  eksternal). Murni, bisa diuji; nilai harapan dibuktikan port
     *  Python 1:1 (audit putaran 3, port-1811.py). */
    fun isOnExternalStorage(canonicalPath: String): Boolean =
        canonicalPath == "/storage" || canonicalPath.startsWith("/storage/") ||
            canonicalPath == "/sdcard" || canonicalPath.startsWith("/sdcard/")

    /** True bila direktori induk KANONIKAL adalah direktori kandidat
     *  terbit yang dikenal aplikasi atau subfoldernya (issue #1838):
     *  pengetatan admission hapus #1811 — berada di penyimpanan
     *  eksternal bersama saja TIDAK cukup, karena daftar impor/rusak
     *  bisa menanam filePath ke folder asing mana pun di /storage
     *  (DCIM, Pictures, Android/data aplikasi lain) dan berkas asing
     *  itu ikut terhapus permanen. Kandidat dibangun FileSaver dari
     *  mesin kandidat #1805 (resolusi semua item: folder unduhan
     *  internal, Download publik, folder teks, folder tujuan item,
     *  direktori partial teresolusi) ditambah direktori warisan
     *  yang terbukti pernah menampung staging terbitan (klaim
     *  #1682). Batas segmen wajib: DownloadEvil bukan Download.
     *  Murni, bisa diuji; nilai harapan dibuktikan port Python 1:1
     *  (maraton putaran 4, port_1838.py). */
    fun isKnownPublishDir(canonicalParent: String, knownCanonicalDirs: Collection<String>): Boolean =
        knownCanonicalDirs.any { dir ->
            canonicalParent == dir || canonicalParent.startsWith(dir + "/")
        }

    /** True bila [dir] memuat direktori turunan (termasuk symlink direktori)
     *  yang lokasi kanonikalnya KELUAR dari root yang diizinkan.
     *  `deleteRecursively` mengikuti symlink direktori anak, jadi pra-cek
     *  kanonikal hanya pada direktori teratas tidak cukup: symlink
     *  bersarang bisa menyeret penghapusan ke target luar root (issue
     *  #159). Symlink FILE tidak dinilai — menghapusnya hanya melepas
     *  tautan, tidak menyentuh target. Ketidakmampuan memverifikasi satu
     *  pun anak dianggap berbahaya (gagal-tertutup). SYMLINK PUTUS
     *  (issue #2076, susulan #2060): `child.isDirectory` bernilai false
     *  untuk tautan putus (targetnya tak ada), jadi anak itu dulu
     *  dilewati `continue` tanpa pernah dikanonikkan — vonis salah
     *  "aman" walau targetnya (yang dibuat belakangan) di luar root.
     *  Karena itu anak yang tak `exists()` — `exists()` mengikuti
     *  tautan, jadi false tepat untuk tautan putus maupun anak yang
     *  lenyap di tengah pemeriksaan — dinilai berbahaya sebelum cek
     *  direktori. Tautan putus ke BERKAS ikut ditolak di sini:
     *  pengetatan sengaja gagal-tertutup, karena targetnya tak
     *  terverifikasi; hapus folder berisi tautan putus berkas yang
     *  tadinya lolos kini ditolak sampai tautannya dibersihkan dulu.
     *  Sengaja tanpa `Files.readSymbolicLink`/`Os.readlink` (alasan
     *  yang sama seperti [isSingleFileEscaping]): tanpa itu tautan
     *  putus ke direktori tak bisa dibedakan dari tautan putus ke
     *  berkas, jadi penjaga eksistensi diberlakukan untuk semua anak. */
    fun hasEscapingSymlink(dir: File, canonicalRoots: List<String>): Boolean {
        val visited = HashSet<String>()
        val stack = ArrayDeque<File>()
        stack.add(dir)
        while (stack.isNotEmpty()) {
            val cur = stack.removeLast()
            // Gagal me-list satu subpohon = anaknya tak bisa
            // diverifikasi: gagal-tertutup, seperti janji KDoc di atas
            // (issue #1096). Pola ?: continue lama melewati seluruh
            // subpohon tanpa pemeriksaan, jadi symlink lepas di
            // dalamnya tak terlihat oleh pra-cek delete/move.
            val children = runCatching { cur.listFiles() }.getOrNull() ?: return true
            for (child in children) {
                // Tautan putus / anak yang lenyap: target tak
                // terverifikasi (issue #2076, lihat KDoc).
                if (!child.exists()) return true
                if (!child.isDirectory) continue
                val canon = runCatching { child.canonicalFile.absolutePath }.getOrNull()
                    ?: return true
                if (!isCanonicalAllowed(canon, canonicalRoots)) return true
                if (visited.add(canon)) stack.add(child)
            }
        }
        return false
    }

    /** True bila [dir] memuat symlink FILE yang lokasi kanonikalnya
     *  KELUAR dari root yang diizinkan (issue #1582). Sengaja TERPISAH
     *  dari [hasEscapingSymlink] yang hanya menilai direktori: menghapus
     *  symlink file hanya melepas tautan (tak menyentuh target) sehingga
     *  delete/rename boleh membiarkannya — tetapi SALIN mengikuti
     *  symlink file, jadi fallback salin move lintas volume akan
     *  menyalin isi target luar sebagai berkas biasa di dalam root.
     *  Karena itu cek ini hanya dipakai jalur salin. Symlink ke target
     *  di DALAM root aman (isi yang tersalin memang milik root).
     *  Ketidakmampuan memverifikasi satu pun anak dianggap berbahaya
     *  (gagal-tertutup), seperti kakaknya. SYMLINK PUTUS (issue #2076,
     *  susulan #2060): `canonicalFile` JVM TIDAK mengurai symlink yang
     *  targetnya tak ada — ia mengembalikan path tautan itu sendiri
     *  (di dalam root), jadi vonis kanonikal salah "aman" walau
     *  targetnya di luar root. Karena itu anak yang tak `exists()` —
     *  `exists()` mengikuti tautan, jadi false tepat untuk tautan
     *  putus maupun anak yang lenyap di tengah pemeriksaan — dinilai
     *  berbahaya sebelum kanonikasi, pola yang sama seperti
     *  [isSingleFileEscaping]. Symlink putus ke DALAM root ikut
     *  ditolak; bukan pelemahan — salin fallback di call-site toh
     *  membuka sumber lewat O_NOFOLLOW, jadi move atas symlink apa
     *  pun memang gagal-tertutup di sana. */
    fun hasEscapingFileSymlink(dir: File, canonicalRoots: List<String>): Boolean {
        val visited = HashSet<String>()
        val stack = ArrayDeque<File>()
        stack.add(dir)
        while (stack.isNotEmpty()) {
            val cur = stack.removeLast()
            val children = runCatching { cur.listFiles() }.getOrNull() ?: return true
            for (child in children) {
                // Tautan putus / anak yang lenyap: target tak
                // terverifikasi (issue #2076, lihat KDoc).
                if (!child.exists()) return true
                // Kanonikal per anak (berkas DAN direktori): symlink
                // file ke luar root terungkap di sini — anak biasa di
                // dalam root selalu kanonik di dalam root.
                val canon = runCatching { child.canonicalFile.absolutePath }.getOrNull()
                    ?: return true
                if (!isCanonicalAllowed(canon, canonicalRoots)) return true
                if (child.isDirectory && visited.add(canon)) stack.add(child)
            }
        }
        return false
    }

    /** True bila berkas TUNGGAL [file] lolos dari root yang diizinkan
     *  (issue #2060): path kanonikalnya — symlink pada komponen akhir
     *  ikut terurai — berada DI LUAR root. Sengaja TERPISAH dari
     *  [hasEscapingFileSymlink]: penjaga itu memanggil `listFiles()`
     *  pada argumennya, jadi berkas tunggal selalu gagal-list dan
     *  gagal-tertutup (true) untuk SEMUA berkas, termasuk yang sah —
     *  tak bisa dipakai ulang untuk berkas tunggal. Vonis ini menutup
     *  celah fallback salin `move`: kedua penjaga lama dijaga
     *  `file.isDirectory`, jadi symlink berkas tunggal ke luar root
     *  lolos sampai `copyTo` yang mengikuti tautan. Symlink ke DALAM
     *  root dinilai aman di sini (isinya memang milik root) — lapisan
     *  atomik `openNoFollowInput` di call-site tetap menolak
     *  menyalinnya sebagai berkas biasa. Ketidakmampuan meng-kanonikkan
     *  dianggap berbahaya (gagal-tertutup), seperti kakaknya. SYMLINK
     *  PUTUS (issue #2060, susulan): `canonicalFile` JVM TIDAK
     *  mengurai symlink yang targetnya tak ada — ia mengembalikan
     *  path tautan itu sendiri (di dalam root), jadi vonis kanonikal
     *  salah "aman" walau targetnya di luar root (terbukti CI: hanya
     *  asersi symlink putus yang gagal, empat asersi lain lolos).
     *  Karena itu berkas yang tak `exists()` — `exists()` mengikuti
     *  tautan, jadi false tepat untuk tautan putus maupun berkas yang
     *  memang tak ada — dinilai berbahaya sebelum kanonikasi: target
     *  yang tak bisa diverifikasi gagal-tertutup. Symlink putus ke
     *  DALAM root ikut ditolak; bukan pelemahan — salin fallback di
     *  call-site toh membuka sumber lewat O_NOFOLLOW, jadi move atas
     *  symlink apa pun memang gagal-tertutup di sana. Sengaja TIDAK
     *  membaca target lewat `Files.readSymbolicLink`: repo memakai
     *  varian desugar tanpa nio, jadi API itu (API 26) lolos lint
     *  NewApi dan crash di bawah API 26; `Os.readlink` pun tak bisa
     *  dipakai di sini karena `Os` adalah stub di unit test JVM.
     *  Murni, bisa di-unit-test. */
    fun isSingleFileEscaping(file: File, canonicalRoots: List<String>): Boolean {
        // Tautan putus / berkas tak ada: target tak terverifikasi.
        if (!file.exists()) return true
        val canon = runCatching { file.canonicalFile.absolutePath }.getOrNull()
            ?: return true
        return !isCanonicalAllowed(canon, canonicalRoots)
    }

    /** True bila [path] — atau salah satu leluhurnya — adalah tautan
     *  simbol yang targetnya tak ada (issue #2210): `canonicalFile`
     *  JVM TIDAK mengurai symlink yang targetnya tak ada — ia
     *  mengembalikan path tautan itu sendiri (pola yang sama seperti
     *  [isSingleFileEscaping] #2060), jadi vonis kanonik atas tautan
     *  putus tak bisa dipercaya dan butuh penjaga eksistensi eksplisit
     *  di sini. Tautan putus dibedakan dari nama yang memang belum ada
     *  lewat daftar induknya: tautan putus MUNCUL di `list()` induk,
     *  nama yang belum ada tidak. Sengaja tanpa
     *  `Files.readSymbolicLink`/`Os.readlink` (alasan yang sama seperti
     *  [isSingleFileEscaping]: repo memakai varian desugar tanpa nio,
     *  API itu lolos lint NewApi dan crash di bawah API 26; `Os`
     *  adalah stub di unit test JVM). Daftar induk yang tak bisa dibaca
     *  (null — mis. tanpa izin) berarti tak diketahui: bukan putus
     *  (fail-open ke perilaku lama; pemanggil jatuh ke leksikal).
     *  Murni java.io, bisa di-unit-test. */
    fun isDanglingSymlinkPath(path: String): Boolean {
        if (!path.startsWith('/')) return false
        var prefix = ""
        for (seg in path.split('/')) {
            if (seg.isEmpty()) continue
            val parent = prefix.ifEmpty { "/" }
            prefix += "/$seg"
            val file = File(prefix)
            if (!file.exists()) {
                val siblings = runCatching { File(parent).list() }.getOrNull()
                if (siblings != null && seg in siblings) return true
            }
        }
        return false
    }

    /** Satu frame tumpukan hapus terverifikasi: direktori yang sedang
     *  dihabiskan anaknya, kanonikalnya yang dicatat saat dikunjungi,
     *  daftar anak yang dijepret saat itu, dan posisi anak berikutnya. */
    private class DeleteFrame(
        val dir: File,
        val dirCanon: String,
        val children: List<File>,
        var index: Int,
        // Path relatif direktori ini terhadap akar hapus ("" = akar),
        // dipakai rekonsiliasi salin-vs-hapus (issue #2129); dan
        // penanda anak yang sengaja dilewati karena lahir sesudah salin.
        val rel: String = "",
        var skipped: Boolean = false
    )

    /** Satu frame tumpukan salin terverifikasi: pasangan direktori
     *  sumber-tujuan yang sedang disalin anaknya, kanonikal keduanya
     *  yang dicatat saat dikunjungi, daftar anak sumber yang dijepret
     *  saat itu, dan posisi anak berikutnya. */
    private class CopyFrame(
        val srcDir: File,
        val dstDir: File,
        val srcCanon: String,
        val dstCanon: String,
        val children: List<File>,
        var index: Int,
        // Path relatif direktori sumber ini terhadap akar salin
        // ("" = akar), dipakai membangun himpunan yang tersalin
        // (issue #2129).
        val rel: String = ""
    )

    /** Hapus pohon direktori TANPA PERNAH mengikuti symlink (issue
     *  #2109) — pengganti `deleteRecursively()` untuk pohon yang
     *  dikendalikan pengguna. `deleteRecursively()` mengikuti symlink
     *  direktori anak, jadi vonis pra-cek seluruh subtree sekali di
     *  awal tidak cukup: anak yang ditukar symlink ke luar root di
     *  antara pra-cek dan penghapusan ikut menyeret target korban.
     *
     *  Pola yang dipakai adalah pola `ZipCreator.zipFile`: tiap simpul
     *  divonis kanonikal ulang TEPAT saat dikunjungi, bukan sekali di
     *  awal. Direktori ASLI dikenali lewat kanonikalnya yang persis
     *  `kanonikal(induk) + "/" + nama` — symlink direktori (ke dalam
     *  maupun ke luar root) tidak memenuhi persamaan itu, jadi tidak
     *  pernah ditelusuri: tautannya saja yang dilepas lewat
     *  `delete()`, isi targetnya utuh. Berkas dan symlink berkas juga
     *  hanya dilepas lewat `delete()`, yang tidak pernah mengikuti
     *  tautan. Sebelum menyentuh tiap anak, kanonikal induk
     *  diverifikasi ulang ([dirStillCanonical]): induk yang ditukar
     *  symlink sesudah anak sebelumnya dihapus membuat path anak
     *  berikutnya mendarat di folder korban.
     *
     *  Perubahan perilaku yang disengaja (fail-closed): folder berisi
     *  symlink direktori ke DALAM root kini hanya kehilangan
     *  tautannya — isi targetnya tidak lagi ikut terhapus seperti
     *  `deleteRecursively()` dulu. Tautan putus tetap ditolak
     *  (gagal-tertutup, seperti [hasEscapingSymlink] #2076): target
     *  yang tak terverifikasi tidak dihapus. Gagal me-list satu
     *  direktori pun gagal-tertutup. Murni, bisa di-unit-test.
     *
     *  Rekonsiliasi salin-vs-hapus (issue #2129): bila pemanggil
     *  menyerahkan `copied` — himpunan path relatif (dipisah "/")
     *  yang disalin [copyTreeVerified] — hanya anak yang ada di
     *  himpunan itu yang dihapus. Anak yang lahir sesudah jepretan
     *  salin (mis. `.part` unduhan lain selama `move` lintas volume)
     *  dilewati dan direktori yang menaunginya — beserta semua
     *  leluhurnya sampai akar — dibiarkan utuh, jadi berkas baru itu
     *  tidak hilang diam-diam; true tetap berarti "semua yang disalin
     *  sudah terhapus". Tanpa `copied` (null), perilaku lama
     *  dipertahankan: semua anak yang ter-list dihapus. Murni, bisa
     *  di-unit-test. */
    fun deleteTreeVerified(
        dir: File,
        canonicalRoots: List<String>,
        copied: Set<String>? = null
    ): Boolean {
        if (!dir.exists()) return false
        val topCanon = runCatching { dir.canonicalFile.absolutePath }.getOrNull()
            ?: return false
        if (!isCanonicalAllowed(topCanon, canonicalRoots)) return false
        if (!dir.isDirectory) return dir.delete()
        val parentCanon = dir.parentFile?.let {
            runCatching { it.canonicalFile.absolutePath }.getOrNull()
        } ?: return false
        // Akar yang sendiri symlink direktori: lepas tautannya saja,
        // jangan telusuri targetnya.
        if (topCanon != parentCanon + File.separator + dir.name) return dir.delete()
        val rootChildren = runCatching { dir.listFiles() }.getOrNull() ?: return false
        val stack = ArrayDeque<DeleteFrame>()
        stack.addLast(DeleteFrame(dir, topCanon, rootChildren.toList(), 0, ""))
        while (stack.isNotEmpty()) {
            val frame = stack.last()
            if (frame.index >= frame.children.size) {
                // Semua anak selesai: direktori yang masih menyimpan
                // anak yang dilewati (lahir sesudah salin, issue #2129)
                // dibiarkan utuh — bukan kegagalan hapus — dan induknya
                // ditandai agar tidak ikut mencoba hapus: anak yang
                // tertinggal membuat induk tak kosong, jadi dir.delete()
                // di sana pasti gagal dan akan menggagalkan seluruh hapus
                // (lalu pemanggil move me-rollback target).
                stack.removeLast()
                if (frame.skipped) {
                    if (stack.isNotEmpty()) stack.last().skipped = true
                    continue
                }
                // Verifikasi ulang direktori ini masih yang sama
                // sebelum melepasnya.
                if (!dirStillCanonical(frame.dir, frame.dirCanon)) return false
                if (!frame.dir.delete()) return false
                continue
            }
            val child = frame.children[frame.index++]
            // Rekonsiliasi salin-vs-hapus (issue #2129): anak yang
            // tidak ada di himpunan tersalin lahir sesudah jepretan
            // salin — jangan hapus, tandai induknya agar dibiarkan utuh.
            val childRel = if (frame.rel.isEmpty()) child.name else frame.rel + "/" + child.name
            if (copied != null && childRel !in copied) {
                frame.skipped = true
                continue
            }
            // Vonis ulang induk sebelum menyentuh anak berikutnya.
            if (!dirStillCanonical(frame.dir, frame.dirCanon)) return false
            // Tautan putus / anak yang lenyap: target tak terverifikasi.
            if (!child.exists()) return false
            if (child.isDirectory) {
                val childCanon = runCatching { child.canonicalFile.absolutePath }.getOrNull()
                    ?: return false
                if (childCanon == frame.dirCanon + File.separator + child.name) {
                    // Direktori asli: kanonikalnya pasti di dalam root
                    // karena induknya di dalam root — cek batas tetap
                    // diberlakukan sebagai penahan ganda.
                    if (!isCanonicalAllowed(childCanon, canonicalRoots)) return false
                    val grandchildren = runCatching { child.listFiles() }.getOrNull()
                        ?: return false
                    stack.addLast(DeleteFrame(child, childCanon, grandchildren.toList(), 0, childRel))
                } else {
                    // Symlink direktori ke mana pun: lepas tautannya
                    // saja, jangan telusuri targetnya — isi target
                    // korban maupun target di dalam root tetap utuh.
                    if (!child.delete()) return false
                }
            } else {
                // Berkas atau symlink berkas: delete() hanya melepas
                // tautan/berkas itu sendiri, tak pernah mengikuti tautan.
                if (!child.delete()) return false
            }
        }
        return true
    }

    /** Salin pohon direktori dengan vonis kanonikal ulang per-anak
     *  (issue #2109) — pengganti `copyRecursively()` untuk fallback
     *  salin `move` lintas volume. `copyRecursively()` mengikuti
     *  symlink direktori dan berkas anak, jadi vonis pra-cek seluruh
     *  subtree sekali di awal tidak cukup: anak yang ditukar symlink
     *  ke luar root di antara pra-cek dan penyalinan membuat isi
     *  target korban ikut tersalin ke dalam root.
     *
     *  Pola yang dipakai adalah pola `ZipCreator.zipFile`: tiap simpul
     *  divonis kanonikal ulang TEPAT saat dikunjungi. Direktori ASLI
     *  dikenali lewat persamaan kanonikal yang sama seperti
     *  [deleteTreeVerified]; symlink direktori (ke dalam maupun ke
     *  luar root) DITOLAK — isinya tidak disalin, karena menyalinnya
     *  berarti membaca target yang bukan bagian pohon sumber, dan
     *  tahap hapus sesudahnya akan melepas tautannya saja. Berkas
     *  disalin lewat [copyFile] yang wajib tanpa-follow di call-site
     *  (di produksi: buka sumber `O_NOFOLLOW` + buat tujuan
     *  `O_CREAT|O_EXCL|O_NOFOLLOW`, pola #2060): symlink berkas apa
     *  pun — termasuk ke dalam root — membuat penyalin itu gagal,
     *  jadi salinan tidak pernah berisi isi target tautan. Sebelum
     *  menyentuh tiap anak, kanonikal induk sumber DAN induk tujuan
     *  diverifikasi ulang: induk yang ditukar symlink sesudah anak
     *  sebelumnya disalin membuat path anak berikutnya membaca/
     *  menulis folder korban. Direktori tujuan dibuat lewat `mkdir()`
     *  lalu kanonikalnya dicocokkan dengan yang diharapkan, jadi
     *  tautan yang ditanam di jalur tujuan juga tertangkap.
     *
     *  Tujuan tingkat atas yang SUDAH ADA melempar
     *  `FileAlreadyExistsException` (kontrak yang sama dengan
     *  `copyRecursively(overwrite = false)`) supaya pembersih
     *  pemanggil tidak menghapus berkas tujuan yang sah (issue #177);
     *  kegagalan lain mengembalikan null. Tautan putus dan gagal
     *  me-list satu direktori gagal-tertutup. Murni kecuali [copyFile],
     *  bisa di-unit-test dengan penyalin suntikan.
     *
     *  Nilai kembali (issue #2129): himpunan path relatif (dipisah
     *  "/") tiap simpul yang tersalin — berkas maupun direktori —
     *  relatif terhadap akar sumber; berkas tunggal mengembalikan
     *  himpunan kosong (akarnya sendiri bukan anak). Pemanggil `move`
     *  lintas volume menyerahkan himpunan ini ke [deleteTreeVerified]
     *  supaya hapus sumber hanya menghapus yang benar-benar tersalin:
     *  berkas yang lahir selama salin tidak ikut terhapus diam-diam. */
    fun copyTreeVerified(
        src: File,
        dst: File,
        canonicalRoots: List<String>,
        copyFile: (File, File) -> Boolean
    ): Set<String>? {
        if (!src.exists()) return null
        val srcCanon = runCatching { src.canonicalFile.absolutePath }.getOrNull()
            ?: return null
        if (!isCanonicalAllowed(srcCanon, canonicalRoots)) return null
        if (!src.isDirectory) return if (copyFile(src, dst)) emptySet() else null
        val parentCanon = src.parentFile?.let {
            runCatching { it.canonicalFile.absolutePath }.getOrNull()
        } ?: return null
        // Sumber yang sendiri symlink direktori: jangan salin isi
        // targetnya — jalur cepat renameTo tetap memindahkan tautannya.
        if (srcCanon != parentCanon + File.separator + src.name) return null
        // Kanonikal tujuan yang diharapkan dihitung SEBELUM mkdir agar
        // penukaran tujuan di tengah jalan tertangkap.
        val dstParentCanon = dst.parentFile?.let {
            runCatching { it.canonicalFile.absolutePath }.getOrNull()
        } ?: return null
        val expectedDstCanon = dstParentCanon + File.separator + dst.name
        if (!dst.mkdir()) {
            if (dst.exists()) throw kotlin.io.FileAlreadyExistsException(dst)
            return null
        }
        if (runCatching { dst.canonicalFile.absolutePath }.getOrNull() != expectedDstCanon) {
            return null
        }
        val rootChildren = runCatching { src.listFiles() }.getOrNull() ?: return null
        // Himpunan yang tersalin (issue #2129): diisi tiap simpul yang
        // berhasil disalin, dipakai hapus sumber sebagai rekonsiliasi.
        val copied = mutableSetOf<String>()
        val stack = ArrayDeque<CopyFrame>()
        stack.addLast(CopyFrame(src, dst, srcCanon, expectedDstCanon, rootChildren.toList(), 0, ""))
        while (stack.isNotEmpty()) {
            val frame = stack.last()
            if (frame.index >= frame.children.size) {
                stack.removeLast()
                continue
            }
            val child = frame.children[frame.index++]
            // Vonis ulang kedua induk sebelum menyentuh anak berikutnya.
            if (!dirStillCanonical(frame.srcDir, frame.srcCanon)) return null
            if (!dirStillCanonical(frame.dstDir, frame.dstCanon)) return null
            // Tautan putus / anak yang lenyap: target tak terverifikasi.
            if (!child.exists()) return null
            val childCanon = runCatching { child.canonicalFile.absolutePath }.getOrNull()
                ?: return null
            if (!isCanonicalAllowed(childCanon, canonicalRoots)) return null
            val dstChild = File(frame.dstDir, child.name)
            val childRel = if (frame.rel.isEmpty()) child.name else frame.rel + "/" + child.name
            if (child.isDirectory) {
                if (childCanon != frame.srcCanon + File.separator + child.name) {
                    // Symlink direktori: jangan salin isi targetnya.
                    return null
                }
                if (!dstChild.mkdir()) return null
                val dstChildCanon = runCatching { dstChild.canonicalFile.absolutePath }.getOrNull()
                    ?: return null
                if (dstChildCanon != frame.dstCanon + File.separator + child.name) return null
                val grandchildren = runCatching { child.listFiles() }.getOrNull()
                    ?: return null
                copied.add(childRel)
                stack.addLast(
                    CopyFrame(child, dstChild, childCanon, dstChildCanon, grandchildren.toList(), 0, childRel)
                )
            } else {
                // Berkas: penyalin tanpa-follow menolak symlink.
                if (!copyFile(child, dstChild)) return null
                copied.add(childRel)
            }
        }
        return copied
    }

    /** Path adalah induk (strict) dari salah satu root? Dipakai untuk listing
     *  browse-only di File Manager: folder di atas root (mis. /storage di atas
     *  /storage/emulated/0/Download) boleh dilihat isinya, tapi aksi tulis
     *  tetap hanya untuk path yang lolos [isPathAllowedFast]. Root sudah
     *  di-canonical lewat [canonicalRootPaths]; wrapper varian List<File>
     *  dihapus pada issue #1017 karena tak pernah dipanggil produksi. */
    fun isBrowseableAncestorFast(path: String, canonicalRoots: List<String>): Boolean {
        if (path.isBlank()) return false
        val target = runCatching { File(path).canonicalFile.absolutePath }.getOrNull()
            ?: return false
        return canonicalRoots.any { rp -> rp.startsWith(target + File.separator) }
    }

    /** Folder pilihan pengguna (ekstra/galeri/penyimpanan) hanya boleh
     *  menjadi root FS remote bila berada DI DALAM penyimpanan bersama
     *  dan DI BAWAH akar volume (issue #1655): path kanonik wajib
     *  `/storage/emulated/0/<nama>/...` atau
     *  `/storage/<volume>/<nama>/...` dengan `<nama>` satu segmen
     *  bukan `Android` (tak peka kapital, issue #2973:
     *  volume FAT/exFAT melipat kapital sehingga `android/`
     *  adalah subtree yang sama). Ditolak: `/`, `/data`, `/storage`,
     *  `/storage/emulated`, serta subtree `Android/` (data privat
     *  aplikasi lain). PENGECUALIAN (issue #1886, keputusan pemilik):
     *  akar volume utuh (`/storage/emulated/0` dan
     *  `/storage/<volume>`) BOLEH menjadi root bila [fullAccess]
     *  true — izin sistem full-access itulah gerbangnya; tanpa itu
     *  akar volume tetap ditolak (fail-closed). Dipanggil dari
     *  `normalizeFolderPaths` SEBELUM `mkdirs`, supaya salah ketik
     *  tak menciptakan direktori sembarang. Murni agar bisa
     *  di-unit-test. */
    fun isUserFolderPathAllowed(canonicalPath: String, fullAccess: Boolean = false): Boolean {
        val p = canonicalPath.trim()
        if (p.isEmpty()) return false
        // Akar volume utuh (issue #1886): hanya bila akses penuh.
        if (fullAccess) {
            if (p == "/storage/emulated/0") return true
            if (p.startsWith("/storage/")) {
                val parts = p.removePrefix("/storage/").split('/')
                if (parts.size == 1) {
                    val volume = parts[0]
                    return volume.isNotEmpty() && !volume.equals("emulated", ignoreCase = true)
                }
            }
        }
        // Akar volume primer: wajib satu segmen nama di bawahnya.
        val primary = "/storage/emulated/0/"
        if (p.startsWith(primary)) {
            val first = p.removePrefix(primary).substringBefore('/')
            return first.isNotEmpty() && !first.equals("Android", ignoreCase = true)
        }
        // Volume sekunder (/storage/<uuid>/...): uuid satu segmen,
        // lalu minimal satu segmen nama di bawahnya.
        if (!p.startsWith("/storage/")) return false
        val parts = p.removePrefix("/storage/").split('/')
        if (parts.size < 2) return false
        val volume = parts[0]
        if (volume.isEmpty() || volume.equals("emulated", ignoreCase = true)) return false
        val first = parts[1]
        return first.isNotEmpty() && !first.equals("Android", ignoreCase = true)
    }

    /** Alasan penolakan folder pilihan pengguna (issue #1971): satu
     *  string toast `storage_pick_subfolder` ("pilih subfolder") dipakai
     *  untuk SEMUA penolakan admission — termasuk subtree `Android/`
     *  dan path di luar `/storage` — sehingga pengguna menuruti saran
     *  (pilih subfolder di bawah `Android/`) dan tetap ditolak dengan
     *  pesan yang sama. Klasifikasi ini meniru cabang
     *  [isUserFolderPathAllowed] supaya pesan dan keputusan tak pernah
     *  berpisah: null berarti lolos, non-null berarti ditolak dengan
     *  sebab itu. Murni agar bisa di-unit-test. */
    enum class UserFolderRejection {
        /** Akar volume utuh tanpa akses penuh (`/storage/emulated/0`,
         *  `/storage/<uuid>`, `/storage`, `/storage/emulated`) —
         *  satu-satunya sebab yang memang dijawab "pilih subfolder". */
        VOLUME_ROOT,
        /** Subtree `Android/` — data privat aplikasi lain, ditolak
         *  apa pun izinnya. */
        ANDROID_FOLDER,
        /** Di luar penyimpanan bersama (`/`, `/data`, `/system`, ...). */
        OUTSIDE_STORAGE,
        /** Path kosong/tak terbaca (tree ID tak bisa diubah ke path). */
        UNREADABLE
    }

    fun userFolderRejectionReason(canonicalPath: String, fullAccess: Boolean = false): UserFolderRejection? {
        if (isUserFolderPathAllowed(canonicalPath, fullAccess)) return null
        val p = canonicalPath.trim()
        if (p.isEmpty()) return UserFolderRejection.UNREADABLE
        // Induk penyimpanan bersama — belum masuk volume mana pun.
        if (p == "/storage" || p == "/storage/emulated") return UserFolderRejection.VOLUME_ROOT
        // Akar primer: segmen pertama di bawahnya menentukan sebab.
        val primary = "/storage/emulated/0/"
        if (p.startsWith(primary)) {
            val first = p.removePrefix(primary).substringBefore('/')
            return if (first.equals("Android", ignoreCase = true)) UserFolderRejection.ANDROID_FOLDER
                else UserFolderRejection.VOLUME_ROOT
        }
        if (!p.startsWith("/storage/")) return UserFolderRejection.OUTSIDE_STORAGE
        val parts = p.removePrefix("/storage/").split('/')
        // Kurang dari dua segmen: akar volume sekunder utuh.
        if (parts.size < 2) return UserFolderRejection.VOLUME_ROOT
        val volume = parts[0]
        if (volume.isEmpty() || volume.equals("emulated", ignoreCase = true)) return UserFolderRejection.VOLUME_ROOT
        val first = parts[1]
        return if (first.equals("Android", ignoreCase = true)) UserFolderRejection.ANDROID_FOLDER
            else UserFolderRejection.VOLUME_ROOT
    }

    /** Validasi tujuan tulis dari remote: blank memakai default, `m:` hanya
     * relative path MediaStore, sedangkan path file harus di dalam root.
     * Varian List<File> ini MENDELEGASIKAN ke varian Fast (issue #793):
     * dulu kebijakan ditulis dua kali dengan mekanisme cek segmen berbeda
     * (split vs hasBadSegment) dan hanya varian Fast yang jalan di
     * produksi, jadi uji atas fungsi ini bisa hijau pada logika yang tak
     * pernah dipakai. Ekuivalensi kedua cek segmen dibuktikan menyeluruh
     * (port Python: 364 kasus string, 0 beda); pola delegasi yang sama
     * seperti wrapper isPathAllowed dulu (dihapus pada issue #1017). */
    fun isRemoteDestinationAllowed(path: String, roots: List<File>): Boolean =
        isRemoteDestinationAllowedFast(path, canonicalRootPaths(roots))

    /** true bila ada segmen kosong/./.. — validasi sekali jalan untuk
     *  varian fast (jalur request, tanpa alokasi daftar antara). */
    private fun hasBadSegment(s: String): Boolean {
        var i = 0
        val n = s.length
        while (i <= n) {
            var j = i
            while (j < n && s[j] != '/') j++
            val len = j - i
            if (len == 0 || (len == 1 && s[i] == '.') ||
                (len == 2 && s[i] == '.' && s[i + 1] == '.')
            ) return true
            i = j + 1
        }
        return false
    }

    /** Varian cepat isRemoteDestinationAllowed (root sudah di-canonical). */
    fun isRemoteDestinationAllowedFast(path: String, canonicalRoots: List<String>): Boolean {
        val clean = path.trim()
        if (clean.isEmpty()) return true
        if (clean.startsWith("m:")) {
            val relative = normalizeMediaRelativePath(clean.removePrefix("m:"))
            if (relative.isEmpty()) return true
            if (relative.contains('\\')) return false
            if (hasBadSegment(relative)) return false
            return true
        }
        val filePath = if (clean.startsWith("f:")) clean.removePrefix("f:").trim() else clean
        return isPathAllowedFast(filePath, canonicalRoots)
    }

    /** Path relatif MediaStore hanya boleh dipakai bila berada di bawah root
     *  file yang sama; mode akses penuh tetap memvalidasi bentuk path.
     *  Root diteruskan SUDAH di-canonical ([canonicalRootPaths]) agar
     *  pemanggil berulang tak membayar canonicalize per panggilan — varian
     *  List<File> yang mendelegasikan ke sini dihapus pada issue #1387
     *  (tak ada pemanggil produksi; polanya sama dengan #1017). */
    /** Normalisasi SATU-SATUNYA path relatif MediaStore (issue #2508):
     *  whitespace + slash di kedua tepi dibuang berurutan, spasi
     *  internal nama folder utuh. Semua penjaga (izin, penolakan akar
     *  ZIP) dan semua kreasi/pencarian (zipMedia, stamp, pra-cek
     *  ukuran, listing) wajib memakai hasil yang sama — dulu izin
     *  memangkas whitespace sedangkan penolakan akar/kreasi hanya
     *  memangkas slash, jadi `m:%20` lolos sebagai akar kosong yang
     *  diizinkan lalu tersaji ZIP kosong sukses, dan `m:Download%20`
     *  dinilai izin sebagai `Download` tetapi dicari kreasi sebagai
     *  folder ber-whitespace. Murni agar bisa diuji; nilai harapan
     *  dibuktikan port Python 1:1 (port2508.py).
     *  Idempoten (issue #2572): trim sekali tak cukup untuk ejaan
     *  whitespace/slash bergantian (`/ /Download` -> `/Download`
     *  -> `Download`), sehingga pemanggil yang menormalisasi dulu
     *  (fsZip) dan yang menilai mentah (fsList) memvonis ejaan yang
     *  sama berbeda; ulangi sampai stabil. */
    fun normalizeMediaRelativePath(relativePath: String): String {
        var clean = relativePath
        while (true) {
            val next = clean.trim().trim('/').trim()
            if (next == clean) return clean
            clean = next
        }
    }

    fun isMediaStorePathAllowedFast(
        relativePath: String,
        canonicalRoots: List<String>,
        fullAccess: Boolean,
        mediaRoot: String = "/storage/emulated/0"
    ): Boolean {
        val clean = normalizeMediaRelativePath(relativePath)
        if (clean.isEmpty()) return fullAccess
        if (clean.contains('\\') || hasBadSegment(clean)) {
            return false
        }
        if (fullAccess) return true
        val virtualPath = "$mediaRoot/$clean"
        return isPathAllowedFast(virtualPath, canonicalRoots)
    }

    /** Vonis baca/tulis satu URI MediaStore SADAR VOLUME (issue #2507):
     *  RELATIVE_PATH relatif terhadap volume ASAL berkas, jadi memetakannya
     *  selalu ke root primer ([isMediaStorePathAllowedFast]) meloloskan
     *  berkas SD/USB berfolder senama (mis. `Download/` di kartu) seolah
     *  berada di `/storage/emulated/0/Download` — token `u:` hanya Base64
     *  polos dan `fs_action` menerima URI arbitrer, jadi klien bersesi
     *  bisa menempa URI volume sekunder di luar root. Di sini volume
     *  menentukan akar virtualnya: primer (`external_primary`, alias lama
     *  `external`) ke [mediaRoot], volume lain yang bentuknya sah
     *  (satu segmen `[A-Za-z0-9._-]`, mis. UUID `1234-ABCD`) ke
     *  `[storageRoot]/<volume>` sehingga hanya lolos bila root terdaftar
     *  memang mencakup volume itu. Volume tak dikenal/kosong/berbentuk
     *  traversal gagal tertutup — termasuk saat akses penuh, karena
     *  bentuknya sendiri tak bisa dibuktikan. Akses penuh tetap
     *  meloloskan volume sah mana pun (izin semua berkas memang
     *  menjangkau SD/USB). Murni agar bisa diuji; nilai harapan
     *  dibuktikan port Python 1:1 (port2507.py). */
    fun isMediaStoreUriPathAllowedFast(
        relativePath: String,
        volumeName: String?,
        canonicalRoots: List<String>,
        fullAccess: Boolean,
        mediaRoot: String = "/storage/emulated/0",
        storageRoot: String = "/storage"
    ): Boolean {
        val clean = normalizeMediaRelativePath(relativePath)
        if (clean.isNotEmpty() && (clean.contains('\\') || hasBadSegment(clean))) {
            return false
        }
        val volume = volumeName?.trim()
        val volumeRoot = when {
            volume == "external_primary" || volume == "external" -> mediaRoot
            !volume.isNullOrEmpty() && volume != "." && volume != ".." &&
                volume.all {
                    it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' ||
                        it == '.' || it == '-' || it == '_'
                } -> "$storageRoot/$volume"
            else -> return false
        }
        if (clean.isEmpty()) return fullAccess
        if (fullAccess) return true
        return isPathAllowedFast("$volumeRoot/$clean", canonicalRoots)
    }

    /** ZIP folder MediaStore berrelatif kosong (akar volume, termasuk
     *  yang hanya whitespace/slash sesudah normalisasi #2508) wajib
     *  ditolak jujur (issue #2465): zipMedia membangun folder "/"
     *  sehingga seleksi RELATIVE_PATH LIKE '/%' tak pernah cocok dan
     *  ZIP kosong 22 byte tersaji sebagai sukses ter-cache. Akar juga
     *  bukan satu koleksi MediaStore, jadi isinya tak bisa dijanjikan
     *  utuh. Murni agar bisa diuji. */
    fun isMediaZipRootRejected(relativePath: String): Boolean =
        normalizeMediaRelativePath(relativePath).isEmpty()

    /** ZIP folder MediaStore tak didukung di bawah API 29
     *  (issue #2681): seleksi folder memakai RELATIVE_PATH yang
     *  baru ada di API 29, jadi zipMedia di API lama langsung
     *  mengembalikan nol entri dan arsip kosongnya tersaji
     *  sebagai unduhan sukses yang ikut ter-cache. Endpoint wajib
     *  menolak jujur sebelum cap/pra-cek/kreasi. Murni agar bisa
     *  diuji. */
    fun isMediaZipUnsupportedSdk(sdkInt: Int): Boolean = sdkInt < 29

    /** Token stream parsial berumur pendek (id.expiry.signature HMAC-SHA256).
     *  HMAC (bukan SHA-256 polos) agar tak rentan length-extension. */
    fun createPartialToken(itemId: String, expiresAt: Long, secret: String): String {
        val payload = "$itemId.$expiresAt"
        // Domain "partial:" memisahkan HMAC dari token verify-upload yang
        // berbagi secret + format kawat sama; tanpa ini token satu jalur
        // lolos validasi jalur lain bila ID tabrakan.
        return "$payload.${hmacSha256Hex(secret, "partial:$payload")}"
    }

    // Batas panjang token: HMAC dihitung setelah validasi bentuk agar
    // string raksasa tidak memaksa alokasi/split mahal (DoS murah via LAN).
    private const val MAX_TOKEN_LEN = 512

    fun isPartialTokenValid(token: String, itemId: String, now: Long, secret: String): Boolean {
        if (token.length > MAX_TOKEN_LEN || itemId.length > MAX_TOKEN_LEN) return false
        val parts = token.split('.')
        if (parts.size != 3 || parts[0] != itemId) return false
        val expiresAt = parts[1].toLongOrNull() ?: return false
        if (expiresAt < now) return false
        val expected = hmacSha256Hex(secret, "partial:${parts[0]}.${parts[1]}")
        return StoragePrefs.constantEquals(parts[2], expected)
    }

    /** true bila IP adalah loopback perangkat ini (issue #1586): token
     *  stream_part hanya pernah diterbitkan untuk pemutar di perangkat
     *  ini (URL 127.0.0.1), jadi request dari
     *  LAN bukan konsumen sah — tolak sebelum cek token supaya token
     *  bocor tak bisa dipakai dari perangkat lain. Terima seluruh
     *  127/8 + ::1 (dua ejaan host address Java). Bentuk mapped IPv4
     *  (issue #1797) dinilai sebagai IPv4-nya: tumpukan dual-stack
     *  bisa melaporkan peer yang sama sebagai ::ffff:127.0.0.1 atau
     *  ejaan penuh 0:0:0:0:0:ffff:127.x — tanpa normalisasi ini
     *  loopback sah tertolak hanya karena ejaannya. Murni. */
    fun isLoopbackAddress(ip: String): Boolean {
        val clean = ip.substringBefore('%').trim()
        val v4 = when {
            clean.startsWith("::ffff:", ignoreCase = true) ->
                clean.substring("::ffff:".length)
            clean.startsWith("0:0:0:0:0:ffff:", ignoreCase = true) ->
                clean.substring("0:0:0:0:0:ffff:".length)
            else -> clean
        }
        return v4.startsWith("127.") || clean == "::1" ||
            clean == "0:0:0:0:0:0:0:1"
    }

    /** Token status upload mencegah enumerasi ID oleh klien lain di LAN. */
    fun createUploadVerifyToken(uploadId: String, expiresAt: Long, secret: String): String {
        val payload = "$uploadId.$expiresAt"
        return "$payload.${hmacSha256Hex(secret, "upload:$payload")}"
    }

    fun isUploadVerifyTokenValid(
        token: String?,
        uploadId: String,
        now: Long,
        secret: String
    ): Boolean {
        val cleanToken = token?.trim().orEmpty()
        if (cleanToken.length > MAX_TOKEN_LEN || uploadId.length > MAX_TOKEN_LEN) return false
        val parts = cleanToken.split('.')
        if (parts.size != 3 || parts[0] != uploadId) return false
        val expiresAt = parts[1].toLongOrNull() ?: return false
        if (expiresAt < now) return false
        val expected = hmacSha256Hex(secret, "upload:${parts[0]}.${parts[1]}")
        return StoragePrefs.constantEquals(parts[2], expected)
    }

    /** Ikatan sesi satu upload chunk (issue #1575): identitas pengirim
     *  yang pertama menulis ID ini — IP remote + nama/storage/folder/
     *  jumlah chunk dari chunk pertamanya. Cookie `dm_pin` TIDAK bisa
     *  dipakai sebagai sidik sesi: nilainya adalah secret sesi bersama
     *  yang sama untuk semua klien yang login, jadi tak membedakan
     *  dua perangkat. IP membedakan perangkat di LAN (tiap perangkat
     *  punya IP sendiri); nama/folder/chunks mengunci tujuan finalisasi
     *  ke yang dideklarasikan pengirim pertama, bukan parameter chunk
     *  terakhir. Murni agar bisa diuji unit. */
    data class UploadSessionBinding(
        val remoteIp: String,
        val name: String,
        val storage: String,
        val folderPath: String,
        val chunks: Int
    )

    fun isUploadSessionMatch(
        bound: UploadSessionBinding,
        remoteIp: String,
        name: String,
        storage: String,
        folderPath: String,
        chunks: Int
    ): Boolean =
        bound.remoteIp == remoteIp && bound.name == name &&
            bound.storage == storage && bound.folderPath == folderPath &&
            bound.chunks == chunks

    /** Cabang cepat upload selesai/finalisasi boleh menjawab (issue
     *  #2464): hanya pengirim yang terikat sesi yang boleh menerima
     *  nama hasil + token verify. Ikatan tak dikenal (null) gagal
     *  tertutup — dulu cabang ini menjawab siapa pun yang tahu ID,
     *  melewati ikatan sesi #1575 sepenuhnya. Murni agar bisa diuji. */
    fun isUploadFastPathAllowed(
        bound: UploadSessionBinding?,
        remoteIp: String,
        name: String,
        storage: String,
        folderPath: String,
        chunks: Int
    ): Boolean =
        bound != null && isUploadSessionMatch(bound, remoteIp, name, storage, folderPath, chunks)

    /** Ikatan sesi upload kedaluwarsa dari AKTIVITAS TERAKHIR pengirim
     *  sah, bukan waktu pembuatan (issue #2510): stempel disegarkan
     *  tiap chunk yang lolos cocok sesi, retry cabang cepat yang lolos
     *  gerbang, dan saat finalisasi selesai — upload >1 jam di LAN
     *  lambat tak lagi kehilangan ikatannya di tengah jalan lalu
     *  retry sahnya ditolak "session mismatch". Batas tegas `>`:
     *  tepat di TTL belum kedaluwarsa. Chunk yang SEDANG ditulis
     *  tak pernah kedaluwarsa (issue #2810): stempel hanya
     *  disegarkan di awal chunk, jadi satu chunk terakhir yang
     *  ditulis lebih dari TTL kehilangan ikatannya di tengah
     *  penulisan dan retry sah sesudah finalisasi ditolak.
     *  Murni agar bisa diuji; nilai harapan dibuktikan port
     *  Python 1:1 (port2510.py + port-maraton6-remote.py). */
    fun isUploadSessionBindingExpired(
        lastActivityMs: Long,
        nowMs: Long,
        ttlMs: Long,
        activeChunks: Int = 0
    ): Boolean =
        activeChunks == 0 && nowMs - lastActivityMs > ttlMs

    /** Lock upload boleh dibuang cleanup (issue #2744): hanya bila
     *  diam melewati retensi DAN tak ada chunk yang sedang
     *  ditulis/ditunggu di lock itu. lastUse hanya disentuh saat
     *  lock diambil, jadi chunk yang ditulis lebih lama dari
     *  retensi tampak idle; membuang entrinya membuat chunk
     *  berikutnya lahir dengan lock + ikatan sesi baru dan menulis
     *  tmp yang sama paralel. Murni agar bisa diuji. */
    fun isUploadLockPrunable(
        lastUseMs: Long,
        activeChunks: Int,
        nowMs: Long,
        retentionMs: Long
    ): Boolean =
        activeChunks == 0 && nowMs - lastUseMs > retentionMs

    /** Tmp upload yatim boleh disapu cleanup berkala (issue
     *  #3058): lock tak ada/sudah boleh dibuang, tak sedang
     *  difinalisasi, dan mtime diam melewati retensi. Vonis ini
     *  wajib dinilai + dieksekusi di dalam gerbang pembuatan
     *  lock upload yang sama, dengan umur mtime dinilai ulang
     *  di dalam gerbang — cek-lalu-hapus tanpa gerbang bisa
     *  menghapus tmp yang baru saja mulai ditulis ulang chunk 0
     *  ID yang dipakai ulang. Murni agar bisa diuji. */
    fun isOrphanUploadTmpDeletable(
        lockAbsentOrPrunable: Boolean,
        finalizing: Boolean,
        mtimeAgeMs: Long,
        retentionMs: Long
    ): Boolean =
        lockAbsentOrPrunable && !finalizing && mtimeAgeMs > retentionMs

    /** Nonce CSRF halaman login (issue #1219): token HMAC tanpa state
     *  berbentuk "expiry.signature" dengan domain "login:". Form HTML
     *  polos tak bisa memasang header X-Requested-With, jadi /api/login
     *  dikecualikan dari syarat header itu — sebagai gantinya form
     *  membawa nonce ini. Halaman jahat tak bisa MEMBACA halaman login
     *  lintas-origin (SOP), jadi tak bisa memperoleh nonce; auto-submit
     *  tebakannya tertolak sebelum menyentuh verifikasi PIN. HMAC
     *  mengikat IP penerbit + expiry, jadi nonce curian dari klien lain
     *  atau yang kedaluwarsa tak berlaku. */
    fun createLoginNonce(ip: String, expiresAt: Long, secret: String): String =
        "$expiresAt.${hmacSha256Hex(secret, "login:$ip.$expiresAt")}"

    fun isLoginNonceValid(nonce: String?, ip: String, now: Long, secret: String): Boolean {
        val clean = nonce?.trim().orEmpty()
        if (clean.length > MAX_TOKEN_LEN) return false
        val parts = clean.split('.')
        if (parts.size != 2) return false
        val expiresAt = parts[0].toLongOrNull() ?: return false
        if (expiresAt < now) return false
        val expected = hmacSha256Hex(secret, "login:$ip.${parts[0]}")
        return StoragePrefs.constantEquals(parts[1], expected)
    }

    /** Mac HMAC per-thread (issue #1456): Mac.getInstance membayar
     *  pencarian provider pada SETIAP validasi token, padahal Mac
     *  tidak thread-safe untuk dipakai bersama. ThreadLocal memberi
     *  satu instance per thread tanpa kunci; init() di tiap panggilan
     *  mereset state + memasang kunci, dan doFinal() mereset sesudah
     *  selesai — hasil byte-per-byte identik dengan instance baru. */
    private val hmacMac = ThreadLocal<Mac>()

    /** HMAC-SHA256 hex murni JVM (tanpa Android) supaya bisa diuji unit. */
    internal fun hmacSha256Hex(secret: String, data: String): String {
        val mac = hmacMac.get() ?: Mac.getInstance("HmacSHA256").also { hmacMac.set(it) }
        mac.init(SecretKeySpec(secret.toByteArray(Charsets.UTF_8), "HmacSHA256"))
        return Hex.encode(mac.doFinal(data.toByteArray(Charsets.UTF_8)))
    }

    /** Segel token media byte-level (#1645), murni JVM: AES-256-GCM atas
     *  kunci SHA-256(secret sesi). Kunci diturunkan dari secret acak
     *  32 byte (bukan PIN) — ganti PIN/logout me-rotate secret sehingga
     *  token lama tak lagi terbuka. Hasil = IV 12 byte acak ||
     *  ciphertext || tag 16 byte; IV acak membuat tiap segel berbeda
     *  walau plaintext sama. Dipakai MediaLibrary (bungkus "v1." +
     *  Base64 URL-safe di sana, karena android.util.Base64 adalah stub
     *  di unit test JVM — inti byte di sini tetap teruji penuh). */
    private const val GCM_IV_BYTES = 12
    private const val GCM_TAG_BITS = 128
    private const val GCM_TAG_BYTES = 16

    private fun mediaTokenKey(secret: String): SecretKeySpec {
        val digest = MessageDigest.getInstance("SHA-256")
        return SecretKeySpec(digest.digest(secret.toByteArray(Charsets.UTF_8)), "AES")
    }

    internal fun aesGcmSeal(secret: String, plaintext: String): ByteArray {
        val iv = ByteArray(GCM_IV_BYTES).also { SecureRandom().nextBytes(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, mediaTokenKey(secret), GCMParameterSpec(GCM_TAG_BITS, iv))
        return iv + cipher.doFinal(plaintext.toByteArray(Charsets.UTF_8))
    }

    /** Buka segel; null bila blob terlalu pendek, kunci salah (tag GCM
     *  gagal), atau plaintext bukan UTF-8 valid — semua fail-closed. */
    internal fun aesGcmUnseal(secret: String, blob: ByteArray): String? {
        if (blob.size < GCM_IV_BYTES + GCM_TAG_BYTES + 1) return null
        return runCatching {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(
                Cipher.DECRYPT_MODE, mediaTokenKey(secret),
                GCMParameterSpec(GCM_TAG_BITS, blob, 0, GCM_IV_BYTES)
            )
            String(
                cipher.doFinal(blob, GCM_IV_BYTES, blob.size - GCM_IV_BYTES),
                Charsets.UTF_8
            )
        }.getOrNull()
    }

    /** Paginasi galeri murni: clamp mentah ke >=0 agar endpoint tak duplikasi logika. */
    fun clampGalleryPage(raw: String?): Int =
        (raw?.trim()?.toIntOrNull() ?: 0).coerceAtLeast(0)

    /** Batas scan galeri: query nama pakai penuh, selain itu cukup 2 halaman ke depan. */
    fun galleryScanLimit(page: Int, pageSize: Int, maxEntries: Int, hasQuery: Boolean): Int {
        if (hasQuery) return maxEntries
        val safePage = page.coerceAtLeast(0).coerceAtMost(maxEntries)
        val safeSize = pageSize.coerceIn(1, maxEntries)
        return ((safePage * safeSize) + (safeSize * 2)).coerceAtMost(maxEntries)
    }

    /** Lock PIN masih aktif: percobaan login ditolak. */
    fun isPinLocked(now: Long, lockUntil: Long): Boolean = now < lockUntil

    /** Slot verifikasi PIN boleh direservasi (issue #2677): tidak
     *  sedang terkunci DAN kegagalan tercatat + verifikasi yang
     *  sedang berjalan belum mencapai ambang. Tanpa hitungan
     *  berjalan, batch paralel dari satu IP semuanya melewati cek
     *  kunci awal sebelum kegagalan kelima tercatat sehingga satu
     *  siklus memberi tebakan sebanyak jumlah worker, bukan
     *  [maxAttempts]. Murni agar bisa diuji; reservasi + pencatatan
     *  hasil wajib di bawah lock attempt yang sama. */
    fun canReserveLoginAttempt(
        now: Long,
        lockedUntil: Long,
        failures: Int,
        inFlight: Int,
        maxAttempts: Int
    ): Boolean =
        !isPinLocked(now, lockedUntil) && failures + inFlight < maxAttempts

    /** Throttle probe /api/social_options (issue #1578): true bila probe
     *  terakhir dari IP ini masih di dalam jendela [rateMs] — request
     *  itu ditolak instan tanpa menyentuh probe. Murni agar bisa diuji. */
    fun isSocialProbeThrottled(lastHitMs: Long, now: Long, rateMs: Long): Boolean =
        lastHitMs > 0L && now - lastHitMs < rateMs

    /** Vonis pra-cek ukuran sumber ZIP (issue #1579): tolak bila ukuran
     *  tak pasti (terpotong plafon — undercount senyap meloloskan folder
     *  raksasa, #415) atau total sumber melewati ambang. Murni agar
     *  bisa diuji; ambangnya cerminan penjaga klien (200 MB). */
    fun isZipSourceTooLarge(totalSize: Long, truncated: Boolean, maxBytes: Long): Boolean =
        truncated || totalSize > maxBytes

    /** Jendela berkas halaman media (issue #1581): dari (offset, limit)
     *  halaman atas daftar [dirCount] direktori + [fileCount] berkas,
     *  kembalikan (awalBerkas, jumlahBerkas) yang harus diambil provider
     *  — (…, 0) bila halaman tak memuat berkas. Murni agar bisa diuji. */
    fun mediaFileWindow(offset: Int, limit: Int, dirCount: Int, fileCount: Int): Pair<Int, Int> {
        val pageStart = offset.coerceAtLeast(0)
        val pageEnd = (offset + limit).coerceAtMost(dirCount + fileCount)
        val fileStart = (pageStart - dirCount).coerceAtLeast(0)
        val fileEnd = (pageEnd - dirCount).coerceAtMost(fileCount).coerceAtLeast(0)
        val count = (fileEnd - fileStart).coerceAtLeast(0)
        return if (count == 0) 0 to 0 else fileStart to count
    }

    /** Waktu lock baru bila percobaan gagal mencapai ambang; 0 = belum lock.
     *  Backoff progresif (issue #1577): kunci datar 30 detik memberi
     *  5 tebakan per 30 detik selamanya (PIN 4 digit habis ±17 jam).
     *  Tiap penguncian beruntun menggandakan masa kunci (30 dtk, 1 mnt,
     *  2 mnt, 4 mnt, 8 mnt) sampai plafon 16 menit (32x); [lockCount]
     *  adalah jumlah penguncian beruntun sebelumnya (direset saat login
     *  berhasil). Default 0 mempertahankan perilaku kunci pertama. */
    fun pinLockUntilAfter(failures: Int, maxAttempts: Int, lockMs: Long, now: Long, lockCount: Int = 0): Long {
        if (failures < maxAttempts) return 0L
        val shift = lockCount.coerceIn(0, 5)
        return now + lockMs * (1L shl shift)
    }

    /** Entri throttle login boleh dibuang (issue #2460): hanya bila
     *  tidak sedang terkunci DAN sudah diam melewati masa decay.
     *  updatedAt == 0 berarti entri baru lahir dan verifikasi PIN-nya
     *  belum selesai tercatat — membuangnya menyebar kegagalan ke
     *  objek yatim sehingga ambang kunci tak tercapai. Predikat yang
     *  sama dipakai pruneLoginAttempts dan periodicCleanup agar
     *  cleanup berkala tak mengangkat kunci progresif (kunci terpanjang
     *  16 menit > decay 15 menit) lebih awal. Murni agar bisa diuji. */
    fun isLoginAttemptPrunable(lockedUntil: Long, updatedAt: Long, now: Long, decayMs: Long): Boolean =
        lockedUntil < now && updatedAt > 0 && now - updatedAt > decayMs

    /** Entri throttle login boleh dieviksi plafon jumlah entri
     *  (issue #2741): hanya entri polos — tidak terkunci, tanpa
     *  kegagalan tercatat, tanpa reservasi verifikasi berjalan,
     *  dan tanpa riwayat penguncian (backoff progresif). Membuang
     *  entri ber-gagal/ber-reservasi me-reset throttle-nya, jadi
     *  banjir entri dari alamat lain bisa mengencerkan kunci;
     *  entri terlindung tetap gugur lewat decay
     *  [isLoginAttemptPrunable]. Murni agar bisa diuji. */
    fun isLoginAttemptEvictable(
        lockedUntil: Long,
        failures: Int,
        inFlight: Int,
        lockCount: Int,
        now: Long
    ): Boolean =
        lockedUntil < now && failures == 0 && inFlight == 0 && lockCount == 0

    /** Entri throttle login BARU boleh dibuat (issue #2804):
     *  entri terlindung dari eviksi plafon lunak hanya gugur lewat
     *  decay, jadi tanpa plafon keras peta tumbuh tanpa batas
     *  selama jendela decay oleh banjir alamat sumber yang masing-
     *  masing mencatat satu kegagalan. Di plafon keras, alamat
     *  yang belum tercatat ditolak (fail-closed) sampai decay
     *  membebaskan ruang; alamat yang sudah tercatat tak pernah
     *  ditolak predikat ini. Murni agar bisa diuji. */
    fun canCreateLoginAttempt(existing: Boolean, size: Int, hardCap: Int): Boolean =
        existing || size < hardCap

    /** Escape argumen LIKE SQLite (`\`, `%`, `_`): path dari request
     *  tidak boleh menjadi wildcard yang menjaring folder lain. Dipakai
     *  bersama klausa `ESCAPE '\\'`. */
    fun escapeLike(s: String): String {
        val sb = StringBuilder(s.length)
        for (c in s) {
            if (c == '\\' || c == '%' || c == '_') sb.append('\\')
            sb.append(c)
        }
        return sb.toString()
    }

    /** Offset chunk upload valid: non-negatif dan tidak melebihi batas file. */
    fun isChunkOffsetAllowed(offset: Long, maxFileBytes: Long): Boolean = offset in 0..maxFileBytes

    /** Chunk pertama wajib ber-offset 0 (issue #1741, diperluas #1888):
     *  penjaga #1741 hanya hidup di cabang tmp sudah ada, sehingga chunk 0
     *  ber-offset bukan 0 lolos bila tmp belum ada dan mendarat di byte 0. */
    fun isFirstChunkOffsetValid(chunkIdx: Int, offset: Long): Boolean = chunkIdx != 0 || offset == 0L

    /** URI dokumen hanya sah bila masih berada di tree berizin yang dipersistenkan.
     *  Tanpa ini, authority SAF tidak boleh dipakai sebagai izin otomatis. */
    fun isSafUriAllowed(
        authority: String?,
        uriPath: String?,
        permittedRoots: List<Pair<String, String>>
    ): Boolean {
        val cleanAuthority = authority?.takeIf { it.isNotEmpty() } ?: return false
        val cleanPath = uriPath?.takeIf { it.isNotEmpty() } ?: return false
        // Tolak segmen ".." dalam bentuk apa pun (issue #1595): path
        // mentah, %2E%2E, atau %2F yang menyelundupkan pemisah. Cek
        // prefix di bawah tak bisa melihatnya: "/tree/...%3ADownload/
        // %2E%2E/..." tetap berawalan root yang sah. Apakah
        // DocumentsProvider menormalkan ".." atau mengikutinya belum
        // terbukti — validator menutupnya di sini (fail-closed).
        if (hasDotDotSegment(cleanPath)) return false
        return permittedRoots.any { (rootAuthority, rootPath) ->
            val cleanRoot = rootPath.trimEnd('/')
            cleanAuthority == rootAuthority && cleanRoot.isNotEmpty() && (
                cleanPath == cleanRoot || cleanPath.startsWith("$cleanRoot/")
            )
        }
    }

    /** True bila ID dokumen SAF berada di bawah pohon yang dihibahkan
     *  (issue #1867): dokumen itu sendiri atau anaknya (batas segmen
     *  wajib — "primary:Download2" bukan anak "primary:Download").
     *  Segmen ".." ditolak fail-closed (issue #2751):
     *  "primary:Download/../DCIM/korban.jpg" berawalan pohon secara
     *  string tetapi menunjuk keluar pohon, dan jalur ESP di
     *  sebelahnya sudah menolaknya -- cabang hibah tak boleh
     *  membatalkan penolakan itu. Murni, bisa diuji. */
    fun isDocumentIdUnderTree(documentId: String, treeDocumentId: String): Boolean {
        if (documentId.split('/').any { it == ".." } ||
            treeDocumentId.split('/').any { it == ".." }
        ) {
            return false
        }
        // Volume FAT/exFAT tak peka kapital (issue #2816): docId
        // "6EC3-C749:download/film.mp4" di bawah hibah
        // "6EC3-C749:Download" adalah dokumen sah yang sama;
        // pencocokan persis dulu menolak hapus/rename-nya.
        // Primer "primary:" tetap peka kapital.
        val volume = documentId.substringBefore(':', "")
        val fold = volume.matches(Regex("^[0-9A-Fa-f]{4}-[0-9A-Fa-f]{4}$"))
        val doc = if (fold) documentId.lowercase() else documentId
        val tree = if (fold) treeDocumentId.lowercase() else treeDocumentId
        return doc == tree || doc.startsWith("$tree/")
    }

    /** Vonis murni gerbang hapus filePath (issue #1912): inti
     *  `FileSaver.isPublishedFileAllowed` yang bisa diuji JVM.
     *  Path kanonik + induk kanonik diselesaikan pemanggil (I/O);
     *  di sini hanya vonisnya: di bawah root tulis saat ini, ATAU
     *  induk di penyimpanan eksternal bersama DAN direktori terbit
     *  yang dikenal. Fail-closed: kanonik tak terbaca (null) =
     *  tidak diizinkan. Murni, bisa diuji. */
    fun isPublishedFileAllowedPure(
        canonicalPath: String?,
        parentCanonicalPath: String?,
        canonicalWriteRoots: List<String>,
        knownDirs: Collection<String>
    ): Boolean {
        val canon = canonicalPath ?: return false
        return isCanonicalAllowed(canon, canonicalWriteRoots) ||
            (parentCanonicalPath != null && isOnExternalStorage(parentCanonicalPath) &&
                isKnownPublishDir(parentCanonicalPath, knownDirs))
    }

    /** Otoritas URI yang dikenal gerbang hapus contentUri (issue
     *  #1912): hanya MediaStore dan kedua DocumentsProvider SAF yang
     *  punya cabang bukti kepemilikan; otoritas lain (termasuk null)
     *  ditolak fail-closed oleh `isOwnedContentUri`. Diuji sebagai
     *  partisi: tiap otoritas dikenal tepat satu predikat yang true.
     *  Murni, bisa diuji. */
    fun isMediaStoreDeleteAuthority(authority: String?): Boolean =
        authority == "media" // MediaStore.AUTHORITY

    fun isSafDocumentsDeleteAuthority(authority: String?): Boolean =
        authority == "com.android.externalstorage.documents" ||
            authority == "com.android.providers.downloads.documents"

    /** Bentuk URI satu item (issue #2811, murni): gerbang kepemilikan
     *  dulu hanya menilai otoritas + pemilik baris pertama, sehingga
     *  URI KOLEKSI MediaStore (tanpa id) lolos ke delete/update
     *  ber-seleksi-null atas seluruh koleksi, dan URI POHON SAF lolos
     *  ke hapus rekursif folder. MediaStore wajib ber-id numerik
     *  positif di segmen terakhir; SAF wajib bentuk dokumen
     *  (document/<id> atau tree/<id>/document/<id>), bukan pohon
     *  polos. Dokumen yang ternyata folder ditolak pemanggil lewat
     *  mime/akar pohon. */
    fun isSingleItemContentUriShape(
        authority: String?,
        pathSegments: List<String>
    ): Boolean {
        if (pathSegments.isEmpty()) return false
        return when {
            isMediaStoreDeleteAuthority(authority) ->
                pathSegments.size >= 2 &&
                    (pathSegments.last().toLongOrNull() ?: 0L) > 0L
            isSafDocumentsDeleteAuthority(authority) -> when {
                pathSegments[0] == "document" ->
                    pathSegments.size == 2 && pathSegments[1].isNotEmpty()
                pathSegments[0] == "tree" ->
                    pathSegments.size == 4 &&
                        pathSegments[2] == "document" &&
                        pathSegments[3].isNotEmpty()
                else -> false
            }
            else -> false
        }
    }

    /** Bukti kepemilikan baris MediaStore (issue #1912): inti
     *  `FileSaver.isOwnedMediaStoreUri` di API 29+ — baris hanya
     *  milik aplikasi bila kolom OWNER_PACKAGE_NAME-nya sama dengan
     *  paket aplikasi; tanpa pemilik yang terbaca (null) pemanggil
     *  jatuh ke penjaga jalur DATA, bukan ke vonis ini. Murni,
     *  bisa diuji. */
    fun isMediaStoreOwnerMatch(ownerPackage: String?, packageName: String): Boolean =
        ownerPackage != null && ownerPackage == packageName

    /** Vonis murni hibah SAF persisten (issue #1912): inti
     *  `FileSaver.isUnderPersistedTree` yang bisa diuji JVM.
     *  URI persis yang dihibahkan ATAU dokumen di bawah salah satu
     *  pohon yang dihibahkan (batas segmen lewat
     *  [isDocumentIdUnderTree]); hibah baca saja sudah disaring
     *  pemanggil. Hibah terikat OTORITASNYA (issue #2751): tiap
     *  hibah dibawa sebagai pasangan (nilai, otoritas), dan hibah
     *  provider lain yang docId-nya kebetulan berbentuk sama
     *  ("primary:Download") tak membuktikan kepemilikan dokumen
     *  provider ini. Murni, bisa diuji. */
    fun isUriUnderPersistedGrant(
        targetUri: String,
        targetAuthority: String?,
        grantedUris: Collection<Pair<String, String?>>,
        documentId: String,
        grantedTrees: Collection<Pair<String, String?>>,
        grantedDocumentIds: Collection<Pair<String, String?>> = emptyList()
    ): Boolean =
        grantedUris.any { (uri, authority) ->
            uri == targetUri && authority == targetAuthority
        } || grantedDocumentIds.any { (grantedId, authority) ->
            // Hibah dokumen tunggal (issue #2816): bentuk
            // pengkodean URI lain dari dokumen yang sama
            // (tree/.../document/... vs document/..., %3A vs :)
            // cocok lewat docId-nya, bukan string URI persis.
            authority == targetAuthority &&
                isDocumentIdUnderTree(documentId, grantedId) &&
                isDocumentIdUnderTree(grantedId, documentId)
        } || grantedTrees.any { (treeId, authority) ->
            authority == targetAuthority &&
                isDocumentIdUnderTree(documentId, treeId)
        }

    /** true bila path (terenkode) memuat segmen ".." sesudah %XX
     *  di-decode — termasuk ".." mentah, "%2E%2E" (huruf besar/kecil),
     *  dan "%2F" yang menyelundupkan pemisah. Hanya untuk uji ini;
     *  pencocokan prefix tetap memakai bentuk terenkode supaya nama
     *  multibyte tak rusak decode per-byte. Murni. */
    internal fun hasDotDotSegment(encodedPath: String): Boolean =
        decodeUriPathPercent(encodedPath).split('/').any { it == ".." }

    /** Dekode %XX di path URI tanpa mengubah '+' (issue #1595):
     *  URLDecoder mengubah '+' jadi spasi — benar untuk query, salah
     *  untuk path. Escape tak valid (%2, %ZZ) dibiarkan apa adanya. */
    private fun decodeUriPathPercent(encoded: String): String {
        if ('%' !in encoded) return encoded
        val sb = StringBuilder(encoded.length)
        var i = 0
        while (i < encoded.length) {
            val c = encoded[i]
            if (c == '%' && i + 2 < encoded.length) {
                val v = encoded.substring(i + 1, i + 3).toIntOrNull(16)
                if (v != null) {
                    sb.append(v.toChar())
                    i += 3
                    continue
                }
            }
            sb.append(c)
            i++
        }
        return sb.toString()
    }

    /** Token share kedaluwarsa (expiresAt == now masih dianggap valid). */
    fun isShareExpired(expiresAt: Long, now: Long): Boolean = expiresAt < now

    /** Cap isi untuk tautan share (issue #1588, diperkuat #2870):
     *  "inode:ukuran:mtime:ctime" — inode berubah saat ganti via
     *  rename, mtime saat timpa di tempat, ukuran saat isi berubah
     *  panjang, dan ctime pada SETIAP penimpaan/metadata berubah.
     *  ctime adalah penutup celah pemulihan mtime: penimpaan
     *  in-place berukuran sama dengan mtime di-touch kembali ke
     *  nilai semula mempertahankan tiga komponen pertama, tetapi
     *  ctime tak bisa diatur dari userspace — usaha memulihkan
     *  mtime itu sendiri menggeser ctime ke saat itu. Murni; stat
     *  berkas dilakukan pemanggil. */
    fun shareContentStamp(inode: Long?, size: Long, mtime: Long, ctime: Long?): String =
        "${inode ?: -1}:$size:$mtime:${ctime ?: -1}"

    /** Cap isi item contentUri (issue #2352): ukuran + mtime + URI +
     *  nama tampil. Tanpa ini tautan share item MediaStore/SAF tak
     *  terikat isi — isi di balik URI yang berganti selama TTL ikut
     *  tersaji lewat tautan lama. Ukuran/mtime ditaruh di depan
     *  (issue #3052) agar vonis sentinel di [isShareStampMatch]
     *  membaca posisinya persis: URI dan nama tampil sama-sama
     *  bisa memuat titik dua sehingga format lama (URI di depan)
     *  tak bisa diurai balik dengan pasti. Cap format lama yang
     *  masih hidup di memori gagal-tertutup di vonis yang sama.
     *  Murni. */
    fun shareUriStamp(uri: String, size: Long, mtime: Long, name: String): String =
        "uri:$size:$mtime:$uri:$name"

    /** Ukuran satu jendela sampel isi cap share API <27. */
    private const val SHARE_SAMPLE_BYTES = 64L * 1024

    /** Rentang (offset, panjang) sampel isi untuk cap share di
     *  API <27 (issue #2991): mtime/ctime stat di sana hanya
     *  beresolusi detik, jadi berkas yang ditimpa di tempat
     *  (inode+ukuran sama) dalam detik yang sama sesudah tautan
     *  dibuat menghasilkan cap stat identik dan tautan 24 jam
     *  menyajikan isi baru. Hash sampel kepala/tengah/ekor
     *  menutup jendela itu tanpa meng-hash berkas utuh pada
     *  tiap request Range; berkas kecil disampel utuh. Residu
     *  yang diterima: perubahan hanya di luar tiga jendela pada
     *  berkas besar dalam detik yang sama tak tertangkap.
     *  Murni; nilai harapan dibuktikan port Python 1:1. */
    fun shareSampleRanges(size: Long): List<Pair<Long, Long>> {
        if (size <= 0L) return emptyList()
        if (size <= 4 * SHARE_SAMPLE_BYTES) return listOf(0L to size)
        return listOf(
            0L to SHARE_SAMPLE_BYTES,
            (size / 2 - SHARE_SAMPLE_BYTES / 2) to SHARE_SAMPLE_BYTES,
            (size - SHARE_SAMPLE_BYTES) to SHARE_SAMPLE_BYTES
        )
    }

    /** Tempelkan hash sampel isi sebagai komponen kelima cap
     *  berkas (issue #2991). Hash gagal dihitung (null) menjadi
     *  sentinel `h-` yang tak pernah cocok di [isShareStampMatch]
     *  -- gagal-tertutup seperti cap stat gagal #2870. Murni. */
    fun shareStampWithSampleHash(stamp: String, sampleHash: String?): String =
        stamp + ":h" + (sampleHash ?: "-")

    /** true bila [stamp] cap berkas ber-hash sampel (issue
     *  #2991), jadi penyajian wajib menghitung hash yang sama
     *  dari FD yang dibuka sebelum membandingkan. Cap `uri:`
     *  dan cap lama 4 komponen bukan. Murni. */
    fun shareStampHasSampleHash(stamp: String): Boolean {
        if (stamp.startsWith("uri:")) return false
        val parts = stamp.split(':')
        return parts.size == 5 && parts[4].startsWith("h")
    }

    /** true bila cap isi saat ini masih sama dengan cap saat token dibuat
     *  (issue #1588). Cap kosong tak pernah cocok (issue #2991):
     *  cap kosong hanya lahir bila item selesai tak punya
     *  filePath maupun contentUri saat tautan dibuat, dan
     *  menerimanya berarti item yang kemudian memperoleh path
     *  tersaji tanpa ikatan isi sama sekali -- pembuatan tautan
     *  ber-cap kosong kini ditolak di createShare dan entri lama
     *  ber-cap kosong gagal-tertutup di sini. Cap berkas hasil
     *  stat gagal (inode/ctime -1) dan cap ber-hash sampel gagal
     *  (`h-`, issue #2991) juga tak pernah cocok bahkan dengan
     *  dirinya sendiri (issue #2870): tanpa identitas stat/hash,
     *  cap melemah jadi ukuran+mtime yang bisa dipertahankan
     *  penimpa in-place, jadi gagal-tertutup — pemilik membuat
     *  tautan baru saat stat kembali sehat. Cap URI hasil query
     *  gagal (ukuran/mtime sentinel -1, issue #3052) gagal-
     *  tertutup dengan cara yang sama: provider tanpa kolom
     *  DATE_MODIFIED memberi mtime -1 sehingga ikatan tinggal
     *  ukuran+nama dan timpa seukuran tak terdeteksi. Murni;
     *  nilai harapan dibuktikan port Python 1:1. */
    fun isShareStampMatch(stored: String, current: String): Boolean {
        if (stored.isEmpty() || current.isEmpty()) return false
        if (stored != current) return false
        if (stored.startsWith("uri:")) {
            val parts = stored.split(':', limit = 4)
            if (parts.size < 4) return false
            val size = parts[1].toLongOrNull() ?: return false
            val mtime = parts[2].toLongOrNull() ?: return false
            return size >= 0 && mtime >= 0
        }
        val parts = stored.split(':')
        if (parts.size == 4 || parts.size == 5) {
            if (parts[0] == "-1" || parts[3] == "-1") return false
            if (parts.size == 5 && parts[4] == "h-") return false
        }
        return true
    }

    /** ID pendek publik untuk satu token share (issue #259): 12 hex
     *  pertama SHA-256(token). Token adalah rahasia pembawa — daftar
     *  share di UI hanya membawa id turunan ini, dan pencabutan per id
     *  mencari token yang hash-nya cocok. 48 bit cukup unik untuk
     *  maksimal 256 token aktif. */
    fun shareShortId(token: String): String = sha256Hex(token).take(12)

    /** Ambil nilai cookie persis per nama dari header Cookie. Pencarian
     *  substring mentah (indexOf) bisa cocok di dalam nama/nilai cookie lain
     *  (mis. "adm_pin=" mengandung "dm_pin=") sehingga auth gagal atau salah;
     *  parse per segmen yang dipisah ';' agar hanya nama yang pas yang dipakai. */
    fun sessionCookieValue(header: String?, name: String): String? {
        if (header.isNullOrBlank() || name.isBlank()) return null
        val prefix = "${name.trim()}="
        // Loop tanpa split() — hindari alokasi list per request HTTP.
        var start = 0
        while (start <= header.length) {
            val semi = header.indexOf(';', start)
            val end = if (semi >= 0) semi else header.length
            if (end > start) {
                val seg = header.substring(start, end).trim()
                if (seg.startsWith(prefix)) {
                    return seg.substring(prefix.length).trim().takeIf { it.isNotEmpty() }
                }
            }
            if (semi < 0) break
            start = semi + 1
        }
        return null
    }

    /** Validasi nama file dari remote/native: tidak kosong, tanpa separator
     *  path, bukan traversal (".." / "../" / "..\\"), dan tanpa titik/spasi
     *  di akhir (filesystem FAT/SD memangkasnya sehingga "a. " bertabrakan
     *  dengan "a" dan menimpa file lain). Juga tanpa karakter kontrol dan
     *  pemformat arah Unicode (U+200E/F, U+202A-202E, U+2066-2069): tak
     *  terlihat tetapi bisa membalik tampilan nama dan menyamarkan
     *  ekstensi — jalur upload sudah membuangnya, validator bersama ini
     *  kini menolaknya untuk rename/mkdir juga (issue #1139). Satu
     *  definisi di sini agar endpoint tidak memakai aturan inline yang
     *  berbeda-beda. */
    /** Batas panjang nama berkas (issue #1593): komponen nama di
     *  filesystem dibatasi 255 byte (NAME_MAX ext4/f2fs). Diukur dalam
     *  byte UTF-8, bukan karakter — 200 char CJK = 600 byte (lihat
     *  FileNames.safe yang memangkas ke 240 byte). */
    private const val MAX_FILE_NAME_BYTES = 255

    fun isFileNameValid(name: String): Boolean =
        name.toByteArray(Charsets.UTF_8).size <= MAX_FILE_NAME_BYTES &&
        name.isNotBlank() && '/' !in name && '\\' !in name &&
        name != "." && name != ".." && !name.startsWith("../") && !name.startsWith("..\\") &&
        !name.endsWith(" ") && !name.endsWith(".") &&
        name.none { c ->
            c.isISOControl() || c in '\u200E'..'\u200F' || c in '\u202A'..'\u202E' ||
                c == '\u061C' || c in '\u200B'..'\u200D' ||
                c == '\uFEFF' || c in '\u2028'..'\u2029' ||
                c in '\u2066'..'\u2069'
        }

    /** Entri yang boleh tampil di listing fsList (issue #1585): mode
     *  browse-only (folder induk di atas root yang diizinkan) hanya
     *  menampilkan FOLDER — nama/ukuran/mtime BERKAS di luar root bukan
     *  milik klien remote, dan berkas di sana pun tak bisa dibuka (tanpa
     *  token, aksi ditolak). Folder tetap tampil agar navigasi menuju
     *  root yang diizinkan tetap bisa. Murni (java.io.File polos). */
    fun visibleFsEntries(allowed: Boolean, entries: List<File>): List<File> =
        if (allowed) entries else entries.filter { it.isDirectory }
}
