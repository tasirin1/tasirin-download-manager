package com.tasirin.httpdownloadmanager.util

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.content.Intent
import android.os.Build
import android.os.Environment
import android.provider.Settings
import androidx.core.content.ContextCompat
import androidx.core.net.toUri

/** Daftar izin runtime yang perlu diminta (duplikat lama ada di MainActivity
 *  dan SettingsActivity). Android 6-12 tidak memakai notifikasi runtime,
 *  Android 6-9 tidak butuh WRITE_EXTERNAL_STORAGE diminta di runtime.
 *  Android 10+ (API 29+) memakai scoped storage / All-files-access:
 *  WRITE tak ada di manifest (maxSdkVersion 28) sehingga memintanya
 *  hanya dialog sampah — dibatasi ke API 23..28. Izin BACA media tetap
 *  diminta sebagai fallback granular (issue #1690): tanpa All-files-access
 *  pun galeri bisa menampilkan video aplikasi lain bila izin media
 *  diberikan — API 33+ READ_MEDIA_VIDEO, API 29-32 READ_EXTERNAL_STORAGE. */
object Permissions {

    /** Izin baca media yang berlaku di [sdk], atau null bila tak ada
     *  (issue #1690). API 33+ memakai izin granular READ_MEDIA_VIDEO;
     *  API 29-32 masih READ_EXTERNAL_STORAGE (maxSdkVersion manifest
     *  32); di bawah 29 galeri tak butuh izin baca terpisah di sini.
     *  Murni agar bisa di-unit-test. */
    internal fun mediaReadPermissionForSdk(sdk: Int): String? = when {
        sdk >= 33 -> Manifest.permission.READ_MEDIA_VIDEO
        sdk in 29..32 -> Manifest.permission.READ_EXTERNAL_STORAGE
        else -> null
    }

    /** Penolakan permanen izin WRITE API 23-28 (issue #2994):
     *  dinilai dari callback hasil permintaan — izin baru saja
     *  diminta, jadi rationale false di sana berarti Android
     *  tak akan menampilkan dialog lagi ("don't ask again" /
     *  ditolak berulang), bukan belum-pernah-diminta. Satu-
     *  satunya jalan keluar adalah halaman pengaturan aplikasi.
     *  Murni agar bisa di-unit-test. */
    internal fun writePermissionPermanentlyDenied(
        sdk: Int,
        granted: Boolean,
        shouldShowRationale: Boolean
    ): Boolean = sdk in 23..28 && !granted && !shouldShowRationale

    fun missingRuntime(context: Context): Array<String> {
        val needed = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            needed.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        // Izin baca media granular (issue #1690): fallback bila pengguna
        // menolak All-files-access — tanpa ini galeri di Android 13+
        // hanya menampilkan video buatan aplikasi sendiri, tanpa
        // penawaran izin apa pun.
        mediaReadPermissionForSdk(Build.VERSION.SDK_INT)?.let { permission ->
            if (ContextCompat.checkSelfPermission(context, permission) !=
                PackageManager.PERMISSION_GRANTED
            ) {
                needed.add(permission)
            }
        }
        if (Build.VERSION.SDK_INT in 23..28 &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.WRITE_EXTERNAL_STORAGE) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            needed.add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        }
        return needed.toTypedArray()
    }

    /** Apakah "All files access" (Android 11+) belum diaktifkan. */
    fun needsAllFilesAccess(context: Context): Boolean =
        Build.VERSION.SDK_INT >= 30 && !Environment.isExternalStorageManager()

    /** Apakah akses penuh berlaku untuk [sdk] ini (issue #1886):
     *  API 30+ = izin sistem MANAGE_EXTERNAL_STORAGE; API <30 (tanpa
     *  izin itu) = pref `fs_full_access`. `!needsAllFilesAccess()`
     *  saja SALAH di API <30 karena selalu true — pref wajib dibaca
     *  di sana. `needsAccess` diteruskan sudah dihitung pemanggil
     *  (aman di semua API karena short-circuit di dalamnya); jangan
     *  panggil `Environment.isExternalStorageManager()` di sini
     *  karena metodenya baru ada di API 30. Murni agar bisa
     *  di-unit-test. */
    internal fun hasFullAccessForSdk(
        sdk: Int,
        needsAccess: Boolean,
        fsFullAccessPref: Boolean,
        writeStorageGranted: Boolean
    ): Boolean = when {
        sdk >= 30 -> !needsAccess
        // API 29: WRITE_EXTERNAL_STORAGE dibatasi manifest ke
        // maxSdkVersion 28 sehingga tak pernah granted di sini;
        // mensyaratkannya membuat akses penuh tak terjangkau
        // selamanya (issue #2940). Scoped storage API 29 dinilai
        // dari pref saklar pengguna saja, aturan tersendiri yang
        // disengaja.
        sdk == 29 -> fsFullAccessPref
        // API 23-28 juga wajib izin WRITE yang benar-benar
        // berlaku (issue #2915): pref menyala sesudah izin
        // dicabut dari Settings sistem dulu tetap mengklaim
        // akses penuh dan menyajikan root yang gagal diakses.
        else -> fsFullAccessPref && writeStorageGranted
    }

    /** Apakah pref `fs_full_access` hanya cermin izin sistem di
     *  [sdk] ini sehingga rekonsiliasi render boleh menulisnya
     *  mengikuti nilai live (issue #2940): hanya API 30+, di sana
     *  akses yang berlaku adalah MANAGE_EXTERNAL_STORAGE. Di
     *  API <30 pref adalah saklar pengguna itu sendiri; menulis
     *  hasil `pref && izin WRITE` kembali ke pref menghapus
     *  pilihan pengguna permanen saat izin WRITE dicabut
     *  sementara. Murni agar bisa di-unit-test. */
    internal fun fullAccessPrefMirrorsSystemForSdk(sdk: Int): Boolean =
        sdk >= 30

    /** Nilai saklar full-access yang ditampilkan di [sdk] ini
     *  (issue #2940): API 30+ mengikuti izin sistem live (pref
     *  basi tak boleh berbohong, issue #1929); API <30 mengikuti
     *  pref, pilihan pengguna itu sendiri — akses efektifnya
     *  tetap dinilai [hasFullAccessForSdk] (API 23-28 tanpa izin
     *  WRITE akses efektif mati walau saklar tampil menyala,
     *  dan ketukan menyalakan meminta izin WRITE). Murni agar
     *  bisa di-unit-test. */
    internal fun fullAccessSwitchShownForSdk(
        sdk: Int,
        needsAccess: Boolean,
        fsFullAccessPref: Boolean
    ): Boolean =
        if (sdk >= 30) !needsAccess else fsFullAccessPref

    /** Apakah tombol izin storage Settings ditampilkan di [sdk]
     *  ini (issue #2940): API 30+ saat All-files-access belum
     *  ada; API 23-28 saat izin WRITE belum granted; API 29 tak
     *  ada izin storage yang bisa diminta (WRITE maxSdkVersion
     *  28, All-files-access baru API 30) sehingga tombolnya
     *  dulu tampil permanen tanpa jalan keluar. Murni agar
     *  bisa di-unit-test. */
    internal fun storagePermissionButtonVisibleForSdk(
        sdk: Int,
        needsAccess: Boolean,
        writeStorageGranted: Boolean
    ): Boolean = when {
        sdk >= 30 -> needsAccess
        sdk == 29 -> false
        else -> !writeStorageGranted
    }

    /** Apakah mematikan saklar full-access di [sdk] ini cukup dengan
     *  menulis pref (issue #1929): hanya API <30, karena di sana pref
     *  `fs_full_access`-lah akses yang berlaku; API 30+ memakai izin
     *  sistem MANAGE_EXTERNAL_STORAGE yang tak bisa dicabut secara
     *  programatik — mematikan pref saja membiarkan server tetap
     *  menyajikan /storage/emulated/0. Murni agar bisa di-unit-test. */
    internal fun fullAccessOffByPrefForSdk(sdk: Int): Boolean = sdk < 30

    /** Akses penuh yang BERLAKU saat ini (issue #1887): pembungkus
     *  [hasFullAccessForSdk] dengan nilai live dari perangkat — API 30+
     *  = izin sistem MANAGE_EXTERNAL_STORAGE, API <30 = pref
     *  `fs_full_access`. Vonis serve (root FS, jalur media) WAJIB lewat
     *  sini, bukan pref mentah `isFsFullAccessEnabled`: saklar OFF di
     *  API 30+ tidak mencabut izin sistem, dan pencabutan izin sistem
     *  tidak mematikan pref — pref mentah bisa basi ke dua arah; sejak
     *  issue #1929 renderChecks menyelaraskan pref + tampilan saklar
     *  dengan nilai live ini, jadi pref mentah tak lagi dibaca mentah
     *  untuk tampilan. */
    fun hasFullAccess(context: Context): Boolean =
        hasFullAccessForSdk(
            Build.VERSION.SDK_INT,
            needsAllFilesAccess(context),
            StoragePrefs.isFsFullAccessEnabled(context),
            ContextCompat.checkSelfPermission(
                context, Manifest.permission.WRITE_EXTERNAL_STORAGE
            ) == PackageManager.PERMISSION_GRANTED
        )

    /** Sinkronkan "Full access to main storage" dengan izin sistem: bila user baru
     *  saja menekan Enable lalu benar-benar memberi izin "All files access", aktifkan
     *  `fs_full_access` otomatis. Dipanggil di onResume MainActivity & SettingsActivity.
     *  Kembalikan true bila pref baru diaktifkan (pemanggil wajib invalidasi cache
     *  root server karena daftar root berubah). */
    /** Keputusan sinkron pending full-access (issue #2378): pending
     *  hanya dibersihkan sesudah grant terbukti (atau basi di API<30
     *  yang tak mengenal izin itu); selama grant belum ada pending
     *  dipertahankan agar pemberian manual belakangan tetap
     *  mengaktifkan pref. Murni agar bisa di-unit-test. */
    /** Masa berlaku niat pending full-access (issue #2442): cukup
     *  untuk perjalanan ke halaman izin sistem dan kembali,
     *  sesudah itu niat basi tak boleh mengaktifkan pref sendiri
     *  berbulan-bulan kemudian. */
    internal const val FULL_ACCESS_PENDING_TTL_MS = 30L * 60 * 1000

    internal fun fullAccessSyncAction(
        sdk: Int,
        pending: Boolean,
        needsAccess: Boolean,
        pendingAgeMs: Long? = 0L
    ): String = when {
        !pending -> "none"
        sdk < 30 -> "clear"
        // Pending kedaluwarsa / warisan tanpa stempel: bersihkan,
        // jangan aktifkan pref dari niat basi (issue #2442).
        pendingAgeMs == null || pendingAgeMs > FULL_ACCESS_PENDING_TTL_MS -> "clear"
        needsAccess -> "keep"
        else -> "activate"
    }

    fun syncFullAccessAfterGrant(context: Context): Boolean {
        return when (fullAccessSyncAction(
            Build.VERSION.SDK_INT,
            StoragePrefs.isFullAccessPending(context),
            needsAllFilesAccess(context),
            StoragePrefs.fullAccessPendingAgeMs(context)
        )) {
            "clear" -> {
                StoragePrefs.setFullAccessPending(context, false)
                false
            }
            "activate" -> {
                // Satu commit atomik (issue #2843/#2883):
                // aktivasi + pembersihan pending bersama, jadi
                // tak ada commit kedua yang hasilnya terbuang dan
                // aktivasi terulang tiap resume. Gagal simpan =
                // belum aktif, pending utuh untuk percobaan berikut.
                StoragePrefs.setFsFullAccessEnabled(context, true)
            }
            else -> false
        }
    }

    /** Buka halaman "All files access" khusus aplikasi (fallback ke daftar umum).
     *  Kembalikan false bila halaman sistem gagal dibuka sama sekali (pemanggil
     *  wajib memberi tahu user, jangan diam). */
    fun requestAllFilesAccess(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < 30) return false
        // Tandai niat: auto-aktifkan "Full access to main storage" begitu izin
        // sistem "All files access" benar-benar diberikan (lihat onResume sinkron).
        // Niat wajib tersimpan sebelum halaman izin dibuka
        // (issue #2843): commit gagal = jangan berangkat,
        // pemanggil memperingatkan pengguna.
        if (!StoragePrefs.setFullAccessPending(context, true)) {
            return false
        }
        // NEW_TASK hanya bila bukan Activity: startActivity dari app context
        // tanpa flag melempar AndroidRuntimeException di Android 6+; dari
        // Activity justru jangan pakai flag agar tombol back kembali ke app.
        val newTask = context !is android.app.Activity
        fun Intent.withTask(): Intent =
            if (newTask) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) else this
        val launched = runCatching {
            context.startActivity(
                Intent(
                    Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                    "package:${context.packageName}".toUri()
                ).withTask()
            )
            true
        }.getOrDefault(false) || runCatching {
            context.startActivity(
                Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION).withTask()
            )
            true
        }.getOrDefault(false)
        if (!launched) StoragePrefs.setFullAccessPending(context, false)
        return launched
    }

    /** Apakah izin "Install unknown apps" (Android 8+) belum diberikan:
     *  tanpa ini installer sistem menolak memasang APK hasil unduhan
     *  (openApk di MainActivity hanya bisa mengarahkan user ke halaman
     *  sistemnya). Di bawah Android 8 izin ini tidak ada. */
    fun needsInstallPermission(context: Context): Boolean =
        Build.VERSION.SDK_INT >= 26 && !context.packageManager.canRequestPackageInstalls()

    /** Buka halaman "Install unknown apps" khusus aplikasi (fallback ke
     *  daftar umum semua aplikasi). Kembalikan false bila halaman sistem
     *  gagal dibuka sama sekali (pemanggil wajib memberi tahu user,
     *  jangan diam) — pola yang sama dengan requestAllFilesAccess. */
    fun requestInstallPermission(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < 26) return false
        // NEW_TASK hanya bila bukan Activity (alasan sama seperti di
        // requestAllFilesAccess).
        val newTask = context !is android.app.Activity
        fun Intent.withTask(): Intent =
            if (newTask) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) else this
        return runCatching {
            context.startActivity(
                Intent(
                    Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    "package:${context.packageName}".toUri()
                ).withTask()
            )
            true
        }.getOrDefault(false) || runCatching {
            context.startActivity(
                Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES).withTask()
            )
            true
        }.getOrDefault(false)
    }
}
