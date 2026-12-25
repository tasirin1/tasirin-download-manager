package com.tasirin.httpdownloadmanager.download

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.Build
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.util.TreeMap
import java.util.concurrent.CancellationException

/** Remux video MP4 (video-only) + audio MP4/M4A (AAC, keduanya dari
 *  adaptiveFormats) menjadi satu file MP4 memakai MediaExtractor +
 *  MediaMuxer bawaan Android (tanpa ffmpeg, APK tetap kecil). Kedua
 *  track memakai PTS asli file masing-masing (dinormalisasi ke basis bersama;
 *  B-frame diteruskan apa adanya di API 25+). */
object AdaptiveMp4Muxer {

    /** Remux video MP4 (video-only) + audio MP4/M4A (AAC, keduanya dari
     *  adaptiveFormats YouTube) menjadi satu MP4. Kedua track memakai PTS
     *  asli file masing-masing (dinormalisasi ke basis bersama;
     *  B-frame diteruskan apa adanya di API 25+).
     *
     *  [onProgress] dipanggil berkala dari loop penyalinan track dengan
     *  (byte sampel tersalin, total gabungan kedua berkas sumber) agar
     *  fase gabung punya progres sendiri (diagnosis bug-99 A1: tanpa ini
     *  tampilan membeku di persen akhir unduhan selama remux berjalan).
     *  [isCancelled] diperiksa berkala di loop yang sama; true melempar
     *  CancellationException dan keluaran parsial dibuang di sini.
     *
     *  Kegagalan TIDAK lagi ditelan menjadi boolean bisu (diagnosis
     *  bug-99 A2): semua penyebab dilempar sebagai IOException yang
     *  memuat mime kedua track + pesan penyebab, agar pemanggil bisa
     *  mencatatnya ke log dan menampilkannya ke pengguna. */
    fun remuxMp4s(
        videoMp4: File,
        audioMp4: File,
        outMp4: File,
        onProgress: (copiedBytes: Long, totalBytes: Long) -> Unit = { _, _ -> },
        isCancelled: () -> Boolean = { false }
    ) {
        var muxer: MediaMuxer? = null
        var videoExt: MediaExtractor? = null
        var audioExt: MediaExtractor? = null
        var videoMime: String? = null
        var audioMime: String? = null
        try {
            if (outMp4.exists() && !outMp4.delete()) {
                throw IOException("remuxMp4s: cannot clear previous output ${outMp4.name}")
            }
            muxer = MediaMuxer(outMp4.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)

            // --- Track video (MP4 video-only) via MediaExtractor ---
            val openedVideo = openTrack(videoMp4, true)
                ?: throw IOException("remuxMp4s: no video track in ${videoMp4.name}")
            videoExt = openedVideo.first
            videoMime = openedVideo.second.getString(MediaFormat.KEY_MIME)
            val videoTrack = muxer.addTrack(openedVideo.second)

            // --- Track audio (AAC dalam MP4/M4A) via MediaExtractor ---
            val openedAudio = openTrack(audioMp4, false)
                ?: throw IOException("remuxMp4s: no audio track in ${audioMp4.name}")
            audioExt = openedAudio.first
            audioMime = openedAudio.second.getString(MediaFormat.KEY_MIME)
            val audioTrack = muxer.addTrack(openedAudio.second)

            muxer.start()
            // Basis PTS bersama (issue #2457): normalisasi per-track
            // yang memaksa PTS pertama tiap track ke 0 membuang offset
            // awal A/V sumber (edit list/ctts) dan menggeser sinkronisasi
            // sebesar offset itu untuk seluruh durasi. Basisnya PTS
            // pertama terkecil kedua track — track yang mulai lebih
            // lambat mempertahankan jeda awalnya. sampleTime extractor
            // yang baru dibuka menunjuk sampel pertamanya.
            val ptsBase = muxPtsBase(videoExt.sampleTime, audioExt.sampleTime)
            // Kedua track wajib menghasilkan sampel (issue #1217).
            val totalSourceBytes = videoMp4.length() + audioMp4.length()
            val videoResult = writeTrackPts(
                videoExt, muxer, videoTrack, 0L, totalSourceBytes, onProgress, isCancelled,
                durationUsOf(openedVideo.second), ptsBase
            )
            if (videoResult.first <= 0) {
                throw IOException("remuxMp4s: no video samples in source")
            }
            val audioResult = writeTrackPts(
                audioExt, muxer, audioTrack, videoResult.second, totalSourceBytes, onProgress, isCancelled,
                durationUsOf(openedAudio.second), ptsBase
            )
            if (audioResult.first <= 0) {
                throw IOException("remuxMp4s: no audio samples in source")
            }
            onProgress(totalSourceBytes, totalSourceBytes)
            muxer.stop()
        } catch (e: CancellationException) {
            // Batal adalah vonis pemanggil, bukan kegagalan remux:
            // keluaran parsial dibuang di sini, status batal diteruskan
            // apa adanya agar rantai coroutine membedakannya dari gagal.
            runCatching { outMp4.delete() }
            throw e
        } catch (t: Throwable) {
            runCatching { outMp4.delete() }
            throw IOException(
                "remuxMp4s (video=${videoMime ?: "?"}, audio=${audioMime ?: "?"})" +
                    ": ${t.message ?: t.javaClass.simpleName}"
            )
        } finally {
            releaseAll(muxer, videoExt, audioExt)
        }
    }

    /** Batas frame tunggal saat buffer tumbuh: klaim ukuran bohong di atas
     *  ini digagalkan aman (outer catch menghapus partial), bukan OOM. */
    private const val MAX_MUX_FRAME_BYTES = 64 shl 20

    /** Lepas muxer/extractor tanpa lempar — dipakai di blok finally. */
    private fun releaseAll(muxer: MediaMuxer?, vararg exts: MediaExtractor?) {
        exts.forEach { runCatching { it?.release() } }
        runCatching { muxer?.release() }
    }

    /** Buka extractor + pilih track pertama yang cocok (video/audio) + select.
     *  Extractor gagal dibuka dilepas di sini; yang sukses dilepas pemanggil
     *  via releaseAll di finally. */
    private fun openTrack(file: File, video: Boolean): Pair<MediaExtractor, MediaFormat>? {
        val ext = MediaExtractor()
        return try {
            ext.setDataSource(file.absolutePath)
            val index = (if (video) selectVideoTrack(ext) else selectAudioTrack(ext))
                ?: run { runCatching { ext.release() }; return null }
            ext.selectTrack(index)
            Pair(ext, ext.getTrackFormat(index))
        } catch (t: Throwable) {
            runCatching { ext.release() }
            null
        }
    }

    private fun selectVideoTrack(ext: MediaExtractor): Int? {
        for (i in 0 until ext.trackCount) {
            val mime = ext.getTrackFormat(i).getString(MediaFormat.KEY_MIME) ?: continue
            if (mime.startsWith("video/")) return i
        }
        return null
    }

    private fun selectAudioTrack(ext: MediaExtractor): Int? {
        for (i in 0 until ext.trackCount) {
            val mime = ext.getTrackFormat(i).getString(MediaFormat.KEY_MIME) ?: continue
            if (mime.startsWith("audio/")) return i
        }
        return null
    }

    /** Normalisasi PTS track (MP4/M4A) ke basis bersama (issue #2668),
     *  lalu tulis semua sampel ke muxer. Mengembalikan (jumlah sampel,
     *  byte sampel tertulis). [baseBytes] = byte track sebelumnya yang
     *  sudah tersalin, agar [onProgress] selalu menerima angka kumulatif
     *  gabungan. Cek batal + laporan progres berjalan berkala (tiap
     *  PROGRESS_STEP_SAMPLES sampel), bukan per sampel: di perangkat
     *  lambat loop ini menulis ratusan ribu sampel.
     *
     *  [declaredDurationUs] = durasi yang dinyatakan header kontainer
     *  (KEY_DURATION, 0 bila tak dinyatakan). Sesudah loop, durasi
     *  tersalin dibandingkan ke sana (issue #1606): total unduhan yang
     *  tak diketahui (chunked tanpa Content-Length) membuat cek panjang
     *  byte tak bisa berjalan, tetapi kontainer MP4/M4A sendiri tahu
     *  berapa lama isinya — sisi yang terpotong bersih di tengah jalan
     *  (EOF tanpa exception) menghasilkan sampel jauh lebih pendek dari
     *  yang dinyatakan dan kini digagalkan, bukan di-remux jadi video
     *  pendek yang terbit COMPLETED. */
    private fun writeTrackPts(
        ext: MediaExtractor,
        muxer: MediaMuxer,
        track: Int,
        baseBytes: Long,
        totalBytes: Long,
        onProgress: (copiedBytes: Long, totalBytes: Long) -> Unit,
        isCancelled: () -> Boolean,
        declaredDurationUs: Long = 0L,
        ptsBase: Long = 0L
    ): Pair<Int, Long> {
        var buffer = ByteBuffer.allocate(1 shl 20)
        val info = MediaCodec.BufferInfo()
        var written = 0
        var trackBytes = 0L
        val ptsWriter = MuxPtsWriter()
        // MediaMuxer mendukung muxing B-frame MP4 sejak API 25
        // (Android Nougat MR1): PTS presentasi urutan-decode yang
        // tak monoton diteruskan apa adanya agar muxer menulis
        // offset komposisi yang benar. Di API 23-24 B-frame tak
        // didukung, jadi PTS dijepit naik NON-kumulatif.
        val bFramesSupported = Build.VERSION.SDK_INT >= 25
        // PTS mentah pertama + terbesar track ini sendiri (issue
        // #2498): cek kelengkapan durasi harus sebanding dengan
        // KEY_DURATION track, bukan PTS ternormalisasi basis bersama
        // yang memuat offset awal antar-track.
        var firstRawPts: Long? = null
        var maxRawPts: Long? = null
        // Lompatan sampel korup (issue #1626): dihitung pencatat di bawah,
        // bukan diam-diam — lihat CorruptSkipTracker.
        val skips = CorruptSkipTracker()
        while (true) {
            buffer.clear()
            var size = ext.readSampleData(buffer, 0)
            if (size < 0) {
                // Sampel korup di tengah aliran, bukan selalu EOS
                // (doktrin #320, issue #1188): advance() false = EOS
                // sungguhan; true = sampel ini terlewati dan track
                // berlanjut. Tanpa pembedaan ini satu sampel rusak
                // memotong sisa track diam-diam sementara remux tetap
                // dilaporkan sukses.
                if (!ext.advance()) break
                skips.onSkipped()
                continue
            }
            // Sampel lebih besar dari buffer tetap 1 MiB (keyframe besar):
            // baca ulang dengan buffer lebih besar TANPA advance (sampel
            // sama), pola yang sama seperti jalur video di berkas ini.
            // Tanpa jalur ini remux gagal total / track terpotong diam-diam.
            if (size > buffer.capacity()) {
                if (size > MAX_MUX_FRAME_BYTES) {
                    throw IOException("oversized sample $size bytes in writeTrackPts")
                }
                buffer = ByteBuffer.allocate(size)
                size = ext.readSampleData(buffer, 0)
                if (size < 0) {
                    // Sama seperti cabang korup utama di atas.
                    if (!ext.advance()) break
                    skips.onSkipped()
                    continue
                }
            }
            buffer.position(0)
            buffer.limit(size)
            val pts = ext.sampleTime
            if (firstRawPts == null) firstRawPts = pts
            if (maxRawPts == null || pts > maxRawPts!!) maxRawPts = pts
            // Basis bersama kedua track (issue #2457), bukan PTS
            // pertama track ini: offset awal antar-track dipertahankan.
            // TANPA drift kumulatif (issue #2668): penegak lama
            // menambah drift permanen sebesar kemunduran PTS tiap
            // grup B-frame, sehingga video bergeser makin jauh dari
            // audio sepanjang durasi. Kini API 25+ meneruskan PTS
            // asli ke muxer pendukung B-frame; API 23-24 menjepit
            // sampel yang mundur ke lastPts+1 saja — sampel jangkar
            // berikutnya kembali ke PTS aslinya, kesalahan terbatas
            // sedalam reorder, tak tumbuh.
            val normalized = ptsWriter.next(pts, ptsBase, bFramesSupported)
            val flags = if (ext.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0) {
                MediaCodec.BUFFER_FLAG_KEY_FRAME
            } else {
                0
            }
            info.set(0, size, normalized, flags)
            muxer.writeSampleData(track, buffer, info)
            written++
            skips.onSampleWritten()
            trackBytes += size
            if (written % PROGRESS_STEP_SAMPLES == 0) {
                // Batal di tengah remux (diagnosis bug-99 B4): tanpa cek
                // ini muxer menulis sampai berkas tuntas walau item sudah
                // dibatalkan/dihapus, membakar CPU/disk di perangkat.
                if (isCancelled()) throw CancellationException("remux cancelled")
                onProgress(baseBytes + trackBytes, totalBytes)
            }
            if (!ext.advance()) break
        }
        // Kelengkapan durasi (issue #1606): lihat KDoc fungsi. Yang
        // dibandingkan durasi isi track ini sendiri (PTS mentah
        // terbesar - pertama, issue #2498), bukan lastPts
        // ternormalisasi basis bersama: offset awal track yang mulai
        // lebih lambat tak boleh menutupi pemotongan ekor.
        val copiedUs = trackCopiedDurationUs(firstRawPts, maxRawPts)
        if (!isTrackComplete(copiedUs, declaredDurationUs)) {
            throw IOException(
                "track truncated: wrote ${copiedUs}us of declared ${declaredDurationUs}us"
            )
        }
        // Lompatan di tengah aliran (issue #1626): cek durasi di atas
        // TIDAK menangkap korupsi tengah — sampel terakhir tetap dekat
        // durasi yang dinyatakan walau tengahnya berlubang, jadi video
        // patah-patah / audio bisu-sebagian lolos jadi COMPLETED. Satu
        // lompatan tengah saja sudah berarti keluaran rusak: gagalkan
        // remux (sisi unduhan dipertahankan #1434 untuk retry), bukan
        // menerbitkan video berlubang diam-diam. Lompatan yang langsung
        // diikuti EOS (sampah ekor) TIDAK dihitung di sini — ekor yang
        // terpotong ditangkap cek durasi di atas, dan berkas tanpa
        // durasi yang dinyatakan tetap memakai perilaku lama.
        if (skips.midStreamSkips > 0) {
            throw IOException(
                "track has ${skips.midStreamSkips} corrupt samples skipped mid-stream " +
                    "(wrote $written samples)"
            )
        }
        onProgress(baseBytes + trackBytes, totalBytes)
        return written to trackBytes
    }

    /** Durasi track yang dinyatakan kontainer (µs), 0 bila tak dinyatakan —
     *  tanpa nilai ini cek kelengkapan #1606 dilewati (perilaku lama). */
    private fun durationUsOf(format: MediaFormat): Long =
        if (format.containsKey(MediaFormat.KEY_DURATION)) {
            runCatching { format.getLong(MediaFormat.KEY_DURATION) }.getOrDefault(0L)
        } else {
            0L
        }

    /** Jeda sampel antara cek batal + laporan progres di loop remux. */
    private const val PROGRESS_STEP_SAMPLES = 64
}

/** True bila durasi track yang tersalin cukup lengkap dibanding durasi yang
 *  dinyatakan kontainer (issue #1606): tanpa durasi yang dinyatakan tak ada
 *  yang diperiksa (true); bila tidak, sampel terakhir boleh tertinggal
 *  paling banyak satu durasi sampel dari ujung — toleransi 2 detik atau
 *  5% durasi, mana yang lebih besar, menutup jeda itu tanpa menutupi
 *  pemotongan nyata (video 300 detik yang hanya tersalin 30 detik gagal
 *  jauh di luar toleransi). Murni agar bisa di-unit-test. */
// Durasi isi track yang tersalin (issue #2498) dari PTS mentah track
// itu sendiri; -1 bila tak ada sampel. Murni agar bisa di-unit-test.
internal fun trackCopiedDurationUs(firstRawPts: Long?, maxRawPts: Long?): Long =
    if (firstRawPts == null || maxRawPts == null) -1L else maxRawPts - firstRawPts

internal fun isTrackComplete(writtenUs: Long, declaredUs: Long): Boolean {
    if (declaredUs <= 0) return true
    if (writtenUs < 0) return false
    val toleranceUs = maxOf(2_000_000L, declaredUs / 20)
    return writtenUs + toleranceUs >= declaredUs
}

/** Pencatat lompatan sampel korup di tengah aliran (issue #1626).
 *
 *  MediaExtractor mengembalikan `size < 0` bukan hanya di EOS: sampel
 *  korup di tengah pun begitu, dan bila `advance()` true loop melompati
 *  sampel itu lalu berlanjut — diam-diam. Yang membedakan lompatan
 *  tengah (berlubang: video patah / audio bisu-sebagian) dari sampah
 *  ekor (lompatan yang langsung diikuti EOS) adalah ADA TIDAKNYA
 *  sampel baik sesudah lompatan: lompatan hanya dihitung sebagai
 *  mid-stream bila sampel baik tertulis sesudahnya. Ekor yang terpotong
 *  tetap ditangkap cek durasi `isTrackComplete` (#1606), jadi pencatat
 *  ini tidak menghukumnya dua kali.
 *
 *  Murni (tanpa Android) agar bisa di-unit-test; `writeTrackPts` hanya
 *  memanggil `onSkipped()` di kedua cabang korup dan `onSampleWritten()`
 *  tiap sampel baik tertulis. */
internal class CorruptSkipTracker {
    private var pendingSkips = 0
    private var midStreamCount = 0

    /** Satu sampel korup dilompati (`readSampleData` < 0, `advance()` true). */
    fun onSkipped() {
        pendingSkips++
    }

    /** Satu sampel baik tertulis ke muxer. */
    fun onSampleWritten() {
        midStreamCount += pendingSkips
        pendingSkips = 0
    }

    /** Lompatan korup di tengah aliran (diikuti sampel baik). */
    val midStreamSkips: Int get() = midStreamCount
}

/** Basis PTS bersama remux adaptif (issue #2457): PTS pertama
 *  terkecil dari track video dan audio. Normalisasi tiap track
 *  terhadap basis yang sama mempertahankan offset awal A/V sumber
 *  (audio yang memang mulai 0,5 detik lebih lambat tetap mulai 0,5
 *  detik lebih lambat di hasil), sedangkan normalisasi per-track ke
 *  PTS pertamanya sendiri membuang offset itu. Murni agar bisa
 *  di-unit-test. */
internal fun muxPtsBase(videoFirstPts: Long, audioFirstPts: Long): Long =
    minOf(videoFirstPts, audioFirstPts)

/** PTS ternormalisasi satu sampel remux (issue #2457): relatif ke
 *  basis bersama [ptsBase]. Murni agar bisa di-unit-test. */
internal fun normalizeMuxPts(pts: Long, ptsBase: Long): Long =
    pts - ptsBase

/** Penulis PTS satu track remux (issue #2668, #2734).
 *  Sampel video B-frame tiba dalam urutan decode dengan PTS
 *  presentasi tak monoton. [next] dengan bFramesSupported
 *  (MediaMuxer API 25+) meneruskan PTS ternormalisasi apa adanya
 *  — muxer menulis offset komposisinya — kecuali nilai yang
 *  sudah terpakai track ini (duplikat persis dari kontainer
 *  rusak) dan negatif relatif basis (B-frame awal sebelum basis
 *  bersama): keduanya dinaikkan ke nilai bebas berikutnya.
 *  Keadaan terpakai wajib diingat: koreksi yang hanya melihat
 *  PTS terakhir menghasilkan urutan mundur-duplikat untuk
 *  duplikat beruntun ([10,10,10] menjadi [10,11,10]) dan
 *  jepitan negatif beruntun. Tanpa dukungan B-frame (API 23-24)
 *  PTS wajib naik: sampel yang mundur dijepit ke PTS terakhir
 *  +1 SAJA, tanpa drift permanen — jangkar berikutnya yang PTS
 *  aslinya melampaui jepitan kembali sinkron. Ingatan PTS
 *  terpakai dibatasi jendela [MAX_REMEMBERED_PTS] entri terakhir
 *  (issue #2800): himpunan tak berbatas tumbuh linear terhadap
 *  durasi (film 2 jam 60 fps = 432 ribu entri) dan menekan
 *  perangkat ber-RAM kecil, padahal tabrakan PTS hanya mungkin
 *  dalam jendela reorder/duplikat sempit; duplikat purba di luar
 *  jendela lolos apa adanya dan muxer yang memvonisnya (temp
 *  dipertahankan jalur gagal remux). Jalur tanpa B-frame tak
 *  menyimpan apa pun: keluarannya naik ketat dari lastPts saja.
 *  Murni agar bisa di-unit-test; nilai harapan dibuktikan port
 *  Python 1:1 (audit-dm-20261225-6/port-2800.py). */
internal class MuxPtsWriter {
    private val usedPts = LinkedHashSet<Long>()
    private var lastPts = -1L
    private var negativeClampFloor = 0L

    // Interval PTS terpakai yang berdampingan digabung (issue
    // #2861): mencari nilai bebas berikutnya sesudah blok kontigu
    // sepanjang jendela ingatan cukup melompat ke ujung intervalnya
    // (log jumlah interval), bukan memindai tiap entri — pola
    // duplikat rakitan atas blok 0..8191 dulu memindai ±8192 entri
    // per duplikat. Kunci = awal interval, nilai = ujung inklusif;
    // interval tak pernah berdampingan (selalu digabung saat add).
    private val usedIntervals = TreeMap<Long, Long>()

    /** Jumlah PTS yang sedang diingat (seam uji plafon #2800). */
    internal val rememberedPtsCount: Int get() = usedPts.size

    /** Nilai bebas terkecil >= [from] menurut interval terpakai. */
    private fun nextFreePts(from: Long): Long {
        val floor = usedIntervals.floorEntry(from) ?: return from
        return if (floor.value < from) from else floor.value + 1
    }

    private fun intervalAdd(x: Long) {
        val floor = usedIntervals.floorEntry(x)
        if (floor != null && floor.value >= x - 1) {
            var end = maxOf(floor.value, x)
            val next = usedIntervals.higherEntry(floor.key)
            if (next != null && next.key <= end + 1) {
                end = maxOf(end, next.value)
                usedIntervals.remove(next.key)
            }
            usedIntervals[floor.key] = end
            return
        }
        val next = usedIntervals.higherEntry(x)
        if (next != null && next.key == x + 1) {
            usedIntervals.remove(next.key)
            usedIntervals[x] = next.value
        } else {
            usedIntervals[x] = x
        }
    }

    private fun intervalRemove(x: Long) {
        val floor = usedIntervals.floorEntry(x) ?: return
        val start = floor.key
        val end = floor.value
        if (end < x) return
        when {
            start == end -> usedIntervals.remove(start)
            x == start -> {
                usedIntervals.remove(start)
                usedIntervals[start + 1] = end
            }
            x == end -> usedIntervals[start] = end - 1
            else -> {
                usedIntervals[start] = x - 1
                usedIntervals[x + 1] = end
            }
        }
    }

    private fun remember(out: Long) {
        if (usedPts.add(out)) intervalAdd(out)
        if (usedPts.size > MAX_REMEMBERED_PTS) {
            val eldest = usedPts.iterator()
            val evicted = eldest.next()
            eldest.remove()
            intervalRemove(evicted)
        }
    }

    companion object {
        internal const val MAX_REMEMBERED_PTS = 8192
    }

    fun next(pts: Long, ptsBase: Long, bFramesSupported: Boolean): Long {
        val normalized = normalizeMuxPts(pts, ptsBase)
        if (!bFramesSupported) {
            var out = if (lastPts >= 0 && normalized <= lastPts) {
                lastPts + 1
            } else {
                normalized
            }
            if (out < 0) out = 0
            lastPts = out
            return out
        }
        val out = when {
            normalized < 0 -> {
                val candidate = nextFreePts(negativeClampFloor)
                negativeClampFloor = candidate + 1
                candidate
            }
            normalized in usedPts -> nextFreePts(normalized + 1)
            else -> normalized
        }
        remember(out)
        lastPts = out
        return out
    }
}
