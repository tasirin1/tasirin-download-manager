package com.tasirin.httpdownloadmanager.download

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FailoverMirrorsTest {

    @Test
    fun `tanpa mirror manual - daftar kosong, tak ada auto-mirror proxy`() {
        // Keputusan pemilik #1602: auto-mirror GitHub ke proxy pihak ketiga
        // dihapus — item tanpa mirrors manual tidak mendapat mirror apa pun,
        // walau URL-nya GitHub dan walau semua URL sudah gagal.
        assertTrue(failoverMirrors(emptyList()) { true }.isEmpty())
        assertTrue(failoverMirrors(emptyList()) { false }.isEmpty())
    }

    @Test
    fun `mirror manual lolos, yang sudah gagal dibuang`() {
        val manual = listOf(
            "https://mirror.example.com/a.apk",
            "https://mirror.example.com/b.apk"
        )
        assertEquals(
            listOf("https://mirror.example.com/b.apk"),
            failoverMirrors(manual) { it.endsWith("/a.apk") }
        )
        assertEquals(manual, failoverMirrors(manual) { false })
        assertTrue(failoverMirrors(manual) { true }.isEmpty())
    }
}
