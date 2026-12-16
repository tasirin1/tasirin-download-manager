#!/bin/sh
# Pasang kait git lokal: pre-commit (check_repo) + pre-push (verifikasi
# path + cek cepat) dari satu paket .githooks lewat core.hooksPath.
# Dulu skrip ini menulis .git/hooks/pre-push langsung — begitu
# core.hooksPath terpasang, git mengabaikan .git/hooks seluruhnya
# sehingga kedua mekanisme saling menonaktifkan (issue #192).
# Dipasang sekali per clone: sh tools/pasang-hook.sh
set -e
# Selalu bekerja dari akar repo (#331): dijalankan dari subdirektori,
# versi lama memasang core.hooksPath lebih dulu lalu chmod gagal
# 'No such file' tanpa petunjuk dan repo tertinggal setengah terpasang.
cd "$(git rev-parse --show-toplevel)"
# Verifikasi ISI kait sebelum apa pun dipasang (issue #1713): dulu
# installer hanya menjalankan --self-test tiap kait, yang semata
# memeriksa keberadaan skrip target — kait yang terpotong, tertukar,
# atau disusupi muatan lain tetap dilaporkan "terpasang dan TERBUKTI".
# Hash SHA-256 tiap kait dipin di sini (jangkar kepercayaan di luar
# berkas kait itu sendiri — kait tak bisa memverifikasi dirinya
# sendiri). Bila isi kait berubah secara sah, perbarui pin di bawah
# pada commit yang sama (tampilkan hash baru lewat `sha256sum
# .githooks/pre-commit .githooks/pre-push`); perubahan pin tanpa
# perubahan kait adalah sinyal untuk meninjau diff kait itu dulu.
# Gagal verifikasi = pemasangan GAGAL sebelum core.hooksPath diubah.
PIN_PRE_COMMIT="2e2006ac09e03c740ea1bfd3252d28ed032c4437bb72552dcbf94a8af41b0b4b"
PIN_PRE_PUSH="0dd09c91bbc6ac975f410a190b4442080762a251b8a9ea7d9997dc49accae216"
if command -v sha256sum >/dev/null 2>&1; then
    SHA256="sha256sum"
elif command -v shasum >/dev/null 2>&1; then
    SHA256="shasum -a 256"
else
    echo "GAGAL: sha256sum/shasum tak ditemukan — isi kait tak bisa diverifikasi (fail-closed)"
    exit 1
fi
ACT_PRE_COMMIT=$($SHA256 .githooks/pre-commit | awk '{print $1}')
ACT_PRE_PUSH=$($SHA256 .githooks/pre-push | awk '{print $1}')
if [ "$ACT_PRE_COMMIT" != "$PIN_PRE_COMMIT" ]; then
    echo "GAGAL: isi .githooks/pre-commit tidak cocok dengan pin di tools/pasang-hook.sh"
    echo "  pin: $PIN_PRE_COMMIT"
    echo "  aktual: $ACT_PRE_COMMIT"
    echo "  Bila perubahan kait ini sah, perbarui pin pada commit yang sama; bila tidak, tinjau 'git diff .githooks/pre-commit' dulu."
    exit 1
fi
if [ "$ACT_PRE_PUSH" != "$PIN_PRE_PUSH" ]; then
    echo "GAGAL: isi .githooks/pre-push tidak cocok dengan pin di tools/pasang-hook.sh"
    echo "  pin: $PIN_PRE_PUSH"
    echo "  aktual: $ACT_PRE_PUSH"
    echo "  Bila perubahan kait ini sah, perbarui pin pada commit yang sama; bila tidak, tinjau 'git diff .githooks/pre-push' dulu."
    exit 1
fi
echo "Isi kait terverifikasi cocok dengan pin (pre-commit + pre-push)."
# hooksPath asing tak dimatikan diam-diam (issue #2337): nilai
# lama dicadangkan ke konfigurasi lokal + diberitahukan cara
# memulihkannya sebelum ditimpa.
HOOKSPATH_LAMA=$(git config --local --get core.hooksPath || true)
if [ -n "$HOOKSPATH_LAMA" ] && [ "$HOOKSPATH_LAMA" != ".githooks" ]; then
    git config --local tasirin.hookspath-sebelumnya "$HOOKSPATH_LAMA"
    echo "PERINGATAN: core.hooksPath lama ($HOOKSPATH_LAMA) diganti .githooks;"
    echo "  nilai lama dicadangkan: git config --local tasirin.hookspath-sebelumnya"
    echo "  pulihkan dengan: git config core.hooksPath $HOOKSPATH_LAMA"
fi
chmod +x .githooks/pre-commit .githooks/pre-push
# Bukti EKSEKUSI nyata, bukan sekadar bit izin (#296): [ -x ] hanya
# membaca bit, sedangkan mount noexec menolak execve dan git lalu
# mengabaikan kait diam-diam — jalankan uji-diri tiap kait sungguhan.
# Uji eksekusi SEBELUM core.hooksPath diubah (issue #2337):
# kegagalan tak lagi meninggalkan hooksPath menunjuk kait yang
# tak bisa dieksekusi.
if ./.githooks/pre-commit --self-test >/dev/null 2>&1 && ./.githooks/pre-push --self-test >/dev/null 2>&1; then
    git config --local core.hooksPath .githooks
    LEGACY=".git/hooks/pre-push"
    if [ -f "$LEGACY" ] && grep -q "dipasang tools/pasang-hook.sh" "$LEGACY"; then
        rm "$LEGACY"
        echo "Kait lama $LEGACY (pemasangan gaya lama) dibersihkan."
    fi
    echo "Kait terpasang dan TERBUKTI bisa dieksekusi beserta rantai python3/bash-nya via core.hooksPath=.githooks:"
    echo "  pre-commit -> python3 scripts/check_repo.py --pre-commit"
    echo "  pre-push   -> python3 tools/verifikasi-path.py + bash scripts/cek-cepat.sh"
else
    echo "PERINGATAN: kait di .githooks tak bisa dieksekusi (penyimpanan"
    echo "  noexec?) — git akan mengabaikannya di sini. Cadangan: gerbang CI"
    echo "  tetap memeriksa tiap push; atau jalankan manual sebelum commit:"
    echo "  python3 scripts/check_repo.py && python3 tools/verifikasi-path.py"
    # Cabang peringatan = pemasangan GAGAL: keluar bukan-nol supaya
    # pemanggil otomatis bisa membedakannya dari sukses (#331).
    exit 1
fi
