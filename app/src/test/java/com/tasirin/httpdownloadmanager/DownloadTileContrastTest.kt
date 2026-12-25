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

    @Test
    fun `teks kartu tetap lolos AA di atas cucian fokus`() {
        // Issue #2519: cucian fokus aksen 33% di atas kartu putih
        // menurunkan teks sekunder 12sp ke 3,72:1 (dan teks
        // speed/error/checksum di bawah 4,5:1). Cucian kini 10%;
        // kompositnya dihitung dari hex persis colors.xml dan
        // semua warna teks kartu wajib >= 4,5:1 di atasnya.
        val found = SourceLocator.findSource("src/main/res/values/colors.xml")
        assertTrue("colors.xml tidak ditemukan", found != null)
        val xml = found!!.readText()
        fun hexOf(name: String): String {
            val match = Regex("""name="$name">(#(?:[0-9A-Fa-f]{6}|[0-9A-Fa-f]{8}))<""")
                .find(xml)
            assertTrue("$name tidak ditemukan di colors.xml", match != null)
            return match!!.groupValues[1]
        }
        val wash = hexOf("accent_alpha_10")
        assertTrue("cucian fokus harus ber-alpha", wash.length == 9)
        val alpha = wash.substring(1, 3).toInt(16) / 255.0
        val fill = hexOf("home_glass_fill")
        fun composite(channel: Int): Int {
            val fg = wash.substring(3 + channel * 2, 5 + channel * 2).toInt(16)
            val bg = fill.substring(1 + channel * 2, 3 + channel * 2).toInt(16)
            return Math.round(alpha * fg + (1 - alpha) * bg).toInt()
        }
        val bgHex = "#%02X%02X%02X".format(composite(0), composite(1), composite(2))
        val bgLum = luminance(bgHex)
        for (name in listOf(
            "home_text_secondary", "home_stat_active",
            "home_error", "home_prog_done"
        )) {
            val ratio = (luminance(hexOf(name)) + 0.05) / (bgLum + 0.05)
            val fixed = if (ratio >= 1.0) ratio else 1.0 / ratio
            assertTrue("$name hanya $fixed:1 di atas cucian fokus $bgHex", fixed >= 4.5)
        }
        // Drawable kartu wajib memakai cucian tipis itu di kedua
        // keadaan, bukan token pekat lama.
        val card = SourceLocator.findSource(
            "src/main/res/drawable/bg_home_card.xml"
        )
        assertTrue("bg_home_card.xml tidak ditemukan", card != null)
        val cardXml = card!!.readText()
        assertTrue(cardXml.split("@color/accent_alpha_10").size >= 3)
        assertTrue(!cardXml.contains("accent_alpha_33"))
        assertTrue(!cardXml.contains("accent_alpha_20"))
    }
}
