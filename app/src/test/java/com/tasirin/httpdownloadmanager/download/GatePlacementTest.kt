package com.tasirin.httpdownloadmanager.download

import com.tasirin.httpdownloadmanager.SourceLocator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Penjaga struktural posisi gerbang anti-hilang-progres (issue #664).
 *
 * Uji aritmetika helper murninya ada di SegmentRangeTest; yang dijaga di
 * sini adalah POSISI titik panggilnya di jalur produksi: gerbang #630 harus
 * tetap di dalam downloadSegment dan gerbang #650 di dalam runDownload.
 * Menghapus, memindah keluar fungsi, atau menduplikasi salah satu gerbang
 * menggagalkan uji ini — tanpa penjaga ini refactor bisa menghidupkan lagi
 * bug #630/#650 sementara semua uji aritmetika tetap hijau.
 */
class GatePlacementTest {

    private fun engineSource(): String {
        val rel = "src/main/java/com/tasirin/httpdownloadmanager/download/DownloadEngine.kt"
        val found = SourceLocator.findSource(rel)
        assertTrue(
            "DownloadEngine.kt tidak ditemukan (user.dir=" +
                "${System.getProperty("user.dir")})",
            found != null
        )
        return found!!.readText()
    }

    /** Buang isi komentar + literal string/char dari sumber (issue
     *  #1086): analisis posisi gerbang wajib menilai KODE saja \u2014
     *  komentar yang menyebut nama gerbang dulu ikut terhitung sebagai
     *  titik panggil (uji sehat kandas), dan kurung kurawal di dalam
     *  string/komentar mengacaukan pencocokan badan fungsi. Komentar
     *  blok bertingkat Kotlin didukung; string mentah """...""" dan
     *  escape ditangani. Posisi antar-versi bergeser, tetapi seluruh
     *  analisis uji ini berjalan di atas hasil bersih yang sama. */
    private fun stripNonCode(src: String): String {
        val out = StringBuilder(src.length)
        var i = 0
        val n = src.length
        while (i < n) {
            val c = src[i]
            when {
                c == '/' && i + 1 < n && src[i + 1] == '/' -> {
                    while (i < n && src[i] != '\n') i++
                }
                c == '/' && i + 1 < n && src[i + 1] == '*' -> {
                    i += 2
                    var depth = 1
                    while (i < n && depth > 0) {
                        if (src[i] == '/' && i + 1 < n && src[i + 1] == '*') {
                            depth++; i += 2
                        } else if (src[i] == '*' && i + 1 < n && src[i + 1] == '/') {
                            depth--; i += 2
                        } else {
                            i++
                        }
                    }
                    out.append(' ')
                }
                c == '"' && i + 2 < n && src[i + 1] == '"' && src[i + 2] == '"' -> {
                    i += 3
                    while (i < n && !(src[i] == '"' && i + 2 < n && src[i + 1] == '"' && src[i + 2] == '"')) {
                        i++
                    }
                    i = minOf(n, i + 3)
                    out.append("\"\"")
                }
                c == '"' -> {
                    i++
                    while (i < n && src[i] != '"') {
                        if (src[i] == '\\') i++
                        i++
                    }
                    i = minOf(n, i + 1)
                    out.append("\"\"")
                }
                c == '\'' -> {
                    i++
                    while (i < n && src[i] != '\'') {
                        if (src[i] == '\\') i++
                        i++
                    }
                    i = minOf(n, i + 1)
                    out.append("''")
                }
                else -> {
                    out.append(c)
                    i++
                }
            }
        }
        return out.toString()
    }

    /** Akhir badan fungsi: posisi kurung kurawal penutup yang cocok
     *  dengan kurung pembuka pertama sesudah [decl], pada sumber yang
     *  sudah dibersihkan. Menggantikan pencarian penanda visibilitas
     *  (issue #1086): penanda lama hanya mengenal private/internal/
     *  override, jadi gerbang yang terpindah ke fungsi sesudahnya
     *  yang berawalan fun/suspend/public/val tak terdeteksi keluar
     *  badan. Tanda tangan kedua fungsi jangkar uji ini bebas kurung
     *  kurawal sebelum badan, jadi kurung pertama memang pembuka badan. */
    private fun bodyEnd(src: String, decl: Int): Int {
        val open = src.indexOf('{', decl)
        if (open < 0) return src.length
        var depth = 0
        var i = open
        while (i < src.length) {
            when (src[i]) {
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) return i
                }
            }
            i++
        }
        return src.length
    }

    /** Hitung kemunculan [needle] tanpa kompilasi Pattern (pola split boros). */
    private fun countOccurrences(src: String, needle: String): Int {
        var count = 0
        var i = src.indexOf(needle)
        while (i >= 0) {
            count++
            i = src.indexOf(needle, i + needle.length)
        }
        return count
    }

    private fun assertGateInside(src: String, funAnchor: String, gateCall: String) {
        val decl = src.indexOf(funAnchor)
        assertTrue("deklarasi $funAnchor tidak ditemukan", decl >= 0)
        val gate = src.indexOf(gateCall, decl)
        assertTrue("gerbang $gateCall tidak ditemukan sesudah $funAnchor", gate >= 0)
        assertTrue(
            "gerbang $gateCall berada di luar badan $funAnchor",
            gate < bodyEnd(src, decl)
        )
    }

    @Test
    fun `gerbang resume utuh terpasang di dalam runDownload`() {
        val src = stripNonCode(engineSource())
        assertGateInside(
            src,
            "fun runDownload(",
            "isResumeAlreadyComplete(resumeFrom, item.totalBytes)"
        )
        // Tepat satu titik panggil di seluruh berkas (selain definisinya).
        assertEquals(2, countOccurrences(src, "isResumeAlreadyComplete("))
    }

    @Test
    fun `gerbang segmen utuh terpasang di dalam downloadSegment`() {
        val src = stripNonCode(engineSource())
        assertGateInside(
            src,
            "fun downloadSegment(",
            "isSegmentComplete(segment.start, segment.end, downloaded)"
        )
        assertEquals(2, countOccurrences(src, "isSegmentComplete("))
    }

    @Test
    fun `jangkar auth tiap kaki adaptif adalah URL kaki itu sendiri`() {
        // Issue #1954: kaki video dan audio adaptif kerap berada di
        // shard berbeda host (rr1 vs rr2 googlevideo); jangkar tunggal
        // item.url membuat gerbang origin eksak membuang header item
        // (termasuk Cookie) di kaki yang host-nya beda. Tiap kaki kini
        // dijangkarkan di URL-nya sendiri — redirect tiap kaki tetap
        // digerbang ke origin kaki itu (semantik #340 tak berubah).
        val src = stripNonCode(engineSource())
        assertGateInside(
            src,
            "fun fetchAdaptive(",
            "authAnchorUrl = url"
        )
        assertGateInside(
            src,
            "fun downloadAdaptiveFile(",
            "authAnchorUrl = authAnchorUrl"
        )
        // downloadAdaptiveFile tak lagi memakai item.url sebagai jangkar.
        val decl = src.indexOf("fun downloadAdaptiveFile(")
        assertTrue("deklarasi fun downloadAdaptiveFile( tidak ditemukan", decl >= 0)
        val body = src.substring(decl, bodyEnd(src, decl))
        assertFalse(
            "downloadAdaptiveFile masih memakai item.url sebagai jangkar auth",
            body.contains("authAnchorUrl = item.url")
        )
    }

    @Test
    fun `cookie jar digabung ke Cookie manual di applyAuthHeaders`() {
        // Issue #1957: platform tidak pernah menimpa Cookie manual
        // (OkHeaders.addCookies memakai addHeader), tetapi kabel
        // membawa DUA baris Cookie — server first-only kehilangan
        // cookie jar, server last-only kehilangan cookie manual.
        // applyAuthHeaders kini menggabungkan cookie jar ke nilai
        // Cookie manual (manual menang bila nama sama) sebelum
        // setRequestProperty, jadi baris pertama memuat semuanya.
        val src = stripNonCode(engineSource())
        assertGateInside(
            src,
            "fun applyAuthHeaders(",
            "mergeJarCookiesIntoManual("
        )
        assertGateInside(
            src,
            "fun applyAuthHeaders(",
            "extractCookieValue("
        )
        // Gabung hanya bila handler default memang jar milik engine:
        // bila WebView/test memegang handler lain, isi jar itu tak
        // dikenal dan manual harus dibiarkan apa adanya.
        assertGateInside(
            src,
            "fun applyAuthHeaders(",
            "CookieHandler.getDefault() !== cookieManager"
        )
        // Baris Cookie memakai nilai gabungan; header lain tak berubah.
        assertGateInside(
            src,
            "fun applyAuthHeaders(",
            "setRequestProperty(key, effectiveValue)"
        )
    }

    @Test
    fun `nama final unduhan diklaim atomik di runSingle dan runSegmented`() {
        // Issue #1955: unique() terhadap _items.value lalu updateItem()
        // terpisah adalah check-then-act — dua unduhan yang start
        // bersamaan bisa resolve ke nama yang sama dan berbagi satu
        // .part (byte tercampur). Kedua jalur kini memakai
        // claimUniqueFileName (unique + catat di dalam satu kunci).
        val src = stripNonCode(engineSource())
        assertGateInside(
            src,
            "fun runSingle(",
            "claimUniqueFileName(item.id, resolveFinalName(item, headersOf(conn)))"
        )
        assertGateInside(
            src,
            "fun runSegmented(",
            "claimUniqueFileName(item.id, resolveFinalName(item, headers))"
        )
        // Pola check-then-act lama tak boleh kembali: tak ada lagi
        // FileNames.unique(resolveFinalName di seluruh berkas.
        assertEquals(
            0,
            countOccurrences(src, "FileNames.unique(resolveFinalName")
        )
        // Nama hasil ekstraksi sosial juga diklaim atomik di
        // runDownload (issue #2280): jalur adaptif memakai nama itu
        // langsung tanpa klaim runSingle.
        assertGateInside(
            src,
            "fun runDownload(",
            "claimUniqueFileName(item.id, newName)"
        )
        // Tepat empat kemunculan: definisi + tiga titik panggil.
        assertEquals(4, countOccurrences(src, "claimUniqueFileName("))
        // Definisi helper memakai kunci yang sama dengan updateItem.
        val decl = src.indexOf("fun claimUniqueFileName(")
        assertTrue("deklarasi fun claimUniqueFileName( tidak ditemukan", decl >= 0)
        assertTrue(
            "claimUniqueFileName wajib @Synchronized (satu kunci dengan updateItem)",
            src.substring(maxOf(0, decl - 40), decl).contains("@Synchronized")
        )
        // Pembatal klaim sesudah rename gagal (issue #1955): dipakai
        // runSingle, definisinya @Synchronized seperti claim.
        assertGateInside(
            src,
            "fun runSingle(",
            "settleClaimedFileName(item.id, fileName, resolvedName)"
        )
        val settleDecl = src.indexOf("fun settleClaimedFileName(")
        assertTrue("deklarasi fun settleClaimedFileName( tidak ditemukan", settleDecl >= 0)
        assertTrue(
            "settleClaimedFileName wajib @Synchronized (satu kunci dengan updateItem)",
            src.substring(maxOf(0, settleDecl - 40), settleDecl).contains("@Synchronized")
        )
    }

    @Test
    fun `registrasi nama attempt mengikuti klaim tengah attempt (issue 2929)`() {
        // Registrasi nama awal saja membuat gerbang anti-tabrakan
        // buta terhadap nama efektif hasil klaim: cancel + remove +
        // tambah ulang nama klaim selagi job lama unwind berbagi
        // satu .part. Klaim, settle, dan publish wajib mendaftarkan
        // nama efektifnya; pencabutan di invokeOnCompletion wajib
        // utuh per pemilik job, bukan berpasangan nilai nama awal.
        val src = stripNonCode(engineSource())
        assertGateInside(
            src,
            "fun claimUniqueFileName(",
            "registerAttemptFileName(itemId, resolved)"
        )
        assertGateInside(
            src,
            "fun settleClaimedFileName(",
            "registerAttemptFileName(itemId, settled)"
        )
        assertGateInside(
            src,
            "fun publishCommitOrganize(",
            "registerAttemptFileName(item.id, finalName)"
        )
        assertGateInside(
            src,
            "fun launchItem(",
            "if (jobs.remove(item.id, job))"
        )
        assertFalse(
            "pencabutan registrasi berpasangan nama awal tak boleh kembali",
            src.contains("attemptFileNames.remove(item.id, fresh.fileName)")
        )
    }

    @Test
    fun `pencabutan registrasi nama memeriksa identitas instance (issue 2985)`() {
        // Handler completion tak memegang synchronized(jobs):
        // attempt baru id yang sama bisa memasang registrasinya di
        // antara jobs.remove handler lama dan pencabutan nama,
        // lalu remove buta atas kunci menghapus registrasi attempt
        // baru dan membuka gerbang anti-tabrakan partial. Remove
        // berpasangan-nilai himpunan pun tak cukup (himpunan
        // {nama} lama dan baru yang sama isinya dinilai equal):
        // pencabutan wajib memeriksa identitas instance yang
        // ditangkap saat launch, di bawah kunci pemasangnya.
        val src = stripNonCode(engineSource())
        assertGateInside(
            src,
            "fun launchItem(",
            "attemptFileNames[item.id] = attemptNames"
        )
        assertGateInside(
            src,
            "fun launchItem(",
            "if (attemptFileNames[item.id] === attemptNames)"
        )
        assertFalse(
            "pencabutan registrasi berpasangan nilai himpunan tak boleh dipakai",
            src.contains("attemptFileNames.remove(item.id, attemptNames)")
        )
    }

    @Test
    fun `cek ruang tujuan runSingle sebelum partial dipotong (issue 2987)`() {
        // Server mengabaikan Range (200): partial resume wajib
        // dipotong untuk unduh ulang penuh, tetapi hanya SESUDAH
        // cek ruang tujuan lolos. Urutan lama memotong lebih dulu,
        // jadi vonis "Not enough storage" membuang progres resume
        // permanen padahal attempt tak menulis satu byte pun.
        val src = stripNonCode(engineSource())
        val decl = src.indexOf("fun runSingle(")
        assertTrue("deklarasi fun runSingle( tidak ditemukan", decl >= 0)
        val body = src.substring(decl, bodyEnd(src, decl))
        val spaceCheck = body.indexOf("saver.destinationFreeBytes(item.folderPath)")
        val truncate = body.indexOf("openPartNoFollowOutput(partialFile, false)")
        assertTrue("cek ruang tujuan tidak ditemukan", spaceCheck >= 0)
        assertTrue("pemotongan partial tidak ditemukan", truncate >= 0)
        assertTrue(
            "partial wajib dipotong sesudah cek ruang tujuan lolos",
            truncate > spaceCheck
        )
    }

    @Test
    fun `sidecar identitas adaptif ditulis sesudah temp dipotong (issue 2946)`() {
        // Urutan di downloadAdaptiveFile wajib: buka output (FRESH
        // memotong temp lama) -> tulis sidecar identitas -> baca
        // byte pertama. Sidecar sebelum bukaan meninggalkan
        // identitas baru di atas byte lama bila proses mati di
        // jendela di antaranya.
        val src = stripNonCode(engineSource())
        val decl = src.indexOf("fun downloadAdaptiveFile(")
        assertTrue("deklarasi fun downloadAdaptiveFile( tidak ditemukan", decl >= 0)
        val body = src.substring(decl, bodyEnd(src, decl))
        val open = body.indexOf("openPartNoFollowOutput(target, append)")
        val sidecar = body.indexOf("identityFile.writeText(")
        val firstRead = body.indexOf("input.read(buffer)")
        assertTrue("bukaan output adaptif tidak ditemukan", open >= 0)
        assertTrue("tulis sidecar identitas tidak ditemukan", sidecar >= 0)
        assertTrue("baca byte pertama adaptif tidak ditemukan", firstRead >= 0)
        assertTrue(
            "sidecar identitas wajib ditulis sesudah temp dibuka/dipotong",
            sidecar > open
        )
        assertTrue(
            "sidecar identitas wajib ditulis sebelum byte pertama dibaca",
            sidecar < firstRead
        )
    }

    @Test
    fun `sidecar identitas adaptif dibuang sesudah publish (issue 2947)`() {
        val src = stripNonCode(engineSource())
        assertGateInside(
            src,
            "fun downloadAdaptiveMuxed(",
            "videoMp4.name +"
        )
        assertGateInside(
            src,
            "fun downloadAdaptiveMuxed(",
            "audioM4a.name +"
        )
    }
}
