package com.tasirin.httpdownloadmanager.util

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.provider.DocumentsContract
import android.provider.MediaStore
import androidx.core.net.toUri
import androidx.documentfile.provider.DocumentFile
import com.tasirin.httpdownloadmanager.App
import com.tasirin.httpdownloadmanager.data.DownloadItem
import com.tasirin.httpdownloadmanager.data.DownloadState
import com.tasirin.httpdownloadmanager.download.buangSufiksEkstensi
import com.tasirin.httpdownloadmanager.remote.ServerSecurity
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.io.BufferedOutputStream
import java.io.FilterOutputStream
import java.io.OutputStream

class FileSaver(context: Context) {
    private val appContext = context.applicationContext
    private val downloadDir = File(appContext.filesDir, "downloads").apply { mkdirs() }

    /** URI folder kustom dibaca fresh tiap publish: user bisa ganti folder di
     *  Settings tanpa restart proses (field val sekali-init akan basi). */
    private fun customFolderUri(): Uri? = StoragePrefs.getFolderUri(appContext)

    data class PublishResult(
        val contentUri: String? = null,
        val filePath: String? = null,
        val fileName: String? = null,
        // Penanda diisi organizeByType bila berkas sungguh berpindah folder:
        // perpindahan MediaStore tak mengubah contentUri maupun filePath,
        // jadi tanpa penanda ini pemanggil tak bisa tahu (issue #677).
        val moved: Boolean = false,
        // Penanda jatuh ke lokasi lain (#1643): berkas terbit BUKAN di
        // tujuan yang diminta (folder kustom/teks/MediaStore/publik
        // gagal, kaskade jatuh ke langkah berikutnya). Perilaku #470
        // tetap: unduhan tetap terbit, bukan gagal di garis finis —
        // tetapi pengguna wajib diberitahu lewat item + notifikasi,
        // bukan diam-diam.
        val fellBack: Boolean = false,
        // Kanonikal INDUK saat publish (issue #2231, residu #2200):
        // jangkar tepercaya rantai publish -> verify -> organize/delete.
        // Tanpa ini tiap langkah menangkap kanonikal segar — bila induk
        // sudah ditukar symlink sebelum langkah itu, tangkapan segar
        // menunjuk folder korban dan pasca-cek lolos tautologis.
        // Hanya terisi untuk hasil ber-filePath (jalur berkas polos);
        // hasil MediaStore/SAF (contentUri saja) tetap null.
        val parentCanon: String? = null,
        // Penanda pindah tak-sempurna (issue #2232, padanan
        // `MOVED_SOURCE_LEFT` jalur remote): sumber masih ada sesudah
        // pindah (duplikat diam-diam) dan/atau sidecar checksum gagal
        // tersalin (verifikasi hilang). Tanpa ini pemanggil hanya bisa
        // melihat `result != null` dan melaporkannya sebagai sukses
        // penuh — seperti `fellBack`/`moved` di atas.
        val sourceLeft: Boolean = false,
        val sidecarFailed: Boolean = false
    )

    /** Writer sekali-pakai terlacak (issue #2429): saveStream
     *  membungkus body upload dengan ini supaya rute/kaskade bisa
     *  membedakan kegagalan SEBELUM writer terkonsumsi (boleh
     *  jatuh ke rute berikut) dari kegagalan di tengah tulis
     *  (wajib berhenti dan melempar sebab aslinya -- dulu sebab
     *  itu ditelan jadi null lalu rute berikut menabrak penjaga
     *  "already consumed" yang menutupi sebab asli). Writer
     *  publish dari berkas .part tidak dibungkus: ia bisa diputar
     *  ulang, jadi kegagalan rute mana pun boleh jatuh lanjut. */
    private class TrackedWriter(
        private val delegate: (OutputStream) -> Unit
    ) : (OutputStream) -> Unit {
        @Volatile var consumed: Boolean = false
            private set

        override fun invoke(out: OutputStream) {
            if (consumed) {
                throw IOException(
                    "Upload stream already consumed; refusing to publish a truncated file"
                )
            }
            consumed = true
            delegate(out)
        }
    }

    /** True bila [writer] sekali-pakai dan sudah terkonsumsi. */
    private fun writerConsumed(writer: (OutputStream) -> Unit): Boolean =
        writer is TrackedWriter && writer.consumed

    /** Nama berkas partial untuk [fileName] (+ segmen): sumber tunggal
     *  bentuk nama "<nama>.part" / "<nama>.part.<idx>". */
    private fun partialName(fileName: String, segment: Int? = null): String {
        val cleanName = FileNames.safe(fileName)
        val suffix = if (segment != null) ".part.$segment" else ".part"
        return "$cleanName$suffix"
    }

    /** Partial INTERNAL untuk berkas bernama [fileName]: dipakai temp
     *  scratch jalur adaptif (video/audio/muxed) yang memang selalu
     *  internal — BUKAN partial unduhan item. Partial unduhan memakai
     *  [partialFile] sadar-item di bawah. */
    fun partialFile(fileName: String, segment: Int? = null): File =
        File(downloadDir, partialName(fileName, segment))

    /** Folder partial unduhan [item] (perintah owner 2026-12-05):
     *  folder tujuan item bila tujuannya berakhir sebagai berkas polos
     *  di folder ber-path asli (lihat partialFolderFor); internal untuk
     *  tujuan SAF/MediaStore/internal. Lengket per item: .part internal
     *  yang sudah ada tetap dipakai sampai item selesai/dihapus bila
     *  .part di folder tujuan belum ada — resume unduhan warisan tak
     *  putus dan byte lama tak dipindah/digandakan. Folder tujuan yang
     *  tak bisa dipakai tulis jatuh ke internal agar unduhan tetap
     *  jalan; publish di garis finis tetap penentu tujuan akhir dan
     *  menangani partial lintas direktori. */
    fun partialDir(item: DownloadItem): File = resolvePartialDir(item, create = true)

    /** Varian baca-saja [partialDir]: tanpa membuat folder dan tanpa
     *  menilai bisa-tulis — untuk sapuan yatim dan statistik ruang,
     *  yang tak boleh menimbulkan efek samping di folder pengguna. */
    private fun partialDirReadOnly(item: DownloadItem): File =
        resolvePartialDir(item, create = false)

    /** Path folder tujuan .part [item] menurut representasi
     *  tujuannya, atau null bila .part tetap internal. */
    private fun partialDestPath(item: DownloadItem): String? = partialFolderFor(
        folderPath = item.folderPath,
        destination = item.destination,
        customFolderConfigured = customFolderUri() != null,
        textFolder = StoragePrefs.getTextFolder(appContext),
        sdkInt = Build.VERSION.SDK_INT,
        allFilesAccess = allFilesAccessGranted(),
        publicDownloadDir = publicDownloadDirPath()
    )

    private fun resolvePartialDir(item: DownloadItem, create: Boolean): File {
        val destPath = partialDestPath(item) ?: return downloadDir
        // Folder tujuan yang komponen INDUK-nya symlink (#1948): cek
        // lama hanya lstat komponen akhir (isPlantedSymlink), jadi
        // induk yang diganti tautan ke luar root lolos dan byte .part
        // mendarat di folder korban. Samakan dengan semua jalur tulis
        // lain (pola #1639): kanonikkan segar terhadap
        // canonicalWriteRoots — symlink di tiap leluhur ikut terurai —
        // dan jatuh ke internal bila kanoniknya di luar root (unduhan
        // tetap jalan; publish di garis finis tetap penentu tujuan
        // akhir). Varian tulis memakai preparedWriteDir (kanonikkan,
        // buat bila belum ada, kanonikkan + validasi ulang); varian
        // baca-saja memakai validatedWriteDir tanpa membuat folder.
        var destDir = if (create) {
            preparedWriteDir(File(destPath)) ?: run {
                // Folder tujuan BARU di volume sekunder (issue
                // #2431): preparedWriteDir gagal membuat foldernya
                // mentah di volume tak-writable dan dulu langsung
                // jatuh ke internal, sehingga .part unduhan besar
                // tetap makan ruang internal. Folder aplikasi pada
                // volume yang sama tetap dipakai selama folder
                // tujuan lolos gerbang rantai sekunder; publish di
                // garis finis yang membuat folder tujuannya.
                if (secondaryChainFolder(destPath) != null) {
                    secondaryAppPartialDir(destPath, create = true)
                } else {
                    null
                }
            } ?: return downloadDir
        } else {
            validatedWriteDir(File(destPath)) ?: run {
                // Cerminkan cabang tulis (issue #2580): folder tujuan
                // yang keluar dari root tulis saat ini tetapi lolos
                // gerbang rantai sekunder menyelesaikan ke folder
                // aplikasi SSD yang sama, bukan langsung internal --
                // penjaga ruang baca-saja wajib menilai volume tempat
                // .part item benar-benar hidup.
                if (secondaryChainFolder(destPath) != null) {
                    secondaryAppPartialDir(destPath, create = false)
                } else {
                    null
                }
            } ?: return downloadDir
        }
        if (create && (!destDir.isDirectory || !destDir.canWrite())) {
            // Folder tujuan volume sekunder tak bisa ditulis mentah
            // (issue #2424): .part ditaruh di folder aplikasi pada
            // volume yang sama, yang selalu bisa ditulis, supaya
            // unduhan besar tak makan ruang internal sebelum publish
            // memindahkannya ke folder tujuan lewat MediaStore.
            destDir = secondaryAppPartialDir(destPath, create = true)
                ?: return downloadDir
        } else if (!create && VolumePaths.isSecondaryVolumePath(destPath) &&
            !File(destPath).canWrite()
        ) {
            // Varian baca-saja wajib menyelesaikan direktori yang
            // sama dengan varian tulis, tanpa membuat folder.
            destDir = secondaryAppPartialDir(destPath, create = false)
                ?: return downloadDir
        }
        val name = FileNames.safe(item.fileName)
        // Kelengketan warisan memeriksa .part gabungan DAN segmen
        // (issue #2287): item bersegmen warisan hanya punya
        // .part.N di internal — cek gabungan saja membuatnya
        // pindah ke folder tujuan dan progres segmen yatim.
        // Keberadaan saja tak cukup di folder luar (issue #2749):
        // .part ASING senama yang ditinggalkan aplikasi lain dulu
        // membuat resolver memilih folder itu justru karena berkas
        // asingnya ada, lalu engine menghapus/memangkas/menumpangi
        // byte asing itu. Hanya .part yang klaimnya tercatat
        // (atau internal privat) yang dihitung milik item ini.
        val claimedPartials = StoragePrefs
            .externalStagingClaimEntries(appContext)
            .map(::stagingClaimKey).toSet()
        fun anyPartialExists(dir: File): Boolean {
            val names = buildList {
                add("$name.part")
                item.segments.forEach { add("$name.part.${it.index}") }
            }
            return names.any { partialName ->
                val f = File(dir, partialName)
                f.exists() && shouldAdoptExistingPartial(
                    exists = true,
                    claimed = isPathClaimed(f.absolutePath, claimedPartials),
                    isInternal = dir == downloadDir
                )
            }
        }
        // Kelengketan folder aplikasi SSD (issue #2427): keadaan
        // tulis bisa berubah di tengah umur item (izin baru
        // diberikan/dicabut, hibah SAF datang) sehingga folder
        // tujuan kini bisa/tak bisa ditulis mentah dan resolver
        // memilih folder lain -- .part yang sudah ada di folder
        // aplikasi volume yang sama wajib tetap ditemukan, bukan
        // mengulang dari nol dan mengyatimkan progres lama.
        val appDir = secondaryAppPartialDir(destPath, create = false)
            ?.takeIf { it.absolutePath != destDir.absolutePath }
        val resolved = resolvePartialFolder(
            destFolder = destDir.absolutePath,
            destUnifiedExists = anyPartialExists(destDir),
            internalUnifiedExists = anyPartialExists(downloadDir),
            appFolder = appDir?.absolutePath,
            appUnifiedExists = appDir?.let { anyPartialExists(it) } ?: false
        )
        return resolved?.let { File(it) } ?: downloadDir
    }

    /**
     * Folder aplikasi pada volume sekunder tujuan (issue #2424):
     * `/storage/<volume>/Android/data/<paket>/files`, satu-satunya
     * folder volume removable yang selalu bisa ditulis mentah.
     * Null bila tujuan bukan volume sekunder atau foldernya tak
     * bisa dipakai tulis.
     */
    private fun secondaryAppPartialDir(destPath: String, create: Boolean): File? {
        // Segmen volume dari path ternormalisasi (issue #2544):
        // bentuk mentah ber-.. tak boleh menghasilkan folder
        // aplikasi di luar volume tujuan.
        val dirPath = secondaryAppDirPath(destPath, appContext.packageName)
            ?: return null
        val dir = File(dirPath)
        val volumeRoot = File(dirPath).parentFile?.parentFile
            ?.parentFile?.parentFile ?: return null
        val segments = listOf(
            "Android", "data", appContext.packageName, "files"
        )
        if (create) {
            // Buat segmen demi segmen; komponen symlink yang
            // ditanam di volume ext4 adopsi ditolak, bukan diikuti
            // ke folder korban (issue #2544).
            if (!ensureDirSegments(volumeRoot, segments)) return null
            if (!dir.isDirectory || !dir.canWrite()) return null
        } else {
            // Varian baca-saja (issue #2622): path turunan tetap
            // dikembalikan walau folder aplikasi belum pernah dibuat
            // -- cabang tulis akan membuatnya dan menaruh .part di
            // volume itu, jadi penjaga ruang wajib menilai volume
            // SSD sejak unduhan pertama, bukan jatuh ke internal.
            // statFsAvailableBytes naik ke induk yang ada untuk
            // StatFs-nya. Komponen yang SUDAH ada tetap divonis:
            // symlink tertanam atau berkas penghalang menolak,
            // karena cabang tulis pun gagal di sana.
            var current = volumeRoot
            for (segment in segments) {
                current = File(current, segment)
                if (isPlantedSymlink(current)) return null
                if (current.exists() && !current.isDirectory) return null
            }
        }
        return dir
    }

    @Suppress("DEPRECATION")
    private fun publicDownloadDirPath(): String =
        Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS).absolutePath

    /** "Akses semua file" (MANAGE_EXTERNAL_STORAGE) sudah diberikan
     *  pengguna: hanya ada di API 30+, dinilai lewat
     *  [Permissions.needsAllFilesAccess] agar jalur cek izinnya tunggal
     *  — jangan menduplikasi cek isExternalStorageManager di sini.
     *  API 29 selalu false: di sana publish Download publik selalu
     *  lewat MediaStore dan manifest tak meminta
     *  requestLegacyExternalStorage, jadi tak ada jalur path-polos
     *  yang bisa dicerminkan resolver. */
    private fun allFilesAccessGranted(): Boolean =
        Build.VERSION.SDK_INT >= 30 && !Permissions.needsAllFilesAccess(appContext)

    /** Partial unduhan milik [item] di folder hasil [partialDir]. Bila
     *  foldernya di luar internal, kepemilikan berkas dicatat sebagai
     *  klaim staging eksternal (pola #1682) agar sapuan folder luar dan
     *  penghapusan item hanya menyentuh .part milik aplikasi ini —
     *  berkas .part asing senama di folder pengguna tak pernah tercatat. */
    fun partialFile(item: DownloadItem, segment: Int? = null): File =
        partialFile(item, item.fileName, segment)

    fun partialFile(item: DownloadItem, fileName: String, segment: Int? = null): File {
        val dir = partialDir(item)
        val file = File(dir, partialName(fileName, segment))
        if (dir != downloadDir) {
            // Klaim hanya untuk .part yang belum ada (akan kita
            // buat) atau yang klaimnya sudah tercatat (issue
            // #2286): menghitung path saja dulu mencatat .part
            // ASING senama yang sudah ada di folder pengguna
            // sebagai milik aplikasi, sehingga sapuan/penghapusan
            // item ikut menghapus berkas asing itu.
            val alreadyClaimed = isPathClaimed(
                file.absolutePath,
                StoragePrefs.externalStagingClaimEntries(appContext)
                    .map(::stagingClaimKey)
            )
            if (!shouldAdoptExistingPartial(
                    exists = file.exists(),
                    claimed = alreadyClaimed,
                    isInternal = false
                )
            ) {
                // .part asing senama di folder tujuan (issue
                // #2749): jangan kembalikan untuk ditulis -- engine
                // menyelaraskannya ke catatan byte item (hapus /
                // pangkas / tumpangi byte asing lalu terbit korup).
                // Jatuh ke partial internal privat; berkas asing
                // utuh dan tak pernah tercatat sebagai milik kita.
                return File(downloadDir, partialName(fileName, segment))
            }
            if (alreadyClaimed || !file.exists()) {
                // Gagal catat tak membatalkan unduhan (issue
                // #2682): partial adalah data pengguna, klaim di
                // memori + coba ulang kunci kotor tetap melindungi
                // selama proses hidup; vonisnya berjejak di log.
                if (!StoragePrefs.noteExternalStagingClaim(
                        appContext, file.absolutePath
                    )
                ) {
                    App.logEvent(
                        "STORAGE partial claim unrecorded; download continues"
                    )
                }
            }
        }
        return file
    }

    fun partialFiles(item: DownloadItem): List<File> {
        // Basis .part selalu ikut: item segmen yang jatuh ke single-stream
        // (fallback saat Range ditolak) menulis ke .part tanpa sufiks — tanpa
        // ini deleteFiles menyisakan yatim sampai sapuan orphan 2 jam.
        val names = buildList {
            add(partialName(item.fileName))
            item.segments.forEach { add(partialName(item.fileName, it.index)) }
        }
        // Salinan internal selalu ikut: downloadDir privat aplikasi, jadi
        // berkas senama di sana pasti milik aplikasi (termasuk .part
        // lengket warisan pra-fitur folder tujuan).
        val files = names.mapTo(mutableListOf()) { File(downloadDir, it) }
        // Semua direktori kandidat resolver (issue #2427, pola
        // perlindungan sapuan): .part bisa tertinggal di folder
        // tujuan ATAU folder aplikasi SSD sesudah keadaan tulis
        // berubah -- menghapus item wajib menyentuh keduanya, bukan
        // hanya resolusi terkini.
        val candidateDirs = buildSet {
            add(partialDirReadOnly(item))
            partialDestPath(item)?.let { dest ->
                add(File(dest))
                secondaryAppPartialDir(dest, create = false)?.let { add(it) }
            }
        }
        val claims = StoragePrefs.externalStagingClaimEntries(appContext)
            .map(::stagingClaimKey).toSet()
        candidateDirs.forEach { dir ->
            if (dir == downloadDir) return@forEach
            // Folder luar milik pengguna: hanya .part yang klaimnya
            // tercatat sebagai milik aplikasi yang boleh dihapus
            // (pola #1682) -- .part asing senama tak pernah tercatat.
            names.forEach { name ->
                val f = File(dir, name)
                // Issue #2873: klaim dinilai sadar-kapital-FAT --
                // ejaan klaim bisa beda kapital dari nama item kini.
                // Issue #2937: string path yang cocok klaim tak
                // cukup -- folder tujuan yang sesudah klaim dicatat
                // ditukar symlink ke folder lain membuat path yang
                // sama menunjuk .part senama milik korban. Induk
                // kanonikal segar wajib masih direktori klaim itu.
                val claim = matchingClaim(f.absolutePath, claims)
                // Tanpa klaim tercatat berkas tak pernah masuk
                // daftar hapus (issue #3027): cap ubah sesudah
                // item ditambah + ukuran di bawah total tak
                // mengikat .part ke item ini -- .part asing
                // senama yang dibuat kapan pun sesudahnya lolos
                // bukti itu. Klaim hidup dilindungi dari eviksi
                // plafon di sisi pencatatan (issue #3009/#3028),
                // bukan ditebak ulang di sisi hapus.
                if (claim != null && partialDirStillClaimed(dir, claim) &&
                    f !in files
                ) {
                    files.add(f)
                }
            }
        }
        return files
    }

    /** Hapus partial [item] dengan verifikasi ulang induk tepat
     *  sebelum tiap delete (issue #2937): partialFiles menilai
     *  saat daftar disusun, tetapi penukaran symlink di antara
     *  penyusunan dan penghapusan tetap bisa mengalihkan hapus
     *  ke .part senama folder korban -- pola dirStillCanonical
     *  jalur hapus terbitan. Salinan internal privat aplikasi
     *  dihapus langsung; berkas luar wajib klaimnya cocok DAN
     *  induk kanonikal segarnya masih direktori klaim itu. */
    fun deletePartialFiles(item: DownloadItem) {
        val claims = StoragePrefs.externalStagingClaimEntries(appContext)
            .map(::stagingClaimKey).toSet()
        partialFiles(item).forEach { f ->
            val parent = f.parentFile
            if (parent == null || parent == downloadDir) {
                runCatching { f.delete() }
                return@forEach
            }
            // Hanya klaim tercatat yang boleh dihapus di folder
            // luar (issue #3027); tanpa klaim berkas dinilai
            // asing dan utuh, sejajar partialFiles.
            val claim = matchingClaim(f.absolutePath, claims)
            if (claim != null && partialDirStillClaimed(parent, claim)) {
                runCatching { f.delete() }
            }
        }
    }

    /** Hapus .part sumber sesudah salinan publish tuntas (issue
     *  #3030): salinan MediaStore/SAF/sekunder bisa berjalan lama
     *  dan induk .part eksternal yang ditukar symlink selama salin
     *  membuat delete() berbasis string path mendarat di .part
     *  senama folder korban. Internal privat aplikasi selalu
     *  milik kita; di folder luar hanya klaim tercatat yang
     *  induknya masih direktori klaim itu yang boleh dihapus
     *  (pola deletePartialFiles #2937). Tanpa jangkar itu .part
     *  dibiarkan untuk sapuan klaim tercatat. */
    private fun deletePartialAfterPublish(partial: File) {
        val parent = partial.parentFile ?: return
        if (parent.absolutePath == downloadDir.absolutePath) {
            runCatching { partial.delete() }
            return
        }
        val claims = StoragePrefs.externalStagingClaimEntries(appContext)
            .map(::stagingClaimKey).toSet()
        val claim = matchingClaim(partial.absolutePath, claims)
        if (claim != null && partialDirStillClaimed(parent, claim)) {
            runCatching { partial.delete() }
        }
    }

    companion object {
        /** Alasan kegagalan percobaan tulis volume sekunder terakhir
         *  (issue #2424), dibaca HttpControlServer untuk log server:
         *  logcat tak bisa dikirim pemilik, jadi sebab insert
         *  MediaStore/provider ditolak wajib sampai ke ekspor log. */
        @Volatile
        var lastSecondaryWriteDiagnostics: List<String> = emptyList()
            private set

        private val secondaryDiagnostics = mutableListOf<String>()

        @Synchronized
        fun noteSecondaryDiagnostic(message: String) {
            // Redaksi di SUMBER (issue #2683): pesan mentah memuat
            // path + nama berkas + UUID volume, dan buffer ini
            // mengalir ke log realtime DAN ekspor log (yang memang
            // dirancang dikirim ke pihak lain) -- redaksi hanya
            // saat laporan disusun membiarkan jalur realtime dan
            // log HttpControlServer bocor apa adanya. Bentuk
            // tersamar idempoten terhadap redaksi laporan.
            val safe = redactDiagnosticText(message)
            secondaryDiagnostics += safe
            if (secondaryDiagnostics.size > 8) {
                secondaryDiagnostics.removeAt(0)
            }
            lastSecondaryWriteDiagnostics = secondaryDiagnostics.toList()
            // Realtime juga (issue #2424): percobaan tulis SSD
            // terlihat di log server saat itu juga, bukan hanya
            // ringkasan sesudah finalisasi gagal.
            com.tasirin.httpdownloadmanager.App.logEvent("STORAGE $safe")
        }

        /** Nama staging SAF yang SEDANG ditulis (issue #1249):
         *  sapuan yatim wajib melewatinya — salinan raksasa sah bisa
         *  berjalan lebih lama dari ambang umur sapuan 2 jam, dan
         *  penjaga nama+umur saja tak bisa membedakannya dari yatim.
         *  Di companion agar lintas instance FileSaver. Kunci berbentuk
         *  "<uri pohon>|<nama staging>" (issue #1271): nama staging hanya
         *  unik per direktori, jadi kunci nama polos menghalangi sapuan
         *  yatim senama di pohon/subfolder lain. */
        private val inFlightStagingNames =
            java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

        /** URI baris MediaStore IS_PENDING yang SEDANG ditulis
         *  proses ini (issue #3040): perlindungan tulis aktif
         *  sapuan pending dulu hanya cap waktu segar berkala,
         *  jadi cap yang terlanjur jauh di masa depan (jam sempat
         *  maju >24 jam saat penulis menyegarkan catatan lalu
         *  dikoreksi mundur) membuat claimSweepDue langsung jatuh
         *  tempo dan sapuan menghapus baris yang sedang ditulis.
         *  Registri in-flight adalah pembandingnya, sejajar
         *  inFlightStagingNames; proses mati mengosongkannya
         *  sehingga yatim sungguhan tetap tersapu. Set concurrent
         *  via newSetFromMap agar aman API 23. */
        private val inFlightPendingMediaStoreRows: MutableSet<String> =
            java.util.Collections.newSetFromMap(
                java.util.concurrent.ConcurrentHashMap<String, Boolean>()
            )

        /** Penghitung rotasi sapuan SAF (issue #1269): digeser tiap
         *  sapuan agar cap kunjungan tak selalu menghabiskan jatah di
         *  irisan pohon yang sama. */
        @Volatile private var sweepRotation = 0

        /** Benarkah [relativePath] berada di area unduhan bawaan
         *  "Download"? (murni, issue #1500): segmen path PERTAMA harus
         *  persis "Download" — perbandingan startsWith pada string
         *  utuh keliru menilai folder kustom seperti "Downloads/X"
         *  atau "DownloadSaya/X" sebagai area bawaan. */
        internal fun isDefaultDownloadArea(relativePath: String): Boolean =
            relativePath.trim('/').trim().split('/').firstOrNull()
                ?.equals("Download", ignoreCase = true) == true

        private val MERGE_LOCKS = Array(8) { Any() }
        private val WHITESPACE_RE = Regex("\\s+")
        /** Buffer salin 64KB: default copyTo 8KB lambat ~8x syscall untuk file GB. */
        private const val IO_BUF = 64 * 1024
    }

    private fun mergeLockFor(key: String): Any =
        // Kunci dilipat kapitalnya (issue #2930): nama yang hanya
        // beda kapital adalah berkas yang sama di FAT/exFAT, jadi
        // klaim/merge-nya wajib seember kunci yang sama.
        MERGE_LOCKS[
            (key.lowercase(java.util.Locale.ROOT).hashCode() and
                Int.MAX_VALUE) % MERGE_LOCKS.size
        ]

    /** Jalankan [block] sambil memegang kunci klaim nama MediaStore
     *  untuk [fileName] — kunci striped statis yang sama dengan yang
     *  dipakai saveToMediaStore, supaya klaim nama dari jalur lain
     *  (mis. pindah berkas server) ikut terserialisasi terhadap
     *  terbitan unduhan (issue #644). */
    internal fun <T> withMediaStoreClaimLock(fileName: String, block: () -> T): T =
        synchronized(mergeLockFor(FileNames.safe(fileName))) { block() }

    /** Root di-canonical SEGAR untuk validasi tulis (#1639): dibaca tiap
     *  tulis supaya perubahan settings (cabut full access, ganti folder
     *  teks/ekstra) langsung berlaku — bukan snapshot admission. */
    private fun canonicalWriteRoots(): List<String> =
        ServerSecurity.canonicalRootPaths(ServerSecurity.allowedFsRoots(appContext))

    /** Direktori [dir] yang SUDAH divalidasi ulang saat tulis (#1639):
     *  di-kanonikkan segar (symlink di tiap leluhur ikut terurai) lalu
     *  dipastikan di dalam root yang diizinkan SAAT INI. Mengembalikan
     *  direktori kanonikalnya bila lolos, null bila di luar root atau
     *  tak bisa di-canonical (fail-closed). Validasi admission menilai
     *  folder TERSIMPAN menit/jam lalu; sejak itu aplikasi lain bisa
     *  mengganti folder itu dengan symlink ke luar root — tanpa cek
     *  ulang ini byte unduhan/upload mendarat di luar root. */
    private fun validatedWriteDir(dir: File): File? {
        val canon = runCatching { dir.canonicalFile }.getOrNull() ?: return null
        return if (ServerSecurity.isCanonicalAllowed(canon.absolutePath, canonicalWriteRoots())) canon
        else null
    }

    /** Direktori tulis siap pakai (#1639): kanonikkan + validasi, buat
     *  bila belum ada, lalu kanonikkan + validasi ULANG — symlink yang
     *  ditanam di antara pembuatan dan tulis tetap tertangkap karena
     *  kanonikal dibaca segar. Null bila di luar root pada cek mana pun
     *  atau tak bisa dibuat. Mengembalikan direktori kanonikalnya. */
    private fun preparedWriteDir(raw: File): File? {
        val first = validatedWriteDir(raw) ?: return null
        if (!first.isDirectory && !first.mkdirs()) return null
        if (!first.isDirectory) return null
        return validatedWriteDir(first)
    }

    /** Relative path MediaStore yang SUDAH divalidasi ulang saat tulis
     *  (#1639): aturan yang SAMA dengan admission (HttpControlServer) —
     *  tolak segmen `..`/backslash, dan tanpa full access wajib berada
     *  di bawah root. Tanpa ini relativePath tersimpan (mis. berisi
     *  `..`) diteruskan mentah ke RELATIVE_PATH dan lolos hanya karena
     *  admission pernah menahannya. */
    private fun isValidatedMediaRelative(relative: String): Boolean {
        val roots = canonicalWriteRoots()
        if (!ServerSecurity.isRemoteDestinationAllowedFast("m:$relative", roots)) return false
        return ServerSecurity.isMediaStorePathAllowedFast(
            relative, roots, Permissions.hasFullAccess(appContext)
        )
    }

    fun publishToPath(partial: File, fileName: String, folder: String): PublishResult? {
        val clean = folder.trim()
        // Bentuk MediaStore m:<relPath> — diterima validator server dan
        // ditangani jalur upload saveStream, tetapi dulu lolos mentah ke
        // File() di bawah sehingga publish selalu gagal sesudah unduhan
        // 100% (issue #450). Terbitkan lewat saveToMediaStore dengan
        // relative path dari folderPath; kolom RELATIVE_PATH/IS_PENDING
        // hanya ada di API 29+. Di API 23-28 samakan dengan saveStream
        // (issue #470): jatuh ke dir publik/internal agar unduhan tetap
        // terbit (folder relatif m: diabaikan, kompromi yang sama
        // seperti upload), bukan gagal di garis finis dengan pesan
        // folder tak valid.
        if (clean.startsWith("m:")) {
            // Jatuh ke publik di API <29 (#1643): m: yang diminta tak bisa
            // dipenuhi, sama seperti kompromi #470 di saveStream.
            if (Build.VERSION.SDK_INT < 29) return publishToPublicDir(partial, fileName).copy(fellBack = true)
            val relative = clean.removePrefix("m:").trim().trim('/')
            // Validasi-ulang saat tulis (#1639): segmen `..` tersimpan
            // tak boleh lolos ke RELATIVE_PATH.
            if (!isValidatedMediaRelative(relative)) return null
            val published = runCatching {
                val result = saveToMediaStore(fileName, relative.ifEmpty { null }) { out ->
                    // Baca .part TANPA mengikuti symlink (#1947).
                    openNoFollowInput(partial).use { it.copyTo(out, IO_BUF) }
                }
                deletePartialAfterPublish(partial)
                result
            }.getOrNull()
            // Sama seperti publishToMediaStore (issue #548).
            if (published != null) MediaLibrary.invalidateScanCache()
            return published
        }
        // Folder tujuan volume sekunder (issue #2424): terbitkan
        // lewat hibah pohon SAF yang menaunginya bila tulis mentah
        // tak diizinkan platform; gagal SAF jatuh ke jalur mentah.
        val rawFolder = dirForFolderPath(clean)?.absolutePath
        if (rawFolder != null) {
            safTreeForFolder(rawFolder)?.let { tree ->
                publishToCustomTree(partial, fileName, tree)?.let { return it }
            }
            writeSecondaryVolume(rawFolder, fileName) { out ->
                openNoFollowInput(partial).use { it.copyTo(out, IO_BUF) }
            }?.let {
                deletePartialAfterPublish(partial)
                return it
            }
        }
        // Bentuk f:<path> dan path absolut polos: selesaikan lewat helper
        // bersama agar publish menilai folder yang sama dengan pemeriksa
        // ruang (statFsDirForFolderPath) dan sapuan yatim.
        // Validasi-ulang saat tulis (#1639): folder tersimpan bisa sudah
        // diganti symlink ke luar root sesudah admission.
        val dir = preparedWriteDir(dirForFolderPath(clean) ?: return null) ?: return null
        return runCatching {
            publishFileIntoDir(partial, dir, fileName)
        }.getOrNull()
    }

    fun publish(partial: File, fileName: String, destination: String? = null): PublishResult {
        when (destination) {
            "download" -> {
                return if (Build.VERSION.SDK_INT >= 29) {
                    publishToMediaStore(partial, fileName)
                } else {
                    publishToPublicDir(partial, fileName)
                }
            }
            "internal" -> return publishToInternal(partial, fileName)
        }
        // Kaskade tujuan (#1643): folder kustom -> folder teks ->
        // MediaStore/publik. Tujuan yang DIMINTA adalah langkah pertama
        // yang terkonfigurasi; hasil dari langkah berikutnya berarti
        // tujuan itu gagal dan berkas mendarat di tempat lain — ditandai
        // fellBack agar pengguna diberitahu. Perilaku #470 tetap: unduhan
        // tetap terbit, bukan gagal di garis finis.
        val folderUri = customFolderUri()
        var customFailed = false
        if (folderUri != null) {
            val result = publishToCustomFolder(partial, fileName, folderUri)
            if (result != null) return result
            customFailed = true
        }
        val textFolder = StoragePrefs.getTextFolder(appContext)
        var textFailed = false
        if (textFolder != null) {
            val result = publishToTextFolder(partial, fileName, textFolder)
            if (result != null) {
                return result.copy(
                    fellBack = publishCascadeFellBack(customFailed, false, result.fellBack)
                )
            }
            textFailed = true
        }
        val last = if (Build.VERSION.SDK_INT >= 29) {
            publishToMediaStore(partial, fileName)
        } else {
            publishToPublicDir(partial, fileName)
        }
        return last.copy(
            fellBack = publishCascadeFellBack(customFailed, textFailed, last.fellBack)
        )
    }

    fun saveStream(
        fileName: String,
        destination: String = "",
        folderPath: String = "",
        writerMentah: (OutputStream) -> Unit
    ): PublishResult {
        // Writer sekali-pakai (issue #2267): body upload terkonsumsi
        // pada panggilan pertama; kaskade fallback yang memanggilnya
        // lagi menerbitkan berkas 0 byte/terpotong sebagai sukses
        // (chunked langsung EOF). Panggilan kedua wajib gagal jujur.
        val writer: (OutputStream) -> Unit = TrackedWriter(writerMentah)
        val cleanFolder = folderPath.trim().removePrefix("f:")
        if (cleanFolder.isNotBlank()) {
            if (cleanFolder.startsWith("m:")) {
                // Kolom IS_PENDING/RELATIVE_PATH dan koleksi Downloads hanya
                // ada di API 29+: di Android 6-9 insert MediaStore bisa gagal,
                // jadi fallback ke dir publik/internal seperti tujuan download.
                if (Build.VERSION.SDK_INT >= 29) {
                    // Validasi-ulang saat tulis (#1639): segmen `..`
                    // tersimpan tak boleh lolos ke RELATIVE_PATH.
                    // #2367: normalkan seperti publishToPath —
                    // relative mentah kosong/ber-spasi menghasilkan
                    // RELATIVE_PATH="/" atau folder ber-spasi.
                    val relative = cleanFolder.substring(2).trim().trim('/')
                    if (!isValidatedMediaRelative(relative)) {
                        throw IOException("Destination folder is invalid or not writable: $cleanFolder")
                    }
                    return saveToMediaStore(fileName, relative.ifEmpty { null }, writer)
                }
                // Jatuh ke publik/internal di API <29 (#1643): m: yang
                // diminta tak bisa dipenuhi (kompromi #470 yang sama
                // seperti publishToPath di atas).
                writePublicDir(fileName, writer)?.let { return it.copy(fellBack = true) }
                return writeInternal(fileName, writer).copy(fellBack = true)
            }
            // Volume sekunder tanpa izin tulis mentah platform
            // (issue #2424): tulis lewat hibah pohon SAF yang
            // menaungi folder ini bila ada; writer sekali-pakai
            // dijaga penjaga di kepala saveStream.
            safTreeForFolder(cleanFolder)?.let { tree ->
                writeCustomFolderTree(fileName, tree, writer)?.let { return it }
            }
            // Tanpa hibah SAF di API <29 (issue #2424): MediaProvider
            // menuliskan berkasnya ke folder volume sekunder.
            writeSecondaryVolume(cleanFolder, fileName, writer)?.let { return it }
            // Validasi-ulang saat tulis (#1639): folder tersimpan bisa
            // sudah diganti symlink ke luar root sesudah admission.
            val dir = preparedWriteDir(File(cleanFolder))
                ?: throw IOException("Destination folder is invalid or not writable: $cleanFolder")
            return writePlainFileStaged(dir, fileName, writer)
        }
        when (destination) {
            "internal" -> return writeInternal(fileName, writer)
            "download" -> {
                if (Build.VERSION.SDK_INT >= 29) return saveToMediaStore(fileName, null, writer)
                writePublicDir(fileName, writer)?.let { return it }
                // Jatuh ke internal (#1643): Downloads yang diminta gagal.
                return writeInternal(fileName, writer).copy(fellBack = true)
            }
        }
        // Kaskade yang sama dengan publish() (#1643): folder kustom ->
        // folder teks -> MediaStore/publik. Tujuan yang DIMINTA adalah
        // langkah pertama yang terkonfigurasi.
        var customFailed = false
        customFolderUri()?.let { uri ->
            writeCustomFolder(fileName, uri, writer)?.let { return it }
            customFailed = true
        }
        var textFailed = false
        StoragePrefs.getTextFolder(appContext)?.let { tf ->
            // Folder teks di volume sekunder (issue #2424): jalur SAF
            // yang sama seperti cabang folderPath di atas.
            safTreeForFolder(tf)?.let { tree ->
                writeCustomFolderTree(fileName, tree, writer)?.let {
                    return it.copy(fellBack = publishCascadeFellBack(customFailed, false, false))
                }
            }
            writeSecondaryVolume(tf, fileName, writer)?.let {
                return it.copy(fellBack = publishCascadeFellBack(customFailed, false, false))
            }
            // Validasi-ulang saat tulis (#1639): folder teks di Settings
            // bisa menunjuk ke symlink — ikuti buta seperti dulu berarti
            // menulis ke luar root. Bila tak valid, jatuh ke MediaStore
            // seperti folder teks yang tak bisa dibuat (perilaku lama).
            val dir = preparedWriteDir(File(tf))
            if (dir != null) {
                // Nama unik seperti cabang lain: impor upload jangan menimpa
                // file senama yang sudah ada di folder teks.
                // Issue #2536: gagal SEBELUM writer terkonsumsi
                // (klaim nama ditolak, folder penuh/izin dicabut)
                // jatuh ke langkah kaskade berikut; sesudah
                // terkonsumsi sebab asli naik apa adanya.
                try {
                    return writePlainFileStaged(dir, fileName, writer)
                        .copy(fellBack = publishCascadeFellBack(customFailed, false, false))
                } catch (e: Exception) {
                    if (writerConsumed(writer)) throw e
                }
            }
            textFailed = true
        }
        return if (Build.VERSION.SDK_INT >= 29) {
            saveToMediaStore(fileName, null, writer)
                .copy(fellBack = publishCascadeFellBack(customFailed, textFailed, false))
        } else {
            val pub = writePublicDir(fileName, writer)
            if (pub != null) {
                pub.copy(fellBack = publishCascadeFellBack(customFailed, textFailed, false))
            } else {
                // Jatuh ke internal (#1643): publik yang diminta gagal.
                writeInternal(fileName, writer).copy(fellBack = true)
            }
        }
    }

    private fun writeInternal(fileName: String, writer: (OutputStream) -> Unit): PublishResult =
        writePlainFileStaged(downloadDir, fileName, writer)

    /** Tulis stream impor ke berkas polos lewat staging `<nama>.part` lalu
     *  rename ke nama final (issue #734) — pola yang sama dengan jalur
     *  publish unduhan (#372/#719). Cabang-cabang saveStream sebelumnya
     *  menulis langsung ke nama final, jadi proses mati di tengah salin
     *  meninggalkan berkas terpotong bernama final yang tak dirujuk item
     *  mana pun; staging .part tak pernah disangka berkas selesai, dan
     *  sisanya di downloadDir disapu cleanupOrphanPartials. Klaim nama
     *  final tetap atomik lewat uniqueTargetFile; rename yang gagal jatuh
     *  ke salin langsung dari staging (jalan terakhir — target adalah
     *  klaim kosong milik panggilan ini sendiri). */
    private fun writePlainFileStaged(
        dir: File,
        fileName: String,
        writer: (OutputStream) -> Unit
    ): PublishResult {
        // Jalur kanonikal tepercaya + penjaga induk (#2006): sama
        // seperti publishFileIntoDir — dir dari preparedWriteDir
        // sudah kanonikal saat validasi, downloadDir privat
        // aplikasi dikanonikkan sekali di sini.
        // Kanonikal SEGAR saat masuk (issue #2425): dir rute
        // runtime/media_rw adalah path view (/mnt/runtime/write/...,
        // /mnt/media_rw/...) yang kanonikalnya bisa berbeda dari
        // string-nya -- memakai absolutePath apa adanya membuat
        // requireDirStable selalu melempar sesudah klaim dibuat dan
        // rute itu tak pernah sukses. Untuk dir hasil
        // preparedWriteDir kanonikal segar sama dengan string-nya
        // (sudah kanonikal saat validasi), jadi tak ada yang berubah;
        // penukaran induk SELAMA tulis tetap tertangkap karena
        // patokannya tangkapan saat masuk ini.
        val trustedDir =
            runCatching { dir.canonicalFile.absolutePath }.getOrNull() ?: dir.absolutePath
        fun requireDirStable() {
            if (!dirStillCanonical(dir, trustedDir)) {
                throw IOException("Refusing to write into ${dir.absolutePath} (parent directory changed)")
            }
        }
        val target = uniqueTargetFile(File(dir, fileName))
        // Catat klaim nama final (issue #749): proses mati di tengah
        // tulis meninggalkan klaim 0 byte ini menetap; sapuan
        // sweepStaleFinalClaims membuangnya berdasar catatan ini (pola
        // catatan pending MediaStore #734). Catatan dilupakan di
        // finally: klaim yang terbit menjadi berkas sungguhan tak boleh
        // tersapu, yang gagal sudah terhapus di cabang catch.
        // Klaim tak tercatat = jangan lanjut (issue #2682):
        // writer belum terkonsumsi, klaim kosong dibuang dan
        // pemanggil jatuh ke rute berikut/fallback.
        if (!StoragePrefs.noteFinalClaim(
                appContext, target.absolutePath, trustedDir
            )
        ) {
            deleteIfDirStable(target, dir, trustedDir)
            if (dirStillCanonical(dir, trustedDir) && !target.exists()) {
                StoragePrefs.forgetFinalClaim(appContext, target.absolutePath)
            }
            throw IOException("Final claim note commit failed")
        }
        // Cermin path staging aktual untuk finally (issue #1682):
        // uniqueTargetFile bisa mengembalikan nama bersufiks bila
        // "<final>.part" sudah ada, jadi rekonstruksi
        // "target.name + .part" di finally akan salah.
        var stagingPath: String? = null
        var published = false
        try {
            // Klaim nama staging juga (pola publishFileIntoDir): "<final>.part"
            // adalah namespace partial unduhan, jadi nama polos + delete() buta
            // bisa menghapus partial unduhan aktif yang bernama sama (issue #744).
            // Catat staging sebagai milik aplikasi (issue #1682): sapuan
            // folder luar hanya menghapus staging yang kuncinya tercatat,
            // jadi berkas .part asing senama tak lagi ikut terhapus.
            val staging = uniqueTargetFile(File(dir, target.name + ".part"))
            stagingPath = staging.absolutePath
            inFlightStagingNames.add(staging.absolutePath)
            if (!StoragePrefs.noteExternalStagingClaim(
                    appContext, staging.absolutePath
                )
            ) {
                // Sama seperti klaim final (issue #2682): buang
                // staging + klaim kosong sebelum writer terkonsumsi.
                deleteIfDirStable(staging, dir, trustedDir)
                deleteIfDirStable(target, dir, trustedDir)
                throw IOException("Staging claim note commit failed")
            }
            // Induk bisa ditukar di antara klaim dan bukaan —
            // periksa sebelum byte upload ditulis (#2006).
            try {
                requireDirStable()
                // Buka TANPA mengikuti symlink (#1892): staging diklaim
                // via createNewFile, jadi O_EXCL di openNoFollowOutput
                // tak bisa dipakai — lihat openClaimedNoFollowOutput.
                BufferedOutputStream(openClaimedNoFollowOutput(staging)).use { out -> writer(out) }
            } catch (e: Exception) {
                // Gagal di tengah upload: buang staging + klaim final kosong.
                deleteIfDirStable(staging, dir, trustedDir)
                deleteIfDirStable(target, dir, trustedDir)
                throw e
            }
            // Terbitkan: hapus klaim kosong lalu rename (urutan #719). Rename
            // sevolume seharusnya selalu berhasil sesudah klaim dihapus.
            // Tulis panjang selesai: induk bisa ditukar selama tulis —
            // periksa lagi sebelum hapus klaim/rename (#2006). Tulis
            // sendiri lewat fd yang sudah terbuka, jadi tak terpengaruh
            // penukaran sesudah bukaan.
            try {
                requireDirStable()
            } catch (e: IOException) {
                // Gagal di garis finis: buang staging + klaim final
                // kosong seperti gagal di tengah tulis.
                deleteIfDirStable(staging, dir, trustedDir)
                deleteIfDirStable(target, dir, trustedDir)
                throw e
            }
            if (!deleteIfDirStable(target, dir, trustedDir)) {
                throw IOException("Refusing to write into ${dir.absolutePath} (parent directory changed)")
            }
            // Klaim-ulang target sesudah delete() (issue #2198, arah
            // sebaliknya #2168): klaim fsAction bisa mendarat tepat di
            // sela hapus dan rename — renameTo POSIX menimpa klaim kosong
            // asing itu, lalu rename fsAction menimpa balik byte upload.
            // createNewFile atomik (O_EXCL) gagal bila nama sudah dipakai
            // lagi, jadi klaim asing tak pernah tertimpa; gagal = publish
            // batal, staging dibuang, klaim asing dibiarkan utuh.
            if (!runCatching { target.createNewFile() }.getOrDefault(false)) {
                deleteIfDirStable(staging, dir, trustedDir)
                throw IOException("Refusing to publish ${target.absolutePath} (target claimed by another operation during publish)")
            }
            try {
                requireDirStable()
            } catch (e: IOException) {
                // Induk tertukar di antara hapus dan klaim-ulang: klaim
                // ulang mendarat di folder korban — buang klaim milik
                // sendiri + staging, publish batal.
                deleteIfDirStable(staging, dir, trustedDir)
                deleteIfDirStable(target, dir, trustedDir)
                throw e
            }
            // Terbitkan lewat renameRegularFile (#2036): staging yang
            // ditukar symlink di antara tulis dan rename tidak boleh
            // menjadi nama final — helper mencegat sebelum rename dan
            // memverifikasi target sesudahnya; gagal jatuh ke salinan
            // jalan terakhir yang membaca lewat openNoFollowInput.
            if (!renameRegularFile(staging, target)) {
                // Salinan jalan terakhir hanya menghapus target bila
                // bukaannya sempat berhasil (issue #2198): gagal sebelum
                // itu berarti target bisa jadi klaim asing yang mendarat
                // di sela hapus dan bukaan.
                var targetOpened = false
                try {
                    // Staging dibaca TANPA mengikuti symlink (#1947):
                    // tautan yang ditanam sesudah klaim ditolak (ELOOP).
                    openNoFollowInput(staging).use { ins ->
                        // Salinan jalan terakhir (#1640): buka TANPA
                        // mengikuti symlink — tautan yang ditanam di
                        // antara delete() dan bukaan di atas ditolak,
                        // bukan diikuti ke luar direktori tujuan.
                        requireDirStable()
                        // Klaim-ulang #2198 masih berdiri (rename gagal
                        // di filesystem #719 yang menolak menimpa klaim):
                        // hapus klaim MILIK SENDIRI sebelum bukaan O_EXCL
                        // — klaim asing yang mendarat di sela hapus dan
                        // bukaan membuat bukaan gagal, bukan tertimpa.
                        runCatching { if (dirStillCanonical(dir, trustedDir) && target.isFile && target.length() == 0L) target.delete() }
                        openNoFollowOutput(target).use { out ->
                            targetOpened = true
                            ins.copyTo(out, IO_BUF)
                        }
                    }
                    deleteIfDirStable(staging, dir, trustedDir)
                } catch (e: Exception) {
                    deleteIfDirStable(staging, dir, trustedDir)
                    if (targetOpened) deleteIfDirStable(target, dir, trustedDir)
                    throw e
                }
            }
            published = true
            return PublishResult(filePath = target.absolutePath, fileName = target.name, parentCanon = trustedDir)
        } finally {
            // Issue #2533: klaim hanya dilupakan bila terbit atau
            // terbukti hilang; hapus gagal = catatan dipertahankan
            // agar sapuan bisa membuang yatimnya.
            val dirStableAtFinally = dirStillCanonical(dir, trustedDir)
            if (claimForgetAllowed(published, !dirStableAtFinally || target.exists())) {
                StoragePrefs.forgetFinalClaim(appContext, target.absolutePath)
            }
            // Staging di titik ini sudah tak ada (rename sukses / dibuang di
            // cabang gagal) — lupakan klaimnya (issue #1682); bila proses
            // mati sebelum finally ini, klaim menetap dan sapuan folder
            // luar membuang staging yatimnya berdasar catatan ini.
            stagingPath?.let {
                inFlightStagingNames.remove(it)
                if (dirStableAtFinally && !File(it).exists()) {
                    StoragePrefs.forgetExternalStagingClaim(appContext, it)
                }
            }
        }
    }

    /** Sapu klaim nama final 0 byte yatim milik writePlainFileStaged
     *  (issue #749): hanya entri tercatat yang disentuh, hanya yang
     *  berumur > 2 jam (samakan ambang sapuan lain), dan hanya bila
     *  berkasnya masih persis 0 byte serta tak ada staging `.part`
     *  senama yang hidup di sebelahnya. Berkas bernama final yang sudah
     *  berisi tak pernah dihapus — catatannya saja yang dilupakan. */
    private fun sweepStaleFinalClaims(
        protectedFinalPaths: Set<String> = emptySet(),
        protectedVariants: List<Pair<String, String>> = emptyList()
    ) {
        val now = System.currentTimeMillis()
        // Lupa-klaim dibatch satu commit di akhir sapuan (issue
        // #2750), bukan satu commit per entri basi.
        val forgetEntries = mutableListOf<String>()
        StoragePrefs.finalClaimEntries(appContext).forEach { entry ->
            // Pisah pada '|' TERAKHIR (issue #1140): stempel waktu di
            // akhir entri tak pernah berisi '|', sedangkan path berkas
            // sah bisa memuatnya ("a|b.txt") — substringBefore lama
            // memotong path di tengah sehingga sapuan menilai berkas
            // lain (bisa menghapus berkas kosong tak terkait) dan
            // klaim yatim yang sebenarnya tak pernah tersapu.
            val path = StoragePrefs.finalClaimPathOf(entry)
            val notedAt = entry.substringAfterLast('|', "").toLongOrNull() ?: 0L
            if (!claimSweepDue(notedAt, now)) return@forEach
            val f = File(path)
            // Jangkar kanonikal induk (issue #2290): induk yang
            // ditukar symlink sesudah klaim dicatat membuat path ini
            // menunjuk berkas kosong senama milik korban. Entri
            // warisan tanpa jangkar hanya boleh disapu bila induknya
            // masih kanonikal persis seperti string path-nya;
            // komponen akhir symlink tak pernah dihapus sapuan ini.
            val parentCanon = StoragePrefs.finalClaimParentCanonOf(entry)
            val parent = f.parentFile
            val parentStable = parent != null && !isPlantedSymlink(f) &&
                dirStillCanonical(parent, parentCanon ?: parent.absolutePath)
            if (!parentStable) {
                // Induk berubah/tak terbukti: jangan hapus apa pun;
                // lupakan catatan agar tak dinilai ulang selamanya.
                forgetEntries.add(entry)
                return@forEach
            }
            // Berkas final item terdaftar tak pernah yatim (issue
            // #2748): klaim yang tertinggal/bangkit lagi sesudah
            // terbit hanya dilupakan catatannya, berkasnya utuh --
            // termasuk terbitan 0 byte yang tak bisa dibedakan dari
            // klaim yatim 0 byte oleh ukuran saja.
            if (isProtectedFinalPath(
                    path, protectedFinalPaths, protectedVariants
                )
            ) {
                forgetEntries.add(entry)
                return@forEach
            }
            when {
                !f.exists() || f.length() > 0L ->
                    forgetEntries.add(entry)
                else -> {
                    // Terbitan 0 byte rute MediaStore DATA (issue
                    // #2748): path yang sama juga tercatat sebagai
                    // klaim staging dan baris DATA-nya membuktikan
                    // terbit (SIZE 0 persis panjang berkas) -- hanya
                    // catatannya yang dilupakan, berkas kosong yang
                    // sah tak dihapus. Klaim final polos tanpa klaim
                    // staging senama tetap tersapu seperti semula.
                    val stagingClaims =
                        StoragePrefs.externalStagingClaimEntries(appContext)
                            .map(::stagingClaimKey)
                    val stagingClaimed = isPathClaimed(path, stagingClaims)
                    if (stagingClaimed) {
                        val rowSizes = mediaStoreDataRowSizes(path)
                        if (rowSizes != null && dataRowProvesPublished(
                                rowSizes, f.length()
                            )
                        ) {
                            forgetEntries.add(entry)
                            return@forEach
                        }
                        // Issue #2975: kueri bukti gagal = tak
                        // diketahui, bukan "tak ada bukti" -- jangan
                        // hapus, catatan dipertahankan untuk sapuan
                        // berikutnya (fail-closed).
                        if (!dataRowSweepAllowed(rowSizes, f.length())) {
                            return@forEach
                        }
                    }
                    // Staging hidup = dokumen staging milik klaim INI:
                    // persis "<final>.part" atau varian uniknya
                    // "<final> (n).part" (issue #1170). Predikat lama
                    // (startsWith + contains ".part") juga cocok dengan
                    // berkas klaim itu SENDIRI bila nama finalnya memuat
                    // ".part" (mis. film.part.mp4) — klaim 0-byte-nya tak
                    // pernah tersapu dan namanya selamanya kena sufiks
                    // (1) — dan dengan staging milik unduhan lain yang
                    // nama finalnya berawalan sama.
                    // Issue #2879: pola nama saja tak cukup --
                    // berkas asing "<final> (...).part" dulu
                    // memblokir sapuan selamanya. Staging hidup
                    // wajib tercatat klaimnya atau sedang in-flight.
                    val stagingAlive = f.parentFile?.listFiles()?.any {
                        stagingBlocksFinalSweep(
                            it.name, f.name,
                            isPathClaimed(it.absolutePath, stagingClaims) ||
                                it.absolutePath in inFlightStagingNames
                        )
                    } ?: false
                    if (!stagingAlive && runCatching { f.delete() }.getOrDefault(false)) {
                        forgetEntries.add(entry)
                    }
                    // Staging masih hidup / hapus gagal: catatan dibiarkan
                    // untuk sapuan berikutnya.
                }
            }
        }
        StoragePrefs.forgetFinalClaimEntries(appContext, forgetEntries)
    }

    @Suppress("DEPRECATION")
    private fun writePublicDir(fileName: String, writer: (OutputStream) -> Unit): PublishResult? {
        val publicDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        if (Environment.getExternalStorageState() != Environment.MEDIA_MOUNTED) return null
        // Validasi-ulang saat tulis (#1639, issue #1949): folder
        // Downloads sistem bisa diganti symlink ke luar root sesudah
        // admission — kanonikkan segar terhadap canonicalWriteRoots
        // (di API <29 folder ini sendiri root yang diizinkan) dan
        // gagal-tertutup bila kanoniknya di luar root; pemanggil
        // jatuh ke internal seperti bila folder tak bisa dibuat.
        val dir = preparedWriteDir(publicDir) ?: return null
        if (!dir.isDirectory || !dir.canWrite()) return null
        // Issue #2536: gagal sebelum writer terkonsumsi = null agar
        // pemanggil jatuh ke internal; sesudah terkonsumsi lempar.
        return try {
            writePlainFileStaged(dir, fileName, writer)
        } catch (e: Exception) {
            if (writerConsumed(writer)) throw e
            null
        }
    }

    private fun saveToMediaStore(
        fileName: String,
        relativePath: String?,
        writer: (OutputStream) -> Unit
    ): PublishResult {
        val resolver = appContext.contentResolver
        val mime = MimeTypes.forFile(fileName)
        val collection = MediaLibrary.mediaCollectionFor(relativePath, mime)
        // Klaim nama atomik dalam proses: cek-duplikat + insert tanpa lock
        // membuat dua publish paralel bernama sama mendapat DISPLAY_NAME kembar
        // (MediaStore tak menolak nama duplikat). Pola sama seperti klaim
        // createNewFile di uniqueTargetFile untuk path filesystem.
        val (uri, unique, values) = withMediaStoreClaimLock(fileName) {
            val unique = uniqueMediaStoreName(fileName, relativePath, collection)
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, unique)
                put(MediaStore.Downloads.MIME_TYPE, mime)
                relativePath?.let { rel ->
                    put(MediaStore.Downloads.RELATIVE_PATH, rel.trim('/').trimEnd('/') + "/")
                }
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val uri = resolver.insert(collection, values)
                ?: throw IOException("Failed to create file in MediaStore")
            Triple(uri, unique, values)
        }
        // Catat baris pending milik panggilan ini (issue #734): bila proses
        // mati sebelum IS_PENDING dicabut di bawah, baris yatimnya disapu
        // sweepStalePendingMediaStoreRows pada bersih-bersih berikutnya.
        // Baris pending tak tercatat = jangan lanjut (issue
        // #2682): writer belum terkonsumsi, baris dibuang dan
        // pemanggil jatuh ke fallback.
        if (!StoragePrefs.notePendingMediaStoreRow(appContext, uri.toString())) {
            val deleted = runCatching {
                resolver.delete(uri, null, null)
            }.getOrDefault(0)
            if (deleted > 0) {
                StoragePrefs.forgetPendingMediaStoreRow(
                    appContext, uri.toString()
                )
            }
            throw IOException("Pending MediaStore row note commit failed")
        }
        inFlightPendingMediaStoreRows.add(uri.toString())
        try {
            val rawOut = resolver.openOutputStream(uri)
                ?: throw IOException("Failed to open MediaStore output")
            // Bungkus aliran tulis: segarkan cap waktu catatan pending
            // berkala (maks tiap 30 menit) agar sapuan menghitung umur
            // dari aktivitas tulis terakhir — unggahan raksasa yang
            // menulis > 2 jam tidak dihapus di tengah jalan (issue #745).
            val out = object : FilterOutputStream(rawOut) {
                private var lastRefresh = System.currentTimeMillis()
                private fun refreshIfDue() {
                    val now = System.currentTimeMillis()
                    if (now - lastRefresh >= 30L * 60 * 1000) {
                        lastRefresh = now
                        // Gagal segarkan di tengah tulis (issue
                        // #2682): tulis tak dibatalkan, tetapi
                        // percobaan berikut dimajukan -- bukan 30
                        // menit lagi, dan bukan byte berikutnya
                        // (issue #2750: itu membayar dua fsync prefs
                        // + log per potong tulis saat disk penuh).
                        // Jadwalkan ulang sesudah backoff klaim kotor.
                        if (!StoragePrefs.notePendingMediaStoreRow(
                                appContext, uri.toString()
                            )
                        ) {
                            lastRefresh = now -
                                (30L * 60 * 1000 -
                                    DIRTY_CLAIM_RETRY_BACKOFF_MS)
                        }
                    }
                }
                override fun write(b: Int) {
                    super.write(b)
                    refreshIfDue()
                }
                override fun write(b: ByteArray, off: Int, len: Int) {
                    super.write(b, off, len)
                    refreshIfDue()
                }
            }
            out.use { writer(it) }
            values.clear()
            values.put(MediaStore.Downloads.IS_PENDING, 0)
            // Hasil update WAJIB diperiksa (issue #491): update yang
            // mengenai 0 baris tanpa melempar meninggalkan baris tetap
            // IS_PENDING = 1 — berkas selesai dan catatan normal, tetapi
            // tak terlihat aplikasi lain/pemindaian pihak ketiga.
            // Perlakukan seperti gagal tulis: lempar agar catch di bawah
            // membuang baris dan pemanggil jatuh ke fallback, selaras
            // pola verifikasi rename dan organize (#480).
            if (resolver.update(uri, values, null, null) <= 0) {
                throw IOException("Failed to publish MediaStore file (IS_PENDING not cleared)")
            }
            StoragePrefs.forgetPendingMediaStoreRow(appContext, uri.toString())
            // Corong invalidasi galeri (issue #557): SEMUA terbitan
            // MediaStore — unduhan maupun upload server lewat
            // saveStream — bermuara di sini, jadi satu panggilan ini
            // menutup jalur upload yang dulu tak terinvalidasi sama
            // sekali (invalidateAfterPublish server no-op untuk
            // hasil ber-filePath null), melengkapi kait per-pintu
            // #548 yang tetap dipertahankan.
            MediaLibrary.invalidateScanCache()
            // Nama aktual provider (issue #2532), bukan tebakan.
            return PublishResult(
                contentUri = uri.toString(),
                fileName = mediaStoreActualName(uri, unique)
            )
        } catch (e: Exception) {
            // Issue #2533: baris pending yang gagal dihapus tetap
            // tercatat agar sapuan yatim bisa membuangnya.
            val deleted = runCatching { resolver.delete(uri, null, null) }
                .getOrDefault(0)
            if (deleted > 0) {
                StoragePrefs.forgetPendingMediaStoreRow(appContext, uri.toString())
            }
            throw e
        } finally {
            inFlightPendingMediaStoreRows.remove(uri.toString())
        }
    }

    /** Sapu baris MediaStore IS_PENDING yatim milik aplikasi sendiri
     *  (issue #734): entri yang dicatat notePendingMediaStoreRow tetapi tak
     *  pernah diterbitkan karena proses mati di tengah tulis. Hanya entri
     *  tercatat yang disentuh, dan hanya yang berumur > 2 jam (samakan
     *  ambang sapuan partial) agar tulis yang sedang berjalan tak diganggu.
     *  Umur diukur dari aktivitas tulis terakhir: penulis menyegarkan
     *  cap catatannya berkala selama menulis (issue #745).
     *  Baris yang sudah terbit/hilang cukup dilupakan dari catatan. */
    private fun sweepStalePendingMediaStoreRows() {
        if (Build.VERSION.SDK_INT < 29) return
        val resolver = appContext.contentResolver
        val now = System.currentTimeMillis()
        val sweptEntries = mutableListOf<String>()
        StoragePrefs.pendingMediaStoreRowEntries(appContext).forEach { entry ->
            val uriStr = entry.substringBeforeLast('|')
            val notedAt = entry.substringAfterLast('|', "").toLongOrNull() ?: 0L
            if (!pendingSweepAllowed(
                    notedAt, now, uriStr in inFlightPendingMediaStoreRows
                )
            ) return@forEach
            runCatching {
                val uri = Uri.parse(uriStr)
                var stillPending = false
                var proven = false
                resolver.query(
                    uri, arrayOf(MediaStore.Downloads.IS_PENDING), null, null, null
                )?.use { c ->
                    proven = true
                    if (c.moveToFirst()) stillPending = c.getInt(0) == 1
                }
                var swept = proven && !stillPending
                if (stillPending) {
                    // Hapus bersyarat dalam satu panggilan: baris yang
                    // diterbitkan (IS_PENDING=0) tepat di celah antara
                    // query di atas dan delete ini tidak ikut terhapus
                    // (issue #745).
                    swept = resolver.delete(
                        uri, MediaStore.Downloads.IS_PENDING + "=1", null
                    ) > 0
                }
                // Issue #2533: hapus gagal = catatan dipertahankan
                // untuk sapuan berikutnya, bukan dilupakan.
                if (swept) {
                    sweptEntries.add(entry)
                }
            }
        }
        StoragePrefs.forgetPendingMediaStoreRowEntries(appContext, sweptEntries)
    }

    /** Klaim dokumen tujuan di folder/dokumen SAF secara atomik dalam
     *  proses: pilih nama unik + findFile + createFile di dalam kunci
     *  nama yang sama seperti klaim MediaStore (issue #404; pemakai:
     *  writeCustomFolder, publishToCustomFolder, move, dan cabang SAF
     *  organizeByType sejak #410). Tanpa
     *  kunci, dua publish paralel bernama sama sama-sama menilai satu
     *  nama "bebas"; pada provider yang createFile-nya mengembalikan
     *  berkas yang sudah ada, openOutputStream "wt" salah satu men-
     *  truncate hasil publish yang lain. Mengembalikan pasangan
     *  (dokumen, nama unik, baru-dibuat) atau null. */
    private fun claimCustomDoc(
        tree: DocumentFile,
        fileName: String
    ): Triple<DocumentFile, String, Boolean>? =
        synchronized(mergeLockFor(FileNames.safe(fileName))) {
            // Dokumen yang ternyata sudah ada untuk nama "bebas"
            // adalah milik pihak lain (issue #2441): jangan pernah
            // mengembalikannya untuk ditruncate tulis langsung --
            // pilih kandidat berikutnya. created=false lama hanya
            // melindungi dari penghapusan saat gagal, bukan penimpaan.
            val rejected = mutableSetOf<String>()
            var result: Triple<DocumentFile, String, Boolean>? = null
            var attempts = 0
            while (result == null && attempts < 16) {
                attempts++
                val unique = uniqueDocumentName(tree, fileName, avoidNames = rejected)
                val existing = tree.findFile(unique)
                if (existing != null) {
                    rejected += unique
                    continue
                }
                val created = tree.createFile(MimeTypes.forFile(unique), unique)
                    ?: return@synchronized null
                // Provider yang mengembalikan dokumen LAMA untuk
                // nama duplikat terdeteksi dari isinya: dokumen baru
                // selalu kosong, dokumen asing berisi tak boleh
                // ditruncate. Nama aktual yang berbeda berarti
                // provider mengunikkkan dokumen baru -- terima nama
                // aktualnya.
                val actual = runCatching { created.name }.getOrNull()
                // Issue #2530: length() melempar = gagal-tertutup dan
                // nama aktual berbeda tak lagi meloloskan dokumen lama
                // berisi; dokumen asing tak dihapus/ditruncate.
                val existingSize = runCatching { created.length() }.getOrNull()
                val accepted = claimedDocName(
                    actual, unique, existingSize,
                    runCatching { created.isFile }.getOrDefault(false)
                )
                if (accepted == null) {
                    // Dokumen hasil createFile yang ditolak (issue
                    // #2819): cek ulang ukurannya -- terbukti 0 byte
                    // berarti dokumen kosong baru buatan panggilan
                    // ini (findFile sebelumnya null) dan wajib
                    // dibuang, bukan yatim permanen; berisi/tak
                    // terbaca bisa dokumen asing, ditinggalkan.
                    if (rejectedDocDeletable(
                            existingSize,
                            runCatching { created.length() }.getOrNull(),
                            runCatching { created.isFile }.getOrDefault(false)
                        )
                    ) {
                        deleteDocIfFile(created)
                    }
                    rejected += unique
                    continue
                }
                result = Triple(created, accepted, true)
            }
            result
        }

    /** Salin isi ke dokumen staging `<nama>.part` di [tree] lalu rename ke
     *  nama final [unique] (pola staging writeCustomFolder #734, diperluas
     *  ke publish/move/organize oleh #746): proses mati di tengah salin
     *  hanya meninggalkan dokumen .part, bukan dokumen terpotong bernama
     *  final. Mengembalikan dokumen final, atau null bila staging tak
     *  bisa dibuat / rename ditolak provider (pemanggil jatuh ke tulis
     *  langsung sebagai jalan terakhir). Kegagalan salin dilempar sesudah
     *  staging dibuang — pemanggil tidak mengulang salinan yang gagal di
     *  tengah jalan. Nama unik dipilih DAN dokumen staging dibuat di
     *  dalam kunci nama (mergeLockFor) di sini (issue #1157, pola #750
     *  writeCustomFolder): pemanggil lama memilih nama di dalam kunci
     *  tetapi membuat dokumennya sesudah kunci lepas, jadi dua publish
     *  paralel bernama sama bisa sama-sama membuat/memakai staging yang
     *  sama. Mengembalikan dokumen final + nama uniknya. */
    private fun copyToStagingDoc(
        tree: DocumentFile,
        fileName: String,
        copy: (OutputStream) -> Unit
    ): Pair<DocumentFile, String>? =
        when (val r = stageIntoDoc(tree, fileName, copy)) {
            is StageResult.Ok -> r.doc to r.unique
            // Salinan publish bisa diputar ulang dari berkas sumber:
            // staging utuh dibuang di sini agar jalan terakhir
            // (tulis langsung) tak meninggalkan .part yatim.
            is StageResult.RenameFailed -> {
                // Klaimnya hanya dilupakan bila dokumen terbukti
                // hilang (issue #2624, cermin #2575 di
                // writeCustomFolderTree): hapus yang gagal
                // meninggalkan staging yang masih tercatat sehingga
                // sapuan klaim bisa membuangnya, sedangkan hapus
                // yang terbukti berhasil tak meninggalkan entri
                // klaim yatim di prefs berjam-jam.
                // Kunci klaim dibawa dari stageIntoDoc (issue
                // #2685), bukan diturunkan ulang dari doc.name:
                // nama null/kosong membuat kunci tak cocok dengan
                // fallback yang tercatat, dan kueri nama provider
                // yang melempar lolos sebelum delete() sempat jalan.
                deleteDocIfFile(r.doc)
                if (!runCatching { r.doc.exists() }.getOrDefault(true)) {
                    StoragePrefs.forgetExternalStagingClaim(
                        appContext, r.stagingKey
                    )
                }
                null
            }
            else -> null
        }

    /** Hasil tarian staging bersama: dibedakan karena kedua pemanggil
     *  memperlakukan kegagalan stream dan kegagalan rename secara
     *  berbeda (writeCustomFolder: stream gagal = hasil null, rename
     *  gagal = jatuh ke tulis langsung). */
    private sealed class StageResult {
        class Ok(val doc: DocumentFile, val unique: String) : StageResult()
        object OpenFailed : StageResult()
        object Unavailable : StageResult()
        // Rename ditolak SESUDAH writer terkonsumsi penuh (issue
        // #2267): staging berisi data utuh dipertahankan, bukan
        // dihapus lalu writer dipanggil ulang.
        // stagingKey = kunci klaim persis yang dicatat
        // stageIntoDoc (issue #2685): satu sumber kebenaran,
        // pemanggil tak menurunkan ulang dari doc.name.
        class RenameFailed(
            val doc: DocumentFile,
            val stagingKey: String
        ) : StageResult()
    }

    /** Tarian staging SAF bersama (issue #1301): klaim nama unik + buat
     *  dokumen staging di dalam kunci nama, daftarkan in-flight, tulis
     *  lewat stream, rename ke nama final, ambil URI otoritatif dari
     *  pohon. Dokumen staging dibuang pada semua jalan gagal; galat
     *  tulis dilempar ke pemanggil sesudah staging dibuang. Dipakai
     *  copyToStagingDoc (publish gabungan) dan writeCustomFolder —
     *  sebelumnya kedua aliran ini salinan nyaris identik yang bisa
     *  membusuk terpisah. */
    private fun stageIntoDoc(
        tree: DocumentFile,
        fileName: String,
        write: (OutputStream) -> Unit
    ): StageResult {
        var unique = ""
        val stagingDoc = synchronized(mergeLockFor(FileNames.safe(fileName))) {
            // Issue #2530: staging yang dikembalikan provider bisa
            // dokumen .part LAMA berisi milik pihak lain (findFile
            // tak melihatnya / muncul di celah sesudah cek). Periksa
            // isinya sebelum dibuka "wt": berisi atau length()
            // melempar = tolak nama ini dan coba kandidat berikut,
            // tanpa menghapus/men-truncate dokumen asing itu.
            val rejected = mutableSetOf<String>()
            var claimed: DocumentFile? = null
            var attempts = 0
            while (claimed == null && attempts < 16) {
                attempts++
                unique = uniqueDocumentName(
                    tree, fileName, avoidStaging = true, avoidNames = rejected
                )
                // Provider SAF tertentu MELEMPAR dari createFile
                // alih-alih mengembalikan null (issue #1462): samakan
                // dengan jalur null (Unavailable) dan sapu dokumen
                // kosong yang mungkin sempat tercipta sebelum
                // lemparan — yang berisi bukan milik kita (#2530).
                val created = try {
                    tree.createFile(MimeTypes.forFile(unique), "$unique.part")
                } catch (e: Exception) {
                    runCatching {
                        tree.findFile("$unique.part")?.let { doc ->
                            if (runCatching { doc.isFile }.getOrDefault(false) &&
                                runCatching { doc.length() }.getOrNull() == 0L
                            ) {
                                doc.delete()
                            }
                        }
                    }
                    null
                } ?: break
                val actual = runCatching { created.name }.getOrNull()
                val size = runCatching { created.length() }.getOrNull()
                if (claimedDocName(
                        actual, "$unique.part", size,
                        runCatching { created.isFile }.getOrDefault(false)
                    ) == null) {
                    // Sejajar claimCustomDoc (issue #2819): staging
                    // kosong baru yang ditolak dibuang sesudah cek
                    // ulang ukuran terbukti 0 byte.
                    if (rejectedDocDeletable(
                            size,
                            runCatching { created.length() }.getOrNull(),
                            runCatching { created.isFile }.getOrDefault(false)
                        )
                    ) {
                        deleteDocIfFile(created)
                    }
                    rejected += unique
                    continue
                }
                claimed = created
            }
            claimed
        } ?: return StageResult.Unavailable
        var stagingDipertahankan = false
        var renamedDoc: DocumentFile = stagingDoc
        var renameSucceeded = false
        var renamedName = unique
        // Nama staging AKTUAL dari provider (issue #2441): provider
        // yang menormalisasi/mengunikkkan nama membuat kunci
        // in-flight/klaim berbasis nama diminta tak cocok dengan
        // dokumen sebenarnya.
        val stagingName = runCatching { stagingDoc.name }.getOrNull()
            ?.takeIf { it.isNotEmpty() } ?: "$unique.part"
        val stagingKey = tree.uri.toString() + "|" + stagingName
        inFlightStagingNames.add(stagingKey)
        // Catat staging milik aplikasi (issue #1682) — sapuan folder luar
        // (SAF) hanya menghapus staging yang kuncinya tercatat.
        // Tak tercatat = jangan lanjut (issue #2682): staging
        // dibuang sebelum writer terkonsumsi, pemanggil jatuh ke
        // tulis langsung sebagai jalan terakhir.
        if (!StoragePrefs.noteExternalStagingClaim(appContext, stagingKey)) {
            inFlightStagingNames.remove(stagingKey)
            deleteDocIfFile(stagingDoc)
            if (!runCatching { stagingDoc.exists() }.getOrDefault(true)) {
                StoragePrefs.forgetExternalStagingClaim(appContext, stagingKey)
            }
            return StageResult.Unavailable
        }
        try {
            // openOutputStream juga bisa melempar pada provider yang
            // sama (issue #1462): jalur null di bawah sudah menghapus
            // staging, jalur lemparan wajib melakukan hal yang sama —
            // tanpa ini dokumen .part yatim tertinggal permanen di
            // folder kustom pengguna, di luar jangkauan sapuan aplikasi.
            val output = try {
                appContext.contentResolver.openOutputStream(stagingDoc.uri, "wt")
            } catch (e: Exception) {
                deleteDocIfFile(stagingDoc)
                return StageResult.OpenFailed
            }
            if (output == null) {
                deleteDocIfFile(stagingDoc)
                return StageResult.OpenFailed
            }
            try {
                output.use { write(it) }
            } catch (e: Exception) {
                deleteDocIfFile(stagingDoc)
                throw e
            }
            // Issue #2532: rename lewat DocumentsContract agar URI
            // hasil otoritatif milik dokumen staging ini sendiri —
            // findFile(unique) sesudah rename bisa mengembalikan
            // dokumen asing senama yang muncul selama salinan, dan
            // nama aktual provider (unikkkan/normalisasi) wajib
            // dilaporkan, bukan nama yang diminta.
            val renamedUri = runCatching {
                DocumentsContract.renameDocument(
                    appContext.contentResolver, stagingDoc.uri, unique
                )
            }.getOrNull()
            if (renamedUri == null) {
                // (issue #2267) Writer sudah terkonsumsi: staging
                // utuh dipertahankan untuk pemulihan manual.
                stagingDipertahankan = true
                return StageResult.RenameFailed(stagingDoc, stagingKey)
            }
            renameSucceeded = true
            renamedDoc = runCatching {
                DocumentFile.fromSingleUri(appContext, renamedUri)
            }.getOrNull() ?: stagingDoc
            renamedName = actualNameOrFallback(
                runCatching { renamedDoc.name }.getOrNull(), unique
            )
        } finally {
            inFlightStagingNames.remove(stagingKey)
            // Staging di titik ini sudah tak ada (rename sukses / dibuang
            // di cabang gagal) — lupakan klaimnya (issue #1682); bila
            // proses mati sebelum finally ini, klaim menetap dan sapuan
            // folder luar membuang staging yatimnya berdasar catatan ini.
            // Issue #2533: staging yang gagal dihapus tetap
            // tercatat; rename sukses membuat kunci .part usang.
            if (!stagingDipertahankan && (renameSucceeded ||
                    !runCatching { stagingDoc.exists() }.getOrDefault(true))
            ) {
                StoragePrefs.forgetExternalStagingClaim(appContext, stagingKey)
            }
        }
        return StageResult.Ok(renamedDoc, renamedName)
    }

    /**
     * Pohon SAF yang menaungi [folderPath] untuk tulis volume sekunder
     * (issue #2424): hibah tulis persisten dicocokkan ke path lewat
     * [VolumePaths.safGrantForPath], lalu segmen relatif di bawah
     * hibah dinavigasi/dibuat sebagai subdirektori dokumen. Null bila
     * folder bukan volume sekunder, tulis mentah memang diizinkan
     * platform (API 30+ + All files access), tak ada hibah yang
     * menaungi, atau navigasi gagal — pemanggil jatuh ke jalur File
     * mentah seperti dulu. Tanpa ini upload/publish ke SSD eksternal
     * di Android 6 selalu ditolak platform walau foldernya terbaca.
     */
    private fun safTreeForFolder(folderPath: String): DocumentFile? {
        if (!VolumePaths.isSecondaryVolumePath(folderPath)) return null
        if (!VolumePaths.needsSafForSecondaryWrite(
                Build.VERSION.SDK_INT, Permissions.hasFullAccess(appContext)
            )
        ) return null
        // Gerbang kanonikal/symlink leluhur yang sama dengan rantai
        // sekunder tanpa hibah (issue #2752): rute hibah ini dicoba
        // lebih dulu di semua pemanggil, tetapi dulu hanya
        // mencocokkan path leksikal ke hibah lalu menavigasi segmen
        // relatif -- segmen yang sudah ditukar symlink ke folder
        // lain diterima sebagai direktori dan tulis mendarat di
        // target tautan, melewati validasi-ulang yang dijaga semua
        // jalur berkas polos. Folder dinormalisasi leksikal dan
        // kanonikal segarnya dinilai secondaryChainAllowed sebelum
        // hibah dicocokkan/navigasi apa pun.
        val normalized = VolumePaths.normalizeLexically(folderPath.trim())
        val canonical = runCatching {
            File(normalized).canonicalFile.absolutePath
        }.getOrNull() ?: return null
        if (!secondaryChainAllowed(
                normalized = normalized,
                canonical = canonical,
                roots = canonicalWriteRoots(),
                // Kanonikal bentuk alias mount (/mnt/media_rw/...)
                // bukan bentuk /storage yang dinilai
                // isUserFolderPathAllowed (issue #2878): nilai
                // bentuk leksikalnya juga -- kesetaraan alias
                // tetap dijaga secondaryChainAllowed.
                userFolderAllowed = ServerSecurity.isUserFolderPathAllowed(
                    canonical, Permissions.hasFullAccess(appContext)
                ) || ServerSecurity.isUserFolderPathAllowed(
                    normalized, Permissions.hasFullAccess(appContext)
                )
            )
        ) return null
        val writePerms = runCatching {
            appContext.contentResolver.persistedUriPermissions.filter {
                it.isWritePermission &&
                    // Hanya hibah ExternalStorageProvider yang
                    // docId-nya terpetakan ke path /storage (issue
                    // #2434): hibah provider dokumen lain dengan
                    // docId berbentuk sama dulu ikut cocok dan berkas
                    // mendarat di provider itu, bukan folder tujuan.
                    it.uri.authority == "com.android.externalstorage.documents"
            }
        }.getOrNull() ?: return null
        val grants = writePerms.mapNotNull { perm ->
            val docId = runCatching {
                DocumentsContract.getTreeDocumentId(perm.uri)
            }.getOrNull() ?: return@mapNotNull null
            docId to perm.uri
        }
        val (docId, relative) = VolumePaths.safGrantForPath(
            normalized, grants.map { it.first }
        ) ?: run {
            // Diagnostik lapangan (#2424): tanpa baris ini kegagalan
            // tulis volume sekunder tak bisa dibedakan antara hibah
            // belum tercatat dan navigasi pohon gagal.
            android.util.Log.w(
                "FileSaver",
                "safTreeForFolder: no persisted SAF grant covers $folderPath " +
                    "(grants=${grants.map { it.first }}); re-pick the folder in Settings"
            )
            return null
        }
        val grantUri = grants.first { it.first == docId }.second
        var tree = DocumentFile.fromTreeUri(appContext, grantUri) ?: return null
        for (segment in relative) {
            val child = tree.findFile(segment)
            tree = when {
                child != null && child.isDirectory -> child
                child == null -> tree.createDirectory(segment) ?: run {
                    android.util.Log.w(
                        "FileSaver",
                        "safTreeForFolder: cannot create subfolder $segment under grant $docId"
                    )
                    return null
                }
                else -> {
                    android.util.Log.w(
                        "FileSaver",
                        "safTreeForFolder: $segment under grant $docId is not a directory"
                    )
                    return null
                }
            }
        }
        return tree
    }

    /**
     * Tulis ke folder volume sekunder lewat MediaStore kolom DATA
     * (issue #2424, API <29): MediaProvider membuat berkas di path
     * yang diminta atas nama aplikasi, melewati penolakan tulis
     * File mentah ke volume removable tanpa bergantung hibah SAF --
     * hibah di STB pemilik terbukti tak pernah tercatat. Null bila
     * insert/buka stream gagal SEBELUM writer terkonsumsi (pemanggil
     * jatuh ke rute berikut); kegagalan di tengah tulis membuang
     * barisnya dan dilempar.
     *
     * Klaim nama (issue #2430): nama unik dipilih di dalam kunci
     * nama yang sama dengan klaim MediaStore/SAF lain, dinilai
     * terhadap keberadaan berkas, baris MediaStore DATA yang sudah
     * ada (folder tak terbaca membuat exists() bohong), klaim
     * tercatat, dan target in-flight rute ini -- dua tulis paralel
     * bernama sama tak lagi saling men-truncate, dan berkas lama
     * tak tertimpa. Target dicatat sebagai klaim staging + klaim
     * final sebelum insert: proses mati di tengah tulis
     * meninggalkan berkas terpotong bernama final yang tetap
     * tersapu sapuan klaim sesudah tua, bukan yatim permanen.
     * Klaim dilupakan hanya sesudah tulis sukses atau barisnya
     * terbukti terhapus.
     */
    private fun writeViaMediaStoreData(
        folderPath: String,
        fileName: String,
        writer: (OutputStream) -> Unit
    ): PublishResult? {
        if (!VolumePaths.isSecondaryVolumePath(folderPath)) return null
        if (!VolumePaths.needsMediaStoreDataWrite(Build.VERSION.SDK_INT)) return null
        val dir = File(folderPath)
        val resolver = appContext.contentResolver
        // Volume FAT lookup-nya tak peka kapital (issue #2872):
        // kunci klaim dilipat huruf kecil supaya dua tulis beda
        // kapital saja terserialisasi pada kunci yang sama.
        val fatVolume = StoragePrefs.isFatVolumePath(folderPath)
        val lockKey = FileNames.safe(fileName).let {
            if (fatVolume) it.lowercase(java.util.Locale.ROOT) else it
        }
        // Klaim nama atomik dalam proses (issue #2430).
        val claimed = synchronized(mergeLockFor(lockKey)) {
            val recorded = StoragePrefs.externalStagingClaimEntries(appContext)
                .map(::stagingClaimKey).toSet()
            var queryFailed = false
            fun dataRowExists(candidate: File): Boolean {
                val result = runCatching {
                    // Kursor null = kueri gagal, bukan "baris tak ada"
                    // (issue #2573, sejajar uniqueMediaStoreName):
                    // menilai bebas bisa memilih nama berkas lama yang
                    // tak terlihat exists() lalu men-truncate-nya.
                    // Issue #2976: COLLATE NOCASE hanya melipat
                    // ASCII; kapital Unicode (É/é) di volume FAT
                    // terlewat. Ambil baris sefolder via LIKE lalu
                    // saring ignoreCase penuh di Kotlin.
                    val cursor = resolver.query(
                        MediaStore.Files.getContentUri("external"),
                        arrayOf(MediaStore.Files.FileColumns.DATA),
                        dataRowSelection(candidate.absolutePath),
                        arrayOf(dataRowSelectionArg(candidate.absolutePath)),
                        null
                    ) ?: throw IOException(
                        "MediaStore DATA uniqueness query returned no cursor"
                    )
                    cursor.use { c ->
                        var found = false
                        while (!found && c.moveToNext()) {
                            found = dataRowMatchesPath(
                                c.getString(0), candidate.absolutePath, fatVolume
                            )
                        }
                        found
                    }
                }
                if (result.isFailure) queryFailed = true
                return result.getOrDefault(false)
            }
            val unique = FileNames.unique(fileName) { candidate ->
                val f = File(dir, candidate)
                f.exists() || isPathClaimed(f.absolutePath, recorded) ||
                    isPathClaimed(f.absolutePath, inFlightStagingNames) ||
                    dataRowExists(f)
            }
            if (queryFailed) {
                // Keunikan tak terbukti: menolak rute ini sebelum
                // writer terkonsumsi lebih aman daripada menimpa
                // berkas lama yang tak terlihat exists().
                noteSecondaryDiagnostic(
                    "MediaStore DATA uniqueness query failed for $folderPath/$fileName"
                )
                return null
            }
            val target = File(dir, unique)
            inFlightStagingNames.add(target.absolutePath)
            // Klaim tak tercatat = rute ditolak sebelum writer
            // terkonsumsi (issue #2682), pemanggil mencoba rute
            // berikut; penanda in-flight tak ditinggalkan.
            if (!StoragePrefs.noteExternalStagingClaim(
                    appContext, target.absolutePath
                )
            ) {
                inFlightStagingNames.remove(target.absolutePath)
                // Lupakan klaim staging yang gagal dicatat (issue
                // #2748): catatan di memori prefs tetap memuatnya
                // walau commit gagal, dan commit tak terkait
                // berikutnya bisa mempersistnya diam-diam -- rute
                // berikut lalu menerbitkan berkas sah di path yang
                // sama dan sapuan eksternal menghapusnya sebagai
                // staging basi. Cabang gagal klaim final di bawah
                // sudah melupakan klaim staging; cabang ini dulu
                // tidak.
                StoragePrefs.forgetExternalStagingClaim(
                    appContext, target.absolutePath
                )
                throw IOException("Staging claim note commit failed")
            }
            if (!StoragePrefs.noteFinalClaim(
                    appContext, target.absolutePath,
                    runCatching { dir.canonicalFile.absolutePath }.getOrNull()
                        ?: dir.absolutePath
                )
            ) {
                inFlightStagingNames.remove(target.absolutePath)
                StoragePrefs.forgetExternalStagingClaim(
                    appContext, target.absolutePath
                )
                throw IOException("Final claim note commit failed")
            }
            target to unique
        }
        val (target, unique) = claimed
        fun forgetClaims() {
            inFlightStagingNames.remove(target.absolutePath)
            StoragePrefs.forgetExternalStagingClaim(appContext, target.absolutePath)
            StoragePrefs.forgetFinalClaim(appContext, target.absolutePath)
        }
        var provenOurs = false
        fun deleteRowAndForget(uri: android.net.Uri) {
            // Issue #2979: baris yang belum terbukti milik kita
            // bisa menunjuk berkas asing yang muncul di celah
            // klaim; menghapus baris MediaStore ikut menghapus
            // berkasnya. Berkas berisi tak terbukti milik kita =
            // tinggalkan baris+berkas, lupakan klaim saja.
            if (!provenOurs && target.exists() && target.length() > 0L) {
                forgetClaims()
                noteSecondaryDiagnostic(
                    "MediaStore DATA foreign file kept: " + target.absolutePath
                )
                return
            }
            val deleted = runCatching { resolver.delete(uri, null, null) }
                .getOrDefault(0)
            // Issue #2533: baris DAN berkas wajib sama-sama terbukti
            // hilang; salah satu tertinggal = klaim dipertahankan.
            val rowGone = deleted > 0 || runCatching {
                resolver.query(uri, arrayOf("_id"), null, null, null)
                    ?.use { c -> !c.moveToFirst() } ?: false
            }.getOrDefault(false)
            if (dataClaimForgetAllowed(deleted, rowGone, target.exists())) {
                forgetClaims()
            } else {
                // Baris/berkas tertinggal: klaim dipertahankan agar
                // sapuan klaim membuangnya sesudah tua, bukan yatim
                // tanpa catatan (issue #2430).
                inFlightStagingNames.remove(target.absolutePath)
                noteSecondaryDiagnostic(
                    "MediaStore DATA cleanup failed, claim kept for sweep: " +
                        target.absolutePath
                )
            }
        }
        // Cek ulang tepat sebelum insert (issue #2979): berkas/
        // baris asing senama yang muncul sesudah klaim nama di
        // dalam kunci tak boleh ditruncate; kueri gagal juga
        // menolak (fail-closed), writer belum terkonsumsi jadi
        // rute berikut aman dicoba.
        val preInsertSizes = mediaStoreDataRowSizes(target.absolutePath)
        if (preInsertSizes == null || preInsertSizes.isNotEmpty() ||
            (target.exists() && target.length() > 0L)
        ) {
            noteSecondaryDiagnostic(
                "MediaStore DATA target appeared before insert: " +
                    target.absolutePath
            )
            forgetClaims()
            return null
        }
        val values = ContentValues().apply {
            put(MediaStore.Files.FileColumns.DATA, target.absolutePath)
            put(MediaStore.Files.FileColumns.DISPLAY_NAME, unique)
            put(MediaStore.Files.FileColumns.MIME_TYPE, MimeTypes.forFile(unique))
        }
        val insertResult = runCatching {
            resolver.insert(MediaStore.Files.getContentUri("external"), values)
        }
        val uri = insertResult.getOrNull() ?: run {
            noteSecondaryDiagnostic(
                "MediaStore DATA insert ${target.absolutePath}: " +
                    (insertResult.exceptionOrNull()?.let {
                        it.javaClass.simpleName
                    } ?: "returned null")
            )
            // Insert gagal bisa tetap membuat berkas 0 byte di
            // sebagian provider: klaim hanya dilupakan bila berkas
            // terbukti tak ada.
            // Berkas berisi di titik ini bukan buatan insert yang
            // gagal: klaim dilupakan agar sapuan tak menghapus
            // berkas asing itu (issue #2979).
            if (!target.exists() || target.length() > 0L) forgetClaims()
            else inFlightStagingNames.remove(target.absolutePath)
            return null
        }
        // Buka mode append, bukan "wt" (issue #2979): truncate
        // tak pernah terjadi, dan ukuran FD terbukti 0 sebelum
        // byte pertama -- berkas asing berisi yang muncul di
        // celah klaim-insert tetap utuh dan rute ini batal.
        val pfd = runCatching {
            resolver.openFileDescriptor(uri, "wa")
        }.getOrNull()
        if (pfd == null) {
            noteSecondaryDiagnostic(
                "MediaStore DATA open ${target.absolutePath}: returned null"
            )
            deleteRowAndForget(uri)
            return null
        }
        val fdSize = runCatching {
            android.system.Os.fstat(pfd.fileDescriptor).st_size
        }.getOrNull()
        if (!dataClaimSafeToWrite(fdSize)) {
            runCatching { pfd.close() }
            noteSecondaryDiagnostic(
                "MediaStore DATA foreign file size $fdSize kept: " +
                    target.absolutePath
            )
            // Jangan deleteRowAndForget: baris ini bisa menunjuk
            // berkas asing itu dan delete ikut menghapusnya.
            forgetClaims()
            return null
        }
        provenOurs = true
        val output = FileOutputStream(pfd.fileDescriptor)
        // Hitung byte yang benar-benar ditulis (issue #2812):
        // target.length() di folder sekunder tak terbaca File
        // mentah bisa 0 walau berkas berisi, dan SIZE 0 yang
        // tertinggal membuat sapuan klaim menghapus terbitan sah.
        var writtenBytes = 0L
        val counting = object : FilterOutputStream(output) {
            override fun write(b: Int) {
                out.write(b); writtenBytes++
            }
            override fun write(b: ByteArray, off: Int, len: Int) {
                out.write(b, off, len); writtenBytes += len
            }
        }
        try {
            writer(counting)
            counting.flush()
        } catch (e: Exception) {
            runCatching { pfd.close() }
            deleteRowAndForget(uri)
            throw e
        }
        runCatching { pfd.close() }
        // SIZE baris wajib terverifikasi baca-balik (issue #2812),
        // termasuk terbitan 0 byte: hasil update yang diabaikan
        // dulu meninggalkan SIZE basi sebagai satu-satunya bukti
        // terbit bagi sapuan klaim yang bangkit lagi.
        var sizeVerified = false
        repeat(2) {
            if (sizeVerified) return@repeat
            runCatching {
                resolver.update(
                    uri,
                    ContentValues().apply {
                        put(MediaStore.Files.FileColumns.SIZE, writtenBytes)
                    },
                    null, null
                )
                sizeVerified = resolver.query(
                    uri, arrayOf(MediaStore.Files.FileColumns.SIZE),
                    null, null, null
                )?.use { c ->
                    c.moveToFirst() && !c.isNull(0) &&
                        c.getLong(0) == writtenBytes
                } ?: false
            }
        }
        if (!sizeVerified) {
            noteSecondaryDiagnostic(
                "MediaStore DATA SIZE unverified: " + target.absolutePath
            )
        }
        // Baca balik nama/path AKTUAL provider (issue #2443):
        // provider bisa mengunikkkan/menormalisasi DISPLAY_NAME
        // atau DATA, dan filePath tebakan dari nama diminta lalu
        // menunjuk berkas yang tak ada/salah. Gagal baca balik =
        // pertahankan nama diminta sebagai fallback.
        val actual = runCatching {
            resolver.query(
                uri,
                arrayOf(
                    MediaStore.Files.FileColumns.DATA,
                    MediaStore.Files.FileColumns.DISPLAY_NAME
                ),
                null, null, null
            )?.use { c ->
                if (!c.moveToFirst()) null
                else c.getString(0) to c.getString(1)
            }
        }.getOrNull()
        // Klaim dilupakan segera sesudah tulis sukses + SIZE baris
        // diperbarui + baca-balik nama aktual (issue #2748): tak ada
        // alasan klaim atas nama final terbit hidup lebih lama dari
        // titik ini -- proses mati sesudahnya membangkitkan klaim
        // atas berkas sah, dan sapuan wajib mengenalinya sebagai
        // terbit (perlindungan path final + vonis baris DATA).
        forgetClaims()
        MediaLibrary.invalidateScanCache()
        val actualData = actual?.first?.takeIf { it.isNotEmpty() }
        val actualName = actual?.second?.takeIf { it.isNotEmpty() }
            ?: actualData?.let { File(it).name } ?: unique
        return if (actualData != null) {
            val actualParent = File(actualData).parent ?: folderPath
            PublishResult(
                contentUri = uri.toString(),
                fileName = actualName,
                filePath = actualData,
                parentCanon = rewrittenParentCanon(
                    actualParent,
                    runCatching {
                        File(actualParent).canonicalFile.absolutePath
                    }.getOrNull()
                )
            )
        } else {
            PublishResult(
                contentUri = uri.toString(),
                fileName = actualName
            ).withSecondaryFilePath(folderPath)
        }
    }

    /**
     * Tulis lewat ExternalStorageProvider langsung (issue #2424):
     * provider dokumen volume eksternal tetap ada walau DocumentsUI
     * (pemilih folder) tak terpasang di STB, jadi URI pohonnya
     * dibangun dari path tujuan tanpa hibah. Sebagian ROM menolak
     * tanpa hibah — kegagalannya dicatat ke diagnostik dan pemanggil
     * jatuh ke jalur berikut sebelum writer terkonsumsi.
     */
    private fun writeViaExternalStorageProvider(
        folderPath: String,
        fileName: String,
        writer: (OutputStream) -> Unit
    ): PublishResult? {
        if (!VolumePaths.isSecondaryVolumePath(folderPath)) return null
        val segments = folderPath.trim('/').split('/').filter { it.isNotEmpty() }
        // /storage/<volume>/<relatif...>
        if (segments.size < 2 || segments[0] != "storage") return null
        val volume = segments[1]
        val relativeSegments = segments.drop(2)
        val relative = relativeSegments.joinToString("/")
        val docId = if (relative.isEmpty()) "$volume:" else "$volume:$relative"
        val safeVolume = redactDiagnosticVolume(volume)
        val safeDocId = redactDiagnosticDocId(docId)
        // Folder tujuan yang belum ada dibuatkan segmen demi segmen
        // dari akar volume (issue #2431, pola safTreeForFolder):
        // dulu pohon langsung dibangun ke folder tujuan sehingga
        // subfolder baru selalu ditolak provider dan publish gagal
        // total walau induknya ada.
        val rootUri = android.provider.DocumentsContract.buildTreeDocumentUri(
            "com.android.externalstorage.documents", "$volume:"
        )
        var tree = runCatching {
            DocumentFile.fromTreeUri(appContext, rootUri)
        }.getOrNull() ?: return null
        for (segment in relativeSegments) {
            val child = runCatching { tree.findFile(segment) }.getOrNull()
            tree = when {
                child != null && child.isDirectory -> child
                child == null -> runCatching { tree.createDirectory(segment) }
                    .getOrNull() ?: run {
                        // Segmen + volume disamarkan di sumber
                        // (issue #2626): pesan tanpa garis miring
                        // lolos mentah dari redactDiagnosticText,
                        // jadi nama subfolder pribadi + UUID volume
                        // penuh ikut ke ekspor log.
                        noteSecondaryDiagnostic(
                            "ExternalStorageProvider cannot create subfolder " +
                                "… under $safeVolume:"
                        )
                        return null
                    }
                else -> {
                    noteSecondaryDiagnostic(
                        "ExternalStorageProvider … under " +
                            "$safeVolume: is not a directory"
                    )
                    return null
                }
            }
        }
        val result = writeCustomFolderTree(fileName, tree, writer)
        if (result == null) {
            noteSecondaryDiagnostic(
                "ExternalStorageProvider tree " +
                    "create/write refused: $safeDocId"
            )
        }
        // Baca balik nama AKTUAL dokumen (issue #2443) sebelum
        // filePath pasangan disusun dari nama diminta.
        val actualName = result?.contentUri?.let { uriStr ->
            runCatching {
                DocumentFile.fromSingleUri(appContext, uriStr.toUri())?.name
            }.getOrNull()?.takeIf { it.isNotEmpty() }
        }
        return result
            ?.let { if (actualName != null) it.copy(fileName = actualName) else it }
            ?.withSecondaryFilePath(folderPath)
    }

    /**
     * Tulis lewat mount /mnt/media_rw (issue #2424): sebagian ROM
     * TV membiarkan aplikasi menulis di sana walau /storage/<volume>
     * ditolak. Diuji dengan berkas probe sebelum writer terkonsumsi.
     */
    private fun writeViaMediaRwPath(
        folderPath: String,
        fileName: String,
        writer: (OutputStream) -> Unit
    ): PublishResult? {
        if (!VolumePaths.isSecondaryVolumePath(folderPath)) return null
        val segments = VolumePaths.normalizeLexically(folderPath.trim())
            .trim('/').split('/').filter { it.isNotEmpty() }
        if (segments.size < 2 || segments[0] != "storage") return null
        val mediaRwDir = File(
            "/mnt/media_rw/" + segments.drop(1).joinToString("/")
        )
        // Subfolder baru dibuat segmen demi segmen (issue #2534).
        if (!ensureDirSegments(
                File("/mnt/media_rw/" + segments[1]), segments.drop(2)
            )
        ) {
            noteSecondaryDiagnostic(
                "media_rw cannot create ${mediaRwDir.absolutePath}"
            )
            return null
        }
        val probeOk = probeWritableDirectory(mediaRwDir) { noteProbeLeftover(it) }
        if (!probeOk) {
            noteSecondaryDiagnostic(
                "media_rw probe ${mediaRwDir.absolutePath}: not writable"
            )
            return null
        }
        val result = writePlainFileStaged(mediaRwDir, fileName, writer)
        return result.withSecondaryFilePath(folderPath)
    }

    /**
     * Tulis lewat view runtime FUSE (issue #2424): log v1.2.448
     * membuktikan /storage/<volume> adalah view default baca-saja,
     * /mnt/media_rw tak terlihat dari namespace aplikasi, dan
     * MediaStore menolak buka stream tanpa WRITE_MEDIA_STORAGE —
     * tetapi mount /mnt/runtime/write/<volume> ada. View write
     * adalah view yang sama yang memberi tulis volume primer ke
     * pemegang WRITE_EXTERNAL_STORAGE; di sebagian ROM TV view ini
     * juga menembus volume sekunder (jalan yang dipakai file
     * manager tanpa root). Diuji probe sebelum writer terkonsumsi.
     */
    private fun writeViaRuntimePath(
        folderPath: String,
        fileName: String,
        writer: (OutputStream) -> Unit
    ): PublishResult? {
        if (!VolumePaths.isSecondaryVolumePath(folderPath)) return null
        val segments = VolumePaths.normalizeLexically(folderPath.trim())
            .trim('/').split('/').filter { it.isNotEmpty() }
        if (segments.size < 2 || segments[0] != "storage") return null
        for (view in listOf("write", "default", "read")) {
            val dir = File(
                "/mnt/runtime/$view/" + segments.drop(1).joinToString("/")
            )
            // Subfolder baru dibuat segmen demi segmen (issue #2534).
            if (!ensureDirSegments(
                    File("/mnt/runtime/$view/" + segments[1]),
                    segments.drop(2)
                )
            ) {
                noteSecondaryDiagnostic(
                    "runtime $view cannot create ${dir.absolutePath}"
                )
                continue
            }
            val probeOk = probeWritableDirectory(dir) { noteProbeLeftover(it) }
            if (!probeOk) {
                noteSecondaryDiagnostic(
                    "runtime $view probe ${dir.absolutePath}: not writable"
                )
                continue
            }
            val result = try {
                writePlainFileStaged(dir, fileName, writer)
            } catch (e: Exception) {
                // Probe sukses bukan jaminan klaim/tulis sukses
                // (issue #2429): view berikut masih boleh dicoba
                // selama writer belum terkonsumsi; sesudah
                // terkonsumsi sebab asli wajib naik apa adanya.
                if (writerConsumed(writer)) throw e
                noteSecondaryDiagnostic(
                    "runtime $view write ${dir.absolutePath}: " +
                        e.javaClass.simpleName
                )
                continue
            }
            return result.withSecondaryFilePath(folderPath)
        }
        return null
    }

    /** Folder yang boleh masuk rantai sekunder, atau null bila
     *  rantai tak dibutuhkan/tak diizinkan (issue #2428):
     *  - bukan volume sekunder (termasuk primer/self) -> null,
     *    jalur mentah pemanggil yang menangani;
     *  - folder bisa ditulis mentah DAN lolos validasi-ulang
     *    preparedWriteDir (folder aplikasi SSD, All-files-access,
     *    WRITE_MEDIA_STORAGE) -> null, jalur mentah cukup;
     *  - selain itu folder dinormalisasi leksikal (`..` selesai
     *    sebelum docId/DATA/view dibangun) dan kanonikalnya wajib
     *    di dalam root tulis saat ini, atau persis sama dengan
     *    bentuk leksikalnya dan berbentuk folder pengguna yang
     *    sah -- symlink komponen yang menunjuk keluar root
     *    mengubah kanonikal sehingga tertolak di sini, sebelum
     *    probe/klaim apa pun dibuat di folder korban.
     *  Mengembalikan folder tujuan ternormalisasi leksikal. */
    private fun secondaryChainFolder(folderPath: String): String? {
        val normalized = VolumePaths.normalizeLexically(folderPath.trim())
        if (!VolumePaths.isSecondaryVolumePath(normalized)) return null
        val dir = File(normalized)
        if (dir.isDirectory && dir.canWrite() && validatedWriteDir(dir) != null) {
            return null
        }
        val canonical = runCatching { dir.canonicalFile.absolutePath }.getOrNull()
            ?: return null
        val allowed = secondaryChainAllowed(
            normalized = normalized,
            canonical = canonical,
            roots = canonicalWriteRoots(),
            userFolderAllowed = ServerSecurity.isUserFolderPathAllowed(
                canonical, Permissions.hasFullAccess(appContext)
            ) || ServerSecurity.isUserFolderPathAllowed(
                normalized, Permissions.hasFullAccess(appContext)
            )
        )
        // Bentuk leksikal yang dikembalikan: rute turunan membangun
        // view/docId/DATA dari segmen /storage/<volume>, sedangkan
        // kanonikal bisa berbentuk /mnt/... di sebagian ROM.
        return if (allowed) normalized else null
    }

    /** Rantai tulis volume sekunder tanpa hibah (issue #2424):
     *  MediaStore DATA (API <29) -> ExternalStorageProvider ->
     *  /mnt/media_rw; null = semua menolak sebelum writer
     *  terkonsumsi, pemanggil jatuh ke tulis mentah. */
    private fun writeSecondaryVolume(
        folderPath: String,
        fileName: String,
        writer: (OutputStream) -> Unit
    ): PublishResult? {
        // Gerbang kebutuhan + validasi-ulang (issue #2428): rantai
        // eksotis hanya untuk folder volume sekunder yang memang
        // tak bisa ditulis mentah, dan hanya sesudah foldernya
        // dinilai ulang saat tulis -- dulu rantai berjalan untuk
        // semua folder sebelum preparedWriteDir, mengikuti symlink
        // komponen dan segmen ".." mentah ke probe runtime,
        // docId ESP, dan DATA MediaStore.
        val folder = secondaryChainFolder(folderPath) ?: return null
        // Rantai tahan gagal per rute (issue #2429): rute yang
        // melempar SEBELUM writer terkonsumsi (klaim ditolak,
        // provider menolak) tak boleh memutus rute sesudahnya --
        // terutama publish yang writer-nya bisa diputar ulang.
        // Sesudah terkonsumsi, sebab asli naik apa adanya dan
        // rute berikut tak disentuh.
        var result: PublishResult? = null
        val routes: List<Pair<String, () -> PublishResult?>> = listOf(
            "runtime" to { writeViaRuntimePath(folder, fileName, writer) },
            "mediastore-data" to { writeViaMediaStoreData(folder, fileName, writer) },
            "external-storage-provider" to {
                writeViaExternalStorageProvider(folder, fileName, writer)
            },
            "media_rw" to { writeViaMediaRwPath(folder, fileName, writer) }
        )
        for ((routeName, route) in routes) {
            result = try {
                route()
            } catch (e: Exception) {
                if (writerConsumed(writer)) {
                    noteSecondaryDiagnostic(
                        "secondary write $routeName failed mid-write: " +
                            e.javaClass.simpleName
                    )
                    throw e
                }
                noteSecondaryDiagnostic(
                    "secondary write $routeName refused: " +
                        e.javaClass.simpleName
                )
                null
            }
            if (result != null) break
        }
        // Diagnostik tak mencemari buffer bukti (issue #2435):
        // rantai ini kini hanya berjalan untuk folder sekunder
        // yang memang membutuhkannya (gerbang kebutuhan), dan
        // keberhasilan hanya masuk log realtime -- buffer
        // diagnostik 8 entri untuk ekspor dipertahankan untuk
        // penolakan/kegagalan rute, bukan terdesak keluar oleh
        // baris sukses publish biasa.
        if (result != null) {
            // Baris sukses tak masuk buffer attempts, jadi
            // redaksinya di sini (issue #2683) -- path + nama
            // berkas mentah tak boleh ke ekspor log realtime.
            App.logEvent(
                "STORAGE " + redactDiagnosticText(
                    "secondary write OK: " +
                        "${result.filePath ?: folder}/$fileName"
                )
            )
        } else {
            noteSecondaryDiagnostic(
                "secondary write all routes refused: $folder/$fileName"
            )
        }
        return result
    }

    /** Tulis ulang locator hasil rute sekunder ke path /storage yang
     *  dilihat pengguna (issue #2425): filePath DAN jangkar
     *  parentCanon wajib berpindah bersama -- dulu hanya filePath
     *  yang ditulis ulang sedangkan parentCanon tetap path view
     *  (/mnt/runtime/write/...), sehingga dirStillCanonical atas
     *  induk /storage selalu false: checksum selalu gagal,
     *  organize selalu dilewati, dan deletePublished melewatkan
     *  hapus. Jangkar baru adalah kanonikal folder tujuan sebagaimana
     *  terlihat lewat /storage, persis yang dibandingkan konsumen
     *  (computeDigest/organize/delete) terhadap induk filePath. */
    private fun PublishResult.withSecondaryFilePath(folderPath: String): PublishResult =
        copy(
            filePath = File(folderPath, fileName).absolutePath,
            parentCanon = rewrittenParentCanon(
                folderPath,
                runCatching { File(folderPath).canonicalFile.absolutePath }.getOrNull()
            )
        )

    private fun writeCustomFolder(
        fileName: String,
        folderUri: Uri,
        writer: (OutputStream) -> Unit
    ): PublishResult? {
        // URI rusak tak boleh menggugurkan kaskade (issue #2437).
        val tree = runCatching {
            DocumentFile.fromTreeUri(appContext, folderUri)
        }.getOrNull() ?: return null
        return writeCustomFolderTree(fileName, tree, writer)
    }

    private fun writeCustomFolderTree(
        fileName: String,
        tree: DocumentFile,
        writer: (OutputStream) -> Unit
    ): PublishResult? = runCatching {
        // Staging SAF (issue #734): tulis ke dokumen `<nama>.part` lalu
        // rename ke nama final, sejajar cabang berkas polos — proses mati
        // di tengah tulis tak lagi meninggalkan dokumen terpotong bernama
        // final. Nama unik diputuskan di dalam kunci nama yang sama
        // seperti claimCustomDoc, tanpa membuat dokumen final lebih dulu.
        // Pembuatan dokumen staging ikut di DALAM kunci (issue #750,
        // pola claimCustomDoc yang menahan kunci melewati createFile):
        // kunci yang dilepas di antaranya membiarkan dua tulis paralel
        // bernama sama sama-sama membuat/memakai staging yang sama.
        // Tarian staging kini bersama stageIntoDoc (issue #1301);
        // perlakuan gagalnya dipertahankan persis: stream staging tak
        // terbuka = hasil null; dokumen/rename gagal = jatuh ke tulis
        // langsung (perilaku lama) sebagai jalan terakhir.
        when (val r = stageIntoDoc(tree, fileName, writer)) {
            is StageResult.Ok -> PublishResult(
                contentUri = r.doc.uri.toString(),
                fileName = r.unique
            )
            StageResult.OpenFailed -> return null
            is StageResult.RenameFailed -> {
                if (writerConsumed(writer)) {
                    // Writer sekali-pakai terkonsumsi + staging utuh
                    // dipertahankan untuk pemulihan (issue #2267):
                    // gagal jujur dengan sebab rename-nya, jangan
                    // jatuh ke kaskade yang hanya akan menabrak
                    // penjaga sekali-pakai (issue #2429). Klaim
                    // staging dipertahankan; sapuan klaim SAF
                    // menjangkaunya lewat URI pohon klaimnya.
                    throw IOException(
                        "Provider refused to rename staging file " +
                            "${r.stagingKey.substringAfter('|')} to " +
                            "$fileName; complete staging " +
                            "kept at ${r.doc.uri}"
                    )
                }
                // Writer bisa diputar ulang (publish): staging utuh
                // dibuang sebelum rute berikut menulis salinan kedua,
                // agar tak yatim permanen. Klaimnya hanya dilupakan
                // bila dokumen terbukti hilang (issue #2575): hapus
                // yang gagal meninggalkan staging yang masih tercatat
                // sehingga sapuan klaim bisa membuangnya.
                // Kunci klaim dari stageIntoDoc (issue #2685),
                // bukan doc.name ulang: nama null/kosong tak
                // cocok dengan fallback tercatat dan kueri nama
                // yang melempar lolos sebelum delete() jalan.
                deleteDocIfFile(r.doc)
                if (!runCatching { r.doc.exists() }.getOrDefault(true)) {
                    StoragePrefs.forgetExternalStagingClaim(
                        appContext, r.stagingKey
                    )
                }
                return null
            }
            StageResult.Unavailable -> writeCustomFolderDirect(tree, fileName, writer)
        }
    }.getOrElse { e ->
        // Kegagalan di tengah tulis tak boleh ditelan jadi null
        // (issue #2429): kaskade akan mencoba writer terkonsumsi
        // lagi dan sebab aslinya hilang.
        if (writerConsumed(writer)) throw e
        null
    }.also {
        // Jalur SAF tak melewati MediaStore/notifyMediaChanged, jadi
        // scanCache galeri wajib diinvalidasi eksplisit (issue #569):
        // tanpa ini berkas SAF baru tak tampil di galeri sampai TTL
        // cache (30/600 dtk) habis.
        if (it != null) MediaLibrary.invalidateScanCache()
    }

    /** Tulis langsung ke dokumen final SAF (jalan terakhir writeCustomFolder
     *  bila provider menolak rename staging, issue #734). */
    private fun writeCustomFolderDirect(
        tree: DocumentFile,
        fileName: String,
        writer: (OutputStream) -> Unit
    ): PublishResult? = runCatching {
        val (target, unique, createdDoc) = claimCustomDoc(tree, fileName) ?: return null
        // Stream gagal dibuka sesudah dokumen dibuat: dokumen 0-byte
        // yatim tertinggal selamanya di folder pengguna (tak dirujuk
        // item mana pun, tak tersapu pembersih partial). Buang dokumen
        // yang BARU dibuat panggilan ini; dokumen lama tak disentuh.
        // openOutputStream bisa MELEMPAR, bukan hanya null (issue
        // #2819, pola stageIntoDoc #1462): dokumen baru wajib
        // dibuang di kedua bentuk kegagalan, writer belum
        // terkonsumsi jadi null aman untuk kaskade berikut.
        val output = try {
            appContext.contentResolver.openOutputStream(target.uri, "wt")
        } catch (e: Exception) {
            if (createdDoc) deleteDocIfFile(target)
            return null
        } ?: run {
            if (createdDoc) deleteDocIfFile(target)
            return null
        }
        try {
            output.use { writer(it) }
        } catch (e: Exception) {
            // Buang hanya dokumen yang BARU dibuat panggilan ini
            // (pola #447, issue #645): claimCustomDoc bisa memberi
            // dokumen yang sudah ada (createdDoc == false) — menghapus
            // pada gagal tulis akan membuang berkas asing milik
            // pengguna/aplikasi lain yang kebetulan bernama sama.
            if (createdDoc) deleteDocIfFile(target)
            throw e
        }
        PublishResult(contentUri = target.uri.toString(), fileName = unique)
    }.getOrElse { e ->
        if (writerConsumed(writer)) throw e
        null
    }.also {
        // Jalur SAF tak melewati MediaStore/notifyMediaChanged, jadi
        // scanCache galeri wajib diinvalidasi eksplisit (issue #569):
        // tanpa ini berkas SAF baru tak tampil di galeri sampai TTL
        // cache (30/600 dtk) habis.
        if (it != null) MediaLibrary.invalidateScanCache()
    }

    private fun publishToCustomFolder(
        partial: File,
        fileName: String,
        folderUri: Uri
    ): PublishResult? {
        val tree = runCatching {
            DocumentFile.fromTreeUri(appContext, folderUri)
        }.getOrNull() ?: return null
        return publishToCustomTree(partial, fileName, tree)
    }

    private fun publishToCustomTree(
        partial: File,
        fileName: String,
        tree: DocumentFile
    ): PublishResult? = runCatching {
        // Staging SAF (issue #746): salin ke `<nama>.part` lalu rename,
        // pola writeCustomFolder (#734) — proses mati di tengah salin tak
        // lagi meninggalkan dokumen terpotong bernama final di folder
        // pengguna. Nama unik dipilih di dalam kunci nama TANPA membuat
        // dokumen final lebih dulu agar rename bisa mendarat.
        val staged = copyToStagingDoc(tree, fileName) { out ->
            // Baca .part TANPA mengikuti symlink (#1947).
            openNoFollowInput(partial).use { input -> input.copyTo(out, IO_BUF) }
        }
        if (staged != null) {
            val (stagedDoc, stagedUnique) = staged
            deletePartialAfterPublish(partial)
            return@runCatching PublishResult(contentUri = stagedDoc.uri.toString(), fileName = stagedUnique)
        }
        // Jalan terakhir: tulis langsung ke dokumen final (perilaku lama).
        val (target, unique, createdDoc) = claimCustomDoc(tree, fileName) ?: return null
        // Sama seperti writeCustomFolder: stream null sesudah dokumen
        // dibuat meninggalkan yatim 0-byte — buang yang baru dibuat.
        // openOutputStream bisa MELEMPAR, bukan hanya null (issue
        // #2819, pola stageIntoDoc #1462): dokumen baru wajib
        // dibuang di kedua bentuk kegagalan, writer belum
        // terkonsumsi jadi null aman untuk kaskade berikut.
        val output = try {
            appContext.contentResolver.openOutputStream(target.uri, "wt")
        } catch (e: Exception) {
            if (createdDoc) deleteDocIfFile(target)
            return null
        } ?: run {
            if (createdDoc) deleteDocIfFile(target)
            return null
        }
        try {
            output.use { out ->
                // Baca .part TANPA mengikuti symlink (#1947).
                openNoFollowInput(partial).use { input -> input.copyTo(out, IO_BUF) }
            }
        } catch (e: Exception) {
            // Salinan gagal di tengah jalan: buang target setengah-tulis agar
            // tidak jadi file korup yatim (sama seperti writeCustomFolder) —
            // tetapi hanya bila dokumen itu BARU dibuat panggilan ini
            // (pola #447, issue #645); dokumen lama milik pihak lain
            // tidak boleh ikut terhapus.
            if (createdDoc) deleteDocIfFile(target)
            throw e
        }
        deletePartialAfterPublish(partial)
        PublishResult(contentUri = target.uri.toString(), fileName = unique)
    }.getOrNull().also {
        // Sama seperti writeCustomFolder (issue #569).
        if (it != null) MediaLibrary.invalidateScanCache()
    }

    private fun publishToTextFolder(
        partial: File,
        fileName: String,
        folder: String
    ): PublishResult? {
        // Folder teks volume sekunder (issue #2424): jalur SAF yang
        // sama seperti publishToPath.
        safTreeForFolder(folder)?.let { tree ->
            publishToCustomTree(partial, fileName, tree)?.let { return it }
        }
        writeSecondaryVolume(folder, fileName) { out ->
            openNoFollowInput(partial).use { it.copyTo(out, IO_BUF) }
        }?.let {
            deletePartialAfterPublish(partial)
            return it
        }
        return runCatching {
            // Validasi-ulang saat tulis (#1639): folder teks bisa menunjuk
            // ke symlink yang ditanam sesudah admission.
            val dir = preparedWriteDir(File(folder)) ?: return null
            publishFileIntoDir(partial, dir, fileName)
        }.getOrNull()
    }

    fun freeBytes(): Long = freeBytesOrNull() ?: 0L

    /** Null bila StatFs gagal dibaca (issue #810): pemanggil yang
     *  menjaga unduhan BERJALAN harus bisa membedakan 'ruang habis'
     *  dari 'tidak tahu', agar glitch sesaat tak terbaca sebagai ruang
     *  0 dan membatalkan unduhan sehat. Pemanggil pra-terbang tetap
     *  memakai freeBytes() yang gagal-tertutup (0). */
    fun freeBytesOrNull(): Long? = runCatching {
        StatFs(downloadDir.absolutePath).availableBytes
    }.getOrNull()

    /** Memo ruang bebas untuk PENJAGA RUANG BERJALAN saja
     *  (issue #1458): penjaga di loop segmen + single-stream menilai
     *  ruang 1x/detik PER SEGMEN (hingga 8x/detik per item) atas path
     *  yang sama, jadi vonis dalam jendela ±1 detik boleh dipakai
     *  bersama. Sengaja BUKAN di dalam freeBytesOrNull/destinationFreeBytes:
     *  pemanggil pra-terbang dan pemeriksa mutlak lain (cek awal
     *  attempt, freeSpaceBytesFor upload, StorageCleanup) wajib tetap
     *  segar. Kegagalan StatFs (null) TIDAK di-memo — tick berikutnya
     *  mencoba lagi, persis perilaku lama. Jam monoton (nanoTime) agar
     *  perubahan jam dinding tak memperpanjang umur memo. Memo kini
     *  per-direktori (fitur .part folder tujuan): item yang partial-nya
     *  di volume lain tak boleh berbagi vonis dengan volume internal. */
    private val freeBytesMemo =
        java.util.concurrent.ConcurrentHashMap<String, Pair<Long, Long>>()

    fun freeBytesOrNullMemoized(): Long? = freeBytesOrNullMemoized(downloadDir)

    fun freeBytesOrNullMemoized(dir: File): Long? {
        val key = dir.absolutePath
        val nowMs = System.nanoTime() / 1_000_000
        freeBytesMemo[key]?.let { (value, at) ->
            if (freeBytesMemoFresh(nowMs - at)) return value
        }
        val value = statFsAvailableBytes(dir) ?: return null
        freeBytesMemo[key] = value to nowMs
        return value
    }

    /** StatFs [dir] dengan naik ke induk terdekat yang ada (satu
     *  filesystem yang sama, pola statFsDirForFolderPath): folder
     *  tujuan partial bisa belum dibuat saat penjaga ruang menilai —
     *  partialDir baru membuatnya saat berkas pertama ditulis, dan
     *  publish memang membuatkan folder tujuan yang belum ada.
     *  Menilai path yang belum ada sebagai tak terbaca/0 akan memicu
     *  vonis "penyimpanan hampir penuh" palsu untuk unduhan sah. */
    private fun statFsAvailableBytes(dir: File): Long? {
        var cur: File? = dir
        while (cur != null && !cur.exists()) cur = cur.parentFile
        val base = cur ?: return null
        return runCatching { StatFs(base.absolutePath).availableBytes }.getOrNull()
    }

    /** Ruang bebas volume partial [item], gagal-tertutup (0) — untuk
     *  gerbang awal attempt (pola freeBytes pra-terbang). */
    fun partialFreeBytes(item: DownloadItem): Long =
        statFsAvailableBytes(partialDirReadOnly(item)) ?: 0L

    /** Ruang bebas volume partial [item] SEGAR tanpa memo, null
     *  bila tak terbaca (issue #2736): penjaga agregat antar
     *  unduhan paralel menilai ruang sesudah tiap ambang byte
     *  gabungan, memo ±1 detik akan menutupi pengisian cepat. */
    fun partialFreeBytesOrNull(item: DownloadItem): Long? =
        statFsAvailableBytes(partialDirReadOnly(item))

    /** Ruang bebas volume partial [item], null bila tak terbaca, memo
     *  ±1 detik — untuk penjaga ruang berjalan (pola #781/#810/#1458):
     *  sejak .part bisa hidup di folder tujuan, volume yang dinilai
     *  adalah volume folder partial item itu, bukan selalu internal. */
    fun partialFreeBytesOrNullMemoized(item: DownloadItem): Long? =
        freeBytesOrNullMemoized(partialDirReadOnly(item))

    /** Ruang bebas minimum di semua volume tujuan, atau null bila
     *  SEMUA volume gagal dibaca (issue #1683). Null ini penting:
     *  StatFs yang gagal bukan bukti ruang habis — pemanggil yang
     *  memicu aksi destruktif (StorageCleanup.runIfLow) wajib
     *  membedakan 'tidak tahu' dari 0 dan tidak menyapu. */
    fun destinationFreeBytesOrNull(folderPath: String = ""): Long? {
        // Partial download ditulis di downloadDir internal dan tmp upload di
        // cacheDir; folder teks hanya salah satu tujuan publish. Guard
        // storage-menipis harus memakai volume tersempit di antaranya,
        // bukan hanya folder teks (volume adopted bisa berbeda-beda).
        var free: Long? = freeBytesOrNull()
        // Stat gagal (volume tak terpasang) jangan meracuni hitungan jadi 0
        // (semua download ditolak palsu): abaikan volume yang gagal dibaca.
        runCatching { StatFs(appContext.cacheDir.absolutePath).availableBytes }
            .getOrNull()?.let { free = minFreeBytes(free, it) }
        // Di API <29 folder Download publik adalah folder partial +
        // terbit untuk tujuan "download"/kaskade (di API 29+ keduanya
        // MediaStore/internal): volumenya wajib ikut dinilai, kalau
        // tidak penjaga ruang menilai volume internal untuk byte yang
        // mendarat di penyimpanan bersama (fitur .part folder tujuan).
        if (Build.VERSION.SDK_INT < 29) {
            runCatching { StatFs(publicDownloadDirPath()).availableBytes }
                .getOrNull()?.let { free = minFreeBytes(free, it) }
        }
        // Folder teks yang belum ada dinilai dari leluhur yang ada
        // (issue #2543, pola statFsDirForFolderPath): publish akan
        // membuatnya, jadi volume penuhnya wajib ikut memicu
        // sapuan low-storage.
        StoragePrefs.getTextFolder(appContext)?.let { textFolder ->
            statFsDirForFolderPath(textFolder)?.let { dir ->
                runCatching { StatFs(dir.absolutePath).availableBytes }
                    .getOrNull()?.let { free = minFreeBytes(free, it) }
            }
        }
        // Tujuan custom `f:` bisa berada di volume lain (SD card): tanpa ini,
        // guard memakai angka volume internal sehingga lolos saat kartu penuh
        // atau menolak palsu saat internal sempit tapi kartu lega.
        statFsDirForFolderPath(folderPath)?.let { dir ->
            runCatching { StatFs(dir.absolutePath).availableBytes }
                .getOrNull()?.let { free = minFreeBytes(free, it) }
        }
        return free
    }

    /** Varian gagal-tertutup (0) untuk pemanggil pra-terbang
     *  (DownloadEngine.freeSpaceBytes / freeSpaceBytesFor): gagal baca
     *  tetap menolak unduhan baru, seperti sebelumnya. */
    fun destinationFreeBytes(folderPath: String = ""): Long =
        destinationFreeBytesOrNull(folderPath) ?: 0L

    fun sidecarChecksum(item: DownloadItem): Pair<String, String>? {
        val path = item.filePath ?: return null
        val file = File(path)
        val parent = file.parentFile ?: return null
        val base = file.name
        // Urutan dari yang terkuat (issue #1142): loop di bawah berhenti
        // pada sidecar PERTAMA yang ada, dan berkas boleh membawa
        // beberapa sidecar sekaligus — MD5 dulu membuat checksum lemah
        // menang atas SHA-256 untuk berkas yang sama.
        val algos = mapOf(".sha256" to "SHA-256", ".sha1" to "SHA-1", ".md5" to "MD5")
        for ((ext, algo) in algos) {
            val side = File(parent, base + ext)
            if (side.exists()) {
                // Sidecar checksum hanya butuh baris pertama; tolak file jumbo agar readText tak OOM.
                if (!isSidecarWithinLimit(side.length())) continue
                // Baca BERBATAS (#1642): cek length() di atas bukan
                // jaminan — berkas bisa tumbuh/diganti sebelum dibaca,
                // dan readText() tak terbatas akan mengalokasi string
                // jauh lebih besar dari 8192 byte. null = melewati
                // batas saat dibaca (TOCTOU) -> lewati seperti jumbo.
                // Buka TANPA mengikuti symlink (issue #2061, seperti
                // salinan sidecar move() #2008): symlink sidecar yang
                // ditanam ke berkas korban membuat open GAGAL (ELOOP)
                // alih-alih isi korban terbaca sebagai ekspektasi.
                val bytes = runCatching {
                    openNoFollowInput(side).use { ins ->
                        readBoundedInput(ins, SIDECAR_MAX_BYTES)
                    }
                }.getOrNull() ?: continue
                val first = String(bytes, Charsets.UTF_8).trim().split(WHITESPACE_RE).firstOrNull().orEmpty()
                // Validasi eksak per algoritma (issue #347): token
                // diterima hanya bila panjangnya pas (MD5 32, SHA-1 40,
                // SHA-256 64) dan seluruhnya heksadesimal. Token cacat
                // diabaikan (dianggap tanpa checksum) daripada menjadi
                // ekspektasi yang mustahil cocok.
                val token = first.lowercase(java.util.Locale.ROOT)
                val expectedLen = when (algo) {
                    "MD5" -> 32
                    "SHA-1" -> 40
                    else -> 64
                }
                if (token.length == expectedLen &&
                    token.all { it in '0'..'9' || it in 'a'..'f' }
                ) return algo to token
            }
        }
        return null
    }

    /** Lepas hibah tulis persisten yang tak lagi menaungi folder
     *  terkonfigurasi atau lokasi item mana pun (issue #2434). */
    private fun pruneStaleSafGrants(items: List<DownloadItem>) {
        val configured = configuredSafGrantPaths(appContext, items)
        val customUri = customFolderUri()?.toString()
        val resolver = appContext.contentResolver
        resolver.persistedUriPermissions
            .forEach { perm ->
                val grantPath = runCatching {
                    DocumentsContract.getTreeDocumentId(perm.uri)
                }.getOrNull()?.let { VolumePaths.treeDocumentIdToPath(it) }
                // Issue #2531: hibah baru diambil tetapi foldernya
                // belum tersimpan tak boleh dilepas sapuan yang
                // balapan (low-storage/startup).
                val needed = grantPruneDeferred(
                    StoragePrefs.recentSafGrantNotedAt(
                        appContext, perm.uri.toString()
                    ),
                    System.currentTimeMillis()
                ) || grantStillNeeded(
                    grantPath = grantPath,
                    configuredPaths = configured,
                    isCustomFolderUri = perm.uri.toString() == customUri
                )
                if (!needed) {
                    runCatching {
                        resolver.releasePersistableUriPermission(
                            perm.uri,
                            (if (perm.isReadPermission) {
                                android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION
                            } else {
                                0
                            }) or (if (perm.isWritePermission) {
                                android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                            } else {
                                0
                            })
                        )
                    }
                }
            }
    }

    /** Sapu berkas parsial/staging yatim. [includeExternalDirs] = false
     *  membatasi sapuan ke folder staging internal saja (issue #1445):
     *  fan-out listFiles folder tujuan luar (Download publik, folder
     *  teks, folder induk item) dan traversal pohon SAF dilewati —
     *  pemanggil start dingin menjadwalkan sapuan penuh terpisah
     *  sesudah start reda. */
    fun cleanupOrphanPartials(items: List<DownloadItem>, includeExternalDirs: Boolean = true): Long {
        // Kunci klaim kotor dicoba commit ulang dulu (issue
        // #2682) agar sapuan menilai catatan yang sudah mendarat.
        runCatching { StoragePrefs.retryPendingClaimCommits(appContext) }
        var freed = 0L
        var deletedInternal = false
        // Baris MediaStore pending yatim milik sendiri (issue #734) disapu
        // pada alur bersih-bersih yang sama.
        runCatching { sweepStalePendingMediaStoreRows() }
        // Path final item terdaftar (issue #2748): dilindungi dari
        // sapuan klaim final maupun sapuan staging eksternal --
        // klaim atas nama final yang tertinggal/bangkit lagi tak
        // boleh menyapu berkas yang sudah terbit. Bentuk mentah dan
        // bentuk induk-kanonikal sama-sama dimuat karena klaim
        // dicatat apa adanya saat tulis sedangkan sapuan folder
        // membandingkan path kanonikal.
        val protectedFinalPaths = buildSet {
            items.forEach { item ->
                item.filePath?.takeIf { it.startsWith("/") }?.let { fp ->
                    add(fp)
                    val f = File(fp)
                    val parent = f.parentFile
                    if (parent != null) {
                        val canonParent = runCatching {
                            parent.canonicalFile.absolutePath
                        }.getOrNull()
                        if (canonParent != null) add(File(canonParent, f.name).absolutePath)
                    }
                }
                item.folderPath?.takeIf { it.isNotBlank() }
                    ?.let { dirForFolderPath(it) }?.let { dir ->
                        val canonDir = runCatching { dir.canonicalFile }.getOrNull() ?: dir
                        add(File(canonDir, FileNames.safe(item.fileName)).absolutePath)
                        add(File(dir, FileNames.safe(item.fileName)).absolutePath)
                    }
            }
        }
        // Varian terunikkkan + subfolder auto-sort (issue #2812):
        // nama aktual terbitan bisa "film (1).mp4" di folder
        // tujuan/subfolder Videos-nya, bukan nama diminta persis;
        // target rename/organize yang item-nya belum terpersist
        // dan terbitan upload yang item-nya baru dibuat sesudah
        // saveStream sama-sama tertutup pola ini selama itemnya
        // terdaftar saat sapuan berjalan.
        val protectedVariants = buildList {
            val commonDirs = buildSet {
                add(downloadDir)
                add(File(publicDownloadDirPath()))
                StoragePrefs.getTextFolder(appContext)?.let { add(File(it)) }
            }
            items.forEach { item ->
                val baseName = FileNames.safe(item.fileName)
                val dirs = buildSet {
                    addAll(commonDirs)
                    item.folderPath?.takeIf { it.isNotBlank() }
                        ?.let { dirForFolderPath(it) }?.let { add(it) }
                    item.filePath?.takeIf { it.startsWith("/") }
                        ?.let { File(it).parentFile }?.let { add(it) }
                }
                val sub = subfolderFor(item.fileName)
                dirs.forEach { rawDir ->
                    val dir = runCatching { rawDir.canonicalFile }
                        .getOrNull() ?: rawDir
                    add(dir.absolutePath to baseName)
                    add(rawDir.absolutePath to baseName)
                    if (sub != null) {
                        add(File(dir, sub).absolutePath to baseName)
                        add(File(rawDir, sub).absolutePath to baseName)
                    }
                }
            }
        }
        // Klaim nama final 0 byte yatim (issue #749), alur yang sama.
        runCatching {
            sweepStaleFinalClaims(protectedFinalPaths, protectedVariants)
        }
        // Hibah SAF yatim dilepas (issue #2434): hibah persisten
        // tak pernah dilepas menumpuk sampai batas sistem, lalu
        // hibah yang masih dipakai bisa tercabut. Yang dipertahankan
        // hanya hibah folder kustom dan yang menaungi folder
        // terkonfigurasi / lokasi item terdaftar.
        if (includeExternalDirs) runCatching { pruneStaleSafGrants(items) }
        runCatching {
            val expected = buildSet {
                items.forEach { item ->
                    addAll(protectedPartialNames(item))
                    // Nama file FINAL item ikut dilindungi: file milik item
                    // yang dikenal tak pernah yatim, apa pun pola namanya
                    // (mis. final bernama persis "clip.part.2").
                    add(FileNames.safe(item.fileName))
                }
            }
            downloadDir.listFiles()?.forEach { f ->
                // Staging polos yang sedang ditulis bukan yatim
                // (issue #2289, asimetri SAF #1249): stall >2 jam
                // dulu membuat sapuan menghapusnya tengah tulis.
                if (f.absolutePath in inFlightStagingNames) return@forEach
                val name = f.name
                // Hanya berkas biasa bukan symlink (issue
                // #2955): direktori kosong bernama .part dulu
                // ikut terhapus, dan symlink .part terhapus
                // dengan freed sebesar berkas targetnya.
                if (isSweepablePartialFile(f.isFile, isPlantedSymlink(f)) &&
                    isSweepablePartial(name) &&
                    !isProtectedPartialName(name, expected)
                ) {
                    // Hapus file .part yang sudah tua (>2jam) supaya tidak menghapus
                    // file .part yang sedang aktif di-download.
                    val age = System.currentTimeMillis() - f.lastModified()
                    if (age > 2L * 60 * 60 * 1000) {
                        runCatching {
                            val size = f.length()
                            if (f.delete()) {
                                freed += size
                                deletedInternal = true
                            }
                        }
                    }
                }
            }
            // Direktori tujuan publish di LUAR downloadDir (issue #402):
            // staging `<nama>.part` dari publishFileIntoDir bisa tertinggal
            // di folder publik/teks/kustom saat proses mati di tengah
            // salin. Sapu HANYA staging yang kuncinya TERCATAT sebagai
            // klaim milik aplikasi (issue #1682,
            // shouldSweepExternalStaging) dan sudah tua >2 jam — di
            // folder milik pengguna pola nama saja tak aman: berkas
            // .part asing (mis. partial browser) yang kebetulan bernama
            // sama dengan item dikenal dulu ikut terhapus. Karena kunci
            // klaim adalah path/URI persis, cakupan per-direktori
            // (issue #412) kini melekat pada kuncinya sendiri. Sapuan
            // tak lagi bergantung pada daftar item: staging milik item
            // yang sudah tak ada di daftar pun tersapu selama klaimnya
            // tercatat. Batas yang disadari: folder tujuan yang tak
            // lagi dirujuk item mana pun dan bukan salah satu dari dua
            // tujuan bawaan tetap tak terjangkau.
            // Path partial item TERDAFTAR di folder tujuannya (fitur
            // .part folder tujuan): partial milik item yang masih ada
            // di daftar bukan yatim walau klaimnya sudah tua — cermin
            // perlindungan nama pada sapuan internal di atas, tetapi
            // berbentuk path karena sapuan folder luar menilai berkas
            // di direktorinya masing-masing.
            // SEMUA direktori kandidat resolver ikut dilindungi (issue
            // #1805): resolusi .part dinilai dari settings GLOBAL SAAT
            // INI (izin Akses Semua File, folder teks, folder tujuan),
            // jadi .part yang dibuat saat keadaan berbeda bisa berada
            // di direktori selain resolusi terkini — melindungi hanya
            // resolusi terkini membuat .part itu dinilai yatim dan
            // tersapu walau itemnya masih terdaftar, tepat saat izin
            // dicabut atau folder diganti sesudah .part dibuat.
            val protectedPaths = buildSet {
                // Nama final item terdaftar ikut dilindungi (issue
                // #2748), bukan hanya nama .part-nya.
                addAll(protectedFinalPaths)
                items.forEach { item ->
                    val dirs = buildSet {
                        add(downloadDir)
                        add(partialDirReadOnly(item))
                        item.folderPath?.takeIf { it.isNotBlank() }
                            ?.let { dirForFolderPath(it) }?.let { add(it) }
                        // Folder aplikasi SSD (issue #2427): .part
                        // item terdaftar di sana bukan yatim walau
                        // resolusi terkini sudah pindah folder.
                        partialDestPath(item)?.let { dest ->
                            secondaryAppPartialDir(dest, create = false)?.let { add(it) }
                        }
                        StoragePrefs.getTextFolder(appContext)?.let { add(File(it)) }
                        add(File(publicDownloadDirPath()))
                    }
                    dirs.forEach { rawDir ->
                        // Kanonikkan tiap direktori kandidat (issue
                        // #2009): sapuan membandingkan path KANONIKAL,
                        // jadi perlindungan ini wajib kanonikal juga —
                        // tanpa ini .part item terdaftar di folder yang
                        // jalurnya memuat symlink (mis. /sdcard) lolos
                        // dari perlindungan dan bisa tersapu.
                        val dir = runCatching { rawDir.canonicalFile }.getOrNull() ?: rawDir
                        add(File(dir, partialName(item.fileName)).absolutePath)
                        add(File(dir, FileNames.safe(item.fileName)).absolutePath)
                        item.segments.forEach { seg ->
                            add(File(dir, partialName(item.fileName, seg.index)).absolutePath)
                        }
                    }
                }
            }
            val recordedStagingEntries =
                StoragePrefs.externalStagingClaimEntries(appContext)
            val recordedStaging = recordedStagingEntries
                .map(::stagingClaimKey).toSet()
            val sweepDirs = mutableSetOf<File>()
            fun addSweepDir(dir: File) {
                sweepDirs.add(dir)
            }
            @Suppress("DEPRECATION")
            addSweepDir(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            )
            StoragePrefs.getTextFolder(appContext)?.let { addSweepDir(File(it)) }
            // Induk tiap klaim staging berkas tercatat (issue
            // #2427): folder aplikasi SSD tak dirujuk folderPath/
            // filePath item mana pun, jadi sapuan tak pernah
            // menjangkaunya dan .part yatim di sana menetap
            // selamanya. Klaim adalah catatan milik aplikasi
            // sendiri dan sapuan hanya menghapus yang tercatat +
            // tua + tak terlindungi, jadi induk klaim mana pun aman
            // ikut disapu -- termasuk sesudah itemnya dihapus.
            recordedStaging.forEach { key ->
                if (key.startsWith("/")) File(key).parentFile?.let { addSweepDir(it) }
            }
            items.forEach { item ->
                partialDestPath(item)?.let { dest ->
                    secondaryAppPartialDir(dest, create = false)?.let { addSweepDir(it) }
                }
                // Folder tujuan publish kustom item (issue #445): publish
                // yang mati di tengah salin meninggalkan staging di folder
                // folderPath, tetapi filePath item belum berpindah ke sana
                // sehingga folder itu tak pernah masuk peta sapu dan
                // staging-nya yatim permanen.
                // Lewat dirForFolderPath (issue #460): File() mentah atas
                // bentuk f:/storage/... adalah path relatif yang tak
                // pernah ditemukan loop sapu, sehingga folder f: lolos
                // dari #445 tanpa jejak. Bentuk m: memang bukan direktori
                // File dan helper mengembalikannya null.
                item.folderPath?.takeIf { it.isNotBlank() }
                    ?.let { dirForFolderPath(it) }
                    ?.let { addSweepDir(it) }
                item.filePath?.takeIf { it.startsWith("/") }
                    ?.let {
                        File(it).parentFile?.let { p ->
                            addSweepDir(p)
                        }
                    }
            }
            // Pohon SAF folder kustom (issue #1220): staging dokumen
            // "<nama>.part" dari publish/upload SAF tak terjangkau
            // sapuan File di atas karena DocumentFile bukan
            // java.io.File — proses mati di tengah salin meninggalkannya
            // yatim permanen. Aturan sama persis dengan sapuan folder
            // tujuan: hanya staging yang kuncinya tercatat sebagai klaim
            // milik aplikasi (issue #1682) dan berumur >2 jam.
            // lastModified 0 (provider tak memberi cap waktu) TIDAK
            // disapu: lebih aman yatim tertinggal daripada menghapus
            // staging yang sedang hidup. Tujuan move() sekali-pakai tak
            // tersimpan URI-nya, jadi di luar jangkauan sapuan ini
            // (batas yang disadari).
            // Semua lupa-klaim sapuan staging di bawah dibatch satu
            // commit di akhir (issue #2750).
            val sweptStagingKeys = mutableListOf<String>()
            if (includeExternalDirs) customFolderUri()?.let { uri ->
                runCatching {
                    val tree = DocumentFile.fromTreeUri(appContext, uri)
                    if (tree != null) {
                        val now = System.currentTimeMillis()
                        // Telusur rekursif berbatas (issue #1246):
                        // staging organizeByType hidup di SUBFOLDER
                        // pohon ini (Videos/, Music/, ...), bukan di
                        // akar — sapuan datar #1220 tak pernah
                        // mencapainya. Batas kunjungan menjaga pohon
                        // provider raksasa tetap murah.
                        var visited = 0
                        // Rotasi titik mulai per sapuan (issue #1269):
                        // urutan listFiles provider deterministik, jadi
                        // tanpa rotasi entri di ekor urutan tak pernah
                        // mencapai giliran sebelum cap 2048 habis di
                        // setiap sapuan. Offset yang bergeser membuat
                        // irisan yang tercakup berganti antar-sapuan.
                        val rotation = ++sweepRotation
                        fun sweepDoc(dir: DocumentFile, depth: Int) {
                            if (depth > 6 || visited > 2048) return
                            val children = dir.listFiles()
                            val ordered = if (children.size > 1) {
                                val off = rotation % children.size
                                children.drop(off) + children.take(off)
                            } else children.toList()
                            for (doc in ordered) {
                                if (++visited > 2048) return
                                if (doc.isDirectory) {
                                    sweepDoc(doc, depth + 1)
                                    continue
                                }
                                if (!doc.isFile) continue
                                val name = doc.name ?: continue
                                val stagingKey = dir.uri.toString() + "|" + name
                                val modified = doc.lastModified()
                                if (modified <= 0L) continue
                                if (!shouldSweepExternalStaging(stagingKey, recordedStaging, now - modified)) continue
                                // Sedang ditulis = bukan yatim (issue #1249).
                                // Kunci memakai URI DIREKTORI PEMILIK berkas
                                // (issue #1300): pendaftaran in-flight memakai
                                // tree folder tujuan tulis — untuk subfolder
                                // (mis. hasil organize) itu URI subfolder,
                                // bukan tree akar sapuan; kunci akar di sini
                                // membuat penjaga buta di semua subfolder.
                                if (stagingKey in inFlightStagingNames) continue
                                runCatching {
                                    val size = doc.length()
                                    if (doc.delete()) {
                                        freed += size
                                        sweptStagingKeys.add(stagingKey)
                                    }
                                }
                            }
                        }
                        sweepDoc(tree, 0)
                    }
                }
            }
            // Staging SAF berklaim di pohon mana pun (issue #2429):
            // sapuan pohon folder kustom di atas tak menjangkau
            // pohon ESP/move/organize, jadi staging rename-gagal di
            // sana yatim permanen. Kunci klaim sendiri memuat URI
            // pohon pemiliknya ("<uriPohon>|<nama>"), jadi sapu
            // langsung lewat klaimnya: hanya yang tercatat, tua
            // >2 jam, dan tak sedang ditulis. lastModified 0 tak
            // disapu (aturan yang sama dengan sapuan pohon).
            if (includeExternalDirs) {
                val now = System.currentTimeMillis()
                recordedStaging.forEach { key ->
                    if (!key.startsWith("content://")) return@forEach
                    if (key in inFlightStagingNames) return@forEach
                    val (treeUri, stagingName) = splitSafStagingKey(key)
                    if (treeUri.isEmpty() || stagingName.isEmpty()) return@forEach
                    runCatching {
                        val tree = DocumentFile.fromTreeUri(
                            appContext, treeUri.toUri()
                        ) ?: return@runCatching
                        val doc = tree.findFile(stagingName) ?: run {
                            // Dokumen sudah hilang: klaim selesai.
                            sweptStagingKeys.add(key)
                            return@runCatching
                        }
                        val modified = doc.lastModified()
                        if (modified <= 0L) return@runCatching
                        if (!shouldSweepExternalStaging(key, recordedStaging, now - modified)) {
                            return@runCatching
                        }
                        // Issue #2972: dokumen senama staging yang
                        // berbentuk direktori bukan staging milik
                        // aplikasi; jangan delete() (bisa rekursif),
                        // cukup lupakan klaimnya.
                        if (!runCatching { doc.isFile }.getOrDefault(false)) {
                            sweptStagingKeys.add(key)
                            return@runCatching
                        }
                        val size = doc.length()
                        if (doc.delete()) {
                            freed += size
                            sweptStagingKeys.add(key)
                        }
                    }
                }
            }
            val downloadCanon = runCatching { downloadDir.canonicalFile }.getOrNull()
            if (includeExternalDirs) sweepDirs.forEach { rawDir ->
                // Sapuan folder teks mentah (issue #2009, residu
                // #1995): kanonikkan direktori sapu SEGAR sebelum
                // listFiles — folder teks (atau induknya) yang ditukar
                // symlink ke folder korban membuat listFiles mentah
                // menelusuri korban, dan f.delete() menghapus berkas
                // korban yang namanya kebetulan sama dengan klaim lama.
                // Dengan induk kanonikal, f.absolutePath sudah
                // kanonikal dan hanya cocok dengan klaim tercatat bila
                // berkas itu memang staging milik aplikasi di folder
                // aslinya — berkas korban di folder lain tak cocok.
                val dir = runCatching { rawDir.canonicalFile }.getOrNull() ?: return@forEach
                if (!dir.isDirectory) return@forEach
                if (downloadCanon != null && dir == downloadCanon) return@forEach
                runCatching { dir.listFiles() }.getOrNull()?.forEach { f ->
                    if (!isSweepablePartialFile(f.isFile, isPlantedSymlink(f))) {
                        return@forEach
                    }
                    // Partial item terdaftar di folder tujuannya bukan
                    // yatim (fitur .part folder tujuan) — lihat
                    // protectedPaths di atas (dikanonikkan saat dibangun,
                    // #2009, agar tetap cocok dengan path kanonikal di sini).
                    if (isProtectedFinalPath(
                            f.absolutePath, protectedPaths,
                            protectedVariants
                        )
                    ) return@forEach
                    // Staging polos in-flight (issue #2289).
                    if (f.absolutePath in inFlightStagingNames) return@forEach
                    val age = System.currentTimeMillis() - f.lastModified()
                    // Klaim dibandingkan APA ADANYA seperti saat dicatat
                    // (#2009): klaim dicatat kanonikal saat tulis (dir
                    // hasil preparedWriteDir), dan mengkanonikkan ulang
                    // kunci tersimpan di sini justru mengikuti symlink
                    // yang ditukar lalu membuat penjaga lolos tautologis
                    // (jebakan yang sama dengan #2006) — berkas korban
                    // di folder lain punya kanonikal berbeda dari klaim
                    // sehingga tak cocok dan tak disapu.
                    if (!shouldSweepExternalStaging(f.absolutePath, recordedStaging, age)) return@forEach
                    // Klaim atas NAMA FINAL (rute MediaStore DATA
                    // mencatat staging pada path final itu sendiri):
                    // baris DATA yang SIZE-nya persis panjang berkas
                    // membuktikan berkas sudah terbit -- klaimnya
                    // tertinggal/bangkit lagi sesudah publish, jadi
                    // hanya catatannya yang dilupakan (issue #2748).
                    // Yatim terpotong SIZE barisnya masih 0 sedangkan
                    // berkasnya berisi, jadi tetap tersapu di bawah.
                    // Issue #2974: bukti DATA dinilai untuk nama
                    // apa pun -- terbitan sah bernama akhiran .part
                    // (clip.part) sebelumnya dilewati gerbang nama
                    // lalu tersapu walau SIZE barisnya persis.
                    val rowSizes = mediaStoreDataRowSizes(f.absolutePath)
                    if (rowSizes != null && dataRowProvesPublished(
                            rowSizes, f.length()
                        )
                    ) {
                        sweptStagingKeys.add(f.absolutePath)
                        return@forEach
                    }
                    // Issue #2975: kueri bukti gagal = jangan sapu,
                    // klaim dipertahankan (fail-closed).
                    if (!dataRowSweepAllowed(rowSizes, f.length())) {
                        return@forEach
                    }
                    runCatching {
                        val size = f.length()
                        // Periksa ulang SEBELUM hapus (pola #2006):
                        // induk bisa ditukar di antara listFiles dan
                        // delete() — kanonikal segar yang berbeda (atau
                        // berkas yang berubah jadi symlink) berarti
                        // kandidat bukan lagi berkas klaim itu.
                        val stable = runCatching { f.canonicalFile.parentFile }.getOrNull() == dir
                        if (stable && f.delete()) {
                            freed += size
                            sweptStagingKeys.add(f.absolutePath)
                        }
                    }
                }
            }
            // Pangkas klaim basi (issue #1682): kunci path-File yang
            // berkasnya sudah tak ada tak akan pernah tersapu lagi —
            // lupakan agar prefs tak membengkak. Klaim SAF
            // ("content://…") tak dipangkas di sini: keberadaannya tak
            // bisa dicek tanpa DocumentFile.
            if (includeExternalDirs) {
                recordedStaging.forEach { key ->
                    // #2363: exists()==false juga berarti volume SD
                    // belum terpasang/izin dicabut — hanya lupakan
                    // klaim bila induknya terbukti ada (volume
                    // terpasang) tetapi berkasnya sungguh hilang dan
                    // bukan symlink menggantung.
                    val f = File(key)
                    val parent = f.parentFile
                    if (key.startsWith("/") && !f.exists() &&
                        parent != null && parent.isDirectory &&
                        !isPlantedSymlink(f)
                    ) {
                        sweptStagingKeys.add(key)
                    }
                }
            }
            StoragePrefs.forgetExternalStagingClaimEntries(
                appContext,
                sweptStagingEntries(
                    recordedStagingEntries, sweptStagingKeys
                )
            )
        }
        // Partial video di downloadDir adalah entri galeri sungguhan
        // (blok pindai internal memang memuat .part): sapuan yang
        // menghapusnya wajib menginvalidasi cache pindai, kalau tidak
        // entri hantu bertahan sampai TTL habis (issue #624, sisa
        // kelas #595). Sapuan folder tujuan di atas tak terlihat
        // galeri (staging .part di sana tersaring ekstensi), jadi
        // hanya penghapusan internal yang memicu invalidasi.
        if (deletedInternal) MediaLibrary.invalidateScanCache()
        return freed
    }

    /** SIZE baris MediaStore DATA untuk [path], atau null bila tak
     *  ada baris/kueri gagal (issue #2748). */
    /** Catat probe tulis yang gagal dihapus sebagai klaim staging
     *  (issue #2755) dalam bentuk mentah dan kanonikal induknya,
     *  agar sapuan folder luar mengenalinya apa pun bentuk path
     *  yang dibandingkan. */
    private fun noteProbeLeftover(probe: File) {
        if (!StoragePrefs.noteExternalStagingClaim(
                appContext, probe.absolutePath
            )
        ) {
            App.logEvent("STORAGE probe leftover claim unrecorded")
        }
        val parent = probe.parentFile ?: return
        val canonParent = runCatching {
            parent.canonicalFile.absolutePath
        }.getOrNull() ?: return
        val canonPath = File(canonParent, probe.name).absolutePath
        if (canonPath != probe.absolutePath) {
            if (!StoragePrefs.noteExternalStagingClaim(appContext, canonPath)) {
                App.logEvent("STORAGE probe leftover claim unrecorded")
            }
        }
    }

    /** SIZE SEMUA baris DATA untuk [path] (issue #2812): baris
     *  ganda ber-DATA sama dulu dinilai dari baris pertama saja,
     *  dan SIZE null terbaca getLong 0 sehingga menyamar bukti
     *  terbit 0 byte. Null dipertahankan sebagai null. Seleksi
     *  sadar-kapital-FAT (issue #2932) sejajar kueri keunikan. */
    /** Null = kueri gagal (kursor null/exception provider),
     *  dibedakan dari daftar kosong = terbukti tak ada baris
     *  (issue #2975, fail-closed sejajar kueri keunikan #2573). */
    private fun mediaStoreDataRowSizes(path: String): List<Long?>? =
        runCatching {
            appContext.contentResolver.query(
                MediaStore.Files.getContentUri("external"),
                arrayOf(
                    MediaStore.Files.FileColumns.DATA,
                    MediaStore.Files.FileColumns.SIZE
                ),
                dataRowSelection(path),
                arrayOf(dataRowSelectionArg(path)),
                null
            )?.use { c ->
                val fat = StoragePrefs.isFatVolumePath(path)
                buildList {
                    while (c.moveToNext()) {
                        // Saring kapital Unicode di Kotlin (#2976):
                        // LIKE sefolder bisa memuat baris tetangga.
                        if (dataRowMatchesPath(c.getString(0), path, fat)) {
                            add(if (c.isNull(1)) null else c.getLong(1))
                        }
                    }
                }
            }
        }.getOrNull()

    private fun publishToMediaStore(partial: File, fileName: String): PublishResult {
        val result = runCatching {
            saveToMediaStore(fileName, null) { out ->
                // Baca .part TANPA mengikuti symlink (#1947).
                openNoFollowInput(partial).use { it.copyTo(out, IO_BUF) }
            }
        }.getOrNull()
        if (result != null) {
            deletePartialAfterPublish(partial)
            // Terbitan MediaStore tak punya path untuk
            // notifyMediaChanged: kosongkan cache scan galeri
            // secara eksplisit (issue #548).
            MediaLibrary.invalidateScanCache()
            return result
        }
        // Jatuh ke internal (#1643): MediaStore yang diminta gagal.
        return publishToInternal(partial, fileName).copy(fellBack = true)
    }

    @Suppress("DEPRECATION")
    private fun publishToPublicDir(partial: File, fileName: String): PublishResult {
        val publicDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        if (Environment.getExternalStorageState() == Environment.MEDIA_MOUNTED) {
            // Validasi-ulang saat tulis (#1639, issue #1949): sama
            // seperti writePublicDir — Downloads yang diganti symlink
            // ke luar root jatuh ke internal, bukan terbit ke korban.
            val dir = preparedWriteDir(publicDir)
            if (dir != null && dir.isDirectory && dir.canWrite()) {
                // Gagal terbit di folder publik -> fallback ke internal.
                runCatching { publishFileIntoDir(partial, dir, fileName) }
                    .getOrNull()?.let { return it }
            }
        }
        // Jatuh ke internal (#1643): Downloads publik yang diminta gagal.
        return publishToInternal(partial, fileName).copy(fellBack = true)
    }

    private fun publishToInternal(partial: File, fileName: String): PublishResult =
        publishFileIntoDir(partial, downloadDir, fileName)

    /** Terbitkan berkas partial ke nama final di [dir] tanpa menyalin
     *  byte ke nama final secara langsung (issue #372):
     *  - partial di direktori yang sama: rename langsung ke nama final
     *    yang sudah diklaim (O(1), atomik) — bukan salinan penuh.
     *  - partial di direktori lain: salin dulu ke staging bernama
     *    `<nama>.part` di direktori tujuan, lalu rename ke nama final.
     *  Dengan pola ini nama final tidak pernah berisi byte setengah
     *  jadi: kematian proses di tengah salin hanya meninggalkan
     *  partial/staging — di downloadDir disapu pemindaian yatim biasa,
     *  di direktori tujuan luar disapu cleanupOrphanPartials lewat
     *  pencocokan nama final item yang dikenal (issue #402) — dan
     *  rename dalam satu direktori bersifat atomik.
     *  Bila filesystem menolak rename menimpa berkas klaim (issue
     *  #719): byte disalin LENGKAP ke staging .part lebih dulu, klaim
     *  kosong dihapus, lalu staging di-rename ke nama final yang kini
     *  kosong. Salinan langsung ke nama final hanya jalan terakhir
     *  bila rename itu pun ditolak — satu-satunya titik di mana
     *  kematian proses bisa menyisakan berkas terpotong bernama
     *  final (pengecualian di jalur tangkap tetap menghapusnya).
     *  Partial yang berupa symlink ditolak (#1947): rename same-dir
     *  dicegat `isPlantedSymlink`, salinan membaca lewat
     *  `openNoFollowInput` — isi berkas korban tak pernah tersalin.
     *  Semua rename publish (.part maupun staging, #2036) lewat
     *  `renameRegularFile`: penukaran yang menang di antara cek dan
     *  rename tetap tertangkap lewat verifikasi target sesudah rename,
     *  lalu pindahan dibatalkan — nama final tak pernah jadi symlink. */
    private fun publishFileIntoDir(partial: File, dir: File, fileName: String): PublishResult {
        // Jalur kanonikal tepercaya (#2006): untuk dir dari
        // preparedWriteDir, absolutePath-nya SUDAH kanonikal saat
        // validasi — pakai string itu apa adanya, jangan
        // kanonikkan ulang (kanonik segar yang dibaca sesudah
        // induk ditukar justru menunjuk folder korban dan membuat
        // penjaga lolos tautologis). downloadDir privat aplikasi
        // belum tentu kanonikal, jadi kanonikkan sekali di sini —
        // direktori itu tak bisa ditukar aplikasi lain, jadi
        // tangkapan saat masuk fungsi sudah cukup.
        val trustedDir = if (dir == downloadDir) {
            runCatching { dir.canonicalFile.absolutePath }.getOrNull() ?: dir.absolutePath
        } else {
            dir.absolutePath
        }
        // Penjaga induk (#2006): gagal-tertutup bila induk tujuan
        // ditukar sesudah validasi — dipanggil sesudah klaim dan
        // sesudah tiap salinan panjang, sebelum rename/hapus/buka
        // apa pun yang memakai string path.
        fun requireDirStable() {
            if (!dirStillCanonical(dir, trustedDir)) {
                throw IOException("Refusing to publish into ${dir.absolutePath} (parent directory changed)")
            }
        }
        val target = uniqueTargetFile(File(dir, fileName))
        // Catat klaim nama final (issue #2288, pola #749): proses
        // mati di tengah publish meninggalkan klaim 0 byte yang
        // hanya bisa disapu sweepStaleFinalClaims berdasar catatan
        // ini. Dilupakan di catch + sebelum return sukses.
        // Klaim tak tercatat = publish batal (issue #2682):
        // partial utuh dipertahankan untuk percobaan berikut,
        // klaim kosong dibuang.
        if (!StoragePrefs.noteFinalClaim(
                appContext, target.absolutePath, trustedDir
            )
        ) {
            deleteIfDirStable(target, dir, trustedDir)
            if (dirStillCanonical(dir, trustedDir) && !target.exists()) {
                StoragePrefs.forgetFinalClaim(appContext, target.absolutePath)
            }
            throw IOException("Final claim note commit failed")
        }
        var completed = false
        // (issue #2198): true bila target di titik kegagalan bisa jadi
        // klaim asing — catch di bawah wajib TIDAK menghapusnya.
        var targetCleanupUnsafe = false
        try {
            // Klaim dibuat lewat path — induk bisa ditukar di antara
            // validasi dan klaim; periksa sebelum rename/buka
            // (#2006). Gagal di sini dibersihkan catch di bawah
            // (hapus klaim 0 byte).
            requireDirStable()
            val sameDir = runCatching {
                partial.canonicalFile.parentFile == dir.canonicalFile
            }.getOrDefault(false)
            if (sameDir) {
                // .part yang diganti symlink TAK BOLEH di-rename ke nama
                // final (#1947): rename memindahkan tautan itu sendiri
                // sehingga berkas final menjadi symlink ke berkas korban.
                // Tolak di sini (lstat); salinan di bawah pun menolak
                // lewat openNoFollowInput, jadi publish gagal-tertutup.
                // (#2036) Rename lewat renameRegularFile: penukaran
                // yang menang di antara lstat di atas dan rename tetap
                // tertangkap lewat verifikasi target sesudah rename.
                if (isPlantedSymlink(partial)) {
                    throw IOException("Refusing to publish ${partial.absolutePath} (may be a planted symlink)")
                }
                if (renameRegularFile(partial, target)) {
                    completed = true
                } else {
                    // renameTo menolak menimpa klaim di sebagian
                    // filesystem (issue #719): jangan salin langsung ke
                    // nama final — salin lengkap ke staging, hapus klaim
                    // kosong, lalu rename staging ke nama yang kosong.
                    // Staging diturunkan dari nama KLAIM (target.name),
                    // bukan nama mentah (issue #1222, pola
                    // writePlainFileStaged): nama mentah menempatkan
                    // staging di namespace partial unduhan senama.
                    val staging = uniqueTargetFile(File(dir, target.name + ".part"))
                    // Catat staging milik aplikasi (issue #1682) — lihat
                    // writePlainFileStaged untuk alasannya.
                    inFlightStagingNames.add(staging.absolutePath)
                    try {
                        // Issue #2871: cek catat klaim di DALAM try
                        // supaya finally membuang staging + melepas
                        // in-flight; catch luar membuang klaim final,
                        // partial utuh.
                        if (!StoragePrefs.noteExternalStagingClaim(
                                appContext, staging.absolutePath
                            )
                        ) {
                            throw IOException("Staging claim note commit failed")
                        }
                        // Buka TANPA mengikuti symlink (#1892); sumber
                        // dibaca TANPA mengikuti symlink (#1947).
                        openClaimedNoFollowOutput(staging).use { out -> openNoFollowInput(partial).use { it.copyTo(out, IO_BUF) } }
                        // Salinan panjang selesai: induk bisa ditukar
                        // selama salin — periksa lagi sebelum hapus
                        // klaim/rename (#2006).
                        requireDirStable()
                        if (!deleteIfDirStable(target, dir, trustedDir)) {
                            throw IOException("Refusing to publish into ${dir.absolutePath} (parent directory changed)")
                        }
                        // Klaim-ulang target sesudah delete() (issue
                        // #2198, arah sebaliknya #2168): klaim fsAction
                        // yang mendarat di sela hapus dan rename tertimpa
                        // renameTo POSIX — createNewFile atomik (O_EXCL)
                        // gagal bila nama sudah dipakai lagi; gagal =
                        // publish batal dan klaim asing dibiarkan utuh
                        // (catch di bawah tidak menghapusnya).
                        if (!runCatching { target.createNewFile() }.getOrDefault(false)) {
                            targetCleanupUnsafe = true
                            throw IOException("Refusing to publish ${target.absolutePath} (target claimed by another operation during publish)")
                        }
                        try {
                            requireDirStable()
                        } catch (e: IOException) {
                            deleteIfDirStable(target, dir, trustedDir)
                            throw e
                        }
                        // (#2036) Staging yang ditukar symlink di antara
                        // salin dan rename tidak boleh menjadi nama final.
                        if (renameRegularFile(staging, target)) {
                            completed = true
                        } else {
                            // Jalan terakhir (lihat KDoc): rename pun
                            // ditolak sesudah klaim dihapus. Buka TANPA
                            // mengikuti symlink (#1640); staging dibaca
                            // TANPA mengikuti symlink (#1947).
                            requireDirStable()
                            // Klaim-ulang #2198 masih berdiri (rename
                            // gagal di filesystem #719 yang menolak
                            // menimpa): hapus klaim MILIK SENDIRI sebelum
                            // bukaan O_EXCL — klaim asing yang mendarat di
                            // sela hapus dan bukaan membuat bukaan gagal.
                            runCatching { if (dirStillCanonical(dir, trustedDir) && target.isFile && target.length() == 0L) target.delete() }
                            targetCleanupUnsafe = true
                            openNoFollowOutput(target).use { out ->
                                targetCleanupUnsafe = false
                                openNoFollowInput(staging).use { it.copyTo(out, IO_BUF) }
                            }
                            completed = true
                        }
                    } finally {
                        val stagingDirStable = deleteIfDirStable(staging, dir, trustedDir)
                        inFlightStagingNames.remove(staging.absolutePath)
                        if (stagingDirStable && !staging.exists()) {
                            StoragePrefs.forgetExternalStagingClaim(appContext, staging.absolutePath)
                        }
                    }
                    deleteIfDirStable(partial, dir, trustedDir)
                }
            } else {
                val staging = uniqueTargetFile(File(dir, target.name + ".part"))
                // Catat staging milik aplikasi (issue #1682) — lihat
                // writePlainFileStaged untuk alasannya.
                inFlightStagingNames.add(staging.absolutePath)
                try {
                    // Issue #2871: lihat cabang same-dir di atas.
                    if (!StoragePrefs.noteExternalStagingClaim(
                            appContext, staging.absolutePath
                        )
                    ) {
                        throw IOException("Staging claim note commit failed")
                    }
                    // Buka TANPA mengikuti symlink (#1892); sumber
                    // dibaca TANPA mengikuti symlink (#1947).
                    openClaimedNoFollowOutput(staging).use { out -> openNoFollowInput(partial).use { it.copyTo(out, IO_BUF) } }
                    // Salinan panjang selesai: induk bisa ditukar
                    // selama salin — periksa lagi sebelum hapus
                    // klaim/rename (#2006).
                    requireDirStable()
                    // (#2036) Lihat cabang same-dir: staging yang ditukar
                    // symlink di antara salin dan rename tidak boleh
                    // menjadi nama final.
                    if (renameRegularFile(staging, target)) {
                        completed = true
                    } else {
                        // Sama seperti cabang satu direktori (issue
                        // #719): hapus klaim kosong lalu rename ulang;
                        // salinan langsung hanya jalan terakhir.
                        if (!deleteIfDirStable(target, dir, trustedDir)) {
                            throw IOException("Refusing to publish into ${dir.absolutePath} (parent directory changed)")
                        }
                        // Klaim-ulang target sesudah delete() (issue
                        // #2198, pola cabang same-dir di atas): klaim
                        // fsAction yang mendarat di sela hapus dan rename
                        // ulang tertimpa renameTo POSIX.
                        if (!runCatching { target.createNewFile() }.getOrDefault(false)) {
                            targetCleanupUnsafe = true
                            throw IOException("Refusing to publish ${target.absolutePath} (target claimed by another operation during publish)")
                        }
                        try {
                            requireDirStable()
                        } catch (e: IOException) {
                            deleteIfDirStable(target, dir, trustedDir)
                            throw e
                        }
                        if (renameRegularFile(staging, target)) {
                            completed = true
                        } else {
                            // Buka TANPA mengikuti symlink (#1640);
                            // staging dibaca TANPA mengikuti symlink (#1947).
                            requireDirStable()
                            // Klaim-ulang #2198 masih berdiri (lihat
                            // cabang same-dir): hapus klaim MILIK SENDIRI
                            // sebelum bukaan O_EXCL.
                            runCatching { if (dirStillCanonical(dir, trustedDir) && target.isFile && target.length() == 0L) target.delete() }
                            targetCleanupUnsafe = true
                            openNoFollowOutput(target).use { out ->
                                targetCleanupUnsafe = false
                                openNoFollowInput(staging).use { it.copyTo(out, IO_BUF) }
                            }
                            completed = true
                        }
                    }
                } finally {
                    // Sesudah rename berhasil path staging sudah tidak ada;
                    // sesudah salinan fallback staging dibuang di sini.
                    val stagingDirStable = deleteIfDirStable(staging, dir, trustedDir)
                    inFlightStagingNames.remove(staging.absolutePath)
                    if (stagingDirStable && !staging.exists()) {
                        StoragePrefs.forgetExternalStagingClaim(appContext, staging.absolutePath)
                    }
                }
                if (dirStillCanonical(dir, trustedDir)) {
                    runCatching { partial.delete() }
                }
            }
        } catch (e: Exception) {
            // Target setengah jadi tidak disapu pemindaian orphan (.part saja):
            // hapus di sini agar tidak yatim selamanya. Target yang sudah
            // terbit utuh (completed) tidak disentuh — begitu pula target
            // yang bisa jadi klaim asing (issue #2198): klaim-ulang gagal
            // atau bukaan O_EXCL jalan terakhir gagal berarti nama itu
            // mungkin milik operasi lain.
            val dirStableAtCatch = dirStillCanonical(dir, trustedDir)
            if (!completed && !targetCleanupUnsafe) {
                deleteIfDirStable(target, dir, trustedDir)
            }
            // Issue #2533: klaim dipertahankan bila target gagal
            // dihapus (kecuali nama sudah jadi klaim asing).
            if (claimForgetAllowed(
                    completed || targetCleanupUnsafe,
                    !dirStableAtCatch || target.exists()
                )
            ) {
                StoragePrefs.forgetFinalClaim(appContext, target.absolutePath)
            }
            throw e
        }
        StoragePrefs.forgetFinalClaim(appContext, target.absolutePath)
        MediaLibrary.notifyMediaChanged(appContext, target.absolutePath)
        return PublishResult(filePath = target.absolutePath, fileName = target.name, parentCanon = trustedDir)
    }

    /** Pindahkan sidecar checksum mengikuti ganti nama berkas File
     *  (issue #1247): sidecar tertinggal bernama lama membuat berkas
     *  bernama baru kehilangan verifikasinya, dan bisa terbaca
     *  sebagai checksum sahih oleh unduhan lain yang kelak memakai
     *  nama lama itu (pembaca: sidecarChecksum). Bila nama tujuan
     *  sudah punya sidecar sendiri, sidecar kita dihapus — menimpa
     *  milik berkas lain lebih buruk daripada kehilangan milik
     *  sendiri. Sidecar yang ternyata symlink DILEWATI (issue
     *  #2061, tindak lanjut #2036 sisi sidecar): menanam symlink
     *  `Film.mp4.sha256` ke berkas korban lalu me-rename berkasnya
     *  akan memindahkan tautan itu ke nama baru dan sidecarChecksum
     *  membacanya sebagai ekspektasi — seperti berkas utama
     *  (renameRegularFile), tautan tak dipindah dan tak dihapus,
     *  tetap tertinggal di nama lama. */
    private fun renameSidecars(from: File, to: File) {
        val parent = from.parentFile ?: return
        // Tujuan boleh beda folder (organizeByType, issue #1268):
        // sidecar mengikuti folder berkasnya, bukan folder sumber.
        val dstParent = to.parentFile ?: parent
        for (ext in listOf(".sha256", ".sha1", ".md5")) {
            val src = File(parent, from.name + ext)
            if (!src.exists()) continue
            // (issue #2061): lstat — sidecar symlink dilewati,
            // ditinggalkan di nama lama (bukan dipindah, bukan
            // dihapus); berkas utama sudah diperlakukan sama
            // (renameRegularFile, #2036).
            if (isPlantedSymlink(src)) {
                App.logEvent("RENAME SKIPPED: sidecar is a symlink: ${src.absolutePath}")
                continue
            }
            val dst = File(dstParent, to.name + ext)
            runCatching {
                if (dst.exists()) src.delete()
                else if (src.renameTo(dst) && isPlantedSymlink(dst)) {
                    // Yang dipindah ternyata tautan (ditanam di antara
                    // cek dan rename): batalkan pindahan dan tolak,
                    // seperti renameRegularFile.
                    val movedBack = runCatching { dst.renameTo(src) }.getOrDefault(false)
                    App.logEvent("RENAME SKIPPED: renamed sidecar is a symlink, moved back=$movedBack: ${src.absolutePath}")
                }
            }
        }
    }

    /** Sidecar mengikuti locator filePath pasangan sesudah rename/
     *  organize SAF/MediaStore (issue #2537): berkas utama berpindah
     *  lewat provider, sidecar di sebelah path lama wajib ikut ke
     *  sebelah path baru. Induk sumber diverifikasi terhadap
     *  jangkar publish / vonis kepemilikan sebelum menyentuh path. */
    private fun followSidecars(
        oldPath: String?,
        newPath: String?,
        anchorCanon: String?,
        knownDirs: Set<String>
    ) {
        if (oldPath.isNullOrEmpty() || newPath.isNullOrEmpty()) return
        if (oldPath == newPath) return
        val old = File(oldPath)
        val parent = old.parentFile ?: return
        val trusted = anchorCanon
            ?: isPublishedFileAllowed(old, knownDirs) ?: return
        if (dirStillCanonical(parent, trusted)) {
            renameSidecars(old, File(newPath))
        }
    }

    /** Hapus HANYA temp adaptif (video/audio/keluaran remux) milik
     *  item — bukan partial segmen/.part, bukan berkas terbit. Dipakai
     *  cancel dan gagal terminal (diagnosis bug-99 B1/B2): pada kedua
     *  titik itu temp tak akan pernah bisa dipakai resume lagi (item
     *  dibuang dari daftar, atau retry manual mengekstrak URL segar
     *  dan mengunduh ulang), jadi menahannya hanya menumpuk data
     *  aplikasi sampai sapuan yatim berumur >2 jam berjalan. Nama dari
     *  sumber tunggal adaptiveTempNames. */
    fun deleteAdaptiveTemps(item: DownloadItem) {
        // Sidecar identitas ikut dibuang (issue #2947): temp tanpa
        // sidecar-nya hanya menyisakan yatim .part.id.
        (adaptiveTempNames(item) + adaptiveIdentityNames(item))
            .forEach { name ->
                runCatching { File(downloadDir, name).delete() }
            }
    }

    /** Ada temp adaptif milik item ini di downloadDir (issue #1620):
     *  temp video/audio/muxed baru dibuang SESUDAH publish sukses, jadi
     *  di jendela verifikasi (publish sudah, commit belum) temp masih
     *  ada — penanda bahwa penerus ini jalur muxed dan ukuran berkas
     *  terbitnya (hasil remux) tak sama dengan total tercatat. */
    fun hasAdaptiveTemps(item: DownloadItem): Boolean =
        adaptiveTempNames(item).any { name -> File(downloadDir, name).exists() }

    /** Penjaga root jalur filePath (issue #1867): SATU penjaga yang
     *  sama dengan validasi hapus #1770/#1811/#1838 di bawah — path
     *  KANONIKAL di bawah root tulis saat ini, atau induk kanonik di
     *  penyimpanan eksternal bersama DAN direktori terbit yang dikenal
     *  aplikasi. Dipakai rename/move/hapus supaya locator dari item
     *  (daftar impor/rusak bisa menanam path arbitrer) tak bisa
     *  menyentuh berkas asing. Fail-closed: kanonikal gagal dibaca =
     *  tidak diizinkan. */
    /** Penjaga filePath terbitan (issue #2127, pola #2078): mengembalikan
     *  kanonikal INDUK tepercaya bila berkas lolos vonis, null bila
     *  ditolak. Pemanggil yang menghapus memakai nilai kembalian ini
     *  sebagai patokan verifikasi ulang ([dirStillCanonical]) tepat
     *  sebelum `delete()` — vonis Boolean saja menyisakan jendela di
     *  mana induk yang ditukar symlink membuat hapus mendarat di
     *  berkas korban senama. Kanonikal induk yang tak bisa ditangkap
     *  (induk null / tak ter-resolve) berarti ditolak fail-closed,
     *  walau vonis murni lolos lewat cabang root tulis. */
    private fun isPublishedFileAllowed(file: File, knownDirs: Set<String>): String? {
        // (issue #1912): kanonik diselesaikan di sini (I/O), vonisnya
        // predikat murni ServerSecurity agar bisa diuji JVM.
        val canonPath = runCatching { file.canonicalFile.absolutePath }.getOrNull()
        val parentCanon = runCatching { file.parentFile?.canonicalFile?.absolutePath }.getOrNull()
        if (!ServerSecurity.isPublishedFileAllowedPure(canonPath, parentCanon, canonicalWriteRoots(), knownDirs)) {
            return null
        }
        return parentCanon
    }

    /** Hapus hasil publish (issue #2231, pola #2127): pengganti
     *  `File(path).delete()` polos di `DownloadEngine.deletePublished`.
     *  Cabang filePath:
     *  - Bila hasil membawa jangkar [PublishResult.parentCanon] dari
     *    saat publish, hapus hanya bila induk MASIH kanonikal terhadap
     *    jangkar itu — induk yang ditukar symlink selama digest
     *    (jendela berdetik `verifyChecksum`) membuat hapus dilewati +
     *    dicatat, jadi berkas korban senama tak ikut terhapus.
     *  - Bila tanpa jangkar (hasil warisan/pendahulu dari antrean lama),
     *    vonis segar lewat [isPublishedFileAllowed] lalu verifikasi
     *    ulang tepat sebelum `delete()` — pola yang sama dengan
     *    `deleteFilesInternal`. Vonis segar memakai
     *    `knownPublishDirs(emptyList())`: direktori standar + klaim
     *    staging; folder kustom pendahulu tak dikenal di sini, jadi
     *    hapus filePath-nya dilewati (residu yang dicatat — di situs
     *    pemanggil pendahulu itu pun filePath-nya memang bukan berkas
     *    biasa, dan cabang contentUri di bawah tetap jalan).
     *  Cabang contentUri (issue #2248): baris/dokumen HANYA dihapus
     *  bila terbukti milik aplikasi lewat [isOwnedContentUri] (gerbang
     *  #1867 yang sama dengan `deleteFilesInternal`) — KDoc lama yang
     *  mengklaim "baris/dokumen itu baru dibuat aplikasi saat publish"
     *  salah: dua situs pemanggil mengumpan URI pendahulu TERSIMPAN
     *  (`DownloadEngine.publishItem` pendahulu murni-URI dan
     *  `commitReplacement`), jadi URI asing dari daftar impor/rusak
     *  bisa lolos. Alur publish segar yang sah tetap jalan: baris
     *  MediaStore segar terbukti kolom pemiliknya (API 29+) atau jalur
     *  DATA-nya, dokumen SAF segar terbukti hibah tulis persistennya.
     *  Residu: URI segar yang pemiliknya tak terbaca (kolom pemilik
     *  null di API 29+ dan jalur DATA di luar direktori terbit yang
     *  dikenal, mis. folder `m:` kustom) ikut dilewati fail-closed —
     *  berkas korupnya tertinggal dan retry membuat duplikat, seperti
     *  residu cabang filePath di atas. */
    fun deletePublished(published: PublishResult) {
        runCatching {
            val path = published.filePath
            if (!path.isNullOrEmpty()) {
                val file = File(path)
                val parent = file.parentFile
                val trustedParentCanon = published.parentCanon
                    ?: isPublishedFileAllowed(file, knownPublishDirs(emptyList()))
                if (trustedParentCanon == null) {
                    App.logEvent("DELETE SKIPPED: published file not allowed: $path")
                } else if (parent == null || !dirStillCanonical(parent, trustedParentCanon)) {
                    App.logEvent("DELETE SKIPPED: published parent directory changed for $path")
                } else {
                    runCatching { file.delete() }
                }
            }
        }
        runCatching {
            val uri = published.contentUri
            if (!uri.isNullOrEmpty()) {
                // (issue #2248): URI tersimpan pendahulu bisa menunjuk
                // baris/dokumen aplikasi lain — hapus hanya bila terbukti
                // milik aplikasi (gerbang #1867 yang sama dengan
                // deleteFilesInternal); sisanya DELETE SKIPPED.
                val parsed = uri.toUri()
                // Hasil publish segar rute ESP membawa filePath +
                // jangkar parentCanon tetapi tanpa hibah persisten
                // (issue #2426): induk filePath-nya adalah direktori
                // terbit yang dikenal untuk vonis kepemilikan URI
                // pasangannya. Hanya bila jangkar ada (hasil segar
                // aplikasi ini) -- URI+path tanaman tanpa jangkar
                // tak boleh saling membuktikan.
                val knownDirs = knownPublishDirs(emptyList()).let { base ->
                    val parent = published.filePath?.takeIf { published.parentCanon != null }
                        ?.let { File(it).parentFile }
                    val parentCanon = parent?.let {
                        runCatching { it.canonicalFile.absolutePath }.getOrNull()
                    }
                    if (parentCanon != null) base + parentCanon else base
                }
                if (isOwnedContentUri(parsed, knownDirs)) {
                    runCatching { appContext.contentResolver.delete(parsed, null, null) }
                } else {
                    App.logEvent("DELETE SKIPPED: contentUri not owned by app: $uri")
                }
            }
        }
    }

    /** Validasi otoritas/kepemilikan contentUri sebelum hapus (issue
     *  #1867): URI dari item hanya boleh menghapus baris/dokumen MILIK
     *  aplikasi sendiri — MediaStore dibuktikan kolom pemilik
     *  (API 29+) atau jalur DATA-nya lolos penjaga filePath, dokumen
     *  SAF dibuktikan hibah tulis persisten atas pohon yang
     *  menaunginya. Otoritas lain ditolak. Fail-closed. */
    private fun isOwnedContentUri(uri: Uri, knownDirs: Set<String>): Boolean {
        // Bentuk URI wajib satu item (issue #2811): URI koleksi
        // MediaStore / pohon SAF tanaman tak boleh mencapai
        // delete/update ber-seleksi-null massal; query/fragment
        // asing juga ditolak fail-closed.
        if (uri.query != null || uri.fragment != null ||
            !ServerSecurity.isSingleItemContentUriShape(
                uri.authority, uri.pathSegments
            )
        ) return false
        // Dokumen SAF yang ternyata FOLDER (termasuk akar pohon
        // hibahnya sendiri) bukan satu berkas item: hapusnya bisa
        // rekursif. Mime direktori dari provider menolaknya;
        // dokumen berkas sah bermime berkas/unknown.
        if (ServerSecurity.isSafDocumentsDeleteAuthority(uri.authority) &&
            !safDocPassesDirectoryGate(uri)
        ) return false
        // (issue #1912): routing otoritas lewat predikat murni agar
        // tabelnya bisa diuji JVM; cabang bukti di bawah tak berubah.
        return when {
            ServerSecurity.isMediaStoreDeleteAuthority(uri.authority) -> isOwnedMediaStoreUri(uri, knownDirs)
            // Rute ESP tanpa hibah (issue #2426): URI pohon dibangun
            // dari path tujuan tanpa hibah persisten, jadi menuntut
            // hibah membuat item hasil rute itu tak pernah bisa
            // di-rename/dihapus/dipindah. Bukti pengganti yang sama
            // kuatnya: docId ESP terpetakan ke path berkas yang
            // induknya direktori terbit dikenal / di bawah root
            // tulis saat ini (penjaga yang sama dengan filePath).
            // Hibah persisten tetap diterima untuk pohon SAF biasa.
            uri.authority == "com.android.externalstorage.documents" ->
                isUnderPersistedTree(uri) || isEspDocOwned(uri, knownDirs)
            ServerSecurity.isSafDocumentsDeleteAuthority(uri.authority) -> isUnderPersistedTree(uri)
            else -> false
        }
    }

    /** Gerbang folder dokumen SAF (issue #2811/#2977): mime
     *  direktori menolak; mime tak terbaca (kueri gagal/baris
     *  kosong) juga menolak fail-closed -- sebelumnya dinilai
     *  "bukan folder" sehingga cabang hibah persisten bisa
     *  menghapus folder rekursif saat kueri mime gagal sesaat.
     *  Satu-satunya jalan lolos tanpa mime: dokumen ESP yang
     *  path-nya terbukti berkas biasa di disk. */
    private fun safDocPassesDirectoryGate(uri: Uri): Boolean {
        val mime = runCatching {
            appContext.contentResolver.query(
                uri,
                arrayOf(DocumentsContract.Document.COLUMN_MIME_TYPE),
                null, null, null
            )?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
        }.getOrNull()
        val espFileProven = mime == null &&
            uri.authority == "com.android.externalstorage.documents" &&
            runCatching { DocumentsContract.getDocumentId(uri) }.getOrNull()
                ?.let { VolumePaths.treeDocumentIdToPath(it) }
                ?.let { File(it).isFile } == true
        return safDocMayBeOwned(mime, espFileProven)
    }

    private fun isOwnedMediaStoreUri(uri: Uri, knownDirs: Set<String>): Boolean {
        // API 29+: kolom OWNER_PACKAGE_NAME membuktikan baris milik
        // aplikasi — baris aplikasi lain (atau tanpa pemilik yang
        // terbaca) jatuh ke penjaga jalur DATA di bawah.
        if (Build.VERSION.SDK_INT >= 29) {
            val owner = runCatching {
                appContext.contentResolver.query(
                    uri, arrayOf(MediaStore.MediaColumns.OWNER_PACKAGE_NAME),
                    null, null, null
                )?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
            }.getOrNull()
            if (owner != null) return ServerSecurity.isMediaStoreOwnerMatch(owner, appContext.packageName)
        }
        // API < 29 tak punya kolom pemilik: bukti kepemilikan adalah
        // jalur DATA yang lolos penjaga filePath yang sama (baris
        // terbitan sendiri tinggal di direktori terbit yang dikenal).
        val dataPath = runCatching {
            appContext.contentResolver.query(
                uri, arrayOf(MediaStore.MediaColumns.DATA), null, null, null
            )?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
        }.getOrNull()?.takeIf { it.isNotBlank() } ?: return false
        return isPublishedFileAllowed(File(dataPath), knownDirs) != null
    }

    /** Bukti kepemilikan dokumen ESP tanpa hibah (issue #2426):
     *  docId dipetakan ke path berkas lewat VolumePaths, lalu
     *  induknya dinilai predikat murni terhadap direktori terbit
     *  dikenal + root tulis segar. Fail-closed bila docId tak
     *  terpetakan. */
    private fun isEspDocOwned(uri: Uri, knownDirs: Set<String>): Boolean {
        val docId = runCatching { DocumentsContract.getDocumentId(uri) }.getOrNull()
            ?: return false
        val docPath = VolumePaths.treeDocumentIdToPath(docId) ?: return false
        // Folder ESP yang terbaca sebagai direktori bukan berkas
        // item (issue #2811), walau mime provider tak terbaca.
        if (File(docPath).isDirectory) return false
        return isEspDocPathOwned(docPath, knownDirs, canonicalWriteRoots())
    }

    private fun isUnderPersistedTree(uri: Uri): Boolean {
        val docId = runCatching { DocumentsContract.getDocumentId(uri) }.getOrNull() ?: return false
        // (issue #1912): pemetaan hibah tulis (I/O + parse Android)
        // diselesaikan di sini, vonisnya predikat murni ServerSecurity
        // agar bisa diuji JVM. Hibah dokumen tunggal cocok lewat URI
        // persisnya; hibah pohon lewat ID pohonnya.
        val writePerms = appContext.contentResolver.persistedUriPermissions.filter { it.isWritePermission }
        // Otoritas tiap hibah ikut dibawa (issue #2751): hibah
        // provider lain ber-docId sama tak membuktikan kepemilikan
        // dokumen provider ini.
        return ServerSecurity.isUriUnderPersistedGrant(
            uri.toString(),
            uri.authority,
            writePerms.map { it.uri.toString() to it.uri.authority },
            docId,
            writePerms.mapNotNull { perm ->
                runCatching { DocumentsContract.getTreeDocumentId(perm.uri) }
                    .getOrNull()?.let { it to perm.uri.authority }
            },
            // Hibah dokumen tunggal (bukan pohon): docId-nya agar
            // bentuk pengkodean URI lain tetap cocok (issue #2816).
            writePerms.filterNot {
                // Bentuk pohon dinilai predikat murni yang sama
                // dengan penjaga folder kustom: DocumentsContract
                // .isTreeUri baru ada API 24, minSdk aplikasi 23.
                StoragePrefs.isValidTreeUriString(it.uri.toString())
            }.mapNotNull { perm ->
                runCatching { DocumentsContract.getDocumentId(perm.uri) }
                    .getOrNull()?.let { it to perm.uri.authority }
            }
        )
    }

    fun deleteFiles(item: DownloadItem) {
        val knownDirs = knownPublishDirs(listOf(item))
        deleteFilesInternal(item, knownDirs) { downloadDir.listFiles() }
    }

    /** Direktori kandidat terbit yang dikenal aplikasi, dikanonikkan
     *  (issue #1838): mesin kandidat yang sama dengan perlindungan
     *  sapuan #1805 — folder unduhan internal, Download publik,
     *  folder teks saat ini, direktori partial teresolusi tiap item,
     *  dan folder tujuan (folderPath) tiap item — ditambah direktori
     *  WARISAN yang terbukti pernah menampung staging terbitan
     *  aplikasi (induk kunci klaim #1682): folder teks lama yang
     *  sudah diganti settings tetap dikenal dari catatan klaimnya
     *  walau tak dirujuk pref mana pun lagi. Dipakai admission hapus
     *  untuk membedakan terbitan sendiri dari berkas asing yang
     *  ditanam daftar impor/rusak. */
    private fun knownPublishDirs(items: List<DownloadItem>): Set<String> {
        val dirs = buildSet {
            add(downloadDir)
            add(File(publicDownloadDirPath()))
            StoragePrefs.getTextFolder(appContext)?.let { add(File(it)) }
            items.forEach { item ->
                add(partialDirReadOnly(item))
                item.folderPath?.takeIf { it.isNotBlank() }
                    ?.let { dirForFolderPath(it) }?.let { add(it) }
            }
            StoragePrefs.externalStagingClaimEntries(appContext).forEach { entry ->
                val key = stagingClaimKey(entry)
                if (key.startsWith("/")) {
                    File(key).parentFile?.let { add(it) }
                }
            }
        }
        return dirs.mapNotNull {
            runCatching { it.canonicalFile.absolutePath }.getOrNull()
        }.toSet()
    }

    /** Varian massal (issue #1452): sapuan spool warisan di dalam
     *  deleteFiles membaca daftar isi downloadDir — dulu SATU listing
     *  penuh per item, jadi "Hapus semua gagal" atas ratusan item
     *  membayar ratusan listing folder yang sama. Varian ini mengambil
     *  SATU listing di muka (malas, di-cache) dan meneruskannya ke
     *  tiap item; listing awal memuat semua nama spool warisan yang
     *  dicari, dan penghapusan per nama bersifat idempoten, jadi
     *  semantiknya setara listing ulang per item. */
    fun deleteFiles(items: List<DownloadItem>) {
        if (items.isEmpty()) return
        val knownDirs = knownPublishDirs(items)
        var cached: Array<File>? = null
        var fetched = false
        val sharedListing: () -> Array<File>? = {
            if (!fetched) {
                cached = runCatching { downloadDir.listFiles() }.getOrNull()
                fetched = true
            }
            cached
        }
        items.forEach { deleteFilesInternal(it, knownDirs, sharedListing) }
    }

    private fun deleteFilesInternal(
        item: DownloadItem,
        knownDirs: Set<String>,
        dirListing: () -> Array<File>?
    ) {
        deletePartialFiles(item)
        // Scratch remux/adaptive item ikut dihapus sekarang
        // (issue #461): tanpa ini, menghapus item yang dijeda/gagal
        // tidak membebaskan ruang sampai sapuan yatim berumur >2 jam
        // berjalan — asimetris dengan partial di atas. Nama temp dari
        // sumber tunggal adaptiveTempNames (derivasi yang sama dengan
        // perlindungan sapuan); di sini ia WAJIB ikut tanpa syarat
        // status — deleteFiles adalah vonis hapus final, termasuk
        // untuk item FAILED yang perlindungan sapuannya sudah dicabut
        // (diagnosis bug-99 B2).
        val extraNames = buildSet {
            addAll(protectedPartialNames(item))
            addAll(adaptiveTempNames(item))
            // Sidecar identitas adaptif ikut vonis hapus final
            // (issue #2947), tanpa syarat status seperti temp-nya.
            addAll(adaptiveIdentityNames(item))
        }
        extraNames.forEach { name -> runCatching { File(downloadDir, name).delete() } }
        // Sidecar warisan mesin lama yang sudah dihapus (issue #1437):
        // pasangan temp video/audio item ini bisa menyisakan .part.segs
        // dan .part.spool dari instalasi pra-penghapusan — ikut dibuang
        // sekarang agar tak menunggu sapuan yatim. Pola nama saja;
        // fiturnya tidak dihidupkan lagi. Spool per-segmen berindeks tak
        // terbatas disapu berdasar awalan temp item ini.
        val legacyBase = buangSufiksEkstensi(item.fileName, ".ts", ".mp4").ifBlank { item.fileName }
        val legacyTempBase = "~" + item.id.take(8) + legacyBase
        val legacySpoolPrefixes = mutableListOf<String>()
        for (kind in listOf("video", "audio")) {
            val temp = FileNames.safe("$legacyTempBase.$kind") + ".part"
            runCatching { File(downloadDir, "$temp.segs").delete() }
            runCatching { File(downloadDir, "$temp.spool").delete() }
            legacySpoolPrefixes.add("$temp.spool.")
        }
        runCatching {
            dirListing()?.forEach { f ->
                if (legacySpoolPrefixes.any { f.name.startsWith(it) }) {
                    runCatching { f.delete() }
                }
            }
        }
        if (!item.contentUri.isNullOrEmpty()) {
            // (issue #1867): contentUri dari item tanpa validasi bisa
            // menghapus baris MediaStore/dokumen SAF milik aplikasi lain
            // (API 23-28 tanpa consent; API 29+ tertahan provider, tapi
            // jangan mengandalkan itu). Hapus hanya bila URI terbukti
            // milik aplikasi sendiri; sisanya DELETE SKIPPED.
            if (isOwnedContentUri(item.contentUri.toUri(), knownDirs)) {
                runCatching { appContext.contentResolver.delete(item.contentUri.toUri(), null, null) }
            } else {
                App.logEvent("DELETE SKIPPED: contentUri not owned by app: ${item.contentUri}")
            }
        }
        if (!item.filePath.isNullOrEmpty()) {
            // Validasi root jalur hapus (issue #1770): cerminkan
            // validasi tulis #1639. filePath adalah string bebas dari
            // data item — daftar impor/rusak bisa menanam path arbitrer
            // (mis. /data/data/<aplikasi lain>/...) dan jalur ini dulu
            // menghapusnya tanpa satu pun pemeriksaan root, asimetris
            // dengan jalur tulis yang divalidasi dua lapis. Hapus hanya
            // bila path KANONIKAL terbitan berada di bawah root yang
            // diizinkan saat ini (akar segar yang sama dengan
            // validatedWriteDir); di luar itu lewati + catat.
            // Perluasan terbatas (issue #1811): klaim lama "path
            // terbitan sah selalu di bawah root itu" gugur lintas
            // perubahan settings — berkas yang sah diterbitkan ke
            // Download publik (API 30+, full-access aktif) keluar dari
            // semua root begitu pref full-access dimatikan, dan folder
            // teks yang diganti menggeser root dari berkas lama;
            // berkas SENDIRI lalu tak pernah bisa dihapus. Karena itu
            // direktori INDUK terbitan ini sendiri ikut diizinkan bila
            // induk KANONIKALNYA berada di penyimpanan eksternal
            // bersama: wilayah itu memang tempat aplikasi menerbitkan
            // berkas, sementara path privat aplikasi lain
            // (/data/data/<paket lain>) tak pernah berada di sana dan
            // tetap tertolak. Sisanya tetap DELETE SKIPPED.
            // Pengetatan (issue #1838): "di penyimpanan eksternal
            // bersama" saja terlalu lebar — folder asing mana pun di
            // /storage (DCIM, Pictures, Android/data aplikasi lain)
            // ikut lolos, jadi daftar impor/rusak yang menanam
            // filePath ke sana bisa menghapus berkas asing permanen.
            // Induk kini WAJIB juga direktori kandidat terbit yang
            // dikenal aplikasi (knownPublishDirs, mesin kandidat
            // #1805 + warisan klaim staging): kasus asli #1811 tetap
            // terhapus karena Download publik/folder warisan adalah
            // kandidat, berkas asing tertolak.
            val published = File(item.filePath)
            // (issue #1867): penjaga yang sama kini dipakai rename/move
            // (isPublishedFileAllowed).
            // Verifikasi ulang induk sebelum hapus (issue #2127, pola
            // #2078 — seperti requireDirStable di publishFileIntoDir):
            // isPublishedFileAllowed meng-kanonikkan saat vonis, tetapi
            // tanpa patokan induk yang disimpan, induk yang ditukar
            // symlink di antara vonis dan delete() membuat hapus mendarat
            // di berkas korban senama — dan sidecar di sebelahnya ikut
            // kena. Induk yang berubah membuat hapus dilewati + dicatat,
            // seperti penolakan vonis.
            val trustedParentCanon = isPublishedFileAllowed(published, knownDirs)
            val parent = published.parentFile
            if (trustedParentCanon == null) {
                App.logEvent("DELETE SKIPPED: filePath outside allowed roots: ${item.filePath}")
            } else if (parent == null || !dirStillCanonical(parent, trustedParentCanon)) {
                App.logEvent("DELETE SKIPPED: parent directory changed for ${item.filePath}")
            } else {
                runCatching { published.delete() }
                // Sidecar checksum ikut dihapus (issue #1221): tanpa ini
                // sidecar basi tertinggal di sebelah nama yang sama dan
                // meracuni verifikasi unduhan senama berikutnya dengan
                // "Checksum mismatch" palsu (pembaca: sidecarChecksum).
                // Verifikasi ulang lagi sebelum sidecar (issue #2127):
                // hapus utama dan hapus sidecar adalah dua operasi path
                // yang terpisah — penukaran di antaranya membuat sidecar
                // korban ikut terhapus.
                if (dirStillCanonical(parent, trustedParentCanon)) {
                    for (ext in listOf(".sha256", ".sha1", ".md5")) {
                        runCatching { File(parent, published.name + ext).delete() }
                    }
                }
            }
        }
        // Berkas yang terlihat galeri ikut terhapus di atas (issue #595):
        // tanpa invalidasi, blok galeri dari walk filesystem (SAF/folder
        // teks/internal — tak tertapis keterbacaan, tak teramati observer)
        // menyajikan entri hantu sampai TTL scanCache habis (30 dtk,
        // 600 dtk mode fallback). Untuk path polos, notifyMediaChanged
        // juga membuang baris MediaStore-nya lewat pemindaian; URI
        // MediaStore murni tertolong invalidasi + ContentObserver.
        if (!item.contentUri.isNullOrEmpty() || !item.filePath.isNullOrEmpty()) {
            MediaLibrary.invalidateScanCache()
            item.filePath?.let { MediaLibrary.notifyMediaChanged(appContext, it) }
        }
    }

    /** Pindah berkas biasa TANPA memindahkan symlink (issue #2007):
     *  `renameTo` memindahkan tautannya sendiri, bukan isinya — berkas
     *  terbitan yang ditukar symlink ke berkas lain tepat sebelum
     *  rename membuat item menunjuk isi berkas yang salah. Dua lapis,
     *  mengikuti pola penjaga komponen akhir #1921 dan penjaga induk
     *  #2006: (1) `lstat` ulang sumber tepat sebelum rename — jendela
     *  cek-lalu-rename di sini jauh lebih sempit daripada cek di awal
     *  cabang karena `uniqueTargetFile` sudah lewat; (2) verifikasi
     *  target SESUDAH rename — penukaran yang menang di antara cek
     *  dan rename tetap tertangkap karena yang dipindah adalah
     *  tautan, lalu pindahan dibatalkan (rename kembali ke sumber)
     *  dan gagal-tertutup. Tanpa lapis kedua, race di perangkat tak
     *  bisa ditutup: tak ada `renameat2` / `O_NOFOLLOW` untuk rename
     *  di API publik Android. Gagal apa pun (termasuk sumber hilang)
     *  = false; pemanggil yang membersihkan klaim kosong
     *  `uniqueTargetFile` seperti bila rename gagal biasa. Dipakai juga
     *  jalur pendahulu `DownloadEngine` (issue #2111): geser ke
     *  `.replaced`/`.stale` dan pemulihan cadangan rollback memakai
     *  helper ini supaya tautan yang ditanam tak ikut pindah — karena
     *  itu visibilitasnya `internal`, bukan `private`. */
    internal fun renameRegularFile(source: File, target: File): Boolean {
        if (isPlantedSymlink(source)) {
            App.logEvent("RENAME SKIPPED: source is a symlink: ${source.absolutePath}")
            return false
        }
        if (!source.renameTo(target)) return false
        if (isPlantedSymlink(target)) {
            // Yang dipindah ternyata tautan: batalkan pindahan
            // (keadaan kembali seperti sebelum rename) dan tolak.
            val movedBack = runCatching { target.renameTo(source) }.getOrDefault(false)
            App.logEvent("RENAME SKIPPED: renamed target is a symlink, moved back=$movedBack: ${source.absolutePath}")
            return false
        }
        return true
    }

    /** Rename file di disk/MediaStore. Kembalikan PublishResult berisi
     *  path/URI baru DAN nama aktual bila berhasil: nama bisa diunikkkan
     *  lagi di dalam sini terhadap berkas asing (bukan hanya item lain),
     *  dan nama hasil unik itu wajib sampai ke catatan item (issue #458). */
    fun rename(item: DownloadItem, newName: String): PublishResult? {
        // Sanitasi: nama dari dialog user bisa mengandung '/' sehingga File(parent, name)
        // lolos ke subpath dan fileName tersimpan merusak pemetaan partialFile.
        val clean = FileNames.safe(newName.trim())
        // Tolak traversal (".." tanpa separator lolos FileNames.safe);
        // pemanggil remote sudah divalidasi, ini lapis kedua untuk dialog native.
        if (clean.isBlank() || clean == item.fileName || clean.startsWith("..")) return null
        return runCatching {
            when {
                !item.contentUri.isNullOrEmpty() -> {
                    val uri = item.contentUri.toUri()
                    // (issue #1913): contentUri dari item tanpa validasi
                    // kepemilikan bisa mengganti nama baris MediaStore /
                    // dokumen SAF milik aplikasi lain — penjaga yang sama
                    // dengan hapus (#1867). Provider memang lazimnya
                    // menolak tanpa hibah tulis, tapi jangan mengandalkan
                    // itu. Tolak bila bukan milik aplikasi sendiri.
                    if (!isOwnedContentUri(uri, knownPublishDirs(listOf(item)))) {
                        App.logEvent("RENAME SKIPPED: contentUri not owned by app: ${item.contentUri}")
                        return null
                    }
                    if (Build.VERSION.SDK_INT >= 29 && uri.authority == MediaStore.AUTHORITY) {
                        val rel = mediaRelativePath(uri)?.trim('/')
                        // Klaim nama + update terkunci (issue #658), kunci yang
                        // sama dengan saveToMediaStore.
                        withMediaStoreClaimLock(clean) {
                            // Cek keunikan di koleksi tempat berkas BENAR-
                            // BENAR hidup (issue #403): default Downloads
                            // membuat nama yang sudah dipakai di Movies
                            // (koleksi Video) dinyatakan bebas, sehingga
                            // rename menghasilkan dua berkas bernama sama
                            // persis di folder yang sama. Pola sama seperti
                            // saveToMediaStore yang meneruskan koleksinya.
                            // Koleksi dibaca dari URI berkas itu sendiri
                            // (issue #444): turunan mime nama LAMA (#411)
                            // masih menyimpang pada rename KEDUA — sesudah
                            // .mp4 -> .bin, "nama lama" adalah .bin yang
                            // mime-nya bukan video, padahal berkas tetap
                            // hidup di koleksi Video (rename tidak
                            // memindahkan antar-koleksi). URI adalah
                            // satu-satunya sumber yang selalu benar.
                            // RELATIVE_PATH tak terbaca (rel null, issue
                            // #1478): jangan pakai nama mentah — cek
                            // keunikan konservatif di seluruh koleksi
                            // (uniqueMediaStoreName tanpa saringan folder).
                            val finalName = uniqueMediaStoreName(
                                clean, rel,
                                MediaLibrary.mediaCollectionForUri(uri)
                            )
                            val values = ContentValues().apply {
                                put(MediaStore.Downloads.DISPLAY_NAME, finalName)
                            }
                            val ok = appContext.contentResolver.update(uri, values, null, null) > 0
                            if (ok) {
                                // Nama aktual provider (issue #2532):
                                // kedua locator diturunkan darinya.
                                val actual = mediaStoreActualName(uri, finalName)
                                followSidecars(
                                    item.filePath,
                                    renamedSiblingPath(item.filePath, actual),
                                    null,
                                    knownPublishDirs(listOf(item))
                                )
                                PublishResult(
                                    contentUri = item.contentUri,
                                    filePath = renamedSiblingPath(item.filePath, actual),
                                    fileName = actual
                                )
                            } else null
                        }
                    } else {
                        // #2367: unikkkan nama terhadap saudara kandung
                        // di induk SAF (sejajar cabang MediaStore/berkas)
                        // di dalam kunci nama — perilaku provider atas
                        // nama tabrakan tak boleh menimpa dokumen asing.
                        val parentDoc = runCatching {
                            DocumentFile.fromSingleUri(appContext, uri)?.parentFile
                        }.getOrNull()
                        // Cek nama unik DAN renameDocument di dalam
                        // kunci nama yang sama (issue #2577): kunci
                        // yang dilepas di antaranya membiarkan dua
                        // rename paralel ke nama yang sama sama-sama
                        // menilai nama itu bebas lalu bertabrakan di
                        // provider, sejajar cabang MediaStore yang
                        // menahan kunci melewati update-nya.
                        val renamed = synchronized(mergeLockFor(FileNames.safe(clean))) {
                            val finalName =
                                parentDoc?.let { uniqueDocumentName(it, clean) } ?: clean
                            val newUri = DocumentsContract.renameDocument(
                                appContext.contentResolver, uri, finalName
                            ) ?: return@synchronized null
                            // Nama AKTUAL yang ditetapkan provider
                            // (issue #469): kontrak renameDocument tak
                            // menjamin nama tampil persis seperti yang
                            // diminta — provider boleh menormalisasi
                            // atau mengunikkkan. Baca balik dari URI
                            // hasil; jatuh ke nama diminta bila gagal.
                            val actual = runCatching {
                                DocumentFile.fromSingleUri(appContext, newUri)?.name
                            }.getOrNull()?.takeIf { it.isNotBlank() } ?: finalName
                            newUri to actual
                        }
                        if (renamed != null) {
                            val (newUri, actual) = renamed
                            // Rename SAF mengganti URI dokumen itu
                            // sendiri: scanCache galeri yang memuat URI
                            // lama bisa gagal diputar, bukan sekadar nama
                            // basi (issue #594, kelas #569 yang belum
                            // tertutup untuk rename). Cabang MediaStore
                            // tertolong ContentObserver; cabang SAF tidak.
                            MediaLibrary.invalidateScanCache()
                            followSidecars(
                                item.filePath,
                                renamedSiblingPath(item.filePath, actual),
                                null,
                                knownPublishDirs(listOf(item))
                            )
                            PublishResult(
                                contentUri = newUri.toString(),
                                filePath = renamedSiblingPath(item.filePath, actual),
                                fileName = actual
                            )
                        } else null
                    }
                }
                !item.filePath.isNullOrEmpty() -> {
                    val file = File(item.filePath)
                    // (issue #1867): filePath dari item tanpa validasi
                    // root bisa mengganti nama berkas asing se-direktori
                    // — dan uniqueTargetFile memanggil mkdirs() +
                    // createNewFile() di induk arbitrer itu. Tolak bila
                    // bukan berkas terbitan sendiri (penjaga yang sama
                    // dengan hapus); direktori juga ditolak — item
                    // unduhan selalu berkas.
                    // (issue #2167, pola mkdir #2110): kanonikal induk
                    // tepercaya DISIMPAN sebagai patokan pasca-cek — bila
                    // dibuang, uniqueTargetFile menangkap kanonikal induk
                    // yang bisa sudah tertukar dan verifikasi sesudah klaim
                    // lolos tautologis.
                    val trustedParentCanon = isPublishedFileAllowed(file, knownPublishDirs(listOf(item)))
                    if (!file.isFile || trustedParentCanon == null) {
                        App.logEvent("RENAME SKIPPED: filePath outside allowed roots: ${item.filePath}")
                        return null
                    }
                    // uniqueTargetFile: renameTo menimpa target yang ada tanpa
                    // peringatan — file item lain bisa hilang diam-diam.
                    val target = uniqueTargetFile(File(file.parentFile, clean))
                    // Klaim nama final dicatat (issue #2288). Tak
                    // tercatat = rename batal (issue #2682), berkas
                    // asal utuh dan klaim kosong dibuang.
                    if (!StoragePrefs.noteFinalClaim(
                            appContext, target.absolutePath, trustedParentCanon
                        )
                    ) {
                        // Klaim kosong hanya dibuang bila induk
                        // masih tepercaya (issue #3030): induk yang
                        // tertukar membuat delete() mendarat di
                        // berkas 0-byte senama folder korban.
                        file.parentFile?.let { parent ->
                            deleteEmptyClaimIfDirStable(
                                target, parent, trustedParentCanon
                            )
                        }
                        if (claimForgetAllowed(false, target.exists())) {
                            StoragePrefs.forgetFinalClaim(
                                appContext, target.absolutePath
                            )
                        }
                        return null
                    }
                    // Pasca-cek induk (issue #2167, pola mkdir #2110):
                    // tangkapan kanonikal di uniqueTargetFile bisa sudah
                    // tertukar sebelum ditangkap (jendela antara validasi
                    // dan klaim) — nilai hasil klaim terhadap patokan
                    // validasi awal, bukan terhadap tangkapan itu sendiri.
                    // Gagal di sini = klaim kosong dibuang, rename batal.
                    val renameParent = file.parentFile
                    if (renameParent == null || !dirStillCanonical(renameParent, trustedParentCanon)) {
                        App.logEvent("RENAME SKIPPED: parent directory changed for ${item.filePath}")
                        // Vonis induk berubah justru melarang
                        // delete() berbasis path (issue #3030).
                        deleteEmptyClaimIfDirStable(
                            target, renameParent, trustedParentCanon
                        )
                        // Issue #2575: klaim hanya dilupakan bila
                        // berkas klaim terbukti hilang.
                        if (claimForgetAllowed(false, target.exists())) {
                            StoragePrefs.forgetFinalClaim(appContext, target.absolutePath)
                        }
                        return null
                    }
                    // (issue #2007): sumber bisa ditukar symlink di antara
                    // validasi root di atas dan rename — pindah lewat
                    // renameRegularFile yang mencegat symlink sebelum dan
                    // memverifikasi target sesudah rename.
                    if (file.exists() && renameRegularFile(file, target)) {
                        // Pasca-cek lagi sebelum sidecar (issue #2167):
                        // sidecar adalah operasi path terpisah sesudah
                        // rename utama — penukaran di antaranya membuat
                        // renameSidecars memindah sidecar korban. Berkas
                        // utama sudah pindah dan tetap dilaporkan sukses;
                        // hanya sidecar yang ditahan.
                        if (dirStillCanonical(renameParent, trustedParentCanon)) {
                            renameSidecars(file, target)
                        } else {
                            App.logEvent("RENAME SKIPPED: parent directory changed before sidecars for ${item.filePath}")
                        }
                        MediaLibrary.notifyMediaChanged(appContext, file.absolutePath, target.absolutePath)
                        StoragePrefs.forgetFinalClaim(appContext, target.absolutePath)
                        PublishResult(filePath = target.absolutePath, fileName = target.name)
                    } else {
                        // Klaim kosong dari uniqueTargetFile tertinggal bila
                        // rename gagal (mis. beda volume): hapus bila masih
                        // kosong DAN induk masih tepercaya (issue #3030).
                        deleteEmptyClaimIfDirStable(
                            target, renameParent, trustedParentCanon
                        )
                        if (claimForgetAllowed(false, target.exists())) {
                            StoragePrefs.forgetFinalClaim(appContext, target.absolutePath)
                        }
                        null
                    }
                }
                else -> null
            }
        }.getOrNull()
    }

    fun move(item: DownloadItem, destTreeUri: Uri): PublishResult? {
        return runCatching {
            val tree = DocumentFile.fromTreeUri(appContext, destTreeUri) ?: return null
            val knownDirs = knownPublishDirs(listOf(item))
            // (issue #1867): sumber filePath hanya dibaca bila lolos
            // penjaga yang sama dengan hapus — filePath dari item yang
            // ditanam bisa menyalin berkas arbitrer yang bisa dibaca
            // aplikasi ke folder SAF pilihan pengguna. filePath yang
            // ditolak menjadi null di sini, jadi kedua cabang baca di
            // bawah dan salinan sidecar tak pernah menyentuhnya.
            // (issue #1953): bukaan di bawah memakai openNoFollowInput
            // (O_RDONLY|O_NOFOLLOW atomik) — symlink yang ditanam
            // sesudah validasi ini membuat open GAGAL (ELOOP) alih-alih
            // menyalin isi berkas korban yang ditunjuk tautan itu.
            // (issue #2165, pola #2127): kanonikal induk tepercaya dari
            // isPublishedFileAllowed DISIMPAN, bukan dibuang — dipakai
            // verifikasi ulang tepat sebelum tiap bukaan sumber di bawah.
            // openNoFollowInput hanya atomik untuk komponen akhir; induk
            // yang ditukar symlink selama staging SAF + IPC di antara
            // validasi dan bukaan membuat bukaan mengikuti folder korban.
            val srcFilePathRaw = item.filePath?.takeIf { it.isNotEmpty() }
            val trustedSrcParentCanon = srcFilePathRaw?.let { isPublishedFileAllowed(File(it), knownDirs) }
            val srcFilePath = srcFilePathRaw.takeIf { trustedSrcParentCanon != null }
            // Verifikasi ulang induk segera sebelum bukaan sumber (issue
            // #2165): patokan ditangkap di atas; induk yang berubah =
            // sumber tak dibuka (pemanggil melempar "Failed to open move
            // source" seperti bila berkas tak bisa dibuka).
            fun srcParentStillCanonical(): Boolean {
                val parent = srcFilePath?.let { File(it).parentFile } ?: return false
                return trustedSrcParentCanon != null && dirStillCanonical(parent, trustedSrcParentCanon)
            }
            // (issue #1913): sumber contentUri hanya dibaca bila terbukti
            // milik aplikasi sendiri — penjaga yang sama dengan hapus
            // (#1867). contentUri tanaman (daftar impor/rusak) yang
            // menunjuk media aplikasi lain sebaliknya disalin utuh ke
            // folder tujuan tanpa satu pun cek. URI yang ditolak menjadi
            // null di sini, jadi kedua cabang baca di bawah tak pernah
            // menyentuhnya.
            val srcContentUri = item.contentUri?.takeIf {
                it.isNotEmpty() && isOwnedContentUri(it.toUri(), knownDirs)
            }
            // Staging SAF (issue #746): salin ke `<nama>.part` lalu
            // rename, pola writeCustomFolder (#734) — proses mati di
            // tengah salin tak lagi meninggalkan dokumen terpotong
            // bernama final di folder tujuan. Nama unik dipilih di
            // dalam kunci nama TANPA membuat dokumen final lebih dulu
            // agar rename bisa mendarat.
            // Issue #2537: pasangan locator contentUri+filePath --
            // contentUri basi (gagal buka/baca) jatuh ke filePath
            // yang masih sah, bukan langsung gagal total. Percobaan
            // kedua memaksa sumber filePath; staging/klaim percobaan
            // pertama sudah dibuang jalur gagalnya masing-masing.
            fun openMoveSource(preferFile: Boolean): java.io.InputStream? {
                if (!preferFile && !srcContentUri.isNullOrEmpty()) {
                    return appContext.contentResolver
                        .openInputStream(srcContentUri.toUri())
                }
                if (!srcFilePath.isNullOrEmpty()) {
                    // Tanpa-follow-symlink + verifikasi ulang induk
                    // segera sebelum bukaan (issue #1953/#2165).
                    return if (srcParentStillCanonical()) {
                        runCatching { openNoFollowInput(File(srcFilePath)) }
                            .getOrNull()
                    } else {
                        null
                    }
                }
                return null
            }
            fun attemptMoveCopy(
                preferFile: Boolean
            ): Pair<DocumentFile, String>? {
                val staged = copyToStagingDoc(tree, item.fileName) { out ->
                    val input = openMoveSource(preferFile)
                        ?: throw java.io.IOException("Failed to open move source")
                    input.use { src -> src.copyTo(out, IO_BUF) }
                }
                val claimResult: Pair<DocumentFile, String> = staged ?: run {
                    // Jalan terakhir: tulis langsung ke dokumen final
                    // (perilaku lama). Klaim berkunci seperti publish folder
                    // kustom (issue #410): pola cek-lalu-buat tanpa kunci di
                    // sini bisa memilih nama yang sama dengan publish paralel
                    // bernama sama.
                    val (t, u, createdDoc) = claimCustomDoc(tree, item.fileName) ?: return null
                    try {
                        // Sumber dibaca di dalam try: bila tak bisa dibuka (URI basi /
                        // file hilang / null), target kosong yang terlanjur dibuat
                        // wajib dibuang agar tak jadi yatim di folder tujuan.
                        val input = openMoveSource(preferFile)
                            ?: throw java.io.IOException("Failed to open move source")
                        input.use { src ->
                            val out = appContext.contentResolver.openOutputStream(t.uri, "wt")
                                ?: throw java.io.IOException("Failed to open move destination")
                            out.use { dst -> src.copyTo(dst, IO_BUF) }
                        }
                    } catch (e: Exception) {
                        // Hanya dokumen yang BARU dibuat panggilan ini yang boleh
                        // dibuang (issue #447): claimCustomDoc bisa mengembalikan
                        // dokumen yang sudah ada (lomba eksternal), dan kegagalan
                        // sebelum openOutputStream (mis. sumber tak bisa dibuka)
                        // tidak menyentuhnya — menghapusnya menghancurkan berkas
                        // lama milik pengguna.
                        if (createdDoc) deleteDocIfFile(t)
                        throw e
                    }
                    t to u
                }
                return claimResult
            }
            val claimResult: Pair<DocumentFile, String> = try {
                attemptMoveCopy(preferFile = false)
            } catch (e: Exception) {
                if (!srcContentUri.isNullOrEmpty() &&
                    !srcFilePath.isNullOrEmpty()
                ) {
                    attemptMoveCopy(preferFile = true)
                } else {
                    throw e
                }
            } ?: return null
            val target = claimResult.first
            val unique = claimResult.second
            // Sidecar checksum ikut pindah (issue #1248): tanpa ini
            // berkas tiba di tujuan tanpa verifikasi sementara
            // deleteFiles di bawah menghapus sidecar di sumber —
            // pasangan terpisah permanen. Nama memakai nama final
            // unik hasil klaim, bukan nama asal.
            // Kegagalan salin tak lagi senyap (issue #1270): dulu
            // runCatching + continue menelan semuanya sementara
            // deleteFiles tetap menghapus sidecar sumber, sehingga
            // jaminan #1248 gugur tanpa jejak di provider aneh.
            val failedSidecars = mutableListOf<String>()
            val skippedSidecars = mutableListOf<String>()
            // (issue #1867): sidecar hanya disalin bila sumber filePath
            // lolos penjaga — srcFilePath sudah null bila ditolak.
            val srcPath = srcFilePath
            if (!srcPath.isNullOrEmpty()) {
                val srcFile = File(srcPath)
                val srcParent = srcFile.parentFile
                val destDir = target.parentFile
                if (srcParent == null || destDir == null) {
                    // #2366: sidecar ada tetapi tak terjangkau tujuan
                    // (destDir null dari provider) — bukan pindah
                    // sempurna, catat sebagai terlewat/gagal.
                    if (srcParent != null) {
                        for (ext in listOf(".sha256", ".sha1", ".md5")) {
                            if (File(srcParent, srcFile.name + ext).exists()) {
                                skippedSidecars.add(ext)
                            }
                        }
                    }
                }
                if (srcParent != null && destDir != null) {
                    for (ext in listOf(".sha256", ".sha1", ".md5")) {
                        val side = File(srcParent, srcFile.name + ext)
                        if (!side.exists()) continue
                        // Batas yang sama dengan pembaca (#1641):
                        // sidecar >8192 byte diabaikan sidecarChecksum,
                        // jadi menyalinnya hanya memindahkan byte yang
                        // tak pernah dibaca — dan salin tanpa batas bisa
                        // mengisi disk tujuan dengan sidecar raksasa.
                        // Dilewati (bukan gagal): verifikasi memang
                        // sudah tak tersedia di sumber. Cek ini hanya
                        // saringan murah (issue #2008): length()
                        // mengikuti symlink dan berkas bisa tumbuh
                        // sesudahnya — penegakan sesungguhnya adalah
                        // baca berbatas tanpa-follow di bawah.
                        if (!isSidecarWithinLimit(side.length())) {
                            skippedSidecars.add(ext)
                            continue
                        }
                        val ok = runCatching {
                            // Verifikasi ulang induk sebelum buka sidecar
                            // (issue #2165): sidecar dibaca dari induk
                            // sumber yang sama — penukaran selama salinan
                            // utama membuat open mengikuti folder korban.
                            // Gagal di sini = sidecar gagal (bukan dilewati):
                            // salinan utama sudah terbit tanpa verifikasinya.
                            if (!srcParentStillCanonical()) error("Parent directory changed")
                            // (issue #2008): buka TANPA mengikuti
                            // symlink (O_RDONLY|O_NOFOLLOW atomik,
                            // seperti sumber utama #1953) — symlink
                            // yang ditanam sesudah cek length() di
                            // atas membuat open GAGAL (ELOOP)
                            // alih-alih menyalin isi berkas korban.
                            // Baca BERBATAS (#1642) SEBELUM dokumen
                            // tujuan dibuat: copyTo tanpa batas
                            // menyalin seluruh isi berkas yang tumbuh
                            // di antara cek dan salinan. null =
                            // melewati batas saat dibaca (TOCTOU) ->
                            // dilewati seperti jumbo (bukan gagal),
                            // dan tak ada dokumen tujuan yang dibuat.
                            val bytes = openNoFollowInput(side).use { ins ->
                                readBoundedInput(ins, SIDECAR_MAX_BYTES)
                            } ?: run {
                                skippedSidecars.add(ext)
                                return@runCatching
                            }
                            // Dokumen senama di tujuan pasti yatim
                            // (issue #1323): nama utamanya unik hasil
                            // klaim sehingga induk sidecar itu tak ada.
                            // Hapus dulu — createFile polos pada nama
                            // yang sudah ada bisa mengembalikan dokumen
                            // lama (lalu tertimpa) atau nama tersufiks
                            // (sidecar tak terbaca) tergantung provider.
                            // Hanya BERKAS yang dibuang (issue #3031):
                            // folder asing senama <nama>.sha256 di pohon
                            // tujuan tak boleh terhapus rekursif hanya
                            // untuk memberi jalan sidecar -- sidecar
                            // dinyatakan gagal dan foldernya utuh.
                            val existingSidecar = destDir.findFile(unique + ext)
                            if (existingSidecar != null) {
                                if (!existingSidecar.isFile) {
                                    error("Sidecar destination is a folder")
                                }
                                deleteDocIfFile(existingSidecar)
                            }
                            val doc = destDir.createFile("text/plain", unique + ext)
                                ?: error("createFile returned null")
                            val out = appContext.contentResolver
                                .openOutputStream(doc.uri, "wt")
                                ?: error("openOutputStream returned null")
                            out.use { dst -> dst.write(bytes) }
                        }.isSuccess
                        if (!ok) failedSidecars.add(ext)
                    }
                }
            }
            if (failedSidecars.isNotEmpty()) {
                android.util.Log.w(
                    "FileSaver",
                    "move(): sidecar copy failed for ${item.fileName} " +
                        "(${failedSidecars.joinToString()}), verification lost"
                )
            }
            if (skippedSidecars.isNotEmpty()) {
                android.util.Log.w(
                    "FileSaver",
                    "move(): sidecar skipped for ${item.fileName} " +
                        "(${skippedSidecars.joinToString()}), oversize — ignored by reader"
                )
            }
            deleteFiles(item)
            // Duplikat tertinggal wajib terlacak (issue #492): deleteFiles
            // menelan semua kegagalan, jadi pindah yang "berhasil" bisa
            // berarti sumber masih utuh di lokasi lama (ruang dobel
            // diam-diam). Catat log bila sumber ternyata masih ada.
            // Kedua field diperiksa (gabungan OR) sejajar cakupan hapus
            // deleteFiles, dan cabang contentUri memakai query
            // netral-provider (issue #497): DocumentFile.fromSingleUri
            // berorientasi DocumentsProvider sehingga exists() untuk
            // URI MediaStore lazimnya melempar/kosong dan tertelan
            // menjadi false — log duplikat tak pernah menyala untuk
            // sumber terbanyak. Query _ID berlaku untuk MediaStore
            // maupun dokumen SAF.
            val sumberMasihAda =
                (!item.filePath.isNullOrEmpty() && File(item.filePath).exists()) ||
                (!item.contentUri.isNullOrEmpty() && runCatching {
                    val probeUri = item.contentUri.toUri()
                    // Proyeksi per keluarga URI (issue #499): _id adalah
                    // kolom MediaStore dan berada DI LUAR kontrak kolom
                    // DocumentsProvider — provider dokumen pihak ketiga
                    // yang ketat berhak melempar untuk kolom tak dikenal
                    // (tertelan menjadi false, log bisu). URI dokumen
                    // memakai kolom identitas kontraktualnya,
                    // document_id (pola AndroidX DocumentFile.exists).
                    val kolom = if (DocumentsContract.isDocumentUri(appContext, probeUri)) {
                        arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                    } else {
                        arrayOf(MediaStore.MediaColumns._ID)
                    }
                    appContext.contentResolver.query(
                        probeUri, kolom, null, null, null
                    )?.use { it.moveToFirst() } == true
                }.getOrDefault(false))
            if (sumberMasihAda) {
                android.util.Log.w("FileSaver", "move(): source still exists after move, duplicate left behind: ${item.fileName}")
            }
            // Nama unik HASIL KLAIM (issue #468), bukan target.name:
            // DocumentFile.getName() nullable dari query DISPLAY_NAME
            // provider dan bisa null/berbeda, sedangkan komponen kedua
            // klaim adalah nama otoritatif yang dipilih di dalam kunci.
            // (issue #2232): sumber tertinggal / sidecar gagal dibawa
            // sebagai penanda di hasil, bukan hanya Log.w — pemanggil
            // wajib bisa membedakan pindah sempurna dari pindah yang
            // meninggalkan duplikat atau kehilangan verifikasi.
            PublishResult(
                contentUri = target.uri.toString(),
                fileName = unique,
                sourceLeft = sumberMasihAda,
                // #2366: sidecar terlewat (jumbo/tak terjangkau) ikut
                // sidecarFailed — deleteFiles di atas menghapusnya di
                // sumber, jadi verifikasi hilang permanen.
                sidecarFailed = failedSidecars.isNotEmpty() || skippedSidecars.isNotEmpty()
            )
        }.getOrNull().also {
            // Sama seperti writeCustomFolder (issue #569): pindah ke/dari
            // SAF mengubah isi pohon yang dipindai galeri.
            if (it != null) MediaLibrary.invalidateScanCache()
        }
    }

    /** Path saudara bernama [newName] di induk [filePath] yang sama
     *  (issue #2426): locator filePath pasangan contentUri sesudah
     *  rename. Null bila item memang tak ber-filePath. */
    private fun renamedSiblingPath(filePath: String?, newName: String): String? {
        val parent = filePath?.takeIf { it.isNotEmpty() }?.let { File(it).parentFile }
            ?: return null
        return File(parent, newName).absolutePath
    }

    /** Path filePath pasangan sesudah organize SAF memindah berkas
     *  ke subfolder jenis [sub] (issue #2426). */
    private fun organizedSiblingPath(filePath: String?, sub: String, newName: String): String? {
        val parent = filePath?.takeIf { it.isNotEmpty() }?.let { File(it).parentFile }
            ?: return null
        return File(File(parent, sub), newName).absolutePath
    }

    /** Jangkar induk subfolder organize untuk filePath pasangan. */
    private fun organizedParentCanon(filePath: String?, sub: String): String? {
        val parent = filePath?.takeIf { it.isNotEmpty() }?.let { File(it).parentFile }
            ?: return null
        val subDir = File(parent, sub)
        return runCatching { subDir.canonicalFile.absolutePath }.getOrNull()
            ?: subDir.absolutePath
    }

    private fun uniqueTargetFile(file: File): File {
        // Klaim atomik via createNewFile agar dua publish paralel dengan
        // nama sama tidak saling menimpa target yang sama. File klaim (kosong)
        // TIDAK dihapus: pemanggil menimpanya via openClaimedNoFollowOutput
        // atau renameTo, sehingga klaim tetap berlaku sampai tulis selesai
        // (tanpa jendela TOCTOU antara klaim dan pakai).
        val parent = file.parentFile
        // Kanonikal induk saat klaim (#2006): ditangkap SEBELUM
        // createNewFile, lalu dibaca ulang sesudah klaim berhasil —
        // induk yang ditukar symlink di antaranya membuat kanonikal
        // segar berbeda dan klaim ditolak sebelum byte apa pun
        // ditulis. Tanpa ini O_NOFOLLOW di bukaan hanya menjaga
        // komponen akhir, sementara induk yang ditukar diikuti
        // kernel ke folder korban.
        val expectedParent = parent?.let {
            runCatching { it.canonicalFile.absolutePath }.getOrNull()
        }
        if (parent != null && !parent.isDirectory) parent.mkdirs()
        var candidate = file
        repeat(1000) {
            if (!candidate.exists()) {
                if (runCatching { candidate.createNewFile() }.getOrDefault(false)) {
                    // Verifikasi klaim (#2006): induk harus masih
                    // menunjuk tempat yang sama seperti saat klaim.
                    val parentNow = parent?.let {
                        runCatching { it.canonicalFile.absolutePath }.getOrNull()
                    }
                    if (parent != null && (expectedParent == null || parentNow != expectedParent)) {
                        // Buang klaim 0 byte ke mana pun ia mendarat,
                        // lalu gagal-tertutup.
                        runCatching { candidate.delete() }
                        throw IOException("Refusing to claim file in ${parent.absolutePath} (parent directory changed)")
                    }
                    return candidate
                }
                if (!candidate.exists() && !isPlantedSymlink(candidate)) {
                    // Klaim gagal tapi path tetap tak ada = direktori tak bisa
                    // ditulisi; sufiks lain tak akan membantu — gagal cepat agar
                    // pemanggil (runCatching) batal bersih, bukan pakai path buntu.
                    // Pengecualian issue #2291: symlink menggantung membuat
                    // exists() false tetapi createNewFile gagal EEXIST —
                    // itu tabrakan nama, bukan direktori buntu, jadi jatuh
                    // ke sufiks unik berikutnya di bawah.
                    throw IOException("Cannot create file in ${parent?.absolutePath}")
                }
                // Klaim kalah race (file muncul di sela exists/create):
                // jatuh ke sufiks unik berikutnya.
            }
            val next = FileNames.unique(candidate.name) {
                val f = File(parent, it)
                f.exists() || isPlantedSymlink(f)
            }
            candidate = if (parent != null) File(parent, next) else File(next)
        }
        // 1000 tabrakan nama (praktis tak terjadi): jangan kembalikan file
        // tak-terklaim yang akan di-truncate pemanggil — gagal eksplisit.
        throw IOException("Cannot allocate unique file in ${parent?.absolutePath}")
    }

    private fun uniqueDocumentName(
        tree: DocumentFile,
        fileName: String,
        avoidStaging: Boolean = false,
        avoidNames: Set<String> = emptySet()
    ): String {
        // avoidStaging (issue #1192): kandidat juga ditolak bila dokumen
        // staging "<nama>.part" miliknya sudah ada. Tanpa ini, dua
        // publish paralel bernama sama sama-sama memilih nama yang
        // finalnya belum ada lalu sama-sama membuat staging yang sama
        // (pada provider yang mengembalikan dokumen lama untuk nama
        // duplikat, kedua salinan menulis ke satu staging). Pemanggil
        // claimCustomDoc SENGAJA tanpa penolakan ini: kontraknya
        // memang menemukan dokumen final yang sudah ada untuk digabung.
        return FileNames.unique(fileName) { candidate ->
            candidate in avoidNames || tree.findFile(candidate) != null ||
                (avoidStaging && tree.findFile("$candidate.part") != null)
        }
    }

    /** Nama aktual baris MediaStore sesudah insert/update (issue
     *  #2532): provider bisa mengunikkkan DISPLAY_NAME di luar
     *  jangkauan kueri keunikan; gagal baca = nama diminta. */
    private fun mediaStoreActualName(uri: Uri, fallback: String): String =
        actualNameOrFallback(
            runCatching {
                appContext.contentResolver.query(
                    uri,
                    arrayOf(MediaStore.MediaColumns.DISPLAY_NAME),
                    null, null, null
                )?.use { c ->
                    if (c.moveToFirst()) c.getString(0) else null
                }
            }.getOrNull(),
            fallback
        )

    private fun mediaRelativePath(uri: Uri): String? = runCatching {
        appContext.contentResolver.query(
            uri,
            arrayOf(MediaStore.Downloads.RELATIVE_PATH),
            null, null, null
        )?.use { c ->
            if (c.moveToFirst()) c.getString(c.getColumnIndexOrThrow(MediaStore.Downloads.RELATIVE_PATH)) else null
        }
    }.getOrNull()

    fun uniqueMediaStoreName(
        fileName: String,
        relativePath: String?,
        collection: Uri? = null
    ): String {
        if (Build.VERSION.SDK_INT < 29) return fileName
        // Default di-resolve di sini (setelah guard API 29), bukan di parameter,
        // supaya aman di Android 6-9 (MediaStore.Downloads baru ada API 29).
        val col = collection ?: MediaStore.Downloads.EXTERNAL_CONTENT_URI
        return runCatching {
            val resolver = appContext.contentResolver
            // Nama berawalan stem kandidat di folder tujuan saja
            // yang diambil (seleksi nama + folder), bukan seluruh
            // koleksi -- relativePath null dulu mengkueri semua
            // baris koleksi tiap publish (issue #3039). Issue
            // #2976: COLLATE NOCASE hanya ASCII, jadi baris hasil
            // saringan LIKE dibandingkan ignoreCase penuh di
            // Kotlin (Éclair.mp4 vs éclair.mp4 di FAT adalah nama
            // yang sama). Kursor null gagal-tertutup lewat
            // getOrElse (issue #2538).
            val (selection, relArgs) =
                mediaStoreNameSelection(relativePath, fileName)
            val cursor = resolver.query(
                col,
                arrayOf(
                    MediaStore.Downloads.DISPLAY_NAME,
                    MediaStore.Downloads.RELATIVE_PATH
                ),
                selection,
                relArgs.toTypedArray(),
                null
            ) ?: throw IOException("MediaStore uniqueness query returned no cursor")
            val existing = cursor.use { c ->
                buildList {
                    while (c.moveToNext()) {
                        val storedName = c.getString(0) ?: continue
                        if (mediaStoreRowInFolder(c.getString(1), relativePath)) {
                            add(storedName)
                        }
                    }
                }
            }
            FileNames.unique(fileName) { candidate ->
                existing.any { it.equals(candidate, ignoreCase = true) }
            }
        }.getOrElse {
            // Kueri keunikan gagal (issue #2441): jangan kembalikan
            // nama mentah yang bisa duplikat DISPLAY_NAME. Kandidat
            // deterministik " (1)" pun bisa sudah dipakai dan tak
            // terbukti unik (issue #2576), jadi fallback memakai
            // sufiks acak yang tabrakannya praktis mustahil.
            FileNames.suffixed(
                fileName,
                java.util.UUID.randomUUID().toString().take(8)
            )
        }
    }

    fun organizeByType(result: PublishResult, fileName: String): PublishResult {
        if (result.contentUri == null && result.filePath == null) return result
        // Jangkar publish ditangkap sekali (issue #2537): dipakai
        // sidecar pasangan dan pasca-cek induk sumber.
        val publishAnchor = result.parentCanon
        val sub = subfolderFor(fileName) ?: return result
        return runCatching {
            when {
                !result.contentUri.isNullOrEmpty() -> {
                    val uri = result.contentUri.toUri()
                    if (Build.VERSION.SDK_INT >= 29 && uri.authority == MediaStore.AUTHORITY) {
                        // Hormati tujuan m: kustom user: bila file sudah di
                        // relative path non-default (mis. Movies/Koleksi),
                        // jangan seret paksa ke Download/<Sub>/.
                        val currentRel = mediaRelativePath(uri)?.trim('/')?.trim()
                        if (!currentRel.isNullOrEmpty() &&
                            !isDefaultDownloadArea(currentRel)
                        ) return result
                        val targetRel = "Download/$sub"
                        // Sudah di subfolder tujuan: tak ada yang dipindah
                        // (dan cek unik di bawah akan menabrak namanya
                        // sendiri).
                        if (currentRel.equals(targetRel, ignoreCase = true)) return result
                        // Cek keunikan nama di subfolder TUJUAN (issue
                        // #448): update RELATIVE_PATH polos membuat dua
                        // berkas bernama sama dari folder asal berbeda
                        // berkumpul di subfolder yang sama karena
                        // MediaStore menoleransi DISPLAY_NAME duplikat —
                        // kelas masalah yang ditutup #403 untuk rename.
                        // Klaim nama tujuan + update terkunci (issue #658).
                        withMediaStoreClaimLock(fileName) {
                            val unique = uniqueMediaStoreName(
                                fileName, targetRel,
                                MediaLibrary.mediaCollectionForUri(uri)
                            )
                            val values = ContentValues().apply {
                                put(MediaStore.MediaColumns.RELATIVE_PATH, "$targetRel/")
                                if (unique != fileName) {
                                    put(MediaStore.MediaColumns.DISPLAY_NAME, unique)
                                }
                            }
                            // Hasil update WAJIB diperiksa (issue #480):
                            // update yang mengenai 0 baris (URI basi — berkas
                            // dihapus/dipindah aplikasi lain di antara
                            // publish dan organize) berarti berkas TIDAK
                            // berpindah; mengembalikan salinan tujuan akan
                            // mencatat klaim pindah palsu. Selaras cabang
                            // rename yang memeriksa update() > 0.
                            val moved = appContext.contentResolver.update(uri, values, null, null) > 0
                            if (!moved) result
                            else {
                                // Nama aktual provider (issue #2532)
                                // + locator pasangan ikut subfolder.
                                val actual = mediaStoreActualName(uri, unique)
                                followSidecars(
                                    result.filePath,
                                    organizedSiblingPath(result.filePath, sub, actual),
                                    publishAnchor,
                                    knownPublishDirs(emptyList())
                                )
                                result.copy(
                                    fileName = actual,
                                    filePath = organizedSiblingPath(
                                        result.filePath, sub, actual
                                    ) ?: result.filePath,
                                    moved = true
                                )
                            }
                        }
                    } else {
                        val doc = DocumentFile.fromSingleUri(appContext, uri) ?: return result
                        val parent = doc.parentFile ?: return result
                        val existingSubDir = parent.findFile(sub)
                        val subDir = existingSubDir
                            ?: parent.createDirectory(sub)
                            ?: return result
                        // #2364: subfolder yang BARU dibuat panggilan ini
                        // dibersihkan di semua jalan gagal bila kosong.
                        fun cleanupNewSubDir() {
                            if (existingSubDir == null) runCatching {
                                if (subDir.listFiles().isEmpty()) subDir.delete()
                            }
                        }
                        // Staging SAF (issue #746): salin ke
                        // `<nama>.part` di subfolder lalu rename, pola
                        // writeCustomFolder (#734) — proses mati di tengah
                        // salin tak lagi meninggalkan dokumen terpotong
                        // bernama final. Nama unik dipilih di dalam kunci
                        // nama TANPA membuat dokumen final lebih dulu.
                        val staged = try {
                            copyToStagingDoc(subDir, fileName) { out ->
                                val input = appContext.contentResolver.openInputStream(uri)
                                    ?: throw java.io.IOException("Failed to open organize source")
                                input.use { src -> src.copyTo(out, IO_BUF) }
                            }
                        } catch (e: Exception) {
                            cleanupNewSubDir()
                            throw e
                        }
                        if (staged != null) {
                            val (stagedDoc, stagedUnique) = staged
                            // Hapus sumber WAJIB terkonfirmasi (issue
                            // #492), sama seperti jalur langsung di bawah:
                            // sumber yang gagal dihapus berarti salinan
                            // staging dibuang dan pindah dianggap gagal.
                            if (appContext.contentResolver.delete(uri, null, null) <= 0) {
                                runCatching {
                                    appContext.contentResolver.delete(stagedDoc.uri, null, null)
                                }
                                cleanupNewSubDir()
                                return result
                            }
                            // Nama hasil staging ikut dikembalikan
                            // (issue #457/#468), sama seperti jalur klaim.
                            followSidecars(
                                result.filePath,
                                organizedSiblingPath(result.filePath, sub, stagedUnique),
                                publishAnchor,
                                knownPublishDirs(emptyList())
                            )
                            return PublishResult(
                                contentUri = stagedDoc.uri.toString(),
                                // filePath pasangan (rute ESP, issue
                                // #2426) ikut pindah ke subfolder --
                                // membuangnya menghilangkan satu-satunya
                                // locator yang bisa dibaca digest/ukuran.
                                filePath = organizedSiblingPath(result.filePath, sub, stagedUnique),
                                fileName = stagedUnique,
                                moved = true,
                                parentCanon = organizedParentCanon(result.filePath, sub)
                            ).also { MediaLibrary.invalidateScanCache() }
                        }
                        // Jalan terakhir: tulis langsung ke dokumen final
                        // (perilaku lama). Klaim berkunci seperti jalur SAF
                        // lain (issue #410): nama dipilih + dokumen dibuat
                        // atomik di dalam kunci nama, bukan cek-lalu-buat
                        // terpisah yang bisa tabrakan dengan klaim paralel
                        // senama.
                        val (target, unique, createdDoc) = claimCustomDoc(subDir, fileName)
                            ?: run { cleanupNewSubDir(); return result }
                        val input = appContext.contentResolver.openInputStream(uri)
                            ?: run {
                                // Target kosong yang BARU dibuat di atas
                                // dibuang; dokumen yang sudah ada (klaim
                                // lomba eksternal) tak disentuh (issue #447).
                                if (createdDoc) {
                                    runCatching { appContext.contentResolver.delete(target.uri, null, null) }
                                }
                                cleanupNewSubDir()
                                return result
                            }
                        try {
                            input.use { src ->
                                val out = appContext.contentResolver.openOutputStream(target.uri, "wt")
                                    ?: throw java.io.IOException("Failed to open organize destination")
                                out.use { dst -> src.copyTo(dst, IO_BUF) }
                            }
                        } catch (e: Exception) {
                            if (createdDoc) {
                                runCatching { appContext.contentResolver.delete(target.uri, null, null) }
                            }
                            cleanupNewSubDir()
                            throw e
                        }
                        // Hapus sumber WAJIB terkonfirmasi (issue #492):
                        // delete yang mengembalikan 0 tanpa melempar
                        // berarti sumber tetap di folder asal — salinan
                        // baru dibuang (bila milik panggilan ini, #447)
                        // dan pindah dianggap gagal, bukan duplikat
                        // diam-diam yang tak pernah tersapu.
                        if (appContext.contentResolver.delete(uri, null, null) <= 0) {
                            if (createdDoc) {
                                runCatching { appContext.contentResolver.delete(target.uri, null, null) }
                            }
                            cleanupNewSubDir()
                            return result
                        }
                        // Nama hasil klaim ikut dikembalikan: nama unik
                        // bisa beda dari fileName asal dan catatan item
                        // wajib memakai nama aktual (issue #457). Yang
                        // dipakai adalah komponen unik klaim itu sendiri
                        // (issue #468), bukan target.name yang nullable
                        // dari query DISPLAY_NAME provider.
                        // Sama seperti writeCustomFolder (issue #569).
                        followSidecars(
                            result.filePath,
                            organizedSiblingPath(result.filePath, sub, unique),
                            publishAnchor,
                            knownPublishDirs(emptyList())
                        )
                        PublishResult(
                            contentUri = target.uri.toString(),
                            filePath = organizedSiblingPath(result.filePath, sub, unique),
                            fileName = unique,
                            moved = true,
                            parentCanon = organizedParentCanon(result.filePath, sub)
                        ).also { MediaLibrary.invalidateScanCache() }
                    }
                }
                !result.filePath.isNullOrEmpty() -> {
                    val file = File(result.filePath)
                    val parent = file.parentFile ?: return result
                    // (issue #2200, pola rename() #2167): kanonikal induk
                    // SUMBER tepercaya ditangkap DI AWAL cabang — sebelum
                    // I/O preparedWriteDir/uniqueTargetFile di bawah — lalu
                    // diverifikasi ulang sebelum rename. Sebelum ini sumber
                    // tidak divalidasi sama sekali di cabang ini (komentar
                    // #2007 di bawah mengakuinya): induk terbitan yang
                    // ditukar symlink di sela publish → organize membuat
                    // renameRegularFile memindahkan berkas korban senama,
                    // karena helper itu hanya memvonis komponen akhir.
                    // Gagal verifikasi = berkas tetap di folder asal
                    // (result tak berubah), klaim tujuan kosong dibuang.
                    // (issue #2231): jangkarnya kini BUKAN tangkapan segar
                    // cabang ini, melainkan parentCanon yang ditangkap
                    // saat publish dan dibawa PublishResult — tangkapan
                    // segar di sini menunjuk korban bila induk sudah
                    // ditukar SEBELUM cabang dimasuki (residu #2200(1)).
                    // Tangkapan segar hanya fallback hasil warisan tanpa
                    // jangkar (parentCanon null).
                    val trustedSourceCanon = publishAnchor
                        ?: runCatching { parent.canonicalFile.absolutePath }.getOrNull()
                    // Validasi kanonik tujuan (issue #1893, lolos dari
                    // #1639): subfolder jenis (Videos/...) di-kanonikkan
                    // + dinilai ulang terhadap root tulis saat ini lewat
                    // preparedWriteDir, seperti semua jalur publish/tulis
                    // lain — symlink `Videos` yang ditanam di folder
                    // terbitan bersama ke luar root tak lagi diikuti, dan
                    // klaim kosong uniqueTargetFile tak lagi dibuat di
                    // lokasi itu. Gagal validasi = berkas tetap di folder
                    // asal (result tak berubah), bukan pindah ke luar root.
                    // (issue #2249): catat dulu apakah subfolder sudah
                    // ada — preparedWriteDir di bawah membuatnya bila
                    // belum ada, dan bila pasca-cek gagal, daun yang
                    // BARU dibuat itu wajib dibersihkan (pola mkdir
                    // HttpControlServer #2110): subfolder kosong yang
                    // tertinggal di folder korban tak pernah dibersihkan.
                    // Folder yang sudah ada sebelumnya tak disentuh.
                    val subDirExisted = File(parent, sub).isDirectory
                    val subDir = preparedWriteDir(File(parent, sub)) ?: return result
                    // #2364: pembersihan subfolder-baru-kosong untuk
                    // SEMUA jalan gagal, bukan hanya pasca-cek.
                    fun cleanupNewSubDir() {
                        runCatching {
                            // Subfolder yang leluhurnya tertukar
                            // bukan lagi subfolder buatan panggilan
                            // ini (issue #3030).
                            if (!subDirExisted &&
                                dirStillCanonical(subDir, subDir.absolutePath) &&
                                subDir.list()?.isEmpty() == true
                            ) subDir.delete()
                        }
                    }
                    val target = try {
                        uniqueTargetFile(File(subDir, file.name))
                    } catch (e: Exception) {
                        cleanupNewSubDir()
                        throw e
                    }
                    // Klaim nama final dicatat (issue #2288). Tak
                    // tercatat = organize batal (issue #2682),
                    // berkas tetap di folder asal.
                    if (!StoragePrefs.noteFinalClaim(
                            appContext, target.absolutePath, subDir.absolutePath
                        )
                    ) {
                        // Klaim kosong hanya dibuang bila subfolder
                        // tujuan masih tepercaya (issue #3030).
                        deleteEmptyClaimIfDirStable(
                            target, subDir, subDir.absolutePath
                        )
                        cleanupNewSubDir()
                        if (claimForgetAllowed(false, target.exists())) {
                            StoragePrefs.forgetFinalClaim(
                                appContext, target.absolutePath
                            )
                        }
                        return result
                    }
                    // Pasca-cek induk sumber (issue #2200): I/O di atas
                    // memberi jendela milidetik tempat induk bisa ditukar
                    // — nilai terhadap tangkapan awal cabang, bukan
                    // tangkapan segar (yang sudah bisa menunjuk korban).
                    if (trustedSourceCanon == null || !dirStillCanonical(parent, trustedSourceCanon)) {
                        App.logEvent("ORGANIZE SKIPPED: source parent directory changed for ${result.filePath}")
                        deleteEmptyClaimIfDirStable(
                            target, subDir, subDir.absolutePath
                        )
                        cleanupNewSubDir()
                        if (claimForgetAllowed(false, target.exists())) {
                            StoragePrefs.forgetFinalClaim(appContext, target.absolutePath)
                        }
                        return result
                    }
                    // (issue #2200): sumber kini divalidasi di atas
                    // (pasca-cek induk terhadap tangkapan awal cabang) —
                    // pindah lewat renameRegularFile yang mencegat symlink
                    // sebelum dan memverifikasi target sesudah rename,
                    // seperti rename().
                    if (renameRegularFile(file, target)) {
                        // Pasca-cek lagi sebelum sidecar (issue #2200,
                        // pola rename() #2167): sidecar adalah operasi
                        // path terpisah sesudah rename utama — penukaran
                        // di antaranya membuat renameSidecars memindah
                        // sidecar korban. Berkas utama sudah pindah dan
                        // tetap dilaporkan sukses; hanya sidecar yang
                        // ditahan.
                        if (dirStillCanonical(parent, trustedSourceCanon)) {
                            // Sidecar checksum ikut pindah folder (issue
                            // #1268): tanpa ini berkas kehilangan verifikasi
                            // dan sidecar yatim tertinggal di folder induk.
                            renameSidecars(file, target)
                        } else {
                            App.logEvent("ORGANIZE SKIPPED: source parent directory changed before sidecars for ${result.filePath}")
                        }
                        // Berkas berpindah folder: tanpa notify, baris
                        // MediaStore tetap menunjuk path lama (entri
                        // tertapis keterbacaan galeri) dan scanCache
                        // menyajikan posisi pra-pindah (issue #610).
                        // Sejajar rename() cabang polos yang menotify
                        // path lama + baru; notifyMediaChanged juga
                        // mengosongkan scanCache.
                        MediaLibrary.notifyMediaChanged(appContext, file.absolutePath, target.absolutePath)
                        // (issue #2231): jangkar ikut pindah — hasil
                        // organize menunjuk induk BARU (subfolder jenis),
                        // jadi parentCanon diperbarui ke kanonikal induk
                        // tujuan; rantai verify/delete sesudah organize
                        // memverifikasi terhadap induk yang benar, bukan
                        // induk lama yang sudah ditinggalkan.
                        // #2365: jangkar dari subDir hasil
                        // preparedWriteDir (tepercaya saat validasi),
                        // BUKAN tangkapan kanonikal segar sesudah
                        // rename yang bisa menunjuk folder korban.
                        val newParentCanon = subDir.absolutePath
                        StoragePrefs.forgetFinalClaim(appContext, target.absolutePath)
                        PublishResult(
                            filePath = target.absolutePath,
                            fileName = target.name,
                            moved = true,
                            parentCanon = newParentCanon
                        )
                    } else {
                        // Klaim kosong uniqueTargetFile tertinggal bila rename
                        // gagal: hapus bila masih kosong dan subfolder masih
                        // tepercaya, seperti rename() (issue #3030).
                        deleteEmptyClaimIfDirStable(
                            target, subDir, subDir.absolutePath
                        )
                        cleanupNewSubDir()
                        if (claimForgetAllowed(false, target.exists())) {
                            StoragePrefs.forgetFinalClaim(appContext, target.absolutePath)
                        }
                        result
                    }
                }
                else -> result
            }
        }.getOrDefault(result)
    }

    private val AUDIO_EXTS = setOf(
        "mp3", "m4a", "aac", "wav", "ogg", "flac", "opus", "wma", "mid"
    )
    private val DOC_EXTS = setOf(
        "pdf", "doc", "docx", "xls", "xlsx", "ppt", "pptx", "txt", "md",
        "csv", "json", "epub", "rtf"
    )

    private fun subfolderFor(fileName: String): String? {
        val ext = fileName.substringAfterLast('.', "").lowercase(java.util.Locale.ROOT)
        val kind = MediaLibrary.mediaKind(fileName)
        return when {
            kind == "video" -> "Videos"
            kind == "image" -> "Photos"
            ext in AUDIO_EXTS -> "Music"
            ext in DOC_EXTS -> "Documents"
            ext == "apk" -> "APK"
            else -> null
        }
    }

}

/** Direktori untuk StatFs bila tujuan custom berupa path file: pakai direktori
 *  itu bila ada, kalau tidak naik ke induk terdekat yang ada (satu filesystem
 *  yang sama). Kosong / `m:` (MediaStore) / SAF / relatif -> null = pakai
 *  volume default. StatFs hanya membaca, jadi traversal tak relevan di sini.
 *  Murni JVM agar bisa di-unit-test. */
internal fun statFsDirForFolderPath(folderPath: String): java.io.File? {
    val clean = folderPath.trim().removePrefix("f:").trim()
    if (clean.isEmpty() || clean.startsWith("m:")) return null
    val dir = java.io.File(clean)
    if (!dir.isAbsolute) return null
    var cur: java.io.File? = dir
    while (cur != null && !cur.exists()) cur = cur.parentFile
    return cur?.takeIf { it.isDirectory }
}

/** Masihkah [dir] menunjuk direktori yang sama dengan
 *  [trustedCanonicalPath] (#2006): bandingkan kanonikal SEGAR
 *  (symlink di tiap leluhur ikut terurai) dengan jalur kanonikal
 *  yang dicatat saat direktori itu divalidasi (`preparedWriteDir`).
 *  Aplikasi lain yang menukar folder induk tujuan dengan symlink
 *  ke folder korban membuat kanonikal segar berbeda, sehingga
 *  tulis yang memakai string path itu tertangkap SEBELUM byte
 *  ditulis. Gagal apa pun (tak bisa di-kanonikkan) berarti tidak
 *  stabil: fail-closed. Murni JVM agar bisa di-unit-test
 *  (tanpa Context). */
internal fun dirStillCanonical(dir: File, trustedCanonicalPath: String): Boolean {
    // Direktori hilang bukan kanonikal: canonicalFile JVM tetap
    // me-resolve path yang sudah tak ada, jadi tanpa penjaga ini
    // direktori yang dihapus lolos sebagai "masih kanonikal".
    if (!dir.isDirectory) return false
    val fresh = runCatching { dir.canonicalFile.absolutePath }.getOrNull() ?: return false
    return fresh == trustedCanonicalPath
}

/** Hapus [file] hanya bila induknya masih direktori tepercaya
 *  (issue #2971): sesudah induk tertukar symlink, string path
 *  [file] menyelesaikan ke berkas senama di folder korban,
 *  jadi pembersihan sesudah vonis requireDirStable gagal justru
 *  menghapus berkas korban. Induk tak stabil = jangan hapus;
 *  yatim di folder asal dibersihkan sapuan klaim tercatat.
 *  Mengembalikan true bila induk stabil (hapus dicoba). */
internal fun deleteIfDirStable(file: File, dir: File, trustedCanonicalPath: String): Boolean {
    if (!dirStillCanonical(dir, trustedCanonicalPath)) return false
    runCatching { file.delete() }
    return true
}

/** Hapus klaim kosong [file] hanya bila induknya masih
 *  direktori tepercaya (issue #3030, pola deleteIfDirStable
 *  #2971 untuk rename/organize): vonis induk berubah yang
 *  diikuti delete() berbasis string path menghapus berkas
 *  0-byte senama di folder korban. Induk null/tak stabil atau
 *  berkas tak kosong = jangan hapus; klaim tercatatnya
 *  dinilai sapuan klaim. Mengembalikan true bila induk stabil
 *  (hapus dicoba). */
internal fun deleteEmptyClaimIfDirStable(
    file: File,
    dir: File?,
    trustedCanonicalPath: String
): Boolean {
    if (dir == null || !dirStillCanonical(dir, trustedCanonicalPath)) {
        return false
    }
    runCatching {
        if (file.isFile && file.length() == 0L) file.delete()
    }
    return true
}

/** Buka output stream ke berkas final yang BARU SAJA dikosongkan,
 *  tanpa mengikuti symlink (#1640): `open(O_CREAT|O_EXCL|O_WRONLY|
 *  O_NOFOLLOW)` atomik — symlink yang ditanam di antara `delete()`
 *  dan pembukaan (jendela TOCTOU salinan fallback) membuat open GAGAL
 *  alih-alih menulis mengikuti tautan ke luar direktori tujuan.
 *  `FileOutputStream` polos mengikuti symlink. Mode 0644 seperti
 *  berkas klaim createNewFile. `android.system.Os` tersedia sejak
 *  API 21 (minSdk 23); `Files.newOutputStream` butuh API 26.
 *  Murni JVM agar bisa di-unit-test (tanpa Context). */
internal fun openNoFollowOutput(target: File): OutputStream {
    val fd = try {
        android.system.Os.open(
            target.absolutePath,
            android.system.OsConstants.O_CREAT or
                android.system.OsConstants.O_EXCL or
                android.system.OsConstants.O_WRONLY or
                android.system.OsConstants.O_NOFOLLOW,
            420 /* 0644 */
        )
    } catch (e: Exception) {
        throw IOException(
            "Refusing to open ${target.absolutePath} (may be a planted symlink)", e
        )
    }
    return FileOutputStream(fd)
}

/** Buka output stream ke berkas staging `.part` yang BARU SAJA diklaim
 *  via `uniqueTargetFile`, tanpa mengikuti symlink (#1892): `open`
 *  dengan `O_WRONLY|O_NOFOLLOW|O_TRUNC` — tanpa `O_CREAT|O_EXCL`
 *  karena klaim kosong itu SUDAH ADA (memakai `openNoFollowOutput`
 *  yang lama akan selalu gagal `EEXIST`). Symlink yang ditanam di
 *  antara klaim `createNewFile` dan bukaan ini membuat open GAGAL
 *  (`ELOOP`) secara atomik, alih-alih menulis mengikuti tautan ke
 *  luar direktori tujuan seperti `FileOutputStream`/`outputStream()`
 *  polos. Klaim TIDAK dihapus dulu: menghapus lalu membuka ulang
 *  membuka jendela di mana penerbit paralel lain bisa mengklaim nama
 *  staging yang sama (invarian `uniqueTargetFile`: klaim berlaku
 *  sampai tulis selesai). `O_TRUNC` (#2038): klaim kosong menurut
 *  konstruksi, tetapi folder tujuan bersama bisa ditulis aplikasi
 *  lain — byte sampah yang sempat ditanam di klaim di antara
 *  `createNewFile` dan bukaan ini dipotong di `open`, sehingga tulis
 *  yang lebih pendek tak lagi menyisakan ekor asing di berkas
 *  terbitan. Mode diabaikan tanpa `O_CREAT` (dioper 0).
 *  `android.system.Os` tersedia sejak API 21 (minSdk 23). Murni JVM
 *  agar bisa di-unit-test (tanpa Context). */
internal fun openClaimedNoFollowOutput(target: File): OutputStream {
    val fd = try {
        android.system.Os.open(
            target.absolutePath,
            android.system.OsConstants.O_WRONLY or
                android.system.OsConstants.O_NOFOLLOW or
                android.system.OsConstants.O_TRUNC,
            0
        )
    } catch (e: Exception) {
        throw IOException(
            "Refusing to open ${target.absolutePath} (may be a planted symlink)", e
        )
    }
    return FileOutputStream(fd)
}

/** Buka output stream tulis berkas BARU tanpa mengikuti symlink
 *  (issue #2060): `open(O_WRONLY|O_CREAT|O_EXCL|O_NOFOLLOW)` atomik.
 *  Beda dengan [openClaimedNoFollowOutput] yang menimpa klaim yang
 *  SUDAH dibuat (`createNewFile` dulu, tanpa `O_CREAT`/`O_EXCL`):
 *  helper ini membuat targetnya sendiri dan GAGAL bila target sudah
 *  ada — semantik `copyTo(overwrite = false)` yang digantikannya di
 *  fallback salin `move`. Tanpa `O_EXCL`, target yang muncul di sela
 *  cek akan tertimpa lalu dihapus pembersihan catch (pelanggaran
 *  #177); tanpa `O_NOFOLLOW`, symlink yang ditanam di path target
 *  membuat tulis mengikuti tautan ke luar folder tujuan. `EEXIST`
 *  dipetakan ke `kotlin.io.FileAlreadyExistsException` supaya cabang
 *  catch #177 yang sudah ada di pemanggil tetap mengenalinya dan
 *  TIDAK menghapus target sah itu. Mode 0644 seperti berkas klaim
 *  createNewFile. `android.system.Os` tersedia sejak API 21
 *  (minSdk 23). Murni JVM agar bisa di-unit-test (tanpa Context) —
 *  tetapi `Os` adalah stub di unit test JVM, jadi pemakaiannya
 *  dikunci lewat tes call-site (pola #1892). */
internal fun openNewNoFollowOutput(target: File): OutputStream {
    val fd = try {
        android.system.Os.open(
            target.absolutePath,
            android.system.OsConstants.O_WRONLY or
                android.system.OsConstants.O_CREAT or
                android.system.OsConstants.O_EXCL or
                android.system.OsConstants.O_NOFOLLOW,
            420 /* 0644 */
        )
    } catch (e: android.system.ErrnoException) {
        if (e.errno == android.system.OsConstants.EEXIST) {
            throw kotlin.io.FileAlreadyExistsException(
                target, null, "Target already exists"
            )
        }
        throw IOException(
            "Refusing to open ${target.absolutePath} (may be a planted symlink)", e
        )
    } catch (e: Exception) {
        throw IOException(
            "Refusing to open ${target.absolutePath} (may be a planted symlink)", e
        )
    }
    return FileOutputStream(fd)
}

/** Buka input stream baca .part TANPA mengikuti symlink (#1945):
 *  `open(O_RDONLY|O_NOFOLLOW)` atomik — symlink yang ditanam pada
 *  komponen akhir membuat open GAGAL (`ELOOP`) secara atomik, alih-alih
 *  menyajikan isi target ke pemutar lokal seperti `FileInputStream`
 *  polos. Cermin baca dari [openClaimedNoFollowOutput] (#1892/#1942);
 *  tanpa `O_CREAT` karena berkas harus sudah ada (mode dioper 0).
 *  `android.system.Os` tersedia sejak API 21 (minSdk 23). Murni JVM
 *  agar bisa di-unit-test (tanpa Context) — tetapi `Os` adalah stub
 *  di unit test JVM, jadi pemakaiannya dikunci lewat tes call-site
 *  (pola #1892). */
internal fun openNoFollowInput(target: File): FileInputStream {
    val fd = try {
        android.system.Os.open(
            target.absolutePath,
            android.system.OsConstants.O_RDONLY or
                android.system.OsConstants.O_NOFOLLOW,
            0
        )
    } catch (e: Exception) {
        throw IOException(
            "Refusing to open ${target.absolutePath} (may be a planted symlink)", e
        )
    }
    return FileInputStream(fd)
}

/** Benarkah [file] itu sendiri symlink (#1921): `lstat` menilai
 *  komponen akhir TANPA mengikuti tautan — `isFile`/`length()`/
 *  `canonicalFile` semuanya mengikuti symlink sehingga tak bisa
 *  membedakannya. Gagal apa pun (termasuk belum ada = ENOENT)
 *  berarti bukan symlink: berkas yang belum ada tak bisa ditanam.
 *  `Os.lstat` tersedia sejak API 21 (minSdk 23). Murni JVM agar
 *  bisa di-unit-test — tetapi `Os` adalah stub di unit test JVM,
 *  jadi pemakaiannya dikunci lewat tes call-site (pola #1892). */
internal fun isPlantedSymlink(file: File): Boolean {
    return try {
        val st = android.system.Os.lstat(file.absolutePath)
        android.system.OsConstants.S_ISLNK(st.st_mode)
    } catch (e: Exception) {
        false
    }
}

/** Buka output stream tulis .part TANPA mengikuti symlink (#1921):
 *  `open(O_WRONLY|O_CREAT|O_NOFOLLOW)` + `O_APPEND` bila [append],
 *  `O_TRUNC` bila bukan — semantik persis `FileOutputStream(file,
 *  append)` yang digantikannya, ditambah penolakan atomik: symlink
 *  yang ditanam pada komponen akhir membuat open GAGAL (`ELOOP`)
 *  alih-alih menulis mengikuti tautan ke luar folder tujuan, dan
 *  tak ada jendela cek-lalu-buka. Tanpa `O_EXCL` karena .part resume
 *  memang sudah ada (pola openClaimedNoFollowOutput #1892). Mode
 *  0644 seperti berkas klaim createNewFile. `android.system.Os`
 *  tersedia sejak API 21 (minSdk 23). Murni JVM agar bisa
 *  di-unit-test (tanpa Context). */
internal fun openPartNoFollowOutput(target: File, append: Boolean): OutputStream {
    val flags = android.system.OsConstants.O_WRONLY or
        android.system.OsConstants.O_CREAT or
        android.system.OsConstants.O_NOFOLLOW or
        if (append) android.system.OsConstants.O_APPEND else android.system.OsConstants.O_TRUNC
    val fd = try {
        android.system.Os.open(target.absolutePath, flags, 420 /* 0644 */)
    } catch (e: Exception) {
        throw IOException(
            "Refusing to open ${target.absolutePath} (may be a planted symlink)", e
        )
    }
    return FileOutputStream(fd)
}

/** Buka RandomAccessFile tulis .part TANPA mengikuti symlink (#1921):
 *  `RandomAccessFile` tak punya padanan `O_NOFOLLOW`, jadi penjaganya
 *  dua lapis — `lstat` dulu (tolak bila tautan), lalu sesudah buka
 *  verifikasi fd yang dibuka (`fstat`) masih menunjuk berkas yang
 *  sama dengan `lstat` segar di path itu (perangkat+inode sama dan
 *  bukan symlink). Tanpa lapis kedua, symlink yang ditanam di antara
 *  cek dan buka tetap diikuti: pangkas/isi mengikuti target.
 *  Verifikasi dilakukan SEBELUM tulis apa pun, dan tulis berikutnya
 *  lewat fd yang sudah terbuka (tautan yang ditanam sesudahnya tak
 *  berpengaruh), jadi penolakan tak meninggalkan byte di target.
 *  `Os.lstat`/`fstat` tersedia sejak API 21 (minSdk 23). Murni JVM
 *  agar bisa di-unit-test (tanpa Context). */
internal fun openNoFollowRandomAccess(target: File): RandomAccessFile {
    if (isPlantedSymlink(target)) {
        throw IOException(
            "Refusing to open ${target.absolutePath} (may be a planted symlink)"
        )
    }
    val raf = RandomAccessFile(target, "rw")
    try {
        val opened = android.system.Os.fstat(raf.fd)
        val current = android.system.Os.lstat(target.absolutePath)
        val sameFile = opened.st_dev == current.st_dev && opened.st_ino == current.st_ino
        if (!sameFile || android.system.OsConstants.S_ISLNK(current.st_mode)) {
            throw IOException(
                "Refusing to open ${target.absolutePath} (may be a planted symlink)"
            )
        }
    } catch (e: IOException) {
        runCatching { raf.close() }
        throw e
    } catch (e: Exception) {
        runCatching { raf.close() }
        throw IOException(
            "Refusing to open ${target.absolutePath} (may be a planted symlink)", e
        )
    }
    return raf
}

/** Folder yang menampung .part unduhan menurut representasi tujuannya
 *  (murni): mengembalikan path absolut folder tujuan, atau null bila
 *  .part tetap di folder internal aplikasi. Mencerminkan cabang
 *  publish()/publishToPath() yang berakhir sebagai berkas polos:
 *  - [folderPath] terisi: bentuk `f:`/polos absolut -> foldernya;
 *    `m:` (MediaStore), path relatif, dan `content://` -> null.
 *  - destination "internal" -> null; "download" -> folder Download
 *    publik bila API <29 ATAU [allFilesAccess] aktif (perintah owner
 *    2026-12-05: di Android 10+ folder itu path asli sesudah pengguna
 *    memberi "Akses semua file"), selain itu MediaStore (null).
 *    Situs panggil hanya mengisi [allFilesAccess] di API 30+ —
 *    isExternalStorageManager tak ada di API 29 dan publish di sana
 *    tak punya jalur path-polos.
 *  - selain itu kaskade publish(): folder kustom SAF terkonfigurasi
 *    -> null (SAF tak ber-path asli); folder teks terisi -> foldernya;
 *    sisanya seperti "download".
 *  Nilai harapan dibuktikan port Python 1:1
 *  (fitur-part-folder-tujuan-20261205/port-resolver.py). */
internal fun partialFolderFor(
    folderPath: String,
    destination: String,
    customFolderConfigured: Boolean,
    textFolder: String?,
    sdkInt: Int,
    allFilesAccess: Boolean,
    publicDownloadDir: String
): String? {
    if (folderPath.isNotBlank()) {
        val dir = dirForFolderPath(folderPath) ?: return null
        return if (dir.isAbsolute) dir.path else null
    }
    if (destination == "internal") return null
    if (destination == "download") {
        return if (sdkInt >= 29 && !allFilesAccess) null else publicDownloadDir
    }
    if (customFolderConfigured) return null
    val text = textFolder?.trim().orEmpty()
    if (text.isNotEmpty()) {
        val dir = File(text)
        return if (dir.isAbsolute) dir.path else null
    }
    return if (sdkInt >= 29 && !allFilesAccess) null else publicDownloadDir
}

/** Vonis lengket warisan untuk lokasi .part (murni): folder tujuan
 *  dipakai, KECUALI .part di sana belum ada sementara .part internal
 *  ada — item warisan tetap di internal sampai selesai/dihapus agar
 *  resume tak putus dan byte lama tak disalin/digandakan. Nilai
 *  harapan dibuktikan port Python yang sama dengan partialFolderFor. */
internal fun resolvePartialFolder(
    destFolder: String?,
    destUnifiedExists: Boolean,
    internalUnifiedExists: Boolean,
    appFolder: String? = null,
    appUnifiedExists: Boolean = false
): String? {
    if (destFolder == null) return null
    // Progres yang sudah ada menang atas vonis folder terkini
    // (issue #2427): tujuan, lalu folder aplikasi SSD, lalu
    // internal warisan. Tanpa .part di mana pun: folder tujuan.
    return when {
        destUnifiedExists -> destFolder
        appFolder != null && appUnifiedExists -> appFolder
        internalUnifiedExists -> null
        else -> destFolder
    }
}

/** folderPath item -> direktori File persisnya: prefiks `f:` dibuang,
 *  spasi pinggir dibuang. Kosong / `m:` (MediaStore, bukan direktori
 *  File) -> null. Berbeda dari statFsDirForFolderPath yang hanya membaca
 *  (naik ke induk yang ada): pemanggil di sini (publish, sapuan yatim)
 *  memakai direktori persisnya, termasuk yang belum ada. Murni JVM agar
 *  bisa di-unit-test. */
internal fun dirForFolderPath(folderPath: String): java.io.File? {
    val clean = folderPath.trim()
    if (clean.isEmpty() || clean.startsWith("m:")) return null
    val path = clean.removePrefix("f:").trim()
    return if (path.isEmpty()) null else java.io.File(path)
}

/** Nama partial milik satu item yang wajib dilindungi sweeper yatim: basis
 *  `.part` SELALU ikut — item bersegmen yang jatuh ke single-stream (fallback
 *  saat Range ditolak) menulis ke basis tanpa sufiks, dan tanpa ini progres
 *  unduhan jeda-lama (>2 jam) terhapus sebagai yatim lalu mengulang dari nol.
 *  Murni agar bisa di-unit-test. */
internal fun protectedPartialNames(item: com.tasirin.httpdownloadmanager.data.DownloadItem): Set<String> {
    val base = FileNames.safe(item.fileName)
    return buildSet {
        add("$base.part")
        item.segments.forEach { add("$base.part.${it.index}") }
        // Temp adaptif jalur muxed (issue #1434): sejak temp video/audio
        // dipertahankan antar-attempt sebagai bahan resume Range, temp
        // milik item yang masih bisa melanjutkannya tak boleh tersapu
        // sebagai yatim. Perlindungannya bersyarat status (diagnosis
        // bug-99 B2): item FAILED/CANCELLED tak akan pernah memakai
        // temp itu lagi, jadi namanya tak dilindungi dan temp-nya
        // tersapu sebagai yatim biasa.
        if (adaptiveTempsProtected(item.state)) {
            addAll(adaptiveTempNames(item))
            // Sidecar identitasnya ikut dilindungi selama temp
            // masih bahan resume (issue #2947): menyapu sidecar
            // saja membuat resume tak terverifikasi dan mengulang
            // dari nol.
            addAll(adaptiveIdentityNames(item))
        }
    }
}

/** Nama-nama temp adaptif jalur muxed milik satu item (video, audio,
 *  keluaran remux), diturunkan persis seperti downloadAdaptiveMuxed
 *  membentuk tempBase-nya dari nama berkas item (basis = nama mentah
 *  dibuang sufiks .mp4/.webm, issue #467). Sumber tunggal derivasi
 *  untuk perlindungan sapuan (protectedPartialNames), deleteFiles,
 *  dan bersih-bersih batal/gagal terminal (deleteAdaptiveTemps).
 *  Murni agar bisa di-unit-test; nilai harapan dibuktikan port
 *  Python 1:1 (bug-99/port-temp-policy.py). */
internal fun adaptiveTempNames(
    item: com.tasirin.httpdownloadmanager.data.DownloadItem
): Set<String> {
    val adaptiveBase = buangSufiksEkstensi(item.fileName, ".mp4", ".webm").ifBlank { item.fileName }
    return buildSet {
        // Nama kini + warisan pra-#3047: temp lama di disk tetap
        // terlindungi sapuan dan ikut terhapus vonis final, walau
        // attempt baru menulis nama kini.
        for (tempBase in listOf(
            adaptiveTempBase(item.id, adaptiveBase),
            legacyAdaptiveTempBase(item.id, adaptiveBase)
        )) {
            for (kind in listOf("muxed", "audioM4a", "videoMp4")) {
                add(FileNames.safe("$tempBase.$kind") + ".part")
            }
        }
    }
}

/** Basis nama temp adaptif kini (issue #3047): 16 hex pertama id
 *  tanpa strip (64-bit) — potongan 8 hex lama (32-bit) bertabrakan
 *  antar-item berjudul sama pada birthday bound ribuan unduhan,
 *  mencampur byte resume dan membuat hapus temp satu item membuang
 *  temp item lain. Murni agar bisa di-unit-test; ekspektasi
 *  dibuktikan port Python 1:1
 *  (audit-dm-20261227-2/port-download-maraton10.py). */
internal fun adaptiveTempBase(id: String, base: String): String =
    "~" + id.replace("-", "").take(16) + base

/** Basis nama temp adaptif warisan pra-#3047 (8 karakter pertama
 *  id): hanya untuk perlindungan sapuan + penghapusan temp lama,
 *  tak pernah ditulis attempt baru. Murni. */
internal fun legacyAdaptiveTempBase(id: String, base: String): String =
    "~" + id.take(8) + base

/** Nama sidecar identitas temp adaptif milik satu item (issue
 *  #2947): temp video/audio masing-masing punya sidecar
 *  `<temp>.part.id` di sampingnya; keluaran remux tidak. Dipisah
 *  dari [adaptiveTempNames] agar hasAdaptiveTemps tetap menilai
 *  temp-nya saja — sidecar yatim tanpa temp bukan penanda jalur
 *  muxed. Derivasi tempBase persis adaptiveTempNames. Murni agar
 *  bisa di-unit-test. */
internal fun adaptiveIdentityNames(
    item: com.tasirin.httpdownloadmanager.data.DownloadItem
): Set<String> {
    val adaptiveBase = buangSufiksEkstensi(item.fileName, ".mp4", ".webm").ifBlank { item.fileName }
    return buildSet {
        for (tempBase in listOf(
            adaptiveTempBase(item.id, adaptiveBase),
            legacyAdaptiveTempBase(item.id, adaptiveBase)
        )) {
            for (kind in listOf("audioM4a", "videoMp4")) {
                add(FileNames.safe("$tempBase.$kind") + ".part.id")
            }
        }
    }
}

/** Temp adaptif hanya dilindungi dari sapuan selama item masih bisa
 *  memakainya untuk resume: menunggu giliran, sedang mengunduh, atau
 *  jeda. Di luar status itu temp adalah sampah yang menunggu sapuan
 *  yatim biasa. Murni agar bisa di-unit-test; nilai harapan dibuktikan
 *  port Python 1:1 (bug-99/port-temp-policy.py). */
internal fun adaptiveTempsProtected(state: DownloadState): Boolean =
    state == DownloadState.PENDING ||
        state == DownloadState.DOWNLOADING ||
        state == DownloadState.PAUSED

/** Temp adaptif boleh dibersihkan tuntas pada status ini: FAILED
 *  (terminal — attempt terakhir habis) dan CANCELLED. Pada kedua
 *  titik itu item tak akan melanjutkan temp-nya: retry manual
 *  mengekstrak URL segar dan mengunduh ulang, dan item batal sudah
 *  dibuang dari daftar (nama temp terikat id-nya). COMPLETED sengaja
 *  bukan status bersih-bersih: jalur sukses sudah membuang temp
 *  video/audio dan menerbitkan keluaran remux. Murni agar bisa
 *  di-unit-test; nilai harapan dibuktikan port Python 1:1
 *  (bug-99/port-temp-policy.py). */
internal fun adaptiveTempsDisposable(state: DownloadState): Boolean =
    state == DownloadState.FAILED || state == DownloadState.CANCELLED

/** Aturan kaskade publish (#1643), murni: berkas "jatuh" bila tujuan
 *  terkonfigurasi mana pun gagal sebelum langkah berikutnya berhasil
 *  ([customFailed]/[textFailed]), atau langkah terakhir sendiri jatuh
 *  ke internal ([finalFellBack]). */
internal fun publishCascadeFellBack(
    customFailed: Boolean,
    textFailed: Boolean,
    finalFellBack: Boolean
): Boolean = customFailed || textFailed || finalFellBack

/** Batas ukuran sidecar checksum (#1641): pembaca (sidecarChecksum)
 *  dan pemindah (move) memakai SATU aturan ini — sidecar yang lebih
 *  besar tak pernah dibaca, jadi tak perlu disalin. 8192 byte jauh di
 *  atas token checksum terpanjang (SHA-256: 64 heks + spasi + nama). */
internal const val SIDECAR_MAX_BYTES = 8192L

/** Sidecar ukuran [length] layak dibaca/disalin? (#1641) Murni. */
internal fun isSidecarWithinLimit(length: Long): Boolean =
    length <= SIDECAR_MAX_BYTES

/** Baca paling banyak [maxBytes] byte pertama dari stream [input]
 *  (#2008): versi stream dari [readBoundedBytes] — pemindah sidecar
 *  di move() membuka sumber lewat openNoFollowInput (O_NOFOLLOW),
 *  jadi baca berbatasnya wajib menerima stream yang sudah dibuka,
 *  bukan membuka ulang lewat File.inputStream() yang mengikuti
 *  symlink. Mengembalikan null bila stream melewati batas saat
 *  dibaca (TOCTOU); stream TIDAK ditutup di sini — kepemilikan
 *  tetap di pemanggil. Murni. */
internal fun readBoundedInput(input: java.io.InputStream, maxBytes: Long): ByteArray? {
    val cap = maxBytes.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    val buf = ByteArray(cap + 1)
    var read = 0
    while (read < buf.size) {
        val n = input.read(buf, read, buf.size - read)
        if (n < 0) break
        read += n
    }
    return if (read > cap) null else buf.copyOf(read)
}

/** Baca paling banyak [maxBytes] byte pertama dari [file] (#1642):
 *  cek `length()` lalu `readText()` punya jendela TOCTOU — berkas
 *  yang tumbuh/diganti di antaranya membuat readText mengalokasi
 *  string jauh lebih besar dari batas. Baca berbatas menutup jendela
 *  itu: alokasi tak pernah melewati maxBytes + 1 byte pendeteksi
 *  (byte ke-(maxBytes+1) menandakan berkas melewati batas).
 *  Mengembalikan null bila berkas melewati batas; melempar
 *  IOException bila tak bisa dibuka/dibaca. Murni. */
internal fun readBoundedBytes(file: File, maxBytes: Long): ByteArray? {
    file.inputStream().use { ins -> return readBoundedInput(ins, maxBytes) }
}

/** TTL memo ruang bebas penjaga berjalan (issue #1458). */
internal const val FREE_BYTES_MEMO_TTL_MS = 1_000L

/** Entri memo segar hanya pada umur [0, TTL): umur negatif (jam
 *  monoton tak pernah mundur, jadi ini pertahanan murah) dan umur
 *  >= TTL sama-sama basi. Murni; dibuktikan port Python 1:1
 *  (audit-dm-r15/port-1458.py). */
internal fun freeBytesMemoFresh(ageMs: Long): Boolean =
    ageMs >= 0 && ageMs < FREE_BYTES_MEMO_TTL_MS

private val PART_SEGMENT_TAIL_RE = Regex("""\.part\.\d+$""")
private val MERGE_STAGING_TAIL_RE = Regex("""\.merge\.\d+$""")
private val LEGACY_SPOOL_TAIL_RE = Regex("""\.part\.spool\.\d+$""")

/** File internal yang boleh disapu bila yatim: partial segmen/basis plus
 *  staging merge (`.merge.<nanoTime>`) yang tertinggal bila proses mati di
 *  tengah merge. Tiga pola terakhir adalah WARISAN mesin lama yang sudah
 *  dihapus (issue #1437): sidecar `.part.segs`, `.part.spool`, dan
 *  `.part.spool.<idx>` tak lagi punya penulis, jadi TIDAK dilindungi
 *  (tak masuk protectedPartialNames) — pola namanya dipertahankan di
 *  sini hanya agar sisa instalasi lama tersapu sebagai yatim, bukan
 *  untuk menghidupkan fiturnya. Pola WAJIB terjangkar di ekor nama:
 *  pola longgar ".part." di tengah nama ikut menyapu file FINAL selesai
 *  seperti `film.part.1.mp4` atau `game.part.2.rar` (pola nama arsip
 *  pecahan yang umum). Murni agar bisa di-unit-test. */
internal fun isSweepablePartial(name: String): Boolean =
    name.endsWith(".part") || PART_SEGMENT_TAIL_RE.containsMatchIn(name) ||
        MERGE_STAGING_TAIL_RE.containsMatchIn(name) ||
        name.endsWith(".part.spool") || name.endsWith(".part.segs") ||
        // Sidecar identitas adaptif yatim (issue #2947): pola
        // .part.id ikut tersapu; milik item yang masih bisa resume
        // dilindungi protectedPartialNames.
        name.endsWith(".part.id") ||
        LEGACY_SPOOL_TAIL_RE.containsMatchIn(name)

/** Kandidat sapuan partial adalah berkas biasa, bukan
 *  direktori bernama .part dan bukan symlink (issue #2955,
 *  murni): isFile mengikuti symlink sehingga symlink ke
 *  berkas tetap lolos cek isFile polos. */
internal fun isSweepablePartialFile(
    isFile: Boolean,
    isSymlink: Boolean
): Boolean = isFile && !isSymlink

/** Nama partial ini milik item yang dikenal? Nama persis dari
 *  [protectedPartialNames] selalu ya. Murni agar bisa di-unit-test. */
internal fun isProtectedPartialName(name: String, protectedNames: Set<String>): Boolean {
    // Tak peka kapital (issue #2930): listing folder FAT/exFAT bisa
    // mengembalikan kapital nama partial yang beda dari nama item
    // sesudah klaim nama mengubah kapitalnya — partial aktif tak
    // boleh tersapu hanya karena beda kapital.
    return protectedNames.any { FileNames.sameName(it, name) }
}

/** Umur minimum staging publish eksternal sebelum boleh disapu (2 jam,
 *  disamakan dengan ambang sapuan partial lain). */
internal const val EXTERNAL_STAGING_MIN_AGE_MS = 2L * 60 * 60 * 1000

/** Entri klaim staging baru (issue #2439): kunci di-URL-encode
 *  berawalan "u:" agar kunci yang memuat newline (nama folder ext4)
 *  atau '|' tak merusak format per-baris daftar klaim -- dulu
 *  klaim seperti itu tak pernah cocok saat dicari/dilupakan.
 *  Entri warisan "kunci|epochMs" tetap terbaca stagingClaimKey. */
internal fun stagingClaimEntry(key: String, notedAtMs: Long): String =
    "u:" + java.net.URLEncoder.encode(key, "UTF-8") + "|" + notedAtMs

/** Kunci dari satu entri klaim staging (issue #1682/#2439): bentuk
 *  baru "u:<kunci-terencode>|epochMs" didekode; bentuk warisan
 *  dipisah pada '|' TERAKHIR — kunci boleh memuat '|' (path berkas /
 *  URI SAF), stempel waktu di akhir tidak (pola issue #1140). Murni
 *  agar bisa di-unit-test. */
/** Belah kunci staging SAF "<uriPohon>|<nama>" (issue #2818,
 *  murni): URI pohon tak pernah memuat '|' mentah (ter-encode
 *  %7C), sedangkan nama staging sah bisa ber-'|' -- belah di
 *  pipa PERTAMA, bukan terakhir yang memotong di pipa nama dan
 *  membuat klaimnya tak pernah tersapu. */
internal fun splitSafStagingKey(key: String): Pair<String, String> {
    val idx = key.indexOf('|')
    return if (idx <= 0) "" to "" else
        key.substring(0, idx) to key.substring(idx + 1)
}

internal fun stagingClaimKey(entry: String): String {
    val raw = entry.substringBeforeLast('|')
    if (!raw.startsWith("u:")) return raw
    return runCatching {
        java.net.URLDecoder.decode(raw.removePrefix("u:"), "UTF-8")
    }.getOrDefault(raw)
}

/** True bila staging publish di folder luar boleh disapu (issue
 *  #1682): kuncinya (path absolut / "uriPohon|nama.part") TERCATAT
 *  sebagai klaim staging milik aplikasi ini DAN sudah tua. Nama saja
 *  tak cukup: berkas .part asing (mis. partial browser) yang kebetulan
 *  bernama sama dengan item dikenal dulu ikut terhapus karena sapuan
 *  hanya mencocokkan nama (isPublishStagingName, kini dihapus).
 *  Murni agar bisa di-unit-test. */
internal fun shouldSweepExternalStaging(key: String, recordedClaims: Set<String>, ageMs: Long): Boolean =
    isPathClaimed(key, recordedClaims) && ageMs > EXTERNAL_STAGING_MIN_AGE_MS

/** Entri snapshot klaim yang kuncinya tersapu (issue #2877,
 *  murni): kunci tersapu dieja menurut berkas di disk, entri
 *  menurut ejaan saat klaim dicatat -- di volume FAT keduanya
 *  bisa beda kapital, dan pemetaan persis dulu membuangnya
 *  sehingga klaim tak dilupakan. Entri duplikat sekunci ikut
 *  semua; hanya entri snapshot yang dinilai (issue #2813). */
internal fun sweptStagingEntries(
    entries: Collection<String>,
    sweptKeys: Collection<String>
): List<String> {
    // Issue #2984: pencocokan yang sama dengan matchingClaim
    // (equals ignoreCase), bukan lowercase kedua sisi -- untuk
    // pasangan seperti ſ/S keduanya tak setara sehingga klaim
    // berkas yang sudah tersapu tak pernah dilupakan.
    return entries.filter { entry ->
        matchingClaim(stagingClaimKey(entry), sweptKeys) != null
    }
}

/** Path tercatat sebagai klaim (issue #2814, murni): persis, atau
 *  beda kapital saja di volume FAT/exFAT yang lookup namanya tak
 *  peka kapital -- nama hasil resolve/rename yang berubah kapital
 *  menunjuk .part yang sama di SSD, dan pencocokan persis dulu
 *  memvonisnya asing lalu progres ditinggalkan. Primer ext4/f2fs
 *  tetap peka kapital: ejaan beda adalah berkas beda yang sah. */
internal fun isPathClaimed(path: String, claims: Collection<String>): Boolean =
    matchingClaim(path, claims) != null

/** Klaim yang cocok dengan [path] (sadar-kapital-FAT), atau
 *  null. Bentuk klaimnya sendiri dibutuhkan verifikasi induk
 *  partial (issue #2937). Murni. */
internal fun matchingClaim(
    path: String,
    claims: Collection<String>
): String? {
    if (path in claims) return path
    if (!StoragePrefs.isFatVolumePath(path)) return null
    return claims.firstOrNull {
        StoragePrefs.isFatVolumePath(it) &&
            it.equals(path, ignoreCase = true)
    }
}

/** Kunci banding direktori: alias mount primer/sekunder
 *  dilipat ke bentuk /storage agar kanonikal segar berbentuk
 *  alias (/data/media/0, /mnt/media_rw/<uuid>) tetap dinilai
 *  direktori yang sama dengan induk klaim /storage-nya,
 *  sedangkan symlink ke folder lain mengubah sisa path dan
 *  tetap tertolak (issue #2937, pola alias #2878). Murni. */
internal fun partialDirMountKey(path: String): String {
    // Alias primer user berapa pun (issue #2983): daftar lama
    // hanya user 0, sehingga klaim /storage/emulated/10 dengan
    // kanonikal /data/media/10 dinilai direktori berbeda.
    val segments = path.split('/')
    fun userSegment(index: Int): String? =
        segments.getOrNull(index)?.takeIf {
            it.isNotEmpty() && it.all { c -> c.isDigit() }
        }
    fun folded(user: String, restFrom: Int): String {
        val rest = segments.drop(restFrom).joinToString("/")
        return "/storage/emulated/$user" +
            if (rest.isEmpty()) "" else "/$rest"
    }
    if (segments.size >= 4 && segments[1] == "data" &&
        segments[2] == "media"
    ) {
        userSegment(3)?.let { return folded(it, 4) }
    }
    if (segments.size >= 6 && segments[1] == "mnt" &&
        segments[2] == "user" && segments[4] == "emulated"
    ) {
        val mountUser = userSegment(3)
        val emulatedUser = userSegment(5)
        if (mountUser != null && mountUser == emulatedUser) {
            return folded(emulatedUser, 6)
        }
    }
    if (segments.size >= 6 && segments[1] == "mnt" &&
        segments[2] == "runtime" &&
        segments[3] in listOf("default", "read", "write") &&
        segments[4] == "emulated"
    ) {
        userSegment(5)?.let { return folded(it, 6) }
    }
    for (prefix in listOf(
        "/mnt/media_rw/", "/mnt/runtime/write/",
        "/mnt/runtime/read/", "/mnt/runtime/default/"
    )) {
        if (path.startsWith(prefix)) {
            val restPath = path.removePrefix(prefix)
            val volume = restPath.substringBefore('/')
            if (volume.isNotEmpty() && volume != "emulated") {
                return "/storage/$restPath"
            }
        }
    }
    return path
}

/** Kanonikal segar direktori [dirCanon] masih direktori induk
 *  klaim partial [claimParent] (issue #2937, murni): alias
 *  primer/mount dilipat, kapital hanya dilipat di volume FAT. */
internal fun partialDirMatchesClaimParent(
    dirCanon: String,
    claimParent: String
): Boolean {
    val fresh = partialDirMountKey(dirCanon)
    val claimed = partialDirMountKey(
        VolumePaths.canonicalGrantPath(claimParent)
    )
    return if (
        StoragePrefs.isFatVolumePath(fresh) ||
        StoragePrefs.isFatVolumePath(claimed)
    ) {
        fresh.equals(claimed, ignoreCase = true)
    } else {
        fresh == claimed
    }
}

/** Direktori kandidat partial [dir] masih menunjuk direktori
 *  klaim [claimPath] (issue #2937): kanonikal segar (symlink
 *  tiap leluhur terurai) dibandingkan induk klaim yang dicatat
 *  saat .part dibuat. Direktori hilang/gagal kanonik =
 *  fail-closed, sejajar dirStillCanonical. */
internal fun partialDirStillClaimed(dir: File, claimPath: String): Boolean {
    if (!dir.isDirectory) return false
    val claimParent = claimPath.substringBeforeLast('/', "")
    if (claimParent.isEmpty()) return false
    val fresh = runCatching { dir.canonicalFile.absolutePath }
        .getOrNull() ?: return false
    return partialDirMatchesClaimParent(fresh, claimParent)
}

/** Baris MediaStore DATA membuktikan berkas nama-final sudah terbit
 *  (issue #2748): SIZE baris hanya diperbarui rute DATA sesudah
 *  writer selesai, jadi SIZE yang persis sama dengan panjang berkas
 *  berarti publish tuntas dan klaim staging atas nama final itu
 *  tertinggal/bangkit lagi -- sapuan hanya melupakan catatannya.
 *  Yatim terpotong SIZE-nya masih 0 sedangkan berkasnya berisi, dan
 *  berkas tanpa baris tak terbukti apa pun: keduanya tetap tersapu.
 *  Murni agar bisa di-unit-test. */
/** Seleksi baris DATA bukti-terbit (issue #2932, murni): volume
 *  FAT tak peka kapital, jadi ejaan DATA tersimpan yang beda
 *  kapital dari path yang dinilai tetap terbaca sebagai bukti;
 *  volume peka kapital tetap persis agar berkas senama beda
 *  kapital tak ikut membuktikan. Literal penuh (gerbang audit). */
internal fun dataRowSelection(path: String): String =
    if (StoragePrefs.isFatVolumePath(path)) {
        // Issue #2976: NOCASE hanya ASCII; LIKE sefolder +
        // saring dataRowMatchesPath di Kotlin.
        "_data LIKE ? ESCAPE '\\'"
    } else {
        "_data=?"
    }

/** Argumen seleksi baris DATA (issue #2976, murni): pola LIKE
 *  induk untuk volume FAT, path persis untuk lainnya. Karakter
 *  non-ASCII induk menjadi wildcard satu karakter karena LIKE
 *  SQLite hanya melipat kapital ASCII; kesamaan akhir tetap
 *  dinilai dataRowMatchesPath. */
internal fun dataRowSelectionArg(path: String): String {
    if (!StoragePrefs.isFatVolumePath(path)) return path
    val parent = path.substringBeforeLast('/', "")
    return likePatternEscaped(parent) + "/%"
}

/** Escape pola LIKE (issue #2976/#3029, murni): \, %, _
 *  di-escape; non-ASCII menjadi '_' (satu karakter apa pun).
 *  Iterasi per codepoint, bukan per Char: '_' LIKE SQLite
 *  cocok dengan satu karakter, sedangkan karakter astral
 *  (emoji) adalah pasangan surrogate dua Char -- iterasi Char
 *  membuatnya '__' yang tak pernah cocok sehingga kueri
 *  sefolder ber-emoji mengembalikan daftar kosong. */
internal fun likePatternEscaped(raw: String): String = buildString {
    var i = 0
    while (i < raw.length) {
        val codePoint = Character.codePointAt(raw, i)
        when {
            codePoint > 127 -> append('_')
            codePoint == '\\'.code || codePoint == '%'.code ||
                codePoint == '_'.code -> {
                append('\\')
                appendCodePoint(codePoint)
            }
            else -> appendCodePoint(codePoint)
        }
        i += Character.charCount(codePoint)
    }
}

/** Baris DATA tersimpan menunjuk path yang dinilai (issue
 *  #2976, murni): volume FAT tak peka kapital penuh termasuk
 *  Unicode, volume lain persis. */
internal fun dataRowMatchesPath(
    stored: String?,
    path: String,
    fatVolume: Boolean
): Boolean = stored != null &&
    if (fatVolume) stored.equals(path, ignoreCase = true) else stored == path

internal fun dataRowProvesPublished(rowSize: Long?, fileLength: Long): Boolean =
    rowSize != null && rowSize == fileLength

/** Varian semua-baris (issue #2812): satu baris DATA yang SIZE-nya
 *  persis panjang berkas membuktikan terbit, baris ganda/null tak
 *  membatalkan bukti itu. Murni. */
internal fun dataRowProvesPublished(
    rowSizes: List<Long?>,
    fileLength: Long
): Boolean = rowSizes.any { dataRowProvesPublished(it, fileLength) }

/** Sapuan boleh menghapus sesudah penilaian bukti DATA
 *  (issue #2975, murni): kueri gagal (null) berarti tak
 *  diketahui -- jangan hapus; daftar terbaca yang tak
 *  membuktikan terbit boleh disapu. */
internal fun dataRowSweepAllowed(
    rowSizes: List<Long?>?,
    fileLength: Long
): Boolean = rowSizes != null && !dataRowProvesPublished(rowSizes, fileLength)

/** Nama [name] adalah nama diminta [baseName] atau varian
 *  terunikkannya "stem (n).ext" (issue #2812): perlindungan
 *  sapuan klaim dulu hanya memuat nama diminta persis, sehingga
 *  terbitan sah bernama "film (1).mp4" tak terlindungi. Sufiks
 *  acak fallback FileNames.unique ikut diterima -- melindungi
 *  dari sapuan klaim sendiri selalu sisi aman. Murni. */
/** Staging [candidateName] menahan sapuan klaim final
 *  [finalName] (issue #2879, murni): namanya staging klaim ini
 *  (persis "<final>.part" atau varian terunikkannya) DAN ia
 *  tercatat/in-flight -- pola nama asing tak memblokir. */
internal fun stagingBlocksFinalSweep(
    candidateName: String,
    finalName: String,
    claimedOrInFlight: Boolean
): Boolean = claimedOrInFlight &&
    // Staging ini sudah terbukti tercatat/in-flight, jadi
    // sufiks nanoTime pendek awal boot ikut dikenali (issue
    // #2956) -- pola nama asing saja tetap tak memblokir
    // karena claimedOrInFlight wajib true di sini.
    isUniquifiedVariantOf(
        candidateName, finalName + ".part",
        allowShortNanoSuffix = true
    )

internal fun isUniquifiedVariantOf(
    name: String,
    baseName: String,
    allowShortNanoSuffix: Boolean = false
): Boolean {
    if (name == baseName) return true
    // Isi sufiks hanya bentuk yang benar-benar dihasilkan
    // FileNames.unique/suffixed (issue #2876): angka 1..999,
    // nanoTime panjang, 8 heksa UUID, atau penghitung "u<n>".
    // Alfanumerik bebas ("film (2024)", "film (backup)") adalah
    // nama asing yang yatim klaimnya wajib tetap tersapu.
    // Pengecualian [allowShortNanoSuffix] (issue #2956) hanya
    // untuk staging yang sudah terbukti tercatat/in-flight:
    // nanoTime positif 4-9 digit / negatif pendek di awal boot
    // adalah sufiks fallback yang sah di konteks itu.
    fun suffixOk(suffix: String): Boolean {
        if (!suffix.startsWith(" (") || !suffix.endsWith(")")) return false
        val inner = suffix.substring(2, suffix.length - 1)
        if (inner.isEmpty()) return false
        // Issue #2980: pengecualian nano pendek hanya bentuk
        // yang benar-benar dicetak System.nanoTime 4-9 digit
        // tanpa nol depan -- bukan semua angka (0, 0001, -1).
        fun shortNano(digits: String): Boolean =
            allowShortNanoSuffix && digits.length in 4..9 &&
                !digits.startsWith("0")
        if (inner.all { it.isDigit() }) {
            return shortNano(inner) ||
                (inner.length <= 3 &&
                    inner.toInt() in 1..999) || inner.length >= 10
        }
        if (inner.startsWith("-") &&
            inner.drop(1).all { it.isDigit() }
        ) {
            return shortNano(inner.drop(1)) || inner.length >= 11
        }
        if (inner.length == 8 &&
            inner.all { it in '0'..'9' || it in 'a'..'f' }
        ) {
            return true
        }
        return inner.length > 1 && inner[0] == 'u' &&
            inner.drop(1).all { it.isDigit() }
    }
    val dot = baseName.lastIndexOf('.')
    val stem = if (dot > 0) baseName.substring(0, dot) else baseName
    val ext = if (dot > 0) baseName.substring(dot) else ""
    if (!name.endsWith(ext)) return false
    val middle = name.removeSuffix(ext)
    if (!middle.startsWith(stem) && stem.length > 32) {
        // Basis terpotong batas byte saat diunikkkan: stem nama
        // aktual adalah awalan stem diminta -- tetapi potongan
        // sungguhan menyisakan awalan panjang (issue #2876),
        // bukan 1 karakter yang melindungi nama mirip apa pun.
        val cut = middle.removeSuffix(")").substringBeforeLast(" (", "")
        if (cut.length < 32 || !stem.startsWith(cut)) return false
        return suffixOk(middle.removePrefix(cut))
    }
    if (!middle.startsWith(stem)) return false
    return suffixOk(middle.removePrefix(stem))
}

/** Path [path] terlindungi sebagai terbitan item terdaftar
 *  (issue #2812): persis di set, atau varian terunikkkan nama
 *  item di direktori kandidat (termasuk subfolder auto-sort).
 *  Murni. */
internal fun isProtectedFinalPath(
    path: String,
    protectedPaths: Set<String>,
    protectedVariants: List<Pair<String, String>>
): Boolean {
    if (isPathClaimed(path, protectedPaths)) return true
    val parent = path.substringBeforeLast('/', "")
    val name = path.substringAfterLast('/')
    val fat = StoragePrefs.isFatVolumePath(path)
    return protectedVariants.any { (dir, baseName) ->
        (dir == parent ||
            (fat && dir.equals(parent, ignoreCase = true))) &&
            (isUniquifiedVariantOf(name, baseName) ||
                (fat && isUniquifiedVariantOf(
                    name.lowercase(java.util.Locale.ROOT),
                    baseName.lowercase(java.util.Locale.ROOT)
                )))
    }
}

/** .part yang sudah ada boleh diadopsi item ini (issue #2749):
 *  hanya bila klaimnya tercatat sebagai milik aplikasi, atau ia
 *  hidup di downloadDir internal privat. .part asing senama di
 *  folder pengguna tak pernah tercatat, jadi kelengketan folder
 *  dan pengembalian untuk ditulis wajib menolaknya -- kalau tidak
 *  engine menghapus/memangkas/menumpangi byte asing itu. Berkas
 *  yang belum ada selalu boleh: ia akan dibuat dan dicatat
 *  klaimnya. Murni agar bisa di-unit-test. */
internal fun shouldAdoptExistingPartial(
    exists: Boolean,
    claimed: Boolean,
    isInternal: Boolean
): Boolean = !exists || claimed || isInternal

/** Gabung satu bacaan volume ke minimum berjalan (issue #1683):
 *  bacaan yang GAGAL (null) dilewati, bukan dianggap 0 — 0 hanya
 *  hasil bila ada volume yang benar-benar terbaca 0 byte. Inilah yang
 *  dulu meracuni destinationFreeBytes: benihnya freeBytes() (= 0 bila
 *  StatFs downloadDir gagal) tak pernah bisa naik lagi lewat minOf,
 *  sehingga volume lain yang lega pun tetap terbaca 0 dan memicu
 *  sapuan destruktif. Murni agar bisa di-unit-test. */
/** Jangkar induk sesudah locator rute sekunder ditulis ulang ke
 *  /storage (issue #2425): kanonikal folder tujuan bila terbaca,
 *  selain itu folder tujuan itu sendiri tanpa garis miring ekor.
 *  Murni agar bisa di-unit-test. */
internal fun rewrittenParentCanon(folderPath: String, canonicalFolder: String?): String =
    canonicalFolder?.takeIf { it.isNotBlank() } ?: folderPath.trim().trimEnd('/')

/** Vonis kepemilikan dokumen ESP dari path-nya (issue #2426,
 *  murni): induk dokumen wajib direktori terbit dikenal persis,
 *  atau berada di bawah root tulis saat ini (batas segmen).
 *  Dokumen di folder asing volume yang sama tetap ditolak. */
internal fun isEspDocPathOwned(
    docPath: String,
    knownDirs: Set<String>,
    roots: List<String>
): Boolean {
    val parent = docPath.trim().trimEnd('/').substringBeforeLast('/', "")
    if (parent.isEmpty()) return false
    if (isPathClaimed(parent, knownDirs)) return true
    // Induk/root beda kapital di volume FAT adalah folder yang
    // sama (issue #2816, sejajar grantPathCovers).
    val fat = StoragePrefs.isFatVolumePath(parent)
    return roots.any { root ->
        val r = root.trim().trimEnd('/')
        if (r.isEmpty()) return@any false
        if (fat && StoragePrefs.isFatVolumePath(r)) {
            val p = parent.lowercase(java.util.Locale.ROOT)
            val rr = r.lowercase(java.util.Locale.ROOT)
            p == rr || p.startsWith("$rr/")
        } else {
            parent == r || parent.startsWith("$r/")
        }
    }
}

/** Vonis gerbang rantai sekunder (issue #2428, murni): kanonikal
 *  folder tujuan di dalam root tulis saat ini (batas segmen), atau
 *  kanonikal persis bentuk leksikalnya (tak ada symlink komponen
 *  yang menggesernya) dan berbentuk folder pengguna sah. */
internal fun secondaryChainAllowed(
    normalized: String,
    canonical: String,
    roots: List<String>,
    userFolderAllowed: Boolean
): Boolean {
    if (roots.any { root ->
            val r = root.trim().trimEnd('/')
            r.isNotEmpty() && (canonical == r || canonical.startsWith("$r/"))
        }
    ) return true
    if (!userFolderAllowed) return false
    if (canonical == normalized) return true
    // Bentuk kanonikal sah yang berbeda tanpa symlink (issue
    // #2878): kapital aktual volume FAT, dan alias mount volume
    // yang sama (/mnt/media_rw/<uuid>/... untuk
    // /storage/<uuid>/...). Sisa path wajib sama persis (atau
    // beda kapital di FAT) -- symlink ke folder lain mengubah
    // sisa itu dan tetap tertolak.
    val fat = StoragePrefs.isFatVolumePath(normalized)
    if (fat && canonical.equals(normalized, ignoreCase = true)) {
        return true
    }
    val rest = normalized.removePrefix("/storage/")
    if (rest == normalized) return false
    val volume = rest.substringBefore('/')
    if (volume.isEmpty() || volume == "emulated") return false
    val tail = rest.removePrefix(volume)
    return listOf(
        "/mnt/media_rw/", "/mnt/runtime/write/",
        "/mnt/runtime/default/"
    ).any { prefix ->
        val alias = prefix + volume + tail
        canonical == alias ||
            (fat && canonical.equals(alias, ignoreCase = true))
    }
}

/** Probe tulis direktori tanpa menyentuh berkas pengguna (issue
 *  #2432): nama probe unik per panggilan dan dibuat atomik
 *  (createNewFile = O_EXCL), jadi berkas sah bernama probe lama
 *  tak pernah dihapus, probe paralel tak saling menghapus, dan
 *  direktori bernama probe tak memvonis rute tak-writable
 *  selamanya. Hanya berkas yang baru dibuat panggilan ini yang
 *  dihapus. */
internal fun probeWritableDirectory(
    dir: File,
    onLeftover: ((File) -> Unit)? = null
): Boolean {
    if (!dir.isDirectory) return false
    repeat(4) {
        val probe = File(
            dir,
            ".httpdm-write-probe-" + java.util.UUID.randomUUID().toString()
        )
        val created = runCatching { probe.createNewFile() }.getOrDefault(false)
        if (created) {
            val deleted = runCatching { probe.delete() }.getOrDefault(false) ||
                runCatching { probe.delete() }.getOrDefault(false)
            if (!deleted && probe.exists()) {
                // Probe yang gagal dihapus tak boleh tertinggal
                // tanpa jejak (issue #2755): pemanggil mencatatnya
                // sebagai klaim staging agar sapuan yatim
                // membuangnya sesudah tua, bukan menumpuk berkas
                // tersembunyi di folder pengguna tiap ekspor log.
                onLeftover?.invoke(probe)
            }
            return true
        }
        // Nama unik bertabrakan (praktis mustahil) atau folder tak
        // writable: hanya coba nama lain bila berkasnya memang ada
        // sebagai berkas/direktori asing; selain itu vonisnya
        // tak-writable.
        if (!probe.exists()) return false
    }
    return false
}

/** Vonis hibah SAF masih dibutuhkan (issue #2434, murni): hibah
 *  folder kustom selalu dipertahankan; selain itu pohon hibah
 *  wajib menaungi, dinaungi, atau persis folder terkonfigurasi /
 *  lokasi item (batas segmen). Hibah tanpa path terpetakan dan
 *  bukan folder kustom adalah yatim. */
/** Inventaris path yang masih membutuhkan hibah SAF (issue #2513):
 *  folder teks, Extra, Galeri tersimpan, dan lokasi tiap item.
 *  Satu sumber untuk sapuan hibah yatim DAN pelepasan hibah sesudah
 *  move/pilih folder yang gagal — pelepasan yang menilai dari
 *  inventaris lebih sempit mencabut hibah lama yang masih dipakai
 *  konfigurasi/item lain (takePersistableUriPermission atas pohon
 *  yang sudah berhibah bersifat idempoten). */
internal fun configuredSafGrantPaths(
    context: Context,
    items: List<DownloadItem>
): List<String> = buildList {
    // SENGAJA tanpa plafon konsumen (issue #2934): inventaris
    // ini menentukan hibah SAF yang boleh dilepas, jadi entri
    // overflow ke-65+ wajib tetap dinilai -- memangkasnya di
    // sini menghidupkan lagi pelepasan hibah yang masih
    // terkonfigurasi. Penilaian overlap-nya operasi string
    // dengan keluar-awal, bukan probe/walk per folder.
    StoragePrefs.getTextFolder(context)?.let { add(it) }
    addAll(StoragePrefs.getExtraFolders(context))
    addAll(StoragePrefs.getGalleryFolders(context))
    items.forEach { item ->
        item.folderPath?.takeIf { it.isNotBlank() }
            ?.let { dirForFolderPath(it)?.absolutePath }?.let { add(it) }
        item.filePath?.takeIf { it.startsWith("/") }
            ?.let { File(it).parent }?.let { add(it) }
        item.contentUri?.takeIf { it.isNotEmpty() }?.let { uriText ->
            val docId = runCatching {
                DocumentsContract.getDocumentId(uriText.toUri())
            }.getOrNull()
            docId?.let { VolumePaths.treeDocumentIdToPath(it) }
                ?.let { add(File(it).parent ?: it) }
        }
    }
}

/** Vonis satu hibah pohon masih dibutuhkan konfigurasi/item mana
 *  pun (issue #2513), termasuk folder kustom folder_uri. Wajib
 *  dinilai sebelum releasePersistableUriPermission pada jalur
 *  gagal: hibah yang dilepas bisa jadi hibah lama yang menaungi
 *  folder Extra/teks/Galeri atau lokasi item selesai lain. */
internal fun safGrantStillNeeded(
    context: Context,
    uri: Uri,
    items: List<DownloadItem>
): Boolean {
    val grantPath = runCatching {
        DocumentsContract.getTreeDocumentId(uri)
    }.getOrNull()?.let { VolumePaths.treeDocumentIdToPath(it) }
    return grantStillNeeded(
        grantPath = grantPath,
        configuredPaths = configuredSafGrantPaths(context, items),
        isCustomFolderUri = uri.toString() ==
            StoragePrefs.getFolderUri(context)?.toString()
    )
}

internal fun grantStillNeeded(
    grantPath: String?,
    configuredPaths: List<String>,
    isCustomFolderUri: Boolean
): Boolean {
    if (isCustomFolderUri) return true
    val grant = grantPath?.trim()?.trimEnd('/') ?: return false
    if (grant.isEmpty()) return false
    return configuredPaths.any { raw ->
        val path = raw.trim().trimEnd('/')
        // Issue #2529: kapital FAT + alias primer + segmen ./ //
        // tak boleh membuat hibah sah terlihat yatim lalu dilepas.
        path.isNotEmpty() && VolumePaths.grantPathsOverlap(path, grant)
    }
}

/** Nama dokumen hasil createFile yang aman ditruncate (issue #2530,
 *  murni): dokumen baru selalu kosong, jadi ukuran >0 berarti provider
 *  mengembalikan dokumen lama milik pihak lain — apa pun nama
 *  aktualnya. length() yang melempar (null) gagal-tertutup, bukan
 *  dianggap kosong. null = tolak, jangan truncate/hapus. Nama
 *  aktual kosong/blank dari provider jatuh ke nama diminta (issue
 *  #2581, sejajar actualNameOrFallback) -- nama hasil klaim kosong
 *  tak boleh menjadi nama terbitan. */
/** Dokumen SAF yang ditolak klaim boleh dibuang (issue #2819,
 *  murni): hanya bila ukuran PERTAMA dan cek ulang sama-sama
 *  terbukti 0 byte (issue #2875) -- penolakan karena length()
 *  pertama melempar atau dokumen berisi yang kemudian
 *  dikosongkan pihak lain tak membuktikan dokumen ini buatan
 *  panggilan ini, jadi wajib ditinggalkan. */
internal fun rejectedDocDeletable(
    firstSize: Long?,
    recheckedSize: Long?,
    isFile: Boolean
): Boolean = isFile && firstSize == 0L && recheckedSize == 0L

internal fun claimedDocName(
    actual: String?,
    requested: String,
    size: Long?,
    isFile: Boolean
): String? =
    // Issue #2972: dokumen direktori berukuran 0 dan ukuran
    // negatif (tak diketahui) sebelumnya lolos sebagai dokumen
    // baru kosong, lalu jalur gagal menghapusnya -- delete()
    // direktori di ExternalStorageProvider bersifat rekursif.
    if (!isFile || size != 0L) null
    else actualNameOrFallback(actual, requested)

/** Hapus dokumen SAF hanya bila terbukti berkas (issue #2972):
 *  delete() atas direktori bisa rekursif di provider, jadi
 *  semua pembersihan dokumen klaim/staging lewat sini. */
internal fun safDocMayBeOwned(mime: String?, espFileProven: Boolean): Boolean =
    when {
        mime == DocumentsContract.Document.MIME_TYPE_DIR -> false
        mime != null -> true
        else -> espFileProven
    }

private fun deleteDocIfFile(doc: DocumentFile) {
    runCatching { if (doc.isFile) doc.delete() }
}

/** Sapuan klaim final/pending jatuh tempo (issue #2978,
 *  murni): umur >= ambang, atau cap masa depan MELEWATI
 *  toleransi skew 24 jam (jam sempat maju lalu dikoreksi) --
 *  selisih negatif polos sebelumnya menunda sapuan sampai jam
 *  menyusul cap itu, bisa bertahun-tahun. Cap masa depan
 *  dalam toleransi tetap ditunda melindungi tulis aktif. */
internal fun claimSweepDue(
    notedAt: Long,
    nowMs: Long,
    minAgeMs: Long = 2L * 60 * 60 * 1000
): Boolean =
    nowMs - notedAt >= minAgeMs ||
        notedAt > nowMs + 24L * 60 * 60 * 1000

/** Sapuan baris pending boleh jalan (issue #3040, murni):
 *  jatuh tempo claimSweepDue DAN barisnya tak sedang ditulis
 *  proses ini -- cap masa depan jauh dari lompatan jam tak
 *  boleh menghapus baris IS_PENDING penulis aktif, sedangkan
 *  yatim (penulis mati, registri kosong) tetap tersapu. */
internal fun pendingSweepAllowed(
    notedAt: Long,
    nowMs: Long,
    inFlight: Boolean
): Boolean = !inFlight && claimSweepDue(notedAt, nowMs)

/** Masa tenggang prune hibah SAF baru (issue #2531, murni): hibah
 *  yang dicatat <24 jam lalu tak dilepas walau foldernya belum
 *  tersimpan. Stempel masa depan dalam toleransi skew 24 jam
 *  ikut ditunda — melepas hibah sah jauh lebih mahal daripada
 *  menunda prune — tetapi stempel masa depan jauh (jam sempat
 *  maju lalu dikoreksi, issue #2952) tak menunda tanpa batas
 *  sampai jam menyusulnya; hibah terkonfigurasi tetap dilindungi
 *  grantStillNeeded. */
internal fun grantPruneDeferred(notedAt: Long?, nowMs: Long): Boolean =
    notedAt != null &&
        notedAt <= nowMs + 24L * 60 * 60 * 1000 &&
        nowMs - notedAt < 24L * 60 * 60 * 1000

/** Nama aktual provider atau fallback nama diminta (issue #2532,
 *  murni): nama kosong/blank dari baca-balik tak boleh menggantikan
 *  nama yang diminta. */
internal fun actualNameOrFallback(actual: String?, fallback: String): String =
    actual?.takeIf { it.isNotBlank() } ?: fallback

/** Klaim boleh dilupakan hanya bila terbit atau terbukti hilang
 *  (issue #2533, murni): hapus yang gagal meninggalkan yatim yang
 *  masih tercatat sehingga sapuan berikutnya bisa membuangnya. */
internal fun claimForgetAllowed(completed: Boolean, existsAfter: Boolean): Boolean =
    completed || !existsAfter

/** Klaim rute MediaStore DATA boleh dilupakan hanya bila baris DAN
 *  berkas fisik sama-sama terbukti hilang (issue #2533, murni). */
internal fun dataClaimSafeToWrite(fdSize: Long?): Boolean = fdSize == 0L

internal fun dataClaimForgetAllowed(
    deletedRows: Int,
    rowGone: Boolean,
    fileExists: Boolean
): Boolean = (deletedRows > 0 || rowGone) && !fileExists

/** Buat segmen direktori yang belum ada di bawah [root] satu per
 *  satu (issue #2534): rute runtime/media_rw dulu hanya mem-probe
 *  folder tujuan apa adanya sehingga subfolder baru selalu gagal.
 *  Segmen yang sudah ada sebagai berkas/symlink ditolak; root yang
 *  tak ada tak dibuatkan (volume belum ter-mount bukan urusan rute
 *  ini). */
internal fun ensureDirSegments(root: File, segments: List<String>): Boolean {
    var current = root
    if (!current.isDirectory) return false
    for (segment in segments) {
        if (segment.isEmpty() || segment == "." || segment == "..") return false
        current = File(current, segment)
        if (current.isDirectory && !isPlantedSymlink(current)) continue
        if (current.exists() || isPlantedSymlink(current)) return false
        if (!runCatching { current.mkdir() }.getOrDefault(false)) return false
        if (!current.isDirectory || isPlantedSymlink(current)) return false
    }
    return true
}

/** Pola LIKE nama kandidat keunikan MediaStore (issue
 *  #3039, murni): semua kandidat FileNames.unique berawalan
 *  stem nama (nama itu sendiri dan varian "stem (n).ext",
 *  termasuk kandidat terpotong batas byte yang tetap
 *  berawalan stem), jadi awalan stem yang dibatasi 32 char
 *  + '%' adalah saringan atas yang aman -- baris yang bisa
 *  bertabrakan selalu lolos, sisanya tak dimuat. Non-ASCII
 *  menjadi wildcard satu karakter (kapital Unicode dinilai
 *  ignoreCase di Kotlin, issue #2976). */
internal fun mediaStoreNameLikePattern(fileName: String): String {
    val dot = fileName.lastIndexOf('.')
    val base = if (dot > 0) fileName.substring(0, dot) else fileName
    return likePatternEscaped(base.take(32)) + "%"
}

/** Seleksi kueri keunikan MediaStore (issue #2538/#3039,
 *  murni): nama dipersempit pola awalan stem kandidat dan
 *  folder dibandingkan LIKE (volume FAT tak peka kapital),
 *  akar volume (relativePath kosong) cocok dengan
 *  RELATIVE_PATH kosong/null/'/' -- bukan '/' saja yang tak
 *  pernah cocok. relativePath null berarti seluruh koleksi
 *  secara folder, tetapi tetap dipersempit pola nama --
 *  dulu seleksi null memuat SELURUH koleksi ke memori tiap
 *  publish. Argumen dikembalikan terpisah; seleksi tak
 *  pernah null. */
internal fun mediaStoreNameSelection(
    relativePath: String?,
    fileName: String
): Pair<String, List<String>> {
    // Issue #2976: nama tak lagi disaring COLLATE NOCASE (hanya
    // ASCII); seleksi ini hanya mempersempit ke kandidat
    // berawalan stem di folder tujuan, nama + folder akhir
    // dinilai ignoreCase di Kotlin.
    val nameSelection = "_display_name LIKE ? ESCAPE '\\'"
    val nameArg = mediaStoreNameLikePattern(fileName)
    if (relativePath == null) return nameSelection to listOf(nameArg)
    val rel = relativePath.trim('/')
    if (rel.isEmpty()) {
        return nameSelection +
            " AND (relative_path='' OR relative_path IS NULL" +
            " OR relative_path='/')" to listOf(nameArg)
    }
    // Bentuk tanpa garis miring ekor ikut cocok (issue #2576):
    // baris lama provider bisa menyimpan relative_path='Movies'
    // dan folder yang sama tak boleh lolos sebagai nama bebas.
    // LIKE + wildcard non-ASCII untuk kapital Unicode (#2976).
    return nameSelection +
        " AND (relative_path LIKE ? ESCAPE '\\'" +
        " OR relative_path LIKE ? ESCAPE '\\')" to
        listOf(nameArg, likePatternEscaped("$rel/"), likePatternEscaped(rel))
}

/** Baris MediaStore berada di folder tujuan (issue #2976,
 *  murni): folder dibandingkan ignoreCase penuh; relativePath
 *  null berarti seluruh koleksi, kosong berarti akar volume. */
internal fun mediaStoreRowInFolder(
    storedRelativePath: String?,
    relativePath: String?
): Boolean {
    if (relativePath == null) return true
    val rel = relativePath.trim('/')
    val stored = storedRelativePath?.trim('/') ?: ""
    return stored.equals(rel, ignoreCase = true)
}

/** Path folder aplikasi volume sekunder dari folder tujuan
 *  (issue #2544, murni): tujuan dinormalisasi leksikal dulu dan
 *  segmen volumenya divalidasi, bukan diteruskan mentah. */
internal fun secondaryAppDirPath(destPath: String, packageName: String): String? {
    val normalized = VolumePaths.normalizeLexically(destPath.trim())
    if (!VolumePaths.isSecondaryVolumePath(normalized)) return null
    val segments = normalized.trim('/').split('/').filter { it.isNotEmpty() }
    if (segments.size < 2 || segments[0] != "storage") return null
    val volume = segments[1]
    if (volume == "emulated" || volume == "self" ||
        volume == "." || volume == ".."
    ) return null
    return "/storage/$volume/Android/data/$packageName/files"
}

internal fun minFreeBytes(current: Long?, read: Long?): Long? = when {
    read == null -> current
    current == null -> read
    else -> minOf(current, read)
}
