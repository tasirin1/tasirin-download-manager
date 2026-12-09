#!/usr/bin/env python3
"""Kupas string/komentar JS+HTML untuk gerbang hitung definisi fmtDate.

Dipakai BERSAMA oleh tools/verifikasi-path.py (cek_remote_dm) dan
scripts/cek-cepat.sh — satu sumber, bukan dua salinan: salinan kedua
bisa selip lagi pada suntingan berikutnya (pelajaran #807/#717).

Masalah (issue #1994): kedua gerbang menghitung definisi fmtDate dari
teks mentah remote.src.html, sehingga sebutan `fmtDate = ...` di dalam
string atau komentar ikut terhitung — satu komentar contoh di KDoc
saja sudah menggagalkan gerbang dengan "terdefinisi 2x" walau definisi
aslinya tetap satu.

Pengupas ini SADAR KONTEKS, bukan regex atas teks mentah:

- Di luar <script>, teks HTML disalin apa adanya — apostrof di teks
  bebas/CSS (`content: ''`, `don't`) BUKAN pembuka string JS; pengupas
  yang buta konteks akan menelan kode sesudahnya sampai kutip
  berikutnya dan melewatkan definisi asli.
- Komentar HTML `<!-- ... -->` dikupas di mana pun ia muncul.
- Di dalam <script>, dikupas komentar baris `//`, komentar blok
  `/* ... */` (TIDAK bersarang — semantik JS, bukan Kotlin),
  komentar warisan HTML `<!--` sampai akhir baris dan `-->` di awal
  baris, serta isi string `'...'`, `"..."`, dan template `` `...` ``.
- Ekspresi template `${...}` tetap diperlakukan sebagai KODE
  (panggilan/definisi di dalamnya nyata), termasuk string/komentar
  bersarang di dalamnya.
- Posisi baris DIPERTAHANKAN: isi yang dikupas diganti spasi dan
  newline tetap disalin, supaya nomor baris hasil kupas sama dengan
  sumbernya.

Yang SENGAJA tidak ditangani (residu): literal regex `/.../` — `//`
di dalam regex sudah benar karena regex diawali `/` tunggal, tetapi
isi regex yang menyebut `fmtDate = ...` masih terhitung (membedakan
regex dari pembagian butuh pelacakan token sebelumnya). Tidak ada
regex berisi sebutan itu di remote.src.html saat ini.

Jalankan langsung untuk menghitung: `python3 tools/kupas_js_html.py
remote.src.html` mencetak jumlah definisi fmtDate (0/1/2...).
"""

import re
import sys

POLA_DEFINISI_FMTDATE = (
    r"function\s+fmtDate\b|fmtDate\s*=\s*function"
    r"|(?:const|let|var)\s+fmtDate\s*=|fmtDate\s*=[^=]"
)


def _kupas_js(teks, i, n, keluar, tutup=None):
    """Kupas satu wilayah kode JS mulai indeks i sampai akhir wilayah.

    tutup None: berhenti (tanpa menelan) di `</script>` atau akhir teks.
    tutup "}": berhenti (tanpa menelan) di `}` yang menutup ekspresi
    template `${...}` saat ini; `{` bersarang dilacak kedalamannya.
    Mengembalikan indeks berhenti."""
    dalam = 0  # kedalaman {} di dalam ekspresi template
    while i < n:
        if tutup == "}" and dalam == 0 and teks[i] == "}":
            return i
        if tutup is None and teks[i:i + 8].lower() == "</script":
            return i
        dua = teks[i:i + 2]
        if dua == "//":
            while i < n and teks[i] != "\n":
                keluar.append(" ")
                i += 1
        elif dua == "/*":
            # Blok JS tidak bersarang: */ pertama menutup.
            keluar.append("  ")
            i += 2
            while i < n and teks[i:i + 2] != "*/":
                keluar.append("\n" if teks[i] == "\n" else " ")
                i += 1
            if i < n:
                keluar.append("  ")
                i += 2
        elif teks.startswith("<!--", i):
            # Komentar warisan HTML di JS: hanya sampai akhir baris.
            while i < n and teks[i] != "\n":
                keluar.append(" ")
                i += 1
        elif teks[i:i + 3] == "-->" and (i == 0 or teks[i - 1] == "\n"):
            # Pasangan `<!--` di awal baris (juga warisan HTML).
            while i < n and teks[i] != "\n":
                keluar.append(" ")
                i += 1
        elif teks[i] in ("'", '"'):
            kutip = teks[i]
            keluar.append(" ")
            i += 1
            while i < n:
                c = teks[i]
                if c == "\\":
                    keluar.append("  ")
                    i += 2
                    continue
                if c == kutip:
                    keluar.append(" ")
                    i += 1
                    break
                if c == "\n":
                    # String tak tertutup: akhiri di baris ini saja,
                    # jangan menelan baris-baris kode sesudahnya.
                    break
                keluar.append(" ")
                i += 1
        elif teks[i] == "`":
            keluar.append(" ")
            i += 1
            while i < n:
                c = teks[i]
                if c == "\\":
                    keluar.append("  ")
                    i += 2
                    continue
                if c == "`":
                    keluar.append(" ")
                    i += 1
                    break
                if teks[i:i + 2] == "${":
                    # Ekspresi template adalah kode: kupas rekursif.
                    keluar.append("  ")
                    i += 2
                    i = _kupas_js(teks, i, n, keluar, tutup="}")
                    if i < n:
                        keluar.append("}")
                        i += 1
                    continue
                keluar.append("\n" if c == "\n" else " ")
                i += 1
        elif tutup == "}" and teks[i] == "{":
            dalam += 1
            keluar.append("{")
            i += 1
        elif tutup == "}" and teks[i] == "}":
            dalam -= 1
            keluar.append("}")
            i += 1
        else:
            keluar.append(teks[i])
            i += 1
    return i


def kupas_js_html(teks):
    """Kupas string/komentar dari dokumen HTML+JS; jaga nomor baris."""
    keluar = []
    i, n = 0, len(teks)
    while i < n:
        if (teks[i:i + 7].lower() == "<script"
                and (i + 7 >= n or teks[i + 7] in " \t\r\n/>")):
            # Salin tag pembuka apa adanya sampai '>', lalu kupas JS.
            while i < n and teks[i] != ">":
                keluar.append(teks[i])
                i += 1
            if i < n:
                keluar.append(">")
                i += 1
            i = _kupas_js(teks, i, n, keluar)
        elif teks.startswith("<!--", i):
            keluar.append("    ")
            i += 4
            while i < n and teks[i:i + 3] != "-->":
                keluar.append("\n" if teks[i] == "\n" else " ")
                i += 1
            if i < n:
                keluar.append("   ")
                i += 3
        else:
            keluar.append(teks[i])
            i += 1
    return "".join(keluar)


def _normalkan_escape_unicode(teks):
    """Normalkan escape unicode identifier (issue #1787 + #1817).

    `fmtDat\\u0065` dan `fmtDat\\u{65}` adalah identifier fmtDate yang
    sama di JavaScript; teks mentahnya tak cocok pola definisi mana
    pun. Dipanggil SESUDAH kupas: escape di dalam string/komentar
    sudah terbuang, jadi tak bisa menjelma jadi definisi. Nilai di
    luar jangkauan chr() dibiarkan apa adanya (teks tak valid tetap
    tak cocok pola definisi, dan gerbang tak boleh crash karenanya)."""
    def _u_kurung(m):
        try:
            return chr(int(m.group(1), 16))
        except ValueError:
            return m.group(0)
    teks = re.sub(r"\\u\{([0-9A-Fa-f]{1,6})\}", _u_kurung, teks)
    return re.sub(r"\\u([0-9A-Fa-f]{4})",
                  lambda m: chr(int(m.group(1), 16)), teks)


def hitung_definisi_fmt_date(teks):
    """Jumlah definisi fmtDate di kode asli saja (bukan string/komentar).

    Urutan penting: kupas dulu, baru normalkan escape, baru hitung —
    escape di dalam string yang dikupas tak boleh jadi definisi."""
    bersih = _normalkan_escape_unicode(kupas_js_html(teks))
    return len(re.findall(POLA_DEFINISI_FMTDATE, bersih))


if __name__ == "__main__":
    if len(sys.argv) != 2:
        print("pakai: python3 tools/kupas_js_html.py <berkas>",
              file=sys.stderr)
        sys.exit(2)
    with open(sys.argv[1], encoding="utf-8", errors="replace") as f:
        print(hitung_definisi_fmt_date(f.read()))
