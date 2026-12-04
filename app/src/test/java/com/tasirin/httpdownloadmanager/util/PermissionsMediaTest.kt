package com.tasirin.httpdownloadmanager.util

import android.Manifest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Issue #1690: galeri sepenuhnya bergantung ke All-files-access karena
 *  izin baca media granular tak pernah diminta — API 33+ butuh
 *  READ_MEDIA_VIDEO, API 29-32 butuh READ_EXTERNAL_STORAGE. */
class PermissionsMediaTest {

    @Test
    fun `api 33 ke atas memakai read media video`() {
        assertEquals(
            Manifest.permission.READ_MEDIA_VIDEO,
            Permissions.mediaReadPermissionForSdk(33)
        )
        assertEquals(
            Manifest.permission.READ_MEDIA_VIDEO,
            Permissions.mediaReadPermissionForSdk(34)
        )
        assertEquals(
            Manifest.permission.READ_MEDIA_VIDEO,
            Permissions.mediaReadPermissionForSdk(36)
        )
    }

    @Test
    fun `api 29 sampai 32 memakai read external storage`() {
        assertEquals(
            Manifest.permission.READ_EXTERNAL_STORAGE,
            Permissions.mediaReadPermissionForSdk(29)
        )
        assertEquals(
            Manifest.permission.READ_EXTERNAL_STORAGE,
            Permissions.mediaReadPermissionForSdk(30)
        )
        assertEquals(
            Manifest.permission.READ_EXTERNAL_STORAGE,
            Permissions.mediaReadPermissionForSdk(31)
        )
        assertEquals(
            Manifest.permission.READ_EXTERNAL_STORAGE,
            Permissions.mediaReadPermissionForSdk(32)
        )
    }

    @Test
    fun `di bawah 29 tak ada izin baca media`() {
        assertNull(Permissions.mediaReadPermissionForSdk(28))
        assertNull(Permissions.mediaReadPermissionForSdk(23))
    }
}
