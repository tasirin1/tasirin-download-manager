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
}
