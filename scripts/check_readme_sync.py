#!/usr/bin/env python3
"""Guard CI: struktur heading README.md vs README.en.md harus sinkron.

Teks boleh berbeda (terjemahan), tapi LEVEL dan URUTAN heading wajib sama
supaya kedua dokumen tidak melenceng. Exit 0 = sinkron, 1 = tidak sinkron.
"""
import re
import sys
from pathlib import Path


def headings(path: Path) -> list[int]:
    levels = []
    # Lacak blok kode berpagar (issue #527): baris mirip-heading di
    # dalam contoh kode (mis. komentar konfigurasi) BUKAN heading —
    # tanpa pelacakan ini ia terhitung heading hantu dan menyalahkan
    # struktur dokumen yang sebenarnya sinkron.
    # Pagar dicatat KARAKTER + PANJANGNYA (issue #534): CommonMark
    # mengakui pagar ~~~ dan pagar lebih panjang (4+ backtick, pola
    # wajar untuk mendokumentasikan contoh pagar di dalam pagar);
    # penutup harus sekarakter dan sepanjang minimal pembuka, tanpa
    # info string.
    fence_char = ""
    fence_len = 0
    # Baris teks sebelumnya (untuk heading Setext, issue #1082):
    # heading gaya Judul\n=== / Judul\n--- dan heading di dalam
    # blockquote (> ## Judul) dulu tak terlihat pencocokan ATX kolom 0,
    # jadi menambahkannya di satu README saja lolos sebagai 'sinkron'.
    prev_text = False
    in_html_comment = False
    # utf-8-sig (issue #742): BOM di awal berkas (bawaan beberapa editor
    # Windows) dibuang saat decode — dengan utf-8 polos BOM menempel pada
    # heading pertama sehingga heading itu tak terhitung dan guard salah
    # vonis "tidak sinkron". Byte non-UTF-8 sungguhan tetap melempar
    # UnicodeDecodeError seperti sebelumnya (vonis bernama #613).
    for raw_line in path.read_text(encoding="utf-8-sig").splitlines():
        # Heading di komentar HTML bukan heading (issue #2392):
        # buang segmen <!-- ... -->, termasuk lintas baris.
        line = raw_line
        while True:
            if in_html_comment:
                end = line.find("-->")
                if end < 0:
                    line = ""
                    break
                line = line[end + 3:]
                in_html_comment = False
            start = line.find("<!--")
            if start < 0:
                break
            end = line.find("-->", start + 4)
            if end < 0:
                line = line[:start]
                in_html_comment = True
                break
            line = line[:start] + line[end + 3:]
        # Pagar HANYA dikenali dengan indentasi 0-3 spasi (issue #1719):
        # CommonMark menganggap ``` terindentasi 4+ spasi sebagai blok
        # kode terindentasi, BUKAN pagar — versi lama memakai
        # line.lstrip() sehingga pagar di dalam contoh kode terindentasi
        # membuka/menutup fence hantu dan mengacaukan hitungan heading.
        fm = re.match(r"^ {0,3}(`{3,}|~{3,})", line) or re.match(
            r"^ {0,3}(?:>\s?)+(`{3,}|~{3,})", line)
        if fence_char:
            if (
                fm
                and fm.group(1)[0] == fence_char
                and len(fm.group(1)) >= fence_len
                and not line[fm.end():].strip()
            ):
                fence_char = ""
                fence_len = 0
            continue
        if fm:
            fence_char = fm.group(1)[0]
            fence_len = len(fm.group(1))
            prev_text = False
            continue
        # Heading di dalam blockquote: > ## Judul (issue #1082).
        bq = re.match(r"^(?:>\s?)+(#{1,6})\s+", line)
        if bq:
            levels.append(len(bq.group(1)))
            prev_text = False
            continue
        # Heading HTML mentah (issue #1719): <h2>Judul</h2> dirender
        # GitHub sebagai heading sungguhan — tanpa ini dua README yang
        # memakai <h2> dengan struktur berbeda terbaca "0 vs 0" dan
        # lolos sebagai sinkron. Tag pembuka saja cukup (tutup boleh
        # absen — blok HTML tetap heading), atribut dan huruf besar
        # diizinkan; di dalam pagar sudah ditangani di atas.
        # Tag boleh muncul DI MANA PUN pada baris (issue #1788):
        # <div><h2>...</h2></div> sebaris sama-sama heading sungguhan
        # di render GitHub — jangkar awal baris #1719 melewatkannya,
        # jadi SEMUA kemunculan per baris dikumpulkan (satu baris bisa
        # memuat dua heading sebaris).
        # Span kode inline dibuang dulu (issue #2392): `<h2>` di
        # dalam backtick contoh kode, bukan heading.
        tanpa_kode = re.sub(r"(`+).*?\1", " ", line)
        hms = list(re.finditer(r"<h([1-6])(\s[^>]*)?>", tanpa_kode, re.I))
        # ATX boleh terindentasi 0-3 spasi menurut CommonMark
        # (issue #1105): GitHub me-rendernya sebagai heading
        # sungguhan, jadi jangkar kolom 0 buta terhadapnya.
        # ATX dan HTML sebaris sama-sama dihitung menurut posisi
        # (issue #2392): "# A <h2>x</h2>" = [1, 2].
        m = re.match(r"^ {0,3}(#{1,6})\s+", line)
        if hms or m:
            found = [(h.start(), int(h.group(1))) for h in hms]
            if m:
                found.append((m.start(1), len(m.group(1))))
            levels.extend(level for _, level in sorted(found))
            prev_text = False
            continue
        # Garis bawah Setext (issue #1082): === sesudah baris teks =
        # heading level 1, --- = level 2. Tanpa baris teks sebelumnya
        # (sesudah baris kosong/heading lain) --- adalah thematic
        # break dan === bukan apa-apa \u2014 keduanya bukan heading.
        sx = re.match(r"^ {0,3}(=+|-+)\s*$", line)
        if sx and prev_text:
            levels.append(1 if sx.group(1).startswith("=") else 2)
            prev_text = False
            continue
        prev_text = bool(line.strip()) and not re.match(
            r"^ {0,3}(?:[-*+]|\d+[.)])\s+|^>", line)
    return levels


def main() -> int:
    id_path = Path("README.md")
    en_path = Path("README.en.md")
    if not id_path.exists() or not en_path.exists():
        print("::error::README.md / README.en.md tidak ditemukan.")
        return 1
    # Baca per berkas dengan vonis bernama (issue #613): README yang
    # tersimpan non-UTF-8 (Latin-1/UTF-16) dulu menggugurkan guard ini
    # dengan traceback UnicodeDecodeError mentah — dan pemanggilnya
    # (cek-cepat) menelan semua kegagalan menjadi pesan 'struktur
    # heading tidak sinkron' yang salah total.
    levels: dict[str, list[int]] = {}
    for label, path in (("README.md", id_path), ("README.en.md", en_path)):
        try:
            levels[label] = headings(path)
        except (OSError, UnicodeDecodeError) as exc:
            print(f"::error::{label} tak terbaca sebagai UTF-8: {exc}")
            return 1
    id_levels = levels["README.md"]
    en_levels = levels["README.en.md"]
    if not id_levels or not en_levels:
        # Kosong bukan sinkron (issue #2392): dua README tanpa
        # heading sama sekali adalah kerusakan, bukan kesepakatan.
        print("::error::README tanpa heading; struktur tak bisa dinilai sinkron.")
        print(f"README.md   : {id_levels}")
        print(f"README.en.md: {en_levels}")
        return 1
    if id_levels != en_levels:
        print("::error::Struktur heading README.md dan README.en.md tidak sinkron.")
        print(f"README.md   : {id_levels}")
        print(f"README.en.md: {en_levels}")
        return 1
    print(f"OK: struktur heading sinkron ({len(id_levels)} heading, level sama).")
    return 0


if __name__ == "__main__":
    sys.exit(main())
