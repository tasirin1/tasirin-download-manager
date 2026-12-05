package com.tasirin.httpdownloadmanager.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Resolver lokasi .part folder tujuan (perintah owner 2026-12-05):
 *  folder mana yang menampung partial unduhan menurut representasi
 *  tujuannya, dan vonis lengket warisan internal. Nilai harapan
 *  dibuktikan port Python 1:1
 *  (fitur-part-folder-tujuan-20261205/port-resolver.py, 29 kasus). */
class PartialFolderTest {

    private val pub = "/storage/emulated/0/Download"

    private fun folder(
        folderPath: String = "",
        destination: String = "",
        custom: Boolean = false,
        text: String? = null,
        sdk: Int = 35
    ): String? = partialFolderFor(folderPath, destination, custom, text, sdk, pub)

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
}
