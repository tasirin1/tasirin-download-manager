package com.tasirin.httpdownloadmanager.data

import android.content.Context
import android.util.Log
import com.tasirin.httpdownloadmanager.util.Crypto
import java.io.File
import java.util.Collections
import java.util.UUID

class DownloadRepository(context: Context) {

    private val prefs = context.getSharedPreferences("downloads", Context.MODE_PRIVATE)
    // Berkas prefs TERPISAH khusus progres (issue #1433): commit
    // SharedPreferences menulis ulang SELURUH berkas, jadi progres kecil
    // yang di-commit tiap ±2 dtk dulu ikut menulis ulang blob antrean
    // penuh (KEY_ITEMS) + fsync tiap kalinya. Di berkas sendiri, commit
    // progres hanya membayar ukuran progres itu sendiri. Koordinasi
    // snapshot-vs-progres tetap lewat monitor kelas ini + nomor urut
    // progressVersion (lihat saveProgress/writePrepared).
    private val progressPrefs =
        context.getSharedPreferences("downloads_progress", Context.MODE_PRIVATE)
    // Cache hasil enkripsi kredensial per kombinasi empat field sensitif: menghindari AES
    // + IV acak diulang tiap kali save penuh (hot path download aktif).
    // synchronizedMap: save bisa dipanggil dari thread UI (flush) dan IO (job).
    private val credCache = Collections.synchronizedMap(HashMap<String, Quad>())
    // Generasi kunci Keystore terakhir yang dilihat cache di atas
    // (issue #2301); berubah = seluruh ciphertext cache basi.
    @Volatile private var credCacheKeyGeneration = Crypto.keyGeneration

    // True bila load terakhir terdegradasi (blob ada tapi tak terbaca):
    // SEMUA save diblokir agar tak menimpa blob mentah secara permanen.
    @Volatile private var degradedLoad = false
    // Kredensial terenkripsi apa adanya per id, untuk memulihkan field yang
    // gagal di-decrypt (keystore invalid) agar save tak menimpa permanen "".
    private val storedCreds = HashMap<String, Quad>()
    // Penjaga urutan snapshot PreparedSave dan versi progres ringan;
    // keduanya hanya disentuh di dalam monitor persist (issue #370).
    private var persistSeq = 0L
    private var writtenPersistSeq = 0L
    private var progressVersion = 0L
    // Epoch progres (issue #1857): naik tiap clearResumeState membatalkan
    // resume — tulis progres yang dijadwalkan SEBELUM pembatalan membawa
    // epoch lama dan ditolak saveProgress. Hanya disentuh di dalam
    // monitor kelas ini, seperti progressVersion.
    private var progressEpoch = 0L
    // True bila commit penghapusan blob progres saat invalidateProgress
    // gagal (issue #2547): blob pra-pembatalan masih di disk, jadi
    // penghapusan dicoba lagi di writePrepared/load berikutnya dan
    // overlay load dilewati selama flag ini hidup. Hanya disentuh di
    // dalam monitor kelas ini. Utang ini juga PERSISTEN (issue
    // #2894): penanda di berkas progres dicatat SEBELUM penghapusan
    // blob dicoba dan baru dibersihkan sesudah penghapusan terbukti,
    // jadi kematian proses tak membangkitkan byte yang dibatalkan.
    // Nilai awal dibaca dari disk agar instance baru langsung tahu.
    // Penanda utang kedua berupa berkas marker kosong
    // (issue #3006): commit SharedPreferences menulis ulang
    // seluruh berkas dan gagal saat disk penuh, sedangkan
    // membuat berkas kosong hanya butuh entri direktori --
    // utang tetap tercatat lintas proses pada kegagalan
    // commit ganda yang dulu hanya hidup di memori.
    private val progressDebtMarker =
        File(context.filesDir, "progress_invalidated.marker")
    private var progressInvalidationPending: Boolean =
        progressDebtPending(
            readProgressInvalidationFlag {
                progressPrefs.getBoolean(KEY_PROGRESS_INVALIDATED, false)
            },
            runCatching { progressDebtMarker.exists() }
                .getOrDefault(false)
        )

    // True bila load terakhir menemukan kredensial tersimpan lemah
    // (plaintext eksplisit/legacy) — engine menindaklanjutinya dengan
    // penulisan ulang terenkripsi saat start (issue #209; isWeakStorage
    // sebelumnya tak punya konsumen produksi sama sekali).
    @Volatile private var weakStorageFound = false

    fun hasWeakStoredCredentials(): Boolean = weakStorageFound

    /** Hitung ulang flag penyimpanan lemah dari [storedCreds] saat ini
     *  (issue #1873): dipakai load() dan tiap preparePersist, supaya
     *  flag mengikuti nilai tersimpan terbaru, bukan hanya hasil load. */
    private fun recomputeWeakStorage() {
        // Kegagalan decrypt v1: ikut menandai lemah (issue
        // #2919): blob rusak/kunci invalid yang dipertahankan
        // verbatim wajib memunculkan peringatan, bukan 401
        // generik tanpa petunjuk. Dinilai terhadap payload yang
        // masih tersimpan (issue #2962) agar peringatan bersih
        // sesudah kredensial diperbaiki tanpa restart.
        weakStorageFound = storedCreds.values.any { isWeakCredentialQuad(it) } ||
            Crypto.hasDecryptFailureAmong(
                storedCreds.values.flatMap {
                    listOf(it.first, it.second, it.third, it.fourth)
                }
            )
    }

    /** Apakah prefs menyimpan blob antrean (bedakan fresh install vs corrupt). */
    fun hadStoredItems(): Boolean = prefs.contains(KEY_ITEMS)

    // Sinkron dengan persistItems: save dari thread UI (flush) dan IO (job)
    // bisa tumpang tindih dan merusak storedCreds (HashMap polos) sehingga
    // kredensial pulihan-decrypt tertimpa/nol permanen.
    @Synchronized
    fun load(): List<DownloadItem> {
        // Tipe nilai salah (issue #2592): getString melempar
        // ClassCastException bila blob tersimpan bukan String
        // (restore rusak/edit tangan/korupsi berkas prefs).
        // Pengecualian itu dulu keluar sebelum degradedLoad diset,
        // pemanggil menelannya sebagai daftar kosong, dan save
        // rutin pertama menimpa blob mentah permanen — persis
        // kehilangan yang dicegah degradasi blob JSON korup.
        // Kini diperlakukan sama: degradasi, save diblokir.
        val (raw, itemsTypeCorrupt) = readPrefsString {
            prefs.getString(KEY_ITEMS, null)
        }
        if (itemsTypeCorrupt) {
            Log.w(
                "DownloadRepository",
                "Queue blob has non-String type; saves blocked until explicit clear"
            )
            degradedLoad = true
            storedCreds.clear()
            recomputeWeakStorage()
            return emptyList()
        }
        if (raw == null) {
            // Blob absen (issue #2557): state load sebelumnya dalam
            // proses yang sama wajib ikut reset — tanpa ini flag
            // degradasi memblokir semua save selamanya dan
            // storedCreds basi bisa menyuntikkan kredensial lama ke
            // item baru yang kebetulan ber-id sama.
            degradedLoad = false
            storedCreds.clear()
            recomputeWeakStorage()
            return emptyList()
        }
        // Satu parse untuk tiga kebutuhan (daftar + panjang degradasi +
        // kredensial tersimpan): blob antrean besar sebelumnya di-parse 3x
        // tiap load (length + decode + readStoredCreds).
        val arr = runCatching { org.json.JSONArray(raw) }.getOrNull()
        // Kredensial tersimpan diambil dari item hasil decode
        // itu sendiri (issue #2644): entri valid pertama per id,
        // plafon hasil, dan plafon panjang field yang sama
        // persis dengan decode — bukan sapuan terpisah yang bisa
        // mengambil entri invalid/duplikat/di luar plafon.
        val (decodedItems, authOverflow) = if (arr != null) {
            DownloadItemCodec.decodeWithStoredAuthOverflow(arr)
        } else {
            emptyList<DownloadItem>() to emptyMap()
        }
        val items = decodedItems.map { item ->
            // Kredensial dan secret header/body disimpan terenkripsi (API 23+);
            // data era Android 5.0-5.1 tersimpan plaintext (Keystore AES belum tersedia)
            // dan nilai lama tanpa prefix lolos apa adanya lewat decrypt.
            item.copy(
                username = Crypto.decrypt(item.username),
                password = Crypto.decrypt(item.password),
                headers = Crypto.decrypt(item.headers),
                postBody = Crypto.decrypt(item.postBody)
            )
        }
        // Degradasi SEBAGIAN ikut memblokir save (issue #1673): dulu
        // hanya kehilangan TOTAL yang terdeteksi (items kosong tapi blob
        // tak kosong), sehingga satu entri korup hilang diam-diam dan
        // save terjadwal berikutnya menimpa blob mentah. Entri yang
        // hilang dicatat agar tak senyap — codec sendiri murni JVM
        // tanpa logger, jadi pencatatan di sini.
        val arrLen = arr?.length() ?: 0
        val dropped = arr?.let { DownloadItemCodec.countDropped(it) } ?: 0
        if (dropped > 0) {
            Log.w(
                "DownloadRepository",
                "Degraded queue blob: $dropped of $arrLen entries " +
                    "lost while decoding; saves blocked until explicit clear"
            )
        }
        degradedLoad = isDegradedLoad(dropped, items.size, arr?.length())
        storedCreds.clear()
        storedCreds.putAll(storedCredsOf(decodedItems, authOverflow))
        recomputeWeakStorage()
        // Penanda persisten bisa mendarat sesudah instance ini
        // dibuat (issue #2894): baca ulang dari disk.
        if (!progressInvalidationPending) {
            progressInvalidationPending = progressDebtPending(
                readProgressInvalidationFlag {
                    progressPrefs.getBoolean(KEY_PROGRESS_INVALIDATED, false)
                },
                runCatching { progressDebtMarker.exists() }
                    .getOrDefault(false)
            )
        }
        // Marker basi terhadap blob segar bukan utang (issue
        // #3051): nilai generasi sebelum melewati overlay.
        refreshProgressDebtPending()
        if (!shouldOverlayStoredProgress(progressInvalidationPending)) {
            // Blob progres pra-pembatalan belum terhapus dari disk
            // (issue #2547): coba hapus lagi, dan jangan overlay
            // nilainya ke snapshot yang sudah dibatalkan.
            if (settleProgressInvalidation(
                    clearBlobs = { clearProgressBlobs(blocking = true) },
                    clearFlag = { clearProgressInvalidationFlag(blocking = true) },
                    persistFlag = { persistProgressInvalidationFlag(blocking = true) }
                )
            ) {
                progressInvalidationPending = false
            } else {
                Log.w("DownloadRepository", "Progress invalidation retry failed at load")
            }
            return items
        }
        return DownloadItemCodec.overlayProgress(items, readProgressRaw())
    }

    /** Progres mentah dari berkas progres baru; migrasi satu kali dari
     *  berkas lama (issue #1433): instalasi pra-pemisahan menyimpan
     *  KEY_PROGRESS di berkas "downloads" — nilai itu dipindah ke berkas
     *  progres (ditulis ke berkas baru, lalu dihapus dari berkas lama)
     *  agar resume sesudah upgrade tak kehilangan progres terakhir.
     *  Hanya dipanggil dari load yang @Synchronized. */
    private fun readProgressRaw(): String? {
        // Tipe nilai salah di berkas progres (issue #2592) tak
        // boleh melempar sesudah item berhasil di-decode — dulu
        // hasilnya daftar kosong + save menimpa antrean sehat.
        // Progres bertipe salah diabaikan (snapshot antrean tetap
        // membawa byte terakhirnya); salinan legacy yang lebih tua
        // tidak dibangkitkan menggantikan berkas baru yang korup.
        val (newRaw, newTypeCorrupt) = readPrefsString {
            progressPrefs.getString(KEY_PROGRESS, null)
        }
        if (newTypeCorrupt) {
            Log.w("DownloadRepository", "Progress blob has non-String type; ignored")
            return null
        }
        val (legacyRaw, legacyTypeCorrupt) = if (newRaw == null) {
            readPrefsString { prefs.getString(KEY_PROGRESS, null) }
        } else {
            null to false
        }
        if (legacyTypeCorrupt) {
            Log.w("DownloadRepository", "Legacy progress has non-String type; ignored")
            return null
        }
        return when (progressSource(newRaw != null, legacyRaw != null)) {
            ProgressSource.NEW_FILE -> newRaw
            ProgressSource.LEGACY_MIGRATE -> {
                val value = legacyRaw!!
                // Hanya hapus warisan bila tulis berkas baru terbukti
                // (issue #2300): commit gagal + hapus jalan = progres
                // hilang permanen.
                if (progressPrefs.edit().putString(KEY_PROGRESS, value).commit()) {
                    // Hasil hapus legacy dinilai (issue #2593):
                    // gagal = salinan basi tertutup salinan baru
                    // untuk sementara, tetapi setiap jalur
                    // penghapusan progres kini ikut menghapus
                    // legacy dan kegagalannya menjadi pending —
                    // jadi ia tak bisa membangkitkan progres yang
                    // sudah dibatalkan sesudah berkas baru terhapus.
                    if (!prefs.edit().remove(KEY_PROGRESS).commit()) {
                        Log.w(
                            "DownloadRepository",
                            "Legacy progress removal failed; cleared with next progress clear"
                        )
                    }
                } else {
                    Log.w("DownloadRepository", "Progress migration commit failed; legacy kept")
                }
                value
            }
            ProgressSource.NONE -> null
        }
    }

    /** Simpan progres kompak (id -> bytes/total + downloaded per segmen pada
     *  larik `s`, sejak issue #648) tanpa enkripsi; dipanggil berkala selama
     *  download aktif. Commit sinkron (bukan
     *  apply): apply async bisa mendarat SETELAH commit snapshot penuh
     *  (persistItems + penghapusan progres) sehingga progres basi menimpa
     *  data segar saat load. Menulis ke berkas progres sendiri (issue
     *  #1433) agar commit ±2 dtk ini tak menulis ulang blob antrean.
     *  Dipanggil dari thread IO engine, bukan main. */
    // Sinkron dengan persistItems/load: tanpa lock, commit progres bisa
    // mendarat SEBELUM commit snapshot penuh yang di-encode lebih dulu
    // (persistItems + penghapusan progres), sehingga progres segar terhapus
    // dan load memakai byte satu tick lebih tua. Satu monitor mengurutkan
    // commit sesuai urutan encode — kini lintas dua berkas prefs, dengan
    // progressVersion sebagai penengahnya (lihat writePrepared).
    @Synchronized
    fun saveProgress(items: List<DownloadItem>, epoch: Long) {
        // Tulis basi (issue #1857): job progres yang dijadwalkan sebelum
        // clearResumeState sudah membaca daftar item lama (byte/total
        // lama) — walau coroutine-nya baru jalan sesudah pembatalan,
        // epoch-nya kedaluwarsa dan tulisnya dibuang, bukan menimpa
        // blob dengan progres basi yang overlayProgress akan
        // membangkitkan lagi saat load.
        if (!isProgressWriteFresh(epoch, progressEpoch)) return
        // Versi hanya naik bila commit terbukti (issue #2547):
        // commit gagal yang tetap menaikkan versi membuat snapshot
        // penuh berikutnya mengira ada progres lebih baru dan tidak
        // menghapus blob lama, yang lalu ter-overlay basi saat load.
        // Blob segar + pembersihan penanda utang dalam SATU commit
        // (issue #2894): penanda tak boleh tersisa menuduh blob
        // segar ini sebagai pra-pembatalan sesudah restart.
        val commitOk = progressPrefs.edit()
            .putString(
                KEY_PROGRESS,
                DownloadItemCodec.encodeProgress(
                    items, UUID.randomUUID().toString()
                )
            )
            .remove(KEY_PROGRESS_INVALIDATED).commit()
        progressVersion = progressVersionAfterSave(progressVersion, commitOk)
        if (commitOk) {
            // Blob kini progres segar bergenerasi baru; utang
            // penghapusan lama lunas tertimpa. Marker ikut dibuang;
            // bila tak terbuang ia basi terhadap generasi blob ini
            // dan tak lagi menuduhnya (issue #3051) — pending tetap
            // lunas, bukan fail-closed terhadap blob segar.
            runCatching { progressDebtMarker.delete() }
            progressInvalidationPending = false
        } else {
            Log.w("DownloadRepository", "Progress commit failed")
        }
    }

    /** Epoch progres saat ini (issue #1857): ditangkap engine di
     *  scheduleProgressSave, di dalam monitor yang sama dengan
     *  updateItem/clearResumeState, supaya epoch dan daftar yang
     *  dibaca coroutine-nya berasal dari sisi yang sama dari
     *  pembatalan resume. */
    @Synchronized
    fun currentProgressEpoch(): Long = progressEpoch

    /** Batalkan progres basi (issue #1857): dipanggil clearResumeState
     *  sesudah partial + rencana segmen dibuang. Menaikkan epoch
     *  sehingga tulis progres pra-pembatalan ditolak, dan menghapus
     *  blob progres yang tersimpan supaya load berikutnya tidak
     *  menerapkan max() dari blob basi ke snapshot yang sudah nol.
     *  progressVersion ikut naik supaya snapshot yang di-encode
     *  sebelum pembatalan tidak menghapus blob progres segar
     *  sesudahnya saat commit (lihat writePrepared). */
    @Synchronized
    fun invalidateProgress() {
        progressEpoch++
        progressVersion++
        // Catat utang di disk DULU (issue #2894): bila commit
        // penghapusan blob sesudah ini gagal lalu proses mati,
        // instance berikutnya tetap tahu overlay wajib dilewati.
        val flagPersisted =
            persistProgressInvalidationFlag(blocking = true)
        if (settleProgressInvalidation(
                clearBlobs = { clearProgressBlobs(blocking = true) },
                clearFlag = { clearProgressInvalidationFlag(blocking = true) },
                persistFlag = { persistProgressInvalidationFlag(blocking = true) }
            )
        ) {
            progressInvalidationPending = false
        } else {
            // Jangan diam: blob pra-pembatalan masih di disk dan
            // akan membangkitkan byte yang dibatalkan saat load
            // (issue #2547). Flag pending memaksa percobaan ulang
            // penghapusan + melewati overlay sampai berhasil.
            progressInvalidationPending = true
            Log.w(
                "DownloadRepository",
                "Progress invalidation commit failed; retry pending " +
                    "(flagPersisted=$flagPersisted)"
            )
        }
    }

    fun save(items: List<DownloadItem>) {
        persistItems(items, blocking = false)
    }

    // Tulis sinkron (commit) untuk jalur flush: pause/cancel/selesai/add.
    // apply() async bisa hilang bila proses mati sebelum antrean tulis jalan.
    fun saveImmediate(items: List<DownloadItem>) {
        persistItems(items, blocking = true)
    }

    /** Snapshot yang SUDAH ter-encode sekali untuk pola apply-dulu +
     *  commit-kemudian pada flush main thread (issue #370): tanpa ini
     *  flushSave membayar encode JSON + peta kredensial yang sama dua
     *  kali untuk data yang identik. Urutan antar-snapshot dijaga nomor
     *  urut di writePrepared — snapshot basi tidak menimpa yang baru. */
    class PreparedSave internal constructor(
        internal val seq: Long,
        internal var encoded: String,
        internal var progressVersion: Long,
        internal var newStoredCreds: Map<String, Quad>,
        internal val clearDegraded: Boolean,
        // Generasi kunci saat encode + sumber plaintext untuk
        // encode ulang bila kunci terinvalidasi sebelum commit
        // (issue #2635); var agar snapshot yang sama (pola
        // apply lalu commit) diperbarui di tempat, seq tetap.
        internal var keyGeneration: Long,
        internal val sourceItems: List<DownloadItem>,
        internal val userCleared: Boolean
    )

    fun prepareSave(items: List<DownloadItem>): PreparedSave? =
        preparePersist(items, userCleared = false)

    fun applyPrepared(prepared: PreparedSave) = writePrepared(prepared, blocking = false)

    fun commitPrepared(prepared: PreparedSave) = writePrepared(prepared, blocking = true)

    /** Penghapusan eksplisit pengguna saat antrean kosong: tulis blob kosong
     *  dan lepas flag degraded agar sisa blob korup tak menetap selamanya.
     *  Hanya untuk aksi clear/hapus eksplisit, bukan save rutin. */
    fun clearAll() {
        persistItems(emptyList(), blocking = true, userCleared = true)
    }

    private fun persistItems(items: List<DownloadItem>, blocking: Boolean, userCleared: Boolean = false) {
        val prepared = preparePersist(items, userCleared) ?: return
        writePrepared(prepared, blocking)
    }

    @Synchronized
    private fun preparePersist(items: List<DownloadItem>, userCleared: Boolean): PreparedSave? {
        // Load terdegradasi = blob corrupt, bukan antrean kosong sungguhan:
        // BLOKIR SEMUA save (issue #1610) — bukan hanya yang kosong.
        // Dulu hanya save kosong yang ditolak, sehingga save non-empty
        // pertama sesudah load terdegradasi (mis. satu unduhan baru di
        // jendela muat awal) menimpa blob mentah dan menghapus seluruh
        // antrean lama permanen, lalu mematikan flag degraded selamanya.
        // Blob mentah dipertahankan untuk forensik + pemulihan sampai
        // penghapusan eksplisit pengguna (niat jelas, via clearAll).
        if (shouldBlockDegradedSave(degradedLoad, userCleared)) return null
        // Seluruh snapshot wajib satu generasi kunci (issue
        // #2635): invalidasi di tengah map membuat item awal
        // terenkripsi kunci lama yang dibuang. Ulangi encode
        // utuh sampai generasi stabil, berplafon seperti Quad.
        var attempt = 0
        var generationAtStart: Long
        var encItems: List<DownloadItem>
        do {
            attempt++
            generationAtStart = Crypto.keyGeneration
            encItems = items.map { item ->
                val stored = storedCreds[item.id]
                if (stored != null && (shouldRestoreStored(item.username, stored.first, DownloadItemCodec.MAX_ADD_AUTH_CHARS) ||
                            shouldRestoreStored(item.password, stored.second, DownloadItemCodec.MAX_ADD_AUTH_CHARS) ||
                            shouldRestoreStored(item.headers, stored.third, DownloadItemCodec.MAX_ADD_HEADERS_CHARS) ||
                            shouldRestoreStored(item.postBody, stored.fourth, DownloadItemCodec.MAX_ADD_POST_BODY_CHARS))
                ) {
                    // Sebagian field gagal di-decrypt: enkripsi ulang
                    // per field yang sehat dengan stabilitas generasi
                    // yang sama seperti jalur normal (issue #2635),
                    // pertahankan blob asli untuk yang gagal.
                    val quad = restoredCreds(item, stored)
                    item.copy(
                        username = quad.first, password = quad.second,
                        headers = quad.third, postBody = quad.fourth
                    )
                } else {
                    val (encUser, encPass, encHeaders, encBody) = encryptedCreds(item)
                    item.copy(username = encUser, password = encPass, headers = encHeaders, postBody = encBody)
                }
            }
        } while (shouldRetryCredEncryption(attempt, generationAtStart, Crypto.keyGeneration))
        // State TIDAK dimutasi di prepare (issue #2300): snapshot
        // bisa basi (dibuang writePrepared) atau commit-nya gagal —
        // storedCreds/degradedLoad/weakStorage hanya diterapkan di
        // writePrepared sesudah tulis terbukti, agar state in-memory
        // tak pernah mengaku tersimpan padahal disk belum.
        val newStoredCreds = encItems.associate {
            it.id to Quad(it.username, it.password, it.headers, it.postBody)
        }
        return PreparedSave(
            ++persistSeq, DownloadItemCodec.encode(encItems), progressVersion,
            newStoredCreds, items.isNotEmpty() || userCleared,
            generationAtStart, items, userCleared
        )
    }

    @Synchronized
    private fun writePrepared(prepared: PreparedSave, blocking: Boolean) {
        // Snapshot basi (nomor urut lebih kecil dari yang sudah tertulis)
        // tidak boleh menimpa snapshot yang lebih baru.
        if (prepared.seq < writtenPersistSeq) return
        // Snapshot disiapkan sebelum invalidasi kunci (issue
        // #2635): ciphertext-nya kunci lama yang dibuang —
        // encode ulang dari plaintext sumber sebelum menulis,
        // di tempat agar seq/pola apply-lalu-commit utuh.
        if (shouldRepreparePreparedSave(prepared.keyGeneration, Crypto.keyGeneration)) {
            val fresh = preparePersist(prepared.sourceItems, prepared.userCleared)
                ?: return
            prepared.encoded = fresh.encoded
            // progressVersion SENGAJA tak disalin dari fresh
            // (issue #2699): sourceItems tetap snapshot lama,
            // jadi versi progresnya wajib versi saat snapshot
            // itu disiapkan — menyalin versi terkini membuat
            // blob progres yang lebih baru ikut terhapus.
            prepared.newStoredCreds = fresh.newStoredCreds
            prepared.keyGeneration = fresh.keyGeneration
        }
        // androidx edit{} mengembalikan Unit; hasil commit hanya
        // terbaca dari Editor.commit() eksplisit.
        val commitOk = if (blocking) {
            prefs.edit().putString(KEY_ITEMS, prepared.encoded).commit()
        } else {
            prefs.edit().putString(KEY_ITEMS, prepared.encoded).apply()
            true
        }
        if (!shouldApplyPreparedState(blocking, commitOk, stale = false)) {
            Log.w("DownloadRepository", "Queue commit failed; state not applied")
            return
        }
        storedCreds.clear()
        storedCreds.putAll(prepared.newStoredCreds)
        // Keadaan penyimpanan lemah dihitung ulang dari nilai yang
        // BARU tersimpan (issue #1873, kini sesudah tulis terbukti).
        recomputeWeakStorage()
        if (prepared.clearDegraded) degradedLoad = false
        // Snapshot penuh memuat progres saat ia di-encode -> hapus
        // progres ringan hanya bila belum ada progres yang lebih
        // baru mendarat sesudah encode itu. Progres kini di berkas
        // sendiri (issue #1433): penghapusan adalah commit terpisah,
        // tetapi tetap di dalam monitor yang sama dengan saveProgress
        // sehingga tak ada progres baru yang bisa menyelinap di antara
        // cek versi dan penghapusan; putus proses di antara kedua
        // commit hanya menyisakan progres senilai encode snapshot itu
        // sendiri, yang overlay-nya ke snapshot adalah no-op.
        refreshProgressDebtPending()
        if (shouldClearProgressBlob(
                progressVersion, prepared.progressVersion, progressInvalidationPending
            )
        ) {
            if (settleProgressInvalidation(
                    clearBlobs = { clearProgressBlobs(blocking) },
                    clearFlag = { clearProgressInvalidationFlag(blocking) },
                    persistFlag = { persistProgressInvalidationFlag(blocking) }
                )
            ) {
                progressInvalidationPending = false
            } else {
                // Snapshot barusan terbukti tertulis; penghapusan
                // progres yang gagal menjadi utang pending yang
                // dicoba lagi di tulis/load berikut (issue #2547),
                // bukan ditelan senyap.
                progressInvalidationPending = true
                Log.w("DownloadRepository", "Progress clear commit failed; retry pending")
            }
        }
        writtenPersistSeq = prepared.seq
    }

    /** Nilai ulang utang pending terhadap generasi blob kini
     *  (issue #3051): marker yang tertinggal sesudah blob segar
     *  ter-commit (proses mati sebelum marker terhapus, atau
     *  delete gagal) tak bisa dibedakan dari utang sungguhan
     *  tanpa generasi — blob segar ikut terhapus. Utang hanya
     *  berlaku terhadap blob generasi yang sama dengan isi
     *  marker; flag prefs tetap utang sungguhan (ia terhapus
     *  atomik bersama tulis blob segar). Hanya di dalam monitor
     *  kelas ini. */
    private fun refreshProgressDebtPending() {
        if (!progressInvalidationPending) return
        val flag = readProgressInvalidationFlag {
            progressPrefs.getBoolean(KEY_PROGRESS_INVALIDATED, false)
        }
        if (flag) return
        if (!runCatching { progressDebtMarker.exists() }.getOrDefault(false)) {
            return
        }
        val blobRaw = readPrefsString {
            progressPrefs.getString(KEY_PROGRESS, null)
        }.first ?: return
        // Baca berplafon: isi marker sah hanya token generasi
        // pendek; berkas asing raksasa tak boleh dibaca utuh.
        val markerGeneration = runCatching {
            progressDebtMarker.inputStream().use { input ->
                val buf = ByteArray(64)
                val read = input.read(buf)
                if (read <= 0) "" else String(buf, 0, read).trim()
            }
        }.getOrNull() ?: return
        if (!progressDebtAppliesToBlob(
                markerGeneration,
                DownloadItemCodec.progressGenerationOf(blobRaw)
            )
        ) {
            progressInvalidationPending = false
            runCatching { progressDebtMarker.delete() }
        }
    }

    /** Hapus blob progres dari berkas baru DAN salinan legacy di
     *  berkas antrean lama (issue #2593): salinan legacy yang
     *  tertinggal sesudah migrasi yang commit hapusnya gagal
     *  tertutup selama berkas baru ada, tetapi begitu berkas baru
     *  terhapus (invalidate/snapshot) load berikutnya memigrasi
     *  dan meng-overlay nilai basi itu lagi, membangkitkan byte
     *  yang sudah dibatalkan. True hanya bila keduanya terbukti
     *  terhapus (apply non-blocking selalu mendarat di memori
     *  prefs); pemanggil menjadikan kegagalan utang pending.
     *  Hanya dipanggil di dalam monitor kelas ini. */
    private fun clearProgressBlobs(blocking: Boolean): Boolean {
        val newOk = if (blocking) {
            progressPrefs.edit().remove(KEY_PROGRESS).commit()
        } else {
            progressPrefs.edit().remove(KEY_PROGRESS).apply()
            true
        }
        val legacyOk = if (blocking) {
            prefs.edit().remove(KEY_PROGRESS).commit()
        } else {
            prefs.edit().remove(KEY_PROGRESS).apply()
            true
        }
        return progressClearSucceeded(newOk, legacyOk)
    }

    /** Bersihkan penanda utang persisten (issue #2894) sesudah blob
     *  terbukti terhapus. True hanya bila commit terbukti; gagal =
     *  utang tetap pending dan load berikutnya mencoba lagi (blob
     *  sudah absen, jadi percobaan ulang itu murah). Hanya di dalam
     *  monitor kelas ini. */
    private fun clearProgressInvalidationFlag(blocking: Boolean): Boolean {
        val prefsOk = if (blocking) {
            progressPrefs.edit().remove(KEY_PROGRESS_INVALIDATED).commit()
        } else {
            // Sejalan penghapusan blob non-blocking: apply yang
            // hilang karena proses mati menyisakan penanda, dan
            // load berikutnya mencoba lagi — tak pernah membangkitkan
            // blob, hanya menunda pembersihan penanda.
            progressPrefs.edit().remove(KEY_PROGRESS_INVALIDATED).apply()
            true
        }
        // Marker utang wajib ikut hilang (issue #3006):
        // marker tersisa membuat load berikutnya menilai
        // utang masih pending dan mencoba lagi, fail-closed.
        runCatching { progressDebtMarker.delete() }
        val markerGone = !runCatching { progressDebtMarker.exists() }
            .getOrDefault(true)
        return prefsOk && markerGone
    }

    /** Catat (ulang) penanda utang persisten (issue #2939): dipanggil
     *  settleProgressInvalidation hanya bila penghapusan blob gagal,
     *  termasuk varian pencatatan awal invalidateProgress yang gagal
     *  dan jalur writePrepared yang belum punya penanda sama sekali.
     *  Hanya di dalam monitor kelas ini. */
    private fun persistProgressInvalidationFlag(blocking: Boolean): Boolean {
        // Marker berkas kosong dicatat lebih dulu (issue
        // #3006): ia bertahan pada kegagalan commit prefs
        // ganda (disk penuh) yang dulu menghilangkan utang
        // saat proses mati.
        // Isi marker = generasi blob yang dituduh utang ini
        // (issue #3051); blob warisan tanpa generasi ditulis
        // kosong dan tetap dinilai utang berlaku. Menulis isi
        // sekaligus membuat berkasnya.
        val blobGeneration = DownloadItemCodec.progressGenerationOf(
            readPrefsString { progressPrefs.getString(KEY_PROGRESS, null) }.first
        )
        val markerOk = runCatching {
            progressDebtMarker.writeText(blobGeneration ?: "")
            true
        }.getOrDefault(false)
        val prefsOk = if (blocking) {
            progressPrefs.edit().putBoolean(KEY_PROGRESS_INVALIDATED, true).commit()
        } else {
            progressPrefs.edit().putBoolean(KEY_PROGRESS_INVALIDATED, true).apply()
            true
        }
        return prefsOk || markerOk
    }

    /** Quad cabang restore (issue #2635): field gagal decrypt
     *  mempertahankan blob tersimpan, field sehat dienkripsi
     *  ulang utuh sampai generasi kunci stabil selama percobaan
     *  — sama seperti encryptedCreds, bukan per-field tanpa cek. */
    private fun restoredCreds(item: DownloadItem, stored: Quad): Quad {
        var attempt = 0
        var generationAtStart: Long
        var quad: Quad
        do {
            attempt++
            generationAtStart = Crypto.keyGeneration
            quad = Quad(
                restoredField(item.username, stored.first, DownloadItemCodec.MAX_ADD_AUTH_CHARS),
                restoredField(item.password, stored.second, DownloadItemCodec.MAX_ADD_AUTH_CHARS),
                restoredField(item.headers, stored.third, DownloadItemCodec.MAX_ADD_HEADERS_CHARS),
                restoredField(item.postBody, stored.fourth, DownloadItemCodec.MAX_ADD_POST_BODY_CHARS)
            )
        } while (shouldRetryCredEncryption(attempt, generationAtStart, Crypto.keyGeneration))
        return quad
    }

    /** Satu field cabang restore (issue #2768): blob v1: gagal
     *  decrypt dipertahankan verbatim, tetapi plaintext warisan
     *  di atas plafon decode dienkripsi ulang dari plaintext-nya
     *  — dulu ditulis verbatim tiap persist sehingga plaintext
     *  dan peringatan penyimpanan lemah menetap selamanya.
     *  Enkripsi yang jatuh ke fallback plain: tetap lemah dan
     *  dicoba lagi save berikut, sama seperti jalur normal. */
    private fun restoredField(current: String, stored: String, cap: Int): String =
        when (restoredFieldAction(current, stored, cap)) {
            RestoredFieldAction.KEEP_STORED -> stored
            RestoredFieldAction.REENCRYPT_STORED -> Crypto.encrypt(Crypto.decrypt(stored))
            RestoredFieldAction.ENCRYPT_CURRENT -> Crypto.encrypt(current)
        }

    private fun encryptedCreds(item: DownloadItem): Quad {
        // headers/postBody bisa memuat token Authorization dan secret POST,
        // jadi ikut dienkripsi. Kunci cache adalah hash SHA-256 agar plaintext
        // kredensial tidak tertahan lama di memori sebagai kunci HashMap.
        val cacheKey = cacheKeyOf(item.username, item.password, item.headers, item.postBody)
        // Kunci Keystore terinvalidasi sesudah cache terisi (issue
        // #2301): ciphertext lama tak akan pernah bisa didekripsi
        // lagi — buang seluruh cache sebelum menilai, bukan
        // menyajikannya selamanya untuk kredensial yang sama.
        // Generasi dinilai ULANG sesudah lookup (issue #2595):
        // invalidasi dari thread lain (jalur encrypt cookie di
        // engine berjalan di luar monitor repository) yang
        // mendarat di antara cek dan return membuat cache-hit
        // kunci lama yatim tetap dikembalikan dan tersimpan
        // permanen, padahal plaintext-nya masih di memori untuk
        // dienkripsi ulang. Berplafon seperti loop enkripsi di
        // bawah; tak stabil di plafon = jatuh ke enkripsi ulang.
        var lookupAttempt = 0
        while (lookupAttempt < 4) {
            lookupAttempt++
            val generationAtLookup = Crypto.keyGeneration
            if (shouldClearCredCache(credCacheKeyGeneration, generationAtLookup)) {
                synchronized(credCache) { credCache.clear() }
                credCacheKeyGeneration = generationAtLookup
            }
            val cached = credCache[cacheKey] ?: break
            if (shouldReturnCachedCreds(generationAtLookup, Crypto.keyGeneration)) {
                return cached
            }
            synchronized(credCache) { credCache.clear() }
            credCacheKeyGeneration = Crypto.keyGeneration
        }
        // Invalidasi di tengah Quad: field awal bisa terenkripsi
        // kunci lama — enkripsi ulang utuh sampai generasi stabil
        // selama percobaan (issue #2545; dulu hanya sekali, jadi
        // invalidasi kedua di tengah ulangan menghasilkan pair basi
        // yang tetap dikembalikan dan di-cache). Plafon percobaan
        // mencegah loop tak berujung; pair tak stabil di plafon
        // tidak di-cache (lihat di bawah).
        var attempt = 0
        var generationAtStart: Long
        var pair: Quad
        do {
            attempt++
            generationAtStart = Crypto.keyGeneration
            pair = Quad(
                Crypto.encrypt(item.username),
                Crypto.encrypt(item.password),
                Crypto.encrypt(item.headers),
                Crypto.encrypt(item.postBody)
            )
            if (shouldClearCredCache(generationAtStart, Crypto.keyGeneration)) {
                synchronized(credCache) { credCache.clear() }
                credCacheKeyGeneration = Crypto.keyGeneration
            }
        } while (shouldRetryCredEncryption(attempt, generationAtStart, Crypto.keyGeneration))
        val generationUnstable = shouldClearCredCache(generationAtStart, Crypto.keyGeneration)
        // Hasil fallback plaintext TIDAK ikut ter-cache, issue #353:
        // satu glitch Keystore sesaat tidak boleh membuat Quad plain:
        // dipakai ulang seluruh sesi proses; tanpa cache, save
        // berikutnya mencoba enkripsi lagi dan pulih sendiri begitu
        // Keystore sehat.
        val hasPlainFallback = listOf(pair.first, pair.second, pair.third, pair.fourth)
            .any { it.startsWith(Crypto.PLAIN_PREFIX) }
        if (hasPlainFallback || generationUnstable) return pair
        // Cache dibatasi: sesi panjang dengan banyak kredensial unik tidak
        // boleh menumpuk (entries lama yang tidak terpakai dibuang).
        // synchronized(credCache): eviction (size + iterator + remove) harus atomic
        // supaya tidak ada dua thread yang sama-sama evict secara bersamaan.
        synchronized(credCache) {
            if (credCache.size > MAX_CRED_CACHE) {
                val half = credCache.size / 2
                var removed = 0
                val iter = credCache.keys.iterator()
                while (iter.hasNext() && removed < half) { iter.next(); iter.remove(); removed++ }
            }
            credCache[cacheKey] = pair
        }
        return pair
    }

    private fun cacheKeyOf(vararg parts: String): String {
        // Tanpa Formatter per byte + tanpa list/array antara: hash string langsung.
        return com.tasirin.httpdownloadmanager.util.Hex.encode(
            com.tasirin.httpdownloadmanager.util.sha256Strings(*parts)
        )
    }

    // Nilai terenkripsi empat field sensitif; dipakai sebagai value cache.
    internal data class Quad(val first: String, val second: String, val third: String, val fourth: String)


    companion object {
        private const val KEY_ITEMS = "items"
        private const val KEY_PROGRESS = "progress"
        private const val KEY_PROGRESS_INVALIDATED = "progress_invalidated"
        private const val MAX_CRED_CACHE = 128
    }
}

/** Pulihkan nilai tersimpan hanya bila ia payload terenkripsi v1: yang
 *  GAGAL di-decrypt (issue #1676): enkripsi tak pernah menghasilkan
 *  "v1:" dari plaintext kosong (`Crypto.encrypt("")` mengembalikan
 *  ""), jadi polos kosong + simpanan v1: hanya bisa berarti kegagalan
 *  decrypt (keystore invalid / blob korup) — simpanan wajib
 *  dipertahankan agar save tak menimpanya permanen dengan "".
 *  Sebaliknya nilai plaintext/legacy lolos decrypt apa adanya, jadi
 *  polos kosong + simpanan plaintext HANYA bisa berarti pengosongan
 *  eksplisit (atau memang kosong): menghormatinya, jangan
 *  membangkitkan kredensial lama. Dulu predikatnya "simpanan tak
 *  kosong" — pengosongan field auth oleh fitur edit di masa depan
 *  akan diam-diam dibatalkan (password lama tetap tersimpan dan
 *  tetap dikirim saat resume).
 *  Residu yang disadari: untuk simpanan v1:, "decrypt gagal" dan
 *  "pengguna mengosongkan" tetap tak terbedakan di titik ini — hari
 *  ini tak ada jalur edit kredensial, jadi hanya gagal-decrypt yang
 *  mungkin. Fitur edit kredensial di masa depan WAJIB memakai jalur
 *  eksplisit di repository (mis. membuang entri storedCreds item itu)
 *  untuk pengosongan, bukan sekadar mengosongkan field in-memory. */
internal fun shouldRestoreStored(
    currentPlain: String,
    storedEnc: String?,
    plainCap: Int = Int.MAX_VALUE
): Boolean =
    currentPlain.isEmpty() && !storedEnc.isNullOrEmpty() &&
        (Crypto.isEncrypted(storedEnc) ||
            // Auth warisan di atas plafon decode (issue #2708):
            // field kosong karena dibuang decode, bukan karena
            // dikosongkan pengguna — panjang melewati plafon
            // membedakannya dari pengosongan eksplisit.
            !DownloadItemCodec.storedFieldWithinCap(storedEnc, plainCap))

internal enum class RestoredFieldAction { KEEP_STORED, REENCRYPT_STORED, ENCRYPT_CURRENT }

/** Keputusan murni satu field restore (issue #2768): hanya
 *  payload v1: yang dipertahankan verbatim (gagal decrypt);
 *  plaintext/legacy di atas plafon decode wajib dienkripsi
 *  ulang agar tak menetap plaintext; sisanya enkripsi nilai
 *  kini (termasuk pengosongan eksplisit). Ekspektasi
 *  dibuktikan port Python 1:1 (audit-dm-20261225-5/port-2768.py). */
internal fun restoredFieldAction(
    currentPlain: String,
    storedEnc: String?,
    plainCap: Int
): RestoredFieldAction = when {
    currentPlain.isEmpty() && !storedEnc.isNullOrEmpty() &&
        Crypto.isEncrypted(storedEnc) -> RestoredFieldAction.KEEP_STORED
    currentPlain.isEmpty() && !storedEnc.isNullOrEmpty() &&
        !DownloadItemCodec.storedFieldWithinCap(storedEnc, plainCap) ->
        RestoredFieldAction.REENCRYPT_STORED
    else -> RestoredFieldAction.ENCRYPT_CURRENT
}

/** True bila salah satu dari empat field kredensial tersimpan lemah
 *  (plaintext eksplisit `plain:` atau legacy tanpa prefix). Murni agar
 *  bisa diuji (issue #1873). */
internal fun isWeakCredentialQuad(quad: DownloadRepository.Quad): Boolean =
    Crypto.isWeakStorage(quad.first) || Crypto.isWeakStorage(quad.second) ||
        Crypto.isWeakStorage(quad.third) || Crypto.isWeakStorage(quad.fourth)

/** Tulis apa pun diblokir bila load terakhir terdegradasi (blob korup),
 *  kecuali penghapusan eksplisit pengguna (issue #1610). Murni agar bisa
 *  diuji. */
internal fun shouldBlockDegradedSave(degraded: Boolean, userCleared: Boolean): Boolean =
    degraded && !userCleared

/** Load terdegradasi bila ada entri yang hilang (issue #1701): kehilangan
 *  SEBAGIAN (satu entri korup di tengah daftar sehat) maupun TOTAL, atau
 *  blob sama sekali tak ter-parse (`arrLength` null). Antrean kosong
 *  sungguhan (array kosong) BUKAN degradasi. Murni agar bisa diuji —
 *  `load()` butuh Context sehingga rantai keputusan ini tak bisa diuji
 *  unit tanpa Robolectric (yang tidak dipakai repo ini). */
internal fun isDegradedLoad(dropped: Int, decodedCount: Int, arrLength: Int?): Boolean =
    dropped > 0 || (decodedCount == 0 && arrLength != 0)

/** Sumber progres saat load (issue #1433): berkas progres baru selalu
 *  menang; warisan di berkas antrean lama hanya dipakai (dan dimigrasi)
 *  bila berkas baru belum punya progres. Murni agar bisa diuji; nilai
 *  harapan dibuktikan port Python 1:1 (audit-dm-r14/port-1433.py). */
internal enum class ProgressSource { NEW_FILE, LEGACY_MIGRATE, NONE }

internal fun progressSource(newHas: Boolean, legacyHas: Boolean): ProgressSource = when {
    newHas -> ProgressSource.NEW_FILE
    legacyHas -> ProgressSource.LEGACY_MIGRATE
    else -> ProgressSource.NONE
}

/** Tulis progres masih segar (issue #1857): epoch yang dibawa job
 *  progres harus sama dengan epoch repository saat ini. Job yang
 *  dijadwalkan sebelum clearResumeState membawa epoch lama — daftar
 *  item yang dibacanya (byte/total lama) sudah tidak berlaku, jadi
 *  tulisnya dibuang walau coroutine-nya baru jalan sesudah pembatalan.
 *  Murni agar bisa diuji. */
internal fun isProgressWriteFresh(writeEpoch: Long, currentEpoch: Long): Boolean =
    writeEpoch == currentEpoch

/** State snapshot hanya diterapkan bila tulisnya terbukti (issue
 *  #2300): commit blocking yang gagal dan snapshot basi tak boleh
 *  memutasi storedCreds/degradedLoad; apply non-blocking selalu
 *  mendarat di memori prefs. Murni. */
internal fun shouldApplyPreparedState(
    blocking: Boolean,
    commitOk: Boolean,
    stale: Boolean
): Boolean = !stale && (commitOk || !blocking)

/** Cache kredensial wajib dibuang bila generasi kunci Keystore
 *  berubah (issue #2301). Murni. */
internal fun shouldClearCredCache(seenGeneration: Long, currentGeneration: Long): Boolean =
    seenGeneration != currentGeneration

/** Quad kredensial wajib dienkripsi ulang bila generasi kunci berubah
 *  di tengah percobaan, sampai plafon percobaan (issue #2545). Murni;
 *  ekspektasi dibuktikan port Python 1:1. */
internal fun shouldRetryCredEncryption(
    attempt: Int,
    generationAtStart: Long,
    currentGeneration: Long
): Boolean = generationAtStart != currentGeneration && attempt < 4

/** Versi progres sesudah saveProgress (issue #2547): hanya commit
 *  yang terbukti menaikkan versi. Murni; ekspektasi dibuktikan port
 *  Python 1:1. */
internal fun progressVersionAfterSave(version: Long, commitOk: Boolean): Long =
    if (commitOk) version + 1 else version

/** Blob progres wajib dihapus sesudah snapshot penuh tertulis bila
 *  tak ada progres lebih baru sesudah encode, ATAU ada utang
 *  penghapusan invalidate yang commit-nya gagal (issue #2547) —
 *  blob pending selalu pra-pembatalan karena saveProgress segar
 *  yang berhasil melunasi flag-nya. Murni. */
internal fun shouldClearProgressBlob(
    progressVersion: Long,
    preparedProgressVersion: Long,
    invalidationPending: Boolean
): Boolean = progressVersion == preparedProgressVersion || invalidationPending

/** Overlay blob progres saat load dilewati selama penghapusan
 *  invalidate masih pending (issue #2547). Murni. */
internal fun shouldOverlayStoredProgress(invalidationPending: Boolean): Boolean =
    !invalidationPending

/** Utang penghapusan progres lunas hanya bila blob terhapus DAN
 *  penanda persistennya ikut terhapus (issue #2894): penanda yang
 *  tersisa membuat load berikutnya melewati overlay dan mencoba
 *  lagi, blob yang tersisa tak boleh ter-overlay. Murni;
 *  ekspektasi dibuktikan port Python 1:1. */
internal fun progressInvalidationSettled(
    clearOk: Boolean,
    flagCleared: Boolean
): Boolean = clearOk && flagCleared

/** Urutan pelunasan utang progres (issue #2939): penanda persisten
 *  hanya boleh dihapus SESUDAH penghapusan blob terbukti berhasil.
 *  Bentuk lama menilai kedua commit sebagai argumen sejajar, jadi
 *  commit penghapusan penanda tetap jalan walau blob gagal terhapus
 *  dan kematian proses membangkitkan byte yang dibatalkan. Bila
 *  blob gagal, penanda justru dicatat (ulang) agar utang bertahan
 *  lintas proses. Murni; urutan dibuktikan port Python 1:1. */
/** Baca flag utang progres tahan tipe korup (issue #3006,
 *  murni): nilai tersimpan bertipe salah (restore/edit
 *  tangan) dinilai pending, bukan false -- overlay blob
 *  basi tak boleh berjalan seolah tak ada utang. */
internal fun readProgressInvalidationFlag(
    read: () -> Boolean
): Boolean = try {
    read()
} catch (e: ClassCastException) {
    true
}

/** Utang invalidasi progres pending bila flag prefs ATAU
 *  marker berkasnya ada (issue #3006, murni). */
internal fun progressDebtPending(
    flag: Boolean,
    markerExists: Boolean
): Boolean = flag || markerExists

/** Utang marker berlaku terhadap blob ini (issue #3051)? Hanya
 *  blob generasi yang sama dengan isi marker yang dituduh; blob
 *  bergenerasi lain (atau marker warisan kosong melawan blob
 *  bergenerasi) adalah blob segar sesudah utang. Blob warisan
 *  tanpa generasi tetap dituduh (fail-closed). Murni; ekspektasi
 *  dibuktikan port Python 1:1
 *  (audit-dm-20261227-2/port-download-maraton10.py). */
internal fun progressDebtAppliesToBlob(
    markerGeneration: String?,
    blobGeneration: String?
): Boolean = when {
    blobGeneration == null -> true
    markerGeneration.isNullOrEmpty() -> false
    else -> markerGeneration == blobGeneration
}

internal fun settleProgressInvalidation(
    clearBlobs: () -> Boolean,
    clearFlag: () -> Boolean,
    persistFlag: () -> Boolean
): Boolean {
    if (!clearBlobs()) {
        persistFlag()
        return false
    }
    return clearFlag()
}

/** Baca String prefs tahan tipe salah (issue #2592):
 *  SharedPreferences.getString melempar ClassCastException bila
 *  nilai tersimpan bukan String. Hasil (nilai, tipeKorup) —
 *  nilai absen (null, false) beda dari tipe salah (null, true):
 *  yang pertama antrean kosong sah, yang kedua blob korup yang
 *  wajib memblokir save. Murni; ekspektasi dibuktikan port
 *  Python 1:1. */
internal fun readPrefsString(read: () -> String?): Pair<String?, Boolean> =
    try {
        read() to false
    } catch (e: ClassCastException) {
        null to true
    }

/** Penghapusan progres lunas hanya bila berkas baru DAN salinan
 *  legacy sama-sama terhapus (issue #2593); satu gagal = pending,
 *  overlay load dilewati dan penghapusan dicoba lagi. Murni;
 *  ekspektasi dibuktikan port Python 1:1. */
internal fun progressClearSucceeded(newOk: Boolean, legacyOk: Boolean): Boolean =
    newOk && legacyOk

/** Cache-hit kredensial hanya boleh dikembalikan bila generasi
 *  kunci tak berubah selama lookup (issue #2595); berubah =
 *  ciphertext kunci lama yatim, wajib buang cache dan enkripsi
 *  ulang dari plaintext yang masih di memori. Murni;
 *  ekspektasi dibuktikan port Python 1:1. */
internal fun shouldReturnCachedCreds(
    generationAtLookup: Long,
    currentGeneration: Long
): Boolean = generationAtLookup == currentGeneration

/** Snapshot PreparedSave wajib di-encode ulang bila generasi
 *  kunci berubah sesudah prepare (issue #2635): ciphertext
 *  snapshot itu terikat kunci lama yang sudah dibuang.
 *  Murni; ekspektasi dibuktikan port Python 1:1. */
internal fun shouldRepreparePreparedSave(
    preparedGeneration: Long,
    currentGeneration: Long
): Boolean = preparedGeneration != currentGeneration

/** Peta kredensial tersimpan dari item hasil decode (issue
 *  #2644): field item di titik ini masih nilai tersimpan
 *  (belum di-decrypt), sudah lolos validitas entri, dedupe
 *  id, plafon hasil, dan plafon panjang decode. Murni;
 *  ekspektasi dibuktikan port Python 1:1. */
internal fun storedCredsOf(
    decodedItems: List<DownloadItem>,
    authOverflow: Map<String, Pair<String, String>> = emptyMap()
): Map<String, DownloadRepository.Quad> = decodedItems.associate {
    val over = authOverflow[it.id]
    it.id to DownloadRepository.Quad(
        over?.first?.ifEmpty { it.username } ?: it.username,
        over?.second?.ifEmpty { it.password } ?: it.password,
        it.headers, it.postBody
    )
}
