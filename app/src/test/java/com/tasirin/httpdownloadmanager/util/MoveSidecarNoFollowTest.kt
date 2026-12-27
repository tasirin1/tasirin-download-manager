package com.tasirin.httpdownloadmanager.util

import com.tasirin.httpdownloadmanager.SourceLocator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Pengunci call-site salinan sidecar move() tanpa-follow-symlink dan
 * berbatas (issue #2008, residu #1953).
 *
 * Sumber utama move() sudah dibuka lewat `openNoFollowInput` sejak
 * #1953, tetapi salinan sidecar (`.sha256`/`.sha1`/`.md5`) masih
 * memakai `side.inputStream()` polos — mengikuti symlink — dan
 * `copyTo` tanpa batas. Satu-satunya penahan adalah cek `length()`
 * SEBELUM bukaan, yang juga mengikuti symlink: symlink sidecar yang
 * ditanam sesudah validasi menyalin isi berkas korban ke folder SAF
 * tujuan, dan berkas yang tumbuh di antaranya tersalin seluruhnya.
 *
 * Yang dikunci di sini adalah WIRING-nya: salinan sidecar harus
 * dibuka lewat `openNoFollowInput(side)` (O_RDONLY|O_NOFOLLOW
 * atomik — symlink membuat open GAGAL/ELOOP) dan dibaca berbatas
 * lewat `readBoundedInput` (paling banyak 8192 byte, pola #1642)
 * SEBELUM dokumen tujuan dibuat, lalu ditulis dari byte yang sudah
 * terbaca. `Os.open` adalah stub di unit test JVM, jadi perilaku
 * `open` itu sendiri tidak bisa dieksekusi di sini — yang dijaga
 * adalah posisi dan bentuk pemakaiannya di sumber, mengikuti
 * preseden `StagingNoFollowTest` (#1892).
 */
class MoveSidecarNoFollowTest {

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

    private fun moveBodyStripped(): String {
        val rel = "src/main/java/com/tasirin/httpdownloadmanager/util/FileSaver.kt"
        val body = bodyOf(stripNonCode(source(rel)), "fun move(")
        // Batasi ke blok salinan sidecar: dari loop ekstensi sampai
        // akhir blok `if (!srcPath.isNullOrEmpty())` — salinan sumber
        // utama di atasnya memakai openNoFollowInput juga, jadi
        // hitungan di seluruh badan move() bohong.
        val sidecarStart = body.indexOf("for (ext in listOf(")
        assertTrue("loop sidecar move() tidak ditemukan", sidecarStart >= 0)
        return body.substring(sidecarStart)
    }

    @Test
    fun `salinan sidecar move tidak boleh membuka side dengan inputStream polos`() {
        val sidecar = moveBodyStripped()
        assertEquals(
            "salinan sidecar tak boleh memakai side.inputStream() yang mengikuti symlink",
            0, countOccurrences(sidecar, "side.inputStream()")
        )
        assertEquals(
            "salinan sidecar tak boleh memakai copyTo tanpa batas",
            0, countOccurrences(sidecar, "copyTo(dst)")
        )
    }

    @Test
    fun `salinan sidecar move dibuka tanpa-follow dan dibaca berbatas sebelum dokumen dibuat`() {
        val sidecar = moveBodyStripped()
        assertEquals(
            "salinan sidecar harus dibuka tepat sekali lewat openNoFollowInput(side)",
            1, countOccurrences(sidecar, "openNoFollowInput(side)")
        )
        assertEquals(
            "salinan sidecar harus dibaca tepat sekali lewat readBoundedInput",
            1, countOccurrences(sidecar, "readBoundedInput(ins, SIDECAR_MAX_BYTES)")
        )
        // Urutan: baca berbatas dulu, dokumen tujuan dibuat sesudahnya —
        // sidecar symlink/lewat-batas tak pernah membuat dokumen.
        val buka = sidecar.indexOf("openNoFollowInput(side)")
        val buatDokumen = sidecar.indexOf("createFile(")
        assertTrue("createFile sidecar tidak ditemukan", buatDokumen >= 0)
        assertTrue(
            "sidecar harus dibaca sebelum dokumen tujuan dibuat",
            buka >= 0 && buka < buatDokumen
        )
        // Isi yang ditulis adalah byte hasil baca berbatas, bukan stream.
        assertTrue(
            "tujuan sidecar harus ditulis dari byte hasil baca berbatas",
            sidecar.contains("dst.write(bytes)")
        )
    }

    @Test
    fun `sidecar lewat batas saat dibaca dilewati seperti jumbo bukan gagal`() {
        val sidecar = moveBodyStripped()
        // Tiga penanda dilewati: tujuan tak terjangkau (issue
        // #2366), saringan length() di atas, dan cabang null dari
        // baca berbatas di bawah (TOCTOU).
        assertEquals(
            "sidecar yang dilewati harus dicatat di tiga tempat",
            3, countOccurrences(sidecar, "skippedSidecars.add(ext)")
        )
    }

    @Test
    fun `dokumen sidecar senama di tujuan hanya dibuang bila berkas`() {
        // Issue #3031: folder asing senama <nama>.sha256 tak boleh
        // terhapus rekursif; berkas yatim lewat deleteDocIfFile dan
        // folder membuat sidecar gagal, bukan sukses tersufiks.
        val sidecar = moveBodyStripped()
        assertEquals(
            "penghapusan dokumen senama harus lewat deleteDocIfFile",
            1, countOccurrences(sidecar, "deleteDocIfFile(existingSidecar)")
        )
        assertEquals(
            "tak boleh ada delete polos atas dokumen senama",
            0, countOccurrences(sidecar, "findFile(unique + ext)?.delete()")
        )
        assertTrue(
            "folder senama harus menggagalkan sidecar sebelum createFile",
            sidecar.indexOf("existingSidecar.isFile") >= 0 &&
                sidecar.indexOf("existingSidecar.isFile") <
                sidecar.indexOf("createFile(")
        )
    }
}
