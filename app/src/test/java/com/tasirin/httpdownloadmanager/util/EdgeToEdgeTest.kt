package com.tasirin.httpdownloadmanager.util

import com.tasirin.httpdownloadmanager.SourceLocator
import org.junit.Assert.assertTrue
import org.junit.Test

/** Padding XML root dipertahankan keempat sisi (issue #2562). */
class EdgeToEdgeTest {

    @Test
    fun `padding vertikal xml ditambah insets bukan ditimpa`() {
        val rel =
            "src/main/java/com/tasirin/httpdownloadmanager/util/EdgeToEdge.kt"
        val found = SourceLocator.findSource(rel)
        assertTrue("EdgeToEdge.kt tidak ditemukan", found != null)
        val src = found!!.readText()
        assertTrue(src.contains("val baseTop = root.paddingTop"))
        assertTrue(src.contains("val baseBottom = root.paddingBottom"))
        assertTrue(src.contains("baseTop + bars.top"))
        assertTrue(src.contains("baseBottom + bars.bottom"))
    }
}
