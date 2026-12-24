package com.tasirin.httpdownloadmanager.util

import com.tasirin.httpdownloadmanager.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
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
}
