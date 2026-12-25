package com.tasirin.httpdownloadmanager.util

import java.io.ByteArrayOutputStream
import java.io.InputStream

/** Batas baca 0-byte beruntun: kontrak InputStream membolehkan read() = 0
 *  (bukan EOF). Tanpa guard, stream socket yang macet membuat loop busy-loop
 *  selamanya menahan thread pemanggil — pola sama seperti guard MAX_ZERO_READS
 *  di HttpBody (jilid 12) yang belum mencakup helper bersama ini. */
private const val MAX_ZERO_READS = 32

/** Decode nilai persen-enkode dengan charset bernama (dipakai
 *  filename* RFC 5987, issue #1242): TIDAK seperti URLDecoder,
 *  '+' adalah literal di sini (bukan spasi) dan charset dari label
 *  nilai dihormati, bukan dipaksa UTF-8. Urutan persen rusak
 *  dibiarkan apa adanya. */
fun decodePercentEncoded(encoded: String, charsetName: String): String? =
    runCatching {
        val bytes = java.io.ByteArrayOutputStream(encoded.length)
        var i = 0
        while (i < encoded.length) {
            val c = encoded[i]
            if (c == '%' && i + 2 < encoded.length) {
                // Hanya digit heksa sungguhan: toIntOrNull mengikuti
                // parseInt yang menerima tanda, jadi "%-1"/"%+2" akan
                // ter-decode jadi byte bila tak disaring dulu (issue #1261).
                val hex = encoded.substring(i + 1, i + 3)
                val v = if (hex.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' })
                    hex.toIntOrNull(16) else null
                if (v != null) {
                    bytes.write(v)
                    i += 3
                    continue
                }
            }
            if (c.code < 128) {
                bytes.write(c.code)
                i++
            } else {
                // Karakter mentah non-ASCII (issue #2377): encode
                // ulang dengan charset label, jangan potong ke byte
                // rendahnya (euro U+20AC dulu jadi 0xAC mojibake).
                // Pasangan surrogate di-encode sebagai satu titik kode.
                val end = if (c.isHighSurrogate() &&
                    i + 1 < encoded.length &&
                    encoded[i + 1].isLowSurrogate()
                ) i + 2 else i + 1
                bytes.write(
                    encoded.substring(i, end)
                        .toByteArray(charset(charsetName))
                )
                i = end
            }
        }
        String(bytes.toByteArray(), charset(charsetName))
    }.getOrNull()

/** Baca stream paling banyak [max] byte; aman untuk probe URL yang
 *  tidak dikenal (hindari OOM dari body raksasa). Stream TIDAK ditutup
 *  oleh fungsi ini (issue #422): kepemilikan tetap di pemanggil, yang
 *  wajib menutupnya sendiri (use{} / disconnect()) — dok lama yang
 *  menjanjikan "lalu tutup" membuat pemanggil baru bisa lupa menutup
 *  dan membocorkan koneksi. Dipindah ke sini agar bisa diuji unit di
 *  CI (murni JVM). */
fun readBounded(input: InputStream, max: Int): String =
    readBoundedFlagged(input, max).text

/** Varian ber-deadline total (issue #2637): readTimeout soket
 *  hanya membatasi SATU operasi baca, jadi server slow-drip
 *  (1 byte tiap sedikit di bawah timeout) menahan thread jauh
 *  melewati anggaran rantai pemanggil. Deadline dinilai
 *  sebelum tiap read; lewat = parsial + terpotong. Satu read
 *  yang sedang memblokir tetap dibatasi readTimeout pemanggil,
 *  yang wajib menyusutkannya ke sisa anggaran. */
fun readBounded(input: InputStream, max: Int, deadlineNanos: Long): String =
    readBoundedFlagged(input, max, deadlineNanos).text

/** Hasil baca terbatas + penanda terpotong batas (issue #1241):
 *  pemanggil yang memvonis isi dari EKOR badan wajib membedakan
 *  "isi memang tak ada" dari "isi terpotong plafon", kalau tidak
 *  vonisnya bohong. */
class BoundedRead(val text: String, val truncated: Boolean)

fun readBoundedFlagged(
    input: InputStream,
    max: Int,
    deadlineNanos: Long = Long.MAX_VALUE,
    nowNanos: () -> Long = System::nanoTime
): BoundedRead {
    // Plafon nol/negatif (issue #2471): jangan mengonsumsi byte probe
    // dari stream milik pemanggil dan jangan melempar dari kapasitas
    // negatif. Kelengkapan tak terbukti tanpa membaca, jadi
    // fail-closed: teks kosong + terpotong.
    if (max <= 0) return BoundedRead("", true)
    val buf = ByteArray(16 * 1024)
    // Kapasitas awal kecil lalu tumbuh: ByteArrayOutputStream(max) mengalokasi
    // penuh di muka (s.d. 16MB) untuk tiap probe walau body aslinya kecil.
    val out = ByteArrayOutputStream(minOf(max, 16 * 1024))
    var remaining = max
    var zeroStreak = 0
    var stalled = false
    while (remaining > 0) {
        // Deadline total body (issue #2637), dinilai sebelum
        // tiap read agar drip tak melewati anggaran rantai.
        if (nowNanos() >= deadlineNanos) {
            stalled = true
            break
        }
        val n = input.read(buf, 0, minOf(buf.size, remaining))
        if (n < 0) break
        if (n == 0) {
            // Stream macet: kembalikan parsial yang sudah terkumpul, bukan
            // gantung selamanya. Pemanggil (ekstraktor) memperlakukan
            // body terpotong sebagai gagal parse seperti biasa.
            if (++zeroStreak >= MAX_ZERO_READS) {
                stalled = true
                break
            }
            continue
        }
        zeroStreak = 0
        out.write(buf, 0, n)
        remaining -= n
    }
    // Plafon tercapai persis: satu byte probe membedakan aliran yang
    // memang habis dari yang terpotong batas kita. Keluar lewat guard
    // 0-byte juga pemotongan (issue #2471): stream belum EOF, badan
    // parsial tak boleh dilaporkan utuh ke pemanggil yang memvonis
    // dari ekor badan.
    // Probe satu byte pun menilai deadline dulu (issue
    // #2706): read terakhir yang melewati deadline tak boleh
    // ditambah satu read blocking lagi; kelengkapan tak
    // terbukti jadi fail-closed terpotong tanpa membaca.
    val truncated = stalled || (remaining == 0 &&
        (nowNanos() >= deadlineNanos ||
            runCatching { input.read() }.getOrDefault(0) != -1))
    return BoundedRead(String(out.toByteArray(), Charsets.UTF_8), truncated)
}
