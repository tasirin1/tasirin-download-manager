package com.tasirin.httpdownloadmanager.remote

import com.tasirin.httpdownloadmanager.SourceLocator
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Pengunci call-site jendela penukaran induk (issue #2078).
 *
 * `O_NOFOLLOW` di `openNoFollowInput` hanya menolak symlink pada komponen
 * AKHIR path — induk yang ditukar symlink di antara vonis kanonik dan
 * pemakaian path tetap diikuti kernel ke folder korban. Pola penjaga yang
 * benar sudah ada di repo (`FileSaver.uniqueTargetFile`, #2006):
 * tangkap kanonikal induk tepercaya sebelum jendela, verifikasi ulang
 * dengan `dirStillCanonical` tepat sebelum/sesudah operasi yang memakai
 * path — dan kini dipakai di semua situs server yang disebut issue:
 * `claimFileTarget`/`moveMediaToFile`, `fsActionFiles` (delete/rename/
 * move), serta `serveFile`/`serveMedia`/`serveShare`/`openAllowedPartial`.
 *
 * Yang dikunci di sini adalah WIRING-nya (posisi dan urutan pemakaian di
 * sumber), mengikuti preseden `MoveMediaNoFollowTest` (#1942): balapan
 * itu sendiri butuh probe di perangkat, bukan unit test JVM.
 */
class ParentSwapServerTest {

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
     *  (Salinan penstrip `StagingNoFollowTest`.) */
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

    private fun serverStripped(): String {
        val rel = "src/main/java/com/tasirin/httpdownloadmanager/remote/HttpControlServer.kt"
        return stripNonCode(source(rel))
    }

    /** Verifikasi sesudah open harus ada di tiap jalur serve: kanonikal
     *  induk ditangkap sebelum open, dicek ulang sesudah open, dan
     *  stream ditutup bila induk berubah. */
    private fun assertServeRechecksParent(funAnchor: String) {
        val body = bodyOf(serverStripped(), funAnchor)
        val openAt = body.indexOf("openNoFollowInput(")
        assertTrue("$funAnchor harus membuka lewat openNoFollowInput", openAt >= 0)
        val checkAt = body.indexOf("dirStillCanonical(parent, parentCanon)")
        assertTrue("$funAnchor harus memeriksa ulang kanonikal induk sesudah open", checkAt >= 0)
        assertTrue(
            "$funAnchor harus memeriksa ulang sesudah open, bukan sebelumnya",
            checkAt > openAt
        )
        assertTrue(
            "$funAnchor harus menutup stream bila induk berubah",
            body.indexOf("close()", checkAt) >= 0
        )
    }

    @Test
    fun `claimFileTarget memverifikasi kanonikal induk sebelum dan sesudah klaim`() {
        assertTrue(
            "claimFileTarget harus menerima patokan kanonikal tepercaya dari pemanggil",
            serverStripped().contains(
                "fun claimFileTarget(dir: File, fileName: String, trustedParentCanon: String? = null)"
            )
        )
        val body = bodyOf(serverStripped(), "fun claimFileTarget(")
        assertTrue(
            "claimFileTarget harus gagal cepat bila induk sudah tertukar sebelum klaim",
            body.contains("dirStillCanonical(dir, expectedParent)")
        )
        assertTrue(
            "klaim yang mendarat di folder korban harus dibuang sebelum dipakai",
            body.contains("candidate.delete()")
        )
        val createAt = body.indexOf("createNewFile()")
        // claimFileTarget memakai teks yang sama dua kali: gagal-cepat
        // pra-klaim SEBELUM createNewFile dan verifikasi pasca-klaim
        // SESUDAHNYA — indexOf polos menemukan yang pertama (pra-klaim),
        // jadi pencarian verifikasi pasca-klaim wajib mulai dari createAt.
        val verifyAt = body.indexOf("dirStillCanonical(dir, expectedParent)", createAt)
        assertTrue(
            "verifikasi pasca-klaim harus berdiri sesudah createNewFile",
            verifyAt >= 0 && createAt >= 0 && verifyAt > createAt
        )
    }

    @Test
    fun `moveMediaToFile menangkap kanonikal tujuan sebelum query IPC dan memeriksanya sebelum tulis`() {
        val body = bodyOf(serverStripped(), "fun moveMediaToFile(")
        val captureAt = body.indexOf("trustedDirCanon")
        val ipcAt = body.indexOf("mediaStoreName(uri)")
        assertTrue("moveMediaToFile harus menangkap kanonikal tujuan", captureAt >= 0)
        assertTrue("moveMediaToFile harus memakai query IPC mediaStoreName", ipcAt >= 0)
        assertTrue(
            "kanonikal tujuan harus ditangkap SEBELUM query IPC, bukan sesudahnya",
            captureAt < ipcAt
        )
        assertTrue(
            "kanonikal tepercaya harus diteruskan ke claimFileTarget",
            body.contains("claimFileTarget(dir, FileNames.safe(sourceName), trustedDirCanon)")
        )
        val recheckAt = body.indexOf("dirStillCanonical(dir, trustedDirCanon)")
        val openAt = body.indexOf("openClaimedNoFollowOutput(claimed)")
        assertTrue("moveMediaToFile harus memeriksa ulang induk sebelum bukaan tulis", recheckAt >= 0)
        assertTrue(
            "pemeriksaan ulang harus berdiri sebelum openClaimedNoFollowOutput",
            openAt >= 0 && recheckAt < openAt
        )
    }

    @Test
    fun `moveFileToMediaStore menangkap kanonikal induk sebelum klaim IPC dan memeriksanya sebelum salin dan hapus`() {
        val body = bodyOf(serverStripped(), "fun moveFileToMediaStore(")
        val captureAt = body.indexOf("parentCanon")
        val claimAt = body.indexOf("withMediaStoreClaimLock(file.name)")
        assertTrue("moveFileToMediaStore harus menangkap kanonikal induk", captureAt >= 0)
        assertTrue("moveFileToMediaStore harus memakai kunci klaim MediaStore", claimAt >= 0)
        assertTrue(
            "kanonikal induk harus ditangkap SEBELUM klaim-nama + insert (issue #2126)",
            captureAt < claimAt
        )
        assertTrue(
            "induk harus diperiksa ulang sebelum salin dan sebelum hapus sumber (issue #2126)",
            countOccurrences(body, "dirStillCanonical(parent, parentCanon)") >= 2
        )
        val copyAt = body.indexOf("openNoFollowInput(file)")
        val firstRecheckAt = body.indexOf("dirStillCanonical(parent, parentCanon)")
        assertTrue(
            "pemeriksaan ulang pertama harus berdiri sebelum salin",
            firstRecheckAt >= 0 && copyAt >= 0 && firstRecheckAt < copyAt
        )
        val deleteAt = body.indexOf("file.delete()")
        val secondRecheckAt = body.indexOf("dirStillCanonical(parent, parentCanon)", copyAt)
        assertTrue(
            "pemeriksaan ulang kedua harus berdiri sesudah salin dan sebelum file.delete()",
            secondRecheckAt >= 0 && deleteAt >= 0 && secondRecheckAt < deleteAt
        )
        assertTrue(
            "salin + hapus sumber harus berada di dalam gerbang aksi FS server (issue #2126)",
            body.contains("synchronized(fsModifyGate)")
        )
    }

    @Test
    fun `serveFile memeriksa ulang kanonikal induk sesudah open`() {
        assertServeRechecksParent("fun serveFile(")
    }

    @Test
    fun `serveMedia memeriksa ulang kanonikal induk sesudah open`() {
        assertServeRechecksParent("fun serveMedia(")
    }

    @Test
    fun `serveShare memeriksa ulang kanonikal induk sesudah open`() {
        assertServeRechecksParent("fun serveShare(")
    }

    @Test
    fun `serveShare mengikat cap isi ke FD yang dibuka bukan path`() {
        // Issue #2949: cek cap di path sebelum open adalah
        // cek-lalu-open -- rename di jendelanya menyajikan isi
        // baru lewat tautan lama. Cap wajib diverifikasi dari
        // fstat FD sesudah open (berkas path maupun AFD
        // contentUri), dan cap pembuatan dari satu stat.
        val body = bodyOf(serverStripped(), "fun serveShare(")
        val openAt = body.indexOf("openNoFollowInput(file)")
        val fdAt = body.indexOf("shareStampForFd(openedFile.fd)")
        assertTrue("serveShare harus membuka berkas dulu", openAt >= 0)
        assertTrue(
            "cap berkas harus diverifikasi dari FD sesudah open",
            fdAt > openAt
        )
        assertTrue(
            "serveShare tak boleh mengecek cap path sebelum open",
            !body.contains("shareStampFor(file)")
        )
        val afdAt = body.indexOf("openAssetFileDescriptor(uri")
        val uriFdAt = body.indexOf("shareStampForFd(it.fileDescriptor)")
        assertTrue(
            "contentUri harus membuka AFD sebelum verifikasi cap",
            afdAt >= 0 && uriFdAt > afdAt
        )
        val stampBody = bodyOf(serverStripped(), "fun shareStampForFd(")
        assertTrue(
            "shareStampForFd harus fstat FD yang dibuka",
            stampBody.contains("Os.fstat(fd)")
        )
        assertTrue(
            "shareStampForFd harus menolak FD bukan berkas reguler",
            stampBody.contains("S_ISREG(stat.st_mode)")
        )
        val fromStat = bodyOf(serverStripped(), "fun shareStampFromStat(")
        assertTrue(
            "cap harus seluruhnya dari satu stat",
            fromStat.contains("stat.st_ino") &&
                fromStat.contains("stat.st_size")
        )
    }

    @Test
    fun `openAllowedPartial memeriksa ulang kanonikal induk sesudah open`() {
        assertServeRechecksParent("fun openAllowedPartial(")
    }

    @Test
    fun `fsActionFiles memeriksa ulang kanonikal sebelum hapus pindah rename dan mkdir`() {
        val body = bodyOf(serverStripped(), "fun fsActionFiles(")
        assertTrue(
            "fsActionFiles harus memakai dirStillCanonical di tiap cabang",
            countOccurrences(body, "dirStillCanonical(") >= 8
        )
        val firstCheck = body.indexOf("dirStillCanonical(")
        // Hapus/salin terverifikasi per-anak (issue #2109): rekursi
        // polos deleteRecursively/copyRecursively mengikuti symlink
        // anak yang ditukar di antara pra-cek dan operasi, jadi tak
        // boleh lagi dipakai di fungsi ini.
        assertTrue(
            "fsActionFiles tak boleh lagi memakai deleteRecursively polos",
            !body.contains("deleteRecursively()")
        )
        assertTrue(
            "fsActionFiles tak boleh lagi memakai copyRecursively polos",
            !body.contains("copyRecursively(")
        )
        val deleteAt = body.indexOf("ServerSecurity.deleteTreeVerified(")
        assertTrue(
            "cabang delete harus menghapus lewat deleteTreeVerified",
            deleteAt >= 0
        )
        assertTrue(
            "verifikasi ulang harus berdiri sebelum deleteTreeVerified",
            firstCheck >= 0 && deleteAt >= 0 && firstCheck < deleteAt
        )
        assertTrue(
            "fallback salin move harus menyalin lewat copyTreeVerified",
            body.contains("ServerSecurity.copyTreeVerified(")
        )
        assertTrue(
            "salin terverifikasi harus memakai penyalin tanpa-follow",
            body.contains("::copyFileNoFollow")
        )
        assertTrue(
            "pembersih target salin gagal harus memakai deleteTreeVerified",
            countOccurrences(body, "ServerSecurity.deleteTreeVerified(") >= 2
        )
        assertTrue(
            "cabang move harus memeriksa ulang induk sumber dan tujuan",
            body.contains("dirStillCanonical(destDir, destCanon)")
        )
        assertTrue(
            "cabang move dan rename harus memeriksa ulang induk sumber",
            body.contains("dirStillCanonical(parent, parentCanon)")
        )
        // Jalur cepat kini lewat renameRegularFile (penjaga symlink
        // berkas tunggal), bukan renameTo langsung — urutan yang
        // dikunci tetap: verifikasi ulang induk sebelum rename.
        val renameAt = body.indexOf("renameRegularFile(file, target)")
        assertTrue(
            "verifikasi ulang harus berdiri sebelum renameRegularFile",
            renameAt >= 0 && firstCheck < renameAt
        )
    }

    /** Cabang mkdir + rantai tujuan moveMediaToFile (issue
     *  #3054): mkdir hanya membuat satu folder di folder aktif
     *  yang sudah ada, dan pembuatan rantai berjalan per
     *  komponen lewat createDirChainVerified -- induk
     *  diverifikasi ulang sebelum tiap mkdir satu tingkat,
     *  kanonikal hasil wajib persis harapan, kegagalan
     *  membersihkan komponen buatan sendiri terbalik. mkdirs()
     *  polos tak boleh tersisa di kedua situs. Balapan itu
     *  sendiri butuh probe di perangkat, bukan unit test JVM;
     *  algoritmanya dibuktikan port-3054-mkdir-chain.py. */
    @Test
    fun `mkdir dan moveMedia membuat direktori per komponen terverifikasi`() {
        val body = bodyOf(serverStripped(), "fun fsActionFiles(")
        assertTrue(
            "fsActionFiles tak boleh memakai mkdirs() polos",
            !body.contains("mkdirs()")
        )
        val createAt = body.indexOf("createDirChainVerified(target)")
        assertTrue("cabang mkdir harus memakai createDirChainVerified", createAt >= 0)
        val branchAt = body.lastIndexOf("\"\" -> {", createAt)
        assertTrue("cabang mkdir harus berbentuk blok when", branchAt >= 0)
        val elseAt = body.indexOf("else -> false", createAt)
        assertTrue("cabang else harus mengikuti cabang mkdir", elseAt >= 0)
        val mkdirBranch = body.substring(branchAt, elseAt)
        assertTrue(
            "cabang mkdir harus berjalan di dalam fsModifyGate",
            mkdirBranch.contains("synchronized(fsModifyGate)")
        )
        val existsAt = mkdirBranch.indexOf("file.isDirectory")
        val createInBranch = mkdirBranch.indexOf("createDirChainVerified(target)")
        assertTrue(
            "path mkdir wajib direktori yang sudah ada sebelum membuat",
            existsAt >= 0 && createInBranch > existsAt
        )
        val helper = bodyOf(serverStripped(), "fun createDirChainVerified(")
        assertTrue(
            "helper harus membuat satu tingkat per komponen",
            helper.contains("component.mkdir()")
        )
        assertTrue(
            "helper tak boleh memakai mkdirs() polos",
            !helper.contains("mkdirs()")
        )
        val recheckAt =
            helper.indexOf("dirStillCanonical(parent, expectedParentCanon)")
        val mkdirAt = helper.indexOf("component.mkdir()")
        assertTrue(
            "induk wajib diverifikasi ulang sebelum mkdir komponen",
            recheckAt >= 0 && mkdirAt > recheckAt
        )
        assertTrue(
            "kanonikal hasil wajib persis harapan per komponen",
            helper.contains("canon != expected")
        )
        assertTrue(
            "kegagalan wajib membersihkan komponen buatan sendiri terbalik",
            helper.contains("created.asReversed()")
        )
        val moveBody = bodyOf(serverStripped(), "fun moveMediaToFile(")
        assertTrue(
            "moveMediaToFile harus membuat rantai tujuan terverifikasi",
            moveBody.contains("createDirChainVerified(dir)")
        )
        assertTrue(
            "moveMediaToFile tak boleh memakai mkdirs() polos",
            !moveBody.contains("mkdirs()")
        )
    }

    @Test
    fun `HttpControlServer mengimpor dirStillCanonical dari util`() {
        assertTrue(
            "HttpControlServer harus mengimpor dirStillCanonical",
            serverStripped().contains(
                "import com.tasirin.httpdownloadmanager.util.dirStillCanonical"
            )
        )
    }
}
