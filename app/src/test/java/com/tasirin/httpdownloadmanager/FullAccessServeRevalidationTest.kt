package com.tasirin.httpdownloadmanager

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pengunci kabel issue #1887: akar volume full-access harus hilang dari
 * daftar serve begitu akses penuh mati (saklar OFF / izin sistem
 * dicabut) — tanpa menghapus baris tersimpan di pengaturan.
 *
 * Akar masalahnya: vonis serve membaca pref mentah
 * `isFsFullAccessEnabled`, yang basi ke dua arah (saklar OFF di API 30+
 * tidak mencabut izin sistem; pencabutan izin sistem tidak mematikan
 * pref). Perbaikan: semua vonis serve lewat
 * `Permissions.hasFullAccess(context)` (izin sistem live + pref), Extra
 * folder dinilai ulang lewat `ServerSecurity.serveExtraFolders`, dan
 * cache root dibuang di onResume bila akses penuh berubah di luar
 * aplikasi. Yang dijaga di sini: tidak ada lagi pembacaan pref mentah
 * di jalur serve, dan kabel invalidasi onResume tetap terpasang.
 */
class FullAccessServeRevalidationTest {

    private fun source(rel: String): String {
        val found = SourceLocator.findSource(rel)
        assertTrue("$rel tidak ditemukan", found != null)
        return found!!.readText()
    }

    // Buang komentar blok (/** ... */) dan baris (// ...): KDoc di atas
    // allowedFsRoots menyebut pref mentah — itu bukan pemakaian kode.
    // (Definisi helper satu baris, pola DialogListItemTest: gerbang
    // verifikasi-path membaca perubahan baris definisi di berkas tes
    // sebagai "fungsi dihapus tapi masih dipanggil".)
    private fun stripComments(src: String): String {
        val noBlock = src.replace(Regex("/\\*.*?\\*/", RegexOption.DOT_MATCHES_ALL), "")
        return noBlock.lines().joinToString("\n") { line ->
            val idx = line.indexOf("//")
            if (idx >= 0) line.substring(0, idx) else line
        }
    }

    // Badan satu fungsi: dari tanda tangannya sampai "private " berikutnya
    // di indentasi yang sama (pola ExtraFolderAllFilesAccessTest).
    private fun functionBody(src: String, signature: String): String {
        val start = src.indexOf(signature)
        assertTrue("fungsi $signature tidak ditemukan", start >= 0)
        val end = src.indexOf("\n    private ", start + signature.length)
        return if (end >= 0) src.substring(start, end) else src.substring(start)
    }

    private fun serverSecuritySource(): String = stripComments(source("src/main/java/com/tasirin/httpdownloadmanager/remote/ServerSecurity.kt"))

    private fun mediaLibrarySource(): String = stripComments(source("src/main/java/com/tasirin/httpdownloadmanager/util/MediaLibrary.kt"))

    private fun httpServerSource(): String = stripComments(source("src/main/java/com/tasirin/httpdownloadmanager/remote/HttpControlServer.kt"))

    @Test
    fun `allowedFsRoots menilai ulang Extra folder lewat serveExtraFolders`() {
        val body = functionBody(serverSecuritySource(), "fun allowedFsRoots(context: Context): List<File>")
        assertTrue(body.contains("serveExtraFolders("))
        assertTrue(body.contains("Permissions.hasFullAccess(context)"))
        assertFalse(serverSecuritySource().contains("isFsFullAccessEnabled"))
    }

    @Test
    fun `allowedFsRoots menilai ulang folder teks lewat serveTextFolder`() {
        // Pengunci issue #1995: allowedFsRoots() menelan folder teks
        // mentah (File(it) langsung), sehingga akar volume yang
        // tersimpan saat akses penuh aktif tetap jadi root serve
        // sesudah akses penuh mati — celah yang sama yang ditutup
        // #1887 untuk Extra folder. Kini folder teks lewat
        // serveTextFolder terhadap akses penuh yang berlaku.
        val body = functionBody(serverSecuritySource(), "fun allowedFsRoots(context: Context): List<File>")
        assertTrue(body.contains("serveTextFolder("))
        assertTrue(body.contains("Permissions.hasFullAccess(context)"))
        assertFalse(body.contains("roots.add(File(it))"))
    }

    @Test
    fun `pemindai galeri menilai ulang folder teks lewat serveTextFolder`() {
        // Pengunci issue #2037 (residu #1995): blok 1 scanUncached()
        // menelan folder teks mentah dari pref (File(tf) langsung),
        // sehingga folder teks yang ditukar symlink ke folder korban
        // — atau akar volume yang tersimpan saat akses penuh aktif —
        // tetap dipindai sesudah akses penuh dicabut; penjaga
        // staysInScanRoot pun lolos tautologis karena kanonik folder
        // itu sendiri adalah folder korban. Perbaikan #1995 hanya
        // menutup jalur serve remote. Kini pemindai memakai sumber
        // kebenaran yang sama dengan serve: serveTextFolder terhadap
        // akses penuh yang berlaku, dan penjaga #1950 untuk symlink
        // video di dalam folder tetap dipertahankan (lihat
        // FlatScanSymlinkTest: hitungan addFile rootCanon tetap 2).
        val body = functionBody(
            mediaLibrarySource(),
            "private fun scanUncached(context: Context, selectedFolders: List<String> = emptyList()): MediaScanResult"
        )
        assertTrue(body.contains("serveTextFolder("))
        assertTrue(body.contains("Permissions.hasFullAccess(context)"))
        assertFalse(body.contains("getTextFolder(context)?.let"))
        // Validasi ulang terjadi SEBELUM pindai datar blok 1 berjalan
        // (forEachFlatChild menggantikan listFiles sejak #2539).
        val gate = body.indexOf("serveTextFolder(")
        val scan = body.indexOf("forEachFlatChild(f, videoOnly = true)")
        assertTrue(gate >= 0)
        assertTrue(scan > gate)
    }

    @Test
    fun `fsRoots menampilkan folder teks hanya yang lolos validasi ulang`() {
        // Pengunci issue #1995: fsRoots() menelan folder teks mentah
        // (hanya isDirectory), sehingga kartu root akar volume tetap
        // tampil beserta total/free bytes sesudah akses penuh mati —
        // padahal allowedFsRoots() sudah menilainya ulang sejak
        // perbaikan yang sama. Kini fsRoots() memakai sumber
        // kebenaran yang sama, serveTextFolder terhadap akses penuh
        // yang berlaku.
        val server = httpServerSource()
        val body = functionBody(server, "private fun fsRoots(): Response")
        assertTrue(body.contains("serveTextFolder("))
        assertTrue(body.contains("Permissions.hasFullAccess(context)"))
        assertFalse(body.contains("File(tf)"))
    }

    @Test
    fun `fsRoots menampilkan Extra folder hanya yang lolos validasi ulang`() {
        // Pengunci issue #1918: fsRoots() menelan Extra folder mentah
        // (hanya isDirectory), sehingga akar volume tersimpan saat
        // akses penuh aktif tetap tampil sebagai kartu root beserta
        // total/free bytes sesudah akses penuh mati — padahal
        // allowedFsRoots() sudah menilainya ulang sejak #1887.
        // Perbaikan: fsRoots() memakai sumber kebenaran yang sama,
        // serveExtraFolders terhadap akses penuh yang berlaku.
        val server = httpServerSource()
        val body = functionBody(server, "private fun fsRoots(): Response")
        assertTrue(body.contains("serveExtraFolders("))
        assertTrue(body.contains("Permissions.hasFullAccess(context)"))
        assertFalse(body.contains("getExtraFolders(context).forEach"))
    }

    @Test
    fun `jalur serve media memakai akses penuh yang berlaku bukan pref mentah`() {
        val src = httpServerSource()
        assertFalse(src.contains("isFsFullAccessEnabled"))
        assertTrue(src.contains("Permissions.hasFullAccess(context)"))
    }

    @Test
    fun `validasi tulis FileSaver memakai akses penuh yang berlaku`() {
        val src = stripComments(source("src/main/java/com/tasirin/httpdownloadmanager/util/FileSaver.kt"))
        assertFalse(src.contains("isFsFullAccessEnabled"))
        assertTrue(src.contains("Permissions.hasFullAccess(appContext)"))
    }

    @Test
    fun `onResume membuang cache root bila akses penuh berubah di luar aplikasi`() {
        val main = stripComments(source("src/main/java/com/tasirin/httpdownloadmanager/MainActivity.kt"))
        val settings = stripComments(source("src/main/java/com/tasirin/httpdownloadmanager/SettingsActivity.kt"))
        assertTrue(main.contains("invalidateFsRootsCacheIfFullAccessChanged()"))
        assertTrue(settings.contains("invalidateFsRootsCacheIfFullAccessChanged()"))
        val server = httpServerSource()
        assertTrue(server.contains("fun invalidateFsRootsCacheIfFullAccessChanged()"))
        assertTrue(server.contains("cachedFsRootsFullAccess"))
    }

    @Test
    fun `allowedFsRoots memakai TTL 5 detik agar pencabutan izin tanpa UI menutup akses FS`() {
        // Pengunci issue #1917: root yang dibangun saat akses penuh
        // aktif tidak lagi dipakai selamanya — allowedFsRoots menilai
        // kesegaran cache lewat predikat TTL dan mencap waktu bangun
        // tiap rebuild; invalidateFsRootsCache ikut mereset capnya.
        val server = httpServerSource()
        val body = functionBody(server, "private fun allowedFsRoots(): List<File>")
        assertTrue(body.contains("isFsRootsCacheFresh("))
        assertTrue(body.contains("cachedFsRootsBuiltAtMs"))
        assertTrue(body.contains("fsRootsCacheTtlMs"))
        assertTrue(body.contains("elapsedRealtime()"))
        assertTrue(server.contains("private val fsRootsCacheTtlMs = 5_000L"))
        assertTrue(server.contains("\n            cachedFsRootsBuiltAtMs = 0L"))
    }

    @Test
    fun `canonicalFsRoots menjalankan penilaian TTL sebelum memakai cache kanonik`() {
        // Pengunci issue #1944: perbaikan #1917 TIDAK bekerja karena
        // canonicalFsRoots() mengembalikan cache kanonik apa adanya
        // tanpa pernah memanggil allowedFsRoots() — satu-satunya
        // pemanggil allowedFsRoots() adalah fungsi ini, jadi rebuild
        // TTL di sana tak pernah jalan dan pencabutan izin saat server
        // background tak pernah menutup akses FS. Kini penilaian TTL
        // dijalankan dulu di tiap panggilan (murah bila cache segar:
        // allowedFsRoots() langsung mengembalikan cache tanpa I/O).
        val server = httpServerSource()
        val body = functionBody(server, "private fun canonicalFsRoots(): List<String>")
        val ttlCall = body.indexOf("allowedFsRoots()")
        val cachedReturn = body.indexOf("cachedFsRootsCanonical?.let")
        assertTrue(ttlCall >= 0)
        assertTrue(cachedReturn >= 0)
        assertTrue(ttlCall < cachedReturn)
    }

    @Test
    fun `fallback Download di fsRoots hanya tampil bila bisa dilayani`() {
        // Pengunci issue #1946: fallback fsRoots() dulu mengiklankan
        // folder Download publik tanpa syarat (hanya isDirectory),
        // padahal allowedFsRoots() hanya memasukkannya di API < 29
        // atau bila akses penuh aktif (di bawah /storage/emulated/0).
        // Di API 29+ tanpa akses penuh kartu tampil lengkap dengan
        // total/free bytes tetapi fsListFiles mengembalikan daftar
        // kosong. Kini fallback memakai vonis yang sama dengan
        // penegakan (isFsPathAllowed / isFsBrowseAncestor), jadi kartu
        // tak bisa dilayani tak pernah diiklankan lagi.
        val server = httpServerSource()
        val body = functionBody(server, "private fun fsRoots(): Response")
        assertTrue(body.contains("DIRECTORY_DOWNLOADS"))
        val fallback = body.indexOf("DIRECTORY_DOWNLOADS")
        val gateAllowed = body.indexOf("isFsPathAllowed(", fallback)
        val gateAncestor = body.indexOf("isFsBrowseAncestor(", fallback)
        assertTrue(gateAllowed >= 0)
        assertTrue(gateAncestor >= 0)
        assertFalse(body.contains("if (d.isDirectory) add("))
    }

    @Test
    fun `rebuild TTL membuang cache kanonik dan mempertahankan penanda akses penuh`() {
        // Pengunci issue #1944, dua racun sekaligus: (1) rebuild TTL di
        // allowedFsRoots() tak pernah mengosongkan
        // cachedFsRootsCanonical, jadi daftar kanonik lama (akses penuh
        // masih aktif) tetap dipakai semua penegakan; (2) rebuild itu
        // ikut menulis cachedFsRootsFullAccess baru (sudah dicabut),
        // sehingga onResume membandingkan false==false dan melewatkan
        // invalidasi penuh — jaring pengaman lumpuh permanen. Kini
        // rebuild membuang kanonik, dan penanda akses-penuh hanya
        // dipasang saat cache dibangun dari kosong.
        val server = httpServerSource()
        val body = functionBody(server, "private fun allowedFsRoots(): List<File>")
        assertTrue(body.contains("cachedFsRootsCanonical = null"))
        val guard = body.indexOf("if (cached == null)")
        val marker = body.indexOf("cachedFsRootsFullAccess = Permissions.hasFullAccess(context)")
        assertTrue(guard >= 0)
        assertTrue(marker >= 0)
        assertTrue(marker > guard)
    }

    @Test
    fun `rebuild dan invalidasi cache root memakai satu kunci yang sama`() {
        // Pengunci issue #2004: allowedFsRoots() membangun ulang tanpa
        // kunci sementara invalidateFsRootsCache() bisa berjalan di
        // tengah rebuild — rebuild menimpa cache segar tetapi penanda
        // akses-penuh tetap null, dan jaring pengaman onResume menjadi
        // no-op sampai invalidasi + rebuild-dari-kosong berikutnya.
        // Kini satu kunci fsRootsLock menutup rebuild, pengosongan
        // field, penugasan kanonik, dan pembacaan penanda.
        val server = httpServerSource()
        assertTrue(server.contains("private val fsRootsLock = Any()"))
        val rebuild = functionBody(server, "private fun allowedFsRoots(): List<File>")
        assertTrue(rebuild.contains("synchronized(fsRootsLock)"))
        val invalidate = functionBody(server, "fun invalidateFsRootsCache()")
        assertTrue(invalidate.contains("synchronized(fsRootsLock)"))
        val canonical = functionBody(server, "private fun canonicalFsRoots(): List<String>")
        assertTrue(canonical.contains("synchronized(fsRootsLock)"))
        val guard = functionBody(server, "fun invalidateFsRootsCacheIfFullAccessChanged()")
        assertTrue(guard.contains("synchronized(fsRootsLock)"))
    }

    @Test
    fun `kunci menutup seluruh urutan baca rebuild tulis di allowedFsRoots`() {
        // Pengunci issue #2004: kunci harus dibuka SEBELUM pembacaan
        // `cached` dan baru ditutup sesudah penugasan penanda + cap
        // waktu — kunci yang hanya menutup penugasan akhir tetap
        // membiarkan invalidasi menyelinap di antara baca dan tulis.
        val server = httpServerSource()
        val body = functionBody(server, "private fun allowedFsRoots(): List<File>")
        val lock = body.indexOf("synchronized(fsRootsLock)")
        val read = body.indexOf("val cached = cachedFsRoots")
        val assign = body.indexOf("cachedFsRoots = roots")
        val marker = body.indexOf("cachedFsRootsFullAccess = Permissions.hasFullAccess(context)")
        val stamp = body.indexOf("cachedFsRootsBuiltAtMs = now")
        assertTrue(lock >= 0)
        assertTrue(read > lock)
        assertTrue(assign > read)
        assertTrue(marker > assign)
        assertTrue(stamp > marker)
    }

    @Test
    fun `jaring pengaman onResume membaca penanda di bawah kunci yang sama`() {
        // Pengunci issue #2004: vonis berubah/tidak harus dibaca di
        // bawah fsRootsLock yang sama dengan rebuild/invalidasi —
        // bila dibaca di luar kunci, rebuild di tengah pembacaan bisa
        // membuat vonis basi dan invalidasi penuh terlewat.
        val server = httpServerSource()
        val body = functionBody(server, "fun invalidateFsRootsCacheIfFullAccessChanged()")
        val lock = body.indexOf("synchronized(fsRootsLock)")
        val read = body.indexOf("cachedFsRootsFullAccess")
        val call = body.indexOf("invalidateFsRootsCache()")
        assertTrue(lock >= 0)
        assertTrue(read > lock)
        assertTrue(call >= 0)
    }
}
