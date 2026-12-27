package com.tasirin.httpdownloadmanager.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Resolver lokasi .part folder tujuan (perintah owner 2026-12-05):
 *  folder mana yang menampung partial unduhan menurut representasi
 *  tujuannya, dan vonis lengket warisan internal. Nilai harapan
 *  dibuktikan port Python 1:1
 *  (fitur-part-folder-tujuan-20261205/port-resolver.py, 45 kasus). */
class PartialFolderTest {

    private val pub = "/storage/emulated/0/Download"

    private fun folder(
        folderPath: String = "",
        destination: String = "",
        custom: Boolean = false,
        text: String? = null,
        sdk: Int = 35,
        access: Boolean = false
    ): String? = partialFolderFor(folderPath, destination, custom, text, sdk, access, pub)

    @Test
    fun `folderPath polos absolut selalu foldernya sendiri`() {
        assertEquals("/storage/emulated/0/Download", folder(folderPath = "f:/storage/emulated/0/Download", sdk = 23))
        assertEquals("/storage/emulated/0/Download", folder(folderPath = "/storage/emulated/0/Download", sdk = 35))
        // folderPath menang atas semua representasi lain.
        assertEquals(
            "/sdcard/Movies",
            folder(folderPath = "f:/sdcard/Movies", destination = "download", custom = true, text = "/x", sdk = 35)
        )
        assertEquals("/storage/emulated/0/Download", folder(folderPath = "  f:/storage/emulated/0/Download  ", sdk = 23))
    }

    @Test
    fun `folderPath bukan path polos absolut tetap internal`() {
        assertNull(folder(folderPath = "m:Download", sdk = 23))
        assertNull(folder(folderPath = "m:Movies/Koleksi", sdk = 35))
        assertNull(folder(folderPath = "f:", sdk = 23))
        assertNull(folder(folderPath = "f:relatif/sub", sdk = 23))
        assertNull(
            folder(
                folderPath = "content://com.android.externalstorage.documents/tree/primary%3ADownload",
                sdk = 35
            )
        )
    }

    @Test
    fun `destination internal selalu internal`() {
        assertNull(folder(destination = "internal", sdk = 23))
        assertNull(folder(destination = "internal", text = "/storage/emulated/0/Teks", sdk = 35))
    }

    @Test
    fun `destination download publik di bawah API 29, MediaStore di atasnya`() {
        assertEquals(pub, folder(destination = "download", sdk = 28))
        assertNull(folder(destination = "download", sdk = 29))
        assertNull(folder(destination = "download", sdk = 35))
    }

    @Test
    fun `destination download ikut folder publik bila akses semua file aktif`() {
        // Rumus murni: akses aktif -> folder publik di semua API.
        // (Situs panggil tak pernah mengisi access=true di API 29:
        // isExternalStorageManager baru ada di API 30 dan publish di
        // API 29 tak punya jalur path-polos.)
        assertEquals(pub, folder(destination = "download", sdk = 29, access = true))
        assertEquals(pub, folder(destination = "download", sdk = 30, access = true))
        assertNull(folder(destination = "download", sdk = 30))
        assertEquals(pub, folder(destination = "download", sdk = 35, access = true))
        assertEquals(pub, folder(destination = "download", sdk = 36, access = true))
        assertNull(folder(destination = "download", sdk = 36))
    }

    @Test
    fun `kaskade mengikuti urutan publish`() {
        // Tanpa folder terkonfigurasi: seperti "download".
        assertEquals(pub, folder(sdk = 23))
        assertNull(folder(sdk = 29))
        // Folder kustom SAF terkonfigurasi = langkah pertama kaskade,
        // tak ber-path asli -> internal, mengalahkan folder teks.
        assertNull(folder(custom = true, sdk = 23))
        assertNull(folder(custom = true, text = "/storage/emulated/0/Teks", sdk = 23))
        // Folder teks adalah langkah polos pertama bila SAF tak ada.
        assertEquals("/storage/emulated/0/Teks", folder(text = "/storage/emulated/0/Teks", sdk = 23))
        assertEquals("/storage/emulated/0/Teks", folder(text = "/storage/emulated/0/Teks", sdk = 35))
        // Folder teks relatif tak bisa dipakai -> internal (publish
        // tetap penentu akhir dan menangani partial lintas direktori).
        assertNull(folder(text = "relatif/teks", sdk = 23))
        assertEquals(pub, folder(text = "  ", sdk = 23))
        // Nilai destination tak dikenal diperlakukan kaskade, seperti publish().
        assertEquals(pub, folder(destination = "aneh", sdk = 23))
    }

    @Test
    fun `kaskade jatuh-bawah ikut folder publik bila akses semua file aktif`() {
        // Jatuh-bawah kaskade (tanpa SAF, tanpa folder teks) memakai
        // rumus yang sama dengan destination "download".
        assertEquals(pub, folder(sdk = 29, access = true))
        assertEquals(pub, folder(sdk = 30, access = true))
        assertNull(folder(sdk = 30))
        assertEquals(pub, folder(sdk = 36, access = true))
        assertNull(folder(sdk = 36))
        assertEquals(pub, folder(destination = "aneh", sdk = 30, access = true))
        // Akses tak mengubah cabang lain: MediaStore, internal, SAF
        // terkonfigurasi, dan folder teks tetap seperti sebelumnya.
        assertNull(folder(folderPath = "m:Download", sdk = 30, access = true))
        assertNull(folder(destination = "internal", sdk = 36, access = true))
        assertNull(folder(custom = true, sdk = 30, access = true))
        assertEquals(
            "/storage/emulated/0/Teks",
            folder(text = "/storage/emulated/0/Teks", sdk = 35, access = true)
        )
    }

    @Test
    fun `lengket warisan hanya bila tujuan belum ada dan internal ada`() {
        assertNull(resolvePartialFolder(null, destUnifiedExists = false, internalUnifiedExists = false))
        assertNull(resolvePartialFolder(null, destUnifiedExists = true, internalUnifiedExists = true))
        assertEquals("/tujuan", resolvePartialFolder("/tujuan", destUnifiedExists = true, internalUnifiedExists = false))
        // Tujuan sudah punya .part: tujuan menang walau internal juga ada.
        assertEquals("/tujuan", resolvePartialFolder("/tujuan", destUnifiedExists = true, internalUnifiedExists = true))
        // Warisan: internal ada, tujuan belum -> tetap internal.
        assertNull(resolvePartialFolder("/tujuan", destUnifiedExists = false, internalUnifiedExists = true))
        // Unduhan baru: keduanya belum ada -> folder tujuan.
        assertEquals("/tujuan", resolvePartialFolder("/tujuan", destUnifiedExists = false, internalUnifiedExists = false))
    }

    @Test
    fun `lengket folder aplikasi SSD sesudah keadaan tulis berubah`() {
        // Issue #2427: folder tujuan kini bisa ditulis mentah
        // tetapi progres ada di folder aplikasi SSD -- resolver
        // wajib tetap ke sana, bukan mengulang dari nol.
        assertEquals(
            "/app-ssd",
            resolvePartialFolder(
                "/tujuan", destUnifiedExists = false, internalUnifiedExists = false,
                appFolder = "/app-ssd", appUnifiedExists = true
            )
        )
        // Progres di tujuan menang atas folder aplikasi.
        assertEquals(
            "/tujuan",
            resolvePartialFolder(
                "/tujuan", destUnifiedExists = true, internalUnifiedExists = true,
                appFolder = "/app-ssd", appUnifiedExists = true
            )
        )
        // Folder aplikasi mengalahkan warisan internal.
        assertEquals(
            "/app-ssd",
            resolvePartialFolder(
                "/tujuan", destUnifiedExists = false, internalUnifiedExists = true,
                appFolder = "/app-ssd", appUnifiedExists = true
            )
        )
        // Tanpa progres di folder aplikasi: vonis lama berlaku.
        assertNull(
            resolvePartialFolder(
                "/tujuan", destUnifiedExists = false, internalUnifiedExists = true,
                appFolder = "/app-ssd", appUnifiedExists = false
            )
        )
        assertEquals(
            "/tujuan",
            resolvePartialFolder(
                "/tujuan", destUnifiedExists = false, internalUnifiedExists = false,
                appFolder = "/app-ssd", appUnifiedExists = false
            )
        )
    }

    @Test
    fun `part asing senama di folder tujuan tak diadopsi`() {
        // Issue #2749, ekspektasi port-2749.py: keberadaan .part di
        // folder pengguna bukan bukti kepemilikan -- hanya klaim
        // tercatat (atau internal privat) yang boleh diadopsi
        // kelengketan folder / dikembalikan untuk ditulis.
        assertTrue(shouldAdoptExistingPartial(exists = false, claimed = false, isInternal = false))
        assertTrue(shouldAdoptExistingPartial(exists = false, claimed = true, isInternal = false))
        assertTrue(shouldAdoptExistingPartial(exists = true, claimed = true, isInternal = false))
        assertFalse(shouldAdoptExistingPartial(exists = true, claimed = false, isInternal = false))
        assertTrue(shouldAdoptExistingPartial(exists = true, claimed = false, isInternal = true))
        assertTrue(shouldAdoptExistingPartial(exists = true, claimed = true, isInternal = true))
    }

    @Test
    fun `induk klaim partial wajib masih direktori yang sama`() {
        // Issue #2937 (port2937.py): folder tujuan ditukar
        // symlink sesudah klaim dicatat -- string path sama,
        // kanonikal segar folder korban, wajib ditolak. Alias
        // primer/mount dan kapital FAT tetap direktori sama.
        assertTrue(
            partialDirMatchesClaimParent(
                "/storage/emulated/0/Download",
                "/storage/emulated/0/Download"
            )
        )
        assertFalse(
            partialDirMatchesClaimParent(
                "/storage/emulated/0/Browser",
                "/storage/emulated/0/Download"
            )
        )
        assertTrue(
            partialDirMatchesClaimParent(
                "/storage/emulated/0/Download", "/sdcard/Download"
            )
        )
        assertTrue(
            partialDirMatchesClaimParent(
                "/data/media/0/Download", "/storage/emulated/0/Download"
            )
        )
        assertTrue(
            partialDirMatchesClaimParent(
                "/mnt/media_rw/6EC3-C749/Movies",
                "/storage/6EC3-C749/Movies"
            )
        )
        assertTrue(
            partialDirMatchesClaimParent(
                "/mnt/media_rw/6EC3-C749/movies",
                "/storage/6EC3-C749/Movies"
            )
        )
        assertFalse(
            partialDirMatchesClaimParent(
                "/mnt/media_rw/6EC3-C749/Other",
                "/storage/6EC3-C749/Movies"
            )
        )
        assertFalse(
            partialDirMatchesClaimParent(
                "/storage/emulated/0/download",
                "/storage/emulated/0/Download"
            )
        )
        // Issue #2983: alias mount user bukan 0 ikut dilipat.
        assertTrue(
            partialDirMatchesClaimParent(
                "/data/media/10/Download", "/storage/emulated/10/Download"
            )
        )
        assertTrue(
            partialDirMatchesClaimParent(
                "/mnt/runtime/write/emulated/10/Download",
                "/storage/emulated/10/Download"
            )
        )
        assertFalse(
            partialDirMatchesClaimParent(
                "/data/media/10/Download", "/storage/emulated/0/Download"
            )
        )
    }

    @Test
    fun `direktori partial ditukar symlink ditolak vonis klaim`() {
        // Issue #2937: klaim dicatat atas path tautan, lalu
        // tautan menunjuk folder korban -- partialDirStillClaimed
        // menilai kanonikal segar, bukan string path-nya.
        val root = java.nio.file.Files.createTempDirectory("partial2937")
        try {
            val real = java.io.File(root.toFile(), "real").apply { mkdir() }
            val victim = java.io.File(root.toFile(), "victim").apply { mkdir() }
            val link = java.io.File(root.toFile(), "link")
            java.nio.file.Files.createSymbolicLink(
                link.toPath(), victim.toPath()
            )
            assertTrue(
                partialDirStillClaimed(
                    real, java.io.File(real, "film.mp4.part").absolutePath
                )
            )
            assertFalse(
                partialDirStillClaimed(
                    link, java.io.File(link, "film.mp4.part").absolutePath
                )
            )
            assertFalse(
                partialDirStillClaimed(
                    java.io.File(root.toFile(), "hilang"),
                    "/hilang/film.mp4.part"
                )
            )
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun `alias mount pengguna sekunder dilipat dan adopsi tanpa klaim ber bukti (issue 3009)`() {
        // Ekspektasi dibuktikan port Python 1:1
        // (port-util-maraton9.py).
        assertEquals(
            "/storage/emulated/0/Download",
            partialDirMountKey("/data/media/0/Download")
        )
        assertEquals(
            "/storage/emulated/10/Download",
            partialDirMountKey("/data/media/10/Download")
        )
        assertEquals(
            "/storage/emulated/10/Download",
            partialDirMountKey("/mnt/user/10/emulated/10/Download")
        )
        assertEquals(
            "/storage/emulated/10/Download",
            partialDirMountKey("/mnt/runtime/default/emulated/10/Download")
        )
        assertEquals(
            "/storage/6EC3-C749/Movies",
            partialDirMountKey("/mnt/media_rw/6EC3-C749/Movies")
        )
        assertEquals(
            "/data/media/abc/Download",
            partialDirMountKey("/data/media/abc/Download")
        )
        assertTrue(unclaimedPartialBelongsToItem(1000, 900, 50, 100, 40))
        assertFalse(
            unclaimedPartialBelongsToItem(100, 900_000, 50, 100, 40)
        )
        assertFalse(unclaimedPartialBelongsToItem(1000, 900, 500, 100, 40))
        assertFalse(unclaimedPartialBelongsToItem(1000, 900, 50, 0, 0))
        assertFalse(unclaimedPartialBelongsToItem(1000, 0, 50, 100, 40))
    }
}
