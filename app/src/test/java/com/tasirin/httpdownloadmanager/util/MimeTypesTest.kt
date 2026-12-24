package com.tasirin.httpdownloadmanager.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MimeTypesTest {

    @Test
    fun `forFile - ekstensi dikenal`() {
        assertEquals("application/vnd.android.package-archive", MimeTypes.forFile("app.apk"))
        assertEquals("application/pdf", MimeTypes.forFile("dokumen.pdf"))
        assertEquals("video/mp4", MimeTypes.forFile("video.mp4"))
        assertEquals("video/x-matroska", MimeTypes.forFile("film.mkv"))
        assertEquals("video/mp2t", MimeTypes.forFile("stream.ts"))
        assertEquals("video/mp2t", MimeTypes.forFile("bluray.m2ts"))
        assertEquals("image/jpeg", MimeTypes.forFile("foto.JPG"))
        assertEquals("text/plain", MimeTypes.forFile("catatan.txt"))
    }

    @Test
    fun `forFile - ekstensi tidak dikenal atau kosong`() {
        assertEquals("application/octet-stream", MimeTypes.forFile("arsip.xyz"))
        assertEquals("application/octet-stream", MimeTypes.forFile("tanpa_ekstensi"))
    }

    @Test
    fun `forFile - nama persis ekstensi bukan ekstensi (issue 2480)`() {
        assertEquals("application/octet-stream", MimeTypes.forFile("mp4"))
        assertEquals("application/octet-stream", MimeTypes.forFile(".mp4"))
        assertEquals(".opus", MimeTypes.extensionFor("audio/opus"))
        assertEquals(".ogg", MimeTypes.extensionFor("audio/ogg"))
    }

    @Test
    fun `extensionFor - mime dengan parameter`() {
        assertEquals(".pdf", MimeTypes.extensionFor("application/pdf; charset=utf-8"))
        assertEquals(".mp4", MimeTypes.extensionFor("video/mp4"))
        assertEquals(".ts", MimeTypes.extensionFor("video/mp2t"))
        assertEquals(".jpg", MimeTypes.extensionFor("image/jpeg"))
    }

    @Test
    fun `extensionFor - mime tidak dikenal`() {
        assertNull(MimeTypes.extensionFor("application/x-tidak-dikenal"))
        assertNull(MimeTypes.extensionFor(null))
    }
}
