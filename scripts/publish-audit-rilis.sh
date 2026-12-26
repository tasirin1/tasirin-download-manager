#!/usr/bin/env bash
# Publish & audit rilis — isi langkah "Publish & audit rilis" di
# .github/workflows/build.yml, dipindah ke berkas ini (issue #2260).
#
# Alasan dipindah: GitHub menolak build.yml sebagai "Invalid workflow
# file ... Exceeded max expression length 21000" karena skrip run:
# langkah itu mencapai 23.165 karakter — nilai run: dinilai GitHub
# sebagai satu ekspresi templat dengan batas 21.000 karakter. Di
# berkas terpisah batas itu tidak berlaku.
#
# Kontrak lingkungan (diisi langkah pemanggil di build.yml):
#   GH_TOKEN        token untuk gh CLI
#   GH_EVENT_BEFORE github.event.before (kosong pada workflow_dispatch)
#   GH_REPOSITORY   github.repository (owner/repo)
#   GH_RUN_NUMBER   github.run_number
#   GH_SHA          github.sha (commit yang dibangun/diaudit, #2944)
#   VER_NAME/VER_CODE dari langkah "Siapkan nomor versi" (GITHUB_ENV)
#   MAX_APK_BYTES   batas ukuran APK audit (env workflow build.yml)
#   GITHUB_STEP_SUMMARY berkas ringkasan langkah (bawaan runner)
#
# set -eo pipefail menyamai shell bawaan langkah run: GitHub Actions
# (bash --noprofile --norc -eo pipefail) yang selama ini menjalankan
# skrip ini — semantik kegagalannya tidak berubah.
set -eo pipefail

# Validasi kontrak env SEBELUM mutasi apa pun (issue #2331):
# MAX_APK_BYTES kosong dulu meledak di jq audit SESUDAH draft
# dibuat (rollback menghapus draft+tag segar, pesan menuduh
# aset); GITHUB_STEP_SUMMARY kosong membunuh skrip SESUDAH
# rilis live. Semua env wajib dinilai di sini, bernama.
for NAMA_ENV in GH_TOKEN GH_REPOSITORY GH_RUN_NUMBER GH_SHA VER_NAME VER_CODE MAX_APK_BYTES GITHUB_STEP_SUMMARY; do
  eval "NILAI_ENV=\${$NAMA_ENV:-}"
  if [ -z "$NILAI_ENV" ]; then
    echo "::error::Env wajib $NAMA_ENV kosong - rilis dibatalkan sebelum mutasi apa pun (issue #2331)."
    exit 1
  fi
done
case "$MAX_APK_BYTES" in
  *[!0-9]*)
    echo "::error::MAX_APK_BYTES bukan angka murni: $MAX_APK_BYTES - rilis dibatalkan (issue #2331)."
    exit 1
    ;;
esac
# GH_RUN_NUMBER kosong/bukan angka (issue #2332): perbandingan
# -lt di bawah keluar 2 di dalam if dan terbaca false, sehingga
# re-run lama menobatkan dirinya --latest.
case "$GH_RUN_NUMBER" in
  *[!0-9]*)
    echo "::error::GH_RUN_NUMBER bukan angka murni: $GH_RUN_NUMBER - rilis dibatalkan (issue #2332)."
    exit 1
    ;;
esac
# GH_SHA wajib SHA commit penuh (issue #2944): tag rilis segar
# diikat ke commit yang dibangun lewat --target di bawah;
# nilai kosong/nama branch akan mengembalikan default branch
# yang bisa sudah bergerak sesudah build.
case "$GH_SHA" in
  *[!0-9a-f]*)
    echo "::error::GH_SHA bukan SHA heksadesimal: $GH_SHA - rilis dibatalkan (issue #2944)."
    exit 1
    ;;
esac
if [ "${#GH_SHA}" -ne 40 ]; then
  echo "::error::GH_SHA bukan SHA commit penuh 40 karakter: $GH_SHA - rilis dibatalkan (issue #2944)."
  exit 1
fi
case "$VER_CODE" in
  *[!0-9]*)
    echo "::error::VER_CODE bukan angka murni: $VER_CODE - rilis dibatalkan (issue #2331)."
    exit 1
    ;;
esac
# Saringan nilai bacaan gh (issue #2944): `gh api` yang gagal
# (mis. 404 tag draft segar yang belum dibuat GitHub sebelum
# titik terbit) mencetak JSON error ke STDOUT walau exit
# nonzero, sehingga pola $(... || true) menangkap JSON itu
# sebagai "nilai" dan penjaga [ -n ... ] memvonisnya sebagai
# tag yang menunjuk commit lain. Nilai bacaan hanya diterima
# bila bentuknya sah; selain itu kosong (tak terbaca) dan
# vonis jatuh ke jalur tak-terbaca yang sudah ada — tag yang
# benar-benar ada berbentuk SHA sah tetap dinilai ketat.
saring_sha() {
  case "$1" in
    *[!0-9a-f]*|"") ;;
    *) [ "${#1}" -eq 40 ] && printf '%s' "$1" ;;
  esac
  return 0
}
saring_tipe_tag() {
  case "$1" in
    commit|tag) printf '%s' "$1" ;;
  esac
  return 0
}
saring_tag() {
  case "$1" in
    *[!A-Za-z0-9.+/_-]*|"") ;;
    *) printf '%s' "$1" ;;
  esac
  return 0
}
saring_daftar_tag() {
  # Spasi pemisah ", " sah, jadi periksa ulang tanpa spasi.
  case "${1// /}" in
    *[!A-Za-z0-9.+/_,-]*|"") ;;
    *) printf '%s' "$1" ;;
  esac
  return 0
}
saring_bool() {
  case "$1" in
    true|false) printf '%s' "$1" ;;
  esac
  return 0
}
saring_angka() {
  case "$1" in
    *[!0-9]*|"") ;;
    *) printf '%s' "$1" ;;
  esac
  return 0
}

VER="$VER_NAME"
CODE="$VER_CODE"
OUT="tasirin-download-manager-v${VER}.apk"
# (issue #1720) Cek secret signing TIDAK lagi di sini: gerbang
# ketiadaan APK ada di langkah "Pastikan APK release tersedia"
# di atas (gagal dengan pesan yang sama seperti dulu).
# (issue #1911) Verifikasi ulang integritas artefak sesudah
# transit antar-job, SEBELUM upload: SHA-256 APK yang diunduh
# harus sama dengan yang dicatat job build di integrity.txt,
# dan fingerprint sertifikatnya harus sama dengan kunci resmi
# yang di-hardcode di sini — manifest ikut transit bersama
# artefak sehingga ia hanya jangkar isi, bukan jangkar
# penanda tangan; jangkar penanda tangan adalah konstanta ini.
# Artefak yang berubah di transit digagalkan (::error:: +
# exit 1), bukan diterbitkan.
MANIFEST="publish-pkg/integrity.txt"
EXPECT="c2785a618082683755eeae867e0a2e01f450b1fd448859d1ec21cf854c5713d1"
[ -f "$MANIFEST" ] || { echo "::error::Manifest integritas publish-pkg/integrity.txt tidak ada - rilis dibatalkan."; exit 1; }
EXPECT_SHA=$(awk '$1 == "sha256" {print $2}' "$MANIFEST")
[ -n "$EXPECT_SHA" ] || { echo "::error::Manifest integritas tanpa entri sha256 - rilis dibatalkan."; exit 1; }
ACTUAL_SHA=$(sha256sum publish-pkg/app-release.apk 2>/dev/null | awk '{print $1}') \
  || { echo "::error::sha256sum gagal membaca publish-pkg/app-release.apk (APK transit hilang/rusak?) - rilis dibatalkan."; exit 1; }
[ "$ACTUAL_SHA" = "$EXPECT_SHA" ] || { echo "::error::SHA-256 APK transit tidak cocok dengan manifest build (expected $EXPECT_SHA, got ${ACTUAL_SHA:-<tidak terbaca>}) - rilis dibatalkan."; exit 1; }
ACTUAL_FP=$(keytool -printcert -jarfile publish-pkg/app-release.apk 2>/dev/null | awk '/^[[:space:]]*SHA256:/ {gsub(":", "", $2); print tolower($2)}' | head -1) \
  || { echo "::error::keytool gagal membaca sertifikat publish-pkg/app-release.apk - rilis dibatalkan."; exit 1; }
[ -n "$ACTUAL_FP" ] && [ "$ACTUAL_FP" = "$EXPECT" ] || { echo "::error::Fingerprint sertifikat APK transit bukan kunci resmi (expected $EXPECT, got ${ACTUAL_FP:-<tidak terbaca>}) - rilis dibatalkan."; exit 1; }
echo "Integritas artefak transit terverifikasi: sha256=$ACTUAL_SHA fingerprint=$ACTUAL_FP"
cp publish-pkg/app-release.apk "$OUT"
NOTES=""
# Catatan rilis = entri CHANGELOG yang ditambah push ini saja (maks 15
# baris), bukan seluruh seksi [Unreleased] yang menumpuk. Push tanpa
# entri baru (mis. chore metadata) memakai teks generik.
BASE="$GH_EVENT_BEFORE"
if [ -z "$BASE" ] || [ "$BASE" = "0000000000000000000000000000000000000000" ]; then
  # workflow_dispatch tak punya event.before (issue #1843):
  # basis cadangan = tag rilis terakhir yang terjangkau dari
  # HEAD, agar catatan rilis dispatch tetap berasal dari
  # entri CHANGELOG sesudah rilis sebelumnya, bukan teks
  # generik. Checkout fetch-depth 0 sudah menarik semua tag;
  # fetch ulang di sini hanya pengaman dan kegagalannya tak
  # membunuh langkah (|| true, pola #786) — tag tak ketemu
  # berarti BASE kosong dan teks generik dipakai seperti dulu.
  git fetch --tags --quiet 2>/dev/null || true
  BASE=$(git describe --tags --abbrev=0 --match 'v*' 2>/dev/null || true)
fi
if [ -n "$BASE" ] && [ "$BASE" != "0000000000000000000000000000000000000000" ]; then
  # || true WAJIB (issue #786): run: memakai bash -eo pipefail —
  # grep yang tak menemukan bullet (push sah tanpa entri baru)
  # atau git diff yang gagal membuat pipa berstatus 1 dan
  # set -e membunuh langkah ini sebelum teks generik tercapai.
  NOTES=$(git diff "$BASE" HEAD -- CHANGELOG.md 2>/dev/null | grep -E '^\+- ' | sed 's/^+//' | head -n 15 || true)
fi
if [ -z "$NOTES" ]; then
  NOTES="APK rilis terbaru (build ${CODE}), ditandatangani dengan kunci release resmi (bukan debug). Unduh lalu pasang di HP/TV box."
fi
# --latest hanya bila nomor build ini >= latest saat ini: re-run
# manual run lama tidak boleh menurunkan rilis yang lebih baru
# menjadi sekadar riwayat (issue #153).
LATEST_ARGS="--latest"
# Stderr ditangkap terpisah (issue #2395): 404 dari releases/latest
# adalah jawaban SAH untuk repo yang belum punya rilis terbit
# (rilis pertama / semua masih draft) dan harus dibedakan dari
# kegagalan API lain yang tetap fail-closed (#1910).
LATEST_ERR=$(mktemp)
if CURRENT_LATEST=$(gh api repos/$GH_REPOSITORY/releases/latest --jq '.tag_name' 2>"$LATEST_ERR"); then
  :
elif grep -qE 'HTTP 404|Not Found' "$LATEST_ERR"; then
  CURRENT_LATEST=""
  echo "Belum ada rilis latest (404) - rilis ini menjadi rilis pertama/latest."
else
  echo "::error::Gagal membaca rilis latest saat ini - rilis dibatalkan. ($(head -c 300 "$LATEST_ERR" | tr '\n' ' '))"
  rm -f "$LATEST_ERR"
  exit 1
fi
rm -f "$LATEST_ERR"
if [ -n "$CURRENT_LATEST" ]; then
  # Bandingkan versi latest vs versi ini sebagai (mayor, nomor
  # lari ekuivalen) — issue #2397: uraian lama membuang mayor,
  # sehingga latest v2.0.5 terpetakan nomor 5 dan re-run lama
  # bisa menimpanya dengan --latest; tag dua komponen v1.2
  # terpetakan 2002. Kini: mayor lebih besar = lebih baru apa
  # pun minor/patch-nya; mayor sama memakai minor*1000+patch
  # (tag lama v1.0.<n> dengan n>999 tetap terpetakan benar).
  # Format tak persis tiga komponen numerik = tak dikenal:
  # jangan rebut --latest (peringatan, bukan tebakan angka).
  # Paksa basis-10 (10#) agar nol di depan tak jadi oktal (#354).
  urai_versi() {
    case "$1" in
      *[!0-9.]*|.*|*.|*..*) return 1 ;;
    esac
    _sisa="$1"; _mayor="${_sisa%%.*}"; _sisa="${_sisa#*.}"
    case "$_sisa" in *.*) ;; *) return 1 ;; esac
    _minor="${_sisa%%.*}"; _patch="${_sisa#*.}"
    case "$_patch" in *.*|"") return 1 ;; esac
    [ -n "$_mayor" ] && [ -n "$_minor" ] || return 1
    echo "$((10#$_mayor)) $((10#$_minor * 1000 + 10#$_patch))"
  }
  if ! VER_KUNCI=$(urai_versi "$VER"); then
    echo "::error::VER_NAME bukan skema x.y.z numerik: $VER - rilis dibatalkan."
    exit 1
  fi
  if CUR_KUNCI=$(urai_versi "${CURRENT_LATEST#v}"); then
    VER_MAYOR="${VER_KUNCI%% *}"; VER_NUM="${VER_KUNCI##* }"
    CUR_MAYOR="${CUR_KUNCI%% *}"; CUR_NUM="${CUR_KUNCI##* }"
    if [ "$CUR_MAYOR" -gt "$VER_MAYOR" ] || \
       { [ "$CUR_MAYOR" -eq "$VER_MAYOR" ] && [ "$CUR_NUM" -gt "$VER_NUM" ]; }; then
      LATEST_ARGS=""
      echo "Latest saat ini ($CURRENT_LATEST) lebih baru dari v$VER - rilis dibuat TANPA --latest."
    fi
  else
    LATEST_ARGS=""
    echo "::warning::Tag latest $CURRENT_LATEST bukan skema x.y.z numerik - rilis dibuat TANPA --latest agar tak menurunkannya."
  fi
fi
# CURRENT_LATEST kosong di sini hanya dari jalur 404 di atas
# (issue #2395): tak ada latest yang bisa diturunkan, jadi
# --latest dipertahankan. Kegagalan API non-404 sudah exit 1
# sebelum titik ini (fail-closed #1910 tetap berlaku).
# Lampirkan mapping.txt (deobfuscation R8) bila ada — tidak masuk APK.
MAPPING_ARGS=""
# (issue #2050) Hash lokal mapping.txt dicatat sebelum upload
# sebagai pembanding audit pasca-publish (integrity.txt hanya
# mencatat hash APK).
MAPPING_SHA=""
if [ -f publish-pkg/mapping.txt ]; then
  MAPPING_ARGS="publish-pkg/mapping.txt"
  MAPPING_SHA=$(sha256sum publish-pkg/mapping.txt | awk '{print $1}')
fi
# Tag unik per build (v<VER_NAME>) -- rilis lama dipertahankan
# sebagai riwayat. Upsert TANPA delete (issue #589): pasangan
# delete->create warisan #355 tetap menyisakan jendela yang
# bisa dimakan pembatalan run oleh push baru (concurrency
# cancel-in-progress) di antara keduanya — rilis versi ini
# hilang permanen tanpa pengganti. Kini (issue #2107):
# rilis dibuat/dikembalikan sebagai DRAFT dulu, aset
# diunggah, diaudit lengkap (judul, aset, hash SHA-256),
# dan BARU diterbitkan lewat satu titik terbit di bawah —
# yang belum ada dibuat sebagai draft, yang sudah ada
# (job rerun) dikembalikan ke draft lalu diunggahi ulang
# asetnya (--clobber); judul/catatan/latest disegarkan
# saat menerbitkan, bukan sebelumnya. Bila run gagal/batal
# sesudah penurunan itu, rilis yang sebelumnya live
# dipulihkan (issue #2155) — bukan tertinggal draft.
# Tak ada operasi destruktif atas rilis itu sendiri. Koreksi
# cakupan (issue #855): pembatalan di tengah langkah ini bisa
# meninggalkan rilis versi run ITU sebagai draft (tanpa atau
# dengan aset yang belum diaudit), dan push
# berikutnya (nomor lari baru -> versi baru) TIDAK pernah
# memperbaikinya — klaim "diperbaiki run berikutnya" hanya
# benar untuk re-run run yang sama. Karena itu audit di bawah
# turut meneriaki rilis sebelumnya yang tanpa aset. Bendera
# --latest untuk edit hanya diteruskan
# bila memang dimaksudkan: mengosongkannya berarti latest
# tak berubah, yang tepat untuk rerun.
# (issue #1986, diperluas #2051) Satu pintu kegagalan publish:
# rilis yang gagal dibuat, diunggah, atau diaudit TIDAK lagi
# dibiarkan terbit. Bila rilis ini dibuat segar oleh run ini,
# hapus rilis + tag-nya (rollback) agar tak ada rilis
# setengah-sehat yang live; bila ia sudah ada sebelum run ini
# (jalur re-run), JANGAN hapus — rilis itu milik run
# sebelumnya (#589).
# (issue #2155) Bila rilis yang sudah ada itu sebelumnya
# LIVE, kegagalan sesudah penurunan ke draft HARUS
# mengembalikannya ke live: tanpa itu re-run yang gagal
# audit / dibatalkan meninggalkan rilis live sebagai draft
# dan tautan unduhnya mati sampai diterbitkan manual.
# Pengembalian ini sadar menukar risiko: aset yang sudah
# ditimpa --clobber ikut terbit lagi — tetapi aset itu
# dibangun run ini dan SHA-nya sudah terverifikasi
# pra-upload, dan alasan gagal audit dicetak sebagai error
# di atas, jadi pemilik tahu untuk re-run ulang; yang
# dipulihkan adalah ketersediaan, bukan vonis sehat.
# Rilis yang sebelumnya sudah draft TIDAK dipulihkan (ia
# tak pernah live; menerbitkannya berarti meloloskan aset
# yang belum diaudit, persis yang dicegah #2107).
# Penghapusan yang gagal pun hanya dicatat: vonis tetap
# gagal (exit 1). Definisi ini HARUS di atas blok publish:
# dulu fungsi baru didefinisikan sesudah perintah publish,
# sehingga kegagalan upload/edit/create mematikan langkah
# lewat bash -eo pipefail sebelum rollback terjangkau dan
# rilis tertinggal tanpa APK.
BARU_DIBUAT="false"
RILIS_LIVE_SEBELUMNYA="false"
DITERBITKAN="false"
DIPULIHKAN="false"
pulihkan_rilis_live() {
  if [ "${RILIS_LIVE_SEBELUMNYA:-false}" = "true" ] \
    && [ "${DITERBITKAN:-false}" != "true" ] \
    && [ "${DIPULIHKAN:-false}" != "true" ]; then
    if gh release edit "v${VER}" --draft=false; then
      DIPULIHKAN="true"
      echo "Rilis v${VER} yang sebelumnya live dipulihkan (terbit lagi) — audit ulang lewat re-run."
    else
      echo "::warning::Gagal memulihkan rilis v${VER} ke live — terbitkan manual (saat ini draft)."
    fi
  fi
}
# (issue #2155) Jaring pengaman pembatalan: trap EXIT
# berjalan di semua jalan keluar langkah ini, trap TERM
# saat run dibatalkan (push baru / batal manual) — keduanya
# memulihkan rilis yang sebelumnya live bila langkah ini
# mati sesudah penurunan ke draft dan sebelum titik terbit.
# Penjaga di pulihkan_rilis_live membuatnya no-op di jalan
# sukses (DITERBITKAN) dan di rilis segar/draft. Batas yang
# disadari: pembunuhan paksa (SIGKILL / runner mati) tak
# memberi kesempatan trap berjalan — rilis itu tetap draft
# dan diteriaki cek yatim di bawah.
trap 'pulihkan_rilis_live' EXIT
trap 'pulihkan_rilis_live; exit 143' TERM
gagal_audit() {
  echo "::error::$1"
  # (issue #2196) Sesudah titik terbit (DITERBITKAN=true),
  # rilis sudah lolos seluruh audit dan sudah terbit — gagal
  # apa pun sesudah ini (mis. cek latest gagal baca) hanya
  # boleh menggagalkan job, TIDAK BOLEH menghapus rilis atau
  # menurunkannya jadi draft. Sebelum titik terbit perilaku
  # lama tetap berlaku (hapus rilis segar yang belum terbit).
  if [ "${DITERBITKAN:-false}" = "true" ]; then
    echo "Rilis v${VER} sudah terbit - tidak dihapus/diturunkan; kegagalan ini hanya menggagalkan job."
    exit 1
  fi
  if [ "${BARU_DIBUAT:-false}" = "true" ]; then
    echo "Gagal - rollback: hapus rilis v${VER} buatan run ini..."
    gh release delete "v${VER}" --yes --cleanup-tag \
      && echo "Rollback selesai: rilis v${VER} + tag dihapus." \
      || echo "::warning::Rollback GAGAL: rilis v${VER} masih terbit - hapus manual."
  elif [ "${RILIS_LIVE_SEBELUMNYA:-false}" = "true" ]; then
    pulihkan_rilis_live
  else
    echo "::warning::Rilis v${VER} sudah ada sebelum run ini - tidak di-rollback otomatis, hapus/perbaiki manual."
  fi
  exit 1
}

# (issue #2051) Cek keberadaan tahan-transien: `gh release
# view` sekali yang gagal sesaat (API berkedip) padahal rilis
# sudah ada akan menjatuhkan run ke jalur create, dan create
# yang gagal "already exists" kini masuk gagal_audit — dengan
# BARU_DIBUAT=true rollback akan menghapus rilis milik run
# sebelumnya (#589). Tiga percobaan berjeda 10 detik (pola
# yang sama dengan bacaan audit di bawah) menyerap gangguan
# sesaat; 404 berarti rilis memang belum ada, langsung jatuh
# ke jalur create tanpa menunggu.
RILIS_ADA="false"
RILIS_BELUM_ADA="false"
for PERCOBAAN in 1 2 3; do
  if VIEW_OUT=$(gh release view "v${VER}" --json isDraft --jq '.isDraft' 2>&1); then
    RILIS_ADA="true"
    # (issue #2155) Status live dicatat SEBELUM penurunan
    # ke draft: `isDraft=false` berarti rilis ini sedang
    # live dan wajib dipulihkan bila run ini gagal/batal
    # sesudahnya. Bacaan yang gagal (VIEW_OUT bukan
    # true/false) jatuh ke "bukan live" — fail-closed ke
    # arah tak-menerbitkan: draft yang diterbitkan tanpa
    # audit lebih buruk daripada live yang tertinggal draft.
    [ "$VIEW_OUT" = "false" ] && RILIS_LIVE_SEBELUMNYA="true"
    break
  fi
  VIEW_ERR="$VIEW_OUT"
  case "$VIEW_ERR" in
    *404*|*"release not found"*)
      # Rilis memang belum ada — bukan gangguan transien.
      # gh CLI menulis "release not found" tanpa angka 404;
      # pola 404 saja tak pernah cocok dan dulu tertutup
      # jalur jatuh-ke-create (issue #2264).
      RILIS_BELUM_ADA="true"
      break
      ;;
    *)
      echo "Cek rilis v${VER} gagal (percobaan $PERCOBAAN/3)."
      [ "$PERCOBAAN" -lt 3 ] && sleep 10
      ;;
  esac
done
# (issue #2264) Keadaan tak-diketahui (3x gagal non-404) BUKAN
# "belum ada": jatuh ke create lalu gagal "already exists"
# membuat rollback menghapus rilis lama yang live + tag.
# Hanya 404 yang boleh ke jalur create; selain itu abort
# fail-closed tanpa create/delete apa pun.
if [ "$RILIS_ADA" != "true" ] && [ "$RILIS_BELUM_ADA" != "true" ]; then
  echo "::error::Cek keberadaan rilis v${VER} gagal 3x tanpa 404 - keadaan tak diketahui, abort tanpa create/rollback."
  exit 1
fi
if [ "$RILIS_ADA" = "true" ]; then
  # (issue #1986) Rilis sudah ada sebelum run ini (jalur
  # re-run): gagal audit di bawah TIDAK boleh menghapusnya —
  # ia milik run sebelumnya (#589).
  BARU_DIBUAT="false"
  # (issue #2107) Kembalikan dulu ke DRAFT sebelum aset
  # ditimpa: rilis yang sudah terbit bila di-upload ulang
  # --clobber selagi live lalu run dibatalkan sebelum audit
  # meninggalkan aset live yang belum diaudit ulang — jendela
  # yang sama seperti jalur create. Sebagai draft, gagal
  # audit di bawah / pembatalan (trap TERM/EXIT, issue
  # #2155) memulihkan rilis yang sebelumnya live; hanya
  # pembunuhan paksa (SIGKILL / runner mati) yang masih
  # bisa meninggalkannya draft, dan itu diteriaki cek yatim
  # (#870). Penerbitan ulang menunggu audit lolos di bawah.
  # Untuk draft sisa run lama ini no-op.
  # Judul/catatan disegarkan SAAT kembali ke draft (issue
  # #2418): audit judul di bawah mendahului titik terbit yang
  # menyegarkan judul, jadi draft/rilis lama berjudul
  # menyimpang tak pernah bisa sembuh lewat re-run. Edit ini
  # tetap draft — tak menerbitkan apa pun sebelum audit.
  gh release edit "v${VER}" --draft \
    --title "Tasirin Download Manager v${VER} (build ${CODE})" \
    --notes "$NOTES" \
    || gagal_audit "Kembalikan rilis v${VER} ke draft gagal."
  gh release upload "v${VER}" "$OUT" $MAPPING_ARGS --clobber \
    || gagal_audit "Upload aset ke rilis v${VER} gagal."
  # Judul/catatan/latest TIDAK disegarkan di sini lagi
  # (dulu: edit --draft=false, issue #871): rilis baru
  # diterbitkan sesudah audit lolos, lewat satu titik
  # terbit di bawah — edit di sini akan menerbitkannya
  # sebelum audit.
else
  # (issue #1986) Rilis dibuat segar oleh run ini: gagal audit
  # di bawah boleh me-rollback-nya (hapus rilis + tag).
  BARU_DIBUAT="true"
  # (issue #2107) Rilis dibuat sebagai DRAFT dulu (--draft,
  # --latest=false): audit hash di bawah berjalan SEBELUM
  # rilis terlihat publik. Dulu create langsung menerbitkan,
  # sehingga pembatalan run oleh push baru (concurrency
  # cancel-in-progress) di antara upload dan audit
  # meninggalkan rilis live tanpa satu pun pemeriksaan
  # pasca-publish — dan cek yatim run berikut memvonisnya
  # "sehat" dari jumlah aset saja. Kini pembatalan di titik
  # mana pun sebelum titik terbit hanya meninggalkan draft
  # (ditangkap cek yatim #870); --latest baru dipasang saat
  # menerbitkan di bawah. Rilis segar tak punya status live
  # sebelumnya yang perlu dipulihkan (bandingkan jalur
  # re-run di atas, issue #2155).
  # --target mengikat tag ke SHA yang dibangun (issue #2944):
  # tanpa itu GitHub memakai default branch saat create/publish,
  # yang bisa sudah lebih baru daripada commit pemilik APK ini.
  gh release create "v${VER}" "$OUT" $MAPPING_ARGS \
    --target "$GH_SHA" \
    --title "Tasirin Download Manager v${VER} (build ${CODE})" \
    --notes "$NOTES" \
    --draft --latest=false || gagal_audit "Buat rilis v${VER} gagal."
fi

echo "--- Audit rilis v${VER} ---"
EXPECTED_APK="$OUT"
# (issue #1986) Bacaan audit tahan-transien: API GitHub yang
# berkedip sesaat sesudah publish sebelumnya membunuh langkah
# ini di bawah bash -eo pipefail dan meninggalkan rilis
# terbit tanpa rollback. Tiga percobaan berjeda 10 detik
# menyerap gangguan sesaat; hanya kegagalan menetap yang
# masuk gagal_audit di atas.
# (issue #2107) Bacaan latest TIDAK lagi di sini: selama
# audit rilis masih draft sehingga latest mustahil sama
# dengan v${VER} — cek latest pindah ke sesudah titik
# terbit di bawah, saat perbandingan itu bermakna.
RELEASE=""
for PERCOBAAN in 1 2 3; do
  RELEASE=$(gh release view "v${VER}" --json name,assets 2>/dev/null || true)
  # JSON error gh di stdout (pola #2944) bukan bacaan rilis:
  # tanpa kunci name/assets ia kosong dan percobaan diulang,
  # bukan langsung divonis judul/aset salah.
  printf '%s' "$RELEASE" | jq -e 'has("name") and has("assets")' >/dev/null 2>&1 \
    || RELEASE=""
  [ -n "$RELEASE" ] && break
  echo "Bacaan rilis v${VER} gagal (percobaan $PERCOBAAN/3)."
  [ "$PERCOBAAN" -lt 3 ] && sleep 10
done
[ -n "$RELEASE" ] \
  || gagal_audit "Audit rilis v${VER} tidak bisa dibaca sesudah 3 percobaan."

EXPECTED_NAME="Tasirin Download Manager v${VER} (build ${CODE})"
echo "$RELEASE" | jq -e --arg name "${EXPECTED_NAME}" '.name == $name' >/dev/null \
  || gagal_audit "Judul release v${VER} tidak sesuai build ${CODE}"
echo "$RELEASE" | jq -e --arg apk "${EXPECTED_APK}" --argjson maxapk "$MAX_APK_BYTES" \
  '[.assets[] | select(.name == $apk)] | length == 1 and .[0].size > 0 and .[0].size <= $maxapk' >/dev/null \
  || gagal_audit "Asset ${EXPECTED_APK} tidak ada, duplikat, kosong, atau melebihi batas"
echo "$RELEASE" | jq -e '[.assets[] | select(.name == "mapping.txt")] | length == 1 and .[0].size > 0' >/dev/null \
  || gagal_audit "mapping.txt tidak ada, duplikat, atau kosong pada release v${VER}"
# Himpunan aset persis (issue #2333): aset lain pada rilis yang
# sudah ada dulu ikut diterbitkan tanpa dinilai (evil.apk,
# mapping duplikat lolos). Yang sah hanya APK versi ini +
# mapping.txt, masing-masing tepat satu.
echo "$RELEASE" | jq -e --arg apk "${EXPECTED_APK}" \
  '([.assets[].name] | sort) == ([$apk, "mapping.txt"] | sort)' >/dev/null \
  || gagal_audit "Himpunan aset release v${VER} bukan persis ${EXPECTED_APK} + mapping.txt"
# Tag/target rilis wajib commit run ini (issue #2333, diperluas
# #2944 ke rilis segar): tag lama menunjuk commit lain berarti
# aset diunggah ke rilis milik kode lain, dan rilis segar tanpa
# --target menunjuk default branch yang bisa sudah bergerak.
# Tag draft segar belum tentu ada sebelum titik terbit, jadi
# yang dinilai targetCommitish-nya; tag yang sudah ada wajib
# persis GH_SHA. Rilis lama ber-targetCommitish nama branch
# tetap sah bila tag-nya persis GH_SHA. Bacaan disaring
# bentuknya (saring_* di atas): 404 tag segar mencetak JSON
# error ke stdout dan harus terbaca kosong, bukan SHA palsu.
TARGET_SHA=$(gh release view "v${VER}" --json targetCommitish --jq '.targetCommitish' 2>/dev/null || true)
TARGET_SHA=$(saring_sha "$TARGET_SHA")
TAG_SHA=$(gh api "repos/$GH_REPOSITORY/git/ref/tags/v${VER}" --jq '.object.sha' 2>/dev/null || true)
TAG_SHA=$(saring_sha "$TAG_SHA")
TAG_TYPE=$(gh api "repos/$GH_REPOSITORY/git/ref/tags/v${VER}" --jq '.object.type' 2>/dev/null || true)
TAG_TYPE=$(saring_tipe_tag "$TAG_TYPE")
if [ "$TAG_TYPE" = "tag" ] && [ -n "$TAG_SHA" ]; then
  TAG_SHA=$(gh api "repos/$GH_REPOSITORY/git/tags/$TAG_SHA" --jq '.object.sha' 2>/dev/null || true)
  TAG_SHA=$(saring_sha "$TAG_SHA")
fi
if [ -n "$TAG_SHA" ] && [ "$TAG_SHA" != "$GH_SHA" ]; then
  gagal_audit "Tag v${VER} menunjuk $TAG_SHA, bukan commit run ini $GH_SHA"
fi
if [ "$TARGET_SHA" != "$GH_SHA" ] && [ "$TAG_SHA" != "$GH_SHA" ]; then
  gagal_audit "Target rilis v${VER} ${TARGET_SHA:-<tak terbaca>} bukan commit run ini $GH_SHA"
fi
# (issue #2050) Verifikasi hash sebelum terbit: ukuran saja
# tidak membuktikan isi — aset yang terpotong/tertukar tetapi
# tetap berukuran > 0 dan <= batas lolos cek ukuran di atas.
# Unduh ulang aset (masih draft) lalu bandingkan SHA-256-nya
# dengan hash artefak yang dibangun (APK: $ACTUAL_SHA yang
# sudah terverifikasi pra-upload terhadap integrity.txt;
# mapping.txt: $MAPPING_SHA yang dicatat sebelum upload).
# Unduhan yang gagal sesudah 3 percobaan = gagal audit
# (fail-closed, seperti bacaan rilis di atas): rilis yang
# hash-nya tak bisa dibuktikan tidak dinyatakan sehat.
DL_DIR=$(mktemp -d)
for PERCOBAAN in 1 2 3; do
  gh release download "v${VER}" --pattern "$EXPECTED_APK" --dir "$DL_DIR" --clobber >/dev/null 2>&1 && [ -f "$DL_DIR/$EXPECTED_APK" ] && break
  echo "Unduh ulang ${EXPECTED_APK} gagal (percobaan $PERCOBAAN/3)."
  [ "$PERCOBAAN" -lt 3 ] && sleep 10
done
[ -f "$DL_DIR/$EXPECTED_APK" ] \
  || gagal_audit "Aset ${EXPECTED_APK} tidak bisa diunduh ulang sesudah upload (3 percobaan)"
DL_SHA=$(sha256sum "$DL_DIR/$EXPECTED_APK" | awk '{print $1}')
[ "$DL_SHA" = "$ACTUAL_SHA" ] \
  || gagal_audit "SHA-256 aset ${EXPECTED_APK} (${DL_SHA:-<tidak terbaca>}) tidak cocok dengan APK yang dibangun ($ACTUAL_SHA)"
echo "Hash ${EXPECTED_APK} cocok: sha256=$DL_SHA"
if [ -n "$MAPPING_SHA" ]; then
  for PERCOBAAN in 1 2 3; do
    gh release download "v${VER}" --pattern "mapping.txt" --dir "$DL_DIR" --clobber >/dev/null 2>&1 && [ -f "$DL_DIR/mapping.txt" ] && break
    echo "Unduh ulang mapping.txt gagal (percobaan $PERCOBAAN/3)."
    [ "$PERCOBAAN" -lt 3 ] && sleep 10
  done
  [ -f "$DL_DIR/mapping.txt" ] \
    || gagal_audit "mapping.txt tidak bisa diunduh ulang sesudah upload (3 percobaan)"
  DL_MAPPING_SHA=$(sha256sum "$DL_DIR/mapping.txt" | awk '{print $1}')
  [ "$DL_MAPPING_SHA" = "$MAPPING_SHA" ] \
    || gagal_audit "SHA-256 mapping.txt (${DL_MAPPING_SHA:-<tidak terbaca>}) tidak cocok dengan mapping.txt yang dibangun ($MAPPING_SHA)"
  echo "Hash mapping.txt cocok: sha256=$DL_MAPPING_SHA"
fi
rm -rf "$DL_DIR"
echo "Audit rilis v${VER} lolos: asset ${EXPECTED_APK} + mapping.txt sehat (hash SHA-256 terverifikasi) — lanjut terbitkan."

echo "--- Terbitkan rilis v${VER} ---"
# (issue #2107) SATU-SATUNYA titik terbit: rilis baru
# diterbitkan sesudah SELURUH audit lolos (judul, aset,
# hash SHA-256). --draft=false di sini sekaligus memenuhi
# #871 (draft sisa run lama ikut terbit saat re-run hijau).
# Bila langkah ini gagal, gagal_audit me-rollback rilis
# segar (hapus rilis + tag) seperti dulu.
gh release edit "v${VER}" \
  --title "Tasirin Download Manager v${VER} (build ${CODE})" \
  --notes "$NOTES" \
  --draft=false \
  $LATEST_ARGS || gagal_audit "Terbitkan rilis v${VER} gagal."
# (issue #2155, diperkuat #2196) Titik ini tercapai berarti rilis sudah
# terbit lewat jalur resmi — trap EXIT di atas tak boleh
# lagi memulihkannya, dan gagal_audit sesudah ini (cek
# latest) tak boleh menurunkannya kembali jadi draft, juga
# tak boleh menghapusnya: kegagalan sesudah terbit hanya
# menggagalkan job (exit 1) dengan pesan error.
DITERBITKAN="true"
# Audit tag pasca-terbit (issue #2944): tag draft segar baru
# benar-benar dibuat GitHub saat publish, jadi ikatan tag ke
# GH_SHA baru bisa dibuktikan di sini. Kegagalan hanya
# menggagalkan job (gagal_audit sesudah DITERBITKAN tak
# menghapus/menurunkan rilis, #2196) tetapi provenance yang
# salah diteriaki, bukan dinyatakan sehat. Saringan bentuk
# yang sama berlaku: JSON error terbaca kosong, diulang,
# lalu tetap gagal sebagai tak terbaca — bukan lolos.
TAG_SHA=""
for PERCOBAAN in 1 2 3; do
  TAG_SHA=$(gh api "repos/$GH_REPOSITORY/git/ref/tags/v${VER}" --jq '.object.sha' 2>/dev/null || true)
  TAG_SHA=$(saring_sha "$TAG_SHA")
  TAG_TYPE=$(gh api "repos/$GH_REPOSITORY/git/ref/tags/v${VER}" --jq '.object.type' 2>/dev/null || true)
  TAG_TYPE=$(saring_tipe_tag "$TAG_TYPE")
  if [ "$TAG_TYPE" = "tag" ] && [ -n "$TAG_SHA" ]; then
    TAG_SHA=$(gh api "repos/$GH_REPOSITORY/git/tags/$TAG_SHA" --jq '.object.sha' 2>/dev/null || true)
    TAG_SHA=$(saring_sha "$TAG_SHA")
  fi
  [ -n "$TAG_SHA" ] && break
  [ "$PERCOBAAN" -lt 3 ] && sleep 10
done
if [ "$TAG_SHA" != "$GH_SHA" ]; then
  gagal_audit "Tag v${VER} sesudah terbit menunjuk ${TAG_SHA:-<tak terbaca>}, bukan commit run ini $GH_SHA"
fi
echo "Tag v${VER} menunjuk commit run ini: $TAG_SHA"
# Cek latest ada di sini (dulu di blok audit): rilis yang
# baru diterbitkan harus menjadi latest bila diminta.
LATEST_TAG=""
for PERCOBAAN in 1 2 3; do
  LATEST_TAG=$(gh api repos/$GH_REPOSITORY/releases/latest --jq '.tag_name' 2>/dev/null || true)
  LATEST_TAG=$(saring_tag "$LATEST_TAG")
  [ -n "$LATEST_TAG" ] && break
  echo "Bacaan latest gagal (percobaan $PERCOBAAN/3)."
  [ "$PERCOBAAN" -lt 3 ] && sleep 10
done
[ -n "$LATEST_TAG" ] \
  || gagal_audit "Rilis v${VER} sudah terbit tetapi latest tidak bisa dibaca sesudah 3 percobaan."

if [ -n "$LATEST_ARGS" ]; then
  [ "${LATEST_TAG}" = "v${VER}" ] \
    || gagal_audit "Release v${VER} bukan release terbaru (latest: ${LATEST_TAG})"
else
  echo "Audit latest dilewati: build lama di-re-run, latest tetap ${LATEST_TAG}."
fi
echo "Rilis v${VER} terbit (latest: ${LATEST_TAG})."

echo "--- Cek rilis sebelumnya (yatim pembatalan, issue #855) ---"
# Rilis terbaru selain versi ini = pendahulu langsung (versi
# monoton mengikuti urutan buat). Bila ia tanpa aset APK, ia
# hampir pasti yatim dari run yang terbatalkan di tengah
# publish; teriaki sebagai peringatan bernama + ringkasan
# langkah agar terlihat (bukan error: run ini sendiri sehat).
PREV=$(gh release list --limit 5 --json tagName --jq '.[].tagName' | grep -v -x "v${VER}" | head -n 1 || true)
PREV=$(saring_tag "$PREV")
if [ -n "$PREV" ]; then
  # Status terbit dinilai SEBELUM aset (issue #870): daftar
  # rilis memuat draft, dan draft beraset lengkap (sisa create
  # yang mati di tengah, mis. HTTP 500) TIDAK pernah terbit —
  # menilainya dari aset saja meloloskan kelas yatim ini
  # sebagai 'sehat'.
  PREV_IS_DRAFT=$(gh release view "$PREV" --json isDraft --jq '.isDraft' 2>/dev/null || true)
  PREV_IS_DRAFT=$(saring_bool "$PREV_IS_DRAFT")
  # `|| true` WAJIB (pelajaran #786, issue #862): tanpa itu
  # kegagalan sesaat gh release view (rilis pendahulu terhapus
  # di antara list dan view, API berkedip) membunuh langkah
  # publish yang sudah sehat di bawah bash -eo pipefail. Hasil
  # kosong = tidak bisa dinilai: blok peringatan ini dilewati
  # tanpa cabang sehat maupun warning.
  PREV_HAS_APK=$(gh release view "$PREV" --json assets --jq '[.assets[] | select(.name | endswith(".apk"))] | length' 2>/dev/null || true)
  PREV_HAS_APK=$(saring_angka "$PREV_HAS_APK")
  if [ -z "$PREV_IS_DRAFT" ] || [ -z "$PREV_HAS_APK" ]; then
    # Salah satu bacaan gh kosong = tidak bisa dinilai (pola
    # #862, diperluas issue #883): tanpa cabang ini status
    # draft yang gagal dibaca jatuh ke penilaian aset dan
    # draft beraset lengkap kembali divonis 'sehat'.
    echo "Rilis sebelumnya ($PREV) tidak bisa dinilai; cek yatim dilewati."
  elif [ "$PREV_IS_DRAFT" = "true" ]; then
    echo "::warning::Rilis sebelumnya $PREV masih DRAFT dan tidak pernah terbit (kemungkinan yatim akibat run gagal di tengah publish, issue #870) — terbitkan atau hapus manual."
    echo "⚠️ Rilis $PREV masih DRAFT, tidak terbit (yatim publish gagal, issue #870)." >> "$GITHUB_STEP_SUMMARY"
  elif [ "$PREV_HAS_APK" = "0" ]; then
    echo "::warning::Rilis sebelumnya $PREV tanpa aset APK (kemungkinan yatim akibat run terbatalkan di tengah publish, issue #855) — periksa/hapus manual."
    echo "⚠️ Rilis $PREV tanpa aset APK (yatim pembatalan publish, issue #855)." >> "$GITHUB_STEP_SUMMARY"
  else
    echo "Rilis sebelumnya $PREV sehat ($PREV_HAS_APK aset APK)."
  fi
fi
# Inventaris draft menyeluruh (issue #872): penilaian di atas
# hanya menyentuh satu pendahulu, sedangkan draft yatim dari
# kegagalan transien menumpuk diam-diam tanpa mekanisme
# pembersih di repo. Daftarkan SEMUA draft yang ada di
# ringkasan langkah agar penumpukannya terlihat; penghapusan
# tetap keputusan manual, tidak otomatis.
ALL_DRAFTS=$(gh release list --limit 50 --json tagName,isDraft --jq '[.[] | select(.isDraft) | .tagName] | join(", ")' 2>/dev/null || true)
ALL_DRAFTS=$(saring_daftar_tag "$ALL_DRAFTS")
if [ -n "$ALL_DRAFTS" ]; then
  echo "Draft yang ada saat ini: $ALL_DRAFTS"
  echo "📝 Draft terdaftar: $ALL_DRAFTS" >> "$GITHUB_STEP_SUMMARY"
fi
