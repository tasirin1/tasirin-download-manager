#!/usr/bin/env python3
"""Gerbang kunci PGP verification-metadata.xml (issue #1990).

Regenerasi metadata dulu bersifat TOFU: kunci baru apa pun yang dibawa
artefak langsung tercatat sebagai tepercaya bila maintainer melewatkan
pemeriksaan manual terhadap halaman KEYS resmi penerbit. Skrip ini
menutup celah itu: setiap trusted-key di
gradle/verification-metadata.xml harus tercantum di daftar kunci yang
dikenal (gradle/verification-known-keys.txt, dipelihara manual).
Kunci tak dikenal = exit 1; kunci baru hanya masuk daftar sesudah
fingerprint-nya diperiksa manusia.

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
SIDIK = re.compile(r"^[0-9A-F]{40}$")
NS = {"v": "https://schema.gradle.org/dependency-verification"}


def baca_daftar_dikenal(path: Path) -> tuple[list[str], list[str]]:
    """Baris fingerprint dikenal + masalah formatnya (komentar '#' dilewati)."""
    dikenal: list[str] = []
    masalah: list[str] = []
    try:
        baris = path.read_text(encoding="utf-8").splitlines()
    except OSError as exc:
        return [], [f"{path.name} tak terbaca: {exc}"]
    for nomor, mentah in enumerate(baris, start=1):
        isi = mentah.strip()
        if not isi or isi.startswith("#"):
            continue
        if not SIDIK.match(isi):
            masalah.append(
                f"{path.name}:{nomor}: bukan fingerprint 40 heksadesimal "
                f"huruf besar: {isi!r}"
            )
        elif isi in dikenal:
            masalah.append(f"{path.name}:{nomor}: duplikat: {isi}")
        else:
            dikenal.append(isi)
    if dikenal != sorted(dikenal):
        masalah.append(f"{path.name}: daftar tidak terurut menaik")
    return dikenal, masalah


def baca_kunci_metadata(path: Path) -> tuple[list[str], list[str]]:
    """Fingerprint trusted-key di metadata + masalahnya."""
    try:
        akar = ET.parse(path).getroot()
    except (OSError, ET.ParseError) as exc:
        return [], [f"{path.name} tak ter-parse: {exc}"]
    kunci: list[str] = []
    masalah: list[str] = []
    for elemen in akar.findall(".//v:trusted-key", NS):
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
    return kunci, masalah


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument(
        "--metadata",
        type=Path,
        default=ROOT / "gradle" / "verification-metadata.xml",
        help="metadata verifikasi yang diperiksa",
    )
    parser.add_argument(
        "--known",
        type=Path,
        default=ROOT / "gradle" / "verification-known-keys.txt",
        help="daftar fingerprint kunci yang dikenal",
    )
    args = parser.parse_args(argv)

    dikenal, masalah_daftar = baca_daftar_dikenal(args.known)
    kunci, masalah_metadata = baca_kunci_metadata(args.metadata)
    masalah = masalah_daftar + masalah_metadata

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
    if masalah:
        print("GAGAL: " + "; ".join(masalah), file=sys.stderr)
        return 1
    if usang:
        print(
            "PERINGATAN: kunci dikenal yang sudah tak ada di metadata "
            f"(boleh dihapus dari {args.known.name}): " + ", ".join(usang)
        )
    print(
        f"OK: {len(kunci)} kunci trusted di metadata semuanya dikenal "
        f"({len(dikenal)} di daftar)."
    )
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
