package com.tasirin.httpdownloadmanager.util

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Tes serve M1 (#1644, T12 #1704): vonis jalur serve untuk video
 *  galeri — token media untuk video di luar folder terpilih DITOLAK
 *  (404) walau token valid; video di dalam folder terpilih tetap
 *  lolos. Mengunci fungsi PRODUKSI isGalleryVideoAllowed (dipakai
 *  isMediaUriAllowedFresh), bukan helper uji — gerbang scan saja
 *  (GalleryFolderFilterTest) tidak membuktikan perbaikan serve. */
class GalleryServeFilterTest {

    private val root = "/storage/emulated/0"
    private val movies = "$root/Movies"

    private fun sajikan(
        dataPath: String?,
        relativePath: String?,
        selectedFolders: List<String>,
        volumeName: String? = null
    ): Boolean = MediaLibrary.isGalleryVideoAllowed(
        selectedFolders, dataPath, relativePath, volumeName, root
    )

    @Test
    fun `tanpa folder terpilih - semua video lolos (A1, galeri memindai semua)`() {
        assertTrue(sajikan("/x/WhatsApp/Media/a.mp4", "WhatsApp/Media/", emptyList()))
        assertTrue(sajikan(null, null, emptyList()))
    }

    @Test
    fun `di dalam folder terpilih - lolos lewat relatif maupun absolut`() {
        assertTrue(sajikan(null, "Movies/", listOf(movies), "external_primary"))
        assertTrue(sajikan("$movies/a.mp4", null, listOf(movies)))
        assertTrue(sajikan("$movies/Sub/a.mp4", "Movies/Sub/", listOf(movies), "external_primary"))
    }

    @Test
    fun `di luar folder terpilih - ditolak walau token valid (skenario M1)`() {
        // Folder galeri hanya Movies; video pribadi di WhatsApp/Media
        // ditempa tokennya dari ID berurutan -> serve harus 404.
        assertFalse(
            sajikan(null, "WhatsApp/Media/", listOf(movies), "external_primary")
        )
        assertFalse(
            sajikan("$root/WhatsApp/Media/a.mp4", null, listOf(movies))
        )
        assertFalse(
            sajikan("$root/Telegram/a.mp4", "Telegram/", listOf(movies), "external_primary")
        )
        assertFalse(
            sajikan("$root/ScreenRecordings/a.mp4", null, listOf(movies))
        )
    }

    @Test
    fun `volume sekunder - relatif ditolak, absolut lolos (seperti scan)`() {
        assertFalse(
            sajikan(null, "Movies/", listOf(movies), volumeName = "1234-ABCD")
        )
        assertTrue(
            sajikan("$movies/a.mp4", null, listOf(movies), volumeName = "1234-ABCD")
        )
    }

    @Test
    fun `alias root dan beda huruf - lolos seperti scan`() {
        assertTrue(sajikan("/sdcard/Movies/a.mp4", null, listOf(movies)))
        assertTrue(sajikan(null, "movies/", listOf(movies), "external_primary"))
    }

    @Test
    fun `seluruh root terpilih - semua video lolos`() {
        assertTrue(sajikan(null, "WhatsApp/Media/", listOf(root), "external_primary"))
        assertTrue(sajikan("$root/Telegram/a.mp4", null, listOf(root)))
    }
}
