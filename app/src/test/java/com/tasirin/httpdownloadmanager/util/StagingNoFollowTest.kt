package com.tasirin.httpdownloadmanager.util

import com.tasirin.httpdownloadmanager.SourceLocator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Pengunci call-site staging `.part` tanpa-follow-symlink (issue #1892).
 *
 * Ketiga bukaan staging di `FileSaver` memakai `staging.outputStream()`
 * polos — `FileOutputStream` mengikuti symlink, sehingga symlink yang
 * ditanam di antara klaim `createNewFile` (`uniqueTargetFile`) dan
 * bukaan itu membuat byte unduhan/upload ditulis mengikuti tautan ke
 * luar folder tujuan. Salinan fallback ke target sudah memakai
 * `openNoFollowOutput` sejak #1640, tetapi helper itu memakai
 * `O_CREAT|O_EXCL` dan tak bisa dipakai di sini: klaim staging sudah
 * ada (kosong), jadi `O_EXCL` selalu gagal `EEXIST`.
 *
 * Yang dikunci di sini adalah WIRING-nya: ketiga situs staging harus
 * membuka lewat `openClaimedNoFollowOutput` (`O_WRONLY|O_NOFOLLOW|O_TRUNC`,
 * tanpa `O_CREAT|O_EXCL` — penolakan symlink atomik di `open`, klaim
 * tetap berlaku tanpa jendela hapus-buka-ulang; `O_TRUNC` memotong
 * byte asing yang sempat ditanam aplikasi lain ke klaim kosong di
 * folder bersama, issue #2038). `Os.open` adalah stub
 * di unit test JVM, jadi perilaku `open` itu sendiri tidak bisa
 * dieksekusi di sini — yang dijaga adalah posisi dan bentuk
 * pemakaiannya di sumber, mengikuti preseden
 * `Issue1733CallSiteLocksTest`.
 */
class StagingNoFollowTest {

    private fun source(rel: String): String {
        val found = SourceLocator.findSource(rel)
        assertTrue(
            "$rel tidak ditemukan (user.dir=" + System.getProperty("user.dir") + ")",
            found != null
        )
        return found!!.readText()
    }

    /** Buang komentar + literal string/char: komentar di call-site
     *  menyebut nama helper sehingga hitungan mentah bohong.
     *  (Salinan penstrip `Issue1733CallSiteLocksTest`.) */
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
                    while (i < n && !(src[i] == '"' && i + 2 < n && src[i + 1] == '"' && src[i + 2] == '"')) i++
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

    private fun bodyOf(src: String, funAnchor: String): String {
        val decl = src.indexOf(funAnchor)
        assertTrue("deklarasi $funAnchor tidak ditemukan", decl >= 0)
        val open = src.indexOf('{', decl)
        assertTrue("badan $funAnchor tidak ditemukan", open >= 0)
        var depth = 0
        var i = open
        while (i < src.length) {
            when (src[i]) {
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) return src.substring(open, i + 1)
                }
            }
            i++
        }
        fail("kurung kurawal $funAnchor tak seimbang")
        error("unreachable")
    }

    private fun countOccurrences(src: String, needle: String): Int {
        var count = 0
        var i = src.indexOf(needle)
        while (i >= 0) {
            count++
            i = src.indexOf(needle, i + needle.length)
        }
        return count
    }

    private fun fileSaverStripped(): String {
        val rel = "src/main/java/com/tasirin/httpdownloadmanager/util/FileSaver.kt"
        return stripNonCode(source(rel))
    }

    @Test
    fun `writePlainFileStaged membuka staging tanpa mengikuti symlink`() {
        val body = bodyOf(fileSaverStripped(), "fun writePlainFileStaged(")
        assertEquals(
            "writePlainFileStaged tak boleh membuka staging dengan outputStream polos",
            0, countOccurrences(body, "staging.outputStream()")
        )
        assertEquals(
            "writePlainFileStaged harus membuka staging tepat sekali lewat openClaimedNoFollowOutput",
            1, countOccurrences(body, "openClaimedNoFollowOutput(staging)")
        )
    }

    @Test
    fun `publishFileIntoDir membuka staging tanpa mengikuti symlink di kedua cabang`() {
        val body = bodyOf(fileSaverStripped(), "fun publishFileIntoDir(")
        assertEquals(
            "publishFileIntoDir tak boleh membuka staging dengan outputStream polos",
            0, countOccurrences(body, "staging.outputStream()")
        )
        assertEquals(
            "publishFileIntoDir harus membuka staging lewat openClaimedNoFollowOutput di kedua cabang",
            2, countOccurrences(body, "openClaimedNoFollowOutput(staging)")
        )
    }

    @Test
    fun `openClaimedNoFollowOutput memakai O_NOFOLLOW dan O_TRUNC tanpa O_CREAT dan tanpa O_EXCL`() {
        val body = bodyOf(fileSaverStripped(), "fun openClaimedNoFollowOutput(")
        assertTrue(
            "openClaimedNoFollowOutput harus membuka lewat Os.open",
            body.contains("Os.open(")
        )
        assertTrue(
            "openClaimedNoFollowOutput harus memakai O_NOFOLLOW",
            body.contains("O_NOFOLLOW")
        )
        assertTrue(
            "openClaimedNoFollowOutput harus memakai O_TRUNC (issue #2038: ekor sampah di klaim bersama dipotong saat buka)",
            body.contains("O_TRUNC")
        )
        assertEquals(
            "openClaimedNoFollowOutput tak boleh memakai O_EXCL (klaim staging sudah ada)",
            0, countOccurrences(body, "O_EXCL")
        )
        assertEquals(
            "openClaimedNoFollowOutput tak boleh memakai O_CREAT (klaim staging sudah ada)",
            0, countOccurrences(body, "O_CREAT")
        )
    }

    @Test
    fun `salinan fallback ke target tetap memakai openNoFollowOutput`() {
        // Salinan jalan terakhir #1640 tidak disentuh perbaikan ini —
        // kuncinya di sini agar tetap no-follow bila seseorang
        // menyentuh publishFileIntoDir kelak.
        val body = bodyOf(fileSaverStripped(), "fun publishFileIntoDir(")
        assertEquals(
            "salinan fallback publishFileIntoDir harus tetap membuka target lewat openNoFollowOutput",
            2, countOccurrences(body, "openNoFollowOutput(target)")
        )
    }

    @Test
    fun `kegagalan tengah tulis writer sekali-pakai tak ditelan jadi null`() {
        // Issue #2429.
        val stripped = fileSaverStripped()
        val treeStart = stripped.indexOf("fun writeCustomFolderTree(")
        val tree = stripped.substring(treeStart, stripped.indexOf("fun writeCustomFolderDirect(", treeStart))
        assertTrue(
            "writeCustomFolderTree harus melempar ulang sebab asli sesudah writer terkonsumsi",
            tree.contains("if (writerConsumed(writer)) throw e")
        )
        val chain = bodyOf(fileSaverStripped(), "fun writeSecondaryVolume(")
        assertTrue(
            "rantai sekunder harus berhenti dengan sebab asli sesudah writer terkonsumsi",
            chain.contains("if (writerConsumed(writer))")
        )
        assertTrue(
            "rantai sekunder harus mencoba rute berikut bila writer belum terkonsumsi",
            chain.contains("for ((routeName, route) in routes)")
        )
        val save = bodyOf(fileSaverStripped(), "fun saveStream(")
        assertTrue(
            "saveStream harus membungkus writer dengan pelacak sekali-pakai",
            save.contains("TrackedWriter(writerMentah)")
        )
        // Issue #2536: folder teks/publik gagal sebelum writer
        // terkonsumsi jatuh ke kaskade berikut.
        assertTrue(save.contains("if (writerConsumed(writer)) throw e"))
        val pub = bodyOf(fileSaverStripped(), "fun writePublicDir(")
        assertTrue(pub.contains("if (writerConsumed(writer)) throw e"))
    }

    @Test
    fun `folder tujuan baru di SSD memakai folder aplikasi dan ESP membuat subfolder`() {
        // Issue #2431.
        val resolve = bodyOf(fileSaverStripped(), "fun resolvePartialDir(")
        assertTrue(
            "preparedWriteDir gagal untuk folder baru harus jatuh ke folder aplikasi SSD",
            resolve.contains("secondaryAppPartialDir(destPath, create = true)")
        )
        // Issue #2580: varian baca-saja mencerminkan cabang tulis --
        // validatedWriteDir gagal + gerbang rantai sekunder lolos =
        // folder aplikasi SSD, bukan langsung internal. Tiga situs
        // create=false: cermin itu, cabang tak-bisa-tulis, dan
        // kelengketan folder aplikasi.
        assertEquals(
            3, countOccurrences(resolve, "secondaryAppPartialDir(destPath, create = false)")
        )
        // Issue #2622: varian baca-saja folder aplikasi tak lagi
        // menuntut foldernya sudah ada (unduhan pertama ke SSD
        // dinilai di volume SSD), tetapi komponen yang sudah ada
        // tetap divonis symlink/berkas penghalang.
        val appDir = bodyOf(fileSaverStripped(), "fun secondaryAppPartialDir(")
        assertTrue(
            "baca-saja tak boleh menolak folder aplikasi yang belum ada",
            !appDir.contains("if (!dir.isDirectory) return null")
        )
        assertTrue(
            "komponen symlink tertanam tetap menolak varian baca-saja",
            appDir.contains("if (isPlantedSymlink(current)) return null")
        )
        assertTrue(
            "komponen berkas penghalang tetap menolak varian baca-saja",
            appDir.contains("if (current.exists() && !current.isDirectory) return null")
        )
        val esp = bodyOf(fileSaverStripped(), "fun writeViaExternalStorageProvider(")
        assertTrue(
            "ESP harus membuat direktori antara yang belum ada",
            esp.contains("tree.createDirectory(segment)")
        )
    }

    @Test
    fun `sukses rantai sekunder tak masuk buffer diagnostik bukti`() {
        // Issue #2435.
        val chain = bodyOf(fileSaverStripped(), "fun writeSecondaryVolume(")
        assertTrue(chain.contains("secondaryChainFolder(folderPath)"))
        assertEquals(
            "buffer diagnostik hanya untuk gagal tengah tulis, rute menolak, dan penolakan total",
            3, countOccurrences(chain, "noteSecondaryDiagnostic(")
        )
        assertTrue(
            "sukses hanya log realtime",
            chain.contains("App.logEvent(")
        )
        // Issue #2683: redaksi di sumber -- buffer + log realtime
        // menerima bentuk tersamar, baris sukses ikut diredaksi,
        // dan pesan eksepsi mentah tak dicatat.
        val note = bodyOf(
            fileSaverStripped(), "fun noteSecondaryDiagnostic("
        )
        assertTrue(note.contains("val safe = redactDiagnosticText(message)"))
        assertTrue(note.contains("secondaryDiagnostics += safe"))
        assertTrue(!note.contains("secondaryDiagnostics += message"))
        assertTrue(chain.contains("redactDiagnosticText("))
        assertTrue(!chain.contains("e.message"))
    }

    @Test
    fun `nama unik dokumen dan MediaStore tak percaya provider membabi buta`() {
        // Issue #2441.
        val claim = bodyOf(fileSaverStripped(), "fun claimCustomDoc(")
        assertTrue(claim.contains("avoidNames = rejected"))
        // Issue #2530: vonis bersama gagal-tertutup, staging ikut.
        assertTrue(claim.contains("claimedDocName("))
        assertTrue(claim.contains("created.isFile"))
        val stage = bodyOf(fileSaverStripped(), "fun stageIntoDoc(")
        assertTrue(stage.contains("stagingDoc.name"))
        assertTrue(stage.contains("claimedDocName("))
        assertTrue(stage.contains("created.isFile"))
        val unique = bodyOf(fileSaverStripped(), "fun uniqueMediaStoreName(")
        assertTrue(unique.contains("getOrElse"))
        // Issue #2573: kursor null kueri DATA rute SSD adalah
        // kegagalan kueri (queryFailed -> rute ditolak), bukan
        // vonis nama bebas.
        val data = bodyOf(fileSaverStripped(), "fun writeViaMediaStoreData(")
        assertTrue(data.contains("?: throw IOException("))
        assertTrue(!data.contains("?.use { it.moveToFirst() } ?: false"))
    }

    @Test
    fun `cabang gagal rename organize dan staging SAF tak melupakan klaim tanpa bukti hapus`() {
        // Issue #2575: hapus yang gagal wajib meninggalkan catatan
        // klaim agar sapuan berbasis klaim tetap menjangkau yatimnya.
        // Tiga situs per fungsi sejak issue #2682: cabang gagal
        // catat klaim ikut penjaga bukti-hapus yang sama dengan
        // cabang pasca-cek induk dan cabang rename gagal.
        val rename = bodyOf(fileSaverStripped(), "fun rename(item:")
        assertEquals(
            3, countOccurrences(rename, "claimForgetAllowed(false, target.exists())")
        )
        val organize = bodyOf(fileSaverStripped(), "fun organizeByType(")
        assertEquals(
            3, countOccurrences(organize, "claimForgetAllowed(false, target.exists())")
        )
        val custom = bodyOf(fileSaverStripped(), "fun writeCustomFolderTree(")
        assertTrue(custom.contains("r.doc.exists()"))
        // Issue #2624: saudara kembarnya copyToStagingDoc
        // (publish/move/organize) wajib pola yang sama -- lupakan
        // klaim hanya sesudah dokumen terbukti hilang.
        val copy = bodyOf(fileSaverStripped(), "fun copyToStagingDoc(")
        assertTrue(copy.contains("r.doc.exists()"))
        assertTrue(copy.contains("forgetExternalStagingClaim("))
        // Issue #2685: kunci klaim dibawa RenameFailed dari
        // stageIntoDoc; kedua pemanggil tak membaca ulang
        // doc.name tanpa penjaga untuk menurunkan kuncinya.
        assertTrue(copy.contains("r.stagingKey"))
        assertTrue(!copy.contains("r.doc.name"))
        assertTrue(custom.contains("r.stagingKey"))
        assertTrue(!custom.contains("val stagingName = r.doc.name"))
        val stage = bodyOf(fileSaverStripped(), "fun stageIntoDoc(")
        assertTrue(
            stage.contains("RenameFailed(stagingDoc, stagingKey)")
        )
    }

    @Test
    fun `rename SAF menahan kunci nama melewati renameDocument`() {
        // Issue #2577: cek nama unik dan renameDocument wajib satu
        // kunci; urutan di sumber: synchronized -> uniqueDocumentName
        // -> renameDocument, tanpa pelepasan kunci di antaranya
        // (blok synchronized yang sama menampung ketiganya).
        val rename = bodyOf(fileSaverStripped(), "fun rename(item:")
        val lockAt = rename.indexOf("synchronized(mergeLockFor(FileNames.safe(clean)))")
        val uniqueAt = rename.indexOf("uniqueDocumentName(it, clean)")
        val renameAt = rename.indexOf("DocumentsContract.renameDocument(")
        assertTrue(lockAt >= 0 && uniqueAt > lockAt && renameAt > uniqueAt)
        assertTrue(rename.contains("val renamed = synchronized("))
    }

    @Test
    fun `hasil ESP dan MediaStore DATA membaca balik nama aktual provider`() {
        // Issue #2443.
        val esp = bodyOf(fileSaverStripped(), "fun writeViaExternalStorageProvider(")
        assertTrue(esp.contains("fromSingleUri"))
        // Issue #2626: pesan diagnostik ESP menyamarkan volume dan
        // docId di sumbernya, bukan mengandalkan redaksi teks bebas.
        assertTrue(esp.contains("val safeVolume = redactDiagnosticVolume(volume)"))
        assertTrue(esp.contains("val safeDocId = redactDiagnosticDocId(docId)"))
        val data = bodyOf(fileSaverStripped(), "fun writeViaMediaStoreData(")
        assertTrue(data.contains("DISPLAY_NAME"))
        assertTrue(data.contains("actualData"))
        // Issue #2532: rute MediaStore biasa + rename/organize +
        // staging SAF membaca nama aktual, bukan nama diminta.
        val save = bodyOf(fileSaverStripped(), "fun saveToMediaStore(")
        assertTrue(save.contains("mediaStoreActualName(uri, unique)"))
        val rename = bodyOf(fileSaverStripped(), "fun rename(item:")
        assertTrue(rename.contains("mediaStoreActualName(uri, finalName)"))
        val organize = bodyOf(fileSaverStripped(), "fun organizeByType(")
        assertTrue(organize.contains("mediaStoreActualName(uri, unique)"))
        val stage = bodyOf(fileSaverStripped(), "fun stageIntoDoc(")
        assertTrue(stage.contains("DocumentsContract.renameDocument("))
        assertTrue(!stage.contains("tree.findFile(unique)"))
    }

    @Test
    fun `seluruh FileSaver tak lagi membuka staging dot-part dengan outputStream polos`() {
        assertEquals(
            "tak boleh ada sisa staging.outputStream() di FileSaver",
            0, countOccurrences(fileSaverStripped(), "staging.outputStream()")
        )
    }
}
