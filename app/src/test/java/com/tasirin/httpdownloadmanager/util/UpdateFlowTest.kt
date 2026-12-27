package com.tasirin.httpdownloadmanager.util

import com.tasirin.httpdownloadmanager.SourceLocator
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermission
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Alur UI unduh update langsung (keputusan owner 2026-12-25). */
class UpdateFlowTest {

    @Test
    fun `keputusan tempel ulang sesi sesudah rotasi`() {
        // Ekspektasi port Python 1:1 port-2630.py (9 kasus OK).
        val downloading = UpdateFlow.SessionPhase.DOWNLOADING
        val ready = UpdateFlow.SessionPhase.READY
        val failed = UpdateFlow.SessionPhase.FAILED
        assertEquals(
            UpdateFlow.AttachAction.SHOW_PROGRESS,
            UpdateFlow.attachAction(downloading, false, false, 10, 11)
        )
        assertEquals(
            UpdateFlow.AttachAction.IGNORE,
            UpdateFlow.attachAction(downloading, true, false, 10, 11)
        )
        assertEquals(
            UpdateFlow.AttachAction.SHOW_OFFER,
            UpdateFlow.attachAction(ready, false, true, 10, 11)
        )
        assertEquals(
            UpdateFlow.AttachAction.CLEAR_AND_IGNORE,
            UpdateFlow.attachAction(ready, false, false, 10, 11)
        )
        assertEquals(
            UpdateFlow.AttachAction.CLEAR_AND_IGNORE,
            UpdateFlow.attachAction(ready, false, true, 11, 11)
        )
        assertEquals(
            UpdateFlow.AttachAction.CLEAR_AND_IGNORE,
            UpdateFlow.attachAction(ready, false, true, 12, 11)
        )
        assertEquals(
            UpdateFlow.AttachAction.SHOW_OFFER,
            UpdateFlow.attachAction(ready, true, true, 10, 11)
        )
        assertEquals(
            UpdateFlow.AttachAction.SHOW_FAILURE,
            UpdateFlow.attachAction(failed, false, false, 10, 11)
        )
        assertEquals(
            UpdateFlow.AttachAction.SHOW_FAILURE,
            UpdateFlow.attachAction(failed, true, false, 10, 11)
        )
    }

    @Test
    fun `dialog tawaran tampil dinilai ulang sesudah kembali dari installer`() {
        // Ekspektasi port Python 1:1 port-2884.py (11 kasus OK,
        // issue #2884): dialog tampil dipertahankan kecuali
        // vonis bersih-bersih (sudah terpasang/berkas hilang).
        val ready = UpdateFlow.SessionPhase.READY
        val downloading = UpdateFlow.SessionPhase.DOWNLOADING
        val failed = UpdateFlow.SessionPhase.FAILED
        val clear = UpdateFlow.AttachAction.CLEAR_AND_IGNORE
        val ignore = UpdateFlow.AttachAction.IGNORE
        assertEquals(
            clear,
            UpdateFlow.resolveAttachAction(ready, false, true, 11, 11, true)
        )
        assertEquals(
            clear,
            UpdateFlow.resolveAttachAction(ready, false, true, 12, 11, true)
        )
        assertEquals(
            clear,
            UpdateFlow.resolveAttachAction(ready, false, false, 10, 11, true)
        )
        assertEquals(
            ignore,
            UpdateFlow.resolveAttachAction(ready, false, true, 10, 11, true)
        )
        assertEquals(
            UpdateFlow.AttachAction.SHOW_OFFER,
            UpdateFlow.resolveAttachAction(ready, false, true, 10, 11, false)
        )
        assertEquals(
            clear,
            UpdateFlow.resolveAttachAction(ready, false, true, 11, 11, false)
        )
        assertEquals(
            ignore,
            UpdateFlow.resolveAttachAction(
                downloading, false, false, 0, 11, true
            )
        )
        assertEquals(
            ignore,
            UpdateFlow.resolveAttachAction(
                downloading, true, false, 0, 11, true
            )
        )
        assertEquals(
            ignore,
            UpdateFlow.resolveAttachAction(failed, false, false, 0, 11, true)
        )
        assertEquals(
            UpdateFlow.AttachAction.SHOW_FAILURE,
            UpdateFlow.resolveAttachAction(failed, false, false, 0, 11, false)
        )
        assertEquals(
            UpdateFlow.AttachAction.SHOW_PROGRESS,
            UpdateFlow.resolveAttachAction(
                downloading, false, false, 0, 11, false
            )
        )
    }

    @Test
    fun `permintaan update baru diantre saat winding down atau versi lain`() {
        // Ekspektasi port Python 1:1 port-2763.py (6 kasus OK).
        val downloading = UpdateFlow.SessionPhase.DOWNLOADING
        assertTrue(
            UpdateFlow.shouldQueueUpdateRequest(downloading, true, 10, 10)
        )
        assertTrue(
            UpdateFlow.shouldQueueUpdateRequest(downloading, true, 10, 11)
        )
        assertTrue(
            UpdateFlow.shouldQueueUpdateRequest(downloading, false, 10, 11)
        )
        assertTrue(
            !UpdateFlow.shouldQueueUpdateRequest(downloading, false, 10, 10)
        )
        assertTrue(
            !UpdateFlow.shouldQueueUpdateRequest(
                UpdateFlow.SessionPhase.READY, false, 10, 11
            )
        )
        assertTrue(
            !UpdateFlow.shouldQueueUpdateRequest(
                UpdateFlow.SessionPhase.FAILED, false, 10, 11
            )
        )
    }

    @Test
    fun `antrean update selalu dimulai terikat atau tanpa dialog`() {
        // Ekspektasi port Python 1:1 port-ui6.py (issue #2821):
        // tanpa activity STARTED antrean tak dibuang dan tak
        // melahirkan dialog di activity STOPPED.
        assertEquals(
            UpdateFlow.PendingStartAction.START_BOUND,
            UpdateFlow.pendingStartAction(true)
        )
        assertEquals(
            UpdateFlow.PendingStartAction.START_UNBOUND,
            UpdateFlow.pendingStartAction(false)
        )
        val src = SourceLocator.findSource(
            "src/main/java/com/tasirin/httpdownloadmanager/" +
                "util/UpdateFlow.kt"
        )?.readText()
        assertTrue("UpdateFlow.kt tidak ditemukan", src != null)
        val pending = src!!.substring(
            src.indexOf("private class PendingRequest"),
            src.indexOf("private class Session")
        )
        assertTrue(!pending.contains("WeakReference"))
        assertTrue(!pending.contains("onStatus"))
        assertTrue(src.contains("PendingStartAction.START_UNBOUND"))
    }

    @Test
    fun `progres dialog update di-throttle seperempat detik`() {
        // Ekspektasi port Python 1:1 port-ui6.py (issue #2831).
        assertTrue(UpdateFlow.shouldRefreshProgressUi(1000, 0, 10, 100))
        assertTrue(!UpdateFlow.shouldRefreshProgressUi(1100, 1000, 20, 100))
        assertTrue(UpdateFlow.shouldRefreshProgressUi(1250, 1000, 20, 100))
        assertTrue(UpdateFlow.shouldRefreshProgressUi(1100, 1000, 100, 100))
        assertTrue(!UpdateFlow.shouldRefreshProgressUi(1100, 1000, 0, 0))
        // Trailing edge (issue #2888, port Python 1:1
        // port-2888.py 6 kasus): potongan tertahan dijadwalkan
        // tampil saat jendela berakhir, bukan dibuang.
        assertEquals(null, UpdateFlow.progressTrailingDelayMs(1000, 0, 10, 100))
        assertEquals(150L, UpdateFlow.progressTrailingDelayMs(1100, 1000, 20, 100))
        assertEquals(1L, UpdateFlow.progressTrailingDelayMs(1249, 1000, 20, 100))
        assertEquals(null, UpdateFlow.progressTrailingDelayMs(1100, 1000, 100, 100))
        assertEquals(150L, UpdateFlow.progressTrailingDelayMs(1100, 1000, 0, 0))
        assertEquals(150L, UpdateFlow.progressTrailingDelayMs(100, 0, 5, 0))
    }

    @Test
    fun `cek update single flight lintas layar dan presentasi ke layar depan`() {
        // Ekspektasi port Python 1:1 port-2992.py (4 kasus target
        // + gerbang): pemanggil STARTED menang, pemanggil STOPPED
        // menyerahkan presentasi ke layar depan, tanpa layar
        // STARTED tak ada dialog yang lahir di back stack.
        assertEquals(
            UpdateFlow.UpdatePresentTarget.CALLER,
            UpdateFlow.updatePresentTarget(true, true)
        )
        assertEquals(
            UpdateFlow.UpdatePresentTarget.CALLER,
            UpdateFlow.updatePresentTarget(true, false)
        )
        assertEquals(
            UpdateFlow.UpdatePresentTarget.FOREGROUND,
            UpdateFlow.updatePresentTarget(false, true)
        )
        assertEquals(
            UpdateFlow.UpdatePresentTarget.NONE,
            UpdateFlow.updatePresentTarget(false, false)
        )
        // Gerbang se-aplikasi: akuisisi kedua gagal selama cek
        // pertama belum dilepas, lalu berhasil sesudah dilepas.
        assertTrue(UpdateFlow.tryBeginUpdateCheck())
        try {
            assertTrue(UpdateFlow.isUpdateCheckInFlight())
            assertTrue(!UpdateFlow.tryBeginUpdateCheck())
        } finally {
            UpdateFlow.endUpdateCheck()
        }
        assertTrue(!UpdateFlow.isUpdateCheckInFlight())
        assertTrue(UpdateFlow.tryBeginUpdateCheck())
        UpdateFlow.endUpdateCheck()
        // attach() wajib menggerbang STARTED sebelum melepas
        // dialog layar lain (issue #2992).
        val src = SourceLocator.findSource(
            "src/main/java/com/tasirin/httpdownloadmanager/" +
                "util/UpdateFlow.kt"
        )!!.readText()
        val attach = src.substring(
            src.indexOf("private fun attach("),
            src.indexOf("private fun showProgress")
        )
        assertTrue(
            attach.indexOf("Lifecycle.State.STARTED") in
                0 until attach.indexOf("dismissDialog(target)")
        )
    }

    @Test
    fun `slot dialog settings dan update berbagi satu antrean`() {
        // Ekspektasi port Python 1:1 port-2995.py (4 kasus):
        // dialog async yang kalah slot diantre, bukan dibuang
        // senyap, dan tak menumpuk di atas dialog update.
        assertEquals(
            UpdateFlow.DialogSlotAction.SHOW,
            UpdateFlow.dialogSlotAction(false, false)
        )
        assertEquals(
            UpdateFlow.DialogSlotAction.QUEUE,
            UpdateFlow.dialogSlotAction(true, false)
        )
        assertEquals(
            UpdateFlow.DialogSlotAction.QUEUE,
            UpdateFlow.dialogSlotAction(false, true)
        )
        assertEquals(
            UpdateFlow.DialogSlotAction.QUEUE,
            UpdateFlow.dialogSlotAction(true, true)
        )
        val src = SourceLocator.findSource(
            "src/main/java/com/tasirin/httpdownloadmanager/" +
                "util/UpdateFlow.kt"
        )!!.readText()
        // Dialog update menunggu slot Settings kosong dan
        // memberi tahu pendengar saat ia tutup.
        assertTrue(src.contains("isExternalDialogShowing(activity)"))
        assertTrue(src.contains("notifyDialogDismissed(activity)"))
        val settings = SourceLocator.findSource(
            "src/main/java/com/tasirin/httpdownloadmanager/" +
                "SettingsActivity.kt"
        )!!.readText()
        assertTrue(settings.contains("registerExternalDialog(this@SettingsActivity, dialog)"))
        assertTrue(settings.contains("isDialogShowingOn(this@SettingsActivity)"))
        // Pemilih volume + diagnostik mengantre saat kalah slot.
        assertTrue(
            settings.split("pendingDialogRetries.add").size - 1 >= 6
        )
        // Sesi baru juga menilai slot (issue #3059): startSession
        // tak boleh langsung showProgress di atas dialog Settings
        // yang sedang tampil, gerbangnya sebelum showProgress.
        val start = src.substring(
            src.indexOf("private fun startSession("),
            src.indexOf("fun attachPending(")
        )
        assertTrue(
            start.indexOf("isExternalDialogShowing(activity)") in
                0 until start.indexOf("showProgress(fresh, activity)")
        )
        assertTrue(start.contains("DialogSlotAction.SHOW"))
        // Drain antrean Settings digerbangi STARTED (issue
        // #3060): dismiss dialog update yang dipindah ke Main
        // tak melahirkan dialog antrean di Settings STOPPED;
        // antrean jalan di onResume sebelum attachPending.
        val drain = settings.substring(
            settings.indexOf("private fun drainPendingDialogRetries("),
            settings.indexOf("private fun AlertDialog.Builder.showOnce()")
        )
        assertTrue(
            drain.indexOf("Lifecycle.State.STARTED") in
                0 until drain.indexOf("pendingDialogRetries.removeFirstOrNull()")
        )
        val resume = settings.substring(
            settings.indexOf("override fun onResume()"),
            settings.indexOf("override fun onPause()")
        )
        assertTrue(
            resume.indexOf("drainPendingDialogRetries") in
                0 until resume.indexOf(".attachPending(this)")
        )
        // Drain loop sampai slot terisi/antrean habis (issue
        // #3061): retry toast-only tak memacetkan sisa antrean,
        // retry volume async ditunggu hasilnya, dan sesudah
        // loop presentasi update ditempel bila slot kosong.
        assertTrue(drain.contains("while (activeSettingsDialog"))
        assertTrue(
            drain.indexOf("retry.invoke()") <
                drain.indexOf("volumeChooserInFlight")
        )
        assertTrue(
            drain.indexOf("volumeChooserInFlight") <
                drain.indexOf("updateFlow.attachPending(this)")
        )
        // Cabang async pemilih volume yang berakhir toast
        // (gerbang Simpan/generasi, volume kosong) dan
        // pembatalannya oleh Simpan ikut men-drain lagi.
        val chooser = settings.substring(
            settings.indexOf("private fun showVolumeChooser()"),
            settings.indexOf("private fun launchExtraFolderPicker")
        )
        assertTrue(
            chooser.split("drainPendingDialogRetries").size - 1 >= 2
        )
        // "savingSettings = true" juga muncul lebih awal di
        // berkas: cari sesudah awal wireSave agar rentang tak
        // terbalik.
        val wireSaveStart = settings.indexOf("private fun wireSave()")
        val wireSave = settings.substring(
            wireSaveStart,
            settings.indexOf("savingSettings = true", wireSaveStart)
        )
        assertTrue(wireSave.contains("drainPendingDialogRetries"))
    }

    @Test
    fun `vonis update diterbitkan ke baris status settings`() {
        // Issue #3062: baris status Settings tak boleh macet
        // di checking/available sesudah gerbang lintas layar
        // dan vonis senyap. Semua jalur vonis menerbitkan
        // status ke pendengar terdaftar, bukan hanya callback
        // sesi yang bisa null/STOPPED.
        val src = SourceLocator.findSource(
            "src/main/java/com/tasirin/httpdownloadmanager/" +
                "util/UpdateFlow.kt"
        )!!.readText()
        assertTrue(src.contains("fun registerUpdateStatusListener("))
        assertTrue(src.contains("fun clearUpdateStatusListener("))
        assertTrue(src.contains("fun publishUpdateStatus("))
        // ALREADY_INSTALLED mengoreksi status, bukan pulang senyap.
        val installed = src.substring(
            src.indexOf("ReadyClearReason.ALREADY_INSTALLED ->"),
            src.indexOf("ReadyClearReason.NONE ->")
        )
        assertTrue(installed.contains("publishUpdateStatus(latest)"))
        assertTrue(installed.contains("onStatus(latest)"))
        // notifyLatest menerbitkan sebelum gerbang STARTED.
        val notify = src.substring(
            src.indexOf("private fun notifyLatest("),
            src.indexOf("private fun deleteUpdatesDir(")
        )
        assertTrue(
            notify.indexOf("publishUpdateStatus") in
                0 until notify.indexOf("Lifecycle.State.STARTED")
        )
        // Sesi baru menerbitkan downloading walau tanpa activity.
        val start = src.substring(
            src.indexOf("private fun startSession("),
            src.indexOf("fun attachPending(")
        )
        assertTrue(
            start.indexOf("publishUpdateStatus") in
                0 until start.indexOf("if (activity != null)")
        )
        val settings = SourceLocator.findSource(
            "src/main/java/com/tasirin/httpdownloadmanager/" +
                "SettingsActivity.kt"
        )!!.readText()
        assertTrue(settings.contains("registerUpdateStatusListener(this)"))
        assertTrue(settings.contains("clearUpdateStatusListener(this)"))
        // Ketukan yang kalah gerbang: toast, bukan status
        // checking tanpa callback penyelesaian.
        val check = settings.substring(
            settings.indexOf("private fun checkForUpdate()"),
            settings.indexOf("private fun refreshPortInput()")
        )
        val gate = check.substring(
            0, check.indexOf("binding.btnCheckUpdate.isEnabled = false")
        )
        assertTrue(gate.contains("Toast.makeText"))
        assertTrue(!gate.contains("binding.updateStatus.text"))
        // Vonis cek About Main ikut diterbitkan.
        val main = SourceLocator.findSource(
            "src/main/java/com/tasirin/httpdownloadmanager/" +
                "MainActivity.kt"
        )!!.readText()
        val about = main.substring(
            main.indexOf("private fun checkUpdateFromAbout()"),
            main.indexOf("override fun onAction(")
        )
        assertTrue(
            about.split("publishUpdateStatus").size - 1 >= 3
        )
    }

    @Test
    fun `sesi ready berkas hilang diberi tahu dan diunduh ulang`() {
        // Ekspektasi port Python 1:1 port-2998.py (7 kasus):
        // sudah terpasang senyap, berkas hilang sebelum
        // terpasang wajib berstatus.
        val ready = UpdateFlow.SessionPhase.READY
        assertEquals(
            UpdateFlow.ReadyClearReason.NONE,
            UpdateFlow.readyClearReason(ready, true, 10, 11)
        )
        assertEquals(
            UpdateFlow.ReadyClearReason.FILE_MISSING,
            UpdateFlow.readyClearReason(ready, false, 10, 11)
        )
        assertEquals(
            UpdateFlow.ReadyClearReason.ALREADY_INSTALLED,
            UpdateFlow.readyClearReason(ready, true, 11, 11)
        )
        assertEquals(
            UpdateFlow.ReadyClearReason.ALREADY_INSTALLED,
            UpdateFlow.readyClearReason(ready, false, 11, 11)
        )
        assertEquals(
            UpdateFlow.ReadyClearReason.ALREADY_INSTALLED,
            UpdateFlow.readyClearReason(ready, false, 12, 11)
        )
        assertEquals(
            UpdateFlow.ReadyClearReason.NONE,
            UpdateFlow.readyClearReason(
                UpdateFlow.SessionPhase.DOWNLOADING, false, 10, 11
            )
        )
        assertEquals(
            UpdateFlow.ReadyClearReason.NONE,
            UpdateFlow.readyClearReason(
                UpdateFlow.SessionPhase.FAILED, false, 10, 11
            )
        )
        val src = SourceLocator.findSource(
            "src/main/java/com/tasirin/httpdownloadmanager/" +
                "util/UpdateFlow.kt"
        )!!.readText()
        // Jalur ketuk cek: FILE_MISSING jatuh ke unduh ulang
        // (tanpa return), jalur tempel: toast + status.
        assertTrue(src.contains("ReadyClearReason.FILE_MISSING"))
        assertTrue(src.contains("R.string.update_cache_missing"))
    }

    @Test
    fun `vonis latest membuang antrean update`() {
        // Issue #2845: clearCachedUpdate wajib membuang
        // pendingRequest lebih dulu, agar antrean lama tak
        // dimulai sesudah sesi berjalan selesai.
        val src = SourceLocator.findSource(
            "src/main/java/com/tasirin/httpdownloadmanager/util/UpdateFlow.kt"
        )!!.readText()
        val clearAt = src.indexOf("fun clearCachedUpdate")
        assertTrue(clearAt >= 0)
        val body = src.substring(clearAt, src.indexOf("private fun notifyLatest", clearAt))
        assertTrue(body.indexOf("pendingRequest = null") in 0 until
            body.indexOf("latestAction(pending?.phase)"))
    }

    @Test
    fun `vonis latest membatalkan unduhan update yang berjalan`() {
        // Ekspektasi port Python 1:1 port-2993.py (4 kasus):
        // Latest saat DOWNLOADING membatalkan sesi, bukan
        // membiarkannya selesai lalu menawarkan pasang versi
        // yang baru saja dinyatakan tidak ada.
        assertEquals(
            UpdateFlow.LatestAction.CANCEL_DOWNLOADING,
            UpdateFlow.latestAction(UpdateFlow.SessionPhase.DOWNLOADING)
        )
        assertEquals(
            UpdateFlow.LatestAction.CLEAR_SESSION,
            UpdateFlow.latestAction(UpdateFlow.SessionPhase.READY)
        )
        assertEquals(
            UpdateFlow.LatestAction.CLEAR_SESSION,
            UpdateFlow.latestAction(UpdateFlow.SessionPhase.FAILED)
        )
        assertEquals(
            UpdateFlow.LatestAction.CLEAR_CACHE_ONLY,
            UpdateFlow.latestAction(null)
        )
        val src = SourceLocator.findSource(
            "src/main/java/com/tasirin/httpdownloadmanager/util/UpdateFlow.kt"
        )!!.readText()
        val clearAt = src.indexOf("fun clearCachedUpdate")
        val body = src.substring(clearAt, src.indexOf("private fun notifyLatest", clearAt))
        assertTrue(body.contains("target.supersededByLatest = true"))
        assertTrue(body.contains("requestCancel(target)"))
        assertTrue(body.contains("notifyLatest(target, context)"))
    }

    @Test
    fun `apk cache dibuat terbaca installer android enam`() {
        val dir = Files.createTempDirectory("update-flow").toFile()
        try {
            val apk = File(dir, "update-1.apk").apply {
                writeBytes(byteArrayOf(1, 2, 3))
                setReadable(false, false)
            }
            assertTrue(UpdateFlow.makeInstallerReadable(apk))
            val perms = Files.getPosixFilePermissions(apk.toPath())
            assertTrue(PosixFilePermission.OTHERS_READ in perms)
            val dirPerms = Files.getPosixFilePermissions(dir.toPath())
            assertTrue(PosixFilePermission.OTHERS_EXECUTE in dirPerms)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `sesi melepas activity lama saat hancur`() {
        // Issue #2692: dialog/view/callback sesi adalah referensi
        // kuat ke activity; ON_DESTROY wajib melepasnya dan
        // present() yang tak STARTED melepas dialog lama.
        val src = SourceLocator.findSource(
            "src/main/java/com/tasirin/httpdownloadmanager/" +
                "util/UpdateFlow.kt"
        )?.readText()
        assertTrue("UpdateFlow.kt tidak ditemukan", src != null)
        assertTrue(src!!.contains("Lifecycle.Event.ON_DESTROY"))
        assertTrue(src.contains("target.onStatus = null"))
        val present = src.substring(
            src.indexOf("private fun present"),
            src.indexOf("private fun attach(")
        )
        assertTrue(present.contains("dismissDialog(target)"))
        // Observer lama wajib dilepas saat sesi berpindah
        // activity dan saat sesi dibuang (issue #2762), bukan
        // menumpuk tiap ping-pong Main-Settings.
        val bind = src.substring(
            src.indexOf("private fun bind("),
            src.indexOf("private suspend fun runSession")
        )
        assertTrue(bind.contains("removeObserver(old)"))
        assertTrue(bind.contains("target.lifecycleObserver = observer"))
        // Issue #2823: ON_DESTROY juga melepas observer dari
        // field sesi, bukan hanya dialog/callback/activityRef.
        assertTrue(bind.contains("target.lifecycleObserver === observer"))
        assertTrue(bind.contains("target.lifecycleObserver = null"))
        assertTrue(bind.contains("target.observedActivity = null"))
        val clear = src.substring(
            src.indexOf("private fun clearSession"),
            src.indexOf("internal fun makeInstallerReadable")
        )
        assertTrue(clear.contains("removeObserver(observer)"))
    }

    @Test
    fun `bar progres dialog update dibuat dari overlay dialog`() {
        // Issue #2761: ProgressBar dari konteks activity membaca
        // colorAccent oranye induk; wajib dari ContextThemeWrapper
        // overlay dialog agar tint biru primer.
        val src = SourceLocator.findSource(
            "src/main/java/com/tasirin/httpdownloadmanager/" +
                "util/UpdateFlow.kt"
        )?.readText()
        assertTrue("UpdateFlow.kt tidak ditemukan", src != null)
        val show = src!!.substring(
            src.indexOf("private fun showProgress"),
            src.indexOf("private fun progressText")
        )
        assertTrue(show.contains("ContextThemeWrapper("))
        assertTrue(show.contains("ProgressBar(\n            dialogContext"))
        assertTrue(!show.contains("ProgressBar(\n            activity"))
    }
}
