package com.tasirin.httpdownloadmanager.util

import android.Manifest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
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

    @Test
    fun `akses penuh api 30 ke atas ditentukan izin sistem`() {
        // Izin sistem ada -> penuh, pref tak relevan.
        // Pending full-access (#2378): dipertahankan selama grant
        // belum terbukti, dibersihkan basi di API<30.
        assertEquals("keep", Permissions.fullAccessSyncAction(30, true, true))
        assertEquals("activate", Permissions.fullAccessSyncAction(30, true, false))
        assertEquals("clear", Permissions.fullAccessSyncAction(29, true, false))
        assertEquals("none", Permissions.fullAccessSyncAction(30, false, false))
        // Pending kedaluwarsa / warisan tanpa stempel dibersihkan,
        // tak mengaktifkan pref dari niat basi (issue #2442).
        assertEquals(
            "clear",
            Permissions.fullAccessSyncAction(
                30, true, false, Permissions.FULL_ACCESS_PENDING_TTL_MS + 1
            )
        )
        assertEquals(
            "clear", Permissions.fullAccessSyncAction(30, true, false, null)
        )
        assertEquals(
            "activate",
            Permissions.fullAccessSyncAction(
                30, true, false, Permissions.FULL_ACCESS_PENDING_TTL_MS
            )
        )
        // Stempel masa depan (jam mundur) kedaluwarsa (issue #2543,
        // port Python 1:1 /tmp/port_2543.py).
        assertEquals(null, StoragePrefs.pendingAgeMs(0L, 1000L))
        assertEquals(500L, StoragePrefs.pendingAgeMs(500L, 1000L))
        assertEquals(Long.MAX_VALUE, StoragePrefs.pendingAgeMs(2000L, 1000L))
        assertTrue(Permissions.hasFullAccessForSdk(30, needsAccess = false, fsFullAccessPref = false, writeStorageGranted = true))
        assertTrue(Permissions.hasFullAccessForSdk(33, needsAccess = false, fsFullAccessPref = false, writeStorageGranted = true))
        assertTrue(Permissions.hasFullAccessForSdk(36, needsAccess = false, fsFullAccessPref = true, writeStorageGranted = true))
        // Izin sistem belum ada -> tidak penuh walau pref menyala (pref basi).
        assertFalse(Permissions.hasFullAccessForSdk(30, needsAccess = true, fsFullAccessPref = true, writeStorageGranted = true))
        assertFalse(Permissions.hasFullAccessForSdk(30, needsAccess = true, fsFullAccessPref = false, writeStorageGranted = true))
    }

    @Test
    fun `akses penuh di bawah 30 ditentukan pref`() {
        // API 23 (STB): pref menyala -> penuh; pref mati -> tidak penuh.
        assertTrue(Permissions.hasFullAccessForSdk(23, needsAccess = false, fsFullAccessPref = true, writeStorageGranted = true))
        assertFalse(Permissions.hasFullAccessForSdk(23, needsAccess = false, fsFullAccessPref = false, writeStorageGranted = true))
        // Jebakan: !needsAccess saja selalu true di API <30 — bukan definisi.
        assertFalse(Permissions.hasFullAccessForSdk(29, needsAccess = false, fsFullAccessPref = false, writeStorageGranted = true))
        assertTrue(Permissions.hasFullAccessForSdk(29, needsAccess = false, fsFullAccessPref = true, writeStorageGranted = true))
        // Izin WRITE dicabut di sistem: pref menyala tak lagi
        // mengklaim akses penuh di API 23-28 (issue #2915).
        assertFalse(Permissions.hasFullAccessForSdk(23, needsAccess = false, fsFullAccessPref = true, writeStorageGranted = false))
        assertFalse(Permissions.hasFullAccessForSdk(28, needsAccess = false, fsFullAccessPref = true, writeStorageGranted = false))
    }

    @Test
    fun `api 29 akses penuh ditentukan pref tanpa izin write`() {
        // Issue #2940 (ekspektasi port-2940.py): WRITE dibatasi
        // manifest maxSdkVersion 28 sehingga tak pernah granted
        // di API 29; mensyaratkannya membuat akses penuh tak
        // terjangkau selamanya di Android 10.
        assertTrue(Permissions.hasFullAccessForSdk(29, needsAccess = false, fsFullAccessPref = true, writeStorageGranted = false))
        assertFalse(Permissions.hasFullAccessForSdk(29, needsAccess = false, fsFullAccessPref = false, writeStorageGranted = false))
    }

    @Test
    fun `rekonsiliasi pref cermin hanya api 30 ke atas`() {
        // Issue #2940 wajah kedua: di API <30 pref saklar
        // pengguna, menulis nilai live kembali menghapusnya.
        assertFalse(Permissions.fullAccessPrefMirrorsSystemForSdk(23))
        assertFalse(Permissions.fullAccessPrefMirrorsSystemForSdk(28))
        assertFalse(Permissions.fullAccessPrefMirrorsSystemForSdk(29))
        assertTrue(Permissions.fullAccessPrefMirrorsSystemForSdk(30))
        assertTrue(Permissions.fullAccessPrefMirrorsSystemForSdk(36))
    }

    @Test
    fun `saklar ditampilkan dari pref di bawah 30 dan izin live di atasnya`() {
        // Issue #2940: pref menyala + WRITE dicabut di API 23
        // tetap tampil menyala (pilihan pengguna utuh), akses
        // efektifnya yang mati.
        assertTrue(Permissions.fullAccessSwitchShownForSdk(23, needsAccess = false, fsFullAccessPref = true))
        assertTrue(Permissions.fullAccessSwitchShownForSdk(29, needsAccess = false, fsFullAccessPref = true))
        assertFalse(Permissions.fullAccessSwitchShownForSdk(23, needsAccess = false, fsFullAccessPref = false))
        assertFalse(Permissions.fullAccessSwitchShownForSdk(30, needsAccess = true, fsFullAccessPref = true))
        assertTrue(Permissions.fullAccessSwitchShownForSdk(30, needsAccess = false, fsFullAccessPref = false))
    }

    @Test
    fun `tombol izin storage tak tampil permanen di api 29`() {
        assertFalse(Permissions.storagePermissionButtonVisibleForSdk(29, needsAccess = false, writeStorageGranted = false))
        assertTrue(Permissions.storagePermissionButtonVisibleForSdk(28, needsAccess = false, writeStorageGranted = false))
        assertFalse(Permissions.storagePermissionButtonVisibleForSdk(28, needsAccess = false, writeStorageGranted = true))
        assertTrue(Permissions.storagePermissionButtonVisibleForSdk(30, needsAccess = true, writeStorageGranted = false))
        assertFalse(Permissions.storagePermissionButtonVisibleForSdk(30, needsAccess = false, writeStorageGranted = false))
    }

    @Test
    fun `tampilan saklar mengikuti izin live bukan pref basi dua arah`() {
        // Issue #1929: pref basi ke dua arah tak boleh mengubah tampilan.
        // API 30+, izin dicabut di sistem tapi pref masih ON -> tampil OFF.
        assertFalse(Permissions.hasFullAccessForSdk(30, needsAccess = true, fsFullAccessPref = true, writeStorageGranted = true))
        // API 30+, izin masih ada tapi pref OFF -> tampil ON (akses
        // efektif tetap penuh; saklar OFF tak mencabut izin sistem).
        assertTrue(Permissions.hasFullAccessForSdk(30, needsAccess = false, fsFullAccessPref = false, writeStorageGranted = true))
    }

    @Test
    fun `mematikan saklar api 30 ke atas butuh halaman izin sistem`() {
        // Issue #1929: MANAGE_EXTERNAL_STORAGE tak bisa dicabut
        // programatik — mematikan pref saja bohong.
        assertFalse(Permissions.fullAccessOffByPrefForSdk(30))
        assertFalse(Permissions.fullAccessOffByPrefForSdk(33))
        assertFalse(Permissions.fullAccessOffByPrefForSdk(36))
    }

    @Test
    fun `penolakan permanen izin write api 23 sampai 28 terdeteksi`() {
        // Ekspektasi port Python 1:1 port-2994.py (7 kasus):
        // ditolak + rationale false sesudah permintaan = permanen,
        // hanya di API 23-28 tempat izin WRITE diminta runtime.
        assertTrue(Permissions.writePermissionPermanentlyDenied(23, false, false))
        assertTrue(Permissions.writePermissionPermanentlyDenied(28, false, false))
        assertFalse(Permissions.writePermissionPermanentlyDenied(26, false, true))
        assertFalse(Permissions.writePermissionPermanentlyDenied(26, true, false))
        assertFalse(Permissions.writePermissionPermanentlyDenied(29, false, false))
        assertFalse(Permissions.writePermissionPermanentlyDenied(30, false, false))
        assertFalse(Permissions.writePermissionPermanentlyDenied(22, false, false))
    }

    @Test
    fun `mematikan saklar di bawah 30 cukup tulis pref`() {
        // Issue #1929: di bawah 30 pref-lah akses yang berlaku.
        assertTrue(Permissions.fullAccessOffByPrefForSdk(23))
        assertTrue(Permissions.fullAccessOffByPrefForSdk(29))
    }
}
