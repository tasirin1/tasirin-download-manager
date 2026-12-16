#!/usr/bin/env python3
"""Ringkasan coverage JaCoCo ke log + job summary. Dipakai job `build`.

Membaca XML laporan (dibangkitkan jacocoTestReport); absennya laporan hanya
warning agar langkah upload-CI tak gagal keras.
"""
import glob
import os
import xml.etree.ElementTree as ET


def main():
    files = glob.glob("app/build/reports/jacoco/jacocoTestReport/jacocoTestReport.xml")
    if len(files) > 1:
        # Pola glob saat ini literal (maksimal 1 hasil), tetapi bila
        # polanya kelak memakai wildcard, sisanya tak boleh hilang
        # diam-diam (issue #1715): sebutkan yang diabaikan.
        print(f"::warning::Ditemukan {len(files)} laporan JaCoCo; hanya {files[0]} yang dibaca")
    if not files:
        print("::warning::Laporan JaCoCo tidak ditemukan")
        return 0
    # Laporan RUSAK melunak seperti laporan absen (issue #615):
    # docstring skrip ini menjanjikan langkah CI tak gagal keras,
    # tetapi ParseError/int() non-numerik dulu meledak sebagai
    # traceback dan memerahkan langkah Coverage — padahal verifikasi
    # ambang sungguhan sudah selesai di Gradle sebelumnya.
    try:
        root = ET.parse(files[0]).getroot()
    except ET.ParseError as exc:
        print(f"::warning::Laporan JaCoCo rusak (tak ter-parse): {exc}")
        return 0
    except OSError as exc:
        # Laporan lenyap/tak terbaca di antara glob dan parse (symlink
        # putus, rotasi): kelas yang sama dengan ParseError di atas
        # (issue #724, sejajar #716) — warning + exit 0, bukan traceback
        # yang memerahkan langkah Coverage.
        print(f"::warning::Laporan JaCoCo tak terbaca: {exc}")
        return 0
    summary = []
    # Counter ber-namespace tetap counter (issue #2393): cocokkan
    # nama lokal tag, bukan tag persis tanpa namespace.
    counters = [el for el in root
                if isinstance(el.tag, str)
                and el.tag.rsplit("}", 1)[-1] == "counter"]
    all_counters = len(counters)
    tracked_counters = 0
    for ctype in ("LINE", "BRANCH", "INSTRUCTION", "METHOD"):
        covered = missed = 0
        # HANYA counter anak langsung <report> (issue #378): root.iter
        # menjumlahkan juga counter package/class/sourcefile sehingga
        # angka tercetak menghitung berlapis-lapis (mis. (36/40) untuk
        # cakupan sejati (9/10)); persen kebetulan mirip, hitungannya salah.
        seen = 0
        for counter in counters:
            if counter.get("type") == ctype:
                seen += 1
                tracked_counters += 1
                # Counter duplikat sejenis tak dijumlahkan (issue
                # #2393): laporan JaCoCo sah memuat satu counter per
                # tipe di level report; duplikat = laporan rusak.
                if seen > 1:
                    print(f"::warning::Counter JaCoCo {ctype} duplikat; ringkasan dilewati")
                    return 0
                try:
                    covered = int(counter.get("covered", 0))
                    missed = int(counter.get("missed", 0))
                except (TypeError, ValueError):
                    print(f"::warning::Counter JaCoCo {ctype} tak numerik; ringkasan dilewati")
                    return 0
                # Counter negatif mustahil (issue #2393): dulu
                # mencetak persen >100% sebagai fakta.
                if covered < 0 or missed < 0:
                    print(f"::warning::Counter JaCoCo {ctype} negatif; ringkasan dilewati")
                    return 0
        if covered + missed:
            line = f"- {ctype}: {covered / (covered + missed):.1%} ({covered}/{covered + missed})"
            summary.append(line)
            print(f"JaCoCo {ctype}: {covered / (covered + missed):.1%} ({covered}/{covered + missed})")
    step_summary = os.environ.get("GITHUB_STEP_SUMMARY")
    if not summary:
        # Laporan KOSONG (issue #1715): XML sah tetapi tak satu pun
        # counter terukur — dulu diam-diam exit 0 tanpa angka, sehingga
        # pembaca job summary tak tahu cakupannya 0% atau tak terukur.
        # Tetap exit 0 (verifikasi ambang sungguhan ada di Gradle —
        # langkah ini pelapor, bukan gerbang, #615), tetapi kekosongan
        # wajib terlihat: ::warning:: di log + catatan di job summary.
        if tracked_counters:
            reason = "semua counter 0/0 (tidak ada kode terukur)"
        elif all_counters:
            reason = "hanya counter di luar LINE/BRANCH/INSTRUCTION/METHOD"
        else:
            reason = "tidak ada elemen <counter> di <report>"
        print(f"::warning::Laporan JaCoCo kosong ({reason}); cakupan tidak terukur, bukan 0%")
        if step_summary:
            try:
                with open(step_summary, "a", encoding="utf-8") as fh:
                    fh.write("### JaCoCo coverage (unit test)\n\nLaporan kosong "
                             f"({reason}); cakupan tidak terukur, bukan 0%.\n")
            except OSError as exc:
                print(f"PERINGATAN: gagal menulis GITHUB_STEP_SUMMARY: {exc}")
        return 0
    if step_summary:
        # Penulisan ringkasan dijaga (issue #688): skrip pelaporan murni
        # tak boleh memerahkan langkah Coverage — OSError di berkas
        # GITHUB_STEP_SUMMARY (hilang/rotasi/tak bisa ditulis) cukup
        # peringatan, vonis tetap 0 sesuai janji docstring "tak gagal
        # keras" (kelas yang sama dengan laporan rusak pada #615).
        try:
            with open(step_summary, "a", encoding="utf-8") as fh:
                fh.write("### JaCoCo coverage (unit test)\n\n" + "\n".join(summary) + "\n")
        except OSError as exc:
            print(f"PERINGATAN: gagal menulis GITHUB_STEP_SUMMARY: {exc}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
