package com.tasirin.httpdownloadmanager.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Issue #515: kunci dedupe galeri harus menyatukan entri MediaStore
 *  ber-DATA null (tanpa filePath, hanya relativePath + nama) dengan
 *  pasangan filesystem-nya (filePath absolut di bawah root galeri). */
class MediaLibraryDedupeTest {

    private val root = "/storage/emulated/0"

    @Test
    fun `baris MediaStore DATA null menyatu dengan pasangan filesystem`() {
        val dariMediaStore = MediaLibrary.kunciDedupeGaleri(
            filePath = null,
            relativePath = "Movies/",
            name = "film.mp4",
            contentUri = "content://media/external/video/media/42",
            token = "u:42",
            galleryRoot = root
        )
        val dariFilesystem = MediaLibrary.kunciDedupeGaleri(
            filePath = "/storage/emulated/0/Movies/film.mp4",
            relativePath = null,
            name = "film.mp4",
            contentUri = null,
            token = "f:/storage/emulated/0/Movies/film.mp4",
            galleryRoot = root
        )
        assertEquals(dariFilesystem, dariMediaStore)
    }

    @Test
    fun `alias root primer menyatu dengan path kanonik (issue 2779)`() {
        val kanonik = MediaLibrary.kunciDedupeGaleri(
            "/storage/emulated/0/Movies/film.mp4", null, "film.mp4",
            null, "f:x", root
        )
        for (alias in listOf(
            "/sdcard/Movies/film.mp4",
            "/storage/self/primary/Movies/film.mp4",
            "/mnt/sdcard/Movies/film.mp4",
            "/storage/emulated/legacy/Movies/film.mp4"
        )) {
            assertEquals(
                kanonik,
                MediaLibrary.kunciDedupeGaleri(
                    alias, null, "film.mp4", null, "f:y", root
                )
            )
        }
        assertEquals("rel:Movies/film.mp4", kanonik)
    }

    @Test
    fun `berkas berbeda tetap berbeda kunci`() {
        val a = MediaLibrary.kunciDedupeGaleri(
            null, "Movies/", "a.mp4", "content://x/1", "u:1", root
        )
        val b = MediaLibrary.kunciDedupeGaleri(
            null, "Movies/", "b.mp4", "content://x/2", "u:2", root
        )
        assertNotEquals(a, b)
    }

    private fun entriFs(nama: String, durasi: Long = 0L) = MediaLibrary.MediaEntry(
        name = nama, size = 100L, modified = 1L, isVideo = true,
        token = "f:/storage/emulated/0/Movies/$nama",
        filePath = "/storage/emulated/0/Movies/$nama",
        durationMs = durasi
    )

    private fun entriMs(nama: String, durasi: Long) = MediaLibrary.MediaEntry(
        name = nama, size = 100L, modified = 1L, isVideo = true,
        token = "u:42",
        contentUri = "content://media/external/video/media/42",
        relativePath = "Movies/",
        durationMs = durasi
    )

    private fun kunci(e: MediaLibrary.MediaEntry) = MediaLibrary.kunciDedupeGaleri(
        e.filePath, e.relativePath, e.name, e.contentUri, e.token, root,
        volumeName = e.volumeName
    )

    @Test
    fun `dedupeGaleri - durasi MediaStore diadopsi entri filesystem yang lebih dulu`() {
        // Issue #1423: ekspektasi dibuktikan port-1423.py (port 1:1).
        // Kunci kedua entri ini sama (kasus uji pertama di kelas ini).
        val hasil = MediaLibrary.dedupeGaleri(
            listOf(entriFs("film.mp4"), entriMs("film.mp4", 5000L)), ::kunci
        )
        assertEquals(1, hasil.size)
        // Identitas entri pertama (token filesystem) dipertahankan,
        // durasinya diadopsi dari baris MediaStore.
        assertEquals("f:/storage/emulated/0/Movies/film.mp4", hasil[0].token)
        assertEquals(5000L, hasil[0].durationMs)
    }

    @Test
    fun `dedupeGaleri - entri pertama berdurasi menang utuh`() {
        val hasil = MediaLibrary.dedupeGaleri(
            listOf(entriMs("film.mp4", 5000L), entriFs("film.mp4")), ::kunci
        )
        assertEquals(1, hasil.size)
        assertEquals("u:42", hasil[0].token)
        assertEquals(5000L, hasil[0].durationMs)
        // Keduanya tanpa durasi -> tetap 0; keduanya berdurasi ->
        // durasi entri pertama yang dipertahankan.
        val nol = MediaLibrary.dedupeGaleri(
            listOf(entriFs("film.mp4"), entriMs("film.mp4", 0L)), ::kunci
        )
        assertEquals(0L, nol[0].durationMs)
        val dua = MediaLibrary.dedupeGaleri(
            listOf(entriFs("film.mp4", 3000L), entriMs("film.mp4", 5000L)), ::kunci
        )
        assertEquals(3000L, dua[0].durationMs)
    }

    @Test
    fun `dedupeGaleri - adopsi dari duplikat ketiga dan urutan kemunculan pertama`() {
        val hasil = MediaLibrary.dedupeGaleri(
            listOf(
                entriFs("a.mp4"), entriFs("b.mp4", 100L), entriMs("a.mp4", 7000L)
            ), ::kunci
        )
        assertEquals(listOf("a.mp4", "b.mp4"), hasil.map { it.name })
        assertEquals(7000L, hasil[0].durationMs)
        assertEquals(100L, hasil[1].durationMs)
    }

    @Test
    fun `berkas di akar volume ber-relativePath kosong menyatu dengan filesystem`() {
        // Issue #525: RELATIVE_PATH "" (atau "/") untuk berkas tepat
        // di akar volume — kuncinya harus sama dengan pasangan
        // filesystem <root>/<nama>, bukan jatuh ke uri:.
        val dariMediaStore = MediaLibrary.kunciDedupeGaleri(
            filePath = null,
            relativePath = "",
            name = "akar.mp4",
            contentUri = "content://media/external/video/media/7",
            token = "u:7",
            galleryRoot = root
        )
        val dariMediaStoreSlash = MediaLibrary.kunciDedupeGaleri(
            null, "/", "akar.mp4", "content://media/external/video/media/7", "u:7", root
        )
        val dariFilesystem = MediaLibrary.kunciDedupeGaleri(
            filePath = "/storage/emulated/0/akar.mp4",
            relativePath = null,
            name = "akar.mp4",
            contentUri = null,
            token = "f:1",
            galleryRoot = root
        )
        assertEquals(dariFilesystem, dariMediaStore)
        assertEquals(dariFilesystem, dariMediaStoreSlash)
    }

    @Test
    fun `volume sekunder tidak menyatu dengan berkas senama di primer`() {
        // Issue #532: relativePath relatif terhadap volume ASAL —
        // entri SD card ber-DATA null tidak boleh berkunci rel: yang
        // sama dengan berkas berbeda senama di akar primer.
        val dariSdCard = MediaLibrary.kunciDedupeGaleri(
            filePath = null,
            relativePath = "",
            name = "akar.mp4",
            contentUri = "content://media/external/volume_sd/video/media/9",
            token = "u:9",
            galleryRoot = root,
            volumeName = "external"
        )
        val dariFilesystemPrimer = MediaLibrary.kunciDedupeGaleri(
            filePath = "/storage/emulated/0/akar.mp4",
            relativePath = null,
            name = "akar.mp4",
            contentUri = null,
            token = "f:1",
            galleryRoot = root
        )
        assertNotEquals(dariFilesystemPrimer, dariSdCard)
        // Volume primer bernama eksplisit tetap menyatu seperti biasa.
        val dariPrimer = MediaLibrary.kunciDedupeGaleri(
            null, "", "akar.mp4", "content://x/7", "u:7", root,
            volumeName = "external_primary"
        )
        assertEquals(dariFilesystemPrimer, dariPrimer)
    }

    @Test
    fun `tanpa relativePath jatuh ke contentUri seperti sebelumnya`() {
        val kunci = MediaLibrary.kunciDedupeGaleri(
            null, null, "a.mp4", "content://x/1", "u:1", root
        )
        assertEquals("uri:content://x/1", kunci)
    }

    // ---- M3 (#1646): pasangan SAF-vs-MediaStore ----

    private val safPrimerUri =
        "content://com.android.externalstorage.documents/tree/primary%3AMovies" +
            "/document/primary%3AMovies%2FVID.mp4"
    private val safSdUri =
        "content://com.android.externalstorage.documents/tree/1234-ABCD%3AMovies" +
            "/document/1234-ABCD%3AMovies%2FVID.mp4"

    private fun kunciSaf(uri: String, nama: String): String {
        val (rel, vol) = MediaLibrary.safExternalRelative(uri)
            ?: throw AssertionError("SAF URI tak terurai: $uri")
        return MediaLibrary.kunciDedupeGaleri(
            null, rel, nama, uri, "u:token", root, volumeName = vol
        )
    }

    @Test
    fun `safExternalRelative - primer, sekunder, akar, dan tak terurai`() {
        assertEquals(
            "Movies/" to "external_primary",
            MediaLibrary.safExternalRelative(safPrimerUri)
        )
        assertEquals(
            "Movies/" to "1234-ABCD",
            MediaLibrary.safExternalRelative(safSdUri)
        )
        // Berkas di akar volume: relativePath "".
        assertEquals(
            "" to "external_primary",
            MediaLibrary.safExternalRelative(
                "content://com.android.externalstorage.documents/document/primary%3AVID.mp4"
            )
        )
        // Nama folder mengandung '+' (%2B) dan spasi (%20) tetap utuh —
        // '+' mentah tak boleh jadi spasi seperti URLDecoder polos.
        assertEquals(
            "A+B C/" to "external_primary",
            MediaLibrary.safExternalRelative(
                "content://com.android.externalstorage.documents/document/primary%3AA%2BB%20C%2FVID.mp4"
            )
        )
        // Provider lain / tanpa /document/ / tanpa ':' -> null.
        assertNull(
            MediaLibrary.safExternalRelative(
                "content://com.android.providers.downloads.documents/document/123"
            )
        )
        assertNull(
            MediaLibrary.safExternalRelative(
                "content://com.android.externalstorage.documents/tree/primary%3AMovies"
            )
        )
        assertNull(
            MediaLibrary.safExternalRelative(
                "content://com.android.externalstorage.documents/document/tanpa-titik-dua"
            )
        )
    }

    @Test
    fun `secondaryVolumeRelative - UUID lolos, emulated dan self tidak`() {
        assertEquals(
            "1234-ABCD" to "Movies/VID.mp4",
            MediaLibrary.secondaryVolumeRelative("/storage/1234-ABCD/Movies/VID.mp4")
        )
        assertNull(MediaLibrary.secondaryVolumeRelative("/storage/emulated/0/Movies/VID.mp4"))
        assertNull(MediaLibrary.secondaryVolumeRelative("/storage/self/primary/Movies/VID.mp4"))
        assertNull(MediaLibrary.secondaryVolumeRelative("/mnt/media_rw/1234-ABCD/VID.mp4"))
        assertNull(MediaLibrary.secondaryVolumeRelative("/storage/1234-ABCD"))
    }

    @Test
    fun `pasangan SAF-vs-MediaStore primer menyatu`() {
        val dariSaf = kunciSaf(safPrimerUri, "VID.mp4")
        // Baris MediaStore ber-DATA terisi.
        val dariMsData = MediaLibrary.kunciDedupeGaleri(
            "/storage/emulated/0/Movies/VID.mp4", null, "VID.mp4",
            "content://media/external/video/media/42", "u:42", root
        )
        // Baris MediaStore ber-DATA null (Android 11+).
        val dariMsRel = MediaLibrary.kunciDedupeGaleri(
            null, "Movies/", "VID.mp4",
            "content://media/external/video/media/42", "u:42", root,
            volumeName = "external_primary"
        )
        assertEquals("rel:Movies/VID.mp4", dariSaf)
        assertEquals(dariMsData, dariSaf)
        assertEquals(dariMsRel, dariSaf)
    }

    @Test
    fun `pasangan SAF-vs-MediaStore sekunder menyatu lewat kunci vol`() {
        val dariSaf = kunciSaf(safSdUri, "VID.mp4")
        val dariMsData = MediaLibrary.kunciDedupeGaleri(
            "/storage/1234-ABCD/Movies/VID.mp4", null, "VID.mp4",
            "content://media/external/video/media/9", "u:9", root
        )
        val dariMsRel = MediaLibrary.kunciDedupeGaleri(
            null, "Movies/", "VID.mp4",
            "content://media/external/video/media/9", "u:9", root,
            volumeName = "1234-ABCD"
        )
        assertEquals("vol:1234-ABCD:Movies/VID.mp4", dariSaf)
        assertEquals(dariMsData, dariSaf)
        assertEquals(dariMsRel, dariSaf)
        // ...tetapi TIDAK menyatu dengan berkas senama di primer (#532).
        val dariPrimer = MediaLibrary.kunciDedupeGaleri(
            "/storage/emulated/0/Movies/VID.mp4", null, "VID.mp4",
            null, "f:x", root
        )
        assertNotEquals(dariPrimer, dariSaf)
    }

    @Test
    fun `dedupeGaleri - SAF dan MediaStore jadi satu entri (skenario M3)`() {
        val (rel, vol) = MediaLibrary.safExternalRelative(safPrimerUri)!!
        val entriSaf = MediaLibrary.MediaEntry(
            name = "VID.mp4", size = 100L, modified = 2L, isVideo = true,
            token = "u:saf", contentUri = safPrimerUri,
            relativePath = rel, volumeName = vol
        )
        val entriMs = MediaLibrary.MediaEntry(
            name = "VID.mp4", size = 100L, modified = 1L, isVideo = true,
            token = "u:42", contentUri = "content://media/external/video/media/42",
            filePath = "/storage/emulated/0/Movies/VID.mp4",
            durationMs = 9000L
        )
        val hasil = MediaLibrary.dedupeGaleri(listOf(entriSaf, entriMs), ::kunci)
        assertEquals(1, hasil.size)
        // Entri pertama (SAF) dipertahankan, durasi MediaStore diadopsi.
        assertEquals("u:saf", hasil[0].token)
        assertEquals(9000L, hasil[0].durationMs)
    }
}
