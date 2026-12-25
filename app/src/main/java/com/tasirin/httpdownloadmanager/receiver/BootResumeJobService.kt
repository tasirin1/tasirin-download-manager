package com.tasirin.httpdownloadmanager.receiver

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import com.tasirin.httpdownloadmanager.App
import com.tasirin.httpdownloadmanager.download.DownloadService
import com.tasirin.httpdownloadmanager.util.StoragePrefs

/** Jembatan boot -> DownloadService untuk targetSdk 36.
 *
 *  Sejak Android 15, aplikasi bertarget API 35+ TIDAK boleh men-start FGS
 *  tipe `dataSync` langsung dari receiver BOOT_COMPLETED. Solusi: receiver hanya menjadwalkan
 *  JobScheduler (tersedia sejak API 21; minSdk aplikasi 23); eksekusi job berhak
 *  men-start foreground service (pola yang sama dipakai WorkManager).
 */
class BootResumeJobService : JobService() {

    override fun onStartJob(params: JobParameters?): Boolean {
        val context = applicationContext
        val downloadAutostart = StoragePrefs.isAutoStartEnabled(context)
        val serverAutostart = StoragePrefs.isServerAutoStartEnabled(context) &&
            StoragePrefs.isServerStartAllowed(context)
        if (!downloadAutostart && !serverAutostart) {
            resetAttempts(context)
            jobFinished(params, false)
            return false
        }
        App.logEvent("BOOT/JOB: autostart download=$downloadAutostart, server=$serverAutostart")
        val started = runCatching {
            // Tandai asal boot (issue #1208): onCreate service memakai
            // penanda ini agar start server-nya menghormati autostart
            // server walau job ini hanya diizinkan autostart unduhan.
            DownloadService.nextStartFromBoot = true
            val intent = Intent(context, DownloadService::class.java)
            if (Build.VERSION.SDK_INT >= 26) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }
        if (started.isFailure) {
            // Penanda boot tak boleh basi (issue #1239): start gagal
            // berarti tak ada onCreate yang mengonsumsinya; tanpa
            // reset ini start dingin non-boot berikutnya dinilai
            // sebagai start boot oleh gerbang server.
            DownloadService.nextStartFromBoot = false
            // Kegagalan start wajib berjejak (issue #592): log autostart
            // di atas ditulis SEBELUM percobaan, jadi tanpa baris ini
            // log justru menyiratkan autostart berjalan padahal start
            // ditolak sistem dan autostart mati total.
            App.logEvent("BOOT/JOB: autostart FAILED: ${started.exceptionOrNull()?.message ?: "unknown error"}")
        }
        // Start gagal sesaat tak boleh mematikan autostart sampai
        // reboot berikutnya (issue #1264): minta sistem menjadwalkan
        // ulang dengan backoff-nya; sukses/pref-mati tetap selesai.
        // Tetapi penolakan permanen (kuota FGS habis, batasan OEM)
        // tak boleh bangun berkala selamanya (issue #2549):
        // percobaan gagal dihitung persisten per boot dan job
        // menyerah sesudah plafon, dengan jejak log.
        if (started.isSuccess) {
            resetAttempts(context)
            jobFinished(params, false)
        } else {
            val attempts = recordFailedAttempt(context)
            if (bootResumeShouldReschedule(attempts)) {
                jobFinished(params, true)
            } else {
                App.logEvent(
                    "BOOT/JOB: autostart giving up after $attempts failed attempts"
                )
                jobFinished(params, false)
            }
        }
        return false
    }

    // Job dihentikan sistem sebelum jobFinished (issue #2479):
    // minta dijadwalkan ulang, jangan autostart hilang senyap.
    // Penghentian ikut menagih plafon percobaan persisten yang sama
    // dengan kegagalan start (issue #2565): onStopJob yang selalu
    // true tanpa menagih membuat penghentian berulang oleh sistem
    // (kuota/OEM) membangkitkan job berkala selamanya, persis yang
    // ingin dicegah plafon issue #2549.
    override fun onStopJob(params: JobParameters?): Boolean {
        val attempts = recordFailedAttempt(applicationContext)
        val reschedule = bootResumeShouldReschedule(attempts)
        if (!reschedule) {
            App.logEvent(
                "BOOT/JOB: autostart giving up after $attempts failed attempts"
            )
        }
        return reschedule
    }

    companion object {
        private const val JOB_ID = 1001
        private const val ATTEMPT_PREFS = "boot_resume_job"
        private const val KEY_FAILED_ATTEMPTS = "failed_attempts"

        /** Penghitung percobaan gagal persisten: job bisa berjalan
         *  di proses segar tiap bangun, jadi hitungan in-memory
         *  tak cukup (issue #2549). */
        private fun recordFailedAttempt(context: Context): Int {
            val prefs = context.getSharedPreferences(ATTEMPT_PREFS, Context.MODE_PRIVATE)
            val next = (try {
                prefs.getInt(KEY_FAILED_ATTEMPTS, 0)
            } catch (_: ClassCastException) {
                0
            }) + 1
            val committed = prefs.edit().putInt(KEY_FAILED_ATTEMPTS, next).commit()
            if (!committed) {
                // Commit gagal (disk penuh) berarti hitungan tak
                // persisten dan proses segar berikutnya mulai dari
                // nilai lama: plafon tak pernah tercapai (issue
                // #2565). Nilai tercatat dipaksa ke plafon agar
                // pemanggil menyerah (fail-closed) dengan jejak log,
                // bukan bangun berkala selamanya.
                App.logEvent(
                    "BOOT/JOB: attempt counter commit FAILED, giving up"
                )
            }
            return bootResumeRecordedAttempt(next, committed)
        }

        private fun resetAttempts(context: Context) {
            val committed = context
                .getSharedPreferences(ATTEMPT_PREFS, Context.MODE_PRIVATE)
                .edit().remove(KEY_FAILED_ATTEMPTS).commit()
            if (!committed) {
                // Reset yang gagal meninggalkan hitungan lama:
                // anggaran boot berikut bisa menyerah lebih awal
                // dari plafon. Tak ada pemulihan lokal yang aman
                // (menulis ulang sama-sama commit), jadi wajib
                // berjejak agar tak senyap (issue #2565).
                App.logEvent("BOOT/JOB: attempt counter reset FAILED")
            }
        }

        fun schedule(context: Context) {
            // Seluruh penjadwalan terisolasi (issue #2914):
            // cast dan schedule() yang melempar dulu keluar
            // dari onReceive dan bisa meng-crash proses tepat
            // saat boot; kegagalan sistem kini hanya
            // menggagalkan autostart dengan jejak log.
            runCatching {
                // Boot baru = anggaran percobaan baru (issue #2549).
                resetAttempts(context)
                val scheduler = context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as? android.app.job.JobScheduler
                    ?: throw IllegalStateException("JobScheduler unavailable")
                val builder = JobInfo.Builder(
                    JOB_ID,
                    ComponentName(context, BootResumeJobService::class.java)
                )
                    .setPersisted(true) // bertahan lintas reboot
                    .setMinimumLatency(15_000L) // biarkan sistem settle setelah boot
                    .setOverrideDeadline(30_000L)
                    // Backoff eksplisit untuk reschedule kegagalan
                    // (issue #2549), bukan bawaan sistem yang tak jelas.
                    .setBackoffCriteria(30_000L, JobInfo.BACKOFF_POLICY_EXPONENTIAL)
                val result = scheduler.schedule(builder.build())
                if (result <= 0) {
                    android.util.Log.w("BootResume", "JobScheduler.schedule failed (result=$result)")
                    // Ikut tercatat di log peristiwa aplikasi (issue #1137):
                    // kegagalan start di onStartJob sudah berjejak sejak
                    // #592, tetapi kegagalan schedule membuat autostart mati
                    // total tanpa satu pun jejak yang bisa dilihat pengguna.
                    App.logEvent("BOOT/JOB: schedule FAILED (result=$result)")
                }
            }.onFailure {
                android.util.Log.w(
                    "BootResume",
                    "JobScheduler.schedule threw ${it.javaClass.simpleName}"
                )
                App.logEvent(
                    "BOOT/JOB: schedule FAILED (${it.javaClass.simpleName})"
                )
            }
        }
    }
}

/** Plafon percobaan start FGS autostart boot per boot (issue
 *  #2549): kegagalan sesaat tetap dijadwal ulang, penolakan
 *  permanen menyerah sesudah plafon ini. Murni; ekspektasi
 *  dibuktikan port Python 1:1. */
internal const val BOOT_RESUME_MAX_ATTEMPTS = 5

internal fun bootResumeShouldReschedule(failedAttempts: Int): Boolean =
    failedAttempts < BOOT_RESUME_MAX_ATTEMPTS

/** Nilai percobaan tercatat sesudah commit penghitung persisten
 *  (issue #2565): commit gagal memaksa nilai ke plafon agar
 *  pemanggil menyerah, karena hitungan yang tak persisten tak
 *  akan pernah mencapai plafon di proses segar berikutnya.
 *  Murni; ekspektasi dibuktikan port Python 1:1. */
internal fun bootResumeRecordedAttempt(nextAttempt: Int, committed: Boolean): Int =
    if (committed) nextAttempt else BOOT_RESUME_MAX_ATTEMPTS
