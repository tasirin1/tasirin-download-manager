package com.tasirin.httpdownloadmanager.download

import org.junit.Assert.assertEquals
import org.junit.Test

/** Akuntansi lompatan sampel korup remux (issue #1626). */
class MuxSkipTest {

    @Test
    fun `tanpa lompatan - nol`() {
        val t = CorruptSkipTracker()
        t.onSampleWritten()
        t.onSampleWritten()
        assertEquals(0, t.midStreamSkips)
    }

    @Test
    fun `lompatan di tengah - dihitung`() {
        // baik, baik, KORUP, baik -> 1 lompatan tengah.
        val t = CorruptSkipTracker()
        t.onSampleWritten()
        t.onSampleWritten()
        t.onSkipped()
        t.onSampleWritten()
        assertEquals(1, t.midStreamSkips)
    }

    @Test
    fun `beberapa lompatan berurutan di tengah - terakumulasi`() {
        // baik, KORUP, KORUP, KORUP, baik -> 3 lompatan tengah.
        val t = CorruptSkipTracker()
        t.onSampleWritten()
        t.onSkipped()
        t.onSkipped()
        t.onSkipped()
        t.onSampleWritten()
        assertEquals(3, t.midStreamSkips)
    }

    @Test
    fun `lompatan di ekor lalu EOS - tidak dihitung`() {
        // baik, baik, KORUP, KORUP, lalu EOS (tak ada sampel baik lagi):
        // sampah ekor — ekor terpotong ditangkap cek durasi #1606,
        // bukan pencatat ini.
        val t = CorruptSkipTracker()
        t.onSampleWritten()
        t.onSampleWritten()
        t.onSkipped()
        t.onSkipped()
        assertEquals(0, t.midStreamSkips)
    }

    @Test
    fun `semua sampel korup - tidak dihitung tengah, nol sampel yang bicara`() {
        // Tak ada sampel baik sama sekali: mid-stream 0, tapi remux
        // tetap gagal lewat syarat "> 0 sampel" di remuxMp4s.
        val t = CorruptSkipTracker()
        t.onSkipped()
        t.onSkipped()
        assertEquals(0, t.midStreamSkips)
    }

    @Test
    fun `lompatan di dua tempat - dijumlahkan`() {
        val t = CorruptSkipTracker()
        t.onSampleWritten()
        t.onSkipped()
        t.onSampleWritten()
        t.onSkipped()
        t.onSkipped()
        t.onSampleWritten()
        assertEquals(3, t.midStreamSkips)
    }
}
