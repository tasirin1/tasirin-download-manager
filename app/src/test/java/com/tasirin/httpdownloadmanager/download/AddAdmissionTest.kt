package com.tasirin.httpdownloadmanager.download

import com.tasirin.httpdownloadmanager.data.DownloadItem
import com.tasirin.httpdownloadmanager.data.DownloadState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Gerbang admission tambah unduhan (issue #1960). */
class AddAdmissionTest {

    private fun item(id: String, url: String, state: DownloadState) = DownloadItem(
        id = id,
        url = url,
        fileName = id,
        state = state,
        bytesDownloaded = 0,
        totalBytes = 0
    )

    private val url = "https://example.com/file.mp4"

    @Test
    fun `gerbang muatan awal menolak selama antrean belum termuat (issue 2732)`() {
        assertEquals(AddRejection.QUEUE_LOADING, addLoadGateRejection(false))
        assertNull(addLoadGateRejection(true))
    }

    @Test
    fun `url sama yang masih antre ditolak duplikat`() {
        val items = listOf(item("a", url, DownloadState.PENDING))
        assertEquals(AddRejection.DUPLICATE, checkAddAdmission(items, url))
    }

    @Test
    fun `varian url ekuivalen ditolak duplikat`() {
        val items = listOf(item("a", url, DownloadState.PENDING))
        assertEquals(AddRejection.DUPLICATE, checkAddAdmission(items, "HTTPS://EXAMPLE.COM/file.mp4"))
        assertEquals(AddRejection.DUPLICATE, checkAddAdmission(items, "https://example.com/file.mp4/"))
        assertEquals(AddRejection.DUPLICATE, checkAddAdmission(items, "https://example.com:443/file.mp4"))
        assertEquals(AddRejection.DUPLICATE, checkAddAdmission(items, "https://example.com/file.mp4#bab"))
        assertEquals(AddRejection.DUPLICATE, checkAddAdmission(items, "https://example.com:443/file.mp4/#bab"))
        // Query kosong dan persen unreserved setara (issue #2474).
        assertEquals(AddRejection.DUPLICATE, checkAddAdmission(items, "https://example.com/file.mp4?"))
        val tilde = listOf(item("b", "https://example.com/~user/file.mp4", DownloadState.PENDING))
        assertEquals(
            AddRejection.DUPLICATE,
            checkAddAdmission(tilde, "https://example.com/%7euser/file.mp4")
        )
        // Bentuk numerik IPv4 setara dotted-quad (issue #2474).
        val loop = listOf(item("c", "http://127.0.0.1/file.mp4", DownloadState.PENDING))
        assertEquals(
            AddRejection.DUPLICATE,
            checkAddAdmission(loop, "http://0177.0.0.1/file.mp4")
        )
        assertEquals(
            AddRejection.DUPLICATE,
            checkAddAdmission(loop, "http://0x7f.1/file.mp4")
        )
    }

    @Test
    fun `segmen dot path diruntuhkan untuk dedup (issue 2599)`() {
        // Ekspektasi dibuktikan port Python 1:1
        // (audit-dm-20261225-2/port_2599_dedup_dot.py).
        val items = listOf(item("a", url, DownloadState.PENDING))
        assertEquals(
            AddRejection.DUPLICATE,
            checkAddAdmission(items, "https://example.com/x/../file.mp4")
        )
        assertEquals(
            AddRejection.DUPLICATE,
            checkAddAdmission(items, "https://example.com/./file.mp4")
        )
        assertEquals(
            AddRejection.DUPLICATE,
            checkAddAdmission(items, "https://example.com/%2e%2e/file.mp4")
        )
        assertEquals("/b", normalizeUrlForDedup("https://h/a/../b")
            .removePrefix("https://h"))
        assertEquals(
            "https://h/a/b",
            normalizeUrlForDedup("https://h/a//../b")
        )
        // Segmen kosong dan path beda tetap resource berbeda.
        assertNull(checkAddAdmission(items, "https://example.com//file.mp4"))
        assertNull(checkAddAdmission(items, "https://example.com/x/../other.mp4"))
    }

    @Test
    fun `persen non-ascii tak dinormalkan ke literal (issue 2551)`() {
        // %B2 adalah byte persen, bukan literal superscript dua
        // (yang ter-encode UTF-8 sebagai %C2%B2): URL berbeda.
        assertEquals("%B2", normalizePercentUnreserved("%B2"))
        assertEquals("%AA", normalizePercentUnreserved("%aa"))
        assertEquals("%B5", normalizePercentUnreserved("%b5"))
        // Unreserved ASCII tetap disamakan ke literalnya.
        assertEquals("~user", normalizePercentUnreserved("%7euser"))
        assertEquals("Ab", normalizePercentUnreserved("%41%62"))
        assertEquals("%2F", normalizePercentUnreserved("%2f"))
    }

    @Test
    fun `dedup host IPv6 tak berkurung ganda (issue 2421)`() {
        assertEquals(
            "http://[::1]/file.mp4",
            normalizeUrlForDedup("http://[::1]/file.mp4")
        )
        val items = listOf(
            item("a", "http://[2001:db8::1]:8080/file.mp4", DownloadState.PENDING)
        )
        assertEquals(
            AddRejection.DUPLICATE,
            checkAddAdmission(items, "HTTP://[2001:DB8::1]:8080/file.mp4")
        )
    }

    @Test
    fun `varian url yang benar-benar beda resource tidak ditolak`() {
        val items = listOf(item("a", url, DownloadState.PENDING))
        // Query berbeda (mis. token tanda tangan lain) dan path beda
        // huruf-besar adalah resource berbeda — jangan digabung.
        assertNull(checkAddAdmission(items, "https://example.com/file.mp4?token=zzz"))
        assertNull(checkAddAdmission(items, "https://example.com/File.mp4"))
        assertNull(checkAddAdmission(items, "https://example.com:8443/file.mp4"))
    }

    @Test
    fun `url sosial asal item yang sudah terekstraksi ditolak duplikat`() {
        val cdn = "https://rr1.googlevideo.com/videoplayback?expire=123"
        val sosial = "https://www.youtube.com/watch?v=abc123"
        val items = listOf(item("a", cdn, DownloadState.DOWNLOADING))
        val asal = mapOf("a" to sosial)
        assertEquals(AddRejection.DUPLICATE, checkAddAdmission(items, sosial, originalUrls = asal))
        // URL CDN-nya sendiri tetap tertangkap lewat perbandingan biasa.
        assertEquals(AddRejection.DUPLICATE, checkAddAdmission(items, cdn, originalUrls = asal))
        // Item yang sudah selesai boleh ditambah lagi walau URL asalnya tercatat.
        val selesai = listOf(item("a", cdn, DownloadState.COMPLETED))
        assertNull(checkAddAdmission(selesai, sosial, originalUrls = asal))
    }

    @Test
    fun `penerus monitor dikecualikan dari dedup lewat url asal juga`() {
        val sosial = "https://www.youtube.com/watch?v=abc123"
        val items = listOf(item("lama", "https://rr1.googlevideo.com/x", DownloadState.PENDING))
        assertNull(
            checkAddAdmission(items, sosial, replacesItemId = "lama", originalUrls = mapOf("lama" to sosial))
        )
    }

    @Test
    fun `url sama yang sedang diunduh atau dijeda ditolak duplikat`() {
        assertEquals(
            AddRejection.DUPLICATE,
            checkAddAdmission(listOf(item("a", url, DownloadState.DOWNLOADING)), url)
        )
        assertEquals(
            AddRejection.DUPLICATE,
            checkAddAdmission(listOf(item("a", url, DownloadState.PAUSED)), url)
        )
    }

    @Test
    fun `url sama yang sudah selesai atau gagal boleh ditambah lagi`() {
        assertNull(checkAddAdmission(listOf(item("a", url, DownloadState.COMPLETED)), url))
        assertNull(checkAddAdmission(listOf(item("a", url, DownloadState.FAILED)), url))
        assertNull(checkAddAdmission(listOf(item("a", url, DownloadState.CANCELLED)), url))
    }

    @Test
    fun `penerus monitor dikecualikan dari dedup pendahulunya`() {
        val items = listOf(item("lama", url, DownloadState.PENDING))
        assertNull(checkAddAdmission(items, url, replacesItemId = "lama"))
    }

    @Test
    fun `antrean aktif mencapai cap ditolak penuh`() {
        val items = (0 until MAX_ACTIVE_QUEUE_ITEMS).map {
            item("id$it", "https://example.com/$it", DownloadState.PENDING)
        }
        assertEquals(AddRejection.QUEUE_FULL, checkAddAdmission(items, url))
    }

    @Test
    fun `riwayat selesai tidak dihitung ke cap antrean`() {
        val items = (0 until MAX_ACTIVE_QUEUE_ITEMS).map {
            item("id$it", "https://example.com/$it", DownloadState.COMPLETED)
        }
        assertNull(checkAddAdmission(items, url))
    }

    @Test
    fun `duplikat menang atas antrean penuh`() {
        val items = (0 until MAX_ACTIVE_QUEUE_ITEMS).map {
            item("id$it", "https://example.com/$it", DownloadState.PENDING)
        } + item("dup", url, DownloadState.PENDING)
        assertEquals(AddRejection.DUPLICATE, checkAddAdmission(items, url))
    }

    @Test
    fun `status antre aktif hanya pending downloading paused`() {
        assertEquals(true, isActiveQueueState(DownloadState.PENDING))
        assertEquals(true, isActiveQueueState(DownloadState.DOWNLOADING))
        assertEquals(true, isActiveQueueState(DownloadState.PAUSED))
        assertEquals(false, isActiveQueueState(DownloadState.COMPLETED))
        assertEquals(false, isActiveQueueState(DownloadState.FAILED))
        assertEquals(false, isActiveQueueState(DownloadState.CANCELLED))
    }

    @Test
    fun `nilai di atas plafon ditolak value too long`() {
        // Issue #2169: "https://example.com/" = 20 char, jadi 2029
        // 'a' = URL 2049 char (plafon 2048).
        assertEquals(
            AddRejection.VALUE_TOO_LONG,
            checkAddLengthLimits("https://example.com/" + "a".repeat(2029))
        )
        assertEquals(
            AddRejection.VALUE_TOO_LONG,
            checkAddLengthLimits(url, headers = "x".repeat(8193))
        )
        assertEquals(
            AddRejection.VALUE_TOO_LONG,
            checkAddLengthLimits(url, postBody = "x".repeat(65537))
        )
        assertEquals(
            AddRejection.VALUE_TOO_LONG,
            checkAddLengthLimits(url, checksum = "x".repeat(513))
        )
        // Issue #2235: username/password di atas 256 char ditolak.
        assertEquals(
            AddRejection.VALUE_TOO_LONG,
            checkAddLengthLimits(url, username = "x".repeat(257))
        )
        assertEquals(
            AddRejection.VALUE_TOO_LONG,
            checkAddLengthLimits(url, password = "x".repeat(257))
        )
    }

    @Test
    fun `nilai tepat di plafon lolos`() {
        // Issue #2169: 2028 'a' = URL tepat 2048 char.
        assertNull(checkAddLengthLimits("https://example.com/" + "a".repeat(2028)))
        assertNull(checkAddLengthLimits(url, headers = "x".repeat(8192)))
        assertNull(checkAddLengthLimits(url, postBody = "x".repeat(65536)))
        // Issue #2202: checksum sah terpanjang ("sha256:" + 64 hex)
        // jauh di bawah plafon 512.
        assertNull(checkAddLengthLimits(url, checksum = "x".repeat(512)))
        assertNull(checkAddLengthLimits(url, checksum = "sha256:" + "a".repeat(64)))
        // Issue #2235: username/password tepat 256 char lolos.
        assertNull(checkAddLengthLimits(url, username = "x".repeat(256)))
        assertNull(checkAddLengthLimits(url, password = "x".repeat(256)))
        assertEquals(
            AddRejection.VALUE_TOO_LONG,
            checkAddLengthLimits(url, destination = "y".repeat(4097))
        )
        assertEquals(
            AddRejection.VALUE_TOO_LONG,
            checkAddLengthLimits(url, folderPath = "y".repeat(4097))
        )
        assertNull(checkAddLengthLimits(url, destination = "y".repeat(4096)))
        assertNull(checkAddLengthLimits(url))
    }
}
