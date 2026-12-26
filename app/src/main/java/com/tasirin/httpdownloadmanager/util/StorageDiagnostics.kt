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
 * folder tujuan -- tanpa logcat yang tak bisa dikirim pemilik.
 * Probe hanya membuat lalu menghapus berkas probe uniknya sendiri.
 * Path, nama berkas, URI hibah, dan identitas perangkat disamarkan
 * (issue #2433): ekspor mendarat di Download publik dan memang
 * dirancang dikirim ke pihak lain, jadi nama folder pribadi tak
 * boleh ikut terkirim; bentuk path (volume + kedalaman) dan hasil
 * probe tetap terbaca untuk diagnosis.
 */
object StorageDiagnostics {

    private fun probeWritable(context: Context, dir: File): String =
        runCatching {
            if (!dir.isDirectory) return "not a directory"
            // Probe unik atomik bersama (issue #2432): tak menghapus
            // berkas pengguna bernama probe dan tak balapan
            // antar-probe. Probe yang gagal dihapus dicatat sebagai
            // klaim staging (issue #2755) agar sapuan yatim
            // membuangnya, bukan menumpuk tiap ekspor log.
            val writable = probeWritableDirectory(dir) { probe ->
                // Hasil catat klaim diperiksa + berjejak (issue
                // #2820, sejajar FileSaver.noteProbeLeftover):
                // commit gagal saat disk penuh dulu senyap dan
                // sisa probe tak dikenal sapuan mana pun.
                if (!StoragePrefs.noteExternalStagingClaim(
                        context, probe.absolutePath
                    )
                ) {
                    com.tasirin.httpdownloadmanager.App.logEvent(
                        "STORAGE diagnostic probe leftover claim unrecorded"
                    )
                }
                val parent = probe.parentFile
                val canonParent = parent?.let {
                    runCatching { it.canonicalFile.absolutePath }.getOrNull()
                }
                if (canonParent != null) {
                    val canonPath = File(canonParent, probe.name).absolutePath
                    if (canonPath != probe.absolutePath &&
                        !StoragePrefs.noteExternalStagingClaim(context, canonPath)
                    ) {
                        com.tasirin.httpdownloadmanager.App.logEvent(
                            "STORAGE diagnostic probe leftover claim unrecorded"
                        )
                    }
                }
            }
            if (writable) "writable" else "create refused"
        }.getOrElse { it.javaClass.simpleName }

    private fun folderReport(context: Context, label: String, path: String): String {
        // Folder ber-".." sesudah symlink wajib diselesaikan OS
        // (issue #2881): penyelesaian leksikal menunjuk saudara
        // leksikal, bukan folder tujuan sebenarnya, dan probe
        // menulis di folder yang salah. Tanpa ".." bentuk
        // leksikal/alias lama dipertahankan (issue #2541).
        val normalized = diagnosticFolderPath(
            path,
            runCatching {
                File(path.trim()).canonicalFile.absolutePath
            }.getOrNull()
        )
        val dir = File(normalized)
        val lines = mutableListOf(
            "$label: ${redactDiagnosticPath(normalized)} (exists=${dir.exists()}, dir=${dir.isDirectory}, " +
                "read=${dir.canRead()}, write=${dir.canWrite()}, " +
                "secondary=${VolumePaths.isSecondaryVolumePath(normalized)}, " +
                "raw probe=${probeWritable(context, dir)})"
        )
        val segments = normalized.trim('/').split('/').filter { it.isNotEmpty() }
        if (segments.size >= 2 && segments[0] == "storage" &&
            ".." !in segments &&
            VolumePaths.isSecondaryVolumePath(normalized)
        ) {
            val mediaRw = File("/mnt/media_rw/" + segments.drop(1).joinToString("/"))
            lines += "  media_rw: ${redactDiagnosticPath(mediaRw.absolutePath)} " +
                "(exists=${mediaRw.exists()}, probe=${probeWritable(context, mediaRw)})"
            for (view in listOf("write", "default", "read")) {
                val runtime = File(
                    "/mnt/runtime/$view/" + segments.drop(1).joinToString("/")
                )
                lines += "  runtime/$view: ${redactDiagnosticPath(runtime.absolutePath)} " +
                    "(exists=${runtime.exists()}, probe=${probeWritable(context, runtime)})"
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
            }.getOrElse { it.javaClass.simpleName }
            lines += "  ExternalStorageProvider tree ${redactDiagnosticDocId(docId)}: $esp"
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
                "${redactDiagnosticUri(it.uri.toString())} read=${it.isReadPermission} write=${it.isWritePermission}"
            }
        }.getOrDefault(emptyList())
        lines += "Persisted SAF grants (${grants.size}):"
        grants.forEach { lines += "  $it" }
        lines += "Primary external: " + redactDiagnosticPath(
            Environment.getExternalStorageDirectory().absolutePath
        )
        val appDirs = runCatching {
            context.getExternalFilesDirs(null).filterNotNull()
        }.getOrDefault(emptyList())
        lines += "App-specific external dirs (${appDirs.size}):"
        appDirs.forEach {
            lines += "  ${redactDiagnosticPath(it.absolutePath)} (probe=${probeWritable(context, it)})"
        }
        lines += folderReport(
            context, "Text/download folder",
            StoragePrefs.getTextFolder(context)
                ?: File(
                    Environment.getExternalStorageDirectory(), "Download"
                ).absolutePath
        )
        val extras = StoragePrefs.getExtraFolders(context)
        // Probe tulis per folder berplafon konsumen (issue
        // #2934): daftar warisan ribuan entri tak lagi memprobe
        // semuanya pada tiap ekspor log; total tetap dilaporkan
        // dan sisanya tetap tersimpan.
        val probedExtras = StoragePrefs.folderConsumerEntries(extras)
        lines += if (probedExtras.size < extras.size) {
            "Extra folders (${extras.size}, probing first " +
                "${probedExtras.size}):"
        } else {
            "Extra folders (${extras.size}):"
        }
        probedExtras.forEach { lines += folderReport(context, "  Extra", it) }
        lines += "Custom folder URI: " +
            (StoragePrefs.getFolderUri(context)?.toString()
                ?.let { redactDiagnosticUri(it) } ?: "(none)")
        val attempts = FileSaver.lastSecondaryWriteDiagnostics
        lines += "Secondary write attempts (${attempts.size}):"
        attempts.forEach { lines += "  ${redactDiagnosticText(it)}" }
        // Keadaan perangkat + volume selengkapnya (permintaan
        // pemilik: selengkap-lengkapnya) supaya satu ekspor cukup
        // untuk membandingkan dengan aplikasi yang berhasil menulis.
        lines += "targetSdk: ${context.applicationInfo.targetSdkVersion}"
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
                "uuid=${redactDiagnosticVolume(call("getUuid")?.toString())} " +
                    "removable=${call("isRemovable")} " +
                    "emulated=${call("isEmulated")} primary=${call("isPrimary")} " +
                    "path=${call("getPath")?.toString()?.let { redactDiagnosticPath(it) }} " +
                    "state=${call("getState")}"
            }
        }.getOrElse { listOf("failed: ${it.javaClass.simpleName}") }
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
                        "${redactDiagnosticPath(parts[1])} type=${parts[2]} options=${parts[3]}"
                    } else {
                        redactDiagnosticText(line)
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
            // LIMIT di sortOrder (issue #2820): kursor tanpa batas
            // bisa mematerialisasi seluruh tabel Files di provider
            // sebelum break plafon sisi aplikasi -- persis beban
            // STB yang hendak dicegah plafon pindai. Provider yang
            // menolak LIMIT jatuh ke bentuk LIMIT kedua.
            val mediaUri = android.provider.MediaStore.Files
                .getContentUri("external")
            val mediaProj = arrayOf(
                android.provider.MediaStore.Files.FileColumns.DATA
            )
            // Seluruh tahap (kueri + gerak kursor) satu
            // percobaan (issue #2909): provider yang baru
            // throw saat moveToNext dulu tak pernah jatuh ke
            // fallback, dan fallback lama berupa kueri polos
            // tanpa LIMIT yang bisa mematerialisasi tabel
            // besar. Fallback kini bentuk LIMIT kedua yang
            // tetap berplafon; keduanya gagal = laporan
            // failed, bukan kueri tak berbatas.
            fun scanMedia(sortOrder: String): List<String> {
                val cursor = context.contentResolver.query( // audit-ignore: sql_injection_sink (sortOrder hanya menginterpolasi konstanta Int LIMIT internal, tanpa masukan pengguna)
                    mediaUri, mediaProj, null, null, sortOrder
                ) ?: throw IllegalStateException("null cursor")
                return cursor.use { cursor ->
                    // Kueri berbatas (issue #2433): pustaka besar tak
                    // boleh membuat ekspor log memindai seluruh tabel
                    // MediaStore di STB; hitungan di atas batas
                    // ditandai terpotong, bukan disajikan pasti.
                    val counts = mutableMapOf<String, Int>()
                    var scanned = 0
                    var truncated = false
                    while (cursor.moveToNext()) {
                        if (++scanned > MEDIA_ROW_SCAN_LIMIT) {
                            truncated = true
                            break
                        }
                        val data = cursor.getString(0) ?: continue
                        val root = data.split('/').take(3).joinToString("/")
                        counts[root] = (counts[root] ?: 0) + 1
                }
                // Jumlah akar yang dicetak berplafon (issue #2755):
                // pindaian memang dibatasi, tetapi DATA korup
                // berakar bervariasi dulu menghasilkan laporan
                // hingga belasan ribu baris di kepala ekspor log.
                val (topRoots, omitted) = capDiagnosticRootCounts(
                    counts, MEDIA_ROOT_PRINT_LIMIT
                )
                topRoots.map {
                    "${redactDiagnosticPath(it.first)}: ${it.second} rows"
                } + listOfNotNull(
                    if (omitted.first > 0) {
                        "(+${omitted.first} more roots, ${omitted.second} rows)"
                    } else {
                        null
                    },
                    if (truncated) {
                        "(scan truncated at $MEDIA_ROW_SCAN_LIMIT rows)"
                    } else {
                        null
                    }
                )
                }
            }
            runCatching {
                scanMedia(diagnosticMediaSortOrder(MEDIA_ROW_SCAN_LIMIT))
            }.recoverCatching {
                scanMedia(diagnosticMediaSortOrderFallback(MEDIA_ROW_SCAN_LIMIT))
            }.getOrThrow()
        }.getOrElse { listOf("failed: ${it.javaClass.simpleName}") }
        lines += "MediaStore file rows by root (${mediaRows.size}):"
        mediaRows.forEach { lines += "  $it" }
        return lines.joinToString("\n")
    }

    private const val MEDIA_ROW_SCAN_LIMIT = 20_000
    private const val MEDIA_ROOT_PRINT_LIMIT = 32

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
            "extraFolders=${StoragePrefs.getExtraFolders(context).size}"
    }
}

/** Path folder yang diprobe diagnostik (issue #2881, murni):
 *  segmen ".." hanya boleh diselesaikan OS lewat kanonikal --
 *  penyelesaian leksikal sesudah komponen symlink menunjuk
 *  folder yang salah. Kanonikal gagal = path apa adanya, yang
 *  tetap diselesaikan OS saat probe membuka berkasnya. */
internal fun diagnosticFolderPath(
    path: String,
    canonical: String?
): String =
    if (path.split('/').any { it == ".." }) {
        canonical ?: path.trim()
    } else {
        VolumePaths.canonicalGrantPath(path)
    }

/** Samarkan identitas volume (issue #2433): awalan pendek saja
 *  agar volume yang sama tetap bisa dicocokkan antar-baris laporan
 *  tanpa membocorkan UUID penuhnya. Murni. */
internal fun redactDiagnosticVolume(volume: String?): String {
    val v = volume?.trim().orEmpty()
    if (v.isEmpty() || v == "primary" || v == "emulated" || v == "self") return v
    return if (v.length <= 4) "…" else v.take(4) + "…"
}

/** Samarkan path diagnostik (issue #2433): akar volume dipertahankan
 *  bentuknya (primer /storage/emulated/0, sekunder volume tersamar,
 *  mount /mnt/...), segmen di bawahnya diganti "…" satu per segmen
 *  sehingga kedalaman tetap terbaca tetapi nama folder/berkas
 *  pribadi tak terkirim. Struktur folder aplikasi
 *  (Android/data/<paket>/files) dipertahankan karena itu identitas
 *  aplikasi sendiri, bukan data pengguna. Murni. */
/** Akar path sistem Android yang namanya sendiri bukan data
 *  pengguna (issue #2687); di luar daftar ini segmen pertama
 *  path diagnostik ikut disamarkan. */
private val DIAGNOSTIC_KNOWN_ROOTS = setOf(
    "data", "mnt", "system", "vendor", "product", "odm",
    "apex", "dev", "proc", "sys", "cache", "sdcard"
)

/** applicationId aplikasi ini (app/build.gradle.kts): satu-
 *  satunya nama paket yang boleh tampil di redaksi diagnostik
 *  (issue #2882). Bila applicationId berubah, paket sendiri
 *  ikut tersamar -- arah aman. */
private const val OWN_PACKAGE = "com.tasirin.httpdownloadmanager"

internal fun redactDiagnosticPath(path: String): String {
    val normalized = VolumePaths.normalizeLexically(path.trim())
    if (!normalized.startsWith("/")) return "…"
    val segments = normalized.trim('/').split('/').filter { it.isNotEmpty() }
    if (segments.isEmpty()) return "/"
    val rootSegments: List<String>
    val rest: List<String>
    when {
        segments.size >= 3 && segments[0] == "storage" &&
            segments[1] == "emulated" -> {
            // Segmen ketiga hanya dipertahankan bila ID user
            // numerik/alias legacy (issue #2954): folder warisan
            // ketik manual /storage/emulated/<nama-pribadi>/...
            // dulu mempertahankan nama itu di ekspor log.
            val userSegment = segments[2].takeIf { seg ->
                seg == "legacy" || seg.all { it.isDigit() }
            } ?: "…"
            rootSegments = listOf("storage", "emulated", userSegment)
            rest = segments.drop(3)
        }
        segments.size >= 2 && segments[0] == "storage" -> {
            rootSegments = listOf("storage", redactDiagnosticVolume(segments[1]))
            rest = segments.drop(2)
        }
        segments.size >= 4 && segments[0] == "mnt" &&
            segments[1] == "runtime" -> {
            rootSegments = listOf(
                "mnt", "runtime", segments[2],
                redactDiagnosticVolume(segments[3])
            )
            rest = segments.drop(4)
        }
        segments.size >= 3 && segments[0] == "mnt" &&
            segments[1] == "media_rw" -> {
            rootSegments = listOf(
                "mnt", "media_rw", redactDiagnosticVolume(segments[2])
            )
            rest = segments.drop(3)
        }
        segments[0] in DIAGNOSTIC_KNOWN_ROOTS -> {
            // Akar sistem yang dikenal (issue #2687): namanya
            // sendiri bukan data pengguna, segmen di bawahnya
            // tetap disamarkan.
            rootSegments = listOf(segments[0])
            rest = segments.drop(1)
        }
        else -> {
            // Path non-storage / segmen tunggal (issue #2687):
            // segmen pertama bisa nama folder pribadi warisan
            // ketik manual yang tak melewati admission, jadi
            // SEMUA segmen disamarkan, bukan hanya ekornya.
            rootSegments = emptyList()
            rest = segments
        }
    }
    val appStructure = rest.size >= 4 && rest[0] == "Android" &&
        rest[1] == "data" && rest[3] == "files"
    val maskedRest = if (appStructure) {
        // Hanya paket aplikasi SENDIRI yang dipertahankan
        // (issue #2882): nama paket aplikasi lain di struktur
        // Android/data ikut terkirim ekspor log sebelumnya.
        val pkg = if (rest[2] == OWN_PACKAGE) rest[2] else "…"
        listOf(rest[0], rest[1], pkg, rest[3]) +
            rest.drop(4).map { "…" }
    } else {
        rest.map { "…" }
    }
    return "/" + (rootSegments + maskedRest).joinToString("/")
}

/** Samarkan ID dokumen SAF "volume:relative/path" (issue #2433). */
internal fun redactDiagnosticDocId(docId: String): String {
    val colon = docId.indexOf(':')
    if (colon < 0) return "…"
    val volume = redactDiagnosticVolume(docId.substring(0, colon))
    val relative = docId.substring(colon + 1).trim('/')
    if (relative.isEmpty()) return "$volume:"
    val depth = relative.split('/').count { it.isNotEmpty() }
    return volume + ":" + List(depth) { "…" }.joinToString("/")
}

/** Samarkan URI hibah SAF: otoritas dipertahankan, ID dokumen di
 *  ekor URI disamarkan seperti [redactDiagnosticDocId]. Murni. */
internal fun redactDiagnosticUri(uri: String): String {
    val schemeEnd = uri.indexOf("://")
    if (schemeEnd < 0) return "…"
    val authority = uri.substring(schemeEnd + 3).substringBefore('/')
    val tail = uri.substringAfterLast('/', "")
    val decoded = runCatching {
        java.net.URLDecoder.decode(tail, "UTF-8")
    }.getOrDefault(tail)
    return "content://$authority/…/" + redactDiagnosticDocId(decoded)
}

private val DIAGNOSTIC_ERROR_RE =
    Regex("""([A-Za-z][A-Za-z0-9_]*(?:Exception|Error))""")

/** Samarkan path absolut di dalam teks diagnostik bebas
 *  (percobaan tulis sekunder memuat path + nama berkas, issue
 *  #2433): semua sesudah garis miring pertama dianggap path
 *  (nama folder boleh memuat spasi, jadi memotong di spasi
 *  pertama membocorkan segmen berikutnya); sebab galat sesudah
 *  ": " dipertahankan sebatas nama kelas eksepsinya. Murni. */
internal fun redactDiagnosticText(text: String): String {
    val slash = text.indexOf('/')
    if (slash < 0) return text
    val head = text.substring(0, slash)
    val tail = text.substring(slash)
    val pathPart = tail.substringBefore(": ")
    val error = DIAGNOSTIC_ERROR_RE.find(tail)?.groupValues?.get(1)
    // Sufiks polos sesudah ": " tak dipertahankan (issue #2541):
    // ia bisa berupa nama berkas pribadi tanpa garis miring.
    val suffix = if (error != null) ": $error" else ""
    return head + redactDiagnosticPath(pathPart) + suffix
}

/** Plafon baris akar MediaStore pada laporan diagnostik (issue
 *  #2755): akar terurut hitungan menurun (seri diurut nama agar
 *  deterministik), dipotong [cap]; sisanya diringkas sebagai
 *  pasangan (jumlah akar terbuang, jumlah barisnya). Murni. */
internal fun capDiagnosticRootCounts(
    counts: Map<String, Int>,
    cap: Int
): Pair<List<Pair<String, Int>>, Pair<Int, Int>> {
    val ordered = counts.entries
        .sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }
            .thenBy { it.key })
        .map { it.key to it.value }
    val top = ordered.take(cap.coerceAtLeast(0))
    val rest = ordered.drop(cap.coerceAtLeast(0))
    return top to (rest.size to rest.sumOf { it.second })
}

/** SortOrder kueri MediaStore diagnostik ber-LIMIT (issue
 *  #2820, murni): satu baris di atas plafon agar penanda
 *  terpotong sisi aplikasi tetap bisa menyala. */
internal fun diagnosticMediaSortOrder(scanLimit: Int): String =
    "_id ASC LIMIT " + (scanLimit + 1)

/** Bentuk LIMIT kedua untuk provider yang menolak sortOrder
 *  gabungan (issue #2909, murni): tetap berplafon satu baris
 *  di atas batas pindai, tak pernah kueri polos tak berbatas. */
internal fun diagnosticMediaSortOrderFallback(scanLimit: Int): String =
    "LIMIT " + (scanLimit + 1)
