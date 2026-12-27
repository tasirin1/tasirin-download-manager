@file:SuppressLint("UseKtx")

package com.tasirin.httpdownloadmanager

import android.annotation.SuppressLint
import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.drawable.Drawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.PowerManager
import android.os.StatFs
import android.os.storage.StorageManager
import android.provider.DocumentsContract
import android.provider.Settings
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Spinner
import android.widget.ImageView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import com.tasirin.httpdownloadmanager.data.DownloadState
import com.tasirin.httpdownloadmanager.databinding.ActivitySettingsBinding
import com.tasirin.httpdownloadmanager.download.DownloadService
import com.tasirin.httpdownloadmanager.remote.HttpControlServer
import com.tasirin.httpdownloadmanager.remote.ServerSecurity
import com.tasirin.httpdownloadmanager.util.Formats
import com.tasirin.httpdownloadmanager.util.FileNames
import com.tasirin.httpdownloadmanager.util.StoragePrefs
import com.tasirin.httpdownloadmanager.util.Permissions
import com.tasirin.httpdownloadmanager.util.Updater
import com.tasirin.httpdownloadmanager.util.VolumePaths
import com.tasirin.httpdownloadmanager.util.OpenDocumentTreePersistable
import com.tasirin.httpdownloadmanager.util.safGrantStillNeeded
import com.tasirin.httpdownloadmanager.util.applyEdgeToEdge
import com.tasirin.httpdownloadmanager.util.setupSpinner
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.tasirin.httpdownloadmanager.util.whiteNavigationIcon
import com.tasirin.httpdownloadmanager.util.SpeedOptions

/** Halaman pengaturan: server remote, keamanan, log, unduhan, dan penyimpanan. */
class SettingsActivity : AppCompatActivity() {

    private lateinit var binding: ActivitySettingsBinding

    // Ikon toggle ter-cache (issue #1395): renderToggle dipanggil untuk
    // belasan tombol pada tiap renderChecks/onResume — getDrawable +
    // mutate + setTint per tombol per render mubazir untuk dua ikon
    // statis yang selalu sama. Dibuat malas sekali per activity, sudah
    // di-mutate (lepas dari pool resource bersama) dan di-tint final.
    private val toggleCheckIcon by lazy {
        ContextCompat.getDrawable(this, R.drawable.ic_check)?.mutate()?.apply {
            setTint(ContextCompat.getColor(this@SettingsActivity, R.color.white))
        }
    }
    private val toggleCloseIcon by lazy {
        ContextCompat.getDrawable(this, R.drawable.ic_close)?.mutate()?.apply {
            setTint(ContextCompat.getColor(this@SettingsActivity, R.color.text_secondary))
        }
    }

    /** Instance drawable per tombol dari templat ter-cache di atas
     *  (issue #1475): satu instance Drawable hanya punya satu pemilik
     *  bounds/callback, jadi templat yang sama tak boleh dipasang
     *  sebagai compound drawable belasan tombol sekaligus (ikon bisa
     *  hilang/melompat antar-tombol). newDrawable dari constantState
     *  templat murah (tanpa muat resource dan tint ulang) dan tiap
     *  tombol memegang instansnya sendiri; keadaan templat tak pernah
     *  diubah sesudah dibuat, jadi berbagi constantState aman. */
    private fun freshToggleIcon(template: Drawable?): Drawable? =
        template?.constantState?.newDrawable()?.mutate()?.apply {
            // Bounds wajib dipasang pemanggil sebelum compound
            // drawable (issue #2488): kontrak setCompoundDrawables*
            // tak memasang bounds intrinsik sendiri di semua jalur,
            // jadi tanpa ini ikon ujung toggle bisa tak tampil.
            setBounds(
                0, 0,
                intrinsicWidth.coerceAtLeast(0),
                intrinsicHeight.coerceAtLeast(0)
            )
        }

    private var activeStorageInput: EditText? = null
    private var storagePathEdited = false
    // #2013: penanda dialog izin path utama — dialog itu tampil
    // sebelum baris Extra/Galeri dinilai, jadi onCancel-nya tak bisa
    // menandai baris izin langsung (feedback belum ada). Feedback
    // disimpan di mainOfferFeedback saat sudah dihitung; onCancel
    // menandainya bila sudah ada, atau menaikkan mainOfferCancelled
    // supaya saveSettings menandainya sesudah feedback dihitung
    // (batal datang lebih dulu dari hop IO).
    private var mainOfferFeedback: VolumePaths.FolderSaveFeedback? = null
    private var mainOfferCancelled = false
    // #2141: penanda dialog izin path utama sudah ditawarkan dalam
    // Simpan ini — feedback cabang folder tak pernah dihitung bila
    // hanya path utama yang gagal (Extra+Galeri sah), jadi
    // handlePermissionOfferReturn tak bisa mengandalkan
    // mainOfferFeedback saja: tanpa penanda ini, kembali dari halaman
    // izin sesudah OK pada dialog path utama tak menindak apa pun
    // (tak simpan-ulang bila izin ada, tak ada penanda bila ditolak).
    // Dinaikkan applyStoragePathRaw saat dialog ditawarkan, direset di
    // awal tiap Simpan seperti penanda di atas, dan dikonsumsi sekali
    // jalan di onResume bersama permissionOfferAccepted.
    private var mainPathOfferPending = false
    // #2118: penanda tombol OK pada dialog tawaran izin Simpan —
    // ditekan berarti pengguna membuka halaman izin sistem, dan
    // onResume sesudahnya wajib menindaklanjuti feedback yang
    // tertunda (simpan ulang bila izin kini ada, tandai bila tidak),
    // karena tombol OK — tidak seperti batal — tak memanggil onCancel
    // sehingga baris izin tak pernah ditandai. Hanya dinaikkan oleh
    // kedua dialog Simpan (cabang folder + path utama); dialog
    // tawaran lain (pemilih folder, saklar full-access) tak
    // menyentuhnya. Direset di awal tiap Simpan seperti dua penanda
    // di atas, dan dikonsumsi sekali jalan di onResume.
    private var permissionOfferAccepted = false
    // #2144: penanda + state tertunda tawaran izin dari PEMILIH
    // folder (cabang !isDir di onExtraFolderPicked) — cermin
    // permissionOfferAccepted/mainOfferFeedback untuk dialog Simpan,
    // tetapi dipisah: dialog Simpan tak punya feedback untuk folder
    // pemilih, dan pengunci PermissionOfferReturnTest menghitung tepat
    // dua penaik permissionOfferAccepted di berkas ini. Dinaikkan
    // onConfirm dialog tawaran pemilih, dikonsumsi sekali jalan di
    // onResume lewat handlePickerPermissionOfferReturn. Tak disimpan
    // di onSaveInstanceState — sama seperti penanda Simpan: proses
    // mati saat halaman sistem terbuka membuat tawaran itu gugur dan
    // pengguna memilih ulang.
    private var pickerOfferAccepted = false
    private var pendingPickerFolderPath: String? = null
    private var pendingPickerFolderInput: EditText? = null
    // #2031: penanda path utama gagal tersimpan — applyStoragePathRaw
    // menaikkannya bila normalisasi path utama gagal (tak sah, atau
    // ditawari izin karena volume sekunder tanpa "All files access"),
    // dan #2066 bila kolomnya dikosongkan (path kosong tak disimpan),
    // supaya toast akhir saveSettings tak menutupinya dengan
    // "Settings saved". Direset tiap Simpan seperti dua penanda di
    // atas; hanya applyStoragePathRaw yang menaikkannya.
    private var mainPathSaveFailed = false
    private var updatingStorageInput = false

    // Referensi spinner + kolom User-Agent untuk penyegaran
    // onResume (issue #1840): diisi wireDownloadSettings, dan
    // uaPresetValues menyalin nilai preset dari daftar lokal di
    // sana agar pemetaan pref -> indeks spinner menilai dari
    // sumber yang sama di wiring awal dan di penyegaran.
    private var spinnerUserAgent: Spinner? = null
    private var customUaInput: EditText? = null
    // Penanda seleksi UA programatik dari penyegaran prefs
    // (issue #2822, pola updatingPortInput): listener spinner
    // tak boleh memperlakukan penyegaran sebagai pilihan
    // pengguna (merebut fokus + flush teks kolom lama).
    // Callback Spinner bisa terposting sesudah setSelection
    // kembali, jadi posisi yang diharapkan ikut disimpan dan
    // dikonsumsi callback pertamanya; callback posisi lain
    // membatalkannya.
    private var updatingUaSelection = false
    private var uaProgrammaticPosition = -1
    // Flush debounce UA kustom (issue #2484): diisi wireDownloadSettings
    // dengan penutup atas runnable debounce-nya, dipanggil wireSave +
    // onPause agar ketikan <450 ms sebelum Simpan/Back tak hilang.
    private var flushCustomUa: (() -> Unit)? = null
    // Toast hibah SAF Extra folder sudah ditampilkan untuk keadaan
    // yang sedang berlaku (issue #2487): onResume berjalan tiap
    // kembali dari Log/pemilih/izin, jadi tanpa penanda ini toast
    // LONG yang sama menumpuk berulang. Direset saat keadaannya
    // sembuh, supaya kemunculan berikutnya tetap diberitahu sekali.
    private var extraFolderSafGrantToastShown = false
    private var uaPresetValues: List<String> = emptyList()

    // Bendera kotor kolom port (issue #1552, dipersempit #1654):
    // menyala HANYA sesudah pengguna mengetik di kolom port.
    // Spinner TIDAK menyalakannya — nilainya langsung tersimpan
    // saat dipilih, jadi penyegaran onResume tak boleh diblokir
    // olehnya: bila spinner menyalakan bendera ini, kolom port
    // berhenti disegarkan dari prefs selama sisa sesi dan Simpan
    // menulis-balik port basi + me-restart server, membatalkan
    // perubahan port dari remote web (issue #1654). Selama
    // menyala onResume TIDAK menyegarkan kolom itu dari prefs
    // (ketikan pengguna tak boleh ditimpa); selama bersih onResume
    // menyegarkan, karena prefs bisa berubah dari remote web selama
    // layar ini tertutup dan saveSettings membaca kolom port dari
    // VIEW — teks basi yang disimpan menulis balik port lama +
    // me-restart server, membatalkan perubahan dari remote (kelas
    // baca-segar #1000/#1010).
    private var formEdited = false
    private var updatingPortInput = false

    // Cache IP LAN agar enumerasi NetworkInterface tak jalan di main thread
    // tiap renderServer/onResume (10-100ms+ jank di HP lama, parah di Android 6
    // dengan banyak interface). TTL 10 detik, refresh async dengan guard gen.
    private var cachedLanIps: List<String> = emptyList()
    private var cachedLanIpsAt: Long = 0
    private var lanIpGen = 0

    // Nilai baris folder dinamis yang dipulihkan dari bundle keadaan
    // (issue #1327): baris dibangun dari sini bila ada, bukan dari prefs.
    private var restoredExtraFolders: List<String>? = null
    private var restoredGalleryFolders: List<String>? = null

    // Jumlah baris folder saat onSaveInstanceState (issue #2179):
    // folderInputValues membuang baris kosong, jadi hitungan inilah
    // yang membuat baris kosong bisa dibuat ulang saat pulih. -1 =
    // tak ada bundle / bundle lama tanpa kunci ini (jangan tambah).
    private var restoredExtraFolderCount: Int = -1
    private var restoredGalleryFolderCount: Int = -1

    // Posisi baris Extra yang sedang menunggu hasil pemilih folder,
    // dipulihkan dari bundle keadaan (issue #1932): EditText tak bisa
    // disimpan ke bundle, jadi yang disimpan adalah peringkatnya di
    // antara nilai tersimpan + apakah barisnya kosong (pola
    // pendingMoveId di MainActivity, issue #241).
    private var restoredPendingExtraFolderIndex: Int = -1
    private var restoredPendingExtraFolderEmpty: Boolean = false

    // Bendera kotor + teks kolom path utama/port yang dipulihkan dari
    // bundle keadaan (issue #2209): bendera kotor adalah field biasa
    // yang tak masuk bundle, jadi sesudah proses mati instance baru
    // membacanya false dan onResume → refreshFormFromPrefs menimpa
    // ketikan yang belum disimpan dengan nilai prefs. Rotasi TIDAK
    // memicu ini — SettingsActivity mendeklarasikan configChanges di
    // manifest, jadi rotasi tak membuat ulang activity; pemicu yang
    // benar adalah kematian proses (sistem membunuh proses di latar /
    // "Don't keep activities"). Teks disimpan eksplisit (bukan hanya
    // mengandalkan pemulihan keadaan view bawaan Android) supaya
    // ketikan selamat walau pemulihan view itu tak terjadi; teks
    // hanya diterapkan bila benderanya kotor — bila bersih, onResume
    // tetap menyegarkan dari prefs seperti biasa.
    private var restoredStoragePathEdited = false
    private var restoredFormEdited = false
    private var restoredStoragePathText: String? = null
    private var restoredPortText: String? = null

    // Bendera kotor + teks UA kustom yang dipulihkan dari bundle
    // keadaan (issue #2242, pola #2209): ketikan UA kustom hanya
    // ditulis ke prefs lewat debounce 450 ms, jadi bila proses mati
    // di dalam jendela itu teksnya belum tersimpan di mana pun —
    // tanpa kunci bundle ia kembali ke nilai prefs lama tanpa
    // pemberitahuan. Bendera kotor menjaga onResume →
    // refreshUserAgentFromPrefs tak menimpa ketikan yang dipulihkan
    // (penjaga fokus saja tak cukup: fokus belum tentu pulih
    // sesudah proses mati). Teks hanya dipakai bila benderanya
    // kotor; bila bersih, onResume tetap menyegarkan dari prefs
    // seperti biasa.
    private var customUaEdited = false
    private var restoredCustomUaEdited = false
    private var restoredCustomUaText: String? = null

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        // Penolakan permanen izin WRITE API 23-28 (issue #2994):
        // Android langsung menolak tanpa dialog, jadi ketukan
        // saklar full-access/tombol izin tampak mati senyap.
        // Tawarkan halaman pengaturan aplikasi sebagai jalan
        // keluar; hasil lain cukup menyegarkan tampilan.
        val writeGranted =
            results[Manifest.permission.WRITE_EXTERNAL_STORAGE]
        if (writeGranted != null &&
            Permissions.writePermissionPermanentlyDenied(
                Build.VERSION.SDK_INT,
                writeGranted,
                shouldShowRequestPermissionRationale(
                    Manifest.permission.WRITE_EXTERNAL_STORAGE
                )
            ) && !isFinishing && !isDestroyed
        ) {
            offerWritePermissionSettings()
        }
        if (!isFinishing && !isDestroyed) {
            renderServer()
            renderChecks()
        }
    }

    // Baris Extra folder yang sedang menunggu hasil pemilih folder SAF
    // (issue #1846): satu slot karena pemilih hanya dibuka satu kali
    // jalan; dikosongkan di semua jalan keluar callback.
    private var pendingExtraFolderInput: EditText? = null

    // Pemilih volume sekali jalan (issue #2088): ketuk Pilih kedua
    // selama pemuatan volume di IO / dialog volume / pemilih SAF masih
    // berjalan diabaikan — slot penunggu hanya satu, jadi ketuk kedua
    // tanpa gerbang menimpa baris tujuan dan hasil pilih mendarat di
    // baris yang salah, sementara dialog pertama tertinggal menumpuk.
    // Flag ini sengaja TIDAK disimpan di onSaveInstanceState: bila
    // proses mati saat pemilih terbuka, pemilihnya sudah tak ada dan
    // ketuk baru harus bisa jalan lagi (slot basi yang dipulihkan
    // #1932 tertimpa seperti sebelumnya). Dikosongkan di semua jalan
    // keluar yang mengosongkan slot di atas.
    private var volumeChooserInFlight = false

    // Generasi Simpan (issue #2117, residu #2087): naik satu tiap kali
    // satu Simpan selesai dengan sukses (di wireSave, sesudah
    // saveSettings). Permintaan pilih Extra folder yang dimulai pada
    // generasi lama lalu mendarat sesudah Simpan itu selesai adalah
    // basi — hasilnya ditolak, bukan tampil seolah tersimpan. Hanya
    // disentuh dari main thread (ketuk Pilih, coroutine pemilih, dan
    // Simpan sama-sama jalan di main).
    private var settingsSaveEpoch = 0

    // Generasi saat permintaan pilih Extra folder dimulai (issue
    // #2117): dicatat saat ketuk Pilih, dicek sesudah tiap hop
    // (pemuatan volume di showVolumeChooser, hasil SAF di
    // onExtraFolderPicked saat kembali + tepat sebelum setText).
    // Sengaja TIDAK disimpan di onSaveInstanceState seperti
    // volumeChooserInFlight: bila proses mati saat pemilih terbuka,
    // pemilihnya sudah tak ada dan generasi keduanya kembali 0.
    private var pendingExtraFolderEpoch = 0

    // Coroutine pemilih volume yang sedang berjalan (issue #2117):
    // Simpan membatalkannya saat ditekan, supaya dialog volume tak
    // muncul sesudah Simpan selesai. Job yang sudah selesai (dialog
    // sudah tampil) tak disentuh — isActive-nya false.
    private var volumeChooserJob: Job? = null

    // Job resolusi hasil pemilih folder Extra yang masih berjalan
    // (issue #2056, residu #2041): satu job per hasil pilih yang
    // kembali — tombol Pilih baris LAIN tetap aktif selama hop IO
    // baris pertama, jadi bisa ada lebih dari satu job sekaligus.
    // Hanya disentuh dari main thread (callback pemilih dan coroutine
    // Simpan sama-sama jalan di main): didaftarkan sinkron sesudah
    // launch di onExtraFolderPicked, ditunggu (join) + dibersihkan
    // di wireSave sebelum snapshot folder dibaca. Tanpa daftar ini,
    // Simpan yang ditekan selama hop IO membaca nilai lama baris
    // tujuan, lalu setText hasil pilih mendarat sesudah snapshot —
    // toast berkata "Settings saved" padahal prefs berisi nilai lama.
    private val extraFolderPickerJobs = mutableSetOf<Job>()

    private val extraFolderPicker = registerForActivityResult(
        OpenDocumentTreePersistable()
    ) { uri -> onExtraFolderPicked(uri) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Baris folder dinamis tak punya id unik sehingga pemulihan
        // keadaan bawaan Android tak menjangkaunya: tanpa ini, path yang
        // sudah diketik tetapi belum disimpan hilang senyap saat
        // aktivitas dibuat ulang / proses mati (issue #1327).
        restoredExtraFolders =
            savedInstanceState?.getStringArrayList(STATE_EXTRA_FOLDERS)
        restoredGalleryFolders =
            savedInstanceState?.getStringArrayList(STATE_GALLERY_FOLDERS)
        restoredExtraFolderCount =
            savedInstanceState?.getInt(STATE_EXTRA_FOLDER_COUNT, -1) ?: -1
        restoredGalleryFolderCount =
            savedInstanceState?.getInt(STATE_GALLERY_FOLDER_COUNT, -1) ?: -1
        restoredPendingExtraFolderIndex =
            savedInstanceState?.getInt(STATE_PENDING_EXTRA_FOLDER_INDEX, -1) ?: -1
        restoredPendingExtraFolderEmpty =
            savedInstanceState?.getBoolean(STATE_PENDING_EXTRA_FOLDER_EMPTY, false) ?: false
        restoredStoragePathEdited =
            savedInstanceState?.getBoolean(STATE_STORAGE_PATH_EDITED, false) ?: false
        restoredFormEdited =
            savedInstanceState?.getBoolean(STATE_FORM_EDITED, false) ?: false
        restoredStoragePathText = savedInstanceState?.getString(STATE_STORAGE_PATH_TEXT)
        restoredPortText = savedInstanceState?.getString(STATE_PORT_TEXT)
        restoredCustomUaEdited =
            savedInstanceState?.getBoolean(STATE_CUSTOM_UA_EDITED, false) ?: false
        restoredCustomUaText = savedInstanceState?.getString(STATE_CUSTOM_UA_TEXT)
        binding = ActivitySettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)
        applyEdgeToEdge(binding.root)
        setSupportActionBar(binding.toolbar)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        binding.toolbar.whiteNavigationIcon()

        renderServer()
        wireServerSwitch()
        wireServerChecks()
        binding.btnLog.setOnClickListener {
            startActivity(Intent(this, LogActivity::class.java))
        }
        binding.btnCleanup.setOnClickListener {
            // Gerbang muatan awal (issue #1293): selama parse+dekripsi
            // antrean belum selesai, daftar item kosong-palsu dan cleanup
            // akan menilai semua .part sebagai yatim — progres unduhan
            // jeda/antre bisa terhapus. Pola gerbang yang sama dengan
            // stopServiceIfIdle di berkas ini.
            if (!App.engine.isInitialLoadComplete()) {
                binding.cleanupResult.setText(R.string.cleanup_wait_load)
                return@setOnClickListener
            }
            binding.btnCleanup.isEnabled = false
            binding.cleanupResult.setText(R.string.cleanup_running)
            lifecycleScope.launch {
                val (files, bytes) = withContext(Dispatchers.IO) { cleanupJunkFiles() }
                binding.cleanupResult.text = if (files > 0) {
                    resources.getQuantityString(
                        R.plurals.cleanup_done, files, files, Formats.bytes(bytes)
                    )
                } else {
                    getString(R.string.cleanup_empty)
                }
                binding.btnCleanup.isEnabled = true
            }
        }
        // Gallery folder rows (same pattern as extra folders)
        val galleryBox = findViewById<LinearLayout>(R.id.gallery_folders_container)
        (restoredGalleryFolders ?: StoragePrefs.getGalleryFolders(this))
            .forEach { addGalleryFolderRow(galleryBox, it) }
        // #2179: buat ulang baris Galeri kosong yang hilang dari
        // STATE_GALLERY_FOLDERS (folderInputValues membuang yang
        // kosong) — jumlahnya dari STATE_GALLERY_FOLDER_COUNT.
        repeat(emptyRowsToRestore(restoredGalleryFolderCount, galleryBox.childCount)) {
            addGalleryFolderRow(galleryBox, "")
        }
        restoredGalleryFolderCount = -1
        findViewById<Button>(R.id.btn_add_gallery_folder).setOnClickListener {
            if (galleryBox.childCount >= StoragePrefs.MAX_FOLDER_ROWS) {
                Toast.makeText(
                    this, R.string.folder_limit_reached, Toast.LENGTH_SHORT
                ).show()
            } else {
                addGalleryFolderRow(galleryBox, "")
            }
        }

        wireDownloadSettings()
        wireStorageSection()
        wireSave()
        binding.btnCheckUpdate.setOnClickListener { checkForUpdate() }
        setupCollapsibleSections()
        setupQuickNav()
        binding.btnOpenRemote.setOnClickListener { openRemoteNow() }
        binding.btnCopyUrl.setOnClickListener { copyRemoteUrl() }
    }

    override fun onResume() {
        super.onResume()
        // Antrean dialog Settings jalan sesudah dialog update
        // tutup (issue #2995): slot dialog satu layar bersama.
        // Baris status update menerima vonis dari layar mana
        // pun (issue #3062), bukan hanya cek layar ini.
        com.tasirin.httpdownloadmanager.util.UpdateFlow
            .registerUpdateStatusListener(this) { status ->
                if (!isFinishing && !isDestroyed) {
                    binding.updateStatus.text = status
                }
            }
        com.tasirin.httpdownloadmanager.util.UpdateFlow
            .registerDialogDismissedListener(this) {
                drainPendingDialogRetries(attachUpdateIfIdle = false)
            }
        // Antrean yang tertahan selagi STOPPED (issue #3060)
        // jalan sekarang layar terlihat lagi, sebelum sesi
        // update ditempel: urutan slot tetap antrean dulu.
        drainPendingDialogRetries(attachUpdateIfIdle = false)
        // Sesi unduh update yang tertunda (rotasi/Home/kembali
        // dari installer) ditempel ulang ke layar ini (issue
        // #2630); tanpa sesi ini no-op.
        com.tasirin.httpdownloadmanager.util.UpdateFlow
            .attachPending(this) { status ->
                binding.updateStatus.text = status
            }
        if (Permissions.syncFullAccessAfterGrant(this)) {
            runCatching { App.httpServer.invalidateFsRootsCache() }
        } else {
            // Pencabutan izin sistem di luar aplikasi tak melewati sync
            // di atas (issue #1887): buang cache root bila akses penuh
            // yang berlaku kini berbeda dari saat cache dibangun.
            runCatching { App.httpServer.invalidateFsRootsCacheIfFullAccessChanged() }
        }
        renderServer()
        renderChecks()
        refreshFormFromPrefs()
        // Folder Extra volume sekunder tanpa hibah SAF (issue #2424):
        // beri tahu saat Settings dibuka, bukan hanya sesudah Simpan —
        // pemilik bisa saja membuka Settings hanya untuk memilih ulang.
        // Sekali per keadaan (issue #2487): onResume juga jalan tiap
        // kembali dari Log/pemilih folder/halaman izin, dan toast
        // LONG yang sama tak boleh menumpuk di tiap kepulangan itu.
        if (extraFolderNeedsSafGrant()) {
            if (!extraFolderSafGrantToastShown) {
                extraFolderSafGrantToastShown = true
                Toast.makeText(
                    this, R.string.storage_extra_needs_saf_grant, Toast.LENGTH_LONG
                ).show()
            }
        } else {
            extraFolderSafGrantToastShown = false
        }
        // #2118: kembali dari halaman izin sistem sesudah OK pada
        // dialog tawaran izin Simpan — simpan ulang baris yang kini
        // sah, atau tandai baris izin bila izin tetap tak ada.
        handlePermissionOfferReturn()
        // #2144: hal yang sama untuk tawaran izin pemilih folder —
        // terapkan folder pilihan bila izin kini ada, atau ingatkan
        // memilih ulang bila izin tetap tak ada.
        handlePickerPermissionOfferReturn()
    }

    override fun onPause() {
        // Ketikan UA kustom hanya sampai ke prefs lewat debounce
        // 450 ms (issue #2484): Back/Home di dalam jendela itu
        // membuangnya diam-diam karena runnable menempel pada view
        // yang lepas. Flush di sini menutup semua jalan keluar,
        // termasuk Simpan lalu Back cepat.
        flushCustomUa?.invoke()
        super.onPause()
    }

    override fun onDestroy() {
        // Pendengar tutup dialog update menangkap activity ini
        // (issue #2995); lepas agar sesi singleton tak menahannya.
        com.tasirin.httpdownloadmanager.util.UpdateFlow
            .clearDialogDismissedListener(this)
        com.tasirin.httpdownloadmanager.util.UpdateFlow
            .clearUpdateStatusListener(this)
        pendingDialogRetries.clear()
        super.onDestroy()
    }

    // Penjaga dialog-tampil (issue #2386): dialog asinkron (hasil
    // cek update, pemilih volume, diagnostik) tak boleh menumpuk di
    // atas dialog modal yang sedang terbuka. Satu slot dialog per
    // layar bersama dialog update (issue #2995): yang datang saat
    // slot terisi diantre pemanggil lewat pendingDialogRetries,
    // bukan dibuang senyap.
    private var activeSettingsDialog: AlertDialog? = null

    // Dialog yang tertahan dialog lain dan wajib tampil
    // sesudahnya (issue #2696), bukan dibuang seolah batal.
    private val pendingDialogRetries = ArrayDeque<() -> Unit>()

    /** Jalankan antrean dialog tertunda sampai slot terisi
     *  atau antrean habis (issue #3060/#3061):
     *  hanya di activity STARTED — drain dari dismiss dialog
     *  update bisa mendarat selagi Settings STOPPED di back
     *  stack (dialog update dipindah ke Main), dan dialog
     *  hasil antrean tak boleh lahir tak terlihat di sana.
     *  Antrean dipertahankan dan dijalankan onResume berikutnya.
     *  Slot yang masih terisi juga menahan drain tanpa
     *  menggeser urutan antrean. [attachUpdateIfIdle] hanya
     *  dari dismiss dialog Settings: dismiss dialog update
     *  sendiri tak boleh ditempel ulang di sini (tawaran yang
     *  baru ditutup untuk installer akan lahir lagi). */
    private fun drainPendingDialogRetries(attachUpdateIfIdle: Boolean) {
        if (isFinishing || isDestroyed) {
            pendingDialogRetries.clear()
            return
        }
        if (!lifecycle.currentState
                .isAtLeast(Lifecycle.State.STARTED)
        ) {
            return
        }
        val updateFlow =
            com.tasirin.httpdownloadmanager.util.UpdateFlow
        // Loop, bukan satu langkah (issue #3061): retry yang
        // berakhir tanpa dialog (pemilih volume yang kalah
        // gerbang Simpan/generasi hanya toast) tak boleh
        // membuat sisa antrean dan presentasi update macet
        // sampai dialog lain kebetulan tutup.
        while (activeSettingsDialog?.isShowing != true &&
            !updateFlow.isDialogShowingOn(this)
        ) {
            val retry = pendingDialogRetries.removeFirstOrNull()
                ?: break
            retry.invoke()
            // Retry pemilih volume yang lolos gerbang berjalan
            // async memuat volume: tunggu hasilnya (dialognya
            // tampil, atau cabang toast-nya men-drain lagi)
            // agar urutan antrean tak dilompati dialog berikut.
            if (volumeChooserInFlight &&
                activeSettingsDialog?.isShowing != true
            ) {
                return
            }
        }
        if (attachUpdateIfIdle &&
            activeSettingsDialog?.isShowing != true &&
            !updateFlow.isDialogShowingOn(this)
        ) {
            // Slot kosong: presentasikan sesi update yang
            // tertunda dialog ini (issue #2995).
            updateFlow.attachPending(this) { status ->
                binding.updateStatus.text = status
            }
        }
    }

    private fun AlertDialog.Builder.showOnce(): AlertDialog? {
        val updateFlow =
            com.tasirin.httpdownloadmanager.util.UpdateFlow
        if (updateFlow.dialogSlotAction(
                activeSettingsDialog?.isShowing == true,
                updateFlow.isDialogShowingOn(this@SettingsActivity)
            ) == com.tasirin.httpdownloadmanager.util.UpdateFlow.DialogSlotAction.QUEUE
        ) {
            return null
        }
        val dialog = create()
        activeSettingsDialog = dialog
        // Daftarkan ke UpdateFlow (issue #2995) agar dialog
        // update menunggu slot ini kosong, bukan menumpuk.
        updateFlow.registerExternalDialog(this@SettingsActivity, dialog)
        dialog.setOnDismissListener {
            if (activeSettingsDialog === dialog) {
                activeSettingsDialog = null
            }
            drainPendingDialogRetries(attachUpdateIfIdle = true)
        }
        dialog.show()
        return dialog
    }

    /** Konfirmasi sebelum perubahan yang MELEBARKAN akses server
     *  (issue #1652): mematikan penegakan PIN / read-only, atau
     *  menyalakan full-access, sebelumnya cukup satu ketuk dan
     *  server yang sedang jalan langsung terbuka. Batal = pref tak
     *  berubah; renderChecks() mengembalikan tampilan toggle ke
     *  keadaan pref (klik CheckBox sempat membalik tampilan). */
    private fun confirmWidenAccess(messageRes: Int, onConfirm: () -> Unit) {
        AlertDialog.Builder(this)
            .setMessage(messageRes)
            .setNegativeButton(R.string.cancel) { _, _ -> renderChecks() }
            .setPositiveButton(R.string.ok) { _, _ -> onConfirm() }
            .showOnce() ?: renderChecks()
    }

    /** Dialog penjelasan sebelum membuka halaman izin "All files access" sistem:
     *  justifikasi harus kontekstual (saat pengguna meminta fitur file manager),
     *  bukan prompt otomatis saat aplikasi dibuka (pola yang dicurigai Play Protect).
     *  Pesan bisa diganti lewat [messageRes]: pemilih folder / Simpan yang gagal
     *  karena folder tak terlihat memakai pesan sebabnya (issue #1849), bukan
     *  pesan umum file manager. [onConfirm] jalan bila tombol OK ditekan DAN
     *  halaman sistem benar-benar terbuka (issue #2118): pemanggil Simpan
     *  memakainya untuk menandai bahwa pengguna sedang menuju halaman izin,
     *  supaya onResume bisa menindaklanjuti feedback yang tertunda — batal
     *  tetap lewat [onCancel]. Urutan parameter dijaga (onConfirm sebelum
     *  onCancel) supaya trailing lambda di pemanggil lama tetap terikat ke
     *  onCancel, bukan ke onConfirm. */
    private fun offerSystemAllFilesAccess(
        messageRes: Int = R.string.storage_hint_all_files,
        onConfirm: (() -> Unit)? = null,
        onCancel: (() -> Unit)? = null
    ) {
        AlertDialog.Builder(this)
            .setTitle(R.string.settings_fs_full_access)
            .setMessage(messageRes)
            .setPositiveButton(R.string.ok) { _, _ ->
                // #2118: onConfirm hanya bila halaman sistem
                // benar-benar terbuka — bila gagal dibuka, pengguna
                // tetap di layar ini dan tak ada "kembali" yang
                // perlu ditindaklanjuti di onResume.
                if (Permissions.requestAllFilesAccess(this)) {
                    onConfirm?.invoke()
                } else {
                    Toast.makeText(this, R.string.settings_open_system_failed, Toast.LENGTH_LONG).show()
                }
            }
            .setNegativeButton(R.string.cancel) { _, _ -> onCancel?.invoke() }
            .setOnCancelListener { onCancel?.invoke() }
            // Dialog lain sedang tampil bukan penolakan pengguna
            // (issue #2696): antrekan tawaran ini sesudah dialog
            // itu tutup, jangan panggil onCancel.
            .showOnce() ?: pendingDialogRetries.add {
                offerSystemAllFilesAccess(messageRes, onConfirm, onCancel)
            }
    }

    /** #2013: tandai baris izin (+ toast) saat dialog izin path utama
     *  dibatalkan — cermin onCancel dialog cabang folder (#1970).
     *  Penjaga finishing diulang: batal bisa mendarat sesudah activity
     *  finishing. */
    private fun markCancelledPermissionRows(feedback: VolumePaths.FolderSaveFeedback) {
        if (isFinishing || isDestroyed) return
        feedback.extraPermissionRow?.let {
            markInvalidFolderRow(R.id.extra_folders_container, it)
        }
        feedback.galleryPermissionRow?.let {
            markInvalidFolderRow(R.id.gallery_folders_container, it)
        }
        val firstPermissionRow = feedback.extraPermissionRow
            ?: feedback.galleryPermissionRow
        if (firstPermissionRow != null) {
            Toast.makeText(
                this,
                getString(R.string.storage_text_folder_invalid_row, firstPermissionRow),
                Toast.LENGTH_LONG
            ).show()
        }
    }

    /** #2141: tandai kolom path utama (+ toast) saat tawaran izinnya
     *  ditolak / izin tetap tak ada sesudah kembali dari halaman
     *  sistem — cermin markCancelledPermissionRows untuk baris
     *  Extra/Galeri, yang tak mengenal kolom utama (bukan baris di
     *  kontainer). Penanda error dibersihkan refreshActiveStorageUi
     *  saat kolom ditulis ulang dari prefs (Simpan sukses / gagal
     *  tulis), jadi tak menempel sesudah path diperbaiki. Penjaga
     *  finishing diulang: kembali bisa mendarat sesudah activity
     *  finishing. */
    private fun markMainPathPermissionDenied() {
        if (isFinishing || isDestroyed) return
        val input = findViewById<EditText>(R.id.input_storage_path)
        val raw = input.text?.toString()?.trim().orEmpty()
        if (raw.isEmpty()) return
        input.error = getString(R.string.storage_text_folder_invalid_row, raw)
        Toast.makeText(
            this,
            getString(R.string.storage_text_folder_invalid_row, raw),
            Toast.LENGTH_LONG
        ).show()
    }

    /** #2118: tindak lanjut sekali jalan saat kembali dari halaman
     *  izin sistem sesudah tombol OK pada dialog tawaran izin Simpan
     *  (cabang folder maupun path utama). Jalur OK dulu tak punya
     *  tindak lanjut sama sekali — tidak seperti batal yang menandai
     *  baris lewat onCancel — sehingga baris Extra yang gagal karena
     *  izin tetap tak bertanda dan tak tersimpan, dan satu-satunya
     *  sinyal adalah toast generik "Some folders were not saved".
     *  Bila izin kini ada, baris yang dulu gagal karena izin kini sah:
     *  simpan ulang otomatis (path utama + Extra + Galeri) supaya
     *  tak perlu Simpan kedua; bila izin tetap tak ada, samakan
     *  dengan batal: tandai baris izin + sebutkan barisnya.
     *  #2141: bila HANYA path utama yang gagal, feedback cabang folder
     *  tak pernah ada (Extra+Galeri sah) — jalur ini dulu langsung
     *  return tanpa mengonsumsi bendera dan tanpa menindak apa pun.
     *  Kini penanda tawaran path utama (mainPathOfferPending) yang
     *  menentukan: izin ada berarti simpan ulang lewat retry yang
     *  sama, izin tetap tak ada berarti tandai kolom utama lewat
     *  markMainPathPermissionDenied. Berbeda dengan cabang folder,
     *  Simpan yang masih berjalan tak bisa lagi menyelamatkan path
     *  utama (applyStoragePathRaw sudah lewat sebelum dialog
     *  ditawarkan), jadi cabang ini dikonsumsi + ditindak segera
     *  tanpa menunggu Simpan selesai; bila tawaran path utama pun tak
     *  tertunda, Simpan masih menghitung feedback cabang folder dan
     *  bendera sengaja TAK dikonsumsi seperti sebelumnya.
     *  Penanda dikonsumsi di sini sebelum bercabang, supaya onResume
     *  berikut (mis. kembali dari pemilih folder) tak menyimpan-ulang
     *  nilai kolom yang mungkin sudah diedit pengguna tanpa Simpan.
     *  Bila feedback belum ada (kembali lebih cepat dari hop IO
     *  Simpan yang sedang menghitungnya — butuh putaran halaman
     *  sistem dalam puluhan ms, tak terjangkau manusia), bendera
     *  sengaja TAK dikonsumsi: Simpan yang sedang jalan tetap
     *  menandai barisnya sendiri karena izin yang sudah ada membuat
     *  offerPermission false (lihat planFolderSaveFeedback).
     *  Pengecualian Galeri #2014 tetap berlaku: penandaan ulang di
     *  sini memakai planFolderSaveFeedback yang sama dengan Simpan,
     *  jadi baris Galeri selalu ditandai langsung, bukan ditahan. */
    private fun handlePermissionOfferReturn() {
        if (!permissionOfferAccepted) return
        val feedback = mainOfferFeedback
        if (feedback == null) {
            // #2141: hanya path utama yang gagal karena izin — tak ada
            // feedback cabang folder untuk diolah. Bila tawaran path
            // utama pun tak tertunda, Simpan masih menghitung
            // feedbacknya: jangan konsumsi (lihat KDoc di atas).
            if (!mainPathOfferPending) return
            permissionOfferAccepted = false
            mainPathOfferPending = false
            if (isFinishing || isDestroyed) return
            if (hasFullStorageAccess()) {
                lifecycleScope.launch { retryPendingFolderSaveAfterGrant() }
            } else {
                markMainPathPermissionDenied()
            }
            return
        }
        val mainPending = mainPathOfferPending
        if (!feedback.offerPermission) {
            permissionOfferAccepted = false
            mainOfferFeedback = null
            mainPathOfferPending = false
            return
        }
        permissionOfferAccepted = false
        mainOfferFeedback = null
        mainPathOfferPending = false
        if (isFinishing || isDestroyed) return
        if (hasFullStorageAccess()) {
            lifecycleScope.launch { retryPendingFolderSaveAfterGrant() }
        } else {
            // #2141: bila path utama juga ditawari izin dalam Simpan
            // yang sama, tandai kolomnya seperti baris Extra — tanpa
            // ini penolakan izin hanya menandai Extra/Galeri.
            if (mainPending) markMainPathPermissionDenied()
            markCancelledPermissionRows(feedback)
        }
    }

    /** #2144: tindak lanjut sekali jalan saat kembali dari halaman
     *  izin sistem sesudah tombol OK pada dialog tawaran izin
     *  pemilih folder (cabang !isDir di onExtraFolderPicked).
     *  Cermin handlePermissionOfferReturn untuk alur Simpan, tetapi
     *  dengan state sendiri: dialog Simpan tak punya feedback untuk
     *  folder pemilih, dan penanda Simpan tak boleh dipakai bersama
     *  (penguncinya menghitung tepat dua penaik). Bila izin kini ada,
     *  folder pilihan diterapkan ke baris tujuannya (dengan penjaga
     *  baris-hidup + generasi #2117 yang sama seperti jalur pilih
     *  biasa); bila izin tetap tak ada, pengguna diingatkan memilih
     *  ulang lewat toast — dulu tak ada apa pun. Penanda dikonsumsi
     *  sebelum bercabang supaya onResume berikut tak menerapkan
     *  ulang nilai yang mungkin sudah diedit pengguna. */
    private fun handlePickerPermissionOfferReturn() {
        if (!pickerOfferAccepted) return
        pickerOfferAccepted = false
        val path = pendingPickerFolderPath
        val input = pendingPickerFolderInput
        pendingPickerFolderPath = null
        pendingPickerFolderInput = null
        if (path == null || input == null) return
        if (isFinishing || isDestroyed) return
        if (!hasFullStorageAccess()) {
            Toast.makeText(
                this,
                R.string.storage_pick_permission_declined,
                Toast.LENGTH_LONG
            ).show()
            return
        }
        if (pendingExtraFolderEpoch != settingsSaveEpoch) {
            Toast.makeText(this, R.string.storage_pick_after_save, Toast.LENGTH_LONG).show()
            return
        }
        if (!isExtraFolderRowAlive(input)) {
            Toast.makeText(this, R.string.storage_pick_row_gone, Toast.LENGTH_LONG).show()
            return
        }
        input.setText(path)
        input.setSelection(path.length)
    }

    /** #2118: simpan ulang folder yang tertunda sesudah izin "All
     *  files access" diberikan — cermin blok folder saveSettings
     *  (path utama dulu, lalu Extra + Galeri), tetapi hanya
     *  dijalankan dari onResume sesudah kembali dari halaman izin.
     *  #2177: berjalan NonCancellable seperti Simpan utama
     *  (#902/#823) — Back di tengah hop IO tak boleh membatalkannya
     *  di antara kategori.
     *  Nilai dibaca ulang dari kolom (bukan dari feedback): baris
     *  yang kini sah langsung tersimpan; baris yang tetap gagal
     *  (kini pasti bukan soal izin — izin sudah ada) ditandai +
     *  disebut lewat planFolderSaveFeedback yang sama dengan Simpan,
     *  jadi Galeri tetap ditandai langsung (#2014). Sukses penuh
     *  ditegaskan toast "Settings saved" karena toast akhir Simpan
     *  sebelumnya berkata folder belum tersimpan.
     *  #2143: SEMUA nilai mentah dibaca sebelum hop IO pertama, dan
     *  baris dibekukan + Simpan dikunci selama retry (cermin wireSave):
     *  tanpa ini ketikan selama hop IO ikut tersimpan tanpa Simpan
     *  (snapshot terbelah) dan Simpan biasa bisa ditekan bersamaan. */
    private suspend fun retryPendingFolderSaveAfterGrant() {
        // Tunggu Simpan asal selesai dulu (issue #2482): dialog
        // tawaran izin tampil di tengah saveSettings, jadi kembali
        // dari halaman izin bisa mendarat selagi Simpan asal masih
        // di hop IO berikutnya. Tanpa tunggu ini retry berjalan
        // paralel dengannya (tulis prefs bersamaan, finally yang
        // selesai duluan melepas kunci + beku baris selagi yang
        // lain masih jalan). Cek + klaim kunci di bawah berjalan
        // dalam satu irisan main thread tanpa suspensi di antara,
        // jadi ketuk Simpan tak bisa menyela di tengahnya; retry
        // yang menunggu dibatalkan lifecycleScope bila activity
        // dihancurkan, sama seperti coroutine UI lain.
        while (savingSettings) delay(50L)
        savingSettings = true
        binding.btnSave.isEnabled = false
        binding.btnRemovePin.isEnabled = false
        setFolderRowsEnabled(false)
        try {
            // #2177: seluruh simpan-ulang berjalan NonCancellable
            // (pola Simpan utama #902/#823 di wireSave): tanpa ini
            // Back selama hop IO membatalkan retry di antara kategori
            // — path utama tersimpan, Extra/Galeri tidak (atau
            // sebaliknya) tanpa sinyal apa pun. Umpan balik toast di
            // bawah tetap di luar: ia hanya UI, bukan tulis.
            // Penanda hasil dideklarasi DI LUAR withContext (bukan
            // inline): yang dideklarasi di dalam lambda tak terlihat
            // rantai toast di bawah.
            var extraInvalid = false
            var galleryInvalid = false
            var extraFailedRaw: String? = null
            var galleryFailedRaw: String? = null
            // #2210: kanonik + bendera putus baris gagal — diteruskan
            // ke planFolderSaveFeedback supaya penilaiannya kanonik.
            var extraFailedCanonical: String? = null
            var galleryFailedCanonical: String? = null
            var extraFailedIsDanglingSymlink = false
            var galleryFailedIsDanglingSymlink = false
            withContext(NonCancellable) {
                // #2143: tunggu hasil pemilih folder yang masih resolving
                // (#2056) sebelum snapshot — tanpa join, setText hasil
                // pilih mendarat sesudah snapshot dan prefs berisi nilai lama.
                for (job in extraFolderPickerJobs.toList()) job.join()
                extraFolderPickerJobs.removeAll { it.isCompleted }
                val mainRaw = findViewById<EditText>(R.id.input_storage_path).text?.toString()?.trim().orEmpty()
                val extraRaws = folderInputValues(R.id.extra_folders_container)
                val galleryRaws = folderInputValues(R.id.gallery_folders_container)
                // #2142: reset penanda gagal path utama dari Simpan sebelumnya —
                // retry menilai ulang; tanpa reset, sukses retry tetap terbaca
                // gagal (dan penanda basi bisa menutupi sukses).
                mainPathSaveFailed = false
                applyStoragePathRaw(mainRaw)
                val fullAccess = hasFullStorageAccess()
                withContext(Dispatchers.IO) {
                    val extra = normalizeFolderPaths(extraRaws, createMissing = true, fullAccess = fullAccess, rejectNewline = true)
                    if (extra.paths == null) {
                        extraInvalid = true
                        extraFailedRaw = extra.failedRaw
                        extraFailedCanonical = extra.failedCanonical
                        extraFailedIsDanglingSymlink = extra.failedIsDanglingSymlink
                    } else if (extra.paths != StoragePrefs.getExtraFolders(this@SettingsActivity)) {
                        StoragePrefs.setExtraFolders(this@SettingsActivity, extra.paths)
                    }
                    val gallery = normalizeFolderPaths(galleryRaws, createMissing = false, fullAccess = fullAccess, rejectNewline = true)
                    if (gallery.paths == null) {
                        galleryInvalid = true
                        galleryFailedRaw = gallery.failedRaw
                        galleryFailedCanonical = gallery.failedCanonical
                        galleryFailedIsDanglingSymlink = gallery.failedIsDanglingSymlink
                    } else if (gallery.paths != StoragePrefs.getGalleryFolders(this@SettingsActivity)) {
                        StoragePrefs.setGalleryFolders(this@SettingsActivity, gallery.paths)
                    }
                }
            } // akhir withContext(NonCancellable) #2177
            if (isFinishing || isDestroyed) return
            if (extraInvalid || galleryInvalid) {
                clearInvalidFolderRowErrors(R.id.extra_folders_container)
                clearInvalidFolderRowErrors(R.id.gallery_folders_container)
                // #2210: penilaian soal-izin atas path kanonik.
                val feedback = VolumePaths.planFolderSaveFeedback(
                    extraFailedRaw, galleryFailedRaw, Permissions.needsAllFilesAccess(this),
                    extraFailedCanonical, galleryFailedCanonical,
                    extraFailedIsDanglingSymlink, galleryFailedIsDanglingSymlink
                )
                feedback.extraRowToMark?.let {
                    markInvalidFolderRow(R.id.extra_folders_container, it)
                }
                feedback.galleryRowToMark?.let {
                    markInvalidFolderRow(R.id.gallery_folders_container, it)
                }
                val firstMarked = feedback.extraRowToMark ?: feedback.galleryRowToMark
                if (firstMarked != null) {
                    Toast.makeText(
                        this,
                        getString(R.string.storage_text_folder_invalid_row, firstMarked),
                        Toast.LENGTH_LONG
                    ).show()
                } else {
                    Toast.makeText(this, R.string.storage_text_folder_invalid, Toast.LENGTH_LONG).show()
                }
            } else if (mainPathSaveFailed) {
                // #2142: hanya path utama yang gagal (Extra+Galeri sah) —
                // toast akhir Simpan sebelumnya berkata folder belum
                // tersimpan, jadi retry tak boleh menutupinya dengan
                // "Settings saved"; toast sebab spesifiknya sudah tampil
                // dari applyStoragePathRaw di atas. Cermin rantai akhir
                // saveSettings (foldersNotSaved). Cache root tetap
                // dibuang seperti cabang sukses: Extra/Galeri yang baru
                // tersimpan di retry harus berlaku untuk server.
                clearInvalidFolderRowErrors(R.id.extra_folders_container)
                clearInvalidFolderRowErrors(R.id.gallery_folders_container)
                App.httpServer.invalidateFsRootsCache()
                App.httpServer.invalidateStatusCache()
                Toast.makeText(this, R.string.settings_folders_not_saved, Toast.LENGTH_LONG).show()
            } else {
                clearInvalidFolderRowErrors(R.id.extra_folders_container)
                clearInvalidFolderRowErrors(R.id.gallery_folders_container)
                App.httpServer.invalidateFsRootsCache()
                App.httpServer.invalidateStatusCache()
                // Folder Extra volume sekunder tanpa hibah SAF yang
                // menaungi (issue #2424): tersimpan sebagai path saja
                // tak cukup untuk menulis di sana — beri tahu supaya
                // dipilih ulang lewat tombol Pilih, bukan diam-diam
                // gagal saat upload.
                if (extraFolderNeedsSafGrant()) {
                    Toast.makeText(
                        this, R.string.storage_extra_needs_saf_grant, Toast.LENGTH_LONG
                    ).show()
                } else {
                    Toast.makeText(this, R.string.settings_saved, Toast.LENGTH_SHORT).show()
                }
            }
        } finally {
            // #2143: lepas beku + kunci di finally supaya baris tak
            // tertinggal beku bila retry melempar / activity dihancurkan
            // di tengah hop IO (pola finally wireSave).
            savingSettings = false
            binding.btnSave.isEnabled = true
            binding.btnRemovePin.isEnabled = true
            setFolderRowsEnabled(true)
        }
    }

    /**
     * Dialog diagnostik (issue #1850): bila folder yang dipilih lewat
     * pemilih SAF tak terlihat java.io.File padahal izin sudah ada,
     * tampilkan tree ID + path hasil konversi supaya pemilik bisa
     * melaporkannya (difoto / dibacakan). Tanpa kedua nilai itu akar
     * masalahnya hanya tebakan: segmen volume tree ID bisa berbeda
     * dari nama mount, atau mount-nya yang tak ada. Bukan toast:
     * nilainya panjang dan harus bisa dibaca tenang.
     */
    private fun showPickedFolderDiag(treeId: String, path: String) {
        AlertDialog.Builder(this)
            .setTitle(R.string.storage_pick_diag_title)
            .setMessage(getString(R.string.storage_pick_diag_unseen, treeId, path))
            .setPositiveButton(R.string.ok, null)
            // Kalah slot dialog = antre, bukan buang senyap
            // (issue #2995).
            .showOnce() ?: pendingDialogRetries.add {
                showPickedFolderDiag(treeId, path)
            }
    }

    /** Hasil pemetaan volume lewat StorageManager (issue #1850, tahap 2). */
    private data class VolumeLookup(val directory: File?, val mounted: Boolean?)

    /** Hasil klasifikasi satu folder hasil pemilih (issue #1850, tahap 2). */
    private data class PickedResolution(
        val path: String,
        val admitted: Boolean,
        val isDir: Boolean,
        val volumeMounted: Boolean?,
        val mountVisible: Boolean,
    )

    /**
     * Pemetaan volume lewat API sistem (issue #1850, tahap 2): cari
     * StorageVolume yang UUID-nya cocok dengan segmen volume dari tree ID
     * SAF (atau volume primer bila segmen "primary"), lalu ambil direktori
     * mount sebenarnya lewat StorageVolume.directory — bukan ditebak dari
     * string "/storage/<uuid>". Alasannya: getExternalFilesDirs (satu-satunya
     * enumerasi volume lama) menurut dokumen Android TIDAK memuat perangkat
     * transient seperti USB flash drive, dan nama mount tak dijamin sama
     * dengan UUID — jadi string-building buta bisa menunjuk jalur yang
     * salah. API 24+ saja (getStorageVolumes baru ada di API 24); di bawah
     * itu kembalikan tak-diketahui dan pemanggil memakai perilaku lama
     * (dialog diagnostik). Direktori mount (StorageVolume.directory) baru
     * ada di API 30 — di bawah itu directory null dan pemanggil memakai
     * jalur string + klasifikasi dari akar volume string; mounted tetap
     * dibaca dari state (API 24) sehingga dialog "tak ter-mount" tetap
     * benar di API 24-29.
     *
     * directory null bila volume tak ter-mount / tak ditemukan / API tak
     * tersedia; mounted null hanya bila keadaan sistem tak bisa dibaca
     * (API < 24 atau query gagal) — bedakan dari mounted=false (volume
     * dikenal tapi tak ter-mount).
     */
    private fun resolvePickedVolume(segment: String): VolumeLookup {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return VolumeLookup(null, null)
        return runCatching {
            val sm = getSystemService(StorageManager::class.java) ?: return VolumeLookup(null, null)
            val vol = sm.storageVolumes.firstOrNull { v ->
                if (segment == "primary") v.isPrimary
                else v.uuid?.equals(segment, ignoreCase = true) == true
            } ?: return VolumeLookup(null, false)
            val mounted = vol.state == Environment.MEDIA_MOUNTED
            // StorageVolume.directory (getDirectory) baru API 30 (R);
            // memanggilnya di bawah itu gagal lint NewApi meski guard N
            // sudah ada — direktori API hanya dibaca bila SDK >= R.
            val dir = if (mounted && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) vol.directory else null
            VolumeLookup(dir, mounted)
        }.getOrDefault(VolumeLookup(null, null))
    }

    /**
     * Dialog bila volume pemilih ternyata tak ter-mount di sistem (issue
     * #1850, tahap 2): jangan tuduh path tak valid — arahkan cabut-pasang
     * USB dan periksa notifikasi "Penyimpanan USB ditambahkan".
     */
    private fun showVolumeNotMountedDialog(segment: String) {
        AlertDialog.Builder(this)
            .setTitle(R.string.storage_pick_vol_not_mounted_title)
            .setMessage(getString(R.string.storage_pick_vol_not_mounted, segment))
            .setPositiveButton(R.string.ok, null)
            .showOnce() ?: pendingDialogRetries.add {
                showVolumeNotMountedDialog(segment)
            }
    }

    /**
     * Dialog bila volume ter-mount di sistem tetapi belum terlihat aplikasi
     * (issue #1850, tahap 2): proses aplikasi kemungkinan sudah jalan
     * sebelum drive dipasang, sehingga mount baru tak masuk namespace mount
     * proses ini (tiap proses Android punya namespace mount sendiri) —
     * tutup penuh aplikasi lalu buka lagi. Tree ID + path tetap ditampilkan
     * supaya kegagalan sesudah restart tetap bisa dilaporkan (bila tetap
     * gagal, akses File ke drive ini kemungkinan diblokir di perangkat ini).
     */
    private fun showVolumeRestartDialog(treeId: String, path: String) {
        AlertDialog.Builder(this)
            .setTitle(R.string.storage_pick_vol_restart_title)
            .setMessage(getString(R.string.storage_pick_vol_restart, treeId, path))
            .setPositiveButton(R.string.ok, null)
            .showOnce() ?: pendingDialogRetries.add {
                showVolumeRestartDialog(treeId, path)
            }
    }

    /** Dialog penjelasan sebelum membuka halaman izin "Install unknown
     *  apps" sistem: kontekstual dari Pengaturan (tombolnya hanya tampil
     *  bila izin belum diberikan), bukan prompt otomatis — pola yang sama
     *  dengan offerSystemAllFilesAccess. */
    private fun offerInstallPermission() {
        AlertDialog.Builder(this)
            .setTitle(R.string.settings_install_perm_btn)
            .setMessage(R.string.settings_install_perm_hint)
            .setPositiveButton(R.string.ok) { _, _ ->
                if (!Permissions.requestInstallPermission(this)) {
                    Toast.makeText(this, R.string.settings_open_system_failed, Toast.LENGTH_LONG).show()
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .showOnce() ?: pendingDialogRetries.add {
                offerInstallPermission()
            }
    }

    /** Dialog jalan keluar penolakan permanen izin WRITE
     *  API 23-28 (issue #2994): dialog izin sistem tak akan
     *  tampil lagi, jadi arahkan ke halaman pengaturan
     *  aplikasi tempat izin storage bisa diberikan manual.
     *  Antre lewat pendingDialogRetries bila dialog lain
     *  sedang tampil, pola offerSystemAllFilesAccess. */
    private fun offerWritePermissionSettings() {
        AlertDialog.Builder(this)
            .setTitle(R.string.settings_fs_full_access)
            .setMessage(R.string.storage_write_permission_denied)
            .setPositiveButton(R.string.ok) { _, _ ->
                val launched = runCatching {
                    startActivity(
                        Intent(
                            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                            "package:$packageName".toUri()
                        )
                    )
                    true
                }.getOrDefault(false)
                if (!launched) {
                    Toast.makeText(
                        this,
                        R.string.settings_open_system_failed,
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .showOnce() ?: pendingDialogRetries.add {
                offerWritePermissionSettings()
            }
    }

    /** Seksi kartu yang bisa dilipat (state disimpan di StoragePrefs). */
    private class SectionSpec(
        val sectionId: Int,
        val headerId: Int,
        val chevronId: Int,
        val key: String,
        // Judul header untuk contentDescription status (issue #2515).
        val titleRes: Int
    )

    private val sections = listOf(
        SectionSpec(
            R.id.section_server, R.id.header_server, R.id.chevron_server,
            "server", R.string.settings_section_server
        ),
        SectionSpec(
            R.id.section_download, R.id.header_download, R.id.chevron_download,
            "download", R.string.settings_section_download
        ),
        SectionSpec(
            R.id.section_storage, R.id.header_storage, R.id.chevron_storage,
            "storage", R.string.settings_section_storage
        ),
        SectionSpec(
            R.id.section_other, R.id.header_other, R.id.chevron_other,
            "other", R.string.settings_nav_other
        )
    )

    private val navMap = mapOf(
        R.id.nav_server to sections[0],
        R.id.nav_download to sections[1],
        R.id.nav_storage to sections[2],
        R.id.nav_other to sections[3]
    )

    private fun setupCollapsibleSections() {
        sections.forEach { spec ->
            val section = findViewById<ViewGroup>(spec.sectionId)
            val header = findViewById<View>(spec.headerId)
            val chevron = findViewById<ImageView>(spec.chevronId)
            val collapsed = StoragePrefs.isSectionCollapsed(this, spec.key)
            setSectionExpanded(spec, section, header, chevron, !collapsed)
            header.setOnClickListener {
                val nowExpanded = isSectionExpanded(section, header)
                setSectionExpanded(spec, section, header, chevron, !nowExpanded)
                StoragePrefs.setSectionCollapsed(this, spec.key, nowExpanded)
            }
        }
    }

    private fun isSectionExpanded(section: ViewGroup, header: View): Boolean {
        for (i in 0 until section.childCount) {
            val child = section.getChildAt(i)
            if (child !== header && child.isVisible) return true
        }
        return false
    }

    private fun setSectionExpanded(
        spec: SectionSpec,
        section: ViewGroup, header: View, chevron: ImageView, expanded: Boolean
    ) {
        for (i in 0 until section.childCount) {
            val child = section.getChildAt(i)
            if (child !== header) {
                child.isVisible = expanded
            }
        }
        chevron.setImageResource(
            if (expanded) R.drawable.ic_chevron_up else R.drawable.ic_chevron
        )
        // Status buka/tutup diumumkan ke aksesibilitas (issue
        // #2515, pola toggle Advanced #2483): chevron disembunyikan
        // dari aksesibilitas, jadi tanpa ini pembaca layar hanya
        // mendengar judul seksi tanpa tahu sedang terbuka/tertutup.
        header.contentDescription = getString(
            if (expanded) R.string.settings_section_expanded
            else R.string.settings_section_collapsed,
            getString(spec.titleRes)
        )
    }

    private fun setupQuickNav() {
        navMap.forEach { (chipId, spec) ->
            findViewById<View>(chipId).setOnClickListener {
                expandSection(spec)
                scrollToSection(spec)
            }
        }
    }

    private fun expandSection(spec: SectionSpec) {
        val section = findViewById<ViewGroup>(spec.sectionId)
        val header = findViewById<View>(spec.headerId)
        val chevron = findViewById<ImageView>(spec.chevronId)
        setSectionExpanded(spec, section, header, chevron, true)
        // Mengetuk chip seksi yang sudah terbuka tidak perlu
        // menulis ulang prefs (issue #1118).
        if (StoragePrefs.isSectionCollapsed(this, spec.key)) {
            StoragePrefs.setSectionCollapsed(this, spec.key, false)
        }
    }

    private fun scrollToSection(spec: SectionSpec) {
        val target = findViewById<View>(spec.sectionId) ?: return
        var offset = 0
        var p: View? = target
        while (p != null && p.id != R.id.settings_content) {
            offset += p.top
            p = p.parent as? View
        }
        binding.scrollSettings.post {
            binding.scrollSettings.smoothScrollTo(0, (offset - 8).coerceAtLeast(0))
        }
    }

    // Refresh IP LAN di IO tanpa menahan main thread; guard gen memastikan
    // hasil basi (mis. server sudah stop / activity recreate) tak menimpa UI.
    private fun refreshLanIpsAsync(port: Int) {
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - cachedLanIpsAt < 10_000 && cachedLanIps.isNotEmpty()) return
        val gen = ++lanIpGen
        lifecycleScope.launch {
            val ips = withContext(Dispatchers.IO) {
                HttpControlServer.ipv4Addresses()
            }
            if (gen != lanIpGen || isFinishing || isDestroyed) return@launch
            if (!App.httpServer.isAlive || App.httpServer.listeningPort != port) return@launch
            cachedLanIps = ips
            cachedLanIpsAt = android.os.SystemClock.elapsedRealtime()
            binding.urls.text = ips
                .map { "http://$it:$port/" }
                .joinToString("\n").ifEmpty {
                    getString(R.string.remote_no_url)
                }
        }
    }

    private fun cachedRemoteUrl(): String? =
        // Umur cache wajib dinilai (issue #2384): TTL 10 dtk yang
        // sama dengan refreshLanIpsAsync — cache basi jatuh ke
        // enumerasi ulang di pemanggil, bukan disalin/dibuka apa adanya.
        if (App.httpServer.isAlive &&
            android.os.SystemClock.elapsedRealtime() - cachedLanIpsAt < 10_000
        ) {
            cachedLanIps.firstOrNull()
                ?.let { "http://$it:${App.httpServer.listeningPort}/" }
        } else null

    private fun openRemoteNow() {
        val fast = cachedRemoteUrl()
        if (fast != null) {
            openRemoteUrl(fast)
            return
        }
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
            if (ip != null) {
                cachedLanIps = listOf(ip)
                cachedLanIpsAt = android.os.SystemClock.elapsedRealtime()
                openRemoteUrl("http://$ip:${App.httpServer.listeningPort}/")
            } else {
                Toast.makeText(
                    this@SettingsActivity,
                    R.string.server_not_running_hint,
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
    }

    private fun openRemoteUrl(url: String) {
        runCatching {
            startActivity(Intent(Intent.ACTION_VIEW, url.toUri()))
        }.onFailure {
            Toast.makeText(this, R.string.open_remote_failed, Toast.LENGTH_SHORT).show()
        }
    }

    private fun copyRemoteUrl() {
        val fast = cachedRemoteUrl()
        if (fast != null) {
            copyRemoteText(fast)
            return
        }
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
            // di tengah jalan, dan Toast pada activity yang sedang
            // finishing melempar BadTokenException.
            if (isFinishing || isDestroyed) return@launch
            if (ip != null) {
                cachedLanIps = listOf(ip)
                cachedLanIpsAt = android.os.SystemClock.elapsedRealtime()
                copyRemoteText("http://$ip:${App.httpServer.listeningPort}/")
            } else {
                Toast.makeText(
                    this@SettingsActivity,
                    R.string.server_not_running_hint,
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
    }

    private fun copyRemoteText(url: String) {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("remote", url))
        Toast.makeText(this, R.string.address_copied, Toast.LENGTH_SHORT).show()
    }

    override fun onSupportNavigateUp(): Boolean {
        finish()
        return true
    }

    /** Deskripsi TalkBack per baris folder (issue #2588): tombol
     *  hapus hanya bertuliskan simbol silang dan semua kolom ber-hint
     *  sama, jadi tanpa ini baris tak bisa dibedakan. Nomor mengikuti
     *  posisi terkini; deskripsi hapus memuat path barisnya. Dipanggil
     *  sesudah baris ditambah/dihapus dan tiap teks berubah. */
    private fun refreshFolderRowDescriptions(
        box: LinearLayout,
        gallery: Boolean,
        fromIndex: Int = 0
    ) {
        for (i in fromIndex.coerceAtLeast(0) until box.childCount) {
            refreshFolderRowDescription(box, box.getChildAt(i), gallery)
        }
    }

    /** Deskripsi satu baris saja (issue #2829): watcher teks
     *  dulu menyegarkan SEMUA baris tiap ketikan, jadi edit
     *  berharga O(N) dan membangun/memulihkan N baris O(N^2)
     *  di main thread. Nomor dari posisi terkini baris ini. */
    private fun refreshFolderRowDescription(
        box: LinearLayout,
        row: View,
        gallery: Boolean
    ) {
        val i = box.indexOfChild(row)
        if (i < 0) return
        val input = row.findViewById<EditText>(R.id.extra_folder_path) ?: return
        val number = i + 1
        input.contentDescription = getString(
            if (gallery) R.string.gallery_folder_row_desc
            else R.string.extra_folder_row_desc, number
        )
        val path = input.text?.toString()?.trim().orEmpty()
        row.findViewById<Button>(R.id.btn_remove_folder)?.contentDescription =
            when {
                path.isEmpty() && gallery ->
                    getString(R.string.gallery_folder_remove_desc, number)
                path.isEmpty() ->
                    getString(R.string.extra_folder_remove_desc, number)
                gallery ->
                    getString(R.string.gallery_folder_remove_path_desc, number, path)
                else ->
                    getString(R.string.extra_folder_remove_path_desc, number, path)
            }
        row.findViewById<Button>(R.id.btn_pick_folder)?.contentDescription =
            getString(R.string.extra_folder_pick_desc, number)
    }

    private fun addGalleryFolderRow(box: LinearLayout, path: String) {
        // Plafon baris (issue #2829): pemulihan daftar warisan
        // besar berhenti di plafon, bukan membekukan Settings.
        if (box.childCount >= StoragePrefs.MAX_FOLDER_ROWS) return
        val row = layoutInflater.inflate(R.layout.row_extra_folder, box, false)
        val input = row.findViewById<EditText>(R.id.extra_folder_path)
        input.hint = getString(R.string.gallery_folder_hint)
        input.setText(path)
        input.setSelection(input.text.length)
        // Pemilih folder hanya untuk Extra folders (issue #1846):
        // baris galeri memakai layout yang sama, tombolnya disembunyikan.
        row.findViewById<Button>(R.id.btn_pick_folder).visibility = View.GONE
        row.findViewById<Button>(R.id.btn_remove_folder).setOnClickListener {
            box.removeView(row)
            refreshFolderRowDescriptions(box, gallery = true)
        }
        input.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                refreshFolderRowDescription(box, row, gallery = true)
            }
        })
        box.addView(row)
        // Tambah di akhir tak menggeser nomor baris lama:
        // segarkan baris baru saja, bukan semua (issue #2886 —
        // membangun N baris dulu O(N^2) penyegaran).
        refreshFolderRowDescriptions(
            box, gallery = true, fromIndex = box.childCount - 1
        )
    }

    /** Baca nilai mentah baris-baris folder dari kontainer UI (WAJIB di
     *  main thread — menyentuh hierarki view). Dipakai bersama folder
     *  ekstra dan folder galeri; keduanya memakai id baris yang sama di
     *  kontainer berbeda. */
    private fun folderInputValues(containerId: Int): List<String> {
        val box = findViewById<LinearLayout>(containerId)
        val raws = mutableListOf<String>()
        for (i in 0 until box.childCount) {
            val input = box.getChildAt(i).findViewById<EditText>(R.id.extra_folder_path)
            val path = input.text?.toString()?.trim().orEmpty()
            if (path.isNotEmpty()) raws.add(path)
        }
        return raws
    }

    /** Akses penuh penyimpanan (issue #1886): API 30+ = izin sistem
     *  MANAGE_EXTERNAL_STORAGE; API <30 (tanpa izin itu, mis. STB
     *  Android 6) = pref `fs_full_access` (saklar "Full access to
     *  main storage"). */
    private fun hasFullStorageAccess(): Boolean =
        // Vonis live yang sama dengan server (issue #2915):
        // API <30 ikut menilai izin WRITE yang berlaku.
        Permissions.hasFullAccess(this)

    /** Apakah path mentah menunjuk volume sekunder (/storage/<uuid>/...):
     *  volume inilah yang tak terlihat java.io.File tanpa "All files
     *  access" di Android 11+ (issue #1849). Primer (/storage/emulated/...)
     *  tidak masuk — ia tetap terlihat tanpa izin itu. Delegasi ke
     *  VolumePaths (issue #1931) supaya keputusan Simpan per kategori
     *  bisa diuji JVM. */
    private fun isSecondaryVolumePath(raw: String): Boolean = VolumePaths.isSecondaryVolumePath(raw)

    /** Hasil normalisasi daftar path folder (issue #1885): `paths` null
     *  bila ADA satu baris tak sah, dan `failedRaw` berisi nilai mentah
     *  baris pertama yang gagal — supaya Simpan bisa menunjuk barisnya,
     *  bukan toast generik buta. `notWritableRaw` (issue #2125) berisi
     *  baris pertama yang lolos semua cek bentuk/kebijakan tetapi
     *  gagal probe tulis — null bila kegagalannya bukan soal tulis,
     *  supaya pemanggil bisa memberi pesan yang membedakan keduanya. */
    private data class FolderPathsResult(
        val paths: List<String>?,
        val failedRaw: String?,
        val notWritableRaw: String? = null,
        // #2210: kanonik baris yang gagal (dihitung fase 1) + apakah
        // baris itu tautan putus — dipakai planFolderSaveFeedback dan
        // tawaran izin path utama supaya penilaiannya kanonik, bukan
        // leksikal. null = kanonik tak diketahui (canonicalPath
        // melempar); pemanggil jatuh ke leksikal (#1849).
        val failedCanonical: String? = null,
        val failedIsDanglingSymlink: Boolean = false
    )

    /** Normalisasi daftar path folder: canonicalPath + cek direktori
     *  (dibuat bila [createMissing]). Murni I/O berkas — aman dipanggil
     *  dari Dispatchers.IO (issue #400). `paths` null bila ADA satu path
     *  tak sah, meniru perilaku lama: kategori itu tak disimpan sama
     *  sekali; `failedRaw` menunjuk baris pertama yang gagal (issue
     *  #1885). canonicalPath bisa melempar IOException untuk path aneh,
     *  jadi kegagalannya berarti tak sah, bukan crash. Batas admission
     *  (issue #1655) dicek SEBELUM mkdirs, supaya salah ketik tak
     *  menciptakan direktori sembarang di disk. Dua fase (issue #2180):
     *  SEMUA baris divalidasi dulu tanpa mkdirs, baru direktori dibuat
     *  + probe jalan; bila satu baris gagal di fase 2, direktori yang
     *  panggilan ini sempat buat dihapus lagi (rollbackCreatedDirs).
     *  Probe tulis (issue #2125, hanya bila [probeWritable] true):
     *  sesudah direktori dipastikan ada, buat + hapus berkas uji
     *  bernama unik di dalamnya. `canWrite`/`isDirectory` saja tak
     *  cukup — di API 23 folder volume sekunder (`/storage/<uuid>/…`)
     *  sudah ada dan lolos admission (saklar full-access ON) tetapi
     *  path mentah `java.io.File` tak bisa menulis ke sana, jadi
     *  Simpan dulu menerimanya diam-diam dan unduhan jatuh ke folder
     *  publik lewat fallback `fellBack=true` tanpa disadari pemilik.
     *  Probe hanya untuk folder unduhan utama: Extra adalah akar
     *  jelajah File Manager yang sah read-only, dan Galeri hanya
     *  dipindai (createMissing=false) sehingga read-only pun sah —
     *  keduanya tetap memakai default false. */
    private fun normalizeFolderPaths(
        raws: List<String>,
        createMissing: Boolean,
        fullAccess: Boolean = false,
        probeWritable: Boolean = false,
        // #2145: tolak path berisi newline HANYA untuk daftar folder
        // (Extra/Galeri) — daftar itu disimpan digabung "\n" di
        // StoragePrefs, jadi entri bernilai newline pecah jadi dua
        // palsu saat dibaca kembali. Kolom path utama memakai fungsi
        // yang sama tetapi disimpan sebagai satu string (bukan gabung
        // newline), jadi penolakan ini tak berlaku untuknya (default
        // false). Penolakan di sini membuat barisnya ditandai +
        // disebut seperti baris tak-sah lain, bukan hilang diam-diam
        // di cleanFolderList saat disimpan.
        rejectNewline: Boolean = false
    ): FolderPathsResult {
        // #2180, FASE 1 — validasi SEMUA baris TANPA efek samping
        // (tanpa mkdirs): newline, canonicalPath, admission, dan —
        // bila createMissing=false (Galeri) — keberadaan direktori.
        // Dulu mkdirs jalan per baris di loop yang sama, jadi baris
        // yang sudah lolos sempat menciptakan direktorinya sebelum
        // baris berikutnya gagal — direktori kosong sampah tertinggal
        // walau kategorinya tak tersimpan.
        val validated = mutableListOf<Triple<String, String, java.io.File>>()
        for (path in raws) {
            if (rejectNewline && (path.contains('\n') || path.contains('\r'))) {
                return FolderPathsResult(null, path)
            }
            // Karakter kontrol (termasuk newline) ditolak di SEMUA
            // permukaan (issue #2385): path utama dulu menerima
            // tempelan ber-newline dan menciptakan direktori aneh,
            // padahal daftar folder menolaknya.
            if (path.any { it.isISOControl() }) {
                return FolderPathsResult(null, path)
            }
            val normalized = runCatching { java.io.File(path).canonicalPath }.getOrNull()
            // #2210: kanonik tak diketahui (canonicalPath melempar —
            // mis. tautan putus di tengah jalan, atau folder yang belum
            // terlihat tanpa izin): kanonik null supaya pemanggil jatuh
            // ke leksikal (#1849), tetapi bendera putus tetap dinilai —
            // tautan putus tak pernah soal izin.
            if (normalized.isNullOrEmpty()) {
                return FolderPathsResult(
                    null, path,
                    failedIsDanglingSymlink = ServerSecurity.isDanglingSymlinkPath(path)
                )
            }
            if (!ServerSecurity.isUserFolderPathAllowed(normalized, fullAccess)) {
                return FolderPathsResult(
                    null, path,
                    failedCanonical = normalized,
                    failedIsDanglingSymlink = ServerSecurity.isDanglingSymlinkPath(path)
                )
            }
            val dir = java.io.File(normalized)
            if (!createMissing && !dir.isDirectory) {
                return FolderPathsResult(
                    null, path,
                    failedCanonical = normalized,
                    failedIsDanglingSymlink = ServerSecurity.isDanglingSymlinkPath(path)
                )
            }
            validated.add(Triple(path, normalized, dir))
        }
        // FASE 2 — buat direktori + probe, sesudah SEMUA baris lolos
        // fase 1. Bila satu baris gagal di sini (mkdirs tak bisa, atau
        // probe tulis gagal), direktori yang panggilan ini sempat buat
        // dihapus lagi (rollback) — hanya yang benar-benar baru dibuat
        // panggilan ini, dan hanya bila masih kosong (delete() pada
        // direktori tak-kosong gagal, jadi isi pengguna tak pernah
        // terhapus).
        val paths = mutableListOf<String>()
        val created = mutableListOf<java.io.File>()
        for ((path, normalized, dir) in validated) {
            if (createMissing && !dir.isDirectory) {
                // Catat leluhur yang belum ada SEBELUM mkdirs — mkdirs
                // membuat seluruh rantai sekaligus, jadi tanpa catatan
                // ini rollback tak tahu induk mana yang baru.
                val missing = mutableListOf<java.io.File>()
                var ancestor: java.io.File? = dir
                while (ancestor != null && !ancestor.exists()) {
                    missing.add(ancestor)
                    ancestor = ancestor.parentFile
                }
                if (!dir.mkdirs()) {
                    if (!dir.isDirectory) {
                        // mkdirs gagal dan direktorinya tetap tak ada:
                        // rantai yang sempat terbentuk sebagian ikut
                        // dibersihkan (itu buatan panggilan ini).
                        created.addAll(missing)
                        rollbackCreatedDirs(created)
                        return FolderPathsResult(
                            null, path,
                            failedCanonical = normalized,
                            failedIsDanglingSymlink = ServerSecurity.isDanglingSymlinkPath(path)
                        )
                    }
                    // Dibuat bersamaan pihak lain: lolos, tetapi
                    // rantainya bukan buatan panggilan ini — jangan
                    // masuk daftar rollback.
                } else {
                    created.addAll(missing)
                }
            }
            if (probeWritable && !isFolderWritable(dir)) {
                rollbackCreatedDirs(created)
                return FolderPathsResult(
                    null, path,
                    notWritableRaw = path,
                    failedCanonical = normalized,
                    failedIsDanglingSymlink = ServerSecurity.isDanglingSymlinkPath(path)
                )
            }
            paths.add(normalized)
        }
        return FolderPathsResult(paths, null)
    }

    /** Hapus direktori yang dibuat fase 2 normalizeFolderPaths
     *  (issue #2180) bila satu baris gagal sesudahnya — supaya Simpan
     *  yang gagal tak meninggalkan direktori kosong sampah. Hanya
     *  direktori di daftar [created] (yang panggilan itu catat sebagai
     *  baru) yang disentuh, terdalam dulu (berdasar kedalaman path):
     *  induk hanya bisa dihapus sesudah anaknya hilang. delete()
     *  gagal untuk direktori tak-kosong / yang sudah tak ada, jadi
     *  aman dipanggil buta atas seluruh daftar. */
    private fun rollbackCreatedDirs(created: List<java.io.File>) {
        val deepestFirst = created.sortedByDescending { it.path.count { c -> c == '/' } }
        for (dir in deepestFirst) runCatching { dir.delete() }
    }

    /** Probe tulis satu folder (issue #2125): buat berkas uji bernama
     *  unik lalu hapus lagi. Nama memakai `createTempFile` (sufiks
     *  acak) supaya dua Simpan bersamaan tak berebut nama yang sama,
     *  dan awalan titik supaya bila penghapusan gagal, sisanya berkas
     *  kosong tersembunyi, bukan sampah terlihat. Gagal (IOException
     *  apa pun, atau berkas tak terbentuk) = folder tak bisa ditulisi
     *  lewat path mentah di perangkat ini. */
    private fun isFolderWritable(dir: java.io.File): Boolean {
        var probe: java.io.File? = null
        return try {
            probe = java.io.File.createTempFile(".write-test-", ".tmp", dir)
            probe.exists()
        } catch (_: Exception) {
            false
        } finally {
            runCatching { probe?.delete() }
        }
    }

    /** Tandai baris folder yang gagal validasi (issue #1885): set error
     *  pada kolom yang nilainya sama dengan baris gagal, supaya
     *  penandanya tetap terlihat sesudah toast hilang. */
    private fun markInvalidFolderRow(containerId: Int, failedRaw: String) {
        val box = findViewById<LinearLayout>(containerId)
        for (i in 0 until box.childCount) {
            val input = box.getChildAt(i).findViewById<EditText>(R.id.extra_folder_path)
            if (input.text?.toString()?.trim() == failedRaw) {
                input.error = getString(R.string.storage_text_folder_invalid_row, failedRaw)
                return
            }
        }
    }

    /** Bersihkan penanda error baris folder (issue #1903): `input.error`
     *  yang dipasang markInvalidFolderRow (#1885) tak pernah dibersihkan
     *  — sesudah baris diperbaiki dan Simpan berhasil, ikon/pesan merah
     *  tetap menempel sampai Activity dibuat ulang. */
    private fun clearInvalidFolderRowErrors(containerId: Int) {
        val box = findViewById<LinearLayout>(containerId)
        for (i in 0 until box.childCount) {
            val input = box.getChildAt(i).findViewById<EditText>(R.id.extra_folder_path)
            input.error = null
        }
    }

    /** Bekukan/lepas baris folder selama Simpan (issue #1972): kolom +
     *  tombol Pilih/Hapus tiap baris Extra dan Galeri, plus tombol
     *  Tambah kedua kategori, dinonaktifkan selama saveSettings
     *  berjalan. Port/PIN sudah dibekukan lewat snapshot saat ketuk
     *  (#1663), tetapi folder hanya dibaca mentah di awal lalu hop
     *  IO — editan di jendela itu membuat markInvalidFolderRow gagal
     *  cocok (teks sudah berubah) dan editan itu sendiri tak tersimpan
     *  tanpa penjelasan. Dipanggil dari wireSave; finally yang
     *  mengembalikannya, supaya baris tak tertinggal beku bila Simpan
     *  melempar. setText programatik dari pemilih folder tetap jalan
     *  pada kolom yang dinonaktifkan; sejak issue #2056 hasil pilih
     *  bahkan tak bisa lagi mendarat di tengah Simpan — wireSave
     *  menunggu (join) job resolusi pemilih selesai sebelum snapshot
     *  folder dibaca, jadi nilai yang tersimpan selalu memuat hasil
     *  pilih itu. Kolom path utama ikut dibekukan
     *  (issue #2015): sebelumnya kolom itu tetap bisa diketik selama
     *  Simpan, lalu refreshActiveStorageUi di jalur sukses menimpa
     *  ketikan dengan nilai lama yang baru tersimpan. */
    private fun setFolderRowsEnabled(enabled: Boolean) {
        activeStorageInput?.isEnabled = enabled
        for (containerId in listOf(R.id.extra_folders_container, R.id.gallery_folders_container)) {
            val box = findViewById<LinearLayout>(containerId)
            for (i in 0 until box.childCount) {
                val row = box.getChildAt(i)
                row.findViewById<EditText>(R.id.extra_folder_path).isEnabled = enabled
                row.findViewById<Button>(R.id.btn_pick_folder).isEnabled = enabled
                row.findViewById<Button>(R.id.btn_remove_folder).isEnabled = enabled
            }
        }
        findViewById<Button>(R.id.btn_add_folder).isEnabled = enabled
        findViewById<Button>(R.id.btn_add_gallery_folder).isEnabled = enabled
    }

    /** Bekukan satu baris Extra folder (issue #2041): kolom + kedua
     *  tombolnya dinonaktifkan selama hop IO sesudah pemilih folder
     *  kembali, supaya baris tak bisa dihapus/diedit di jendela itu —
     *  setText hasil pilih pada EditText yang sudah dilepas dari
     *  kontainer hilang diam-diam. Baris dicari lewat induk EditText,
     *  bukan indeks — indeks bisa bergeser bila baris lain
     *  ditambah/dihapus. setText programatik tetap jalan pada kolom
     *  yang dinonaktifkan (pola #1972), jadi hasil pilih tetap
     *  mendarat pada baris yang dibekukan. Dilepas oleh pemanggil
     *  (onExtraFolderPicked sesudah hop IO, atau finally Simpan bila
     *  Simpan sedang berjalan). */
    private fun setExtraFolderRowEnabled(input: EditText, enabled: Boolean) {
        val row = input.parent as? View ?: return
        input.isEnabled = enabled
        row.findViewById<Button>(R.id.btn_pick_folder).isEnabled = enabled
        row.findViewById<Button>(R.id.btn_remove_folder).isEnabled = enabled
    }

    /** Baris tujuan hasil pemilih masih hidup (issue #2041): EditText
     *  yang sama persis masih menjadi kolom salah satu baris di
     *  kontainer Extra folders. Dicocokkan per instans (===), bukan
     *  per nilai — dua baris bisa berisi teks yang sama, dan baris
     *  yang dihapus lalu dibuat ulang bisa berisi teks yang sama
     *  pula. */
    private fun isExtraFolderRowAlive(input: EditText): Boolean {
        val box = findViewById<LinearLayout>(R.id.extra_folders_container)
        for (i in 0 until box.childCount) {
            if (box.getChildAt(i).findViewById<EditText>(R.id.extra_folder_path) === input) return true
        }
        return false
    }

    /** Hapus file .part menggantung + cache thumbnail. Tidak menyentuh file
     *  milik download yang masih berjalan/antre/jeda. (KDoc ini sebelumnya
     *  menggantung di atas addGalleryFolderRow — dipindah ke sini pada
     *  issue #1025.) */
    private fun cleanupJunkFiles(): Pair<Int, Long> {
        // Sabuk pengaman di fungsi destruktifnya sendiri (issue #1293):
        // pemanggil mana pun tak boleh menilai yatim dari daftar yang
        // belum termuat.
        if (!App.engine.isInitialLoadComplete()) return 0 to 0
        var files = 0
        var bytes = 0L
        fun deleteIf(f: File) {
            if (!f.isFile) return
            // Byte hanya dihitung BILA hapus berhasil: angka yang dilaporkan
            // ke pengguna adalah ruang yang benar-benar dibebaskan.
            val len = f.length()
            if (f.delete()) {
                files++
                bytes += len
            }
        }
        // File di disk memakai FileNames.safe(): bandingkan nama safe agar
        // .part AKTIF yang namanya disanitasi (|?:*, >200 char, reserved)
        // tidak dianggap sampah lalu dihapus saat download berjalan.
        val itemNames = App.engine.items.value.map { FileNames.safe(it.fileName) }.toSet()
        runCatching {
            File(filesDir, "downloads").listFiles()?.forEach { f ->
                // Satu find() saja: replace + containsMatchIn memindai nama 2x.
                val m = PART_PATTERN.find(f.name) ?: return@forEach
                if (f.name.substring(0, m.range.first) !in itemNames) {
                    // (issue #1869): hanya .part yang sudah tua (> 2 jam,
                    // ambang yang sama dengan cleanupOrphanPartials di
                    // FileSaver) — tanpa cek umur, unduhan yang dibuat di
                    // antara snapshot itemNames dan pemindaian ini bisa
                    // kehilangan .part segarnya di tengah jalan.
                    val age = System.currentTimeMillis() - f.lastModified()
                    if (age > 2L * 60 * 60 * 1000) {
                        deleteIf(f)
                    }
                }
            }
        }
        runCatching {
            File(cacheDir, "thumbs").listFiles()?.forEach { deleteIf(it) }
        }
        // APK update terverifikasi ikut dibersihkan + dihitung
        // (issue #2631), kecuali sesi update masih tertunda —
        // berkasnya masih akan ditawarkan/dipakai.
        // Kunci folder yang sama dengan unduhan update
        // (issue #2693): cek sesi + hapus atomik terhadap
        // unduhan yang baru mulai; sibuk = lewati folder ini.
        com.tasirin.httpdownloadmanager.util.UpdateDownload
            .tryWithUpdatesDirLock {
                if (!com.tasirin.httpdownloadmanager.util.UpdateFlow
                        .hasPendingUpdate()
                ) {
                    runCatching {
                        File(cacheDir, "updates").listFiles()
                            ?.forEach { deleteIf(it) }
                    }
                }
            }
        return files to bytes
    }

    private fun renderServer() {
        val server = App.httpServer
        // API 29 tak ada izin storage yang bisa diminta (WRITE
        // maxSdkVersion 28) sehingga tombol tak tampil permanen
        // di sana (issue #2940).
        binding.storageBtn.visibility = if (
            Permissions.storagePermissionButtonVisibleForSdk(
                Build.VERSION.SDK_INT,
                Permissions.needsAllFilesAccess(this),
                ContextCompat.checkSelfPermission(
                    this, Manifest.permission.WRITE_EXTERNAL_STORAGE
                ) == PackageManager.PERMISSION_GRANTED
            )
        ) View.VISIBLE else View.GONE
        binding.storageBtn.setOnClickListener {
            if (Build.VERSION.SDK_INT >= 30) {
                offerSystemAllFilesAccess()
            } else {
                requestPermissionsIfNeeded()
            }
        }
        // Tombol izin install hanya tampil bila izinnya belum diberikan
        // (pola storageBtn di atas): sesudah user memberi izin di halaman
        // sistem, renderServer dari onResume menyembunyikannya lagi.
        binding.installPermBtn.visibility =
            if (Permissions.needsInstallPermission(this)) View.VISIBLE else View.GONE
        binding.installPermBtn.setOnClickListener { offerInstallPermission() }
        binding.serverSwitch.text = getString(
            if (server.isAlive) R.string.server_stop else R.string.server_start
        )
        binding.btnOpenRemote.isEnabled = server.isAlive
        binding.btnCopyUrl.isEnabled = server.isAlive
        // Tombol hapus PIN hanya tampil bila memang ada PIN tersimpan.
        binding.btnRemovePin.visibility =
            if (StoragePrefs.storedPinHash(this) != null) View.VISIBLE else View.GONE

        // 6. Server status badge (hijau ON / merah OFF)
        val badge = binding.serverBadge
        if (server.isAlive) {
            badge.isVisible = true
            badge.setText(R.string.settings_badge_on)
            badge.setTextColor(ContextCompat.getColor(this, R.color.badge_on_text))
            badge.setBackgroundResource(R.drawable.bg_badge_on)

            binding.serverStatus.setText(R.string.remote_running)
            val port = server.listeningPort
            binding.urls.text = cachedLanIps
                .map { "http://$it:$port/" }
                .joinToString("\n").ifEmpty {
                    getString(R.string.remote_no_url)
                }
            refreshLanIpsAsync(port)
        } else {
            badge.isVisible = true
            badge.setText(R.string.settings_badge_off)
            badge.setTextColor(ContextCompat.getColor(this, R.color.badge_off_text))
            badge.setBackgroundResource(R.drawable.bg_badge_off)

            binding.serverStatus.setText(R.string.remote_stopped)
            binding.urls.text = getString(R.string.remote_no_url)
            lanIpGen++
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        // Baca nilai baris SAAT INI dari view (belum tentu tersimpan ke
        // prefs — Simpan mungkin belum ditekan).
        outState.putStringArrayList(
            STATE_EXTRA_FOLDERS,
            ArrayList(folderInputValues(R.id.extra_folders_container))
        )
        outState.putStringArrayList(
            STATE_GALLERY_FOLDERS,
            ArrayList(folderInputValues(R.id.gallery_folders_container))
        )
        // #2179: simpan JUMLAH baris, bukan hanya nilai tak-kosong —
        // folderInputValues membuang baris kosong, jadi tanpa hitungan
        // ini baris kosong (belum diisi) lenyap saat activity dibuat
        // ulang (kematian proses; rotasi tak me-recreate — #2209).
        outState.putInt(
            STATE_EXTRA_FOLDER_COUNT,
            findViewById<LinearLayout>(R.id.extra_folders_container).childCount
        )
        outState.putInt(
            STATE_GALLERY_FOLDER_COUNT,
            findViewById<LinearLayout>(R.id.gallery_folders_container).childCount
        )
        // Baris yang sedang menunggu pemilih folder (issue #1932):
        // simpan peringkatnya di antara nilai tersimpan, bukan
        // EditText-nya — EditText mati bersama activity lama. Baris
        // kosong tak masuk STATE_EXTRA_FOLDERS di atas, jadi tanpa
        // penanda ini baris penunggu yang masih kosong lenyap dan
        // hasil pemilih tak punya baris tujuan.
        val extraBox = findViewById<LinearLayout>(R.id.extra_folders_container)
        val allExtraValues = ArrayList<String>()
        var pendingUiIndex = -1
        for (i in 0 until extraBox.childCount) {
            val input = extraBox.getChildAt(i).findViewById<EditText>(R.id.extra_folder_path)
            if (input === pendingExtraFolderInput) pendingUiIndex = i
            allExtraValues.add(input.text?.toString()?.trim().orEmpty())
        }
        outState.putInt(
            STATE_PENDING_EXTRA_FOLDER_INDEX,
            pendingExtraFolderRank(allExtraValues, pendingUiIndex)
        )
        outState.putBoolean(
            STATE_PENDING_EXTRA_FOLDER_EMPTY,
            allExtraValues.getOrNull(pendingUiIndex).isNullOrEmpty()
        )
        // #2209: bendera kotor + teks kolom utama/port — lihat
        // komentar field restored* di atas. Teks selalu disimpan
        // (bukan hanya bila kotor): pemulihan hanya memakainya bila
        // benderanya kotor, dan bila bersih onResume menyegarkan
        // dari prefs seperti biasa.
        outState.putBoolean(STATE_STORAGE_PATH_EDITED, storagePathEdited)
        outState.putBoolean(STATE_FORM_EDITED, formEdited)
        outState.putString(
            STATE_STORAGE_PATH_TEXT,
            activeStorageInput?.text?.toString().orEmpty()
        )
        outState.putString(
            STATE_PORT_TEXT,
            binding.inputPort.text?.toString().orEmpty()
        )
        // #2242: bendera kotor + teks UA kustom (pola #2209 di atas) —
        // ketikan UA hanya sampai ke prefs lewat debounce 450 ms,
        // jadi tanpa kunci ini teks yang belum sempat ditulis hilang
        // bila proses mati di dalam jendela debounce.
        outState.putBoolean(STATE_CUSTOM_UA_EDITED, customUaEdited)
        outState.putString(
            STATE_CUSTOM_UA_TEXT,
            customUaInput?.text?.toString().orEmpty()
        )
    }

    private fun wireServerSwitch() {
        binding.serverSwitch.setOnClickListener {
            if (binding.serverSwitch.isEnabled.not()) return@setOnClickListener
            val started = App.httpServer.isAlive
            if (!started &&
                StoragePrefs.isPinEnforced(this) &&
                StoragePrefs.getServerPin(this).isNullOrEmpty()
            ) {
                Toast.makeText(this, R.string.remote_pin_required, Toast.LENGTH_LONG).show()
                return@setOnClickListener
            }
            binding.serverSwitch.isEnabled = false
            lifecycleScope.launch {
                // Operasi + seluruh konsekuensi pref-nya satu rangkaian
                // yang tak boleh putus di tengah (issue #901): operasi
                // berjalan NonCancellable di IO, lalu penulisan pref di
                // bawah berjalan sinkron di Main TANPA hop withContext
                // terpisah (pola #840) — hop itu adalah titik suspensi
                // yang membatalkan konsekuensi tepat sesudah server
                // sudah start/stop, meninggalkan pref lama yang
                // menghidupkan lagi server pada start dingin berikutnya.
                val operation = if (started) {
                    withContext(NonCancellable + Dispatchers.IO) { App.stopHttpServer() }
                } else {
                    withContext(NonCancellable + Dispatchers.IO) { App.startHttpServer() }
                }
                // #1967 (residu #1907/#1930): Toast memakai token window
                // activity — operasi berjalan NonCancellable (#901), jadi
                // Back di tengah hop IO tak membatalkannya dan Toast bisa
                // mendarat sesudah activity finishing. Yang dilewati
                // hanya Toast-nya, bukan konsekuensinya: penulisan pref
                // dan layanan di bawah tetap jalan apa pun keadaannya.
                val finishing = isFinishing || isDestroyed
                run {
                    if (!operation) {
                        if (started) {
                            // #2042: gagal menghentikan server dulu
                            // dilaporkan sebagai "Failed to start server"
                            // — toast memakai string stop sendiri.
                            if (!finishing) {
                                Toast.makeText(
                                    this@SettingsActivity,
                                    getString(R.string.remote_stop_failed),
                                    Toast.LENGTH_LONG
                                ).show()
                            }
                        } else {
                            // Pasangan pref ditulis bersama seperti semua
                            // penulis false lain (issue #916): background
                            // false sendirian meninggalkan autostart true
                            // yang mati senyap sesudah boot.
                            StoragePrefs.setServerBackgroundEnabled(this@SettingsActivity, false)
                            StoragePrefs.setServerAutoStartEnabled(this@SettingsActivity, false)
                            if (!finishing) {
                                Toast.makeText(
                                    this@SettingsActivity,
                                    getString(
                                        R.string.remote_start_failed,
                                        App.httpServer.lastError ?: "start failed"
                                    ),
                                    Toast.LENGTH_LONG
                                ).show()
                            }
                        }
                    } else if (!started) {
                        StoragePrefs.setServerBackgroundEnabled(this@SettingsActivity, true)
                        // Server mode background wajib dijaga service,
                        // kalau tidak ia mati senyap saat proses direbut
                        // sistem (issue #1028).
                        DownloadService.ensureRunning(this@SettingsActivity)
                        if (!finishing) {
                            Toast.makeText(
                                this@SettingsActivity,
                                getString(R.string.remote_started, App.httpServer.listeningPort),
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                    } else {
                        StoragePrefs.setServerBackgroundEnabled(this@SettingsActivity, false)
                        StoragePrefs.setServerAutoStartEnabled(this@SettingsActivity, false)
                        stopServiceIfIdle()
                        if (!finishing) {
                            Toast.makeText(
                                this@SettingsActivity,
                                R.string.remote_stopped,
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                    }
                    binding.serverSwitch.isEnabled = true
                    renderServer()
                    // Render ulang toggle juga: stop/start-gagal menulis
                    // pref pasangan (autostart ikut false) tetapi
                    // renderServer tak menyentuh checkbox-nya, jadi
                    // labelnya basi sampai kunjungan layar berikutnya
                    // (issue #920).
                    renderChecks()
                }
            }
        }
    }

    private fun renderToggle(btn: Button, on: Boolean, label: String) {
        // Status harus kentara tanpa mengandalkan warna saja: ON = tombol terisi
        // + label "ON", OFF = tombol tonal + label "OFF", plus ikon ujung.
        // Jarak ikon-teks 12dp, bukan 12 piksel mentah (issue #2488):
        // di layar density tinggi piksel mentah menyusut relatif.
        val state = getString(if (on) R.string.settings_badge_on else R.string.settings_badge_off)
        btn.text = getString(R.string.settings_toggle_state, label, state)
        btn.contentDescription = getString(R.string.settings_toggle_state_desc, label, state)
        if (on) {
            btn.setBackgroundResource(R.drawable.bg_btn_filled)
            btn.setTextColor(ContextCompat.getColor(this, R.color.white))
            freshToggleIcon(toggleCheckIcon)?.let { icon ->
                btn.setCompoundDrawablesRelative(null, null, icon, null)
                btn.compoundDrawablePadding = (12 * resources.displayMetrics.density).toInt()
            }
        } else {
            btn.setBackgroundResource(R.drawable.bg_btn_tv)
            btn.setTextColor(ContextCompat.getColor(this, R.color.text_primary))
            freshToggleIcon(toggleCloseIcon)?.let { icon ->
                btn.setCompoundDrawablesRelative(null, null, icon, null)
                btn.compoundDrawablePadding = (12 * resources.displayMetrics.density).toInt()
            }
        }
    }

    private fun renderChecks() {
        // Rekonsiliasi pasangan autostart/background (server #916,
        // unduhan #1209) kini satu sumber di StoragePrefs dan juga
        // berjalan di App.onCreate untuk jalur boot (issue #1237);
        // di sini ia menjamin render selalu menampilkan keadaan
        // yang sudah sembuh.
        StoragePrefs.healDivergedTogglePairs(this)
        renderToggle(
            binding.checkServerAutostart,
            StoragePrefs.isServerAutoStartEnabled(this),
            getString(R.string.settings_server_autostart)
        )
        renderToggle(
            binding.checkPinEnforced,
            StoragePrefs.isPinEnforced(this),
            getString(R.string.settings_pin_enforced)
        )
        renderToggle(
            binding.checkServerReadOnly,
            StoragePrefs.isServerReadOnly(this),
            getString(R.string.settings_server_read_only)
        )
        // Selaraskan saklar full-access dengan izin SISTEM live
        // (issue #1929; pola yang sama dengan baterai #523 di bawah):
        // di API 30+ akses yang berlaku adalah MANAGE_EXTERNAL_STORAGE,
        // bukan pref — pref mentah basi ke dua arah (saklar OFF tak
        // mencabut izin sistem; pencabutan di Pengaturan sistem tak
        // mematikan pref), jadi tampilan yang membaca pref mentah
        // berbohong. Di API <30 pref adalah saklar pengguna itu
        // sendiri: rekonsiliasi menulis nilai live (pref && izin
        // WRITE) kembali ke pref menghapus pilihan pengguna
        // permanen saat izin WRITE dicabut sementara (issue
        // #2940), jadi penulisan cermin hanya di API 30+ dan
        // tampilan API <30 mengikuti pref. Tulis hanya saat
        // nilainya berubah (issue #1075); renderChecks berjalan
        // dari onResume, jadi status terpulihkan tiap kali
        // pengguna kembali ke layar ini.
        val fullAccessShown = Permissions.fullAccessSwitchShownForSdk(
            Build.VERSION.SDK_INT,
            Permissions.needsAllFilesAccess(this),
            StoragePrefs.isFsFullAccessEnabled(this)
        )
        if (Permissions.fullAccessPrefMirrorsSystemForSdk(Build.VERSION.SDK_INT) &&
            StoragePrefs.isFsFullAccessEnabled(this) != fullAccessShown
        ) {
            // Rekonsiliasi diam (issue #2843): tampilan mengikuti
            // izin live dan render berikutnya mencoba lagi,
            // jadi kegagalan commit di sini tak di-toast berulang.
            StoragePrefs.setFsFullAccessEnabled(this, fullAccessShown)
        }
        renderToggle(
            binding.checkFsFullAccess,
            fullAccessShown,
            getString(R.string.settings_fs_full_access)
        )
        renderToggle(
            binding.checkBackground,
            StoragePrefs.isBackgroundEnabled(this),
            getString(R.string.settings_background)
        )
        renderToggle(
            binding.checkAutostart,
            StoragePrefs.isAutoStartEnabled(this),
            getString(R.string.settings_autostart)
        )
        // Selaraskan toggle baterai dengan status exemption SISTEM
        // (issue #523): pref ditulis optimistis sebelum dialog sistem
        // yang tak memberi callback hasil, jadi tanpa rekonsiliasi ini
        // toggle berbohong permanen sesudah pengguna menolak/menekan
        // Back atau mencabut exemption dari Pengaturan sistem.
        // renderChecks berjalan dari onResume, jadi status terpulihkan
        // tiap kali pengguna kembali ke layar ini.
        val pmBattery = getSystemService(Context.POWER_SERVICE) as PowerManager
        val batteryExemptNow = pmBattery.isIgnoringBatteryOptimizations(packageName)
        // Tulis hanya saat nilainya berubah (issue #1075): renderChecks
        // berjalan dari onResume dan hampir semua handler ketuk, jadi
        // penulisan tanpa syarat mengantrekan satu tulis disk (apply)
        // per render untuk nilai yang sama, selamanya. Rekonsiliasi
        // #523 tetap utuh: nilai berbeda dari sistem tetap ditulis.
        if (StoragePrefs.isBatteryExemptEnabled(this) != batteryExemptNow) {
            StoragePrefs.setBatteryExemptEnabled(this, batteryExemptNow)
        }
        renderToggle(
            binding.checkBattery,
            StoragePrefs.isBatteryExemptEnabled(this),
            getString(R.string.settings_battery)
        )
        renderToggle(
            binding.checkAutoOpen,
            StoragePrefs.isAutoOpenComplete(this),
            getString(R.string.settings_auto_open)
        )
        renderToggle(
            binding.checkSmallFirst,
            StoragePrefs.isSmallFirstEnabled(this),
            getString(R.string.settings_small_first)
        )
        renderToggle(
            binding.checkAutoSort,
            StoragePrefs.isAutoSortEnabled(this),
            getString(R.string.settings_auto_sort)
        )
        renderToggle(
            binding.checkDeletePartial,
            StoragePrefs.isDeletePartialOnCancel(this),
            getString(R.string.settings_delete_partial_on_cancel)
        )
    }

    /** Peringatan eksplisit commit saklar keamanan gagal
     *  (issue #2843): saklar kembali ke nilai lama tanpa
     *  penjelasan dulu membingungkan pemilik. */
    private fun warnSwitchSaveFailed() {
        Toast.makeText(
            this, R.string.settings_switch_save_failed, Toast.LENGTH_LONG
        ).show()
    }

    private fun wireServerChecks() {
        binding.checkServerAutostart.setOnClickListener {
            val next = !StoragePrefs.isServerAutoStartEnabled(this)
            StoragePrefs.setServerAutoStartEnabled(this, next)
            // Autostart hanya bermakna bila server boleh berjalan di
            // latar: semua situs start bergerbang pref background
            // (issue #914). Mencentang autostart ikut mengaktifkan
            // background agar toggle ini tidak mati senyap; mematikan
            // autostart tidak menyentuh background (server tetap boleh
            // berjalan, hanya tidak mulai otomatis sesudah boot).
            if (next) StoragePrefs.setServerBackgroundEnabled(this, true)
            renderChecks()
        }
        binding.checkPinEnforced.setOnClickListener {
            val next = !StoragePrefs.isPinEnforced(this)
            if (!next) {
                // Mematikan penegakan saat server jalan langsung
                // membuka server ke LAN tanpa login — konfirmasi
                // dulu (issue #1652); batal = pref tak berubah.
                confirmWidenAccess(R.string.confirm_pin_enforced_off) {
                    if (!StoragePrefs.setPinEnforced(this, false)) {
                        warnSwitchSaveFailed()
                    }
                    renderChecks()
                }
                return@setOnClickListener
            }
            // Efek samping hanya bila commit saklar sukses
            // (issue #2843): gagal simpan tak boleh menghentikan
            // server/background/autostart.
            if (!StoragePrefs.setPinEnforced(this, next)) {
                warnSwitchSaveFailed()
                renderChecks()
                return@setOnClickListener
            }
            if (next && StoragePrefs.getServerPin(this).isNullOrEmpty()) {
                StoragePrefs.setServerBackgroundEnabled(this, false)
                StoragePrefs.setServerAutoStartEnabled(this, false)
                lifecycleScope.launch {
                    // NonCancellable (issue #832, kelas #823): pref sudah
                    // terlanjur berubah di atas; stop yang terbatalkan di
                    // titik suspensi meninggalkan server menyala melawan
                    // pref + PIN wajib tanpa PIN.
                    stopServerForPinOrWarn()
                    // Langsung di sini, tanpa withContext terpisah
                    // (issue #840): lifecycleScope sudah berjalan di
                    // Main, dan hop Main ekstra adalah titik suspensi
                    // yang bisa membatalkan stopServiceIfIdle tepat
                    // sesudah stop — kedua situs saudara memanggilnya
                    // sinkron sesudah stop mereka.
                    stopServiceIfIdle()
                    renderServer()
                }
            }
            renderChecks()
        }
        binding.checkFsFullAccess.setOnClickListener {
            if (Permissions.fullAccessOffByPrefForSdk(Build.VERSION.SDK_INT)) {
                // API <30: pref adalah saklar pengguna itu sendiri
                // (issue #2940), jadi ketukan menanggapi pref yang
                // ditampilkan — bukan akses efektif live. Dulu
                // cabang dari live membuat saklar tak bisa menyala
                // saat izin WRITE belum ada (pref true langsung
                // dibalik rekonsiliasi) dan tak bisa mati saat
                // pref menyala tetapi WRITE dicabut.
                if (StoragePrefs.isFsFullAccessEnabled(this)) {
                    // Mematikan pref benar-benar mempersempit akses.
                    if (StoragePrefs.setFsFullAccessEnabled(this, false)) {
                        runCatching { App.httpServer.invalidateFsRootsCache() }
                    } else {
                        warnSwitchSaveFailed()
                    }
                } else {
                    // Menyalakan langsung melebarkan root server —
                    // konfirmasi dulu (issue #1652); batal = pref
                    // tak berubah.
                    confirmWidenAccess(R.string.confirm_fs_full_access_on) {
                        if (StoragePrefs.setFsFullAccessEnabled(this, true)) {
                            runCatching { App.httpServer.invalidateFsRootsCache() }
                            // API 23-28 akses efektif juga butuh izin
                            // WRITE (issue #2915): minta sekarang
                            // supaya saklar menyala tak senyap mati.
                            // API 29 tak ada izin itu (issue #2940);
                            // jangan panggil requestPermissionsIfNeeded
                            // di sana karena ia meminta izin baca
                            // media yang tak berkaitan.
                            if (Build.VERSION.SDK_INT in 23..28) {
                                requestPermissionsIfNeeded()
                            }
                        } else {
                            warnSwitchSaveFailed()
                        }
                        renderChecks()
                    }
                }
            } else if (!hasFullStorageAccess()) {
                // API 30+ cabang dari akses yang BERLAKU (live),
                // bukan pref mentah (issue #1929): tampilan saklar
                // mengikuti izin live, jadi ketukan menanggapi apa
                // yang terlihat. Menyalakan butuh izin sistem:
                // jelaskan dulu, lalu minta izin; pref aktif
                // otomatis saat kembali dari halaman izin bila
                // pengguna menyetujui (lihat onResume).
                offerSystemAllFilesAccess()
            } else {
                // API 30+: saklar TIDAK BISA mencabut
                // MANAGE_EXTERNAL_STORAGE secara programatik — menulis
                // pref false saja membiarkan server tetap menyajikan
                // /storage/emulated/0, jadi jangan pura-pura
                // mematikannya: tawarkan halaman izin sistem supaya
                // pemilik benar-benar bisa mencabutnya. Pref + tampilan
                // ikut izin live saat kembali (rekonsiliasi renderChecks).
                offerSystemAllFilesAccess(R.string.confirm_fs_full_access_off)
            }
            renderChecks()
        }
        binding.checkServerReadOnly.setOnClickListener {
            if (StoragePrefs.isServerReadOnly(this)) {
                // Mematikan read-only langsung membuka tulis/hapus
                // remote — konfirmasi dulu (issue #1652).
                confirmWidenAccess(R.string.confirm_server_read_only_off) {
                    if (StoragePrefs.setServerReadOnly(this, false)) {
                        // Status readOnly di-cache server: invalidasi agar remote web
                        // langsung menampilkan status baru (tanpa ini basi sampai restart).
                        App.httpServer.invalidateStatusCache()
                    } else {
                        warnSwitchSaveFailed()
                    }
                    renderChecks()
                }
            } else {
                if (StoragePrefs.setServerReadOnly(this, true)) {
                    // Status readOnly di-cache server: invalidasi agar remote web
                    // langsung menampilkan status baru (tanpa ini basi sampai restart).
                    App.httpServer.invalidateStatusCache()
                } else {
                    warnSwitchSaveFailed()
                }
                renderChecks()
            }
        }
        // PIN disimpan sebagai hash — field dikosongkan, hint menjelaskan
        // aturannya: kosong saat Simpan = PIN lama DIPERTAHANKAN (issue
        // #383: sebelumnya kosong berarti hapus, sehingga menyimpan
        // perubahan apa pun diam-diam mencabut PIN). Penghapusan PIN
        // adalah aksi eksplisit lewat tombol Remove PIN di bawah.
        binding.inputPin.setText("")
        binding.btnRemovePin.setOnClickListener {
            // Selama Simpan berjalan snapshot PIN-nya belum mendarat
            // (issue #2383): hapus PIN di jendela itu dibatalkan
            // snapshot Simpan sendiri. Tunggu Simpan selesai.
            if (savingSettings) return@setOnClickListener
            // Menghapus PIN permanen dan tak bisa dipulihkan — minta
            // konfirmasi dulu (issue #1653), pola dialog yang sama
            // dengan aksi destruktif lain di aplikasi (#1513).
            AlertDialog.Builder(this)
                .setMessage(R.string.confirm_remove_pin)
                .setNegativeButton(R.string.cancel, null)
                .setPositiveButton(R.string.delete) { _, _ ->
                    removeServerPin()
                }
                .showOnce()
        }
        // Penanda kotor kolom port (issue #1552): ketikan pengguna
        // menyalakan formEdited; pengisian programatik ditahan
        // updatingPortInput (pola storagePathEdited di berkas ini).
        binding.inputPort.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                if (!updatingPortInput) formEdited = true
            }
        })
        refreshPortInput()
        // #2209: pulihkan bendera kotor + ketikan port yang belum
        // disimpan. setText di bawah penjaga updatingPortInput
        // supaya watcher di atas tak menyalakan formEdited (bendera
        // sudah dipulihkan dari bundle di sini); bila bersih,
        // onResume menyegarkan dari prefs seperti biasa.
        formEdited = restoredFormEdited
        if (restoredFormEdited && restoredPortText != null) {
            updatingPortInput = true
            binding.inputPort.setText(restoredPortText)
            updatingPortInput = false
        }
        restoredFormEdited = false
        restoredPortText = null
        renderChecks()
    }

    /** Hapus PIN server (dipanggil sesudah konfirmasi, issue #1653).
     *  Hapus PIN + pref penegakan diterapkan SINKRON di main lebih
     *  dulu (issue #1294): pola sebelumnya menghapus PIN di dalam
     *  hop IO yang bisa batal — menekan Back di jendela itu membuat
     *  lifecycleScope batal sesudah PIN terhapus tetapi sebelum
     *  blok penegakan berjalan, sehingga server tetap hidup tanpa
     *  PIN wajib. Pola aman yang sama seperti handler penegakan
     *  lain di berkas ini: pref dulu, efek berat belakangan. */
    /** Stop server jalur keamanan PIN (issue #2310): hasil stop
     *  wajib dinilai — gagal berarti server bisa tetap terbuka
     *  tanpa PIN, dan pengguna harus tahu, bukan hanya badge ON. */
    private suspend fun stopServerForPinOrWarn() {
        val stopped = withContext(NonCancellable + Dispatchers.IO) {
            App.stopHttpServer()
        }
        if (!stopped && !isFinishing && !isDestroyed) {
            Toast.makeText(this, R.string.remote_stop_failed, Toast.LENGTH_LONG)
                .show()
        }
    }

    private fun removeServerPin() {
        // Gagal tulis (issue #2017): PIN tak terhapus — jangan catat
        // "PIN REMOVED" dan jangan cabut tautan share (tak ada yang
        // berubah); beri tahu pengguna lewat log + toast.
        if (StoragePrefs.setServerPin(this, null)) {
            // Cabut tautan share + token ZIP (issue #1934): hapus PIN adalah
            // ganti PIN — tautan cetakan sesi lama tak boleh tetap hidup.
            App.revokeAllShareTokens()
            App.logEvent("PIN REMOVED")
        } else {
            App.logEvent("PIN REMOVE FAILED")
            Toast.makeText(this, R.string.settings_pin_remove_failed, Toast.LENGTH_LONG).show()
        }
        // Kolom PIN dikosongkan: PIN yang sempat diketik (belum
        // disimpan) tak boleh tersimpan diam-diam lewat Simpan
        // berikutnya (issue #1653).
        binding.inputPin.setText("")
        // Sama seperti blok penegakan di saveSettings: PIN wajib
        // yang hilang mematikan server agar tak berjalan terbuka.
        val enforceStop = StoragePrefs.isPinEnforced(this) &&
            StoragePrefs.getServerPin(this).isNullOrEmpty()
        if (enforceStop) {
            StoragePrefs.setServerBackgroundEnabled(this, false)
            StoragePrefs.setServerAutoStartEnabled(this, false)
        }
        lifecycleScope.launch {
            if (enforceStop) {
                // NonCancellable (issue #832, kelas #823): PIN sudah
                // terhapus dan pref sudah mati di atas; stop yang
                // terbatalkan membuat server berjalan terbuka.
                stopServerForPinOrWarn()
                stopServiceIfIdle()
            }
            renderServer()
        }
    }

    private fun wireDownloadSettings() {
        binding.checkBackground.setOnClickListener {
            val next = !StoragePrefs.isBackgroundEnabled(this)
            StoragePrefs.setBackgroundEnabled(this, next)
            // Mematikan background ikut mematikan autostart (issue
            // #1238): tanpa ini renderChecks menyembuhkan background
            // kembali ON dan ketukan pengguna tampak ditolak tanpa
            // penjelasan. Pasangan ditulis bersama, pola handler
            // background server di berkas ini (#916).
            if (!next) StoragePrefs.setAutoStartEnabled(this, false)
            renderChecks()
        }
        binding.checkAutostart.setOnClickListener {
            val next = !StoragePrefs.isAutoStartEnabled(this)
            StoragePrefs.setAutoStartEnabled(this, next)
            // Autostart hanya bermakna bila unduhan boleh lanjut di
            // latar: resumeInterrupted dan doResumeAutoPaused sama-sama
            // bergerbang pref background (issue #1209, pola #914 pada
            // pasangan server). Mencentang autostart ikut mengaktifkan
            // background agar toggle ini tidak mati senyap; mematikan
            // autostart tidak menyentuh background.
            if (next) StoragePrefs.setBackgroundEnabled(this, true)
            renderChecks()
        }
        binding.checkBattery.setOnClickListener {
            // Exemption sistem sedang AKTIF (issue #531): aplikasi
            // tidak bisa mencabutnya secara programatik, dan sesudah
            // sinkronisasi #523 ketukan biasa menjadi no-op diam-diam
            // (pref ditulis false lalu renderChecks mengembalikannya
            // ke status sistem). Arahkan pengguna ke daftar optimasi
            // baterai sistem — satu-satunya tempat pencabutan bisa
            // terjadi — dan biarkan onResume menyelaraskan toggle.
            val pmBatteryTap = getSystemService(Context.POWER_SERVICE) as PowerManager
            if (pmBatteryTap.isIgnoringBatteryOptimizations(packageName)) {
                runCatching {
                    startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                }.onFailure {
                    Toast.makeText(this, R.string.battery_request_failed, Toast.LENGTH_LONG).show()
                }
                return@setOnClickListener
            }
            val next = !StoragePrefs.isBatteryExemptEnabled(this)
            StoragePrefs.setBatteryExemptEnabled(this, next)
            if (next) requestBatteryExemption()
            renderChecks()
        }
        binding.checkAutoOpen.setOnClickListener {
            StoragePrefs.setAutoOpenComplete(this, !StoragePrefs.isAutoOpenComplete(this))
            renderChecks()
        }
        binding.checkAutoSort.setOnClickListener {
            StoragePrefs.setAutoSortEnabled(this, !StoragePrefs.isAutoSortEnabled(this))
            renderChecks()
        }
        binding.checkSmallFirst.setOnClickListener {
            StoragePrefs.setSmallFirstEnabled(this, !StoragePrefs.isSmallFirstEnabled(this))
            renderChecks()
        }
        binding.checkDeletePartial.setOnClickListener {
            StoragePrefs.setDeletePartialOnCancel(this, !StoragePrefs.isDeletePartialOnCancel(this))
            renderChecks()
        }

        val concurrentOptions = resources.getStringArray(R.array.concurrent_options)
        setupSpinner(this, binding.spinnerConcurrent, concurrentOptions.toList())
        binding.spinnerConcurrent.setSelection(
            (StoragePrefs.maxConcurrent(this) - 1).coerceIn(0, concurrentOptions.size - 1)
        )
        binding.spinnerConcurrent.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                // Penjaga nilai-sama (issue #1100): callback awal spinner
                // selalu terpicu sekali oleh seleksi programatik saat
                // layar dibuka; tanpa penjaga ini membuka Pengaturan
                // menulis ulang pref + me-refresh engine tanpa ada
                // perubahan. Pola yang sama di semua spinner di bawah.
                val newValue = position + 1
                if (newValue == StoragePrefs.maxConcurrent(this@SettingsActivity)) return
                // Tanpa formEdited (issue #1654): spinner langsung
                // tersimpan; bendera itu hanya untuk kolom port.
                StoragePrefs.setMaxConcurrent(this@SettingsActivity, newValue)
                runCatching { App.engine.refreshMaxConcurrent() }
            }
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }

        val currentSpeed = StoragePrefs.speedLimitKbps(this)
        val speedOptions = resources.getStringArray(R.array.speed_limit_options).toMutableList()
        val speedKbps = SpeedOptions.SPEED_KBPS
        if (currentSpeed !in speedKbps) {
            speedOptions.add(getString(R.string.settings_speed_custom, currentSpeed))
        }
        setupSpinner(this, binding.spinnerSpeed, speedOptions)
        binding.spinnerSpeed.setSelection(
            if (currentSpeed in speedKbps) speedKbps.indexOf(currentSpeed) else speedOptions.size - 1
        )
        binding.spinnerSpeed.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                // Cabang Custom membaca pref SEGAR (issue #1000),
                // bukan tangkapan saat layar dibuka: nilai bisa
                // berubah dari remote web selama Settings terbuka,
                // dan tangkapan basi akan menimpanya diam-diam.
                // Pola yang sama di spinner segmen/timeout di bawah.
                val newSpeed = if (position < speedKbps.size) speedKbps[position]
                    else StoragePrefs.speedLimitKbps(this@SettingsActivity)
                // Penjaga nilai-sama (issue #1100).
                if (newSpeed == StoragePrefs.speedLimitKbps(this@SettingsActivity)) return
                // Tanpa formEdited (issue #1654): spinner langsung
                // tersimpan; bendera itu hanya untuk kolom port.
                StoragePrefs.setSpeedLimitKbps(this@SettingsActivity, newSpeed)
                // Limiter global di-cache di engine: tanpa refresh, nilai baru
                // tak berlaku sampai restart (kecuali dimatikan ke 0).
                runCatching { App.engine.refreshSpeedLimit() }
            }
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }

        val retryOptions = resources.getStringArray(R.array.retry_options)
        setupSpinner(this, binding.spinnerRetry, retryOptions.toList())
        binding.spinnerRetry.setSelection(
            StoragePrefs.maxRetries(this).coerceIn(0, retryOptions.size - 1)
        )
        binding.spinnerRetry.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                // Penjaga nilai-sama (issue #1100).
                if (position == StoragePrefs.maxRetries(this@SettingsActivity)) return
                // Tanpa formEdited (issue #1654): spinner langsung
                // tersimpan; bendera itu hanya untuk kolom port.
                StoragePrefs.setMaxRetries(this@SettingsActivity, position)
            }
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }

        val segmentValues = intArrayOf(1, 2, 4, 6, 8)
        val currentSegments = StoragePrefs.segmentCount(this)
        val segmentOptions = resources.getStringArray(R.array.segment_options).toMutableList()
        // Nilai tersimpan di luar daftar (issue #904): rentang pref
        // (1-8) lebih lebar dari daftar spinner, jadi nilai warisan
        // seperti 3 tak terwakili — tampilkan sebagai opsi Custom
        // (pola spinner speed #506). Tanpa ini indexOf -1 diruntuhkan
        // ke indeks 0 dan callback awal spinner menimpa nilai asli
        // hanya karena halaman Pengaturan dibuka.
        if (currentSegments !in segmentValues) {
            segmentOptions.add(getString(R.string.settings_custom_plain, currentSegments))
        }
        setupSpinner(this, binding.spinnerSegments, segmentOptions)
        binding.spinnerSegments.setSelection(
            if (currentSegments in segmentValues) segmentValues.indexOf(currentSegments)
            else segmentOptions.size - 1
        )
        binding.spinnerSegments.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                val newSegments = if (position in segmentValues.indices) segmentValues[position]
                    else StoragePrefs.segmentCount(this@SettingsActivity)
                // Penjaga nilai-sama (issue #1100).
                if (newSegments == StoragePrefs.segmentCount(this@SettingsActivity)) return
                // Tanpa formEdited (issue #1654): spinner langsung
                // tersimpan; bendera itu hanya untuk kolom port.
                StoragePrefs.setSegmentCount(this@SettingsActivity, newSegments)
            }
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }

        val connectValues = intArrayOf(5, 10, 15, 30, 60)
        val currentConnect = StoragePrefs.getConnectTimeoutSec(this)
        val connectOptions = resources.getStringArray(R.array.connect_timeout_options).toMutableList()
        // Opsi Custom untuk nilai di luar daftar (issue #904, pola
        // yang sama seperti spinner segmen di atas).
        if (currentConnect !in connectValues) {
            connectOptions.add(getString(R.string.settings_custom_seconds, currentConnect))
        }
        setupSpinner(this, binding.spinnerConnectTimeout, connectOptions)
        binding.spinnerConnectTimeout.setSelection(
            if (currentConnect in connectValues) connectValues.indexOf(currentConnect)
            else connectOptions.size - 1
        )
        binding.spinnerConnectTimeout.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                val newConnect = if (position in connectValues.indices) connectValues[position]
                    else StoragePrefs.getConnectTimeoutSec(this@SettingsActivity)
                // Penjaga nilai-sama (issue #1100).
                if (newConnect == StoragePrefs.getConnectTimeoutSec(this@SettingsActivity)) return
                // Tanpa formEdited (issue #1654): spinner langsung
                // tersimpan; bendera itu hanya untuk kolom port.
                StoragePrefs.setConnectTimeoutSec(this@SettingsActivity, newConnect)
                runCatching { App.engine.refreshTimeouts() }
            }
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }

        val readValues = intArrayOf(10, 15, 30, 60, 120)
        val currentRead = StoragePrefs.getReadTimeoutSec(this)
        val readOptions = resources.getStringArray(R.array.read_timeout_options).toMutableList()
        // Opsi Custom untuk nilai di luar daftar (issue #904).
        if (currentRead !in readValues) {
            readOptions.add(getString(R.string.settings_custom_seconds, currentRead))
        }
        setupSpinner(this, binding.spinnerReadTimeout, readOptions)
        binding.spinnerReadTimeout.setSelection(
            if (currentRead in readValues) readValues.indexOf(currentRead)
            else readOptions.size - 1
        )
        binding.spinnerReadTimeout.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                val newRead = if (position in readValues.indices) readValues[position]
                    else StoragePrefs.getReadTimeoutSec(this@SettingsActivity)
                // Penjaga nilai-sama (issue #1100).
                if (newRead == StoragePrefs.getReadTimeoutSec(this@SettingsActivity)) return
                // Tanpa formEdited (issue #1654): spinner langsung
                // tersimpan; bendera itu hanya untuk kolom port.
                StoragePrefs.setReadTimeoutSec(this@SettingsActivity, newRead)
                runCatching { App.engine.refreshTimeouts() }
            }
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }

        // User-Agent: preset spinner + optional custom input
        val uaPresets = listOf(
            "Default (Chrome Mobile)" to "",
            "Chrome Desktop" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36",
            "Firefox Desktop" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:125.0) Gecko/20100101 Firefox/125.0",
            "Safari (iPhone)" to "Mozilla/5.0 (iPhone; CPU iPhone OS 17_4 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/17.4 Mobile/15E148 Safari/604.1",
            "Chrome (Android)" to "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36",
            "curl" to "curl/8.5.0",
            "Wget" to "Wget/1.21.4",
            "Custom..." to "CUSTOM"
        )
        val spinnerUA = findViewById<Spinner>(R.id.spinner_user_agent)
        val customUAInput = findViewById<EditText>(R.id.edit_user_agent)
        // Simpan referensi + nilai preset untuk penyegaran onResume
        // (issue #1840) — lihat refreshUserAgentFromPrefs.
        spinnerUserAgent = spinnerUA
        customUaInput = customUAInput
        uaPresetValues = uaPresets.map { it.second }
        val uaLabels = uaPresets.map { it.first }
        setupSpinner(this, spinnerUA, uaLabels)
        val savedUA = StoragePrefs.getUserAgent(this)
        // UA tersimpan yang tak cocok dengan preset mana pun adalah UA
        // KUSTOM (disimpan mentah oleh TextWatcher): petakan ke indeks
        // Custom, bukan dipaksa 0 (issue #506). Pemaksaan lama membuat
        // spinner menampilkan Default dan menyembunyikan kolom kustom,
        // padahal UA kustom itulah yang aktif di engine — dan callback
        // awal listener di posisi 0 berisiko menimpa UA tersimpan
        // menjadi kosong.
        val savedIdx = uaPresets.indexOfFirst { it.second == savedUA }
            .let { if (it >= 0) it else uaPresets.size - 1 }
        spinnerUA.setSelection(savedIdx)
        customUAInput.setText(savedUA)
        customUAInput.visibility = if (savedIdx == uaPresets.size - 1) View.VISIBLE else View.GONE
        // Callback pertama listener adalah seleksi programatik awal
        // (issue #1013): pada seleksi itu kolom kustom ditampilkan
        // TANPA merebut fokus — requestFocus hanya untuk pilihan
        // Custom yang benar-benar diketuk pengguna.
        var uaInitialCallbackPending = true
        // #2342: posisi terpilih dilacak sendiri, bukan dibaca dari
        // spinnerUA.selectedItemPosition: sebelum layout pertama
        // setSelection baru mencatat posisi berikutnya sehingga
        // selectedItemPosition masih INVALID_POSITION (-1) dan
        // watcher pemulihan UA tak pernah menyala.
        var uaCustomSelected = savedIdx == uaPresets.size - 1
        spinnerUA.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                val value = uaPresets[position].second
                uaCustomSelected = position == uaPresets.size - 1
                val isInitial = uaInitialCallbackPending
                uaInitialCallbackPending = false
                // Seleksi programatik penyegaran prefs (issue
                // #2822): tampilkan/sembunyikan kolom saja, tanpa
                // efek samping pilihan pengguna di bawah.
                val expectedProgrammatic = uaProgrammaticPosition
                uaProgrammaticPosition = -1
                val isProgrammatic = updatingUaSelection ||
                    position == expectedProgrammatic
                // Tanpa formEdited (issue #1654): spinner langsung
                // tersimpan; bendera itu hanya untuk kolom port.
                if (value == "CUSTOM") {
                    customUAInput.visibility = View.VISIBLE
                    if (!isInitial && !isProgrammatic) {
                        // Memilih Custom lagi sesudah preset wajib
                        // menerapkan teks yang tampil (issue
                        // #2634): tanpa bendera kotor, gerbang
                        // flush #2583 membuat UI menunjukkan
                        // Custom + teks lama sedangkan UA aktif
                        // tetap preset. Flush sinkron sejajar
                        // preset yang langsung tersimpan; penjaga
                        // nilai-sama di runnable menahan tulis
                        // bila teks memang sudah aktif.
                        customUaEdited = true
                        flushCustomUa?.invoke()
                        customUAInput.requestFocus()
                    }
                } else {
                    customUAInput.visibility = View.GONE
                    // #2242: preset dipilih — ketikan kustom lama
                    // ditinggalkan pengguna, bendera kotornya gugur
                    // supaya onResume boleh menyegarkan lagi dari prefs.
                    // Seleksi programatik penyegaran (#2822) tak
                    // menyentuh bendera maupun prefs: nilainya
                    // memang sudah dari prefs.
                    if (!isProgrammatic) customUaEdited = false
                    // Penjaga nilai-sama (issue #1100): callback awal tak
                    // menulis ulang UA yang sama + me-refresh engine.
                    if (!isProgrammatic &&
                        value != StoragePrefs.getUserAgent(this@SettingsActivity)
                    ) {
                        StoragePrefs.setUserAgent(this@SettingsActivity, value)
                        runCatching { App.engine.refreshUserAgent() }
                    }
                }
            }
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }
        // Terapkan UA kustom dengan debounce (issue #1073): dulu tiap
        // ketukan langsung menulis prefs + refresh engine, jadi
        // mengetik UA 100+ karakter membayar 100+ antrean tulis disk
        // dan 100+ refresh untuk nilai antara yang tak pernah dipakai.
        // Pola debounce yang sama seperti pencarian Log (issue #803),
        // jeda 450 ms sejajar debounce probe MainActivity.
        val applyCustomUA = Runnable {
            // Hanya ketikan kotor yang boleh menulis (issue #2583):
            // flush onPause/Simpan tanpa ketikan tertunda sebelumnya
            // menulis ulang teks basi di kolom, menimpa perubahan UA
            // dari remote yang refresh-nya dilewati karena fokus/form
            // kotor. Bendera kotor dipasang watcher + pemulihan bundle.
            if (uaCustomSelected && customUaEdited) {
                val newUA = customUAInput.text?.toString().orEmpty()
                // Penjaga nilai-sama sekelas #1100 (issue #1117):
                // ketik lalu hapus kembali ke nilai asal tidak perlu
                // membayar tulis disk + refresh engine untuk nilai
                // yang identik.
                if (newUA != StoragePrefs.getUserAgent(this@SettingsActivity)) {
                    StoragePrefs.setUserAgent(this@SettingsActivity, newUA)
                    runCatching { App.engine.refreshUserAgent() }
                }
                // #2242: debounce sudah jalan — teks kini sama dengan
                // prefs (ditulis barusan, atau memang sudah sama lewat
                // penjaga #1117), jadi bendera kotor gugur dan onResume
                // boleh menyegarkan lagi. Aman di sini: runnable lama
                // selalu dibatalkan tiap ketukan baru, jadi yang jalan
                // hanyalah runnable sesudah ketukan terakhir.
                customUaEdited = false
            }
        }
        // Flush sinkron debounce di atas (issue #2484): batalkan
        // runnable tertunda lalu jalankan sekarang juga — penjaga
        // nilai-sama + bendera kotor di dalam runnable tetap berlaku,
        // jadi flush saat tak ada ketikan tertunda tak menulis apa pun.
        flushCustomUa = {
            customUAInput.removeCallbacks(applyCustomUA)
            applyCustomUA.run()
        }
        customUAInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                // setText penyegaran prefs bukan ketikan (issue
                // #2822): jangan tandai kotor/jadwalkan tulis-balik.
                if (uaCustomSelected && !updatingUaSelection) {
                    // #2242: ketikan kustom kini kotor (belum di prefs)
                    // sampai debounce di atas menulisnya.
                    customUaEdited = true
                    customUAInput.removeCallbacks(applyCustomUA)
                    customUAInput.postDelayed(applyCustomUA, 450L)
                }
            }
        })
        // #2242: pulihkan ketikan UA kustom yang belum sempat ditulis
        // prefs (pola #2209) — setText DI SINI, sesudah watcher
        // dipasang, supaya afterTextChanged memasang ulang debounce
        // dan tulis prefs yang mati bersama proses lama selesai 450 ms
        // kemudian; tanpa ini teks pulih di layar tapi tak pernah
        // tersimpan sampai ketukan berikutnya. Hanya bila spinner
        // memang di Custom: bila prefs kini preset, teks lama di kolom
        // tersembunyi itu sudah ditinggalkan pengguna.
        if (restoredCustomUaEdited && restoredCustomUaText != null &&
            savedIdx == uaPresets.size - 1
        ) {
            customUAInput.setText(restoredCustomUaText)
            customUAInput.setSelection(customUAInput.text.length)
            // #2342: pasang bendera + debounce eksplisit, jangan
            // mengandalkan watcher (posisi spinner belum tentu
            // terbaca sebelum layout pertama).
            customUaEdited = true
            customUAInput.removeCallbacks(applyCustomUA)
            customUAInput.postDelayed(applyCustomUA, 450L)
        }
        restoredCustomUaEdited = false
        restoredCustomUaText = null
    }

    private fun wireStorageSection() {
        // View binding tidak mengekspos view dari <include>, jadi pakai
        // findViewById (pola yang sama seperti MainActivity).
        val pathInput = findViewById<EditText>(R.id.input_storage_path)
        activeStorageInput = pathInput
        storagePathEdited = restoredStoragePathEdited
        pathInput.setText(StoragePrefs.getTextFolder(this) ?: defaultDownloadsPath())
        pathInput.setSelection(pathInput.text.length)
        // #2209: pulihkan ketikan path utama yang belum disimpan —
        // sebelum watcher dipasang (setText di sini tak menyalakan
        // bendera; benderanya sudah dipulihkan dari bundle di atas).
        if (restoredStoragePathEdited && restoredStoragePathText != null) {
            pathInput.setText(restoredStoragePathText)
            pathInput.setSelection(pathInput.text.length)
        }
        restoredStoragePathEdited = false
        restoredStoragePathText = null
        pathInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                if (!updatingStorageInput) storagePathEdited = true
            }
        })
        val box = findViewById<LinearLayout>(R.id.extra_folders_container)
        (restoredExtraFolders ?: StoragePrefs.getExtraFolders(this))
            .forEach { addExtraFolderRow(box, it) }
        // Baris penunggu pemilih folder (issue #1932): pulihkan slotnya
        // ke baris yang sama sesudah activity dibuat ulang, supaya
        // hasil pemilih yang kembali tetap dipasangkan. Baris kosong
        // tak tersimpan di STATE_EXTRA_FOLDERS — sisipkan lagi di
        // peringkatnya sebelum mengikat slotnya.
        if (restoredPendingExtraFolderIndex >= 0) {
            if (restoredPendingExtraFolderEmpty) {
                addExtraFolderRow(box, "", restoredPendingExtraFolderIndex)
            }
            pendingExtraFolderInput = box.getChildAt(restoredPendingExtraFolderIndex)
                ?.findViewById<EditText>(R.id.extra_folder_path)
            restoredPendingExtraFolderIndex = -1
            restoredPendingExtraFolderEmpty = false
        }
        // #2179: buat ulang baris Extra kosong yang hilang dari
        // STATE_EXTRA_FOLDERS (folderInputValues membuang yang kosong)
        // — jumlahnya dari STATE_EXTRA_FOLDER_COUNT. Baris penunggu
        // kosong #1932 di atas sudah masuk childCount, jadi hanya
        // kekurangannya yang ditambah, di akhir (baris kosong tak
        // punya nilai yang urutannya perlu dijaga).
        repeat(emptyRowsToRestore(restoredExtraFolderCount, box.childCount)) {
            addExtraFolderRow(box, "")
        }
        restoredExtraFolderCount = -1
        findViewById<Button>(R.id.btn_add_folder).setOnClickListener {
            if (box.childCount >= StoragePrefs.MAX_FOLDER_ROWS) {
                Toast.makeText(
                    this, R.string.folder_limit_reached, Toast.LENGTH_SHORT
                ).show()
            } else {
                addExtraFolderRow(box, "")
            }
        }
        // Overflow warisan di atas plafon baris (issue #2887):
        // entri ke-65+ tak tampil, jadi keberadaannya wajib
        // diberitahukan — bukan terpotong senyap lalu terhapus
        // permanen oleh Simpan berikutnya (setter kini
        // melestarikannya di belakang daftar tampil).
        val folderOverflow = StoragePrefs.getExtraFoldersOverflow(this).size +
            StoragePrefs.getGalleryFoldersOverflow(this).size
        if (folderOverflow > 0) {
            Toast.makeText(
                this,
                getString(R.string.folder_overflow_kept, folderOverflow),
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private fun addExtraFolderRow(box: LinearLayout, path: String, atIndex: Int = -1) {
        // Plafon baris (issue #2829), sama seperti galeri.
        if (box.childCount >= StoragePrefs.MAX_FOLDER_ROWS) return
        val row = layoutInflater.inflate(R.layout.row_extra_folder, box, false)
        val input = row.findViewById<EditText>(R.id.extra_folder_path)
        input.setText(path)
        input.setSelection(input.text.length)
        // Jalur utama isi baris (issue #1846): pilih volume + folder
        // lewat pemilih sistem, bukan ketik manual. Kolom tetap bisa
        // diketik (opsi lanjutan) dan tetap divalidasi saat Simpan.
        row.findViewById<Button>(R.id.btn_pick_folder).setOnClickListener {
            // Issue #2088: abaikan ketuk kedua selama satu pemilih
            // volume masih berjalan. Cek sinkron di main thread ini
            // menutup jendela penuh: tak ada suspensi antara cek dan
            // pengisian slot, jadi ketuk kedua tak bisa menyela.
            // (Cek di dalam coroutine showVolumeChooser sudah terlambat
            // — coroutine kedua telanjur diluncurkan dan dialog
            // keduanya menumpuk di atas dialog pertama.)
            if (volumeChooserInFlight) return@setOnClickListener
            volumeChooserInFlight = true
            // Issue #2117: catat generasi Simpan saat permintaan
            // pilih ini dimulai — hasil yang mendarat sesudah satu
            // Simpan tuntas ditolak gerbang generasi.
            pendingExtraFolderEpoch = settingsSaveEpoch
            pendingExtraFolderInput = input
            showVolumeChooser()
        }
        row.findViewById<Button>(R.id.btn_remove_folder).setOnClickListener {
            box.removeView(row)
            refreshFolderRowDescriptions(box, gallery = false)
        }
        input.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                refreshFolderRowDescription(box, row, gallery = false)
            }
        })
        // atIndex >= 0: sisipkan di posisi itu (pemulihan baris
        // penunggu kosong, issue #1932); selebihnya tambah di akhir.
        // Penyegaran hanya dari posisi sisip ke akhir (issue
        // #2886): baris sebelum sisipan nomornya tak berubah,
        // tambah di akhir hanya menyegarkan baris baru.
        val refreshFrom = folderRowRefreshFrom(box.childCount, atIndex)
        if (atIndex in 0..box.childCount) box.addView(row, atIndex) else box.addView(row)
        refreshFolderRowDescriptions(
            box, gallery = false, fromIndex = refreshFrom
        )
    }

    /**
     * Daftar volume yang benar-benar terpasang (issue #1846, #1968):
     * tiga sumber digabung lalu didedup — getExternalFilesDirs saja
     * TIDAK cukup: menurut dokumen Android ia tak memuat perangkat
     * transient seperti USB flash drive, jadi chooser bisa hanya
     * menampilkan Internal padahal USB terpasang. Sumber 2
     * (StorageManager, API 24+) memakai enumerasi volume sistem yang
     * sama dengan resolvePickedVolume (#1850); sumber 3 (anak /storage)
     * satu-satunya yang tersedia di API 23 (STB pemilik, Android 6).
     * Kandidat dari sumber 2 hanya diterima bila benar-benar ada
     * sebagai direktori dan ter-mount (MEDIA_MOUNTED); kandidat sumber 3
     * juga disaring titik mount hidup dari /proc/mounts (issue #2043)
     * supaya direktori bekas volume yang sudah dicabut tak tampil
     * sebagai volume hantu. Ruang bebas
     * dibaca lewat StatFs; null bila tak terbaca (volume tetap tampil
     * tanpa angka). Murni I/O berkas — dipanggil dari Dispatchers.IO.
     */
    private fun listMountedVolumes(): List<Pair<File, Long?>> {
        val roots = mutableListOf<File>()
        runCatching { getExternalFilesDirs(null) }.getOrNull()
            ?.filterNotNull()
            ?.mapNotNull { VolumePaths.volumeRootOf(it) }
            ?.let { roots += it }
        roots += storageManagerRoots()
        // Issue #2043: baca gagal / kosong = keadaan mount tak
        // diketahui -> himpunan null, storageChildRoots fail-open ke
        // perilaku lama supaya volume sah tak hilang dari pemilih.
        // Sumber 1/2 di atas tetap jalan apa pun hasilnya.
        val mountedPaths = runCatching { File("/proc/mounts").readText() }
            .getOrNull()?.let { VolumePaths.parseMountedPaths(it) }
            ?.takeIf { it.isNotEmpty() }
        roots += VolumePaths.storageChildRoots(File("/storage"), mountedPaths)
        return roots.distinctBy { it.absolutePath }
            .map { root ->
                val free = runCatching {
                    StatFs(root.absolutePath).availableBytes
                }.getOrNull()
                root to free
            }
    }

    /**
     * Akar volume ter-mount lewat StorageManager (issue #1968, API 24+):
     * getStorageVolumes memuat semua volume sistem termasuk USB, yang
     * tak dijamin ada di getExternalFilesDirs. Hanya volume
     * MEDIA_MOUNTED; direktori diambil dari StorageVolume.directory
     * (API 30+) dan jatuh ke turunan /storage/<uuid> di API 24-29 —
     * turunan string itu hanya diterima bila direktorinya benar-benar
     * ada (takeIf isDirectory), karena nama mount tak dijamin sama
     * dengan UUID (#1850). Gagal apa pun -> daftar kosong, pemanggil
     * tetap punya dua sumber lain.
     */
    private fun storageManagerRoots(): List<File> {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return emptyList()
        return runCatching {
            val sm = getSystemService(StorageManager::class.java)
                ?: return emptyList()
            sm.storageVolumes.mapNotNull { vol ->
                if (vol.state != Environment.MEDIA_MOUNTED) return@mapNotNull null
                // StorageVolume.directory (getDirectory) baru API 30 (R);
                // memanggilnya di bawah itu gagal lint NewApi meski guard N
                // sudah ada — direktori API hanya dibaca bila SDK >= R.
                val dir = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    runCatching { vol.directory }.getOrNull()
                } else {
                    null
                }
                val root = dir
                    ?: VolumePaths.volumeRootFromUuid(vol.uuid, vol.isPrimary)
                root?.takeIf { it.isDirectory }
            }
        }.getOrDefault(emptyList())
    }

    /**
     * Ada folder Extra volume sekunder yang belum dinaungi hibah tulis
     * SAF persisten (issue #2424) — folder seperti itu terbaca tetapi
     * tak bisa ditulis upload/publish sampai dipilih ulang.
     */
    private fun extraFolderNeedsSafGrant(): Boolean {
        if (!VolumePaths.needsSafForSecondaryWrite(
                Build.VERSION.SDK_INT, hasFullStorageAccess()
            )
        ) return false
        val grantDocIds = runCatching {
            contentResolver.persistedUriPermissions
                .filter {
                    it.isWritePermission &&
                        // Hanya hibah ExternalStorageProvider yang
                        // dihitung jalur tulis FileSaver (issue
                        // #2517): hibah provider dokumen lain dengan
                        // docId berbentuk sama dulu meredam toast
                        // peringatan padahal tulis tetap gagal.
                        it.uri.authority ==
                        "com.android.externalstorage.documents"
                }
                .mapNotNull {
                    runCatching { DocumentsContract.getTreeDocumentId(it.uri) }.getOrNull()
                }
        }.getOrDefault(emptyList())
        return StoragePrefs.getExtraFolders(this).any { folder ->
            VolumePaths.isSecondaryVolumePath(folder) &&
                VolumePaths.safGrantForPath(folder, grantDocIds) == null
        }
    }

    /**
     * Dropdown volume (issue #1846): pengguna memilih volume yang
     * terpasang, lalu pemilih folder sistem dibuka dengan posisi awal
     * di akar volume itu. Tanpa volume terpasang, picker tak dibuka.
     */
    private fun showVolumeChooser() {
        volumeChooserJob = lifecycleScope.launch {
            val volumes = withContext(Dispatchers.IO) { listMountedVolumes() }
            // Penjaga seumur activity (pola #300, issue #1868): daftar
            // volume dimuat di IO — pengguna bisa menekan Back di tengah
            // jalan, dan show() pada activity yang sedang finishing
            // melempar BadTokenException.
            if (isFinishing || isDestroyed) {
                drainPendingDialogRetries(attachUpdateIfIdle = true)
                return@launch
            }
            // Issue #2087 (residu #2056) + #2117: Simpan bisa ditekan
            // selama pemuatan volume di IO — tombol Simpan masih aktif
            // sampai wireSave membekukan baris. Bila dialog tetap
            // ditampilkan, pilihan volume + folder mendarat sesudah
            // snapshot folder Simpan dibaca, jadi folder itu hilang
            // diam-diam padahal toast berkata tersimpan.
            // Cek savingSettings di sini HANYA menahan hop yang
            // selesai SELAMA Simpan berjalan. Klaim lama bahwa cek ini
            // menutup celah sepenuhnya salah untuk hop yang selesai
            // SESUDAH Simpan tuntas: savingSettings sudah false lagi,
            // dialog tetap tampil dan hasil pilih mendarat tak
            // tersimpan. Kasus itu ditutup dua lapis: wireSave
            // membatalkan coroutine ini saat Simpan ditekan, dan
            // gerbang generasi di bawah menolak hop yang selesai
            // sesudah satu Simpan tuntas. Tak ada suspensi di antara
            // cek dan show(), jadi Simpan tak bisa menyela di tengahnya.
            if (savingSettings || pendingExtraFolderEpoch != settingsSaveEpoch) {
                Toast.makeText(
                    this@SettingsActivity,
                    if (savingSettings) R.string.storage_picker_saving
                    else R.string.storage_pick_after_save,
                    Toast.LENGTH_LONG
                ).show()
                pendingExtraFolderInput = null
                volumeChooserInFlight = false
                // Berakhir toast tanpa dialog (issue #3061):
                // lanjutkan antrean/presentasi yang menunggu.
                drainPendingDialogRetries(attachUpdateIfIdle = true)
                return@launch
            }
            if (volumes.isEmpty()) {
                Toast.makeText(
                    this@SettingsActivity,
                    R.string.storage_picker_unavailable,
                    Toast.LENGTH_LONG
                ).show()
                pendingExtraFolderInput = null
                volumeChooserInFlight = false
                drainPendingDialogRetries(attachUpdateIfIdle = true)
                return@launch
            }
            val labels = volumes.map { (root, free) ->
                val name = if (root.absolutePath == "/storage/emulated/0") {
                    getString(R.string.storage_volume_internal)
                } else {
                    getString(R.string.storage_volume_external, root.name)
                }
                if (free != null) {
                    "$name - " + getString(R.string.storage_volume_free, Formats.bytes(free))
                } else {
                    name
                }
            }.toTypedArray()
            // Butir daftar dikunci ke text_primary lewat layout eksplisit
            // (issue #1848): setItems bawaan memakai warna
            // textColorAlertDialogListItem dari induk tema gelap (putih)
            // yang tak terbaca di atas panel dialog terang.
            val adapter = ArrayAdapter(
                this@SettingsActivity,
                R.layout.item_dialog_list,
                labels
            )
            AlertDialog.Builder(this@SettingsActivity)
                .setTitle(R.string.storage_choose_volume)
                .setAdapter(adapter) { _, which ->
                    launchExtraFolderPicker(volumes[which].first)
                }
                .setOnCancelListener {
                    volumeChooserInFlight = false
                    pendingExtraFolderInput = null
                }
                // Kalah slot dialog (mis. tawaran izin Simpan
                // atau dialog update) = antre, bukan buang
                // senyap (issue #2995); saat antrean jalan,
                // gerbang Simpan/generasi dinilai ulang karena
                // keadaan bisa berubah selama menunggu.
                .showOnce() ?: pendingDialogRetries.add {
                    if (isFinishing || isDestroyed) {
                        volumeChooserInFlight = false
                        pendingExtraFolderInput = null
                    } else if (
                        savingSettings ||
                        pendingExtraFolderEpoch != settingsSaveEpoch
                    ) {
                        Toast.makeText(
                            this@SettingsActivity,
                            if (savingSettings) {
                                R.string.storage_picker_saving
                            } else {
                                R.string.storage_pick_after_save
                            },
                            Toast.LENGTH_LONG
                        ).show()
                        volumeChooserInFlight = false
                        pendingExtraFolderInput = null
                    } else {
                        showVolumeChooser()
                    }
                }
        }
    }

    /**
     * Buka pemilih folder sistem (SAF) dengan posisi awal di akar volume
     * yang dipilih (issue #1846). Kembaran launchDocumentTree di
     * MainActivity (untuk pindah item) — bedanya posisi awal mengikuti
     * volume, bukan folder Download.
     */
    private fun launchExtraFolderPicker(volumeRoot: File) {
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
            pendingExtraFolderInput = null
            volumeChooserInFlight = false
            return
        }
        extraFolderPicker.launch(volumeInitialUri(volumeRoot))
    }

    /**
     * URI awal pemilih untuk akar volume (issue #1846): ID dokumen akar
     * volume ("primary:" / "6EC3-C749:"). EXTRA_INITIAL_URI baru ada di
     * API 26 — di bawah itu pemilih dibuka tanpa posisi awal (pola yang
     * sama dengan downloadsInitialUri di MainActivity).
     */
    private fun volumeInitialUri(volumeRoot: File): Uri? {
        if (Build.VERSION.SDK_INT < 26) return null
        val volumeId = VolumePaths.volumeIdOf(volumeRoot) ?: return null
        return runCatching {
            DocumentsContract.buildDocumentUri(
                "com.android.externalstorage.documents", "$volumeId:"
            )
        }.getOrNull()
    }

    /**
     * Hasil pemilih folder untuk satu baris Extra folder (issue #1846):
     * tree URI diubah ke path berkas lewat VolumePaths supaya tetap
     * tersimpan sebagai path (bukan URI) seperti Extra folders selama
     * ini. Akar volume atau folder di luar batas admission ditolak
     * dengan pesan yang menyebut sebabnya — bukan toast invalid generik.
     * Folder harus sudah ada DAN terlihat aplikasi (cek isDirectory di
     * latar); bila tak terlihat padahal izin "All files access" belum
     * diberikan (mis. kartu SD/USB di Android 11+), pengguna ditawari
     * halaman izin sistem (issue #1849).
     *
     * Tahap 2 issue #1850: bila izin sudah ada tetapi folder tetap tak
     * terlihat, jangan lagi menebak — petakan volume lewat StorageManager
     * (direktori mount sebenarnya + keadaan ter-mount sistem) dan
     * klasifikasikan: volume tak ter-mount -> dialog cabut-pasang USB;
     * volume ter-mount tapi tak terlihat aplikasi -> dialog restart
     * aplikasi (proses kemungkinan sudah jalan sebelum drive dipasang);
     * mount terlihat tapi folder tak terlihat -> dialog diagnostik lama
     * (tree ID + path). Bila keadaan sistem tak bisa dibaca (API < 24
     * atau query gagal), pakai dialog diagnostik lama. Validasi akhir
     * tetap di Simpan.
     *
     * Issue #2065: sinyal volume tak ter-mount yang sama juga
     * dikonsultasikan bila folder TERLIHAT sebagai direktori — akar
     * volume hantu (direktori kosong bekas volume yang dicabut, lolos
     * lewat fail-open #2043) dulu langsung diterima di jalur `isDir`;
     * kini ia ditolak dengan dialog tak-ter-mount yang sama dan hasil
     * pilih dibuang, kecuali keadaan sistem tak terbaca (null).
     */
    /** Toast penolakan pemilih folder yang menyebut sebabnya (issue
     *  #1971): sebab dinilai lewat
     *  [ServerSecurity.userFolderRejectionReason] atas path yang sama
     *  dengan cek admission, supaya pesan dan keputusan tak pernah
     *  berpisah. Akar volume tanpa akses penuh tetap memakai
     *  `storage_pick_subfolder` — hanya sebab itu yang memang dijawab
     *  "pilih subfolder". */
    private fun showPickerRejectionToast(path: String?, fullAccess: Boolean) {
        val resId = when (ServerSecurity.userFolderRejectionReason(path.orEmpty(), fullAccess)) {
            ServerSecurity.UserFolderRejection.ANDROID_FOLDER -> R.string.storage_pick_android
            ServerSecurity.UserFolderRejection.OUTSIDE_STORAGE -> R.string.storage_pick_outside_storage
            ServerSecurity.UserFolderRejection.UNREADABLE -> R.string.storage_pick_unreadable
            else -> R.string.storage_pick_subfolder
        }
        Toast.makeText(this, resId, Toast.LENGTH_LONG).show()
    }

    private fun onExtraFolderPicked(uri: Uri?) {
        val input = pendingExtraFolderInput
        pendingExtraFolderInput = null
        volumeChooserInFlight = false
        if (uri == null || input == null) return
        // Issue #2117: tolak hasil pilih yang mendarat sesudah satu
        // Simpan selesai — permintaan pilih ini dimulai sebelum
        // Simpan itu. Tak terjangkau lewat alur UI saat ini (Simpan
        // tak bisa ditekan selama pemilih SAF terbuka, dan Simpan
        // yang ditekan selama hop IO di bawah ditunggu join #2056
        // sehingga hasil masih mendarat sebelum snapshot) — gerbang
        // ini pengaman pendaratannya, supaya hasil pilih basi tak
        // pernah diam-diam tampil sebagai tersimpan bila suatu jalur
        // kelak membiarkan permintaan pilih merentang satu Simpan.
        if (pendingExtraFolderEpoch != settingsSaveEpoch) {
            Toast.makeText(this, R.string.storage_pick_after_save, Toast.LENGTH_LONG).show()
            return
        }
        val treeId = runCatching { DocumentsContract.getTreeDocumentId(uri) }.getOrNull()
        val path = treeId?.let { VolumePaths.treeDocumentIdToPath(it) }
        val fullAccess = hasFullStorageAccess()
        // Hibah pohon SAF diambil SESUDAH pra-saring admission
        // (issue #2434): dulu diambil sebelum penilaian apa pun,
        // sehingga folder yang ditolak (akar volume, Android/)
        // tetap meninggalkan hibah tulis persisten yang tak pernah
        // dilepas dan bisa menghidupkan jalur tulis folder manual.
        // Pengecualian: hibah yang menaungi folder Extra/teks yang
        // SUDAH tersimpan tetap diambil walau path pilihannya
        // sendiri ditolak (mis. akar volume) -- hibah itulah yang
        // membuat upload/publish ke SSD bisa jalan (issue #2424).
        val lexicalPath = path?.let { VolumePaths.normalizeLexically(it) }
        // Perbandingan searah sadar kapital FAT + alias primer
        // (issue #2686): string mentah peka kapital membuat akar
        // SSD terpilih tak menaungi folder tersimpan berejaan
        // kapital kecil, sehingga hibahnya diam-diam tak diambil.
        val coversConfigured = lexicalPath != null && (
            StoragePrefs.getExtraFolders(this) +
                listOfNotNull(StoragePrefs.getTextFolder(this))
            ).any { configured ->
                VolumePaths.grantPathCovers(lexicalPath, configured)
            }
        if (coversConfigured ||
            (lexicalPath != null &&
                ServerSecurity.isUserFolderPathAllowed(lexicalPath, fullAccess))
        ) {
            // Catat sebelum mengambil hibah (issue #2531). Gagal
            // catat tak membatalkan hibah (issue #2682, alasan
            // sama dengan MainActivity); vonisnya berjejak.
            if (!StoragePrefs.noteRecentSafGrant(this, uri.toString())) {
                App.logEvent(
                    "STORAGE recent SAF grant unrecorded; grant still taken"
                )
            }
            runCatching {
                contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or
                        Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                )
            }.onFailure {
                android.util.Log.w(
                    "Settings",
                    "takePersistableUriPermission failed for $uri: ${it.message}"
                )
            }
        }
        // Issue #1905: pra-saring leksikal — segmen ".." pada tree ID
        // bisa menipu cek tekstual isUserFolderPathAllowed (segmen
        // pertama tampak sah padahal kanoniknya keluar dari akar
        // primer yang sah dan ditolak admission).
        // Normalisasi leksikal murni string, aman di main thread;
        // penilaian kanonik penuh (canonicalPath) ada di blok IO di
        // bawah, sejalan dengan Simpan (normalizeFolderPaths).
        if (path == null || !ServerSecurity.isUserFolderPathAllowed(VolumePaths.normalizeLexically(path), fullAccess)) {
            showPickerRejectionToast(path?.let { VolumePaths.normalizeLexically(it) }, fullAccess)
            return
        }
        // Issue #2041: bekukan baris tujuan selama hop IO — tanpa ini
        // Hapus/ketik pada baris di jendela itu membuat setText di
        // bawah mendarat pada EditText yang sudah dilepas (hilang
        // diam-diam). Dibekukan sinkron di main sebelum launch, jadi
        // tak ada titik suspensi di antaranya yang bisa disela aksi
        // pengguna. Dilepas sesudah hop IO di bawah (atau oleh
        // finally Simpan bila Simpan sedang berjalan).
        setExtraFolderRowEnabled(input, false)
        val pickerJob = lifecycleScope.launch {
            // Tahap 2 issue #1850: petakan dulu volume lewat API sistem
            // (StorageManager) — direktori mount sebenarnya bisa berbeda
            // dari tebakan string "/storage/<uuid>", dan keadaan mount
            // sistem menentukan pesan yang benar. Semua I/O + binder di
            // latar; dialog/setText tetap di main.
            val resolved = withContext(Dispatchers.IO) {
                // Issue #1905: kanonik dulu, baru nilai admission —
                // sama seperti Simpan (normalizeFolderPaths). canonicalPath
                // bisa melempar untuk folder yang belum terlihat
                // java.io.File (#1849); fallback leksikal menjaga alur
                // tawaran izin tetap jalan.
                val canonical = runCatching { File(path).canonicalPath }.getOrNull()
                    ?: VolumePaths.normalizeLexically(path)
                val segment = VolumePaths.volumeSegmentOfPath(canonical)
                val lookup = segment?.let { resolvePickedVolume(it) }
                val apiPath = if (lookup?.directory != null && segment != null) {
                    VolumePaths.relativeOfPath(canonical)?.let { rel ->
                        File(lookup.directory, rel).absolutePath
                    }
                } else {
                    null
                }
                // Jalur final: direktori API bila ada, bila tidak jalur
                // hasil konversi string (perilaku lama). Admission dinilai
                // ulang pada jalur final yang sudah dikanonik — satu
                // sumber kebenaran.
                val finalPath = (apiPath ?: canonical).let { raw ->
                    runCatching { File(raw).canonicalPath }.getOrNull()
                        ?: VolumePaths.normalizeLexically(raw)
                }
                val admitted = ServerSecurity.isUserFolderPathAllowed(finalPath, fullAccess)
                val isDir = admitted &&
                    runCatching { File(finalPath).isDirectory }.getOrDefault(false)
                val mountVisible = lookup?.directory?.let { dir ->
                    runCatching { dir.isDirectory }.getOrDefault(false)
                } ?: VolumePaths.volumeRootOfPath(finalPath)?.let { root ->
                    runCatching { root.isDirectory }.getOrDefault(false)
                } ?: false
                PickedResolution(finalPath, admitted, isDir, lookup?.mounted, mountVisible)
            }
            // Issue #2041: lepas beku baris di sini — sesudah hop IO,
            // jalan ke setText tak punya titik suspensi lagi, jadi
            // baris tak bisa dihapus/diedit sebelum hasil diterapkan.
            // Bila Simpan sedang berjalan, baris sudah dibekukan juga
            // oleh Simpan — lewati pelepasan di sini, finally Simpan
            // mengaktifkan lagi semuanya. Blok IO di atas tak punya
            // jalur lempar (canonicalPath/isDirectory/resolve di
            // runCatching, helper VolumePaths murni string), dan
            // pembatalan coroutine hanya terjadi saat activity
            // dihancurkan (view-nya sudah mati), jadi pelepasan di
            // titik ini cukup tanpa finally.
            if (!savingSettings) setExtraFolderRowEnabled(input, true)
            // Penjaga seumur activity (pola #300, issue #1868): cek
            // isDirectory jalan di IO — pengguna bisa menekan Back di
            // tengah jalan, dan dialog/setText pada activity yang sedang
            // finishing melempar BadTokenException.
            if (isFinishing || isDestroyed) return@launch
            if (!resolved.admitted) {
                // Admission final menolak (issue #2434): hibah yang
                // sempat diambil sesudah pra-saring dilepas lagi
                // kecuali ia masih dibutuhkan konfigurasi/item lain
                // (issue #2513: coversConfigured hanya menilai
                // Extra + teks, bukan Galeri/folder_uri/lokasi item).
                if (!coversConfigured &&
                    !safGrantStillNeeded(
                        this@SettingsActivity, uri, App.engine.items.value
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
                showPickerRejectionToast(resolved.path, fullAccess)
                return@launch
            }
            if (!resolved.isDir) {
                // #2243: tautan putus tak pernah soal izin (pola #2210
                // di jalur Simpan: planFolderSaveFeedback) — tawar
                // "All files access" di sini sia-sia dan menyesatkan,
                // karena izin apa pun takkan memperbaiki tautan yang
                // targetnya tak ada. Jatuh ke dialog diagnostik seperti
                // folder tak-terlihat di bawah, bukan tawaran izin.
                // Dicek SEBELUM needsAllFilesAccess: isDir false untuk
                // tautan putus (isDirectory mengikuti tautan) sementara
                // admission bisa lolos karena canonicalPath tautan
                // putus mengembalikan path tautan itu sendiri.
                if (ServerSecurity.isDanglingSymlinkPath(resolved.path)) {
                    showPickedFolderDiag(treeId ?: "unknown", resolved.path)
                    return@launch
                }
                // #1849: pemilih sistem membuktikan foldernya ada (dan
                // admission lolos), jadi isDirectory yang gagal di
                // Android 11+ hampir pasti soal visibilitas: path volume
                // sekunder tak terlihat java.io.File tanpa "All files
                // access" (izin URI SAF tidak memberi akses File).
                // Jangan tuduh path tak valid — tawarkan izinnya.
                if (Permissions.needsAllFilesAccess(this@SettingsActivity)) {
                    // #2144: simpan folder pilihan + baris tujuannya
                    // dan naikkan penanda lewat onConfirm — dulu
                    // tawaran ini tanpa tindak lanjut: sesudah kembali
                    // dari halaman sistem tak ada yang menerapkan
                    // foldernya dan pengguna harus memilih ulang tanpa
                    // pemberitahuan apa pun. onCancel mengingatkan
                    // memilih ulang (batal juga lewat Back, karena
                    // setOnCancelListener memanggil onCancel yang sama).
                    offerSystemAllFilesAccess(
                        R.string.storage_pick_needs_all_files,
                        onConfirm = {
                            pickerOfferAccepted = true
                            pendingPickerFolderPath = resolved.path
                            pendingPickerFolderInput = input
                        },
                        onCancel = {
                            Toast.makeText(
                                this@SettingsActivity,
                                R.string.storage_pick_permission_declined,
                                Toast.LENGTH_LONG
                            ).show()
                        }
                    )
                } else {
                    val mounted = resolved.volumeMounted
                    if (mounted == null) {
                        // #1850 tahap 1: keadaan sistem tak diketahui
                        // (API < 24 atau query gagal) — tampilkan tree ID
                        // + path hasil konversi supaya pemilik bisa
                        // melaporkannya. treeId tak mungkin null di sini
                        // (path non-null hanya bila treeId non-null).
                        showPickedFolderDiag(treeId ?: "unknown", resolved.path)
                    } else {
                        when (VolumePaths.classifyUnseenFolder(resolved.mountVisible, mounted)) {
                            VolumePaths.UnseenFolderCause.NOT_MOUNTED -> {
                                val seg = VolumePaths.volumeSegmentOfPath(resolved.path) ?: "unknown"
                                showVolumeNotMountedDialog(seg)
                            }
                            VolumePaths.UnseenFolderCause.MOUNT_NOT_VISIBLE ->
                                showVolumeRestartDialog(treeId ?: "unknown", resolved.path)
                            VolumePaths.UnseenFolderCause.FOLDER_NOT_VISIBLE ->
                                showPickedFolderDiag(treeId ?: "unknown", resolved.path)
                        }
                    }
                }
                return@launch
            }
            // Issue #2065: konsultasikan sinyal volumeMounted JUGA di
            // jalur isDir=true — dialog tak-ter-mount di cabang !isDir
            // di atas tak pernah menjaga jalur ini. Direktori hantu
            // (akar volume yang sudah dicabut tapi tertinggal sebagai
            // direktori kosong, lolos lewat fail-open #2043 saat
            // /proc/mounts tak terbaca) dulu langsung setText +
            // tersimpan; kini volume yang diketahui tak ter-mount
            // ditolak dengan dialog yang sama dan hasil pilih dibuang.
            // volumeMounted null (keadaan tak diketahui, API < 24 atau
            // query gagal) tetap diterima — fail-open seperti #1850.
            if (!VolumePaths.shouldAcceptPickedFolder(resolved.isDir, resolved.volumeMounted)) {
                val seg = VolumePaths.volumeSegmentOfPath(resolved.path) ?: "unknown"
                showVolumeNotMountedDialog(seg)
                return@launch
            }
            // Issue #2041: baris tujuan harus masih hidup sebelum
            // hasil diterapkan — bila baris dihapus selama hop IO,
            // setText pada EditText yang sudah dilepas hilang
            // diam-diam. Beku di atas mencegahnya lewat UI, tapi cek
            // ini yang menjaminnya: bila baris sudah tak ada, gagal
            // dengan pemberitahuan supaya pengguna memilih ulang,
            // bukan kehilangan hasil tanpa jejak.
            if (!isExtraFolderRowAlive(input)) {
                Toast.makeText(this@SettingsActivity, R.string.storage_pick_row_gone, Toast.LENGTH_LONG).show()
                return@launch
            }
            // Issue #2117: tolak hasil basi tepat sebelum mendarat —
            // Simpan yang selesai sesudah permintaan pilih dimulai
            // membuat setText tampil seolah tersimpan padahal tak
            // masuk prefs. Tak terjangkau lewat alur UI saat ini:
            // Simpan yang ditekan selama hop IO ini ditunggu join
            // #2056, jadi generasi belum naik saat cek ini jalan —
            // gerbang ini pengaman pendaratannya bila wiring join itu
            // berubah.
            if (pendingExtraFolderEpoch != settingsSaveEpoch) {
                Toast.makeText(this@SettingsActivity, R.string.storage_pick_after_save, Toast.LENGTH_LONG).show()
                return@launch
            }
            input.setText(resolved.path)
            input.setSelection(resolved.path.length)
        }
        // Issue #2056: daftarkan job resolusi ini supaya Simpan bisa
        // menunggunya (lihat wireSave). Didaftarkan sinkron di main
        // sesudah launch, jadi tak ada celah Simpan menyela di
        // antaranya; job selesai dihapus dari daftar saat Simpan
        // menunggu, bukan lewat callback selesai job — thread callback
        // itu tak dijamin main, sedangkan daftar ini hanya disentuh
        // dari main.
        extraFolderPickerJobs.add(pickerJob)
    }

    // applyExtraFolders/applyGalleryFolders/applyStoragePath yang lama
    // dihapus (issue #400): ketiganya membaca view lalu LANGSUNG
    // menjalankan I/O path (canonicalPath/mkdirs) di main thread.
    // Penggantinya folderInputValues (baca mentah di main) +
    // normalizeFolderPaths (I/O di Dispatchers.IO), dirangkai di
    // saveSettings.

    /** Cegah save ganda: tap cepat sebelum tombol nonaktif tidak boleh
     *  menjalankan dua saveSettings paralel (balapan tulis prefs/server). */
    @Volatile private var savingSettings = false

    private fun wireSave() {
        binding.btnSave.setOnClickListener {
            if (savingSettings) return@setOnClickListener
            // UA kustom yang baru diketuk <450 ms lalu belum ditulis
            // debounce-nya (issue #2484): flush dulu supaya toast
            // "Settings saved" tak mendahului tulis yang belum terjadi.
            flushCustomUa?.invoke()
            // Issue #2117 (residu #2087): batalkan pemuatan volume
            // yang masih berjalan — bila dibiarkan, hop IO selesai
            // sesudah Simpan dan dialog volume muncul sesudah toast
            // tersimpan, lalu hasil pilihnya mendarat tak tersimpan.
            // Coroutine yang dibatalkan tak menjalankan pembersihan
            // jalannya sendiri, jadi slot + flag dikosongkan di sini,
            // sinkron di main, beserta toast yang sama dengan gerbang
            // #2087. Job yang sudah selesai (dialog sudah tampil)
            // tak disentuh: isActive-nya false.
            if (volumeChooserJob?.isActive == true) {
                volumeChooserJob?.cancel()
                volumeChooserJob = null
                pendingExtraFolderInput = null
                volumeChooserInFlight = false
                Toast.makeText(
                    this@SettingsActivity,
                    R.string.storage_picker_saving,
                    Toast.LENGTH_LONG
                ).show()
                // Pemilih volume batal tanpa dialog (issue
                // #3061): antrean yang menunggunya lanjut jalan.
                drainPendingDialogRetries(attachUpdateIfIdle = true)
            }
            savingSettings = true
            binding.btnSave.isEnabled = false
            binding.btnRemovePin.isEnabled = false
            // Baris folder + kolom path utama dibekukan selama Simpan
            // (issue #1972, pola yang sama dengan port/PIN #1663;
            // kolom utama ikut beku sejak issue #2015): dibekukan di
            // sini, sebelum snapshot folder dibaca di saveSettings,
            // supaya tak ada editan di jendela hop IO yang membuat
            // markInvalidFolderRow gagal cocok.
            setFolderRowsEnabled(false)
            lifecycleScope.launch {
                try {
                    // Simpan adalah satu rangkaian konsekuensi yang
                    // sudah dimulai pengguna (issue #902, kelas #823):
                    // tanpa NonCancellable, Back di tengah proses
                    // membatalkan segmen folder->PIN->port di titik
                    // suspensi berikutnya sehingga sebagian tersimpan
                    // diam-diam dan sebagian hilang tanpa sinyal.
                    // #2178: join() pemilih ikut DI DALAM perlindungan
                    // ini — dulu ia berada sebelum withContext, jadi
                    // Back tepat selama join membatalkan seluruh
                    // Simpan diam-diam (lifecycleScope dibatalkan saat
                    // destroy; editan tetap tampil di kolom,
                    // settingsSaveEpoch tak naik). Rotasi tak memicu
                    // ini — configChanges di manifest (#2209).
                    withContext(NonCancellable) {
                        // Issue #2056 (residu #2041): tunggu semua hasil
                        // pemilih folder Extra yang masih resolving
                        // SEBELUM snapshot folder dibaca di saveSettings.
                        // Tanpa ini, Simpan yang ditekan selama hop IO
                        // pemilih (canonicalPath + StorageManager, bisa
                        // ratusan ms di STB Android 6) membaca nilai lama
                        // baris tujuan, lalu setText hasil pilih mendarat
                        // sesudah snapshot — prefs berisi nilai lama
                        // sementara layar + toast berkata tersimpan.
                        // join() hanya menangguhkan coroutine Simpan, bukan
                        // memblokir main thread: hop IO pemilih jalan di
                        // Dispatchers.IO dan setText-nya tetap bisa mendarat
                        // di main selama menunggu. Pemilih baru tak bisa
                        // mulai selama Simpan (baris sudah dibekukan di atas
                        // + savingSettings menahan ketuk Simpan kedua; dan
                        // pemilih yang sudah telanjur memuat volume di IO
                        // saat Simpan ditekan sudah dibatalkan di atas
                        // (issue #2117), jadi dialognya tak muncul di
                        // tengah Simpan), jadi daftar job di sini sudah
                        // lengkap dan join tak menunggu job yang belum ada.
                        // Menunggu di sini — sebelum snapshot di
                        // saveSettings — juga menutup arah sebaliknya:
                        // hasil pilih yang kembali selama Simpan berjalan
                        // tak lagi bisa mendarat sesudah snapshot, karena
                        // hasil pilih itu pasti berasal dari job yang sudah
                        // ada sebelum Simpan ditekan. Job selesai
                        // dibersihkan dari daftar supaya daftar tak
                        // menumpuk job mati.
                        for (job in extraFolderPickerJobs.toList()) job.join()
                        extraFolderPickerJobs.removeAll { it.isCompleted }
                        // Port + PIN dibekukan saat ketuk (issue
                        // #1663, pola yang sama): saveSettings berjalan
                        // lewat hop IO dengan kolom tetap bisa diketik
                        // — membaca PIN sesudah hop berarti snapshot
                        // port dan PIN dari dua waktu berbeda.
                        saveSettings(
                            binding.inputPort.text?.toString()?.trim()?.toIntOrNull(),
                            binding.inputPin.text?.toString()?.trim().orEmpty()
                        )
                    }
                    // Issue #2117: naikkan generasi Simpan — permintaan
                    // pilih yang dimulai sebelum titik ini dan mendarat
                    // sesudahnya adalah basi dan ditolak gerbang
                    // generasi (showVolumeChooser / onExtraFolderPicked).
                    // Dinaikkan saat Simpan SELESAI dengan sukses,
                    // bukan saat ditekan dan bukan di finally: hasil
                    // pilih yang kembali selama Simpan berjalan masih
                    // ditunggu join #2056 dan mendarat sebelum snapshot,
                    // jadi ia sah dan tak boleh ditolak; Simpan yang
                    // gagal pun tak menaikkan generasi (#2178: Back
                    // selama join tak lagi membatalkannya — rotasi
                    // tak me-recreate, #2209), supaya hasil
                    // pilih yang lalu mendarat tetap diterima dan cukup
                    // disimpan ulang oleh Simpan berikutnya.
                    settingsSaveEpoch++
                } finally {
                    savingSettings = false
                    binding.btnSave.isEnabled = true
                    binding.btnRemovePin.isEnabled = true
                    // Lepas beku baris folder (issue #1972): di
                    // finally supaya tak tertinggal beku bila Simpan
                    // melempar di tengah jalan.
                    setFolderRowsEnabled(true)
                }
            }
        }
    }

    /** Isi save dipisah agar suspend (hash PIN di IO) tanpa menahan main thread. */
    private suspend fun saveSettings(requestedPort: Int?, requestedPin: String) {
            // Validasi port per-bagian (issue #547): dulu port tak
            // sah menggugurkan SELURUH Simpan di awal secara
            // diam-diam — perubahan PIN dan folder pada layar yang
            // sama hilang hanya dengan toast port. Kini bagian lain
            // tetap diterapkan; hanya penerapan port yang dilewati,
            // dan toast port tampil di akhir menggantikan toast
            // tersimpan agar jelas bagian mana yang belum tersimpan.
            val portInvalid = requestedPort == null || requestedPort !in 1024..65535
            // Folder: nilai mentah dibaca di main thread, normalisasi
            // path (canonicalPath/mkdirs) + simpan berjalan di
            // Dispatchers.IO (issue #400) — sebelumnya ketiganya sinkron
            // di main sehingga Simpan bisa jank pada storage lambat
            // dengan banyak baris folder. Toast ketidak-sahan per
            // kategori tampil kembali di main, meniru toast lama.
            // #1931: path utama bisa sudah menawar izin di bawah —
            // kembalikan penandanya supaya cabang folder tak menawar
            // kedua kalinya dalam satu Simpan (dua dialog identik).
            // #2013: bersihkan penanda dialog izin path utama dari
            // Simpan sebelumnya — tanpa ini, batal lama bisa menandai
            // baris Simpan baru yang tak terkait.
            // #2118: bendera OK dialog tawaran izin ikut direset —
            // tanpa ini, OK dari Simpan lama bisa menindaklanjuti
            // feedback Simpan baru yang tak terkait saat kembali.
            mainOfferFeedback = null
            mainOfferCancelled = false
            mainPathOfferPending = false
            permissionOfferAccepted = false
            mainPathSaveFailed = false
            val mainOffered = applyStoragePathRaw(
                findViewById<EditText>(R.id.input_storage_path).text?.toString()?.trim().orEmpty()
            )
            val extraRaws = folderInputValues(R.id.extra_folders_container)
            val galleryRaws = folderInputValues(R.id.gallery_folders_container)
            var extraInvalid = false
            var galleryInvalid = false
            var extraFailedRaw: String? = null
            var galleryFailedRaw: String? = null
            // #2210: kanonik + bendera putus baris gagal — diteruskan
            // ke planFolderSaveFeedback supaya penilaiannya kanonik.
            var extraFailedCanonical: String? = null
            var galleryFailedCanonical: String? = null
            var extraFailedIsDanglingSymlink = false
            var galleryFailedIsDanglingSymlink = false
            val fullAccess = hasFullStorageAccess()
            withContext(Dispatchers.IO) {
                val extra = normalizeFolderPaths(extraRaws, createMissing = true, fullAccess = fullAccess, rejectNewline = true)
                if (extra.paths == null) {
                    extraInvalid = true
                    extraFailedRaw = extra.failedRaw
                    extraFailedCanonical = extra.failedCanonical
                    extraFailedIsDanglingSymlink = extra.failedIsDanglingSymlink
                }
                // Penjaga nilai-sama sekelas #1100 (issue #1118):
                // apply() menserialisasi seluruh berkas prefs, jadi
                // daftar yang tak berubah tidak ditulis ulang.
                else if (extra.paths != StoragePrefs.getExtraFolders(this@SettingsActivity)) {
                    StoragePrefs.setExtraFolders(this@SettingsActivity, extra.paths)
                }
                val gallery = normalizeFolderPaths(galleryRaws, createMissing = false, fullAccess = fullAccess, rejectNewline = true)
                if (gallery.paths == null) {
                    galleryInvalid = true
                    galleryFailedRaw = gallery.failedRaw
                    galleryFailedCanonical = gallery.failedCanonical
                    galleryFailedIsDanglingSymlink = gallery.failedIsDanglingSymlink
                }
                else if (gallery.paths != StoragePrefs.getGalleryFolders(this@SettingsActivity)) {
                    StoragePrefs.setGalleryFolders(this@SettingsActivity, gallery.paths)
                }
            }
            if (extraInvalid || galleryInvalid) {
                // #1903: bersihkan dulu penanda basi dari Simpan gagal
                // sebelumnya — tanpa ini, baris yang sudah diperbaiki
                // tetap merah bila Simpan ini jatuh ke cabang penawaran
                // izin (tanpa penanda baru) atau menandai baris lain.
                clearInvalidFolderRowErrors(R.id.extra_folders_container)
                clearInvalidFolderRowErrors(R.id.gallery_folders_container)
                // #1849: kegagalan normalisasi pada volume sekunder tanpa
                // "All files access" bukan path tak valid — tawarkan halaman
                // izin sistem seperti di pemilih folder; toast generik hanya
                // untuk sebab lain (salah ketik, folder Android, dan sejenisnya).
                // #1902: nilai sebab gagal dari BARIS yang gagal
                // (extraFailedRaw/galleryFailedRaw), bukan dari sembarang
                // baris di daftar — campuran path sekunder sah + path tak
                // sah lain dulu selalu jatuh ke penawaran izin, sehingga
                // baris yang benar-benar salah tak pernah ditunjuk.
                // #1931 (residu #1902 lintas kategori): sebab gagal kini
                // dinilai PER kategori lewat planFolderSaveFeedback —
                // OR lintas kategori dulu membuat satu kegagalan sekunder
                // (mis. Galeri di volume sekunder tanpa izin) menutupi
                // baris tak-sah di kategori lain (mis. Extra di
                // /storage/emulated/0/Android/data/...): Simpan jatuh
                // ke dialog izin dan baris yang salah tak ditandai sama
                // sekali; bila dialog dibatalkan, layar tak menunjukkan
                // baris mana pun yang gagal. Kini baris tak-sah yang
                // bukan soal izin selalu ditandai di kategorinya sendiri
                // walau kategori lain menawar izin, dan tawaran izin
                // hanya sekali per Simpan (path utama sudah menawar di
                // applyStoragePathRaw → cabang ini diam, supaya dua
                // dialog identik tak bertumpuk).
                // #1970: dua celah di atas tetap ada sesudah #1931.
                // (a) Baris yang gagal KARENA izin sengaja tak ditandai
                // selama dialog ditawarkan — bila dialog dibatalkan,
                // layar tetap tak menunjukkan baris mana pun yang gagal.
                // Kini baris itu disimpan di feedback.*PermissionRow dan
                // ditandai (+ toast) lewat onCancel dialog di bawah.
                // #2014: (a) itu kini hanya berlaku untuk Extra —
                // baris Galeri yang gagal karena izin tetap ditandai
                // langsung (lihat planFolderSaveFeedback): Galeri tak
                // membuat folder yang hilang, jadi salah ketik di sana
                // takkan diperbaiki izin dan tak boleh menunggu Simpan
                // kedua untuk ditandai.
                // (b) Sekunder belum tentu soal izin: subtree Android/
                // di volume sekunder ditolak admission walau akses penuh
                // ada, jadi planFolderSaveFeedback kini menilai
                // admission-dengan-izin-penuh per baris gagal — baris
                // begitu ditandai, bukan ditawari dialog izin.
                // #2210: penilaian itu kini atas path KANONIK
                // (diteruskan dari normalizeFolderPaths), bukan leksikal
                // — symlink ke Android/ tak lagi memicu dialog izin
                // yang sia-sia; tautan putus tak pernah soal izin.
                val feedback = VolumePaths.planFolderSaveFeedback(
                    extraFailedRaw, galleryFailedRaw, Permissions.needsAllFilesAccess(this),
                    extraFailedCanonical, galleryFailedCanonical,
                    extraFailedIsDanglingSymlink, galleryFailedIsDanglingSymlink
                )
                // #1930 (residu #1907): dialog/Toast memakai token
                // window activity — Simpan berjalan NonCancellable
                // (#902), jadi Back di tengah hop IO tak membatalkannya
                // dan umpan balik ini bisa mendarat sesudah activity
                // finishing. Yang dilewati hanya umpan balik UI-nya,
                // bukan Simpannya: pref/port/PIN di bawah tetap jalan.
                // `return` di sini dilarang: ia menggugurkan sisa Simpan.
                if (!isFinishing && !isDestroyed) {
                    if (feedback.offerPermission && !mainOffered) {
                        offerSystemAllFilesAccess(
                            R.string.storage_pick_needs_all_files,
                            onConfirm = { permissionOfferAccepted = true }
                        ) {
                            // #1970: dialog dibatalkan — tandai baris
                            // yang ditahan selama tawaran izin + sebutkan
                            // barisnya, supaya Simpan yang gagal tak
                            // hilang tanpa jejak (dulu: tanpa penanda,
                            // tanpa toast — cabang else-if di bawah tak
                            // jalan karena offerPermission==true).
                            // Penjaga finishing diulang di sini: batal
                            // bisa mendarat sesudah activity finishing.
                            if (!isFinishing && !isDestroyed) {
                                feedback.extraPermissionRow?.let {
                                    markInvalidFolderRow(R.id.extra_folders_container, it)
                                }
                                feedback.galleryPermissionRow?.let {
                                    markInvalidFolderRow(R.id.gallery_folders_container, it)
                                }
                                val firstPermissionRow = feedback.extraPermissionRow
                                    ?: feedback.galleryPermissionRow
                                if (firstPermissionRow != null) {
                                    Toast.makeText(
                                        this,
                                        getString(R.string.storage_text_folder_invalid_row, firstPermissionRow),
                                        Toast.LENGTH_LONG
                                    ).show()
                                }
                            }
                        }
                    }
                    // #2013: simpan feedback untuk onCancel dialog
                    // utama — bila batal datang sesudah titik ini,
                    // onCancel itulah yang menandai baris izinnya.
                    // Bila batal sudah datang lebih dulu (saat hop IO
                    // normalisasi folder), tandai baris izinnya
                    // sekarang; tanpa ini Simpan gagal tanpa jejak
                    // persis seperti yang #1970 tutup di cabang folder.
                    // #2118: simpan juga bila dialog cabang folder yang
                    // ditawarkan — feedback inilah yang dipakai onResume
                    // untuk menindaklanjuti tombol OK (simpan ulang bila
                    // izin kini ada, tandai bila tidak); tanpa ini jalur
                    // OK cabang folder tak punya apa pun untuk diolah.
                    if (feedback.offerPermission) mainOfferFeedback = feedback
                    if (feedback.offerPermission && mainOffered && mainOfferCancelled) {
                        markCancelledPermissionRows(feedback)
                    }
                    // #1885: sebutkan baris yang gagal + tandai barisnya —
                    // satu baris basi (mis. akar volume pra-#1655) dulu
                    // menggagalkan seluruh Simpan dengan toast generik
                    // tanpa penunjuk, sehingga pengguna tak tahu baris
                    // mana yang harus dihapus. Per kategori (#1931):
                    // tiap kategori menandai baris gagalnya sendiri,
                    // jadi dua kategori yang sama-sama gagal kini
                    // sama-sama ditunjuk, bukan hanya yang pertama.
                    feedback.extraRowToMark?.let {
                        markInvalidFolderRow(R.id.extra_folders_container, it)
                    }
                    feedback.galleryRowToMark?.let {
                        markInvalidFolderRow(R.id.gallery_folders_container, it)
                    }
                    val firstMarked = feedback.extraRowToMark ?: feedback.galleryRowToMark
                    if (firstMarked != null) {
                        Toast.makeText(
                            this,
                            getString(R.string.storage_text_folder_invalid_row, firstMarked),
                            Toast.LENGTH_LONG
                        ).show()
                    } else if (!feedback.offerPermission && !mainOffered) {
                        Toast.makeText(this, R.string.storage_text_folder_invalid, Toast.LENGTH_LONG).show()
                    }
                }
            } else {
                // #1903: Simpan berhasil — baris yang dulu ditandai kini
                // sah, hapus penanda error-nya supaya tak menempel satu
                // sesi (penanda #1885 tak pernah dibersihkan).
                clearInvalidFolderRowErrors(R.id.extra_folders_container)
                clearInvalidFolderRowErrors(R.id.gallery_folders_container)
            }
            App.httpServer.invalidateFsRootsCache()
            App.httpServer.invalidateStatusCache()
            // PIN yang dipakai adalah bekukan saat ketuk (issue #1663),
            // bukan bacaan kolom sesudah hop IO di atas: kolom tetap
            // bisa diketik selama normalisasi folder berjalan, dan
            // ketikan di jendela itu bukan nilai saat ketuk Simpan.
            val newPin = requestedPin
            // Panjang minimum PIN (issue #903, dinaikkan 4 -> 6 pada
            // #1678, keputusan pemilik 4 Des 2026): PIN 1-5 karakter
            // memberi perlindungan praktis nol untuk server berakses
            // berkas (lockout login 5x/30 dtk tak menolong pada ruang
            // tebak sekecil itu — dan PBKDF2 tak menyelamatkan PIN
            // pendek dari brute-force offline bila prefs bocor).
            // Terlalu pendek = bagian PIN dilewati seperti port tak sah
            // (#547), bagian lain tetap tersimpan dan toast akhir
            // menyebut bagian yang belum tersimpan.
            val pinTooShort = newPin.isNotEmpty() && newPin.length < MIN_SERVER_PIN_LENGTH
            // PBKDF2 150k iterasi berat di HP lama: hash/verify di IO agar save tak jank.
            // (Tombol nonaktif + re-enable dijamin wireSave via try/finally.)
            // Field kosong = PERTAHANKAN PIN lama (issue #383): field ini
            // selalu kosong saat layar dibuka, jadi meneruskan kekosongan
            // ke setServerPin menghapus PIN pada setiap Simpan yang tak
            // terkait. Penghapusan hanya lewat tombol Remove PIN eksplisit.
            val pinEvent = if (newPin.isEmpty() || pinTooShort) {
                null
            } else {
                withContext(Dispatchers.IO) {
                    val oldPinHash = StoragePrefs.storedPinHash(this@SettingsActivity)
                    // Cek MURNI verifyStoredPin, BUKAN pinMatches (issue
                    // #414): pinMatches dulu memigrasi hash warisan
                    // walau PIN-nya sama, sehingga menyimpan ulang PIN
                    // yang sama diam-diam menendang semua sesi remote —
                    // melawan janji #375 yang setServerPin sendiri jaga
                    // dengan cek murni. (Sejak #1678 verifyStoredPin
                    // hanya menerima format modern, jadi "tak berubah"
                    // di sini sekaligus berarti "sudah modern".)
                    val pinUnchanged =
                        oldPinHash != null && StoragePrefs.verifyStoredPin(oldPinHash, newPin)
                    // setServerPin menjalankan verify yang sama lagi di
                    // cek tak-berubahnya (issue #1118): PBKDF2 dibayar
                    // dua kali per Simpan. Bila PIN terbukti tak berubah
                    // di sini, isi setServerPin tinggal no-op sehingga
                    // panggilan bisa dilewati; jalur berubah tetap lewat
                    // setServerPin penuh (termasuk pemilik PIN warisan
                    // yang mengetik ulang PIN lamanya — itulah cara
                    // migrasi paksa #1678 bekerja: Simpan menulis hash
                    // modern + merotasi secret).
                    val event = if (pinUnchanged) null else {
                        // Gagal tulis (issue #2017): PIN tak tersimpan —
                        // jangan catat "PIN SET" dan jangan cabut tautan
                        // share (tak ada yang berubah); kembalikan
                        // penanda gagal supaya toast akhir memberitahu
                        // pengguna, bukan "tersimpan".
                        val saved = StoragePrefs.setServerPin(this@SettingsActivity, newPin)
                        if (saved) {
                            // Cabut tautan share + token ZIP (issue #1934):
                            // PIN berubah (termasuk migrasi paksa hash warisan
                            // #1678) — tautan cetakan PIN lama tak boleh hidup.
                            App.revokeAllShareTokens()
                            "PIN SET"
                        } else {
                            "PIN SET FAILED"
                        }
                    }
                    event
                }
            }
            if (pinEvent != null) App.logEvent(pinEvent)
            // Gagal tulis PIN (issue #2017): ketikan dipertahankan di
            // kolom seperti PIN terlalu pendek (#903) — bisa dicoba lagi
            // tanpa mengetik ulang — dan toast akhir memakai pesan gagal.
            val pinSaveFailed = pinEvent == "PIN SET FAILED"
            // PIN tidak boleh tertinggal terlihat di field setelah disimpan.
            // PIN yang ditolak (terlalu pendek) justru dipertahankan di
            // field agar pengguna bisa memperpanjangnya (#903).
            // Bila kolom berubah selama Simpan berjalan (issue #1663),
            // ketikan baru itu BUKAN yang tersimpan — jangan hapus,
            // supaya bisa disimpan pada Simpan berikutnya.
            if (!pinTooShort && !pinSaveFailed &&
                binding.inputPin.text?.toString()?.trim().orEmpty() == newPin
            ) {
                binding.inputPin.setText("")
            }
            if (StoragePrefs.isPinEnforced(this) &&
                StoragePrefs.getServerPin(this).isNullOrEmpty()
            ) {
                StoragePrefs.setServerBackgroundEnabled(this, false)
                StoragePrefs.setServerAutoStartEnabled(this, false)
                // Inline, bukan coroutine lepas (issue #801): launch
                // fire-and-forget bisa batal sebelum jalan bila activity
                // dihancurkan tepat sesudah Simpan — server tetap hidup
                // padahal PIN diwajibkan tanpa PIN dan pref sudah
                // terlanjur dimatikan. Pola handler hapus PIN di berkas
                // ini: tunggu stop di dalam saveSettings sendiri.
                // renderServer() dipanggil pemanggil sesudah blok ini.
                // NonCancellable (issue #823): pref sudah terlanjur
                // ditulis false di atas — pembatalan lifecycleScope
                // yang mendarat persis di titik suspensi withContext
                // tak boleh lagi membatalkan stop-nya, atau server
                // tetap hidup tak konsisten dengan pref.
                stopServerForPinOrWarn()
                stopServiceIfIdle()
            }
            val newPort = requestedPort
            var restartFailed = false
            if (!portInvalid && newPort != null) {
                val oldPort = StoragePrefs.serverPort(this)
                if (newPort != oldPort) {
                    // Tulis hanya bila berubah (issue #1118): Simpan
                    // tanpa mengubah port tidak menulis ulang prefs.
                    StoragePrefs.setServerPort(this, newPort)
                    App.logEvent("PORT CHANGED: $oldPort -> $newPort")
                    // Inline seperti cabang PIN di atas (issue #801):
                    // restart tak boleh hilang karena coroutine lepas
                    // keburu batal — pref port sudah berubah.
                    // NonCancellable untuk alasan yang sama (#823).
                    restartFailed = !withContext(NonCancellable + Dispatchers.IO) {
                        App.restartHttpServer(applicationContext)
                    }
                }
            }
            // Formulir kembali bersih sesudah Simpan (issue #1552):
            // nilai yang baru disimpan adalah nilai kolom saat ini.
            // Port tak sah dikecualikan — teksnya dipertahankan di
            // kolom agar bisa diperbaiki (pola PIN #903), jadi bendera
            // kotor tetap menyala dan onResume tak menimpanya.
            // Ketikan port selama Simpan berjalan bukan yang
            // tersimpan (issue #2308, pola PIN #1663): bendera kotor
            // hanya padam bila teks kolom masih sama snapshot.
            if (shouldClearPortDirty(
                    portInvalid,
                    binding.inputPort.text?.toString().orEmpty(),
                    requestedPort
                )
            ) formEdited = false
            renderServer()
            // #1930 (residu #1907): toast akhir sesudah hop IO (hash
            // PIN, stop/restart server) — lewati bila activity sudah
            // finishing; pref/port/PIN sudah tersimpan di atas.
            // #2031: folder yang gagal tersimpan (Extra/Galeri/path
            // utama) dulu tetap ditutup toast "Settings saved" —
            // pengguna mengira semua tersimpan, padahal foldernya
            // tidak tersimpan sama sekali. Kini kegagalan folder
            // menggantikan toast sukses di rantai akhir, seperti
            // port (#547) dan PIN (#2017): baris tak-sah sudah
            // ditandai + disebut toast-nya sendiri di blok folder,
            // dan tawaran izin sudah tampil lewat dialog — toast
            // akhir tinggal menegaskan foldernya belum tersimpan,
            // tanpa menutupi kegagalan itu.
            val foldersNotSaved = extraInvalid || galleryInvalid || mainPathSaveFailed
            if (!isFinishing && !isDestroyed) {
                if (portInvalid) {
                    Toast.makeText(this, R.string.settings_port_invalid, Toast.LENGTH_LONG).show()
                } else if (pinTooShort) {
                    Toast.makeText(this, R.string.settings_pin_too_short, Toast.LENGTH_LONG).show()
                } else if (pinSaveFailed) {
                    Toast.makeText(this, R.string.settings_pin_save_failed, Toast.LENGTH_LONG).show()
                } else if (restartFailed) {
                    // Restart gagal sesudah ganti port (issue #2309):
                    // jangan laporkan "Settings saved" seolah server
                    // pindah port padahal ia mati.
                    Toast.makeText(
                        this,
                        getString(
                            R.string.remote_start_failed,
                            App.httpServer.lastError ?: "start failed"
                        ),
                        Toast.LENGTH_LONG
                    ).show()
                } else if (foldersNotSaved) {
                    Toast.makeText(this, R.string.settings_folders_not_saved, Toast.LENGTH_LONG).show()
                } else {
                    Toast.makeText(this, R.string.settings_saved, Toast.LENGTH_SHORT).show()
                }
            }
    }

    private fun checkForUpdate() {
        // Gerbang se-aplikasi (issue #2992, menggantikan penjaga
        // per-instance #524): cek dari Settings dan About tak
        // boleh berjalan paralel lintas layar.
        if (!com.tasirin.httpdownloadmanager.util.UpdateFlow
                .tryBeginUpdateCheck()
        ) {
            // Cek layar lain sedang jalan (issue #3062):
            // toast saja, jangan menulis "checking" ke baris
            // status tanpa callback penyelesaian layar ini —
            // vonis cek itu diterbitkan ke baris status lewat
            // registerUpdateStatusListener saat selesai.
            Toast.makeText(
                this, R.string.update_checking, Toast.LENGTH_SHORT
            ).show()
            return
        }
        binding.btnCheckUpdate.isEnabled = false
        binding.updateStatus.text = getString(R.string.update_checking)
        lifecycleScope.launch {
            try {
                // Klasifikasi bersama Updater (issue #1476); layar ini
                // menampilkannya sebagai teks status + dialog.
                val outcome = withContext(Dispatchers.IO) {
                    Updater.checkLatestOutcome(this@SettingsActivity)
                }
                when (outcome) {
                    Updater.CheckOutcome.Failed -> {
                        binding.updateStatus.text = getString(R.string.update_failed)
                        return@launch
                    }
                    Updater.CheckOutcome.Latest -> {
                        // Sudah terbaru (termasuk sesudah instalasi
                        // sukses): sisa APK update di cache dibuang
                        // (issue #2631).
                        com.tasirin.httpdownloadmanager.util.UpdateFlow
                            .clearCachedUpdate(this@SettingsActivity)
                        binding.updateStatus.text = getString(R.string.update_latest)
                        // Sudah terbaru: jangan unduh ulang APK yang sama (buang kuota).
                        return@launch
                    }
                    is Updater.CheckOutcome.Available -> {
                        val info = outcome.info
                        binding.updateStatus.text = getString(
                            R.string.update_available, info.versionName, info.versionCode
                        )
                        // Penjaga seumur activity (pola refreshLanIpsAsync, #300):
                        // cek update menunggu jaringan — pengguna bisa menekan Back
                        // di tengah jalan, dan dialog pada activity yang sedang
                        // finishing melempar BadTokenException.
                        if (isFinishing || isDestroyed) return@launch
                        // Langsung unduh versi terbaru (keputusan
                        // owner 2026-12-25 gaya SmartTube): progres
                        // + batal + verifikasi + tawaran pasang di
                        // UpdateFlow bersama.
                        com.tasirin.httpdownloadmanager.util.UpdateFlow
                            .downloadAndOfferInstall(
                                this@SettingsActivity, info
                            ) { status ->
                                binding.updateStatus.text = status
                            }
                    }
                }
            } finally {
                com.tasirin.httpdownloadmanager.util.UpdateFlow
                    .endUpdateCheck()
                binding.btnCheckUpdate.isEnabled = true
            }
        }
    }


    /** Isi kolom port dari prefs dengan penjaga penanda kotor
     *  (issue #1552): satu-satunya jalur pengisian programatik kolom
     *  ini, dipakai wiring awal dan penyegaran onResume. */
    private fun refreshPortInput() {
        updatingPortInput = true
        binding.inputPort.setText(StoragePrefs.serverPort(this).toString())
        updatingPortInput = false
    }

    /** Segarkan kolom formulir dari prefs saat kembali ke layar
     *  (issue #1552): prefs bisa berubah dari remote web selama
     *  Settings tertutup; tanpa penyegaran, tampilan basi — dan
     *  saveSettings membaca port dari kolom, jadi port basi akan
     *  ditulis balik + server di-restart. Kolom port hanya
     *  disegarkan saat bersih: ketikan pengguna tak pernah
     *  ditimpa — tetapi bendera kotor port tak lagi membekukan
     *  penyegaran kolom lain (issue #2832); tiap kolom punya
     *  penjaganya sendiri (port formEdited, path
     *  storagePathEdited, UA fokus/kotor).
     *  Spinner kecepatan dan User-Agent ikut disegarkan sejak
     *  issue #1840: pengecualian lama berdalih keduanya menyimpan
     *  seketika berdasar pref segar, tetapi TAMPILANnya tetap basi
     *  sesudah perubahan dari remote — dan kolom UA kustom yang
     *  basi bisa ditulis balik oleh watcher debounce begitu
     *  pengguna mengetik, menimpa perubahan remote. Kecepatan
     *  disegarkan lewat refreshSpinnerSelection (pola #1748, opsi
     *  Custom dinamis tertangani); UA lewat refreshUserAgentFromPrefs
     *  dengan penjaga fokus agar ketikan tak ditimpa. */
    private fun refreshFormFromPrefs() {
        if (!formEdited) refreshPortInput()
        if (!storagePathEdited) refreshActiveStorageUi()
        // Spinner berdaftar tetap: setSelection dari prefs memakai
        // rumus yang sama seperti wiring; callback listener yang
        // terpicu berhenti di penjaga nilai-sama (#1100) karena
        // nilainya memang sama dengan pref, jadi tak ada tulis ulang.
        val concurrentOptions = resources.getStringArray(R.array.concurrent_options)
        binding.spinnerConcurrent.setSelection(
            (StoragePrefs.maxConcurrent(this) - 1).coerceIn(0, concurrentOptions.size - 1)
        )
        val retryOptions = resources.getStringArray(R.array.retry_options)
        binding.spinnerRetry.setSelection(
            StoragePrefs.maxRetries(this).coerceIn(0, retryOptions.size - 1)
        )
        refreshSpinnerSelection(
            binding.spinnerSegments, intArrayOf(1, 2, 4, 6, 8), StoragePrefs.segmentCount(this)
        ) { getString(R.string.settings_custom_plain, it) }
        refreshSpinnerSelection(
            binding.spinnerConnectTimeout, intArrayOf(5, 10, 15, 30, 60),
            StoragePrefs.getConnectTimeoutSec(this)
        ) { getString(R.string.settings_custom_seconds, it) }
        refreshSpinnerSelection(
            binding.spinnerReadTimeout, intArrayOf(10, 15, 30, 60, 120),
            StoragePrefs.getReadTimeoutSec(this)
        ) { getString(R.string.settings_custom_seconds, it) }
        refreshSpinnerSelection(
            binding.spinnerSpeed, SpeedOptions.SPEED_KBPS, StoragePrefs.speedLimitKbps(this)
        ) { getString(R.string.settings_speed_custom, it) }
        refreshUserAgentFromPrefs()
    }

    /** Segarkan spinner + kolom User-Agent dari prefs (issue
     *  #1840): pemetaan sama seperti wiring awal — UA tersimpan
     *  yang tak cocok preset mana pun berarti Custom (pola #506).
     *  Seleksi yang dipicu di sini berhenti di penjaga nilai-sama
     *  listener untuk preset. Seluruh blok dilewati bila kolom
     *  kustom sedang difokuskan: fokus berarti pengguna sedang
     *  mengetik, dan menimpa teks/spinner di tengah ketikan akan
     *  membuang ketikannya. Bendera kotor #2242 menjaga hal yang
     *  sama bila fokus TAK pulih sesudah proses mati: ketikan yang
     *  dipulihkan dari bundle (belum di prefs karena debounce 450 ms
     *  belum sempat jalan) tak boleh ditimpa nilai prefs lama.
     *  Kolom hanya ditulis bila isinya memang berbeda dari pref;
     *  setText yang lolos pun aman dari tulis-balik basi karena
     *  watcher debounce berhenti di penjaga nilai-sama #1117 (teks
     *  baru == pref). */
    private fun refreshUserAgentFromPrefs() {
        val spinner = spinnerUserAgent ?: return
        val input = customUaInput ?: return
        if (uaPresetValues.isEmpty() || input.hasFocus() || customUaEdited) return
        val savedUA = StoragePrefs.getUserAgent(this)
        val idx = uaPresetValues.indexOf(savedUA)
            .let { if (it >= 0) it else uaPresetValues.size - 1 }
        // Seluruh penyegaran di bawah penanda programatik
        // (issue #2822), dan teks kolom diperbarui SEBELUM
        // seleksi berubah: urutan callback spinner terhadap
        // setText tak lagi menentukan apakah flush menulis
        // teks lama menimpa UA baru dari remote.
        updatingUaSelection = true
        try {
            if (input.text?.toString().orEmpty() != savedUA) {
                input.setText(savedUA)
            }
            uaProgrammaticPosition = idx
            spinner.setSelection(idx)
            input.visibility =
                if (idx == uaPresetValues.size - 1) View.VISIBLE else View.GONE
        } finally {
            updatingUaSelection = false
        }
    }

    /** Pilih posisi nilai pada spinner berdaftar nilai + opsi Custom
     *  ekor (pola #904): nilai terdaftar -> indeksnya; tak terdaftar ->
     *  opsi Custom ekor. Opsi Custom hanya ditambahkan wiring bila
     *  nilai SAAT ITU di luar daftar, jadi nilai kustom BARU dari
     *  remote (issue #1748) bisa tiba saat adapter belum punya opsi
     *  Custom — tambahkan saat itu juga dengan label yang sama seperti
     *  wiring, dan segarkan label ekor yang basi bila nilai kustomnya
     *  sudah berganti lagi. Tanpa ini penyegaran melewatkan spinner
     *  ini diam-diam dan layar menampilkan nilai lama. Seleksi yang
     *  dipicu di sini berhenti di penjaga nilai-sama listener (#1100)
     *  karena nilainya memang sama dengan pref. */
    private fun refreshSpinnerSelection(
        spinner: Spinner,
        values: IntArray,
        current: Int,
        customLabel: (Int) -> String
    ) {
        val idx = values.indexOf(current)
        if (idx >= 0) {
            spinner.setSelection(idx)
            return
        }
        @Suppress("UNCHECKED_CAST")
        val adapter = spinner.adapter as? ArrayAdapter<String> ?: return
        val label = customLabel(current)
        if (adapter.count > values.size) {
            val last = adapter.count - 1
            if (adapter.getItem(last) != label) {
                adapter.remove(adapter.getItem(last))
                adapter.insert(label, last)
            }
            spinner.setSelection(last)
        } else {
            adapter.add(label)
            spinner.setSelection(adapter.count - 1)
        }
    }

    private fun refreshActiveStorageUi() {
        val input = activeStorageInput
        storagePathEdited = false
        if (input != null) {
            updatingStorageInput = true
            input.setText(StoragePrefs.getTextFolder(this) ?: defaultDownloadsPath())
            input.setSelection(input.text.length)
            // #2141: kolom ditulis ulang dari nilai tersimpan — penanda
            // error tawaran izin (#2141) yang menempel dari Simpan
            // gagal sebelumnya ikut dibersihkan, seperti penanda baris
            // Extra/Galeri yang dibersihkan clearInvalidFolderRowErrors.
            input.error = null
            updatingStorageInput = false
        }
    }

    /** Terapkan path penyimpanan teks dari nilai mentah yang sudah
     *  dibaca di main thread: normalisasi + simpan berjalan di
     *  Dispatchers.IO (issue #400); Toast dan refresh UI kembali di
     *  main. Semantik sama seperti applyStoragePath lama: hanya bila
     *  pengguna mengedit dan path tak kosong; path kanonikal yang
     *  disimpan agar `..`/trailing slash tak lolos mentah.
     *  Mengembalikan true bila dialog tawaran izin sistem ditampilkan
     *  (issue #1931) — pemanggil (Simpan) memakai penanda ini supaya
     *  cabang folder tak menawar kedua kalinya dalam satu Simpan.
     *  #2175: nilai tersimpan yang TAK diedit sesi ini pun di-probe
     *  tulis (cabang di bawah) — tanpa itu path utama tak-bisa-tulis
     *  dari versi sebelum #2125 lolos Simpan tanpa pernah di-probe. */
    private suspend fun applyStoragePathRaw(raw: String): Boolean {
        if (!storagePathEdited) {
            // #2175: path utama tak diedit sesi ini — kolom menampilkan
            // nilai tersimpan, jadi nilai itu tetap harus di-probe
            // tulis saat Simpan (dulu: langsung `return false` di
            // sini, sebelum probe di bawah tercapai). Hanya probe +
            // penolakan: nilai tak pernah ditulis ulang dari cabang
            // ini, dan dialog tawaran izin tak ditawarkan untuk nilai
            // yang tak diedit — pengguna hanya mengubah port/PIN tak
            // boleh dilempar ke halaman izin sistem.
            if (raw.isEmpty()) return false
            val storedResult = withContext(Dispatchers.IO) {
                normalizeFolderPaths(
                    listOf(raw),
                    createMissing = true,
                    fullAccess = hasFullStorageAccess(),
                    probeWritable = true
                )
            }
            if (storedResult.notWritableRaw != null) {
                mainPathSaveFailed = true
                refreshActiveStorageUi()
                if (!isFinishing && !isDestroyed) {
                    Toast.makeText(
                        this,
                        getString(R.string.storage_text_folder_not_writable, storedResult.notWritableRaw),
                        Toast.LENGTH_LONG
                    ).show()
                }
            } else if (storedResult.paths == null) {
                // Nilai tersimpan yang kini gagal admission/pembuatan
                // (mis. aturan #1655 sesudah path itu tersimpan):
                // gagal-tertutup seperti path tak-sah yang diedit,
                // tanpa dialog izin (alasan di atas).
                mainPathSaveFailed = true
                refreshActiveStorageUi()
                if (!isFinishing && !isDestroyed) {
                    Toast.makeText(this, R.string.storage_text_folder_invalid, Toast.LENGTH_LONG).show()
                }
            }
            return false
        }
        if (raw.isEmpty()) {
            // #2066: kolom path utama dikosongkan lalu Simpan — dulu
            // cabang ini diam-diam no-op: prefs tetap memegang path
            // lama, toast akhir tetap "Settings saved", dan
            // storagePathEdited macet true sehingga onResume tak
            // pernah lagi menyegarkan kolom dari prefs. Kini
            // kegagalan ini dilaporkan seperti path tak-sah (#2031):
            // naikkan mainPathSaveFailed supaya toast akhir jadi
            // "folders not saved", kembalikan kolom ke nilai
            // tersimpan lewat refreshActiveStorageUi (sekaligus
            // mereset storagePathEdited), dan beri tahu pengguna
            // bahwa path kosong tak disimpan.
            mainPathSaveFailed = true
            refreshActiveStorageUi()
            if (!isFinishing && !isDestroyed) {
                Toast.makeText(this, R.string.storage_text_folder_empty_not_saved, Toast.LENGTH_LONG).show()
            }
            return false
        }
        val fullAccess = hasFullStorageAccess()
        val folderResult = withContext(Dispatchers.IO) {
            normalizeFolderPaths(listOf(raw), createMissing = true, fullAccess = fullAccess, probeWritable = true)
        }
        val normalized = folderResult.paths?.firstOrNull()
        if (folderResult.notWritableRaw != null) {
            // #2125: folder lolos bentuk/kebijakan tetapi gagal probe
            // tulis — di API 23 inilah kasus volume sekunder: folder
            // sudah ada, admission lolos (saklar full-access ON),
            // tetapi path mentah tak bisa menulis ke sana. Simpan
            // DITOLAK (bukan disimpan lalu jatuh diam-diam ke folder
            // publik lewat fallback): toast menyebut foldernya +
            // akibatnya, supaya pemilik tak lagi mengira setting itu
            // berpengaruh. Tawaran izin TIDAK ditampilkan di sini:
            // kegagalan ini terjadi sesudah admission lolos, jadi
            // izin yang kurang bukan penyebabnya — di API 30+ pun
            // akses penuh sudah ada saat probe gagal (tanpanya
            // admission sudah menolak lebih dulu), dan menawar lagi
            // hanya memutar dialog yang sama.
            mainPathSaveFailed = true
            // Path ketikan dipertahankan di kolom (issue #2997),
            // sejajar cabang path tak-sah: refreshActiveStorageUi
            // menulis ulang kolom dari prefs + mereset
            // storagePathEdited, sehingga sesudah izin/folder
            // diperbaiki Simpan berikutnya menyimpan path lama
            // dan pengguna harus mengetik ulang path panjang.
            // storagePathEdited tetap true menjaga teks ini dari
            // penyegaran onResume + bundle keadaan.
            activeStorageInput?.error = getString(
                R.string.storage_text_folder_not_writable,
                folderResult.notWritableRaw
            )
            if (!isFinishing && !isDestroyed) {
                Toast.makeText(
                    this,
                    getString(R.string.storage_text_folder_not_writable, folderResult.notWritableRaw),
                    Toast.LENGTH_LONG
                ).show()
            }
            return false
        }
        if (normalized == null) {
            // #2031: path utama gagal tersimpan — naikkan penanda
            // supaya toast akhir tak mengklaim "Settings saved"
            // (berlaku untuk kedua cabang di bawah: ditawari izin
            // maupun toast tak-sah generik).
            mainPathSaveFailed = true
            // #1849: sama seperti Simpan — path utama di volume sekunder
            // yang gagal tanpa "All files access" ditawari izinnya dulu.
            // #1930 (residu #1907): dialog/Toast sesudah hop IO —
            // lewati bila activity sudah finishing; di cabang gagal
            // ini tak ada yang perlu disimpan.
            // #2142: tawaran izin hanya bila path lolos admission
            // dengan akses penuh (cek murni yang sama dengan
            // planFolderSaveFeedback): subtree Android/ di volume
            // sekunder ditolak apa pun izinnya, jadi dialog untuknya
            // hanya memutar pengguna ke halaman sistem tanpa hasil.
            // #2210: penilaian itu kini atas path KANONIK dari hop IO
            // di atas (folderResult.failedCanonical), bukan leksikal —
            // symlink ke Android/ tak lagi memicu dialog izin yang
            // sia-sia; kanonik null jatuh ke leksikal (#1849), dan
            // tautan putus tak pernah ditawari izin.
            if (isSecondaryVolumePath(raw) && !isFinishing && !isDestroyed && Permissions.needsAllFilesAccess(this) &&
                !folderResult.failedIsDanglingSymlink &&
                ServerSecurity.isUserFolderPathAllowed(
                    folderResult.failedCanonical ?: VolumePaths.normalizeLexically(raw.trim()),
                    fullAccess = true
                )
            ) {
                // #2141: catat tawaran ini — bila hanya path utama yang
                // gagal, feedback cabang folder tak pernah dihitung dan
                // inilah satu-satunya jejak untuk onResume.
                mainPathOfferPending = true
                offerSystemAllFilesAccess(
                    R.string.storage_pick_needs_all_files,
                    onConfirm = { permissionOfferAccepted = true }
                ) {
                    // #2013: dialog izin path utama dibatalkan — baris
                    // Extra/Galeri yang gagal karena izin harus ditandai
                    // + disebut, seperti onCancel dialog cabang folder
                    // (#1970). Feedback belum ada saat dialog ini
                    // ditawarkan (baris folder baru dinilai sesudahnya),
                    // jadi tandai lewat mainOfferFeedback bila sudah
                    // dihitung; bila batal datang lebih dulu, bendera
                    // ini membuat saveSettings menandainya sesudah
                    // feedback dihitung.
                    // #2176: kolom utama sendiri ditandai LANGSUNG di
                    // sini — feedback di atas hanya berisi baris
                    // Extra/Galeri (galleryPermissionRow selalu null),
                    // jadi bila keduanya sah, batal dulu tak
                    // meninggalkan jejak apa pun di kolom utama.
                    mainOfferCancelled = true
                    markMainPathPermissionDenied()
                    mainOfferFeedback?.let { markCancelledPermissionRows(it) }
                }
                return true
            } else if (!isFinishing && !isDestroyed) {
                Toast.makeText(this, R.string.storage_text_folder_invalid, Toast.LENGTH_LONG).show()
            }
            return false
        }
        // Satu transaksi atomik (issue #905): jangan menulis path
        // teks dan pembersihan folder_uri dalam dua edit terpisah.
        StoragePrefs.setTextFolderAndClearFolderUri(this, normalized)
        refreshActiveStorageUi()
        // #1930 (residu #1907): toast sukses sesudah hop IO — path
        // tetap tersimpan di atas; hanya toast-nya yang dilewati bila
        // activity sudah finishing.
        if (!isFinishing && !isDestroyed) {
            Toast.makeText(
                this,
                getString(R.string.storage_text_folder_saved, normalized),
                Toast.LENGTH_SHORT
            ).show()
        }
        return false
    }

    private fun requestPermissionsIfNeeded() {
        val needed = Permissions.missingRuntime(this)
        if (needed.isNotEmpty()) permissionLauncher.launch(needed)
    }

    private fun defaultDownloadsPath(): String {
        if (Build.VERSION.SDK_INT >= 29) return "/storage/emulated/0/Download"
        return runCatching {
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                .absolutePath
        }.getOrDefault("/storage/emulated/0/Download")
    }

    @SuppressLint("BatteryLife") // Penjelasan izin baterai jelas bagi pengguna TV box/HP.
    private fun requestBatteryExemption() {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        if (pm.isIgnoringBatteryOptimizations(packageName)) return
        runCatching {
            startActivity(
                Intent(
                    Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    "package:$packageName".toUri()
                )
            )
        }.onFailure {
            Toast.makeText(this, R.string.battery_request_failed, Toast.LENGTH_LONG).show()
        }
    }

    /** Hentikan DownloadService bila tidak ada download aktif (server juga mati). */
    private fun stopServiceIfIdle() {
        // Muatan awal belum selesai = items bisa kosong-palsu (dugaan
        // #1263): service sendiri menahan diri dengan gerbang yang sama
        // (keepAlive DownloadService), jadi di jendela itu anggap sibuk.
        if (!App.engine.isInitialLoadComplete()) return
        val anyActive = App.engine.items.value.any {
            it.state == DownloadState.DOWNLOADING || it.state == DownloadState.PENDING
        }
        if (!anyActive) {
            runCatching { stopService(Intent(this, DownloadService::class.java)) }
        }
    }

    companion object {
        private const val STATE_EXTRA_FOLDERS = "state_extra_folders"
        private const val STATE_GALLERY_FOLDERS = "state_gallery_folders"
        private const val STATE_EXTRA_FOLDER_COUNT = "state_extra_folder_count"
        private const val STATE_GALLERY_FOLDER_COUNT = "state_gallery_folder_count"
        private const val STATE_PENDING_EXTRA_FOLDER_INDEX = "state_pending_extra_folder_index"
        private const val STATE_PENDING_EXTRA_FOLDER_EMPTY = "state_pending_extra_folder_empty"
        private const val STATE_STORAGE_PATH_EDITED = "state_storage_path_edited"
        private const val STATE_FORM_EDITED = "state_form_edited"
        private const val STATE_STORAGE_PATH_TEXT = "state_storage_path_text"
        private const val STATE_PORT_TEXT = "state_port_text"
        private const val STATE_CUSTOM_UA_EDITED = "state_custom_ua_edited"
        private const val STATE_CUSTOM_UA_TEXT = "state_custom_ua_text"
        // Panjang minimum PIN: satu sumber kebenaran di StoragePrefs
        // (issue #2046) — nilai yang sama dipakai setServerPin.
        private const val MIN_SERVER_PIN_LENGTH = StoragePrefs.MIN_SERVER_PIN_LENGTH
        private val PART_PATTERN = Regex("\\.part(\\.\\d+)?$")
    }
}

/**
 * Peringkat baris penunggu pemilih folder di antara nilai tersimpan
 * (issue #1932): nilai kosong tidak masuk STATE_EXTRA_FOLDERS, jadi
 * posisinya bukan indeks mentah di kontainer melainkan jumlah baris
 * tak-kosong sebelum baris penunggu — peringkat inilah yang sama
 * dengan indeks baris itu di daftar tersimpan, atau posisi sisipnya
 * bila barisnya sendiri kosong. -1 bila tak ada baris penunggu.
 */
internal fun pendingExtraFolderRank(values: List<String>, pendingIndex: Int): Int {
    if (pendingIndex < 0 || pendingIndex >= values.size) return -1
    var rank = 0
    for (i in 0 until pendingIndex) if (values[i].isNotEmpty()) rank++
    return rank
}

/**
 * Jumlah baris kosong yang harus dibuat ulang saat pemulihan keadaan
 * (issue #2179): jumlah tersimpan dikurangi baris yang sudah ada
 * (nilai tak-kosong yang dipulihkan + baris penunggu kosong #1932
 * bila ada). Tak pernah negatif: hitungan tersimpan yang lebih kecil
 * dari baris yang sudah ada (bundle lama / hitungan basi) berarti
 * tak ada yang perlu ditambah, bukan baris dihapus.
 */
internal fun emptyRowsToRestore(savedCount: Int, currentRows: Int): Int =
    // Berplafon baris folder (issue #2829): hitungan bundle
    // raksasa tak membuat repeat pemulihan berputar tanpa
    // batas walau tiap tambah ditolak plafon baris.
    minOf(
        (savedCount - currentRows).coerceAtLeast(0),
        (StoragePrefs.MAX_FOLDER_ROWS - currentRows).coerceAtLeast(0)
    )

/** Indeks baris folder pertama yang deskripsinya wajib
 *  disegarkan sesudah satu baris ditambah (issue #2886):
 *  sisipan sah di [atIndex] menggeser nomor baris itu dan
 *  sesudahnya; tambah di akhir (atIndex tak sah/-1) hanya
 *  baris baru di posisi [childCountBefore]. Murni agar bisa
 *  di-unit-test. */
internal fun folderRowRefreshFrom(childCountBefore: Int, atIndex: Int): Int =
    if (atIndex in 0..childCountBefore) atIndex else childCountBefore

/** Bendera kotor port boleh dipadamkan sesudah Simpan (issue
 *  #2308): hanya bila port snapshot sah dan teks kolom saat ini
 *  masih persis snapshot itu. Murni. */
internal fun shouldClearPortDirty(
    portInvalid: Boolean,
    currentText: String,
    requestedPort: Int?
): Boolean =
    !portInvalid && requestedPort != null &&
        currentText.trim() == requestedPort.toString()
