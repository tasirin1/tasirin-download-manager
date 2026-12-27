#!/usr/bin/env python3
"""Gerbang kunci PGP verification-metadata.xml (issue #1990).

Regenerasi metadata dulu bersifat TOFU: kunci baru apa pun yang dibawa
artefak langsung tercatat sebagai tepercaya bila maintainer melewatkan
pemeriksaan manual terhadap halaman KEYS resmi penerbit. Skrip ini
menutup celah itu: setiap trusted-key di
gradle/verification-metadata.xml harus tercantum di daftar kunci yang
dikenal (gradle/verification-known-keys.txt, dipelihara manual).
Kunci tak dikenal = exit 1; kunci baru hanya masuk daftar sesudah
fingerprint-nya diperiksa manusia. Varian tetangga yang sama-sama
melemahkan verifikasi ikut digerbang (issue #2491): ignored-key wajib
tercantum di gradle/verification-ignored-keys.txt, sedangkan
trusted-artifacts/trust dan key-servers/key-server dilarang sama
sekali, dan anak <configuration> di luar daftar dikenal ditolak.
Scope kepercayaan ikut digerbang (issue #2524): setiap scope
trusted-key/trusting wajib tercantum persis di
gradle/verification-known-scopes.txt — kunci dikenal tak bisa
diperluas diam-diam menjadi kepercayaan global atau grup lain.

Dipakai dua tempat: langkah gerbang di workflow
.github/workflows/update-deps-verification.yml (sesudah regenerasi,
sebelum metadata di-commit) dan gerbang lokal/CI lewat
scripts/check_repo.py. Hanya pustaka standar; tanpa jaringan, tanpa
Gradle, tanpa SDK.
"""

from __future__ import annotations

import argparse
import re
import sys
import xml.etree.ElementTree as ET
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
# Fingerprint OpenPGP v4 (40 hex) dan v5 (64 hex, issue #2327).
SIDIK = re.compile(r"^(?:[0-9A-F]{40}|[0-9A-F]{64})$")
# Id kunci pendek ignored-key (16 hex) atau fingerprint penuh.
SIDIK_ABAI = re.compile(r"^(?:[0-9A-F]{16}|[0-9A-F]{40}|[0-9A-F]{64})$")
# Anak <configuration> yang dikenal; di luar ini = pelemahan baru
# yang belum ditinjau manusia (issue #2491).
KONFIG_DIKENAL = {"verify-metadata", "verify-signatures",
                  "keyring-format", "ignored-keys", "trusted-keys"}
# Elemen yang membuat artefak dipercaya tanpa verifikasi atau
# mengalihkan sumber kunci — dilarang di mana pun (issue #2491).
ELEMEN_TERLARANG = {"trusted-artifacts", "trust",
                    "key-servers", "key-server"}
NS = {"v": "https://schema.gradle.org/dependency-verification"}
# Atribut scope yang dikenal pada trusted-key/trusting (issue #2524).
ATRIBUT_SCOPE = ("group", "name", "version", "regex")
# Pola group regex yang menaungi segalanya = kepercayaan global.
GROUP_UNIVERSAL = {".*", ".+", "^.*$", "^.+$", "^.*", ".*$", "*",
                   "^.+$", "[\\s\\S]*", "[\\s\\S]+"}
# Sampel realistis per atribut untuk uji semantik pola universal
# (issue #2608, diperluas #2656): tujuh sampel lama bisa dihindari
# pola nyaris-global ([a-z]+(\.[a-z]+)* gagal hanya pada sampel
# berhuruf besar/tanda hubung), lookahead yang mengecualikan persis
# sampelnya, dan pola version ([0-9].*) yang gagal pada sampel
# berbentuk nama grup. Kini tiap atribut dinilai atas kolam sampel
# realistisnya sendiri dan pola yang cocok dengan mayoritas kolam
# dinilai nyaris-global — peringatan kepercayaan global wajib
# berbunyi walau polanya tak harfiah menaungi segalanya.
SAMPEL_UNIVERSAL = {
    "group": ("org.contoh", "com.evil", "io.x-y_z1", "net.a.b.c",
              "androidx.core", "com.google", "org.apache.commons",
              "jakarta.activation", "org.jetbrains.kotlin",
              "com.squareup", "io.netty", "dev.example.app"),
    "name": ("contoh", "evil-lib", "core_1", "a", "x-y",
             "annotations", "kotlin-stdlib", "b_c", "javapoet",
             "checker-qual", "tink", "oss-parent"),
    "version": ("1.0", "2.3.4", "1.2-SNAPSHOT", "2026.12", "0.9",
                "23.0.0", "1.0-alpha01", "4", "1.5.1", "2.0",
                "3.1.0-rc1", "0.18.3"),
}


def _ekor_luas(teks: str, grup: bool = True) -> bool:
    """True bila teks memuat atom luas berkapasitas total >= 6:
    wildcard, kelas, atau escape kelas, berkuantifier maupun
    repetisi manual tanpa kuantifier (issue #3021:
    org\\.......... dan org\\.[a-z][a-z][a-z][a-z][a-z][a-z]
    kapasitasnya sama dengan {10}/{6} tetapi dulu tak dijumlah
    karena hanya atom berkuantifier yang dihitung). Kuantifier
    +/* dan kurung kurawal tak terbatas langsung luas; {2,3}
    sempit tetap sempit. Grup kurung ikut luas bila [grup] —
    alternasi TLD menilai ekornya tanpa itu agar
    (org|com)\\.(?:abc) yang sempit tak tertolak. Titik ter-escape
    dan kelas satu literal ([.]) bukan atom luas. Murni."""
    # Escape kelas huruf besar (\S/\W/\D) sama luasnya dengan
    # huruf kecilnya, dan kuantifier berbatas yang BERULANG
    # menjumlah kapasitasnya (issue #2945): .{0,9}.{0,9} dan
    # [a-z]{9}[a-z]{9} menaungi 18 karakter sama seperti .{0,18}.
    total = 0
    i, n = 0, len(teks)
    while i < n:
        c = teks[i]
        luas = False
        if c == "\\" and i + 1 < n and teks[i + 1] in "wdsWDS":
            luas = True
            i += 2
        elif c == ".":
            luas = True
            i += 1
        elif c == "[":
            j = i + 1
            if j < n and teks[j] == "^":
                j += 1
            if j < n and teks[j] == "]":
                j += 1
            while j < n and teks[j] != "]":
                if teks[j] == "\\":
                    j += 1
                j += 1
            isi = teks[i + 1:j].lstrip("^")
            # Kelas satu literal ([.], [-]) bukan atom luas.
            luas = len(isi) > 1
            i = min(j + 1, n)
        elif c == "(" and grup:
            return True
        elif c == "\\":
            i += 2
            continue
        else:
            i += 1
            continue
        if not luas:
            continue
        # Kuantifier atom ini menentukan kapasitasnya.
        if i < n and teks[i] in "*+":
            return True
        cocok = re.match(r"\{(\d*)(?:,(\d*))?\}", teks[i:])
        if cocok:
            if cocok.group(2) is not None and cocok.group(2) == "":
                return True
            # Kuantifier berdigit raksasa (issue #3074): int()
            # atas >4300 digit meledak ValueError, bukan vonis.
            # Kapasitas di atas enam digit pasti luas; nol depan
            # dibuang dulu agar {0,000...005} tetap sempit.
            digit = (cocok.group(2) or cocok.group(1)
                     or "0").lstrip("0") or "0"
            if len(digit) > 6:
                return True
            total += int(digit)
            i += cocok.end()
        elif i < n and teks[i] == "?":
            total += 1
            i += 1
        else:
            total += 1
        if total >= 6:
            return True
    return False


def _pola_universal(pola: str, kunci: str = "group") -> bool | None:
    """True bila regex cocok penuh dengan mayoritas sampel
    realistis atribut [kunci] (kepercayaan nyaris-global), False
    bila hanya minoritas, None bila pola tak terurai Python
    (sintaks khusus Java) — pemanggil gagal-tertutup. Murni."""
    try:
        terkompilasi = re.compile(pola.replace(r"\z", r"\Z"))
    except ValueError:
        # Kuantifier berdigit >4300 meledakkan int() di dalam
        # re.compile sendiri (issue #3074): kapasitasnya pasti
        # luas, vonisnya universal, bukan traceback.
        return True
    except re.error:
        return None
    sampel = SAMPEL_UNIVERSAL.get(kunci, SAMPEL_UNIVERSAL["group"])
    cocok = sum(1 for s in sampel if terkompilasi.fullmatch(s))
    if cocok * 2 > len(sampel):
        return True
    # Lapis struktural (issue #2717): kolam sampel finite selalu
    # bisa dihindari pola yang memang luas — (org|com)\..* tepat
    # separuh kolam, [^ocijnad].* menghindari semua inisial sampel,
    # name=[a-z]+ dan version=[5-9].* minoritas sampel tetapi
    # menaungi separuh/sebagian besar ruang atribut. Pola regex
    # scope sah di repo ini selalu berjangkar literal spesifik
    # (mis. ^com[.]google($|([.].*))); pola tanpa jangkar literal
    # semacam itu dinilai nyaris-global walau sampelnya minoritas.
    inti = pola
    inti = re.sub(r"^\(\?[A-Za-z-]+\)", "", inti)
    inti = inti[1:] if inti.startswith("^") else inti
    inti = inti[2:] if inti.startswith(r"\A") else inti
    # Kelas negasi bisa mengecualikan persis sampel/daftar mana pun
    # sambil menerima sisanya; scope sah tak pernah membutuhkannya.
    if "[^" in inti:
        return True
    # Awal kelas/wildcard = tak ada jangkar literal sama sekali
    # ([a-z]+, [5-9].*, \w+, .{0,} dan tetangganya).
    if re.match(r"(?:\[[^\]]+\]|\\[wdsWDS]|\.)[+*{]", inti):
        return True
    # Awal alternasi: sah hanya bila tiap alternatif literal
    # spesifik berpenyebut titik (com\.google|com\.android);
    # alternasi TLD polos (org|com) ber-ekor wildcard menaungi
    # seluruh TLD itu.
    if inti.startswith("("):
        dalam = re.match(r"\((?:\?:)?([^)]*)\)(.*)$", inti, re.S)
        if dalam:
            alternatif = dalam.group(1).split("|")
            ekor = dalam.group(2)
            spesifik = all(
                re.fullmatch(r"[A-Za-z0-9_-]+(?:(?:\\\.|\[\.\])"
                             r"[A-Za-z0-9_-]+)+", a)
                for a in alternatif)
            if not spesifik and _ekor_luas(ekor, grup=False):
                return True
            if any("[" in a or "\\" in a.replace(r"\.", "")
                   for a in alternatif):
                return True
    # Satu segmen saja sebelum ekor luas (issue #2789, dibalik
    # bebannya #2850): org\..* / com\.(.*) / org\.[a-z.]+
    # menaungi SELURUH grup di bawah segmen itu. Daftar TLD manual
    # tak pernah lengkap (museum/software/business lolos) dan
    # pemisah titik bentuk lain sama luasnya (org.* titik polos,
    # org\x2e.* / org\u002e.* escape hex), jadi bentuknya yang
    # dinilai: satu segmen literal + pemisah titik bentuk apa pun
    # + ekor luas = nyaris-global, kecuali segmennya masuk daftar
    # izin eksplisit segmen spesifik yang sudah ditinjau manusia
    # (androidx). com[a-z]*\..* dan org?.* sama luasnya (segmen
    # pertamanya sendiri tak literal persis). Scope grup sah
    # berjangkar dua segmen (com[.]google, org\.apache\..*).
    if kunci == "group":
        segmen_diizinkan = {"androidx"}
        pemisah = re.compile(
            r"(?:\\\.|\[\.\]|\\x2[eE]|\\u002[eE]|\.(?![+*?{]))")
        segmen = []
        posisi = 0
        ada_pemisah_ekor = False
        while True:
            cocok_segmen = re.match(r"[A-Za-z0-9_-]+", inti[posisi:])
            if not cocok_segmen:
                break
            segmen.append(cocok_segmen.group(0))
            posisi += cocok_segmen.end()
            cocok_pemisah = pemisah.match(inti, posisi)
            if not cocok_pemisah:
                break
            posisi = cocok_pemisah.end()
            ada_pemisah_ekor = True
            if not re.match(r"[A-Za-z0-9_-]", inti[posisi:]):
                # Pemisah beruntun bentuk ter-escape (org\.\..*)
                # tetap pemisah ekor; titik polos sesudah pemisah
                # adalah wildcard ekor, bukan pemisah (issue
                # #3021: org\.......... ekornya sembilan wildcard).
                while True:
                    cocok_lagi = pemisah.match(inti, posisi)
                    if not cocok_lagi or cocok_lagi.group(0) == ".":
                        break
                    posisi = cocok_lagi.end()
                break
            ada_pemisah_ekor = False
        sisa_awal = inti[posisi:]
        ekor_luas = _ekor_luas(sisa_awal)
        if segmen and len(segmen) == 1 \
                and segmen[0].lower() not in segmen_diizinkan \
                and ekor_luas and (
                    ada_pemisah_ekor
                    or sisa_awal[:1] in "?+*[{("
                    or re.match(r"\.[+*{]", sisa_awal)):
            return True
    # Jangkar literal terlalu pendek sebelum wildcard/kelas:
    # a.* / ab.* menaungi semua nama berawalan itu. Versi cukup
    # satu digit + titik (1\..* dibatasi group+name scope-nya).
    jangkar = re.match(
        r"(?:[A-Za-z0-9_-]|\\\.|\[\.\])+", inti)
    panjang = len(jangkar.group(0).replace(r"\.", ".")
                  .replace("[.]", ".")) if jangkar else 0
    sisa = inti[jangkar.end():] if jangkar else inti
    minimum = 2 if kunci == "version" else 3
    if panjang < minimum and _ekor_luas(sisa):
        return True
    return False


def _kanonik_scope(sidik: str, atribut: dict) -> str:
    bagian = [sidik]
    for kunci in ATRIBUT_SCOPE:
        if kunci in atribut:
            bagian.append(f"{kunci}={atribut[kunci]}")
    return " ".join(bagian)


def baca_daftar_scope(path: Path) -> tuple[list[str], list[str]]:
    """Baris scope dikenal `FP group=.. [name=..] [version=..]
    [regex=true]` + masalah formatnya (komentar '#' dilewati)."""
    dikenal: list[str] = []
    masalah: list[str] = []
    try:
        baris = path.read_text(encoding="utf-8").splitlines()
    except (OSError, UnicodeDecodeError) as exc:
        return [], [f"{path.name} tak terbaca: {exc}"]
    for nomor, mentah in enumerate(baris, start=1):
        isi = mentah.strip()
        if not isi or isi.startswith("#"):
            continue
        potong = isi.split()
        atribut = {}
        sah = bool(potong) and bool(SIDIK.match(potong[0]))
        for token in potong[1:]:
            kunci, sep, nilai = token.partition("=")
            if not sep or kunci not in ATRIBUT_SCOPE or not nilai \
                    or kunci in atribut:
                sah = False
                break
            atribut[kunci] = nilai
        if not sah or "group" not in atribut \
                or _kanonik_scope(potong[0], atribut) != isi:
            masalah.append(
                f"{path.name}:{nomor}: bukan scope kanonik "
                f"`FP group=.. [name=..] [version=..] [regex=true]`: "
                f"{isi!r}")
        elif isi in dikenal:
            masalah.append(f"{path.name}:{nomor}: duplikat: {isi}")
        else:
            dikenal.append(isi)
    if dikenal != sorted(dikenal):
        masalah.append(f"{path.name}: daftar tidak terurut menaik")
    return dikenal, masalah


def baca_daftar_dikenal(path: Path, pola: re.Pattern = SIDIK,
                        label: str = "fingerprint 40/64") -> tuple[list[str], list[str]]:
    """Baris fingerprint dikenal + masalah formatnya (komentar '#' dilewati)."""
    dikenal: list[str] = []
    masalah: list[str] = []
    try:
        baris = path.read_text(encoding="utf-8").splitlines()
    except (OSError, UnicodeDecodeError) as exc:
        return [], [f"{path.name} tak terbaca: {exc}"]
    for nomor, mentah in enumerate(baris, start=1):
        isi = mentah.strip()
        if not isi or isi.startswith("#"):
            continue
        if not pola.match(isi):
            masalah.append(
                f"{path.name}:{nomor}: bukan {label} heksadesimal "
                f"huruf besar: {isi!r}"
            )
        elif isi in dikenal:
            masalah.append(f"{path.name}:{nomor}: duplikat: {isi}")
        else:
            dikenal.append(isi)
    if dikenal != sorted(dikenal):
        masalah.append(f"{path.name}: daftar tidak terurut menaik")
    return dikenal, masalah


def baca_kunci_metadata(path: Path) -> tuple[list[str], list[str], list[str], list[str]]:
    """Fingerprint trusted-key + id ignored-key + scope kepercayaan
    di metadata + masalahnya (issue #2524)."""
    try:
        akar = ET.parse(path).getroot()
    except (OSError, ET.ParseError) as exc:
        return [], [], [], [f"{path.name} tak ter-parse: {exc}"]
    kunci: list[str] = []
    abai: list[str] = []
    scope: list[str] = []
    masalah: list[str] = []
    # Pelemahan tetangga (issue #2491): trusted-artifacts membuat
    # artefak cocok dipercaya tanpa checksum/tanda tangan sama
    # sekali dan key-servers mengalihkan sumber kunci — keduanya
    # tak pernah sah di repo ini, di namespace mana pun.
    for elemen in akar.iter():
        nama_elemen = elemen.tag.rsplit("}", 1)[-1].lower()
        if nama_elemen in ELEMEN_TERLARANG:
            masalah.append(
                f"{path.name}: elemen <{nama_elemen}> terlarang — "
                "artefak bisa dipercaya tanpa verifikasi / sumber "
                "kunci dialihkan (issue #2491)")
        if nama_elemen == "configuration":
            for anak in elemen:
                nama_anak = anak.tag.rsplit("}", 1)[-1].lower()
                if nama_anak not in KONFIG_DIKENAL:
                    masalah.append(
                        f"{path.name}: anak <configuration> tak dikenal "
                        f"<{nama_anak}> — tinjau manual sebelum diterima "
                        "(issue #2491)")
    # Konfigurasi verifikasi wajib menyala (issue #2327): metadata
    # tanpa verify-signatures/checksum tak memverifikasi apa pun
    # walau daftar kuncinya konsisten.
    def _teks_semua(nama):
        # SEMUA elemen bernama itu dinilai (issue #2524): duplikat
        # kedua bernilai false tak boleh lolos karena yang pertama
        # true — nilai mana yang menang di Gradle tak perlu ditebak.
        return [(elemen.text or "").strip().lower()
                for elemen in akar.iter()
                if elemen.tag.rsplit("}", 1)[-1] == nama]

    for nama_config, wajib in (("verify-signatures", "true"),
                               ("verify-metadata", "true"),
                               ("keyring-format", "armored")):
        nilai_config = _teks_semua(nama_config)
        if not nilai_config or any(v != wajib for v in nilai_config):
            masalah.append(
                f"{path.name}: {nama_config} bukan {wajib} di semua "
                f"elemennya ({nilai_config or 'hilang'}) — verifikasi "
                "artefak tak terbukti menyala (issue #2524)")
    # trusted-key di namespace mana pun / tanpa namespace tetap
    # dinilai (issue #2327): dulu yang tanpa namespace tak
    # terlihat dan metadata berisi kunci asing lolos "0 kunci".
    for elemen in akar.iter():
        nama_elemen = elemen.tag.rsplit("}", 1)[-1].lower()
        if nama_elemen == "ignored-key":
            sidik_abai = (elemen.get("id") or "").strip().upper()
            if not SIDIK_ABAI.match(sidik_abai):
                masalah.append(
                    f"{path.name}: ignored-key ber-id bukan id kunci: "
                    f"{elemen.get('id')!r}")
            elif sidik_abai not in abai:
                abai.append(sidik_abai)
            continue
        if nama_elemen != "trusted-key":
            continue
        sidik = (elemen.get("id") or "").strip().upper()
        if not SIDIK.match(sidik):
            masalah.append(
                f"{path.name}: trusted-key ber-id bukan fingerprint: "
                f"{elemen.get('id')!r}"
            )
            continue
        if sidik not in kunci:
            kunci.append(sidik)
        # Scope dinilai untuk SETIAP elemen trusted-key, termasuk
        # duplikat ber-id sama (issue #2524): elemen kedua tanpa
        # scope adalah kepercayaan global walau id-nya dikenal.
        scope_elemen = []
        atribut_sendiri = {k: v for k, v in elemen.attrib.items()
                           if k != "id"}
        if atribut_sendiri:
            scope_elemen.append(atribut_sendiri)
        for anak in elemen:
            nama_anak = anak.tag.rsplit("}", 1)[-1].lower()
            if nama_anak != "trusting":
                masalah.append(
                    f"{path.name}: anak trusted-key tak dikenal "
                    f"<{nama_anak}> — tinjau manual (issue #2524)")
                continue
            scope_elemen.append(dict(anak.attrib))
        if not scope_elemen:
            masalah.append(
                f"{path.name}: trusted-key {sidik} tanpa scope — "
                "kepercayaan global untuk grup apa pun (issue #2524)")
        for atribut in scope_elemen:
            asing = sorted(set(atribut) - set(ATRIBUT_SCOPE))
            if asing:
                masalah.append(
                    f"{path.name}: scope {sidik} ber-atribut tak "
                    f"dikenal {asing} — tinjau manual (issue #2524)")
                continue
            if "group" not in atribut:
                masalah.append(
                    f"{path.name}: scope {sidik} tanpa group — "
                    "kepercayaan lebih luas dari satu grup "
                    "(issue #2524)")
                continue
            if atribut.get("regex", "false").lower() not in (
                    "true", "false"):
                masalah.append(
                    f"{path.name}: scope {sidik} regex bukan "
                    "true/false (issue #2524)")
                continue
            if atribut["group"].strip() in GROUP_UNIVERSAL:
                masalah.append(
                    f"{path.name}: scope {sidik} group universal "
                    f"{atribut['group']!r} — kepercayaan global "
                    "(issue #2524)")
                continue
            if atribut.get("regex", "false").lower() == "true":
                # Uji semantik (issue #2608): varian universal di
                # luar daftar harfiah tetap kepercayaan global,
                # untuk group maupun name/version.
                universal = [
                    kunci for kunci in ATRIBUT_SCOPE[:3]
                    if kunci in atribut
                    and _pola_universal(atribut[kunci].strip(), kunci)]
                tak_terurai = [
                    kunci for kunci in ATRIBUT_SCOPE[:3]
                    if kunci in atribut
                    and _pola_universal(atribut[kunci].strip(), kunci) is None]
                if universal:
                    masalah.append(
                        f"{path.name}: scope {sidik} {universal} "
                        "berpola regex universal — kepercayaan "
                        "global (issue #2608)")
                    continue
                if tak_terurai:
                    masalah.append(
                        f"{path.name}: scope {sidik} {tak_terurai} "
                        "berpola regex tak terurai gerbang — "
                        "tinjau manual (issue #2608)")
                    continue
            scope.append(_kanonik_scope(sidik, atribut))
    return kunci, abai, scope, masalah


def _self_test() -> int:
    """Matriks gerbang scope/config atas metadata sintetik (issue
    #2524): sah lolos, perluasan scope dan duplikat config gagal."""
    import io
    import tempfile
    from contextlib import redirect_stderr, redirect_stdout

    fp = "A" * 40
    kepala = ('<verification-metadata><configuration>'
              "<verify-metadata>true</verify-metadata>"
              "<verify-signatures>true</verify-signatures>"
              "<keyring-format>armored</keyring-format>"
              "<trusted-keys>")
    ekor = "</trusted-keys></configuration></verification-metadata>"
    kasus = [
        ("sah", f'<trusted-key id="{fp}" group="org.contoh"/>', 0),
        ("trusting sah",
         f'<trusted-key id="{fp}"><trusting group="org.contoh"/>'
         "</trusted-key>", 0),
        ("scope grup lain",
         f'<trusted-key id="{fp}" group="org.lain"/>', 1),
        ("trusting universal",
         f'<trusted-key id="{fp}">'
         '<trusting group=".*" regex="true"/></trusted-key>', 1),
        ("tanpa scope", f'<trusted-key id="{fp}"/>', 1),
        ("duplikat id tanpa scope",
         f'<trusted-key id="{fp}" group="org.contoh"/>'
         f'<trusted-key id="{fp}"/>', 1),
        ("atribut asing",
         f'<trusted-key id="{fp}" group="org.contoh" bebas="1"/>', 1),
        ("anak asing",
         f'<trusted-key id="{fp}"><bebas group="org.contoh"/>'
         "</trusted-key>", 1),
        ("scope tanpa group",
         f'<trusted-key id="{fp}" name="contoh"/>', 1),
        # Varian universal di luar daftar harfiah (issue #2608):
        # scope-nya sengaja tercantum di daftar dikenal uji di
        # bawah, jadi yang menggagalkan adalah lapis penolakan
        # eksplisitnya, bukan scope tak dikenal.
        ("universal (.+)",
         f'<trusted-key id="{fp}" group="(.+)" regex="true"/>', 1),
        ("universal digit/nondigit",
         f'<trusted-key id="{fp}" group="[\\d\\D]*" regex="true"/>', 1),
        ("universal alternasi newline",
         f'<trusted-key id="{fp}" group="(.|\\n)*" regex="true"/>', 1),
        ("universal .{0,}",
         f'<trusted-key id="{fp}" group=".{{0,}}" regex="true"/>', 1),
        ("universal (?s).*",
         f'<trusted-key id="{fp}" group="(?s).*" regex="true"/>', 1),
        ("universal name",
         f'<trusted-key id="{fp}" group="org.contoh" name="(.+)" '
         'regex="true"/>', 1),
        ("regex sempit sah",
         f'<trusted-key id="{fp}" group="org\\.apache\\.[a-z.]+" '
         'regex="true"/>', 0),
        # Satu TLD saja sebelum ekor luas (issue #2789): scope
        # tercantum di daftar dikenal uji, jadi penolakan
        # eksplisit inilah yang menggagalkan.
        ("nyaris-global satu TLD org",
         f'<trusted-key id="{fp}" group="org\\..*" regex="true"/>', 1),
        ("nyaris-global satu TLD com",
         f'<trusted-key id="{fp}" group="com\\..*" regex="true"/>', 1),
        ("nyaris-global satu TLD grup",
         f'<trusted-key id="{fp}" group="org\\.(.*)" regex="true"/>', 1),
        ("nyaris-global TLD kelas",
         f'<trusted-key id="{fp}" group="com[a-z]*\\..*" '
         'regex="true"/>', 1),
        ("nyaris-global TLD opsional",
         f'<trusted-key id="{fp}" group="org?.*" regex="true"/>', 1),
        ("nyaris-global TLD kelas segmen",
         f'<trusted-key id="{fp}" group="org\\.[a-z.]+" '
         'regex="true"/>', 1),
        ("nyaris-global satu TLD io",
         f'<trusted-key id="{fp}" group="io\\..*" regex="true"/>', 1),
        ("regex satu segmen spesifik sah",
         f'<trusted-key id="{fp}" group="androidx\\..*" '
         'regex="true"/>', 0),
        # Bentuk tetangga satu segmen (issue #2850): titik polos,
        # escape hex titik, dan TLD panjang di luar daftar lama
        # sama luasnya; kontrol androidx titik polos tetap sah.
        ("nyaris-global titik polos",
         f'<trusted-key id="{fp}" group="org.*" regex="true"/>', 1),
        ("nyaris-global titik polos ganda",
         f'<trusted-key id="{fp}" group="org..*" regex="true"/>', 1),
        ("nyaris-global escape hex titik",
         f'<trusted-key id="{fp}" group="org\\x2e.*" '
         'regex="true"/>', 1),
        ("nyaris-global escape unicode titik",
         f'<trusted-key id="{fp}" group="org\\u002e.*" '
         'regex="true"/>', 1),
        ("nyaris-global TLD panjang museum",
         f'<trusted-key id="{fp}" group="museum\\..*" '
         'regex="true"/>', 1),
        ("nyaris-global TLD panjang software",
         f'<trusted-key id="{fp}" group="software\\..*" '
         'regex="true"/>', 1),
        # Kuantifier kurung kurawal sama luasnya dengan +/*
        # (issue #2922); kontrol sempit/dua segmen tetap sah.
        ("nyaris-global kuantifier kurawal",
         f'<trusted-key id="{fp}" group="org\\..{{1,}}" '
         'regex="true"/>', 1),
        ("nyaris-global kuantifier kurawal berbatas besar",
         f'<trusted-key id="{fp}" group="org\\..{{2,100}}" '
         'regex="true"/>', 1),
        ("nyaris-global kelas kuantifier kurawal",
         f'<trusted-key id="{fp}" group="org\\.[a-z]{{1,}}" '
         'regex="true"/>', 1),
        ("nyaris-global kelas kata kuantifier kurawal",
         f'<trusted-key id="{fp}" group="museum\\.[\\w.]{{0,}}" '
         'regex="true"/>', 1),
        ("nyaris-global alternasi kuantifier kurawal",
         f'<trusted-key id="{fp}" group="(org|com)\\..{{1,}}" '
         'regex="true"/>', 1),
        ("nyaris-global name kuantifier kurawal",
         f'<trusted-key id="{fp}" group="org.contoh" '
         'name="ab.{{1,}}" regex="true"/>', 1),
        ("regex androidx kuantifier kurawal sah",
         f'<trusted-key id="{fp}" group="androidx\\..{{1,}}" '
         'regex="true"/>', 0),
        ("regex dua segmen kuantifier kurawal sah",
         f'<trusted-key id="{fp}" group="org\\.apache\\..{{1,}}" '
         'regex="true"/>', 0),
        ("regex kuantifier kurawal sempit sah",
         f'<trusted-key id="{fp}" group="org\\.[a-z]{{2,3}}" '
         'regex="true"/>', 0),
        ("regex androidx titik polos sah",
         f'<trusted-key id="{fp}" group="androidx.*" '
         'regex="true"/>', 0),
        ("regex dua segmen titik polos sah",
         f'<trusted-key id="{fp}" group="org.apache.*" '
         'regex="true"/>', 0),
        ("regex dua segmen wildcard sah",
         f'<trusted-key id="{fp}" group="com\\.google\\..*" '
         'regex="true"/>', 0),
        # Nyaris-global penghindar sampel (issue #2656).
        ("nyaris-global group",
         f'<trusted-key id="{fp}" group="[a-z]+([.][a-z]+)*" '
         'regex="true"/>', 1),
        ("nyaris-global version",
         f'<trusted-key id="{fp}" group="org.contoh" '
         'version="[0-9].*" regex="true"/>', 1),
        # Tetangga struktural penghindar sampel (issue #2717):
        # scope tercantum di daftar dikenal uji, jadi penolakan
        # eksplisit inilah yang menggagalkan.
        ("nyaris-global alternasi TLD",
         f'<trusted-key id="{fp}" group="(org|com)\\..*" '
         'regex="true"/>', 1),
        ("nyaris-global negasi inisial",
         f'<trusted-key id="{fp}" group="[^ocijnad].*" '
         'regex="true"/>', 1),
        ("nyaris-global name kelas",
         f'<trusted-key id="{fp}" group="org.contoh" '
         'name="[a-z]+" regex="true"/>', 1),
        ("nyaris-global name negasi",
         f'<trusted-key id="{fp}" group="org.contoh" '
         'name="[^ceaxkbjto].*" regex="true"/>', 1),
        ("nyaris-global version rentang",
         f'<trusted-key id="{fp}" group="org.contoh" '
         'version="[5-9].*" regex="true"/>', 1),
        # Kuantifier berulang berbatas 9 + escape huruf besar
        # (issue #2945); kontrol sempit di atas tetap sah.
        ("nyaris-global kuantifier berulang 9",
         f'<trusted-key id="{fp}" group="org\\..{{0,9}}.{{0,9}}" '
         'regex="true"/>', 1),
        ("nyaris-global escape S besar",
         f'<trusted-key id="{fp}" group="org\\.\\S+" '
         'regex="true"/>', 1),
        ("nyaris-global escape S kurawal",
         f'<trusted-key id="{fp}" group="org\\.\\S{{1,}}" '
         'regex="true"/>', 1),
        ("nyaris-global kelas persis berulang",
         f'<trusted-key id="{fp}" group="org\\.[a-z]{{9}}[a-z]{{9}}" '
         'regex="true"/>', 1),
        ("nyaris-global kuantifier berulang tiga",
         f'<trusted-key id="{fp}" '
         'group="org\\..{{2,9}}.{{2,9}}.{{2,9}}" regex="true"/>', 1),
        ("nyaris-global escape W besar",
         f'<trusted-key id="{fp}" group="museum\\.\\W+" '
         'regex="true"/>', 1),
        ("nyaris-global escape D besar",
         f'<trusted-key id="{fp}" group="org\\.\\D+" '
         'regex="true"/>', 1),
        ("nyaris-global name kuantifier berulang",
         f'<trusted-key id="{fp}" group="org.contoh" '
         'name="ab.{{0,9}}.{{0,9}}" regex="true"/>', 1),
        ("nyaris-global name escape S besar",
         f'<trusted-key id="{fp}" group="org.contoh" '
         'name="ab\\S+" regex="true"/>', 1),
        ("regex jangkar literal sah",
         f'<trusted-key id="{fp}" '
         'group="^com[.]google($|([.].*))" regex="true"/>', 0),
        # Repetisi manual atom tanpa kuantifier (issue #3021).
        ("nyaris-global wildcard manual",
         f'<trusted-key id="{fp}" group="org\\.........." '
         'regex="true"/>', 1),
        ("nyaris-global kelas manual",
         f'<trusted-key id="{fp}" '
         'group="org\\.[a-z][a-z][a-z][a-z][a-z][a-z]" '
         'regex="true"/>', 1),
        ("nyaris-global escape manual",
         f'<trusted-key id="{fp}" '
         'group="org\\.\\w\\w\\w\\w\\w\\w" regex="true"/>', 1),
        ("regex kelas manual sempit sah",
         f'<trusted-key id="{fp}" group="org\\.[a-z][a-z]" '
         'regex="true"/>', 0),
    ]
    gagal = 0
    with tempfile.TemporaryDirectory() as tmp:
        akar_tmp = Path(tmp)
        (akar_tmp / "known.txt").write_text(fp + "\n")
        (akar_tmp / "ignored.txt").write_text("# kosong\n")
        baris_scope = [
            f"{fp} group=org.contoh",
            f"{fp} group=(.+) regex=true",
            f"{fp} group=[\\d\\D]* regex=true",
            f"{fp} group=(.|\\n)* regex=true",
            f"{fp} group=.{{0,}} regex=true",
            f"{fp} group=(?s).* regex=true",
            f"{fp} group=org.contoh name=(.+) regex=true",
            f"{fp} group=org\\.apache\\.[a-z.]+ regex=true",
            f"{fp} group=org\\..* regex=true",
            f"{fp} group=com\\..* regex=true",
            f"{fp} group=org\\.(.*) regex=true",
            f"{fp} group=com[a-z]*\\..* regex=true",
            f"{fp} group=org?.* regex=true",
            f"{fp} group=org\\.[a-z.]+ regex=true",
            f"{fp} group=io\\..* regex=true",
            f"{fp} group=androidx\\..* regex=true",
            f"{fp} group=org.* regex=true",
            f"{fp} group=org..* regex=true",
            f"{fp} group=org\\x2e.* regex=true",
            f"{fp} group=org\\u002e.* regex=true",
            f"{fp} group=museum\\..* regex=true",
            f"{fp} group=software\\..* regex=true",
            f"{fp} group=org\\..{{1,}} regex=true",
            f"{fp} group=org\\..{{2,100}} regex=true",
            f"{fp} group=org\\.[a-z]{{1,}} regex=true",
            f"{fp} group=museum\\.[\\w.]{{0,}} regex=true",
            f"{fp} group=(org|com)\\..{{1,}} regex=true",
            f"{fp} group=org.contoh name=ab.{{1,}} regex=true",
            f"{fp} group=androidx\\..{{1,}} regex=true",
            f"{fp} group=org\\.apache\\..{{1,}} regex=true",
            f"{fp} group=org\\.[a-z]{{2,3}} regex=true",
            f"{fp} group=androidx.* regex=true",
            f"{fp} group=org.apache.* regex=true",
            f"{fp} group=com\\.google\\..* regex=true",
            f"{fp} group=[a-z]+([.][a-z]+)* regex=true",
            f"{fp} group=org.contoh version=[0-9].* regex=true",
            f"{fp} group=(org|com)\\..* regex=true",
            f"{fp} group=[^ocijnad].* regex=true",
            f"{fp} group=org.contoh name=[a-z]+ regex=true",
            f"{fp} group=org.contoh name=[^ceaxkbjto].* regex=true",
            f"{fp} group=org.contoh version=[5-9].* regex=true",
            f"{fp} group=org\\..{{0,9}}.{{0,9}} regex=true",
            f"{fp} group=org\\.\\S+ regex=true",
            f"{fp} group=org\\.\\S{{1,}} regex=true",
            f"{fp} group=org\\.[a-z]{{9}}[a-z]{{9}} regex=true",
            f"{fp} group=org\\..{{2,9}}.{{2,9}}.{{2,9}} regex=true",
            f"{fp} group=museum\\.\\W+ regex=true",
            f"{fp} group=org\\.\\D+ regex=true",
            f"{fp} group=org.contoh name=ab.{{0,9}}.{{0,9}} regex=true",
            f"{fp} group=org.contoh name=ab\\S+ regex=true",
            f"{fp} group=^com[.]google($|([.].*)) regex=true",
            f"{fp} group=org\\.......... regex=true",
            f"{fp} group=org\\.[a-z][a-z][a-z][a-z][a-z][a-z] regex=true",
            f"{fp} group=org\\.\\w\\w\\w\\w\\w\\w regex=true",
            f"{fp} group=org\\.[a-z][a-z] regex=true",
        ]
        (akar_tmp / "scopes.txt").write_text(
            "\n".join(sorted(baris_scope)) + "\n")
        for nama, isi, mau in kasus:
            (akar_tmp / "meta.xml").write_text(kepala + isi + ekor)
            with redirect_stdout(io.StringIO()), \
                    redirect_stderr(io.StringIO()):
                dapat = main(
                    ["--metadata", str(akar_tmp / "meta.xml"),
                     "--known", str(akar_tmp / "known.txt"),
                     "--ignored", str(akar_tmp / "ignored.txt"),
                     "--scopes", str(akar_tmp / "scopes.txt")],
                    _uji=True)
            if dapat != mau:
                print(f"SELF TEST GAGAL: {nama} -> {dapat} (harap {mau})",
                      file=sys.stderr)
                gagal += 1
        # Kuantifier raksasa bervonis luas, bukan ValueError
        # (issue #3074); nol depan panjang tetap sempit.
        if not _pola_universal(
                "org\\..{0," + "9" * 5000 + "}", "group"):
            print("SELF TEST GAGAL: kuantifier raksasa tak luas",
                  file=sys.stderr)
            gagal += 1
        if _ekor_luas(".{0," + "0" * 5000 + "5}"):
            print("SELF TEST GAGAL: kuantifier nol depan luas",
                  file=sys.stderr)
            gagal += 1
        # Duplikat verify-signatures false sesudah yang true.
        (akar_tmp / "meta.xml").write_text(
            kepala.replace(
                "<verify-signatures>true</verify-signatures>",
                "<verify-signatures>true</verify-signatures>"
                "<verify-signatures>false</verify-signatures>")
            + f'<trusted-key id="{fp}" group="org.contoh"/>' + ekor)
        with redirect_stdout(io.StringIO()), \
                redirect_stderr(io.StringIO()):
            dapat = main(
                ["--metadata", str(akar_tmp / "meta.xml"),
                 "--known", str(akar_tmp / "known.txt"),
                 "--ignored", str(akar_tmp / "ignored.txt"),
                 "--scopes", str(akar_tmp / "scopes.txt")],
                _uji=True)
        if dapat != 1:
            print("SELF TEST GAGAL: duplikat verify-signatures false",
                  file=sys.stderr)
            gagal += 1
    if gagal:
        return 1
    print("SELF TEST LOLOS: gerbang kunci + scope PGP")
    return 0


def main(argv: list[str] | None = None, _uji: bool = False) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument(
        "--metadata",
        type=Path,
        default=ROOT / "gradle" / "verification-metadata.xml",
        help="metadata verifikasi yang diperiksa",
    )
    parser.add_argument(
        "--ignored",
        type=Path,
        default=ROOT / "gradle" / "verification-ignored-keys.txt",
        help="daftar id ignored-key yang dikenal",
    )
    parser.add_argument(
        "--scopes",
        type=Path,
        default=ROOT / "gradle" / "verification-known-scopes.txt",
        help="daftar scope kepercayaan yang dikenal",
    )
    parser.add_argument(
        "--self-test", action="store_true",
        help="jalankan matriks self-test gerbang ini lalu keluar",
    )
    parser.add_argument(
        "--known",
        type=Path,
        default=ROOT / "gradle" / "verification-known-keys.txt",
        help="daftar fingerprint kunci yang dikenal",
    )
    args = parser.parse_args(argv)
    if args.self_test:
        return _self_test()
    if not _uji:
        # Self-test matriks berjalan di setiap pemanggilan gerbang
        # (issue #2524): perilaku gerbang berubah = self-test-nya
        # ikut menilai, di CI regenerasi maupun check_repo.
        if _self_test() != 0:
            return 1

    dikenal, masalah_daftar = baca_daftar_dikenal(args.known)
    dikenal_abai, masalah_daftar_abai = baca_daftar_dikenal(
        args.ignored, SIDIK_ABAI, "id kunci 16/40/64")
    dikenal_scope, masalah_daftar_scope = baca_daftar_scope(args.scopes)
    kunci, abai, scope, masalah_metadata = baca_kunci_metadata(
        args.metadata)
    masalah = (masalah_daftar + masalah_daftar_abai
               + masalah_daftar_scope + masalah_metadata)
    # Scope tak dikenal = kepercayaan diperluas tanpa tinjauan
    # manusia (issue #2524), walau fingerprint-nya dikenal.
    for baris_scope in sorted(set(scope) - set(dikenal_scope)):
        masalah.append(
            f"scope TAK DIKENAL di metadata: {baris_scope} — periksa "
            "manual grup/artefak yang kini dipercaya kunci itu, lalu "
            f"tambahkan ke {args.scopes.name} bila sah; JANGAN commit "
            "metadata ini sebelum itu (issue #2524)")
    if not scope:
        masalah.append(
            f"{args.metadata.name}: tak ada scope trusted-key — "
            "kepercayaan tak terbukti terbatas (issue #2524)")
    # ignored-key tak dikenal = verifikasi tanda tangan dimatikan
    # untuk kunci yang belum ditinjau manusia (issue #2491).
    for sidik in sorted(set(abai) - set(dikenal_abai)):
        masalah.append(
            f"ignored-key TAK DIKENAL di metadata: {sidik} — periksa "
            "manual, lalu tambahkan ke "
            f"{args.ignored.name} bila sah; JANGAN commit metadata ini "
            "sebelum itu (issue #2491)")
    # Nol kunci tak pernah sah (issue #2327): metadata/daftar
    # kosong berarti verifikasi mati, bukan "semua dikenal".
    if not kunci:
        masalah.append(
            f"{args.metadata.name}: tak ada trusted-key — "
            "verifikasi tanda tangan kosong")
    if not dikenal:
        masalah.append(
            f"{args.known.name}: daftar kunci dikenal kosong")

    tak_dikenal = sorted(set(kunci) - set(dikenal))
    for sidik in tak_dikenal:
        masalah.append(
            f"kunci TAK DIKENAL di metadata: {sidik} — periksa fingerprint "
            "terhadap halaman KEYS resmi penerbit, lalu tambahkan manual ke "
            f"{args.known.name} bila sah; JANGAN commit metadata ini "
            "sebelum itu"
        )

    # Kunci dikenal yang sudah tak dipakai metadata lagi hanya peringatan:
    # dependensinya mungkin sudah pergi, daftarnya boleh dibersihkan
    # susulan — bukan alasan menggagalkan regenerasi yang sah.
    usang = sorted(set(dikenal) - set(kunci))
    usang += sorted(set(dikenal_abai) - set(abai))
    usang += sorted(set(dikenal_scope) - set(scope))
    if masalah:
        print("GAGAL: " + "; ".join(masalah), file=sys.stderr)
        return 1
    if usang:
        print(
            "PERINGATAN: kunci dikenal yang sudah tak ada di metadata "
            f"(boleh dihapus dari {args.known.name}): " + ", ".join(usang)
        )
    print(
        f"OK: {len(kunci)} kunci trusted + {len(abai)} ignored-key + "
        f"{len(set(scope))} scope di metadata semuanya dikenal "
        f"({len(dikenal)} + {len(dikenal_abai)} + "
        f"{len(dikenal_scope)} di daftar)."
    )
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
