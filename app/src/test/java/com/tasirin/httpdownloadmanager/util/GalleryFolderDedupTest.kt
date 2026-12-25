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
 *
 * Issue #2016: de-duplikasi dulu peka kapital penuh — varian
 * `/storage/6EC3-C749/Download` vs `.../download` lolos sebagai dua
 * folder, padahal di volume FAT/exFAT keduanya satu folder yang sama;
 * dan getter tak membersihkan duplikat warisan. Kini kunci dedup
 * dilipat hurufnya hanya di volume FAT/exFAT (ID XXXX-XXXX) —
 * penyimpanan primer yang peka kapital tetap menyimpan kedua ejaan —
 * dan kedua getter membaca lewat `cleanFolderList` yang sama.
 */
class GalleryFolderDedupTest {

    private val folder = "/storage/emulated/0/DCIM/Camera"
    private val other = "/storage/emulated/0/Movies"
    private val fatFolder = "/storage/6EC3-C749/Download"
    private val fatFolderLower = "/storage/6EC3-C749/download"

    private fun prefsSource(): String = SourceLocator.findSource("src/main/java/com/tasirin/httpdownloadmanager/util/StoragePrefs.kt")?.readText() ?: error("StoragePrefs.kt tidak ditemukan")

    private fun setterBody(funAnchor: String): String = prefsSource().substringAfter(funAnchor).substringBefore("\n    fun ").substringBefore("\n    /**")

    private fun getterBody(funAnchor: String): String = prefsSource().substringAfter(funAnchor).substringBefore("\n    /**")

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

    @Test
    fun `varian kapital di volume FAT - tersimpan sekali ejaan pertama menang`() {
        assertEquals(listOf(fatFolder), StoragePrefs.cleanFolderList(listOf(fatFolder, fatFolderLower)))
        assertEquals(listOf(fatFolderLower), StoragePrefs.cleanFolderList(listOf(fatFolderLower, fatFolder)))
    }

    @Test
    fun `varian kapital di penyimpanan primer - keduanya dipertahankan`() {
        val upper = "/storage/emulated/0/Download"
        val lower = "/storage/emulated/0/download"
        assertEquals(listOf(upper, lower), StoragePrefs.cleanFolderList(listOf(upper, lower)))
    }

    @Test
    fun `varian kapital di volume adopsi ber-UUID panjang - keduanya dipertahankan`() {
        val upper = "/storage/1234abcd-5678-90ef-1234-567890abcdef/Download"
        val lower = "/storage/1234abcd-5678-90ef-1234-567890abcdef/download"
        assertEquals(listOf(upper, lower), StoragePrefs.cleanFolderList(listOf(upper, lower)))
    }

    @Test
    fun `akar volume FAT beda kapital - tersimpan sekali`() {
        assertEquals(
            listOf("/storage/6EC3-C749"),
            StoragePrefs.cleanFolderList(listOf("/storage/6EC3-C749", "/storage/6ec3-c749"))
        )
    }

    @Test
    fun `alias dan garis miring ekor - folder sama tersimpan sekali`() {
        // Issue #2756, ekspektasi port-2756.py.
        assertEquals(
            listOf("/storage/6EC3-C749/Download"),
            StoragePrefs.cleanFolderList(
                listOf("/storage/6EC3-C749/Download/", "/storage/6EC3-C749/Download")
            )
        )
        assertEquals(
            listOf("/storage/emulated/0/Download"),
            StoragePrefs.cleanFolderList(
                listOf("/sdcard/Download", "/storage/emulated/0/Download")
            )
        )
        assertEquals(
            listOf("/storage/emulated/0/Download"),
            StoragePrefs.cleanFolderList(
                listOf("/storage/emulated/0/Download", "/mnt/sdcard/Download")
            )
        )
        assertEquals(
            listOf("/storage/emulated/0/Download/Video"),
            StoragePrefs.cleanFolderList(
                listOf(
                    "/storage/emulated/0//Download/./Video",
                    "/storage/emulated/0/Download/Video"
                )
            )
        )
        // Issue #2817: ".." tak diselesaikan leksikal (bisa
        // menembus symlink ke folder saudara target tautan) dan
        // entri relatif warisan dibuang.
        assertEquals(
            listOf("/storage/emulated/0/Download/../Movies", other),
            StoragePrefs.cleanFolderList(
                listOf("/storage/emulated/0/Download/../Movies", other)
            )
        )
        assertEquals(
            listOf("/storage/emulated/0/Download"),
            StoragePrefs.cleanFolderList(
                listOf("Download", "/storage/emulated/0/Download")
            )
        )
        assertEquals(
            listOf("/storage/6EC3-C749/Download"),
            StoragePrefs.cleanFolderList(
                listOf("/storage/6EC3-C749/Download/", "/storage/6ec3-c749/download")
            )
        )
    }

    @Test
    fun `cleanFolderList - alias titik-titik dedupe akar gugur daftar panjang utuh`() {
        // Issue #2899, ekspektasi port Python 1:1.
        assertEquals(
            listOf("/storage/emulated/0/link/../Movies"),
            StoragePrefs.cleanFolderList(
                listOf(
                    "/storage/emulated/0/link/../Movies",
                    "/sdcard/link/../Movies"
                )
            )
        )
        // Bentuk ber-.. tak menyatu dengan leksikal tanpa ..:
        // target symlink bisa folder lain.
        assertEquals(
            2,
            StoragePrefs.cleanFolderList(
                listOf(
                    "/storage/emulated/0/link/../Movies",
                    "/storage/emulated/0/Movies"
                )
            ).size
        )
        assertEquals(
            listOf("/storage/emulated/0/Movies"),
            StoragePrefs.cleanFolderList(
                listOf("/", "/../..", "/storage/emulated/0/Movies")
            )
        )
        val many = (0 until 100).map { "/storage/emulated/0/F$it" }
        assertEquals(100, StoragePrefs.cleanFolderList(many).size)
        // Path mentah panjang yang kanoniknya pendek selamat.
        val longRaw = "/storage/emulated/0/" + "./".repeat(3000) + "Movies"
        assertEquals(
            listOf("/storage/emulated/0/Movies"),
            StoragePrefs.cleanFolderList(listOf(longRaw))
        )
    }

    @Test
    fun `cleanTextFolder - validasi sama seperti daftar folder`() {
        // Issue #2900.
        assertEquals(
            "/storage/emulated/0/Download",
            StoragePrefs.cleanTextFolder("/sdcard/Download/")
        )
        assertEquals(null, StoragePrefs.cleanTextFolder("Download"))
        assertEquals(null, StoragePrefs.cleanTextFolder("/"))
        assertEquals(null, StoragePrefs.cleanTextFolder("/storage/emulated/0/A\nB"))
        assertEquals(null, StoragePrefs.cleanTextFolder(null))
        assertEquals(null, StoragePrefs.cleanTextFolder("   "))
    }

    @Test
    fun `isFatVolumePath - hanya segmen ID FAT XXXX-XXXX`() {
        assertTrue(StoragePrefs.isFatVolumePath("/storage/6EC3-C749/Download"))
        assertTrue(StoragePrefs.isFatVolumePath("/storage/6EC3-C749"))
        assertTrue(!StoragePrefs.isFatVolumePath("/storage/emulated/0/Download"))
        assertTrue(!StoragePrefs.isFatVolumePath("/storage/1234abcd-5678-90ef-1234-567890abcdef/Download"))
        assertTrue(!StoragePrefs.isFatVolumePath("/sdcard/Download"))
    }

    @Test
    fun `getExtraFolders - baca lewat cleanFolderList`() {
        assertTrue("getExtraFolders harus membersihkan duplikat warisan", getterBody("fun getExtraFolders(").contains("cleanFolderList"))
    }

    @Test
    fun `getGalleryFolders - baca lewat cleanFolderList`() {
        assertTrue("getGalleryFolders harus membersihkan duplikat warisan", getterBody("fun getGalleryFolders(").contains("cleanFolderList"))
    }

    @Test
    fun `cleanFolderList berplafon jumlah dan panjang path`() {
        // Issue #2829, ekspektasi port-ui6.py.
        val many = (0 until 200).map { "/storage/f$it" }
        assertEquals(64, StoragePrefs.cleanFolderList(many).size)
        assertEquals(
            emptyList<String>(),
            StoragePrefs.cleanFolderList(listOf("/" + "a".repeat(5000)))
        )
    }
}
