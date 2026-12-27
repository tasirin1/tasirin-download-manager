#!/usr/bin/env python3
"""Pemeriksa kesehatan repo dengan satu pintu untuk kontributor dan AI."""

from __future__ import annotations

import argparse
import os
import shutil
import subprocess
import sys
import time
from dataclasses import dataclass
from pathlib import Path


ROOT = Path(__file__).resolve().parents[1]
REQUIRED_FILES = (
    "AGENTS.md",
    "CHANGELOG.md",
    ".github/CODEOWNERS",
    "CONTRIBUTING.md",
    "LICENSE",
    "README.md",
    "README.en.md",
    "SECURITY.md",
    "tools/bekas-hapusan.txt",
)


@dataclass(frozen=True)
class Result:
    name: str
    ok: bool
    seconds: float
    output: str


def _in_ci() -> bool:
    # Env CI yang bocor ke shell lokal tak boleh menonaktifkan
    # gerbang (issue #2391): GitHub Actions menyetel CI DAN
    # GITHUB_ACTIONS, jadi tuntut keduanya.
    return (os.environ.get("CI") in ("true", "1")
            and os.environ.get("GITHUB_ACTIONS") in ("true", "1"))


def run(name: str, argv: list[str], cwd: Path = ROOT,
        timeout: float = 300) -> Result:
    started = time.monotonic()
    try:
        completed = subprocess.run(
            argv,
            cwd=cwd,
            text=True,
            stdout=subprocess.PIPE,
            stderr=subprocess.STDOUT,
            check=False,
            timeout=timeout,
        )
    except subprocess.TimeoutExpired:
        return Result(name, False, time.monotonic() - started,
                      f"{argv[0]} melewati batas {timeout:.0f} detik")
    except OSError as exc:
        return Result(name, False, time.monotonic() - started,
                      f"{argv[0]} tak bisa dijalankan: {exc}")
    return Result(
        name=name,
        ok=completed.returncode == 0,
        seconds=time.monotonic() - started,
        output=completed.stdout.strip(),
    )


def python_tool(name: str, script: str, args: list[str] | None = None) -> Result:
    return run(name, [sys.executable, str(ROOT / script), *(args or [])])


def static_checks() -> tuple[Result, ...]:
    missing = [name for name in REQUIRED_FILES if not (ROOT / name).is_file()]
    # Berkas wajib KOSONG juga gagal (issue #1084): is_file() saja
    # meloloskan LICENSE/SECURITY.md/CONTRIBUTING.md yang terkosongkan
    # (checkout rusak / suntingan gagal) — kelas fail-open yang sudah
    # ditutup untuk bekas-hapusan.txt/remote.src.html di gerbang lain.
    # "Kosong" mencakup isi whitespace saja (issue #1104): berkas yang
    # tertimpa menjadi hanya newline/spasi adalah kerusakan yang sama
    # dengan 0 byte, tetapi pemeriksaan ukuran persis dulu
    # meloloskannya. Berkas tak terbaca diperlakukan kosong juga —
    # isinya tak bisa dibuktikan ada.
    def _effectively_empty(name: str) -> bool:
        path = ROOT / name
        if not path.is_file():
            return False
        try:
            return path.read_text(encoding="utf-8", errors="ignore").strip() == ""
        except OSError:
            return True

    empty = [name for name in REQUIRED_FILES if _effectively_empty(name)]
    detail = "Semua file pengelolaan wajib ada."
    problems = []
    if missing:
        problems.append("File wajib tidak ditemukan: " + ", ".join(missing))
    if empty:
        problems.append("File wajib kosong: " + ", ".join(empty))
    if problems:
        detail = "; ".join(problems)
    return (Result("struktur repo", not problems, 0.0, detail),)


def _local_sdk_markers() -> list[str]:
    """Penanda Android SDK terpasang/terkonfigurasi lokal."""
    markers: list[str] = []
    env = {**os.environ}
    for var in ("ANDROID_HOME", "ANDROID_SDK_ROOT", "ANDROID_SDK_HOME"):
        val = env.get(var, "").strip()
        if val:
            markers.append(f"{var}={val}")
    if shutil.which("sdkmanager"):
        markers.append(f"sdkmanager={shutil.which('sdkmanager')}")
    if (ROOT / "local.properties").is_file():
        markers.append(str(ROOT / "local.properties"))
    for probe in (
        Path.home() / ".android",
        Path.home() / "Android",
        Path.home() / "Android" / "Sdk",
        Path("/opt/android-sdk"),
        Path("/usr/lib/android-sdk"),
    ):
        if not probe.exists():
            continue
        # Tata letak SDK nyata tidak pernah menaruh sdkmanager di akar
        # (ia hidup di cmdline-tools/<versi>/bin), jadi syarat lama
        # (probe / "sdkmanager") membuat lapisan ini mati (issue
        # #511). Penanda kini ciri SDK yang kuat — sdkmanager di
        # cmdline-tools/*/bin, adb di platform-tools, atau android.jar
        # di platforms/android-* — atau minimal DUA dari tiga
        # subdirektori khas hadir bersama; satu subdirektori polos
        # bernama platforms/cmdline-tools/platform-tools saja TIDAK
        # cukup (issue #517: folder proyek bernama "platforms" di
        # bawah ~/Android menggagalkan gerbang secara keliru).
        kuat = (
            (probe / "sdkmanager").exists()
            or (probe / "platform-tools" / "adb").exists()
            or any((probe / "cmdline-tools").glob("*/bin/sdkmanager"))
            or any((probe / "platforms").glob("android-*/android.jar"))
        )
        hadir = sum(
            1
            for sub in ("cmdline-tools", "platform-tools", "platforms")
            if (probe / sub).exists()
        )
        if kuat or hadir >= 2:
            markers.append(str(probe))
    return markers


def no_local_sdk() -> Result:
    """Saran larangan: SDK lokal tidak boleh diinstal (boros RAM/disk)."""
    in_ci = _in_ci()
    markers = _local_sdk_markers()
    if not in_ci and markers:
        return Result(
            name="no local SDK",
            ok=False,
            seconds=0.0,
            output=(
                "Android SDK lokal terdeteksi (larangan repo): "
                + "; ".join(markers)
                + ". Hapus SDK lokal dan gunakan CI saja untuk build/lint/test."
            ),
        )
    return Result("no local SDK", True, 0.0, "")



def agents_md_completeness() -> Result:
    """AGENTS.md wajib punya bagian 'Best practices untuk AI'."""
    agents = ROOT / "AGENTS.md"
    if not agents.is_file():
        return Result("AGENTS.md exists", False, 0.0, "AGENTS.md tidak ditemukan")
    try:
        content = agents.read_text(encoding="utf-8")
    except (OSError, UnicodeDecodeError) as exc:
        # Berkas non-UTF8 adalah problem bernama, bukan traceback yang
        # menggugurkan seluruh lari (issue #571, kelas saudara #562).
        return Result("AGENTS.md exists", False, 0.0, f"AGENTS.md tak terbaca: {exc}")
    required_sections = [
        "Pola bug yang pernah terjadi",
        "Best practices untuk AI",
        "Aturan pengembangan",
    ]
    missing = [s for s in required_sections if s not in content]
    if missing:
        return Result(
            "AGENTS.md completeness", False, 0.0,
            f"AGENTS.md kurang bagian: {', '.join(missing)}"
        )
    return Result("AGENTS.md completeness", True, 0.0, "OK")


def hook_pin_check() -> Result:
    """Pin SHA-256 hook di tools/pasang-hook.sh wajib sama dengan isi
    .githooks/ saat ini (issue #1791): pin adalah jangkar kepercayaan
    pemasang hook (#1713) — hook yang berubah tanpa pin diperbarui
    tak terdeteksi gerbang mana pun, sehingga pemasangan berikutnya
    memasang hook yang tak lagi terverifikasi pinnya. Beda = gagal,
    fail-closed termasuk pin/hook yang hilang."""
    import hashlib
    import re as _re

    problems: list[str] = []
    try:
        pasang = (ROOT / "tools/pasang-hook.sh").read_text(encoding="utf-8")
    except OSError:
        pasang = ""
    pins = dict(
        _re.findall(
            r'^(PIN_PRE_COMMIT|PIN_PRE_PUSH)="([0-9a-f]{64})"',
            pasang,
            flags=_re.M,
        )
    )
    for pin_name, hook_rel in (
        ("PIN_PRE_COMMIT", ".githooks/pre-commit"),
        ("PIN_PRE_PUSH", ".githooks/pre-push"),
    ):
        pin = pins.get(pin_name)
        if not pin:
            problems.append(f"tools/pasang-hook.sh: {pin_name} hilang")
            continue
        try:
            actual = hashlib.sha256((ROOT / hook_rel).read_bytes()).hexdigest()
        except OSError:
            problems.append(f"{hook_rel} tak terbaca")
            continue
        if actual != pin:
            problems.append(
                f"{hook_rel} sha256 {actual} != {pin_name} {pin} "
                "(hook berubah: perbarui pin di tools/pasang-hook.sh)"
            )
    return Result(
        "pin hook",
        not problems,
        0.0,
        "; ".join(problems) if problems else "Pin hook cocok.",
    )



def _yaml_workflow(rel: str) -> dict:
    """Parse workflow sebagai struktur YAML (issue #2328).

    Cek admin lama berbasis substring teks: pemicu/sidik/langkah
    yang hanya tinggal di komentar atau di `run: echo ...` tetap
    memenuhi cek walau workflow-nya tak melakukan apa pun. Nilai
    struktur hasil parse: komentar tak pernah sampai ke sini."""
    import yaml as _yaml

    data = _yaml.safe_load((ROOT / rel).read_text(encoding="utf-8"))
    if not isinstance(data, dict):
        raise ValueError(f"{rel}: YAML bukan mapping workflow")
    return data


def _langkah_workflow(data: dict) -> list:
    langkah = []
    jobs = data.get("jobs")
    if isinstance(jobs, dict):
        for job in jobs.values():
            if isinstance(job, dict) and isinstance(job.get("steps"), list):
                langkah += [s for s in job["steps"] if isinstance(s, dict)]
    return langkah


def _kondisi_mati(kondisi, data=None) -> bool:
    """True bila `if:` job/langkah tak pernah benar (issue #2492,
    diperluas #2523 dan #3035): dinilai evaluator ekspresi atas
    skenario event TRIGGER WORKFLOW ITU SENDIRI bila data workflow
    diberikan — langkah publish di workflow push/PR/dispatch
    ber-`if: github.event_name == 'schedule'` mati walau schedule
    adalah event lazim di workflow lain. Tanpa data, skenario
    generik event lazim dipakai. workflow_call mewarisi event
    pemanggilnya, jadi dinilai atas skenario generik. Kondisi
    berkonteks tak dikenal (env.*/needs.*) tetap hidup."""
    if kondisi is None:
        return False
    generik = (
        ("push", "refs/heads/main"),
        ("pull_request", "refs/pull/1/merge"),
        ("pull_request_target", "refs/heads/main"),
        ("workflow_dispatch", "refs/heads/main"),
        ("schedule", "refs/heads/main"),
        ("issues", "refs/heads/main"),
        ("workflow_run", "refs/heads/main"),
        ("release", "refs/tags/v1"),
    )
    pemicu = _pemicu_nama(data) if isinstance(data, dict) else set()
    if not pemicu or "workflow_call" in pemicu:
        pasangan = list(generik)
        if pemicu:
            pasangan += [(e, "refs/heads/main") for e in sorted(pemicu)
                         if e != "workflow_call"
                         and e not in dict(generik)]
    else:
        ref_baku = dict(generik)
        pasangan = [(e, ref_baku.get(e, "refs/heads/main"))
                    for e in sorted(pemicu)]
    diperluas = []
    for event, ref in pasangan:
        konteks = _konteks_skenario(event, ref)
        if event in ("pull_request", "pull_request_target"):
            boleh, abaikan = _filter_cabang(data, event) \
                if isinstance(data, dict) else (None, ())
            diperluas += _varian_pr(konteks, boleh, abaikan)
        elif event in ("push", "workflow_dispatch"):
            # Ref push/dispatch dipilih pengirim: kesamaan ref
            # tertentu tak terbukti mati (tag/cabang mana pun bisa
            # memicu), kecuali filter branches: literal membatasinya.
            boleh, abaikan = _filter_cabang(data, event) \
                if isinstance(data, dict) else (None, ())
            if boleh:
                konteks["github.ref"] = _NilaiBebas(
                    boleh=["refs/heads/" + x for x in boleh])
                konteks["github.ref_name"] = _NilaiBebas(boleh=boleh)
            else:
                konteks["github.ref"] = _NilaiBebas(
                    tuple("refs/heads/" + x for x in abaikan))
                konteks["github.ref_name"] = _NilaiBebas(
                    tuple(abaikan))
            konteks["github.head_ref"] = ""
            konteks["github.base_ref"] = ""
            diperluas.append(konteks)
        else:
            if event not in ("pull_request_review",
                             "pull_request_review_comment"):
                konteks["github.head_ref"] = ""
                konteks["github.base_ref"] = ""
            diperluas.append(konteks)
    return all(_nilai_kondisi(kondisi, konteks) is False
               for konteks in diperluas)


def _coe_menetralkan(nilai) -> bool:
    """continue-on-error yang menetralkan kegagalan (issue #2523):
    true/ekspresi tak terbukti salah = kegagalan langkah/job tak
    menggagalkan apa pun, jadi ia bukan bukti gerbang hidup."""
    if nilai is None or nilai is False:
        return False
    # String mentah "false"/"0" bukan boolean false di GitHub
    # (perlu fromJSON untuk itu) — ia menetralkan (issue #2651).
    if isinstance(nilai, str) and nilai.strip() == "":
        return True
    if isinstance(nilai, (int, float)) and nilai == 0:
        return False
    return True

def _langkah_hidup(data: dict) -> list:
    """Langkah yang job+langkahnya tak dimatikan `if:` (issue #2492)
    dan tak dinetralkan continue-on-error (issue #2523): langkah
    ber-continue-on-error yang merah tetap membuat job success,
    jadi ia tak membuktikan gerbang apa pun."""
    hidup = []
    jobs = data.get("jobs")
    if isinstance(jobs, dict):
        for job in jobs.values():
            if not isinstance(job, dict) or _kondisi_mati(
                    job.get("if"), data) \
                    or _coe_menetralkan(job.get("continue-on-error")):
                continue
            for langkah in job.get("steps") or []:
                if isinstance(langkah, dict) and not _kondisi_mati(
                        langkah.get("if"), data) \
                        and not _coe_menetralkan(
                        langkah.get("continue-on-error")):
                    hidup.append(langkah)
    return hidup


def _pecah_shell(s: str) -> list:
    """Pecah satu baris shell menjadi [(teks, operator_sesudah)].

    Operator yang dikenali di luar kutip: `;`, `&&`, `||`, `|`,
    `|&`, dan `&` latar (bukan bagian redirect `2>&1`/`&>`).
    `;;` (case) diperlakukan sebagai `;`. Murni, untuk _run_nyata
    dan deteksi panggilan fungsi _shell_hidup (issue #2602)."""
    hasil = []
    awal = 0
    i = 0
    kutip = None
    ansi_c = False
    dalam_substitusi = 0
    while i < len(s):
        c = s[i]
        if kutip:
            # Escape sungguhan (issue #3034): di dalam "..." dan
            # $'...' backslash meng-escape karakter berikutnya,
            # jadi "a\\" menutup kutipnya dan $'a\\'b' tidak;
            # cek karakter-sebelum lama membalik keduanya.
            if c == "\\" and (kutip == '"' or ansi_c):
                i += 2
                continue
            if c == kutip:
                kutip = None
                ansi_c = False
            i += 1
            continue
        if c == "\\":
            i += 2
            continue
        if s.startswith("$'", i):
            kutip = "'"
            ansi_c = True
            i += 2
            continue
        if c in ("'", '"'):
            kutip = c
            i += 1
            continue
        # Operator di dalam $(...) milik substitusi, bukan rantai
        # luar (issue #3034): PERLU=$(a | jq '...') satu segmen.
        if s.startswith("$(", i):
            dalam_substitusi += 1
            i += 2
            continue
        if dalam_substitusi:
            if c == "(":
                dalam_substitusi += 1
            elif c == ")":
                dalam_substitusi -= 1
            i += 1
            continue
        op = None
        lebar = 0
        if s.startswith("&&", i) or s.startswith("||", i) \
                or s.startswith("|&", i):
            op, lebar = s[i:i + 2], 2
        elif c == ";":
            op, lebar = ";", 2 if s.startswith(";;", i) else 1
        elif c == "|":
            op, lebar = "|", 1
        elif c == "&":
            sebelum = s[i - 1] if i else ""
            sesudah = s[i + 1] if i + 1 < len(s) else ""
            if sebelum not in (">", "<") and sesudah != ">":
                op, lebar = "&", 1
        if op:
            hasil.append((s[awal:i], op))
            i += lebar
            awal = i
            continue
        i += 1
    hasil.append((s[awal:], None))
    return hasil


def _pernyataan_shell(baris: list) -> list:
    """[(nomor_baris, [(segmen, operator), ...]), ...] — pernyataan
    dipisah `;` dan baris baru; operator rantai tetap di dalam."""
    pernyataan = []
    for nomor, b in enumerate(baris):
        kini = []
        for teks, op in _pecah_shell(b):
            kini.append((teks, op))
            if op == ";":
                pernyataan.append((nomor, kini))
                kini = []
        if kini:
            pernyataan.append((nomor, kini))
    return [(n, p) for n, p in pernyataan
            if any(t.strip() for t, _ in p)]


def _segmen_bersih(teks: str) -> str:
    """Segmen tanpa awalan blok/penugasan env: `{ cmd`, `(cmd`,
    `then cmd`, `X=1 cmd` -> `cmd` (untuk penilaian bukti)."""
    import re as _re_seg
    s = teks.strip()
    berubah = True
    while berubah:
        berubah = False
        for pola in (r"^(?:then|do|else)\s+", r"^[{(]\s*",
                     # Definisi fungsi sebaris `f() { local x=$(...)`
                     # (issue #3011): tanpa ini segmen berkepala `f()`
                     # dan deklarasi penelan status di dalamnya
                     # terhitung bukti.
                     r"^(?:function\s+)?[A-Za-z_]\w*\s*\(\s*\)\s*\{\s*",
                     r"^[A-Za-z_]\w*=(?:'[^']*'|\"[^\"]*\""
                     r"|[^\s'\"]*)\s+(?=\S)"):
            baru = _re_seg.sub(pola, "", s)
            if baru != s:
                s, berubah = baru, True
    return s.rstrip("})").strip() if s not in ("}", ")") else s


def _bukti_pernyataan(segmen: list, terakhir: bool,
                      pipefail_mati: bool) -> list:
    """Segmen pernyataan yang kegagalannya menggagalkan langkah
    bash `-eo pipefail` (issue #2602).

    Bukan bukti: kondisi if/elif/while/until, negasi `!`, latar
    `&` (termasuk `cmd & wait`), sisi kiri `||` yang ekornya
    menelan kegagalan, sisi non-akhir `&&` kecuali pernyataan itu
    pernyataan terakhir langkah (di sana status rantai adalah
    status langkah), dan sisi non-akhir pipa bila pipefail mati.
    `|| exit <bukan-nol>`/`|| false` mempertahankan semua sisi."""
    import re as _re_bukti
    # Latar: hanya grup sesudah `&` terakhir yang foreground.
    if any(op == "&" for _, op in segmen):
        potong = max(i for i, (_, op) in enumerate(segmen) if op == "&")
        segmen = segmen[potong + 1:]
        if not segmen:
            return []
    pertama = segmen[0][0].strip()
    if _re_bukti.match(r"(?:if|elif|while|until)\b", pertama):
        return []
    if _re_bukti.match(r"(?:fi|done|esac)\b", pertama) \
            and len(segmen) == 1:
        return []
    # Rantai ||: ekor penelan membuang semua sisi sebelumnya.
    if any(op == "||" for _, op in segmen):
        potong = max(i for i, (_, op) in enumerate(segmen)
                     if op == "||")
        ekor = _segmen_bersih(segmen[-1][0])
        if _re_bukti.match(r"(?:exit|return)\s+[1-9]\d*$", ekor) \
                or ekor == "false":
            # Semua sisi dinilai seperti rantai && pernyataan
            # terakhir: kegagalan sisi mana pun berujung ekor itu.
            return _bukti_rantai(segmen[:-1], True, pipefail_mati)
        return _bukti_pernyataan(segmen[potong + 1:], terakhir,
                                 pipefail_mati)
    return _bukti_rantai(segmen, terakhir, pipefail_mati)


def _bukti_rantai(segmen: list, terakhir: bool,
                  pipefail_mati: bool) -> list:
    """Bukti dari rantai &&/pipa tanpa ||/latar (issue #2602)."""
    import re as _re_rantai
    # Kelompok &&: tiap kelompok bisa berisi pipa.
    kelompok = [[]]
    for teks, op in segmen:
        kelompok[-1].append((teks, op))
        if op == "&&":
            kelompok.append([])
    bukti = []
    for gi, grup in enumerate(kelompok):
        grup_terakhir = gi == len(kelompok) - 1
        if not grup_terakhir and not terakhir:
            continue  # kegagalan ditelan pernyataan berikutnya
        for pi, (teks, _op) in enumerate(grup):
            if pi < len(grup) - 1 and pipefail_mati:
                continue  # hanya ekor pipa yang menentukan status
            s = _segmen_bersih(teks)
            if not s or s.startswith("! "):
                continue
            # Penugasan murni tak mengeksekusi apa pun — needle di
            # dalam string-nya bukan bukti (issue #2652). Builtin
            # deklarasi menutupi status command substitution-nya.
            if _re_rantai.fullmatch(
                    r"(?:[A-Za-z_]\w*=(?:'[^']*'|\"[^\"]*\""
                    r"|[^\s'\"]*)\s*)+", s):
                continue
            if _re_rantai.match(
                    r"(?:local|declare|typeset|export|readonly)\b", s):
                continue
            # Kepala perintah efektif sesudah awalan penelan/
            # penerus (issue #2716): command/builtin/exec/env/nice/
            # nohup/stdbuf/time dan penugasan env tak mengubah
            # perintah yang benar-benar jalan, jadi `command echo
            # <needle>`, `/bin/echo <needle>`, `true <needle>`, dan
            # `: <needle>` bukan bukti needle dieksekusi.
            token = _re_rantai.findall(
                r"'[^']*'|\"[^\"]*\"|\S+", s)
            i = 0
            while i < len(token):
                kepala = token[i].rsplit("/", 1)[-1].strip("'\"")
                if _re_rantai.match(r"[A-Za-z_]\w*=", token[i]):
                    i += 1
                elif kepala in ("command", "builtin", "exec", "nohup",
                                "time"):
                    i += 1
                    while i < len(token) and token[i].startswith("-"):
                        i += 2 if token[i] in ("-a",) else 1
                elif kepala in ("env", "nice", "stdbuf", "xargs"):
                    i += 1
                    while i < len(token) and (
                            token[i].startswith("-")
                            or _re_rantai.match(
                                r"[A-Za-z_]\w*=", token[i])):
                        # Opsi berargumen terpisah, per kepala:
                        # env -i adalah bendera, stdbuf -i berargumen.
                        berargumen = {
                            "env": ("-u", "-C", "-S"),
                            "nice": ("-n",),
                            "stdbuf": ("-o", "-e", "-i"),
                            "xargs": ("-I", "-L", "-P", "-s", "-d",
                                      "-a", "-E", "-n"),
                        }[kepala]
                        i += 2 if token[i] in berargumen else 1
                else:
                    break
            kepala = (token[i].rsplit("/", 1)[-1].strip("'\"")
                      if i < len(token) else "")
            sisa = token[i + 1:] if i < len(token) else []
            if kepala in ("echo", "printf", "true", ":", "false",
                          "test", "[", "[["):
                continue
            # Interpreter -c/-e: needle hanya teks di dalam string
            # kode (mis. print('<needle>')), tak terbukti dieksekusi
            # sebagai gerbang (issue #2716).
            if _re_rantai.fullmatch(
                    r"(?:python\d*(?:\.\d+)?|node|ruby|perl|php)",
                    kepala) and any(
                    _re_rantai.fullmatch(r"-[A-Za-z]*[ce][A-Za-z]*", t)
                    for t in sisa):
                continue
            # Badan heredoc interpreter dipertahankan sebagai kode,
            # tetapi baris yang hanya mencetak/menyimpan teks needle
            # bukan bukti needle dieksekusi (issue #3011):
            # print('...')/console.log('...')/puts dan penugasan
            # string gaya Python `x = '...'`.
            if _re_rantai.match(
                    r"(?:print|puts|console\.log)\s*\(", s) \
                    or kepala in ("print", "puts") \
                    or _re_rantai.match(
                        r"[A-Za-z_]\w*\s*=\s*(?:'|\")", s):
                continue
            # Penelan kegagalan di dalam string shell bersarang
            # (bash -c/eval) tak terlihat pemecah segmen luar.
            # Opsi gabungan/berargumen (bash -ec, bash -o pipefail
            # -c, env bash -c) adalah invokasi yang sama (issue
            # #2716) — kepala efektif di atas sudah menormalkannya.
            bersarang = kepala == "eval" or (
                kepala in ("bash", "sh", "dash", "zsh", "ash", "ksh")
                and any(_re_rantai.fullmatch(
                    r"-[A-Za-z]*c[A-Za-z]*", t) for t in sisa))
            if bersarang and (
                    _re_rantai.search(
                        r"\|\|\s*(?!(?:exit|return)\s+[1-9]\d*\b"
                        r"|false\b)", s)
                    or _re_rantai.search(
                        r";\s*(?:true|:|exit\s+0|echo|printf)\b", s)
                    or "set +e" in s):
                continue
            bukti.append(s)
    return bukti


def _shell_hidup(run: str) -> str:
    """Buang bagian run: yang tak pernah dieksekusi (issue #2492,
    diperluas #2523 dan #2602): sesudah exit/return/exec tanpa
    syarat di kolom terluar (termasuk bentuk `true && exit 0` dan
    `cmd; exit 0` sebaris), di dalam `if false`/`if ! true`/
    `while false`, badan heredoc yang hanya data (cat/tee/gh
    --body-file, delimiter boleh berstrip/titik; heredoc
    interpreter tetap kode), dan badan fungsi yang tak pernah
    DIPANGGIL di posisi bukti pada baris hidup (sebutan di
    echo/komentar, panggilan di cabang mati, sesudah exit, di
    kondisi if/while, di sisi kiri && bukan terakhir, atau di
    latar bukan panggilan yang membuktikan gerbang)."""
    import re as _re_shell
    baris = run.splitlines()
    # Heredoc: badan data bukan perintah. Interpreter (python3/bash/
    # node/...) menerima badannya sebagai kode, jadi dipertahankan.
    hasil_heredoc = []
    delim_data = None
    for b in baris:
        if delim_data is not None:
            if b.strip() == delim_data:
                delim_data = None
            continue
        hasil_heredoc.append(b)
        cocok_hd = _re_shell.search(
            r"<<-?\s*(['\"]?)([A-Za-z0-9_][A-Za-z0-9_.\-]*)\1", b)
        if cocok_hd and "<<<" not in b:
            perintah = b[:cocok_hd.start()].strip().split()
            kepala = perintah[0].rsplit("/", 1)[-1] if perintah else ""
            if kepala not in ("python", "python3", "bash", "sh",
                              "node", "ruby", "perl"):
                delim_data = cocok_hd.group(2)
    baris = hasil_heredoc
    # Badan fungsi: kumpulkan rentangnya.
    rentang_fungsi = []
    i = 0
    while i < len(baris):
        cocok = _re_shell.match(
            r"\s*(?:function\s+)?([A-Za-z_]\w*)\s*\(\s*\)\s*\{", baris[i])
        if not cocok:
            i += 1
            continue
        dalam = baris[i].count("{") - baris[i].count("}")
        j = i
        while dalam > 0 and j + 1 < len(baris):
            j += 1
            dalam += baris[j].count("{") - baris[j].count("}")
        rentang_fungsi.append((i, j, cocok.group(1)))
        i = j + 1
    di_dalam_fungsi = set()
    for awal, akhir, _nama in rentang_fungsi:
        di_dalam_fungsi.update(range(awal, akhir + 1))
    # Baris hidup: di luar cabang mati dan sebelum exit tanpa
    # syarat kolom terluar. Isi badan fungsi tak mengubah keadaan
    # (exit di dalamnya hanya berlaku saat dipanggil).
    hidup = []
    kedalaman_mati = 0
    for n, b in enumerate(baris):
        s = b.strip()
        if n in di_dalam_fungsi:
            hidup.append(n)
            continue
        if kedalaman_mati:
            if _re_shell.match(r"(?:if|while|until|for)\b", s):
                kedalaman_mati += 1
            elif s in ("fi", "done") or s.startswith(("fi;", "done;")):
                kedalaman_mati -= 1
            continue
        if _re_shell.match(
                r"(?:if|while|until)\s+(?:false|!\s*true)(?:\s|;|$)", s):
            # Bentuk sebaris `if false; then ...; fi` mati seluruhnya
            # baris itu saja; bentuk multi-baris membuka kedalaman.
            if not _re_shell.search(r"\b(?:fi|done)\s*$", s):
                kedalaman_mati = 1
            continue
        # `if true; then exit 0; fi` di kolom terluar mematikan
        # sisanya sama seperti exit polos (issue #2523).
        if b == s and _re_shell.match(
                r"if\s+(?:true|:)(?:\s*;\s*then|\s+then)?\s*$", s):
            dalam_if, ada_exit, ada_else = 1, False, False
            for berikut in baris[n + 1:]:
                sb = berikut.strip()
                if _re_shell.match(r"if\b", sb):
                    dalam_if += 1
                elif sb in ("fi",) or sb.startswith("fi;"):
                    dalam_if -= 1
                    if dalam_if == 0:
                        break
                elif dalam_if == 1 and _re_shell.match(
                        r"(?:else|elif)\b", sb):
                    ada_else = True
                elif _re_shell.match(r"(?:exit|return|exec)(?:\s|$)", sb):
                    ada_exit = True
            if ada_exit and not ada_else:
                break
        # exit/return/exec tanpa syarat di kolom terluar: segmen
        # pertama, atau sesudah segmen yang pasti sukses (true/:/echo)
        # yang dirangkai &&/; — `true && exit 0` mematikan sisanya.
        # Perintah SEBELUM exit sebaris tetap hidup (`cmd; exit 0`).
        if b == s and s:
            segmen = _re_shell.split(r"\s*(?:&&|;)\s*", s)
            mati = False
            for seg in segmen:
                seg = seg.strip()
                if _re_shell.match(
                        r"(?:exit|return|exec)(?:\s|$)", seg):
                    mati = True
                    break
                if not (seg in ("true", ":")
                        or seg.startswith(("echo ", "echo\t",
                                           "printf ", "printf\t"))):
                    break
            if mati:
                # Simpan hanya bagian sebelum exit bila ada perintah
                # nyata di depannya pada baris yang sama. Segmen
                # exec sendiri dieksekusi (issue #3075: exec bash
                # skrip publish adalah invokasi sungguhan), jadi
                # ia dipertahankan; yang mati hanya sesudahnya.
                potong = _re_shell.search(
                    r"(?:^|;|&&)\s*(exit|return|exec)(?:\s|$)", b)
                if potong and potong.group(1) == "exec":
                    hidup.append(n)
                elif potong and b[:potong.start()].strip() not in (
                        "", "true", ":"):
                    baris[n] = b[:potong.start()].rstrip(" ;&")
                    hidup.append(n)
                break
        hidup.append(n)
    # Fungsi hanya dipertahankan bila dipanggil di posisi bukti
    # pada baris hidup di luar badannya (atau badan fungsi lain
    # yang dipertahankan — titik tetap sederhana).
    pernyataan = _pernyataan_shell([baris[n] for n in hidup])
    # Peta nomor baris hidup -> indeks pernyataan terakhirnya.
    indeks_terakhir = len(pernyataan) - 1

    def dipanggil_bukti(nama: str, pemilik: set) -> bool:
        for idx, (nomor, segmen) in enumerate(pernyataan):
            baris_asli = hidup[nomor]
            if baris_asli in pemilik:
                continue
            for bukti in _bukti_pernyataan(
                    segmen, idx == indeks_terakhir, False):
                kepala = bukti.split(None, 1)[0] if bukti.split() else ""
                if kepala == nama:
                    return True
        return False

    dipertahankan = set()
    berubah = True
    while berubah:
        berubah = False
        for awal, akhir, nama in rentang_fungsi:
            if nama in dipertahankan:
                continue
            pemilik = set(range(awal, akhir + 1))
            # Panggilan dari badan fungsi yang belum dipertahankan
            # tak dihitung: batasi pemilik ke badan yang belum
            # dipertahankan selain badan sendiri.
            belum = set()
            for a2, b2, n2 in rentang_fungsi:
                if n2 not in dipertahankan and n2 != nama:
                    belum.update(range(a2, b2 + 1))
            if dipanggil_bukti(nama, pemilik | belum):
                dipertahankan.add(nama)
                berubah = True
    buang = set()
    for awal, akhir, nama in rentang_fungsi:
        if nama not in dipertahankan:
            buang.update(range(awal, akhir + 1))
    return "\n".join(baris[n] for n in hidup if n not in buang)


def _buang_komentar_shell(baris: str) -> str:
    """Satu baris shell tanpa komentarnya (issue #3010).

    `#` membuka komentar hanya di awal kata (awal baris atau sesudah
    whitespace/operator) dan di luar kutip — `#` di dalam string,
    `${#VAR}`, `${VAR#pat}`, `$#`, `10#n`, dan `foo#bar` adalah kode.
    Tanpa ini substring gerbang yang dipindah ke komentar tetap
    terhitung bukti walau tak pernah dieksekusi."""
    kutip = None
    ansi_c = False
    i = 0
    while i < len(baris):
        c = baris[i]
        if kutip:
            # "a\\" # komentar dan $'a\\'b' # komentar (issue
            # #3034): backslash di dalam "..."/$'...' meng-escape
            # karakter berikutnya; cek karakter-sebelum lama
            # mempertahankan komentarnya sebagai kode.
            if c == "\\" and (kutip == '"' or ansi_c):
                i += 2
                continue
            if c == kutip:
                kutip = None
                ansi_c = False
            i += 1
            continue
        if baris.startswith("$'", i):
            kutip = "'"
            ansi_c = True
            i += 2
            continue
        if c in ("'", '"'):
            kutip = c
        elif c == "\\":
            i += 1  # karakter ter-escape tak membuka kutip/komentar
        elif c == "#":
            sebelum = baris[i - 1] if i else ""
            if sebelum in ("", " ", "\t", ";", "|", "&", "(", ")",
                           "<", ">"):
                return baris[:i].rstrip()
        i += 1
    return baris


def _token_shell(s: str) -> list:
    """Token shell kasar [(teks, awal, akhir)] sadar kutip/substitusi."""
    import re as _re_tok_shell
    return [(m.group(0), m.start(), m.end()) for m in _re_tok_shell.finditer(
        r"\$\((?:[^()]|\([^()]*\))*\)|'[^']*'|\"(?:[^\"\\]|\\.)*\"|\S+", s)]


def _kepala_efektif(s: str):
    """(kepala, token_sisa) sesudah pembungkus command/env/xargs/
    nice/exec/timeout/sudo dan penugasan env (issue #3034):
    `command echo x`, `env A=1 echo x`, `xargs echo x` berkepala
    echo yang sama dengan bentuk polosnya."""
    import re as _re_kepala
    token = [t for t, _a, _b in _token_shell(s)]
    i = 0
    while i < len(token):
        kepala = token[i].rsplit("/", 1)[-1].strip("'\"")
        if _re_kepala.match(r"[A-Za-z_]\w*=", token[i]):
            i += 1
        elif kepala in ("command", "builtin", "exec", "nohup", "time",
                        "sudo"):
            i += 1
            while i < len(token) and token[i].startswith("-"):
                i += 2 if token[i] in ("-a", "-u") else 1
        elif kepala in ("env", "nice", "stdbuf", "xargs", "timeout"):
            i += 1
            berargumen = {
                "env": ("-u", "-C", "-S"), "nice": ("-n",),
                "stdbuf": ("-o", "-e", "-i"),
                "xargs": ("-I", "-L", "-P", "-s", "-d", "-a", "-E", "-n"),
                "timeout": ("-k", "-s", "--kill-after", "--signal"),
            }[kepala]
            while i < len(token) and (
                    token[i].startswith("-")
                    or _re_kepala.match(r"[A-Za-z_]\w*=", token[i])):
                i += 2 if token[i] in berargumen else 1
            if kepala == "timeout" and i < len(token) and _re_kepala.fullmatch(
                    r"\d+(?:\.\d+)?[smhd]?", token[i]):
                i += 1
        else:
            break
    if i >= len(token):
        return "", []
    return token[i].rsplit("/", 1)[-1].strip("'\""), token[i + 1:]


def _isi_substitusi(s: str) -> list:
    """Isi tiap $(...) dan `...` di segmen, sadar kutip/kurung."""
    hasil = []
    i, n = 0, len(s)
    while i < n:
        if s.startswith("$(", i) and not s.startswith("$((", i):
            dalam, j, kutip = 1, i + 2, None
            while j < n and dalam:
                c = s[j]
                if kutip:
                    if c == "\\" and kutip == '"':
                        j += 1
                    elif c == kutip:
                        kutip = None
                elif c in ("'", '"'):
                    kutip = c
                elif s.startswith("$(", j) or c == "(":
                    dalam += 1
                    j += 1 if s.startswith("$(", j) else 0
                elif c == ")":
                    dalam -= 1
                j += 1
            if not dalam:
                hasil.append(s[i + 2:j - 1])
            i = max(j, i + 2)
        elif s[i] == "`":
            akhir = s.find("`", i + 1)
            if akhir < 0:
                break
            hasil.append(s[i + 1:akhir])
            i = akhir + 1
        elif s[i] in ("'", '"'):
            # Substitusi di dalam kutip ganda tetap dieksekusi;
            # di dalam kutip tunggal tidak.
            if s[i] == "'":
                akhir = s.find("'", i + 1)
                i = n if akhir < 0 else akhir + 1
            else:
                i += 1
        else:
            i += 1
    return hasil


def _segmen_kode(s: str) -> str:
    """Satu segmen shell -> teks yang terbukti kode dieksekusi
    (issue #3034). Segmen yang hanya mencetak/menyimpan teks
    (echo/printf/true/:/false/print, penugasan/deklarasi, cat
    herestring, grep atas /dev/null saja, jq berfilter string
    literal, penugasan data gaya Python) menyumbang HANYA isi
    substitusi perintahnya yang dinilai rekursif — needle di
    teks yang dicetak/disimpan bukan bukti filter/perintah itu
    jalan, walau dibungkus command/env/xargs atau substitusi
    `echo "$(printf '%s' 'needle')"`. Filter jq sungguhan di
    dalam substitusi penugasan tetap utuh."""
    import re as _re_seg_kode
    s = s.strip()
    # Awalan blok dikupas, penugasan env TIDAK (issue #3034):
    # _segmen_bersih memotong TARGET_SHA=$(saring_sha ...) di
    # spasi dalam substitusi sehingga panggilannya hilang.
    while True:
        baru = _re_seg_kode.sub(
            r"^(?:then|do|else)\s+|^[{(]\s*"
            r"|^(?:function\s+)?[A-Za-z_]\w*\s*\(\s*\)\s*\{\s*",
            "", s)
        if baru == s:
            break
        s = baru.strip()
    if not s:
        return ""
    kepala, sisa = _kepala_efektif(s)

    def hanya_substitusi():
        return "; ".join(filter(None, (
            _shell_kode(isi) for isi in _isi_substitusi(s))))

    if kepala in ("echo", "printf", "true", ":", "false"):
        return hanya_substitusi()
    if _re_seg_kode.match(r"(?:print|puts|console\.log)\s*\(", s) \
            or kepala in ("print", "puts"):
        return hanya_substitusi()
    if kepala in ("cat", "tee") and "<<<" in s:
        return hanya_substitusi()
    # Penugasan/deklarasi: nilainya data, substitusinya kode.
    if _re_seg_kode.fullmatch(
            r"(?:[A-Za-z_]\w*\+?=(?:'[^']*'|\"(?:[^\"\\]|\\.)*\""
            r"|\$\((?:[^()]|\([^()]*\))*\)|[^\s'\"]*)\s*)+", s) \
            or _re_seg_kode.match(r"[A-Za-z_]\w*\+?=\(", s) \
            or _re_seg_kode.match(
                r"(?:local|declare|typeset|export|readonly)\b", s):
        return hanya_substitusi()
    # Penugasan data gaya Python di heredoc interpreter:
    # x = {"k": "needle"} / x = 'needle' tanpa panggilan.
    cocok_py = _re_seg_kode.match(
        r"(?:const|let|var)?\s*[A-Za-z_][\w.]*\s*=\s*(?!=)(.*)$",
        s, _re_seg_kode.S)
    if cocok_py and cocok_py.group(1)[:1] in ("'", '"', "{", "[",
                                              "(", "0123456789"):
        tanpa_string = _re_seg_kode.sub(
            r"'(?:[^'\\]|\\.)*'|\"(?:[^\"\\]|\\.)*\"", "''",
            cocok_py.group(1))
        if "(" not in tanpa_string:
            return hanya_substitusi()
    # Baris data dict/list heredoc: "k": "needle", / 'needle',
    if _re_seg_kode.fullmatch(
            r"[A-Za-z_]\w*\s*:\s*(?:'[^']*'|\"(?:[^\"\\]|\\.)*\")\s*,?",
            s) or _re_seg_kode.fullmatch(
            r"(?:'[^']*'|\"(?:[^\"\\]|\\.)*\")\s*[:,]?\s*"
            r"(?:'[^']*'|\"(?:[^\"\\]|\\.)*\"|[\d.]+|True|False|None)?"
            r"\s*,?", s):
        return hanya_substitusi()
    if kepala in ("grep", "egrep", "fgrep", "rg"):
        operand = [t for t in sisa if not t.startswith("-")]
        # grep -F needle /dev/null: tak ada berkas yang dicari,
        # needle hanya pola yang tak pernah cocok apa pun.
        if "/dev/null" in operand and len(operand) <= 2:
            return hanya_substitusi()
    if kepala == "jq":
        # Nilai --arg/--argjson adalah data, bukan filter; dan
        # filter string literal ('"needle"') hanya mencetaknya.
        bersih = _re_seg_kode.sub(
            r"--arg(?:json)?\s+\S+\s+(?:'[^']*'|\"(?:[^\"\\]|\\.)*\"|\S+)",
            "--arg", s)
        _kep, sisa_jq = _kepala_efektif(bersih)
        filter_jq = None
        lewati = False
        for tok in sisa_jq:
            if lewati:
                lewati = False
                continue
            if tok in ("-f", "--from-file", "--indent", "--seq",
                       "--arg", "--argjson"):
                lewati = tok != "--seq"
                continue
            if tok.startswith("-"):
                continue
            filter_jq = tok[1:-1] if len(tok) >= 2 and tok[0] in "'\"" \
                and tok[-1] == tok[0] else tok
            break
        if filter_jq is not None and filter_jq.startswith('"'):
            return hanya_substitusi()
        return bersih
    return s


def _shell_kode(teks: str) -> str:
    """Teks shell yang benar-benar kode dieksekusi (issue #3010,
    diperluas #3034): komentar dibuang, badan heredoc data
    dibuang, cabang case literal yang tak pernah cocok dibuang,
    dan tiap segmen dinilai _segmen_kode — substring di teks
    yang hanya dicetak/disimpan bukan bukti perintah/filter itu
    jalan."""
    import fnmatch as _fnmatch
    import re as _re_kode
    hasil = []
    delim_data = None
    # Tumpukan case: (subjek_literal|None, cabang_mati)
    tumpukan_case = []
    for mentah in teks.splitlines():
        if delim_data is not None:
            if mentah.strip() == delim_data:
                delim_data = None
            continue
        baris = _buang_komentar_shell(mentah)
        if not baris.strip():
            continue
        cocok_hd = _re_kode.search(
            r"<<-?\s*(['\"]?)([A-Za-z0-9_][A-Za-z0-9_.\-]*)\1", baris)
        if cocok_hd and "<<<" not in baris:
            perintah = baris[:cocok_hd.start()].strip().split()
            kepala_hd = (perintah[0].rsplit("/", 1)[-1]
                         if perintah else "")
            if kepala_hd not in ("python", "python3", "bash", "sh",
                                 "node", "ruby", "perl"):
                delim_data = cocok_hd.group(2)
        segmen_simpan = []
        for seg_teks, _op in _pecah_shell(baris):
            mentah_seg = seg_teks.strip()
            target = mentah_seg
            s = _segmen_bersih(seg_teks)
            if not s:
                continue
            # case SUBJEK in [pola) perintah]
            cocok_case = _re_kode.match(
                r"case\s+(\S+)\s+in\b\s*(.*)$", mentah_seg,
                _re_kode.S)
            if cocok_case:
                subjek = cocok_case.group(1).strip("'\"")
                literal = subjek if "$" not in subjek \
                    and "`" not in subjek else None
                tumpukan_case.append([literal, False])
                s = cocok_case.group(2).strip()
                target = s
                if not s:
                    continue
            if mentah_seg == "esac" or mentah_seg.startswith("esac "):
                if tumpukan_case:
                    tumpukan_case.pop()
                continue
            if tumpukan_case:
                subjek, mati = tumpukan_case[-1]
                # Awal cabang: pola) perintah — pola literal yang
                # tak cocok subjek literal = cabang mati.
                # Kepala cabang dinilai dari teks mentah:
                # _segmen_bersih membuang ) ekor pola sebaris.
                # Pola tak memuat spasi di luar kutip/|, jadi
                # perintah badan case tak terbaca kepala cabang.
                cocok_cabang = _re_kode.match(
                    r"\(?\s*((?:'[^']*'|\"[^\"]*\""
                    r"|[^()\s]|\s*\|\s*)+?)\)\s*(.*)$",
                    target, _re_kode.S)
                if cocok_cabang:
                    pola = cocok_cabang.group(1).strip()
                    if subjek is not None and "$" not in pola \
                            and "`" not in pola:
                        mati = not any(
                            _fnmatch.fnmatchcase(
                                subjek, p.strip().strip("'\""))
                            for p in pola.split("|"))
                    else:
                        mati = False
                    tumpukan_case[-1][1] = mati
                    s = cocok_cabang.group(2).strip()
                    target = s
                    if not s:
                        continue
                if mati:
                    continue
            kode = _segmen_kode(target)
            if kode:
                segmen_simpan.append(kode)
        if segmen_simpan:
            hasil.append("; ".join(segmen_simpan))
    return "\n".join(hasil)


def _invokasi_publish(run: str) -> bool:
    """True bila run: benar-benar menjalankan skrip publish dan
    kegagalannya menggagalkan langkah (issue #3010, diperluas
    #3075): bentuk echo, komentar, dan `|| true` bukan invokasi,
    sedangkan pembungkus timeout/env/nice/exec/command/nohup,
    source/titik, path absolut atau berawalan workspace, dan
    bash -c adalah invokasi sah yang sama. Dinilai dari bukti
    _run_nyata, jadi penelan kegagalan tetangga ikut tertutup."""
    import re as _re_pub
    nyata = _run_nyata({"jobs": {"j": {"steps": [{"run": run}]}}})
    pembungkus = (
        r"(?:(?:timeout\s+(?:-\S+(?:\s+\S+)?\s+)*\d+(?:\.\d+)?[smhd]?\s+)"
        r"|(?:env\s+(?:[A-Za-z_]\w*=\S*\s+|-\S+\s+)*)"
        r"|(?:nice\s+(?:-n\s+\S+\s+)?)"
        r"|(?:stdbuf\s+(?:-\S+\s+)*)"
        r"|(?:exec|command|builtin|nohup|time)\s+)*")
    jalur = (
        r'(?:\./|\$\{?GITHUB_WORKSPACE\}?/|/[^\s\'"]*/)?'
        r"scripts/publish-audit-rilis\.sh\b")
    return bool(_re_pub.search(
        r"(?:^|[;&|]\s*|['\"]\s*)" + pembungkus
        + r"(?:(?:bash|sh|dash)\s+(?:-\S+\s+)*"
        r"|(?:source|\.)\s+)?" + jalur,
        nyata, _re_pub.M))


def _run_nyata(data: dict) -> str:
    """Isi langkah run: yang benar-benar dieksekusi DAN kegagalannya
    menggagalkan langkah (issue #2328, diperluas #2523 dan #2602):
    baris komentar shell dan segmen echo/printf dibuang; perintah
    yang kegagalannya ditelan `||` penelan, negasi `!`, kondisi
    if/while/until, sisi non-akhir `&&` bukan pernyataan terakhir,
    latar `&` (termasuk `& wait`), cabang `case`, sesudah
    `set +e` segala bentuk gabungan, `set +o pipefail` untuk sisi
    non-akhir pipa, atau `trap 'exit 0' ERR` bukan bukti gerbang.
    `|| exit 1`/`|| false` mempertahankan kegagalan."""
    import re as _re_run
    baris_nyata = []
    for langkah in _langkah_hidup(data):
        run = langkah.get("run")
        if not isinstance(run, str):
            continue
        # Komentar shell dibuang sungguhan (issue #3011):
        # docstring di atas menjanjikannya, tetapi baris `# ...`
        # dulu masuk daftar bukti apa adanya sehingga langkah
        # gerbang yang tinggal komentar tetap terhitung ada.
        baris = [_buang_komentar_shell(b)
                 for b in _shell_hidup(run).splitlines()]
        pernyataan = _pernyataan_shell(baris)
        errexit_mati = False
        pipefail_mati = False
        trap_mati = False
        dalam_case = 0
        for idx, (_nomor, segmen) in enumerate(pernyataan):
            teks_awal = segmen[0][0].strip()
            if _re_run.match(r"case\b", teks_awal):
                dalam_case += 1
                continue
            if _re_run.match(r"esac\b", teks_awal):
                dalam_case = max(0, dalam_case - 1)
                continue
            if dalam_case:
                continue
            bersih = _segmen_bersih(teks_awal)
            # Keadaan shell: set/trap dinilai dari pernyataan yang
            # diawali perintah itu sendiri.
            if _re_run.match(r"set(?:\s|$)", bersih):
                token = bersih.split()[1:]
                j = 0
                while j < len(token):
                    tok = token[j]
                    if tok in ("-o", "+o") and j + 1 < len(token):
                        if token[j + 1] == "errexit":
                            errexit_mati = tok == "+o"
                        elif token[j + 1] == "pipefail":
                            pipefail_mati = tok == "+o"
                        j += 2
                        continue
                    if _re_run.match(r"[-+][A-Za-z]+$", tok):
                        if "e" in tok[1:]:
                            errexit_mati = tok[0] == "+"
                        # `set -euo pipefail`: pipefail sesudah -o
                        # gabungan adalah argumen opsi berikutnya.
                        if tok.endswith("o") and j + 1 < len(token):
                            if token[j + 1] == "pipefail":
                                pipefail_mati = tok[0] == "+"
                            elif token[j + 1] == "errexit":
                                errexit_mati = tok[0] == "+"
                            j += 1
                    j += 1
                continue
            if _re_run.match(r"trap(?:\s|$)", bersih):
                # ERR boleh di posisi mana pun dalam daftar sinyal:
                # trap 'exit 0' ERR EXIT sama menelannya (issue
                # #2652), bukan hanya ERR di ujung baris.
                # Nama sinyal bash tak peka huruf: trap 'exit 0'
                # err menelan kegagalan sama seperti ERR (issue
                # #2716, dibuktikan eksekusi bash).
                if _re_run.search(r"\b(?:SIG)?ERR\b", bersih,
                                  _re_run.IGNORECASE):
                    if _re_run.match(
                            r"trap\s+(?:-|''|\"\")(?:\s|$)", bersih):
                        trap_mati = False
                    elif _re_run.search(
                            r"(?:exit|return)\s+0\b", bersih):
                        trap_mati = True
                continue
            if errexit_mati or trap_mati:
                continue
            bukti = _bukti_pernyataan(
                segmen, idx == len(pernyataan) - 1, pipefail_mati)
            if bukti:
                baris_nyata.append("; ".join(bukti))
    return "\n".join(baris_nyata)


def _pemicu_workflow(data: dict) -> dict:
    # YAML 1.1 membaca kunci `on:` sebagai boolean True.
    pemicu = data.get(True, data.get("on"))
    return pemicu if isinstance(pemicu, dict) else {}



# --- Evaluator ekspresi `if:` GitHub (issue #2521) ---
# Gerbang lama hanya mencari substring pola gerbang, sehingga kondisi
# yang BENAR di PR (mis. `github.event_name != 'pull_request' || true`
# atau `== 'pull_request' || github.ref == 'refs/heads/main'`) lolos.
# Evaluator tiga-nilai ini menilai kondisi pada skenario konkret:
# True/False terbukti, None = tak bisa dibuktikan (konteks tak dikenal
# seperti env.*/needs.*) — pemanggil gerbang keamanan menuntut False
# terbukti pada skenario PR, jadi None ikut menggagalkan (fail-closed).

def _token_ekspresi(teks: str) -> list | None:
    import re as _re_tok
    pola = _re_tok.compile(
        r"\s*(?:(?P<string>'(?:[^']|'')*')"
        r"|(?P<angka>\d+(?:\.\d+)?)"
        r"|(?P<op>==|!=|<=|>=|&&|\|\||[!<>(),\[\]])"
        r"|(?P<nama>[A-Za-z_][A-Za-z0-9_-]*(?:\.[A-Za-z_][A-Za-z0-9_-]*)*))")
    token = []
    pos = 0
    while pos < len(teks):
        if teks[pos:].strip() == "":
            break
        cocok = pola.match(teks, pos)
        if not cocok:
            return None
        pos = cocok.end()
        if cocok.group("string") is not None:
            token.append(("string",
                          cocok.group("string")[1:-1].replace("''", "'")))
        elif cocok.group("angka") is not None:
            token.append(("angka", float(cocok.group("angka"))))
        elif cocok.group("op") is not None:
            token.append(("op", cocok.group("op")))
        else:
            token.append(("nama", cocok.group("nama")))
    token.append(("op", ""))
    return token


class _NilaiBebas:
    """Nilai konteks yang dipilih pihak luar (nama branch PR/push):
    tak dikenal persisnya, hanya daftar nilai yang mustahil baginya
    (issue #2714). Kesamaan dengan nilai mustahil terbukti False;
    kesamaan/perbandingan lain tak terbukti (None) — sampling dua
    nama literal dulu menilai kondisi atas nama branch ketiga
    sebagai terbukti mati padahal penyerang menamai branch-nya
    persis literal itu.

    Awalan/akhiran tetap (issue #2787): ref PR-target berbentuk
    refs/heads/<base bebas>, jadi kesamaan dengan refs/tags/...
    terbukti False sedangkan refs/heads/develop tak terbukti.
    Daftar boleh (filter branches: literal pada trigger) membatasi
    nilai ke himpunan itu persis."""

    def __init__(self, mustahil=(), awalan="", akhiran="",
                 boleh=None):
        self.mustahil = {str(x).lower() for x in mustahil}
        self.awalan = str(awalan).lower()
        self.akhiran = str(akhiran).lower()
        self.boleh = None if boleh is None else {
            str(x).lower() for x in boleh}


def _kebenaran(nilai):
    """Nilai -> True/False/None (None = tak terbukti)."""
    if nilai is None or isinstance(nilai, bool) \
            or isinstance(nilai, _NilaiBebas):
        return None if isinstance(nilai, _NilaiBebas) else nilai
    if isinstance(nilai, (int, float)):
        return nilai != 0
    if isinstance(nilai, str):
        # Falsy GitHub hanya false/0/-0/""/''/null sebagai nilai;
        # string 'false'/'0' non-kosong adalah truthy (issue #2651).
        return nilai != ""
    return None


def _sama_github(a, b):
    """Kesamaan longgar GitHub: tak peka huruf, bool/angka vs string."""
    if a is None or b is None:
        return None
    for bebas, lain in ((a, b), (b, a)):
        if isinstance(bebas, _NilaiBebas):
            if isinstance(lain, _NilaiBebas):
                return None
            teks = str(lain).strip().lower()
            if bebas.boleh is not None:
                if teks not in bebas.boleh:
                    return False
                return True if len(bebas.boleh) == 1 else None
            if teks in bebas.mustahil:
                return False
            if bebas.awalan and not teks.startswith(bebas.awalan):
                return False
            if bebas.akhiran and not teks.endswith(bebas.akhiran):
                return False
            return None
    def normal(nilai):
        if isinstance(nilai, bool):
            return "true" if nilai else "false"
        if isinstance(nilai, (int, float)):
            return ("#%g" % nilai)
        teks = str(nilai).strip().lower()
        try:
            return "#%g" % float(teks)
        except ValueError:
            return teks
    return normal(a) == normal(b)


def _nilai_kondisi(kondisi, konteks: dict):
    """Nilai `if:` pada konteks skenario: True/False/None.

    Tanpa `if:` (None) kondisi benar (langkah jalan). Ekspresi yang
    tak terurai / konteks tak dikenal = None (tak terbukti)."""
    if kondisi is None:
        return True
    if isinstance(kondisi, bool):
        return kondisi
    if isinstance(kondisi, (int, float)):
        return kondisi != 0
    if not isinstance(kondisi, str):
        return None
    import re as _re
    teks = kondisi.strip()
    if teks.startswith("${{") and teks.endswith("}}"):
        teks = teks[3:-2].strip()
    elif teks.lower() in ("false", "true", "null") or _re.fullmatch(
            r"-?\d+(?:\.\d+)?", teks):
        # `if: "false"` ter-quote di YAML sampai sebagai string
        # non-kosong yang truthy, beda dari boolean false tak
        # ter-quote (sudah ditangani di atas) dan dari ekspresi
        # ${{ false }} (issue #2651).
        return True
    token = _token_ekspresi(teks)
    if token is None:
        return None
    posisi = [0]

    def lihat():
        return token[posisi[0]]

    def ambil():
        tok = token[posisi[0]]
        posisi[0] += 1
        return tok

    def parse_atau():
        nilai = parse_dan()
        while lihat() == ("op", "||"):
            ambil()
            kanan = parse_dan()
            a, b = _kebenaran(nilai), _kebenaran(kanan)
            nilai = True if (a or b) else (
                False if a is False and b is False else None)
        return nilai

    def parse_dan():
        nilai = parse_banding()
        while lihat() == ("op", "&&"):
            ambil()
            kanan = parse_banding()
            a, b = _kebenaran(nilai), _kebenaran(kanan)
            nilai = False if (a is False or b is False) else (
                True if a and b else None)
        return nilai

    def parse_banding():
        nilai = parse_unari()
        while lihat()[0] == "op" and lihat()[1] in (
                "==", "!=", "<", ">", "<=", ">="):
            op = ambil()[1]
            kanan = parse_unari()
            if op in ("==", "!="):
                sama = _sama_github(nilai, kanan)
                nilai = sama if op == "==" else (
                    None if sama is None else not sama)
            elif nilai is None or kanan is None or isinstance(
                    nilai, _NilaiBebas) or isinstance(
                    kanan, _NilaiBebas):
                nilai = None
            else:
                try:
                    a, b = float(nilai), float(kanan)
                except (TypeError, ValueError):
                    a, b = str(nilai).lower(), str(kanan).lower()
                nilai = {"<": a < b, ">": a > b,
                         "<=": a <= b, ">=": a >= b}[op]
        return nilai

    def parse_unari():
        if lihat() == ("op", "!"):
            ambil()
            nilai = _kebenaran(parse_unari())
            return None if nilai is None else not nilai
        return parse_primer()

    def parse_primer():
        jenis, isi = ambil()
        if (jenis, isi) == ("op", "("):
            nilai = parse_atau()
            if ambil() != ("op", ")"):
                raise ValueError("kurung tak tertutup")
            return nilai
        if jenis in ("string", "angka"):
            return isi
        if jenis != "nama":
            raise ValueError(f"token tak terduga {jenis}:{isi}")
        rendah = isi.lower()
        if rendah in ("true", "false"):
            return rendah == "true"
        if rendah in ("null",):
            return None
        if lihat() == ("op", "("):
            ambil()
            argumen = []
            if lihat() != ("op", ")"):
                while True:
                    argumen.append(parse_atau())
                    if lihat() == ("op", ","):
                        ambil()
                        continue
                    break
            if ambil() != ("op", ")"):
                raise ValueError("kurung fungsi tak tertutup")
            return _fungsi_github(rendah, argumen)
        nama = isi
        # Indeks literal: github['event_name'] == github.event_name.
        while lihat() == ("op", "["):
            ambil()
            jenis_idx, isi_idx = ambil()
            if jenis_idx != "string" or ambil() != ("op", "]"):
                raise ValueError("indeks non-literal")
            nama = nama + "." + isi_idx
        return konteks.get(nama.lower())

    try:
        hasil = parse_atau()
        if lihat() != ("op", ""):
            return None
    except (ValueError, IndexError):
        return None
    return _kebenaran(hasil)


def _fungsi_github(nama: str, argumen: list):
    if nama == "always":
        return True
    if nama == "success":
        return True
    if nama in ("failure", "cancelled"):
        return None
    if nama in ("contains", "startswith", "endswith") \
            and len(argumen) == 2 \
            and all(isinstance(a, str) for a in argumen):
        a, b = argumen[0].lower(), argumen[1].lower()
        return {"contains": b in a, "startswith": a.startswith(b),
                "endswith": a.endswith(b)}[nama]
    if nama in ("contains", "startswith", "endswith") \
            and len(argumen) == 2 \
            and isinstance(argumen[0], _NilaiBebas) \
            and isinstance(argumen[1], str):
        # Nilai bebas berawalan/berakhiran tetap (issue #2787):
        # startsWith(refs/heads/<bebas>, 'refs/tags/') terbukti
        # False, startsWith(..., 'refs/heads/develop/') tak
        # terbukti karena base bebas bisa persis develop.
        bebas, b = argumen[0], argumen[1].lower()
        if bebas.boleh is not None:
            hasil = {{"contains": b in nilai,
                      "startswith": nilai.startswith(b),
                      "endswith": nilai.endswith(b)}[nama]
                     for nilai in bebas.boleh}
            return hasil.pop() if len(hasil) == 1 else None
        if b == "":
            return True
        if nama == "startswith":
            if bebas.awalan.startswith(b):
                return True
            return None if b.startswith(bebas.awalan) else False
        if nama == "endswith":
            if bebas.akhiran.endswith(b):
                return True
            if not bebas.akhiran:
                return None
            return None if b.endswith(bebas.akhiran) else False
        return True if b in bebas.awalan or b in bebas.akhiran \
            else None
    return None


def _konteks_skenario(event: str, ref: str) -> dict:
    return {
        "github.event_name": event,
        "github.ref": ref,
        "github.ref_name": ref.rsplit("/", 1)[-1],
        "github.base_ref": "main",
        "github.head_ref": "cabang-fitur",
        "github.repository": "tasirin1/tasirin-download-manager",
    }


# Skenario yang definisi/langkahnya bisa dipengaruhi PR atau yang
# berjalan membawa secret dalam konteks PR (issue #2521).
_SKENARIO_PR = {
    "pull_request": _konteks_skenario(
        "pull_request", "refs/pull/1/merge"),
    "pull_request_target": _konteks_skenario(
        "pull_request_target", "refs/heads/main"),
    # workflow_run BUKAN pull_request (issue #2786): event_name-nya
    # "workflow_run", ref-nya branch default, definisi dari branch
    # default, dan secret tersedia — gerbang standar
    # `!= 'pull_request'` BENAR di sana, jadi memodelkannya sebagai
    # PR mensertifikasi langkah secret yang sebenarnya jalan.
    "workflow_run": {**_konteks_skenario(
        "workflow_run", "refs/heads/main"),
        "github.head_ref": "", "github.base_ref": ""},
    # Trigger tetangga PR (issue #2715): berjalan dalam konteks
    # repo dasar (definisi dari branch dasar, secret tersedia) dan
    # dapat dipicu aktivitas pihak luar pada PR/issue/diskusi, jadi
    # secret tanpa gerbang di workflow bertrigger ini sama
    # berbahayanya — dulu tak dinilai sama sekali. Review membawa
    # head/base PR; komentar/issue/diskusi/fork/watch tidak.
    "pull_request_review": _konteks_skenario(
        "pull_request_review", "refs/heads/main"),
    "pull_request_review_comment": _konteks_skenario(
        "pull_request_review_comment", "refs/heads/main"),
    "issue_comment": {**_konteks_skenario(
        "issue_comment", "refs/heads/main"),
        "github.head_ref": "", "github.base_ref": ""},
    "issues": {**_konteks_skenario("issues", "refs/heads/main"),
               "github.head_ref": "", "github.base_ref": ""},
    "discussion": {**_konteks_skenario(
        "discussion", "refs/heads/main"),
        "github.head_ref": "", "github.base_ref": ""},
    "discussion_comment": {**_konteks_skenario(
        "discussion_comment", "refs/heads/main"),
        "github.head_ref": "", "github.base_ref": ""},
    "fork": {**_konteks_skenario("fork", "refs/heads/main"),
             "github.head_ref": "", "github.base_ref": ""},
    "watch": {**_konteks_skenario("watch", "refs/heads/main"),
              "github.head_ref": "", "github.base_ref": ""},
    "merge_group": {**_konteks_skenario(
        "merge_group",
        "refs/heads/gh-readonly-queue/main/pr-1-abc"),
        "github.head_ref": "", "github.base_ref": ""},
    # Trigger konteks-dasar lain (issue #3023): check_suite/
    # check_run terpicu penyelesaian check PR dan payload-nya
    # membawa head_sha PR, repository_dispatch/create/deployment/
    # status/page_build/gollum/public/registry_package berjalan
    # di branch dasar dengan secret tersedia — pola checkout head
    # + secret di workflow begitu dulu tak dinilai gerbang ini.
    **{nama: {**_konteks_skenario(nama, "refs/heads/main"),
              "github.head_ref": "", "github.base_ref": ""}
       for nama in ("check_suite", "check_run",
                    "repository_dispatch", "create", "deployment",
                    "deployment_status", "status", "page_build",
                    "gollum", "public", "registry_package",
                    # Trigger konteks-dasar tetangga (issue #3068):
                    # release/delete/label/milestone/project*/
                    # branch_protection_rule berjalan di branch
                    # dasar dengan secret tersedia.
                    "release", "delete", "label", "milestone",
                    "project", "project_card", "project_column",
                    "branch_protection_rule")},
}

# Reusable workflow mewarisi event/ref pemanggilnya (issue #2786),
# jadi skenario pemanggilnya adalah SELURUH skenario konteks-dasar
# di atas — daftar lima pilihan manual dulu melewatkan issues/
# discussion/fork/watch/review/merge_group yang bisa dipicu pihak
# luar, sehingga gerbang event_name tetangga di dalam reusable
# dinilai terbukti mati padahal pemanggil bertrigger itu yang
# meneruskan secret membuatnya hidup (issue #2848) — ditambah
# pemanggil push cabang ber-ref bebas bukan main. Pemanggil
# konteks tepercaya pemelihara (schedule/dispatch/release) tidak
# dimodelkan, sejajar gerbang push+main yang memang disahkan.
_SKENARIO_PR["workflow_call"] = [
    *_SKENARIO_PR.values(),
    {**_konteks_skenario("push", "refs/heads/cabang-fitur"),
     "github.ref": _NilaiBebas(("refs/heads/main",)),
     "github.ref_name": _NilaiBebas(("main",)),
     "github.head_ref": "", "github.base_ref": ""},
]


def _skenario_pemicu(nama: str) -> list:
    """Daftar konteks skenario satu pemicu (issue #2786):
    workflow_call bernilai daftar skenario pemanggil, pemicu lain
    satu konteks."""
    nilai = _SKENARIO_PR.get(nama)
    if nilai is None:
        return []
    return list(nilai) if isinstance(nilai, list) else [nilai]


def _pemicu_nama(data: dict) -> set:
    pemicu = data.get(True, data.get("on"))
    if isinstance(pemicu, dict):
        return {str(k) for k in pemicu}
    if isinstance(pemicu, list):
        return {str(k) for k in pemicu}
    if isinstance(pemicu, str):
        return {pemicu}
    return set()


def _filter_cabang(data: dict, nama: str):
    """Filter branches:/branches-ignore: literal satu pemicu.

    Mengembalikan (boleh, abaikan): boleh = daftar nama branch
    dasar yang diizinkan filter branches: bila semuanya literal
    (tanpa glob), selain itu None; abaikan = nama literal pada
    branches-ignore:. Glob tak dimodelkan — dinilai bebas penuh
    (gagal-tertutup), bukan ditebak."""
    pemicu = data.get(True, data.get("on"))
    if not isinstance(pemicu, dict):
        return None, ()
    config = pemicu.get(nama)
    if not isinstance(config, dict):
        return None, ()

    def literal(kunci):
        nilai = config.get(kunci)
        if isinstance(nilai, str):
            nilai = [nilai]
        if not isinstance(nilai, list) or not nilai:
            return None
        nama_list = [str(x) for x in nilai]
        # Sintaks pola filter GitHub juga mengenal + (satu atau
        # lebih karakter sebelumnya: main+ cocok dengan main) dan
        # \ (escape: develo\p cocok dengan develop) — issue #2847.
        # Keduanya glob, bukan literal; menilainya literal membuat
        # himpunan boleh fail-open.
        if any(any(c in x for c in "*?![+\\") for x in nama_list):
            return None
        return nama_list

    return literal("branches"), tuple(literal("branches-ignore")
                                       or ())


def _varian_pr(konteks: dict, boleh=None, abaikan=()) -> list:
    """Varian head/base PR (issue #2650): keduanya nama branch
    yang dikendalikan pembuat PR — PR bisa datang dari branch
    bernama main dan bisa menarget branch selain main, jadi satu
    sampel tunggal tak membuktikan kondisi mati di semua PR."""
    # Simbolik, bukan sampling (issue #2714): head/base adalah
    # string bebas tak-kosong pilihan pembuat PR, jadi kondisi apa
    # pun yang bergantung padanya tak terbukti mati kecuali sisi
    # lain rantai && sudah False.
    # ref/ref_name ikut simbolik (issue #2787): pada PR-target dan
    # review, ref ADALAH branch dasar pilihan pembuat PR
    # (refs/heads/<base>) dan ref_name nama dasarnya; pada
    # merge_group segmen base antreannya bebas; pada pull_request
    # nomor PR pada refs/pull/<nomor>/merge bebas. Filter
    # branches: literal mempersempit base ke daftar boleh.
    event = konteks.get("github.event_name")
    if event == "merge_group":
        return [{**konteks,
                 "github.ref": _NilaiBebas(
                     awalan="refs/heads/gh-readonly-queue/"),
                 "github.ref_name": _NilaiBebas(
                     awalan="gh-readonly-queue/")}]
    if event not in (
            "pull_request", "pull_request_target",
            "pull_request_review", "pull_request_review_comment"):
        return [konteks]
    base = _NilaiBebas(("",) + tuple(abaikan), boleh=boleh)
    varian = {**konteks,
              "github.head_ref": _NilaiBebas(("",)),
              "github.base_ref": base}
    if event == "pull_request":
        varian["github.ref"] = _NilaiBebas(
            awalan="refs/pull/", akhiran="/merge")
        varian["github.ref_name"] = _NilaiBebas(akhiran="/merge")
    else:
        varian["github.ref"] = _NilaiBebas(
            tuple("refs/heads/" + x for x in abaikan),
            awalan="refs/heads/",
            boleh=None if boleh is None else [
                "refs/heads/" + x for x in boleh])
        varian["github.ref_name"] = _NilaiBebas(
            ("",) + tuple(abaikan), boleh=boleh)
    return [varian]


def _terbukti_mati_di_pr(kondisi, skenario: list) -> bool:
    """True bila kondisi terbukti False di SEMUA skenario PR,
    termasuk varian head/base yang dikendalikan pembuat PR.
    Entri skenario boleh berupa konteks polos atau tuple
    (konteks, boleh, abaikan) dari filter branches: trigger."""
    def varian_semua():
        for entri in skenario:
            if isinstance(entri, tuple):
                konteks, boleh, abaikan = entri
            else:
                konteks, boleh, abaikan = entri, None, ()
            yield from _varian_pr(konteks, boleh, abaikan)

    return all(_nilai_kondisi(kondisi, varian) is False
               for varian in varian_semua())


def _secret_signing(teks: str) -> str | None:
    """Nama secret yang nilainya dimuat teks.

    Ekspresi kehadiran boolean murni (`secrets.X != ''`) tidak
    memuat nilai dan dibuang dulu — tetapi hanya kemunculan itu;
    nilai secret di sebelahnya tetap tertangkap (issue #2521).
    Akses dinamis (toJSON(secrets), secrets[format(...)]) tak bisa
    dibuktikan bukan kredensial, jadi ikut ditolak. Daftar pola
    nama lama (KEY/PASSWORD/...) tak mengenal PASSPHRASE,
    RELEASE_B64, P12_BASE64, JKS_FILE, DEPLOY_CRED, atau ALIAS
    (issue #2607), jadi gerbang dibalik gagal-tertutup: SEMUA
    secret selain GITHUB_TOKEN dinilai kredensial dan wajib
    bergerbang bukan-PR; secret non-kredensial baru harus masuk
    pengecualian eksplisit sesudah ditinjau, bukan lolos karena
    namanya tak cocok pola."""
    import re as _re_sec
    # Nama konteks/fungsi ekspresi GitHub tak peka huruf, nama
    # secret pun begitu: Secrets/SECRETS/toJSON(SECRETS) adalah
    # akses yang sama sahnya (issue #2649).
    bersih = _re_sec.sub(
        r"(?<![A-Za-z0-9_.])secrets\s*(?:\.\s*[A-Za-z0-9_]+"
        r"|\[\s*['\"][A-Za-z0-9_]+['\"]\s*\])"
        r"\s*(?:!=|==)\s*(?:''|\"\")", " ", teks,
        flags=_re_sec.IGNORECASE)
    for cocok in _re_sec.finditer(
            r"(?<![A-Za-z0-9_.])secrets\s*(?:\.\s*([A-Za-z0-9_]+)"
            r"|\[\s*['\"]([A-Za-z0-9_]+)['\"]\s*\])", bersih,
            _re_sec.IGNORECASE):
        nama = cocok.group(1) or cocok.group(2)
        if nama.upper() == "GITHUB_TOKEN":
            continue
        return nama
    # Object filter secrets.* (issue #2723): bentuk itu mengakses
    # seluruh konteks secret sekaligus, sama dinamisnya dengan
    # toJSON(secrets) — pola nama dan pola dinamis lama sama-sama
    # melewatkannya karena sesudah titik bukan nama.
    if _re_sec.search(
            r"(?<![A-Za-z0-9_.])secrets\s*(?:\.\s*\*"
            r"|\[\s*['\"]\*['\"]\s*\])",
            bersih, _re_sec.IGNORECASE):
        return "(akses dinamis secrets.*)"
    if _re_sec.search(r"(?<![A-Za-z0-9_.])secrets\s*\[(?!\s*['\"])",
                      bersih, _re_sec.IGNORECASE):
        return "(akses dinamis secrets[...])"
    if _re_sec.search(r"(?<![A-Za-z0-9_.])secrets\b(?!\s*(?:\.|\[))",
                      bersih, _re_sec.IGNORECASE):
        return "(akses dinamis secrets)"
    return None


def _masalah_secret_workflow(nama_berkas: str, data: dict) -> list:
    """Secret signing tak boleh masuk unit yang bisa jalan di PR.

    Dinilai atas SEMUA workflow bertrigger PR/PR-target/reusable/
    workflow_run dan trigger tetangga konteks-dasar yang bisa
    dipicu pihak luar (issue #2521, diperluas #2715) — bukan hanya
    build.yml. Unit =
    env tingkat workflow, field job di luar steps (env/outputs/
    uses+secrets reusable/with), dan tiap langkah; gerbangnya
    wajib terbukti False pada skenario PR (evaluator di atas)."""
    skenario = [(konteks, *_filter_cabang(data, nama))
                for nama in _pemicu_nama(data)
                for konteks in _skenario_pemicu(nama)]
    if not skenario:
        return []
    masalah = []
    for kunci, nilai in data.items():
        if kunci in ("jobs", "on", True):
            continue
        nama_secret = _secret_signing(repr(nilai))
        if nama_secret:
            masalah.append(
                f"{nama_berkas}: field workflow {kunci} memuat secret "
                f"signing {nama_secret} — diwarisi run PR (issue #2521)")
    jobs = data.get("jobs")
    if not isinstance(jobs, dict):
        return masalah
    for nama_job, job in jobs.items():
        if not isinstance(job, dict):
            continue
        gerbang_job = _terbukti_mati_di_pr(job.get("if"), skenario)
        non_langkah = {k: v for k, v in job.items() if k != "steps"}
        nama_secret = _secret_signing(repr(non_langkah))
        if job.get("secrets") == "inherit":
            nama_secret = nama_secret or "(secrets: inherit)"
        if nama_secret and not gerbang_job:
            masalah.append(
                f"{nama_berkas}: job {nama_job} memuat secret "
                f"{nama_secret} tanpa gerbang terbukti bukan-PR "
                "(issue #2521)")
        for langkah in job.get("steps") or []:
            if not isinstance(langkah, dict):
                continue
            nama_secret = _secret_signing(repr(langkah))
            if not nama_secret or gerbang_job:
                continue
            if _terbukti_mati_di_pr(langkah.get("if"), skenario):
                continue
            masalah.append(
                f"{nama_berkas}: langkah "
                f"'{langkah.get('name', '?')}' (job {nama_job}) memuat "
                f"secret {nama_secret} tanpa gerbang terbukti "
                "bukan-PR (issue #2521)")
    return masalah


def _masalah_gerbang_publish(job_publish: dict,
                             pemicu: set | None = None) -> list:
    """Job publish (satu-satunya bertoken tulis) wajib terbukti mati
    di PR dan di push cabang selain main, serta hidup di push main
    (issue #2522). Cek substring lama menerima kondisi yang benar
    di PR asalkan dua substringnya hadir."""
    if not job_publish:
        return ["build.yml: job publish hilang (issue #2522)"]
    kondisi = job_publish.get("if")
    skenario = [
        ("PR", _SKENARIO_PR["pull_request"], False),
        ("push cabang lain",
         {**_konteks_skenario("push", "refs/heads/cabang-fitur"),
          # Nama cabang push bebas asal bukan main (issue #2714):
          # kondisi ref == refs/heads/develop tak boleh dinilai
          # mati hanya karena sampelnya cabang-fitur.
          "github.ref": _NilaiBebas(("refs/heads/main",)),
          "github.ref_name": _NilaiBebas(("main",)),
          "github.head_ref": "", "github.base_ref": ""}, False),
        ("push main",
         _konteks_skenario("push", "refs/heads/main"), True),
    ]
    # Pemicu PR-target/reusable yang ditambahkan ke build.yml ikut
    # dinilai: kondisi kini (bukan-PR + ref main) BENAR pada
    # pull_request_target karena ref-nya main (issue #2522).
    for nama_pemicu in _SKENARIO_PR:
        if nama_pemicu == "pull_request":
            continue
        if pemicu and nama_pemicu in pemicu:
            for konteks in _skenario_pemicu(nama_pemicu):
                skenario.append((nama_pemicu, konteks, False))
    masalah = []
    for nama, konteks, mau in skenario:
        varian = _varian_pr(konteks) if mau is False else [konteks]
        dapat = (False if all(
            _nilai_kondisi(kondisi, v) is False for v in varian)
            else _nilai_kondisi(kondisi, konteks)
            if mau else True)
        if dapat is not mau:
            masalah.append(
                f"build.yml: job publish pada skenario {nama} bernilai "
                f"{dapat!r}, wajib {mau!r} — token tulis tak boleh "
                "beredar di run PR/cabang lain (issue #2522)")
    return masalah


def _uji_gerbang_workflow() -> list:
    """Self-test matriks gerbang workflow (issue #2521): evaluator
    kondisi + pindai secret atas workflow sintetik dua arah."""
    gagal = []

    def harap(nama, dapat, mau):
        if dapat != mau:
            gagal.append(f"{nama}: dapat {dapat!r}, harap {mau!r}")

    pr = _SKENARIO_PR["pull_request"]
    for kondisi, mau in (
            ("github.event_name != 'pull_request'", False),
            ("github.event_name != 'pull_request' || true", True),
            ("github.event_name == 'pull_request' || "
             "github.ref == 'refs/heads/main'", True),
            ("github.event_name == 'push'", False),
            ("env.HAS_KEYSTORE == 'true' && "
             "github.event_name != 'pull_request'", False),
            ("env.HAS_KEYSTORE == 'true'", None),
            ("always() && github.event_name != 'pull_request'", False),
            ("!contains(github.ref, 'pull')", False),
            ("github['event_name'] != 'pull_request'", False),
            (None, True), (False, False), ("false", True),
            ("${{ false }}", False), ("'false'", True)):
        harap(f"kondisi {kondisi!r}", _nilai_kondisi(kondisi, pr), mau)

    def wf(pemicu, langkah, job_extra=None, wf_extra=None):
        job = {"steps": [langkah]}
        job.update(job_extra or {})
        data = {"on": pemicu, "jobs": {"j": job}}
        data.update(wf_extra or {})
        return _masalah_secret_workflow("uji.yml", data)

    langkah_secret = {"name": "s", "env": {"KS": "${{ secrets.KEYSTORE_BASE64 }}"}}
    harap("PR tanpa gerbang", bool(wf("pull_request", langkah_secret)), True)
    harap("PR bergerbang", bool(wf("pull_request", {
        **langkah_secret, "if": "github.event_name != 'pull_request'"})), False)
    harap("PR gerbang || true", bool(wf("pull_request", {
        **langkah_secret,
        "if": "github.event_name != 'pull_request' || true"})), True)
    harap("push saja tanpa gerbang",
          bool(wf("push", langkah_secret)), False)
    harap("PR-target tanpa gerbang",
          bool(wf("pull_request_target", langkah_secret)), True)
    harap("reusable tanpa gerbang",
          bool(wf("workflow_call", langkah_secret)), True)
    # workflow_run/workflow_call bukan pull_request (issue #2786):
    # gerbang bukan-PR BENAR pada event nyata keduanya, jadi
    # langkah secret bergerbang itu wajib tertangkap; gerbang
    # push+main yang terbukti mati di semua skenario pemanggil
    # tetap sah.
    for pemicu in ("workflow_run", "workflow_call"):
        harap(f"{pemicu} gerbang bukan-PR saja", bool(wf(pemicu, {
            **langkah_secret,
            "if": "github.event_name != 'pull_request'"})), True)
        harap(f"{pemicu} gerbang bukan-PR + ref main", bool(wf(
            pemicu, {**langkah_secret,
                     "if": "github.event_name != 'pull_request' && "
                           "github.ref == 'refs/heads/main'"})), True)
        harap(f"{pemicu} gerbang push main", bool(wf(pemicu, {
            **langkah_secret,
            "if": "github.event_name == 'push' && "
                  "github.ref == 'refs/heads/main'"})), False)
    harap("workflow_run gerbang push", bool(wf("workflow_run", {
        **langkah_secret,
        "if": "github.event_name == 'push'"})), False)
    # Pemanggil push cabang pada reusable: gerbang push polos
    # benar di sana, jadi tak terbukti mati.
    harap("reusable gerbang push polos", bool(wf("workflow_call", {
        **langkah_secret,
        "if": "github.event_name == 'push'"})), True)
    # Trigger konteks-dasar tetangga (issue #3068).
    for pemicu in ("release", "delete", "label", "milestone",
                   "project", "project_card", "project_column",
                   "branch_protection_rule"):
        harap(f"{pemicu} tanpa gerbang",
              bool(wf(pemicu, langkah_secret)), True)
        harap(f"{pemicu} gerbang push",
              bool(wf(pemicu, {**langkah_secret,
                      "if": "github.event_name == 'push'"})), False)
    harap("reusable gerbang target", bool(wf("workflow_call", {
        **langkah_secret,
        "if": "github.event_name == 'pull_request_target'"})), True)
    harap("reusable gerbang komentar", bool(wf("workflow_call", {
        **langkah_secret,
        "if": "github.event_name == 'issue_comment'"})), True)
    # Pemanggil konteks-dasar tetangga (issue #2848): gerbang
    # event tetangga + ref main di dalam reusable hidup pada
    # pemanggil bertrigger itu, jadi wajib tertangkap; kontrol
    # push+main di atas tetap sah.
    for ev in ("issues", "discussion", "discussion_comment",
               "fork", "watch", "pull_request_review",
               "pull_request_review_comment"):
        harap(f"reusable gerbang pemanggil {ev}", bool(wf(
            "workflow_call", {**langkah_secret,
                              "if": f"github.event_name == '{ev}' && "
                                    "github.ref == "
                                    "'refs/heads/main'"})), True)
    harap("reusable gerbang pemanggil merge_group", bool(wf(
        "workflow_call", {**langkah_secret,
                          "if": "github.event_name == "
                                "'merge_group' && "
                                "startsWith(github.ref, "
                                "'refs/heads/gh-readonly-queue/"
                                "main/')"})), True)
    for pemicu in ("pull_request_review",
                   "pull_request_review_comment", "issue_comment",
                   "issues", "discussion", "discussion_comment",
                   "fork", "watch", "merge_group",
                   # Trigger konteks-dasar lain (issue #3023).
                   "check_suite", "check_run", "repository_dispatch",
                   "create", "deployment", "deployment_status",
                   "status", "page_build", "gollum", "public",
                   "registry_package"):
        harap(f"{pemicu} tanpa gerbang",
              bool(wf(pemicu, langkah_secret)), True)
        harap(f"{pemicu} gerbang push", bool(wf(pemicu, {
            **langkah_secret,
            "if": "github.event_name == 'push'"})), False)
        # Gerbang bukan-PR saja tak cukup: langkahnya tetap jalan
        # pada event tetangga ini yang membawa secret.
        harap(f"{pemicu} gerbang bukan-PR saja", bool(wf(pemicu, {
            **langkah_secret,
            "if": "github.event_name != 'pull_request'"})), True)
    harap("review gerbang branch bebas", bool(wf(
        "pull_request_review", {**langkah_secret,
                                "if": "github.head_ref == 'fitur-x'"})),
        True)
    for nama_secret in ("SIGNING_KEYSTORE", "RELEASE_KEY_PASSWORD",
                        "MY_PRIVATE_KEY", "PASSPHRASE", "RELEASE_B64",
                        "P12_BASE64", "JKS_FILE", "DEPLOY_CRED",
                        "ALIAS", "NAMA_POLOS"):
        harap(f"nama {nama_secret}", bool(wf("pull_request", {
            "name": "s", "run": "echo ${{ secrets." + nama_secret + " }}"})), True)
    for run in ("echo ${{ toJSON(secrets) }}",
                "echo ${{ secrets.* }}",
                "echo ${{ secrets. * }}",
                "echo ${{ Secrets.* }}",
                "echo ${{ secrets[format('KEYSTORE_{0}', 'BASE64')] }}"):
        harap(f"dinamis {run}", bool(wf(
            "pull_request", {"name": "s", "run": run})), True)
    for run in ("echo ${{ Secrets.KEYSTORE_BASE64 }}",
                "echo ${{ SECRETS.KEYSTORE_BASE64 }}",
                "echo ${{ toJSON(SECRETS) }}",
                "echo ${{ Secrets['KEYSTORE_BASE64'] }}"):
        harap(f"huruf konteks {run}", bool(wf(
            "pull_request", {"name": "s", "run": run})), True)
    harap("token huruf campur", bool(wf("pull_request", {
        "name": "s", "env": {"T": "${{ Secrets.GITHUB_TOKEN }}"}})), False)
    harap("boolean huruf campur", bool(wf("pull_request", {
        "name": "s",
        "env": {"HAS": "${{ Secrets.KEYSTORE_BASE64 != '' }}"}})), False)
    harap("boolean murni", bool(wf("pull_request", {
        "name": "s", "env": {"HAS": "${{ secrets.KEYSTORE_BASE64 != '' }}"}})), False)
    harap("boolean + nilai", bool(wf("pull_request", {
        "name": "s", "env": {"HAS": "${{ secrets.KEYSTORE_BASE64 != '' }}"
                                     "${{ secrets.KEYSTORE_BASE64 }}"}})), True)
    harap("GITHUB_TOKEN saja", bool(wf("pull_request", {
        "name": "s", "env": {"T": "${{ secrets.GITHUB_TOKEN }}"}})), False)
    harap("secrets inherit", bool(wf(
        "pull_request", {"name": "s", "run": "true"},
        job_extra={"uses": "./.github/workflows/x.yml",
                   "secrets": "inherit"})), True)
    harap("outputs secret", bool(wf(
        "pull_request", {"name": "s", "run": "true"},
        job_extra={"outputs": {"x": "${{ secrets.KEY_PASSWORD }}"}})), True)
    harap("env workflow secret", bool(wf(
        "pull_request", {"name": "s", "run": "true"},
        wf_extra={"env": {"KS": "${{ secrets.KEYSTORE_BASE64 }}"}})), True)
    harap("job bergerbang", bool(wf(
        "pull_request", langkah_secret,
        job_extra={"if": "github.event_name == 'push'"})), False)
    harap("akses kurung siku", bool(wf("pull_request", {
        "name": "s", "run": "echo ${{ secrets['KEYSTORE_BASE64'] }}"})), True)
    for kondisi in ("github.head_ref == 'main'",
                    "github.base_ref != 'main'",
                    "github.head_ref == 'main' && "
                    "github.base_ref == 'main'"):
        harap(f"gerbang branch PR {kondisi}", bool(wf(
            "pull_request", {**langkah_secret, "if": kondisi})), True)
    harap("gerbang branch PR-target", bool(wf(
        "pull_request_target",
        {**langkah_secret, "if": "github.head_ref == 'main'"})), True)
    for kondisi in ("github.head_ref == 'fitur-x'",
                    "startsWith(github.head_ref, 'fitur-')",
                    "contains(github.head_ref, 'xyz')",
                    "github.base_ref == 'develop'",
                    "github.head_ref < 'b'",
                    "github.event_name == 'pull_request' && "
                    "github.head_ref == 'fitur-x'",
                    "github.head_ref != 'fitur-x'"):
        harap(f"gerbang branch bebas {kondisi}", bool(wf(
            "pull_request", {**langkah_secret, "if": kondisi})), True)
    harap("gerbang branch + event push", bool(wf(
        "pull_request", {**langkah_secret,
                         "if": "github.event_name == 'push' && "
                               "github.head_ref == 'fitur-x'"})), False)
    for kondisi in ("github.event_name != 'pull_request' && "
                    "github.ref == 'refs/heads/main' || "
                    "github.head_ref == 'fitur-x'",
                    "github.ref == 'refs/heads/main' || "
                    "github.ref == 'refs/heads/develop'"):
        harap(f"publish branch bebas {kondisi}",
              bool(_masalah_gerbang_publish({"if": kondisi})), True)
    harap("gerbang target di PR", bool(wf("pull_request", {
        **langkah_secret,
        "if": "github.event_name != 'pull_request_target'"})), True)
    harap("gerbang ref heads di PR", bool(wf("pull_request", {
        **langkah_secret,
        "if": "startsWith(github.ref, 'refs/heads/')"})), False)
    harap("gerbang ref heads di PR-target", bool(wf(
        "pull_request_target", {
            **langkah_secret,
            "if": "startsWith(github.ref, 'refs/heads/')"})), True)
    # ref/ref_name cabang dasar simbolik (issue #2787): gerbang
    # cabang lain pada target/review/merge_group dan nomor PR
    # lain pada pull_request tak terbukti mati; bentuk yang
    # mustahil (tag pada target, heads pada PR) tetap terbukti
    # mati, dan filter branches: literal mempersempit base.
    for pemicu, kondisi in (
            ("pull_request_target",
             "github.ref == 'refs/heads/develop'"),
            ("pull_request_target", "github.ref_name == 'develop'"),
            ("pull_request_review",
             "github.ref == 'refs/heads/develop'"),
            ("pull_request_review_comment",
             "github.ref_name == 'develop'"),
            ("merge_group",
             "startsWith(github.ref, "
             "'refs/heads/gh-readonly-queue/develop/')"),
            ("merge_group",
             "github.ref_name == "
             "'gh-readonly-queue/develop/pr-1-abc'"),
            ("pull_request", "github.ref == 'refs/pull/2/merge'"),
            ("pull_request", "github.ref_name == '2/merge'")):
        harap(f"gerbang ref bebas {pemicu} {kondisi}",
              bool(wf(pemicu, {**langkah_secret, "if": kondisi})),
              True)
    for pemicu, kondisi in (
            ("pull_request_target",
             "startsWith(github.ref, 'refs/tags/')"),
            ("pull_request_target",
             "github.ref == 'refs/tags/v1'"),
            ("pull_request_target", "github.ref_name == ''"),
            ("pull_request",
             "startsWith(github.ref, 'refs/heads/')"),
            ("merge_group",
             "startsWith(github.ref, 'refs/tags/')"),
            ("pull_request_target",
             "github.event_name == 'push' && "
             "github.ref == 'refs/heads/develop'")):
        harap(f"gerbang ref mustahil {pemicu} {kondisi}",
              bool(wf(pemicu, {**langkah_secret, "if": kondisi})),
              False)
    harap("filter branches main gerbang develop", bool(wf(
        {"pull_request_target": {"branches": ["main"]}},
        {**langkah_secret,
         "if": "github.ref == 'refs/heads/develop'"})), False)
    harap("filter branches main gerbang main", bool(wf(
        {"pull_request_target": {"branches": ["main"]}},
        {**langkah_secret,
         "if": "github.ref == 'refs/heads/main'"})), True)
    harap("filter branches glob gerbang develop", bool(wf(
        {"pull_request_target": {"branches": ["main", "dev*"]}},
        {**langkah_secret,
         "if": "github.ref == 'refs/heads/develop'"})), True)
    harap("filter branches-ignore gerbang develop", bool(wf(
        {"pull_request_target":
         {"branches-ignore": ["develop"]}},
        {**langkah_secret,
         "if": "github.ref == 'refs/heads/develop'"})), False)
    # Pola +/escape pada filter adalah glob GitHub, bukan literal
    # (issue #2847): main+ cocok dengan main dan develo\p cocok
    # dengan develop, jadi gerbang ref yang sama tak terbukti mati.
    for pola, cabang in (("main+", "main"),
                         ("develop+", "develop"),
                         ("develo\\p", "develop")):
        harap(f"filter branches pola {pola}", bool(wf(
            {"pull_request_target": {"branches": [pola]}},
            {**langkah_secret,
             "if": f"github.ref == 'refs/heads/{cabang}'"})), True)
    harap("env job secret", bool(wf(
        "pull_request", {"name": "s", "run": "true"},
        job_extra={"env": {"K": "${{ secrets.KEY_PASSWORD }}"}})), True)
    harap("with reusable secret", bool(wf(
        "pull_request", {"name": "s", "run": "true"},
        job_extra={"uses": "./x.yml",
                   "with": {"k": "${{ secrets.SIGNING_KEY }}"}})), True)
    harap("pemetaan secrets reusable", bool(wf(
        "pull_request", {"name": "s", "run": "true"},
        job_extra={"uses": "./x.yml",
                   "secrets": {"k": "${{ secrets.KEY_ALIAS }}"}})), True)
    # Gerbang publish (issue #2522): matriks kondisi dua arah.
    for kondisi, sah in (
            ("github.event_name != 'pull_request' && "
             "github.ref == 'refs/heads/main'", True),
            ("github.event_name == 'pull_request' || "
             "github.ref == 'refs/heads/main'", False),
            ("github.event_name != 'pull_request' || "
             "github.ref == 'refs/heads/main'", False),
            ("github.event_name != 'pull_request'", False),
            ("github.ref == 'refs/heads/main'", True),
            ("github.event_name == 'push' && "
             "github.ref == 'refs/heads/main'", True),
            ("false", False), (None, False)):
        harap(f"publish {kondisi!r}",
              not _masalah_gerbang_publish({"if": kondisi}), sah)
    harap("publish hilang", bool(_masalah_gerbang_publish({})), True)
    # tool_syntax tetangga (issue #2726): daftar shell generik dan
    # run composite action dinilai panjangnya.
    import tempfile as _tempfile
    from pathlib import Path as _Path
    with _tempfile.TemporaryDirectory() as _tmp:
        akar_uji = _Path(_tmp)
        (akar_uji / "scripts").mkdir()
        (akar_uji / "tools").mkdir()
        (akar_uji / "scripts" / "baru.sh").write_text("true\n")
        (akar_uji / "tools" / "lain.sh").write_text("true\n")
        harap("daftar shell generik", _daftar_skrip_shell(akar_uji),
              ["scripts/baru.sh", "tools/lain.sh"])
    harap("run composite panjang", bool(_masalah_nilai_panjang(
        "action.yml",
        {"runs": {"using": "composite",
                  "steps": [{"run": "x" * 20001}]}})), True)
    harap("run composite pendek", bool(_masalah_nilai_panjang(
        "action.yml",
        {"runs": {"using": "composite",
                  "steps": [{"run": "true"}]}})), False)
    # Nilai non-run + rujukan lokal (issue #2792): batas ekspresi
    # berlaku untuk field mana pun dan local action di path mana
    # pun yang dirujuk uses:.
    _panjang = "x" * 20001
    for nama_field, data_field in (
            ("if", {"jobs": {"j": {"if": _panjang}}}),
            ("env", {"env": {"A": _panjang}}),
            ("with", {"jobs": {"j": {"steps": [
                {"uses": "a/b@v1", "with": {"x": _panjang}}]}}}),
            ("name", {"name": _panjang}),
            ("concurrency", {"concurrency": {"group": _panjang}}),
            ("outputs", {"jobs": {"j": {
                "outputs": {"x": _panjang}}}}),
            ("matriks", {"jobs": {"j": {"strategy": {
                "matrix": {"x": [_panjang]}}}}}),
            ("kunci", {_panjang: "x"}),
            ("emoji utf16", {"name": "\U0001F600" * 11000})):
        harap(f"nilai panjang {nama_field}",
              bool(_masalah_nilai_panjang("w.yml", data_field)),
              True)
    harap("nilai tepat ambang", bool(_masalah_nilai_panjang(
        "w.yml", {"name": "x" * 20000})), False)
    with _tempfile.TemporaryDirectory() as _tmp:
        akar_uji = _Path(_tmp)
        (akar_uji / "tools" / "aksi").mkdir(parents=True)
        (akar_uji / "tools" / "aksi" / "action.yaml").write_text(
            "runs:\n  using: composite\n  steps: []\n")
        (akar_uji / ".github" / "actions" / "foo" / "bar").mkdir(
            parents=True)
        (akar_uji / ".github" / "actions" / "foo" / "bar"
         / "action.yml").write_text(
            "runs:\n  using: composite\n  steps: []\n")
        harap("rujukan lokal tools",
              _aksi_lokal_dirujuk({"jobs": {"j": {"steps": [
                  {"uses": "./tools/aksi"}]}}}),
              ["./tools/aksi"])
        harap("berkas lokal tools",
              str(_berkas_rujukan_lokal(
                  akar_uji, ".github/workflows/w.yml",
                  "./tools/aksi").relative_to(akar_uji)),
              "tools/aksi/action.yaml")
        harap("berkas lokal bersarang",
              str(_berkas_rujukan_lokal(
                  akar_uji, ".github/workflows/w.yml",
                  "./.github/actions/foo/bar").relative_to(
                      akar_uji)),
              ".github/actions/foo/bar/action.yml")
        harap("berkas lokal hilang",
              _berkas_rujukan_lokal(
                  akar_uji, ".github/workflows/w.yml",
                  "./tools/tidak-ada"), None)
    harap("publish PR-target ditambah", bool(_masalah_gerbang_publish(
        {"if": "github.event_name != 'pull_request' && "
               "github.ref == 'refs/heads/main'"},
        {"push", "pull_request", "pull_request_target"})), True)
    # Publish dengan pemicu workflow_run/workflow_call ditambah
    # (issue #2786): kondisi kini benar pada keduanya (bukan PR,
    # ref main pada workflow_run/pemanggil komentar), jadi wajib
    # tertangkap; kondisi push+main tetap sah walau pemicu itu ada.
    for pemicu in ("workflow_run", "workflow_call"):
        harap(f"publish {pemicu} ditambah",
              bool(_masalah_gerbang_publish(
                  {"if": "github.event_name != 'pull_request' && "
                         "github.ref == 'refs/heads/main'"},
                  {"push", "pull_request", pemicu})), True)
        harap(f"publish push-main {pemicu} ditambah",
              bool(_masalah_gerbang_publish(
                  {"if": "github.event_name == 'push' && "
                         "github.ref == 'refs/heads/main'"},
                  {"push", "pull_request", pemicu})), False)
    # Publish lewat pemanggil issues (issue #2848): cabang
    # issues+main hidup pada reusable yang dipanggil workflow
    # issues, jadi kondisi itu tak sah walau push+main sah.
    harap("publish reusable pemanggil issues", bool(
        _masalah_gerbang_publish(
            {"if": "github.event_name == 'push' && "
                   "github.ref == 'refs/heads/main' || "
                   "github.event_name == 'issues' && "
                   "github.ref == 'refs/heads/main'"},
            {"push", "pull_request", "workflow_call"})), True)
    # Netralisasi langkah gerbang (issue #2523): matriks dua arah
    # atas _run_nyata/_kondisi_mati dengan perintah gerbang contoh.
    perintah = "python3 scripts/check_repo.py"

    def run_nyata(run, langkah_extra=None, job_extra=None):
        langkah = {"name": "g", "run": run}
        langkah.update(langkah_extra or {})
        job = {"steps": [langkah]}
        job.update(job_extra or {})
        return perintah in _run_nyata({"jobs": {"j": job}})

    for nama, run, hidup in (
            ("polos", perintah, True),
            ("|| true", perintah + " || true", False),
            ("|| echo", perintah + " || echo gagal", False),
            ("|| :", perintah + " || :", False),
            ("|| fallback", perintah + " || ls", False),
            ("|| exit 1", perintah + " || exit 1", True),
            ("|| false", perintah + " || false", True),
            ("negasi", "! " + perintah, False),
            ("set +e", "set +e\n" + perintah, False),
            ("set +e lalu -e", "set +e\nset -e\n" + perintah, True),
            ("true && exit 0", "true && exit 0\n" + perintah, False),
            ("exit 0 polos", "exit 0\n" + perintah, False),
            ("exec true", "exec true\n" + perintah, False),
            ("if false", "if false; then\n" + perintah + "\nfi", False),
            ("if ! true", "if ! true; then\n" + perintah + "\nfi", False),
            ("heredoc cat", "cat <<'EOF'\n" + perintah + "\nEOF", False),
            ("heredoc python", "python3 - <<'PY'\n" + perintah + "\nPY", True),
            ("fungsi disebut echo",
             "gerbang() {\n" + perintah + "\n}\necho gerbang", False),
            ("fungsi disebut komentar",
             "gerbang() {\n" + perintah + "\n}\n# gerbang", False),
            ("fungsi dipanggil",
             "gerbang() {\n" + perintah + "\n}\ngerbang", True),
            ("echo perintah", "echo " + perintah, False),
            ("if true exit", "if true; then\n  exit 0\nfi\n" + perintah, False),
            ("latar", perintah + " &", False),
            ("while titik dua", "while :; do\n" + perintah + "\ndone", True),
            # Varian tetangga penelan kegagalan (issue #2602).
            ("&& echo lalu baris lain",
             perintah + " && echo ok\necho done", False),
            ("&& echo terakhir", perintah + " && echo ok", True),
            ("echo && perintah", "echo ok && " + perintah + "\necho done",
             True),
            ("kondisi if", "if " + perintah + "; then echo ok; fi", False),
            ("kondisi while", "while " + perintah + "; do break; done",
             False),
            ("kondisi until", "until " + perintah + "; do break; done",
             False),
            ("latar wait", perintah + " & wait", False),
            ("set +eu", "set +eu\n" + perintah, False),
            ("set +euo pipefail", "set +euo pipefail\n" + perintah, False),
            ("set +o errexit", "set +o errexit\n" + perintah, False),
            ("trap exit 0 ERR", "trap 'exit 0' ERR\n" + perintah, False),
            ("trap dilepas",
             "trap 'exit 0' ERR\ntrap - ERR\n" + perintah, True),
            ("fungsi cabang mati",
             "gerbang() {\n" + perintah + "\n}\nif false; then gerbang; fi",
             False),
            ("fungsi sesudah exit",
             "gerbang() {\n" + perintah + "\n}\nexit 0\ngerbang", False),
            ("fungsi kondisi if",
             "gerbang() {\n" + perintah + "\n}\n"
             "if gerbang; then echo ok; fi", False),
            ("heredoc delimiter strip",
             "cat <<'EOF-1'\n" + perintah + "\nEOF-1", False),
            ("pipa tanpa pipefail",
             "set +o pipefail\n" + perintah + " | tee log", False),
            ("case", "case x in\ny) " + perintah + ";;\nesac", False),
            ("exit sebaris sebelum", "exit 0; " + perintah, False),
            # Varian tetangga bukti palsu (issue #2652).
            ("bash -c penelan", "bash -c '" + perintah + " || true'",
             False),
            ("bash -c polos", "bash -c '" + perintah + "'", True),
            ("eval penelan", 'eval "' + perintah + ' || true"', False),
            ("eval polos", 'eval "' + perintah + '"', True),
            ("local substitution", "local x=$(" + perintah + ")", False),
            ("declare substitution",
             "declare x=$(" + perintah + ")", False),
            ("export substitution", "export x=$(" + perintah + ")",
             False),
            ("readonly substitution",
             "readonly x=$(" + perintah + ")", False),
            ("trap ERR EXIT", "trap 'exit 0' ERR EXIT\n" + perintah,
             False),
            ("trap EXIT saja", "trap 'rm -f x' EXIT\n" + perintah,
             True),
            ("assignment needle",
             'x="python3 scripts/check_verification_keys.py"', False),
            ("assignment lalu perintah",
             'x="1" ' + perintah, True),
            # Tetangga bukti palsu (issue #2716).
            ("bash -ec penelan", "bash -ec '" + perintah + " || true'",
             False),
            ("bash -o pipefail -c penelan",
             "bash -o pipefail -c '" + perintah + " || true'", False),
            ("env bash -c penelan",
             "env bash -c '" + perintah + " || true'", False),
            ("bash -ec polos", "bash -ec '" + perintah + "'", True),
            ("command echo", "command echo " + perintah, False),
            ("builtin echo", "builtin echo " + perintah, False),
            ("/bin/echo", "/bin/echo " + perintah, False),
            ("true argumen", "true " + perintah, False),
            ("titik dua argumen", ": " + perintah, False),
            ("xargs echo", "xargs echo " + perintah + " </dev/null",
             False),
            ("python -c print",
             'python3 -c "print(\'' + perintah + '\')"', False),
            ("env perintah", "env FOO=1 " + perintah, True),
            ("command perintah", "command " + perintah, True),
            ("trap err kecil", "trap 'exit 0' err\n" + perintah,
             False),
            ("trap err dilepas",
             "trap 'exit 0' err\ntrap - err\n" + perintah, True),
            # Komentar/heredoc-print bukan bukti (issue #3011).
            ("komentar penuh", "# " + perintah + "\ntrue", False),
            ("komentar ekor assignment",
             "x=1 # " + perintah + "\necho ok", False),
            ("komentar ekor perintah lain",
             "ls # " + perintah, False),
            ("heredoc python print",
             "python3 <<'EOF'\nprint('" + perintah + "')\nEOF", False),
            ("heredoc python assignment",
             "python3 <<'EOF'\nx = '" + perintah + "'\nEOF", False),
            ("heredoc node console.log",
             "node <<'EOF'\nconsole.log('" + perintah + "')\nEOF",
             False),
            ("fungsi local sebaris dipanggil",
             "gerbang() { local x=$(" + perintah + "); }\ngerbang",
             False),
            ("pagar dalam kutip tetap kode",
             "jq -r 'test(\"#\")' x && " + perintah, True)):
        harap("run " + nama, run_nyata(run), hidup)
    harap("coe langkah", run_nyata(
        perintah, {"continue-on-error": True}), False)
    harap("coe langkah false", run_nyata(
        perintah, {"continue-on-error": False}), True)
    harap("coe job", run_nyata(
        perintah, job_extra={"continue-on-error": True}), False)
    harap("coe ekspresi", run_nyata(
        perintah, {"continue-on-error": "${{ true }}"}), False)
    for coe in ("false", "0", ""):
        harap(f"coe string {coe!r}", run_nyata(
            perintah, {"continue-on-error": coe}), False)
    harap("if string false secret", bool(wf(
        "pull_request", {**langkah_secret, "if": "false"})), True)
    harap("if boolean false secret", bool(wf(
        "pull_request", {**langkah_secret, "if": False})), False)
    for kondisi, mati in (
            ("false", False), (False, True),
            ("${{ false || false }}", True),
            ("${{ !true || false }}", True), ("1 == 2", True),
            ("github.event_name == 'never'", True),
            ("success() && false", True),
            ("github.event_name == 'push'", False),
            ("github.event_name == 'workflow_run'", False),
            ("env.X == 'true'", False), (None, False)):
        harap(f"mati {kondisi!r}", _kondisi_mati(kondisi), mati)
    # Mati terhadap trigger workflow-nya sendiri (issue #3035).
    wf_build = {"on": {"push": None, "pull_request": None,
                       "workflow_dispatch": None}, "jobs": {}}
    wf_audit = {"on": {"issues": None, "schedule": None}, "jobs": {}}
    for nama, kondisi, data_wf, mati in (
            ("publish schedule di build",
             "github.event_name == 'schedule'", wf_build, True),
            ("publish push di build",
             "github.event_name == 'push'", wf_build, False),
            ("publish bukan PR di build",
             "github.event_name != 'pull_request'", wf_build, False),
            ("audit push di audit-label",
             "github.event_name == 'push'", wf_audit, True),
            ("audit schedule di audit-label",
             "github.event_name == 'schedule'", wf_audit, False),
            ("ref tag di push bebas",
             "github.ref == 'refs/tags/v1'", wf_build, False),
            ("ref tag di audit-label",
             "github.ref == 'refs/tags/v1'", wf_audit, True),
            ("reusable schedule warisan",
             "github.event_name == 'schedule'",
             {"on": {"workflow_call": None}, "jobs": {}}, False),
            ("env tak dikenal tetap hidup", "env.X == 'true'",
             wf_build, False)):
        harap("mati-trigger " + nama,
              _kondisi_mati(kondisi, data_wf), mati)
    harap("langkah mati-trigger bukan hidup", len(_langkah_hidup(
        {"on": {"push": None}, "jobs": {"j": {"steps": [
            {"name": "a", "if": "github.event_name == 'schedule'",
             "run": "true"},
            {"name": "b", "run": "true"}]}}})), 1)
    # Substring gerbang di komentar/echo/penugasan bukan kode
    # (issue #3010): matriks _shell_kode + invokasi publish.
    needle = 'select(.author_association == "OWNER")'
    for nama, teks, hidup in (
            ("komentar penuh", "# " + needle, False),
            ("komentar ekor", "true # " + needle, False),
            ("echo", "echo '" + needle + "'", False),
            ("printf", "printf '%s' '" + needle + "'", False),
            ("penugasan string", "X='" + needle + "'", False),
            ("export string", "export X='" + needle + "'", False),
            ("heredoc data", "cat <<'EOF'\n" + needle + "\nEOF", False),
            ("jq substitusi",
             "PERLU=$(printf '%s' \"$D\" | jq -r '" + needle + "')",
             True),
            ("jq kondisi", "if ! jq -r '" + needle + "' x; then exit 1; fi",
             True),
            ("pagar dalam kutip", "jq -r 'test(\"#\") | " + needle + "'",
             True),
            # Varian tetangga cetak/simpan (issue #3034).
            ("echo substitusi printf",
             "echo \"$(printf '%s' '" + needle + "')\"", False),
            ("cat herestring", "cat <<< '" + needle + "'", False),
            ("command echo", "command echo '" + needle + "'", False),
            ("env echo", "env X=1 echo '" + needle + "'", False),
            ("xargs echo", "xargs echo '" + needle + "' </dev/null",
             False),
            ("grep devnull", "grep -F '" + needle + "' /dev/null",
             False),
            ("jq string literal", "jq -n '\"" + needle + "\"'", False),
            ("jq arg data",
             "jq -n --arg x '" + needle + "' '$x'", False),
            ("heredoc python dict",
             "python3 <<'PY'\nx = {'k': '" + needle + "'}\nPY",
             False),
            ("case mati sebaris",
             "case x in y) jq '" + needle + "';; esac", False),
            ("case mati multiline",
             "case x in\n  y)\n    jq '" + needle + "'\n    ;;\nesac",
             False),
            ("komentar kutip escape", 'ls "a\\\\" # ' + needle, False),
            ("komentar ansi-c", "ls $'a\\'b' # " + needle, False),
            ("penugasan substitusi printf",
             "X=$(printf '%s' '" + needle + "')", False),
            ("jq herestring", "jq -r '" + needle + "' <<<\"$D\"",
             True),
            ("echo substitusi jq",
             "echo \"$(printf '%s' \"$D\" | jq -r '" + needle
             + "')\"", True),
            ("case cocok",
             "case x in x) jq '" + needle + "';; esac", True),
            ("grep berkas", "grep -F '" + needle + "' data.json",
             True)):
        harap("shell_kode " + nama, needle in _shell_kode(teks), hidup)
    harap("shell_kode panjang variabel",
          "${#GH_SHA}" in _shell_kode('[ "${#GH_SHA}" -eq 40 ]'), True)
    for nama, run, hidup in (
            ("bash polos", "bash scripts/publish-audit-rilis.sh", True),
            ("bash -e", "bash -e scripts/publish-audit-rilis.sh", True),
            ("langsung", "./scripts/publish-audit-rilis.sh", True),
            ("echo", "echo publish-audit-rilis.sh", False),
            ("komentar", "# bash scripts/publish-audit-rilis.sh", False),
            ("|| true",
             "bash scripts/publish-audit-rilis.sh || true", False),
            ("|| echo",
             "bash scripts/publish-audit-rilis.sh || echo gagal", False),
            ("penugasan", "X=scripts/publish-audit-rilis.sh", False),
            # Pembungkus sah (issue #3075).
            ("timeout", "timeout 600 bash scripts/"
             "publish-audit-rilis.sh", True),
            ("env", "env GH_SHA=x bash scripts/"
             "publish-audit-rilis.sh", True),
            ("source", "source scripts/publish-audit-rilis.sh", True),
            ("titik", ". scripts/publish-audit-rilis.sh", True),
            ("exec", "exec bash scripts/publish-audit-rilis.sh", True),
            ("nice", "nice bash scripts/publish-audit-rilis.sh", True),
            ("path workspace",
             'bash "$GITHUB_WORKSPACE/scripts/'
             'publish-audit-rilis.sh"', True),
            ("path absolut",
             "bash /home/runner/work/repo/scripts/"
             "publish-audit-rilis.sh", True),
            ("bash -c", "bash -c 'bash scripts/"
             "publish-audit-rilis.sh'", True),
            ("command", "command bash scripts/"
             "publish-audit-rilis.sh", True)):
        harap("publish " + nama, _invokasi_publish(run), hidup)
    # Dependabot mati diam-diam (issue #3016).
    def dep(**ubah):
        entri = {"package-ecosystem": "gradle", "directory": "/",
                 "schedule": {"interval": "weekly"},
                 "cooldown": {"default-days": 7}}
        entri.update(ubah)
        lain = {"package-ecosystem": "github-actions",
                "directory": "/", "schedule": {"interval": "weekly"},
                "cooldown": {"default-days": 7}}
        return {"version": 2, "updates": [entri, lain]}

    harap("dependabot sehat",
          bool(_masalah_dependabot("d.yml", dep())), False)
    for nama, data in (
            ("limit nol", dep(**{"open-pull-requests-limit": 0})),
            ("ignore bintang",
             dep(ignore=[{"dependency-name": "*"}])),
            ("ignore bintang ganda",
             dep(ignore=[{"dependency-name": "**"}])),
            ("ekosistem typo", dep(**{"package-ecosystem": "gradlee"})),
            ("direktori tak ada", dep(directory="/tidak-ada")),
            ("interval typo", dep(schedule={"interval": "wekly"})),
            ("allow sempit",
             dep(allow=[{"dependency-name": "junit"}])),
            ("updates kosong", {"version": 2, "updates": []}),
            ("versi salah", {"version": 1, "updates": dep()["updates"]})):
        harap("dependabot " + nama,
              bool(_masalah_dependabot("d.yml", data)), True)
    for nama, data in (
            ("insecure allow", dep(**{
                "insecure-external-code-execution": "allow"})),
            ("cooldown raksasa", dep(cooldown={"default-days": 3650})),
            ("cooldown patch raksasa", dep(cooldown={
                "default-days": 7, "semver-patch-days": 3650})),
            ("allow direct saja", dep(allow=[{
                "dependency-name": "*", "dependency-type": "direct"}])),
            ("allow patch saja", dep(allow=[{
                "dependency-name": "*",
                "update-types": ["version-update:semver-patch"]}])),
            ("directory tanpa manifest", dep(directory="/scripts")),
            ("cron tanpa cronjob",
             dep(schedule={"interval": "cron"})),
            ("day typo", dep(schedule={
                "interval": "weekly", "day": "funday"})),
            ("time typo", dep(schedule={
                "interval": "weekly", "time": "99:99"})),
            ("target-branch asing", dep(**{"target-branch": "xyz"})),
            ("registries tak ada", dep(registries=["tidak-ada"])),
            ("milestone asing", dep(milestone=99999))):
        harap("dependabot " + nama,
              bool(_masalah_dependabot("d.yml", data)), True)
    harap("dependabot allow luas sah", bool(_masalah_dependabot(
        "d.yml", dep(allow=[{"dependency-name": "*"}]))), False)
    harap("dependabot ignore spesifik sah", bool(_masalah_dependabot(
        "d.yml", dep(ignore=[{"dependency-name": "androidx.core",
                              "versions": [">= 1.20.0"]}]))), False)
    return gagal


def gerbang_workflow_self_test() -> Result:
    gagal = _uji_gerbang_workflow()
    return Result(
        "self-test gerbang workflow", not gagal, 0.0,
        "; ".join(gagal) if gagal else "Matriks gerbang workflow lolos.")


def _input_aksi(data: dict, awalan_uses: str) -> dict:
    """Input `with:` langkah uses:<awalan_uses> pertama yang hidup."""
    for langkah in _langkah_hidup(data):
        uses = langkah.get("uses")
        if isinstance(uses, str) and uses.startswith(awalan_uses):
            with_ = langkah.get("with")
            return with_ if isinstance(with_, dict) else {}
    return {}


def admin_consistency() -> Result:
    """Penjaga relevansi administrasi: pesan stale, pengecualian stale
    issue audit, path CODEOWNERS/labeler, angka toolchain, dan klaim
    paths-ignore CodeQL di AGENTS.md harus sinkron dengan sumber aslinya."""
    problems: list[str] = []
    try:
        stale_data = _yaml_workflow(".github/workflows/stale.yml")
        stale_in = _input_aksi(stale_data, "actions/stale")
        issue_days = str(stale_in.get("days-before-issue-stale", ""))
        pr_days = str(stale_in.get("days-before-pr-stale", ""))
        issue_msg = str(stale_in.get("stale-issue-message", ""))
        pr_msg = str(stale_in.get("stale-pr-message", ""))
        exempt_labels = str(stale_in.get("exempt-issue-labels", ""))
        exempt_pr_labels = str(stale_in.get("exempt-pr-labels", ""))
        # Fail-closed + tepat sasaran (issue #196): baris konfigurasi yang
        # hilang adalah masalah (dulu cek terlewat diam-diam), dan angka
        # hari dicari HANYA di dalam pesan stale-nya (dulu di seluruh teks
        # berkas sehingga bisa cocok di tempat tak terkait).
        if not issue_days:
            problems.append("stale.yml: baris days-before-issue-stale hilang")
        elif f"{issue_days} hari" not in issue_msg:
            problems.append(f"pesan stale issue tidak menyebut {issue_days} hari")
        if not pr_days:
            problems.append("stale.yml: baris days-before-pr-stale hilang")
        elif f"{pr_days} hari" not in pr_msg:
            problems.append(f"pesan stale PR tidak menyebut {pr_days} hari")
        # Pengecualian stale untuk issue audit (issue #1725): seluruh
        # issue audit berlabel `security`, dan perlindungan itu hanya
        # berlaku selama `security` tercantum di exempt-issue-labels —
        # tanpa cek ini, penghapusan diam-diam dari daftar membuat issue
        # audit tertutup otomatis sesudah 59 hari tanpa aktivitas, tanpa
        # ada yang sadar sampai terlambat. Fail-closed seperti cek hari
        # di atas: baris yang hilang adalah masalah. Sejak issue #1883
        # label `audit` adalah perlindungan kedua (tracking audit wajib
        # berlabel security + audit) dan ikut dikunci di sini.
        if not exempt_labels:
            problems.append("stale.yml: baris exempt-issue-labels hilang")
        elif "security" not in [x.strip() for x in exempt_labels.split(",")]:
            problems.append("stale.yml: exempt-issue-labels tak memuat 'security' — issue audit tak terlindung dari penutupan otomatis")
        elif "audit" not in [x.strip() for x in exempt_labels.split(",")]:
            problems.append("stale.yml: exempt-issue-labels tak memuat 'audit' — tracking audit kehilangan perlindungan stale keduanya (issue #1883)")
        # Sisi PR ikut dikunci (issue #1795): PR perbaikan keamanan
        # berlabel `security` (labeler memetakan berkas sensitif ke
        # label itu) sama rentannya — tanpa pengecualian ia tertutup
        # otomatis sesudah 35 hari tak aktif walau pekerjaannya belum
        # selesai, asimetris dengan sisi issue yang dijaga #1725.
        if not exempt_pr_labels:
            problems.append("stale.yml: baris exempt-pr-labels hilang")
        elif "security" not in [x.strip() for x in exempt_pr_labels.split(",")]:
            problems.append("stale.yml: exempt-pr-labels tak memuat 'security' — PR keamanan tak terlindung dari penutupan otomatis")
    except Exception as exc:
        problems.append(f"stale.yml tak terbaca: {exc}")
    try:
        # Labeler tak boleh mencabut label manual (issue #1988):
        # sync-labels: true membuat actions/labeler menghapus label
        # yang tak cocok konfigurasi path — termasuk `security` yang
        # dipasang manual pada PR keamanan docs-only — dan label itu
        # adalah satu-satunya pengecualian stale PR yang dijaga di
        # atas. Fail-closed: baris yang hilang adalah masalah, bukan
        # default aman yang diasumsikan.
        labeler_in = _input_aksi(
            _yaml_workflow(".github/workflows/labeler.yml"),
            "actions/labeler")
        sync_nilai = labeler_in.get("sync-labels")
        sync = "" if sync_nilai is None else str(sync_nilai).lower()
        if not sync:
            problems.append("labeler.yml: baris sync-labels hilang")
        elif sync != "false":
            problems.append("labeler.yml: sync-labels harus 'false' — nilai true mencabut label `security` manual dan membatalkan pengecualian stale PR (issue #1988)")
    except Exception as exc:
        problems.append(f"labeler.yml tak terbaca: {exc}")
    try:
        # Pelabel audit otomatis (issue #1989): pengecualian stale di
        # atas hanya melindungi issue audit yang BERLABEL security/
        # audit — satu issue yang luput dilabeli saat dibuat tertutup
        # otomatis sesudah 59 hari diam. Workflow audit-label.yml
        # menutup celah disiplin itu dengan melabeli sendiri setiap
        # issue audit dari sidik judul/isi, saat dibuat (issues.opened)
        # maupun lewat sapuan harian (schedule). Fail-closed: pemicu
        # atau sidik yang hilang adalah masalah, bukan default aman.
        audit_data = _yaml_workflow(".github/workflows/audit-label.yml")
        pemicu = _pemicu_workflow(audit_data)
        issues_pemicu = pemicu.get("issues")
        types_opened = (
            isinstance(issues_pemicu, dict)
            and "opened" in (issues_pemicu.get("types") or []))
        if not types_opened:
            problems.append("audit-label.yml: pemicu issues.opened hilang — issue audit baru tak terlabeli otomatis (issue #1989)")
        if "schedule" not in pemicu:
            problems.append("audit-label.yml: pemicu schedule hilang — issue audit lama tanpa label tak tersapu susulan (issue #1989)")
        # Sidik/penambah label hidup di kondisi `if ! ...; then
        # exit 1; fi` (kegagalannya ditangani eksplisit), jadi yang
        # dinilai kehadiran kode hidupnya, bukan bukti kegagalan
        # _run_nyata yang memang membuang kondisi (issue #2602).
        # Kode saja (issue #3010): substring yang dipindah ke
        # komentar/echo/penugasan string tak lagi terhitung —
        # filter penulis yang diganti select(true) + substring
        # aslinya di komentar dulu lolos gerbang ini.
        audit_run = "\n".join(
            _shell_kode(_shell_hidup(str(s.get("run", ""))))
            for s in _langkah_hidup(audit_data))
        if 'test("^\\\\[audit\\\\]")' not in audit_run or \
                'test("^audit[\\\\s\\\\-\\u2013\\u2014\\u2011\\\\/_:.]+putaran\\\\b")' not in audit_run:
            problems.append("audit-label.yml: sidik issue audit hilang — judul '[audit]' atau isi 'Audit Putaran' ternormalisasi wajib dikenali (issue #1989/#2969)")
        # Sidik teks bisa dipalsukan akun luar demi label
        # pengecualian stale (issue #2927): pelabelan wajib
        # penulis tepercaya, di kedua jalur pemicu.
        # Struktur filter dinilai persis (issue #2969): cek
        # substring per asosiasi lolos saat MEMBER dihapus atau
        # "or true" ditambahkan; select penulis wajib utuh dan
        # tanpa pelemahan or-true di mana pun pada run.
        if "{number, title, body, labels, author_association}" \
                not in audit_run or \
                'select(.author_association == "OWNER" or ' \
                '.author_association == "MEMBER" or ' \
                '.author_association == "COLLABORATOR")' \
                not in audit_run or "or true" in audit_run:
            problems.append("audit-label.yml: gerbang penulis tepercaya hilang/lemah — sidik audit bisa dipalsukan akun luar demi kebal stale (issue #2927/#2969)")
        if '--add-label "audit,security"' not in audit_run:
            problems.append("audit-label.yml: penambah label 'audit,security' hilang — issue audit tak terlindung dari stale (issue #1989)")
    except Exception as exc:  # bernama, bukan traceback (#2495)
        problems.append(f"audit-label.yml tak terbaca: {exc}")
    try:
        # Gerbang kunci PGP regenerasi (issue #1990): pemeriksaan manual
        # fingerprint saja bisa terlewat diam-diam, jadi workflow
        # update-deps-verification.yml wajib menjalankan
        # check_verification_keys.py sesudah regenerasi — tanpa langkah
        # itu, kunci penyerang dari upstream yang dibajak ikut tercatat
        # sebagai tepercaya dan CI tetap hijau. Fail-closed: langkah
        # yang hilang adalah masalah, bukan default aman.
        regen_data = _yaml_workflow(
            ".github/workflows/update-deps-verification.yml")
        if "workflow_dispatch" not in _pemicu_workflow(regen_data):
            problems.append(
                "update-deps-verification.yml: pemicu workflow_dispatch "
                "hilang (issue #2492)")
        regen_run = _run_nyata(regen_data)
        if "scripts/check_verification_keys.py" not in regen_run:
            problems.append("update-deps-verification.yml: langkah check_verification_keys.py hilang — kunci PGP baru tak lagi diperiksa terhadap daftar dikenal (issue #1990)")
    except Exception as exc:  # bernama, bukan traceback (#2495)
        problems.append(f"update-deps-verification.yml tak terbaca: {exc}")
    try:
        owners = (ROOT / ".github/CODEOWNERS").read_text(encoding="utf-8")
        if "assets/remote.html" in owners and "app/src/main/assets/remote.html" not in owners:
            problems.append("CODEOWNERS masih memakai path usang assets/remote.html")
        for lineno, line in enumerate(owners.splitlines(), start=1):
            s = line.strip()
            if not s or s.startswith("#"):
                continue
            path = s.split()[0].lstrip("/")
            if path in ("*", "*.jks", "keystore.b64"):
                continue
            if any(ch in path for ch in ("*", "?", "[")):
                prefix = path.split("*")[0].split("?")[0].split("[")[0].rstrip("/")
                if prefix and not (ROOT / prefix).exists():
                    problems.append(f"CODEOWNERS:{lineno} awalan tak ada: {prefix}")
            elif not (ROOT / path).exists():
                problems.append(f"CODEOWNERS:{lineno} path tak ada: {path}")
    except Exception as exc:  # bernama, bukan traceback (#2495)
        problems.append(f"CODEOWNERS tak terbaca: {exc}")
    try:
        import yaml as _yaml
        labeler = _yaml.safe_load((ROOT / ".github/labeler.yml").read_text(encoding="utf-8")) or {}

        def _paths(node, dalam_any=False):
            # Kumpulkan string path di bawah kunci any/all pada kedalaman
            # berapa pun (issue #486): struktur nyata labeler adalah
            # {nama-label: [{any: [path...]}]}, sedangkan penelusuran
            # lama hanya menuruni nilai dict yang kuncinya any/all di
            # tingkat yang sedang dilihat — dari dict teratas berkunci
            # nama label ia tidak pernah mencapai daftar path mana pun
            # (0 dari 43 path; cek mati total secara fail-open).
            if isinstance(node, str):
                if dalam_any:
                    yield node
            elif isinstance(node, list):
                for item in node:
                    yield from _paths(item, dalam_any)
            elif isinstance(node, dict):
                for key, val in node.items():
                    # Kunci glob sintaks changed-files (issue #494) ikut
                    # menandai wilayah path: tanpa ini, labeler yang
                    # bermigrasi ke {changed-files: [{any-glob-to-any-
                    # file: [...]}]} terkumpul 0 dan penjaga nol-path
                    # #486 menembak GAGAL palsu. Varian -all-files
                    # (issue #560) adalah dua dari empat varian glob
                    # resmi actions/labeler yang tertinggal dari daftar
                    # ini — kelas yang sama, lubang yang sama.
                    yield from _paths(
                        val,
                        dalam_any or key in (
                            "any", "all",
                            "any-glob-to-any-file", "all-glob-to-any-file",
                            "any-glob-to-all-files", "all-glob-to-all-files",
                        ),
                    )

        ditemukan = list(_paths(labeler))
        if labeler and not ditemukan:
            # Penjaga fail-open: labeler tak kosong tetapi nol path
            # terkumpul berarti penelusuran rusak, bukan repo sehat.
            problems.append("labeler: 0 path terkumpul dari labeler.yml tak kosong")
        for path in ditemukan:
            clean = str(path).split("*")[0].rstrip("/")
            if not clean or clean.startswith("#"):
                continue
            if not (ROOT / clean).exists():
                problems.append(f"labeler path tak ada: {path}")
    except Exception as exc:
        # YAML rusak adalah problem berkas, bukan kematian gerbang
        # (issue #562, diperluas #2495 ke seluruh admin_consistency):
        # ParserError/ValueError/ImportError dulu lolos keluar dan
        # menggugurkan seluruh lari check_repo dengan traceback
        # mentah sehingga cek-cek tak terkait tak pernah bervonis.
        problems.append(f"labeler.yml tak terbaca/ter-parse: {exc}")
    try:
        import re as _re
        agents = (ROOT / "AGENTS.md").read_text(encoding="utf-8")
        wrapper = (ROOT / "gradle/wrapper/gradle-wrapper.properties").read_text(encoding="utf-8")
        catalog = (ROOT / "gradle/libs.versions.toml").read_text(encoding="utf-8")
        app_build = (ROOT / "app/build.gradle.kts").read_text(encoding="utf-8")
        # Metadata verifikasi dependensi wajib XML sah (Refs #1767):
        # komentar kepala berkas ini disunting tangan saat aktivasi PGP
        # dan sempat memuat "--" di dalam komentar XML — XML menolaknya
        # dan Gradle gagal membaca metadata sama sekali (CI Build APK
        # run 47470286710 merah di langkah Lint). Parse ketat di sini
        # menangkap kelas itu lokal sebelum push.
        try:
            import xml.etree.ElementTree as _et
            _et.parse(ROOT / "gradle/verification-metadata.xml")
        except Exception as exc:
            problems.append(f"gradle/verification-metadata.xml tak ter-parse: {exc}")
        gradle_ver = _re.search(r"gradle-(\d+\.\d+\.\d+)-bin\.zip", wrapper)
        agp_ver = _re.search(r'^agp\s*=\s*"([^"]+)"', catalog, _re.M)
        # Fail-closed (issue #561): pola yang tak cocok sama sekali
        # adalah problem, bukan cek yang dilewati diam-diam — gerbang
        # `if ver and ...` lama membuat migrasi format sumber
        # (distribusi -all.zip, kutip tunggal TOML) mematikan cek
        # sinkron versi selamanya tanpa satu pun pesan, sejajar
        # perlakuan stale yang fail-closed sejak #196.
        # Konteks nama perkakas wajib (issue #588, pola yang sama
        # dengan konteks persen JaCoCo #214): substring versi polos
        # lolos oleh penyebutan insidental di mana saja dalam dokumen
        # (kedua string versi saat ini hanya muncul 1x, di kalimat
        # sejarah) — yang dibuktikan cek ini adalah pernyataan
        # toolchain-nya, jadi versi wajib menempel pada nama
        # perkakasnya ("Gradle X.Y.Z" / "AGP X.Y.Z").
        if gradle_ver is None:
            problems.append("pola versi Gradle tak ditemukan di gradle-wrapper.properties")
        elif not _re.search(r"Gradle\s+" + _re.escape(gradle_ver.group(1)) + r"\b", agents):
            problems.append(f"AGENTS.md tak menyebut Gradle {gradle_ver.group(1)}")
        if agp_ver is None:
            problems.append("pola versi AGP tak ditemukan di libs.versions.toml")
        elif not _re.search(r"AGP\s+" + _re.escape(agp_ver.group(1)) + r"\b", agents):
            problems.append(f"AGENTS.md tak menyebut AGP {agp_ver.group(1)}")
        # Angka SDK (issue #1108): keluarga angka terakhir yang belum
        # dijaga — mengubah targetSdk di build.gradle.kts dulu tak
        # membunyikan gerbang mana pun walau AGENTS.md menyebutnya di
        # banyak tempat dan keputusan perilaku bergantung padanya.
        # Yang ditegaskan adalah baris ringkasan kanonik di struktur
        # repo ("minSdk N / targetSdk N, compileSdk N") terhadap
        # build.gradle.kts, fail-closed seperti #561. Sebutan historis
        # di peta jalan (compileSdk 36, targetSdk 35, rencana 37)
        # sengaja TIDAK dipolisi: itu catatan perjalanan, bukan klaim
        # keadaan kini.
        sdk_src = {
            label: _re.search(label + r"\s*=\s*(\d+)", app_build)
            for label in ("minSdk", "targetSdk", "compileSdk")
        }
        for label, found in sdk_src.items():
            if found is None:
                problems.append(f"pola {label} tak ditemukan di app/build.gradle.kts")
        sdk_doc = _re.search(
            r"minSdk\s+(\d+)\s*/\s*targetSdk\s+(\d+),\s*compileSdk\s+(\d+)", agents
        )
        if sdk_doc is None:
            problems.append("baris ringkasan SDK tak ditemukan di AGENTS.md")
        elif all(found is not None for found in sdk_src.values()):
            doc_vals = dict(zip(("minSdk", "targetSdk", "compileSdk"), sdk_doc.groups()))
            for label, found in sdk_src.items():
                if doc_vals[label] != found.group(1):
                    problems.append(
                        f"AGENTS.md {label} {doc_vals[label]} tak sinkron dengan "
                        f"app/build.gradle.kts {found.group(1)}"
                    )
        jacoco = _re.search(r'minimum\s*=\s*"0\.(\d+)"', app_build)
        if jacoco is None:
            problems.append("pola ambang JaCoCo tak ditemukan di app/build.gradle.kts")
        if jacoco:
            # Bentuk umum (issue #196): persen desimal eksak, mis.
            # "0.085" -> "8,5" di dokumen Indonesia — berlaku untuk
            # ambang berapa pun, bukan hanya 0.085.
            digit = jacoco.group(1)
            skala = 10 ** len(digit)
            utuh, sisa = divmod(int(digit) * 100, skala)
            if sisa:
                pecahan_str = str(sisa).rjust(len(digit), "0").rstrip("0")
                expect = f"{utuh},{pecahan_str}"
            else:
                expect = f"{utuh}"
            # Konteks persen wajib (issue #214): angka bulat polos
            # ("10", "20", "50") cocok di mana-mana dalam dokumen
            # sehingga ceknya vakum — dokumen menulis ambang sebagai
            # "8,5%", jadi yang dicari bentuk ber-% nya.
            if expect + "%" not in agents:
                problems.append("AGENTS.md ambang JaCoCo tak sinkron dengan app/build.gradle.kts")
    except Exception as exc:  # bernama, bukan traceback (#2495)
        problems.append(f"cek toolchain tak terbaca: {exc}")
    try:
        # Klaim paths-ignore CodeQL di AGENTS.md terkunci (issue #1987):
        # AGENTS.md lama mengklaim "**.md" diabaikan CodeQL padahal
        # codeql.yml sejak #1909 hanya mengabaikan LICENSE/.gitignore —
        # editor yang menyelaraskan codeql.yml dengan klaim basi itu
        # membuka lagi macet gerbang rilis 50 menit (run #2391).
        # Fail-closed seperti cek toolchain: klaim atau daftar yang
        # hilang adalah masalah, dan kedua arah dibandingkan supaya
        # dokumen dan workflow tak bisa menyimpang diam-diam.
        import re as _re

        codeql = (ROOT / ".github/workflows/codeql.yml").read_text(encoding="utf-8")
        abaikan: set[str] = set()
        di_abaikan = False
        for baris in codeql.splitlines():
            s = baris.strip()
            if s.startswith("paths-ignore:"):
                di_abaikan = True
                continue
            if di_abaikan:
                cocok = _re.match(r'-\s*"([^"]+)"', s)
                if cocok:
                    abaikan.add(cocok.group(1))
                    continue
                if s and not s.startswith("-"):
                    di_abaikan = False
        agents_codeql = (ROOT / "AGENTS.md").read_text(encoding="utf-8")
        klaim = _re.search(
            r"\(([^)]*?)—\s*paths-ignore di codeql\.yml", agents_codeql
        )
        if not abaikan:
            problems.append("codeql.yml: tak ada entri paths-ignore yang terbaca")
        if klaim is None:
            problems.append("AGENTS.md: klaim paths-ignore CodeQL tak ditemukan")
        else:
            diklaim = set(_re.findall(r"`([^`]+)`", klaim.group(1)))
            for item in sorted(diklaim - abaikan):
                problems.append(
                    f"AGENTS.md mengklaim CodeQL mengabaikan {item} "
                    "padahal codeql.yml tidak (issue #1987)"
                )
            for item in sorted(abaikan - diklaim):
                problems.append(
                    f"codeql.yml mengabaikan {item} tetapi AGENTS.md "
                    "tak menyebutnya di klaim paths-ignore CodeQL"
                )
    except Exception as exc:  # bernama, bukan traceback (#2495)
        problems.append(f"cek klaim CodeQL tak terbaca: {exc}")
    try:
        # Pola penimpaan guard di verify.yml terkunci (issue #1793):
        # langkah penimpaan scripts/+tools/ dari base WAJIB berbentuk
        # rm + cp (direktori tujuan dihapus dulu) — bentuk cp -r di
        # atas checkout PR (overlay) membiarkan berkas BARU dari PR
        # di kedua direktori itu hidup di job verify. Regresi ke
        # bentuk overlay wajib menggagalkan gerbang ini.
        verify_data = _yaml_workflow(".github/workflows/verify.yml")
        # Pemicu + kehidupan langkah kunci (issue #2492): substring
        # perintah saja lolos walau langkahnya diberi if: false atau
        # pemicu pull_request_target dicabut — pelemahan itu lalu
        # berlaku untuk PR berikutnya sesudah merge.
        pemicu_verify = _pemicu_workflow(verify_data)
        if "pull_request_target" not in pemicu_verify:
            problems.append(
                "verify.yml: pemicu pull_request_target hilang — guard "
                "PR tak lagi memakai definisi dari base (issue #2492)")
        if "push" not in pemicu_verify:
            problems.append(
                "verify.yml: pemicu push hilang — guard tak jalan di "
                "main (issue #2492)")
        for langkah in _langkah_workflow(verify_data):
            run_langkah = str(langkah.get("run", ""))
            if "rm -rf scripts tools" in run_langkah and (
                    "pull_request_target" not in str(langkah.get("if", ""))):
                problems.append(
                    "verify.yml: langkah penimpaan guard tak bergerbang "
                    "pull_request_target (issue #2492)")
            if ("python3 scripts/check_changelog.py" in run_langkah
                    or "python3 scripts/check_repo.py" in run_langkah) \
                    and langkah.get("if") is not None:
                problems.append(
                    "verify.yml: langkah guard "
                    f"'{langkah.get('name', '?')}' punya if: — guard "
                    "wajib jalan tanpa pengecualian workflow (issue #2492)")
            if ("python3 scripts/check_changelog.py" in run_langkah
                    or "python3 scripts/check_repo.py" in run_langkah) \
                    and _coe_menetralkan(
                        langkah.get("continue-on-error")):
                problems.append(
                    "verify.yml: langkah guard "
                    f"'{langkah.get('name', '?')}' ber-continue-on-error "
                    "— guard merah tak lagi menggagalkan job "
                    "(issue #2523)")
        for nama_job_v, job_v in (verify_data.get("jobs") or {}).items():
            if isinstance(job_v, dict) and _coe_menetralkan(
                    job_v.get("continue-on-error")):
                problems.append(
                    f"verify.yml: job {nama_job_v} ber-continue-on-error "
                    "— kesimpulan check-run verify selalu success "
                    "(issue #2523)")
        verify_yml = _run_nyata(verify_data)
        if "rm -rf scripts tools" not in verify_yml:
            problems.append(
                "verify.yml: langkah penimpaan guard tak memakai rm -rf scripts tools (issue #1793)"
            )
        if "cp -r guard-base/scripts/. scripts/" in verify_yml or \
                "cp -r guard-base/tools/. tools/" in verify_yml:
            problems.append(
                "verify.yml: penimpaan guard berbentuk overlay cp -r (issue #1793)"
            )
        # Langkah CHANGELOG di verify.yml terkunci (issue #1992):
        # langkah "Pastikan CHANGELOG diperbarui" menjalankan
        # scripts/check_changelog.py — tanpanya gerbang CHANGELOG CI
        # mati diam-diam, karena changelog_guard di sini sengaja
        # dilewati di CI dan tak ada lapisan lain yang memperhatikan
        # kehilangannya. Pemanggilan dibaca dari baris kode, bukan
        # komentar: sebutan di penjelasan header tak menjalankan
        # apa pun (pola yang sama dengan pemicu audit-label #1989).
        if "python3 scripts/check_changelog.py" not in verify_yml:
            problems.append(
                "verify.yml: langkah CHANGELOG hilang — scripts/check_changelog.py tak lagi dipanggil, gerbang CHANGELOG CI mati diam-diam (issue #1992)"
            )
        # Langkah check_repo wajib ADA (issue #3012): sebelumnya ia
        # hanya diperiksa bila ada (if:/continue-on-error di atas),
        # jadi penghapusan utuh atau `|| true` lolos gerbangnya
        # sendiri dan suite gerbang versi base atas kode PR bisa
        # dicabut dalam satu PR. Dinilai dari bukti _run_nyata
        # yang sama: komentar/echo/penelan kegagalan bukan bukti.
        if "python3 scripts/check_repo.py" not in verify_yml:
            problems.append(
                "verify.yml: langkah check_repo hilang — suite gerbang versi base tak lagi menilai kode PR (issue #3012)"
            )
    except Exception as exc:  # bernama, bukan traceback (#2495)
        problems.append(f"verify.yml tak terbaca: {exc}")
    try:
        # Kontrak env publish terkunci (issue #2341): rename env
        # di pemanggil/skrip tertangkap di sini, bukan di job
        # publish sesudah APK dibangun.
        build_data = _yaml_workflow(".github/workflows/build.yml")
        pemicu_build = _pemicu_workflow(build_data)
        for pemicu_wajib in ("push", "pull_request", "workflow_dispatch"):
            if pemicu_wajib not in pemicu_build:
                problems.append(
                    f"build.yml: pemicu {pemicu_wajib} hilang (issue #2492)")
        job_publish = (build_data.get("jobs") or {}).get("publish") or {}
        if _coe_menetralkan(job_publish.get("continue-on-error")):
            problems.append(
                "build.yml: job publish ber-continue-on-error — "
                "kegagalan publish tersamar success (issue #2523)")
        problems += _masalah_gerbang_publish(
            job_publish, _pemicu_nama(build_data))
        # Invokasi nyata (issue #3010): substring di echo/komentar
        # atau `bash ... || true` bukan langkah publish — yang
        # pertama publish-nya hilang total, yang kedua kegagalannya
        # tertelan dan job hijau tanpa rilis.
        env_publish = None
        for job_pub in (build_data.get("jobs") or {}).values():
            if not isinstance(job_pub, dict) \
                    or _kondisi_mati(job_pub.get("if"), build_data) \
                    or _coe_menetralkan(job_pub.get("continue-on-error")):
                continue
            for langkah_pub in job_pub.get("steps") or []:
                if not isinstance(langkah_pub, dict) \
                        or _kondisi_mati(
                            langkah_pub.get("if"), build_data) \
                        or _coe_menetralkan(
                            langkah_pub.get("continue-on-error")):
                    continue
                if _invokasi_publish(str(langkah_pub.get("run", ""))):
                    env_publish = {
                        **(build_data.get("env") or {}),
                        **(job_pub.get("env") or {}),
                        **(langkah_pub.get("env") or {})}
                    break
            if env_publish is not None:
                break
        if env_publish is None:
            problems.append("build.yml: langkah publish-audit-rilis.sh hilang")
        else:
            # Nilai env dinilai, bukan hanya keberadaan kuncinya
            # (issue #3010): GH_SHA: refs/heads/main dulu lolos dan
            # baru ditolak skrip publish sesudah APK dibangun.
            # Spasi di dalam ekspresi dinormalisasi; token boleh
            # dari secrets.GITHUB_TOKEN maupun github.token.
            import re as _re_env
            nilai_wajib = {
                "GH_TOKEN": ("${{secrets.GITHUB_TOKEN}}",
                             "${{github.token}}"),
                "GH_EVENT_BEFORE": ("${{github.event.before}}",),
                "GH_REPOSITORY": ("${{github.repository}}",),
                "GH_RUN_NUMBER": ("${{github.run_number}}",),
                "GH_SHA": ("${{github.sha}}",),
            }
            for kunci, boleh in nilai_wajib.items():
                nilai = _re_env.sub(
                    r"\s+", "", str(env_publish.get(kunci, "")))
                if kunci not in env_publish:
                    problems.append(
                        f"build.yml: env {kunci} hilang dari langkah publish")
                elif nilai not in boleh:
                    problems.append(
                        f"build.yml: env {kunci} langkah publish bernilai "
                        f"salah ({env_publish.get(kunci)!r}) — wajib "
                        f"{' atau '.join(boleh)} (issue #3010)")
            # Tag rilis segar wajib terikat SHA run (issue #2944):
            # --target pada create + audit targetCommitish; tanpa
            # keduanya tag menunjuk default branch yang bergerak.
            skrip_publish = (ROOT / "scripts"
                             / "publish-audit-rilis.sh").read_text(
                                 encoding="utf-8")
            # Kode saja (issue #3010): --target yang diganti main
            # + substring aslinya di baris echo/komentar dulu lolos.
            kode_publish = _shell_kode(skrip_publish)
            if '--target "$GH_SHA"' not in kode_publish or \
                    "targetCommitish" not in kode_publish:
                problems.append(
                    "publish-audit-rilis.sh: ikatan tag ke GH_SHA "
                    "(--target/targetCommitish) hilang (issue #2944)")
            # Bacaan gh yang gagal mencetak JSON error ke stdout
            # (404 tag draft segar) dan pola || true menangkapnya
            # sebagai nilai: tiap bacaan SHA/tipe tag wajib
            # disaring bentuknya sebelum dinilai, pra- maupun
            # pasca-terbit, agar JSON itu terbaca kosong dan
            # bukan divonis tag menunjuk commit lain (#2944).
            # Dihitung dari baris kode, bukan komentar/echo
            # (kode_publish di atas, issue #3010).
            for pola_saring, minimum in (
                    ('saring_sha "$TARGET_SHA"', 1),
                    ('saring_sha "$TAG_SHA"', 4),
                    ('saring_tipe_tag "$TAG_TYPE"', 2),
                    ('saring_tag "$LATEST_TAG"', 1),
                    ("*[!0-9a-f]*", 1),
                    ('[ "${#1}" -eq 40 ]', 1)):
                if kode_publish.count(pola_saring) < minimum:
                    problems.append(
                        "publish-audit-rilis.sh: saringan bentuk "
                        f"bacaan gh {pola_saring} kurang dari "
                        f"{minimum}x - JSON error gh bisa divonis "
                        "sebagai SHA tag (issue #2944)")
        env_atas = build_data.get("env") or {}
        if "MAX_APK_BYTES" not in env_atas:
            problems.append("build.yml: env MAX_APK_BYTES hilang")
        # Secret signing tak boleh masuk unit yang bisa jalan di PR
        # (issue #2490, diperluas #2521): SELURUH workflow bertrigger
        # PR/PR-target/reusable/workflow_run dipindai — bukan hanya
        # build.yml — dan gerbangnya dinilai evaluator ekspresi pada
        # skenario PR, bukan substring pola gerbang.
        for berkas_wf in sorted(
                list((ROOT / ".github/workflows").glob("*.yml"))
                + list((ROOT / ".github/workflows").glob("*.yaml"))):
            rel_wf = str(berkas_wf.relative_to(ROOT))
            try:
                data_wf = _yaml_workflow(rel_wf)
            except Exception as exc:
                problems.append(f"{rel_wf} tak terbaca: {exc}")
                continue
            problems += _masalah_secret_workflow(rel_wf, data_wf)
        # Produsen VER_* berbentuk echo >> GITHUB_ENV, jadi yang
        # dinilai run mentah (bukan _run_nyata yang membuang echo)
        # — tetapi komentar tetap dibuang (issue #3010): produsen
        # yang tinggal di komentar tak menghasilkan apa pun.
        run_build = "\n".join(
            _buang_komentar_shell(baris)
            for s in _langkah_hidup(build_data)
            for baris in _shell_hidup(
                str(s.get("run", ""))).splitlines())
        # Daftar workflow run gerbang publish wajib dipaginasi
        # (issue #2494): per_page=100 tanpa page memotong suite
        # pendamping pada SHA ber-run >100.
        if "actions/runs?head_sha=$SHA&per_page=100&page=" not in run_build:
            problems.append(
                "build.yml: daftar workflow run gerbang publish tak "
                "dipaginasi (issue #2494)")
        # Prioritas dedupe asal suite (issue #3025): verify
        # pendamping dispatch (tanpa base_sha, lebih lemah) tak
        # boleh menang atas verify push hanya karena id-nya
        # lebih besar.
        if "suite_event" not in run_build or \
                'suite_event == "push" then 3' not in run_build or \
                'suite_event == "workflow_dispatch" then 1' \
                not in run_build:
            problems.append(
                "build.yml: dedupe gerbang publish tanpa prioritas "
                "asal suite push>dispatch (issue #3025)")
        for kunci in ("VER_NAME=", "VER_CODE="):
            if kunci not in run_build or "GITHUB_ENV" not in run_build:
                problems.append(
                    f"build.yml: produsen {kunci} ke GITHUB_ENV hilang")
    except Exception as exc:
        problems.append(f"cek kontrak publish tak terbaca: {exc}")
    if problems:
        return Result("admin konsisten", False, 0.0, "; ".join(problems))
    return Result("admin konsisten", True, 0.0, "stale/CODEOWNERS/labeler/toolchain/CodeQL sinkron.")


def _hook_shell(hook: Path) -> bool:
    """True bila berkas .githooks adalah skrip shell (issue #1836):
    shebang menyebut sh/bash, atau tanpa shebang bernama hook
    standar tanpa ekstensi asing. Berkas bershebang interpreter
    lain atau ber-ekstensi asing adalah pendamping, bukan hook
    shell. Berkas tak terbaca dinilai saja — bash -n yang akan
    melaporkan masalahnya."""
    try:
        first = hook.open("rb").readline().decode("utf-8", "replace")
    except OSError:
        return True
    if first.startswith("#!"):
        tokens = first[2:].split()
        if not tokens:
            return False
        interp = tokens[0].rsplit("/", 1)[-1].lower()
        if interp == "env":
            # Bentuk env -S bash -e / env VAR=1 bash (issue #2329):
            # lewati opsi dan penugasan env sampai interpreter-nya.
            sisa = tokens[1:]
            while sisa and (sisa[0].startswith("-") or "=" in sisa[0]):
                sisa = sisa[1:]
            interp = sisa[0].rsplit("/", 1)[-1].lower() if sisa else ""
        return interp in ("sh", "bash", "dash")
    return "." not in hook.name


def _daftar_skrip_shell(akar) -> list:
    """Semua skrip shell gerbang scripts/+tools/ (issue #2726):
    daftar keras tiga nama membuat skrip .sh berikutnya kembali
    tak di-bash -n, pola yang sama yang sudah menggigit dua kali."""
    return sorted(
        str(p.relative_to(akar))
        for pola in ("scripts/*.sh", "tools/*.sh")
        for p in akar.glob(pola))


def _masalah_nilai_panjang(rel: str, data) -> list:
    """Nilai string YAML melewati ambang 20.000 (batas ekspresi
    GitHub 21.000, issue #2792).

    Batas itu berlaku untuk nilai templat mana pun, bukan hanya
    run: langkah: if:/env:/with:/name:/concurrency.group/
    outputs:/matriks yang raksasa membuat workflow utuh ditolak
    0 job sama persis. Seluruh pohon YAML dinilai rekursif,
    termasuk kunci. Panjang dihitung dalam unit UTF-16 (cara
    GitHub/.NET menghitung string) agar teks penuh emoji di
    bawah 20.000 code point tak lolos melewati 21.000 unit."""
    masalah = []

    def jalan(nilai, jalur):
        if isinstance(nilai, str):
            panjang = len(nilai.encode("utf-16-le")) // 2
            if panjang > 20000:
                masalah.append(
                    f"{rel}: nilai {jalur or '(akar)'} {panjang} "
                    "karakter melewati ambang 20000 "
                    "(batas GitHub 21000) — pindahkan ke "
                    "berkas skrip")
        elif isinstance(nilai, dict):
            for kunci, isi in nilai.items():
                jalan(kunci, jalur + "/(kunci)")
                jalan(isi, jalur + "/" + str(kunci))
        elif isinstance(nilai, list):
            for i, isi in enumerate(nilai):
                jalan(isi, f"{jalur}[{i}]")

    jalan(data, "")
    return masalah


def _aksi_lokal_dirujuk(data) -> list:
    """Path uses: lokal (./...) dari langkah workflow/composite.

    Local action boleh tinggal di direktori mana pun repo
    (issue #2792), jadi penemuannya mengikuti rujukan uses:,
    bukan glob .github/actions/*/action.yml satu tingkat yang
    melewatkan composite bersarang dan action di tools/."""
    rujukan = []
    langkah = _langkah_workflow(data) if isinstance(data, dict) \
        else []
    langkah += _langkah_composite(data)
    for satu in langkah:
        uses = satu.get("uses")
        if isinstance(uses, str) and uses.startswith("./"):
            rujukan.append(uses)
    # Job reusable workflow lokal (jobs.<id>.uses: ./...) bukan
    # action, tetapi berkasnya workflow yang sama-sama dinilai
    # panjang nilainya.
    jobs = data.get("jobs") if isinstance(data, dict) else None
    if isinstance(jobs, dict):
        for job in jobs.values():
            if isinstance(job, dict):
                uses = job.get("uses")
                if isinstance(uses, str) and uses.startswith("./"):
                    rujukan.append(uses)
    return rujukan


def _berkas_rujukan_lokal(akar, rel_dari: str, uses: str):
    """Berkas action/workflow lokal yang dirujuk uses:, atau None.

    uses: ./dir berarti dir/action.yml|yaml; uses: ./berkas.yml
    adalah reusable workflow. Path dinilai dari akar repo, lalu
    relatif berkas perujuk sebagai cadangan."""
    bersih = uses[2:].split("@", 1)[0].rstrip("/")
    kandidat = []
    for basis in (akar, akar / Path(rel_dari).parent):
        tujuan = basis / bersih
        if bersih.endswith((".yml", ".yaml")):
            kandidat.append(tujuan)
        else:
            kandidat += [tujuan / "action.yml",
                         tujuan / "action.yaml"]
    for berkas in kandidat:
        try:
            berkas.resolve().relative_to(akar.resolve())
        except (OSError, ValueError):
            continue
        if berkas.is_file():
            return berkas
    return None


def _langkah_composite(data: dict) -> list:
    """Langkah runs.steps composite action (issue #2726)."""
    runs = data.get("runs") if isinstance(data, dict) else None
    if isinstance(runs, dict) and isinstance(runs.get("steps"), list):
        return [s for s in runs["steps"] if isinstance(s, dict)]
    return []


def _masalah_dependabot(rel: str, data_yaml: dict) -> list:
    """Dependabot tak boleh mati diam-diam (issue #2968/#3016).

    updates kosong, cooldown nol, open-pull-requests-limit: 0,
    ignore dependency-name '*', allow yang menyempit ke satu
    dependensi, ekosistem typo, dan directory tak ada semuanya
    mematikan PR update tanpa alarm CI — typo hanya terlihat di
    tab Insights GitHub. Pelemahan/penyempitan tetangga (issue
    #3038): insecure-external-code-execution: allow, cooldown
    raksasa, allow yang menyempit lewat dependency-type/
    update-types, directory tanpa manifest ekosistemnya, jadwal
    cron/day/time tak sah, dan rujukan target-branch/registries/
    milestone tak dikenal ikut ditolak. Ekosistem repo ini
    terkunci gradle +
    github-actions; menambah ekosistem baru wajib memperbarui
    gerbang ini sadar-sadar."""
    problems = []
    if data_yaml.get("version") != 2:
        problems.append(
            f"{rel}: version dependabot bukan 2 "
            f"({data_yaml.get('version')!r}) (issue #3016)")
    daftar_update = data_yaml.get("updates")
    if not isinstance(daftar_update, list) or not daftar_update:
        problems.append(
            f"{rel}: updates kosong/hilang - "
            "Dependabot mati tanpa alarm (issue #2968)")
        return problems
    ekosistem_ada = set()
    for entri in daftar_update:
        if not isinstance(entri, dict):
            problems.append(f"{rel}: entri updates bukan mapping")
            continue
        nama_eko = entri.get("package-ecosystem")
        ekosistem_ada.add(nama_eko)
        if nama_eko not in ("gradle", "github-actions"):
            problems.append(
                f"{rel}: package-ecosystem {nama_eko!r} tak dikenal "
                "repo ini (gradle/github-actions) - typo ekosistem "
                "mematikan Dependabot diam-diam (issue #3016)")
        direktori = entri.get("directories") or (
            [entri.get("directory")] if entri.get("directory")
            else [])
        if not direktori:
            problems.append(
                f"{rel}: ekosistem {nama_eko} tanpa directory "
                "(issue #3016)")
        for dir_eko in direktori:
            rel_dir = str(dir_eko).lstrip("/")
            if rel_dir and not (ROOT / rel_dir).is_dir():
                problems.append(
                    f"{rel}: directory {dir_eko!r} ekosistem "
                    f"{nama_eko} tak ada di repo (issue #3016)")
        for dir_eko in direktori:
            rel_dir = str(dir_eko).lstrip("/")
            basis = ROOT / rel_dir if rel_dir else ROOT
            if not basis.is_dir():
                continue
            if nama_eko == "gradle" and not any(
                    (basis / nama).is_file() for nama in (
                        "build.gradle.kts", "build.gradle",
                        "settings.gradle.kts", "settings.gradle",
                        "gradle/libs.versions.toml")):
                problems.append(
                    f"{rel}: directory {dir_eko!r} ekosistem gradle "
                    "tanpa manifest Gradle - Dependabot tak "
                    "menemukan dependensi di sana (issue #3038)")
            if nama_eko == "github-actions" and rel_dir and not (
                    basis / ".github/workflows").is_dir():
                problems.append(
                    f"{rel}: directory {dir_eko!r} ekosistem "
                    "github-actions tanpa .github/workflows "
                    "(issue #3038)")
        if entri.get("insecure-external-code-execution") not in (
                None, "deny"):
            problems.append(
                f"{rel}: ekosistem {nama_eko} "
                "insecure-external-code-execution="
                f"{entri.get('insecure-external-code-execution')!r} "
                "- kode eksternal tak tepercaya tak boleh jalan "
                "saat update dependensi (issue #3038)")
        if entri.get("target-branch") not in (None, "main"):
            problems.append(
                f"{rel}: ekosistem {nama_eko} target-branch="
                f"{entri.get('target-branch')!r} tak dikenal repo "
                "ini (main) - typo hanya terlihat di Insights "
                "(issue #3038)")
        registri_dikenal = data_yaml.get("registries") or {}
        for nama_reg in entri.get("registries") or []:
            if not isinstance(registri_dikenal, dict) \
                    or nama_reg not in registri_dikenal:
                problems.append(
                    f"{rel}: ekosistem {nama_eko} registries "
                    f"{nama_reg!r} tak terdefinisi (issue #3038)")
        if entri.get("milestone") is not None:
            problems.append(
                f"{rel}: ekosistem {nama_eko} milestone="
                f"{entri.get('milestone')!r} tak dikenal repo ini "
                "- nomor tak terverifikasi hanya terlihat di "
                "Insights (issue #3038)")
        jadwal = entri.get("schedule")
        interval = (jadwal.get("interval")
                    if isinstance(jadwal, dict) else None)
        if interval not in ("daily", "weekly", "monthly", "cron"):
            problems.append(
                f"{rel}: ekosistem {nama_eko} schedule.interval "
                f"{interval!r} tak sah (issue #3016)")
        if isinstance(jadwal, dict):
            if interval == "cron" and not jadwal.get("cronjob"):
                problems.append(
                    f"{rel}: ekosistem {nama_eko} schedule cron "
                    "tanpa cronjob (issue #3038)")
            if jadwal.get("day") is not None and str(
                    jadwal["day"]).lower() not in (
                    "monday", "tuesday", "wednesday", "thursday",
                    "friday", "saturday", "sunday"):
                problems.append(
                    f"{rel}: ekosistem {nama_eko} schedule.day="
                    f"{jadwal['day']!r} tak sah (issue #3038)")
            waktu = jadwal.get("time")
            if waktu is not None:
                import re as _re_waktu
                cocok_w = _re_waktu.fullmatch(
                    r"(\d{1,2}):(\d{2})", str(waktu))
                if not cocok_w or int(cocok_w.group(1)) > 23 \
                        or int(cocok_w.group(2)) > 59:
                    problems.append(
                        f"{rel}: ekosistem {nama_eko} schedule.time="
                        f"{waktu!r} tak sah (issue #3038)")
        batas_pr = entri.get("open-pull-requests-limit")
        if batas_pr is not None and (
                not isinstance(batas_pr, int)
                or isinstance(batas_pr, bool) or batas_pr < 1):
            problems.append(
                f"{rel}: ekosistem {nama_eko} "
                f"open-pull-requests-limit={batas_pr!r} mematikan "
                "PR Dependabot (issue #3016)")
        for abaikan in entri.get("ignore") or []:
            nama_dep = (abaikan.get("dependency-name")
                        if isinstance(abaikan, dict) else None)
            if isinstance(nama_dep, str) and all(
                    ch in "*/" for ch in nama_dep.strip()):
                problems.append(
                    f"{rel}: ekosistem {nama_eko} ignore "
                    f"dependency-name {nama_dep!r} mengabaikan "
                    "semua dependensi (issue #3016)")
        izinkan = entri.get("allow")
        if izinkan:
            def _luas(a):
                if not isinstance(a, dict):
                    return False
                nama_luas = str(a.get(
                    "dependency-name", "")).strip() in ("*", "**")
                tipe_luas = a.get("dependency-type") in (None, "all")
                jenis = a.get("update-types")
                jenis_luas = jenis is None or (
                    isinstance(jenis, list) and {
                        "version-update:semver-major",
                        "version-update:semver-minor",
                        "version-update:semver-patch"} <= set(jenis))
                return (nama_luas or a.get("dependency-type") == "all") \
                    and tipe_luas and jenis_luas
            luas = any(_luas(a) for a in izinkan)
            if not luas:
                problems.append(
                    f"{rel}: ekosistem {nama_eko} allow menyempit "
                    "tanpa wildcard - update lain mati diam-diam "
                    "(issue #3016)")
        cooldown = entri.get("cooldown")
        hari = (cooldown.get("default-days")
                if isinstance(cooldown, dict) else None)
        if not isinstance(hari, int) or isinstance(hari, bool) \
                or hari < 3 or hari > 90:
            problems.append(
                f"{rel}: ekosistem {nama_eko} "
                "cooldown default-days wajib 3..90 hari - "
                "cooldown raksasa mematikan Dependabot efektif "
                "(issue #2928/#3038)")
        if isinstance(cooldown, dict):
            for kunci_cd in cooldown:
                if kunci_cd not in ("default-days",
                                    "semver-major-days",
                                    "semver-minor-days",
                                    "semver-patch-days"):
                    problems.append(
                        f"{rel}: ekosistem {nama_eko} cooldown "
                        f"{kunci_cd!r} tak dikenal (issue #3038)")
        if isinstance(cooldown, dict):
            for kunci_semver in ("semver-major-days",
                                 "semver-minor-days",
                                 "semver-patch-days"):
                if kunci_semver not in cooldown:
                    continue
                nilai_semver = cooldown[kunci_semver]
                if not isinstance(nilai_semver, int) \
                        or isinstance(nilai_semver, bool) \
                        or nilai_semver < 3 or nilai_semver > 90 or (
                            kunci_semver == "semver-major-days"
                            and isinstance(hari, int)
                            and nilai_semver < hari):
                    problems.append(
                        f"{rel}: ekosistem {nama_eko} cooldown "
                        f"{kunci_semver}={nilai_semver!r} di bawah "
                        "batas aman (issue #2968)")
    for wajib in ("gradle", "github-actions"):
        if wajib not in ekosistem_ada:
            problems.append(
                f"{rel}: ekosistem {wajib} hilang - Dependabot "
                "untuknya mati tanpa alarm (issue #3016)")
    return problems


def tool_syntax() -> Result:
    """Sintaks perkakas yang tak dijalankan gerbang lain (issue #1055):
    scripts/jacoco_summary.py hanya jalan di CI sesudah Gradle dan
    tools/pasang-hook.sh tak dirujuk guard mana pun, jadi kesalahan
    sintaks keduanya dulu lolos "SEMUA SEHAT" dan baru ketahuan di
    langkah Coverage CI / saat memasang hook. compile() + bash -n
    menangkapnya tanpa mengeksekusi logika apa pun. YAML .github
    (issue #1083) ikut di-parse di sini: workflow rusak dulu lolos
    gerbang lokal dan baru ketahuan saat GitHub menolaknya.
    scripts/check_changelog.py ikut dikompilasi (issue #1103): ia
    menggating CI tetapi secara lokal hanya terimpor insidental oleh
    verifikasi-path, dan impor itu terlewati justru pada pola commit
    normal repo ini (kode + bullet CHANGELOG, karena pengingat
    changelog return dini bila CHANGELOG.md ikut berubah). Sejak issue
    #1935 guard itu JUGA dieksekusi sebagai langkah fast_checks()
    (mode --kerja, lihat changelog_guard) — kompilasi di sini tetap
    berguna sebagai penangkap sintaks bila langkah itu dilewati di CI."""
    started = time.monotonic()
    problems: list[str] = []
    # Semua skrip Python gerbang dikompilasi (issue #2329): yang
    # hanya jalan di jalur khusus (mis. --uji-mutasi) dulu tak
    # pernah disentuh gerbang mana pun.
    for rel_py in sorted(
            str(p.relative_to(ROOT))
            for p in list((ROOT / "scripts").glob("*.py"))
            + list((ROOT / "tools").glob("*.py"))):
        try:
            compile((ROOT / rel_py).read_text(encoding="utf-8"), rel_py, "exec")
        except (OSError, UnicodeDecodeError, SyntaxError) as exc:
            problems.append(f"{rel_py}: {exc}")
    if shutil.which("bash"):
        # Semua skrip shell gerbang di-bash -n (issue #2341,
        # digeneralisasi #2726): publish-audit-rilis.sh dulu tak
        # dirujuk gerbang mana pun, dan daftar kerasnya membuat
        # skrip .sh berikutnya mengulang celah yang sama.
        for rel_sh in _daftar_skrip_shell(ROOT):
            proc = subprocess.run(
                ["bash", "-n", str(ROOT / rel_sh)],
                capture_output=True, text=True,
            )
            if proc.returncode != 0:
                problems.append(
                    rel_sh + ": " +
                    (proc.stderr or proc.stdout).strip()
                )
        # Semua berkas .githooks/* ikut diperiksa (issue #1820): hook
        # itulah yang benar-benar berjalan di mesin pengembang, tetapi
        # dulu hanya pemasangnya yang di-bash -n — hook rusak lolos
        # "SEMUA SEHAT" dan baru ketahuan saat git menolaknya jalan.
        # Hanya skrip SHELL yang di-bash -n (issue #1836): berkas
        # pendamping bershebang interpreter lain (python dsb.) atau
        # ber-ekstensi asing bukan skrip shell — bash -n atas mereka
        # menghasilkan positif palsu yang menggagalkan gerbang.
        hooks_dir = ROOT / ".githooks"
        if hooks_dir.is_dir():
            for hook in sorted(hooks_dir.iterdir()):
                if not hook.is_file():
                    continue
                if not _hook_shell(hook):
                    continue
                proc = subprocess.run(
                    ["bash", "-n", str(hook)],
                    capture_output=True, text=True,
                )
                if proc.returncode != 0:
                    problems.append(
                        f".githooks/{hook.name}: " +
                        (proc.stderr or proc.stdout).strip()
                    )
    else:
        problems.append("bash tak tersedia untuk memeriksa tools/pasang-hook.sh")
    # Parse YAML seluruh .github (issue #1083): workflow + dependabot
    # + labeler. Modul yaml diperlakukan wajib, sejajar pendahulu di
    # admin_consistency (ketiadaannya sudah problem di sana).
    try:
        import yaml as _yaml
        # Seluruh YAML .github rekursif (issue #2792): workflow,
        # composite bersarang/di akar actions, dependabot, labeler,
        # config CodeQL, template issue. Local action di luar
        # .github menyusul lewat rujukan uses: di bawah.
        yaml_files = sorted(
            list((ROOT / ".github").rglob("*.yml"))
            + list((ROOT / ".github").rglob("*.yaml")))
        if not yaml_files:
            problems.append("tak ada berkas YAML .github ditemukan untuk divalidasi")
        antre = list(yaml_files)
        sudah = set()
        while antre:
            yf = antre.pop(0)
            kunci_berkas = str(yf.resolve())
            if kunci_berkas in sudah:
                continue
            sudah.add(kunci_berkas)
            try:
                rel = str(yf.relative_to(ROOT))
            except ValueError:
                rel = str(yf)
            try:
                data_yaml = _yaml.safe_load(yf.read_text(encoding="utf-8"))
                # Isi wajib (issue #2329): berkas kosong 0 byte
                # ter-parse sebagai None dan dulu lolos.
                if not isinstance(data_yaml, dict) or not data_yaml:
                    problems.append(f"{rel}: YAML kosong/bukan mapping")
                    continue
                if yf.parent.name == "workflows" and not (
                        isinstance(data_yaml.get("jobs"), dict)
                        and data_yaml["jobs"]):
                    problems.append(f"{rel}: workflow tanpa jobs")
                if yf.name == "dependabot.yml":
                    problems += _masalah_dependabot(rel, data_yaml)
                if yf.name in ("action.yml", "action.yaml"):
                    runs = data_yaml.get("runs")
                    if not isinstance(runs, dict) or not runs.get(
                            "using"):
                        problems.append(
                            f"{rel}: composite action tanpa runs.using")
                    elif runs.get("using") == "composite" and not \
                            _langkah_composite(data_yaml):
                        problems.append(
                            f"{rel}: composite action tanpa runs.steps")
                # Panjang nilai (issue #2340, digeneralisasi
                # #2792): GitHub menolak workflow utuh (0 job)
                # bila nilai templat mana pun melewati batas
                # ekspresi 21.000 karakter; gagal di 20.000 agar
                # ada margin sebelum mepet.
                problems += _masalah_nilai_panjang(rel, data_yaml)
                for uses in _aksi_lokal_dirujuk(data_yaml):
                    berkas = _berkas_rujukan_lokal(ROOT, rel, uses)
                    if berkas is None:
                        problems.append(
                            f"{rel}: rujukan lokal {uses} tak "
                            "ditemukan berkas action/workflow-nya")
                    elif str(berkas.resolve()) not in sudah:
                        antre.append(berkas)
            except Exception as exc:
                problems.append(f"{rel}: YAML tak terbaca/ter-parse: {exc}")
    except ImportError:
        problems.append("modul yaml tak tersedia untuk validasi YAML .github")
    detail = ("skrip Python/shell scripts/+tools/ + hook .githooks + YAML .github valid."
              if not problems else "; ".join(problems))
    return Result("sintaks perkakas", not problems,
                  time.monotonic() - started, detail)


def changelog_guard() -> Result:
    """Guard CHANGELOG sebagai langkah gerbang lokal (issue #1935):
    check_changelog.py dulu hanya dikompilasi di tool_syntax() dan
    baru dinilai CI — commit kode tanpa entri CHANGELOG lolos
    "SEMUA SEHAT" (bullet #1903, 4 rujukan, di Maraton 3). Mode
    --kerja menilai working tree terhadap HEAD, jadi perubahan yang
    belum di-commit pun tertangkap sebelum commit. Di CI langkah ini
    DILEWATI: verify.yml menimpa scripts/+tools/ dari base (issue
    #1732) sehingga diff HEAD melihat scripts versi base sebagai
    perubahan kode sementara CHANGELOG.md tak berubah vs HEAD —
    positif palsu untuk PR yang sudah benar; guard CHANGELOG CI
    (base event) tetap yang menilai di sana."""
    if _in_ci():
        return Result(
            "guard CHANGELOG", True, 0.0,
            "Dilewati di CI; guard CHANGELOG CI menilai diff event "
            "dengan base yang benar.",
        )
    return python_tool(
        "guard CHANGELOG", "scripts/check_changelog.py", ["--kerja"]
    )


def verification_keys() -> Result:
    """Gerbang kunci PGP metadata verifikasi (issue #1990): setiap
    trusted-key di gradle/verification-metadata.xml harus tercantum di
    daftar manual gradle/verification-known-keys.txt — kunci tak dikenal
    (mis. dari upstream yang dibajak) menggagalkan gerbang sebelum
    metadata itu ter-commit. Berkas yang dinilai keduanya dari working
    tree, jadi gerbang ini sah di CI verify atas PR maupun di lokal."""
    return python_tool(
        "kunci verifikasi", "scripts/check_verification_keys.py"
    )


def fast_checks() -> list[Result]:
    results = [no_local_sdk()]
    results += list(static_checks())
    results.append(agents_md_completeness())
    results.append(admin_consistency())
    results.append(gerbang_workflow_self_test())
    results.append(hook_pin_check())
    # Rentang diff verifikasi-path dari lingkungan (issue #1085):
    # workflow CI meneruskan rentang eventnya lewat variabel ini agar
    # verifikasi-path berjalan SEKALI per job dengan kekuatan rentang,
    # bukan dua kali (ber-rentang sebagai langkah workflow terpisah +
    # tanpa rentang di suite ini). Lokal tanpa variabel = tanpa rentang.
    rentang = os.environ.get("VERIFIKASI_PATH_RENTANG", "").strip()
    verif_args = ["--rentang", rentang] if rentang else []
    results.extend(
        [
            python_tool("remote web", "scripts/prepare_remote.py", ["--check"]),
            python_tool("verifikasi path", "tools/verifikasi-path.py", verif_args),
            run("cek cepat", ["bash", str(ROOT / "scripts/cek-cepat.sh")]),
            # Langkah "upload smoke" terpisah SENGAJA tidak ada (#294):
            # prepare_remote --check di atas sudah menjalankannya lewat
            # run_upload_smoke — versi lama menjalankan smoke dua kali.
            # Langkah "readme sync" terpisah SENGAJA tidak ada (issue
            # #1085): cek-cepat.sh di atas sudah menjalankan
            # check_readme_sync.py dan menampilkan keluarannya (vonis
            # bernama #613), jadi langkah terpisah hanya membayar
            # pemeriksaan yang sama dua kali per lari.
            python_tool("audit self-test", "scripts/security_audit.py", ["--self-test"]),
            python_tool("kupas fmtDate self-test", "tools/kupas_js_html.py", ["--self-test"]),
            python_tool("guard i18n self-test", "scripts/prepare_remote.py", ["--self-test"]),
            python_tool("security audit", "scripts/security_audit.py"),
            verification_keys(),
            # Port 1:1 tes pengunci Maraton 12/13 (issue #2229): run
            # Build APK kedua maraton 0 job sehingga tes-tes itu belum
            # pernah dieksekusi di CI; port ini menjalankan asersi yang
            # sama atas fungsi murninya di gerbang lokal sampai ada CI
            # hijau pertama yang mengeksekusi tes Kotlin-nya.
            python_tool("kunci Maraton 12/13", "scripts/kunci_maraton1213.py", []),
        ]
    )
    results.append(changelog_guard())
    results.append(tool_syntax())
    if shutil.which("git"):
        results.append(whitespace_result())
    else:
        results.append(Result(
            "whitespace", False, 0.0,
            "Git tidak tersedia; whitespace tak bisa dinilai."))
    return results


def whitespace_result() -> Result:
    """Whitespace dinilai dari returncode `git diff --check` untuk
    perubahan unstaged DAN staged (issue #426): diff polos hanya melihat
    yang belum di-stage, sehingga whitespace yang sudah ter-stage lolos
    semua gerbang (lokal maupun langkah ini)."""
    started = time.monotonic()
    ok = True
    outputs: list[str] = []
    for argv in (["git", "diff", "--check"], ["git", "diff", "--cached", "--check"]):
        hasil = run("whitespace", argv)
        if not hasil.ok:
            ok = False
            if hasil.output:
                outputs.append(hasil.output)
    # Berkas untracked tak terlihat git diff (issue #2391): pindai
    # whitespace ekornya langsung (biner ber-NUL dilewati).
    untracked = run(
        "whitespace", ["git", "ls-files", "--others", "--exclude-standard"])
    if not untracked.ok:
        ok = False
        if untracked.output:
            outputs.append(untracked.output)
    else:
        for rel in untracked.output.splitlines():
            path = ROOT / rel
            try:
                data = path.read_bytes()
            except OSError:
                continue
            if b"\0" in data:
                continue
            for nomor, baris in enumerate(
                    data.decode("utf-8", errors="ignore").splitlines(), 1):
                if baris != baris.rstrip(" \t"):
                    ok = False
                    outputs.append(f"{rel}:{nomor}: whitespace ekor")
                    break
    return Result(
        "whitespace", ok, time.monotonic() - started, "\n".join(outputs)
    )


def print_result(result: Result, index: int, total: int) -> None:
    marker = "OK" if result.ok else "GAGAL"
    elapsed = f"{result.seconds:.1f}s" if result.seconds >= 0.05 else ""
    suffix = f" ({elapsed})" if elapsed else ""
    print(f"[{index}/{total}] {result.name}: {marker}{suffix}", flush=True)
    if not result.ok and result.output:
        print(result.output, flush=True)


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument(
        "--pre-commit",
        action="store_true",
        help="mode hook pre-commit: hanya guard cepat repo, tanpa lint/unit test Android (itu hanya di CI, Aturan No. 1)",
    )
    args = parser.parse_args()
    # --pre-commit diterima demi kompatibilitas hook .githooks/pre-commit,
    # tetapi TIDAK lagi mengubah perilaku (issue #2226): dulu ia memicu
    # android_checks() bila java terinstal, sehingga hook yang diberkati
    # diam-diam menjalankan ./gradlew lokal — yang dilarang Aturan No. 1
    # tanpa kecuali. Flag --android beserta android_checks() sudah dihapus
    # seluruhnya: skrip ini kini tak punya jalur apa pun ke ./gradlew, dan
    # lint + unit test Android hanya berjalan di CI (verify.yml memanggil
    # skrip ini polos; lint/test Gradle adalah langkah CI sendiri).
    _ = args

    results = fast_checks()

    for index, result in enumerate(results, start=1):
        print_result(result, index, len(results))

    failed = [result for result in results if not result.ok]
    if failed:
        names = ", ".join(result.name for result in failed)
        print(f"\nHASIL: GAGAL ({names})", flush=True)
        return 1
    total_seconds = sum(result.seconds for result in results)
    print(f"\nHASIL: SEMUA SEHAT (cepat; {total_seconds:.1f}s)", flush=True)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
