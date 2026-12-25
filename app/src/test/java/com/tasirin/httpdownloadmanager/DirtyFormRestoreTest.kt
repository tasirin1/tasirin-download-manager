package com.tasirin.httpdownloadmanager

import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Penjaga pemulihan ketikan kolom path utama + port yang belum disimpan
 * saat proses mati (issue #2209).
 *
 * Latar: bendera kotor `storagePathEdited`/`formEdited` adalah field
 * biasa yang tak masuk bundle — kunci `STATE_*` hanya mencakup baris
 * Extra/Galeri + hitungannya + baris penunggu pemilih. Sesudah proses
 * mati, instance baru membaca kedua bendera false, lalu onResume →
 * refreshFormFromPrefs menimpa kolom dengan nilai prefs. Baris
 * Extra/Galeri selamat karena dipulihkan dari bundle; kolom utama/port
 * tidak punya kunci setara. Asimetri ini yang membuat temuan ini lolos
 * dari perbaikan #2179 (yang hanya menutup baris).
 *
 * Koreksi framing (penting): rotasi TIDAK memicu ini —
 * SettingsActivity mendeklarasikan `configChanges` (termasuk
 * orientation|screenSize) di manifest, jadi rotasi tak membuat ulang
 * activity sama sekali. Pemicu yang benar adalah kematian proses.
 *
 * Yang dijaga di sini: kedua bendera kotor + kedua teks kolom ikut
 * disimpan ke bundle, dibaca kembali di onCreate, dan diterapkan di
 * wireStorageSection/wireServerChecks (kolom port adalah bagian
 * server, bukan unduhan) — teks hanya dipakai bila
 * benderanya kotor, supaya bila bersih onResume tetap menyegarkan
 * dari prefs seperti biasa.
 */
class DirtyFormRestoreTest {

    private fun source(rel: String): String {
        val found = SourceLocator.findSource(rel)
        assertTrue("$rel tidak ditemukan", found != null)
        return found!!.readText()
    }

    // Buang komentar blok (/** ... */) dan baris (// ...): KDoc di atas
    // onSaveInstanceState menyebut helper ini — itu bukan pemakaian kode
    // (pola PendingExtraFolderRestoreTest).
    private fun stripComments(src: String): String {
        val noBlock = src.replace(Regex("/\\*.*?\\*/", RegexOption.DOT_MATCHES_ALL), "")
        return noBlock.lines().joinToString("\n") { line ->
            val idx = line.indexOf("//")
            if (idx >= 0) line.substring(0, idx) else line
        }
    }

    // Badan satu fungsi: dari tanda tangannya sampai "private " berikutnya
    // di indentasi yang sama (pola DialogListItemTest: contains di seluruh
    // berkas terlalu longgar).
    private fun functionBody(src: String, signature: String): String {
        val start = src.indexOf(signature)
        assertTrue("fungsi $signature tidak ditemukan", start >= 0)
        val end = src.indexOf("\n    private ", start + signature.length)
        return if (end >= 0) src.substring(start, end) else src.substring(start)
    }

    private fun settingsSource(): String =
        stripComments(source("src/main/java/com/tasirin/httpdownloadmanager/SettingsActivity.kt"))

    @Test
    fun `onSaveInstanceState menyimpan bendera kotor kedua kolom`() {
        val body = functionBody(settingsSource(), "override fun onSaveInstanceState")
        assertTrue(body.contains("STATE_STORAGE_PATH_EDITED"))
        assertTrue(body.contains("STATE_FORM_EDITED"))
        assertTrue(body.contains("putBoolean(STATE_STORAGE_PATH_EDITED, storagePathEdited)"))
        assertTrue(body.contains("putBoolean(STATE_FORM_EDITED, formEdited)"))
    }

    @Test
    fun `onSaveInstanceState menyimpan teks kolom utama dan port`() {
        val body = functionBody(settingsSource(), "override fun onSaveInstanceState")
        assertTrue(body.contains("STATE_STORAGE_PATH_TEXT"))
        assertTrue(body.contains("STATE_PORT_TEXT"))
        assertTrue(body.contains("activeStorageInput?.text?.toString()"))
        assertTrue(body.contains("binding.inputPort.text?.toString()"))
    }

    @Test
    fun `onCreate membaca bendera kotor dan teks kedua kolom`() {
        val body = functionBody(settingsSource(), "override fun onCreate(savedInstanceState: Bundle?)")
        assertTrue(body.contains("restoredStoragePathEdited"))
        assertTrue(body.contains("restoredFormEdited"))
        assertTrue(body.contains("restoredStoragePathText"))
        assertTrue(body.contains("restoredPortText"))
        assertTrue(body.contains("STATE_STORAGE_PATH_EDITED"))
        assertTrue(body.contains("STATE_FORM_EDITED"))
        assertTrue(body.contains("STATE_STORAGE_PATH_TEXT"))
        assertTrue(body.contains("STATE_PORT_TEXT"))
    }

    @Test
    fun `wireStorageSection memulihkan ketikan path utama yang kotor`() {
        val body = functionBody(settingsSource(), "private fun wireStorageSection()")
        assertTrue(body.contains("storagePathEdited = restoredStoragePathEdited"))
        assertTrue(body.contains("if (restoredStoragePathEdited && restoredStoragePathText != null)"))
        assertTrue(body.contains("pathInput.setText(restoredStoragePathText)"))
    }

    @Test
    fun `wireServerChecks memulihkan ketikan port yang kotor`() {
        // Kolom port di-wire di wireServerChecks (bagian server),
        // bukan wireDownloadSettings — asersi lama menunjuk fungsi
        // yang salah sehingga pemulihan yang sebenarnya ada tak
        // pernah terverifikasi.
        val body = functionBody(settingsSource(), "private fun wireServerChecks()")
        assertTrue(body.contains("formEdited = restoredFormEdited"))
        assertTrue(body.contains("if (restoredFormEdited && restoredPortText != null)"))
        assertTrue(body.contains("binding.inputPort.setText(restoredPortText)"))
        // setText pemulihan di bawah penjaga updatingPortInput supaya
        // watcher port tak menyalakan formEdited (bendera sudah
        // dipulihkan dari bundle).
        assertTrue(body.contains("updatingPortInput = true"))
    }

    @Test
    fun `onSaveInstanceState menyimpan bendera kotor dan teks UA kustom (issue #2242)`() {
        val body = functionBody(settingsSource(), "override fun onSaveInstanceState")
        assertTrue(body.contains("STATE_CUSTOM_UA_EDITED"))
        assertTrue(body.contains("STATE_CUSTOM_UA_TEXT"))
        assertTrue(body.contains("putBoolean(STATE_CUSTOM_UA_EDITED, customUaEdited)"))
        assertTrue(body.contains("customUaInput?.text?.toString()"))
    }

    @Test
    fun `onCreate membaca bendera kotor dan teks UA kustom (issue #2242)`() {
        val body = functionBody(settingsSource(), "override fun onCreate(savedInstanceState: Bundle?)")
        assertTrue(body.contains("restoredCustomUaEdited"))
        assertTrue(body.contains("restoredCustomUaText"))
        assertTrue(body.contains("STATE_CUSTOM_UA_EDITED"))
        assertTrue(body.contains("STATE_CUSTOM_UA_TEXT"))
    }

    @Test
    fun `wireDownloadSettings memulihkan ketikan UA kustom yang kotor (issue #2242)`() {
        val body = functionBody(settingsSource(), "private fun wireDownloadSettings()")
        // setText pemulihan sesudah watcher dipasang supaya debounce
        // terpasang ulang dan tulis prefs yang mati ikut selesai;
        // hanya bila spinner memang di Custom.
        assertTrue(body.contains("customUAInput.setText(restoredCustomUaText)"))
        assertTrue(body.contains("restoredCustomUaEdited && restoredCustomUaText != null"))
        assertTrue(body.contains("savedIdx == uaPresets.size - 1"))
        // Ketikan menyalakan bendera kotor; debounce yang sudah jalan
        // memadamkannya lagi (teks kini sama dengan prefs).
        assertTrue(body.contains("customUaEdited = true"))
        assertTrue(body.contains("customUaEdited = false"))
        // #2342: posisi Custom dilacak variabel sendiri (spinner
        // belum layout -> selectedItemPosition -1) dan pemulihan
        // memasang debounce eksplisit sesudah setText.
        assertTrue(body.contains("var uaCustomSelected = savedIdx == uaPresets.size - 1"))
        assertTrue(!body.contains("spinnerUA.selectedItemPosition"))
        val restoreIdx = body.indexOf("customUAInput.setText(restoredCustomUaText)")
        assertTrue(body.indexOf("customUAInput.postDelayed(applyCustomUA, 450L)", restoreIdx) > restoreIdx)
    }

    @Test
    fun `refreshUserAgentFromPrefs tak menimpa ketikan UA kustom yang kotor (issue #2242)`() {
        val body = functionBody(settingsSource(), "private fun refreshUserAgentFromPrefs()")
        assertTrue(body.contains("customUaEdited"))
        assertTrue(body.contains("input.hasFocus() || customUaEdited"))
    }

    @Test
    fun `memilih ulang Custom UA menerapkan teks yang tampil (issue #2634)`() {
        val wire = functionBody(settingsSource(), "private fun wireDownloadSettings()")
        val customBranch = wire.indexOf("if (value == \"CUSTOM\")")
        assertTrue(customBranch >= 0)
        val branch = wire.substring(customBranch)
        // Bukan callback awal: bendera kotor dipasang lalu flush
        // sinkron menerapkan teks kolom, sebelum fokus diminta.
        val guard = branch.indexOf("if (!isInitial && !isProgrammatic)")
        val edited = branch.indexOf("customUaEdited = true", guard)
        val flush = branch.indexOf("flushCustomUa?.invoke()", edited)
        val focus = branch.indexOf("customUAInput.requestFocus()", flush)
        assertTrue(guard >= 0)
        assertTrue(edited > guard)
        assertTrue(flush > edited)
        assertTrue(focus > flush)
    }

    @Test
    fun `debounce UA kustom di-flush saat Simpan dan onPause`() {
        // Issue #2484: ketikan UA <450 ms sebelum Simpan/Back dulu
        // hilang diam-diam karena runnable debounce menempel pada
        // view yang lepas. Flush sinkron (batalkan tertunda +
        // jalankan sekarang) dipanggil dari kedua jalan keluar itu.
        val wire = functionBody(settingsSource(), "private fun wireDownloadSettings()")
        assertTrue(wire.contains("flushCustomUa = {"))
        // Issue #2583: runnable hanya menulis bila ada ketikan kotor,
        // flush tanpa ketikan tertunda tak menimpa UA baru dari remote
        // dengan teks basi di kolom.
        assertTrue(wire.contains("if (uaCustomSelected && customUaEdited)"))
        assertTrue(wire.contains("customUAInput.removeCallbacks(applyCustomUA)"))
        assertTrue(wire.contains("applyCustomUA.run()"))
        val save = functionBody(settingsSource(), "private fun wireSave()")
        assertTrue(save.contains("flushCustomUa?.invoke()"))
        val pause = functionBody(settingsSource(), "override fun onPause()")
        assertTrue(pause.contains("flushCustomUa?.invoke()"))
    }
}
