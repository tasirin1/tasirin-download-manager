package com.tasirin.httpdownloadmanager.download

import com.tasirin.httpdownloadmanager.SourceLocator
import com.tasirin.httpdownloadmanager.data.DownloadItem
import com.tasirin.httpdownloadmanager.data.DownloadState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * `limit_priority` untuk id tak dikenal membalas `ok:true` padahal
 * tidak ada yang berubah (issue #2057).
 *
 * `setLimitAndPriority` dulu mengembalikan `Unit` dan memanggil
 * `updateItem`, yang mengembalikan null bila `indexOfFirst` < 0 —
 * seluruh rantai jadi no-op diam-diam, lalu `runAction` jatuh ke
 * `ok:true` di akhir fungsi. Kini engine mengembalikan Boolean
 * (false bila id tak dikenal) dan cabang `limit_priority` membalas
 * `ok:false` seperti lima aksi lain (`pause`/`resume`/`cancel`/
 * `delete`/`rename`).
 *
 * Engine butuh Context sehingga tak bisa diinstansiasi di tes JVM
 * tanpa Robolectric (yang tidak dipakai repo ini). Yang dikunci di
 * sini: (1) semantik cari-atau-null + penyalinan lewat helper murni
 * `applyLimitAndPriority`, cermin dari keputusan yang dipakai
 * `setLimitAndPriority` di atas `updateItem`; (2) secara struktural,
 * cabang `limit_priority` di `HttpControlServer` benar-benar memeriksa
 * nilai balik Boolean itu sebelum membalas `ok:true` — mengikuti
 * preseden `ShareTokenRevokeTest`.
 */
class LimitPriorityUnknownIdTest {

    private fun item(id: String, speed: Int = 0, priority: Int = 0) = DownloadItem(
        id = id,
        url = "https://contoh.test/f.bin",
        fileName = "f.bin",
        state = DownloadState.PENDING,
        bytesDownloaded = 0,
        totalBytes = 100,
        speedLimitKbps = speed,
        priority = priority
    )

    @Test
    fun `id tak dikenal - null`() {
        assertNull(applyLimitAndPriority(listOf(item("a")), "tak-ada", 512, 1))
        assertNull(applyLimitAndPriority(emptyList(), "tak-ada", 512, 1))
    }

    @Test
    fun `id dikenal - limit dan prioritas berubah`() {
        val items = listOf(item("a", speed = 0, priority = 0), item("b", speed = 100, priority = -1))
        val updated = applyLimitAndPriority(items, "b", 512, 1)
            ?: fail("id dikenal harus ketemu")
        // Hanya item target yang berubah; item lain dan daftar asal utuh.
        assertEquals(0, updated[0].speedLimitKbps)
        assertEquals(0, updated[0].priority)
        assertEquals(512, updated[1].speedLimitKbps)
        assertEquals(1, updated[1].priority)
        assertEquals(100, items[1].speedLimitKbps)
        assertEquals(-1, items[1].priority)
    }

    @Test
    fun `id dikenal - nilai sama tetap ketemu`() {
        // updateItem mengembalikan item lama (bukan null) bila copy
        // sama persis; cerminnya di sini juga tak boleh null — menulis
        // balik nilai yang sama tetap "ditemukan", bukan no-op tak dikenal.
        val updated = applyLimitAndPriority(listOf(item("a", speed = 512, priority = 1)), "a", 512, 1)
            ?: fail("id dikenal harus ketemu")
        assertEquals(512, updated[0].speedLimitKbps)
        assertEquals(1, updated[0].priority)
    }

    @Test
    fun `cabang limit_priority memeriksa nilai balik engine`() {
        val source = SourceLocator.findSource(
            "src/main/java/com/tasirin/httpdownloadmanager/remote/HttpControlServer.kt"
        )?.readText() ?: error("HttpControlServer.kt tidak ditemukan")
        val branch = source.substringAfter("\"limit_priority\" -> {")
            .substringBefore("\"pause_all\" ->")
        assertTrue(
            "cabang limit_priority harus memeriksa nilai balik setLimitAndPriority",
            branch.contains("if (!App.engine.setLimitAndPriority(id, speed, priority))")
        )
        assertTrue(
            "cabang limit_priority harus membalas ok:false bila engine false",
            branch.contains("put(\"ok\", false)")
        )
    }
}
