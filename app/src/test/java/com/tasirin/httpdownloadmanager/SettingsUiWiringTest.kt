package com.tasirin.httpdownloadmanager

import org.junit.Assert.assertTrue
import org.junit.Test

/** Wiring UI Settings yang tak bisa diuji JVM tanpa Robolectric. */
class SettingsUiWiringTest {

    private fun settingsSource(): String {
        val found = SourceLocator.findSource(
            "src/main/java/com/tasirin/httpdownloadmanager/SettingsActivity.kt"
        )
        assertTrue("SettingsActivity.kt tidak ditemukan", found != null)
        return found!!.readText()
    }

    @Test
    fun `toast hibah SAF Extra folder sekali per keadaan`() {
        // Issue #2487: toast di onResume dulu berulang di tiap
        // kepulangan ke Settings selama keadaan belum diperbaiki.
        // Penanda sekali-tampil direset hanya saat keadaannya sembuh.
        val src = settingsSource()
        val resume = src.indexOf("override fun onResume()")
        assertTrue(resume >= 0)
        val body = src.substring(resume, src.indexOf("override fun onPause()", resume))
        assertTrue(body.contains("if (!extraFolderSafGrantToastShown)"))
        assertTrue(body.contains("extraFolderSafGrantToastShown = true"))
        assertTrue(body.contains("extraFolderSafGrantToastShown = false"))
        assertTrue(body.contains("R.string.storage_extra_needs_saf_grant"))
    }

    @Test
    fun `hasil commit saklar keamanan dikonsumsi pemanggil`() {
        // Issue #2843: Boolean setter saklar tak boleh dibuang;
        // gagal commit memperingatkan dan efek samping tak jalan.
        val src = settingsSource()
        assertTrue(src.contains("if (!StoragePrefs.setPinEnforced(this, false))"))
        assertTrue(src.contains("if (!StoragePrefs.setPinEnforced(this, next))"))
        assertTrue(src.contains("if (StoragePrefs.setFsFullAccessEnabled(this, true))"))
        assertTrue(src.contains("if (StoragePrefs.setFsFullAccessEnabled(this, false))"))
        assertTrue(src.contains("if (StoragePrefs.setServerReadOnly(this, false))"))
        assertTrue(src.contains("if (StoragePrefs.setServerReadOnly(this, true))"))
        assertTrue(src.contains("R.string.settings_switch_save_failed"))
    }

    @Test
    fun `header seksi mengumumkan status buka tutup`() {
        // Issue #2515: chevron header seksi disembunyikan dari
        // aksesibilitas; status wajib ada di contentDescription
        // header (pola toggle Advanced #2483) untuk keempat seksi.
        val src = settingsSource()
        assertTrue(src.contains("R.string.settings_section_expanded"))
        assertTrue(src.contains("R.string.settings_section_collapsed"))
        assertTrue(src.contains("header.contentDescription = getString("))
        assertTrue(src.contains("R.string.settings_section_server"))
        assertTrue(src.contains("R.string.settings_section_download"))
        assertTrue(src.contains("R.string.settings_section_storage"))
        assertTrue(src.contains("R.string.settings_nav_other"))
    }

    @Test
    fun `teks dan ikon Save pill teredam saat nonaktif`() {
        // Issue #2516: Save pill adalah LinearLayout, bukan Button,
        // jadi selector teks AppButton tak menjangkaunya; teks putih
        // tetap di atas latar nonaktif line hanya 1,22:1. Anak pill
        // wajib memakai selector btn_text_filled (nonaktif =
        // text_hint, 5,08:1) + duplicateParentState.
        val found = SourceLocator.findSource(
            "src/main/res/layout/activity_settings.xml"
        )
        assertTrue("activity_settings.xml tidak ditemukan", found != null)
        val xml = found!!.readText()
        val save = xml.indexOf("@+id/btn_save")
        assertTrue(save >= 0)
        val block = xml.substring(save)
        assertTrue(block.contains("android:textColor=\"@color/btn_text_filled\""))
        assertTrue(block.contains("app:tint=\"@color/btn_text_filled\""))
        assertTrue(
            block.split("android:duplicateParentState=\"true\"").size >= 3
        )
    }

    @Test
    fun `pemeriksaan hibah Extra hanya menghitung hibah ESP`() {
        // Issue #2517: jalur tulis FileSaver mengabaikan hibah
        // provider non-ESP; pemeriksaan peringatan di Settings
        // wajib menyaring authority yang sama agar toast tak
        // teredam hibah yang tak bisa dipakai menulis.
        val src = settingsSource()
        val fn = src.indexOf("private fun extraFolderNeedsSafGrant()")
        assertTrue(fn >= 0)
        val body = src.substring(fn, src.indexOf("private fun showVolumeChooser()", fn))
        assertTrue(body.contains("it.isWritePermission"))
        assertTrue(
            body.contains(
                "it.uri.authority ==\n                        \"com.android.externalstorage.documents\""
            )
        )
    }

    @Test
    fun `setiap spinner terhubung ke labelnya lewat labelFor`() {
        // Issue #2520: label spinner hanya TextView tetangga tanpa
        // asosiasi programatik, jadi TalkBack yang mendarat di
        // spinner hanya mendengar nilai terpilih tanpa nama
        // pengaturannya. Setiap spinner di ketiga layout wajib
        // punya labelFor yang menunjuk id-nya.
        for (rel in listOf(
            "src/main/res/layout/activity_settings.xml",
            "src/main/res/layout/dialog_add_download.xml",
            "src/main/res/layout/dialog_limit_priority.xml"
        )) {
            val found = SourceLocator.findSource(rel)
            assertTrue("$rel tidak ditemukan", found != null)
            val xml = found!!.readText()
            val spinnerIds = Regex(
                """<Spinner[^>]*android:id="@\+id/(spinner_[a-z_]+)"""",
                RegexOption.DOT_MATCHES_ALL
            ).findAll(xml).map { it.groupValues[1] }.toList()
            assertTrue("$rel tanpa spinner", spinnerIds.isNotEmpty())
            for (id in spinnerIds) {
                assertTrue(
                    "$rel: $id tanpa labelFor",
                    xml.contains("android:labelFor=\"@id/$id\"")
                )
            }
        }
    }

    @Test
    fun `ikon ujung toggle ber-bounds dan padding dalam dp`() {
        // Issue #2488: kontrak setCompoundDrawables* mewajibkan
        // bounds dipasang pemanggil; padding piksel mentah menyusut
        // relatif di layar density tinggi.
        val src = settingsSource()
        assertTrue(src.contains("setBounds("))
        assertTrue(src.contains("intrinsicWidth.coerceAtLeast(0)"))
        assertTrue(!src.contains("compoundDrawablePadding = 12\n"))
        assertTrue(
            src.contains(
                "compoundDrawablePadding = (12 * resources.displayMetrics.density).toInt()"
            )
        )
    }

    @Test
    fun `baris folder Extra dan Gallery berdeskripsi TalkBack per baris`() {
        // Issue #2588: tombol hapus hanya simbol silang dan semua
        // kolom ber-hint sama; deskripsi per baris memuat nomor dan
        // path, disegarkan saat baris ditambah/dihapus/teks berubah.
        val src = settingsSource()
        assertTrue(src.contains("private fun refreshFolderRowDescriptions"))
        assertTrue(src.contains("R.string.extra_folder_row_desc"))
        assertTrue(src.contains("R.string.gallery_folder_row_desc"))
        assertTrue(src.contains("R.string.extra_folder_remove_path_desc"))
        assertTrue(src.contains("R.string.gallery_folder_remove_path_desc"))
        // Hapus menyegarkan semua nomor; tambah hanya dari
        // posisi sisip (issue #2886, pembangunan tak lagi
        // kuadratik); watcher teks hanya barisnya sendiri
        // (issue #2829).
        assertTrue(src.split("refreshFolderRowDescriptions(box, gallery = true)").size - 1 >= 1)
        assertTrue(src.split("refreshFolderRowDescriptions(box, gallery = false)").size - 1 >= 1)
        assertTrue(src.contains("fromIndex = box.childCount - 1"))
        assertTrue(src.contains("fromIndex = refreshFrom"))
        assertTrue(src.contains("refreshFolderRowDescription(box, row, gallery = true)"))
        assertTrue(src.contains("refreshFolderRowDescription(box, row, gallery = false)"))
        assertTrue(src.contains("StoragePrefs.MAX_FOLDER_ROWS"))
        assertTrue(src.contains("R.string.folder_limit_reached"))
    }

    @Test
    fun `penyegaran UA dari prefs tanpa efek samping pilihan pengguna`() {
        // Issue #2822: setSelection penyegaran dulu diperlakukan
        // listener sebagai ketukan Custom (requestFocus + flush
        // teks lama). Penanda programatik + posisi yang
        // diharapkan wajib ada, dan teks kolom diperbarui
        // sebelum seleksi berubah.
        val src = settingsSource()
        assertTrue(src.contains("private var updatingUaSelection = false"))
        assertTrue(src.contains("private var uaProgrammaticPosition = -1"))
        assertTrue(src.contains("if (!isInitial && !isProgrammatic)"))
        assertTrue(src.contains("uaCustomSelected && !updatingUaSelection"))
        val refresh = src.substring(
            src.indexOf("private fun refreshUserAgentFromPrefs"),
            src.indexOf("private fun refreshSpinnerSelection")
        )
        assertTrue(refresh.contains("updatingUaSelection = true"))
        assertTrue(
            refresh.indexOf("input.setText(savedUA)") <
                refresh.indexOf("spinner.setSelection(idx)")
        )
    }

    @Test
    fun `bendera kotor port tak membekukan penyegaran formulir`() {
        // Issue #2832: early-return formEdited dulu ikut
        // melewatkan penyegaran spinner, UA, dan path dari
        // prefs selama kolom port kotor.
        val src = settingsSource()
        val refresh = src.substring(
            src.indexOf("private fun refreshFormFromPrefs"),
            src.indexOf("private fun refreshUserAgentFromPrefs")
        )
        assertTrue(!refresh.contains("if (formEdited) return"))
        assertTrue(refresh.contains("if (!formEdited) refreshPortInput()"))
        assertTrue(refresh.contains("refreshUserAgentFromPrefs()"))
    }
}
