package com.tasirin.httpdownloadmanager.remote

import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ExecutorService
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** Pool probe durasi galeri + opsi sosmed (issue #2071): cerminan
 *  ThumbDecodePool (#1922/#1952) untuk probeExecutor lama (#783/#631).
 *  Probe MMR sinkron (setDataSource/extractMetadata) bisa menggantung
 *  tanpa batas di thread natif dan mengabaikan interupsi — pemanggil
 *  sudah punya deadline (probeGalleryDuration #783, probe sosmed 20
 *  detik), tetapi pool-nya sendiri tak pernah pulih: bila ketiga
 *  thread menggantung, semua probe berikut gagal cepat (null) selamanya
 *  sampai proses restart. Pool ini menyembuhkan diri: generasi yang
 *  terbukti menggantung dipensiunkan dan diganti pool segar, dengan
 *  batas generasi pensiun supaya thread tak tumbuh tanpa batas. */

/** Pekerja probe (issue #631): 3 thread + antrean terbatas — satu
 *  ekstraksi/probe yang menggantung hanya menghabiskan slot pool ini
 *  (request berikut gagal cepat), bukan 32 worker HTTP. */
internal const val PROBE_THREADS = 3
internal const val PROBE_QUEUE_MAX = 8
/** Ambang gantung pool probe (issue #2071): tugas yang sudah berjalan
 *  2x anggaran probe galeri (6 detik) dianggap menggantung — rasio
 *  yang sama dengan THUMB_DECODE_STUCK_MS (#1922). Pemanggil durasi
 *  sudah menyerah di 3 detik, jadi 3 detik tenggang ini hanya memberi
 *  ruang bagi probe sehat yang sedikit melewati deadline sebelum pool
 *  dinyatakan menggantung dan diganti. Catatan pemakai sosmed:
 *  ekstraksi sosmed yang SEHAT pun bisa berjalan > 6 detik (batasnya
 *  20 detik), jadi bila ketiga thread sibuk oleh ekstraksi panjang,
 *  penggantian bisa terpicu walau tak ada yang menggantung — tak
 *  berbahaya: tugas yang berjalan diteruskan di generasi pensiun,
 *  Future pemanggilnya tetap berlaku, dan generasi itu dipakai lagi
 *  begitu pulih (lihat ProbePool). */
internal const val PROBE_STUCK_MS = 6_000L
/** Jumlah maksimum generasi pool pensiun yang dipertahankan (issue
 *  #2071, pola #1952): tiap generasi yang diganti meninggalkan sampai
 *  3 thread daemon yang menggantung di MMR natif — tanpa batas, tiap
 *  batch probe korup menambah 3 thread sampai batas thread proses/OOM.
 *  Dengan batas ini jumlah thread probe tak pernah melebihi
 *  (MAX_RETIRED + 1) * PROBE_THREADS = 9: begitu batas tercapai dan
 *  semua generasi pensiun masih menggantung, penggantian ditolak dan
 *  request mengembalikan null tanpa menambah thread baru (langsung
 *  ditolak bila antrean penuh, atau sesudah deadline bila masih antre)
 *  sampai satu generasi pensiun pulih dan dipakai lagi. */
internal const val PROBE_MAX_RETIRED_POOLS = 2

/** Umur tugas berjalan tertua dalam milidetik (issue #2071, pola
 *  #1922): selisih terbesar antara sekarang dan cap mulai tugas; -1
 *  bila tak ada tugas berjalan. Murni agar bisa di-unit-test. */
internal fun oldestProbeRunningMs(startedAtNanos: Collection<Long>, nowNanos: Long): Long =
    startedAtNanos.maxOfOrNull { (nowNanos - it) / 1_000_000 } ?: -1L

/** true bila pool probe terbukti menggantung (issue #2071, pola
 *  #1922): semua thread sibuk DAN tugas tertua sudah berjalan
 *  melewati ambang. Satu thread sibuk saja bukan bukti — probe sehat
 *  memang memakai satu slot penuh sampai selesai. Murni agar bisa
 *  di-unit-test. */
internal fun isProbePoolStuck(activeCount: Int, oldestRunningMs: Long, stuckAfterMs: Long): Boolean =
    activeCount >= PROBE_THREADS && oldestRunningMs >= stuckAfterMs

/** true bila pool probe sudah pulih dan boleh dipakai lagi (issue
 *  #2071, pola #1952): tak ada thread yang masih mem-probe, tak ada
 *  tugas antre, dan tak ada cap tugas berjalan yang tersisa. Murni
 *  agar bisa di-unit-test. */
internal fun isProbePoolRecovered(activeCount: Int, queuedCount: Int, runningTracked: Int): Boolean =
    activeCount == 0 && queuedCount == 0 && runningTracked == 0

/** Executor probe dengan pelacak tugas berjalan (issue #2071, pola
 *  #1922): beforeExecute mencatat kapan satu tugas mulai di thread
 *  pekerjanya, afterExecute menghapusnya — tugas yang menggantung di
 *  MMR natif meninggalkan cap waktunya di [startedAt] sampai MMR
 *  kembali (atau proses mati). Peta ini milik SATU generasi pool:
 *  pool pengganti membawa peta kosong, jadi cap tugas yatim generasi
 *  lama tak pernah menuduh pool baru menggantung. */
internal class ProbeExecutor : ThreadPoolExecutor(
    PROBE_THREADS, PROBE_THREADS,
    0L, TimeUnit.MILLISECONDS,
    ArrayBlockingQueue<Runnable>(PROBE_QUEUE_MAX),
    { r -> Thread(r, "probe-social").apply { isDaemon = true } }
) {
    val startedAt = java.util.concurrent.ConcurrentHashMap<Thread, Long>()
    override fun beforeExecute(t: Thread, r: Runnable) {
        startedAt[t] = System.nanoTime()
        super.beforeExecute(t, r)
    }
    override fun afterExecute(r: Runnable, t: Throwable?) {
        startedAt.remove(Thread.currentThread())
        super.afterExecute(r, t)
    }

    /** true bila pool ini sudah pulih dari gantung MMR (issue #2071,
     *  pola #1952): semua thread bebas dan tak ada tugas antre/berjalan
     *  yang tercatat — pool pensiun seperti ini dipakai lagi oleh
     *  [ProbePool] sebelum pool baru dibuat. */
    internal fun isRecovered(): Boolean =
        isProbePoolRecovered(activeCount, queue.size, startedAt.size)
}

internal fun newProbeExecutor(): ProbeExecutor = ProbeExecutor()

/** Pemegang pool probe yang menyembuhkan diri (issue #2071, pola
 *  #1922): pool diganti bila terbukti menggantung, bukan di-shutdown
 *  lalu dibiarkan mati (cacat #91). Sejak #1952 penggantian itu
 *  BERBATAS: generasi pensiun ditahan paling banyak
 *  [PROBE_MAX_RETIRED_POOLS] dan generasi yang pulih (MMR natif
 *  akhirnya kembali, thread-nya bebas) dipakai lagi sebelum pool baru
 *  dibuat — jadi jumlah thread probe tak pernah melebihi
 *  (MAX_RETIRED + 1) * 3. Begitu batas tercapai dan semua generasi
 *  pensiun masih menggantung, penggantian ditolak dan request
 *  mengembalikan null tanpa menambah thread baru; itu harga yang
 *  disengaja supaya satu galeri video korup tak bisa menaikkan thread
 *  tanpa batas menuju OOM. Yang tetap tak bisa dipaksa: thread yang
 *  menggantung di MMR natif mengabaikan interupsi (cancel(true),
 *  #783), jadi ia baru bebas bila MMR kembali — pool pensiun sengaja
 *  TIDAK di-shutdown supaya tugasnya yang akhirnya kembali itu
 *  menyelesaikan Future-nya sendiri dan pool-nya bisa dipakai lagi.
 *  Dipakai BERSAMA oleh probe durasi galeri (probeGalleryDuration)
 *  dan probe opsi sosmed (probeSocialOptionsBlocking): penyembuhan
 *  aman untuk keduanya karena penggantian hanya menukar executor
 *  tempat submit BERIKUT mendarat — Future yang sudah berjalan di
 *  generasi lama tetap ditunggu pemanggilnya sampai deadline. */
internal class ProbePool(
    private val stuckAfterMs: Long = PROBE_STUCK_MS,
    private val maxRetiredPools: Int = PROBE_MAX_RETIRED_POOLS,
    private val newExecutor: () -> ProbeExecutor = ::newProbeExecutor
) {
    @Volatile private var executor: ProbeExecutor = newExecutor()
    private val lock = Any()
    /** Generasi pensiun yang masih menggantung di MMR natif (issue
     *  #2071, pola #1952): dijaga di dalam [lock] dan dibatasi
     *  [maxRetiredPools] — generasi yang pulih dipakai lagi sebelum
     *  pool baru dibuat, jadi thread tak bertambah tanpa batas.
     *  Antrean generasi pensiun mengosong sendiri: pemanggil yang
     *  menyerah lewat deadline sudah membatalkan Future-nya
     *  (future.cancel(true) menghapus tugas antre dari antrean), jadi
     *  tak perlu shutdownNow yang justru membuat pool itu tak bisa
     *  dipakai lagi. */
    private val retired = ArrayDeque<ProbeExecutor>()

    /** Jumlah generasi pensiun yang masih ditahan (issue #2071, pola
     *  #1952): dipakai tes untuk membuktikan batas penggantian. */
    internal fun retiredCount(): Int = synchronized(lock) { retired.size }

    /** Pool yang sehat untuk submit berikutnya: pool lama dipakai
     *  selama masih ada thread luang atau tugas tertuanya belum
     *  melewati ambang; bila semua thread sibuk melewati ambang (atau
     *  pool mati), diganti dengan pool baru di dalam kunci. */
    fun liveExecutor(): ExecutorService {
        val current = executor
        if (current.isShutdown || current.isTerminated) return replaceIfCurrent(current)
        val oldest = oldestProbeRunningMs(current.startedAt.values, System.nanoTime())
        if (!isProbePoolStuck(current.activeCount, oldest, stuckAfterMs)) return current
        return replaceIfCurrent(current)
    }

    private fun replaceIfCurrent(current: ProbeExecutor): ExecutorService {
        synchronized(lock) {
            val now = executor
            if (now !== current) return now
            // Cek ulang di dalam kunci: tugas bisa saja selesai (atau
            // pool sudah diganti) di celah antara cek luar dan kunci.
            val stuck = now.isShutdown || now.isTerminated ||
                isProbePoolStuck(now.activeCount, oldestProbeRunningMs(now.startedAt.values, System.nanoTime()), stuckAfterMs)
            if (!stuck) return now
            // Generasi pensiun yang sudah pulih dipakai lagi dulu
            // (issue #2071, pola #1952): thread-nya sudah bebas dari
            // MMR natif, jadi tak perlu thread baru. Generasi yang
            // sedang menggantung ini ikut dipensiunkan menggantikannya.
            val recovered = retired.firstOrNull { it.isRecovered() }
            if (recovered != null) {
                retired.remove(recovered)
                retired.addLast(now)
                executor = recovered
                return executor
            }
            // Batas tercapai dan semua generasi pensiun masih
            // menggantung (issue #2071, pola #1952): tolak penggantian
            // — request mengembalikan null tanpa menambah 3 thread
            // yatim lagi (langsung ditolak bila antrean penuh, atau
            // sesudah deadline bila masih antre). Begitu satu generasi
            // pensiun pulih, penggantian berikutnya memakainya lagi
            // (cabang di atas) dan probe pulih.
            if (retired.size >= maxRetiredPools) return now
            retired.addLast(now)
            executor = newExecutor()
            return executor
        }
    }
}

/** Pool probe bersama (issue #783/#631, penyembuhan-diri #2071):
 *  statis per proses agar ganti port (instance baru) tak membocorkan
 *  thread per ganti port. Tak pernah di-shutdown (preseden yang sama
 *  dipakai pool HTTP di HttpControlServer) — bila menggantung,
 *  [ProbePool] mengganti generasinya (lihat liveExecutor) alih-alih
 *  membiarkan pool habis permanen; sejak #2071 penggantian itu
 *  berbatas ([PROBE_MAX_RETIRED_POOLS] generasi pensiun) dan generasi
 *  yang pulih dipakai lagi, jadi thread tak tumbuh tanpa batas. */
internal val probePool = ProbePool()
