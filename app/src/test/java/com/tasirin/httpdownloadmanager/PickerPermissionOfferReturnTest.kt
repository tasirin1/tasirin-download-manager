package com.tasirin.httpdownloadmanager

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Penjaga struktural tindak lanjut tombol OK pada dialog tawaran izin
 * "All files access" dari pemilih folder (issue #2144).
 *
 * Latar: cabang `!resolved.isDir` di `onExtraFolderPicked` memanggil
 * `offerSystemAllFilesAccess` tanpa `onConfirm`/`onCancel` dan tanpa
 * menyimpan state tertunda — sesudah memberi izin dan kembali, tak ada
 * yang menerapkan folder pilihan dan tak ada yang mengingatkan pengguna
 * memilih ulang. Perbaikan: `onConfirm` menyimpan folder pilihan +
 * baris tujuannya dan menaikkan penanda sendiri (`pickerOfferAccepted`,
 * dipisah dari `permissionOfferAccepted` alur Simpan supaya pengunci
 * PermissionOfferReturnTest yang menghitung tepat dua penaiknya tak
 * berubah); `onResume` lalu menindaklanjutinya sekali jalan lewat
 * `handlePickerPermissionOfferReturn` — izin kini ada berarti folder
 * diterapkan ke barisnya, izin tetap tak ada berarti toast pengingat
 * memilih ulang. Batal pada dialog juga mengingatkan memilih ulang.
 *
 * Activity tak bisa diuji JVM tanpa Robolectric, jadi wiring-nya
 * dikunci di sini secara struktural (pola PermissionOfferReturnTest).
 */
class PickerPermissionOfferReturnTest {

    private fun source(rel: String): String {
        val found = SourceLocator.findSource(rel)
        assertTrue("$rel tidak ditemukan", found != null)
        return found!!.readText()
    }

    // Buang komentar blok (/** ... */) dan baris (// ...): KDoc di atas
    // handler menyebut nama fungsi — itu bukan pemakaian kode.
    private fun stripComments(src: String): String {
        val noBlock = src.replace(Regex("/\\*.*?\\*/", RegexOption.DOT_MATCHES_ALL), "")
        return noBlock.lines().joinToString("\n") { line ->
            val idx = line.indexOf("//")
            if (idx >= 0) line.substring(0, idx) else line
        }
    }

    // Badan satu anggota: dari tanda tangannya sampai anggota
    // berikutnya di indentasi yang sama (pola PermissionOfferReturnTest).
    private fun memberBody(src: String, signature: String): String {
        val start = src.indexOf(signature)
        assertTrue("anggota $signature tidak ditemukan", start >= 0)
        val from = start + signature.length
        val ends = listOf("\n    private ", "\n    override ", "\n    internal ", "\n    public ")
            .map { src.indexOf(it, from) }
            .filter { it >= 0 }
        val end = ends.minOrNull()
        return if (end != null) src.substring(start, end) else src.substring(start)
    }

    private fun settingsSource(): String =
        stripComments(source("src/main/java/com/tasirin/httpdownloadmanager/SettingsActivity.kt"))

    private fun countOccurrences(haystack: String, needle: String): Int =
        haystack.split(needle).size - 1

    @Test
    fun `onResume menindaklanjuti tawaran izin pemilih folder`() {
        val body = memberBody(settingsSource(), "override fun onResume()")
        assertTrue(body.contains("handlePickerPermissionOfferReturn()"))
    }

    @Test
    fun `tawaran izin pemilih menyimpan folder dan baris tujuan`() {
        val body = memberBody(settingsSource(), "private fun onExtraFolderPicked")
        assertTrue(body.contains("pickerOfferAccepted = true"))
        assertTrue(body.contains("pendingPickerFolderPath = resolved.path"))
        assertTrue(body.contains("pendingPickerFolderInput = input"))
    }

    @Test
    fun `batal tawaran pemilih mengingatkan memilih ulang`() {
        val body = memberBody(settingsSource(), "private fun onExtraFolderPicked")
        assertTrue(body.contains("onCancel = {"))
        assertTrue(body.contains("R.string.storage_pick_permission_declined"))
    }

    @Test
    fun `handler menerapkan folder bila izin kini ada`() {
        val body = memberBody(settingsSource(), "private fun handlePickerPermissionOfferReturn()")
        assertTrue(body.contains("hasFullStorageAccess()"))
        assertTrue(body.contains("input.setText(path)"))
        assertTrue(body.contains("input.setSelection(path.length)"))
    }

    @Test
    fun `handler mengingatkan memilih ulang bila izin tetap tak ada`() {
        val body = memberBody(settingsSource(), "private fun handlePickerPermissionOfferReturn()")
        assertTrue(body.contains("R.string.storage_pick_permission_declined"))
    }

    @Test
    fun `handler memakai penjaga baris dan generasi sebelum menerapkan`() {
        val body = memberBody(settingsSource(), "private fun handlePickerPermissionOfferReturn()")
        assertTrue(body.contains("isExtraFolderRowAlive(input)"))
        assertTrue(body.contains("pendingExtraFolderEpoch != settingsSaveEpoch"))
        assertTrue(body.contains("R.string.storage_pick_row_gone"))
        assertTrue(body.contains("R.string.storage_pick_after_save"))
    }

    @Test
    fun `penanda pemilih dikonsumsi sekali jalan di handler`() {
        val body = memberBody(settingsSource(), "private fun handlePickerPermissionOfferReturn()")
        assertEquals(1, countOccurrences(body, "pickerOfferAccepted = false"))
        // State tertunda dibersihkan bersama penanda supaya onResume
        // berikut tak menerapkan folder basi.
        assertEquals(1, countOccurrences(body, "pendingPickerFolderPath = null"))
        assertEquals(1, countOccurrences(body, "pendingPickerFolderInput = null"))
    }

    @Test
    fun `string penolakan berbahasa Inggris dan menyebut pilih ulang`() {
        val xml = source("src/main/res/values/strings.xml")
        assertTrue(xml.contains("name=\"storage_pick_permission_declined\""))
        assertTrue(xml.contains("Please pick the folder again"))
    }
}
