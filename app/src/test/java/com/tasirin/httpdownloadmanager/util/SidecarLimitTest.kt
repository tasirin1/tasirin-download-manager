package com.tasirin.httpdownloadmanager.util

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SidecarLimitTest {

    @Test
    fun `isSidecarWithinLimit - batas 8192 inklusif, di atasnya ditolak`() {
        assertTrue(isSidecarWithinLimit(0))
        assertTrue(isSidecarWithinLimit(64)) // token SHA-256
        assertTrue(isSidecarWithinLimit(SIDECAR_MAX_BYTES))
        assertFalse(isSidecarWithinLimit(SIDECAR_MAX_BYTES + 1))
        assertFalse(isSidecarWithinLimit(1_000_000))
    }
}
