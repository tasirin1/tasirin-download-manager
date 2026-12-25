package com.tasirin.httpdownloadmanager

import org.junit.Assert.assertTrue
import org.junit.Test

/** Dialog Add Download: isi tengah digulir, tombol terpaku (issue #2481). */
class AddDownloadDialogTest {

    private fun layout(): String {
        val found = SourceLocator.findSource(
            "src/main/res/layout/dialog_add_download.xml"
        )
        assertTrue("dialog_add_download.xml tidak ditemukan", found != null)
        return found!!.readText()
    }

    private fun mainSource(): String {
        val found = SourceLocator.findSource(
            "src/main/java/com/tasirin/httpdownloadmanager/MainActivity.kt"
        )
        assertTrue("MainActivity.kt tidak ditemukan", found != null)
        return found!!.readText()
    }

    @Test
    fun `seksi advanced di dalam ScrollView dan tombol di luarnya`() {
        val xml = layout()
        val scrollOpen = xml.indexOf("<ScrollView")
        val advanced = xml.indexOf("@+id/advanced_section")
        val scrollClose = xml.indexOf("</ScrollView>")
        val buttons = xml.indexOf("@+id/btn_download")
        assertTrue(scrollOpen >= 0 && advanced > scrollOpen)
        assertTrue(scrollClose > advanced)
        // Baris tombol sesudah penutup ScrollView: tetap terpaku dan
        // terjangkau walau isi tengah digulir.
        assertTrue(buttons > scrollClose)
    }

    @Test
    fun `tinggi ScrollView diplafon dari tinggi layar`() {
        val src = mainSource()
        assertTrue(src.contains("R.id.add_download_scroll"))
        assertTrue(src.contains("addScrollCap"))
        assertTrue(src.contains("displayMetrics.heightPixels"))
    }

    @Test
    fun `plafon gulir dihitung ulang di dalam listener layout`() {
        // Issue #2511: activity tidak dibuat ulang saat rotasi
        // (configChanges), jadi plafon yang dihitung sekali sebelum
        // listener terpasang basi sesudah portrait diputar ke
        // landscape. Perhitungan plafon wajib berada SESUDAH
        // addOnLayoutChangeListener agar tiap layout memakai tinggi
        // layar terkini.
        val src = mainSource()
        val listener = src.indexOf("addScrollContent.addOnLayoutChangeListener")
        val cap = src.indexOf("val addScrollCap")
        assertTrue(listener >= 0 && cap > listener)
    }

    @Test
    fun `toggle advanced focusable dan mengumumkan statusnya`() {
        // Issue #2483: tanpa focusable eksplisit D-pad API 23-25
        // melewati toggle; status buka/tutup wajib ada di
        // contentDescription, bukan hanya arah chevron.
        val xml = layout()
        val toggle = xml.indexOf("@+id/advanced_toggle")
        assertTrue(toggle >= 0)
        val block = xml.substring(toggle, xml.indexOf(">", toggle))
        assertTrue(block.contains("android:clickable=\"true\""))
        assertTrue(block.contains("android:focusable=\"true\""))
        assertTrue(block.contains("advanced_options_collapsed"))
        val src = mainSource()
        assertTrue(src.contains("R.string.advanced_options_expanded"))
        assertTrue(src.contains("R.string.advanced_options_collapsed"))
    }

    @Test
    fun `semua alasan penolakan admission dihitung dan di-toast`() {
        // Issue #2512: INVALID_URL/BLOCKED_HOST/VALUE_TOO_LONG
        // sebelumnya jatuh ke else senyap; dialog tertutup dan
        // isian hilang tanpa toast. Ketiganya wajib punya
        // penghitung + string toast, dan penolakan total
        // (addedCount == 0) menahan dialog tetap terbuka.
        val src = mainSource()
        assertTrue(src.contains("AddRejection.INVALID_URL -> invalidUrlRejected++"))
        assertTrue(src.contains("AddRejection.BLOCKED_HOST -> blockedHostRejected++"))
        assertTrue(src.contains("AddRejection.VALUE_TOO_LONG -> valueTooLongRejected++"))
        assertTrue(src.contains("R.string.add_invalid_url"))
        assertTrue(src.contains("R.string.add_blocked_host"))
        assertTrue(src.contains("R.string.add_value_too_long"))
        assertTrue(src.contains("if (addedCount == 0) return"))
    }

    @Test
    fun `password unduhan tidak di-trim`() {
        // Issue #2485: spasi ujung password bisa sah; username
        // tetap di-trim, password dibaca persis seperti diketik.
        val src = mainSource()
        assertTrue(src.contains("val password = passwordInput.text?.toString().orEmpty()"))
        assertTrue(!src.contains("passwordInput.text?.toString()?.trim()"))
    }

    @Test
    fun `kolom dialog dan pencarian log berplafon tempel manual`() {
        // Issue #2827: plafon teks masuk dulu hanya di jalur
        // setText programatik; tempel menu konteks EditText
        // memasukkan teks raksasa utuh ke layout. maxLength
        // layout sejajar plafon admission/pindai yang ada.
        val dialog = SourceLocator.findSource(
            "src/main/res/layout/dialog_add_download.xml"
        )?.readText()
        assertTrue("dialog_add_download.xml tidak ditemukan", dialog != null)
        for (cap in listOf(
            "android:maxLength=\"262144\"",
            "android:maxLength=\"8192\"",
            "android:maxLength=\"32768\""
        )) {
            assertTrue(dialog!!.contains(cap))
        }
        assertTrue(
            dialog!!.split("android:maxLength=\"512\"").size - 1 >= 2
        )
        val log = SourceLocator.findSource(
            "src/main/res/layout/activity_log.xml"
        )?.readText()
        assertTrue(log!!.contains("android:maxLength=\"512\""))
        assertTrue(
            mainSource().contains("InputFilter.LengthFilter(512)")
        )
    }

    @Test
    fun `kolom rename dibuat dari overlay dialog`() {
        // Issue #2828: EditText Rename dari konteks activity
        // membaca colorAccent oranye induk untuk kursor dan
        // gagang seleksi; wajib ContextThemeWrapper overlay
        // dialog seperti sheet Add Download.
        val src = mainSource()
        val rename = src.substring(
            src.indexOf("private fun showRenameDialog"),
            src.indexOf("private fun takePersistablePermission")
        )
        assertTrue(rename.contains("ContextThemeWrapper("))
        assertTrue(
            rename.contains("R.style.Theme_HttpDownloadManager_AlertDialog")
        )
        assertTrue(!rename.contains("EditText(this)"))
    }
}
