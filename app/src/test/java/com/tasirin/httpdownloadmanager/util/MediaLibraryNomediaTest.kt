package com.tasirin.httpdownloadmanager.util

import com.tasirin.httpdownloadmanager.SourceLocator
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Pengunci penghormatan `.nomedia` di walk galeri (issue #2237).
 *
 * Walk filesystem galeri hanya menyaring ekstensi — video di folder
 * yang disembunyikan pemilik/aplikasi lain lewat `.nomedia` tampil di
 * galeri (dan ikut tersaji lewat galeri remote bertoken). Semantik
 * Android: `.nomedia` di suatu folder menyembunyikan folder itu dan
 * seluruh subfoldernya.
 *
 * Predikat murninya (`hasNomediaAncestor`) dikunci di sini dengan
 * folder sementara; wiring-nya — kelima blok pindai benar-benar
 * memakainya — dikunci lewat sumber mengikuti preseden
 * `FlatScanSymlinkTest`, karena `scanUncached` butuh Context Android
 * sehingga tak bisa diuji unit JVM.
 */
class MediaLibraryNomediaTest {

    @get:Rule
    val temp = TemporaryFolder()

    private fun rootCanon(root: File) = root.canonicalPath

    @Test
    fun `folder ber-nomedia dan subfoldernya tersembunyi (issue 2237)`() {
        val root = temp.newFolder("root")
        val hidden = File(root, "hidden").apply { mkdir() }
        File(hidden, ".nomedia").createNewFile()
        val child = File(hidden, "sub").apply { mkdir() }
        assertTrue(MediaLibrary.hasNomediaAncestor(hidden, rootCanon(root)))
        assertTrue(MediaLibrary.hasNomediaAncestor(child, rootCanon(root)))
        // Folder saudara tanpa .nomedia tetap tampil.
        val visible = File(root, "visible").apply { mkdir() }
        assertFalse(MediaLibrary.hasNomediaAncestor(visible, rootCanon(root)))
    }

    @Test
    fun `nomedia di root menyembunyikan seluruh pindai (issue 2237)`() {
        val root = temp.newFolder("root")
        File(root, ".nomedia").createNewFile()
        assertTrue(MediaLibrary.hasNomediaAncestor(root, rootCanon(root)))
        val sub = File(root, "sub").apply { mkdir() }
        assertTrue(MediaLibrary.hasNomediaAncestor(sub, rootCanon(root)))
    }

    @Test
    fun `nomedia di luar root pindai tidak menyembunyikan (issue 2237)`() {
        val root = temp.newFolder("root")
        // .nomedia di leluhur DI ATAS root pindai: bukan urusan pindai ini.
        File(temp.root, ".nomedia").createNewFile()
        val sub = File(root, "sub").apply { mkdir() }
        assertFalse(MediaLibrary.hasNomediaAncestor(sub, rootCanon(root)))
        // .nomedia di cabang lain pun tak berpengaruh ke folder ini.
        val other = File(root, "other").apply { mkdir() }
        File(other, ".nomedia").createNewFile()
        assertFalse(MediaLibrary.hasNomediaAncestor(sub, rootCanon(root)))
        assertTrue(MediaLibrary.hasNomediaAncestor(other, rootCanon(root)))
    }

    @Test
    fun `nomedia berbentuk direktori bukan berkas tidak menyembunyikan (issue 2237)`() {
        val root = temp.newFolder("root")
        File(root, ".nomedia").apply { mkdir() }
        assertFalse(MediaLibrary.hasNomediaAncestor(root, rootCanon(root)))
    }

    @Test
    fun `wiring 2237 - kelima blok pindai memakai hasNomediaAncestor`() {
        val src = source(
            "src/main/java/com/tasirin/httpdownloadmanager/util/MediaLibrary.kt"
        )
        // Blok 4b (walk storage primer) dan blok 6 (walk folder
        // terpilih): pangkas subtree di onEnter.
        assertTrue(src.contains("if (hasNomediaAncestor(dir, rootCanon)) return@onEnter false"))
        assertTrue(src.contains("if (hasNomediaAncestor(d, rootCanon)) return@onEnter false"))
        // Blok 1 (listFiles folder teks) dan blok 5 (listFiles
        // Download publik): lewati folder utuh.
        assertTrue(src.contains("if (!hasNomediaAncestor(f, rootCanon))"))
        assertTrue(src.contains("if (!hasNomediaAncestor(dir, rootCanon))"))
        // Blok 2 (SAF tree): pangkas dari daftar anak yang dibaca.
        assertTrue(src.contains("childName == \".nomedia\""))
    }

    @Test
    fun `baris MediaStore di bawah nomedia tersembunyi (issue 2251)`() {
        val root = temp.newFolder("root")
        val hidden = File(root, "hidden").apply { mkdir() }
        File(hidden, ".nomedia").createNewFile()
        val video = File(hidden, "v.mp4").apply { createNewFile() }
        assertTrue(
            MediaLibrary.isMediaStoreRowNomediaHidden(
                video.absolutePath, null, null, root.absolutePath, rootCanon(root)
            )
        )
        // .nomedia di leluhur, bukan hanya folder langsung.
        val deep = File(hidden, "sub").apply { mkdir() }
        val deepVideo = File(deep, "v.mp4").apply { createNewFile() }
        assertTrue(
            MediaLibrary.isMediaStoreRowNomediaHidden(
                deepVideo.absolutePath, null, null, root.absolutePath, rootCanon(root)
            )
        )
        // Folder saudara tanpa .nomedia tetap tampil.
        val visible = File(root, "visible").apply { mkdir() }
        val visibleVideo = File(visible, "v.mp4").apply { createNewFile() }
        assertFalse(
            MediaLibrary.isMediaStoreRowNomediaHidden(
                visibleVideo.absolutePath, null, null, root.absolutePath, rootCanon(root)
            )
        )
    }

    @Test
    fun `baris tanpa DATA memakai relativePath terhadap root primer (issue 2251)`() {
        val root = temp.newFolder("root")
        val hidden = File(root, "hidden").apply { mkdir() }
        File(hidden, ".nomedia").createNewFile()
        assertTrue(
            MediaLibrary.isMediaStoreRowNomediaHidden(
                null, "hidden/", "external_primary", root.absolutePath, rootCanon(root)
            )
        )
        assertFalse(
            MediaLibrary.isMediaStoreRowNomediaHidden(
                null, "visible/", "external_primary", root.absolutePath, rootCanon(root)
            )
        )
        // Volume sekunder tanpa DATA kini dipetakan ke
        // /storage/<volume>/<rel> (issue #2542); volume itu tak ada
        // di mesin uji sehingga tak ada .nomedia yang ditemukan.
        assertFalse(
            MediaLibrary.isMediaStoreRowNomediaHidden(
                null, "hidden/", "6EC3-C749", root.absolutePath, rootCanon(root)
            )
        )
    }

    @Test
    fun `root pindai baris volume lain adalah root volumenya (issue 2251)`() {
        assertEquals(
            "/storage/6EC3-C749",
            MediaLibrary.scanRootCanonFor(
                "/storage/6EC3-C749/Movies/v.mp4",
                "/storage/emulated/0", "/storage/emulated/0"
            )
        )
        // Jalur primer (termasuk alias) jatuh ke root galeri.
        assertEquals(
            "/storage/emulated/0",
            MediaLibrary.scanRootCanonFor(
                "/sdcard/Movies/v.mp4",
                "/storage/emulated/0", "/storage/emulated/0"
            )
        )
        assertEquals(
            "/storage/emulated/0",
            MediaLibrary.scanRootCanonFor(
                "/storage/emulated/0/Movies/v.mp4",
                "/storage/emulated/0", "/storage/emulated/0"
            )
        )
    }

    @Test
    fun `wiring 2251 - blok 4 MediaStore memakai vonis nomedia sebelum baris diterima`() {
        val src = source(
            "src/main/java/com/tasirin/httpdownloadmanager/util/MediaLibrary.kt"
        )
        // Vonis dipanggil di loop kursor blok 4 dan baris tersembunyi
        // dibuang sebelum mediaStoreAccepted naik.
        assertTrue(src.contains("isMediaStoreRowNomediaHidden("))
        assertTrue(src.contains("if (nomediaHidden) continue"))
    }

    private fun source(rel: String): String {
        val found = SourceLocator.findSource(rel)
        assertTrue(
            "$rel tidak ditemukan (user.dir=" + System.getProperty("user.dir") + ")",
            found != null
        )
        return found!!.readText()
    }

    @Test
    fun `plafon skipped menagih baris nama null (issue 2645)`() {
        // Ekspektasi dibuktikan port Python 1:1
        // (audit-dm-20261225-3/port-2645.py): plafon longgar
        // 3000*4*8 = 96000 baris dilewati.
        assertFalse(MediaLibrary.scanSkippedCapReached(96_000))
        assertTrue(MediaLibrary.scanSkippedCapReached(96_001))
        assertFalse(MediaLibrary.scanSkippedCapReached(0))
    }
    @Test
    fun `anggaran ekstra nomedia global per scan (issue 2936)`() {
        // port2936.py: dulu tiap direktori raksasa membayar
        // sampai limit*8 = 160 ribu baris; kini total ekstra
        // satu scan terikat anggaran kunjungan.
        assertEquals(20_000, MediaLibrary.nomediaExtraTake(20_000, 0))
        assertEquals(5_000, MediaLibrary.nomediaExtraTake(20_000, 15_000))
        assertEquals(0, MediaLibrary.nomediaExtraTake(20_000, 20_000))
        assertEquals(0, MediaLibrary.nomediaExtraTake(20_000, 25_000))
        assertEquals(800, MediaLibrary.nomediaExtraTake(100, 0))
        assertEquals(0, MediaLibrary.nomediaExtraTake(0, 0))
    }

    @Test
    fun `pencarian nomedia ekstra tak dibebankan anggaran global (issue 2704)`() {
        val rel = "src/main/java/com/tasirin/httpdownloadmanager/util/MediaLibrary.kt"
        val src = SourceLocator.findSource(rel)!!.readText()
        assertFalse(src.contains("examined += extra"))
        assertTrue(src.contains("visitedNodes += examined"))
    }
}
