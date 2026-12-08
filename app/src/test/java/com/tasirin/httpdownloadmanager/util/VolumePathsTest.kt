package com.tasirin.httpdownloadmanager.util

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class VolumePathsTest {

    @Test
    fun `treeDocumentIdToPath - volume primer dan sekunder`() {
        assertEquals(
            "/storage/emulated/0/Download",
            VolumePaths.treeDocumentIdToPath("primary:Download")
        )
        assertEquals(
            "/storage/emulated/0/Download/Video",
            VolumePaths.treeDocumentIdToPath("primary:Download/Video")
        )
        assertEquals(
            "/storage/6EC3-C749/Movies",
            VolumePaths.treeDocumentIdToPath("6EC3-C749:Movies")
        )
        assertEquals(
            "/storage/6EC3-C749/Movies/Action",
            VolumePaths.treeDocumentIdToPath("6EC3-C749:Movies/Action")
        )
    }

    @Test
    fun `treeDocumentIdToPath - akar volume dan ID rusak ditolak`() {
        // Akar volume bukan folder extra yang sah (issue #1846).
        assertNull(VolumePaths.treeDocumentIdToPath("primary:"))
        assertNull(VolumePaths.treeDocumentIdToPath("6EC3-C749:"))
        assertNull(VolumePaths.treeDocumentIdToPath("6EC3-C749"))
        assertNull(VolumePaths.treeDocumentIdToPath(""))
        assertNull(VolumePaths.treeDocumentIdToPath(":Download"))
        assertNull(VolumePaths.treeDocumentIdToPath("emulated:Download"))
    }

    @Test
    fun `treeDocumentIdToPath - garis miring akhir dibuang`() {
        assertEquals(
            "/storage/emulated/0/Download",
            VolumePaths.treeDocumentIdToPath("primary:Download/")
        )
    }

    @Test
    fun `volumeRootOf - akar diturunkan dari direktori aplikasi volume`() {
        assertEquals(
            File("/storage/6EC3-C749"),
            VolumePaths.volumeRootOf(
                File("/storage/6EC3-C749/Android/data/com.tasirin.httpdownloadmanager/files")
            )
        )
        assertEquals(
            File("/storage/emulated/0"),
            VolumePaths.volumeRootOf(
                File("/storage/emulated/0/Android/data/com.tasirin.httpdownloadmanager/files")
            )
        )
        assertNull(VolumePaths.volumeRootOf(File("/storage/emulated/0/Download")))
        assertNull(VolumePaths.volumeRootOf(File("/data/data/com.example/files")))
    }

    @Test
    fun `volumeIdOf - primer jadi primary, sekunder jadi uuid`() {
        assertEquals("primary", VolumePaths.volumeIdOf(File("/storage/emulated/0")))
        assertEquals("6EC3-C749", VolumePaths.volumeIdOf(File("/storage/6EC3-C749")))
        assertNull(VolumePaths.volumeIdOf(File("/storage/emulated")))
        assertNull(VolumePaths.volumeIdOf(File("/storage")))
        assertNull(VolumePaths.volumeIdOf(File("/data")))
        assertNull(VolumePaths.volumeIdOf(File("/storage/emulated/0/Download")))
    }
}
