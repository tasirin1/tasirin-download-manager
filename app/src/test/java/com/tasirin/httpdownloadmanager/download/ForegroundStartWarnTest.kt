package com.tasirin.httpdownloadmanager.download

import com.tasirin.httpdownloadmanager.data.DownloadState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Penanda perlindungan latar gagal (issue #1631). */
class ForegroundStartWarnTest {

    @Test
    fun `teks peringatan`() {
        assertEquals(
            "Warning: foreground service failed to start — download may stall in background",
            FOREGROUND_START_WARNING
        )
    }

    @Test
    fun `pending tanpa error - ditandai`() {
        assertTrue(shouldWarnForegroundStart(DownloadState.PENDING, null))
        assertTrue(shouldWarnForegroundStart(DownloadState.PENDING, ""))
    }

    @Test
    fun `downloading tanpa error - ditandai`() {
        assertTrue(shouldWarnForegroundStart(DownloadState.DOWNLOADING, null))
        assertTrue(shouldWarnForegroundStart(DownloadState.DOWNLOADING, "   "))
    }

    @Test
    fun `sudah ada error - jangan timpa`() {
        // Peringatan berkas (#1629/#1630) atau galat lain lebih penting
        // daripada peringatan lingkungan yang sementara.
        assertFalse(
            shouldWarnForegroundStart(
                DownloadState.DOWNLOADING,
                "Warning: received 1.5 KB, server claimed 1000 B — kept without checksum verification"
            )
        )
        assertFalse(shouldWarnForegroundStart(DownloadState.PENDING, "HTTP 404"))
    }

    @Test
    fun `bukan sedang berjalan - jangan tandai`() {
        for (state in listOf(
            DownloadState.PAUSED,
            DownloadState.COMPLETED,
            DownloadState.FAILED,
            DownloadState.CANCELLED
        )) {
            assertFalse(shouldWarnForegroundStart(state, null))
        }
    }

    @Test
    fun `posting progres - latch berhenti menutup posting (issue 2862)`() {
        assertTrue(shouldPostProgressNotification(false, true, false))
        assertTrue(shouldPostProgressNotification(false, false, true))
        assertFalse(shouldPostProgressNotification(false, false, false))
        // Sesudah rangkaian berhenti terpasang, snapshot aktif basi
        // tak boleh menghidupkan notifikasi lagi.
        assertFalse(shouldPostProgressNotification(true, true, false))
        assertFalse(shouldPostProgressNotification(true, false, true))
    }
}
