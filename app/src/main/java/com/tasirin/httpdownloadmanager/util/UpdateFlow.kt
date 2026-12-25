package com.tasirin.httpdownloadmanager.util

import android.app.AlertDialog
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import androidx.core.net.toUri
import androidx.lifecycle.lifecycleScope
import com.tasirin.httpdownloadmanager.App
import com.tasirin.httpdownloadmanager.R
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.Dispatchers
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
 */
object UpdateFlow {

    /** Penjaga satu alur unduh update aktif (issue #2628):
     *  dilepas hanya sesudah hasil ditangani, bukan saat
     *  coroutine diluncurkan. */
    private val flowBusy = AtomicBoolean(false)

    /**
     * Mulai unduh [info] sekarang. [onStatus] menerima teks
     * status Inggris untuk baris status pemanggil (Settings).
     */
    fun downloadAndOfferInstall(
        activity: AppCompatActivity,
        info: UpdateInfo,
        onStatus: (String) -> Unit = {}
    ) {
        if (activity.isFinishing || activity.isDestroyed) return
        if (!flowBusy.compareAndSet(false, true)) {
            onStatus(activity.getString(R.string.update_already_downloading))
            Toast.makeText(
                activity,
                R.string.update_already_downloading,
                Toast.LENGTH_SHORT
            ).show()
            return
        }
        val cancelled = AtomicBoolean(false)
        val pad = (24 * activity.resources.displayMetrics.density).toInt()
        val bar = ProgressBar(
            activity, null, android.R.attr.progressBarStyleHorizontal
        ).apply {
            max = 100
            isIndeterminate = info.apkSize <= 0L
        }
        val label = TextView(activity).apply {
            text = activity.getString(
                R.string.update_downloading, info.versionName
            )
        }
        val box = LinearLayout(activity).apply {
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
                    cancelled.set(true)
                }
                .show()
        }.getOrElse {
            flowBusy.set(false)
            return
        }
        onStatus(
            activity.getString(R.string.update_downloading, info.versionName)
        )
        activity.lifecycleScope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    UpdateDownload.download(
                        activity.applicationContext,
                        info,
                        isCancelled = { cancelled.get() },
                        onProgress = { done, total ->
                            activity.runOnUiThread {
                                if (activity.isFinishing || activity.isDestroyed) {
                                    return@runOnUiThread
                                }
                                val pct = UpdateDownload.percentOf(done, total)
                                if (total > 0L) bar.progress = pct
                                label.text = activity.getString(
                                    R.string.update_download_progress,
                                    info.versionName,
                                    Formats.bytes(done),
                                    Formats.bytes(total),
                                    pct
                                )
                            }
                        }
                    )
                }
                runCatching { dialog.dismiss() }
                if (activity.isFinishing || activity.isDestroyed) return@launch
                when (result) {
                    is UpdateDownload.Result.Ok -> {
                        App.logEvent("UPDATE downloaded ${info.versionName}")
                        onStatus(
                            activity.getString(
                                R.string.update_ready, info.versionName
                            )
                        )
                        offerInstall(activity, info, result.file)
                    }
                    UpdateDownload.Result.Cancelled -> {
                        onStatus(activity.getString(R.string.update_cancelled))
                        Toast.makeText(
                            activity,
                            R.string.update_cancelled,
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                    is UpdateDownload.Result.Failed -> {
                        App.logEvent("UPDATE download failed: ${result.reason}")
                        onStatus(
                            activity.getString(
                                R.string.update_download_failed, result.reason
                            )
                        )
                        showFailure(activity, info, result.reason)
                    }
                    UpdateDownload.Result.Busy -> {
                        onStatus(
                            activity.getString(
                                R.string.update_already_downloading
                            )
                        )
                        Toast.makeText(
                            activity,
                            R.string.update_already_downloading,
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                }
            } finally {
                flowBusy.set(false)
            }
        }
    }

    /** Dialog pasang: tombol Install tetap hidup bila izin
     *  install unknown apps belum diberikan — pengguna diarahkan
     *  ke halaman sistem lalu bisa menekan Install lagi tanpa
     *  mengunduh ulang. */
    private fun offerInstall(
        activity: AppCompatActivity,
        info: UpdateInfo,
        file: File
    ) {
        val dialog = AlertDialog.Builder(activity)
            .setTitle(R.string.update_title)
            .setMessage(
                activity.getString(
                    R.string.update_ready, info.versionName
                )
            )
            .setNegativeButton(R.string.update_later, null)
            .setPositiveButton(R.string.update_install, null)
            .show()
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
            dialog.dismiss()
            installApk(activity, file)
        }
    }

    private fun showFailure(
        activity: AppCompatActivity,
        info: UpdateInfo,
        reason: String
    ) {
        val dialog = AlertDialog.Builder(activity)
            .setTitle(R.string.update_title)
            .setMessage(
                activity.getString(
                    R.string.update_download_failed, reason
                )
            )
            .setNegativeButton(R.string.ok, null)
        // Cadangan jujur: halaman rilis resmi tetap ditawarkan
        // bila URL-nya lolos validasi (issue #1685).
        if (info.pageUrl.isNotBlank()) {
            dialog.setPositiveButton(R.string.update_open_release) { _, _ ->
                runCatching {
                    activity.startActivity(
                        Intent(Intent.ACTION_VIEW, info.pageUrl.toUri())
                    )
                }
            }
        }
        dialog.show()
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
     *  file_paths.xml sudah mencakup cache-path updates. */
    private fun installApk(activity: AppCompatActivity, file: File) {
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
                return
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
                return
            }
        }
        Toast.makeText(
            activity,
            R.string.no_app_to_open,
            Toast.LENGTH_SHORT
        ).show()
    }
}
