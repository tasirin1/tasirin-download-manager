# Contributing — Tasirin Download Manager

Terima kasih sudah mau berkontribusi! Panduan singkat ini menjaga repo tetap
rapi, APK kecil, dan rilis selalu hijau. **Untuk AI yang mengelola repo: baca
[AGENTS.md](AGENTS.md) dulu — dokumen ini aturan ringkas untuk kontributor.**

## Alur kerja

1. **Normal flow lewat Pull Request** — branch `main` dilindungi dan wajib
   lolos `Build APK`. Owner boleh push hotfix/docs langsung saat darurat,
   tetapi JANGAN memantau workflow sampai selesai — push = build, hasil
   ditentukan CI (AGENTS.md aturan 19). Bila perlu, cek sekali jalan dengan
   `gh run view` (bukan `gh run watch`, bukan polling status).
2. **Satu PR, satu tujuan.** PR besar yang mencampur banyak hal sulit
   di-review dan sulit di-rollback.
3. **Wajib update `CHANGELOG.md`** pada commit/PR yang menyentuh kode —
   dijamin otomatis oleh CI (guard CHANGELOG, `scripts/check_changelog.py`
   sebagai sumber kebenaran). Cakupannya: awalan `app/src/main/`,
   `app/src/test/`, `app/src/androidTest/`, `scripts/`, `tools/`, `gradle/`,
   `.github/`, `.githooks/`, `docs/`, serta berkas `remote.src.html`,
   `app/build.gradle.kts`, `build.gradle.kts`, `settings.gradle.kts`,
   `gradle.properties`, dan `app/proguard-rules.pro`.
4. **Jangan build lokal — untuk apa pun.** Rilis resmi hanya lewat GitHub
   Actions (workflow `Build APK`), dan build/test/lint lokal dilarang keras
   (AGENTS.md Aturan No. 1: `./gradlew` perintah apa pun, tanpa kecuali).
   Debug lokal diganti guard tanpa-SDK (`python3 scripts/check_repo.py`,
   `python3 tools/verifikasi-path.py`, `bash scripts/cek-cepat.sh`).
5. **Jangan install Android SDK lokal** (sdkmanager/platform/build-tools) di
   mesin pengembangan — boros RAM/disk. Verifikasi cepat pakai
   `python3 scripts/check_repo.py`; compile/lint/test resmi tetap di CI.

## Aturan bahasa & gaya

- **UI aplikasi & remote web: Bahasa Inggris.** Komentar kode, commit,
  dan dokumentasi internal: Bahasa Indonesia.
- Gaya commit: `type(scope): deskripsi` — `feat`, `fix`, `ui`, `perf`,
  `refactor`, `docs`, `chore`, `rebrand`. Contoh: `fix(remote): ...`.
- Jangan ubah `versionName`/`versionCode` manual — diatur CI.

## Remote web (penting)

- Sumber halaman remote adalah **`remote.src.html`** (di root repo).
  `app/src/main/assets/remote.html` adalah hasil minify — **jangan edit langsung**.
- Setelah mengubah `remote.src.html`, jalankan:
  `python3 scripts/prepare_remote.py`
  lalu commit **kedua** file. CI memverifikasi sinkron lewat `--check`.

## Sebelum commit (opsional tapi disarankan)

Pasang pre-commit hook sekali:

```bash
git config core.hooksPath .githooks
```

Hook menjalankan `python3 scripts/check_repo.py --pre-commit`: struktur
repository, remote web, smoke upload, README, audit keamanan, whitespace —
tanpa lint/unit test Android (hanya di CI).

## PR Dependabot

- Update GitHub Actions (tidak menyentuh dependensi Gradle) **tidak**
  di-auto-merge: PR yang menyentuh `.github/` wajib di-merge MANUAL oleh
  owner (issue #1772) — workflow auto-merge hanya memberi komentar panduan,
  karena PR itu mengubah pipa CI yang menilai PR itu sendiri.
- Update dependensi Gradle **tidak** di-auto-merge: verifikasi dependensi
  strict aktif, jadi wajib regenerasi `gradle/verification-metadata.xml`
  (workflow *Update dependency verification metadata* dengan `--ref` branch
  PR, commit artifact hasilnya — termasuk `gradle/verification-keyring.keys`
  bila dihasilkan) sebelum CI bisa hijau. Panduan otomatis
  dikirim sebagai komentar di PR.

## Label otomatis & issue/PR lama

- Workflow `Labeler` memberi label otomatis per path (`remote-web`, `gallery`,
  `download-engine`, `settings`, `ci`, `docs` — lihat `.github/labeler.yml`
  untuk peta path lengkap). Label `dependencies` dibuat otomatis oleh
  Dependabot; label `security`, `help wanted`, `good first issue`, dan `stale`
  dikelola manual/otomatis dan bukan dari labeler path.
- Workflow `Stale` menandai issue/PR tidak aktif (issue 45 hari, PR 21 hari)
  dan menutupnya bila 14 hari tidak ada respons. Label `dependencies`,
  `security`, `audit`, `help wanted`, `good first issue`, dan `enhancement` (issue)
  dikecualikan dari penutupan otomatis — lihat `.github/workflows/stale.yml`.
  Tracking issue audit wajib berlabel `security` + `audit` (lihat AGENTS.md §22).

## Menjalankan guard lokal

```bash
python3 scripts/check_repo.py                # semua guard cepat repo
python3 scripts/security_audit.py --self-test # audit statis bug/error/keamanan
python3 scripts/prepare_remote.py --check     # verifikasi sinkron remote web
```

Lint + unit test Android tidak punya perintah lokal — keduanya hanya
berjalan di CI (workflow Build APK). Flag `--android` sudah dihapus dari
`check_repo.py` (issue #2226): skrip itu tak lagi bisa menjalankan
`./gradlew` lokal, yang dilarang AGENTS.md Aturan No. 1 tanpa kecuali.

Kerentanan keamanan tidak boleh dibuat sebagai issue publik; ikuti
[SECURITY.md](SECURITY.md).

## Keamanan

- Jangan commit keystore (`*.jks`, `keystore.b64`).
- Jangan tempel token/secret di issue, PR, atau chat.
