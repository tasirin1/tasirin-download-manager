package com.tasirin.httpdownloadmanager

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Penjaga pemulihan baris penunggu pemilih folder Extra (issue #1932).
 *
 * Latar: pemilih folder SAF menyimpan baris tujuannya di field biasa
 * pendingExtraFolderInput — bila activity dibuat ulang (rotasi / proses
 * mati) saat pemilih terbuka, field itu hilang dan hasil pemilih yang
 * kembali dibuang diam-diam di onExtraFolderPicked, sementara
 * onSaveInstanceState hanya menyimpan NILAI baris. Yang dijaga di
 * sini: peringkat baris penunggu di antara nilai tersimpan (logika
 * murni) + wiring simpan-pulihkan-ikat-ulang di SettingsActivity.
 * Baris kosong tak masuk STATE_EXTRA_FOLDERS, jadi peringkat dihitung
 * dari baris tak-kosong sebelumnya, dan baris penunggu yang kosong
 * disisipkan lagi saat pemulihan — tanpa itu skenario pemicu issue
 * (baris baru yang masih kosong lalu ketuk pilih folder) tetap gagal.
 */
class PendingExtraFolderRestoreTest {

    private fun source(rel: String): String {
        val found = SourceLocator.findSource(rel)
        assertTrue("$rel tidak ditemukan", found != null)
        return found!!.readText()
    }

    // Buang komentar blok (/** ... */) dan baris (// ...): KDoc di atas
    // wireStorageSection menyebut soal pemilih — itu bukan pemakaian kode.
    // (Definisi helper satu baris, pola DialogListItemTest: gerbang
    // verifikasi-path membaca perubahan baris definisi di berkas tes
    // sebagai "fungsi dihapus tapi masih dipanggil".)
    private fun stripComments(src: String): String {
        val noBlock = src.replace(Regex("/\\*.*?\\*/", RegexOption.DOT_MATCHES_ALL), "")
        return noBlock.lines().joinToString("\n") { line ->
            val idx = line.indexOf("//")
            if (idx >= 0) line.substring(0, idx) else line
        }
    }

    // Badan satu fungsi: dari tanda tangannya sampai "private " berikutnya
    // di indentasi yang sama (pola DialogListItemTest: contains di seluruh
    // berkas terlalu longgar — pendingExtraFolderInput dipakai juga di
    // showVolumeChooser dan launchExtraFolderPicker).
    private fun functionBody(src: String, signature: String): String {
        val start = src.indexOf(signature)
        assertTrue("fungsi $signature tidak ditemukan", start >= 0)
        val end = src.indexOf("\n    private ", start + signature.length)
        return if (end >= 0) src.substring(start, end) else src.substring(start)
    }

    private fun settingsSource(): String =
        stripComments(source("src/main/java/com/tasirin/httpdownloadmanager/SettingsActivity.kt"))

    @Test
    fun `peringkat baris pertama selalu nol`() {
        assertEquals(0, pendingExtraFolderRank(listOf("a", "", "b"), 0))
    }

    @Test
    fun `peringkat baris kosong dihitung dari baris tak kosong sebelumnya`() {
        assertEquals(1, pendingExtraFolderRank(listOf("a", "", "b", ""), 1))
        assertEquals(2, pendingExtraFolderRank(listOf("a", "", "b", ""), 3))
    }

    @Test
    fun `peringkat baris terisi melewati baris kosong sebelumnya`() {
        assertEquals(1, pendingExtraFolderRank(listOf("a", "", "b"), 2))
    }

    @Test
    fun `tanpa baris penunggu peringkatnya minus satu`() {
        assertEquals(-1, pendingExtraFolderRank(listOf("a", "", "b"), -1))
        assertEquals(-1, pendingExtraFolderRank(listOf("a", "", "b"), 3))
        assertEquals(-1, pendingExtraFolderRank(emptyList(), 0))
    }

    @Test
    fun `onSaveInstanceState menyimpan peringkat dan penanda kosong baris penunggu`() {
        val body = functionBody(settingsSource(), "override fun onSaveInstanceState")
        assertTrue(body.contains("STATE_PENDING_EXTRA_FOLDER_INDEX"))
        assertTrue(body.contains("STATE_PENDING_EXTRA_FOLDER_EMPTY"))
        assertTrue(body.contains("pendingExtraFolderRank("))
        assertTrue(body.contains("putInt("))
        assertTrue(body.contains("putBoolean("))
    }

    @Test
    fun `onCreate memulihkan peringkat dan penanda kosong baris penunggu`() {
        val body = functionBody(settingsSource(), "override fun onCreate(savedInstanceState: Bundle?)")
        assertTrue(body.contains("restoredPendingExtraFolderIndex"))
        assertTrue(body.contains("restoredPendingExtraFolderEmpty"))
        assertTrue(body.contains("STATE_PENDING_EXTRA_FOLDER_INDEX"))
        assertTrue(body.contains("STATE_PENDING_EXTRA_FOLDER_EMPTY"))
    }

    @Test
    fun `wireStorageSection mengikat ulang slot penunggu dan menyisipkan baris kosongnya`() {
        val body = functionBody(settingsSource(), "private fun wireStorageSection()")
        assertTrue(body.contains("restoredPendingExtraFolderIndex"))
        assertTrue(body.contains("restoredPendingExtraFolderEmpty"))
        assertTrue(body.contains("addExtraFolderRow(box, \"\", restoredPendingExtraFolderIndex)"))
        assertTrue(body.contains("pendingExtraFolderInput = box.getChildAt(restoredPendingExtraFolderIndex)"))
    }

    @Test
    fun `addExtraFolderRow mendukung sisip di posisi tertentu`() {
        val body = functionBody(settingsSource(), "private fun addExtraFolderRow(")
        assertTrue(body.contains("atIndex: Int = -1"))
        assertTrue(body.contains("box.addView(row, atIndex)"))
    }
}
