package com.tasirin.httpdownloadmanager.util

import com.tasirin.httpdownloadmanager.SourceLocator
import org.junit.Assert.assertTrue
import org.junit.Test

/** uniqueTargetFile vs symlink menggantung (issue #2291): exists()
 *  mengikuti tautan sehingga symlink menggantung tampak kosong,
 *  createNewFile gagal EEXIST. Itu tabrakan nama (lanjut sufiks),
 *  bukan direktori tak tertulisi. Os.lstat stub di JVM, jadi yang
 *  dikunci wiring call-site-nya. */
class UniqueTargetDanglingSymlinkTest {

    @Test
    fun `gagal klaim pada symlink menggantung jatuh ke sufiks unik`() {
        val found = SourceLocator.findSource(
            "src/main/java/com/tasirin/httpdownloadmanager/util/FileSaver.kt"
        )
        assertTrue("FileSaver.kt tidak ditemukan", found != null)
        val src = found!!.readText()
        val start = src.indexOf("private fun uniqueTargetFile(")
        assertTrue(start >= 0)
        val body = src.substring(start, src.indexOf("private fun uniqueDocumentName(", start))
        assertTrue(body.contains("!candidate.exists() && !isPlantedSymlink(candidate)"))
        assertTrue(body.contains("f.exists() || isPlantedSymlink(f)"))
    }
}
