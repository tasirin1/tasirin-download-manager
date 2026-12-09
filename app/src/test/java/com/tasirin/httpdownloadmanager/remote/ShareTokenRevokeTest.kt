package com.tasirin.httpdownloadmanager.remote

import com.tasirin.httpdownloadmanager.SourceLocator
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Penjaga struktural pencabutan token share + ZIP saat logout/ganti PIN
 * (issue #1934, keputusan pemilik).
 *
 * Tautan `/share/<token>` adalah bearer tanpa PIN 24 jam: `logout()` dulu
 * hanya merotasi secret sesi dan `setServerPin()` hanya merotasi secret
 * dalam satu commit — keduanya tak menyentuh `shareTokens`/`zipDlTokens`,
 * sehingga tautan cetakan sesi lama tetap mengunduh sampai TTL habis.
 * Kini `logout()` dan kedua jalur ganti PIN di Settings (Simpan PIN baru
 * dan hapus PIN) memanggil `revokeAllShareTokens()`, yang mengosongkan
 * ketiga peta token di bawah monitor masing-masing, diserialisasi dengan
 * restart server lewat `App` agar snapshot ganti-port tak menghidupkan
 * token yang baru dicabut.
 * `HttpControlServer`/`SettingsActivity` butuh Context/server hidup
 * sehingga jalur ini tak bisa diuji unit tanpa Robolectric (yang tidak
 * dipakai repo ini) — yang dijaga di sini, mengikuti preseden
 * `StoragePrefsCommitTest`, adalah POSISI dan BENTUK pencabutannya di
 * sumber: bila seseorang menghapus panggilan revoke di salah satu dari
 * ketiga jalur itu, tes ini merah.
 *
 * Issue #1999: pencabutan di `App` juga wajib mengosongkan snapshot
 * lintas stop (`sharesKeptAcrossStop`) — kalau tidak, ganti/hapus PIN
 * saat server mati hanya mencabut peta live yang sudah kosong, lalu
 * `startHttpServer` menghidupkan lagi tautan lama dari snapshot.
 */
class ShareTokenRevokeTest {

    private fun readSource(rel: String): String {
        val found = SourceLocator.findSource(rel)
        assertTrue("$rel tidak ditemukan (user.dir=${System.getProperty("user.dir")})", found != null)
        return found!!.readText()
    }

    private fun httpServerSource(): String =
        readSource("src/main/java/com/tasirin/httpdownloadmanager/remote/HttpControlServer.kt")

    private fun settingsSource(): String =
        readSource("src/main/java/com/tasirin/httpdownloadmanager/SettingsActivity.kt")

    private fun appSource(): String =
        readSource("src/main/java/com/tasirin/httpdownloadmanager/App.kt")

    /** Buang komentar + literal string/char: komentar menyebut nama fungsi
     *  dan peta sehingga hitungan mentah bohong. */
    private fun stripNonCode(src: String): String {
        val out = StringBuilder(src.length)
        var i = 0
        val n = src.length
        while (i < n) {
            val c = src[i]
            when {
                c == '/' && i + 1 < n && src[i + 1] == '/' -> {
                    while (i < n && src[i] != '\n') i++
                }
                c == '/' && i + 1 < n && src[i + 1] == '*' -> {
                    i += 2
                    var depth = 1
                    while (i < n && depth > 0) {
                        if (src[i] == '/' && i + 1 < n && src[i + 1] == '*') {
                            depth++; i += 2
                        } else if (src[i] == '*' && i + 1 < n && src[i + 1] == '/') {
                            depth--; i += 2
                        } else {
                            i++
                        }
                    }
                    out.append(' ')
                }
                c == '"' && i + 2 < n && src[i + 1] == '"' && src[i + 2] == '"' -> {
                    i += 3
                    while (i < n && !(src[i] == '"' && i + 2 < n && src[i + 1] == '"' && src[i + 2] == '"')) i++
                    i = minOf(n, i + 3)
                    out.append("\"\"")
                }
                c == '"' -> {
                    i++
                    while (i < n && src[i] != '"') {
                        if (src[i] == '\\') i++
                        i++
                    }
                    i = minOf(n, i + 1)
                    out.append("\"\"")
                }
                c == '\'' -> {
                    i++
                    while (i < n && src[i] != '\'') {
                        if (src[i] == '\\') i++
                        i++
                    }
                    i = minOf(n, i + 1)
                    out.append("''")
                }
                else -> {
                    out.append(c)
                    i++
                }
            }
        }
        return out.toString()
    }

    private fun bodyOf(src: String, funAnchor: String): String {
        val decl = src.indexOf(funAnchor)
        assertTrue("deklarasi $funAnchor tidak ditemukan", decl >= 0)
        val open = src.indexOf('{', decl)
        assertTrue("badan $funAnchor tidak ditemukan", open >= 0)
        var depth = 0
        var i = open
        while (i < src.length) {
            when (src[i]) {
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) return src.substring(open, i + 1)
                }
            }
            i++
        }
        fail("kurung kurawal $funAnchor tak seimbang")
        error("unreachable")
    }

    @Test
    fun `revokeAllShareTokens - mengosongkan ketiga peta token di bawah monitornya`() {
        val src = stripNonCode(httpServerSource())
        val body = bodyOf(src, "fun revokeAllShareTokens(")
        assertTrue(
            "shareTokens harus dikosongkan di bawah shareLock (monitor jalur cetak)",
            body.contains("synchronized(shareLock) { shareTokens.clear() }")
        )
        assertTrue(
            "zipDlTokens harus dikosongkan di bawah monitornya (monitor jalur cetak)",
            body.contains("synchronized(zipDlTokens) { zipDlTokens.clear() }")
        )
        assertTrue(
            "zipDlBurnedTokens harus ikut dikosongkan (token terbakar = sisa jalur ZIP)",
            body.contains("synchronized(zipDlBurnedTokens) { zipDlBurnedTokens.clear() }")
        )
    }

    @Test
    fun `logout - logout mencabut semua tautan share`() {
        val src = stripNonCode(httpServerSource())
        val body = bodyOf(src, "fun logout(")
        assertTrue(
            "logout harus memanggil App.revokeAllShareTokens() (issue #1934)",
            body.contains("App.revokeAllShareTokens()")
        )
        assertTrue(
            "pencabutan harus sesudah rotasi secret (sesi mati dulu, lalu tautan)",
            body.indexOf("App.revokeAllShareTokens()") > body.indexOf("rotateAllSessionSecrets(context)")
        )
    }

    @Test
    fun `stopServer - stop tetap mengosongkan token lewat helper`() {
        val src = stripNonCode(httpServerSource())
        val body = bodyOf(src, "fun stopServer(")
        assertTrue(
            "stopServer harus memakai revokeAllShareTokens() (satu tempat pengosongan)",
            body.contains("revokeAllShareTokens()")
        )
        assertTrue(
            "stopServer tak boleh lagi clear() langsung (mudah drift dari helper)",
            !body.contains("shareTokens.clear()")
        )
    }

    @Test
    fun `saveSettings - ganti PIN mencabut tautan share`() {
        // Struktur baru (issue #2017): cabang PIN berubah bukan lagi
        // `if (!pinUnchanged) { ... }` melainkan ekspresi
        // `val event = if (pinUnchanged) null else { ... }` — PIN
        // ditulis lewat setServerPin yang mengembalikan saved, dan
        // revoke hanya di dalam `if (saved)`.
        val src = stripNonCode(settingsSource())
        val body = bodyOf(src, "fun saveSettings(")
        val branchAt = body.indexOf("if (pinUnchanged)")
        assertTrue("cabang PIN berubah tidak ditemukan di saveSettings", branchAt >= 0)
        val branch = body.substring(branchAt)
        assertTrue(
            "cabang PIN berubah harus memanggil setServerPin",
            branch.contains("setServerPin(")
        )
        assertTrue(
            "cabang PIN berubah harus memanggil App.revokeAllShareTokens() (issue #1934)",
            branch.contains("App.revokeAllShareTokens()")
        )
        assertTrue(
            "pencabutan harus sesudah setServerPin (PIN baru dulu, lalu tautan lama dicabut)",
            branch.indexOf("App.revokeAllShareTokens()") > branch.indexOf("setServerPin(")
        )
        // Revoke hanya bila simpan berhasil (issue #2017): PIN yang
        // gagal ditulis tak boleh mencabut tautan share yang masih sah.
        val savedAt = branch.indexOf("if (saved)")
        assertTrue("cabang simpan-berhasil tidak ditemukan", savedAt >= 0)
        val savedOpen = branch.indexOf('{', savedAt)
        assertTrue("badan cabang simpan-berhasil tidak ditemukan", savedOpen >= 0)
        var depth = 0
        var i = savedOpen
        var savedClose = -1
        while (i < branch.length) {
            when (branch[i]) {
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) {
                        savedClose = i
                        break
                    }
                }
            }
            i++
        }
        assertTrue("penutup cabang simpan-berhasil tidak ditemukan", savedClose > savedOpen)
        assertTrue(
            "pencabutan hanya boleh bila PIN tersimpan (di dalam if (saved))",
            branch.substring(savedOpen, savedClose).contains("App.revokeAllShareTokens()")
        )
    }

    @Test
    fun `removeServerPin - hapus PIN mencabut tautan share`() {
        val src = stripNonCode(settingsSource())
        val body = bodyOf(src, "fun removeServerPin(")
        assertTrue(
            "removeServerPin harus memanggil setServerPin",
            body.contains("setServerPin(")
        )
        assertTrue(
            "removeServerPin harus memanggil App.revokeAllShareTokens() (issue #1934)",
            body.contains("App.revokeAllShareTokens()")
        )
        assertTrue(
            "pencabutan harus sesudah setServerPin (PIN terhapus dulu, lalu tautan dicabut)",
            body.indexOf("App.revokeAllShareTokens()") > body.indexOf("setServerPin(")
        )
    }

    @Test
    fun `App revokeAllShareTokens - pencabutan terserialisasi dengan restart`() {
        val src = stripNonCode(appSource())
        val body = bodyOf(src, "fun revokeAllShareTokens(")
        assertTrue(
            "pencabutan harus di bawah restartServerLock (kunci yang sama dengan restartHttpServer)",
            body.contains("synchronized(restartServerLock)")
        )
        assertTrue(
            "pencabutan harus memanggil helper server",
            body.contains("httpServer.revokeAllShareTokens()")
        )
        assertTrue(
            "pencabutan harus ikut mengosongkan snapshot lintas stop (issue #1999)",
            body.contains("sharesKeptAcrossStop = emptyMap()")
        )
        assertTrue(
            "snapshot lintas stop harus dibersihkan di bawah kunci yang sama",
            body.indexOf("sharesKeptAcrossStop = emptyMap()") > body.indexOf("synchronized(restartServerLock)")
        )
    }
}
