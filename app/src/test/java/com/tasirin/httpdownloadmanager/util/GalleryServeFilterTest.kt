package com.tasirin.httpdownloadmanager.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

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
    fun `alias root lolos, sibling beda kapital primer ditolak`() {
        // Issue #2833: volume primer case-sensitive, folder movies
        // adalah folder lain yang tak dipilih pemilik.
        assertTrue(sajikan("/sdcard/Movies/a.mp4", null, listOf(movies)))
        assertFalse(sajikan(null, "movies/", listOf(movies), "external_primary"))
        assertFalse(sajikan("$root/movies/privat.mp4", null, listOf(movies)))
        assertFalse(sajikan("/sdcard/movies/privat.mp4", null, listOf(movies)))
        // Volume sekunder FAT memang tak membedakan kapital.
        assertTrue(
            sajikan(
                null, "movies/", listOf("/storage/ABCD-1234/Movies"),
                volumeName = "ABCD-1234"
            )
        )
        assertTrue(
            sajikan(
                "/storage/ABCD-1234/movies/a.mp4", null,
                listOf("/storage/ABCD-1234/Movies")
            )
        )
    }

    @Test
    fun `seluruh root terpilih - semua video lolos`() {
        assertTrue(sajikan(null, "WhatsApp/Media/", listOf(root), "external_primary"))
        assertTrue(sajikan("$root/Telegram/a.mp4", null, listOf(root)))
    }

    @Test
    fun `folder symlink titik-titik dinilai ke target OS bukan leksikal`() {
        // Issue #2893: link -> Private/Sub, jadi link/../Movies
        // adalah Private/Movies; folder Movies senama tak dipilih.
        val base = Files.createTempDirectory("galeri2893").toFile().canonicalFile
        try {
            File(base, "Private/Sub").mkdirs()
            File(base, "Private/Movies").mkdirs()
            File(base, "Movies").mkdirs()
            Files.createSymbolicLink(
                File(base, "link").toPath(), File(base, "Private/Sub").toPath()
            )
            val selected = listOf("${base.path}/link/../Movies")
            fun allowed(data: String?, rel: String?): Boolean =
                MediaLibrary.isGalleryVideoAllowed(
                    selected, data, rel, "external_primary", base.path
                )
            assertTrue(allowed(null, "Private/Movies/"))
            assertFalse(allowed(null, "Movies/"))
            assertTrue(allowed("${base.path}/Private/Movies/a.mp4", null))
            assertFalse(allowed("${base.path}/Movies/a.mp4", null))
            assertEquals(
                "external_primary" to "Private/Movies",
                MediaLibrary.folderVolumeRelative(selected[0], base.path)
            )
        } finally {
            base.deleteRecursively()
        }
    }

    @Test
    fun `baris mediastore ber titik-titik ditolak walau prefix folder cocok`() {
        // Issue #2896: DATA/RELATIVE_PATH Movies/../Secret tak
        // boleh lolos saringan folder Movies.
        assertFalse(
            sajikan("$root/Movies/../Secret/x.mp4", null, listOf(movies))
        )
        assertFalse(
            sajikan(null, "Movies/../Secret/", listOf(movies), "external_primary")
        )
        assertTrue(sajikan("$root/Movies/..hidden/x.mp4", null, listOf(movies)))
        assertFalse(MediaLibrary.hasDotDotSegment("Movies/a..b"))
        assertTrue(MediaLibrary.hasDotDotSegment("Movies/../Secret"))
    }
}
