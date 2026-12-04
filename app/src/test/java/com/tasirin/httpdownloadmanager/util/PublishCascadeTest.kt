package com.tasirin.httpdownloadmanager.util

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PublishCascadeTest {

    @Test
    fun `publishCascadeFellBack - jatuh bila ada tujuan terkonfigurasi yang gagal atau langkah akhir jatuh`() {
        // Tak ada yang gagal: tujuan yang diminta tercapai.
        assertFalse(publishCascadeFellBack(false, false, false))
        // Folder kustom gagal, teks berhasil.
        assertTrue(publishCascadeFellBack(true, false, false))
        // Folder teks gagal, MediaStore berhasil.
        assertTrue(publishCascadeFellBack(false, true, false))
        // Keduanya gagal, langkah akhir berhasil.
        assertTrue(publishCascadeFellBack(true, true, false))
        // Tak ada folder terkonfigurasi, tetapi langkah akhir sendiri
        // jatuh ke internal (MediaStore/publik gagal).
        assertTrue(publishCascadeFellBack(false, false, true))
        // Kombinasi lain: satu saja yang benar sudah berarti jatuh.
        assertTrue(publishCascadeFellBack(true, false, true))
        assertTrue(publishCascadeFellBack(false, true, true))
        assertTrue(publishCascadeFellBack(true, true, true))
    }
}
