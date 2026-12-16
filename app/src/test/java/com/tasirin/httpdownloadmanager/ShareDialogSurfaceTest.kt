package com.tasirin.httpdownloadmanager

import org.junit.Assert.assertTrue
import org.junit.Test

/** Dialog share (autoProbe=false) tetap menampilkan badge + tombol
 *  Web Extract tanpa probe jaringan (issue #2305). */
class ShareDialogSurfaceTest {

    @Test
    fun `cabang autoProbe false mengatur permukaan sosial lokal`() {
        val found = SourceLocator.findSource(
            "src/main/java/com/tasirin/httpdownloadmanager/MainActivity.kt"
        )
        assertTrue(found != null)
        val src = found!!.readText()
        val branch = src.indexOf("if (autoProbe) {")
        assertTrue(branch >= 0)
        val body = src.substring(branch, branch + 900)
        assertTrue(body.contains("setPlatformBadge(target)"))
        assertTrue(body.contains("btnWebExtract.isVisible"))
        assertTrue(body.contains("isHentaiHavenUrl(target)"))
    }

    @Test
    fun `jalur WebExtract menilai hasil admission`() {
        // Issue #2306: tak ada addDownload polos yang hasilnya dibuang.
        val found = SourceLocator.findSource(
            "src/main/java/com/tasirin/httpdownloadmanager/MainActivity.kt"
        )
        val src = found!!.readText()
        assertTrue(!src.contains("App.engine.addDownload("))
        assertTrue(src.contains("result is AddDownloadResult.Added"))
    }

    @Test
    fun `shortcut add selalu ditangani sesudah proses mati`() {
        // Issue #2307.
        assertTrue(shouldHandleIncomingIntent(true, true, null, "x"))
        assertTrue(shouldHandleIncomingIntent(false, false, null, null))
        assertTrue(!shouldHandleIncomingIntent(true, false, "a", "a"))
        assertTrue(shouldHandleIncomingIntent(true, false, "b", "a"))
    }
}
