package com.tasirin.httpdownloadmanager.remote

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** Issue #1036: finalisasi upload wajib menolak berkas yang chunk-nya
 *  belum terbukti lengkap. Angka harapan dibuktikan dengan port Python 1:1
 *  atas logika tracker sebelum asersi ditulis. */
class UploadChunkTrackerTest {
    private val mb = 1024L * 1024L

    @Test
    fun `urutan lengkap dinyatakan lengkap`() {
        val t = UploadChunkTracker()
        t.reset(3)
        t.record(0, 2 * mb)
        t.record(1, 2 * mb)
        t.record(2, 1 * mb)
        assertTrue(t.isComplete(5 * mb))
        assertEquals(0, t.missingCount())
    }

    @Test
    fun `chunk tengah hilang ditolak walau chunk terakhir tiba`() {
        // Skenario issue: chunk 0 lalu langsung chunk terakhir menulis di
        // EOF (offset == panjang tmp) — dulu finalisasi menerbitkannya.
        val t = UploadChunkTracker()
        t.reset(3)
        t.record(0, 2 * mb)
        t.record(2, 1 * mb)
        assertFalse(t.isComplete(3 * mb))
        assertEquals(1, t.missingCount())
    }

    @Test
    fun `kirim ulang chunk sama tidak menggandakan total`() {
        val t = UploadChunkTracker()
        t.reset(2)
        t.record(0, 100)
        t.record(0, 100)
        assertEquals(1, t.receivedCount)
        assertEquals(100L, t.totalBytes)
    }

    @Test
    fun `kirim ulang dengan panjang berubah menyesuaikan total`() {
        val t = UploadChunkTracker()
        t.reset(2)
        t.record(0, 100)
        t.record(0, 150)
        assertEquals(150L, t.totalBytes)
        assertFalse(t.isComplete(100))
    }

    @Test
    fun `jumlah chunk berubah mereset sesi`() {
        val t = UploadChunkTracker()
        t.reset(3)
        t.record(0, 10)
        t.ensureSession(5)
        assertEquals(0, t.receivedCount)
        assertEquals(5, t.missingCount())
    }

    @Test
    fun `seed awalan sesudah restart melengkapi resume`() {
        // Tracker baru (server restart), tmp berisi chunk 0-1 penuh;
        // chunk 2 tiba dengan offset 4 MB (2 x 2 MB).
        val t = UploadChunkTracker()
        t.reset(4)
        t.seedPrefix(2, 4 * mb, 4 * mb)
        assertEquals(2, t.receivedCount)
        t.record(2, 2 * mb)
        t.record(3, 1 * mb)
        assertTrue(t.isComplete(7 * mb))
    }

    @Test
    fun `seed menolak awalan bila tmp lebih pendek dari offset`() {
        // Issue #1895: dulu tmp 3 MB menanam chunk 0 (2 MB) walau prefix
        // yang diklaim (offset 4 MB) tak utuh di disk — dan request itu
        // pun pasti ditolak "offset beyond EOF". Kini seed hanya bila tmp
        // berakhir persis di offset; prefix parsial tak ditebak.
        val t = UploadChunkTracker()
        t.reset(4)
        t.seedPrefix(2, 4 * mb, 3 * mb)
        assertEquals(0, t.receivedCount)
        assertEquals(0L, t.totalBytes)
    }

    @Test
    fun `seed menolak awalan bila tmp lebih panjang dari offset`() {
        // Issue #1895: dulu tmp 6 MB (chunk 2 pun sudah di disk dari
        // percobaan lama, mungkin grid chunk berbeda) tetap menanam
        // chunk 0-1 — byte di luar prefix tak terverifikasi, berkas
        // campuran lama+baru bisa terbit sebagai sukses. Kini seed hanya
        // bila tmp berakhir persis di offset.
        val t = UploadChunkTracker()
        t.reset(4)
        t.seedPrefix(2, 4 * mb, 6 * mb)
        assertEquals(0, t.receivedCount)
        assertEquals(0L, t.totalBytes)
    }

    @Test
    fun `seed grid lain tak bisa false-complete`() {
        // Issue #1895: percobaan lama grid 3 MB meninggalkan tmp 6 MB;
        // sesi baru grid 2 MB mengirim chunk 2-3. Tanpa seed prefix,
        // chunk 0-1 tak pernah tercatat sehingga finalisasi menolak
        // walau total byte kebetulan sama dengan panjang tmp.
        val t = UploadChunkTracker()
        t.reset(4)
        t.seedPrefix(2, 4 * mb, 6 * mb)
        t.record(2, 2 * mb)
        t.record(3, 1 * mb)
        assertFalse(t.isComplete(7 * mb))
        assertEquals(2, t.missingCount())
    }

    @Test
    fun `reset menolak jumlah chunk negatif atau raksasa`() {
        // Issue #1592: negatif = NegativeArraySizeException, raksasa =
        // alokasi LongArray/BooleanArray sebesar itu — kini ditolak
        // eksplisit sebelum alokasi.
        val t = UploadChunkTracker()
        try {
            t.reset(-1)
            fail("reset(-1) harus menolak")
        } catch (_: IllegalArgumentException) {
            // diharapkan
        }
        try {
            t.reset(1025)
            fail("reset(1025) harus menolak")
        } catch (_: IllegalArgumentException) {
            // diharapkan
        }
        t.reset(1024)
        assertEquals(1024, t.missingCount())
        t.reset(0)
        assertEquals(0, t.missingCount())
        assertFalse(t.isComplete(0))
    }

    @Test
    fun `seedPrefix tak pernah OOB bila chunkIdx melebihi sesi`() {
        // Issue #1592: present = min(chunkIdx, tmp/chunkSize) bisa
        // melebihi expectedChunks -> ArrayIndexOutOfBoundsException.
        val t = UploadChunkTracker()
        t.reset(3)
        t.seedPrefix(5, 500, 500) // chunk 100 byte, tmp berakhir persis di offset
        assertEquals(3, t.receivedCount)
        assertEquals(300L, t.totalBytes)
        t.record(0, 100)
        assertEquals(3, t.receivedCount)
    }

    @Test
    fun `record mengabaikan panjang negatif dan indeks luar sesi`() {
        // Issue #1592: panjang negatif merusak totalBytes; indeks luar
        // sesi sudah diabaikan sebelumnya (pertahankan).
        val t = UploadChunkTracker()
        t.reset(2)
        t.record(0, -5)
        assertEquals(0, t.receivedCount)
        assertEquals(0L, t.totalBytes)
        t.record(2, 100)
        t.record(-1, 100)
        assertEquals(0, t.receivedCount)
        t.record(0, 100)
        assertEquals(1, t.receivedCount)
    }

    @Test
    fun `satu chunk langsung lengkap`() {
        val t = UploadChunkTracker()
        t.reset(1)
        t.record(0, 123)
        assertTrue(t.isComplete(123))
    }

    @Test
    fun `invalidate membatalkan bukti chunk yang ditimpa gagal`() {
        // Issue #2462: ekspektasi dibuktikan port2462.py (port 1:1).
        val t = UploadChunkTracker()
        t.reset(2)
        t.record(0, 100)
        t.record(1, 50)
        assertTrue(t.isComplete(150))
        // Penimpaan chunk 0 gagal di tengah: buktinya gugur, sesi tak
        // lagi lengkap walau panjang tmp kebetulan sama.
        t.invalidate(0)
        assertFalse(t.isComplete(150))
        assertEquals(1, t.receivedCount)
        assertEquals(50L, t.totalBytes)
        assertEquals(1, t.missingCount())
        // Idempoten + indeks luar sesi aman.
        t.invalidate(0)
        t.invalidate(5)
        t.invalidate(-1)
        assertEquals(1, t.receivedCount)
        // Kirim ulang utuh memulihkan kelengkapan.
        t.record(0, 100)
        assertTrue(t.isComplete(150))
    }
}
