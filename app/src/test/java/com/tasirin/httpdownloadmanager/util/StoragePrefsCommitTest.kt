package com.tasirin.httpdownloadmanager.util

import com.tasirin.httpdownloadmanager.SourceLocator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Penjaga struktural tulis sinkron kredensial (issue #1702, E10 #1677).
 *
 * `setServerPin` + `rotateServerSessionSecret` dulu memakai `apply()`
 * asinkron: ganti PIN lalu force-stop cepat bisa meninggalkan PIN lama
 * tetap berlaku / sesi lama tetap valid. Produksi kini memakai SATU
 * `commit()` sinkron (PIN + rotasi secret dalam satu transaksi).
 * `setServerPin` memakai editor eksplisit sejak issue #1762 (cache
 * hanya diperbarui bila `commit()` berhasil); issue #1976 meratakan
 * pola yang sama ke `rotateServerSessionSecret`,
 * `rotatePartialStreamSecret`, dan tulis pertama
 * `partialStreamSecret` — ketiganya dulu pola
 * `edit(commit = true)` yang membuang hasil commit.
 * `StoragePrefs` butuh Context sehingga jalur ini tak bisa diuji unit
 * tanpa Robolectric (yang tidak dipakai repo ini) — yang dijaga di sini,
 * mengikuti preseden `GatePlacementTest`, adalah POSISI dan BENTUK
 * tulisnya di sumber: bila seseorang mengembalikan `apply()` di keempat
 * fungsi keamanan ini, tes ini merah. Issue #1889 menambah
 * `rotatePartialStreamSecret` (rotasi secret parsial saat logout/ganti
 * PIN) dan mengunci kabelnya di `logout()` + `setServerPin`. Issue #1920
 * menyatukan kedua rotasi saat logout ke `rotateAllSessionSecrets` —
 * satu commit, bukan dua — dan mengunci kabelnya di `logout()` di sini.
 */
class StoragePrefsCommitTest {

    private fun prefsSource(): String {
        val rel = "src/main/java/com/tasirin/httpdownloadmanager/util/StoragePrefs.kt"
        val found = SourceLocator.findSource(rel)
        assertTrue(
            "StoragePrefs.kt tidak ditemukan (user.dir=" +
                "${System.getProperty("user.dir")})",
            found != null
        )
        return found!!.readText()
    }

    private fun httpServerSource(): String = SourceLocator.findSource("src/main/java/com/tasirin/httpdownloadmanager/remote/HttpControlServer.kt")?.readText() ?: error("HttpControlServer.kt tidak ditemukan")

    /** Buang komentar + literal string/char: komentar di keempat fungsi
     *  menyebut "apply()" dan "commit" sehingga hitungan mentah bohong. */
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

    private fun countOccurrences(src: String, needle: String): Int {
        var count = 0
        var i = src.indexOf(needle)
        while (i >= 0) {
            count++
            i = src.indexOf(needle, i + needle.length)
        }
        return count
    }

    /** Editor eksplisit + `if (editor.commit())` (issue #1976, pola
     *  #1762): tepat satu editor dan tepat satu commit() sinkron,
     *  tanpa apply() dalam bentuk apa pun, dan penugasan cache
     *  [cacheAssign] hanya sesudah commit() berhasil. */
    private fun assertExplicitEditorCommitGated(
        src: String,
        funAnchor: String,
        keyPut: String,
        cacheAssign: String
    ) {
        val body = bodyOf(src, funAnchor)
        assertEquals(
            "$funAnchor harus membuat tepat satu editor (.edit())",
            1, countOccurrences(body, ".edit()")
        )
        assertEquals(
            "$funAnchor harus punya tepat satu .commit()",
            1, countOccurrences(body, ".commit()")
        )
        assertEquals(
            "$funAnchor tak boleh memakai apply() (.edit {)",
            0, countOccurrences(body, ".edit {")
        )
        assertEquals(
            "$funAnchor tak boleh memakai edit(commit = true) yang membuang hasil commit",
            0, countOccurrences(body, "edit(commit = true)")
        )
        val commitAt = body.indexOf(".commit()")
        assertTrue(
            "$funAnchor harus menulis $keyPut sebelum commit",
            body.indexOf(keyPut) in 0 until commitAt
        )
        assertTrue(
            "commit harus digerbangi if agar kegagalan tulis tak menyentuh cache",
            body.contains("if (editor.commit())")
        )
        assertTrue(
            "penugasan $cacheAssign harus sesudah commit",
            body.indexOf(cacheAssign) > commitAt
        )
    }

    @Test
    fun `setServerPin - PIN dan rotasi secret satu commit sinkron`() {
        val src = stripNonCode(prefsSource())
        val body = bodyOf(src, "fun setServerPin(")
        // Editor eksplisit (issue #1762): tepat satu editor dan tepat
        // satu commit() sinkron, tanpa apply() dalam bentuk apa pun.
        assertEquals(
            "setServerPin harus membuat tepat satu editor (.edit())",
            1, countOccurrences(body, ".edit()")
        )
        assertEquals(
            "setServerPin harus punya tepat satu .commit()",
            1, countOccurrences(body, ".commit()")
        )
        assertEquals(
            "setServerPin tak boleh memakai apply() (.edit {)",
            0, countOccurrences(body, ".edit {")
        )
        // Kedua tulis berada di DALAM transaksi commit yang sama: PIN
        // baru dan secret baru mendarat bersama atau tak satu pun.
        val commitAt = body.indexOf(".commit()")
        val pinAt = body.indexOf("putString(KEY_SERVER_PIN")
        val secretAt = body.indexOf("putString(KEY_SERVER_SESSION_SECRET")
        assertTrue("putString PIN harus sebelum commit", pinAt in 0 until commitAt)
        assertTrue("putString secret harus sebelum commit", secretAt in 0 until commitAt)
        assertTrue(
            "rotasi secret harus dibangkitkan di fungsi ini (satu transaksi)",
            body.contains("newRandomSecret()")
        )
        // Cache sesi hanya diperbarui bila commit() berhasil (issue
        // #1762): penugasan cache wajib berada di dalam if (commit()).
        assertTrue(
            "commit harus digerbangi if agar kegagalan tulis tak menyentuh cache",
            body.contains("if (editor.commit())")
        )
        assertTrue(
            "penugasan sessionSecretCache harus sesudah commit",
            body.indexOf("sessionSecretCache = newSecret") > commitAt
        )
        // Kunci yang sama dengan rotasi (issue #1762): setServerPin
        // wajib @Synchronized agar tak balapan dengan
        // rotateServerSessionSecret.
        val declAt = src.indexOf("fun setServerPin(")
        assertTrue(
            "setServerPin harus @Synchronized (monitor sama dengan rotasi)",
            src.substring(maxOf(0, declAt - 40), declAt).contains("@Synchronized")
        )
    }

    @Test
    fun `rotateServerSessionSecret - rotasi commit sinkron`() {
        val src = stripNonCode(prefsSource())
        assertExplicitEditorCommitGated(
            src, "fun rotateServerSessionSecret(",
            "putString(KEY_SERVER_SESSION_SECRET", "sessionSecretCache = value"
        )
    }

    @Test
    fun `partialStreamSecret - penulisan pertama commit sinkron`() {
        val src = stripNonCode(prefsSource())
        assertExplicitEditorCommitGated(
            src, "fun partialStreamSecret(",
            "putString(KEY_PARTIAL_STREAM_SECRET", "partialSecretCache = value"
        )
    }

    @Test
    fun `rotatePartialStreamSecret - rotasi commit sinkron`() {
        val src = stripNonCode(prefsSource())
        assertExplicitEditorCommitGated(
            src, "fun rotatePartialStreamSecret(",
            "putString(KEY_PARTIAL_STREAM_SECRET", "partialSecretCache = value"
        )
    }

    @Test
    fun `setServerPin - ganti PIN ikut merotasi secret parsial`() {
        val src = stripNonCode(prefsSource())
        val body = bodyOf(src, "fun setServerPin(")
        val commitAt = body.indexOf(".commit()")
        val partialAt = body.indexOf("putString(KEY_PARTIAL_STREAM_SECRET")
        assertTrue("putString secret parsial harus sebelum commit", partialAt in 0 until commitAt)
        assertTrue(
            "penugasan partialSecretCache harus sesudah commit",
            body.indexOf("partialSecretCache = newPartialSecret") > commitAt
        )
    }

    @Test
    fun `rotateAllSessionSecrets - kedua secret satu commit sinkron`() {
        val src = stripNonCode(prefsSource())
        val body = bodyOf(src, "fun rotateAllSessionSecrets(")
        // Editor eksplisit (pola setServerPin, issue #1677/#1762):
        // tepat satu editor dan tepat satu commit() sinkron, tanpa
        // apply() dalam bentuk apa pun.
        assertEquals(
            "rotateAllSessionSecrets harus membuat tepat satu editor (.edit())",
            1, countOccurrences(body, ".edit()")
        )
        assertEquals(
            "rotateAllSessionSecrets harus punya tepat satu .commit()",
            1, countOccurrences(body, ".commit()")
        )
        assertEquals(
            "rotateAllSessionSecrets tak boleh memakai apply() (.edit {)",
            0, countOccurrences(body, ".edit {")
        )
        assertEquals(
            "rotateAllSessionSecrets tak boleh memakai edit(commit = true) terpisah",
            0, countOccurrences(body, "edit(commit = true)")
        )
        // Kedua tulis berada di DALAM transaksi commit yang sama: secret
        // sesi dan secret parsial mendarat bersama atau tak satu pun.
        val commitAt = body.indexOf(".commit()")
        val sessionAt = body.indexOf("putString(KEY_SERVER_SESSION_SECRET")
        val partialAt = body.indexOf("putString(KEY_PARTIAL_STREAM_SECRET")
        assertTrue("putString secret sesi harus sebelum commit", sessionAt in 0 until commitAt)
        assertTrue("putString secret parsial harus sebelum commit", partialAt in 0 until commitAt)
        assertEquals(
            "kedua secret harus dibangkitkan di fungsi ini (satu transaksi)",
            2, countOccurrences(body, "newRandomSecret()")
        )
        // Cache hanya diperbarui bila commit() berhasil (issue #1762).
        assertTrue(
            "commit harus digerbangi if agar kegagalan tulis tak menyentuh cache",
            body.contains("if (editor.commit())")
        )
        assertTrue(
            "penugasan sessionSecretCache harus sesudah commit",
            body.indexOf("sessionSecretCache = newSecret") > commitAt
        )
        assertTrue(
            "penugasan partialSecretCache harus sesudah commit",
            body.indexOf("partialSecretCache = newPartialSecret") > commitAt
        )
        // Kunci yang sama dengan rotasi (issue #1762): fungsi ini wajib
        // @Synchronized agar tak balapan dengan setServerPin / rotasi
        // tunggal yang memegang monitor yang sama.
        val declAt = src.indexOf("fun rotateAllSessionSecrets(")
        assertTrue(
            "rotateAllSessionSecrets harus @Synchronized (monitor sama dengan rotasi)",
            src.substring(maxOf(0, declAt - 40), declAt).contains("@Synchronized")
        )
    }

    @Test
    fun `logout - logout merotasi kedua secret dalam satu commit`() {
        val src = stripNonCode(httpServerSource())
        val body = bodyOf(src, "fun logout(")
        assertTrue("logout harus merotasi kedua secret sekaligus (issue #1920)", body.contains("rotateAllSessionSecrets(context)"))
        assertTrue("logout tak boleh lagi merotasi secret sesi terpisah (issue #1920)", !body.contains("rotateServerSessionSecret(context)"))
        assertTrue("logout tak boleh lagi merotasi secret parsial terpisah (issue #1920)", !body.contains("rotatePartialStreamSecret(context)"))
    }
}
