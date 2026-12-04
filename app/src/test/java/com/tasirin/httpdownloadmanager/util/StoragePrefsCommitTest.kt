package com.tasirin.httpdownloadmanager.util

import java.io.File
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
 * `StoragePrefs` butuh Context sehingga jalur ini tak bisa diuji unit
 * tanpa Robolectric (yang tidak dipakai repo ini) — yang dijaga di sini,
 * mengikuti preseden `GatePlacementTest`, adalah POSISI dan BENTUK
 * tulisnya di sumber: bila seseorang mengembalikan `apply()` di ketiga
 * fungsi keamanan ini, tes ini merah.
 */
class StoragePrefsCommitTest {

    private fun prefsSource(): String {
        val rel = "src/main/java/com/tasirin/httpdownloadmanager/util/StoragePrefs.kt"
        var dir: File? = File(System.getProperty("user.dir")).absoluteFile
        repeat(8) {
            val d = dir ?: return@repeat
            for (candidate in listOf(File(d, "app/$rel"), File(d, rel))) {
                if (candidate.isFile) return candidate.readText()
            }
            dir = d.parentFile
        }
        fail("StoragePrefs.kt tidak ditemukan dari user.dir=${System.getProperty("user.dir")}")
        error("unreachable")
    }

    /** Buang komentar + literal string/char: komentar di ketiga fungsi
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

    /** Satu `commit()` sinkron, tanpa satu pun `apply()` (`.edit {` /
     *  `.edit()` tanpa commit) di badan fungsi keamanan. */
    private fun assertSingleCommitNoApply(src: String, funAnchor: String) {
        val body = bodyOf(src, funAnchor)
        assertEquals(
            "$funAnchor harus punya tepat satu edit(commit = true)",
            1, countOccurrences(body, "edit(commit = true)")
        )
        assertEquals(
            "$funAnchor tak boleh memakai apply() (.edit {)",
            0, countOccurrences(body, ".edit {")
        )
        assertEquals(
            "$funAnchor tak boleh memakai .edit() tanpa commit",
            0, countOccurrences(body, ".edit()")
        )
    }

    @Test
    fun `setServerPin - PIN dan rotasi secret satu commit sinkron`() {
        val src = stripNonCode(prefsSource())
        assertSingleCommitNoApply(src, "fun setServerPin(")
        val body = bodyOf(src, "fun setServerPin(")
        // Kedua tulis berada di DALAM transaksi commit yang sama: PIN
        // baru dan secret baru mendarat bersama atau tak satu pun.
        val commitAt = body.indexOf("edit(commit = true)")
        val pinAt = body.indexOf("putString(KEY_SERVER_PIN")
        val secretAt = body.indexOf("putString(KEY_SERVER_SESSION_SECRET")
        assertTrue("putString PIN harus sesudah commit edit", pinAt > commitAt)
        assertTrue("putString secret harus sesudah commit edit", secretAt > commitAt)
        assertTrue(
            "rotasi secret harus dibangkitkan di fungsi ini (satu transaksi)",
            body.contains("newServerSessionSecret()")
        )
    }

    @Test
    fun `rotateServerSessionSecret - rotasi commit sinkron`() {
        val src = stripNonCode(prefsSource())
        assertSingleCommitNoApply(src, "fun rotateServerSessionSecret(")
        val body = bodyOf(src, "fun rotateServerSessionSecret(")
        assertTrue(
            "secret baru harus ditulis di transaksi commit",
            body.indexOf("putString(KEY_SERVER_SESSION_SECRET") >
                body.indexOf("edit(commit = true)")
        )
    }

    @Test
    fun `partialStreamSecret - penulisan pertama commit sinkron`() {
        val src = stripNonCode(prefsSource())
        assertSingleCommitNoApply(src, "fun partialStreamSecret(")
        val body = bodyOf(src, "fun partialStreamSecret(")
        assertTrue(
            "secret parsial harus ditulis di transaksi commit",
            body.indexOf("putString(KEY_PARTIAL_STREAM_SECRET") >
                body.indexOf("edit(commit = true)")
        )
    }
}
