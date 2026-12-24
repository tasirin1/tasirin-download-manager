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


def baca_kunci_metadata(path: Path) -> tuple[list[str], list[str], list[str]]:
    """Fingerprint trusted-key + id ignored-key di metadata + masalahnya."""
    try:
        akar = ET.parse(path).getroot()
    except (OSError, ET.ParseError) as exc:
        return [], [], [f"{path.name} tak ter-parse: {exc}"]
    kunci: list[str] = []
    abai: list[str] = []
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
    def _teks_elemen(nama):
        for elemen in akar.iter():
            if elemen.tag.rsplit("}", 1)[-1] == nama:
                return (elemen.text or "").strip().lower()
        return None

    if _teks_elemen("verify-signatures") != "true":
        masalah.append(
            f"{path.name}: verify-signatures bukan true — tanda "
            "tangan artefak tak diverifikasi")
    if _teks_elemen("verify-metadata") != "true":
        masalah.append(
            f"{path.name}: verify-metadata bukan true — checksum "
            "artefak tak diverifikasi")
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
        elif sidik in kunci:
            continue  # Satu kunci boleh menaungi beberapa grup/artefak.
        else:
            kunci.append(sidik)
    return kunci, abai, masalah


def main(argv: list[str] | None = None) -> int:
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
        "--known",
        type=Path,
        default=ROOT / "gradle" / "verification-known-keys.txt",
        help="daftar fingerprint kunci yang dikenal",
    )
    args = parser.parse_args(argv)

    dikenal, masalah_daftar = baca_daftar_dikenal(args.known)
    dikenal_abai, masalah_daftar_abai = baca_daftar_dikenal(
        args.ignored, SIDIK_ABAI, "id kunci 16/40/64")
    kunci, abai, masalah_metadata = baca_kunci_metadata(args.metadata)
    masalah = masalah_daftar + masalah_daftar_abai + masalah_metadata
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
    if masalah:
        print("GAGAL: " + "; ".join(masalah), file=sys.stderr)
        return 1
    if usang:
        print(
            "PERINGATAN: kunci dikenal yang sudah tak ada di metadata "
            f"(boleh dihapus dari {args.known.name}): " + ", ".join(usang)
        )
    print(
        f"OK: {len(kunci)} kunci trusted + {len(abai)} ignored-key di "
        f"metadata semuanya dikenal ({len(dikenal)} + "
        f"{len(dikenal_abai)} di daftar)."
    )
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
