package com.tasirin.httpdownloadmanager.download

import com.tasirin.httpdownloadmanager.data.DownloadState
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ClearFailedStateTest {

    @Test
    fun `clearFailed - hanya FAILED dan CANCELLED`() {
        assertTrue(isClearFailedState(DownloadState.FAILED))
        assertTrue(isClearFailedState(DownloadState.CANCELLED))
        // Issue #1617: item yang sempat di-resume sesudah snapshot
        // (PENDING/DOWNLOADING) wajib dipertahankan beserta job +
        // partialnya — bukan ikut ter-cancel dan terhapus.
        assertFalse(isClearFailedState(DownloadState.PENDING))
        assertFalse(isClearFailedState(DownloadState.DOWNLOADING))
        assertFalse(isClearFailedState(DownloadState.PAUSED))
        assertFalse(isClearFailedState(DownloadState.COMPLETED))
    }
}
