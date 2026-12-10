package com.tasirin.httpdownloadmanager.util

import com.tasirin.httpdownloadmanager.SourceLocator
import java.io.File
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
        assertTrue(src.contains("it.name == \".nomedia\""))
    }

    private fun source(rel: String): String {
        val found = SourceLocator.findSource(rel)
        assertTrue(
            "$rel tidak ditemukan (user.dir=" + System.getProperty("user.dir") + ")",
            found != null
        )
        return found!!.readText()
    }
}
