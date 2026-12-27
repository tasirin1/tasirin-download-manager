package com.tasirin.httpdownloadmanager.util

import com.tasirin.httpdownloadmanager.SourceLocator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
 * Issue #2017 (sisa #1976): guard cache saja tak cukup — keempat fungsi
 * di atas tetap mengembalikan nilai BARU walau commit() gagal, sehingga
 * pemanggil memakai secret/PIN baru yang tak tersimpan di disk dan sesi
 * lama hidup lagi sesudah restart. Kini rotasi mengembalikan secret
 * LAMA yang masih sah bila tulis gagal (fallback), `setServerPin` +
 * `rotateAllSessionSecrets` mengembalikan Boolean, dan pemanggil
 * (logout, Settings) wajib memeriksa hasil itu sebelum mencatat sukses.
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

    private fun settingsSource(): String = SourceLocator.findSource("src/main/java/com/tasirin/httpdownloadmanager/SettingsActivity.kt")?.readText() ?: error("SettingsActivity.kt tidak ditemukan")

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

    /** Gagal commit (issue #2017): rotasi wajib mengembalikan secret
     *  LAMA yang masih sah lewat fallback — bukan nilai baru yang gagal
     *  tersimpan. `return value` hanya boleh ada di cabang sukses
     *  (sebelum fallback); sesudah fallback yang dikembalikan adalah
     *  nilai efektif (lama dari disk/cache, atau baru-hanya-di-memori
     *  bila belum ada secret tersimpan sama sekali). */
    private fun assertRotateFallsBackToOldSecret(src: String, funAnchor: String) {
        val body = bodyOf(src, funAnchor)
        val commitAt = body.indexOf("if (editor.commit())")
        assertTrue("$funAnchor harus memakai fallback bila commit gagal (issue #2017)", commitAt >= 0)
        val fallbackAt = body.indexOf("fallbackSecretAfterFailedWrite(")
        assertTrue("$funAnchor harus memanggil fallback sesudah commit", fallbackAt > commitAt)
        assertTrue(
            "$funAnchor harus mengembalikan nilai efektif fallback, bukan nilai baru",
            body.indexOf("return effective") > fallbackAt
        )
        assertTrue(
            "$funAnchor tak boleh mengembalikan nilai baru sesudah fallback",
            body.indexOf("return value") in 0 until fallbackAt
        )
    }

    @Test
    fun `rotateServerSessionSecret - gagal commit memakai secret lama`() {
        val src = stripNonCode(prefsSource())
        assertRotateFallsBackToOldSecret(src, "fun rotateServerSessionSecret(")
    }

    @Test
    fun `rotatePartialStreamSecret - gagal commit memakai secret lama`() {
        val src = stripNonCode(prefsSource())
        assertRotateFallsBackToOldSecret(src, "fun rotatePartialStreamSecret(")
    }

    @Test
    fun `partialStreamSecret - gagal commit memakai secret lama`() {
        val src = stripNonCode(prefsSource())
        assertRotateFallsBackToOldSecret(src, "fun partialStreamSecret(")
    }

    @Test
    fun `setServerPin - gagal commit mengembalikan false`() {
        val raw = prefsSource()
        assertTrue(
            "setServerPin harus mengembalikan Boolean (issue #2017)",
            raw.contains("fun setServerPin(context: Context, pin: String?): Boolean")
        )
        val body = bodyOf(stripNonCode(raw), "fun setServerPin(")
        assertTrue(
            "setServerPin harus mengembalikan false bila commit gagal",
            body.contains("return false")
        )
        assertTrue(
            "setServerPin harus mengembalikan true bila tak berubah (no-op)",
            body.contains("if (unchanged) return true")
        )
    }

    @Test
    fun `setServerPin - PIN di bawah 6 digit ditolak tanpa tulis`() {
        val src = stripNonCode(prefsSource())
        // Konstanta penjaga (issue #2046, keputusan #1678): satu
        // sumber kebenaran dengan UI Settings.
        assertTrue(
            "StoragePrefs harus mendefinisikan MIN_SERVER_PIN_LENGTH = 6 (issue #2046)",
            src.contains("const val MIN_SERVER_PIN_LENGTH = 6")
        )
        val body = bodyOf(src, "fun setServerPin(")
        val guardAt = body.indexOf("clean.length < MIN_SERVER_PIN_LENGTH")
        assertTrue(
            "setServerPin harus menolak PIN di bawah panjang minimum (issue #2046)",
            guardAt >= 0
        )
        // Tolakan fail-closed: guard harus sebelum tulis apa pun
        // (PIN, rotasi secret, commit) — PIN pendek tak boleh
        // mendarat di disk maupun memutar secret sesi.
        val commitAt = body.indexOf(".commit()")
        assertTrue(
            "penjaga panjang PIN harus sebelum commit (issue #2046)",
            guardAt in 0 until commitAt
        )
        assertTrue(
            "penjaga panjang PIN harus sebelum putString PIN (issue #2046)",
            guardAt < body.indexOf("putString(KEY_SERVER_PIN")
        )
        // PIN kosong/null tetap berarti hapus PIN (jalur
        // removeServerPin), bukan ditolak: guard hanya berlaku
        // bila clean != null.
        assertTrue(
            "penjaga panjang PIN hanya berlaku untuk PIN tak-kosong (issue #2046)",
            body.contains("clean != null && clean.length < MIN_SERVER_PIN_LENGTH")
        )
    }

    @Test
    fun `rotateAllSessionSecrets - gagal commit mengembalikan false`() {
        val raw = prefsSource()
        assertTrue(
            "rotateAllSessionSecrets harus mengembalikan Boolean (issue #2017)",
            raw.contains("fun rotateAllSessionSecrets(context: Context): Boolean")
        )
        val body = bodyOf(stripNonCode(raw), "fun rotateAllSessionSecrets(")
        assertTrue(
            "rotateAllSessionSecrets harus mengembalikan false bila commit gagal",
            body.contains("return false")
        )
    }

    @Test
    fun `logout - gagal rotasi dicatat di log, bukan diam`() {
        val src = stripNonCode(httpServerSource())
        val body = bodyOf(src, "fun logout(")
        assertTrue(
            "logout harus memeriksa hasil rotasi (issue #2017)",
            body.contains("if (!StoragePrefs.rotateAllSessionSecrets(context))")
        )
    }

    @Test
    fun `removeServerPin - gagal hapus tak mencatat PIN REMOVED`() {
        val raw = settingsSource()
        val body = bodyOf(stripNonCode(raw), "fun removeServerPin(")
        assertTrue(
            "removeServerPin harus memeriksa hasil setServerPin (issue #2017)",
            body.contains("if (StoragePrefs.setServerPin(this, null))")
        )
        assertTrue(
            "removeServerPin harus mencatat kegagalan, bukan sukses diam-diam",
            raw.contains("PIN REMOVE FAILED")
        )
    }

    @Test
    fun `saveSettings - gagal simpan PIN tak mencatat PIN SET`() {
        val raw = settingsSource()
        assertTrue(
            "Simpan harus memakai hasil setServerPin (issue #2017)",
            raw.contains("val saved = StoragePrefs.setServerPin(this@SettingsActivity, newPin)")
        )
        assertTrue(
            "Simpan harus mencatat PIN SET FAILED bila tulis gagal",
            raw.contains("PIN SET FAILED")
        )
        assertTrue(
            "Simpan harus memberi tahu pengguna lewat toast gagal, bukan toast tersimpan",
            raw.contains("R.string.settings_pin_save_failed")
        )
    }

    @Test
    fun `gagal commit secret dan PIN memulihkan memori prefs ke nilai lama`() {
        // Issue #2684: commit() yang gagal sudah menimpa memori
        // prefs dengan nilai baru; fallback yang membaca ulang
        // prefs mengembalikan nilai baru itu, dan PIN baru
        // efektif dalam proses walau disk masih lama. Nilai lama
        // wajib ditangkap sebelum editor dan dipulihkan ke memori
        // sesudah commit gagal.
        val src = stripNonCode(prefsSource())
        val fallback = bodyOf(src, "fun fallbackSecretAfterFailedWrite(")
        assertTrue(
            "fallback tak boleh membaca ulang prefs sesudah commit gagal",
            !fallback.contains("safeString")
        )
        for (anchor in listOf(
            "fun setServerPin(",
            "fun partialStreamSecret(",
            "fun rotateServerSessionSecret(",
            "fun rotatePartialStreamSecret(",
            "fun rotateAllSessionSecrets("
        )) {
            val body = bodyOf(src, anchor)
            val commitAt = body.indexOf(".commit()")
            val captureAt = body.indexOf("val old")
            assertTrue(
                "$anchor harus menangkap nilai lama sebelum commit",
                captureAt in 0 until commitAt
            )
            assertTrue(
                "$anchor harus memulihkan memori sesudah commit gagal",
                body.indexOf("restorePrefsValuesAfterFailedCommit(") >
                    commitAt
            )
        }
        val restore = bodyOf(
            src, "fun restorePrefsValuesAfterFailedCommit("
        )
        assertTrue(
            "pemulihan menulis ulang nilai lama ke memori prefs",
            restore.contains("editor.putString(key, value)") &&
                restore.contains("editor.apply()")
        )
    }

    @Test
    fun `catatan klaim yatim ditulis commit sinkron`() {
        // Issue #2574: catatan klaim ada untuk menyapu yatim sesudah
        // proses mati di tengah tulis; apply() yang belum flush kalah
        // oleh kematian proses itu sendiri. Ketiga penulis note*
        // wajib commit sinkron seperti catatan hibah SAF. Issue
        // #2621: ketiga forget* pasangannya wajib sinkron juga --
        // klaim yang dijamin mendarat tetapi lupa yang asinkron
        // bangkit lagi sesudah proses mati dan sapuan menghapus
        // berkas final yang sudah terbit. Issue #2627: hasil
        // commit ketiga note* + catatan hibah SAF wajib diperiksa
        // (commitClaimNote mengembalikan Boolean + jejak log),
        // bukan dibuang pola edit(commit = true). Issue #2682:
        // ketiga forget* ikut lewat commitClaimNote yang sama,
        // kunci yang commit-nya gagal ditandai kotor dan dicoba
        // ulang, dan pemanggil kritis note* memeriksa Boolean-nya.
        val src = stripNonCode(prefsSource())
        for (anchor in listOf(
            "fun forgetPendingMediaStoreRow(",
            "fun forgetFinalClaim(",
            "fun forgetExternalStagingClaim("
        )) {
            val body = bodyOf(src, anchor)
            assertEquals(
                "$anchor harus tepat satu commitClaimNote yang diperiksa",
                1, countOccurrences(body, "commitClaimNote(")
            )
            assertEquals(
                "$anchor tak boleh membuang hasil commit",
                0, countOccurrences(body, "edit(commit = true)")
            )
            assertEquals(
                "$anchor tak boleh memakai apply() (.edit {)",
                0, countOccurrences(body, ".edit {")
            )
            assertTrue(
                "$anchor harus mencoba ulang kunci kotor lebih dulu",
                body.contains("retryDirtyClaimCommitsLocked(context)")
            )
        }
        for (anchor in listOf(
            "fun notePendingMediaStoreRow(",
            "fun noteFinalClaim(",
            "fun noteExternalStagingClaim(",
            "fun noteRecentSafGrant("
        )) {
            val body = bodyOf(src, anchor)
            assertEquals(
                "$anchor harus tepat satu commitClaimNote yang diperiksa",
                1, countOccurrences(body, "commitClaimNote(")
            )
            assertEquals(
                "$anchor tak boleh membuang hasil commit",
                0, countOccurrences(body, "edit(commit = true)")
            )
            assertEquals(
                "$anchor tak boleh memakai apply() (.edit {)",
                0, countOccurrences(body, ".edit {")
            )
        }
        val helper = bodyOf(src, "fun commitClaimNote(")
        assertTrue(
            "commitClaimNote wajib memeriksa hasil editor.commit()",
            helper.contains("if (editor.commit()) {")
        )
        assertTrue(
            "commit gagal wajib menandai kunci kotor (issue #2682)",
            helper.contains("dirtyClaimKeys.add(key)")
        )
        assertTrue(
            "commit sukses wajib membersihkan kunci kotor",
            helper.contains("dirtyClaimKeys.remove(key)")
        )
        // Pemanggil kritis memeriksa Boolean note* (issue #2682):
        // tak ada lagi pernyataan telanjang di FileSaver.
        val saver = SourceLocator.findSource(
            "src/main/java/com/tasirin/httpdownloadmanager/" +
                "util/FileSaver.kt"
        )?.readText() ?: error("FileSaver.kt tidak ditemukan")
        assertEquals(
            "semua situs note* FileSaver wajib diperiksa pemanggilnya",
            countOccurrences(saver, "StoragePrefs.note"),
            countOccurrences(saver, "if (!StoragePrefs.note")
        )
        assertTrue(
            "kegagalan commit catatan klaim wajib berjejak log",
            prefsSource().contains("claim note commit failed")
        )
    }

    @Test
    fun `plafon klaim final dan pending hanya memangkas entri basi`() {
        // Issue #2754 + #2815, ekspektasi port-storage-maraton6.py:
        // ambang pangkas 30 hari, bukan ambang sapuan 2 jam --
        // klaim aktif berumur 3 jam selamat dari plafon.
        val minAge = CLAIM_PRUNE_MIN_AGE_MS
        val now = 10 * minAge
        val fresh = "a|" + (now - 3L * 60 * 60 * 1000)
        val stale = "b|" + (now - minAge - 1)
        val edge = "c|" + (now - minAge)
        assertEquals(listOf(stale), pruneStaleClaimEntries(listOf(stale), now, 256))
        assertEquals(listOf(fresh), pruneStaleClaimEntries(listOf(fresh, stale), now, 2))
        assertEquals(listOf(fresh), pruneStaleClaimEntries(listOf(fresh, edge), now, 2))
        assertEquals(
            listOf(fresh),
            pruneStaleClaimEntries(listOf(fresh, "tanpa-cap-waktu"), now, 2)
        )
        assertEquals(
            listOf(fresh, fresh),
            pruneStaleClaimEntries(listOf(fresh, fresh), now, 2)
        )
        assertEquals(emptyList<String>(), pruneStaleClaimEntries(emptyList(), now, 2))
    }

    @Test
    fun `plafon keras klaim membatasi pertumbuhan dan cap masa depan gugur`() {
        // Issue #2895, ekspektasi port Python 1:1: 300 entri segar
        // di atas plafon lunak 256 selamat, 2000 entri segar
        // terpotong ke plafon keras 1024 tertua dibuang, cap masa
        // depan jauh tak lagi abadi.
        val now = 1_700_000_000_000L
        val fresh300 = (0 until 300).map { "k$it|" + (now - it * 1000L) }
        assertEquals(300, pruneStaleClaimEntries(fresh300, now, 256).size)
        val many = (0 until 2000).map { "k$it|" + (now - it * 1000L) }
        val capped = pruneStaleClaimEntries(many, now, 256)
        assertEquals(1024, capped.size)
        assertEquals("k0|$now", capped.first())
        val future = (0 until 300).map {
            "f$it|" + (now + 365L * 24 * 60 * 60 * 1000)
        }
        assertEquals(
            emptyList<String>(), pruneStaleClaimEntries(future, now, 256)
        )
        assertEquals(3, capClaimEntries(fresh300.take(10), 3, now).size)
        assertEquals(
            fresh300.take(10), capClaimEntries(fresh300.take(10), 0, now)
        )
        // Issue #2952 (port2952.py): klaim bercap masa depan
        // jauh tak mengusir klaim aktif sesudah jam dikoreksi.
        val futureFirst = (0 until 3).map {
            "f$it|" + (now + 365L * 24 * 60 * 60 * 1000)
        } + (0 until 3).map { "a$it|" + (now - it * 1000L) }
        assertEquals(
            (0 until 3).map { "a$it|" + (now - it * 1000L) },
            capClaimEntries(futureFirst, 3, now)
        )
        // Issue #2981: masa depan dalam toleransi skew pun tak
        // mengusir klaim nyata di plafon keras.
        val real5 = (0 until 5).map { "r$it|" + (now - (5 - it) * 1000L) }
        val future5 = (0 until 5).map { "f$it|" + (now + 3_600_000L) }
        assertEquals(real5, capClaimEntries(real5 + future5, 5, now))
        assertEquals(real5, capClaimEntries(future5 + real5, 5, now))
    }

    @Test
    fun `klaim berkas hilang dibuang sebelum klaim hidup (issue 3009)`() {
        // Ekspektasi dibuktikan port Python 1:1
        // (port-util-maraton9.py).
        assertEquals(
            listOf("/ada|1", "uri|3"),
            dropMissingFileClaimEntries(
                listOf("/ada|1", "/hilang|2", "uri|3"), 2
            ) { it == "/ada" }
        )
        assertEquals(
            listOf("/hilang|2"),
            dropMissingFileClaimEntries(listOf("/hilang|2"), 2) { false }
        )
        // Issue #3028: bentuk produksi ter-encode "u:" wajib ikut
        // dinilai -- kunci mentahnya tak pernah berawalan "/".
        // Ekspektasi port-storage-maraton10.py.
        val ada = stagingClaimEntry("/ada", 1)
        val hilang = stagingClaimEntry("/hilang", 2)
        val saf = stagingClaimEntry("content://tree|nama.part", 3)
        assertEquals(
            listOf(ada, saf),
            dropMissingFileClaimEntries(listOf(ada, hilang, saf), 2) {
                it == "/ada"
            }
        )
        // Tepat di plafon ikut dibersihkan (entri baru pemanggil
        // membuatnya melewati plafon); di bawah plafon utuh.
        assertEquals(
            emptyList<String>(),
            dropMissingFileClaimEntries(listOf(hilang, ada), 2) { false }
        )
        assertEquals(
            listOf(hilang),
            dropMissingFileClaimEntries(listOf(hilang), 2) { false }
        )
    }

    @Test
    fun `lupa batch sapuan hanya membuang entri snapshot persis`() {
        // Issue #2813, ekspektasi port-storage-maraton6.py: klaim
        // baru senama selama sapuan ber-cap waktu beda, selamat.
        val old = "k|1000"
        val fresh = "k|9999999"
        assertEquals(listOf(fresh), filterForgottenClaimEntries(listOf(fresh), listOf(old)))
        assertEquals(listOf(fresh), filterForgottenClaimEntries(listOf(old, fresh), listOf(old)))
        assertEquals(emptyList<String>(), filterForgottenClaimEntries(listOf(old), listOf(old)))
    }

    @Test
    fun `saklar keamanan memeriksa hasil commit dan memulihkan memori`() {
        // Issue #2753: kelas yang sama dengan kredensial dan
        // catatan klaim -- edit(commit = true) membuang Boolean,
        // jadi saklar keamanan yang gagal commit tampak berlaku
        // dalam proses lalu nilai lama yang lebih longgar hidup
        // lagi sesudah restart tanpa jejak.
        val src = stripNonCode(prefsSource())
        for (anchor in listOf(
            "fun setPinEnforced(",
            "fun setFsFullAccessEnabled(",
            "fun setFullAccessPending(",
            "fun setServerReadOnly("
        )) {
            val body = bodyOf(src, anchor)
            assertTrue(
                "$anchor wajib lewat commitSecuritySwitchLocked",
                body.contains("commitSecuritySwitchLocked(")
            )
            assertEquals(
                "$anchor tak boleh membuang hasil commit",
                0, countOccurrences(body, "edit(commit = true)")
            )
        }
        val helper = bodyOf(src, "fun commitSecuritySwitchLocked(")
        assertTrue(
            "helper wajib memeriksa hasil editor.commit()",
            helper.contains("if (editor.commit()) return true")
        )
        assertTrue(
            "commit gagal wajib memulihkan memori + berjejak log",
            helper.contains("restore.apply()") &&
                prefsSource().contains("security switch commit failed")
        )
    }

    @Test
    fun `aktivasi full access membersihkan pending dalam commit yang sama`() {
        // Issue #2883.
        val body = bodyOf(
            stripNonCode(prefsSource()), "fun setFsFullAccessEnabled("
        )
        assertTrue(
            "pending wajib dibersihkan tanpa syarat arah saklar",
            body.contains("putBoolean(KEY_FS_FULL_ACCESS_PENDING, false)") &&
                !body.contains("if (!enabled)")
        )
    }

    @Test
    fun `coba ulang klaim kotor berbackoff dan log hanya kegagalan pertama`() {
        // Issue #2750, ekspektasi port-2750.py.
        assertTrue(dirtyClaimRetryDue(0L, 1_000_000L))
        assertFalse(dirtyClaimRetryDue(1_000_000L, 1_000_001L))
        assertFalse(dirtyClaimRetryDue(1_000_000L, 1_059_999L))
        assertTrue(dirtyClaimRetryDue(1_000_000L, 1_060_000L))
        assertTrue(dirtyClaimRetryDue(1_000_000L, 2_000_000L))
        assertFalse(dirtyClaimRetryDue(2_000_000L, 1_000_000L))
        assertTrue(shouldLogClaimCommitFailure(wasDirty = false))
        assertFalse(shouldLogClaimCommitFailure(wasDirty = true))
    }
}
