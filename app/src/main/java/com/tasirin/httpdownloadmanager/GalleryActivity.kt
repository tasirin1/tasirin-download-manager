package com.tasirin.httpdownloadmanager

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import android.content.ComponentCallbacks2
import android.os.Bundle
import android.view.LayoutInflater
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import androidx.core.net.toUri
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.RecyclerView
import com.tasirin.httpdownloadmanager.data.DownloadItem
import com.tasirin.httpdownloadmanager.data.DownloadState
import com.tasirin.httpdownloadmanager.databinding.ActivityGalleryBinding
import com.tasirin.httpdownloadmanager.databinding.ItemGalleryBinding
import com.tasirin.httpdownloadmanager.remote.isThumbPlaceholderFile
import com.tasirin.httpdownloadmanager.util.MediaLibrary
import com.tasirin.httpdownloadmanager.util.Formats
import com.tasirin.httpdownloadmanager.util.scaleDown
import com.tasirin.httpdownloadmanager.util.MimeTypes
import com.tasirin.httpdownloadmanager.util.applyEdgeToEdge
import com.tasirin.httpdownloadmanager.util.StoragePrefs
import kotlinx.coroutines.cancel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import com.tasirin.httpdownloadmanager.util.whiteNavigationIcon

class GalleryActivity : AppCompatActivity() {

    private lateinit var binding: ActivityGalleryBinding
    private var fullList: List<MediaLibrary.MediaEntry> = emptyList()

    /** Generasi scan: hasil scan hanya diterapkan bila tidak ada scan yang
     *  lebih baru dimulai sesudahnya (dua penulis fullList: muat awal dan
     *  collector engine — hasil lama tidak boleh menimpa yang baru). */
    private var galleryScanGen = 0
    private var initialScanDone = false
    private var loadedCount = GALLERY_PAGE
    private var loadingMore = false
    private var partialProgress: Map<String, Int> = emptyMap()
    private val adapter = GalleryAdapter(
        loader = { e -> loadThumb(this, e, THUMB_SIZE) },
        onClick = { e -> openEntry(e) },
        progressProvider = { partialProgress }
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityGalleryBinding.inflate(layoutInflater)
        setContentView(binding.root)
        applyEdgeToEdge(binding.root)
        setSupportActionBar(binding.toolbar)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        binding.toolbar.whiteNavigationIcon()

        binding.recycler.layoutManager = GridLayoutManager(this, SPAN_COUNT)
        // Cell berukuran tetap (130dp): matikan re-measure tiap scroll dan
        // tahan view cache 4 baris agar scroll-balik tidak rebind/decode ulang.
        binding.recycler.setHasFixedSize(true)
        binding.recycler.setItemViewCacheSize(SPAN_COUNT * 4)
        binding.recycler.adapter = adapter
        binding.recycler.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                val lm = recyclerView.layoutManager as? GridLayoutManager ?: return
                if (lm.findLastVisibleItemPosition() >= adapter.itemCount - 6) {
                    loadMore(fromScroll = true)
                }
            }
        })

        lifecycleScope.launch {
            binding.progress.visibility = View.VISIBLE
            partialProgress = activeDownloadProgress()
            val gen = ++galleryScanGen
            val scanned = withContext(Dispatchers.IO) {
                MediaLibrary.scan(this@GalleryActivity, partialProgress, loadedCount, StoragePrefs.getGalleryFolders(this@GalleryActivity)).items
            }
            // Penyembunyian progres + loadMore ikut dijaga generasi
            // (issue #1396): penyelesaian scan awal yang sudah basi
            // (rescan lebih baru sedang berjalan) dulu tetap
            // menyembunyikan indikator scan baru dan memuat halaman
            // dari daftar yang bukan hasil scan terkini.
            if (gen == galleryScanGen) {
                fullList = scanned
                initialScanDone = true
                binding.progress.visibility = View.GONE
                loadMore() // halaman awal kurang dari satu layar -> isi otomatis
            }
            // Terbitkan hasil scan awal SELALU (issue #384): loadMore
            // return dini tanpa updateList() bila canLoadMore() false —
            // untuk galeri < GALLERY_PAGE entri itu berarti hasil scan
            // tak pernah sampai ke adapter dan galeri tampil kosong
            // sampai emisi engine berikutnya (yang tak datang bila tak
            // ada unduhan aktif).
            if (gen == galleryScanGen) updateList()
        }

        // Update progres tanpa scan ulang MediaStore. Scan hanya saat daftar file
        // aktif berubah (mulai/selesai), bukan tiap tick persentase.
        // Tick persentase di-throttle (maks ~1/s) dan sejak issue #1444
        // hanya berupa payload parsial per entri berubah — DiffUtil atas
        // ribuan entry tak lagi berjalan untuk tick progres sama sekali.
        // Kolektor digerbang STARTED (issue #1049): tanpa repeatOnLifecycle
        // ia jalan terus saat activity STOPPED (mis. player eksternal di
        // depan) — scan MediaStore penuh + DiffUtil ribuan entri ±1x/detik
        // untuk layar yang tak dilihat siapa pun. StateFlow memutar ulang
        // nilai terbaru saat STARTED lagi, jadi keadaan latar tertangkap
        // utuh saat kembali (pola lifecycle MainActivity #149).
        var lastUiAt = 0L
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
            App.engine.items.collect { items ->
                val newPartial = activeDownloadProgress(items)
                val filesChanged = newPartial.keys != partialProgress.keys
                partialProgress = newPartial
                // Jam monotonik (bukan wall-clock): lompatan jam sistem maju/mundur
                // tak boleh membuat throttle macet lama atau spam refresh.
                val now = android.os.SystemClock.uptimeMillis()
                if (!filesChanged && now - lastUiAt < 800L) return@collect
                lastUiAt = now
                if (filesChanged) {
                    rescanGallery()
                    updateList()
                } else {
                    // Tick progres murni (issue #1444): tanpa salinan
                    // daftar penuh + DiffUtil — cukup payload parsial
                    // untuk entri yang persennya benar-benar berubah.
                    val changes = progressChanges()
                    if (changes.isNotEmpty()) {
                        fullList = mergedProgress(fullList)
                        adapter.updateProgressPercents(changes)
                    }
                }
            }
            }
        }
    }

    /** Scan ulang galeri penuh (IO) dengan penjaga generasi bersama:
     *  hanya hasil scan terbaru yang diterapkan ke fullList. */
    private suspend fun rescanGallery() {
        val gen = ++galleryScanGen
        val scanned = withContext(Dispatchers.IO) {
            MediaLibrary.scan(this@GalleryActivity, partialProgress, loadedCount, StoragePrefs.getGalleryFolders(this@GalleryActivity)).items
        }
        if (gen == galleryScanGen) {
            fullList = scanned
            initialScanDone = true
            // Indikator progres ikut dimatikan oleh rescan yang menang
            // (issue #1421, sisi cermin #1396): bila rescan menyalip
            // scan awal, blok scan awal tak lagi berhak menyembunyikan
            // progres (generasinya kalah), jadi tanpa baris ini
            // indikator menyala selamanya walau hasil rescan sudah
            // diterapkan. Rescan lanjutan sesudah scan awal selesai
            // tak terpengaruh — progresnya memang sudah GONE.
            binding.progress.visibility = View.GONE
        }
    }

    // Segar ulang saat kembali ke depan (issue #1050): galeri tak punya
    // onResume/onPause sama sekali sebelumnya, dan invalidasi
    // MediaLibrary hanya membersihkan cache pemindaian — bukan daftar
    // milik activity. Mutasi eksternal selama galeri di latar (berkas
    // dihapus/dipindah dari player atau file manager) tak menghasilkan
    // emisi engine apa pun, jadi entri hantu bertahan sampai activity
    // dibuat ulang. Bendera wasStopped membedakan resume pertama
    // (sesudah onCreate, scan awal yang menangani) dari kepulangan.
    private var galleryWasStopped = false

    override fun onStop() {
        super.onStop()
        galleryWasStopped = true
    }

    override fun onResume() {
        super.onResume()
        if (!galleryWasStopped || !initialScanDone) return
        galleryWasStopped = false
        lifecycleScope.launch {
            MediaLibrary.invalidateScanCache()
            rescanGallery()
            updateList()
        }
    }

    private fun activeDownloadProgress(
        items: List<DownloadItem> = App.engine.items.value
    ): Map<String, Int> =
        com.tasirin.httpdownloadmanager.data.fileProgressByName(items)

    private fun mergedProgress(
        items: List<MediaLibrary.MediaEntry>
    ): List<MediaLibrary.MediaEntry> = items.map { entry ->
        if (!entry.isPartial) entry
        else entry.copy(progressPercent = partialProgress[entry.name] ?: -1)
    }

    /** Selisih persen parsial tick ini terhadap fullList saat ini
     *  (issue #1444): nama -> persen baru, hanya entri yang berubah —
     *  masukan payload parsial adapter. */
    private fun progressChanges(): Map<String, Int> {
        val out = mutableMapOf<String, Int>()
        for (entry in fullList) {
            if (!entry.isPartial) continue
            val pct = partialProgress[entry.name] ?: -1
            if (pct != entry.progressPercent) out[entry.name] = pct
        }
        return out
    }

    private fun updateList() {
        adapter.submit(fullList)
        // Kosong hanya dinilai sesudah scan pertama terpasang
        // (issue #1011): kolektor engine memproses emisi pertamanya
        // jauh sebelum scan MediaStore selesai, dan tanpa gerbang
        // ini 'No videos found yet.' berkedip selama durasi scan —
        // kelas yang sama dengan gerbang muatan awal #978.
        binding.emptyView.visibility =
            if (fullList.isEmpty() && initialScanDone) View.VISIBLE else View.GONE
    }

    private fun canLoadMore(): Boolean =
        fullList.size >= loadedCount && loadedCount < MediaLibrary.GALLERY_MAX_ENTRIES

    /** Naikkan batas scan bertahap (halaman per halaman) dan perbarui daftar
     *  lewat DiffUtil — galeri besar tidak pernah di-hold penuh di memori. */
    private fun loadMore(fromScroll: Boolean = false) {
        if (loadingMore || !canLoadMore()) return
        loadingMore = true
        lifecycleScope.launch {
            try {
                // Scroll mentok selalu memuat minimal satu halaman; pemuatan awal
                // hanya mengisi sampai satu layar (MIN_FILL) agar tidak scan ganda.
                // Sebelumnya syarat fullList.size < MIN_FILL menggagalkan semua
                // pemuatan lanjutan sehingga galeri mentok di 300 item pertama.
                var first = true
                while (canLoadMore() && ((fromScroll && first) || fullList.size < GALLERY_MIN_FILL)) {
                    first = false
                    val next = minOf(loadedCount + GALLERY_PAGE, MediaLibrary.GALLERY_MAX_ENTRIES)
                    val had = fullList.size
                    // Ikut penjaga generasi seperti dua penulis fullList
                    // lain: scan basi (ada scan filesChanged lebih baru)
                    // tidak boleh menimpa daftar, dan loadedCount hanya
                    // maju bila hasil scan ini yang benar-benar terpasang —
                    // kalau tidak, canLoadMore() mati dan sisa galeri tak
                    // bisa dimuat lagi (issue #174).
                    val gen = ++galleryScanGen
                    val scanned = withContext(Dispatchers.IO) {
                        MediaLibrary.scan(
                            this@GalleryActivity,
                            partialProgress,
                            next,
                            StoragePrefs.getGalleryFolders(this@GalleryActivity)
                        ).items
                    }
                    if (gen != galleryScanGen) break
                    fullList = scanned
                    loadedCount = next
                    if (fullList.size <= had) break
                }
            } finally {
                loadingMore = false
            }
            updateList()
        }
    }

    private fun openEntry(e: MediaLibrary.MediaEntry) {
        val mime = MimeTypes.forFile(e.name)
        // Konstruksi intent bisa melempar (FileProvider menolak path di luar
        // roots untuk folder kustom/SD): bungkus seperti MainActivity agar
        // ketuk tak crash, melainkan toast seperti startActivity gagal.
        val intent = runCatching {
            when {
                e.isPartial -> partialPlayIntent(e, mime)
                !e.contentUri.isNullOrEmpty() ->
                    Intent(Intent.ACTION_VIEW).setDataAndType(e.contentUri.toUri(), mime)
                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                !e.filePath.isNullOrEmpty() -> {
                    val uri = FileProvider.getUriForFile(
                        this, "$packageName.fileprovider", File(e.filePath)
                    )
                    Intent(Intent.ACTION_VIEW)
                        .setDataAndType(uri, mime)
                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                else -> null
            }
        }.getOrNull()
        if (intent != null) {
            runCatching { startActivity(intent) }.onFailure {
                Toast.makeText(this, R.string.gallery_open_error, Toast.LENGTH_SHORT).show()
            }
        } else {
            Toast.makeText(this, R.string.gallery_open_error, Toast.LENGTH_SHORT).show()
        }
    }

    /** File belum selesai: putar progresif via server lokal (mendukung Range/seek)
     *  agar bisa diputar dan bertambah terus; fallback FileProvider offline. */
    private fun partialPlayIntent(e: MediaLibrary.MediaEntry, mime: String): Intent? {
        // Nama bisa ganda sesaat: pilih yang masih aktif dulu agar URL stream
        // parsial memakai token item yang benar, bukan item jeda/gagal senama.
        val candidates = App.engine.items.value.filter { it.fileName == e.name }
        val item = candidates.firstOrNull {
            it.state == DownloadState.DOWNLOADING || it.state == DownloadState.PENDING
        } ?: candidates.firstOrNull()
        if (item != null && App.httpServer.isAlive) {
            val url = "http://127.0.0.1:${App.httpServer.listeningPort}${App.httpServer.createPartialStreamUrl(item.id)}"
            return Intent(Intent.ACTION_VIEW).setDataAndType(url.toUri(), mime)
        }
        if (!e.filePath.isNullOrEmpty()) {
            val uri = FileProvider.getUriForFile(
                this, "$packageName.fileprovider", File(e.filePath)
            )
            return Intent(Intent.ACTION_VIEW)
                .setDataAndType(uri, mime)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        return null
    }

    /** Sistem minta memori (Android 6+): buang cache thumbnail agar tidak
     *  ikut membebani device RAM kecil. Thumbnail akan di-decode ulang dari
     *  disk cache di folder thumbs/ saat galeri digulir lagi. */
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND) {
            clearThumbCache()
        }
    }

    override fun onDestroy() {
        adapter.release()
        // Cache thumbnail statis SENGAJA tak dibuang di sini (issue
        // #1074): LRU s.d. 24 MB itu dibangun untuk dipakai ulang
        // antar kunjungan — membuangnya tiap Galeri ditutup memaksa
        // decode ulang semua thumbnail dari cache disk pada kunjungan
        // berikutnya (scroll awal jank berulang di HP lemah).
        // Pembuangan untuk tekanan memori sudah ditangani jalur
        // onTrimMemory di atas, sesuai KDoc clearThumbCache sendiri.
        super.onDestroy()
    }


    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        if (item.itemId == android.R.id.home) {
            finish()
            return true
        }
        return super.onOptionsItemSelected(item)
    }


    companion object {
        private const val SPAN_COUNT = 3
        private const val THUMB_SIZE = 256
        private const val MAX_THUMB_CACHE_KB = 24 * 1024
        private const val GALLERY_PAGE = 300
        private const val GALLERY_MIN_FILL = 24

        @Volatile
        private var thumbCache: LruCache<String, Bitmap>? = null
        private val cacheLock = Any()

        /** Buang seluruh cache thumbnail di memori (dipanggil saat tekanan
         *  memori; disk cache tetap dipakai, jadi galeri tidak perlu re-scan). */
        fun clearThumbCache() {
            synchronized(cacheLock) {
                thumbCache?.evictAll()
            }
        }

        private fun cacheFor(context: Context): LruCache<String, Bitmap> {
            thumbCache?.let { return it }
            synchronized(cacheLock) {
                thumbCache?.let { return it }
                val memoryClass = runCatching {
                    val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
                    am.memoryClass
                }.getOrDefault(128)
                // Cap absolut: memoryClass/8 bagus, tapi jangan lebih dari
                // 24 MB agar device RAM kecil (Android 6+) tetap lega.
                val maxKb = minOf((memoryClass / 8) * 1024, MAX_THUMB_CACHE_KB)
                val cache = object : LruCache<String, Bitmap>(maxKb) {
                    override fun sizeOf(key: String, value: Bitmap): Int =
                        runCatching { value.byteCount / 1024 }.getOrDefault(256)
                }
                thumbCache = cache
                return cache
            }
        }

        suspend fun loadThumb(context: Context, e: MediaLibrary.MediaEntry, req: Int): Bitmap? =
            withContext(Dispatchers.IO) {
                val cache = cacheFor(context)
                // Kunci cache memori memakai cap isi (mtime+ukuran), pola
                // yang sama dengan lapisan disk #399 dan kunci durasi
                // #441: token saja diturunkan murni dari path, jadi
                // berkas yang diganti di path yang sama (unduh ulang
                // bernama sama selesai di latar) tetap menyajikan bitmap
                // lama selama galeri terbuka (issue #442).
                val cacheKey = "${e.token}@${e.modified}:${e.size}"
                synchronized(cacheLock) { cache.get(cacheKey) }?.let { return@withContext it }

                // Satu generator/cache disk dipakai remote web & galeri native;
                // ini menghindari dua file thumbnail berbeda untuk video sama.
                // Token entri tersegel "v1." (#1645) — buka dulu ke bentuk
                // mentah f:/u: yang dituntut galleryThumbFile (issue
                // #1656): token mentah sebelumnya diteruskan langsung dan
                // isThumbSourceAllowed menolaknya, jadi galeri native tak
                // pernah menampilkan thumbnail. Token tak terbukakan
                // (secret lama/dirusak) = tanpa thumbnail, fail-closed.
                val thumb = runCatching {
                    val raw = MediaLibrary.decodeToken(
                        e.token, StoragePrefs.serverSessionSecret(context)
                    ) ?: return@withContext null
                    App.httpServer.galleryThumbFile(raw)
                }.getOrNull() ?: return@withContext null

                // Placeholder generik (issue #2069) JANGAN masuk cache
                // memori: ia bukan thumbnail video ini — menyimpannya di
                // bawah kunci video akan menampilkan ikon generik itu
                // terus sampai eviksi/restart, padahal decode asli harus
                // dicoba lagi begitu pool pulih.
                val isPlaceholder = isThumbPlaceholderFile(thumb)

                // Thumbnail kecil: decode langsung tanpa pass bounds ganda (hemat 1x I/O).
                if (thumb.length() <= 128 * 1024) {
                    val direct = BitmapFactory.decodeFile(thumb.absolutePath)
                        ?: return@withContext null
                    ensureActive()
                    // scaleDown me-recycle sumbernya sendiri bila
                    // membuat salinan (issue #591): recycle pemanggil
                    // di sini adalah recycle kedua atas bitmap yang sama.
                    val tiny = scaleDown(direct, req)
                    if (!isPlaceholder) synchronized(cacheLock) { cache.put(cacheKey, tiny) }
                    return@withContext tiny
                }
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(thumb.absolutePath, bounds)
                if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return@withContext null
                var sample = 1
                while (bounds.outWidth / (sample * 2) >= req &&
                    bounds.outHeight / (sample * 2) >= req
                ) {
                    sample *= 2
                }
                val decoded = BitmapFactory.decodeFile(
                    thumb.absolutePath,
                    BitmapFactory.Options().apply { inSampleSize = sample }
                ) ?: return@withContext null
                ensureActive()
                // Sama seperti di atas (issue #591).
                val bitmap = scaleDown(decoded, req)
                if (!isPlaceholder) synchronized(cacheLock) { cache.put(cacheKey, bitmap) }
                bitmap
            }
    }
}

private class GalleryAdapter(
    private val loader: suspend (MediaLibrary.MediaEntry) -> Bitmap?,
    private val onClick: (MediaLibrary.MediaEntry) -> Unit,
    private val progressProvider: () -> Map<String, Int> = { emptyMap() },
) : RecyclerView.Adapter<GalleryAdapter.Holder>() {

    companion object {
        // Penanda bind parsial progres — pola daftar utama (issue #1444).
        private const val PAYLOAD_PROGRESS = "progress"
    }

    private val items = mutableListOf<MediaLibrary.MediaEntry>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    // Cache string badge: getString() tiap bind partial = lookup resource berulang.
    private var partialBadge: String? = null

    fun release() { scope.cancel() }

    // DiffUtil dihitung di background: submit dipanggil saat struktur
    // daftar berubah (scan/loadMore) — dihitung di main thread atas
    // ribuan entry inilah yang bikin scroll patah-patah. Tick progres
    // murni TIDAK lewat sini lagi (issue #1444: payload parsial).
    private var submitGen = 0L

    fun submit(list: List<MediaLibrary.MediaEntry>) {
        val old = items.toList()
        val new = list.toList()
        val gen = ++submitGen
        scope.launch {
            val diff = withContext(Dispatchers.Default) {
                DiffUtil.calculateDiff(object : DiffUtil.Callback() {
                    override fun getOldListSize(): Int = old.size
                    override fun getNewListSize(): Int = new.size
                    override fun areItemsTheSame(oldItemPosition: Int, newItemPosition: Int): Boolean =
                        old[oldItemPosition].token == new[newItemPosition].token
                    override fun areContentsTheSame(oldItemPosition: Int, newItemPosition: Int): Boolean =
                        old[oldItemPosition] == new[newItemPosition]
                }, false)
            }
            // Submit basi (sudah ada yang lebih baru) dibuang agar urutan tampil tetap benar.
            if (gen != submitGen) return@launch
            items.clear()
            items.addAll(new)
            diff.dispatchUpdatesTo(this@GalleryAdapter)
            // Pulihkan persen parsial terkini (issue #1751): tick
            // progres yang berjalan SELAMA DiffUtil di atas terbang
            // menerapkan persen baru ke daftar LAMA lewat
            // updateProgressPercents, lalu tertimpa borongan oleh
            // addAll(new) di sini — dan progressChanges() activity
            // menilai terhadap fullList yang sudah diperbarui, jadi
            // selisihnya tak pernah terdeteksi lagi (persen tampak
            // mundur lalu macet). Terapkan ulang dari sumber progres
            // yang sama, meniru rumus mergedProgress (parsial tanpa
            // entri progres -> -1).
            val now = progressProvider()
            if (now.isNotEmpty()) {
                val restore = HashMap<String, Int>()
                for (e in items) {
                    if (!e.isPartial) continue
                    val pct = now[e.name] ?: -1
                    if (pct != e.progressPercent) restore[e.name] = pct
                }
                updateProgressPercents(restore)
            }
        }
    }

    /** Perbarui persen entri parsial TANPA submit ulang (issue #1444):
     *  entri yang berubah diganti di tempat lalu di-bind ulang lewat
     *  payload progres saja (teks info), thumbnail tak dimuat ulang dan
     *  DiffUtil tak berjalan. Kunci nama meniru mergedProgress. */
    fun updateProgressPercents(changes: Map<String, Int>) {
        if (changes.isEmpty()) return
        for (i in items.indices) {
            val e = items[i]
            if (!e.isPartial) continue
            val pct = changes[e.name] ?: continue
            if (pct == e.progressPercent) continue
            items[i] = e.copy(progressPercent = pct)
            notifyItemChanged(i, PAYLOAD_PROGRESS)
        }
    }

    override fun onBindViewHolder(holder: Holder, position: Int, payloads: MutableList<Any>) {
        if (payloads.contains(PAYLOAD_PROGRESS)) {
            bindInfoText(holder, items[position])
            return
        }
        super.onBindViewHolder(holder, position, payloads)
    }

    /** Teks info sel (nama berkas parsial + persen / durasi / ukuran):
     *  dipakai bind penuh dan bind payload progres (issue #1444). */
    private fun bindInfoText(holder: Holder, e: MediaLibrary.MediaEntry) {
        val b = holder.binding
        val ctx = holder.itemView.context
        b.textInfo.text = if (e.isPartial) {
            val pct = if (e.progressPercent in 0..100) " · ${e.progressPercent}%" else ""
            (partialBadge ?: ctx.getString(R.string.gallery_partial_badge).also { partialBadge = it }) + pct + " · " + Formats.bytes(e.size)
        } else if (e.isVideo && e.durationMs > 0) {
            Formats.duration(e.durationMs) + " · " + Formats.bytes(e.size)
        } else {
            // Tanggal bisa kosong (modified <= 0, mis. DocumentFile tanpa
            // lastModified): tampilkan ukuran saja tanpa pemisah
            // menggantung (issue #1550), pola cabang parsial di atas.
            val date = formatDate(e.modified)
            Formats.bytes(e.size) + if (date.isNotEmpty()) " · $date" else ""
        }
    }

    // Formatter di-cache per-locale: onBindViewHolder bisa dipanggil ratusan
    // kali saat scroll, membuat SimpleDateFormat per bind itu alokasi sia-sia.
    // (SimpleDateFormat tidak thread-safe, tapi bind selalu di main thread.)
    private var dateFormat: java.text.SimpleDateFormat? = null
    private var dateFormatLocale: java.util.Locale? = null

    private fun formatDate(ms: Long): String {
        if (ms <= 0) return ""
        // Locale diingat bersama formatter (issue #1306): komentar di
        // atas menjanjikan cache per-locale, tetapi kode lama menyimpan
        // formatter pertama selamanya — perubahan bahasa sistem saat
        // aplikasi hidup membuat singkatan bulan basi sampai proses mati.
        val locale = java.util.Locale.getDefault()
        val fmt = dateFormat?.takeIf { dateFormatLocale == locale }
            ?: java.text.SimpleDateFormat("dd MMM yyyy", locale).also {
                dateFormat = it
                dateFormatLocale = locale
            }
        return fmt.format(java.util.Date(ms))
    }

    class Holder(val binding: ItemGalleryBinding) : RecyclerView.ViewHolder(binding.root) {
        var job: Job? = null
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val binding = ItemGalleryBinding.inflate(
            LayoutInflater.from(parent.context), parent, false
        )
        return Holder(binding)
    }

    override fun getItemCount(): Int = items.size

    override fun onViewRecycled(holder: Holder) {
        // Cell keluar layar saat fling: batalkan decode thumbnail agar
        // Dispatchers.IO tidak menumpuk decode basi yang bikin jank.
        holder.job?.cancel()
        holder.job = null
        super.onViewRecycled(holder)
    }

    override fun onBindViewHolder(holder: Holder, position: Int) {
        val e = items[position]
        val b = holder.binding
        b.textName.text = e.name
        val dot = e.name.lastIndexOf('.')
        b.textExt.text = if (dot < 0) "" else e.name.substring(dot + 1).uppercase(java.util.Locale.ROOT)
        // 3. Tampilkan play overlay saat tidak ada thumbnail supaya cell tidak kosong
        b.playOverlay.visibility = if (e.isVideo) View.VISIBLE else View.GONE
        bindInfoText(holder, e)
        b.imageThumb.setImageDrawable(null)
        val pos = position
        holder.itemView.setOnClickListener { onClick(e) }
        holder.job?.cancel()
        holder.job = scope.launch {
            val bmp = loader(e)
            // Cek identitas token juga (bukan hanya posisi): job lama yang
            // sudah lewat titik cancel (decode blocking) bisa selesai setelah
            // holder di-bind ulang ke item lain di posisi SAMA (hasil diff),
            // sehingga thumbnail salah terpasang sekilas (flash gambar tetangga).
            if (bmp != null && holder.bindingAdapterPosition == pos &&
                items.getOrNull(pos)?.token == e.token
            ) {
                b.imageThumb.setImageBitmap(bmp)
                // Thumbnail ada: sembunyikan play overlay (gambar sudah cukup)
                if (e.isVideo) b.playOverlay.visibility = View.GONE
            } else if (e.isVideo && holder.bindingAdapterPosition == pos &&
                items.getOrNull(pos)?.token == e.token
            ) {
                // 3. Tidak ada thumbnail: play overlay tetap tampil sebagai fallback.
                // Gerbang identitas yang sama dengan cabang sukses (issue
                // #1023): tanpa ini job basi yang selesai paling akhir bisa
                // menyalakan overlay di cell yang sudah di-bind ulang ke
                // entri lain (thumbnail barunya sudah termuat).
                b.playOverlay.visibility = View.VISIBLE
            }
        }
    }

}
