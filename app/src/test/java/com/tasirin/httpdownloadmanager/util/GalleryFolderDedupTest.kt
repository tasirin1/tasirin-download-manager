package com.tasirin.httpdownloadmanager.util

import com.tasirin.httpdownloadmanager.SourceLocator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pengunci de-duplikasi folder galeri (issue #1933).
 *
 * `setGalleryFolders` dulu menyimpan daftar mentah
 * (`folders.joinToString("\n")`) tanpa trim/filter/distinct, sementara
 * `setExtraFolders` men-de-duplikasi — folder galeri yang sama bisa
 * tersimpan ganda lalu dipindai dua kali. Kini keduanya berbagi helper
 * murni `cleanFolderList` (trim + buang kosong + distinct).
 * `StoragePrefs` butuh Context sehingga setter-nya tak bisa diuji unit
 * tanpa Robolectric (yang tidak dipakai repo ini): logika murni diuji
 * langsung, dan kabel setter-nya dikunci struktural mengikuti preseden
 * `StoragePrefsCommitTest`.
 */
class GalleryFolderDedupTest {

    private val folder = "/storage/emulated/0/DCIM/Camera"
    private val other = "/storage/emulated/0/Movies"

    private fun prefsSource(): String = SourceLocator.findSource("src/main/java/com/tasirin/httpdownloadmanager/util/StoragePrefs.kt")?.readText() ?: error("StoragePrefs.kt tidak ditemukan")

    private fun setterBody(funAnchor: String): String = prefsSource().substringAfter(funAnchor).substringBefore("\n    fun ").substringBefore("\n    /**")

    @Test
    fun `duplikat eksak - tersimpan sekali`() {
        assertEquals(listOf(folder), StoragePrefs.cleanFolderList(listOf(folder, folder)))
    }

    @Test
    fun `duplikat sesudah trim - tersimpan sekali`() {
        assertEquals(listOf(folder), StoragePrefs.cleanFolderList(listOf("  $folder", "$folder  ", folder)))
    }

    @Test
    fun `baris kosong dan spasi saja - dibuang`() {
        assertEquals(listOf(folder, other), StoragePrefs.cleanFolderList(listOf("", "   ", folder, "", other)))
    }

    @Test
    fun `urutan kemunculan pertama - dipertahankan`() {
        assertEquals(listOf(other, folder), StoragePrefs.cleanFolderList(listOf(other, folder, other, folder)))
    }

    @Test
    fun `daftar kosong - tetap kosong`() {
        assertEquals(emptyList<String>(), StoragePrefs.cleanFolderList(emptyList()))
    }

    @Test
    fun `tanpa duplikat - tidak berubah`() {
        assertEquals(listOf(folder, other), StoragePrefs.cleanFolderList(listOf(folder, other)))
    }

    @Test
    fun `setGalleryFolders - simpan lewat cleanFolderList`() {
        assertTrue("setGalleryFolders harus memakai cleanFolderList", setterBody("fun setGalleryFolders(").contains("cleanFolderList(folders)"))
        assertTrue("setGalleryFolders tak boleh lagi join mentah", !setterBody("fun setGalleryFolders(").contains("folders.joinToString"))
    }

    @Test
    fun `setExtraFolders - tetap lewat cleanFolderList yang sama`() {
        assertTrue("setExtraFolders harus memakai cleanFolderList", setterBody("fun setExtraFolders(").contains("cleanFolderList(folders)"))
    }
}
