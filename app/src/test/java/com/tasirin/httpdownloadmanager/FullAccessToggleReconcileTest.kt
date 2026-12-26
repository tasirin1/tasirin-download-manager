package com.tasirin.httpdownloadmanager

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Penjaga struktural rekonsiliasi saklar full-access (issue #1929).
 *
 * Latar: di API 30+ cabang OFF saklar hanya menulis pref
 * `setFsFullAccessEnabled(false)`, sementara semua admission memakai
 * izin sistem live — server tetap menyajikan /storage/emulated/0
 * utuh walau saklar tampil OFF. Arah sebaliknya juga bohong: izin
 * dicabut di Pengaturan sistem, saklar tetap tampil ON karena
 * renderChecks membaca pref mentah. Perbaikan: tampilan + pref
 * diselaraskan dengan izin live (pola baterai #523), dan mematikan
 * saklar di API 30+ menawarkan halaman izin sistem — saklar tak bisa
 * mencabut MANAGE_EXTERNAL_STORAGE secara programatik. Yang dijaga di
 * sini: renderChecks memakai nilai live + menulis pref mengikutinya,
 * ketukan saklar bercabang dari akses live, dan cabang OFF API 30+
 * membuka penawaran halaman izin sistem (bukan tulis pref buta).
 * Logika keputusannya sendiri diuji unit di PermissionsMediaTest.
 */
class FullAccessToggleReconcileTest {

    private fun source(rel: String): String {
        val found = SourceLocator.findSource(rel)
        assertTrue("$rel tidak ditemukan", found != null)
        return found!!.readText()
    }

    // Buang komentar blok (/** ... */) dan baris (// ...): KDoc di atas
    // renderChecks menyebut soal izin — itu bukan pemakaian kode.
    // (Definisi helper satu baris, pola DialogListItemTest: gerbang
    // verifikasi-path membaca perubahan baris definisi di berkas tes
    // sebagai "fungsi dihapus tapi masih dipanggil".)
    private fun stripComments(src: String): String {
        val noBlock = src.replace(Regex("/\\*.*?\\*/", RegexOption.DOT_MATCHES_ALL), "")
        return noBlock.lines().joinToString("\n") { line ->
            val idx = line.indexOf("//")
            if (idx >= 0) line.substring(0, idx) else line
        }
    }

    // Badan satu fungsi: dari tanda tangannya sampai "private " berikutnya
    // di indentasi yang sama (pola DialogListItemTest).
    private fun functionBody(src: String, signature: String): String {
        val start = src.indexOf(signature)
        assertTrue("fungsi $signature tidak ditemukan", start >= 0)
        val end = src.indexOf("\n    private ", start + signature.length)
        return if (end >= 0) src.substring(start, end) else src.substring(start)
    }

    private fun settingsSource(): String =
        stripComments(source("src/main/java/com/tasirin/httpdownloadmanager/SettingsActivity.kt"))

    private fun renderChecksBody(): String = functionBody(settingsSource(), "private fun renderChecks()")

    private fun wireServerChecksBody(): String = functionBody(settingsSource(), "private fun wireServerChecks()")

    @Test
    fun `renderChecks menampilkan saklar dari helper tampilan`() {
        // Issue #2940: tampilan API 30+ dari izin live, API <30
        // dari pref saklar pengguna — keputusan di helper murni
        // Permissions.fullAccessSwitchShownForSdk (diuji unit di
        // PermissionsMediaTest), bukan pref mentah langsung.
        val body = renderChecksBody()
        assertTrue(body.contains("val fullAccessShown = Permissions.fullAccessSwitchShownForSdk("))
        assertTrue(body.contains("binding.checkFsFullAccess,\n            fullAccessShown,"))
        assertFalse(body.contains("binding.checkFsFullAccess,\n            StoragePrefs.isFsFullAccessEnabled(this),"))
    }

    @Test
    fun `renderChecks menulis pref cermin hanya api 30 ke atas`() {
        // Issue #2940 wajah kedua: rekonsiliasi tanpa gerbang SDK
        // menghapus pref API <30 saat izin WRITE dicabut.
        val body = renderChecksBody()
        assertTrue(body.contains("Permissions.fullAccessPrefMirrorsSystemForSdk(Build.VERSION.SDK_INT)"))
        assertTrue(body.contains("StoragePrefs.isFsFullAccessEnabled(this) != fullAccessShown"))
        assertTrue(body.contains("StoragePrefs.setFsFullAccessEnabled(this, fullAccessShown)"))
    }

    @Test
    fun `ketukan saklar api bawah 30 menanggapi pref dan meminta izin write`() {
        // Issue #2940: cabang API <30 dari pref yang ditampilkan;
        // menyalakan di API 23-28 ikut meminta izin WRITE agar
        // akses efektif tak senyap mati.
        val body = wireServerChecksBody()
        assertTrue(body.contains("if (StoragePrefs.isFsFullAccessEnabled(this))"))
        assertTrue(body.contains("if (Build.VERSION.SDK_INT in 23..28)"))
        assertTrue(body.contains("requestPermissionsIfNeeded()"))
    }

    @Test
    fun `ketukan saklar api 30 ke atas bercabang dari akses live`() {
        val body = wireServerChecksBody()
        assertTrue(body.contains("} else if (!hasFullStorageAccess())"))
    }

    @Test
    fun `mematikan saklar api 30 ke atas menawarkan halaman izin sistem`() {
        val body = wireServerChecksBody()
        assertTrue(body.contains("Permissions.fullAccessOffByPrefForSdk(Build.VERSION.SDK_INT)"))
        assertTrue(body.contains("offerSystemAllFilesAccess(R.string.confirm_fs_full_access_off)"))
    }

    @Test
    fun `string penawaran cabut izin ada dan menyebut system settings`() {
        val strings = source("src/main/res/values/strings.xml")
        assertTrue(strings.contains("name=\"confirm_fs_full_access_off\""))
        assertTrue(strings.contains("Open system settings to revoke it?"))
    }
}
