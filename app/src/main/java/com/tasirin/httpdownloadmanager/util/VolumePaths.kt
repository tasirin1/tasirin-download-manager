package com.tasirin.httpdownloadmanager.util

import com.tasirin.httpdownloadmanager.remote.ServerSecurity
import java.io.File

/**
 * Turunan path volume + konversi tree URI SAF ke path berkas (issue #1846).
 *
 * Dipakai pemilih folder Extra folders di Settings: daftar volume
 * diturunkan dari tiga sumber — direktori aplikasi tiap volume
 * (getExternalFilesDirs), volume ter-mount StorageManager (API 24+),
 * dan anak direktori /storage (satu-satunya di API 23; issue #1968)
 * — lalu folder yang dipilih lewat pemilih sistem (ACTION_OPEN_DOCUMENT_TREE) diubah
 * kembali ke path berkas supaya tetap tersimpan sebagai path seperti Extra
 * folders selama ini (StoragePrefs extra_folders) — bukan URI. Semua fungsi
 * di sini murni (tanpa Context) supaya bisa di-unit-test JVM. Anak
 * /storage disaring titik mount hidup dari /proc/mounts (issue #2043)
 * supaya direktori bekas volume yang sudah dicabut tak tampil sebagai
 * volume hantu.
 */
object VolumePaths {

    // Penanda folder aplikasi di tiap volume:
    // <akar volume>/Android/data/<paket>/files (getExternalFilesDirs).
    private const val APP_DATA_MARKER = "/Android/data/"

    /**
     * Akar volume dari direktori aplikasi di volume itu (satu entri
     * getExternalFilesDirs). null bila jalurnya tak memuat penanda folder
     * aplikasi (bukan direktori aplikasi volume yang dikenal).
     */
    fun volumeRootOf(appFilesDir: File): File? {
        val path = appFilesDir.absolutePath
        val idx = path.indexOf(APP_DATA_MARKER)
        if (idx <= 0) return null
        return File(path.substring(0, idx))
    }

    /**
     * Akar volume dari identitas StorageVolume (issue #1968): primer ->
     * /storage/emulated/0, sekunder -> /storage/<uuid>. null bila UUID
     * kosong, "emulated", atau memuat '/' (bukan satu segmen volume).
     * Dipakai pemilih volume sebagai turunan cadangan bila
     * StorageVolume.directory tak tersedia (API 24-29) — pemanggil
     * hanya menerima hasilnya bila direktori itu benar-benar ada,
     * supaya nama mount yang tak sama dengan UUID (#1850) tidak
     * ditebak menjadi volume hantu.
     */
    fun volumeRootFromUuid(uuid: String?, isPrimary: Boolean): File? {
        if (isPrimary) return File("/storage/emulated/0")
        val id = uuid?.trim().orEmpty()
        if (id.isEmpty() || id == "emulated" || id == "." || id == ".." ||
            id.contains('/')
        ) return null
        return File("/storage/$id")
    }

    /**
     * Titik mount dari isi /proc/mounts (issue #2043): tiap baris
     * berbentuk "<perangkat> <titik-mount> <tipe> ..." — kolom kedua
     * adalah titik mount-nya. Spasi/tab/baris-baru/garis-miring-
     * terbalik di path ditulis oktal (\040, \011, \012, \134) dan
     * dikembalikan ke aslinya di sini. Baris rusak (kurang dari dua
     * kolom) dilewati. Murni (tanpa Context) supaya bisa di-unit-test
     * JVM dengan teks tiruan.
     */
    fun parseMountedPaths(mountsText: String): Set<String> {
        val out = mutableSetOf<String>()
        for (line in mountsText.lineSequence()) {
            if (line.isBlank()) continue
            val fields = line.split(' ', '\t').filter { it.isNotEmpty() }
            if (fields.size < 2) continue
            out += unescapeMountPath(fields[1])
        }
        return out
    }

    /** Kembalikan escape oktal /proc/mounts ke karakter aslinya. */
    private fun unescapeMountPath(escaped: String): String {
        if (!escaped.contains('\\')) return escaped
        val out = StringBuilder(escaped.length)
        var i = 0
        while (i < escaped.length) {
            val c = escaped[i]
            if (c == '\\' && i + 3 < escaped.length &&
                escaped[i + 1] in '0'..'7' && escaped[i + 2] in '0'..'7' &&
                escaped[i + 3] in '0'..'7'
            ) {
                val code = (escaped[i + 1] - '0') * 64 +
                    (escaped[i + 2] - '0') * 8 + (escaped[i + 3] - '0')
                out.append(code.toChar())
                i += 4
            } else {
                out.append(c)
                i++
            }
        }
        return out.toString()
    }

    /**
     * Akar volume dari anak direktori /storage (issue #1968): tiap
     * subdirektori di bawah /storage adalah satu volume yang terpasang
     * — termasuk USB flash drive yang menurut dokumen Android TIDAK
     * dimuat getExternalFilesDirs (perangkat transient). Ini
     * satu-satunya sumber enumerasi di API 23 (STB pemilik, Android 6),
     * tempat StorageManager.getStorageVolumes belum ada; di API 24+
     * ia melengkapi StorageManager. "emulated" (primer) dan "self"
     * (tautan ke primer) dibuang, begitu pula alias yang kanoniknya
     * sama dengan /storage/emulated/0 (mis. "sdcard0") supaya primer
     * tak tampil dua kali dengan label berbeda. Berkas biasa dibuang
     * (hanya direktori yang dihitung), dan anak yang gagal
     * dikanonikkan dibuang fail-closed. Murni (tanpa Context) supaya
     * bisa di-unit-test JVM dengan direktori sementara.
     *
     * Issue #2043: direktori bekas volume yang sudah dicabut bisa
     * tertinggal di /storage sebagai direktori kosong — ia bukan
     * volume ter-mount, tapi listing direktori tak bisa membedakannya
     * dari volume hidup. Bila [mountedPaths] (titik mount hidup dari
     * [parseMountedPaths] atas /proc/mounts) diberikan, hanya anak
     * yang kanoniknya ada di himpunan itu yang diterima. [mountedPaths]
     * null = keadaan mount tak diketahui (baca /proc/mounts gagal) —
     * fail-open ke perilaku lama supaya volume sah tak hilang dari
     * pemilih.
     *
     * Issue #2065 (koreksi klaim lama): dialog volume-tak-ter-mount
     * hilir TIDAK menjaga semua jalur lolosnya hantu — ia hanya hidup
     * di cabang folder tak terlihat (`!isDir`, issue #1850 tahap 2).
     * Hantu yang kebetulan terlihat sebagai direktori kosong (`isDir`
     * true) dulu langsung diterima tanpa dialog apa pun. Sejak #2065
     * pemanggil juga mengonsultasikan sinyal `volumeMounted=false`
     * dari `resolvePickedVolume` di jalur `isDir` lewat
     * [shouldAcceptPickedFolder] sebelum `setText`/simpan — tapi
     * hanya bila keadaan sistem terbaca (API 24+, StorageManager):
     * bila `volumeMounted` null (API < 24 atau query gagal), hantu
     * tetap bisa lolos lewat jalur fail-open ini.
     */
    fun storageChildRoots(storageDir: File, mountedPaths: Set<String>? = null): List<File> {
        val children = runCatching { storageDir.listFiles() }.getOrNull()
            ?: return emptyList()
        // Kanonik primer: /storage/emulated/0 (bukan "emulated" —
        // itu induknya, bukan akar primernya).
        val primaryCanonical = runCatching {
            val primary = File(storageDir, "emulated/0")
            if (primary.isDirectory) primary.canonicalPath else null
        }.getOrNull()
        return children.filter { child ->
            val name = child.name
            if (name == "emulated" || name == "self") return@filter false
            if (!child.isDirectory) return@filter false
            val canonical = runCatching { child.canonicalPath }.getOrNull()
                ?: return@filter false
            if (primaryCanonical != null && canonical == primaryCanonical) return@filter false
            if (mountedPaths != null && canonical !in mountedPaths) return@filter false
            true
        }
    }

    /**
     * ID volume dokumen SAF ("primary" / "<uuid>") dari akar volume.
     * Dipakai sebagai awal URI pemilih (DocumentsContract.buildDocumentUri).
     * null untuk akar yang bukan volume /storage yang dikenal.
     */
    fun volumeIdOf(volumeRoot: File): String? {
        val path = volumeRoot.absolutePath
        if (path == "/storage/emulated/0" ||
            path == "/storage/self/primary"
        ) return "primary"
        val rest = path.removePrefix("/storage/")
        if (rest == path) return null
        // Satu segmen = tanpa '/' sama sekali (tanpa split: pemisah
        // string dikompilasi tiap panggil bila lewat split).
        // "self" alias primer, bukan volume bernama (issue #2880).
        if (rest.isEmpty() || rest == "emulated" || rest == "self" ||
            rest == "." || rest == ".." || rest.contains('/')
        ) return null
        return rest
    }

    /**
     * Path berkas dari ID dokumen tree SAF, mis. "primary:Download" atau
     * "6EC3-C749:Movies/Action". null bila ID tak berbentuk volume:path
     * atau volumenya tak dikenal. ID akar volume ("primary:" /
     * "6EC3-C749:") dipetakan ke akar volume itu (issue #1904) —
     * apakah akar itu boleh jadi Extra folder dinilai pemanggil lewat
     * validator isUserFolderPathAllowed (akar hanya bila fullAccess,
     * #1886), supaya satu sumber kebenaran admission.
     * Pengecualian "Android" TIDAK dinilai di sini — itu urusan validator
     * saat dipilih/disimpan, supaya satu sumber kebenaran admission.
     */
    fun treeDocumentIdToPath(treeDocumentId: String): String? {
        val colon = treeDocumentId.indexOf(':')
        if (colon <= 0) return null
        val volume = treeDocumentId.substring(0, colon)
        val relative = treeDocumentId.substring(colon + 1).trimEnd('/')
        // Segmen .. tak diteruskan (issue #2380): fungsi konversi
        // fail-closed sendiri, tak bergantung normalisasi pemanggil.
        if (volume == "." || volume == ".." || volume.contains('/') ||
            relative.split('/').any { it == ".." }
        ) return null
        if (relative.isEmpty()) {
            // Akar volume (issue #1904): "primary:" / "6EC3-C749:".
            if (volume == "primary") return "/storage/emulated/0"
            if (volume.isEmpty() || volume == "emulated") return null
            return "/storage/$volume"
        }
        if (volume == "primary") return "/storage/emulated/0/$relative"
        if (volume.isEmpty() || volume == "emulated") return null
        return "/storage/$volume/$relative"
    }

    /**
     * Normalisasi leksikal path: selesaikan segmen "." dan ".." tanpa
     * menyentuh filesystem (issue #1905). Dipakai pemilih folder sebagai
     * pra-saring di main thread (canonicalPath adalah I/O, jadi hanya
     * boleh jalan di Dispatchers.IO seperti normalizeFolderPaths) dan
     * sebagai fallback bila canonicalPath melempar — mis. folder volume
     * sekunder yang belum terlihat java.io.File tanpa "All files access"
     * (#1849), supaya alur tawaran izin tetap jalan, bukan gagal toast.
     * Path absolut: ".." melewati akar dibuang (seperti realpath).
     * Path relatif dikembalikan apa adanya (pemanggil hanya memakai
     * path absolut /storage).
     */
    fun normalizeLexically(path: String): String {
        if (!path.startsWith('/')) return path
        val out = mutableListOf<String>()
        for (seg in path.split('/')) {
            when (seg) {
                "", "." -> Unit
                ".." -> if (out.isNotEmpty()) out.removeAt(out.size - 1)
                else -> out.add(seg)
            }
        }
        return "/" + out.joinToString("/")
    }

    /**
     * Segmen volume ("primary" / "<uuid>") dari path berkas hasil konversi,
     * mis. "/storage/6EC3-C749/Download" -> "6EC3-C749" dan
     * "/storage/emulated/0/Download" -> "primary". null bila bukan path
     * /storage yang dikenal. Dipakai tahap 2 issue #1850: segmen ini
     * dicocokkan ke StorageVolume (UUID sistem) supaya akar volume tidak
     * ditebak dari string tree ID saja.
     */
    fun volumeSegmentOfPath(path: String): String? {
        if (path == "/storage/emulated/0" || path.startsWith("/storage/emulated/0/")) return "primary"
        // Alias primer (issue #2880): "self" bukan volume bernama.
        if (path == "/storage/self/primary" ||
            path.startsWith("/storage/self/primary/")
        ) return "primary"
        val rest = path.removePrefix("/storage/")
        if (rest == path) return null
        val seg = rest.substringBefore('/')
        if (seg == "emulated") {
            // User emulated lain: volumenya sah dan akarnya
            // /storage/emulated/<n> (issue #2880), walau tak ada
            // ID dokumen SAF untuk user lain.
            val user = rest.removePrefix("emulated/")
                .substringBefore('/')
            return if (user.isNotEmpty() &&
                user.all { it.isDigit() }
            ) "emulated/$user" else null
        }
        if (seg.isEmpty() || seg == "self" || seg == "." ||
            seg == ".."
        ) return null
        return seg
    }

    /**
     * Akar volume dari path berkas hasil konversi, mis.
     * "/storage/6EC3-C749/Movies/Action" -> File("/storage/6EC3-C749").
     * null bila bukan path /storage yang dikenal.
     */
    fun volumeRootOfPath(path: String): File? {
        val seg = volumeSegmentOfPath(path) ?: return null
        return if (seg == "primary") File("/storage/emulated/0") else File("/storage/$seg")
    }

    /**
     * Bagian relatif di bawah akar volume, mis.
     * "/storage/6EC3-C749/Movies/Action" -> "Movies/Action". null bila
     * menunjuk akar volume (tanpa subfolder).
     */
    fun relativeOfPath(path: String): String? {
        val seg = volumeSegmentOfPath(path) ?: return null
        // Alias self/primary menunjuk akar primer yang sama
        // (issue #2880): kedua awalan sama-sama sah dilepas.
        val prefixes = if (seg == "primary") {
            listOf("/storage/self/primary", "/storage/emulated/0")
        } else {
            listOf("/storage/$seg")
        }
        for (prefix in prefixes) {
            if (path == prefix) return null
            if (path.startsWith("$prefix/")) {
                return path.removePrefix("$prefix/")
                    .ifEmpty { null }
            }
        }
        return null
    }

    /**
     * ID dokumen SAF ("primary:Download" / "6EC3-C749:Download") dari path
     * berkas, mis. "/storage/6EC3-C749/Download" -> "6EC3-C749:Download".
     * Akar volume -> "primary:" / "6EC3-C749:" (kebalikan dari
     * treeDocumentIdToPath). null bila bukan path /storage yang dikenal.
     * Dipakai "Open folder" di MainActivity (issue #1906): pemetaan lama
     * hanya mengenal volume primer (removePrefix "/storage/emulated/0/"),
     * sehingga berkas di volume sekunder tak pernah mendapat intent
     * DocumentsContract dan ketukan jatuh ke aplikasi Downloads umum.
     */
    fun documentIdOfPath(path: String): String? {
        val seg = volumeSegmentOfPath(path) ?: return null
        // Volume user emulated lain tak punya ID dokumen yang
        // dikenal provider untuk user ini (issue #2880).
        if (seg.startsWith("emulated/")) return null
        val rel = relativeOfPath(path)
        return if (rel == null) "$seg:" else "$seg:$rel"
    }

    /**
     * ID dokumen SAF ("primary:Download" / "6EC3-C749:Download") dari nama
     * volume MediaStore (kolom VOLUME_NAME, API 29+) + jalur relatif
     * (kolom RELATIVE_PATH, atau turunan URI dokumen SAF lewat
     * MediaLibrary.safExternalRelative). Nama volume primer MediaStore
     * adalah "external_primary" ("external" di perangkat lama) —
     * keduanya dipetakan ke segmen "primary"; volume sekunder memakai
     * UUID-nya apa adanya (mis. "6EC3-C749"). null/kosong = tak terbaca
     * → "primary" (perilaku lama, issue #1919). Jalur relatif kosong =
     * akar volume ("primary:" / "6EC3-C749:"). Murni agar bisa
     * di-unit-test JVM. Dipakai "Open folder" di MainActivity.
     */
    fun documentIdOfMediaVolume(volumeName: String?, relativePath: String): String {
        val vol = volumeName?.trim()
        val segment = when (vol) {
            null, "", "external", "external_primary" -> "primary"
            else -> vol
        }
        val rel = relativePath.trim('/')
        return if (rel.isEmpty()) "$segment:" else "$segment:$rel"
    }

    /** Sebab folder tak terlihat java.io.File padahal pemilih SAF membuktikan foldernya ada (issue #1850, tahap 2). */
    enum class UnseenFolderCause { NOT_MOUNTED, MOUNT_NOT_VISIBLE, FOLDER_NOT_VISIBLE }

    /**
     * Klasifikasi murni sebab folder tak terlihat (issue #1850, tahap 2).
     * volumeMounted: true = StorageManager menyatakan volume ter-mount;
     * false = volume tak ada / tak ter-mount. null (API < 24 atau query
     * gagal) TIDAK dinilai di sini — pemanggil memakai dialog diagnostik
     * lama bila keadaan sistem tak diketahui.
     */
    fun classifyUnseenFolder(mountVisible: Boolean, volumeMounted: Boolean): UnseenFolderCause {
        if (!volumeMounted) return UnseenFolderCause.NOT_MOUNTED
        if (!mountVisible) return UnseenFolderCause.MOUNT_NOT_VISIBLE
        return UnseenFolderCause.FOLDER_NOT_VISIBLE
    }

    /**
     * Gerbang terima/tolak hasil pemilih folder (issue #2065): satu
     * sumber kebenaran yang dipakai `onExtraFolderPicked` di jalur
     * `isDir` — jalur yang dulu tak pernah mengonsultasikan sinyal
     * `volumeMounted` dari `resolvePickedVolume`, sehingga akar
     * volume hantu yang kebetulan terlihat sebagai direktori kosong
     * langsung `setText` + tersimpan tanpa dialog apa pun.
     *
     * Terima hanya bila foldernya benar-benar direktori DAN volumenya
     * tidak diketahui tak ter-mount: `volumeMounted == false` (volume
     * dikenal sistem tapi tak ter-mount) selalu ditolak, apa pun
     * `isDir`-nya. `volumeMounted == null` (keadaan sistem tak bisa
     * dibaca — API < 24 atau query gagal) tetap diterima, fail-open
     * seperti jalur #1850: menolak di sini berarti volume sah di
     * perangkat lama tak pernah bisa dipilih. `isDir == false` tetap
     * ditolak — gerbang ini bukan pengganti cabang `!isDir` yang
     * menampilkan dialog diagnostik/restart, melainkan pelengkapnya
     * di jalur `isDir`.
     */
    fun shouldAcceptPickedFolder(isDir: Boolean, volumeMounted: Boolean?): Boolean {
        if (!isDir) return false
        if (volumeMounted == false) return false
        return true
    }

    /**
     * Hibah pohon SAF yang menaungi [targetPath] (issue #2424): dari
     * daftar ID dokumen pohon hibah tulis persisten, pilih yang path
     * turunannya ([treeDocumentIdToPath]) adalah leluhur terpanjang
     * target — pasangan (ID dokumen hibah, segmen relatif di bawah
     * hibah). null bila tak ada hibah yang menaungi. Batas segmen
     * ditegakkan: hibah ".../Download" tidak menaungi
     * ".../Download2". Target dinormalisasi leksikal dulu supaya
     * segmen ".." tak menyelinap keluar hibah. Murni agar bisa
     * di-unit-test JVM.
     */
    private val FAT_VOLUME_ID_RE = Regex("^[0-9A-Fa-f]{4}-[0-9A-Fa-f]{4}$")

    /** Path kanonik leksikal untuk pencocokan hibah (issue #2529):
     *  alias primer (/sdcard, /storage/self/primary, /mnt/sdcard)
     *  dipetakan ke /storage/emulated/0, lalu segmen ./..// diselesaikan. */
    fun canonicalGrantPath(path: String): String {
        var p = path.trim()
        for (alias in listOf("/sdcard", "/storage/self/primary", "/mnt/sdcard")) {
            if (p == alias) { p = "/storage/emulated/0"; break }
            if (p.startsWith("$alias/")) {
                p = "/storage/emulated/0" + p.substring(alias.length); break
            }
        }
        return normalizeLexically(p)
    }

    private fun isFatGrantPath(path: String): Boolean {
        val seg = canonicalGrantPath(path).split('/')
        return seg.size > 2 && seg[1] == "storage" &&
            FAT_VOLUME_ID_RE.matches(seg[2])
    }

    /** Kunci lipat kapital FAT (issue #3042, murni): naik lalu
     *  turun per karakter, BUKAN lowercase kedua sisi --
     *  lowercase membiarkan ſ tetap ſ sehingga tak cocok dengan
     *  S, padahal di FAT keduanya nama yang sama dan equals
     *  ignoreCase menilainya cocok (kelas #2984). Kunci ini
     *  menyatukan pasangan seperti ſ/S, É/é, dan K/k. */
    internal fun fatCaseFoldKey(path: String): String =
        buildString(path.length) {
            for (ch in path) {
                append(ch.uppercaseChar().lowercaseChar())
            }
        }

    /** Segmen path kanonik hibah untuk banding per segmen. */
    private fun grantSegments(path: String): List<String> =
        canonicalGrantPath(path).split('/').filter { it.isNotEmpty() }

    /** Segmen [ancestor] menaungi [descendant] (batas segmen):
     *  kapital dilipat equals ignoreCase penuh bila [foldCase]
     *  (volume FAT), bukan kunci lowercase yang melewatkan
     *  pasangan ſ/S (issue #3042). Path kosong/akar hanya
     *  menaungi dirinya sendiri. */
    private fun grantSegmentsCover(
        ancestor: List<String>,
        descendant: List<String>,
        foldCase: Boolean
    ): Boolean {
        if (ancestor.isEmpty() || descendant.isEmpty()) {
            return ancestor == descendant
        }
        return ancestor.size <= descendant.size &&
            ancestor.zip(descendant).all { (a, d) ->
                if (foldCase) a.equals(d, ignoreCase = true) else a == d
            }
    }

    /** Apakah dua path saling menaungi/persis (batas segmen), dengan
     *  semantik kapital FAT + alias primer (issue #2529). Murni. */
    fun grantPathsOverlap(a: String, b: String): Boolean {
        val fold = isFatGrantPath(a) || isFatGrantPath(b)
        val segA = grantSegments(a)
        val segB = grantSegments(b)
        return grantSegmentsCover(segA, segB, fold) ||
            grantSegmentsCover(segB, segA, fold)
    }

    /** Apakah [ancestor] persis/menaungi [descendant] (batas
     *  segmen), semantik kapital FAT + alias primer yang sama
     *  dengan [grantPathsOverlap] tetapi SEARAH (issue #2686):
     *  gerbang pengambilan hibah akar volume tak boleh memakai
     *  overlap simetris -- pilihan di DALAM folder terkonfigurasi
     *  bukan hibah yang menaungi folder itu. Murni. */
    fun grantPathCovers(ancestor: String, descendant: String): Boolean {
        val fold = isFatGrantPath(ancestor) || isFatGrantPath(descendant)
        return grantSegmentsCover(
            grantSegments(ancestor), grantSegments(descendant), fold
        )
    }

    fun safGrantForPath(
        targetPath: String,
        grantTreeDocIds: List<String>
    ): Pair<String, List<String>>? {
        val target = canonicalGrantPath(targetPath)
        val targetSegments = grantSegments(targetPath)
        var bestDocId: String? = null
        var bestGrantPath: String? = null
        var bestRelative: List<String> = emptyList()
        for (docId in grantTreeDocIds) {
            val grantPath = canonicalGrantPath(
                treeDocumentIdToPath(docId) ?: continue
            )
            val fold = isFatGrantPath(target) || isFatGrantPath(grantPath)
            if (!grantSegmentsCover(
                    grantSegments(grantPath), targetSegments, fold
                )
            ) continue
            val relative =
                target.split('/').drop(grantPath.split('/').size)
            if (bestGrantPath == null || grantPath.length > bestGrantPath.length) {
                bestDocId = docId
                bestGrantPath = grantPath
                bestRelative = relative
            }
        }
        val docId = bestDocId ?: return null
        return docId to bestRelative
    }

    /**
     * Apakah tulis ke volume sekunder wajib lewat SAF (issue #2424):
     * sejak Android 4.4 tulis File mentah ke volume removable di luar
     * folder aplikasi ditolak platform walau WRITE_EXTERNAL_STORAGE
     * ada — satu-satunya jalan folder arbitrer adalah hibah pohon
     * SAF (yang dipakai MiXplorer tanpa root di STB pemilik).
     * Pengecualian hanya API 30+ dengan "All files access" aktif:
     * di sana tulis mentah memang diizinkan platform. Pref
     * fs_full_access di API <30 bukan izin platform, jadi tak
     * mengubah vonis. Murni agar bisa di-unit-test JVM.
     */
    fun needsSafForSecondaryWrite(sdk: Int, fullAccess: Boolean): Boolean =
        sdk < 30 || !fullAccess

    /**
     * Apakah tulis volume sekunder layak dicoba lewat MediaStore
     * kolom DATA (issue #2424): di API <29 MediaProvider menulis
     * berkas atas nama aplikasi ke path DATA yang diminta, termasuk
     * volume removable — jalan yang tak bergantung hibah SAF, yang
     * di STB pemilik terbukti kosong sama sekali (log v1.2.444:
     * "SAF grants persisted: []") walau folder dipilih ulang.
     * API 29+ kolom DATA tak lagi bisa ditulis aplikasi, jadi jalur
     * ini khusus API <29. Murni agar bisa di-unit-test JVM.
     */
    fun needsMediaStoreDataWrite(sdk: Int): Boolean = sdk < 29

    /**
     * Apakah path mentah menunjuk volume sekunder (/storage/<uuid>/...):
     * volume inilah yang tak terlihat java.io.File tanpa "All files
     * access" di Android 11+ (issue #1849). Primer (/storage/emulated/...)
     * tidak masuk — ia tetap terlihat tanpa izin itu. Dipindah ke sini
     * dari SettingsActivity (issue #1931) supaya keputusan Simpan per
     * kategori bisa diuji JVM lewat planFolderSaveFeedback.
     */
    fun isSecondaryVolumePath(raw: String): Boolean {
        // Segmen volume dinilai persis (issue #2428): bentuk lama
        // startsWith menilai "/storage/emulated" (tanpa /0) dan
        // "/storage/self/primary/..." sebagai volume sekunder,
        // padahal keduanya primer -- rantai tulis eksotis lalu
        // dicoba untuk folder primer. ".." diselesaikan leksikal
        // dulu agar segmen volume yang dinilai adalah segmen
        // sesudah traversal, bukan sebelumnya.
        val p = normalizeLexically(raw.trim())
        if (!p.startsWith("/storage/")) return false
        val volume = p.removePrefix("/storage/").substringBefore('/')
        return volume.isNotEmpty() && volume != "emulated" && volume != "self"
    }

    /** Keputusan umpan balik Simpan untuk dua kategori folder (issue #1931):
     *  [offerPermission] = tawarkan halaman izin sistem (satu kali per
     *  Simpan); [extraRowToMark]/[galleryRowToMark] = baris gagal yang
     *  harus ditandai di kategorinya (null = tak ada yang ditandai —
     *  kategori itu sah, atau gagalnya memang soal izin dan ditangani
     *  tawaran izin); [extraPermissionRow]/[galleryPermissionRow] =
     *  baris gagal yang DITAHAN selama tawaran izin (issue #1970) —
     *  bila dialog izin dibatalkan, pemanggil menandai baris ini
     *  supaya Simpan yang gagal tak hilang tanpa jejak.
     *
     *  Pengecualian Galeri (issue #2014): [galleryPermissionRow]
     *  selalu null — baris Galeri yang gagal TAK PERNAH ditahan,
     *  melainkan langsung masuk [galleryRowToMark]. Galeri gagal
     *  (createMissing=false) dengan cara yang sama persis untuk folder
     *  tak-ada/berkas dan folder yang ada tapi tak terlihat tanpa izin
     *  — java.io.File tak bisa membedakan keduanya tanpa izin itu
     *  (premis #1849) — dan izin takkan pernah memperbaiki folder
     *  Galeri yang tak ada (tak dibuat ulang). Menahannya berarti
     *  salah ketik baru ditandai sesudah Simpan kedua, sesudah dialog
     *  izin yang sia-sia. Extra tetap ditahan: mkdirs sesudah izin
     *  memang memperbaiki folder Extra yang hilang. */
    data class FolderSaveFeedback(
        val offerPermission: Boolean,
        val extraRowToMark: String?,
        val galleryRowToMark: String?,
        val extraPermissionRow: String?,
        val galleryPermissionRow: String?
    )

    /**
     * Rencana umpan balik Simpan per kategori folder (issue #1931, residu
     * #1902 lintas kategori). `failedRaw` null = kategori itu sah
     * (normalizeFolderPaths mengisi baris pertama yang gagal bila tak
     * sah). Sebab gagal dinilai PER kategori: baris gagal yang menunjuk
     * volume sekunder TANPA izin yang dibutuhkan adalah soal izin —
     * ditangani tawaran izin, bukan ditandai; baris gagal lainnya
     * (termasuk sekunder yang gagal padahal izin SUDAH ada — berarti
     * memang tak valid) selalu ditandai di kategorinya sendiri. OR
     * lintas kategori dulu membuat satu kegagalan sekunder menutupi
     * baris tak-sah di kategori lain: Simpan jatuh ke dialog izin dan
     * baris yang salah tak ditandai sama sekali.
     *
     * Sekunder saja BELUM tentu soal izin (issue #1970): path yang
     * ditolak admission walau akses penuh ADA — mis. subtree
     * `Android/` di volume sekunder (`/storage/6EC3-C749/Android/data/...`,
     * ditolak `isUserFolderPathAllowed` apa pun izinnya) — takkan
     * lolos dengan izin apa pun, jadi diklasifikasi BUKAN soal izin:
     * ditandai di kategorinya dan tak memicu dialog izin. Soal izin
     * hanyalah baris sekunder yang admission-nya LOLOS bila akses
     * penuh ada (izinlah yang kurang, mis. akar volume tanpa izin
     * atau folder yang tak terlihat tanpa izin).
     *
     * Asimetri Galeri (issue #2014): baris Galeri yang gagal karena
     * izin TIDAK ditahan — selalu ditandai langsung. Galeri
     * (createMissing=false) gagal dengan cara yang sama persis untuk
     * folder tak-ada/berkas dan folder yang ada tapi tak terlihat
     * tanpa izin, dan izin takkan pernah memperbaiki folder Galeri
     * yang tak ada. Menahannya berarti salah ketik baru ditandai
     * sesudah Simpan kedua, sesudah dialog izin yang sia-sia.
     * Dialognya tetap ditawarkan (kedua sebab tak bisa dibedakan
     * java.io.File tanpa izin itu), tetapi penandanya tak menunggu:
     * itulah satu-satunya sinyal yang benar di kedua kasus.
     * Extra tak ikut: mkdirs sesudah izin memang memperbaiki folder
     * Extra yang hilang, jadi menahannya tetap benar.
     *
     * Penilaian admission memakai path KANONIK bila pemanggil
     * menyediakannya (issue #2210): `normalizeLexically` hanya
     * menyelesaikan `.`/`..` sebagai string dan tak mengikuti symlink,
     * sementara admission di `normalizeFolderPaths` menilai
     * `canonicalPath` — jadi symlink ke `Android/` gagal admission
     * tetapi klasifikasi sebabnya (leksikal) berkata "soal izin" dan
     * dialog izin yang sia-sia ditawarkan. Kanonik dihitung pemanggil
     * di hop IO (canonicalPath adalah I/O; fungsi ini murni dan
     * dipanggil di main thread, jadi tak boleh menghitungnya sendiri).
     * Bila kanonik tak diketahui (null — canonicalPath melempar, mis.
     * folder volume sekunder yang belum terlihat tanpa "All files
     * access"), jatuh ke leksikal seperti dulu (#1849): tawaran izin
     * tetap jalan, bukan gagal toast. Tautan putus
     * (`*IsDanglingSymlink`) tak pernah soal izin: izin apa pun takkan
     * memperbaiki tautan yang targetnya tak ada — kanoniknya pun tak
     * bisa dipercaya (canonicalPath mengembalikan path tautan itu
     * sendiri, bukan target), jadi barisnya ditandai, bukan ditawari
     * dialog. */
    fun planFolderSaveFeedback(
        extraFailedRaw: String?,
        galleryFailedRaw: String?,
        needsPermission: Boolean,
        extraFailedCanonical: String? = null,
        galleryFailedCanonical: String? = null,
        extraFailedIsDanglingSymlink: Boolean = false,
        galleryFailedIsDanglingSymlink: Boolean = false
    ): FolderSaveFeedback {
        val extraPermissionCaused = extraFailedRaw != null &&
            !extraFailedIsDanglingSymlink &&
            isSecondaryVolumePath(extraFailedRaw) &&
            ServerSecurity.isUserFolderPathAllowed(
                extraFailedCanonical ?: normalizeLexically(extraFailedRaw.trim()), fullAccess = true
            )
        val galleryPermissionCaused = galleryFailedRaw != null &&
            !galleryFailedIsDanglingSymlink &&
            isSecondaryVolumePath(galleryFailedRaw) &&
            ServerSecurity.isUserFolderPathAllowed(
                galleryFailedCanonical ?: normalizeLexically(galleryFailedRaw.trim()), fullAccess = true
            )
        val offerPermission = needsPermission && (extraPermissionCaused || galleryPermissionCaused)
        val extraRowToMark = extraFailedRaw?.takeUnless { extraPermissionCaused && needsPermission }
        // (issue #2014) Galeri selalu ditandai langsung — lihat KDoc
        // di atas; galleryPermissionRow karenanya selalu null.
        val galleryRowToMark = galleryFailedRaw
        val extraPermissionRow = extraFailedRaw?.takeIf { extraPermissionCaused && needsPermission }
        val galleryPermissionRow: String? = null
        return FolderSaveFeedback(
            offerPermission, extraRowToMark, galleryRowToMark,
            extraPermissionRow, galleryPermissionRow
        )
    }
}
