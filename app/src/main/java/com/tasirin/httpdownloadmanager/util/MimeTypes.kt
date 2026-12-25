package com.tasirin.httpdownloadmanager.util

object MimeTypes {

    // Cache mime per nama file: daftar download/galeri me-rebind nama yang sama
    // tiap tick 400ms/scroll sehingga lookup ekstensi berulang sia-sia.
    private val cache = java.util.concurrent.ConcurrentHashMap<String, String>()

    fun forFile(fileName: String): String {
        // Kunci cache dibatasi panjangnya (issue #2480): nama raksasa
        // dari galeri/remote tak ditahan di memori sebagai kunci.
        val cacheable = fileName.length <= 256
        if (cacheable) cache[fileName]?.let { return it }
        // Region ekstensi tanpa alokasi substring+lowercase (beda locale aman
        // via ignoreCase; perilaku ASCII identik dengan versi lowercase).
        val dot = fileName.lastIndexOf('.')
        // Tanpa titik / titik di awal (berkas bernama persis "mp4"
        // atau ".mp4") bukan ekstensi (issue #2480).
        val s = if (dot <= 0) fileName.length else dot + 1
        fun eq(name: String): Boolean =
            fileName.length - s == name.length &&
                fileName.regionMatches(s, name, 0, name.length, ignoreCase = true)
        val mime = when {
            eq("apk") -> "application/vnd.android.package-archive"
            eq("pdf") -> "application/pdf"
            // Arsip non-zip memakai mime-nya sendiri (issue
            // #2713): penangan/viewer sistem tak salah pilih.
            eq("zip") -> "application/zip"
            eq("rar") -> "application/x-rar-compressed"
            eq("7z") -> "application/x-7z-compressed"
            eq("tar") -> "application/x-tar"
            eq("gz") -> "application/gzip"
            eq("xz") -> "application/x-xz"
            eq("mp3") -> "audio/mpeg"
            eq("m4a") -> "audio/mp4"
            eq("mp4") -> "video/mp4"
            eq("aac") -> "audio/aac"
            eq("wav") -> "audio/wav"
            eq("ogg") -> "audio/ogg"
            eq("flac") -> "audio/flac"
            eq("opus") -> "audio/opus"
            eq("mkv") -> "video/x-matroska"
            eq("3gp") -> "video/3gpp"
            eq("webm") -> "video/webm"
            eq("avi") -> "video/x-msvideo"
            eq("mov") -> "video/quicktime"
            eq("ts") -> "video/mp2t"
            eq("m2ts") -> "video/mp2t"
            eq("jpg") || eq("jpeg") -> "image/jpeg"
            eq("png") -> "image/png"
            eq("gif") -> "image/gif"
            eq("webp") -> "image/webp"
            eq("bmp") -> "image/bmp"
            eq("txt") || eq("md") || eq("log") || eq("csv") -> "text/plain"
            eq("html") || eq("htm") -> "text/html"
            eq("json") -> "application/json"
            eq("xml") -> "application/xml"
            else -> "application/octet-stream"
        }
        // Cek-ukuran + clear + put dalam satu kunci (issue #693):
        // tanpa kunci beberapa thread bisa clear beruntun dan membuang
        // entri yang baru dimasukkan thread lain.
        if (cacheable) synchronized(cache) {
            if (cache.size > 2000) cache.clear()
            cache[fileName] = mime
        }
        return mime
    }

    fun extensionFor(contentType: String?): String? {
        // Tanpa alokasi substring/trim/lowercase: potong di ';', abaikan spasi
        // tepi via indeks, bandingkan ignoreCase langsung.
        if (contentType == null) return null
        var s = 0
        var e = contentType.indexOf(';').let { if (it < 0) contentType.length else it }
        while (s < e && contentType[s].isWhitespace()) s++
        while (e > s && contentType[e - 1].isWhitespace()) e--
        fun eq(name: String): Boolean =
            e - s == name.length && contentType.regionMatches(s, name, 0, name.length, ignoreCase = true)
        return when {
            eq("application/pdf") -> ".pdf"
            eq("application/zip") -> ".zip"
            eq("application/x-rar-compressed") -> ".rar"
            eq("application/x-7z-compressed") -> ".7z"
            eq("application/vnd.rar") -> ".rar"
            eq("application/x-tar") -> ".tar"
            eq("application/gzip") || eq("application/x-gzip") -> ".gz"
            eq("application/x-xz") -> ".xz"
            eq("application/json") -> ".json"
            eq("application/xml") || eq("text/xml") -> ".xml"
            eq("application/vnd.android.package-archive") -> ".apk"
            eq("image/jpeg") -> ".jpg"
            eq("image/png") -> ".png"
            eq("image/gif") -> ".gif"
            eq("image/webp") -> ".webp"
            eq("image/bmp") || eq("image/x-ms-bmp") -> ".bmp"
            eq("audio/mpeg") || eq("audio/mp3") -> ".mp3"
            eq("audio/mp4") -> ".m4a"
            eq("audio/ogg") -> ".ogg"
            eq("audio/opus") -> ".opus"
            eq("audio/aac") -> ".aac"
            eq("audio/wav") || eq("audio/x-wav") || eq("audio/wave") -> ".wav"
            eq("audio/flac") || eq("audio/x-flac") -> ".flac"
            eq("video/mp4") -> ".mp4"
            eq("video/x-matroska") -> ".mkv"
            eq("video/webm") -> ".webm"
            eq("video/mp2t") -> ".ts"
            eq("video/quicktime") -> ".mov"
            eq("video/x-msvideo") -> ".avi"
            eq("video/3gpp") -> ".3gp"
            eq("text/plain") -> ".txt"
            eq("text/html") -> ".html"
            eq("text/csv") -> ".csv"
            else -> null
        }
    }
}
