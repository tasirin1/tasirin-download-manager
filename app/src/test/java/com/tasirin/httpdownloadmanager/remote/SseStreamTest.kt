package com.tasirin.httpdownloadmanager.remote

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SseStreamTest {

    @Test
    fun `push saat antrean penuh menutup dan frame terantre tetap tersaji`() {
        val s = SseStream()
        repeat(40) { s.push("data: $it\n\n") }
        assertTrue(s.isClosed)
        // Jejak antrean (kapasitas 32, issue #1706): 32 push pertama
        // mengisi antrean; push ke-33 gagal sehingga pil tutup menyisip
        // dengan membuang frame TERLAMA ("data: 0") — yang tersaji
        // adalah frame 1..31, total byte-nya eksak dan deterministik.
        val expectedBytes = (1..31).sumOf {
            "data: $it\n\n".toByteArray(Charsets.UTF_8).size
        }
        val t0 = System.currentTimeMillis()
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(8192)
        while (true) {
            val n = s.read(buf, 0, buf.size)
            if (n < 0) break
            out.write(buf, 0, n)
        }
        val text = String(out.toByteArray(), Charsets.UTF_8)
        assertEquals(expectedBytes, out.size())
        assertTrue(text.contains("data: 31"))
        assertTrue(!text.contains("data: 0\n"))
        assertEquals(-1, s.read())
        // Batas waktu hanya penjaga gantung, bukan asersi kinerja:
        // drain murni-memori selesai dalam milidetik; bila pil tutup
        // hilang, read() menunggu timeout 25 dtk — 20 dtk menangkap
        // regresi itu sambil 4x lebih toleran dari 5 dtk lama terhadap
        // CI lambat (yang dulu bisa merah palsu).
        assertTrue(System.currentTimeMillis() - t0 < 20_000)
    }

    @Test
    fun `pushUrgent menyelipkan frame shutdown walau antrean penuh`() {
        val s = SseStream()
        repeat(32) { s.push("data: $it\n\n") }
        assertTrue(!s.isClosed)
        s.pushUrgent("data: {\"shutdown\":true}\n\n")
        s.closeStream()
        val out = StringBuilder()
        val buf = ByteArray(4096)
        while (true) {
            val n = s.read(buf, 0, buf.size)
            if (n < 0) break
            out.append(String(buf, 0, n, Charsets.UTF_8))
        }
        assertTrue(out.toString().contains("\"shutdown\":true"))
    }

    @Test
    fun `closeStream membangunkan poll tanpa menggantung`() {
        val s = SseStream()
        s.closeStream()
        assertTrue(s.isClosed)
        assertEquals(-1, s.read())
    }
}
