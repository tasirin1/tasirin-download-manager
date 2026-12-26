package com.tasirin.httpdownloadmanager.util

import com.tasirin.httpdownloadmanager.SourceLocator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pengunci cap User-Agent kustom (issue #1973).
 *
 * Kolom User-Agent kustom dulu tanpa batas panjang: UA sepanjang apa
 * pun tersimpan mentah ke prefs dan dipakai sebagai header request.
 * Kini nilai dipotong 512 karakter di jalur simpan (`setUserAgent`),
 * nilai warisan yang sudah tersimpan ikut dipangkas saat dibaca
 * (`getUserAgent`), dan kolom EditText dibatasi `maxLength=512`
 * supaya pengguna langsung melihat ketikannya berhenti di batas.
 * `StoragePrefs` butuh Context sehingga jalur ini tak bisa diuji unit
 * tanpa Robolectric (yang tidak dipakai repo ini) — yang dijaga di
 * sini, mengikuti preseden `StoragePrefsCommitTest`, adalah POSISI dan
 * BENTUK capnya di sumber.
 */
class UserAgentCapTest {

    private fun prefsSource(): String {
        val rel = "src/main/java/com/tasirin/httpdownloadmanager/util/StoragePrefs.kt"
        val found = SourceLocator.findSource(rel)
        assertTrue("StoragePrefs.kt tidak ditemukan", found != null)
        return found!!.readText()
    }

    private fun settingsLayout(): String {
        val rel = "src/main/res/layout/activity_settings.xml"
        val found = SourceLocator.findSource(rel)
        assertTrue("activity_settings.xml tidak ditemukan", found != null)
        return found!!.readText()
    }

    @Test
    fun `cap User-Agent 512 karakter di simpan dan baca`() {
        val src = prefsSource()
        assertTrue(src.contains("MAX_USER_AGENT_LENGTH = 512"))
        // Jalur simpan memotong, bukan menyimpan mentah.
        assertTrue(src.contains("sanitizeUserAgent(value)"))
        // Jalur baca memangkas nilai warisan yang tersimpan sebelum cap.
        assertTrue(src.contains(".take(MAX_USER_AGENT_LENGTH)"))
        assertTrue(src.contains("sanitizeUserAgent("))
    }

    @Test
    fun `kolom User-Agent kustom dibatasi maxLength 512`() {
        val layout = settingsLayout()
        val editStart = layout.indexOf("@+id/edit_user_agent")
        assertTrue(editStart >= 0)
        // maxLength harus berada di blok EditText yang sama (sebelum
        // penutup tag), bukan di kolom lain.
        val editEnd = layout.indexOf("/>", editStart)
        assertTrue(editEnd > editStart)
        assertTrue(layout.substring(editStart, editEnd).contains("android:maxLength=\"512\""))
    }

    @Test
    fun `User-Agent multi-baris dibersihkan dari CRLF dan kontrol`() {
        assertEquals(
            "Mozilla/5.0 X-Injected: 1",
            StoragePrefs.sanitizeUserAgent("Mozilla/5.0\r\nX-Injected: 1")
        )
        assertEquals("AB", StoragePrefs.sanitizeUserAgent(" A\u0000B\t "))
        assertEquals(
            512,
            StoragePrefs.sanitizeUserAgent("x".repeat(600)).length
        )
        // Issue #2963: non-ASCII dibuang sebelum plafon, jadi
        // tak ada lemparan platform dan tak ada surrogate yatim.
        assertEquals(
            "Mozill /5.0",
            StoragePrefs.sanitizeUserAgent("Mozill\u00E9 \uD83D\uDE00/5.0")
        )
        assertEquals(
            "x".repeat(511) + "y",
            StoragePrefs.sanitizeUserAgent(
                "x".repeat(511) + "\uD83D\uDE00y"
            )
        )
    }
}
