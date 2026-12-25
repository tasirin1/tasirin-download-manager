package com.tasirin.httpdownloadmanager

import org.junit.Assert.assertTrue
import org.junit.Test

/** Dialog Add Download: isi tengah digulir, tombol terpaku (issue #2481). */
class AddDownloadDialogTest {

    private fun layout(): String {
        val found = SourceLocator.findSource(
            "src/main/res/layout/dialog_add_download.xml"
        )
        assertTrue("dialog_add_download.xml tidak ditemukan", found != null)
        return found!!.readText()
    }

    private fun mainSource(): String {
        val found = SourceLocator.findSource(
            "src/main/java/com/tasirin/httpdownloadmanager/MainActivity.kt"
        )
        assertTrue("MainActivity.kt tidak ditemukan", found != null)
        return found!!.readText()
    }

    @Test
    fun `seksi advanced di dalam ScrollView dan tombol di luarnya`() {
        val xml = layout()
        val scrollOpen = xml.indexOf("<ScrollView")
        val advanced = xml.indexOf("@+id/advanced_section")
        val scrollClose = xml.indexOf("</ScrollView>")
        val buttons = xml.indexOf("@+id/btn_download")
        assertTrue(scrollOpen >= 0 && advanced > scrollOpen)
        assertTrue(scrollClose > advanced)
        // Baris tombol sesudah penutup ScrollView: tetap terpaku dan
        // terjangkau walau isi tengah digulir.
        assertTrue(buttons > scrollClose)
    }

    @Test
    fun `tinggi ScrollView diplafon dari tinggi layar`() {
        val src = mainSource()
        assertTrue(src.contains("R.id.add_download_scroll"))
        assertTrue(src.contains("addScrollCap"))
        assertTrue(src.contains("displayMetrics.heightPixels"))
    }

    @Test
    fun `plafon gulir dihitung ulang di dalam listener layout`() {
        // Issue #2511: activity tidak dibuat ulang saat rotasi
        // (configChanges), jadi plafon yang dihitung sekali sebelum
        // listener terpasang basi sesudah portrait diputar ke
        // landscape. Perhitungan plafon wajib berada SESUDAH
        // addOnLayoutChangeListener agar tiap layout memakai tinggi
        // layar terkini.
        val src = mainSource()
        val listener = src.indexOf("addScrollContent.addOnLayoutChangeListener")
        val cap = src.indexOf("val addScrollCap")
        assertTrue(listener >= 0 && cap > listener)
    }

    @Test
    fun `toggle advanced focusable dan mengumumkan statusnya`() {
        // Issue #2483: tanpa focusable eksplisit D-pad API 23-25
        // melewati toggle; status buka/tutup wajib ada di
        // contentDescription, bukan hanya arah chevron.
        val xml = layout()
        val toggle = xml.indexOf("@+id/advanced_toggle")
        assertTrue(toggle >= 0)
        val block = xml.substring(toggle, xml.indexOf(">", toggle))
        assertTrue(block.contains("android:clickable=\"true\""))
        assertTrue(block.contains("android:focusable=\"true\""))
        assertTrue(block.contains("advanced_options_collapsed"))
        val src = mainSource()
        assertTrue(src.contains("R.string.advanced_options_expanded"))
        assertTrue(src.contains("R.string.advanced_options_collapsed"))
    }

    @Test
    fun `password unduhan tidak di-trim`() {
        // Issue #2485: spasi ujung password bisa sah; username
        // tetap di-trim, password dibaca persis seperti diketik.
        val src = mainSource()
        assertTrue(src.contains("val password = passwordInput.text?.toString().orEmpty()"))
        assertTrue(!src.contains("passwordInput.text?.toString()?.trim()"))
    }
}
