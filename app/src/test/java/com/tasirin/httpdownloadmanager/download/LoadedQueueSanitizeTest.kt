package com.tasirin.httpdownloadmanager.download

import com.tasirin.httpdownloadmanager.data.DownloadItem
import com.tasirin.httpdownloadmanager.data.DownloadState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LoadedQueueSanitizeTest {

    private fun item(id: String, url: String, mirrors: List<String> = emptyList(), state: DownloadState = DownloadState.PENDING) = DownloadItem(
        id = id,
        url = url,
        fileName = id,
        state = state,
        bytesDownloaded = 0,
        totalBytes = 0,
        mirrors = mirrors
    )

    @Test
    fun `item loopback pra-1862 dibuang saat muat, item sah bertahan urut`() {
        val loaded = listOf(
            item("loop1", "http://127.0.0.1:8080/f.zip"),
            item("ok1", "https://example.com/a.zip"),
            item("meta", "http://169.254.169.254/latest/meta-data/"),
            item("ok2", "http://192.168.1.10/nas.zip"),
            item("num", "http://2130706433/x"),
            item("v6", "http://[::1]/x"),
            item("local", "http://localhost:8080/x"),
            item("zero", "http://0/"),
            item("ok3", "https://example.com/b.zip", state = DownloadState.COMPLETED, mirrors = emptyList())
        )
        val result = sanitizeLoadedQueue(loaded)
        // 6 dibuang: loop1 (127.0.0.1), meta (169.254.169.254), num (2130706433
        // = 127.0.0.1), v6 ([::1]), local (localhost), zero (http://0/ = 0.0.0.0).
        assertEquals(6, result.dropped)
        assertEquals(listOf("ok1", "ok2", "ok3"), result.items.map { it.id })
    }

    @Test
    fun `mirror literal-berbahaya dibuang dari item yang bertahan`() {
        val loaded = listOf(
            item(
                "ok", "https://example.com/a.zip",
                mirrors = listOf(
                    "http://127.0.0.1:8080/a.zip",
                    "https://mirror.example.com/a.zip",
                    "http://169.254.169.254/x"
                )
            )
        )
        val result = sanitizeLoadedQueue(loaded)
        assertEquals(0, result.dropped)
        assertEquals(listOf("https://mirror.example.com/a.zip"), result.items.single().mirrors)
    }

    @Test
    fun `item upload-import non-http dibiarkan, bukan dibuang`() {
        // importStream menyimpan item COMPLETED ber-URL upload:// —
        // urlHostOf-nya kosong dan isBlockedLiteralHost("") bernilai true,
        // jadi sanitasi wajib mengecualikan skema non-http(s) seperti ini.
        val loaded = listOf(item("up", "upload://video.mp4", state = DownloadState.COMPLETED))
        val result = sanitizeLoadedQueue(loaded)
        assertEquals(0, result.dropped)
        assertEquals(listOf("up"), result.items.map { it.id })
    }

    @Test
    fun `antrean tanpa loopback kembali apa adanya`() {
        val loaded = listOf(
            item("a", "https://example.com/a.zip"),
            item("b", "http://10.0.0.5:5000/f.bin")
        )
        val result = sanitizeLoadedQueue(loaded)
        assertEquals(0, result.dropped)
        assertEquals(loaded, result.items)
        assertTrue(result.items.zip(loaded).all { (kept, orig) -> kept === orig })
    }

    @Test
    fun `mirror non-http dibuang dari item yang bertahan (issue 1897)`() {
        // Mirror ftp/file/... yang terlanjur tersimpan gagal obscure
        // (ClassCastException di openConn) saat failover — dibuang saat
        // muat seperti gerbang skema di addDownload. Item upload://
        // tetap dibiarkan (bukan URL unduhan; mirror-nya kosong).
        val loaded = listOf(
            item(
                "ok", "https://example.com/a.zip",
                mirrors = listOf(
                    "ftp://example.com/a.zip",
                    "https://mirror.example.com/a.zip",
                    "file:///sdcard/a.zip",
                    "HTTP://mirror.example.com/b.zip"
                )
            )
        )
        val result = sanitizeLoadedQueue(loaded)
        assertEquals(0, result.dropped)
        assertEquals(
            listOf("https://mirror.example.com/a.zip", "HTTP://mirror.example.com/b.zip"),
            result.items.single().mirrors
        )
    }

    @Test
    fun `antrean kosong tetap kosong`() {
        val result = sanitizeLoadedQueue(emptyList())
        assertEquals(0, result.dropped)
        assertTrue(result.items.isEmpty())
    }
}
