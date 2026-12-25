package com.tasirin.httpdownloadmanager.ui

import android.content.res.ColorStateList
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.tasirin.httpdownloadmanager.R
import com.tasirin.httpdownloadmanager.data.DownloadItem
import com.tasirin.httpdownloadmanager.data.DownloadState
import com.tasirin.httpdownloadmanager.util.FileNames
import com.tasirin.httpdownloadmanager.util.Formats
import com.tasirin.httpdownloadmanager.util.MimeTypes
import com.tasirin.httpdownloadmanager.databinding.ItemDownloadBinding
import java.io.File

/** Baris daftar utama: satu item download (daftar datar tanpa
 *  pengelompokan section — keputusan owner 2026-11-08). */
sealed class DownloadRow {
    data class Item(val item: DownloadItem) : DownloadRow()
}

class DownloadAdapter(private val listener: Listener) :
    ListAdapter<DownloadRow, RecyclerView.ViewHolder>(DIFF) {

    enum class Action { PAUSE, RESUME, CANCEL, DELETE, OPEN, OPEN_FOLDER, MONITOR }

    interface Listener {
        fun onAction(item: DownloadItem, action: Action)
        fun onTap(item: DownloadItem)
        fun onLongPress(item: DownloadItem)
    }

    class ItemHolder(val binding: ItemDownloadBinding) : RecyclerView.ViewHolder(binding.root)
    private fun progressColor(state: DownloadState): Int = when (state) {
        DownloadState.PENDING, DownloadState.DOWNLOADING -> R.color.home_prog_active
        DownloadState.COMPLETED -> R.color.home_prog_done
        DownloadState.FAILED -> R.color.home_prog_failed
        DownloadState.PAUSED, DownloadState.CANCELLED -> R.color.home_prog_idle
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val binding = ItemDownloadBinding.inflate(
            LayoutInflater.from(parent.context), parent, false
        )
        binding.progressBar.max = 100
        return ItemHolder(binding)
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        onBindViewHolder(holder, position, mutableListOf())
    }

    override fun onBindViewHolder(
        holder: RecyclerView.ViewHolder,
        position: Int,
        payloads: MutableList<Any>
    ) {
        val item = (getItem(position) as DownloadRow.Item).item
        val h = holder as ItemHolder
        // Tick progres 400ms-1s hanya menyentuh bar/teks: jangan
        // rebind ikon/badge/tombol yang mahal (mime lookup, format).
        if (payloads.contains(PAYLOAD_PROGRESS)) bindProgress(h, item)
        else bindItem(h, item)
    }

    // Cache hasil resolve warna: bind berjalan tiap tick progres (1 detik),
    // getColor berulang hanya membuang CPU.
    private val colorCache = HashMap<Int, Int>()
    private fun cachedColor(ctx: android.content.Context, res: Int): Int =
        colorCache.getOrPut(res) { ContextCompat.getColor(ctx, res) }
    // Cache tint: ColorStateList.valueOf() tiap tick mengalokasi objek baru per
    // item aktif; dipakai ulang per warna seperti colorCache di atas.
    private val tintCache = HashMap<Int, ColorStateList>()
    private fun cachedTint(ctx: android.content.Context, res: Int): ColorStateList =
        tintCache.getOrPut(res) { ColorStateList.valueOf(cachedColor(ctx, res)) }
    // Lewati setText + layout ulang bila teks sama (tick progres 400ms):
    // tag menahan string terakhir yang dipasang pada view ini.
    private fun setTextIfChanged(view: android.widget.TextView, text: String) {
        if (view.tag != text) {
            view.text = text
            view.tag = text
        }
    }

    private fun bindItem(holder: ItemHolder, item: DownloadItem) {
        val b = holder.binding
        val ctx = b.root.context

        // Guard teks sama (pola setTextIfChanged): rebind/full-bind saat scroll
        // tak memicu layout ulang untuk nama yang tak berubah.
        setTextIfChanged(b.textName, item.fileName)
        // Satu lookup mime per bind (sebelumnya 2x via fileIconRes + circle).
        val mime = MimeTypes.forFile(item.fileName)
        b.fileIcon.setImageResource(fileIconRes(mime))
        // Ikon putih di atas petak warna polos; khusus APK tint dimatikan karena
        // vektor robot Android membawa dua warnanya sendiri.
        b.fileIcon.imageTintList =
            if (mime == "application/vnd.android.package-archive") null
            else cachedTint(ctx, R.color.white)
        b.fileIconCircle.setBackgroundResource(fileTileRes(mime))
        setTextIfChanged(b.statusBadge, badgeText(item, ctx))
        b.statusBadge.backgroundTintList = cachedTint(ctx, badgeBgColor(item.state))
        b.statusBadge.setTextColor(cachedColor(ctx, badgeTextColor(item.state)))
        bindProgress(holder, item)
        // Sisa bind struktural (ikon/badge/tombol) di bawah tidak tersentuh
        // update progres parsial.
        bindStatic(holder, item)
    }

    /** Update murah tiap tick: bar + teks progres + kecepatan saja. */
    private fun bindProgress(holder: ItemHolder, item: DownloadItem) {
        val b = holder.binding
        val ctx = b.root.context
        smoothProgress(b.progressBar, item.progressPercent)
        b.progressBar.progressTintList = cachedTint(ctx, progressColor(item.state))

        val progressText = if (item.state == DownloadState.COMPLETED) {
            // Selesai: 100% + ukuran riil. Jangan tampilkan "100% x / y" saat
            // totalBytes server lebih besar dari byte yang diterima (CDN
            // Instagram kerap melaporkan Content-Length berlebih).
            // Ukuran riil = byte diterima (issue #2382); totalBytes
            // server hanya cadangan bila byte diterima tak tercatat.
            val size = if (item.bytesDownloaded > 0) item.bytesDownloaded
                else item.totalBytes
            "100%  " + Formats.bytes(size)
        } else if (item.totalBytes > 0) {
            // Unduhan termux: totalBytes bisa berupa estimasi —
            // tandai dengan "~" supaya jelas bukan angka pasti.
            val totalTxt = if (item.totalBytesEstimated) {
                "~" + Formats.bytes(item.totalBytes)
            } else {
                Formats.bytes(item.totalBytes)
            }
            item.progressPercent.toString() + "%  " +
                Formats.bytes(item.bytesDownloaded) + " / " + totalTxt
        } else if (item.progressPercentOverride >= 0) {
            // Total asli tidak diketahui — persen + byte riil tanpa denominator palsu.
            item.progressPercent.toString() + "%  " +
                Formats.bytes(item.bytesDownloaded)
        } else {
            Formats.bytes(item.bytesDownloaded)
        }
        setTextIfChanged(b.textProgress, progressText)

        val showSpeed = item.state == DownloadState.DOWNLOADING && item.speedBps > 0
        b.textSpeed.visibility = if (showSpeed) View.VISIBLE else View.GONE
        if (showSpeed) {
            setTextIfChanged(
                b.textSpeed,
                ctx.getString(
                    R.string.speed_and_eta,
                    Formats.speed(item.speedBps),
                    Formats.eta(item.etaSeconds)
                )
            )
        }
    }

    private fun bindStatic(holder: ItemHolder, item: DownloadItem) {
        val b = holder.binding
        val ctx = b.root.context

        val error = item.error?.takeIf { it.isNotBlank() }
        b.textError.visibility = if (error != null) View.VISIBLE else View.GONE
        // Baris pertama + cap (issue #1670): pesan mentah bisa
        // multi-baris / panjang — baris ini ringkasan di daftar;
        // teks lengkap (tersensor #1658) tetap ada di log server.
        if (error != null) {
            b.textError.text = FileNames.take(
                error.lineSequence().firstOrNull { it.isNotBlank() }.orEmpty(), 160
            )
        }

        b.textChecksumOk.visibility =
            if (item.state == DownloadState.COMPLETED && item.checksumVerified) {
                View.VISIBLE
            } else {
                View.GONE
            }
        if (item.state == DownloadState.COMPLETED) {
            val location = when {
                !item.filePath.isNullOrEmpty() -> {
                    val parent = File(item.filePath).parent ?: item.filePath
                    // Hanya nama/relatif folder yang tampil (issue
                    // #1670): path absolut lengkap terlihat siapa pun
                    // yang melihat layar/screenshot. Tepat di root
                    // bersama -> label umum.
                    FileNames.displayFolderPath(parent)
                        .ifEmpty { ctx.getString(R.string.location_shared_storage) }
                }
                !item.contentUri.isNullOrEmpty() ->
                    ctx.getString(R.string.location_media_store)
                else -> ctx.getString(R.string.location_internal)
            }
            // Terbit jatuh ke lokasi lain (#2125, lanjutan #1643):
            // lokasi aktual sudah tampil di atas, tetapi tanpa penanda
            // ini pengguna tak tahu lokasi itu BUKAN folder yang
            // diminta — kasus pemilik: USB tak bisa ditulisi, berkas
            // mendarat di internal, dan baris lokasi terlihat biasa.
            val locationText = ctx.getString(R.string.location_label, location)
            // Pindah tak-sempurna (issue #2232): penanda yang dicatat di
            // item saat move() ikut tampil di baris, seperti penanda
            // lokasi-lain di atas — toast sesaat saja tak cukup, karena
            // pengguna yang membuka daftar belakangan takkan tahu ada
            // duplikat di lokasi lama / verifikasi yang hilang.
            var locationSuffix = ""
            if (item.publishedToFallback) {
                locationSuffix += " · " + ctx.getString(R.string.location_saved_elsewhere)
            }
            if (item.movedSourceLeft) {
                locationSuffix += " · " + ctx.getString(R.string.move_source_left_behind)
            }
            if (item.movedSidecarFailed) {
                locationSuffix += " · " + ctx.getString(R.string.move_sidecar_not_copied)
            }
            b.textLocation.text = locationText + locationSuffix
            b.textLocation.visibility = View.VISIBLE
        } else {
            b.textLocation.visibility = View.GONE
        }

        // Aksi cepat kontekstual: hemat satu ketuk + ramah D-pad/TV.
        when (item.state) {
            DownloadState.DOWNLOADING, DownloadState.PENDING -> {
                b.btnQuickPrimary.setText(R.string.pause)
                b.btnQuickPrimary.setOnClickListener { listener.onAction(item, Action.PAUSE) }
                b.btnQuickSecondary.setText(R.string.cancel)
                b.btnQuickSecondary.setOnClickListener { listener.onAction(item, Action.CANCEL) }
            }
            DownloadState.PAUSED -> {
                b.btnQuickPrimary.setText(R.string.resume)
                b.btnQuickPrimary.setOnClickListener { listener.onAction(item, Action.RESUME) }
                b.btnQuickSecondary.setText(R.string.cancel)
                b.btnQuickSecondary.setOnClickListener { listener.onAction(item, Action.CANCEL) }
            }
            DownloadState.FAILED -> {
                b.btnQuickPrimary.setText(R.string.retry)
                b.btnQuickPrimary.setOnClickListener { listener.onAction(item, Action.RESUME) }
                b.btnQuickSecondary.setText(R.string.delete)
                b.btnQuickSecondary.setOnClickListener { listener.onAction(item, Action.DELETE) }
            }
            DownloadState.CANCELLED -> {
                // resume() kini menerima CANCELLED (mulai ulang dari nol).
                b.btnQuickPrimary.setText(R.string.retry)
                b.btnQuickPrimary.setOnClickListener { listener.onAction(item, Action.RESUME) }
                b.btnQuickSecondary.setText(R.string.delete)
                b.btnQuickSecondary.setOnClickListener { listener.onAction(item, Action.DELETE) }
            }
            DownloadState.COMPLETED -> {
                b.btnQuickPrimary.setText(R.string.open)
                b.btnQuickPrimary.setOnClickListener { listener.onAction(item, Action.OPEN) }
                b.btnQuickSecondary.setText(R.string.open_folder)
                b.btnQuickSecondary.setOnClickListener { listener.onAction(item, Action.OPEN_FOLDER) }
            }
        }
        // Identitas berkas untuk pembaca layar (issue #2890):
        // tanpa ini navigasi per kontrol hanya mendengar
        // "Pause", "Cancel" berurutan tanpa tahu milik unduhan
        // mana. Deskripsi mengikuti teks tombol + nama berkas;
        // bindStatic berjalan ulang saat state/nama berubah
        // (keduanya dibandingkan getChangePayload).
        b.btnQuickPrimary.contentDescription = ctx.getString(
            R.string.quick_action_file_desc,
            b.btnQuickPrimary.text, item.fileName
        )
        b.btnQuickSecondary.contentDescription = ctx.getString(
            R.string.quick_action_file_desc,
            b.btnQuickSecondary.text, item.fileName
        )
        b.quickActions.visibility = View.VISIBLE

        b.root.setOnClickListener { listener.onTap(item) }
        b.root.setOnLongClickListener {
            listener.onLongPress(item)
            true
        }
    }

    private fun badgeText(item: DownloadItem, context: android.content.Context): String {
        return when (item.state) {
            DownloadState.PENDING -> context.getString(R.string.status_pending)
            DownloadState.DOWNLOADING -> context.getString(R.string.status_downloading)
            DownloadState.PAUSED -> context.getString(R.string.status_paused)
            DownloadState.COMPLETED -> context.getString(R.string.status_completed)
            DownloadState.CANCELLED -> context.getString(R.string.status_cancelled)
            DownloadState.FAILED -> context.getString(R.string.status_failed)
        }.let { base ->
            if (item.state == DownloadState.COMPLETED && item.monitor) {
                "$base · ${context.getString(R.string.status_monitor)}"
            } else {
                base
            }
        }
    }

    /** Warna latar badge status tema terang: Completed hijau solid,
     *  gagal/batal merah muda lembut, aktif biru utama, jeda abu. */
    private fun badgeBgColor(state: DownloadState): Int = when (state) {
        DownloadState.COMPLETED -> R.color.home_badge_done_bg
        DownloadState.FAILED, DownloadState.CANCELLED -> R.color.home_badge_failed_bg
        DownloadState.DOWNLOADING, DownloadState.PENDING -> R.color.primary
        DownloadState.PAUSED -> R.color.text_secondary
    }

    private fun badgeTextColor(state: DownloadState): Int = when (state) {
        DownloadState.COMPLETED -> R.color.home_badge_done_text
        DownloadState.FAILED, DownloadState.CANCELLED -> R.color.home_badge_failed_text
        else -> R.color.white
    }

    /** Tick progres 400ms: set langsung tanpa ObjectAnimator agar tak ada
     *  alokasi animator + cancel per item aktif per tick. */
    private fun smoothProgress(bar: android.widget.ProgressBar, to: Int) {
        if (bar.progress != to) bar.progress = to
    }

    /** Petak warna polos ikon per tipe file (layar utama). */
    private fun fileTileRes(mime: String): Int {
        return when {
            mime.startsWith("video") -> R.drawable.bg_home_tile_video
            mime.startsWith("audio") -> R.drawable.bg_home_tile_audio
            mime.startsWith("image") -> R.drawable.bg_home_tile_image
            mime == "application/vnd.android.package-archive" -> R.drawable.bg_home_tile_apk
            mime == "application/pdf" || mime.startsWith("text") -> R.drawable.bg_home_tile_doc
            mime == "application/zip" ||
                mime == "application/x-rar-compressed" ||
                mime == "application/x-7z-compressed" ||
                mime == "application/x-tar" ||
                mime == "application/gzip" ||
                mime == "application/x-xz" -> R.drawable.bg_home_tile_archive
            else -> R.drawable.bg_home_tile_generic
        }
    }

    /** Pilih ikon tipe file berdasarkan mime (satu lookup per bind). */
    private fun fileIconRes(mime: String): Int {
        return when {
            mime == "application/vnd.android.package-archive" -> R.drawable.ic_file_apk
            mime.startsWith("video") -> R.drawable.ic_file_video
            mime.startsWith("audio") -> R.drawable.ic_file_audio
            mime.startsWith("image") -> R.drawable.ic_file_image
            mime == "application/pdf" || mime.startsWith("text") -> R.drawable.ic_file_doc
            mime == "application/zip" ||
                mime == "application/x-rar-compressed" ||
                mime == "application/x-7z-compressed" ||
                mime == "application/x-tar" ||
                mime == "application/gzip" ||
                mime == "application/x-xz" -> R.drawable.ic_file_archive
            else -> R.drawable.ic_file_generic
        }
    }

    companion object {
        private const val PAYLOAD_PROGRESS = "progress"

        /** Bungkus item jadi baris daftar datar (urutan engine apa
         *  adanya, tanpa pengelompokan section). */
        fun rowsOf(items: List<DownloadItem>): List<DownloadRow> =
            items.map { DownloadRow.Item(it) }

        private val DIFF = object : DiffUtil.ItemCallback<DownloadRow>() {
            override fun areItemsTheSame(oldItem: DownloadRow, newItem: DownloadRow): Boolean {
                return oldItem is DownloadRow.Item && newItem is DownloadRow.Item &&
                    oldItem.item.id == newItem.item.id
            }

            override fun areContentsTheSame(oldItem: DownloadRow, newItem: DownloadRow): Boolean =
                oldItem == newItem

            override fun getChangePayload(oldItem: DownloadRow, newItem: DownloadRow): Any? {
                if (oldItem is DownloadRow.Item && newItem is DownloadRow.Item) {
                    val a = oldItem.item
                    val b = newItem.item
                    // Bandingkan field-by-field tanpa copy(): copy() mengalokasi
                    // 2 DownloadItem + 2 list segmen per baris per tick 400ms.
                    if (a.id == b.id && a.url == b.url && a.fileName == b.fileName &&
                        a.state == b.state && a.error == b.error &&
                        a.contentUri == b.contentUri && a.filePath == b.filePath &&
                        a.addedAt == b.addedAt && a.finishedAt == b.finishedAt &&
                        a.nameIsCustom == b.nameIsCustom && a.autoResume == b.autoResume &&
                        a.username == b.username && a.password == b.password &&
                        a.headers == b.headers && a.destination == b.destination &&
                        a.folderPath == b.folderPath && a.speedLimitKbps == b.speedLimitKbps &&
                        a.priority == b.priority && a.checksum == b.checksum &&
                        a.checksumVerified == b.checksumVerified && a.mirrors == b.mirrors &&
                        a.monitor == b.monitor && a.etag == b.etag &&
                        a.method == b.method && a.postBody == b.postBody &&
                        a.preferredHeight == b.preferredHeight &&
                        a.preferredAudioLang == b.preferredAudioLang &&
                        a.retryCount == b.retryCount &&
                        a.totalBytesEstimated == b.totalBytesEstimated &&
                        // Penanda sufiks lokasi dibaca bindStatic, bukan
                        // bindProgress (issue #2489): flip-nya saja tak
                        // boleh jadi payload progres, atau sufiks
                        // lokasi-lain/pindah-tak-sempurna tak ter-render.
                        a.publishedToFallback == b.publishedToFallback &&
                        a.movedSourceLeft == b.movedSourceLeft &&
                        a.movedSidecarFailed == b.movedSidecarFailed
                    ) return PAYLOAD_PROGRESS
                }
                return null
            }
        }
    }
}
