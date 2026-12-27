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
    fun `entri akar lewat titik-titik dibuang pembersih daftar`() {
        // Issue #2958 (port2958.py): bentuk akar-lewat-.. tak
        // boleh lolos getter; folder ber-.. yang sah dan akar
        // volume tetap dipertahankan apa adanya.
        assertEquals(
            emptyList<String>(),
            StoragePrefs.cleanFolderList(
                listOf(
                    "/storage/emulated/0/..",
                    "/../Download",
                    "/storage/..",
                    "/storage/emulated/0/../..",
                    "/storage"
                )
            )
        )
        assertEquals(
            listOf("/storage/emulated/0/link/../Movies"),
            StoragePrefs.cleanFolderList(
                listOf("/storage/emulated/0/link/../Movies")
            )
        )
        assertEquals(
            listOf("/storage/6EC3-C749"),
            StoragePrefs.cleanFolderList(listOf("/storage/6EC3-C749"))
        )
        assertEquals(
            null, StoragePrefs.cleanTextFolder("/storage/emulated/0/..")
        )
        // Issue #2982: .. yang menyeberangi batas volume/user.
        assertEquals(
            emptyList<String>(),
            StoragePrefs.cleanFolderList(
                listOf(
                    "/storage/6EC3-C749/../Download",
                    "/storage/emulated/0/../10/Download"
                )
            )
        )
        assertEquals(
            listOf("/storage/6EC3-C749/Movies/../Music"),
            StoragePrefs.cleanFolderList(
                listOf("/storage/6EC3-C749/Movies/../Music")
            )
        )
        // Issue #3042: dedupe FAT pasangan ſ/S adalah folder
        // yang sama; entri kedua tak dipertahankan.
        assertEquals(
            listOf("/storage/6EC3-C749/Stuff"),
            StoragePrefs.cleanFolderList(
                listOf(
                    "/storage/6EC3-C749/Stuff",
                    "/storage/6EC3-C749/\u017Ftuff"
                )
            )
        )
        // Issue #3041: penyeberangan batas lewat alias mount.
        // Ekspektasi port-storage-maraton10.py.
        assertEquals(
            emptyList<String>(),
            StoragePrefs.cleanFolderList(
                listOf(
                    "/data/media/0/Download/../../10/Download",
                    "/mnt/media_rw/6EC3-C749/Download/../../Download",
                    "/mnt/runtime/write/6EC3-C749/../Download",
                    "/mnt/runtime/write/emulated/0/../10/Download",
                    "/mnt/user/0/emulated/0/../10/Download",
                    "/mnt/sdcard/Download/../../etc",
                    "/data/media",
                    "/mnt/media_rw",
                    "/mnt/runtime/write/emulated"
                )
            )
        )
        assertEquals(
            listOf(
                "/data/media/0/Download/../Movies",
                "/mnt/media_rw/6EC3-C749/Movies/../Music",
                "/mnt/runtime/write/emulated/0/Download/../Movies",
                "/data/media/0"
            ),
            StoragePrefs.cleanFolderList(
                listOf(
                    "/data/media/0/Download/../Movies",
                    "/mnt/media_rw/6EC3-C749/Movies/../Music",
                    "/mnt/runtime/write/emulated/0/Download/../Movies",
                    "/data/media/0"
                )
            )
        )
    }

    @Test
    fun `setGalleryFolders - simpan lewat mergeFolderOverflow`() {
        // Setter wajib melestarikan overflow warisan di atas
        // plafon baris (issue #2887), bukan cleanFolderList
        // berplafon yang menghapusnya permanen.
        assertTrue("setGalleryFolders harus memakai mergeFolderOverflow", setterBody("fun setGalleryFolders(").contains("mergeFolderOverflow("))
        assertTrue("setGalleryFolders tak boleh lagi join mentah", !setterBody("fun setGalleryFolders(").contains("folders.joinToString"))
    }

    @Test
    fun `setExtraFolders - tetap lewat mergeFolderOverflow yang sama`() {
        assertTrue("setExtraFolders harus memakai mergeFolderOverflow", setterBody("fun setExtraFolders(").contains("mergeFolderOverflow("))
    }

    @Test
    fun `overflow folder warisan lestari sesudah simpan dari baris tampil`() {
        // Ekspektasi port Python 1:1 port-2887.py (5 kasus OK,
        // issue #2887): 80 tersimpan, hapus 1 baris tampil lalu
        // Simpan = 63 tampil + 16 overflow utuh, bukan 63 saja.
        val stored = (0 until 80).map { "/storage/emulated/0/f$it" }
        val saved = StoragePrefs.mergeFolderOverflow(stored.take(63), stored)
        assertEquals(79, saved.size)
        assertEquals(stored.drop(64), saved.drop(63))
        assertEquals(
            listOf(folder, other),
            StoragePrefs.mergeFolderOverflow(listOf(folder, other), listOf(folder, other))
        )
        val withOverflow = StoragePrefs.mergeFolderOverflow(
            stored.take(63) + stored[70], stored
        )
        assertEquals(1, withOverflow.count { it == stored[70] })
        assertEquals(
            stored.drop(64),
            StoragePrefs.mergeFolderOverflow(emptyList(), stored)
        )
        assertEquals(
            stored.take(10),
            StoragePrefs.mergeFolderOverflow(stored.take(10), stored.take(64))
        )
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
        assertTrue("getExtraFolders harus membersihkan duplikat warisan", getterBody("fun getExtraFolders(").contains("cachedCleanFolderList"))
    }

    @Test
    fun `getGalleryFolders - baca lewat cleanFolderList`() {
        assertTrue("getGalleryFolders harus membersihkan duplikat warisan", getterBody("fun getGalleryFolders(").contains("cachedCleanFolderList"))
    }

    @Test
    fun `cleanFolderList berplafon jumlah dan panjang path`() {
        // Issue #2829, ekspektasi port-ui6.py.
        val many = (0 until 200).map { "/storage/f$it" }
        assertEquals(64, StoragePrefs.cleanFolderList(many, 64).size)
        // Issue #2874: baca tanpa plafon mempertahankan semua
        // folder warisan (ekspektasi port2874.py).
        assertEquals(
            200, StoragePrefs.cleanFolderList(many, Int.MAX_VALUE).size
        )
        // Getter membaca tanpa plafon lewat cache pembersihan
        // (issue #3008): daftar warisan utuh tetap lestari,
        // tetapi tak dibersihkan ulang tiap panggilan.
        assertTrue(
            "getter folder harus membaca tanpa plafon baris",
            getterBody("fun getExtraFolders(")
                .contains("cachedCleanFolderList") &&
                getterBody("fun getGalleryFolders(")
                    .contains("cachedCleanFolderList") &&
                prefsSource().contains("folderListCache")
        )
        // Berhenti dini berplafon setara rantai lama
        // (port-util-maraton9.py).
        assertEquals(
            listOf("/storage/emulated/0/A", "/storage/emulated/0/B"),
            StoragePrefs.cleanFolderList(
                listOf(
                    "/storage/emulated/0/A", " /storage/emulated/0/A ",
                    "relatif", "", "/storage/emulated/0/B",
                    "/storage/emulated/0/C"
                ),
                2
            )
        )
        assertEquals(
            emptyList<String>(),
            StoragePrefs.cleanFolderList(listOf("/" + "a".repeat(5000)))
        )
    }
}
