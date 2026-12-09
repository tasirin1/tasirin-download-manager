#!/usr/bin/env python3
"""Guard CI: perubahan kode wajib menyertakan update CHANGELOG.md.

Dipakai job `verify` di build.yml (tanpa SDK). Argumen: base-sha PR dan
event.before push; salah satunya boleh kosong (skrip memilih yang valid).
Keluar 1 + ::error:: bila kode berubah tanpa CHANGELOG.md.

Mode `--kerja` (issue #1935): menilai working tree terhadap HEAD
(staged + unstaged + berkas baru tak terlacak) untuk gerbang lokal
pra-commit — diff berbasis base tak melihat perubahan yang belum
di-commit, jadi tanpa mode ini gerbang lokal buta terhadap skenario
issue ini. Tanpa pengecualian dependabot: tak ada rentang commit yang
bisa disertifikasi, jadi gagal-tertutup.

Tanpa base yang valid guard GAGAL-TERTUTUP (issue #1765): menilai diff
rentang mustahil. Satu-satunya pengecualian adalah pemanggil yang
memang tak punya base by-design (workflow_dispatch manual di build.yml)
— ia wajib menyebut flag eksplisit `--tanpa-base-ok` agar mode darurat
itu disengaja, bukan jalan memutar diam-diam. Mode darurat itu TIDAK
lagi menilai [Unreleased] tak kosong (issue #1991): bullet basi
berbulan-bulan meloloskannya karena seksi itu tak pernah dikosongkan
di repo ini — mode ini kini menilai commit HEAD sendiri terhadap
induk pertamanya: HEAD yang menyentuh kode wajib membawa CHANGELOG.md.
"""
import re
import subprocess
import sys

CODE_PREFIXES = ("app/src/main/", "app/src/test/", "app/src/androidTest/", "scripts/", "tools/", "gradle/", ".github/", ".githooks/", "docs/")
# docs/ ikut tercakup (issue #1991): service worker PWA (docs/sw.js)
# dan halaman instal (docs/index.html, docs/site.webmanifest) mengubah
# perilaku pengguna, jadi wajib entri CHANGELOG seperti kode lain —
# sebelumnya perubahan docs/ lolos guard tanpa jejak. Ikon/screenshot
# di bawah docs/ ikut tercakup (fail-closed, satu awalan).
# .githooks/ ikut tercakup (issue #699): isinya skrip gerbang yang
# dieksekusi pada tiap commit/push lokal — perubahan di sana kelas
# yang sama dengan scripts/ dan tools/, jadi wajib entri CHANGELOG.
# build.gradle.kts + settings.gradle.kts ROOT ikut tercakup (issue
# #526): keduanya konfigurasi build kelas yang sama dengan
# app/build.gradle.kts (plugin/toolchain + repositori/modul) dan
# awalan "gradle/" hanya menaungi direktori gradle/, bukan keduanya.
CODE_EXACT = (
    "remote.src.html",
    "app/build.gradle.kts",
    "build.gradle.kts",
    "settings.gradle.kts",
    # gradle.properties AKAR + aturan R8 aplikasi (issue #1054):
    # keduanya mengubah perilaku build/rilis (properti Gradle global;
    # keep-rules release) tetapi dulu di luar cakupan — awalan "gradle/"
    # hanya menaungi direktori gradle/, dan app/proguard-rules.pro tak
    # diawali app/src/main/. app/src/test/ ikut tercakup lewat
    # CODE_PREFIXES di atas: perubahan uji adalah perubahan kode.
    "gradle.properties",
    "app/proguard-rules.pro",
)


def api_verified_bot(base):
    # Metadata git (nama+email) bisa dipalsukan siapa pun yang bisa push
    # (issue #290): author DAN committer bebas diatur lewat git config,
    # jadi cek nama+email saja tidak membuktikan apa pun. Kebenaran ada
    # di sisi GitHub: commit bot ASLI terhubung ke akun dependabot[bot]
    # (author.login hasil resolusi GitHub) DAN bertanda tangan
    # terverifikasi GitHub (commit.verification.verified) — keduanya
    # tidak bisa diproduksi dari push biasa. Gagal-tertutup: gh tidak
    # tersedia, API gagal, atau satu commit tak terbukti -> BUKAN
    # rentang bot (guard berjalan normal, tidak dilewati).
    remote = subprocess.run(
        ["git", "remote", "get-url", "origin"],
        capture_output=True, text=True)
    if remote.returncode != 0:
        return False
    m = re.search(r"github\.com[:/]([^/]+)/([^/]+?)(?:\.git)?$",
                  remote.stdout.strip())
    if not m:
        return False
    slug = m.group(1) + "/" + m.group(2)
    proc = subprocess.run(
        ["git", "log", "--no-merges", "--format=%H", base + "..HEAD"],
        capture_output=True, text=True)
    if proc.returncode != 0:
        return False
    shas = [x.strip() for x in proc.stdout.splitlines() if x.strip()]
    if not shas:
        return False
    for sha in shas:
        try:
            out = subprocess.run(
                ["gh", "api", "repos/" + slug + "/commits/" + sha,
                 "--jq", "(.author.login == \"dependabot[bot]\") and "
                         "(.commit.verification.verified == true)"],
                capture_output=True, text=True, timeout=30)
        except subprocess.TimeoutExpired:
            # gh menggantung tidak boleh menahan job verify sampai
            # batas default runner (issue #334); gagal-tertutup:
            # rentang tidak disertifikasi sebagai bot murni.
            return False
        except OSError:
            # gh tidak terpasang (runner self-hosted / image minimal /
            # pemanggilan lokal): FileNotFoundError adalah subclass
            # OSError. Tanpa tangkapan ini guard gugur dengan traceback
            # mentah (issue #741); gagal-tertutup seperti timeout:
            # rentang tidak disertifikasi sebagai bot murni.
            return False
        if out.returncode != 0 or out.stdout.strip() != "true":
            return False
    return True


def all_dependabot(base):
    # Seluruh commit non-merge pada rentang authored dependabot[bot]?
    # Commit merge sengaja dikecualikan: author-nya adalah orang yang
    # menekan merge, jadi merge MANUAL PR bot oleh owner tetap terdeteksi
    # sebagai rentang bot murni (issue #202). Pengecualian workflow
    # (actor dependabot) hanya menolong event yang dipicu bot sendiri.
    # Nama DAN email wajib cocok (issue #228/#257) sebagai saringan awal,
    # lalu kebenaran diputuskan verifikasi API GitHub (issue #290).
    proc = subprocess.run(
        ["git", "log", "--no-merges", "--format=%an%x1f%ae", base + "..HEAD"],
        capture_output=True, text=True)
    if proc.returncode != 0:
        return False
    authors = [a.strip() for a in proc.stdout.splitlines() if a.strip()]
    def is_bot(line):
        name, _, email = line.partition("\x1f")
        # Email wajib PERSIS bentuk noreply bot (issue #257): endswith
        # lama menerima alamat manusia/penyerang yang sekadar BERAKHIRAN
        # sufiks bot, mis. 'xdependabot[bot]@users.noreply.github.com'.
        # Dua bentuk sah: polos dan berawalan ID numerik GitHub.
        return name == "dependabot[bot]" and (
            email == "dependabot[bot]@users.noreply.github.com"
            or re.fullmatch(
                r"\d+\+dependabot\[bot\]@users\.noreply\.github\.com",
                email) is not None)
    return bool(authors) and all(is_bot(a) for a in authors) \
        and api_verified_bot(base) and merges_clean(base)


def git_names(*args):
    # Nama berkas wajib dipisah NUL (-z): tanpa itu git mengutip nama
    # non-ASCII/spasi gaya C, dan split() whitespace merusak path-nya.
    proc = subprocess.run(
        ["git", "diff", "--name-only", "-z", *args], capture_output=True)
    if proc.returncode != 0:
        return None
    raw = proc.stdout.decode("utf-8", "surrogateescape")
    return [name for name in raw.split("\0") if name]


def merges_clean(base):
    # Commit merge dikecualikan dari cek author (merge manual PR bot
    # oleh owner sah), TETAPI merge bisa membawa perubahan pohonnya
    # sendiri ("evil merge"): pohon hasil merge yang menyimpang dari
    # gabungan kedua induknya menyelundupkan kode tanpa CHANGELOG
    # dan tanpa satu pun commit non-merge manusia (issue #315).
    # Merge dinyatakan bersih bila berkas yang berubah terhadap
    # induk pertama adalah subset dari berkas yang dibawa induk
    # kedua — resolusi konflik sah hanya menyentuh berkas yang memang
    # berbeda di antara kedua induk.
    proc = subprocess.run(
        ["git", "log", "--merges", "--format=%H", base + "..HEAD"],
        capture_output=True, text=True)
    if proc.returncode != 0:
        return False
    for sha in [x.strip() for x in proc.stdout.splitlines() if x.strip()]:
        proc = subprocess.run(
            ["git", "rev-list", "--parents", "-n", "1", sha],
            capture_output=True, text=True)
        if proc.returncode != 0:
            return False
        parts = proc.stdout.split()
        if len(parts) < 3:
            return False
        first, others = parts[1], parts[2:]

        def names(*args):
            got = git_names(*args)
            return None if got is None else set(got)

        merged = names(first, sha)
        if merged is None:
            return False
        brought = set()
        for other in others:
            got = names(first, other)
            if got is None:
                return False
            brought |= got
        if not merged <= brought:
            return False
        # Isi tiap berkas hasil merge wajib sama persis dengan isi di
        # salah satu induknya (issue #1311): perbandingan nama saja
        # membiarkan "evil merge" menulis ulang ISI berkas yang
        # namanya memang dibawa cabang bot. Resolusi konflik yang
        # menghasilkan isi ketiga akan dinyatakan tidak bersih —
        # arah aman: pengecualian dependabot gugur dan cek CHANGELOG
        # biasa berlaku, bukan sebaliknya.
        def blob(rev, path):
            proc = subprocess.run(
                ["git", "rev-parse", "-q", "--verify", rev + ":" + path],
                capture_output=True, text=True)
            return proc.stdout.strip() if proc.returncode == 0 else None

        for path in merged:
            hasil = blob(sha, path)
            if hasil == blob(first, path):
                continue
            if any(hasil == blob(other, path) for other in others):
                continue
            return False
    return True


def git_status_paths(*args):
    # Semua path yang terlibat diff, dari --name-status -z (issue
    # #1816): --name-only hanya melaporkan path BARU sebuah rename,
    # jadi mengganti nama berkas kode keluar dari CODE_PREFIXES
    # (scripts/x.py -> docs/x.md) tampak sebagai perubahan non-kode
    # murni dan lolos dari kewajiban CHANGELOG. --name-status
    # melaporkan status + KEDUA path untuk entri R/C; daftar ini
    # mengembalikan keduanya agar sisi mana pun yang kode terhitung.
    # Token status R/C diikuti dua path, status lain satu path;
    # keluaran -z memisahkan semuanya dengan NUL tanpa kutip.
    proc = subprocess.run(
        ["git", "diff", "--name-status", "-z", "-M", *args],
        capture_output=True)
    if proc.returncode != 0:
        return None
    raw = proc.stdout.decode("utf-8", "surrogateescape")
    tokens = [t for t in raw.split("\0") if t]
    paths = []
    i = 0
    while i < len(tokens):
        status = tokens[i]
        i += 1
        if i >= len(tokens):
            break
        paths.append(tokens[i])
        i += 1
        if status[:1] in ("R", "C") and i < len(tokens):
            paths.append(tokens[i])
            i += 1
    return paths


def changed_files(base):
    for args in ((base + "...HEAD",), (base, "HEAD")):
        got = git_status_paths(*args)
        if got is not None:
            return got
    return None


def untracked_files():
    # Berkas baru tak terlacak (issue #1935): `git diff HEAD` tak
    # melihatnya, jadi berkas kode baru tanpa CHANGELOG lolos mode
    # --kerja. --exclude-standard menyaring yang diabaikan .gitignore.
    proc = subprocess.run(
        ["git", "ls-files", "--others", "--exclude-standard", "-z"],
        capture_output=True)
    if proc.returncode != 0:
        return None
    raw = proc.stdout.decode("utf-8", "surrogateescape")
    return [name for name in raw.split("\0") if name]


def check_structure() -> str | None:
    """Validasi struktur dasar CHANGELOG.md (issue #1087): berkas
    wajib diawali judul H1 dan tak boleh ada bullet sebelum heading
    seksi (## ) pertama — 667 bullet yatim menumpuk di kepala
    berkas tanpa heading apa pun, tak terlihat parser berbasis
    seksi. Mengembalikan pesan galat atau None bila sehat."""
    try:
        lines = open("CHANGELOG.md", encoding="utf-8").read().splitlines()
    except (OSError, UnicodeDecodeError) as exc:
        return "CHANGELOG.md tak terbaca: " + exc.__class__.__name__
    seen_h1 = False
    seen_section = False
    for line in lines:
        if line.startswith("## "):
            seen_section = True
            break
        if line.startswith("# "):
            seen_h1 = True
        if line.startswith("- ") and not seen_section:
            return ("CHANGELOG.md memuat bullet sebelum heading "
                    "seksi pertama — semua entri wajib berada di "
                    "bawah heading ## (issue #1087)")
    if not seen_h1:
        return ("CHANGELOG.md tak diawali judul H1 (# ...) "
                "(issue #1087)")
    if not seen_section:
        return "CHANGELOG.md tak memiliki heading seksi ## (issue #1087)"
    return None


def check_unreleased_bullets(lines) -> str | None:
    """Satu bullet [Unreleased] = satu entri (issue #1531): Maraton
    18 menghasilkan SATU baris bullet 10.172 karakter berisi 16
    rujukan issue karena tiap commit MENGGANTI baris bullet pertama
    yang sama alih-alih menambah baris baru — gerbang lama (hanya
    menilai berkas berubah) tak menangkapnya. Ambang di sini BUKAN
    ">1 rujukan": riwayat berkas ini memuat bullet sah yang merujuk
    silang 1-2 issue terkait (maks teramati 2), jadi yang digagalkan
    adalah bullet dengan LEBIH DARI 3 rujukan issue BERBEDA —
    tanda entri menyatu yang tumbuh satu rujukan per commit. Hanya
    seksi [Unreleased] yang dinilai; riwayat rilis lama di luar
    cakupan. SEMUA rujukan #N BERBEDA di seluruh teks bullet
    dihitung (issue #1815), konektor dan posisi apa pun — gaya
    hitung lama (#1747/#1775: hanya "(issue #N)", daftar murni di
    dalam kurung, dan deret telanjang di ekor) menyisakan celah
    yang terbukti: penumpuk cukup menyambung rujukannya dengan
    kata "dan" — di dalam kurung maupun di ekor — agar tak satu
    pun gaya lama cocok dan bullet menyatu lolos. Konsekuensi
    yang diterima sadar: rujukan naratif di bullet BARU kini ikut
    mengonsumsi ambang 3, jadi bullet baru wajib hemat menyebut
    nomor issue (riwayat rilis lama tak dinilai ulang — entri
    #1476/#1483 dan sejenisnya berada di seksi versi). Lookahead
    (?![0-9A-Fa-f]) tetap menjaga hex warna (#55F57C00 dsb.,
    lazim di bullet UI) tak ikut terhitung: deret angka yang
    disambung huruf hex adalah token warna, bukan rujukan.
    Warna hex numerik murni (issue #1833): lookahead di atas buta
    pada warna yang seluruh digitnya angka (#111111, #212121 —
    abu-abu material yang nyata dipakai bullet UI repo ini),
    karena tak ada huruf hex yang menyambung deretnya. Token
    berdigit 6 atau 8 kini disaring keluar: itu panjang RRGGBB /
    AARRGGBB, sedangkan nomor issue repo ini jauh di bawah enam
    digit — token sepanjang itu di prosa bullet adalah warna,
    bukan rujukan. Penilaian per BLOK bullet (issue #1834):
    rujukan pada baris lanjutan bullet dihitung ke bullet
    pemiliknya, bukan hanya baris pertamanya."""
    in_unreleased = False
    # Blok bullet yang sedang terkumpul (issue #1834): rujukan di
    # baris LANJUTAN bullet ikut dihitung ke bullet pemiliknya —
    # penilaian per baris pertama saja membuat baris lanjutan
    # tempat persembunyian rujukan tambahan yang lolos ambang.
    # Blok berakhir di bullet berikutnya, heading berikutnya,
    # baris kosong, atau akhir seksi; vonis menyebut baris MULAI
    # bullet.
    block_refs: set = set()
    block_start = 0

    def vonis_blok():
        if len(block_refs) > 3:
            return ("bullet [Unreleased] baris " + str(block_start) +
                    " memuat " + str(len(block_refs)) + " rujukan issue "
                    "berbeda (" +
                    ", ".join("#" + r for r in
                              sorted(block_refs, key=int)) +
                    ") — satu bullet wajib satu entri; entri "
                    "menyatu terdeteksi (issue #1531)")
        return None

    for lineno, line in enumerate(lines, 1):
        if line.startswith("## "):
            gagal = vonis_blok()
            if gagal:
                return gagal
            block_refs, block_start = set(), 0
            in_unreleased = line.strip() == "## [Unreleased]"
            continue
        if not in_unreleased:
            continue
        if line.startswith("- "):
            gagal = vonis_blok()
            if gagal:
                return gagal
            block_refs, block_start = set(), lineno
            block_refs |= {
                r for r in re.findall(r"#(\d+)(?![0-9A-Fa-f])", line)
                if len(r) not in (6, 8)
            }
        elif not line.strip():
            gagal = vonis_blok()
            if gagal:
                return gagal
            block_refs, block_start = set(), 0
            continue
        elif not block_start:
            continue
        # Semua rujukan berbeda di seluruh bullet (issue #1815);
        # tak ada lagi pembuangan grup kurung atau syarat posisi.
        # Token 6/8 digit disaring: warna hex numerik murni
        # (#111111/#212121), bukan rujukan issue (issue #1833).
        block_refs |= {
            r for r in re.findall(r"#(\d+)(?![0-9A-Fa-f])", line)
            if len(r) not in (6, 8)
        }
    return vonis_blok()


def head_commit_files():
    # Berkas yang diubah commit HEAD terhadap induk pertamanya
    # (issue #1991): satu-satunya diff yang bisa dinilai mode
    # --tanpa-base-ok tanpa base rentang. Commit gabung dinilai
    # terhadap induk pertama, jadi isi cabang yang digabung ikut
    # terhitung; commit akar tanpa induk dibandingkan terhadap
    # pohon kosong. Mengembalikan None bila git gagal (fail-closed).
    proc = subprocess.run(
        ["git", "rev-parse", "--verify", "--quiet", "HEAD^"],
        capture_output=True)
    induk = "HEAD^" if proc.returncode == 0 else \
        "4b825dc642cb6eb9a060e54bf8d69288fbee4904"
    return git_status_paths(induk, "HEAD")


def main():
    # Struktur dinilai lebih dulu dan tanpa syarat (issue #1087):
    # vonis diff di bawah boleh melewatkan guard pada push pertama,
    # tetapi berkas yang strukturnya rusak tak boleh ikut lolos.
    struktur_error = check_structure()
    if struktur_error:
        print("::error::" + struktur_error)
        return 1
    # Struktur per-entri [Unreleased] (issue #1531): dinilai tanpa
    # syarat juga, dari berkas saat ini (bukan dari diff).
    try:
        lines_now = open("CHANGELOG.md", encoding="utf-8").read().splitlines()
    except (OSError, UnicodeDecodeError):
        lines_now = None
    if lines_now is not None:
        bullet_error = check_unreleased_bullets(lines_now)
        if bullet_error:
            print("::error::" + bullet_error)
            return 1
    raw_argv = sys.argv[1:]
    tanpa_base_ok = "--tanpa-base-ok" in raw_argv
    kerja = "--kerja" in raw_argv
    argv = [a for a in raw_argv
            if a not in ("--tanpa-base-ok", "--kerja")]
    if kerja:
        # Mode kerja (issue #1935): gerbang lokal berjalan SEBELUM
        # commit, jadi diff berbasis base (HEAD~1/upstream) tak melihat
        # perubahan yang belum di-commit — persis skenario issue ini:
        # ubah satu baris *.kt, jalankan check_repo.py, SEMUA SEHAT.
        # Mode ini menilai working tree terhadap HEAD (staged +
        # unstaged) ditambah berkas baru tak terlacak; tanpa
        # pengecualian dependabot (tak ada rentang commit yang bisa
        # disertifikasi — gagal-tertutup).
        if subprocess.run(["git", "rev-parse", "--verify", "--quiet", "HEAD"],
                           capture_output=True).returncode != 0:
            print("::error::Mode --kerja butuh HEAD (repo tanpa commit) - "
                  "guard CHANGELOG gagal-tertutup.")
            return 1
        changed = git_status_paths("HEAD")
        if changed is None:
            print("::error::git diff HEAD gagal - guard CHANGELOG "
                  "gagal-tertutup.")
            return 1
        baru = untracked_files()
        if baru is None:
            print("::error::git ls-files gagal - guard CHANGELOG "
                  "gagal-tertutup.")
            return 1
        changed = changed + [f for f in baru if f not in changed]
        needs = [f for f in changed
                 if f.startswith(CODE_PREFIXES) or f in CODE_EXACT]
        if needs and "CHANGELOG.md" not in changed:
            print("::error::Perubahan kode di working tree (app/src/main/, "
                  "app/src/test/, app/src/androidTest/, remote.src.html, "
                  "berkas Gradle, gradle.properties, proguard-rules.pro, "
                  "scripts/, tools/, gradle/, .github/, .githooks/, docs/) wajib "
                  "menyertakan update CHANGELOG.md (mode --kerja, "
                  "issue #1935)")
            print("\n".join(needs))
            return 1
        print("Guard CHANGELOG (kerja): OK")
        return 0
    base = argv[0] if len(argv) > 0 else ""
    before = argv[1] if len(argv) > 1 else ""
    if not base or base == "null":
        base = before
    if not base or base == "0000000000000000000000000000000000000000":
        # Tanpa base, guard tak bisa menilai diff rentang (issue #1716):
        # dulu kasus ini dilewati diam-diam (return 0) — satu-satunya
        # jalan memutar guard CHANGELOG (push pertama /
        # workflow_dispatch / manual tanpa argumen). Perbaikan #1716
        # hanya menggagalkan bila [Unreleased] kosong, padahal seksi
        # itu tak pernah dikosongkan di repo ini — fallback-nya tetap
        # fail-open praktis. Kini GAGAL-TERTUTUP penuh (issue #1765):
        # base WAJIB diberikan, kecuali pemanggil sah yang memang tak
        # punya base by-design menyebut --tanpa-base-ok secara eksplisit
        # (workflow_dispatch di build.yml) — mode darurat itu kini
        # menilai commit HEAD sendiri, bukan isi [Unreleased]
        # (issue #1991).
        if not tanpa_base_ok:
            print("::error::Base commit tidak tersedia — guard CHANGELOG gagal-tertutup "
                  "(issue #1765): base SHA wajib diberikan agar diff bisa dinilai. "
                  "Pemanggil yang memang tak punya base by-design (workflow_dispatch) "
                  "wajib memakai flag --tanpa-base-ok secara eksplisit.")
            return 1
        # Mode darurat --tanpa-base-ok (issue #1991): penilaian lama —
        # [Unreleased] memuat sedikitnya satu entri — lolos oleh bullet
        # basi berbulan-bulan karena seksi itu tak pernah dikosongkan
        # di repo ini. Tanpa base rentang, satu-satunya diff yang bisa
        # dinilai adalah commit HEAD sendiri terhadap induk pertamanya
        # (pohon kosong untuk commit akar): HEAD yang menyentuh kode
        # wajib membawa CHANGELOG.md; HEAD non-kode tetap lolos.
        # Residu yang diterima sadar: commit DI BAWAH HEAD tak dinilai
        # mode ini — push berisi beberapa commit yang dinilai hanya
        # dari commit teratasnya tetap wewenang jalur ber-base
        # (push/PR), bukan dispatch manual.
        berubah_head = head_commit_files()
        if berubah_head is None:
            print("::error::Base commit tidak tersedia (mode --tanpa-base-ok) dan "
                  "diff commit HEAD gagal dibaca — guard CHANGELOG gagal-tertutup.")
            return 1
        butuh_head = [f for f in berubah_head
                      if f.startswith(CODE_PREFIXES) or f in CODE_EXACT]
        if butuh_head and "CHANGELOG.md" not in berubah_head:
            print("::error::Base commit tidak tersedia (mode --tanpa-base-ok): commit HEAD "
                  "mengubah kode tanpa menyertakan CHANGELOG.md — guard CHANGELOG "
                  "gagal-tertutup (bullet [Unreleased] lama tak lagi dihitung, issue #1991).")
            print("\n".join(butuh_head))
            return 1
        print("Guard CHANGELOG (--tanpa-base-ok): OK — commit HEAD dinilai sendiri "
              "terhadap induk pertamanya (tanpa base).")
        return 0
    if subprocess.run(["git", "rev-parse", "--verify", "--quiet", base],
                       capture_output=True).returncode != 0:
        # Gagal-TERTUTUP: base tak tertelusur (riwayat ditulis ulang) tidak
        # boleh menyempitkan cek ke HEAD~1 — commit kode awal tanpa entri
        # CHANGELOG bisa lolos diam-diam (issue #151).
        print("::error::Base commit tidak terverifikasi (" + base + ") - "
              "guard CHANGELOG gagal-tertutup, bukan fallback HEAD~1.")
        return 1
    changed = changed_files(base)
    if changed is None:
        print("::error::git diff gagal untuk base " + base +
              " - guard CHANGELOG gagal-tertutup.")
        return 1
    needs = [f for f in changed
             if f.startswith(CODE_PREFIXES) or f in CODE_EXACT]
    if needs and "CHANGELOG.md" not in changed:
        if all_dependabot(base):
            print("Guard CHANGELOG: dilewati - seluruh commit non-merge "
                  "pada rentang ini authored dependabot[bot] (PR bot murni, "
                  "termasuk yang di-merge manual).")
            return 0
        print("::error::Perubahan kode (app/src/main/, app/src/test/, "
              "app/src/androidTest/, "
              "remote.src.html, berkas Gradle, gradle.properties, "
              "proguard-rules.pro, scripts/, tools/, gradle/, .github/, "
              ".githooks/, docs/) wajib menyertakan update CHANGELOG.md")
        print("\n".join(needs))
        return 1
    print("Guard CHANGELOG: OK")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
