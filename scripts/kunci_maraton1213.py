#!/usr/bin/env python3
"""Port Python 1:1 atas fungsi-fungsi murni yang dikunci tes Maraton 12/13.

Latar (issue #2229): run Build APK Maraton 12 (#48565259185) dan Maraton 13
(#48621583676) keduanya 0 job -- `testDebugUnitTest` tak pernah berjalan --
sehingga tes-tes pengunci di bawah ini ada di repo tetapi belum pernah
dieksekusi satu kali pun. Build/test Android lokal dilarang AGENTS.md repo,
jadi pembuktian setara yang diizinkan repo adalah port ini: logika murni
yang sama, asersi yang sama dengan tes unitnya, dijalankan sebagai langkah
gerbang lokal (`check_repo.py`, Result "kunci Maraton 12/13").

Anti-drift (bukan salinan tangan yang bisa selip diam-diam):
- Plafon dibaca dari berkas Kotlin (`DownloadItemCodec.kt`,
  `QueueOrder.kt`), bukan ditulis angka mentah -- lalu dicocokkan dengan
  nilai yang diasumsikan tes unitnya (2048/8192/65536/512/256/200).
- Frasa `contains(...)` untuk `isDnsFailureMessage`/`isConnectError`
  diekstrak dari badan fungsi di `DownloadEngine.kt` -- port memakai
  frasa yang sama persis dengan kode, bukan hafalan.
- Jangkar tes: tiap tes pengunci yang diport wajib masih ada namanya di
  berkas tes Kotlin; bila tes dihapus/diubah nama, gerbang ini GAGAL
  (fail-closed), bukan hijau tanpa mengunci apa pun.

Yang TERPORT (murni, tanpa Context/jaringan):
- `isDnsFailureMessage`, `isConnectError` (ConnectErrorTest.kt)
- `checkAddLengthLimits` (AddAdmissionTest.kt:132, :154)
- admission decode + cap etag + buang mirror raksasa per-entri
  (DownloadItemCodecTest.kt:367, :388-401, :418)
- `cappedEtag` (EtagNormalizeTest.kt:40)
- `pruneHistory` (HistoryCapTest.kt:30-77, kelima tes)
- `resolveWithTimeout` (DnsResolveTimeoutTest.kt, keempat tes; lookup
  diinjeksi seperti parameter `lookup` di Kotlin -- tanpa jaringan)

Yang TIDAK terport dan tetap menunggu CI hijau pertama:
- `loopbackVerdict` (RedirectSafetyTest.kt:477) -- vonisnya butuh
  resolver sungguhan (localhost via /etc/hosts, nama 263 karakter yang
  tak ter-resolve); jangkar namanya dicek ada, tetapi vonisnya sendiri
  TIDAK dieksekusi di sini. Yang dieksekusi adalah kedua bahan vonis
  itu: predikat `isDnsFailureMessage` + primitif `resolveWithTimeout`.
- Eksekusi tes Kotlin itu sendiri (`testDebugUnitTest`) -- tetap
  menunggu run CI hijau pertama sesudah head 075dade3.

Uji mutasi (`--uji-mutasi`): empat mutasi satu-kondisi atas port ini
(loopback ikut divonis DNS; etag dipangkas bukan dibuang; riwayat
menyimpan yang terlama; plafon menolak nilai tepat) masing-masing WAJIB
menggagalkan >= 1 asersi -- bila satu mutasi lolos semua asersi, port
ini buta dan skrip keluar 1.
"""

import re
import socket
import sys
import threading
import time
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent

KODEK = ROOT / "app/src/main/java/com/tasirin/httpdownloadmanager/data/DownloadItemCodec.kt"
ANTRIAN = ROOT / "app/src/main/java/com/tasirin/httpdownloadmanager/download/QueueOrder.kt"
MESIN = ROOT / "app/src/main/java/com/tasirin/httpdownloadmanager/download/DownloadEngine.kt"

TES = ROOT / "app/src/test/java/com/tasirin/httpdownloadmanager/download"
TES_KODEK = ROOT / "app/src/test/java/com/tasirin/httpdownloadmanager/data/DownloadItemCodecTest.kt"

# Nilai plafon yang diasumsikan tes unitnya (AddAdmissionTest memakai
# aritmetika "https://example.com/" + "a".repeat(2029) = 2049 char, dst).
PLAFON_DIHARAPKAN = {
    "MAX_ADD_URL_CHARS": 2048,
    "MAX_ADD_HEADERS_CHARS": 8192,
    "MAX_ADD_POST_BODY_CHARS": 65536,
    "MAX_ADD_CHECKSUM_CHARS": 512,
    "MAX_ADD_AUTH_CHARS": 256,
    "MAX_ETAG_CHARS": 512,
    "MAX_HISTORY_ITEMS": 200,
    "MAX_ACTIVE_QUEUE_ITEMS": 200,
}

# Jangkar: (berkas tes, nama tes) yang wajib masih ada. Entri terakhir
# sengaja hanya jangkar -- vonisnya butuh resolver, lihat docstring.
JANGKAR = [
    (TES / "ConnectErrorTest.kt", "galat DNS sintetis 2170 - bukan connect error, tak boleh bakar mirror"),
    (TES / "ConnectErrorTest.kt", "isDnsFailureMessage - hanya pesan DNS sintetis 2170"),
    (TES / "AddAdmissionTest.kt", "nilai di atas plafon ditolak value too long"),
    (TES / "AddAdmissionTest.kt", "nilai tepat di plafon lolos"),
    (TES_KODEK, "decode - entri url header postBody raksasa dilewati, mirror raksasa dibuang (issue 2169)"),
    (TES_KODEK, "decode - etag raksasa dibuang, etag wajar dipertahankan"),
    (TES / "EtagNormalizeTest.kt", "cappedEtag - nilai wajar lolos, raksasa dibuang bukan dipangkas (issue 2203)"),
    (TES / "HistoryCapTest.kt", "plafon riwayat 200 sejajar cap antrean aktif"),
    (TES / "HistoryCapTest.kt", "riwayat di bawah plafon dibiarkan utuh"),
    (TES / "HistoryCapTest.kt", "riwayat di atas plafon hanya yang terbaru dipertahankan, urutan dijaga"),
    (TES / "HistoryCapTest.kt", "item aktif dan termonitor tak pernah dipangkas dan tak dihitung"),
    (TES / "HistoryCapTest.kt", "finishedAt nol jatuh ke addedAt"),
    (TES / "DnsResolveTimeoutTest.kt", "lookup cepat mengembalikan alamat"),
    (TES / "DnsResolveTimeoutTest.kt", "lookup menggantung kembali null sesudah timeout, bukan menunggu lookup"),
    (TES / "DnsResolveTimeoutTest.kt", "lookup gagal mengembalikan null"),
    (TES / "DnsResolveTimeoutTest.kt", "timeout nol atau negatif tak menunggu selamanya"),
    (TES / "RedirectSafetyTest.kt", "loopbackVerdict - dns gagal dibedakan dari loopback (issue 2201)"),
]


def _baca(path):
    try:
        return path.read_text(encoding="utf-8")
    except (OSError, UnicodeDecodeError) as exc:
        raise SystemExit(f"GAGAL: {path} tak terbaca: {exc}")


def _plafon_dari_kotlin():
    """Plafon dibaca dari berkas Kotlin, bukan angka hafalan."""
    plafon = {}
    for path in (KODEK, ANTRIAN):
        isi = _baca(path)
        for nama, angka in re.findall(r"const val (MAX_\w+) = ([\d_]+)", isi):
            plafon[nama] = int(angka.replace("_", ""))
    hilang = [k for k in PLAFON_DIHARAPKAN if k not in plafon]
    if hilang:
        raise SystemExit(f"GAGAL: plafon tak ditemukan di Kotlin: {', '.join(hilang)}")
    return plafon


def _frasa_contains(nama_fungsi):
    """Frasa `contains("...", ignoreCase = true)` dari badan fungsi Kotlin."""
    isi = _baca(MESIN)
    awal = isi.find(f"internal fun {nama_fungsi}(")
    if awal < 0:
        raise SystemExit(f"GAGAL: {nama_fungsi} tak ditemukan di DownloadEngine.kt")
    akhir = isi.find("\n}\n", awal)
    badan = isi[awal:akhir if akhir > 0 else len(isi)]
    # Spasi fleksibel (issue #2330): contains( "x", ignoreCase=true)
    # dulu hilang diam-diam dari ekstraksi.
    frasa = re.findall(
        r'contains\(\s*"([^"]+)"\s*,\s*ignoreCase\s*=\s*true\s*\)', badan)
    # Semua contains literal di badan wajib terekstrak: yang tak
    # berbentuk ignoreCase=true adalah drift yang tak terport.
    semua = re.findall(r'contains\(\s*"([^"]+)"', badan)
    if len(semua) != len(frasa):
        raise SystemExit(
            f"GAGAL: {nama_fungsi} memuat contains literal tak "
            f"terekstrak ({len(semua)} total, {len(frasa)} ignoreCase)")
    if not frasa:
        raise SystemExit(f"GAGAL: tak ada frasa contains() di {nama_fungsi}")
    return frasa


class Port:
    """Port 1:1 fungsi-fungsi murni; plafon + frasa dari berkas Kotlin."""

    def __init__(self, plafon, frasa_dns, frasa_connect):
        self.p = plafon
        self.frasa_dns = frasa_dns
        self.frasa_connect = frasa_connect

    # DownloadEngine.kt:7361 isConnectError -- isNullOrEmpty() lalu
    # tujuh contains() (frasa dibaca dari Kotlin, bukan disalin tangan).
    def is_connect_error(self, pesan):
        if not pesan:
            return False
        kecil = pesan.lower()
        return any(f.lower() in kecil for f in self.frasa_connect)

    # DownloadEngine.kt:7382 isDnsFailureMessage -- isNullOrBlank()
    # lalu dua contains() (frasa dibaca dari Kotlin).
    def is_dns_failure_message(self, pesan):
        if pesan is None or not pesan.strip():
            return False
        kecil = pesan.lower()
        return any(f.lower() in kecil for f in self.frasa_dns)

    # DownloadEngine.kt:6784 cappedEtag -- di atas plafon dibuang (None),
    # bukan dipangkas.
    def capped_etag(self, mentah):
        if mentah is None:
            return None
        return mentah if len(mentah) <= self.p["MAX_ETAG_CHARS"] else None

    # QueueOrder.kt:116 checkAddLengthLimits -- di atas plafon ditolak.
    def check_add_length_limits(self, url, headers="", post_body="",
                                checksum="", username="", password=""):
        if (len(url) > self.p["MAX_ADD_URL_CHARS"]
                or len(headers) > self.p["MAX_ADD_HEADERS_CHARS"]
                or len(post_body) > self.p["MAX_ADD_POST_BODY_CHARS"]
                or len(checksum) > self.p["MAX_ADD_CHECKSUM_CHARS"]
                or len(username) > self.p["MAX_ADD_AUTH_CHARS"]
                or len(password) > self.p["MAX_ADD_AUTH_CHARS"]):
            return "VALUE_TOO_LONG"
        return None

    # DownloadItemCodec.kt:233-239 admission decode -- entri raksasa
    # dilewati utuh (bukan dipangkas); etag dicap via cappedEtag.
    def decode_masuk(self, url, headers="", post_body="", checksum=""):
        if len(url) > self.p["MAX_ADD_URL_CHARS"]:
            return False
        return not (
            len(headers) > self.p["MAX_ADD_HEADERS_CHARS"]
            or len(post_body) > self.p["MAX_ADD_POST_BODY_CHARS"]
            or len(checksum) > self.p["MAX_ADD_CHECKSUM_CHARS"]
        )

    # DownloadItemCodec.kt:329 parseStringList -- entri mirror di atas
    # plafon URL dibuang per-entri, itemnya tetap terbaca.
    def parse_string_list(self, entri):
        return [e for e in entri if e and len(e) <= self.p["MAX_ADD_URL_CHARS"]]

    # QueueOrder.kt:56 pruneHistory -- aktif + termonitor dipertahankan
    # dan tak dihitung; sisanya hanya yang terbaru (finishedAt, jatuh
    # ke addedAt bila 0); urutan daftar asal dipertahankan.
    def prune_history(self, items, max_history=None):
        if max_history is None:
            max_history = self.p["MAX_HISTORY_ITEMS"]
        aktif = {"PENDING", "DOWNLOADING", "PAUSED"}
        riwayat = [it for it in items
                   if it["state"] not in aktif and not it["monitor"]]
        if len(riwayat) <= max_history:
            return list(items)
        kunci = lambda it: it["finishedAt"] if it["finishedAt"] > 0 else it["addedAt"]
        # Indeks, bukan id (issue #2330): id duplikat membuat item
        # lama ikut tersimpan karena id-nya sama dengan yang baru.
        berindeks = [(i, it) for i, it in enumerate(items)
                     if it["state"] not in aktif and not it["monitor"]]
        simpan = {i for i, _ in sorted(
            berindeks, key=lambda pasangan: kunci(pasangan[1]),
            reverse=True)[:max_history]}
        return [it for i, it in enumerate(items)
                if it["state"] in aktif or it["monitor"] or i in simpan]

    # DownloadEngine.kt:7945 resolveWithTimeout -- thread daemon +
    # join(timeout dijepit >= 1 ms); pekerja masih hidup / gagal = None.
    def resolve_with_timeout(self, host, timeout_ms=10000, lookup=None):
        if lookup is None:
            lookup = lambda h: [a[4][0] for a in socket.getaddrinfo(h, None)]
        hasil, gagal = [], []

        def kerja():
            try:
                hasil.append(lookup(host))
            except BaseException as exc:  # runCatching Kotlin = Throwable
                gagal.append(exc)

        pekerja = threading.Thread(target=kerja, name="dns-resolve", daemon=True)
        pekerja.start()
        pekerja.join(max(timeout_ms, 1) / 1000.0)
        if pekerja.is_alive():
            return None
        if gagal:
            return None
        return hasil[0] if hasil else None


class Suite:
    """Asersi yang sama dengan tes unitnya; tiap gagal melempar."""

    def __init__(self, port):
        self.port = port
        self.lolos = 0

    def periksa(self, kondisi, nama):
        if not kondisi:
            raise AssertionError(nama)
        self.lolos += 1

    def sama(self, dapat, harap, nama):
        self.periksa(dapat == harap, f"{nama}: dapat {dapat!r}, harap {harap!r}")

    def jalankan(self):
        p = self.port
        # ConnectErrorTest.kt -- seluruh berkas (fungsi murni yang sama).
        self.sama(p.is_connect_error("failed to connect to /1.2.3.4 (port 443)"), True, "connect: failed to connect")
        self.sama(p.is_connect_error('Unable to resolve host "example.com": No address associated with hostname'), True, "connect: unable to resolve host")
        self.sama(p.is_connect_error("java.net.UnknownHostException: example.com"), True, "connect: UnknownHostException")
        self.sama(p.is_connect_error("connect timed out"), True, "connect: connect timed out")
        self.sama(p.is_connect_error("Connection timed out"), True, "connect: connection timed out")
        self.sama(p.is_connect_error("Connection refused"), True, "connect: connection refused")
        self.sama(p.is_connect_error("Network is unreachable"), True, "connect: network is unreachable")
        self.sama(p.is_connect_error("timeout"), False, "connect: timeout telanjang bukan connect")
        self.sama(p.is_connect_error("SocketTimeoutException: timeout"), False, "connect: socket timeout")
        self.sama(p.is_connect_error("Read timed out"), False, "connect: read timed out")
        self.sama(p.is_connect_error("java.net.SocketTimeoutException: Read timed out"), False, "connect: read timed out (kelas)")
        self.sama(p.is_connect_error("connection reset"), False, "connect: connection reset")
        self.sama(p.is_connect_error("broken pipe"), False, "connect: broken pipe")
        self.sama(p.is_connect_error("Size mismatch: expected 500000000, got 499000000"), False, "connect: size mismatch")
        self.sama(p.is_connect_error("Playlist fetch timed out"), False, "connect: playlist fetch timed out")
        self.sama(p.is_connect_error("speed too low"), False, "connect: speed too low")
        self.sama(p.is_connect_error(None), False, "connect: null")
        self.sama(p.is_connect_error(""), False, "connect: kosong")
        # ConnectErrorTest.kt:46 -- galat DNS sintetis 2170 bukan connect.
        self.sama(p.is_connect_error("DNS failed for host \u2014 refusing to connect"), False, "2201: DNS failed bukan connect")
        self.sama(p.is_connect_error("DNS returned no address \u2014 refusing to connect"), False, "2201: DNS no address bukan connect")
        self.sama(p.is_connect_error("Host resolves to loopback \u2014 refusing to connect"), False, "2201: loopback bukan connect")
        # ConnectErrorTest.kt:58 -- isDnsFailureMessage, hanya sintetis 2170.
        self.sama(p.is_dns_failure_message("DNS failed for host \u2014 refusing to connect"), True, "2201: DNS failed dikenali")
        self.sama(p.is_dns_failure_message("DNS returned no address \u2014 refusing to connect"), True, "2201: DNS no address dikenali")
        self.sama(p.is_dns_failure_message("Host resolves to loopback \u2014 refusing to connect"), False, "2201: loopback bukan DNS")
        self.sama(p.is_dns_failure_message("Host resolves to loopback or link-local address \u2014 refusing to connect"), False, "2201: loopback/link-local bukan DNS")
        self.sama(p.is_dns_failure_message('Unable to resolve host "example.com"'), False, "2201: UnknownHost lawas bukan sintetis")
        self.sama(p.is_dns_failure_message(None), False, "2201: DNS null")
        self.sama(p.is_dns_failure_message(""), False, "2201: DNS kosong")
        # AddAdmissionTest.kt:132 -- di atas plafon ditolak.
        url = "https://example.com/"
        self.sama(p.check_add_length_limits(url + "a" * 2029), "VALUE_TOO_LONG", "2169/2202: URL 2049 ditolak")
        self.sama(p.check_add_length_limits(url, headers="x" * 8193), "VALUE_TOO_LONG", "2169/2202: header 8193 ditolak")
        self.sama(p.check_add_length_limits(url, post_body="x" * 65537), "VALUE_TOO_LONG", "2169/2202: postBody 65537 ditolak")
        self.sama(p.check_add_length_limits(url, checksum="x" * 513), "VALUE_TOO_LONG", "2202: checksum 513 ditolak")
        self.sama(p.check_add_length_limits(url, username="x" * 257), "VALUE_TOO_LONG", "2235: username 257 ditolak")
        self.sama(p.check_add_length_limits(url, password="x" * 257), "VALUE_TOO_LONG", "2235: password 257 ditolak")
        # AddAdmissionTest.kt:154 -- tepat di plafon lolos.
        self.sama(p.check_add_length_limits(url + "a" * 2028), None, "2169/2202: URL 2048 lolos")
        self.sama(p.check_add_length_limits(url, headers="x" * 8192), None, "2169/2202: header 8192 lolos")
        self.sama(p.check_add_length_limits(url, post_body="x" * 65536), None, "2169/2202: postBody 65536 lolos")
        self.sama(p.check_add_length_limits(url, checksum="x" * 512), None, "2202: checksum 512 lolos")
        # DownloadItemCodecTest.kt:367 (#2169) + :388-401 (#2202) -- decode.
        panjang_url = url + "a" * 2029
        self.sama(p.decode_masuk(panjang_url), False, "2169: decode URL 2049 dilewati")
        self.sama(p.decode_masuk(url, post_body="x" * 65537), False, "2169: decode postBody raksasa dilewati")
        self.sama(p.decode_masuk(url, headers="x" * 8193), False, "2169: decode header raksasa dilewati")
        self.sama(p.decode_masuk(url, checksum="x" * 513), False, "2202: decode checksum 513 dilewati")
        self.sama(p.decode_masuk(url, checksum="x" * 512), True, "2202: decode checksum 512 terbaca")
        self.sama(p.parse_string_list([panjang_url, "https://mirror.ok/x"]),
                  ["https://mirror.ok/x"], "2169: mirror raksasa dibuang per-entri")
        self.sama(p.decode_masuk(url + "a" * 2028), True, "2169: decode URL tepat 2048 terbaca")
        # DownloadItemCodecTest.kt:418 (#2203) -- etag decode.
        self.sama(p.capped_etag("x" * 513), None, "2203: decode etag 513 dibuang")
        self.sama(p.capped_etag('"wajar"'), '"wajar"', "2203: decode etag wajar dipertahankan")
        # EtagNormalizeTest.kt:40 -- cappedEtag.
        self.sama(p.capped_etag('"abc"'), '"abc"', "2203: cappedEtag wajar")
        self.sama(p.capped_etag('W/"abc"'), 'W/"abc"', "2203: cappedEtag weak")
        self.sama(p.capped_etag(None), None, "2203: cappedEtag null")
        self.sama(p.capped_etag(""), "", "2203: cappedEtag kosong")
        self.sama(len(p.capped_etag("x" * 512) or ""), 512, "2203: cappedEtag tepat 512")
        self.sama(p.capped_etag("x" * 513), None, "2203: cappedEtag 513 dibuang")
        # HistoryCapTest.kt:30-77 -- kelima tes.
        self.sama(p.p["MAX_HISTORY_ITEMS"], 200, "2204: plafon riwayat 200")
        self.sama(p.p["MAX_HISTORY_ITEMS"], p.p["MAX_ACTIVE_QUEUE_ITEMS"], "2204: plafon sejajar cap aktif")
        item = lambda i, s, tambah=1000, selesai=0, pantau=False: {
            "id": i, "state": s, "addedAt": tambah, "finishedAt": selesai, "monitor": pantau}
        bawah = [item("a", "COMPLETED", selesai=10),
                 item("b", "PENDING"),
                 item("c", "FAILED", tambah=20)]
        self.sama([i["id"] for i in p.prune_history(bawah, max_history=3)],
                  ["a", "b", "c"], "2204: di bawah plafon utuh")
        atas = [item("tua1", "COMPLETED", selesai=10),
                item("tua2", "FAILED", tambah=20),
                item("baru1", "COMPLETED", selesai=30),
                item("baru2", "CANCELLED", tambah=40),
                item("aktif", "DOWNLOADING")]
        self.sama([i["id"] for i in p.prune_history(atas, max_history=2)],
                  ["baru1", "baru2", "aktif"], "2204: hanya terbaru dipertahankan, urutan dijaga")
        pantau = [item("m1", "COMPLETED", selesai=5, pantau=True),
                  item("m2", "COMPLETED", selesai=6, pantau=True),
                  item("tua", "COMPLETED", selesai=10),
                  item("baru", "COMPLETED", selesai=30),
                  item("aktif", "PAUSED")]
        self.sama([i["id"] for i in p.prune_history(pantau, max_history=1)],
                  ["m1", "m2", "baru", "aktif"], "2204: aktif/termonitor kebal, tak dihitung")
        jatuh = [item("gagal-lama", "FAILED", tambah=10),
                 item("gagal-baru", "FAILED", tambah=50),
                 item("selesai", "COMPLETED", selesai=30)]
        self.sama([i["id"] for i in p.prune_history(jatuh, max_history=2)],
                  ["gagal-baru", "selesai"], "2204: finishedAt nol jatuh ke addedAt")
        # DnsResolveTimeoutTest.kt (#2170) -- keempat tes, lookup diinjeksi.
        self.periksa(
            (lambda a: a is not None and len(a) > 0)(
                p.resolve_with_timeout("localhost", timeout_ms=5000,
                                       lookup=lambda h: ["127.0.0.1"])),
            "2170: lookup cepat mengembalikan alamat")
        mulai = time.monotonic()
        self.sama(p.resolve_with_timeout(
            "example.com", timeout_ms=100,
            lookup=lambda h: (time.sleep(10), ["127.0.0.1"])[1]),
            None, "2170: lookup menggantung kembali null")
        self.periksa(time.monotonic() - mulai < 5, "2170: lookup menggantung kembali ~100ms")
        self.sama(p.resolve_with_timeout(
            "example.com", timeout_ms=5000,
            lookup=lambda h: (_ for _ in ()).throw(OSError("boom"))),
            None, "2170: lookup gagal mengembalikan null")
        mulai = time.monotonic()
        self.sama(p.resolve_with_timeout(
            "example.com", timeout_ms=0,
            lookup=lambda h: (time.sleep(10), ["127.0.0.1"])[1]),
            None, "2170: timeout 0 kembali null, bukan menunggu selamanya")
        self.periksa(time.monotonic() - mulai < 5, "2170: timeout 0 kembali segera")
        return self.lolos


def _kupas_komentar_kotlin(isi):
    """Buang komentar // dan /* */ di luar string (issue #2330)."""
    hasil, i, n = [], 0, len(isi)
    while i < n:
        if isi.startswith("//", i):
            akhir = isi.find("\n", i)
            i = n if akhir < 0 else akhir
        elif isi.startswith("/*", i):
            akhir = isi.find("*/", i + 2)
            i = n if akhir < 0 else akhir + 2
        elif isi[i] in "\"`":
            kutip = isi[i]
            j = i + 1
            while j < n:
                if isi[j] == "\\" and kutip != "`":
                    j += 2
                    continue
                if isi[j] == kutip:
                    break
                j += 1
            hasil.append(isi[i:j + 1])
            i = j + 1
        else:
            hasil.append(isi[i])
            i += 1
    return "".join(hasil)


def _cek_jangkar():
    """Tiap tes pengunci wajib masih berupa deklarasi tes berasersi.

    Nama yang hanya tinggal di komentar, atau badan tes yang
    dikosongkan, tak mengunci apa pun (issue #2330)."""
    hilang = []
    cache = {}
    for path, nama in JANGKAR:
        if path not in cache:
            try:
                cache[path] = _kupas_komentar_kotlin(
                    path.read_text(encoding="utf-8"))
            except (OSError, UnicodeDecodeError):
                cache[path] = None
        isi = cache[path]
        if isi is None:
            hilang.append(f"{path.name}: berkas hilang/tak terbaca")
            continue
        # Nama jangkar boleh awalan nama tes penuh (mis. tanpa
        # sufiks "(issue NNNN)").
        cocok = re.search(
            r"fun\s+`" + re.escape(nama) + r"[^`]*`\s*\([^)]*\)\s*\{", isi)
        if not cocok:
            hilang.append(f"{path.name}: tes {nama!r} hilang/diubah nama")
            continue
        # Badan sampai kurung tutup seimbang berikutnya wajib
        # memuat asersi/pemeriksaan.
        dalam, j = 1, cocok.end()
        while j < len(isi) and dalam:
            if isi[j] == "{":
                dalam += 1
            elif isi[j] == "}":
                dalam -= 1
            j += 1
        badan = isi[cocok.end():j]
        if not re.search(r"assert|check\(|require\(|fail\(", badan):
            hilang.append(f"{path.name}: tes {nama!r} badannya kosong/tanpa asersi")
    return hilang


def _cek_plafon(plafon):
    return [f"{k}: Kotlin {plafon[k]}, tes mengasumsikan {v}"
            for k, v in PLAFON_DIHARAPKAN.items() if plafon[k] != v]


def _mutasi(port):
    """Empat mutasi satu-kondisi; tiap mutasi wajib tertangkap suite."""
    mutan = []

    class MutanDns(Port):
        def is_dns_failure_message(self, pesan):
            if pesan is None or not pesan.strip():
                return False
            kecil = pesan.lower()
            return any(f.lower() in kecil
                       for f in self.frasa_dns + ["resolves to loopback"])

    mutan.append(("loopback ikut divonis DNS", MutanDns(port.p, port.frasa_dns, port.frasa_connect)))

    class MutanEtag(Port):
        def capped_etag(self, mentah):
            if mentah is None:
                return None
            return mentah[:self.p["MAX_ETAG_CHARS"]]  # dipangkas, bukan dibuang

    mutan.append(("etag dipangkas bukan dibuang", MutanEtag(port.p, port.frasa_dns, port.frasa_connect)))

    class MutanRiwayat(Port):
        def prune_history(self, items, max_history=None):
            if max_history is None:
                max_history = self.p["MAX_HISTORY_ITEMS"]
            aktif = {"PENDING", "DOWNLOADING", "PAUSED"}
            riwayat = [it for it in items
                       if it["state"] not in aktif and not it["monitor"]]
            if len(riwayat) <= max_history:
                return list(items)
            kunci = lambda it: it["finishedAt"] if it["finishedAt"] > 0 else it["addedAt"]
            simpan = {it["id"] for it in sorted(riwayat, key=kunci)[:max_history]}  # terlama, bukan terbaru
            return [it for it in items
                    if it["state"] in aktif or it["monitor"] or it["id"] in simpan]

    mutan.append(("riwayat menyimpan yang terlama", MutanRiwayat(port.p, port.frasa_dns, port.frasa_connect)))

    class MutanPlafon(Port):
        def check_add_length_limits(self, url, headers="", post_body="",
                                    checksum="", username="", password=""):
            if (len(url) >= self.p["MAX_ADD_URL_CHARS"]
                    or len(headers) >= self.p["MAX_ADD_HEADERS_CHARS"]
                    or len(post_body) >= self.p["MAX_ADD_POST_BODY_CHARS"]
                    or len(checksum) >= self.p["MAX_ADD_CHECKSUM_CHARS"]
                    or len(username) >= self.p["MAX_ADD_AUTH_CHARS"]
                    or len(password) >= self.p["MAX_ADD_AUTH_CHARS"]):
                return "VALUE_TOO_LONG"
            return None

    mutan.append(("tepat plafon ikut ditolak", MutanPlafon(port.p, port.frasa_dns, port.frasa_connect)))
    return mutan


def main(argv):
    # Argumen ketat (issue #2330): salah ketik --uji-mutas dulu
    # diterima diam-diam. Uji mutasi kini bagian lari baku agar
    # gerbang check_repo benar-benar menjalankannya.
    asing = [a for a in argv if a != "--uji-mutasi"]
    if asing:
        print("GAGAL: argumen tak dikenal: " + " ".join(asing))
        return 1
    uji_mutasi = True
    plafon = _plafon_dari_kotlin()
    masalah = _cek_plafon(plafon)
    if masalah:
        print("GAGAL: plafon Kotlin tak cocok dengan asumsi tes: " + "; ".join(masalah))
        return 1
    hilang = _cek_jangkar()
    if hilang:
        print("GAGAL: jangkar tes pengunci hilang: " + "; ".join(hilang))
        return 1
    port = Port(plafon, _frasa_contains("isDnsFailureMessage"),
                _frasa_contains("isConnectError"))
    try:
        total = Suite(port).jalankan()
    except AssertionError as exc:
        print(f"GAGAL: asersi port tidak lolos: {exc}")
        return 1
    print(f"kunci Maraton 12/13: {total} asersi lolos "
          f"(jangkar {len(JANGKAR)}/{len(JANGKAR)} tes pengunci masih ada; "
          f"loopbackVerdict hanya jangkar -- vonisnya butuh resolver, menunggu CI hijau pertama)")
    if uji_mutasi:
        tertangkap = 0
        for nama, mutan in _mutasi(port):
            try:
                Suite(mutan).jalankan()
                print(f"GAGAL: mutasi tak tertangkap: {nama}")
                return 1
            except AssertionError:
                tertangkap += 1
                print(f"mutasi tertangkap: {nama}")
        print(f"uji mutasi: {tertangkap}/{len(_mutasi(port))} mutasi tertangkap")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
