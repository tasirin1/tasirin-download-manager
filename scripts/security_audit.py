#!/usr/bin/env python3
"""Pemindai statis ringan untuk bug, error, dan celah keamanan repo ini.

Scanner ini melengkapi lint, unit test, CodeQL, dan Gitleaks dengan aturan
yang spesifik pada pola proyek: Android/Java/Kotlin, XML manifest, remote
web JavaScript, serta skrip Python. Aturan sengaja menjaga hasil tetap
pendek: temuan "error" menggagalkan CI, sedangkan "warning" memberi sinyal
untuk ditinjau tanpa memblokir build.

Pemakaian:
  python3 scripts/security_audit.py                 # scan + laporan manusia
  python3 scripts/security_audit.py --json          # laporan machine-readable
  python3 scripts/security_audit.py --strict        # warning juga menggagalkan
  python3 scripts/security_audit.py --self-test     # uji mesin aturan

Suppression per baris:
  ... // audit-ignore: id_aturan
  // audit-ignore-next: id_aturan   (di baris SEBELUM baris sasaran)
Gunakan hanya untuk pengecualian yang benar-benar aman dan tulis alasannya
di komentar/baris terdekat. Tidak ada mekanisme ignore global.
"""

from __future__ import annotations

import argparse
import ast
import codecs
import json
import re
import subprocess
import sys
import tempfile
from dataclasses import dataclass
from pathlib import Path
from typing import Callable, Iterable


ROOT = Path(__file__).resolve().parent.parent
MAX_FILE_BYTES = 2 * 1024 * 1024
# Awalan yang diendus untuk berkas berekstensi biner yang terlalu
# besar bagi uji isi penuh (issue #1125).
PREFIX_SNIFF_BYTES = 64 * 1024
IGNORE_RE = re.compile(r"audit-ignore\s*:\s*([A-Za-z0-9_,\s-]+)")
NEXT_IGNORE_RE = re.compile(r"audit-ignore-next\s*:\s*([A-Za-z0-9_,\s-]+)")


@dataclass(frozen=True)
class Rule:
    rule_id: str
    severity: str
    title: str
    pattern: str
    languages: frozenset[str]
    flags: int = re.IGNORECASE
    excluded_paths: frozenset[str] = frozenset()
    # Rentang maksimum (karakter) lintasan multi-baris untuk aturan ini
    # (issue #1708): 300 bawaan tak mencapai sumber di pernyataan
    # innerHTML galeri yang ~1000 karakter; aturan yang butuh lebih
    # menaikannya sendiri, bukan plafon bersama.
    range_chars: int = 300
    # True = abaikan match yang jatuh di dalam string "..." (mis. pola
    # `catch(e){}` pada JavaScript yang ditempel di literal string Kotlin).
    skip_in_strings: bool = False
    # True = jalankan juga lintasan multi-baris (issue #193): pola sink
    # yang berhenti di '\n' buta terhadap argumen yang dibungkus ke baris
    # berikut oleh formatter.
    multiline: bool = False


RULES = [
    Rule(
        "secret_github_token",
        "error",
        "Possible GitHub token committed",
        # Semua awalan token GitHub (issue #847): sebelumnya hanya
        # github_pat_/ghp_ sehingga token OAuth (gho_), user-to-server
        # (ghu_), server-to-server (ghs_), dan refresh (ghr_) lolos.
        r"\b(?:github_pat_|ghp_|gho_|ghu_|ghs_|ghr_)[A-Za-z0-9_]{30,}",
        frozenset({"text"}),
    ),
    Rule(
        "secret_aws_access_key",
        "error",
        "Possible AWS access key committed",
        # Perluasan (issue #2259): 9 keluarga ID-kunci AWS dari
        # #2230 (ABIA/ACCA/AIDA/AROA/AGPA/AIPA/ANPA/ANVA/APKA)
        # yang sudah dikenal redaktor runtime
        # (ServerSecurity.kt:537) kini ikut — sebelumnya hanya
        # AKIA|ASIA, kesembilan ini lolos total.
        r"\b(?:AKIA|ASIA|ABIA|ACCA|AIDA|AROA|AGPA|AIPA|ANPA|ANVA|APKA)[0-9A-Z]{16}\b",
        frozenset({"text"}),
    ),
    Rule(
        "secret_private_key",
        "error",
        "Private key material committed",
        r"-----BEGIN [A-Z0-9 ]*PRIVATE KEY-----",
        frozenset({"text"}),
    ),
    # Kelas token umum lain (issue #847): tanpa aturan, bentuk-bentuk
    # ini lolos dari semua gerbang lokal dan hanya tertangkap gitleaks
    # CI. Pola menuntut awalan spesifik + panjang agar tak menembak
    # prosa biasa. Token enterprise Slack (issue #1985): `xoxe-`
    # dulu lolos karena kelas huruf hanya kenal b/a/p/r/s — padahal
    # bentuknya sama persis dengan xoxb-/xoxp- yang sudah ditangkap.
    Rule(
        "secret_slack_token",
        "error",
        "Possible Slack token committed",
        r"\bxox[baprse]-[0-9A-Za-z-]{10,}",
        frozenset({"text"}),
    ),
    Rule(
        "secret_google_api_key",
        "error",
        "Possible Google API key committed",
        r"\bAIza[0-9A-Za-z_-]{35}\b",
        frozenset({"text"}),
    ),
    Rule(
        "secret_stripe_key",
        "error",
        "Possible Stripe secret key committed",
        # Kunci test (issue #1937): pola lama hanya kenal
        # `(sk|rk)_live_` sehingga `sk_test_`/`rk_test_` lolos —
        # test key tak bisa menagih, tapi tetap kredensial.
        # Kunci publishable `pk_test_`/`pk_live_` sengaja TAK
        # ditangkap (publik by design).
        r"\b(?:sk|rk)_(?:live|test)_[0-9A-Za-z]{16,}",
        frozenset({"text"}),
    ),
    # Token npm/GitLab (issue #1937): tanpa aturan, keduanya lolos
    # total — `npm_` bisa menerbitkan paket atas nama pemilik,
    # `glpat-` bisa membaca repo privat. Awalan khas + panjang
    # minimum agar prosa biasa tak tertuduh (`npm_install`,
    # `glpat-abc` pendek tetap bersih).
    Rule(
        "secret_npm_token",
        "error",
        "Possible npm token committed",
        r"\bnpm_[0-9A-Za-z]{20,}",
        frozenset({"text"}),
    ),
    Rule(
        "secret_gitlab_token",
        "error",
        "Possible GitLab personal access token committed",
        r"\bglpat-[0-9A-Za-z_-]{20,}",
        frozenset({"text"}),
    ),
    # Kunci OpenAI/Anthropic (issue #2181): runtime sudah mengenal
    # ketiganya sejak #2112/#2138 (ServerSecurity.kt:385) tetapi
    # scanner buta total — 0 kemunculan sk-ant/sk-proj di berkas
    # ini. Pola diselaraskan dengan redaktor runtime: `sk-proj-`
    # + 20, `sk-ant-api03-`/`sk-ant-oat01-` + 93, dan `sk-` lawas
    # + 48. `\b` di depan menjaga awalan yang menempel pada kata
    # lain (`mysk-proj-…`, `prefixsk-…`) tetap bersih, seperti
    # runtime. `sk-` generik tak menelan kedua keluarga khusus:
    # sesudah `sk-`, `proj`/`ant` hanya 3-4 huruf lalu `-`,
    # jadi butuh 48 alfanumerik beruntun yang tak ada di sana.
    # Perluasan (issue #2257): `sk-svcacct-`/`sk-admin-` + 40
    # (OpenAI, format terverifikasi `sk-(proj|svcacct|admin)-`
    # dari #2205) ikut di cabang OpenAI, `sk-ant-admin01-` + 93
    # (Anthropic admin) di cabang Anthropic; `sk-or-v1-`
    # (OpenRouter) punya aturan sendiri di bawah karena
    # vendornya berbeda. `sk-` generik tetap tak menelan
    # keempatnya: sesudah `sk-`, `svcacct`/`admin`/`or`/`ant`
    # hanya 2-7 huruf lalu `-`, jadi butuh 48 alfanumerik
    # beruntun yang tak ada di sana (dibuktikan probe 0/38).
    Rule(
        "secret_openai_key",
        "error",
        "Possible OpenAI API key committed",
        r"\b(?:sk-proj-[0-9A-Za-z_-]{20,}|sk-svcacct-[0-9A-Za-z_-]{40,}|sk-admin-[0-9A-Za-z_-]{40,}|sk-[0-9A-Za-z]{48,})",
        frozenset({"text"}),
    ),
    Rule(
        "secret_anthropic_key",
        "error",
        "Possible Anthropic API key committed",
        r"\bsk-ant-(?:api03|oat01|admin01)-[0-9A-Za-z_-]{93,}",
        frozenset({"text"}),
    ),
    # 12 keluarga token modern (issue #2211): runtime sudah
    # mengenal semuanya sejak #2173 (ServerSecurity.kt:385)
    # tetapi scanner buta total — 0 kemunculan ketiganya belas
    # awalan di berkas ini (probe audit 12/12 utuh dan 4/4
    # belah 0 temuan). Pola diselaraskan dengan redaktor
    # runtime: `dop_v1_` + 64 heks, `shpat_` + 32, `sq0atp-`
    # + 22, `hf_` + 34, `gsk_` + 52, `SG.` + 22 + `.` + 43,
    # `xai-` + 48, `pplx-` + 48, `ya29.` + 40, `GOCSPX-` + 28,
    # `1//` + 40, dan JWT `eyJ` + tiga segmen >=10. `\b` di
    # depan menjaga awalan yang menempel pada kata lain tetap
    # bersih, seperti runtime; `dop_v1_` dibatasi heksadesimal
    # sesuai format resminya. Keluarga lain di redaktor runtime
    # (sk-svcacct-, r8_, pypi-, dsb.) dulu di luar cakupan
    # issue ini — kini ditutup issue #2257 (aturan baru di
    # bawah + perluasan secret_openai_key/secret_anthropic_key
    # di atas); pengecualian itu tak berlaku lagi.
    Rule(
        "secret_digitalocean_token",
        "error",
        "Possible DigitalOcean API token committed",
        r"\bdop_v1_[0-9a-fA-F]{64,}",
        frozenset({"text"}),
    ),
    Rule(
        "secret_shopify_token",
        "error",
        "Possible Shopify access token committed",
        r"\bshpat_[0-9A-Za-z]{32,}",
        frozenset({"text"}),
    ),
    Rule(
        "secret_square_token",
        "error",
        "Possible Square access token committed",
        r"\bsq0atp-[0-9A-Za-z_-]{22,}",
        frozenset({"text"}),
    ),
    Rule(
        "secret_huggingface_token",
        "error",
        "Possible Hugging Face API token committed",
        r"\bhf_[0-9A-Za-z]{34,}",
        frozenset({"text"}),
    ),
    Rule(
        "secret_groq_key",
        "error",
        "Possible Groq API key committed",
        r"\bgsk_[0-9A-Za-z]{52,}",
        frozenset({"text"}),
    ),
    Rule(
        "secret_sendgrid_key",
        "error",
        "Possible SendGrid API key committed",
        r"\bSG\.[0-9A-Za-z_-]{22}\.[0-9A-Za-z_-]{43,}",
        frozenset({"text"}),
    ),
    Rule(
        "secret_xai_key",
        "error",
        "Possible xAI API key committed",
        r"\bxai-[0-9A-Za-z_-]{48,}",
        frozenset({"text"}),
    ),
    Rule(
        "secret_perplexity_key",
        "error",
        "Possible Perplexity API key committed",
        r"\bpplx-[0-9A-Za-z_-]{48,}",
        frozenset({"text"}),
    ),
    Rule(
        "secret_google_oauth_token",
        "error",
        "Possible Google OAuth access token committed",
        r"\bya29\.[0-9A-Za-z_-]{40,}",
        frozenset({"text"}),
    ),
    Rule(
        "secret_google_client_secret",
        "error",
        "Possible Google OAuth client secret committed",
        r"\bGOCSPX-[0-9A-Za-z_-]{28,}",
        frozenset({"text"}),
    ),
    Rule(
        "secret_google_refresh_token",
        "error",
        "Possible Google OAuth refresh token committed",
        r"\b1//[0-9A-Za-z_-]{40,}",
        frozenset({"text"}),
    ),
    Rule(
        "secret_jwt",
        "error",
        "Possible JSON Web Token committed",
        r"\beyJ[0-9A-Za-z_-]{10,}\.[0-9A-Za-z_-]{10,}\.[0-9A-Za-z_-]{10,}",
        frozenset({"text"}),
    ),
    # 38 keluarga token runtime (issue #2257): 29 dari #2205
    # (OpenAI `sk-svcacct-`/`sk-admin-`, OpenRouter `sk-or-v1-`,
    # Anthropic admin `sk-ant-admin01-` — ketiganya di aturan
    # OpenAI/Anthropic di atas — plus Replicate `r8_`, PyPI
    # `pypi-`, Docker `dckr_pat_`, GitLab `gldt-`/`glrt-`/
    # `glcbt-`/`glptt-`/`gloas-`, Slack `xapp-`/`xoxo-`,
    # Supabase `sbp_`, Linear `lin_api_`, Shopify `shppa_`/
    # `shpca_`/`shpss_`, Notion `ntn_`, Databricks `dapi`,
    # Atlassian `ATATT3`, Grafana `glsa_`/`glc_`, Tavily
    # `tvly-`, Fireworks `fw_`, Doppler `dp.pt.`) dan 9 dari
    # #2230 (Twilio `SK`/`AC`, Brevo `xkeysib-`, Postman
    # `PMAK-`, PlanetScale `pscale_tkn_`, Fly.io `fo1_`,
    # Tailscale `tskey-api-`/`tskey-auth-`, Notion lama
    # `secret_`, Airtable `pat`, Mailgun `key-`). Scanner buta
    # total terhadap semuanya — probe audit 38/38 utuh dan
    # 34/38 belah 0 temuan. Pola diselaraskan dengan redaktor
    # runtime (ServerSecurity.kt:518): panjang ekor dan
    # charset diambil dari sana; `sk-` generik tak menelan
    # keempat keluarga `sk-*` (tanda `-` memutus run 48
    # karakter), `xox[baprse]-` tak memuat `o` sehingga
    # `xoxo-` cabangnya sendiri. `SK`/`AC` memakai
    # `(?-i:...)`: ekor heks + IGNORECASE bawaan Rule akan
    # menuduh run heks huruf-kecil berawalan "ac" (mis. SHA
    # commit di CHANGELOG/komentar) — SID Twilio asli huruf
    # besar, seperti runtime yang case-sensitive. `secret_`
    # ditutup dengan ekor 43 karakter sebagai penambat
    # kekhasan, seperti runtime #2230. `pat` bentuk 14
    # karakter + `.` + 64 heks (Airtable). 9 keluarga ID-kunci
    # AWS (ABIA/ACCA/AIDA/AROA/AGPA/AIPA/ANPA/ANVA/APKA) dulu
    # TIDAK ikut — di luar daftar issue #2257; kini ditutup
    # issue #2259 (perluasan secret_aws_access_key di atas),
    # bukan digugurkan karena formatnya — formatnya
    # terverifikasi di runtime.
    Rule(
        "secret_openrouter_key",
        "error",
        "Possible OpenRouter API key committed",
        r"\bsk-or-v1-[0-9a-fA-F]{64,}",
        frozenset({"text"}),
    ),
    Rule(
        "secret_replicate_token",
        "error",
        "Possible Replicate API token committed",
        r"\br8_[0-9A-Za-z]{37,}",
        frozenset({"text"}),
    ),
    Rule(
        "secret_pypi_token",
        "error",
        "Possible PyPI API token committed",
        r"\bpypi-[A-Za-z0-9_-]{85,}",
        frozenset({"text"}),
    ),
    Rule(
        "secret_docker_token",
        "error",
        "Possible Docker personal access token committed",
        r"\bdckr_pat_[0-9A-Za-z]{27,}",
        frozenset({"text"}),
    ),
    Rule(
        "secret_gitlab_group_token",
        "error",
        "Possible GitLab group token committed",
        r"\b(?:gldt|glrt|glcbt|glptt|gloas)-[0-9A-Za-z_-]{20,}",
        frozenset({"text"}),
    ),
    Rule(
        "secret_slack_app_token",
        "error",
        "Possible Slack app-level token committed",
        r"\bxapp-[0-9A-Za-z-]{48,}",
        frozenset({"text"}),
    ),
    Rule(
        "secret_slack_oauth_token",
        "error",
        "Possible Slack OAuth token committed",
        r"\bxoxo-[0-9A-Za-z-]{20,}",
        frozenset({"text"}),
    ),
    Rule(
        "secret_supabase_token",
        "error",
        "Possible Supabase token committed",
        r"\bsbp_[0-9A-Za-z]{40,}",
        frozenset({"text"}),
    ),
    Rule(
        "secret_linear_token",
        "error",
        "Possible Linear API key committed",
        r"\blin_api_[0-9A-Za-z]{40,}",
        frozenset({"text"}),
    ),
    Rule(
        "secret_shopify_app_token",
        "error",
        "Possible Shopify app token committed",
        r"\b(?:shppa|shpca|shpss)_[0-9A-Za-z]{32,}",
        frozenset({"text"}),
    ),
    Rule(
        "secret_notion_token",
        "error",
        "Possible Notion API token committed",
        r"\bntn_[0-9A-Za-z]{43,}",
        frozenset({"text"}),
    ),
    Rule(
        "secret_databricks_token",
        "error",
        "Possible Databricks API token committed",
        r"\bdapi[0-9a-fA-F]{32,}",
        frozenset({"text"}),
    ),
    Rule(
        "secret_atlassian_token",
        "error",
        "Possible Atlassian API token committed",
        r"\bATATT3[0-9A-Za-z]{40,}",
        frozenset({"text"}),
    ),
    Rule(
        "secret_grafana_token",
        "error",
        "Possible Grafana token committed",
        r"\b(?:glsa|glc)_[0-9A-Za-z]{32,}",
        frozenset({"text"}),
    ),
    Rule(
        "secret_tavily_key",
        "error",
        "Possible Tavily API key committed",
        r"\btvly-[0-9A-Za-z_-]{48,}",
        frozenset({"text"}),
    ),
    Rule(
        "secret_fireworks_key",
        "error",
        "Possible Fireworks API key committed",
        r"\bfw_[0-9A-Za-z]{36,}",
        frozenset({"text"}),
    ),
    Rule(
        "secret_doppler_token",
        "error",
        "Possible Doppler personal token committed",
        r"\bdp\.pt\.[0-9A-Za-z]{43,}",
        frozenset({"text"}),
    ),
    Rule(
        "secret_twilio_sid",
        "error",
        "Possible Twilio SID committed",
        r"\b(?-i:SK|AC)[0-9a-fA-F]{32,}",
        frozenset({"text"}),
    ),
    Rule(
        "secret_brevo_key",
        "error",
        "Possible Brevo API key committed",
        r"\bxkeysib-[0-9a-fA-F]{64,}",
        frozenset({"text"}),
    ),
    Rule(
        "secret_postman_key",
        "error",
        "Possible Postman API key committed",
        r"\bPMAK-[0-9A-Za-z]{24,}",
        frozenset({"text"}),
    ),
    Rule(
        "secret_planetscale_token",
        "error",
        "Possible PlanetScale API token committed",
        r"\bpscale_tkn_[0-9A-Za-z]{32,}",
        frozenset({"text"}),
    ),
    Rule(
        "secret_fly_token",
        "error",
        "Possible Fly.io API token committed",
        r"\bfo1_[0-9A-Za-z]{32,}",
        frozenset({"text"}),
    ),
    Rule(
        "secret_tailscale_key",
        "error",
        "Possible Tailscale API key committed",
        r"\btskey-(?:api|auth)-[0-9A-Za-z_-]{40,}",
        frozenset({"text"}),
    ),
    Rule(
        "secret_notion_legacy_token",
        "error",
        "Possible Notion API token (legacy secret_ format) committed",
        r"\bsecret_[0-9A-Za-z]{43,}",
        frozenset({"text"}),
    ),
    Rule(
        "secret_airtable_token",
        "error",
        "Possible Airtable personal access token committed",
        r"\bpat[0-9A-Za-z]{14}\.[0-9a-fA-F]{64,}",
        frozenset({"text"}),
    ),
    Rule(
        "secret_mailgun_key",
        "error",
        "Possible Mailgun API key committed",
        r"\bkey-[0-9a-fA-F]{32,}",
        frozenset({"text"}),
    ),
    # 15 keluarga token runtime (issue #2259): 6 dari #2252
    # (DeepSeek `sk-` + 32 heks, Square `sq0csp-` + 40,
    # DigitalOcean `doo_v1_`/`dor_v1_` + 64 heks, token bot
    # Discord 24.6.27 berawalan [MN], URL webhook Slack
    # `https://hooks.slack.com/services/T…/B…/…`) + 9
    # ID-kunci AWS dari #2230 (perluasan
    # secret_aws_access_key di atas). Scanner buta total
    # terhadap ke-15-nya — probe audit 15/15 utuh dan 13/15
    # belah 0 temuan. Pola diselaraskan dengan redaktor
    # runtime (ServerSecurity.kt:537): panjang ekor dan
    # charset diambil dari sana. DeepSeek BUKAN duplikat
    # cabang generik `sk-` + 48: kunci 32-heks lolos dari
    # cabang itu (dibuktikan probe: secret_openai_key tak
    # menembak `sk-` + 32 heks); `sk-ant-`/`sk-proj-`/
    # `sk-or-v1-`/`sk-svcacct-`/`sk-admin-` tak tertelan
    # aturan DeepSeek karena huruf kedua/ketiganya bukan
    # heks (`n`/`p`/`o`/`s`/`m`). Discord memakai
    # `(?-i:...)` seperti `SK`/`AC` #2257: segmen pertama
    # token bot asli berawalan `M`/`N` huruf besar, seperti
    # runtime yang case-sensitive — `m` kecil (mis. kata
    # biasa) tak tertuduh. Webhook Slack ditulis dengan
    # titik yang di-escape, bukan titik bebas.
    Rule(
        "secret_deepseek_key",
        "error",
        "Possible DeepSeek API key committed",
        r"\bsk-[0-9a-fA-F]{32,}",
        frozenset({"text"}),
    ),
    Rule(
        "secret_square_oauth_token",
        "error",
        "Possible Square OAuth secret committed",
        r"\bsq0csp-[0-9A-Za-z_-]{40,}",
        frozenset({"text"}),
    ),
    Rule(
        "secret_digitalocean_oauth_token",
        "error",
        "Possible DigitalOcean OAuth token committed",
        r"\b(?:doo|dor)_v1_[0-9a-fA-F]{64,}",
        frozenset({"text"}),
    ),
    Rule(
        "secret_discord_bot_token",
        "error",
        "Possible Discord bot token committed",
        r"\b(?-i:[MN])[0-9A-Za-z_-]{23}\.[0-9A-Za-z_-]{6}\.[0-9A-Za-z_-]{27}",
        frozenset({"text"}),
    ),
    Rule(
        "secret_slack_webhook_url",
        "error",
        "Possible Slack webhook URL committed",
        r"\bhttps://hooks\.slack\.com/services/T[0-9A-Za-z_]{8}/B[0-9A-Za-z_]{8}/[0-9A-Za-z_]{24,}",
        frozenset({"text"}),
    ),
    # Token bot Telegram + webhook Stripe + literal terbelah
    # (issue #1985, residu #1937): ketiganya dulu lolos total —
    # probe audit membuktikan pola lama 0/4 atas bentuk-bentuk ini.
    # Telegram: id numerik + ':' + rahasia 35 karakter menurut
    # dokumen Bot API; batas bawah 34 agar contoh audit yang
    # tertulis 34 karakter ikut tertangkap, dan id <5 digit
    # (mis. jam "12:34") tetap bersih.
    Rule(
        "secret_telegram_token",
        "error",
        "Possible Telegram bot token committed",
        r"\b[0-9]{5,16}:[A-Za-z0-9_-]{34,}\b",
        frozenset({"text"}),
    ),
    # whsec_: rahasia penandatangan webhook Stripe — bocornya
    # memungkinkan pemalsuan event webhook. Panjang minimum 32
    # (bentuk asli) agar `whsec_abc` pendek tetap bersih.
    Rule(
        "secret_stripe_webhook",
        "error",
        "Possible Stripe webhook signing secret committed",
        r"\bwhsec_[A-Za-z0-9]{32,}",
        frozenset({"text"}),
    ),
    # Literal terbelah: `"ghp_" + "AAA…"` — token yang dirakit
    # dari dua literal string lolos semua aturan awalan karena
    # tak ada awalan + isi yang bersambung. Aturan ini menangkap
    # bentuk itu: literal berawalan rahasia yang dikenal,
    # disambung `+` ke literal lanjutan berisi >=10 karakter.
    # Bentuk bersebelahan tanpa `+` (issue #2049) — `"ghp_"
    # "AAA…"` — adalah konkatenasi implisit yang sah di Python
    # (dan C), jadi pemisah `+` kini opsional: dua literal yang
    # berdampingan (spasi saja, bahkan tanpa spasi) ikut
    # tertangkap. Batas 10 menjaga idiom sah tetap bersih:
    # `"npm_" + name` (sambung ke pengenal, bukan literal) dan
    # belahan pendek (`"ghp_" + "abc"`, `"ghp_" "abc"`); pemisah
    # koma (dua argumen fungsi) tetap bersih karena koma bukan
    # pemisah yang diizinkan. Tiga lubang pola ini ditutup
    # lintasan khusus atas teks asli di scan_text
    # (_temuan_split_literal, issue #2073, residu #2049) —
    # regex satu baris tak bisa menjumlah panjang rantai:
    # belahan yang terbungkus ke baris berikut (dengan/tanpa
    # `+`), rantai pendek yang total rakitannya >=10 (`5+15`,
    # `4+4+12`), dan bentuk ulang (`"B" * 36` — idiom yang
    # dipakai self-test ini sendiri agar lolos Push Protection,
    # kini ditekan eksplisit via audit-ignore di barisnya).
    # Bentuk ulang Kotlin/JS (`"X".repeat(N)`, issue #2102,
    # residu #2073) dan rakit lewat variabel satu lompatan
    # (`a = "ghp_"; x = a + "AAA…"` / `x = a + b` dengan `b`
    # memegang literal >=10) kini ikut dinilai lintasan yang
    # sama, dengan ambang 10 yang sama. Rakit lewat pengenal
    # tak-dikenal (`x = a + suffix`, issue #2123, residu #2102)
    # kini ikut dicurigai fail-closed: panjangnya tak bisa
    # diketahui statis, jadi diasumsikan bisa >=10 — kecuali
    # lanjutannya terbukti bukan sufiks string (`.length`/
    # `.size`/indeks tunggal) atau memegang literal pendek.
    # Alias variabel (`c = a`, issue #2146) kini ikut
    # diselesaikan lintasan yang sama, termasuk rantai alias.
    # Keluarga OpenAI/Anthropic (issue #2181): `sk-proj-`,
    # `sk-ant-api03-`/`sk-ant-oat01-`, dan `sk-` generik kini
    # ikut dikenali — selaras dengan redaktor runtime
    # (ServerSecurity.kt:385). `sk-` telanjang membawa
    # lookbehind negatif atas alfanumerik agar kata yang
    # kebetulan mengandungnya (`mask-`, `desk-`) tak tertuduh;
    # keluarga khusus ditulis dulu supaya bentuk panjangnya
    # yang cocok, bukan potongan `sk-`-nya.
    # 12 keluarga token modern (issue #2211): `dop_v1_`,
    # `shpat_`, `sq0atp-`, `hf_`, `gsk_`, `SG.`, `xai-`,
    # `pplx-`, `ya29.`, `GOCSPX-`, `1//`, dan `eyJ` kini ikut
    # dikenali — selaras dengan redaktor runtime
    # (ServerSecurity.kt:385). Awalan baru memakai lookbehind
    # negatif yang sama seperti `sk-`: kata yang kebetulan
    # mengandungnya (`msg.` untuk `SG.`, `a1//`, `KeyJ`,
    # `shf_`) tak tertuduh; `SG.`/`ya29.` ditulis dengan titik
    # yang di-escape (`SG\.`, `ya29\.`), bukan titik bebas.
    # 38 keluarga token runtime (issue #2257): keempat `sk-*`
    # baru (`sk-svcacct-`, `sk-admin-`, `sk-or-v1-`,
    # `sk-ant-admin01-`) ditulis polos seperti `sk-proj-`
    # (khas, tak butuh lookbehind), begitu pula `r8_`,
    # `pypi-`, `dckr_pat_`, kelima GitLab, `xapp-`/`xoxo-`,
    # `sbp_`, `lin_api_`, ketiga Shopify, `ntn_`, `ATATT3`,
    # kedua Grafana, `tvly-`, `dp.pt.`, `PMAK-`,
    # `pscale_tkn_`, `fo1_`, dan kedua Tailscale. Keluarga
    # generik-pendek memakai lookahead penambat ke akhir
    # literal supaya kata biasa tak tertuduh: `SK`/`AC`/
    # `dapi`/`key-`/`xkeysib-` hanya bila sisa literalnya
    # heksadesimal (ekor mereka heks — `SKILL`, `ACCESS`,
    # `key-value` gugur karena `I`/`S`/`v` bukan heks);
    # `secret_` hanya bila sisanya kosong atau >=20
    # alfanumerik (`secret_key`/`secret_value` gugur);
    # `pat` hanya bila sisanya kosong atau 14 alfanumerik +
    # `.` + heks opsional (`pattern`/`path` gugur);
    # `fw_` hanya bila sisanya kosong atau >=10 alfanumerik
    # (`fw_update`/`fw_version` gugur). `SK`/`AC` memakai
    # `(?-i:...)` seperti aturan whole-form-nya (SID Twilio
    # huruf besar; `sk` kecil — kode bahasa Slovakia — tak
    # tertuduh). `dp.pt.` ditulis dengan titik yang
    # di-escape (`dp\.pt\.`), bukan titik bebas. Lookahead
    # memakai `["\x27]` (bukan `["']`): `\x27` adalah `'`
    # yang sama bagi regex, tetapi pasangan `["']` di dalam
    # pola membuat aturan ini menuduh baris definisinya
    # sendiri (`github_pat_` + fragmen `["']` di lookahead +
    # lanjutan >=10) — dibuktikan: baris pola menembak
    # sebelum perubahan ini, bersih sesudahnya.
    # 15 keluarga token runtime (issue #2259): kesembilan
    # ID-kunci AWS (ABIA/ACCA/AIDA/AROA/AGPA/AIPA/ANPA/ANVA/
    # APKA) memakai lookbehind negatif — polos seperti
    # AKIA|ASIA terbukti menembak kata Indonesia `tanpa`
    # (`ANPA` case-insensitive di tengah kata, lalu literal
    # lanjutan: `check_changelog.py:512` menembak sebelum
    # lookbehind ini, bersih sesudahnya); AKIA|ASIA
    # dibiarkan seperti semula (bukan bagian issue ini).
    # Begitu pula `sq0csp-`, `doo_v1_`/`dor_v1_`, dan URL
    # webhook Slack `https://hooks.slack.com/services/`
    # (khas, tak butuh lookbehind — titik di-escape). Token bot Discord
    # memakai lookahead penambat seperti keluarga
    # generik-pendek #2257: `(?-i:[MN])` hanya bila sisa
    # literalnya 23 karakter + `.` + 0-6 karakter lalu
    # akhir literal (belahan segmen-1 saja, atau segmen-1 +
    # segmen-2) — kata 23-huruf berawalan `M`/`N` gugur,
    # begitu pula `m` kecil. `sk-` telanjang yang sudah ada
    # menutup DeepSeek (dibuktikan probe: belah DeepSeek
    # tertangkap sebelum perbaikan ini) — tak ditambah
    # duplikat. Lookahead Discord memakai `["\x27]` seperti
    # #2257, bukan `["']`, dengan alasan yang sama.
    # Rakit di luar rantai `+` — `+=`, StringBuilder, `.format`
    # / `String.format` — kini ikut dinilai lintasan yang sama
    # (issue #2147). Rakit dua lompatan bersufiks dikenal
    # (`c = a + "x"; x = c + "AAA…"`, issue #2182) kini ikut
    # dilacak sebagai pemegang awalan (seperti alias #2146),
    # termasuk rantai turunan; turunan bersufiks tak-dikenal
    # (`c = a + suffix`, issue #2219) kini ikut tercatat sebagai
    # pemegang awalan (panjang sufiks diasumsikan bisa >=10,
    # fail-closed seperti #2123), begitu pula turunan bersumber
    # tak-dikenal yang sufiks literanya sendiri mengandung awalan
    # (`c = unknown + "ghp_"`); yang tetap buta: turunan
    # bersumber tak-dikenal tanpa jangkar awalan apa pun
    # (`c = unknown + "x"` — mencatat semua rakitan bersumber
    # tak-dikenal akan menuduh gabungan label/pesan biasa);
    # begitu pula `StringBuffer`, dan format `{}` /
    # `%d` Python; gabungan label/pesan biasa atas awalan yang
    # sama ikut tertuduh (harga fail-closed — tekan dengan
    # `audit-ignore: secret_split_literal` bila terbukti aman).
    Rule(
        "secret_split_literal",
        "error",
        "Possible secret committed as split string literals",
        r"""["'][^"'\n]{0,16}(?:github_pat_|ghp_|gho_|ghu_|ghs_|ghr_|AKIA|ASIA|(?<![A-Za-z0-9])(?:ABIA|ACCA|AIDA|AROA|AGPA|AIPA|ANPA|ANVA|APKA)|AIza|xox[baprse]-|(?:sk|rk)_(?:live|test)_|npm_|glpat-|whsec_|sk-proj-|sk-ant-api03-|sk-ant-oat01-|sk-svcacct-|sk-admin-|sk-or-v1-|sk-ant-admin01-|(?<![A-Za-z0-9])sk-|(?<![A-Za-z0-9])dop_v1_|(?<![A-Za-z0-9])shpat_|(?<![A-Za-z0-9])sq0atp-|(?<![A-Za-z0-9])hf_|(?<![A-Za-z0-9])gsk_|(?<![A-Za-z0-9])SG\.|(?<![A-Za-z0-9])xai-|(?<![A-Za-z0-9])pplx-|(?<![A-Za-z0-9])ya29\.|(?<![A-Za-z0-9])GOCSPX-|(?<![A-Za-z0-9])1//|(?<![A-Za-z0-9])eyJ|(?<![A-Za-z0-9])r8_|(?<![A-Za-z0-9])pypi-|(?<![A-Za-z0-9])dckr_pat_|(?<![A-Za-z0-9])(?:gldt|glrt|glcbt|glptt|gloas)-|(?<![A-Za-z0-9])xapp-|(?<![A-Za-z0-9])xoxo-|(?<![A-Za-z0-9])sbp_|(?<![A-Za-z0-9])lin_api_|(?<![A-Za-z0-9])(?:shppa|shpca|shpss)_|(?<![A-Za-z0-9])ntn_|(?<![A-Za-z0-9])dapi(?=[0-9A-Fa-f]*["\x27])|(?<![A-Za-z0-9])ATATT3|(?<![A-Za-z0-9])(?:glsa|glc)_|(?<![A-Za-z0-9])tvly-|(?<![A-Za-z0-9])fw_(?=(?:[0-9A-Za-z]{10,})?["\x27])|(?<![A-Za-z0-9])dp\.pt\.|(?<![A-Za-z0-9])(?-i:SK)(?=[0-9A-Fa-f]*["\x27])|(?<![A-Za-z0-9])(?-i:AC)(?=[0-9A-Fa-f]*["\x27])|(?<![A-Za-z0-9])xkeysib-(?=[0-9A-Fa-f]*["\x27])|(?<![A-Za-z0-9])PMAK-|(?<![A-Za-z0-9])pscale_tkn_|(?<![A-Za-z0-9])fo1_|(?<![A-Za-z0-9])tskey-(?:api|auth)-|(?<![A-Za-z0-9])secret_(?=(?:[0-9A-Za-z]{20,})?["\x27])|(?<![A-Za-z0-9])pat(?=[0-9A-Za-z]{14}(?:\.[0-9A-Fa-f]*)?["\x27]|["\x27])|(?<![A-Za-z0-9])key-(?=[0-9A-Fa-f]*["\x27])|(?<![A-Za-z0-9])sq0csp-|(?<![A-Za-z0-9])(?:doo|dor)_v1_|(?<![A-Za-z0-9])(?-i:[MN])(?=[0-9A-Za-z_-]{23}(?:\.[0-9A-Za-z_-]{0,6})?["\x27])|(?<![A-Za-z0-9])https://hooks\.slack\.com/services/)[^"'\n]*["']\s*\+?\s*["'][^"'\n]{10,}["']""",
        frozenset({"text"}),
    ),
    Rule(
        "sensitive_log",
        "error",
        "Sensitive identifier may be written to Android log",
        # Pengenal session/auth (issue #1939): pola lama hanya kenal
        # `(token|pin|password|secret|credential)` sehingga `Log.d`
        # atas `session`/`authHeader`/`apiKey` lolos total — padahal
        # nilai sesi acak (`serverSessionSecret`) dan header auth
        # sama sensitifnya. `api[-_]?key` menangkap `apiKey`,
        # `api_key`, `apikey` dan `API_KEY` (pola case-insensitive
        # lewat flags bawaan Rule). Konstanta huruf besar pun sudah
        # tertangkap pola lama bila mengandung alternasi lama
        # (`serverSessionSecret` sudah menembak lewat `Secret`).
        # Sink log/stdout buta (issue #1983): pola lama hanya kenal
        # `Log.[vdiew]` sehingga `Log.wtf(tag, token)` dan
        # `println(token)`/`System.out.println(token)` lolos total —
        # padahal ketiganya menulis ke tempat yang sama terbacanya
        # dengan Log.d (logcat / stdout). Kepala pola kini mencakup
        # `Log.wtf` dan `Log.println` (varian log Android yang sama),
        # `System.out`/`System.err` + `print`/`println`, serta
        # `print`/`println` telanjang Kotlin. Dua penjaga agar kode
        # sah tetap bersih: `print`/`println` telanjang menuntut
        # lookbehind negatif `(?<![.\w])` — pemanggilan metode
        # (`writer.println(...)`, sink berkas/stream lain) dan
        # pengenal yang berakhiran println (`myprintln`) tak tertuduh
        # — dan `System.out.println` ditangkap cabangnya sendiri
        # (temuan didedupe per baris, jadi satu baris tetap satu
        # temuan). Lookahead batas kata (#1977) tak berubah dan
        # berlaku sama untuk semua cabang.
        # Ejaan kunci akses/passwd buta (issue #1997): alternasi
        # tak kenal `accessKey`/`passwd`, sehingga Log atas keduanya
        # lolos hijau — padahal sama sensitifnya dengan `apiKey`/
        # `password`. Kini memuat `access[-_]?key` (`accessKey`,
        # `access_key`, `accesskey`, `ACCESS_KEY`) dan `passwd`
        # (jamak `passwds` dan camelCase `passwdHash` ikut tertangkap
        # lewat lookahead batas kata yang sama). False positive
        # residu #1997 (issue #2024): `session`/`auth` menuduh
        # penghitung yang bukan rahasia — `sessionCount`,
        # `authCount`, `sessionSize`, `authLength`, juga bentuk
        # snake_case (`session_count`), konstanta (`SESSION_COUNT`)
        # dan jamak (`sessionCounts`). Cabang `session`/`auth` kini
        # membawa lookahead negatif atas sufiks hitung itu; batas
        # `(?![A-Za-z])` menjaga `sessionCounter`/`sessionCountdown`
        # (bukan sufiks eksak) dan `sessionSecret`/`authHeader`
        # tetap tertuduh. Pengecualian itu ternyata timpang
        # (issue #2045): hanya ditempel pada cabang `session`/
        # `auth`, sehingga `tokenCount`/`pinCount`/`secretCount`
        # (dan saudara `credentialCount`/`passwordCount`/
        # `tokenLength`/`tokenSize`/`apiKeyCount`/`accessKeyCount`/
        # `TOKEN_COUNT`) tetap tertuduh padahal angka hitung yang
        # sama bukan rahasia. Lookahead negatif itu kini dipindah
        # ke luar alternasi sehingga berlaku sama untuk SEMUA
        # cabang — tanpa mengubah batas sufiks eksak maupun
        # lookahead batas kata di belakangnya.
        # Kata sensitif di dalam literal string (issue #2095):
        # `Log.d(TAG, "session started")` / `Log.d("auth", "ok")` /
        # `Log.d("x", "token=<redacted>")` dulu menembak di level
        # error padahal hanya label teks — lintasan per baris
        # memindai baris mentah dan flag `skip_in_strings` tak
        # menolong karena awal cocoknya sink `Log.`, bukan kata
        # sensitifnya. Lintasan per baris kini mencocokkan ulang
        # pola atas baris terblanko (lihat scan_text), jadi kata
        # di dalam string/komentar tak lagi menuduh; pengenal
        # asli dan interpolasi template tetap menembak.
        r"(?:\bLog\.(?:[vdiew]|wtf|println)|\bSystem\.(?:out|err)\.print(?:ln)?|(?<![.\w])\bprint(?:ln)?)\s*\([^;\n]*(?:token|pin|password|passwd|secret|credential|session|auth|api[-_]?key|access[-_]?key)(?![-_]?(?:counts?|sizes?|lengths?)(?![A-Za-z]))(?=(?-i:[A-Z0-9_=])|(?-i:s(?![A-Za-z]))|[^A-Za-z0-9_])",
        frozenset({"kotlin", "java"}),
        multiline=True,
    ),
    Rule(
        "webview_js_bridge",
        "error",
        "JavaScript bridge exposes Android internals to web content",
        r"\baddJavascriptInterface\s*\(",
        frozenset({"kotlin", "java"}),
    ),
    Rule(
        "webview_javascript_enabled",
        "error",
        "WebView JavaScript execution is enabled",
        # Bentuk Java + properti Kotlin (issue #1707): cara idiomatis
        # Kotlin `settings.javaScriptEnabled = true` (WebExtractActivity)
        # dulu lolos karena pola hanya kenal pemanggilan setter Java.
        # Bentuk terbungkus baris (issue #1779): nilai `true` yang
        # dibungkus formatter ke baris berikut lolos dari lintasan per
        # baris — celah `= ... true` pada alternatif penugasan dibungkus
        # grup inline (?s:...) dan aturan ini ikut lintasan multi-baris
        # agar celah itu bisa menyeberangi newline. Bentuk lewat
        # variabel (`= flag`) memang tak bisa ditangkap regex — diakui
        # di issue, tak dipaksakan.
        r"(?:\bsetJavaScriptEnabled\s*\(\s*true\s*\)|\bjavaScriptEnabled(?s:\s*=\s*)true\b)",
        frozenset({"kotlin", "java"}),
        multiline=True,
    ),
    Rule(
        "webview_file_access",
        "error",
        "WebView file access is enabled",
        # Setelan file-access WebView (issue #1940): tanpa aturan,
        # `allowUniversalAccessFromFileURLs = true` (halaman web bisa
        # membaca berkas file:// perangkat), `allowFileAccessFromFileURLs`
        # dan `allowFileAccess = true` lolos total — dua aturan WebView
        # yang ada hanya kenal JS bridge dan javaScriptEnabled. Bentuk
        # setter Java + properti Kotlin, seperti aturan
        # webview_javascript_enabled (termasuk nilai yang dibungkus
        # formatter ke baris berikut); nilai `= false` eksplisit
        # (WebExtractActivity) sengaja TAK ditangkap. Bentuk lewat
        # variabel (`= flag`) memang tak bisa ditangkap regex — diakui
        # di issue, tak dipaksakan.
        r"(?:\bsetAllow(?:UniversalAccessFromFileURLs|FileAccessFromFileURLs|FileAccess)\s*\(\s*true\s*\)|\ballow(?:UniversalAccessFromFileURLs|FileAccessFromFileURLs|FileAccess)(?s:\s*=\s*)true\b)",
        frozenset({"kotlin", "java"}),
        multiline=True,
    ),
    Rule(
        "world_readable_file",
        "error",
        "World-readable/writable local file mode",
        r"\bMODE_WORLD_(?:READABLE|WRITEABLE)\b",
        frozenset({"kotlin", "java"}),
    ),
    Rule(
        "backup_enabled",
        "error",
        "Android backup is enabled for local app data",
        r'\bandroid:allowBackup\s*=\s*["\']true["\']',
        frozenset({"xml"}),
    ),
    Rule(
        "sql_injection_sink",
        "error",
        "SQL statement appears to be concatenated at runtime",
        # Sink query() buta (issue #1981): pola lama hanya kenal
        # `rawQuery`/`execSQL` sehingga seleksi gabungan di
        # `SQLiteDatabase.query()` dan `ContentResolver.query()` lolos
        # total — padahal argumen ke-3 keduanya (selection) adalah
        # klausa WHERE mentah yang sama berbahayanya dengan SQL
        # `rawQuery`. `query` generik sengaja ditangkap: di
        # Kotlin/Java Android, satu-satunya `query(...)` yang
        # menerima seleksi SQL adalah kedua API itu (plus
        # `SQLiteQueryBuilder`/`ContentProviderClient` yang sama
        # berbahayanya). Deklarasi `fun query(` dikecualikan lewat
        # lookbehind negatif — itu definisi, bukan panggilan.
        # Sink delete()/update() buta (issue #2020): kelas yang sama
        # — `SQLiteDatabase.delete/update` dan
        # `ContentResolver.delete/update` menerima whereClause /
        # selection mentah sebagai argumen, jadi `"id=" + id` di
        # sana sama berbahayanya dengan di `query()` — tetapi pola
        # di atas tak mengenal nama itu dan probe audit 0 temuan.
        # `delete`/`update` generik sengaja ditangkap seperti
        # `query`: di Kotlin/Java Android, pemanggilan `delete`/
        # `update` berargumen yang menerima klausa WHERE mentah
        # adalah kedua API itu (plus `ContentProviderClient`);
        # `File.delete()` tanpa argumen dan `MessageDigest.update`
        # tak membawa `+`/`${` sehingga tetap bersih. Deklarasi
        # `fun delete(`/`fun update(` dikecualikan seperti `query`.
        # Dua penjaga agar kode sah tetap bersih: (1) `+` yang
        # diikuti literal string (`"a" + "=1"`) TIDAK dituduh —
        # gabungan dua konstanta tak bisa membawa input luar
        # (bentuk hidup `FileSaver.kt:726`, `IS_PENDING + "=1"`);
        # (2) `+` yang diikuti `=`/`+` (`+=`/`++`) TIDAK dituduh
        # — itu penugasan/inkremen di pernyataan yang sama, bukan
        # gabungan string (bentuk hidup `StorageCleanup.kt:87`,
        # `if (f.delete()) freed += size`).
        # Bentuk sah tetap bersih: seleksi berparameter `?`, seleksi
        # `null`, dan seleksi variabel (mis. `LIKE ?` + `escapeLike`
        # di HttpControlServer.kt:2553/:2607) — `+` di luar panggilan
        # tak terlihat pola ini. Residu yang diakui: seleksi yang
        # dirakit di variabel di luar panggilan tetap tak terlihat
        # regex, seperti batas yang sama pada aturan sink lain; dan
        # gabungan yang SATU-SATUNYA `+`-nya berbentuk `variabel +
        # "literal"` (mis. `prefix + "=1"`) lolos karena penjaga (1)
        # tak bisa membedakan pengenal konstanta dari variabel —
        # bentuk dominan (`"literal" + variabel`, `${}`) tetap
        # tertangkap.
        # Interpolasi `$var` telanjang (issue #2094): bentuk
        # idiomatis Kotlin `"id=$id"` dulu lolos total — pola hanya
        # kenal `+` dan `${`. Cabang baru menangkap `$` yang
        # langsung diikuti pengenal (`$id`, `$user.name` — titik
        # sesudah nama tak perlu dicocokkan, nama saja cukup
        # sebagai bukti interpolasi). Dua penjaga: (1) `$` yang
        # didahului `\` TIDAK dituduh — `\$id` adalah dolar
        # literal, bukan interpolasi; (2) `$` yang diikuti angka
        # (`$5`) TIDAK dituduh — itu dolar literal, bukan nama
        # variabel. Di Kotlin, `$pengenal` di dalam string
        # kutip-ganda/raw-string SELALU interpolasi sebelum
        # sampai ke SQLite, jadi tak ada bentuk sah yang
        # tertuduh di sini; di Java `$` memang literal (parameter
        # bernama SQLite), tetapi repo ini tak punya berkas .java
        # dan cabang `${` yang lama punya risiko yang sama.
        # Lintasan multi-baris tetap menangkap bentuk terbungkus
        # formatter HANYA bila pemicunya di luar string: blanko
        # mempertahankan `$nama` sebagai kode, tetapi atom kutip
        # pada pola rentang menelan isi string utuh — termasuk
        # `$id` di dalamnya — sehingga interpolasi yang baru
        # muncul di baris lanjutan panggilan terbungkus tak
        # terlihat lintasan ini (kelas yang sama berlaku untuk
        # `${}` sejak dulu; bentuk satu baris ditangkap lintasan
        # per baris). Regex tak bisa membedakan isi string dari
        # pemicu di luarnya, jadi bentuk itu DITUTUP lintasan
        # khusus di scan_text (_temuan_sql_interpolasi_terbungkus,
        # issue #2120): tiap panggilan sink dipindai sadar-string
        # sampai kurung penutupnya dan interpolasi `$var`/`${...}`
        # yang hidup di dalam literal string argumennya menembak
        # — termasuk di string mentah `"""..."""` dan di argumen
        # panggilan bersarang. Penjaga yang sama dengan regex
        # dipertahankan: `\$id` (dolar escape) dan `$5` (dolar
        # diikuti angka) tetap bersih, begitu pula string
        # berparameter `?` dan string tanpa interpolasi; paritas
        # backslash membuat `\\$id` (backslash escape +
        # interpolasi) ikut tertangkap di lintasan itu, berbeda
        # dengan regex sebaris yang menekannya.
        # Residu yang diakui: `\$id` di dalam string mentah
        # `"""..."""` tetap ditekan seperti regex (di string
        # mentah Kotlin `\$` sebenarnya tetap interpolasi, tapi
        # bentuk ini praktis tak muncul); panggilan sink tanpa
        # kurung penutup dalam 2000 karakter tak dinilai (kode tak
        # lengkap); dan `$var` di dalam komentar baris yang sama
        # sesudah panggilan ikut tertuduh seperti halnya `${` dan
        # `+` (kelas FP yang sama, sudah ada).
        # (Residu lama `\\$id` — backslash ganda lalu interpolasi —
        # yang ditekan penjaga (1) karena lookbehind hanya melihat
        # satu `\` DITUTUP lintasan khusus #2120 di atas: di sana
        # pasangan escape dilewati utuh sehingga interpolasi
        # sesudahnya tetap tertangkap, sebaris maupun terbungkus.)
        # Interpolasi rujukan konstanta (issue #2120): tanpa
        # penjaga ini lintasan baru menuduh tiga situs hidup —
        # `resolver.query(` terbungkus di HttpControlServer.kt,
        # ZipCreator.kt, dan MediaLibrary.kt yang menginterpolasi
        # `${MediaStore.MediaColumns.<KOLOM>} = ?` / `... DESC`
        # (nama kolom framework — konstanta, bukan input luar).
        # Interpolasi yang isinya hanya rantai pengenal berujung
        # segmen SCREAMING_CASE (`$KONSTANTA`,
        # `$Obj.KONSTANTA`, `${MediaStore.MediaColumns.X}`)
        # dibebaskan di KEDUA lintasan — lintasan terbungkus lewat
        # _akhir_interpolasi_konstan_sql, lintasan per baris lewat
        # cocok-ulang atas salinan yang interpolasi konstantanya
        # diblanko — supaya sebaris dan terbungkus berperilaku
        # sama. Rujukan konstan diasumsikan konstanta (konvensi
        # penamaan Kotlin/Java); `var` bernama SCREAMING_CASE
        # yang memegang input luar akan lolos — bentuk itu tak ada
        # di repo dan melanggar konvensi.
        # Seleksi di variabel (issue #2188, residu #2120):
        # `val q = "SELECT ... $id"` + `db.rawQuery(q, null)` dulu
        # lolos total — regex maupun lintasan terbungkus hanya
        # melihat interpolasi di dalam argumen panggilan. Kini
        # lintasan khusus _temuan_sql_seleksi_variabel melacak
        # penugasan satu lompatan: RHS berinterpolasi hidup /
        # gabungan `+` pengenal / alias dari variabel berbahaya
        # dicatat, lalu argumen pengenal telanjang di panggilan
        # sink menembak. Penilai RHS yang sama membebaskan
        # interpolasi konstanta dan seleksi `?`, jadi keempat situs
        # hidup HttpControlServer.kt (selection `LIKE ?` +
        # escapeLike) tetap bersih. Yang tetap buta: RHS lewat
        # pemanggil (`val s = buatSeleksi(id)`).
        # Aliran lewat pemanggil, sufiks di situs panggil, dan
        # RHS multi-baris (issue #2223, susulan #2188): `fun q(sel)
        # { db.rawQuery(sel, null) }` + `q(db, "SELECT ... $id")`
        # dulu lolos total, begitu pula `db.delete("t", w +
        # " AND x=1", null)` dan RHS yang berlanjut di baris
        # berikut. Kini lintasan _temuan_sql_param_fungsi menandai
        # parameter yang mengalir ke argumen seleksi sink, lalu
        # menilai argumen di situs panggil; _rhs_sql_berbahaya
        # memanjang ke baris lanjutan `+`; dan argumen sink
        # bermvariabel dipecah per suku `+` sehingga sufiks literal
        # atas variabel berbahaya menembak. Yang tetap buta:
        # aliran lewat nilai kembali fungsi (`return`), rakitan
        # StringBuilder/buildString, pemanggilan metode
        # (`obj.nama(`), aliran via variabel lokal (`val s = sel`
        # di dalam fungsi), dan aliran lintas-berkas.
        # Perakitan lewat formatter (issue #2215): `String.format
        # ("...%s", id)` dan `"...%s" % (id,)` dulu lolos total —
        # tak ada penilai argumen format di lintasan mana pun.
        # Kini lintasan terbungkus (_temuan_sql_interpolasi_terbungkus)
        # menilai format di argumen panggilan, penilai RHS
        # (_rhs_sql_berbahaya) menilainya di penugasan variabel,
        # dan lintasan baru _temuan_sql_format_python menilainya di
        # berkas .py (aturan ini Kotlin/Java saja, jadi bentuk Python
        # tak pernah terjangkau sebelumnya). Yang tetap buta: string
        # format yang dirakit dulu di variabel (`val f = "...%s"`)
        # lalu diformat di tempat lain, dan format lewat pemanggil
        # (`buatQuery(id)`) — backstop CodeQL.
        r"(?:\b(?:rawQuery|execSQL)|(?<!fun )\b(?:query|delete|update))\s*\([^;\n]*(?:\+\s*[^\"'\s=+]|\$\{|(?<!\\)\$[A-Za-z_][A-Za-z0-9_]*)",
        frozenset({"kotlin", "java"}),
        multiline=True,
    ),
    Rule(
        "external_path_sink",
        "error",
        "File path is built directly from an external request parameter",
        # Sink buta (issue #1941): pola lama hanya kenal `File`/
        # `Paths.get` sehingga `FileInputStream(parms["f"])`,
        # `FileOutputStream`/`RandomAccessFile` dan
        # `Files.readAllBytes(Path.of(parms["f"]))` lolos total —
        # padahal semuanya membuka/menulis berkas yang sama
        # berbahayanya dengan `File`. `Path.of` ditangkap seperti
        # `Paths.get`; `Files.*` dibatasi ke metode baca/tulis/buka
        # stream/salin/hapus — `exists`/`isDirectory` dan sejenisnya
        # hanya oracle, sengaja TAK ditangkap agar tak membanjiri.
        # Sumber buta (issue #1941): pola lama hanya kenal
        # `parms[`/`getParameter`/`queryParameters`/`request.query`
        # sehingga `File(session.uri)` lolos — padahal `session.uri`
        # (NanoHTTPD; dipakai hidup sebagai `removePrefix("/file/")`
        # di HttpControlServer.kt:3063) adalah path request mentah.
        # Ditambah `queryParameterString` (dipakai hidup :482/:896),
        # `getParameters()` (HttpBody.kt) dan `getQueryParameter`
        # (aksesori query Android Uri).
        # Sink + sumber buta (issue #1982, residu #1941): pola lama
        # juga buta terhadap `FileReader(parms["f"])` dan
        # `FileWriter(parms["f"])` — keduanya membuka/menulis berkas
        # dari string path yang sama berbahayanya dengan
        # `FileInputStream` — serta terhadap sumber `uri.path`
        # (`File(uri.path + url)` lolos; probe audit p4.kt:7,9,10).
        # `uri\.path\b` memakai batas kata agar `uri.pathSegments`
        # (daftar segmen, bukan string path) tak terbaca sebagai
        # sumber ini. Tak ada produsen hidup: tidak ada
        # `FileReader`/`FileWriter`/`uri.path` sebagai sumber path
        # di kode produksi (DUGAAN issue).
        # Oracle lewat Path.of/Paths.get (issue #2100): komentar
        # #1941 di atas SUDAH benar untuk `Files.*` langsung,
        # tetapi `Files.exists(Path.of(parms["f"]))` tetap
        # menembak — `Path.of`/`Paths.get` sendiri tercantum
        # sebagai sink, jadi pembungkus oracle-nya tak
        # menyelamatkan. Penjaga lookbehind negatif di depan
        # alternasi sink membebaskan sink yang LANGSUNG dibungkus
        # oracle boolean `Files.*` (satu Path, hanya jawab
        # ya/tidak, tak pernah membuka/membaca/menulis isi
        # berkas): `exists`, `notExists`, `isDirectory`,
        # `isRegularFile`, `isSymbolicLink`, `isReadable`,
        # `isWritable`, `isExecutable`. Batas yang disengaja:
        # metadata bernilai (`size`, `getLastModifiedTime`,
        # dst.) TIDAK dibebaskan — bukan oracle boolean dan tak
        # disebut issue, jadi tetap fail-closed. Residu yang
        # diakui: spasi/baris baru antara nama oracle dan `(`
        # (`Files.exists (Path.of...` atau terbungkus formatter)
        # masih menembak karena lookbehind Python wajib
        # lebar-tetap — gaya repo tak memakai spasi itu dan tak
        # ada produsennya di app code.
        r"(?<!Files\.exists\()(?<!Files\.notExists\()(?<!Files\.isDirectory\()(?<!Files\.isRegularFile\()(?<!Files\.isSymbolicLink\()(?<!Files\.isReadable\()(?<!Files\.isWritable\()(?<!Files\.isExecutable\()\b(?:FileInputStream|FileOutputStream|RandomAccessFile|FileReader|FileWriter|File|Paths\.get|Path\.of|Files\.(?:readAllBytes|readString|readAllLines|newInputStream|newOutputStream|newBufferedReader|newBufferedWriter|write|writeString|copy|lines|delete|deleteIfExists))\s*\([^;\n]*(?:parms\[|getParameter|getParameters\s*\(|getQueryParameter|queryParameters|queryParameterString|request\.query|session\.uri|uri\.path\b)",
        frozenset({"kotlin", "java"}),
        multiline=True,
    ),
    Rule(
        "shell_true",
        "error",
        "Operating-system command runs through a shell",
        # Bentuk shell lain di Python (issue #1717): os.system dan
        # os.popen dulu tak ada aturannya — tanpa ini panggilan keduanya
        # di skrip lolos hijau. Sama berbahayanya dengan shell=True.
        # Nilai truthy diperluas (issue #1814): pola lama hanya kenal
        # True dan 1, padahal bilangan bukan-nol lain (termasuk
        # negatif) dan string non-kosong mengaktifkan shell yang sama
        # di Python. Nilai falsy (0, False, string kosong) TIDAK
        # boleh tertangkap — alternatif disusun agar ketiganya gagal
        # cocok: bilangan menuntut digit pertama 1-9, string menuntut
        # minimal satu karakter isi.
        # Literal berprefiks (issue #1831): ejaan `+1`, `0x1`, `1_0`
        # dulu lolos karena alternatif desimal hanya menerima tanda
        # `-` dan digit polos. Alternatif numerik kini menerima tanda
        # +/- opsional, prefiks 0x/0o/0b (masing-masing menuntut
        # minimal satu digit bukan-nol pada basisnya), dan garis
        # bawah antar digit — `0`/`0x0`/`0o0`/`0b0` tetap falsy dan
        # tetap gagal cocok.
        # Nilai dari variabel (issue #1938): `shell=flag` dulu lolos
        # total karena pola hanya kenal literal — padahal variabel
        # truthy di runtime (mis. dari argumen/ENV) mengaktifkan
        # shell yang sama. Cabang pengenal menangkap nama variabel
        # telanjang maupun rantai atribut (`self.use_shell`,
        # `config.shell`); nilainya tak bisa dipastikan falsy secara
        # statis, jadi aturan fail-closed: ditandai, dan pemakaian
        # yang memang aman ditekan eksplisit via audit-ignore.
        # Yang jelas False dan tetap bersih: literal `False`/`None`
        # (dijaga negative lookahead — nama seperti `Falsex` tetap
        # variabel dan tetap ditandai) serta `0` dan kawanannya.
        # Dict-unpacking (issue #1996): `subprocess.run(cmd, **opts)`  # audit-ignore: shell_true
        # dan `subprocess.run(cmd, **{'shell': True})` dulu lolos  # audit-ignore: shell_true
        # total karena pola menuntut literal `shell=` di dalam
        # kurung — padahal dict yang di-unpack bisa memuat
        # `shell: True` (skenario persis issue ini). Isi dict tak
        # bisa dipastikan regex, jadi aturan fail-closed seperti
        # #1938: SEMUA `**` di panggilan subprocess ditandai.
        # Trade-off yang diterima sadar: `**` yang isinya terbukti
        # aman (mis. `**{"capture_output": True}`) ikut tertuduh
        # dan harus ditekan eksplisit via audit-ignore — sama
        # seperti `shell=flag`. Alternatif yang ditolak: hanya
        # menuduh bila nama/dict menyebut "shell" — itu meloloskan
        # persis skenario issue (`**opts`).
        # Yang tetap bersih: panggilan subprocess tanpa `**` (mis.
        # `run(cmd)` polos) dan gabung dict di luar panggilan
        # subprocess (mis. `{**os.environ}` di check_repo.py:95) —
        # cabang ini menuntut awalan `subprocess.` + nama fungsi +
        # kurung buka, jadi keduanya tak kena.
        # Residu #1996 ditutup (issue #2025): `**` di dalam literal
        # string argumen (mis. `run(["echo", "**"])` atau glob
        # `run(["rg", "--glob", "**/*.kt"])`) dan di komentar `#`
        # dulu ikut tertuduh di lintasan per baris — lintasan
        # multi-baris tak kena karena memakai blank_literals.
        # Kini lintasan per baris melepas temuan yang HANYA ditopang
        # `**`/`shell=` di dalam string/komentar
        # (_cocok_shell_true_semu), dan lintasan sadar-impor memakai
        # penilai yang sama atas argumennya. `shell=` bernilai truthy
        # di luar string tetap menembak, begitu pula unpack `**`
        # yang asli — termasuk bila string glob mendahuluinya di
        # baris yang sama. Sisa residu #1996 DITUTUP (issue #2048):
        # baris yang seluruhnya literal string (mis. contoh kode di
        # dalam string/docstring) dulu masih tertuduh — span cocoknya
        # berawal di dalam string sehingga penilai tak melihat
        # pembukanya. Kini lintasan per baris hanya memakai cocok
        # yang berawal di kode (awal cocok di dalam string/komentar
        # dilewati lewat mask baris terblanko, offset 1:1) dan
        # lintasan multi-baris memakai penilai Python yang sama
        # untuk berkas .py — jadi `x = "subprocess.run(cmd,
        # **opts)"`, `'''...'''`, isi docstring, dan
        # `val s = "eval(userInput)"` bersih, sementara panggilan
        # asli (termasuk di interpolasi f-string dan sesudah string
        # di baris yang sama) tetap menembak.
        # Gaya impor buta (issue #2019): `from subprocess import
        # run` + `run(cmd, shell=True)` dan `import subprocess as
        # sp` + `sp.run(cmd, shell=True)` dulu lolos total karena
        # pola di atas menuntut awalan literal `subprocess.`.
        # Regex saja tak bisa menutupnya — pola telanjang `run(`
        # menuduh tiap fungsi lain bernama run — jadi penutupnya
        # lintasan sadar-impor di scan_text (_temuan_shell_alias):
        # ikatan impor dibaca dulu, hanya callee yang terikat yang
        # dinilai (termasuk alias `as`, impor bintang, dan `**`).
        # Peluncur shell eksplisit + eksekusi dinamis (issue #1980,
        # residu #1938): konstruktor ProcessBuilder yang argumen
        # pertamanya "sh" atau "bash" — langsung maupun dibungkus
        # listOf/arrayOf — dulu lolos total, padahal sama berbahayanya
        # dengan Runtime.exec yang sudah ditangkap. Biner lain ("ls")
        # sengaja TAK ditangkap: itu eksekusi program biasa, bukan
        # shell. Residu #2048 (issue #2072): cabang ProcessBuilder di
        # pola ini tetap buta terhadap bentuk terbungkus baris —
        # lintasan multi-baris berjalan atas blank_literals yang
        # menghapus isi "sh"/"bash". Penutupnya bukan di pola ini,
        # melainkan lintasan khusus atas teks asli di scan_text
        # (_PROCESS_BUILDER_SH_RE). Kurung pengelompok (issue
        # #2190): `ProcessBuilder(("sh"))` dulu lolos total karena
        # pola menuntut literal tepat sesudah `(` — kini `(?:\(\s*)*`
        # mengizinkan kurung pengelompok sebelum literal maupun
        # sebelum pembungkus daftar; `("sh")` di konteks non-shell
        # tetap tak tertuduh karena cabang ini menuntut awalan
        # `ProcessBuilder`. Kurung pengelompok (issue #2214, residu
        # #2190): `shell=(True)` dulu lolos total karena pola
        # menuntut nilai tepat sesudah `=` — `(?:\(\s*)*` yang sama
        # kini mengizinkan kurung sebelum nilai; `shell=(False)` /
        # `shell=(0)` tetap bersih lewat alternatif nilai yang sama
        # (falsy gagal cocok). Fungsi bawaan Python eval dan exec serta keluarga
        # os.spawn* juga dulu buta: ketiganya mengeksekusi kode atau
        # program dinamis dari string. Dua penjaga agar kode sah tetap
        # bersih: pemanggilan metode dan deklarasi metode dikecualikan
        # lewat lookbehind negatif — `override fun exec` milik
        # NanoHTTPD di HttpControlServer.kt:273 adalah deklarasi,
        # bukan eksekusi shell, dan sempat tertuduh probe pertama.
        r"\bsubprocess\.\w+\s*\([^;\n]*shell\s*=\s*(?:\(\s*)*(?:True\b|[+-]?(?:0[xX][0-9a-fA-F_]*[1-9a-fA-F][0-9a-fA-F_]*|0[oO][0-7_]*[1-7][0-7_]*|0[bB][01_]*1[01_]*|[1-9][\d_]*)\b|\"(?:[^\"\\]|\\.)+\"|'(?:[^'\\]|\\.)+'|(?!(?:False|None)\b)[A-Za-z_][A-Za-z0-9_]*(?:\.[A-Za-z_][A-Za-z0-9_]*)*\b)|\bsubprocess\.\w+\s*\([^;\n]*\*\*|\bRuntime\.getRuntime\(\)\.exec\s*\(|\bos\.system\s*\(|\bos\.popen\s*\(|\bProcessBuilder\s*\(\s*(?:\(\s*)*(?:(?:listOf|arrayOf|mutableListOf)\s*\(\s*(?:\(\s*)*)?\"(?:/(?:[^\"/]+/)*)?(?:sh|bash|dash|ash|zsh|ksh|fish|mksh|csh|tcsh)\"|\bProcessBuilder\s*\(\s*(?:\(\s*)*(?:(?:listOf|arrayOf|mutableListOf)\s*\(\s*(?:\(\s*)*)?\"(?:/(?:[^\"/]+/)*)?busybox\"\s*,\s*\"(?:sh|bash|dash|ash|zsh|ksh|fish|mksh|csh|tcsh)\"|(?<![.\w])(?<!fun )(?<!void )\beval\s*\(|(?<![.\w])(?<!fun )(?<!void )\bexec\s*\(|\bos\.spawn\w*\s*\(",
        frozenset({"python", "kotlin", "java"}),
        # Lintasan multi-baris yang sama seperti aturan sink lain
        # (issue #689): shell=True hasil bungkus formatter luput dari
        # pola per baris karena [^;\n]* berhenti di newline.
        multiline=True,
    ),
    Rule(
        "trust_all_certs",
        "error",
        "TrustManager/HostnameVerifier trusts all certificates",
        # Trust-all laten (issue #1717): celah cakupan — tak ada aturan
        # sama sekali untuk TrustManager yang memercayai semua sertifikat.
        # Dua bentuk yang terdeteksi regex: (1) checkServerTrusted/
        # checkClientTrusted berbadan kosong — override kosong TAK PERNAH
        # sah (wajib melempar CertificateException bila tak percaya);
        # badan berisi komentar saja ikut tertangkap lintasan multi-baris
        # (komentar diblanko jadi spasi). Klausul `throws ...` di antara
        # `)` dan `{` diizinkan pola (issue #1764): bentuk Java idiomatis
        # `checkServerTrusted(...) throws CertificateException {}` dulu
        # lolos total karena pola menuntut `{` tepat sesudah `)`. (2) HostnameVerifier yang
        # mengembalikan true tanpa syarat (`return true` / `-> true`).
        # Badan ekspresi Kotlin (issue #1807): override satu-ekspresi
        # `verify(...): Boolean = true` adalah bentuk idiomatis yang
        # sama berbahayanya tetapi tak cocok dua bentuk di atas —
        # alternatif ketiga menambalnya, ditambatkan ke tanda tangan
        # verify agar tak menuduh penugasan `= true` lain di badan.
        # Lambda Java (issue #1830): penugasan lambda ke variabel
        # bertipe HostnameVerifier (`HostnameVerifier hv = (h, s) ->
        # true;`, termasuk deklarasi yang dipecah baris dan badan
        # blok `-> { return true; }`) adalah bentuk keempat — tanpa
        # alternatif ini seluruh bentuk Java modern lolos karena
        # alternatif lama menuntut `HostnameVerifier {` persis.
        # Lambda yang mengembalikan ekspresi non-`true` literal
        # (verifier sah) tidak dituduh.
        # Yang diakui tak terdeteksi: checkServerTrusted yang return
        # diam-diam tanpa throw, dan getAcceptedIssuers kosong saja —
        # backstop CodeQL. TlsCompat memakai TrustManagerFactory sistem,
        # jadi aturan ini nol temuan di repo saat ini. Perhatian: `\b`
        # HANYA di cabang `return` — di depan `->` ia tak pernah cocok
        # (`-` bukan karakter kata, jadi tak ada word boundary sebelum
        # `->` yang didahului spasi; pola lama dengan `\b` di depan grup
        # membuat HostnameVerifier lambda lolos total).
        r"\bcheck(?:Server|Client)Trusted\s*\([^)]*\)\s*(?:throws[^{]*)?\{\s*\}|\bHostnameVerifier\s*(?:\(\))?\s*\{[^}]{0,500}?(?:\breturn\s+true|->\s*true|\bverify\s*\([^)]*\)\s*:\s*Boolean\s*=\s*true)\b|\bHostnameVerifier\s+[\w$]+\s*=\s*\([^)]*\)\s*->\s*(?:true\b|\{\s*return\s+true\b)",
        frozenset({"kotlin", "java"}),
        multiline=True,
    ),
    Rule(
        "nanohttpd_router",
        "error",
        "RouterNanoHTTPD/GeneralHandler must never be used (CVE-2020-13697)",
        # Komponen rentan NanoHTTPD (issue #1726): 2.3.1 adalah rilis
        # terakhir (2016) dan CVE-2020-13697 (XSS) ada di
        # RouterNanoHTTPD.GeneralHandler — tanpa perbaikan. App ini
        # tidak kena langsung (HttpControlServer extends NanoHTTPD dan
        # meng-override serve() sendiri), tapi pemakaian komponen itu
        # di masa depan harus digagalkan di sini, bukan ditemukan
        # sesudah rilis. Pemakaian kelas dasar NanoHTTPD + serve()
        # sendiri tetap diizinkan (sampel baris 5-6 wajib bersih).
        r"\b(?:RouterNanoHTTPD|GeneralHandler)\b",
        frozenset({"kotlin", "java"}),
    ),
    Rule(
        "js_dynamic_exec",
        "error",
        "Dynamic JavaScript execution/document write sink",
        # Argumen string setTimeout/setInterval (issue #1979): string
        # literal/template sebagai argumen pertama dieksekusi sebagai
        # kode — sama berbahayanya dengan eval. Hanya literal yang
        # ditangkap: argumen pengenal telanjang (`setTimeout(tick,
        # 1500)`, `setTimeout(r, 100)`) adalah idiom sah di kode hidup
        # (remote.src.html memakainya puluhan kali) dan regex tak bisa
        # membedakan variabel string (`setTimeout(userCode, 100)`)
        # dari referensi fungsi — menuduhnya membanjiri temuan palsu.
        # Bentuk variabel itu tetap buta; backstop-nya CodeQL.
        # `Function()` tanpa `new` (issue #2150): memanggil
        # konstruktor yang sama persis dengan `new Function()`
        # (semantik JS) — pola lama menuntut `new` sehingga
        # `const f = Function(userCode); f();` lolos total.
        # `Function` telanjang tanpa `(` (rujukan/tipe) dan
        # `Function.prototype...` tetap bersih — pola menuntut
        # `(` tepat sesudah nama. Bentuk tak langsung (issue #2186):
        # `window['Function'](...)` (kurung siku atas global yang
        # dikenal), `Function.call(`/`Function.apply(` (dengan
        # `(?<!\.)` supaya `Function.prototype.call` — yang
        # `.call`-nya milik `prototype`, bukan konstruktor —
        # tetap bersih, dan `x.Function.call` anggota objek juga
        # tak ikut), dan `(0, Function)(...)` (operator koma).
        # Alias destruktur (`const {Function: F} = window; F(...)`)
        # tak terjangkau regex — ditutup lintasan _temuan_dyn_alias
        # (hanya dari global yang dikenal; penimpa membersihkan).
        # Residu: `(0, eval)(...)`, `window.Function.call(...)`,
        # dan `F()` sesudah `F = Function('x')` — backstop CodeQL.
        # Alias `eval` + alias objek global + variabel string timer
        # (issue #2217): `_temuan_dyn_alias` kini juga melacak
        # `const e = eval` / `w.eval` / destruktur `{eval: e}`,
        # ikatan `const w = window` (lalu `w.Function`/`w['eval']`
        # dan destruktur dari `w`), serta variabel yang memegang
        # literal string tak-kosong lalu dipakai sebagai argumen
        # pertama `setTimeout`/`setInterval` — ketiganya 0 temuan di
        # probe audit. Penjaga: string kosong (`''`) bukan string
        # kode; penimpa ke non-string membersihkan (semantik
        # peristiwa terakhir seperti alias Function).
        # Residu: `(0, eval)(...)` (sudah dicatat di atas); alias
        # fungsi timer itu sendiri (`const t = setTimeout; t(s, 100)`);
        # `setTimeout` lewat alias objek yang fungsinya di-alias.
        # Bentuk tak langsung tambahan (issue #2222): operator koma
        # atas `eval`/global (`(0, eval)(...)`, `(0, window.Function)
        # (...)`, plus `.call`/`.apply`/`.bind` sesudah kurung
        # tutupnya); `window.Function.call(`/`window.eval.call(`
        # dan varian kurung sikunya (`window['Function'].call(`,
        # `window['eval'].call(`); `eval.call`/`.apply`/`.bind`
        # telanjang; `.bind` di semua cabang `.call`/`.apply`
        # yang sudah ada (alias lintasan ikut); dan rantai alias
        # (`const F = Function; const G = F;` — ditutup lintasan
        # _temuan_dyn_alias, satu pass urutan tekstual). Cabang
        # kurung siku kini memakai `(?-i:Function)`/`(?-i:eval)`
        # seperti cabang langsung — `window['function']` bukan
        # konstruktor (properti JS case-sensitive). Sisa yang
        # diakui buta: `(0, F)` atas alias, rantai alias objek
        # global (`const w2 = w;`), angka koma selain 0
        # (`(1, eval)`), dan `F()` sesudah `F = Function('x')`
        # — backstop CodeQL.
        # Penjaga huruf besar
        # (`(?-i:Function)`): semua Rule dikompilasi IGNORECASE,
        # tanpa ini `function (` kecil — ekspresi fungsi biasa,
        # mis. argumen `setTimeout(function () {...})` — ikut
        # tertuduh (probe pertama #2150 memerahkan
        # sample_xss_1979.js:24).
        r"\b(?:eval\s*\(|(?:new\s+)?(?-i:Function)\s*\(|(?<!\.)(?-i:Function)\.(?:call|apply|bind)\s*\(|(?<!\.)(?-i:eval)\.(?:call|apply|bind)\s*\(|(?:window|globalThis|self|global)\s*\.\s*(?-i:Function)\s*\.\s*(?:call|apply|bind)\s*\(|(?:window|globalThis|self|global)\s*\.\s*(?-i:eval)\s*\.\s*(?:call|apply|bind)\s*\(|(?:window|globalThis|self|global)\s*\[\s*['\"`](?:(?-i:Function)|(?-i:eval))['\"`]\s*\]\s*(?:\(\s*|\.\s*(?:call|apply|bind)\s*\()|document\.write\s*\(|(?:setTimeout|setInterval)\s*\(\s*['\"`])|\(\s*0\s*,\s*(?:(?-i:Function)|(?-i:eval)|(?:window|globalThis|self|global)\s*(?:\.\s*(?:(?-i:Function)|(?-i:eval))\b|\[\s*['\"`](?:(?-i:Function)|(?-i:eval))['\"`]\s*\]))\s*\)\s*(?:\(\s*|\.\s*(?:call|apply|bind)\s*\()",
        frozenset({"javascript", "html"}),
        multiline=True,
    ),
    Rule(
        "dom_xss_source",
        "error",
        "External request data reaches innerHTML without a visible boundary",
        # [^;\n]* (bukan .*): lintasan multi-baris menggantinya dengan
        # rentang bersarang terbatas sehingga sink yang dipecah baris
        # formatter ikut tertangkap (issue #345); per baris pun rentang
        # berhenti di ';' sehingga tak menuduh pernyataan lain.
        # Aliran data server (issue #1708): `fetch` -> item JSON -> `it`
        # -> string `html` dirakit lintas baris -> `innerHTML`. Sumber
        # literal lama (location/JSON.parse/dll.) tak mengenal `it.*`,
        # jadi pencopotan satu `escapeHtml` (mis. `+ escapeHtml(it.name)`
        # menjadi `+ it.name`) lolos hijau. Alternatif terakhir menutup
        # bentuk berbahayanya: field string server (`it.name/fileName/
        # url/path/title/label`) yang DIGABUNG TELANJANG ke HTML
        # (`+ it.name`, `${it.name}`) — bukan yang dibungkus pemanggil
        # aman (`escapeHtml(`, `encodeURIComponent(`, `socialFavicon(`,
        # `fileIcon(`, `fileTypeBadge(`, `fmt(`, ...) yang mendahului
        # field dengan `(`. `range_chars=1200` karena pernyataan
        # innerHTML galeri ~1028 karakter (300 bawaan berhenti 28
        # karakter sebelum `it.name` pertama). Sisa yang diakui buta:
        # variabel perantara (`html` dirakit di tempat lain) dan
        # pernyataan >1200 karakter — backstop-nya CodeQL.
        # Penugasan akumulasi `+=` (issue #1812): pola lama hanya
        # mengenal `=` polos, jadi `el.innerHTML += it.name` — idiom
        # lazim menambah markup — lolos total. Kepala pola kini
        # `\+?=` (bentuk `+= '<b>' + it.name` tertangkap alternatif
        # sumber biasa), DITAMBAH cabang khusus yang menambatkan
        # field PERSIS sesudah operator `+=` — di sana field memang
        # menempel tanpa `+`/`${` di depannya. Bentuk aman
        # `+= escapeHtml(it.name)` tetap bersih: field-nya didahului
        # `(`, bukan operator.
        # Perluasan issue #1763: penerima tak lagi hanya `it` — kode
        # remote nyata juga memakai `item`/`part`/`r` (mis. part.label
        # di breadcrumb, r.name/r.path di daftar root) plus `entry`/
        # `row`/`node`/`data`/`f`; field ditambah `error`/`message`;
        # bentuk kurung `it['name']` dan bentuk gabung array
        # `['<b>', item.name].join('')` ikut ditangkap. `\b` di depan
        # penerima menjaga nama seperti `other`/`metadata` tak ikut
        # tertangkap lewat ekor katanya. Alias variabel
        # (`const n = it.name; ... + n`) tetap buta — backstop CodeQL.
        # Penerima generik (issue #1936): daftar tetap
        # `it|item|part|r|entry|row|node|data|f` terbukti buta terhadap
        # penerima lain (`file.name`, `v.name`, `err.message`,
        # `e.message`, `o.label` lolos semua) — tiap nama baru menuntut
        # perluasan daftar lagi. Kelima kemunculan daftar kini
        # `[A-Za-z_$][\w$]*`: field string apa pun (`.name`/`.message`/
        # ...) yang digabung telanjang dari pengenal mana pun tertangkap,
        # tanpa menambah temuan di basis kode (scan repo sebelum/sesudah:
        # 11 temuan, 0 dom_xss_source baru). Pembungkus aman tetap bersih
        # karena field-nya didahului `(`, bukan `+`/`${`/`,`/`+=`. Alias
        # variabel tetap buta — backstop CodeQL.
        # Residu #1936/#1938 (issue #1979): empat lubang yang
        # dibuktikan probe p3.js — (1) penerima bersubskrip
        # (`items[i].name`) lolos karena pola menuntut `.` tepat
        # sesudah pengenal; penerima kini boleh membawa SATU subskrip
        # (`(?:\[[^\]\n]*\])?`) sebelum `.field`/bentuk kurung.
        # (2) Field di luar daftar (`it.description`) lolos karena
        # daftar field tetap; field kini generik
        # (`[A-Za-z_$][\w$]*`) — enumerasi nama field adalah permainan
        # kalah yang sama seperti enumerasi penerima (#1936). Tiga
        # penjaga menjaga field generik tetap bersih di kode hidup:
        # `\b` sesudah field + `(?!\s*\()` sesudahnya mengecualikan
        # pemanggilan metode — tanpa `\b`, `charAt(` cocok sebagai
        # field awalan `charA` (ditangkap probe: remote.src.html:2351
        # dan tiga `.map(...).join('')` ikut tertuduh); `(?!length\b)`
        # mengecualikan `.length` yang selalu numerik; lookahead
        # `(?!(?:UI_ICONS|ICONS)\b)` mengecualikan peta ikon statis
        # (`+ UI_ICONS.play`, remote.src.html:4421). (3) Sink baru:
        # `outerHTML` diperlakukan sama dengan `innerHTML` (penugasan
        # `=`/`+=`), dan `insertAdjacentHTML(pos, html)` — argumen
        # HTML-nya boleh diawali field telanjang sesudah koma
        # pemisah, jadi cabangnya memakai awalan `,\s*` tambahan.
        # (4) Argumen string setTimeout/setInterval pindah ke aturan
        # js_dynamic_exec (hanya literal; pengenal telanjang tetap
        # buta, lihat komentar di sana). Sisa yang diakui buta:
        # alias variabel, subskrip berantai (`a[i][j].name`), dan
        # pernyataan >1200 karakter — backstop-nya CodeQL. Scan repo
        # sebelum/sesudah: 0 temuan dom_xss_source/js_dynamic_exec
        # baru maupun hilang.
        # Penugasan langsung (issue #2092): semua alternatif di atas
        # menuntut awalan `+`/`${`/`,`/`[`/`+=` sesudah `=`, jadi
        # bentuk paling sederhana — `el.innerHTML = it.name` — lolos
        # total (probe: 0 temuan untuk `= it.name`, `= it.name + ''`,
        # `outerHTML = it.name`, `= data['name']`). Dua cabang baru
        # menambatkan field PERSIS sesudah `=` polos, mengikuti pola
        # cabang `+=` (#1812): penambatan inilah yang menjaga
        # `= escapeHtml(it.name)` tetap bersih — field di dalam
        # pemanggil aman tidak menempel pada `=`. Satu penjaga baru:
        # `(?!\s*\?)` mengecualikan field sebagai KONDISI ternary
        # (`mmMuteBtn.innerHTML = mmVideo.muted ? ICONS.mute :
        # ICONS.sound`, remote.src.html:6542 — boolean, nilainya
        # datang dari cabang ICONS); `==`/`===` tetap bersih tanpa
        # penjaga tambahan karena sesudah `=` pertama masih ada `=`
        # sehingga field tak cocok.
        # Sisa yang diakui buta: nilai ternary dan alias variabel
        # — DITUTUP lintasan khusus issue #2119 (lihat komentar
        # #2119 di bawah); pola regex di sini sendiri tetap tak
        # menjangkaunya.
        # Rantai opsional/panggilan/pembungkus (issue #2093): empat
        # lubang yang dibuktikan probe — (1) `?.` memutus pola
        # `.field`; (2) penerima harus pengenal, jadi hasil pemanggilan
        # (`foo().name`) lolos; (3) hanya SATU subskrip diizinkan
        # (`a[i][j].name` lolos); (4) field apa pun yang didahului `(`
        # dianggap pembungkus aman, termasuk `String()`/`wrap()` yang
        # tidak meng-escape apa pun. Penerima kini memakai rantai
        # segmen (subskrip `[i]`/`?.[i]`, panggilan `(...)`/`?.(...)`
        # satu tingkat bersarang, akses properti `.f`/`?.f`) sebelum
        # field akhir, dan field akhir boleh memakai `?.` — perhatikan
        # `?.[` adalah `?` + `.` + `[`, bukan `?` + `[` (jebakan saat
        # perbaikan pertama: fragmen kurung tanpa titik itu gagal total
        # untuk `x?.['name']`, dibuktikan probe). Dua alternatif baru
        # menembak field sebagai argumen pertama pemanggil TAK DIKENAL
        # (`String(it.name)`, `wrap(it.name)`): callee dikecualikan
        # hanya bila masuk daftar aman — `fmtDate` ditambahkan ke
        # daftar lama karena terbukti aman (remote.src.html:7386:
        # memaksa Number lalu merangkai angka tanggal, tak bisa
        # membawa markup; pemakaian `fmtDate(it.modified)` di
        # innerHTML galeri baris 3689/4412 wajib tetap bersih).
        # Tiga penjaga menjaga alternatif pembungkus tetap bersih di
        # kode hidup: lookbehind lebar-tetap per pemanggil aman
        # (`escapeHtml(String(it.name))` tetap bersih — bentuk ini
        # ADA di kode hidup, remote.src.html:5531, walau argumennya
        # `e` telanjang); `(?!\s*\)\s*\?)` mengecualikan hasil
        # panggilan sebagai KONDISI ternary (`fsIsNew(it.name) ? ...`,
        # remote.src.html:4425 — boolean, bukan isi HTML; prinsip yang
        # sama dengan penjaga `(?!\s*\?)` #2092); dan argumen harus
        # akses field (`String(x)`/`String(e)` tetap bersih).
        # Sisa yang diakui buta: nilai ternary dan alias variabel
        # — DITUTUP lintasan khusus issue #2119; argumen panggilan
        # berisi literal `)` (`foo(')').name`) dan panggilan
        # bersarang >1 tingkat (`foo(bar(baz())).name`); pembungkus
        # aman yang membungkus panggilan tak dikenal lintas
        # baris/spasi sesudah `(` (batas lookbehind lebar-tetap);
        # pernyataan >1200 karakter — backstop-nya CodeQL. Scan
        # repo sebelum/sesudah: 0 temuan dom_xss_source baru
        # maupun hilang.
        # Nilai ternary + alias variabel (issue #2119): kedua lubang
        # #2092/#2093 di atas — `cond ? it.name : ''`, `(cond ?
        # it.name : '')`, dan `const n = it.name; el.innerHTML = n;`
        # — dulu 0 temuan karena semua alternatif regex menuntut
        # awalan `+`/`${`/`,`/`[`/`=`/`+=` tepat sebelum field.
        # Regex tak bisa menilai posisi cabang ternary maupun
        # riwayat penugasan, jadi bentuk ini ditutup lintasan khusus
        # di scan_text (_temuan_xss_ternary_alias): tiap sink
        # innerHTML/outerHTML dinilai RHS-nya — field di posisi
        # nilai cabang ternary (sesudah `?`/`:`/`??`/`&&`/`||`,
        # di dalam kurung kelompok, atau sebagai nilai utuh)
        # menembak, begitu pula alias yang penugasan terakhirnya
        # sebelum sink memegang akses field (satu lompatan alias
        # ikut terbaca; RHS alias boleh ternary/`||`/pembungkus
        # tak dikenal, dan rantai metode string di atas field).
        # Penjaga yang sama dengan aturan regex
        # dipertahankan: field sebagai KONDISI ternary
        # (`mmVideo.muted ? …` tetap bersih; `it.name == 'x' ? …`
        # tetap menembak lewat cabang `=` pola lama — residu
        # false-positive yang sudah ada sebelum #2119, begitu pula
        # `it.name.length` telanjang), lanjutan rantai (`.length`,
        # `.prop`), perbandingan/`&&`, dan argumen pemanggil aman
        # (`escapeHtml(n)`, `fmtDate(…)`) tetap bersih; alias yang
        # ditimpa konstanta/skeleton statis/pemanggil aman juga
        # bersih.
        # Lintasan #2119 diperluas (issue #2148): gabung dengan
        # literal KOSONG di dalam RHS alias (`const n = it.name +
        # '';` — koersi string, dibedakan dari idiom angka
        # `it.itemCount + ' item'` lewat literal kosong persis);
        # alias destructuring (`const {name} = it;`, termasuk
        # rename/default/rest — sumber harus pengenal/rantai,
        # bukan pemanggilan); alias template (`` `x${it.name}` ``
        # — dinilai lewat rentang template utuh); rantai metode
        # lapangan di atas field (`slice`/`concat`/`toString` —
        # hanya sah di atas basis field, bukan alias); sink
        # insertAdjacentHTML dengan argumen ternary/alias (argumen
        # HTML sesudah koma pertama dinilai seperti RHS);
        # field telanjang sesudah `+` di dalam kurung kelompok
        # (`'<b>' + (it.name)` — telusur mundur kini transparan
        # terhadap kurung kelompok); alias lewat pemanggil tak
        # dikenal (`getName(it)` — argumennya penerima server/
        # field/alias tercemar; `String(x)` dan `new Foo(it)`
        # tetap bersih); dan `let` yang ditimpa di cabang `if`
        # (`let n = it.name; if (c) { n = ''; }` — penimpa bersih
        # membersihkan hanya bila kedalamannya tak lebih dalam
        # dari kedalaman cemaran, jadi penimpa di blok atas cemaran
        # tingkat atas tak membersihkan, tapi penimpa tingkat atas
        # atas cemaran di dalam fungsi membersihkan — tanpa
        # perbandingan ini taint lintas-fungsi tak pernah hilang).
        # Sisa yang diakui buta: gabung `+` TAK-kosong di dalam
        # RHS alias (`it.name + ' item'` — idiom angka tak bisa
        # dibedakan tanpa info tipe); penugasan berantai
        # (`a = b = it.name`); destructuring bersarang dan
        # destructuring dari hasil pemanggilan (`getData()`);
        # alias lintas berkas; template bersarang; plus sub-buta
        # #2093 yang sudah diakui di atas (argumen panggilan
        # berisi literal `)`, panggilan bersarang >1 tingkat,
        # pembungkus aman lintas baris, pernyataan >1200 karakter)
        # — backstop-nya CodeQL.
        # Destructuring array + alias lintas-fungsi (issue #2221):
        # `const [v] = [it.name]`, `v = a[0]`, fungsi yang
        # mengembalikan field (`return it.name;` — dinilai lewat
        # titik-tetap peta alias <-> fungsi pengembali, maks 3
        # putaran), dan callback elemen (forEach/map/filter/find/
        # some/every/flatMap atas penerima tercemar — param
        # pertamanya, termasuk destructuring objek/array, dibenihi
        # tercemar). Pemanggilan sebagai elemen array
        # (`[getName(it)]`) ikut mengalir lewat pengecualian
        # pemanggilan di telusur mundur. Sisa yang diakui buta:
        # `for...of` (tak ada analisisnya, termasuk `for (const
        # [k, v] of ...)`), penerima callback berantai
        # (`items.filter(...).forEach(...)`), interpolasi template
        # di dalam elemen array, destructuring bersarang,
        # destructuring dari hasil pemanggilan yang tak dikenal
        # (hanya tertutup bila fungsinya terbukti mengembalikan
        # data server), dan rantai alias lintas-fungsi lewat
        # variabel perantara yang butuh >3 putaran titik-tetap —
        # backstop-nya CodeQL. Scan repo sebelum/sesudah: 0 temuan
        # dom_xss_source baru maupun hilang.
        # Field numerik/boolean (issue #2149): angka/boolean yang
        # dicoerce ke string tak bisa membawa markup — `it.count`,
        # `it.enabled`, `it.name.length` dulu menembak (yang
        # terakhir diakui sebagai residu FP di pesan commit #2119).
        # Penjaga nama field kini nama numerik/boolean menurut
        # konvensi (daftar `_XSS_NONSTRING`: nama eksak + akhiran
        # gabungan `Count`/`Total`/`Bytes`/`Size`/`Length`) —
        # berlaku di pola raksasa ini maupun lintasan #2119/#2148
        # (termasuk destructuring dan argumen pemanggil); penjaga
        # pengikut `.length`/`?.length` sesudah field menutup
        # `it.name.length` (pola lama hanya mengecualikan field
        # YANG BERNAMA `length`). Nama string (`name`/`title`/
        # `label`/`state`/`error`/...) tetap menembak, begitu pula
        # nama gabungan di luar akhiran (`bytesDownloaded` di luar
        # daftar — fail-closed; pola hidupnya selalu terbungkus
        # `fmt`). Scan repo sebelum/sesudah: 0 temuan
        # dom_xss_source baru maupun hilang.
        # Awalan boolean konvensi (issue #2184): daftar #2149 tak
        # mengenal `isActive`/`hasChildren`/`canEdit`/`shouldShow`/
        # `wasRead` — nama-nama itu tertuduh 9/9. Kini aman lewat
        # alternatif awalan di `_XSS_NONSTRING` (dan ke-13 kemunculan
        # daftar aman di pola raksasa ini): awalan + huruf besar,
        # ditolak bila berakhiran sufiks string (`isActiveLabel`/
        # `isActiveName` tetap menembak — lihat penolak lookbehind
        # di sana). `isactive` huruf kecil tetap menembak.
        r"\b(?:innerHTML|outerHTML)\s*\+?=[^;\n]*(?:location\.|location\[|window\.location|document\.URL|decodeURI|JSON\.parse|parms\[|request\.query|(?:\+\s*|\$\{\s*)(?!(?:UI_ICONS|ICONS)\b)\b[A-Za-z_$][\w$]*(?:(?:\?\.)?\[[^\]\n]*\]|(?:\?\.)?\((?:[^()\n]|\([^)\n]*\))*\)|(?:\?)?\.[A-Za-z_$][\w$]*)*(?:\?)?\.(?!(?:length|count|total|size|index|offset|limit|page|width|height|duration|bytes|progress|percent|percentage|amount|num|number|score|rating|price|quantity|weight|speed|bitrate|enabled|disabled|checked|selected|visible|hidden|muted|paused|active|inactive|complete|completed|done|ok|success|failed|valid|invalid|empty|loading|readOnly|[A-Za-z_$][\w$]*(?:Count|Total|Bytes|Size|Length)|(?-i:(?:is|has|can|should|was)[A-Z][\w$]*)(?<!Label)(?<!Name|Text|Html)(?<!Title)(?<!Content|Message)(?<!String))\b)[A-Za-z_$][\w$]*\b(?!\s*\()(?!\s*(?:\?)?\.\s*length\b)|(?:\+\s*|\$\{\s*)(?!(?:UI_ICONS|ICONS)\b)\b[A-Za-z_$][\w$]*(?:(?:\?\.)?\[[^\]\n]*\]|(?:\?\.)?\((?:[^()\n]|\([^)\n]*\))*\)|(?:\?)?\.[A-Za-z_$][\w$]*)*(?:\?\.)?\[\s*['\"](?!(?:length|count|total|size|index|offset|limit|page|width|height|duration|bytes|progress|percent|percentage|amount|num|number|score|rating|price|quantity|weight|speed|bitrate|enabled|disabled|checked|selected|visible|hidden|muted|paused|active|inactive|complete|completed|done|ok|success|failed|valid|invalid|empty|loading|readOnly|[A-Za-z_$][\w$]*(?:Count|Total|Bytes|Size|Length)|(?-i:(?:is|has|can|should|was)[A-Z][\w$]*)(?<!Label)(?<!Name|Text|Html)(?<!Title)(?<!Content|Message)(?<!String))\b)[A-Za-z_$][\w$]*['\"]\s*\](?!\s*(?:\?)?\.\s*length\b)|\b(?<!escapeHtml\()(?<!encodeURIComponent\()(?<!socialFavicon\()(?<!fileIcon\()(?<!fileTypeBadge\()(?<!fmt\()(?<!fmtDate\()(?<!fsRootIcon\()(?<!fsRootCap\()(?<!fsIconFor\()(?<!rowSubHtml\()(?!(?:escapeHtml|encodeURIComponent|socialFavicon|fileIcon|fileTypeBadge|fmt|fmtDate|fsRootIcon|fsRootCap|fsIconFor|rowSubHtml)\b)[A-Za-z_$][\w$]*\s*\(\s*\b[A-Za-z_$][\w$]*(?:(?:\?\.)?\[[^\]\n]*\]|(?:\?\.)?\((?:[^()\n]|\([^)\n]*\))*\)|(?:\?)?\.[A-Za-z_$][\w$]*)*(?:\?)?\.(?!(?:length|count|total|size|index|offset|limit|page|width|height|duration|bytes|progress|percent|percentage|amount|num|number|score|rating|price|quantity|weight|speed|bitrate|enabled|disabled|checked|selected|visible|hidden|muted|paused|active|inactive|complete|completed|done|ok|success|failed|valid|invalid|empty|loading|readOnly|[A-Za-z_$][\w$]*(?:Count|Total|Bytes|Size|Length)|(?-i:(?:is|has|can|should|was)[A-Z][\w$]*)(?<!Label)(?<!Name|Text|Html)(?<!Title)(?<!Content|Message)(?<!String))\b)[A-Za-z_$][\w$]*\b(?!\s*\()(?!\s*(?:\?)?\.\s*length\b)(?!\s*\)\s*\?)|\b(?<!escapeHtml\()(?<!encodeURIComponent\()(?<!socialFavicon\()(?<!fileIcon\()(?<!fileTypeBadge\()(?<!fmt\()(?<!fmtDate\()(?<!fsRootIcon\()(?<!fsRootCap\()(?<!fsIconFor\()(?<!rowSubHtml\()(?!(?:escapeHtml|encodeURIComponent|socialFavicon|fileIcon|fileTypeBadge|fmt|fmtDate|fsRootIcon|fsRootCap|fsIconFor|rowSubHtml)\b)[A-Za-z_$][\w$]*\s*\(\s*\b[A-Za-z_$][\w$]*(?:(?:\?\.)?\[[^\]\n]*\]|(?:\?\.)?\((?:[^()\n]|\([^)\n]*\))*\)|(?:\?)?\.[A-Za-z_$][\w$]*)*(?:\?\.)?\[\s*['\"](?!(?:length|count|total|size|index|offset|limit|page|width|height|duration|bytes|progress|percent|percentage|amount|num|number|score|rating|price|quantity|weight|speed|bitrate|enabled|disabled|checked|selected|visible|hidden|muted|paused|active|inactive|complete|completed|done|ok|success|failed|valid|invalid|empty|loading|readOnly|[A-Za-z_$][\w$]*(?:Count|Total|Bytes|Size|Length)|(?-i:(?:is|has|can|should|was)[A-Z][\w$]*)(?<!Label)(?<!Name|Text|Html)(?<!Title)(?<!Content|Message)(?<!String))\b)[A-Za-z_$][\w$]*['\"]\s*\](?!\s*(?:\?)?\.\s*length\b)(?!\s*\)\s*\?)|(?:\[|,)\s*(?!(?:UI_ICONS|ICONS)\b)\b[A-Za-z_$][\w$]*(?:(?:\?\.)?\[[^\]\n]*\]|(?:\?\.)?\((?:[^()\n]|\([^)\n]*\))*\)|(?:\?)?\.[A-Za-z_$][\w$]*)*(?:\?)?\.(?!(?:length|count|total|size|index|offset|limit|page|width|height|duration|bytes|progress|percent|percentage|amount|num|number|score|rating|price|quantity|weight|speed|bitrate|enabled|disabled|checked|selected|visible|hidden|muted|paused|active|inactive|complete|completed|done|ok|success|failed|valid|invalid|empty|loading|readOnly|[A-Za-z_$][\w$]*(?:Count|Total|Bytes|Size|Length)|(?-i:(?:is|has|can|should|was)[A-Z][\w$]*)(?<!Label)(?<!Name|Text|Html)(?<!Title)(?<!Content|Message)(?<!String))\b)[A-Za-z_$][\w$]*\b(?!\s*\()(?!\s*(?:\?)?\.\s*length\b)[^;\n]*?\]\s*\.\s*join\s*\()|\binsertAdjacentHTML\s*\([^;\n]*(?:location\.|location\[|window\.location|document\.URL|decodeURI|JSON\.parse|parms\[|request\.query|(?:\+\s*|\$\{\s*|,\s*)(?!(?:UI_ICONS|ICONS)\b)\b[A-Za-z_$][\w$]*(?:(?:\?\.)?\[[^\]\n]*\]|(?:\?\.)?\((?:[^()\n]|\([^)\n]*\))*\)|(?:\?)?\.[A-Za-z_$][\w$]*)*(?:\?)?\.(?!(?:length|count|total|size|index|offset|limit|page|width|height|duration|bytes|progress|percent|percentage|amount|num|number|score|rating|price|quantity|weight|speed|bitrate|enabled|disabled|checked|selected|visible|hidden|muted|paused|active|inactive|complete|completed|done|ok|success|failed|valid|invalid|empty|loading|readOnly|[A-Za-z_$][\w$]*(?:Count|Total|Bytes|Size|Length)|(?-i:(?:is|has|can|should|was)[A-Z][\w$]*)(?<!Label)(?<!Name|Text|Html)(?<!Title)(?<!Content|Message)(?<!String))\b)[A-Za-z_$][\w$]*\b(?!\s*\()(?!\s*(?:\?)?\.\s*length\b)|(?:\+\s*|\$\{\s*|,\s*)(?!(?:UI_ICONS|ICONS)\b)\b[A-Za-z_$][\w$]*(?:(?:\?\.)?\[[^\]\n]*\]|(?:\?\.)?\((?:[^()\n]|\([^)\n]*\))*\)|(?:\?)?\.[A-Za-z_$][\w$]*)*(?:\?\.)?\[\s*['\"](?!(?:length|count|total|size|index|offset|limit|page|width|height|duration|bytes|progress|percent|percentage|amount|num|number|score|rating|price|quantity|weight|speed|bitrate|enabled|disabled|checked|selected|visible|hidden|muted|paused|active|inactive|complete|completed|done|ok|success|failed|valid|invalid|empty|loading|readOnly|[A-Za-z_$][\w$]*(?:Count|Total|Bytes|Size|Length)|(?-i:(?:is|has|can|should|was)[A-Z][\w$]*)(?<!Label)(?<!Name|Text|Html)(?<!Title)(?<!Content|Message)(?<!String))\b)[A-Za-z_$][\w$]*['\"]\s*\](?!\s*(?:\?)?\.\s*length\b)|\b(?<!escapeHtml\()(?<!encodeURIComponent\()(?<!socialFavicon\()(?<!fileIcon\()(?<!fileTypeBadge\()(?<!fmt\()(?<!fmtDate\()(?<!fsRootIcon\()(?<!fsRootCap\()(?<!fsIconFor\()(?<!rowSubHtml\()(?!(?:escapeHtml|encodeURIComponent|socialFavicon|fileIcon|fileTypeBadge|fmt|fmtDate|fsRootIcon|fsRootCap|fsIconFor|rowSubHtml)\b)[A-Za-z_$][\w$]*\s*\(\s*\b[A-Za-z_$][\w$]*(?:(?:\?\.)?\[[^\]\n]*\]|(?:\?\.)?\((?:[^()\n]|\([^)\n]*\))*\)|(?:\?)?\.[A-Za-z_$][\w$]*)*(?:\?)?\.(?!(?:length|count|total|size|index|offset|limit|page|width|height|duration|bytes|progress|percent|percentage|amount|num|number|score|rating|price|quantity|weight|speed|bitrate|enabled|disabled|checked|selected|visible|hidden|muted|paused|active|inactive|complete|completed|done|ok|success|failed|valid|invalid|empty|loading|readOnly|[A-Za-z_$][\w$]*(?:Count|Total|Bytes|Size|Length)|(?-i:(?:is|has|can|should|was)[A-Z][\w$]*)(?<!Label)(?<!Name|Text|Html)(?<!Title)(?<!Content|Message)(?<!String))\b)[A-Za-z_$][\w$]*\b(?!\s*\()(?!\s*(?:\?)?\.\s*length\b)(?!\s*\)\s*\?)|\b(?<!escapeHtml\()(?<!encodeURIComponent\()(?<!socialFavicon\()(?<!fileIcon\()(?<!fileTypeBadge\()(?<!fmt\()(?<!fmtDate\()(?<!fsRootIcon\()(?<!fsRootCap\()(?<!fsIconFor\()(?<!rowSubHtml\()(?!(?:escapeHtml|encodeURIComponent|socialFavicon|fileIcon|fileTypeBadge|fmt|fmtDate|fsRootIcon|fsRootCap|fsIconFor|rowSubHtml)\b)[A-Za-z_$][\w$]*\s*\(\s*\b[A-Za-z_$][\w$]*(?:(?:\?\.)?\[[^\]\n]*\]|(?:\?\.)?\((?:[^()\n]|\([^)\n]*\))*\)|(?:\?)?\.[A-Za-z_$][\w$]*)*(?:\?\.)?\[\s*['\"](?!(?:length|count|total|size|index|offset|limit|page|width|height|duration|bytes|progress|percent|percentage|amount|num|number|score|rating|price|quantity|weight|speed|bitrate|enabled|disabled|checked|selected|visible|hidden|muted|paused|active|inactive|complete|completed|done|ok|success|failed|valid|invalid|empty|loading|readOnly|[A-Za-z_$][\w$]*(?:Count|Total|Bytes|Size|Length)|(?-i:(?:is|has|can|should|was)[A-Z][\w$]*)(?<!Label)(?<!Name|Text|Html)(?<!Title)(?<!Content|Message)(?<!String))\b)[A-Za-z_$][\w$]*['\"]\s*\](?!\s*(?:\?)?\.\s*length\b)(?!\s*\)\s*\?))|\b(?:innerHTML|outerHTML)\s*\+=\s*(?!(?:UI_ICONS|ICONS)\b)\b[A-Za-z_$][\w$]*(?:(?:\?\.)?\[[^\]\n]*\]|(?:\?\.)?\((?:[^()\n]|\([^)\n]*\))*\)|(?:\?)?\.[A-Za-z_$][\w$]*)*(?:\?)?\.(?!(?:length|count|total|size|index|offset|limit|page|width|height|duration|bytes|progress|percent|percentage|amount|num|number|score|rating|price|quantity|weight|speed|bitrate|enabled|disabled|checked|selected|visible|hidden|muted|paused|active|inactive|complete|completed|done|ok|success|failed|valid|invalid|empty|loading|readOnly|[A-Za-z_$][\w$]*(?:Count|Total|Bytes|Size|Length)|(?-i:(?:is|has|can|should|was)[A-Z][\w$]*)(?<!Label)(?<!Name|Text|Html)(?<!Title)(?<!Content|Message)(?<!String))\b)[A-Za-z_$][\w$]*\b(?!\s*\()(?!\s*(?:\?)?\.\s*length\b)|\b(?:innerHTML|outerHTML)\s*\+=\s*(?!(?:UI_ICONS|ICONS)\b)\b[A-Za-z_$][\w$]*(?:(?:\?\.)?\[[^\]\n]*\]|(?:\?\.)?\((?:[^()\n]|\([^)\n]*\))*\)|(?:\?)?\.[A-Za-z_$][\w$]*)*(?:\?\.)?\[\s*['\"](?!(?:length|count|total|size|index|offset|limit|page|width|height|duration|bytes|progress|percent|percentage|amount|num|number|score|rating|price|quantity|weight|speed|bitrate|enabled|disabled|checked|selected|visible|hidden|muted|paused|active|inactive|complete|completed|done|ok|success|failed|valid|invalid|empty|loading|readOnly|[A-Za-z_$][\w$]*(?:Count|Total|Bytes|Size|Length)|(?-i:(?:is|has|can|should|was)[A-Z][\w$]*)(?<!Label)(?<!Name|Text|Html)(?<!Title)(?<!Content|Message)(?<!String))\b)[A-Za-z_$][\w$]*['\"]\s*\](?!\s*(?:\?)?\.\s*length\b)|\b(?:innerHTML|outerHTML)\s*=\s*(?!(?:UI_ICONS|ICONS)\b)\b[A-Za-z_$][\w$]*(?:(?:\?\.)?\[[^\]\n]*\]|(?:\?\.)?\((?:[^()\n]|\([^)\n]*\))*\)|(?:\?)?\.[A-Za-z_$][\w$]*)*(?:\?)?\.(?!(?:length|count|total|size|index|offset|limit|page|width|height|duration|bytes|progress|percent|percentage|amount|num|number|score|rating|price|quantity|weight|speed|bitrate|enabled|disabled|checked|selected|visible|hidden|muted|paused|active|inactive|complete|completed|done|ok|success|failed|valid|invalid|empty|loading|readOnly|[A-Za-z_$][\w$]*(?:Count|Total|Bytes|Size|Length)|(?-i:(?:is|has|can|should|was)[A-Z][\w$]*)(?<!Label)(?<!Name|Text|Html)(?<!Title)(?<!Content|Message)(?<!String))\b)[A-Za-z_$][\w$]*\b(?!\s*\()(?!\s*(?:\?)?\.\s*length\b)(?!\s*\?)|\b(?:innerHTML|outerHTML)\s*=\s*(?!(?:UI_ICONS|ICONS)\b)\b[A-Za-z_$][\w$]*(?:(?:\?\.)?\[[^\]\n]*\]|(?:\?\.)?\((?:[^()\n]|\([^)\n]*\))*\)|(?:\?)?\.[A-Za-z_$][\w$]*)*(?:\?\.)?\[\s*['\"](?!(?:length|count|total|size|index|offset|limit|page|width|height|duration|bytes|progress|percent|percentage|amount|num|number|score|rating|price|quantity|weight|speed|bitrate|enabled|disabled|checked|selected|visible|hidden|muted|paused|active|inactive|complete|completed|done|ok|success|failed|valid|invalid|empty|loading|readOnly|[A-Za-z_$][\w$]*(?:Count|Total|Bytes|Size|Length)|(?-i:(?:is|has|can|should|was)[A-Z][\w$]*)(?<!Label)(?<!Name|Text|Html)(?<!Title)(?<!Content|Message)(?<!String))\b)[A-Za-z_$][\w$]*['\"]\s*\](?!\s*(?:\?)?\.\s*length\b)(?!\s*\?)",
        frozenset({"javascript", "html"}),
        multiline=True,
        range_chars=1200,
    ),
    Rule(
        "unsafe_blank_window",
        "error",
        "New browser window/tab opened without opener isolation",
        # Jendela argumen terbatas + sadar kurung (issue #1310): pola lama
        # `(?!.*noopener)` fail-open pada baris raksasa hasil minify
        # (noopener milik panggilan LAIN di baris yang sama menekan
        # temuan) dan false-positive pada panggilan sah yang dipecah
        # formatter. Kini: lookahead hanya memindai rentang argumen
        # panggilan ini sendiri (<=2000 char, satu tingkat sarang), lalu
        # pola wajib mencapai kurung tutup panggilan — panggilan yang
        # terpecah baris dinilai lintasan multi-baris. Batas 200 dulu
        # (issue #1717): window.open dengan URL >200 karakter tanpa
        # noopener lolos total — 2000 menutup URL panjang realistis
        # (pemakaian nyata di repo <200 karakter, semua ber-noopener).
        # Sarang kurung diakui naik ke DUA tingkat (issue #1780): URL
        # hasil panggilan bersarang wajar (buildUrl(getBase(x))) dulu
        # membuat pola gagal mencapai kurung tutup sehingga panggilan
        # tanpa noopener lolos; atom rentang kini mengakui kurung di
        # dalam kurung. Sarang 3+ tetap di luar jangkauan (dinyatakan
        # di self-test hanya sampai yang terbukti lolos).
        # noopener hanya dihitung di argumen fitur (issue #1813):
        # lookahead lama memindai SELURUH rentang panggilan, jadi kata
        # noopener di dalam URL argumen pertama ('https://x/noopener')
        # ikut menekan temuan. Perbaikan itu menyisakan dua lubang
        # (issue #1829): URL template literal bukan atom sehingga
        # noopener di dalamnya terbaca "telanjang", dan string yang
        # mengikuti koma PERTAMA (argumen target, mis.
        # window.open(url, 'noopener')) ikut diakui sebagai fitur.
        # Lookahead kini MENGURAI argumen: atom sadar kutip/template/
        # kurung dengan koma tingkat-atas sebagai pemisah struktural,
        # dan panggilan hanya dinilai aman bila string argumen KETIGA
        # (fitur) memuat noopener/noreferrer. Badan utama pola tak
        # berubah (jangkauan kurung #1717/#1780 dipertahankan persis).
        r"\bwindow\.open\s*\((?!(?:\((?:[^()]|\([^()]*\))*\)|'(?:[^'\\]|\\.)*'|\"(?:[^\"\\]|\\.)*\"|`(?:[^`\\]|\\.)*`|[^(),'\"`]){0,2000}?,\s*(?:\((?:[^()]|\([^()]*\))*\)|'(?:[^'\\]|\\.)*'|\"(?:[^\"\\]|\\.)*\"|`(?:[^`\\]|\\.)*`|[^(),'\"`]){0,2000}?,\s*(?:\((?:[^()]|\([^()]*\))*\)|'(?:[^'\\]|\\.)*'|\"(?:[^\"\\]|\\.)*\"|`(?:[^`\\]|\\.)*`|[^(),'\"`]){0,2000}?(?:'(?:[^'\\]|\\.)*(?:noopener|noreferrer)(?:[^'\\]|\\.)*'|\"(?:[^\"\\]|\\.)*(?:noopener|noreferrer)(?:[^\"\\]|\\.)*\"|`(?:[^`\\]|\\.)*(?:noopener|noreferrer)(?:[^`\\]|\\.)*`))(?:[^()]|\((?:[^()]|\([^()]*\))*\)){0,2000}\)",
        frozenset({"javascript", "html"}),
        multiline=True,
    ),
    Rule(
        "cleartext_base_config",
        "warning",
        "Android cleartext traffic is enabled globally",
        r'cleartextTrafficPermitted\s*=\s*["\']true["\']',
        frozenset({"xml"}),
    ),
    Rule(
        "uses_cleartext_traffic",
        "warning",
        "Android cleartext traffic is enabled in the manifest",
        # usesCleartextTraffic tak punya aturan (issue #2318):
        # cleartext menyala dari manifest lolos total. Bentuk
        # kutip tunggal/entity/newline dinilai lintasan XML.
        r'android:usesCleartextTraffic\s*=\s*["\']true["\']',
        frozenset({"xml"}),
    ),
    Rule(
        "kotlin_empty_catch",
        "warning",
        "Empty exception handler can hide runtime failures",
        r"\bcatch\s*\([^)]*\)\s*\{\s*\}",
        frozenset({"kotlin", "java"}),
        skip_in_strings=True,
        # Lintasan multi-baris menilai teks yang komentarnya sudah
        # diblanko (blank_literals), jadi badan berisi komentar saja
        # dan badan kosong multi-baris ikut terlihat (issue #509).
        multiline=True,
    ),
    Rule(
        "debug_stack_trace",
        "warning",
        "Raw stack trace printing bypasses application logging",
        r"\.printStackTrace\s*\(",
        frozenset({"kotlin", "java"}),
    ),
    Rule(
        "global_coroutine_scope",
        "warning",
        "Unstructured GlobalScope coroutine can outlive its owner",
        r"\bGlobalScope\b",
        frozenset({"kotlin"}),
    ),
    Rule(
        "non_null_assertion",
        "warning",
        "Non-null assertion can crash when platform/API data changes",
        r"!!(?![=])",
        frozenset({"kotlin"}),
        excluded_paths=frozenset({"app/src/test/"}),
    ),
    Rule(
        "maintenance_marker",
        "warning",
        "Unresolved maintenance marker",
        # Batas kiri (issue #1978): `\b` saja menuduh segmen
        # bertitik dan notasi escape — `xxx` di `hentaihaven.xxx`  # audit-ignore: maintenance_marker
        # (TLD, batas kata ada sesudah `.`) dan `xXX` di `\xXX`  # audit-ignore: maintenance_marker
        # (batas kata ada sesudah `\`). Lookbehind negatif
        # mengecualikan keduanya; penanda sungguhan selalu diawali
        # spasi/`/`/`#`/`*`/awal baris, bukan `.` atau `\` — jadi
        # `//TODO` tanpa spasi tetap menembak.  # audit-ignore: maintenance_marker
        # Kata Inggris biasa (issue #2101): HACK juga kata kerja/
        # benda biasa ("a hack", "a quick HACK") sehingga pola
        # lama menuduh prosa di tengah kalimat — tiga penanda
        # lain bukan kata Inggris biasa, jadi hanya HACK yang
        # dipersempit: ia menembak hanya sebagai label, yaitu
        # bentuk berkolon di mana saja, atau di awal baris
        # sesudah spasi/pembuka komentar (`//`, `#`, `/*`).
        # Batas yang disengaja: baris yang harfiah diawali kata
        # kerja "hack" dan bentuk berkolon di tengah kalimat
        # masih menembak — bentuk berkolon dibaca sebagai label,
        # dan kata kerja di awal baris tak dibedakan dari label
        # tanpa titik dua.
        r"(?<![.\\])(?:\b(?:TODO|FIXME|XXX)\b|(?:^[\s/*#]*HACK\b|HACK:))",  # audit-ignore: maintenance_marker
        frozenset({"text"}),
    ),    Rule(
        "header_comparison_case_sensitive",
        "warning",
        "HTTP header compared without ignoreCase (Accept-Ranges, Content-Type, etc.)",
        # Bentuk != dan terbalik sama peka hurufnya (issue #2658);
        # ===/!== dan argumen bersarang getHeaderField(name())
        # tetangganya (issue #2724).
        r"""getHeaderField\s*\((?:[^()]|\([^()]*\))*\)\s*(?:===|!==|==|!=)\s*"[^"]+"|"[^"]+"\s*(?:===|!==|==|!=)\s*[\w.]*getHeaderField\s*\((?:[^()]|\([^()]*\))*\)""" ,
        frozenset({"kotlin", "java"}),
    ),

    Rule(
        "unbounded_read_text",
        "warning",
        "Response/file body read without byte limit (OOM risk on bad server)",
        # readText(charset) dan readBytes() (issue #1717): pola lama
        # hanya kenal `.readText()` tanpa argumen — charset tak membatasi
        # byte, jadi kedua bentuk ini sama tak terbatasnya.
        # readLines + argumen terbungkus (issue #1782): readLines()
        # memuat SELURUH berkas sebagai daftar baris (sama tak
        # terbatasnya), dan argumen yang dibungkus formatter ke baris
        # berikut lolos dari [^)]* per baris — rentang argumen kini
        # dibungkus (?s:...) terbatas 200 karakter dan aturan ini ikut
        # lintasan multi-baris.
        # readAllBytes (issue #1984): InputStream.readAllBytes() dan
        # Files.readAllBytes(path) sama tak terbatasnya — keduanya
        # mengalokasi seluruh isi tanpa batas byte (OOM dari server
        # jahat). Ironisnya Files.readAllBytes sudah dikenal sebagai
        # sink oleh external_path_sink, tetapi baca tak terbatasnya
        # sendiri tidak ditandai. readNBytes(n) yang berbatas sengaja
        # TAK ditangkap (lihat self-test extra.kt baris 20).
        # Files.readString/readAllLines (issue #2659): sama-sama
        # memuat seluruh berkas tanpa batas byte.
        # Tetangga (issue #2724): static-import tanpa receiver,
        # Files.lines, argumen panjang >200, dan transferTo.
        r"(?:(?<![\w.])(?:readAllBytes|readString|readAllLines)\s*\(|\bFiles\.lines\s*\(|[.](?:readText|readBytes|readLines|readAllBytes|readString|readAllLines|transferTo)\s*\((?s:[^)]{0,2000})\))",
        frozenset({"kotlin", "java"}),
        excluded_paths=frozenset({"app/src/test/"}),
        multiline=True,
    ),
    Rule(
        "header_equals_case_sensitive",
        "warning",
        "HTTP header compared with equals() without ignoreCase",
                # Kurung tutup panggilan disebut eksplisit di tengah pola:
        # rentang multi-baris berhenti di kurung tak seimbang, jadi
        # tanpa ini .equals di baris berikut sesudah ')' tak tertangkap
        # (issue #345).
        # Bentuk terbalik "bytes".equals(getHeaderField(...))
        # sama peka hurufnya (issue #2724); equals(..., true)
        # ber-ignoreCase tetap bersih.
        "getHeaderField[(][^;\\n]*[)][^;\\n]*[.]equals[(]\\s*\"[^\"]*\"\\s*[)]|\"[^\"]*\"\\s*[.]equals[(][^;\\n]*getHeaderField[(][^;\\n]*[)]\\s*[)]",
        frozenset({"kotlin", "java"}),
        multiline=True,
    ),
    Rule(
        "file_scoped_catch_all",
        "warning",
        "Broad catch-all that swallows exceptions silently (no logging/throw)",
        r"""catch\s*\(_:\s*Exception\)\s*\{\s*\}""" ,
        frozenset({"kotlin"}),
        # Sama seperti kotlin_empty_catch: badan berkomentar-saja dan
        # multi-baris hanya terlihat lewat lintasan multi-baris atas
        # teks terblanko (issue #509).
        multiline=True,
    ),

]


EXTENSION_LANGUAGES = {
    ".kt": "kotlin",
    ".kts": "kotlin",
    ".java": "java",
    ".xml": "xml",
    ".html": "html",
    ".js": "javascript",
    ".py": "python",
    ".yml": "text",
    ".yaml": "text",
    ".md": "text",
    ".toml": "text",
    ".properties": "text",
    ".txt": "text",
    # Skrip shell dipetakan ke text (issue #551): tanpa ini berkas
    # .sh dibuang repository_files sebelum pemindaian apa pun,
    # sehingga aturan secret tak pernah menjangkaunya — padahal
    # skrip justru berkas yang paling mungkin memegang token.
    ".sh": "text",
    ".bash": "text",
    # Pembawa rahasia klasik lain (issue #847, kelas #551 yang sama):
    # tanpa pemetaan ini berkas .env/.json/.pem dibuang sebelum aturan
    # secret berjalan — padahal .env dan kunci privat justru tempat
    # rahasia paling lazim tersimpan.
    ".env": "text",
    ".json": "text",
    ".pem": "text",
    ".key": "text",
    ".ini": "text",
    ".cfg": "text",
    ".conf": "text",
    ".gradle": "text",
    # Format teks yang hadir di repo tetapi belum terdaftar (issue
    # #1106): .bat sejajar .sh (#551) sebagai skrip, .pro adalah
    # berkas aturan teks, .webmanifest adalah JSON.
    ".bat": "text",
    ".pro": "text",
    ".webmanifest": "text",
}

# Ekstensi biner yang dikenal (issue #1106): berkas-berkas ini memang
# bukan teks; hanya ekstensi DI LUAR daftar bahasa dan daftar ini
# yang diperlakukan sebagai teks oleh language_for di bawah.
KNOWN_BINARY_EXTENSIONS = {
    ".png", ".jpg", ".jpeg", ".gif", ".webp", ".avif", ".bmp", ".ico",
    ".jar", ".zip", ".apk", ".aab", ".so", ".dll", ".exe", ".class",
    ".woff", ".woff2", ".ttf", ".otf", ".eot",
    ".mp3", ".mp4", ".webm", ".mov", ".mkv", ".pdf",
}

EXCLUDED_PARTS = {
    ".git",
    ".gradle",
    ".idea",
    "build",
    "node_modules",
    "__pycache__",
}

EXCLUDED_FILES = {
    # Hasil minifier akan diperiksa sinkron oleh prepare_remote.py. Scan sumber
    # saja supaya suppression dan nomor baris tetap relevan untuk developer.
    Path("app/src/main/assets/remote.html"),
    Path("gradle/verification-metadata.xml"),
}

# Risiko yang disengaja dan sudah didokumentasikan. Ini bukan tempat menyembunyikan
# temuan baru; gunakan hanya untuk keputusan produk yang terlihat di komentar kode.
ACCEPTED_RISKS = {
    (
        "cleartext_base_config",
        "app/src/main/res/xml/network_security_config.xml",
    ): "Download manager perlu menerima URL HTTP dari pengguna.",
}


def language_for(path: Path) -> str | None:
    lang = EXTENSION_LANGUAGES.get(path.suffix.lower())
    if lang is not None:
        return lang
    # Berkas tanpa ekstensi (issue #847, menggeneralisasi #551 yang
    # hanya menjangkau .githooks/): perlakukan sebagai text agar
    # aturan secret menjangkaunya. Berkas biner/terlalu besar tidak
    # lolos diam — read_lines menolaknya dan scan_path mencatatnya
    # sebagai file_unscanned (mekanisme #344).
    if path.suffix == "":
        return "text"
    # Ekstensi tak terdaftar (issue #1106): dulu berkas semacam ini
    # dibuang repository_files TANPA jejak \u2014 tak dipindai dan tak
    # dicatat tak terpindai \u2014 jadi token di catatan.bak dkk lolos
    # diam-diam (kelas fail-open #551/#847, hanya lapisannya daftar
    # izin itu sendiri). Kini ekstensi biner yang dikenal memang
    # dilewati (memang bukan teks); sisanya diperlakukan teks seperti
    # berkas tanpa ekstensi: terbaca UTF-8 berarti terpindai aturan
    # secret, tak terbaca berarti file_unscanned (mekanisme #344).
    if path.suffix.lower() in KNOWN_BINARY_EXTENSIONS:
        return None
    return "text"


def looks_like_text(path: Path) -> bool:
    """True bila isi berkas terbaca sebagai teks UTF-8 polos (issue
    #1122). Dipakai untuk berkas berekstensi biner yang dikenal:
    ekstensi saja bukan bukti biner. Batas ukuran sama dengan
    read_lines (MAX_FILE_BYTES) — berkas yang lebih besar memang
    akan ditolak read_lines juga. Gagal baca = bukan teks (dilewati,
    sama seperti perilaku lama untuk biner)."""
    try:
        with path.open("rb") as handle:
            data = handle.read(MAX_FILE_BYTES + 1)
    except OSError:
        return False
    if len(data) > MAX_FILE_BYTES or b"\x00" in data:
        return False
    try:
        data.decode("utf-8")
    except UnicodeDecodeError:
        return False
    return True


def looks_like_text_prefix(path: Path) -> bool:
    """True bila AWAL berkas terbaca sebagai teks UTF-8 polos (issue
    #1125). Dipakai untuk berkas berekstensi biner yang terlalu besar
    bagi looks_like_text: awalan yang bersih menandakan berkas itu
    mungkin teks, jadi ia tidak boleh hilang senyap \u2014 pemilih tetap
    memasukkannya dan scan_path mencatatnya file_unscanned seperti
    berkas teks besar (prinsip #344). Decoder inkremental dipakai
    agar karakter multibyte yang terpotong di ujung awalan tidak
    dianggap galat."""
    try:
        with path.open("rb") as handle:
            data = handle.read(PREFIX_SNIFF_BYTES)
    except OSError:
        return False
    if b"\x00" in data:
        return False
    decoder = codecs.getincrementaldecoder("utf-8")()
    try:
        decoder.decode(data, final=False)
    except UnicodeDecodeError:
        return False
    return True


def repository_files(root: Path) -> list[Path]:
    return repository_files_with_skipped(root)[0]


def repository_files_with_skipped(
    root: Path,
) -> tuple[list[Path], list[tuple[Path, str]]]:
    """(terpilih, terlewat-dilaporkan) — issue #2275: folder
    build/node_modules di kedalaman mana pun dan symlink keluar
    root dulu dilewati senyap; kini keduanya dilaporkan pemanggil
    sebagai file_unscanned. Bagian cache/VCS (.git/.gradle/.idea/
    __pycache__) tetap senyap: isinya hasil generate, bukan sumber."""
    import subprocess

    if (root / ".git").exists():
        try:
            result = subprocess.run(
                # --cached + --others --exclude-standard: berkas terlacak
                # DAN belum terlacak sama-sama terpindai (#292). Tanpa
                # --cached, --others HANYA mendaftar berkas untracked
                # sehingga audit memindai 0 berkas terlacak di pohon bersih
                # dan lolos hampa (#302).
                ["git", "ls-files", "-z", "--cached", "--others",
                 "--exclude-standard"],
                cwd=root,
                check=True,
                capture_output=True,
            )
        except (subprocess.CalledProcessError, OSError) as exc:
            # .git ada tetapi ls-files gagal (checkout korup/setengah
            # tersalin, git hilang dari PATH): berhenti bernama
            # fail-closed (issue #723), jangan traceback mentah dan
            # jangan jatuh senyap ke rglob yang dasar pindainya beda —
            # kelas git_hidup verifikasi-path (#646/#661/#662).
            raise SystemExit(
                "ERROR: git ls-files gagal (" + type(exc).__name__ + ") — "
                "audit berhenti (fail-closed): perbaiki checkout .git "
                "atau ketersediaan git."
            ) from exc
        names = result.stdout.decode("utf-8", "surrogateescape").split("\0")
        candidates = [root / name for name in names if name]
    else:
        candidates = [path for path in root.rglob("*") if path.is_file()]

    selected: list[Path] = []
    skipped: list[tuple[Path, str]] = []
    for absolute in candidates:
        try:
            relative = absolute.resolve().relative_to(root.resolve())
        except (ValueError, FileNotFoundError):
            # Symlink keluar root / target hilang: laporkan dengan
            # nama leksikalnya, jangan hilang senyap (issue #2275).
            try:
                leksikal = absolute.relative_to(root)
            except ValueError:
                leksikal = Path(absolute.name)
            skipped.append((leksikal, "symlink target outside repository root"))
            continue
        if any(part in EXCLUDED_PARTS for part in relative.parts):
            if any(part in ("build", "node_modules") for part in relative.parts):
                skipped.append(
                    (relative, "inside excluded build/node_modules directory")
                )
            continue
        if relative in EXCLUDED_FILES:
            continue
        if language_for(relative) is None:
            # Ekstensi biner yang dikenal dilewati — TETAPI hanya
            # bila isinya sungguh biner (issue #1122): berkas teks
            # yang menyandang ekstensi biner (rename iseng atau
            # sengaja) dulu lolos total tanpa jejak. Isi yang
            # ter-decode UTF-8 utuh tanpa NUL adalah teks, apa pun
            # ekstensinya, dan tetap dipindai aturan secret.
            if looks_like_text(absolute):
                selected.append(absolute)
                continue
            # Berkas terlalu besar bagi uji isi penuh (issue #1125):
            # bila awalannya bersih seperti teks, berkas ini mungkin
            # teks besar yang menyandang ekstensi biner \u2014 jangan
            # hilang senyap. Tetap dipilih agar scan_path mencatatnya
            # file_unscanned (read_lines menolaknya karena ukuran),
            # persis perlakuan berkas teks besar (prinsip #344).
            # Biner besar sungguhan (awalan mengandung NUL / bukan
            # UTF-8) tetap dilewati seperti sebelumnya.
            try:
                oversize = absolute.stat().st_size > MAX_FILE_BYTES
            except OSError:
                oversize = False
            if oversize and looks_like_text_prefix(absolute):
                selected.append(absolute)
            continue
        selected.append(absolute)
    return (
        sorted(selected, key=lambda path: path.as_posix()),
        sorted(skipped, key=lambda item: item[0].as_posix()),
    )


def read_lines(path: Path) -> list[str] | None:
    try:
        if path.stat().st_size > MAX_FILE_BYTES:
            return None
        data = path.read_bytes()
        # Biner ber-NUL menyandang ekstensi teks (issue #2275):
        # NUL adalah UTF-8 sah sehingga dulu terbaca "teks" dan
        # aturan teks buta atas isinya tanpa jejak file_unscanned.
        if b"\x00" in data:
            return None
        return data.decode("utf-8").splitlines()
    except (OSError, UnicodeError):
        return None


def _in_string(line: str, pos: int) -> bool:
    # True bila posisi jatuh di dalam literal string "..." (hitung kutip
    # tak-escaped sebelumnya; ganjil = di dalam). Cukup untuk string
    # sebaris Kotlin/Java; triple-quote multi-baris tidak dilacak.
    in_str = False
    i = 0
    while i < pos:
        char = line[i]
        if char == "\\":
            i += 2
            continue
        if char == '"':
            in_str = not in_str
        i += 1
    return in_str


def _backtick_harus_diblanko(teks: str, i: int) -> bool:
    """True bila backtick di [i] membuka rentang yang isinya wajib
    diblanko (issue #2191).

    Hanya dipakai untuk Kotlin/Java: backtick di sana adalah
    pengenal ber-backtick, BUKAN template literal JS — isinya
    adalah nama pengenal dan wajib tetap terlihat, KECUALI dua
    bentuk yang namanya bukan nilai: (1) deklarasi — kata tepat
    sebelumnya adalah kata kunci deklarasi (`fun`/`val`/`var`/
    `const`/`class`/`interface`/`object`/`typealias`, mis. nama
    fungsi tes `` fun `token bocor di log`() `` — blanking di sana
    justru menghindar FP, probe 2095d); (2) pemanggilan fungsi
    bernama backtick — penutupnya langsung diikuti `(` (yang
    dibocorkan/dijalankan adalah hasil panggilannya, bukan
    namanya). Tanpa penutup di baris yang sama, bukan rentang
    yang bisa diblanko — biarkan terlihat (fail-closed). Untuk
    JavaScript/HTML fungsi ini tak dipakai: backtick di sana
    selalu template literal.
    """
    n = len(teks)
    tutup = teks.find("`", i + 1)
    if tutup < 0 or "\n" in teks[i + 1 : tutup]:
        return False
    if tutup + 1 < n and teks[tutup + 1] == "(":
        return True
    j = i - 1
    while j >= 0 and teks[j] in " \t":
        j -= 1
    akhir_kata = j + 1
    while j >= 0 and (teks[j].isalnum() or teks[j] == "_"):
        j -= 1
    kata = teks[j + 1 : akhir_kata]
    return kata in {
        "fun",
        "val",
        "var",
        "const",
        "class",
        "interface",
        "object",
        "typealias",
    }


def blank_literals(text: str, bahasa: str = "") -> str:
    """Salinan teks dengan ISI literal string/char diblanko jadi spasi.

    Panjang dan posisi newline dipertahankan persis 1:1, jadi offset dan
    nomor baris hasil pemindaian pada salinan ini valid juga untuk teks
    asli. Kurung dan titik-koma di dalam string tidak lagi bisa memutus
    atau memanjangkan rentang multi-baris (issue #254). Ekspresi template
    Kotlin `${...}` dan `$nama` di dalam string adalah KODE — disalin apa
    adanya (literal bersarang di dalamnya ikut diblanko rekursif); string
    mentah triple-quote tidak punya escape tetapi templatenya tetap aktif.
    Template literal JS backtick diperlakukan sama (issue #1828): isi
    diblanko, interpolasi `${...}` tetap kode.
    Backtick Kotlin/Java (issue #2191): backtick di sana BUKAN
    template literal melainkan pengenal ber-backtick — isinya tetap
    terlihat sebagai kode, kecuali deklarasi (nama fungsi tes) dan
    pemanggilan fungsi bernama backtick (lihat
    _backtick_harus_diblanko). Tanpa parameter bahasa, perilaku lama
    dipertahankan (backtick selalu template literal).
    Literal char hanya diakui bila bentuknya sah (maks 8 char: '\\uXXXX');
    apostrof liar di luar literal dibiarkan sebagai char biasa.
    Komentar baris dan blok (blok Kotlin bisa bersarang) ikut diblanko
    (issue #271): tanpa itu tanda petik tiga di dalam komentar dianggap
    membuka string mentah dan sisa berkas sesudahnya lolos dari
    pemindaian multi-baris.
    """
    out = list(text)
    n = len(text)

    def blank(i: int, j: int) -> None:
        for k in range(i, j):
            if out[k] != "\n":
                out[k] = " "

    def char_literal_end(i: int) -> int | None:
        j = i + 1
        if j >= n:
            return None
        if text[j] == "\\":
            if j + 1 < n and text[j + 1] == "u":
                if (
                    j + 6 < n
                    and all(c in "0123456789abcdefABCDEF" for c in text[j + 2 : j + 6])
                    and text[j + 6] == "'"
                ):
                    return j + 7
                return None
            if j + 2 < n and text[j + 2] == "'":
                return j + 3
            return None
        if text[j] in "'\n":
            return None
        if j + 1 < n and text[j + 1] == "'":
            return j + 2
        return None

    def scan_template_literal(i: int, kedalaman: int = 0) -> int:
        # i di '`' pembuka template literal JS: isi diblanko seperti
        # string biasa, tetapi interpolasi ${...} adalah KODE dan tetap
        # disalin lewat scan_template (issue #1828). Tanpa ini ';' atau
        # '(' di dalam template (mis. `<b>;</b>`) tetap terlihat oleh
        # pemindai rentang dan memutus pernyataan innerHTML, sehingga
        # sumber XSS sesudah template lolos. Escape \x diblanko
        # berpasangan agar \` tidak dianggap penutup.
        i += 1
        while i < n:
            char = text[i]
            if char == "`":
                return i + 1
            if char == "\\":
                blank(i, min(i + 2, n))
                i += 2
                continue
            if char == "$" and i + 1 < n and text[i + 1] == "{":
                i = scan_template(i + 2, kedalaman)
                continue
            blank(i, i + 1)
            i += 1
        return i

    def scan_template(i: int, kedalaman: int = 0) -> int:
        # i tepat sesudah '${': ekspresi kode disalin apa adanya sampai '}'
        # penyeimbang; literal di dalamnya diblanko lewat scan_literal.
        # Komentar di dalam ekspresi template WAJIB ikut dikenali
        # (#329): tanpa itu, """ di dalam komentar blok dianggap
        # membuka string mentah (sisa berkas diblanko) dan '}' di
        # dalam komentar baris menutup template lebih awal — dua-duanya
        # membuat bocoran multi-baris sesudahnya lolos. Meniru
        # skip_template verifikasi-path yang sudah sadar komentar.
        depth = 1
        while i < n and depth:
            char = text[i]
            if text.startswith("//", i):
                i = scan_line_comment(i)
            elif text.startswith("/*", i):
                i = scan_block_comment(i)
            elif char == "{":
                depth += 1
                i += 1
            elif char == "}":
                depth -= 1
                i += 1
            elif char in "\"'`":
                i = scan_literal(i, kedalaman + 1)
            else:
                i += 1
        return i

    def scan_string_body(i: int, raw: bool, kedalaman: int = 0) -> int:
        # i tepat sesudah pembuka string; blanko isi sampai penutup.
        while i < n:
            char = text[i]
            if raw and text.startswith('"""', i):
                return i + 3
            if not raw:
                if char == '"':
                    return i + 1
                if char == "\n":
                    return i
                if char == "\\":
                    blank(i, min(i + 2, n))
                    i += 2
                    continue
            if char == "$" and i + 1 < n and text[i + 1] == "{":
                i = scan_template(i + 2, kedalaman)
                continue
            if char == "$" and i + 1 < n and (text[i + 1].isalpha() or text[i + 1] == "_"):
                # Template sederhana $nama: referensi variabel = kode.
                j = i + 1
                while j < n and (text[j].isalnum() or text[j] == "_"):
                    j += 1
                i = j
                continue
            blank(i, i + 1)
            i += 1
        return i

    def scan_literal(i: int, kedalaman: int = 0) -> int:
        if kedalaman > 60:
            # Batas kedalaman (issue #2320): template bersarang
            # ratusan tingkat membuat rekursi RecursionError.
            # Lewati literal ini iteratif dengan tumpukan eksplisit
            # sambil memblanko isinya — tanpa rekursi, offset 1:1.
            tumpuk: list[str] = [text[i]]
            j = i + 1
            while j < n and tumpuk:
                atas = tumpuk[-1]
                if atas in "\"'`":
                    if text[j] == "\\" and atas != "`":
                        blank(j, min(j + 2, n))
                        j += 2
                        continue
                    if text.startswith("${", j):
                        blank(j, j + 2)
                        tumpuk.append("{")
                        j += 2
                        continue
                    if text[j] == atas:
                        tumpuk.pop()
                    blank(j, j + 1)
                    j += 1
                else:  # kode di dalam ${...}
                    if text[j] in "\"'`":
                        tumpuk.append(text[j])
                        blank(j, j + 1)
                    elif text[j] == "{":
                        tumpuk.append("{")
                        blank(j, j + 1)
                    elif text[j] == "}":
                        tumpuk.pop()
                        blank(j, j + 1)
                    j += 1
            return j
        if text[i] == "`":
            if bahasa in ("kotlin", "java") and not _backtick_harus_diblanko(
                text, i
            ):
                # Pengenal ber-backtick Kotlin (issue #2191): bukan
                # template literal — biarkan backtick + isinya
                # terlihat sebagai kode; loop utama melanjutkan dari
                # isi dan menemui backtick penutup yang sama
                # aturannya.
                return i + 1
            return scan_template_literal(i, kedalaman)
        if text[i] == "'":
            end = char_literal_end(i)
            if end is None:
                return i + 1
            blank(i + 1, end - 1)
            return end
        if text.startswith('"""', i):
            return scan_string_body(i + 3, True, kedalaman)
        return scan_string_body(i + 1, raw=False, kedalaman=kedalaman)

    def scan_line_comment(i: int) -> int:
        # i di '//' pertama: blanko sampai sebelum newline.
        j = text.find("\n", i)
        end = n if j < 0 else j
        blank(i, end)
        return end

    def scan_block_comment(i: int) -> int:
        # i di '/*' pertama: komentar blok Kotlin bisa bersarang.
        depth = 1
        j = i + 2
        while j < n and depth:
            if text.startswith("/*", j):
                depth += 1
                j += 2
            elif text.startswith("*/", j):
                depth -= 1
                j += 2
            else:
                j += 1
        blank(i, j)
        return j

    i = 0
    while i < n:
        if text[i] in "\"'`":
            i = scan_literal(i)
        elif text.startswith("//", i):
            i = scan_line_comment(i)
        elif text.startswith("/*", i):
            i = scan_block_comment(i)
        else:
            i += 1
    return "".join(out)


def _marker_dalam_komentar(line: str, awal: int) -> bool:
    """True bila posisi [awal] berada di dalam komentar baris ini
    (issue #2274): penanda audit-ignore di dalam literal string
    (mis. secret yang memuat teks penanda) tak boleh menekan
    temuan nyata. Pembuka komentar dicari sadar-string: `//`,
    `/*`, `<!--`, atau `#` di luar string sebelum penanda; baris
    lanjutan komentar blok (` * audit-ignore: ...`) juga sah."""
    if line.lstrip().startswith("*"):
        return True
    kutip = None
    i = 0
    while i < awal:
        ch = line[i]
        if kutip is not None:
            if ch == "\\":
                i += 2
                continue
            if ch == kutip:
                kutip = None
            i += 1
            continue
        if ch in "\"'`":
            kutip = ch
            i += 1
            continue
        if line.startswith(("//", "/*", "<!--"), i) or (
            ch == "#"
            and not (
                i + 1 < len(line)
                and (line[i + 1].isalnum() or line[i + 1] in "_$")
                and not line.startswith("#audit-ignore", i)
            )
        ):
            return True
        i += 1
    return False


def _next_ignore_match(line: str):
    """Cocok audit-ignore-next yang sah (di dalam komentar saja,
    issue #2274), atau None."""
    for match in NEXT_IGNORE_RE.finditer(line):
        if _marker_dalam_komentar(line, match.start()):
            return match
    return None


def ignored_on_line(line: str, rule_id: str) -> bool:
    # HANYA baris ini (issue #449): memindai baris sebelumnya juga
    # memberi penanda polos kekuatan penanda -next yang tidak
    # terdokumentasi — penanda sebaris diam-diam ikut memutihkan
    # aturan yang sama pada baris tepat sesudahnya. Jalur baris
    # sebelum adalah wewenang NEXT_IGNORE_RE di pemanggil.
    # Penanda wajib di dalam komentar (issue #2274).
    for match in IGNORE_RE.finditer(line):
        if not _marker_dalam_komentar(line, match.start()):
            continue
        markers = [part.strip() for part in match.group(1).split(",")]
        if rule_id in markers:
            return True
    return False


def _pola_rentang_bersarang(kedalaman: int, batas: int = 300) -> str:
    """Pola rentang panggilan bersarang sampai [kedalaman] tingkat.

    Dibangun berjenjang: pasangan tingkat k hanya merujuk alternatif
    tingkat di bawahnya, sehingga alternatif tetap terpisah tegas
    menurut karakter pertama (kurung buka vs bukan kurung) dan
    backtracking tetap linear. Menggantikan pola tulis-tangan yang
    berhenti di sarang tiga (#272 menaikkan satu tingkat, bukan
    menutup kelasnya — sarang 4/5 lolos, issue #313).
    Tingkat terluar juga SADAR KUTIP (issue #1806): segmen berkutip
    utuh ('...' / "...", sadar escape) adalah atom sendiri, sehingga
    ';' milik entitas HTML di dalam string JS kutip-tunggal (mis.
    '&nbsp;') tidak memutus rentang — blank_literals tidak membblanko
    string kutip-tunggal JS (di Kotlin/Java bentuk itu literal char),
    jadi tanpa atom ini rantai `innerHTML = '<b>&nbsp;</b>' + it.name`
    tak pernah dinilai utuh. Atom template literal backtick (issue
    #1828) menutup kelas yang sama untuk JS modern: `...` utuh
    (termasuk interpolasi ${...} di dalamnya) adalah satu atom,
    sehingga ';' di dalam template tak memutus rentang pada teks yang
    belum diblanko. Alternatif tetap terpisah tegas menurut
    karakter pertama (kurung buka / kutip / backtick / lainnya).
    [batas] = panjang rentang maksimum; 300 bawaan, aturan dengan
    pernyataan panjang (dom_xss_source, #1708) menaikkannya sendiri.
    """
    alternatif = [r"[^()]"]
    pasangan = ""
    for _ in range(kedalaman):
        pasangan = r"\((?:" + "|".join(alternatif) + r")*\)"
        alternatif.append(pasangan)
    return (
        r"(?:" + pasangan
        + r"|'(?:[^'\\]|\\.)*'"
        + r'|"(?:[^"\\]|\\.)*"'
        + r"|`(?:[^`\\]|\\.)*`"
        + r"|[^();'\"]){0," + str(batas) + r"}"
    )


# Pola aturan dikompilasi SEKALI per bahasa per proses (issue #1315):
# scan_text dipanggil per berkas dan sebelumnya mengompilasi ulang
# seluruh aturan (termasuk pola multi-baris) untuk tiap berkas.
# Filter excluded_paths tetap per berkas (cek awalan murah).
_compiled_by_language: dict = {}


def _compiled_for(language: str) -> list:
    got = _compiled_by_language.get(language)
    if got is None:
        got = []
        for rule in RULES:
            if language in rule.languages or "text" in rule.languages:
                pattern = re.compile(rule.pattern, rule.flags)
                long_pattern = None
                if rule.multiline:
                    long_pattern = re.compile(
                        rule.pattern.replace(
                            "[^;\\n]*",
                            _pola_rentang_bersarang(10, rule.range_chars),
                        ),
                        rule.flags,
                    )
                got.append((rule, pattern, long_pattern))
        _compiled_by_language[language] = got
    return got


# Temuan yang ditekan suppression, dicatat saat pemindaian (issue
# #1714): dulu suppression tak pernah dilaporkan — `AUDIT SUMMARY`
# hanya menghitung temuan yang lolos, jadi daftar `audit-ignore`
# yang membengkak tak terlihat di CI. Entri di sini HANYA temuan yang
# polanya benar-benar cocok lalu ditekan (marker yatim yang tak
# menekan apa pun tidak dihitung). Di-reset tiap scan_path; kunci
# _SUPPRESSED_KEYS mencegah satu temuan terhitung dua kali bila
# lintasan per baris dan multi-baris sama-sama menekannya.
SUPPRESSED: list[dict[str, object]] = []
_SUPPRESSED_KEYS: set[tuple[str, int, str]] = set()


# Redaksi excerpt (issue #2276): kutipan baris temuan secret dulu
# dicetak utuh ke log/JSON CI — gerbang yang menemukan secret
# justru menyebarkannya. Untuk aturan secret, isi string berkutip
# dan token panjang disamarkan; aturan lain hanya pola awalan
# secret yang dikenal.
# Charset token mencakup pemecah yang lazim di secret modern
# (! ~ : @ # % ^ * ?) — tanpa itu secret terbelah menjadi
# potongan di bawah ambang dan tercetak utuh (issue #2719).
_EXCERPT_TOKEN_RE = re.compile(r"[A-Za-z0-9_\-./+=!~:@#%^*?]{12,}")
# Userinfo URL dan nilai sesudah kata kunci kredensial, berapa pun
# panjangnya (issue #2719): secret pendek pada baris aturan
# non-secret (password hunter2) tak boleh tercetak hanya karena
# di bawah ambang token panjang.
_EXCERPT_USERINFO_RE = re.compile(
    r"(\b[A-Za-z][A-Za-z0-9+.-]*://)[^/@\s:]+(?::[^/@\s]*)?@")
# Kunci berkuotip JSON/JS ("password": ...), elemen XML
# (<password>...), dan operator majemuk (=>, ->, ===) adalah
# bentuk tetangga paling lazim (issue #2851): kuotip penutup atau
# > sesudah identifier dan rantai operatornya wajib ditelan
# sebagai pemisah, bukan disamarkan sebagai nilai.
_EXCERPT_KATA_KUNCI_RE = re.compile(
    r"([A-Za-z][A-Za-z0-9_@$!-]*[A-Za-z0-9_@$]|[A-Za-z])"
    r"([\"'`]?\s*(?:=>|->|===|==|:=|[:=]>?|>|\||\(|\[)"
    r"\s*[,;]*\s*|[\"'`]?\s+-\s+|[\"'`]?\s+)"
    r"(\"[^\"]*\"|'[^']*'|[^\s,;)\]}<]+)")
# Segmen identifier kredensial (issue #2790): kata kunci sebagai
# ekor/awalan identifier majemuk adalah bentuk paling lazim di kode
# nyata (keystore_password, client_secret, storePassword) dan
# batas kata \b lama tak pernah cocok di sana. Yang dinilai segmen
# identifier (pisah _/- dan camelCase), bukan substring: monkey,
# keyboard, tokenizer, secretary bukan kredensial.
_EXCERPT_SEGMEN_KREDENSIAL = {
    "password", "passwd", "passphrase", "pass", "pwd", "secret",
    "token", "credential", "credentials", "authorization",
    "bearer", "auth", "keystore", "key", "pin",
    # Segmen tetangga (issue #2851): bentuk env Gradle keystore
    # (storepass/keypass), kode sekali pakai, benih dompet,
    # tanda tangan, sesi/cookie, dan skema Authorization telanjang
    # tanpa nama headernya (Basic/Digest <token>).
    "storepass", "keypass", "passcode", "otp", "seed",
    "mnemonic", "signature", "sig", "jwt", "session", "cookie",
    "basic", "digest", "dsn",
}
# Identifier gabungan lowercase tanpa pemisah/camelCase (issue
# #2923): clientsecret/masterkey/bearertoken/sessionid adalah
# bentuk env/config yang sama lazimnya dengan client_secret,
# tetapi segmennya menyatu sehingga penilaian segmen tak pernah
# cocok. Gabungan dinilai kredensial bila bisa dibelah menjadi
# segmen kredensial + kata penjelas yang dikenal (atau sebaliknya)
# — bukan substring bebas, jadi monkey/keyboard/tokenizer/
# secretary/passage/author tetap bukan kredensial.
_EXCERPT_PENJELAS_GABUNGAN = {
    "api", "access", "private", "public", "client", "webhook",
    "master", "encryption", "signing", "bearer", "refresh",
    "store", "ht", "connection", "user", "database", "db",
    "oauth", "ssh", "gpg", "pgp", "tls", "ssl", "csrf", "xsrf",
    "app", "service", "account", "admin", "root", "system",
    "server", "shared", "symmetric", "asymmetric", "hmac",
    "aes", "rsa", "id", "string", "value", "hash", "code",
    "data", "info", "file", "path", "my", "wifi", "login",
    "default", "old", "new", "vault", "email", "mail", "hotspot",
    "home", "work", "prod", "production", "dev", "test", "backup",
    "primary", "secondary", "current", "previous", "temp",
    "temporary", "one", "time", "reset", "recovery", "security",
    "secure", "guest", "device", "network",
}
# Gabungan kata lazim bukan kredensial walau memuat potongan kata
# kunci (issue #2943): segmentasi DP tak boleh membacanya sebagai
# segmen kredensial + potongan tak dikenal.
_EXCERPT_GABUNGAN_BUKAN = {
    "secretary", "secretaries", "tokenizer", "tokenizers",
    "tokenize", "tokenized", "monkey", "monkeys", "donkey",
    "keyboard", "keyboards", "keynote", "passage", "passages",
    "author", "authors", "compass", "bypass", "seeded", "signal",
    "design", "sessions", "authored", "authority",
}
# Gabungan utuh yang membawa kredensial walau belahannya tak
# memuat segmen kredensial (connection string memuat password).
_EXCERPT_GABUNGAN_KREDENSIAL = {"connectionstring"}


def _identifier_kredensial_polos(nama: str) -> bool:
    # Saring cepat substring: identifier tanpa potongan kata kunci
    # mana pun tak mungkin ber-segmen kredensial (baris minified
    # panjang memuat ribuan identifier bukan kredensial).
    rendah_nama = nama.lower()
    if re.sub(r"[^a-z0-9]", "", rendah_nama).rstrip(
            "0123456789") in _EXCERPT_GABUNGAN_KREDENSIAL:
        return True
    if not any(kata in rendah_nama
               for kata in _EXCERPT_SEGMEN_KREDENSIAL):
        return False
    segmen = []
    for bagian in re.split(r"[_-]+", nama):
        segmen += re.findall(
            r"[A-Z]+(?![a-z])|[A-Z][a-z0-9]*|[a-z0-9]+", bagian)
    rendah = [s.lower().rstrip("0123456789") for s in segmen]
    if any(s in _EXCERPT_SEGMEN_KREDENSIAL for s in rendah):
        return True
    gabungan = "".join(rendah)
    if gabungan in _EXCERPT_GABUNGAN_KREDENSIAL:
        return True
    if gabungan in _EXCERPT_GABUNGAN_BUKAN:
        return False
    # Belah gabungan lowercase (issue #2923, diperluas #2943):
    # segmentasi DP atas kosakata penjelas+kredensial sehingga
    # gabungan tiga bagian (myclientsecret, apisecretkey,
    # clientsecretvalue) ikut terbaca. Satu potongan tak dikenal
    # ditoleransi hanya bila ada segmen kredensial panjang (>=5)
    # -- wifipassword/vaultpassword tertangkap, monkey/keyboard/
    # passage/author (segmen pendek) tidak. Potongan tak dikenal
    # satu huruf ikut ditoleransi (issue #3017): xpassword/
    # passwordx/apassword/mypasswordx adalah identifier
    # kredensial berimbuhan satu huruf, bukan kata jinak.
    # DP linear (issue #3018): keadaan (pos, tak_dikenal,
    # kred_panjang, ada_kred) paling banyak 8 per posisi dan tiap
    # keadaan diproses sekali; kosakata diindeks huruf pertama;
    # lompatan potongan tak dikenal menjangkau sufiks posisi
    # sehingga total penambahannya linear per kombinasi bendera.
    # Versi lama mengulang seluruh keadaan tiap langkah dan
    # mengiterasi semua akhir potongan tak dikenal per keadaan:
    # kuadratik, identifier 1203 char memakan 4 detik excerpt.
    dari_huruf = {}
    for kata in (_EXCERPT_PENJELAS_GABUNGAN
                 | _EXCERPT_SEGMEN_KREDENSIAL):
        dari_huruf.setdefault(kata[0], []).append(kata)
    n_gab = len(gabungan)
    terlihat = {(0, False, False, False)}
    antre = [(0, False, False, False)]
    # Akhir terkecil yang sudah ditambahkan lewat lompatan tak
    # dikenal per (kred_panjang, ada_kred): lompatan dari pos
    # menjangkau semua akhir > pos, gabungannya sufiks.
    jangkau = {}
    while antre:
        pos, tak_dikenal, kred_panjang, ada_kred = antre.pop()
        if pos == n_gab:
            if ada_kred and (kred_panjang or not tak_dikenal):
                return True
            continue
        for kata in dari_huruf.get(gabungan[pos], ()):
            if gabungan.startswith(kata, pos):
                keadaan_baru = (
                    pos + len(kata), tak_dikenal,
                    kred_panjang or (
                        kata in _EXCERPT_SEGMEN_KREDENSIAL
                        and len(kata) >= 5),
                    ada_kred or kata in _EXCERPT_SEGMEN_KREDENSIAL)
                if keadaan_baru not in terlihat:
                    terlihat.add(keadaan_baru)
                    antre.append(keadaan_baru)
        if not tak_dikenal:
            kunci = (kred_panjang, ada_kred)
            batas = jangkau.get(kunci, n_gab + 1)
            for akhir in range(pos + 1, min(batas, n_gab + 1)):
                keadaan_baru = (akhir, True, kred_panjang, ada_kred)
                if keadaan_baru not in terlihat:
                    terlihat.add(keadaan_baru)
                    antre.append(keadaan_baru)
            if pos + 1 < batas:
                jangkau[kunci] = pos + 1
    return False


_LEET_ID = str.maketrans({
    "0": "o", "1": "i", "3": "e", "4": "a", "5": "s", "7": "t",
    "8": "b", "@": "a", "$": "s", "!": "i",
})


def _identifier_kredensial(nama: str) -> bool:
    """Identifier kredensial termasuk ejaan leetspeak (issue
    #3073): passw0rd/p4ssword/s3cret/t0ken/p@ssword adalah
    identifier yang sama dengan substitusi digit/simbol di
    tengah kata. Substitusi hanya di antara karakter kata agar
    akhiran angka versi (pass123) tak berubah makna; bentuk
    polos tetap dinilai apa adanya."""
    if _identifier_kredensial_polos(nama):
        return True
    ternormalisasi = re.sub(
        r"(?<=[A-Za-z0-9_@$!-])[0134578@$!](?=[A-Za-z0-9_@$!-])",
        lambda m: m.group(0).translate(_LEET_ID), nama)
    return ternormalisasi != nama and _identifier_kredensial_polos(
        ternormalisasi)


def _redaksi_kata_kunci(kutipan: str) -> str:
    """Samarkan nilai sesudah identifier kredensial (issue #2790).

    Pemindai manual, bukan satu re.sub: kecocokan non-kredensial
    tak boleh menelan kata kunci sesudahnya sebagai nilainya, dan
    bentuk Authorization Bearer <token> tanpa titik dua serta
    password is <nilai> wajib menyamarkan token terakhirnya,
    bukan kata skema/kopulanya."""
    hasil = []
    terakhir = 0
    pos = 0
    while True:
        cocok = _EXCERPT_KATA_KUNCI_RE.search(kutipan, pos)
        if not cocok:
            break
        if not _identifier_kredensial(cocok.group(1)):
            # Lewati identifier ini saja (bukan satu huruf: sufiks
            # monkey akan terbaca sebagai identifier key), tetapi
            # nilainya tetap dinilai ulang sebagai identifier
            # berikutnya (the password hunter2).
            pos = cocok.start() + len(cocok.group(1))
            continue
        awal_rahasia, akhir_rahasia = cocok.span(3)
        nilai = cocok.group(3).strip("\"'").lower()
        kopula = nilai in ("is", "adalah", "equals", "equal")
        # Skema/kopula bukan rahasianya: token sesudahnya yang
        # disamarkan, skemanya tetap terbaca untuk diagnostik.
        if nilai in ("bearer", "basic", "digest", "token",
                     "is", "adalah", "equals", "equal"):
            lanjut = re.match(
                r"\s+(\"[^\"]*\"|'[^']*'|[^\s,;)\]}]+)",
                kutipan[akhir_rahasia:])
            if lanjut:
                awal_rahasia = akhir_rahasia + lanjut.start(1)
                akhir_rahasia = akhir_rahasia + lanjut.end(1)
        # Nilai multi-kata (issue #2923, diperluas #2943): secret
        # apa pun bisa rangkaian kata (password = alpha bravo) dan
        # kata sesudah nilai berkutip pun bisa sisa passphrase
        # (password is "correct horse" battery). Kata berikutnya
        # ikut disamarkan sampai pemisah struktural; kelebihan
        # samaran sisa baris diterima (excerpt diagnostik).
        while True:
            # Pemisah koma/titik koma ikut dilintasi, termasuk
            # ganda (issue #3017/#3073): password = alpha,,bravo
            # adalah passphrase yang sama, sisa sesudah koma
            # tak boleh tercetak.
            lanjut = re.match(
                r"(?:\s*[,;]+\s*|\s+)(\"[^\"]*\"|'[^']*'"
                r"|[^\s,;)\]}<]+)",
                kutipan[akhir_rahasia:])
            if not lanjut:
                break
            akhir_rahasia += lanjut.end()
        hasil.append(kutipan[terakhir:awal_rahasia])
        hasil.append("<redacted>")
        terakhir = akhir_rahasia
        pos = akhir_rahasia
    hasil.append(kutipan[terakhir:])
    return "".join(hasil)
_EXCERPT_KUTIP_RE = re.compile(r"([\x22'`])(?:[^\x22'`\\]|\\.)*\1")
_EXCERPT_PREFIX_RE = re.compile(
    r"\b(?:ghp|gho|ghu|ghs|ghr|github_pat|sk|rk|AKIA|ASIA|AIza|xox[baprse]"
    r"|npm|glpat|whsec)[-_][A-Za-z0-9_\-./+=]+"
    r"|\b\d{5,}:[A-Za-z0-9_-]{20,}"
)


def _excerpt_aman(text: str, rule_id: str) -> str:
    kutipan = text.strip()
    if rule_id.startswith("secret_") or "password" in rule_id or "credential" in rule_id:
        kutipan = _EXCERPT_KUTIP_RE.sub('"<redacted>"', kutipan)
    # Token panjang disamarkan untuk SEMUA aturan (issue #2653):
    # baris yang menembak aturan non-secret bisa sekaligus memuat
    # JWT/token modern yang tak dikenal daftar awalan lama, dan
    # excerpt-nya tak boleh mencetaknya utuh ke log CI.
    kutipan = re.sub(
        r"(?i)(\bauthorization\b\s*[:=]\s*"
        r"(?:bearer|basic|digest|token)\s+)\S+",
        r"\1<redacted>", kutipan)
    kutipan = _EXCERPT_USERINFO_RE.sub(r"\1<redacted>@", kutipan)
    kutipan = _redaksi_kata_kunci(kutipan)
    kutipan = _EXCERPT_PREFIX_RE.sub("<redacted>", kutipan)
    kutipan = _EXCERPT_TOKEN_RE.sub("<redacted>", kutipan)
    if len(kutipan) > 180:
        kutipan = kutipan[:177] + "..."
    return kutipan

def _catat_suppressed(path_posix: str, line: int, rule: Rule, via: str, excerpt: str) -> None:
    key = (path_posix, line, rule.rule_id)
    if key in _SUPPRESSED_KEYS:
        return
    _SUPPRESSED_KEYS.add(key)
    text = _excerpt_aman(excerpt, rule.rule_id)
    SUPPRESSED.append(
        {
            "path": path_posix,
            "line": line,
            "rule_id": rule.rule_id,
            "severity": rule.severity,
            "title": rule.title,
            "suppressed_by": via,
            "excerpt": text,
        }
    )


# Fungsi subprocess yang menerima argumen `shell` (issue #2019):
# `run`/`Popen`/`call`/`check_call`/`check_output` semuanya
# meneruskan shell=True ke eksekusi shell. `getoutput`/
# `getstatusoutput` sengaja TAK masuk daftar: keduanya selalu
# memakai shell di dalamnya tanpa argumen shell, jadi itu aturan
# terpisah, bukan bentuk buta dari aturan ini.
_SHELL_FUNCS = frozenset({"run", "Popen", "call", "check_call", "check_output"})
# getoutput/getstatusoutput selalu lewat shell tanpa argumen
# shell= (issue #2654): alias/impor langsungnya wajib ditandai
# apa adanya, bukan hanya bentuk subprocess.<nama>.
_SHELL_SELALU_FUNCS = frozenset({"getoutput", "getstatusoutput"})

# Nilai truthy argumen `shell=` — fragmen yang sama dengan cabang
# `shell=` aturan shell_true di atas (True, bilangan bukan-nol
# berprefiks/bertanda/bergaris-bawah, string non-kosong,
# pengenal/rantai atribut kecuali False/None). Kurung pengelompok
# (issue #2214): `shell=(True)` ikut dikenali seperti di pola
# aturan — `(?:\(\s*)*` sesudah `=`. Dipakai lintasan
# alias di bawah atas teks terblanko: isi string sudah jadi spasi,
# jadi string non-kosong tetap cocok dan `''` tetap gagal cocok.
_SHELL_TRUTHY = (
    r"(?:True\b|[+-]?(?:0[xX][0-9a-fA-F_]*[1-9a-fA-F][0-9a-fA-F_]*"
    r"|0[oO][0-7_]*[1-7][0-7_]*|0[bB][01_]*1[01_]*|[1-9][\d_]*)\b"
    r"|\"(?:[^\"\\]|\\.)+\"|'(?:[^'\\]|\\.)+'"
    r"|(?!(?:False|None)\b)[A-Za-z_][A-Za-z0-9_]*(?:\.[A-Za-z_][A-Za-z0-9_]*)*\b)"
)
_SHELL_ARG_RE = re.compile(r"\bshell\s*=\s*(?:\(\s*)*" + _SHELL_TRUTHY)
_SHELL_UNPACK_RE = re.compile(r"\*\*\s*(?:[A-Za-z_]|{)")

# Cabang ProcessBuilder aturan shell_true, dipakai lintasan khusus
# atas teks asli di scan_text (issue #2072, residu #2048): pola ini
# adalah cabang yang sama dengan yang tertulis di aturan — awalan
# `ProcessBuilder(`, pembungkus listOf/arrayOf/mutableListOf
# opsional, lalu literal `"sh"`/`"bash"`. `\s` mencakup newline,
# jadi bentuk terbungkus ke baris berikut ikut cocok — justru yang
# tak bisa dilakukan lintasan per baris maupun lintasan multi-baris
# (yang terakhir berjalan atas teks terblanko, tempat isi string
# sudah jadi spasi).
_PROCESS_BUILDER_SH_RE = re.compile(
    r"""\bProcessBuilder\s*\(\s*(?:\(\s*)*(?:(?:listOf|arrayOf|mutableListOf)\s*\(\s*(?:\(\s*)*)?"(?:/(?:[^"/]+/)*)?(?:sh|bash|dash|ash|zsh|ksh|fish|mksh|csh|tcsh)"|\bProcessBuilder\s*\(\s*(?:\(\s*)*(?:(?:listOf|arrayOf|mutableListOf)\s*\(\s*(?:\(\s*)*)?"(?:/(?:[^"/]+/)*)?busybox"\s*,\s*"(?:sh|bash|dash|ash|zsh|ksh|fish|mksh|csh|tcsh)\""""
)

# Awalan `ProcessBuilder(` untuk lintasan variabel (issue #2103,
# residu #2072) — lihat _tambah_temuan_pb dan pemakaian di scan_text.
_PB_AWAL_RE = re.compile(r"\bProcessBuilder\s*\(")
# Penugasan ProcessBuilder ke variabel + pemanggilan setter
# `.command()` (issue #2151): setter mengganti perintah sesudah
# konstruksi, jadi `ProcessBuilder("ls")` lalu
# `pb.command("sh", "-c", "x")` sama berbahayanya dengan
# `ProcessBuilder("sh", …)` — tetapi lintasan konstruktor tak
# pernah melihat baris kedua. Pelacakan penerima tekstual: nama
# sebelum `=` (anotasi tipe Kotlin opsional, `new` Java opsional)
# yang penugasannya memanggil `ProcessBuilder(`. Residu yang
# diakui: penerima dari parameter fungsi / hasil pemanggil
# (`pb = buatPb()`) tak terlacak — penerimanya tak terbukti
# ProcessBuilder — dan rantai langsung
# `ProcessBuilder("ls").command("sh", …)` belum ditutup
# (backstop CodeQL); penugasan ulang penerima ke non-PB sesudah
# konstruksi tak dilacak (fail-closed).
_PB_PENERIMA_RE = re.compile(
    r"\b([A-Za-z_][A-Za-z0-9_]*)\s*(?::[^=;\n]+)?=\s*(?:new\s+)?ProcessBuilder\s*\("
)
_PB_SETTER_RE = re.compile(
    r"\b([A-Za-z_][A-Za-z0-9_]*)\s*\.\s*command\s*\("
)
# Pembungkus daftar di argumen pertama ProcessBuilder — yang lama
# (listOf/arrayOf/mutableListOf) ditambah List.of/Arrays.asList/
# arrayListOf yang sama maknanya di Java/Kotlin.
_PB_WRAPPER_RE = re.compile(
    r"(?:listOf|arrayOf|mutableListOf|arrayListOf|List\.of|Arrays\.asList)\s*\("
)
# Penugasan string sederhana untuk lintasan ProcessBuilder variabel
# (issue #2103, residu #2072): cerminan _ASSIGN_RE di bawah, ditambah
# anotasi tipe opsional (`val sh: String = "sh"`). Seperti _ASSIGN_RE,
# penugasan wajib diawali awal baris / `;` / `{` / `}` agar
# `obj.field = …` dan `a == "…"` tak terbaca sebagai penugasan.
# Nama ber-backtick Kotlin (issue #2191, residu #2095): `` val `sh`
# = "sh" `` mengikat nama yang sama dengan `sh` polos — grup nama
# menerima bentuk itu dan pemakai menelanjangi backticknya.
_PB_ASSIGN_RE = re.compile(
    r"(?:^|[;{}\n])[ \t]*(?:(?:val|var|const|let|final|static|String)[ \t]+){0,2}"
    r"(`[^`\n]+`|[A-Za-z_][A-Za-z0-9_]*)[ \t]*(?::[ \t]*[A-Za-z_][A-Za-z0-9_.<>?, \t]*?)?[ \t]*=(?!=)",
    re.MULTILINE,
)


def _lepas_escape_shell(isi: str) -> str:
    """Isi literal string dengan escape sederhana dibuka menjadi
    karakternya (petik, garis-miring-balik, newline, tab, dan
    notasi unicode uXXXX). Escape yang tak dikenal dibiarkan apa
    adanya — nilainya tak lagi sama dengan "sh"/"bash" sehingga
    tak memengaruhi vonis.
    """
    def _ganti(cocok):
        lepas = cocok.group(1)
        if lepas.startswith("u") and len(lepas) == 5:
            try:
                return chr(int(lepas[1:], 16))
            except ValueError:
                return cocok.group(0)
        return {
            "n": "\n",
            "t": "\t",
            "r": "\r",
            "b": "\b",
            "f": "\f",
        }.get(lepas, lepas)

    return re.sub(r"\\(u[0-9a-fA-F]{4}|.)", _ganti, isi, flags=re.DOTALL)


def _suku_string_shell(teks: str, pos: int) -> tuple[str | None, int]:
    """Satu suku ekspresi string di [pos]: literal kutip-ganda
    (atau string mentah triple-quote), literal char satu karakter,
    atau (None, pos) bila bukan suku string. Mengembalikan
    (isi_terbuka, pos_sesudah).
    """
    if teks.startswith('"""', pos):
        tutup = teks.find('"""', pos + 3)
        if tutup < 0:
            return None, pos
        isi = teks[pos + 3 : tutup]
        if "$" in isi:
            return None, pos
        return isi, tutup + 3
    cocok = _LITERAL_RE.match(teks, pos)
    if cocok is None:
        return None, pos
    mentah = cocok.group(0)
    if mentah.startswith('"'):
        return _lepas_escape_shell(mentah[1:-1]), cocok.end()
    isi = _lepas_escape_shell(mentah[1:-1])
    if len(isi) != 1:
        return None, pos
    return isi, cocok.end()


def _nilai_variabel_shell(
    peta: dict[str, list[tuple[int, str | None]]], nama: str, batas: int
) -> str | None:
    """Nilai terakhir [nama] dari [peta] yang ditugaskan sebelum
    [batas], atau None bila tak ada / nilainya tak terbaca.
    """
    riwayat = peta.get(nama)
    if not riwayat:
        return None
    nilai = None
    ada = False
    for offset, nilai_tetap in riwayat:
        if offset < batas:
            nilai, ada = nilai_tetap, True
        else:
            break
    return nilai if ada else None


# Karakter yang dipangkas `trim`/`trimStart`/`trimEnd` (semantik
# Kotlin/Java yang sama: karakter <= spasi, U+0020).
_SPASI_TRIM = "".join(chr(c) for c in range(0x21))

# Metode string tanpa-argumen yang nilainya bisa dihitung dari nilai
# masukannya (issue #2122): `trim`/`trimStart`/`trimEnd` memangkas
# karakter <= spasi, `lowercase`/`uppercase` (+ nama Java
# `toLowerCase`/`toUpperCase`) mengubah kapitalisasi, `reversed`
# membalik urutan karakter (issue #2189). Dipakai
# _nilai_ekspresi_string supaya `sh.trim()` atas `sh = "sh"` tetap
# bernilai "sh", bukan dibatalkan. Bentuk berargumen
# (`trim('x')`/`substring(…)`/`replace(…)` — issue #2154, residu
# #2122; `drop`/`take`/`removePrefix`/`removeSuffix`/`replaceFirst`/
# `repeat`/`padStart`/`padEnd` — issue #2189) dinilai
# _terapkan_sufiks_string di bawah, dengan semantik yang sama persis
# dengan Kotlin/Java: `trim('x')` memangkas karakter itu di ujung,
# `substring` mengiris dengan cek batas, `replace` mengganti semua
# kemunculan literal (bukan regex).
_STRING_METHODS = {
    "trim": lambda nilai: nilai.strip(_SPASI_TRIM),
    "trimStart": lambda nilai: nilai.lstrip(_SPASI_TRIM),
    "trimEnd": lambda nilai: nilai.rstrip(_SPASI_TRIM),
    "lowercase": str.lower,
    "toLowerCase": str.lower,
    "uppercase": str.upper,
    "toUpperCase": str.upper,
    "reversed": lambda nilai: nilai[::-1],
}
_STRING_METHOD_NAMA_RE = re.compile(
    r"(trimStart|trimEnd|trim|lowercase|toLowerCase|uppercase|toUpperCase|substring|replaceFirst|replace|dropLast|drop|takeLast|take|removePrefix|removeSuffix|repeat|padStart|padEnd|reversed)"
)


def _baca_argumen_string(teks: str, pos: int) -> tuple[list, int | None]:
    """Daftar argumen di dalam `(...)` mulai [pos] (posisi sesudah
    `(`), beserta posisi sesudah `)` penutup — atau ([], None)
    bila ada argumen yang tak terbaca.

    Satu argumen = literal string/char (nilainya string) atau
    literal bilangan bulat (nilainya int). Pengenal, pemanggilan,
    dan bentuk lain tak terbaca — sengaja fail-closed: pemakaian
    nilai yang tak bisa dihitung harus tetap dicurigai, bukan
    dibebaskan (issue #2122).
    """
    argumen: list = []
    while True:
        while pos < len(teks) and teks[pos] in " \t\r\n":
            pos += 1
        if pos >= len(teks):
            return [], None
        if teks[pos] == ")":
            return argumen, pos + 1
        isi, sesudah = _suku_string_shell(teks, pos)
        if isi is not None:
            argumen.append(isi)
            pos = sesudah
        else:
            cocok = re.match(r"[+-]?\d+", teks[pos:])
            if cocok is None:
                return [], None
            argumen.append(int(cocok.group(0)))
            pos += len(cocok.group(0))
        while pos < len(teks) and teks[pos] in " \t\r\n":
            pos += 1
        if pos < len(teks) and teks[pos] == ",":
            pos += 1
            continue
        if pos < len(teks) and teks[pos] == ")":
            return argumen, pos + 1
        return [], None


def _terapkan_sufiks_string(
    nilai: str, teks: str, pos: int
) -> tuple[str | None, int]:
    """Terapkan satu sufiks `.metode(...)` ke [nilai] mulai [pos]
    (posisi sesudah `.` + spasi), atau (None, pos) bila metode /
    argumennya tak terhitung.

    Tanpa-argumen (issue #2122): tabel _STRING_METHODS.
    Berargumen (issue #2154): `trim`/`trimStart`/`trimEnd` dengan
    karakter-karakter literal (`trim('x')` memangkas 'x' di ujung;
    argumen wajib string/char — bilangan tak sah), `substring`
    dengan 1-2 bilangan bulat (batas diperiksa: di luar
    `0 <= awal <= akhir <= len` berarti tak terhitung, bukan
    dipotong diam-diam), dan `replace` dengan tepat 2 string/char
    (mengganti semua kemunculan literal; pola kosong dan argumen
    ke-3 `ignoreCase` tak terhitung). Hasilnya dipakai apa adanya:
    `sh.trim('x')` tetap "sh" (tetap shell), `ls.trim('x')`
    tetap "ls" (kini bersih, bukan lagi tertuduh buta) —
    keduanya dibedakan oleh NILAI, bukan oleh tuduhan buta.
    Berargumen (issue #2189, residu #2154): `drop`/`dropLast`/
    `take`/`takeLast` dengan 1 bilangan bulat (negatif tak
    terhitung; `drop` melewati ujung mengembalikan "" seperti
    Kotlin), `removePrefix`/`removeSuffix` dengan 1 string
    (awalan/akhiran yang tak cocok membiarkan nilai utuh —
    `sh.removePrefix("x")` tetap "sh" dan tetap shell),
    `replaceFirst` dengan tepat 2 string/char (hanya kemunculan
    pertama; pola kosong tak terhitung seperti `replace`),
    `repeat` dengan 1 bilangan bulat (negatif dan hasil > 64
    karakter tak terhitung — fail-closed), dan `padStart`/
    `padEnd` dengan panjang + pengisi opsional (pengisi wajib
    satu karakter; panjang negatif / > 64 tak terhitung).
    Metode lain (`.length`, `.get(…)`, `.foo()` sembarang, …)
    tetap tak terhitung seperti dulu — fail-closed: nilai hasil
    yang tak bisa dibuktikan bukan shell tetap dituduh.
    """
    cocok = _STRING_METHOD_NAMA_RE.match(teks, pos)
    if cocok is None:
        return None, pos
    nama = cocok.group(1)
    pos = cocok.end()
    while pos < len(teks) and teks[pos] in " \t\r\n":
        pos += 1
    if pos >= len(teks) or teks[pos] != "(":
        return None, pos
    argumen, sesudah = _baca_argumen_string(teks, pos + 1)
    if sesudah is None:
        return None, pos
    if not argumen:
        if nama not in _STRING_METHODS:
            return None, pos
        return _STRING_METHODS[nama](nilai), sesudah
    if nama in ("trim", "trimStart", "trimEnd"):
        if any(not isinstance(a, str) for a in argumen):
            return None, pos
        karakter = "".join(argumen)
        if nama == "trim":
            return nilai.strip(karakter), sesudah
        if nama == "trimStart":
            return nilai.lstrip(karakter), sesudah
        return nilai.rstrip(karakter), sesudah
    if nama == "substring":
        if len(argumen) not in (1, 2) or any(
            not isinstance(a, int) for a in argumen
        ):
            return None, pos
        awal = argumen[0]
        akhir = argumen[1] if len(argumen) == 2 else len(nilai)
        if not 0 <= awal <= akhir <= len(nilai):
            return None, pos
        return nilai[awal:akhir], sesudah
    if nama == "replace":
        if len(argumen) != 2 or any(
            not isinstance(a, str) for a in argumen
        ):
            return None, pos
        lama, baru = argumen
        if lama == "":
            return None, pos
        return nilai.replace(lama, baru), sesudah
    if nama in ("drop", "dropLast", "take", "takeLast"):
        if len(argumen) != 1 or not isinstance(argumen[0], int):
            return None, pos
        cacah = argumen[0]
        if cacah < 0:
            return None, pos
        if nama == "drop":
            return nilai[cacah:], sesudah
        if nama == "dropLast":
            return (nilai if cacah == 0 else nilai[:-cacah]), sesudah
        if nama == "take":
            return nilai[:cacah], sesudah
        return ("" if cacah == 0 else nilai[-cacah:]), sesudah
    if nama in ("removePrefix", "removeSuffix"):
        if len(argumen) != 1 or not isinstance(argumen[0], str):
            return None, pos
        ujung = argumen[0]
        if nama == "removePrefix":
            return (
                nilai[len(ujung):] if nilai.startswith(ujung) else nilai
            ), sesudah
        return (
            nilai[: -len(ujung)]
            if ujung and nilai.endswith(ujung)
            else nilai
        ), sesudah
    if nama == "replaceFirst":
        if len(argumen) != 2 or any(
            not isinstance(a, str) for a in argumen
        ):
            return None, pos
        lama, baru = argumen
        if lama == "":
            return None, pos
        return nilai.replace(lama, baru, 1), sesudah
    if nama == "repeat":
        if len(argumen) != 1 or not isinstance(argumen[0], int):
            return None, pos
        cacah = argumen[0]
        if cacah < 0 or len(nilai) * cacah > 64:
            return None, pos
        return nilai * cacah, sesudah
    if nama in ("padStart", "padEnd"):
        if len(argumen) not in (1, 2) or not isinstance(argumen[0], int):
            return None, pos
        panjang = argumen[0]
        if panjang < 0 or panjang > 64:
            return None, pos
        pengisi = " "
        if len(argumen) == 2:
            if not isinstance(argumen[1], str) or len(argumen[1]) != 1:
                return None, pos
            pengisi = argumen[1]
        if nama == "padStart":
            return nilai.rjust(panjang, pengisi), sesudah
        return nilai.ljust(panjang, pengisi), sesudah
    return None, pos


def _nilai_ekspresi_string(
    teks: str,
    pos: int,
    peta: dict[str, list[tuple[int, str | None]]],
    batas: int,
    kedalaman: int = 0,
) -> tuple[str | None, int]:
    """Nilai statis rantai `suku + suku + …` mulai [pos] (suku =
    literal string atau pengenal yang penugasannya terbaca di
    [peta] sebelum [batas]), atau (None, pos) bila ada suku yang
    tak terbaca. Rantai dibatasi 8 suku / 64 karakter — lebih
    dari itu nilainya pasti bukan "sh"/"bash". Kurung pengelompok
    dilewati rekursif (issue #2190): `("sh")`, `(sh)`, dan
    `("sh" + "x")` dinilai seperti tanpa kurung — termasuk kurung
    bersarang — dengan batas kedalaman 8 (lebih dari itu tak
    terhitung, fail-closed). Sufiks pemanggil
    metode string yang nilainya terhitung — tanpa-argumen
    (`.trim()`/`.lowercase()`/… — lihat _STRING_METHODS) maupun
    berargumen (`.trim('x')`/`.substring(…)`/`.replace(…)` —
    lihat _terapkan_sufiks_string; `drop`/`take`/`removePrefix`/
    `replaceFirst`/`repeat`/`padStart` dan saudaranya — issue
    #2189) — DITERAPKAN ke nilai, bukan dibatalkan (issue #2122,
    #2154): `sh.trim()` atas `sh = "sh"` tetap "sh", begitu pula
    `sh.trim('x')`; `ls.trim('x')` tetap "ls". Sufiks lain
    (`.length`, `[i]`, pemanggilan langsung, metode tak dikenal
    seperti `.foo()`) tetap membatalkan: hasilnya bukan string
    perintah itu.
    """
    nilai = ""
    jumlah = 0
    while jumlah < 8 and len(nilai) <= 64:
        while pos < len(teks) and teks[pos] in " \t\r\n":
            pos += 1
        if pos >= len(teks):
            break
        if teks[pos] == "(":
            # Kurung pengelompok (issue #2190): nilai isi kurung
            # dinilai rekursif, lalu kurung tutupnya wajib ada —
            # tanpa itu (kurung tak berpasangan / isi tak terbaca)
            # nilainya tak terhitung, fail-closed.
            if kedalaman >= 8:
                return None, pos
            isi_dalam, sesudah_dalam = _nilai_ekspresi_string(
                teks, pos + 1, peta, batas, kedalaman + 1
            )
            if isi_dalam is None:
                return None, pos
            pos = sesudah_dalam
            while pos < len(teks) and teks[pos] in " \t\r\n":
                pos += 1
            if pos >= len(teks) or teks[pos] != ")":
                return None, pos
            isi, sesudah = isi_dalam, pos + 1
        else:
            isi, sesudah = _suku_string_shell(teks, pos)
            if isi is None and teks[pos] == "`":
                # Pengenal ber-backtick Kotlin (issue #2191):
                # `` `sh` `` adalah pengenal biasa yang namanya
                # dibungkus backtick — nilainya dicari di peta
                # tanpa backticknya (sama seperti penugasan
                # ber-backtick di _peta_shell_variabel); tanpa
                # penutup di baris yang sama, suku tak terbaca.
                tutup = teks.find("`", pos + 1)
                if tutup < 0 or "\n" in teks[pos + 1 : tutup]:
                    break
                isi = _nilai_variabel_shell(
                    peta, teks[pos + 1 : tutup], batas
                )
                if isi is None:
                    return None, pos
                sesudah = tutup + 1
            elif isi is None:
                pengenal = _IDENT_RE.match(teks, pos)
                if pengenal is None:
                    break
                isi = _nilai_variabel_shell(peta, pengenal.group(0), batas)
                if isi is None:
                    return None, pos
                sesudah = pengenal.end()
        nilai += isi
        jumlah += 1
        pos = sesudah
        while pos < len(teks) and teks[pos] in " \t\r\n":
            pos += 1
        if pos < len(teks) and teks[pos] == "+":
            pos += 1
            continue
        break
    if jumlah == 0:
        return None, pos
    # Sufiks metode string (issue #2122, #2154, #2189): rantai
    # `.trim()`/`.lowercase()`/… tanpa-argumen maupun
    # `.trim('x')`/`.substring(…)`/`.replace(…)`/
    # `.drop(…)`/`.repeat(…)`/… berargumen diterapkan berurutan
    # ke nilai (`sh.trim().lowercase()` ikut terbaca);
    # `?.trim()` (panggilan aman) diperlakukan sama. Sufiks titik
    # lain (`.length`, `.foo()` tak dikenal, …) tetap membatalkan
    # seperti dulu — hasilnya bukan string perintah itu — begitu
    # pula `(`/`[` langsung sesudah nilai.
    while True:
        while pos < len(teks) and teks[pos] in " \t\r\n":
            pos += 1
        if (
            pos < len(teks)
            and teks[pos] == "?"
            and pos + 1 < len(teks)
            and teks[pos + 1] == "."
        ):
            pos += 1
        if pos >= len(teks) or teks[pos] != ".":
            break
        pos += 1
        while pos < len(teks) and teks[pos] in " \t\r\n":
            pos += 1
        awal_sufiks = pos
        nilai_baru, pos_baru = _terapkan_sufiks_string(nilai, teks, pos)
        if nilai_baru is None:
            return None, awal_sufiks
        nilai, pos = nilai_baru, pos_baru
    while pos < len(teks) and teks[pos] in " \t\r\n":
        pos += 1
    if pos < len(teks) and teks[pos] in "([":
        return None, pos
    return nilai, pos


_NAMA_SHELL = frozenset({
    "sh", "bash", "dash", "ash", "zsh", "ksh", "fish", "mksh",
    "csh", "tcsh",
})


def _adalah_shell(nilai: str | None) -> bool:
    """True bila [nilai] adalah peluncur shell: nama shell
    telanjang (`"sh"`, `"dash"`, `"zsh"`, … — issue #2654), atau
    jalur absolut yang ujungnya nama shell (`"/bin/sh"`,
    `"/bin/dash"` — issue #2122). Jalur absolut ke biner lain
    (`"/usr/bin/ls"`) tetap bukan shell; jalur relatif
    (`"./sh"`) sengaja tak masuk — ia bisa jadi skrip apa pun di
    direktori kerja, bukan peluncur shell yang dikenal. `busybox`
    sendiri bukan shell: ia baru shell bila argumen berikutnya
    nama shell (dinilai pemanggil).
    """
    if nilai in _NAMA_SHELL:
        return True
    if nilai is not None and nilai.startswith("/"):
        return nilai.rsplit("/", 1)[-1] in _NAMA_SHELL
    return False


def _pb_literal_bersih(teks: str, akhir_cocok: int) -> bool:
    """True bila literal "sh"/"bash" yang cocok polanya berakhir di
    [akhir_cocok] (tepat sesudah petik tutup) sesudah sufiksnya
    dinilai terbukti BUKAN shell (issue #2164, residu #2154):
    `ProcessBuilder("sh".replace("s", "b"))` bernilai "bh", jadi
    bersih. Penilainya sama dengan jalur berargumen
    (_nilai_ekspresi_string + _terapkan_sufiks_string, #2154),
    hanya saja dijalankan atas literalnya langsung dengan peta
    kosong — suku pertamanya literal, jadi peta tak pernah
    dipakai. Bila nilainya tak terhitung (sufiks tak dikenal,
    mis. `.foo()`) hasilnya False — fail-closed, temuan
    dipertahankan. Bila nilainya tetap shell (`"sh"`,
    `"sh".trim()`) hasilnya juga False. (`"sh".repeat(…)` dulu
    contoh tak-terhitung di sini; sejak issue #2189 `repeat`
    dihitung, jadi `"sh".repeat(2)` = "shsh" kini bersih.)
    """
    if akhir_cocok < 4:
        return False
    if teks[akhir_cocok - 4 : akhir_cocok] == '"sh"':
        awal_literal = akhir_cocok - 4
    elif teks[akhir_cocok - 6 : akhir_cocok] == '"bash"':
        awal_literal = akhir_cocok - 6
    else:
        return False
    nilai, _akhir = _nilai_ekspresi_string(teks, awal_literal, {}, 0)
    if nilai is None:
        return False
    return not _adalah_shell(nilai)


def _pb_literal_bersih_semua(
    teks_lanjut: str, baris: str, baris_terblanko: str
) -> bool:
    """True bila SETIAP literal ProcessBuilder di [baris] yang
    berawal di kode (bukan di string/komentar — dicek lewat
    [baris_terblanko], sama seperti penapis cocok_kode di
    scan_text) sesudah sufiksnya dinilai terbukti bukan shell
    (lihat _pb_literal_bersih, issue #2164). [teks_lanjut]
    adalah baris ini digabung baris-baris sesudahnya, jadi sufiks
    yang terbungkus formatter ke baris berikut ikut dinilai.
    False bila tak ada literal di kode, bila satu pun masih
    shell, atau bila satu pun tak terhitung (fail-closed).
    """
    ada = False
    for cocok in _PROCESS_BUILDER_SH_RE.finditer(baris):
        if baris_terblanko[cocok.start()] == " " and baris[cocok.start()] != " ":
            continue
        ada = True
        if not _pb_literal_bersih(teks_lanjut, cocok.end()):
            return False
    return ada


def _argumen_pb_tak_dikenal(teks: str, pos: int) -> bool:
    """True bila argumen pertama ProcessBuilder di [pos] memuat
    pengenal (langsung, lewat rantai metode/indeks, atau dalam
    gabungan `+`) — nilainya tak-dikenal, bukan aman (issue
    #2122). Dipakai lintasan ProcessBuilder bila
    _nilai_ekspresi_string tak bisa menghitung nilai: parameter
    fungsi (`fun run(sh: String) { ProcessBuilder(sh, …) }`),
    pemanggil (`getCommand()`), dan pengenal apa pun yang tak
    pernah dipegangi literal di berkas (`ProcessBuilder(cmd, …)`)
    kini dicurigai, bukan dibebaskan. Rantai murni literal
    (`"s" + "h"`) tetap False — nilainya sudah terhitung di
    _nilai_ekspresi_string, jadi jalur ini tak pernah melihatnya
    sebagai tak-dikenal.
    """
    while True:
        while pos < len(teks) and teks[pos] in " \t\r\n":
            pos += 1
        if pos >= len(teks):
            return False
        if teks[pos] == "(":
            # Kurung pengelompok (issue #2190): `(cmd)` sama
            # tak-dikenalnya dengan `cmd` — lewati kurungnya, lalu
            # nilai pengenal/literal di dalamnya yang dinilai.
            pos += 1
            continue
        isi, sesudah = _suku_string_shell(teks, pos)
        if isi is None:
            if teks[pos] == "`":
                # Pengenal ber-backtick Kotlin (issue #2191): sama
                # tak-dikenalnya dengan pengenal biasa — fail-closed.
                tutup = teks.find("`", pos + 1)
                if (
                    tutup > pos + 1
                    and "\n" not in teks[pos + 1 : tutup]
                ):
                    return True
            return _IDENT_RE.match(teks, pos) is not None
        pos = sesudah
        while pos < len(teks) and teks[pos] in " \t\r\n":
            pos += 1
        if pos < len(teks) and teks[pos] == "+":
            pos += 1
            continue
        return False


def _argumen_pb_adalah_shell(
    teks_utuh: str,
    pos: int,
    peta_shell: dict[str, list[tuple[int, str | None]]],
    teks_terblanko: str,
    awal: int,
) -> bool:
    """True bila argumen pertama ProcessBuilder di [pos] adalah
    peluncur shell — nilainya terhitung shell (`"sh"`,
    `"/bin/sh"`, variabel memegang shell, sufiks pembersih yang
    nilainya tetap shell) atau tak-dikenal sehingga fail-closed
    (issue #2122). Dipakai lintasan konstruktor maupun setter
    `.command()` (issue #2151) supaya vonis keduanya sama:
    pembungkus daftar (listOf/arrayOf/…) dilewati, awal argumen
    wajib di kode (penjaga teks_terblanko), dan posisi di luar
    teks berarti bukan shell.
    """
    while pos < len(teks_utuh) and teks_utuh[pos] in " \t\r\n":
        pos += 1
    # Kurung pengelompok (issue #2190): `ProcessBuilder((...))`
    # dan `ProcessBuilder((listOf("sh")))` — lewati `(` berulang
    # sebelum memeriksa pembungkus daftar, supaya pembungkus di
    # dalam kurung tetap dikenali (dan `(listOf("ls"))` tetap
    # bersih lewat penilaian, bukan lewat jalur buta).
    while pos < len(teks_utuh) and teks_utuh[pos] == "(":
        pos += 1
        while pos < len(teks_utuh) and teks_utuh[pos] in " \t\r\n":
            pos += 1
    bungkus = _PB_WRAPPER_RE.match(teks_utuh, pos)
    if bungkus is not None:
        pos = bungkus.end()
        while pos < len(teks_utuh) and teks_utuh[pos] in " \t\r\n":
            pos += 1
    if pos >= len(teks_utuh):
        return False
    if teks_terblanko[pos] == " " and teks_utuh[pos] != " ":
        return False
    nilai, _akhir = _nilai_ekspresi_string(teks_utuh, pos, peta_shell, awal)
    if nilai is not None:
        return _peluncur_pb_shell(
            nilai, teks_utuh, _akhir, peta_shell, awal, 0)
    return _argumen_pb_tak_dikenal(teks_utuh, pos)


def _peluncur_pb_shell(nilai, teks_utuh, akhir, peta_shell, awal,
                       kedalaman):
    """True bila perintah [nilai] (argumen sesudahnya mulai di
    [akhir]) adalah peluncur shell, termasuk tetangga busybox
    (issue #2718): toybox, su, dan pembungkus env/nice/nohup/
    stdbuf/xargs/timeout yang meneruskan perintah berikutnya.
    Argumen applet busybox/toybox dinilai sebagai ekspresi string
    penuh — variabel tak-dikenal dan gabungan literal ("s"+"h")
    tak lagi lolos hanya karena bukan literal langsung."""
    if _adalah_shell(nilai):
        return True
    dasar = nilai.rsplit("/", 1)[-1]
    if dasar != nilai and not nilai.startswith("/"):
        return False
    if dasar == "su":
        return True
    if kedalaman > 4 or dasar not in (
            "busybox", "toybox", "env", "nice", "nohup", "stdbuf",
            "xargs", "timeout"):
        return False

    def arg_berikut(pos):
        cocok = re.match(r"\s*,\s*", teks_utuh[pos:])
        if not cocok:
            return None, pos, False
        mulai = pos + cocok.end()
        if mulai >= len(teks_utuh) or teks_utuh[mulai] == ")":
            return None, pos, False
        nilai_arg, akhir_arg = _nilai_ekspresi_string(
            teks_utuh, mulai, peta_shell, awal)
        return nilai_arg, akhir_arg, _argumen_pb_tak_dikenal(
            teks_utuh, mulai)

    pos = akhir
    while True:
        nilai_arg, akhir_arg, tak_dikenal = arg_berikut(pos)
        if akhir_arg == pos:
            return False
        if dasar in ("busybox", "toybox"):
            if nilai_arg is not None:
                return _adalah_shell(nilai_arg) or \
                    nilai_arg.rsplit("/", 1)[-1] == "su"
            return tak_dikenal
        # Pembungkus: lewati opsi, penugasan env, dan durasi
        # timeout; argumen perintah pertama yang dinilai.
        if nilai_arg is not None and (
                nilai_arg.startswith("-")
                or re.fullmatch(r"[A-Za-z_]\w*=.*", nilai_arg, re.S)
                or re.fullmatch(r"[0-9]+(?:\.[0-9]+)?[smhd]?",
                                nilai_arg)):
            # Opsi berargumen terpisah (env -u NAME, timeout -k 5):
            # argumennya ikut dilewati bila bukan perintah.
            if nilai_arg in ("-u", "-k", "-s", "-n", "-o", "-e",
                             "-i", "-I", "-L", "-P", "-d", "-a"):
                _n, akhir2, _t = arg_berikut(akhir_arg)
                if akhir2 != akhir_arg:
                    akhir_arg = akhir2
            pos = akhir_arg
            continue
        if nilai_arg is None:
            return tak_dikenal
        return _peluncur_pb_shell(
            nilai_arg, teks_utuh, akhir_arg, peta_shell, awal,
            kedalaman + 1)


def _peta_shell_variabel(
    teks_utuh: str, teks_terblanko: str
) -> dict[str, list[tuple[int, str | None]]]:
    """nama -> [(offset_penugasan, nilai_atau_None)] untuk penugasan
    string sederhana di berkas (issue #2103, residu #2072). Nilai
    dihitung saat penugasan dibaca, dari penugasan SEBELUMNYA saja
    (tekstual, per berkas — bukan per cakupan, sama seperti
    lintasan variabel #2102): penugasan ulang menimpa, alias satu
    lompatan (`val alias = sh`) ikut terbaca, dan penugasan di
    dalam string/komentar dilewati lewat teks_terblanko.
    """
    peta: dict[str, list[tuple[int, str | None]]] = {}
    for tetapkan in _PB_ASSIGN_RE.finditer(teks_utuh):
        # Nama ber-backtick (issue #2191): `` `sh` `` mengikat nama
        # yang sama dengan `sh` polos — telanjangi backticknya.
        nama = tetapkan.group(1).strip("`")
        awal_nama = tetapkan.start(1)
        if teks_terblanko[awal_nama] == " " and teks_utuh[awal_nama] != " ":
            continue
        pos = tetapkan.end()
        nilai, _akhir = _nilai_ekspresi_string(teks_utuh, pos, peta, awal_nama)
        if nilai is None:
            # Penjaga presisi (issue #2122): variabel yang memegang
            # DAFTAR perintah (`val args = listOf("ls", …)`) —
            # perintahnya adalah elemen pertama daftar itu. Tanpa
            # ini, `ProcessBuilder(args)` ikut dicurigai pengenal
            # tak-dikenal padahal perintahnya jelas bukan shell
            # (dan sebaliknya `listOf("sh", …)` lolos). Elemen
            # pertama dinilai dengan penilai yang sama; bila ia
            # pun tak terbaca, variabel tetap tak-dikenal.
            awal_nilai = pos
            while (
                awal_nilai < len(teks_utuh)
                and teks_utuh[awal_nilai] in " \t\r\n"
            ):
                awal_nilai += 1
            bungkus = _PB_WRAPPER_RE.match(teks_utuh, awal_nilai)
            if bungkus is not None:
                nilai, _akhir = _nilai_ekspresi_string(
                    teks_utuh, bungkus.end(), peta, awal_nama
                )
        peta.setdefault(nama, []).append((awal_nama, nilai))
    return peta


def _tambah_temuan_di_offset(
    relative_path: Path,
    relative_posix: str,
    lines: list[str],
    teks: str,
    rule: Rule,
    seen: set[tuple[Path, int, str]],
    temuan: list[dict[str, object]],
    awal: int,
) -> None:
    """Satu temuan [rule] di offset [awal] (baris awal cocok), dengan
    dedupe + suppression yang sama dengan lintasan literal di
    scan_text. [teks] boleh teks asli atau terblanko — blanking
    mempertahankan offset 1:1, jadi nomor baris/kolom sama.
    Dipakai lintasan khusus yang menilai teks utuh lewat offset
    (bukan per baris).
    """
    baris_ke = teks.count("\n", 0, awal) + 1
    baris = lines[baris_ke - 1]
    kolom = awal - (teks.rfind("\n", 0, awal) + 1)
    kunci = (relative_path, baris_ke, rule.rule_id)
    if kunci in seen:
        return
    if ignored_on_line(baris, rule.rule_id):
        _catat_suppressed(relative_posix, baris_ke, rule, "audit-ignore", baris)
        return
    sebelumnya = lines[baris_ke - 2] if baris_ke > 1 else None
    penanda_next = _next_ignore_match(sebelumnya) if sebelumnya else None
    if penanda_next and rule.rule_id in (
        bagian.strip() for bagian in penanda_next.group(1).split(",")
    ):
        _catat_suppressed(relative_posix, baris_ke, rule, "audit-ignore-next", baris)
        return
    if (rule.rule_id, relative_posix) in ACCEPTED_RISKS:
        _catat_suppressed(relative_posix, baris_ke, rule, "accepted-risk", baris)
        return
    seen.add(kunci)
    kutipan = _excerpt_aman(baris, rule.rule_id)
    temuan.append(
        {
            "path": relative_path.as_posix(),
            "line": baris_ke,
            "column": kolom + 1,
            "rule_id": rule.rule_id,
            "severity": rule.severity,
            "title": rule.title,
            "excerpt": kutipan,
        }
    )


def _tambah_temuan_pb(
    relative_path: Path,
    relative_posix: str,
    lines: list[str],
    teks_utuh: str,
    rule: Rule,
    seen: set[tuple[Path, int, str]],
    temuan: list[dict[str, object]],
    awal: int,
) -> None:
    """Satu temuan shell_true untuk ProcessBuilder di offset [awal]
    (baris awal panggilan), dengan dedupe + suppression yang sama
    dengan lintasan literal di scan_text. Dipakai lintasan variabel
    (issue #2103) agar bentuk yang sudah tertangkap lintasan literal
    tidak ganda.
    """
    _tambah_temuan_di_offset(
        relative_path, relative_posix, lines, teks_utuh,
        rule, seen, temuan, awal,
    )


# Nama field yang nilainya angka/boolean menurut konvensi (issue
# #2149): dicoerce ke string tak bisa membawa markup, jadi tuduhan
# atasnya false positive. Daftar ini heuristik NAMA — field string
# yang kebetulan bernama demikian akan lolos (backstop CodeQL);
# sebaliknya nama string (`name`/`title`/`label`/`state`/`error`/...)
# tak ada di sini dan tetap menembak. Nama gabungan yang lazim di
# repo ini (`itemCount`, `retryCount`, `totalBytes`, `totalSize`)
# ditutup akhiran CamelCase — `discount` (huruf kecil) tak ikut.
# Awalan boolean konvensi (issue #2184): lihat `_XSS_AWALAN_BOOLEAN`/
# `_XSS_AKHIRAN_STRING` di bawah — awalan saja tak membedakan field
# string (`isActiveLabel`), jadi nama bersufiks string ditolak.
# Fragmen regex yang sama (`_XSS_BUKAN_NONSTRING`) dipakai di pola
# raksasa aturan — bila daftar ini berubah, ubah juga kemunculan
# `(?!length\b)` di sana (dulu hanya `length`).
_XSS_NONSTRING_NAMA = (
    "length", "count", "total", "size", "index", "offset", "limit",
    "page", "width", "height", "duration", "bytes", "progress",
    "percent", "percentage", "amount", "num", "number", "score",
    "rating", "price", "quantity", "weight", "speed", "bitrate",
    "enabled", "disabled", "checked", "selected", "visible", "hidden",
    "muted", "paused", "active", "inactive", "complete", "completed",
    "done", "ok", "success", "failed", "valid", "invalid", "empty",
    "loading", "readOnly",
)
_XSS_NONSTRING_AKHIRAN = ("Count", "Total", "Bytes", "Size", "Length")
_XSS_AWALAN_BOOLEAN = ("is", "has", "can", "should", "was")
_XSS_AKHIRAN_STRING = (
    "Label", "Name", "Text", "Html", "Title", "Content", "Message",
    "String",
)
_XSS_NONSTRING = "|".join(_XSS_NONSTRING_NAMA) + (
    r"|[A-Za-z_$][\w$]*(?:" + "|".join(_XSS_NONSTRING_AKHIRAN) + ")"
    r"|(?-i:(?:" + "|".join(_XSS_AWALAN_BOOLEAN) + r")[A-Z][\w$]*)"
    r"(?<!Label)(?<!Name|Text|Html)(?<!Title)"
    r"(?<!Content|Message)(?<!String)"
)
_XSS_NONSTRING_SET = frozenset(_XSS_NONSTRING_NAMA)
_XSS_BUKAN_NONSTRING = "(?!(?:" + _XSS_NONSTRING + r")\b)"


def _nama_field_nonstring(nama: str) -> bool:
    """Apakah [nama] field numerik/boolean menurut daftar #2149
    (nama eksak atau akhiran gabungan) — dipakai penilai
    destructuring yang bekerja atas nama, bukan regex. Awalan
    boolean konvensi (issue #2184): `is*`/`has*`/`can*`/`should*`/
    `was*` + huruf besar, kecuali bila berakhiran sufiks string
    (`isActiveLabel` tetap string).
    """
    if nama in _XSS_NONSTRING_SET or nama.endswith(
        _XSS_NONSTRING_AKHIRAN
    ):
        return True
    for awalan in _XSS_AWALAN_BOOLEAN:
        if (
            nama.startswith(awalan)
            and len(nama) > len(awalan)
            and nama[len(awalan)].isupper()
            and not nama.endswith(_XSS_AKHIRAN_STRING)
        ):
            return True
    return False


# Nilai ternary + alias variabel dom_xss_source (issue #2119): pola
# regex aturan menuntut awalan `+`/`${`/`,`/`[`/`=`/`+=` tepat
# sebelum field, jadi field sebagai nilai cabang ternary dan alias
# perantara lolos total. Regex tak bisa menilai posisi cabang
# ternary maupun riwayat penugasan, jadi bentuk itu ditutup lintasan
# khusus di scan_text (_temuan_xss_ternary_alias) yang menilai RHS
# tiap sink innerHTML/outerHTML. Fragmen akses field di bawah adalah
# cerminan fragmen yang diulang di pola raksasa aturan — penerima
# rantai segmen lalu field akhir titik/kurung — supaya penjaga yang
# sama (peta ikon statis, .length, pemanggilan metode) berlaku juga
# di sini.
_XSS_PEMBUNGKUS_AMAN = frozenset(
    {
        "escapeHtml",
        "encodeURIComponent",
        "socialFavicon",
        "fileIcon",
        "fileTypeBadge",
        "fmt",
        "fmtDate",
        # Renderer terverifikasi aman di remote.src.html (issue
        # #2148): hanya mengembalikan SVG statis / angka / konten
        # yang diescape — tak pernah memuat string server mentah.
        # `fsIconFor` memilih SVG statis dari ekstensi
        # (`extOf(it.name)` hanya penentu pilihan); `fsRootIcon`
        # memilih SVG statis dari substring nama/path; `fsRootCap`
        # hanya angka (`fmt`, persen); `rowSubHtml` hanya angka
        # (`fmt`/`fmtDate`/`fmtSpeed`/`fmtEta`/progres) +
        # `stateBadge` (label diescape, kelas dari peta tetap) +
        # string kelas tetap.
        "fsRootIcon",
        "fsRootCap",
        "fsIconFor",
        "rowSubHtml",
    }
)
_XSS_RANTAI_SEG = (
    r"(?:(?:\?\.)?\[[^\]\n]*\]|(?:\?\.)?\((?:[^()\n]|\([^)\n]*\))*\)"
    r"|(?:\?)?\.[A-Za-z_$][\w$]*)*"
)
_XSS_FIELD_TITIK_RE = re.compile(
    r"(?!(?:UI_ICONS|ICONS)\b)\b[A-Za-z_$][\w$]*"
    + _XSS_RANTAI_SEG
    + r"(?:\?)?\."
    + _XSS_BUKAN_NONSTRING
    + r"[A-Za-z_$][\w$]*\b(?!\s*\()"
)
_XSS_FIELD_KURUNG_RE = re.compile(
    r"(?!(?:UI_ICONS|ICONS)\b)\b[A-Za-z_$][\w$]*"
    + _XSS_RANTAI_SEG
    + r"(?:\?\.)?\[\s*['\"]"
    + _XSS_BUKAN_NONSTRING
    + r"[A-Za-z_$][\w$]*['\"]\s*\]"
)
_XSS_IDENT_RE = re.compile(r"[A-Za-z_$][\w$]*")
_XSS_SINK_RE = re.compile(r"\b(?:innerHTML|outerHTML)\s*(?:\+=|\|\|=|\?\?=|=)\s*")
# Sink insertAdjacentHTML (issue #2148): `insertAdjacentHTML(pos,`
# — argumen HTML sesudah koma pertama; argumen posisi tak mengandung
# koma (isinya diblanko, kecuali interpolasi `${...}` berkoma —
# residu, sama seperti lintasan regex aturan lama).
_XSS_SINK_INSERT_RE = re.compile(r"\binsertAdjacentHTML\s*\([^,;\n]*,\s*")
# Penugasan sederhana `nama = ...` (issue #2119): cerminan
# _PB_ASSIGN_RE untuk JS — kata kunci const/let/var opsional,
# penugasan wajib diawali awal baris / `;` / `{` / `}` / `,` /
# newline agar `obj.field = …` dan `a == …` tak terbaca sebagai
# penugasan; `=` tunggal (bukan `==`/`=>`), bukan `+=`/`-=` (huruf
# sebelum `=`-nya bukan spasi). Dijalankan atas teks terblanko
# supaya penugasan di dalam string/komentar dilewati.
_XSS_ASSIGN_RE = re.compile(
    r"(?:^|[;{},\n])[ \t]*(?:(?:const|let|var)[ \t]+)?"
    r"([A-Za-z_$][\w$]*)[ \t]*=(?!=)(?!>)",
    re.MULTILINE,
)
# Akumulasi alias (issue #2271): `h += ...` dan `parts.push(...)`
# mencemari alias yang sama seperti penugasan — dulu hanya `=`
# yang dilacak sehingga h+=it.name / push+join lolos.
_XSS_TAMBAH_RE = re.compile(
    r"(?:^|[;{},\n])[ \t]*([A-Za-z_$][\w$]*)[ \t]*\+=",
    re.MULTILINE,
)
_XSS_PUSH_RE = re.compile(
    r"(?<![\w$.])([A-Za-z_$][\w$]*)[ \t]*\.[ \t]*push[ \t]*\("
)
# Metode string yang terbukti mempertahankan isi string (issue
# #2119): hanya metode ini yang meneruskan cemaran lewat alias —
# penerima alias bisa array/angka, dan metode di luar daftar
# (`map`, `toFixed`, …) tak mengalir sebagai string. `slice` dan
# `concat` sengaja tak masuk (ada juga di array); `toString`
# sengaja tak masuk (ada juga di angka).
_XSS_METODE_STRING = (
    "toUpperCase|toLowerCase|toLocaleUpperCase|toLocaleLowerCase|trim|"
    "trimStart|trimEnd|substring|substr|replace|replaceAll|repeat|"
    "padStart|padEnd|normalize|charAt"
)
_XSS_METODE_STRING_SET = frozenset(_XSS_METODE_STRING.split("|"))
# Metode yang mempertahankan isi string bila penerimanya AKSES FIELD
# (issue #2148): `slice`/`concat`/`toString` di atas `it.name`
# meneruskan string — ketiganya ada juga di array/angka, jadi hanya
# sah di sini (basis field), bukan di atas alias
# (`_cek_metode_sesudah` tetap memakai daftar sempit #2119).
_XSS_METODE_LAPANGAN = _XSS_METODE_STRING + "|slice|concat|toString"
# Akses field telanjang (gabungan _XSS_FIELD_TITIK_RE dan
# _XSS_FIELD_KURUNG_RE) + rantai metode lapangan di atasnya — dipakai
# penilai RHS alias (gabung kosong, template, panggilan tak dikenal).
_XSS_LAPANGAN_RE = (
    r"(?!(?:UI_ICONS|ICONS)\b)[A-Za-z_$][\w$]*"
    + _XSS_RANTAI_SEG
    + r"(?:(?:\?)?\."
    + _XSS_BUKAN_NONSTRING
    + r"[A-Za-z_$][\w$]*"
    + r"|(?:\?\.)?\[\s*['\"]"
    + _XSS_BUKAN_NONSTRING
    + r"[A-Za-z_$][\w$]*['\"]\s*\])"
)
_XSS_RANTAI_METODE_LAPANGAN = (
    r"(?:\s*\.\s*(?:" + _XSS_METODE_LAPANGAN + r")\s*\([^()]*\))*"
)
# Gabung dengan literal string KOSONG (issue #2148): `it.name + ''`
# adalah koersi ke string, bukan idiom angka — bedakan dari
# `it.itemCount + ' item'` (literal tak-kosong, tetap bersih) lewat
# literal kosong persis `''`/`""`/`` `` `` (teks terblanko
# mempertahankan kutipnya). Dua arah (`FIELD + ''` dan `'' + FIELD`),
# boleh berantai metode lapangan di atas field.
_XSS_LITERAL_KOSONG = r"(?:''|\"\"|``)"
_XSS_GABUNG_KOSONG_RE = re.compile(
    r"(?:"
    + _XSS_LAPANGAN_RE
    + _XSS_RANTAI_METODE_LAPANGAN
    + r"\s*\+\s*"
    + _XSS_LITERAL_KOSONG
    + r"|"
    + _XSS_LITERAL_KOSONG
    + r"\s*\+\s*"
    + _XSS_LAPANGAN_RE
    + _XSS_RANTAI_METODE_LAPANGAN
    + r")"
)
# Template literal JS (issue #2148): isi diblanko, interpolasi
# `${...}` tetap kode — satu template utuh, dinilai sebagai nilai
# lewat rentangnya (bukan field di dalamnya, supaya `==` sesudah
# template tetap mem-veto).
_XSS_TEMPLATE_RE = re.compile(r"`[^`]*`")
# Pemanggilan `nama(` (issue #2148): callee + kurung buka; argumen
# dibaca lewat _lewati_kurung supaya sarang satu tingkat ikut.
_XSS_PANGGIL_RE = re.compile(r"\b([A-Za-z_$][\w$]*)\s*\(")
# Penerima data server klasik (issue #1763): pengenal ini sebagai
# argumen pemanggil tak dikenal berarti objek server ikut diteruskan
# (`getName(it)` — bandingkan `String(x)` yang argumennya bukan
# penerima server dan tetap bersih).
_XSS_PENERIMA_SERVER = frozenset(
    {"it", "item", "part", "r", "entry", "row", "node", "data", "f"}
)
# Kata kunci yang tampak seperti pemanggilan tapi bukan
# (`if (`, `typeof (`, ...): bukan pemanggil tak dikenal.
_XSS_KATA_KUNCI_JS = frozenset(
    {"if", "for", "while", "switch", "catch", "typeof", "instanceof",
     "in", "of", "new", "delete", "void", "return"}
)
# Destructuring `const {a, b: c} = sumber` (issue #2148): nama ikat
# (sesudah `:` bila ada rename) adalah alias atas properti sumber.
# Cerminan _XSS_ASSIGN_RE — kata kunci opsional, penugasan diawali
# awal baris / `;` / `{` / `}` / `,` / newline, `=` tunggal.
_XSS_DESTRUCT_RE = re.compile(
    r"(?:^|[;{},\n])[ \t]*(?:(?:const|let|var)[ \t]+)?"
    r"\{\s*([^}\n]*)\}\s*=\s*(?!=)(?!>)",
    re.MULTILINE,
)
# Destructuring array `const [a, b] = sumber` (issue #2221):
# nama ikat adalah alias atas elemen sumber pada posisinya.
# Cerminan _XSS_DESTRUCT_RE dengan kurung siku; `for (const
# [k, v] of ...)` sengaja tak cocok (awalan `(` tak masuk
# jangkar) — residu.
_XSS_DESTRUCT_ARRAY_RE = re.compile(
    r"(?:^|[;{},\n])[ \t]*(?:(?:const|let|var)[ \t]+)?"
    r"\[\s*([^\]\n]*)\]\s*=\s*(?!=)(?!>)",
    re.MULTILINE,
)
# Sumber destructuring yang membawa data (issue #2148): pengenal +
# rantai properti/subskrip (tanpa pemanggilan) — `it`, `it.data`,
# `arr[0]`. Pemanggilan (`getData()`) sengaja tak ikut: hasilnya
# bisa objek lokal — residu, backstop CodeQL.
_XSS_SUMBER_COPOT_RE = re.compile(
    r"[A-Za-z_$][\w$]*"
    r"(?:(?:\?\.)?\[[^\]\n]*\]|(?:\?)?\.[A-Za-z_$][\w$]*)*"
)
# RHS penugasan alias yang tercemar (issue #2119): akses field
# telanjang (titik/kurung, boleh dibungkus sepasang kurung kelompok)
# plus rantai pemanggilan metode STRING di atasnya
# (`.toUpperCase()` — cerminan baris 7 sample_xss_2092.js: metode
# tak meng-escape). Sejak #2148, rantai di atas field ikut memuat
# `slice`/`concat`/`toString` (metode lapangan — hanya sah di atas
# basis field, bukan alias). Bukan: pemanggil aman/tak dikenal
# (`escapeHtml(it.name)`), ternary (`cond ? it.name : ''`),
# `.length`, atau pengenal telanjang (itu alias, dinilai terpisah
# satu lompatan).
_XSS_NILAI_TERCEMAR_RE = re.compile(
    r"(?:\(\s*)?"
    + _XSS_LAPANGAN_RE
    + _XSS_RANTAI_METODE_LAPANGAN
    + r"(?:\s*\))?\s*$"
)


def _karakter_ident(ch: str) -> bool:
    return ch.isalnum() or ch in "_$"


def _pos_nonspasi_mundur(rhs: str, p: int) -> int:
    """Indeks karakter bukan-spasi terakhir <= [p], atau -1."""
    while p >= 0 and rhs[p] in " \t\r\n":
        p -= 1
    return p


def _alias_tercemar_sebelum(
    peta: dict[str, list[tuple[int, bool, int]]], nama: str, batas: int
) -> bool:
    """Apakah penugasan terakhir [nama] sebelum [batas] tercemar,
    atau False bila tak ada / terakhirnya bersih. Riwayat diurut
    offset menaik (lihat _peta_xss_alias). Penimpa bersih
    membersihkan cemaran HANYA bila kedalamannya tidak lebih dalam
    dari kedalaman cemaran itu (issue #2148): penimpa di dalam blok
    `if`/fungsi mungkin tak jalan, sehingga cemaran tingkat atas
    tetap hidup (`let n = it.name; if (c) { n = ''; }` — fail-closed);
    sebaliknya penimpa bersih yang sama-dalam/lebih dangkal dari
    cemarannya membersihkan — tanpa ini, taint dari fungsi lain
    (dalam, mis. `err = d.error` di kedalaman 5) tak pernah hilang
    walau penugasan bersih berikutnya di fungsi render (kedalaman
    2) sudah mengikat ulang nama itu. Penugasan tercemar di
    kedalaman mana pun tetap mencemari (bila cabangnya jalan,
    nilainya tercemar). Model ini tekstual per berkas, bukan per
    cakupan — kedalaman adalah proksi kasar cakupan.
    """
    riwayat = peta.get(nama)
    if not riwayat:
        return False
    tercemar = False
    kedalaman_cemaran = 0
    for offset, nilai, kedalaman in riwayat:
        if offset >= batas:
            break
        if nilai:
            tercemar, kedalaman_cemaran = True, kedalaman
        elif tercemar and kedalaman <= kedalaman_cemaran:
            tercemar = False
    return tercemar


def _nilai_xss_alias(
    teks: str,
    pos: int,
    peta: dict[str, list[tuple[int, bool, int]]],
    batas: int,
    kembali_tercemar: frozenset | None = None,
) -> bool:
    """Apakah RHS penugasan yang mulai di [pos] memegang akses field
    (tercemar) — atau alias satu lompatan dari penugasan sebelumnya.
    RHS dibaca sampai ';' atau ',' pertama (batas 200 karakter —
    penugasan sederhana tak sepanjang itu); tanpa pemisah berarti
    tak terbaca dan dinilai bersih. Selain akses field langsung
    (termasuk rantai metode string di atasnya), field di posisi
    nilai CABANG TERNARY di dalam RHS ikut tercemar (`const n =
    cond ? it.name : ''` — dinilai varian ketat _nilai_mengalir;
    argumen pemanggil tak dikenal di dalam cabang itu tetap
    dihitung, mis. `cond ? String(it.name) : ''`). Gabung `+` di
    dalam RHS alias SENGAJA tak dihitung — KECUALI gabung dengan
    literal KOSONG (`it.name + ''`, issue #2148): di dalam RHS,
    `FIELD + literal` adalah idiom angka (`meta = it.itemCount +
    ' item'`, `resume = … ? … : 0`) yang tak bisa dibedakan dari
    gabung string tanpa info tipe — menuduhnya membanjiri temuan
    palsu di kode hidup (remote.src.html:3677, :4421). Literal
    kosong tak punya isi angka untuk dibedakan, jadi ia koersi
    string dan dihitung. Interpolasi template (`` `x${it.name}` ``,
    issue #2148) dan pemanggil tak dikenal yang argumennya data
    server (`getName(it)`, issue #2148) ikut dihitung. Yang tetap
    bersih: field sebagai kondisi/perbandingan/`&&`, `.length`,
    kunci subskrip (`arr[it.token]`), dan argumen pemanggil aman.
    """
    # Batas RHS (issue #2148): ';' atau ',' pertama di kedalaman
    # kurung 0 (batas 200 karakter — penugasan sederhana tak
    # sepanjang itu); tanpa pemisah berarti tak terbaca dan dinilai
    # bersih. Koma di dalam kurung pemanggil/literal (`foo(bar,
    # it.name)`, `[a, b]`, `{a: 1, b: 2}`) bukan pemisah deklarator —
    # tanpa ini argumen kedua pemanggil tak dikenal terpotong dan
    # tak ternilai.
    akhir = min(len(teks), pos + 200)
    dalam = 0
    for i in range(pos, min(len(teks), pos + 200)):
        ch = teks[i]
        if ch in "([{":
            dalam += 1
        elif ch in ")]}":
            dalam = max(0, dalam - 1)
        elif dalam == 0 and ch in ";,":
            akhir = i
            break
    mentah = teks[pos:akhir]
    rhs = mentah.strip()
    if not rhs:
        return False
    # Offset absolut awal [rhs] (sesudah spasi depan yang di-strip)
    # — dipakai menilai riwayat alias di dalam argumen pemanggil.
    geser = pos + (len(mentah) - len(mentah.lstrip()))
    if _XSS_NILAI_TERCEMAR_RE.match(rhs) is not None:
        return True
    cocok = _XSS_IDENT_RE.fullmatch(rhs)
    if cocok is not None:
        return _alias_tercemar_sebelum(peta, cocok.group(0), batas)
    # Elemen array (issue #2221): `v = a[0]` atas alias array yang
    # tercemar — elemennya adalah string server itu sendiri, jadi
    # `v` tercemar; begitu pula rantai dua lompatan (`w = v`)
    # yang dinilai lewat cabang alias di atas. Bentuk yang
    # diterima: pengenal + satu subskrip atau lebih, lalu akhir
    # RHS (opsional dibungkus kurung) atau rantai metode string
    # di atas elemen (`.toUpperCase()`); gabung `+` sesudahnya
    # jatuh ke logika umum di bawah (sengaja tak dihitung, sama
    # seperti RHS alias lain).
    inti_sub = rhs[1:].lstrip() if rhs.startswith("(") else rhs
    cocok_sub = _XSS_IDENT_RE.match(inti_sub)
    if cocok_sub is not None:
        j = cocok_sub.end()
        ada_sub = False
        while True:
            k = j
            while k < len(inti_sub) and inti_sub[k] in " \t":
                k += 1
            if k < len(inti_sub) and inti_sub[k] == "[":
                tutup = _akhir_subskrip(inti_sub, k)
                if tutup is None:
                    break
                j = tutup + 1
                ada_sub = True
                continue
            break
        if ada_sub:
            sisa = inti_sub[j:].strip()
            if sisa == "" or sisa == ")":
                if _alias_tercemar_sebelum(peta, cocok_sub.group(0), batas):
                    return True
            else:
                # Rantai metode string di atas elemen — tiap
                # metode wajib dari daftar string dan diikuti
                # `(`; sesudah rantai hanya boleh akhir / `)`.
                m = j
                rantai_ok = True
                while True:
                    while m < len(inti_sub) and inti_sub[m] in " \t":
                        m += 1
                    if inti_sub.startswith("?.", m):
                        m += 2
                    elif m < len(inti_sub) and inti_sub[m] == ".":
                        m += 1
                    else:
                        break
                    cocok_metode = _XSS_IDENT_RE.match(inti_sub, m)
                    if cocok_metode is None:
                        rantai_ok = False
                        break
                    if cocok_metode.group(0) not in _XSS_METODE_STRING_SET:
                        rantai_ok = False
                        break
                    m = cocok_metode.end()
                    while m < len(inti_sub) and inti_sub[m] in " \t":
                        m += 1
                    if m >= len(inti_sub) or inti_sub[m] != "(":
                        rantai_ok = False
                        break
                    sesudah_kurung = _lewati_kurung(inti_sub, m)
                    if sesudah_kurung is None:
                        rantai_ok = False
                        break
                    m = sesudah_kurung
                if rantai_ok and m < len(inti_sub):
                    sisa_rantai = inti_sub[m:].strip()
                    if sisa_rantai not in ("", ")"):
                        rantai_ok = False
                if rantai_ok and _alias_tercemar_sebelum(
                    peta, cocok_sub.group(0), batas
                ):
                    return True
    # Literal array (issue #2185): `const a = [it.name]` — elemen
    # array adalah NILAI, jadi field/alias tercemar di dalamnya
    # mencemari `a` sebagai array; pemakaian `a[0]` di sink dinilai
    # lewat peta (lintasan sink sudah menganggap `a[0]` mengalir
    # bila `a` tercemar — lihat _rhs_xss_tercemar). Loop field di
    # bawah memakai cabang_saja=True sehingga `[`/` ,` di depannya
    # mem-veto — di sini dipakai varian longgar (alias=True,
    # cabang_saja=False) supaya elemen mengalir; kunci subskrip
    # (`[arr[it.token]]` — `[` berpenerima) tetap tertolak lewat
    # _telusur_mundur_nilai, begitu pula `.length`/kondisi lewat
    # veto maju. Pengenal telanjang penerima server (`[it]`) SENGAJA
    # tak dihitung: objek utuh dicoerce jadi "[object Object]",
    # bukan string server — selaras alias `const n = it` yang juga
    # bersih. Spread (`[...it.names]`) ikut mengalir: elemennya
    # adalah isi array string itu sendiri. Bila tak ada elemen yang
    # mengalir, penilaian lanjut ke bawah (`[getName(it)]` ditutup
    # cabang pemanggil tak dikenal).
    inti = rhs[1:].lstrip() if rhs.startswith("(") else rhs
    if inti.startswith("["):
        for pola in (_XSS_FIELD_TITIK_RE, _XSS_FIELD_KURUNG_RE):
            for cocok in pola.finditer(rhs):
                if rhs[max(0, cocok.start() - 3) : cocok.start()] == "...":
                    if _cek_maju_nilai(rhs, cocok.end(), True, False):
                        return True
                    continue
                if _nilai_mengalir(rhs, cocok.start(), cocok.end(), True, False):
                    return True
        for cocok in _XSS_IDENT_RE.finditer(rhs):
            nama = cocok.group(0)
            sebelum = cocok.start() - 1
            if sebelum >= 0 and rhs[sebelum] == ".":
                continue  # nama properti (`x.n`), bukan pengenal nilai
            sesudah = cocok.end()
            while sesudah < len(rhs) and rhs[sesudah] in " \t\r\n":
                sesudah += 1
            if sesudah < len(rhs) and rhs[sesudah] == "(":
                continue  # nama pemanggil (`foo(`), bukan nilai
            if sesudah < len(rhs) and rhs[sesudah] == ".":
                continue  # penerima akses field — sudah dinilai di atas
            if rhs.startswith("?.", sesudah):
                continue  # penerima `?.` — sudah dinilai di atas
            if sesudah < len(rhs) and rhs[sesudah] == "[":
                continue  # penerima subskrip (`arr[0]`) — bukan nilai
            if rhs.startswith(("==", "!=", ">=", "<=", "&&"), sesudah):
                continue  # kondisi/perbandingan — nilainya tak mengalir
            if sesudah < len(rhs) and rhs[sesudah] in "><":
                continue
            if sesudah < len(rhs) and rhs[sesudah] == "?":
                if not rhs.startswith("??", sesudah):
                    continue  # kondisi ternary — bukan nilai
            if not _alias_tercemar_sebelum(peta, nama, geser + cocok.start()):
                continue
            if _nilai_mengalir(rhs, cocok.start(), cocok.end(), True, False):
                return True
    for pola in (_XSS_FIELD_TITIK_RE, _XSS_FIELD_KURUNG_RE):
        for cocok in pola.finditer(rhs):
            if _nilai_mengalir(rhs, cocok.start(), cocok.end(), True, True):
                return True
    # Gabung literal kosong (issue #2148): `it.name + ''` adalah
    # koersi string — dinilai lewat rentang gabung utuh supaya veto
    # maju (perbandingan sesudahnya) tetap berlaku.
    for cocok in _XSS_GABUNG_KOSONG_RE.finditer(rhs):
        if _nilai_mengalir(rhs, cocok.start(), cocok.end(), True, True):
            return True
    # Interpolasi template (issue #2148): `` `x${it.name}` `` —
    # dinilai lewat rentang template utuh (bukan fieldnya saja,
    # supaya `==` sesudah template tetap mem-veto).
    for cocok_tpl in _XSS_TEMPLATE_RE.finditer(rhs):
        isi = cocok_tpl.group(0)
        if "${" not in isi:
            continue
        for pola in (_XSS_FIELD_TITIK_RE, _XSS_FIELD_KURUNG_RE):
            if pola.search(isi) is None:
                continue
            if _nilai_mengalir(rhs, cocok_tpl.start(), cocok_tpl.end(), True, True):
                return True
            break
    # Pemanggil tak dikenal (issue #2148): `getName(it)` — objek
    # server diteruskan utuh; hasilnya dianggap string server.
    # Sejak #2221, pemanggilan fungsi yang mengembalikan data
    # server ikut dinilai lewat [kembali_tercemar] (lihat
    # _panggilan_mengalir).
    for cocok in _XSS_PANGGIL_RE.finditer(rhs):
        if _panggilan_mengalir(rhs, cocok, peta, geser, True, kembali_tercemar):
            return True
    return False


def _nama_ikat_copot(isi: str, awal_isi: int) -> list[tuple[str, int]]:
    """(nama_ikat, offset_absolut) tiap properti tingkat-atas di [isi]
    (isi kurung kurawal destructuring, issue #2148) — rename `b: c`
    mengikat `c`, default `a = ...` mengikat `a`, rest `...r`
    mengikat `r`. Destructuring bersarang tak diurai (residu).
    """
    hasil: list[tuple[str, int]] = []
    posisi = 0
    for bagian in isi.split(","):
        awal_bagian = posisi
        posisi += len(bagian) + 1
        bagian = bagian.strip()
        if not bagian:
            continue
        if bagian.startswith("..."):
            cari_dari = 3
            nama = bagian[3:].split("=")[0].strip()
        elif ":" in bagian:
            cari_dari = bagian.index(":") + 1
            nama = bagian.split(":", 1)[1].split("=")[0].strip()
        else:
            cari_dari = 0
            nama = bagian.split("=")[0].strip()
        if _XSS_IDENT_RE.fullmatch(nama) is None:
            continue
        geser = bagian.find(nama, cari_dari)
        if geser < 0:
            continue
        hasil.append((nama, awal_isi + awal_bagian + geser))
    return hasil


def _nama_ikat_copot_array(
    isi: str, awal_isi: int
) -> list[tuple[str, int, int, bool]]:
    """(nama_ikat, offset_absolut, indeks, adalah_rest) tiap elemen
    tingkat-atas di [isi] (isi kurung siku destructuring array,
    issue #2221) — posisi DIHITUNG termasuk lubang (`,,` menggeser
    indeks) dan pola bersarang (`[a, [b]]` menempati satu posisi
    tanpa mengikat); default `a = ...` mengikat `a`, rest `...r`
    mengikat `r` pada posisinya dengan flag rest (ia menerima
    SISA elemen, bukan satu elemen). Cerminan _nama_ikat_copot
    dengan posisi, bukan sekadar nama.
    """
    hasil: list[tuple[str, int, int, bool]] = []
    posisi = 0
    indeks = 0
    for bagian in isi.split(","):
        awal_bagian = posisi
        posisi += len(bagian) + 1
        bagian = bagian.strip()
        if not bagian:
            indeks += 1
            continue
        if bagian.startswith("[") or bagian.startswith("{"):
            # Pola bersarang: menempati posisi, tak diurai.
            indeks += 1
            continue
        if bagian.startswith("..."):
            cari_dari = 3
            nama = bagian[3:].split("=")[0].strip()
            adalah_rest = True
        else:
            cari_dari = 0
            nama = bagian.split("=")[0].strip()
            adalah_rest = False
        if _XSS_IDENT_RE.fullmatch(nama) is None:
            indeks += 1
            continue
        geser = bagian.find(nama, cari_dari)
        if geser < 0:
            indeks += 1
            continue
        hasil.append(
            (nama, awal_isi + awal_bagian + geser, indeks, adalah_rest)
        )
        indeks += 1
    return hasil


def _pisah_elemen_array(
    isi: str, geser: int
) -> list[tuple[str, int]]:
    """[(elemen, geser_absolut)] — pisah koma tingkat-atas [isi]
    (teks di dalam kurung siku literal array, sudah terblanko),
    sadar kurung/kurawal/siku bersarang (issue #2221). Dipakai
    menilai tiap elemen literal array pada destructuring array
    dan penerima `.forEach(`.
    """
    hasil: list[tuple[str, int]] = []
    dalam = 0
    awal = 0
    for i, ch in enumerate(isi):
        if ch in "([{":
            dalam += 1
        elif ch in ")]}":
            dalam -= 1
        elif ch == "," and dalam == 0:
            hasil.append((isi[awal:i], geser + awal))
            awal = i + 1
    hasil.append((isi[awal:], geser + awal))
    return hasil


def _elemen_array_tercemar(
    elemen: str,
    peta: dict[str, list[tuple[int, bool, int]]],
    geser: int,
    kembali_tercemar: frozenset | None = None,
) -> bool:
    """Apakah satu elemen literal array [elemen] (teks terblanko,
    sudah di-strip) membawa data server sebagai nilai (issue
    #2221) — cerminan cabang literal-array di _nilai_xss_alias:
    akses field yang mengalir, alias tercemar, spread atas
    keduanya (`...it.names`, `...a`), dan pemanggilan tak
    dikenal yang argumennya data server (termasuk pemanggilan
    fungsi yang mengembalikan data server). Interpolasi template
    di dalam elemen tak dinilai — residu.
    """
    elemen = elemen.strip()
    if elemen.startswith("..."):
        elemen = elemen[3:].lstrip()
        geser += 3
    if not elemen:
        return False
    for pola in (_XSS_FIELD_TITIK_RE, _XSS_FIELD_KURUNG_RE):
        for cocok in pola.finditer(elemen):
            if _nilai_mengalir(elemen, cocok.start(), cocok.end(), True, False):
                return True
    for cocok in _XSS_IDENT_RE.finditer(elemen):
        nama = cocok.group(0)
        sebelum = cocok.start() - 1
        if sebelum >= 0 and elemen[sebelum] == ".":
            continue  # nama properti (`x.n`), bukan pengenal nilai
        sesudah = cocok.end()
        while sesudah < len(elemen) and elemen[sesudah] in " \t\r\n":
            sesudah += 1
        if sesudah < len(elemen) and elemen[sesudah] == "(":
            continue  # nama pemanggil (`foo(`), bukan nilai
        if sesudah < len(elemen) and elemen[sesudah] == ".":
            continue  # penerima akses field — sudah dinilai di atas
        if elemen.startswith("?.", sesudah):
            continue  # penerima `?.` — sudah dinilai di atas
        if sesudah < len(elemen) and elemen[sesudah] == "[":
            continue  # penerima subskrip (`arr[0]`) — bukan nilai
        if elemen.startswith(("==", "!=", ">=", "<=", "&&"), sesudah):
            continue  # kondisi/perbandingan — nilainya tak mengalir
        if sesudah < len(elemen) and elemen[sesudah] in "><":
            continue
        if sesudah < len(elemen) and elemen[sesudah] == "?":
            if not elemen.startswith("??", sesudah):
                continue  # kondisi ternary — bukan nilai
        if not _alias_tercemar_sebelum(peta, nama, geser + cocok.start()):
            continue
        if _nilai_mengalir(elemen, cocok.start(), cocok.end(), True, False):
            return True
    for cocok in _XSS_PANGGIL_RE.finditer(elemen):
        if _panggilan_mengalir(elemen, cocok, peta, geser, True, kembali_tercemar):
            return True
    return False


def _sumber_array_tercemar(
    rhs: str,
    peta: dict[str, list[tuple[int, bool, int]]],
    geser: int,
    kembali_tercemar: frozenset | None = None,
) -> bool:
    """Apakah sumber destructuring array [rhs] (teks terblanko,
    sudah di-strip, BUKAN literal array) membawa data server
    sebagai satu kesatuan (issue #2221): pengenal alias yang
    tercemar, akses field (termasuk rantai metode lapangan),
    subskrip atas alias tercemar (`a[0]` — elemennya string
    server), atau pemanggilan yang argumennya data server /
    yang mengembalikan data server. Dipakai bila sumbernya
    bukan literal array — di sana tiap nama mengikat sumber
    yang sama, bukan elemen pada posisinya.
    """
    if _XSS_NILAI_TERCEMAR_RE.match(rhs) is not None:
        return True
    cocok = _XSS_IDENT_RE.fullmatch(rhs)
    if cocok is not None:
        return _alias_tercemar_sebelum(peta, cocok.group(0), geser)
    cocok = _XSS_IDENT_RE.match(rhs)
    if cocok is not None:
        nama = cocok.group(0)
        j = cocok.end()
        while j < len(rhs) and rhs[j] in " \t":
            j += 1
        if j < len(rhs) and rhs[j] == "[":
            return _alias_tercemar_sebelum(peta, nama, geser)
        if j < len(rhs) and rhs[j] == "(":
            if kembali_tercemar is not None and nama in kembali_tercemar:
                return True
            cocok_panggil = _XSS_PANGGIL_RE.match(rhs)
            if cocok_panggil is not None and _panggilan_mengalir(
                rhs, cocok_panggil, peta, geser, False, kembali_tercemar
            ):
                return True
    return False


def _kedalaman_pada(teks: str, offset_urut: list[int]) -> dict[int, int]:
    """Kedalaman `{`/`}` (teks terblanko) pada tiap offset di
    [offset_urut] (urut menaik) — sekali sapu, hitungan segmen
    C-cepat (issue #2148: penimpa di dalam blok tak membersihkan
    cemaran). Kurung kurawal di dalam string/komentar sudah
    diblanko; `${...}` template seimbang sendiri.
    """
    hasil: dict[int, int] = {}
    dalam = 0
    sebelum = 0
    for off in offset_urut:
        dalam += teks.count("{", sebelum, off) - teks.count("}", sebelum, off)
        hasil[off] = dalam
        sebelum = off
    return hasil


def _rhs_akumulasi_tercemar(
    teks: str,
    pos: int,
    peta: dict[str, list[tuple[int, bool, int]]],
    batas: int,
    kembali_tercemar: frozenset | None = None,
) -> bool:
    """RHS `+=`/`push(...)` tercemar (issue #2271): gabung `+`
    dengan field di sini adalah akumulasi string (bukan idiom
    angka RHS alias), jadi field yang mengalir sebagai nilai
    mencemari; pembungkus aman tetap bersih."""
    if _nilai_xss_alias(teks, pos, peta, batas, kembali_tercemar):
        return True
    akhir = teks.find(";", pos, pos + 1200)
    if akhir < 0:
        akhir = min(len(teks), pos + 1200)
    rhs = teks[pos:akhir]
    for pola in (_XSS_FIELD_TITIK_RE, _XSS_FIELD_KURUNG_RE):
        for cocok in pola.finditer(rhs):
            if _field_mengalir_dalam_argumen(rhs, cocok.start(), cocok.end()):
                return True
    for cocok in _XSS_IDENT_RE.finditer(rhs):
        if cocok.start() > 0 and rhs[cocok.start() - 1] == ".":
            continue
        if _alias_tercemar_sebelum(peta, cocok.group(0), pos + cocok.start()):
            if _field_mengalir_dalam_argumen(rhs, cocok.start(), cocok.end()):
                return True
    return False


def _peta_xss_alias(
    teks_terblanko: str,
    kembali_tercemar: frozenset | None = None,
) -> dict[str, list[tuple[int, bool, int]]]:
    """nama -> [(offset_penugasan, tercemar, kedalaman)] untuk
    penugasan sederhana + destructuring di berkas (issue #2119,
    #2148). Nilai dihitung saat penugasan dibaca, dari penugasan
    SEBELUMNYA saja (tekstual, per berkas — bukan per cakupan, sama
    seperti lintasan variabel #2103): penugasan ulang menimpa, alias
    satu lompatan (`const m = n`) ikut terbaca, dan penugasan di
    dalam string/komentar dilewati lewat teks terblanko.
    Destructuring (`const {name} = it`) mengikat tiap nama atas
    properti sumber data (kecuali nama numerik/boolean, lihat
    #2149). Destructuring array (`const [v] = [it.name]`, issue
    #2221) mengikat tiap nama atas elemen pada posisinya (literal
    array) atau atas sumbernya (pengenal/field/pemanggil yang
    tercemar); [kembali_tercemar] adalah nama fungsi yang
    mengembalikan data server (lihat _peta_kembali_tercemar) —
    dipakai menilai RHS yang memanggilnya.
    """
    peta: dict[str, list[tuple[int, bool, int]]] = {}
    peristiwa: list[tuple[int, str, re.Match[str]]] = []
    for tetapkan in _XSS_ASSIGN_RE.finditer(teks_terblanko):
        nama = tetapkan.group(1)
        if nama in ("innerHTML", "outerHTML"):
            continue
        peristiwa.append((tetapkan.start(1), "tugaskan", tetapkan))
    for tambah in _XSS_TAMBAH_RE.finditer(teks_terblanko):
        if tambah.group(1) in ("innerHTML", "outerHTML"):
            continue
        peristiwa.append((tambah.start(1), "tambah", tambah))
    for dorong in _XSS_PUSH_RE.finditer(teks_terblanko):
        peristiwa.append((dorong.start(1), "push", dorong))
    for copot in _XSS_DESTRUCT_RE.finditer(teks_terblanko):
        peristiwa.append((copot.start(), "copot", copot))
    for copot in _XSS_DESTRUCT_ARRAY_RE.finditer(teks_terblanko):
        peristiwa.append((copot.start(), "copot_array", copot))
    peristiwa.sort(key=lambda e: e[0])
    # Kedalaman kurung kurawal pada tiap offset nama (sekali sapu).
    offset_nama: list[int] = []
    for _off, jenis, cocok in peristiwa:
        if jenis in ("tugaskan", "tambah", "push"):
            offset_nama.append(cocok.start(1))
        elif jenis == "copot":
            for _nama, off_nama in _nama_ikat_copot(cocok.group(1), cocok.start(1)):
                offset_nama.append(off_nama)
        else:
            for _nama, off_nama, _indeks, _rest in _nama_ikat_copot_array(
                cocok.group(1), cocok.start(1)
            ):
                offset_nama.append(off_nama)
    kedalaman = _kedalaman_pada(teks_terblanko, sorted(set(offset_nama)))
    for _off, jenis, cocok in peristiwa:
        if jenis in ("tambah", "push"):
            nama = cocok.group(1)
            awal_nama = cocok.start(1)
            tercemar = _alias_tercemar_sebelum(peta, nama, awal_nama) or (
                _rhs_akumulasi_tercemar(
                    teks_terblanko, cocok.end(), peta, awal_nama,
                    kembali_tercemar,
                )
            )
            peta.setdefault(nama, []).append(
                (awal_nama, tercemar, kedalaman.get(awal_nama, 0))
            )
            continue
        if jenis == "tugaskan":
            nama = cocok.group(1)
            awal_nama = cocok.start(1)
            tercemar = _nilai_xss_alias(
                teks_terblanko, cocok.end(), peta, awal_nama, kembali_tercemar
            )
            peta.setdefault(nama, []).append(
                (awal_nama, tercemar, kedalaman.get(awal_nama, 0))
            )
            continue
        if jenis == "copot_array":
            # Destructuring array (issue #2221): baca RHS sampai
            # ';' atau ',' kedalaman 0 (batas 200 karakter —
            # sama seperti _nilai_xss_alias; koma di dalam
            # literal array bukan pemisah).
            awal_isi = cocok.start(1)
            akhir_cocok = cocok.end()
            akhir = min(len(teks_terblanko), akhir_cocok + 200)
            dalam = 0
            for i in range(akhir_cocok, min(len(teks_terblanko), akhir_cocok + 200)):
                ch = teks_terblanko[i]
                if ch in "([{":
                    dalam += 1
                elif ch in ")]}":
                    dalam = max(0, dalam - 1)
                elif dalam == 0 and ch in ";,":
                    akhir = i
                    break
            potong = teks_terblanko[akhir_cocok:akhir]
            awal_rhs = akhir_cocok + (len(potong) - len(potong.lstrip()))
            rhs = potong.strip()
            if not rhs:
                continue
            ikatan = _nama_ikat_copot_array(cocok.group(1), awal_isi)
            if not ikatan:
                continue
            inti = rhs[1:].lstrip() if rhs.startswith("(") else rhs
            if inti.startswith("["):
                # Awal literal array: tanpa kurung pembungkus ia
                # sama dengan awal RHS; dengan kurung, sesudah
                # `(` + spasi.
                if rhs.startswith("("):
                    awal_inti = awal_rhs + 1
                    while (
                        awal_inti < len(teks_terblanko)
                        and teks_terblanko[awal_inti] in " \t"
                    ):
                        awal_inti += 1
                else:
                    awal_inti = awal_rhs
                tutup = _akhir_subskrip(teks_terblanko, awal_inti)
                if tutup is None:
                    continue
                tercemar_elemen = [
                    _elemen_array_tercemar(
                        elemen, peta, geser, kembali_tercemar
                    )
                    for elemen, geser in _pisah_elemen_array(
                        teks_terblanko[awal_inti + 1 : tutup], awal_inti + 1
                    )
                ]
                for nama, off_nama, indeks, adalah_rest in ikatan:
                    if _nama_field_nonstring(nama):
                        continue
                    if adalah_rest:
                        tercemar = any(tercemar_elemen[indeks:])
                    else:
                        tercemar = (
                            tercemar_elemen[indeks]
                            if indeks < len(tercemar_elemen)
                            else False
                        )
                    peta.setdefault(nama, []).append(
                        (off_nama, tercemar, kedalaman.get(off_nama, 0))
                    )
                continue
            tercemar = _sumber_array_tercemar(
                rhs, peta, awal_rhs, kembali_tercemar
            )
            for nama, off_nama, _indeks, _rest in ikatan:
                if _nama_field_nonstring(nama):
                    continue
                peta.setdefault(nama, []).append(
                    (off_nama, tercemar, kedalaman.get(off_nama, 0))
                )
            continue
        # Destructuring: sumber harus objek data (pengenal/rantai,
        # bukan pemanggilan/literal); tiap nama ikat tercemar.
        awal_isi = cocok.start(1)
        akhir_cocok = cocok.end()
        akhir = min(len(teks_terblanko), akhir_cocok + 200)
        for pemisah in (";", ","):
            temu = teks_terblanko.find(pemisah, akhir_cocok, akhir_cocok + 200)
            if temu >= 0:
                akhir = min(akhir, temu)
        sumber = teks_terblanko[akhir_cocok:akhir].strip()
        if _XSS_SUMBER_COPOT_RE.fullmatch(sumber) is None:
            continue
        for nama, off_nama in _nama_ikat_copot(cocok.group(1), awal_isi):
            if _nama_field_nonstring(nama):
                continue
            peta.setdefault(nama, []).append(
                (off_nama, True, kedalaman.get(off_nama, 0))
            )
    for riwayat in peta.values():
        riwayat.sort(key=lambda e: e[0])
    return peta


def _lewati_kurung(rhs: str, pos: int) -> int | None:
    """Posisi sesudah ')' pasangan dari '(' di [pos], atau None bila
    tak berpasangan. String sudah diblanko, jadi kurung di dalam
    literal tak mengacaukan hitungan.
    """
    kedalaman = 0
    while pos < len(rhs):
        if rhs[pos] == "(":
            kedalaman += 1
        elif rhs[pos] == ")":
            kedalaman -= 1
            if kedalaman == 0:
                return pos + 1
        pos += 1
    return None


def _lewati_suku_maju(rhs: str, pos: int) -> int | None:
    """Lewati satu suku ekspresi mulai [pos] (spasi di depan
    diabaikan); kembalikan posisi sesudah suku, atau None bila
    bukan suku. Suku: pengenal + rantai `.prop`/`?.prop`/`[..]`/
    `(...)`, literal angka, kurung kelompok, atau string yang
    sudah diblanko (tampil sebagai spasi, jadi ujungnya adalah
    akhir/`)`/`,`/`;`).
    """
    while pos < len(rhs) and rhs[pos] in " \t\r\n":
        pos += 1
    if pos >= len(rhs):
        return pos
    c = rhs[pos]
    if c in ")];,":
        return pos
    if c in "'\"`":
        # Literal string (isi sudah diblanko; kutip penutup pertama
        # menutupnya — tak ada escape hidup di dalam isi blanko).
        akhir = rhs.find(c, pos + 1)
        if akhir < 0:
            return None
        return akhir + 1
    if c == "(":
        return _lewati_kurung(rhs, pos)
    if c.isdigit():
        cocok = re.match(r"\d+(?:\.\d+)?", rhs[pos:])
        return pos + cocok.end() if cocok else None
    if not _karakter_ident(c):
        return None
    cocok = _XSS_IDENT_RE.match(rhs, pos)
    pos = cocok.end()
    while True:
        simpan = pos
        while pos < len(rhs) and rhs[pos] in " \t\r\n":
            pos += 1
        if pos + 1 < len(rhs) and rhs[pos] == "?" and rhs[pos + 1] == ".":
            pos += 2
            cocok2 = _XSS_IDENT_RE.match(rhs, pos)
            if cocok2 is None:
                return None
            pos = cocok2.end()
            continue
        if pos < len(rhs) and rhs[pos] == ".":
            pos += 1
            cocok2 = _XSS_IDENT_RE.match(rhs, pos)
            if cocok2 is None:
                return None
            pos = cocok2.end()
            continue
        if pos < len(rhs) and rhs[pos] == "[":
            akhir = rhs.find("]", pos)
            if akhir < 0:
                return None
            pos = akhir + 1
            continue
        if pos < len(rhs) and rhs[pos] == "(":
            sesudah = _lewati_kurung(rhs, pos)
            if sesudah is None:
                return None
            pos = sesudah
            continue
        return simpan


def _cek_rantai_mengalir(rhs: str, p: int) -> bool:
    """Sesudah `||`/`??` di [p]: telusuri rantai `||`/`??`/`&&` +
    operan; True bila nilai rantai mengalir ke sink, False bila
    rantai itu kondisi ternary/perbandingan — diikuti `?`,
    `==`/`!=`/`>`/`<` sesudah operan terakhir, atau sesudah
    kurung tutup yang membungkusnya (`(A || B) ? ICONS : ICONS`
    adalah kondisi, bukan nilai).
    """
    while True:
        while p < len(rhs) and rhs[p] in " \t\r\n":
            p += 1
        if p >= len(rhs):
            return True
        if rhs[p] == "?":
            return False
        if rhs[p] in ":,;+":
            return True
        if rhs[p] == ")":
            p += 1
            continue
        if rhs[p] in "><=":
            return False
        if rhs[p] == "!":
            return False
        if rhs.startswith("||", p) or rhs.startswith("??", p) or rhs.startswith("&&", p):
            p += 2
            continue
        if rhs[p] == "|":
            return False
        sesudah = _lewati_suku_maju(rhs, p)
        if sesudah is None or sesudah <= p:
            return False
        p = sesudah


def _cek_metode_sesudah(rhs: str, p: int, alias: bool) -> bool:
    """Sesudah '.'/'?.' di [p]: True bila pemanggilan metode yang
    nilainya mengalir. Untuk field (alias=False), metode apa pun
    mengalir — cerminan cabang `=` pola lama yang menembak
    `it.name.toUpperCase()` lewat cocok awalan. Untuk alias
    (alias=True), hanya metode string yang terbukti mempertahankan
    isi string (`toUpperCase`, `trim`, `slice`-nya string, …):
    penerima alias bisa array/angka (`videos.map(...)`,
    `resume.toFixed(2)`) yang nilainya tak mengalir sebagai
    string — metode di luar daftar (termasuk `.length` dan
    properti polos) mengembalikan False.
    """
    while p < len(rhs) and rhs[p] in " \t\r\n":
        p += 1
    cocok = _XSS_IDENT_RE.match(rhs, p)
    if cocok is None:
        return False
    nama = cocok.group(0)
    if nama == "length":
        return False
    if alias and nama not in _XSS_METODE_STRING_SET:
        return False
    sesudah = cocok.end()
    while sesudah < len(rhs) and rhs[sesudah] in " \t\r\n":
        sesudah += 1
    return sesudah < len(rhs) and rhs[sesudah] == "("


def _cek_maju_nilai(rhs: str, akhir: int, alias: bool = False, cabang_saja: bool = False) -> bool:
    """Veto maju: apakah akses field/alias yang berakhir di [akhir]
    berdiri sebagai NILAI (bukan kondisi, lanjutan rantai, atau
    perbandingan)? Tanpa veto ini, field kondisi
    (`mmVideo.muted ? …`, `it.name == 'x' ? …`, `it.name && …`)
    ikut tertuduh. [cabang_saja] (hanya untuk RHS alias): gabung
    `+` sesudah field tak dihitung mengalir — di dalam RHS alias,
    `FIELD + literal` adalah idiom angka (`meta = it.itemCount +
    ' item'`) yang tak bisa dibedakan dari gabung string tanpa
    info tipe.
    """
    p = akhir
    # Kurung tutup pembungkus dilewati dulu: yang dinilai adalah
    # apa yang terjadi pada nilai SESUDAH kurungnya — `(A || B) ?
    # …` adalah kondisi (False), `(it.name) + ''` adalah nilai
    # (True), `(it.name).toUpperCase()` mengalir lewat metode.
    while True:
        while p < len(rhs) and rhs[p] in " \t\r\n":
            p += 1
        if p < len(rhs) and rhs[p] == ")":
            p += 1
            continue
        break
    if p >= len(rhs):
        return True
    dua = rhs[p : p + 2]
    if dua == "?.":
        return _cek_metode_sesudah(rhs, p + 2, alias)
    if rhs[p] == ".":
        return _cek_metode_sesudah(rhs, p + 1, alias)
    if dua in ("==", "!=", ">=", "<=", "&&"):
        return False
    if dua in ("??", "||"):
        return _cek_rantai_mengalir(rhs, p + 2)
    if rhs[p] == "?":
        return False
    if rhs[p] in "><":
        return False
    if rhs[p] == "(":
        return False
    if rhs[p] == "+":
        return not cabang_saja
    if rhs[p] in "-*/%":
        return False
    if rhs[p].isalpha() or rhs[p] == "_":
        kata = _XSS_IDENT_RE.match(rhs, p).group(0)
        if kata in ("instanceof", "in"):
            return False
    return True


def _akhir_subskrip(rhs: str, buka: int) -> int | None:
    """Indeks `]` pasangan dari `[` di [buka], atau None bila tak
    berpasangan. Teks sudah terblanko, jadi kurung siku di dalam
    literal string tak mengacaukan hitungan."""
    dalam = 0
    for i in range(buka, len(rhs)):
        if rhs[i] == "[":
            dalam += 1
        elif rhs[i] == "]":
            dalam -= 1
            if dalam == 0:
                return i
    return None


def _telusur_mundur_nilai(
    rhs: str, awal: int, alias: bool, cabang_saja: bool = False,
    adalah_panggilan: bool = False,
) -> bool:
    """Telusuri mundur dari awal akses field/alias di [awal]: True
    bila nilai itu mengalir ke sink (cabang ternary, nilai utuh,
    kanan `??`/`&&`/`||`, argumen pemanggil tak dikenal, atau —
    hanya untuk alias — gabungan `+`/`,`/interpolasi/elemen
    array). Kurung kelompok transparan, begitu pula pemanggil tak
    dikenal yang membungkus (nilainya mengalir keluar, kecuali
    bila di luarnya ada pemanggil aman). Field sesudah `+`/`,`
    /`${`/`[` dikembalikan False: posisi itu sudah ditutup
    alternatif regex aturan lama (gabung telanjang/interpolasi/
    join) — kecuali bentuk berkurungnya yang tetap buta (residu
    yang diakui). Pengenal di dalam `[...]` yang didahului
    penerima (`x[n]`, `a[0][n]`, `foo()[n]`) adalah KUNCI subskrip,
    bukan nilai — selalu False. [cabang_saja] (hanya untuk RHS
    alias): gabungan `+`/`,`/interpolasi/elemen array juga
    dikembalikan False (lihat _nilai_xss_alias). PENGECUALIAN
    (issue #2221): bila yang ditelusur adalah PEMANGGILAN
    ([adalah_panggilan]), elemen array TETAP mengalir — premis
    veto di atas tak berlaku untuknya, karena regex lama tak bisa
    melihat argumen pemanggil (`[getName(it)]` tak tertuduh
    regex, sementara `[it.name]` tertuduh).
    """
    p = _pos_nonspasi_mundur(rhs, awal - 1)
    # Kurung kelompok yang dilintasi (issue #2148): `'<b>' + (it.name)`
    # — pola regex aturan lama tak bisa melihat field di dalam kurung,
    # jadi asumsi "posisi sesudah `+` sudah ditutup regex" gugur
    # begitu satu kurung kelompok dilintasi; gabung/`, `/`${`/elemen
    # array di luar kurung itu mengalir. Pemanggil aman tetap mem-veto
    # di cabangnya sendiri (`escapeHtml((it.name))` bersih).
    lintas_kurung = False
    while True:
        if p < 0:
            return True
        c = rhs[p]
        if c == "?" or c == ":":
            return True
        if c == "=":
            # `=` di awal RHS pasti sisa `==`/`===` (sink sudah
            # menelan `=` penugasannya) — perbandingan, bukan nilai.
            if p == 0 or rhs[p - 1] in "=!<>":
                return False
            return True
        if c == "&" and p > 0 and rhs[p - 1] == "&":
            return True
        if c == "|" and p > 0 and rhs[p - 1] == "|":
            return True
        if c == "(":
            q = _pos_nonspasi_mundur(rhs, p - 1)
            if q >= 0 and _karakter_ident(rhs[q]):
                r = q
                while r >= 0 and _karakter_ident(rhs[r]):
                    r -= 1
                nama = rhs[r + 1 : q + 1]
                if nama in _XSS_PEMBUNGKUS_AMAN:
                    return False
                p = _pos_nonspasi_mundur(rhs, r)
                continue
            lintas_kurung = True
            p = _pos_nonspasi_mundur(rhs, p - 1)
            continue
        if c == "[":
            q = _pos_nonspasi_mundur(rhs, p - 1)
            if q >= 0 and (_karakter_ident(rhs[q]) or rhs[q] in "])"):
                return False
            # Subskrip atas literal array (issue #2216): `[it.name][0]`
            # — elemennya diekstrak langsung oleh subskrip sesudah
            # kurung tutup literalnya, jadi field itu mengalir sebagai
            # nilai (bukan elemen array yang menunggu `.join(` seperti
            # cabang regex aturan lama). Berlaku juga di RHS alias:
            # nilai aliasnya persis field itu.
            tutup = _akhir_subskrip(rhs, p)
            if tutup is not None:
                sesudah = tutup + 1
                while sesudah < len(rhs) and rhs[sesudah] in " \t\r\n":
                    sesudah += 1
                if sesudah < len(rhs) and rhs[sesudah] == "[":
                    return True
            if lintas_kurung:
                return True
            if cabang_saja and not adalah_panggilan:
                return False
            return alias
        if c in "+," or (c == "{" and p > 0 and rhs[p - 1] == "$"):
            if lintas_kurung:
                return True
            if cabang_saja:
                return False
            return alias
        if c == ".":
            # Hanya tercapai sesudah melintasi pemanggil metode
            # (`x.foo((it.name))`): field adalah argumen pemanggil
            # tak dikenal — tanpa kurung kelompok, pola regex aturan
            # lama sudah menutup bentuk ini (`foo(it.name)`).
            return lintas_kurung
        return False


def _nilai_mengalir(rhs: str, awal: int, akhir: int, alias: bool, cabang_saja: bool = False) -> bool:
    """Apakah akses field (alias=False) atau alias tercemar
    (alias=True) di rhs[awal:akhir] mengalir sebagai nilai ke
    sink — veto maju dulu (kondisi/lanjutan/perbandingan), lalu
    telusur mundur (cabang ternary/nilai utuh/argumen).
    [cabang_saja] membatasi penilaian ke posisi cabang ternary
    saja (dipakai RHS alias — lihat _nilai_xss_alias).
    """
    if not _cek_maju_nilai(rhs, akhir, alias, cabang_saja):
        return False
    return _telusur_mundur_nilai(rhs, awal, alias, cabang_saja)


def _field_mengalir_dalam_argumen(arg: str, awal: int, akhir: int) -> bool:
    """Veto untuk akses field di dalam daftar argumen pemanggil tak
    dikenal (issue #2148): field sebagai nilai argumen mengalir
    (`getName(it.name)`, gabung di dalam argumen, cabang ternary di
    dalam argumen); field sebagai kondisi/perbandingan/kunci
    subskrip/`.length`/yang dibungkus pemanggil aman tidak mengalir.
    Cerminan _nilai_mengalir, tapi koma di sini pemisah argumen
    (bukan gabung sink) sehingga selalu bernilai mengalir.
    """
    if not _cek_maju_nilai(arg, akhir, False):
        return False
    p = _pos_nonspasi_mundur(arg, awal - 1)
    if p < 0:
        return True
    c = arg[p]
    if c in "?:,+" or c == "{":
        return True
    if c == "=":
        if p == 0 or arg[p - 1] in "=!<>":
            return False
        return True
    if c == "(":
        q = _pos_nonspasi_mundur(arg, p - 1)
        if q >= 0 and _karakter_ident(arg[q]):
            r = q
            while r >= 0 and _karakter_ident(arg[r]):
                r -= 1
            if arg[r + 1 : q + 1] in _XSS_PEMBUNGKUS_AMAN:
                return False
        return True
    if c == "[":
        q = _pos_nonspasi_mundur(arg, p - 1)
        if q >= 0 and (_karakter_ident(arg[q]) or arg[q] in "])"):
            return False
        return True
    if c == "&" and p > 0 and arg[p - 1] == "&":
        return True
    if c == "|" and p > 0 and arg[p - 1] == "|":
        return True
    return False


def _argumen_mengandung_data(
    arg: str,
    peta: dict[str, list[tuple[int, bool, int]]],
    geser: int,
    kembali_tercemar: frozenset | None = None,
) -> bool:
    """Apakah daftar argumen [arg] (teks terblanko) mengandung data
    server berbentuk string: akses field yang mengalir, pengenal
    penerima server (`it`, `item`, ...), atau alias yang tercemar.
    [geser] adalah offset absolut awal [arg] — dipakai menilai
    riwayat alias sebelum pemakaian. Subskrip telanjang (`arr[0]`)
    sengaja tak dihitung — sama seperti di tingkat sink, ia bukan
    akses field. Sejak #2221, pemanggilan fungsi yang
    mengembalikan data server (`g()` dengan `g` di
    [kembali_tercemar]) ikut dihitung — argumen `f(g())` membawa
    data server ke parameter `f`.
    """
    for pola in (_XSS_FIELD_TITIK_RE, _XSS_FIELD_KURUNG_RE):
        for cocok in pola.finditer(arg):
            if _field_mengalir_dalam_argumen(arg, cocok.start(), cocok.end()):
                return True
    for cocok in _XSS_IDENT_RE.finditer(arg):
        nama = cocok.group(0)
        sebelum = cocok.start() - 1
        if sebelum >= 0 and arg[sebelum] == ".":
            continue  # nama properti (`x.n`), bukan pengenal nilai
        sesudah = cocok.end()
        while sesudah < len(arg) and arg[sesudah] in " \t\r\n":
            sesudah += 1
        if sesudah < len(arg) and arg[sesudah] == "(":
            # Nama pemanggil (`foo(`), bukan nilai — kecuali
            # pemanggilan fungsi yang mengembalikan data server
            # (issue #2221); metode (`obj.g(`) bukan fungsi itu.
            if (
                kembali_tercemar is not None
                and nama in kembali_tercemar
                and not (sebelum >= 0 and arg[sebelum] == ".")
            ):
                return True
            continue
        if sesudah < len(arg) and arg[sesudah] == ".":
            continue  # penerima akses field (`it.name`) — sudah dinilai
        if arg.startswith("?.", sesudah):
            continue  # penerima `?.` — sudah dinilai
        if sesudah < len(arg) and arg[sesudah] == "[":
            continue  # penerima subskrip (`arr[0]`) — bukan field
        # Kondisi/perbandingan — nilai stringnya tidak mengalir.
        if arg.startswith(("==", "!=", ">=", "<=", "&&"), sesudah):
            continue
        if sesudah < len(arg) and arg[sesudah] in "><":
            continue
        if sesudah < len(arg) and arg[sesudah] == "?":
            if not arg.startswith("??", sesudah):
                continue  # kondisi ternary — bukan nilai
        if nama in _XSS_PENERIMA_SERVER:
            return True
        if _alias_tercemar_sebelum(peta, nama, geser + cocok.start()):
            return True
    return False


def _panggilan_mengalir(
    rhs: str,
    cocok: re.Match[str],
    peta: dict[str, list[tuple[int, bool, int]]],
    geser: int,
    cabang_saja: bool = False,
    kembali_tercemar: frozenset | None = None,
) -> bool:
    """Apakah pemanggilan [cocok] di [rhs] mengalir sebagai nilai
    string server (issue #2148): callee BUKAN pembungkus aman dan
    BUKAN kata kunci, bukan konstruktor (`new Foo(it)` — hasilnya
    objek), dan salah satu argumennya mengandung data server
    (akses field yang mengalir, penerima server, atau alias
    tercemar — lihat _argumen_mengandung_data). Posisi pemanggilan
    dinilai seperti alias: veto maju seperti field (metode apa pun
    sesudahnya mengalir), telusur mundur seperti alias (gabung/
    interpolasi mengalir; di dalam RHS alias, gabung tak dihitung
    — [cabang_saja]). Sejak #2221, callee yang namanya ada di
    [kembali_tercemar] (fungsi yang mengembalikan data server,
    lihat _peta_kembali_tercemar) mengalir TANPA argumen
    mengandung data — nilainya sendiri yang tercemar.
    """
    callee = cocok.group(1)
    if callee in _XSS_PEMBUNGKUS_AMAN or callee in _XSS_KATA_KUNCI_JS:
        return False
    sebelum = _pos_nonspasi_mundur(rhs, cocok.start() - 1)
    # Metode (`obj.g(`) bukan fungsi `g` — jalan pintas kembali
    # di bawah tak berlaku untuknya (namanya boleh sama dengan
    # fungsi yang mengembalikan data server, tetapi metodenya
    # belum tentu); argumennya tetap dinilai seperti biasa.
    adalah_metode = sebelum >= 0 and rhs[sebelum] == "."
    if sebelum >= 0 and _karakter_ident(rhs[sebelum]):
        awal_kata = sebelum
        while awal_kata >= 0 and _karakter_ident(rhs[awal_kata]):
            awal_kata -= 1
        if rhs[awal_kata + 1 : sebelum + 1] == "new":
            return False
    buka = rhs.find("(", cocok.end() - 1)
    if buka < 0:
        return False
    sesudah = _lewati_kurung(rhs, buka)
    if sesudah is None:
        return False
    if (
        kembali_tercemar is not None
        and not adalah_metode
        and callee in kembali_tercemar
    ):
        pass  # nilainya sendiri tercemar — tanpa cek argumen
    elif not _argumen_mengandung_data(
        rhs[buka + 1 : sesudah - 1], peta, geser + buka + 1, kembali_tercemar
    ):
        return False
    if not _cek_maju_nilai(rhs, sesudah, False, cabang_saja):
        return False
    # Elemen array tetap mengalir (issue #2221): telusur mundur
    # memakai pengecualian pemanggilan — `[getName(it)]` sebagai
    # RHS alias mencemari aliasnya, sementara veto `+`/`,` di
    # dalam RHS alias tetap berlaku lewat [cabang_saja].
    return _telusur_mundur_nilai(
        rhs, cocok.start(), True, cabang_saja, adalah_panggilan=True
    )


# Callback `.map(...)` yang hasilnya digabung (issue #2216): field di
# dalam argumen callback tak terlihat _nilai_mengalir — telusur
# mundurnya berhenti di `=>` — jadi `.map(i => i.name).join('')`
# lolos total walau hasilnya persis field server yang digabung ke
# sink. Detektor di bawah dipakai _rhs_xss_tercemar.
_MAP_JOIN_RE = re.compile(r"\.map\s*\(")


def _awal_rantai_penerima(rhs: str, pos: int) -> int:
    """Indeks tepat sebelum awal rantai penerima yang berakhir di
    [pos] — mundur melewati segmen `.prop`/`?.prop`, subskrip
    `[..]`, panggilan `(..)`, dan pengenal. Dipakai menilai apakah
    rantai itu dibungkus pemanggil aman di luarnya."""
    p = pos
    while p >= 0:
        ch = rhs[p]
        if ch in " \t\r\n":
            p -= 1
        elif _karakter_ident(ch):
            while p >= 0 and _karakter_ident(rhs[p]):
                p -= 1
        elif ch == "]":
            dalam = 0
            while p >= 0:
                if rhs[p] == "]":
                    dalam += 1
                elif rhs[p] == "[":
                    dalam -= 1
                    if dalam == 0:
                        break
                p -= 1
            p -= 1
        elif ch == ")":
            dalam = 0
            while p >= 0:
                if rhs[p] == ")":
                    dalam += 1
                elif rhs[p] == "(":
                    dalam -= 1
                    if dalam == 0:
                        break
                p -= 1
            p -= 1
        elif ch in ".?":
            p -= 1
        else:
            break
    return p


def _field_di_callback_map(badan: str, awal: int) -> bool:
    """Apakah akses field yang berawal di [awal] dalam [badan] (isi
    argumen callback `.map(...)`) berdiri sebagai nilai yang
    dikembalikan callback — cerminan kecil _telusur_mundur_nilai
    untuk isi callback: sesudah `=>` / `return` / `(`/`+`/`,`/`?`/
    `:` / `&&` / `||` / interpolasi `${` / awal badan mengalir;
    sesudah `(` pemanggil aman dan sebagai kunci subskrip tidak."""
    p = _pos_nonspasi_mundur(badan, awal - 1)
    if p < 0:
        return True
    c = badan[p]
    if c == "(":
        q = _pos_nonspasi_mundur(badan, p - 1)
        if q >= 0 and _karakter_ident(badan[q]):
            r = q
            while r >= 0 and _karakter_ident(badan[r]):
                r -= 1
            if badan[r + 1 : q + 1] in _XSS_PEMBUNGKUS_AMAN:
                return False
        return True
    if c in "+,:":
        return True
    if c == "?":
        return True
    if c == "{":
        return p > 0 and badan[p - 1] == "$"
    if c == ">":
        return p > 0 and badan[p - 1] == "="
    if c == "=":
        if p == 0 or badan[p - 1] in "=!<>":
            return False
        return True
    if c == "[":
        q = _pos_nonspasi_mundur(badan, p - 1)
        if q >= 0 and (_karakter_ident(badan[q]) or badan[q] in "])"):
            return False
        return True
    if c == "&" and p > 0 and badan[p - 1] == "&":
        return True
    if c == "|" and p > 0 and badan[p - 1] == "|":
        return True
    if _karakter_ident(c):
        awal_kata = p
        while awal_kata >= 0 and _karakter_ident(badan[awal_kata]):
            awal_kata -= 1
        return badan[awal_kata + 1 : p + 1] == "return"
    return False


def _map_join_tercemar(rhs: str) -> bool:
    """True bila [rhs] (RHS sink, teks terblanko) memuat
    `.map(callback).join(...)` yang callback-nya mengembalikan akses
    field (issue #2216). `.map` tanpa `.join` tetap bersih (residu —
    hasil map adalah array yang baru mengalir lewat koersi string),
    begitu pula callback yang membungkus field dengan pemanggil aman
    dan rantai `.map` yang dibungkus pemanggil aman di luarnya."""
    for cocok in _MAP_JOIN_RE.finditer(rhs):
        buka = cocok.end() - 1
        sesudah = _lewati_kurung(rhs, buka)
        if sesudah is None:
            continue
        j = sesudah
        while j < len(rhs) and rhs[j] in " \t\r\n":
            j += 1
        if not rhs.startswith(".join", j):
            continue
        k = j + len(".join")
        while k < len(rhs) and rhs[k] in " \t\r\n":
            k += 1
        if k >= len(rhs) or rhs[k] != "(":
            continue
        # Pemanggil aman di luar rantai: `escapeHtml(items.map(...))`
        # — hasilnya diescape, jadi field di dalamnya tak mengalir.
        p = _awal_rantai_penerima(rhs, cocok.start() - 1)
        if p >= 0 and rhs[p] == "(":
            q = _pos_nonspasi_mundur(rhs, p - 1)
            if q >= 0 and _karakter_ident(rhs[q]):
                r = q
                while r >= 0 and _karakter_ident(rhs[r]):
                    r -= 1
                if rhs[r + 1 : q + 1] in _XSS_PEMBUNGKUS_AMAN:
                    continue
        badan = rhs[buka + 1 : sesudah - 1]
        for pola in (_XSS_FIELD_TITIK_RE, _XSS_FIELD_KURUNG_RE):
            for field in pola.finditer(badan):
                if not _cek_maju_nilai(badan, field.end(), False):
                    continue
                if _field_di_callback_map(badan, field.start()):
                    return True
    return False


def _rhs_xss_tercemar(
    rhs: str,
    geser: int,
    peta_alias: dict[str, list[tuple[int, bool, int]]],
    kembali_tercemar: frozenset | None = None,
) -> bool:
    """Apakah RHS sink (teks terblanko sesudah `=`/`+=`) memuat
    akses field di posisi nilai cabang ternary atau alias tercemar
    di posisi nilai (issue #2119). [geser] adalah offset absolut
    awal RHS di berkas — dipakai menilai riwayat alias sebelum
    sink. [kembali_tercemar] adalah nama fungsi yang mengembalikan
    data server (issue #2221) — pemanggilannya dinilai lewat
    _panggilan_mengalir.
    """
    for pola in (_XSS_FIELD_TITIK_RE, _XSS_FIELD_KURUNG_RE):
        for cocok in pola.finditer(rhs):
            if _nilai_mengalir(rhs, cocok.start(), cocok.end(), False):
                return True
    for cocok in _XSS_IDENT_RE.finditer(rhs):
        nama = cocok.group(0)
        if cocok.start() > 0 and rhs[cocok.start() - 1] == ".":
            continue  # nama properti (`x.n`), bukan pengenal nilai
        if not _alias_tercemar_sebelum(peta_alias, nama, geser + cocok.start()):
            continue
        if _nilai_mengalir(rhs, cocok.start(), cocok.end(), True):
            return True
    for cocok in _XSS_PANGGIL_RE.finditer(rhs):
        if _panggilan_mengalir(rhs, cocok, peta_alias, geser, False, kembali_tercemar):
            return True
    # Gabung hasil `.map(...)` (issue #2216): field di dalam
    # callback map tak terlihat loop-loop di atas.
    if _map_join_tercemar(rhs):
        return True
    # join atas alias tercemar (issue #2271): parts.push(it.name)
    # lalu el.innerHTML = parts.join('').
    for cocok in re.finditer(r"([A-Za-z_$][\w$]*)\s*\.\s*join\s*\(", rhs):
        if _alias_tercemar_sebelum(peta_alias, cocok.group(1), geser + cocok.start()):
            return True
    return False


# Definisi fungsi JS (issue #2185): deklarasi `function nama(...)`,
# `const nama = function(...)`, dan panah `const nama = (...) =>` —
# dipakai melacak parameter yang diisi argumen sumber di situs
# panggil lalu dipakai sebagai innerHTML di badan fungsi.
_XSS_FUNGSI_RE = re.compile(
    r"(?:function\s+([A-Za-z_$][\w$]*)\s*\(([^)]*)\))"
    r"|(?:(?:const|let|var)\s+([A-Za-z_$][\w$]*)\s*=\s*(?:async\s+)?"
    r"function\s*\(([^)]*)\))"
    r"|(?:(?:const|let|var)\s+([A-Za-z_$][\w$]*)\s*=\s*(?:async\s+)?"
    r"\(([^)]*)\)\s*=>)"
)
# Grup 1/2 terisi untuk deklarasi `function`, grup 3/4 untuk
# `const f = function`, grup 5/6 untuk panah — lihat
# _analisis_fungsi_param.


def _daftar_param(mentah: str) -> list:
    """Nama parameter tiap posisi (None untuk pola destructuring/
    rest — indeks harus tetap sejajar argumen situs panggil).
    Default (`html = ''`) mengikat nama sebelum `=`.
    """
    hasil: list = []
    for bagian in mentah.split(","):
        bagian = bagian.strip()
        if not bagian or bagian.startswith("..."):
            hasil.append(None)
            continue
        nama = bagian.split("=", 1)[0].strip()
        hasil.append(
            nama if _XSS_IDENT_RE.fullmatch(nama) is not None else None
        )
    return hasil


def _akhir_kurung_biasa(teks: str, buka: int) -> int | None:
    """Posisi `)` pasangan dari `(` di [buka], atau None."""
    dalam = 0
    for i in range(buka, len(teks)):
        if teks[i] == "(":
            dalam += 1
        elif teks[i] == ")":
            dalam -= 1
            if dalam == 0:
                return i
    return None


def _akhir_kurung_kurawal(teks: str, buka: int) -> int | None:
    """Posisi sesudah `}` pasangan dari `{` di [buka], atau None."""
    dalam = 0
    for i in range(buka, len(teks)):
        if teks[i] == "{":
            dalam += 1
        elif teks[i] == "}":
            dalam -= 1
            if dalam == 0:
                return i + 1
    return None


def _pisah_argumen_xss(isi: str) -> list[tuple[str, int]]:
    """[(argumen, geser_di_dalam_isi)] — pisah koma tingkat-atas
    (kurung/kurawal/siku sadar; teks sudah terblanko sehingga koma
    di dalam string tak ada).
    """
    hasil: list[tuple[str, int]] = []
    dalam = 0
    awal = 0
    for i, ch in enumerate(isi):
        if ch in "([{":
            dalam += 1
        elif ch in ")]}":
            dalam -= 1
        elif ch == "," and dalam == 0:
            hasil.append((isi[awal:i], awal))
            awal = i + 1
    hasil.append((isi[awal:], awal))
    return hasil


def _daftar_definisi_fungsi(
    teks: str, butuh_param: bool = True
) -> list[tuple[int, int, str, list, int, int, bool]]:
    """[(awal_def, akhir_def, nama, params, awal_badan, akhir_badan,
    ekspresi)] tiap definisi fungsi di [teks] (teks terblanko) —
    dipakai _analisis_fungsi_param (issue #2185) dan
    _peta_kembali_tercemar (issue #2221). [ekspresi] True untuk
    badan panah tanpa blok (`=> el.innerHTML = html` — badannya
    adalah ekspresi sampai `;` pertama, yang sekaligus nilai
    kembalinya); False untuk badan blok `{ ... }`. Bila
    [butuh_param] True (dipakai analisis parameter), definisi
    tanpa parameter bernama (atau yang badannya tak terbaca)
    dilewati; bila False (dipakai analisis nilai kembali),
    fungsi tanpa parameter ikut dicatat.
    """
    definisi: list[tuple[int, int, str, list, int, int, bool]] = []
    for cocok in _XSS_FUNGSI_RE.finditer(teks):
        if cocok.group(1) is not None:
            nama, mentah_param = cocok.group(1), cocok.group(2)
        elif cocok.group(3) is not None:
            nama, mentah_param = cocok.group(3), cocok.group(4)
        elif cocok.group(5) is not None:
            nama, mentah_param = cocok.group(5), cocok.group(6)
        else:
            continue
        params = _daftar_param(mentah_param)
        if butuh_param and (not params or all(param is None for param in params)):
            continue
        sesudah = cocok.end()
        titik_koma = teks.find(";", sesudah)
        buka_kurawal = teks.find("{", sesudah, sesudah + 200)
        if buka_kurawal >= 0 and (titik_koma < 0 or buka_kurawal < titik_koma):
            akhir = _akhir_kurung_kurawal(teks, buka_kurawal)
            if akhir is None:
                continue
            awal_badan, akhir_badan = buka_kurawal, akhir
            ekspresi = False
        else:
            if titik_koma < 0:
                continue
            awal_badan, akhir_badan = sesudah, titik_koma
            ekspresi = True
        definisi.append(
            (cocok.start(), cocok.end(), nama, params, awal_badan, akhir_badan, ekspresi)
        )
    return definisi


def _analisis_fungsi_param(
    teks: str,
    peta: dict[str, list[tuple[int, bool, int]]],
    kembali_tercemar: frozenset | None = None,
) -> list[tuple[int, int, dict[str, bool]]]:
    """[(awal_badan, akhir_badan, {param: tercemar})] tiap definisi
    fungsi (issue #2185). Parameter tercemar bila ADA situs panggil
    yang mengisi posisi itu dengan argumen berisi data server
    (lihat _argumen_mengandung_data — field yang mengalir,
    penerima server, atau alias tercemar). Kepala definisi sendiri,
    panggilan metode (`obj.isi(`), dan `new isi(` bukan situs
    panggil. Badan panah tanpa blok (`=> el.innerHTML = html`)
    ikut dihitung (sampai `;` pertama). Sejak #2221, argumen yang
    memanggil fungsi pengembali data server ikut dihitung lewat
    [kembali_tercemar].
    """
    hasil: list[tuple[int, int, dict[str, bool]]] = []
    definisi = _daftar_definisi_fungsi(teks)
    for awal_def, akhir_def, nama, params, awal_badan, akhir_badan, _ekspresi in definisi:
        tercemar = {param: False for param in params if param is not None}
        if not tercemar:
            continue
        for panggil in re.finditer(
            r"\b" + re.escape(nama) + r"\s*\(", teks
        ):
            if awal_def <= panggil.start() < akhir_def:
                continue  # kepala definisi itu sendiri
            sebelum = _pos_nonspasi_mundur(teks, panggil.start() - 1)
            if sebelum >= 0 and teks[sebelum] == ".":
                continue  # panggilan metode, bukan fungsi itu
            if sebelum >= 0 and _karakter_ident(teks[sebelum]):
                awal_kata = sebelum
                while awal_kata >= 0 and _karakter_ident(teks[awal_kata]):
                    awal_kata -= 1
                if teks[awal_kata + 1 : sebelum + 1] == "new":
                    continue  # konstruktor, bukan pemanggilan fungsi itu
            buka = teks.find("(", panggil.end() - 1)
            tutup = _akhir_kurung_biasa(teks, buka) if buka >= 0 else None
            if tutup is None:
                continue
            isi_arg = teks[buka + 1 : tutup]
            for idx, (arg, geser_arg) in enumerate(_pisah_argumen_xss(isi_arg)):
                if idx >= len(params) or params[idx] is None:
                    continue
                if _argumen_mengandung_data(
                    arg, peta, buka + 1 + geser_arg, kembali_tercemar
                ):
                    tercemar[params[idx]] = True
        if any(tercemar.values()):
            hasil.append((awal_badan, akhir_badan, tercemar))
    return hasil


def _peta_kembali_tercemar(
    teks: str,
    peta: dict[str, list[tuple[int, bool, int]]],
    kembali_awal: frozenset | None = None,
) -> frozenset:
    """Nama fungsi yang mengembalikan data server (issue #2221):
    tiap definisi dinilai `return <ekspresi>`-nya (atau ekspresi
    badan panah tanpa blok) lewat _nilai_xss_alias — field yang
    mengalir, alias tercemar, atau pemanggilan fungsi yang sudah
    tercatat mengembalikan data server. Titik-tetap (dibatasi
    jumlah definisi + 1 putaran) menutup rantai (`g` mengembalikan
    `h()`, `h` mengembalikan `it.name`). `return` di dalam
    definisi fungsi BERSARANG di badan fungsi itu dikecualikan
    (milik fungsi dalam, bukan fungsi luar); `return` di dalam
    blok `if`/perulangan tetap milik fungsi itu. [kembali_awal]
    adalah himpunan awal (putaran luar _temuan_xss_ternary_alias
    memakainya supaya rantai lewat alias ikut tertutup).
    """
    definisi = _daftar_definisi_fungsi(teks, butuh_param=False)
    kembali: set[str] = set(kembali_awal) if kembali_awal else set()
    for _putaran in range(len(definisi) + 1):
        berubah = False
        for _a, _b, nama, _params, awal_badan, akhir_badan, ekspresi in definisi:
            if nama in kembali:
                continue
            if ekspresi:
                if _nilai_xss_alias(teks, awal_badan, peta, awal_badan, kembali):
                    kembali.add(nama)
                    berubah = True
                continue
            # Badan fungsi bersarang di dalam badan ini (bila ada)
            # — `return` di dalamnya bukan milik fungsi ini.
            dalam: list[tuple[int, int]] = []
            for a2, _b2, _n2, _p2, ab2, kb2, _e2 in definisi:
                if a2 != _a and awal_badan < a2 < akhir_badan:
                    dalam.append((ab2, kb2))
            for cocok_ret in re.finditer(r"\breturn\b", teks[awal_badan:akhir_badan]):
                pos_ret = awal_badan + cocok_ret.end()
                if any(a2 <= pos_ret < k2 for a2, k2 in dalam):
                    continue
                if _nilai_xss_alias(teks, pos_ret, peta, pos_ret, kembali):
                    kembali.add(nama)
                    berubah = True
                    break
        if not berubah:
            break
    return frozenset(kembali)


_CALLBACK_ELEMEN_RE = re.compile(
    r"\.(?:forEach|map|filter|find|some|every|flatMap)\s*\("
)


def _ikat_param_pertama(mentah: str) -> list[str]:
    """Nama yang diikat parameter pertama callback [mentah] (teks
    terblanko, sudah dipisah dari daftar parameter): pengenal
    (dengan default), destructuring objek (`{a, b: c}` — tiap nama
    ikat, kecuali nama numerik/boolean), atau destructuring array
    (`[a, b]` — tiap nama ikat). [] bila tak terbaca (bukan
    parameter pertama yang sah).
    """
    mentah = mentah.strip()
    if not mentah:
        return []
    if mentah.startswith("{"):
        akhir = _akhir_kurung_kurawal(mentah, 0)
        if akhir is None:
            return []
        return [
            nama
            for nama, _off in _nama_ikat_copot(mentah[1 : akhir - 1], 0)
            if not _nama_field_nonstring(nama)
        ]
    if mentah.startswith("["):
        tutup = _akhir_subskrip(mentah, 0)
        if tutup is None:
            return []
        return [
            nama
            for nama, _off, _indeks, _rest in _nama_ikat_copot_array(
                mentah[1:tutup], 0
            )
            if not _nama_field_nonstring(nama)
        ]
    nama = mentah.split("=", 1)[0].strip()
    if _XSS_IDENT_RE.fullmatch(nama) is None:
        return []
    return [nama]


def _analisis_callback_param(
    teks: str,
    peta: dict[str, list[tuple[int, bool, int]]],
    kembali_tercemar: frozenset | None = None,
) -> list[tuple[int, int, dict[str, bool]]]:
    """[(awal_badan, akhir_badan, {param: True})] tiap callback
    elemen atas penerima yang tercemar (issue #2221): `arr.forEach
    (v => { el.innerHTML = v; })` — `v` adalah elemen array
    server, jadi sink di dalam badan callback yang memakai `v`
    (atau aliasnya) tercemar. Metode yang param pertamanya elemen:
    forEach/map/filter/find/some/every/flatMap — BUKAN reduce
    (param pertamanya akumulator). Penerima tercemar bila
    pengenalnya alias tercemar, akses field, literal array yang
    elemennya tercemar, atau pemanggilan yang argumennya data
    server / yang mengembalikan data server. Param boleh
    pengenal, destructuring objek (`({name}) => ...` — tiap nama
    ikat tercemar), atau destructuring array (`([a]) => ...`).
    Badan blok `{ ... }` atau ekspresi panah (sampai `)` penutup
    pemanggilan). Bentuk yang tetap buta: penerima berantai
    (`items.filter(...).forEach(...)`) dan `for...of`.
    """
    hasil: list[tuple[int, int, dict[str, bool]]] = []
    for cocok in _CALLBACK_ELEMEN_RE.finditer(teks):
        titik = cocok.start()
        p = _awal_rantai_penerima(teks, titik - 1)
        penerima = teks[p + 1 : titik].strip()
        if not penerima:
            continue
        buka = cocok.end() - 1
        tutup_metode = _lewati_kurung(teks, buka)
        if tutup_metode is None:
            continue
        tercemar = False
        if _XSS_NILAI_TERCEMAR_RE.match(penerima) is not None:
            tercemar = True
        elif _XSS_IDENT_RE.fullmatch(penerima) is not None:
            tercemar = _alias_tercemar_sebelum(peta, penerima, titik)
        elif penerima.startswith("["):
            tutup = _akhir_subskrip(penerima, 0)
            if tutup is not None:
                for elemen, geser in _pisah_elemen_array(
                    penerima[1:tutup], p + 2
                ):
                    if _elemen_array_tercemar(
                        elemen, peta, geser, kembali_tercemar
                    ):
                        tercemar = True
                        break
        else:
            cocok_panggil = _XSS_PANGGIL_RE.match(penerima)
            if cocok_panggil is not None and _panggilan_mengalir(
                penerima, cocok_panggil, peta, p + 1, False, kembali_tercemar
            ):
                tercemar = True
        if not tercemar:
            continue
        pos = buka + 1
        while pos < tutup_metode and teks[pos] in " \t\r\n":
            pos += 1
        if (
            teks.startswith("async", pos)
            and pos + 5 < tutup_metode
            and teks[pos + 5] in " \t"
        ):
            pos += 5
            while pos < tutup_metode and teks[pos] in " \t\r\n":
                pos += 1
        nama_ikat: list[str] = []
        if teks.startswith("function", pos):
            sesudah_kata = pos + len("function")
            if sesudah_kata >= tutup_metode or teks[sesudah_kata] not in " \t\r\n(":
                continue
            pos = sesudah_kata
            while pos < tutup_metode and teks[pos] in " \t\r\n":
                pos += 1
            cocok_nama = _XSS_IDENT_RE.match(teks, pos)
            if cocok_nama is not None:
                pos = cocok_nama.end()
                while pos < tutup_metode and teks[pos] in " \t\r\n":
                    pos += 1
            if pos >= tutup_metode or teks[pos] != "(":
                continue
            akhir_param = _akhir_kurung_biasa(teks, pos)
            if akhir_param is None or akhir_param > tutup_metode:
                continue
            pertama = _pisah_argumen_xss(teks[pos + 1 : akhir_param])
            nama_ikat = _ikat_param_pertama(pertama[0][0]) if pertama else []
            pos = akhir_param + 1
        elif pos < tutup_metode and teks[pos] == "(":
            akhir_param = _akhir_kurung_biasa(teks, pos)
            if akhir_param is None or akhir_param > tutup_metode:
                continue
            pertama = _pisah_argumen_xss(teks[pos + 1 : akhir_param])
            nama_ikat = _ikat_param_pertama(pertama[0][0]) if pertama else []
            pos = akhir_param + 1
            while pos < tutup_metode and teks[pos] in " \t\r\n":
                pos += 1
            if not teks.startswith("=>", pos):
                continue
            pos += 2
        else:
            cocok_param = _XSS_IDENT_RE.match(teks, pos)
            if cocok_param is None:
                continue
            nama_ikat = [cocok_param.group(0)]
            pos = cocok_param.end()
            while pos < tutup_metode and teks[pos] in " \t\r\n":
                pos += 1
            if not teks.startswith("=>", pos):
                continue
            pos += 2
        if not nama_ikat:
            continue
        while pos < tutup_metode and teks[pos] in " \t\r\n":
            pos += 1
        if pos < tutup_metode and teks[pos] == "{":
            akhir_badan = _akhir_kurung_kurawal(teks, pos)
            if akhir_badan is None or akhir_badan > tutup_metode:
                continue
            awal_badan = pos
        else:
            # Badan ekspresi: sampai `)` penutup pemanggilan.
            awal_badan, akhir_badan = pos, tutup_metode
        hasil.append(
            (awal_badan, akhir_badan, {nama: True for nama in nama_ikat})
        )
    return hasil


def _sink_param_tercemar(
    teks: str,
    rhs: str,
    geser: int,
    peta: dict[str, list[tuple[int, bool, int]]],
    awal_sink: int,
    fungsi: list[tuple[int, int, dict[str, bool]]],
    kembali_tercemar: frozenset | None = None,
) -> bool:
    """Apakah sink di [awal_sink] memakai parameter fungsi yang
    tercemar (issue #2185): sink harus berada di dalam badan fungsi
    yang salah satu parameternya diisi argumen sumber di situs
    panggil. Penilaian memakai peta yang diperkaya: parameter
    tercemar dibenihi di awal badan, lalu penugasan di dalam badan
    sebelum sink dinilai berurutan (penimpa bersih membersihkan
    lewat aturan kedalaman #2148, alias lokal `const x = html`
    ikut tercemar) — cerminan _peta_xss_alias yang dibatasi ke
    badan fungsi, supaya cemaran parameter tak bocor ke sink di
    luar fungsi itu (variabel global bernama sama tetap bersih).
    Sejak #2221, [fungsi] juga memuat entri callback elemen
    (lihat _analisis_callback_param) dan [kembali_tercemar]
    diteruskan ke penilai nilai — sink di badan yang memakai
    pemanggilan fungsi pengembali data server ikut menembak.
    """
    for awal_badan, akhir_badan, tercemar in fungsi:
        if not (awal_badan <= awal_sink < akhir_badan):
            continue
        param_tercemar = [param for param, nilai in tercemar.items() if nilai]
        if not param_tercemar:
            continue
        tugas = []
        for tetapkan in _XSS_ASSIGN_RE.finditer(teks, awal_badan, awal_sink):
            if tetapkan.group(1) in ("innerHTML", "outerHTML"):
                continue
            tugas.append(tetapkan)
        offset_nama = [awal_badan] * len(param_tercemar)
        offset_nama.extend(tetapkan.start(1) for tetapkan in tugas)
        kedalaman = _kedalaman_pada(teks, sorted(set(offset_nama)))
        diperkaya = {kunci: list(riwayat) for kunci, riwayat in peta.items()}
        # Benih berkedalaman ISI badan (kedalaman di `{` + 1): penimpa
        # bersih di tingkat atas badan (kedalaman yang sama) harus
        # membersihkan, sementara penimpa di blok bersarang (lebih
        # dalam) tetap tak membersihkan — aturan kedalaman #2148.
        dalam_badan = kedalaman.get(awal_badan, 0) + 1
        for param in param_tercemar:
            diperkaya.setdefault(param, []).append(
                (awal_badan, True, dalam_badan)
            )
        # Riwayat WAJIB terurut offset menaik SEBELUM penugasan
        # badan dinilai: _alias_tercemar_sebelum berhenti di entri
        # pertama yang offset-nya >= batas, jadi benih yang
        # menempel di belakang entri dasar tak pernah terbaca
        # (dulu `const x = html` di badan dinilai bersih).
        for riwayat in diperkaya.values():
            riwayat.sort(key=lambda e: e[0])
        for tetapkan in tugas:
            nama = tetapkan.group(1)
            awal_nama = tetapkan.start(1)
            nilai = _nilai_xss_alias(
                teks, tetapkan.end(), diperkaya, awal_nama, kembali_tercemar
            )
            diperkaya.setdefault(nama, []).append(
                (awal_nama, nilai, kedalaman.get(awal_nama, 0))
            )
        for riwayat in diperkaya.values():
            riwayat.sort(key=lambda e: e[0])
        if _rhs_xss_tercemar(rhs, geser, diperkaya, kembali_tercemar):
            return True
    return False


# Alias konstruktor Function (issue #2186): `const {Function: F} =
# window` / `const F = window.Function` / `const F = Function`
# mengikat nama lain atas konstruktor yang sama — pemanggilan `F(`
# sama berbahayanya dengan `Function(` langsung, tetapi pola regex
# aturan tak bisa mengenal nama alias itu. Lintasan ini membaca
# ikatan alias (hanya dari global yang dikenal — window/globalThis/
# self/global — bukan objek sembarang), lalu menuduh pemakaian
# `F(`/`F.call(`/`F.apply(`/`new F(` sesudah ikatan terakhir yang
# masih alias; penimpa ke nilai lain (`F = safeFn`) membersihkan.
# Yang diakui buta: ikatan dari pemanggilan (`F = Function('x')`
# — situs pembuatnya sendiri sudah tertuduh pola regex, tetapi
# pemakaian `F()` sesudahnya tak ikut dituduh) dan alias lintas
# berkas — backstop CodeQL.
# Alias `eval` + alias objek global + variabel string timer (issue
# #2217): lintasan yang sama kini melacak `eval` (telanjang,
# `window.eval`, `window['eval']`, destruktur `{eval: e}` — dan
# bentuk-bentuk itu lewat alias objek global), ikatan `const w =
# window` (lalu pemakaian `w.Function`/`w['Function']`/`w.eval`/
# `w['eval']` dan destruktur dari `w`), serta variabel yang memegang
# literal string tak-kosong lalu dipakai sebagai argumen pertama
# `setTimeout`/`setInterval`. Ketiganya 0 temuan di probe audit.
_DYN_ALIAS_DESTRUCT_RE = re.compile(
    r"(?:^|[;{},\n])[ \t]*(?:(?:const|let|var)[ \t]+)?"
    r"\{\s*Function\s*:\s*([A-Za-z_$][\w$]*)\s*\}\s*=\s*"
    r"(?:window|globalThis|self|global)\b",
    re.MULTILINE,
)
# Destruktur `eval` dari global yang dikenal (issue #2217) —
# cermin _DYN_ALIAS_DESTRUCT_RE untuk `eval` (huruf kecil eksak).
_DYN_ALIAS_DESTRUCT_EVAL_RE = re.compile(
    r"(?:^|[;{},\n])[ \t]*(?:(?:const|let|var)[ \t]+)?"
    r"\{\s*eval\s*:\s*([A-Za-z_$][\w$]*)\s*\}\s*=\s*"
    r"(?:window|globalThis|self|global)\b",
    re.MULTILINE,
)
# Destruktur Function/eval dari sumber sembarang (issue #2217):
# sumbernya ditangkap (grup 3) lalu dinilai _terakhir_sebelum —
# hanya alias objek global yang sah; `= o` (objek sembarang) dan
# `= w.foo` (bukan alias telanjang) ditolak di situs panggil.
_DYN_ALIAS_DESTRUCT_SUMBER_RE = re.compile(
    r"(?:^|[;{},\n])[ \t]*(?:(?:const|let|var)[ \t]+)?"
    r"\{\s*(Function|eval)\s*:\s*([A-Za-z_$][\w$]*)\s*\}\s*=\s*"
    r"([A-Za-z_$][\w$]*)",
    re.MULTILINE,
)
# Rujukan konstruktor sebagai RHS penugasan (issue #2186): `Function`
# telanjang, `window.Function`, atau `window['Function']` — dengan
# penolak `(` sesudahnya supaya `F = Function('x')` (pemanggilan,
# bukan ikatan) tak terbaca sebagai alias.
_DYN_RUJUKAN_RE = re.compile(
    r"^(?:Function\b|(?:window|globalThis|self|global)\s*"
    r"(?:\.\s*Function\b|\[\s*['\"`]Function['\"`]\s*\]))"
    r"(?![ \t]*\()"
)
# Rujukan `eval` sebagai RHS penugasan (issue #2217) — cermin
# _DYN_RUJUKAN_RE untuk `eval` (huruf kecil eksak).
_DYN_RUJUKAN_EVAL_RE = re.compile(
    r"^(?:eval\b|(?:window|globalThis|self|global)\s*"
    r"(?:\.\s*eval\b|\[\s*['\"`]eval['\"`]\s*\]))"
    r"(?![ \t]*\()"
)
# Rujukan Function/eval lewat penerima bernama (issue #2217):
# `w.Function` / `w['eval']` — grup 1 penerimanya, grup 2/3
# namanya; sah hanya bila penerima itu alias objek global pada
# offset penugasan (dinilai _terakhir_sebelum di situs panggil).
_DYN_RUJUKAN_ALIAS_RE = re.compile(
    r"^([A-Za-z_$][\w$]*)\s*(?:\.\s*(Function|eval)\b"
    r"|\[\s*['\"`](Function|eval)['\"`]\s*\])"
    r"(?![ \t]*\()"
)
# Literal string tak-kosong (issue #2217): kutip + ≥1 karakter +
# kutip penutup yang sama. Isi string ganda/backtick sudah jadi
# spasi di teks terblanko, tetapi kutip tunggal TIDAK diblanko
# (blank_literals hanya menutup `"`/backtick) — jadi polanya
# menerima isi apa pun, bukan hanya spasi; `''` (kosong) tetap
# tak cocok karena butuh ≥1 karakter di antaranya.
_RHS_STRING_RE = re.compile(r"^([\"'`])[\s\S]+\1")


def _rhs_dyn_rujukan(rhs: str, pola: re.Pattern) -> bool:
    """Apakah [rhs] (teks sesudah `=`) cocok [pola] rujukan
    konstruktor/eval (bukan pemanggilan)."""
    rhs = rhs.strip()
    if rhs.startswith("("):
        rhs = rhs[1:].lstrip()
    return pola.match(rhs) is not None


def _rhs_dyn_alias(rhs: str) -> bool:
    """Apakah [rhs] (teks sesudah `=`) adalah rujukan konstruktor
    Function (bukan pemanggilan) — lihat _DYN_RUJUKAN_RE.
    """
    return _rhs_dyn_rujukan(rhs, _DYN_RUJUKAN_RE)


def _rhs_global_alias(rhs: str) -> bool:
    """Apakah [rhs] (teks sesudah `=`) tepat nama global
    (window/globalThis/self/global), opsional dalam kurung —
    ikatan alias objek global (issue #2217)."""
    rhs = rhs.strip()
    while rhs.startswith("(") and rhs.endswith(")"):
        rhs = rhs[1:-1].strip()
    return rhs in ("window", "globalThis", "self", "global")


def _rhs_string_literal(rhs: str) -> bool:
    """Apakah [rhs] (teks sesudah `=`) adalah literal string
    tak-kosong (issue #2217) — isi string ganda/backtick sudah
    jadi spasi di teks terblanko, isi kutip tunggal masih utuh,
    jadi yang dinilai hanya kutip pembuka + isi ≥1 karakter +
    kutip penutup yang sama; gabung literal (`'a' + 'b'`) ikut
    terhitung string (nilainya memang string)."""
    rhs = rhs.strip()
    if rhs.startswith("("):
        rhs = rhs[1:].lstrip()
    return _RHS_STRING_RE.match(rhs) is not None


def _terakhir_sebelum(
    riwayat: list[tuple[int, bool]], offset: int
) -> bool:
    """Nilai peristiwa terakhir sebelum [offset] (False bila tak
    ada) — semantik yang sama dengan loop pemakaian _temuan_dyn_alias
    (issue #2186), dipakai juga lintasan #2217."""
    nilai = False
    for pos, v in riwayat:
        if pos >= offset:
            break
        nilai = v
    return nilai


def _temuan_dyn_alias(
    relative_path: Path,
    relative_posix: str,
    lines: list[str],
    teks_terblanko: str,
    rule: Rule,
    seen: set[tuple[Path, int, str]],
) -> list[dict[str, object]]:
    """Temuan js_dynamic_exec untuk alias konstruktor Function
    (issue #2186) + alias `eval`, alias objek global, dan variabel
    string timer (issue #2217) — bentuk yang tak terjangkau pola
    regex aturan. Peristiwa per nama: ikatan destructuring (selalu
    alias) + penugasan sederhana (alias bila RHS-nya rujukan
    konstruktor/eval, bersih bila bukan); pemakaian `F(`/`F.call`/
    `F.apply`/`F.bind` dinilai dari peristiwa terakhir sebelum
    pemakaian itu. Rantai alias (issue #2222): `const G = F;`
    dengan `F` alias ikut tercatat alias (satu pass urutan
    tekstual). Alias objek global (`const w = window`) dinilai dengan
    peristiwa yang sama, lalu membuka rujukan `w.Function`/
    `w['eval']`, destruktur dari `w`, dan pemakaian langsung
    `w['Function'](`/`new w.Function(`. Variabel string timer
    (`const s = 'alert(1)'`) dicatat peristiwanya sendiri dan
    dituduh bila dipakai sebagai argumen pertama
    `setTimeout`/`setInterval`. Hanya JavaScript/HTML; berjalan
    atas teks terblanko.
    """
    temuan: list[dict[str, object]] = []
    if (
        "Function" not in teks_terblanko
        and "eval" not in teks_terblanko
        and "setTimeout" not in teks_terblanko
        and "setInterval" not in teks_terblanko
    ):
        return temuan
    peristiwa: dict[str, list[tuple[int, bool]]] = {}
    for cocok in _DYN_ALIAS_DESTRUCT_RE.finditer(teks_terblanko):
        peristiwa.setdefault(cocok.group(1), []).append(
            (cocok.start(1), True)
        )
    for cocok in _DYN_ALIAS_DESTRUCT_EVAL_RE.finditer(teks_terblanko):
        peristiwa.setdefault(cocok.group(1), []).append(
            (cocok.start(1), True)
        )
    # Pola penugasan sederhana — dipakai dua sub-pass: sub-pass
    # pertama mengumpulkan alias objek global + variabel string
    # timer (keduanya tak bergantung satu sama lain), sub-pass
    # kedua menilai RHS alias Function/eval (yang boleh memakai
    # alias global dari mana pun di berkas — urutan tekstual
    # diabaikan, fail-closed, seperti taint file-wide yang ada).
    tetapkan_semua = list(
        re.finditer(
            r"(?:^|[;{},\n])[ \t]*(?:(?:const|let|var)[ \t]+)?"
            r"([A-Za-z_$][\w$]*)[ \t]*=(?!=)(?!>)",
            teks_terblanko,
            re.MULTILINE,
        )
    )
    global_events: dict[str, list[tuple[int, bool]]] = {}
    timer_events: dict[str, list[tuple[int, bool]]] = {}

    def _rhs_tetapkan(tetapkan: re.Match) -> str:
        pos = tetapkan.end()
        akhir = teks_terblanko.find(";", pos, pos + 200)
        if akhir < 0:
            akhir = min(len(teks_terblanko), pos + 200)
        return teks_terblanko[pos:akhir]

    for tetapkan in tetapkan_semua:
        nama = tetapkan.group(1)
        if nama in ("innerHTML", "outerHTML"):
            continue
        rhs = _rhs_tetapkan(tetapkan)
        offset = tetapkan.start(1)
        if _rhs_global_alias(rhs):
            global_events.setdefault(nama, []).append((offset, True))
        elif nama in global_events:
            global_events[nama].append((offset, False))
        if _rhs_string_literal(rhs):
            timer_events.setdefault(nama, []).append((offset, True))
        elif nama in timer_events:
            timer_events[nama].append((offset, False))
    # Penugasan sederhana: ikatan `const F = window.Function` /
    # `const F = Function` dikenali lewat RHS rujukan di bawah,
    # dan penimpa (`F = safeFn`) dicatat sebagai peristiwa bersih.
    # Bentuk `eval` yang sama (`const e = eval` / `w.eval`) ikut
    # dicatat di peristiwa yang sama (pemakaiannya identik: `e(`).
    for tetapkan in tetapkan_semua:
        nama = tetapkan.group(1)
        if nama in ("innerHTML", "outerHTML"):
            continue
        rhs = _rhs_tetapkan(tetapkan)
        offset = tetapkan.start(1)
        alias = False
        if _rhs_dyn_alias(rhs) or _rhs_dyn_rujukan(rhs, _DYN_RUJUKAN_EVAL_RE):
            alias = True
        else:
            rhs_bersih = rhs.strip()
            if rhs_bersih.startswith("("):
                rhs_bersih = rhs_bersih[1:].lstrip()
            rujuk = _DYN_RUJUKAN_ALIAS_RE.match(rhs_bersih)
            if rujuk and _terakhir_sebelum(
                global_events.get(rujuk.group(1), []), offset
            ):
                alias = True
            else:
                # Rantai alias (issue #2222): `const G = F;` dengan
                # `F` alias konstruktor/eval — `G` ikut alias (satu
                # pass urutan tekstual menutup rantai `F→G→H`;
                # destruktur dimuat sebelum loop ini sehingga ikut
                # tertutup). Kurung pembungkus seimbang dilucuti
                # dulu (`(F)`); pemanggilan (`F()`) dan gabung
                # (`F + x`) bukan rujukan telanjang.
                inti = rhs.strip()
                while inti.startswith("(") and inti.endswith(")"):
                    inti = inti[1:-1].strip()
                cocok_ident = _XSS_IDENT_RE.fullmatch(inti)
                if cocok_ident is not None and _terakhir_sebelum(
                    peristiwa.get(cocok_ident.group(0), []), offset
                ):
                    alias = True
        if alias:
            peristiwa.setdefault(nama, []).append((offset, True))
        elif nama in peristiwa:
            peristiwa[nama].append((offset, False))
    # Destruktur dari alias objek global (issue #2217):
    # `const {Function: F} = w` — sumbernya harus alias global
    # pada offset itu, dan harus telanjang (bukan `w.foo`/`w['x']`).
    for cocok in _DYN_ALIAS_DESTRUCT_SUMBER_RE.finditer(teks_terblanko):
        sumber = cocok.group(3)
        offset = cocok.start(2)
        if not _terakhir_sebelum(global_events.get(sumber, []), offset):
            continue
        sesudah = cocok.end(3)
        while sesudah < len(teks_terblanko) and teks_terblanko[sesudah] in " \t\r\n":
            sesudah += 1
        if sesudah < len(teks_terblanko) and teks_terblanko[sesudah] in ".[(":
            continue
        peristiwa.setdefault(cocok.group(2), []).append((offset, True))
    if not peristiwa and not timer_events and not global_events:
        return temuan
    for nama, riwayat in peristiwa.items():
        riwayat.sort(key=lambda e: e[0])
        panggil_re = re.compile(
            r"(?<![\w$.])" + re.escape(nama) + r"\s*(?:\(\s*"
            r"|\.\s*(?:call|apply|bind)\s*\()"
        )
        for panggil in panggil_re.finditer(teks_terblanko):
            tercemar = False
            for offset, nilai in riwayat:
                if offset >= panggil.start():
                    break
                tercemar = nilai
            if not tercemar:
                continue
            _tambah_temuan_di_offset(
                relative_path,
                relative_posix,
                lines,
                teks_terblanko,
                rule,
                seen,
                temuan,
                panggil.start(),
            )
    # Pemakaian langsung lewat alias objek global (issue #2217):
    # `w['Function'](` / `w.eval(` / `w.Function.call(` — bentuk
    # titik sudah tertuduh pola regex (dedupe menelan gandanya),
    # bentuk kurung siku dan `new` hanya tertutup di sini.
    for nama, riwayat in global_events.items():
        riwayat.sort(key=lambda e: e[0])
        pakai_re = re.compile(
            r"(?<![\w$.])" + re.escape(nama)
            + r"\s*(?:"
            r"\.\s*(?:Function|eval)\s*(?:\(\s*|\.\s*(?:call|apply|bind)\s*\()"
            r"|\[\s*['\"`](?:Function|eval)['\"`]\s*\]\s*(?:\(\s*|\.\s*(?:call|apply|bind)\s*\()"
            r")"
        )
        for pakai in pakai_re.finditer(teks_terblanko):
            if not _terakhir_sebelum(riwayat, pakai.start()):
                continue
            _tambah_temuan_di_offset(
                relative_path,
                relative_posix,
                lines,
                teks_terblanko,
                rule,
                seen,
                temuan,
                pakai.start(),
            )
        baru_re = re.compile(
            r"\bnew\s+" + re.escape(nama) + r"\s*\.\s*Function\s*\("
        )
        for pakai in baru_re.finditer(teks_terblanko):
            if not _terakhir_sebelum(riwayat, pakai.start()):
                continue
            _tambah_temuan_di_offset(
                relative_path,
                relative_posix,
                lines,
                teks_terblanko,
                rule,
                seen,
                temuan,
                pakai.start(),
            )
    # Variabel string sebagai argumen pertama timer (issue #2217):
    # `setTimeout(s, 100)` — `s` yang terakhir memegang literal
    # string tak-kosong; penimpa non-string membersihkan.
    for nama, riwayat in timer_events.items():
        riwayat.sort(key=lambda e: e[0])
        pakai_re = re.compile(
            r"\b(?:setTimeout|setInterval)\s*\(\s*"
            + re.escape(nama)
            + r"\s*,"
        )
        for pakai in pakai_re.finditer(teks_terblanko):
            if not _terakhir_sebelum(riwayat, pakai.start()):
                continue
            _tambah_temuan_di_offset(
                relative_path,
                relative_posix,
                lines,
                teks_terblanko,
                rule,
                seen,
                temuan,
                pakai.start(),
            )
    return temuan


def _temuan_xss_ternary_alias(
    relative_path: Path,
    relative_posix: str,
    lines: list[str],
    teks_terblanko: str,
    rule: Rule,
    seen: set[tuple[Path, int, str]],
) -> list[dict[str, object]]:
    """Temuan dom_xss_source untuk nilai ternary + alias variabel
    (issue #2119) — bentuk yang tak terjangkau pola regex aturan:
    field sebagai nilai cabang ternary (`cond ? it.name : ''`,
    termasuk dalam kurung), dan alias yang penugasan terakhirnya
    memegang akses field (`const n = it.name; el.innerHTML = n;`).
    Sink insertAdjacentHTML ikut dinilai (issue #2148): argumen
    HTML-nya (sesudah koma pertama) diperlakukan sama seperti RHS
    penugasan. Hanya JavaScript/HTML; berjalan atas teks terblanko
    supaya isi string/komentar tak dibaca sebagai kode. Dedupe +
    suppression lewat _tambah_temuan_di_offset (sama dengan
    lintasan literal).
    """
    temuan: list[dict[str, object]] = []
    if (
        "innerHTML" not in teks_terblanko
        and "outerHTML" not in teks_terblanko
        and "insertAdjacentHTML" not in teks_terblanko
    ):
        return temuan
    # Loop titik-tetap peta alias <-> fungsi pengembali data server
    # (issue #2221): alias tercemar baru dapat membuka fungsi yang
    # mengembalikan data server (`return` atas alias itu), dan
    # fungsi pengembali data server baru dapat mencemari alias
    # (`const v = g()`). Tiga putaran menutup rantai pendek; rantai
    # lebih panjang lewat variabel perantara tetap buta (residu).
    peta_alias = _peta_xss_alias(teks_terblanko)
    kembali_tercemar: frozenset = frozenset()
    for _putaran in range(3):
        kembali_baru = _peta_kembali_tercemar(
            teks_terblanko, peta_alias, kembali_tercemar
        )
        peta_baru = _peta_xss_alias(teks_terblanko, kembali_baru)
        if kembali_baru == kembali_tercemar and peta_baru == peta_alias:
            break
        kembali_tercemar, peta_alias = kembali_baru, peta_baru
    # Parameter fungsi yang tercemar (issue #2185) + parameter
    # callback elemen atas penerima tercemar (issue #2221):
    # sink di dalam badan fungsi/callback yang parameternya diisi
    # argumen sumber di situs panggil — dinilai sesudah jalur biasa
    # (lihat _sink_param_tercemar).
    fungsi_param = _analisis_fungsi_param(
        teks_terblanko, peta_alias, kembali_tercemar
    ) + _analisis_callback_param(teks_terblanko, peta_alias, kembali_tercemar)
    for sink in _XSS_SINK_RE.finditer(teks_terblanko):
        awal_sink = sink.start()
        pos_rhs = sink.end()
        akhir = teks_terblanko.find(";", pos_rhs, pos_rhs + 1200)
        if akhir < 0:
            akhir = min(len(teks_terblanko), pos_rhs + 1200)
        rhs = teks_terblanko[pos_rhs:akhir]
        if _rhs_xss_tercemar(
            rhs, pos_rhs, peta_alias, kembali_tercemar
        ) or _sink_param_tercemar(
            teks_terblanko,
            rhs,
            pos_rhs,
            peta_alias,
            awal_sink,
            fungsi_param,
            kembali_tercemar,
        ):
            _tambah_temuan_di_offset(
                relative_path,
                relative_posix,
                lines,
                teks_terblanko,
                rule,
                seen,
                temuan,
                awal_sink,
            )
    # Sink insertAdjacentHTML (issue #2148): argumen HTML-nya
    # (sesudah koma pertama) dinilai sama seperti RHS penugasan —
    # ternary/alias di sana lolos pola regex aturan lama.
    for sink in _XSS_SINK_INSERT_RE.finditer(teks_terblanko):
        awal_sink = sink.start()
        pos_rhs = sink.end()
        akhir = teks_terblanko.find(";", pos_rhs, pos_rhs + 1200)
        if akhir < 0:
            akhir = min(len(teks_terblanko), pos_rhs + 1200)
        rhs = teks_terblanko[pos_rhs:akhir]
        if _rhs_xss_tercemar(
            rhs, pos_rhs, peta_alias, kembali_tercemar
        ) or _sink_param_tercemar(
            teks_terblanko,
            rhs,
            pos_rhs,
            peta_alias,
            awal_sink,
            fungsi_param,
            kembali_tercemar,
        ):
            _tambah_temuan_di_offset(
                relative_path,
                relative_posix,
                lines,
                teks_terblanko,
                rule,
                seen,
                temuan,
                awal_sink,
            )
    return temuan


# Sink tetangga dom_xss_source (issue #2270): bentuk sink yang tak
# dikenal pola aturan maupun _XSS_SINK_RE — kurung siku
# (el['innerHTML']=, termasuk gabungan 'inner'+'HTML'), pengenal
# escape unicode (inn\u0065rHTML, \u{69}nnerHTML), setHTML(),
# Object.assign(el,{innerHTML:...}), Reflect.set(el,'innerHTML',...).
# Berjalan atas teks ASLI (isi string kurung siku adalah nama sink)
# dengan penjaga awal-di-kode lewat teks terblanko; RHS dinilai
# penilai cemaran yang sama (_rhs_xss_tercemar atas irisan terblanko).
_XSS_TETANGGA_RE = re.compile(
    r"\[\s*(['\x22`])(?:innerHTML|outerHTML)\1\s*\]\s*(?:\+=|\|\|=|\?\?=|=)\s*"
    r"|\[\s*(['\x22`])(?:inner|outer)\2\s*\+\s*(['\x22`])HTML\3\s*\]"
    r"\s*(?:\+=|\|\|=|\?\?=|=)\s*"
    r"|\b(?:innerHTML|outerHTML)\s*(?:\|\|=|\?\?=)\s*"
    r"|\.\s*setHTML\s*\(\s*"
    r"|\bObject\s*\.\s*assign\s*\([^,;]*,\s*\{\s*"
    r"(?:innerHTML|outerHTML)\s*:\s*"
    r"|\bReflect\s*\.\s*set\s*\([^,;]*,\s*(['\x22`])"
    r"(?:innerHTML|outerHTML)\4\s*,\s*"
)
_XSS_UNICODE_IDENT_RE = re.compile(
    r"\.\s*([A-Za-z_$\\][\w$\\{}]*)\s*(?:\+=|\|\|=|\?\?=|=)\s*"
)


def _decode_unicode_ident(nama: str) -> str:
    def ganti(m: "re.Match[str]") -> str:
        kode = m.group(1) or m.group(2)
        try:
            return chr(int(kode, 16))
        except (ValueError, OverflowError):
            return ""
    return re.sub(r"\\u\{([0-9a-fA-F]+)\}|\\u([0-9a-fA-F]{4})", ganti, nama)


# Trust-all tetangga (issue #2272): bentuk yang lolos pola aturan —
# trailing lambda setHostnameVerifier, verify(...) = true tanpa
# anotasi Boolean, cast lambda Java, Boolean.TRUE / !false / 1==1,
# badan check*Trusted yang hanya return/Unit/log, dan blok
# HostnameVerifier berpadding >500 karakter. Berjalan atas teks
# terblanko (komentar/string jadi spasi).
_TRUE_EXPR = r"(?:true|(?:java\.lang\.)?Boolean\.TRUE|!\s*false|1\s*==\s*1)"
_TRUST_TETANGGA_RES = (
    re.compile(
        r"\bsetHostnameVerifier\s*(?:\(\s*)?\{[^}]{0,500}?"
        r"(?:->\s*" + _TRUE_EXPR + r"\b|\{\s*" + _TRUE_EXPR + r"\s*\})"
    ),
    re.compile(
        r"\bverify\s*\([^)]*\)\s*(?::\s*Boolean\s*)?=\s*"
        + _TRUE_EXPR + r"\b"
    ),
    re.compile(
        r"\(\s*HostnameVerifier\s*\)\s*\([^)]*\)\s*->\s*"
        + _TRUE_EXPR + r"\b"
    ),
    re.compile(
        r"\bHostnameVerifier\s+[\w$]+\s*=\s*\([^)]*\)\s*->\s*"
        + _TRUE_EXPR + r"\b"
    ),
    re.compile(
        r"\bcheck(?:Server|Client)Trusted\s*\([^)]*\)\s*"
        r"(?:throws[^{=]*)?=\s*Unit\b"
    ),
)
_CHECK_TRUSTED_RE = re.compile(
    r"\bcheck(?:Server|Client)Trusted\s*\([^)]*\)\s*(?:throws[^{]*)?\{"
)
_TRUST_BLOK_BERSIH_RE = re.compile(
    r"^(?:\s*(?:return\s*;?|Unit\s*;?|Log\.\w+\([^;]*\)\s*;?"
    r"|println\([^;]*\)\s*;?))+\s*$"
)
_HOSTNAME_VERIFIER_RE = re.compile(r"\bHostnameVerifier\b")
_TRUE_DALAM_BLOK_RE = re.compile(
    r"(?:\breturn\s+|->\s*)" + _TRUE_EXPR + r"\b"
)


# shell_true tetangga Python (issue #2273): ejaan nilai truthy yang
# tak dikenal pola regex (shell=.5/1e0/~0/[1]/{}/.../1j),
# subprocess . run ber-spasi, getattr(subprocess,'run'), os . system,
# __import__('os').system, dan subprocess.getoutput/getstatusoutput
# (selalu lewat shell). Dinilai lewat AST — bukan regex — jadi
# spasi/komentar di antara token tak lagi menyembunyikan panggilan,
# dan nilai falsy (0/0.0/''/[]/{}/False/None/~-1) tetap bersih.
def _ast_nilai_konstan(node: "ast.AST") -> object:
    """Nilai konstan node literal/unarik, atau _AST_TAK_DIKENAL."""
    if isinstance(node, ast.Constant):
        return node.value
    if isinstance(node, (ast.List, ast.Tuple, ast.Set)):
        return node.elts  # tak-kosong = truthy, kosong = falsy
    if isinstance(node, ast.Dict):
        return node.keys
    if isinstance(node, ast.UnaryOp):
        nilai = _ast_nilai_konstan(node.operand)
        if nilai is _AST_TAK_DIKENAL:
            return _AST_TAK_DIKENAL
        try:
            if isinstance(node.op, ast.Not):
                return not nilai
            if isinstance(node.op, ast.Invert):
                return ~nilai  # type: ignore[operator]
            if isinstance(node.op, ast.USub):
                return -nilai  # type: ignore[operator]
            if isinstance(node.op, ast.UAdd):
                return +nilai  # type: ignore[operator]
        except TypeError:
            return _AST_TAK_DIKENAL
    return _AST_TAK_DIKENAL


class _AstTakDikenal:
    pass


_AST_TAK_DIKENAL = _AstTakDikenal()


# SQL builder (issue #2277): query dirakit StringBuilder/buildString
# lalu dieksekusi — mesin alias SQL hanya melacak penugasan string.
# Builder tercemar bila append/konstruktornya menerima nilai
# non-literal (pengenal/field/interpolasi); append literal saja
# bersih. Sink: rawQuery/execSQL/query/delete/update dengan argumen
# variabel builder, var.toString(), atau buildString sebaris.
_SQL_SINK_BUILDER_RE = re.compile(
    r"\b(?:rawQuery|execSQL|query|delete|update)\s*\(\s*"
)
_SQL_BUILDER_ASSIGN_RE = re.compile(
    r"\b(?:val|var)?\s*([A-Za-z_]\w*)\s*(?::[^=;\n]+)?=\s*"
    r"(?:StringBuilder|StringBuffer|buildString)\b"
)
_SQL_APPEND_RE = re.compile(r"\b([A-Za-z_]\w*)\s*\.\s*append\s*\(")
_SQL_APPEND_POLOS_RE = re.compile(r"(?<![\w.])append\s*\(")


def _arg_sql_tercemar(arg: str) -> bool:
    """Argumen append tercemar bila memuat pengenal/interpolasi
    selain kata kunci dan pemanggil pembungkus angka."""
    if "$" in arg:
        return True
    for cocok in re.finditer(r"[A-Za-z_]\w*", arg):
        if cocok.group(0) not in (
            "true", "false", "null", "append", "toString",
        ):
            return True
    return False


def _isi_kurung(teks: str, buka: int) -> tuple[str, int]:
    akhir = _lewati_kurung(teks, buka)
    if akhir is None:
        return teks[buka + 1 : buka + 1200], buka + 1200
    return teks[buka + 1 : akhir - 1], akhir


def _temuan_sql_builder(
    relative_path: Path,
    relative_posix: str,
    lines: list[str],
    teks_terblanko: str,
    rule: Rule,
    seen: set[tuple[Path, int, str]],
) -> list[dict[str, object]]:
    """Temuan sql_injection_sink bentuk builder (issue #2277)."""
    temuan: list[dict[str, object]] = []
    # Peta builder: nama -> [(offset, tercemar)]
    builder: dict[str, list[tuple[int, bool]]] = {}
    for cocok in _SQL_BUILDER_ASSIGN_RE.finditer(teks_terblanko):
        nama = cocok.group(1)
        # Isi konstruktor/buildString sesudah nama builder.
        sisa = teks_terblanko[cocok.end() : cocok.end() + 1200]
        tercemar = False
        buka = sisa.find("(")
        kurawal = sisa.find("{")
        if kurawal >= 0 and (buka < 0 or kurawal < buka):
            akhir = _akhir_kurung_kurawal(sisa, kurawal)
            badan = sisa[kurawal:akhir] if akhir else sisa[kurawal:]
            for app in _SQL_APPEND_POLOS_RE.finditer(badan):
                isi, _ = _isi_kurung(badan, app.end() - 1)
                if _arg_sql_tercemar(isi):
                    tercemar = True
            if "$" in badan:
                tercemar = True
        elif buka >= 0:
            isi, _ = _isi_kurung(sisa, buka)
            tercemar = _arg_sql_tercemar(isi)
        builder.setdefault(nama, []).append((cocok.start(1), tercemar))
    for cocok in _SQL_APPEND_RE.finditer(teks_terblanko):
        nama = cocok.group(1)
        if nama not in builder:
            continue
        isi, _ = _isi_kurung(teks_terblanko, cocok.end() - 1)
        if _arg_sql_tercemar(isi):
            builder[nama].append((cocok.start(1), True))
    for sink in _SQL_SINK_BUILDER_RE.finditer(teks_terblanko):
        arg_awal = sink.end()
        arg = teks_terblanko[arg_awal : arg_awal + 1200]
        tercemar = False
        cocok_var = re.match(
            r"([A-Za-z_]\w*)(?:\s*\.\s*toString\s*\(\s*\))?\s*[,)]", arg
        )
        if cocok_var and cocok_var.group(1) in builder:
            tercemar = any(
                nilai
                for offset, nilai in builder[cocok_var.group(1)]
                if offset < sink.start()
            )
        elif arg.lstrip().startswith(("buildString", "StringBuilder", "StringBuffer")):
            # Builder sebaris di argumen sink.
            for app in _SQL_APPEND_POLOS_RE.finditer(arg):
                isi, _ = _isi_kurung(arg, app.end() - 1)
                if _arg_sql_tercemar(isi):
                    tercemar = True
            if "$" in arg.split("}", 1)[0]:
                tercemar = True
        if tercemar:
            _tambah_temuan_di_offset(
                relative_path, relative_posix, lines, teks_terblanko,
                rule, seen, temuan, sink.start(),
            )
    return temuan


def _temuan_shell_tetangga_python(
    relative_path: Path,
    relative_posix: str,
    lines: list[str],
    teks_utuh: str,
    rule: Rule,
    seen: set[tuple[Path, int, str]],
) -> list[dict[str, object]]:
    """Temuan shell_true bentuk tetangga Python (issue #2273)."""
    temuan: list[dict[str, object]] = []
    try:
        pohon = ast.parse(teks_utuh)
    except SyntaxError:
        return temuan
    # Offset awal tiap baris untuk _tambah_temuan_di_offset.
    awal_baris = [0]
    for baris in lines:
        awal_baris.append(awal_baris[-1] + len(baris) + 1)

    def tambah(node: "ast.Call") -> None:
        awal = awal_baris[node.lineno - 1] + node.col_offset
        _tambah_temuan_di_offset(
            relative_path, relative_posix, lines, teks_utuh,
            rule, seen, temuan, awal,
        )

    # Peta alias impor (issue #2654): sp.getoutput / getoutput
    # telanjang / o.posix_spawn sama berbahayanya dengan bentuk
    # berawalan modul aslinya.
    alias_modul: dict[str, str] = {}
    alias_nama: dict[str, tuple[str, str]] = {}
    for node in ast.walk(pohon):
        if isinstance(node, ast.Import):
            for a in node.names:
                if a.name in ("os", "subprocess"):
                    alias_modul[a.asname or a.name] = a.name
        elif isinstance(node, ast.ImportFrom) and node.module in (
                "os", "subprocess"):
            for a in node.names:
                if a.name == "*":
                    # Impor bintang (issue #2718): nama berbahaya
                    # modul itu masuk ruang nama telanjang.
                    for nama_bintang in (
                            "system", "popen", "getoutput",
                            "getstatusoutput", "posix_spawn",
                            "posix_spawnp", "execl", "execle",
                            "execlp", "execlpe", "execv", "execve",
                            "execvp", "execvpe", "spawnl", "spawnle",
                            "spawnlp", "spawnlpe", "spawnv", "spawnve",
                            "spawnvp", "spawnvpe"):
                        alias_nama.setdefault(
                            nama_bintang, (node.module, nama_bintang))
                else:
                    alias_nama[a.asname or a.name] = (
                        node.module, a.name)
    # Alias penugasan (issue #2718): go = subprocess.getoutput
    # lalu go(cmd) sama berbahayanya dengan panggilan langsungnya.
    for node in sorted(
            (n for n in ast.walk(pohon)
             if isinstance(n, ast.Assign)),
            key=lambda n: (n.lineno, n.col_offset)):
        nilai_tugas = node.value
        pasangan = None
        if isinstance(nilai_tugas, ast.Attribute) and isinstance(
                nilai_tugas.value, ast.Name):
            modul_tugas = alias_modul.get(
                nilai_tugas.value.id, nilai_tugas.value.id)
            if modul_tugas in ("os", "subprocess"):
                pasangan = (modul_tugas, nilai_tugas.attr)
        elif isinstance(nilai_tugas, ast.Name) and \
                nilai_tugas.id in alias_nama:
            pasangan = alias_nama[nilai_tugas.id]
        if pasangan:
            for target in node.targets:
                if isinstance(target, ast.Name):
                    alias_nama[target.id] = pasangan

    program_literal: dict[str, str] = {}
    for node in ast.walk(pohon):
        if isinstance(node, ast.Assign) and isinstance(
                node.value, ast.Constant) and isinstance(
                node.value.value, (str, bytes)):
            for target in node.targets:
                if isinstance(target, ast.Name):
                    program_literal[target.id] = (
                        node.value.value.decode("utf-8", "replace")
                        if isinstance(node.value.value, bytes)
                        else node.value.value)

    for node in ast.walk(pohon):
        if not isinstance(node, ast.Call):
            continue
        func = node.func
        modul = None
        nama = None
        if isinstance(func, ast.Name) and func.id in alias_nama:
            modul, nama = alias_nama[func.id]
        elif isinstance(func, ast.Attribute) and isinstance(func.value, ast.Name):
            modul = alias_modul.get(func.value.id, func.value.id)
            nama = func.attr
        elif (
            isinstance(func, ast.Attribute)
            and isinstance(func.value, ast.Call)
            and isinstance(func.value.func, ast.Name)
            and func.value.func.id == "__import__"
            and func.value.args
            and isinstance(func.value.args[0], ast.Constant)
        ):
            modul, nama = func.value.args[0].value, func.attr
        elif (
            isinstance(func, ast.Call)
            and isinstance(func.func, ast.Name)
            and func.func.id == "getattr"
            and len(func.args) >= 2
            and isinstance(func.args[0], ast.Name)
            and isinstance(func.args[1], ast.Constant)
        ):
            modul, nama = func.args[0].id, func.args[1].value
        if modul == "os" and isinstance(nama, str) and (
            nama in ("system", "popen") or nama.startswith("spawn")
        ):
            tambah(node)
            continue
        if modul == "os" and isinstance(nama, str) and (
                nama in ("posix_spawn", "posix_spawnp")
                or nama.startswith("exec")):
            # Program shell pada exec*/posix_spawn* (issue #2718):
            # nilai program dihitung dari literal str/bytes,
            # gabungan literal, dan variabel berpenugasan literal;
            # program tak-dikenal (variabel bebas) gagal-tertutup,
            # sedangkan program terbukti bukan shell
            # (posix_spawn("/bin/ls", ...)) tetap bersih (#2654).
            def nilai_program(expr):
                if isinstance(expr, ast.Constant) and isinstance(
                        expr.value, (str, bytes)):
                    return expr.value.decode(
                        "utf-8", "replace") if isinstance(
                        expr.value, bytes) else expr.value
                if isinstance(expr, ast.BinOp) and isinstance(
                        expr.op, ast.Add):
                    kiri = nilai_program(expr.left)
                    kanan = nilai_program(expr.right)
                    if kiri is not None and kanan is not None:
                        return kiri + kanan
                if isinstance(expr, ast.Name):
                    return program_literal.get(expr.id)
                if isinstance(expr, ast.JoinedStr):
                    bagian = []
                    for nilai_bagian in expr.values:
                        if isinstance(nilai_bagian, ast.Constant):
                            bagian.append(str(nilai_bagian.value))
                        elif isinstance(nilai_bagian,
                                        ast.FormattedValue):
                            dalam = nilai_program(nilai_bagian.value)
                            if dalam is None:
                                return None
                            bagian.append(dalam)
                        else:
                            return None
                    return "".join(bagian)
                return None

            program = nilai_program(node.args[0]) if node.args else None
            if program is None:
                tambah(node)
            elif _adalah_shell(program) or program.rsplit(
                    "/", 1)[-1] in ("su",):
                tambah(node)
            elif program.rsplit("/", 1)[-1] in (
                    "busybox", "toybox", "env", "nice", "nohup",
                    "stdbuf", "xargs", "timeout") and (
                    program == program.rsplit("/", 1)[-1]
                    or program.startswith("/")):
                # Applet/perintah berikutnya dari argv.
                argv = []
                if len(node.args) > 1 and isinstance(
                        node.args[1], (ast.List, ast.Tuple)):
                    argv = [nilai_program(e)
                            for e in node.args[1].elts]
                elif len(node.args) > 1:
                    argv = [nilai_program(a) for a in node.args[1:]]
                perintah = None
                for kandidat in argv[1:]:
                    if kandidat is not None and (
                            kandidat.startswith("-")
                            or re.fullmatch(
                                r"[A-Za-z_]\w*=.*", kandidat, re.S)
                            or re.fullmatch(
                                r"[0-9]+(?:\.[0-9]+)?[smhd]?",
                                kandidat)):
                        continue
                    perintah = kandidat
                    break
                if perintah is None and len(argv) > 1:
                    tambah(node)
                elif perintah is not None and (
                        _adalah_shell(perintah)
                        or perintah.rsplit("/", 1)[-1] == "su"):
                    tambah(node)
            continue
        if modul != "subprocess":
            continue
        if nama in ("getoutput", "getstatusoutput"):
            tambah(node)
            continue
        for kata in node.keywords:
            if kata.arg == "shell":
                nilai = _ast_nilai_konstan(kata.value)
                if nilai is not _AST_TAK_DIKENAL and nilai:
                    tambah(node)
    return temuan


def _temuan_trust_all_tetangga(
    relative_path: Path,
    relative_posix: str,
    lines: list[str],
    teks_terblanko: str,
    rule: Rule,
    seen: set[tuple[Path, int, str]],
) -> list[dict[str, object]]:
    """Temuan trust_all_certs bentuk tetangga (issue #2272)."""
    temuan: list[dict[str, object]] = []

    def tambah(awal: int) -> None:
        _tambah_temuan_di_offset(
            relative_path, relative_posix, lines, teks_terblanko,
            rule, seen, temuan, awal,
        )

    for pola in _TRUST_TETANGGA_RES:
        for cocok in pola.finditer(teks_terblanko):
            tambah(cocok.start())
    # Badan check*Trusted hanya return/Unit/log = trust-all.
    for cocok in _CHECK_TRUSTED_RE.finditer(teks_terblanko):
        buka = cocok.end() - 1
        akhir = _akhir_kurung_kurawal(teks_terblanko, buka)
        if akhir is None:
            continue
        badan = teks_terblanko[buka + 1 : akhir - 1]
        if badan.strip() and _TRUST_BLOK_BERSIH_RE.match(badan):
            tambah(cocok.start())
    # Blok HostnameVerifier (padding berapa pun): return/-> true-expr
    # di dalam kurung kurawal pasangannya, atau badan true-expr saja.
    for cocok in _HOSTNAME_VERIFIER_RE.finditer(teks_terblanko):
        buka = teks_terblanko.find("{", cocok.end(), cocok.end() + 200)
        if buka < 0:
            continue
        akhir = _akhir_kurung_kurawal(teks_terblanko, buka)
        if akhir is None:
            continue
        badan = teks_terblanko[buka + 1 : akhir - 1]
        if _TRUE_DALAM_BLOK_RE.search(badan) or re.fullmatch(
            r"\s*" + _TRUE_EXPR + r"\s*", badan
        ):
            tambah(cocok.start())
    return temuan


def _temuan_xss_sink_tetangga(
    relative_path: Path,
    relative_posix: str,
    lines: list[str],
    teks_utuh: str,
    teks_terblanko: str,
    rule: Rule,
    seen: set[tuple[Path, int, str]],
) -> list[dict[str, object]]:
    """Temuan dom_xss_source sink tetangga (issue #2270)."""
    temuan: list[dict[str, object]] = []
    kandidat: list[tuple[int, int]] = []  # (awal sink, awal RHS)
    for cocok in _XSS_TETANGGA_RE.finditer(teks_utuh):
        kandidat.append((cocok.start(), cocok.end()))
    for cocok in _XSS_UNICODE_IDENT_RE.finditer(teks_utuh):
        if "\\u" not in cocok.group(1):
            continue
        if _decode_unicode_ident(cocok.group(1)) in ("innerHTML", "outerHTML"):
            kandidat.append((cocok.start(), cocok.end()))
    if not kandidat:
        return temuan
    peta_alias = _peta_xss_alias(teks_terblanko)
    for awal_sink, pos_rhs in kandidat:
        # Awal sink wajib di kode, bukan di string/komentar.
        if teks_terblanko[awal_sink] == " " and teks_utuh[awal_sink] != " ":
            continue
        akhir = teks_terblanko.find(";", pos_rhs, pos_rhs + 1200)
        if akhir < 0:
            akhir = min(len(teks_terblanko), pos_rhs + 1200)
        rhs = teks_terblanko[pos_rhs:akhir]
        tercemar = _rhs_xss_tercemar(rhs, pos_rhs, peta_alias) or any(
            _field_mengalir_dalam_argumen(rhs, cocok.start(), cocok.end())
            for pola in (_XSS_FIELD_TITIK_RE, _XSS_FIELD_KURUNG_RE)
            for cocok in pola.finditer(rhs)
        )
        if tercemar:
            _tambah_temuan_di_offset(
                relative_path, relative_posix, lines, teks_terblanko,
                rule, seen, temuan, awal_sink,
            )
    return temuan


# Awalan rahasia yang sama dengan aturan secret_split_literal di
# atas (issue #2073, residu #2049): literal pertama rantai wajib
# memuat salah satunya, dengan paling banyak 16 karakter sebelumnya
# — cerminan `[^"'\n]{0,16}` pola aturan (mis. `"TOKEN=ghp_"` sah,
# awalan yang terkubur jauh di dalam literal panjang bukan).
_SECRET_SPLIT_PREFIX_RE = re.compile(
    r"(?:github_pat_|ghp_|gho_|ghu_|ghs_|ghr_|AKIA|ASIA|(?<![A-Za-z0-9])(?:ABIA|ACCA|AIDA|AROA|AGPA|AIPA|ANPA|ANVA|APKA)|AIza|xox[baprse]-"
    r"|(?:sk|rk)_(?:live|test)_|npm_|glpat-|whsec_"
    r"|sk-proj-|sk-ant-api03-|sk-ant-oat01-|sk-svcacct-|sk-admin-|sk-or-v1-|sk-ant-admin01-"
    # `sk-` telanjang: lookbehind menolak kata yang menempel
    # (`mask-`), DAN lookahead menuntut sisa literal hanya berisi
    # karakter token sampai akhir literal — awalan di tengah
    # literal panjang (`<div class="sk-cell">…`, kelas skeleton
    # di remote.src.html) bukan awalan kunci, melainkan kata di
    # tengah markup; tanpa lookahead ini kedua situs itu ikut
    # tertuduh begitu disambung `+` ke literal lanjutan.
    # 12 keluarga token modern (issue #2211): pola yang sama —
    # lookbehind menolak kata yang menempel (`msg.` untuk
    # `SG.`, `a1//`, `KeyJ`, `shf_`), dan lookahead menuntut
    # sisa literal hanya berisi karakter token (termasuk `.`
    # untuk `SG.`/JWT dan `/` untuk `1//`) sampai akhir
    # literal, supaya awalan yang jadi kata di tengah prosa
    # tak tertuduh begitu disambung ke literal lanjutan.
    # 38 keluarga token runtime (issue #2257): pola yang sama
    # untuk awalan khas (`r8_`, `pypi-`, `dckr_pat_`, kelima
    # GitLab, `xapp-`/`xoxo-`, `sbp_`, `lin_api_`, ketiga
    # Shopify, `ntn_`, `ATATT3`, kedua Grafana, `tvly-`,
    # `dp.pt.`, `PMAK-`, `pscale_tkn_`, `fo1_`, kedua
    # Tailscale). Keluarga generik-pendek memakai lookahead
    # yang lebih ketat dari pola #2211, karena lookahead
    # token-char saja tak membedakan mereka dari kata biasa:
    # `SK`/`AC`/`dapi`/`key-`/`xkeysib-` menuntut sisa heks
    # (`SKILL`, `ACCESS`, `key-value` gugur); `secret_`
    # menuntut sisa kosong atau >=20 alfanumerik
    # (`secret_key`/`secret_value` gugur); `pat` menuntut
    # sisa kosong atau 14 alfanumerik + `.` + heks opsional
    # (`pattern`/`path` gugur — kata 17-huruf berawalan `pat`
    # yang ekornya persis 14 huruf adalah satu-satunya celah
    # sisa, diterima); `fw_` menuntut sisa kosong atau >=10
    # alfanumerik (`fw_update`/`fw_version` gugur). `SK`/
    # `AC` memakai `(?-i:...)` seperti aturan whole-form-nya.
    # 15 keluarga token runtime (issue #2259): pola yang sama
    # untuk awalan khas (`sq0csp-`, `doo_v1_`/`dor_v1_`,
    # URL webhook Slack) dan kesembilan ID-kunci AWS di
    # atas (lookbehind seperti di aturan split: `ANPA`
    # menembak kata `tanpa` bila polos — lihat komentar di
    # sana). Token bot Discord memakai lookahead penambat
    # seperti `pat` #2257: `(?-i:[MN])` hanya bila sisanya
    # 23 karakter + `.` + 0-6 karakter lalu akhir literal
    # (belahan segmen-1 saja, atau segmen-1 + segmen-2) —
    # kata 23-huruf berawalan `M`/`N` gugur, begitu pula
    # `m` kecil. `sk-` telanjang yang sudah ada menutup
    # DeepSeek — tak ditambah duplikat.
    r"|(?<![A-Za-z0-9])sk-(?=[0-9A-Za-z_-]*$)"
    r"|(?<![A-Za-z0-9])dop_v1_(?=[0-9A-Za-z_.-/]*$)"
    r"|(?<![A-Za-z0-9])shpat_(?=[0-9A-Za-z_.-/]*$)"
    r"|(?<![A-Za-z0-9])sq0atp-(?=[0-9A-Za-z_.-/]*$)"
    r"|(?<![A-Za-z0-9])hf_(?=[0-9A-Za-z_.-/]*$)"
    r"|(?<![A-Za-z0-9])gsk_(?=[0-9A-Za-z_.-/]*$)"
    r"|(?<![A-Za-z0-9])SG\.(?=[0-9A-Za-z_.-/]*$)"
    r"|(?<![A-Za-z0-9])xai-(?=[0-9A-Za-z_.-/]*$)"
    r"|(?<![A-Za-z0-9])pplx-(?=[0-9A-Za-z_.-/]*$)"
    r"|(?<![A-Za-z0-9])ya29\.(?=[0-9A-Za-z_.-/]*$)"
    r"|(?<![A-Za-z0-9])GOCSPX-(?=[0-9A-Za-z_.-/]*$)"
    r"|(?<![A-Za-z0-9])1//(?=[0-9A-Za-z_.-/]*$)"
    r"|(?<![A-Za-z0-9])eyJ(?=[0-9A-Za-z_.-/]*$)"
    r"|(?<![A-Za-z0-9])r8_(?=[0-9A-Za-z_.-/]*$)"
    r"|(?<![A-Za-z0-9])pypi-(?=[0-9A-Za-z_.-/]*$)"
    r"|(?<![A-Za-z0-9])dckr_pat_(?=[0-9A-Za-z_.-/]*$)"
    r"|(?<![A-Za-z0-9])(?:gldt|glrt|glcbt|glptt|gloas)-(?=[0-9A-Za-z_.-/]*$)"
    r"|(?<![A-Za-z0-9])xapp-(?=[0-9A-Za-z_.-/]*$)"
    r"|(?<![A-Za-z0-9])xoxo-(?=[0-9A-Za-z_.-/]*$)"
    r"|(?<![A-Za-z0-9])sbp_(?=[0-9A-Za-z_.-/]*$)"
    r"|(?<![A-Za-z0-9])lin_api_(?=[0-9A-Za-z_.-/]*$)"
    r"|(?<![A-Za-z0-9])(?:shppa|shpca|shpss)_(?=[0-9A-Za-z_.-/]*$)"
    r"|(?<![A-Za-z0-9])ntn_(?=[0-9A-Za-z_.-/]*$)"
    r"|(?<![A-Za-z0-9])dapi(?=[0-9A-Fa-f]*$)"
    r"|(?<![A-Za-z0-9])ATATT3(?=[0-9A-Za-z_.-/]*$)"
    r"|(?<![A-Za-z0-9])(?:glsa|glc)_(?=[0-9A-Za-z_.-/]*$)"
    r"|(?<![A-Za-z0-9])tvly-(?=[0-9A-Za-z_.-/]*$)"
    r"|(?<![A-Za-z0-9])fw_(?=(?:[0-9A-Za-z]{10,})?$)"
    r"|(?<![A-Za-z0-9])dp\.pt\.(?=[0-9A-Za-z_.-/]*$)"
    r"|(?<![A-Za-z0-9])(?-i:SK)(?=[0-9A-Fa-f]*$)"
    r"|(?<![A-Za-z0-9])(?-i:AC)(?=[0-9A-Fa-f]*$)"
    r"|(?<![A-Za-z0-9])xkeysib-(?=[0-9A-Fa-f]*$)"
    r"|(?<![A-Za-z0-9])PMAK-(?=[0-9A-Za-z_.-/]*$)"
    r"|(?<![A-Za-z0-9])pscale_tkn_(?=[0-9A-Za-z_.-/]*$)"
    r"|(?<![A-Za-z0-9])fo1_(?=[0-9A-Za-z_.-/]*$)"
    r"|(?<![A-Za-z0-9])tskey-(?:api|auth)-(?=[0-9A-Za-z_.-/]*$)"
    r"|(?<![A-Za-z0-9])secret_(?=(?:[0-9A-Za-z]{20,})?$)"
    r"|(?<![A-Za-z0-9])pat(?=(?:[0-9A-Za-z]{14}(?:\.[0-9A-Fa-f]*)?)?$)"
    r"|(?<![A-Za-z0-9])key-(?=[0-9A-Fa-f]*$)"
    r"|(?<![A-Za-z0-9])sq0csp-(?=[0-9A-Za-z_.-/]*$)"
    r"|(?<![A-Za-z0-9])(?:doo|dor)_v1_(?=[0-9A-Za-z_.-/]*$)"
    r"|(?<![A-Za-z0-9])(?-i:[MN])(?=[0-9A-Za-z_-]{23}(?:\.[0-9A-Za-z_-]{0,6})?$)"
    r"|(?<![A-Za-z0-9])https://hooks\.slack\.com/services/(?=[0-9A-Za-z_.-/]*$))",
    re.IGNORECASE,
)
# Literal string satu baris berkutip-ganda/-tunggal, sadar escape
# (`\"` bukan penutup). Dipakai lintasan belah di bawah, bukan
# aturan regex: regex tak bisa menjumlah panjang rantai.
_LITERAL_RE = re.compile(r"""(["'])(?:\\.|(?!\1)[^\\\n])*\1""")
# Bentuk ulang `.repeat(N)` (Kotlin/Java/JS, issue #2102, residu
# #2073): `"X".repeat(36)` sama panjangnya dengan `"X" * 36`
# (Python) — panjang efektif = panjang literal × N. Argumen
# bernama Kotlin (`times = 36`) ikut dikenali; argumen variabel
# (`.repeat(n)`) tak bisa dinilai dan hanya menyumbang panjang
# literalnya, tetapi kurungnya tetap dilewati agar rantai
# sesudahnya (`+ "AAA…"`) tetap dijumlah.
_REPEAT_ANGKA_RE = re.compile(
    r"[ \t]*\.[ \t]*repeat[ \t]*\([ \t]*(?:times[ \t]*=[ \t]*)?(\d+)[ \t]*\)"
)
_REPEAT_APA_SAJA_RE = re.compile(r"[ \t]*\.[ \t]*repeat[ \t]*\([^)\n]*\)")
# Penugasan sederhana `nama = "literal"` (issue #2102, residu
# #2073): Kotlin `val`/`var`, JS `const`/`let`, Java `final`/
# `String`, atau Python tanpa kata kunci (sampai dua kata kunci
# berurutan, mis. `final String`). Penugasan harus diawali awal
# baris / `;` / `{` / `}` agar `obj.field = …` (atribut) dan
# `a == "…"` (perbandingan) tak terbaca sebagai penugasan; `=`
# tunggal (bukan `==`), bukan `+=`/`-=` (operator gabung, yang
# huruf sebelum `=`-nya bukan spasi).
_ASSIGN_RE = re.compile(
    r"(?:^|[;{}\n])[ \t]*(?:(?:val|var|const|let|final|static|String)[ \t]+){0,2}"
    r"([A-Za-z_][A-Za-z0-9_]*)[ \t]*=(?!=)",
    re.MULTILINE,
)
# Satu pengenal (dipakai lintasan variabel, di bawah).
_IDENT_RE = re.compile(r"[A-Za-z_][A-Za-z0-9_]*")
# Operator gabung `+=` (issue #2147): `x += "…"` pada variabel
# yang memegang awalan — bentuknya sama dengan `x = x + "…"`
# tetapi _ASSIGN_RE sengaja menolak `+=`, jadi tak pernah
# tercatat sebagai penugasan maupun pemakaian.
_PLUS_ASSIGN_RE = re.compile(
    r"(?:^|[;{}\n])[ \t]*([A-Za-z_][A-Za-z0-9_]*)[ \t]*\+=(?!=)",
    re.MULTILINE,
)
# Konstruksi StringBuilder dengan penugasan (issue #2147):
# `val sb = StringBuilder("…")`, Java `new StringBuilder("…")`
# ikut; kelompok 1 = nama variabel, kelompok 2 = kata
# `StringBuilder` (kunci rantai tanpa variabel).
_BUILDER_ASSIGN_RE = re.compile(
    r"(?:^|[;{}\n])[ \t]*(?:(?:val|var|const|let|final|static|String)[ \t]+){0,2}"
    r"([A-Za-z_][A-Za-z0-9_]*)[ \t]*=(?!=)[ \t]*(?:new[ \t]+)?(StringBuilder)[ \t]*\(",
    re.MULTILINE,
)
# Konstruksi StringBuilder mana pun (termasuk yang berantai tanpa
# variabel: `StringBuilder("…").append(…)`); kelompok 1 = kata
# `StringBuilder`.
_BUILDER_APA_SAJA_RE = re.compile(r"(?:new[ \t]+)?(StringBuilder)[ \t]*\(")
# Pemanggilan `.append(` / `.format(` (spasi/tab diizinkan).
_APPEND_RE = re.compile(r"\.[ \t]*append[ \t]*\(")
_FORMAT_RE = re.compile(r"\.[ \t]*format[ \t]*\(")
# `buildString` Kotlin (issue #2183): `val x = buildString {
# append("ghp_"); append("AAA…") }` merakit secret yang sama
# dengan StringBuilder, tetapi lintasan lama hanya mengenal
# konstruksi StringBuilder — idiom ini hidup di 6 situs
# produksi repo ini (LogActivity, MediaStream, CrashLog,
# SocialMediaExtractor, MainActivity x2) yang merakit header
# log/nama berkas/body JSON, bukan secret.
_BUILDSTRING_RE = re.compile(r"(?<![A-Za-z0-9_])buildString\b")
# Pemanggilan `.append(`/`.appendLine(` (spasi/tab diizinkan).
_APPEND_APA_SAJA_RE = re.compile(r"\.[ \t]*append(?:Line)?[ \t]*\(")
# Pemanggilan telanjang `append(`/`appendLine(` di dalam lambda
# buildString (penerimanya StringBuilder implisit): bukan
# didahului `.`/huruf/angka/`_` — `xappend(`/`.append(` tak
# termasuk.
_BARE_APPEND_RE = re.compile(r"(?<![A-Za-z0-9_.])append(?:Line)?[ \t]*\(")
# Bentuk statis `String.format(` / `java.lang.String.format(`.
_STRING_FORMAT_RE = re.compile(
    r"(?<![A-Za-z0-9_.])(?:java\.lang\.)?String[ \t]*\.[ \t]*format[ \t]*\("
)
# Placeholder string `%s` / `%1$s` (issue #2147): `%d` dan
# kawan-kawan tak dihitung — sufiks rahasia adalah string,
# bukan angka.
_FORMAT_PENANDA_RE = re.compile(r"%(\d+\$)?s")


def _pengali_ulang(teks: str, pos: int) -> tuple[int, int]:
    """Faktor pengali + posisi sesudah bentuk ulang yang mengikuti
    literal yang berakhir di [pos] (`"X" * N` atau
    `"X".repeat(N)`), atau (1, pos) bila tak ada bentuk ulang.

    Perilaku lama dipertahankan: `*` tanpa angka (`"X" * n`)
    mengembalikan posisi tepat sesudah literal (bukan sesudah
    `*`), dan tanpa pengali posisi dibiarkan sesudah spasi/tab
    yang sudah dilewati — persis seperti blok `* N` yang
    digantikan fungsi ini di _jumlah_rantai.
    """
    awal = pos
    while pos < len(teks) and teks[pos] in " \t":
        pos += 1
    if pos < len(teks) and teks[pos] == "*":
        j = pos + 1
        while j < len(teks) and teks[j] in " \t":
            j += 1
        angka = re.match(r"\d+", teks[j:])
        if angka is not None:
            digit = angka.group(0)
            # Batas int Python atas literal digit raksasa.
            faktor = int(digit) if len(digit) <= 6 else 1000000
            return faktor, j + len(digit)
        return 1, awal
    angka = _REPEAT_ANGKA_RE.match(teks, pos)
    if angka is not None:
        digit = angka.group(1)
        faktor = int(digit) if len(digit) <= 6 else 1000000
        return faktor, angka.end()
    lewati = _REPEAT_APA_SAJA_RE.match(teks, pos)
    if lewati is not None:
        return 1, lewati.end()
    return 1, pos


def _jumlah_rantai(
    teks_utuh: str, teks_terblanko: str, pos: int, awal: int
) -> tuple[int, int]:
    """Jumlah panjang efektif rantai literal lanjutan mulai [pos]
    (tepat sesudah literal pertama, atau sesudah pengali ulangnya).

    Tiap lanjutan dipisah `+` opsional dan whitespace, termasuk
    newline; panjangnya DIJUMLAH dengan ambang 10 yang sama
    dengan aturan lama, kini atas total, bukan per literal.
    Bentuk ulang (`"X" * N`, `"X".repeat(N)`) dikali lewat
    _pengali_ulang; `"X" * n` / `.repeat(n)` berargumen variabel
    hanya menyumbang panjang literalnya. Penjaga agar kode sah
    tetap bersih (sama seperti lintasan #2073): lanjutan tanpa
    `+` yang menyeberangi LEBIH dari satu newline bukan
    kelanjutan (itu pernyataan lain); lanjutan tanpa `+` di
    baris berikut yang ISINYA SENDIRI berawalan rahasia adalah
    awal ekspresi sendiri, bukan sambungan; rantai dibatasi 20
    literal / 2000 karakter; awal lanjutan wajib di kode (bukan
    di dalam string/komentar). Mengembalikan (total, pos_akhir).
    """
    total = 0
    jumlah = 0
    while jumlah < 20 and pos - awal <= 2000:
        jeda_awal = pos
        while pos < len(teks_utuh) and teks_utuh[pos] in " \t\r\n":
            pos += 1
        punya_plus = False
        if pos < len(teks_utuh) and teks_utuh[pos] == "+":
            punya_plus = True
            pos += 1
            while pos < len(teks_utuh) and teks_utuh[pos] in " \t\r\n":
                pos += 1
        baris_baru = teks_utuh.count("\n", jeda_awal, pos)
        if not punya_plus and baris_baru > 1:
            break
        lanjut = _LITERAL_RE.match(teks_utuh, pos)
        if lanjut is None:
            break
        if teks_terblanko[lanjut.start()] == " " and teks_utuh[lanjut.start()] != " ":
            break
        isi_lanjut = lanjut.group(0)[1:-1]
        # Lanjutan tanpa `+` di baris berikut yang isinya
        # sendiri berawalan rahasia adalah awal ekspresi
        # sendiri, bukan sambungan — jangan ditelan (lihat
        # dok _temuan_split_literal). Sama baris atau sesudah
        # `+`, penjaga ini tak berlaku: di sana sambungannya
        # eksplisit.
        if baris_baru >= 1 and not punya_plus:
            awalan_lanjut = _SECRET_SPLIT_PREFIX_RE.search(isi_lanjut)
            if awalan_lanjut is not None and awalan_lanjut.start() <= 16:
                break
        # Escape (`\"`, `\\`, ...) dihitung satu karakter isi.
        panjang = len(re.sub(r"\\.", "X", isi_lanjut))
        pos = lanjut.end()
        # Bentuk ulang: `"X" * N` — spasi/tab saja sebelum `*`
        # (bintang di baris berikut bukan pola ini); begitu pula
        # `"X".repeat(N)` (issue #2102).
        faktor, pos = _pengali_ulang(teks_utuh, pos)
        panjang *= faktor
        total += panjang
        jumlah += 1
        if total >= 10:
            break
    return total, pos


def _tambah_temuan_split(
    relative_path: Path,
    relative_posix: str,
    lines: list[str],
    teks_utuh: str,
    rule: Rule,
    seen: set[tuple[Path, int, str]],
    temuan: list[dict[str, object]],
    awal: int,
) -> None:
    """Satu temuan secret_split_literal pada offset [awal] (baris
    literal pertama / baris pemakaian variabel), dengan dedupe +
    suppression yang sama untuk semua lintasan belah (temuan
    dipetakan ke baris [awal]).
    """
    baris_ke = teks_utuh.count("\n", 0, awal) + 1
    baris = lines[baris_ke - 1]
    kolom = awal - (teks_utuh.rfind("\n", 0, awal) + 1)
    kunci = (relative_path, baris_ke, rule.rule_id)
    if kunci in seen:
        return
    if ignored_on_line(baris, rule.rule_id):
        _catat_suppressed(relative_posix, baris_ke, rule, "audit-ignore", baris)
        return
    sebelumnya = lines[baris_ke - 2] if baris_ke > 1 else None
    penanda_next = _next_ignore_match(sebelumnya) if sebelumnya else None
    if penanda_next and rule.rule_id in (
        bagian.strip() for bagian in penanda_next.group(1).split(",")
    ):
        _catat_suppressed(relative_posix, baris_ke, rule, "audit-ignore-next", baris)
        return
    if (rule.rule_id, relative_posix) in ACCEPTED_RISKS:
        _catat_suppressed(relative_posix, baris_ke, rule, "accepted-risk", baris)
        return
    seen.add(kunci)
    kutipan = _excerpt_aman(baris, rule.rule_id)
    temuan.append(
        {
            "path": relative_posix,
            "line": baris_ke,
            "column": kolom + 1,
            "rule_id": rule.rule_id,
            "severity": rule.severity,
            "title": rule.title,
            "excerpt": kutipan,
        }
    )


# Anggota yang nilainya angka/boolean, bukan string (issue #2123):
# `a + suffix.length` merakit angka (panjang), bukan rahasia —
# begitu pula `.size`/`.count` dan predikat `.isEmpty()`/
# `.isBlank()`/`.isNotEmpty()`/`.isNotBlank()`, serta `.hashCode`.
# Indeks tunggal (`suffix[0]`) hanya satu karakter. Akses-akses
# ini BUKAN sufiks string, jadi pengenal tak-dikenal yang diikuti
# salah satunya tidak dicurigai; rantai literal sesudahnya tetap
# dinilai (`a + suffix[0] + "AAA…"` tetap bisa menembak lewat
# literalnya).
_SPLIT_BUKAN_STRING = frozenset(
    {
        "length", "size", "count", "isEmpty", "isBlank",
        "isNotEmpty", "isNotBlank", "hashCode",
    }
)
_BUKAN_STRING_INDEKS_RE = re.compile(r"\[\s*\d+\s*\]")


def _lewati_akses_bukan_string(teks: str, pos: int) -> int | None:
    """Posisi sesudah akses anggota bukan-string yang mengikuti
    pengenal di [pos] (`… .length`, `… [0]`), atau None bila
    lanjutannya bukan akses semacam itu. Spasi/tab sebelum
    `.`/`[` diizinkan; anggota lain (field/metode string),
    pemanggil, dan pengenal telanjang mengembalikan None —
    nilainya tak terbaca sebagai sufiks string dan dicurigai di
    pemanggil (_temuan_split_variabel).
    """
    while pos < len(teks) and teks[pos] in " \t":
        pos += 1
    if pos < len(teks) and teks[pos] == ".":
        j = pos + 1
        while j < len(teks) and teks[j] in " \t":
            j += 1
        anggota = _IDENT_RE.match(teks, j)
        if anggota is not None and anggota.group(0) in _SPLIT_BUKAN_STRING:
            return anggota.end()
        return None
    if pos < len(teks) and teks[pos] == "[":
        indeks = _BUKAN_STRING_INDEKS_RE.match(teks, pos)
        if indeks is not None:
            return indeks.end()
        return None
    return None


def _rincian_turunan(
    teks_utuh: str, teks_terblanko: str, pos: int
) -> tuple[str, tuple] | None:
    """Rincian rakit turunan mulai [pos] (`sumber + sufiks`,
    issue #2182): (sumber, sufiks) atau None bila sisi kanannya
    bukan rakit satu `+` yang terbaca.

    Sufiks berupa literal string (panjang efektifnya termasuk
    bentuk ulang dan rantai `+` sesudahnya, seperti penugasan
    literal) atau pengenal telanjang (panjangnya dibaca dari
    peta saat penyelesaian, ditambah rantai literal sesudahnya);
    akses anggota/pemanggil/indeks — `b.length`, `b[0]`,
    `f()` — bukan sufiks string dan mengembalikan None. Awal
    awalan di dalam literal sufiks ikut dicatat: turunan yang
    sumbernya bukan pemegang awalan tetapi sufiksnya mengandung
    awalan tetap mewarisi awalan bila awalan itu jatuh <=16
    karakter dari awal rakitan (cerminan batas 16 penugasan
    literal langsung).
    """
    sumber = _IDENT_RE.match(teks_utuh, pos)
    if sumber is None:
        return None
    if teks_terblanko[sumber.start()] == " " and teks_utuh[sumber.start()] != " ":
        return None
    pos = sumber.end()
    while pos < len(teks_utuh) and teks_utuh[pos] in " \t\r\n":
        pos += 1
    if pos >= len(teks_utuh) or teks_utuh[pos] != "+":
        return None
    pos += 1
    if pos < len(teks_utuh) and teks_utuh[pos] == "+":
        return None
    while pos < len(teks_utuh) and teks_utuh[pos] in " \t\r\n":
        pos += 1
    literal = _LITERAL_RE.match(teks_utuh, pos)
    if literal is not None:
        if teks_terblanko[literal.start()] == " " and teks_utuh[literal.start()] != " ":
            return None
        isi = literal.group(0)[1:-1]
        _faktor, pos = _pengali_ulang(teks_utuh, literal.end())
        panjang = len(re.sub(r"\\.", "X", isi)) * _faktor
        tambahan, _akhir = _jumlah_rantai(
            teks_utuh, teks_terblanko, pos, literal.start()
        )
        panjang += tambahan
        awalan = _SECRET_SPLIT_PREFIX_RE.search(isi)
        awal_awalan = awalan.start() if awalan is not None else None
        return sumber.group(0), ("literal", panjang, awal_awalan)
    ident = _IDENT_RE.match(teks_utuh, pos)
    if ident is None:
        return None
    if teks_terblanko[ident.start()] == " " and teks_utuh[ident.start()] != " ":
        return None
    sesudah = ident.end()
    while sesudah < len(teks_utuh) and teks_utuh[sesudah] in " \t":
        sesudah += 1
    if sesudah < len(teks_utuh) and teks_utuh[sesudah] in ".[(":
        return None
    tambahan, _akhir = _jumlah_rantai(
        teks_utuh, teks_terblanko, sesudah, ident.start()
    )
    return sumber.group(0), ("ident", ident.group(0), tambahan)


def _peta_tetapan(
    teks_utuh: str, teks_terblanko: str
) -> dict[str, list[tuple[int, int, bool]]]:
    """Peta nama -> [(offset_penugasan, panjang_efektif,
    punya_awalan)] atas penugasan literal langsung
    (`nama = "literal"`, termasuk rantai lanjutan dan bentuk
    ulang pada sisi kanannya) beserta alias murni (issue #2146).

    Alias `c = a` (sisi kanan hanya satu pengenal, tanpa
    `.`/`[`/`(`/operator sesudahnya) mewarisi entri sumbernya:
    entri sumber TERAKHIR sebelum offset alias yang berlaku,
    disalin dengan offset alias — jadi penugasan ulang sumber
    sesudah alias tak mengubah isi alias, dan alias sebelum
    sumber dipegangi literal tak mewarisi apa pun. Rantai alias
    (`d = c`, `c = a`) diselesaikan iteratif sampai titik-tetap
    (dibatasi jumlah alias + 1 putaran, jadi siklus `a = b;
    b = a` berhenti tanpa entri); daftar tiap nama diurutkan
    offset agar pemakaian "penugasan terakhir sebelum titik
    ini" di pemanggil tetap benar. Rakit turunan (issue #2182)
    `c = a + "x"` / `c = a + b` mewarisi dengan cara yang sama:
    panjangnya = panjang sumber + panjang sufiks, awalan
    diwarisi dari sumber (atau dari literal sufiks yang
    mengandung awalan, bila <=16 karakter dari awal rakitan) —
    jadi rakit dua lompatan (`c = a + "x"; x = c + "AAA…"`)
    kini tertutup, termasuk rantai turunan (`d = c + "y"`).
    Entri turunan dicatat juga bila hasilnya BUKAN pemegang
    awalan (seperti penugasan literal non-awalan): tanpanya,
    penugasan ulang atas pemegang awalan lewat rakitan
    (`c = label + "x"` sesudah `c = "ghp_"`) akan membiarkan
    entri awalan lama tetap berlaku. Bukan alias/turunan:
    `c = a.length` / `c = a[0]` (bukan string), `c = c`
    (penugasan ke diri sendiri — kecuali bentuk rakit
    `c = c + "x"`, yang sah menambah isi `c`), dan rakit
    bersumber tak-dikenal tanpa jangkar awalan (`c = unknown +
    "x"`: tak tercatat sebagai pemegang awalan — baris
    pemakaiannya tetap bersih — tetapi dicatat sebagai entri
    non-awalan supaya penugasan ulang lewat rakitan itu
    membayangi entri awalan lama; mencatatnya sebagai pemegang
    awalan akan menuduh gabungan label/pesan biasa mana pun).
    Turunan bersufiks tak-dikenal (`c = a + suffix`, issue
    #2219) kini tercatat: panjang sufiks diasumsikan bisa >=10
    (fail-closed seperti #2123), jadi `c` mewarisi status
    pemegang awalan dari sumbernya; turunan bersumber
    tak-dikenal yang sufiks literanya mengandung awalan
    (`c = unknown + "ghp_"`) ikut tercatat sebagai pemegang
    awalan (panjang sumber diasumsikan 0 atas batas 16).
    """
    # nama -> [(offset_penugasan, panjang_efektif, punya_awalan)]
    tetapan: dict[str, list[tuple[int, int, bool]]] = {}
    # [(offset_alias, target, sumber)] — diselesaikan sesudah
    # semua literal terkumpul (alias bisa menunjuk ke depan
    # secara tekstual? tidak: sumber harus mendahului alias).
    alias: list[tuple[int, str, str]] = []
    # [(offset, target, sumber, sufiks)] — rakit turunan, issue
    # #2182; sufiks ("literal", panjang, awal_awalan) atau
    # ("ident", nama, rantai_lanjutan).
    turunan: list[tuple[int, str, str, tuple]] = []
    for tetapkan in _ASSIGN_RE.finditer(teks_utuh):
        nama = tetapkan.group(1)
        awal_nama = tetapkan.start(1)
        if teks_terblanko[awal_nama] == " " and teks_utuh[awal_nama] != " ":
            continue
        pos = tetapkan.end()
        while pos < len(teks_utuh) and teks_utuh[pos] in " \t\r\n":
            pos += 1
        literal = _LITERAL_RE.match(teks_utuh, pos)
        if literal is None:
            # Alias murni: sisi kanan hanya satu pengenal lalu
            # akhir pernyataan (`;`, newline, `}`, akhir teks)
            # atau komentar baris — tanpa akses/pemanggil/
            # operator sesudahnya.
            ident = _IDENT_RE.match(teks_utuh, pos)
            if ident is None:
                continue
            if teks_terblanko[ident.start()] == " " and teks_utuh[ident.start()] != " ":
                continue
            sisa = teks_utuh[ident.end():].split("\n", 1)[0].strip()
            if sisa == "" or sisa.startswith(";") or sisa.startswith("//"):
                if ident.group(0) == nama:
                    continue
                alias.append((awal_nama, nama, ident.group(0)))
                continue
            # Rakit turunan (issue #2182): `c = a + "x"` /
            # `c = a + b` — sisi kanan bukan literal langsung
            # maupun alias, tetapi rakit satu `+` atas pemegang
            # awalan; dicatat sebagai kandidat dan diselesaikan
            # di titik-tetap di bawah (seperti alias).
            rincian = _rincian_turunan(teks_utuh, teks_terblanko, pos)
            if rincian is not None:
                turunan.append((awal_nama, nama, rincian[0], rincian[1]))
            continue
        if teks_terblanko[literal.start()] == " " and teks_utuh[literal.start()] != " ":
            continue
        isi = literal.group(0)[1:-1]
        _faktor, pos = _pengali_ulang(teks_utuh, literal.end())
        panjang = len(re.sub(r"\\.", "X", isi)) * _faktor
        # Rantai lanjutan pada sisi kanan penugasan ikut dihitung
        # (`b = "AAAA" + "AAAA"` memegang 8 karakter).
        tambahan, _akhir = _jumlah_rantai(teks_utuh, teks_terblanko, pos, literal.start())
        panjang += tambahan
        awalan = _SECRET_SPLIT_PREFIX_RE.search(isi)
        punya_awalan = awalan is not None and awalan.start() <= 16
        tetapan.setdefault(nama, []).append((awal_nama, panjang, punya_awalan))
    # Daftar tiap nama DIURUTKAN sebelum titik-tetap: pemindaian
    # "entri terakhir sebelum offset" di bawah berhenti (`break`)
    # pada entri pertama yang lebih muda, jadi daftar yang
    # tercampur literal + alias (alias ditambahkan sesudah
    # literal) akan memutus terlalu dini bila tak diurutkan.
    for daftar in tetapan.values():
        daftar.sort(key=lambda entri: entri[0])
    for _putaran in range(len(alias) + len(turunan) + 1):
        berubah = False
        for offset_alias, target, sumber in alias:
            entri_sumber = None
            for entri in tetapan.get(sumber, []):
                if entri[0] < offset_alias:
                    entri_sumber = entri
                else:
                    break
            if entri_sumber is None:
                continue
            baru = (offset_alias, entri_sumber[1], entri_sumber[2])
            daftar = tetapan.setdefault(target, [])
            if baru not in daftar:
                daftar.append(baru)
                daftar.sort(key=lambda entri: entri[0])
                berubah = True
        for offset_turunan, target, sumber, sufiks in turunan:
            entri_sumber = None
            for entri in tetapan.get(sumber, []):
                if entri[0] < offset_turunan:
                    entri_sumber = entri
                else:
                    break
            if entri_sumber is None:
                # Sumber tak-dikenal (issue #2219, residu #2182):
                # turunan tak bisa mewarisi panjang/awalannya,
                # tetapi tetap dicatat supaya penugasan ulang atas
                # pemegang awalan lewat rakitan ini membayangi entri
                # lama (seperti turunan non-awalan di atas).
                # Panjangnya hanya bagian yang terbaca (sufiks
                # literal / sufiks pengenal yang dikenal, ditambah
                # rantai literal sesudahnya); sumber yang tak
                # terbaca dihitung 0. Awalan hanya diwarisi bila
                # literal sufiksnya sendiri mengandung awalan
                # (panjang sumber diasumsikan 0, fail-closed atas
                # batas 16) — tanpa jangkar itu (`c = unknown +
                # "x"`) turunan tetap bersih: mencatat semua
                # rakitan bersumber tak-dikenal sebagai pemegang
                # awalan akan menuduh gabungan label/pesan biasa
                # mana pun.
                if sufiks[0] == "literal":
                    _jenis, panjang_sufiks, awal_awalan = sufiks
                    panjang = panjang_sufiks
                    punya_awalan = (
                        awal_awalan is not None and awal_awalan <= 16
                    )
                else:
                    _jenis, nama_sufiks, rantai = sufiks
                    entri_sufiks = None
                    for entri in tetapan.get(nama_sufiks, []):
                        if entri[0] < offset_turunan:
                            entri_sufiks = entri
                        else:
                            break
                    panjang = (
                        entri_sufiks[1] if entri_sufiks is not None else 0
                    ) + rantai
                    punya_awalan = False
                baru = (offset_turunan, panjang, punya_awalan)
                daftar = tetapan.setdefault(target, [])
                if baru not in daftar:
                    daftar.append(baru)
                    daftar.sort(key=lambda entri: entri[0])
                    berubah = True
                continue
            panjang_sumber = entri_sumber[1]
            if sufiks[0] == "literal":
                _jenis, panjang_sufiks, awal_awalan = sufiks
                panjang = panjang_sumber + panjang_sufiks
                punya_awalan = entri_sumber[2] or (
                    awal_awalan is not None
                    and panjang_sumber + awal_awalan <= 16
                )
            else:
                _jenis, nama_sufiks, rantai = sufiks
                entri_sufiks = None
                for entri in tetapan.get(nama_sufiks, []):
                    if entri[0] < offset_turunan:
                        entri_sufiks = entri
                    else:
                        break
                if entri_sufiks is None:
                    # Sufiks pengenal tak-dikenal (issue #2219):
                    # panjangnya diasumsikan bisa >=10
                    # (fail-closed seperti #2123) — turunan
                    # tercatat sebagai pemegang awalan bila
                    # sumbernya memegang awalan, jadi `x = c +
                    # "AAA…"` sesudah `c = a + suffix` kini
                    # menembak; bila sumbernya bukan pemegang
                    # awalan, entri ini hanya membayangi entri
                    # awalan lama atas nama yang sama.
                    panjang = panjang_sumber + 10 + rantai
                    punya_awalan = entri_sumber[2]
                else:
                    panjang = panjang_sumber + entri_sufiks[1] + rantai
                    punya_awalan = entri_sumber[2]
            baru = (offset_turunan, panjang, punya_awalan)
            daftar = tetapan.setdefault(target, [])
            if baru not in daftar:
                daftar.append(baru)
                daftar.sort(key=lambda entri: entri[0])
                berubah = True
        if not berubah:
            break
    for daftar in tetapan.values():
        daftar.sort(key=lambda entri: entri[0])
    return tetapan


def _temuan_split_variabel(
    relative_path: Path,
    relative_posix: str,
    lines: list[str],
    teks_utuh: str,
    teks_terblanko: str,
    rule: Rule,
    seen: set[tuple[Path, int, str]],
) -> list[dict[str, object]]:
    """Temuan secret_split_literal atas rakit lewat variabel
    (issue #2102, residu #2073).

    Satu lompatan, bukti literal saja: penugasan langsung
    `nama = "literal"` dicatat (nama -> panjang efektif literal
    yang dipegang, dan apakah literal itu berawalan rahasia),
    lalu pemakaian `nama + X` dinilai — X harus menyumbang
    >=10 karakter dari bukti yang terbaca: literal lanjutan
    (termasuk rantai dan `"X".repeat(N)` / `"X" * N`), atau
    variabel lain yang memegang literal >=10. Penugasan
    TERAKHIR sebelum pemakaian yang berlaku (penugasan ulang
    menimpa), dan penugasan harus mendahului pemakaian secara
    tekstual. `nama + pengenal-tak-dikenal` (`a + suffix`,
    issue #2123, residu #2102) kini DICURIGAI, bukan lagi
    SENGAJA bersih: panjang pengenal itu tak bisa diketahui
    statis, jadi diasumsikan bisa >=10 (fail-closed, seperti
    argumen ProcessBuilder tak-dikenal di #2122) — awalan
    rahasia + sufiks variabel adalah persis bentuk rakitan
    secret, dan backstop gitleaks tak menutupnya secara
    prinsip (ia memindai teks literal, bukan dataflow).
    Penjaga agar kode sah tetap bersih: lanjutan yang terbukti
    bukan sufiks string — akses angka/boolean (`.length`,
    `.size`, `.count`, `.isEmpty()`, `.isBlank()`,
    `.isNotEmpty()`, `.isNotBlank()`, `.hashCode`) dan indeks
    tunggal (`suffix[0]`, satu karakter) — tidak dicurigai,
    hanya rantai literal sesudahnya yang dinilai; sufiks yang
    memegang literal pendek (<10, mis. `b = "ab"`) tetap bersih
    lewat ambang yang sama. Harga yang diterima sadar: gabungan
    label/pesan biasa atas awalan yang sama (`prefix + name`
    untuk label) ikut tertuduh — situs yang terbukti aman bisa
    ditekan `audit-ignore: secret_split_literal`. Awal pemakaian
    wajib di kode (bukan string/komentar), sama seperti
    lintasan literal; suppression dan dedupe mengikuti
    _tambah_temuan_split. Rakit dua lompatan bersufiks dikenal
    (`c = a + "x"; x = c + "AAA…"`, issue #2182) kini DITUTUP:
    `c` tercatat sebagai pemegang awalan lewat _peta_tetapan
    (termasuk rantai turunan `d = c + "y"` dan turunan yang
    sufiks literanya sendiri mengandung awalan); turunan
    bersufiks tak-dikenal (`c = a + suffix`, issue #2219) kini
    DITUTUP dengan cara yang sama (panjang sufiks diasumsikan
    bisa >=10), begitu pula turunan bersumber tak-dikenal yang
    sufiks literanya mengandung awalan (`c = unknown +
    "ghp_"`); yang tetap buta: turunan bersumber tak-dikenal
    tanpa jangkar awalan (`c = unknown + "x"` — tak ada bukti
    awalan di mana pun, dan mencatatnya akan menuduh gabungan
    label/pesan biasa).
    `.length.toString()` (angka yang di-string-kan lagi) hanya
    dinilai dari rantai literal sesudahnya.
    Alias murni (`c = a`, issue #2146) kini DITUTUP — termasuk
    rantai alias (`d = c`); alias yang ditimpa literal
    non-awalan sesudahnya tetap bersih lewat aturan penugasan
    terakhir.
    """
    temuan: list[dict[str, object]] = []
    # Peta pemegang literal + alias (issue #2146): `c = a`
    # mewarisi entri `a`, termasuk rantai alias (`d = c`).
    tetapan = _peta_tetapan(teks_utuh, teks_terblanko)
    if not tetapan:
        return temuan
    for pakai in _IDENT_RE.finditer(teks_utuh):
        nama = pakai.group(0)
        riwayat = tetapan.get(nama)
        if not riwayat:
            continue
        # Penugasan terakhir sebelum pemakaian yang berlaku.
        terakhir = None
        for tetapkan in riwayat:
            if tetapkan[0] < pakai.start():
                terakhir = tetapkan
            else:
                break
        if terakhir is None or not terakhir[2]:
            continue
        if teks_terblanko[pakai.start()] == " " and teks_utuh[pakai.start()] != " ":
            continue
        pos = pakai.end()
        while pos < len(teks_utuh) and teks_utuh[pos] in " \t\r\n":
            pos += 1
        if pos >= len(teks_utuh) or teks_utuh[pos] != "+":
            continue
        pos += 1
        while pos < len(teks_utuh) and teks_utuh[pos] in " \t\r\n":
            pos += 1
        total = 0
        var_lanjut = _IDENT_RE.match(teks_utuh, pos)
        if var_lanjut is not None:
            # Lanjutan variabel: panjang literal yang dipegangnya
            # (penugasan terakhir sebelum titik ini). Bila
            # lanjutannya terbukti bukan sufiks string (akses
            # angka/boolean atau indeks tunggal — lihat
            # _lewati_akses_bukan_string), nilai pengenalnya
            # BUKAN sufiks: hanya rantai literal sesudah akses
            # itu yang dinilai. Bila pengenalnya tak-dikenal
            # (tak ada penugasan literal yang mendahului titik
            # ini — issue #2123), panjangnya diasumsikan bisa
            # >=10 dan pemakaian ini langsung dituduh
            # (fail-closed); bila dikenal, panjang literal yang
            # dipegangnya yang dipakai seperti sebelumnya.
            sesudah_nama = pos + len(var_lanjut.group(0))
            sesudah = _lewati_akses_bukan_string(teks_utuh, sesudah_nama)
            if sesudah is not None:
                tambahan, _akhir = _jumlah_rantai(
                    teks_utuh, teks_terblanko, sesudah, pakai.start()
                )
                total += tambahan
            else:
                dikenal = False
                for tetapkan in tetapan.get(var_lanjut.group(0), []):
                    if tetapkan[0] < pos:
                        total = max(total, tetapkan[1])
                        dikenal = True
                    else:
                        break
                if not dikenal:
                    _tambah_temuan_split(
                        relative_path, relative_posix, lines, teks_utuh,
                        rule, seen, temuan, pakai.start(),
                    )
                    continue
                pos = sesudah_nama
                tambahan, _akhir = _jumlah_rantai(teks_utuh, teks_terblanko, pos, pakai.start())
                total += tambahan
        else:
            lanjut = _LITERAL_RE.match(teks_utuh, pos)
            if lanjut is None:
                continue
            if teks_terblanko[lanjut.start()] == " " and teks_utuh[lanjut.start()] != " ":
                continue
            isi_lanjut = lanjut.group(0)[1:-1]
            _faktor, pos = _pengali_ulang(teks_utuh, lanjut.end())
            total += len(re.sub(r"\\.", "X", isi_lanjut)) * _faktor
            tambahan, _akhir = _jumlah_rantai(teks_utuh, teks_terblanko, pos, pakai.start())
            total += tambahan
        if total < 10:
            continue
        _tambah_temuan_split(
            relative_path, relative_posix, lines, teks_utuh, rule, seen, temuan, pakai.start()
        )
    return temuan


def _nilai_sufiks(
    teks_utuh: str,
    teks_terblanko: str,
    pos: int,
    tetapan: dict[str, list[tuple[int, int, bool]]],
    awal_acuan: int,
) -> tuple[int, bool]:
    """Nilai sufiks string mulai [pos]: (total, tak_dikenal).

    Cermin logika lanjutan di _temuan_split_variabel, dipakai
    lintasan `+=` / StringBuilder / format (issue #2147): literal
    (termasuk rantai `+` dan bentuk ulang `"X" * N` /
    `"X".repeat(N)`), variabel dikenal (panjang literal yang
    dipegangnya + rantai sesudahnya), akses bukan-string
    (`.length`/`.size`/indeks tunggal — hanya rantai literal
    sesudahnya yang dinilai), atau pengenal/pemanggil
    tak-dikenal yang fail-closed seperti issue #2123
    (tak_dikenal True, total 0). Ekspresi lain (angka,
    parenthesized, panggilan berargumen) menyumbang 0 dan bukan
    tak-dikenal — sama seperti jalur `+` yang mengabaikannya.
    [awal_acuan] adalah offset pemakaian (jangkauan 2000 karakter
    _jumlah_rantai dan penjaga lanjutan berawalan dihitung
    darinya).
    """
    while pos < len(teks_utuh) and teks_utuh[pos] in " \t\r\n":
        pos += 1
    var_lanjut = _IDENT_RE.match(teks_utuh, pos)
    if var_lanjut is not None:
        sesudah_nama = pos + len(var_lanjut.group(0))
        sesudah = _lewati_akses_bukan_string(teks_utuh, sesudah_nama)
        if sesudah is not None:
            tambahan, _akhir = _jumlah_rantai(
                teks_utuh, teks_terblanko, sesudah, awal_acuan
            )
            return tambahan, False
        dikenal = False
        total = 0
        for tetapkan in tetapan.get(var_lanjut.group(0), []):
            if tetapkan[0] < pos:
                total = max(total, tetapkan[1])
                dikenal = True
            else:
                break
        if not dikenal:
            return 0, True
        tambahan, _akhir = _jumlah_rantai(
            teks_utuh, teks_terblanko, sesudah_nama, awal_acuan
        )
        return total + tambahan, False
    lanjut = _LITERAL_RE.match(teks_utuh, pos)
    if lanjut is None:
        return 0, False
    if teks_terblanko[lanjut.start()] == " " and teks_utuh[lanjut.start()] != " ":
        return 0, False
    isi_lanjut = lanjut.group(0)[1:-1]
    _faktor, pos = _pengali_ulang(teks_utuh, lanjut.end())
    total = len(re.sub(r"\\.", "X", isi_lanjut)) * _faktor
    tambahan, _akhir = _jumlah_rantai(teks_utuh, teks_terblanko, pos, awal_acuan)
    return total + tambahan, False


def _temuan_split_plus_assign(
    relative_path: Path,
    relative_posix: str,
    lines: list[str],
    teks_utuh: str,
    teks_terblanko: str,
    rule: Rule,
    seen: set[tuple[Path, int, str]],
) -> list[dict[str, object]]:
    """Temuan secret_split_literal atas rakit lewat `+=`
    (issue #2147, residu #2073).

    `var x = "ghp_"; x += "AAA…"` sama bahayanya dengan
    `x = x + "AAA…"` tetapi _ASSIGN_RE sengaja menolak `+=`,
    jadi bentuk ini tak pernah tercatat sebagai penugasan maupun
    pemakaian. Lintasan ini memindai tiap `+=` yang variabelnya
    memegang awalan (penugasan terakhir sebelum `+=` yang
    berlaku, termasuk lewat alias issue #2146) lalu menilai sisi
    kanannya lewat _nilai_sufiks — ambang 10 dan fail-closed
    pengenal tak-dikenal yang sama dengan jalur `+` (issue
    #2123). Temuan dipetakan ke baris `+=` (baris pemakaian),
    dengan suppression dan dedupe yang sama.
    """
    temuan: list[dict[str, object]] = []
    tetapan = _peta_tetapan(teks_utuh, teks_terblanko)
    if not tetapan:
        return temuan
    for gabung in _PLUS_ASSIGN_RE.finditer(teks_utuh):
        nama = gabung.group(1)
        awal_nama = gabung.start(1)
        if teks_terblanko[awal_nama] == " " and teks_utuh[awal_nama] != " ":
            continue
        riwayat = tetapan.get(nama)
        if not riwayat:
            continue
        terakhir = None
        for tetapkan in riwayat:
            if tetapkan[0] < awal_nama:
                terakhir = tetapkan
            else:
                break
        if terakhir is None or not terakhir[2]:
            continue
        total, tak_dikenal = _nilai_sufiks(
            teks_utuh, teks_terblanko, gabung.end(), tetapan, awal_nama
        )
        if not tak_dikenal and total < 10:
            continue
        _tambah_temuan_split(
            relative_path, relative_posix, lines, teks_utuh, rule, seen, temuan, awal_nama
        )
    return temuan


def _isi_awal_builder(
    teks_utuh: str,
    teks_terblanko: str,
    pos_arg: int,
    tetapan: dict[str, list[tuple[int, int, bool]]],
) -> tuple[bool, int]:
    """Isi awal konstruksi StringBuilder: (punya_awalan,
    lanjutan_awal) atas argumen pertama sesudah [pos_arg]
    (posisi sesudah `(`). Literal berawalan memberi
    punya_awalan True; lanjutan_awal HANYA rantai `+` sesudah
    literal itu (ekor literal awalan sendiri tak dihitung —
    sama seperti lintasan literal yang hanya menjumlah
    lanjutan). Argumen pengenal yang memegang awalan memberi
    (True, 0); kapasitas angka / tanpa argumen / argumen lain
    memberi (False, 0)."""
    pos = pos_arg
    while pos < len(teks_utuh) and teks_utuh[pos] in " \t\r\n":
        pos += 1
    literal = _LITERAL_RE.match(teks_utuh, pos)
    if literal is not None:
        if teks_terblanko[literal.start()] == " " and teks_utuh[literal.start()] != " ":
            return False, 0
        isi = literal.group(0)[1:-1]
        _faktor, pos = _pengali_ulang(teks_utuh, literal.end())
        tambahan, _akhir = _jumlah_rantai(
            teks_utuh, teks_terblanko, pos, literal.start()
        )
        awalan = _SECRET_SPLIT_PREFIX_RE.search(isi)
        punya_awalan = awalan is not None and awalan.start() <= 16
        return punya_awalan, tambahan
    ident = _IDENT_RE.match(teks_utuh, pos)
    if ident is not None:
        terakhir = None
        for tetapkan in tetapan.get(ident.group(0), []):
            if tetapkan[0] < pos:
                terakhir = tetapkan
            else:
                break
        if terakhir is not None and terakhir[2]:
            return True, 0
    return False, 0


def _argumen_membawa_awalan(
    teks_utuh: str,
    teks_terblanko: str,
    pos_arg: int,
    tetapan: dict[str, list[tuple[int, int, bool]]],
) -> tuple[bool, int]:
    """Apakah argumen `.append(` di [pos_arg] (posisi sesudah
    `(`) membawa awalan rahasia — dan berapa lanjutan `+`
    sesudah literal pembawanya (0 bila pembawanya pengenal).
    Dipakai saat builder sejauh ini belum berawalan
    (`StringBuilder()` lalu `.append("ghp_")`): append itu
    mengubah builder jadi pemegang awalan, dengan lanjutan
    awalnya ikut terhitung."""
    pos = pos_arg
    while pos < len(teks_utuh) and teks_utuh[pos] in " \t\r\n":
        pos += 1
    literal = _LITERAL_RE.match(teks_utuh, pos)
    if literal is not None:
        if teks_terblanko[literal.start()] == " " and teks_utuh[literal.start()] != " ":
            return False, 0
        isi = literal.group(0)[1:-1]
        awalan = _SECRET_SPLIT_PREFIX_RE.search(isi)
        if awalan is None or awalan.start() > 16:
            return False, 0
        _faktor, pos = _pengali_ulang(teks_utuh, literal.end())
        tambahan, _akhir = _jumlah_rantai(
            teks_utuh, teks_terblanko, pos, literal.start()
        )
        return True, tambahan
    ident = _IDENT_RE.match(teks_utuh, pos)
    if ident is not None:
        terakhir = None
        for tetapkan in tetapan.get(ident.group(0), []):
            if tetapkan[0] < pos:
                terakhir = tetapkan
            else:
                break
        if terakhir is not None and terakhir[2]:
            return True, 0
    return False, 0


def _akar_penerima(
    teks_terblanko: str, pos_titik: int
) -> tuple[str, object] | None:
    """Akar penerima `.append(` yang titiknya di [pos_titik]:
    ("var", nama) bila penerimanya variabel telanjang, atau
    ("anon", offset_kata_StringBuilder) bila rantainya berujung
    konstruksi `StringBuilder(…)` tanpa variabel, atau None bila
    penerimanya akses field (`obj.sb`), pemanggil lain, atau tak
    terbaca. Berjalan atas teks terblanko agar kurung di dalam
    string/komentar tak mengacaukan pasangan kurung; rantai
    `.append` berantai ditelusur mundur sampai akarnya.
    """
    j = pos_titik
    while True:
        while j > 0 and teks_terblanko[j - 1] in " \t\r\n":
            j -= 1
        if j <= 0:
            return None
        akhir = teks_terblanko[j - 1]
        if akhir == ")":
            dalam = 0
            k = j - 1
            while k >= 0:
                c = teks_terblanko[k]
                if c == ")":
                    dalam += 1
                elif c == "(":
                    dalam -= 1
                    if dalam == 0:
                        break
                k -= 1
            if k < 0:
                return None
            m = k
            while m > 0 and teks_terblanko[m - 1] in " \t":
                m -= 1
            ujung_nama = m
            while m > 0 and (
                teks_terblanko[m - 1].isalnum() or teks_terblanko[m - 1] == "_"
            ):
                m -= 1
            nama = teks_terblanko[m:ujung_nama]
            if nama == "StringBuilder":
                return ("anon", m)
            if nama != "append":
                return None
            n = m
            while n > 0 and teks_terblanko[n - 1] in " \t":
                n -= 1
            if n <= 0 or teks_terblanko[n - 1] != ".":
                return None
            j = n - 1
            continue
        if akhir.isalnum() or akhir == "_":
            m = j
            while m > 0 and (
                teks_terblanko[m - 1].isalnum() or teks_terblanko[m - 1] == "_"
            ):
                m -= 1
            nama = teks_terblanko[m:j]
            n = m
            while n > 0 and teks_terblanko[n - 1] in " \t":
                n -= 1
            if n > 0 and teks_terblanko[n - 1] == ".":
                return None
            return ("var", nama)
        return None


def _temuan_split_builder(
    relative_path: Path,
    relative_posix: str,
    lines: list[str],
    teks_utuh: str,
    teks_terblanko: str,
    rule: Rule,
    seen: set[tuple[Path, int, str]],
) -> list[dict[str, object]]:
    """Temuan secret_split_literal atas rakit lewat StringBuilder
    (issue #2147, residu #2073).

    `StringBuilder("ghp_")` lalu `.append("AAA…")` merakit
    secret yang sama dengan rantai `+`, tetapi lintasan lama
    hanya mengenal `+`. Lintasan ini mencatat tiap konstruksi
    (bervariabel maupun berantai tanpa variabel) beserta isi
    awalnya, lalu mengikuti `.append(`-nya dalam urutan tekstual
    — termasuk append berantai lintas baris
    (`.append("AAAAA").append("…")` dan `.append` di baris
    berikut, ditelusur lewat _akar_penerima). Panjang append
    DIJUMLAH sampai ambang 10 yang sama; append pertama yang
    membawa awalan (konstruktor kosong / tanpa awalan) mengubah
    builder jadi pemegang awalan. Penilaian argumen append
    memakai _nilai_sufiks (ambang dan fail-closed yang sama
    dengan jalur `+`). Satu temuan per builder, dipetakan ke
    baris append yang melengkapi ambang (atau baris konstruksi
    bila rantai argumennya sendiri sudah >=10 — didedupe dengan
    lintasan literal bila barisnya sama). Penugasan ulang
    builder mereset keadaannya; alias builder (`sb2 = sb`) dan
    `StringBuffer` tak dilacak (residu).
    """
    temuan: list[dict[str, object]] = []
    tetapan = _peta_tetapan(teks_utuh, teks_terblanko)
    # keadaan: kunci -> [punya_awalan, total_tambahan, sudah_tembak]
    keadaan: dict[tuple[str, object], list] = {}
    # (offset, jenis, kunci, posisi_argumen, jangkar); bangun
    # bervariabel membawa dua kunci (variabel + rantai anon)
    # yang menunjuk keadaan yang SAMA — lihat pemrosesan di bawah.
    kejadian: list[
        tuple[int, str, tuple[tuple[str, object], tuple[str, object] | None], int, int]
    ] = []
    akhir_assign: set[int] = set()
    for bangun in _BUILDER_ASSIGN_RE.finditer(teks_utuh):
        nama = bangun.group(1)
        if teks_terblanko[bangun.start(1)] == " " and teks_utuh[bangun.start(1)] != " ":
            continue
        akhir_assign.add(bangun.end())
        kejadian.append(
            (
                bangun.start(1),
                "bangun",
                (("var", nama), ("anon", bangun.start(2))),
                bangun.end(),
                bangun.start(1),
            )
        )
    for bangun in _BUILDER_APA_SAJA_RE.finditer(teks_utuh):
        if bangun.end() in akhir_assign:
            continue
        awal_nama = bangun.start(1)
        if teks_terblanko[awal_nama] == " " and teks_utuh[awal_nama] != " ":
            continue
        kejadian.append(
            (awal_nama, "bangun", (("anon", awal_nama), None), bangun.end(), awal_nama)
        )
    for tambah in _APPEND_RE.finditer(teks_utuh):
        titik = tambah.start()
        if teks_terblanko[titik] == " " and teks_utuh[titik] != " ":
            continue
        akar = _akar_penerima(teks_terblanko, titik)
        if akar is None:
            continue
        kejadian.append((titik, "append", (akar, None), tambah.end(), titik))
    kejadian.sort(key=lambda kejadian: kejadian[0])
    for _offset, jenis, kunci, pos_arg, jangkar in kejadian:
        if jenis == "bangun":
            punya_awalan, total_awal = _isi_awal_builder(
                teks_utuh, teks_terblanko, pos_arg, tetapan
            )
            # Dua kunci konstruksi bervariabel berbagi SATU
            # keadaan (daftar yang sama): append lewat variabel
            # (`sb.append(…)`) dan append berantai langsung pada
            # konstruksinya (`StringBuilder(…).append(…)`)
            # menjumlah ke total yang sama. Penugasan ulang
            # menggantinya dengan keadaan baru.
            state = [punya_awalan, total_awal, False]
            keadaan[kunci[0]] = state
            if kunci[1] is not None:
                keadaan[kunci[1]] = state
            if punya_awalan and total_awal >= 10:
                _tambah_temuan_split(
                    relative_path, relative_posix, lines, teks_utuh, rule, seen,
                    temuan, jangkar,
                )
                state[2] = True
            continue
        state = keadaan.get(kunci[0])
        if state is None:
            continue
        if state[2]:
            continue
        if not state[0]:
            membawa, lanjutan = _argumen_membawa_awalan(
                teks_utuh, teks_terblanko, pos_arg, tetapan
            )
            if membawa:
                state[0] = True
                state[1] = lanjutan
                if state[1] >= 10:
                    _tambah_temuan_split(
                        relative_path, relative_posix, lines, teks_utuh, rule, seen,
                        temuan, jangkar,
                    )
                    state[2] = True
            continue
        total_arg, tak_dikenal = _nilai_sufiks(
            teks_utuh, teks_terblanko, pos_arg, tetapan, jangkar
        )
        if tak_dikenal:
            _tambah_temuan_split(
                relative_path, relative_posix, lines, teks_utuh, rule, seen,
                temuan, jangkar,
            )
            state[2] = True
            continue
        state[1] = state[1] + total_arg
        if state[1] >= 10:
            _tambah_temuan_split(
                relative_path, relative_posix, lines, teks_utuh, rule, seen,
                temuan, jangkar,
            )
            state[2] = True
    return temuan


def _akhir_blok_buildstring(teks_terblanko: str, pos_buka: int) -> int | None:
    """Indeks sesudah `}` penyeimbang `{` di [pos_buka], atau
    None bila tak berimbang dalam 20000 karakter. Berjalan atas
    teks terblanko agar `{`/`}` di dalam string/komentar tak
    mengacaukan pasangan kurawal."""
    dalam = 0
    i = pos_buka
    batas = min(len(teks_terblanko), pos_buka + 20000)
    while i < batas:
        c = teks_terblanko[i]
        if c == "{":
            dalam += 1
        elif c == "}":
            dalam -= 1
            if dalam == 0:
                return i + 1
        i += 1
    return None


def _append_milik_builder(
    teks_terblanko: str, titik: int, paren_diterima: set[int]
) -> bool:
    """Apakah `.append(`/`.appendLine(` yang titiknya di [titik]
    milik penerima buildString: `this.` atau berantai atas
    pemanggilan append yang sudah diterima (kurung tutupnya
    menutup pemanggilan itu). Penerima lain (`sb.append`,
    `foo().append`) bukan milik builder dan mengembalikan False."""
    j = titik
    while j > 0 and teks_terblanko[j - 1] in " \t\r\n":
        j -= 1
    if j <= 0:
        return False
    if teks_terblanko[j - 1] == ")":
        dalam = 0
        k = j - 1
        batas = max(0, k - 2000)
        while k >= batas:
            c = teks_terblanko[k]
            if c == ")":
                dalam += 1
            elif c == "(":
                dalam -= 1
                if dalam == 0:
                    return k in paren_diterima
            k -= 1
        return False
    if teks_terblanko[j - 1].isalnum() or teks_terblanko[j - 1] == "_":
        m = j
        while m > 0 and (
            teks_terblanko[m - 1].isalnum() or teks_terblanko[m - 1] == "_"
        ):
            m -= 1
        return teks_terblanko[m:j] == "this"
    return False


def _temuan_split_buildstring(
    relative_path: Path,
    relative_posix: str,
    lines: list[str],
    teks_utuh: str,
    teks_terblanko: str,
    rule: Rule,
    seen: set[tuple[Path, int, str]],
) -> list[dict[str, object]]:
    """Temuan secret_split_literal atas rakit lewat `buildString`
    dan `StringBuilder(...).apply { ... }` (issue #2183, #2220
    residu #2147).

    `buildString { append("ghp_"); append("AAA…") }` merakit
    secret yang sama dengan StringBuilder, tetapi lintasan lama
    hanya mengenal konstruksi StringBuilder. Lintasan ini
    mencatat tiap blok `buildString { ... }` (argumen kapasitas
    `buildString(64)` ikut dilewati) — dan, sejak #2220, tiap
    blok `StringBuilder(...).apply { ... }` (penerimanya sama:
    builder yang dibangun konstruksi itu; isi awal konstruksi
    ikut sebagai keadaan awal lewat _isi_awal_builder, jadi
    `StringBuilder("ghp_").apply { append("AAA…") }` ikut
    menembak) — lalu mengikuti `append(`/`appendLine(`-nya
    dalam urutan tekstual — telanjang (penerima implisit),
    `this.`, atau berantai atas append yang diterima
    (`append("a").append("b")`); append atas penerima lain
    (`sb.append`, `foo().append`) bukan milik builder. Penilaian
    argumen memakai _nilai_sufiks / _argumen_membawa_awalan
    (ambang 10 dan fail-closed yang sama dengan jalur `+`);
    append pertama yang membawa awalan mengubah blok jadi
    pemegang awalan. `appendLine` menutup baris dengan `\\n`,
    jadi ia memutus rantai sesudah menyumbang argumennya:
    prefix dari `appendLine` tak tersambung ke lanjutan, dan
    lanjutan sesudah `appendLine` memulai run baru tanpa awalan.
    Satu temuan per blok, dipetakan ke baris append/appendLine
    yang melengkapi ambang, dengan suppression dan dedupe yang
    sama. Bila isi awal konstruksi `.apply` sendiri sudah >=10
    (rantai `+` sesudah literal awalan), temuan itu sudah
    menjadi wewenang lintasan StringBuilder — blok ini
    menganggapnya sudah tertembak supaya tak ada temuan ganda.
    Residu: `StringBuilder().also { it.append(…) }` (penerima
    `it`, bukan `this` implisit) dan `.apply` sesudah rantai
    `.append(...)` sebelum kurawalnya (`StringBuilder("ghp_")
    .append("x").apply { ... }`) tak dilacak; begitu pula
    `StringBuffer`.
    """
    temuan: list[dict[str, object]] = []
    tetapan = _peta_tetapan(teks_utuh, teks_terblanko)
    # (awal_kurawal, akhir, punya_awalan_awal, total_awal) —
    # buildString mulai kosong, blok `.apply` mewarisi isi awal
    # konstruksinya.
    blok: list[tuple[int, int, bool, int]] = []
    for bangun in _BUILDSTRING_RE.finditer(teks_utuh):
        awal = bangun.start()
        if teks_terblanko[awal] == " " and teks_utuh[awal] != " ":
            continue
        pos = bangun.end()
        while pos < len(teks_utuh) and teks_utuh[pos] in " \t\r\n":
            pos += 1
        if pos < len(teks_utuh) and teks_utuh[pos] == "(":
            rentang = _pisah_argumen(teks_terblanko, pos)
            if not rentang:
                continue
            pos = rentang[-1][1] + 1
            while pos < len(teks_utuh) and teks_utuh[pos] in " \t\r\n":
                pos += 1
        if pos >= len(teks_utuh) or teks_utuh[pos] != "{":
            continue
        akhir = _akhir_blok_buildstring(teks_terblanko, pos)
        if akhir is None:
            continue
        blok.append((pos, akhir, False, 0))
    # Blok `StringBuilder(...).apply { ... }` (issue #2220):
    # konstruksi StringBuilder mana pun (termasuk `new`), lalu
    # `.apply` tepat sesudah kurung tutup konstruksinya
    # (whitespace/newline di antaranya diizinkan), lalu `{`.
    for bangun in _BUILDER_APA_SAJA_RE.finditer(teks_utuh):
        awal_nama = bangun.start(1)
        if teks_terblanko[awal_nama] == " " and teks_utuh[awal_nama] != " ":
            continue
        rentang = _pisah_argumen(teks_terblanko, bangun.end() - 1)
        if not rentang:
            continue
        pos = rentang[-1][1] + 1
        while pos < len(teks_utuh) and teks_utuh[pos] in " \t\r\n":
            pos += 1
        if not teks_utuh.startswith(".apply", pos):
            continue
        sesudah = pos + len(".apply")
        if sesudah < len(teks_utuh) and (
            teks_utuh[sesudah].isalnum() or teks_utuh[sesudah] in "_$"
        ):
            continue
        pos = sesudah
        while pos < len(teks_utuh) and teks_utuh[pos] in " \t\r\n":
            pos += 1
        if pos >= len(teks_utuh) or teks_utuh[pos] != "{":
            continue
        akhir = _akhir_blok_buildstring(teks_terblanko, pos)
        if akhir is None:
            continue
        punya_awalan, total_awal = _isi_awal_builder(
            teks_utuh, teks_terblanko, bangun.end(), tetapan
        )
        blok.append((pos, akhir, punya_awalan, total_awal))
    if not blok:
        return temuan
    # (offset, pos_arg, is_line, terbuka, jenis) — terbuka =
    # posisi `(` pemanggilan, dipakai penelusuran rantai.
    mentah: list[tuple[int, int, bool, int, str]] = []
    for cocok in _BARE_APPEND_RE.finditer(teks_utuh):
        if teks_terblanko[cocok.start()] == " " and teks_utuh[cocok.start()] != " ":
            continue
        mentah.append(
            (
                cocok.start(),
                cocok.end(),
                "Line" in cocok.group(0),
                cocok.end() - 1,
                "bare",
            )
        )
    for cocok in _APPEND_APA_SAJA_RE.finditer(teks_utuh):
        if teks_terblanko[cocok.start()] == " " and teks_utuh[cocok.start()] != " ":
            continue
        mentah.append(
            (
                cocok.start(),
                cocok.end(),
                "Line" in cocok.group(0),
                cocok.end() - 1,
                "dotted",
            )
        )
    mentah.sort(key=lambda kejadian: kejadian[0])
    for awal_blok, akhir_blok, punya_awalan_awal, total_awal in blok:
        paren_diterima: set[int] = set()
        punya_awalan = punya_awalan_awal
        total = total_awal
        # Isi awal konstruksi `.apply` yang sendiri sudah >=10
        # sudah ditembak lintasan StringBuilder — jangan ganda.
        sudah_tembak = punya_awalan and total >= 10
        for offset, pos_arg, is_line, terbuka, jenis in mentah:
            if offset <= awal_blok or offset >= akhir_blok:
                continue
            # Hanya blok terdalam yang memuat kejadian ini yang
            # menilainya (buildString bersarang: tiap blok
            # pembangunnya sendiri).
            terdalam = True
            for awal_lain, akhir_lain, _p, _t in blok:
                if awal_lain > awal_blok and awal_lain < offset < akhir_lain:
                    terdalam = False
                    break
            if not terdalam:
                continue
            if jenis == "dotted" and not _append_milik_builder(
                teks_terblanko, offset, paren_diterima
            ):
                continue
            paren_diterima.add(terbuka)
            if sudah_tembak:
                continue
            if not punya_awalan:
                membawa, lanjutan = _argumen_membawa_awalan(
                    teks_utuh, teks_terblanko, pos_arg, tetapan
                )
                if membawa:
                    punya_awalan = True
                    total = lanjutan
                    if total >= 10:
                        _tambah_temuan_split(
                            relative_path, relative_posix, lines, teks_utuh, rule, seen,
                            temuan, offset,
                        )
                        sudah_tembak = True
            else:
                total_arg, tak_dikenal = _nilai_sufiks(
                    teks_utuh, teks_terblanko, pos_arg, tetapan, offset
                )
                if tak_dikenal:
                    _tambah_temuan_split(
                        relative_path, relative_posix, lines, teks_utuh, rule, seen,
                        temuan, offset,
                    )
                    sudah_tembak = True
                else:
                    total += total_arg
                    if total >= 10:
                        _tambah_temuan_split(
                            relative_path, relative_posix, lines, teks_utuh, rule, seen,
                            temuan, offset,
                        )
                        sudah_tembak = True
            if is_line and not sudah_tembak:
                # `appendLine` menutup baris dengan `\n`: rakitan
                # sesudahnya tak lagi bersambung dengan awalan.
                punya_awalan = False
                total = 0
    return temuan


def _hitung_placeholder_format(isi: str) -> int:
    """Jumlah placeholder `%s` / `%1$s` di [isi] — `%%` adalah
    persen literal dan dilewati berpasangan, jadi `"%%s"` bukan
    placeholder (argumennya tak disubstitusi)."""
    jumlah = 0
    i = 0
    while i < len(isi):
        if isi[i] == "%":
            if i + 1 < len(isi) and isi[i + 1] == "%":
                i += 2
                continue
            cocok = _FORMAT_PENANDA_RE.match(isi, i)
            if cocok is not None:
                jumlah += 1
                i = cocok.end()
                continue
            i += 1
        else:
            i += 1
    return jumlah


def _pisah_argumen(teks_terblanko: str, pos_buka: int) -> list[tuple[int, int]]:
    """Rentang tiap argumen (awal, akhir) di dalam kurung yang
    dibuka di [pos_buka] — dipisah koma level teratas (kurung/
    kurung siku/kurawal bersarang dilompati); [] bila kurung tak
    berimbang. Berjalan atas teks terblanko agar koma/kurung di
    dalam string tak memisah argumen."""
    argumen: list[tuple[int, int]] = []
    dalam = 0
    awal = pos_buka + 1
    i = pos_buka + 1
    while i < len(teks_terblanko):
        c = teks_terblanko[i]
        if c in "([{":
            dalam += 1
        elif c in ")]}":
            if dalam == 0:
                if c != ")":
                    return []
                argumen.append((awal, i))
                return argumen
            dalam -= 1
        elif c == "," and dalam == 0:
            argumen.append((awal, i))
            awal = i + 1
        i += 1
    return []


def _nilai_format(
    teks_utuh: str,
    teks_terblanko: str,
    rentang: list[tuple[int, int]],
    mulai: int,
    jumlah: int,
    tetapan: dict[str, list[tuple[int, int, bool]]],
    awal_acuan: int,
) -> tuple[int, bool]:
    """Total kontribusi argumen substitusi format: argumen
    [mulai:mulai+jumlah] dari [rentang] dinilai lewat
    _nilai_sufiks (literal / variabel dikenal / fail-closed
    tak-dikenal). Mengembalikan (total, tak_dikenal)."""
    total = 0
    for awal_arg, akhir_arg in rentang[mulai : mulai + jumlah]:
        pos = awal_arg
        while pos < akhir_arg and teks_utuh[pos] in " \t\r\n":
            pos += 1
        if pos >= akhir_arg:
            continue
        subtotal, tak_dikenal = _nilai_sufiks(
            teks_utuh, teks_terblanko, pos, tetapan, awal_acuan
        )
        if tak_dikenal:
            return 0, True
        total += subtotal
    return total, False


def _temuan_split_format(
    relative_path: Path,
    relative_posix: str,
    lines: list[str],
    teks_utuh: str,
    teks_terblanko: str,
    rule: Rule,
    seen: set[tuple[Path, int, str]],
) -> list[dict[str, object]]:
    """Temuan secret_split_literal atas rakit lewat `.format`
    (issue #2147, residu #2073).

    `"ghp_%s".format("AAA…")` dan `String.format("ghp_%s",
    "AAA…")` merakit secret yang sama dengan rantai `+`, tetapi
    lintasan lama hanya mengenal `+`. Lintasan ini memindai
    literal berawalan yang memuat placeholder `%s`/`%1$s`
    (bentuk instans, `.format` boleh di baris berikut) dan
    panggilan statis `String.format`, lalu menilai argumen
    substitusinya lewat _nilai_sufiks — ambang 10 dan
    fail-closed pengenal tak-dikenal yang sama dengan jalur `+`
    (issue #2123); argumen di luar hitungan placeholder
    diabaikan, `%%` bukan placeholder. Temuan dipetakan ke
    baris literal formatnya, dengan suppression dan dedupe
    yang sama. Residu: placeholder `{}` Python, `%d`, dan
    penerima format lewat variabel (`val f = "ghp_%s";
    f.format(…)`).
    """
    temuan: list[dict[str, object]] = []
    tetapan = _peta_tetapan(teks_utuh, teks_terblanko)
    # Bentuk instans: `"ghp_%s".format(arg, …)`.
    for cocok in _LITERAL_RE.finditer(teks_utuh):
        awal = cocok.start()
        if teks_terblanko[awal] == " " and teks_utuh[awal] != " ":
            continue
        isi_mentah = cocok.group(0)[1:-1]
        isi = _lipat_escape(isi_mentah)
        awalan = _SECRET_SPLIT_PREFIX_RE.search(isi)
        if awalan is None or awalan.start() > 16:
            continue
        jumlah = _hitung_placeholder_format(isi)
        if jumlah == 0:
            continue
        pos = cocok.end()
        while pos < len(teks_utuh) and teks_utuh[pos] in " \t\r\n":
            pos += 1
        panggil = _FORMAT_RE.match(teks_utuh, pos)
        if panggil is None:
            continue
        if teks_terblanko[panggil.start()] == " " and teks_utuh[panggil.start()] != " ":
            continue
        rentang = _pisah_argumen(teks_terblanko, panggil.end() - 1)
        total, tak_dikenal = _nilai_format(
            teks_utuh, teks_terblanko, rentang, 0, jumlah, tetapan, awal
        )
        if not tak_dikenal and total < 10:
            continue
        _tambah_temuan_split(
            relative_path, relative_posix, lines, teks_utuh, rule, seen, temuan, awal
        )
    # Bentuk statis: `String.format("ghp_%s", arg, …)`.
    for panggil in _STRING_FORMAT_RE.finditer(teks_utuh):
        if teks_terblanko[panggil.start()] == " " and teks_utuh[panggil.start()] != " ":
            continue
        pos_buka = panggil.end() - 1
        rentang = _pisah_argumen(teks_terblanko, pos_buka)
        if not rentang:
            continue
        awal_arg, akhir_arg = rentang[0]
        pos = awal_arg
        while pos < akhir_arg and teks_utuh[pos] in " \t\r\n":
            pos += 1
        literal = _LITERAL_RE.match(teks_utuh, pos)
        if literal is None:
            continue
        if teks_terblanko[literal.start()] == " " and teks_utuh[literal.start()] != " ":
            continue
        isi = literal.group(0)[1:-1]
        awalan = _SECRET_SPLIT_PREFIX_RE.search(isi)
        if awalan is None or awalan.start() > 16:
            continue
        jumlah = _hitung_placeholder_format(isi)
        if jumlah == 0:
            continue
        total, tak_dikenal = _nilai_format(
            teks_utuh, teks_terblanko, rentang, 1, jumlah, tetapan, literal.start()
        )
        if not tak_dikenal and total < 10:
            continue
        _tambah_temuan_split(
            relative_path, relative_posix, lines, teks_utuh, rule, seen,
            temuan, literal.start(),
        )
    return temuan


def _dekode_escape_di(isi: str, i: int) -> tuple[str, int]:
    """Satu escape yang mulai di backslash [i]: (karakter hasil,
    offset sesudahnya). Escape berkode yang ter-decode runtime
    ikut dinilai (issue #2317): \\uXXXX, \\u{...}, \\UXXXXXXXX,
    \\xXX, dan oktal \\ooo — tanpa ini "\\u0067hp_..." lolos
    karena awalannya tak pernah terlihat utuh."""
    if i + 1 >= len(isi):
        return "\\", i + 1
    c = isi[i + 1]
    sisa = isi[i + 2:]
    if c == "u" and sisa.startswith("{"):
        tutup = sisa.find("}")
        if 1 < tutup <= 7 and all(ch in "0123456789abcdefABCDEF" for ch in sisa[1:tutup]):
            try:
                return chr(int(sisa[1:tutup], 16)), i + 3 + tutup
            except ValueError:
                pass
    for awalan, panjang in (("u", 4), ("U", 8), ("x", 2)):
        if c == awalan and len(sisa) >= panjang and all(
                ch in "0123456789abcdefABCDEF" for ch in sisa[:panjang]):
            try:
                return chr(int(sisa[:panjang], 16)), i + 2 + panjang
            except ValueError:
                break
    if c in "01234567":
        j = i + 1
        while j < len(isi) and j < i + 4 and isi[j] in "01234567":
            j += 1
        return chr(int(isi[i + 1:j], 8)), j
    ganti = {"n": "\n", "t": "\t", "r": "\r"}.get(c, c)
    return ganti, i + 2


def _lipat_escape(isi: str) -> str:
    """Lipat tiap pasangan escape di [isi] menjadi satu karakter
    isi, termasuk escape berkode \\u/\\x/oktal (issue #2317)."""
    keluar: list[str] = []
    i = 0
    while i < len(isi):
        if isi[i] == "\\":
            hasil, i = _dekode_escape_di(isi, i)
            keluar.append(hasil)
        else:
            keluar.append(isi[i])
            i += 1
    return "".join(keluar)


def _segmen_interpolasi(
    teks_utuh: str, awal: int
) -> tuple[list[tuple], int] | None:
    """Uraian literal yang dibuka di [awal] (tanda kutip pembuka)
    menjadi segmen rakitan untuk lintasan interpolasi (issue
    #2212): ("lit", teks) — teks biasa, escape sudah dilipat
    lewat _lipat_escape; ("var", nama) — interpolasi `$nama`;
    ("unknown",) — interpolasi `${...}` yang isinya bukan satu
    literal / satu pengenal. `${"lit"}` menjadi ("tmpl", isi)
    — dibedakan dari ("lit", ...) supaya lintasan tahu literal
    itu mengandung interpolasi — dan `${nama}` menjadi
    ("var", nama). `$` yang bukan
    interpolasi (`\\$`, `$5`, `$ `, `$` di ujung) adalah karakter
    biasa di segmen teks. Mengembalikan (segmen, akhir) dengan
    akhir = offset sesudah kutip penutup — kutip penutup DICARI
    SENDIRI (bukan ujung cocok _LITERAL_RE), karena `${"..."}`
    mengandung kutip di tengah yang memotong cocok regex —
    atau None bila literal tak berujung / template `${...}` tak
    berpasangan. `${...}` dilewati sadar-string lewat
    _lewat_template_sql, jadi `}` di dalam string/komentar di
    dalamnya tak menutup template lebih awal.
    """
    n = len(teks_utuh)
    kutip = teks_utuh[awal]
    i = awal + 1
    segmen: list[tuple] = []
    buf: list[str] = []

    def _buang_buf() -> None:
        if buf:
            segmen.append(("lit", "".join(buf)))
            buf.clear()

    while i < n:
        c = teks_utuh[i]
        if c == "\\":
            hasil, i = _dekode_escape_di(teks_utuh, i)
            buf.append(hasil)
            continue
        if c == kutip:
            _buang_buf()
            return segmen, i + 1
        if c == "\n":
            return None
        if c == "$":
            if i + 1 < n and teks_utuh[i + 1] == "{":
                akhir = _lewat_template_sql(teks_utuh, i + 2)
                if akhir >= n or teks_utuh[akhir - 1] != "}":
                    return None
                dalam = teks_utuh[i + 2:akhir - 1].strip()
                cocok = _LITERAL_RE.match(dalam)
                if cocok is not None and cocok.end() == len(dalam):
                    _buang_buf()
                    segmen.append(("tmpl", _lipat_escape(cocok.group(0)[1:-1])))
                else:
                    ident = _IDENT_RE.match(dalam)
                    if ident is not None and ident.end() == len(dalam):
                        _buang_buf()
                        segmen.append(("var", ident.group(0)))
                    else:
                        _buang_buf()
                        segmen.append(("unknown",))
                i = akhir
                continue
            ident = _IDENT_RE.match(teks_utuh, i + 1)
            if ident is not None:
                _buang_buf()
                segmen.append(("var", ident.group(0)))
                i = ident.end()
                continue
            buf.append("$")
            i += 1
            continue
        buf.append(c)
        i += 1
    return None


def _rakit_segmen_menembak(
    segmen: list[tuple],
    tetapan: dict[str, list[tuple[int, int, bool]]],
    awal_acuan: int,
) -> bool:
    """Apakah rakitan segmen berurutan [segmen] merakit secret —
    penilai bersama lintasan interpolasi (issue #2212) dan
    join/concat (issue #2213): awalan rahasia di satu segmen
    teks (("lit", ...) / ("tmpl", ...)) pada posisi <=16 dari
    awal rakitan, ditambah lanjutan sesudahnya — karakter teks
    + panjang efektif tiap segmen berikut — dengan ambang 10
    yang sama dengan rantai `+`. Segmen ("var", nama)
    menyumbang panjang literal yang dipegang variabel itu
    (penugasan terakhir sebelum [awal_acuan]); ("unknown",)
    sesudah awalan DICURIGAI fail-closed seperti #2123,
    tetapi SEBELUM awalan ia membuat posisi tak terbaca
    sehingga pencarian awalan berhenti (residu yang sama di
    kedua lintasan). Hanya awalan pertama per rakitan yang
    dinilai.
    """
    pos_rakitan: int | None = 0
    for idx, seg in enumerate(segmen):
        if pos_rakitan is None:
            return False
        if seg[0] in ("lit", "tmpl"):
            teks_seg = seg[1]
            awalan = _SECRET_SPLIT_PREFIX_RE.search(teks_seg)
            if awalan is not None and pos_rakitan + awalan.start() <= 16:
                lanjutan = len(teks_seg) - awalan.end()
                for seg_lanjut in segmen[idx + 1:]:
                    if seg_lanjut[0] in ("lit", "tmpl"):
                        lanjutan += len(seg_lanjut[1])
                    elif seg_lanjut[0] == "var":
                        entri = None
                        for tetapkan in tetapan.get(seg_lanjut[1], []):
                            if tetapkan[0] < awal_acuan:
                                entri = tetapkan
                            else:
                                break
                        if entri is None:
                            return True
                        lanjutan += entri[1]
                    else:
                        return True
                return lanjutan >= 10
            pos_rakitan += len(teks_seg)
        elif seg[0] == "var":
            entri = None
            for tetapkan in tetapan.get(seg[1], []):
                if tetapkan[0] < awal_acuan:
                    entri = tetapkan
                else:
                    break
            if entri is None:
                return False
            pos_rakitan += entri[1]
        else:
            return False
    return False


def _temuan_split_interpolasi(
    relative_path: Path,
    relative_posix: str,
    lines: list[str],
    teks_utuh: str,
    teks_terblanko: str,
    rule: Rule,
    seen: set[tuple[Path, int, str]],
) -> list[dict[str, object]]:
    """Temuan secret_split_literal atas rakit lewat interpolasi
    string (issue #2212, residu #2073).

    Lintasan belah lama hanya mengenal `+`, `+=`,
    StringBuilder, `.format` `%s`, dan `buildString` — secret
    yang dirakit cara idiomatis Kotlin lewat interpolasi lolos
    total: `"ghp_$suffix"`, `"ghp_${suffix}"`, dan
    `"ghp_${"AAA…"}"` ketiganya 0 temuan (probe audit).
    Lintasan ini mengurai tiap literal menjadi segmen
    (_segmen_interpolasi — teks biasa, `$nama`, dan `${...}`)
    lalu menilai seperti rantai `+`: awalan rahasia di satu
    segmen teks (posisi <=16 dari awal rakitan, cerminan batas
    16 jalur lain) ditambah lanjutan sesudahnya — karakter
    teks + panjang efektif tiap interpolasi — dengan ambang 10
    yang sama. `${"lit"}` dinilai dari isi literalnya,
    `${nama}` / `$nama` dari panjang literal yang dipegang
    variabel itu (peta _peta_tetapan, penugasan terakhir
    sebelum titik ini); interpolasi yang isinya tak terbaca —
    `${...}` bukan literal/pengenal tunggal, atau `$nama`
    tanpa penugasan literal yang mendahului — DICURIGAI
    fail-closed seperti sufiks tak-dikenal di #2123. Penjaga
    agar kode sah tetap bersih: `\\$` (dolar escape) dan `$`
    yang tidak diikuti pengenal/`{` (`$5`, `$ `) adalah
    karakter biasa, bukan interpolasi; interpolasi yang
    terbukti pendek (dikenal <10, mis. `$pendek` = 2, atau
    ekor + sufiks = 9) tetap bersih lewat ambang yang sama;
    literal tanpa awalan (`"halo $suffix"`) tak dinilai; dan
    literal polos tanpa interpolasi (`"ghp_AAA…"`) bukan
    wewenang lintasan ini — itu urusan aturan utuh, dan tanpa
    penjaga ini tiap token utuh ikut tertuduh
    secret_split_literal.
    Residu yang didokumentasikan: awalan yang dipegang
    variabel lalu diinterpolasi (`"$prefix$suffix"` — awalan
    tak tertulis di literal, dan peta hanya menyimpan panjang
    + penanda awalan, bukan isi); awalan sesudah interpolasi
    tak-dikenal (posisinya tak terbaca, jadi tak bisa
    dipastikan <=16); interpolasi di literal LANJUTAN
    (`"ghp_" + "$suffix"` — rantai `+` hanya menjumlah
    panjang mentah literalnya). Interpolasi `$` dinilai di
    semua bahasa seperti jalur belah lain — string Python
    biasa yang kebetulan memuat `awalan$var` akan tertuduh;
    tekan dengan `audit-ignore: secret_split_literal` bila
    terbukti aman.
    """
    temuan: list[dict[str, object]] = []
    tetapan = _peta_tetapan(teks_utuh, teks_terblanko)
    for cocok in _LITERAL_RE.finditer(teks_utuh):
        awal = cocok.start()
        if teks_terblanko[awal] == " " and teks_utuh[awal] != " ":
            continue
        uraian = _segmen_interpolasi(teks_utuh, awal)
        if uraian is None:
            continue
        segmen, _akhir = uraian
        # Literal polos tanpa interpolasi bukan wewenang
        # lintasan ini: `"ghp_AAA…"` utuh adalah urusan aturan
        # utuh (secret_github_token dkk.), bukan belahan —
        # tanpa penjaga ini tiap token utuh ikut tertuduh
        # secret_split_literal dan asersi himpunan eksak
        # self-test runtuh.
        if not any(seg[0] in ("var", "unknown", "tmpl") for seg in segmen):
            continue
        if _rakit_segmen_menembak(segmen, tetapan, awal):
            _tambah_temuan_split(
                relative_path, relative_posix, lines, teks_utuh,
                rule, seen, temuan, awal,
            )
    return temuan


_JOIN_RE = re.compile(r"\.\s*(?:joinToString|join)\s*\(")
_CONCAT_RE = re.compile(r"\.\s*concat\s*\(")
# Nama pemanggil yang dipercaya mengembalikan koleksi (issue
# #2213): pabrik `*Of` (listOf/arrayOf/setOf/mutableListOf/
# arrayListOf/...) dan `Array` — `.join` atas hasilnya memang
# menggabung elemen-elemen argumennya. Pemanggil metode lain
# (mis. `.split(...)`) TIDAK diterima: argumennya bukan elemen
# rakitan (pemisah), dan menilainya sebagai elemen akan
# menuduh `x.split("ghp_", "AAA…").join("")` yang tak merakit
# apa pun.
_JOIN_PABRIK_RE = re.compile(r"([A-Za-z_][A-Za-z0-9_]*)$")


def _cari_pasangan_mundur(
    teks_terblanko: str, pos_tutup: int, buka: str, tutup: str
) -> int | None:
    """Offset kurung pembuka yang memasangkan penutup di
    [pos_tutup], atau None bila tak berimbang / lebih dari 2000
    karakter ke belakang. Berjalan atas teks terblanko agar
    kurung di dalam string tak dihitung; hanya pasangan
    [buka]/[tutup] yang dihitung (jenis kurung lain
    diabaikan).
    """
    dalam = 0
    i = pos_tutup
    batas = max(0, pos_tutup - 2000)
    while i >= batas:
        c = teks_terblanko[i]
        if c == tutup:
            dalam += 1
        elif c == buka:
            dalam -= 1
            if dalam == 0:
                return i
        i -= 1
    return None


def _pisah_isi_kurung(
    teks_terblanko: str, pos_buka: int, tutup: str
) -> list[tuple[int, int]]:
    """Rentang tiap bagian (awal, akhir) di dalam kurung yang
    dibuka di [pos_buka] — dipisah koma level teratas; [] bila
    kurung tak berimbang / penutup tak cocok. Cerminan
    _pisah_argumen, tetapi untuk `[` (penutup `]`) maupun `(`
    (penutup `)`); berjalan atas teks terblanko agar koma di
    dalam string tak memisah bagian.
    """
    bagian: list[tuple[int, int]] = []
    dalam = 0
    awal = pos_buka + 1
    i = pos_buka + 1
    while i < len(teks_terblanko):
        c = teks_terblanko[i]
        if c in "([{":
            dalam += 1
        elif c in ")]}":
            if dalam == 0:
                if c != tutup:
                    return []
                bagian.append((awal, i))
                return bagian
            dalam -= 1
        elif c == "," and dalam == 0:
            bagian.append((awal, i))
            awal = i + 1
        i += 1
    return []


def _segmen_elemen(
    teks_utuh: str, awal: int, akhir: int
) -> tuple:
    """Segmen untuk satu elemen rakitan join/concat pada rentang
    [awal:akhir] (offset absolut): ("lit", teks) untuk literal
    tunggal — termasuk bentuk ulang `"X" * N` / `.repeat(N)`
    (teks efektif dibatasi 2000 karakter seperti
    _jumlah_rantai); ("var", nama) untuk pengenal telanjang;
    ("unknown",) untuk sisanya (pemanggil, akses anggota,
    angka, ...).
    """
    i = awal
    while i < akhir and teks_utuh[i] in " \t\r\n":
        i += 1
    if i >= akhir:
        return ("unknown",)
    cocok = _LITERAL_RE.match(teks_utuh, i)
    if cocok is not None:
        isi = _lipat_escape(cocok.group(0)[1:-1])
        faktor, pos = _pengali_ulang(teks_utuh, cocok.end())
        j = pos
        while j < akhir and teks_utuh[j] in " \t\r\n":
            j += 1
        if j >= akhir:
            if faktor == 1:
                teks_efektif = isi
            else:
                ulang = min(faktor, max(1, 2000 // max(1, len(isi))))
                teks_efektif = isi * ulang
            return ("lit", teks_efektif)
        return ("unknown",)
    ident = _IDENT_RE.match(teks_utuh, i)
    if ident is not None:
        j = ident.end()
        while j < akhir and teks_utuh[j] in " \t\r\n":
            j += 1
        if j >= akhir:
            return ("var", ident.group(0))
    return ("unknown",)


def _pemisah_join_kosong(
    teks_utuh: str, teks_terblanko: str, rentang: list[tuple[int, int]]
) -> bool:
    """True bila argumen join/joinToString [rentang] membuktikan
    pemisah kosong: argumen posisi pertama (atau bernama
    `separator =`) adalah literal string kosong, dan tak ada
    literal string tak-kosong lain di argumen (prefix/postfix/
    truncated tak-kosong mengubah rakitan) maupun lambda
    transform (nilai elemen bisa berubah). Tanpa argumen,
    pemisah bawaan ("," / ", ") bukan kosong.
    """
    if not rentang:
        return False
    pemisah_kosong = False
    for idx, (awal, akhir) in enumerate(rentang):
        if "{" in teks_terblanko[awal:akhir]:
            return False
        teks_arg = teks_utuh[awal:akhir]
        for cocok in _LITERAL_RE.finditer(teks_arg):
            if _lipat_escape(cocok.group(0)[1:-1]) != "":
                return False
        bersih = teks_arg.strip()
        if bersih in ('""', "''"):
            if idx == 0:
                pemisah_kosong = True
        elif re.search(r"\bseparator\s*=\s*(\"\"|'')", teks_arg):
            pemisah_kosong = True
    return pemisah_kosong


def _temuan_split_join(
    relative_path: Path,
    relative_posix: str,
    lines: list[str],
    teks_utuh: str,
    teks_terblanko: str,
    rule: Rule,
    seen: set[tuple[Path, int, str]],
) -> list[dict[str, object]]:
    """Temuan secret_split_literal atas rakit lewat join/concat
    (issue #2213, residu #2073).

    Lintasan belah lama hanya mengenal `+` dan kawan-kawan —
    perakitan lewat array/gabung tidak dikenal sama sekali:
    `listOf("ghp_", "AAA…15").joinToString("")` (Kotlin),
    `["ghp_", "AAA…"].join("")` (JS), `"ghp_".concat("AAA…")`
    (JS), dan `["sk-proj-", "AAA…20"].join("")` (JS) semuanya
    0 temuan (probe audit). Lintasan ini menutup kedua bentuk:

    (1) `.join(` / `.joinToString(` atas koleksi literal —
    `[...]` atau pemanggil pabrik `*Of` / `Array(...)` —
    yang elemen-elemennya dinilai berurutan lewat
    _rakit_segmen_menembak (ambang 10 dan fail-closed yang
    sama); pemisah WAJIB terbukti kosong (argumen posisi
    pertama `""`, atau bernama `separator = ""`) — tanpa
    argumen pemisah bawaan ("," / ", ") memutus rakitan,
    dan literal tak-kosong lain (prefix/postfix/truncated)
    atau lambda transform membuat rakitan tak terbaca.
    Penerima variabel (`parts.join("")`) tak dilacak —
    butuh data-flow.

    (2) `.concat(` berantai atas literal —
    `"ghp_".concat("AAA…")`, termasuk banyak argumen dalam
    satu panggilan dan rantai `.concat(...).concat(...)`;
    penerima boleh berinterpolasi (diurai _segmen_interpolasi)
    dan boleh berbentuk ulang (`"ghp_".repeat(1)`); argumen
    yang bukan literal/pengenal telanjang dicurigai
    fail-closed seperti #2123.

    Temuan dipetakan ke baris awal rakitan (kurung buka
    koleksi / literal penerima). Residu yang didokumentasikan:
    penerima variabel untuk kedua bentuk; `String.join`
    statis (`String.join("", ...)` — elemennya di argumen,
    bukan penerima); `"".join([...])` Python (penerima
    adalah pemisah, bukan koleksi); rakit lewat `+` di dalam
    kurung penerima (`(listOf(...)).join("")` — elemennya
    satu panggilan, bukan literal).
    """
    temuan: list[dict[str, object]] = []
    tetapan = _peta_tetapan(teks_utuh, teks_terblanko)
    # --- Bentuk join/joinToString atas koleksi literal ---
    for cocok in _JOIN_RE.finditer(teks_utuh):
        titik = cocok.start()
        if teks_terblanko[titik] == " " and teks_utuh[titik] != " ":
            continue
        buka_paren = cocok.end() - 1
        rentang_asli = _pisah_argumen(teks_terblanko, buka_paren)
        if not rentang_asli:
            continue
        tutup = rentang_asli[-1][1]
        rentang = [
            (a, b) for a, b in rentang_asli if teks_utuh[a:b].strip() != ""
        ]
        if not rentang:
            continue
        if not _pemisah_join_kosong(teks_utuh, teks_terblanko, rentang):
            continue
        # Lambda trailing sesudah ')' mengubah nilai elemen.
        pos = tutup + 1
        while pos < len(teks_utuh) and teks_utuh[pos] in " \t\r\n":
            pos += 1
        if pos < len(teks_utuh) and teks_utuh[pos] == "{":
            continue
        # Penerima: mundur dari '.' ke ']' / ')'.
        j = titik - 1
        while j >= 0 and teks_terblanko[j] in " \t\r\n":
            j -= 1
        if j < 0:
            continue
        if teks_terblanko[j] == "]":
            buka = _cari_pasangan_mundur(teks_terblanko, j, "[", "]")
            if buka is None:
                continue
            bagian = _pisah_isi_kurung(teks_terblanko, buka, "]")
            awal_rakitan = buka
        elif teks_terblanko[j] == ")":
            buka = _cari_pasangan_mundur(teks_terblanko, j, "(", ")")
            if buka is None:
                continue
            nama = _JOIN_PABRIK_RE.search(teks_terblanko[:buka])
            if nama is None or not (
                nama.group(1) == "Array" or nama.group(1).endswith("Of")
            ):
                continue
            bagian = _pisah_argumen(teks_terblanko, buka)
            awal_rakitan = buka
        else:
            continue
        bagian = [
            (a, b) for a, b in bagian if teks_utuh[a:b].strip() != ""
        ]
        if not bagian:
            continue
        segmen = [_segmen_elemen(teks_utuh, a, b) for a, b in bagian]
        if _rakit_segmen_menembak(segmen, tetapan, titik):
            _tambah_temuan_split(
                relative_path, relative_posix, lines, teks_utuh,
                rule, seen, temuan, awal_rakitan,
            )
    # --- Bentuk concat berantai atas literal ---
    for cocok in _LITERAL_RE.finditer(teks_utuh):
        awal = cocok.start()
        if teks_terblanko[awal] == " " and teks_utuh[awal] != " ":
            continue
        uraian = _segmen_interpolasi(teks_utuh, awal)
        if uraian is None:
            continue
        segmen, pos = uraian
        # Bentuk ulang pada penerima polos (`"ghp_".repeat(1)`).
        if len(segmen) == 1 and segmen[0][0] == "lit":
            faktor, pos = _pengali_ulang(teks_utuh, pos)
            if faktor != 1:
                isi = segmen[0][1]
                ulang = min(faktor, max(1, 2000 // max(1, len(isi))))
                segmen = [("lit", isi * ulang)]
        while pos < len(teks_utuh) and teks_utuh[pos] in " \t\r\n":
            pos += 1
        rangkai = _CONCAT_RE.match(teks_utuh, pos)
        if rangkai is None:
            continue
        while rangkai is not None:
            buka_paren = rangkai.end() - 1
            rentang_asli = _pisah_argumen(teks_terblanko, buka_paren)
            if not rentang_asli:
                break
            tutup = rentang_asli[-1][1]
            rentang = [
                (a, b) for a, b in rentang_asli if teks_utuh[a:b].strip() != ""
            ]
            for a, b in rentang:
                segmen.append(_segmen_elemen(teks_utuh, a, b))
            pos = tutup + 1
            while pos < len(teks_utuh) and teks_utuh[pos] in " \t\r\n":
                pos += 1
            rangkai = _CONCAT_RE.match(teks_utuh, pos)
        if _rakit_segmen_menembak(segmen, tetapan, awal):
            _tambah_temuan_split(
                relative_path, relative_posix, lines, teks_utuh,
                rule, seen, temuan, awal,
            )
    return temuan



def _rakitan_menembak(nilai: str) -> bool:
    """Rakit string utuh [nilai] memuat awalan rahasia (posisi
    <=16) + lanjutan >=10 karakter (ambang rantai `+`)."""
    awalan = _SECRET_SPLIT_PREFIX_RE.search(nilai)
    return (
        awalan is not None
        and awalan.start() <= 16
        and len(nilai) - awalan.end() >= 10
        and re.match(r"[A-Za-z0-9_.\-/]{10}", nilai[awalan.end():])
        is not None
    )


def _nilai_rakit_expr(expr: str, tetapan_nilai: dict[str, str]) -> str | None:
    """Nilai string ekspresi rakit sederhana, atau None bila ada
    bagian tak terbaca: literal/gabungan `+`, chr(N)/*M,
    String.fromCharCode(...), sep.join([...]), pengenal yang
    memegang literal, dan kurung pembungkus."""
    expr = expr.strip()
    if not expr:
        return None
    # Gabungan tingkat-atas dengan + (di luar kurung/string).
    bagian = []
    awal = 0
    i = 0
    while i < len(expr):
        char = expr[i]
        if char in "\"'`":
            i = _akhir_literal_js(expr, i)
            continue
        if char in "([{":
            i = _akhir_kurung_js(expr, i)
            continue
        if char == "+":
            bagian.append(expr[awal:i])
            i += 1
            awal = i
            continue
        i += 1
    if bagian:
        bagian.append(expr[awal:])
        nilai_bagian = [_nilai_rakit_expr(b, tetapan_nilai) for b in bagian]
        if any(v is None for v in nilai_bagian):
            return None
        return "".join(v for v in nilai_bagian if v is not None)
    # Pengulangan *M di tingkat atas (Python chr/literal).
    cocok_ulang = re.match(r"^(.+?)\s*\*\s*(\d+)$", expr, re.S)
    if cocok_ulang and not expr.startswith(("\"", "'")):
        dasar = _nilai_rakit_expr(cocok_ulang.group(1), tetapan_nilai)
        if dasar is not None and len(dasar) * int(cocok_ulang.group(2)) <= 10000:
            return dasar * int(cocok_ulang.group(2))
        return None
    if expr.startswith("(") and _akhir_kurung_js(expr, 0) == len(expr):
        return _nilai_rakit_expr(expr[1:-1], tetapan_nilai)
    nilai = _nilai_literal_js(expr)
    if nilai is not None:
        return _lipat_escape(nilai) if "\\" in expr else nilai
    cocok_chr = re.fullmatch(r"chr\(\s*(0[xX][0-9a-fA-F]+|\d+)\s*\)", expr)
    if cocok_chr:
        try:
            return chr(int(cocok_chr.group(1), 0))
        except (ValueError, OverflowError):
            return None
    cocok_fcc = re.fullmatch(r"String\.fromCharCode\(([^()]*)\)", expr)
    if cocok_fcc:
        keluar = []
        for potong in cocok_fcc.group(1).split(","):
            potong = potong.strip()
            if not re.fullmatch(r"0[xX][0-9a-fA-F]+|\d+", potong):
                return None
            try:
                keluar.append(chr(int(potong, 0)))
            except (ValueError, OverflowError):
                return None
        return "".join(keluar)
    cocok_join = re.match(
        r"^([\"'])(?:\\.|(?!\1).)*\1\s*\.\s*join\s*\((.*)\)$", expr, re.S)
    if cocok_join:
        sep = _nilai_literal_js(expr[:expr.index(".join")].strip()) or ""
        dalam = cocok_join.group(2).strip()
        if dalam.startswith(("[", "(")) and \
                _akhir_kurung_js(dalam, 0) == len(dalam):
            dalam = dalam[1:-1]
        elemen = []
        for potong in _pisah_koma_atas(dalam):
            potong = potong.strip()
            if not potong:
                continue
            ulang = re.fullmatch(r"(.+?)\s*\*\s*(\d+)", potong, re.S)
            if ulang and potong.startswith(("[", "(")):
                isi_dalam = ulang.group(1).strip()[1:-1]
                sub = [_nilai_rakit_expr(s, tetapan_nilai)
                       for s in _pisah_koma_atas(isi_dalam) if s.strip()]
                if any(v is None for v in sub):
                    return None
                elemen.extend(sub * int(ulang.group(2)))
                continue
            v = _nilai_rakit_expr(potong, tetapan_nilai)
            if v is None:
                return None
            elemen.append(v)
        return sep.join(elemen)
    if re.fullmatch(r"[A-Za-z_$][\w$]*", expr):
        return tetapan_nilai.get(expr)
    return None


def _pisah_koma_atas(teks: str) -> list[str]:
    """Pisah [teks] pada koma tingkat-atas (sadar string/kurung)."""
    bagian = []
    awal = 0
    i = 0
    while i < len(teks):
        char = teks[i]
        if char in "\"'`":
            i = _akhir_literal_js(teks, i)
            continue
        if char in "([{":
            i = _akhir_kurung_js(teks, i)
            continue
        if char == ",":
            bagian.append(teks[awal:i])
            i += 1
            awal = i
            continue
        i += 1
    bagian.append(teks[awal:])
    return bagian


def _temuan_split_rakit2317(
    relative_path: Path,
    relative_posix: str,
    lines: list[str],
    teks_utuh: str,
    teks_terblanko: str,
    rule: Rule,
    seen: set[tuple[Path, int, str]],
) -> list[dict[str, object]]:
    """Rakit secret di luar rantai literal `+` (issue #2317):
    ''.join([...]) Python, chr(N)*M / String.fromCharCode sebagai
    lanjutan, %-format Python, dan interpolasi f-string/template/
    Kotlin yang awalannya dipegang variabel (a="ghp_"; f"{a}AAA…")
    — bentuk-bentuk yang menghasilkan token utuh saat runtime
    tetapi tak terlihat lintasan rantai/interpolasi lama."""
    temuan: list[dict[str, object]] = []
    # Peta nama -> nilai literal terakhir (per berkas, urutan teks).
    tetapan_nilai: dict[str, str] = {}
    for cocok in re.finditer(
            r"(?<![\w$.])(?:val|var|let|const)?\s*([A-Za-z_$][\w$]*)\s*"
            r"=(?![=>])\s*((\"|')(?:\\.|(?!\3)[^\\\n])*\3"
            r"(?:\s*\+\s*(\"|')(?:\\.|(?!\4)[^\\\n])*\4)*)",
            teks_utuh):
        if teks_terblanko[cocok.start()] == " " and \
                teks_utuh[cocok.start()] != " ":
            continue
        nilai = _nilai_literal_js(cocok.group(2))
        if nilai is not None:
            tetapan_nilai[cocok.group(1)] = _lipat_escape(nilai)

    def nilai_expr(expr: str) -> str | None:
        return _nilai_rakit_expr(expr, tetapan_nilai)

    def catat(awal: int, nilai: str | None) -> None:
        if nilai is None or not _rakitan_menembak(nilai):
            return
        if teks_terblanko[awal] == " " and teks_utuh[awal] != " ":
            return
        _tambah_temuan_split(
            relative_path, relative_posix, lines, teks_utuh, rule,
            seen, temuan, awal,
        )

    # ''.join([...]) dan lanjutan chr/fromCharCode sesudah literal
    # awalan (juga sebagai elemen join).
    for cocok in re.finditer(r"[\"'](?:\\.|[^\"'\\\n])*[\"']\s*\.\s*join\s*\(",
                             teks_utuh):
        akhir = _akhir_kurung_js(teks_utuh, cocok.end() - 1)
        catat(cocok.start(), nilai_expr(teks_utuh[cocok.start():akhir]))
    for cocok in _LITERAL_RE.finditer(teks_utuh):
        isi = _lipat_escape(cocok.group(0)[1:-1])
        if not _SECRET_SPLIT_PREFIX_RE.search(isi):
            continue
        sisa = teks_utuh[cocok.end():cocok.end() + 400]
        cocok_lanjut = re.match(
            r"\s*\+\s*((?:chr\(\s*(?:0[xX][0-9a-fA-F]+|\d+)\s*\)"
            r"|String\.fromCharCode\([^()]*\)"
            r"|[\"'](?:\\.|[^\"'\\\n])*[\"']\s*\.\s*join\s*\([^()]*\))"
            r"(?:\s*\*\s*\d+)?)", sisa)
        if cocok_lanjut:
            lanjut = nilai_expr(cocok_lanjut.group(1))
            if lanjut is not None:
                catat(cocok.start(), isi + lanjut)
    # %-format Python: "%s%s" % (a, b) / "ghp_%s" % suffix-literal.
    for cocok in _LITERAL_RE.finditer(teks_utuh):
        isi = _lipat_escape(cocok.group(0)[1:-1])
        if "%" not in isi:
            continue
        sisa = teks_utuh[cocok.end():]
        cocok_persen = re.match(r"\s*%\s*", sisa)
        if not cocok_persen:
            continue
        awal_arg = cocok.end() + cocok_persen.end()
        if awal_arg < len(teks_utuh) and teks_utuh[awal_arg] == "(":
            akhir = _akhir_kurung_js(teks_utuh, awal_arg)
            arg_teks = teks_utuh[awal_arg + 1:akhir - 1]
            argumen = [nilai_expr(a) for a in _pisah_koma_atas(arg_teks)
                       if a.strip()]
        else:
            akhir_baris = teks_utuh.find("\n", awal_arg)
            argumen = [nilai_expr(teks_utuh[awal_arg:akhir_baris])]
        if any(a is None for a in argumen):
            continue
        rakitan = isi.replace("%%", "\x00")
        for arg in argumen:
            rakitan = re.sub(r"%[#0\- +]*\d*(?:\.\d+)?[srd]",
                             lambda _m, a=arg: a or "", rakitan, count=1)
        catat(cocok.start(), rakitan.replace("\x00", "%"))
    # Interpolasi berawalan variabel: f"{a}AAA", `${a}AAA`,
    # "$aAAA", "${a}AAA" dengan a memegang awalan (atau sebaliknya
    # literal awalan + variabel suffix — yang terakhir sudah
    # ditangkap lintasan interpolasi lama, dedupe menjaga).
    pola_template = re.compile(
        r"(?:[fF]([\"'])(?:\\.|(?!\1)[^\\\n])*\1"
        r"|`(?:\\.|[^`\\])*`"
        r"|[\"'](?:\\.|[^\"'\\\n])*[\"'])")
    for cocok in pola_template.finditer(teks_utuh):
        mentah = cocok.group(0)
        if "$" not in mentah and "{" not in mentah:
            continue
        isi = mentah[1:-1] if mentah[0] in "\"'`" else mentah[2:-1]
        # Rakit segmen: teks biasa + interpolasi yang nilainya tahu.
        rakitan = ""
        i = 0
        utuh = True
        while i < len(isi):
            if isi[i] == "\\":
                hasil, i = _dekode_escape_di(isi, i)
                rakitan += hasil
                continue
            cocok_interp = re.match(
                r"(?:\$\{|\{|\$)([A-Za-z_$][\w$]*)\}?", isi[i:])
            if cocok_interp and ("$" in cocok_interp.group(0)
                                 or mentah[0] in "fF"):
                nilai = tetapan_nilai.get(cocok_interp.group(1))
                if nilai is None:
                    utuh = False
                    break
                rakitan += nilai
                i += cocok_interp.end()
                continue
            rakitan += isi[i]
            i += 1
        if utuh:
            catat(cocok.start(), rakitan)
    return temuan

def _temuan_split_literal(
    relative_path: Path,
    relative_posix: str,
    lines: list[str],
    teks_utuh: str,
    teks_terblanko: str,
    rule: Rule,
    seen: set[tuple[Path, int, str]],
) -> list[dict[str, object]]:
    """Temuan secret_split_literal atas rantai literal terbelah.

    Pola regex aturan hanya menilai satu baris dan satu literal
    lanjutan (`[^"'\\n]{10,}`), sehingga tiga bentuk lolos (issue
    #2073, residu #2049): (1) belahan yang terbungkus ke baris
    berikut (`+` di ujung baris, atau literal lanjutan di baris
    berikut tanpa `+` — konkatenasi implisit Python/C); (2) rantai
    pendek — tiap lanjutan <10 karakter tetapi total rakitannya
    >=10 (`5+15`, `4+4+12`); (3) bentuk ulang (`"B" * 36`,
    `"A" * 32` — panjang efektif = panjang literal × pengali).
    Lintasan ini memindai literal demi literal atas teks asli:
    literal berawalan rahasia diikuti rantai literal lanjutan
    (dipisah `+` opsional dan whitespace, termasuk newline) lalu
    panjang lanjutan DIJUMLAH — ambang 10 yang sama dengan aturan
    lama, kini atas total, bukan per literal. Bentuk ulang hanya
    dihitung bila pengalinya angka desimal; `"X" * n` / `.repeat(n)`
    (variabel) tak bisa dinilai dan hanya menyumbang panjang
    literalnya. Bentuk ulang Kotlin/JS (`"X".repeat(N)`, issue
    #2102) dihitung sama seperti `"X" * N`, termasuk sebagai
    sufiks literal awalan sendiri (`"ghp_".repeat(1) + …`).
    Penjaga agar kode sah tetap bersih: lanjutan pendek yang
    totalnya <10 (`"ghp_" + "abc"`, `"ghp_" + "AAAAA" + "AAAA"`
    = 9, `"B" * 5`, `"A".repeat(5)`) tetap bersih; lanjutan
    tanpa `+` yang menyeberangi LEBIH dari satu newline bukan
    kelanjutan (itu pernyataan lain); dan lanjutan tanpa `+` di
    baris berikut yang ISINYA SENDIRI berawalan rahasia
    (`"ghp_" + "abc"` diikuti baris `"TOKEN=ghp_" + ...`) bukan
    kelanjutan — itu awal ekspresi sendiri, bukan sambungan
    (tanpa penjaga ini, baris-baris fixture pendek yang
    berdampingan saling menelan dan jadi positif palsu); rantai
    dibatasi 20 literal / 2000 karakter; awal literal wajib di
    kode (bukan di dalam string/komentar — dicek lewat
    teks_terblanko seperti lintasan ProcessBuilder, jadi contoh
    di dalam string mentah/komentar tetap bersih).
    Rakit lewat variabel satu lompatan ditutup lintasan kedua
    (_temuan_split_variabel, issue #2102): `a = "ghp_"; x = a +
    "AAA…"` dan `x = a + b` dengan `b` memegang literal >=10
    ikut menembak; `x = a + suffix` (pengenal tak-dikenal,
    issue #2123) kini ikut dicurigai fail-closed — lihat dok
    fungsi itu. Rakit di luar rantai `+` ditutup empat lintasan
    berikutnya (issue #2147, #2183): `+=`
    (_temuan_split_plus_assign), StringBuilder
    (_temuan_split_builder — termasuk append berantai lintas
    baris), `.format` / `String.format`
    (_temuan_split_format), dan `buildString` Kotlin
    (_temuan_split_buildstring — termasuk `appendLine` dengan
    model putus-baris `\n`, dan sejak #2220 blok
    `StringBuilder(...).apply { ... }` yang penerimanya sama)
    — keempatnya memakai ambang 10 dan
    fail-closed yang sama lewat _nilai_sufiks. Rakit lewat
    interpolasi string ditutup lintasan kelima (issue #2212):
    `_temuan_split_interpolasi` — `"ghp_$suffix"`,
    `"ghp_${suffix}"`, dan `"ghp_${"AAA…"}"` — lihat dok
    fungsi itu. Rakit lewat join/concat ditutup lintasan keenam
    (issue #2213): `_temuan_split_join` — `listOf(...).joinToString("")`,
    `[...].join("")`, dan `"ghp_".concat(...)` — lihat dok
    fungsi itu. Suppression dan
    dedupe mengikuti lintasan lain (temuan dipetakan ke baris
    literal pertama / baris pemakaian variabel / baris `+=` /
    baris append yang melengkapi ambang / baris literal format).
    """
    temuan: list[dict[str, object]] = []
    for cocok in _LITERAL_RE.finditer(teks_utuh):
        awal = cocok.start()
        if teks_terblanko[awal] == " " and teks_utuh[awal] != " ":
            continue
        isi_mentah = cocok.group(0)[1:-1]
        isi = _lipat_escape(isi_mentah)
        awalan = _SECRET_SPLIT_PREFIX_RE.search(isi)
        if awalan is None or awalan.start() > 16:
            continue
        # Token utuh yang disamarkan escape berkode dalam satu
        # literal (issue #2317): sesudah decode, sisa sesudah
        # awalan >=10 berarti tokennya sudah utuh di literal ini.
        if re.search(r"\\(?:u\{|u[0-9a-fA-F]{4}|U[0-9a-fA-F]{8}"
                     r"|x[0-9a-fA-F]{2}|[0-7]{2,3})", isi_mentah) \
                and len(isi) - awalan.end() >= 10 \
                and re.fullmatch(r"[A-Za-z0-9_.\-/]+",
                                 isi[awalan.end():]):
            _tambah_temuan_split(
                relative_path, relative_posix, lines, teks_utuh, rule,
                seen, temuan, awal,
            )
            continue
        pos = cocok.end()
        # Sufiks ulang pada literal awalan sendiri
        # (`"ghp_".repeat(1) + …`, issue #2102): bukan lanjutan,
        # lewati agar rantai sesudahnya tetap dinilai.
        _faktor_awal, pos = _pengali_ulang(teks_utuh, pos)
        total, _pos_akhir = _jumlah_rantai(teks_utuh, teks_terblanko, pos, awal)
        if total < 10:
            continue
        _tambah_temuan_split(
            relative_path, relative_posix, lines, teks_utuh, rule, seen, temuan, awal
        )
    temuan.extend(
        _temuan_split_variabel(
            relative_path, relative_posix, lines, teks_utuh, teks_terblanko,
            rule, seen,
        )
    )
    temuan.extend(
        _temuan_split_plus_assign(
            relative_path, relative_posix, lines, teks_utuh, teks_terblanko,
            rule, seen,
        )
    )
    temuan.extend(
        _temuan_split_builder(
            relative_path, relative_posix, lines, teks_utuh, teks_terblanko,
            rule, seen,
        )
    )
    temuan.extend(
        _temuan_split_format(
            relative_path, relative_posix, lines, teks_utuh, teks_terblanko,
            rule, seen,
        )
    )
    temuan.extend(
        _temuan_split_buildstring(
            relative_path, relative_posix, lines, teks_utuh, teks_terblanko,
            rule, seen,
        )
    )
    temuan.extend(
        _temuan_split_interpolasi(
            relative_path, relative_posix, lines, teks_utuh, teks_terblanko,
            rule, seen,
        )
    )
    temuan.extend(
        _temuan_split_join(
            relative_path, relative_posix, lines, teks_utuh, teks_terblanko,
            rule, seen,
        )
    )
    temuan.extend(
        _temuan_split_rakit2317(
            relative_path, relative_posix, lines, teks_utuh, teks_terblanko,
            rule, seen,
        )
    )
    return temuan


# Interpolasi SQL di baris lanjutan (issue #2120, residu #2094):
# atom kutip pola rentang menelan isi string utuh, jadi lintasan
# multi-baris buta terhadap `$var`/`${...}` yang baru muncul di
# baris lanjutan panggilan sink yang terbungkus formatter — regex
# tak bisa membedakan isi string dari pemicu di luarnya. Lintasan
# khusus di bawah memindai tiap panggilan sink sadar-string (bukan
# lewat regex): kurung dibuka, lalu isi argumen dibaca sampai
# kurung penutup yang seimbang — literal string (`"..."` maupun
# mentah `"""..."""`) diperiksa isinya, komentar dan literal char
# dilewati, dan interpolasi `$var`/`${...}` yang hidup di dalam
# string argumen menembak. Penjaga yang sama dengan regex aturan
# dipertahankan: `\$id` (dolar escape — pasangan escape dilewati
# utuh, dan paritas backslash di string mentah) dan `$5` (dolar
# diikuti angka) tetap bersih; string berparameter `?` dan string
# tanpa interpolasi tetap bersih. Paritas backslash membuat
# `\\$id` (backslash escape + interpolasi) ikut tertangkap di
# sini, berbeda dengan regex sebaris yang menekannya (residu lama
# #2094 yang ikut tertutup). Cakupan satu panggilan penuh, sama
# seperti regex: interpolasi di argumen mana pun di dalam
# panggilan sink ikut tertuduh.
_SQL_SINK_AWAL_RE = re.compile(
    r"(?:\b(?:rawQuery|execSQL)|(?<!fun )\b(?:query|delete|update))\s*\("
)
# Batas jangkauan lintasan (karakter dari kurung buka panggilan):
# panggilan sink yang dibungkus formatter tetap pendek; tanpa
# batas, panggilan tanpa penutup (kode tak lengkap) memindai
# sisa berkas.
_SQL_PANGGILAN_BATAS = 2000


def _akhir_literal_char_sql(teks: str, i: int) -> int | None:
    """Indeks sesudah literal char sah yang dibuka di [i], atau None.

    Cerminan char_literal_end di blank_literals: bentuk sah
    maksimal 8 karakter (`'\\uXXXX'`); apostrof liar di luar
    literal dibiarkan sebagai karakter biasa (None).
    """
    n = len(teks)
    j = i + 1
    if j >= n:
        return None
    if teks[j] == "\\":
        if j + 1 < n and teks[j + 1] == "u":
            if j + 6 < n and teks[j + 6] == "'":
                return j + 7
            return None
        if j + 2 < n and teks[j + 2] == "'":
            return j + 3
        return None
    if teks[j] in "'\n":
        return None
    if j + 1 < n and teks[j + 1] == "'":
        return j + 2
    return None


def _lewat_template_sql(teks: str, i: int) -> int:
    """Lewati ekspresi template `${...}` mulai tepat sesudah `${`.

    Kembalikan indeks sesudah `}` penyeimbangnya (atau len(teks)
    bila tak berpasangan). Literal string dan komentar di dalam
    ekspresi ikut dilewati dengan sadar — `}` di dalam string
    atau komentar tak boleh menutup template lebih awal
    (jebakan yang sama dengan #329 di blank_literals).
    """
    n = len(teks)
    kedalaman = 1
    while i < n and kedalaman:
        if teks.startswith("//", i):
            j = teks.find("\n", i)
            i = n if j < 0 else j
        elif teks.startswith("/*", i):
            dalam = 1
            j = i + 2
            while j < n and dalam:
                if teks.startswith("/*", j):
                    dalam += 1
                    j += 2
                elif teks.startswith("*/", j):
                    dalam -= 1
                    j += 2
                else:
                    j += 1
            i = j
        elif teks[i] == '"':
            akhir, _kena = _interpolasi_dalam_string_sql(teks, i)
            i = akhir if akhir > i else i + 1
        elif teks[i] == "'":
            akhir = _akhir_literal_char_sql(teks, i)
            i = akhir if akhir is not None else i + 1
        elif teks[i] == "{":
            kedalaman += 1
            i += 1
        elif teks[i] == "}":
            kedalaman -= 1
            i += 1
        else:
            i += 1
    return i


def _akhir_interpolasi_konstan_sql(teks: str, i: int) -> int | None:
    """Indeks sesudah interpolasi KONSTAN yang dibuka `$` di [i],
    atau None bila bukan interpolasi konstan.

    Interpolasi konstan = rujukan yang nilainya diketahui statis
    berupa nama konstanta: `$KONSTANTA`, `$Obj.KONSTANTA`, atau
    `${...}` yang isinya hanya rantai pengenal berujung segmen
    SCREAMING_CASE (`${MediaStore.MediaColumns.RELATIVE_PATH}`,
    `${Build.VERSION.SDK_INT}` — konstanta framework; nilainya
    tak bisa membawa input luar). Segmen akhir berhuruf kecil
    (`$id`, `${id}`, `$user.name`, `${foo()}`) BUKAN konstan.
    Dipakai membebaskan interpolasi konstanta di lintasan
    terbungkus dan di lintasan per baris (lewat
    _tanpa_interpolasi_konstan_sql di bawah).
    """
    n = len(teks)
    if i + 1 >= n:
        return None
    if teks[i + 1] == "{":
        tutup = teks.find("}", i + 2)
        if tutup < 0:
            return None
        isi = teks[i + 2 : tutup].strip()
        bagian = isi.split(".")
        if not bagian or any(
            not re.fullmatch(r"[A-Za-z_][A-Za-z0-9_]*", segmen)
            for segmen in bagian
        ):
            return None
        akhir = bagian[-1]
        if re.fullmatch(r"[A-Z_][A-Z0-9_]*", akhir) and any(
            huruf.isupper() for huruf in akhir
        ):
            return tutup + 1
        return None
    j = i + 1
    if not (teks[j].isalpha() or teks[j] == "_"):
        return None
    while j < n and (teks[j].isalnum() or teks[j] == "_"):
        j += 1
    while j + 1 < n and teks[j] == "." and (
        teks[j + 1].isalpha() or teks[j + 1] == "_"
    ):
        j += 1
        while j < n and (teks[j].isalnum() or teks[j] == "_"):
            j += 1
    segmen_akhir = teks[i + 1 : j].split(".")[-1]
    if re.fullmatch(r"[A-Z_][A-Z0-9_]*", segmen_akhir) and any(
        huruf.isupper() for huruf in segmen_akhir
    ):
        return j
    return None


def _tanpa_interpolasi_konstan_sql(fragmen: str) -> str:
    """Salinan [fragmen] dengan tiap interpolasi konstan diganti
    spasi (panjang dipertahankan). Dipakai lintasan per baris di
    scan_text: pola aturan dicocokkan ulang atas salinan ini —
    bila masih cocok, temuan ditopang pemicu bukan-konstan dan
    tetap sah; bila tak lagi cocok, temuan itu hanya ditopang
    interpolasi konstanta dan dilepas.
    """
    keluar = list(fragmen)
    i = 0
    while i < len(fragmen):
        if fragmen[i] == "$":
            akhir = _akhir_interpolasi_konstan_sql(fragmen, i)
            if akhir is not None:
                for k in range(i, akhir):
                    keluar[k] = " "
                i = akhir
                continue
        i += 1
    return "".join(keluar)


def _interpolasi_dalam_string_sql(teks: str, i: int) -> tuple[int, bool]:
    """Pindai literal string yang dibuka di [i] (kutip-ganda biasa
    atau string mentah tiga-kutip).

    Kembalikan (akhir, kena) — [akhir] indeks sesudah penutup
    (atau len(teks) bila tak berpasangan / string biasa yang
    kehabisan baris), [kena] True bila ada interpolasi `$var`/
    `${...}` yang hidup di dalamnya. Pasangan escape di string
    biasa dilewati utuh (`\\` lalu `$` sesudahnya tetap hidup —
    itu backslash escape + interpolasi; `\\$` justru dolar
    literal karena `$`-nya tertelan pasangan escape). Di string
    mentah tak ada pasangan escape, jadi paritas backslash tepat
    sebelum `$` yang memutuskan: ganjil = dolar literal,
    genap = interpolasi hidup. `$` diikuti angka atau karakter
    lain bukan pengenal bukan interpolasi.
    """
    n = len(teks)
    mentah = teks.startswith('"""', i)
    j = i + 3 if mentah else i + 1
    kena = False
    while j < n:
        ch = teks[j]
        if mentah:
            if teks.startswith('"""', j):
                return j + 3, kena
        else:
            if ch == '"':
                return j + 1, kena
            if ch == "\n":
                return j, kena
            if ch == "\\":
                j += 2
                continue
        if ch == "$" and j + 1 < n:
            akhir_konstan = _akhir_interpolasi_konstan_sql(teks, j)
            if akhir_konstan is not None:
                # Rujukan konstanta (issue #2120): nama kolom
                # framework dan sejenisnya — nilainya tak bisa
                # membawa input luar, jadi bukan interpolasi yang
                # dituduh; lewati utuh tanpa menandai kena.
                j = akhir_konstan
                continue
            berikut = teks[j + 1]
            if berikut == "{" or berikut.isalpha() or berikut == "_":
                k = j - 1
                cacah = 0
                while k > i and teks[k] == "\\":
                    cacah += 1
                    k -= 1
                if cacah % 2 == 0:
                    kena = True
                    if berikut == "{":
                        j = _lewat_template_sql(teks, j + 2)
                        continue
                if berikut == "{":
                    j += 1
                    continue
                j += 1
                while j < n and (teks[j].isalnum() or teks[j] == "_"):
                    j += 1
                continue
        j += 1
    return n, kena


# Penentu format `%...` (issue #2215): `%s`/`%d`/`%f`/`%x`/… dengan
# indeks argumen (`%2$s`), kunci pemetaan Python (`%(nama)s`),
# flag/lebar/presisi (`%-10.2f`, `%*s`) — tetapi BUKAN `%%`
# (persen literal) dan bukan `%n` (baris baru, tanpa argumen).
_FORMAT_SPEC_RE = re.compile(
    r"%(?:\([^)]*\)|\d+\$)?[#0\- +]*(?:\d+|\*)?(?:\.(?:\d+|\*))?[hlL]?"
    r"[diouxXeEfFgGcrsaAt]"
)


def _isi_string_memuat_specifier(isi: str) -> bool:
    """True bila [isi] (konten literal string, tanpa kutip pembuka/
    penutup) memuat satu penentu format yang hidup. `%%` dilewati
    berpasangan supaya `%%s` tak terbaca sebagai `%s` (itu persen
    literal diikuti huruf `s`, bukan penentu)."""
    i = 0
    while i < len(isi):
        if isi[i] != "%":
            i += 1
            continue
        if isi.startswith("%%", i):
            i += 2
            continue
        if _FORMAT_SPEC_RE.match(isi, i) is not None:
            return True
        i += 1
    return False


def _akhir_string_sql(teks: str, i: int) -> tuple[int, str]:
    """(akhir, isi) literal string kutip-ganda yang dibuka di [i] —
    biasa atau mentah tiga-kutip `\"\"\"`. [akhir] indeks sesudah
    penutup (atau ujung teks/baris bila tak berpasangan); pasangan
    escape `\\` di string biasa dilewati utuh. Cerminan
    _interpolasi_dalam_string_sql tanpa penilaian interpolasi —
    yang dinilai di sini penentu format `%...`, bukan `$...`."""
    n = len(teks)
    mentah = teks.startswith('"""', i)
    j = i + 3 if mentah else i + 1
    awal_isi = j
    while j < n:
        ch = teks[j]
        if mentah:
            if teks.startswith('"""', j):
                return j + 3, teks[awal_isi:j]
        else:
            if ch == '"':
                return j + 1, teks[awal_isi:j]
            if ch == "\n":
                return j, teks[awal_isi:j]
            if ch == "\\":
                j += 2
                continue
        j += 1
    return n, teks[awal_isi:n]


def _tutup_panggilan_sql(teks: str, buka: int, akhir_maks: int) -> int | None:
    """Indeks `)` pasangan dari `(` di [buka], atau None bila tak
    tercapai sebelum [akhir_maks] / `;` di kedalaman panggilan
    sendiri (kode tak lengkap). String, literal char, dan komentar
    dilewati sadar-konteks seperti _interpolasi_dalam_panggilan_sql
    supaya kurung di dalamnya tak mengacaukan hitungan; `;` di
    dalam blok kurawal (lambda) bukan akhir pernyataan."""
    dalam = 0
    dalam_kurawal = 0
    i = buka
    while i < akhir_maks:
        ch = teks[i]
        if ch == "(":
            dalam += 1
            i += 1
        elif ch == ")":
            dalam -= 1
            if dalam == 0:
                return i
            i += 1
        elif ch == "{":
            dalam_kurawal += 1
            i += 1
        elif ch == "}":
            if dalam_kurawal:
                dalam_kurawal -= 1
            i += 1
        elif ch == '"':
            akhir, _isi = _akhir_string_sql(teks, i)
            i = akhir if akhir > i else i + 1
        elif ch == "'":
            akhir = _akhir_literal_char_sql(teks, i)
            i = akhir if akhir is not None else i + 1
        elif teks.startswith("//", i):
            j = teks.find("\n", i)
            i = akhir_maks if j < 0 else j
        elif teks.startswith("/*", i):
            dalam_komen = 1
            j = i + 2
            while j < akhir_maks and dalam_komen:
                if teks.startswith("/*", j):
                    dalam_komen += 1
                    j += 2
                elif teks.startswith("*/", j):
                    dalam_komen -= 1
                    j += 2
                else:
                    j += 1
            i = j
        elif ch == ";" and dalam == 1 and dalam_kurawal == 0:
            return None
        else:
            i += 1
    return None


def _pisah_argumen_sql(teks: str, awal: int, akhir: int) -> list[tuple[int, int]]:
    """[(awal, akhir)] tiap argumen tingkat-atas di [awal, akhir) —
    koma di dalam kurung/kurawal/siku, string, literal char, dan
    komentar bukan pemisah."""
    hasil: list[tuple[int, int]] = []
    dalam = 0
    awal_seg = awal
    i = awal
    while i < akhir:
        ch = teks[i]
        if ch in "([{":
            dalam += 1
            i += 1
        elif ch in ")]}":
            dalam -= 1
            i += 1
        elif ch == "," and dalam == 0:
            hasil.append((awal_seg, i))
            awal_seg = i + 1
            i += 1
        elif ch == '"':
            akhir_s, _isi = _akhir_string_sql(teks, i)
            i = akhir_s if akhir_s > i else i + 1
        elif ch == "'":
            akhir_c = _akhir_literal_char_sql(teks, i)
            i = akhir_c if akhir_c is not None else i + 1
        elif teks.startswith("//", i):
            j = teks.find("\n", i)
            i = akhir if j < 0 else j
        elif teks.startswith("/*", i):
            dalam_komen = 1
            j = i + 2
            while j < akhir and dalam_komen:
                if teks.startswith("/*", j):
                    dalam_komen += 1
                    j += 2
                elif teks.startswith("*/", j):
                    dalam_komen -= 1
                    j += 2
                else:
                    j += 1
            i = j
        else:
            i += 1
    hasil.append((awal_seg, akhir))
    return hasil


# Panggilan String.format (issue #2215): `String` sebagai pengenal
# utuh diikuti `.format(` — `myString.format(` tak cocok karena
# `\b` gagal sesudah `my`, dan `String . format (` (spasi) ikut
# dikenali seperti ejaan rapatnya.
_STRING_FORMAT_RE = re.compile(r"\bString\s*\.\s*format\s*\(")


def _string_format_berbahaya(teks: str, buka_format: int, akhir_maks: int) -> bool:
    """True bila panggilan String.format yang `(`-nya di [buka_format]
    merakit dari string format berpenentu (`%s`, `%d`, …) ditambah
    sedikitnya satu argumen nilai sesudahnya. Tanpa penentu, atau
    tanpa argumen (`String.format("...%s")` — pengecualian runtime,
    bukan injeksi), aman. Argumen pertama boleh gabungan literal
    (`"a" + "b%s"`) — tiap literal di dalamnya dinilai."""
    tutup = _tutup_panggilan_sql(teks, buka_format, akhir_maks)
    if tutup is None:
        return False
    segmen = _pisah_argumen_sql(teks, buka_format + 1, tutup)
    if len(segmen) < 2:
        return False
    awal0, akhir0 = segmen[0]
    i = awal0
    while i < akhir0:
        if teks[i] == '"':
            akhir_s, isi = _akhir_string_sql(teks, i)
            if _isi_string_memuat_specifier(isi):
                return True
            i = akhir_s if akhir_s > i else i + 1
        else:
            i += 1
    return False


def _format_dalam_rentang_sql(teks: str, awal: int, akhir: int) -> bool:
    """True bila rentang [awal, akhir) merakit SQL lewat formatter:
    `String.format("...%s...", nilai)` atau `"...%s..." % (nilai,)` /
    `"...%s..." % nilai` (gaya Python). String berpenentu yang tak
    diikuti argumen / operator `%` bukan rakitan — `"%s"` polos atau
    `"100%"` tetap bersih. Komentar dan literal char dilewati;
    string diperiksa isinya lewat _akhir_string_sql."""
    i = awal
    while i < akhir:
        ch = teks[i]
        if ch == '"':
            akhir_s, isi = _akhir_string_sql(teks, i)
            if _isi_string_memuat_specifier(isi):
                j = akhir_s
                while j < akhir and teks[j] in " \t\r\n":
                    j += 1
                if j < akhir and teks[j] == "%" and (
                    j + 1 >= akhir or teks[j + 1] != "%"
                ):
                    return True
            i = akhir_s if akhir_s > i else i + 1
            continue
        if ch == "'":
            akhir_c = _akhir_literal_char_sql(teks, i)
            i = akhir_c if akhir_c is not None else i + 1
            continue
        if teks.startswith("//", i):
            j = teks.find("\n", i)
            i = akhir if j < 0 else j
            continue
        if teks.startswith("/*", i):
            dalam_komen = 1
            j = i + 2
            while j < akhir and dalam_komen:
                if teks.startswith("/*", j):
                    dalam_komen += 1
                    j += 2
                elif teks.startswith("*/", j):
                    dalam_komen -= 1
                    j += 2
                else:
                    j += 1
            i = j
            continue
        cocok = _STRING_FORMAT_RE.match(teks, i)
        if cocok is not None:
            if _string_format_berbahaya(teks, cocok.end() - 1, akhir):
                return True
            i = cocok.end()
            continue
        i += 1
    return False


def _format_dalam_panggilan_sql(teks: str, awal_kurung: int) -> bool:
    """True bila argumen panggilan sink yang dibuka di [awal_kurung]
    merakit SQL lewat formatter (issue #2215) — penilai yang sama
    dengan _interpolasi_dalam_panggilan_sql, tetapi untuk `%...`,
    bukan `$...`. False bila kurung penutup tak tercapai dalam
    _SQL_PANGGILAN_BATAS karakter (kode tak lengkap)."""
    n = len(teks)
    tutup = _tutup_panggilan_sql(
        teks, awal_kurung, min(n, awal_kurung + _SQL_PANGGILAN_BATAS)
    )
    if tutup is None:
        return False
    return _format_dalam_rentang_sql(teks, awal_kurung + 1, tutup)


def _interpolasi_dalam_panggilan_sql(teks: str, awal_kurung: int) -> bool:
    """True bila argumen panggilan yang dibuka di [awal_kurung]
    memuat interpolasi `$var`/`${...}` yang hidup di dalam literal
    string. Kurung dihitung seimbang (panggilan bersarang ikut
    dilewati); `;` di kedalaman panggilan sendiri — di luar badan
    lambda — mengakhiri pernyataan; komentar dan literal char
    dilewati. False bila kurung penutup tak tercapai dalam
    _SQL_PANGGILAN_BATAS karakter (kode tak lengkap).
    """
    n = len(teks)
    batas = min(n, awal_kurung + _SQL_PANGGILAN_BATAS)
    kedalaman_kurung = 1
    kedalaman_kurawal = 0
    i = awal_kurung + 1
    while i < batas:
        ch = teks[i]
        if ch == "(":
            kedalaman_kurung += 1
            i += 1
        elif ch == ")":
            kedalaman_kurung -= 1
            if kedalaman_kurung == 0:
                return False
            i += 1
        elif ch == "{":
            kedalaman_kurawal += 1
            i += 1
        elif ch == "}":
            if kedalaman_kurawal:
                kedalaman_kurawal -= 1
            i += 1
        elif ch == ";" and kedalaman_kurung == 1 and kedalaman_kurawal == 0:
            return False
        elif teks.startswith("//", i):
            j = teks.find("\n", i)
            i = batas if j < 0 else j
        elif teks.startswith("/*", i):
            dalam = 1
            j = i + 2
            while j < batas and dalam:
                if teks.startswith("/*", j):
                    dalam += 1
                    j += 2
                elif teks.startswith("*/", j):
                    dalam -= 1
                    j += 2
                else:
                    j += 1
            i = j
        elif ch == '"':
            akhir, kena = _interpolasi_dalam_string_sql(teks, i)
            if kena:
                return True
            i = akhir if akhir > i else i + 1
        elif ch == "'":
            akhir = _akhir_literal_char_sql(teks, i)
            i = akhir if akhir is not None else i + 1
        else:
            i += 1
    return False


def _temuan_sql_interpolasi_terbungkus(
    relative_path: Path,
    relative_posix: str,
    lines: list[str],
    teks_utuh: str,
    teks_terblanko: str,
    rule: Rule,
    seen: set[tuple[Path, int, str]],
) -> list[dict[str, object]]:
    """Temuan sql_injection_sink atas interpolasi di baris lanjutan
    panggilan sink yang terbungkus (issue #2120, residu #2094) dan
    atas perakitan lewat formatter (issue #2215).

    Tiap awalan sink (rawQuery/execSQL/query/delete/update, dengan
    pengecualian deklarasi `fun query(`/`fun delete/`/`fun update/`
    yang sama dengan regex aturan) dinilai argumennya lewat
    _interpolasi_dalam_panggilan_sql atas teks asli — isi
    string-lah yang dinilai — ATAU lewat _format_dalam_panggilan_sql
    (`String.format("...%s...", nilai)` dan `"...%s..." % (nilai,)`).
    Awal panggilan wajib di kode (bukan di dalam string/komentar —
    dicek lewat teks_terblanko seperti lintasan ProcessBuilder).
    Dedupe lewat `seen` membuat bentuk sebaris (sudah tertangkap
    lintasan per baris di baris yang sama) tidak ganda; suppression
    mengikuti lintasan lain lewat _tambah_temuan_di_offset (temuan
    dipetakan ke baris awal panggilan).
    """
    temuan: list[dict[str, object]] = []
    for cocok in _SQL_SINK_AWAL_RE.finditer(teks_utuh):
        awal = cocok.start()
        if teks_terblanko[awal] == " " and teks_utuh[awal] != " ":
            continue
        if not _interpolasi_dalam_panggilan_sql(
            teks_utuh, cocok.end() - 1
        ) and not _format_dalam_panggilan_sql(teks_utuh, cocok.end() - 1):
            continue
        _tambah_temuan_di_offset(
            relative_path, relative_posix, lines, teks_utuh,
            rule, seen, temuan, awal,
        )
    return temuan


# Awalan sink SQL di Python (issue #2215): DB-API memakai
# `cursor.execute`/`executemany` — nama itu tak ada di
# _SQL_SINK_AWAL_RE (Kotlin/Java: rawQuery/execSQL/query/delete/
# update) — ditambah `query`/`delete`/`update` generik supaya
# bentuk probe audit (`db.query("...%s" % (id,))`) ikut tertutup.
_SQL_SINK_AWAL_PY_RE = re.compile(
    r"\b(?:execute|executemany|query|delete|update)\s*\("
)


def _temuan_sql_format_python(
    relative_path: Path,
    relative_posix: str,
    lines: list[str],
    teks_utuh: str,
    teks_terblanko: str,
    rule: Rule,
    seen: set[tuple[Path, int, str]],
) -> list[dict[str, object]]:
    """Temuan sql_injection_sink atas perakitan %-format di Python
    (issue #2215) — bentuk yang tak terjangkau lintasan Kotlin/Java:
    aturan sql_injection_sink hanya berlaku untuk Kotlin/Java,
    sehingga `"SELECT ... %s" % (id,)` di berkas .py lolos total
    walau sinknya sama berbahayanya. Lintasan ini menilai HANYA
    format (bukan interpolasi `$` — di Python `$` adalah dolar
    literal, bukan interpolasi) di argumen tiap panggilan sink
    Python; dedupe + suppression lewat _tambah_temuan_di_offset
    (temuan dipetakan ke baris awal panggilan).
    """
    temuan: list[dict[str, object]] = []
    for cocok in _SQL_SINK_AWAL_PY_RE.finditer(teks_utuh):
        awal = cocok.start()
        if teks_terblanko[awal] == " " and teks_utuh[awal] != " ":
            continue
        if not _format_dalam_panggilan_sql(teks_utuh, cocok.end() - 1):
            continue
        _tambah_temuan_di_offset(
            relative_path, relative_posix, lines, teks_utuh,
            rule, seen, temuan, awal,
        )
    return temuan


def _variabel_sql_berbahaya(
    peta: dict[str, list[tuple[int, bool]]], nama: str, batas: int
) -> bool:
    """True bila penugasan terakhir [nama] sebelum [batas] di [peta]
    memegang seleksi berbahaya, atau False bila tak ada / aman.
    """
    riwayat = peta.get(nama)
    if not riwayat:
        return False
    berbahaya = False
    ada = False
    for offset, nilai in riwayat:
        if offset < batas:
            berbahaya, ada = nilai, True
        else:
            break
    return berbahaya if ada else False


def _argumen_sql_berbahaya(
    teks: str, awal: int, akhir: int, peta: dict[str, list[tuple[int, bool]]]
) -> bool:
    """True bila rentang [awal, akhir) merakit seleksi SQL dari
    input luar (issue #2188, residu #2120; issue #2223 memakai
    penilai ini juga untuk argumen di situs panggil fungsi).

    Dinilai sadar-string atas rentang itu: literal string yang
    memuat interpolasi hidup (`$var`/`${...}` bukan-konstan —
    penilai yang sama dengan lintasan terbungkus,
    _interpolasi_dalam_string_sql) berbahaya; gabungan `+`
    pengenal (`"id=" + id`) berbahaya — sejalan dengan penjaga
    regex sebaris yang menuduh `+` diikuti bukan-literal,
    termasuk `+ KONSTANTA` (fail-closed, konvensi yang sama);
    gabungan `+` literal (`"a" + "=1"`) aman; pengenal telanjang
    sebagai satu-satunya suku berbahaya hanya bila ia alias dari
    variabel berbahaya di [peta] (satu lompatan, seperti alias
    #2146) — parameter / pengenal tak dikenal TIDAK berbahaya di
    sini, sejalan dengan konvensi lama bahwa seleksi variabel
    telanjang (`r.query(c, p, s, a, null)`) bersih. Rantai
    `obj.field` dilewati (segmen sesudah titik bukan suku), dan
    `//` mengakhiri penilaian rentang.

    Perakitan lewat formatter (issue #2215): `val q =
    String.format("...%s", id)` sama berbahayanya dengan
    interpolasi/gabungan di atas — dinilai di sini supaya
    `db.rawQuery(q, null)` menembak lewat peta variabel.
    """
    if _format_dalam_rentang_sql(teks, awal, akhir):
        return True
    i = awal
    ada_suku = False
    sesudah_plus = False
    sesudah_titik = False
    while i < akhir:
        ch = teks[i]
        if ch in " \t\r\n":
            i += 1
            continue
        if teks.startswith("//", i):
            break
        if ch == '"':
            _akhir, kena = _interpolasi_dalam_string_sql(teks, i)
            if kena:
                return True
            i = _akhir if _akhir > i else i + 1
            ada_suku = True
            sesudah_plus = False
            sesudah_titik = False
            continue
        if ch == "'":
            akhir_c = _akhir_literal_char_sql(teks, i)
            i = akhir_c if akhir_c is not None else i + 1
            ada_suku = True
            sesudah_plus = False
            sesudah_titik = False
            continue
        if ch == "+":
            sesudah_plus = True
            i += 1
            continue
        if ch == ".":
            sesudah_titik = True
            i += 1
            continue
        if ch in "()":
            i += 1
            continue
        if ch == ";":
            break
        cocok = _IDENT_RE.match(teks, i)
        if cocok is None:
            # Suku tak dikenal (pemanggilan, literal angka, ...):
            # nilainya tak terbaca — bukan bukti interpolasi, jadi
            # rentang ini tak dicatat berbahaya (bentuk `val s =
            # buatSeleksi(id)` tetap buta; residu yang diakui).
            return False
        nama = cocok.group(0)
        if sesudah_titik:
            sesudah_titik = False
            i = cocok.end()
            continue
        if not ada_suku or sesudah_plus:
            if sesudah_plus:
                return True
            if _variabel_sql_berbahaya(peta, nama, awal):
                return True
        ada_suku = True
        sesudah_plus = False
        i = cocok.end()
    return False


def _rhs_sql_berbahaya(
    teks: str, pos: int, peta: dict[str, list[tuple[int, bool]]]
) -> bool:
    """True bila sisi kanan penugasan mulai [pos] merakit seleksi
    SQL dari input luar (issue #2188, residu #2120) — penilai
    rentangnya _argumen_sql_berbahaya. RHS multi-baris (issue
    #2223): `val w = "id=" +` lalu `id` di baris berikut — rentang
    lanjut selama baris berakhir `+` atau baris berikut (lewati
    baris kosong) diawali `+` (kontinuasi Kotlin tanpa `;`),
    maks 5 baris lanjutan / 2000 karakter.
    """
    n = len(teks)
    akhir_baris = teks.find("\n", pos)
    if akhir_baris < 0:
        akhir_baris = n
    for _lanjutan in range(5):
        if akhir_baris >= n:
            break
        j = akhir_baris - 1
        while j >= pos and teks[j] in " \t\r":
            j -= 1
        lanjut = j >= pos and teks[j] == "+"
        if not lanjut:
            k = akhir_baris + 1
            while True:
                akhir_berikut = teks.find("\n", k)
                if akhir_berikut < 0:
                    akhir_berikut = n
                isi_berikut = teks[k:akhir_berikut].strip()
                if isi_berikut:
                    lanjut = isi_berikut.startswith("+")
                    break
                if akhir_berikut >= n:
                    break
                k = akhir_berikut + 1
        if not lanjut:
            break
        berikut = teks.find("\n", akhir_baris + 1)
        if berikut < 0:
            berikut = n
        if berikut - pos > 2000:
            break
        akhir_baris = berikut
    return _argumen_sql_berbahaya(teks, pos, akhir_baris, peta)


def _peta_sql_variabel(
    teks_utuh: str, teks_terblanko: str
) -> dict[str, list[tuple[int, bool]]]:
    """nama -> [(offset_penugasan, berbahaya)] untuk penugasan
    string sederhana di berkas (issue #2188). Pola penugasannya
    sama dengan lintasan ProcessBuilder (_PB_ASSIGN_RE); nilainya
    dinilai saat penugasan dibaca, dari penugasan SEBELUMNYA saja
    (tekstual, per berkas): penugasan ulang menimpa, alias satu
    lompatan (`val t = s`) ikut terbaca, dan penugasan di dalam
    string/komentar dilewati lewat teks_terblanko.
    """
    peta: dict[str, list[tuple[int, bool]]] = {}
    for tetapkan in _PB_ASSIGN_RE.finditer(teks_utuh):
        # Nama ber-backtick (issue #2191): sama seperti peta shell
        # di atas — `` `selection` `` mengikat nama yang sama
        # dengan `selection` polos.
        nama = tetapkan.group(1).strip("`")
        awal_nama = tetapkan.start(1)
        if teks_terblanko[awal_nama] == " " and teks_utuh[awal_nama] != " ":
            continue
        pos = tetapkan.end()
        berbahaya = _rhs_sql_berbahaya(teks_utuh, pos, peta)
        peta.setdefault(nama, []).append((awal_nama, berbahaya))
    return peta


def _kupas_kurung_sql(fragmen: str) -> str:
    """Kupas kurung pembungkus luar [fragmen] yang seimbang
    (`(w + "x")` → `w + "x"`, `(w)` → `w`); `(a) + (b)` tak
    berubah karena kurung bukanya tak menutup di akhir. Sadar
    string/char supaya `(` di dalam literal tak mengacaukan
    hitungan. Dipakai menilai argumen sink (issue #2223).
    """
    fragmen = fragmen.strip()
    while len(fragmen) >= 2 and fragmen[0] == "(" and fragmen[-1] == ")":
        dalam = 0
        tutup = -1
        i = 0
        n = len(fragmen)
        while i < n:
            c = fragmen[i]
            if c == '"':
                akhir, _k = _interpolasi_dalam_string_sql(fragmen, i)
                i = akhir if akhir > i else i + 1
                continue
            if c == "'":
                akhir = _akhir_literal_char_sql(fragmen, i)
                i = akhir if akhir is not None else i + 1
                continue
            if c == "(":
                dalam += 1
            elif c == ")":
                dalam -= 1
                if dalam == 0:
                    tutup = i
                    break
            i += 1
        if tutup != n - 1:
            break
        fragmen = fragmen[1:-1].strip()
    return fragmen


def _suku_plus_sql(fragmen: str) -> list[str]:
    """Pecah [fragmen] argumen sink pada `+` tingkat-atas (issue
    #2223): string/char/komentar dan kurung bersarang dilewati
    sadar-konteks, jadi `+` di dalamnya bukan pemisah. Dipakai
    _argumen_sink_memakai_variabel_berbahaya — suku berupa
    pengenal telanjang yang memegang seleksi berbahaya menuduh
    seluruh argumen (`w + " AND x=1"` menembak bila `w`
    berbahaya; `table + " AND x=1"` dengan `table` aman tetap
    bersih).
    """
    suku: list[str] = []
    dalam = 0
    awal = 0
    i = 0
    n = len(fragmen)
    while i < n:
        ch = fragmen[i]
        if ch == '"':
            akhir, _kena = _interpolasi_dalam_string_sql(fragmen, i)
            i = akhir if akhir > i else i + 1
            continue
        if ch == "'":
            akhir = _akhir_literal_char_sql(fragmen, i)
            i = akhir if akhir is not None else i + 1
            continue
        if fragmen.startswith("//", i):
            j = fragmen.find("\n", i)
            i = n if j < 0 else j
            continue
        if fragmen.startswith("/*", i):
            j = fragmen.find("*/", i + 2)
            i = n if j < 0 else j + 2
            continue
        if ch in "([{":
            dalam += 1
        elif ch in ")]}":
            dalam = max(0, dalam - 1)
        elif ch == "+" and dalam == 0:
            suku.append(fragmen[awal:i])
            awal = i + 1
        i += 1
    suku.append(fragmen[awal:])
    return suku


def _argumen_sink_memakai_variabel_berbahaya(
    teks: str,
    awal_kurung: int,
    peta: dict[str, list[tuple[int, bool]]],
    batas: int,
) -> bool:
    """True bila satu argumen tingkat-atas panggilan sink yang
    dibuka di [awal_kurung] adalah pengenal telanjang yang
    penugasan terakhirnya sebelum [batas] memegang seleksi
    berbahaya (issue #2188). Argumen dipisah koma tingkat-atas;
    string (biasa/mentah), literal char, dan komentar dilewati
    sadar-konteks; kurung bersarang (arrayOf/lambda) ikut
    dihitung. False bila kurung penutup tak tercapai dalam
    _SQL_PANGGILAN_BATAS karakter (kode tak lengkap).
    """
    n = len(teks)
    batas_pindai = min(n, awal_kurung + _SQL_PANGGILAN_BATAS)
    kedalaman = 1
    i = awal_kurung + 1
    awal_argumen = i

    def argumen_berbahaya(awal: int, akhir: int) -> bool:
        # Sufiks literal di situs panggil (issue #2223): argumen
        # tak lagi dituntut pengenal telanjang utuh — pecah pada
        # `+` tingkat-atas dan tuduh bila ADA suku berupa pengenal
        # berbahaya di peta (`w + " AND x=1"` menembak karena `w`
        # berbahaya; `table + " AND x=1"` dengan `table` aman tetap
        # bersih — selaras dengan _rhs_sql_berbahaya yang hanya
        # menuduh `+` diikuti ident, dan regex sebaris yang menuduh
        # `+` diikuti bukan-literal).
        fragmen = _kupas_kurung_sql(teks[awal:akhir])
        for suku in _suku_plus_sql(fragmen):
            suku = _kupas_kurung_sql(suku)
            cocok = _IDENT_RE.fullmatch(suku)
            if cocok is None:
                continue
            if _variabel_sql_berbahaya(peta, cocok.group(0), batas):
                return True
        return False

    while i < batas_pindai:
        ch = teks[i]
        if ch in "([":
            kedalaman += 1
            i += 1
        elif ch == "{":
            kedalaman += 1
            i += 1
        elif ch in ")]}":
            kedalaman -= 1
            if kedalaman == 0:
                return argumen_berbahaya(awal_argumen, i)
            i += 1
        elif ch == "," and kedalaman == 1:
            if argumen_berbahaya(awal_argumen, i):
                return True
            i += 1
            awal_argumen = i
        elif ch == ";" and kedalaman == 1:
            return False
        elif teks.startswith("//", i):
            j = teks.find("\n", i)
            i = batas_pindai if j < 0 else j
        elif teks.startswith("/*", i):
            dalam = 1
            j = i + 2
            while j < batas_pindai and dalam:
                if teks.startswith("/*", j):
                    dalam += 1
                    j += 2
                elif teks.startswith("*/", j):
                    dalam -= 1
                    j += 2
                else:
                    j += 1
            i = j
        elif ch == '"':
            akhir, _kena = _interpolasi_dalam_string_sql(teks, i)
            i = akhir if akhir > i else i + 1
        elif ch == "'":
            akhir = _akhir_literal_char_sql(teks, i)
            i = akhir if akhir is not None else i + 1
        else:
            i += 1
    return False


def _temuan_sql_seleksi_variabel(
    relative_path: Path,
    relative_posix: str,
    lines: list[str],
    teks_utuh: str,
    teks_terblanko: str,
    rule: Rule,
    seen: set[tuple[Path, int, str]],
) -> list[dict[str, object]]:
    """Temuan sql_injection_sink atas seleksi yang dirakit dulu di
    variabel lalu dioper ke panggilan sink (issue #2188, residu
    #2120).

    Tiap awalan sink (rawQuery/execSQL/query/delete/update, dengan
    pengecualian deklarasi yang sama dengan lintasan terbungkus)
    dinilai argumennya: argumen pengenal telanjang yang memegang
    seleksi berinterpolasi input menembak di baris awal panggilan.
    Penilai RHS-nya (_rhs_sql_berbahaya) membebaskan interpolasi
    konstanta (`${MediaStore.MediaColumns.X}`) dan seleksi
    berparameter (`?`), jadi keempat situs hidup
    HttpControlServer.kt (`val selection = "...
    ${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ? ..."`) tetap
    bersih. Dedupe lewat `seen` membuat bentuk sebaris (sudah
    tertangkap lintasan per baris di baris yang sama) tidak ganda;
    suppression mengikuti lintasan lain lewat
    _tambah_temuan_di_offset.
    """
    temuan: list[dict[str, object]] = []
    peta = _peta_sql_variabel(teks_utuh, teks_terblanko)
    for cocok in _SQL_SINK_AWAL_RE.finditer(teks_utuh):
        awal = cocok.start()
        if teks_terblanko[awal] == " " and teks_utuh[awal] != " ":
            continue
        if not _argumen_sink_memakai_variabel_berbahaya(
            teks_utuh, cocok.end() - 1, peta, awal
        ):
            continue
        _tambah_temuan_di_offset(
            relative_path, relative_posix, lines, teks_utuh,
            rule, seen, temuan, awal,
        )
    return temuan


# Posisi argumen seleksi tiap sink SQL (issue #2223): rawQuery/
# execSQL argumen ke-0; query ke-2 (table, columns, selection);
# delete ke-1 (table, whereClause); update ke-2 (table, values,
# whereClause).
_SQL_SINK_ARG_SELEKSI = {
    "rawQuery": 0,
    "execSQL": 0,
    "query": 2,
    "delete": 1,
    "update": 2,
}

# Definisi `fun` Kotlin (issue #2223): modifier opsional
# (`private`/`suspend`/… — dilewati `\bfun\b` karena polanya
# mulai di kata `fun` itu sendiri), parameter tipe `<...>`
# opsional, receiver `Db.` opsional — grup 1 nama fungsi.
# `fun interface` tak cocok (tak ada `(` sesudah nama), begitu
# pula fungsi anonim (`fun(` langsung — tak ada nama).
_SQL_FUN_RE = re.compile(
    r"\bfun\b\s*(?:<[^>\n]*>\s*)?(?:[A-Za-z_$][\w$]*\s*\.\s*)?"
    r"([A-Za-z_$][\w$]*)\s*\("
)


def _nama_param_sql(mentah: str) -> str | None:
    """Nama parameter Kotlin [mentah] (satu fragmen daftar
    parameter): anotasi (`@A`, `@A(...)`, `@param:A`) dan modifier
    (`vararg`, `crossinline`, `noinline`) di depan dilewati, lalu
    pengenal pertama sebelum `:`/`=`/akhir adalah namanya.
    None bila tak terbaca (nama ber-backtick, destructuring —
    parameter itu tak bisa dilacak).
    """
    s = mentah.strip()
    while s.startswith("@"):
        # Lewati anotasi: sampai spasi di kedalaman kurung 0.
        dalam = 0
        j = 0
        while j < len(s):
            c = s[j]
            if c in "([":
                dalam += 1
            elif c in ")]":
                dalam -= 1
            elif dalam == 0 and c in " \t":
                break
            j += 1
        s = s[j:].strip()
        if not s:
            return None
    for kata in ("vararg", "crossinline", "noinline"):
        if s.startswith(kata) and len(s) > len(kata) and s[len(kata)] in " \t":
            s = s[len(kata):].strip()
            break
    cocok = _IDENT_RE.match(s)
    if cocok is None:
        return None
    return cocok.group(0)


def _badan_fungsi_sql(
    teks: str, tutup_param: int
) -> tuple[int, int, bool] | None:
    """(awal_badan, akhir_badan, ekspresi) badan fungsi yang
    daftar parameternya ditutup `)` di [tutup_param], atau None
    bila tak ada badan (abstract/interface) — (issue #2223).
    Sesudah `)` dilewati tipe kembali (`: Tipe`, klausa `where`)
    sampai `{` (badan blok — akhir sesudah `}` pasangannya) atau
    `=` (badan ekspresi — sampai `;`/akhir baris, atau baris
    berikut bila `=` di ujung baris). `{` di baris berikut
    diizinkan sekali (gaya Allman); `;`, deklarasi `fun`
    berikut, atau baris baru kedua berarti tak ada badan.
    """
    n = len(teks)
    batas = min(n, tutup_param + 201)
    i = tutup_param + 1
    dalam = 0
    baris_baru = 0
    while i < batas:
        c = teks[i]
        if c in "([":
            dalam += 1
        elif c in ")]":
            dalam = max(0, dalam - 1)
        elif dalam == 0:
            if c == "{":
                akhir = _akhir_kurung_kurawal(teks, i)
                if akhir is None:
                    return None
                return (i, akhir, False)
            if c == "=" and not teks.startswith("==", i):
                awal_eks = i + 1
                while awal_eks < n and teks[awal_eks] in " \t":
                    awal_eks += 1
                if awal_eks < n and teks[awal_eks] == "\n":
                    awal_eks += 1
                    while awal_eks < n and teks[awal_eks] in " \t":
                        awal_eks += 1
                akhir = teks.find(";", awal_eks, min(n, awal_eks + 500))
                akhir_baris = teks.find("\n", awal_eks)
                if akhir_baris < 0:
                    akhir_baris = n
                if akhir < 0 or akhir_baris < akhir:
                    akhir = akhir_baris
                return (awal_eks, akhir, True)
            if c == ";":
                return None
            if c == "\n":
                baris_baru += 1
                if baris_baru > 1:
                    return None
                j = i + 1
                while j < batas and teks[j] in " \t":
                    j += 1
                if teks.startswith("fun", j) and (
                    j + 3 >= n or not _karakter_ident(teks[j + 3])
                ):
                    return None
                if j < batas and teks[j] == "}":
                    return None
        i += 1
    return None


def _temuan_sql_param_fungsi(
    relative_path: Path,
    relative_posix: str,
    lines: list[str],
    teks_utuh: str,
    teks_terblanko: str,
    rule: Rule,
    seen: set[tuple[Path, int, str]],
) -> list[dict[str, object]]:
    """Temuan sql_injection_sink atas seleksi yang dioper lewat
    parameter fungsi (issue #2223, residu #2188).

    Tiap definisi `fun nama(...)` (Kotlin; receiver opsional)
    dinilai: parameter yang diteruskan sebagai argumen seleksi
    (posisi per _SQL_SINK_ARG_SELEKSI) ke panggilan sink di dalam
    badannya — sebagai pengenal telanjang (kurung pembungkus
    dilucuti) — adalah parameter tercemar. Di tiap situs panggil
    `nama(...)` (bukan kepala definisi, bukan `obj.nama(`, bukan
    `new`, bukan referensi `::nama`), argumen pada posisi
    parameter tercemar itu dinilai _argumen_sql_berbahaya; bila
    berbahaya, situs panggil dituduh di baris awalnya. Hanya
    aliran langsung (bukan via variabel lokal `val s = sel` —
    residu yang diakui); lintas-berkas dan pemanggilan metode
    (`obj.nama(`) tetap buta — backstop CodeQL. Dedupe lewat
    `seen` membuat bentuk yang sudah tertangkap lintasan lain
    tidak ganda; suppression mengikuti lintasan lain lewat
    _tambah_temuan_di_offset.
    """
    temuan: list[dict[str, object]] = []
    peta = _peta_sql_variabel(teks_utuh, teks_terblanko)
    tercemar: dict[str, list[int]] = {}
    kepala: dict[str, list[int]] = {}
    for cocok in _SQL_FUN_RE.finditer(teks_terblanko):
        nama = cocok.group(1)
        buka_param = cocok.end() - 1
        tutup_param = _akhir_kurung_biasa(teks_terblanko, buka_param)
        if tutup_param is None:
            continue
        badan = _badan_fungsi_sql(teks_terblanko, tutup_param)
        if badan is None:
            continue
        awal_badan, akhir_badan, _ekspresi = badan
        params = [
            _nama_param_sql(teks_terblanko[awal:akhir])
            for awal, akhir in _pisah_argumen_sql(
                teks_terblanko, buka_param + 1, tutup_param
            )
        ]
        indeks_tercemar: list[int] = []
        for sink in _SQL_SINK_AWAL_RE.finditer(
            teks_utuh, awal_badan, akhir_badan
        ):
            awal_sink = sink.start()
            if teks_terblanko[awal_sink] == " " and teks_utuh[awal_sink] != " ":
                continue
            cocok_nama = re.search(
                r"([A-Za-z_][A-Za-z0-9_]*)\s*\($", sink.group(0)
            )
            if cocok_nama is None:
                continue
            idx = _SQL_SINK_ARG_SELEKSI.get(cocok_nama.group(1))
            if idx is None:
                continue
            buka = sink.end() - 1
            tutup = _tutup_panggilan_sql(
                teks_utuh, buka, min(len(teks_utuh), buka + _SQL_PANGGILAN_BATAS)
            )
            if tutup is None:
                continue
            args = _pisah_argumen_sql(teks_utuh, buka + 1, tutup)
            if idx >= len(args):
                continue
            fragmen = _kupas_kurung_sql(
                teks_utuh[args[idx][0] : args[idx][1]]
            )
            cocok_arg = _IDENT_RE.fullmatch(fragmen)
            if cocok_arg is None:
                continue
            try:
                posisi = params.index(cocok_arg.group(0))
            except ValueError:
                continue
            if posisi not in indeks_tercemar:
                indeks_tercemar.append(posisi)
        if indeks_tercemar:
            sudah = tercemar.setdefault(nama, [])
            for idx in indeks_tercemar:
                if idx not in sudah:
                    sudah.append(idx)
            kepala.setdefault(nama, []).append(buka_param)
    if not tercemar:
        return temuan
    for nama, indeks_list in tercemar.items():
        for panggil in re.finditer(
            r"\b" + re.escape(nama) + r"\s*\(", teks_terblanko
        ):
            buka = panggil.end() - 1
            if buka in kepala.get(nama, []):
                continue  # kepala definisi itu sendiri
            sebelum = _pos_nonspasi_mundur(teks_terblanko, panggil.start() - 1)
            if sebelum >= 0 and teks_terblanko[sebelum] == ".":
                continue  # panggilan metode, bukan fungsi itu
            if (
                sebelum >= 1
                and teks_terblanko[sebelum] == ":"
                and teks_terblanko[sebelum - 1] == ":"
            ):
                continue  # referensi `::nama`, bukan pemanggilan
            if sebelum >= 0 and _karakter_ident(teks_terblanko[sebelum]):
                awal_kata = sebelum
                while awal_kata >= 0 and _karakter_ident(teks_terblanko[awal_kata]):
                    awal_kata -= 1
                if teks_terblanko[awal_kata + 1 : sebelum + 1] == "new":
                    continue  # konstruktor, bukan pemanggilan fungsi itu
            tutup = _tutup_panggilan_sql(
                teks_utuh, buka, min(len(teks_utuh), buka + _SQL_PANGGILAN_BATAS)
            )
            if tutup is None:
                continue
            args = _pisah_argumen_sql(teks_utuh, buka + 1, tutup)
            for idx in indeks_list:
                if idx >= len(args):
                    continue
                awal_arg, akhir_arg = args[idx]
                if _argumen_sql_berbahaya(teks_utuh, awal_arg, akhir_arg, peta):
                    _tambah_temuan_di_offset(
                        relative_path,
                        relative_posix,
                        lines,
                        teks_utuh,
                        rule,
                        seen,
                        temuan,
                        panggil.start(),
                    )
                    break
    return temuan


def _blanko_literal_python(teks: str) -> str:
    """Salinan [teks] dengan isi literal string Python dan komentar `#`
    diblanko jadi spasi (issue #2025, residu #1996; issue #2048).

    Dipakai menilai temuan shell_true: cabang `**` polanya menuduh
    `**` di dalam argumen string (mis. glob `"**/*.kt"`) karena
    lintasan per baris memindai baris mentah, sementara lintasan
    multi-baris memakai blank_literals. blank_literals sendiri tak
    cukup di sini: ia tak membblanko string kutip-tunggal Python
    (`'**'`) dan komentar `#`, jadi penilai ini memindai sendiri.
    String rangkap-tiga, escape `\\`, dan komentar `#` (sampai akhir
    baris saja, agar argumen panggilan terbungkus multi-baris tetap
    dinilai per baris) dikenali; apostrof tanpa penutup di baris yang
    sama (mis. `don't` di komentar) dibiarkan sebagai kode. Tanda
    kutip pembuka/penutup dipertahankan agar offset tetap 1:1.
    Newline dipertahankan (tak diblanko) dan string satu baris yang
    tak tertutup hanya diblanko sampai akhir barisnya — tanpa itu
    penilai ini tak aman dipakai atas teks utuh: string tak tertutup
    dulu memblanko sampai akhir teks (sisa berkas ikut buta) dan
    newline di dalam string rangkap-tiga tak tertutup ikut hilang
    sehingga nomor baris sesudahnya bergeser (issue #2048).
    Interpolasi f-string `{...}` adalah KODE, bukan isi string:
    isinya tidak diblanko (hanya literal bersarang di dalamnya yang
    ikut diblanko, rekursif), supaya `f"{subprocess.run(cmd,
    shell=True)}"` tetap menembak sementara `f"contoh
    subprocess.run(cmd, **opts)"` bersih (issue #2048). `{{`/`}}`
    adalah kurung literal dan tetap diblanko sebagai isi; string
    mentah (`r`) tak mengenal escape.
    """
    keluar = list(teks)
    n = len(teks)

    def blanko(i: int, j: int) -> None:
        for k in range(i, j):
            if keluar[k] != "\n":
                keluar[k] = " "

    def akhir_baris(i: int) -> int:
        akhir = teks.find("\n", i)
        return n if akhir < 0 else akhir

    def pindai_string(i: int) -> int:
        # i di pembuka string (" atau '); kembalikan posisi sesudah
        # penutup (atau akhir baris / akhir teks bila tak tertutup).
        # Prefiks dibaca mundur (f/fr/rf, r, b, u): hanya sah bila
        # bukan ekor nama lain (`xf"..."` bukan f-string).
        j = i - 1
        while j >= 0 and teks[j] in "rRbBfFuU":
            j -= 1
        awalan = teks[j + 1 : i].lower()
        sah_awalan = bool(awalan) and (
            j < 0
            or teks[j]
            not in "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789_."
        )
        f_string = sah_awalan and "f" in awalan
        mentah = sah_awalan and "r" in awalan
        kutip = teks[i]
        rangkap = teks.startswith(kutip * 3, i)
        lebar_buka = 3 if rangkap else 1
        segmen_awal = i + lebar_buka
        j = segmen_awal
        tutup = None
        while j < n:
            char = teks[j]
            if not mentah and char == "\\":
                j += 2
                continue
            if rangkap:
                if teks.startswith(kutip * 3, j):
                    tutup = j
                    break
                if f_string and char == "{" and not teks.startswith("{{", j):
                    blanko(segmen_awal, j)
                    j = pindai_interpolasi(j)
                    segmen_awal = j
                    continue
                j += 1
                continue
            if char == kutip:
                tutup = j
                break
            if char == "\n":
                break
            if f_string and char == "{" and not teks.startswith("{{", j):
                blanko(segmen_awal, j)
                j = pindai_interpolasi(j)
                segmen_awal = j
                continue
            j += 1
        if tutup is not None:
            blanko(segmen_awal, tutup)
            return tutup + lebar_buka
        if rangkap:
            blanko(segmen_awal, n)
            return n
        akhir = akhir_baris(segmen_awal)
        blanko(segmen_awal, akhir)
        return akhir

    def pindai_interpolasi(i: int) -> int:
        # i di '{' pembuka interpolasi f-string; kembalikan posisi
        # sesudah '}' penyeimbang. Isi adalah KODE: hanya literal
        # string/komentar di dalamnya yang diblanko (rekursif).
        # Kurung pembuka/penutup diblanko sebagai pembatas; `{`
        # bersarang (mis. di spesifikasi format) menaikkan kedalaman.
        blanko(i, i + 1)
        kedalaman = 1
        j = i + 1
        while j < n:
            char = teks[j]
            if char == "#":
                # Komentar di dalam interpolasi (sah sejak Python
                # 3.12): blanko sampai akhir baris, lalu lanjut
                # memindai interpolasi di baris berikut.
                akhir = akhir_baris(j)
                blanko(j, akhir)
                j = akhir
                continue
            if char == "\\":
                j += 2
                continue
            if char in "\"'":
                j = pindai_string(j)
                continue
            if char == "{":
                kedalaman += 1
                j += 1
                continue
            if char == "}":
                kedalaman -= 1
                if kedalaman == 0:
                    blanko(j, j + 1)
                    return j + 1
                j += 1
                continue
            j += 1
        return n

    i = 0
    while i < n:
        char = teks[i]
        if char == "#":
            akhir = akhir_baris(i)
            blanko(i, akhir)
            i = akhir
            continue
        if char in "\"'":
            i = pindai_string(i)
            continue
        i += 1
    return "".join(keluar)


def _cocok_shell_true_semu(teks_cocok: str) -> bool:
    """True bila temuan shell_true atas [teks_cocok] (span cocok pola
    per baris) hanya ditopang isi literal string/komentar (issue
    #2025, residu #1996): glob `"**/*.kt"` atau `"**"` sebagai
    argumen, `shell=` di dalam string, atau `**` di komentar `#` —
    bukan dict-unpacking dan bukan `shell=` yang asli.

    Hanya cabang subprocess (`shell=`/`**`) yang dinilai: span-nya
    diawali `subprocess.` — cabang lain (os.system, eval,
    ProcessBuilder, ...) pemicunya konstruksi kode dan tak disentuh.
    `shell=` bernilai truthy DI LUAR string tetap membenarkan temuan
    (mis. `run(["**"], shell=True)`), begitu pula unpack `**` yang
    asli — termasuk bila string glob mendahuluinya di baris yang sama.
    """
    if not teks_cocok.startswith("subprocess."):
        return False
    kosong = _blanko_literal_python(teks_cocok)
    if _SHELL_ARG_RE.search(kosong):
        return False
    return "**" not in kosong


def _callee_subprocess_terikat(
        teks_terblanko: str) -> list[tuple[str, bool]]:
    """Nama callee subprocess yang terikat lewat impor di berkas ini.

    Pola regex aturan shell_true menuntut awalan literal
    `subprocess.` sehingga dua gaya impor sah ini buta total
    (issue #2019): `from subprocess import run` (pemakaian
    telanjang `run(...)`) dan `import subprocess as sp`
    (`sp.run(...)`). Lintasan ini membaca ikatan impornya dulu —
    `from ... import nama [as alias]` (termasuk bentuk kurung
    multi-baris dan impor bintang) serta `import ... as alias` —
    lalu mengembalikan nama callee yang pemakaiannya wajib dinilai
    seperti `subprocess.<fungsi>`. Nama telanjang `run(` TANPA
    impor pengikat sengaja TIDAK dikembalikan: fungsi lain bernama
    `run` tak boleh tertuduh.
    """
    callee: set[tuple[str, bool]] = set()
    for cocok in re.finditer(
        r"(?m)^[ \t]*import\b[^\n]*?\bsubprocess\s+as\s+([A-Za-z_][A-Za-z0-9_]*)",
        teks_terblanko,
    ):
        alias = cocok.group(1)
        callee.update((alias + "." + fungsi, False)
                      for fungsi in _SHELL_FUNCS)
        callee.update((alias + "." + fungsi, True)
                      for fungsi in _SHELL_SELALU_FUNCS)
    for cocok in re.finditer(
        r"(?m)^[ \t]*from\s+subprocess\s+import\s+(?:\(([^)]*)\)|([^\n]*))",
        teks_terblanko,
    ):
        badan = cocok.group(1) if cocok.group(1) is not None else cocok.group(2)
        for bagian in badan.split(","):
            bagian = bagian.strip()
            if not bagian:
                continue
            ikat = re.fullmatch(
                r"(\*|[A-Za-z_][A-Za-z0-9_]*)(?:\s+as\s+([A-Za-z_][A-Za-z0-9_]*))?",
                bagian,
            )
            if ikat is None:
                continue
            if ikat.group(1) == "*":
                callee.update((f, False) for f in _SHELL_FUNCS)
                callee.update((f, True) for f in _SHELL_SELALU_FUNCS)
            elif ikat.group(1) in _SHELL_FUNCS:
                callee.add((ikat.group(2) or ikat.group(1), False))
            elif ikat.group(1) in _SHELL_SELALU_FUNCS:
                callee.add((ikat.group(2) or ikat.group(1), True))
    return sorted(callee)


def _temuan_shell_alias(
    relative_path: Path,
    relative_posix: str,
    lines: list[str],
    teks_terblanko: str,
    rule: Rule,
    seen: set[tuple[Path, int, str]],
) -> list[dict[str, object]]:
    r"""Temuan shell_true atas callee subprocess terikat impor.

    Untuk tiap callee dari _callee_subprocess_terikat, panggilan
    dicari di teks terblanko (isi string/komentar sudah jadi spasi,
    jadi kurung di dalam string tak mengacaukan penyeimbang), lalu
    argumennya dibaca sampai kurung tutup seimbang — bentuk
    terbungkus formatter ikut tertangkap, dan baris yang dilaporkan
    adalah baris awal panggilan. Argumen dinilai berbahaya bila
    memuat `shell=` bernilai truthy (fragmen yang sama dengan
    cabang `shell=` aturan shell_true: True, bilangan bukan-nol,
    string non-kosong, pengenal/rantai atribut kecuali False/None)
    atau dict-unpacking `**` (fail-closed seperti issue #1996:
    isi dict tak bisa dipastikan regex). `**` menuntut pengenal
    atau `{` sesudahnya agar `2 ** 3` (pangkat) tak tertuduh.
    Lookbehind `(?<![.\w])` menjaga pemanggilan metode
    (`obj.run(...)`) dan nama berawalan lain tak tertuduh, dan
    definisi `def run(...)` dikecualikan — yang dinilai hanya
    pemanggilan. Suppression dan dedupe mengikuti lintasan lain.
    """
    temuan: list[dict[str, object]] = []
    for callee, selalu_shell in _callee_subprocess_terikat(teks_terblanko):
        pola = re.compile(r"(?<![.\w])" + re.escape(callee) + r"\s*\(")
        for cocok in pola.finditer(teks_terblanko):
            buka = cocok.end() - 1  # posisi '(' pembuka panggilan
            kedalaman = 0
            tutup = None
            i = buka
            while i < len(teks_terblanko) and i - buka <= 2000:
                char = teks_terblanko[i]
                if char == "(":
                    kedalaman += 1
                elif char == ")":
                    kedalaman -= 1
                    if kedalaman == 0:
                        tutup = i
                        break
                i += 1
            if tutup is None:
                continue
            argumen = teks_terblanko[buka + 1 : tutup]
            # Residu #1996 (issue #2025): blank_literals tak membblanko
            # string kutip-tunggal Python (`'**x'`) dan komentar `#`,
            # jadi `**` di dalam keduanya ikut tertuduh di sini —
            # mis. `run(['**x'])` dan `run(cmd,  # **opts` yang
            # terbungkus ke baris berikut. Blanko dulu dengan penilai
            # yang sama seperti lintasan per baris; `shell=` truthy
            # dan unpack `**` yang asli tetap terlihat sesudahnya.
            argumen = _blanko_literal_python(argumen)
            if not selalu_shell and not _SHELL_UNPACK_RE.search(
                    argumen) and not _SHELL_ARG_RE.search(argumen):
                continue
            baris_ke = teks_terblanko.count("\n", 0, cocok.start()) + 1
            baris = lines[baris_ke - 1]
            kolom = cocok.start() - (teks_terblanko.rfind("\n", 0, cocok.start()) + 1)
            if baris[:kolom].rstrip().endswith("def"):
                continue
            kunci = (relative_path, baris_ke, rule.rule_id)
            if kunci in seen:
                continue
            if ignored_on_line(baris, rule.rule_id):
                _catat_suppressed(relative_posix, baris_ke, rule, "audit-ignore", baris)
                continue
            sebelumnya = lines[baris_ke - 2] if baris_ke > 1 else None
            penanda_next = _next_ignore_match(sebelumnya) if sebelumnya else None
            if penanda_next and rule.rule_id in (
                bagian.strip() for bagian in penanda_next.group(1).split(",")
            ):
                _catat_suppressed(relative_posix, baris_ke, rule, "audit-ignore-next", baris)
                continue
            if (rule.rule_id, relative_posix) in ACCEPTED_RISKS:
                _catat_suppressed(relative_posix, baris_ke, rule, "accepted-risk", baris)
                continue
            seen.add(kunci)
            kutipan = _excerpt_aman(baris, rule.rule_id)
            temuan.append(
                {
                    "path": relative_posix,
                    "line": baris_ke,
                    "column": kolom + 1,
                    "rule_id": rule.rule_id,
                    "severity": rule.severity,
                    "title": rule.title,
                    "excerpt": kutipan,
                }
            )
    return temuan


def _kutip_tunggal_pembuka_js(baris: str, i: int) -> bool:
    """True bila `'` di [i] membuka literal string JS (issue #2244).

    Apostrof di tengah kata (`don't`, `it's`) BUKAN pembuka — yang
    mendahuluinya huruf/pengenal. Pembuka dikenali dari karakter
    non-spasi sebelumnya: operator/pembuka (`= ( , : [ { ;` dan
    kawan-kawan) atau kata kunci yang nilainya string (`return`,
    `case`, `typeof`, ...). Garis miring `/` sengaja TIDAK masuk
    daftar: `'` pertama di dalam literal regex (`/'/`) akan salah
    dikira pembuka dan menyembunyikan `eval(` asli sesudahnya —
    sedangkan pembagian dengan literal string (`x / '2'`) jauh
    lebih langka daripada regex berisi kutip.
    """
    j = i - 1
    while j >= 0 and baris[j] in " \t":
        j -= 1
    if j < 0:
        return True
    sebelum = baris[j]
    if sebelum in "=(:,[{;!&|?<>+-*%~^":
        return True
    if sebelum.isalnum() or sebelum in "_$":
        k = j
        while k >= 0 and (baris[k].isalnum() or baris[k] in "_$"):
            k -= 1
        return baris[k + 1 : j + 1] in (
            "return",
            "case",
            "typeof",
            "in",
            "of",
            "new",
            "delete",
            "void",
            "await",
            "yield",
            "throw",
        )
    return False


def _dalam_string_kutip_tunggal_js(baris: str, posisi: int) -> bool:
    """True bila [posisi] di [baris] berada di dalam literal string
    kutip-tunggal JavaScript (issue #2244).

    blank_literals hanya mengakui `'` sebagai literal char (maks 8
    karakter, Kotlin/Java) sehingga isi string kutip-tunggal JS —
    mis. `'eval(userInput)'` — tetap terlihat oleh pemindai. Penilai
    ini menutup celah itu khusus untuk js_dynamic_exec TANPA mengubah
    blank_literals: isinya masih dibutuhkan apa adanya oleh
    _temuan_dyn_alias (isi `'Function'`/`'alert(1)'` di teks
    terblanko — lihat _rhs_string_literal). String kutip-ganda dan
    komentar baris dilacak juga di sini supaya `'` di dalamnya
    (mis. `"don't"`, `// don't`) tak salah dianggap pembuka; template
    literal backtick dilacak termasuk interpolasi `${...}`-nya yang
    adalah kode. Komentar blok tak dilacak per baris — sudah diblanko
    di baris terblanko, yang diperiksa pemanggil lebih dulu.
    """
    # Bingkai [jenis, kedalaman_kurung, dari_interpolasi]: "kode",
    # "tunggal", "ganda", "template". Bingkai kode dari interpolasi
    # menutup saat kurung kurawalnya seimbang kembali.
    bingkai: list[list[object]] = [["kode", 0, False]]
    i = 0
    n = len(baris)
    while i < posisi and i < n:
        jenis = bingkai[-1][0]
        char = baris[i]
        if jenis == "tunggal":
            if char == "\\":
                i += 2
                continue
            if char == "'":
                bingkai.pop()
            i += 1
            continue
        if jenis == "ganda":
            if char == "\\":
                i += 2
                continue
            if char == '"':
                bingkai.pop()
            i += 1
            continue
        if jenis == "template":
            if char == "\\":
                i += 2
                continue
            if char == "`":
                bingkai.pop()
                i += 1
                continue
            if char == "$" and i + 1 < n and baris[i + 1] == "{":
                bingkai.append(["kode", 1, True])
                i += 2
                continue
            i += 1
            continue
        # Jenis "kode".
        if baris.startswith("//", i):
            return True
        if char == '"':
            bingkai.append(["ganda", 0, False])
            i += 1
            continue
        if char == "`":
            bingkai.append(["template", 0, False])
            i += 1
            continue
        if char == "'":
            if _kutip_tunggal_pembuka_js(baris, i):
                bingkai.append(["tunggal", 0, False])
            i += 1
            continue
        if char == "{":
            bingkai[-1][1] = int(bingkai[-1][1]) + 1
            i += 1
            continue
        if char == "}":
            atas = bingkai[-1]
            if atas[2] and int(atas[1]) <= 1:
                bingkai.pop()
            elif int(atas[1]) > 0:
                atas[1] = int(atas[1]) - 1
            i += 1
            continue
        i += 1
    return bingkai[-1][0] == "tunggal"


# --- Lintasan unsafe_blank_window (issue #2316) ---
# Pola regex aturan hanya kenal ejaan persis `window.open(` dengan
# rentang argumen <=2000 dan substring noopener: penerima tetangga
# (globalThis/self/bare open), bracket, spasi/komentar di tengah,
# escape unicode pada pengenal, dan padding >2000 lolos; sebaliknya
# 'xnoopenerx'/'noopener=false' terbaca aman dan fitur template/
# gabungan literal yang sah tertuduh. Lintasan ini mengurai
# panggilan sungguhan: penerima + ejaan tetangga dikenali, argumen
# diurai sadar string/template/komentar/kurung tanpa cap panjang,
# dan argumen fitur dinilai per token eksak.
_SPASI_KOMENTAR_JS = r"(?:\s|/\*.*?\*/|//[^\n]*(?:\n|$))*"


def _pola_ident_js(nama: str) -> str:
    """Pola pengenal JS [nama] yang mengakui escape \\uXXXX/\\u{...}
    pada tiap hurufnya (pengenal sah JS boleh memuat escape)."""
    bagian = []
    for huruf in nama:
        kode = ord(huruf)
        bagian.append(
            rf"(?:{re.escape(huruf)}|\\u{kode:04x}|\\u{kode:04X}"
            rf"|\\u\{{0*{kode:x}\}}|\\u\{{0*{kode:X}\}})"
        )
    return "".join(bagian)


def _lewati_spasi_komentar_js(teks: str, i: int) -> int:
    n = len(teks)
    while i < n:
        if teks[i].isspace():
            i += 1
        elif teks.startswith("/*", i):
            j = teks.find("*/", i + 2)
            i = n if j < 0 else j + 2
        elif teks.startswith("//", i):
            j = teks.find("\n", i)
            i = n if j < 0 else j
        else:
            break
    return i


def _akhir_literal_js(teks: str, i: int, _kedalaman: int = 0) -> int:
    """Offset sesudah literal string/template yang mulai di [i]."""
    if _kedalaman > 60:
        return len(teks)
    kutip = teks[i]
    n = len(teks)
    i += 1
    while i < n:
        char = teks[i]
        if char == "\\":
            i += 2
            continue
        if kutip == "`" and teks.startswith("${", i):
            i = _akhir_kurung_js(teks, i + 1, _kedalaman + 1)
            continue
        if char == kutip:
            return i + 1
        if char == "\n" and kutip != "`":
            return i
        i += 1
    return i


def _akhir_kurung_js(teks: str, i: int, _kedalaman: int = 0) -> int:
    """Offset sesudah kurung tutup penyeimbang kurung buka di [i]
    (sadar string/template/komentar); len(teks) bila tak tertutup."""
    if _kedalaman > 60:
        return len(teks)
    pasangan = {"(": ")", "[": "]", "{": "}"}
    tumpuk = [pasangan[teks[i]]]
    n = len(teks)
    i += 1
    while i < n and tumpuk:
        if teks.startswith("/*", i) or teks.startswith("//", i):
            i = _lewati_spasi_komentar_js(teks, i)
            continue
        char = teks[i]
        if char in "\"'`":
            i = _akhir_literal_js(teks, i, _kedalaman + 1)
            continue
        if char in pasangan:
            tumpuk.append(pasangan[char])
        elif char == tumpuk[-1]:
            tumpuk.pop()
        i += 1
    return i


def _urai_argumen_js(teks: str, i: int) -> tuple[list[str], int]:
    """Argumen panggilan yang '(' -nya tepat sebelum [i]: daftar
    teks argumen tingkat-atas + offset sesudah ')' penutup."""
    argumen: list[str] = []
    awal = i
    n = len(teks)
    while i < n:
        if teks.startswith("/*", i) or teks.startswith("//", i):
            i = _lewati_spasi_komentar_js(teks, i)
            continue
        char = teks[i]
        if char in "\"'`":
            i = _akhir_literal_js(teks, i)
            continue
        if char in "([{":
            i = _akhir_kurung_js(teks, i)
            continue
        if char == ",":
            argumen.append(teks[awal:i])
            i += 1
            awal = i
            continue
        if char == ")":
            argumen.append(teks[awal:i])
            return argumen, i + 1
        i += 1
    argumen.append(teks[awal:i])
    return argumen, i


def _nilai_literal_js(arg: str) -> str | None:
    """Nilai string [arg] bila ia literal/gabungan literal `+`
    (termasuk template tanpa interpolasi dan kurung pembungkus);
    None bila ada bagian non-literal."""
    arg = arg.strip()
    while arg.startswith("(") and _akhir_kurung_js(arg, 0) == len(arg):
        arg = arg[1:-1].strip()
    bagian: list[str] = []
    i = 0
    n = len(arg)
    while True:
        i = _lewati_spasi_komentar_js(arg, i)
        if i >= n or arg[i] not in "\"'`":
            return None
        akhir = _akhir_literal_js(arg, i)
        isi = arg[i + 1:akhir - 1] if akhir > i + 1 else ""
        if arg[i] == "`" and "${" in isi:
            return None
        isi = re.sub(r"\\u\{([0-9a-fA-F]+)\}",
                     lambda m: chr(int(m.group(1), 16)), isi)
        isi = re.sub(r"\\u([0-9a-fA-F]{4})",
                     lambda m: chr(int(m.group(1), 16)), isi)
        isi = re.sub(r"\\x([0-9a-fA-F]{2})",
                     lambda m: chr(int(m.group(1), 16)), isi)
        isi = re.sub(r"\\(.)", r"\1", isi, flags=re.S)
        bagian.append(isi)
        i = _lewati_spasi_komentar_js(arg, akhir)
        if i >= n:
            return "".join(bagian)
        if arg[i] != "+":
            return None
        i += 1


def _fitur_noopener_aman(arg: str) -> bool:
    """Argumen fitur window.open aman hanya bila token eksak
    noopener/noreferrer hadir bernilai bukan false/no/0/off —
    substring ('xnoopenerx') dan 'noopener=false' tak mengisolasi
    opener di browser. Fitur non-literal tak terbukti aman."""
    nilai = _nilai_literal_js(arg)
    if nilai is None:
        return False
    for token in re.split(r"[,\s]+", nilai.strip()):
        nama, _, isi = token.partition("=")
        if nama.lower() in ("noopener", "noreferrer") and \
                isi.lower() not in ("false", "no", "0", "off"):
            return True
    return False


_PENERIMA_OPEN_JS = ("window", "globalThis", "self", "top", "parent", "frames")


def _panggilan_window_open(teks: str) -> list[tuple[int, bool]]:
    """Semua panggilan window.open (termasuk ejaan/penerima
    tetangga + alias satu lompatan) sebagai (offset awal, aman)."""
    penerima = "|".join(_pola_ident_js(n) for n in _PENERIMA_OPEN_JS)
    buka = _pola_ident_js("open")
    s = _SPASI_KOMENTAR_JS
    pola_panggilan = re.compile(
        rf"(?<![\w$.])(?:(?P<penerima>{penerima}){s}(?:\?\.|\.){s}{buka}"
        rf"|(?P<penerima2>{penerima}){s}\[(?P<kunci>[^\]]*)\]"
        rf"|(?P<telanjang>{buka}))(?![\w$]){s}(?:\?\.)?{s}\(",
        re.S,
    )
    # Alias satu lompatan: const w = window; w.open(...) dan
    # const o = window.open; o(...).
    alias_penerima = set()
    for cocok in re.finditer(
            rf"(?<![\w$.])([A-Za-z_$][\w$]*){s}=(?![=>]){s}"
            rf"(?:{penerima})(?![\w$]){s}(?:;|,|\)|\n|$)", teks, re.S):
        alias_penerima.add(cocok.group(1))
    alias_fungsi = set()
    for cocok in re.finditer(
            rf"(?<![\w$.])([A-Za-z_$][\w$]*){s}=(?![=>]){s}"
            rf"(?:{penerima}){s}(?:\.|\?\.){s}{buka}(?![\w$])", teks, re.S):
        alias_fungsi.add(cocok.group(1))
    hasil: list[tuple[int, bool]] = []
    awal_terlihat: set[int] = set()

    def catat(awal: int, sesudah_kurung: int) -> None:
        if awal in awal_terlihat:
            return
        awal_terlihat.add(awal)
        argumen, _ = _urai_argumen_js(teks, sesudah_kurung)
        aman = len(argumen) >= 3 and _fitur_noopener_aman(argumen[2])
        hasil.append((awal, aman))

    for cocok in pola_panggilan.finditer(teks):
        if cocok.group("kunci") is not None and \
                _nilai_literal_js(cocok.group("kunci")) != "open":
            continue
        if cocok.group("telanjang") is not None:
            # Deklarasi `function open(` bukan panggilan.
            sebelum = teks[max(0, cocok.start() - 20):cocok.start()]
            if re.search(r"\bfunction\s*\*?\s*$", sebelum):
                continue
            # Definisi metode kelas/objek `open(m, u) { ... }`
            # (mis. FakeXHR.open di smoke test) bukan panggilan
            # window.open: awalan baris hanya indentasi/modifier
            # dan sesudah kurung argumen langsung badan `{`.
            awal_baris = teks.rfind("\n", 0, cocok.start()) + 1
            awalan = teks[awal_baris:cocok.start()]
            if re.fullmatch(
                    r"(?:\s*|.*[{,]\s*)(?:(?:async|static|get|set)\s+)*\*?\s*",
                    awalan):
                _, sesudah = _urai_argumen_js(teks, cocok.end())
                j = _lewati_spasi_komentar_js(teks, sesudah)
                if j < len(teks) and teks[j] == "{":
                    continue
        catat(cocok.start(), cocok.end())
    for nama in alias_penerima:
        pola = re.compile(
            rf"(?<![\w$.]){re.escape(nama)}(?![\w$]){s}(?:\?\.|\.){s}"
            rf"{buka}(?![\w$]){s}(?:\?\.)?{s}\(", re.S)
        for cocok in pola.finditer(teks):
            catat(cocok.start(), cocok.end())
        pola_kurung = re.compile(
            rf"(?<![\w$.]){re.escape(nama)}(?![\w$]){s}\[([^\]]*)\]"
            rf"{s}(?:\?\.)?{s}\(", re.S)
        for cocok in pola_kurung.finditer(teks):
            if _nilai_literal_js(cocok.group(1)) == "open":
                catat(cocok.start(), cocok.end())
    for nama in alias_fungsi:
        pola = re.compile(
            rf"(?<![\w$.]){re.escape(nama)}(?![\w$]){s}(?:\?\.)?{s}\(",
            re.S)
        for cocok in pola.finditer(teks):
            catat(cocok.start(), cocok.end())
    return hasil



# --- Aturan XML (issue #2318) ---
# Pola regex backup_enabled/cleartext_base_config hanya kenal
# kutip ganda sebaris: kutip tunggal, entity numerik
# (&#116;rue), dan newline di sekitar '=' lolos, sedangkan teks
# pola di komentar XML/CDATA tertuduh. Lintasan ini memblanko
# komentar + CDATA (offset 1:1), lalu mengurai atribut dengan
# nilai yang di-decode entity-nya; usesCleartextTraffic yang
# dulu tak punya aturan ikut dinilai di sini.
_ATRIBUT_XML_2318 = (
    ("android:allowBackup", "backup_enabled"),
    ("cleartextTrafficPermitted", "cleartext_base_config"),
    ("android:usesCleartextTraffic", "uses_cleartext_traffic"),
)


def _blanko_xml_komentar_cdata(teks: str) -> str:
    """Salinan [teks] dengan isi komentar XML dan CDATA jadi
    spasi (newline dipertahankan, offset 1:1)."""
    keluar = list(teks)
    for pola in (r"<!--.*?-->", r"<!\[CDATA\[.*?\]\]>"):
        for cocok in re.finditer(pola, teks, re.S):
            for i in range(cocok.start(), cocok.end()):
                if keluar[i] != "\n":
                    keluar[i] = " "
    return "".join(keluar)


def _temuan_xml_2318(
    relative_path: Path,
    relative_posix: str,
    lines: list[str],
    teks_utuh: str,
    teks_xml_bersih: str,
    rules_by_id: dict[str, Rule],
    seen: set[tuple[Path, int, str]],
) -> list[dict[str, object]]:
    import html as _html

    temuan: list[dict[str, object]] = []
    for atribut, rule_id in _ATRIBUT_XML_2318:
        rule = rules_by_id.get(rule_id)
        if rule is None:
            continue
        pola = re.compile(
            re.escape(atribut) + r"\s*=\s*([\"'])(.*?)\1", re.S)
        for cocok in pola.finditer(teks_xml_bersih):
            nilai = _html.unescape(cocok.group(2)).strip().lower()
            if nilai != "true":
                continue
            _tambah_temuan_di_offset(
                relative_path, relative_posix, lines, teks_utuh,
                rule, seen, temuan, cocok.start(),
            )
    return temuan


def _jinakkan_template_bersarang(teks: str) -> str:
    """Blanko token template bersarang beruntun di atas 4 tingkat
    (issue #2320): pola multi-baris dom_xss_source meledak
    eksponensial pada `` `${`${...` `` belasan tingkat (15 tingkat
    4,75 dtk, 20+ menggantung). Run pembuka `` `${ `` / penutup
    `` }` `` yang beruntun tanpa kode lain di antaranya diblanko
    sesudah tingkat ke-4 (offset 1:1); temuan di tingkat wajar
    dan lintasan per baris/alias tak berubah."""
    keluar = list(teks)
    # Run pembuka: (`${` | `${"` | `${'`) beruntun.
    for cocok in re.finditer(r"(?:\$\{[`\"']?){5,}", teks):
        awal = cocok.start()
        # Pertahankan 4 token pertama run.
        pos = awal
        for _ in range(4):
            token = re.match(r"\$\{[`\"']?", teks[pos:])
            if not token:
                break
            pos += token.end()
        for i in range(pos, cocok.end()):
            if keluar[i] != "\n":
                keluar[i] = " "
    # Run penutup: (`}` | `}"` | `}'`) beruntun.
    teks2 = "".join(keluar)
    for cocok in re.finditer(r"(?:[`\"']\}|\}[`\"']?){5,}", teks2):
        pos = cocok.start()
        for _ in range(4):
            token = re.match(r"[`\"']\}|\}[`\"']?", teks2[pos:])
            if not token:
                break
            pos += token.end()
        for i in range(pos, cocok.end()):
            if keluar[i] != "\n":
                keluar[i] = " "
    return "".join(keluar)


# --- Alias satu lompatan (issue #2321) ---
# sensitive_log/external_path_sink/webview hanya menilai sink
# langsung: nilai berbahaya yang mampir satu variabel dulu
# (val t = token; Log.d(TAG, t)) lolos. Begitu pula ejaan
# tetangga js_dynamic_exec (bracket gabungan, escape unicode),
# refleksi addJavascriptInterface, dan MODE_WORLD_* numerik.
_SENSITIF_2321 = re.compile(
    r"(?:token|pin|password|passwd|secret|credential|session|auth"
    r"|api[-_]?key|access[-_]?key)"
    r"(?![-_]?(?:counts?|sizes?|lengths?)(?![A-Za-z]))"
    r"(?=(?-i:[A-Z0-9_=])|(?-i:s(?![A-Za-z]))|[^A-Za-z0-9_]|$)",
    re.I,
)
_SUMBER_PATH_2321 = re.compile(
    r"(?:parms\[|getParameter|getQueryParameter|queryParameter"
    r"|request\.|session\.|intent\.|getStringExtra|getExtra)")
_BENAR_2321 = re.compile(
    r"^\s*(?:true|Boolean\.TRUE|1\s*==\s*1|!false|!!true)\s*$")


def _temuan_alias_2321(
    relative_path: Path,
    relative_posix: str,
    lines: list[str],
    teks_utuh: str,
    teks_terblanko: str,
    language: str,
    rules_by_id: dict[str, Rule],
    seen: set[tuple[Path, int, str]],
) -> list[dict[str, object]]:
    temuan: list[dict[str, object]] = []

    def di_kode(awal: int) -> bool:
        if teks_terblanko[awal] == " " and teks_utuh[awal] != " ":
            return False
        if language in ("javascript", "html"):
            baris = teks_utuh.count("\n", 0, awal)
            kolom = awal - (teks_utuh.rfind("\n", 0, awal) + 1)
            if _dalam_string_kutip_tunggal_js(lines[baris], kolom):
                return False
        return True

    def catat(rule_id: str, awal: int) -> None:
        rule = rules_by_id.get(rule_id)
        if rule is not None and di_kode(awal):
            _tambah_temuan_di_offset(
                relative_path, relative_posix, lines, teks_utuh,
                rule, seen, temuan, awal,
            )

    # Penugasan satu lompatan: nama -> [(offset, expr)].
    penugasan: dict[str, list[tuple[int, str]]] = {}
    for cocok in re.finditer(
            r"(?<![\w$.])(?:val|var|let|const)?\s*([A-Za-z_$][\w$]*)"
            r"(?:\s*:\s*[\w<>?,.\[\] ]+)?\s*=(?![=>])\s*([^;\n]+)",
            teks_utuh):
        if di_kode(cocok.start()):
            penugasan.setdefault(cocok.group(1), []).append(
                (cocok.start(), cocok.group(2).strip()))

    def expr_sebelum(nama: str, sebelum: int) -> str | None:
        hasil = None
        for offset, expr in penugasan.get(nama, []):
            if offset < sebelum:
                hasil = expr
        return hasil

    if language in ("kotlin", "java"):
        # sensitive_log lewat alias.
        for cocok in re.finditer(
                r"\b(?:Log\.(?:[vdiew]|wtf|println)"
                r"|System\.(?:out|err)\.print(?:ln)?"
                r"|(?<![.\w])print(?:ln)?)\s*\(([^;\n]*)\)", teks_utuh):
            for nama in re.findall(r"[A-Za-z_$][\w$]*", cocok.group(1)):
                expr = expr_sebelum(nama, cocok.start())
                if expr and _SENSITIF_2321.search(expr):
                    catat("sensitive_log", cocok.start())
                    break
        # external_path_sink lewat alias.
        for cocok in re.finditer(
                r"\b(?:FileInputStream|FileOutputStream|RandomAccessFile"
                r"|FileReader|FileWriter|File|Paths\.get|Path\.of"
                r"|Files\.(?:readAllBytes|readString|readAllLines"
                r"|newInputStream|newOutputStream|write|copy|delete"
                r"|deleteIfExists))\s*\(\s*([A-Za-z_$][\w$]*)\s*[,)]",
                teks_utuh):
            expr = expr_sebelum(cocok.group(1), cocok.start())
            if expr and _SUMBER_PATH_2321.search(expr):
                catat("external_path_sink", cocok.start())
        # webview lewat variabel / Boolean.TRUE / ekspresi benar.
        for cocok in re.finditer(
                r"\b(javaScriptEnabled|allowUniversalAccessFromFileURLs"
                r"|allowFileAccessFromFileURLs|allowFileAccess)"
                r"\s*=\s*([^;\n]+)", teks_utuh):
            nilai = cocok.group(2).strip()
            rule_id = ("webview_javascript_enabled"
                       if cocok.group(1) == "javaScriptEnabled"
                       else "webview_file_access")
            if _BENAR_2321.match(nilai):
                catat(rule_id, cocok.start())
            elif re.fullmatch(r"[A-Za-z_$][\w$]*", nilai):
                expr = expr_sebelum(nilai, cocok.start())
                if expr and _BENAR_2321.match(expr):
                    catat(rule_id, cocok.start())
        for cocok in re.finditer(
                r"\b(setJavaScriptEnabled|setAllowUniversalAccessFromFileURLs"
                r"|setAllowFileAccessFromFileURLs|setAllowFileAccess)"
                r"\s*\(\s*([^()]+)\)", teks_utuh):
            nilai = cocok.group(2).strip()
            rule_id = ("webview_javascript_enabled"
                       if cocok.group(1) == "setJavaScriptEnabled"
                       else "webview_file_access")
            if _BENAR_2321.match(nilai):
                catat(rule_id, cocok.start())
            elif re.fullmatch(r"[A-Za-z_$][\w$]*", nilai):
                expr = expr_sebelum(nilai, cocok.start())
                if expr and _BENAR_2321.match(expr):
                    catat(rule_id, cocok.start())
        # Refleksi addJavascriptInterface.
        for cocok in re.finditer(
                r"\b(?:getMethod|getDeclaredMethod)\s*\(\s*([^,\)]+)",
                teks_utuh):
            nilai = _nilai_literal_js(cocok.group(1).strip())
            if nilai == "addJavascriptInterface":
                catat("webview_js_bridge", cocok.start())
        # MODE_WORLD_* numerik (1=READABLE, 2=WRITEABLE).
        for cocok in re.finditer(
                r"\b(?:openFileOutput|openFileInput|getSharedPreferences"
                r"|getDir)\s*\([^;\n]*,\s*([123])\s*\)", teks_utuh):
            catat("world_readable_file", cocok.start())
    if language in ("javascript", "html"):
        # Bracket gabungan: window['ev' + 'al'](...) / [`ev${'al'}`].
        for cocok in re.finditer(
                r"\b(?:window|globalThis|self|global)\s*\[\s*([^\]]+)\]"
                r"\s*(?:\?\.)?\s*\(", teks_utuh):
            kunci = cocok.group(1).strip()
            nilai = _nilai_literal_js(kunci)
            if nilai is None and kunci.startswith("`"):
                diganti = re.sub(
                    r"\$\{\s*(['\"])((?:\\.|(?!\1).)*)\1\s*\}",
                    r"\2", kunci[1:-1])
                nilai = diganti if "${" not in diganti else None
            if nilai in ("eval", "Function"):
                catat("js_dynamic_exec", cocok.start())
        # Escape unicode pada pengenal eval/Function.
        for nama in ("eval", "Function"):
            pola = re.compile(
                r"(?<![\w$.])" + _pola_ident_js(nama) + r"(?![\w$])\s*\(")
            for cocok in pola.finditer(teks_utuh):
                if "\\" in cocok.group(0):
                    catat("js_dynamic_exec", cocok.start())
    return temuan

def scan_text(
    relative_path: Path,
    lines: list[str],
    rules: Iterable[Rule] = RULES,
) -> list[dict[str, object]]:
    language = language_for(relative_path) or "text"
    relative_posix = relative_path.as_posix()
    if rules is RULES:
        compiled = [
            (rule, pattern)
            for rule, pattern, _long in _compiled_for(language)
            if not any(relative_posix.startswith(prefix) for prefix in rule.excluded_paths)
        ]
    else:
        compiled = [
            (rule, re.compile(rule.pattern, rule.flags))
            for rule in rules
            if (language in rule.languages or "text" in rule.languages)
            and not any(relative_posix.startswith(prefix) for prefix in rule.excluded_paths)
        ]
    findings: list[dict[str, object]] = []
    seen: set[tuple[Path, int, str]] = set()

    # Teks terblanko (issue #2048, sisa residu #1996): salinan teks
    # utuh dengan isi literal string/komentar jadi spasi, offset
    # tetap 1:1. Dipakai lintasan per baris untuk aturan shell_true
    # di bawah dan lintasan multi-baris sesudahnya. Penilai Python
    # dipakai untuk berkas .py — ia mengenal string kutip-tunggal
    # dan komentar `#` yang tak dikenal blank_literals, serta
    # interpolasi f-string `{...}` yang adalah kode; blank_literals
    # dipakai untuk Kotlin/Java. Tanpa ini, baris yang seluruhnya
    # literal string (contoh kode di dalam string/docstring) tetap
    # tertuduh karena pola dicocokkan pada teks mentah.
    teks_utuh = "\n".join(lines)
    if language == "python":
        teks_terblanko = _blanko_literal_python(teks_utuh)
    else:
        teks_terblanko = blank_literals(teks_utuh, language)
    baris_terblanko = teks_terblanko.split("\n") if lines else []
    # Panggilan window.open terurai (issue #2316): awal panggilan
    # yang terbukti aman menekan FP regex (fitur template/gabungan),
    # yang tak aman ditambah lintasan sesudah loop utama.
    panggilan_open = (
        _panggilan_window_open(teks_utuh)
        if language in ("javascript", "html") else []
    )
    open_aman = {awal for awal, aman in panggilan_open if aman}
    teks_xml_bersih = (
        _blanko_xml_komentar_cdata(teks_utuh) if language == "xml" else ""
    )
    offset_baris = []
    _pos = 0
    for _baris in lines:
        offset_baris.append(_pos)
        _pos += len(_baris) + 1

    for index, line in enumerate(lines):
        previous = lines[index - 1] if index else None
        # Konvensi umum (seperti eslint-disable-next-line): marker
        # audit-ignore-next di baris SEBELUM menekan temuan baris ini.
        # Semantik lama terbalik (marker di baris SESUDAH yang menekan),
        # jebakan laten yang membingungkan — diperbaiki di issue #150.
        prev_next_ignore = _next_ignore_match(previous) if previous else None
        for rule, pattern in compiled:
            # Penjaga blanko umum (issue #2319): cocok yang berawal
            # di dalam string/komentar bukan kode — dulu hanya
            # sebagian aturan yang dijaga sehingga window.open /
            # trust-all / webview / GlobalScope / !! / TODO di
            # string/komentar ikut tertuduh. Cocok pertama yang
            # berawal di KODE yang dinilai (cocok semu di string
            # tak menutupi cocok nyata sesudahnya di baris sama).
            # Pengecualian: aturan secret (secret di komentar
            # memang temuan) dan maintenance_marker di komentar
            # (penanda memang hidup di komentar; di string ia FP).
            match = None
            for _calon in pattern.finditer(line):
                _awal = _calon.start()
                _di_blanko = (
                    _awal < len(baris_terblanko[index])
                    and baris_terblanko[index][_awal] == " "
                    and line[_awal] != " "
                ) or (
                    language in ("javascript", "html")
                    and _dalam_string_kutip_tunggal_js(line, _awal)
                )
                if _di_blanko and not rule.rule_id.startswith("secret_"):
                    if rule.rule_id == "maintenance_marker" and re.search(
                            r"(//|/\*|#)", line[:_calon.end()]):
                        pass
                    else:
                        continue
                if rule.rule_id == "unsafe_blank_window" and \
                        offset_baris[index] + _awal in open_aman:
                    continue
                if language == "xml" and rule.rule_id in (
                        "backup_enabled", "cleartext_base_config",
                        "uses_cleartext_traffic"):
                    _off = offset_baris[index] + _awal
                    if teks_xml_bersih[_off] == " " and teks_utuh[_off] != " ":
                        continue
                match = _calon
                break
            if not match:
                continue
            if rule.rule_id == "unsafe_blank_window" and \
                    offset_baris[index] + match.start() in open_aman:
                continue
            if language == "xml" and rule.rule_id in (
                    "backup_enabled", "cleartext_base_config",
                    "uses_cleartext_traffic"):
                _off = offset_baris[index] + match.start()
                if teks_xml_bersih[_off] == " " and teks_utuh[_off] != " ":
                    continue
            # Interpolasi konstanta di sink SQL (issue #2120):
            # `r.query(uri, null, "${MediaStore.MediaColumns.X}
            # = ?", ...)` sebaris dulu menembak lewat cabang `${`
            # padahal yang diinterpolasi hanya nama kolom framework
            # (konstanta, bukan input) — bentuk hidup yang sama
            # dengan ketiga situs terbungkus di app code. Temuan
            # yang HANYA ditopang interpolasi konstanta dilepas di
            # sini: pola dicocokkan ulang atas salinan baris yang
            # interpolasi konstantanya diblanko — bila masih
            # cocok, temuan ditopang pemicu bukan-konstan dan tetap
            # sah. Blanko harus atas SELURUH baris, bukan atas
            # grup cocok: grup itu terpotong tepat di pemicu
            # (`${` saja / `$MediaStore` saja) sehingga penilai
            # konstanta tak melihat rantai lengkapnya.
            if rule.rule_id == "sql_injection_sink" and pattern.search(
                _tanpa_interpolasi_konstan_sql(line)
            ) is None:
                continue
            if rule.skip_in_strings and _in_string(line, match.start()):
                continue
            # Sisa residu #1996 (issue #2048): baris yang seluruhnya
            # literal string — span cocok berawal di dalam string
            # sehingga _cocok_shell_true_semu di bawah tak melihat
            # pembukanya (contoh: `x = "subprocess.run(cmd,
            # **opts)"`, `'''subprocess.run(cmd, **opts)'''`, isi
            # docstring, dan `val s = "eval(userInput)"`). Dipakai
            # cocok pertama yang berawal di KODE: posisi berawal di
            # string/komentar bila baris terblanko berisi spasi di
            # sana sementara baris asli bukan spasi — cocok di
            # dalam string dilewati, panggilan asli sesudah string
            # di baris yang sama tetap dipakai. (Cocok ulang atas
            # baris terblanko saja TIDAK cukup: cabang ProcessBuilder
            # justru menuntut isi string literal `"sh"`/`"bash"` —
            # blanking menghapus pemicunya dan membutakan deteksi
            # itu; di sini yang diperiksa hanya awal cocoknya.)
            if rule.rule_id == "shell_true":
                cocok_kode = None
                baris_kode = baris_terblanko[index]
                for calon in pattern.finditer(line):
                    awal = calon.start()
                    if baris_kode[awal] == " " and line[awal] != " ":
                        continue
                    cocok_kode = calon
                    break
                if cocok_kode is None:
                    continue
                match = cocok_kode
            # Residu #1996 (issue #2025): cabang `**` aturan shell_true
            # menuduh `**` di dalam literal string/komentar pada
            # lintasan per baris — lintasan multi-baris tak kena karena
            # memakai blank_literals. Temuan yang hanya ditopang isi
            # string/komentar dilepas di sini; lintasan multi-baris
            # dan sadar-impor tak perlu penjaga ini (mereka memakai
            # teks terblanko — sadar-impor membblanko argumennya
            # dengan penilai yang sama di _temuan_shell_alias).
            if rule.rule_id == "shell_true" and _cocok_shell_true_semu(match.group(0)):
                continue
            # `eval(`/`Function(` di dalam string/komentar (issue
            # #2244): pola js_dynamic_exec dicocokkan pada baris
            # mentah, jadi `const s = "eval(userInput)";` atau
            # `// eval(userInput)` ikut tertuduh. Cocok ulang atas
            # baris terblanko saja TIDAK cukup: cabang `window
            # ["Function"]` justru menuntut ISI string literal —
            # blanking menghapus pemicunya (pola yang sama dengan
            # shell_true/ProcessBuilder di atas). Karena itu yang
            # diperiksa hanya AWAL cocoknya: calon yang berawal di
            # dalam string/komentar dilewati, panggilan asli sesudah
            # string di baris yang sama tetap dipakai — dicari lewat
            # finditer, bukan search pertama. Baris terblanko
            # menutup string kutip-ganda/backtick + komentar; string
            # kutip-tunggal JS ditutup penilai _dalam_string_
            # kutip_tunggal_js (blank_literals tak mengenalnya).
            if rule.rule_id == "js_dynamic_exec":
                cocok_kode = None
                baris_kode = baris_terblanko[index]
                for calon in pattern.finditer(line):
                    awal = calon.start()
                    if baris_kode[awal] == " " and line[awal] != " ":
                        continue
                    if _dalam_string_kutip_tunggal_js(line, awal):
                        continue
                    cocok_kode = calon
                    break
                if cocok_kode is None:
                    continue
                match = cocok_kode
            # Kata sensitif di dalam literal string (issue #2095):
            # `Log.d(TAG, "session started")`, `Log.d("auth", "ok")`
            # dan `Log.d("x", "token=<redacted>")` dulu menembak
            # karena pola dicocokkan pada baris mentah — kata di
            # dalam string tak dibedakan dari pengenal variabel.
            # Flag `skip_in_strings` saja TIDAK menolong: awal cocok
            # adalah sink `Log.` (kode), bukan kata sensitifnya.
            # Karena itu pola dicocokkan ulang atas baris terblanko
            # (pola yang sama dipakai shell_true di atas): isi
            # string/komentar jadi spasi, jadi hanya kata sensitif
            # yang benar-benar pengenal yang menembak — interpolasi
            # template `$token`/`${token}` tetap menembak karena
            # blank_literals mempertahankannya sebagai kode. Kolom
            # temuan tak berubah: blanking 1:1 terhadap baris asli.
            # Pengenal ber-backtick (issue #2191, residu #2095):
            # `` `token` `` sebagai nilai kini tetap terlihat di
            # teks terblanko (blank_literals hanya membblanko
            # backtick Kotlin bila deklarasi/pemanggilan fungsi),
            # jadi bentuk itu menembak seperti pengenal biasa;
            # nama fungsi tes ber-backtick tetap diblanko (probe
            # 2095d). Di app/src backtick hanya ada di komentar
            # KDoc (sudah diblanko sebagai komentar), jadi tak ada
            # produsen hidupnya di sana.
            if rule.rule_id == "sensitive_log":
                cocok_kode = pattern.search(baris_terblanko[index])
                if cocok_kode is None:
                    continue
                match = cocok_kode
            key = (relative_path, index + 1, rule.rule_id)
            if key in seen:
                continue
            # Suppression HANYA dihitung bila pola benar-benar cocok
            # (issue #1714): marker yang tak menekan apa pun bukan
            # suppression. Urutan cek di sini tak mengubah vonis —
            # cek-cek ini saling lepas — hanya alasan yang dicatat.
            if ignored_on_line(line, rule.rule_id):
                _catat_suppressed(relative_posix, index + 1, rule, "audit-ignore", line)
                continue
            # Token persis (belah koma + strip) seperti ignored_on_line:
            # pencocokan substring membuat prosa yang kebetulan memuat id
            # rule ikut menekan temuan (issue #175).
            if prev_next_ignore and rule.rule_id in (
                part.strip() for part in prev_next_ignore.group(1).split(",")
            ):
                _catat_suppressed(relative_posix, index + 1, rule, "audit-ignore-next", line)
                continue
            if (rule.rule_id, relative_posix) in ACCEPTED_RISKS:
                _catat_suppressed(relative_posix, index + 1, rule, "accepted-risk", line)
                continue
            # Literal bersufiks di jalur literal (issue #2164,
            # residu #2154): `ProcessBuilder("sh".replace("s",
            # "b"))` bernilai "bh", bukan shell — tetapi pola
            # aturan di atas hanya melihat awalan
            # `ProcessBuilder("sh"` dan menembak. Bila temuan ini
            # ditopang cabang ProcessBuilder (cocoknya berawalan
            # `ProcessBuilder`) dan tak ada pemicu shell_true lain
            # di baris yang sama (pola tetap cocok sesudah literal
            # ProcessBuilder dibuang — mis. `eval(` di baris yang
            # sama), dan SEMUA literal ProcessBuilder di baris ini
            # sesudah sufiksnya dinilai terbukti bukan shell, temuan
            # dilepas. Sufiks bisa terbungkus ke baris berikut, jadi
            # penilai berjalan atas gabungan baris ini dan
            # baris-baris sesudahnya. Satu pun yang masih shell /
            # tak terhitung mempertahankan temuan (fail-closed).
            # Diletakkan sesudah cek suppression supaya baris yang
            # ditekan marker tetap tercatat sebagai suppression.
            if rule.rule_id == "shell_true" and match.group(0).startswith("ProcessBuilder"):
                sisa = _PROCESS_BUILDER_SH_RE.sub("", line)
                if pattern.search(sisa) is None and _pb_literal_bersih_semua(
                    "\n".join(lines[index:]), line, baris_terblanko[index]
                ):
                    continue
            seen.add(key)
            excerpt = _excerpt_aman(line, rule.rule_id)
            findings.append(
                {
                    "path": relative_path.as_posix(),
                    "line": index + 1,
                    "column": match.start() + 1,
                    "rule_id": rule.rule_id,
                    "severity": rule.severity,
                    "title": rule.title,
                    "excerpt": excerpt,
                }
            )

    # Lintasan multi-baris (issue #193) untuk aturan bertanda multiline:
    # varian pola tanpa batas '\n' dijalankan pada teks utuh; rentang
    # dibatasi 300 karakter dan berhenti di ';' maupun kurung tutup yang
    # TIDAK seimbang — kurung tutup penutup panggilan mengakhiri
    # pernyataan, jadi kata sensitif dari pernyataan LAIN sesudah
    # panggilan selesai tidak ikut tertuduh (false positive issue #201),
    # tetapi pasangan kurung seimbang di dalam rentang (panggilan
    # bersarang ala foo() / COUNT(*) hasil formatter) boleh dilewati agar
    # bocoran multi-baris bersarang tetap tertangkap (issue #216).
    # Pola sarangnya DIBANGUN berjenjang oleh _pola_rentang_bersarang
    # sampai SEPULUH tingkat: pola tulis-tangan berhenti di tiga dan
    # sarang 4/5 lolos (issue #313; sejarah: #240 dua tingkat,
    # #272 tiga tingkat, #1309 enam -> sepuluh sesudah probe sarang
    # 7 lolos). Sisa kelas yang diakui: sarang >10 dalam satu
    # pernyataan multi-baris — di luar jangkauan formatter mana pun.
    # Alternatif pola tetap terpisah tegas menurut karakter pertama
    # (kurung buka vs bukan kurung) agar backtracking tetap linear.
    # Lintasan ini berjalan pada salinan yang isi literal string/char-nya
    # sudah diblanko (issue #254): kurung/titik-koma di dalam string
    # tidak lagi memutus atau memanjangkan rentang, dengan offset yang
    # tetap 1:1 terhadap teks asli. Salinannya adalah teks_terblanko
    # yang dihitung sebelum lintasan per baris di atas — untuk berkas
    # .py memakai _blanko_literal_python (issue #2048: blank_literals
    # tak membblanko string kutip-tunggal, jadi `x =
    # 'subprocess.run(cmd, shell=True)'` dulu menembak lewat sini
    # walau lintasan per baris sudah diperbaiki).
    # Temuan dipetakan ke baris awal match dan didedupe terhadap hasil
    # per baris lewat `seen`.
    full = _jinakkan_template_bersarang(teks_terblanko)
    # Peta pola multi-baris dari cache kompilasi (issue #1315); untuk
    # aturan kustom (bukan RULES) dikompilasi di tempat seperti dulu.
    long_by_id = {}
    if rules is RULES:
        long_by_id = {
            rule.rule_id: long_pattern
            for rule, _pattern, long_pattern in _compiled_for(language)
            if long_pattern is not None
        }
    for rule, pattern in compiled:
        if not rule.multiline:
            continue
        long_pattern = long_by_id.get(rule.rule_id) or re.compile(
            rule.pattern.replace(
                "[^;\\n]*",
                _pola_rentang_bersarang(10, rule.range_chars),
            ),
            rule.flags,
        )
        for match in long_pattern.finditer(full):
            start_index = full.count("\n", 0, match.start())
            if rule.rule_id == "unsafe_blank_window" and \
                    match.start() in open_aman:
                continue
            line = lines[start_index]
            previous = lines[start_index - 1] if start_index else None
            line_start = full.rfind("\n", 0, match.start()) + 1
            column = match.start() - line_start
            if rule.skip_in_strings and _in_string(line, column):
                continue
            # Lintasan multi-baris memakai teks terblanko, jadi string
            # kutip-ganda/backtick + komentar sudah bersih — tetapi
            # string kutip-tunggal JS tidak (issue #2244): cocok
            # multi-baris yang berawal di dalamnya dilepas di sini,
            # kalau tidak perbaikan lintasan per baris di atas
            # dihidupkan lagi oleh lintasan ini lewat dedupe `seen`
            # yang sama. Awal cocok di kode (mis. `window` pada
            # `window['Function'](`) tidak kena penjaga ini.
            if language in ("javascript", "html") and (
                _dalam_string_kutip_tunggal_js(line, column)
            ):
                continue
            key = (relative_path, start_index + 1, rule.rule_id)
            if key in seen:
                continue
            if ignored_on_line(line, rule.rule_id):
                _catat_suppressed(relative_posix, start_index + 1, rule, "audit-ignore", line)
                continue
            prev_next_ignore = (
                _next_ignore_match(previous) if previous else None
            )
            if prev_next_ignore and rule.rule_id in (
                part.strip() for part in prev_next_ignore.group(1).split(",")
            ):
                _catat_suppressed(relative_posix, start_index + 1, rule, "audit-ignore-next", line)
                continue
            if (rule.rule_id, relative_posix) in ACCEPTED_RISKS:
                _catat_suppressed(relative_posix, start_index + 1, rule, "accepted-risk", line)
                continue
            seen.add(key)
            excerpt = _excerpt_aman(line, rule.rule_id)
            findings.append(
                {
                    "path": relative_path.as_posix(),
                    "line": start_index + 1,
                    "column": column + 1,
                    "rule_id": rule.rule_id,
                    "severity": rule.severity,
                    "title": rule.title,
                    "excerpt": excerpt,
                }
            )
    # Lintasan khusus ProcessBuilder (issue #2072, residu #2048):
    # cabang ProcessBuilder aturan shell_true menuntut literal
    # "sh"/"bash" — tetapi lintasan multi-baris di atas berjalan
    # atas teks_terblanko yang isi string-nya sudah jadi spasi,
    # jadi cabang itu TAK PERNAH bisa cocok di sana, sementara
    # lintasan per baris tak bisa menyeberangi newline. Lintasan
    # ini menjalankan cabang itu saja atas teks ASLI (teks_utuh),
    # dengan pola yang sama persis (_PROCESS_BUILDER_SH_RE) —
    # `\s` sudah mencakup newline, jadi bentuk terbungkus ke baris
    # berikut (termasuk listOf/arrayOf/mutableListOf terbungkus)
    # tertangkap. Hanya Kotlin/Java: ProcessBuilder adalah
    # konstruktor JVM. Awal cocok wajib di kode, bukan di dalam
    # string/komentar — dicek lewat teks_terblanko seperti
    # lintasan per baris (di sana awal cocok jadi spasi), jadi
    # `"""ProcessBuilder("sh", ...)` di string mentah dan
    # `// ProcessBuilder("sh", ...)` di komentar tetap bersih.
    # Dedupe lewat `seen` membuat bentuk sebaris (sudah tertangkap
    # lintasan per baris di baris yang sama) tidak ganda.
    if language in ("kotlin", "java"):
        rule_shell_pb = next(
            (rule for rule, _pattern in compiled if rule.rule_id == "shell_true"),
            None,
        )
        if rule_shell_pb is not None:
            for cocok_pb in _PROCESS_BUILDER_SH_RE.finditer(teks_utuh):
                awal_pb = cocok_pb.start()
                if teks_terblanko[awal_pb] == " " and teks_utuh[awal_pb] != " ":
                    continue
                baris_pb = teks_utuh.count("\n", 0, awal_pb)
                baris_teks_pb = lines[baris_pb]
                sebelumnya_pb = lines[baris_pb - 1] if baris_pb else None
                kunci_pb = (relative_path, baris_pb + 1, rule_shell_pb.rule_id)
                if kunci_pb in seen:
                    continue
                if ignored_on_line(baris_teks_pb, rule_shell_pb.rule_id):
                    _catat_suppressed(
                        relative_posix, baris_pb + 1, rule_shell_pb, "audit-ignore", baris_teks_pb
                    )
                    continue
                abaikan_pb = (
                    _next_ignore_match(sebelumnya_pb) if sebelumnya_pb else None
                )
                if abaikan_pb and rule_shell_pb.rule_id in (
                    bagian.strip() for bagian in abaikan_pb.group(1).split(",")
                ):
                    _catat_suppressed(
                        relative_posix, baris_pb + 1, rule_shell_pb, "audit-ignore-next", baris_teks_pb
                    )
                    continue
                if (rule_shell_pb.rule_id, relative_posix) in ACCEPTED_RISKS:
                    _catat_suppressed(
                        relative_posix, baris_pb + 1, rule_shell_pb, "accepted-risk", baris_teks_pb
                    )
                    continue
                # Literal bersufiks (issue #2164, residu #2154):
                # `ProcessBuilder("sh".replace("s", "b"))` bernilai
                # "bh", bukan shell — tetapi pola literal di atas
                # hanya melihat awalan `ProcessBuilder("sh"` dan
                # menembak, karena jalur ini tak menilai sufiks.
                # Nilai literal + sufiksnya kini dihitung dengan
                # penilai yang sama seperti jalur berargumen
                # (_pb_literal_bersih); bila terbukti bukan shell,
                # temuan dilepas. Sufiks tak terhitung / nilai tetap
                # shell mempertahankan temuan (fail-closed).
                # Diletakkan sesudah cek suppression supaya baris
                # yang ditekan marker tetap tercatat.
                if _pb_literal_bersih(teks_utuh, cocok_pb.end()):
                    continue
                seen.add(kunci_pb)
                kutipan_pb = _excerpt_aman(baris_teks_pb, rule_shell_pb.rule_id)
                findings.append(
                    {
                        "path": relative_path.as_posix(),
                        "line": baris_pb + 1,
                        "column": awal_pb - (teks_utuh.rfind("\n", 0, awal_pb) + 1) + 1,
                        "rule_id": rule_shell_pb.rule_id,
                        "severity": rule_shell_pb.severity,
                        "title": rule_shell_pb.title,
                        "excerpt": kutipan_pb,
                    }
                )
        # Lintasan khusus ProcessBuilder lewat variabel (issue
        # #2103, residu #2072): tiga bentuk dari issue — `val sh =
        # "sh"; ProcessBuilder(sh, …)`, `ProcessBuilder(listOf(sh,
        # …))`, dan `ProcessBuilder("s" + "h", …)` — dulu lolos
        # total karena lintasan literal menuntut literal
        # "sh"/"bash" sebaris dan lintasan multi-baris berjalan
        # atas teks terblanko. Lintasan ini menilai argumen pertama
        # apa adanya: rantai literal yang digabung `+` (termasuk di
        # dalam pembungkus daftar, dan terbungkus baris), atau
        # pengenal yang penugasan terakhir sebelum pemakaian —
        # secara tekstual per berkas — memegang "sh"/"bash"
        # (literal langsung, gabungan literal, atau alias satu
        # lompatan). Perluasan (issue #2122, residu #2103): tiga
        # bentuk buta yang tersisa ditutup. (1) Pengenal
        # tak-dikenal — parameter fungsi, pemanggil, atau pengenal
        # yang tak pernah dipegangi literal di berkas — kini
        # DICURIGAI, bukan dibebaskan: perintah pertama yang
        # nilainya tak bisa dipastikan bukan-shell adalah
        # peluncur yang tak terawasi. (2) Sufiks pembersih
        # string (`.trim()`/`.lowercase()`/… — lihat
        # _STRING_METHODS — dan bentuk berargumen
        # `.trim('x')`/`.substring(…)`/`.replace(…)` — lihat
        # _terapkan_sufiks_string, issue #2154) diterapkan ke
        # nilai, jadi `sh.trim()` atas `sh = "sh"` tetap "sh"
        # dan `ls.trim('x')` atas `ls = "ls"` tetap "ls"
        # (bersih karena nilainya, bukan karena tuduhan buta). (3) Jalur absolut shell
        # (`"/bin/sh"`, `"/usr/bin/bash"`, literal maupun lewat
        # variabel) dinilai lewat _adalah_shell. Yang tetap
        # bersih: nilai yang TERBUKTI bukan shell — literal
        # `"ls"`/`"echo"`, variabel yang penugasan terakhirnya
        # memegang bukan-shell (termasuk yang ditugaskan ulang
        # ke "ls"), dan variabel daftar yang elemen pertamanya
        # terbukti bukan-shell (`val args = listOf("ls", …)`).
        # Harga yang diterima sadar: variabel daftar yang isinya
        # tak terbaca (`ProcessBuilder(args)` tanpa penugasan
        # daftar yang terbaca) ikut dicurigai — di repo ini tak
        # ada ProcessBuilder hidup, jadi tak ada temuan baru di
        # kode nyata; situs yang terbukti aman bisa ditekan
        # `audit-ignore`. Awal panggilan wajib di kode (penjaga
        # teks_terblanko yang sama), dedupe + suppression lewat
        # _tambah_temuan_pb.
        if rule_shell_pb is not None and "ProcessBuilder" in teks_utuh:
            peta_shell = _peta_shell_variabel(teks_utuh, teks_terblanko)
            for cocok_awal in _PB_AWAL_RE.finditer(teks_utuh):
                awal_pb2 = cocok_awal.start()
                if teks_terblanko[awal_pb2] == " " and teks_utuh[awal_pb2] != " ":
                    continue
                if not _argumen_pb_adalah_shell(
                    teks_utuh, cocok_awal.end(), peta_shell, teks_terblanko, awal_pb2
                ):
                    continue
                _tambah_temuan_pb(
                    relative_path, relative_posix, lines, teks_utuh,
                    rule_shell_pb, seen, findings, awal_pb2,
                )
            # Setter .command() (issue #2151): perintah diganti
            # sesudah konstruksi — konstruktor yang tadinya aman
            # (`"ls"`) menjadi shell lewat setter. Hanya penerima
            # yang penugasannya terlacak sebagai ProcessBuilder yang
            # dinilai (lihat _PB_PENERIMA_RE); argumen pertamanya
            # dinilai penilai yang sama dengan konstruktor
            # (_argumen_pb_adalah_shell) — literal/variabel/
            # pembungkus daftar/tak-dikenal — supaya
            # `pb.command(sh)` atas `sh = "sh"` dan
            # `pb.command(cmd)` tak-dikenal ikut menembak,
            # sementara `pb.command("ls")` tetap bersih. Awal
            # setter wajib di kode, dedupe + suppression lewat
            # _tambah_temuan_pb seperti konstruktor.
            penerima_pb: dict[str, int] = {}
            for tetapkan in _PB_PENERIMA_RE.finditer(teks_utuh):
                awal_nama = tetapkan.start(1)
                if teks_terblanko[awal_nama] == " " and teks_utuh[awal_nama] != " ":
                    continue
                penerima_pb[tetapkan.group(1)] = awal_nama
            for cocok_set in _PB_SETTER_RE.finditer(teks_utuh):
                awal_set = cocok_set.start()
                if teks_terblanko[awal_set] == " " and teks_utuh[awal_set] != " ":
                    continue
                awal_penerima = penerima_pb.get(cocok_set.group(1))
                if awal_penerima is None or awal_penerima > awal_set:
                    continue
                if not _argumen_pb_adalah_shell(
                    teks_utuh, cocok_set.end(), peta_shell, teks_terblanko, awal_set
                ):
                    continue
                _tambah_temuan_pb(
                    relative_path, relative_posix, lines, teks_utuh,
                    rule_shell_pb, seen, findings, awal_set,
                )
    if language == "xml":
        findings.extend(_temuan_xml_2318(
            relative_path, relative_posix, lines, teks_utuh,
            teks_xml_bersih,
            {rule.rule_id: rule for rule, _p in compiled},
            seen,
        ))
    findings.extend(_temuan_alias_2321(
        relative_path, relative_posix, lines, teks_utuh,
        teks_terblanko, language,
        {rule.rule_id: rule for rule, _p in compiled},
        seen,
    ))
    # Lintasan unsafe_blank_window (issue #2316): panggilan tak
    # aman yang regex tak jangkau (penerima/ejaan tetangga, padding
    # >2000, token fitur semu) ditambah di sini; awal di dalam
    # string/komentar dilepas lewat teks_terblanko.
    rule_open = next(
        (rule for rule, _pattern in compiled
         if rule.rule_id == "unsafe_blank_window"),
        None,
    )
    if rule_open is not None:
        for awal_open, aman_open in panggilan_open:
            if aman_open:
                continue
            if teks_terblanko[awal_open] == " " and teks_utuh[awal_open] != " ":
                continue
            _baris_open = teks_utuh.count("\n", 0, awal_open)
            _kolom_open = awal_open - (teks_utuh.rfind("\n", 0, awal_open) + 1)
            if _dalam_string_kutip_tunggal_js(lines[_baris_open], _kolom_open):
                continue
            _tambah_temuan_di_offset(
                relative_path, relative_posix, lines, teks_utuh,
                rule_open, seen, findings, awal_open,
            )
    # Lintasan khusus literal terbelah (issue #2073, residu
    # #2049): pola regex aturan di atas hanya menilai satu baris
    # dan satu literal lanjutan, sehingga belahan terbungkus,
    # rantai pendek, dan bentuk ulang `"X" * N` lolos total —
    # regex tak bisa menjumlah panjang rantai. Lintasan ini
    # menjalankan _temuan_split_literal atas teks asli (bukan
    # teks terblanko — isi string-lah yang dinilai) untuk semua
    # bahasa, dengan penjaga awal-di-kode lewat teks_terblanko
    # seperti lintasan ProcessBuilder di atas. Dedupe lewat
    # `seen` membuat bentuk sebaris (sudah tertangkap lintasan
    # per baris di baris yang sama) tidak ganda.
    rule_split = next(
        (rule for rule, _pattern in compiled if rule.rule_id == "secret_split_literal"),
        None,
    )
    if rule_split is not None:
        findings.extend(
            _temuan_split_literal(
                relative_path, relative_posix, lines, teks_utuh, teks_terblanko,
                rule_split, seen,
            )
        )
    # Lintasan khusus interpolasi SQL terbungkus (issue #2120,
    # residu #2094): atom kutip pola rentang menelan isi string
    # utuh, jadi lintasan multi-baris buta terhadap `$var`/`${...}`
    # yang baru muncul di baris lanjutan panggilan sink yang
    # terbungkus formatter — regex tak bisa membedakan isi string
    # dari pemicu di luarnya. Lintasan ini menjalankan
    # _temuan_sql_interpolasi_terbungkus atas teks asli (isi
    # string-lah yang dinilai) untuk Kotlin/Java; dedupe lewat
    # `seen` membuat bentuk sebaris (sudah tertangkap lintasan
    # per baris di baris yang sama) tidak ganda.
    rule_sql = next(
        (rule for rule, _pattern in compiled if rule.rule_id == "sql_injection_sink"),
        None,
    )
    if rule_sql is not None and language in ("kotlin", "java"):
        findings.extend(
            _temuan_sql_interpolasi_terbungkus(
                relative_path, relative_posix, lines, teks_utuh, teks_terblanko,
                rule_sql, seen,
            )
        )
        # Lintasan khusus seleksi di variabel (issue #2188, residu
        # #2120): seleksi yang dirakit dulu (`val q = "...
        # $id"`) lalu dioper sebagai argumen pengenal telanjang
        # (`db.rawQuery(q, null)`) lolos regex sebaris maupun
        # lintasan terbungkus — keduanya hanya melihat interpolasi
        # di dalam argumen panggilan. Lintasan ini melacak
        # penugasan satu lompatan (lihat _temuan_sql_seleksi_variabel).
        findings.extend(
            _temuan_sql_seleksi_variabel(
                relative_path, relative_posix, lines, teks_utuh, teks_terblanko,
                rule_sql, seen,
            )
        )
        # Lintasan khusus seleksi lewat parameter fungsi (issue
        # #2223, residu #2188): sink bermvariabel murni — seleksi
        # dioper lewat parameter (`fun q(sel) { db.rawQuery(sel,
        # null) }` + `q("SELECT ... $id")`) — lolos ketiga lintasan
        # di atas karena tak ada penugasan variabel yang dilacak.
        # Lintasan ini melacak parameter yang mengalir ke sink lalu
        # menilai argumen di situs panggilnya
        # (lihat _temuan_sql_param_fungsi).
        findings.extend(
            _temuan_sql_param_fungsi(
                relative_path, relative_posix, lines, teks_utuh, teks_terblanko,
                rule_sql, seen,
            )
        )
        findings.extend(
            _temuan_sql_builder(
                relative_path, relative_posix, lines, teks_terblanko,
                rule_sql, seen,
            )
        )
    # Lintasan khusus %-format SQL di Python (issue #2215): aturan
    # sql_injection_sink hanya tercakup di `compiled` untuk
    # Kotlin/Java, jadi lintasan di atas tak pernah berjalan atas
    # berkas .py — padahal `"..." % (...)` adalah cara Python
    # merakit query. Aturannya diambil dari RULES (bukan `compiled`)
    # dan hanya penilai format yang dipakai di sini (lihat
    # _temuan_sql_format_python).
    if language == "python":
        rule_sql_py = next(
            (r for r in RULES if r.rule_id == "sql_injection_sink"), None
        )
        if rule_sql_py is not None:
            findings.extend(
                _temuan_sql_format_python(
                    relative_path, relative_posix, lines, teks_utuh,
                    teks_terblanko, rule_sql_py, seen,
                )
            )
    # Lintasan sadar-impor (issue #2019): pola regex shell_true
    # menuntut awalan literal `subprocess.` sehingga gaya impor
    # `from subprocess import run` dan `import subprocess as sp`
    # buta total. Regex telanjang `run(` bukan jawabannya — ia
    # menuduh tiap fungsi lain bernama run — jadi ikatan impor
    # dibaca dulu dan hanya callee yang terikat yang dinilai.
    if language == "python" and any(
        rule.rule_id == "shell_true" for rule, _pattern in compiled
    ):
        rule_shell = next(
            rule for rule, _pattern in compiled if rule.rule_id == "shell_true"
        )
        findings.extend(
            _temuan_shell_alias(
                relative_path, relative_posix, lines, full, rule_shell, seen
            )
        )
        findings.extend(
            _temuan_shell_tetangga_python(
                relative_path, relative_posix, lines, teks_utuh,
                rule_shell, seen,
            )
        )
    # Lintasan khusus nilai ternary + alias variabel dom_xss_source
    # (issue #2119, residu #2092/#2093): pola regex aturan menuntut
    # awalan `+`/`${`/`,`/`[`/`=`/`+=` tepat sebelum field, jadi
    # field sebagai nilai cabang ternary dan alias perantara lolos
    # total. Lintasan ini menilai RHS tiap sink innerHTML/outerHTML
    # (lihat _temuan_xss_ternary_alias); hanya JavaScript/HTML.
    # Dedupe lewat `seen` membuat bentuk yang sudah tertangkap
    # lintasan per baris/multi-baris tidak ganda.
    rule_xss = next(
        (rule for rule, _pattern in compiled if rule.rule_id == "dom_xss_source"),
        None,
    )
    if (
        rule_xss is not None
        and language in ("javascript", "html")
        and (
            "innerHTML" in teks_terblanko
            or "outerHTML" in teks_terblanko
            or "insertAdjacentHTML" in teks_terblanko
        )
    ):
        findings.extend(
            _temuan_xss_ternary_alias(
                relative_path, relative_posix, lines, teks_terblanko, rule_xss, seen
            )
        )
    if rule_xss is not None and language in ("javascript", "html"):
        findings.extend(
            _temuan_xss_sink_tetangga(
                relative_path, relative_posix, lines, teks_utuh,
                teks_terblanko, rule_xss, seen,
            )
        )
    rule_trust = next(
        (rule for rule, _pattern in compiled if rule.rule_id == "trust_all_certs"),
        None,
    )
    if rule_trust is not None and language in ("kotlin", "java"):
        findings.extend(
            _temuan_trust_all_tetangga(
                relative_path, relative_posix, lines, teks_terblanko,
                rule_trust, seen,
            )
        )
    # Lintasan khusus alias konstruktor Function js_dynamic_exec
    # (issue #2186) + alias `eval`, alias objek global, dan variabel
    # string timer (issue #2217): `const {Function: F} = window` /
    # `const F = window.Function` mengikat nama lain atas konstruktor
    # yang sama — pola regex aturan tak bisa mengenal nama alias itu.
    rule_dyn = next(
        (rule for rule, _pattern in compiled if rule.rule_id == "js_dynamic_exec"),
        None,
    )
    if (
        rule_dyn is not None
        and language in ("javascript", "html")
        and (
            "Function" in teks_terblanko
            or "eval" in teks_terblanko
            or "setTimeout" in teks_terblanko
            or "setInterval" in teks_terblanko
        )
    ):
        findings.extend(
            _temuan_dyn_alias(
                relative_path, relative_posix, lines, teks_terblanko, rule_dyn, seen
            )
        )
    findings.sort(key=lambda item: (int(item["line"]), int(item["column"])))
    return findings


def scan_path(root: Path, rules: Iterable[Rule] = RULES) -> list[dict[str, object]]:
    SUPPRESSED.clear()
    _SUPPRESSED_KEYS.clear()
    findings: list[dict[str, object]] = []
    terpilih, terlewat = repository_files_with_skipped(root)
    for rel_terlewat, alasan in terlewat:
        findings.append(
            {
                "path": rel_terlewat.as_posix(),
                "line": 1,
                "column": 1,
                "rule_id": "file_unscanned",
                "severity": "error",
                "title": f"File skipped by audit ({alasan}); "
                "its contents were not scanned",
                "excerpt": "(file not scanned)",
            }
        )
    for absolute in terpilih:
        relative = absolute.resolve().relative_to(root.resolve())
        lines = read_lines(absolute)
        if lines is None:
            # Berkas terlewat TIDAK boleh diam (issue #344): audit yang
            # melewatkan berkas besar/non-UTF-8 tanpa jejak adalah
            # fail-open -- CI hijau sementara berkas itu tidak terpindai
            # aturan apa pun. Dulu dilaporkan sebagai warning, tetapi
            # main() hanya gagal pada error dan tak ada pemanggil yang
            # memakai --strict, jadi secret/kode berbahaya di berkas
            # besar/biner tetap lolos semua gerbang (issue #1037).
            # Kini levelnya error: audit yang tak memindai sebuah berkas
            # tak boleh menyatakan dirinya lulus.
            findings.append(
                {
                    "path": relative.as_posix(),
                    "line": 1,
                    "column": 1,
                    "rule_id": "file_unscanned",
                    "severity": "error",
                    "title": "File skipped by audit (over 2MB or not UTF-8); "
                    "its contents were not scanned",
                    "excerpt": "(file not scanned)",
                }
            )
            continue
        findings.extend(scan_text(relative, lines, rules))
    return sorted(
        findings,
        key=lambda item: (
            item["severity"] != "error",
            str(item["path"]),
            int(item["line"]),  # type: ignore[arg-type]
            str(item["rule_id"]),
        ),
    )


def print_github_annotations(findings: list[dict[str, object]], limit: int = 50) -> None:
    for finding in findings[:limit]:
        command = "error" if finding["severity"] == "error" else "warning"
        print(
            f"::{command} file={finding['path']},line={finding['line']}"
            f"::[{finding['rule_id']}] {finding['title']}"
        )


def print_report(findings: list[dict[str, object]], suppressed: list[dict[str, object]] | None = None) -> None:
    errors = sum(item["severity"] == "error" for item in findings)
    warnings = sum(item["severity"] == "warning" for item in findings)
    for finding in findings:
        label = "ERROR" if finding["severity"] == "error" else "WARN "
        print(
            f"{label} {finding['path']}:{finding['line']}:{finding['column']} "
            f"[{finding['rule_id']}] {finding['title']}"
        )
        print(f"      {finding['excerpt']}")
    if suppressed is None:
        suppressed = SUPPRESSED
    print(f"AUDIT SUMMARY: {errors} error, {warnings} warning, {len(suppressed)} suppressed, {len(RULES)} rules.")
    if suppressed:
        # Suppression yang tak terlihat = risiko yang disetujui dalam
        # diam (issue #1714): daftarkan tiap temuan yang ditekan supaya
        # peninjau CI bisa menilai apakah alasannya masih berlaku.
        print("SUPPRESSED: temuan berikut ditekan audit-ignore / audit-ignore-next / accepted-risk:")
        for item in sorted(suppressed, key=lambda i: (str(i["path"]), int(i["line"]), str(i["rule_id"]))):  # type: ignore[arg-type]
            print(
                f"  - {item['path']}:{item['line']} [{item['rule_id']}] "
                f"{item['title']} (via {item['suppressed_by']})"
            )


def run_self_test() -> int:
    github_token = "ghp_" + ("a1BcD2eF3gH4iJ5kL6mN7oP8qR9sT0uV")
    samples = {
        Path("sample.kt"): [
            "class Sample {",
            "    val mode = Context.MODE_WORLD_READABLE",
            "    fun log(token: String) = Log.d(\"x\", token)",
            "    fun empty() = runCatching { }",
            "    fun bad() { try { work() } catch (_: Exception) {} }",
            "    fun leaky() = conn.inputStream.bufferedReader().readText()",
            "    fun hdr(c: HttpURLConnection) = c.getHeaderField(\"Accept-Ranges\").equals(\"bytes\")",
            "}",
        ],
        Path("sample_multi.kt"): [
            # Pola multi-baris (issue #193): argumen dibungkus formatter
            # ke baris berikut tetap wajib terdeteksi oleh lintasan kedua.
            "class Wrap {",
            "    fun leak(t: String) = Log.d(\"x\",",
            "        t + token)",
            "    fun q(db: SQLiteDatabase, u: String) = db.rawQuery(\"SELECT * FROM t WHERE u = '\"",
            "        + u, null)",
            "}",
        ],
        Path("sample_nested.kt"): [
            # Regresi issue #216: kata sensitif sesudah pasangan kurung
            # seimbang satu tingkat (panggilan bersarang hasil formatter)
            # tetap wajib terdeteksi oleh lintasan multi-baris.
            "class Nested {",
            "    fun leak() = Log.d(\"x\",",
            "        foo() + token)",
            "    fun q(db: SQLiteDatabase, u: String) = db.rawQuery(",
            "        \"SELECT COUNT(*) FROM t WHERE u = '\" + u, null)",
            "    fun f() = File(",
            "        baseDir(ctx), parms[\"id\"])",
            "}",
        ],
        Path("sample_nested2.kt"): [
            # Regresi issue #240: sarang DUA tingkat sebelum kata sensitif
            # (foo(bar()) / base(foo())) tetap wajib terdeteksi oleh
            # lintasan multi-baris — dengan rentang satu tingkat keduanya
            # lolos tanpa temuan.
            "class Nested2 {",
            "    fun leak() = Log.d(\"x\",",
            "        foo(bar()) + token)",
            "    fun f() = File(",
            "        base(foo()), parms[\"id\"])",
            "}",
        ],
        Path("sample_nested3.kt"): [
            # Regresi issue #272: sarang TIGA tingkat sebelum kata
            # sensitif tetap wajib terdeteksi lintasan multi-baris.
            "class Nested3 {",
            "    fun leak() = Log.d(\"x\",",
            "        foo(bar(baz())) + token)",
            "}",
        ],
        Path("sample_nested5.kt"): [
            # Regresi issue #313: sarang LIMA tingkat sebelum kata
            # sensitif tetap wajib terdeteksi lintasan multi-baris.
            "class Nested5 {",
            "    fun leak() = Log.d(\"x\",",
            "        a(b(c(d(e())))) + token)",
            "}",
        ],
        Path("sample_tplcomment.kt"): [
            # Regresi issue #329: komentar di dalam ekspresi template
            # menipu pemindai literal — """ di komentar blok dianggap
            # membuka string mentah, '}' di komentar baris menutup
            # template lebih awal; bocoran multi-baris sesudahnya
            # wajib tetap terdeteksi.
            "class TplComment {",
            "    val a = \"${ /* \"\"\" */ 1 }\"",
            "    val b = \"\"\"${x // } \"\"\"",
            "    }",
            "    val c = \"\"\"sisa",
            "    fun leak() = Log.d(\"x\",",
            "        token)",
            "    \"\"\"",
            "}",
        ],
        Path("sample_xss_2270.js"): [
            # Sink tetangga dom_xss_source (issue #2270): kurung siku,
            # gabungan nama, escape unicode, ||=, setHTML,
            # Object.assign, Reflect.set — semua wajib menembak;
            # baris escapeHtml wajib bersih.
            "el['innerHTML'] = '<b>' + it.name;",
            "el['inner' + 'HTML'] = it.name;",
            r"el.inn\u0065rHTML = it.name;",
            "el.innerHTML ||= '<b>' + it.name;",
            "el.setHTML(it.name);",
            "Object.assign(el, {innerHTML: it.name});",
            "Reflect.set(el, 'innerHTML', it.name);",
            "el['innerHTML'] = escapeHtml(it.name);",
        ],
        Path("sample_xss_2271.js"): [
            # Akumulasi alias (issue #2271): h+= dan push+join wajib
            # menembak di baris sink; escapeHtml wajib bersih.
            "let h = '<b>';",
            "h += it.name;",
            "el.innerHTML = h;",
            "const parts = [];",
            "parts.push(it.name);",
            "el.innerHTML = parts.join('');",
            "let s = '<b>';",
            "s += escapeHtml(it.name);",
            "el.innerHTML = s;",
        ],
        Path("sample_trust_2272.kt"): [
            # Trust-all tetangga (issue #2272).
            "conn.setHostnameVerifier { _, _ -> true }",
            "val a = object : HostnameVerifier { override fun verify(h: String, s: SSLSession) = true }",
            "val b = HostnameVerifier { _, _ -> java.lang.Boolean.TRUE }",
            "override fun checkServerTrusted(c: Array<X509Certificate>, a: String) = Unit",
            "val c = HostnameVerifier { true }",
            "val d = HostnameVerifier { _, _ -> h == expected }",
        ],
        Path("sample_shell_2273.py"): [
            # shell_true tetangga Python (issue #2273).
            "subprocess.run(cmd, shell=.5)",
            "subprocess.run(cmd, shell=[1])",
            "subprocess . run(cmd, shell=True)",
            "subprocess.getoutput(cmd)",
            "os . system(cmd)",
            "subprocess.run(cmd, shell=False)",
            "subprocess.run(cmd, shell=[])",
        ],
        Path("sample_shell_2654.kt"): [
            # Peluncur shell selain sh/bash (issue #2654).
            'val a = ProcessBuilder("dash", "-c", cmd)',
            'val b = ProcessBuilder("busybox", "sh", "-c", cmd)',
            'val c = ProcessBuilder("/bin/dash", "-c", cmd)',
            'val d = ProcessBuilder("zsh", "-c", cmd)',
            'val e = ProcessBuilder("busybox", "ls")',
            'val f = ProcessBuilder("ls", "-la")',
        ],
        Path("sample_shell_2654.py"): [
            "import subprocess as sp",
            "x = sp.getoutput(cmd)",
            "from subprocess import getoutput",
            "y = getoutput(cmd)",
            "import os",
            'os.posix_spawn("/bin/sh", ["sh", "-c", cmd], os.environ)',
            'os.posix_spawn("/bin/ls", ["ls"], os.environ)',
        ],
        Path("sample_shell_2718.kt"): [
            # Peluncur tetangga ProcessBuilder (issue #2718).
            'val a = ProcessBuilder("toybox", "sh", "-c", cmd)',
            'val b = ProcessBuilder("su", "-c", cmd)',
            'val c = ProcessBuilder("env", "sh", "-c", cmd)',
            'val d = ProcessBuilder("busybox", shellVar, "-c", cmd)',
            'val e = ProcessBuilder("busybox", "s" + "h", "-c", cmd)',
            'val f = ProcessBuilder("busybox", "ls")',
            'val g = ProcessBuilder("env", "ls", "-la")',
        ],
        Path("sample_shell_2718.py"): [
            "import os, subprocess",
            "os.execv('/bin/sh', ['sh', '-c', cmd])",
            "from os import *",
            "system(cmd)",
            "go = subprocess.getoutput",
            "go(cmd)",
            "os.posix_spawn(prog, [prog], os.environ)",
            "os.posix_spawn(b'/bin/sh', [b'sh'], os.environ)",
            "os.posix_spawn('/bin/' + 'sh', ['sh'], os.environ)",
            "os.posix_spawn('/bin/ls', ['ls'], os.environ)",
            "os.execv('/bin/ls', ['ls'])",
        ],
        Path("sample_header_2658.kt"): [
            'val a = conn.getHeaderField("Accept-Ranges") == "bytes"',
            'val b = conn.getHeaderField("Accept-Ranges") != "bytes"',
            'val c = "bytes" != conn.getHeaderField("Accept-Ranges")',
            'val d = conn.getHeaderField("Accept-Ranges")?.equals("bytes", true)',
            'val e = conn.getHeaderField("Accept-Ranges") === "bytes"',
            'val f = "bytes".equals(conn.getHeaderField("Accept-Ranges"))',
            'val g = conn.getHeaderField(name()) == "bytes"',
            'val h = "bytes".equals(conn.getHeaderField("Accept-Ranges"), true)',
        ],
        Path("sample_read_2659.kt"): [
            "val a = file.readText()",
            "val b = java.nio.file.Files.readString(path)",
            "val c = Files.readString(path, charset)",
            "val d = Files.readAllLines(path)",
            "val e = conn.inputStream.readNBytes(4096)",
            "val f = readAllBytes(path)",
            "val g = Files.lines(path)",
            "val h = file.readText(" + "x" * 210 + ")",
            "val i = input.transferTo(out)",
        ],
        Path("sample_supp_2274.js"): [
            # Penanda di string tak menekan; di komentar menekan
            # (issue #2274).
            'const s = "audit-ignore: dom_xss_source"; el.innerHTML = it.name;',
            "el.innerHTML = it.name; // audit-ignore: dom_xss_source",
        ],
        Path("sample_sql_2277.kt"): [
            # SQL builder (issue #2277).
            "val q = StringBuilder(\"SELECT * FROM t WHERE id=\"); q.append(id); db.rawQuery(q.toString(), null)",
            "val r = buildString { append(\"SELECT * FROM t\") }; db.rawQuery(r, null)",
        ],
        Path("sample_fp.kt"): [
            # Regresi issue #201: Log polos yang kurungnya DITUTUP, lalu
            # pernyataan LAIN menyebut token dalam jarak <300 karakter —
            # tidak boleh tertuduh sensitive_log oleh lintasan multi-baris.
            "class Fp {",
            "    fun a() = Log.d(\"unduh\", \"mulai unduhan baru\")",
            "    fun b(item: String) {",
            "        val token = tokenUntuk(item)",
            "        simpan(token)",
            "    }",
            "}",
        ],
        Path("sample_senslog.kt"): [
            # Pengenal session/auth (issue #1939): `session` (baris 2),
            # `authHeader` (baris 3), `apiKey` (baris 4) dan `api_key`
            # (baris 5) dulu lolos total — kini WAJIB menembak. Baris 6
            # (`serverSessionSecret`) sudah tertangkap pola lama lewat
            # `Secret` (case-insensitive) dan wajib tetap menembak;
            # Log polos tanpa pengenal sensitif (baris 7) wajib bersih.
            # Substring palsu (issue #1977): `author`/`authority`
            # (baris 8-9), `mapping`/`shipping` (10-11), `secretary`
            # (12), `tokenize` (13) dan `"author=" + authorName`
            # (14) dulu ikut tertuduh — kini WAJIB bersih. Batas kata
            # yang dijaga: `pinCode` camelCase (15), `credentials`
            # jamak (16) dan `pin_code` snake_case (17) WAJIB menembak.
            "class SensLog {",
            "    fun a(session: String) = Log.d(\"x\", session)",
            "    fun b(authHeader: String) = Log.d(\"x\", \"auth=\" + authHeader)",
            "    fun c(apiKey: String) = Log.d(\"x\", apiKey)",
            "    fun d(api_key: String) = Log.d(\"x\", api_key)",
            "    fun e() = Log.d(\"x\", StoragePrefs.serverSessionSecret(ctx))",
            "    fun f() = Log.d(\"x\", \"mulai unduhan baru\")",
            "    fun g(author: String) = Log.d(\"x\", author)",
            "    fun h(authority: String) = Log.d(\"x\", authority)",
            "    fun i(mapping: String) = Log.d(\"x\", mapping)",
            "    fun j(shipping: String) = Log.d(\"x\", shipping)",
            "    fun k(secretary: String) = Log.d(\"x\", secretary)",
            "    fun l(tokenize: String) = Log.d(\"x\", tokenize)",
            "    fun m(authorName: String) = Log.d(\"x\", \"author=\" + authorName)",
            "    fun n(pinCode: String) = Log.d(\"x\", pinCode)",
            "    fun o(credentials: String) = Log.d(\"x\", credentials)",
            "    fun p(pin_code: String) = Log.d(\"x\", pin_code)",
            "}",
        ],
        Path("sample_senslog_1983.kt"): [
            # Sink log/stdout buta (issue #1983): `Log.wtf` (baris 2),
            # `Log.println` (3), `println` telanjang (4),
            # `System.out.println` (5), `System.err.println` (6),
            # `print` telanjang (7) dan `System.out.print` (8) atas
            # token dulu lolos total — kini WAJIB menembak. Baris 9-10
            # (sink baru tanpa pengenal sensitif) wajib bersih; baris
            # 11 (`writer.println`, pemanggilan metode atas stream)
            # dan 12 (`myprintln`) wajib bersih — keduanya di luar
            # cakupan aturan ini. Baris 13-14 (`Log.wtf` terbungkus
            # formatter) wajib menembak di baris awalnya lewat
            # lintasan multi-baris.
            "class SensLog1983 {",
            "    fun a(token: String) = Log.wtf(\"x\", token)",
            "    fun b(token: String) = Log.println(Log.ASSERT, \"x\", token)",
            "    fun c(token: String) { println(token) }",
            "    fun d(token: String) { System.out.println(token) }",
            "    fun e(token: String) { System.err.println(token) }",
            "    fun f(token: String) { print(token) }",
            "    fun g(token: String) { System.out.print(token) }",
            "    fun h() { println(\"mulai unduhan baru\") }",
            "    fun i() = Log.wtf(\"x\", \"ok\")",
            "    fun j(token: String) { writer.println(token) }",
            "    fun k(token: String) { myprintln(token) }",
            "    fun l(token: String) = Log.wtf(",
            "        token)",
            "}",
        ],
        Path("sample_senslog_1997.kt"): [
            # Ejaan kunci akses/passwd buta (issue #1997): `accessKey`
            # (baris 2), `passwd` (3), `access_key` (4), `accesskey`
            # (5), `ACCESS_KEY` (6), `passwds` jamak (7) dan
            # `passwdHash` camelCase (8) dulu lolos total — kini WAJIB
            # menembak. Baris 9 (`bearerToken`) sudah tertangkap pola
            # lama lewat `token` dan wajib tetap menembak; Log polos
            # (baris 10) dan `author` (11, penjaga #1977) wajib
            # bersih. `sessionCount` TIDAK ada di fixture ini: dulu
            # false positive (residu R1 Area 7) — kini dibebaskan
            # (issue #2024) dan dikunci di `sample_senslog_2024.kt`.
            "class SensLog1997 {",
            "    fun a(accessKey: String) = Log.d(\"x\", accessKey)",
            "    fun b(passwd: String) = Log.d(\"x\", passwd)",
            "    fun c(access_key: String) = Log.d(\"x\", access_key)",
            "    fun d(accesskey: String) = Log.d(\"x\", accesskey)",
            "    fun e() = Log.d(\"x\", ACCESS_KEY)",
            "    fun f(passwds: String) = Log.d(\"x\", passwds)",
            "    fun g(passwdHash: String) = Log.d(\"x\", passwdHash)",
            "    fun h(bearerToken: String) = Log.d(\"x\", bearerToken)",
            "    fun i() = Log.d(\"x\", \"mulai unduhan baru\")",
            "    fun j(author: String) = Log.d(\"x\", author)",
            "}",
        ],
        Path("sample_senslog_2024.kt"): [
            # False positive residu #1997 (issue #2024): penghitung
            # sesi/auth bukan rahasia — `sessionCount` (baris 2),
            # `authCount` (3), `sessionSize` (4), `authLength` (5),
            # `session_count` snake_case (6), `SESSION_COUNT`
            # konstanta (7) dan `sessionCounts` jamak (8) WAJIB
            # bersih. Penjaga regresi: `sessionSecret` (9),
            # `authHeader` (10), `session` polos (11) dan
            # `sessionCounter` (12, bukan sufiks eksak) WAJIB tetap
            # menembak.
            "class SensLog2024 {",
            "    fun a(n: Int) = Log.d(\"x\", sessionCount)",
            "    fun b(n: Int) = Log.d(\"x\", authCount)",
            "    fun c(n: Int) = Log.d(\"x\", sessionSize)",
            "    fun d(n: Int) = Log.d(\"x\", authLength)",
            "    fun e(n: Int) = Log.d(\"x\", session_count)",
            "    fun f(n: Int) = Log.d(\"x\", SESSION_COUNT)",
            "    fun g(n: Int) = Log.d(\"x\", sessionCounts)",
            "    fun h(s: String) = Log.d(\"x\", sessionSecret)",
            "    fun i(s: String) = Log.d(\"x\", authHeader)",
            "    fun j(s: String) = Log.d(\"x\", session)",
            "    fun k(s: String) = Log.d(\"x\", sessionCounter)",
            "}",
        ],
        Path("sample_senslog_2045.kt"): [
            # Pengecualian hitung timpang (issue #2045): penghitung
            # token/pin/secret dan saudaranya bukan rahasia —
            # `tokenCount` (baris 2), `pinCount` (3), `secretCount`
            # (4), `credentialCount` (5), `passwordCount` (6),
            # `tokenLength` (7), `tokenSize` (8), `apiKeyCount` (9),
            # `accessKeyCount` (10), `TOKEN_COUNT` konstanta (11),
            # `secretLength` (12), `pinSize` (13), `token_count`
            # snake_case (14), `tokenCounts` jamak (15),
            # `api_key_count` (16), `ACCESS_KEY_COUNT` (17),
            # `passwordSize` (18), `credentialLength` (19) dan
            # `passwdCount` (20) WAJIB bersih — cerminan pengecualian
            # #2024 yang kini berlaku untuk semua cabang. Penjaga
            # regresi: `token` polos (21), `tokenSecret` (22),
            # `tokenValue` (23), `tokenCounter` (24) dan
            # `tokenCountdown` (25, bukan sufiks eksak), `pinHash`
            # (26), `secretKey` (27), `apiKey` (28) dan
            # `accessKeyId` (29) WAJIB tetap menembak.
            "class SensLog2045 {",
            "    fun a(n: Int) = Log.d(\"x\", tokenCount)",
            "    fun b(n: Int) = Log.d(\"x\", pinCount)",
            "    fun c(n: Int) = Log.d(\"x\", secretCount)",
            "    fun d(n: Int) = Log.d(\"x\", credentialCount)",
            "    fun e(n: Int) = Log.d(\"x\", passwordCount)",
            "    fun f(n: Int) = Log.d(\"x\", tokenLength)",
            "    fun g(n: Int) = Log.d(\"x\", tokenSize)",
            "    fun h(n: Int) = Log.d(\"x\", apiKeyCount)",
            "    fun i(n: Int) = Log.d(\"x\", accessKeyCount)",
            "    fun j(n: Int) = Log.d(\"x\", TOKEN_COUNT)",
            "    fun k(n: Int) = Log.d(\"x\", secretLength)",
            "    fun l(n: Int) = Log.d(\"x\", pinSize)",
            "    fun m(n: Int) = Log.d(\"x\", token_count)",
            "    fun n(n: Int) = Log.d(\"x\", tokenCounts)",
            "    fun o(n: Int) = Log.d(\"x\", api_key_count)",
            "    fun p(n: Int) = Log.d(\"x\", ACCESS_KEY_COUNT)",
            "    fun q(n: Int) = Log.d(\"x\", passwordSize)",
            "    fun r(n: Int) = Log.d(\"x\", credentialLength)",
            "    fun s(n: Int) = Log.d(\"x\", passwdCount)",
            "    fun t(s: String) = Log.d(\"x\", token)",
            "    fun u(s: String) = Log.d(\"x\", tokenSecret)",
            "    fun v(s: String) = Log.d(\"x\", tokenValue)",
            "    fun w(s: String) = Log.d(\"x\", tokenCounter)",
            "    fun x(s: String) = Log.d(\"x\", tokenCountdown)",
            "    fun y(s: String) = Log.d(\"x\", pinHash)",
            "    fun z(s: String) = Log.d(\"x\", secretKey)",
            "    fun aa(s: String) = Log.d(\"x\", apiKey)",
            "    fun ab(s: String) = Log.d(\"x\", accessKeyId)",
            "}",
        ],
        Path("sample_senslog_2095.kt"): [
            # Kata sensitif di dalam literal string (issue #2095):
            # label teks `"session started"` (baris 2), tag
            # `"auth"` (3) dan `"token=<redacted>"` (4) bukan
            # pengenal yang dibocorkan — WAJIB bersih. Penjaga
            # regresi: interpolasi template `token=$token` (5)
            # dan `token=${token}` (9) adalah kode dan WAJIB tetap
            # menembak, begitu pula label string + variabel asli
            # `"auth=" + authHeader` (6) dan `token` polos (7).
            # `println("password salah")` (8) dan sink di dalam
            # string `val s = "Log.d(x, token)"` (10) WAJIB bersih.
            "class SensLog2095 {",
            "    fun a() = Log.d(TAG, \"session started\")",
            "    fun b() = Log.d(\"auth\", \"ok\")",
            "    fun c() = Log.d(\"x\", \"token=<redacted>\")",
            "    fun d(token: String) = Log.d(\"x\", \"token=$token\")",
            "    fun e(authHeader: String) = Log.d(\"x\", \"auth=\" + authHeader)",
            "    fun f(token: String) = Log.d(\"x\", token)",
            "    fun g() = println(\"password salah\")",
            "    fun h(token: String) = Log.d(\"x\", \"token=${token}\")",
            "    val s = \"Log.d(x, token)\"",
            "}",
        ],
        Path("sample_backtick_2191.kt"): [
            # Pengenal ber-backtick Kotlin (issue #2191, residu
            # #2095): `Log.d(TAG, `token`)` (baris 2, probe 2095a)
            # dan `ProcessBuilder(`sh`)` (baris 4, probe 2095c)
            # dulu lolos total karena blank_literals membblanko
            # backtick sebagai template literal JS untuk semua
            # bahasa — kini WAJIB menembak seperti pengenal biasa.
            # Baris 3 (pengenal biasa, kontrol 2095b) tetap
            # menembak; baris 7 (pemakaian `token` yang
            # dideklarasi ber-backtick di baris 6) wajib menembak.
            # Baris 5 (nama fungsi tes ber-backtick, probe 2095d)
            # wajib bersih — deklarasi tetap diblanko; baris 8
            # (pemanggilan fungsi bernama backtick) wajib bersih
            # — yang dibocorkan hasil panggilannya, bukan namanya.
            # Baris 10 (`ls` ber-backtick yang ditugaskan `"ls"`)
            # wajib bersih — nilainya terbukti bukan shell; baris
            # 12 (`sh` ber-backtick yang ditugaskan `"sh"`) wajib
            # menembak lewat penilaian (bandingkan baris 4 yang
            # menembak fail-closed karena penugasannya baru di
            # baris 11, sesudah pemakaian). Asersi himpunan eksak
            # mengunci keduanya sekaligus, per aturan.
            "class Backtick2191 {",
            "    fun a() = Log.d(TAG, `token`)",
            "    fun b(token: String) = Log.d(TAG, token)",
            "    val pb = ProcessBuilder(`sh`)",
            "    fun `token bocor di log`() = Log.d(TAG, \"ok\")",
            "    val `token` = \"abc\"",
            "    fun d() = Log.d(TAG, `token`)",
            "    fun e() = Log.d(TAG, `token`())",
            "    val `ls` = \"ls\"",
            "    fun f() = ProcessBuilder(`ls`)",
            "    val `sh` = \"sh\"",
            "    fun g() = ProcessBuilder(`sh`)",
            "}",
        ],
        Path("sample_webview_file.kt"): [
            # Setelan file-access WebView (issue #1940): tiga properti
            # + dua setter Java dulu lolos total — baris 2-6 WAJIB
            # menembak. Baris 7-8 (= false eksplisit, seperti
            # WebExtractActivity) wajib bersih; baris 9 (nilai
            # terbungkus formatter) wajib menembak di baris awalnya
            # lewat lintasan multi-baris.
            "class WebFile {",
            "    fun a(s: WebSettings) { s.allowUniversalAccessFromFileURLs = true }",
            "    fun b(s: WebSettings) { s.allowFileAccessFromFileURLs = true }",
            "    fun c(s: WebSettings) { s.allowFileAccess = true }",
            "    fun d(s: WebSettings) { s.setAllowUniversalAccessFromFileURLs(true) }",
            "    fun e(s: WebSettings) { s.setAllowFileAccess(true) }",
            "    fun f(s: WebSettings) { s.allowFileAccess = false }",
            "    fun g(s: WebSettings) { s.allowUniversalAccessFromFileURLs = false }",
            "    fun h(s: WebSettings) { s.allowFileAccess =",
            "        true }",
            "}",
        ],
        Path("sample_extpath.kt"): [
            # Sink + sumber buta (issue #1941): `FileInputStream`/
            # `FileOutputStream`/`RandomAccessFile` dari `parms[`
            # (baris 2, 5, 6), `File(session.uri)` (baris 3),
            # `Files.readAllBytes(Path.of(...))` (baris 4),
            # `Files.newInputStream(Paths.get(...))` (baris 7),
            # `getQueryParameter` (baris 8), `queryParameterString`
            # (baris 9) dan `getParameters()` (baris 10) dulu lolos
            # total — kini WAJIB menembak. Baris 11-14 wajib bersih:
            # path sah tanpa sumber (11), stream atas berkas yang
            # sudah divalidasi (12), oracle `Files.exists` (13) dan
            # `session.uri` tanpa sink berkas (14). Baris 15-16
            # (sink terbungkus formatter) wajib menembak di baris
            # awalnya lewat lintasan multi-baris. Baris 17-19
            # (issue #1982, residu #1941): `FileReader`/`FileWriter`
            # dari `parms[` dan `File(uri.path + url)` dulu lolos
            # total — kini WAJIB menembak. Baris 20-21 wajib bersih:
            # `FileReader` atas berkas tervalidasi (20) dan
            # `FileWriter` atas `File(cacheDir, ...)` (21).
            # Oracle lewat Path.of/Paths.get (issue #2100): baris
            # 22-25 wajib bersih — `Files.exists`/`isDirectory`/
            # `notExists`/`isRegularFile` atas `Path.of`/`Paths.get`
            # dari `parms[` adalah cek oracle, bukan buka berkas
            # (dulu menembak lewat `Path.of`). Baris 26 wajib
            # menembak: oracle + sink baca nyata di baris yang
            # sama — penjaga hanya membebaskan sink di dalam
            # oracle, bukan satu baris penuh.
            "class ExtPath {",
            "    fun a() = FileInputStream(parms[\"f\"])",
            "    fun b(session: IHTTPSession) = File(session.uri)",
            "    fun c() = Files.readAllBytes(Path.of(parms[\"f\"]))",
            "    fun d() = FileOutputStream(parms[\"f\"])",
            "    fun e() = RandomAccessFile(parms[\"f\"], \"rw\")",
            "    fun f() = Files.newInputStream(Paths.get(parms[\"f\"]))",
            "    fun g(uri: Uri) = File(uri.getQueryParameter(\"f\"))",
            "    fun h(session: IHTTPSession) = File(session.queryParameterString)",
            "    fun i(session: IHTTPSession) = File(session.getParameters()[\"f\"]?.firstOrNull())",
            "    fun j(cacheDir: File) = File(cacheDir, \"data.db\")",
            "    fun k(validated: File) = FileInputStream(validated)",
            "    fun l() = Files.exists(Paths.get(\"static\"))",
            "    fun m(session: IHTTPSession) = session.uri",
            "    fun n() = FileInputStream(",
            "        parms[\"f\"])",
            "    fun o() = FileReader(parms[\"f\"])",
            "    fun p() = FileWriter(parms[\"f\"])",
            "    fun q(uri: Uri, url: String) = File(uri.path + url)",
            "    fun r(validated: File) = FileReader(validated)",
            "    fun s(cacheDir: File) = FileWriter(File(cacheDir, \"x\"))",
            "    fun t() = Files.exists(Path.of(parms[\"f\"]))",
            "    fun u() = Files.isDirectory(Paths.get(parms[\"f\"]))",
            "    fun v() = Files.notExists(Path.of(parms[\"f\"]))",
            "    fun w() = Files.isRegularFile(Path.of(parms[\"f\"]))",
            "    fun x() = if (Files.exists(Path.of(parms[\"f\"]))) Files.readAllBytes(Path.of(parms[\"f\"])) else byteArrayOf()",
            "}",
        ],
        Path("sample_sql_query.kt"): [
            # Sink query() buta (issue #1981): seleksi gabungan di
            # `SQLiteDatabase.query` (baris 2, bentuk persis probe
            # audit p1.kt:13) dan `ContentResolver.query` (baris 3)
            # plus interpolasi `${}` (baris 4) dulu lolos total — kini
            # WAJIB menembak; baris 5-6 (panggilan terbungkus
            # formatter) wajib menembak di baris awalnya lewat
            # lintasan multi-baris. Baris 7-9 wajib bersih: seleksi
            # variabel berparameter (7, bentuk hidup
            # HttpControlServer.kt:2553), seleksi `null` (8), dan
            # seleksi `?` + args (9). Baris 10 (rawQuery lama) tetap
            # menembak — penjaga regresi alternasi.
            "class SqlQuery {",
            "    fun a(db: SQLiteDatabase, u: String) = db.query(\"t\", null, \"u='\" + u + \"'\", null, null, null, null)",
            "    fun b(r: ContentResolver, uri: Uri, u: String) = r.query(uri, null, \"u='\" + u + \"'\", null, null)",
            "    fun c(db: SQLiteDatabase, u: String) = db.query(\"t\", null, \"u='${u}'\", null, null, null, null)",
            "    fun d(db: SQLiteDatabase, u: String) = db.query(",
            "        \"t\", null, \"u='\" + u + \"'\", null, null, null, null)",
            "    fun e(r: ContentResolver, c: Uri, p: Array<String>, s: String, a: Array<String>) = r.query(c, p, s, a, null)",
            "    fun f(r: ContentResolver, uri: Uri, p: Array<String>) = r.query(uri, p, null, null, null)",
            "    fun g(db: SQLiteDatabase, u: String) = db.query(\"t\", null, \"u = ?\", arrayOf(u), null, null, null)",
            "    fun h(db: SQLiteDatabase, u: String) = db.rawQuery(\"SELECT * FROM t WHERE u = '\" + u, null)",
            # Sink delete()/update() buta (issue #2020): whereClause
            # gabungan di `SQLiteDatabase.delete` (baris 11),
            # `SQLiteDatabase.update` (baris 12),
            # `ContentResolver.delete` dengan interpolasi (baris 13),
            # dan delete terbungkus formatter (baris 14-15, wajib
            # menembak di baris awalnya lewat lintasan multi-baris)
            # dulu lolos total — kini WAJIB menembak. Baris 16-18
            # wajib bersih: whereClause `?` + args (16), whereClause
            # `null` (17), dan gabungan dua literal (18, bentuk hidup
            # FileSaver.kt:726 `IS_PENDING + "=1"` — konstanta, bukan
            # input luar). Baris 19-22 wajib bersih: `File.delete()`
            # tanpa argumen yang diikuti `+=` di pernyataan yang sama
            # (bentuk hidup StorageCleanup.kt:87). Baris 24 wajib
            # bersih: deklarasi `fun delete(` bukan panggilan.
            "    fun i(db: SQLiteDatabase, id: String) = db.delete(\"t\", \"id=\" + id, null)",
            "    fun j(db: SQLiteDatabase, id: String, v: ContentValues) = db.update(\"t\", v, \"id=\" + id, null)",
            "    fun k(r: ContentResolver, uri: Uri, id: String) = r.delete(uri, \"id=${id}\", null)",
            "    fun l(db: SQLiteDatabase, id: String) = db.delete(",
            "        \"t\", \"id=\" + id, null)",
            "    fun m(db: SQLiteDatabase, id: String) = db.delete(\"t\", \"id=?\", arrayOf(id))",
            "    fun n(db: SQLiteDatabase, v: ContentValues) = db.update(\"t\", v, null, null)",
            "    fun o(db: SQLiteDatabase) = db.delete(\"t\", \"a\" + \"=1\", null)",
            "    fun p(f: File, size: Long): Long {",
            "        var freed = 0L",
            "        if (f.delete()) freed += size",
            "        return freed",
            "    }",
            "    fun delete(t: String, w: String) = t + w",
            # Interpolasi `$var` telanjang (issue #2094): keempat
            # bentuk probe audit (rawQuery/delete/query/execSQL
            # dengan `$id`) plus `$user.name` (baris 33) dulu lolos
            # total — kini WAJIB menembak. Baris 29-30 (delete
            # terbungkus formatter dengan `$id` di baris lanjutan)
            # dulu WAJIB BERSIH sebagai residu yang dikunci, kini
            # WAJIB MENEMBAK di baris awalnya (issue #2120):
            # lintasan khusus _temuan_sql_interpolasi_terbungkus
            # memindai argumen sadar-string, jadi atom kutip pola
            # rentang tak lagi menelan interpolasi di baris
            # lanjutan. Baris 31-32 wajib bersih: dolar escape
            # `\$id` (literal, bukan interpolasi) dan `$5` (dolar
            # diikuti angka, bukan nama variabel).
            # Interpolasi terbungkus (issue #2120): skenario
            # pemicu issue — rawQuery terbungkus dengan `$id`
            # (baris 34-36) dan `${id}` (baris 37-39) di baris
            # lanjutan — WAJIB menembak di baris awal panggilan.
            # Baris 40-41 (delete terbungkus berparameter `?`),
            # 42-44 (rawQuery terbungkus tanpa interpolasi),
            # 45-46 (delete terbungkus dengan `\$id` escape), dan
            # 47-48 (delete terbungkus dengan `$5`) wajib bersih.
            # Baris 49-50 (execSQL terbungkus, string mentah
            # tiga-kutip dengan `$id`) WAJIB menembak. Baris 51
            # (delete sebaris dengan `\\$id` — backslash ganda
            # lalu interpolasi) WAJIB menembak: residu lama #2094
            # yang ditekan lookbehind regex ikut tertutup lintasan
            # khusus ini. Rujukan konstanta (issue #2120): baris
            # 52-53 (query terbungkus dengan
            # `${MediaStore.MediaColumns.RELATIVE_PATH} = ?` —
            # bentuk hidup di tiga situs app code), 54 (bentuk
            # sebaris yang sama dengan `DATE_MODIFIED`), 55
            # (`$LIMIT` telanjang), dan 56 (`$MediaStore...
            # .DATE_MODIFIED` telanjang berantai) wajib bersih —
            # yang diinterpolasi hanya nama konstanta framework.
            # Baris 57-59 (rawQuery terbungkus dengan
            # `${user.name}` — segmen akhir berhuruf kecil, bukan
            # konstan) WAJIB menembak di baris awal panggilan.
            "    fun q(db: SQLiteDatabase, id: String) = db.rawQuery(\"SELECT * FROM t WHERE id=$id\", null)",
            "    fun r(db: SQLiteDatabase, id: String) = db.delete(\"t\", \"id=$id\", null)",
            "    fun s(db: SQLiteDatabase, id: String) = db.query(\"t\", null, \"id=$id\", null, null, null, null)",
            "    fun t(db: SQLiteDatabase, id: String) = db.execSQL(\"DELETE FROM t WHERE id=$id\")",
            "    fun u(db: SQLiteDatabase, id: String) = db.delete(",
            "        \"t\", \"id=$id\", null)",
            "    fun v(db: SQLiteDatabase, id: String) = db.delete(\"t\", \"id=\\$id\", null)",
            "    fun w(db: SQLiteDatabase) = db.delete(\"t\", \"harga=$5\", null)",
            "    fun y(db: SQLiteDatabase, user: User) = db.rawQuery(\"SELECT * FROM t WHERE u=$user.name\", null)",
            "    fun z1(db: SQLiteDatabase, id: String) = db.rawQuery(",
            "        \"SELECT * FROM t WHERE id=$id\",",
            "        null)",
            "    fun z2(db: SQLiteDatabase, id: String) = db.rawQuery(",
            "        \"SELECT * FROM t WHERE id=${id}\",",
            "        null)",
            "    fun z3(db: SQLiteDatabase, id: String) = db.delete(",
            "        \"t\", \"id=?\", arrayOf(id))",
            "    fun z4(db: SQLiteDatabase) = db.rawQuery(",
            "        \"SELECT * FROM t\",",
            "        null)",
            "    fun z5(db: SQLiteDatabase, id: String) = db.delete(",
            "        \"t\", \"id=\\$id\", null)",
            "    fun z6(db: SQLiteDatabase) = db.delete(",
            "        \"t\", \"harga=$5\", null)",
            "    fun z7(db: SQLiteDatabase, id: String) = db.execSQL(",
            "        \"\"\"DELETE FROM t WHERE id=$id\"\"\")",
            "    fun z8(db: SQLiteDatabase, id: String) = db.delete(\"t\", \"id=\\\\$id\", null)",
            "    fun z9(r: ContentResolver, uri: Uri, folder: String) = r.query(",
            "        uri, null, \"${MediaStore.MediaColumns.RELATIVE_PATH} = ?\", arrayOf(folder), null)",
            "    fun zA(r: ContentResolver, uri: Uri) = r.query(uri, null, \"${MediaStore.MediaColumns.DATE_MODIFIED} = ?\", arrayOf(\"a\"), null)",
            "    fun zB(db: SQLiteDatabase) = db.rawQuery(\"SELECT * FROM t LIMIT $LIMIT\", null)",
            "    fun zC(db: SQLiteDatabase) = db.rawQuery(\"SELECT * FROM t ORDER BY $MediaStore.MediaColumns.DATE_MODIFIED\", null)",
            "    fun zD(db: SQLiteDatabase, user: User) = db.rawQuery(",
            "        \"SELECT * FROM t WHERE u=${user.name}\",",
            "        null)",
            # Seleksi di variabel (issue #2188, residu #2120):
            # `val q = "SELECT ... $id"` + `db.rawQuery(q, null)`
            # (baris 62, pemicu issue probe 2120h), `val w = "id="
            # + id` + `db.delete("t", w, null)` (baris 70), dan
            # alias satu lompatan `val t = s` atas `s = "id=$id"`
            # (baris 75) dulu lolos total — kini WAJIB menembak di
            # baris panggilan sinknya. Baris 66 (bentuk hidup
            # HttpControlServer.kt: `selection` interpolasi
            # konstanta `LIKE ?` + `escapeLike` di argumen) dan
            # baris 79 (seleksi variabel berparameter `?`) wajib
            # bersih — asersi himpunan eksak yang sama mengunci
            # ketiganya sekaligus.
            "    fun zE(db: SQLiteDatabase, id: String) {",
            "        val q = \"SELECT * FROM t WHERE id = $id\"",
            "        db.rawQuery(q, null)",
            "    }",
            "    fun zF(r: ContentResolver, uri: Uri, folder: String) {",
            "        val selection = \"${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ? ESCAPE '\\\\'\"",
            "        r.query(uri, null, selection, arrayOf(folder), null)",
            "    }",
            "    fun zG(db: SQLiteDatabase, id: String) {",
            "        val w = \"id=\" + id",
            "        db.delete(\"t\", w, null)",
            "    }",
            "    fun zH(db: SQLiteDatabase, id: String) {",
            "        val s = \"id=$id\"",
            "        val t = s",
            "        db.delete(\"t\", t, null)",
            "    }",
            "    fun zI(r: ContentResolver, uri: Uri) {",
            "        val selection = \"u = ?\"",
            "        r.query(uri, null, selection, arrayOf(\"x\"), null)",
            "    }",
            "}",
        ],
        Path("sample_sql_2215.kt"): [
            # Perakitan lewat formatter (issue #2215): String.format
            # dengan penentu + argumen (baris 2-3), terbungkus
            # formatter (baris 7-8, wajib menembak di baris awal
            # panggilan), dan lewat variabel (baris 9-11, wajib
            # menembak di baris panggilan sinknya) dulu lolos total
            # — kini WAJIB menembak. Baris 4 (tanpa penentu), 5
            # (penentu tanpa argumen), 6 (gabungan dua literal), dan
            # 13-15 (variabel tanpa penentu/argumen) wajib bersih.
            "class SqlFormat {",
            "    fun a(db: SQLiteDatabase, id: String) = db.rawQuery(String.format(\"SELECT * FROM t WHERE id=%s\", id), null)",
            "    fun b(db: SQLiteDatabase, id: String) = db.rawQuery(String.format(\"SELECT * FROM t WHERE id=%d\", id), null)",
            "    fun c(db: SQLiteDatabase, id: String) = db.rawQuery(String.format(\"SELECT * FROM t WHERE id=1\", id), null)",
            "    fun d(db: SQLiteDatabase, id: String) = db.rawQuery(String.format(\"SELECT * FROM t WHERE id=%s\"), null)",
            "    fun e(db: SQLiteDatabase, id: String) = db.rawQuery(\"SELECT * FROM t WHERE id=\" + \"1\", null)",
            "    fun f(db: SQLiteDatabase, id: String) = db.rawQuery(",
            "        String.format(\"SELECT * FROM t WHERE id=%s\", id), null)",
            "    fun g(db: SQLiteDatabase, id: String) {",
            "        val q = String.format(\"SELECT * FROM t WHERE id=%s\", id)",
            "        db.rawQuery(q, null)",
            "    }",
            "    fun h(db: SQLiteDatabase, id: String) {",
            "        val q = String.format(\"SELECT * FROM t WHERE id=%s\")",
            "        db.rawQuery(q, null)",
            "    }",
            "}",
        ],
        Path("sample_sql_2215.py"): [
            # Perakitan %-format di Python (issue #2215): aturan
            # sql_injection_sink hanya Kotlin/Java, sehingga
            # `"...%s" % (...)` di berkas .py lolos total — kini
            # WAJIB menembak (baris 1, 3, 4, 8). Baris 2
            # (berparameter, tanpa operator `%`), 5 (tanpa penentu),
            # 6 (`%` di akhir string tanpa konversi), dan 7 (`%%`
            # = persen literal) wajib bersih.
            "cursor.execute(\"SELECT * FROM t WHERE id=%s\" % (id,))",  # audit-ignore: sql_injection_sink
            "cursor.execute(\"SELECT * FROM t WHERE id=%s\", (id,))",
            "db.query(\"SELECT * FROM t WHERE id=%s\" % id)",  # audit-ignore: sql_injection_sink
            "cursor.execute(\"SELECT * FROM t WHERE id=%d\" % 5)",  # audit-ignore: sql_injection_sink
            "cursor.execute(\"SELECT * FROM t WHERE id=1\")",
            "cursor.execute(\"SELECT * FROM t WHERE x=100%\")",
            "cursor.execute(\"SELECT * FROM t WHERE id=%%s\" % (id,))",
            "cursor.executemany(\"INSERT INTO t VALUES (%s)\" % (v,))",  # audit-ignore: sql_injection_sink
        ],
        Path("sample_sql_2223.kt"): [
            # Seleksi lewat parameter fungsi + sufiks situs panggil
            # + RHS multi-baris (issue #2223): baris 3, 6, 11, 15,
            # 19, 33, 37, 40 WAJIB menembak sql_injection_sink —
            # param flow dengan interpolasi (3, 40 — yang kedua
            # dua parameter, `sel` di posisi 1), sufiks literal
            # di situs panggil (6), RHS multi-baris dengan `+` di
            # ujung baris (11) dan di awal baris berikut (33),
            # kontrol `w + other` (15) dan `w` telanjang (19),
            # serta argumen berkurung `(w)` (37). Baris lain wajib
            # bersih — definisi fungsi itu sendiri (2, 22, 39),
            # seleksi berparameter `?` (21, 23), sufiks atas
            # variabel aman (26), dan residu yang dikunci: aliran
            # lewat `return` fungsi (28-29 — `buat(id)` di sink
            # tetap bersih).
            "class SqlParam2223 {",
            "    fun q(sel: String) { db.rawQuery(sel, null) }",
            "    fun main1() { q(\"SELECT * FROM t WHERE id=$id\") }",
            "    fun main2() {",
            "        val w = \"id=\" + id",
            "        db.delete(\"t\", w + \" AND x=1\", null)",
            "    }",
            "    fun main3() {",
            "        val w = \"id=\" +",
            "            id",
            "        db.delete(\"t\", w, null)",
            "    }",
            "    fun main4() {",
            "        val w = \"id=\" + id",
            "        db.delete(\"t\", w + other, null)",
            "    }",
            "    fun main5() {",
            "        val w = \"id=\" + id",
            "        db.delete(\"t\", w, null)",
            "    }",
            "    fun main6(db: SQLiteDatabase) { db.rawQuery(\"SELECT * FROM t WHERE id=?\", null) }",
            "    fun q2(sel: String) { db.delete(\"t\", sel, null) }",
            "    fun main7() { q2(\"SELECT * FROM t WHERE id=?\") }",
            "    fun main8() {",
            "        val table = \"users\"",
            "        db.delete(\"t\", table + \" AND x=1\", null)",
            "    }",
            "    fun buat(id: String) = \"SELECT * FROM t WHERE id=$id\"",
            "    fun main9() { db.rawQuery(buat(id), null) }",
            "    fun main10() {",
            "        val w = \"id=\"",
            "            + id",
            "        db.delete(\"t\", w, null)",
            "    }",
            "    fun main11() {",
            "        val w = \"id=\" + id",
            "        db.delete(\"t\", (w), null)",
            "    }",
            "    fun main12(db: SQLiteDatabase, sel: String) { db.rawQuery(sel, null) }",
            "    fun main13() { main12(db, \"SELECT * FROM t WHERE id=$id\") }",
            "}",
        ],
        Path("sample_strparen.kt"): [
            # Regresi issue #254: kurung/titik-koma DI DALAM string tidak
            # boleh mengubah rentang multi-baris — "(" di string menelan
            # token pernyataan berikut (FP), "(" tak berpasangan menutupi
            # bocoran asli, dan ";" di string memutus rentang (FN).
            "class StrParen {",
            "    fun a() = Log.d(\"x (\", a)",
            "    fun b() = token",
            "    fun leak() = Log.d(\"tag (\",",
            "        token)",
            "    fun leak2() = Log.d(\"a;b\",",
            "        secret)",
            "}",
        ],
        Path("sample_comment.kt"): [
            # Regresi issue #271: tanda petik tiga di dalam komentar TIDAK
            # boleh dianggap membuka string mentah — dengan bug itu sisa
            # berkas diblanko dan bocoran multi-baris di bawahnya lolos.
            "class Komentar {",
            "    // catatan \"\"\" contoh penanda di komentar baris",
            "    /* penanda \"\"\" di komentar blok */",
            "    fun bocor() {",
            "        Log.d(\"tag\",",
            "            token)",
            "    }",
            "    val mentah = \"\"\"isi mentah sah\"\"\"",
            "}",
        ],
        Path("sample_str.kt"): [
            "class Grab {",
            '    val js = "(function(){try{work();}catch(e){}})"',
            "}",
        ],
        Path("sample_catch.kt"): [
            # Regresi issue #509: badan catch berisi komentar saja dan
            # badan kosong multi-baris hanya tertangkap lintasan
            # multi-baris atas teks terblanko; mencabut multiline dari
            # kedua aturan catch wajib menggagalkan self-test. Baris 4
            # berisi kode nyata dan tidak boleh menembak.
            "try { f() } catch (e: Exception) { /* abaikan */ }",
            "try { g() } catch (_: Exception) {",
            "}",
            'try { h() } catch (e: Exception) { Log.w("x", e) }',
        ],
        Path("sample.js"): [
            "// audit-ignore-next: js_dynamic_exec",
            "const value = eval(userInput);",  # audit-ignore: shell_true
            "const capability = new Function('a => a');",
        ],
        Path("sample2.js"): [
            # Marker prosa yang hanya MEMUAT id rule sebagai substring
            # tidak boleh menekan temuan (issue #175).
            "// audit-ignore-next: bukan_js_dynamic_exec_sama_sekali",
            "const other = eval(userInput);",  # audit-ignore: shell_true
        ],
        Path("sample_leak.js"): [
            # Regresi issue #449: penanda polos hanya menekan barisnya
            # SENDIRI; baris tepat sesudahnya wajib tetap terflag.
            # Kekuatan baris-sebelum hanya milik penanda -next.
            "// audit-ignore: js_dynamic_exec",
            "const leaked = eval(userInput);",  # audit-ignore: shell_true
        ],
        Path("sample_multi.js"): [
            # Regresi issue #345 (dikunci oleh #377): sink JS yang dipecah
            # baris formatter HANYA tertangkap lintasan multiline — pola
            # per baris tidak melihat 'eval' + '(' di baris berbeda, dan
            # [^;\n]* dom_xss_source tidak menyeberangi baris. Mencabut
            # multiline dari kedua aturan wajib menggagalkan self-test.
            "const value = eval",
            "    (userInput);",
            "el.innerHTML =",
            "    location.hash;",
        ],
        Path("sample_dyn_2150.js"): [
            # Function() tanpa new (issue #2150, residu pola lama):
            # baris 1 (tanpa `new`) dan 2 (dengan `new`) wajib
            # menembak js_dynamic_exec — keduanya memanggil
            # konstruktor yang sama. Baris 3 (rujukan tanpa `(`),
            # 4 (nama fungsi lain berakhiran Function), dan 5
            # (Function.prototype, tanpa `(` sesudah nama) wajib
            # bersih.
            "const f = Function(userCode);",
            "const g = new Function('a', 'return a;');",
            "const h = Function;",
            "const ok = myFunction(userCode);",
            "Function.prototype.call(f, null);",
        ],
        Path("sample_dyn_2186.js"): [
            # Bentuk tak langsung konstruktor Function (issue #2186):
            # baris 1-11 dan 16-18 WAJIB menembak js_dynamic_exec —
            # kurung siku atas global, `.call`/`.apply`, operator
            # koma, alias destruktur/penugasan, dan kontrol #2150
            # yang sudah bekerja; baris 12-15, 19-20 wajib bersih —
            # `Function.prototype.call`, nama fungsi lain, rujukan
            # tanpa `(`, alias yang ditimpa nilai aman, ekspresi
            # fungsi kecil, dan destruktur dari objek sembarang.
            "const f = window['Function']('return 1');",
            'const g = window["Function"]("return 1");',
            "Function.call(null, 'return 1');",
            "Function.apply(null, ['return 1']);",
            "(0, Function)('return 1');",
            "const {Function: F} = window; F('return 1');",
            "const G = window.Function; G('return 1');",
            "const H = Function; H('return 1');",
            "const f = Function('return 1');",
            "const g = new Function('return 1');",
            "const h = window.Function('return 1');",
            "Function.prototype.call(f, null);",
            "const ok = myFunction(userCode);",
            "const h = Function;",
            "let K = window.Function; K = safeFn; K('x');",
            "const {Function: L} = window; L.call(null, 'return 1');",
            "const M = window['Function']; M('return 1');",
            "const N = globalThis.Function; N('return 1');",
            "setTimeout(function () { tick(); }, 100);",
            "const {Function: P} = obj; P('return 1');",
        ],
        Path("sample_dyn_2217.js"): [
            # Alias `eval` + alias objek global + variabel string
            # timer (issue #2217): baris 1-10 dan 15 WAJIB menembak
            # js_dynamic_exec — alias eval telanjang/destruktur/
            # lewat alias global, variabel string (kutip tunggal,
            # template) sebagai argumen pertama setTimeout/
            # setInterval (termasuk file-wide dari baris 3 ke 4),
            # alias Function lewat alias global, kurung siku dan
            # kontrol #2186, destruktur Function dari alias global;
            # baris 11-14, 16-17 wajib bersih — referensi fungsi,
            # variabel non-string, string kosong, alias yang
            # ditimpa, destruktur dari objek sembarang, dan string
            # yang ditimpa non-string sebelum dipakai.
            "const e = eval; e(userInput);",
            "const {eval: e2} = window; e2(userInput);",
            "const s = 'alert(1)'; setTimeout(s, 100);",
            "setInterval(s, 100);",
            "const w = window; const f = w.Function; f('return 1');",
            "const w2 = window; w2['Function']('return 1');",
            "const e3 = w.eval; e3(userInput);",
            "let s2; s2 = 'alert(1)'; setTimeout(s2, 100);",
            "const t = `alert(1)`; setTimeout(t, 100);",
            "const H = Function; H('return 1');",
            "setTimeout(tick, 1500);",
            "const u = getCode(); setTimeout(u, 100);",
            "const v = ''; setTimeout(v, 100);",
            "let K = eval; K = safeFn; K('x');",
            "const w3 = window; const {Function: F} = w3; F('x');",
            "const o = {}; const {Function: F2} = o; F2('x');",
            "const s3 = 'alert(1)'; s3 = tick; setTimeout(s3, 100);",
        ],
        Path("sample_dyn_2222.js"): [
            # Bentuk tak langsung tambahan (issue #2222): baris
            # 1-18 WAJIB menembak js_dynamic_exec — operator koma
            # atas eval/global (1, 8, 9, 15, 16), `window.Function
            # .call` (2, 17) dan `window.eval.call` (10), kurung
            # siku atas eval (3) dan `.call` sesudahnya (6, 12),
            # `eval.call`/`.bind` telanjang (4, 11), `Function.bind`
            # (5), rantai alias Function/eval (7, 13), dan kontrol
            # `.apply` (14). Baris 19-28 wajib bersih — kontrol
            # #2186 (`Function.prototype.call`, nama fungsi lain,
            # rujukan tanpa `(`, alias ditimpa, ekspresi fungsi
            # kecil, destruktur dari objek sembarang) plus residu
            # yang dikunci: rantai alias objek global (25), angka
            # koma selain 0 (26), `window['function']` huruf kecil
            # (27), dan `F()` sesudah `F = Function('x')` (28-29:
            # baris 28 menembak karena `Function('x')` langsung —
            # kontrol #2150 — tetapi baris 29 `F(...)` wajib bersih,
            # alias dari hasil pemanggilan tak dilacak).
            "(0, eval)('return 1');",
            "window.Function.call(null, 'return 1');",
            "window['eval']('return 1');",
            "eval.call(null, 'return 1');",
            "Function.bind(null, 'return 1');",
            "window['Function'].call(null, 'return 1');",
            "const F = Function; const G = F; G('return 1');",
            "(0, window.Function)('return 1');",
            "(0, window.eval)('return 1');",
            "window.eval.call(null, 'return 1');",
            "eval.bind(null, 'return 1');",
            "window['eval'].call(null, 'return 1');",
            "const e = eval; const f = e; f(userInput);",
            "Function.apply(null, ['return 1']);",
            "(0, eval).call(null, 'return 1');",
            "(0, Function).apply(null, ['return 1']);",
            "globalThis.Function.call(null, 'return 1');",
            "self['eval']('return 1');",
            "Function.prototype.call(f, null);",
            "const ok = myFunction(userCode);",
            "const h = Function;",
            "let K = Function; K = safeFn; K('x');",
            "setTimeout(function () { tick(); }, 100);",
            "const {Function: P} = obj; P('return 1');",
            "const w2 = window; const w3 = w2; w3['Function']('return 1');",
            "(1, eval)('return 1');",
            "window['function']('return 1');",
            "const F = Function('x');",
            "F('return 1');",
        ],
        Path("sample_dyn_2244.js"): [
            # `eval(` di dalam string/komentar (issue #2244): baris
            # 1-4, 10, 12-13 wajib BERSIH — string kutip-ganda (1),
            # kutip-tunggal (2), komentar baris (3), komentar blok
            # (4), template literal backtick (10), string berisi
            # apostrof (12), komentar berisi apostrof (13); baris
            # 5-9 dan 11 WAJIB menembak js_dynamic_exec — `eval`
            # asli (5), `window.eval` (6), `setTimeout` string (7),
            # `eval` asli sesudah string di baris yang sama, baik
            # kutip-ganda (8) maupun kutip-tunggal (9), dan
            # `Function(` asli (11).
            'const s = "eval(userInput)";',
            "const s2 = 'eval(userInput)';",
            "// eval(userInput)",
            "/* eval(userInput) */",
            "eval(userInput);",
            "window.eval(x);",
            'setTimeout("alert(1)", 100);',
            'const t = "eval(userInput)"; eval(t);',
            "const u = 'eval(userInput)'; eval(u);",
            "const v = `eval(userInput)`;",
            "Function(userCode);",
            'const w = "don\'t eval(x)";',
            "// don't use eval(x) here",
        ],
        Path("sample_dyn_2244.html"): [
            # Varian HTML dari issue #2244: baris 2 (string di dalam
            # <script>) wajib bersih, baris 3 (`eval` asli) wajib
            # menembak js_dynamic_exec.
            "<script>",
            'const s = "eval(userInput)";',
            "eval(userInput);",
            "</script>",
        ],
        Path("sample_xss_server.js"): [
            # Aliran data server multi-baris (issue #1708): skenario
            # audit — pencopotan satu escapeHtml di pernyataan
            # innerHTML lintas baris (pola remote.html:3620-3630).
            # Baris 1-2: gabung telanjang `+ it.name` lintas baris.
            "cell.innerHTML =",
            "  '<div class=\"n\">' + it.name + '</div>';",
            # Baris 3: bentuk satu baris yang sama.
            "el.innerHTML = '<b>' + it.fileName + '</b>';",
            # Baris 4: interpolasi template literal.
            "el.innerHTML = `<b>${it.url}</b>`;",
        ],
        Path("sample_xss_safe.js"): [
            # Pasangan aman (issue #1708): field server yang sama tetapi
            # dibungkus pemanggil aman — TIDAK BOLEH menembak.
            "cell.innerHTML =",
            "  '<div class=\"n\">' + escapeHtml(it.name) + '</div>';",
            "box.innerHTML = '<span>' + socialFavicon(it.url) + '</span>';",
            "row.innerHTML = '<span>' + escapeHtml(it.fileName) + '</span>';",
            # Penerima baru #1763 yang dibungkus aman juga wajib bersih.
            "row.innerHTML = '<span>' + escapeHtml(item.name) + '</span>';",
        ],
        Path("sample_xss_server2.js"): [
            # Perluasan penerima/field/bentuk (issue #1763): semua baris
            # WAJIB menembak dom_xss_source — penerima item/part/r,
            # bentuk kurung it['name'], bentuk join array, field error.
            "el.innerHTML = '<b>' + item.name + '</b>';",
            "el.innerHTML = '<b>' + part.label + '</b>';",
            "el.innerHTML = '<b>' + r.path + '</b>';",
            "el.innerHTML = '<b>' + it['name'] + '</b>';",
            "el.innerHTML = ['<b>', item.name].join('');",
            "el.innerHTML = '<b>' + it.error + '</b>';",
            # Penugasan akumulasi (issue #1812): `+=` wajib menembak.
            "el.innerHTML += it.name;",
        ],
        Path("sample_xss_server3.js"): [
            # Penerima generik (issue #1936): penerima di luar daftar
            # lama (`file`/`v`/`err`/`e`/`o`/pengenal lain) dulu lolos
            # semua — baris 1-10 WAJIB menembak (gabung, `+=`,
            # interpolasi ${}, join array, kurung); baris 11-12 yang
            # dibungkus escapeHtml wajib bersih.
            "el.innerHTML = '<b>' + file.name + '</b>';",
            "el.innerHTML = '<b>' + v.name + '</b>';",
            "el.innerHTML = '<b>' + err.message + '</b>';",
            "el.innerHTML = '<b>' + e.message + '</b>';",
            "el.innerHTML = '<b>' + o.label + '</b>';",
            "el.innerHTML = '<b>' + user.title + '</b>';",
            "el.innerHTML += file.name;",
            "el.innerHTML = `<b>${file.name}</b>`;",
            "el.innerHTML = ['<b>', file.name].join('');",
            "el.innerHTML = '<b>' + file['name'] + '</b>';",
            "el.innerHTML = '<b>' + escapeHtml(file.name) + '</b>';",
            "el.innerHTML = '<b>' + escapeHtml(err.message) + '</b>';",
        ],
        Path("sample_xss_1979.js"): [
            # Residu #1936/#1938 (issue #1979): baris 1-10 WAJIB
            # menembak dom_xss_source — penerima bersubskrip
            # (items[i].name, items[i]['description']), field di luar
            # daftar lama (it.description), sink insertAdjacentHTML
            # (argumen telanjang maupun gabung) dan outerHTML (= dan
            # +=); baris 11-13 WAJIB menembak js_dynamic_exec
            # (argumen string setTimeout/setInterval); baris 14-25
            # wajib bersih — escapeHtml, peta ikon statis UI_ICONS,
            # pemanggilan metode (.charAt/.toUpperCase), field
            # numerik (.length), dan referensi fungsi setTimeout.
            "el.innerHTML = '<b>' + items[i].name + '</b>';",
            "el.innerHTML = '<b>' + it.description + '</b>';",
            "el.insertAdjacentHTML('beforeend', it.name);",
            "el.outerHTML = '<b>' + item.name + '</b>';",
            "el.insertAdjacentHTML('beforeend', '<b>' + it.name + '</b>');",
            "el.outerHTML += it.name;",
            "el.innerHTML = '<b>' + items[i]['description'] + '</b>';",
            "el.innerHTML = `<b>${items[0].description}</b>`;",
            "el.innerHTML = ['<b>', items[i].name].join('');",
            "el.insertAdjacentHTML('beforeend', location.hash);",
            "setTimeout('alert(1)', 100);",
            'setInterval("doIt()", 1000);',
            "setTimeout(`run${x}`, 100);",
            "el.innerHTML = '<b>' + escapeHtml(items[i].name) + '</b>';",
            "el.innerHTML = '<b>' + escapeHtml(it.description) + '</b>';",
            "el.insertAdjacentHTML('beforeend', escapeHtml(it.name));",
            "el.outerHTML = '<b>' + escapeHtml(item.name) + '</b>';",
            "el.innerHTML = '<b>' + UI_ICONS.play + '</b>';",
            "el.innerHTML = '<b>' + themeMode.charAt(0).toUpperCase() + '</b>';",
            "el.innerHTML = '<b>' + items.length + '</b>';",
            "el.innerHTML = '<b>statis</b>';",
            "el.insertAdjacentHTML('beforeend', '<b>statis</b>');",
            "setTimeout(tick, 1500);",
            "setTimeout(function () { tick(); }, 100);",
            "setInterval(tickShareLabels, 30000);",
        ],
        Path("sample_xss_2092.js"): [
            # Penugasan langsung (issue #2092): baris 1-7 WAJIB
            # menembak dom_xss_source — field telanjang tepat
            # sesudah `=` polos (titik, kurung, subskrip, outerHTML,
            # gabung `+ ''`, metode atas nilai field); baris 8-17
            # wajib bersih — peta ikon statis, pemanggil aman,
            # literal, variabel perantara, escapeHtml, .length,
            # perbandingan `==`, pemanggilan metode, dan field
            # boolean sebagai kondisi ternary (kasus hidup
            # remote.src.html:6542).
            "el.innerHTML = it.name;",
            "el.innerHTML = it.name + '';",
            "el.outerHTML = it.name;",
            "el.innerHTML = data['name'];",
            "el.innerHTML = items[i].name;",
            "el.innerHTML = it.description;",
            "el.innerHTML = it.name.toUpperCase();",
            "el.innerHTML = ICONS.play;",
            "el.innerHTML = UI_ICONS.play;",
            "el.innerHTML = emptyHtml(x);",
            "el.innerHTML = '<b>statis</b>';",
            "el.innerHTML = html + '</div>';",
            "el.innerHTML = escapeHtml(it.name);",
            "el.innerHTML = it.length;",
            "el.innerHTML == it.name;",
            "el.innerHTML = it.name();",
            "mmMuteBtn.innerHTML = mmVideo.muted ? ICONS.mute : ICONS.sound;",
        ],
        Path("sample_xss_2093.js"): [
            # Rantai opsional/panggilan/pembungkus (issue #2093): baris
            # 1-16 WAJIB menembak dom_xss_source — `?.` (titik dan
            # kurung), hasil pemanggilan, subskrip berantai, pembungkus
            # tak dikenal (String/wrap), dan kombinasinya, di semua
            # bentuk sink (=, +=, insertAdjacentHTML, join, template);
            # baris 17-28 wajib bersih — pemanggil aman (termasuk
            # fmtDate dan pembungkus aman bersarang), pembungkus tanpa
            # field, field numerik (.length), pemanggilan metode, hasil
            # pembungkus sebagai kondisi ternary, dan peta ikon statis.
            "el.innerHTML = '<b>' + x?.name + '</b>';",
            "el.innerHTML = '<b>' + foo().name + '</b>';",
            "el.innerHTML = '<b>' + a[i][j].name + '</b>';",
            "el.innerHTML = '<b>' + String(it.name) + '</b>';",
            "el.innerHTML = '<b>' + wrap(it.name) + '</b>';",
            "el.innerHTML = it?.name;",
            "el.innerHTML = foo().name;",
            "el.innerHTML = a[i][j].name;",
            "el.innerHTML = String(it.name);",
            "el.insertAdjacentHTML('beforeend', it?.name);",
            "el.innerHTML += x?.name;",
            "el.innerHTML = ['<b>', foo().name].join('');",
            "el.innerHTML = '<b>' + foo().bar.name + '</b>';",
            "el.innerHTML = '<b>' + a[i][j]['name'] + '</b>';",
            "el.innerHTML = '<b>' + x?.['name'] + '</b>';",
            "el.innerHTML = `<b>${foo().name}</b>`;",
            "el.innerHTML = '<b>' + escapeHtml(x?.name) + '</b>';",
            "el.innerHTML = '<b>' + escapeHtml(foo().name) + '</b>';",
            "el.innerHTML = '<b>' + fmtDate(it.modified) + '</b>';",
            "el.innerHTML = '<b>' + escapeHtml(String(it.name)) + '</b>';",
            "el.innerHTML = '<b>' + String(escapeHtml(it.name)) + '</b>';",
            "el.innerHTML = '<b>' + wrap(escapeHtml(it.name)) + '</b>';",
            "el.innerHTML = '<b>' + String(x) + '</b>';",
            "el.innerHTML = '<b>' + x?.length + '</b>';",
            "el.innerHTML = '<b>' + foo().name() + '</b>';",
            "el.innerHTML = it?.length;",
            "el.innerHTML = '<b>' + (fsIsNew(it.name) ? '<span>NEW</span>' : '') + '</b>';",
            "el.innerHTML = '<b>' + UI_ICONS.play + '</b>';",
        ],
        Path("sample_xss_2119.js"): [
            # Nilai ternary + alias variabel (issue #2119, residu
            # #2092/#2093): baris 1-15 WAJIB menembak
            # dom_xss_source — field sebagai nilai cabang ternary
            # (then/else, dalam kurung, `?.`, `??`), outerHTML/`+=`,
            # dan alias satu tingkat (utuh, gabung `+`, berkurung,
            # rantai metode string di RHS alias, alias satu
            # lompatan, alias bertenari, alias ber-`||`); baris 14
            # (`it.name + ''`) ikut menembak sejak #2148 (gabung
            # literal kosong). Baris 16-27 wajib bersih — ternary
            # bercabang konstanta/ICONS, alias berisi
            # konstanta/skeleton statis/pemanggil aman, alias yang
            # ditimpa konstanta, field sebagai kondisi ternary,
            # `.length`.
            "el.innerHTML = cond ? it.name : '';",
            "el.innerHTML = cond ? '' : it.name;",
            "el.innerHTML = '<b>' + (cond ? it.name : '');",
            "el.innerHTML = cond ? it?.name : '';",
            "el.innerHTML = x ?? it.name;",
            "el.outerHTML = cond ? it.name : '';",
            "el.innerHTML += cond ? it.name : '';",
            "const nm = it.name; el.innerHTML = nm;",
            "const gb = it.name; el.innerHTML = '<b>' + gb;",
            "const kr = (it.name); el.innerHTML = kr;",
            "const mc = it.name.toUpperCase(); el.innerHTML = mc;",
            "const al = it.name; const bl = al; el.innerHTML = bl;",
            "el.innerHTML = cond ? '' : (it.name);",
            "const cn = it.name + ''; el.innerHTML = cn;",
            "const ol = it.name || 'd'; el.innerHTML = ol;",
            "el.innerHTML = cond ? ICONS.mute : ICONS.sound;",
            "el.innerHTML = cond ? '<b>' : '';",
            "const ks = 'statis'; el.innerHTML = ks;",
            "const sk = '<div><b>x</b></div>'; el.innerHTML = sk;",
            "const am = escapeHtml(it.name); el.innerHTML = am;",
            "const tp = it.name; tp = 'statis'; el.innerHTML = tp;",
            "mmMuteBtn.innerHTML = mmVideo.muted ? ICONS.mute : ICONS.sound;",
            "el.innerHTML = '<b>' + (fsIsNew(it.name) ? '<span>NEW</span>' : '') + '</b>';",
            "const ln = it.length; el.innerHTML = ln;",
            "el.innerHTML = a ? b.name ? 'c' : 'd' : 'e';",
            "const cb = it.name == 'x'; el.innerHTML = cb;",
            "const cd = it.name ? 'a' : 'b'; el.innerHTML = cd;",
        ],
        Path("sample_xss_2148.js"): [
            # Perluasan lintasan #2119 (issue #2148): baris 1-20, 33
            # dan 39 WAJIB menembak dom_xss_source — gabung literal
            # kosong (dua arah, berantai metode), destructuring
            # (polos + rename), template alias, metode lapangan
            # (`slice`/`concat`/`toString`), insertAdjacentHTML
            # (ternary/alias/berkurung), field berkurung sesudah
            # `+`, penimpa di cabang `if`, pemanggil tak dikenal
            # (alias, langsung, ber-field, di insertAdjacentHTML,
            # argumen kedua); baris 21-32 dan 34-36 wajib bersih —
            # idiom angka (`+ ' item'`), `String(x)`, pemanggil
            # aman, argumen bukan-server, penimpa tingkat atas,
            # field sebagai perbandingan/`.length`/terbungkus aman
            # di dalam argumen, destructuring `length`, gabung `+`
            # di RHS alias, konstruktor (`new`), dan penimpa bersih
            # yang LEBIH DANGKAL dari cemarannya (baris 34-36:
            # taint di dalam fungsi dibersihkan penugasan tingkat
            # atas; kebalikannya — penimpa di dalam fungsi atas
            # cemaran tingkat atas, baris 39 — tetap menembak
            # karena fungsi itu mungkin tak jalan).
            "const n = it.name + ''; el.innerHTML = n;",
            "const {name} = it; el.innerHTML = name;",
            "const n = `x${it.name}`; el.innerHTML = n;",
            "const n = it.name.slice(0,3); el.innerHTML = n;",
            "const n = it.name.concat('x'); el.innerHTML = n;",
            "const n = it.name.toString(); el.innerHTML = n;",
            "el.insertAdjacentHTML('beforeend', cond ? it.name : '');",
            "const n = it.name; el.insertAdjacentHTML('beforeend', n);",
            "el.innerHTML = '<b>' + (it.name);",
            "let n = it.name; if (c) { n = ''; } el.innerHTML = n;",
            "const n = getName(it); el.innerHTML = n;",
            "el.innerHTML = getName(it);",
            "el.innerHTML = getName(it.name);",
            "const n = getName(it); el.insertAdjacentHTML('beforeend', n);",
            "const {name: nm} = it; el.innerHTML = nm;",
            "const n = '' + it.name; el.innerHTML = n;",
            "const n = it.name.trim() + ''; el.innerHTML = n;",
            "el.insertAdjacentHTML('beforeend', '<b>' + (it.name));",
            "const n = foo(bar, it.name); el.innerHTML = n;",
            "el.innerHTML = '<b>' + (it.name.toUpperCase());",
            "const meta = it.itemCount + ' item'; el.innerHTML = meta;",
            "const n = String(x); el.innerHTML = n;",
            "const n = fmtDate(it.modified); el.innerHTML = n;",
            "const n = escapeHtml(it.name); el.innerHTML = n;",
            "el.innerHTML = getName(x);",
            "let n = it.name; n = 'statis'; el.innerHTML = n;",
            "const n = getName(it.name == 'x'); el.innerHTML = n;",
            "const n = getName(it.name.length); el.innerHTML = n;",
            "el.innerHTML = getName(escapeHtml(it.name));",
            "const {length} = it; el.innerHTML = length;",
            "const n = 'x' + getName(it); el.innerHTML = n;",
            "el.innerHTML = new Foo(it);",
            "const n = it.name; if (c) { n = it.name; } el.innerHTML = n;",
            "function f() { let w = it.name; }",
            "w = '';",
            "el.innerHTML = w;",
            "let v = it.name;",
            "function g() { v = ''; }",
            "el.innerHTML = v;",
        ],
        Path("sample_xss_2149.js"): [
            # Field numerik/boolean (issue #2149): baris 1-12 WAJIB
            # menembak dom_xss_source — field string (`name`/
            # `title`/`description`/`error`/`message`) di semua
            # bentuk (langsung, gabung, alias, ternary, metode,
            # pemanggil tak dikenal); baris 13-32 wajib bersih —
            # field numerik/boolean (nama eksak, akhiran gabungan,
            # bentuk kurung, `?.length`, `+=`, insertAdjacentHTML,
            # alias + `.length`, argumen pemanggil, alias yang
            # digabung sesudahnya).
            "el.innerHTML = it.name;",
            "el.innerHTML = it.name + '';",
            "const n = it.name; el.innerHTML = n;",
            "el.innerHTML = cond ? it.name : '';",
            "el.innerHTML = it.title;",
            "el.innerHTML = it.description;",
            "el.innerHTML = it.name.toUpperCase();",
            "el.innerHTML = '<b>' + it.name + '</b>';",
            "const n = it.name + ''; el.innerHTML = n;",
            "const n = getName(it); el.innerHTML = n;",
            "el.innerHTML = it.error;",
            "el.innerHTML = it.message;",
            "el.innerHTML = it.count;",
            "el.innerHTML = it.enabled;",
            "el.innerHTML = it.name.length;",
            "el.innerHTML = it.length;",
            "const n = it.enabled; el.innerHTML = n;",
            "el.innerHTML = cond ? it.count : '';",
            "const n = it.count + ''; el.innerHTML = n;",
            "const n = it.count.toString(); el.innerHTML = n;",
            "const {count} = it; el.innerHTML = count;",
            "el.innerHTML = it.total;",
            "el.innerHTML = it.size;",
            "el.innerHTML = it.muted;",
            "el.innerHTML = it['count'];",
            "el.innerHTML = it['name'].length;",
            "el.innerHTML = it.name?.length;",
            "el.innerHTML += it.count;",
            "el.insertAdjacentHTML('beforeend', it.count);",
            "const n = it.name; el.innerHTML = n.length;",
            "el.innerHTML = getName(it.count);",
            "const n = it.count; el.innerHTML = n + '';",
        ],
        Path("sample_xss_2184.js"): [
            # Field boolean konvensi is*/has*/can*/should*/was*
            # (issue #2184): baris 1-4 WAJIB menembak dom_xss_source
            # — field string (`name`) dan field berawalan boolean
            # yang berakhiran sufiks string (`isActiveLabel`,
            # `isActiveText`, `isActiveName`); baris 5-13 wajib
            # bersih — kesembilan field boolean konvensi; baris
            # 14-18 wajib bersih — bentuk yang sama lewat alias,
            # ternary, destructuring, subskrip, dan argumen pemanggil.
            "el.innerHTML = it.name;",
            "el.innerHTML = it.isActiveLabel;",
            "el.innerHTML = it.isActiveText;",
            "el.innerHTML = it.isActiveName;",
            "el.innerHTML = it.isActive;",
            "el.innerHTML = it.isEnabled;",
            "el.innerHTML = it.isDir;",
            "el.innerHTML = it.isFile;",
            "el.innerHTML = it.isHidden;",
            "el.innerHTML = it.hasChildren;",
            "el.innerHTML = it.canEdit;",
            "el.innerHTML = it.shouldShow;",
            "el.innerHTML = it.wasRead;",
            "const n = it.isActive; el.innerHTML = n;",
            "el.innerHTML = cond ? it.isActive : '';",
            "const {isActive} = it; el.innerHTML = isActive;",
            "el.innerHTML = it['isEnabled'];",
            "el.innerHTML = getName(it.isActive);",
        ],
        Path("sample_xss_2185.js"): [
            # Alias array + parameter fungsi (issue #2185): baris
            # 2, 3, 15, 16, 20, 25, 26, 29 WAJIB menembak
            # dom_xss_source — alias lewat indeks array (`a[0]`
            # dari `a = [it.name]`, termasuk elemen alias dan
            # spread) dan parameter fungsi yang diisi argumen sumber
            # di situs panggil (langsung, via alias lokal, cabang
            # ternary, panah); baris lain wajib bersih — elemen
            # numerik, `.length`/`.join` atas array tercemar, kunci
            # subskrip di dalam array, argumen `String(e)`, param
            # yang ditimpa bersih sebelum sink, dan variabel global
            # bernama sama dengan parameter.
            "const a = [it.name];",
            "el.innerHTML = a[0];",
            "function isi(el, html) { el.innerHTML = html; }",
            "isi(el, it.name);",
            "const b = [it.count];",
            "el.innerHTML = b[0];",
            "function isi2(el, html) { el.innerHTML = html; }",
            "isi2(el, String(e));",
            "const c = [it.name];",
            "el.innerHTML = c.length;",
            "const d = [it.name];",
            "el.innerHTML = d.join(',');",
            "const n = it.name;",
            "const e = [n];",
            "el.innerHTML = e[0];",
            "function isi3(el, html) { const x = html; el.innerHTML = x; }",
            "isi3(el, it.name);",
            "function isi4(el, html) { html = ''; el.innerHTML = html; }",
            "isi4(el, it.name);",
            "function isi5(el, html) { el.innerHTML = cond ? html : ''; }",
            "isi5(el, it.name);",
            "const f = [arr[it.token]];",
            "el.innerHTML = f[0];",
            "const h = [...it.names];",
            "el.innerHTML = h[0];",
            "const isi6 = (el, html) => { el.innerHTML = html; };",
            "isi6(el, it.name);",
            "let html = '';",
            "function isi9(el, html) { el.innerHTML = html; }",
            "isi9(el, it.name);",
            "el.innerHTML = html;",
        ],
        Path("sample_xss_2216.js"): [
            # Gabung hasil `.map(...)` + subskrip atas literal array
            # (issue #2216): baris 1-8 WAJIB menembak
            # dom_xss_source — field di dalam callback `.map` yang
            # hasilnya di-`.join(...)` (panah, `(i) =>`, subskrip
            # kurung, `.toUpperCase()` sesudah field, alias
            # `[field][0]` yang dipakai di sink), baris 9-15 wajib
            # bersih — callback membungkus field dengan escapeHtml,
            # field numerik, `.length`, rantai `.map` yang dibungkus
            # escapeHtml di luar, `.map` tanpa `.join`, literal
            # array telanjang, dan field sebagai kondisi ternary.
            "el.innerHTML = items.map(i => i.name).join('');",
            "el.innerHTML = arr.map(x => x.name).join(',');",
            "el.innerHTML = [it.name][0];",
            "el.innerHTML = items.map(i => i['name']).join('');",
            "el.innerHTML = items.map((i) => i.name).join('');",
            "el.innerHTML = [it.name][0] + '';",
            "el.innerHTML = items.map(i => i.name.toUpperCase()).join('');",
            "const n = [it.name][0]; el.innerHTML = n;",
            "el.innerHTML = items.map(i => escapeHtml(i.name)).join('');",
            "el.innerHTML = items.map(i => i.count).join('');",
            "el.innerHTML = items.map(i => i.name.length).join('');",
            "el.innerHTML = escapeHtml(items.map(i => i.name).join(''));",
            "el.innerHTML = items.map(i => i.name);",
            "el.innerHTML = [it.name];",
            "el.innerHTML = items.map(i => i.name ? 'a' : 'b').join('');",
        ],
        Path("sample_xss_2221.js"): [
            # Destructuring array + alias lintas-fungsi (issue
            # #2221): baris 1-9, 16-22, 24, 26 WAJIB menembak
            # dom_xss_source — destructuring array dari literal
            # (1, 6), dari alias tercemar (7, 21), dari field
            # (17); fungsi yang mengembalikan field (2, 8),
            # lewat variabel (8), rantai (18), dari blok `if`
            # (22); subskrip atas alias array (3, 4, 19, 24);
            # callback forEach atas alias (5, 16) dan atas field
            # (20); callback `.map` berbadan blok (26). Baris
            # 10-15, 23, 25 wajib bersih — literal aman (10, 13),
            # field numerik (11), return aman (12, 23 — `return`
            # di fungsi bersarang `h23` BUKAN milik `g23`),
            # escapeHtml di sink (14, 15), dan `for...of` (25,
            # residu yang dikunci).
            "const [v1] = [it.name]; el.innerHTML = v1;",
            "function g1() { return it.name; } el.innerHTML = g1();",
            "const a3 = [it.name]; const v3 = a3[0]; el.innerHTML = v3;",
            "const a4 = [it.name]; const v4 = a4[0]; const w4 = v4; el.innerHTML = w4;",
            "const a5 = [it.name]; a5.forEach(v5 => { el.innerHTML = v5; });",
            "const [v6, w6] = [it.name, it.label]; el.innerHTML = w6;",
            "const arr7 = [it.name]; const [v7] = arr7; el.innerHTML = v7;",
            "function g8() { return it.name; } const x8 = g8(); el.innerHTML = x8;",
            "const n9 = it.name; el.innerHTML = n9;",
            "const [v10] = [\"aman\"]; el.innerHTML = v10;",
            "const [v11] = [it.count]; el.innerHTML = v11;",
            "function g12() { return \"aman\"; } el.innerHTML = g12();",
            "const a13 = [\"aman\"]; a13.forEach(v13 => { el.innerHTML = v13; });",
            "const [v14] = [it.name]; el.innerHTML = escapeHtml(v14);",
            "function g15() { return it.name; } el.innerHTML = escapeHtml(g15());",
            "const a16 = [it.name]; a16.forEach(function(v16) { el.innerHTML = v16; });",
            "const [v17] = it.names; el.innerHTML = v17;",
            "function g18() { return g1(); } el.innerHTML = g18();",
            "const a19 = [getName(it)]; const v19 = a19[0]; el.innerHTML = v19;",
            "it.names.forEach(v20 => { el.innerHTML = v20; });",
            "const arr21 = [it.name, it.label]; const [x21, v21] = arr21; el.innerHTML = v21;",
            "function g22() { if (ok) { return it.name; } return \"\"; } el.innerHTML = g22();",
            "function g23() { function h23() { return it.name; } return \"aman\"; } el.innerHTML = g23();",
            "const a24 = [it.name]; const v24 = a24[0]; el.innerHTML = v24.toUpperCase();",
            "const a25 = [it.name]; for (const v25 of a25) { el.innerHTML = v25; }",
            "it.names.map(v26 => { el.innerHTML = v26; });",
        ],
        Path("sample_xss_entity.js"): [
            # Entitas HTML di dalam string kutip-tunggal (issue
            # #1806): ';' milik &nbsp; dulu memutus rentang pola
            # sehingga rantai ini lolos total; rentang multi-baris
            # kini sadar kutip. Kedua baris WAJIB menembak.
            "el.innerHTML = '<b>&nbsp;</b>' + it.name;",
            'el.innerHTML = "<b>&amp;</b>" + item.name;',
        ],
        Path("sample_xss_template.js"): [
            # Template literal backtick (issue #1828): ';' di dalam
            # template dulu tak diblanko dan tak dikenal atom rentang,
            # sehingga rantai sesudahnya lolos. Baris 1-3 WAJIB
            # menembak (gabung, +=, interpolasi ${}); baris 4
            # (template statis tanpa sumber) wajib bersih.
            "el.innerHTML = `<b>;</b>` + it.name;",
            "el.innerHTML += `<b>;</b>` + it.name;",
            "el.innerHTML = `<b>${it.name}</b>`;",
            "el.innerHTML = `<b>;</b>statis`;",
        ],
        Path("sample_blank_long.js"): [
            # window.open URL panjang (issue #1717): batas 200 dulu
            # membuat URL >200 karakter tanpa noopener lolos total.
            # Baris 1 (500 karakter, tanpa noopener) WAJIB menembak;
            # baris 2 (500 karakter, ber-noopener) wajib bersih.
            "window.open('https://example.com/" + "a" * 500 + "', '_blank');",
            "window.open('https://example.com/" + "b" * 500 + "', '_blank', 'noopener');",
        ],
        Path("sample_blank_nested.js"): [
            # Sarang kurung dua tingkat di argumen (issue #1780):
            # baris 1 (tanpa noopener) WAJIB menembak; baris 2
            # (ber-noopener) wajib bersih.
            "window.open(buildUrl(getBase(x)), '_blank');",
            "window.open(buildUrl(getBase(x)), '_blank', 'noopener');",
        ],
        Path("sample_blank_url.js"): [
            # noopener di dalam URL argumen pertama (issue #1813):
            # baris 1 WAJIB menembak (kata itu bukan argumen fitur);
            # baris 2 (noopener sungguhan di argumen ketiga) bersih.
            "window.open('https://example.com/noopener', '_blank');",
            "window.open('https://example.com/x', '_blank', 'noopener');",
        ],
        Path("sample_blank_arg.js"): [
            # Uraian argumen (issue #1829): baris 1 (noopener di URL
            # template literal) dan baris 2 (noopener sebagai argumen
            # target/kedua) WAJIB menembak; baris 3 (noreferrer di
            # argumen fitur) dan baris 4 (noopener fitur sesudah URL
            # template) wajib bersih.
            "window.open(`https://x.co/noopener`, '_blank');",
            "window.open(url, 'noopener');",
            "window.open(url, '_blank', 'noreferrer');",
            "window.open(`https://x.co/a`, '_blank', 'noopener');",
        ],
        Path("sample_blank_2316.js"): [
            # Penerima/ejaan tetangga (issue #2316): baris 1-11
            # WAJIB menembak; baris 12-14 (fitur template/gabungan/
            # token eksak) + 15-16 definisi metode wajib bersih.
            "window['open'](u, '_blank');",
            "globalThis.open(u, '_blank');",
            "self.open(u, '_blank');",
            "open(u, '_blank');",
            "window . open(u, '_blank');",
            "window/*c*/.open(u, '_blank');",
            r"window.op\u0065n(u, '_blank');",
            "window.open(u, '_blank', 'xnoopenerx');",
            "window.open(u, '_blank', 'noopener=false');",
            "const w = window; w.open(u, '_blank');",
            "window?.open(u, '_blank');",
            "window.open(u, '_blank', `noopener`);",
            "window.open(u, '_blank', 'noop' + 'ener');",
            "globalThis.open(u, '_blank', 'width=800,noopener=yes');",
            "class X { open(m, u) { this.u = u; } }",
            "const o = { open(m, u) { return u; } };",
        ],
        Path("extra_split_2317.txt"): [
            # Rakit berkode/join/chr/format/template (issue #2317):
            # baris 1-9 WAJIB menembak; 10-11 bersih.
            r'"\u0067hp_' + "A" * 36 + r'"',  # audit-ignore: secret_split_literal
            r'"\x67hp_' + "A" * 36 + r'"',  # audit-ignore: secret_split_literal
            r'"\147hp_' + "A" * 36 + r'"',  # audit-ignore: secret_split_literal
            "''.join(['ghp_', '" + "A" * 36 + "'])",  # audit-ignore: secret_split_literal
            "'ghp_' + chr(65) * 36",  # audit-ignore: secret_split_literal
            '"%s%s" % ("ghp_", "' + "A" * 36 + '")',  # audit-ignore: secret_split_literal
            'a = "ghp_"; x = f"{a}' + "A" * 36 + '"',  # audit-ignore: secret_split_literal
            "const a = 'ghp_'; const x = `${a}" + "A" * 36 + "`;",  # audit-ignore: secret_split_literal
            "'ghp_' + ''.join(['A'] * 36)",  # audit-ignore: secret_split_literal
            "''.join(['ghp_', 'abc'])",  # audit-ignore: secret_split_literal
            '"hello %s" % "world"',
        ],
        Path("sample_xml_2318.xml"): [
            # Aturan XML (issue #2318): baris 1-3 backup, 4
            # cleartext, 5 usesCleartext WAJIB menembak; 6-8 bersih.
            "<application android:allowBackup='true'/>",
            '<application android:allowBackup="&#116;rue"/>',
            '<application android:allowBackup = "true"/>',
            "<base-config cleartextTrafficPermitted='true'/>",
            "<application android:usesCleartextTraffic='true'/>",
            '<!-- android:allowBackup="true" -->',
            '<x><![CDATA[android:allowBackup="true"]]></x>',
            '<application android:allowBackup="false"/>',
        ],
        Path("sample_fp_2319.kt"): [
            # FP string/komentar (issue #2319): baris 1-6 bersih,
            # baris 7-8 nyata WAJIB menembak.
            "// GlobalScope dan javaScriptEnabled = true",
            'val s = "GlobalScope wow!! e.printStackTrace()"',
            "// checkServerTrusted {} HostnameVerifier{->true}",
            'val t = "TODO: nanti"',  # audit-ignore: maintenance_marker
            "// jangan pakai RouterNanoHTTPD",
            "val u = 'x'",
            "GlobalScope.launch {}",
            "// TODO: perbaiki",  # audit-ignore: maintenance_marker
        ],
        Path("sample_nested_2320.js"): [
            # Template bersarang dalam (issue #2320): baris 1 tak
            # boleh menggantung/crash; kedua baris menembak.
            "el.innerHTML=`" + "${`" * 30 + "it.name" + "`}" * 30 + "`;",
            "el.innerHTML=`<b>${it.name}</b>`;",
        ],
        Path("sample_alias_2321.kt"): [
            # Alias satu lompatan (issue #2321): baris 1-6 WAJIB
            # menembak aturan pasangannya; 7-8 bersih.
            "val t = token; Log.d(TAG, t)",
            'val p = parms["path"]; File(p)',
            "val b = true; settings.javaScriptEnabled = b",
            "settings.setJavaScriptEnabled(Boolean.TRUE)",
            'val m = c.getMethod("addJavascriptInterface", String::class.java)',
            "openFileOutput(name, 1)",
            "val n = sessionCount; Log.d(TAG, n)",
            'val q = "aman.txt"; File(q)',
        ],
        Path("sample.txt"): [
            f"GITHUB_TOKEN={github_token}",
            "TODO: validate this flow",  # audit-ignore: maintenance_marker
        ],
        Path("sample_maint.txt"): [
            # Penanda sungguhan (issue #1978): baris 1-5 WAJIB
            # menembak (TODO/FIXME/HACK/XXX, termasuk `//TODO`  # audit-ignore: maintenance_marker
            # tanpa spasi di baris 5). False positive yang sama:
            # baris 6 (TLD `.xxx` di host `hentaihaven.xxx`),
            # baris 7 (notasi escape `\xXX` di komentar) dan
            # baris 8 (ekstensi `.todo` di jalur dotted) WAJIB
            # bersih.
            # Kata Inggris biasa (issue #2101): baris 9-10 WAJIB
            # bersih (prosa "a hack"/"a quick HACK" di tengah
            # kalimat); baris 11-13 WAJIB menembak (label HACK
            # tanpa titik dua di awal baris, berkolon di tengah
            # komentar, dan di dalam blok komentar).
            "TODO: perbaiki alur ini",  # audit-ignore: maintenance_marker
            "// FIXME: race di sini",  # audit-ignore: maintenance_marker
            "# HACK: jalan pintas sementara",  # audit-ignore: maintenance_marker
            "XXX: hapus sesudah rilis",  # audit-ignore: maintenance_marker
            "//TODO tanpa spasi",  # audit-ignore: maintenance_marker
            "if (h === 'hentaihaven.xxx') return true;",
            "# Semua bentuk escape (\\uXXXX, \\xXX, kurung ES6)",
            "catatan.todo di jalur dotted",
            "// This is a hack to work around it",
            "// a quick HACK",
            "// HACK jalan pintas tanpa titik dua",  # audit-ignore: maintenance_marker
            "// note: HACK: di tengah komentar",  # audit-ignore: maintenance_marker
            "/* HACK: di dalam blok */",  # audit-ignore: maintenance_marker
        ],
    }
    with tempfile.TemporaryDirectory() as directory:
        root = Path(directory)
        for path, lines in samples.items():
            (root / path).write_text("\n".join(lines) + "\n", encoding="utf-8")
        # Regresi issue #344 (dikunci oleh #377): berkas yang tak bisa
        # dibaca (non-UTF-8) wajib melahirkan temuan file_unscanned,
        # bukan terlewat diam-diam. Ditulis sebagai byte agar read_lines
        # gagal decode persis seperti berkas nyata yang terlewat.
        (root / "unscanned.js").write_bytes(b"\xff\xfe\x00 eval(userInput)")  # audit-ignore: shell_true
        # Regresi issue #344 cabang UKURAN (dikunci oleh #408): berkas
        # valid-UTF-8 yang melebihi MAX_FILE_BYTES wajib diperlakukan
        # sama — file_unscanned, dan pola berbahayanya TIDAK dilaporkan
        # (bukti berkas benar-benar dilewati, bukan dipindai). Menghapus
        # cek ukuran di read_lines membuat kedua asersi ini gagal.
        padding = "// padding baris aman\n"
        reps = MAX_FILE_BYTES // len(padding) + 100
        (root / "big_unscanned.js").write_text(
            padding * reps + "eval(userInput)\n", encoding="utf-8")  # audit-ignore: shell_true
        # Cakupan aturan penuh (issue #427): 13 aturan sebelumnya tak
        # punya sampel self-test sama sekali (6 di antaranya level
        # error), sehingga suntingan regex yang membunuh salah satunya
        # tak menggagalkan gerbang. Tiap berkas contoh di bawah wajib
        # menembakkan aturan pasangannya; daftar id-nya diasersi di
        # extra_rules_hit. Contoh dibuktikan menembak lewat probe
        # scan_path sebelum dipasang di sini.
        extra_samples = {
            "extra.txt": [
                "AKIAIOSFODNN7EXAMPLE",  # audit-ignore: secret_aws_access_key
                "-----BEGIN RSA PRIVATE KEY-----",  # audit-ignore: secret_private_key
                # Aturan rahasia baru + awalan GitHub lengkap (#847).
                # Nilai contoh DIRAKIT dari potongan: literal utuh
                # berbentuk token ditolak GitHub Push Protection saat
                # berkas ini sendiri di-push, walau isinya contoh palsu.
                "gho_" + "B" * 36,  # audit-ignore: secret_github_token, secret_split_literal
                "xoxb-" + "1" * 20,  # audit-ignore: secret_slack_token, secret_split_literal
                "AIza" + "C" * 35,  # audit-ignore: secret_google_api_key, secret_split_literal
                "sk_live_" + "D" * 24,  # audit-ignore: secret_stripe_key, secret_split_literal
                # Token npm/GitLab + kunci Stripe test (issue #1937):
                # ketiganya dulu lolos total dari aturan secret.
                "npm_" + "A" * 36,  # audit-ignore: secret_npm_token, secret_split_literal
                "glpat-" + "B" * 20,  # audit-ignore: secret_gitlab_token, secret_split_literal
                "sk_test_" + "C" * 24,  # audit-ignore: secret_stripe_key, secret_split_literal
                # Token Telegram + whsec_ + xoxe- + literal terbelah
                # (issue #1985, residu #1937): keempatnya dulu lolos
                # total dari aturan secret (probe audit 0/4). Token
                # Telegram dirakit sesudah ':' seperti contoh audit
                # (rahasia 34 karakter); xoxe- memakai idiom ulang
                # yang sama dengan xoxb- di atas.
                "123456:" + "ABC-DEF1234ghIkl-zyx57W2v1u123ew11",  # audit-ignore: secret_telegram_token
                "whsec_" + "A" * 32,  # audit-ignore: secret_stripe_webhook, secret_split_literal
                "xoxe-" + "1" * 20,  # audit-ignore: secret_slack_token, secret_split_literal
                '"ghp_" + "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"',  # audit-ignore: secret_split_literal
                # Literal terbelah bersebelahan tanpa `+`
                # (issue #2049): konkatenasi implisit Python yang
                # sah — dulu lolos total (probe audit 0 temuan).
                '"ghp_" "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"',  # audit-ignore: secret_split_literal
                # Kunci OpenAI/Anthropic utuh (issue #2181): runtime
                # sudah mengenalnya sejak #2112/#2138, scanner buta
                # total — keempat bentuk ini wajib menembak aturan
                # barunya masing-masing (baris 15-18).
                "sk-proj-" + "B" * 48,  # audit-ignore: secret_split_literal
                "sk-ant-api03-" + "F" * 93,  # audit-ignore: secret_split_literal
                "sk-ant-oat01-" + "K" * 93,  # audit-ignore: secret_split_literal
                "sk-" + "E" * 48,  # audit-ignore: secret_split_literal
                # 12 keluarga token modern utuh (issue #2211):
                # runtime sudah mengenalnya sejak #2173, scanner
                # buta total — kedua belas bentuk ini wajib
                # menembak aturan barunya masing-masing (baris
                # 19-30). `dop_v1_` memakai heks seperti runtime.
                "dop_v1_" + "a" * 64,  # audit-ignore: secret_split_literal
                "shpat_" + "b" * 32,  # audit-ignore: secret_split_literal
                "sq0atp-" + "c" * 22,  # audit-ignore: secret_split_literal
                "hf_" + "d" * 34,  # audit-ignore: secret_split_literal
                "gsk_" + "e" * 52,  # audit-ignore: secret_split_literal
                "SG." + "f" * 22 + "." + "g" * 43,  # audit-ignore: secret_split_literal
                "xai-" + "h" * 48,  # audit-ignore: secret_split_literal
                "pplx-" + "i" * 48,  # audit-ignore: secret_split_literal
                "ya29." + "j" * 40,  # audit-ignore: secret_split_literal
                "GOCSPX-" + "k" * 28,  # audit-ignore: secret_split_literal
                "1//" + "l" * 40,  # audit-ignore: secret_split_literal
                "eyJ" + "m" * 20 + "." + "n" * 20 + "." + "o" * 20,  # audit-ignore: secret_split_literal
                # 38 keluarga token runtime utuh (issue #2257):
                # runtime sudah mengenalnya sejak #2205/#2230,
                # scanner buta total — ke-38 bentuk ini wajib
                # menembak aturan barunya masing-masing (baris
                # 31-68). `sk-or-v1-` memakai heks seperti
                # runtime; `dapi`/`SK`/`AC`/`xkeysib-`/`key-`
                # juga heks, `pat` bentuk 14 + `.` + 64 heks.
                "sk-svcacct-" + "B" * 40,  # audit-ignore: secret_split_literal
                "sk-admin-" + "B" * 40,  # audit-ignore: secret_split_literal
                "sk-or-v1-" + "a" * 64,  # audit-ignore: secret_split_literal
                "sk-ant-admin01-" + "F" * 93,  # audit-ignore: secret_split_literal
                "r8_" + "A" * 37,  # audit-ignore: secret_split_literal
                "pypi-" + "A" * 85,  # audit-ignore: secret_split_literal
                "dckr_pat_" + "A" * 27,  # audit-ignore: secret_split_literal
                "gldt-" + "A" * 20,  # audit-ignore: secret_split_literal
                "glrt-" + "A" * 20,  # audit-ignore: secret_split_literal
                "glcbt-" + "A" * 20,  # audit-ignore: secret_split_literal
                "glptt-" + "A" * 20,  # audit-ignore: secret_split_literal
                "gloas-" + "A" * 20,  # audit-ignore: secret_split_literal
                "xapp-" + "A" * 48,  # audit-ignore: secret_split_literal
                "xoxo-" + "A" * 20,  # audit-ignore: secret_split_literal
                "sbp_" + "A" * 40,  # audit-ignore: secret_split_literal
                "lin_api_" + "A" * 40,  # audit-ignore: secret_split_literal
                "shppa_" + "A" * 32,  # audit-ignore: secret_split_literal
                "shpca_" + "A" * 32,  # audit-ignore: secret_split_literal
                "shpss_" + "A" * 32,  # audit-ignore: secret_split_literal
                "ntn_" + "A" * 43,  # audit-ignore: secret_split_literal
                "dapi" + "a" * 32,  # audit-ignore: secret_split_literal
                "ATATT3" + "A" * 40,  # audit-ignore: secret_split_literal
                "glsa_" + "A" * 32,  # audit-ignore: secret_split_literal
                "glc_" + "A" * 32,  # audit-ignore: secret_split_literal
                "tvly-" + "A" * 48,  # audit-ignore: secret_split_literal
                "fw_" + "A" * 36,  # audit-ignore: secret_split_literal
                "dp.pt." + "A" * 43,  # audit-ignore: secret_split_literal
                "SK" + "a" * 32,  # audit-ignore: secret_split_literal
                "AC" + "a" * 32,  # audit-ignore: secret_split_literal
                "xkeysib-" + "a" * 64,  # audit-ignore: secret_split_literal
                "PMAK-" + "A" * 24,  # audit-ignore: secret_split_literal
                "pscale_tkn_" + "A" * 32,  # audit-ignore: secret_split_literal
                "fo1_" + "A" * 32,  # audit-ignore: secret_split_literal
                "tskey-api-" + "A" * 40,  # audit-ignore: secret_split_literal
                "tskey-auth-" + "A" * 40,  # audit-ignore: secret_split_literal
                "secret_" + "A" * 43,  # audit-ignore: secret_split_literal
                "pat" + "A" * 14 + "." + "a" * 64,  # audit-ignore: secret_split_literal
                "key-" + "a" * 32,  # audit-ignore: secret_split_literal
                # 15 keluarga token runtime utuh (issue #2259):
                # 6 dari #2252 (DeepSeek `sk-` + 32 heks,
                # Square `sq0csp-`, DigitalOcean `doo_v1_`/
                # `dor_v1_`, token bot Discord, URL webhook
                # Slack) + 9 ID-kunci AWS dari #2230 (ABIA/
                # ACCA/AIDA/AROA/AGPA/AIPA/ANPA/ANVA/APKA) —
                # runtime sudah mengenalnya
                # (ServerSecurity.kt:537), scanner buta total
                # — ke-15 bentuk ini wajib menembak aturan
                # barunya masing-masing (baris 69-83).
                # DeepSeek memakai heks seperti runtime;
                # Discord segmen 24.6.27 berawalan [MN];
                # webhook Slack bentuk T(8)/B(8)/(24+).
                "sk-" + "a" * 32,  # audit-ignore: secret_split_literal
                "sq0csp-" + "A" * 40,  # audit-ignore: secret_split_literal
                "doo_v1_" + "a" * 64,  # audit-ignore: secret_split_literal
                "dor_v1_" + "a" * 64,  # audit-ignore: secret_split_literal
                "M" + "A" * 23 + "." + "B" * 6 + "." + "C" * 27,  # audit-ignore: secret_split_literal
                "https://hooks.slack.com/services/T" + "A" * 8 + "/B" + "B" * 8 + "/" + "C" * 24,  # audit-ignore: secret_split_literal
                "ABIA" + "A" * 16,  # audit-ignore: secret_split_literal
                "ACCA" + "A" * 16,  # audit-ignore: secret_split_literal
                "AIDA" + "A" * 16,  # audit-ignore: secret_split_literal
                "AROA" + "A" * 16,  # audit-ignore: secret_split_literal
                "AGPA" + "A" * 16,  # audit-ignore: secret_split_literal
                "AIPA" + "A" * 16,  # audit-ignore: secret_split_literal
                "ANPA" + "A" * 16,  # audit-ignore: secret_split_literal
                "ANVA" + "A" * 16,  # audit-ignore: secret_split_literal
                "APKA" + "A" * 16,  # audit-ignore: secret_split_literal
            ],
            # Cakupan ekstensi baru (#847): token di berkas .env dan di
            # berkas tanpa ekstensi wajib tertangkap aturan secret.
            "extra.env": [
                "TOKEN=ghp_" + "B" * 36,  # audit-ignore: secret_github_token, secret_split_literal
            ],
            "extra_hook": [
                "-----BEGIN EC PRIVATE KEY-----",  # audit-ignore: secret_private_key
            ],
            # Positif palsu aturan secret baru (issue #1937): awalan
            # pendek dan kunci publishable Stripe wajib bersih —
            # `pk_test_` publik by design, `sk_test_` pendek bukan
            # token (panjang minimum aturan 16).
            "extra_secret_fp.txt": [
                "npm_install",
                "NPM_TOKEN=npm_abcde",
                "glpat-abc",
                "KEY=pk_test_" + "F" * 24,
                "KEY=sk_test_abc",
                "TOKEN=npm_" + "G" * 19,  # audit-ignore: secret_split_literal
                # Positif palsu aturan secret baru (issue #1985):
                # id Telegram 4 digit, rahasia Telegram 33 karakter,
                # whsec_/xoxe- pendek, dan belahan lanjutan pendek
                # (<10 karakter) wajib bersih.
                "1234:ABC-DEF1234ghIkl-zyx57W2v1u123ew11",
                "123456:" + "A" * 33,
                "whsec_abc",
                "xoxe-abc",
                '"ghp_" + "abc"',
                '"TOKEN=ghp_" + "short"',
                # Positif palsu belahan bersebelahan (issue
                # #2049): lanjutan pendek (<10 karakter) wajib
                # bersih, sama seperti bentuk `+` di atas.
                '"ghp_" "abc"',
                '"TOKEN=ghp_" "short"',
                # Positif palsu keluarga OpenAI/Anthropic (issue
                # #2181): kunci utuh di bawah ambang (sk-proj- 19,
                # sk- 47, sk-ant-api03-/oat01- 92) dan `mask-`
                # tanpa batas kata wajib bersih; begitu pula
                # belahan lanjutan pendek dan kelas skeleton
                # `sk-cell` yang disambung `+` ke literal
                # lanjutan (bukan awalan kunci, melainkan kata di
                # tengah markup — dua baris terakhir).
                "sk-proj-" + "H" * 19,  # audit-ignore: secret_split_literal
                "sk-" + "G" * 47,  # audit-ignore: secret_split_literal
                "sk-ant-api03-" + "I" * 92,  # audit-ignore: secret_split_literal
                "sk-ant-oat01-" + "J" * 92,  # audit-ignore: secret_split_literal
                "mask-" + "K" * 48,
                '"sk-proj-" + "abc"',
                'html += \'<div class="sk-cell"></div>\' +',
                '    \'<div class="sk-thumb skeleton"></div>\'',
                '"mask-" + "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"',
                # Positif palsu 12 keluarga modern (issue #2211):
                # kunci utuh di bawah ambang (dop_v1_ 63, shpat_
                # 31, sq0atp- 21, hf_ 33, gsk_ 51, SG. segmen
                # kedua 42, xai-/pplx- 47, ya29. 39, GOCSPX- 27,
                # 1// 39, JWT segmen ketiga 9) dan belahan
                # lanjutan pendek wajib bersih; begitu pula kata
                # yang kebetulan mengandung awalan (`msg.`,
                # `a1//`, `KeyJ`, `shf_`) yang disambung `+` ke
                # literal lanjutan — lookbehind menolaknya.
                "dop_v1_" + "a" * 63,  # audit-ignore: secret_split_literal
                "shpat_" + "b" * 31,  # audit-ignore: secret_split_literal
                "sq0atp-" + "c" * 21,  # audit-ignore: secret_split_literal
                "hf_" + "d" * 33,  # audit-ignore: secret_split_literal
                "gsk_" + "e" * 51,  # audit-ignore: secret_split_literal
                "SG." + "f" * 22 + "." + "g" * 42,  # audit-ignore: secret_split_literal
                "xai-" + "h" * 47,  # audit-ignore: secret_split_literal
                "pplx-" + "i" * 47,  # audit-ignore: secret_split_literal
                "ya29." + "j" * 39,  # audit-ignore: secret_split_literal
                "GOCSPX-" + "k" * 27,  # audit-ignore: secret_split_literal
                "1//" + "l" * 39,  # audit-ignore: secret_split_literal
                "eyJ" + "m" * 20 + "." + "n" * 20 + "." + "o" * 9,  # audit-ignore: secret_split_literal
                '"dop_v1_" + "abc"',
                # Baris kosong pemutus rantai (bukan sampel):
                # tanpa ini, rantai `_jumlah_rantai` dari baris
                # `"dop_v1_" + "abc"` di atas menelan literal
                # baris-baris berikut (`"msg."`, `"a1//"`)
                # sampai total >=10 — baris-baris itu sengaja
                # TIDAK mengandung awalan (itulah yang diuji
                # lookbehind-nya), jadi guard "literal berikut
                # berawalan" tak memutusnya; baris kosong membuat
                # lanjutan menyeberangi >1 newline dan rantai
                # putus (total tetap 3 < 10).
                "",
                '"msg." + "AAAAAAAAAAAAAAAAAAAA"',
                '"a1//" + "AAAAAAAAAAAAAAAAAAAA"',
                '"KeyJ" + "AAAAAAAAAAAAAAAAAAAA"',
                '"shf_" + "AAAAAAAAAAAAAAAAAAAA"',
                # Positif palsu 38 keluarga runtime (issue
                # #2257): kunci utuh di bawah ambang (ekor
                # min-1 tiap keluarga) dan kata biasa yang
                # kebetulan berawalan generik-pendek wajib
                # bersih — `pattern`/`path` (pat), `secret_key`/
                # `secret_value` (secret_), `ACCESS`/`ACCOUNT`
                # (AC), `SKILL`/`SKIP` (SK), `key-value`
                # (key-), `fw_update`/`fw_version` (fw_) yang
                # disambung `+` ke literal lanjutan panjang.
                # Belahan di bawah ambang tetap membawa marker
                # belah karena bentuk terbelahnya menembak
                # aturan split; kata biasa tak membawa marker
                # karena lookahead penambatnya menggugurkan
                # mereka di sumber ini juga.
                "sk-svcacct-" + "B" * 39,  # audit-ignore: secret_split_literal
                "sk-admin-" + "B" * 39,  # audit-ignore: secret_split_literal
                "sk-or-v1-" + "a" * 63,  # audit-ignore: secret_split_literal
                "sk-ant-admin01-" + "F" * 92,  # audit-ignore: secret_split_literal
                "r8_" + "A" * 36,  # audit-ignore: secret_split_literal
                "pypi-" + "A" * 84,  # audit-ignore: secret_split_literal
                "dckr_pat_" + "A" * 26,  # audit-ignore: secret_split_literal
                "gldt-" + "A" * 19,  # audit-ignore: secret_split_literal
                "glrt-" + "A" * 19,  # audit-ignore: secret_split_literal
                "glcbt-" + "A" * 19,  # audit-ignore: secret_split_literal
                "glptt-" + "A" * 19,  # audit-ignore: secret_split_literal
                "gloas-" + "A" * 19,  # audit-ignore: secret_split_literal
                "xapp-" + "A" * 47,  # audit-ignore: secret_split_literal
                "xoxo-" + "A" * 19,  # audit-ignore: secret_split_literal
                "sbp_" + "A" * 39,  # audit-ignore: secret_split_literal
                "lin_api_" + "A" * 39,  # audit-ignore: secret_split_literal
                "shppa_" + "A" * 31,  # audit-ignore: secret_split_literal
                "shpca_" + "A" * 31,  # audit-ignore: secret_split_literal
                "shpss_" + "A" * 31,  # audit-ignore: secret_split_literal
                "ntn_" + "A" * 42,  # audit-ignore: secret_split_literal
                "dapi" + "a" * 31,  # audit-ignore: secret_split_literal
                "ATATT3" + "A" * 39,  # audit-ignore: secret_split_literal
                "glsa_" + "A" * 31,  # audit-ignore: secret_split_literal
                "glc_" + "A" * 31,  # audit-ignore: secret_split_literal
                "tvly-" + "A" * 47,  # audit-ignore: secret_split_literal
                "fw_" + "A" * 35,  # audit-ignore: secret_split_literal
                "dp.pt." + "A" * 42,  # audit-ignore: secret_split_literal
                "SK" + "a" * 31,  # audit-ignore: secret_split_literal
                "AC" + "a" * 31,  # audit-ignore: secret_split_literal
                "xkeysib-" + "a" * 63,  # audit-ignore: secret_split_literal
                "PMAK-" + "A" * 23,  # audit-ignore: secret_split_literal
                "pscale_tkn_" + "A" * 31,  # audit-ignore: secret_split_literal
                "fo1_" + "A" * 31,  # audit-ignore: secret_split_literal
                "tskey-api-" + "A" * 39,  # audit-ignore: secret_split_literal
                "tskey-auth-" + "A" * 39,  # audit-ignore: secret_split_literal
                "secret_" + "A" * 42,  # audit-ignore: secret_split_literal
                "pat" + "A" * 14 + "." + "a" * 63,  # audit-ignore: secret_split_literal
                "key-" + "a" * 31,  # audit-ignore: secret_split_literal
                '"pattern" + " matched successfully"',
                '"path" + " to the config file here"',
                '"secret_key" + " is not set, please configure it"',
                '"secret_value" + " must be configured first"',
                '"ACCESS" + " granted to the user now"',
                '"ACCOUNT" + " identifier for billing"',
                '"SKILL" + " points added to profile"',
                '"SKIP" + " this step for now please"',
                '"key-value" + " pair is required here"',
                '"fw_update" + " is available now"',
                '"fw_version" + " 1.2.3 is ready"',
                # Positif palsu 15 keluarga runtime (issue
                # #2259): kunci utuh di bawah ambang (DeepSeek
                # 31 heks, sq0csp- 39, doo_/dor_v1_ 63 heks,
                # Discord segmen ketiga 26, webhook Slack
                # segmen ketiga 23, ID-kunci AWS 19 karakter)
                # dan token Discord huruf-kecil / segmen
                # pertama 23 karakter wajib bersih. Belahan
                # di bawah ambang tetap membawa marker belah
                # karena bentuk terbelahnya menembak aturan
                # split; ketiga baris Discord tak membawa
                # marker karena literal pertamanya (`"M"` /
                # `"m"` saja) tak mengandung awalan belah.
                "sk-" + "a" * 31,  # audit-ignore: secret_split_literal
                "sq0csp-" + "A" * 39,  # audit-ignore: secret_split_literal
                "doo_v1_" + "a" * 63,  # audit-ignore: secret_split_literal
                "dor_v1_" + "a" * 63,  # audit-ignore: secret_split_literal
                "M" + "A" * 23 + "." + "B" * 6 + "." + "C" * 26,
                "m" + "A" * 23 + "." + "B" * 6 + "." + "C" * 27,
                "M" + "A" * 22 + "." + "B" * 6 + "." + "C" * 27,
                "https://hooks.slack.com/services/T" + "A" * 8 + "/B" + "B" * 8 + "/" + "C" * 23,  # audit-ignore: secret_split_literal
                "ABIA" + "A" * 15,  # audit-ignore: secret_split_literal
                "ACCA" + "A" * 15,  # audit-ignore: secret_split_literal
                "AIDA" + "A" * 15,  # audit-ignore: secret_split_literal
                "AROA" + "A" * 15,  # audit-ignore: secret_split_literal
                "AGPA" + "A" * 15,  # audit-ignore: secret_split_literal
                "AIPA" + "A" * 15,  # audit-ignore: secret_split_literal
                "ANPA" + "A" * 15,  # audit-ignore: secret_split_literal
                "ANVA" + "A" * 15,  # audit-ignore: secret_split_literal
                "APKA" + "A" * 15,  # audit-ignore: secret_split_literal
                '"MessageNotification1234" + " is ready for review"',
                # Kata `tanpa` (issue #2259): mengandung `ANPA`
                # case-insensitive — lookbehind negatif atas
                # kesembilan AWS baru wajib menggugurkannya,
                # baik bentuk `+` maupun bersebelahan tanpa
                # `+` (bentuk yang menembak di
                # `check_changelog.py:512` sebelum lookbehind).
                '"tanpa" + " menyertakan CHANGELOG.md di sini"',
                '"tanpa menyertakan" "CHANGELOG.md di sini"',
            ],
            "extra.kt": [
                'webView.addJavascriptInterface(bridge, "x")',
                "settings.setJavaScriptEnabled(true)",
                # Bentuk properti Kotlin (issue #1707): wajib menembak juga.
                "settings.javaScriptEnabled = true",
                "e.printStackTrace()",
                "GlobalScope.launch { }",
                "val x = y!!",
                'if (conn.getHeaderField("ETag") == "abc") { }',
                "try { f() } catch (_: Exception) { }",
                # Baca tak terbatas (issue #1717): readText(charset)
                # dan readBytes() dulu lolos — charset tak membatasi byte.
                "val a = conn.inputStream.readBytes()",
                "val b = file.readText(Charsets.UTF_8)",
                # readLines + argumen terbungkus (issue #1782):
                # baris 11 dan 12 (awal panggilan terbungkus) wajib
                # ikut menembak aturan yang sama.
                "val c = file.readLines()",
                "val d = conn.inputStream.readText(",
                "    Charsets.UTF_8)",
                # Peluncur shell eksplisit (issue #1980, residu #1938):
                # ProcessBuilder berargumen pertama "sh"/"bash" — langsung
                # maupun dibungkus listOf — dulu lolos total, kini WAJIB
                # menembak; baris terakhir wajib bersih: "ls" adalah
                # biner biasa, bukan shell.
                "val pb = ProcessBuilder(\"sh\", \"-c\", cmd)",  # audit-ignore: shell_true
                "val pb2 = ProcessBuilder(\"bash\", \"-c\", cmd)",  # audit-ignore: shell_true
                "val pb3 = ProcessBuilder(listOf(\"sh\", \"-c\", cmd))",  # audit-ignore: shell_true
                "val ok = ProcessBuilder(\"ls\", \"-la\")",
                # readAllBytes (issue #1984): InputStream.readAllBytes()
                # dan Files.readAllBytes(path) sama tak terbatasnya
                # dengan readBytes() — dulu lolos total (probe p4.kt:2-3).
                # Baris terakhir wajib bersih: readNBytes(n) berbatas.
                "val e = conn.inputStream.readAllBytes()",
                "val f = Files.readAllBytes(path)",
                "val ok2 = conn.inputStream.readNBytes(4096)",
                # Baris yang seluruhnya literal string (issue
                # #2048, sisa residu #1996): contoh pemakaian eval
                # di dalam string Kotlin dulu ikut tertuduh
                # shell_true — kini wajib bersih.
                'val s = "eval(userInput)"',
            ],
            "extra_wrapped.kt": [
                # Bentuk terbungkus baris (issue #1779): nilai dibungkus
                # formatter ke baris berikut — wajib menembak lewat
                # lintasan multi-baris, di baris awal penugasan (1 dan 3).
                "settings.javaScriptEnabled =",
                "    true",
                "settings.setJavaScriptEnabled(",
                "    true)",
            ],
            "extra_pb_wrap.kt": [
                # ProcessBuilder terbungkus (issue #2072, residu
                # #2048): "sh"/"bash" di baris berikut — langsung
                # maupun dibungkus listOf/arrayOf/mutableListOf,
                # sampai "sh" dua baris di bawah (baris 9-11) —
                # dulu lolos total karena lintasan multi-baris
                # berjalan atas blank_literals yang menghapus isi
                # string; kini wajib menembak di baris awalnya
                # (1, 3, 5, 7, 9) lewat lintasan khusus atas teks
                # asli. Baris 12 ("ls") dan 13-14 (di dalam string
                # mentah / komentar) wajib bersih.
                "val p = ProcessBuilder(",
                '    "sh", "-c", cmd)',
                "val p2 = ProcessBuilder(listOf(",
                '    "sh", "-c", cmd))',
                "val p3 = ProcessBuilder(arrayOf(",
                '    "bash", "-c", cmd))',
                "val p4 = ProcessBuilder(mutableListOf(",
                '    "bash", "-c", cmd))',
                "val p5 = ProcessBuilder(",
                "",
                '    "sh", "-c", cmd)',
                'val ok = ProcessBuilder("ls", "-la")',
                'val s = """ProcessBuilder("sh", "-c", cmd)"""',
                '// ProcessBuilder("sh", "-c", cmd)',
            ],
            "extra_pb_var.kt": [
                # ProcessBuilder lewat variabel (issue #2103, residu
                # #2072): argumen pertama variabel string dan
                # gabungan literal dulu buta total (probe 0 temuan)
                # karena lintasan literal menuntut literal "sh"/
                # "bash" sebaris. Kini wajib menembak di baris
                # pemakaiannya: 2 (variabel `sh`), 3 (variabel di
                # listOf), 4 (gabungan literal `"s" + "h"`), 6
                # (variabel yang memegang gabungan literal), 16
                # (variabel beranotasi tipe), 18 (alias satu
                # lompatan), 19 (variabel terbungkus baris), 21
                # (variabel di List.of), 22 (gabungan literal di
                # listOf), 24 (variabel `bash`), 26 (variabel +
                # literal). Perluasan (issue #2122): baris 9
                # (pengenal `cmd` tak pernah dipegangi literal)
                # kini WAJIB menembak — pengenal tak-dikenal
                # dicurigai, bukan dibebaskan. Wajib bersih:
                # 1/5/7/10/11/15/17/23/25
                # (baris penugasan saja), 8 (variabel memegang
                # "ls"), 12 (ditugaskan ulang ke "ls"), 13-14
                # (di dalam string mentah / komentar), 20
                # (lanjutan baris 19).
                'val sh = "sh"',
                'val pb = ProcessBuilder(sh, "-c", cmd)',
                'val pb2 = ProcessBuilder(listOf(sh, "-c", cmd))',
                'val pb3 = ProcessBuilder("s" + "h", "-c", cmd)',
                'val sh2 = "s" + "h"',
                'val pb4 = ProcessBuilder(sh2, "-c", cmd)',
                'val ls = "ls"',
                'val ok = ProcessBuilder(ls, "-la")',
                'val pb12 = ProcessBuilder(cmd, "-c")',
                'var sh3 = "sh"',
                'sh3 = "ls"',
                'val ok3 = ProcessBuilder(sh3, "-c", cmd)',
                'val s = """ProcessBuilder(sh, "-c", cmd)"""',
                '// ProcessBuilder(sh, "-c", cmd)',
                'val typed: String = "sh"',
                'val pb5 = ProcessBuilder(typed, "-c", cmd)',
                'val alias = sh',
                'val pb6 = ProcessBuilder(alias, "-c", cmd)',
                'val pb7 = ProcessBuilder(',
                '    sh, "-c", cmd)',
                'val pb8 = ProcessBuilder(List.of(sh, "-c", cmd))',
                'val pb9 = ProcessBuilder(listOf("s" + "h", "-c", cmd))',
                'val bash = "bash"',
                'val pb10 = ProcessBuilder(bash, "-c", cmd)',
                'val sh4 = "s"',
                'val pb11 = ProcessBuilder(sh4 + "h", "-c", cmd)',
            ],
            "extra_pb_var.java": [
                # Bentuk yang sama di Java (issue #2103): `String
                # sh = "sh"; new ProcessBuilder(sh, …)` wajib
                # menembak (baris 2); `new ProcessBuilder(ls, …)`
                # dengan `ls` memegang "ls" wajib bersih (baris 4).
                # Perluasan (issue #2122): baris 5 (pengenal `cmd`
                # tak dikenal) dan 6 (jalur absolut `"/bin/sh"`)
                # kini wajib menembak.
                'String sh = "sh";',
                'ProcessBuilder pb = new ProcessBuilder(sh, "-c");',
                'String ls = "ls";',
                'ProcessBuilder ok = new ProcessBuilder(ls, "-la");',
                'ProcessBuilder pb2 = new ProcessBuilder(cmd, "-c");',
                'ProcessBuilder pb3 = new ProcessBuilder("/bin/sh", "-c");',
            ],
            "extra_pb_2122.kt": [
                # ProcessBuilder buta parameter/.trim()/jalur
                # absolut (issue #2122, residu #2103): kelima
                # bentuk dari issue dulu 0 temuan (probe lewat
                # scan_text). Kini wajib menembak: 2 (parameter
                # fungsi `sh`), 5 (`sh.trim()` atas `sh = "sh"`),
                # 6 (literal `"/bin/sh"`), 8 (variabel memegang
                # `"/bin/sh"`), 9 (literal `"/usr/bin/bash"`),
                # 11 (variabel memegang `"/usr/bin/bash"`), 12
                # (`.trim()` atas variabel jalur absolut), 21
                # (variabel daftar yang elemen pertamanya "sh"),
                # 22 (pemanggil `getCommand()`), 26
                # (`.lowercase()` atas `"SH"`), 27 (`.trim()`
                # atas literal `" sh "`). Wajib bersih: 1/3
                # (pembuka/penutup fungsi), 4/7/10/15/18/20/25
                # (baris penugasan saja), 13 (literal `"ls"`),
                # 14 (`listOf("echo", "hi")`), 16 (`.trim()` atas
                # `"ls"`), 17 (jalur absolut bukan-shell
                # `"/usr/bin/ls"`), 19 (variabel daftar yang
                # elemen pertamanya `"ls"`), 23-24 (di dalam
                # string mentah / komentar).
                'fun run(sh: String) {',
                '    ProcessBuilder(sh, "-c", cmd)',
                '}',
                'val sh = "sh"',
                'val pb = ProcessBuilder(sh.trim(), "-c", cmd)',
                'val pb2 = ProcessBuilder("/bin/sh", "-c", cmd)',
                'val p = "/bin/sh"',
                'val pb3 = ProcessBuilder(p, "-c", cmd)',
                'val pb4 = ProcessBuilder("/usr/bin/bash", "-c", cmd)',
                'val b = "/usr/bin/bash"',
                'val pb5 = ProcessBuilder(b, "-c", cmd)',
                'val pb6 = ProcessBuilder(p.trim(), "-c", cmd)',
                'val ok = ProcessBuilder("ls", "-la")',
                'val ok2 = ProcessBuilder(listOf("echo", "hi"))',
                'val ls = "ls"',
                'val ok3 = ProcessBuilder(ls.trim(), "-la")',
                'val ok4 = ProcessBuilder("/usr/bin/ls", "-la")',
                'val args = listOf("ls", "-la")',
                'val ok5 = ProcessBuilder(args)',
                'val argsSh = listOf("sh", "-c", cmd)',
                'val pb7 = ProcessBuilder(argsSh)',
                'val pb8 = ProcessBuilder(getCommand(), "-c")',
                'val s = """ProcessBuilder("/bin/sh", "-c", cmd)"""',
                '// ProcessBuilder("/bin/sh", "-c", cmd)',
                'val SH = "SH"',
                'val pb9 = ProcessBuilder(SH.lowercase(), "-c", cmd)',
                'val pb10 = ProcessBuilder(" sh ".trim(), "-c", cmd)',
            ],
            "extra_pb_2151.kt": [
                # Setter .command() (issue #2151, residu #1980):
                # perintah diganti sesudah konstruksi — konstruktor
                # aman (`"ls"`) lalu setter shell dulu lolos total
                # (probe 0 temuan). Kini wajib menembak: 2
                # (literal `"sh"`), 6 (dibungkus listOf), 9
                # (variabel memegang `"sh"`), 14 (pengenal `cmd`
                # tak-dikenal — fail-closed seperti konstruktor),
                # 20 (penerima beranotasi tipe), 22 (bentuk Java
                # `new ProcessBuilder`). Wajib bersih: 1/3/5/8/
                # 11/13/19/21 (baris konstruksi/penugasan saja),
                # 4 (`"echo"`), 12 (variabel memegang `"ls"`),
                # 16 (penerima bukan ProcessBuilder), 17-18 (di
                # dalam komentar / string mentah).
                'val pb = ProcessBuilder("ls")',
                'pb.command("sh", "-c", "x")',
                'val ok = ProcessBuilder("ls")',
                'ok.command("echo", "hi")',
                'val pb2 = ProcessBuilder("ls")',
                'pb2.command(listOf("sh", "-c"))',
                'val sh = "sh"',
                'val pb3 = ProcessBuilder("ls")',
                'pb3.command(sh, "-c")',
                'val ls = "ls"',
                'val pb4 = ProcessBuilder("ls")',
                'pb4.command(ls, "-la")',
                'val pb5 = ProcessBuilder("ls")',
                'pb5.command(cmd, "-c")',
                'val lain = Runtime.getRuntime()',
                'lain.command("sh", "-c")',
                '// pb.command("sh", "-c")',
                'val s = """pb.command("sh", "-c")"""',
                'val pb6: ProcessBuilder = ProcessBuilder("ls")',
                'pb6.command("bash", "-c")',
                'ProcessBuilder pb7 = new ProcessBuilder("ls");',
                'pb7.command("sh", "-c");',
            ],
            "extra_pb_2154.kt": [
                # Sufiks string berargumen (issue #2154, residu
                # #2122): `ls.trim('x')`/`ls.substring(0, 2)`/
                # `ls.replace("l", "l")` dulu tertuduh buta lewat
                # pengenal tak-dikenal, padahal perintahnya jelas
                # `"ls"`, bukan shell. Kini nilainya dihitung dan
                # dibedakan dari `sh` yang sama bentuknya. Wajib
                # menembak: 6 (`sh.trim('x')` tetap "sh"), 7
                # (`sh.substring(0, 2)` tetap "sh"), 8
                # (`sh.replace("s", "s")` tetap "sh"), 9 (argumen
                # `trim` tak dikenal — fail-closed), 10 (argumen
                # `substring` tak dikenal — fail-closed), 14
                # (`substring` di luar batas — tak terhitung,
                # fail-closed), 15 (rantai atas "sh" tetap shell).
                # Wajib bersih: 2/3/4 (bentuk pemicu issue atas
                # "ls"), 11/12 (bentuk yang sama atas literal),
                # 13 (rantai atas "ls"), 16 (`replace` yang
                # mengubah "ls" jadi "ss"), 17 (`trim('x')` tak
                # memangkas spasi " sh "), 19 (`replace` yang
                # mengubah "sh" jadi "bh" — bukan shell lagi).
                'val ls = "ls"',
                'val ok = ProcessBuilder(ls.trim(\'x\'), "y")',
                'val ok2 = ProcessBuilder(ls.substring(0, 2), "y")',
                'val ok3 = ProcessBuilder(ls.replace("l", "l"), "y")',
                'val sh = "sh"',
                'val pb = ProcessBuilder(sh.trim(\'x\'), "-c", cmd)',
                'val pb2 = ProcessBuilder(sh.substring(0, 2), "-c")',
                'val pb3 = ProcessBuilder(sh.replace("s", "s"), "-c")',
                'val pb4 = ProcessBuilder(ls.trim(x), "y")',
                'val pb5 = ProcessBuilder(ls.substring(0, n), "y")',
                'val ok4 = ProcessBuilder("ls".trim(\'x\'), "y")',
                'val ok5 = ProcessBuilder("ls".substring(0, 2), "y")',
                'val ok6 = ProcessBuilder(ls.trim(\'x\').lowercase(), "y")',
                'val pb6 = ProcessBuilder(ls.substring(0, 99), "y")',
                'val pb7 = ProcessBuilder(sh.trim(\'x\').lowercase(), "-c")',
                'val ok7 = ProcessBuilder(ls.replace("l", "s"), "y")',
                'val ok8 = ProcessBuilder(" sh ".trim(\'x\'), "y")',
                'val sh2 = "sh"',
                'val ok9 = ProcessBuilder(sh2.replace("s", "b"), "-c")',
            ],
            "extra_pb_2164.kt": [
                # Literal bersufiks di jalur literal (issue #2164,
                # residu #2154): `ProcessBuilder("sh".replace("s",
                # "b"))` bernilai "bh", bukan shell — dulu tertuduh
                # lewat pola literal, karena jalur literal (pola
                # aturan + _PROCESS_BUILDER_SH_RE) tak menilai
                # sufiks, sementara jalur berargumen sudah menilai
                # sejak #2154. Kini nilainya dihitung di kedua
                # jalur. Wajib menembak: 2 (parameter fungsi `sh`
                # — pemicu lama #2122), 4 (`"sh"` polos), 5
                # (`"sh".trim()` tetap "sh"), 9 (`"sh".trim('x')`
                # tetap "sh"), 10 (`"sh".replace("s", "s")` tetap
                # "sh"), 13 (`" sh ".trim()` tetap "sh"),
                # 19 (`.trim()` terbungkus baris tetap "sh").
                # Wajib bersih: 6 (pemicu issue, `"bh"`), 7
                # (`"bash"` jadi `"besh"`), 8 (substring jadi
                # `"s"`), 11 (`.repeat(2)` jadi `"shsh"` — dulu
                # menembak fail-closed karena tak terhitung, kini
                # bersih sejak evaluator mengenal `repeat`, issue
                # #2189), 12 (pembungkus listOf + sufiks bersih),
                # 14/15 (rantai sufiks jadi `"bh"`), 16 (gabungan
                # literal jadi `"shx"`), 17-18 (sufiks terbungkus
                # baris jadi `"bh"`), 21 (literal `"ls"` + sufiks).
                # Baris 1/3 (pembuka/penutup fungsi) bersih.
                'fun run(sh: String) {',
                '    ProcessBuilder(sh, "-c", cmd)',
                '}',
                'val pb = ProcessBuilder("sh", "-c", cmd)',
                'val pb2 = ProcessBuilder("sh".trim(), "-c", cmd)',
                'val ok = ProcessBuilder("sh".replace("s", "b"))',
                'val ok2 = ProcessBuilder("bash".replace("a", "e"))',
                'val ok3 = ProcessBuilder("sh".substring(0, 1))',
                'val pb3 = ProcessBuilder("sh".trim(\'x\'), "-c", cmd)',
                'val pb4 = ProcessBuilder("sh".replace("s", "s"), "-c", cmd)',
                'val pb5 = ProcessBuilder("sh".repeat(2))',
                'val ok4 = ProcessBuilder(listOf("sh".replace("s", "b"), "-c"))',
                'val pb6 = ProcessBuilder(" sh ".trim(), "-c", cmd)',
                'val ok5 = ProcessBuilder("sh".trim().replace("s", "b"))',
                'val ok6 = ProcessBuilder("sh".replace("s", "b").trim())',
                'val ok7 = ProcessBuilder("sh" + "x")',
                'val pb7 = ProcessBuilder("sh"',
                '    .replace("s", "b"))',
                'val pb8 = ProcessBuilder("sh"',
                '    .trim())',
                'val ok8 = ProcessBuilder("ls".replace("l", "s"))',
            ],
            "extra_pb_2189.kt": [
                # Sufiks pengubah nilai (issue #2189, residu #2154):
                # evaluator dulu hanya mengenal `trim*`/`lowercase`/
                # `uppercase`/`substring`/`replace`, sehingga metode
                # apa pun yang tak dikenal — termasuk yang jelas
                # mengubah nilai menjauhi "sh" — berakhir tertuduh
                # fail-closed. Kini `drop`/`dropLast`/`take`/
                # `takeLast`/`removePrefix`/`removeSuffix`/
                # `replaceFirst`/`repeat`/`padStart`/`padEnd`/
                # `reversed` dihitung nilainya. Wajib bersih: 3-10
                # (kedelapan bentuk pemicu issue atas `sh`), 12
                # (rantai `trim().drop(1)`), 13-14 (bentuk yang sama
                # atas literal `"sh"`), 17 (`takeLast(1)` jadi
                # `"h"`), 18 (`padEnd(3, 'x')` jadi `"shx"`), 19
                # (`drop(99)` jadi `""`), 21 (`repeat(0)` jadi
                # `""`), 22 (`reversed()` jadi `"hs"`). Wajib
                # menembak: 11 (`.foo()` tak dikenal — nilainya tak
                # bisa dibuktikan bukan shell, tetap fail-closed),
                # 15 (`trim('x')` tetap `"sh"`), 16 (`replace("a",
                # "b")` tetap `"sh"`), 20 (`removePrefix("x")` tak
                # cocok — nilai tetap `"sh"`). Baris 1-2 (pembuka
                # dan penugasan) bersih.
                "class Pb2189 {",
                '    val sh = "sh"',
                '    fun a() = ProcessBuilder(sh.drop(1))',
                '    fun b() = ProcessBuilder(sh.dropLast(1))',
                '    fun c() = ProcessBuilder(sh.take(1))',
                '    fun d() = ProcessBuilder(sh.removePrefix("s"))',
                '    fun e() = ProcessBuilder(sh.removeSuffix("h"))',
                '    fun f() = ProcessBuilder(sh.replaceFirst("s", "x"))',
                '    fun g() = ProcessBuilder(sh.repeat(2))',
                '    fun h() = ProcessBuilder(sh.padStart(3))',
                '    fun i() = ProcessBuilder(sh.foo())',
                '    fun j() = ProcessBuilder(sh.trim().drop(1))',
                '    fun k() = ProcessBuilder("sh".drop(1))',
                '    fun l() = ProcessBuilder("sh".repeat(2))',
                "    fun m() = ProcessBuilder(sh.trim('x'))",
                '    fun n() = ProcessBuilder(sh.replace("a", "b"))',
                '    fun o() = ProcessBuilder(sh.takeLast(1))',
                "    fun p() = ProcessBuilder(sh.padEnd(3, 'x'))",
                '    fun q() = ProcessBuilder(sh.drop(99))',
                '    fun r() = ProcessBuilder(sh.removePrefix("x"))',
                '    fun s() = ProcessBuilder(sh.repeat(0))',
                '    fun t() = ProcessBuilder(sh.reversed())',
                "}",
            ],
            "extra_pb_2190.kt": [
                # Kurung pengelompok (issue #2190, residu #2122):
                # satu pasang kurung dulu mematikan aturan shell di
                # kedua jalur (konstruktor dan setter #2151).
                # Wajib menembak: 2 (`ProcessBuilder(("sh"))`), 4
                # (`pb.command(("sh"))` — setter), 6
                # (`ProcessBuilder((sh))` atas `sh = "sh"`), 8
                # (kurung ganda `(("sh"))`), 10 (`(cmd)` tak dikenal
                # — fail-closed seperti tanpa kurung), 11
                # (`listOf(("sh"))` — pembungkus + kurung). Wajib
                # bersih: 3/5 (konstruksi/penugasan saja), 7
                # (`("sh" + "x")` bernilai `"shx"` — bersih LEWAT
                # PENILAIAN, bukan lewat jalur buta), 9 (`("ls")`),
                # 12 (`(listOf("ls"))` — pembungkus di dalam kurung
                # tetap dikenali dan dinilai bukan-shell).
                "class Pb2190 {",
                '    val pb = ProcessBuilder(("sh"))',
                '    val pb2 = ProcessBuilder("ls")',
                '    pb2.command(("sh"))',
                '    val sh = "sh"',
                '    val pb3 = ProcessBuilder((sh))',
                '    val ok = ProcessBuilder(("sh" + "x"))',
                '    val pb4 = ProcessBuilder((("sh")))',
                '    val ok2 = ProcessBuilder(("ls"))',
                '    val ok3 = ProcessBuilder((cmd))',
                '    val ok4 = ProcessBuilder(listOf(("sh")))',
                '    val ok5 = ProcessBuilder((listOf("ls")))',
                "}",
            ],
            "extra_split_wrap.txt": [
                # Literal terbelah terbungkus/berantai/bentuk ulang
                # (issue #2073, residu #2049): baris 1-2 (`+` di
                # ujung baris), 3-4 (tanpa `+` di baris berikut),
                # 5 (5+15), 6 (4+4+12), 7-8 (`"X" * N`), dan 9
                # (kontrol 10+10) wajib menembak di baris literal
                # pertamanya; baris 10 (lanjutan 3), 11 (total 9,
                # tepat di bawah ambang), dan 12 (`"B" * 5`) wajib
                # bersih; baris 13 (`"AB" * 5` = 10, tepat di
                # ambang) wajib menembak. Baris 9 membawa marker
                # karena pola sebaris lama juga cocok pada baris
                # sumber ini. Rakit lewat variabel satu lompatan
                # (issue #2102, residu #2073): baris 14 (`a`
                # memegang `"ghp_"`, `b` memegang literal 20
                # karakter, `x = a + b`) kini WAJIB menembak —
                # bukan lagi residu; baris 16 (`c` memegang
                # `"ghp_"`, lanjutan `.repeat(36)`) wajib
                # menembak; baris 15 (`c + d`, `d` tak pernah
                # dipegangi literal — issue #2123) kini WAJIB
                # menembak; baris 17 (lanjutan `"abc"` pendek)
                # wajib bersih.
                '"ghp_" +',
                '    "AAAAAAAAAAAAAAAAAAAA"',
                '"ghp_"',
                '    "AAAAAAAAAAAAAAAAAAAA"',
                '"ghp_" + "AAAAA" + "AAAAAAAAAAAAAAA"',
                '"ghp_" + "AAAA" + "AAAA" + "AAAAAAAAAAAA"',
                '"ghp_" + "B" * 36',
                '"ghp_" + "A" * 32',
                '"ghp_" + "AAAAAAAAAA" + "AAAAAAAAAA"',  # audit-ignore: secret_split_literal
                '"ghp_" + "abc"',
                '"ghp_" + "AAAAA" + "AAAA"',
                '"ghp_" + "B" * 5',
                '"ghp_" + "AB" * 5',
                'a = "ghp_"; b = "AAAAAAAAAAAAAAAAAAAA"; x = a + b',
                'c = "ghp_"; x = c + d',
                'c = "ghp_"; x = c + "A".repeat(36)',
                'c = "ghp_"; x = c + "abc"',
            ],
            "extra_split_wrap.kt": [
                # Bentuk yang sama di Kotlin (issue #2073): baris
                # 1-2 dan 3-4 terbungkus, baris 5 rantai pendek,
                # baris 7 kontrol sebaris yang sudah tertangkap —
                # semuanya wajib menembak di baris awalnya; baris
                # 6 (`"abc"` pendek) wajib bersih. Baris 7 membawa
                # marker karena pola sebaris lama juga cocok pada
                # baris sumber ini. Bentuk ulang `.repeat(N)` dan
                # rakit lewat variabel (issue #2102, residu #2073):
                # baris 9 (`prefix` memegang `"ghp_"`, lanjutan
                # literal 20 karakter), 10 (lanjutan
                # `"A".repeat(36)`), 13 (`"ghp_" + "A".repeat(36)`
                # — pemicu tersederhana issue), dan 15
                # (`"AB".repeat(5)` = 10, tepat di ambang) wajib
                # menembak; baris 8 (penugasan awalan saja), 12
                # (lanjutan `"abc"` pendek), dan 14
                # (`"A".repeat(5)` = 5, di bawah ambang) wajib
                # bersih; baris 11 (`prefix + suffix`, `suffix`
                # tak dikenal — issue #2123) kini WAJIB menembak.
                'val a = "ghp_" +',
                '    "AAAAAAAAAAAAAAAAAAAA"',
                'val b = "ghp_"',
                '    "AAAAAAAAAAAAAAAAAAAA"',
                'val c = "ghp_" + "AAAAA" + "AAAAAAAAAAAAAAA"',
                'val d = "ghp_" + "abc"',
                'val e = "ghp_" + "AAAAAAAAAA"',  # audit-ignore: secret_split_literal
                'val prefix = "ghp_"',
                'val p = prefix + "AAAAAAAAAAAAAAAAAAAA"',
                'val q = prefix + "A".repeat(36)',
                'val r = prefix + suffix',
                'val s = prefix + "abc"',
                'val t = "ghp_" + "A".repeat(36)',
                'val u = "ghp_" + "A".repeat(5)',
                'val v = "ghp_" + "AB".repeat(5)',
            ],
            "extra_split_2123.txt": [
                # Pengenal tak-dikenal sebagai sufiks (issue
                # #2123, residu #2102): baris 1 (pemicu issue,
                # `a + suffix`), 2 (hasil pemanggil
                # `getSuffix()`), 3 (akses field `suffix.name`),
                # 9 (`sk_live_` + `token`), 10 (`github_pat_` +
                # `rest`), 11 (rantai sesudah pengenal
                # tak-dikenal), 12 (indeks tunggal + literal 12),
                # dan 13 (`.length` + literal 12) wajib menembak;
                # baris 4 (sufiks memegang literal pendek, 2),
                # 5 (`.length`, angka), 6 (indeks tunggal, satu
                # karakter), 7 (penugasan terakhir tak berawalan),
                # 8 (`b` tak memegang awalan), dan 14 (komentar)
                # wajib bersih.
                'a = "ghp_"; x = a + suffix',
                'a = "ghp_"; x = a + getSuffix()',
                'a = "ghp_"; x = a + suffix.name',
                'a = "ghp_"; b = "ab"; x = a + b',
                'a = "ghp_"; x = a + suffix.length',
                'a = "ghp_"; x = a + suffix[0]',
                'a = "ghp_"; a = "label-"; x = a + suffix',
                'a = "ghp_"; x = b + suffix',
                'a = "sk_live_"; x = a + token',
                'a = "github_pat_"; x = a + rest',
                'a = "ghp_"; x = a + suffix + "AAAAAAAAAAAA"',
                'a = "ghp_"; x = a + suffix[0] + "AAAAAAAAAAAA"',
                'a = "ghp_"; x = a + suffix.length + "AAAAAAAAAAAA"',
                '// a = "ghp_"; x = a + suffix',
            ],
            "extra_split_2123.kt": [
                # Bentuk yang sama di Kotlin (issue #2123):
                # baris 2 (`prefix + suffix`), 6 (hasil
                # pemanggil), dan 10 (`sk_live_` + `token`)
                # wajib menembak; baris 1/9 (penugasan awalan
                # saja), 3 (`.length`), 4-5 (sufiks memegang
                # literal pendek), 7 (`other` tak berawalan), 8
                # (indeks tunggal), 11 (di dalam string mentah),
                # dan 12 (komentar) wajib bersih.
                'val prefix = "ghp_"',
                'val x = prefix + suffix',
                'val y = prefix + suffix.length',
                'val short = "ab"',
                'val z = prefix + short',
                'val w = prefix + getSuffix()',
                'val v = other + suffix',
                'val u = prefix + suffix[0]',
                'val p2 = "sk_live_"',
                'val t = p2 + token',
                'val s = """x = prefix + suffix"""',
                '// val q = prefix + suffix',
            ],
            "extra_split_2146.txt": [
                # Alias satu lompatan (issue #2146, residu #2102):
                # baris 1 (pemicu issue, `c = a` lalu `c + …`),
                # 2 (alias dua lompatan — dugaan issue, ternyata
                # ikut lolos), 3 (alias + sufiks variabel yang
                # memegang literal 20), 4 (alias + sufiks
                # tak-dikenal, fail-closed #2123), 9 (alias
                # memotret isi saat alias dibuat — penugasan ulang
                # sumber sesudahnya tak mengubah alias), 10
                # (kontrol tanpa alias), 11 (rantai tiga lompatan),
                # dan 14 (alias atas pemegang rantai literal)
                # wajib menembak; baris 5 (alias atas non-awalan),
                # 6 (alias ditimpa literal non-awalan), 7
                # (sufiks pendek), 8 (alias sebelum sumber
                # dipegangi literal), 12 (komentar), dan 13
                # (`c = a.length`, bukan string) wajib bersih.
                # Tiap kasus memakai nama sendiri: peta tetapan
                # berlaku se-berkas, jadi nama yang dipakai ulang
                # antar-baris akan saling mewarisi.
                'a1 = "ghp_"; c1 = a1; x1 = c1 + "' + "A" * 36 + '"',  # audit-ignore: secret_split_literal
                'a2 = "ghp_"; c2 = a2; d2 = c2; x2 = d2 + "' + "A" * 36 + '"',  # audit-ignore: secret_split_literal
                'a3 = "ghp_"; c3 = a3; b3 = "' + "A" * 20 + '"; x3 = c3 + b3',  # audit-ignore: secret_split_literal
                'a4 = "ghp_"; c4 = a4; x4 = c4 + suffix',
                'a5 = "label-"; c5 = a5; x5 = c5 + suffix',
                'a6 = "ghp_"; c6 = a6; c6 = "label-"; x6 = c6 + "' + "A" * 36 + '"',  # audit-ignore: secret_split_literal
                'a7 = "ghp_"; c7 = a7; x7 = c7 + "abc"',
                'c8 = a8; a8 = "ghp_"; x8 = c8 + "' + "A" * 36 + '"',  # audit-ignore: secret_split_literal
                'a9 = "ghp_"; c9 = a9; a9 = "label-"; x9 = c9 + "' + "A" * 36 + '"',  # audit-ignore: secret_split_literal
                'a10 = "ghp_"; c10 = a10; x10 = a10 + "' + "A" * 36 + '"',  # audit-ignore: secret_split_literal
                'a11 = "ghp_"; b11 = a11; c11 = b11; d11 = c11; x11 = d11 + "' + "A" * 36 + '"',  # audit-ignore: secret_split_literal
                '// a12 = "ghp_"; c12 = a12; x12 = c12 + "' + "A" * 36 + '"',  # audit-ignore: secret_split_literal
                'a13 = "ghp_"; c13 = a13.length; x13 = c13 + "' + "A" * 36 + '"',  # audit-ignore: secret_split_literal
                'a14 = "ghp_" + "AAAA"; c14 = a14; x14 = c14 + "' + "A" * 36 + '"',  # audit-ignore: secret_split_literal
            ],
            "extra_split_2146.kt": [
                # Bentuk yang sama di Kotlin (issue #2146):
                # baris 3 (alias satu lompatan), 7 (alias dua
                # lompatan), dan 23 (alias + sufiks tak-dikenal)
                # wajib menembak; baris 1-2/4-6/8-9/11-13/17-19/
                # 21-22 (penugasan/alias saja), 10 (alias atas
                # non-awalan), 14 (alias ditimpa literal
                # non-awalan), 15-16 (string mentah/komentar),
                # dan 20 (sufiks memegang literal pendek) wajib
                # bersih.
                'val a1 = "ghp_"',
                'val c1 = a1',
                'val x1 = c1 + "' + "A" * 36 + '"',
                'val a2 = "ghp_"',
                'val c2 = a2',
                'val d2 = c2',
                'val x2 = d2 + "' + "A" * 36 + '"',
                'val a3 = "label-"',
                'val c3 = a3',
                'val x3 = c3 + suffix',
                'val a4 = "ghp_"',
                'val c4 = a4',
                'c4 = "label-"',
                'val x4 = c4 + "' + "A" * 36 + '"',
                'val s = """x = c1 + suffix"""',
                '// val q = c1 + "' + "A" * 36 + '"',
                'val a5 = "ghp_"',
                'val c5 = a5',
                'val b5 = "ab"',
                'val x5 = c5 + b5',
                'val a6 = "ghp_"',
                'val c6 = a6',
                'val x6 = c6 + suffix',
            ],
            "extra_split_2147.txt": [
                # Rakit di luar rantai `+` (issue #2147): baris 1
                # (`+=` pemicu issue), 3 (`+=` sufiks tak-dikenal,
                # fail-closed #2123), 4 (`+=` sufiks variabel yang
                # memegang literal 20), 7 (StringBuilder pemicu
                # issue), 8 (append 5+5 tepat di ambang), 11
                # (`.format` pemicu issue), 14 (`String.format`
                # statis), dan 15 (`.format` sufiks tak-dikenal)
                # wajib menembak; baris 2 (`+=` pendek), 5
                # (`+=` sufiks pendek), 6 (`+=` sesudah ditimpa
                # non-awalan), 9 (append pendek), 10 (builder
                # tanpa awalan), 12 (`.format` pendek), 13
                # (`.format` tanpa awalan), 16 (komentar), 17
                # (append 5+4 di bawah ambang), dan 18 (`%%`
                # bukan placeholder) wajib bersih. Tiap kasus
                # memakai nama sendiri (peta tetapan se-berkas).
                'x1 = "ghp_"; x1 += "' + "A" * 36 + '"',  # audit-ignore: secret_split_literal
                'x2 = "ghp_"; x2 += "abc"',
                'x3 = "ghp_"; x3 += suffix',
                'x4 = "ghp_"; b4 = "' + "A" * 20 + '"; x4 += b4',  # audit-ignore: secret_split_literal
                'x5 = "ghp_"; b5 = "ab"; x5 += b5',
                'x6 = "ghp_"; x6 = "label-"; x6 += "' + "A" * 36 + '"',  # audit-ignore: secret_split_literal
                'sb7 = StringBuilder("ghp_"); sb7.append("' + "A" * 36 + '")',
                'sb8 = StringBuilder("ghp_"); sb8.append("AAAAA"); sb8.append("AAAAA")',
                'sb9 = StringBuilder("ghp_"); sb9.append("abc")',
                'sb10 = StringBuilder("label-"); sb10.append("' + "A" * 36 + '")',
                'x11 = "ghp_%s".format("' + "A" * 36 + '")',  # audit-ignore: secret_split_literal
                'x12 = "ghp_%s".format("abc")',
                'x13 = "label-%s".format("' + "A" * 36 + '")',
                'x14 = String.format("ghp_%s", "' + "A" * 36 + '")',
                'x15 = "ghp_%s".format(suffix)',
                '// x16 = "ghp_"; x16 += "' + "A" * 36 + '"',  # audit-ignore: secret_split_literal
                'sb17 = StringBuilder("ghp_"); sb17.append("AAAAA"); sb17.append("AAAA")',
                'x18 = "ghp_%%s".format("' + "A" * 36 + '")',  # audit-ignore: secret_split_literal
            ],
            "extra_split_2147.kt": [
                # Bentuk yang sama di Kotlin (issue #2147):
                # baris 2 (`+=`), 7 (append berantai lintas baris
                # — dugaan issue, ternyata ikut lolos), 10
                # (`.format`), 12 (`String.format`), dan 15
                # (append kedua sesudah append pembawa awalan)
                # wajib menembak; baris 1/3/5/8/13-14/16-17
                # (penugasan/konstruksi saja), 4 (`+=` pendek), 6
                # (append pertama 5, di bawah ambang), 9 (append
                # pendek), 11 (`.format` pendek), 18 (`+=`
                # sesudah ditimpa non-awalan), 19-20 (string
                # mentah/komentar), dan 21-22 (`StringBuffer`,
                # residu) wajib bersih.
                'var p1 = "ghp_"',
                'p1 += "' + "A" * 36 + '"',
                'var p2 = "ghp_"',
                'p2 += "abc"',
                'val sb1 = StringBuilder("ghp_")',
                'sb1.append("AAAAA")',
                '    .append("' + "A" * 36 + '")',
                'val sb2 = StringBuilder("ghp_")',
                'sb2.append("abc")',
                'val f1 = "ghp_%s".format("' + "A" * 36 + '")',  # audit-ignore: secret_split_literal
                'val f2 = "ghp_%s".format("abc")',
                'val f3 = String.format("ghp_%s", "' + "A" * 36 + '")',
                'val sb3 = StringBuilder()',
                'sb3.append("ghp_")',
                'sb3.append("' + "A" * 36 + '")',
                'var p3 = "ghp_"',
                'p3 = "label-"',
                'p3 += "' + "A" * 36 + '"',
                'val s = """sb1.append("AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA")"""',
                '// sb1.append("AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA")',
                'val sb4 = StringBuffer("ghp_")',
                'sb4.append("' + "A" * 36 + '")',
            ],
            "extra_split_2181.txt": [
                # Bentuk belah keluarga OpenAI/Anthropic (issue
                # #2181): baris 1 (`sk-proj-` + 36), 2
                # (`sk-ant-api03-` + 36), 3 (`sk-ant-oat01-` + 36),
                # dan 4 (`sk-` + 48) wajib menembak
                # secret_split_literal; baris 5 (`sk-proj-` +
                # lanjutan pendek) dan 6 (`mask-` + 36, tanpa
                # batas kata) wajib bersih.
                'k1 = "sk-proj-" + "' + "B" * 36 + '"',  # audit-ignore: secret_split_literal
                'k2 = "sk-ant-api03-" + "' + "F" * 36 + '"',  # audit-ignore: secret_split_literal
                'k3 = "sk-ant-oat01-" + "' + "K" * 36 + '"',  # audit-ignore: secret_split_literal
                'k4 = "sk-" + "' + "E" * 48 + '"',  # audit-ignore: secret_split_literal
                'k5 = "sk-proj-" + "abc"',
                'k6 = "mask-" + "' + "A" * 36 + '"',
            ],
            "extra_split_2181.kt": [
                # Bentuk yang sama di Kotlin (issue #2181):
                # baris 1-4 wajib menembak secret_split_literal;
                # baris 5-6 wajib bersih.
                'val k1 = "sk-proj-" + "' + "B" * 36 + '"',  # audit-ignore: secret_split_literal
                'val k2 = "sk-ant-api03-" + "' + "F" * 36 + '"',  # audit-ignore: secret_split_literal
                'val k3 = "sk-ant-oat01-" + "' + "K" * 36 + '"',  # audit-ignore: secret_split_literal
                'val k4 = "sk-" + "' + "E" * 48 + '"',  # audit-ignore: secret_split_literal
                'val k5 = "sk-proj-" + "abc"',
                'val k6 = "mask-" + "' + "A" * 36 + '"',
            ],
            "extra_split_2211.txt": [
                # Bentuk belah 12 keluarga token modern (issue
                # #2211): baris 1-12 (satu per keluarga, lanjutan
                # 20 karakter) wajib menembak
                # secret_split_literal; baris 13 (belahan
                # lanjutan pendek) dan 14-17 (kata yang kebetulan
                # mengandung awalan: `msg.`, `a1//`, `KeyJ`,
                # `shf_`) wajib bersih.
                'k1 = "dop_v1_" + "' + "A" * 20 + '"',  # audit-ignore: secret_split_literal
                'k2 = "shpat_" + "' + "B" * 20 + '"',  # audit-ignore: secret_split_literal
                'k3 = "sq0atp-" + "' + "C" * 20 + '"',  # audit-ignore: secret_split_literal
                'k4 = "hf_" + "' + "D" * 20 + '"',  # audit-ignore: secret_split_literal
                'k5 = "gsk_" + "' + "E" * 20 + '"',  # audit-ignore: secret_split_literal
                'k6 = "SG." + "' + "F" * 20 + '"',  # audit-ignore: secret_split_literal
                'k7 = "xai-" + "' + "G" * 20 + '"',  # audit-ignore: secret_split_literal
                'k8 = "pplx-" + "' + "H" * 20 + '"',  # audit-ignore: secret_split_literal
                'k9 = "ya29." + "' + "I" * 20 + '"',  # audit-ignore: secret_split_literal
                'k10 = "GOCSPX-" + "' + "J" * 20 + '"',  # audit-ignore: secret_split_literal
                'k11 = "1//" + "' + "K" * 20 + '"',  # audit-ignore: secret_split_literal
                'k12 = "eyJ" + "' + "L" * 20 + '"',  # audit-ignore: secret_split_literal
                'k13 = "dop_v1_" + "abc"',
                'k14 = "msg." + "' + "A" * 20 + '"',
                'k15 = "a1//" + "' + "A" * 20 + '"',
                'k16 = "KeyJ" + "' + "A" * 20 + '"',
                'k17 = "shf_" + "' + "A" * 20 + '"',
            ],
            "extra_split_2211.kt": [
                # Bentuk yang sama di Kotlin (issue #2211):
                # baris 1-12 wajib menembak
                # secret_split_literal; baris 13-17 wajib bersih.
                'val k1 = "dop_v1_" + "' + "A" * 20 + '"',  # audit-ignore: secret_split_literal
                'val k2 = "shpat_" + "' + "B" * 20 + '"',  # audit-ignore: secret_split_literal
                'val k3 = "sq0atp-" + "' + "C" * 20 + '"',  # audit-ignore: secret_split_literal
                'val k4 = "hf_" + "' + "D" * 20 + '"',  # audit-ignore: secret_split_literal
                'val k5 = "gsk_" + "' + "E" * 20 + '"',  # audit-ignore: secret_split_literal
                'val k6 = "SG." + "' + "F" * 20 + '"',  # audit-ignore: secret_split_literal
                'val k7 = "xai-" + "' + "G" * 20 + '"',  # audit-ignore: secret_split_literal
                'val k8 = "pplx-" + "' + "H" * 20 + '"',  # audit-ignore: secret_split_literal
                'val k9 = "ya29." + "' + "I" * 20 + '"',  # audit-ignore: secret_split_literal
                'val k10 = "GOCSPX-" + "' + "J" * 20 + '"',  # audit-ignore: secret_split_literal
                'val k11 = "1//" + "' + "K" * 20 + '"',  # audit-ignore: secret_split_literal
                'val k12 = "eyJ" + "' + "L" * 20 + '"',  # audit-ignore: secret_split_literal
                'val k13 = "dop_v1_" + "abc"',
                'val k14 = "msg." + "' + "A" * 20 + '"',
                'val k15 = "a1//" + "' + "A" * 20 + '"',
                'val k16 = "KeyJ" + "' + "A" * 20 + '"',
                'val k17 = "shf_" + "' + "A" * 20 + '"',
            ],
            "extra_split_2257.txt": [
                # Bentuk belah 38 keluarga token runtime (issue
                # #2257): baris 1-38 (satu per keluarga, lanjutan
                # 20 karakter; `pat` lanjutan 14 + `.` + 20)
                # wajib menembak secret_split_literal; baris 39
                # (belahan lanjutan pendek) dan 40-46 (kata
                # biasa berawalan generik-pendek: `pattern`,
                # `secret_key`, `ACCESS`, `SKILL`, `key-value`,
                # `fw_update`, `mask-`) wajib bersih.
                'k1 = "sk-svcacct-" + "' + "B" * 20 + '"',  # audit-ignore: secret_split_literal
                'k2 = "sk-admin-" + "' + "B" * 20 + '"',  # audit-ignore: secret_split_literal
                'k3 = "sk-or-v1-" + "' + "a" * 20 + '"',  # audit-ignore: secret_split_literal
                'k4 = "sk-ant-admin01-" + "' + "B" * 20 + '"',  # audit-ignore: secret_split_literal
                'k5 = "r8_" + "' + "A" * 20 + '"',  # audit-ignore: secret_split_literal
                'k6 = "pypi-" + "' + "A" * 20 + '"',  # audit-ignore: secret_split_literal
                'k7 = "dckr_pat_" + "' + "A" * 20 + '"',  # audit-ignore: secret_split_literal
                'k8 = "gldt-" + "' + "A" * 20 + '"',  # audit-ignore: secret_split_literal
                'k9 = "glrt-" + "' + "A" * 20 + '"',  # audit-ignore: secret_split_literal
                'k10 = "glcbt-" + "' + "A" * 20 + '"',  # audit-ignore: secret_split_literal
                'k11 = "glptt-" + "' + "A" * 20 + '"',  # audit-ignore: secret_split_literal
                'k12 = "gloas-" + "' + "A" * 20 + '"',  # audit-ignore: secret_split_literal
                'k13 = "xapp-" + "' + "A" * 20 + '"',  # audit-ignore: secret_split_literal
                'k14 = "xoxo-" + "' + "A" * 20 + '"',  # audit-ignore: secret_split_literal
                'k15 = "sbp_" + "' + "A" * 20 + '"',  # audit-ignore: secret_split_literal
                'k16 = "lin_api_" + "' + "A" * 20 + '"',  # audit-ignore: secret_split_literal
                'k17 = "shppa_" + "' + "A" * 20 + '"',  # audit-ignore: secret_split_literal
                'k18 = "shpca_" + "' + "A" * 20 + '"',  # audit-ignore: secret_split_literal
                'k19 = "shpss_" + "' + "A" * 20 + '"',  # audit-ignore: secret_split_literal
                'k20 = "ntn_" + "' + "A" * 20 + '"',  # audit-ignore: secret_split_literal
                'k21 = "dapi" + "' + "a" * 20 + '"',  # audit-ignore: secret_split_literal
                'k22 = "ATATT3" + "' + "A" * 20 + '"',  # audit-ignore: secret_split_literal
                'k23 = "glsa_" + "' + "A" * 20 + '"',  # audit-ignore: secret_split_literal
                'k24 = "glc_" + "' + "A" * 20 + '"',  # audit-ignore: secret_split_literal
                'k25 = "tvly-" + "' + "A" * 20 + '"',  # audit-ignore: secret_split_literal
                'k26 = "fw_" + "' + "A" * 20 + '"',  # audit-ignore: secret_split_literal
                'k27 = "dp.pt." + "' + "A" * 20 + '"',  # audit-ignore: secret_split_literal
                'k28 = "SK" + "' + "a" * 20 + '"',  # audit-ignore: secret_split_literal
                'k29 = "AC" + "' + "a" * 20 + '"',  # audit-ignore: secret_split_literal
                'k30 = "xkeysib-" + "' + "a" * 20 + '"',  # audit-ignore: secret_split_literal
                'k31 = "PMAK-" + "' + "A" * 20 + '"',  # audit-ignore: secret_split_literal
                'k32 = "pscale_tkn_" + "' + "A" * 20 + '"',  # audit-ignore: secret_split_literal
                'k33 = "fo1_" + "' + "A" * 20 + '"',  # audit-ignore: secret_split_literal
                'k34 = "tskey-api-" + "' + "A" * 20 + '"',  # audit-ignore: secret_split_literal
                'k35 = "tskey-auth-" + "' + "A" * 20 + '"',  # audit-ignore: secret_split_literal
                'k36 = "secret_" + "' + "A" * 20 + '"',  # audit-ignore: secret_split_literal
                'k37 = "pat" + "' + "A" * 14 + "." + "a" * 20 + '"',  # audit-ignore: secret_split_literal
                'k38 = "key-" + "' + "a" * 20 + '"',  # audit-ignore: secret_split_literal
                'k39 = "sk-svcacct-" + "abc"',
                'k40 = "pattern" + "' + "A" * 20 + '"',
                'k41 = "secret_key" + "' + "A" * 20 + '"',
                'k42 = "ACCESS" + "' + "A" * 20 + '"',
                'k43 = "SKILL" + "' + "A" * 20 + '"',
                'k44 = "key-value" + "' + "A" * 20 + '"',
                'k45 = "fw_update" + "' + "A" * 20 + '"',
                'k46 = "mask-" + "' + "A" * 36 + '"',
            ],
            "extra_split_2257.kt": [
                # Bentuk yang sama di Kotlin (issue #2257):
                # baris 1-38 wajib menembak
                # secret_split_literal; baris 39-46 wajib bersih.
                'val k1 = "sk-svcacct-" + "' + "B" * 20 + '"',  # audit-ignore: secret_split_literal
                'val k2 = "sk-admin-" + "' + "B" * 20 + '"',  # audit-ignore: secret_split_literal
                'val k3 = "sk-or-v1-" + "' + "a" * 20 + '"',  # audit-ignore: secret_split_literal
                'val k4 = "sk-ant-admin01-" + "' + "B" * 20 + '"',  # audit-ignore: secret_split_literal
                'val k5 = "r8_" + "' + "A" * 20 + '"',  # audit-ignore: secret_split_literal
                'val k6 = "pypi-" + "' + "A" * 20 + '"',  # audit-ignore: secret_split_literal
                'val k7 = "dckr_pat_" + "' + "A" * 20 + '"',  # audit-ignore: secret_split_literal
                'val k8 = "gldt-" + "' + "A" * 20 + '"',  # audit-ignore: secret_split_literal
                'val k9 = "glrt-" + "' + "A" * 20 + '"',  # audit-ignore: secret_split_literal
                'val k10 = "glcbt-" + "' + "A" * 20 + '"',  # audit-ignore: secret_split_literal
                'val k11 = "glptt-" + "' + "A" * 20 + '"',  # audit-ignore: secret_split_literal
                'val k12 = "gloas-" + "' + "A" * 20 + '"',  # audit-ignore: secret_split_literal
                'val k13 = "xapp-" + "' + "A" * 20 + '"',  # audit-ignore: secret_split_literal
                'val k14 = "xoxo-" + "' + "A" * 20 + '"',  # audit-ignore: secret_split_literal
                'val k15 = "sbp_" + "' + "A" * 20 + '"',  # audit-ignore: secret_split_literal
                'val k16 = "lin_api_" + "' + "A" * 20 + '"',  # audit-ignore: secret_split_literal
                'val k17 = "shppa_" + "' + "A" * 20 + '"',  # audit-ignore: secret_split_literal
                'val k18 = "shpca_" + "' + "A" * 20 + '"',  # audit-ignore: secret_split_literal
                'val k19 = "shpss_" + "' + "A" * 20 + '"',  # audit-ignore: secret_split_literal
                'val k20 = "ntn_" + "' + "A" * 20 + '"',  # audit-ignore: secret_split_literal
                'val k21 = "dapi" + "' + "a" * 20 + '"',  # audit-ignore: secret_split_literal
                'val k22 = "ATATT3" + "' + "A" * 20 + '"',  # audit-ignore: secret_split_literal
                'val k23 = "glsa_" + "' + "A" * 20 + '"',  # audit-ignore: secret_split_literal
                'val k24 = "glc_" + "' + "A" * 20 + '"',  # audit-ignore: secret_split_literal
                'val k25 = "tvly-" + "' + "A" * 20 + '"',  # audit-ignore: secret_split_literal
                'val k26 = "fw_" + "' + "A" * 20 + '"',  # audit-ignore: secret_split_literal
                'val k27 = "dp.pt." + "' + "A" * 20 + '"',  # audit-ignore: secret_split_literal
                'val k28 = "SK" + "' + "a" * 20 + '"',  # audit-ignore: secret_split_literal
                'val k29 = "AC" + "' + "a" * 20 + '"',  # audit-ignore: secret_split_literal
                'val k30 = "xkeysib-" + "' + "a" * 20 + '"',  # audit-ignore: secret_split_literal
                'val k31 = "PMAK-" + "' + "A" * 20 + '"',  # audit-ignore: secret_split_literal
                'val k32 = "pscale_tkn_" + "' + "A" * 20 + '"',  # audit-ignore: secret_split_literal
                'val k33 = "fo1_" + "' + "A" * 20 + '"',  # audit-ignore: secret_split_literal
                'val k34 = "tskey-api-" + "' + "A" * 20 + '"',  # audit-ignore: secret_split_literal
                'val k35 = "tskey-auth-" + "' + "A" * 20 + '"',  # audit-ignore: secret_split_literal
                'val k36 = "secret_" + "' + "A" * 20 + '"',  # audit-ignore: secret_split_literal
                'val k37 = "pat" + "' + "A" * 14 + "." + "a" * 20 + '"',  # audit-ignore: secret_split_literal
                'val k38 = "key-" + "' + "a" * 20 + '"',  # audit-ignore: secret_split_literal
                'val k39 = "sk-svcacct-" + "abc"',
                'val k40 = "pattern" + "' + "A" * 20 + '"',
                'val k41 = "secret_key" + "' + "A" * 20 + '"',
                'val k42 = "ACCESS" + "' + "A" * 20 + '"',
                'val k43 = "SKILL" + "' + "A" * 20 + '"',
                'val k44 = "key-value" + "' + "A" * 20 + '"',
                'val k45 = "fw_update" + "' + "A" * 20 + '"',
                'val k46 = "mask-" + "' + "A" * 36 + '"',
            ],
            "extra_split_2259.txt": [
                # Bentuk belah 15 keluarga token runtime (issue
                # #2259): baris 1-15 (satu per keluarga, lanjutan
                # 20 karakter; Discord belah segmen-1 | sisa,
                # Slack belah .../Txxxxxxxx | /Bxxxxxxxx/...)
                # wajib menembak secret_split_literal; baris 16
                # (belahan lanjutan pendek) dan 17-19 (kata
                # 23-huruf berawalan `M`, token Discord huruf
                # kecil, `mask-`) wajib bersih.
                'k1 = "sk-" + "' + "a" * 20 + '"',  # audit-ignore: secret_split_literal
                'k2 = "sq0csp-" + "' + "A" * 20 + '"',  # audit-ignore: secret_split_literal
                'k3 = "doo_v1_" + "' + "a" * 20 + '"',  # audit-ignore: secret_split_literal
                'k4 = "dor_v1_" + "' + "a" * 20 + '"',  # audit-ignore: secret_split_literal
                'k5 = "M' + "A" * 23 + '" + ".' + "B" * 6 + "." + "C" * 27 + '"',  # audit-ignore: secret_split_literal
                'k6 = "https://hooks.slack.com/services/T' + "A" * 8 + '" + "/B' + "B" * 8 + "/" + "C" * 24 + '"',  # audit-ignore: secret_split_literal
                'k7 = "ABIA" + "' + "A" * 20 + '"',  # audit-ignore: secret_split_literal
                'k8 = "ACCA" + "' + "A" * 20 + '"',  # audit-ignore: secret_split_literal
                'k9 = "AIDA" + "' + "A" * 20 + '"',  # audit-ignore: secret_split_literal
                'k10 = "AROA" + "' + "A" * 20 + '"',  # audit-ignore: secret_split_literal
                'k11 = "AGPA" + "' + "A" * 20 + '"',  # audit-ignore: secret_split_literal
                'k12 = "AIPA" + "' + "A" * 20 + '"',  # audit-ignore: secret_split_literal
                'k13 = "ANPA" + "' + "A" * 20 + '"',  # audit-ignore: secret_split_literal
                'k14 = "ANVA" + "' + "A" * 20 + '"',  # audit-ignore: secret_split_literal
                'k15 = "APKA" + "' + "A" * 20 + '"',  # audit-ignore: secret_split_literal
                'k16 = "sq0csp-" + "abc"',
                'k17 = "MessageNotification1234" + "' + "A" * 20 + '"',
                'k18 = "m' + "A" * 23 + "." + "B" * 6 + '" + ".' + "C" * 27 + '"',
                'k19 = "mask-" + "' + "A" * 36 + '"',
            ],
            "extra_split_2259.kt": [
                # Bentuk yang sama di Kotlin (issue #2259):
                # baris 1-15 wajib menembak
                # secret_split_literal; baris 16-19 wajib bersih.
                'val k1 = "sk-" + "' + "a" * 20 + '"',  # audit-ignore: secret_split_literal
                'val k2 = "sq0csp-" + "' + "A" * 20 + '"',  # audit-ignore: secret_split_literal
                'val k3 = "doo_v1_" + "' + "a" * 20 + '"',  # audit-ignore: secret_split_literal
                'val k4 = "dor_v1_" + "' + "a" * 20 + '"',  # audit-ignore: secret_split_literal
                'val k5 = "M' + "A" * 23 + '" + ".' + "B" * 6 + "." + "C" * 27 + '"',  # audit-ignore: secret_split_literal
                'val k6 = "https://hooks.slack.com/services/T' + "A" * 8 + '" + "/B' + "B" * 8 + "/" + "C" * 24 + '"',  # audit-ignore: secret_split_literal
                'val k7 = "ABIA" + "' + "A" * 20 + '"',  # audit-ignore: secret_split_literal
                'val k8 = "ACCA" + "' + "A" * 20 + '"',  # audit-ignore: secret_split_literal
                'val k9 = "AIDA" + "' + "A" * 20 + '"',  # audit-ignore: secret_split_literal
                'val k10 = "AROA" + "' + "A" * 20 + '"',  # audit-ignore: secret_split_literal
                'val k11 = "AGPA" + "' + "A" * 20 + '"',  # audit-ignore: secret_split_literal
                'val k12 = "AIPA" + "' + "A" * 20 + '"',  # audit-ignore: secret_split_literal
                'val k13 = "ANPA" + "' + "A" * 20 + '"',  # audit-ignore: secret_split_literal
                'val k14 = "ANVA" + "' + "A" * 20 + '"',  # audit-ignore: secret_split_literal
                'val k15 = "APKA" + "' + "A" * 20 + '"',  # audit-ignore: secret_split_literal
                'val k16 = "sq0csp-" + "abc"',
                'val k17 = "MessageNotification1234" + "' + "A" * 20 + '"',
                'val k18 = "m' + "A" * 23 + "." + "B" * 6 + '" + ".' + "C" * 27 + '"',
                'val k19 = "mask-" + "' + "A" * 36 + '"',
            ],
            "extra_split_2212.txt": [
                # Interpolasi string Kotlin (issue #2212): baris
                # 2-7 wajib menembak secret_split_literal — 2
                # (`$suffix`, pemicu issue), 3 (`${suffix}`), 4
                # (`${"AAA…"}`), 5 (ekor literal 4 + `$suffix`
                # 15 = 19), 6 (interpolasi tak-dikenal sesudah
                # awalan, fail-closed #2123), 7 (dua interpolasi
                # dikenal, 15+15); baris 1 (penugasan sufiks
                # saja), 8 (sufiks dikenal pendek, 2), 9 (ekor +
                # sufiks = 9, di bawah ambang), 10 (tanpa
                # awalan), 11 (dolar escape `\$`), dan 12
                # (komentar) wajib bersih. Baris 2-7/11-12
                # membawa marker karena bentuknya ikut menembak
                # saat pemindai membaca berkas sumber ini
                # (interpolasi tak-dikenal di sumber = fail-closed).
                'suffix1 = "AAAAAAAAAAAAAAA"',
                'x1 = "ghp_$suffix1"',  # audit-ignore: secret_split_literal
                'x2 = "ghp_${suffix1}"',  # audit-ignore: secret_split_literal
                'x3 = "ghp_${"AAAAAAAAAAAAAAA"}"',  # audit-ignore: secret_split_literal
                'x4 = "ghp_AAAA$suffix1"',  # audit-ignore: secret_split_literal
                'x5 = "ghp_$takdikenal"',  # audit-ignore: secret_split_literal
                'x6 = "ghp_$suffix1$suffix1"',  # audit-ignore: secret_split_literal
                'pendek = "ab"; x7 = "ghp_$pendek"',
                'pendek2 = "AAAAA"; x8 = "ghp_AAAA$pendek2"',
                'x9 = "halo $suffix1"',
                'x10 = "ghp_\\$suffix1"',  # audit-ignore: secret_split_literal
                '// x11 = "ghp_$suffix1"',  # audit-ignore: secret_split_literal
            ],
            "extra_split_2212.kt": [
                # Bentuk yang sama di Kotlin (issue #2212):
                # baris 2-7 wajib menembak secret_split_literal;
                # baris 1/8-12 wajib bersih.
                'val suffix1 = "AAAAAAAAAAAAAAA"',
                'val x1 = "ghp_$suffix1"',  # audit-ignore: secret_split_literal
                'val x2 = "ghp_${suffix1}"',  # audit-ignore: secret_split_literal
                'val x3 = "ghp_${"AAAAAAAAAAAAAAA"}"',  # audit-ignore: secret_split_literal
                'val x4 = "ghp_AAAA$suffix1"',  # audit-ignore: secret_split_literal
                'val x5 = "ghp_$takdikenal"',  # audit-ignore: secret_split_literal
                'val x6 = "ghp_$suffix1$suffix1"',  # audit-ignore: secret_split_literal
                'val pendek = "ab"; val x7 = "ghp_$pendek"',
                'val pendek2 = "AAAAA"; val x8 = "ghp_AAAA$pendek2"',
                'val x9 = "halo $suffix1"',
                'val x10 = "ghp_\\$suffix1"',  # audit-ignore: secret_split_literal
                '// val x11 = "ghp_$suffix1"',  # audit-ignore: secret_split_literal
            ],
            "extra_split_2213.txt": [
                # Rakit lewat join/concat (issue #2213): baris 1-4
                # (pemicu issue), 5 (dua elemen pendek, 5+10=15),
                # 6 (concat berantai 5+10), 7 (concat argumen
                # tak-dikenal, fail-closed #2123), 8 (elemen
                # variabel dikenal 15), 9 (pemisah bernama ""),
                # 10 (bentuk ulang `.repeat(15)` sebagai elemen)
                # wajib menembak secret_split_literal; baris 11
                # (lanjutan pendek), 12 (pemisah ", "), 13 (tanpa
                # argumen), 14 (penerima variabel), 15 (prefix
                # tak-kosong), 16 (lambda trailing), 17 (split,
                # bukan pabrik koleksi), 18 (concat pendek), 19
                # (indeks penerima, bukan literal array), dan 20
                # (komentar) wajib bersih.
                'a = listOf("ghp_", "AAAAAAAAAAAAAAA").joinToString("")',
                'b = ["ghp_", "AAAAAAAAAAAAAAA"].join("")',
                'c = "ghp_".concat("AAAAAAAAAAAAAAA")',
                'd = ["sk-proj-", "AAAAAAAAAAAAAAAAAAAA"].join("")',
                'e = listOf("ghp_", "AAAAA", "AAAAAAAAAA").joinToString("")',
                'f = "ghp_".concat("AAAAA").concat("AAAAAAAAAA")',
                'g = "ghp_".concat(getSuffix())',
                's = "AAAAAAAAAAAAAAA"; h = listOf("ghp_", s).joinToString("")',
                'i = listOf("ghp_", "AAAAAAAAAAAAAAA").joinToString(separator = "")',
                'j = listOf("ghp_", "A".repeat(15)).joinToString("")',
                'k = listOf("ghp_", "abc").joinToString("")',
                'l = listOf("ghp_", "AAAAAAAAAAAAAAA").joinToString(", ")',
                'm = listOf("ghp_", "AAAAAAAAAAAAAAA").joinToString()',
                'n = parts.joinToString("")',
                'o = listOf("ghp_", "AAAAAAAAAAAAAAA").joinToString("", prefix = "x")',
                'p = listOf("ghp_", "AAAAAAAAAAAAAAA").joinToString("") { it.uppercase() }',
                'q = x.split("ghp_", "AAAAAAAAAAAA").join("")',
                'r = "ghp_".concat("abc")',
                't = arr[0].join("")',
                '// u = listOf("ghp_", "AAAAAAAAAAAAAAA").joinToString("")',
            ],
            "extra_split_2213.kt": [
                # Bentuk yang sama di Kotlin (issue #2213):
                # baris 1-10 wajib menembak secret_split_literal;
                # baris 11-20 wajib bersih.
                'val a = listOf("ghp_", "AAAAAAAAAAAAAAA").joinToString("")',
                'val b = arrayOf("ghp_", "AAAAAAAAAAAAAAA").joinToString("")',
                'val c = "ghp_".concat("AAAAAAAAAAAAAAA")',
                'val d = listOf("sk-proj-", "AAAAAAAAAAAAAAAAAAAA").joinToString("")',
                'val e = listOf("ghp_", "AAAAA", "AAAAAAAAAA").joinToString("")',
                'val f = "ghp_".concat("AAAAA").concat("AAAAAAAAAA")',
                'val g = "ghp_".concat(getSuffix())',
                'val s = "AAAAAAAAAAAAAAA"; val h = listOf("ghp_", s).joinToString("")',
                'val i = listOf("ghp_", "AAAAAAAAAAAAAAA").joinToString(separator = "")',
                'val j = listOf("ghp_", "A".repeat(15)).joinToString("")',
                'val k = listOf("ghp_", "abc").joinToString("")',
                'val l = listOf("ghp_", "AAAAAAAAAAAAAAA").joinToString(", ")',
                'val m = listOf("ghp_", "AAAAAAAAAAAAAAA").joinToString()',
                'val n = parts.joinToString("")',
                'val o = listOf("ghp_", "AAAAAAAAAAAAAAA").joinToString("", prefix = "x")',
                'val p = listOf("ghp_", "AAAAAAAAAAAAAAA").joinToString("") { it.uppercase() }',
                'val q = x.split("ghp_", "AAAAAAAAAAAA").join("")',
                'val r = "ghp_".concat("abc")',
                'val t = arr[0].join("")',
                '// val u = listOf("ghp_", "AAAAAAAAAAAAAAA").joinToString("")',
            ],
            "extra_split_2182.txt": [
                # Rakit dua lompatan bersufiks dikenal (issue
                # #2182): baris 3 (pemicu issue, `c = a + "x"`
                # lalu `c + …`), 4 (kontrol 2123d, sufiks dikenal
                # >=10), 5 (turunan bersufiks >=10 ikut jadi
                # pemegang awalan), 9 (rantai tiga lompatan), 18
                # (fail-closed #2123, barisnya sendiri), 24
                # (awalan datang dari literal sufiks), 28 (rakit
                # ke diri sendiri), 34 (fail-closed #2123), 35
                # (turunan bersufiks tak-dikenal, DITUTUP issue
                # #2219), dan 39 (turunan bersufiks pendek dikenal)
                # wajib menembak secret_split_literal; baris 12
                # (lanjutan pendek), 16 (turunan ditimpa
                # non-awalan), 21 (sumber non-awalan), 32 (sumber
                # sudah ditimpa non-awalan sebelum turunan), dan
                # 38 (turunan bersufiks pendek, barisnya sendiri)
                # wajib bersih. Tiap kasus memakai nama sendiri:
                # peta tetapan berlaku se-berkas.
                'a1 = "ghp_"',
                'c1 = a1 + "x"',
                'x1 = c1 + "' + "A" * 36 + '"',
                'a2 = "ghp_"; b2 = "AAAAAAAAAAAAAAAAAAAA"; c2 = a2 + b2',
                'x2 = c2 + "' + "A" * 36 + '"',
                'a3 = "ghp_"',
                'c3 = a3 + "x"',
                'd3 = c3 + "y"',
                'x3 = d3 + "' + "A" * 36 + '"',
                'a4 = "ghp_"',
                'c4 = a4 + "x"',
                'x4 = c4 + "abc"',
                'a5 = "ghp_"',
                'c5 = a5 + "x"',
                'c5 = "label-"',
                'x5 = c5 + "' + "A" * 36 + '"',
                'a6 = "ghp_"',
                'c6 = a6 + suffix',
                'a7 = "label-"',
                'c7 = a7 + "x"',
                'x7 = c7 + "' + "A" * 36 + '"',
                'a8 = "label-"',
                'c8 = a8 + "ghp_"',
                'x8 = c8 + "' + "A" * 36 + '"',
                'a9 = "ghp_"',
                'c9 = a9',
                'c9 = c9 + "x"',
                'x9 = c9 + "' + "A" * 36 + '"',
                'a10 = "ghp_"',
                'a10 = "label-"',
                'c10 = a10 + "x"',
                'x10 = c10 + "' + "A" * 36 + '"',
                'a11 = "ghp_"',
                'c11 = a11 + suffix',
                'x11 = c11 + "' + "A" * 36 + '"',
                'a12 = "ghp_"',
                'b12 = "ab"',
                'c12 = a12 + b12',
                'x12 = c12 + "' + "A" * 36 + '"',
            ],
            "extra_split_2182.kt": [
                # Bentuk yang sama di Kotlin (issue #2182):
                # baris 3, 6, 7, 11, 20, 26, 30, 36, 41 wajib
                # menembak secret_split_literal; semua baris lain
                # wajib bersih.
                'val a1 = "ghp_"',
                'val c1 = a1 + "x"',
                'val x1 = c1 + "' + "A" * 36 + '"',
                'val a2 = "ghp_"',
                'val b2 = "AAAAAAAAAAAAAAAAAAAA"',
                'val c2 = a2 + b2',
                'val x2 = c2 + "' + "A" * 36 + '"',
                'val a3 = "ghp_"',
                'val c3 = a3 + "x"',
                'val d3 = c3 + "y"',
                'val x3 = d3 + "' + "A" * 36 + '"',
                'val a4 = "ghp_"',
                'val c4 = a4 + "x"',
                'val x4 = c4 + "abc"',
                'val a5 = "ghp_"',
                'val c5 = a5 + "x"',
                'c5 = "label-"',
                'val x5 = c5 + "' + "A" * 36 + '"',
                'val a6 = "ghp_"',
                'val c6 = a6 + suffix',
                'val a7 = "label-"',
                'val c7 = a7 + "x"',
                'val x7 = c7 + "' + "A" * 36 + '"',
                'val a8 = "label-"',
                'val c8 = a8 + "ghp_"',
                'val x8 = c8 + "' + "A" * 36 + '"',
                'val a9 = "ghp_"',
                'val c9 = a9',
                'c9 = c9 + "x"',
                'val x9 = c9 + "' + "A" * 36 + '"',
                'val a10 = "ghp_"',
                'a10 = "label-"',
                'val c10 = a10 + "x"',
                'val x10 = c10 + "' + "A" * 36 + '"',
                'val a11 = "ghp_"',
                'val c11 = a11 + suffix',
                'val x11 = c11 + "' + "A" * 36 + '"',
                'val a12 = "ghp_"',
                'val b12 = "ab"',
                'val c12 = a12 + b12',
                'val x12 = c12 + "' + "A" * 36 + '"',
            ],
            "extra_split_2183.txt": [
                # Rakit lewat buildString (issue #2183): baris 1
                # (pemicu issue 2147g, sebaris), 4 (multi-baris,
                # di baris append yang melengkapi ambang), 16
                # (sufiks tak-dikenal, fail-closed #2123), dan 20
                # (lanjutan appendLine sesudah prefix append)
                # wajib menembak secret_split_literal; baris 8
                # (lanjutan pendek), 12 (tanpa awalan), 24
                # (prefix appendLine diputus `\\n`), dan 29
                # (5, putus, 5 — tak ada run 10) wajib bersih.
                'x1 = buildString { append("ghp_"); append("' + "A" * 36 + '") }',
                'x2 = buildString {',
                '    append("ghp_")',
                '    append("AAAAAAAAAAAAAAAAAAAA")',
                '}',
                'x3 = buildString {',
                '    append("ghp_")',
                '    append("abc")',
                '}',
                'x4 = buildString {',
                '    append("label-")',
                '    append("' + "A" * 36 + '")',
                '}',
                'x5 = buildString {',
                '    append("ghp_")',
                '    append(suffix)',
                '}',
                'x6 = buildString {',
                '    append("ghp_")',
                '    appendLine("' + "A" * 36 + '")',
                '}',
                'x7 = buildString {',
                '    appendLine("ghp_")',
                '    append("' + "A" * 36 + '")',
                '}',
                'x8 = buildString {',
                '    append("ghp_")',
                '    appendLine("AAAAA")',
                '    append("AAAAA")',
                '}',
            ],
            "extra_split_2183.kt": [
                # Bentuk yang sama di Kotlin (issue #2183):
                # baris 1, 4, 16, 21, 27 wajib menembak
                # secret_split_literal; baris 23-24 (komentar /
                # string mentah), 38-45 (situs hidup gaya
                # MainActivity/LogActivity), dan 46-50 (append
                # atas StringBuilder lain di dalam blok) wajib
                # bersih; semua baris lain wajib bersih.
                'val x1 = buildString { append("ghp_"); append("' + "A" * 36 + '") }',
                'val x2 = buildString {',
                '    append("ghp_")',
                '    append("AAAAAAAAAAAAAAAAAAAA")',
                '}',
                'val x3 = buildString {',
                '    append("ghp_")',
                '    append("abc")',
                '}',
                'val x4 = buildString {',
                '    append("label-")',
                '    append("' + "A" * 36 + '")',
                '}',
                'val x5 = buildString {',
                '    append("ghp_")',
                '    append(suffix)',
                '}',
                'val x6 = buildString {',
                '    append("ghp_")',
                '    append("AAAAA")',
                '    append("AAAAA")',
                '}',
                '// val x7 = buildString { append("ghp_"); append("' + "A" * 36 + '") }',
                'val s = """buildString { append("ghp_"); append("' + "A" * 36 + '") }"""',
                'val x8 = buildString {',
                '    append("ghp_")',
                '    appendLine("' + "A" * 36 + '")',
                '}',
                'val x9 = buildString {',
                '    appendLine("ghp_")',
                '    append("' + "A" * 36 + '")',
                '}',
                'val x10 = buildString {',
                '    append("ghp_")',
                '    appendLine("AAAAA")',
                '    append("AAAAA")',
                '}',
                'val x11 = buildString {',
                '    if (cookies.isNotBlank()) append("Cookie: ").append(cookies)',
                '    append("Referer: ").append(watch)',
                '}',
                'val x12 = buildString {',
                '    appendLine("=== Tasirin Download Manager - Log Server ===")',
                '    appendLine("Time: $now")',
                '}',
                'val x13 = buildString {',
                '    val sb = StringBuilder()',
                '    sb.append("ghp_")',
                '    append("' + "A" * 36 + '")',
                '}',
            ],
            "extra_split_2219.txt": [
                # Turunan bersufiks tak-dikenal (issue #2219,
                # residu #2182): baris 3 (pemicu issue, `c = a +
                # suffix` lalu `c + …`), 7 (rantai lewat turunan
                # tak-dikenal), dan 11 (sumber tak-dikenal yang
                # sufiks literanya mengandung awalan) wajib
                # menembak secret_split_literal; baris 2, 5, 13,
                # 17 (baris turunan itu sendiri, fail-closed
                # #2123) dan 26 (kontrol sufiks pendek dikenal)
                # wajib menembak; baris 9 (sumber tak-dikenal +
                # sufiks pendek — tanpa jangkar awalan, residu),
                # 15 (turunan ditimpa non-awalan), 19
                # (penugasan ulang lewat rakitan bersumber
                # tak-dikenal membayangi entri awalan lama), dan
                # 22 (sumber non-awalan) wajib bersih. Tiap kasus
                # memakai nama sendiri: peta tetapan berlaku
                # se-berkas.
                'a1 = "ghp_"',
                'c1 = a1 + suffix',
                'x1 = c1 + "' + "A" * 36 + '"',
                'a2 = "ghp_"',
                'c2 = a2 + suffix',
                'd2 = c2 + "y"',
                'x2 = d2 + "' + "A" * 36 + '"',
                'c3 = unknown + "x"',
                'x3 = c3 + "' + "A" * 36 + '"',
                'c4 = unknown + "ghp_"',
                'x4 = c4 + "' + "A" * 36 + '"',
                'a5 = "ghp_"',
                'c5 = a5 + suffix',
                'c5 = "label-"',
                'x5 = c5 + "' + "A" * 36 + '"',
                'a6 = "ghp_"',
                'c6 = a6 + suffix',
                'c6 = unknown + "x"',
                'x6 = c6 + "' + "A" * 36 + '"',
                'a7 = "label-"',
                'c7 = a7 + suffix',
                'x7 = c7 + "' + "A" * 36 + '"',
                'a8 = "ghp_"',
                'b8 = "ab"',
                'c8 = a8 + b8',
                'x8 = c8 + "' + "A" * 36 + '"',
            ],
            "extra_split_2219.kt": [
                # Bentuk yang sama di Kotlin (issue #2219):
                # baris 2, 3, 5, 7, 11, 13, 17, 26 wajib menembak
                # secret_split_literal; semua baris lain wajib
                # bersih.
                'val a1 = "ghp_"',
                'val c1 = a1 + suffix',
                'val x1 = c1 + "' + "A" * 36 + '"',
                'val a2 = "ghp_"',
                'val c2 = a2 + suffix',
                'val d2 = c2 + "y"',
                'val x2 = d2 + "' + "A" * 36 + '"',
                'val c3 = unknown + "x"',
                'val x3 = c3 + "' + "A" * 36 + '"',
                'val c4 = unknown + "ghp_"',
                'val x4 = c4 + "' + "A" * 36 + '"',
                'val a5 = "ghp_"',
                'val c5 = a5 + suffix',
                'c5 = "label-"',
                'val x5 = c5 + "' + "A" * 36 + '"',
                'val a6 = "ghp_"',
                'val c6 = a6 + suffix',
                'c6 = unknown + "x"',
                'val x6 = c6 + "' + "A" * 36 + '"',
                'val a7 = "label-"',
                'val c7 = a7 + suffix',
                'val x7 = c7 + "' + "A" * 36 + '"',
                'val a8 = "ghp_"',
                'val b8 = "ab"',
                'val c8 = a8 + b8',
                'val x8 = c8 + "' + "A" * 36 + '"',
            ],
            "extra_split_2220.txt": [
                # Rakit lewat StringBuilder().apply (issue #2220,
                # residu #2183): baris 1 (pemicu issue, sebaris),
                # 4 (multi-baris, di baris append yang melengkapi
                # ambang), 6 (awalan dari konstruksi), 9 (sufiks
                # tak-dikenal, fail-closed #2123), 10 (appendLine
                # sesudah prefix), 12 (append 5+5 tepat di
                # ambang), 15 (`this.append`), dan 16 (append
                # berantai) wajib menembak secret_split_literal;
                # baris 7 (tanpa awalan), 8 (lanjutan pendek),
                # 11 (prefix appendLine diputus `\\n`), 13 (5+4
                # di bawah ambang), 14 (komentar), 17
                # (StringBuffer, residu), dan 18 (`.also`,
                # residu) wajib bersih.
                'x1 = StringBuilder().apply { append("ghp_"); append("' + "A" * 36 + '") }.toString()',
                'x2 = StringBuilder().apply {',
                '    append("ghp_")',
                '    append("' + "A" * 20 + '")',
                '}',
                'x3 = StringBuilder("ghp_").apply { append("' + "A" * 36 + '") }.toString()',
                'x4 = StringBuilder().apply { append("label-"); append("' + "A" * 36 + '") }.toString()',
                'x5 = StringBuilder().apply { append("ghp_"); append("abc") }.toString()',
                'x6 = StringBuilder().apply { append("ghp_"); append(suffix) }.toString()',
                'x7 = StringBuilder().apply { append("ghp_"); appendLine("' + "A" * 36 + '") }.toString()',
                'x8 = StringBuilder().apply { appendLine("ghp_"); append("' + "A" * 36 + '") }.toString()',
                'x9 = StringBuilder().apply { append("ghp_"); append("AAAAA"); append("AAAAA") }.toString()',
                'x10 = StringBuilder().apply { append("ghp_"); append("AAAAA"); append("AAAA") }.toString()',
                '// x11 = StringBuilder().apply { append("ghp_"); append("' + "A" * 36 + '") }',
                'x12 = StringBuilder().apply { this.append("ghp_"); append("' + "A" * 36 + '") }.toString()',
                'x13 = StringBuilder().apply { append("ghp_").append("' + "A" * 36 + '") }.toString()',
                'x14 = StringBuffer().apply { append("ghp_"); append("' + "A" * 36 + '") }.toString()',
                'x15 = StringBuilder().also { it.append("ghp_"); it.append("' + "A" * 36 + '") }.toString()',
            ],
            "extra_split_2220.kt": [
                # Bentuk yang sama di Kotlin (issue #2220):
                # baris 1, 4, 6, 9, 10, 12, 15, 16 wajib menembak
                # secret_split_literal; baris 19-20 (komentar /
                # string mentah) dan semua baris lain wajib bersih.
                'val x1 = StringBuilder().apply { append("ghp_"); append("' + "A" * 36 + '") }.toString()',
                'val x2 = StringBuilder().apply {',
                '    append("ghp_")',
                '    append("' + "A" * 20 + '")',
                '}',
                'val x3 = StringBuilder("ghp_").apply { append("' + "A" * 36 + '") }.toString()',
                'val x4 = StringBuilder().apply { append("label-"); append("' + "A" * 36 + '") }.toString()',
                'val x5 = StringBuilder().apply { append("ghp_"); append("abc") }.toString()',
                'val x6 = StringBuilder().apply { append("ghp_"); append(suffix) }.toString()',
                'val x7 = StringBuilder().apply { append("ghp_"); appendLine("' + "A" * 36 + '") }.toString()',
                'val x8 = StringBuilder().apply { appendLine("ghp_"); append("' + "A" * 36 + '") }.toString()',
                'val x9 = StringBuilder().apply { append("ghp_"); append("AAAAA"); append("AAAAA") }.toString()',
                'val x10 = StringBuilder().apply { append("ghp_"); append("AAAAA"); append("AAAA") }.toString()',
                '// val x11 = StringBuilder().apply { append("ghp_"); append("' + "A" * 36 + '") }',
                'val x12 = StringBuilder().apply { this.append("ghp_"); append("' + "A" * 36 + '") }.toString()',
                'val x13 = StringBuilder().apply { append("ghp_").append("' + "A" * 36 + '") }.toString()',
                'val x14 = StringBuffer().apply { append("ghp_"); append("' + "A" * 36 + '") }.toString()',
                'val x15 = StringBuilder().also { it.append("ghp_"); it.append("' + "A" * 36 + '") }.toString()',
                '// val x16 = StringBuilder().apply { append("ghp_"); append("' + "A" * 36 + '") }',
                'val s = """StringBuilder().apply { append("ghp_"); append("' + "A" * 36 + '") }"""',
            ],
            "extra.xml": [
                '<application android:allowBackup="true">',
                '<base-config cleartextTrafficPermitted="true"/>',
            ],
            "extra.py": [
                # Marker audit-ignore di TIAP baris sampel (bukan di
                # akhir list): baris-baris ini CONTOH yang sengaja
                # menembak saat dipindai sebagai berkas extra.py di
                # root temp — tetapi sebagai literal string di berkas
                # ini mereka juga cocok dengan pola, jadi tanpa marker
                # sebaris audit repo menembak dirinya sendiri.
                "subprocess.run(cmd, shell=True)",  # audit-ignore: shell_true
                # Bentuk shell lain (issue #1717): os.system/os.popen
                # dulu tak ada aturannya.
                "os.system(\"ls\")",  # audit-ignore: shell_true
                "os.popen(\"id\").read()",  # audit-ignore: shell_true
                # Nilai truthy lain (issue #1781): shell=1 sama
                # berbahayanya dengan shell=True di subprocess.
                "subprocess.run(cmd, shell=1)",  # audit-ignore: shell_true
                # Perluasan truthy (issue #1814): bilangan bukan-nol
                # lain dan string non-kosong WAJIB menembak juga.
                "subprocess.run(cmd, shell=2)",  # audit-ignore: shell_true
                "subprocess.run(cmd, shell=-1)",  # audit-ignore: shell_true
                "subprocess.run(cmd, shell='ya')",  # audit-ignore: shell_true
                # Nilai falsy TIDAK boleh menembak: shell dimatikan.
                "subprocess.run(cmd, shell=0)",
                "subprocess.run(cmd, shell=False)",
                "subprocess.run(cmd, shell='')",
                # Literal berprefiks/berpemisah (issue #1831): +1,
                # 0x1, dan 1_0 sama truthy-nya — WAJIB menembak;
                # 0x0 tetap falsy dan wajib bersih (baris terakhir).
                "subprocess.run(cmd, shell=+1)",  # audit-ignore: shell_true
                "subprocess.run(cmd, shell=0x1)",  # audit-ignore: shell_true
                "subprocess.run(cmd, shell=1_0)",  # audit-ignore: shell_true
                "subprocess.run(cmd, shell=0x0)",
                # Nilai dari variabel (issue #1938): `shell=flag`
                # maupun rantai atribut `self.use_shell` dulu lolos
                # total — kini WAJIB menembak; `None` tetap falsy
                # dan wajib bersih (baris terakhir).
                "subprocess.run(cmd, shell=flag)",  # audit-ignore: shell_true
                "subprocess.run(cmd, shell=izinkan_shell)",  # audit-ignore: shell_true
                "subprocess.run(cmd, shell=self.use_shell)",  # audit-ignore: shell_true
                "subprocess.run(cmd, shell=None)",
                # Eksekusi dinamis (issue #1980, residu #1938): fungsi
                # bawaan eval dan exec serta keluarga os.spawn* dulu
                # buta total — kini WAJIB menembak; tiga baris terakhir
                # wajib bersih: evaluate/retrieve hanya mengandung
                # "eval" sebagai substring, handler.exec adalah
                # pemanggilan metode, bukan builtin.
                "eval(user_code)",  # audit-ignore: shell_true
                "exec(user_code)",  # audit-ignore: shell_true
                "os.spawnl(os.P_WAIT, \"/bin/sh\", \"sh\", \"-c\", cmd)",  # audit-ignore: shell_true
                "os.spawnvp(os.P_WAIT, \"sh\", [\"sh\", \"-c\", cmd])",  # audit-ignore: shell_true
                "result = evaluate(user_code)",
                "x = retrieve(data)",
                "handler.exec(cmd)",
                # Dict-unpacking (issue #1996): `**opts` maupun dict
                # literal `**{'shell': True}` maupun `**kwargs` di
                # Popen dulu lolos total — kini WAJIB menembak; dua
                # baris terakhir wajib bersih: panggilan polos tanpa
                # `**` dan gabung dict `{**os.environ}` di luar
                # panggilan subprocess bukan pemakaian shell.
                "subprocess.run(cmd, **opts)",  # audit-ignore: shell_true
                "subprocess.run(cmd, **{'shell': True})",  # audit-ignore: shell_true
                "subprocess.Popen(cmd, **kwargs)",  # audit-ignore: shell_true
                "subprocess.run(cmd)",
                "env = {**os.environ, 'A': '1'}",
                # `**` di literal string/komentar (issue #2025,
                # residu #1996): glob `"**/*.kt"`, `"**"` (kutip
                # ganda maupun tunggal), dan `**` di komentar `#`
                # dulu ikut tertuduh — kini wajib bersih semua.
                # Dua baris terakhir wajib tetap menembak: shell=True
                # yang asli (walau string glob mendahului) dan
                # unpack `**opts` yang asli (walau string `"**"`
                # mendahului di baris yang sama).
                'subprocess.run(["rg", "--glob", "**/*.kt"])',
                'subprocess.run(["echo", "**"])',
                "subprocess.run(['echo', '**'])",
                'subprocess.run(["echo", "**"], shell=False)',
                "subprocess.run(cmd)  # komentar **opts",
                'subprocess.run(["echo", "**"], shell=True)',  # audit-ignore: shell_true
                'subprocess.run(["**"], **opts)',  # audit-ignore: shell_true
                # Baris yang seluruhnya literal string (issue
                # #2048, sisa residu #1996): contoh kode di dalam
                # string (kutip ganda, tunggal, rangkap-tiga) dan
                # isi docstring multi-baris (baris 41-43) dulu ikut
                # tertuduh — kini wajib bersih semua. Baris 44-45
                # wajib tetap menembak: panggilan asli sesudah
                # string di baris yang sama, dan panggilan di dalam
                # interpolasi f-string (itu KODE, bukan isi string);
                # baris 46 (f-string tanpa interpolasi) wajib bersih.
                'x = "subprocess.run(cmd, **opts)"',
                "x = 'subprocess.run(cmd, **opts)'",
                "'''subprocess.run(cmd, **opts)'''",
                'doc = """',
                "subprocess.run(cmd, **opts)",
                '"""',
                'x = "subprocess.run(cmd, **opts)"; subprocess.run(cmd, shell=True)',  # audit-ignore: shell_true
                'x = f"jalankan {subprocess.run(cmd, shell=True)}"',  # audit-ignore: shell_true
                'x = f"contoh subprocess.run(cmd, **opts)"',
            ],
            "extra_shell_alias.py": [
                # Gaya impor buta (issue #2019): `from subprocess
                # import run` + `run(..., shell=True)` dan alias
                # `import subprocess as sp` + `sp.run(...)` dulu
                # lolos total (probe audit 0 temuan) — kini WAJIB
                # menembak; begitu pula alias nama impor (as),
                # dict-unpacking, impor bintang, dan panggilan yang
                # dibungkus formatter (baris 11, shell=True di
                # baris 12). Nilai falsy (13-14) dan panggilan tanpa
                # shell (15-17) wajib bersih.
                "from subprocess import run",
                "run(cmd, shell=True)",  # audit-ignore: shell_true
                "import subprocess as sp",
                "sp.run(cmd, shell=True)",  # audit-ignore: shell_true
                "from subprocess import Popen as BukaProses",
                "BukaProses(cmd, shell=1)",  # audit-ignore: shell_true
                "from subprocess import run as jalankan",
                "jalankan(cmd, **opts)",  # audit-ignore: shell_true
                "from subprocess import *",
                "check_call(cmd, shell=True)",  # audit-ignore: shell_true
                "run(",  # audit-ignore: shell_true
                "    cmd, shell=True)",
                "run(cmd, shell=False)",
                "run(cmd, shell=0)",
                "sp.run(cmd)",
                "jalankan(cmd)",
                "check_output(cmd, shell=None)",
                # `**` di literal string/komentar (issue #2025,
                # residu #1996): string kutip-tunggal `'**x'` dan
                # `**` di komentar `#` di dalam panggilan
                # terbungkus dulu ikut tertuduh lintasan
                # sadar-impor — kini wajib bersih semua (temuan
                # panggilan terbungkus dipetakan ke baris awalnya,
                # 19, bukan ke baris lanjutannya, 20).
                "run(['**x'])",
                "run(cmd,  # **opts",
                "    shell=False)",
            ],
            "extra_shell_2214.py": [
                # Kurung pengelompok (issue #2214, residu #2190):
                # `shell=(True)` / `shell=((True))` / `shell=(1)` /
                # `shell=(flag)` / `shell=(sh.foo())` / `shell=("ya")`
                # dulu lolos total (pola menuntut nilai tepat sesudah
                # `=`) — kini WAJIB menembak (baris 1-5, 8); bentuk
                # terbungkus formatter (baris 10-11) wajib menembak
                # di baris awalnya; jalur sadar-impor (baris 12-13)
                # wajib ikut menembak. Baris 6-7, 9, 14 wajib bersih:
                # `(False)`/`(0)`/`('')` tetap falsy.
                "subprocess.run([\"x\"], shell=(True))",  # audit-ignore: shell_true
                "subprocess.run([\"x\"], shell=((True)))",  # audit-ignore: shell_true
                "subprocess.run([\"x\"], shell=(1))",  # audit-ignore: shell_true
                "subprocess.run([\"x\"], shell=(flag))",  # audit-ignore: shell_true
                "subprocess.run([\"x\"], shell=(sh.foo()))",  # audit-ignore: shell_true
                "subprocess.run([\"x\"], shell=(False))",
                "subprocess.run([\"x\"], shell=(0))",
                "subprocess.run([\"x\"], shell=(\"ya\"))",  # audit-ignore: shell_true
                "subprocess.run([\"x\"], shell=(''))",
                "subprocess.run([",  # audit-ignore: shell_true
                "    \"x\"], shell=(True))",  # audit-ignore: shell_true
                "from subprocess import run",
                "run(cmd, shell=(True))",  # audit-ignore: shell_true
                "run(cmd, shell=(False))",
            ],
            "extra_shell_fp.py": [
                # Penjaga positif palsu (issue #2019): TANPA impor
                # subprocess apa pun, `run(`/`sp.run(`/`Popen(`
                # dengan shell=True adalah fungsi lain — wajib bersih
                # semua. Tanpa penjaga ini, pola telanjang `run(`
                # akan menuduh tiap fungsi bernama run di repo.
                "run(cmd, shell=True)",
                "sp.run(cmd, shell=True)",
                "Popen(cmd, shell=True)",
                "def run(cmd, shell=True):",
                "    return None",
                "run(cmd)",
            ],
            "extra.js": ["window.open(url)"],
            "extra_trust.kt": [
                # Trust-all (issue #1717): check kosong + verifier
                # yang selalu true wajib menembak; TrustManagerFactory
                # sistem (pola TlsCompat) wajib bersih.
                "object : X509TrustManager {",
                "    override fun checkServerTrusted(c: Array<X509Certificate>, a: String) {}",
                "    override fun checkClientTrusted(c: Array<X509Certificate>, a: String) {}",
                "    override fun getAcceptedIssuers(): Array<X509Certificate> = arrayOf()",
                "}",
                "val v = HostnameVerifier { _, _ -> true }",
                "val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())",
                # Badan ekspresi Kotlin (issue #1807): override
                # verify satu-ekspresi `= true` WAJIB menembak.
                "val hv = object : HostnameVerifier { override fun verify(h: String, s: SSLSession): Boolean = true }",
            ],
            "extra_trust.java": [
                # Bentuk Java idiomatis (issue #1764): klausul throws di
                # antara ) dan { tak boleh membuat pola buta — override
                # berbadan kosong ini WAJIB menembak.
                "public void checkServerTrusted(X509Certificate[] c, String a) throws CertificateException {}",
                # Lambda Java (issue #1830): penugasan lambda -> true
                # ke variabel HostnameVerifier WAJIB menembak, sebaris
                # maupun deklarasi terpecah (baris 3-4); lambda
                # verifier sah baris 5 wajib bersih.
                "HostnameVerifier hv = (h, s) -> true;",
                "private static final HostnameVerifier HV =",
                "        (hostname, session) -> true;",
                "HostnameVerifier ok = (h, s) -> h.equals(\"example.com\");",
            ],
            "extra_router.kt": [
                # Router NanoHTTPD (issue #1726): import + pemakaian
                # RouterNanoHTTPD/GeneralHandler wajib menembak; kelas
                # dasar NanoHTTPD + serve() sendiri wajib bersih.
                "import fi.iki.elonen.router.RouterNanoHTTPD",
                "class R : RouterNanoHTTPD(8080) {",
                "    val h = RouterNanoHTTPD.GeneralHandler()",
                "    val g: GeneralHandler = h",
                "class HttpControlServer : NanoHTTPD(8080) {",
                "    override fun serve(session: IHTTPSession) = newFixedLengthResponse(\"\")",
            ],
        }
        for path, lines in extra_samples.items():
            (root / path).write_text("\n".join(lines) + "\n", encoding="utf-8")
        findings = scan_path(root)

    by_rule = {str(item["rule_id"]) for item in findings}
    required = {
        "secret_github_token",
        "sensitive_log",
        "world_readable_file",
        "js_dynamic_exec",
        "kotlin_empty_catch",
        "maintenance_marker",
        "unbounded_read_text",
        "header_equals_case_sensitive",
    }
    missing = required - by_rule
    suppressed = any(
        item["rule_id"] == "js_dynamic_exec" and item["line"] == 2
        and item["path"] == "sample.js"
        for item in findings
    )
    # Hitungan suppression (issue #1714): SUPPRESSED wajib mencatat
    # tiap temuan yang polanya cocok lalu ditekan — dan HANYA itu.
    # sample.js:2 ditekan -next (satu-satunya marker yang benar-benar
    # tertulis di ISI berkas sampel). Komentar `# audit-ignore: ...`
    # di samping sampel extra.txt/extra.env/extra_hook/extra.py adalah
    # komentar Python — bukan isi berkas — jadi temuan secret/shell di
    # sana wajib tetap muncul sebagai temuan (0 tercatat). sample_leak.js:2
    # (marker polos di baris SEBELUM) dan sample2.js:2 (id rule salah)
    # wajib TIDAK tercatat.
    supp_by_path = {}
    for item in SUPPRESSED:
        supp_by_path.setdefault(str(item["path"]), []).append(item)
    supp_js_next = [
        item for item in supp_by_path.get("sample.js", [])
        if item["rule_id"] == "js_dynamic_exec" and item["line"] == 2
        and item["suppressed_by"] == "audit-ignore-next"
    ]
    supp_extra_count = len(supp_by_path.get("extra.txt", []))
    supp_extra_env = len(supp_by_path.get("extra.env", []))
    supp_extra_hook = len(supp_by_path.get("extra_hook", []))
    supp_extra_py = len(supp_by_path.get("extra.py", []))
    supp_leak_wrong = supp_by_path.get("sample_leak.js", []) + supp_by_path.get("sample2.js", [])
    str_leak = [
        item
        for item in findings
        if item["rule_id"] == "kotlin_empty_catch" and item["path"] == "sample_str.kt"
    ]
    catch_komentar = any(
        item["rule_id"] == "kotlin_empty_catch" and item["path"] == "sample_catch.kt"
        and item["line"] == 1
        for item in findings
    )
    catch_multibaris = any(
        item["rule_id"] == "file_scoped_catch_all" and item["path"] == "sample_catch.kt"
        and item["line"] == 2
        for item in findings
    )
    catch_berisi_fp = any(
        item["rule_id"] in ("kotlin_empty_catch", "file_scoped_catch_all")
        and item["path"] == "sample_catch.kt" and item["line"] == 4
        for item in findings
    )
    prose_suppressed = not any(
        item["rule_id"] == "js_dynamic_exec" and item["path"] == "sample2.js"
        for item in findings
    )
    leak_next_line = any(
        item["rule_id"] == "js_dynamic_exec" and item["path"] == "sample_leak.js"
        for item in findings
    )
    multi_leak = any(
        item["rule_id"] == "sensitive_log" and item["line"] == 2
        and item["path"] == "sample_multi.kt"
        for item in findings
    )
    multi_sql = any(
        item["rule_id"] == "sql_injection_sink" and item["line"] == 4
        and item["path"] == "sample_multi.kt"
        for item in findings
    )
    fp_hit = any(
        item["rule_id"] == "sensitive_log" and item["path"] == "sample_fp.kt"
        for item in findings
    )
    multi_js = any(
        item["rule_id"] == "js_dynamic_exec" and item["path"] == "sample_multi.js"
        for item in findings
    )
    multi_xss = any(
        item["rule_id"] == "dom_xss_source" and item["path"] == "sample_multi.js"
        for item in findings
    )
    # Aliran data server (issue #1708): mutasi `+ it.name` telanjang
    # lintas baris wajib menembak di baris sink (1), begitu pula bentuk
    # satu baris (3) dan template literal (4); pasangan amannya
    # (escapeHtml/socialFavicon) di berkas terpisah wajib bersih total.
    xss_server_hit = {
        int(item["line"])
        for item in findings
        if item["rule_id"] == "dom_xss_source"
        and item["path"] == "sample_xss_server.js"
    } == {1, 3, 4}
    xss_safe_clean = not any(
        item["rule_id"] == "dom_xss_source" and item["path"] == "sample_xss_safe.js"
        for item in findings
    )
    # Perluasan #1763: keenam bentuk baru di sample_xss_server2.js
    # (penerima item/part/r, kurung it['name'], join array, field
    # error) wajib menembak semua; baris 7 = `+=` (issue #1812).
    xss_server2_hit = {
        int(item["line"])
        for item in findings
        if item["rule_id"] == "dom_xss_source"
        and item["path"] == "sample_xss_server2.js"
    } == {1, 2, 3, 4, 5, 6, 7}
    # Rentang sadar kutip (issue #1806): entitas HTML ber-';' di
    # dalam string kutip-tunggal/kutip-ganda tak lagi memutus
    # rentang — kedua baris sample_xss_entity.js wajib menembak.
    xss_entity_hit = {
        int(item["line"])
        for item in findings
        if item["rule_id"] == "dom_xss_source"
        and item["path"] == "sample_xss_entity.js"
    } == {1, 2}
    # Template literal backtick (issue #1828): baris 1-3
    # sample_xss_template.js wajib menembak; baris 4 (statis) bersih.
    xss_template_hit = {
        int(item["line"])
        for item in findings
        if item["rule_id"] == "dom_xss_source"
        and item["path"] == "sample_xss_template.js"
    } == {1, 2, 3}
    # Penerima generik (issue #1936): baris 1-10
    # sample_xss_server3.js wajib menembak; baris 11-12 yang
    # dibungkus escapeHtml wajib bersih (sudah tercakup set {1..10}).
    xss_server3_hit = {
        int(item["line"])
        for item in findings
        if item["rule_id"] == "dom_xss_source"
        and item["path"] == "sample_xss_server3.js"
    } == {1, 2, 3, 4, 5, 6, 7, 8, 9, 10}
    # Residu #1936/#1938 (issue #1979): baris 1-10
    # sample_xss_1979.js wajib menembak dom_xss_source (subskrip,
    # field description, insertAdjacentHTML, outerHTML); baris
    # 11-13 wajib menembak js_dynamic_exec (argumen string
    # setTimeout/setInterval); baris 14-25 wajib bersih — asersi
    # himpunan eksak mengunci ketiganya sekaligus.
    xss_1979_hit = {
        int(item["line"])
        for item in findings
        if item["rule_id"] == "dom_xss_source"
        and item["path"] == "sample_xss_1979.js"
    } == {1, 2, 3, 4, 5, 6, 7, 8, 9, 10}
    xss_1979_dyn_hit = {
        int(item["line"])
        for item in findings
        if item["rule_id"] == "js_dynamic_exec"
        and item["path"] == "sample_xss_1979.js"
    } == {11, 12, 13}
    # Penugasan langsung (issue #2092): baris 1-7
    # sample_xss_2092.js wajib menembak dom_xss_source; baris
    # 8-17 wajib bersih — asersi himpunan eksak mengunci
    # keduanya sekaligus.
    xss_2092_hit = {
        int(item["line"])
        for item in findings
        if item["rule_id"] == "dom_xss_source"
        and item["path"] == "sample_xss_2092.js"
    } == {1, 2, 3, 4, 5, 6, 7}
    # Rantai opsional/panggilan/pembungkus (issue #2093): baris 1-16
    # sample_xss_2093.js wajib menembak dom_xss_source; baris 17-28
    # wajib bersih — asersi himpunan eksak mengunci keduanya sekaligus.
    xss_2093_hit = {
        int(item["line"])
        for item in findings
        if item["rule_id"] == "dom_xss_source"
        and item["path"] == "sample_xss_2093.js"
    } == {1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16}
    # Nilai ternary + alias variabel (issue #2119): baris 1-15
    # sample_xss_2119.js wajib menembak dom_xss_source (cabang
    # ternary, outerHTML/`+=`, alias satu tingkat + variannya —
    # baris 14 gabung literal kosong ikut menembak sejak #2148);
    # baris 16-27 wajib bersih — asersi himpunan eksak mengunci
    # keduanya sekaligus.
    xss_2119_hit = {
        int(item["line"])
        for item in findings
        if item["rule_id"] == "dom_xss_source"
        and item["path"] == "sample_xss_2119.js"
    } == {1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15}
    # Perluasan lintasan #2119 (issue #2148): baris 1-20, 33 dan
    # 39 sample_xss_2148.js wajib menembak dom_xss_source; baris
    # 21-32 dan 34-36 wajib bersih — asersi himpunan eksak
    # mengunci keduanya sekaligus.
    xss_2148_hit = {
        int(item["line"])
        for item in findings
        if item["rule_id"] == "dom_xss_source"
        and item["path"] == "sample_xss_2148.js"
    } == {1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16, 17, 18, 19, 20, 33, 39}
    # Field numerik/boolean (issue #2149): baris 1-12
    # sample_xss_2149.js wajib menembak dom_xss_source (field
    # string di semua bentuk); baris 13-32 wajib bersih (field
    # numerik/boolean dan `.length`) — asersi himpunan eksak
    # mengunci keduanya sekaligus.
    xss_2149_hit = {
        int(item["line"])
        for item in findings
        if item["rule_id"] == "dom_xss_source"
        and item["path"] == "sample_xss_2149.js"
    } == {1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12}
    # Function() tanpa new (issue #2150): baris 1-2
    # sample_dyn_2150.js wajib menembak js_dynamic_exec; baris
    # 3-5 wajib bersih — asersi himpunan eksak mengunci
    # keduanya sekaligus.
    # Field boolean konvensi is*/has*/can*/should*/was* (issue
    # #2184): baris 1-4 sample_xss_2184.js wajib menembak
    # dom_xss_source (field string + field berawalan boolean yang
    # berakhiran sufiks string); baris 5-18 wajib bersih (field
    # boolean konvensi + bentuk alias/ternary/destructuring/
    # subskrip/argumen pemanggil) — asersi himpunan eksak mengunci
    # keduanya sekaligus.
    xss_2184_hit = {
        int(item["line"])
        for item in findings
        if item["rule_id"] == "dom_xss_source"
        and item["path"] == "sample_xss_2184.js"
    } == {1, 2, 3, 4}
    # Alias array + parameter fungsi (issue #2185): baris 2, 3,
    # 12, 15, 16, 20, 25, 26, 29 sample_xss_2185.js wajib menembak
    # (baris 12 join array tercemar ikut menembak sejak #2271)
    # dom_xss_source; baris lain wajib bersih — asersi himpunan
    # eksak mengunci keduanya sekaligus.
    xss_2185_hit = {
        int(item["line"])
        for item in findings
        if item["rule_id"] == "dom_xss_source"
        and item["path"] == "sample_xss_2185.js"
    } == {2, 3, 12, 15, 16, 20, 25, 26, 29}
    # Gabung hasil `.map(...)` + subskrip atas literal array (issue
    # #2216): baris 1-8 sample_xss_2216.js wajib menembak
    # dom_xss_source; baris 9-15 wajib bersih — asersi himpunan
    # eksak mengunci keduanya sekaligus.
    xss_2216_hit = {
        int(item["line"])
        for item in findings
        if item["rule_id"] == "dom_xss_source"
        and item["path"] == "sample_xss_2216.js"
    } == {1, 2, 3, 4, 5, 6, 7, 8}
    # Destructuring array + alias lintas-fungsi (issue #2221):
    # baris 1-9, 16-22, 24, 26 sample_xss_2221.js wajib menembak
    # dom_xss_source; baris 10-15, 23, 25 wajib bersih — asersi
    # himpunan eksak mengunci keduanya sekaligus.
    xss_2221_hit = {
        int(item["line"])
        for item in findings
        if item["rule_id"] == "dom_xss_source"
        and item["path"] == "sample_xss_2221.js"
    } == {1, 2, 3, 4, 5, 6, 7, 8, 9, 16, 17, 18, 19, 20, 21, 22, 24, 26}
    dyn_2150_hit = {
        int(item["line"])
        for item in findings
        if item["rule_id"] == "js_dynamic_exec"
        and item["path"] == "sample_dyn_2150.js"
    } == {1, 2}
    # Bentuk tak langsung konstruktor Function (issue #2186):
    # baris 1-11 dan 16-18 sample_dyn_2186.js wajib menembak
    # js_dynamic_exec; baris 12-15, 19-20 wajib bersih — asersi
    # himpunan eksak mengunci keduanya sekaligus.
    dyn_2186_hit = {
        int(item["line"])
        for item in findings
        if item["rule_id"] == "js_dynamic_exec"
        and item["path"] == "sample_dyn_2186.js"
    } == {1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 16, 17, 18}
    # Alias `eval` + alias objek global + variabel string timer
    # (issue #2217): baris 1-10 dan 15 sample_dyn_2217.js wajib
    # menembak js_dynamic_exec; baris 11-14, 16-17 wajib bersih —
    # asersi himpunan eksak mengunci keduanya sekaligus.
    dyn_2217_hit = {
        int(item["line"])
        for item in findings
        if item["rule_id"] == "js_dynamic_exec"
        and item["path"] == "sample_dyn_2217.js"
    } == {1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 15}
    # Bentuk tak langsung tambahan (issue #2222): baris 1-18
    # dan 28 sample_dyn_2222.js wajib menembak js_dynamic_exec;
    # baris 19-27 dan 29 wajib bersih — asersi himpunan eksak
    # mengunci keduanya sekaligus.
    dyn_2222_hit = {
        int(item["line"])
        for item in findings
        if item["rule_id"] == "js_dynamic_exec"
        and item["path"] == "sample_dyn_2222.js"
    } == {1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16, 17, 18, 28}
    # `eval(` di dalam string/komentar (issue #2244): baris 5-9
    # dan 11 sample_dyn_2244.js wajib menembak js_dynamic_exec;
    # baris 1-4, 10, 12-13 wajib bersih — asersi himpunan eksak
    # mengunci keduanya sekaligus. Varian HTML: baris 3
    # sample_dyn_2244.html wajib menembak, baris 2 wajib bersih.
    dyn_2244_hit = {
        int(item["line"])
        for item in findings
        if item["rule_id"] == "js_dynamic_exec"
        and item["path"] == "sample_dyn_2244.js"
    } == {5, 6, 7, 8, 9, 11}
    dyn_2244_html_hit = {
        int(item["line"])
        for item in findings
        if item["rule_id"] == "js_dynamic_exec"
        and item["path"] == "sample_dyn_2244.html"
    } == {3}
    # Lubang laten (issue #1717): os.system/os.popen wajib menembak
    # shell_true; readText(charset)/readBytes wajib menembak
    # unbounded_read_text; window.open URL 500 karakter tanpa noopener
    # wajib menembak (dengan noopener bersih); trust-all wajib menembak
    # (check kosong baris 2-3, verifier true baris 6) sementara
    # TrustManagerFactory sistem (baris 7) bersih.
    # Dict-unpacking (issue #1996): baris 26-28 extra.py (`**opts`,
    # dict literal, `**kwargs` di Popen) wajib ikut menembak.
    # Glob/string `**` (issue #2025): baris 36-37 extra.py
    # (shell=True asli dan unpack `**opts` asli yang didahului
    # string glob) wajib ikut menembak.
    # Baris yang seluruhnya literal string (issue #2048): baris
    # 44-45 extra.py (panggilan asli sesudah string di baris yang
    # sama, dan panggilan di dalam interpolasi f-string) wajib
    # ikut menembak.
    shell_os_hit = {
        int(item["line"])
        for item in findings
        if item["rule_id"] == "shell_true" and item["path"] == "extra.py"
    } == {1, 2, 3, 4, 5, 6, 7, 11, 12, 13, 15, 16, 17, 19, 20, 21, 22, 26, 27, 28, 36, 37, 44, 45}
    # Nilai falsy (issue #1814): baris 8-10 extra.py (nol, False,
    # string kosong) TIDAK boleh menembak shell_true; baris 14
    # (0x0, issue #1831) juga falsy dan ikut bersih; baris 18
    # (None, issue #1938) juga falsy dan ikut bersih.
    shell_falsy_clean = not any(
        item["rule_id"] == "shell_true" and item["path"] == "extra.py"
        and int(item["line"]) in (8, 9, 10, 14, 18)
        for item in findings
    )
    # Peluncur shell eksplisit (issue #1980): baris 14-16 extra.kt
    # (sh/bash langsung maupun dibungkus listOf) wajib menembak;
    # baris 17 (biner "ls") wajib bersih.
    shell_pb_hit = {
        int(item["line"])
        for item in findings
        if item["rule_id"] == "shell_true" and item["path"] == "extra.kt"
    } == {14, 15, 16}
    # ProcessBuilder terbungkus (issue #2072, residu #2048):
    # baris 1, 3, 5, 7, 9 extra_pb_wrap.kt (langsung, listOf,
    # arrayOf, mutableListOf, dan "sh" dua baris di bawah) wajib
    # menembak di baris awalnya; baris 12 ("ls") dan baris 13-14
    # (di dalam string mentah / komentar) wajib bersih — asersi
    # himpunan eksak mengunci keduanya sekaligus.
    shell_pb_wrap_hit = {
        int(item["line"])
        for item in findings
        if item["rule_id"] == "shell_true" and item["path"] == "extra_pb_wrap.kt"
    } == {1, 3, 5, 7, 9}
    # ProcessBuilder lewat variabel (issue #2103, residu #2072):
    # baris 2, 3, 4, 6, 16, 18, 19, 21, 22, 24, 26
    # extra_pb_var.kt wajib menembak di baris pemakaiannya;
    # baris penugasan (1, 5, 7, 10, 11, 15, 17, 23, 25), baris 8
    # ("ls"), 12 (ditugaskan ulang ke "ls"), 13-14 (string mentah
    # / komentar), dan 20 (lanjutan baris 19) wajib bersih —
    # asersi himpunan eksak mengunci keduanya sekaligus.
    # Perluasan (issue #2122): baris 9 (`cmd` tak dikenal) kini
    # wajib ikut menembak — pengenal tak-dikenal dicurigai.
    # Bentuk Java yang sama (extra_pb_var.java): baris 2, 5
    # (`cmd` tak dikenal), dan 6 (`"/bin/sh"`) wajib menembak,
    # baris 4 ("ls") wajib bersih.
    shell_pb_var_hit = {
        int(item["line"])
        for item in findings
        if item["rule_id"] == "shell_true" and item["path"] == "extra_pb_var.kt"
    } == {2, 3, 4, 6, 9, 16, 18, 19, 21, 22, 24, 26}
    shell_pb_var_java_hit = {
        int(item["line"])
        for item in findings
        if item["rule_id"] == "shell_true" and item["path"] == "extra_pb_var.java"
    } == {2, 5, 6}
    # ProcessBuilder buta parameter/.trim()/jalur absolut (issue
    # #2122, residu #2103): baris 2, 5, 6, 8, 9, 11, 12, 21, 22,
    # 26, 27 extra_pb_2122.kt wajib menembak; baris 1, 3, 4, 7,
    # 10, 13, 14, 15, 16, 17, 18, 19, 20, 23, 24, 25 wajib
    # bersih — asersi himpunan eksak mengunci keduanya sekaligus.
    shell_pb_2122_hit = {
        int(item["line"])
        for item in findings
        if item["rule_id"] == "shell_true" and item["path"] == "extra_pb_2122.kt"
    } == {2, 5, 6, 8, 9, 11, 12, 21, 22, 26, 27}
    # Setter .command() (issue #2151, residu #1980): baris 2, 6,
    # 9, 14, 20, 22 extra_pb_2151.kt wajib menembak; baris 1, 3,
    # 4, 5, 7, 8, 10, 11, 12, 13, 15, 16, 17, 18, 19, 21 wajib
    # bersih — asersi himpunan eksak mengunci keduanya sekaligus.
    shell_pb_2151_hit = {
        int(item["line"])
        for item in findings
        if item["rule_id"] == "shell_true" and item["path"] == "extra_pb_2151.kt"
    } == {2, 6, 9, 14, 20, 22}
    # Sufiks string berargumen (issue #2154, residu #2122): baris
    # 6, 7, 8, 9, 10, 14, 15 extra_pb_2154.kt wajib menembak
    # (`sh` tetap shell / argumen tak dikenal / di luar batas);
    # baris 1, 2, 3, 4, 5, 11, 12, 13, 16, 17, 18, 19 wajib
    # bersih — asersi himpunan eksak mengunci keduanya sekaligus.
    shell_pb_2154_hit = {
        int(item["line"])
        for item in findings
        if item["rule_id"] == "shell_true" and item["path"] == "extra_pb_2154.kt"
    } == {6, 7, 8, 9, 10, 14, 15}
    # Literal bersufiks di jalur literal (issue #2164, residu
    # #2154): baris 2, 4, 5, 9, 10, 13, 19 extra_pb_2164.kt
    # wajib menembak (parameter `sh` #2122, `"sh"` polos,
    # sufiks yang nilainya tetap "sh", `.trim()` terbungkus
    # baris); baris 1, 3, 6, 7, 8, 11, 12, 14, 15, 16, 17, 18,
    # 20, 21 wajib bersih (pemicu issue `"bh"` dan kawanannya;
    # baris 11 `.repeat(2)` dulu menembak fail-closed, kini
    # bersih sejak #2189) — asersi himpunan eksak mengunci
    # keduanya sekaligus.
    shell_pb_2164_hit = {
        int(item["line"])
        for item in findings
        if item["rule_id"] == "shell_true" and item["path"] == "extra_pb_2164.kt"
    } == {2, 4, 5, 9, 10, 13, 19}
    # Sufiks pengubah nilai (issue #2189, residu #2154): baris
    # 11, 15, 16, 20 extra_pb_2189.kt wajib menembak (`.foo()`
    # tak dikenal fail-closed; `trim('x')`/`replace("a", "b")`/
    # `removePrefix("x")` nilainya tetap "sh"); baris 3-10,
    # 12-14, 17-19, 21, 22 wajib bersih (nilai terbukti bukan
    # shell) — asersi himpunan eksak mengunci keduanya sekaligus.
    shell_pb_2189_hit = {
        int(item["line"])
        for item in findings
        if item["rule_id"] == "shell_true" and item["path"] == "extra_pb_2189.kt"
    } == {11, 15, 16, 20}
    # Kurung pengelompok (issue #2190, residu #2122): baris 2, 4,
    # 6, 8, 10, 11 extra_pb_2190.kt wajib menembak (konstruktor,
    # setter, variabel, kurung ganda, tak-dikenal, pembungkus +
    # kurung); baris 3, 5, 7, 9, 12 wajib bersih — asersi
    # himpunan eksak mengunci keduanya sekaligus.
    shell_pb_2190_hit = {
        int(item["line"])
        for item in findings
        if item["rule_id"] == "shell_true" and item["path"] == "extra_pb_2190.kt"
    } == {2, 4, 6, 8, 10, 11}
    # Kurung pengelompok nilai shell (issue #2214, residu #2190):
    # baris 1-5, 8, 10, 13 extra_shell_2214.py wajib menembak
    # (termasuk terbungkus formatter dan jalur sadar-impor);
    # baris 6, 7, 9, 14 wajib bersih (falsy dalam kurung) —
    # asersi himpunan eksak mengunci keduanya sekaligus.
    shell_2214_hit = {
        int(item["line"])
        for item in findings
        if item["rule_id"] == "shell_true" and item["path"] == "extra_shell_2214.py"
    } == {1, 2, 3, 4, 5, 8, 10, 13}
    # Literal terbelah terbungkus/berantai/bentuk ulang (issue
    # #2073, residu #2049): baris 1, 3, 5, 6, 7, 8, 9, 13
    # extra_split_wrap.txt wajib menembak secret_split_literal
    # di baris literal pertamanya; baris 10 (lanjutan 3), 11
    # (total 9), dan 12 (`"B" * 5`) wajib bersih — asersi
    # himpunan eksak mengunci keduanya sekaligus. Perluasan
    # (issue #2102, residu #2073): baris 14 (rakit lewat
    # variabel, `a + b` dengan `b` memegang literal 20 karakter)
    # dan 16 (variabel + `"A".repeat(36)`) wajib ikut menembak;
    # perluasan (issue #2123, residu #2102): baris 15 (`c + d`,
    # `d` tak dikenal) wajib ikut menembak; baris 17 (lanjutan
    # `"abc"` pendek) wajib bersih. Bentuk yang sama di Kotlin
    # (extra_split_wrap.kt): baris 1, 3, 5, 7 wajib menembak,
    # baris 6 wajib bersih; perluasan #2102: baris 9, 10, 13, 15
    # wajib menembak; perluasan #2123: baris 11 wajib ikut
    # menembak, baris 8, 12, 14 wajib bersih.
    split_wrap_hit = {
        int(item["line"])
        for item in findings
        if item["rule_id"] == "secret_split_literal" and item["path"] == "extra_split_wrap.txt"
    } == {1, 3, 5, 6, 7, 8, 9, 13, 14, 15, 16}
    split_wrap_kt_hit = {
        int(item["line"])
        for item in findings
        if item["rule_id"] == "secret_split_literal" and item["path"] == "extra_split_wrap.kt"
    } == {1, 3, 5, 7, 9, 10, 11, 13, 15}
    # Pengenal tak-dikenal sebagai sufiks (issue #2123, residu
    # #2102): baris 1, 2, 3, 9, 10, 11, 12, 13
    # extra_split_2123.txt wajib menembak secret_split_literal;
    # baris 4, 5, 6, 7, 8, 14 wajib bersih — asersi himpunan
    # eksak mengunci keduanya sekaligus. Bentuk yang sama di
    # Kotlin (extra_split_2123.kt): baris 2, 6, 10 wajib
    # menembak; baris 1, 3, 4, 5, 7, 8, 9, 11, 12 wajib bersih.
    split_2123_hit = {
        int(item["line"])
        for item in findings
        if item["rule_id"] == "secret_split_literal" and item["path"] == "extra_split_2123.txt"
    } == {1, 2, 3, 9, 10, 11, 12, 13}
    split_2123_kt_hit = {
        int(item["line"])
        for item in findings
        if item["rule_id"] == "secret_split_literal" and item["path"] == "extra_split_2123.kt"
    } == {2, 6, 10}
    # Alias satu lompatan (issue #2146, residu #2102): baris 1,
    # 2, 3, 4, 9, 10, 11, 14 extra_split_2146.txt wajib
    # menembak secret_split_literal; baris 5, 6, 7, 8, 12, 13
    # wajib bersih — asersi himpunan eksak mengunci keduanya
    # sekaligus. Bentuk yang sama di Kotlin
    # (extra_split_2146.kt): baris 3, 7, 23 wajib menembak;
    # semua baris lain wajib bersih.
    split_2146_hit = {
        int(item["line"])
        for item in findings
        if item["rule_id"] == "secret_split_literal" and item["path"] == "extra_split_2146.txt"
    } == {1, 2, 3, 4, 9, 10, 11, 14}
    split_2146_kt_hit = {
        int(item["line"])
        for item in findings
        if item["rule_id"] == "secret_split_literal" and item["path"] == "extra_split_2146.kt"
    } == {3, 7, 23}
    # Rakit di luar rantai `+` (issue #2147): baris 1, 3, 4, 7,
    # 8, 11, 14, 15 extra_split_2147.txt wajib menembak
    # secret_split_literal; baris 2, 5, 6, 9, 10, 12, 13, 16,
    # 17, 18 wajib bersih — asersi himpunan eksak mengunci
    # keduanya sekaligus. Bentuk yang sama di Kotlin
    # (extra_split_2147.kt): baris 2, 7, 10, 12, 15 wajib
    # menembak; semua baris lain wajib bersih.
    split_2147_hit = {
        int(item["line"])
        for item in findings
        if item["rule_id"] == "secret_split_literal" and item["path"] == "extra_split_2147.txt"
    } == {1, 3, 4, 7, 8, 11, 14, 15}
    split_2147_kt_hit = {
        int(item["line"])
        for item in findings
        if item["rule_id"] == "secret_split_literal" and item["path"] == "extra_split_2147.kt"
    } == {2, 7, 10, 12, 15}
    # Positif palsu eksekusi dinamis (issue #1980): baris 23-25
    # extra.py (substring eval, pemanggilan metode .exec) dan baris
    # 17 extra.kt (biner non-shell) TIDAK boleh menembak shell_true.
    # Dict-unpacking (issue #1996): baris 29-30 extra.py (panggilan
    # polos tanpa `**`, gabung dict di luar panggilan subprocess)
    # juga TIDAK boleh menembak shell_true.
    # `**` di literal string/komentar (issue #2025, residu #1996):
    # baris 31-35 extra.py (glob `"**/*.kt"`, `"**"` kutip ganda
    # maupun tunggal, `shell=False` + `"**"`, `**` di komentar `#`)
    # juga TIDAK boleh menembak shell_true.
    # Baris yang seluruhnya literal string (issue #2048, sisa
    # residu #1996): baris 38-43 extra.py (contoh kode di dalam
    # string kutip ganda/tunggal/rangkap-tiga dan isi docstring
    # multi-baris) dan baris 46 (f-string tanpa interpolasi),
    # serta baris 21 extra.kt (`eval` di dalam string Kotlin),
    # juga TIDAK boleh menembak shell_true.
    shell_fp_clean = not any(
        item["rule_id"] == "shell_true"
        and (
            (item["path"] == "extra.py" and int(item["line"]) in (23, 24, 25, 29, 30, 31, 32, 33, 34, 35, 38, 39, 40, 41, 42, 43, 46))
            or (item["path"] == "extra.kt" and int(item["line"]) in (17, 21))
        )
        for item in findings
    )
    # Gaya impor buta (issue #2019): baris 2, 4, 6, 8, 10-11
    # extra_shell_alias.py (from-import, alias modul, alias nama,
    # unpacking, impor bintang, panggilan terbungkus) wajib
    # menembak shell_true; baris 13-17 (falsy / tanpa shell)
    # wajib bersih — asersi himpunan eksak mengunci keduanya.
    shell_alias_hit = {
        int(item["line"])
        for item in findings
        if item["rule_id"] == "shell_true" and item["path"] == "extra_shell_alias.py"
    } == {2, 4, 6, 8, 10, 11}
    # Penjaga positif palsu (issue #2019): TAK SATU PUN baris
    # extra_shell_fp.py boleh menembak — tanpa impor subprocess,
    # `run(`/`sp.run(`/`Popen(` adalah fungsi lain.
    # `**` di literal string/komentar (issue #2025, residu #1996):
    # baris 18-20 extra_shell_alias.py (string kutip-tunggal
    # `'**x'`, `**` di komentar `#` dalam panggilan terbungkus)
    # juga TIDAK boleh menembak shell_true.
    shell_alias_fp_clean = not any(
        item["rule_id"] == "shell_true"
        and (
            item["path"] == "extra_shell_fp.py"
            or (item["path"] == "extra_shell_alias.py" and int(item["line"]) in (18, 19, 20))
        )
        for item in findings
    )
    # Baca tak terbatas (issue #1717/#1782/#1984): baris 9-12 bentuk
    # lama; baris 18-19 readAllBytes (issue #1984) wajib ikut menembak.
    unbounded_new_hit = {
        int(item["line"])
        for item in findings
        if item["rule_id"] == "unbounded_read_text" and item["path"] == "extra.kt"
    } == {9, 10, 11, 12, 18, 19}
    # Baca berbatas (issue #1984): readNBytes(4096) di baris 20
    # wajib bersih — batas byte eksplisit, bukan baca tak terbatas.
    unbounded_fp_clean = not any(
        item["rule_id"] == "unbounded_read_text" and item["path"] == "extra.kt"
        and int(item["line"]) == 20
        for item in findings
    )
    blank_long_hit = any(
        item["rule_id"] == "unsafe_blank_window" and item["path"] == "sample_blank_long.js"
        and item["line"] == 1
        for item in findings
    )
    blank_long_safe = not any(
        item["rule_id"] == "unsafe_blank_window" and item["path"] == "sample_blank_long.js"
        and item["line"] == 2
        for item in findings
    )
    # Sarang-2 (issue #1780): baris 1 menembak, baris 2 (noopener) bersih.
    blank_nested_hit = any(
        item["rule_id"] == "unsafe_blank_window" and item["path"] == "sample_blank_nested.js"
        and item["line"] == 1
        for item in findings
    )
    blank_nested_safe = not any(
        item["rule_id"] == "unsafe_blank_window" and item["path"] == "sample_blank_nested.js"
        and item["line"] == 2
        for item in findings
    )
    # noopener-di-URL (issue #1813): baris 1 menembak, baris 2 bersih.
    blank_url_hit = any(
        item["rule_id"] == "unsafe_blank_window" and item["path"] == "sample_blank_url.js"
        and item["line"] == 1
        for item in findings
    )
    blank_url_safe = not any(
        item["rule_id"] == "unsafe_blank_window" and item["path"] == "sample_blank_url.js"
        and item["line"] == 2
        for item in findings
    )
    # Uraian argumen (issue #1829): baris 1-2 sample_blank_arg.js
    # menembak (noopener di URL template / di argumen target);
    # baris 3-4 bersih (fitur noreferrer / noopener yang sah).
    blank_arg_hit = {
        int(item["line"])
        for item in findings
        if item["rule_id"] == "unsafe_blank_window" and item["path"] == "sample_blank_arg.js"
    } == {1, 2}
    alias_2321_hit = {
        (item["rule_id"], int(item["line"]))
        for item in findings
        if item["path"] == "sample_alias_2321.kt"
    } == {("sensitive_log", 1), ("external_path_sink", 2),
          ("webview_javascript_enabled", 3),
          ("webview_javascript_enabled", 4),
          ("webview_js_bridge", 5), ("world_readable_file", 6)}
    nested_2320_hit = {
        int(item["line"])
        for item in findings
        if item["rule_id"] == "dom_xss_source" and item["path"] == "sample_nested_2320.js"
    } == {1, 2}
    fp_2319_hit = {
        (item["rule_id"], int(item["line"]))
        for item in findings
        if item["path"] == "sample_fp_2319.kt"
    } == {("global_coroutine_scope", 7), ("maintenance_marker", 8)}
    xml_2318_hit = {
        (item["rule_id"], int(item["line"]))
        for item in findings
        if item["path"] == "sample_xml_2318.xml"
    } == {("backup_enabled", 1), ("backup_enabled", 2),
          ("backup_enabled", 3), ("cleartext_base_config", 4),
          ("uses_cleartext_traffic", 5)}
    split_2317_hit = {
        int(item["line"])
        for item in findings
        if item["rule_id"] == "secret_split_literal" and item["path"] == "extra_split_2317.txt"
    } == {1, 2, 3, 4, 5, 6, 7, 8, 9}
    blank_2316_hit = {
        int(item["line"])
        for item in findings
        if item["rule_id"] == "unsafe_blank_window" and item["path"] == "sample_blank_2316.js"
    } == {1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11}
    trust_all_hit = {
        int(item["line"])
        for item in findings
        if item["rule_id"] == "trust_all_certs" and item["path"] == "extra_trust.kt"
    } == {2, 3, 6, 8}
    trust_safe_clean = not any(
        item["rule_id"] == "trust_all_certs" and item["path"] == "extra_trust.kt"
        and item["line"] == 7
        for item in findings
    )
    # Bentuk Java + throws (issue #1764) wajib menembak; lambda
    # Java (issue #1830) baris 2 dan 3 (deklarasi terpecah) ikut
    # menembak, lambda verifier sah baris 5 bersih.
    trust_java_hit = {
        int(item["line"])
        for item in findings
        if item["rule_id"] == "trust_all_certs" and item["path"] == "extra_trust.java"
    } == {1, 2, 3}
    trust_java_safe = not any(
        item["rule_id"] == "trust_all_certs" and item["path"] == "extra_trust.java"
        and item["line"] == 5
        for item in findings
    )
    # Router NanoHTTPD (issue #1726): import + 3 pemakaian wajib
    # menembak (baris 1-4); kelas dasar NanoHTTPD + serve() sendiri
    # (baris 5-6) wajib bersih.
    router_hit = {
        int(item["line"])
        for item in findings
        if item["rule_id"] == "nanohttpd_router" and item["path"] == "extra_router.kt"
    } == {1, 2, 3, 4}
    router_safe_clean = not any(
        item["rule_id"] == "nanohttpd_router" and item["path"] == "extra_router.kt"
        and item["line"] in (5, 6)
        for item in findings
    )
    unscanned_hit = any(
        item["rule_id"] == "file_unscanned" and item["path"] == "unscanned.js"
        for item in findings
    )
    big_unscanned_hit = any(
        item["rule_id"] == "file_unscanned" and item["path"] == "big_unscanned.js"
        for item in findings
    )
    big_not_scanned = not any(
        item["rule_id"] == "js_dynamic_exec" and item["path"] == "big_unscanned.js"
        for item in findings
    )
    # Aturan secret baru (issue #1937): baris sampel extra.txt
    # wajib menembak aturan pasangannya masing-masing — npm_ baris
    # 7, glpat- baris 8, sk_test_ baris 9 (sk_live_ baris 6 tetap
    # menembak secret_stripe_key yang sama). Tanpa asersi per-baris
    # ini, kembalinya pola stripe ke live-only tak menggagalkan
    # self-test (sk_live_ saja sudah memenuhi extra_rules_hit).
    secret_new_hit = (
        {int(item["line"]) for item in findings
         if item["rule_id"] == "secret_npm_token" and item["path"] == "extra.txt"} == {7}
        and {int(item["line"]) for item in findings
         if item["rule_id"] == "secret_gitlab_token" and item["path"] == "extra.txt"} == {8}
        and {int(item["line"]) for item in findings
         if item["rule_id"] == "secret_stripe_key" and item["path"] == "extra.txt"} == {6, 9}
    )
    # Positif palsu aturan secret baru (issue #1937): tak satu pun
    # baris extra_secret_fp.txt boleh menembak aturan npm/GitLab/
    # Stripe — awalan pendek dan kunci publishable wajib bersih.
    # Perluasan (issue #1985): begitu pula aturan Telegram,
    # whsec_, Slack (xoxe- pendek), dan literal terbelah.
    # Perluasan (issue #2181): begitu pula aturan OpenAI/
    # Anthropic (kunci utuh di bawah ambang, `mask-` tanpa batas
    # kata, belahan pendek, kelas skeleton `sk-cell`).
    # Perluasan (issue #2211): begitu pula 12 aturan token
    # modern (kunci utuh di bawah ambang, belahan pendek, kata
    # yang kebetulan mengandung awalan).
    # Perluasan (issue #2257): begitu pula 26 aturan token
    # runtime baru + perluasan OpenAI/Anthropic (kunci utuh di
    # bawah ambang, belahan pendek, kata biasa berawalan
    # generik-pendek).
    # Perluasan (issue #2259): begitu pula 5 aturan token
    # runtime baru + perluasan AWS (kunci utuh di bawah
    # ambang, token Discord huruf-kecil / segmen pertama
    # 23 karakter, kata 23-huruf berawalan `M`).
    secret_fp_clean = not any(
        item["rule_id"] in ("secret_npm_token", "secret_gitlab_token", "secret_stripe_key",
                            "secret_telegram_token", "secret_stripe_webhook",
                            "secret_slack_token", "secret_split_literal",
                            "secret_openai_key", "secret_anthropic_key",
                            "secret_digitalocean_token", "secret_shopify_token",
                            "secret_square_token", "secret_huggingface_token",
                            "secret_groq_key", "secret_sendgrid_key",
                            "secret_xai_key", "secret_perplexity_key",
                            "secret_google_oauth_token", "secret_google_client_secret",
                            "secret_google_refresh_token", "secret_jwt",
                            "secret_openrouter_key", "secret_replicate_token",
                            "secret_pypi_token", "secret_docker_token",
                            "secret_gitlab_group_token", "secret_slack_app_token",
                            "secret_slack_oauth_token", "secret_supabase_token",
                            "secret_linear_token", "secret_shopify_app_token",
                            "secret_notion_token", "secret_databricks_token",
                            "secret_atlassian_token", "secret_grafana_token",
                            "secret_tavily_key", "secret_fireworks_key",
                            "secret_doppler_token", "secret_twilio_sid",
                            "secret_brevo_key", "secret_postman_key",
                            "secret_planetscale_token", "secret_fly_token",
                            "secret_tailscale_key", "secret_notion_legacy_token",
                            "secret_airtable_token", "secret_mailgun_key",
                            "secret_deepseek_key", "secret_square_oauth_token",
                            "secret_digitalocean_oauth_token",
                            "secret_discord_bot_token",
                            "secret_slack_webhook_url",
                            "secret_aws_access_key")
        and item["path"] == "extra_secret_fp.txt"
        for item in findings
    )
    # Aturan secret baru (issue #1985, residu #1937): baris sampel
    # extra.txt wajib menembak aturan pasangannya masing-masing —
    # token Telegram baris 10, whsec_ baris 11, xoxe- baris 12
    # (lewat secret_slack_token yang diperluas), literal terbelah
    # baris 13. Himpunan eksak: baris lama xoxb- (4) wajib tetap
    # menembak aturan Slack yang sama. Perluasan (issue #2049):
    # literal terbelah bersebelahan tanpa `+` baris 14 wajib
    # menembak aturan belah yang sama.
    secret_1985_hit = (
        {int(item["line"]) for item in findings
         if item["rule_id"] == "secret_telegram_token" and item["path"] == "extra.txt"} == {10}
        and {int(item["line"]) for item in findings
         if item["rule_id"] == "secret_stripe_webhook" and item["path"] == "extra.txt"} == {11}
        and {int(item["line"]) for item in findings
         if item["rule_id"] == "secret_slack_token" and item["path"] == "extra.txt"} == {4, 12}
        and {int(item["line"]) for item in findings
         if item["rule_id"] == "secret_split_literal" and item["path"] == "extra.txt"} == {13, 14}
    )
    # Keluarga OpenAI/Anthropic (issue #2181): baris sampel
    # extra.txt wajib menembak aturan barunya — sk-proj- baris
    # 15 dan sk- baris 18 (secret_openai_key), sk-ant-api03-
    # baris 16 dan sk-ant-oat01- baris 17
    # (secret_anthropic_key); bentuk belah di
    # extra_split_2181.txt/.kt (baris 1-4) wajib menembak
    # secret_split_literal, baris 5-6 wajib bersih.
    # Perluasan (issue #2257): sk-svcacct- baris 31 dan
    # sk-admin- baris 32 ikut menembak secret_openai_key,
    # sk-ant-admin01- baris 34 ikut menembak
    # secret_anthropic_key.
    secret_2181_hit = (
        {int(item["line"]) for item in findings
         if item["rule_id"] == "secret_openai_key" and item["path"] == "extra.txt"} == {15, 18, 31, 32}
        and {int(item["line"]) for item in findings
         if item["rule_id"] == "secret_anthropic_key" and item["path"] == "extra.txt"} == {16, 17, 34}
        and {int(item["line"]) for item in findings
         if item["rule_id"] == "secret_split_literal" and item["path"] == "extra_split_2181.txt"} == {1, 2, 3, 4}
        and {int(item["line"]) for item in findings
         if item["rule_id"] == "secret_split_literal" and item["path"] == "extra_split_2181.kt"} == {1, 2, 3, 4}
    )
    # 12 keluarga token modern (issue #2211): baris sampel
    # extra.txt wajib menembak aturan barunya masing-masing —
    # dop_v1_ baris 19, shpat_ 20, sq0atp- 21, hf_ 22, gsk_
    # 23, SG. 24, xai- 25, pplx- 26, ya29. 27, GOCSPX- 28,
    # 1// 29, JWT 30; bentuk belah di extra_split_2211.txt/
    # .kt (baris 1-12) wajib menembak secret_split_literal,
    # baris 13-17 wajib bersih.
    secret_2211_hit = (
        {int(item["line"]) for item in findings
         if item["rule_id"] == "secret_digitalocean_token" and item["path"] == "extra.txt"} == {19}
        and {int(item["line"]) for item in findings
         if item["rule_id"] == "secret_shopify_token" and item["path"] == "extra.txt"} == {20}
        and {int(item["line"]) for item in findings
         if item["rule_id"] == "secret_square_token" and item["path"] == "extra.txt"} == {21}
        and {int(item["line"]) for item in findings
         if item["rule_id"] == "secret_huggingface_token" and item["path"] == "extra.txt"} == {22}
        and {int(item["line"]) for item in findings
         if item["rule_id"] == "secret_groq_key" and item["path"] == "extra.txt"} == {23}
        and {int(item["line"]) for item in findings
         if item["rule_id"] == "secret_sendgrid_key" and item["path"] == "extra.txt"} == {24}
        and {int(item["line"]) for item in findings
         if item["rule_id"] == "secret_xai_key" and item["path"] == "extra.txt"} == {25}
        and {int(item["line"]) for item in findings
         if item["rule_id"] == "secret_perplexity_key" and item["path"] == "extra.txt"} == {26}
        and {int(item["line"]) for item in findings
         if item["rule_id"] == "secret_google_oauth_token" and item["path"] == "extra.txt"} == {27}
        and {int(item["line"]) for item in findings
         if item["rule_id"] == "secret_google_client_secret" and item["path"] == "extra.txt"} == {28}
        and {int(item["line"]) for item in findings
         if item["rule_id"] == "secret_google_refresh_token" and item["path"] == "extra.txt"} == {29}
        and {int(item["line"]) for item in findings
         if item["rule_id"] == "secret_jwt" and item["path"] == "extra.txt"} == {30}
        and {int(item["line"]) for item in findings
         if item["rule_id"] == "secret_split_literal" and item["path"] == "extra_split_2211.txt"} == {1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12}
        and {int(item["line"]) for item in findings
         if item["rule_id"] == "secret_split_literal" and item["path"] == "extra_split_2211.kt"} == {1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12}
    )
    # 38 keluarga token runtime (issue #2257): baris sampel
    # extra.txt wajib menembak aturan barunya masing-masing —
    # sk-or-v1- baris 33, r8_ 35, pypi- 36, dckr_pat_ 37,
    # gldt-/glrt-/glcbt-/glptt-/gloas- 38-42, xapp- 43,
    # xoxo- 44, sbp_ 45, lin_api_ 46, shppa-/shpca-/shpss_
    # 47-49, ntn_ 50, dapi 51, ATATT3 52, glsa-/glc_ 53-54,
    # tvly- 55, fw_ 56, dp.pt. 57, SK/AC 58-59, xkeysib- 60,
    # PMAK- 61, pscale_tkn_ 62, fo1_ 63, tskey-api-/auth-
    # 64-65, secret_ 66, pat 67, key- 68 (sk-svcacct-/
    # sk-admin- 31-32 dan sk-ant-admin01- 34 diasersi di
    # secret_2181_hit karena memperluas aturan lama);
    # bentuk belah di extra_split_2257.txt/.kt (baris 1-38)
    # wajib menembak secret_split_literal, baris 39-46
    # wajib bersih.
    secret_2257_hit = (
        {int(item["line"]) for item in findings
         if item["rule_id"] == "secret_openrouter_key" and item["path"] == "extra.txt"} == {33}
        and {int(item["line"]) for item in findings
         if item["rule_id"] == "secret_replicate_token" and item["path"] == "extra.txt"} == {35}
        and {int(item["line"]) for item in findings
         if item["rule_id"] == "secret_pypi_token" and item["path"] == "extra.txt"} == {36}
        and {int(item["line"]) for item in findings
         if item["rule_id"] == "secret_docker_token" and item["path"] == "extra.txt"} == {37}
        and {int(item["line"]) for item in findings
         if item["rule_id"] == "secret_gitlab_group_token" and item["path"] == "extra.txt"} == {38, 39, 40, 41, 42}
        and {int(item["line"]) for item in findings
         if item["rule_id"] == "secret_slack_app_token" and item["path"] == "extra.txt"} == {43}
        and {int(item["line"]) for item in findings
         if item["rule_id"] == "secret_slack_oauth_token" and item["path"] == "extra.txt"} == {44}
        and {int(item["line"]) for item in findings
         if item["rule_id"] == "secret_supabase_token" and item["path"] == "extra.txt"} == {45}
        and {int(item["line"]) for item in findings
         if item["rule_id"] == "secret_linear_token" and item["path"] == "extra.txt"} == {46}
        and {int(item["line"]) for item in findings
         if item["rule_id"] == "secret_shopify_app_token" and item["path"] == "extra.txt"} == {47, 48, 49}
        and {int(item["line"]) for item in findings
         if item["rule_id"] == "secret_notion_token" and item["path"] == "extra.txt"} == {50}
        and {int(item["line"]) for item in findings
         if item["rule_id"] == "secret_databricks_token" and item["path"] == "extra.txt"} == {51}
        and {int(item["line"]) for item in findings
         if item["rule_id"] == "secret_atlassian_token" and item["path"] == "extra.txt"} == {52}
        and {int(item["line"]) for item in findings
         if item["rule_id"] == "secret_grafana_token" and item["path"] == "extra.txt"} == {53, 54}
        and {int(item["line"]) for item in findings
         if item["rule_id"] == "secret_tavily_key" and item["path"] == "extra.txt"} == {55}
        and {int(item["line"]) for item in findings
         if item["rule_id"] == "secret_fireworks_key" and item["path"] == "extra.txt"} == {56}
        and {int(item["line"]) for item in findings
         if item["rule_id"] == "secret_doppler_token" and item["path"] == "extra.txt"} == {57}
        and {int(item["line"]) for item in findings
         if item["rule_id"] == "secret_twilio_sid" and item["path"] == "extra.txt"} == {58, 59}
        and {int(item["line"]) for item in findings
         if item["rule_id"] == "secret_brevo_key" and item["path"] == "extra.txt"} == {60}
        and {int(item["line"]) for item in findings
         if item["rule_id"] == "secret_postman_key" and item["path"] == "extra.txt"} == {61}
        and {int(item["line"]) for item in findings
         if item["rule_id"] == "secret_planetscale_token" and item["path"] == "extra.txt"} == {62}
        and {int(item["line"]) for item in findings
         if item["rule_id"] == "secret_fly_token" and item["path"] == "extra.txt"} == {63}
        and {int(item["line"]) for item in findings
         if item["rule_id"] == "secret_tailscale_key" and item["path"] == "extra.txt"} == {64, 65}
        and {int(item["line"]) for item in findings
         if item["rule_id"] == "secret_notion_legacy_token" and item["path"] == "extra.txt"} == {66}
        and {int(item["line"]) for item in findings
         if item["rule_id"] == "secret_airtable_token" and item["path"] == "extra.txt"} == {67}
        and {int(item["line"]) for item in findings
         if item["rule_id"] == "secret_mailgun_key" and item["path"] == "extra.txt"} == {68}
        and {int(item["line"]) for item in findings
         if item["rule_id"] == "secret_split_literal" and item["path"] == "extra_split_2257.txt"} == {1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16, 17, 18, 19, 20, 21, 22, 23, 24, 25, 26, 27, 28, 29, 30, 31, 32, 33, 34, 35, 36, 37, 38}
        and {int(item["line"]) for item in findings
         if item["rule_id"] == "secret_split_literal" and item["path"] == "extra_split_2257.kt"} == {1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16, 17, 18, 19, 20, 21, 22, 23, 24, 25, 26, 27, 28, 29, 30, 31, 32, 33, 34, 35, 36, 37, 38}
    )
    # 15 keluarga token runtime (issue #2259): baris sampel
    # extra.txt wajib menembak aturan barunya masing-masing —
    # DeepSeek baris 69, sq0csp- 70, doo_/dor_v1_ 71-72,
    # Discord 73, webhook Slack 74, ABIA/ACCA/AIDA/AROA/
    # AGPA/AIPA/ANPA/ANVA/APKA 75-83 (secret_aws_access_key
    # yang diperluas); DeepSeek ikut menembak baris 18
    # (`sk-` + 48 huruf `E` — ekor heks 48 karakter juga
    # memenuhi ambang 32 DeepSeek, jadi satu baris itu
    # dituduh dua aturan — bukan bentrok, melainkan dua
    # bentuk kunci yang tumpang-tindih); AWS ikut menembak
    # baris 1 (contoh AKIA lama — marker audit-ignore di
    # sampingnya adalah komentar Python, bukan isi berkas
    # virtual, jadi temuannya tetap muncul di self-test);
    # bentuk belah di
    # extra_split_2259.txt/.kt (baris 1-15) wajib menembak
    # secret_split_literal, baris 16-19 wajib bersih.
    secret_2259_hit = (
        {int(item["line"]) for item in findings
         if item["rule_id"] == "secret_deepseek_key" and item["path"] == "extra.txt"} == {18, 69}
        and {int(item["line"]) for item in findings
         if item["rule_id"] == "secret_square_oauth_token" and item["path"] == "extra.txt"} == {70}
        and {int(item["line"]) for item in findings
         if item["rule_id"] == "secret_digitalocean_oauth_token" and item["path"] == "extra.txt"} == {71, 72}
        and {int(item["line"]) for item in findings
         if item["rule_id"] == "secret_discord_bot_token" and item["path"] == "extra.txt"} == {73}
        and {int(item["line"]) for item in findings
         if item["rule_id"] == "secret_slack_webhook_url" and item["path"] == "extra.txt"} == {74}
        and {int(item["line"]) for item in findings
         if item["rule_id"] == "secret_aws_access_key" and item["path"] == "extra.txt"} == {1, 75, 76, 77, 78, 79, 80, 81, 82, 83}
        and {int(item["line"]) for item in findings
         if item["rule_id"] == "secret_split_literal" and item["path"] == "extra_split_2259.txt"} == {1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15}
        and {int(item["line"]) for item in findings
         if item["rule_id"] == "secret_split_literal" and item["path"] == "extra_split_2259.kt"} == {1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15}
    )
    # Interpolasi string Kotlin (issue #2212): baris 2-7
    # extra_split_2212.txt wajib menembak secret_split_literal;
    # baris lain wajib bersih. Bentuk yang sama di Kotlin
    # (extra_split_2212.kt): baris 2-7 wajib menembak; semua
    # baris lain wajib bersih.
    split_2212_hit = {
        int(item["line"])
        for item in findings
        if item["rule_id"] == "secret_split_literal" and item["path"] == "extra_split_2212.txt"
    } == {2, 3, 4, 5, 6, 7}
    split_2212_kt_hit = {
        int(item["line"])
        for item in findings
        if item["rule_id"] == "secret_split_literal" and item["path"] == "extra_split_2212.kt"
    } == {2, 3, 4, 5, 6, 7}
    # Rakit lewat join/concat (issue #2213): baris 1-10
    # extra_split_2213.txt wajib menembak secret_split_literal;
    # baris lain wajib bersih. Bentuk yang sama di Kotlin
    # (extra_split_2213.kt): baris 1-10 wajib menembak; semua
    # baris lain wajib bersih.
    split_2213_hit = {
        int(item["line"])
        for item in findings
        if item["rule_id"] == "secret_split_literal" and item["path"] == "extra_split_2213.txt"
    } == {1, 2, 3, 4, 5, 6, 7, 8, 9, 10}
    split_2213_kt_hit = {
        int(item["line"])
        for item in findings
        if item["rule_id"] == "secret_split_literal" and item["path"] == "extra_split_2213.kt"
    } == {1, 2, 3, 4, 5, 6, 7, 8, 9, 10}
    # Rakit dua lompatan bersufiks dikenal (issue #2182):
    # baris 3, 4, 5, 9, 18, 24, 28, 34, 35, 39
    # extra_split_2182.txt wajib menembak secret_split_literal;
    # baris lain wajib bersih. Bentuk yang sama di Kotlin
    # (extra_split_2182.kt): baris 3, 6, 7, 11, 20, 26, 30, 36,
    # 37, 41 wajib menembak; semua baris lain wajib bersih.
    split_2182_hit = {
        int(item["line"])
        for item in findings
        if item["rule_id"] == "secret_split_literal" and item["path"] == "extra_split_2182.txt"
    } == {3, 4, 5, 9, 18, 24, 28, 34, 35, 39}
    split_2182_kt_hit = {
        int(item["line"])
        for item in findings
        if item["rule_id"] == "secret_split_literal" and item["path"] == "extra_split_2182.kt"
    } == {3, 6, 7, 11, 20, 26, 30, 36, 37, 41}
    # Turunan bersufiks tak-dikenal (issue #2219): baris 2, 3, 5,
    # 7, 11, 13, 17, 26 extra_split_2219.txt wajib menembak
    # secret_split_literal; baris lain wajib bersih. Bentuk yang
    # sama di Kotlin (extra_split_2219.kt): himpunan yang sama.
    split_2219_hit = {
        int(item["line"])
        for item in findings
        if item["rule_id"] == "secret_split_literal" and item["path"] == "extra_split_2219.txt"
    } == {2, 3, 5, 7, 11, 13, 17, 26}
    split_2219_kt_hit = {
        int(item["line"])
        for item in findings
        if item["rule_id"] == "secret_split_literal" and item["path"] == "extra_split_2219.kt"
    } == {2, 3, 5, 7, 11, 13, 17, 26}
    # Rakit lewat StringBuilder().apply (issue #2220): baris 1,
    # 4, 6, 9, 10, 12, 15, 16 extra_split_2220.txt wajib menembak
    # secret_split_literal; baris lain wajib bersih. Bentuk yang
    # sama di Kotlin (extra_split_2220.kt): himpunan yang sama.
    split_2220_hit = {
        int(item["line"])
        for item in findings
        if item["rule_id"] == "secret_split_literal" and item["path"] == "extra_split_2220.txt"
    } == {1, 4, 6, 9, 10, 12, 15, 16}
    split_2220_kt_hit = {
        int(item["line"])
        for item in findings
        if item["rule_id"] == "secret_split_literal" and item["path"] == "extra_split_2220.kt"
    } == {1, 4, 6, 9, 10, 12, 15, 16}
    # Rakit lewat buildString (issue #2183): baris 1, 4, 16, 20
    # extra_split_2183.txt wajib menembak secret_split_literal;
    # baris lain wajib bersih. Bentuk yang sama di Kotlin
    # (extra_split_2183.kt): baris 1, 4, 16, 21, 27 wajib
    # menembak; semua baris lain wajib bersih.
    split_2183_hit = {
        int(item["line"])
        for item in findings
        if item["rule_id"] == "secret_split_literal" and item["path"] == "extra_split_2183.txt"
    } == {1, 4, 16, 20}
    split_2183_kt_hit = {
        int(item["line"])
        for item in findings
        if item["rule_id"] == "secret_split_literal" and item["path"] == "extra_split_2183.kt"
    } == {1, 4, 16, 21, 27}
    # Ke-13 aturan yang sebelumnya tanpa sampel (#427) wajib menembak,
    # ditambah 3 aturan rahasia baru (#847).
    extra_rules_hit = {
        "secret_aws_access_key", "secret_private_key", "webview_js_bridge",
        "webview_javascript_enabled", "backup_enabled", "shell_true",
        "unsafe_blank_window", "cleartext_base_config", "uses_cleartext_traffic", "debug_stack_trace",
        "global_coroutine_scope", "non_null_assertion",
        "header_comparison_case_sensitive", "file_scoped_catch_all",
        "secret_slack_token", "secret_google_api_key", "secret_stripe_key",
        "secret_npm_token", "secret_gitlab_token",
        "secret_telegram_token", "secret_stripe_webhook", "secret_split_literal",
        "secret_openai_key", "secret_anthropic_key",
        "secret_digitalocean_token", "secret_shopify_token",
        "secret_square_token", "secret_huggingface_token",
        "secret_groq_key", "secret_sendgrid_key",
        "secret_xai_key", "secret_perplexity_key",
        "secret_google_oauth_token", "secret_google_client_secret",
        "secret_google_refresh_token", "secret_jwt",
        "secret_openrouter_key", "secret_replicate_token",
        "secret_pypi_token", "secret_docker_token",
        "secret_gitlab_group_token", "secret_slack_app_token",
        "secret_slack_oauth_token", "secret_supabase_token",
        "secret_linear_token", "secret_shopify_app_token",
        "secret_notion_token", "secret_databricks_token",
        "secret_atlassian_token", "secret_grafana_token",
        "secret_tavily_key", "secret_fireworks_key",
        "secret_doppler_token", "secret_twilio_sid",
        "secret_brevo_key", "secret_postman_key",
        "secret_planetscale_token", "secret_fly_token",
        "secret_tailscale_key", "secret_notion_legacy_token",
        "secret_airtable_token", "secret_mailgun_key",
        "secret_deepseek_key", "secret_square_oauth_token",
        "secret_digitalocean_oauth_token", "secret_discord_bot_token",
        "secret_slack_webhook_url",
    } <= by_rule
    # Bentuk properti Kotlin (issue #1707): `javaScriptEnabled = true`
    # di extra.kt baris 3 wajib menembak aturan yang sama dengan
    # bentuk setter Java di baris 2.
    kotlin_js_prop = any(
        item["rule_id"] == "webview_javascript_enabled" and item["path"] == "extra.kt"
        and item["line"] == 3
        for item in findings
    )
    # Bentuk terbungkus baris (issue #1779): penugasan DAN setter yang
    # nilainya dibungkus ke baris berikut di extra_wrapped.kt wajib
    # menembak di baris awalnya (1 dan 3) lewat lintasan multi-baris.
    wrapped_js = {
        item["line"]
        for item in findings
        if item["rule_id"] == "webview_javascript_enabled"
        and item["path"] == "extra_wrapped.kt"
    } == {1, 3}
    # Cakupan ekstensi (#847): sampel di .env dan tanpa ekstensi menembak.
    env_hit = any(
        item["rule_id"] == "secret_github_token" and item["path"] == "extra.env"
        for item in findings
    )
    noext_hit = any(
        item["rule_id"] == "secret_private_key" and item["path"] == "extra_hook"
        for item in findings
    )
    nested_log = any(
        item["rule_id"] == "sensitive_log" and item["path"] == "sample_nested.kt"
        for item in findings
    )
    nested_sql = any(
        item["rule_id"] == "sql_injection_sink" and item["path"] == "sample_nested.kt"
        for item in findings
    )
    nested_path = any(
        item["rule_id"] == "external_path_sink" and item["path"] == "sample_nested.kt"
        for item in findings
    )
    nested2_log = any(
        item["rule_id"] == "sensitive_log" and item["path"] == "sample_nested2.kt"
        for item in findings
    )
    nested2_path = any(
        item["rule_id"] == "external_path_sink" and item["path"] == "sample_nested2.kt"
        for item in findings
    )
    nested3_log = any(
        item["rule_id"] == "sensitive_log" and item["path"] == "sample_nested3.kt"
        for item in findings
    )
    nested5_log = any(
        item["rule_id"] == "sensitive_log" and item["path"] == "sample_nested5.kt"
        for item in findings
    )
    strparen_fp = any(
        item["rule_id"] == "sensitive_log" and item["line"] == 2
        and item["path"] == "sample_strparen.kt"
        for item in findings
    )
    strparen_leak = any(
        item["rule_id"] == "sensitive_log" and item["line"] == 4
        and item["path"] == "sample_strparen.kt"
        for item in findings
    )
    tplcomment_leak = any(
        item["rule_id"] == "sensitive_log" and item["path"] == "sample_tplcomment.kt"
        for item in findings
    )
    comment_leak = any(
        item["rule_id"] == "sensitive_log" and item["line"] == 5
        and item["path"] == "sample_comment.kt"
        for item in findings
    )
    strparen_semi = any(
        item["rule_id"] == "sensitive_log" and item["line"] == 6
        and item["path"] == "sample_strparen.kt"
        for item in findings
    )
    # Pengenal session/auth (issue #1939): baris 2-6 sampel wajib
    # menembak, baris 7 (Log polos) wajib bersih. Substring palsu
    # (issue #1977): baris 8-14 wajib bersih, sedangkan batas kata
    # yang dijaga di baris 15-17 wajib menembak — asersi himpunan
    # eksak ini mengunci keduanya sekaligus (baris bersih mana pun
    # yang menembak, atau baris jaga mana pun yang lolos,
    # menggagalkan self-test).
    senslog_hit = {
        int(item["line"])
        for item in findings
        if item["rule_id"] == "sensitive_log" and item["path"] == "sample_senslog.kt"
    } == {2, 3, 4, 5, 6, 15, 16, 17}
    # Sink log/stdout buta (issue #1983): baris 2-8 dan 13 sampel
    # sample_senslog_1983.kt wajib menembak; baris 9-12 wajib bersih —
    # asersi himpunan eksak mengunci keduanya sekaligus.
    senslog_1983_hit = {
        int(item["line"])
        for item in findings
        if item["rule_id"] == "sensitive_log" and item["path"] == "sample_senslog_1983.kt"
    } == {2, 3, 4, 5, 6, 7, 8, 13}
    # Ejaan kunci akses/passwd buta (issue #1997): baris 2-9 sampel
    # sample_senslog_1997.kt wajib menembak (tujuh bentuk baru +
    # regresi bearerToken); baris 10-11 wajib bersih — asersi
    # himpunan eksak mengunci keduanya sekaligus.
    senslog_1997_hit = {
        int(item["line"])
        for item in findings
        if item["rule_id"] == "sensitive_log" and item["path"] == "sample_senslog_1997.kt"
    } == {2, 3, 4, 5, 6, 7, 8, 9}
    # False positive residu #1997 (issue #2024): baris 2-8 sampel
    # sample_senslog_2024.kt wajib bersih (penghitung sesi/auth);
    # baris 9-12 wajib menembak (rahasia asli + batas sufiks eksak)
    # — asersi himpunan eksak mengunci keduanya sekaligus.
    senslog_2024_hit = {
        int(item["line"])
        for item in findings
        if item["rule_id"] == "sensitive_log" and item["path"] == "sample_senslog_2024.kt"
    } == {9, 10, 11, 12}
    # Pengecualian hitung timpang (issue #2045): baris 2-20 sampel
    # sample_senslog_2045.kt wajib bersih (penghitung token/pin/
    # secret dan saudaranya, semua varian sufiks/bentuk); baris
    # 21-29 wajib menembak (rahasia asli + batas sufiks eksak) —
    # asersi himpunan eksak mengunci keduanya sekaligus.
    senslog_2045_hit = {
        int(item["line"])
        for item in findings
        if item["rule_id"] == "sensitive_log" and item["path"] == "sample_senslog_2045.kt"
    } == {21, 22, 23, 24, 25, 26, 27, 28, 29}
    # Kata sensitif di dalam literal string (issue #2095): baris
    # 2-4, 8 dan 10 sampel sample_senslog_2095.kt wajib bersih
    # (label/tag string dan sink di dalam string); baris 5-7 dan
    # 9 wajib menembak (interpolasi template, label + variabel
    # asli, dan pengenal polos) — asersi himpunan eksak mengunci
    # keduanya sekaligus.
    senslog_2095_hit = {
        int(item["line"])
        for item in findings
        if item["rule_id"] == "sensitive_log" and item["path"] == "sample_senslog_2095.kt"
    } == {5, 6, 7, 9}
    # Pengenal ber-backtick Kotlin (issue #2191, residu #2095):
    # baris 2, 3, 7 sample_backtick_2191.kt wajib menembak
    # sensitive_log (2095a, kontrol 2095b, pemakaian sesudah
    # deklarasi ber-backtick); baris 5, 6, 8 wajib bersih
    # (deklarasi nama fungsi tes 2095d, deklarasi variabel,
    # pemanggilan fungsi bernama backtick). Baris 4 dan 12 wajib
    # menembak shell_true (2095c fail-closed dan lewat penilaian);
    # baris 10 wajib bersih — asersi himpunan eksak mengunci
    # ketiganya sekaligus, per aturan.
    backtick_2191_sens_hit = {
        int(item["line"])
        for item in findings
        if item["rule_id"] == "sensitive_log" and item["path"] == "sample_backtick_2191.kt"
    } == {2, 3, 7}
    backtick_2191_shell_hit = {
        int(item["line"])
        for item in findings
        if item["rule_id"] == "shell_true" and item["path"] == "sample_backtick_2191.kt"
    } == {4, 12}
    # Setelan file-access WebView (issue #1940): baris 2-6 sampel
    # wajib menembak (tiga properti + dua setter Java); baris 7-8
    # (= false eksplisit) wajib bersih; baris 9 (nilai terbungkus)
    # wajib menembak di baris awalnya lewat lintasan multi-baris.
    webview_file_hit = {
        int(item["line"])
        for item in findings
        if item["rule_id"] == "webview_file_access"
        and item["path"] == "sample_webview_file.kt"
    } == {2, 3, 4, 5, 6, 9}
    # Sink + sumber buta (issue #1941): baris 2-10 sampel wajib
    # menembak (tiga konstruktor stream baru, File atas session.uri,
    # Files.* atas Path.of/Paths.get, getQueryParameter,
    # queryParameterString, getParameters()); baris 11-14 wajib
    # bersih; baris 15 (sink terbungkus) wajib menembak di baris
    # awalnya lewat lintasan multi-baris. Sink + sumber buta
    # (issue #1982): baris 17-19 wajib menembak (FileReader/
    # FileWriter dari parms[, File atas uri.path); baris 20-21
    # wajib bersih (FileReader/FileWriter atas path sah).
    # Oracle lewat Path.of/Paths.get (issue #2100): baris 22-25
    # wajib bersih (oracle atas Path.of/Paths.get dari parms[);
    # baris 26 wajib menembak (sink baca nyata sebaris oracle).
    extpath_hit = {
        int(item["line"])
        for item in findings
        if item["rule_id"] == "external_path_sink"
        and item["path"] == "sample_extpath.kt"
    } == {2, 3, 4, 5, 6, 7, 8, 9, 10, 15, 17, 18, 19, 26}
    # Penanda maintenance (issue #1978): baris 1-5 sampel wajib
    # menembak (empat penanda + `//TODO` tanpa spasi); baris 6-8  # audit-ignore: maintenance_marker
    # wajib bersih (TLD `.xxx`, notasi escape `\xXX`, ekstensi
    # `.todo`) — asersi himpunan eksak ini mengunci keduanya
    # sekaligus.
    # Kata Inggris biasa (issue #2101): baris 9-10 wajib bersih
    # (prosa "hack" di tengah kalimat); baris 11-13 wajib
    # menembak (tiga bentuk label HACK) — himpunan eksak yang
    # sama mengunci ketiganya sekaligus.
    maint_hit = {
        int(item["line"])
        for item in findings
        if item["rule_id"] == "maintenance_marker"
        and item["path"] == "sample_maint.txt"
    } == {1, 2, 3, 4, 5, 11, 12, 13}
    # Sink query() buta (issue #1981): baris 2-5 sampel wajib
    # menembak (query gabungan `+`, gabungan `${}`, dan gabungan
    # terbungkus formatter); baris 7-9 wajib bersih (seleksi
    # variabel berparameter, seleksi null, seleksi `?`); baris 10
    # (rawQuery lama) wajib tetap menembak — asersi himpunan eksak
    # ini mengunci keduanya sekaligus.
    # Sink delete()/update() buta (issue #2020): baris 11-14 wajib
    # menembak (delete/update gabungan `+`, delete interpolasi
    # `${}`, delete terbungkus formatter); baris 16-18 dan 19-22
    # dan 24 wajib bersih (whereClause `?`, whereClause `null`,
    # gabungan dua literal, `File.delete()` + `+=`, deklarasi
    # `fun delete(`) — asersi himpunan eksak yang sama mengunci
    # keduanya sekaligus.
    # Interpolasi `$var` telanjang (issue #2094): baris 25-28 dan
    # 33 wajib menembak (keempat sink probe + `$user.name`);
    # baris 29 (delete terbungkus, `$id` di baris lanjutan) yang
    # dulu wajib bersih sebagai residu yang dikunci kini wajib
    # menembak (issue #2120); baris 31-32 wajib bersih (`\$id`
    # escape dan `$5` angka). Interpolasi terbungkus (issue
    # #2120): baris 34 (`$id`), 37 (`${id}`), 49 (string mentah
    # `$id`), dan 57 (`${user.name}` — segmen akhir berhuruf
    # kecil, bukan konstan) wajib menembak di baris awal
    # panggilan; baris 40 (`?` berparameter), 42 (tanpa
    # interpolasi), 45 (`\$id` escape), 47 (`$5`), 52-53
    # (`${MediaStore...}` terbungkus), 54 (konstan sebaris), 55
    # (`$LIMIT` telanjang), dan 56 (rantai konstan telanjang)
    # wajib bersih; baris 51 (`\\$id` sebaris — residu lama
    # #2094) wajib menembak — asersi himpunan eksak yang sama
    # mengunci ketiganya sekaligus.
    # Seleksi di variabel (issue #2188): baris 62 (pemicu issue),
    # 70 (gabungan `+` di variabel), dan 75 (alias satu lompatan)
    # wajib ikut menembak; baris 66 (situs hidup `LIKE ?`) dan 79
    # (seleksi variabel `?`) wajib bersih.
    sql_query_hit = {
        int(item["line"])
        for item in findings
        if item["rule_id"] == "sql_injection_sink"
        and item["path"] == "sample_sql_query.kt"
    } == {2, 3, 4, 5, 10, 11, 12, 13, 14, 25, 26, 27, 28, 29, 33, 34, 37, 49, 51, 57, 62, 70, 75}
    # Perakitan lewat formatter (issue #2215): baris 2, 3, 7, 11
    # sample_sql_2215.kt wajib menembak sql_injection_sink
    # (String.format sebaris, terbungkus, dan lewat variabel);
    # baris 4, 5, 6, 13, 14, 15 wajib bersih — asersi himpunan
    # eksak mengunci keduanya sekaligus. %-format Python
    # (sample_sql_2215.py): baris 1, 3, 4, 8 wajib menembak;
    # baris 2, 5, 6, 7 wajib bersih.
    sql_2215_kt_hit = {
        int(item["line"])
        for item in findings
        if item["rule_id"] == "sql_injection_sink"
        and item["path"] == "sample_sql_2215.kt"
    } == {2, 3, 7, 11}
    # Seleksi lewat parameter fungsi + sufiks situs panggil +
    # RHS multi-baris (issue #2223): baris 3, 6, 11, 15, 19, 33,
    # 37, 40 sample_sql_2223.kt wajib menembak
    # sql_injection_sink; baris lain wajib bersih — asersi
    # himpunan eksak mengunci keduanya sekaligus.
    sql_2223_kt_hit = {
        int(item["line"])
        for item in findings
        if item["rule_id"] == "sql_injection_sink"
        and item["path"] == "sample_sql_2223.kt"
    } == {3, 6, 11, 15, 19, 33, 37, 40}
    sql_2215_py_hit = {
        int(item["line"])
        for item in findings
        if item["rule_id"] == "sql_injection_sink"
        and item["path"] == "sample_sql_2215.py"
    } == {1, 3, 4, 8}
    xss_2270_hit = {
        int(item["line"])
        for item in findings
        if item["rule_id"] == "dom_xss_source"
        and item["path"] == "sample_xss_2270.js"
    } == {1, 2, 3, 4, 5, 6, 7}
    xss_2271_hit = {
        int(item["line"])
        for item in findings
        if item["rule_id"] == "dom_xss_source"
        and item["path"] == "sample_xss_2271.js"
    } == {3, 6}
    trust_2272_hit = {
        int(item["line"])
        for item in findings
        if item["rule_id"] == "trust_all_certs"
        and item["path"] == "sample_trust_2272.kt"
    } == {1, 2, 3, 4, 5}
    shell_2273_hit = {
        int(item["line"])
        for item in findings
        if item["rule_id"] == "shell_true"
        and item["path"] == "sample_shell_2273.py"
    } == {1, 2, 3, 4, 5}
    shell_2654_hit = {
        int(item["line"])
        for item in findings
        if item["rule_id"] == "shell_true"
        and item["path"] == "sample_shell_2654.kt"
    } == {1, 2, 3, 4} and {
        int(item["line"])
        for item in findings
        if item["rule_id"] == "shell_true"
        and item["path"] == "sample_shell_2654.py"
    } == {2, 4, 6}
    shell_2718_hit = {
        int(item["line"])
        for item in findings
        if item["rule_id"] == "shell_true"
        and item["path"] == "sample_shell_2718.kt"
    } == {1, 2, 3, 4, 5} and {
        int(item["line"])
        for item in findings
        if item["rule_id"] == "shell_true"
        and item["path"] == "sample_shell_2718.py"
    } == {2, 4, 6, 7, 8, 9}
    header_2658_hit = {
        int(item["line"])
        for item in findings
        if item["rule_id"] == "header_comparison_case_sensitive"
        and item["path"] == "sample_header_2658.kt"
    } == {1, 2, 3, 5, 7}
    read_2659_hit = {
        int(item["line"])
        for item in findings
        if item["rule_id"] == "unbounded_read_text"
        and item["path"] == "sample_read_2659.kt"
    } == {1, 2, 3, 4, 6, 7, 8, 9}
    supp_2274_hit = {
        int(item["line"])
        for item in findings
        if item["rule_id"] == "dom_xss_source"
        and item["path"] == "sample_supp_2274.js"
    } == {1}
    # Pemilihan berkas fail-open (issue #2275): build/node_modules,
    # symlink keluar root, biner ber-NUL wajib file_unscanned.
    with tempfile.TemporaryDirectory() as _dir_2275:
        _root_2275 = Path(_dir_2275)
        (_root_2275 / "build").mkdir()
        (_root_2275 / "build" / "x.js").write_text("el.innerHTML = it.name;")
        (_root_2275 / "bin.js").write_bytes(b"a\x00b")
        try:
            (_root_2275 / "link.js").symlink_to("/etc/hostname")
        except OSError:
            pass
        skipped_2275_hit = {
            str(item["path"])
            for item in scan_path(_root_2275)
            if item["rule_id"] == "file_unscanned"
        } >= {"build/x.js", "bin.js", "link.js"}
    # Excerpt secret teredaksi (issue #2276).
    _tok_2276 = "ghp_" + "A" * 36  # audit-ignore: secret_split_literal
    excerpt_2276_hit = all(
        _tok_2276 not in str(item.get("excerpt", ""))
        for item in scan_text(Path("sample_excerpt_2276.py"), [f't = "{_tok_2276}"'])
    ) and bool(scan_text(Path("sample_excerpt_2276.py"), [f't = "{_tok_2276}"']))
    # Excerpt non-secret tak mencetak token modern (issue #2653).
    _tok_2653 = ("eyJ" + "a" * 20 + "." + "b" * 20 + "." + "c" * 20)  # audit-ignore: secret_split_literal
    _temuan_2653 = scan_text(
        Path("sample_excerpt_2653.kt"),
        [f"// TODO bersihkan token {_tok_2653} nanti"])
    excerpt_2653_hit = bool(_temuan_2653) and all(
        _tok_2653 not in str(item.get("excerpt", ""))
        for item in _temuan_2653)
    # Excerpt secret pendek/terbelah pemecah (issue #2719).
    _baris_2719 = [
        "// password hunter2",
        "val u = \"https://user:password123@example.com/x\"",
        "// key abcd1234!efgh5678",
        "// token abcdefghij~klmnopqrst",
        "Authorization: Bearer abc123",
    ]
    excerpt_2719_hit = all(
        rahasia not in _excerpt_aman(baris, "maintenance_marker")
        for baris, rahasia in zip(
            _baris_2719,
            ("hunter2", "password123", "abcd1234", "abcdefghij",
             "abc123")))
    # Excerpt kata kunci majemuk + Authorization tanpa titik dua
    # (issue #2790), plus kontrol substring bukan segmen.
    _baris_2790 = [
        "keystore_password = hunter2",
        "client_secret = abc123",
        "my_password = hunter2",
        "storePassword = hunter2",
        "Authorization Bearer abc123",
        "Authorization Basic abc123",
        "keystore = abc123",
        "pass = hunter2",
        "clientSecret = abc123",
        "userPin = 1234",
        "token_value = abc123",
        "password is hunter2",
    ]
    excerpt_2790_hit = all(
        rahasia not in _excerpt_aman(baris, "shell_true")
        for baris, rahasia in zip(
            _baris_2790,
            ("hunter2", "abc123", "hunter2", "hunter2", "abc123",
             "abc123", "abc123", "hunter2", "abc123", "1234",
             "abc123", "hunter2"))) and all(
        _excerpt_aman(baris, "shell_true") == baris
        for baris in ("monkey = banana", "keyboard = abc",
                      "tokenizer = abc", "secretary = abc",
                      "passage = abc", "author = john"))
    # Excerpt kunci berkuotip/XML, operator majemuk, segmen
    # tetangga, dan skema telanjang (issue #2851), plus kontrol
    # substring bukan segmen untuk segmen barunya.
    _baris_2851 = [
        '"password": "hunter2"',
        "'password': 'hunter2'",
        "<password>hunter2</password>",
        "password => hunter2",
        "password -> hunter2",
        "password === hunter2",
        "storepass = hunter2",
        "keypass = hunter2",
        "passcode = hunter2",
        "otp = hunter2",
        "seed = hunter2",
        "mnemonic = hunter2",
        "signature = hunter2",
        "?sig=hunter2",
        "jwt = hunter2",
        "session = hunter2",
        "Set-Cookie: id=hunter2",
        "Basic hunter2",
        "Digest hunter2",
    ]
    excerpt_2851_hit = all(
        "hunter2" not in _excerpt_aman(baris, "shell_true")
        for baris in _baris_2851) and all(
        _excerpt_aman(baris, "shell_true") == baris
        for baris in ("signal = abc", "design = abc",
                      "seeded = abc", "sessions = abc"))
    # Excerpt identifier gabungan lowercase + passphrase
    # multi-kata (issue #2923), plus kontrol substring.
    _baris_2923 = [
        "clientsecret = hunter2",
        "webhooksecret = hunter2",
        "masterkey = hunter2",
        "encryptionkey = hunter2",
        "signingkey = hunter2",
        "bearertoken = hunter2",
        "refreshtoken = hunter2",
        "secretkey = hunter2",
        "sessionid = hunter2",
        "storepassword = hunter2",
        "keystorepassword = hunter2",
        "htpasswd = hunter2",
        "dsn = hunter2",
        "connectionstring = hunter2",
        "apikey = hunter2",
        "accesstoken = hunter2",
        "privatekey = hunter2",
    ]
    excerpt_2923_hit = all(
        "hunter2" not in _excerpt_aman(baris, "shell_true")
        for baris in _baris_2923) and all(
        kata not in _excerpt_aman(baris, "shell_true")
        for baris in ("passphrase = correct horse battery",
                      "password is correct horse")
        for kata in ("correct", "horse", "battery")) and all(
        _excerpt_aman(baris, "shell_true") == baris
        for baris in ("monkey = banana", "keyboard = abc",
                      "tokenizer = abc", "secretary = abc",
                      "passage = abc", "author = john",
                      "keynote = abc", "connection = abc"))
    # Excerpt gabungan tiga bagian + multi-kata (issue #2943).
    _baris_2943 = [
        "myclientsecret = alpha", "clientsecretvalue = alpha",
        "apisecretkey = alpha", "mysecretkey = alpha",
        "wifipassword = alpha", "loginpassword = alpha",
        "defaultpassword = alpha", "oldpassword = alpha",
        "newpassword = alpha", "vaultpassword = alpha",
        "storekeypassword = alpha", "emailpassword = alpha",
        "hotspotpassword = alpha",
        "password = alpha bravo charlie",
        "secret = alpha bravo charlie", "token = alpha bravo",
        'password is "correct horse" battery',
        "passphrase = 'correct horse' battery",
        "password equals correct horse",
        "password - alpha", "password|alpha", "password(alpha)",
    ]
    excerpt_2943_hit = all(
        kata not in _excerpt_aman(baris, "shell_true")
        for baris in _baris_2943
        for kata in ("alpha", "bravo", "charlie", "correct",
                     "horse", "battery")) and all(
        _excerpt_aman(baris, "shell_true") == baris
        for baris in ("monkey = banana", "keyboard = abc",
                      "tokenizer = abc", "secretary = abc",
                      "passage = abc", "author = john",
                      "sessions = abc", "seeded = abc"))
    # Excerpt imbuhan satu huruf + passphrase berkoma (issue
    # #3017), leetspeak + koma ganda/awal (issue #3073).
    excerpt_3017_hit = all(
        kata not in _excerpt_aman(baris, "shell_true")
        for baris in ("xpassword = alpha", "passwordx = alpha",
                      "apassword = alpha", "passworda = alpha",
                      "mypasswordx = alpha", "xsecret = alpha",
                      "password = alpha,bravo",
                      "password = alpha;bravo",
                      "password = alpha, bravo charlie",
                      "passw0rd = alpha", "p4ssword = alpha",
                      "s3cret = alpha", "t0k3n = alpha",
                      "p@ssword = alpha", "pa55word = alpha",
                      "secret = alpha,,bravo",
                      "secret = alpha;;bravo",
                      "password = ,alpha")
        for kata in ("alpha", "bravo", "charlie")) and all(
        _excerpt_aman(baris, "shell_true") == baris
        for baris in ("monkey = banana", "keyboard = abc",
                      "tokenizer = abc", "secretary = abc",
                      "passage = abc", "author = john",
                      "sessions = abc", "seeded = abc"))
    # Segmentasi DP linear (issue #3018): identifier raksasa
    # berpola segmen berulang wajib bervonis sama tanpa
    # kuadratik (versi lama 4 detik untuk 1203 char).
    excerpt_3018_hit = (
        _identifier_kredensial("key" + "api" * 400)
        and not _identifier_kredensial("monkey" * 200)
        and _identifier_kredensial("xpassword")
        and not _identifier_kredensial("keyboard"))
    sql_2277_hit = {
        int(item["line"])
        for item in findings
        if item["rule_id"] == "sql_injection_sink"
        and item["path"] == "sample_sql_2277.kt"
    } == {1}
    if missing or suppressed or str_leak or prose_suppressed or not leak_next_line or not multi_leak or not multi_sql or fp_hit or not nested_log or not nested_sql or not nested_path or not nested2_log or not nested2_path or strparen_fp or not strparen_leak or not strparen_semi or not comment_leak or not nested3_log or not nested5_log or not tplcomment_leak or not multi_js or not multi_xss or not unscanned_hit or not big_unscanned_hit or not big_not_scanned or not extra_rules_hit or not secret_new_hit or not secret_fp_clean or not secret_1985_hit or not env_hit or not noext_hit or not catch_komentar or not catch_multibaris or catch_berisi_fp or not kotlin_js_prop or not wrapped_js or not xss_server_hit or not xss_server2_hit or not xss_entity_hit or not xss_template_hit or not xss_server3_hit or not xss_1979_hit or not xss_1979_dyn_hit or not xss_2092_hit or not xss_2093_hit or not xss_2119_hit or not xss_2148_hit or not xss_2149_hit or not xss_2184_hit or not xss_2185_hit or not xss_2216_hit or not xss_2221_hit or not dyn_2150_hit or not dyn_2186_hit or not dyn_2217_hit or not dyn_2222_hit or not dyn_2244_hit or not dyn_2244_html_hit or not xss_safe_clean or len(supp_js_next) != 1 or supp_extra_count != 0 or supp_extra_env != 0 or supp_extra_hook != 0 or supp_extra_py != 0 or supp_leak_wrong or not shell_os_hit or not shell_falsy_clean or not shell_pb_hit or not shell_fp_clean or not shell_alias_hit or not shell_alias_fp_clean or not unbounded_new_hit or not unbounded_fp_clean or not blank_long_hit or not blank_long_safe or not blank_nested_hit or not blank_nested_safe or not blank_url_hit or not blank_url_safe or not blank_arg_hit or not blank_2316_hit or not trust_all_hit or not trust_java_hit or not trust_java_safe or not trust_safe_clean or not router_hit or not router_safe_clean or not senslog_hit or not senslog_1983_hit or not senslog_1997_hit or not senslog_2024_hit or not senslog_2045_hit or not senslog_2095_hit or not backtick_2191_sens_hit or not backtick_2191_shell_hit or not webview_file_hit or not extpath_hit or not maint_hit or not sql_query_hit or not sql_2215_kt_hit or not sql_2223_kt_hit or not sql_2215_py_hit or not shell_pb_wrap_hit or not shell_pb_var_hit or not shell_pb_var_java_hit or not shell_pb_2122_hit or not shell_pb_2151_hit or not shell_pb_2154_hit or not shell_pb_2164_hit or not shell_pb_2189_hit or not shell_pb_2190_hit or not shell_2214_hit or not split_wrap_hit or not split_wrap_kt_hit or not split_2123_hit or not split_2123_kt_hit or not split_2146_hit or not split_2146_kt_hit or not split_2147_hit or not split_2147_kt_hit or not secret_2181_hit or not secret_2211_hit or not secret_2257_hit or not secret_2259_hit or not split_2212_hit or not split_2212_kt_hit or not split_2213_hit or not split_2213_kt_hit or not split_2182_hit or not split_2182_kt_hit or not split_2183_hit or not split_2183_kt_hit or not split_2219_hit or not split_2219_kt_hit or not split_2220_hit or not split_2220_kt_hit or not xss_2270_hit or not xss_2271_hit or not trust_2272_hit or not shell_2273_hit or not shell_2654_hit or not shell_2718_hit or not header_2658_hit or not read_2659_hit or not supp_2274_hit or not skipped_2275_hit or not excerpt_2276_hit or not excerpt_2653_hit or not excerpt_2719_hit or not excerpt_2790_hit or not excerpt_2851_hit or not excerpt_2923_hit or not excerpt_2943_hit or not excerpt_3017_hit or not excerpt_3018_hit or not sql_2277_hit or not split_2317_hit or not xml_2318_hit or not fp_2319_hit or not nested_2320_hit or not alias_2321_hit:
        print(json.dumps(findings, indent=2))
        print(f"SELF TEST GAGAL: missing={sorted(missing)}, suppressed={suppressed}, str_leak={len(str_leak)}, prose_suppressed={prose_suppressed}, leak_next_line={leak_next_line}, multi_leak={multi_leak}, multi_sql={multi_sql}, fp_hit={fp_hit}, nested_log={nested_log}, nested_sql={nested_sql}, nested_path={nested_path}, nested2_log={nested2_log}, nested2_path={nested2_path}, strparen_fp={strparen_fp}, strparen_leak={strparen_leak}, strparen_semi={strparen_semi}, comment_leak={comment_leak}, nested3_log={nested3_log}, nested5_log={nested5_log}, tplcomment_leak={tplcomment_leak}, multi_js={multi_js}, multi_xss={multi_xss}, unscanned_hit={unscanned_hit}, big_unscanned_hit={big_unscanned_hit}, big_not_scanned={big_not_scanned}, extra_rules_hit={extra_rules_hit}, secret_new_hit={secret_new_hit}, secret_fp_clean={secret_fp_clean}, secret_1985_hit={secret_1985_hit}, env_hit={env_hit}, noext_hit={noext_hit}, catch_komentar={catch_komentar}, catch_multibaris={catch_multibaris}, catch_berisi_fp={catch_berisi_fp}, kotlin_js_prop={kotlin_js_prop}, wrapped_js={wrapped_js}, xss_server_hit={xss_server_hit}, xss_server2_hit={xss_server2_hit}, xss_entity_hit={xss_entity_hit}, xss_template_hit={xss_template_hit}, xss_server3_hit={xss_server3_hit}, xss_1979_hit={xss_1979_hit}, xss_1979_dyn_hit={xss_1979_dyn_hit}, xss_2092_hit={xss_2092_hit}, xss_2093_hit={xss_2093_hit}, xss_2119_hit={xss_2119_hit}, xss_2148_hit={xss_2148_hit}, xss_2149_hit={xss_2149_hit}, xss_2184_hit={xss_2184_hit}, xss_2185_hit={xss_2185_hit}, xss_2216_hit={xss_2216_hit}, xss_2221_hit={xss_2221_hit}, dyn_2150_hit={dyn_2150_hit}, dyn_2186_hit={dyn_2186_hit}, dyn_2217_hit={dyn_2217_hit}, dyn_2222_hit={dyn_2222_hit}, dyn_2244_hit={dyn_2244_hit}, dyn_2244_html_hit={dyn_2244_html_hit}, xss_safe_clean={xss_safe_clean}, supp_js_next={len(supp_js_next)}, supp_extra={supp_extra_count}/{supp_extra_env}/{supp_extra_hook}/{supp_extra_py}, supp_leak_wrong={len(supp_leak_wrong)}, supp_total={len(SUPPRESSED)}, shell_os_hit={shell_os_hit}, shell_falsy_clean={shell_falsy_clean}, shell_pb_hit={shell_pb_hit}, shell_fp_clean={shell_fp_clean}, shell_alias_hit={shell_alias_hit}, shell_alias_fp_clean={shell_alias_fp_clean}, unbounded_new_hit={unbounded_new_hit}, unbounded_fp_clean={unbounded_fp_clean}, blank_long_hit={blank_long_hit}, blank_long_safe={blank_long_safe}, blank_nested_hit={blank_nested_hit}, blank_nested_safe={blank_nested_safe}, blank_url_hit={blank_url_hit}, blank_url_safe={blank_url_safe}, blank_arg_hit={blank_arg_hit}, blank_2316_hit={blank_2316_hit}, trust_all_hit={trust_all_hit}, trust_java_hit={trust_java_hit}, trust_java_safe={trust_java_safe}, trust_safe_clean={trust_safe_clean}, router_hit={router_hit}, router_safe_clean={router_safe_clean}, senslog_hit={senslog_hit}, senslog_1983_hit={senslog_1983_hit}, senslog_1997_hit={senslog_1997_hit}, senslog_2024_hit={senslog_2024_hit}, senslog_2045_hit={senslog_2045_hit}, senslog_2095_hit={senslog_2095_hit}, backtick_2191_sens_hit={backtick_2191_sens_hit}, backtick_2191_shell_hit={backtick_2191_shell_hit}, webview_file_hit={webview_file_hit}, extpath_hit={extpath_hit}, maint_hit={maint_hit}, sql_query_hit={sql_query_hit}, sql_2215_kt_hit={sql_2215_kt_hit}, sql_2223_kt_hit={sql_2223_kt_hit}, sql_2215_py_hit={sql_2215_py_hit}, shell_pb_wrap_hit={shell_pb_wrap_hit}, shell_pb_var_hit={shell_pb_var_hit}, shell_pb_var_java_hit={shell_pb_var_java_hit}, shell_pb_2122_hit={shell_pb_2122_hit}, shell_pb_2151_hit={shell_pb_2151_hit}, shell_pb_2154_hit={shell_pb_2154_hit}, shell_pb_2164_hit={shell_pb_2164_hit}, shell_pb_2189_hit={shell_pb_2189_hit}, shell_pb_2190_hit={shell_pb_2190_hit}, shell_2214_hit={shell_2214_hit}, split_wrap_hit={split_wrap_hit}, split_wrap_kt_hit={split_wrap_kt_hit}, split_2123_hit={split_2123_hit}, split_2123_kt_hit={split_2123_kt_hit}, split_2146_hit={split_2146_hit}, split_2146_kt_hit={split_2146_kt_hit}, split_2147_hit={split_2147_hit}, split_2147_kt_hit={split_2147_kt_hit}, secret_2181_hit={secret_2181_hit}, secret_2211_hit={secret_2211_hit}, secret_2257_hit={secret_2257_hit}, secret_2259_hit={secret_2259_hit}, split_2212_hit={split_2212_hit}, split_2212_kt_hit={split_2212_kt_hit}, split_2213_hit={split_2213_hit}, split_2213_kt_hit={split_2213_kt_hit}, split_2182_hit={split_2182_hit}, split_2182_kt_hit={split_2182_kt_hit}, split_2183_hit={split_2183_hit}, split_2183_kt_hit={split_2183_kt_hit}, split_2219_hit={split_2219_hit}, split_2219_kt_hit={split_2219_kt_hit}, split_2220_hit={split_2220_hit}, split_2220_kt_hit={split_2220_kt_hit}, xss_2270_hit={xss_2270_hit}, xss_2271_hit={xss_2271_hit}, trust_2272_hit={trust_2272_hit}, shell_2273_hit={shell_2273_hit}, shell_2654_hit={shell_2654_hit}, shell_2718_hit={shell_2718_hit}, header_2658_hit={header_2658_hit}, read_2659_hit={read_2659_hit}, supp_2274_hit={supp_2274_hit}, skipped_2275_hit={skipped_2275_hit}, excerpt_2276_hit={excerpt_2276_hit}, excerpt_2653_hit={excerpt_2653_hit}, excerpt_2719_hit={excerpt_2719_hit}, excerpt_2790_hit={excerpt_2790_hit}, excerpt_2851_hit={excerpt_2851_hit}, excerpt_2923_hit={excerpt_2923_hit}, excerpt_2943_hit={excerpt_2943_hit}, sql_2277_hit={sql_2277_hit}, split_2317_hit={split_2317_hit}, xml_2318_hit={xml_2318_hit}, fp_2319_hit={fp_2319_hit}, nested_2320_hit={nested_2320_hit}, alias_2321_hit={alias_2321_hit}")
        return 1
    # Kontrak --json (issue #2098): stdout mode --json wajib JSON
    # murni yang lolos json.loads — baris status apa pun (mis. AUDIT
    # OK) yang bocor ke stdout merusaknya. Dijalankan sebagai proses
    # anak agar jalur main() yang sebenarnya yang diuji, bukan tiruan.
    json_probe = subprocess.run(
        [sys.executable, str(Path(__file__).resolve()), "--json"],
        capture_output=True, text=True, timeout=300,
    )
    try:
        json.loads(json_probe.stdout)
    except json.JSONDecodeError as exc:
        print(f"SELF TEST GAGAL: stdout --json bukan JSON valid ({exc}); "
              f"stderr={json_probe.stderr.strip()[:200]}", file=sys.stderr)
        return 1
    print(f"SELF TEST OK: {len(required)} aturan representatif terdeteksi, suppression aktif ({len(SUPPRESSED)} temuan ditekan tercatat).")
    return 0


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--json", action="store_true", help="output findings as JSON")
    parser.add_argument("--strict", action="store_true", help="warnings also fail")
    parser.add_argument("--self-test", action="store_true", help="test rule engine only")
    args = parser.parse_args()

    if args.self_test:
        return run_self_test()

    findings = scan_path(ROOT)
    errors = sum(item["severity"] == "error" for item in findings)
    warnings = sum(item["severity"] == "warning" for item in findings)

    if args.json:
        print(json.dumps({"findings": findings, "errors": errors, "warnings": warnings, "suppressed": SUPPRESSED, "suppression_count": len(SUPPRESSED)}, indent=2))
    else:
        print_report(findings)
        print_github_annotations(findings)

    if errors:
        print(f"AUDIT GAGAL: {errors} security/error finding harus diperbaiki.", file=sys.stderr)
        return 1
    if args.strict and warnings:
        print(f"AUDIT GAGAL (--strict): {warnings} warning harus ditinjau/diperbaiki.", file=sys.stderr)
        return 1
    # Status akhir selalu ke stderr (issue #2098): baris ini dulu
    # tercetak ke stdout sehingga menempel sesudah JSON dan merusak
    # kontrak "laporan machine-readable" --json (Extra data saat
    # json.loads). Konsisten dengan kedua baris AUDIT GAGAL di atas.
    print("AUDIT OK: tidak ada temuan ber-level error.", file=sys.stderr)
    return 0


if __name__ == "__main__":
    sys.exit(main())
