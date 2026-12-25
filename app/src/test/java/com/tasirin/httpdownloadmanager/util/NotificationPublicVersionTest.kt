package com.tasirin.httpdownloadmanager.util

import com.tasirin.httpdownloadmanager.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Issue #1688: versi publik notifikasi selesai yang tampil di
 *  lockscreen wajib generik — tanpa nama berkas, tanpa pesan error.
 *  Tes mengunci pemetaan resource-nya (sukses→"finished",
 *  gagal→"failed") dan bahwa keempat resource itu berbeda dari
 *  resource judul gagal yang memuat nama berkas. */
class NotificationPublicVersionTest {

    @Test
    fun `judul publik sukses dan gagal berbeda dan generik`() {
        assertEquals(
            R.string.notification_finished_public_title,
            NotificationHelper.publicFinishedTitleRes(true)
        )
        assertEquals(
            R.string.notification_failed_public_title,
            NotificationHelper.publicFinishedTitleRes(false)
        )
        assertNotEquals(
            R.string.notification_failed_title,
            NotificationHelper.publicFinishedTitleRes(true)
        )
        assertNotEquals(
            R.string.notification_failed_title,
            NotificationHelper.publicFinishedTitleRes(false)
        )
    }

    @Test
    fun `teks publik sukses dan gagal berbeda dan generik`() {
        assertEquals(
            R.string.notification_finished_public_text,
            NotificationHelper.publicFinishedTextRes(true)
        )
        assertEquals(
            R.string.notification_failed_public_text,
            NotificationHelper.publicFinishedTextRes(false)
        )
    }

    @Test
    fun `teks notifikasi jeda tak jatuh ke selesai (issue 2479)`() {
        assertEquals(
            NotificationHelper.NotificationTextKind.PAUSED,
            NotificationHelper.notificationTextKind(
                hasActive = false, serverActive = false,
                initial = false, hasResumable = true
            )
        )
        assertEquals(
            NotificationHelper.NotificationTextKind.DONE,
            NotificationHelper.notificationTextKind(
                hasActive = false, serverActive = false,
                initial = false, hasResumable = false
            )
        )
        assertEquals(
            NotificationHelper.NotificationTextKind.ACTIVE,
            NotificationHelper.notificationTextKind(
                hasActive = true, serverActive = false,
                initial = false, hasResumable = true
            )
        )
    }

    @Test
    fun `pending intent pause dan resume sama-sama foreground service (issue 2553)`() {
        val rel =
            "src/main/java/com/tasirin/httpdownloadmanager/util/NotificationHelper.kt"
        val found = com.tasirin.httpdownloadmanager.SourceLocator.findSource(rel)
        assertTrue("NotificationHelper.kt tidak ditemukan", found != null)
        val src = found!!.readText()
        // Kedua aksi lewat helper bersama yang memakai
        // getForegroundService di API 26+; tak ada getService
        // khusus Pause yang tertinggal.
        assertTrue(src.contains("servicePendingIntent(context, 1, ACTION_PAUSE_ALL)"))
        assertTrue(src.contains("servicePendingIntent(context, 2, ACTION_RESUME_ALL)"))
        assertTrue(src.contains("PendingIntent.getForegroundService"))
    }
}
