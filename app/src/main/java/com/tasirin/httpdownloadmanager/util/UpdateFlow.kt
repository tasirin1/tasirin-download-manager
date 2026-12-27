package com.tasirin.httpdownloadmanager.util

// AlertDialog AppCompat, BUKAN android.app.AlertDialog: yang platform
// mengabaikan overlay alertDialogTheme tema aplikasi, sehingga dialog
// update tampil abu gelap + tombol oranye colorAccent induk (keluhan
// owner 2026-12-25 "jelek amat"). AppCompat menyamakan panel terang
// + tombol biru primer dengan dialog lain di aplikasi.
import androidx.appcompat.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.view.ContextThemeWrapper
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import androidx.core.net.toUri
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.tasirin.httpdownloadmanager.App
import com.tasirin.httpdownloadmanager.R
import java.io.File
import java.lang.ref.WeakReference
import java.net.HttpURLConnection
import java.util.concurrent.atomic.AtomicBoolean
import java.util.WeakHashMap
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Alur UI unduh update langsung (keputusan owner 2026-12-25,
 * gaya SmartTube), dipakai bersama dialog About MainActivity
 * dan SettingsActivity agar perilakunya tak divergen lagi
 * (pelajaran issue #1476). Menekan cek update dan ada versi
 * lebih baru = unduhan langsung jalan dengan dialog progres
 * yang bisa dibatalkan; selesai + terverifikasi = tombol
 * pasang menembak installer sistem.
 *
 * Sesi hidup di scope aplikasi, bukan lifecycleScope activity
 * (issue #2630): rotasi/kematian activity tak membuang hasil
 * unduhan — dialog progres/tawaran/gagal ditempel ulang ke
 * activity berikutnya lewat [attachPending] dari onResume.
 */
object UpdateFlow {

    internal enum class SessionPhase { DOWNLOADING, READY, FAILED }

    internal enum class AttachAction {
        SHOW_PROGRESS, SHOW_OFFER, SHOW_FAILURE, CLEAR_AND_IGNORE, IGNORE
    }

    internal enum class PendingStartAction { START_BOUND, START_UNBOUND }

    internal enum class UpdatePresentTarget { CALLER, FOREGROUND, NONE }

    internal enum class ReadyClearReason {
        NONE, ALREADY_INSTALLED, FILE_MISSING
    }

    /** Alasan sesi READY dibersihkan (issue #2998): sudah
     *  terpasang memang senyap (kembali dari installer sukses),
     *  tetapi berkas cache yang hilang sebelum terpasang wajib
     *  diberi tahu / diunduh ulang, bukan lenyap tanpa status.
     *  ALREADY_INSTALLED menang atas FILE_MISSING. Murni agar
     *  bisa di-unit-test. */
    internal fun readyClearReason(
        phase: SessionPhase,
        fileExists: Boolean,
        installedVersionCode: Long,
        readyVersionCode: Int
    ): ReadyClearReason = when {
        phase != SessionPhase.READY -> ReadyClearReason.NONE
        installedVersionCode >= readyVersionCode ->
            ReadyClearReason.ALREADY_INSTALLED
        !fileExists -> ReadyClearReason.FILE_MISSING
        else -> ReadyClearReason.NONE
    }

    internal enum class DialogSlotAction { SHOW, QUEUE }

    /** Slot dialog satu layar (issue #2995): dialog Settings
     *  async dan dialog update berbagi satu slot — yang datang
     *  saat slot terisi diantre, bukan dibuang senyap dan bukan
     *  menumpuk di atas dialog cancelable=false. Murni agar
     *  bisa di-unit-test. */
    internal fun dialogSlotAction(
        settingsDialogShowing: Boolean,
        updateDialogShowing: Boolean
    ): DialogSlotAction =
        if (settingsDialogShowing || updateDialogShowing) {
            DialogSlotAction.QUEUE
        } else {
            DialogSlotAction.SHOW
        }

    internal enum class LatestAction {
        CANCEL_DOWNLOADING, CLEAR_SESSION, CLEAR_CACHE_ONLY
    }

    /** Aksi vonis Latest atas sesi yang ada (issue #2993):
     *  unduhan berjalan wajib dibatalkan — vonis terbaru tak
     *  boleh berdampingan dengan tawaran pasang versi yang baru
     *  saja dinyatakan tidak ada/ditarik. Sesi siap/gagal cukup
     *  dibuang, tanpa sesi cukup bersihkan cache. Murni agar
     *  bisa di-unit-test. */
    internal fun latestAction(phase: SessionPhase?): LatestAction =
        when (phase) {
            SessionPhase.DOWNLOADING -> LatestAction.CANCEL_DOWNLOADING
            SessionPhase.READY, SessionPhase.FAILED ->
                LatestAction.CLEAR_SESSION
            null -> LatestAction.CLEAR_CACHE_ONLY
        }

    /** Layar tujuan presentasi hasil cek update (issue #2992):
     *  pemanggil yang masih STARTED menang; pemanggil yang sudah
     *  STOPPED (pengguna pindah layar selagi cek jaringan jalan)
     *  tak boleh merebut dialog dari layar depan — hasil ditempel
     *  ke activity depan terakhir yang tercatat, atau jalan tanpa
     *  dialog sampai attachPending berikutnya. Murni agar bisa
     *  di-unit-test. */
    internal fun updatePresentTarget(
        callerStarted: Boolean,
        foregroundStarted: Boolean
    ): UpdatePresentTarget = when {
        callerStarted -> UpdatePresentTarget.CALLER
        foregroundStarted -> UpdatePresentTarget.FOREGROUND
        else -> UpdatePresentTarget.NONE
    }

    /** Progres dialog cukup diperbarui 4x/detik (issue
     *  #2831): potongan 64 KB di jaringan cepat tiba ratusan
     *  kali per detik dan tiap satunya dulu memposting
     *  runnable + format teks ke main thread. Selesai penuh
     *  selalu ditampilkan. Murni agar bisa di-unit-test. */
    internal fun shouldRefreshProgressUi(
        nowMs: Long,
        lastMs: Long,
        done: Long,
        total: Long
    ): Boolean =
        (total > 0L && done >= total) || nowMs - lastMs >= 250L

    /** Jeda trailing edge throttle progres (issue #2888):
     *  potongan yang tertahan jendela 250 ms dulu dibuang tanpa
     *  penjadwalan, jadi bila aliran lalu macet (atau total
     *  baru diketahui) label/bar basi tanpa batas sampai
     *  potongan berikutnya. Null = segarkan sekarang; selain
     *  itu jeda sampai jendela berakhir. Murni agar bisa
     *  di-unit-test. */
    internal fun progressTrailingDelayMs(
        nowMs: Long,
        lastMs: Long,
        done: Long,
        total: Long
    ): Long? =
        if (shouldRefreshProgressUi(nowMs, lastMs, done, total)) {
            null
        } else {
            (250L - (nowMs - lastMs)).coerceAtLeast(1L)
        }

    /** Antrean update selalu dimulai sesudah sesi lama selesai
     *  (issue #2821): terikat hanya bila ada activity STARTED
     *  saat itu; tanpa activity terlihat sesi tetap jalan tanpa
     *  dialog dan ditempel [attachPending] pada onResume
     *  berikutnya — bukan dibuang, bukan dialog di activity
     *  STOPPED. Murni agar bisa di-unit-test. */
    internal fun pendingStartAction(
        hasStartedActivity: Boolean
    ): PendingStartAction =
        if (hasStartedActivity) PendingStartAction.START_BOUND
        else PendingStartAction.START_UNBOUND

    /** Keputusan tempel-ulang sesi ke activity baru (issue
     *  #2630). Murni agar bisa di-unit-test. */
    internal fun attachAction(
        phase: SessionPhase,
        cancelRequested: Boolean,
        fileExists: Boolean,
        installedVersionCode: Long,
        readyVersionCode: Int
    ): AttachAction = when (phase) {
        SessionPhase.DOWNLOADING ->
            if (cancelRequested) AttachAction.IGNORE
            else AttachAction.SHOW_PROGRESS
        SessionPhase.READY ->
            if (!fileExists || installedVersionCode >= readyVersionCode) {
                AttachAction.CLEAR_AND_IGNORE
            } else {
                AttachAction.SHOW_OFFER
            }
        SessionPhase.FAILED -> AttachAction.SHOW_FAILURE
    }

    /** Vonis tempel-ulang saat dialog sesi mungkin sudah tampil
     *  di activity yang sama (issue #2884): dialog yang tampil
     *  dipertahankan, kecuali vonis bersih-bersih — tawaran
     *  pasang yang masih tampil sesudah kembali dari installer
     *  (atau berkas cache-nya hilang) wajib dinilai ulang, bukan
     *  pulang di gerbang dialog-tampil sebelum [attachAction]
     *  sempat menilai versi terpasang/keberadaan berkas.
     *  Murni agar bisa di-unit-test. */
    internal fun resolveAttachAction(
        phase: SessionPhase,
        cancelRequested: Boolean,
        fileExists: Boolean,
        installedVersionCode: Long,
        readyVersionCode: Int,
        dialogShowingOnSameActivity: Boolean
    ): AttachAction {
        val action = attachAction(
            phase, cancelRequested, fileExists,
            installedVersionCode, readyVersionCode
        )
        return if (
            dialogShowingOnSameActivity &&
            action != AttachAction.CLEAR_AND_IGNORE
        ) {
            AttachAction.IGNORE
        } else {
            action
        }
    }

    /** Permintaan cek baru wajib diantre, bukan dibuang (issue
     *  #2763): sesi lama sedang winding-down sesudah batal,
     *  atau sedang mengunduh versi lain dari yang baru
     *  ditemukan. Versi sama yang sehat cukup ditempel.
     *  Murni agar bisa di-unit-test. */
    internal fun shouldQueueUpdateRequest(
        phase: SessionPhase,
        cancelRequested: Boolean,
        existingVersionCode: Int,
        newVersionCode: Int
    ): Boolean = phase == SessionPhase.DOWNLOADING &&
        (cancelRequested || newVersionCode != existingVersionCode)

    /** Permintaan update yang diantre selagi sesi lama
     *  winding-down / mengunduh versi lain (issue #2763).
     *  Sengaja TANPA activity/callback status (issue #2821):
     *  activity penekan cek bisa STOPPED di back stack atau
     *  hancur sebelum sesi lama selesai, dan mengikat antrean
     *  ke sana membuat dialog lahir tak terlihat atau antrean
     *  hilang diam-diam. Hanya info + konteks aplikasi yang
     *  disimpan; pengikatan dipilih saat antrean dimulai. */
    private class PendingRequest(
        val info: UpdateInfo,
        val appContext: Context
    )

    private class Session(val info: UpdateInfo) {
        var phase: SessionPhase = SessionPhase.DOWNLOADING
        val cancelled = AtomicBoolean(false)
        // Dibatalkan oleh vonis Latest (issue #2993): akhir sesi
        // tak menampilkan toast/status batal — pengguna sudah
        // diberi tahu versi terpasang adalah yang terbaru.
        var supersededByLatest: Boolean = false
        val connection = AtomicReference<HttpURLConnection?>(null)
        @Volatile var done: Long = 0L
        @Volatile var lastProgressUiMs: Long = 0L
        @Volatile var progressTrailingJob: Job? = null
        @Volatile var total: Long = info.apkSize.coerceAtLeast(0L)
        var file: File? = null
        var reason: String = ""
        var activityRef: WeakReference<AppCompatActivity>? = null
        var onStatus: ((String) -> Unit)? = null
        var dialog: AlertDialog? = null
        var dialogActivity: WeakReference<AppCompatActivity>? = null
        var progressBar: ProgressBar? = null
        var progressLabel: TextView? = null
        var observedActivity: WeakReference<AppCompatActivity>? = null
        var lifecycleObserver: LifecycleEventObserver? = null
    }

    /** Satu sesi update aktif untuk seluruh aplikasi
     *  (single-flight issue #2628 + tahan rotasi #2630). */
    @Volatile
    private var session: Session? = null

    @Volatile
    private var pendingRequest: PendingRequest? = null

    /** Gerbang cek update se-aplikasi (issue #2992): penjaga
     *  per-instance Main/Settings membiarkan dua cek jaringan
     *  berjalan paralel lintas layar dan yang selesai belakangan
     *  merebut dialog dari layar depan. Satu cek pada satu waktu
     *  untuk seluruh aplikasi. */
    private val updateCheckInFlight = AtomicBoolean(false)

    /** Activity depan terakhir yang tercatat lewat attachPending
     *  (onResume Main/Settings, issue #2992): tujuan presentasi
     *  hasil cek yang pemanggilnya sudah STOPPED. Weak + dinilai
     *  ulang STARTED saat dipakai, jadi activity hancur/STOPPED
     *  tak pernah menerima dialog. */
    @Volatile
    private var foregroundRef: WeakReference<AppCompatActivity>? = null

    /** Ambil gerbang cek update; false = cek lain sedang jalan
     *  di layar mana pun (issue #2992). */
    fun tryBeginUpdateCheck(): Boolean =
        updateCheckInFlight.compareAndSet(false, true)

    /** Lepas gerbang cek update (issue #2992); aman dipanggil
     *  berulang dari finally pemanggil. */
    fun endUpdateCheck() {
        updateCheckInFlight.set(false)
    }

    fun isUpdateCheckInFlight(): Boolean = updateCheckInFlight.get()

    /** Dialog non-update yang sedang tampil per activity
     *  (issue #2995), didaftarkan SettingsActivity.showOnce:
     *  dialog update tak menumpuk di atasnya, melainkan
     *  menunggu attachPending sesudah dialog itu tutup.
     *  Kunci + nilai weak agar activity/dialog tak tertahan
     *  sesi singleton. */
    private val externalDialogs =
        WeakHashMap<AppCompatActivity, WeakReference<AlertDialog>>()

    fun registerExternalDialog(
        activity: AppCompatActivity,
        dialog: AlertDialog
    ) {
        externalDialogs[activity] = WeakReference(dialog)
    }

    private fun isExternalDialogShowing(
        activity: AppCompatActivity
    ): Boolean = externalDialogs[activity]?.get()?.isShowing == true

    /** True bila dialog sesi update sedang tampil di
     *  [activity] (issue #2995): showOnce Settings mengantre
     *  dialognya alih-alih menumpuk di atasnya. */
    fun isDialogShowingOn(activity: AppCompatActivity): Boolean {
        val pending = session ?: return false
        return pending.dialog?.isShowing == true &&
            pending.dialogActivity?.get() === activity
    }

    /** Pendengar tutup dialog update (issue #2995): Settings
     *  mendaftarkannya agar antrean dialognya jalan sesudah
     *  dialog update tutup. Dilepas di onDestroy pemiliknya;
     *  activity dinilai weak sebelum pendengar dipanggil. */
    @Volatile
    private var dialogDismissedListener:
        Pair<WeakReference<AppCompatActivity>, () -> Unit>? = null

    fun registerDialogDismissedListener(
        activity: AppCompatActivity,
        listener: () -> Unit
    ) {
        dialogDismissedListener = WeakReference(activity) to listener
    }

    fun clearDialogDismissedListener(activity: AppCompatActivity) {
        if (dialogDismissedListener?.first?.get() === activity) {
            dialogDismissedListener = null
        }
    }

    private fun notifyDialogDismissed(activity: AppCompatActivity) {
        val registered = dialogDismissedListener ?: return
        if (registered.first.get() === activity) {
            registered.second.invoke()
        }
    }

    /** Pendengar baris status update Settings (issue #3062):
     *  vonis cek/unduhan dari layar mana pun diterbitkan ke
     *  sini, bukan hanya ke callback sesi yang bisa null saat
     *  presentasi diarahkan ke layar depan lain atau gugur
     *  saat activity terikat STOPPED. Tanpa ini baris status
     *  bisa macet di "checking"/"available" tanpa batas.
     *  Dilepas di onDestroy pemiliknya; activity weak. */
    @Volatile
    private var statusListener:
        Pair<WeakReference<AppCompatActivity>, (String) -> Unit>? = null

    fun registerUpdateStatusListener(
        activity: AppCompatActivity,
        listener: (String) -> Unit
    ) {
        statusListener = WeakReference(activity) to listener
    }

    fun clearUpdateStatusListener(activity: AppCompatActivity) {
        if (statusListener?.first?.get() === activity) {
            statusListener = null
        }
    }

    fun publishUpdateStatus(text: String) {
        val registered = statusListener ?: return
        val activity = registered.first.get() ?: return
        if (!activity.isFinishing && !activity.isDestroyed) {
            registered.second.invoke(text)
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    /**
     * Mulai unduh [info] sekarang, atau tempel ke sesi yang
     * sudah berjalan/siap untuk versi yang sama. [onStatus]
     * menerima teks status Inggris untuk baris status
     * pemanggil (Settings).
     */
    fun downloadAndOfferInstall(
        activity: AppCompatActivity,
        info: UpdateInfo,
        onStatus: (String) -> Unit = {}
    ) {
        if (activity.isFinishing || activity.isDestroyed) return
        // Hasil cek hanya dipresentasikan ke layar STARTED
        // (issue #2992): pemanggil STOPPED tak merebut dialog
        // dari layar depan dan tak melahirkan dialog tak terlihat
        // di back stack; tanpa layar STARTED sesi jalan tanpa
        // dialog sampai attachPending berikutnya.
        val callerStarted = activity.lifecycle.currentState
            .isAtLeast(Lifecycle.State.STARTED)
        if (callerStarted) foregroundRef = WeakReference(activity)
        val foreground = foregroundRef?.get()?.takeIf {
            !it.isFinishing && !it.isDestroyed &&
                it.lifecycle.currentState
                    .isAtLeast(Lifecycle.State.STARTED)
        }
        val target = when (
            updatePresentTarget(callerStarted, foreground != null)
        ) {
            UpdatePresentTarget.CALLER -> activity
            UpdatePresentTarget.FOREGROUND -> foreground
            UpdatePresentTarget.NONE -> null
        }
        // Callback status hanya sah untuk activity pemanggil;
        // layar depan lain menerima dialog tanpa callback asing.
        val targetStatus = if (target === activity) onStatus else null
        val existing = session
        if (existing != null) {
            when {
                existing.phase == SessionPhase.DOWNLOADING -> {
                    publishUpdateStatus(
                        activity.getString(
                            R.string.update_downloading,
                            info.versionName
                        )
                    )
                    if (target != null) {
                        bind(existing, target, targetStatus)
                    }
                    if (shouldQueueUpdateRequest(
                            existing.phase,
                            existing.cancelled.get(),
                            existing.info.versionCode,
                            info.versionCode
                        )
                    ) {
                        // Antre, jangan buang diam-diam (issue
                        // #2763): dimulai otomatis sesudah sesi
                        // lama selesai winding-down / selesai
                        // mengunduh versi lamanya. Batal eksplisit
                        // sesudah ini membuang antrean
                        // (requestCancel).
                        pendingRequest = PendingRequest(
                            info, activity.applicationContext
                        )
                        onStatus(
                            activity.getString(
                                R.string.update_downloading,
                                info.versionName
                            )
                        )
                        if (existing.cancelled.get()) {
                            Toast.makeText(
                                activity,
                                activity.getString(
                                    R.string.update_downloading,
                                    info.versionName
                                ),
                                Toast.LENGTH_SHORT
                            ).show()
                        } else if (target != null) {
                            attach(existing, target)
                        }
                    } else if (target != null) {
                        attach(existing, target)
                    }
                    return
                }
                existing.phase == SessionPhase.READY &&
                    existing.info.versionCode == info.versionCode -> {
                    when (
                        readyClearReason(
                            existing.phase,
                            existing.file?.isFile == true,
                            installedVersionCode(activity),
                            info.versionCode
                        )
                    ) {
                        // Berkas cache hilang (issue #2998):
                        // ketukan cek ini mengunduh ulang, bukan
                        // menempel ke sesi kosong lalu pulang
                        // tanpa unduhan pengganti.
                        ReadyClearReason.FILE_MISSING -> {
                            clearSession(existing)
                            deleteUpdatesDir(activity)
                        }
                        ReadyClearReason.ALREADY_INSTALLED -> {
                            clearSession(existing)
                            deleteUpdatesDir(activity)
                            // Bukan pulang senyap (issue #3062):
                            // status "available" yang baru ditulis
                            // pemanggil wajib dikoreksi vonis ini.
                            val latest = activity.getString(
                                R.string.update_latest
                            )
                            onStatus(latest)
                            publishUpdateStatus(latest)
                            return
                        }
                        ReadyClearReason.NONE -> {
                            publishUpdateStatus(
                                activity.getString(
                                    R.string.update_ready,
                                    info.versionName
                                )
                            )
                            if (target != null) {
                                bind(existing, target, targetStatus)
                                attach(existing, target)
                            }
                            return
                        }
                    }
                }
                else -> clearSession(existing)
            }
        }
        pendingRequest = null
        startSession(info, target, targetStatus, activity.applicationContext)
    }

    /** Mulai sesi unduh baru; [activity] null = jalan tanpa
     *  dialog sampai [attachPending] menempelkannya ke layar
     *  yang terlihat (issue #2821). Dialog progres hanya
     *  dibuat di activity STARTED, sejajar gerbang present(). */
    private fun startSession(
        info: UpdateInfo,
        activity: AppCompatActivity?,
        onStatus: ((String) -> Unit)?,
        appContext: Context
    ) {
        val fresh = Session(info)
        session = fresh
        publishUpdateStatus(
            appContext.getString(
                R.string.update_downloading, info.versionName
            )
        )
        if (activity != null) {
            bind(fresh, activity, onStatus)
            // Slot dialog layar tujuan juga dinilai di sini
            // (issue #3059), bukan hanya attach(): sesi baru
            // dari hasil cek Available dan sesi antrean yang
            // dimulai sesudah sesi lama selesai sama-sama lewat
            // startSession, dan dialog progres cancelable=false
            // tak boleh menumpuk dialog Settings yang sedang
            // tampil. Sesi tetap jalan; dismiss dialog Settings
            // menempelkannya lewat attachPending.
            if (activity.lifecycle.currentState
                    .isAtLeast(Lifecycle.State.STARTED) &&
                dialogSlotAction(
                    isExternalDialogShowing(activity), false
                ) == DialogSlotAction.SHOW
            ) {
                showProgress(fresh, activity)
            }
            onStatus?.invoke(
                activity.getString(
                    R.string.update_downloading, info.versionName
                )
            )
        }
        scope.launch { runSession(fresh, appContext) }
    }

    /** Tempel ulang sesi yang tertunda (progres/tawaran/gagal)
     *  ke [activity] yang baru resume — jalan pulih sesudah
     *  rotasi, Home, atau kembali dari installer (issue #2630). */
    fun attachPending(
        activity: AppCompatActivity,
        onStatus: ((String) -> Unit)? = null
    ) {
        if (activity.isFinishing || activity.isDestroyed) return
        // Catat layar depan walau belum ada sesi (issue #2992):
        // hasil cek yang pemanggilnya keburu STOPPED dipresentasikan
        // ke layar ini, bukan ke back stack.
        if (activity.lifecycle.currentState
                .isAtLeast(Lifecycle.State.STARTED)
        ) {
            foregroundRef = WeakReference(activity)
        }
        val pending = session ?: return
        bind(pending, activity, onStatus)
        attach(pending, activity)
    }

    /** True bila sesi update masih tertunda (mengunduh/siap/
     *  gagal belum diakui) — pembersih sampah Settings tak
     *  boleh menyentuh folder updates selama itu (issue #2631). */
    fun hasPendingUpdate(): Boolean = session != null

    /** Bersihkan APK update di cache + sesi yang sudah tak
     *  relevan (issue #2631): dipanggil saat cek berstatus
     *  Latest (termasuk sesudah instalasi sukses). Unduhan
     *  yang sedang berjalan ikut dibatalkan (issue #2993):
     *  vonis terbaru tak boleh diikuti tawaran pasang versi
     *  yang baru saja dinyatakan tidak ada/ditarik. */
    fun clearCachedUpdate(context: Context) {
        // Vonis Latest membuang antrean versi lain juga
        // (issue #2845): permintaan terantre yang sudah tak
        // relevan tak boleh dimulai sesudah sesi berjalan
        // selesai/dibatalkan.
        pendingRequest = null
        val pending = session
        when (latestAction(pending?.phase)) {
            LatestAction.CANCEL_DOWNLOADING -> {
                val target = pending ?: return
                target.supersededByLatest = true
                notifyLatest(target, context)
                dismissDialog(target)
                requestCancel(target)
            }
            LatestAction.CLEAR_SESSION -> {
                val target = pending ?: return
                notifyLatest(target, context)
                clearSession(target)
                deleteUpdatesDir(context)
            }
            LatestAction.CLEAR_CACHE_ONLY -> deleteUpdatesDir(context)
        }
    }

    /** Sampaikan vonis Latest ke layar pemilik sesi (issue
     *  #2993): dialog progres/tawaran di layar depan tak boleh
     *  hilang senyap hanya karena cek yang memvonis Latest
     *  berjalan di layar lain. Pemanggil sendiri menampilkan
     *  vonisnya, jadi toast hanya untuk layar yang berbeda. */
    private fun notifyLatest(target: Session, caller: Context) {
        // Baris status dikoreksi walau activity terikat
        // STOPPED (issue #3062); gerbang STARTED di bawah
        // hanya untuk toast/dialog layar pemilik sesi.
        publishUpdateStatus(caller.getString(R.string.update_latest))
        val bound = liveActivity(target) ?: return
        if (!bound.lifecycle.currentState
                .isAtLeast(Lifecycle.State.STARTED)
        ) {
            return
        }
        statusOf(target)?.invoke(
            bound.getString(R.string.update_latest)
        )
        if (bound !== caller) {
            Toast.makeText(
                bound, R.string.update_latest, Toast.LENGTH_LONG
            ).show()
        }
    }

    private fun deleteUpdatesDir(context: Context) {
        UpdateDownload.tryWithUpdatesDirLock {
            deleteUpdatesDirLocked(context)
        }
    }

    private fun deleteUpdatesDirLocked(context: Context) {
        runCatching {
            File(context.cacheDir, "updates").listFiles()?.forEach {
                runCatching { it.delete() }
            }
        }
    }

    private fun bind(
        target: Session,
        activity: AppCompatActivity,
        onStatus: ((String) -> Unit)?
    ) {
        val previous = target.activityRef?.get()
        target.activityRef = WeakReference(activity)
        // Callback status menunjuk binding activity pemiliknya:
        // activity berganti tanpa callback baru = callback lama
        // gugur, jangan menulis ke binding yang sudah mati.
        if (onStatus != null || previous !== activity) {
            target.onStatus = onStatus
        }
        // Lepas referensi kuat sesi (dialog/view/callback yang
        // menunjuk binding) saat activity pemilik hancur, agar
        // sesi singleton tak menahan activity lama (issue #2692);
        // sesi sendiri tetap hidup untuk ditempel ulang.
        if (target.observedActivity?.get() !== activity) {
            // Observer lama dilepas dari activity sebelumnya
            // (issue #2762): ping-pong Main-Settings mengikat
            // sesi yang sama bergantian, dan tanpa pelepasan
            // observer menumpuk di activity yang sama tiap
            // kembali, masing-masing menangkap activity kuat.
            target.lifecycleObserver?.let { old ->
                target.observedActivity?.get()
                    ?.lifecycle?.removeObserver(old)
            }
            lateinit var observer: LifecycleEventObserver
            observer = LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_DESTROY &&
                    target.activityRef?.get() === activity
                ) {
                    dismissDialog(target)
                    target.onStatus = null
                    target.activityRef = null
                    // Observer ini menangkap activity kuat dan
                    // disimpan kuat di sesi singleton (issue
                    // #2823): tanpa pelepasan di sini activity
                    // hancur + hierarki view-nya tertahan seumur
                    // proses bila tak ada bind/clear berikutnya.
                    if (target.lifecycleObserver === observer) {
                        target.lifecycleObserver = null
                        target.observedActivity = null
                    }
                }
            }
            target.lifecycleObserver = observer
            target.observedActivity = WeakReference(activity)
            activity.lifecycle.addObserver(observer)
        }
    }

    private suspend fun runSession(target: Session, appContext: Context) {
        val info = target.info
        val result = withContext(Dispatchers.IO) {
            // APK terverifikasi dari percobaan sebelumnya (rotasi/
            // proses mati sesudah unduh) dipakai lagi, tak diunduh
            // ulang dari nol (issue #2630).
            UpdateDownload.verifiedCachedFile(appContext, info)
                ?.let { UpdateDownload.Result.Ok(it) }
                ?: withUpdateWakeLock(appContext) {
                    UpdateDownload.download(
                        appContext,
                        info,
                        isCancelled = { target.cancelled.get() },
                        onProgress = { done, total ->
                            target.done = done
                            target.total = total
                            refreshProgress(target)
                        },
                        onConnection = { conn ->
                            target.connection.set(conn)
                        }
                    )
                }
        }
        if (session !== target) return
        dismissDialog(target)
        // Cancel yang ditekan selagi verifikasi cache/berkas
        // selesai tetap dihormati: tawaran pasang tak muncul
        // (issue #2632). Berkas terverifikasi tetap di cache
        // untuk cek berikutnya.
        val effective = if (
            target.cancelled.get() &&
            result !is UpdateDownload.Result.Busy
        ) {
            UpdateDownload.Result.Cancelled
        } else {
            result
        }
        // Antrean permintaan baru (issue #2763) dimulai
        // menggantikan vonis sesi lama: versi yang pengguna
        // minta terakhir yang diunduh/ditawarkan, bukan versi
        // lama yang sudah disusul atau sesi yang dibatalkan.
        val pending = pendingRequest
        if (pending != null) {
            pendingRequest = null
            // Ikat ke activity yang TERAKHIR terikat sesi lama
            // hanya bila ia masih terlihat (issue #2821):
            // bind() diperbarui attachPending tiap onResume,
            // jadi activity ini adalah layar depan terkini —
            // bukan activity asal penekan cek yang bisa sudah
            // STOPPED/hancur. Tanpa layar terlihat antrean
            // tetap dimulai tanpa dialog, bukan dibuang.
            val startedActivity = liveActivity(target)?.takeIf {
                it.lifecycle.currentState
                    .isAtLeast(Lifecycle.State.STARTED)
            }
            val status = if (startedActivity != null) {
                statusOf(target)
            } else {
                null
            }
            clearSession(target)
            when (pendingStartAction(startedActivity != null)) {
                PendingStartAction.START_BOUND -> startSession(
                    pending.info, startedActivity, status,
                    pending.appContext
                )
                PendingStartAction.START_UNBOUND -> startSession(
                    pending.info, null, null, pending.appContext
                )
            }
            return
        }
        when (effective) {
            is UpdateDownload.Result.Ok -> {
                target.phase = SessionPhase.READY
                target.file = effective.file
                App.logEvent("UPDATE downloaded ${info.versionName}")
                val readyText = appContext.getString(
                    R.string.update_ready, info.versionName
                )
                statusOf(target)?.invoke(readyText)
                publishUpdateStatus(readyText)
                present(target)
            }
            UpdateDownload.Result.Cancelled -> {
                val activity = liveActivity(target)
                val status = statusOf(target)
                val superseded = target.supersededByLatest
                clearSession(target)
                if (superseded) {
                    // Vonis Latest sudah disampaikan (issue
                    // #2993); sisa APK cache ikut dibuang dan
                    // toast batal yang bertentangan tak tampil.
                    deleteUpdatesDir(appContext)
                } else {
                    val cancelledText = appContext.getString(
                        R.string.update_cancelled
                    )
                    status?.invoke(cancelledText)
                    publishUpdateStatus(cancelledText)
                    if (activity != null) {
                        Toast.makeText(
                            activity,
                            R.string.update_cancelled,
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                }
            }
            is UpdateDownload.Result.Failed -> {
                target.phase = SessionPhase.FAILED
                target.reason = effective.reason
                App.logEvent("UPDATE download failed: ${effective.reason}")
                val failedText = appContext.getString(
                    R.string.update_download_failed, effective.reason
                )
                statusOf(target)?.invoke(failedText)
                publishUpdateStatus(failedText)
                present(target)
            }
            UpdateDownload.Result.Busy -> {
                val activity = liveActivity(target)
                val status = statusOf(target)
                val superseded = target.supersededByLatest
                clearSession(target)
                if (superseded) {
                    deleteUpdatesDir(appContext)
                } else {
                    val busyText = appContext.getString(
                        R.string.update_already_downloading
                    )
                    status?.invoke(busyText)
                    publishUpdateStatus(busyText)
                    if (activity != null) {
                        Toast.makeText(
                            activity,
                            R.string.update_already_downloading,
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                }
            }
        }
    }

    /** Wake lock parsial selama unduh agar layar mati/Home tak
     *  menyerahkan unduhan ke doze (issue #2630); izin
     *  WAKE_LOCK sudah ada di manifest untuk DownloadService. */
    private fun <T> withUpdateWakeLock(context: Context, block: () -> T): T {
        val lock = runCatching {
            val pm = context.getSystemService(Context.POWER_SERVICE)
                as PowerManager
            pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "httpdm:update")
                .apply {
                    setReferenceCounted(false)
                    acquire(30L * 60L * 1000L)
                }
        }.getOrNull()
        try {
            return block()
        } finally {
            runCatching {
                if (lock?.isHeld == true) lock.release()
            }
        }
    }

    /** Batalkan unduhan seketika (issue #2632): pasang bendera
     *  lalu putus koneksi aktif agar thread yang terblokir di
     *  responseCode/read bangun sekarang, bukan sesudah
     *  timeout 20-30 detik. */
    private fun requestCancel(target: Session) {
        // Batal eksplisit juga membuang antrean versi lain
        // (issue #2763): pengguna menyatakan berhenti sekarang.
        // Antrean yang dibuat SESUDAH batal (cek ulang saat
        // winding-down) tidak kena, karena requestCancel tak
        // dipanggil lagi untuknya.
        pendingRequest = null
        target.cancelled.set(true)
        runCatching { target.connection.get()?.disconnect() }
    }

    private fun liveActivity(target: Session): AppCompatActivity? =
        target.activityRef?.get()?.takeIf {
            !it.isFinishing && !it.isDestroyed
        }

    private fun statusOf(target: Session): ((String) -> Unit)? =
        target.onStatus

    /** Tampilkan hasil sesi bila activity pemiliknya masih
     *  hidup dan terlihat; selain itu sesi menunggu
     *  [attachPending] dari onResume berikutnya. */
    private fun present(target: Session) {
        val activity = liveActivity(target) ?: return
        if (!activity.lifecycle.currentState
                .isAtLeast(Lifecycle.State.STARTED)
        ) {
            // Tak terlihat: dialog lama dilepas sekarang, bukan
            // menunggu tempel-ulang berikutnya (issue #2692).
            dismissDialog(target)
            return
        }
        attach(target, activity)
    }

    private fun installedVersionCode(
        activity: AppCompatActivity
    ): Long = runCatching {
        activity.packageManager
            .packageInfoCompat(activity.packageName)
            .versionCodeCompat()
    }.getOrDefault(0L)

    private fun attach(target: Session, activity: AppCompatActivity) {
        // Dialog hanya lahir di activity STARTED (issue #2992),
        // sejajar gerbang startSession/present: menempel ke
        // activity STOPPED melepas dialog layar depan lalu
        // melahirkan dialog tak terlihat di back stack. Sesi
        // dibiarkan utuh untuk attachPending berikutnya.
        if (!activity.lifecycle.currentState
                .isAtLeast(Lifecycle.State.STARTED)
        ) {
            return
        }
        // Slot dialog layar ini sedang diisi dialog Settings
        // (issue #2995): tunda presentasi, jangan menumpuk.
        // Sesi tetap utuh; dismiss dialog Settings memanggil
        // attachPending lagi. Dialog sesi yang sudah tampil di
        // activity ini tak kena gerbang ini.
        if (isExternalDialogShowing(activity) &&
            !(target.dialog?.isShowing == true &&
                target.dialogActivity?.get() === activity)
        ) {
            return
        }
        // Vonis dinilai DULU sebelum gerbang dialog-tampil
        // (issue #2884): dialog tawaran yang masih tampil
        // sesudah kembali dari installer tak boleh menutupi
        // vonis bersih-bersih versi yang sudah terpasang.
        val showingOnSameActivity =
            target.dialog?.isShowing == true &&
                target.dialogActivity?.get() === activity
        val installed = if (target.phase == SessionPhase.READY) {
            installedVersionCode(activity)
        } else {
            0L
        }
        val action = resolveAttachAction(
            target.phase,
            target.cancelled.get(),
            target.file?.isFile == true,
            installed,
            target.info.versionCode,
            showingOnSameActivity
        )
        if (action == AttachAction.IGNORE) {
            // Dialog di activity lain tetap dilepas; dialog di
            // activity ini dipertahankan apa adanya.
            if (!showingOnSameActivity) dismissDialog(target)
            return
        }
        dismissDialog(target)
        when (action) {
            AttachAction.SHOW_PROGRESS -> showProgress(target, activity)
            AttachAction.SHOW_OFFER -> offerInstall(target, activity)
            AttachAction.SHOW_FAILURE -> showFailure(target, activity)
            AttachAction.CLEAR_AND_IGNORE -> {
                // Sudah terpasang memang senyap; berkas cache
                // hilang sebelum terpasang diberi tahu (issue
                // #2998) agar pengguna tahu harus cek lagi,
                // bukan tawaran lenyap tanpa penjelasan.
                val fileMissing = readyClearReason(
                    target.phase,
                    target.file?.isFile == true,
                    installed,
                    target.info.versionCode
                ) == ReadyClearReason.FILE_MISSING
                val status = statusOf(target)
                clearSession(target)
                deleteUpdatesDir(activity)
                // Baris status ikut vonis bersih-bersih
                // (issue #3062): berkas hilang disebut, sudah
                // terpasang dikoreksi jadi latest, bukan
                // tertinggal "ready"/"available".
                publishUpdateStatus(
                    activity.getString(
                        if (fileMissing) {
                            R.string.update_cache_missing
                        } else {
                            R.string.update_latest
                        }
                    )
                )
                if (fileMissing) {
                    status?.invoke(
                        activity.getString(
                            R.string.update_cache_missing
                        )
                    )
                    Toast.makeText(
                        activity,
                        R.string.update_cache_missing,
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
            AttachAction.IGNORE -> Unit
        }
    }

    private fun showProgress(target: Session, activity: AppCompatActivity) {
        val info = target.info
        val pad = (24 * activity.resources.displayMetrics.density).toInt()
        // View kustom dialog dibuat dari overlay dialog, bukan
        // konteks activity (issue #2761): tint ProgressBar
        // membaca colorAccent konteks pembuatnya, jadi dari
        // activity ia oranye fokus D-pad, bukan biru primer
        // overlay seperti tombol dialognya. Pola sheet Add
        // Download.
        val dialogContext = ContextThemeWrapper(
            activity, R.style.Theme_HttpDownloadManager_AlertDialog
        )
        val bar = ProgressBar(
            dialogContext, null,
            android.R.attr.progressBarStyleHorizontal
        ).apply {
            max = 100
            isIndeterminate = target.total <= 0L
            progress = UpdateDownload.percentOf(target.done, target.total)
        }
        val label = TextView(dialogContext).apply {
            text = progressText(activity, target)
        }
        val box = LinearLayout(dialogContext).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, 0)
            addView(label)
            addView(bar)
        }
        val dialog = runCatching {
            AlertDialog.Builder(activity)
                .setTitle(R.string.update_title)
                .setView(box)
                .setCancelable(false)
                .setNegativeButton(R.string.cancel) { _, _ ->
                    requestCancel(target)
                }
                .show()
        }.getOrNull() ?: return
        target.dialog = dialog
        target.dialogActivity = WeakReference(activity)
        target.progressBar = bar
        target.progressLabel = label
        dialog.setOnDismissListener {
            forgetDialog(target, dialog)
            notifyDialogDismissed(activity)
        }
    }

    private fun progressText(
        activity: AppCompatActivity,
        target: Session
    ): String {
        val info = target.info
        return if (target.done <= 0L) {
            activity.getString(R.string.update_downloading, info.versionName)
        } else if (target.total <= 0L) {
            // Total belum diketahui: jangan tampilkan denominator
            // palsu "of 0 B" (issue #2633).
            activity.getString(
                R.string.update_download_progress_unknown,
                info.versionName,
                Formats.bytes(target.done)
            )
        } else {
            activity.getString(
                R.string.update_download_progress,
                info.versionName,
                Formats.bytes(target.done),
                Formats.bytes(target.total),
                UpdateDownload.percentOf(target.done, target.total)
            )
        }
    }

    private fun refreshProgress(target: Session) {
        val nowMs = System.nanoTime() / 1_000_000L
        val trailingDelay = progressTrailingDelayMs(
            nowMs, target.lastProgressUiMs, target.done, target.total
        )
        if (trailingDelay != null) {
            // Tertahan throttle: jadwalkan trailing edge agar
            // nilai terakhir tetap tampil walau aliran macet
            // sesudah potongan ini (issue #2888). Satu job saja;
            // ia membaca done/total terkini saat menyala.
            if (target.progressTrailingJob?.isActive != true) {
                target.progressTrailingJob = scope.launch {
                    delay(trailingDelay)
                    target.progressTrailingJob = null
                    refreshProgress(target)
                }
            }
            return
        }
        target.progressTrailingJob?.cancel()
        target.progressTrailingJob = null
        target.lastProgressUiMs = nowMs
        val activity = target.dialogActivity?.get() ?: return
        activity.runOnUiThread {
            if (activity.isFinishing || activity.isDestroyed) {
                return@runOnUiThread
            }
            if (target.dialogActivity?.get() !== activity) {
                return@runOnUiThread
            }
            val bar = target.progressBar ?: return@runOnUiThread
            val label = target.progressLabel ?: return@runOnUiThread
            bar.isIndeterminate = target.total <= 0L
            if (target.total > 0L) {
                bar.progress =
                    UpdateDownload.percentOf(target.done, target.total)
            }
            label.text = progressText(activity, target)
        }
    }

    /** Dialog pasang: tombol Install tetap hidup bila izin
     *  install unknown apps belum diberikan — pengguna diarahkan
     *  ke halaman sistem lalu bisa menekan Install lagi tanpa
     *  mengunduh ulang. Sesi tetap READY sesudah installer
     *  ditembakkan: kembali tanpa memasang = tawaran muncul
     *  lagi lewat onResume, sudah terpasang = sesi dibersihkan
     *  oleh [attachAction]. */
    private fun offerInstall(target: Session, activity: AppCompatActivity) {
        val info = target.info
        val file = target.file
        if (file == null) {
            clearSession(target)
            return
        }
        val dialog = runCatching {
            AlertDialog.Builder(activity)
                .setTitle(R.string.update_title)
                .setMessage(
                    activity.getString(
                        R.string.update_ready, info.versionName
                    )
                )
                .setCancelable(false)
                .setNegativeButton(R.string.update_later) { _, _ ->
                    // Later = APK terverifikasi dibuang, tak
                    // menetap di cache selamanya (issue #2631).
                    clearSession(target)
                    deleteUpdatesDir(activity)
                }
                .setPositiveButton(R.string.update_install, null)
                .show()
        }.getOrNull() ?: return
        target.dialog = dialog
        target.dialogActivity = WeakReference(activity)
        dialog.setOnDismissListener {
            forgetDialog(target, dialog)
            notifyDialogDismissed(activity)
        }
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            if (Permissions.needsInstallPermission(activity)) {
                val launched = Permissions.requestInstallPermission(activity)
                Toast.makeText(
                    activity,
                    if (launched) R.string.apk_unknown_sources
                    else R.string.settings_open_system_failed,
                    Toast.LENGTH_LONG
                ).show()
                return@setOnClickListener
            }
            dismissDialog(target)
            if (!installApk(activity, file)) {
                // Installer tak terjangkau: tawaran kembali tampil
                // agar pengguna tak terjebak tanpa jalan (issue
                // #2629), bukan dibuang diam-diam.
                attach(target, activity)
            }
        }
    }

    private fun showFailure(target: Session, activity: AppCompatActivity) {
        val info = target.info
        val builder = AlertDialog.Builder(activity)
            .setTitle(R.string.update_title)
            .setMessage(
                activity.getString(
                    R.string.update_download_failed, target.reason
                )
            )
            .setCancelable(false)
            .setNegativeButton(R.string.ok) { _, _ ->
                clearSession(target)
            }
        // Cadangan jujur: halaman rilis resmi tetap ditawarkan
        // bila URL-nya lolos validasi (issue #1685).
        if (info.pageUrl.isNotBlank()) {
            builder.setPositiveButton(R.string.update_open_release) { _, _ ->
                clearSession(target)
                runCatching {
                    activity.startActivity(
                        Intent(Intent.ACTION_VIEW, info.pageUrl.toUri())
                    )
                }
            }
        }
        val dialog = runCatching { builder.show() }.getOrNull() ?: return
        target.dialog = dialog
        target.dialogActivity = WeakReference(activity)
        dialog.setOnDismissListener {
            forgetDialog(target, dialog)
            notifyDialogDismissed(activity)
        }
    }

    private fun forgetDialog(target: Session, dialog: AlertDialog) {
        if (target.dialog === dialog) {
            target.dialog = null
            target.dialogActivity = null
            target.progressBar = null
            target.progressLabel = null
        }
    }

    private fun dismissDialog(target: Session) {
        val dialog = target.dialog ?: return
        forgetDialog(target, dialog)
        runCatching { dialog.dismiss() }
    }

    private fun clearSession(target: Session) {
        if (session === target) session = null
        target.progressTrailingJob?.cancel()
        target.progressTrailingJob = null
        dismissDialog(target)
        target.onStatus = null
        target.activityRef = null
        // Observer sesi yang dibuang ikut dilepas (issue
        // #2762), bukan menunggu activity hancur sambil
        // menangkap sesi mati.
        target.lifecycleObserver?.let { observer ->
            target.observedActivity?.get()
                ?.lifecycle?.removeObserver(observer)
        }
        target.lifecycleObserver = null
        target.observedActivity = null
    }

    /** Buat APK di cache privat terbaca installer sistem
     *  (uid lain) di Android 6 (issue #2629): berkas update
     *  tinggal di cacheDir privat, bukan folder unduhan publik
     *  seperti openApk, jadi file:// tanpa chmod tak bisa
     *  dibuka installer. Folder induk dibuat bisa dilintasi
     *  (execute saja, tak bisa didaftar). APK rilis resmi yang
     *  sudah terverifikasi memang publik, jadi world-readable
     *  sesaat sampai dibersihkan tak membocorkan apa pun. */
    internal fun makeInstallerReadable(file: File): Boolean {
        val dirOk = file.parentFile?.let {
            runCatching { it.setExecutable(true, false) }.getOrDefault(false)
        } ?: true
        val fileOk = runCatching {
            file.setReadable(true, false)
        }.getOrDefault(false)
        return dirOk && fileOk
    }

    /** Tembak installer sistem untuk APK update terverifikasi.
     *  Android 6 memakai file:// sesudah chmod terbaca
     *  (issue #2629; installer lama tak andal dengan
     *  content://), Android 7+ FileProvider. Bila chmod gagal,
     *  FileProvider jadi cadangan juga di Android 6 karena
     *  file_paths.xml sudah mencakup cache-path updates.
     *  True bila installer berhasil diluncurkan. */
    private fun installApk(activity: AppCompatActivity, file: File): Boolean {
        val uri: Uri = if (
            Build.VERSION.SDK_INT < 24 && makeInstallerReadable(file)
        ) {
            Uri.fromFile(file)
        } else {
            runCatching {
                FileProvider.getUriForFile(
                    activity,
                    "${activity.packageName}.fileprovider",
                    file
                )
            }.getOrElse {
                Toast.makeText(
                    activity,
                    R.string.no_app_to_open,
                    Toast.LENGTH_SHORT
                ).show()
                return false
            }
        }
        val intents = listOf(
            Intent(Intent.ACTION_VIEW)
                .setDataAndType(uri, "application/vnd.android.package-archive"),
            Intent(Intent.ACTION_INSTALL_PACKAGE, uri)
        )
        for (intent in intents) {
            intent.addFlags(
                Intent.FLAG_GRANT_READ_URI_PERMISSION or
                    Intent.FLAG_ACTIVITY_NEW_TASK
            )
            if (runCatching { activity.startActivity(intent) }.isSuccess) {
                return true
            }
        }
        Toast.makeText(
            activity,
            R.string.no_app_to_open,
            Toast.LENGTH_SHORT
        ).show()
        return false
    }
}
