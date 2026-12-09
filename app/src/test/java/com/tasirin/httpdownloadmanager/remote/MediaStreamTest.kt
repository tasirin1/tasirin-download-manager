package com.tasirin.httpdownloadmanager.remote

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.ByteArrayInputStream

class MediaStreamTest {

    @Test
    fun streamMedia_namaNonAsciiPakaiFallbackRfc5987() {
        ByteArrayInputStream(ByteArray(4)).use { input ->
            val response = streamMedia(
                name = "video \"baru\" é.mp4",
                mime = "video/mp4",
                input = input,
                total = 4L,
                rangeHeader = null,
                download = true
            )
            val header = response.getHeader("Content-Disposition")
            assertTrue(header!!.startsWith("attachment; filename=\"video _baru_ _.mp4\""))
            assertTrue(header.contains("filename*=UTF-8''video%20%22baru%22%20%C3%A9.mp4"))
        }
    }

    @Test
    fun streamMedia_htmlSelaluAttachmentWalauDownloadFalse() {
        // Issue #1684 + T7 (stored XSS, keputusan pemilik: paksa
        // download): /file/ tanpa ?dl=1 (download=false) dulu meng-serve
        // .html inline sebagai text/html di origin remote — skrip di
        // dalamnya berjalan dengan hak origin itu.
        ByteArrayInputStream(ByteArray(25)).use { input ->
            val response = streamMedia(
                name = "x.html",
                mime = "text/html",
                input = input,
                total = 25L,
                rangeHeader = null,
                download = false
            )
            val header = response.getHeader("Content-Disposition")
            assertTrue(header!!.startsWith("attachment;"))
        }
        // Varian huruf besar MIME ikut dipaksa (pemanggil lain bisa
        // mengoper "Text/HTML").
        ByteArrayInputStream(ByteArray(25)).use { input ->
            val response = streamMedia(
                name = "x.html",
                mime = "Text/HTML",
                input = input,
                total = 25L,
                rangeHeader = null,
                download = false
            )
            assertTrue(response.getHeader("Content-Disposition")!!.startsWith("attachment;"))
        }
        // Bukan over-broad: video tanpa download tetap inline.
        ByteArrayInputStream(ByteArray(4)).use { input ->
            val response = streamMedia(
                name = "film.mp4",
                mime = "video/mp4",
                input = input,
                total = 4L,
                rangeHeader = null,
                download = false
            )
            assertTrue(response.getHeader("Content-Disposition")!!.startsWith("inline;"))
        }
    }

    @Test
    fun streamMedia_xmlSelaluAttachmentWalauDownloadFalse() {
        // Issue #1736 (susulan E17 #1684, kelas stored XSS yang sama):
        // /file/ tanpa ?dl=1 (download=false) dulu meng-serve .xml
        // inline sebagai application/xml di origin remote — XSLT/XHTML
        // tertanam berpotensi mengeksekusi skrip dengan hak origin itu.
        ByteArrayInputStream(ByteArray(25)).use { input ->
            val response = streamMedia(
                name = "x.xml",
                mime = "application/xml",
                input = input,
                total = 25L,
                rangeHeader = null,
                download = false
            )
            val header = response.getHeader("Content-Disposition")
            assertTrue(header!!.startsWith("attachment;"))
        }
        // Varian huruf besar MIME ikut dipaksa (pemanggil lain bisa
        // mengoper "Application/XML").
        ByteArrayInputStream(ByteArray(25)).use { input ->
            val response = streamMedia(
                name = "x.xml",
                mime = "Application/XML",
                input = input,
                total = 25L,
                rangeHeader = null,
                download = false
            )
            assertTrue(response.getHeader("Content-Disposition")!!.startsWith("attachment;"))
        }
        // Tindak lanjut #1736: jalur u: mengoper meta.mime dari
        // ContentResolver.getType, yang bisa melaporkan text/xml untuk
        // URI .xml — MIME itu ikut dipaksa attachment.
        ByteArrayInputStream(ByteArray(25)).use { input ->
            val response = streamMedia(
                name = "x.xml",
                mime = "text/xml",
                input = input,
                total = 25L,
                rangeHeader = null,
                download = false
            )
            assertTrue(response.getHeader("Content-Disposition")!!.startsWith("attachment;"))
        }
        // Bukan over-broad: video tanpa download tetap inline.
        ByteArrayInputStream(ByteArray(4)).use { input ->
            val response = streamMedia(
                name = "film.mp4",
                mime = "video/mp4",
                input = input,
                total = 4L,
                rangeHeader = null,
                download = false
            )
            assertTrue(response.getHeader("Content-Disposition")!!.startsWith("inline;"))
        }
    }

    @Test
    fun streamMedia_svgXhtmlSelaluAttachmentWalauDownloadFalse() {
        // Issue #1858 (susulan #1684/#1736, kelas stored XSS yang sama):
        // jalur u: mengoper meta.mime dari ContentResolver.getType, yang
        // bisa melaporkan image/svg+xml untuk .svg dan
        // application/xhtml+xml untuk .xhtml — keduanya inline
        // mengeksekusi skrip di origin remote seperti .html/.xml.
        ByteArrayInputStream(ByteArray(25)).use { input ->
            val response = streamMedia(
                name = "x.svg",
                mime = "image/svg+xml",
                input = input,
                total = 25L,
                rangeHeader = null,
                download = false
            )
            assertTrue(response.getHeader("Content-Disposition")!!.startsWith("attachment;"))
        }
        // Varian huruf besar MIME ikut dipaksa.
        ByteArrayInputStream(ByteArray(25)).use { input ->
            val response = streamMedia(
                name = "x.svg",
                mime = "Image/SVG+XML",
                input = input,
                total = 25L,
                rangeHeader = null,
                download = false
            )
            assertTrue(response.getHeader("Content-Disposition")!!.startsWith("attachment;"))
        }
        ByteArrayInputStream(ByteArray(25)).use { input ->
            val response = streamMedia(
                name = "x.xhtml",
                mime = "application/xhtml+xml",
                input = input,
                total = 25L,
                rangeHeader = null,
                download = false
            )
            assertTrue(response.getHeader("Content-Disposition")!!.startsWith("attachment;"))
        }
        // Bukan over-broad: gambar biasa tanpa download tetap inline.
        ByteArrayInputStream(ByteArray(4)).use { input ->
            val response = streamMedia(
                name = "foto.png",
                mime = "image/png",
                input = input,
                total = 4L,
                rangeHeader = null,
                download = false
            )
            assertTrue(response.getHeader("Content-Disposition")!!.startsWith("inline;"))
        }
    }

    @Test
    fun streamMedia_mimeBerparameterDanDialekXmlSelaluAttachment() {
        // Issue #1951 (susulan #1684/#1736/#1858, kelas stored XSS yang
        // sama): persamaan eksak di MediaStream dulu lolos bila provider
        // melaporkan MIME berparameter ("text/html; charset=utf-8") atau
        // dialek XML lain ("application/rss+xml", "application/atom+xml")
        // — keduanya berpotensi mengeksekusi skrip inline di origin
        // remote. Kini parameter dikupas dan keluarga "+xml" dipaksa.
        val paksa = listOf(
            "text/html; charset=utf-8",
            "TEXT/HTML; CHARSET=UTF-8",
            "application/xml; charset=utf-8",
            "text/xml; charset=utf-8",
            "image/svg+xml; charset=utf-8",
            "application/xhtml+xml; charset=utf-8",
            "application/rss+xml",
            "application/atom+xml",
            "application/rss+xml; charset=utf-8"
        )
        for (m in paksa) {
            ByteArrayInputStream(ByteArray(25)).use { input ->
                val response = streamMedia(
                    name = "x",
                    mime = m,
                    input = input,
                    total = 25L,
                    rangeHeader = null,
                    download = false
                )
                assertTrue(
                    "MIME $m harus attachment",
                    response.getHeader("Content-Disposition")!!.startsWith("attachment;")
                )
            }
        }
        // Bukan over-broad: parameter saja tak memaksa — teks polos
        // berparameter dan video berparameter tetap inline.
        val tetapInline = listOf(
            "text/plain; charset=utf-8",
            "video/mp4; codecs=\"avc1\"",
            "application/octet-stream",
            "application/json; charset=utf-8",
            "image/png"
        )
        for (m in tetapInline) {
            ByteArrayInputStream(ByteArray(4)).use { input ->
                val response = streamMedia(
                    name = "x",
                    mime = m,
                    input = input,
                    total = 4L,
                    rangeHeader = null,
                    download = false
                )
                assertTrue(
                    "MIME $m harus tetap inline",
                    response.getHeader("Content-Disposition")!!.startsWith("inline;")
                )
            }
        }
    }

    @Test
    fun zipRangeStartOf_unitTidakPekaHuruf() {
        // Issue #1417: ekspektasi dibuktikan port-1417.py (port 1:1).
        assertEquals(-1L, zipRangeStartOf(null))
        assertEquals(5000L, zipRangeStartOf("bytes=5000-"))
        assertEquals(5000L, zipRangeStartOf("Bytes=5000-"))
        assertEquals(1048576L, zipRangeStartOf("BYTES=1048576-2048"))
        assertEquals(42L, zipRangeStartOf("bYtEs=42-"))
    }

    @Test
    fun zipRangeStartOf_bentukDariAwal() {
        assertEquals(0L, zipRangeStartOf("bytes=0-"))
        assertEquals(0L, zipRangeStartOf("bytes=-500"))
        assertEquals(0L, zipRangeStartOf("items=500-"))
        assertEquals(0L, zipRangeStartOf("bytes=abc-"))
        assertEquals(0L, zipRangeStartOf(""))
        assertEquals(0L, zipRangeStartOf("bytes="))
        assertEquals(42L, zipRangeStartOf(" bytes=42- "))
        assertEquals(500L, zipRangeStartOf("bytes= 500 -"))
    }

    @Test
    fun parseRange_awalSampaiAkhir() {
        assertEquals(0L to 99L, parseRange("bytes=0-99", 1000))
        assertEquals(500L to 999L, parseRange("bytes=500-", 1000))
    }

    @Test
    fun parseRange_sufiks() {
        assertEquals(900L to 999L, parseRange("bytes=-100", 1000))
    }

    @Test
    fun parseRange_tidakValid_null() {
        assertNull(parseRange(null, 1000))
        assertNull(parseRange("", 1000))
        assertNull(parseRange("bytes=x-y", 1000))
        assertNull(parseRange("bytes=0-99,200-299", 1000))
        assertNull(parseRange("bytes=0-99", 0))
    }

    @Test
    fun parseRange_akhirSebelumAwal_null() {
        assertNull(parseRange("bytes=5-3", 1000))
        assertNull(parseRange("bytes=999-100", 1000))
    }

    @Test
    fun parseRange_akhirLewatTotal_dipotong() {
        assertEquals(900L to 999L, parseRange("bytes=900-1500", 1000))
    }

    @Test
    fun parseRange_komponenOverflowLong() {
        // Awal yang meluap Long tak terpenuhi (null -> 416), BUKAN
        // ditafsir sebagai sufiks 5 byte terakhir (issue #933).
        assertNull(parseRange("bytes=99999999999999999999999999-5", 1000))
        // Panjang sufiks yang meluap berarti >= total: seluruh berkas.
        assertEquals(
            0L to 999L,
            parseRange("bytes=-99999999999999999999999999", 1000)
        )
        // Akhir yang meluap tetap dijepit ke ujung berkas.
        assertEquals(
            5L to 999L,
            parseRange("bytes=5-99999999999999999999999999", 1000)
        )
    }
}
