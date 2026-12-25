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

    @Test
    fun `hitungan summary dibandingkan per komponen bukan hash gabungan`() {
        // Issue #2585: hash 31 gabungan bertabrakan antar kombinasi
        // (32 active+0 paused == 31 active+31 paused) sehingga kartu
        // summary menampilkan angka lama.
        val found = SourceLocator.findSource(
            "src/main/java/com/tasirin/httpdownloadmanager/MainActivity.kt"
        )
        assertTrue("MainActivity.kt tidak ditemukan", found != null)
        val src = found!!.readText()
        assertTrue(src.contains("active == lastShownActive && paused == lastShownPaused"))
        assertTrue(src.contains("done == lastShownDone && failed == lastShownFailed"))
        assertTrue(!src.contains("lastToolbarSig"))
    }

    @Test
    fun `empty view mengikuti lebar jendela bukan 320dp tetap`() {
        // Issue #2589: lebar tetap terpotong di split-screen sempit.
        val found = SourceLocator.findSource(
            "src/main/res/layout/activity_main.xml"
        )
        assertTrue("activity_main.xml tidak ditemukan", found != null)
        val xml = found!!.readText()
        val start = xml.indexOf("android:id=\"@+id/empty_view\"")
        assertTrue(start >= 0)
        val block = xml.substring(start, xml.indexOf(">", start))
        assertTrue(block.contains("android:layout_width=\"match_parent\""))
        assertTrue(!block.contains("320dp"))
    }

    @Test
    fun `ringkasan fatal meredaksi sebelum memotong`() {
        // Issue #2691: take(160) sebelum redaksi membelah token
        // di batas potong dan fragmennya tampil di layar fatal.
        val found = SourceLocator.findSource(
            "src/main/java/com/tasirin/httpdownloadmanager/MainActivity.kt"
        )
        assertTrue("MainActivity.kt tidak ditemukan", found != null)
        val src = found!!.readText()
        val start = src.indexOf("private fun fatalSummary")
        assertTrue(start >= 0)
        val body = src.substring(start, src.indexOf("\n    }", start))
        assertTrue(body.contains("CrashLog.capRedactedLogMessage(firstLine, 160)"))
        assertTrue(!body.contains(".take(160)"))
    }

    @Test
    fun `kolektor daftar hanya bekerja saat started`() {
        // Issue #2767: kolektor items di lifecycleScope polos
        // tetap membayar perbandingan tampil/submitRows/toolbar saat
        // activity STOPPED; wajib repeatOnLifecycle STARTED,
        // dan job trailing/empty-gate ikut scope kolektor agar
        // ikut batal saat berhenti.
        val found = SourceLocator.findSource(
            "src/main/java/com/tasirin/httpdownloadmanager/MainActivity.kt"
        )
        assertTrue("MainActivity.kt tidak ditemukan", found != null)
        val src = found!!.readText()
        val repeat = src.indexOf(
            "repeatOnLifecycle(Lifecycle.State.STARTED)"
        )
        val collect = src.indexOf("App.engine.items.collect")
        assertTrue(repeat >= 0 && collect > repeat)
        assertTrue(src.contains("trailingSubmitJob = collectScope.launch"))
        assertTrue(src.contains("emptyGateJob = collectScope.launch"))
    }
}
