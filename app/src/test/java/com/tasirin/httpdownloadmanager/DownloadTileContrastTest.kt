package com.tasirin.httpdownloadmanager

import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.pow

/**
 * Kontras ikon putih di petak tipe berkas (issue #2486): ambang
 * non-teks 3:1. Petak APK ikut dinilai (issue #2514): tint ikonnya
 * memang dimatikan di DownloadAdapter, tetapi badan robot vektornya
 * tetap putih sehingga ambang yang sama berlaku.
 */
class DownloadTileContrastTest {

    private fun luminance(hex: String): Double {
        fun channel(v: Int): Double {
            val c = v / 255.0
            return if (c <= 0.03928) c / 12.92 else ((c + 0.055) / 1.055).pow(2.4)
        }
        val r = channel(hex.substring(1, 3).toInt(16))
        val g = channel(hex.substring(3, 5).toInt(16))
        val b = channel(hex.substring(5, 7).toInt(16))
        return 0.2126 * r + 0.7152 * g + 0.0722 * b
    }

    @Test
    fun `semua petak berkas berikon putih lolos 3 banding 1`() {
        val found = SourceLocator.findSource("src/main/res/values/colors.xml")
        assertTrue("colors.xml tidak ditemukan", found != null)
        val xml = found!!.readText()
        val tiles = listOf(
            "tile_apk_start", "tile_video_start", "tile_audio_start",
            "tile_image_start",
            "tile_archive_start", "tile_doc_start", "tile_generic_start"
        )
        for (name in tiles) {
            val match = Regex("""name="$name">(#[0-9A-Fa-f]{6})<""").find(xml)
            assertTrue("$name tidak ditemukan di colors.xml", match != null)
            val hex = match!!.groupValues[1]
            // Ikon putih #FFFFFF: rasio = 1,05 / (luminansi + 0,05).
            val ratio = 1.05 / (luminance(hex) + 0.05)
            assertTrue("$name $hex hanya $ratio:1 terhadap putih", ratio >= 3.0)
        }
    }
}
