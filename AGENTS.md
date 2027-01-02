# Panduan pengelolaan repo (untuk AI)

> ⚠ **ATURAN NO. 1 — DILARANG KERAS BUILD DI LOKAL.**
> AI yang mengelola repo ini **tidak boleh** menjalankan `./gradlew`,
> `gradle`, `apktool`, `javac`/`kotlinc`, emulator, `adb install`, atau
> perintah build/test/lint Android apa pun di mesin lokal — tanpa kecuali,
> bahkan "cuma cek sebentar" atau "cuma unit test". Build lokal butuh
> SDK/toolchain khusus dan hasilnya **tidak mewakili release**.
> Satu-satunya cara build, test, lint, dan rilis: **push ke `main`/PR**,
> lalu workflow GitHub Actions yang mengerjakan semuanya.
> Verifikasi lokal yang diizinkan hanya yang tanpa toolchain Android:
> membaca kode, `grep`, `git diff`/`git log`, parse XML polos,
> `python3 scripts/check_repo.py` (tak pernah menjalankan `./gradlew`),
> `python3 tools/verifikasi-path.py`, dan `bash scripts/cek-cepat.sh`.
> Pelanggaran aturan ini = pengerjaan dianggap gagal.
> (Contek sistem tasirin-vaultwarden-host.)

Baca file ini SEBELUM mengubah, memperbaiki, atau mengelola repository ini.
Panduan lengkap yang lain (fitur, cara pakai, troubleshooting) ada di
`README.md` (Indonesia) dan `README.en.md` (Inggris) — jaga keduanya sinkron.

**Memori terpusat:** repo ini terhubung ke repo memori pusat `tasirin1/memori-agents-ai` (privat — https://github.com/tasirin1/memori-agents-ai), sumber kebenaran antar-sesi semua repo Tasirin. Awal sesi: `git pull --ff-only` di clone lokal repo memori (path menyesuaikan mesin; di mesin Muse: `~/workspace/memori-agents-ai`), lalu baca `SOUL.md` + `tasirin-download-manager.md` di sana, plus `git status --short` + `git log --oneline -5` di repo ini. Akhir sesi: update `tasirin-download-manager.md`, jalankan `python3 scripts/check_memory.py` di repo memori, lalu commit + push (`memory: tasirin-download-manager - <ringkasan>`). `AGENTS.md` ini mengatur pekerjaan di repo ini; aturan lintas repo versi kanoniknya di `SOUL.md` repo memori.

## Struktur repository

```
.
├── .github/workflows/build.yml       # CI: bump versi (name+code) → build APK → release (job verify pindah ke verify.yml, issue #1768)
├── .github/workflows/verify.yml      # CI: job verify (guard CHANGELOG + check_repo) — pull_request_target agar definisinya dari base, tak bisa dilemahkan PR (issue #1768)
├── .github/workflows/update-deps-verification.yml  # (manual) generate gradle/verification-metadata.xml
├── .github/workflows/auto-merge.yml  # Komentar panduan PR Dependabot; langkah merge praktis tak terjangkau sejak #1772 (lihat kepala berkas)
├── .github/workflows/codeql.yml       # CodeQL: analisis keamanan statis Java/Kotlin + JavaScript (push, PR, mingguan)
├── .github/workflows/gitleaks.yml     # Deteksi secret ter-commit (push & PR)
├── .github/workflows/osv-scanner.yml  # OSV-Scanner: pindai CVE dependensi dari lockfile CI (push, PR, mingguan; issue #3076)
├── .github/workflows/stale.yml       # Tutup PR/issue tidak aktif (mingguan)
├── .github/workflows/labeler.yml     # Label otomatis per path (config: .github/labeler.yml)
├── .github/workflows/audit-label.yml  # Label otomatis issue audit: sidik judul "[audit] " / isi "Audit Putaran " → label audit+security (pemicu issues.opened + sapuan harian 03:00, issue #1989)
├── .github/dependabot.yml            # Update dependensi terjadwal (grouped; merge manual via panduan auto-merge.yml)
├── .github/labeler.yml               # Mapping path → label untuk labeler.yml
├── .github/CODEOWNERS               # Pemilik review default repository
├── .github/PULL_REQUEST_TEMPLATE.md  # Template PR (wajib ringkasan + verifikasi)
├── .github/ISSUE_TEMPLATE/           # Template issue (bug report & feature request)
├── SECURITY.md                       # Kebijakan pelaporan kerentanan privat
├── .editorconfig                     # Standar dasar whitespace & encoding lintas file (+ gaya ktlint android_studio, issue #3076)
├── config/detekt/                    # detekt: detekt.yml + baseline.xml temuan lama (issue #3076)
├── config/ktlint/                    # ktlint: baseline.xml temuan lama (issue #3076)
├── CONTRIBUTING.md                   # Panduan kontribusi singkat (baca juga AGENTS.md)
├── .githooks/pre-commit              # Hook opsional: check_repo.py --pre-commit
├── gradle/libs.versions.toml          # Version catalog — pusat versi dependensi & plugin
├── app/build.gradle.kts              # minSdk 23 / targetSdk 36, compileSdk 37, desugaring, R8
├── CHANGELOG.md                       # Riwayat perubahan per rilis (update manual)
├── docs/index.html                    # WEBSITE GitHub Pages (satu file; deploy otomatis dari /docs)
├── docs/site.webmanifest             # PWA manifest (installable)
├── docs/sw.js                        # Service worker PWA (network-first)
├── docs/icons/                       # Ikon PWA (192/512 PNG)
├── docs/screenshots/                 # Folder screenshot README (konvensi nama di README folder; berkasnya belum ditambahkan)
├── remote.src.html                   # SUMBER readable remote web (SELURUH halaman)
├── scripts/prepare_remote.py         # Minify remote.src.html → app/src/main/assets/remote.html + guard CI
├── scripts/check_changelog.py        # Guard CI: perubahan kode wajib update CHANGELOG.md (dipakai job verify)
├── scripts/check_readme_sync.py      # Guard CI: struktur heading README.md vs README.en.md sinkron
├── scripts/jacoco_summary.py         # Ringkasan coverage JaCoCo ke log + job summary (dipakai job build)
├── scripts/security_audit.py        # Audit statis bug/error/keamanan + self-test
├── scripts/upload_smoke_test.js      # Smoke test alur upload (stub DOM/XHR, tanpa dependensi)
├── scripts/check_repo.py             # Satu pintu guard cepat repo (tak pernah menjalankan ./gradlew)
├── scripts/check_verification_keys.py # Gerbang kunci PGP verification-metadata.xml (daftar dikenal: gradle/verification-known-keys.txt + verification-ignored-keys.txt + verification-known-scopes.txt, issue #1990/#2491/#2524)
├── scripts/cek-cepat.sh              # Cek cepat pra-push tanpa SDK (vektor 0.x, README, secret, remote)
├── tools/verifikasi-path.py          # Verifikasi path tanpa SDK (acuan yatim, manifest, import mati, hapusan)
├── tools/kupas_js_html.py            # Kupas string/komentar JS+HTML untuk gerbang hitung definisi fmtDate (dipakai verifikasi-path.py + cek-cepat.sh, issue #1994)
├── tools/bekas-hapusan.txt           # Daftar fun yang sengaja dihapus (regresi hapusan = GAGAL)
├── tools/pasang-hook.sh              # Pasang hook lokal .githooks (pre-commit check_repo + pre-push verifikasi, gagal = batal)
├── app/src/main/
│   ├── AndroidManifest.xml           # permission & komponen (service, receiver, provider)
│   ├── assets/
│   │   ├── remote.html               # Remote web minified (digenapi dari remote.src.html)
│   │   └── extract.js                # Skrip grab WebExtractActivity (readable, JANGAN minify satu baris: pemicu Wacatac)
│   ├── res/raw/                      # trust anchor TLS (digicert_global_root_g2.pem, isrg_root_x1.pem)
│   └── java/com/tasirin/httpdownloadmanager/
│       ├── App.kt                    # Application — inisialisasi engine download
│       ├── MainActivity.kt           # UI utama: daftar download, dialog tambah URL, About
│       ├── WebExtractActivity.kt     # Browser WebView ekstraksi video situs anti-bot (HentaiHaven)
│       ├── SettingsActivity.kt       # Pengaturan lengkap + self-update APK
│       ├── LogActivity.kt            # Log server realtime + ekspor TXT
│       ├── data/
│       │   ├── DownloadItem.kt       # Model + state download
│       │   └── DownloadRepository.kt # Persistensi daftar download
│       ├── download/
│       │   ├── DownloadEngine.kt     # Inti unduhan: Range, multi-segmen, retry, mirror
│       │   └── DownloadService.kt    # Foreground service + notifikasi + lanjut otomatis
│       ├── receiver/BootReceiver.kt  # Auto-start saat boot (download & server)
│       ├── remote/HttpControlServer.kt # Server HTTP remote (nanohttpd) + endpoint API
│       ├── remote/MediaStream.kt     # Streaming + HTTP Range + notFound (helper respons)
│       ├── remote/ServerSecurity.kt  # Logika keamanan murni (path, PIN lock, upload, share)
│       ├── remote/ServerStreams.kt   # Stream gabungan partial, upload stream, delete-on-close
│       ├── remote/ShareToken.kt      # Token berbagi file sementara
│       ├── ui/DownloadAdapter.kt     # RecyclerView adapter daftar download
│       └── util/
│           ├── Updater.kt            # Cek rilis terbaru; unduh langsung gaya SmartTube (owner 2026-12-25)
│           ├── FileSaver.kt          # Simpan file (MediaStore / folder, auto-sort)
│           ├── MediaLibrary.kt       # Scan video + thumbnail (kondisional API 29+)
│           ├── StoragePrefs.kt       # Semua kunci SharedPreferences ("storage_settings")
│           ├── StorageCleanup.kt     # Auto-cleanup saat storage menipis (partial, thumbs, upload tmp)
│           ├── BitmapUtil.kt         # scaleDown bersama (galeri + server remote)
│           ├── Spinners.kt, Streams.kt  # Helper spinner + baca stream terbatas
│           ├── MimeTypes.kt, Crypto.kt, Formats.kt, FileNames.kt,
│           ├── NotificationHelper.kt, TlsCompat.kt            # Pendukung
├── app/src/test/                     # Unit test JVM (junit4): download queue/resume/speed,
│                                     # item codec, formats/names/mime/hex/pin,
│                                     # checksums, streams, scan cache, server log/security/stream
├── gradle/verification-metadata.xml  # Checksum sha256 semua dependensi + tanda tangan PGP hanya artefak yang penerbitnya menyediakan (saat ini 5 berkas POM/module dari 1.442 artefak, nol biner jar/aar; verify-signatures AKTIF sejak #1767; keyring: gradle/verification-keyring.keys; daftar kunci+scope dikenal yang digerbang check_verification_keys.py: gradle/verification-known-keys.txt + verification-known-scopes.txt, issue #1990/#2524; verifikasi strict di CI)
└── gradle wrapper                    # build via ./gradlew (CI saja untuk rilis)
```

Catatan: `widget/SpeedChartView.kt` tidak ada lagi. Kecepatan ditampilkan sebagai teks pada item aktif/upload; jangan tambahkan grafik tanpa kebutuhan nyata.

## Arsitektur ringkas

- **MainActivity** menampilkan daftar download (adapter) dan mengarahkan aksi ke
  `DownloadEngine`; halaman **remote web** adalah UI utama pemakaian harian
  (`remote.html` satu file, dipakai server langsung dari `assets`).
- **DownloadEngine** (inti): tiap item = state (antre/menunggu/aktif/jeda/gagal/
  selesai) + monitor kecepatan & ETA; multi-segmen via HTTP Range; fallback
  single-stream saat Range ditolak; mirror & blacklist URL.
- **Ekstraksi situs/media sosial** (HentaiHaven/Cloudflare, Pornhub best-effort):
  fetch server bisa 403/404 (proteksi hotlink/sesi), jadi `WebExtractActivity`
  (WebView sistem) membuka halaman watch, auto-grab URL video + cookie, lalu
  `MainActivity` mengisi form (URL + header `Cookie`/`Referer`) agar engine
  unduh langsung. Parser murni (`parseHentaiHavenPage`/`extractAllHentaiHaven`,
  `parsePornhubPage` via `SocialMediaExtractor`) tetap ada sebagai fallback
  bila challenge longgar; probe server di-skip untuk URL HH di dialog tambah,
  dan unduhan Pornhub mengutamakan MP4 progresif.
- **DownloadService** menjalankan engine di *foreground service*; `NetworkCallback`
  (Android 7+) / broadcast (5–6) untuk melanjutkan download saat koneksi pulih.
- **HttpControlServer** (nanohttpd, port default `8080`): endpoint JSON + SSE
  (`/api/events`), login PIN per-IP dengan throttle/lock, upload chunk 2 MB yang
  wajib punya ID dan diserialisasi per-ID, ZIP folder, streaming Range, galeri
  video-only, thumbnail, serta stream parsial bertoken.
- **MediaLibrary** memindai **video saja** dari MediaStore/file (kolom `DURATION`
  bila tersedia; `RELATIVE_PATH` hanya API ≥ 29), TTL 30 detik, thumbnail 16:9
  di-cache, dan akses cache scan dilindungi lock agar tidak scan paralel duplikat.
- **Updater** membaca release GitHub dan memilih asset APK dengan kode tertinggi.
  Menekan cek update dan ada versi lebih baru = APK rilis resmi langsung
  diunduh (`UpdateDownload.kt`: URL resmi + redirect host asset GitHub +
  ukuran persis + tanda tangan sama dengan terpasang) lalu pemasangan
  ditawarkan lewat installer sistem (`UpdateFlow.kt`) — keputusan owner
  2026-12-25 gaya SmartTube, membalik cek-saja lama.
- **Kunci SharedPreferences aktif** (`storage_settings`): `folder_uri`,
  `text_folder_path`, `extra_folders`, `background_download`, `auto_start_boot`,
  `server_background`, `server_autostart_boot`, `server_port`, `server_pin`,
  `pin_enforced`, `fs_full_access`, `server_read_only`, `max_concurrent`, `segments`,
  `speed_limit_kbps`, `max_retries`, `connect_timeout_sec`, `read_timeout_sec`,
  `small_first`, `delete_partial_on_cancel`,
  `auto_sort`, `battery_exempt`, `collapsed_sections`, `thumb_cleanup_last`, `thumb_cleanup_cursor`, `thumb_cleanup_failures`, `partial_stream_secret`,
  `server_session_secret`, `fs_full_access_pending`,
  `auto_open_on_complete`, `user_agent`, `gallery_folders`,
  `recent_saf_grants` (catatan hibah SAF baru, issue #2531).
  Kunci galeri foto/video terpisah sudah tidak dipakai; scanner galeri sekarang video-only.

## Keputusan & larangan historis

Hal berikut sengaja dihapus/dilarang — JANGAN dihidupkan kembali tanpa alasan
kuat dan tanpa diskusi:

- **Android SDK lokal** — DILARANG meng-install SDK (sdkmanager/platform/
  build-tools) di mesin kerja: boros RAM/disk; build/lint/test resmi via CI.
  `scripts/check_repo.py` memblokir bila penanda SDK lokal terdeteksi (non-CI).
- **Unduh & pasang APK oleh aplikasi** — dulu cek-saja anti-sinyal Play
  Protect; DICABUT owner 2026-12-25 ("saat pencet cek update kalau ada versi
  terbaru langsung download versi terbaru kayak smarttube"): cek update
  kini mengunduh APK rilis resmi langsung dan menawarkan pemasangan.
  Syarat keamanannya tak boleh dilemahkan: URL rilis resmi repo ini saja,
  redirect hanya host asset GitHub, ukuran persis apkSize, tanda tangan
  APK wajib sama dengan aplikasi terpasang. Installer dari daftar unduhan
  (`openApk()`, izin `REQUEST_INSTALL_PACKAGES` sejak 2026-09-29) tetap.
- **Tema terang biru-putih native** — keputusan tema gelap menyeluruh
  2026-10-30 DICABUT owner 2026-11-08: app kini tema TERANG biru-putih
  elegan gaya Vaultwarden Host (palet token diterangkan: latar #F2F4F8,
  kartu putih, biru primer #1565C0 + `MODE_NIGHT_NO` dipaksa di `App`);
  `values-night` tetap tidak dipakai.
- **Bilah status remote web** (`#deviceStatus`, `renderStatus`,
  `refreshStatus`, `renderSpeedTotal`) — dihapus 2026-08-13; info redundan
  dengan File Manager. Status penting (`readOnly`, port berubah, versi)
  ditangani `applyServerStatus()`.
- **Endpoint `/api/status`** — dihapus (tidak ada klien lagi); status cukup
  lewat `snapshotJson`/SSE.
- **QR code & zxing** — dihapus total (2026-09-11): tombol QR di Settings,
  endpoint `/api/qr`, `QrCode.kt`, `QrEncoder.kt`, QR di modal share remote,
  dan dependency test zxing sudah tidak ada. JANGAN hidupkan kembali tanpa
  alasan kuat dan diskusi.
- **`values-en`** — tidak ada; default `values/strings.xml` = Inggris.
- **minSdk** — 23 (Android 6+). Dinaikkan dari 21 atas keputusan owner
  2026-10-28 (syarat appcompat 1.8, PR #116); dukungan Android 5 berakhir.
  Jangan diubah lagi tanpa keputusan owner.
- **Tombol tab Downloads** — butuh handler klik sendiri (pola
  `tabGallery`/`tabFiles`); jangan hapus handler-nya.
- **`fmtDate`** — hanya SATU definisi di `remote.src.html` (dua definisi
  saling menimpa karena hoisting).

- **Penampil foto & galeri foto remote** — dihapus (2026-08-14); galeri remote dan
  native hanya menampilkan/memindai video. Jangan tambahkan kembali penampil foto
  atau filter All/Photos/Videos tanpa alasan kuat dan diskusi.
- **Pencarian/filter galeri remote** — dihapus supaya area video maksimal. Endpoint
  boleh menerima parameter legacy untuk kompatibilitas klien lama, tapi UI baru
  jangan menampilkannya.
- **Gesture brightness/volume player** — dihapus; interaksi pemutar memakai tombol,
  seekbar, double-tap ±10 detik, dan kontrol ramah D-pad.
- **Endpoint `/api/delete_media`** — tidak ada lagi; penghapusan media galeri remote
  dihapus bersama fitur foto.
- **Stream parsial tanpa token** — dilarang. `/stream_part/<id>` wajib lewat
  `createPartialStreamUrl()` dan tervalidasi oleh `ServerSecurity.isPartialTokenValid()`.

## Pola bug yang pernah terjadi & guard-nya

| Pola bug | Penyebab | Guard |
|---|---|---|
| Tab Downloads tidak bisa diklik dari File Manager/Galeri | `tabDownloads` tidak punya handler klik | smoke test klik `tabDownloads` di `scripts/upload_smoke_test.js` |
| Tanggal file tampil format salah | dua `fmtDate` (hoisting, definisi kedua menang) | aturan satu definisi (lihat keputusan historis) |
| Kata Indonesia lolos ke UI remote | kata pendek tidak ada di daftar larangan | `BANNED_ID` di `scripts/prepare_remote.py` — tambahkan kata baru saat ketemu |
| Upload gagal diam-diam "listEl.appendChild is not a function" | argumen `uploadFiles()` tertukar | `check_upload_call` di `prepare_remote.py` + smoke test 4 chunk |
| Path traversal / PIN bypass | logika keamanan bocor ke endpoint | unit test `ServerSecurity` — jangan pindahkan logika ke `HttpControlServer` |
| File Manager HTTP 500 setelah stop/start server | `stopServer()` men-shutdown `statPool`, tapi toggle server memakai instance yang sama → pool tetap `Terminated`, semua `statPool.submit()` lempar `RejectedExecutionException` (PR #91) | `liveStatPool()` membuat pool baru otomatis saat pool lama shutdown — jangan balikkan ke `statPool` langsung |
| Video terhapus/terpindah masih muncul di galeri | MediaStore/API 5-9 dapat mempertahankan baris basi setelah perubahan langsung pada file fisik | `MediaLibrary.isMediaEntryReadable` wajib memvalidasi `DATA` sebelum entry MediaStore ditampilkan |
| Startup jank / server race saat Application dimulai | scan orphan, cache cleanup, bind/retry socket, atau stop-start dipanggil serentak dari main thread | I/O startup lewat background; `startServer`/`stopServer` synchronized-idempotent — jangan panggil langsung di `onCreate` UI |
| Upload temporary file traversal | ID upload dari query dipakai langsung pada nama file cache | `ServerSecurity.isUploadIdAllowed()` wajib memvalidasi ID sebelum peta status/file tmp dipakai |
| Token stream parsial bisa ditebak | secret memakai hash PIN/package name | Secret parsial wajib acak 256-bit dan persisten lewat `StoragePrefs.partialStreamSecret()` |
| Cookie login setara hash PIN | cookie memakai SHA-256 PIN sehingga bocornya bisa brute-force offline | Cookie remote wajib token sesi acak dari `StoragePrefs.serverSessionSecret()`; rotate saat logout/ubah PIN |
| Hash PIN cepat ditebak | nilai lama hanya SHA-256 tanpa salt | PIN baru wajib `PinHash` PBKDF2 bersalt; hash/plaintext lama DITOLAK (issue #1678, keputusan pemilik) — pemilik PIN warisan wajib setel ulang PIN di Settings (min 6 digit), tanpa migrasi otomatis |
| File Manager MediaStore bypass | endpoint menerima semua path `m:` meski root FS dibatasi | Listing/ZIP/move/upload MediaStore wajib lewat `ServerSecurity.isMediaStorePathAllowed()` |
| Batas buffer upload dilompati request paralel | pengecekan disk dilakukan sebelum write tanpa reservasi global | Reservasi byte chunk di bawah `uploadBufferReservation`, lalu lepaskan setelah chunk selesai/gagal |
| `GALLERY SCAN` berulang tiap request galeri | cache scan dianggap "belum lengkap" karena `items.size >= limit` gagal saat total file < limit → scan MediaStore penuh berulang dalam masa TTL | kondisi cache juga menerima scan tuntas: `items.size == total` (di `MediaLibrary.scanCached` + `scannedGallery`) |
| Checksum dari header server otomatis dipercaya (Digest/Content-MD5/X-Checksum-*) | klaim server yang sama dengan konten — MD5/SHA-1 pula rentan collision | jalur auto-trust DIHAPUS (issue #1605): `captureHeaderChecksum` + parser header `Checksums` tidak ada lagi; verifikasi hanya dari checksum isi pengguna/sidecar, dan lencana "Checksum verified" hanya untuk SHA-256 |
| Tujuan tulis remote keluar root | validasi lama hanya cek prefix `f:` | gunakan `ServerSecurity.isRemoteDestinationAllowed(folderPath, allowedFsRoots())` untuk semua tujuan download/upload |
| Koneksi segmen bocor saat pause/cancel | satu ID hanya menyimpan koneksi terakhir sehingga segmen lain tetap hidup | semua koneksi disimpan di set per-ID melalui `trackConnection()`/`disconnectActive()`; jangan tulis langsung ke `activeConns` |
| File hasil merge korup saat gagal | bagian `.part.*` dihapus di tengah merge | merge ke staging dulu, finalisasi via rename, hapus parts hanya setelah sukses (`FileSaver.mergeSegments`) |
| Resume mencampur resource lama/baru | server mengganti file tanpa URL berubah | reset partial bila ETag tersimpan berubah (`invalidateChangedResume`) |
| Upload chunk dobel/race finalisasi | fallback ID dari nama/path dan penulisan paralel | client wajib ID eksplisit; server mengunci penulisan per-ID (`uploadLockFor`) |
| Login throttle global bisa diblokir IP lain / boros memori | counter volatile global | state gagal per-IP di `loginAttempts`, map dibatasi dan dibersihkan |
| Token media bocor di log request | query string dicetak mentah | `appendRequestLog()` redact `token` dan `pin`; pertahankan regex redaction |
| Scan galeri duplikat saat load-more | request paralel melewati cache | scan/cache invalidation harus tetap di dalam `MediaLibrary.scanLock` |
| ZIP folder dibuat berulang oleh Range paralel | `putIfAbsent` hanya mencegah duplikasi cache, bukan proses create | serialisasi `zipCached()` per key dengan strip lock; recheck cache di dalam lock |
| Upload progress mundur/macet saat retry | baseline progres global tidak direset ketika file dimulai ulang dari chunk 0 | reset kontribusi file via `resetFileProgress()` sebelum attempt |
| Batch fs action tetap lanjut setelah gagal | `postFsAction()` menelan error sehingga promise selalu resolved | helper melaporkan error lalu rethrow; caller berhenti dan refresh state |
| `Accept-Ranges` header case-sensitive | `getHeaderField("Accept-Ranges") == "bytes"` tidak menangani server yang mengembalikan `Bytes`/`BYTES` → multi-segmen dilewati walau server mendukung Range | gunakan `.equals("bytes", ignoreCase = true)` di `DownloadEngine` |
| Gallery select mode rebuild DOM | `galSetSelectMode()` memanggil `reRenderGalleryLoaded()` yang menghapus semua cell lalu rebuild dari awal (flash & alokasi DOM berulang pada galeri besar) | in-place toggle: tambah/hapus `.gal-check` per cell tanpa membongkar grid; `reRenderGalleryLoaded()` sudah dihapus |
| Nama item remote tidak pernah update setelah rename/resolve nama | cache JSON remote meng-reuse JSONObject statis tanpa menyegarkan `fileName`/`url`, dan `itemsSignature()` tidak memuat `fileName` | `itemsSignature()` wajib memasukkan `fileName`/`url`/`totalBytes`; reuse path di `itemsJson()` wajib refresh `fileName`/`url` |
| Unduhan lambat tapi sehat divonis mati tiap 20 detik lalu retry gagal terus | `slowSince` tak pernah direset saat byte bergerak | reset `slowSince` tiap ada progres di `DownloadHealthWatchdog` — hanya byte macet total yang divonis; guard `WatchdogTest` |
| Range 200 setelah progres besar → puluhan MB partial dihapus + unduh ulang dari nol | signed CDN URL kedaluwarsa (token menit) dianggap server tanpa-Range | `shouldKeepPartialOnRangeReject` pertahankan partial + `refreshExpiredCdnUrl` re-extract URL segar lalu resume; hapus+single-pass hanya bila progres nol |
| SSE reconnect diam bisa gagal masuk state "give up" | flag diberi nilai `true` sebelum reconnect manual | pakai counter percobaan sekali + grace window sebelum menutup EventSource |
| Import mati lolos (`TextView` di Settings, `assertTrue` di test) | `lint` UnusedImports tak menangkap semua kasus | `cek_import_mati` di `tools/verifikasi-path.py` (GAGAL) — jangan tambah import tanpa pakai |
| Path vektor tanpa nol depan (`.9`) | crash/lint `InvalidVectorPath` di sebagian HP | `scripts/cek-cepat.sh` + job `verify` — tulis `0.9`/`-0.9` |
| Fun dihapus tapi pemanggil sisa / dipanggil lagi | hapus tidak bersih, regresi diam-diam | `cek_fun_hilang` + `tools/bekas-hapusan.txt` (tambah nama tiap hapus fun) |

## Aturan pengembangan

1. **DILARANG build/test/lint di lokal — SELALU via GitHub Actions.**
   Larangan mencakup `./gradlew` (perintah apa pun: `assemble*`, `lint*`,
   `test*`), `apktool`, `adb`, emulator, `javac`/`kotlinc` manual, dan instalasi
   SDK/NDK di mesin kerja — tanpa kecuali (lihat ATURAN NO. 1 di atas).
   **DILARANG meng-install Android SDK lokal** (sdkmanager, platform, build-tools)
   di mesin ini: ini memboroskan RAM/disk dan bukan alur resmi. Semua build,
   lint, dan unit test berjalan di CI. Bila butuh verifikasi cepat, gunakan
   guard lintas-platform (`scripts/check_repo.py`,
   `tools/verifikasi-path.py`, `scripts/cek-cepat.sh`), dan serahkan
   verifikasi compile penuh ke PR/CI. Dilarang menginstal apa pun yang berat
   di mesin lokal (emulator/system-image, NDK tambahan, dan sejenisnya) — jangan
   unduh ratusan MB–GB ke mesin kerja untuk alasan apa pun, termasuk "cuma
   emulator" atau "cuma coba".
2. **Bahasa**:
   - **UI aplikasi memakai Bahasa Inggris** (default `values/strings.xml`, tanpa
     `values-en` lagi — terjemahan default = Inggris; `remote.html` juga Inggris).
     Jangan menulis teks UI baru dalam Bahasa Indonesia.
   - **Komentar kode, dokumentasi internal, dan commit tetap Bahasa Indonesia**
     (kecuali konten yang memang untuk pengguna internasional, seperti README.en.md).
3. **Gaya commit**: `type(scope): deskripsi` — tipe yang dipakai di repo ini:
   `feat`, `fix`, `ui`, `perf`, `refactor`, `docs`, `chore`, `rebrand`
   (contoh: `ui(remote): ...`, `perf(gallery): ...`). Satu commit satu tujuan.
4. **Jangan ubah `versionName`/`versionCode` manual** — CI mengoper keduanya
   per build via `-PverName="1.<run/1000>.<run%1000>" -PverCode=<100000 + run_number>`
   (skema rollover keputusan owner 2026-10-28: komponen ketiga tak mencapai
   1000 — v1.0.999 lanjut v1.1.0; `versionCode` tetap monoton 100000+run).
   Nilai di `app/build.gradle.kts` (`"1.0"`/`1`) hanya fallback build lokal/debug.
5. **Jaga kompatibilitas Android 6 (minSdk 23)**: API di atas API 23 harus
   punya fallback/guard (contoh: `RELATIVE_PATH` API 29+, `NetworkCallback`
   pemakaian lanjut); jangan naikkan minSdk tanpa keputusan owner.
6. **`targetSdk 36`**: storage di Android 11+ wajib `MANAGE_EXTERNAL_STORAGE`
   ("Akses semua file") — jangan turunkan tanpa strategi storage pengganti.
7. **Remote web = UI utama**: setiap perubahan halaman remote (dan endpoint API)
   harus tetap mobile-first dan ramah D-pad TV; jangan menambah dependensi berat
   (APK tetap kecil); hindari *switch* di remote — pakai tombol biasa.
   `app/src/main/assets/remote.html` sengaja di-minify (hemat ukuran; gzip transfer sudah
   otomatis di nanohttpd). **Sumber readable = `remote.src.html` di root repo**:
   ubah di sana, lalu jalankan `python3 scripts/prepare_remote.py` dan commit
   KEDUA file (CI memverifikasi sinkron lewat `--check`; jangan edit
   `app/src/main/assets/remote.html` manual).
8. **Guard terpusat**: jalankan `python3 scripts/check_repo.py` sebagai satu
   pintu pemeriksaan struktur repo, verifikasi path, cek cepat, remote web,
   smoke upload, README, audit keamanan, guard CHANGELOG, sintaks perkakas, dan whitespace. Jalankan juga
   `python3 tools/verifikasi-path.py` + `bash scripts/cek-cepat.sh` sebelum
   push (atau pasang sekali per clone: `sh tools/pasang-hook.sh` agar tiap
   push otomatis terverifikasi dan batal bila GAGAL). Job `verify` di CI
   (workflow `verify.yml`) mengulang keduanya per push/PR, tetapi berjalan
   paralel dengan job `build` (workflow `build.yml`): `needs:`
   antar-workflow tak ada, jadi verify BUKAN gerbang sebelum build — yang
   menahan rilis bila verify merah hanyalah job `publish` di `build.yml`,
   yang memeriksa check-run verify untuk SHA yang sama (dulu workflow
   `verifikasi-path.yml` tersendiri — kini diserap ke job `verify`). `scripts/prepare_remote.py --check`
   (jalan di CI lewat langkah `check_repo.py` — sumber tunggal suite
   gerbang cepat sejak issue #379) memverifikasi
   sinkron `remote.src.html` ↔ `remote.html`, `node --check` pada semua `<script>`,
   larangan kata Indonesia di string UI (remote.html, values/*.xml, Kotlin), dan
   smoke test alur upload klien (`scripts/upload_smoke_test.js`). Jalankan juga
   sebelum commit. Jalankan `python3 scripts/security_audit.py --self-test`
   sebagai audit statis bug/error/keamanan; temuan ber-level error wajib diperbaiki,
   sedangkan warning harus ditinjau atau diberi suppression eksplisit beserta alasan.
9. **Jaringan jangan di main thread**; polling adaptif (2s aktif / 10s idle);
   SSE wajib punya fallback polling & reconnect.
10. **Jangan commit keystore** (`*.jks`, `keystore.b64` sudah di-`.gitignore`).
11. **PR**: workflow ikut build (tanpa release) — gunakan untuk mengecek
    compile/CI sebelum merge ke `main`.
12. **Lint & unit test wajib hijau** sebelum merge — `lintDebug` (abortOnError
    aktif) mengawal API >21 jangan sampai lolos, `testDebugUnitTest` menjaga
    logika murni (`Formats`, `FileNames`, `MimeTypes`, `DownloadItem`,
    `ServerSecurity`). Cakupan unit test (JaCoCo) di CI: `jacocoTestReport` +
    `jacocoTestCoverageVerification` (ambang LINE 15%, lihat
    `app/build.gradle.kts` — naikkan seiring bertambahnya test; dijaga `check_repo.py` supaya angka sinkron); ringkasan
    cakupan dicetak di job summary. Tools audit Kotlin (issue #3076, meniru
    streamt): job `audit` di `build.yml` menjalankan detekt + ktlintCheck +
    Kover (laporan + verify) — temuan lama di baseline `config/detekt/` +
    `config/ktlint/`, temuan baru menggagalkan job dan menahan publish;
    OSV-Scanner (`osv-scanner.yml`) memindai CVE dependensi dari lockfile
    yang dibuat di CI. Versi plugin di katalog (`gradle/libs.versions.toml`),
    disesuaikan toolchain repo ini (AGP 9.5.3, Gradle 9.9.3).
13. **Website (`docs/index.html`)**: situs GitHub Pages dari folder `/docs`
    (deploy otomatis oleh `pages-build-deployment` saat push ke `main`).
    Satu file HTML; versi APK/ukur tidak boleh di-hardcode — script di bagian
    bawah mengambilnya dari GitHub Releases API. Tambahan PWA (`site.webmanifest`,
    `sw.js`, `icons/`) diizinkan supaya halaman installable. Screenshot di
    `docs/screenshots/`. Perubahan `docs/` masuk label `docs` (labeler).
14. **Update dependensi (AGP/Kotlin/Gradle) bertahap** — jangan lompat beberapa
    versi sekaligus; tiap langkah lewat CI dulu. Versi dipusatkan di
    `gradle/libs.versions.toml` (version catalog) — update cukup di satu
    tempat, Dependabot ikut membacanya.
15. **Changelog wajib per perubahan kode** — commit yang mengubah `app/src/main/`,
    `app/src/test/`, `app/src/androidTest/`, `scripts/`, `tools/`, `gradle/`,
    `.github/`, `.githooks/`, `docs/`, `remote.src.html`, `app/build.gradle.kts`,
    `build.gradle.kts`, `settings.gradle.kts`, `gradle.properties`, `gradlew`, `gradlew.bat`, atau
    `app/proguard-rules.pro` wajib menyertakan entri `CHANGELOG.md` — termasuk
    nama berkas berdampak build/rilis yang sama di direktori modul mana pun
    (mis. `lib/gradle.properties`, `lib/consumer-rules.pro`, `.gitmodules`,
    `package.json`, `Dockerfile`, skrip tetangga `.ps1`/`.bat`/`.fish`,
    konfigurasi gerbang `.gitleaks.toml`/`renovate.json`/`.husky/`);
    cakupan persis `CODE_PREFIXES` +
    `CODE_EXACT` + `CODE_BASENAMES` di `scripts/check_changelog.py`
    (sumber kebenaran cakupannya adalah skrip itu; bila skrip berubah,
    perbarui daftar ini). Untuk PR, sebut nomor PR di isi entri setelah dibuat.
    **Dijaga gerbang lokal (`check_repo.py`, mode `--kerja`, issue #1935) dan
    otomatis CI** berdasarkan diff push/PR. Satu commit/PR = satu tujuan;
    jangan campur fitur + refactor besar + docs.
16. **Jangan berhenti di tengah alur rilis** — setiap push kode ke `main`
    memicu workflow Build APK + release; hasil ditentukan CI dan DILARANG
    memantau workflow sampai selesai (model aturan 19). Normal flow adalah PR;
    owner boleh push hotfix langsung bila memang disengaja. Push docs-only
    (`.md`, `docs/`) kini TETAP memicu verify + build (issue #1878) —
    `paths-ignore` lama di `build.yml`/`verify.yml` membuat perubahan
    docs-only lolos tanpa guard; yang masih diabaikan hanya `LICENSE`
    dan `.gitignore`.
17. **Hook lokal opsional (satu paket)** — pasang sekali per clone dengan
    `sh tools/pasang-hook.sh` (mengatur `core.hooksPath .githooks`):
    pre-commit memanggil `scripts/check_repo.py --pre-commit` (tanpa
    lint/unit test Android — itu hanya di CI) dan pre-push menjalankan
    verifikasi-path + cek-cepat. Jangan menulis hook ke `.git/hooks`
    langsung — `core.hooksPath` membuat git mengabaikannya (issue #192).
    Hook tidak wajib; CI tetap penentu.
18. **Cek kesehatan keystore otomatis di CI** — workflow membandingkan
    fingerprint sertifikat signing dari `KEYSTORE_BASE64` dengan
    `c2785a61...`; mismatch = build gagal (keystore salah/korup terdeteksi
    lebih awal).
19. **Setelah perbaikan langsung push tanpa pantau** — setiap perbaikan/bugfix
    yang selesai langsung commit + push ke `main` (atau PR bila perlu review);
    push ke `main` otomatis memicu workflow Build APK + release, jadi push = build.
    DILARANG memantau workflow sampai selesai (`gh run watch`, polling status,
    menunggu release terbit) — CI yang menentukan hasil. Cukup pastikan guard
    lokal (`python3 scripts/check_repo.py`) hijau sebelum push.
20. **Cek program lokal dulu, manfaatkan semaksimal mungkin** — di awal tiap
    pekerjaan, cek program lokal yang terinstal (`command -v` + `--version`;
    mis. `rg`, `fd`, `fzf`, `bat`, `eza`, `jq`, `file`, `lsof`, `htop`,
    `strace`/`ltrace`, `gdb`, `git`, `python3`, `bash`, `node`, `gh`) lalu pakai
    yang paling tepat semaksimal mungkin: `rg` untuk cari teks (bukan `grep`
    lambat), `fd` untuk cari berkas, `jq` untuk JSON, `bat`/`eza` untuk
    baca/daftar, sisanya sesuai kebutuhan (profil/debug). Tetap patuhi
    aturan No. 1: program toolchain Android (`gradle`, `javac`/`kotlinc`,
    `apktool`, emulator, `adb install`) dilarang dipakai walau terinstal.

21. **Mode perbaiki = maraton** — perintah "perbaiki/fix/lanjutkan" atas temuan
    audit dikerjakan sampai habis: satu temuan satu perbaikan akar masalah, tiap
    perbaikan selesai langsung commit + push (aturan 19: tanpa memantau
    workflow), tidak berhenti di tengah, tidak menumpuk perubahan di working
    tree. Bila owner melapor build gagal, perbaiki itu dulu sebelum lanjut ke
    temuan berikutnya.
22. **Audit menyeluruh = sub-agen paralel + verifikasi mandiri** — pecah jadi
    2–5 sub-agen per area (mis. engine download / server-keamanan / remote web /
    UI-storage), lalu verifikasi sendiri tiap klaim berat langsung ke kode
    (`rg`/`sed`) sebelum masuk laporan atau patch — klaim sub-agen bukan fakta
    sampai terbukti. Temuan wajib memuat `file:baris` + kenapa berbahaya +
    skenario pemicu + level bahaya (Kritikal/Tinggi/Sedang/Rendah).

## Cara memicu build & release

- **Normal flow**: PR → build verifikasi tanpa publish → merge ke `main`.
- **Hotfix owner**: push langsung ke `main` diperbolehkan bila memang disengaja,
  tanpa perlu memantau workflow (ikut aturan 19).
- **Push sukses ke `main`** → workflow `verify.yml` menjalankan guard dan
  `build.yml` menjalankan test, build/release, lalu membuat release baru `v<versi>` dengan APK
  `tasirin-download-manager-v<versi>.apk` (`versi = 1.<run/1000>.<run%1000>`,
  `code = 100000 + run_number`; rilis lama dipertahankan sebagai riwayat).
- **Dependabot** → update dikelompokkan (`androidx`, `kotlinx`,
  `jvm-libs`, `gradle-tools`, `actions`) dan ber-cooldown eksplisit
  per ekosistem (issue #2928: gradle default 7 hari, major 14,
  patch 3; github-actions 7 hari — rilis upstream baru tak langsung
  menjadi PR pada hari rilisnya, update keamanan tak ditunda).
  Sejak issue #1772 langkah
  merge di `auto-merge.yml` PRAKTIS TAK TERJANGKAU: dependabot.yml
  hanya mengenal ekosistem gradle (PR-nya selalu kena flag
  GRADLE_DEPS) dan github-actions (PR-nya selalu menyentuh
  `.github/`, kena flag GITHUB_PATHS #1772) — kedua jenis PR hanya
  menerima komentar panduan dari workflow itu lalu di-merge MANUAL
  oleh owner. PR dependensi Gradle tetap manual karena wajib
  regenerasi metadata verifikasi; PR GitHub Actions manual karena
  mengubah pipa yang menilai PR itu sendiri. Yang di-ignore (perlu upgrade toolchain
  manual): hanya major AGP (Kotlin dibundel AGP 9 — ignore
  `org.jetbrains.kotlin.android` dicabut 2026-11-01, issue #1089, karena
  plugin itu tak dideklarasikan di mana pun). Ignore lama untuk `activity`,
  `lifecycle`, dan `androidx.core` dicabut 2026-10-28 karena alasannya
  (minSdk 21 / compileSdk 36) sudah tidak berlaku. Guard CHANGELOG
  dikecualikan untuk author `dependabot[bot]`.
- **Setiap perubahan dependensi wajib ikut regenerasi metadata verifikasi**
  (`gradle/verification-metadata.xml`) — verifikasi strict aktif, jadi
  dependensi baru/tanpa checksum membuat CI gagal. Alur: jalankan workflow
  manual `update-deps-verification.yml` (pakai `--ref <branch>`), unduh
  artifact, commit metadata + `gradle/verification-keyring.keys` (bila
  dihasilkan), lalu push bersama PR-nya. Regenerasi kini merekam tanda
  tangan PGP (`pgp,sha256 --export-keys`, issue #1724) — dan kunci baru
  digerbang otomatis (issue #1990): setiap trusted-key hasil regenerasi
  harus tercantum di `gradle/verification-known-keys.txt` (daftar manual);
  `scripts/check_verification_keys.py` menolak kunci tak dikenal di
  workflow regenerasi maupun gerbang lokal/CI (`check_repo.py`), jadi
  kunci baru hanya masuk daftar itu sesudah fingerprint-nya diperiksa
  manusia terhadap halaman KEYS resmi penerbit. `verify-signatures` baru
  boleh di-flip ke `true` sesudah metadata hasil regenerasi (dengan
  trusted keys) ter-commit.
- **Entri multi-versi di metadata itu WAJAR, bukan kotoran** (issue
  #1802): metadata merekam SELURUH graf resolusi — termasuk versi
  internal yang diminta AGP/lint dan dependensi transitif — jadi satu
  grup bisa sah muncul dalam beberapa versi sekaligus. JANGAN
  memangkas entri metadata dengan tangan agar terlihat ramping:
  entri yang hilang = verifikasi strict gagal di CI. Tradeoff yang
  diterima sadar: berkas besar dan sesekali berubah banyak demi
  cakupan verifikasi penuh. Sebaliknya, **penurunan versi dependensi
  katalog** (`gradle/libs.versions.toml`) adalah gerbang review
  manusia — jangan diterima dari PR otomatis tanpa membaca alasan
  penurunannya, karena metadata hasil regenerasi akan mengunci versi
  yang lebih rendah itu dengan sah.
- **Manual**: GitHub → Actions → *Build APK* → *Run workflow*
  (atau `gh workflow run build.yml -R tasirin1/tasirin-download-manager`).
  Dispatch manual kini ikut memicu codeql/gitleaks/verify dari gerbang
  rilis (issue #2021) — dulu keempat check tak pernah muncul sehingga
  gerbang menunggu 50 menit lalu gagal tanpa rilis.
- **Jangan edit release manual** — selalu lewat workflow.

Workflow `verify.yml` menjalankan job **`verify`** (cepat, tanpa SDK)
lebih dulu secara logis, lalu `build.yml` menjalankan **`build`** →
**`publish`**. Job verify tak lagi satu workflow dengan build (issue
#1768): `needs:` antar-workflow tak ada, jadi gerbang verify untuk
rilis ditegakkan job `publish` yang memeriksa check-run verify untuk
SHA yang sama (pola gerbang #1722), dan untuk PR oleh check verify itu
sendiri.

**Workflow `verify` (`verify.yml`, job `verify`)**: berjalan dengan
`pull_request_target` untuk PR — definisi workflow-nya SELALU dari base
branch sehingga PR tak bisa melemahkan langkah guard yang menilainya
(residu #1732); checkout kepala PR hanya dibaca, dan scripts/+tools/
ditumpuk dari base sebelum guard jalan. Langkahnya: checkout → **guard
CHANGELOG** (`scripts/check_changelog.py`;
dikecualikan untuk PR Dependabot) → **`scripts/prepare_remote.py --check`**
(sinkron remote.html, node --check, guard i18n) + **cek sinkron
README/README.en** → **audit statis bug/error/keamanan
(`security_audit.py --self-test`)** → **`tools/verifikasi-path.py`** (penuh;
di CI berjalan sekali di dalam `check_repo.py` dengan `--rentang` event
yang diteruskan lewat lingkungan `VERIFIKASI_PATH_RENTANG`, issue #1085)
+ **`scripts/cek-cepat.sh`**.

**Job `build`**: checkout → JDK 17 → Android SDK → **cek kesehatan
keystore** (fingerprint `c2785a61...` + **masa berlaku**: error < 90 hari,
warning < 180 hari; keystore di-decode di langkah cek, lalu dihapus di akhir
langkah itu (`trap 'rm -f /tmp/keystore.jks' EXIT`, issue #330), sehingga
langkah build men-decode ulang sendiri dari secret-nya — JANGAN hapus decode
ulang itu dengan alasan "sudah di-decode sekali", issue #2195) → Gradle (cache + verifikasi wrapper + **verifikasi dependensi
strict** lewat `gradle/verification-metadata.xml`) →
`assembleDebug -PverName/-PverCode` (artifact `app-debug`) **hanya di PR** →
**lint (selalu, semua event sejak issue #1056)** `lintDebug` (laporan di-upload sebagai artifact bila
gagal) + **unit test (selalu)** `testDebugUnitTest` (+ JaCoCo via
`scripts/jacoco_summary.py`) → `assembleRelease` **bila `KEYSTORE_BASE64`
terisi dan bukan PR** (versi dari `-P`, tanpa `sed`) → **verifikasi tanda
tangan APK** (`keytool -printcert -jarfile` vs `c2785a61...`) → **cek batas
ukuran** (APK maks 3,5 MB + `remote.html`). Artifact
`app-release` hanya transit antar-job build → publish (retention 1 hari,
issue #1720), bukan arsip rilis; hanya `app-debug` (PR) dan `lint-report`
(saat lint gagal) yang dipertahankan sebagai artifact. Rilis lama tidak dihapus.

**Job `publish`** (`name: Publish rilis`, `needs: build`, hanya di luar PR
dan di `main`): satu-satunya job yang memegang `contents:write` (issue
#1720) — ia mengunduh artifact `app-release`, menegakkan gerbang rilis
(CodeQL + gitleaks + verify untuk SHA yang sama, lihat di atas), lalu
**publish & audit rilis** (APK signed + **`mapping.txt`**; audit
memvalidasi judul/status latest, versionCode, dan asset; publish
gagal-cepat bila keystore kosong). Rilis dibuat/dikembalikan sebagai draft
dulu dan baru diterbitkan lewat satu titik terbit sesudah audit lolos
(issue #2107); bila re-run gagal/batal sesudah penurunan ke draft, rilis
yang sebelumnya live dipulihkan (issue #2155).

Catatan: workflow memakai `concurrency` (run lama di ref sama dibatalkan).
Build hanya berjalan saat ada perubahan (push/PR) atau dipicu manual —
tidak ada build terjadwal. **CodeQL** (Java/Kotlin + JavaScript) berjalan di
push/PR kecuali perubahan yang hanya menyentuh berkas terabaikan
(hanya `LICENSE` dan `.gitignore` — paths-ignore di codeql.yml; `**.md` sengaja TIDAK diabaikan sejak issue #1909: gerbang rilis menuntut check "Analyze" ada, dan push docs-only yang melewatkan CodeQL membuat gerbang menunggu 50 menit lalu gagal — run #2391), plus jadwal
mingguan dan dispatch manual; **gitleaks** (deteksi secret) berjalan di tiap
push/PR (docs-only tetap terpindai); temuan CodeQL muncul di tab
Security & alerts repositori.

**Label audit otomatis (`audit-label.yml`, issue #1989).** Perlindungan
stale untuk issue audit bergantung pada label `security`/`audit` di
`exempt-issue-labels` `stale.yml` — tetapi label itu hanya menempel bila
koordinator mengingatnya saat membuat issue, dan satu issue audit yang
luput dilabeli tertutup otomatis sesudah 59 hari diam (45 stale + 14
tutup) tanpa ada yang sadar. Workflow ini menutup celah disiplin itu:
setiap issue audit dikenali dari sidiknya sendiri — judul diawali
`"[audit] "` (tracking audit) atau isi diawali `"Audit Putaran "`
(temuan audit, keduanya tak peka huruf dan whitespace awal isi
diabaikan) — lalu diberi label `audit` + `security` yang hilang,
otomatis, tanpa menunggu manusia. Pelabelan juga wajib penulis
tepercaya (`author_association` OWNER/MEMBER/COLLABORATOR, issue
#2927): sidik teks saja bisa dipalsukan akun luar demi label
pengecualian stale. Dua pemicu, keduanya perlu:
`issues.opened` (melabeli saat issue dibuat, jauh sebelum stale sempat
menandainya) dan sapuan harian 03:00 (untuk issue yang sudah telanjur
terbuka tanpa label — dibuat sebelum workflow ini ada, atau labelnya
dicabut manual — berjalan sebelum stale Senin 04:00, jadi tak ada
jendela issue audit tanpa label saat stale berjalan). Laporan pengguna
lewat template bug (`"[bug] "` + `"Deskripsi masalah"`) tak cocok
dengan kedua sidik itu, jadi tak pernah ikut terlabeli audit.
Gagal-tertutup: kegagalan API membatalkan run dengan error, bukan
melaporkan "tidak ada yang perlu dilabeli". Pemicu, sidik, dan penambah
label dua arah itu dikunci `scripts/check_repo.py` (baris 319-343) —
bila satu di antaranya hilang, gerbang gagal, bukan default aman.

## Secrets yang dibutuhkan (Settings → Secrets and variables → Actions)

| Secret               | Fungsi                              |
|----------------------|-------------------------------------|
| `KEYSTORE_BASE64`    | File `keystore.jks` di-encode base64 |
| `KEYSTORE_PASSWORD`  | Password keystore                   |
| `KEY_ALIAS`          | Alias kunci signing                 |
| `KEY_PASSWORD`       | Password kunci alias                |

Keystore yang sama dipakai juga oleh repo **Tasirin Vaultwarden Host** — simpan
satu salinan aman (jangan di commit, jangan hanya di satu perangkat).

### Verifikasi keystore mana yang dipakai

Fingerprint SHA-256 sertifikat signing release (alias `tasirin`) — BUKAN
rahasia; dipakai CI untuk verifikasi tanda tangan APK release:

```
c2785a618082683755eeae867e0a2e01f450b1fd448859d1ec21cf854c5713d1
```

Cara cek APK rilis: `keytool -printcert -jarfile <apk>` lalu bandingkan
baris SHA-256 (hapus titik dua, huruf kecil). Bila berbeda, keystore yang
dipakai CI bukan yang resmi — perbaiki sebelum rilis.

## Menambah/mengubah fitur — file mana yang disentuh

- **Perilaku unduhan (segment, retry, fallback Range)** → `DownloadEngine.kt`
  (+ `DownloadService.kt` bila menyangkut foreground service/notifikasi).
- **Endpoint API / halaman remote** → `HttpControlServer.kt` (endpoint) +
  `remote.src.html` (lalu jalankan `scripts/prepare_remote.py`).
- **Keamanan server (path/tujuan FS, lock PIN, throttle login, offset upload,
  token share/stream parsial)** → `remote/ServerSecurity.kt` (fungsi murni +
  unit test). Orkestrasi endpoint boleh di `HttpControlServer.kt`, tapi keputusan
  keamanan jangan didupkan/dipindah keluar helper ini.
- **Pembersihan storage otomatis** → `util/StorageCleanup.kt` (partial file,
  thumbnail lama, sisa upload).
- **Galeri / thumbnail** → `MediaLibrary.kt`.
- **Pengaturan baru** → `SettingsActivity.kt` + `StoragePrefs.kt`
  (simpan kunci baru di sana) + `remote.html` bila perlu ditampilkan remote.
- **Self-update APK** → `Updater.kt` (cek) + `UpdateDownload.kt` (unduh +
  verifikasi) + `UpdateFlow.kt` (UI bersama About/Settings) — unduh langsung
  gaya SmartTube atas keputusan owner 2026-12-25. Format nama asset/kode
  versi dibaca `Updater` dari tag rilis (`v1.<a>.<b>` → `100000 + a*1000 + b`;
  tag lama `v1.0.<n>` terbaca lewat rumus yang sama); nama file lawas
  `…-<code>.apk` tetap diterima sebagai fallback. Izin
  `REQUEST_INSTALL_PACKAGES` dipakai installer daftar unduhan (`openApk()`)
  dan tawaran pasang update.
- **Log server** → `LogActivity.kt` + buffer log (lihat `App.kt`/engine).
- **Versi app** → jangan manual; CI yang mengatur (lihat aturan di atas).

## Cara cek rilis terbaru & verifikasi build

- Tiap push ke `main` membuat release baru `v<versi>`; asset APK selalu
  `tasirin-download-manager-v<versi>.apk` dengan `versi = 1.<run/1000>.<run%1000>`,
  `code = 100000 + run_number`.
- Jangan ubah `versionName`/`versionCode` manual (keduanya dioper CI via `-P`).
- Perintah di bawah ini adalah cek manual SEKALI JALAN oleh owner — BUKAN
  untuk agen: agen DILARANG memantau workflow sampai selesai (aturan 19),
  jadi jangan pernah menjalankan `gh run watch`, polling status, atau
  menunggu release terbit. `gh run view` di sini hanya membaca status
  sekali, bukan memantau.

```bash
gh run list --branch main --limit 1            # build terakhir
gh run view <run-id> --json status,conclusion  # cek sekali jalan (bukan memantau)
gh release view $(gh release view --json tagName -q .tagName) --json assets -q '.assets[].name'
```

Pastikan conclusion `success`, CodeQL/Gitleaks tidak gagal, dan release punya APK
+ `mapping.txt`. Verifikasi manual: pasang APK di HP, buka remote web dari browser,
tes tambah URL/upload ringan, dan buka galeri video.

## Peta jalan: targetSdk 36/37 (Android 16/17)

**Selesai (Fase 1–3).** `targetSdk 36` + `compileSdk 37` aktif dan sudah
diuji manual di perangkat Android 15/16 (auto-start boot, download background,
server remote, galeri). Keputusan naik ke `targetSdk 37` masih **opsional** —
jangan digabung dengan PR fitur lain.

- **Fase 1 — selesai**: lint + unit test aktif (pengaman API 23), dependensi
  di-update bertahap via CI, toolchain Gradle 9.9.4 + AGP 9.5.3 (built-in
  Kotlin, KGP dibundel AGP), core library desugaring aktif.
  `versionName`/`versionCode` tetap diatur CI. Bila toolchain naik lagi,
  update angka di sini supaya sama dengan `gradle-wrapper.properties`
  dan `gradle/libs.versions.toml` (dijaga `check_repo.py`).
- **Fase 2a — selesai**: `compileSdk 36`.
- **Fase 2c — selesai**: `compileSdk 37` (syarat androidx.core 1.19.1; masuk
  lewat PR #116 atas keputusan owner 2026-10-28). `targetSdk` tetap 36 —
  keputusan naik ke `targetSdk 37` tetap terpisah dan opsional.
- **Fase 2b — selesai**: `targetSdk 35`.
  - **FGS dari `BOOT_COMPLETED`**: `dataSync` FGS dilarang start langsung dari
    receiver boot — `BootReceiver` kini menjadwalkan `BootResumeJobService`
    (JobScheduler, API 21+) yang meneruskan ke `DownloadService`.
  - **Edge-to-edge dipaksakan**: `applyEdgeToEdge()` (insets system bars)
    dipasang di `MainActivity`/`SettingsActivity`/`LogActivity`.
  - **Izin notifikasi & storage**: alur runtime request + special access tetap.
- **Fase 2c — selesai**: `targetSdk 36`.
  - **Predictive back default**: aktif otomatis untuk targetSdk 36; app tidak
    memakai `onBackPressed()` custom (hanya `OnBackPressedDispatcher` AndroidX),
    jadi animasi back bawaan tetap berfungsi.
  - **16 KB page size**: app murni Java/Kotlin tanpa native library — tidak
    terdampak.
- **Fase 3 — selesai (2026-08-11)**: uji manual di perangkat Android 15/16
  (auto-start boot, download background, server remote, galeri) — semua berjalan
  baik. `targetSdk 37` belum dinaikkan (opsional; lint `OldTargetApi` tetap
  di-suppress).
- **Pantangan**: jangan ubah `minSdk` (tetap 23 sejak keputusan owner
  2026-10-28), dan jangan gabung perubahan
  targetSdk dengan PR fitur lain.

## Best practices untuk AI yang mengelola repo ini

### Sebelum mengubah kode

1. **Baca file yang relevan dulu** — jangan langsung edit. Untuk download engine:
   baca `DownloadEngine.kt` bagian terkait. Untuk remote web: baca
   `remote.src.html` (bukan `remote.html`). Untuk keamanan: baca
   `ServerSecurity.kt` + unit test-nya.
2. **Jangan sentuh yang sudah stabil** — kalau kode sudah benar dan teruji
   (mis. `ServerSecurity.isPathAllowedFast`, `PinHash`), jangan refactor tanpa
   alasan kuat. Refactor yang tidak perlu meningkatkan risiko regresi.
3. **Pertahankan minSdk 23** — Android 6 adalah lantai dukungan (keputusan
   owner 2026-10-28). Jangan gunakan API yang hanya tersedia di API 24+
   tanpa guard.
4. **Jangan menambah dependensi** — APK harus tetap kecil (< 3.5 MB).

### Saat memperbaiki bug

5. **Perbaiki di sumber masalah, bukan di symptom** — contoh: kalau progress
   bar stuck, jangan tambahkan `invalidate()` di UI; cari root cause-nya
   (StateFlow tidak emit karena copy tidak berubah).
6. **Tambah unit test bila memungkinkan** — terutama untuk logika murni
   (`ServerSecurity`, `DownloadItemCodec`).
   Verifikasi lokal hanya `python3 scripts/check_repo.py` (tak pernah
   menjalankan `./gradlew`); lint + unit test Android hanya berjalan di CI.
7. **Jangan hapus unit test yang ada** — kalau test gagal karena kode berubah,
   fix test-nya, bukan hapus test-nya.

### Saat mengubah remote web

8. **Edit SELALU di `remote.src.html`** — jangan edit `app/src/main/assets/remote.html`
   langsung. Jalankan `python3 scripts/prepare_remote.py` setelah edit.
9. **`innerHTML` wajib pakai `escapeHtml()`** — kecuali untuk string hardcoded
   (ikon SVG, class CSS). Audit statis menangkap ini.
10. **Jangan menambahdependensi JavaScript** — remote web harus tetap
    zero-dependency (satu file, tanpa bundler).
11. **CSP header sudah ada di `secureHeaders()`** — jangan bypass CSP untuk
    fitur baru; gunakan pola yang sudah ada (`self`, `unsafe-inline` untuk
    script/style).

### Saat mengubah download engine

12. **Jangan mengubah `updateItem()`** — ini adalah satu-satunya cara yang
    benar untuk update StateFlow. `updateItem(id) { it.copy(...) }` membuat
    copy baru sehingga StateFlow emit ke UI & SSE.
13. **Hindari `var` di `DownloadItem`** — semua field immutable (`val`). Update
    lewat `copy()`. Ini menjamin thread-safety via StateFlow.
14. **Connection tracking wajib** — setiap `HttpURLConnection` harus di-track
    via `trackConnection()`/`untrackConnection()`. Ini memastikan pause/cancel
    bisa menutup semua koneksi aktif.

### Saat menambah endpoint server

15. **Keamanan di `ServerSecurity.kt`** — logika validasi (path, token, upload
    ID) HARUS di `ServerSecurity`, bukan inline di `HttpControlServer`.
    Unit test-nya sudah komprehensif.
16. **POST wajib `X-Requested-With: XMLHttpRequest`** — guard CORS sudah ada
    di `isStateChangeAllowed()`. Endpoint baru yang menerima POST wajib lewat
    guard ini.
17. **Redact token/pin di log** — gunakan regex `REQUEST_SECRET_RE` atau
    `LOG_SANITIZE_RE` saat mencetak request URI di log.

### Verifikasi perubahan

18. **`python3 scripts/check_repo.py`** — jalankan sebelum commit. Cek 17
    guard (nama seperti yang dicetak gerbang, sesuai urutan jalan):
    no local SDK, struktur repo, kelengkapan AGENTS.md, admin konsisten
    (stale/CODEOWNERS/labeler/toolchain), pin hook, remote web (sinkron +
    upload smoke), verifikasi path, cek cepat, audit self-test, kupas
    fmtDate self-test, guard i18n self-test, security audit, kunci
    verifikasi (gerbang PGP, issue #1990), kunci Maraton 12/13 (port tes
    pengunci, issue #2229), guard CHANGELOG (mode `--kerja`, issue #1935),
    sintaks perkakas, whitespace. "README sync" bukan guard sendiri —
    ia sub-langkah di dalam cek cepat.
19. **`python3 scripts/prepare_remote.py --check`** — wajib setelah mengubah
    `remote.src.html`. Cek sinkron, node --check, larangan kata Indonesia.
20. **`python3 scripts/security_audit.py`** — audit statis otomatis di CI.
    Error wajib diperbaiki; warning ditinjau.
21. **Unit test** — hanya di CI: push ke branch → PR → Build APK workflow
    (`lintDebug` + `testDebugUnitTest` berjalan di sana). Tidak ada perintah
    lokal untuk unit test — `check_repo.py` tak punya jalur Android
    (flag `--android` dihapus, issue #2226).
22. **Setiap temuan audit dicatat sebagai issue dulu** — hasil audit (mode
    baca-saja) tidak langsung diperbaiki: tiap temuan yang lolos verifikasi
    dibuatkan satu issue GitHub (`gh issue create`, satu issue = satu temuan)
    berisi `file:baris`, kenapa berbahaya, skenario pemicu, level, dan ronde
    audit. Perintah "perbaiki/lanjut" mengambil antrean dari issue terbuka
    (level terberat dulu, lalu nomor tertua); commit menyebut `Closes #N` dan
    issue ditutup setelah perbaikan di-push (temuan yang digugurkan ditutup
    dengan alasan). Bila Issues dimatikan/`gh` tak ada, catat daftar bernomor
    di file memori repo. Versi kanonik: `SOUL.md` memori agen.
    **Tracking issue audit wajib berlabel `security` + `audit`** (issue
    #1883): `security` saja sudah melindunginya dari stale, `audit` memberi
    perlindungan kedua yang tak bergantung pada label keamanan — dan label
    `audit` tercantum di `exempt-issue-labels` stale.yml (dijaga
    `check_repo.py`), jadi tracking audit selamat dari penutupan otomatis
    meski satu labelnya terlepas.

### Common mistakes yang harus dihindari

| Kesalahan | Mengapa | Yang benar |
|---|---|---|
| Edit `app/src/main/assets/remote.html` langsung | CI memverifikasi sinkron | Edit `remote.src.html` lalu `prepare_remote.py` |
| `var` di `DownloadItem` | StateFlow tidak emit perubahan in-place | `val` + `copy()` via `updateItem()` |
| `innerHTML` tanpa `escapeHtml()` | XSS di remote web | selalu `escapeHtml(userContent)` |
| Tambah dependensi baru | APK membesar, CI gagal | cari solusi tanpa dependensi |
| Hapus unit test | Coverage menurun, CI gagal | fix test, bukan hapus |
| `runBlocking` di main thread | ANR / crash | pakai coroutine / `Dispatchers.IO` |
| Commit tanpa CHANGELOG | CI gagal guard CHANGELOG | tambah entri ke `CHANGELOG.md` |
| Force push ke `main` | History rusak, branch protection | buat PR, jangan force push |
| Commit keystore/password | Secret bocor | hanya di GitHub Secrets |

## Aturan rilis maraton (owner 2026-10-31)

Satu maraton = satu versi rilis: seluruh perbaikan dalam satu maraton dikumpulkan dan diterbitkan sebagai SATU versi di akhir maraton, bukan satu versi per perbaikan. Karena workflow repo ini membump versi dan menerbitkan release pada setiap push ke `main`, commit perbaikan maraton ditahan secara lokal selama maraton berjalan dan di-push sekali di akhir maraton (satu push = satu bump = satu release). Versi kanonik aturan ini ada di `SOUL.md` repo memori (seksi aturan maraton, berlaku semua repo).
