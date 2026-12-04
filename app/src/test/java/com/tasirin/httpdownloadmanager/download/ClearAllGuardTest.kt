package com.tasirin.httpdownloadmanager.download

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ClearAllGuardTest {

    @Test
    fun `tap bersihkan no-op - jangan timpa blob`() {
        // Issue #1673: removed = 0 (daftar sudah kosong — bisa jadi blob
        // korup yang membuat daftar tampak kosong) tak boleh memicu
        // clearAll, walau muatan awal selesai.
        assertFalse(shouldWipeBlobAfterClear(removed = 0, remaining = 0, loadComplete = true))
    }

    @Test
    fun `hapus nyata sampai kosong - boleh timpa blob`() {
        assertTrue(shouldWipeBlobAfterClear(removed = 1, remaining = 0, loadComplete = true))
        assertTrue(shouldWipeBlobAfterClear(removed = 3, remaining = 0, loadComplete = true))
    }

    @Test
    fun `masih ada sisa item - jangan timpa blob`() {
        assertFalse(shouldWipeBlobAfterClear(removed = 1, remaining = 2, loadComplete = true))
    }

    @Test
    fun `muatan awal belum selesai - jangan timpa blob`() {
        // Pola #261: daftar kosong sebelum loadGate bisa jadi antrean
        // yang belum dibaca, bukan antrean kosong sungguhan.
        assertFalse(shouldWipeBlobAfterClear(removed = 1, remaining = 0, loadComplete = false))
    }
}
