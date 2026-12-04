package com.tasirin.httpdownloadmanager.download

import com.tasirin.httpdownloadmanager.data.DownloadItemCodec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ErrorMessageCapTest {

    @Test
    fun `pesan raksasa dipangkas ke plafon codec`() {
        // Issue #1675: "Malformed Content-Range: <header puluhan KB>"
        // tak boleh tersimpan utuh ke kolom error/prefs.
        val capped = cappedErrorMessage("x".repeat(2000))
        assertEquals(DownloadItemCodec.MAX_ERROR_CHARS, capped?.length)
    }

    @Test
    fun `pesan pendek dan null tak berubah`() {
        assertEquals("HTTP 404", cappedErrorMessage("HTTP 404"))
        assertNull(cappedErrorMessage(null))
    }
}
