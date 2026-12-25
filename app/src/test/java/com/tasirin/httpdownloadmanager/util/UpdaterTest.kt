package com.tasirin.httpdownloadmanager.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdaterTest {

    @Test
    fun `nama lawas dibaca dari kode di nama file`() {
        assertEquals(
            101191,
            Updater.codeFromRelease(
                "v1.0.1191",
                "tasirin-download-manager-v1.0.1191-101191.apk"
            )
        )
    }

    @Test
    fun `nama pendek dibaca dari tag rilis`() {
        assertEquals(
            101191,
            Updater.codeFromRelease("v1.0.1191", "tasirin-download-manager-v1.0.1191.apk")
        )
    }

    @Test
    fun `tag skema rollover dibaca sebagai minor kali 1000 tambah patch`() {
        // Keputusan owner 2026-10-28: v1.0.999 lanjut v1.1.0, bukan
        // v1.0.1000+. Nomor lari minor*1000+patch menjaga kode tetap
        // 100000+lari sehingga urutan rilis lama dan baru menyatu.
        assertEquals(
            101545,
            Updater.codeFromRelease("v1.1.545", "tasirin-download-manager-v1.1.545.apk")
        )
        assertEquals(
            101000,
            Updater.codeFromRelease("v1.1.0", "tasirin-download-manager-v1.1.0.apk")
        )
        // Tag lama ber-patch >999 (terbit sebelum skema rollover)
        // terpetakan ke kode yang sama dengan tag barunya.
        assertEquals(
            101545,
            Updater.codeFromRelease("v1.0.1545", "tasirin-download-manager-v1.0.1545.apk")
        )
    }

    @Test
    fun `tag mayor di atas satu terbaca dan selalu di atas kode satu x`() {
        // Issue #889: regex lama mengunci mayor '1' sehingga rilis
        // v2.x ditolak total dan tak pernah ditawarkan. Mayor >= 2
        // kini dipetakan ke pita major*100jt+lari.
        assertEquals(
            200000000,
            Updater.codeFromRelease("v2.0.0", "tasirin-download-manager-v2.0.0.apk")
        )
        assertEquals(
            200001005,
            Updater.codeFromRelease("v2.1.5", "tasirin-download-manager-v2.1.5.apk")
        )
        // Pita mayor 2 di atas kode 1.x maksimum yang mungkin terbit
        // (minor 20000 + patch 20000000 -> lari 20000000 -> 20100000).
        assertEquals(
            20100000,
            Updater.codeFromRelease("v1.20000.0", "tasirin-download-manager-v1.20000.0.apk")
        )
    }

    @Test
    fun `tag mayor nol dan mayor raksasa ditolak`() {
        assertNull(
            Updater.codeFromRelease("v0.9.9", "tasirin-download-manager-v0.9.9.apk")
        )
        assertNull(
            Updater.codeFromRelease("v21.0.0", "tasirin-download-manager-v21.0.0.apk")
        )
    }

    @Test
    fun `tag tanpa awalan v tetap valid`() {
        assertEquals(
            100005,
            Updater.codeFromRelease("1.0.5", "tasirin-download-manager-v1.0.5.apk")
        )
    }

    @Test
    fun `nama lawas yang kodenya beda dari tag ditolak (issue 2596)`() {
        // Dulu kode di nama menang atas tag: asset salah unggah
        // ber-code besar mengalahkan APK resmi. Kini kode legacy
        // wajib persis kode turunan tag.
        assertNull(
            Updater.codeFromRelease(
                "v1.0.5",
                "tasirin-download-manager-v1.0.5-101191.apk"
            )
        )
        assertNull(
            Updater.codeFromRelease(
                "v1.0.5",
                "tasirin-download-manager-v1.0.9.apk"
            )
        )
    }

    @Test
    fun `nama apk generik dan asset asing ditolak (issue 2596)`() {
        // Ekspektasi dibuktikan port Python 1:1
        // (audit-dm-20261225-2/port_2596_updater_asset.py).
        assertNull(Updater.codeFromRelease("v1.0.1191", "aplikasi.apk"))
        assertNull(Updater.codeFromRelease("v1.0.9", "lain-2000000000.apk"))
        // Cache update terikat tag yang sama.
        assertTrue(Updater.isValidCachedUpdate(101191, "v1.0.1191"))
        assertFalse(Updater.isValidCachedUpdate(2000000000, "v1.0.9"))
        assertFalse(Updater.isValidCachedUpdate(101191, "rilis-apa-saja"))
    }

    @Test
    fun `kode lawas overflow ditolak bukan jatuh ke tag`() {
        assertNull(
            Updater.codeFromRelease(
                "v1.0.5",
                "tasirin-download-manager-v1.0.5-99999999999.apk"
            )
        )
    }

    @Test
    fun `rilis tanpa apk menghasilkan null`() {
        val r = org.json.JSONObject()
            .put("tag_name", "v1.0.9")
            .put("html_url", "https://example.com/r")
            .put("assets", org.json.JSONArray().put(org.json.JSONObject()
                .put("name", "mapping.txt").put("browser_download_url", "https://example.com/m")))
        org.junit.Assert.assertNull(Updater.bestFromRelease(r))
    }

    @Test
    fun `daftar rilis memilih kode tertinggi lintas rilis`() {
        fun rel(tag: String, code: Int) = org.json.JSONObject()
            .put("tag_name", tag).put(
                "html_url",
                "https://github.com/tasirin1/tasirin-download-manager/releases/tag/" + tag
            )
            .put("assets", org.json.JSONArray().put(org.json.JSONObject()
                .put("name", "tasirin-download-manager-" + tag + ".apk")
                .put(
                    "browser_download_url",
                    "https://github.com/tasirin1/tasirin-download-manager/releases/download/" +
                        tag + "/tasirin-download-manager-" + tag + ".apk"
                )
                .put("size", 1)))
        val arr = org.json.JSONArray().put(rel("v1.0.5", 100005)).put(rel("v1.0.9", 100009))
        org.junit.Assert.assertEquals(100009, Updater.bestFromReleasesList(arr)!!.versionCode)
        org.junit.Assert.assertNull(Updater.bestFromReleasesList(org.json.JSONArray()))
    }

    @Test
    fun `prerelease berkode lebih tinggi tidak pernah menang atas rilis stabil`() {
        fun rel(tag: String, pre: Boolean) = org.json.JSONObject()
            .put("tag_name", tag).put(
                "html_url",
                "https://github.com/tasirin1/tasirin-download-manager/releases/tag/" + tag
            )
            .put("prerelease", pre)
            .put("assets", org.json.JSONArray().put(org.json.JSONObject()
                .put("name", "tasirin-download-manager-" + tag + ".apk")
                .put(
                    "browser_download_url",
                    "https://github.com/tasirin1/tasirin-download-manager/releases/download/" +
                        tag + "/tasirin-download-manager-" + tag + ".apk"
                )
                .put("size", 1)))
        // Prerelease tunggal -> null (issue #637).
        assertNull(Updater.bestFromRelease(rel("v1.0.99", true)))
        // Campuran: yang stabil menang walau kodenya lebih rendah.
        val arr = org.json.JSONArray().put(rel("v1.0.99", true)).put(rel("v1.0.9", false))
        assertEquals(100009, Updater.bestFromReleasesList(arr)!!.versionCode)
    }

    @Test
    fun `url update asing ditolak, resmi diterima`() {
        // Issue #1685: html_url / browser_download_url dari badan
        // respons API tak boleh dipercaya buta — ACTION_VIEW membuka
        // pageUrl tanpa peringatan.
        val pageOk =
            "https://github.com/tasirin1/tasirin-download-manager/releases/tag/v1.0.9"
        val dlOk =
            "https://github.com/tasirin1/tasirin-download-manager/releases/download/v1.0.9/app.apk"
        assertEquals(true, Updater.isOfficialReleasePageUrl(pageOk))
        assertEquals(true, Updater.isOfficialReleaseDownloadUrl(dlOk))
        // Host lain / mirip / skema lain ditolak.
        assertEquals(
            false,
            Updater.isOfficialReleasePageUrl("https://example.com/tasirin1/tasirin-download-manager/releases/tag/v1.0.9")
        )
        assertEquals(
            false,
            Updater.isOfficialReleasePageUrl("https://github.com.evil.example/tasirin1/tasirin-download-manager/releases/tag/v1.0.9")
        )
        assertEquals(
            false,
            Updater.isOfficialReleasePageUrl("http://github.com/tasirin1/tasirin-download-manager/releases/tag/v1.0.9")
        )
        assertEquals(
            false,
            Updater.isOfficialReleaseDownloadUrl("https://evil.example/tasirin1/tasirin-download-manager/releases/download/v1.0.9/app.apk")
        )
        // Repo lain di host yang sama ditolak.
        assertEquals(
            false,
            Updater.isOfficialReleasePageUrl("https://github.com/tasirin1/lain/releases/tag/v1.0.9")
        )
        // Awalan "releases" tanpa garis miring penutup bukan halaman rilis.
        assertEquals(
            false,
            Updater.isOfficialReleasePageUrl("https://github.com/tasirin1/tasirin-download-manager/releases-malicious/v1.0.9")
        )
        assertEquals(false, Updater.isOfficialReleasePageUrl(""))
        assertEquals(false, Updater.isOfficialReleaseDownloadUrl("bukan-url"))
        // URL unduh bukan halaman rilis, dan sebaliknya: jalur unduh
        // lolos cek halaman (superset awalan) tetapi halaman tag tak
        // lolos cek unduh.
        assertEquals(true, Updater.isOfficialReleasePageUrl(dlOk))
        assertEquals(false, Updater.isOfficialReleaseDownloadUrl(pageOk))
    }

    @Test
    fun `segmen dot pada url rilis tak bisa keluar dari prefix repo`() {
        // Issue #1975: URL.getPath() mempertahankan ".." mentah,
        // jadi .../releases/download/../../../repo-lain/... lolos
        // startsWith prefix padahal browser menormalisasinya ke
        // repo lain. Skenario harfiah issue:
        assertEquals(
            false,
            Updater.isOfficialReleaseDownloadUrl(
                "https://github.com/tasirin1/tasirin-download-manager/releases/download/../../../tasirin1/evil/releases/download/v9.9.9/evil.apk"
            )
        )
        assertEquals(
            false,
            Updater.isOfficialReleasePageUrl(
                "https://github.com/tasirin1/tasirin-download-manager/releases/tag/v1.0.9/../../../tasirin1/evil/releases/tag/v9.9.9"
            )
        )
        // Bentuk terenkode "%2e%2e" dinormalisasi browser sama
        // seperti "..", jadi ikut ditolak.
        assertEquals(
            false,
            Updater.isOfficialReleaseDownloadUrl(
                "https://github.com/tasirin1/tasirin-download-manager/releases/download/%2e%2e/%2e%2e/%2e%2e/tasirin1/evil/releases/download/v9.9.9/evil.apk"
            )
        )
        // ".." yang tetap di dalam prefix dan "." tak mengubah vonis.
        assertEquals(
            true,
            Updater.isOfficialReleaseDownloadUrl(
                "https://github.com/tasirin1/tasirin-download-manager/releases/download/v1.0.9/../v1.0.9/app.apk"
            )
        )
        assertEquals(
            true,
            Updater.isOfficialReleasePageUrl(
                "https://github.com/tasirin1/tasirin-download-manager/releases/./tag/v1.0.9"
            )
        )
        // Halaman indeks releases/ (berakhir persis di prefix)
        // tetap lolos.
        assertEquals(
            true,
            Updater.isOfficialReleasePageUrl(
                "https://github.com/tasirin1/tasirin-download-manager/releases/"
            )
        )
    }

    @Test
    fun `pemisah terenkode persen pada url rilis ditolak (issue 2555)`() {
        assertEquals(
            false,
            Updater.isOfficialReleaseDownloadUrl(
                "https://github.com/tasirin1/tasirin-download-manager/releases/download/%2e%2e%2fpenyerang/evil.apk"
            )
        )
        assertEquals(
            false,
            Updater.isOfficialReleaseDownloadUrl(
                "https://github.com/tasirin1/tasirin-download-manager/releases/download/v1%2Fapp.apk"
            )
        )
        assertEquals(
            false,
            Updater.isOfficialReleasePageUrl(
                "https://github.com/tasirin1/tasirin-download-manager/releases/tag/v1%5c..%5cevil"
            )
        )
    }

    @Test
    fun `backslash tab userinfo dan port asing pada url rilis ditolak (issue 2469)`() {
        // Browser (WHATWG) memperlakukan backslash sebagai garis
        // miring dan membuang tab sebelum parsing, jadi bentuk ini
        // keluar dari prefix repo di browser walau lolos cek path
        // java.net.URL.
        assertEquals(
            false,
            Updater.isOfficialReleaseDownloadUrl(
                "https://github.com/tasirin1/tasirin-download-manager/releases/download/..\\..\\..\\..\\penyerang/repo/releases/download/v1/evil.apk"
            )
        )
        assertEquals(
            false,
            Updater.isOfficialReleaseDownloadUrl(
                "https://github.com/tasirin1/tasirin-download-manager/releases/download/\t../../evil.apk"
            )
        )
        assertEquals(
            false,
            Updater.isOfficialReleaseDownloadUrl(
                "https://x@github.com/tasirin1/tasirin-download-manager/releases/download/v1/app.apk"
            )
        )
        assertEquals(
            false,
            Updater.isOfficialReleaseDownloadUrl(
                "https://github.com:8443/tasirin1/tasirin-download-manager/releases/download/v1/app.apk"
            )
        )
        // Port standar eksplisit tetap bentuk resmi yang sah.
        assertEquals(
            true,
            Updater.isOfficialReleaseDownloadUrl(
                "https://github.com:443/tasirin1/tasirin-download-manager/releases/download/v1/app.apk"
            )
        )
    }

    @Test
    fun `rilis dengan url asing menghasilkan info tanpa halaman atau null`() {
        // Issue #1685: APK dari host asing dilewati (bukan dipilih),
        // halaman asing dikosongkan (bukan dibuka browser).
        fun rel(page: String, dl: String) = org.json.JSONObject()
            .put("tag_name", "v1.0.9").put("html_url", page)
            .put("assets", org.json.JSONArray().put(org.json.JSONObject()
                .put("name", "tasirin-download-manager-v1.0.9.apk")
                .put("browser_download_url", dl)
                .put("size", 1)))
        val dlOk =
            "https://github.com/tasirin1/tasirin-download-manager/releases/download/v1.0.9/app.apk"
        val pageOk =
            "https://github.com/tasirin1/tasirin-download-manager/releases/tag/v1.0.9"
        // APK asing -> tak ada update sama sekali.
        assertNull(Updater.bestFromRelease(rel(pageOk, "https://evil.example/app.apk")))
        // Halaman asing + APK resmi -> info ada, pageUrl kosong.
        val info = Updater.bestFromRelease(rel("https://evil.example/rilis", dlOk))
        assertEquals(100009, info!!.versionCode)
        assertEquals("", info.pageUrl)
        assertEquals(dlOk, info.apkUrl)
    }

    @Test
    fun `tag rusak dan nama tanpa kode menghasilkan null`() {
        assertNull(Updater.codeFromRelease("release-foo", "tasirin-download-manager-v1.0.1191.apk"))
        assertNull(Updater.codeFromRelease("release-foo", "mapping.txt"))
        assertNull(Updater.codeFromRelease("", ""))
    }

    @Test
    fun `deadline total cek update memutus drip api`() {
        // Ekspektasi port Python 1:1 port-2697.py (8 kasus OK).
        assertEquals(15_000, Updater.checkTimeoutMs(60_000))
        assertEquals(15_000, Updater.checkTimeoutMs(15_000))
        assertEquals(3_000, Updater.checkTimeoutMs(3_000))
        assertEquals(1, Updater.checkTimeoutMs(0))
        assertEquals(1, Updater.checkTimeoutMs(-5))
        assertFalse(Updater.isCheckDeadlineExceeded(59_999, 60_000))
        assertTrue(Updater.isCheckDeadlineExceeded(60_000, 60_000))
        assertTrue(Updater.isCheckDeadlineExceeded(90_000, 60_000))
    }
}
