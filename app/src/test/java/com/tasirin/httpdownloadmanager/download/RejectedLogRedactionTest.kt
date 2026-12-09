package com.tasirin.httpdownloadmanager.download

import com.tasirin.httpdownloadmanager.SourceLocator
import com.tasirin.httpdownloadmanager.remote.ServerSecurity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Uji pengunci issue #2039: baris log penolakan addDownload tak boleh
 * mencetak URL mentah — URL bertanda tangan (token query / userinfo /
 * fragmen) harus lewat ServerSecurity.redactUrlForLog dulu.
 *
 * Jalur produksi (App.logEvent) tak bisa dieksekusi di unit test JVM,
 * jadi yang dikunci adalah titik panggilnya di sumber — mengikuti
 * preseden StagingNoFollowTest (#1892): baris `DOWNLOAD REJECTED`
 * yang membawa alasan penolakan wajib memakai redactUrlForLog, dan
 * tak satu pun baris penolakan boleh memuat `($cleanUrl)` mentah.
 * Perilaku redaktornya sendiri sudah terkunci di ServerSecurityTest;
 * di sini ditambah satu asersi skenario issue (URL duplikat bertanda
 * tangan) agar efek perbaikannya terbaca langsung.
 */
class RejectedLogRedactionTest {

    private fun engineSource(): String {
        val rel = "src/main/java/com/tasirin/httpdownloadmanager/download/DownloadEngine.kt"
        val found = SourceLocator.findSource(rel)
        assertTrue(
            "DownloadEngine.kt tidak ditemukan (user.dir=" +
                "${System.getProperty("user.dir")})",
            found != null
        )
        return found!!.readText()
    }

    @Test
    fun `baris penolakan memakai redactUrlForLog bukan URL mentah`() {
        val rejectedLines = engineSource().lines()
            .filter { it.contains("DOWNLOAD REJECTED") }
        assertTrue("tidak ada baris DOWNLOAD REJECTED di DownloadEngine", rejectedLines.isNotEmpty())
        // Tak satu pun baris penolakan boleh mencetak URL mentah.
        assertFalse(
            "baris penolakan masih mencetak URL mentah: $rejectedLines",
            rejectedLines.any { it.contains("(\$cleanUrl)") }
        )
        // Baris penolakan ber-alasan wajib lewat redaktor URL.
        assertTrue(
            "baris penolakan ber-alasan harus memakai redactUrlForLog(cleanUrl): $rejectedLines",
            rejectedLines.any {
                it.contains("\$why") && it.contains("redactUrlForLog(cleanUrl)")
            }
        )
    }

    @Test
    fun `skenario issue - URL duplikat bertanda tangan teredaksi`() {
        assertEquals(
            "https://cdn.example.com/f.mp4?token=<redacted>",
            ServerSecurity.redactUrlForLog(
                "https://cdn.example.com/f.mp4?token=SECRET123"
            )
        )
        assertEquals(
            "https://<redacted>@cdn.example.com/f.mp4?X-Amz-Signature=<redacted>",
            ServerSecurity.redactUrlForLog(
                "https://user:pass123@cdn.example.com/f.mp4?X-Amz-Signature=ABCDEF"
            )
        )
    }
}
