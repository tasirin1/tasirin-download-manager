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
import html as _html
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
    # Konfigurasi berdampak perilaku di luar awalan kode (issue
    # #2326): google-services.json mengubah layanan Firebase
    # aplikasi, .editorconfig mengubah format kode repo.
    "app/google-services.json",
    ".editorconfig",
    # Skrip wrapper akar (issue #2525): gradlew/gradlew.bat adalah
    # pintu eksekusi build/CI, tetapi awalan "gradle/" hanya
    # menaungi direktori gradle/ sehingga keduanya lolos tanpa
    # entri CHANGELOG.
    "gradlew",
    "gradlew.bat",
)
# Skrip build Gradle di mana pun (issue #2326): baru.kts di akar
# dulu di luar cakupan karena hanya dua nama persis yang dikenal.
# Berkas kode/skrip di mana pun (issue #3024): build.sh/release.py
# di akar dan script/x.sh/tools2/x.py di direktori baru lolos
# karena awalan hanya scripts/+tools/; ekstensi kode adalah kode
# di direktori mana pun ia berada.
CODE_SUFFIXES = (
    ".kts", ".gradle", ".bzl", ".py", ".sh", ".bash", ".zsh",
    ".js", ".mjs", ".cjs", ".ts", ".tsx", ".jsx", ".kt", ".java",
    ".rb", ".go", ".rs", ".php", ".pl", ".pm", ".c", ".h", ".cpp",
    ".cc", ".hpp", ".swift", ".cs", ".scala", ".groovy", ".lua",
    ".dart", ".vue", ".svelte", ".html", ".htm", ".css", ".scss",
    # Skrip/konfigurasi tetangga (issue #3069).
    ".ps1", ".psm1", ".bat", ".cmd", ".fish", ".awk", ".tf",
    ".tfvars", ".nix", ".mk", ".cmake", ".spec", ".toml",
    ".properties", ".lock", ".yml", ".yaml",
)
# Nama berkas berdampak build/rilis di direktori mana pun (issue
# #2794): daftar nama persis di akar/app tak digeneralisasi ke
# modul baru, jadi lib/gradle.properties dan kawan-kawannya lolos
# tanpa entri. .gitmodules paling tajam: submodule adalah sumber
# kode eksternal yang ikut build. Perbandingan tak peka huruf dan
# ekosistem tetangga ikut (issue #2855): GNU make menerima
# makefile/GNUmakefile, dockerfile huruf kecil sama berdampaknya,
# dan berkas build Go/Rust/PHP/Ruby/Python/Meson/Bazel/CI lain
# mengubah build/rilis yang sama bila modul non-Android masuk.
CODE_BASENAMES = {
    "gradle.properties", "proguard-rules.pro",
    "consumer-rules.pro", "libs.versions.toml",
    "gradle-wrapper.properties", "google-services.json",
    ".editorconfig", "gradlew", "gradlew.bat",
    "AndroidManifest.xml", "package.json", "package-lock.json",
    "yarn.lock", "pnpm-lock.yaml", "Dockerfile", "Makefile",
    "CMakeLists.txt", ".gitmodules", ".gitattributes",
    "docker-compose.yml", "docker-compose.yaml",
    "GNUmakefile", "go.mod", "go.sum", "Cargo.toml", "Cargo.lock",
    "composer.json", "composer.lock", "Gemfile", "Gemfile.lock",
    "requirements.txt", "pyproject.toml", "Pipfile",
    "Pipfile.lock", "poetry.lock", "meson.build", "BUILD.bazel",
    "MODULE.bazel", "WORKSPACE.bazel", ".gitlab-ci.yml",
    "Jenkinsfile", "local.properties", "keystore.properties",
    # Nama kanonis tetangga yang terlewat perluasan sebelumnya
    # (issue #2925): Containerfile padanan Dockerfile, BUILD/
    # WORKSPACE polos Bazel, dan berkas build/CI ekosistem lain
    # yang sama berdampaknya bila masuk modul mana pun.
    "Containerfile", "BUILD", "WORKSPACE", "Justfile",
    ".justfile", "Taskfile.yml", "Taskfile.yaml", "Earthfile",
    "Tiltfile", "Podfile", "Rakefile", "flake.nix",
    "default.nix", "shell.nix", "build.zig", "build.zig.zon",
    "azure-pipelines.yml", "azure-pipelines.yaml",
    "bitbucket-pipelines.yml", ".travis.yml", "mix.exs",
    "SConstruct", "Vagrantfile", "Brewfile", "devcontainer.json",
    # Tetangga langsung perluasan sebelumnya (issue #2967):
    # varian yaml/dotfile/override nama CI dan compose yang sama
    # berdampaknya; varian ber-sufiks ditangani pola di
    # _butuh_changelog.
    "bitbucket-pipelines.yaml", "compose.yml", "compose.yaml",
    ".devcontainer.json", ".appveyor.yml", "appveyor.yml",
    "appveyor.yaml", ".drone.yml", ".drone.yaml",
    "cloudbuild.yaml", "cloudbuild.yml", ".gitlab-ci.yaml",
    ".travis.yaml", "devcontainer.yaml", "devcontainer.yml",
    # Berdampak build/lint di luar daftar sebelumnya (issue
    # #3024): konfigurasi lint Android, preset CMake, workspace
    # Go, toolchain Rust, Deno, Bazel, fastlane, dan konfigurasi
    # perkakas JS/TS/detekt.
    "lint.xml", "lint-baseline.xml", "CMakePresets.json",
    "CMakeUserPresets.json", "go.work", "go.work.sum",
    "rust-toolchain.toml", "rust-toolchain", "deno.json",
    "deno.jsonc", "deno.lock", ".bazelrc", ".bazelversion",
    "Appfile", "Matchfile", "Gymfile", "Scanfile", "Snapfile",
    "tsconfig.json", "jsconfig.json", ".eslintrc",
    ".eslintrc.json", ".eslintrc.yml", ".eslintrc.yaml",
    ".prettierrc", "babel.config.json", "detekt.yml",
    "detekt.yaml",
    # Berdampak build/gerbang tetangga (issue #3069).
    "pom.xml", "build.xml", "settings.xml", "Fastfile",
    "Pluginfile", "Deliverfile", ".gitleaks.toml",
    "sonar-project.properties", "codecov.yml", "renovate.json",
    ".renovaterc", ".pre-commit-config.yaml", "lefthook.yml",
    ".gitignore", ".dockerignore", ".npmrc", ".nvmrc",
    ".tool-versions", "mise.toml", "Procfile", "PKGBUILD",
    "uv.lock", ".prettierrc.json", ".babelrc",
}
_CODE_BASENAMES_RENDAH = {nama.lower() for nama in CODE_BASENAMES}


def _butuh_changelog(path: str) -> bool:
    # Modul/source-set baru (issue #2727): awalan tetap hanya
    # menaungi app/src/{main,test,androidTest}, jadi modul baru
    # (lib/src/main/...) dan source set lain (app/src/debug/,
    # app/src/release/) lolos tanpa entri. Segmen src/ di mana pun
    # adalah kode, begitu pula buildSrc/ dan fastlane/ yang
    # mengubah build/rilis.
    nama = path.rsplit("/", 1)[-1]
    rendah = nama.lower()
    return bool(path.startswith(CODE_PREFIXES) or path in CODE_EXACT
            or rendah.endswith(CODE_SUFFIXES)
            or rendah in _CODE_BASENAMES_RENDAH
            or rendah.startswith(("dockerfile.", "dockerfile-",
                                  "containerfile.",
                                  "containerfile-"))
            # Varian ber-sufiks nama build kanonis (issue #2967):
            # Justfile.dev, Earthfile.dev, Tiltfile.dev,
            # Taskfile.dist.yml, docker-compose.override.yml,
            # compose.override.yaml sama berdampaknya dengan
            # nama polosnya.
            or re.fullmatch(
                r"(justfile|earthfile|tiltfile|makefile|rakefile|"
                r"podfile|brewfile|vagrantfile|jenkinsfile|gemfile|"
                r"sconstruct)[.-].+", rendah)
            or re.fullmatch(
                r"(taskfile|docker-compose|compose|"
                r"bitbucket-pipelines|azure-pipelines|cloudbuild)"
                r"([.-][^/]+)?\.(yml|yaml)", rendah)
            or "/.circleci/" in path or path.startswith(".circleci/")
            or "/.buildkite/" in path
            or path.startswith(".buildkite/")
            or rendah.endswith((".dockerfile", ".containerfile",
                                 ".pro"))
            or re.fullmatch(
                r"(?:.*[-_])?lint(?:[-_].*)?\.xml", rendah)
            or re.fullmatch(
                r"\.(?:prettierrc|babelrc|eslintrc|stylelintrc)"
                r"(\..+)?", rendah)
            or "/.husky/" in path or path.startswith(".husky/")
            or "/src/" in path or path.startswith("src/")
            # buildSrc/fastlane/.cargo di modul mana pun (issue
            # #3024), bukan hanya di akar.
            or "/buildSrc/" in path or "/fastlane/" in path
            or "/.cargo/" in path
            or path.startswith(("buildSrc/", "fastlane/",
                                ".cargo/")))


def _gaya_menyembunyikan(tag: str) -> bool:
    """Style inline wadah menyembunyikan isinya (issue #2793).

    Model gerbang memperlakukan style penyembunyi sebagai tak
    ter-render; varian CSS tetangga wajib ikut: opacity 0%/0.0/
    !important, font-size 0, escape dan komentar CSS di dalam
    nilai, warna transparan, skala/clip nol, kotak nol ber-
    overflow hidden, dan posisi/indent jauh di luar layar.
    Deklarasi dinilai per properti sesudah komentar dibuang dan
    escape CSS di-decode, bukan substring mentah."""
    cocok = re.search(
        r"\bstyle\s*=\s*(?:\"([^\"]*)\"|'([^']*)'|([^\s>]+))", tag)
    if not cocok:
        return False
    gaya = next(g for g in cocok.groups() if g is not None)
    gaya = re.sub(r"/\*.*?\*/", "", gaya, flags=re.S)

    def dekode_escape(m):
        if m.group(1):
            try:
                return chr(int(m.group(1), 16))
            except (ValueError, OverflowError):
                return m.group(0)
        return m.group(2)

    gaya = re.sub(r"\\(?:([0-9a-f]{1,6})\s?|(.))", dekode_escape,
                  gaya, flags=re.S)
    # Cascade !important (issue #2853): deklarasi penting
    # mengalahkan deklarasi normal sesudahnya, jadi
    # display:none!important;display:block tetap tersembunyi —
    # dict penimpa-duplikat lama menyimpan block terakhir dan
    # bullet di dalamnya terhitung entri terlihat.
    deklarasi = {}
    for bagian in gaya.split(";"):
        prop, sep, isi = bagian.partition(":")
        if not sep:
            continue
        prop = prop.strip().lower()
        penting = bool(re.search(r"!\s*important\s*$", isi.strip()))
        isi = re.sub(r"\s*!\s*important\s*$", "", isi.strip())
        lama = deklarasi.get(prop)
        if lama is None or penting or not lama[1]:
            deklarasi[prop] = (isi, penting)

    def nilai(prop):
        entri = deklarasi.get(prop)
        return entri[0] if entri else None

    def hitung(teks):
        # Evaluator aritmetika CSS terbatas (issue #2924):
        # calc(1 - 1), min(0,1), clamp(0,0,1) bernilai nol sama
        # seperti calc(0) (#2853). Hanya angka ber-satuan opsional,
        # + - * /, kurung, dan calc/min/max/clamp; bentuk lain
        # (var(), satuan campuran tak dikenal) None = tak dinilai.
        # var() di-resolve dari custom property se-deklarasi atau
        # fallback-nya (issue #2966): opacity:var(--o,0) dan
        # --o:0;opacity:var(--o) sama nolnya dengan opacity:0.
        teks = teks or ""
        for _ in range(5):
            cocok_var = re.search(r"var\(\s*(--[a-z0-9-]+)\s*"
                                  r"(?:,([^()]*))?\)", teks)
            if not cocok_var:
                break
            pengganti = nilai(cocok_var.group(1))
            if pengganti is None:
                pengganti = cocok_var.group(2)
            if pengganti is None:
                return None
            teks = (teks[:cocok_var.start()] + pengganti
                    + teks[cocok_var.end():])
        rapat = teks.replace(" ", "")
        token = re.findall(
            r"\d+(?:\.\d*)?(?:e[+-]?\d+)?|\.\d+(?:e[+-]?\d+)?|[a-z%]+|[()+\-*/,]", rapat)
        if "".join(token) != rapat or not token:
            return None
        posisi = [0]

        def lihat():
            return token[posisi[0]] if posisi[0] < len(token) \
                else None

        def ambil():
            kini = lihat()
            posisi[0] += 1
            return kini

        def ekspresi():
            nilai = suku()
            while nilai is not None and lihat() in ("+", "-"):
                op = ambil()
                kanan = suku()
                if kanan is None:
                    return None
                nilai = nilai + kanan if op == "+" \
                    else nilai - kanan
            return nilai

        def suku():
            nilai = faktor()
            while nilai is not None and lihat() in ("*", "/"):
                op = ambil()
                kanan = faktor()
                if kanan is None or (op == "/" and kanan == 0):
                    return None
                nilai = nilai * kanan if op == "*" \
                    else nilai / kanan
            return nilai

        def faktor():
            kini = ambil()
            if kini is None:
                return None
            if kini in ("+", "-"):
                nilai = faktor()
                return None if nilai is None else (
                    nilai if kini == "+" else -nilai)
            if kini == "(":
                nilai = ekspresi()
                return nilai if ambil() == ")" else None
            if re.fullmatch(
                    r"\d+(?:\.\d*)?(?:e[+-]?\d+)?"
                    r"|\.\d+(?:e[+-]?\d+)?", kini):
                if lihat() and re.fullmatch(r"[a-z%]+", lihat()):
                    ambil()  # satuan: nol tetap nol satuan apa pun
                return float(kini)
            if kini in ("calc", "min", "max", "clamp", "round",
                        "mod", "rem", "pow", "sqrt", "hypot",
                        "sin", "cos", "tan", "abs", "sign",
                        "log", "exp") and lihat() == "(":
                ambil()
                # Strategi round() (up/down/nearest/to-zero)
                # bukan angka: lewati token katanya.
                if kini == "round" and lihat() in (
                        "up", "down", "nearest", "to-zero"):
                    ambil()
                    if ambil() != ",":
                        return None
                argumen = [ekspresi()]
                while lihat() == ",":
                    ambil()
                    argumen.append(ekspresi())
                if ambil() != ")" or None in argumen:
                    return None
                # Fungsi matematika CSS modern (issue #2966):
                # round(0.4,1)/mod(1,1)/sin(0)/pow(0,2) bernilai
                # nol sama seperti calc(0).
                import math
                try:
                    if kini == "calc":
                        return argumen[0] if len(argumen) == 1 \
                            else None
                    if kini == "min":
                        return min(argumen)
                    if kini == "max":
                        return max(argumen)
                    if kini == "clamp":
                        if len(argumen) != 3:
                            return None
                        return max(argumen[0],
                                   min(argumen[1], argumen[2]))
                    if kini == "round":
                        langkah = argumen[1] if len(argumen) > 1 \
                            else 1
                        if langkah == 0:
                            return None
                        return round(argumen[0] / langkah) * langkah
                    if kini in ("mod", "rem"):
                        if len(argumen) != 2 or argumen[1] == 0:
                            return None
                        return argumen[0] % argumen[1] \
                            if kini == "mod" else math.fmod(
                                argumen[0], argumen[1])
                    if kini == "pow":
                        return math.pow(argumen[0], argumen[1]) \
                            if len(argumen) == 2 else None
                    if kini == "sqrt":
                        return math.sqrt(argumen[0])
                    if kini == "hypot":
                        return math.hypot(*argumen)
                    if kini in ("sin", "cos", "tan"):
                        return getattr(math, kini)(argumen[0])
                    if kini == "abs":
                        return abs(argumen[0])
                    if kini == "sign":
                        return (argumen[0] > 0) - (argumen[0] < 0)
                    if kini == "log":
                        return math.log(*argumen)
                    if kini == "exp":
                        return math.exp(argumen[0])
                except (ValueError, OverflowError, IndexError):
                    return None
            return None

        hasil_hitung = ekspresi()
        return hasil_hitung if posisi[0] == len(token) else None

    def nol(teks):
        # Bentuk nol persis ber-calc (issue #2853):
        # opacity:calc(0) sama tersembunyinya dengan opacity:0.
        rapat = (teks or "").replace(" ", "")
        while rapat.startswith("calc(") and rapat.endswith(")"):
            rapat = rapat[5:-1]
        if bool(rapat) and bool(re.fullmatch(
                r"[+-]?(?:0+(?:\.0*)?|\.0+)(?:e[+-]?\d+)?"
                r"(?:%|px|em|rem|pt|pc|in|cm|mm|vh|vw|vmin|vmax|"
                r"ch|ex|lh)?", rapat)):
            return True
        nilai = hitung(teks)
        return nilai is not None and nilai == 0

    def jauh_negatif(teks):
        # left:calc(-9999px) sama jauhnya dengan -9999px polos
        # (issue #2966): nilai dihitung evaluator, bukan regex.
        hasil = hitung(teks)
        return hasil is not None and hasil <= -100

    if nilai("display") == "none" \
            or nilai("visibility") in ("hidden", "collapse") \
            or nilai("content-visibility") == "hidden":
        return True
    if nol(nilai("opacity")) or nol(nilai("font-size")):
        return True
    # Shorthand font (issue #2924): font:0/0 sans-serif dan
    # font:italic bold 0/1 serif menyembunyikan sama seperti
    # font-size:0 — ukuran adalah token sebelum garis miring
    # line-height (atau token panjang telanjang).
    for token_font in (nilai("font") or "").split():
        if nol(token_font.split("/", 1)[0]):
            return True
    # font:min(0px, 1px)/1 serif (issue #2966): ukuran berupa
    # fungsi ber-spasi terbelah token di atas; ekstrak fungsi
    # ukuran utuhnya lalu nilai nolnya.
    cocok_font = re.search(
        r"(?:min|max|clamp|calc)\([^)]*\)", nilai("font") or "")
    if cocok_font and nol(cocok_font.group(0)):
        return True
    # filter:opacity(0) (issue #2924) menyembunyikan sama
    # seperti opacity:0, termasuk di antara fungsi filter lain.
    saringan = (nilai("filter") or "").replace(" ", "")
    for cocok_opacity in re.finditer(r"opacity\(", saringan):
        dalam = 1
        akhir = cocok_opacity.end()
        while akhir < len(saringan) and dalam:
            if saringan[akhir] == "(":
                dalam += 1
            elif saringan[akhir] == ")":
                dalam -= 1
            akhir += 1
        if nol(saringan[cocok_opacity.end():akhir - 1]):
            return True
    # Warna teks transparan, termasuk -webkit-text-fill-color
    # yang menimpa color di mesin WebKit (issue #2924).
    for prop_warna in ("color", "-webkit-text-fill-color",
                       "text-fill-color"):
        warna = (nilai(prop_warna) or "").replace(" ", "")
        if warna in ("transparent", "#0000", "#00000000") \
                or re.fullmatch(
                    r"(?:rgba?|hsla?|oklch|oklab|lab|lch|hwb|color)"
                    r"\([^)]*[,/]0+(?:\.0*)?%?\)",
                    warna):
            return True
        # Alpha sesudah garis miring berupa calc/var (issue
        # #2966): rgb(0 0 0/calc(0)) transparan penuh.
        if "/" in warna and warna.endswith(")"):
            if nol(warna.rsplit("/", 1)[1][:-1]):
                return True
        # color-mix yang seluruh komponennya transparan/0%
        # (issue #2966) menghasilkan warna transparan penuh.
        if warna.startswith("color-mix(") and warna.endswith(")"):
            komponen = warna[len("color-mix("):-1].split(",")
            komponen = [k for k in komponen
                        if not k.startswith("in")]
            if komponen and all(
                    "transparent" in k
                    or re.search(r"(?<![\d.])0+(?:\.0*)?%", k)
                    for k in komponen):
                return True
    transform = (nilai("transform") or "").replace(" ", "")
    # Skala nol di sumbu mana pun (issue #2924): scale(0,1) dan
    # scale(1,0) meratakan elemen sama seperti scale(0);
    # scale3d/matrix dengan komponen sumbu nol juga.
    for cocok_skala in re.finditer(
            r"(scale(?:x|y|3d)?|matrix3d|matrix)\(", transform):
        dalam = 1
        akhir = cocok_skala.end()
        while akhir < len(transform) and dalam:
            if transform[akhir] == "(":
                dalam += 1
            elif transform[akhir] == ")":
                dalam -= 1
            akhir += 1
        # Belah argumen hanya di koma tingkat atas: argumen
        # min(0,1)/calc(...) memuat koma/kurung sendiri.
        argumen = []
        dalam_arg = 0
        awal_arg = cocok_skala.end()
        for indeks in range(cocok_skala.end(), akhir - 1):
            if transform[indeks] == "(":
                dalam_arg += 1
            elif transform[indeks] == ")":
                dalam_arg -= 1
            elif transform[indeks] == "," and dalam_arg == 0:
                argumen.append(transform[awal_arg:indeks])
                awal_arg = indeks + 1
        argumen.append(transform[awal_arg:akhir - 1])
        nama_fungsi = cocok_skala.group(1)
        if nama_fungsi == "matrix":
            argumen = argumen[:1] + argumen[3:4]
        elif nama_fungsi == "matrix3d":
            argumen = argumen[:1] + argumen[5:6]
        if any(nol(arg) for arg in argumen):
            return True
    for cocok_geser in re.finditer(
            r"translate(?:x|y|3d)?\(", transform):
        dalam = 1
        akhir = cocok_geser.end()
        while akhir < len(transform) and dalam:
            if transform[akhir] == "(":
                dalam += 1
            elif transform[akhir] == ")":
                dalam -= 1
            akhir += 1
        for arg in transform[cocok_geser.end():akhir - 1].split(","):
            hasil = hitung(arg)
            if hasil is not None and (hasil <= -100
                                      or hasil >= 1000):
                return True
    # Properti transform mandiri (issue #2966): scale:0,
    # translate:-9999px 0, zoom:0 menyembunyikan sama seperti
    # bentuk transform-nya.
    if nol(nilai("zoom")):
        return True
    for token_skala in re.split(r"[\s,]+", nilai("scale") or ""):
        if token_skala and nol(token_skala):
            return True
    for token_geser in re.split(r"[\s,]+",
                                nilai("translate") or ""):
        hasil = hitung(token_geser)
        if hasil is not None and (hasil <= -100 or hasil >= 1000):
            return True
    clip_path = (nilai("clip-path") or "").replace(" ", "")
    m = re.fullmatch(r"inset\((\d+(?:\.\d+)?)%[^)]*\)", clip_path)
    if (m and float(m.group(1)) >= 50) or clip_path in (
            "circle(0)", "circle(0%)", "ellipse(0 0)",
            "ellipse(0%0%)"):
        return True
    # clip-path modern (issue #2966): circle(0 at center) dan
    # polygon yang seluruh titiknya nol tak menyisakan area.
    if re.match(r"(?:circle|ellipse)\(0+(?:\.0*)?%?"
                r"(?:px|em|rem)?(?:at[^)]*)?\)", clip_path):
        return True
    cocok_poli = re.fullmatch(r"polygon\(([^)]*)\)", clip_path)
    if cocok_poli:
        angka = re.findall(r"-?\d+(?:\.\d+)?", cocok_poli.group(1))
        if angka and all(float(a) == 0 for a in angka):
            return True
    if re.fullmatch(r"(?:rect|xywh)\(0[^)]*\)", clip_path) and \
            all(float(a) == 0 for a in re.findall(
                r"-?\d+(?:\.\d+)?", clip_path)):
        return True
    if re.fullmatch(r"rect\(0[,\s]+0[,\s]+0[,\s]+0\)",
                    nilai("clip") or ""):
        return True
    if any(nilai(prop) in ("hidden", "clip") for prop in (
            "overflow", "overflow-x", "overflow-y")) and (
            nol(nilai("height")) or nol(nilai("width"))
            or nol(nilai("max-height")) or nol(nilai("max-width"))):
        return True
    # Margin jauh negatif (issue #2966) menggeser wadah keluar
    # layar sama seperti left jauh pada posisi absolut.
    for prop_margin in ("margin-left", "margin-right",
                        "margin-top", "margin-bottom"):
        if jauh_negatif(nilai(prop_margin)):
            return True
    for token_margin in (nilai("margin") or "").split():
        if jauh_negatif(token_margin):
            return True
    if nilai("position") in ("absolute", "fixed") and (
            jauh_negatif(nilai("left"))
            or jauh_negatif(nilai("top"))
            or jauh_negatif(nilai("right"))
            or jauh_negatif(nilai("bottom"))):
        return True
    return jauh_negatif(nilai("text-indent"))


def _baris_terlihat(lines):
    """(nomor, baris) yang ter-render Markdown (issue #2525,
    diperluas #2606 dan #2655): pagar kode tingkat-blok, komentar
    HTML di mana pun ia membuka, dan isi wadah tersembunyi
    (<details>, <template>, tag ber-atribut hidden, atau gaya
    display:none/visibility:hidden) dilewati — bullet di dalamnya
    tak ter-render sebagai entri terbuka, jadi tak boleh
    terhitung. Tag pembuka yang terpecah baris (<details lalu
    open> di baris berikut) digabung dulu. Penanda di dalam
    rentang kode inline adalah teks, bukan pembuka. Pagar penutup
    wajib sejenis dan sepanjang pembukanya."""
    # Gabung tag yang terpecah baris agar pola tag mengenalinya.
    gabung = []
    for nomor, line in enumerate(lines, 1):
        if gabung and re.search(
                r"<[a-zA-Z][a-zA-Z0-9-]*(?:\s[^>]*)?$", gabung[-1][1]) \
                and ">" not in gabung[-1][1].rsplit("<", 1)[-1]:
            gabung[-1] = (gabung[-1][0], gabung[-1][1] + " " + line)
        else:
            gabung.append((nomor, line))
    pagar = None
    dalam_komentar = False
    tumpukan_sembunyi = []
    # Atribut berkutip boleh memuat > (issue #2722): pola tag lama
    # berhenti pada > pertama di dalam kutip sehingga atribut
    # sesudahnya (hidden) tak pernah terlihat penilai.
    pola_tag = re.compile(
        r"<!--|-->|</?([a-zA-Z][a-zA-Z0-9-]*)\b"
        r"(?:[^>\"']|\"[^\"]*\"|'[^']*')*>")
    pola_kode = re.compile(r"(`+)(?:(?!\1).)*?\1")
    for nomor, line in gabung:
        if pagar is not None:
            cocok = re.match(r" {0,3}(`{3,}|~{3,})\s*$", line)
            if cocok and cocok.group(1)[0] == pagar[0] \
                    and len(cocok.group(1)) >= pagar[1]:
                pagar = None
            continue
        if not dalam_komentar and not tumpukan_sembunyi:
            cocok = re.match(r" {0,3}(`{3,}|~{3,})", line)
            if cocok:
                pagar = (cocok.group(1)[0], len(cocok.group(1)))
                continue
        terlihat = []
        # script/style/textarea hanya wadah bila membuka blok di
        # awal baris (CommonMark HTML block tipe 1): sebutan inline
        # di prosa bullet ("blok <style>") bukan pembuka wadah dan
        # tak boleh menelan sisa berkas (issue #2722).
        di_awal_baris = True
        posisi = 0
        segmen = []
        for cocok_kode in pola_kode.finditer(line):
            if cocok_kode.start() > posisi:
                segmen.append((line[posisi:cocok_kode.start()], False))
            segmen.append((cocok_kode.group(0), True))
            posisi = cocok_kode.end()
        if posisi < len(line):
            segmen.append((line[posisi:], False))
        for teks, kode in segmen:
            if kode:
                if teks.strip():
                    di_awal_baris = False
                if not dalam_komentar and not tumpukan_sembunyi:
                    terlihat.append(teks)
                continue
            sisa = teks
            while sisa:
                cocok = pola_tag.search(sisa)
                if not cocok:
                    if not dalam_komentar and not tumpukan_sembunyi:
                        terlihat.append(sisa)
                    break
                tag = cocok.group(0)
                rendah = tag.lower()
                sebelum = sisa[:cocok.start()]
                if sebelum.strip():
                    di_awal_baris = False
                if not dalam_komentar and not tumpukan_sembunyi:
                    terlihat.append(sebelum)
                if dalam_komentar:
                    if tag == "-->":
                        dalam_komentar = False
                elif tag == "<!--":
                    dalam_komentar = True
                elif tag != "-->":
                    nama = cocok.group(1).lower()
                    if rendah.startswith("</"):
                        if nama in tumpukan_sembunyi:
                            while tumpukan_sembunyi:
                                if tumpukan_sembunyi.pop() == nama:
                                    break
                    elif nama not in (
                            "area", "base", "br", "col", "embed",
                            "hr", "img", "input", "link", "meta",
                            "param", "source", "track", "wbr") and (
                            # Slash penutup pada elemen non-void
                            # diabaikan HTML (<div hidden/> tetap
                            # terbuka, issue #2722); entitas HTML
                            # di atribut di-decode dulu (hid&#100;en,
                            # display&#58;none); isi script/style/
                            # textarea tak ter-render sebagai entri.
                            nama in ("details", "template")
                            or (di_awal_baris and nama in (
                                "script", "style", "textarea"))
                            or re.search(r"\bhidden\b",
                                         _html.unescape(rendah))
                            or _gaya_menyembunyikan(
                                _html.unescape(rendah))):
                        tumpukan_sembunyi.append(nama)
                sisa = sisa[cocok.end():]
        hasil = "".join(terlihat)
        if hasil.strip():
            yield nomor, hasil


def _bullet_unreleased(lines) -> dict:
    """Bullet tingkat-atas seksi [Unreleased]: judul tebal -> baris.

    Judul = teks di antara ** pertama; bullet tanpa judul tebal
    memakai seluruh barisnya sebagai kunci. Bullet di dalam
    komentar HTML/pagar kode tak terhitung (issue #2525)."""
    bullets = {}
    in_unreleased = False
    for _nomor, line in _baris_terlihat(lines):
        if re.match(r"##\s", line):
            in_unreleased = bool(re.match(
                r"##\s+\[?Unreleased\]?(?:\s|[-\u2013\u2014:]|$)",
                line.strip()))
            continue
        if not in_unreleased or not re.match(r"[-*+]\s+\S", line):
            continue
        cocok = re.search(r"\*\*(.+?)\*\*", line)
        judul = cocok.group(1).strip() if cocok else line.strip()
        bullets.setdefault(judul, line.strip())
    return bullets


def _isi_changelog(rev):
    """Baris CHANGELOG.md pada rev git, atau working tree bila None.
    None bila tak terbaca (gagal-tertutup di pemanggil)."""
    if rev is None:
        try:
            return open("CHANGELOG.md", encoding="utf-8").read().splitlines()
        except (OSError, UnicodeDecodeError):
            return None
    proc = subprocess.run(
        ["git", "show", rev + ":CHANGELOG.md"],
        capture_output=True, text=True)
    if proc.returncode != 0:
        return None
    return proc.stdout.splitlines()


def _changelog_substantif(*diff_args) -> bool:
    """CHANGELOG mendapat entri BARU di [Unreleased] (issue #2496)?

    Dulu baris tambahan apa pun di mana pun (prosa di ekor berkas,
    typo di seksi rilis lama) meloloskan perubahan kode. Kini wajib
    ada bullet tingkat-atas berjudul tebal di seksi [Unreleased]
    versi baru yang judulnya belum ada di [Unreleased] versi lama
    dan barisnya belum ada di mana pun pada versi lama — salinan
    bullet lama dan suntingan kecil bullet lama bukan entri baru.
    Gagal membaca salah satu versi = tidak substantif
    (gagal-tertutup)."""
    if len(diff_args) == 1:
        lama_rev, baru_rev = diff_args[0], None
    elif len(diff_args) == 2:
        lama_rev, baru_rev = diff_args
    else:
        return False
    lama = _isi_changelog(lama_rev)
    baru = _isi_changelog(baru_rev)
    if lama is None or baru is None:
        return False
    return _ada_bullet_baru(lama, baru)


def _sisa_bullet(baris: str) -> str:
    """Isi bullet sesudah penanda dan judul tebal pertamanya,
    ternormalisasi spasi (issue #2525)."""
    sisa = re.sub(r"^[-*+]\s+", "", baris.strip())
    sisa = re.sub(r"\*\*.+?\*\*", "", sisa, count=1)
    return re.sub(r"\s+", " ", sisa).strip(" -—–:")


def _ada_bullet_baru(lama, baru) -> bool:
    bullet_lama = _bullet_unreleased(lama)
    baris_lama = {line.strip() for line in lama}
    # Mengganti judul tebal bullet lama bukan entri baru (issue
    # #2525): sisa isi yang sama persis dengan bullet lama berarti
    # hanya judulnya yang diganti, tanpa entri yang menjelaskan
    # perubahan kode yang menyertainya.
    # Sisa dibandingkan ke SEMUA bullet lama, bukan hanya
    # [Unreleased]: menyalin bullet rilis lama lalu mengganti
    # judulnya juga bukan entri baru (issue #2655).
    sisa_lama = {_sisa_bullet(baris)
                 for _n, baris in _baris_terlihat(lama)
                 if re.match(r"[-*+]\s+\S", baris)}
    for judul, baris in _bullet_unreleased(baru).items():
        if judul not in bullet_lama and baris not in baris_lama \
                and "**" in baris \
                and _sisa_bullet(baris) not in sisa_lama:
            return True
    return False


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


def _rujukan_issue(line: str) -> set:
    """Nomor issue yang dirujuk satu baris changelog (issue #2325).

    Bentuk yang dinilai: #N, #N<huruf> (mis. #1a — token hex
    sepanjang warna CSS 3/4/6/8 tetap dikecualikan agar #55F57C
    tak tertuduh), dan tautan penuh .../issues/N atau .../pull/N.
    Nomor dinormalkan ke int agar #01 dan #1 rujukan yang sama.
    Token angka murni 6/8 digit tetap disaring sebagai warna hex
    numerik (issue #1833, diterima sadar)."""
    # Rujukan di span kode backtick bukan rujukan issue
    # (issue #2390): contoh `#1` di prosa tak mengonsumsi ambang.
    line = re.sub(r"(`+).*?\1", " ", line)
    refs = set()
    for token in re.findall(r"#([0-9A-Fa-f]+)(?![0-9A-Za-z])", line):
        cocok = re.match(r"\d+", token)
        if not cocok:
            continue
        digits = cocok.group(0)
        if token.isdigit():
            if len(token) not in (6, 8) and int(token) > 0:
                refs.add(int(token))
        elif len(token) not in (3, 4, 6, 8):
            refs.add(int(digits))
    for nomor in re.findall(r"/(?:issues|pull)/(\d+)(?![0-9A-Za-z])", line):
        refs.add(int(nomor))
    return refs


def check_unreleased_bullets(lines) -> str | None:
    """Satu bullet [Unreleased] = satu entri (issue #1531): bullet
    dengan LEBIH DARI 3 rujukan issue BERBEDA digagalkan sebagai
    entri menyatu. Hanya seksi [Unreleased] yang dinilai.

    Cakupan diperluas issue #2325: judul seksi bersufiks
    (## [Unreleased] - gabungan) tetap dikenali; entri paragraf,
    bullet * / + / bersarang, lanjutan sesudah baris kosong, dan
    rujukan di judul ### ikut dinilai — sebelumnya semua bentuk
    itu lolos karena penghitung hanya kenal bullet "- " kolom 0
    dalam seksi berjudul persis. Baris kosong TIDAK lagi mengakhiri
    blok: lanjutan entri sesudahnya tetap milik entri yang sama
    sampai bullet tingkat-atas/heading berikutnya. Warna hex
    (#55F57C, #111111) tetap bukan rujukan."""
    in_unreleased = False
    block_refs: set = set()
    block_start = 0

    def vonis_blok():
        if len(block_refs) > 3:
            return ("entri [Unreleased] baris " + str(block_start) +
                    " memuat " + str(len(block_refs)) + " rujukan issue "
                    "berbeda (" +
                    ", ".join("#" + str(r) for r in sorted(block_refs)) +
                    ") — satu bullet wajib satu entri; entri "
                    "menyatu terdeteksi (issue #1531)")
        return None


    for lineno, line in _baris_terlihat(lines):
        if re.match(r"##\s", line):
            gagal = vonis_blok()
            if gagal:
                return gagal
            block_refs, block_start = set(), 0
            in_unreleased = bool(re.match(
                r"##\s+\[?Unreleased\]?(?:\s|[-–—:]|$)", line.strip()))
            if in_unreleased:
                # Rujukan di judul seksi sendiri ikut dinilai.
                refs = _rujukan_issue(line)
                if refs:
                    block_refs, block_start = refs, lineno
            continue
        if not in_unreleased:
            continue
        if re.match(r"#{3,}\s", line):
            # Judul sub-seksi: blok sendiri, tak membebani entri
            # sebelumnya dan tak jadi tempat persembunyian.
            gagal = vonis_blok()
            if gagal:
                return gagal
            block_refs, block_start = _rujukan_issue(line), lineno
            continue
        if re.match(r"[-*+]\s", line):
            # Bullet tingkat-atas mengakhiri entri sebelumnya.
            gagal = vonis_blok()
            if gagal:
                return gagal
            block_refs, block_start = _rujukan_issue(line), lineno
            continue
        if not line.strip():
            # Baris kosong tak mengakhiri blok (issue #2325).
            continue
        # Bullet bersarang, lanjutan, dan entri paragraf: semua
        # milik blok berjalan; paragraf pertama membuka blok.
        if not block_start:
            block_start = lineno
        block_refs |= _rujukan_issue(line)
    return vonis_blok()


def induk_pertama_head():
    proc = subprocess.run(
        ["git", "rev-parse", "--verify", "--quiet", "HEAD^"],
        capture_output=True)
    return "HEAD^" if proc.returncode == 0 else \
        "4b825dc642cb6eb9a060e54bf8d69288fbee4904"


def head_commit_files():
    # Berkas yang diubah commit HEAD terhadap induk pertamanya
    # (issue #1991): satu-satunya diff yang bisa dinilai mode
    # --tanpa-base-ok tanpa base rentang. Commit gabung dinilai
    # terhadap induk pertama, jadi isi cabang yang digabung ikut
    # terhitung; commit akar tanpa induk dibandingkan terhadap
    # pohon kosong. Mengembalikan None bila git gagal (fail-closed).
    return git_status_paths(induk_pertama_head(), "HEAD")


def _self_test() -> int:
    """Matriks guard CHANGELOG (issue #2525): cakupan gradlew,
    bullet komentar/pagar tak terhitung, retitle bukan entri baru."""
    gagal = []

    def harap(nama, dapat, mau):
        if dapat != mau:
            gagal.append(f"{nama}: dapat {dapat!r}, harap {mau!r}")

    for path, mau in (("gradlew", True), ("gradlew.bat", True),
                      ("foo.kts", True), ("README.md", False),
                      ("lib/src/main/java/X.kt", True),
                      ("app/src/debug/java/X.kt", True),
                      ("app/src/release/res/values/x.xml", True),
                      ("buildSrc/src/main/kotlin/X.kt", True),
                      ("fastlane/Fastfile", True),
                      ("docs/src-catatan.md", True),
                      # Nama berdampak build di modul mana pun
                      # (issue #2794) + kontrol dokumentasi.
                      ("lib/gradle.properties", True),
                      ("lib/proguard-rules.pro", True),
                      ("lib/consumer-rules.pro", True),
                      ("lib/gradle/libs.versions.toml", True),
                      (".gitmodules", True),
                      (".gitattributes", True),
                      ("package.json", True),
                      ("Dockerfile", True),
                      ("docker/Dockerfile.dev", True),
                      ("lib/google-services.json", True),
                      # Varian huruf + ekosistem tetangga (#2855).
                      ("makefile", True), ("GNUmakefile", True),
                      ("dockerfile", True),
                      ("dockerfile.dev", True),
                      ("Dockerfile-dev", True),
                      ("go.mod", True), ("go.sum", True),
                      ("Cargo.toml", True), ("Cargo.lock", True),
                      ("composer.json", True), ("Gemfile", True),
                      ("requirements.txt", True),
                      ("pyproject.toml", True),
                      ("meson.build", True),
                      ("BUILD.bazel", True),
                      (".gitlab-ci.yml", True),
                      ("Jenkinsfile", True),
                      ("lib/local.properties", True),
                      ("lib/keystore.properties", True),
                      # Nama kanonis tetangga (issue #2925).
                      ("Containerfile", True),
                      ("lib/Containerfile", True),
                      ("containerfile.dev", True),
                      ("app.containerfile", True),
                      ("BUILD", True), ("lib/BUILD", True),
                      ("WORKSPACE", True), ("Justfile", True),
                      ("Taskfile.yml", True),
                      ("Earthfile", True), ("Tiltfile", True),
                      ("Podfile", True), ("Rakefile", True),
                      ("flake.nix", True), ("build.zig", True),
                      ("azure-pipelines.yml", True),
                      ("bitbucket-pipelines.yml", True),
                      (".travis.yml", True), ("mix.exs", True),
                      ("SConstruct", True),
                      ("Vagrantfile", True), ("Brewfile", True),
                      (".devcontainer/devcontainer.json", True),
                      # Tetangga nama build/CI (issue #2967).
                      ("bitbucket-pipelines.yaml", True),
                      ("compose.yml", True), ("compose.yaml", True),
                      ("docker-compose.override.yml", True),
                      ("lib/compose.override.yaml", True),
                      (".devcontainer.json", True),
                      (".circleci/config.yml", True),
                      (".buildkite/pipeline.yml", True),
                      (".appveyor.yml", True), ("appveyor.yml", True),
                      (".drone.yml", True), ("cloudbuild.yaml", True),
                      ("Taskfile.dist.yml", True),
                      ("Taskfile.local.yml", True),
                      ("Justfile.dev", True), ("Earthfile.dev", True),
                      ("Tiltfile.dev", True),
                      # Berdampak di luar daftar lama (issue #3024).
                      ("app/lint.xml", True),
                      ("app/lint-baseline.xml", True),
                      ("build.sh", True), ("release.py", True),
                      ("script/x.sh", True), ("tools2/x.py", True),
                      ("lib/buildSrc/x.kt", True),
                      ("lib/fastlane/Appfile", True),
                      ("CMakePresets.json", True),
                      ("go.work", True),
                      ("rust-toolchain.toml", True),
                      ("deno.json", True),
                      (".cargo/config.toml", True),
                      ("lib/x.bzl", True),
                      # Tetangga berdampak (issue #3069).
                      ("x.ps1", True), ("x.bat", True),
                      ("x.cmd", True), ("x.fish", True),
                      ("x.awk", True), ("pom.xml", True),
                      ("build.xml", True), ("settings.xml", True),
                      ("Fastfile", True), ("Pluginfile", True),
                      ("Deliverfile", True),
                      (".gitleaks.toml", True),
                      ("sonar-project.properties", True),
                      ("codecov.yml", True), ("renovate.json", True),
                      (".pre-commit-config.yaml", True),
                      ("lefthook.yml", True),
                      (".husky/pre-commit", True),
                      (".gitignore", True), (".dockerignore", True),
                      (".gitattributes", True), (".npmrc", True),
                      (".nvmrc", True), (".tool-versions", True),
                      ("mise.toml", True), ("main.tf", True),
                      ("x.nix", True), ("Procfile", True),
                      ("PKGBUILD", True), ("x.spec", True),
                      ("x.mk", True), ("x.cmake", True),
                      ("uv.lock", True), (".prettierrc.json", True),
                      (".babelrc", True), ("my-lint.xml", True),
                      ("lint_foo.xml", True),
                      ("lib/README.md", False),
                      ("LICENSE", False)):
        harap(f"cakupan {path}", _butuh_changelog(path), mau)
    lama = ["## [Unreleased]",
            "- **fix(a): lama** -- isi lama yang menjelaskan."]
    for nama, tambahan, mau in (
            ("bullet baru",
             ["- **fix(b): baru** -- isi baru yang menjelaskan."], True),
            ("retitle bullet lama",
             ["- **fix(b): judul diganti** -- isi lama yang menjelaskan."],
             False),
            ("bullet komentar HTML",
             ["<!--", "- **fix(b): sembunyi** -- isi baru.", "-->"],
             False),
            ("bullet komentar sebaris",
             ["<!-- - **fix(b): sembunyi** -- isi baru. -->"], False),
            ("bullet pagar kode",
             ["```", "- **fix(b): sembunyi** -- isi baru.", "```"],
             False),
            ("bullet pagar tilde",
             ["~~~md", "- **fix(b): sembunyi** -- isi baru.", "~~~"],
             False),
            ("bullet komentar tengah baris",
             ["teks <!--", "- **fix(b): sembunyi** -- isi baru.", "-->"],
             False),
            ("bullet komentar indentasi 4",
             ["    <!--", "- **fix(b): sembunyi** -- isi baru.", "-->"],
             False),
            ("bullet dalam details",
             ["<details>", "- **fix(b): sembunyi** -- isi baru.",
              "</details>"], False),
            ("bullet sesudah details tutup",
             ["<details><summary>x</summary>", "</details>",
              "- **fix(b): baru** -- isi baru yang menjelaskan."], True),
            ("komentar dalam details tak menutup details",
             ["<details>", "<!-- </details> -->",
              "- **fix(b): sembunyi** -- isi baru.", "</details>"], False),
            ("penanda komentar dalam kode inline",
             ["- **fix(b): baru** -- membahas `<!--` warisan."],
             True),
            ("bullet komentar inline ekor",
             ["- **fix(b): baru** -- isi baru. <!-- catatan -->"], True),
            ("salinan bullet lama", [lama[1]], False),
            ("sunting isi judul sama",
             ["- **fix(a): lama** -- isi diubah total."], False)):
        harap(nama, _ada_bullet_baru(lama, lama + tambahan), mau)
    for nama, tambahan in (
            ("bullet div hidden",
             ["<div hidden>", "- **fix(b): sembunyi** -- isi baru.",
              "</div>"]),
            ("bullet template",
             ["<template>", "- **fix(b): sembunyi** -- isi baru.",
              "</template>"]),
            ("bullet display none",
             ['<div style="display:none">',
              "- **fix(b): sembunyi** -- isi baru.", "</div>"]),
            ("bullet div hidden slash",
             ["<div hidden/>", "- **fix(b): sembunyi** -- isi baru.",
              "</div>"]),
            ("bullet hidden sesudah > berkutip",
             ['<div title=">" hidden>',
              "- **fix(b): sembunyi** -- isi baru.", "</div>"]),
            ("bullet display entitas",
             ['<div style="display&#58;none">',
              "- **fix(b): sembunyi** -- isi baru.", "</div>"]),
            ("bullet hidden entitas",
             ["<div hid&#100;en>",
              "- **fix(b): sembunyi** -- isi baru.", "</div>"]),
            ("bullet dalam script",
             ["<script>", "- **fix(b): sembunyi** -- isi baru.",
              "</script>"]),
            ("bullet dalam style",
             ["<style>", "- **fix(b): sembunyi** -- isi baru.",
              "</style>"]),
            ("bullet dalam textarea",
             ["<textarea>", "- **fix(b): sembunyi** -- isi baru.",
              "</textarea>"]),
            ("bullet opacity nol",
             ['<div style="opacity:0">',
              "- **fix(b): sembunyi** -- isi baru.", "</div>"]),
            ("bullet visibility collapse",
             ['<div style="visibility:collapse">',
              "- **fix(b): sembunyi** -- isi baru.", "</div>"]),
            ("bullet details terpecah",
             ["<details", "open>",
              "- **fix(b): sembunyi** -- isi baru.", "</details>"])):
        harap(nama, _ada_bullet_baru(lama, lama + tambahan), False)
    # Varian CSS penyembunyi tetangga (issue #2793) + kontrol
    # gaya terlihat yang tak boleh ikut tersembunyi.
    for gaya in ("opacity:0%", "opacity:.0", "opacity:0!important",
                 "font-size:0", "font-size:0px",
                 "display:\\6e one", "display:/**/none",
                 "color:transparent", "color:rgba(0,0,0,0)",
                 "height:0;overflow:hidden",
                 "width:0;overflow:hidden",
                 "transform:scale(0)", "clip-path:inset(100%)",
                 "clip:rect(0,0,0,0)",
                 "position:absolute;left:-9999px",
                 "text-indent:-9999px",
                 # Cascade !important + nol ber-calc (#2853).
                 "display:none!important;display:block",
                 "opacity:0!important;opacity:1",
                 "opacity:calc(0)", "opacity:calc(0%)",
                 "font-size:calc(0px)",
                 # Gaya penyembunyi tetangga (#2924).
                 "filter:opacity(0)", "filter:blur(2px)opacity(0%)",
                 "transform:scale(0,1)", "transform:scale(1,0)",
                 "transform:scale3d(1,0,1)",
                 "font:0/0 sans-serif",
                 "font:italic bold 0/1 serif",
                 "opacity:calc(1 - 1)", "opacity:min(0,1)",
                 "opacity:clamp(0,0,1)",
                 "-webkit-text-fill-color:transparent",
                 "color:rgb(0 0 0/0%)",
                 # Gaya CSS modern/tetangga (#2966).
                 "opacity:round(0.4,1)", "opacity:mod(1,1)",
                 "opacity:sin(0)", "opacity:pow(0,2)",
                 "opacity:var(--o,0)", "--o:0;opacity:var(--o)",
                 "color:oklch(0 0 0/0)", "color:lab(0 0 0/0)",
                 "color:rgb(0 0 0/calc(0))",
                 "color:color-mix(in srgb,transparent,red 0%)",
                 "clip-path:circle(0 at center)",
                 "clip-path:polygon(0 0,0 0,0 0)",
                 "height:0;overflow:clip",
                 "margin-left:-9999px",
                 "position:absolute;left:calc(-9999px)",
                 "transform:translateX(calc(-9999px))",
                 "scale:0", "translate:-9999px 0", "zoom:0",
                 "opacity:calc(1e2 - 100)",
                 "font:min(0px, 1px)/1 serif"):
        harap(f"bullet gaya {gaya}", _ada_bullet_baru(
            lama, lama + [f'<div style="{gaya}">',
                          "- **fix(b): sembunyi** -- isi baru.",
                          "</div>"]), False)
    for gaya in ("opacity:.5", "font-size:12px", "color:red",
                 "transform:scale(1)", "position:absolute;left:0",
                 "height:0", "display:block",
                 "display:block!important;display:none",
                 "display:none;display:block",
                 "opacity:calc(.5)", "filter:opacity(.5)",
                 "transform:scale(1,1)", "font:12px/1.5 serif",
                 "opacity:min(1,.5)",
                 "-webkit-text-fill-color:red",
                 "opacity:round(0.6,1)", "opacity:var(--o,1)",
                 "--o:1;opacity:var(--o)", "scale:1", "zoom:1",
                 "color:oklch(0 0 0/1)", "margin-left:0",
                 "clip-path:circle(50% at center)",
                 "font:min(12px, 1rem)/1 serif"):
        harap(f"bullet gaya terlihat {gaya}", _ada_bullet_baru(
            lama, lama + [f'<div style="{gaya}">',
                          "- **fix(b): baru** -- isi baru yang "
                          "menjelaskan.", "</div>"]), True)
    lama_rilis = lama + ["## [v1]",
                         "- **fix(r): rilis** -- isi rilis lama."]
    harap("retitle bullet rilis lama", _ada_bullet_baru(
        lama_rilis,
        ["## [Unreleased]",
         "- **fix(b): judul baru** -- isi rilis lama."]), False)
    if gagal:
        print("SELF TEST GAGAL: " + "; ".join(gagal))
        return 1
    print("SELF TEST LOLOS: guard CHANGELOG")
    return 0


def main():
    if "--self-test" in sys.argv[1:]:
        return _self_test()
    # Self-test matriks berjalan di setiap pemanggilan guard
    # (issue #2525), sejajar gerbang kunci PGP.
    if _self_test() != 0:
        return 1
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
    # Argumen asing/berlebih tak lagi diabaikan diam-diam (issue
    # #2326): salah ketik flag membuat guard menilai mode yang
    # salah sambil tampak hijau.
    asing = [a for a in argv if a.startswith("-")]
    if asing or len(argv) > 2:
        print("::error::Argumen tak dikenal/berlebih: "
              + " ".join(asing or argv[2:])
              + " — guard CHANGELOG gagal-tertutup (issue #2326).")
        return 1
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
        needs = [f for f in changed if _butuh_changelog(f)]
        if needs and ("CHANGELOG.md" not in changed
                      or not _changelog_substantif("HEAD")):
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
        butuh_head = [f for f in berubah_head if _butuh_changelog(f)]
        if butuh_head and ("CHANGELOG.md" not in berubah_head
                           or not _changelog_substantif(
                               induk_pertama_head(), "HEAD")):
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
    # Base persis HEAD = rentang kosong (issue #2326): dulu
    # lolos "OK" tanpa menilai apa pun.
    sha_base = subprocess.run(
        ["git", "rev-parse", base], capture_output=True, text=True)
    sha_head = subprocess.run(
        ["git", "rev-parse", "HEAD"], capture_output=True, text=True)
    if (sha_base.returncode == 0 and sha_head.returncode == 0
            and sha_base.stdout.strip() == sha_head.stdout.strip()):
        print("::error::Base sama dengan HEAD — rentang kosong tak "
              "bisa dinilai, guard CHANGELOG gagal-tertutup "
              "(issue #2326).")
        return 1
    changed = changed_files(base)
    if changed is None:
        print("::error::git diff gagal untuk base " + base +
              " - guard CHANGELOG gagal-tertutup.")
        return 1
    needs = [f for f in changed if _butuh_changelog(f)]
    if needs and ("CHANGELOG.md" not in changed
                  or not _changelog_substantif(base, "HEAD")):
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
