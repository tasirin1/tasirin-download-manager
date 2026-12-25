package com.tasirin.httpdownloadmanager

import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.text.SpannableStringBuilder
import android.text.style.BackgroundColorSpan
import android.text.style.ForegroundColorSpan
import android.text.Editable
import android.text.TextWatcher
import android.widget.Toast
import android.view.View
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.tasirin.httpdownloadmanager.databinding.ActivityLogBinding
import com.tasirin.httpdownloadmanager.remote.ServerSecurity
import com.tasirin.httpdownloadmanager.util.StoragePrefs
import com.tasirin.httpdownloadmanager.util.openNewNoFollowOutput
import com.tasirin.httpdownloadmanager.util.applyEdgeToEdge
import com.tasirin.httpdownloadmanager.util.versionCodeCompat
import com.tasirin.httpdownloadmanager.util.packageInfoCompat
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import com.tasirin.httpdownloadmanager.util.whiteNavigationIcon

/** Halaman khusus log server realtime: layar penuh, auto-scroll default mati. */
class LogActivity : AppCompatActivity() {

    private lateinit var binding: ActivityLogBinding

    private companion object {
        private const val EXPORT_TIME_PATTERN = "yyyy-MM-dd HH:mm:ss"
        private const val EXPORT_STAMP_PATTERN = "yyyyMMdd-HHmmss"
        private const val SEARCH_DEBOUNCE_MS = 250L
    }
    private var logAutoScroll = false
    private var logSearch = ""
    private var lastLogVersion = -1L
    private var lastLogSearch: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityLogBinding.inflate(layoutInflater)
        setContentView(binding.root)
        applyEdgeToEdge(binding.root)
        setSupportActionBar(binding.toolbar)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        binding.toolbar.whiteNavigationIcon()

        binding.logAutoscroll.isChecked = logAutoScroll
        binding.logAutoscroll.setOnCheckedChangeListener { _, checked ->
            logAutoScroll = checked
        }
        binding.logCopy.setOnClickListener {
            // Salin menaruh seluruh isi log ke clipboard sistem (bisa
            // dibaca aplikasi foreground lain / tertempel tanpa sadar
            // ke aplikasi lain) — minta konfirmasi dulu (issue #1666),
            // sejajar konfirmasi ekspor #1657.
            AlertDialog.Builder(this)
                .setMessage(R.string.confirm_log_copy)
                .setNegativeButton(R.string.cancel, null)
                .setPositiveButton(R.string.remote_log_copy) { _, _ -> copyLogToClipboard() }
                .show()
        }
        binding.logClear.setOnClickListener {
            // Hapus log bersifat permanen (buffer 300 baris, tanpa
            // undo — termasuk bukti login gagal / percobaan PIN) —
            // minta konfirmasi dulu (issue #1667), sejajar konfirmasi
            // hapus unduhan #1513 dan konfirmasi salin/ekspor log.
            AlertDialog.Builder(this)
                .setMessage(R.string.confirm_log_clear)
                .setNegativeButton(R.string.cancel, null)
                .setPositiveButton(R.string.remote_log_clear) { _, _ ->
                    App.httpServer.clearLog()
                    refreshLog()
                }
                .show()
        }
        binding.logExport.setOnClickListener {
            // Ekspor menulis ke folder Download publik (bisa dibaca
            // aplikasi lain) — minta konfirmasi dulu (issue #1657).
            AlertDialog.Builder(this)
                .setMessage(R.string.confirm_log_export)
                .setNegativeButton(R.string.cancel, null)
                .setPositiveButton(R.string.remote_log_export) { _, _ -> exportLogTxt() }
                .show()
        }
        binding.logSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                logSearch = s?.toString().orEmpty()
                // Debounce (issue #803): refresh per ketikan mem-parse
                // ulang seluruh log (s.d. +/-120 KB) — pewarnaannya kini
                // berjalan di Dispatchers.Default (issue #1072), tetapi
                // parse ulangnya tetap sia-sia per ketikan; tunda sampai
                // ada jeda mengetik 250 ms.
                binding.logSearch.removeCallbacks(searchRefresh)
                binding.logSearch.postDelayed(searchRefresh, SEARCH_DEBOUNCE_MS)
            }
        })

        refreshLog()
    }

    // Refresh pencarian yang ditunda debounce (issue #803).
    private val searchRefresh = Runnable {
        if (!isDestroyed && !isFinishing) refreshLog()
    }

    // Backoff saat log sepi: refreshLog() early-return bila versi sama,
    // tapi polling 1 dtk terus membangunkan CPU. Idle -> mundur sampai 5 dtk.
    private var logIdleTicks = 0
    private val pollLog = object : Runnable {
        override fun run() {
            if (isDestroyed || isFinishing) return
            val before = lastLogVersion
            refreshLog()
            logIdleTicks = if (lastLogVersion == before) logIdleTicks + 1 else 0
            val delay = (1000L + logIdleTicks * 1000L).coerceAtMost(5000L)
            binding.log.postDelayed(this, delay)
        }
    }

    override fun onStart() {
        super.onStart()
        binding.log.postDelayed(pollLog, 1000)
    }

    override fun onStop() {
        // Hentikan polling saat layar log tidak terlihat (hemat CPU/baterai).
        binding.log.removeCallbacks(pollLog)
        super.onStop()
    }

    /** Salin isi log ke clipboard (issue #1666): snapshot diambil
     *  saat konfirmasi, bukan saat ketuk — log terus bertambah dan
     *  salinan harus yang terbaru. */
    private fun copyLogToClipboard() {
        val text = App.httpServer.snapshotLog()
            .ifEmpty { getString(R.string.remote_log_empty) }
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("server log", text))
        Toast.makeText(this, R.string.remote_log_copied, Toast.LENGTH_SHORT).show()
    }

    /** Ekspor log error (crash + error server) ke file .txt di folder Download. */
    private fun exportLogTxt() {
        binding.logExport.isEnabled = false
        val exportJob = lifecycleScope.launch {
            val exported = withContext(Dispatchers.IO) {
                val log = App.httpServer.snapshotLog()
                val header = buildString {
                    appendLine("=== Tasirin Download Manager - Log Server (realtime) ===")
                    appendLine("Time: ${SimpleDateFormat(EXPORT_TIME_PATTERN, Locale.US).format(Date())}")
                    appendLine(
                        "App version: " + runCatching {
                            val info = packageManager.packageInfoCompat(packageName)
                            info.versionName + " (build " + info.versionCodeCompat() + ")"
                        }.getOrDefault("?")
                    )
                    appendLine("Android: ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
                    appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL}")
                    appendLine()
                    // Diagnostik penyimpanan lengkap (issue #2424):
                    // izin, pemilih folder, hibah SAF, probe tulis
                    // tiap folder tujuan — satu ekspor membuktikan
                    // sebab tulis SSD gagal tanpa logcat.
                    appendLine(
                        runCatching {
                            com.tasirin.httpdownloadmanager.util
                                .StorageDiagnostics.report(this@LogActivity)
                        }.getOrElse {
                            "Storage diagnostics failed: " +
                                "${it.javaClass.simpleName}: ${it.message}"
                        }
                    )
                    appendLine()
                    append(if (log.isBlank()) "(No server activity yet)\n" else log)
                    val crashText = runCatching {
                        // Baca dari folder data eksternal (sinkron dengan CrashLog).
                        val dir = getExternalFilesDir(null) ?: filesDir
                        val f = File(dir, App.CRASH_LOG_FILE)
                        // Ekor berplafon (issue #2830): berkas
                        // eksternal bisa diganti raksasa, plafon
                        // penulis tak menjamin ukuran berkas.
                        com.tasirin.httpdownloadmanager.util.CrashLog
                            .readCrashLogTail(f).trim()
                    }.getOrDefault("")
                    if (crashText.isNotEmpty()) {
                        appendLine()
                        appendLine("=== Crash log (previous launches) ===")
                        appendLine(crashText)
                    }
                    appendLine()
                }
                // Sensor ulang sebelum tulis (issue #1657): snapshot log
                // + crash log ditulis dari banyak jalur tanpa redaksi
                // (pesan error engine mentah, URL bertanda tangan) —
                // berkas ini mendarat di Download publik.
                val exportText = ServerSecurity.redactLogTextForExport(header)
                val stamp = SimpleDateFormat(EXPORT_STAMP_PATTERN, Locale.US).format(Date())
                runCatching {
                    if (Build.VERSION.SDK_INT >= 29) {
                        val resolver = contentResolver
                        val values = ContentValues().apply {
                            put(MediaStore.Downloads.DISPLAY_NAME, "httpdm-serverlog-$stamp.txt")
                            put(MediaStore.Downloads.MIME_TYPE, "text/plain")
                            put(MediaStore.Downloads.RELATIVE_PATH, "Download/")
                            put(MediaStore.Downloads.IS_PENDING, 1)
                        }
                        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                            ?: return@runCatching false
                        // Entri yatim (issue #1671): sesudah insert, tiap
                        // jalan keluar yang gagal WAJIB mengakhiri entri
                        // — bukan hanya yang mengembalikan false. update /
                        // openOutputStream yang MELEMPAR (bukan hanya
                        // mengembalikan null/0) dulu lolos ke runCatching
                        // luar tanpa menghapus, dan entri tetap
                        // IS_PENDING=1: tak kasatmata di Files, tak pernah
                        // dibersihkan, memakan ruang. Satu titik bersih
                        // di finally, bukan hapus tersebar di tiap cabang.
                        // Jendela batal yang disebut di issue (Back di
                        // antara tulis dan update) ikut tertutup: finally
                        // jalan saat coroutine dibatalkan. Catatan baris
                        // pending (pola #734 FileSaver): bila PROSES mati
                        // sebelum IS_PENDING dicabut, sapuan
                        // sweepStalePendingMediaStoreRows pada
                        // bersih-bersih berikutnya menghapusnya (> 2 jam).
                        var published = false
                        try {
                            // Baris pending tak tercatat = ekspor
                            // batal (issue #2682); finally di bawah
                            // menghapus entri dan melupakan klaim.
                            if (!StoragePrefs.notePendingMediaStoreRow(
                                    this@LogActivity, uri.toString()
                                )
                            ) {
                                return@runCatching false
                            }
                            val stream = resolver.openOutputStream(uri)
                                ?: return@runCatching false
                            val wrote = runCatching {
                                stream.use { it.write(exportText.toByteArray()) }
                                true
                            }.getOrDefault(false)
                            // Tulis gagal tidak boleh lolos sebagai sukses:
                            // laporkan gagal agar user tidak menerima file
                            // 0-byte (finally yang menghapus entrinya).
                            if (!wrote) return@runCatching false
                            val done = ContentValues().apply {
                                put(MediaStore.Downloads.IS_PENDING, 0)
                            }
                            // Update mengembalikan <= 0: IS_PENDING tak
                            // bisa dibuka, file terkunci tak kasatmata
                            // selamanya — laporkan gagal (finally yang
                            // menghapus entrinya).
                            if (resolver.update(uri, done, null, null) <= 0) {
                                return@runCatching false
                            }
                            published = true
                            true
                        } finally {
                            if (!published) {
                                runCatching { resolver.delete(uri, null, null) }
                            }
                            runCatching {
                                StoragePrefs.forgetPendingMediaStoreRow(
                                    this@LogActivity, uri.toString()
                                )
                            }
                        }
                    } else {
                        val dir = Environment.getExternalStoragePublicDirectory(
                            Environment.DIRECTORY_DOWNLOADS
                        )
                        if (!dir.isDirectory && !dir.mkdirs()) return@runCatching false
                        // Nama unik diklaim atomik tanpa mengikuti
                        // symlink (issue #2388 + #2760): exists()
                        // buta terhadap symlink putus yang ditanam
                        // aplikasi lain di Download publik, dan
                        // writeText mengikuti tautan itu menimpa
                        // berkas tujuannya. openNewNoFollowOutput
                        // (O_CREAT|O_EXCL|O_NOFOLLOW) gagal
                        // FileAlreadyExists untuk nama terpakai
                        // apa pun — termasuk symlink putus — lalu
                        // sufiks berikutnya dicoba.
                        var suffix = 0
                        var exportedLegacy = false
                        while (suffix <= 1000) {
                            val target = File(
                                dir, logExportFileName(stamp, suffix)
                            )
                            val stream = try {
                                openNewNoFollowOutput(target)
                            } catch (e: kotlin.io.FileAlreadyExistsException) {
                                suffix++
                                continue
                            } catch (e: Exception) {
                                break
                            }
                            exportedLegacy = runCatching {
                                stream.use {
                                    it.write(exportText.toByteArray())
                                }
                                true
                            }.getOrElse {
                                // Tulis gagal di tengah: buang
                                // berkas setengah jadi milik sendiri.
                                runCatching { target.delete() }
                                false
                            }
                            break
                        }
                        exportedLegacy
                    }
                }
                    // CancellationException tak boleh tertelan runCatching
                    // (issue #1671, pola #1132): scope yang dibatalkan
                    // harus membatalkan ekspor, bukan lolos sebagai gagal.
                    .onFailure { if (it is CancellationException) throw it }
                    .getOrDefault(false)
            }
            // Penjaga seumur activity (pola #300, issue #1907): ekspor
            // jalan di IO — pengguna bisa menekan Back di tengah jalan,
            // dan Toast pada activity yang sedang finishing melempar
            // BadTokenException.
            if (isFinishing || isDestroyed) return@launch
            val messageRes = if (exported) {
                R.string.log_exported
            } else {
                R.string.log_export_failed
            }
            Toast.makeText(this@LogActivity, messageRes, Toast.LENGTH_LONG).show()
        }
        // Pengaktifan kembali tombol dijamin untuk SEMUA jalan keluar
        // (issue #869): pengecualian di luar runCatching di dalam
        // (mis. snapshotLog) atau pembatalan coroutine tidak boleh
        // meninggalkan tombol mati sampai activity dibuat ulang.
        exportJob.invokeOnCompletion { binding.logExport.isEnabled = true }
    }

    private fun refreshLog() {
        val version = App.httpServer.logVersion()
        if (version == lastLogVersion && logSearch == lastLogSearch) return
        val text = App.httpServer.snapshotLog()
            .ifEmpty { getString(R.string.remote_log_empty) }
        lastLogVersion = version
        lastLogSearch = logSearch
        // Hitung baris non-kosong tanpa mengalokasikan daftar String (sebelumnya
        // text.lines() membangun array baru setiap tick 1 dtk).
        var lines = 0
        var from = 0
        while (from <= text.length) {
            val nl = text.indexOf('\n', from)
            val end = if (nl < 0) text.length else nl
            if (end > from) lines++
            if (nl < 0) break
            from = nl + 1
        }
        binding.logCount.text = resources.getQuantityString(
            R.plurals.remote_log_lines, lines, lines
        )
        val prevScroll = binding.logScroll.scrollY
        // Pewarnaan log dikerjakan di latar (issue #1072): membangun
        // SpannableStringBuilder atas snapshot s.d. +/-120 KB dan
        // memindai tiap baris per karakter dulu membayar penuh di
        // main thread pada SETIAP perubahan versi — jank justru saat
        // server sibuk mencatat. Hasil yang selesai sesudah refresh
        // lebih baru menilai versi/pencarian lain dibuang, bukan
        // ditimpa mundur.
        val versionAt = version
        val searchAt = logSearch
        lifecycleScope.launch {
            val highlighted = withContext(Dispatchers.Default) {
                highlightLog(text, searchAt)
            }
            if (versionAt != lastLogVersion || searchAt != lastLogSearch) {
                return@launch
            }
            binding.log.text = highlighted
            binding.logScroll.post {
                if (logAutoScroll) {
                    binding.logScroll.fullScroll(View.FOCUS_DOWN)
                } else {
                    // Posisi dibaca sedekat mungkin dengan penerapan
                    // (issue #1551): potret awal diambil sebelum
                    // pewarnaan asinkron berjalan, jadi bila pengguna
                    // menggulir selama jeda itu, posisinya sudah berubah
                    // dari potret — lewati pemulihan agar guliran aktif
                    // pengguna tidak ditimpa posisi basi.
                    val current = binding.logScroll.scrollY
                    if (current == prevScroll) {
                        val max = binding.logScroll.getChildAt(0)?.height
                            ?.minus(binding.logScroll.height) ?: 0
                        binding.logScroll.scrollTo(0, current.coerceIn(0, max.coerceAtLeast(0)))
                    }
                }
            }
        }
    }

    /** Sorot baris GAGAL/ERROR merah dan kata kunci pencarian kuning. */
    private fun highlightLog(text: String, search: String): CharSequence {
        val q = search.trim()
        // Gerbang wajib sepeka pencocok barisnya (issue #950): pencocok
        // di lineContains memakai ignoreCase, jadi gerbang peka huruf
        // membuat baris 'failed' berhuru kecil tak pernah tersorot bila
        // buffer tak memuat satu pun token kapital.
        if (q.isEmpty() && !text.contains("ERROR", ignoreCase = true) &&
            !text.contains("FAILED", ignoreCase = true)
        ) {
            return text
        }
        val sb = SpannableStringBuilder(text)
        // Urutan span menentukan warna tumpang tindih (issue #2590):
        // merah baris ERROR/FAILED dipasang DULU, sorotan pencarian
        // (teks gelap di atas kuning) TERAKHIR, agar kata yang dicari
        // di baris error tak tampil merah di atas kuning pucat
        // berkontras rendah.
        var lineStart = 0
        while (lineStart < sb.length) {
            val lineEnd = text.indexOf('\n', lineStart)
            val end = if (lineEnd < 0) sb.length else lineEnd
            // Tanpa substring per baris: regionMatches langsung di CharSequence
            // sumber sehingga highlight pencarian tak memicu jank pada log besar.
            if (lineContains(text, lineStart, end, "ERROR") ||
                lineContains(text, lineStart, end, "FAILED")
            ) {
                sb.setSpan(
                    ForegroundColorSpan(0xFFC62828.toInt()), // merah palet tema terang (issue #712), bukan Color.RED mentah
                    lineStart, end, SpannableStringBuilder.SPAN_EXCLUSIVE_EXCLUSIVE
                )
            }
            if (lineEnd < 0) break
            lineStart = lineEnd + 1
        }
        if (q.isNotEmpty()) {
            // Warna dibaca sekali, bukan per kecocokan, dan
            // jumlah sorotan berplafon (issue #2694): kata kunci
            // 1 karakter umum cocok belasan ribu kali dan tiap
            // kecocokan memasang dua span.
            val bg = ContextCompat.getColor(
                this@LogActivity, R.color.log_highlight_bg
            )
            val fg = ContextCompat.getColor(
                this@LogActivity, R.color.text_primary
            )
            val positions = logHighlightPositions(text, q)
            for (idx in positions) {
                // Latar kuning pucat wajib berpasangan teks gelap
                // (issue #712), warna dari token resource (#1497).
                sb.setSpan(
                    BackgroundColorSpan(bg),
                    idx, idx + q.length,
                    SpannableStringBuilder.SPAN_EXCLUSIVE_EXCLUSIVE
                )
                sb.setSpan(
                    ForegroundColorSpan(fg),
                    idx, idx + q.length,
                    SpannableStringBuilder.SPAN_EXCLUSIVE_EXCLUSIVE
                )
            }
            // Penanda sorotan terpangkas (issue #2766): tanpa
            // ini kecocokan sesudah plafon tampil polos dan
            // pengguna bisa menyimpulkan kata itu tak ada lagi.
            if (logHighlightHasMore(text, q, positions)) {
                sb.append("\n")
                    .append(getString(R.string.log_search_truncated))
            }
        }
        return sb
    }

    private fun lineContains(text: String, start: Int, end: Int, keyword: String): Boolean {
        val len = keyword.length
        if (end - start < len) return false
        var i = start
        while (i <= end - len) {
            if (text.regionMatches(i, keyword, 0, len, ignoreCase = true)) return true
            i++
        }
        return false
    }

    override fun onSupportNavigateUp(): Boolean {
        finish()
        return true
    }
}

/** Nama berkas ekspor log pra-API 29 (issue #2760): sufiks
 *  nol/negatif = nama polos, positif = penanda unik dalam
 *  kurung. Murni agar bisa di-unit-test. */
internal fun logExportFileName(stamp: String, suffix: Int): String =
    if (suffix <= 0) {
        "httpdm-serverlog-$stamp.txt"
    } else {
        "httpdm-serverlog-$stamp ($suffix).txt"
    }

/** Posisi sorotan pencarian log berplafon (issue #2694):
 *  paling banyak [cap] kecocokan pertama yang disorot agar
 *  kata kunci 1 karakter tak membangun puluhan ribu span.
 *  Murni agar bisa di-unit-test. */
internal fun logHighlightPositions(
    text: String,
    query: String,
    cap: Int = 500
): List<Int> {
    val q = query.trim()
    if (q.isEmpty() || cap <= 0) return emptyList()
    val out = ArrayList<Int>()
    var from = 0
    while (out.size < cap) {
        val idx = text.indexOf(q, from, ignoreCase = true)
        if (idx < 0) break
        out.add(idx)
        from = idx + q.length
    }
    return out
}

/** Masih ada kecocokan sesudah plafon sorotan (issue
 *  #2766): posisi mencapai plafon dan satu kecocokan lagi
 *  ada sesudah posisi terakhir. Murni agar bisa di-unit-test. */
internal fun logHighlightHasMore(
    text: String,
    query: String,
    positions: List<Int>,
    cap: Int = 500
): Boolean {
    val q = query.trim()
    if (q.isEmpty() || cap <= 0 || positions.size < cap) return false
    val from = positions.last() + q.length
    return text.indexOf(q, from, ignoreCase = true) >= 0
}
