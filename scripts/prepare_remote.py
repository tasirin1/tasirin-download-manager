#!/usr/bin/env python3
"""Siapkan & periksa remote web (dipakai lokal dan CI).

Mode:
  python3 scripts/prepare_remote.py            -> regenerasi remote.html (minified)
                                                 dari remote.src.html (readable).
  python3 scripts/prepare_remote.py --check    -> verifikasi sinkron, node --check,
                                                 larangan kata Indonesia pada UI,
                                                 dan smoke test alur upload
                                                 (scripts/upload_smoke_test.js).
                                                 (exit 1 bila ada masalah)
  python3 scripts/prepare_remote.py --self-test -> probe guard i18n
                                                 (isi regex/komentar vs string
                                                 UI, lihat KASUS_SELF_TEST_I18N).

Saklar DM_SKIP_UPLOAD_SMOKE=1 melewatkan smoke test pada --check
(issue #1809): smoke MENGEKSEKUSI skrip halaman remote.src.html di
node, jadi ia tak boleh berjalan atas kode PR yang belum tepercaya
(job verify pull_request_target menyetel saklar ini). Smoke tetap
wajib hijau pada kode tepercaya: lokal dan build CI.
"""
import html
import os
import re
import subprocess
import sys
import tempfile
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
SRC = ROOT / "remote.src.html"
OUT = ROOT / "app" / "src" / "main" / "assets" / "remote.html"
VALUES_DIR = ROOT / "app" / "src" / "main" / "res" / "values"
RES_DIR = ROOT / "app" / "src" / "main" / "res"
LAYOUT_DIR = RES_DIR / "layout"
MENU_DIR = RES_DIR / "menu"
JAVA_DIR = ROOT / "app" / "src" / "main" / "java"

# Penutup elemen mentah HTML (issue #2849): nama tag boleh diikuti
# whitespace dan/atau garis miring sebelum > (</script >,
# </script/>, </script\n> semua menutup elemen di browser), jadi
# pola yang menuntut penutup persis </script> membuat blok varian
# itu tak diperisai minifier, tak di-node-check, dan tak dinilai
# guard asumsi/content. Satu konstanta bersama agar semua pola
# di berkas ini mengenal bentuk yang sama.
# Penutup juga boleh ber-atribut (issue #2921): sesudah whitespace
# tokenizer HTML masuk keadaan before-attribute-name dan > tetap
# menerbitkan end tag, jadi </script foo> dan
# </script foo="a>b"> menutup elemen persis seperti bentuk polos.
# Ekor pola di bawah meniru tata bahasa atribut itu: nama atribut,
# nilai terkutip (boleh memuat >), nilai tak terkutip, atribut
# yang menempel sesudah nilai terkutip, dan pemisah garis miring.
# Whitespace-nya kelas HTML persis (tab/LF/FF/CR/spasi), bukan \s
# Python yang juga menerima VT/NBSP — karakter itu meneruskan
# nama tag di browser sehingga tak menutup elemen.
_ATRIBUT_PENUTUP = (
    r"(?:[^ \t\n\f\r/>=]+"
    r"(?:[ \t\n\f\r]*=[ \t\n\f\r]*"
    r"(?:\"[^\"]*\"|'[^']*'|[^ \t\n\f\r>]*))?"
    r"|=[^ \t\n\f\r/>=]*)"
)
_EKOR_PENUTUP = (
    r"(?:(?:[ \t\n\f\r/]+|(?<=[\"']))" + _ATRIBUT_PENUTUP + r")*"
    r"[ \t\n\f\r/]*>"
)
_PENUTUP_SCRIPT = r"</script" + _EKOR_PENUTUP
_PENUTUP_STYLE = r"</style" + _EKOR_PENUTUP
# Ekor tag pembuka sadar kutip (issue #3019): [^>]* lama memotong
# tag pada '>' di dalam nilai atribut terkutip (data-x="a>b")
# sehingga atribut sesudahnya (termasuk type=) tak terbaca.
_EKOR_TAG_BUKA = r"(?:[^>\"']|\"[^\"]*\"|'[^']*')*>"


class BerkasTakTerbaca(Exception):
    """Berkas sumber tak bisa dibaca sebagai UTF-8 (issue #715)."""


def read_utf8(path) -> str:
    # Vonis bernama untuk berkas non-UTF-8 / tak terbaca (issue #715):
    # dulu read_text mentah meledak jadi traceback UnicodeDecodeError
    # tanpa menyebut berkasnya, dan seluruh --check gugur tanpa vonis.
    try:
        return path.read_text(encoding="utf-8")
    except (UnicodeDecodeError, OSError) as exc:
        raise BerkasTakTerbaca(
            "berkas tak terbaca sebagai UTF-8: "
            + str(path.relative_to(ROOT))
            + f" ({exc.__class__.__name__})"
        ) from exc

# Kata Indonesia yang tidak boleh muncul di string UI (guard i18n).
BANNED_ID = [
    "belum", "ketuk", "tambah", "hapus", "batal", "jeda",
    "lanjut", "gagal", "selesai", "galeri", "pilih", "tutup",
    "simpan", "unggah", "beranda", "kembali", "muat", "unduh",
    "tidak", "lihat", "buka", "aktifkan", "pengaturan", "tentang",
    "perangkat", "memori", "kosong", "ganti", "ubah", "salin",
    "pindah", "buat", "masuk", "keluar", "kecepatan", "tersisa",
    "menunggu", "antre", "memindai", "dipilih", "dihapus", "menyelesaikan",
    "diperbarui", "diterima", "ditolak", "ditemukan", "dibuat", "diunduh",
    "diunggah", "berhasil", "terkunci", "silahkan", "mohon", "harap",
    "pastikan", "periksa", "kirim", "wajib", "opsional", "izinkan",
    "izin", "verifikasi", "pengguna", "antarmuka", "kata sandi", "penyimpanan",
    "baterai", "jaringan", "koneksi", "dimulai", "berhenti", "dihentikan",
    "memulai", "menghentikan", "dikenal", "diizinkan", "dibatasi", "dipindai",
    "berlaku", "tanpa", "sedang", "masih", "ingin", "perlu",
    "boleh", "harus", "bisa", "dapat", "unduhan", "berkas",
    "halaman", "tombol", "alamat", "sesi", "kunci", "terakhir",
    "pertama", "lainnya", "dari", "untuk", "dengan", "atau",
    "jika", "karena", "saat", "akan", "sudah", "tampilan",
    "layar", "warna", "gelap", "terang", "kamera", "mendukung",
    "menolak", "melanjutkan", "dilanjutkan", "dibatalkan", "dipause", "menyimpan",
    "bersihkan", "dibersihkan", "memperbarui", "sisa",
    "bagikan", "berbagi", "tautan", "cek",
    # Kata umum/fungsi (issue #2323): kalimat UI Indonesia utuh
    # bisa lolos hanya karena kata-katanya terlalu umum.
    "yang", "ini", "itu", "adalah", "nama", "ukuran", "jumlah",
    "waktu", "tanggal", "semua", "atur", "sandi",
]


def _penanda_placeholder(teks: str, awal: str) -> str:
    """Penanda placeholder yang tak ada di teks sumber (#3020).

    Placeholder tetap \\x01N\\x01/\\x00N\\x00 harfiah di sumber
    terbaca sebagai placeholder sungguhan saat pemulihan:
    blok terduplikasi atau IndexError. Penanda dipilih dari
    byte kontrol yang absen di sumber; bila semuanya hadir,
    penanda diperpanjang sampai absen."""
    for kode in (1, 2, 3, 4, 5, 6, 7, 8, 11, 12, 14, 15, 16, 17,
                 18, 19, 20, 21, 22, 23, 24, 25, 26, 27, 28, 29,
                 30, 31, 0):
        penanda = chr(kode)
        if penanda not in teks:
            return penanda
    penanda = awal
    while penanda in teks:
        penanda += awal
    return penanda


def minify_css(css: str) -> str:
    protected = []
    penanda = _penanda_placeholder(css, "\x00")

    def shield(text):
        protected.append(text)
        return "%s%d%s" % (penanda, len(protected) - 1, penanda)

    # Satu lintasan sadar-konteks (issue #1718): pemisahan komentar dan
    # perisai string DULU dikerjakan dua regex berurutan — buang komentar
    # dulu memakan isi string yang memuat /*...*/; lindungi string dulu
    # membuat quote di DALAM komentar membuka string palsu (komentar CSS
    # repo sendiri memuat quote). Kini satu pemindai membedakan komentar,
    # string (sadar escape), dan url()/calc() (kurung seimbang, sadar
    # quote) dalam sekali jalan, jadi kedua arah tertutup — termasuk
    # `url(` ber-quote di dalam string (dulu perisai url mendahului
    # perisai string sehingga placeholder bersarang bocor ke output).
    # shield_calc yang lama dilebur ke pemindai ini.
    out = []
    i = 0
    n = len(css)
    while i < n:
        if css.startswith("/*", i):
            end = css.find("*/", i + 2)
            if end < 0:
                # Komentar tak tertutup: regex lama (`.*?` butuh penutup)
                # tak cocok dan membiarkan teksnya utuh — pertahankan.
                out.append(css[i:])
                break
            # Komentar di antara dua karakter token (issue
            # #2278): membuangnya menyatukan token, mis.
            # `0/**/auto` -> `0auto` (tak valid). Sisipkan
            # spasi hanya bila kedua tetangga bisa menyatu;
            # `a/**/:hover` tetap majemuk tanpa spasi.
            sebelum = out[-1][-1] if out and out[-1] else ""
            sesudah = css[end + 2] if end + 2 < n else ""
            if (sebelum.isalnum() or sebelum in "%_-") and (
                sesudah.isalnum() or sesudah in "_-"
            ):
                out.append(" ")
            i = end + 2
            continue
        ch = css[i]
        if ch in "'\"":
            j = i + 1
            while j < n:
                if css[j] == "\\":
                    j += 2
                    continue
                if css[j] == ch:
                    j += 1
                    break
                j += 1
            out.append(shield(css[i:j]))
            i = j
            continue
        head12 = css[i:i + 12].lower()
        if head12.startswith((
            "url(", "calc(", "var(",
            # Fungsi matematika CSS (issue #2278): min/max/clamp
            # dkk mewajibkan spasi di sekitar + dan - seperti calc;
            # dulu hanya calc yang diperisai sehingga
            # min(10px + 5%, ...) menjadi tak valid.
            "min(", "max(", "clamp(", "round(", "mod(", "rem(",
            "sin(", "cos(", "tan(", "asin(", "acos(", "atan(",
            "atan2(", "pow(", "sqrt(", "hypot(", "log(", "exp(",
            "abs(", "sign(",
        )):
            # Nama fungsi CSS tak peka huruf (issue #1783): `Calc(`/
            # `URL(`/`Var(` kapital dulu lolos dari perisai sehingga
            # spasi wajib di sekitar + dan - di dalam Calc ikut
            # dibuang pemadatan — hasil CSS-nya tidak valid. var( kini
            # ikut diperisai (dulu hanya selamat sebagai isi calc).
            # Kurung seimbang + sadar quote (issue #1312 untuk calc:
            # regex [^)]* berhenti di kurung tutup var(--x) pertama
            # sehingga sisa ekspresi lolos dari perisai dan spasinya di
            # sekitar + dan - dibuang — calc yang dihasilkan tidak valid,
            # CSS mewajibkan spasi di sekitar + dan -).
            depth = 0
            j = i
            quote = None
            while j < n:
                c = css[j]
                if quote is not None:
                    if c == "\\":
                        j += 2
                        continue
                    if c == quote:
                        quote = None
                elif c in "'\"":
                    quote = c
                elif c == "(":
                    depth += 1
                elif c == ")":
                    depth -= 1
                    if depth == 0:
                        j += 1
                        break
                j += 1
            out.append(shield(css[i:j]))
            i = j
            continue
        out.append(ch)
        i += 1
    css = "".join(out)
    css = re.sub(r"\s+", " ", css)
    # Spasi SEBELUM kolon tak dibuang (issue #2278): `a :hover`
    # (keturunan) berbeda makna dari `a:hover` (majemuk). Spasi
    # sesudah kolon aman dibuang di deklarasi maupun selektor.
    css = re.sub(r"\s*([{};,+>~])\s*", r"\1", css)
    css = re.sub(r":\s+", ":", css)
    css = re.sub(r"\s*\{\s*", "{", css)

    def unshield(match):
        return protected[int(match.group(1))]

    css = re.sub(re.escape(penanda) + r"(\d+)" + re.escape(penanda),
                 unshield, css)
    return css.strip()


def minify_js(js: str) -> str:
    # Aman untuk sumber ini (tanpa template literal / line-continuation):
    # membuang indentasi, baris kosong, dan komentar // di awal baris tidak
    # mengubah semantik; baris dipertahankan supaya ASI (semicolon insertion)
    # tetap aman. node --check di CI memverifikasi hasilnya.
    # Baris // DI DALAM komentar blok tak dibuang (issue #2527):
    # membuangnya bisa ikut membuang penutup */ di baris itu dan
    # menggeser batas komentar sehingga kode sesudahnya tertelan
    # komentar berikutnya — sintaks tetap sah, semantik berubah
    # diam-diam. Keadaan komentar blok dilacak melintasi baris
    # dengan kesadaran string, komentar baris, DAN literal regex
    # (issue #3014): kutip di dalam regex (/'/) dulu terbaca
    # pembuka string sehingga /* sesudahnya tak tercatat dan
    # baris // */ penutupnya ikut terbuang — kode berikutnya
    # tertelan komentar. '/' regex dibedakan dari pembagian lewat
    # kategori token sebelumnya, heuristik yang sama dengan
    # _maskir_js/_buang_komentar_js_src.
    dalam_blok = []
    blok = False
    prev = ""  # "" awal | "op" operator | "val" nilai
    kata_terakhir = None
    tumpukan_kurung = []
    # Kurung kurawal objek vs blok (issue #3036): sesudah } objek
    # '/' adalah pembagian, sesudah } blok '/' bisa membuka regex.
    tumpukan_kurawal = []
    token_terakhir = ""
    i, n = 0, len(js)
    while i < n:
        if blok:
            if js.startswith("*/", i):
                blok = False
                dalam_blok.extend((False, False))
                i += 2
            else:
                dalam_blok.append(js[i] != "\n")
                i += 1
            continue
        c = js[i]
        if c in "'\"":
            # String tak melintasi baris (asumsi minify terjaga
            # check_minify_assumptions): lewati sampai kutip penutup.
            dalam_blok.append(False)
            i += 1
            while i < n and js[i] != "\n":
                dalam_blok.append(False)
                if js[i] == "\\":
                    if i + 1 < n and js[i + 1] != "\n":
                        dalam_blok.append(False)
                        i += 1
                elif js[i] == c:
                    i += 1
                    break
                i += 1
            prev = "val"
            kata_terakhir = None
            token_terakhir = "nilai"
            continue
        if js.startswith("//", i):
            while i < n and js[i] != "\n":
                dalam_blok.append(False)
                i += 1
            prev = "op"
            continue
        if js.startswith("/*", i):
            blok = True
            dalam_blok.extend((False, False))
            i += 2
            prev = "op"
            continue
        if c == "/" and prev != "val":
            # Calon literal regex: pindai sampai '/' penutup di
            # luar kelas karakter pada baris yang sama.
            j = i + 1
            in_class = False
            ok = False
            while j < n:
                ch = js[j]
                if ch == "\\":
                    j += 2
                    continue
                if ch == "\n":
                    break
                if ch == "[":
                    in_class = True
                elif ch == "]":
                    in_class = False
                elif ch == "/" and not in_class:
                    ok = True
                    j += 1
                    break
                j += 1
            if ok:
                while j < n and js[j].isalpha():
                    j += 1
                dalam_blok.extend([False] * (j - i))
                i = j
                prev = "val"
                kata_terakhir = None
                token_terakhir = "nilai"
                continue
            dalam_blok.append(False)
            i += 1
            prev = "op"
            kata_terakhir = None
            continue
        if c.isalnum() or c in "_$":
            j = i
            while j < n and (js[j].isalnum() or js[j] in "_$"):
                j += 1
            kata = js[i:j]
            dalam_blok.extend([False] * (j - i))
            prev = "op" if kata in _JS_KATA_EKSPRESI else "val"
            kata_terakhir = kata
            token_terakhir = kata
            i = j
            continue
        # Postfix ++/-- (issue #3036): a++ / c adalah pembagian;
        # heuristik lama membaca '/' sesudahnya sebagai regex
        # sehingga baris penutup komentar blok terbuang dan kode
        # sesudahnya tertelan komentar. Prefix ++a tetap operator.
        if c in "+-" and js[i + 1:i + 2] == c:
            dalam_blok.extend((False, False))
            if prev != "val":
                prev = "op"
            kata_terakhir = None
            token_terakhir = "nilai" if prev == "val" else c + c
            i += 2
            continue
        dalam_blok.append(False)
        if c == "(":
            tumpukan_kurung.append(kata_terakhir in _JS_KATA_KONDISI)
            kata_terakhir = None
            prev = "op"
            token_terakhir = "("
        elif c == ")":
            kondisi = tumpukan_kurung.pop() if tumpukan_kurung else False
            prev = "op" if kondisi else "val"
            kata_terakhir = None
            token_terakhir = "kondisi" if kondisi else "nilai"
        elif c == "]":
            prev = "val"
            kata_terakhir = None
            token_terakhir = "nilai"
        elif c == "{":
            # Objek sesudah operator/kata ekspresi; blok sesudah
            # kondisi/else/try/=>/identifier/awal pernyataan.
            objek = prev == "op" and token_terakhir not in (
                "kondisi", "=>", "else", "do", "try", "finally")
            tumpukan_kurawal.append(objek)
            prev = "op"
            kata_terakhir = None
            token_terakhir = "{"
        elif c == "}":
            objek = tumpukan_kurawal.pop() if tumpukan_kurawal else False
            prev = "val" if objek else "op"
            kata_terakhir = None
            token_terakhir = "nilai" if objek else "}"
        elif not c.isspace():
            # => adalah satu token blok, bukan operator objek.
            if c == ">" and token_terakhir == "=":
                token_terakhir = "=>"
            else:
                token_terakhir = c
            prev = "op"
            kata_terakhir = None
        i += 1
    out = []
    posisi = 0
    for line in js.split("\n"):
        awal_baris = posisi
        posisi += len(line) + 1
        stripped = line.strip()
        if not stripped:
            continue
        if stripped.startswith("//"):
            # Posisi // pertama di baris ini: di dalam komentar
            # blok atau bukan?
            geser = line.index("//")
            if not dalam_blok[awal_baris + geser]:
                continue
        out.append(stripped)
    return "\n".join(out)


# Esensi MIME JavaScript menurut spesifikasi HTML (issue #2788):
# browser mengeksekusi blok bertipe ini sebagai JS, jadi perisai
# minifier dan node --check wajib mengenal semuanya, bukan hanya
# text/javascript/ecmascript. Parameter sesudah ';' bukan bagian
# esensi (text/javascript; charset=utf-8 tetap JavaScript).
TIPE_JS = frozenset((
    "application/ecmascript", "application/javascript",
    "application/x-ecmascript", "application/x-javascript",
    "text/ecmascript", "text/javascript", "text/javascript1.0",
    "text/javascript1.1", "text/javascript1.2",
    "text/javascript1.3", "text/javascript1.4",
    "text/javascript1.5", "text/jscript", "text/livescript",
    "text/x-ecmascript", "text/x-javascript", "module",
))


def _esensi_tipe(tipe) -> str:
    return (tipe or "").split(";", 1)[0].strip().lower()


def _tipe_js(tipe) -> bool:
    """True bila blok script bertipe ini dieksekusi sebagai JS
    (tanpa type = klasik)."""
    return _esensi_tipe(tipe) in TIPE_JS or not _esensi_tipe(tipe)


def _atribut_tag_buka(tag: str) -> dict:
    """Atribut tag pembuka {nama: nilai} (issue #3019).

    Diurai sadar kutip: data-type bukan type, type= di dalam
    nilai atribut lain bukan atribut, dan '>' di dalam nilai
    terkutip tak mengakhiri tag. Atribut ganda: yang pertama
    menang, persis tokenizer HTML. Nilai di-decode entitas HTML
    (issue #3072): browser menilai type="text&#47;javascript"
    sebagai text/javascript, jadi gerbang wajib melihat nilai
    yang sama, bukan potongan di titik koma entitasnya."""
    dalam = re.sub(r"^<\s*[A-Za-z][^ \t\n\f\r/>]*", "", tag)
    atribut = {}
    i, n = 0, len(dalam)
    while i < n:
        while i < n and dalam[i] in " \t\n\f\r/":
            i += 1
        if i >= n or dalam[i] == ">":
            break
        awal = i
        while i < n and dalam[i] not in " \t\n\f\r/>=":
            i += 1
        nama = dalam[awal:i].lower()
        while i < n and dalam[i] in " \t\n\f\r":
            i += 1
        nilai = ""
        if i < n and dalam[i] == "=":
            i += 1
            while i < n and dalam[i] in " \t\n\f\r":
                i += 1
            if i < n and dalam[i] in "\"'":
                kutip = dalam[i]
                akhir = dalam.find(kutip, i + 1)
                if akhir < 0:
                    akhir = n
                nilai = dalam[i + 1:akhir]
                i = min(akhir + 1, n)
            else:
                awal_nilai = i
                while i < n and dalam[i] not in " \t\n\f\r>":
                    i += 1
                nilai = dalam[awal_nilai:i]
        if nama and nama not in atribut:
            atribut[nama] = html.unescape(nilai)
        elif not nama:
            i += 1
    return atribut


def check_minify_assumptions(src_text: str) -> list:
    """Tegakkan asumsi keamanan minify_js (issue #1069).

    Minifier baris itu membuang baris kosong, baris diawali //, dan
    seluruh indentasi. Itu hanya aman bila JS sumber TANPA template
    literal dan TANPA line-continuation di dalam string: isi string
    multi-baris bisa memuat baris kosong / baris diawali // / spasi
    penting yang akan dibuang/dipotong diam-diam, dan gerbang sinkron
    tak bisa menangkapnya (--check membandingkan OUT dengan hasil
    fungsi minify yang sama; node --check hanya memeriksa sintaks).
    Kini pelanggarannya problem bernama: backtick di blok script,
    baris berakhiran backslash (continuation), atau '<!--' di blok
    script (pola ketiga ditambah issue #1102)."""
    problems = []
    for block in re.findall(
            r"<script\b" + _EKOR_TAG_BUKA + r"(.*?)" + _PENUTUP_SCRIPT, src_text,
            re.S | re.I):
        if "`" in block:
            problems.append(
                "blok <script> memuat backtick (template literal) — "
                "minify_js tidak menjamin isi string multi-baris tetap "
                "utuh; tulis ulang tanpa template literal atau "
                "perbarui minifier dulu (issue #1069)"
            )
            break
    for block in re.findall(
            r"<script\b" + _EKOR_TAG_BUKA + r"(.*?)" + _PENUTUP_SCRIPT, src_text,
            re.S | re.I):
        for line in block.split("\n"):
            if line.rstrip().endswith("\\"):
                problems.append(
                    "blok <script> memuat baris berakhiran backslash "
                    "(line-continuation) — minify_js bisa mengubah "
                    "isi string yang dilanjutkan; hindari continuation "
                    "di dalam string (issue #1069)"
                )
    for block in re.findall(
            r"<script\b" + _EKOR_TAG_BUKA + r"(.*?)" + _PENUTUP_SCRIPT, src_text,
            re.S | re.I):
        if "<!--" in block:
            problems.append(
                "blok <script> memuat '<!--' \u2014 minify_html kini melindungi "
                "blok script dulu sebelum membuang komentar (issue #1718), "
                "tetapi '<!--' di dalam script tetap dilarang sebagai lapis "
                "kedua: hindari '<!--' di dalam script atau perbarui "
                "minifier dulu (issue #1102)"
            )
            break
    return problems


def _padatkan_spasi_antar_tag(html: str) -> str:
    """Padatkan whitespace antar-tag jadi satu spasi (issue #2322).

    Menghapusnya total mengubah render elemen inline
    (<span>a</span> <span>b</span> menyatu), dan regex lama
    `>\\s+<` menembus nilai atribut (title='a>  <b'). Pemindai
    ini sadar kutip: hanya whitespace di antara '>' penutup tag
    dan '<' pembuka tag berikutnya yang dipadatkan, jadi spasi
    render inline dipertahankan sebagai satu spasi."""
    keluar = []
    i, n = 0, len(html)
    while i < n:
        if html[i] == "<":
            # Salin satu tag utuh, sadar kutip atribut.
            j = i + 1
            kutip = None
            while j < n:
                c = html[j]
                if kutip is not None:
                    if c == kutip:
                        kutip = None
                elif c in "\"'":
                    kutip = c
                elif c == ">":
                    j += 1
                    break
                j += 1
            keluar.append(html[i:j])
            i = j
            # Whitespace sesudah tag, sebelum tag berikutnya.
            j = i
            while j < n and html[j].isspace():
                j += 1
            if j > i and j < n and html[j] == "<":
                keluar.append(" ")
                i = j
            continue
        keluar.append(html[i])
        i += 1
    return "".join(keluar)


def _buang_komentar_html(html: str) -> str:
    """Buang komentar HTML termasuk bentuk abrupt (issue #3015).

    <!--> dan <!---> komentar kosong abrupt-closing, --!>
    penutup incorrectly-closed; ketiganya mengakhiri komentar di
    browser. Komentar tak tertutup sampai EOF dibiarkan utuh
    (perilaku lama): di output ia tetap komentar."""
    keluar = []
    i = 0
    while True:
        awal = html.find("<!--", i)
        if awal < 0:
            keluar.append(html[i:])
            break
        keluar.append(html[i:awal])
        if html.startswith("<!-->", awal):
            i = awal + 5
            continue
        if html.startswith("<!--->", awal):
            i = awal + 6
            continue
        tutup_biasa = html.find("-->", awal + 4)
        tutup_salah = html.find("--!>", awal + 4)
        calon = [(pos, lebar) for pos, lebar in
                 ((tutup_biasa, 3), (tutup_salah, 4)) if pos >= 0]
        if not calon:
            keluar.append(html[awal:])
            break
        pos, lebar = min(calon)
        i = pos + lebar
    return "".join(keluar)


def minify_html(html: str) -> str:
    scripts = []
    penanda = _penanda_placeholder(html, "\x01")

    def shield_script(match):
        block = match.group(0)
        inner = re.match(
            r"(<script\b" + _EKOR_TAG_BUKA + r")(.*)(" + _PENUTUP_SCRIPT + ")", block,
                         re.S | re.I)
        if inner:
            # Hanya script JS yang di-minify (issue #2322): blok
            # type=application/json dkk isinya data, baris
            # diawali // di dalamnya bukan komentar. Atribut
            # diurai sadar kutip (issue #3019): data-type dan
            # type= di nilai atribut lain bukan type blok ini.
            tipe_js = _tipe_js(
                _atribut_tag_buka(inner.group(1)).get("type"))
            if tipe_js:
                block = (inner.group(1) + minify_js(inner.group(2))
                         + inner.group(3))
        scripts.append(block)
        return "%s%d%s" % (penanda, len(scripts) - 1, penanda)

    # Blok <script> dijaga DULU (issue #1718): dulu komentar HTML
    # dibuang sebelum blok script dilindungi — string JS yang memuat
    # <!--...--> terpotong diam-diam. Kini perisai dipasang sebelum
    # komentar dibuang, jadi isi script tak tersentuh. check_minify_
    # assumptions (#1102) tetap melarang '<!--' di script sebagai lapis
    # kedua. (Komentar yang MEMUAT teks <script>...</script> tetap
    # hilang utuh bersama komentarnya — teks itu bukan script nyata,
    # dan placeholder perisainya ikut terbuang bersama komentar.)
    html = re.sub(r"<script\b" + _EKOR_TAG_BUKA + r".*?" + _PENUTUP_SCRIPT, shield_script, html,
                  flags=re.S | re.I)
    # Blok <pre>/<textarea> ikut diperisai (issue #1784): isi keduanya
    # whitespace-signifikan (teks pra-format / nilai awal textarea),
    # jadi pemadatan antar-tag dan strip di bawah tak boleh
    # menyentuhnya — ekstrak utuh sebelum pemadatan, pulihkan
    # sesudah, persis perlakuan script. Dipasang sebelum pembuangan
    # komentar agar teks <!-- di dalam pre (konten literal, bukan
    # komentar) utuh.
    def shield_verbatim(match):
        scripts.append(match.group(0))
        return "%s%d%s" % (penanda, len(scripts) - 1, penanda)

    # Penutup pre/textarea ber-atribut menutup elemen sama seperti
    # script/style (issue #2921), jadi ekor polanya yang sama.
    # Elemen teks literal lain (issue #2970): <title> adalah
    # RCDATA dan <xmp>/<iframe>/<noembed>/<noframes>/<listing>
    # teks mentah -- bentuk <!--x--> di dalamnya teks literal,
    # bukan komentar, dan whitespace-nya tak boleh dipadatkan.
    html = re.sub(
        r"<(pre|textarea|title|xmp|iframe|noembed|noframes|listing)\b"
        + _EKOR_TAG_BUKA + r".*?</\1" + _EKOR_PENUTUP,
        shield_verbatim, html, flags=re.S | re.I)
    # <plaintext> menelan sisa dokumen sebagai teks literal.
    html = re.sub(r"<plaintext\b" + _EKOR_TAG_BUKA + r".*\Z", shield_verbatim,
                  html, flags=re.S | re.I)
    # Blok <style> diperisai sebelum komentar dibuang (issue
    # #2322): string CSS yang memuat <!--...--> dulu ikut terbuang
    # sebagai komentar HTML. Isinya di-minify_css dulu di dalam
    # perisai.
    def shield_style(match):
        scripts.append(match.group(1) + minify_css(match.group(2))
                       + match.group(3))
        return "%s%d%s" % (penanda, len(scripts) - 1, penanda)

    html = re.sub(r"(<style\b" + _EKOR_TAG_BUKA + r")(.*?)(" + _PENUTUP_STYLE + ")",
                  shield_style,
                  html, flags=re.S | re.I)
    # Komentar HTML dibuang (sumber readable tetap di remote.src.html).
    # Bentuk abrupt/incorrectly-closed (issue #3015): <!-->,
    # <!--->, dan penutup --!> adalah komentar utuh yang sah di
    # browser; regex <!--.*?--> lama tak mengenalinya dan membuang
    # isi sesudahnya sampai --> normal berikutnya.
    html = _buang_komentar_html(html)
    html = _padatkan_spasi_antar_tag(html)

    def unshield(match):
        return scripts[int(match.group(1))]

    # Pulihkan berulang (issue #2322): placeholder bisa bersarang
    # (script di dalam pre) — satu lintasan re.sub tak memindai
    # ulang teks pengganti sehingga byte kontrol bocor ke aset.
    for _ in range(len(scripts) + 1):
        baru = re.sub(re.escape(penanda) + r"(\d+)"
                      + re.escape(penanda), unshield, html)
        if baru == html:
            break
        html = baru
    return html.strip()

AFFIXES = "me|men|mem|meng|di|ter|ber|ke|pe|peng|se|dip|memp|meny|memper|menge"

# Sufiks produktif Indonesia (issue #535): tanpa grup ini pola yang
# menuntut batas kata tepat sesudah akar LOLOS untuk bentuk imperatif
# dan posesif yang justru paling alami di teks UI — Tambahkan,
# Simpankan, Hapuslah, gagalnya. Boleh BERTUMPUK sampai tiga (issue
# #539/#549: Tambahkanlah, Tambahkannya, tambahkannyalah) dan daftarnya
# memuat posesif -ku/-mu.
SUFFIXES = "kan|an|i|nya|lah|kah|ku|mu"

# Pola terlarang dikompilasi SEKALI di level modul (#294): versi lama
# mengompilasi seluruh pola BANNED_ID di SETIAP panggilan banned_hits.
# (Jumlah persisnya tidak ditulis di sini: angka keras di komentar ini
# pernah basi sesudah dedup daftarnya — issue #334.)
_BANNED_PATTERNS = [
    (
        word,
        re.compile(
            r"\b(?:" + AFFIXES + r")?(?:" + re.escape(word) + r")"
            r"(?:" + SUFFIXES + r"){0,3}\b",
            re.IGNORECASE,
        ),
    )
    for word in BANNED_ID
]


def _chr_guard(kode: int) -> str:
    # NUL hasil decode diberi penanda sendiri (issue
    # #2323): \x00 sudah dipakai penanda backslash
    # harfiah, mencampurnya memecah kata hasil decode.
    return "\x02" if kode == 0 else chr(kode)


def _dekode_escape_satu_lintasan(text: str) -> str:
    # Pemindai escape SATU lintasan (issue #1835): teks dipindai
    # sekali dari kiri; tiap backslash ditafsirkan sebagai TEPAT
    # SATU bentuk escape dan karakter hasilnya ditulis ke keluaran
    # TANPA pernah dipindai ulang. Decode dua tahap yang lama
    # (\\uXXXX lebih dulu, oktal kemudian) mengartikan
    # "hap\\u005c165s" sebagai "hapus": \\u005c ter-decode menjadi
    # backslash, lalu "\\165" hasil rekayasa itu ter-decode lagi
    # sebagai oktal — padahal perender JS membaca \\u005c sebagai
    # satu escape dan "165" sesudahnya adalah digit harfiah, jadi
    # teks tampilnya "hap\\165s", BUKAN "hapus" (positif palsu).
    # Backslash ganda "\\\\" adalah backslash harfiah: ditulis
    # sebagai penanda \\x00 (dikembalikan pemanggil di akhir),
    # persis semantik penyamaran lama.
    out = []
    i, n = 0, len(text)
    hexdigit = "0123456789abcdefABCDEF"
    while i < n:
        char = text[i]
        if char != "\\" or i + 1 >= n:
            out.append(char)
            i += 1
            continue
        nxt = text[i + 1]
        if nxt == "\\":
            out.append("\x00")
            i += 2
        elif nxt == "u" and i + 2 < n and text[i + 2] == "{":
            j = text.find("}", i + 3)
            hexs = text[i + 3:j] if j > 0 else ""
            if (j > 0 and 1 <= len(hexs) <= 6
                    and all(c in hexdigit for c in hexs)):
                try:
                    out.append(_chr_guard(int(hexs, 16)))
                except ValueError:
                    # Di luar jangkauan chr(): biarkan teks aslinya.
                    out.append(text[i:j + 1])
                i = j + 1
            else:
                out.append(char)
                i += 1
        elif (nxt == "u" and len(text[i + 2:i + 6]) == 4
              and all(c in hexdigit for c in text[i + 2:i + 6])):
            out.append(_chr_guard(int(text[i + 2:i + 6], 16)))
            i += 6
        elif (nxt == "x" and len(text[i + 2:i + 4]) == 2
              and all(c in hexdigit for c in text[i + 2:i + 4])):
            out.append(_chr_guard(int(text[i + 2:i + 4], 16)))
            i += 4
        elif nxt in "01234567":
            j = i + 1
            while j < n and j < i + 4 and text[j] in "01234567":
                j += 1
            out.append(_chr_guard(int(text[i + 1:j], 8)))
            i = j
        else:
            out.append(char)
            i += 1
    return "".join(out)


_HOMOGLYPH_KE_LATIN = {
    0x0430: "a", 0x0435: "e", 0x043E: "o", 0x0440: "p",
    0x0441: "c", 0x0443: "y", 0x0445: "x", 0x0456: "i",
    0x0458: "j", 0x0455: "s", 0x04BB: "h", 0x0410: "A",
    0x0412: "B", 0x0415: "E", 0x041A: "K", 0x041C: "M",
    0x041D: "H", 0x041E: "O", 0x0420: "P", 0x0421: "C",
    0x0422: "T", 0x0425: "X", 0x0391: "A", 0x0392: "B",
    0x0395: "E", 0x0397: "H", 0x0399: "I", 0x039A: "K",
    0x039C: "M", 0x039D: "N", 0x039F: "O", 0x03A1: "P",
    0x03A4: "T", 0x03A7: "X", 0x03B1: "a", 0x03BF: "o",
    0x03C1: "p", 0x03C4: "t", 0x03C7: "x",
}


def _dekode_atob_fromcharcode(text: str) -> str:
    """Decode atob('base64') dan String.fromCharCode(n,...) yang
    hasilnya teks tercetak, agar kata terlarang di dalamnya
    terlihat guard (issue #2323). Yang tak ter-decode dibiarkan."""
    import base64 as _b64

    def ganti_atob(cocok):
        try:
            teks = _b64.b64decode(
                cocok.group(1), validate=True).decode("utf-8")
        except Exception:
            return cocok.group(0)
        return teks if teks.isprintable() else cocok.group(0)

    text = re.sub(r"atob\(\s*['\"]([A-Za-z0-9+/=]+)['\"]\s*\)",
                  ganti_atob, text)

    def ganti_fcc(cocok):
        try:
            return "".join(
                chr(int(n.strip(), 0))
                for n in cocok.group(1).split(",") if n.strip())
        except (ValueError, OverflowError):
            return cocok.group(0)

    return re.sub(r"String\.fromCharCode\(([0-9xXa-fA-F,\s]+)\)",
                  ganti_fcc, text)


def _normalisasi_guard(text: str) -> str:
    # Normalisasi evasi guard bahasa (issue #335): kata terlarang yang
    # disamarkan lewat escape unicode/hex JS-Kotlin ("hap\\u0075s"),
    # entitas HTML ("hap&#117;s"), atau pemecahan string ("hap"+"us")
    # tampil UTUH di layar tetapi lolos pencocokan teks mentah.
    # Backslash ganda "\\\\u0075" harfiah (backslash + u0075) BUKAN
    # escape dan tidak boleh ter-decode — ditangani pemindai sebagai
    # penanda yang dikembalikan di akhir.
    text = html.unescape(text)
    # Semua bentuk escape (\\uXXXX, \\xXX, kurung ES6 \\u{...} dari
    # issue #1819, dan oktal \\NNN) didecode SATU lintasan oleh
    # _dekode_escape_satu_lintasan (issue #1835).
    text = _dekode_escape_satu_lintasan(text)
    # Karakter zero-width (U+200B/200C/200D/FEFF) disisipkan di
    # tengah kata untuk memecah pencocokan ("hap<ZW>us"): dibuang
    # sesudah semua decode, karena escape yang ter-decode pun bisa
    # menghasilkan karakter ini (\\u200b dsb.).
    text = re.sub("[\\u200b\\u200c\\u200d\\ufeff]", "", text)
    # Karakter format pemecah kata (issue #2323): soft
    # hyphen/word joiner dibuang, homoglyph Kiril/Yunani
    # dipetakan ke Latin, atob/fromCharCode ter-decode,
    # penanda NUL hasil decode dibuang.
    text = re.sub("[\u00ad\u2060-\u2064\u180e\x02]", "", text)
    text = text.translate(_HOMOGLYPH_KE_LATIN)
    text = _dekode_atob_fromcharcode(text)
    text = re.sub(r"""["']\s*\+\s*["']""", "", text)
    return text.replace("\x00", "\\\\")

def banned_hits(text: str) -> list:
    text = _normalisasi_guard(text)
    # Bentuk nempel (issue #2323): hapusItem/hapus_item terbaca
    # dua kata, ha-pus/ha.pus terbaca menyatu — nilai varian
    # terpisah dan menyatu di samping teks aslinya.
    terpisah = re.sub(r"(?<=[a-z0-9])(?=[A-Z])", " ", text)
    terpisah = re.sub(r"(?<=[A-Za-z])[_\-.](?=[A-Za-z])", " ", terpisah)
    menyatu = re.sub(r"(?<=[A-Za-z])[_\-.](?=[A-Za-z])", "", text)
    hasil = _banned_hits_varian(text)
    if terpisah != text:
        hasil += _banned_hits_varian(terpisah)
    if menyatu != text:
        hasil += _banned_hits_varian(menyatu)
    return hasil


def _banned_hits_varian(text: str) -> list:
    # Kata utuh ATAU bentuk berimbuhan Indonesia (meN-/di-/ter-/ber-/peN- + kata
    # dasar), mis. "Mengunggah" = meng + unggah. Awalan opsional + akar kata
    # dengan batas kata: "sizing" tidak tertangkap oleh akar "izin".
    hits = []
    for word, pat in _BANNED_PATTERNS:
        for m in pat.finditer(text):
            hits.append((word, text[max(0, m.start() - 20):m.end() + 20]))
    return hits


# Kata kunci JS yang diikuti ekspresi: sesudah kata ini '/' membuka
# literal regex, bukan pembagian.
_JS_KATA_EKSPRESI = {
    "return", "typeof", "case", "in", "of", "new", "delete", "void",
    "instanceof", "yield", "await", "do", "else",
}

# Kata kunci pernyataan yang kurungnya menutup KONDISI (issue #2074,
# diport dari tools/kupas_js_html.py): sesudah `)` penutupnya
# pernyataan baru dimulai, jadi '/' membuka literal regex — bukan
# pembagian. `while` di sini mencakup kondisi loop maupun kondisi
# do-while; keduanya menutup pernyataan, jadi vonisnya sama.
_JS_KATA_KONDISI = {"if", "for", "while", "switch", "catch"}


def _buang_komentar_js_src(src: str) -> str:
    r"""Buang komentar JS dengan pemindai sadar string DAN literal regex.

    Tokenizer regex lama (#273) tidak mengenal literal regex: pada
    /https?:\/\// dua garis miring terakhir terbaca sebagai awal
    komentar '//', sehingga sisa baris terbuang sebelum guard bahasa
    berjalan dan kata terlarang sesudahnya lolos (#314). Pemindai ini
    membedakan '/' pembuka regex dari '/' pembagian lewat kategori
    token sebelumnya (regex hanya sah sesudah operator/kata kunci
    ekspresi), menyalin string/template utuh (teks UI yang memang
    harus dipindai), dan membuang komentar baris/blok. Isi literal
    regex TIDAK disalin: regex tak pernah ter-render sebagai UI, jadi
    kata di dalamnya (mis. /hapus/) bukan teks UI — dulu disalin utuh
    dan memicu gerbang (issue #2099); kini diganti penanda "/x/" dan
    flag-nya ikut dibuang, karena flag pun bisa mengeja kata
    terlarang bila disalin mentah. Penutup `)` dibedakan lewat
    tumpukan kurung: `)` yang menutup kondisi if/for/while/switch/
    catch membuka regex, `)` lain (pemanggilan/grup) tetap pembagian
    (diport dari tools/kupas_js_html.py). Batas heuristik yang
    diterima: pembagian langsung sesudah '++'/'--' bisa terbaca
    sebagai regex; begitu pula pembagian sesudah '}' literal objek
    (residu #2096) — rentang yang salah baca itu ikut terblanko,
    jadi kata UI di dalamnya bisa lolos. Keduanya tak ada di
    remote.src.html saat ini (dicek 2026-12-10: tak ada pola
    '} /', '++ /', '-- /' di remote.src.html maupun remote.html).
    """
    out = []
    i, n = 0, len(src)
    prev = ""  # "" awal | "op" operator | "val" nilai
    kata_terakhir = None  # identifier terakhir (None bila token lain)
    tumpukan_kurung = []  # True bila '(' membuka kondisi pernyataan
    while i < n:
        c = src[i]
        if c in "'\"`":
            j = i + 1
            while j < n:
                if src[j] == "\\":
                    j += 2
                    continue
                if src[j] == c:
                    j += 1
                    break
                if c != "`" and src[j] == "\n":
                    break
                j += 1
            out.append(src[i:j])
            i = j
            prev = "val"
            kata_terakhir = None
            continue
        if c == "/" and i + 1 < n and src[i + 1] == "/":
            j = src.find("\n", i)
            i = n if j == -1 else j
            continue
        if c == "/" and i + 1 < n and src[i + 1] == "*":
            j = src.find("*/", i + 2)
            i = n if j == -1 else j + 2
            continue
        if c == "/" and prev != "val":
            j = i + 1
            in_class = False
            ok = False
            while j < n:
                ch = src[j]
                if ch == "\\":
                    j += 2
                    continue
                if ch == "\n":
                    break
                if ch == "[":
                    in_class = True
                elif ch == "]":
                    in_class = False
                elif ch == "/" and not in_class:
                    ok = True
                    j += 1
                    break
                j += 1
            if ok:
                while j < n and src[j].isalpha():
                    j += 1
                # Isi + flag regex diblanko (issue #2099): yang
                # disalin hanya penanda bentuk "/x/" agar token
                # tetap terbaca sebagai regex.
                out.append("/x/")
                i = j
                prev = "val"
                kata_terakhir = None
                continue
            out.append(c)
            i += 1
            prev = "op"
            kata_terakhir = None
            continue
        if c.isalnum() or c in "_$":
            j = i
            while j < n and (src[j].isalnum() or src[j] in "_$"):
                j += 1
            kata = src[i:j]
            out.append(kata)
            prev = "op" if kata in _JS_KATA_EKSPRESI else "val"
            # Kata terakhir diingat apa adanya (termasuk spasi/
            # komentar sesudahnya yang tak meresetnya): '(' berikut
            # memakainya untuk vonis kondisi pernyataan.
            kata_terakhir = kata
            i = j
            continue
        out.append(c)
        if c == "(":
            # Ingat apakah kurung ini membuka kondisi pernyataan:
            # hanya kata kunci if/for/while/switch/catch tepat
            # sebelumnya yang menandainya.
            tumpukan_kurung.append(kata_terakhir in _JS_KATA_KONDISI)
            kata_terakhir = None
            prev = "op"
        elif c == ")":
            # Penutup kondisi pernyataan -> pernyataan baru boleh
            # diawali regex; penutup lain (pemanggilan/grup, atau
            # ')' yatim tanpa pasangan) -> nilai selesai, '/'
            # sesudahnya pembagian. Tumpukan menjamin kurung
            # bersarang dinilai per pasangannya sendiri:
            # `if (f(x)) /re/` memakai pasangan luar (if), bukan
            # pasangan dalam (pemanggilan f).
            kondisi = tumpukan_kurung.pop() if tumpukan_kurung else False
            prev = "op" if kondisi else "val"
            kata_terakhir = None
        elif c == "]":
            prev = "val"
            kata_terakhir = None
        elif not c.isspace():
            prev = "op"
            kata_terakhir = None
        i += 1
    return "".join(out)


def strip_comments(text: str) -> str:
    # Komentar HTML dibuang global (tidak bisa bersarang).
    text = re.sub(r"<!--.*?-->", "", text, flags=re.S)

    # Komentar JS hanya dibuang DI DALAM blok <script>, secara sadar
    # string. Regex lama menghapus dari '//' pertama di baris — pada
    # berkas minified (satu baris bisa berisi seluruh script) itu
    # membuang sisa baris termasuk string label UI sesudah URL pertama,
    # jadi kata terlarang di sana lolos dari guard bahasa (#273).
    def bersihkan(match):
        return _buang_komentar_js_src(match.group(0))

    return re.sub(r"<script\b" + _EKOR_TAG_BUKA + r".*?" + _PENUTUP_SCRIPT, bersihkan, text,
                  flags=re.S | re.I)


# Kasus self-test guard i18n (issue #2099): (nama, cuplikan JS,
# harap ada kata terlarang). False = kata di dalam regex/komentar
# bukan teks UI sehingga guard tak boleh memicu; True = kata di
# dalam string UI (atau sesudah pembagian yang dikenali benar) wajib
# tetap tertangkap — self-test ini mengunci kedua arah sekaligus,
# jadi perbaikan positif-palsu tak boleh diam-diam menjadi
# false-negative. Dijalankan: `python3 scripts/prepare_remote.py
# --self-test` dan gerbang `check_repo.py`.
KASUS_SELF_TEST_I18N = (
    ("regex berisi kata terlarang",
     "const re = /hapus/;", False),
    ("regex replace berisi kata terlarang",
     "s.replace(/hapus/g, '');", False),
    ("regex sesudah ) kondisi if",
     "if (x) /gagal/.test(y);", False),
    ("regex sesudah ) kondisi for",
     "for (let i = 0; i < 3; i++) /gagal/.test(y);", False),
    ("regex sesudah ) kondisi while",
     "while (x) /hapus/.test(y);", False),
    ("regex sesudah ) kondisi if bersarang pemanggilan",
     "if (f(x)) /gagal/.test(y);", False),
    ("regex sesudah return",
     "function f(s) { return /hapus/.test(s); }", False),
    ("regex sesudah blok }",
     "if (x) { y(); } /hapus/.test(z);", False),
    ("regex kelas karakter",
     "const re = /[/]hapus/;", False),
    ("regex escape garis miring",
     "const re = /hapus\\/x/;", False),
    ("regex ber-flag",
     "const re = /hapus/gi;", False),
    ("flag mengeja kata terlarang ikut dibuang",
     "const re = /a/berhasil;", False),
    ("regex di split",
     "const p = s.split(/hapus/);", False),
    ("string UI berisi kata terlarang tetap kena",
     "const s = 'hapus';", True),
    ("pembagian sesudah ) pemanggilan, string sesudahnya tetap kena",
     "const q = f(x) / c; const s = 'hapus';", True),
    ("pembagian sesudah nama, string sesudahnya tetap kena",
     "const q = a / b; const s = 'gagal';", True),
    ("komentar baris tetap dibuang",
     "// hapus\nconst s = 'ok';", False),
    ("komentar blok tetap dibuang",
     "/* hapus */ const s = 'ok';", False),
    ("regex tak tertutup tak menelan baris sesudahnya",
     "const re = /hapus;\nconst s = 'gagal';", True),
    ("dua regex, string UI sesudahnya tetap kena",
     "const a = /x/; const s = 'hapus'; const b = /y/;", True),
)


# Kasus self-test _maskir_js (issue #2121): (nama, cuplikan JS,
# harap_utuh). harap_utuh True = maskiran harus sama persis dengan
# masukan (tak ada literal yang diblanko — pembagian sesudah `)`
# pemanggilan/grup); False = kurung kurawal di dalam literal regex
# sesudah `)` kondisi if/for/while/switch/catch harus terblanko,
# supaya pencocok kurung di check_upload_call tak terkecoh.
# Cuplikan di sini sengaja tanpa kurung kurawal sah di luar regex,
# agar vonisnya hanya membaca isi regex.
KASUS_SELF_TEST_MASKIR = (
    ("regex-{ sesudah ) kondisi if",
     "if (c) /a{b/.test(x);", False),
    ("regex-} sesudah ) kondisi if",
     "if (c) /a}b/.test(x);", False),
    ("regex berisi kedua kurung kurawal sesudah ) kondisi if",
     "if (c) /a{b}c/.test(x);", False),
    ("regex-{ sesudah ) kondisi if bersarang pemanggilan",
     "if (f(x)) /a{b/.test(y);", False),
    ("regex-{ sesudah ) kondisi if bersarang grup",
     "if (a && (b)) /a{b/.test(y);", False),
    ("regex-{ sesudah ) kondisi for",
     "for (let i = 0; i < 3; i++) /a{b/.test(y);", False),
    ("regex-{ sesudah ) kondisi while",
     "while (x) /a{b/.test(y);", False),
    ("regex-{ sesudah ) kondisi switch",
     "switch (x) /a{b/.test(y);", False),
    ("regex-{ sesudah ) kondisi catch",
     "catch (e) /a{b/.test(y);", False),
    ("regex-{ sesudah return tetap termaskir",
     "return /a{b/.test(s);", False),
    ("regex-{ sesudah = tetap termaskir",
     "const re = /a{b/;", False),
    ("pembagian sesudah ) pemanggilan tetap utuh",
     "const q = f(x) / y;", True),
    ("pembagian sesudah ) grup tetap utuh",
     "const q = (a + b) / c;", True),
    ("pembagian sesudah nama tetap utuh",
     "const q = a / b;", True),
)

# Badan startFsUpload minimal untuk self-test check_upload_call
# (issue #2121): argumen ke-8 = callback done, ke-9 =
# fsProgressList — urutan sah; varian tertukar membalik keduanya.
_BADAN_UPLOAD_SAH = (
    "function startFsUpload(jobs) {\n"
    "  uploadFiles(jobs, fsPath, fsStatus, a, b, c, d,\n"
    "    function (ok, failed) { done(); },\n"
    "    document.getElementById('fsProgressList'));\n"
    "}\n"
)
_BADAN_UPLOAD_TUKAR = (
    "function startFsUpload(jobs) {\n"
    "  uploadFiles(jobs, fsPath, fsStatus, a, b, c, d,\n"
    "    document.getElementById('fsProgressList'),\n"
    "    function (ok, failed) { done(); });\n"
    "}\n"
)
# Varian sah yang diawali regex berisi `{` sesudah `)` kondisi.
_BADAN_UPLOAD_SAH_REGEX = _BADAN_UPLOAD_SAH.replace(
    "  uploadFiles(",
    "  if (c) /a{b/.test(x);\n  uploadFiles(", 1)
# Varian di atas ditambah panggilan ke-2 berargumen tertukar.
_BADAN_UPLOAD_REGEX_TUKAR_KE2 = (
    _BADAN_UPLOAD_SAH_REGEX[:-2]
    + "  uploadFiles(jobs, fsPath, fsStatus, a, b, c, d,\n"
    "    document.getElementById('fsProgressList'),\n"
    "    function (ok, failed) { done(); });\n"
    "}\n"
)


# Kasus self-test check_upload_call (issue #2121): (nama, badan
# startFsUpload, harap_problems). Regex berisi kurung kurawal
# sesudah `)` kondisi tak boleh lagi mengacaukan penguraian tubuh
# atau menyembunyikan argumen tertukar.
KASUS_SELF_TEST_UPLOAD = (
    ("panggilan sah tanpa regex",
     _BADAN_UPLOAD_SAH, []),
    ("panggilan tertukar tanpa regex",
     _BADAN_UPLOAD_TUKAR,
     ["uploadFiles() ke-1: argumen done/listEl tertukar "
      "- callback harus sebelum fsProgressList"]),
    ("regex-{ sebelum panggilan sah",
     _BADAN_UPLOAD_SAH_REGEX, []),
    ("regex-} sebelum panggilan sah",
     _BADAN_UPLOAD_SAH.replace(
         "  uploadFiles(",
         "  if (c) /a}b/.test(x);\n  uploadFiles(", 1),
     []),
    ("regex-{ + panggilan ke-2 tertukar",
     _BADAN_UPLOAD_REGEX_TUKAR_KE2,
     ["uploadFiles() ke-2: argumen done/listEl tertukar "
      "- callback harus sebelum fsProgressList"]),
    # Bentuk callback lain (issue #2152): arrow function, tanpa
    # spasi, bernama, dan lewat variabel — semuanya dulu
    # memerahkan gerbang dengan "pola tidak ditemukan" walau
    # urutannya sah; kini wajib lolos, dan varian tertukarnya
    # wajib tetap vonis "tertuka r", bukan "tidak ditemukan".
    ("callback arrow sah",
     _BADAN_UPLOAD_SAH.replace(
         "function (ok, failed) { done(); }",
         "(ok, failed) => { done(); }"),
     []),
    ("callback tanpa spasi sah",
     _BADAN_UPLOAD_SAH.replace(
         "function (ok, failed) { done(); }",
         "function(ok, failed) { done(); }"),
     []),
    ("callback bernama sah",
     _BADAN_UPLOAD_SAH.replace(
         "function (ok, failed) { done(); }",
         "function done(ok, failed) { done(); }"),
     []),
    ("callback variabel sah",
     _BADAN_UPLOAD_SAH.replace(
         "function (ok, failed) { done(); }", "onDone"),
     []),
    ("callback arrow tertukar",
     _BADAN_UPLOAD_TUKAR.replace(
         "function (ok, failed) { done(); }",
         "(ok, failed) => { done(); }"),
     ["uploadFiles() ke-1: argumen done/listEl tertukar "
      "- callback harus sebelum fsProgressList"]),
    ("callback variabel tertukar",
     _BADAN_UPLOAD_TUKAR.replace(
         "function (ok, failed) { done(); }", "onDone"),
     ["uploadFiles() ke-1: argumen done/listEl tertukar "
      "- callback harus sebelum fsProgressList"]),
    # Callback hilang sama sekali (issue #2152): 8 argumen, `d`
    # (progressBar) jatuh di slot callback — pengenal telanjang
    # di slot itu terbaca sebagai callback, jadi tanpa vonis
    # berbasis indeks panggilan ini lolos diam-diam. Kini wajib
    # fail-loud "pola tidak ditemukan".
    # Definisi palsu di komentar blok / template string tak boleh
    # membajak jangkar (issue #2279): panggilan nyata tertukar di
    # belakangnya wajib tetap vonis tertukar.
    ("definisi palsu komentar + nyata tertukar",
     "/*\n" + _BADAN_UPLOAD_SAH + "*/\n" + _BADAN_UPLOAD_TUKAR,
     ["uploadFiles() ke-1: argumen done/listEl tertukar "
      "- callback harus sebelum fsProgressList"]),
    ("definisi palsu template + nyata tertukar",
     "const s = `\n" + _BADAN_UPLOAD_SAH + "`;\n" + _BADAN_UPLOAD_TUKAR,
     ["uploadFiles() ke-1: argumen done/listEl tertukar "
      "- callback harus sebelum fsProgressList"]),
    ("callback hilang",
     _BADAN_UPLOAD_SAH.replace(
         "    function (ok, failed) { done(); },\n", ""),
     ["uploadFiles() ke-1: pola argumen "
      "(callback/fsProgressList) tidak ditemukan"]),
)


# Kasus self-test minify_css (issue #2278): (nama, css, hasil).
KASUS_SELF_TEST_CSS = (
    ("pseudo keturunan tetap ber-spasi",
     "a :hover { color: red; }", "a :hover{color:red;}"),
    ("pseudo majemuk tetap rapat",
     "a:hover { color: red; }", "a:hover{color:red;}"),
    ("min ber-plus tetap valid",
     "x{width:min(10px + 5%, 50px)}", "x{width:min(10px + 5%, 50px)}"),
    ("clamp ber-plus tetap valid",
     "x{width:clamp(1px, 2px + 3vw, 9px)}",
     "x{width:clamp(1px, 2px + 3vw, 9px)}"),
    ("komentar antar token tak menyatukan",
     "x{margin:0/**/auto}", "x{margin:0 auto}"),
    ("komentar sebelum pseudo tetap majemuk",
     "a/**/:hover{color:red}", "a:hover{color:red}"),
)


KASUS_SELF_TEST_MINIFY = (
    ("spasi inline dipertahankan",
     "<p><span>a</span> <span>b</span></p>",
     "<p><span>a</span> <span>b</span></p>"),
    ("placeholder bersarang script di pre",
     "<pre><script>var x=1;</script></pre>",
     "<pre><script>var x=1;</script></pre>"),
    ("komentar di string CSS utuh",
     "<style>.a{content:'<!--hapus-->'}</style>",
     "<style>.a{content:'<!--hapus-->'}</style>"),
    ("atribut memuat > < utuh",
     "<p title='a>  <b'>x</p>",
     "<p title='a>  <b'>x</p>"),
    ("script JSON tak di-minify JS",
     "<script type='application/json'>{\"a\":1}\n//bukan\n</script>",
     "<script type='application/json'>{\"a\":1}\n//bukan\n</script>"),
    # Tag huruf besar/campuran diperisai sama (issue #2720).
    ("SCRIPT huruf besar utuh",
     '<SCRIPT>var s = "<!--x-->";\nfoo();</SCRIPT>',
     '<SCRIPT>var s = "<!--x-->";\nfoo();</SCRIPT>'),
    ("STYLE huruf besar utuh",
     "<STYLE>.a{content:'<!--x-->'}</STYLE>",
     "<STYLE>.a{content:'<!--x-->'}</STYLE>"),
    ("PRE huruf besar utuh",
     "<PRE>a\n  <!--x-->  b</PRE>",
     "<PRE>a\n  <!--x-->  b</PRE>"),
    ("TextArea campuran utuh",
     "<TextArea>a\n  <!--x--></TextArea>",
     "<TextArea>a\n  <!--x--></TextArea>"),
    # Penutup varian whitespace/garis miring tetap menutup elemen
    # di browser (issue #2849): isinya wajib diperisai sama.
    ("script penutup spasi utuh",
     '<script>var s = "<!--x-->";</script >',
     '<script>var s = "<!--x-->";</script >'),
    ("style penutup garis miring utuh",
     "<style>.a{content:'<!--x-->'}</style/>",
     "<style>.a{content:'<!--x-->'}</style/>"),
    # Penutup ber-atribut menutup elemen di browser (issue
    # #2921): isinya wajib diperisai sama, termasuk nilai
    # atribut terkutip yang memuat >.
    ("script penutup ber-atribut utuh",
     '<script>var s = "<!--x-->";</script foo>',
     '<script>var s = "<!--x-->";</script foo>'),
    ("script penutup atribut terkutip utuh",
     '<script>var s = "<!--x-->";</script foo="a>b">',
     '<script>var s = "<!--x-->";</script foo="a>b">'),
    ("style penutup ber-atribut utuh",
     "<style>.a{content:'<!--x-->'}</style foo='a>b'>",
     "<style>.a{content:'<!--x-->'}</style foo='a>b'>"),
    ("pre penutup ber-atribut utuh",
     "<pre>a\n\n  b <!--x--> c</pre foo>",
     "<pre>a\n\n  b <!--x--> c</pre foo>"),
    ("textarea penutup ber-atribut utuh",
     "<textarea>a\n  <!--x--></textarea foo>",
     "<textarea>a\n  <!--x--></textarea foo>"),
    ("pre penutup spasi utuh",
     "<pre>a\n\n  b <!--x--> c</pre >",
     "<pre>a\n\n  b <!--x--> c</pre >"),
    ("title literal utuh (issue #2970)",
     "<title>a\n\n b <!--x--> c</title>",
     "<title>a\n\n b <!--x--> c</title>"),
    ("xmp literal utuh (issue #2970)",
     "<xmp>a <!--x--> b</xmp>", "<xmp>a <!--x--> b</xmp>"),
    ("iframe literal utuh (issue #2970)",
     "<iframe>a <!--x--> b</iframe>",
     "<iframe>a <!--x--> b</iframe>"),
    ("textarea penutup baris baru utuh",
     "<textarea>a\n  <!--x--></textarea\n>",
     "<textarea>a\n  <!--x--></textarea\n>"),
    ("spasi antar blok dipadatkan satu",
     "<div>\n  <p>x</p>\n</div>",
     "<div> <p>x</p> </div>"),
    # Komentar abrupt/incorrectly-closed (issue #3015): isi
    # sesudahnya wajib utuh, bukan terbuang sampai --> berikut.
    ("komentar abrupt kosong",
     "<!--><p>hi</p><!-- -->", "<p>hi</p>"),
    ("komentar abrupt strip",
     "<!---><p>hi</p><!-- -->", "<p>hi</p>"),
    ("komentar penutup salah",
     "<!-- x --!><p>hi</p><!-- -->", "<p>hi</p>"),
    ("komentar biasa tetap dibuang",
     "<!-- ok --><p>hi</p>", "<p>hi</p>"),
    ("komentar kosong biasa",
     "<!----><p>hi</p>", "<p>hi</p>"),
    # Tipe script sadar atribut (issue #3019): data-type bukan
    # type, jadi isinya JS dan di-minify; type asli sesudah
    # nilai atribut memuat type= tetap data.
    ("data-type bukan type",
     '<script data-type="application/json">\n//x\nvar a=1;\n</script>',
     '<script data-type="application/json">var a=1;</script>'),
    ("type di nilai atribut lain bukan type",
     '<script data-x="type=module" type="application/json">'
     '{"a":1}\n//bukan\n</script>',
     '<script data-x="type=module" type="application/json">'
     '{"a":1}\n//bukan\n</script>'),
    # Placeholder harfiah di sumber (issue #3020): tak boleh
    # terduplikasi blok atau melempar IndexError.
    ("placeholder harfiah tak terduplikasi",
     "<p>\x010\x01</p><script>var a=1;</script>",
     "<p>\x010\x01</p><script>var a=1;</script>"),
    ("placeholder harfiah indeks besar utuh",
     "<p>\x015\x01</p>", "<p>\x015\x01</p>"),
)


# Kasus self-test minify_js (issue #2527): (nama, js, hasil).
KASUS_SELF_TEST_JS = (
    ("komentar baris dibuang",
     "// catatan\nfoo();", "foo();"),
    ("penutup blok di baris // dipertahankan",
     "/*\n// */\nfoo();\n/* x */\nbar();",
     "/*\n// */\nfoo();\n/* x */\nbar();"),
    ("baris // dalam blok tanpa penutup dipertahankan",
     "/*\n// catatan\n*/\nfoo();",
     "/*\n// catatan\n*/\nfoo();"),
    ("pembuka blok di string bukan komentar",
     "var s = '/*';\n// catatan\nfoo();",
     "var s = '/*';\nfoo();"),
    ("pembuka blok di komentar baris bukan komentar",
     "// /*\n// catatan\nfoo();", "foo();"),
    ("blok sebaris utuh",
     "/* x */ foo();\n// catatan\nbar();",
     "/* x */ foo();\nbar();"),
    # Literal regex berkutip (issue #3014): kutip di dalam regex
    # bukan pembuka string, jadi /* sesudahnya membuka blok dan
    # baris penutupnya wajib dipertahankan.
    ("regex kutip tunggal sebelum blok",
     "var r = /'/; /* comment\n// */\nvar x = 1; /* other */\n"
     "var y = 2;",
     "var r = /'/; /* comment\n// */\nvar x = 1; /* other */\n"
     "var y = 2;"),
    ("regex kelas kutip sebelum blok",
     "var r = /['\"]/; /* c\n// */\nfoo();",
     "var r = /['\"]/; /* c\n// */\nfoo();"),
    ("regex memuat pembuka blok bukan komentar",
     "var r = /\\/\\*/;\n// catatan\nfoo();",
     "var r = /\\/\\*/;\nfoo();"),
    ("pembagian sebelum blok",
     "var x = a / b; /* c\n// */\nfoo();",
     "var x = a / b; /* c\n// */\nfoo();"),
    # Pembagian sesudah postfix/objek (issue #3036): '/' bukan
    # regex, /* sesudahnya membuka blok dan penutupnya utuh.
    ("pembagian sesudah a++ sebelum blok",
     "var x = a++ / c; /* comment\n// */\nvar y = 1; /* other */\n"
     "var z = 2;",
     "var x = a++ / c; /* comment\n// */\nvar y = 1; /* other */\n"
     "var z = 2;"),
    ("pembagian sesudah a-- sebelum blok",
     "var x = a-- / c; /* comment\n// */\nvar y = 1;",
     "var x = a-- / c; /* comment\n// */\nvar y = 1;"),
    ("pembagian sesudah objek sebelum blok",
     "var x = {} / c; /* comment\n// */\nvar y = 1;",
     "var x = {} / c; /* comment\n// */\nvar y = 1;"),
    ("regex sesudah blok if sebelum blok",
     "if (c) {} /'/.test(s); /* comment\n// */\nvar y = 1;",
     "if (c) {} /'/.test(s); /* comment\n// */\nvar y = 1;"),
    ("pembagian sesudah prefix ++ sebelum blok",
     "var x = ++a / c; /* comment\n// */\nvar y = 1;",
     "var x = ++a / c; /* comment\n// */\nvar y = 1;"),
    ("regex sesudah return sebelum blok",
     "function f() { return /'/; } /* c\n// */\nfoo();",
     "function f() { return /'/; } /* c\n// */\nfoo();"),
)


# Kasus self-test kotlin_literals (issue #2528): (nama, kotlin, literal).
KASUS_SELF_TEST_KOTLIN = (
    ("komentar bersarang ber-kutip",
     '/* /* */ " */\nval label = "hapus"', ["hapus"]),
    ("komentar bersarang tiga lapis",
     '/* /* /* */ " */ " */ val x = "ok"', ["ok"]),
    ("komentar blok biasa",
     '/* "hapus" */ val x = "ok"', ["ok"]),
    ("komentar bersarang dalam template",
     'val s = "${/* /* */ "x" */ 1} hapus"', ["", " hapus"]),
)


KASUS_SELF_TEST_CONTENT = (
    ("content string kedua", '.a{content:"ok" "hapus"}', "", True),
    ("content attr", ".a{content:attr(data-x)}",
     '<div data-x="hapus"></div>', True),
    ("content escape CSS", r'.a{content:"\68 apus"}', "", True),
    ("content bersih", '.a{content:"ok"}', "", False),
    ("content string terpecah", '.a{content:"hap" "us"}', "", True),
    ("content string+attr terpecah", ".a{content:\"hap\" attr(data-x)}",
     '<div data-x="us"></div>', True),
)


def _self_test() -> int:
    """Jalankan probe guard i18n; keluar 1 bila ada yang meleset."""
    gagal = 0
    for nama, kode, harap in KASUS_SELF_TEST_I18N:
        html = "<script>\n" + kode + "\n</script>\n"
        dapat = bool(banned_hits(strip_comments(html)))
        if dapat != harap:
            print("GAGAL: %s -> %s (harap %s)"
                  % (nama, "kena" if dapat else "lolos",
                     "kena" if harap else "lolos"))
            gagal += 1
    for nama, kode, harap_utuh in KASUS_SELF_TEST_MASKIR:
        masked = _maskir_js(kode)
        lolos = (masked == kode) if harap_utuh else (
            "{" not in masked and "}" not in masked)
        if not lolos:
            print("GAGAL: %s -> %r" % (nama, masked))
            gagal += 1
    for nama, badan, harap in KASUS_SELF_TEST_UPLOAD:
        dapat = check_upload_call(badan)
        if dapat != harap:
            print("GAGAL: %s -> %s (harap %s)"
                  % (nama, dapat, harap))
            gagal += 1
    for nama, css, harap in KASUS_SELF_TEST_CSS:
        dapat = minify_css(css)
        if dapat != harap:
            print("GAGAL: %s -> %r (harap %r)" % (nama, dapat, harap))
            gagal += 1
    for nama, blok, html, harap in KASUS_SELF_TEST_CONTENT:
        dapat = bool(_hits_content_css(blok, html))
        if dapat != harap:
            print("GAGAL: %s -> %s" % (nama, dapat))
            gagal += 1
    for nama, js, harap in KASUS_SELF_TEST_JS:
        dapat = minify_js(js)
        if dapat != harap:
            print("GAGAL: minify_js %s -> %r (harap %r)"
                  % (nama, dapat, harap))
            gagal += 1
    for nama, kotlin, harap in KASUS_SELF_TEST_KOTLIN:
        dapat = kotlin_literals(kotlin)
        if dapat != harap:
            print("GAGAL: kotlin_literals %s -> %r (harap %r)"
                  % (nama, dapat, harap))
            gagal += 1
    for nama, masukan, harap in KASUS_SELF_TEST_MINIFY:
        dapat = minify_html(masukan)
        if dapat != harap:
            print("GAGAL: %s -> %r (harap %r)" % (nama, dapat, harap))
            gagal += 1
    kasus_blok = (
        ("<script>var a=1;</script>", [("", "var a=1;")]),
        ('<script type="module">import x from "y";</script>',
         [("module", 'import x from "y";')]),
        ('<script type="application/json">{"a":1}</script>',
         [("application/json", '{"a":1}')]),
        ("<script type='text/javascript'>var b=2;</script>",
         [("text/javascript", "var b=2;")]),
        ('<script type="text/ecmascript">var c=3;</script>',
         [("text/ecmascript", "var c=3;")]),
        # Atribut sadar kutip (issue #3019).
        ('<script data-type="application/json">var a=1;</script>',
         [("", "var a=1;")]),
        ('<script data-x="type=module" type="application/json">'
         '{"a":1}</script>',
         [("application/json", '{"a":1}')]),
        ('<script data-x="a>b" type="application/json">'
         '{"a":1}</script>',
         [("application/json", '{"a":1}')]),
        ('<script type="application/json" type="module">'
         '{"a":1}</script>',
         [("application/json", '{"a":1}')]),
        ("<script TYPE = 'module'>import x from 'y';</script>",
         [("module", "import x from 'y';")]),
        # Entitas HTML pada nilai type (issue #3072).
        ('<script type="text&#47;javascript">var a=1;</script>',
         [("text/javascript", "var a=1;")]),
        ('<script type="&#116;ext/javascript">var a=1;</script>',
         [("text/javascript", "var a=1;")]),
        ('<script type="text/java&#115;cript">var a=1;</script>',
         [("text/javascript", "var a=1;")]),
        ('<script type="application&#x2f;json">{"a":1}</script>',
         [("application/json", '{"a":1}')]),
    )
    for html_blok, harap_blok in kasus_blok:
        if script_blocks(html_blok) != harap_blok:
            print("GAGAL: script_blocks %r -> %r (harap %r)"
                  % (html_blok, script_blocks(html_blok), harap_blok))
            gagal += 1
    import shutil as _shutil
    if _shutil.which("node"):
        if not node_check(
                '<script type="text/ecmascript">var a =;</script>'):
            print("GAGAL: node_check ecmascript rusak lolos")
            gagal += 1
        if node_check(
                '<script type="application/ecmascript">'
                "var a = 1;</script>"):
            print("GAGAL: node_check ecmascript sah ditolak")
            gagal += 1
        # Tipe JS MIME tetangga (issue #2788): semua esensi yang
        # dieksekusi browser wajib di-node-check; tipe data bukan.
        for tipe in sorted(TIPE_JS - {"module"}):
            if not node_check(
                    '<script type="%s">var a =;</script>' % tipe):
                print("GAGAL: node_check %s rusak lolos" % tipe)
                gagal += 1
        if not node_check(
                '<script type="text/javascript; charset=utf-8">'
                "var a =;</script>"):
            print("GAGAL: node_check berparameter rusak lolos")
            gagal += 1
        if node_check(
                '<script type="application/json">var a =;</script>'):
            print("GAGAL: node_check json bukan JS ditolak")
            gagal += 1
    # Tag huruf besar/campuran (issue #2788): guard asumsi dan
    # pindai content mengikuti perisai minifier yang sudah tak
    # peka huruf, jadi template literal di <SCRIPT> ditolak
    # sebelum terkorupsi dan content terpecah di <STYLE> dinilai
    # gabungannya.
    for html_asumsi in (
            "<SCRIPT>var s = `a\n//b`;</SCRIPT>",
            "<ScRiPt>var s = 'a\\\nb';</sCrIpT>",
            "<SCRIPT>var s = '<!--';</SCRIPT>"):
        if not check_minify_assumptions(html_asumsi):
            print("GAGAL: asumsi tag huruf besar lolos %r"
                  % html_asumsi)
            gagal += 1
    if check_minify_assumptions("<SCRIPT>var a = 1;</SCRIPT>"):
        print("GAGAL: asumsi SCRIPT sah ditolak")
        gagal += 1
    for html_style in ('<STYLE>.a{content:"hap" "us"}</STYLE>',
                       '<StYlE>.a{content:"hap" "us"}</sTyLe>'):
        if not scan_remote(html_style):
            print("GAGAL: scan_remote STYLE terpecah lolos %r"
                  % html_style)
            gagal += 1
    # Penutup varian (issue #2849): guard asumsi, node-check,
    # scan content, dan strip komentar JS mengenal bentuk yang
    # sama dengan perisai minifier di atas.
    for penutup in ("</script >", "</script/>", "</script\n>",
                    "</script\t>", "</script foo>",
                    '</script foo="a>b">', "</script/foo>",
                    "</script foo='a>b' bar>"):
        if not check_minify_assumptions(
                "<script>var s = `a`;" + penutup):
            print("GAGAL: asumsi penutup varian lolos %r" % penutup)
            gagal += 1
        if script_blocks("<script>var a = 1;" + penutup) != [
                ("", "var a = 1;")]:
            print("GAGAL: script_blocks penutup varian %r" % penutup)
            gagal += 1
    if check_minify_assumptions("<script>var a = 1;</script >"):
        print("GAGAL: asumsi script penutup spasi sah ditolak")
        gagal += 1
    if check_minify_assumptions("<script>var a = 1;</script foo>"):
        print("GAGAL: asumsi script penutup ber-atribut sah ditolak")
        gagal += 1
    # Nama tag yang menerus (huruf/NUL/VT sesudah nama) bukan
    # penutup elemen ini di browser (issue #2921): bloknya tak
    # tertutup, jadi tak ada blok yang dinilai.
    for bukan_penutup in ("</scriptx>", "</script\x00>",
                          "</script\v>"):
        if script_blocks(
                "<script>var a = 1;" + bukan_penutup):
            print("GAGAL: bukan penutup dikenali %r"
                  % bukan_penutup)
            gagal += 1
    if not scan_remote(
            '<style>.a{content:"hap" "us"}</style >'):
        print("GAGAL: scan_remote style penutup spasi lolos")
        gagal += 1
    if not scan_remote(
            '<style>.a{content:"hap" "us"}</style foo>'):
        print("GAGAL: scan_remote style penutup ber-atribut lolos")
        gagal += 1
    if banned_hits(strip_comments(
            "<script>// hapus\nvar a = 1;</script >")):
        print("GAGAL: komentar JS penutup spasi ikut terhitung")
        gagal += 1
    if not banned_hits(strip_comments(
            '<script>var s = "hapus";</script >')):
        print("GAGAL: string UI penutup spasi lolos")
        gagal += 1
    if banned_hits(strip_comments(
            "<script>// hapus\nvar a = 1;</script foo>")):
        print("GAGAL: komentar JS penutup ber-atribut terhitung")
        gagal += 1
    if not banned_hits(strip_comments(
            '<script>var s = "hapus";</script foo>')):
        print("GAGAL: string UI penutup ber-atribut lolos")
        gagal += 1
    if _shutil.which("node") and not node_check(
            "<script>var a =;</script >"):
        print("GAGAL: node_check penutup spasi rusak lolos")
        gagal += 1
    if _shutil.which("node") and not node_check(
            "<script>var a =;</script foo>"):
        print("GAGAL: node_check penutup ber-atribut rusak lolos")
        gagal += 1
    if "// komentar" in minify_html(
            '<script type="text/livescript">// komentar\n'
            "var a = 1;</script>"):
        print("GAGAL: minify livescript tak jalan")
        gagal += 1
    total = (len(KASUS_SELF_TEST_I18N) + len(KASUS_SELF_TEST_MASKIR)
             + len(KASUS_SELF_TEST_UPLOAD) + len(KASUS_SELF_TEST_CSS)
             + len(KASUS_SELF_TEST_MINIFY) + len(KASUS_SELF_TEST_JS)
             + len(KASUS_SELF_TEST_KOTLIN)
             + len(KASUS_SELF_TEST_CONTENT) + len(kasus_blok))
    if gagal:
        print("SELF TEST GAGAL: %d dari %d kasus meleset"
              % (gagal, total))
        return 1
    print("SELF TEST LOLOS: %d kasus" % total)
    return 0


def _dekode_escape_css(teks: str) -> str:
    """Decode escape CSS (\\68 apus -> hapus) untuk guard bahasa
    (issue #2324): perender CSS membaca escape itu sebagai huruf
    aslinya, jadi kata terlarang tampil utuh."""
    def ganti(cocok):
        kode = cocok.group(1)
        if kode:
            try:
                return chr(int(kode, 16))
            except (ValueError, OverflowError):
                return cocok.group(0)
        return cocok.group(2)

    return re.sub(r"\\(?:([0-9a-fA-F]{1,6})\s?|(.))", ganti, teks,
                  flags=re.S)


def _hits_content_css(block: str, html: str) -> list:
    """Kata terlarang dari nilai content: satu blok style
    (issue #2324): SEMUA string dalam deklarasi dinilai (bukan
    hanya yang pertama), escape CSS di-decode, dan
    content:attr(nama) dinilai dari nilai atribut nama itu di
    HTML (teks yang benar-benar ter-render)."""
    hits = []
    for decl in re.finditer(r"content\s*:\s*([^;{}]+)", block,
                            flags=re.IGNORECASE):
        nilai = decl.group(1)
        # String content yang berurutan ter-render menyatu
        # (issue #2725): "hap" "us" tampil sebagai satu kata,
        # jadi yang dinilai gabungannya, bukan tiap string
        # sendiri-sendiri. attr() di tengah ikut menyatu dengan
        # tiap nilai atributnya sebagai varian render.
        segmen = []
        for token in re.finditer(
                r"\"(?:[^\"\\]|\\.)*\"|'([^'\\]|\\.)*'"
                r"|attr\(\s*([\w-]+)", nilai, re.I):
            if token.group(2):
                nama = re.escape(token.group(2))
                opsi = [cocok.group(1) or cocok.group(2) or ""
                        for cocok in re.finditer(
                            nama + r"\s*=\s*(?:\"([^\"]*)\""
                            r"|'([^']*)')", html)]
                segmen.append(opsi or [""])
            else:
                segmen.append([_dekode_escape_css(
                    token.group(0)[1:-1])])
        varian = [""]
        for opsi in segmen:
            varian = [awal + pilihan for awal in varian
                      for pilihan in opsi][:16]
        for teks_render in varian:
            hits += banned_hits(teks_render)
        # Tiap segmen tetap dinilai sendiri: gabungan "ok"+"hapus"
        # kehilangan batas kata di titik sambungnya.
        for opsi in segmen:
            for pilihan in opsi:
                hits += banned_hits(pilihan)
    return hits


def scan_remote(html=None) -> list:
    if html is None:
        html = read_utf8(OUT)
    # Nilai properti content: di dalam blok style ikut dipindai
    # (issue #536): teks itu ter-render sebagai UI (lencana/label).
    # Dibatasi ke content: saja (issue #540): mengekstrak SEMUA
    # string terkutip menyapu nama berkas aset url("...") dan nilai
    # properti lain yang bukan teks UI — positif palsu.
    hits = []
    # Tag style boleh beratribut (issue #559).
    for block in re.findall(
            r"<style\b" + _EKOR_TAG_BUKA + r"(.*?)" + _PENUTUP_STYLE, html,
                       flags=re.S | re.I):
        hits += _hits_content_css(block, html)
    html = re.sub(r"<style\b" + _EKOR_TAG_BUKA + r".*?" + _PENUTUP_STYLE, "", html,
                  flags=re.S | re.I)
    return hits + banned_hits(strip_comments(html))


def scan_xml() -> list:
    # <item> wajib menoleransi atribut (issue #1053): item plurals
    # Android SELALU beratribut quantity, jadi pola <item> polos tak
    # pernah cocok dan teks plurals lolos guard bahasa seluruhnya.
    hits = []
    for xml_path in sorted(RES_DIR.glob("values*/*.xml")):
        text = read_utf8(xml_path)
        text = re.sub(r"<!--.*?-->", "", text, flags=re.S)
        for m in re.finditer(r"<string[^>]*>(.*?)</string>|<item[^>]*>(.*?)</item>", text, re.S):
            value = (m.group(1) or m.group(2) or "")
            # Buka bungkus CDATA dulu (issue #1818): tanpa ini, kupas
            # tag di bawah menelan seluruh seksi CDATA sebagai satu
            # "tag" raksasa — dari < pada <![CDATA[ sampai > pada ]]> —
            # dan teks di dalamnya tak pernah sampai ke banned_hits.
            # Isi CDATA dipertahankan, hanya penandanya yang dibuang.
            value = value.replace("<![CDATA[", "").replace("]]>", "")
            # Kupas tag inline dulu (issue #1785): kata terlarang yang
            # terpecah tag pemformatan (mis. "ha<b>pus</b>") terbaca
            # sebagai dua fragmen tak berbahaya oleh banned_hits —
            # kupas tag agar kata terbaca menyatu sebelum dipindai.
            # Placeholder %s/%d tak memuat <>, jadi tak terpengaruh.
            value = re.sub(r"<[^>]+>", "", value)
            for word, _ in banned_hits(value):
                hits.append(f"{xml_path.name}:{word}")
    # Layout/menu (issue #1881): teks UI yang di-hardcode di
    # android:text/android:hint/android:title/android:contentDescription
    # lolos karena pindaian di atas hanya membaca values/*.xml. Nilai
    # "@string/..." dan "?attr/..." dilewati — itu referensi, bukan teks
    # literal. Direktori res/xml lain (network_security_config,
    # file_paths, shortcuts, data_extraction_rules) tak memuat teks UI:
    # label shortcuts memakai @string, sisanya konfigurasi — tidak
    # dipindai.
    for xml_path in sorted(RES_DIR.glob("layout*/*.xml")) + sorted(RES_DIR.glob("menu*/*.xml")):
        text = read_utf8(xml_path)
        text = re.sub(r"<!--.*?-->", "", text, flags=re.S)
        for m in re.finditer(
                r"android:(?:text|hint|title|contentDescription|summary|subtitle|label)"
                r"\s*=\s*(?:\"([^\"]*)\"|'([^']*)')", text):
            value = m.group(1) or m.group(2) or ""
            if value.startswith(("@", "?")):
                continue
            for word, _ in banned_hits(value):
                hits.append(f"{xml_path.parent.name}/{xml_path.name}:{word}")
    # Label literal di AndroidManifest (issue #2324): teks yang
    # tampil di launcher; referensi @string dilewati.
    manifest = ROOT / "app" / "src" / "main" / "AndroidManifest.xml"
    if manifest.is_file():
        text = re.sub(r"<!--.*?-->", "", read_utf8(manifest), flags=re.S)
        for m in re.finditer(
                r"android:label\s*=\s*(?:\"([^\"]*)\"|'([^']*)')", text):
            value = m.group(1) or m.group(2) or ""
            if value.startswith(("@", "?")):
                continue
            for word, _ in banned_hits(value):
                hits.append(f"AndroidManifest.xml:{word}")
    return hits


def kotlin_literals(src: str) -> list:
    """Ekstrak isi literal string Kotlin (raw + biasa) untuk guard
    bahasa, termasuk string yang bersarang di dalam ekspresi template
    `${ ... }`. Komentar dan char literal dilewati.

    Menggantikan tokenizer regex satu-pass lama yang buta template
    bersarang (issue #1766): pola string biasa berhenti di kutip
    pertama, sehingga `"${"hapus"}"` terurai sebagai string `"${"` +
    kode `hapus` + string `"}"` dan kata di string dalam tak pernah
    sampai ke banned_hits. Pemindai ini melacak kedalaman kurung di
    dalam `${ ... }`; kutip di sana membuka string bersarang yang
    isinya ikut diperiksa (rekursif — string bersarang boleh memuat
    template lagi)."""
    lits = []
    n = len(src)

    def skip_char(i):
        i += 1
        while i < n:
            if src[i] == "\\":
                i += 2
            elif src[i] == "'":
                return i + 1
            else:
                i += 1
        return i

    def skip_block_comment(i):
        # Komentar blok Kotlin boleh bersarang (issue #2528):
        # berhenti di */ pertama membuat kutip yang masih di dalam
        # komentar luar terbaca membuka string, sehingga literal
        # UI sesudahnya tertelan string semu dan kata terlarang di
        # dalamnya tak sampai ke guard bahasa.
        kedalaman = 1
        i += 2
        while i < n and kedalaman:
            if src.startswith("/*", i):
                kedalaman += 1
                i += 2
            elif src.startswith("*/", i):
                kedalaman -= 1
                i += 2
            else:
                i += 1
        return i

    def scan_raw(i):
        # src[i:i+3] == '"""'; isi raw string dipindai sebagai satu
        # blob seperti tokenizer lama (teks template di dalamnya ikut
        # terbaca banned_hits sebagai bagian blob).
        end = src.find('"""', i + 3)
        if end < 0:
            lits.append(src[i + 3:])
            return n
        lits.append(src[i + 3:end])
        return end + 3

    def scan_string(i):
        # src[i] == '"': string biasa. Kembalikan indeks sesudah kutip
        # penutup; fragmen teks literal ditambahkan ke lits, begitu
        # pula isi string bersarang di ekspresi template.
        buf = []
        i += 1
        while i < n:
            c = src[i]
            if c == "\\":
                buf.append(src[i:i + 2])
                i += 2
            elif c == '"':
                lits.append("".join(buf))
                return i + 1
            elif c == "$" and i + 1 < n and src[i + 1] == "{":
                lits.append("".join(buf))
                buf = []
                i = scan_template(i + 2)
            else:
                buf.append(c)
                i += 1
        lits.append("".join(buf))
        return i

    def scan_template(i):
        # Di dalam ${ ... }: lacak kedalaman kurung; string/char/
        # komentar di dalamnya diperlakukan seperti kode biasa.
        depth = 1
        while i < n and depth > 0:
            c = src[i]
            if c == "{":
                depth += 1
                i += 1
            elif c == "}":
                depth -= 1
                i += 1
            elif c == "/" and src[i + 1:i + 2] == "/":
                while i < n and src[i] != "\n":
                    i += 1
            elif c == "/" and src[i + 1:i + 2] == "*":
                i = skip_block_comment(i)
            elif c == "'":
                i = skip_char(i)
            elif c == '"' and src[i:i + 3] == '"""':
                i = scan_raw(i)
            elif c == '"':
                i = scan_string(i)
            else:
                i += 1
        return i

    i = 0
    while i < n:
        c = src[i]
        if c == "/" and src[i + 1:i + 2] == "/":
            while i < n and src[i] != "\n":
                i += 1
        elif c == "/" and src[i + 1:i + 2] == "*":
            i = skip_block_comment(i)
        elif c == "'":
            i = skip_char(i)
        elif c == '"' and src[i:i + 3] == '"""':
            i = scan_raw(i)
        elif c == '"':
            i = scan_string(i)
        else:
            i += 1
    return lits


def scan_kotlin() -> list:
    hits = []
    # Isi raw string DAN string biasa dipindai (issue #1052): teks UI
    # Indonesia di raw string lolos guard bahasa bila raw string ditelan
    # sebagai token tak-berisi, padahal raw string sungguh dipakai kode
    # produksi (template HTML server, regex, pesan). Komentar dibuang.
    # `//` di dalam string (mis. "https://") ikut termakan token string
    # sehingga tidak dianggap komentar dan tidak merusak pairing.
    # Ekstraksi memakai kotlin_literals (pemindai sadar template,
    # issue #1766) — bukan regex lagi.
    for path in sorted(JAVA_DIR.rglob("*.kt")) + sorted(JAVA_DIR.rglob("*.java")):
        src = read_utf8(path)
        for lit in kotlin_literals(src):
            for word, _ in banned_hits(lit):
                hits.append(f"{path.name}:{word}")
    # Literal string extract.js (issue #2324): teks yang disuntik
    # ke halaman bisa jadi UI; komentar Indonesianya bukan UI,
    # jadi hanya literalnya yang dinilai. docs/index.html sengaja
    # TIDAK dipindai: landing page itu dwibahasa dengan default
    # Indonesia (keputusan produk, lihat kepala berkasnya).
    extract_js = ROOT / "app" / "src" / "main" / "assets" / "extract.js"
    if extract_js.is_file():
        masked = _maskir_js(read_utf8(extract_js), blanko_string=False)
        for lit in re.findall(
                r'"(?:[^"\\]|\\.)*"|\'(?:[^\'\\]|\\.)*\''
                r"|`(?:[^`\\]|\\.)*`", masked):
            for word, _ in banned_hits(lit[1:-1]):
                hits.append(f"extract.js:{word}")
    return hits

def script_blocks(html: str) -> list:
    """(tipe, isi) tiap blok <script> inline (issue #2394).

    Atribut type menentukan cara menilai: tanpa type / JavaScript
    klasik dinilai sebagai .js, module sebagai .mjs (import/export
    sah di sana tetapi ditolak node --check atas .js), dan tipe
    non-JS (application/json, text/plain, ...) bukan kode sehingga
    dilewati node_check — dulu semua blok dipaksa .js dan bentuk
    sah itu jadi positif palsu. Blok ber-src eksternal ber-isi
    kosong tak dinilai (isinya tak ada di berkas ini)."""
    blocks = []
    for m in re.finditer(
            r"(<script\b" + _EKOR_TAG_BUKA + r")(.*?)" + _PENUTUP_SCRIPT,
            html, re.S | re.I):
        # Atribut diurai sadar kutip (issue #3019), bukan regex
        # type= bebas yang tertipu data-type/nilai atribut lain.
        tipe = _esensi_tipe(
            _atribut_tag_buka(m.group(1)).get("type"))
        blocks.append((tipe, m.group(2)))
    return blocks


def node_check(html=None) -> list:
    errors = []
    if html is None:
        html = read_utf8(OUT)
    scripts = [(tipe, body) for tipe, body in script_blocks(html)
               if _tipe_js(tipe) and body.strip()]
    for i, (tipe, script) in enumerate(scripts):
        suffix = ".mjs" if tipe == "module" else ".js"
        with tempfile.NamedTemporaryFile("w", suffix=suffix, delete=False, encoding="utf-8") as f:
            f.write(script)
            name = f.name
        try:
            # Timeout (issue #1314): node yang macet tak boleh menggantung
            # gerbang tanpa batas.
            proc = subprocess.run(
                ["node", "--check", name], capture_output=True, text=True,
                timeout=30
            )
            if proc.returncode != 0:
                errors.append(f"script #{i}: {proc.stderr.strip()}")
        except subprocess.TimeoutExpired:
            errors.append(f"script #{i}: node --check melewati batas 30 detik")
        except FileNotFoundError:
            errors.append("node tidak ditemukan di PATH (dibutuhkan untuk --check)")
        finally:
            Path(name).unlink(missing_ok=True)
    return errors


def run_upload_smoke() -> str:
    # Smoke test alur upload klien (stub DOM/XHR, tanpa dependensi). Menangkap
    # regresi seperti argumen uploadFiles() yang tertukar (listEl = callback).
    script = ROOT / "scripts" / "upload_smoke_test.js"
    try:
        proc = subprocess.run(
            ["node", str(script)], capture_output=True, text=True, cwd=str(ROOT),
            timeout=120
        )
    except subprocess.TimeoutExpired:
        return "smoke test upload melewati batas 120 detik (node macet?)"
    except FileNotFoundError:
        return "node tidak ditemukan di PATH (dibutuhkan untuk smoke test upload)"
    if proc.returncode != 0:
        return (proc.stderr or proc.stdout or "").strip()
    print((proc.stdout or "").strip())
    # Smoke extract.js (issue #2721) di gerbang yang sama: skrip
    # itu milik PR yang dinilai di job verify pull_request_target,
    # jadi ia hanya jalan di cabang yang sama dengan smoke upload.
    script_extract = ROOT / "scripts" / "extract_smoke_test.js"
    try:
        proc = subprocess.run(
            ["node", str(script_extract)], capture_output=True,
            text=True, cwd=str(ROOT), timeout=120)
    except subprocess.TimeoutExpired:
        return "smoke test extract melewati batas 120 detik"
    if proc.returncode != 0:
        return (proc.stderr or proc.stdout or "").strip()
    print((proc.stdout or "").strip())
    return ""


def _maskir_js(teks: str, blanko_string: bool = True) -> str:
    """Blanko isi string/template/regex DAN komentar JS (issue #2097).

    Mengembalikan salinan sepanjang teks asli: tiap karakter di dalam
    literal string, template literal, literal regex, dan komentar
    diganti spasi (baris baru dipertahankan), kode di luarnya utuh.
    Panjang yang sama menjaga posisi relatif tetap sejajar dengan teks
    asli sehingga pencari pola bisa bekerja atas hasil maskiran.

    Bila blanko_string False, isi string/regex disalin utuh dan hanya
    komentar yang diblanko — dipakai untuk membaca ISI argumen
    (mis. 'fsProgressList' yang sah berada di dalam string literal
    getElementById('fsProgressList')), sementara struktur (kurung
    dan pencarian panggilan) tetap memakai maskiran penuh agar
    string/komentar tak bisa mengacaukan hitungan.

    Pemindai ini saudara _buang_komentar_js_src dan memakai heuristik
    token-sebelumnya yang sama untuk membedakan '/' pembuka regex dari
    '/' pembagian. Penutup `)` dibedakan lewat tumpukan kurung (issue
    #2121, diport dari saudara itu): `)` yang menutup kondisi
    if/for/while/switch/catch membuka regex, `)` lain
    (pemanggilan/grup) tetap pembagian. Batas heuristik yang diterima: pembagian langsung
    sesudah '++'/'--' bisa terbaca sebagai regex; template literal
    diblanko utuh termasuk isi ${...} (kode sah selalu berimbang di
    dalamnya, jadi pencocok kurung/kurawal di luarnya tak terganggu).
    """
    out = []
    i, n = 0, len(teks)
    prev = ""  # "" awal | "op" operator | "val" nilai
    kata_terakhir = None  # identifier terakhir (None bila token lain)
    tumpukan_kurung = []  # True bila '(' membuka kondisi pernyataan

    def blanko(j0: int, j1: int) -> None:
        for k in range(j0, j1):
            out.append("\n" if teks[k] == "\n" else " ")

    while i < n:
        c = teks[i]
        if c in "'\"`":
            j = i + 1
            while j < n:
                if teks[j] == "\\":
                    j += 2
                    continue
                if teks[j] == c:
                    j += 1
                    break
                if c != "`" and teks[j] == "\n":
                    break
                j += 1
            tertutup = j > i + 1 and j <= n and teks[j - 1] == c
            if blanko_string:
                out.append(c)
                blanko(i + 1, j - 1 if tertutup else j)
                if tertutup:
                    out.append(c)
            else:
                out.append(teks[i:j])
            i = j
            prev = "val"
            kata_terakhir = None
            continue
        if c == "/" and i + 1 < n and teks[i + 1] == "/":
            j = teks.find("\n", i)
            j = n if j == -1 else j
            blanko(i, j)
            i = j
            prev = "op"
            continue
        if c == "/" and i + 1 < n and teks[i + 1] == "*":
            j = teks.find("*/", i + 2)
            j = n if j == -1 else j + 2
            blanko(i, j)
            i = j
            prev = "op"
            continue
        if c == "/" and prev != "val":
            j = i + 1
            in_class = False
            ok = False
            while j < n:
                ch = teks[j]
                if ch == "\\":
                    j += 2
                    continue
                if ch == "\n":
                    break
                if ch == "[":
                    in_class = True
                elif ch == "]":
                    in_class = False
                elif ch == "/" and not in_class:
                    ok = True
                    j += 1
                    break
                j += 1
            if ok:
                while j < n and teks[j].isalpha():
                    j += 1
                if blanko_string:
                    out.append("/")
                    blanko(i + 1, j)
                else:
                    out.append(teks[i:j])
                i = j
                prev = "val"
                kata_terakhir = None
                continue
            out.append(c)
            i += 1
            prev = "op"
            kata_terakhir = None
            continue
        if c.isalnum() or c in "_$":
            j = i
            while j < n and (teks[j].isalnum() or teks[j] in "_$"):
                j += 1
            kata = teks[i:j]
            out.append(kata)
            prev = "op" if kata in _JS_KATA_EKSPRESI else "val"
            # Kata terakhir diingat apa adanya (termasuk spasi/
            # komentar sesudahnya yang tak meresetnya): '(' berikut
            # memakainya untuk vonis kondisi pernyataan.
            kata_terakhir = kata
            i = j
            continue
        out.append(c)
        if c == "(":
            # Ingat apakah kurung ini membuka kondisi pernyataan:
            # hanya kata kunci if/for/while/switch/catch tepat
            # sebelumnya yang menandainya.
            tumpukan_kurung.append(kata_terakhir in _JS_KATA_KONDISI)
            kata_terakhir = None
            prev = "op"
        elif c == ")":
            # Penutup kondisi pernyataan -> pernyataan baru boleh
            # diawali regex; penutup lain (pemanggilan/grup, atau
            # ')' yatim tanpa pasangan) -> nilai selesai, '/'
            # sesudahnya pembagian. Tumpukan menjamin kurung
            # bersarang dinilai per pasangannya sendiri:
            # `if (f(x)) /re/` memakai pasangan luar (if), bukan
            # pasangan dalam (pemanggilan f).
            kondisi = tumpukan_kurung.pop() if tumpukan_kurung else False
            prev = "op" if kondisi else "val"
            kata_terakhir = None
        elif c == "]":
            prev = "val"
            kata_terakhir = None
        elif not c.isspace():
            prev = "op"
            kata_terakhir = None
        i += 1
    return "".join(out)


def _tutup_seimbang(masked: str, buka: int, buka_ch: str, tutup_ch: str) -> int:
    """Indeks penutup yang memasangkan pembuka di `buka`, atau -1.

    Bekerja atas teks TERmaskir (isi string/komentar sudah spasi),
    jadi kurung/kurawal di dalam literal tak bisa mengacaukan hitungan.
    """
    depth = 0
    for i in range(buka, len(masked)):
        ch = masked[i]
        if ch == buka_ch:
            depth += 1
        elif ch == tutup_ch:
            depth -= 1
            if depth == 0:
                return i
    return -1


def _pisah_argumen_top(ter_maskir: str) -> list:
    """Rentang (awal, akhir) tiap argumen di [ter_maskir], dipisah
    koma level teratas saja.

    [ter_maskir] adalah salinan yang isi string/komentarnya sudah
    diblanko, jadi koma di dalam string tak bisa memotong dan
    kurung/kurawal di dalam string tak bisa mengacaukan kedalaman
    — koma di dalam kurung fungsi/panggilan/daftar ikut aman.
    Rentang berlaku 1:1 untuk salinan tanpa-komentar (blanking
    mempertahankan panjang), jadi isi argumen yang sama bisa
    dibaca dari sana dengan rentang yang sama.
    """
    rentang = []
    dalam = 0
    awal = 0
    for i, c in enumerate(ter_maskir):
        if c in "([{":
            dalam += 1
        elif c in ")]}":
            dalam -= 1
        elif c == "," and dalam == 0:
            rentang.append((awal, i))
            awal = i + 1
    rentang.append((awal, len(ter_maskir)))
    return rentang


def _adalah_callback(arg_maskir: str) -> bool:
    """True bila [arg_maskir] berbentuk callback done.

    [arg_maskir] dibaca dari salinan ter-maskir penuh: string
    sudah jadi spasi, jadi `=>`/`function` di dalam string tak
    bisa menyamar sebagai callback. Bentuk yang dikenal (issue
    #2152): ekspresi `function` (tanpa spasi, bernama, maupun
    anonim), arrow function (`=>`, satu/dua parameter), dan
    referensi lewat variabel/anggota (`done`, `handlers.done`)
    — yang terakhir tak membawa kata `function` maupun `=>`,
    tetapi di slot sebelum listEl hanya referensi callback yang
    sah. Bukan callback: pemanggilan yang menghasilkan callback
    (`buatCallback()`) dan literal lain — keduanya tetap
    fail-loud "pola tidak ditemukan" (residu).
    """
    isi = arg_maskir.strip()
    if not isi:
        return False
    if re.search(r"\bfunction\b", isi) or "=>" in isi:
        return True
    return re.fullmatch(
        r"[A-Za-z_$][\w$]*(?:\.[A-Za-z_$][\w$]*)*", isi
    ) is not None


def check_upload_call(text: str) -> list:
    # Guard regresi: pemanggilan uploadFiles() di startFsUpload pernah
    # tertukar urutannya (fsProgressList dikirim sebagai `done`, callback
    # sebagai `listEl`) sehingga upload selalu gagal diam-diam dengan
    # "listEl.appendChild is not a function". Pastikan callback (argumen
    # ke-8 = done) SELALU mendahului fsProgressList (argumen ke-9 = listEl).
    problems = []
    # Jangkar pada DEFINISI di awal baris (issue #627): teks penanda
    # polos bisa dibajak kemunculan lebih awal di komentar sehingga
    # jangkar bergeser ke sebelum definisi uploadFiles dan guard
    # menilai daftar parameter definisi (lolos vakum).
    # Jangkar dicari di maskiran SELURUH teks (issue #2279):
    # definisi palsu di dalam komentar blok/string/template yang
    # diawali baris `function startFsUpload(` dulu membajak
    # jangkar sehingga panggilan nyata yang tertukar tak pernah
    # dinilai. Maskiran sepanjang teks asli, posisi sejajar.
    m_def = re.search(
        r"(?m)^\s*function startFsUpload\s*\(", _maskir_js(text)
    )
    start = m_def.start() if m_def else -1
    if start < 0:
        # Fail-closed (issue #194): jangkar hilang/berganti nama tidak
        # boleh menonaktifkan guard ini diam-diam.
        problems.append(
            "startFsUpload tidak ditemukan — guard argumen uploadFiles() "
            "tidak bisa memeriksa (jangkar hilang/berganti nama?)"
        )
        return problems
    # Maskir dari jangkar ke akhir berkas (issue #2097): panggilan di
    # dalam komentar/string/regex ikut termaskir sehingga tak lagi
    # dihitung sebagai panggilan nyata — dan SEMUA panggilan nyata di
    # dalam tubuh startFsUpload diperiksa, bukan hanya yang pertama.
    # Dua salinan sejajar posisi: maskiran penuh untuk struktur
    # (kurung + pencarian panggilan), tanpa-komentar saja untuk isi
    # argumen (fsProgressList sah berada di dalam string literal).
    masked = _maskir_js(text[start:])
    tanpa_komentar = _maskir_js(text[start:], blanko_string=False)
    tutup_param = _tutup_seimbang(masked, m_def.end() - start - 1, "(", ")")
    if tutup_param < 0:
        problems.append("startFsUpload: daftar parameter tidak bisa diurai")
        return problems
    buka = masked.find("{", tutup_param)
    if buka < 0:
        problems.append("startFsUpload: tubuh fungsi tidak ditemukan")
        return problems
    tutup = _tutup_seimbang(masked, buka, "{", "}")
    if tutup < 0:
        problems.append(
            "startFsUpload: tubuh fungsi tidak bisa diurai "
            "(kurung kurawal tak seimbang)"
        )
        return problems
    body = masked[buka + 1:tutup]
    panggilan = [
        m for m in re.finditer(r"uploadFiles\(", body)
        if not body[max(0, m.start() - 9):m.start()].endswith("function ")
    ]
    if not panggilan:
        problems.append("startFsUpload tidak memanggil uploadFiles()")
        return problems
    for nomor, m in enumerate(panggilan, 1):
        akhir = _tutup_seimbang(body, m.end() - 1, "(", ")")
        if akhir < 0:
            problems.append(
                f"uploadFiles() ke-{nomor}: argumen tidak bisa diurai"
            )
            continue
        # Rentang argumen diambil dari pencocok kurung atas maskiran
        # penuh (tahan terhadap kurung di dalam string), isinya dibaca
        # dari salinan tanpa-komentar (string literal utuh).
        # Urutan dinilai dari ARGUMEN KE-8/KE-9 (issue #2152),
        # bukan pencarian string persis: pola lama menuntut harfiah
        # `function (ok, failed)` sehingga refactor callback ke
        # arrow function / tanpa spasi / bernama / lewat variabel
        # memerahkan gerbang dengan pesan menyesatkan ("pola tidak
        # ditemukan", bukan "argumen tertukar"). Kontrak yang
        # dijaga (lihat kepala fungsi): argumen ke-8 = callback
        # done (bentuk apa pun yang dikenal _adalah_callback),
        # ke-9 = listEl (memuat fsProgressList). Indeks, bukan
        # "dua terakhir": pengenal telanjang di slot mana pun
        # terbaca sebagai callback, jadi tanpa indeks panggilan
        # yang kehilangan callback-nya (8 argumen, `d` di slot
        # callback) akan lolos diam-diam. Bila keduanya bertukar
        # tempat, vonisnya tetap "tertuka r"; bila salah satunya
        # hilang/bukan callback, vonisnya "pola tidak ditemukan"
        # (fail-loud, bukan lolos diam-diam). Argumen ke-10 dan
        # seterusnya (bila kelak ditambah sesudah listEl) tak
        # memengaruhi vonis; sisipan sebelum callback menggeser
        # indeks dan sengaja fail-loud supaya guard diperbarui.
        args = tanpa_komentar[buka + 1 + m.end():buka + 1 + akhir]
        args_maskir = masked[buka + 1 + m.end():buka + 1 + akhir]
        rentang = _pisah_argumen_top(args_maskir)
        bagian = [args[a:b] for a, b in rentang]
        bagian_maskir = [args_maskir[a:b] for a, b in rentang]
        if len(bagian) < 9:
            problems.append(
                f"uploadFiles() ke-{nomor}: pola argumen "
                "(callback/fsProgressList) tidak ditemukan"
            )
            continue
        terakhir = bagian[8]
        sebelum = bagian_maskir[7]
        if "fsProgressList" in terakhir and _adalah_callback(sebelum):
            continue
        if "fsProgressList" in bagian[7] and _adalah_callback(
            bagian_maskir[8]
        ):
            problems.append(
                f"uploadFiles() ke-{nomor}: argumen done/listEl tertukar "
                "- callback harus sebelum fsProgressList"
            )
            continue
        problems.append(
            f"uploadFiles() ke-{nomor}: pola argumen "
            "(callback/fsProgressList) tidak ditemukan"
        )
    return problems


def _out_tak_sinkron(minified: str, problems: list) -> bool:
    """True bila OUT tak sinkron ATAU tak terbaca (issue #727).

    Perbandingan sinkron ini satu-satunya titik baca #715 yang dulu
    tak terjaga: remote.html non-UTF-8 melempar BerkasTakTerbaca
    keluar dari --check sebagai traceback. Kini vonisnya problem
    bernama, dan perbandingan dilewati."""
    try:
        return read_utf8(OUT) != minified
    except BerkasTakTerbaca as exc:
        problems.append(str(exc))
        return False


def main() -> int:
    # Pemilihan mode KETAT (issue #806): dulu argumen pertama apa pun
    # selain persis "--check" jatuh ke mode TULIS — salah ketik seperti
    # --chek menimpa remote.html lalu keluar 0, mengubah gerbang sinkron
    # menjadi "selalu sinkronkan sendiri lalu lulus". Kini hanya dua
    # bentuk sah: tanpa argumen (tulis) atau tepat --check; sisanya
    # error pemakaian dengan exit 2 dan tanpa menyentuh berkas apa pun.
    args = sys.argv[1:]
    if args == ["--self-test"]:
        return _self_test()
    if args not in ([], ["--check"]):
        print(
            "ERROR: argumen tidak dikenal: " + " ".join(args) +
            " — pemakaian: prepare_remote.py [--check | --self-test]"
        )
        return 2
    if not SRC.exists():
        print(f"ERROR: {SRC} tidak ditemukan.")
        return 1
    try:
        src_text = read_utf8(SRC)
    except BerkasTakTerbaca as exc:
        print(f"ERROR: {exc}")
        return 1
    minified = minify_html(src_text)

    if args == ["--check"]:
        problems = []

        # OUT hilang wajib vonis bernama (issue #626): dulu
        # perbandingan sinkron melewatkannya diam-diam dan
        # node_check/scan_remote membacanya tanpa penjaga sehingga
        # gerbang mati traceback FileNotFoundError — kelas gerbang
        # yang tak membedakan berkas hilang dari rusak.
        if not OUT.exists():
            problems.append(
                f"{OUT.name} hilang — aset terbit wajib ada dan ter-commit "
                "berpasangan dengan remote.src.html; bangkitkan dengan: "
                "python3 scripts/prepare_remote.py"
            )
        elif _out_tak_sinkron(minified, problems):
            problems.append(
                f"{OUT.name} TIDAK sinkron dengan remote.src.html — "
                "jalankan: python3 scripts/prepare_remote.py lalu commit keduanya."
            )

        try:
            js_errors = node_check() if OUT.exists() else []
        except BerkasTakTerbaca as exc:
            problems.append(str(exc))
            js_errors = []
        if js_errors:
            problems.append("node --check gagal: " + " | ".join(js_errors))

        try:
            remote_hits = scan_remote() if OUT.exists() else []
        except BerkasTakTerbaca as exc:
            problems.append(str(exc))
            remote_hits = []
        if remote_hits:
            problems.append(
                "remote.html memuat kata Indonesia: "
                + ", ".join(sorted({w for w, _ in remote_hits}))
            )
        # Direktori sumber pindaian hilang wajib vonis bernama (issue
        # #687): glob atas direktori yang tak ada menghasilkan daftar
        # kosong yang terbaca "0 kata terlarang" sehingga gerbang lolos
        # hampa — kelas yang sama dengan OUT hilang (#626), sisi sumber.
        for scan_dir, pola in ((VALUES_DIR, "*.xml"), (LAYOUT_DIR, "*.xml"),
                               (MENU_DIR, "*.xml"), (JAVA_DIR, "**/*.kt")):
            if scan_dir.is_dir() and not any(scan_dir.glob(pola)):
                # Ada tetapi kosong = pindaian hampa yang sama
                # (issue #2394): is_dir saja dulu meloloskannya.
                problems.append(
                    "direktori sumber pindaian kosong: "
                    + str(scan_dir.relative_to(ROOT))
                    + f" — tak ada berkas {pola} yang dinilai; "
                    "kembalikan isinya atau perbarui jalur pindaian "
                    "di prepare_remote.py"
                )
            if not scan_dir.is_dir():
                problems.append(
                    "direktori sumber pindaian hilang: "
                    + str(scan_dir.relative_to(ROOT))
                    + " — pindaian bahasa tidak menilai satu berkas pun; "
                    "kembalikan direktorinya atau perbarui jalur pindaian "
                    "di prepare_remote.py"
                )
        try:
            xml_hits = scan_xml()
        except BerkasTakTerbaca as exc:
            problems.append(str(exc))
            xml_hits = []
        if xml_hits:
            problems.append("res XML memuat kata Indonesia: " + ", ".join(xml_hits))
        try:
            kt_hits = scan_kotlin()
        except BerkasTakTerbaca as exc:
            problems.append(str(exc))
            kt_hits = []
        if kt_hits:
            problems.append("string literal Kotlin memuat kata Indonesia: " + ", ".join(kt_hits))

        problems.extend(check_upload_call(src_text))
        problems.extend(check_minify_assumptions(src_text))

        if os.environ.get("DM_SKIP_UPLOAD_SMOKE") == "1" and not (
                os.environ.get("CI") in ("true", "1")
                and os.environ.get("GITHUB_EVENT_NAME") == "pull_request_target"):
            # Saklar bocor ke lokal / event lain (issue #2394): dulu
            # hanya peringatan, sehingga lingkungan lokal yang
            # mewarisi variabel ini melewati smoke diam-diam.
            # Satu-satunya pemakai sah adalah job verify
            # pull_request_target di CI; di luar itu gagal bernama.
            problems.append(
                "DM_SKIP_UPLOAD_SMOKE=1 di luar job verify "
                "pull_request_target — smoke test upload wajib "
                "berjalan; hapus variabel itu dari lingkungan"
            )
        elif os.environ.get("DM_SKIP_UPLOAD_SMOKE") == "1":
            # Saklar resmi (issue #1809): smoke test menjalankan skrip
            # halaman remote.src.html di node (vm.runInNewContext di
            # upload_smoke_test.js) — di job verify atas PR, skrip itu
            # milik PR yang dinilai dan tak boleh dieksekusi. Dilewati
            # HANYA lewat saklar ini dan selalu berlog keras, agar
            # kelalaian menyetel/melepasnya terlihat di log job.
            print(
                "PERINGATAN: smoke test upload DILEWATI "
                "(DM_SKIP_UPLOAD_SMOKE=1) — khusus job verify PR; "
                "smoke tetap wajib hijau lokal + build CI."
            )
        else:
            smoke_error = run_upload_smoke()
            if smoke_error:
                problems.append("smoke test upload gagal: " + smoke_error)

        if problems:
            print("CHECK GAGAL:")
            for p in problems:
                print(" -", p)
            return 1
        print(
            f"CHECK OK: {OUT.name} sinkron, JS valid, "
            f"UI Inggris ({len(minified.encode('utf-8'))} bytes)."
        )
        return 0

    # Mode tulis menjalankan guard yang sama atas hasil minify
    # SEBELUM menulis (issue #2394): dulu OUT bisa terbit sinkron
    # tetapi melanggar guard banned/upload/node sampai --check
    # berikutnya, dan penulisannya tak atomik (putus di tengah =
    # remote.html setengah). Kini pelanggaran = tak menulis sama
    # sekali, dan tulisan lewat berkas sementara + os.replace.
    asumsi = check_minify_assumptions(src_text)
    asumsi.extend(check_upload_call(src_text))
    remote_hits = scan_remote(minified)
    if remote_hits:
        asumsi.append(
            "remote.html memuat kata Indonesia: "
            + ", ".join(sorted({w for w, _ in remote_hits})))
    js_errors = node_check(minified)
    if js_errors:
        asumsi.append("node --check gagal: " + " | ".join(js_errors))
    if asumsi:
        print("ERROR: guard dilanggar — remote.html TIDAK ditulis:")
        for p_ in asumsi:
            print(" -", p_)
        return 1
    try:
        fd, tmp_name = tempfile.mkstemp(
            dir=str(OUT.parent), prefix=".remote-", suffix=".tmp")
        try:
            with os.fdopen(fd, "w", encoding="utf-8") as f:
                f.write(minified)
            os.replace(tmp_name, OUT)
        except BaseException:
            Path(tmp_name).unlink(missing_ok=True)
            raise
    except OSError as exc:
        # Direktori assets hilang/ter-rename di clone lokal (issue
        # #758): vonis bernama + petunjuk, bukan traceback mentah —
        # sejajar penjaga baca SRC (BerkasTakTerbaca) dan mode --check
        # untuk kasus remote.html yang hilang.
        print(
            f"ERROR: gagal menulis {OUT.relative_to(ROOT)} "
            f"({exc.__class__.__name__}: {exc}). "
            "Periksa direktori app/src/main/assets ada."
        )
        return 1
    print(
        f"OK: {SRC.name} -> {OUT.name} "
        f"({len(src_text.encode('utf-8'))} -> {len(minified.encode('utf-8'))} bytes)."
    )
    return 0


if __name__ == "__main__":
    sys.exit(main())
