package com.tasirin.httpdownloadmanager.remote

import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale

/** Buffer log realtime server: aman multi-thread, baris terpotong, daftar
 *  dibatasi supaya snapshot tidak boros memori. */
/** Endpoint polling/thumb sukses bisa ratusan request per menit; log hanya
 *  bila gagal atau endpoint lain agar buffer tetap berisi kejadian penting.
 *  Chunk upload tengah rangkaian diperlakukan sama (issue #1454): satu
 *  upload besar = hingga 1.024 request chunk, jadi hanya chunk pertama
 *  dan terakhir yang tercatat sebagai tonggak; kegagalan handler chunk
 *  sendiri menulis baris FAILED/REJECTED eksplisit di handler.
 *  Akses BERKAS dan MEDIA yang berhasil (/api/fs, /api/media,
 *  /api/gallery*) TIDAK di-skip (issue #1594): dulu semua GET 200 ke
 *  sana dibuang, jadi penjelajahan File Manager / pemutaran media oleh
 *  pemegang PIN bocor tak meninggalkan jejak forensik apa pun. Ketiganya
 *  user-paced (satu request per klik/buka), bukan polling mesin tiap
 *  2 detik seperti snapshot — jadi tak membanjiri buffer 300 baris.
 *  Nilai harapan dibuktikan port Python 1:1 (audit-dm-r15/port-1454.py). */
internal fun shouldSkipRequestLog(
    httpMethod: String,
    statusCode: Int,
    uri: String,
    chunkIndex: Int? = null,
    chunkCount: Int? = null
): Boolean {
    if (httpMethod == "POST" && statusCode == 200 && uri == "/api/upload" &&
        chunkIndex != null && chunkCount != null &&
        chunkIndex > 0 && chunkIndex < chunkCount - 1
    ) {
        return true
    }
    if (httpMethod != "GET" || statusCode != 200) return false
    // Hanya polling mesin + thumbnail turunan yang di-skip (issue #1594):
    // /api/fs, /api/media, /api/gallery* yang berhasil kini DICATAT
    // sebagai jejak akses berkas/media.
    return uri == "/api/snapshot" || uri == "/api/events" ||
        uri == "/api/pin_enabled" || uri == "/api/thumb"
}

class ServerLog(
    private val maxLines: Int = 300,
    private val maxLineLength: Int = 400
) {
    private val lock = Any()
    private val buffer = ArrayDeque<String>()
    private var revision = 0L
    private var cachedRevision = -1L
    private var cachedSnapshot = ""
    // Formatter dipakai hanya di dalam synchronized(lock) -> aman dipakai bersama.
    private val stampFormat = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    fun append(message: String) {
        synchronized(lock) {
            val stamp = stampFormat.format(Date())
            val line = if (message.length <= maxLineLength) {
                "$stamp $message"
            } else {
                "$stamp ${message.take(maxLineLength)}…"
            }
            buffer.addLast(line)
            while (buffer.size > maxLines) buffer.removeFirst()
            revision++
        }
    }

    /** Nomor revisi memungkinkan UI tahu "tidak berubah" tanpa menggabungkan
     *  300 baris log dan tanpa alokasi string besar tiap detik. */
    fun version(): Long = synchronized(lock) { revision }

    fun snapshot(): String = synchronized(lock) {
        if (cachedRevision != revision) {
            cachedSnapshot = buffer.joinToString("\n")
            cachedRevision = revision
        }
        cachedSnapshot
    }

    fun clear() = synchronized(lock) {
        buffer.clear()
        revision++
        cachedSnapshot = ""
        cachedRevision = revision
    }

    /** Tanamkan baris log lama (sudah berstempel) sebagai awal buffer
     *  instance baru — dipakai restart server agar riwayat diagnostik
     *  tidak hangus saat instance ditukar (issue #533), sejajar
     *  snapshot/restore share links dan completed uploads. Batas
     *  maxLines sama: hanya ekor terbaru yang dipertahankan. */
    fun restore(lines: List<String>) {
        if (lines.isEmpty()) return
        synchronized(lock) {
            lines.takeLast(maxLines).forEach { buffer.addLast(it) }
            while (buffer.size > maxLines) buffer.removeFirst()
            revision++
        }
    }
}
