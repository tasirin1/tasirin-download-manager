package com.tasirin.httpdownloadmanager

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Penjaga struktural warna teks butir daftar dialog (issue #1848).
 *
 * Layout bawaan setItems AppCompat membaca
 * ?attr/textColorAlertDialogListItem — atribut yang tidak pernah di-set
 * tema aplikasi, sehingga ter-resolve dari induk gelap Theme.AppCompat
 * menjadi putih dan tak terbaca di atas panel dialog yang terang.
 * Yang dijaga di sini: kedua dialog daftar memakai layout eksplisit
 * item_dialog_list yang mengunci warna ke text_primary, dan tidak ada
 * lagi pemakaian setItems di keduanya (pemakaian baru akan mewarisi
 * bug yang sama).
 */
class DialogListItemTest {

    // Buang komentar baris saja (pola ExtraFolderPickerWiringTest).
    private fun stripLineComments(src: String): String =
        src.lines().joinToString("\n") { line ->
            val idx = line.indexOf("//")
            if (idx >= 0) line.substring(0, idx) else line
        }

    private fun source(rel: String): String {
        val found = SourceLocator.findSource(rel)
        assertTrue("$rel tidak ditemukan", found != null)
        return found!!.readText()
    }

    private fun dialogItemLayout(): String =
        source("src/main/res/layout/item_dialog_list.xml")

    @Test
    fun `layout butir dialog mengunci warna teks ke text_primary`() {
        val xml = dialogItemLayout()
        assertTrue(xml.contains("android:id=\"@android:id/text1\""))
        assertTrue(xml.contains("android:textColor=\"@color/text_primary\""))
        assertFalse(xml.contains("textColorAlertDialogListItem"))
    }

    @Test
    fun `dialog pilih volume memakai adapter layout eksplisit`() {
        val src = stripLineComments(
            source("src/main/java/com/tasirin/httpdownloadmanager/SettingsActivity.kt")
        )
        assertTrue(src.contains("R.layout.item_dialog_list"))
        assertTrue(src.contains(".setAdapter("))
        assertFalse(src.contains(".setItems("))
    }

    @Test
    fun `dialog opsi item memakai adapter layout eksplisit`() {
        val src = stripLineComments(
            source("src/main/java/com/tasirin/httpdownloadmanager/MainActivity.kt")
        )
        assertTrue(src.contains("R.layout.item_dialog_list"))
        assertTrue(src.contains(".setAdapter("))
        assertFalse(src.contains(".setItems("))
    }
}
