package com.tasirin.httpdownloadmanager

import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Penjaga satu-dialog-aktif pemilih volume Extra folders (issue #2088).
 *
 * Latar: slot penunggu `pendingExtraFolderInput` hanya satu, tetapi tiap
 * ketuk Pilih meluncurkan coroutine pemuatan volume baru — ketuk Pilih
 * baris A lalu baris B sebelum dialog A muncul menimpa slot ke baris B,
 * sehingga hasil pilih dari dialog mana pun mendarat di baris B dan
 * dialog yang tak dipakai tertinggal menumpuk. Yang dijaga di sini:
 * ketuk kedua diabaikan selama satu alur pemilih masih berjalan, dan
 * flagnya dikosongkan di semua jalan keluar yang mengosongkan slot.
 */
class VolumeChooserSingleFlightTest {

    // Buang komentar baris saja (pola ExtraFolderPickerWiringTest): nama
    // flag di komentar tak boleh ikut terhitung sebagai pemakaian.
    private fun stripLineComments(src: String): String =
        src.lines().joinToString("\n") { line ->
            val idx = line.indexOf("//")
            if (idx >= 0) line.substring(0, idx) else line
        }

    private fun settingsSource(): String {
        val rel = "src/main/java/com/tasirin/httpdownloadmanager/SettingsActivity.kt"
        val found = SourceLocator.findSource(rel)
        assertTrue("SettingsActivity.kt tidak ditemukan", found != null)
        return stripLineComments(found!!.readText())
    }

    // Badan satu fungsi: dari tanda tangannya sampai "private " berikutnya
    // di indentasi yang sama (pola PendingExtraFolderRestoreTest).
    private fun functionBody(src: String, signature: String): String {
        val start = src.indexOf(signature)
        assertTrue("fungsi $signature tidak ditemukan", start >= 0)
        val end = src.indexOf("\n    private ", start + signature.length)
        return if (end >= 0) src.substring(start, end) else src.substring(start)
    }

    @Test
    fun `flag sekali jalan dideklarasikan di SettingsActivity`() {
        assertTrue(settingsSource().contains("private var volumeChooserInFlight = false"))
    }

    @Test
    fun `ketuk Pilih kedua diabaikan sebelum slot ditimpa`() {
        val body = functionBody(settingsSource(), "private fun addExtraFolderRow(")
        val guard = body.indexOf("if (volumeChooserInFlight) return@setOnClickListener")
        val arm = body.indexOf("volumeChooserInFlight = true")
        val slot = body.indexOf("pendingExtraFolderInput = input")
        assertTrue(guard >= 0 && arm > guard && slot > arm)
        assertTrue(body.indexOf("showVolumeChooser()", slot) >= 0)
    }

    @Test
    fun `flag dikosongkan di semua jalan keluar showVolumeChooser`() {
        val body = functionBody(settingsSource(), "private fun showVolumeChooser()")
        // Simpan berjalan + volume kosong + dialog dibatalkan.
        val clears = body.split("volumeChooserInFlight = false").size - 1
        assertTrue(clears >= 3)
    }

    @Test
    fun `flag dikosongkan saat pemilih SAF tak bisa dibuka`() {
        val body = functionBody(settingsSource(), "private fun launchExtraFolderPicker(")
        assertTrue(body.contains("volumeChooserInFlight = false"))
    }

    @Test
    fun `flag dikosongkan saat hasil pemilih SAF kembali`() {
        val body = functionBody(settingsSource(), "private fun onExtraFolderPicked(")
        val clear = body.indexOf("volumeChooserInFlight = false")
        val earlyReturn = body.indexOf("if (uri == null || input == null) return")
        assertTrue(clear >= 0 && earlyReturn > clear)
    }
}
