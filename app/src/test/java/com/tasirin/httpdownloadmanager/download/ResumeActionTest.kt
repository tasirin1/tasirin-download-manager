package com.tasirin.httpdownloadmanager.download

import org.junit.Assert.assertEquals
import org.junit.Test

class ResumeActionTest {

    @Test
    fun `catatan nol dan file kosong - lanjut tanpa aksi`() {
        assertEquals(ResumeAction.KEEP, resumeAction(recorded = 0L, fileLength = 0L))
    }

    @Test
    fun `catatan nol tapi ada sisa file - mulai dari nol`() {
        assertEquals(ResumeAction.RESTART, resumeAction(recorded = 0L, fileLength = 100L))
    }

    @Test
    fun `file lebih pendek dari catatan - mulai dari nol (data hilang)`() {
        assertEquals(ResumeAction.RESTART, resumeAction(recorded = 500L, fileLength = 300L))
    }

    @Test
    fun `file sama dengan catatan - lanjut tanpa aksi`() {
        assertEquals(ResumeAction.KEEP, resumeAction(recorded = 500L, fileLength = 500L))
    }

    @Test
    fun `file lebih panjang dari catatan - pangkas ke posisi catatan`() {
        assertEquals(ResumeAction.TRUNCATE_TO_RECORD, resumeAction(recorded = 500L, fileLength = 900L))
    }

    // Issue #1628: vonis yang sama dipakai runSingle untuk partial TUJUAN
    // sesudah rename ke nama Content-Disposition — prepareResumeOffset
    // hanya memeriksa partial LAMA.
    @Test
    fun `tujuan rename berisi byte yatim saat catatan nol - buang yatim`() {
        // Unduhan segar (catatan 0) yang tujuannya sudah ada sebagai
        // berkas yatim N byte dari item lain: byte itu BUKAN prefix kita
        // — RESTART membuangnya sebelum append, bukan menempel di belakang.
        assertEquals(ResumeAction.RESTART, resumeAction(recorded = 0L, fileLength = 4096L))
    }

    @Test
    fun `tujuan rename sama dengan catatan - lanjut tanpa aksi`() {
        // renameTo POSIX menimpa tujuan: partial tujuan == partial lama
        // yang sudah diselaraskan — KEEP, cek #1628 no-op di jalur ini.
        assertEquals(ResumeAction.KEEP, resumeAction(recorded = 500L, fileLength = 500L))
    }
}
