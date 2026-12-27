@file:SuppressLint("UseKtx")

package com.tasirin.httpdownloadmanager

import android.annotation.SuppressLint
import android.app.Dialog
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.app.DownloadManager
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.text.Editable
import android.text.TextWatcher
import android.view.Menu
import android.view.Window
import android.view.WindowManager
import android.view.MenuItem
import java.util.Locale
import android.view.View
import androidx.core.view.isVisible
import com.tasirin.httpdownloadmanager.data.DownloadItemCodec
import com.tasirin.httpdownloadmanager.download.AddDownloadResult
import com.tasirin.httpdownloadmanager.download.AddRejection
import com.tasirin.httpdownloadmanager.download.DownloadService
import com.tasirin.httpdownloadmanager.download.isBlockedLiteralHost
import com.tasirin.httpdownloadmanager.download.urlHostOf
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.net.toUri
import androidx.core.content.FileProvider
import androidx.core.content.ContextCompat
import androidx.documentfile.provider.DocumentFile
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.tasirin.httpdownloadmanager.data.DownloadItem
import com.tasirin.httpdownloadmanager.data.displayFieldsChanged
import com.tasirin.httpdownloadmanager.util.CrashLog
import com.tasirin.httpdownloadmanager.util.FileNames
import com.tasirin.httpdownloadmanager.util.SocialMediaExtractor
import com.tasirin.httpdownloadmanager.data.DownloadState
import com.tasirin.httpdownloadmanager.download.DownloadEngine
import com.tasirin.httpdownloadmanager.remote.HttpControlServer
import com.tasirin.httpdownloadmanager.remote.ServerSecurity
import com.tasirin.httpdownloadmanager.databinding.ActivityMainBinding
import com.tasirin.httpdownloadmanager.ui.DownloadAdapter
import com.tasirin.httpdownloadmanager.ui.DownloadRow
import com.tasirin.httpdownloadmanager.util.MediaLibrary
import com.tasirin.httpdownloadmanager.util.MimeTypes
import com.tasirin.httpdownloadmanager.util.Permissions
import com.tasirin.httpdownloadmanager.util.StoragePrefs
import com.tasirin.httpdownloadmanager.util.Updater
import com.tasirin.httpdownloadmanager.util.VolumePaths
import com.tasirin.httpdownloadmanager.util.applyEdgeToEdge
import com.tasirin.httpdownloadmanager.util.setupSpinner
import com.tasirin.httpdownloadmanager.util.versionCodeCompat
import com.tasirin.httpdownloadmanager.util.packageInfoCompat
import com.tasirin.httpdownloadmanager.util.SpeedOptions
import com.tasirin.httpdownloadmanager.util.safGrantStillNeeded
import com.tasirin.httpdownloadmanager.util.sha256Hex
import com.tasirin.httpdownloadmanager.util.OpenDocumentTreePersistable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.view.ContextThemeWrapper
import android.view.Gravity
import android.view.LayoutInflater

class MainActivity : AppCompatActivity(), DownloadAdapter.Listener {

    private lateinit var binding: ActivityMainBinding
    private lateinit var adapter: DownloadAdapter
    private var pendingMoveId: String? = null
    // Instance tombol update pada dialog About yang sedang tampil
    // (dialog di-inflate baru tiap dibuka, issue #856).
    private var aboutUpdateButton: Button? = null
    private var summaryActive = 0
    private var summaryPaused = 0
    private var summaryFailed = 0
    private var summaryDone = 0
    private var lastItems: List<DownloadItem> = emptyList()
    // Id seluruh item yang terakhir diserahkan ke adapter: dasar deteksi
    // "kepala daftar berisi item yang benar-benar baru" untuk auto-scroll
    // ke item terbaru (lihat submitRows).
    private var submittedIds: Set<String> = emptySet()
    // Id kepala terakhir yang diserahkan: disimpan ke instance state
    // (issue #1392) agar deteksi kepala-baru selamat dari rekreasi —
    // tanpa ini submittedIds mulai kosong lagi, gerbang isNotEmpty di
    // submitRows menelan kepala baru yang tiba selama activity hancur.
    private var lastSubmittedHeadId: String? = null
    // Throttle submitList: emisi StateFlow tiap detik tidak perlu rebuild penuh
    // bila struktur daftar sama; toolbar teks hanya update saat hitungan berubah.
    private var lastUiSubmitMs = 0L
    // Hitungan terakhir yang benar-benar ditampilkan kartu summary:
    // dibandingkan per komponen, bukan hash gabungan yang bisa
    // bertabrakan antar kombinasi berbeda (issue #2585).
    private var lastShownActive = -1
    private var lastShownPaused = -1
    private var lastShownDone = -1
    private var lastShownFailed = -1
    // Snapshot daftar terakhir yang benar-benar diserahkan ke
    // adapter: emisi tanpa perubahan tampil (tick stagnan) tak
    // perlu submitList + DiffUtil sama sekali. Dibandingkan per
    // komponen field tampil, bukan hash gabungan yang bisa
    // bertabrakan (issue #2885). Salinan dangkal agar mutasi
    // daftar emisi berikutnya tak ikut mengubah snapshot.
    private var lastSubmittedItems: List<DownloadItem>? = null
    /** Job trailing edge throttle daftar (#244): perubahan yang tertahan
     *  jendela 400ms dijadwalkan ulang agar tetap tampil walau emisi
     *  engine berhenti sesudahnya. */
    private var trailingSubmitJob: Job? = null
    private var emptyGateJob: Job? = null
    // Layar fatal onCreate (issue #2996): kolektor yang sudah
    // terlanjur jalan sebelum bagian onCreate berikutnya melempar
    // wajib berhenti — tanpa ini ia tetap auto-open berkas dan
    // submitRows ke RecyclerView yang kontennya sudah diganti
    // layar fatal.
    private var fatalErrorShown = false
    private var listCollectorJob: Job? = null
    private var weakStorageCollectorJob: Job? = null
    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { /* hasil izin tidak wajib untuk fungsi inti */ }

    /** Hasil browser ekstraksi WebView: diterapkan ke dialog tambah yang terbuka. */
    private var onWebExtractResult: ((Intent?) -> Unit)? = null
    /** Handler default dialog tambah aktif: launcher kembali ke sini setelah
     *  batch episode selesai atau pengguna batal di tengah, supaya tombol
     *  ekstrak tak mati diam-diam (handler lama di-null tanpa pengganti). */
    private var fallbackWebExtractHandler: ((Intent?) -> Unit)? = null
    /** Tumpukan handler per dialog tambah yang sedang terbuka: dua dialog
     *  bisa menumpuk (share intent saat dialog pertama terbuka), jadi
     *  penutupan satu dialog hanya memulihkan handler dialog di bawahnya,
     *  tidak mem-null-kan handler dialog lain (issue #207). */
    private val webExtractHandlerStack = mutableListOf<(Intent?) -> Unit>()
    /** Tumpukan lambda batch episode milik dialog di bawah yang tergeser
     *  saat dialog baru menumpuk (#224): handler aktif saat itu bukan
     *  handler form pemiliknya (fallback), jadi ia disimpan bersama
     *  pemiliknya dan dipulihkan saat dialog penumpuk ditutup, bukan
     *  dibuang. Tumpukan — bukan satu slot — karena batch bisa tergeser
     *  di dua tingkat dialog sekaligus (#258): slot tunggal menimpa
     *  simpanan pertama dan batch terdalam hilang diam-diam. */
    private val displacedExtractStack =
        mutableListOf<Pair<(Intent?) -> Unit, (Intent?) -> Unit>>()
    private val webExtractLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { res ->
        if (res.resultCode == RESULT_OK) {
            val handler = onWebExtractResult
            if (handler != null) {
                handler.invoke(res.data)
            } else {
                // Activity sempat dibuat ulang sistem (proses mati) saat
                // browser ekstrak terbuka: handler dialog sudah tidak ada,
                // tetapi hasil grab TIDAK boleh hilang diam-diam (#241).
                handleRestoredWebExtractResult(res.data)
            }
        } else {
            // Batal di tengah batch = batch gugur: jangan biarkan handler
            // episode basi tetap terpasang untuk ketukan berikutnya.
            onWebExtractResult = fallbackWebExtractHandler
        }
    }
    private val movePicker = registerForActivityResult(
        OpenDocumentTreePersistable()
    ) { uri ->
        val id = pendingMoveId
        pendingMoveId = null
        if (uri != null && id != null) {
            // Salin SAF bisa ratusan MB (SD/USB-OTG): jangan di main thread
            // (ANR/jank; callback ActivityResult jalan di main).
            // Pola sama seperti openRemote() di atas.
            lifecycleScope.launch {
                // Pra-cek tujuan + alasan gagal per kasus (issue #1966):
                // dulu move langsung dipanggil dan gagalnya hanya jadi
                // satu toast generik ("Failed to use the selected folder")
                // — pengguna tak tahu apakah gagal karena tujuan
                // read-only (mis. akar USB browse-only), berkas hilang,
                // atau salinnya sendiri yang gagal; sukses pun senyap.
                // Vonis pra-cek memakai DocumentFile yang sama dengan
                // FileSaver.move, jadi alasan dan penolakan tak pernah
                // berbeda. Toast sukses ikut ditampilkan supaya pengguna
                // tahu pindahnya benar terjadi, bukan hanya daftar berubah.
                val messageRes = withContext(Dispatchers.IO) {
                    runCatching { takePersistablePermission(uri) }
                    val tree = DocumentFile.fromTreeUri(this@MainActivity, uri)
                    when {
                        tree == null || !tree.exists() ->
                            R.string.move_destination_unavailable
                        !tree.canWrite() ->
                            R.string.move_destination_read_only
                        App.engine.items.value.find { it.id == id }?.state !=
                            DownloadState.COMPLETED ->
                            R.string.move_source_unavailable
                        // (issue #2232): pindah tak-sempurna bukan sukses
                        // penuh — toast-nya membedakan sumber tertinggal /
                        // sidecar gagal dari pindah bersih.
                        else -> when (App.engine.move(id, uri)) {
                            DownloadEngine.MoveOutcome.MOVED -> R.string.move_succeeded
                            DownloadEngine.MoveOutcome.MOVED_SOURCE_LEFT -> R.string.move_source_left
                            DownloadEngine.MoveOutcome.MOVED_SIDECAR_FAILED -> R.string.move_sidecar_failed
                            DownloadEngine.MoveOutcome.FAILED -> R.string.move_failed
                        }
                    }.also { message ->
                        // Hibah tujuan pindah yang gagal dilepas
                        // (issue #2434): tiap move dulu menambah
                        // hibah persisten yang tak pernah dilepas.
                        // Pindah yang berhasil mempertahankannya --
                        // item kini hidup di pohon itu dan
                        // rename/hapus berikutnya membutuhkannya;
                        // sapuan hibah yatim yang membersihkannya
                        // sesudah item tak lagi di sana.
                        // Pelepasan hanya bila hibah itu tak lagi
                        // dibutuhkan konfigurasi/item lain (issue
                        // #2513): take atas pohon yang sudah
                        // berhibah idempoten, jadi hibah ini bisa
                        // jadi hibah lama folder Extra/Galeri/item
                        // selesai lain di pohon yang sama.
                        if ((message == R.string.move_destination_unavailable ||
                                message == R.string.move_destination_read_only ||
                                message == R.string.move_source_unavailable ||
                                message == R.string.move_failed) &&
                            !safGrantStillNeeded(
                                this@MainActivity, uri, App.engine.items.value
                            )
                        ) {
                            runCatching {
                                contentResolver.releasePersistableUriPermission(
                                    uri,
                                    Intent.FLAG_GRANT_READ_URI_PERMISSION or
                                        Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                                )
                            }
                        }
                    }
                }
                // Penjaga umur activity (pola #1907, issue #2067):
                // salin SAF bisa ratusan MB — pengguna bisa menekan
                // Back di tengah hop IO, dan Toast pada activity
                // yang sedang finishing melempar BadTokenException.
                if (isFinishing || isDestroyed) return@launch
                Toast.makeText(this@MainActivity, messageRes, Toast.LENGTH_LONG).show()
            }
        }
    }

    /** Hasil WebExtract yang tiba sesudah Activity dibuat ulang sistem
     *  (proses mati saat browser ekstrak terbuka): dialog tambah dan
     *  handler-nya sudah tidak ada, jadi hasil dipakai langsung — video
     *  ditambahkan sebagai unduhan (pola handler batch), episode (URL
     *  halaman, bukan video langsung) membuka lagi dialog tambah berisi
     *  URL tontonan agar batch bisa diulang dari awal (#241). */
    private fun handleRestoredWebExtractResult(data: Intent?) {
        val videoUrl = data?.getStringExtra(WebExtractActivity.EXTRA_VIDEO_URL).orEmpty()
        val watch = data?.getStringExtra(WebExtractActivity.EXTRA_WATCH_URL).orEmpty()
        val episodes = SocialMediaExtractor.parseEpisodeLinks(
            data?.getStringExtra(WebExtractActivity.EXTRA_EPISODES_JSON).orEmpty(),
            watch
        )
        if (videoUrl.isNotBlank()) {
            val cookies = data?.getStringExtra(WebExtractActivity.EXTRA_COOKIES).orEmpty()
            // Kredensial tontonan hanya ke host video yang sama persis
            // dengan situs tontonan (issue #1651): cookie WebView
            // (termasuk HttpOnly) tak boleh diteruskan ke host pilihan
            // DOM halaman.
            val headers = buildString {
                if (SocialMediaExtractor.watchCredentialsAllowed(videoUrl, watch)) {
                    if (cookies.isNotBlank()) append("Cookie: ").append(cookies)
                    if (watch.isNotBlank()) {
                        if (isNotEmpty()) append("\n")
                        append("Referer: ").append(watch)
                    }
                }
            }
            val title = data?.getStringExtra(WebExtractActivity.EXTRA_TITLE)
                ?.substringBefore(" - ").orEmpty().trim().let { FileNames.take(it, 80) }
            // Hasil admission dinilai (issue #2306): toast sukses
            // hanya bila benar-benar masuk antrean.
            val result = App.engine.addDownloadDetailed(
                url = videoUrl,
                fileName = title.takeIf { it.isNotBlank() },
                headers = headers
            )
            val messageRes = when (result) {
                is AddDownloadResult.Added -> R.string.web_extract_restored
                // Semua alasan dipetakan khusus (issue #2586): else
                // generik web_extract_failed menyuruh Grab lagi padahal
                // video ditemukan tetapi ditolak admission. When tanpa
                // else agar alasan baru memaksa cabang pesannya.
                is AddDownloadResult.Rejected -> when (result.reason) {
                    AddRejection.DUPLICATE -> R.string.add_duplicate
                    AddRejection.QUEUE_FULL -> R.string.add_queue_full
                    AddRejection.INVALID_URL -> R.string.add_invalid_url
                    AddRejection.BLOCKED_HOST -> R.string.add_blocked_host
                    AddRejection.VALUE_TOO_LONG -> R.string.add_value_too_long
                    AddRejection.INVALID_CHECKSUM -> R.string.add_invalid_checksum
                    AddRejection.QUEUE_LOADING -> R.string.add_queue_loading
                }
            }
            Toast.makeText(this, messageRes, Toast.LENGTH_LONG).show()
        } else if (episodes.isNotEmpty()) {
            Toast.makeText(
                this, R.string.web_extract_restored_episodes, Toast.LENGTH_LONG
            ).show()
            showAddDialog(watch.ifBlank { null })
        } else {
            Toast.makeText(this, R.string.web_extract_failed, Toast.LENGTH_LONG).show()
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        // Id item yang menunggu hasil pemilih folder: tanpa ini hasil
        // OpenDocumentTree diabaikan diam-diam sesudah rekreasi (#241).
        // (Rotasi sendiri kini tidak me-rekreasi MainActivity sama sekali
        // berkat configChanges di manifest; jalur ini untuk proses mati.)
        outState.putString(STATE_PENDING_MOVE_ID, pendingMoveId)
        // Kepala terakhir untuk deteksi item-baru submitRows (issue #1392).
        outState.putString(STATE_SUBMITTED_HEAD_ID, lastSubmittedHeadId)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        // Splash klasik: tema splash dari manifest untuk window awal, lalu
        // pindah ke tema aplikasi (terang) sebelum konten digambar (lihat themes.xml).
        setTheme(R.style.Theme_HttpDownloadManager)
        super.onCreate(savedInstanceState)
        pendingMoveId = savedInstanceState?.getString(STATE_PENDING_MOVE_ID)
        // Pulihkan kepala terakhir sebagai himpunan awal submittedIds
        // (issue #1392): kepala yang sama tak memicu lompatan, kepala
        // berbeda (item tiba selama activity hancur) terdeteksi baru.
        savedInstanceState?.getString(STATE_SUBMITTED_HEAD_ID)?.let { headId ->
            lastSubmittedHeadId = headId
            submittedIds = setOf(headId)
        }
        try {
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        applyEdgeToEdge(binding.root)
        setSupportActionBar(binding.toolbar)
        val overflowColor = ContextCompat.getColor(this, R.color.white)
        binding.toolbar.overflowIcon = ContextCompat.getDrawable(this, R.drawable.ic_more)?.mutate()
            ?.apply { setTint(overflowColor) }
        // Topbar ramping tanpa teks versi/build (desain persetujuan owner
        // 2026-10-30); versi tetap tampil di dialog About.

        adapter = DownloadAdapter(this)
        binding.recycler.layoutManager = LinearLayoutManager(this)
        binding.recycler.adapter = adapter
        // Item berukuran seragam: matikan re-measure tiap tick progres 400ms
        // + tahan cache agar scroll-balik tidak rebind/inflate ulang.
        binding.recycler.setHasFixedSize(true)
        binding.recycler.setItemViewCacheSize(20)
        binding.fabAdd.setOnClickListener { showAddDialog() }
        binding.emptyAddButton.setOnClickListener { showAddDialog() }
        binding.emptyPasteButton.setOnClickListener { pasteFromClipboard() }
        binding.emptyRemoteButton.setOnClickListener { openRemote() }

        // Geser item: kanan = pause/resume, kiri = hapus (dengan konfirmasi).
        val swipeCallback = object :
            ItemTouchHelper.SimpleCallback(0, ItemTouchHelper.LEFT or ItemTouchHelper.RIGHT) {
            override fun onMove(
                recyclerView: RecyclerView,
                viewHolder: RecyclerView.ViewHolder,
                target: RecyclerView.ViewHolder
            ): Boolean = false

            override fun onSwiped(viewHolder: RecyclerView.ViewHolder, direction: Int) {
                val position = viewHolder.bindingAdapterPosition
                if (position == RecyclerView.NO_POSITION) return
                val row = adapter.currentList.getOrNull(position) ?: return
                // Pulihkan tampilan item setelah animasi swipe.
                adapter.notifyItemChanged(position)
                // DownloadRow kini hanya punya satu subkelas (Item)
                // sesudah Header dihapus: cast langsung, pola yang sama
                // seperti onBindViewHolder adapter.
                val item = (row as DownloadRow.Item).item
                when (direction) {
                    ItemTouchHelper.RIGHT -> when (item.state) {
                        DownloadState.DOWNLOADING, DownloadState.PENDING ->
                            App.engine.pause(item.id)
                        // FAILED/CANCELLED ikut resume (issue #555):
                        // sejajar onTap dan tombol Retry baris — dulu
                        // keduanya jatuh ke else tanpa aksi sehingga
                        // gesture kanan terasa rusak tanpa penjelasan.
                        DownloadState.PAUSED, DownloadState.FAILED,
                        DownloadState.CANCELLED -> App.engine.resume(item.id)
                        else -> Unit
                    }
                    ItemTouchHelper.LEFT -> confirmSwipeDelete(item)
                }
            }
        }
        ItemTouchHelper(swipeCallback).attachToRecyclerView(binding.recycler)

        // Kolektor daftar hanya saat STARTED (issue #2767):
        // di latar tak ada perbandingan tampil/submitRows/toolbar untuk
        // UI tak terlihat. StateFlow meng-emit nilai terakhir
        // saat kembali STARTED, jadi tangkapan transisi
        // auto-open saat kembali ke depan tetap bekerja
        // (lastItemStates tak diperbarui selama STOPPED).
        listCollectorJob = lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                val collectScope = this
                App.engine.items.collect { items ->
                    if (fatalErrorShown) return@collect
                    val sizeChanged = items.size != lastItems.size
                    lastItems = items
                    // Auto-open file yang baru selesai (video → player; APK → installer).
                    // Hanya saat activity di depan (STARTED, kolektor
                    // repeatOnLifecycle #2767): startActivity dari
                    // latar ditahan sistem di API 29+ /
                    // menyela aplikasi lain di API lama. Transisi selesai tetap
                    // terdeteksi saat activity kembali ke depan karena
                    // lastItemStates tidak diperbarui selama di latar.
                    if (StoragePrefs.isAutoOpenComplete(this@MainActivity) &&
                        lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
                    ) {
                        runCatching { autoOpenCompleted(items) }
                    } else if (!StoragePrefs.isAutoOpenComplete(this@MainActivity)) {
                        // Konsumsi transisi saat pref MATI (issue #1001):
                        // samakan peta state tanpa membuka apa pun, agar
                        // penyelesaian yang terjadi selama pengguna
                        // memilih tidak-auto-open tidak membuka sendiri
                        // sesudah pref dinyalakan lagi. Jalur STOPPED
                        // dengan pref menyala tidak masuk sini — tangkapan
                        // #149 saat kembali ke depan memang disengaja.
                        for (item in items) {
                            if (lastItemStates[item.id] != item.state) {
                                lastItemStates[item.id] = item.state
                            }
                        }
                    }
                    // Pangkas peta state di semua cabang (issue #1394),
                    // bukan hanya jalur autoOpenCompleted.
                    pruneLastItemStates(items)
                    runCatching {
                        // Rebuild daftar dibatasi 400ms sekali kecuali jumlah item berubah;
                        // lewati bila tak ada field tampil yang berubah.
                        val now = android.os.SystemClock.uptimeMillis()
                        val submitted = lastSubmittedItems
                        val displayChanged = submitted == null ||
                            displayFieldsChanged(submitted, items)
                        if (sizeChanged ||
                            (displayChanged && now - lastUiSubmitMs >= 400L)
                        ) {
                            lastUiSubmitMs = now
                            lastSubmittedItems = items.toList()
                            submitRows(items)
                        } else if (displayChanged &&
                            trailingSubmitJob?.isActive != true
                        ) {
                            // Tertahan jendela throttle: jadwalkan trailing edge
                            // dari snapshot terbaru (lastItems). Tanpa ini status
                            // terakhir (mis. Completed) tidak pernah tampil bila
                            // emisi engine berhenti sesudah perubahan itu (#244).
                            trailingSubmitJob = collectScope.launch {
                                delay(400L)
                                val latest = lastItems
                                val lastSubmitted = lastSubmittedItems
                                if (lastSubmitted == null ||
                                    displayFieldsChanged(
                                        lastSubmitted, latest
                                    )
                                ) {
                                    lastUiSubmitMs =
                                        android.os.SystemClock.uptimeMillis()
                                    lastSubmittedItems = latest.toList()
                                    submitRows(latest)
                                }
                            }
                        }
                        // Kosong hanya dinilai sesudah muatan awal selesai
                        // (issue #978): emisi pertama selalu daftar kosong
                        // selama parse+dekripsi antrean berjalan, dan tanpa
                        // gerbang ini emptyView berkedip palsu tiap start
                        // dingin — gerbang yang sama dengan DownloadService.
                        val showEmpty = items.isEmpty() && App.engine.isInitialLoadComplete()
                        binding.emptyView.visibility =
                            if (showEmpty) View.VISIBLE else View.GONE
                        // Empty state statis tanpa animasi pulse (penyederhanaan
                        // tampilan, permintaan owner 2026-11-08).
                        if (items.isEmpty() && !App.engine.isInitialLoadComplete() &&
                            emptyGateJob?.isActive != true
                        ) {
                            // Antrean sungguh kosong tidak memicu emisi baru
                            // saat muatan selesai (StateFlow menahan nilai
                            // yang sama), jadi penilaian ulang emptyView
                            // digantung eksplisit pada gerbang muat (#978).
                            emptyGateJob = collectScope.launch {
                                App.engine.awaitInitialLoad()
                                if (lastItems.isEmpty()) {
                                    binding.emptyView.visibility = View.VISIBLE
                                }
                            }
                        }
                        updateToolbar(items)
                    }
                }
            }
        }

        // Peringatan penyimpanan lemah (issue #1873): banner menetap
        // selama ada kredensial tersimpan plaintext — bukan toast sekali.
        // StateFlow hanya meng-emit saat nilainya berubah, jadi set
        // visibilitas di sini murah.
        weakStorageCollectorJob = lifecycleScope.launch {
            App.engine.weakCredentialStorage.collect { weak ->
                if (fatalErrorShown) return@collect
                binding.textWeakStorageWarning.visibility =
                    if (weak) View.VISIBLE else View.GONE
            }
        }

        requestPermissionsIfNeeded()
        runCatching {
            if (StoragePrefs.isBackgroundEnabled(this)) {
                App.engine.resumeInterrupted()
            }
        }
        if (StoragePrefs.isServerBackgroundEnabled(this) &&
            StoragePrefs.isServerStartAllowed(this) && !App.httpServer.isAlive
        ) {
            lifecycleScope.launch(Dispatchers.IO) {
                App.startHttpServer()
                // Mode background: pastikan service penjaga proses
                // berjalan bersama server (issue #1028).
                DownloadService.ensureRunning(this@MainActivity)
            }
        }
        // Intent peluncur diproses pada pembuatan segar; pada pembuatan
        // ulang sesudah proses mati hanya bila sidiknya berbeda dari
        // intent terakhir yang ditangani (issue #845 + #854): redeliver
        // intent lama dari record task terlewat, tetapi share BARU yang
        // tiba lewat restore task (savedInstanceState != null) tetap
        // tertangani. Instance hidup tetap lewat onNewIntent.
        val intentSig = incomingIntentSig(intent)
        val isAddShortcut =
            intent?.getBooleanExtra(EXTRA_ADD_DOWNLOAD, false) == true
        if (shouldHandleIncomingIntent(
                savedInstanceState != null, isAddShortcut, intentSig, lastIntentSig()
            )
        ) {
            handleIncomingIntent(intent)
            if (intentSig != null) storeIntentSig(intentSig)
        }
        } catch (t: Throwable) {
            // Error level-VM (memori habis, linkage rusak) jangan ditelan:
            // biarkan crash agar laporan sistem jujur; Exception biasa tetap
            // tampil ramah via showFatalError.
            if (t is VirtualMachineError || t is ThreadDeath || t is LinkageError) throw t
            showFatalError(t)
        }
    }

    @SuppressLint("SetTextI18n")
    private fun showFatalError(t: Throwable) {
        // Hentikan kolektor onCreate yang sudah jalan (issue
        // #2996) sebelum konten diganti layar fatal: emisi
        // berikutnya tak boleh auto-open/submitRows lagi.
        fatalErrorShown = true
        listCollectorJob?.cancel()
        weakStorageCollectorJob?.cancel()
        trailingSubmitJob?.cancel()
        emptyGateJob?.cancel()
        App.appendCrash(this, "onCreate", t)
        // Layar hanya menampilkan ringkasan (issue #1661): stack
        // trace penuh rentan intip bahu/screenshot — jejak
        // lengkapnya (tersensor) tetap tersimpan di crash.log.
        val summary = fatalSummary(t)
        runCatching {
            val tv = TextView(this)
            tv.setTextIsSelectable(true)
            tv.text = getString(R.string.fatal_error_message) + "\n\n" + summary
            tv.setPadding(24, 24, 24, 24)
            setContentView(tv)
        }
        runCatching {
            AlertDialog.Builder(this)
                .setTitle(R.string.fatal_error_title)
                .setMessage(summary)
                .setPositiveButton(R.string.ok, null)
                .show()
        }
    }

    /** Ringkasan satu baris exception untuk layar fatal (issue
     *  #1661): nama kelas + baris pertama pesan, tersensor dan
     *  dibatasi 160 karakter (sejajar ringkasan App.appendCrash).
     *  Baris pesan berikutnya + bingkai stack tak ikut tampil. */
    private fun fatalSummary(t: Throwable): String {
        val firstLine =
            t.message?.lineSequence()?.firstOrNull()?.trim().orEmpty()
        // Redaksi sebelum potong (issue #2691, pola #2642):
        // take(160) dulu membelah token di batas potong dan
        // fragmennya lolos pola redaksi ke layar.
        val msg = CrashLog.capRedactedLogMessage(firstLine, 160) { text ->
            ServerSecurity.redactLogTextForExport(text)
        }
        return if (msg.isEmpty()) t.javaClass.simpleName
        else "${t.javaClass.simpleName}: $msg"
    }

    /** Buka halaman remote web di browser. */
    // Enumerasi NetworkInterface di IO: di main thread men-jank 10-100ms+
    // di TV box Android 6 (pola sama seperti refreshLanIpsAsync Settings).
    private fun openRemote() {
        if (!App.httpServer.isAlive) {
            Toast.makeText(this, R.string.server_not_running_hint, Toast.LENGTH_SHORT).show()
            return
        }
        lifecycleScope.launch {
            val ip = withContext(Dispatchers.IO) {
                HttpControlServer.ipv4Addresses().firstOrNull()
            }
            // Penjaga seumur activity (pola #300, issue #1907):
            // enumerasi IP jalan di IO — pengguna bisa menekan Back
            // di tengah jalan, dan startActivity/Toast pada activity
            // yang sedang finishing melempar BadTokenException.
            if (isFinishing || isDestroyed) return@launch
            if (ip == null) {
                Toast.makeText(this@MainActivity, R.string.remote_no_url, Toast.LENGTH_SHORT).show()
                return@launch
            }
            val url = "http://$ip:${App.httpServer.listeningPort}/"
            runCatching {
                startActivity(Intent(Intent.ACTION_VIEW, url.toUri()))
            }.onFailure {
                Toast.makeText(this@MainActivity, R.string.open_remote_failed, Toast.LENGTH_SHORT).show()
            }
        }
    }


    override fun onResume() {
        super.onResume()
        // Sesi unduh update yang tertunda (rotasi/Home/kembali
        // dari installer) ditempel ulang ke layar ini (issue
        // #2630); tanpa sesi ini no-op. Layar fatal onCreate
        // tak menerima dialog update (issue #3063) dan tak
        // dicatat sebagai layar depan tujuan presentasi.
        if (!fatalErrorShown) {
            com.tasirin.httpdownloadmanager.util.UpdateFlow
                .attachPending(this)
        }
        // Setelah kembali dari halaman izin sistem: auto-aktifkan "Full access to
        // main storage" bila izin "All files access" baru saja diberikan.
        if (Permissions.syncFullAccessAfterGrant(this)) {
            runCatching { App.httpServer.invalidateFsRootsCache() }
        } else {
            // Pencabutan izin sistem di luar aplikasi tak melewati sync
            // di atas (issue #1887): buang cache root bila akses penuh
            // yang berlaku kini berbeda dari saat cache dibangun.
            runCatching { App.httpServer.invalidateFsRootsCacheIfFullAccessChanged() }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        // Layar fatal onCreate tak membuka dialog tambah dari
        // share/view intent baru (issue #3063); sidiknya tak
        // dicatat sebagai tertangani agar tak terkonsumsi
        // senyap oleh activity yang setengah terinisialisasi.
        if (fatalErrorShown) return
        handleIncomingIntent(intent)
        // Catat sebagai tertangani agar redeliver-nya lewat pembuatan
        // ulang sesudah proses mati dikenali sebagai konsumsi (issue #854).
        incomingIntentSig(intent)?.let { storeIntentSig(it) }
    }

    /** Sidik stabil isi intent peluncur yang bisa ditangani (share,
     *  view, pintasan tambah); null untuk intent yang memang no-op. */
    private fun incomingIntentSig(intent: Intent?): String? {
        if (intent == null) return null
        // Shortcut add tak punya isi pembeda (issue #2307): sidik
        // konstan persisten membuat ketukan shortcut sesudah proses
        // mati dianggap redeliver. Ia tak disidik; gerbang onCreate
        // selalu menanganinya (dialog tambah memang tujuan intent).
        if (intent.getBooleanExtra(EXTRA_ADD_DOWNLOAD, false)) return null
        val raw = when {
            intent.action == Intent.ACTION_SEND ->
                "send:" + intent.getStringExtra(Intent.EXTRA_TEXT).orEmpty()
            intent.action == Intent.ACTION_VIEW ->
                "view:" + intent.data?.toString().orEmpty()
            else -> return null
        }
        return sha256Hex(intentSigMaterial(raw))
    }

    // Sidik intent lewat StoragePrefs (issue #1076): berkas prefs
    // terpisah "main_intent" yang dibaca mentah di main thread saat
    // onCreate diganti cache prefs bersama storage_settings.
    private fun lastIntentSig(): String? = StoragePrefs.lastIntentSig(this)

    private fun storeIntentSig(sig: String) {
        StoragePrefs.storeIntentSig(this, sig)
    }

    private fun requestPermissionsIfNeeded() {
        val needed = Permissions.missingRuntime(this)
        if (needed.isNotEmpty()) permissionLauncher.launch(needed)
    }

    private fun handleIncomingIntent(intent: Intent?) {
        if (intent?.getBooleanExtra(EXTRA_ADD_DOWNLOAD, false) == true) {
            showAddDialog()
            return
        }
        if (intent == null) return
        val raw = when (intent.action) {
            Intent.ACTION_SEND -> intent.getStringExtra(Intent.EXTRA_TEXT)
            Intent.ACTION_VIEW -> intent.data?.toString()
            else -> null
        } ?: return
        if (extractUrls(raw).isEmpty()) {
            // URL tunggal melewati plafon 8192 disebut sebabnya
            // (issue #2825), bukan diam tanpa dialog.
            if (countTooLongUrls(raw) > 0) {
                Toast.makeText(
                    this, R.string.add_value_too_long, Toast.LENGTH_LONG
                ).show()
            }
            return
        }
        // Teruskan teks UTUH seperti jalur clipboard (issue #907):
        // submit dialog mengekstrak semua URL dari teks input, jadi
        // mengambil firstOrNull di sini membuang tautan ke-2 dan
        // seterusnya dari share multi-URL secara diam-diam.
        // Tanpa auto-probe (issue #1659): URL datang dari aplikasi
        // lain lewat intent eksplisit — permintaan jaringan (ekstraksi
        // sosial) tak boleh jalan sebelum pengguna bertindak di dialog;
        // probe tetap jalan saat pengguna mengedit URL (watcher).
        showAddDialog(raw, autoProbe = false)
    }

    @SuppressLint("InflateParams") // Inflate dialog dengan root null adalah pola standar.
    private fun showAddDialog(prefillUrl: String? = null, autoProbe: Boolean = true) {
        // Semua pintu dialog tambah tertutup di layar fatal
        // onCreate (issue #3063): intent baru, hasil ekstraksi,
        // dan tombol lama tak boleh menjalankan UI/engine dari
        // activity yang dinyatakan fatal.
        if (fatalErrorShown) return
        // Sheet ini Dialog polos, BUKAN AlertDialog: alertDialogTheme tak
        // pernah menjangkaunya, jadi kursor/gagang EditText di dalamnya
        // membaca colorAccent ORANYE tema induk — bertentangan dengan
        // cakupan overlay yang didokumentasikan (#1504, issue #1536).
        // Bungkus konteks dengan overlay dialog yang sama agar colorAccent
        // di sheet ikut biru primer; overlay itu hanya menetapkan
        // colorAccent dan jendela sheet diatur eksplisit di bawah, jadi
        // tampilan lain tidak berubah. Inflate wajib dari konteks bungkus
        // ini juga — inflate dari inflater activity memakai tema induk.
        val dialogContext =
            ContextThemeWrapper(this, R.style.Theme_HttpDownloadManager_AlertDialog)
        val view = LayoutInflater.from(dialogContext)
            .inflate(R.layout.dialog_add_download, null)
        // Plafon tinggi guliran dialog (issue #2481): ScrollView
        // wrap_content mengukur isi penuhnya, jadi tanpa plafon sheet
        // tetap meluber keluar layar sesudah Advanced dibuka.
        // Plafon = 92% tinggi layar dikurangi chrome tetap (handle +
        // judul + baris tombol terpaku); isi yang lebih pendek dari
        // plafon memakai tinggi aslinya, jadi sheet tertutup tidak
        // ikut memanjang. Tinggi isi di dalam ScrollView selalu
        // penuh (diukur tak terbatas), jadi listener ini stabil:
        // memasang tinggi ScrollView tak mengubah tinggi isinya.
        val addScroll = view.findViewById<ScrollView>(R.id.add_download_scroll)
        val addScrollContent = view.findViewById<View>(R.id.add_download_scroll_content)
        addScrollContent.addOnLayoutChangeListener { _, _, top, _, bottom, _, _, _, _ ->
            // Plafon dihitung ulang tiap layout (issue #2511):
            // activity tidak dibuat ulang saat rotasi (configChanges),
            // jadi plafon yang dihitung sekali saat dialog dibuka
            // basi sesudah portrait diputar ke landscape dan sheet
            // kembali meluber. Listener menembak lagi saat batas isi
            // berubah karena rotasi, dan resources saat itu sudah
            // memuat tinggi layar yang baru.
            val addScrollCap = (
                (resources.displayMetrics.heightPixels * 0.92f).toInt() - dp(132)
                ).coerceAtLeast(dp(160))
            val target = minOf(bottom - top, addScrollCap)
            if (target > 0 && addScroll.layoutParams.height != target) {
                addScroll.layoutParams.height = target
                addScroll.requestLayout()
            }
        }
        val urlInput = view.findViewById<EditText>(R.id.input_url)
        // Teks masuk berplafon sebelum masuk EditText (issue
        // #2764): share/clipboard raksasa tak di-layout utuh;
        // plafon sama dengan pindai extractUrls, jadi tak ada
        // URL yang hilang dari yang memang akan diekstrak.
        if (!prefillUrl.isNullOrBlank()) {
            urlInput.setText(capIncomingText(prefillUrl))
        }
        val nameInput = view.findViewById<EditText>(R.id.input_name)
        val usernameInput = view.findViewById<EditText>(R.id.input_username)
        val passwordInput = view.findViewById<EditText>(R.id.input_password)
        val headersInput = view.findViewById<EditText>(R.id.input_headers)
        val checksumInput = view.findViewById<EditText>(R.id.input_checksum)
        val mirrorInput = view.findViewById<EditText>(R.id.input_mirrors)
        val btnPasteUrl = view.findViewById<Button>(R.id.btn_paste_url)
        val btnWebExtract = view.findViewById<Button>(R.id.btn_web_extract)
        val platformBadge = view.findViewById<TextView>(R.id.text_social_platform)
        val socialQualitySection = view.findViewById<View>(R.id.social_quality_section)
        val socialQualitySpinner = view.findViewById<Spinner>(R.id.spinner_social_quality)
        val socialCarouselSection = view.findViewById<View>(R.id.social_carousel_section)
        val socialCarouselSpinner = view.findViewById<Spinner>(R.id.spinner_social_carousel)
        val speedKbps = SpeedOptions.SPEED_KBPS
        val spinnerSpeedPer = view.findViewById<Spinner>(R.id.spinner_speed_limit_per)
        setupSpinner(
            this,
            spinnerSpeedPer,
            resources.getStringArray(R.array.speed_limit_per_options).toList()
        )
        val priorityValues = PRIORITY_VALUES
        val spinnerPriority = view.findViewById<Spinner>(R.id.spinner_priority)
        setupSpinner(
            this,
            spinnerPriority,
            resources.getStringArray(R.array.priority_options).toList()
        )
        spinnerPriority.setSelection(1)

        // Tombol Paste: isi URL dari clipboard tanpa perlu keluar dialog.
        btnPasteUrl.setOnClickListener {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            val text = cm?.primaryClip?.takeIf { it.itemCount > 0 }
                ?.getItemAt(0)?.text?.toString()?.trim().orEmpty()
            if (text.isEmpty()) {
                Toast.makeText(this, R.string.clipboard_empty, Toast.LENGTH_SHORT).show()
            } else {
                urlInput.setText(capIncomingText(text))
                urlInput.setSelection(urlInput.text.length)
            }
        }

        /* Advanced options toggle (accordion dengan chevron berputar) */
        val advancedToggle = view.findViewById<View>(R.id.advanced_toggle)
        val advancedChevron = view.findViewById<ImageView>(R.id.advanced_chevron)
        val advancedSection = view.findViewById<View>(R.id.advanced_section)
        advancedToggle.setOnClickListener {
            val expanded = !advancedSection.isVisible
            advancedSection.isVisible = expanded
            // Status buka/tutup diumumkan ke aksesibilitas (issue
            // #2483): chevron tak berlabel, jadi tanpa ini pengguna
            // pembaca layar tak tahu seksi sedang terbuka atau tidak.
            advancedToggle.contentDescription = getString(
                if (expanded) R.string.advanced_options_expanded
                else R.string.advanced_options_collapsed
            )
            // Chevron berputar mengikuti status buka/tutup.
            advancedChevron.animate().rotation(if (expanded) 180f else 0f).setDuration(200).start()
        }

        // Deteksi link media sosial → tampilkan pemilihan resolusi.
        // YouTube memakai daftar resolusi tetap (1080/720/480/360/240);
        // platform lain memakai kualitas hasil ekstraksi (HD/SD/Photo, dst).
        var socialOptions: List<SocialMediaExtractor.Result> = emptyList()
        var socialVideoOptions: List<SocialMediaExtractor.Result> = emptyList()
        var socialPhotoOptions: List<SocialMediaExtractor.Result> = emptyList()
        var socialYoutubeHeights: IntArray = intArrayOf()
        // URL pemilik opsi sosial yang sedang tampil (issue #502):
        // pilihan sosial hanya boleh dihormati submitDownload bila
        // pemiliknya sama dengan URL yang tertulis di field saat itu.
        var socialProbedUrl: String = ""
        // Cookie sesi WebExtract untuk unduhan dialog ini (issue
        // #1662): disimpan terpisah dari kolom headers agar tak
        // tampil polos; digabung saat submit (lihat bawah).
        var webExtractCookies: String = ""
        // URL video pemilik cookie di atas (issue #2269): cookie
        // hanya boleh digabung untuk target ber-host sama persis.
        var webExtractCookieUrl: String = ""
        var socialJob: Job? = null
        var socialDebounce: Job? = null
        // Memo hasil probe per URL (issue #1473): URL yang sama dalam
        // satu sesi dialog tak diekstrak ulang dari jaringan hanya
        // karena kolom URL disunting lalu kembali seperti semula.
        var socialProbeMemo: Pair<String, List<SocialMediaExtractor.Result>>? = null
        // URL pemilik label yang SEDANG tampil di tiap spinner sosial +
        // memo POSISI terpilih per URL: setupSpinner memasang adapter
        // baru yang me-reset pilihan ke Default, jadi sebelum adapter
        // diganti pilihan lama dicatat per URL pemiliknya dan dipulihkan
        // bila label untuk URL itu dipasang lagi (issue #1473). Memo
        // menyimpan posisi, BUKAN teks label (issue #1485): submit
        // membaca posisi, dan label kualitas bisa ganda dalam satu
        // daftar (mis. dua rendisi berlabel sama) — pemulihan berbasis
        // label menemukan kecocokan pertama dan memindahkan pilihan
        // pengguna ke kandidat lain secara diam-diam. URL yang belum
        // pernah dipilih mulai dari Default seperti biasa.
        var socialQualityShownUrl: String = ""
        var socialCarouselShownUrl: String = ""
        val socialQualitySelMemo = mutableMapOf<String, Int>()
        val socialCarouselSelMemo = mutableMapOf<String, Int>()
        fun setupQualitySpinner(labels: List<String>, target: String) {
            if (socialQualityShownUrl.isNotEmpty()) {
                socialQualitySelMemo[socialQualityShownUrl] =
                    socialQualitySpinner.selectedItemPosition
            }
            setupSpinner(this@MainActivity, socialQualitySpinner, labels)
            socialQualityShownUrl = target
            val idx = spinnerRestoreIndex(socialQualitySelMemo[target], labels.size)
            if (idx >= 0) socialQualitySpinner.setSelection(idx)
        }
        fun setupCarouselSpinner(labels: List<String>, target: String) {
            if (socialCarouselShownUrl.isNotEmpty()) {
                socialCarouselSelMemo[socialCarouselShownUrl] =
                    socialCarouselSpinner.selectedItemPosition
            }
            setupSpinner(this@MainActivity, socialCarouselSpinner, labels)
            socialCarouselShownUrl = target
            val idx = spinnerRestoreIndex(socialCarouselSelMemo[target], labels.size)
            if (idx >= 0) socialCarouselSpinner.setSelection(idx)
        }
        // Terapkan hasil probe ke state + spinner (dipakai jalur jaringan
        // dan jalur memo): pisahkan opsi video/foto, tampilkan section
        // yang relevan. Pilihan spinner dipulihkan helper di atas.
        fun applySocialProbeResult(probeTarget: String, options: List<SocialMediaExtractor.Result>) {
            socialOptions = options
            socialProbedUrl = probeTarget
            // Pisahkan opsi video dan foto
            socialVideoOptions = options.filter { it.mimeType.startsWith("video") }
            socialPhotoOptions = options.filter { it.mimeType.startsWith("image") }
            val hasVideo = socialVideoOptions.isNotEmpty()
            val hasPhotos = socialPhotoOptions.isNotEmpty()
            socialQualitySection.isVisible = false
            socialCarouselSection.isVisible = false
            if (!hasVideo && !hasPhotos) {
                platformBadge.isVisible = false
                return
            }
            // Section kualitas video
            if (hasVideo) {
                val labels = listOf(getString(R.string.social_quality_default)) +
                    socialVideoOptions.map { opt ->
                        if (opt.quality.isBlank()) {
                            opt.mimeType.takeIf { it.isNotBlank() } ?: "Video"
                        } else {
                            opt.quality
                        }
                    }
                setupQualitySpinner(labels, probeTarget)
                socialQualitySection.isVisible = true
            }
            // Section pemilihan foto carousel
            if (hasPhotos) {
                val photoLabels = if (socialPhotoOptions.size > 1) {
                    listOf(getString(R.string.social_carousel_all, socialPhotoOptions.size)) +
                        socialPhotoOptions.mapIndexed { i, opt ->
                            val label = opt.quality.takeIf { it.isNotBlank() }
                                ?: opt.mimeType.takeIf { it.isNotBlank() }
                                ?: "Photo"
                            "${i + 1}. $label"
                        }
                } else {
                    listOf(getString(R.string.social_quality_default)) +
                        socialPhotoOptions.map { opt ->
                            opt.quality.takeIf { it.isNotBlank() }
                                ?: opt.mimeType.takeIf { it.isNotBlank() }
                                ?: "Photo"
                        }
                }
                setupCarouselSpinner(photoLabels, probeTarget)
                socialCarouselSection.isVisible = true
            }
        }
        fun platformLabelFrom(url: String): String {
            val host = runCatching { url.toUri().host.orEmpty() }.getOrDefault("").lowercase(Locale.ROOT)
            fun matches(vararg domains: String): Boolean =
                domains.any { d -> host == d || host.endsWith(".$d") }
            return when {
                matches("youtube.com", "youtu.be") ->
                    getString(R.string.platform_youtube)
                matches("tiktok.com", "douyin.com") ->
                    getString(R.string.platform_tiktok)
                matches("instagram.com", "instagr.am") ->
                    getString(R.string.platform_instagram)
                matches("drive.google.com") ->
                    getString(R.string.platform_gdrive)
                matches("facebook.com", "fb.watch") ->
                    getString(R.string.platform_facebook)
                matches("twitter.com", "x.com") ->
                    getString(R.string.platform_x)
                matches("xvideos.com") ->
                    getString(R.string.platform_xvideos)
                matches("pornhub.com", "pornhubpremium.com") ->
                    getString(R.string.platform_pornhub)
                matches("xnxx.com", "xnxxvideos.me") ->
                    getString(R.string.platform_xnxx)
                matches("hentaihaven.xxx") -> // audit-ignore: maintenance_marker (nama domain resmi situs, bukan marker)
                    getString(R.string.platform_hentaihaven)
                else -> getString(R.string.platform_social)
            }
        }
        fun setPlatformBadge(url: String?) {
            if (url.isNullOrBlank()) {
                platformBadge.isVisible = false
                return
            }
            platformBadge.isVisible = true
            platformBadge.text = getString(R.string.platform_detected, platformLabelFrom(url))
        }
        // Didefinisikan dulu: local fun tidak bisa forward-reference.
        fun probeSocialNow() {
            socialJob?.cancel()
            val allUrls = urlInput.text?.toString().orEmpty()
            val foundUrls = extractUrls(allUrls)
            // Batch multi-URL: opsi kualitas/audio hanya milik URL pertama bila
            // di-probe, sehingga spinner menyesatkan untuk URL ke-2 dst.
            // Sembunyikan semua section sosial agar tiap URL memakai default.
            if (foundUrls.size > 1) {
                socialJob = null
                socialOptions = emptyList()
                socialVideoOptions = emptyList()
                socialPhotoOptions = emptyList()
                socialYoutubeHeights = intArrayOf()
                socialQualitySection.isVisible = false
                socialCarouselSection.isVisible = false
                platformBadge.isVisible = false
                btnWebExtract.isVisible = false
                return
            }
            val target = foundUrls.firstOrNull().orEmpty()
            val isSocial = target.isNotEmpty() && SocialMediaExtractor.isSocialMediaUrl(target)
            if (!isSocial) {
                socialJob = null
                socialOptions = emptyList()
                socialVideoOptions = emptyList()
                socialPhotoOptions = emptyList()
                socialYoutubeHeights = intArrayOf()
                socialQualitySection.isVisible = false
                socialCarouselSection.isVisible = false
                platformBadge.isVisible = false
                btnWebExtract.isVisible = false
                return
            }
            setPlatformBadge(target)
            btnWebExtract.isVisible = SocialMediaExtractor.isHentaiHavenUrl(target)
            if (SocialMediaExtractor.isHentaiHavenUrl(target)) {
                // Fetch server pasti 403 (Cloudflare): jangan buang waktu probe,
                // pengguna mengekstrak lewat tombol browser di atas.
                socialJob = null
                socialOptions = emptyList()
                socialVideoOptions = emptyList()
                socialPhotoOptions = emptyList()
                socialYoutubeHeights = intArrayOf()
                socialQualitySection.isVisible = false
                socialCarouselSection.isVisible = false
                return
            }
            // Berbasis host (issue #839, saudara #818/#828): substring
            // atas URL utuh salah memberi picker YouTube ke tautan
            // sosmed lain yang query-nya memuat youtube.com/.
            val isYoutube = SocialMediaExtractor.isYouTubeUrl(target)
            if (isYoutube) {
                socialOptions = emptyList()
                socialVideoOptions = emptyList()
                socialPhotoOptions = emptyList()
                socialYoutubeHeights = intArrayOf(1080, 720, 480, 360, 240)
                socialProbedUrl = target
                val labels = listOf(getString(R.string.social_quality_default)) +
                    socialYoutubeHeights.map { "${it}p" }
                setupQualitySpinner(labels, target)
                socialQualitySection.isVisible = true
                socialCarouselSection.isVisible = false
                socialJob = null
                return
            }
            // Memo (issue #1473): URL ini sudah pernah diekstrak dalam
            // sesi dialog ini — terapkan hasil simpanan, jangan tembak
            // jaringan lagi. Pilihan spinner ikut dipulihkan helper.
            val memo = socialProbeMemo
            if (memo != null && memo.first == target) {
                socialJob = null
                socialYoutubeHeights = intArrayOf()
                applySocialProbeResult(target, memo.second)
                return
            }
            socialYoutubeHeights = intArrayOf()
            // Opsi URL sebelumnya dibersihkan SEKARANG, bukan saat hasil
            // probe tiba (issue #502): membiarkannya selama ekstraksi
            // berjalan (bisa lama) membuat submitDownload menghormati
            // opsi basi milik URL lama dan konten yang salah terunduh
            // diam-diam.
            socialOptions = emptyList()
            socialVideoOptions = emptyList()
            socialPhotoOptions = emptyList()
            socialProbedUrl = ""
            socialQualitySection.isVisible = false
            socialCarouselSection.isVisible = false
            socialJob = lifecycleScope.launch {
                val probeTarget = target
                val options = withContext(Dispatchers.IO) {
                    runCatching { SocialMediaExtractor.extractAll(target) }.getOrElse { emptyList() }
                }
                if (socialJob !== coroutineContext[Job] ||
                    extractUrls(urlInput.text?.toString().orEmpty()).firstOrNull() != probeTarget
                ) return@launch
                // Memo hanya untuk hasil TAK KOSONG (issue #1502):
                // hasil kosong/gagal yang ikut ter-memo mengunci URL
                // ini seumur dialog — jaringan yang pulih sesudahnya
                // tak pernah dicoba ulang tanpa tutup-buka dialog.
                if (options.isNotEmpty()) {
                    socialProbeMemo = probeTarget to options
                }
                applySocialProbeResult(probeTarget, options)
            }
        }
        fun probeSocialQuality() {
            // Tunda 450ms per ketikan: mengetik URL tidak menembakkan
            // ekstraksi jaringan berkali-kali (tiap ekstraksi bisa s.d. 25 dtk).
            socialDebounce?.cancel()
            socialDebounce = lifecycleScope.launch {
                delay(450)
                probeSocialNow()
            }
        }
        val socialWatcher = object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {
                probeSocialQuality()
            }
            override fun afterTextChanged(s: Editable?) {}
        }
        // Deteksi kualitas hanya bergantung pada URL; watcher di field lain
        // (username/password/headers) tidak perlu karena tiap ketikan di sana
        // akan membatalkan & memulai ulang ekstraksi jaringan tanpa mengubah URL.
        urlInput.addTextChangedListener(socialWatcher)
        // Probe awal hanya bila dialog dibuka dari aksi pengguna di
        // dalam aplikasi (issue #1659): dialog dari intent eksternal
        // (autoProbe=false) tidak menembak jaringan sebelum pengguna
        // mengedit URL — watcher di atas tetap mem-probe tiap editan.
        // Permukaan UI non-jaringan tetap ditampilkan (issue #2305):
        // badge platform + tombol Web Extract adalah penilaian lokal
        // atas URL, bukan probe — tanpa ini dialog share tak pernah
        // menawarkan jalan ekstraksi sampai URL diedit.
        if (autoProbe) {
            probeSocialQuality()
        } else {
            val foundUrls = extractUrls(urlInput.text?.toString().orEmpty())
            val target = foundUrls.firstOrNull().orEmpty()
            if (foundUrls.size == 1 &&
                SocialMediaExtractor.isSocialMediaUrl(target)
            ) {
                setPlatformBadge(target)
                btnWebExtract.isVisible =
                    SocialMediaExtractor.isHentaiHavenUrl(target)
            }
        }

        // Jumlah mirror dicap (issue #2233): tempelan ratusan URL ke
        // kolom Mirrors dipangkas ke 16 pertama — produsen dialog
        // native tanpa batas; admission + decode memangkas sisanya
        // bila ada jalur lain yang lolos.
        fun parseMirrors(): List<String> =
            extractUrls(mirrorInput.text?.toString()?.trim().orEmpty())
                .take(DownloadItemCodec.MAX_MIRRORS_PER_ITEM)

        // Penolakan admission dari dialog ini (issue #1960): dihitung
        // di sini agar submitDownload bisa memberi tahu pengguna dengan
        // Toast, bukan menutup dialog diam-diam saat URL-nya duplikat
        // atau antrean sudah penuh.
        var duplicateRejected = 0
        var queueFullRejected = 0
        var checksumRejected = 0
        var invalidUrlRejected = 0
        var blockedHostRejected = 0
        var valueTooLongRejected = 0
        var queueLoadingRejected = 0
        var addedCount = 0

        /** Catat hasil addDownloadDetailed: sukses mengembalikan id,
         *  penolakan dihitung menurut alasannya. */
        fun noteResult(result: AddDownloadResult): String = when (result) {
            is AddDownloadResult.Added -> {
                addedCount++
                result.id
            }
            is AddDownloadResult.Rejected -> {
                // Semua alasan dihitung (issue #2512): INVALID_URL,
                // BLOCKED_HOST, dan VALUE_TOO_LONG sebelumnya jatuh
                // ke else senyap sehingga dialog tertutup, isian
                // hilang, dan pengguna tak tahu unduhannya tidak
                // masuk antrean. When tanpa else agar alasan baru
                // di enum memaksa cabang toast-nya sekalian.
                when (result.reason) {
                    AddRejection.DUPLICATE -> duplicateRejected++
                    AddRejection.QUEUE_FULL -> queueFullRejected++
                    AddRejection.INVALID_CHECKSUM -> checksumRejected++
                    AddRejection.INVALID_URL -> invalidUrlRejected++
                    AddRejection.BLOCKED_HOST -> blockedHostRejected++
                    AddRejection.VALUE_TOO_LONG -> valueTooLongRejected++
                    AddRejection.QUEUE_LOADING -> queueLoadingRejected++
                }
                ""
            }
        }

        fun addYoutubeWithHeight(
            urls: List<String>,
            height: Int,
            name: String,
            username: String,
            password: String,
            headers: String,
            perSpeed: Int,
            priority: Int,
            checksum: String,
            mirrors: List<String>
        ) {
            urls.forEachIndexed { index, url ->
                noteResult(
                    App.engine.addDownloadDetailed(
                        url = url,
                        fileName = if (index == 0) name else null,
                        username = username,
                        password = password,
                        headers = headers,
                        speedLimitKbps = perSpeed,
                        priority = priority,
                        checksum = if (index == 0) checksum else "",
                        mirrors = if (index == 0) mirrors else emptyList(),
                        preferredHeight = height
                    )
                )
            }
        }

        fun addAll(
            urls: List<String>,
            name: String,
            username: String,
            password: String,
            headersUntuk: (String) -> String,
            perSpeed: Int,
            priority: Int,
            checksum: String,
            mirrors: List<String>
        ) {
            urls.forEachIndexed { index, url ->
                noteResult(
                    App.engine.addDownloadDetailed(
                        url = url,
                        fileName = if (index == 0) name else null,
                        username = username,
                        password = password,
                        headers = headersUntuk(url),
                        speedLimitKbps = perSpeed,
                        priority = priority,
                        checksum = if (index == 0) checksum else "",
                        mirrors = if (index == 0) mirrors else emptyList()
                    )
                )
            }
        }

        // Unduh banyak episode HentaiHaven sekaligus: tiap episode diekstrak
        // berurutan lewat browser dalam aplikasi, lalu langsung diantrekan.
        fun runEpisodeBatch(
            remaining: ArrayDeque<SocialMediaExtractor.EpisodeLink>,
            total: Int,
            added: Int
        ) {
            val next = remaining.removeFirstOrNull()
            if (next == null) {
                Toast.makeText(
                    this,
                    resources.getQuantityString(R.plurals.batch_episodes_added, added, added, total),
                    Toast.LENGTH_LONG
                ).show()
                // Batch selesai: kembalikan handler default agar ketukan tombol
                // ekstrak berikutnya tetap mengisi form, bukan handler basi.
                onWebExtractResult = fallbackWebExtractHandler
                return
            }
            // Episode dari DOM halaman tontonan menunjuk host literal
            // berbahaya (issue #2012): lewati TANPA meluncurkan
            // WebExtract — gerbang onCreate di sana memang menolaknya,
            // tetapi penolakan itu membatalkan (RESULT_CANCELED) dan
            // menggugurkan seluruh batch; satu link jahat tak boleh
            // mematikan episode sah sesudahnya. Murni (tanpa DNS).
            if (isBlockedLiteralHost(urlHostOf(next.url))) {
                Toast.makeText(this, R.string.batch_episodes_skipped, Toast.LENGTH_SHORT).show()
                runEpisodeBatch(remaining, total, added)
                return
            }
            Toast.makeText(
                this,
                getString(R.string.batch_episodes_progress, total - remaining.size, total),
                Toast.LENGTH_SHORT
            ).show()
            onWebExtractResult = { data ->
                val video = data?.getStringExtra(WebExtractActivity.EXTRA_VIDEO_URL).orEmpty()
                var count = added
                if (video.startsWith("http")) {
                    val cookies = data?.getStringExtra(WebExtractActivity.EXTRA_COOKIES).orEmpty()
                    val referer = data?.getStringExtra(WebExtractActivity.EXTRA_WATCH_URL).orEmpty()
                    // Kredensial tontonan hanya ke host video yang sama
                    // persis dengan situs tontonan (issue #1651).
                    val headers = buildString {
                        if (SocialMediaExtractor.watchCredentialsAllowed(video, referer)) {
                            if (cookies.isNotBlank()) append("Cookie: ").append(cookies)
                            if (referer.isNotBlank()) {
                                if (isNotEmpty()) append("\n")
                                append("Referer: ").append(referer)
                            }
                        }
                    }
                    val epTitle = data?.getStringExtra(WebExtractActivity.EXTRA_TITLE)
                        ?.substringBefore(" - ").orEmpty().trim().let { FileNames.take(it, 80) }
                    val fileName: String? =
                        epTitle.takeIf { it.isNotBlank() } ?: next.title.takeIf { it.isNotBlank() }
                    // Hanya yang lolos admission dihitung (issue
                    // #2306); penolakan dilaporkan sebagai dilewati.
                    val result = App.engine.addDownloadDetailed(
                        url = video, fileName = fileName, headers = headers
                    )
                    if (result is AddDownloadResult.Added) {
                        count++
                    } else {
                        Toast.makeText(
                            this, R.string.batch_episodes_skipped, Toast.LENGTH_SHORT
                        ).show()
                    }
                } else {
                    Toast.makeText(this, R.string.batch_episodes_skipped, Toast.LENGTH_SHORT).show()
                }
                runEpisodeBatch(remaining, total, count)
            }
            webExtractLauncher.launch(
                Intent(this, WebExtractActivity::class.java)
                    .putExtra(WebExtractActivity.EXTRA_URL, next.url)
            )
        }
        fun offerEpisodeBatch(
            episodes: List<SocialMediaExtractor.EpisodeLink>,
            allowSingle: Boolean
        ) {
            AlertDialog.Builder(this)
                .setTitle(R.string.batch_episodes_title)
                .setMessage(resources.getQuantityString(R.plurals.batch_episodes_message, episodes.size, episodes.size))
                .setPositiveButton(R.string.batch_episodes_all) { _, _ ->
                    runEpisodeBatch(ArrayDeque(episodes), episodes.size, 0)
                }
                .setNegativeButton(
                    if (allowSingle) R.string.batch_episodes_single else android.R.string.cancel,
                    null
                )
                .show()
        }
        // Situs anti-bot (HentaiHaven): ambil video lewat browser dalam
        // aplikasi, lalu isi URL + cookie ke form agar engine unduh langsung.
        val myExtractHandler: (Intent?) -> Unit = { data ->
            val videoUrl = data?.getStringExtra(WebExtractActivity.EXTRA_VIDEO_URL).orEmpty()
            val watch = data?.getStringExtra(WebExtractActivity.EXTRA_WATCH_URL).orEmpty()
            val episodes = SocialMediaExtractor.parseEpisodeLinks(
                data?.getStringExtra(WebExtractActivity.EXTRA_EPISODES_JSON).orEmpty(),
                watch
            )
            if (videoUrl.isBlank() && episodes.isEmpty()) {
                Toast.makeText(this, R.string.web_extract_failed, Toast.LENGTH_LONG).show()
            } else {
                if (videoUrl.isNotBlank()) {
                    urlInput.setText(videoUrl)
                    urlInput.setSelection(videoUrl.length)
                    val cookies = data?.getStringExtra(WebExtractActivity.EXTRA_COOKIES).orEmpty()
                    // Kredensial tontonan hanya ke host video yang sama
                    // persis dengan situs tontonan (issue #1651).
                    if (SocialMediaExtractor.watchCredentialsAllowed(videoUrl, watch)) {
                        // Cookie sesi disimpan, BUKAN ditempel ke kolom
                        // (issue #1662): cookie adalah kredensial login
                        // situs — tak boleh tampil polos di layar / bisa
                        // disalin utuh. Nilainya digabung ke headers
                        // saat submit (pola yang sama dengan cookie opsi
                        // sosial). Ekstraksi ulang mengganti simpanan
                        // dengan cookie sesi terbaru.
                        if (cookies.isNotBlank()) {
                            webExtractCookies = cookies
                            webExtractCookieUrl = videoUrl
                        }
                        // Referer bukan kredensial: tetap tampil di kolom.
                        if (watch.isNotBlank()) {
                            val refererLine = "Referer: $watch"
                            val cur = headersInput.text?.toString().orEmpty()
                            headersInput.setText(
                                if (cur.isBlank()) refererLine else cur + "\n" + refererLine
                            )
                        }
                    }
                    val title = data?.getStringExtra(WebExtractActivity.EXTRA_TITLE)
                        ?.substringBefore(" - ").orEmpty().trim().let { FileNames.take(it, 80) }
                    if (nameInput.text?.toString().isNullOrBlank() && title.isNotBlank()) {
                        nameInput.setText(title)
                    }
                    Toast.makeText(this, R.string.web_extract_done, Toast.LENGTH_LONG).show()
                    // URL hasil ekstraksi adalah CDN langsung (bukan sosial):
                    // samakan tampilan seperti cabang non-sosial probeSocialNow.
                    socialOptions = emptyList()
                    socialVideoOptions = emptyList()
                    socialPhotoOptions = emptyList()
                    socialYoutubeHeights = intArrayOf()
                    socialQualitySection.isVisible = false
                    socialCarouselSection.isVisible = false
                    platformBadge.isVisible = false
                    btnWebExtract.isVisible = false
                }
                if (episodes.isNotEmpty()) {
                    offerEpisodeBatch(episodes, videoUrl.isNotBlank())
                }
            }
        }
        // Handler aktif yang bukan handler form pemiliknya = lambda batch
        // yang sedang berjalan di dialog bawah: simpan agar penutupan
        // dialog ini memulihkannya, bukan membuangnya (#224). Didorong ke
        // tumpukan agar batch yang sudah tergeser di tingkat bawah tidak
        // tertimpa (#258).
        val activeBefore = onWebExtractResult
        val fallbackBefore = fallbackWebExtractHandler
        if (activeBefore != null && fallbackBefore != null &&
            activeBefore !== fallbackBefore
        ) {
            displacedExtractStack.add(activeBefore to fallbackBefore)
        }
        webExtractHandlerStack.add(myExtractHandler)
        onWebExtractResult = myExtractHandler
        fallbackWebExtractHandler = myExtractHandler
        btnWebExtract.setOnClickListener {
            val target = extractUrls(urlInput.text?.toString().orEmpty()).firstOrNull().orEmpty()
            if (target.isBlank()) {
                Toast.makeText(this, R.string.invalid_url, Toast.LENGTH_SHORT).show()
            } else {
                webExtractLauncher.launch(
                    Intent(this, WebExtractActivity::class.java)
                        .putExtra(WebExtractActivity.EXTRA_URL, target)
                )
            }
        }
        // Dialog bottom-sheet: tanpa title bar AlertDialog, tombol ada di layout.
        val dialog = Dialog(dialogContext)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.setContentView(view)
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setLayout(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.WRAP_CONTENT
            )
            setGravity(Gravity.BOTTOM)
        }
        fun submitDownload() {
            val urlText = urlInput.text?.toString()?.trim().orEmpty()
            val urls = extractUrls(urlText)
            // URL melewati plafon 8192 dihitung + disebut
            // (issue #2825), sejajar penolakan admission lain:
            // dulu URL tunggal raksasa disebut invalid dan URL
            // raksasa di batch hilang senyap.
            val tooLongUrls = countTooLongUrls(urlText) +
                countTooLongUrls(
                    mirrorInput.text?.toString()?.trim().orEmpty()
                )
            if (urls.isEmpty()) {
                Toast.makeText(
                    this,
                    if (tooLongUrls > 0) R.string.add_value_too_long
                    else R.string.invalid_url,
                    Toast.LENGTH_SHORT
                ).show()
                return
            }
            // Penghitung per-submit (issue #2512): dialog bisa tetap
            // terbuka sesudah penolakan total, jadi sisa hitungan
            // submit sebelumnya tak boleh ikut dilaporkan lagi.
            duplicateRejected = 0
            queueFullRejected = 0
            checksumRejected = 0
            invalidUrlRejected = 0
            blockedHostRejected = 0
            valueTooLongRejected = 0
            queueLoadingRejected = 0
            addedCount = 0
            // Media sosial: pakai opsi yang dipilih dari spinner, HANYA
            // bila opsi itu milik URL yang tertulis saat ini (issue
            // #502). Tanpa gerbang pemilik ini, opsi basi URL sebelumnya
            // yang masih tampil (probe baru berjalan / debounce belum
            // menembak) mengunduh konten yang salah secara diam-diam.
            val socialMilikUrlIni = socialProbedUrl.isNotEmpty() &&
                socialProbedUrl == urls.firstOrNull()
            val socialSel = socialQualitySpinner.selectedItemPosition
            val selectedVideoOption = if (
                socialMilikUrlIni &&
                socialQualitySection.isVisible &&
                socialVideoOptions.isNotEmpty() &&
                socialSel in 1..socialVideoOptions.size
            ) socialVideoOptions[socialSel - 1] else null
            val selectedYtHeight = if (
                socialMilikUrlIni &&
                socialQualitySection.isVisible &&
                socialYoutubeHeights.isNotEmpty() &&
                socialSel in 1..socialYoutubeHeights.size
            ) socialYoutubeHeights[socialSel - 1] else 0
            val carouselSel = socialCarouselSpinner.selectedItemPosition
            // Pilihan video eksplisit menang atas default "All": tanpa ini,
            // konten campuran (video + foto) selalu mengunduh foto saja dan
            // kualitas video yang dipilih user diabaikan diam-diam.
            val carouselAll = socialMilikUrlIni &&
                socialCarouselSection.isVisible &&
                socialPhotoOptions.size > 1 && carouselSel == 0 &&
                selectedVideoOption == null
            val selectedPhotoOption = if (
                socialMilikUrlIni &&
                socialCarouselSection.isVisible &&
                socialPhotoOptions.isNotEmpty() &&
                carouselSel in 1..socialPhotoOptions.size
            ) socialPhotoOptions[carouselSel - 1] else null
            val selectedOption = if (carouselAll) null else (selectedPhotoOption ?: selectedVideoOption)
            val name = nameInput.text?.toString()?.trim().orEmpty()
            val username = usernameInput.text?.toString()?.trim().orEmpty()
            // Password TIDAK di-trim (issue #2485): spasi di awal/akhir
            // bisa bagian sah kredensial hasil tempel dari pengelola
            // password; membuangnya mengubah rahasia persis itu dan
            // autentikasi gagal tanpa petunjuk sebabnya.
            val password = passwordInput.text?.toString().orEmpty()
            // Cookie WebExtract digabung di sini (issue #1662):
            // nilainya disimpan terpisah dari kolom (bukan ditempel
            // polos) dan baru digabung saat submit — satu corong
            // untuk keempat cabang submit di bawah (YouTube,
            // carousel, opsi sosial, addAll). Cabang opsi sosial
            // menggabung lagi cookie opsi di atasnya; pasangan yang
            // sudah ada tak digandakan (mergeCookiesIntoHeaders).
            val headersDasar = headersInput.text?.toString()?.trim().orEmpty()
            // (issue #2269) Cookie sesi hanya untuk target ber-host
            // sama persis dengan video asal ekstraksi; URL yang
            // diganti/ditambah host lain tak ikut membawanya.
            fun headersUntuk(targetUrl: String): String =
                if (webExtractCookies.isNotBlank() &&
                    SocialMediaExtractor.watchCredentialsAllowed(targetUrl, webExtractCookieUrl)
                ) {
                    SocialMediaExtractor.mergeCookiesIntoHeaders(headersDasar, webExtractCookies)
                } else {
                    headersDasar
                }
            val headers = if (urls.all {
                    SocialMediaExtractor.watchCredentialsAllowed(it, webExtractCookieUrl)
                }
            ) headersUntuk(urls.first()) else headersDasar
            val checksum = checksumInput.text?.toString()?.trim().orEmpty()
            // Guard indeks: jumlah opsi spinner berasal dari resources yang bisa
            // berubah tanpa ikut mengubah konstanta (pola showLimitPriorityDialog).
            val speedPos = spinnerSpeedPer.selectedItemPosition
            val perSpeed = if (speedPos in speedKbps.indices) speedKbps[speedPos] else 0
            val prioPos = spinnerPriority.selectedItemPosition
            val priority = if (prioPos in priorityValues.indices) priorityValues[prioPos] else 0
            if (selectedYtHeight > 0) {
                addYoutubeWithHeight(
                    urls = urls,
                    height = selectedYtHeight,
                    name = name,
                    username = username,
                    password = password,
                    headers = headers,
                    perSpeed = perSpeed,
                    priority = priority,
                    checksum = checksum,
                    mirrors = parseMirrors()
                )
            } else if (carouselAll && socialPhotoOptions.isNotEmpty()) {
                // Download semua foto carousel sekaligus
                socialPhotoOptions.forEachIndexed { idx, opt ->
                    val mergedHeaders =
                        SocialMediaExtractor.mergeCookiesIntoHeaders(
                            headersUntuk(opt.directUrl), opt.cookies
                        )
                    noteResult(
                        App.engine.addDownloadDetailed(
                            url = opt.directUrl,
                            fileName = opt.fileName,
                            username = username,
                            password = password,
                            headers = mergedHeaders,
                            speedLimitKbps = perSpeed,
                            priority = priority,
                            checksum = if (idx == 0) checksum else "",
                            mirrors = if (idx == 0) parseMirrors() else emptyList()
                        )
                    )
                }
            } else if (selectedOption != null) {
                val mergedHeaders = SocialMediaExtractor.mergeCookiesIntoHeaders(
                    headersUntuk(selectedOption.directUrl), selectedOption.cookies
                )
                noteResult(
                    App.engine.addDownloadDetailed(
                        url = selectedOption.directUrl,
                        fileName = selectedOption.fileName ?: name,
                        username = username,
                        password = password,
                        headers = mergedHeaders,
                        speedLimitKbps = perSpeed,
                        priority = priority,
                        checksum = checksum,
                        mirrors = parseMirrors()
                    )
                )
            } else {
                addAll(urls, name, username, password, ::headersUntuk, perSpeed, priority, checksum, parseMirrors())
            }
            // Semua penolakan admission diberitahukan (issue #1960,
            // #2512): batch campuran bisa ditolak karena beberapa
            // alasan sekaligus, jadi pesannya digabung, bukan hanya
            // alasan berprioritas tertinggi yang tampil.
            val rejectionMessages = buildList {
                if (tooLongUrls > 0) add(getString(R.string.add_value_too_long))
                if (queueFullRejected > 0) add(getString(R.string.add_queue_full))
                if (valueTooLongRejected > 0) add(getString(R.string.add_value_too_long))
                if (blockedHostRejected > 0) add(getString(R.string.add_blocked_host))
                if (invalidUrlRejected > 0) add(getString(R.string.add_invalid_url))
                if (checksumRejected > 0) add(getString(R.string.add_invalid_checksum))
                if (duplicateRejected > 0) add(getString(R.string.add_duplicate))
                if (queueLoadingRejected > 0) add(getString(R.string.add_queue_loading))
            }.distinct()
            if (rejectionMessages.isNotEmpty()) {
                Toast.makeText(
                    this, rejectionMessages.joinToString("\n"), Toast.LENGTH_LONG
                ).show()
                // Tak ada satu pun yang masuk antrean: dialog tetap
                // terbuka agar isian (URL/header/kredensial) tidak
                // hilang dan bisa diperbaiki (issue #2512). Bila
                // sebagian masuk, dialog ditutup seperti biasa agar
                // submit ulang tidak menggandakan yang sudah antre.
                if (addedCount == 0) return
            }
            dialog.dismiss()
        }
        dialog.setOnDismissListener {
            // Hanya dialog pemilik sesi (fallback menunjuk handler-nya)
            // yang boleh membersihkan field; dialog lain yang menumpuk
            // cukup melepas entri tumpukannya. Pemilik yang ditutup
            // memulihkan handler dialog di bawahnya bila masih ada.
            webExtractHandlerStack.remove(myExtractHandler)
            // Dialog pemilik batch tergeser yang ikut tertutup: batch-nya
            // tak punya rumah lagi, buang simpanannya dari tumpukan (#258).
            displacedExtractStack.removeAll { it.second === myExtractHandler }
            if (fallbackWebExtractHandler === myExtractHandler) {
                val remaining = webExtractHandlerStack.lastOrNull()
                val idx = if (remaining == null) -1 else
                    displacedExtractStack.indexOfLast { it.second === remaining }
                onWebExtractResult =
                    if (idx >= 0) {
                        displacedExtractStack.removeAt(idx).first
                    } else {
                        remaining
                    }
                fallbackWebExtractHandler = remaining
            }
            // Probe yang masih jalan menahan seluruh view dialog + bakar
            // ekstraksi jaringan sia-sia pasca-tutup: batalkan di sini.
            socialDebounce?.cancel()
            socialJob?.cancel()
            socialDebounce = null
            socialJob = null
        }
        // Tombol Cancel
        view.findViewById<Button>(R.id.btn_cancel).setOnClickListener {
            dialog.dismiss()
        }
        // Tombol Download
        view.findViewById<Button>(R.id.btn_download).setOnClickListener {
            submitDownload()
        }
        dialog.show()
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menuInflater.inflate(R.menu.menu_main, menu)
        return true
    }

    override fun onPrepareOptionsMenu(menu: Menu): Boolean {
        menu.findItem(R.id.action_pause_all)?.isVisible = summaryActive > 0
        menu.findItem(R.id.action_resume_all)?.isVisible = summaryPaused > 0 || summaryFailed > 0
        menu.findItem(R.id.action_retry_failed)?.isVisible = summaryFailed > 0
        menu.findItem(R.id.action_clear_failed)?.isVisible = summaryFailed > 0
        menu.findItem(R.id.action_clear_completed)?.isVisible = summaryDone > 0
        return super.onPrepareOptionsMenu(menu)
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        return when (item.itemId) {
            R.id.action_settings -> {
                startActivity(Intent(this, SettingsActivity::class.java))
                true
            }
            R.id.action_pause_all -> {
                App.engine.pauseAll()
                Toast.makeText(this, R.string.pause_all, Toast.LENGTH_SHORT).show()
                true
            }
            R.id.action_resume_all -> {
                App.engine.resumeAll()
                Toast.makeText(this, R.string.resume_all, Toast.LENGTH_SHORT).show()
                true
            }
            R.id.action_retry_failed -> {
                App.engine.retryFailed()
                true
            }
            R.id.action_clear_failed -> {
                AlertDialog.Builder(this)
                    .setTitle(R.string.action_clear_failed)
                    .setMessage(R.string.confirm_clear_failed)
                    .setNegativeButton(R.string.cancel, null)
                    .setPositiveButton(R.string.delete) { _, _ ->
                        lifecycleScope.launch(Dispatchers.IO) { App.engine.clearFailed() }
                    }
                    .show()
                true
            }
            R.id.action_clear_completed -> {
                AlertDialog.Builder(this)
                    .setTitle(R.string.action_clear_completed)
                    .setMessage(R.string.confirm_clear_completed)
                    .setNegativeButton(R.string.cancel, null)
                    .setPositiveButton(R.string.delete) { _, _ ->
                        lifecycleScope.launch(Dispatchers.IO) { App.engine.clearCompleted() }
                    }
                    .show()
                true
            }
            R.id.action_about -> {
                showAboutDialog()
                true
            }
            else -> super.onOptionsItemSelected(item)
        }
    }

    @SuppressLint("InflateParams")
    private fun showAboutDialog() {
        val info = runCatching {
            packageManager.packageInfoCompat(packageName)
        }.getOrNull()
        val version = info?.versionName ?: "1.0"
        val build = info?.versionCodeCompat()?.toInt() ?: 0
        val view = layoutInflater.inflate(R.layout.dialog_about, null)
        view.findViewById<TextView>(R.id.about_version).text =
            getString(R.string.about_version, version)
        // Baris info terstruktur: ikon + teks (sumber: arrays about_icons/about_rows).
        val rows = view.findViewById<LinearLayout>(R.id.about_rows)
        val icons = resources.getStringArray(R.array.about_icons)
        val texts = resources.getStringArray(R.array.about_rows)
        // Dibatasi yang lebih pendek dari dua array (issue #1474):
        // pasangan ikon/teks yang tak seimbang sesudah suntingan
        // resource tak boleh crash ArrayIndexOutOfBounds di About.
        for (i in 0 until minOf(icons.size, texts.size)) {
            val row = LinearLayout(this)
            row.orientation = LinearLayout.HORIZONTAL
            row.gravity = android.view.Gravity.CENTER_VERTICAL
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            if (i > 0) lp.topMargin = dp(6)
            val icon = TextView(this)
            icon.text = icons[i]
            icon.textSize = 16f
            icon.setPadding(0, 0, dp(10), 0)

            val txt = TextView(this)
            txt.text = texts[i]
            txt.textSize = 13.5f
            txt.setTextColor(ContextCompat.getColor(this, R.color.text_secondary))
            row.addView(icon)
            row.addView(txt, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            rows.addView(row, lp)
        }
        val targetSdk = runCatching {
            packageManager.getApplicationInfo(packageName, 0).targetSdkVersion
        }.getOrDefault(36)
        // minSdk dibaca dari paket terpasang (ApplicationInfo.minSdkVersion,
        // API 24+); di API 23 — lantai aplikasi saat ini — nilainya memang
        // 23. Dulu literal basi "21" dari aturan lama (issue #206).
        val minSdk = if (android.os.Build.VERSION.SDK_INT >= 24) {
            runCatching {
                packageManager.getApplicationInfo(packageName, 0).minSdkVersion
            }.getOrDefault(23)
        } else {
            23
        }
        view.findViewById<TextView>(R.id.about_footer).text = getString(
            R.string.about_tech,
            minSdk,
            targetSdk,
            build
        )
        view.findViewById<Button>(R.id.btn_about_github).setOnClickListener {
            runCatching {
                startActivity(
                    Intent(
                        Intent.ACTION_VIEW,
                        "https://github.com/tasirin1/tasirin-download-manager".toUri()
                    )
                )
            }
        }
        val aboutBtn = view.findViewById<Button>(R.id.btn_about_update)
        aboutUpdateButton = aboutBtn
        // Tombol selalu bisa diketuk: gerbang cek se-aplikasi
        // (issue #2992) menolak ketukan selagi cek layar mana pun
        // berjalan dengan toast penjelasan, bukan tombol mati
        // yang tak pernah hidup lagi bila cek layar lain selesai
        // selagi dialog ini terbuka.
        aboutBtn.isEnabled = true
        aboutBtn.setOnClickListener { checkUpdateFromAbout() }
        val dialog = Dialog(this)
        dialog.setOnDismissListener {
            if (aboutUpdateButton === aboutBtn) aboutUpdateButton = null
        }
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.setContentView(view)
        dialog.window?.setBackgroundDrawableResource(android.R.color.transparent)
        // Lebar dialog ramah layar: maks 560dp, tapi jangan sampai penuh layar
        // (HP density tinggi) — sisakan margin 48dp tiap sisi.
        val density = resources.displayMetrics.density
        val screenW = resources.displayMetrics.widthPixels
        val width = minOf((560 * density).toInt(), screenW - (48 * density).toInt())
        dialog.window?.setLayout(width, WindowManager.LayoutParams.WRAP_CONTENT)
        dialog.show()
        view.findViewById<Button>(R.id.btn_about_ok).setOnClickListener { dialog.dismiss() }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    /** Cek versi terbaru dari GitHub; ada yang lebih baru =
     *  langsung unduh + tawarkan pasang (keputusan owner
     *  2026-12-25 gaya SmartTube, lihat UpdateFlow). */
    private fun checkUpdateFromAbout() {
        // Gerbang se-aplikasi (issue #2992, menggantikan penjaga
        // per-instance #853): cek dari About dan Settings tak
        // boleh berjalan paralel lintas layar.
        if (!com.tasirin.httpdownloadmanager.util.UpdateFlow
                .tryBeginUpdateCheck()
        ) {
            Toast.makeText(
                this, R.string.update_checking, Toast.LENGTH_SHORT
            ).show()
            return
        }
        aboutUpdateButton?.isEnabled = false
        lifecycleScope.launch {
            try {
            // Klasifikasi bersama Updater (issue #1476); layar ini hanya
            // menampilkan hasilnya sebagai dialog.
            val outcome = withContext(Dispatchers.IO) {
                Updater.checkLatestOutcome(this@MainActivity)
            }
            // Penjaga umur activity sebelum dialog apa pun di bawah
            // (pola #300 di SettingsActivity): pengguna bisa menekan
            // Back selama cek jaringan berjalan, dan show() pada
            // activity yang finishing melempar BadTokenException.
            if (isFinishing || isDestroyed) return@launch
            // Dialog hasil hanya di layar STARTED (issue #2992):
            // pengguna yang sudah pindah ke Settings tak boleh
            // menerima dialog di Main STOPPED; cabang Available
            // tetap diteruskan karena UpdateFlow mengarahkan
            // presentasinya ke layar depan.
            val started = lifecycle.currentState
                .isAtLeast(Lifecycle.State.STARTED)
            when (outcome) {
                Updater.CheckOutcome.Failed -> {
                    com.tasirin.httpdownloadmanager.util.UpdateFlow
                        .publishUpdateStatus(
                            getString(R.string.update_failed)
                        )
                    if (!started) return@launch
                    AlertDialog.Builder(this@MainActivity)
                        .setTitle(R.string.update_check)
                        .setMessage(getString(R.string.update_failed))
                        .setPositiveButton(R.string.ok, null)
                        .show()
                    return@launch
                }
                Updater.CheckOutcome.Latest -> {
                    // Sudah terbaru (termasuk sesudah instalasi
                    // sukses): sisa APK update di cache dibuang
                    // (issue #2631).
                    com.tasirin.httpdownloadmanager.util.UpdateFlow
                        .clearCachedUpdate(this@MainActivity)
                    com.tasirin.httpdownloadmanager.util.UpdateFlow
                        .publishUpdateStatus(
                            getString(R.string.update_latest)
                        )
                    if (!started) return@launch
                    AlertDialog.Builder(this@MainActivity)
                        .setTitle(R.string.update_check)
                        .setMessage(getString(R.string.update_latest))
                        .setPositiveButton(R.string.ok, null)
                        .show()
                    return@launch
                }
                is Updater.CheckOutcome.Available -> {
                    com.tasirin.httpdownloadmanager.util.UpdateFlow
                        .publishUpdateStatus(
                            getString(
                                R.string.update_available,
                                outcome.info.versionName,
                                outcome.info.versionCode
                            )
                        )
                    // Langsung unduh versi terbaru (keputusan owner
                    // 2026-12-25): progres + batal + verifikasi +
                    // tawaran pasang ditangani UpdateFlow bersama.
                    com.tasirin.httpdownloadmanager.util.UpdateFlow
                        .downloadAndOfferInstall(
                            this@MainActivity, outcome.info
                        )
                }
            }
            } finally {
                com.tasirin.httpdownloadmanager.util.UpdateFlow
                    .endUpdateCheck()
                // Aktifkan instance yang SEDANG tampil (bisa jadi dialog
                // dibuka ulang selama cek berjalan, issue #856).
                aboutUpdateButton?.isEnabled = true
            }
        }
    }

    override fun onAction(item: DownloadItem, action: DownloadAdapter.Action) {
        when (action) {
            DownloadAdapter.Action.PAUSE -> App.engine.pause(item.id)
            DownloadAdapter.Action.RESUME -> App.engine.resume(item.id)
            DownloadAdapter.Action.CANCEL -> confirmCancelDownload(item)
            DownloadAdapter.Action.DELETE -> confirmDeleteDownload(item)
            DownloadAdapter.Action.OPEN -> openDownload(item)
            DownloadAdapter.Action.OPEN_FOLDER -> openFolder(item)
            DownloadAdapter.Action.MONITOR ->
                App.engine.setMonitor(item.id, !item.monitor)
        }
    }

    /** Dialog konfirmasi Cancel bersama (issue #1513): dipakai tombol
     *  baris (onAction) DAN menu tekan-lama — Cancel membuang progres
     *  berjalan, jadi tak ada jalur yang boleh menjalankannya dalam
     *  satu ketukan tanpa bertanya dulu. */
    private fun confirmCancelDownload(item: DownloadItem) {
        AlertDialog.Builder(this)
            .setMessage(R.string.confirm_cancel)
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.ok) { _, _ ->
                lifecycleScope.launch(Dispatchers.IO) { App.engine.cancel(item.id) }
            }
            .show()
    }

    /** Dialog konfirmasi Delete bersama (issue #1513): dipakai tombol
     *  baris, menu tekan-lama, dan semantik yang sama seperti geser
     *  kiri (confirmSwipeDelete) — penghapusan permanen selalu
     *  dikonfirmasi dulu. Judul menampilkan nama berkas (issue #1668):
     *  tanpa itu dialog hanya bertanya generik dan pengguna yang salah
     *  ketuk baris bersebelahan tak punya kesempatan terakhir untuk
     *  sadar berkas yang salah yang akan dihapus. */
    private fun confirmDeleteDownload(item: DownloadItem) {
        AlertDialog.Builder(this)
            .setTitle(item.fileName)
            .setMessage(R.string.confirm_delete)
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.delete) { _, _ ->
                lifecycleScope.launch(Dispatchers.IO) { App.engine.remove(item.id) }
            }
            .show()
    }

    override fun onTap(item: DownloadItem) {
        when (item.state) {
            DownloadState.DOWNLOADING, DownloadState.PENDING -> App.engine.pause(item.id)
            // CANCELLED ikut resume (issue #949): engine.resume menerima
            // CANCELLED (mulai ulang dari nol) dan tombol baris + geser
            // kanan sudah memetakannya — ketukan baris tidak boleh jadi
            // jalan buntu senyap (sisa ketidaksejajaran #555).
            DownloadState.PAUSED, DownloadState.FAILED, DownloadState.CANCELLED ->
                App.engine.resume(item.id)
            DownloadState.COMPLETED -> openDownload(item)
            else -> Unit
        }
    }

    override fun onLongPress(item: DownloadItem) {
        val options = mutableListOf<Pair<String, () -> Unit>>()
        if (item.state == DownloadState.DOWNLOADING || item.state == DownloadState.PENDING) {
            options.add(getString(R.string.pause) to { App.engine.pause(item.id) })
        }
        if (item.state == DownloadState.PAUSED || item.state == DownloadState.FAILED ||
            item.state == DownloadState.CANCELLED
        ) {
            options.add(getString(R.string.resume) to { App.engine.resume(item.id) })
        }
        if (item.state == DownloadState.COMPLETED) {
            options.add(getString(R.string.open) to { openDownload(item) })
            options.add(getString(R.string.open_folder) to { openFolder(item) })
            options.add(
                getString(if (item.monitor) R.string.action_monitor_off else R.string.action_monitor_on) to
                    { App.engine.setMonitor(item.id, !item.monitor) }
            )
            options.add(getString(R.string.action_rename) to { showRenameDialog(item) })
            options.add(getString(R.string.action_move) to {
                pendingMoveId = item.id
                launchDocumentTree(movePicker)
            })
        }
        if (item.state == DownloadState.PENDING ||
            item.state == DownloadState.PAUSED ||
            item.state == DownloadState.FAILED
        ) {
            options.add(
                getString(R.string.action_limit_priority) to {
                    showLimitPriorityDialog(item)
                }
            )
        }
        if (item.state == DownloadState.DOWNLOADING ||
            item.state == DownloadState.PENDING ||
            item.state == DownloadState.PAUSED
        ) {
            options.add(getString(R.string.cancel) to {
                confirmCancelDownload(item)
            })
        }
        if (item.state != DownloadState.DOWNLOADING) {
            options.add(getString(R.string.action_move_up) to {
                // Toast hanya bila benar berpindah (issue #935):
                // item di tepi adalah no-op senyap di engine.
                if (App.engine.moveUp(item.id)) {
                    Toast.makeText(this, R.string.moved_up, Toast.LENGTH_SHORT).show()
                }
            })
            options.add(getString(R.string.action_move_down) to {
                if (App.engine.moveDown(item.id)) {
                    Toast.makeText(this, R.string.moved_down, Toast.LENGTH_SHORT).show()
                }
            })
        }
        if (item.state == DownloadState.COMPLETED ||
            item.state == DownloadState.FAILED ||
            item.state == DownloadState.CANCELLED
        ) {
            options.add(getString(R.string.delete) to {
                confirmDeleteDownload(item)
            })
        }
        val labels = options.map { it.first }.toTypedArray()
        // Butir daftar dikunci ke text_primary lewat layout eksplisit
        // (issue #1848) — pola yang sama seperti dialog pilih volume
        // di SettingsActivity.
        val adapter = ArrayAdapter(this, R.layout.item_dialog_list, labels)
        AlertDialog.Builder(this)
            .setTitle(item.fileName)
            .setAdapter(adapter) { _, which -> options[which].second.invoke() }
            .show()
    }

    private fun showRenameDialog(item: DownloadItem) {
        // View kustom dari overlay dialog, bukan konteks
        // activity (issue #2828, pola sheet Add Download dan
        // bar progres update): kursor/gagang seleksi membaca
        // colorAccent konteks pembuatnya, jadi dari activity
        // ia oranye fokus D-pad, bukan biru primer overlay
        // seperti tombol dialognya.
        val input = EditText(
            ContextThemeWrapper(
                this, R.style.Theme_HttpDownloadManager_AlertDialog
            )
        )
        // Gaya input resmi (konsistensi tampilan): latar kartu
        // bg_input_tv + padding setara AppInput; sebelumnya EditText
        // polos bergaris bawah bawaan dan teks menempel tepi dialog.
        input.setBackgroundResource(R.drawable.bg_input_tv)
        input.setPadding(dp(12), dp(10), dp(12), dp(10))
        // Atribut teks AppInput yang belum ikut (issue #1496):
        // ukuran 15sp, warna teks resmi, dan satu baris (nama berkas
        // memang satu baris; EditText terprogram bawaannya multi-baris
        // dan mewarisi warna/ukuran bawaan tema).
        input.textSize = 15f
        input.setTextColor(ContextCompat.getColor(this, R.color.text_primary))
        input.setHintTextColor(ContextCompat.getColor(this, R.color.text_hint))
        input.isSingleLine = true
        // Plafon tempel manual (issue #2827): nama berkas sah
        // jauh di bawah 512 char (plafon nama codec).
        input.filters = arrayOf(
            android.text.InputFilter.LengthFilter(512)
        )
        input.isFocusable = true
        input.isFocusableInTouchMode = true
        input.setText(item.fileName)
        input.setSelection(input.text.length)
        AlertDialog.Builder(this)
            .setTitle(R.string.action_rename)
            .setView(input)
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.save) { _, _ ->
                val newName = input.text?.toString()?.trim().orEmpty()
                if (newName.isNotEmpty() && newName != item.fileName) {
                    lifecycleScope.launch(Dispatchers.IO) {
                        // Hasil rename wajib dilaporkan (issue #1015):
                        // sebelumnya Boolean dibuang sehingga kegagalan
                        // (berkas sudah pindah/hilang, state berubah)
                        // senyap dan pengguna mengira berhasil — jalur
                        // web untuk aksi yang sama membalas ok:false.
                        val ok = App.engine.rename(item.id, newName)
                        if (!ok) {
                            withContext(Dispatchers.Main) {
                                // Penjaga umur activity (pola #1907, issue #2067):
                                // rename jalan di IO — pengguna bisa menekan
                                // Back di tengah jalan, dan Toast pada
                                // activity yang sedang finishing melempar
                                // BadTokenException.
                                if (isFinishing || isDestroyed) return@withContext
                                Toast.makeText(this@MainActivity, R.string.rename_failed, Toast.LENGTH_SHORT).show()
                            }
                        }
                    }
                }
            }
            .show()
    }

    private fun takePersistablePermission(uri: Uri) {
        // Catat sebelum mengambil hibah (issue #2531) agar prune
        // yang balapan tak melepasnya sebelum folder tersimpan.
        // Gagal catat tak membatalkan pengambilan hibah (issue
        // #2682): membatalkannya menjamin tulis SSD gagal,
        // sedangkan hibah yang menaungi folder terkonfigurasi
        // tetap dipertahankan prune; vonisnya berjejak dan kunci
        // kotor dicoba ulang pada operasi klaim berikutnya.
        if (!StoragePrefs.noteRecentSafGrant(this, uri.toString())) {
            App.logEvent("STORAGE recent SAF grant unrecorded; grant still taken")
        }
        runCatching {
            contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            )
        }
    }


    private fun launchDocumentTree(launcher: ActivityResultLauncher<Uri?>) {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
            addFlags(
                Intent.FLAG_GRANT_READ_URI_PERMISSION or
                    Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                    Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or
                    Intent.FLAG_GRANT_PREFIX_URI_PERMISSION
            )
        }
        if (intent.resolveActivity(packageManager) == null) {
            Toast.makeText(this, R.string.storage_picker_unavailable, Toast.LENGTH_LONG).show()
            return
        }
        launcher.launch(downloadsInitialUri())
    }

    private fun downloadsInitialUri(): Uri? {
        if (Build.VERSION.SDK_INT < 26) return null
        return runCatching {
            DocumentsContract.buildDocumentUri(
                "com.android.externalstorage.documents", "primary:Download"
            )
        }.getOrNull()
    }


    @SuppressLint("InflateParams")
    private fun showLimitPriorityDialog(item: DownloadItem) {
        val view = layoutInflater.inflate(R.layout.dialog_limit_priority, null)
        val itemSpeed = item.speedLimitKbps
        val speedPerOptions = resources.getStringArray(R.array.speed_limit_per_options).toMutableList()
        val speedKbps = SpeedOptions.SPEED_KBPS
        if (itemSpeed !in speedKbps) {
            speedPerOptions.add(getString(R.string.settings_speed_custom, itemSpeed))
        }
        val spinnerSpeed = view.findViewById<Spinner>(R.id.spinner_speed_limit_per)
        setupSpinner(this, spinnerSpeed, speedPerOptions)
        val speedIndex = speedKbps.indexOf(itemSpeed)
        val initialSpeedIndex =
            if (speedIndex >= 0) speedIndex else speedPerOptions.size - 1
        spinnerSpeed.setSelection(initialSpeedIndex)

        val priorityValues = PRIORITY_VALUES
        val spinnerPriority = view.findViewById<Spinner>(R.id.spinner_priority)
        setupSpinner(
            this,
            spinnerPriority,
            resources.getStringArray(R.array.priority_options).toList()
        )
        val initialPriorityIndex =
            priorityValues.indexOf(item.priority).coerceAtLeast(0)
        spinnerPriority.setSelection(initialPriorityIndex)

        AlertDialog.Builder(this)
            .setTitle(item.fileName)
            .setView(view)
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.save) { _, _ ->
                // Nilai segar dibaca dari engine (issue #1010):
                // snapshot saat dialog dibuka bisa sudah diganti
                // dari remote (limit_priority). Field yang tak
                // disentuh (posisi spinner = awal) memakai nilai
                // segar itu, bukan snapshot (issue #2889) —
                // mengubah prioritas saja tak lagi menulis balik
                // limit lama, dan sebaliknya.
                val fresh = App.engine.items.value.find { it.id == item.id }
                val (speed, priority) = SpeedOptions.resolveLimitPrioritySave(
                    initialSpeedIndex,
                    spinnerSpeed.selectedItemPosition,
                    itemSpeed,
                    fresh?.speedLimitKbps,
                    initialPriorityIndex,
                    spinnerPriority.selectedItemPosition,
                    priorityValues,
                    item.priority,
                    fresh?.priority
                )
                App.engine.setLimitAndPriority(item.id, speed, priority)
            }
            .show()
    }

    /** Serahkan daftar ke adapter. Bila item teratasnya benar-benar baru
     *  (id-nya belum pernah ada di daftar yang diserahkan sebelumnya),
     *  lompat ke posisi 0 sesudah diff diterapkan: tanpa ini RecyclerView
     *  menahan jangkar gulir pada item yang sedang dilihat, sehingga
     *  unduhan terbaru masuk tersembunyi di atas area terlihat
     *  ("tenggelam di atas", laporan owner). Penghapusan item tidak
     *  memicu lompatan karena kepala barunya selalu id yang sudah dikenal. */
    private fun submitRows(items: List<DownloadItem>) {
        val head = items.firstOrNull()
        val isNewHead = head != null && submittedIds.isNotEmpty() &&
            head.id !in submittedIds
        adapter.submitList(DownloadAdapter.rowsOf(items)) {
            if (isNewHead) binding.recycler.scrollToPosition(0)
        }
        // Bangun ulang himpunan id hanya bila struktur berubah (issue
        // #1393): item baru selalu masuk di kepala dan penghapusan
        // mengubah ukuran, jadi ukuran sama + kepala sama berarti
        // himpunan id tak berubah — tick progres biasa (yang memanggil
        // fungsi ini berkali-kali per detik) tak mengalokasi HashSet
        // baru. Deteksi kepala-baru di atas tak terpengaruh: ia hanya
        // menilai keanggotaan kepala terhadap himpunan yang sama.
        if (items.size != submittedIds.size || head?.id != lastSubmittedHeadId) {
            submittedIds = items.mapTo(HashSet()) { it.id }
        }
        lastSubmittedHeadId = head?.id
    }

    /** Ringkasan ringkas: "3 active · 5 done · 1 failed", dihitung dalam SATU
     *  iterasi daftar (bukan beberapa pass terpisah). */
    private fun updateToolbar(items: List<DownloadItem>) {
        var active = 0
        var paused = 0
        var failed = 0
        var done = 0
        for (item in items) {
            when (item.state) {
                DownloadState.DOWNLOADING, DownloadState.PENDING -> active++
                DownloadState.PAUSED -> paused++
                // CANCELLED terhitung ember yang sama (issue #556):
                // grup seksi "Failed" menampung keduanya, jadi header,
                // ringkasan toolbar, dan visibilitas aksi massal harus
                // memakai hitungan yang sama.
                DownloadState.FAILED, DownloadState.CANCELLED -> failed++
                DownloadState.COMPLETED -> done++
                else -> {}
            }
        }
        summaryActive = active
        summaryPaused = paused
        summaryFailed = failed
        summaryDone = done
        // Lewati setText + layout ulang bila hitungan tidak berubah
        // (tick progres). Perbandingan per komponen: hash 31 gabungan
        // bertabrakan, mis. 32 active+0 paused == 31 active+31 paused,
        // sehingga kartu summary basi (issue #2585).
        if (active == lastShownActive && paused == lastShownPaused &&
            done == lastShownDone && failed == lastShownFailed
        ) return
        lastShownActive = active
        lastShownPaused = paused
        lastShownDone = done
        lastShownFailed = failed
        // Visibilitas item menu dihitung onPrepareOptionsMenu dari
        // hitungan yang sama (issue #1826): tanpa invalidasi ini menu
        // menampilkan aksi massal menurut hitungan lama sampai menu
        // kebetulan disiapkan ulang oleh sistem.
        invalidateOptionsMenu()
        updateSummaryStats(active, paused, done, failed)
    }

    /** 2. Summary jadi 3 kolom statistik modern (Active / Done / Attention).
     *  Attention menggabungkan failed + paused. Kartu hanya tampil bila ada
     *  minimal satu item agar tidak memakan ruang kosong. */
    private fun updateSummaryStats(active: Int, paused: Int, done: Int, failed: Int) {
        val attention = failed + paused
        val anyVisible = active > 0 || done > 0 || attention > 0
        binding.summaryCard.visibility = if (anyVisible) View.VISIBLE else View.GONE
        binding.textSummaryActive.text = active.toString()
        binding.textSummaryDone.text = done.toString()
        binding.textSummaryAttention.text = attention.toString()
        binding.textSummaryAttentionLabel.text = when {
            failed > 0 && paused > 0 -> getString(R.string.summary_attention)
            failed > 0 -> getString(R.string.summary_failed_label)
            paused > 0 -> getString(R.string.summary_paused_label)
            else -> getString(R.string.summary_attention)
        }
    }

    /** Tempel URL dari clipboard ke dialog tambah download (untuk empty state). */
    private fun pasteFromClipboard() {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        val text = cm?.primaryClip?.takeIf { it.itemCount > 0 }
            ?.getItemAt(0)?.text?.toString()?.trim().orEmpty()
        if (text.isEmpty()) {
            Toast.makeText(this, R.string.clipboard_empty, Toast.LENGTH_SHORT).show()
            return
        }
        showAddDialog(text)
    }

    /** Konfirmasi hapus item dari hasil swipe ke kiri. */
    private fun confirmSwipeDelete(item: DownloadItem) {
        AlertDialog.Builder(this)
            .setTitle(item.fileName)
            .setMessage(R.string.confirm_delete)
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.delete) { _, _ ->
                lifecycleScope.launch(Dispatchers.IO) { App.engine.remove(item.id) }
            }
            .show()
    }

    /** Set yang sudah di-set COMPLETED supaya tidak auto-open berulang. */
    private val autoOpenedIds = mutableSetOf<String>()
    /** State tiap item pada emisi sebelumnya: hanya transisi menuju COMPLETED
     *  selama sesi berjalan yang auto-open. Item yang sudah selesai sebelum
     *  app dibuka tidak boleh membuka player/installer sendiri. */
    private var lastItemStates = mutableMapOf<String, DownloadState>()

    private fun autoOpenCompleted(items: List<DownloadItem>) {
        // autoOpenedIds tumbuh sepanjang sesi; buang id yang sudah tidak ada di
        // daftar agar tidak bocor memori setelah banyak download selesai.
        if (autoOpenedIds.size > items.size * 2 + 16) {
            val keep = items.asSequence().map { it.id }.toSet()
            autoOpenedIds.retainAll(keep)
        }
        // Peta state di-update in-place (bukan associate per emisi): emisi
        // StateFlow tiap tick tak perlu membangun HashMap N-entry baru.
        // Maksimal SATU berkas dibuka per emisi: sejak gerbang STARTED
        // (#149), semua unduhan yang selesai selama aplikasi di latar tiba
        // dalam satu emisi saat pengguna kembali — membuka semuanya
        // menumpuk player/installer berurutan. Sisanya tetap ditandai
        // sudah ditangani (tidak menembak di emisi berikutnya) dan bisa
        // dibuka manual dari daftar (issue #176).
        var openedThisEmission = false
        for (item in items) {
            val prev = lastItemStates[item.id]
            if (item.state == DownloadState.COMPLETED &&
                item.id !in autoOpenedIds &&
                (item.filePath != null || item.contentUri != null) &&
                prev != null && prev != DownloadState.COMPLETED
            ) {
                autoOpenedIds.add(item.id)
                // Unduhan dari remote web tak ikut auto-open (issue
                // #1660): installer/pemutar tak boleh muncul sendiri
                // atas berkas yang dipilih sesi remote, bukan pemilik
                // HP — item tetap ditandai ditangani dan bisa dibuka
                // manual dari daftar. Slot satu-bukaan-per-emisi tak
                // termakan item remote.
                if (!openedThisEmission && !item.addedViaRemote) {
                    openedThisEmission = true
                    runCatching {
                        autoOpenSingle(item)
                    }
                }
            }
            if (prev != item.state) lastItemStates[item.id] = item.state
        }
        pruneLastItemStates(items)
    }

    /** Buang id yang hilang dari daftar dari peta state — hanya bila
     *  peta membengkak (issue #1394). Dipanggil collector untuk SEMUA
     *  cabang: cabang konsumsi-transisi (pref auto-open mati) menambah
     *  entri tanpa pernah memangkas, jadi peta tumbuh tak terbatas
     *  selama pref mati. Membuang hanya id yang sudah tak ada di
     *  daftar, jadi deteksi transisi item yang masih ada (termasuk
     *  tangkapan #149 saat kembali ke depan) tak terpengaruh. */
    private fun pruneLastItemStates(items: List<DownloadItem>) {
        if (lastItemStates.size > items.size * 2 + 16) {
            val keep = items.asSequence().map { it.id }.toSet()
            lastItemStates.keys.retainAll(keep)
        }
    }

    /** Buka satu file selesai (dipisah agar path eksotis yang gagal tidak
     *  menggugurkan item lain dalam batch emisi yang sama). */
    private fun autoOpenSingle(item: DownloadItem) {
        val ext = item.fileName.substringAfterLast('.', "").lowercase(Locale.ROOT)
        val mime = MimeTypes.forFile(item.fileName)
        when {
            // APK -> installer (dikembalikan atas permintaan owner).
            ext == "apk" -> {
                val uri = autoOpenUri(item) ?: return
                // Lewat openApk yang sama dengan jalur manual (issue
                // #2304): cek izin install Android 8+ + fallback
                // intent + toast panduan. Intent langsung di sini
                // dulu diblokir diam-diam tanpa izin itu.
                openApk(uri)
            }
            // Video → pemutar video
            mime.startsWith("video/") || ext in AUTO_OPEN_VIDEO_EXTS -> {
                val uri = autoOpenUri(item) ?: return
                val intent = Intent(Intent.ACTION_VIEW)
                    .setDataAndType(uri, mime)
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                runCatching { startActivity(intent) }.onFailure {
                    Toast.makeText(this, R.string.no_app_to_open, Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    /** URI untuk auto-open, atau null sesudah memberi toast (issue #1914,
     *  residu #1865): contentUri menang; filePath dipetakan lewat
     *  FileProvider, yang melempar bila berkas di luar path provider
     *  (atau filePath null). Dulu kedua cabang autoOpenSingle memakai
     *  `runCatching { ... }.getOrNull() ?: return` diam — unduhan
     *  selesai tak dibuka dan tak ada umpan balik apa pun, padahal
     *  openDownload di bawah memakai toast yang sama untuk jalur ini. */
    private fun autoOpenUri(item: DownloadItem): Uri? {
        val uri = if (item.contentUri != null) {
            item.contentUri.toUri()
        } else {
            runCatching { fileUriForOpen(File(item.filePath)) }.getOrNull()
        }
        if (uri == null) {
            Toast.makeText(this, R.string.no_app_to_open, Toast.LENGTH_SHORT).show()
        }
        return uri
    }

    /** URI file untuk intent VIEW: installer/pemutar Android 6 hanya andal
     *  dengan file:// (content:// FileProvider kerap tak bisa dibuka installer
     *  lama); Android 7+ wajib FileProvider (file:// melempar
     *  FileUriExposedException). */
    private fun fileUriForOpen(file: File): Uri =
        if (Build.VERSION.SDK_INT < 24) Uri.fromFile(file)
        else FileProvider.getUriForFile(this, "$packageName.fileprovider", file)

    private fun openDownload(item: DownloadItem) {
        if (item.state != DownloadState.COMPLETED) return
        val mime = MimeTypes.forFile(item.fileName)
        val isApk = item.fileName.lowercase(Locale.ROOT).endsWith(".apk")
        val file = item.filePath?.let { File(it) }

        // contentUri (MediaStore/SAF) → selalu pakai content://
        // filePath → fileUriForOpen(): file:// di Android 6 (installer lama
        //   tak andal dengan content://), FileProvider di 7+ (file://
        //   melempar FileUriExposedException).
        val uri: Uri? = when {
            !item.contentUri.isNullOrEmpty() -> item.contentUri.toUri()
            file != null && file.exists() -> runCatching { fileUriForOpen(file) }.getOrNull()
            else -> null
        }
        if (uri == null) {
            Toast.makeText(this, R.string.no_app_to_open, Toast.LENGTH_SHORT).show()
            return
        }
        if (isApk) {
            openApk(uri)
            return
        }
        // Non-APK: ACTION_VIEW
        val intent = Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, mime)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        try {
            startActivity(intent)
        } catch (_: Exception) {
            Toast.makeText(this, R.string.no_app_to_open, Toast.LENGTH_SHORT).show()
        }
    }

    /** Buka APK dengan beberapa fallback intent. */
    private fun openApk(uri: Uri) {
        // Android 8+: installer diblokir diam-diam tanpa izin ini; arahkan
        // user ke pengaturannya alih-alih gagal tanpa penjelasan.
        if (Permissions.needsInstallPermission(this)) {
            // Halaman sistem dibuka lewat helper bersama Permissions
            // (fallback ke daftar umum + bedakan toast gagal-buka dari
            // toast panduan; sebelumnya intent inline tanpa fallback).
            val launched = Permissions.requestInstallPermission(this)
            Toast.makeText(
                this,
                if (launched) R.string.apk_unknown_sources
                else R.string.settings_open_system_failed,
                Toast.LENGTH_LONG
            ).show()
            return
        }
        // 1) ACTION_VIEW + MIME khusus APK (paling kompatibel lintas versi)
        try {
            val i = Intent(Intent.ACTION_VIEW)
                .setDataAndType(uri, "application/vnd.android.package-archive")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            startActivity(i)
            return
        } catch (e: Exception) { App.logEvent("APK VIEW failed: ${e.message}") }
        // 2) ACTION_INSTALL_PACKAGE (Android 7+)
        try {
            val i = Intent(Intent.ACTION_INSTALL_PACKAGE, uri)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            startActivity(i)
            return
        } catch (e: Exception) { App.logEvent("APK INSTALL failed: ${e.message}") }
        // 3) Generic viewer (flag sama seperti fallback 1-2)
        try {
            val i = Intent(Intent.ACTION_VIEW)
                .setDataAndType(uri, MimeTypes.forFile("x.apk"))
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            startActivity(i)
            return
        } catch (e: Exception) { App.logEvent("APK GENERIC failed: ${e.message}") }
        Toast.makeText(this, R.string.no_app_to_open, Toast.LENGTH_SHORT).show()
    }

    private fun openFolder(item: DownloadItem) {
        // folderIntents memuat query MediaStore sinkron untuk item
        // contentUri (issue #804): hitung di IO agar ketukan tak membayar
        // IPC + SQLite MediaStore di main thread; percobaan startActivity
        // tetap di main thread sesudahnya.
        lifecycleScope.launch {
            val intents = withContext(Dispatchers.IO) { folderIntents(item) }
            // Penjaga umur activity sebelum startActivity (issue
            // #2381): pengguna bisa menekan Back selama query IO;
            // file manager tak boleh melompat ke depan sesudahnya.
            if (isFinishing || isDestroyed) return@launch
            // Beberapa file manager tidak mengikuti activity resolution
            // standar, jadi intent dicoba langsung sebelum jatuh ke app
            // Downloads.
            intents.forEach { intent ->
                if (runCatching { startActivity(intent) }.isSuccess) return@launch
            }
            val downloads = Intent(DownloadManager.ACTION_VIEW_DOWNLOADS)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (runCatching { startActivity(downloads) }.isSuccess) return@launch
            // Penjaga umur activity (pola #1907, issue #2067):
            // query MediaStore jalan di IO — pengguna bisa menekan
            // Back di tengah jalan, dan Toast pada activity yang
            // sedang finishing melempar BadTokenException.
            if (isFinishing || isDestroyed) return@launch
            Toast.makeText(this@MainActivity, R.string.open_folder_unavailable, Toast.LENGTH_LONG)
                .show()
        }
    }

    /** Kembalikan daftar intent fallback untuk membuka folder download.
     *  Urutan: DocumentsContract → File URI → Downloads app bawaan. */
    private fun folderIntents(item: DownloadItem): List<Intent> {
        val list = mutableListOf<Intent>()
        if (!item.filePath.isNullOrEmpty()) {
            val parent = File(item.filePath).parentFile
            if (parent != null && parent.isDirectory) {
                // ID dokumen SAF dari path induk (issue #1906): pemetaan
                // lama hanya mengenal volume primer (removePrefix
                // "/storage/emulated/0/"), sehingga berkas di volume
                // sekunder ("6EC3-C749:Download") tak pernah mendapat
                // intent DocumentsContract dan ketukan jatuh ke aplikasi
                // Downloads umum. null = bukan path /storage yang dikenal.
                val docId = VolumePaths.documentIdOfPath(parent.absolutePath)
                if (docId != null) {
                    list.add(
                        Intent(Intent.ACTION_VIEW).setDataAndType(
                            DocumentsContract.buildDocumentUri(
                                "com.android.externalstorage.documents", docId
                            ),
                            "vnd.android.document/directory"
                        )
                    )
                }
                // Fallback File URI (Android 6 TV box sering tidak punya DocumentsUI).
                if (Build.VERSION.SDK_INT < 24) {
                    list.add(
                        Intent(Intent.ACTION_VIEW)
                            .setDataAndType(Uri.fromFile(parent), "resource/folder")
                    )
                }
            }
        }
        if (!item.contentUri.isNullOrEmpty() && Build.VERSION.SDK_INT >= 29) {
            val uri = item.contentUri.toUri()
            // (issue #1919): RELATIVE_PATH tak memuat info volume, dan
            // "primary:" hardcode membuka folder primer walau berkas di
            // volume sekunder (USB 6EC3-C749). Volume diturunkan dari
            // sumber yang sudah ada: URI dokumen SAF externalstorage
            // sudah memuat volume + jalur di ID dokumennya (tanpa
            // query — provider dokumen tak menjawab kolom MediaStore),
            // URI MediaStore dibaca lewat kolom VOLUME_NAME.
            // Baris tak terbaca = tanpa intent (issue #1969); volume
            // tak terbaca pada baris yang ADA tetap "primary"
            // (perilaku lama, issue #1919).
            val docId: String? = MediaLibrary.safExternalRelative(item.contentUri)?.let { (rel, vol) ->
                VolumePaths.documentIdOfMediaVolume(vol, rel)
            } ?: run {
                val row = runCatching {
                    contentResolver.query(
                        uri,
                        arrayOf(
                            MediaStore.MediaColumns.RELATIVE_PATH,
                            MediaStore.MediaColumns.VOLUME_NAME
                        ),
                        null, null, null
                    )?.use { c ->
                        if (c.moveToFirst()) {
                            val iRel = c.getColumnIndex(MediaStore.MediaColumns.RELATIVE_PATH)
                            val iVol = c.getColumnIndex(MediaStore.MediaColumns.VOLUME_NAME)
                            (if (iRel >= 0) c.getString(iRel) else null) to
                                (if (iVol >= 0) c.getString(iVol) else null)
                        } else null
                    }
                }.getOrNull()
                // (issue #1969): baris tak terbaca (query kosong/gagal)
                // berarti foldernya TAK DIKETAHUI — jangan tebak
                // "Download": dulu ketukan diam-diam membuka folder
                // Download (primer/USB) padahal berkas ada di
                // folder/volume lain. Tanpa intent di sini, ketukan
                // jatuh ke aplikasi Downloads lewat fallback
                // openFolder(). RELATIVE_PATH kosong pada baris yang
                // ADA berarti berkas di akar volume, dan
                // documentIdOfMediaVolume("") memang memberi "<vol>:" —
                // itu folder yang benar, bukan tebakan.
                row?.let { (relPath, vol) ->
                    VolumePaths.documentIdOfMediaVolume(vol, relPath?.trim('/') ?: "")
                }
            }
            if (docId != null) {
                list.add(
                    Intent(Intent.ACTION_VIEW).setDataAndType(
                        DocumentsContract.buildDocumentUri(
                            "com.android.externalstorage.documents", docId
                        ),
                        "vnd.android.document/directory"
                    )
                )
            }
        }
        return list
    }

    companion object {
        private const val STATE_PENDING_MOVE_ID = "state_pending_move_id"
        private const val STATE_SUBMITTED_HEAD_ID = "state_submitted_head_id"
        private val AUTO_OPEN_VIDEO_EXTS = setOf("mp4", "mkv", "webm", "ts", "avi", "mov", "flv")
        private const val EXTRA_ADD_DOWNLOAD = "com.tasirin.httpdownloadmanager.ADD_DOWNLOAD"
        private val PRIORITY_VALUES = intArrayOf(-1, 0, 1)
    }
}

/** Indeks spinner yang dipulihkan dari memo posisi pilihan (issue
 *  #1485, menyempurnakan #1473): posisi tersimpan hanya berlaku bila
 *  berada di dalam daftar saat ini dan bukan posisi 0 — posisi 0
 *  adalah Default yang sudah menjadi bawaan sesudah adapter dipasang,
 *  jadi tak perlu dipulihkan. -1 = jangan mengubah seleksi. Memo
 *  berbasis posisi (bukan teks label) karena submit membaca posisi
 *  dan label kualitas bisa ganda dalam satu daftar. Murni agar bisa
 *  di-unit-test; nilai harapan dibuktikan port Python 1:1
 *  (audit-dm-r17/port_1485.py). */
internal fun spinnerRestoreIndex(savedPosition: Int?, itemCount: Int): Int =
    if (savedPosition != null && savedPosition in 1 until itemCount) savedPosition else -1

/** Karakter ujung kandidat URL yang selalu dipangkas (tanda baca
 *  tempelan teks di sekeliling URL). */
private val URL_TRIM_PLAIN = setOf(
    ',', ';', ':', '"', '\'', '>', '.', '\u2019', '\u201d', '\u2026'
)

/** Pangkas ujung kandidat URL hasil regex dari teks tempelan (issue
 *  #1750): tanda baca polos selalu dibuang, tetapi kurung/bracket
 *  tutup hanya dibuang sebanyak yang TIDAK berpasangan di dalam
 *  kandidat — trimEnd polos sebelumnya membuang juga kurung milik
 *  URL sah (mis. Wikipedia ".../Berkas_(2024)") sehingga alamatnya
 *  rusak. Murni agar bisa di-unit-test; nilai harapan dibuktikan
 *  port Python 1:1 (audit-dm-20261205/port-1750.py). */
internal fun trimUrlCandidate(raw: String): String {
    // Hitungan kurung dihitung SEKALI lalu dikurangi saat kurung
    // tutup dibuang, dan ujung dilacak indeks (issue #2757):
    // count + dropLast per iterasi membuat tempelan puluhan ribu
    // kurung kuadratik dan membekukan main thread (ANR). Hasil
    // identik perilaku lama; dibuktikan port Python 1:1
    // (port-2757.py, 20000 kasus acak + 262 ribu kurung).
    var end = raw.length
    var parenOpen = 0
    var parenClose = 0
    var bracketOpen = 0
    var bracketClose = 0
    var braceOpen = 0
    var braceClose = 0
    for (c in raw) {
        when (c) {
            '(' -> parenOpen++
            ')' -> parenClose++
            '[' -> bracketOpen++
            ']' -> bracketClose++
            '{' -> braceOpen++
            '}' -> braceClose++
        }
    }
    while (end > 0) {
        when (val last = raw[end - 1]) {
            in URL_TRIM_PLAIN -> end--
            ')', ']', '}' -> {
                val unbalanced = when (last) {
                    ')' -> parenClose > parenOpen
                    ']' -> bracketClose > bracketOpen
                    else -> braceClose > braceOpen
                }
                if (!unbalanced) break
                when (last) {
                    ')' -> parenClose--
                    ']' -> bracketClose--
                    else -> braceClose--
                }
                end--
            }
            else -> break
        }
    }
    return if (end == raw.length) raw else raw.substring(0, end)
}

/** Intent peluncur ditangani di onCreate (issue #2307): pembuatan
 *  segar selalu; pembuatan ulang hanya share/view bersidik baru;
 *  shortcut add selalu (tanpa isi pembeda, sidik konstan persisten
 *  membunuhnya sesudah proses mati). Murni. */
internal fun shouldHandleIncomingIntent(
    restored: Boolean,
    isAddShortcut: Boolean,
    intentSig: String?,
    lastIntentSig: String?
): Boolean =
    isAddShortcut || !restored || (intentSig != null && intentSig != lastIntentSig)

/** Teks share/clipboard berplafon sebelum masuk EditText
 *  (issue #2764): sama dengan plafon pindai extractUrls,
 *  jadi pemangkasan tak membuang URL yang akan diekstrak.
 *  Murni agar bisa di-unit-test. */
internal fun capIncomingText(text: String): String =
    text.take(262_144)

/** Bahan sidik intent = teks utuh (issue #2826): bahan
 *  awal+panjang+akhir lama bertabrakan untuk dua share
 *  >16384 char yang awal, akhir, dan panjangnya sama tetapi
 *  URL tengahnya berbeda, sehingga share baru dinilai
 *  redeliver lama sesudah proses mati dan dialog tak pernah
 *  dibuka. Ukuran EXTRA_TEXT intent dibatasi transaksi
 *  binder, jadi hash teks utuh tetap terbatas. Murni. */
internal fun intentSigMaterial(raw: String): String = raw

/** Ekstraksi URL dari teks tempelan/share berplafon (issue
 *  #2695): pindai paling banyak 262144 char pertama dan
 *  kembalikan paling banyak 200 URL unik (plafon antrean
 *  aktif) agar submit/probe di main thread tak membeku atas
 *  tempelan berisi ribuan tautan. Murni. */
internal fun extractUrls(text: String): List<String> =
    URL_PATTERN.findAll(text.take(262_144))
        .map { match ->
            val trimmed = trimUrlCandidate(match.value)
            // Skema dinormalisasi huruf kecil; host/jalur utuh.
            val sep = trimmed.indexOf("://")
            if (sep > 0) {
                trimmed.substring(0, sep).lowercase() +
                    trimmed.substring(sep)
            } else {
                trimmed
            }
        }
        .filter {
            // URL tunggal berplafon 8192 (issue #2764, pola
            // capGrabUrl): kandidat raksasa dibuang utuh,
            // bukan diteruskan ke probe/intent.
            it.length <= 8192 &&
                (it.startsWith("http://") || it.startsWith("https://"))
        }
        .distinct()
        .take(200)
        .toList()

/** Jumlah URL unik melewati plafon 8192 yang dibuang
 *  [extractUrls] (issue #2825): pindai + trim + normalisasi
 *  skema yang sama, supaya hitungan penolakan yang disebut
 *  ke pengguna persis yang hilang dari daftar. Murni. */
internal fun countTooLongUrls(text: String): Int =
    URL_PATTERN.findAll(text.take(262_144))
        .map { match ->
            val trimmed = trimUrlCandidate(match.value)
            val sep = trimmed.indexOf("://")
            if (sep > 0) {
                trimmed.substring(0, sep).lowercase() +
                    trimmed.substring(sep)
            } else {
                trimmed
            }
        }
        .filter {
            it.length > 8192 &&
                (it.startsWith("http://") || it.startsWith("https://"))
        }
        .distinct()
        .count()

// Tak peka huruf pada skema (issue #1014): gerbang engine
// sendiri menerima skema tak peka huruf, jadi URL tempelan
// HTTPS:// yang sah tidak boleh gugur di ekstraktor ini.
private val URL_PATTERN =
    Regex("https?://[^\\s\"'<>]+", RegexOption.IGNORE_CASE)
