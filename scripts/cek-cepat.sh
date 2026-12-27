#!/usr/bin/env bash
# Cek cepat pra-push tanpa toolchain Android (contek vaultwarden-host).
# Gagal cepat sebelum push agar hemat menit CI.
set -euo pipefail
# Semua path di bawah relatif akar repo (issue #2399): dulu
# pemanggilan dari subdirektori memberi vonis menyesatkan
# ("drawable hilang", pengecualian raw/*.pem tak cocok).
# Pindah ke akar dari lokasi skrip ini sendiri, bukan cwd
# pemanggil; gagal pindah = vonis bernama fail-closed.
AKAR=$(cd -- "$(dirname -- "${BASH_SOURCE[0]:-$0}")/.." && pwd) \
  || { echo "GAGAL: tak bisa menentukan akar repo dari lokasi cek-cepat.sh"; exit 1; }
cd -- "$AKAR" || { echo "GAGAL: tak bisa masuk akar repo $AKAR"; exit 1; }
gagal=0
if rg --version >/dev/null 2>&1; then ADA_RG=1; else ADA_RG=0; fi
# 1. Path vektor harus 0.x (lint InvalidVectorPath menggagalkan build).
# Direktori hilang WAJIB vonis (issue #726, kelas #687): tanpa cek ini
# rantai if/elif di bawah jatuh senyap ke cabang yang tak menemukan
# apa pun dan gerbang hijau tanpa menilai satu berkas pun.
if [ ! -d app/src/main/res/drawable ]; then
  echo "GAGAL: direktori app/src/main/res/drawable hilang — cek path vektor tak bisa berjalan"; gagal=1;
else
  # Status alat pindai dinilai eksplisit (issue #2400): dulu
  # kegagalan rg/grep di tengah pindai ditelan 2>/dev/null dan
  # keluaran kosong terbaca "bersih". Kini exit 0 = ada temuan,
  # 1 = bersih, >=2 = alat gagal -> vonis bernama fail-closed.
  status_pindai=0
  if [ "$ADA_RG" = 1 ] && rg --pcre2 -n '' app/src/main/res/drawable >/dev/null 2>&1; then
    hasil_pindai=$(rg -n --pcre2 '(?<![0-9])\.-?[0-9]' app/src/main/res/drawable 2>&1) || status_pindai=$?
  elif printf '\n' | grep -P '' >/dev/null 2>&1; then
    # Probe dukungan -P cukup dari stdin (issue #808).
    hasil_pindai=$(grep -R -n -P '(?<![0-9])\.-?[0-9]' app/src/main/res/drawable 2>&1) || status_pindai=$?
  else
    hasil_pindai=$(grep -R -E -n '(^|[^0-9])\.-?[0-9]' app/src/main/res/drawable 2>&1) || status_pindai=$?
  fi
  if [ "$status_pindai" -ge 2 ]; then
    echo "GAGAL: alat pindai path vektor gagal (exit $status_pindai): $hasil_pindai"; gagal=1;
  elif [ "$status_pindai" -eq 0 ]; then
    echo "GAGAL: path vektor tanpa nol depan (pakai 0.9 bukan .9)"; gagal=1;
  fi
fi
# 2. Jangan commit binary/APK/zip/secret ke repo. Pindai berkas TERLACAK
# (git ls-files), bukan index staged: versi lama (diff --cached) selalu
# kosong di CI sehingga cek ini no-op permanen di sana (issue #195).
# -z + tr: tanpa itu git mengutip nama non-ASCII menjadi oktal
# ("s\303\251cret.jks") sehingga pola ekstensi tak pernah cocok dan
# keystore bernama non-ASCII lolos gerbang ini (issue #312).
# Kegagalan ls-files wajib bernama (issue #663): dulu kegagalannya
# ditelan 2>/dev/null dan daftar kosong terbaca "tak ada berkas
# terlarang" — pindai ini no-op senyap di checkout rusak. Daftar
# ditulis ke berkas temp agar pemisah NUL dari -z utuh (variabel bash
# tak bisa menyimpan byte NUL).
# Kegagalan mktemp sendiri wajib bernama (issue #670): assignment polos
# di bawah set -e membunuh skrip seketika dengan pesan mentah mktemp
# dan tanpa satu pun cek berjalan.
# Kunci privat (issue #1711): `.pem`/`.key`/`.kdbx` dan berkas tanpa
# ekstensi `id_rsa`/`id_dsa`/`id_ecdsa`/`id_ed25519` ikut dilarang —
# kunci biner/DER tanpa header `-----BEGIN ... PRIVATE KEY-----`
# lolos backstop isi `secret_private_key` di security_audit.py.
# Pengecualian SATU-SATUNYA: `.pem` di `app/src/main/res/raw/` adalah
# trust anchor publik (root CA DigiCert/ISRG) yang memang terlacak;
# kunci privat berkedok `.pem` di sana tetap tertangkap backstop isi.
# Sufiks cadangan (issue #1792): stem sensitif diikuti .bak/.old/.tmp
# dsb. tetap berkas yang sama isinya — pola dulu menuntut ekstensi
# persis di akhir nama sehingga `id_rsa.old` / `rilis.jks.bak` lolos.
# kunci privat berkedok `.pem` di sana tetap tertangkap backstop isi.
# Perluasan (issue #1808): ekstensi `.der` (kunci/sertifikat DER —
# biner tanpa header, backstop isi buta padanya) ikut dilarang,
# sufiks cadangan boleh BERULANG (`id_rsa.bak.old` lolos dari pola
# satu-sufiks #1792), dan `keystore.properties` (stem keystore +
# .properties, format lazim password signing plaintext) tertangkap
# lewat cabang keystore.
# Sufiks tetangga (issue #2335): ekstensi sensitif diikuti digit/
# ~ /sufiks titik apa pun (jks2, jks.txt, jks~, pem.b64), .envrc
# bersufiks, id_rsa berawalan/berakhiran _backup, JSON kredensial,
# dan nama ber-spasi di tepi ikut tertangkap; id_rsa.pub dan
# verification-keyring.keys tetap lolos.
# Nama memuat keystore di posisi mana pun (issue #2334):
# prod.keystore.properties/release-keystore.properties/mykeystore/
# keystore2 sama sensitifnya dengan keystore.properties persis.
# Sufiks cadangan bernomor/bertanggal (issue #1832): rantai sufiks
# kini menerima angka penutup pada kata cadangan (`.bak2`, `.old2`)
# dan segmen numerik polos (`.2024`, `.1`), termasuk sesudah
# `keystore.properties` (`.properties.bak`) — nama-nama itu lolos
# dari rantai #1808 yang menuntut kata cadangan persis di ujung.
# Templat env (issue #2398): `.env.example`/`.env.sample`/
# `.env.template` persis (tanpa sufiks lain) adalah templat
# tanpa rahasia yang lazim di-commit — dikecualikan eksplisit
# di saringan kedua di bawah. `.env`, `.env.local`,
# `.env.example.bak`, `.env.examples` tetap tertangkap: yang
# dikecualikan hanya tiga nama templat persis itu.
# Ekstensi/nama kunci tetangga (issue #2795): .p8/.ppk/.pkcs12/
# .jceks/.bks (keystore biner tanpa header, kelas yang memotivasi
# .der), .asc/.gpg kunci PGP ter-armor, .kdb, .keytab, .ovpn,
# JSON kredensial berawalan (gcp-credentials.json,
# firebase-adminsdk-*.json, service_account garis bawah), dan
# kunci tanpa ekstensi ssh_key/deploy_key/private_key/signing_key
# (.pub publiknya tetap lolos, sejajar id_rsa.pub).
# Nama kredensial kanonis tetangga (issue #2854): unduhan OAuth
# Google client_secret*.json, secrets.*/secret.* konfigurasi,
# access_token.json, credentials telanjang/.aws/credentials,
# .git-credentials, .docker/config.json (auth registry),
# kubeconfig/.kube/config, auth.json persis, dan ekstensi kunci
# .pkcs8/.age — semuanya lolos lapisan nama ini sebelumnya.
# Nama rahasia gabungan/dotfile/ekstensi tetangga (issue #2942):
# stem panjang boleh menempel kata lain tanpa pemisah di posisi
# mana pun (mytoken, clientsecret, password123), dotfile apa pun
# (.token.txt, .secret, .credentials), tanpa ekstensi (htpasswd,
# pgpass, tfstate), dan ekstensi teks/konfigurasi tetangga
# (.md/.csv/.conf/.xml/.log). Stem pendek ambigu (auth/seed/pin/
# otp/jwt) wajib menempel di ujung stem (pin.txt, mypin.txt)
# agar spinner*.xml/author.md tak ikut tertangkap.
# Nama kredensial .txt/.htpasswd/.tfstate (issue #2926): stem
# kredensial (token/password/seed/mnemonic/apikey/session/
# cookie/oauth/auth/client_secret/service-account/wallet dsb.)
# berekstensi teks/konfigurasi apa pun, dotfile .htpasswd/
# .pgpass/.vault-token, dan state Terraform .tfstate/.tfvars
# (secret plaintext) ikut dilarang — backstop isi buta pada
# berkas biner/opak atau isi tak berpola secret.
# Stem direktori/ekstensi/arsip tetangga (issue #3013): stem
# sensitif sebagai nama DIREKTORI (secrets/prod.txt,
# private/key.txt) dulu lolos karena pola hanya menilai segmen
# nama berkas; ekstensi html/js/py/gambar/pdf/dokumen/media di
# belakang stem (password.html, seed.png, mnemonic.pdf) ikut
# dinilai; arsip non-zip (tar/tgz/gz/bz2/xz/7z/rar/zst) dan
# biner so/dll/dylib/exe/msi/dmg/iso dilarang sejajar zip;
# id_xmss/id_*_sk, shadow/htdigest, key.json/*-key.json, dan
# stem private/signing (private.txt) ikut tertangkap. Ekstensi
# kode sumber .kt/.java sengaja TIDAK ditambah: ShareToken.kt
# Stem direktori/arsip/nama tetangga (issue #3037): direktori
# vault/.aws/.ssh/.gnupg/certs/auth/seed/mnemonic/passwd/
# oauth/session/cookie/api-key/mysecrets/prod-secrets,
# arsip jar/war/ipa/deb/rpm/img/crx/whl/bin dan kawanannya
# (gradle-wrapper.jar warisan dikecualikan persis), dump
# sql/sqlite/db/mdb, sertifikat crt/cer, dan nama
# gshadow/privkey/recovery/bitwarden/logins/identity/
# sshkey/deploykey/rootkey/adminkey/env.txt/.my.cnf ikut
# dilarang -- lapisan nama satu-satunya untuk berkas opak.
# dan sejenisnya modul sah, bukan berkas rahasia.
tmp_terlacak=$(mktemp) || { echo "GAGAL: mktemp gagal membuat berkas temp (periksa TMPDIR) — pindai berkas terlarang tak bisa menilai (fail-closed)"; exit 1; }
if ! git ls-files -z > "$tmp_terlacak" 2>/dev/null; then
  echo "GAGAL: git ls-files gagal — pindai berkas terlarang tak bisa menilai (fail-closed)"; gagal=1;
elif tr '\0' '\n' < "$tmp_terlacak" | grep -E -i '\.(apk|aab|dex|zip|tar|tgz|gz|bz2|xz|7z|rar|zst|lz4|jar|war|ear|ipa|appx|msix|deb|rpm|pkg|img|vhd|vhdx|vmdk|qcow2|ova|ovf|wim|cab|arj|com|scr|crx|xpi|vsix|nupkg|gem|whl|flatpak|snap|appimage|bin|so|dll|dylib|exe|msi|dmg|iso|jks|keystore|truststore|p12|pfx|pem|key|kdbx|kdb|der|p8|ppk|pkcs12|jceks|bks|asc|gpg|keytab|ovpn|pkcs8|age|crt|cer|sqlite|sqlite3|db|mdb|sql)($|[0-9~][^/]*$|\.[^/]*$)|(^|/)[^/]*keystore[^/]*$|\.env($|\.)|(^|/)\.envrc($|\.)|(^|/)\.(netrc|npmrc|pypirc)($|\.)|(^|/)([^/]*[_-])?id_(rsa|dsa|ecdsa|ed25519|xmss|ecdsa-sk|ed25519-sk)($|[_-][^/]*$|\.(bak|old|tmp|backup|orig|save|swp|b64|txt|copy|temp|swo)[0-9]*$|\.[0-9]+$)|(^|/)[^/]*(ssh|deploy|private|signing|root|admin|priv|master|secret)[-_]?key($|[_-][^/]*$|\.[^/]*$)|(^|/)[^/]*(credentials|google-services|service[-_]account|firebase-adminsdk|client[-_]secrets?|(access|refresh|id)[-_]token)[^/]*\.json($|\.[^/]*$)|(^|/)secrets?\.(json|ya?ml|toml|ini|properties)($|\.[^/]*$)|(^|/)credentials($|\.[^/]*$)|(^|/)\.git-credentials($|\.[^/]*$)|(^|/)\.docker/config\.json($|\.[^/]*$)|(^|/)kubeconfig($|[_-][^/]*$|\.[^/]*$)|(^|/)\.kube/config($|\.[^/]*$)|(^|/)auth\.json($|\.[^/]*$)|(^|/)[^/]*(secrets?|tokens?|passwords?|passwd|passphrase|mnemonic|seedphrase|phrase|apikeys?|api[-_]?keys?|cookies?|session(id|s)?|oauth2?|client[-_]?secrets?|service[-_]?account|credentials?|wallet|htpasswd|pgpass|private[-_]?keys?|master[-_]?keys?|secret[-_]?keys?|bearer|vault[-_]?token|access[-_]?keys?|private|signing|gshadow|privkey|recovery|bitwarden|lastpass|logins|keepass|identity)[^/]*\.(txt|json|ya?ml|toml|ini|properties|dat|md|csv|conf|config|xml|log|env|bak|old|tmp|backup|orig|save|swp|swo|b64|copy|temp|text|list|dump|sql|db|sqlite|bin|raw|html|htm|js|mjs|cjs|py|png|jpe?g|gif|webp|bmp|svg|pdf|rtf|docx?|xlsx?|pptx?|odt|ods|mp[34]|wav|ogg|webm|mov|avi|mkv)($|\.[^/]*$)|(^|/)[^/]*\.(secrets?|tokens?|passwords?|passwd|passphrase|mnemonic|seedphrase|phrase|apikeys?|api[-_]?keys?|cookies?|session(id|s)?|oauth2?|client[-_]?secrets?|service[-_]?account|credentials?|wallet|htpasswd|pgpass|private[-_]?keys?|master[-_]?keys?|secret[-_]?keys?|bearer|vault[-_]?token|access[-_]?keys?|private|signing|seed|mnemonic|gshadow|privkey|recovery|bitwarden|lastpass|logins|keepass|identity)($|\.[^/]*$)|(^|/)\.?[^/.]*(secrets?|tokens?|passwords?|passwd|passphrase|mnemonic|seedphrase|phrase|apikeys?|api[-_]?keys?|cookies?|session(id|s)?|oauth2?|client[-_]?secrets?|service[-_]?account|credentials?|wallet|htpasswd|pgpass|private[-_]?keys?|master[-_]?keys?|secret[-_]?keys?|bearer|vault[-_]?token|access[-_]?keys?|private|signing|gshadow|privkey|recovery|bitwarden|lastpass|logins|keepass|identity)[^/.]*$|(^|/)[^/]*(auth|seed|pin|otp|jwt)([0-9]+|[_-][^/]*)?\.(txt|json|ya?ml|toml|ini|properties|dat|md|csv|conf|config|xml|log|env|bak|old|tmp|backup|orig|save|swp|swo|b64|copy|temp|text|list|dump|sql|db|sqlite|bin|raw|html|htm|js|mjs|cjs|py|png|jpe?g|gif|webp|bmp|svg|pdf|rtf|docx?|xlsx?|pptx?|odt|ods|mp[34]|wav|ogg|webm|mov|avi|mkv)($|\.[^/]*$)|(^|/)\.?[^/.]*(auth|seed|pin|otp|jwt)([0-9]*|[_-][^/.]*)?$|(^|/)[^/]*(tfstate|tfvars)[^/]*$|(^|/)\.?[^/]*state[0-9]*\.json($|\.[^/]*$)|\.(tfstate|tfvars)($|\.[^/]*$)|(^|/)[^/]*(secrets?|credentials?|passwords?|mnemonic|passphrase)[^/]*/|(^|/)([^/]*[-_.])?(vault|auth|seed|passwd|oauth|session|cookies?|api[-_]?keys?|certs?|private|tokens?|wallet|keys?|signing)([-_.][^/]*|[0-9]*)?/|(^|/)\.(aws|ssh|gnupg|kube|docker)/|(^|/)\.?env\.(txt|json|ya?ml|toml|ini|properties|dat|md|csv|conf|config|xml|log|bak|old|tmp|b64)($|\.[^/]*$)|(^|/)\.?my\.cnf($|\.[^/]*$)|(^|/)\.?(g?shadow|htdigest)([0-9]*|[_-][^/]*$|\.[^/]*$)|(^|/)(key|[^/]*[-_]key)\.(json|txt|ya?ml|toml|ini|properties|dat|xml|conf|env|bak|old|tmp|b64)($|\.[^/]*$)|(^|/) [^/]*$| $' | grep -E -v -i '^app/src/main/res/raw/[^/]*\.pem$|^gradle/wrapper/gradle-wrapper\.jar$|(^|/)\.env\.(example|sample|template)$|(^|/)[^/]*(ssh|deploy|private|signing)[_-]key\.pub$' | grep -q .; then
  echo "GAGAL: binary/APK/zip/secret terlacak di repo (jks|keystore|p12|pfx|pem|key|kdbx|der|p8|ppk|pkcs12|jceks|bks|asc|gpg|kdb|id_rsa|ssh_key|.env|.envrc dilarang)"; gagal=1;
fi
rm -f "$tmp_terlacak"
# 3. Struktur heading README Indonesia vs Inggris wajib sinkron.
# Delegasikan ke guard Python yang otoritatif (issue #541): hitungan
# grep mentah di sini dulu ikut menghitung baris contoh di dalam blok
# berpagar, sehingga vonisnya berlawanan dengan check_readme_sync.py
# (yang sudah sadar pagar, #527/#534) atas dokumen yang sah.
# Keluaran skrip DITAMPILKAN (issue #613): menelannya ke /dev/null
# membuat setiap kegagalan — termasuk README non-UTF-8 — terlabeli
# 'struktur heading tidak sinkron' yang belum tentu penyebabnya.
if ! python3 scripts/check_readme_sync.py; then
  echo "GAGAL: check_readme_sync.py (penyebab pada pesan di atas)"; gagal=1;
fi
# 4. Remote web: sumber readable wajib ada + extract.js wajib readable.
if [ ! -f remote.src.html ]; then echo "GAGAL: remote.src.html hilang"; gagal=1; fi
if [ ! -f app/src/main/assets/remote.html ]; then echo "GAGAL: app/src/main/assets/remote.html hilang"; gagal=1; fi
ex="app/src/main/assets/extract.js"
if [ -f "$ex" ]; then
  lines=$(wc -l < "$ex" | tr -d ' ')
  if [ "${lines:-0}" -lt 5 ]; then echo "GAGAL: $ex tampak di-minify satu baris (pemicu Wacatac)"; gagal=1; fi
  # Kepadatan baris (issue #3026): hitungan baris saja lolos oleh
  # minifikasi 5-20 baris raksasa. Berkas readable saat ini 180
  # baris, maks 122 char, rata-rata 51 char; ambang maks 1000 /
  # rata-rata 200 memberi margin besar tanpa menerima blob.
  stats=$(awk '{ s += length; if (length > m) m = length } END { if (NR) printf "%d %d", m, s / NR }' "$ex") || stats=""
  maxlen=${stats%% *}; avglen=${stats##* }
  # Rata-rata seluruh baris bisa diencerkan padding komentar
  # (issue #3071): blob 11 baris 900 char + 60 baris komentar
  # lolos maks+rata-rata lama. Yang dinilai kini baris KODE saja
  # (bukan kosong/komentar): rata-rata dan median > 200 atau
  # persentil-90 > 300 adalah blob ter-minify, berapa pun
  # padding komentarnya. Warisan: rata-rata kode 43, median 39,
  # p90 75.
  kode_stats=$(awk '{ t = $0; sub(/^[ \t]+/, "", t); if (t == "" || t ~ /^\/\// || t ~ /^\/\*/ || t ~ /^\*/) next; print length }' "$ex" | sort -n | awk '{ a[NR] = $1; s += $1 } END { if (NR) printf "%d %d %d", s / NR, a[int((NR + 1) / 2)], a[int(NR * 0.9 + 0.5)] }') || kode_stats=""
  kode_avg=${kode_stats%% *}; kode_sisa=${kode_stats#* }
  kode_med=${kode_sisa%% *}; kode_p90=${kode_sisa##* }
  if [ -z "$stats" ] || [ -z "$kode_stats" ] || [ "${maxlen:-0}" -gt 1000 ] || [ "${avglen:-0}" -gt 200 ] || [ "${kode_avg:-0}" -gt 200 ] || [ "${kode_med:-0}" -gt 200 ] || [ "${kode_p90:-0}" -gt 300 ]; then
    echo "GAGAL: $ex tampak di-minify (baris maks ${maxlen:-?} char, rata-rata ${avglen:-?} char, kode rata-rata ${kode_avg:-?}/median ${kode_med:-?}/p90 ${kode_p90:-?} char; pemicu Wacatac) — wajib readable"; gagal=1;
  fi
else
  echo "GAGAL: $ex hilang"; gagal=1;
fi
# 5. fmtDate wajib TEPAT SATU definisi di remote.src.html (issue #725):
# nol definisi sama mematikannya dengan ganda (hoisting menimpa), dan
# jumlah dihitung per KEMUNCULAN (grep -o), bukan per baris — dua
# definisi sebaris dulu terbaca n=1 oleh grep -c. `|| true` WAJIB
# (issue #730): grep tanpa hasil keluar 1, dan di bawah set -euo
# pipefail status itu membunuh assignment sebelum baris GAGAL di
# bawah tercetak — gerbang gagal dalam diam persis pada kasus nol.
# Pola definisi `function` wajib berbatas kata (\b, issue #757, pola
# yang sama seperti verifikasi-path): tanpa itu ganti nama definisi
# menjadi fmtDateMati tetap terhitung 1 dan lolos dari lapisan ini.
# Bentuk yang dihitung (issue #1710): `var` dan penugasan telanjang
# (`fmtDate = ms => ...`) dulu tak dikenal — dua definisi lolos
# sebagai "tepat 1". `[^=]` sesudah `=` mengecualikan `==`/`===`.
# Hitungan kini lewat tools/kupas_js_html.py (issue #1994): pengupas
# yang sama dengan tools/verifikasi-path.py — string/komentar/literal
# regex dikupas dulu (sadar <script>, template ${} tetap kode; regex
# dibedakan dari pembagian lewat token sebelumnya, issue #2047), baru
# escape unicode pada identifier dinormalkan (issue #1787: `fmtDat\u0065`; bentuk
# kurung ES6 `\u{...}` ikut dinormalkan, issue #1817), lalu pola
# definisi dihitung. Tanpa kupas, sebutan di string/komentar/regex
# (`// fmtDate = ms => ...`, `"fmtDate = 5"`, `/fmtDate = 5/`) ikut
# terhitung dan gerbang gagal palsu "terdefinisi 2x". Satu sumber hitung,
# bukan dua salinan: salinan kedua bisa selip lagi pada suntingan berikutnya.
if [ -f remote.src.html ]; then
  n=$(python3 tools/kupas_js_html.py remote.src.html || true)
  if [ "${n:-0}" -ne 1 ]; then echo "GAGAL: fmtDate terdefinisi $n kali di remote.src.html (wajib tepat 1)"; gagal=1; fi
fi
exit $gagal
