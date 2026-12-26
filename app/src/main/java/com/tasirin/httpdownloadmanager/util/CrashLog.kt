package com.tasirin.httpdownloadmanager.util

import android.content.Context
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

    /** Baca ekor berkas crash log paling banyak [maxBytes]
     *  byte terakhir (issue #2830): plafon 100 KB adalah sifat
     *  penulis, bukan berkas — berkas di folder data eksternal
     *  bisa diganti berkas raksasa lewat USB/aplikasi lain,
     *  dan ekspor log dulu membacanya utuh sampai OOM persis
     *  saat pengguna mengekspor untuk diagnosis. Baris parsial
     *  di awal jendela dibuang seperti trim. Berkas tak ada /
     *  tak terbaca = string kosong. */
    internal fun readCrashLogTail(
        file: File,
        maxBytes: Int = MAX_BYTES
    ): String = runCatching {
        if (!file.isFile) return@runCatching ""
        val length = file.length()
        if (length <= maxBytes) {
            // Tetap berplafon baca: berkas bisa bertumbuh di
            // antara cek panjang dan baca.
            file.inputStream().use { readBounded(it, maxBytes) }
        } else {
            val buf = ByteArray(maxBytes)
            java.io.RandomAccessFile(file, "r").use { raf ->
                raf.seek(length - maxBytes)
                raf.readFully(buf)
            }
            val start = crashLogTrimStart(buf)
            String(buf, start, buf.size - start, Charsets.UTF_8)
        }
    }.getOrDefault("")

    /** True bila berkas crash.log harus di-trim (issue #1733, E22):
     *  ambang 1,5x plafon — ekspresi persis seperti di `append`,
     *  supaya pemindahan ke fungsi murni tak mengubah ambang. Murni
     *  agar bisa di-unit-test. */
    internal fun shouldTrimCrashLog(lengthBytes: Long): Boolean =
        lengthBytes > MAX_BYTES * 1.5

    /** Pangkas teks crash raksasa SEBELUM redaksi/tulis (issue
     *  #2480): satu stack trace MB-an dulu ditulis utuh dan regex
     *  redaksi berjalan atas teks sebesar itu di thread crash.
     *  Kepala + ekor dipertahankan (penyebab biasanya di ekor).
     *  Murni agar bisa di-unit-test. */
    internal fun capCrashText(text: String, maxChars: Int = MAX_BYTES): String {
        if (text.length <= maxChars) return text
        val half = maxChars / 2
        return text.substring(0, safeHeadCut(text, half)) +
            "\n... [crash log truncated] ...\n" +
            text.substring(safeTailStart(text, text.length - half))
    }

    /** Batas potong kepala yang tak membelah pasangan
     *  surrogate (issue #2920, murni): high surrogate di
     *  posisi terakhir potongan dibuang. */
    internal fun safeHeadCut(text: String, limit: Int): Int {
        val cut = limit.coerceIn(0, text.length)
        return if (cut > 0 && Character.isHighSurrogate(text[cut - 1])) {
            cut - 1
        } else {
            cut
        }
    }

    /** Batas mulai ekor yang tak membelah pasangan
     *  surrogate (issue #2920, murni): low surrogate di
     *  posisi mulai dilewati. */
    internal fun safeTailStart(text: String, start: Int): Int {
        val from = start.coerceIn(0, text.length)
        return if (from < text.length &&
            Character.isLowSurrogate(text[from])
        ) {
            from + 1
        } else {
            from
        }
    }

    /** Tag header crash dibersihkan (issue #2920, murni):
     *  newline/kontrol dalam tag atau nama thread dulu bisa
     *  memalsukan baris header entri crash berikutnya di
     *  ekspor log. */
    internal fun sanitizeCrashTag(tag: String): String =
        if (tag.isBlank()) "crash" else tag
            .map { if (it.isISOControl()) '_' else it }
            .joinToString("")
            .trim()
            .take(80)
            .ifEmpty { "crash" }

    /** Append teks bebas berplafon sisa (issue #2965, murni):
     *  hanya potongan yang muat yang disalin ke builder —
     *  pesan exception raksasa tak lagi di-append utuh
     *  sebelum pemeriksaan plafon. Pemotongan tak membelah
     *  pasangan surrogate. */
    internal fun appendBounded(sb: StringBuilder, text: String, maxChars: Int) {
        val remaining = maxChars - sb.length
        if (remaining <= 0) return
        if (text.length <= remaining) {
            sb.append(text)
        } else {
            sb.append(text, 0, safeHeadCut(text, remaining))
        }
    }

    /** Stack trace berplafon saat dibangun (issue #2920):
     *  throwable/suppressed raksasa dulu dibangun utuh oleh
     *  Log.getStackTraceString sebelum cap membayar memori
     *  penuh. Rantai cause dan suppressed dibatasi jumlah
     *  dan total char; tiap teks bebas (nama kelas, pesan,
     *  frame, pesan suppressed) di-append berplafon sisa
     *  (issue #2965) dan pemotongan tak membelah surrogate.
     *  Array frame dari platform tetap dibuat utuh oleh
     *  Throwable — tak ada API parsialnya; yang berplafon
     *  adalah pembangunan teksnya. */
    internal fun boundedStackTrace(
        t: Throwable,
        maxChars: Int = MAX_BYTES
    ): String {
        val sb = StringBuilder()
        var current: Throwable? = t
        var depth = 0
        while (current != null && depth < 8) {
            if (depth > 0) sb.append("Caused by: ")
            appendBounded(sb, current.javaClass.name, maxChars)
            current.message?.let {
                appendBounded(sb, ": ", maxChars)
                appendBounded(sb, it, maxChars)
            }
            sb.append('\n')
            for (frame in current.stackTrace) {
                if (sb.length >= maxChars) break
                appendBounded(sb, "\tat ", maxChars)
                appendBounded(sb, frame.toString(), maxChars)
                if (sb.length < maxChars) sb.append('\n')
            }
            val suppressed = current.suppressed
            if (suppressed.isNotEmpty() && sb.length < maxChars) {
                sb.append("\tSuppressed: ").append(suppressed.size)
                    .append(" exception(s)\n")
                for (sup in suppressed.take(4)) {
                    if (sb.length >= maxChars) break
                    appendBounded(sb, "\t\t", maxChars)
                    appendBounded(sb, sup.javaClass.name, maxChars)
                    sup.message?.let {
                        appendBounded(sb, ": ", maxChars)
                        appendBounded(sb, it, maxChars)
                    }
                    sb.append('\n')
                }
            }
            if (sb.length >= maxChars) break
            current = current.cause?.takeIf { it !== current }
            depth++
        }
        val text = sb.toString()
        return if (text.length <= maxChars) {
            text
        } else {
            text.substring(0, safeHeadCut(text, maxChars)) +
                "\n... [stack truncated] ...\n"
        }
    }

    /** Pangkas + redaksi tanpa membelah rahasia di batas potong
     *  (issue #2554): redaksi berjalan atas jendela kepala/ekor
     *  yang dilebihkan [margin] char melewati batas potong, baru
     *  hasilnya dipangkas ke separuh plafon. Token/URL bertanda
     *  tangan yang melintasi batas terlihat utuh oleh pola redaksi
     *  (selama panjangnya dalam margin), sedangkan biaya redaksi
     *  tetap terbatas jendela — bukan teks MB-an utuh. Murni
     *  dengan redactor disuntikkan agar bisa di-unit-test. */
    internal fun capAndRedactCrashText(
        text: String,
        maxChars: Int = MAX_BYTES,
        margin: Int = 8192,
        redact: (String) -> String
    ): String {
        if (text.length <= maxChars) return redact(text)
        val half = maxChars / 2
        val head = trimPartialTokenHead(
            redact(text.substring(0, safeHeadCut(text, minOf(text.length, half + margin)))),
            half
        )
        val tail = trimPartialTokenTail(
            redact(text.substring(safeTailStart(text, maxOf(0, text.length - half - margin)))),
            half
        )
        return head + "\n... [crash log truncated] ...\n" + tail
    }

    /** Ringkasan pesan log berplafon tanpa membelah rahasia di
     *  batas potong (issue #2642): redaksi berjalan atas jendela
     *  [limit] + [margin] char, baru hasilnya dipangkas ke
     *  [limit] — memotong dulu menyisakan potongan parsial token
     *  yang tak dikenali pola redaksi. Murni dengan redactor
     *  disuntikkan agar bisa di-unit-test. */
    internal fun capRedactedLogMessage(
        text: String,
        limit: Int,
        margin: Int = 8192,
        redact: (String) -> String
    ): String = trimPartialTokenHead(redact(text.take(limit + margin)), limit)

    /** Kepala teredaksi dipangkas ke [limit] tanpa menyisakan
     *  fragmen token yang melintasi batas (issue #2648):
     *  rahasia yang lebih panjang dari margin redaksi tak
     *  terlihat utuh oleh pola, jadi potongan parsialnya di
     *  ekor kepala dibuang sampai whitespace terakhir. Murni;
     *  ekspektasi dibuktikan port Python 1:1. */
    internal fun trimPartialTokenHead(redacted: String, limit: Int): String {
        val cut = redacted.substring(0, safeHeadCut(redacted, limit))
        if (redacted.length <= limit || cut.isEmpty()) return cut
        if (cut.last().isWhitespace() || redacted[limit].isWhitespace()) {
            return cut
        }
        val boundary = cut.indexOfLast { it.isWhitespace() }
        return if (boundary >= 0) cut.substring(0, boundary) else ""
    }

    /** Cermin ekor [trimPartialTokenHead] (issue #2648):
     *  fragmen token di awal ekor dibuang sampai whitespace
     *  pertama. Murni. */
    internal fun trimPartialTokenTail(redacted: String, limit: Int): String {
        val cut = redacted.substring(
            safeTailStart(redacted, redacted.length - limit)
        )
        val start = redacted.length - limit
        if (start <= 0 || cut.isEmpty()) return cut
        if (cut.first().isWhitespace() || redacted[start - 1].isWhitespace()) {
            return cut
        }
        val boundary = cut.indexOfFirst { it.isWhitespace() }
        return if (boundary >= 0) cut.substring(boundary + 1) else ""
    }

    /** Vonis pemulihan crash.log.bak yatim (issue #2707):
     *  proses mati di tengah fallback trim bisa meninggalkan
     *  .bak tanpa crash.log (wajib dipulihkan) atau .bak basi
     *  di samping crash.log baru yang sudah terpasang (wajib
     *  dibuang). Dinilai dari berkas reguler (isFile), bukan
     *  exists() (issue #2961, sejalan ekspor #2907): crash.log
     *  yang diganti direktori tak boleh memvonis .bak log
     *  sungguhan untuk dibuang, dan .bak direktori tak boleh
     *  masuk jalur restore. Murni; dibuktikan port Python 1:1. */
    internal fun crashLogBakAction(
        fileIsFile: Boolean,
        bakIsFile: Boolean
    ): String = when {
        !bakIsFile -> "none"
        fileIsFile -> "delete"
        else -> "restore"
    }

    /** Berkas tujuan append bila crash.log ada tetapi bukan
     *  berkas reguler (issue #2961, murni): entri rusak/
     *  direktori tak bisa di-append, jadi entri baru menempel
     *  ke .bak (yang dibaca ekspor saat crash.log tak terbaca)
     *  alih-alih hilang ditelan runCatching. */
    internal fun crashLogAppendFileTarget(
        fileExists: Boolean,
        fileIsFile: Boolean
    ): String = if (fileExists && !fileIsFile) "bak" else "file"

    /** Tujuan tulis sesudah percobaan restore .bak (issue
     *  #2785, murni): restore gagal -> entri baru menempel ke
     *  .bak itu sendiri, bukan membuat crash.log parsial yang
     *  membuat append berikutnya membuang riwayat utuh. */
    internal fun crashLogAppendTarget(restored: Boolean): String =
        if (restored) "file" else "bak"

    /** Sumber teks crash untuk ekspor (issue #2837, murni):
     *  .bak di samping crash.log adalah cadangan basi jalur
     *  trim (jangan diduplikat), tetapi .bak yatim tanpa
     *  crash.log adalah log sungguhan sesudah restore gagal
     *  permanen — entri terbaru menempel di sana dan wajib
     *  terlihat ekspor. Dinilai dari keterbacaan (berkas
     *  reguler), bukan exists() (issue #2907): crash.log
     *  yang diganti direktori/rusak tak boleh menutupi .bak
     *  yang memuat log sungguhan. */
    internal fun crashLogExportSource(
        fileReadable: Boolean,
        bakReadable: Boolean
    ): String = when {
        fileReadable -> "file"
        bakReadable -> "bak"
        else -> "none"
    }

    /** Teks crash untuk ekspor log dari [dir] (issue #2837):
     *  membaca sumber menurut [crashLogExportSource]; kedua
     *  berkas dibatasi trim append sehingga bacaan terbatas. */
    fun readExportText(dir: File): String = synchronized(trimLock) {
        // Seirama append/trim (issue #2908): ekspor tak
        // membaca berkas di tengah penggantian trim.
        val file = File(dir, FILE_NAME)
        val bak = File(dir, "$FILE_NAME.bak")
        val source = when (crashLogExportSource(file.isFile, bak.isFile)) {
            "file" -> file
            "bak" -> bak
            else -> return ""
        }
        // Ekor berplafon (issue #2830): berkas eksternal bisa
        // diganti raksasa, plafon penulis tak menjamin ukuran.
        val text = readCrashLogTail(source).trim()
        // crash.log ada tetapi tak terbaca/kosong (issue
        // #2907): .bak masih bisa memuat log sungguhan.
        if (text.isEmpty() && source == file && bak.isFile) {
            return readCrashLogTail(bak).trim()
        }
        text
    }

    fun append(context: Context, tag: String, t: Throwable) {
        synchronized(trimLock) {
            runCatching {
                // Simpan di folder data eksternal: /Android/data/<pkg>/crash.log
                // (terlihat dari file manager tanpa root; otomatis dihapus saat uninstall).
                val dir = context.getExternalFilesDir(null) ?: context.filesDir
                val file = File(dir, FILE_NAME)
                // Pulihkan .bak yatim sebelum menulis (issue
                // #2707): tanpa ini riwayat crash sebelumnya
                // hilang dari crash.log selamanya.
                val bak = File(dir, "$FILE_NAME.bak")
                var target = file
                when (crashLogBakAction(file.isFile, bak.isFile)) {
                    "restore" -> {
                        // Salin lewat tmp (issue #2785): copy
                        // langsung yang gagal di tengah menyisakan
                        // crash.log parsial di samping .bak utuh,
                        // dan append berikutnya membuang .bak.
                        val restored = bak.renameTo(file) || runCatching {
                            val tmp = File(dir, "$FILE_NAME.tmp")
                            tmp.delete()
                            bak.copyTo(tmp, overwrite = false)
                            val moved = tmp.renameTo(file)
                            if (moved) bak.delete() else tmp.delete()
                            moved
                        }.getOrDefault(false)
                        if (crashLogAppendTarget(restored) == "bak") {
                            target = bak
                        }
                    }
                    "delete" -> bak.delete()
                }
                // crash.log direktori/rusak (issue #2961): restore
                // di atas pasti gagal menimpanya dan target sudah
                // .bak; tanpa .bak pun entri baru wajib ke .bak,
                // bukan gagal append ke direktori.
                if (target == file &&
                    crashLogAppendFileTarget(file.exists(), file.isFile) == "bak"
                ) {
                    target = bak
                }
                // withInitial tak pernah null: tanpa fallback Elvis mati
                // (pola sama seperti DEFAULT_NAME_FORMAT jilid 3).
                val stamp = stampFormat.get().format(Date())
                val text = buildString {
                    appendLine("=== $stamp [${sanitizeCrashTag(tag)}] ===")
                    appendLine(boundedStackTrace(t))
                    appendLine()
                }
                // Sensor sebelum tulis (issue #1661): pesan exception
                // umumnya memuat URL bertanda tangan / token — tak boleh
                // tersimpan mentah di folder eksternal. Bingkai stack
                // (kelas + baris) dan path absolut sengaja dibiarkan:
                // dibutuhkan diagnosis, dan ekspor log (#1657) memakai
                // redaksi yang sama (idempotent, jadi sensor ganda aman).
                val safeText = capAndRedactCrashText(text) {
                    ServerSecurity.redactLogTextForExport(it)
                }
                BufferedWriter(
                    OutputStreamWriter(FileOutputStream(target, true), Charsets.UTF_8)
                ).use { it.write(safeText) }
                // Trim bila melebihi batas: baca dari akhir file (RandomAccessFile)
                // supaya tidak perlu load seluruh file ke memori.
                // Trim target mana pun (issue #2837): append ke
                // .bak sesudah restore gagal permanen dulu tak
                // pernah di-trim sehingga tumbuh tanpa batas.
                if (shouldTrimCrashLog(target.length())) {
                    val buf = ByteArray(MAX_BYTES)
                    java.io.RandomAccessFile(target, "r").use { raf ->
                        raf.seek(raf.length() - MAX_BYTES)
                        raf.readFully(buf)
                    }
                    val start = crashLogTrimStart(buf)
                    // Trim atomik (issue #2480): tulis jendela ke
                    // berkas sementara lalu rename — proses mati di
                    // tengah tak menyisakan berkas terpotong/nol.
                    val tmp = File(dir, "$FILE_NAME.tmp")
                    FileOutputStream(tmp).use {
                        it.write(buf, start, buf.size - start)
                        // fsync sebelum rename (issue #2908):
                        // power-loss sesudah rename tak boleh
                        // menyisakan berkas kosong/parsial.
                        it.fd.sync()
                    }
                    if (target == bak && !tmp.renameTo(bak)) {
                        // Rename menimpa .bak gagal (issue
                        // #2908): JANGAN overwrite .bak langsung
                        // (proses mati di tengah = riwayat
                        // hilang). Geser .bak ke nama swap, pasang
                        // tmp, pulihkan swap bila pemasangan
                        // gagal; bila geser pun gagal, .bak utuh
                        // dibiarkan melewati plafon dan trim
                        // dicoba lagi pada append berikutnya.
                        val swap = File(dir, "$FILE_NAME.swap")
                        swap.delete()
                        if (bak.renameTo(swap)) {
                            if (tmp.renameTo(bak)) {
                                swap.delete()
                            } else {
                                swap.renameTo(bak)
                                tmp.delete()
                            }
                        } else {
                            tmp.delete()
                        }
                    } else if (target == file && !tmp.renameTo(file)) {
                        // Fallback tanpa jendela kehilangan log
                        // (issue #2648): geser asli ke cadangan,
                        // pasang tmp, pulihkan cadangan bila
                        // pemasangan gagal — bukan hapus dulu
                        // lalu rename yang bisa gagal.
                        val backup = File(dir, "$FILE_NAME.bak")
                        backup.delete()
                        if (file.renameTo(backup)) {
                            if (tmp.renameTo(file)) {
                                backup.delete()
                            } else {
                                backup.renameTo(file)
                                tmp.delete()
                            }
                        } else {
                            tmp.delete()
                        }
                    }
                }
            }
        }
    }
}
