package com.tasirin.httpdownloadmanager.util

import java.io.ByteArrayInputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class StreamsTest {

    @Test
    fun `membaca lebih pendek dari batas`() {
        val input = ByteArrayInputStream("hello".toByteArray(Charsets.UTF_8))
        assertEquals("hello", readBounded(input, 1024))
    }

    @Test
    fun `membatasi byte yang melebihi batas`() {
        val input = ByteArrayInputStream("abcdefghij".toByteArray(Charsets.UTF_8))
        assertEquals("abcde", readBounded(input, 5))
    }

    @Test
    fun `stream kosong`() {
        assertEquals("", readBounded(ByteArrayInputStream(ByteArray(0)), 100))
    }

    @Test
    fun `readBoundedFlagged - penanda terpotong hanya bila aliran melewati plafon`() {
        // Issue #1241: pas di plafon dan memang habis = TIDAK terpotong.
        val exact = readBoundedFlagged(ByteArrayInputStream("abcde".toByteArray()), 5)
        assertEquals("abcde", exact.text)
        assertEquals(false, exact.truncated)
        // Melewati plafon = terpotong.
        val over = readBoundedFlagged(ByteArrayInputStream("abcdefgh".toByteArray()), 5)
        assertEquals("abcde", over.text)
        assertEquals(true, over.truncated)
        // Di bawah plafon = tidak terpotong.
        val under = readBoundedFlagged(ByteArrayInputStream("abc".toByteArray()), 5)
        assertEquals("abc", under.text)
        assertEquals(false, under.truncated)
    }

    @Test
    fun `readBoundedFlagged - stream macet terpotong dan plafon nol tak mengonsumsi (issue 2471)`() {
        var calls = 0
        val stall = object : java.io.InputStream() {
            override fun read(): Int = -1
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                calls++
                return 0
            }
        }
        val stalled = readBoundedFlagged(stall, 1024)
        assertEquals("", stalled.text)
        assertEquals(true, stalled.truncated)
        // Plafon 0/negatif: tak ada byte yang dikonsumsi dari stream
        // pemanggil, tak melempar, dan kelengkapan tak diklaim.
        val input = ByteArrayInputStream("abc".toByteArray())
        val zero = readBoundedFlagged(input, 0)
        assertEquals("", zero.text)
        assertEquals(true, zero.truncated)
        assertEquals('a'.code, input.read())
        val negative = readBoundedFlagged(ByteArrayInputStream("abc".toByteArray()), -1)
        assertEquals("", negative.text)
        assertEquals(true, negative.truncated)
    }

    @Test
    fun `readBoundedFlagged - deadline total menghentikan slow-drip (issue 2637)`() {
        // Ekspektasi dibuktikan port Python 1:1
        // (audit-dm-20261225-3/port-2637.py): drip 1 byte per
        // 9ms, deadline 25ms -> 3 byte lalu terpotong.
        var nowMs = 0L
        val drip = object : java.io.InputStream() {
            override fun read(): Int = 'x'.code
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                nowMs += 9
                b[off] = 'x'.code.toByte()
                return 1
            }
        }
        val cut = readBoundedFlagged(
            drip, 100, deadlineNanos = 25_000_000L,
            nowNanos = { nowMs * 1_000_000L }
        )
        assertEquals("xxx", cut.text)
        assertEquals(true, cut.truncated)
        // Deadline sudah lewat sebelum byte pertama: tak membaca.
        val expired = readBoundedFlagged(
            ByteArrayInputStream("abc".toByteArray()), 100,
            deadlineNanos = 0L, nowNanos = { 0L }
        )
        assertEquals("", expired.text)
        assertEquals(true, expired.truncated)
        // Di dalam deadline: utuh, tak terpotong.
        val whole = readBoundedFlagged(
            ByteArrayInputStream("abc".toByteArray()), 100,
            deadlineNanos = Long.MAX_VALUE, nowNanos = { 0L }
        )
        assertEquals("abc", whole.text)
        assertEquals(false, whole.truncated)
        // Probe sesudah plafon menilai deadline (issue #2706):
        // deadline lewat saat plafon tercapai = terpotong
        // tanpa mengonsumsi byte probe.
        var calls = 0
        val probeInput = ByteArrayInputStream("abcdeX".toByteArray())
        val probed = readBoundedFlagged(
            probeInput, 5, deadlineNanos = 100L,
            nowNanos = { if (calls++ == 0) 0L else 100L }
        )
        assertEquals("abcde", probed.text)
        assertEquals(true, probed.truncated)
        assertEquals('X'.code, probeInput.read())
    }

    @Test
    fun `decodePercentEncoded - plus literal dan charset dihormati`() {
        // Issue #1242: '+' BUKAN spasi di RFC 5987 (URLDecoder salah).
        assertEquals("a+b c.txt", decodePercentEncoded("a+b%20c.txt", "UTF-8"))
        // Charset label menentukan decode byte %E9: e-acute di Latin-1.
        assertEquals("caf\u00E9.txt", decodePercentEncoded("caf%E9.txt", "ISO-8859-1"))
        // Persen rusak dibiarkan apa adanya, bukan gagal total.
        assertEquals("100%zz", decodePercentEncoded("100%zz", "UTF-8"))
        // Issue #1261: persen BERTANDA bukan heksa — "%-1"/"%+2" tak boleh
        // jadi byte 0xFF/0x02 lewat parseInt; dibiarkan literal. "%2B"
        // sungguhan tetap ter-decode menjadi '+'.
        assertEquals("a%-1b", decodePercentEncoded("a%-1b", "UTF-8"))
        assertEquals("a%+2b", decodePercentEncoded("a%+2b", "UTF-8"))
        assertEquals("a+b", decodePercentEncoded("a%2Bb", "UTF-8"))
        // Karakter mentah non-ASCII tak dipotong byte rendah (#2377).
        assertEquals("harga\u20ACx.mp4",
            decodePercentEncoded("harga\u20ACx.mp4", "UTF-8"))
    }

    @Test
    fun `baca nol beruntun tak gantung - kembalikan parsial`() {
        // Kontrak InputStream membolehkan read() = 0: helper wajib gagal cepat
        // (pola guard HttpBody), bukan busy-loop selamanya.
        var calls = 0
        val stall = object : java.io.InputStream() {
            override fun read(): Int = -1
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                calls++
                return 0
            }
        }
        assertEquals("", readBounded(stall, 1024))
        assertTrue("read() nol beruntun harus berhenti cepat, bukan busy-loop", calls in 1..64)
    }

    @Test
    fun `nol sesekali lalu data tetap dibaca penuh`() {
        var zeros = 0
        val flaky = object : java.io.InputStream() {
            val data = "hello".toByteArray(Charsets.UTF_8)
            var pos = 0
            override fun read(): Int = -1
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (zeros < 3) {
                    zeros++
                    return 0
                }
                if (pos >= data.size) return -1
                b[off] = data[pos++]
                return 1
            }
        }
        assertEquals("hello", readBounded(flaky, 1024))
    }

    @Test
    fun `teks multibyte terpotong di tengah tetap dibaca`() {
        val text = "indonesia☕kopi"
        val bytes = text.toByteArray(Charsets.UTF_8)
        val half = readBounded(ByteArrayInputStream(bytes), bytes.size / 2)
        // "indonesia" 9 byte + "☕" 3 byte + "kopi" 4 byte = 16 byte; potongan
        // 8 byte pertama tepat "indonesi" (tanpa karakter multibyte terbelah).
        // assertEquals nyata (bukan assert() Kotlin yang no-op tanpa -ea):
        // bila readBounded mengembalikan string kosong, tes ini kini merah.
        assertEquals("indonesi", half)
    }
}
