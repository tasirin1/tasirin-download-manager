package com.tasirin.httpdownloadmanager

import org.junit.Assert.assertTrue
import org.junit.Test

/** Logo toolbar layar utama bukan tombol mati (issue #2518). */
class MainToolbarLogoTest {

    @Test
    fun `logo toolbar memakai app logo bukan navigationIcon`() {
        // navigationIcon memasang ImageButton focusable tanpa aksi
        // dan tanpa label: satu perhentian D-pad mati dan tombol
        // tanpa nama di TalkBack. app:logo hanya gambar dekoratif.
        val found = SourceLocator.findSource(
            "src/main/res/layout/activity_main.xml"
        )
        assertTrue("activity_main.xml tidak ditemukan", found != null)
        val xml = found!!.readText()
        assertTrue(xml.contains("app:logo=\"@drawable/ic_topbar_logo\""))
        assertTrue(xml.contains("app:logoDescription=\"@null\""))
        assertTrue(!xml.contains("app:navigationIcon"))
    }
}
