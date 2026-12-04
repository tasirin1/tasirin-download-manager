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
                if (file.length() > MAX_BYTES * 1.5) {
                    java.io.RandomAccessFile(file, "rw").use { raf ->
                        val len = raf.length()
                        val buf = ByteArray(MAX_BYTES)
                        raf.seek(len - MAX_BYTES)
                        raf.readFully(buf)
                        var start = 0
                        while (start < buf.size && buf[start] != '\n'.code.toByte()) start++
                        // Tanpa newline di jendela 100KB: pertahankan seluruh
                        // jendela, bukan memangkas log jadi kosong.
                        if (start < buf.size) start++ else start = 0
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
