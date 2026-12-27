package com.tasirin.httpdownloadmanager.util

import com.tasirin.httpdownloadmanager.SourceLocator
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GalleryFolderFilterTest {

    private val root = "/storage/emulated/0"
    private val folder = "$root/DCIM/Camera"

    // Menyusun jalur PRODUKSI persis: gerbang level scan (daftar kosong =
    // tanpa saringan) + allowedFoldersFor + inSelectedFoldersPrecomputed
    // yang dipakai scan per baris. Dulu uji memanggil wrapper
    // isInGalleryFolders yang tak pernah dijalankan produksi (issue #684).
    private fun tampil(
        dataPath: String?,
        relativePath: String?,
        externalRoot: String,
        selectedFolders: List<String>,
        volumeName: String? = null
    ): Boolean {
        if (selectedFolders.isEmpty()) return true
        return MediaLibrary.inSelectedFoldersPrecomputed(
            dataPath, relativePath,
            MediaLibrary.allowedFoldersFor(selectedFolders, externalRoot),
            volumeName
        )
    }

    @Test
    fun `tanpa filter folder - semua item tampil`() {
        assertTrue(tampil("/x/a.mp4", null, root, emptyList()))
        assertTrue(tampil(null, null, root, emptyList()))
    }

    @Test
    fun `volume sekunder - cabang relatif ditolak, cabang path absolut tetap sah`() {
        // Issue #538: relativePath baris SD card relatif terhadap
        // volume asalnya, bukan root primer — walau nama relatifnya
        // sama persis dengan folder terpilih, ia tidak boleh lolos
        // lewat cabang relatif. Primer bernama eksplisit tetap lolos.
        val movies = "$root/Movies"
        assertFalse(
            tampil(null, "Movies/", root, listOf(movies), volumeName = "external")
        )
        assertTrue(
            tampil(null, "Movies/", root, listOf(movies), volumeName = "external_primary")
        )
        // Baris volume sekunder ber-DATA terisi diputuskan path absolutnya.
        assertTrue(
            tampil("$movies/VID.mp4", null, root, listOf(movies), volumeName = "external")
        )
    }

    @Test
    fun `folder galeri alias primer cocok untuk baris DATA null`() {
        // Issue #2542 (port Python 1:1 /tmp/port_2542.py).
        assertEquals(
            "external_primary" to "Movies",
            MediaLibrary.folderVolumeRelative("/sdcard/Movies", root)
        )
        assertEquals(
            "external_primary" to "Movies",
            MediaLibrary.folderVolumeRelative(
                "/storage/self/primary/Movies", root
            )
        )
        assertEquals(
            "external_primary" to "",
            MediaLibrary.folderVolumeRelative("/storage/emulated/legacy", root)
        )
        assertTrue(
            tampil(
                null, "Movies/", root, listOf("/sdcard/Movies"),
                volumeName = "external_primary"
            )
        )
        assertTrue(
            tampil("$root/Movies/VID.mp4", null, root, listOf("/sdcard/Movies"))
        )
    }

    @Test
    fun `path absolut - file di folder atau subfolder cocok`() {
        assertTrue(tampil("$folder/VID.mp4", null, root, listOf(folder)))
        assertTrue(tampil("$folder/sub/VID.mp4", null, root, listOf(folder)))
        assertTrue(tampil(folder, null, root, listOf(folder)))
    }

    @Test
    fun `path absolut - di luar folder terpilih ditolak`() {
        assertFalse(tampil("$root/Movies/VID.mp4", null, root, listOf(folder)))
        assertFalse(tampil("$root/Dcim/VID.mp4", null, root, listOf(folder)))
    }

    @Test
    fun `path absolut - beda huruf besar primer ditolak, sekunder FAT cocok`() {
        // Issue #2833: volume primer case-sensitive sehingga sibling
        // beda kapital adalah folder lain; hanya volume sekunder
        // FAT/exFAT yang tetap longgar.
        assertFalse(tampil("$root/dcim/camera/VID.mp4", null, root, listOf(folder)))
        assertFalse(tampil("$root/DCIM/Camera/Sub/VID.mp4", null, root, listOf(folder.lowercase())))
        assertTrue(
            tampil(
                "/storage/ABCD-1234/dcim/camera/VID.mp4", null, root,
                listOf("/storage/ABCD-1234/DCIM/Camera")
            )
        )
    }

    @Test
    fun `path absolut - alias root primer cocok dengan folder asli`() {
        // Android 5-6: DATA kadang memakai symlink /sdcard atau /mnt/sdcard
        // padahal folder galeri disimpan dengan /storage/emulated/0.
        assertTrue(tampil("/sdcard/DCIM/Camera/VID.mp4", null, root, listOf(folder)))
        assertTrue(tampil("/mnt/sdcard/DCIM/Camera/sub/VID.mp4", null, root, listOf(folder)))
        assertTrue(tampil("/storage/emulated/legacy/DCIM/Camera/VID.mp4", null, root, listOf(folder)))
    }

    @Test
    fun `path absolut - volume lain dengan nama folder sama tidak ikut`() {
        // Folder galeri hanya bisa di bawah root primer; jangan menyeret
        // video dari USB/SD eksternal yang kebetulan punya folder senama.
        assertFalse(tampil("/storage/9999-ABCD/DCIM/Camera/VID.mp4", null, root, listOf(folder)))
    }

    @Test
    fun `relative path MediaStore - cocok walau DATA null`() {
        // Android 11+: DATA bisa null, RELATIVE_PATH = "DCIM/Camera/"
        assertTrue(tampil(null, "DCIM/Camera/VID.mp4", root, listOf(folder)))
        assertTrue(tampil(null, "DCIM/Camera/sub/VID.mp4", root, listOf(folder)))
        assertTrue(tampil(null, "DCIM/Camera/", root, listOf(folder)))
    }

    @Test
    fun `relative path MediaStore - di luar folder terpilih ditolak`() {
        assertFalse(tampil(null, "Movies/VID.mp4", root, listOf(folder)))
        assertFalse(tampil(null, "Download/VID.mp4", root, listOf(folder)))
    }

    @Test
    fun `relative path MediaStore - beda huruf besar primer ditolak`() {
        // Issue #2833: RELATIVE_PATH primer dinilai eksak juga.
        assertFalse(tampil(null, "dcim/camera/VID.mp4", root, listOf(folder)))
        assertTrue(tampil(null, "DCIM/Camera/VID.mp4", root, listOf(folder)))
    }

    @Test
    fun `entry tanpa path sama sekali - ditolak saat filter aktif`() {
        // Bug lama: SAF/MediaStore tanpa DATA ikut tampil walau di luar pilihan.
        assertFalse(tampil(null, null, root, listOf(folder)))
    }

    @Test
    fun `plafon entri pindai galeri`() {
        // Issue #2298.
        assertFalse(MediaLibrary.isGalleryScanFull(2999))
        assertTrue(MediaLibrary.isGalleryScanFull(3000))
        assertTrue(MediaLibrary.isGalleryScanFull(3001))
        // Issue #2535 (port Python 1:1 /tmp/port_2535.py): blok
        // folder terpilih beranggaran sendiri melewati plafon global.
        assertTrue(MediaLibrary.galleryAddAllowed(2999, bypassGlobalCap = false))
        assertFalse(MediaLibrary.galleryAddAllowed(3000, bypassGlobalCap = false))
        assertTrue(MediaLibrary.galleryAddAllowed(3000, bypassGlobalCap = true))
        assertTrue(MediaLibrary.galleryAddAllowed(6000, bypassGlobalCap = true))
    }

    @Test
    fun `ambang modified blok folder terpilih`() {
        // Issue #2582; ekspektasi port Python 1:1
        // (audit-dm-20261225-2/port-2582.py).
        assertEquals(
            Long.MIN_VALUE,
            MediaLibrary.selectedScanCutoff(listOf(10L, 20L), cap = 3)
        )
        assertEquals(
            10L, MediaLibrary.selectedScanCutoff(listOf(10L, 20L, 30L), cap = 3)
        )
        assertEquals(
            20L,
            MediaLibrary.selectedScanCutoff(listOf(30L, 10L, 20L, 40L), cap = 3)
        )
        val cutoff = MediaLibrary.selectedScanCutoff(listOf(10L, 20L, 30L), cap = 3)
        assertFalse(MediaLibrary.selectedScanCandidateAllowed(10L, cutoff))
        assertFalse(MediaLibrary.selectedScanCandidateAllowed(9L, cutoff))
        assertTrue(MediaLibrary.selectedScanCandidateAllowed(11L, cutoff))
        assertTrue(
            MediaLibrary.selectedScanCandidateAllowed(
                1L, MediaLibrary.selectedScanCutoff(listOf(100L, 200L), cap = 3)
            )
        )
    }

    @Test
    fun `gerbang blok folder terpilih sebelum take kuota`() {
        // Issue #2623; semantik urutan dibuktikan port Python 1:1
        // (audit-dm-20261225-3/port-2623.py): filter gerbang yang
        // malas sebelum take membuat kandidat ditolak tak menghabiskan
        // kuota, dan kunci yang baru ditambah menolak duplikat walk
        // berikutnya. scanUncached butuh Context, jadi urutan rantai
        // dikunci lewat sumber (preseden FlatScanSymlinkTest).
        val rel = "src/main/java/com/tasirin/httpdownloadmanager/util/MediaLibrary.kt"
        val found = SourceLocator.findSource(rel)
        assertTrue("MediaLibrary.kt tidak ditemukan", found != null)
        val src = found!!.readText()
        val gate = src.indexOf("candidateKey !in existingKeys")
        val cutoff = src.indexOf("file.lastModified(), scanCutoff")
        val take = src.indexOf(".take((GALLERY_MAX_ENTRIES - addedByScan)")
        assertTrue("gerbang kunci blok 6 harus ada", gate >= 0)
        assertTrue("gerbang ambang blok 6 harus ada", cutoff >= 0)
        assertTrue("take kuota blok 6 harus ada", take >= 0)
        assertTrue("gerbang kunci wajib sebelum take", gate < take)
        assertTrue("gerbang ambang wajib sebelum take", cutoff < take)
    }

    @Test
    fun `pilih seluruh root - semua relative path cocok`() {
        assertTrue(tampil(null, "Anything/VID.mp4", root, listOf(root)))
        assertTrue(tampil("$root/Anything/VID.mp4", null, root, listOf(root)))
        // Issue #2297: video akar volume (DATA null, RELATIVE_PATH
        // kosong) ikut terpilih; folder biasa dan tanpa info tetap tidak.
        assertTrue(tampil(null, "", root, listOf(root)))
        assertTrue(tampil(null, "/", root, listOf(root)))
        assertFalse(tampil(null, "", root, listOf(folder)))
        assertFalse(tampil(null, null, root, listOf(root)))
    }

    @Test
    fun `pilih seluruh root primer - video USB dan SD ditolak, isi primer tetap tampil`() {
        // Issue #2070: cabang whole-root di pathMatchesFolder dulu
        // mengembalikan true untuk path absolut mana pun — video dari
        // volume sekunder lolos walau hanya root primer yang dipilih.
        assertFalse(tampil("/storage/9999-ABCD/DCIM/Camera/VID.mp4", null, root, listOf(root)))
        assertFalse(tampil("/storage/9999-ABCD/VID.mp4", null, root, listOf(root)))
        assertFalse(tampil("/storage/6EC3-C749/Movies/VID.mp4", null, root, listOf(root)))
        assertTrue(tampil("$root/Movies/VID.mp4", null, root, listOf(root)))
        assertTrue(tampil("$root/VID.mp4", null, root, listOf(root)))
        assertTrue(tampil("$root/DCIM/Camera/sub/VID.mp4", null, root, listOf(root)))
        // Alias root primer tetap sah (DATA Android 5-6): itu volume
        // yang sama, bukan volume lain.
        assertTrue(tampil("/sdcard/Movies/VID.mp4", null, root, listOf(root)))
        assertTrue(tampil("/mnt/sdcard/DCIM/VID.mp4", null, root, listOf(root)))
        assertTrue(tampil("/storage/emulated/legacy/Movies/VID.mp4", null, root, listOf(root)))
        assertTrue(tampil("/SDCARD/Movies/VID.mp4", null, root, listOf(root)))
    }

    @Test
    fun `pilih seluruh root volume sekunder - alias primer tidak ikut lolos`() {
        // Whole-root di volume sekunder hanya menerima volume itu
        // sendiri; alias /sdcard adalah root primer, bukan volume ini.
        val usbRoot = "/storage/9999-ABCD"
        assertTrue(tampil("$usbRoot/Movies/VID.mp4", null, usbRoot, listOf(usbRoot)))
        assertFalse(tampil("$root/Movies/VID.mp4", null, usbRoot, listOf(usbRoot)))
        assertFalse(tampil("/sdcard/Movies/VID.mp4", null, usbRoot, listOf(usbRoot)))
    }

    @Test
    fun `prefix mirip tapi beda folder - ditolak (batas slash)`() {
        // /DCIM/Camera2 bukan subfolder /DCIM/Camera; tanpa cek batas,
        // startsWith polos ikut mencocokkan.
        assertFalse(tampil("${folder}2/VID.mp4", null, root, listOf(folder)))
        assertFalse(tampil("${folder}X/VID.mp4", null, root, listOf(folder)))
        assertFalse(tampil(null, "DCIM/Camera2/VID.mp4", root, listOf(folder)))
    }

    @Test
    fun `alias root primer - beda huruf besar tetap cocok`() {
        assertTrue(tampil("/SDCARD/DCIM/Camera/VID.mp4", null, root, listOf(folder)))
    }

    @Test
    fun `root eksternal berbeda - relative path tetap relatif ke root itu`() {
        val otherRoot = "/storage/9999-ABCD"
        val otherFolder = "$otherRoot/DCIM/Camera"
        assertTrue(tampil(null, "DCIM/Camera/VID.mp4", otherRoot, listOf(otherFolder)))
        assertFalse(tampil(null, "Movies/VID.mp4", otherRoot, listOf(otherFolder)))
    }

    // Pre-filter SQL (issue #945): campuran folder root + subfolder tidak
    // boleh membatasi kueri ke subfolder saja.
    @Test
    fun `alias mount volume sekunder dipetakan balik ke storage`() {
        // Issue #2953 (port2953.py): kanonikal folder ber-.. di
        // ROM beralias mount berbentuk /mnt/media_rw/<uuid>/...
        // dan dulu tak cocok DATA MediaStore / volume-nya null.
        assertEquals(
            "/storage/6EC3-C749/Movies",
            MediaLibrary.canonicalPrimaryFolder(
                "/mnt/media_rw/6EC3-C749/Movies"
            )
        )
        assertEquals(
            "/storage/6EC3-C749/Movies",
            MediaLibrary.canonicalPrimaryFolder(
                "/mnt/runtime/write/6EC3-C749/Movies"
            )
        )
        assertEquals(
            "6EC3-C749" to "Movies",
            MediaLibrary.folderVolumeRelative(
                "/mnt/media_rw/6EC3-C749/Movies", root
            )
        )
        assertEquals(
            "/storage/emulated/0/Movies",
            MediaLibrary.canonicalPrimaryFolder("/data/media/0/Movies")
        )
    }

    @Test
    fun `selection - root ikut dipilih berarti tanpa batasan`() {
        assertNull(
            MediaLibrary.bangunSelectionFolder(
                listOf(root, "$root/Movies"), root, "relative_path"
            )
        )
        assertNull(
            MediaLibrary.bangunSelectionFolder(
                listOf("$root/Movies", root), root, "relative_path"
            )
        )
        assertNull(
            MediaLibrary.bangunSelectionFolder(listOf(root), root, "relative_path")
        )
        assertNull(
            MediaLibrary.bangunSelectionFolder(emptyList(), root, "relative_path")
        )
    }

    @Test
    fun `selection - subfolder primer klausa substr eksak per folder`() {
        // Issue #2898: LIKE tak peka kapital menarik sibling
        // beda kapital volume primer; substr eksak tidak.
        val built = MediaLibrary.bangunSelectionFolder(
            listOf("$root/Movies", "$root/DCIM/Camera"), root, "relative_path"
        )
        assertEquals(
            "((volume_name = ?) AND (substr(relative_path, 1, ?) = ? OR relative_path = ?)) OR " +
                "((volume_name = ?) AND (substr(relative_path, 1, ?) = ? OR relative_path = ?))",
            built!!.first
        )
        assertArrayEquals(
            arrayOf(
                "external_primary", "7", "Movies/", "Movies/",
                "external_primary", "12", "DCIM/Camera/", "DCIM/Camera/"
            ),
            built.second
        )
    }

    @Test
    fun `selection - folder primer ber-emoji panjang substr code point`() {
        // Issue #2933 (port2933.py): substr SQLite menghitung
        // karakter, bukan unit UTF-16 -- "Movies <emoji>/" = 9.
        val built = MediaLibrary.bangunSelectionFolder(
            listOf("$root/Movies \uD83C\uDFAC"), root, "relative_path"
        )
        assertArrayEquals(
            arrayOf(
                "external_primary", "9",
                "Movies \uD83C\uDFAC/", "Movies \uD83C\uDFAC/"
            ),
            built!!.second
        )
    }

    @Test
    fun `plafon konsumen membatasi AllowedFolder dan klausa selection`() {
        // Issue #2934: daftar warisan 2000 folder tak lagi
        // membangun 2000 AllowedFolder / klausa SQL per scan.
        val many = (0 until 2000).map { "$root/F$it" }
        assertEquals(
            StoragePrefs.MAX_FOLDER_CONSUMER_ENTRIES,
            MediaLibrary.allowedFoldersFor(many, root).size
        )
        // Prefilter SQL dilepas di atas plafon argumen aman
        // (issue #3001): 256 folder primer = 1024 bind
        // variable melewati batas SQLite lama 999 di API
        // 29-30; saringan final yang menilai sebagai gantinya.
        assertNull(
            MediaLibrary.bangunSelectionFolder(
                many, root, "relative_path"
            )
        )
        val atCap = MediaLibrary.bangunSelectionFolder(
            (0 until 225).map { "$root/F$it" }, root, "relative_path"
        )
        assertEquals(900, atCap!!.second.size)
        assertNull(
            MediaLibrary.bangunSelectionFolder(
                (0 until 226).map { "$root/F$it" }, root, "relative_path"
            )
        )
    }

    @Test
    fun `selection - nama folder persen primer tanpa escape LIKE`() {
        // Bentuk substr eksak tak mengenal wildcard (issue #2898).
        val built = MediaLibrary.bangunSelectionFolder(
            listOf("$root/100%"), root, "relative_path"
        )
        assertArrayEquals(
            arrayOf("external_primary", "5", "100%/", "100%/"), built!!.second
        )
    }

    @Test
    fun `selection - folder volume sekunder mengikat volume dan rel-nya`() {
        // Issue #2436: dulu rel folder SSD menjadi
        // "storage/<uuid>/Movies" yang tak pernah cocok.
        val built = MediaLibrary.bangunSelectionFolder(
            listOf("/storage/ABCD-1234/Movies"), root, "relative_path"
        )
        assertArrayEquals(
            arrayOf("ABCD-1234", "Movies/%", "Movies/"), built!!.second
        )
        // Akar volume sekunder: klausa volume saja.
        val whole = MediaLibrary.bangunSelectionFolder(
            listOf("/storage/ABCD-1234"), root, "relative_path"
        )
        assertEquals("(volume_name = ?)", whole!!.first)
        assertArrayEquals(arrayOf("ABCD-1234"), whole.second)
        // Sibling berawalan sama dengan root bukan folder primer.
        assertNull(
            MediaLibrary.bangunSelectionFolder(
                listOf("/storage/emulated/0evil/Movies"), root, "relative_path"
            )
        )
    }

    @Test
    fun `volume sekunder - baris DATA null cocok dengan folder SSD terpilih`() {
        val ssdFolder = "/storage/ABCD-1234/Movies"
        assertTrue(
            tampil(null, "Movies/", root, listOf(ssdFolder), volumeName = "ABCD-1234")
        )
        assertTrue(
            tampil(
                null, "Movies/Sub/", root, listOf(ssdFolder),
                volumeName = "ABCD-1234"
            )
        )
        // Volume lain / primer senama tetap ditolak.
        assertFalse(
            tampil(null, "Movies/", root, listOf(ssdFolder), volumeName = "external_primary")
        )
        assertFalse(
            tampil(null, "Movies/", root, listOf("$root/Movies"), volumeName = "ABCD-1234")
        )
    }

    @Test
    fun `isInsideRoot - kanonikal di dalam root dan subfolder lolos, luar dan awalan mirip ditolak`() {
        // Issue #1866: walk galeri menolak symlink yang keluar dari root.
        val selected = "$root/Download"
        assertTrue(MediaLibrary.isInsideRoot(selected, selected))
        assertTrue(MediaLibrary.isInsideRoot("$selected/sub/v.mp4", selected))
        assertFalse(MediaLibrary.isInsideRoot("$root/DCIM/v.mp4", selected))
        assertFalse(MediaLibrary.isInsideRoot("/data/data/x/v.mp4", selected))
        // Batas segmen: awalan string yang sama bukan di dalam root.
        assertFalse(MediaLibrary.isInsideRoot("$selected-evil/v.mp4", selected))
        assertTrue(MediaLibrary.isInsideRoot("/storage/emulated/0/Download/v.mp4", "/"))
    }
}
