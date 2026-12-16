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

- Di luar <script>, teks HTML diblanko (issue #2412) — apostrof
  di teks bebas/CSS (`content: ''`, `don't`) BUKAN pembuka string
  JS, dan sebutan definisi di teks dokumentasi bukan definisi.
- Komentar HTML `<!-- ... -->` dikupas di mana pun ia muncul.
- Di dalam <script>, dikupas komentar baris `//`, komentar blok
  `/* ... */` (TIDAK bersarang — semantik JS, bukan Kotlin),
  komentar warisan HTML `<!--` sampai akhir baris dan `-->` di awal
  baris, serta isi string `'...'`, `"..."`, dan template `` `...` ``.
- Ekspresi template `${...}` tetap diperlakukan sebagai KODE
  (panggilan/definisi di dalamnya nyata), termasuk string/komentar
  bersarang di dalamnya.
- Literal regex `/.../` dikupas (issue #2047, residu #1994): `/`
  tunggal dibedakan dari pembagian lewat token sebelumnya — sesudah
  operator/kata kunci/pembuka (`=`, `(`, `return`, ...) ia membuka
  regex, sesudah nilai (nama, angka, string, `]`, atau `)` penutup
  pemanggilan/grup) ia pembagian. Pengecualian (issue #2074): `)`
  yang menutup kondisi `if`/`for`/`while`/`switch`/`catch` membuka
  regex, karena sesudahnya pernyataan baru dimulai — dilacak lewat
  tumpukan kurung, bukan vonis buta atas `)`.
  Isi regex dikupas sampai `/` penutup: `/` di dalam kelas karakter
  `[...]` (termasuk `]` pertama sebagai anggota) tak menutup, `\\/`
  lolos, flag (`g`/`i`/...) ikut dikupas, dan regex tak tertutup
  berhenti di akhir baris.
- Penutup `}` dibedakan lewat tumpukan kurawal (issue #2096, residu
  #2074): `{` yang membuka literal objek/destrukturisasi ditandai,
  jadi `/` sesudah `}`-nya dibaca pembagian (`{a: 1} / 2`), sementara
  `}` penutup blok tetap membuka regex (`if (x) { y(); } /re/`).
  Vonis `{` dari token sebelumnya: awal pernyataan, kata kunci blok
  (`else`/`do`/`try`/`finally`/`catch`), `)` kondisi pernyataan,
  `:` sesudah `case`/`default`, atau `=>` berarti blok; posisi
  ekspresi berarti literal objek.
- Posisi baris DIPERTAHANKAN: isi yang dikupas diganti spasi dan
  newline tetap disalin, supaya nomor baris hasil kupas sama dengan
  sumbernya.

Residu heuristik: blok berlabel (`lbl: { ... }`) masih dibaca
sebagai literal objek, karena `:` label tak dibedakan dari `:` objek
— bentuk itu tak ada di remote.src.html saat ini.

Jalankan langsung untuk menghitung: `python3 tools/kupas_js_html.py
remote.src.html` mencetak jumlah definisi fmtDate (0/1/2...).
Jalankan self-test: `python3 tools/kupas_js_html.py --self-test`.
"""

import re
import sys

# Kata kunci yang sesudahnya '/' membuka literal regex (bukan
# pembagian): kata kunci itu tak bisa mengakhiri sebuah ekspresi,
# jadi operan — termasuk regex — diharapkan sesudahnya. Nama lain
# (this/true/false/null/...) adalah nilai, jadi '/' sesudahnya
# adalah pembagian.
KATA_KUNCI_AWAL_EKSPRESI = frozenset((
    "await", "case", "delete", "do", "else", "function", "in",
    "instanceof", "new", "of", "return", "throw", "typeof", "void",
    "yield",
))

# Kata kunci pernyataan yang kurungnya menutup KONDISI (issue #2074,
# residu #1994): sesudah `)` penutupnya pernyataan baru dimulai,
# jadi '/' membuka literal regex — bukan pembagian. `while` di sini
# mencakup kondisi loop maupun kondisi do-while; keduanya menutup
# pernyataan, jadi vonisnya sama.
KATA_KUNCI_KONDISI_PERNYATAAN = frozenset((
    "catch", "for", "if", "switch", "while",
))

import re
import sys

POLA_DEFINISI_FMTDATE = (
    r"function\s*\*?\s*fmtDate\b|\bclass\s+fmtDate\b"
    r"|(?:window|globalThis|self|this)\.fmtDate\s*=(?![=>])"
    r"|(?<![\w$.])fmtDate\s*=\s*function"
    r"|(?:const|let|var)\s+fmtDate\s*=(?![=>])"
    r"|(?<![\w$.])fmtDate\s*=(?![=>])"
    # Penugasan majemuk menimpa global yang sama (issue #2412);
    # `fmtDate =>` parameter arrow BUKAN definisi (penjaga (?![=>])
    # di atas), `other.fmtDate =` bukan global (lookbehind titik).
    r"|(?<![\w$.])fmtDate\s*(?:\+=|-=|\*=|/=|%=|\|\|=|&&=|\?\?=|\*\*=)"
    # Destrukturisasi (issue #2412): {fmtDate}, {x: fmtDate},
    # [fmtDate] — deklarasi maupun penugasan telanjang.
    r"|(?:const|let|var)\s*\{[^{}]*?(?:\bfmtDate\s*[,}=]|\b\w+\s*:\s*fmtDate\s*[,}=])"
    r"|\(\s*\{[^{}]*?(?:\bfmtDate\s*[,}=]|\b\w+\s*:\s*fmtDate\s*[,}=])"
    r"|(?:const|let|var)\s*\[[^\]]*\bfmtDate\b[^\]]*\]\s*="
    r"|(?<![\w$.])\[\s*fmtDate\s*\]\s*=(?!=)"
)

# Definisi lewat subskrip kurung / defineProperty (issue #2153):
# `window["fmtDate"] = …` dan
# `Object.defineProperty(window, "fmtDate", …)` adalah definisi
# yang sama berbahayanya dengan `window.fmtDate = …`, tetapi
# kupasan membuang isi string — `"fmtDate"` di dalam kurung jadi
# spasi — sehingga POLA_DEFINISI_FMTDATE di atas buta total
# (probe: function + salah satu bentuk ini tetap hitung 1).
# Pola ini dicari di teks MENTAH (bukan kupasan) lalu posisi
# awal tiap kandidat diperiksa di teks kupasan: awal yang jatuh
# di dalam string/komentar sudah jadi spasi di sana, jadi hanya
# kandidat yang benar-benar di kode yang dihitung (lihat
# hitung_definisi_fmt_date). `globalThis` sama dengan `window`
# di browser, `Reflect.defineProperty` sama dengan
# `Object.defineProperty` — keduanya ikut ditutup. Bentuk
# standar lain (issue #2187): `self[...]`/`this[...]` (sasaran
# global yang sama), `Object.assign(target, {fmtDate: ...})`, dan
# `Object.defineProperties(target, {fmtDate: ...})` — ketiganya
# ikut dihitung; sasaran `defineProperty` pun diperluas ke
# `self`/`this`. Penjaga `=(?!=)`: `window["fmtDate"] == x`
# adalah baca, bukan definisi.
# Residu yang diakui: kunci lewat variabel (`window[k]` dengan
# `k` memegang "fmtDate") dan escape unicode di dalam kunci
# (`"fmt\u0044ate"`) tak terbaca — backstop CodeQL.
# Kunci `fmtDate` di dalam literal objek (issue #2187): kunci
# boleh berkutip atau telanjang dan boleh bukan kunci pertama
# (`{other: 1, fmtDate: ...}`); kunci WAJIB di posisi kunci —
# `fmtDate` sebagai NILAI (`{other: fmtDate}`) bukan definisi —
# jadi kunci didahului `{`/`,` (opsional kunci lain + koma) dan
# diakhiri `:`/`,`/`}`. Residu: kunci lain yang nilainya literal
# objek bersarang sebelum `fmtDate` (`{other: {x: 1}, fmtDate: ...}`)
# tak terbaca karena `[^}\n]` tak melintasi `}` — backstop CodeQL.
_KUNCI_FMTDATE_OBJEK = (
    r"\{(?:(?:[^{}\n]|\{[^{}]*\})*?,\s*)?"
    r"(?:['\"`]?fmtDate['\"`]?|\[\s*['\"`]fmtDate['\"`]\s*\]"
    r"|get\s+fmtDate)\s*(?::|,|\}|\()"
)
def _pola_fmtdate_subskrip(target: str) -> "re.Pattern":
    """Pola subskrip/defineProperty/assign fmtDate atas [target]
    (alternasi nama sasaran global, issue #2153/#2187/#2218)."""
    return re.compile(
        target + r"\s*\[\s*['\"`]fmtDate['\"`]\s*\]\s*=(?!=)"
        + r"|(?:Object|Reflect)\.defineProperty\s*\(\s*"
        + target + r"\s*,\s*['\"`]fmtDate['\"`]"
        + r"|Object\.assign\s*\(\s*" + target + r"\s*,\s*"
        + _KUNCI_FMTDATE_OBJEK
        + r"|Object\.defineProperties\s*\(\s*" + target + r"\s*,\s*"
        + _KUNCI_FMTDATE_OBJEK
        + r"|Reflect\.set\s*\(\s*" + target
        + r"\s*,\s*['\"`]fmtDate['\"`]\s*,"
    )


# Ikatan alias objek global (issue #2218): `const target = window`
# mengikat nama lain atas sasaran global yang sama — definisi
# `Object.assign(target, {fmtDate: ...})` sama berbahayanya dengan
# `Object.assign(window, ...)` tetapi pola subskrip di atas hanya
# mengenal nama global literal. Pola ini memindai kupasan (jadi
# ikatan di dalam string/komentar tak terhitung): batas pernyataan
# (`^`/`;`/`{`/`}`/baris baru) + deklarasi opsional + nama +
# `=` tunggal + target opsional. Target bukan pengenal, atau
# diikuti `.`/`[`/`(` (mis. `t = window.foo`, `t = {}`, `t = f()`)
# bukan alias — dinilai di _alias_target_global.
_ALIAS_GLOBAL_BIND_RE = re.compile(
    r"(?:^|[;{}\n,(])[ \t]*(?:(?:const|let|var)[ \t]+)?"
    r"([A-Za-z_$][\w$]*)[ \t]*=(?!=)(?!>)[ \t]*"
    r"([A-Za-z_$][\w$]*)?",
    re.MULTILINE,
)
_GLOBAL_ASLI = frozenset({"window", "globalThis", "self", "this"})


def _blok_kurawal(teks_kupas: str):
    """Rentang (awal, akhir) tiap blok {...} di kupasan.

    Dipakai menilai ruang lingkup alias (issue #2413): ikatan di
    dalam blok fungsi hanya berlaku untuk pemakaian di dalam
    blok yang sama (atau bersarang di dalamnya), bukan sesudah
    blok itu tertutup / di blok saudara."""
    blok = []
    tumpukan = []
    for i, c in enumerate(teks_kupas):
        if c == "{":
            tumpukan.append(i)
        elif c == "}" and tumpukan:
            blok.append((tumpukan.pop(), i))
    for awal in tumpukan:  # blok tak tertutup: sampai akhir teks
        blok.append((awal, len(teks_kupas)))
    return blok


def _ikatan_alias(teks_kupas: str):
    """Daftar ikatan (nama, target|None, posisi) dari kupasan."""
    ikatan = []
    for cocok in _ALIAS_GLOBAL_BIND_RE.finditer(teks_kupas):
        nama = cocok.group(1)
        target = cocok.group(2)
        if target is not None:
            sesudah = cocok.end(2)
            while sesudah < len(teks_kupas) and teks_kupas[sesudah] in " \t\r\n":
                sesudah += 1
            if sesudah < len(teks_kupas) and teks_kupas[sesudah] in ".[(":
                target = None
        ikatan.append((nama, target, cocok.start(1)))
    return ikatan


def _alias_pada(ikatan, blok, nama, posisi, terlihat=()):
    """True bila [nama] alias objek global PADA [posisi] (#2413).

    Ikatan yang berlaku adalah ikatan terakhir SEBELUM posisi
    yang bloknya memuat posisi (ikatan luar berlaku di dalam,
    ikatan dalam fungsi tak membatalkan alias luar sesudahnya,
    dan alias yang baru diikat sesudah pemakaian tak berlaku
    mundur). Rantai alias dinilai pada posisi ikatannya."""
    if nama in _GLOBAL_ASLI:
        return True
    if nama in terlihat:
        return False
    berlaku = None
    for ik_nama, target, ik_posisi in ikatan:
        if ik_nama != nama or ik_posisi >= posisi:
            continue
        # Blok terkecil yang memuat ikatan harus memuat posisi
        # juga; ikatan akar (tanpa blok) berlaku di mana pun.
        wadah = [(a, b) for a, b in blok if a < ik_posisi < b]
        if wadah:
            a, b = min(wadah, key=lambda r: r[1] - r[0])
            if not (a < posisi < b):
                continue
        if berlaku is None or ik_posisi > berlaku[2]:
            berlaku = (ik_nama, target, ik_posisi)
    if berlaku is None or berlaku[1] is None:
        return False
    return _alias_pada(ikatan, blok, berlaku[1], berlaku[2],
                       terlihat + (nama,))


def _kupas_js(teks, i, n, keluar, tutup=None):
    """Kupas satu wilayah kode JS mulai indeks i sampai akhir wilayah.

    tutup None: berhenti (tanpa menelan) di `</script>` atau akhir teks.
    tutup "}": berhenti (tanpa menelan) di `}` yang menutup ekspresi
    template `${...}` saat ini; `{` bersarang dilacak kedalamannya.
    Mengembalikan indeks berhenti.

    Pelacakan token sebelumnya (issue #2047): '/' tunggal dibedakan
    dari pembagian — sesudah operator/kata kunci/pembuka ia membuka
    literal regex yang isinya dikupas, sesudah nilai ia pembagian
    yang dibiarkan. Pelacakan kurawal (issue #2096): tiap '{'
    mengingat apakah ia membuka literal objek/destrukturisasi atau
    blok, jadi '}' penutup objek dibaca sebagai nilai (pembagian
    sesudahnya) dan '}' penutup blok membuka regex. Pelacakan kurung
    (issue #2074): tiap '(' mengingat apakah pembukanya kata kunci
    kondisi pernyataan (`if`/`for`/`while`/`switch`/`catch`); ')'
    penutup kondisi memperbolehkan regex sesudahnya, ')' lain tetap
    pembagian."""
    dalam = 0  # kedalaman {} di dalam ekspresi template
    boleh_regex = True  # awal wilayah = awal ekspresi: '/' membuka regex
    tumpukan_kurung = []  # True bila '(' membuka kondisi pernyataan
    tumpukan_kurawal = []  # True bila '{' membuka literal objek/destrukturisasi
    kata_terakhir = None  # identifier terakhir (None bila token lain)
    kurung_kondisi_terakhir = False  # ')' berarti terakhir menutup kondisi pernyataan
    panah_sebelumnya = False  # dua karakter berarti terakhir (tanpa spasi) adalah '=>'
    sesudah_terminator = True  # token berarti terakhir ';'/'}' blok/awal wilayah
    sesudah_case = False  # 'case'/'default' baru dibaca, ':' penutupnya belum tiba
    kolon_case_terakhir = False  # ':' berarti terakhir sesudah case/default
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
            boleh_regex = False  # string adalah nilai
            kata_terakhir = None
            kurung_kondisi_terakhir = False
            panah_sebelumnya = False
            sesudah_terminator = False
            kolon_case_terakhir = False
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
            boleh_regex = False  # template adalah nilai
            kata_terakhir = None
            kurung_kondisi_terakhir = False
            panah_sebelumnya = False
            sesudah_terminator = False
            kolon_case_terakhir = False
        elif teks[i] == "/":
            # '/' tunggal (komentar '//'/'/*' sudah ditangani di atas):
            # regex bila token sebelumnya tak mengakhiri ekspresi,
            # pembagian bila sebaliknya.
            if boleh_regex:
                keluar.append(" ")
                i += 1
                dalam_kelas = False  # di dalam [...] '/' tak menutup
                awal_kelas = False  # ']' pertama di kelas = anggota
                while i < n:
                    c = teks[i]
                    if c == "\n":
                        # Regex tak tertutup: berhenti di baris ini.
                        break
                    if c == "\\":
                        keluar.append("  ")
                        i += 2
                        awal_kelas = False
                        continue
                    if c == "[" and not dalam_kelas:
                        dalam_kelas = True
                        awal_kelas = True
                    elif c == "]" and dalam_kelas:
                        if awal_kelas:
                            awal_kelas = False
                        else:
                            dalam_kelas = False
                    elif c == "/" and not dalam_kelas:
                        keluar.append(" ")
                        i += 1
                        break
                    elif dalam_kelas:
                        awal_kelas = False
                    keluar.append(" ")
                    i += 1
                # Flag sesudah regex (g/i/m/s/u/y) ikut dikupas.
                while i < n and teks[i].isalpha():
                    keluar.append(" ")
                    i += 1
                boleh_regex = False  # regex adalah nilai
                kata_terakhir = None
                kurung_kondisi_terakhir = False
                panah_sebelumnya = False
                sesudah_terminator = False
                kolon_case_terakhir = False
            else:
                keluar.append("/")
                i += 1
                boleh_regex = True  # pembagian: operan diharapkan
                kata_terakhir = None
                kurung_kondisi_terakhir = False
                panah_sebelumnya = False
                sesudah_terminator = False
                kolon_case_terakhir = False
        elif teks[i].isalpha() or teks[i] in "_$":
            awal = i
            i += 1
            while i < n and (teks[i].isalnum() or teks[i] in "_$"):
                i += 1
            kata = teks[awal:i]
            keluar.append(kata)
            boleh_regex = kata in KATA_KUNCI_AWAL_EKSPRESI
            # Kata terakhir diingat apa adanya (termasuk komentar/
            # spasi sesudahnya yang tak meresetnya): '(' berikut
            # memakainya untuk vonis kondisi pernyataan (#2074).
            kata_terakhir = kata
            kurung_kondisi_terakhir = False
            panah_sebelumnya = False
            sesudah_terminator = False
            kolon_case_terakhir = False
            # 'case'/'default' hanya menandai bila bukan properti
            # ('x.case'): lacak mundur ke karakter berarti sebelum
            # kata ini — titik berarti akses properti, bukan switch.
            if kata in ("case", "default"):
                j = awal - 1
                while j >= 0 and teks[j] in " \t\r\n":
                    j -= 1
                if not (j >= 0 and teks[j] == "."):
                    sesudah_case = True
        elif teks[i].isdigit() or (teks[i] == "."
                                   and i + 1 < n
                                   and teks[i + 1].isdigit()):
            # Angka (heks/bin/oktal/desimal + eksponen); '.' di sini
            # hanya angka desimal ('.5'), bukan akses anggota.
            if teks[i] == "0" and i + 1 < n and teks[i + 1] in "xXbBoO":
                keluar.append(teks[i])
                keluar.append(teks[i + 1])
                i += 2
                while i < n and (teks[i].isalnum() or teks[i] == "_"):
                    keluar.append(teks[i])
                    i += 1
            else:
                while i < n and (teks[i].isdigit() or teks[i] == "_"):
                    keluar.append(teks[i])
                    i += 1
                if (i < n and teks[i] == "." and i + 1 < n
                        and teks[i + 1].isdigit()):
                    keluar.append(".")
                    i += 1
                    while i < n and (teks[i].isdigit() or teks[i] == "_"):
                        keluar.append(teks[i])
                        i += 1
                if i < n and teks[i] in "eE":
                    j = i + 1
                    if j < n and teks[j] in "+-":
                        j += 1
                    if j < n and teks[j].isdigit():
                        while i < j:
                            keluar.append(teks[i])
                            i += 1
                        while i < n and (teks[i].isdigit()
                                         or teks[i] == "_"):
                            keluar.append(teks[i])
                            i += 1
            boleh_regex = False  # angka adalah nilai
            kata_terakhir = None
            kurung_kondisi_terakhir = False
            panah_sebelumnya = False
            sesudah_terminator = False
            kolon_case_terakhir = False
        elif teks[i] == "{":
            # Literal objek vs blok (issue #2096): vonis dari token
            # sebelumnya. Awal pernyataan, kata kunci blok, ')'
            # kondisi, ':' case, atau '=>' berarti blok; '{'
            # sesudah const/let/var berarti destrukturisasi (nilai);
            # selebihnya posisi ekspresi berarti literal objek.
            if sesudah_terminator:
                objek = False
            elif kata_terakhir in ("else", "do", "try", "finally",
                                   "catch"):
                objek = False
            elif kurung_kondisi_terakhir:
                objek = False
            elif kolon_case_terakhir:
                objek = False
            elif panah_sebelumnya:
                objek = False
            elif kata_terakhir in ("const", "let", "var"):
                objek = True
            elif boleh_regex:
                objek = True
            else:
                objek = False
            tumpukan_kurawal.append(objek)
            keluar.append("{")
            i += 1
            if tutup == "}":
                dalam += 1
            boleh_regex = True  # pembuka: operan diharapkan
            kata_terakhir = None
            kurung_kondisi_terakhir = False
            panah_sebelumnya = False
            sesudah_terminator = False
            kolon_case_terakhir = False
        elif teks[i] == "}":
            # Penutup objek = nilai ('/' sesudahnya pembagian),
            # penutup blok = pernyataan baru ('/' sesudahnya regex).
            # '}' yatim (tanpa pasangan) tetap dibaca penutup blok.
            if tumpukan_kurawal:
                objek = tumpukan_kurawal.pop()
                boleh_regex = not objek
                sesudah_terminator = not objek
            else:
                boleh_regex = True
                sesudah_terminator = True
            keluar.append("}")
            i += 1
            if tutup == "}" and dalam > 0:
                dalam -= 1
            kata_terakhir = None
            kurung_kondisi_terakhir = False
            panah_sebelumnya = False
            kolon_case_terakhir = False
        elif teks[i] in "+-" and i + 1 < n and teks[i + 1] == teks[i]:
            # '++'/'--': pascafik bila sesudah nilai (boleh_regex
            # tetap False), prefik bila sesudah operator (tetap True).
            keluar.append(teks[i])
            keluar.append(teks[i + 1])
            i += 2
            kata_terakhir = None
            kurung_kondisi_terakhir = False
            panah_sebelumnya = False
            sesudah_terminator = False
            kolon_case_terakhir = False
        else:
            c = teks[i]
            keluar.append(c)
            i += 1
            if c == "(":
                # Ingat apakah kurung ini membuka kondisi pernyataan:
                # hanya kata kunci if/for/while/switch/catch tepat
                # sebelumnya yang menandainya (komentar/spasi di
                # antaranya tak mereset kata terakhir). '(' lain —
                # pemanggilan, grup, parameter fungsi — bukan kondisi.
                tumpukan_kurung.append(
                    kata_terakhir in KATA_KUNCI_KONDISI_PERNYATAAN)
                boleh_regex = True  # pembuka: operan diharapkan
                kata_terakhir = None
                kurung_kondisi_terakhir = False
                panah_sebelumnya = False
                sesudah_terminator = False
                kolon_case_terakhir = False
            elif c == ")":
                # Penutup kondisi pernyataan -> pernyataan baru boleh
                # diawali regex; penutup lain (pemanggilan/grup, atau
                # ')' yatim tanpa pasangan) -> nilai selesai, '/'
                # sesudahnya pembagian. Tumpukan menjamin kurung
                # bersarang dinilai per pasangannya sendiri:
                # `if (f(x)) /re/` memakai pasangan luar (if), bukan
                # pasangan dalam (pemanggilan f).
                if tumpukan_kurung:
                    boleh_regex = tumpukan_kurung.pop()
                else:
                    boleh_regex = False
                # Vonis kondisi ini dipakai '{' berikut (blok sesudah
                # kondisi); token berarti lain sesudahnya meresetnya.
                kurung_kondisi_terakhir = boleh_regex
                kata_terakhir = None
                panah_sebelumnya = False
                sesudah_terminator = False
                kolon_case_terakhir = False
            elif c == "]":
                boleh_regex = False  # penutup: nilai selesai
                kata_terakhir = None
                kurung_kondisi_terakhir = False
                panah_sebelumnya = False
                sesudah_terminator = False
                kolon_case_terakhir = False
            elif c in " \t\r\n":
                pass  # spasi tak mengubah token sebelumnya
            else:
                # Operator/pembuka lain: operan diharapkan sesudahnya.
                boleh_regex = True
                kata_terakhir = None
                kurung_kondisi_terakhir = False
                if c == ":":
                    # ':' sesudah case/default menandai blok berikut;
                    # ':' lain (objek/ternari) membersihkan tanda itu.
                    kolon_case_terakhir = sesudah_case
                    sesudah_case = False
                    sesudah_terminator = False
                else:
                    kolon_case_terakhir = False
                    sesudah_terminator = (c == ";")
                    if c == ";":
                        sesudah_case = False
                # '=>' (tanda '=' tepat sebelum '>') menandai badan
                # blok arrow berikut; '>=' dan '> ' biasa bukan panah.
                panah_sebelumnya = (c == ">" and i >= 2
                                    and teks[i - 2] == "=")
    return i


def kupas_js_html(teks):
    """Kupas string/komentar dari dokumen HTML+JS; jaga nomor baris.

    Teks di LUAR <script> diblanko (issue #2412): dulu disalin
    apa adanya sehingga sebutan definisi di teks dokumentasi /
    isi <style> ikut terhitung — doc-text saja memberi hitungan
    1 (fail-open) dan doc-text + definisi nyata memberi 2.
    Panjang + newline dipertahankan (posisi 1:1). Tag pembuka
    script dibaca sadar kutip: `>` di dalam nilai atribut
    (data-x="a>b") tak mengakhiri tag.
    """
    keluar = []
    i, n = 0, len(teks)
    while i < n:
        if (teks[i:i + 7].lower() == "<script"
                and (i + 7 >= n or teks[i + 7] in " \t\r\n/>")):
            kutip = None
            while i < n:
                c = teks[i]
                keluar.append("\n" if c == "\n" else " ")
                i += 1
                if kutip:
                    if c == kutip:
                        kutip = None
                elif c in "\"'":
                    kutip = c
                elif c == ">":
                    break
            i = _kupas_js(teks, i, n, keluar)
        else:
            keluar.append("\n" if teks[i] == "\n" else " ")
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
    escape di dalam string yang dikupas tak boleh jadi definisi.
    Bentuk kurung/defineProperty (issue #2153) dihitung terpisah
    dari teks mentah dengan penjaga posisi-di-kode atas kupasan
    (lihat _pola_fmtdate_subskrip): kupasan mempertahankan
    posisi 1:1, jadi awal kandidat yang jatuh di string/komentar
    sudah berupa spasi dan dilewati. Alias objek global (issue
    #2218/#2413): kandidat atas pengenal apa pun dinilai
    sasarannya per posisi + ruang lingkup dari kupasan
    (`const target = window` → `Object.assign(target, {fmtDate})`
    sesudah ikatan itu ikut terhitung)."""
    kupas = kupas_js_html(teks)
    bersih = _normalkan_escape_unicode(kupas)
    jumlah = len(re.findall(POLA_DEFINISI_FMTDATE, bersih))
    # Kandidat subskrip/assign atas pengenal apa pun; sasaran
    # dinilai per posisi+ruang lingkup (issue #2413), bukan
    # himpunan alias global tanpa urutan seperti dulu.
    pola = _pola_fmtdate_subskrip(r"([A-Za-z_$][\w$]*)")
    ikatan = _ikatan_alias(kupas)
    blok = _blok_kurawal(kupas)
    for cocok in pola.finditer(teks):
        awal = cocok.start()
        if awal >= len(kupas) or kupas[awal] == " ":
            continue
        target = next((g for g in cocok.groups() if g), None)
        if target and _alias_pada(ikatan, blok, target, awal):
            jumlah += 1
    return jumlah


# Kasus self-test (issue #2047): (nama, cuplikan, hitungan harap).
# Pembagian sengaja diletakkan SEBELUM definisi: bila '/' salah
# dibaca sebagai regex, kupasan menelan definisi dan hitungan jatuh.
KASUS_SELF_TEST = (
    ("definisi saja",
     "<script>\nfunction fmtDate(ms) { return ms; }\n</script>\n", 1),
    ("definisi + regex sebutan (issue #2047)",
     "<script>\nfunction fmtDate(ms) { return ms; }\n"
     "const re = /fmtDate = 5/;\n</script>\n", 1),
    ("regex saja tanpa definisi",
     "<script>\nconst re = /fmtDate = 5/;\n</script>\n", 0),
    ("string sebutan tetap dikupas",
     "<script>\nfunction fmtDate(ms) { return ms; }\n"
     "const s = 'fmtDate = 5';\n</script>\n", 1),
    ("pembagian sesudah nama",
     "<script>\nconst q = a / b;\n"
     "function fmtDate(ms) { return ms; }\n</script>\n", 1),
    ("pembagian sesudah angka",
     "<script>\nconst q = total / 1024;\n"
     "function fmtDate(ms) { return ms; }\n</script>\n", 1),
    ("pembagian sesudah kurung",
     "<script>\nconst q = (a + b) / c;\n"
     "function fmtDate(ms) { return ms; }\n</script>\n", 1),
    ("pembagian sesudah ++",
     "<script>\nconst q = n++ / 2;\n"
     "function fmtDate(ms) { return ms; }\n</script>\n", 1),
    ("regex sesudah return",
     "<script>\nfunction f(s) { return /fmtDate = 5/.test(s); }\n"
     "</script>\n", 0),
    ("regex sesudah ( di split",
     "<script>\nconst p = s.split(/fmtDate = 5/);\n</script>\n", 0),
    ("regex kelas karakter",
     "<script>\nconst re = /[/]fmtDate = 5/;\n</script>\n", 0),
    ("regex escape garis miring",
     "<script>\nconst re = /fmtDate = 5\\/x/;\n</script>\n", 0),
    ("regex ber-flag",
     "<script>\nconst re = /fmtDate = 5/gi;\n</script>\n", 0),
    ("regex di ekspresi template",
     "<script>\nconst s = `${/fmtDate = 5/.test(x)}`;\n</script>\n", 0),
    ("regex sesudah blok }",
     "<script>\nif (x) { y(); } /fmtDate = 5/.test(z);\n</script>\n", 0),
    ("regex sesudah ) kondisi if (issue #2074)",
     "<script>\nif ('x' in y) /fmtDate = 5/.test(z);\n</script>\n", 0),
    ("regex sesudah ) kondisi for (issue #2074)",
     "<script>\nfor (let i = 0; i < 3; i++) /fmtDate = 5/.test(z);\n"
     "</script>\n", 0),
    ("regex sesudah ) kondisi while (issue #2074)",
     "<script>\nwhile (x) /fmtDate = 5/.test(z);\n</script>\n", 0),
    ("regex sesudah ) kondisi if bersarang pemanggilan (issue #2074)",
     "<script>\nif (f(x)) /fmtDate = 5/.test(z);\n</script>\n", 0),
    ("pembagian sesudah ) pemanggilan tetap benar (issue #2074)",
     "<script>\nconst q = f(x) / c;\n"
     "function fmtDate(ms) { return ms; }\n</script>\n", 1),
    ("regex kelas ] pertama anggota, definisi sesudahnya",
     "<script>\nconst re = /[]/fmtDate = 5/;\n"
     "function fmtDate(ms) { return ms; }\n</script>\n", 1),
    ("regex tak tertutup tak menelan definisi",
     "<script>\nconst re = /fmtDate = 5;\n"
     "function fmtDate(ms) { return ms; }\n</script>\n", 1),
    ("definisi const tetap terhitung",
     "<script>\nconst fmtDate = ms => ms;\n</script>\n", 1),
    ("definisi let tetap terhitung",
     "<script>\nlet fmtDate = function(ms) { return ms; };\n</script>\n", 1),
    ("definisi telanjang tetap terhitung",
     "<script>\nfmtDate = ms => ms;\n</script>\n", 1),
    ("dua definisi sah tetap tertangkap",
     "<script>\nfunction fmtDate(ms) { return ms; }\n"
     "const fmtDate = ms => ms;\n</script>\n", 2),
    ("pembagian sesudah literal objek sebaris, dua definisi (issue #2096)",
     "<script>\nconst q = {a: 1} / 2; function fmtDate(a) { return a; }\n"
     "function fmtDate(b) { return b; }\n</script>\n", 2),
    ("pembagian sesudah literal objek sebaris, satu definisi (issue #2096)",
     "<script>\nconst q = {a: 1} / 2; function fmtDate(a) { return a; }\n"
     "</script>\n", 1),
    ("pembagian sesudah literal objek, definisi baris berikut (issue #2096)",
     "<script>\nconst q = {a: 1} / 2;\n"
     "function fmtDate(ms) { return ms; }\n</script>\n", 1),
    ("pembagian sesudah literal objek bersarang (issue #2096)",
     "<script>\nconst q = {a: {b: 1}} / 2;\n"
     "function fmtDate(ms) { return ms; }\n</script>\n", 1),
    ("pembagian sesudah literal objek argumen panggilan (issue #2096)",
     "<script>\nconst q = f({a: 1}) / 2;\n"
     "function fmtDate(ms) { return ms; }\n</script>\n", 1),
    ("pembagian sesudah literal objek di return (issue #2096)",
     "<script>\nfunction f() { return {a: 1} / 2; }\n"
     "function fmtDate(ms) { return ms; }\n</script>\n", 1),
    ("pembagian sesudah literal objek lalu regex (issue #2096)",
     "<script>\nconst q = {a: 1} / 2;\nconst re = /fmtDate = 5/;\n"
     "function fmtDate(ms) { return ms; }\n</script>\n", 1),
    ("regex sesudah blok awal pernyataan tetap dikupas (issue #2096)",
     "<script>\n{ let x = 1; } /fmtDate = 5/.test(z);\n</script>\n", 0),
    ("regex sesudah blok else tetap dikupas (issue #2096)",
     "<script>\nif (x) y(); else { z(); } /fmtDate = 5/.test(w);\n"
     "</script>\n", 0),
    ("regex sesudah blok case tetap dikupas (issue #2096)",
     "<script>\nswitch (x) { case 1: { y(); } /fmtDate = 5/.test(z); }\n"
     "</script>\n", 0),
    ("pembagian sesudah destrukturisasi (issue #2096)",
     "<script>\nconst {a} = {b: 1} / 2;\n"
     "function fmtDate(ms) { return ms; }\n</script>\n", 1),
    ("pembagian sesudah akses anggota literal objek (issue #2096)",
     "<script>\nconst q = {a: 1}.a / 2;\n"
     "function fmtDate(ms) { return ms; }\n</script>\n", 1),
    # Definisi kurung / defineProperty (issue #2153): bentuk-bentuk
    # ini dulu buta total (function + salah satunya tetap hitung 1).
    ("definisi kurung ganda + function (issue #2153)",
     "<script>\nfunction fmtDate(ms) { return ms; }\n"
     "window[\"fmtDate\"] = ms => ms;\n</script>\n", 2),
    ("definisi kurung tunggal + function (issue #2153)",
     "<script>\nfunction fmtDate(ms) { return ms; }\n"
     "window['fmtDate'] = ms => ms;\n</script>\n", 2),
    ("defineProperty + function (issue #2153)",
     "<script>\nfunction fmtDate(ms) { return ms; }\n"
     "Object.defineProperty(window, \"fmtDate\", {value: ms => ms});\n"
     "</script>\n", 2),
    ("globalThis kurung + function (issue #2153)",
     "<script>\nfunction fmtDate(ms) { return ms; }\n"
     "globalThis[\"fmtDate\"] = ms => ms;\n</script>\n", 2),
    ("definisi kurung saja (issue #2153)",
     "<script>\nwindow[\"fmtDate\"] = ms => ms;\n</script>\n", 1),
    ("banding kurung bukan definisi (issue #2153)",
     "<script>\nfunction fmtDate(ms) { return ms; }\n"
     "if (window[\"fmtDate\"] == f) { x(); }\n</script>\n", 1),
    ("kurung di dalam string tetap dikupas (issue #2153)",
     "<script>\nfunction fmtDate(ms) { return ms; }\n"
     "const s = 'window[\"fmtDate\"] = 5';\n</script>\n", 1),
    ("kurung di dalam komentar tetap dikupas (issue #2153)",
     "<script>\nfunction fmtDate(ms) { return ms; }\n"
     "// window[\"fmtDate\"] = 5\n</script>\n", 1),
    ("defineProperty nama lain bukan definisi (issue #2153)",
     "<script>\nfunction fmtDate(ms) { return ms; }\n"
     "Object.defineProperty(window, \"other\", {value: 1});\n"
     "</script>\n", 1),
    # Bentuk standar lain (issue #2187): keempatnya dulu buta
    # total (function + salah satunya tetap hitung 1).
    ("definisi kurung self + function (issue #2187)",
     "<script>\nfunction fmtDate(ms) { return ms; }\n"
     "self[\"fmtDate\"] = ms => ms;\n</script>\n", 2),
    ("definisi kurung this + function (issue #2187)",
     "<script>\nfunction fmtDate(ms) { return ms; }\n"
     "this[\"fmtDate\"] = ms => ms;\n</script>\n", 2),
    ("Object.assign + function (issue #2187)",
     "<script>\nfunction fmtDate(ms) { return ms; }\n"
     "Object.assign(window, {fmtDate: ms => ms});\n</script>\n", 2),
    ("Object.defineProperties + function (issue #2187)",
     "<script>\nfunction fmtDate(ms) { return ms; }\n"
     "Object.defineProperties(window, {fmtDate: {value: ms => ms}});\n"
     "</script>\n", 2),
    ("defineProperty self + function (issue #2187)",
     "<script>\nfunction fmtDate(ms) { return ms; }\n"
     "Object.defineProperty(self, \"fmtDate\", {value: ms => ms});\n"
     "</script>\n", 2),
    ("Object.assign saja (issue #2187)",
     "<script>\nObject.assign(window, {fmtDate: ms => ms});\n</script>\n", 1),
    ("banding kurung self bukan definisi (issue #2187)",
     "<script>\nfunction fmtDate(ms) { return ms; }\n"
     "if (self[\"fmtDate\"] == f) { x(); }\n</script>\n", 1),
    ("assign di dalam string tetap dikupas (issue #2187)",
     "<script>\nfunction fmtDate(ms) { return ms; }\n"
     "const s = 'Object.assign(window, {fmtDate: 1})';\n</script>\n", 1),
    ("assign target lain bukan definisi (issue #2187)",
     "<script>\nfunction fmtDate(ms) { return ms; }\n"
     "Object.assign(other, {fmtDate: 1});\n</script>\n", 1),
    ("assign nama lain bukan definisi (issue #2187)",
     "<script>\nfunction fmtDate(ms) { return ms; }\n"
     "Object.assign(window, {other: 1});\n</script>\n", 1),
    ("assign fmtDate sebagai nilai bukan definisi (issue #2187)",
     "<script>\nfunction fmtDate(ms) { return ms; }\n"
     "Object.assign(window, {other: fmtDate});\n</script>\n", 1),
    ("defineProperties nama lain bukan definisi (issue #2187)",
     "<script>\nfunction fmtDate(ms) { return ms; }\n"
     "Object.defineProperties(window, {other: {value: 1}});\n"
     "</script>\n", 1),
    ("assign kunci kedua + function (issue #2187)",
     "<script>\nfunction fmtDate(ms) { return ms; }\n"
     "Object.assign(window, {other: 1, fmtDate: ms => ms});\n</script>\n", 2),
    ("assign kunci berkutip + function (issue #2187)",
     "<script>\nfunction fmtDate(ms) { return ms; }\n"
     "Object.assign(window, {\"fmtDate\": ms => ms});\n</script>\n", 2),
    ("defineProperty di dalam string tetap dikupas (issue #2153)",
     "<script>\nfunction fmtDate(ms) { return ms; }\n"
     "const s = 'Object.defineProperty(window, \"fmtDate\", {})';\n"
     "</script>\n", 1),
    # Alias objek global (issue #2218): definisi lewat alias dulu
    # buta total (function + salah satunya tetap hitung 1).
    ("Object.assign via alias saja (issue #2218)",
     "<script>\nconst target = window;\n"
     "Object.assign(target, {fmtDate: ms => ms});\n</script>\n", 1),
    ("kurung via alias saja (issue #2218)",
     "<script>\nconst t = window; t[\"fmtDate\"] = ms => ms;\n</script>\n", 1),
    ("defineProperty via alias saja (issue #2218)",
     "<script>\nconst t = globalThis;\n"
     "Object.defineProperty(t, \"fmtDate\", {value: ms => ms});\n"
     "</script>\n", 1),
    ("alias berantai saja (issue #2218)",
     "<script>\nconst a = window; const b = a;\n"
     "Object.assign(b, {fmtDate: ms => ms});\n</script>\n", 1),
    ("alias ditimpa bukan definisi (issue #2218)",
     "<script>\nfunction fmtDate(ms) { return ms; }\n"
     "const t = window; t = {}; Object.assign(t, {fmtDate: 1});\n"
     "</script>\n", 1),
    ("alias di dalam string bukan definisi (issue #2218)",
     "<script>\nfunction fmtDate(ms) { return ms; }\n"
     "const s = 'const t = window; Object.assign(t, {fmtDate: 1})';\n"
     "</script>\n", 1),
    ("dua definisi: function + assign via alias (issue #2218)",
     "<script>\nfunction fmtDate(ms) { return ms; }\n"
     "const t = window; Object.assign(t, {fmtDate: ms => ms});\n"
     "</script>\n", 2),
    ("alias anggota window.foo bukan definisi (issue #2218)",
     "<script>\nfunction fmtDate(ms) { return ms; }\n"
     "const t = window.foo; Object.assign(t, {fmtDate: 1});\n"
     "</script>\n", 1),
    # Teks luar script + bentuk definisi buta/FP (issue #2412).
    ("doc-text saja bukan definisi (issue #2412)",
     "<p>function fmtDate(a) {}</p>\n", 0),
    ("doc-text + definisi nyata (issue #2412)",
     "<p>function fmtDate(a) {}</p>\n"
     "<script>function fmtDate(ms) { return ms; }</script>\n", 1),
    ("isi style bukan definisi (issue #2412)",
     "<style>/* function fmtDate(a) {} */</style>\n"
     "<script>function fmtDate(ms) { return ms; }</script>\n", 1),
    ("generator + function (issue #2412)",
     "<script>function fmtDate(a) { return a; }\n"
     "function* fmtDate(b) { yield b; }</script>\n", 2),
    ("class + function (issue #2412)",
     "<script>function fmtDate(a) { return a; }\n"
     "class fmtDate {}</script>\n", 2),
    ("destrukturisasi objek + function (issue #2412)",
     "<script>function fmtDate(a) { return a; }\n"
     "const {fmtDate: fmtDate} = x;</script>\n", 2),
    ("destrukturisasi telanjang + function (issue #2412)",
     "<script>function fmtDate(a) { return a; }\n"
     "({fmtDate} = x);</script>\n", 2),
    ("destrukturisasi array + function (issue #2412)",
     "<script>function fmtDate(a) { return a; }\n"
     "[fmtDate] = x;</script>\n", 2),
    ("penugasan majemuk + function (issue #2412)",
     "<script>function fmtDate(a) { return a; }\n"
     "fmtDate += x;</script>\n", 2),
    ("Reflect.set + function (issue #2412)",
     "<script>function fmtDate(a) { return a; }\n"
     "Reflect.set(window, 'fmtDate', x);</script>\n", 2),
    ("kunci terhitung assign + function (issue #2412)",
     "<script>function fmtDate(a) { return a; }\n"
     "Object.assign(window, {['fmtDate']: x});</script>\n", 2),
    ("getter assign + function (issue #2412)",
     "<script>function fmtDate(a) { return a; }\n"
     "Object.assign(window, {get fmtDate() { return x; }});</script>\n", 2),
    ("assign sesudah objek bersarang + function (issue #2412)",
     "<script>function fmtDate(a) { return a; }\n"
     "Object.assign(window, {other: {x: 1}, fmtDate: x});</script>\n", 2),
    ("parameter arrow bukan definisi (issue #2412)",
     "<script>function fmtDate(a) { return a; }\n"
     "const g = fmtDate => fmtDate;</script>\n", 1),
    ("other.fmtDate bukan definisi (issue #2412)",
     "<script>function fmtDate(a) { return a; }\n"
     "other.fmtDate = x;</script>\n", 1),
    ("window.fmtDate definisi (issue #2412)",
     "<script>window.fmtDate = x;</script>\n", 1),
    ("atribut script ber-> dalam kutip (issue #2412)",
     '<script data-x="a>b">function fmtDate(a) { return a; }</script>\n', 1),
    # Alias per urutan/ruang lingkup (issue #2413).
    ("assign sebelum ikatan alias bukan definisi (issue #2413)",
     "<script>function fmtDate(a) { return a; }\n"
     "Object.assign(t, {fmtDate: 1}); const t = window;</script>\n", 1),
    ("ikatan ulang di fungsi tak membatalkan alias luar (issue #2413)",
     "<script>function fmtDate(a) { return a; }\n"
     "const t = window; function f() { t = {}; }\n"
     "Object.assign(t, {fmtDate: 1});</script>\n", 2),
    ("alias lewat koma deklarasi (issue #2413)",
     "<script>let a = 1, t = window;\n"
     "Object.assign(t, {fmtDate: 1});</script>\n", 1),
    ("alias lewat kurung (issue #2413)",
     "<script>(t = window);\n"
     "Object.assign(t, {fmtDate: 1});</script>\n", 1),
    ("alias blok saudara bukan definisi (issue #2413)",
     "<script>function fmtDate(a) { return a; }\n"
     "function f() { const t = window; }\n"
     "function g() { Object.assign(t, {fmtDate: 1}); }</script>\n", 1),
    ("alias dalam fungsi dipakai di fungsi sama (issue #2413)",
     "<script>function f() { const t = window;\n"
     "Object.assign(t, {fmtDate: 1}); }</script>\n", 1),
)


def _self_test():
    """Jalankan probe hitung fmtDate; keluar 1 bila ada yang meleset."""
    gagal = 0
    for nama, teks, harap in KASUS_SELF_TEST:
        dapat = hitung_definisi_fmt_date(teks)
        if dapat != harap:
            print("GAGAL: %s -> %d (harap %d)" % (nama, dapat, harap))
            gagal += 1
    if gagal:
        print("SELF TEST GAGAL: %d dari %d kasus meleset"
              % (gagal, len(KASUS_SELF_TEST)))
        return 1
    print("SELF TEST LOLOS: %d kasus" % len(KASUS_SELF_TEST))
    return 0


if __name__ == "__main__":
    if len(sys.argv) == 2 and sys.argv[1] == "--self-test":
        sys.exit(_self_test())
    if len(sys.argv) != 2:
        print("pakai: python3 tools/kupas_js_html.py <berkas> | --self-test",
              file=sys.stderr)
        sys.exit(2)
    with open(sys.argv[1], encoding="utf-8", errors="replace") as f:
        print(hitung_definisi_fmt_date(f.read()))
