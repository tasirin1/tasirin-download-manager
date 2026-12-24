package com.tasirin.httpdownloadmanager.util

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Environment
import android.provider.DocumentsContract
import androidx.core.content.ContextCompat
import androidx.documentfile.provider.DocumentFile
import java.io.File

/**
 * Diagnostik penyimpanan lengkap untuk log realtime + ekspor log
 * (issue #2424): satu ekspor harus membuktikan keadaan izin,
 * pemilih folder, hibah SAF, volume, dan hasil probe tulis tiap
 * folder tujuan — tanpa logcat yang tak bisa dikirim pemilik.
 * Probe hanya membuat lalu menghapus berkas `.httpdm-write-probe`.
 */
object StorageDiagnostics {

    private fun probeWritable(dir: File): String = runCatching {
        if (!dir.isDirectory) return "not a directory"
        val probe = File(dir, ".httpdm-write-probe")
        if (probe.exists()) probe.delete()
        val created = probe.createNewFile()
        if (created) probe.delete()
        if (created) "writable" else "create refused"
    }.getOrElse { "${it.javaClass.simpleName}: ${it.message}" }

    private fun folderReport(context: Context, label: String, path: String): String {
        val dir = File(path)
        val lines = mutableListOf(
            "$label: $path (exists=${dir.exists()}, dir=${dir.isDirectory}, " +
                "read=${dir.canRead()}, write=${dir.canWrite()}, " +
                "secondary=${VolumePaths.isSecondaryVolumePath(path)}, " +
                "raw probe=${probeWritable(dir)})"
        )
        val segments = path.trim('/').split('/').filter { it.isNotEmpty() }
        if (segments.size >= 2 && segments[0] == "storage" &&
            VolumePaths.isSecondaryVolumePath(path)
        ) {
            val mediaRw = File("/mnt/media_rw/" + segments.drop(1).joinToString("/"))
            lines += "  media_rw: ${mediaRw.absolutePath} " +
                "(exists=${mediaRw.exists()}, probe=${probeWritable(mediaRw)})"
            for (view in listOf("write", "default", "read")) {
                val runtime = File(
                    "/mnt/runtime/$view/" + segments.drop(1).joinToString("/")
                )
                lines += "  runtime/$view: ${runtime.absolutePath} " +
                    "(exists=${runtime.exists()}, probe=${probeWritable(runtime)})"
            }
            val relative = segments.drop(2).joinToString("/")
            val docId = if (relative.isEmpty()) "${segments[1]}:"
            else "${segments[1]}:$relative"
            val esp = runCatching {
                val uri = DocumentsContract.buildTreeDocumentUri(
                    "com.android.externalstorage.documents", docId
                )
                val tree = DocumentFile.fromTreeUri(context, uri)
                "exists=${tree?.exists()}, dir=${tree?.isDirectory}, " +
                    "read=${tree?.canRead()}, write=${tree?.canWrite()}"
            }.getOrElse { "${it.javaClass.simpleName}: ${it.message}" }
            lines += "  ExternalStorageProvider tree $docId: $esp"
        }
        return lines.joinToString("\n")
    }

    /** Laporan lengkap multi-baris untuk kepala ekspor log. */
    fun report(context: Context): String {
        val lines = mutableListOf<String>()
        lines += "=== Storage diagnostics ==="
        lines += "SDK: ${Build.VERSION.SDK_INT} (${Build.VERSION.RELEASE})"
        fun granted(permission: String): Boolean =
            ContextCompat.checkSelfPermission(context, permission) ==
                PackageManager.PERMISSION_GRANTED
        lines += "READ_EXTERNAL_STORAGE: " +
            granted(Manifest.permission.READ_EXTERNAL_STORAGE)
        lines += "WRITE_EXTERNAL_STORAGE: " +
            granted(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        if (Build.VERSION.SDK_INT >= 30) {
            lines += "MANAGE_EXTERNAL_STORAGE: " +
                Environment.isExternalStorageManager()
        }
        lines += "fs_full_access pref: " +
            StoragePrefs.isFsFullAccessEnabled(context)
        lines += "fullAccess: " + Permissions.hasFullAccess(context)
        val picker = runCatching {
            context.packageManager.resolveActivity(
                Intent(Intent.ACTION_OPEN_DOCUMENT_TREE), 0
            )?.activityInfo?.let { "${it.packageName}/${it.name}" }
        }.getOrNull()
        lines += "Folder picker (ACTION_OPEN_DOCUMENT_TREE): " +
            (picker ?: "UNAVAILABLE")
        val grants = runCatching {
            context.contentResolver.persistedUriPermissions.map {
                "${it.uri} read=${it.isReadPermission} write=${it.isWritePermission}"
            }
        }.getOrDefault(emptyList())
        lines += "Persisted SAF grants (${grants.size}):"
        grants.forEach { lines += "  $it" }
        lines += "Primary external: " +
            Environment.getExternalStorageDirectory().absolutePath
        val appDirs = runCatching {
            context.getExternalFilesDirs(null).filterNotNull()
        }.getOrDefault(emptyList())
        lines += "App-specific external dirs (${appDirs.size}):"
        appDirs.forEach {
            lines += "  ${it.absolutePath} (probe=${probeWritable(it)})"
        }
        lines += folderReport(
            context, "Text/download folder",
            StoragePrefs.getTextFolder(context)
                ?: File(
                    Environment.getExternalStorageDirectory(), "Download"
                ).absolutePath
        )
        val extras = StoragePrefs.getExtraFolders(context)
        lines += "Extra folders (${extras.size}):"
        extras.forEach { lines += folderReport(context, "  Extra", it) }
        lines += "Custom folder URI: " +
            (StoragePrefs.getFolderUri(context)?.toString() ?: "(none)")
        val attempts = FileSaver.lastSecondaryWriteDiagnostics
        lines += "Secondary write attempts (${attempts.size}):"
        attempts.forEach { lines += "  $it" }
        // Keadaan perangkat + volume selengkapnya (permintaan
        // pemilik: selengkap-lengkapnya) supaya satu ekspor cukup
        // untuk membandingkan dengan aplikasi yang berhasil menulis.
        lines += "Build fingerprint: ${Build.FINGERPRINT}"
        lines += "targetSdk: ${context.applicationInfo.targetSdkVersion}"
        lines += "uid: ${android.os.Process.myUid()}"
        lines += "WRITE_MEDIA_STORAGE held: " +
            granted("android.permission.WRITE_MEDIA_STORAGE")
        lines += "MANAGE_DOCUMENTS held: " +
            granted("android.permission.MANAGE_DOCUMENTS")
        // Pembanding MiXplorer (issue #2424): apakah ROM memberi
        // izin istimewa ke aplikasi peminta biasa?
        for (pkg in listOf("com.mixplorer.silver", "com.mixplorer")) {
            val info = runCatching {
                context.packageManager.getPackageInfo(pkg, 0)
            }.getOrNull() ?: continue
            val flags = info.applicationInfo?.flags ?: 0
            fun held(permission: String): Boolean =
                context.packageManager.checkPermission(permission, pkg) ==
                    PackageManager.PERMISSION_GRANTED
            lines += "Package $pkg: system=" +
                ((flags and android.content.pm.ApplicationInfo.FLAG_SYSTEM) != 0) +
                " privileged=" +
                // FLAG_PRIVILEGED_APP (1 shl 27) API tersembunyi.
                ((flags and (1 shl 27)) != 0) +
                " WRITE_MEDIA_STORAGE=" +
                held("android.permission.WRITE_MEDIA_STORAGE") +
                " MANAGE_DOCUMENTS=" +
                held("android.permission.MANAGE_DOCUMENTS") +
                " WRITE_EXTERNAL_STORAGE=" +
                held(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        }
        lines += "Primary state: " + Environment.getExternalStorageState()
        // Refleksi penuh: getStorageVolumes/StorageVolume API 24+,
        // minSdk 23 — diagnostik tetap jalan di STB Android 6.
        val volumes = runCatching {
            val sm = context.getSystemService(Context.STORAGE_SERVICE)
            val list = sm.javaClass.getMethod("getStorageVolumes")
                .invoke(sm) as List<*>
            list.map { volume ->
                fun call(name: String): Any? = runCatching {
                    volume!!.javaClass.getMethod(name).invoke(volume)
                }.getOrNull()
                "uuid=${call("getUuid")} removable=${call("isRemovable")} " +
                    "emulated=${call("isEmulated")} primary=${call("isPrimary")} " +
                    "path=${call("getPath")} state=${call("getState")}"
            }
        }.getOrElse { listOf("failed: ${it.javaClass.simpleName}: ${it.message}") }
        lines += "Storage volumes (${volumes.size}):"
        volumes.forEach { lines += "  $it" }
        val mounts = runCatching {
            File("/proc/mounts").readLines()
                .filter {
                    it.contains("/storage/") || it.contains("/mnt/media_rw") ||
                        it.contains("/mnt/runtime")
                }
                .map { line ->
                    val parts = line.split(" ")
                    if (parts.size >= 4) {
                        "${parts[1]} type=${parts[2]} options=${parts[3]}"
                    } else {
                        line
                    }
                }
        }.getOrDefault(emptyList())
        lines += "Mounts (${mounts.size}):"
        mounts.forEach { lines += "  $it" }
        val providers = runCatching {
            context.packageManager.queryIntentContentProviders(
                Intent(DocumentsContract.PROVIDER_INTERFACE), 0
            ).map { "${it.providerInfo.authority} (${it.providerInfo.packageName})" }
        }.getOrDefault(emptyList())
        lines += "Documents providers (${providers.size}):"
        providers.forEach { lines += "  $it" }
        val mediaRows = runCatching {
            context.contentResolver.query(
                android.provider.MediaStore.Files
                    .getContentUri("external"),
                arrayOf(android.provider.MediaStore.Files.FileColumns.DATA),
                null, null, null
            )?.use { cursor ->
                val counts = mutableMapOf<String, Int>()
                while (cursor.moveToNext()) {
                    val data = cursor.getString(0) ?: continue
                    val root = data.split('/').take(3).joinToString("/")
                    counts[root] = (counts[root] ?: 0) + 1
                }
                counts.entries.sortedByDescending { it.value }
                    .map { "${it.key}: ${it.value} rows" }
            } ?: emptyList()
        }.getOrElse { listOf("failed: ${it.javaClass.simpleName}: ${it.message}") }
        lines += "MediaStore file rows by root (${mediaRows.size}):"
        mediaRows.forEach { lines += "  $it" }
        return lines.joinToString("\n")
    }

    /** Ringkasan satu baris untuk log realtime saat aplikasi start. */
    fun summaryLine(context: Context): String {
        val picker = runCatching {
            context.packageManager.resolveActivity(
                Intent(Intent.ACTION_OPEN_DOCUMENT_TREE), 0
            ) != null
        }.getOrDefault(false)
        val grants = runCatching {
            context.contentResolver.persistedUriPermissions.size
        }.getOrDefault(-1)
        return "STORAGE picker=${if (picker) "available" else "UNAVAILABLE"} " +
            "safGrants=$grants fullAccess=${Permissions.hasFullAccess(context)} " +
            "extraFolders=${StoragePrefs.getExtraFolders(context)}"
    }
}
