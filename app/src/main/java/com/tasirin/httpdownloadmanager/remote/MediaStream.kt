package com.tasirin.httpdownloadmanager.remote

import fi.iki.elonen.NanoHTTPD
import java.io.IOException
import java.io.InputStream
import java.net.URLEncoder

internal fun notFound(): NanoHTTPD.Response = NanoHTTPD.newFixedLengthResponse(
    NanoHTTPD.Response.Status.NOT_FOUND,
    "text/plain; charset=utf-8",
    "File not found"
)


/** Kanonikalisasi MIME sebelum dipakai sebagai nilai header
 *  Content-Type (issue #2062).
 *
 *  MIME dari provider konten (`ContentResolver.getType`, jalur `u:`)
 *  diteruskan mentah ke `newFixedLengthResponse`/`newChunkedResponse`,
 *  padahal kolom `MIME_TYPE` MediaStore bisa ditulis aplikasi lain
 *  saat insert — nilai ber-CRLF (`video/mp4\r\nSet-Cookie: x=1`)
 *  menjadi injeksi header ke klien LAN/pemutar lokal.
 *
 *  Aturan: kupas parameter (`;...`), pangkas spasi, huruf kecilkan,
 *  lalu terima hanya bentuk `type/subtype` dari huruf/angka/`-`/`+`/`.`
 *  (karakter kontrol, CR/LF, spasi, `:` dan `/` kedua otomatis gugur
 *  karena tak cocok pola). Yang tak valid jatuh ke
 *  `application/octet-stream` — gagal-tertutup, bukan ditolak mentah.
 *  Murni agar bisa di-unit-test. */
internal fun sanitizeMimeForHeader(mime: String): String {
    val base = mime.substringBefore(';').trim().lowercase()
    return if (MIME_SANITIZED_RE.matches(base)) base else "application/octet-stream"
}

private val MIME_SANITIZED_RE = Regex("[a-z0-9][a-z0-9+.-]*/[a-z0-9][a-z0-9+.-]*")

/** Respons media/streaming dengan dukungan HTTP Range (resume & seek). */
internal fun streamMedia(
    name: String,
    mime: String,
    input: InputStream,
    total: Long,
    rangeHeader: String?,
    download: Boolean,
    prepositioned: Boolean = false,
    parsedRange: Pair<Long, Long>? = null,
    rangeParsed: Boolean = false
): NanoHTTPD.Response {
    val fallbackName = buildString {
        name.forEach { char ->
            if (char.code in 32..126 && char != '"' && char != '\\') append(char) else append('_')
        }
    }.take(180).ifEmpty { "download" }
    val encodedName = URLEncoder
        .encode(name.take(180), "UTF-8")
        .replace("+", "%20")
    // Issue #1684 (stored XSS, keputusan pemilik: paksa download):
    // berkas .html yang diunduh di-serve inline sebagai text/html di
    // origin server remote — skrip di dalamnya berjalan dengan hak
    // origin itu (bisa memanggil API remote: unduh, hapus, ubah PIN).
    // text/html SELALU attachment, apa pun nilai flag download dari
    // pemanggil (mis. /file/ tanpa ?dl=1). MIME lain yang inline
    // (video/gambar/teks) tetap inline karena tak mengeksekusi skrip
    // di origin ini.
    // Issue #1736 (susulan E17, kelas yang sama): berkas .xml juga
    // di-serve inline — MimeTypes.forFile memetakan .xml ke
    // application/xml (satu-satunya MIME .xml dari forFile; text/xml
    // tak pernah dihasilkannya), dan XML inline berpotensi mengeksekusi
    // skrip lewat XSLT/XHTML tertanam di origin remote. application/xml
    // ikut SELALU attachment, seperti text/html.
    // Tindak lanjut #1736: jalur u: di HttpControlServer mengoper
    // meta.mime dari ContentResolver.getType, dan provider konten bisa
    // melaporkan text/xml untuk URI .xml (pemetaan Android sendiri) —
    // MIME itu lolos dari paksa di atas. text/xml ikut SELALU
    // attachment; streamMedia satu-satunya penerbit inline, jadi paksa
    // di sini menutup semua jalur pemanggil.
    // Issue #1858 (susulan #1684/#1736, kelas stored XSS yang sama):
    // provider yang sama bisa melaporkan image/svg+xml untuk .svg dan
    // application/xhtml+xml untuk .xhtml — keduanya inline mengeksekusi
    // skrip di origin remote seperti .html/.xml. Kedua MIME itu ikut
    // SELALU attachment. Jalur f: aman karena MimeTypes.forFile tak
    // memetakan .svg/.xhtml (jatuh ke application/octet-stream), tapi
    // paksa di sini menutup semua jalur pemanggil sekaligus.
    // Issue #1951 (susulan #1684/#1736/#1858, kelas stored XSS yang sama):
    // persamaan eksak di atas rapuh — provider konten bisa melaporkan
    // MIME berparameter ("text/html; charset=utf-8") dan dialek XML lain
    // ("application/rss+xml", "application/atom+xml") yang lolos inline
    // lalu berpotensi mengeksekusi skrip lewat xml-stylesheet/XHTML
    // tertanam di origin remote. Karena itu parameter (";...") dikupas
    // dulu (idiom yang sama dengan DownloadEngine.kt:5277), lalu yang
    // dipaksa bukan daftar string lagi melainkan keluarga: text/html
    // persis, application/xml / text/xml persis, dan SEMUA tipe yang
    // berakhiran "+xml" (svg, xhtml, rss, atom, dan dialek XML lain yang
    // belum dikenal). MIME lain tetap inline seperti sebelumnya; header
    // Content-Type respons memakai MIME yang sudah disanitasi (#2062),
    // bukan MIME asli apa adanya.
    // Issue #2062: MIME provider disanitasi dulu — `mime` mentah bisa
    // membawa CRLF (injeksi header), jadi header Content-Type memakai
    // `safeMime` kanonik, dan `baseMime` diturunkan dari hasil sanitasi
    // yang sama (bukan dari `mime` mentah) supaya keputusan attachment
    // konsisten dengan yang benar-benar dikirim.
    // Issue #2089 (susulan #1684/#1736/#1858/#1951, kelas stored XSS
    // yang sama): persamaan eksak di atas masih lolos bila provider
    // melaporkan MIME dokumen tanpa sufiks "+xml" — "image/svg" dan
    // "application/xhtml" (tanpa "+xml") bukan turunan keluarga "+xml"
    // dan tak masuk daftar eksak, jadi disajikan inline; dibuka
    // langsung di tab browser, skrip di dalam SVG/XHTML berjalan dengan
    // hak origin remote seperti .html/.xml. Kedua MIME itu ikut SELALU
    // attachment. Dialek lain yang diperiksa dan TIDAK ikut dipaksa:
    // "text/x-html"/"application/x-html"/"text/svg" bukan tipe dokumen
    // yang dirender browser sebagai dokumen berskrip (dengan nosniff
    // dari secureHeaders, tipe tak dikenal diunduh, bukan dieksekusi),
    // dan "text/xsl" (stylesheet XSLT saja) tak mengeksekusi skrip
    // sebagai dokumen — memaksa semuanya hanya menambah false-positive
    // tanpa menutup jalur eksekusi nyata.
    val safeMime = sanitizeMimeForHeader(mime)
    val baseMime = safeMime
    val forceAttachment = baseMime == "text/html" ||
        baseMime == "application/xml" ||
        baseMime == "text/xml" ||
        baseMime == "image/svg" ||
        baseMime == "application/xhtml" ||
        baseMime.endsWith("+xml")
    val disposition = if (download || forceAttachment) {
        "attachment; filename=\"$fallbackName\"; filename*=UTF-8''$encodedName"
    } else {
        "inline; filename=\"$fallbackName\"; filename*=UTF-8''$encodedName"
    }
    // Hasil parse pemanggil dipakai apa adanya bila sudah diparse
    // (issue #1381: serveMedia mem-parse untuk memosisikan stream lalu
    // meneruskannya ke sini — tanpa ini regex matchEntire berjalan 2x
    // per request). rangeParsed=false (pemanggil lain) = parse di sini,
    // perilaku lama persis. parsedRange null + rangeParsed true berarti
    // "sudah diparse, hasilnya tak ada rentang" — jalur 416 di bawah
    // tetap menilai header-nya sendiri.
    val range = when {
        rangeParsed -> parsedRange
        total > 0 -> parseRange(rangeHeader, total)
        else -> null
    }
    if (range == null && total > 0 && rangeHeader != null && isSatisfiableRange(rangeHeader, total)) {
        runCatching { input.close() }
        return NanoHTTPD.newFixedLengthResponse(
            NanoHTTPD.Response.Status.RANGE_NOT_SATISFIABLE,
            "text/plain; charset=utf-8",
            "Range Not Satisfiable"
        ).also { it.addHeader("Content-Range", "bytes */$total") }
    }
    val response = runCatching {
        when {
            range != null -> {
                val (start, end) = range
                val partLen = end - start + 1
                if (start > 0 && !prepositioned && !skipFully(input, start)) {
                    throw IOException("Unexpected end of stream")
                }
                NanoHTTPD.newFixedLengthResponse(
                    NanoHTTPD.Response.Status.PARTIAL_CONTENT, safeMime, input, partLen
                ).also {
                    it.addHeader("Content-Range", "bytes $start-$end/$total")
                }
            }
            total > 0 -> NanoHTTPD.newFixedLengthResponse(
                NanoHTTPD.Response.Status.OK, safeMime, input, total
            )
            else -> NanoHTTPD.newChunkedResponse(NanoHTTPD.Response.Status.OK, safeMime, input)
        }
    }.getOrElse {
        runCatching { input.close() }
        return NanoHTTPD.newFixedLengthResponse(
            NanoHTTPD.Response.Status.INTERNAL_ERROR,
            "text/plain; charset=utf-8",
            "Streaming error"
        )
    }
    response.addHeader("Accept-Ranges", "bytes")
    response.addHeader("Content-Disposition", disposition)
    return response
}

private val RANGE_RE = Regex("bytes=(\\d*)-(\\d*)", RegexOption.IGNORE_CASE)

internal fun parseRange(header: String?, total: Long): Pair<Long, Long>? {
    if (header.isNullOrBlank() || total <= 0 || header.contains(',')) return null
    val match = RANGE_RE.matchEntire(header.trim()) ?: return null
    val startText = match.groupValues[1]
    val endText = match.groupValues[2]
    return when {
        startText.isNotEmpty() -> {
            // Grup awal non-kosong yang gagal parse berarti digitnya
            // meluap Long: posisi awal raksasa tak terpenuhi -> null
            // (416 mengikuti), BUKAN ditafsir sebagai permintaan
            // sufiks seperti sebelumnya (issue #933).
            val start = startText.toLongOrNull() ?: return null
            if (start < 0 || start >= total) return null
            // Akhir yang meluap dijepit ke ujung berkas.
            val end = if (endText.isEmpty()) {
                total - 1
            } else {
                endText.toLongOrNull() ?: (total - 1)
            }
            // Akhir sebelum awal (mis. bytes=5-3) tidak terpenuhi -> 416,
            // bukan rentang 1-byte semu seperti sebelumnya (coerceIn).
            if (end < start) return null
            start to end.coerceAtMost(total - 1)
        }
        endText.isNotEmpty() -> {
            // Sufiks: panjang yang meluap Long berarti >= total, jadi
            // seluruh berkas (semantik RFC), bukan 416 (issue #933).
            val suffix = endText.toLongOrNull() ?: return 0L to (total - 1)
            if (suffix <= 0) return null
            (total - suffix).coerceAtLeast(0) to (total - 1)
        }
        else -> null
    }
}

/** Offset awal header Range mentah: -1 bila header tak ada, 0 bila
 *  mulai dari nol / bentuk sufiks / tak terurai (ketiganya setara
 *  unduhan dari awal), selain itu offset-nya. Unit "bytes=" dinilai
 *  TIDAK peka huruf (issue #1417), selaras RANGE_RE di atas dan
 *  RFC 9110 — penilaian peka-huruf lama membuat gerbang token ZIP
 *  menilai lanjutan "Bytes=5000-" sebagai inisiasi. Murni agar bisa
 *  di-unit-test. */
internal fun zipRangeStartOf(header: String?): Long {
    val h = header ?: return -1L
    // Wajib sintaks persis RANGE_RE (issue #2458): penilaian longgar
    // lama membaca angka sebelum '-' saja, sehingga header malformed
    // (bytes=5-xyz, bytes=5 - 9, multi-range) dinilai lanjutan oleh
    // gerbang token tetapi "tanpa Range" oleh parseRange penyaji —
    // token sekali-pakai tak terbakar dan ZIP tersaji penuh berulang.
    val match = RANGE_RE.matchEntire(h.trim()) ?: return 0L
    val startText = match.groupValues[1]
    if (startText.isEmpty()) return 0L // bentuk sufiks bytes=-N
    val start = startText.toLongOrNull() ?: return 0L
    val endText = match.groupValues[2]
    if (endText.isNotEmpty()) {
        // Akhir sebelum awal bukan lanjutan sah (parseRange -> null);
        // akhir meluap Long dijepit penyaji, tetap lanjutan sah.
        val end = endText.toLongOrNull()
        if (end != null && end < start) return 0L
    }
    return start
}

/** Header Range berbentuk valid (sintaks bytes=) tapi tak terpenuhi total:
 *  layak dibalas 416, bukan 200 full-body. */
internal fun isSatisfiableRange(header: String?, total: Long): Boolean {
    if (header.isNullOrBlank() || total <= 0) return false
    if (header.contains(',')) return false
    return RANGE_RE.matchEntire(header.trim()) != null
}

internal fun skipFully(input: InputStream, requested: Long): Boolean {
    if (requested <= 0) return true
    var remaining = requested
    while (remaining > 0) {
        val skipped = input.skip(remaining)
        if (skipped <= 0) {
            if (input.read() == -1) return false
            remaining--
        } else {
            remaining -= skipped
        }
    }
    return true
}
