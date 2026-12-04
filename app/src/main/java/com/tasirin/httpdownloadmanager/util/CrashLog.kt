package com.tasirin.httpdownloadmanager.util

import android.content.Context
import android.util.Log
import com.tasirin.httpdownloadmanager.remote.ServerSecurity
import java.io.BufferedWriter
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStreamWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Penulis log crash terpusat (dipakai App dan server remote; sebelumnya
 *  duplikat di dua tempat dengan format sama). Isi disensor sebelum
 *  ditulis (issue #1661): berkas tinggal di folder data eksternal
 *  (terbaca aplikasi lain/USB, ikut ekspor log, terjangkau file
 *  manager remote bila fsFullAccess aktif). */
object CrashLog {

    private val trimLock = Any()
    private const val MAX_BYTES = 100_000
    private const val FILE_NAME = "crash.log"
    /** ThreadLocal formatter (SimpleDateFormat tidak thread-safe). */
    private val stampFormat: ThreadLocal<SimpleDateFormat> = ThreadLocal.withInitial {
        SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
    }

    /** Offset awal jendela yang dipertahankan saat trim (issue #1733,
     *  E22): cari newline pertama di jendela 100 KB terakhir, lalu
     *  mulai sesudahnya supaya baris terpotong di awal tak tersisa
     *  setengah. Tanpa newline di jendela: pertahankan SELURUH
     *  jendela (0), bukan memangkas log jadi kosong. Murni agar bisa
     *  di-unit-test. */
    internal fun crashLogTrimStart(buf: ByteArray): Int {
        var start = 0
        while (start < buf.size && buf[start] != '\n'.code.toByte()) start++
        return if (start < buf.size) start + 1 else 0
    }

    /** True bila berkas crash.log harus di-trim (issue #1733, E22):
     *  ambang 1,5x plafon — ekspresi persis seperti di `append`,
     *  supaya pemindahan ke fungsi murni tak mengubah ambang. Murni
     *  agar bisa di-unit-test. */
    internal fun shouldTrimCrashLog(lengthBytes: Long): Boolean =
        lengthBytes > MAX_BYTES * 1.5

    fun append(context: Context, tag: String, t: Throwable) {
        synchronized(trimLock) {
            runCatching {
                // Simpan di folder data eksternal: /Android/data/<pkg>/crash.log
                // (terlihat dari file manager tanpa root; otomatis dihapus saat uninstall).
                val dir = context.getExternalFilesDir(null) ?: context.filesDir
                val file = File(dir, FILE_NAME)
                // withInitial tak pernah null: tanpa fallback Elvis mati
                // (pola sama seperti DEFAULT_NAME_FORMAT jilid 3).
                val stamp = stampFormat.get().format(Date())
                val text = buildString {
                    appendLine("=== $stamp [$tag] ===")
                    appendLine(Log.getStackTraceString(t))
                    appendLine()
                }
                // Sensor sebelum tulis (issue #1661): pesan exception
                // umumnya memuat URL bertanda tangan / token — tak boleh
                // tersimpan mentah di folder eksternal. Bingkai stack
                // (kelas + baris) dan path absolut sengaja dibiarkan:
                // dibutuhkan diagnosis, dan ekspor log (#1657) memakai
                // redaksi yang sama (idempotent, jadi sensor ganda aman).
                val safeText = ServerSecurity.redactLogTextForExport(text)
                BufferedWriter(
                    OutputStreamWriter(FileOutputStream(file, true), Charsets.UTF_8)
                ).use { it.write(safeText) }
                // Trim bila melebihi batas: baca dari akhir file (RandomAccessFile)
                // supaya tidak perlu load seluruh file ke memori.
                if (shouldTrimCrashLog(file.length())) {
                    java.io.RandomAccessFile(file, "rw").use { raf ->
                        val len = raf.length()
                        val buf = ByteArray(MAX_BYTES)
                        raf.seek(len - MAX_BYTES)
                        raf.readFully(buf)
                        val start = crashLogTrimStart(buf)
                        val keep = buf.size - start
                        raf.setLength(keep.toLong())
                        raf.seek(0)
                        raf.write(buf, start, keep)
                    }
                }
            }
        }
    }
}
