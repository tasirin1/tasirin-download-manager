package com.tasirin.httpdownloadmanager.util

import com.tasirin.httpdownloadmanager.SourceLocator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Pengunci call-site perilaku Area A–E (issue #1733, X1).
 *
 * Predikat murni di balik keenam perilaku ini SUDAH terkunci di tes
 * masing-masing (`shouldSweepExternalStaging`, `shouldRunLowStorageCleanup`,
 * `publicFinishedTitleRes/TextRes`, `shouldLogServeCrash`,
 * `mediaReadPermissionForSdk`, `shouldRecordThumbFailure`) — yang belum
 * terkunci adalah WIRING-nya: apakah call-site produksi benar-benar
 * memakai predikat itu. Keenam call-site butuh Context / framework
 * Android sehingga tak bisa diuji unit JVM tanpa Robolectric (yang
 * tidak dipakai repo ini) — yang dijaga di sini, mengikuti preseden
 * `StoragePrefsCommitTest` / `GatePlacementTest`, adalah POSISI dan
 * BENTUK pemakaiannya di sumber: bila seseorang melepas guard di
 * call-site (mis. sapu folder luar tanpa cek klaim, atau sapu
 * low-storage dari angka 0 gagal-baca), tes ini merah.
 *
 * Yang SENGAJA tak ada di sini (terverifikasi tertutup, lihat laporan
 * maraton): E8 (plafon error — `DownloadItemCodecTest:314` +
 * `ErrorMessageCapTest`), E14 (bidi/C1 — `FileNamesTest:18`), E18
 * (validasi URL update — `UpdaterTest:173` + `:220`; verifikasi APK
 * level-app memang tak ada — self-update tak menyentuh byte APK dan
 * OS menegakkan kontinuitas signer).
 */
class Issue1733CallSiteLocksTest {

    private fun source(rel: String): String {
        val found = SourceLocator.findSource(rel)
        assertTrue(
            "$rel tidak ditemukan (user.dir=${System.getProperty("user.dir")})",
            found != null
        )
        return found!!.readText()
    }

    /** Buang komentar + literal string/char: komentar di call-site
     *  menyebut nama guard/predikat sehingga hitungan mentah bohong.
     *  (Salinan penstrip `StoragePrefsCommitTest`.) */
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

    private fun fileSaverBody(): String {
        val rel = "src/main/java/com/tasirin/httpdownloadmanager/util/FileSaver.kt"
        return bodyOf(stripNonCode(source(rel)), "fun cleanupOrphanPartials(")
    }

    @Test
    fun `E15 - sapuan folder luar hanya menghapus staging yang klaimnya tercatat`() {
        // Issue #1682: dulu sapuan folder publik/kustom hanya
        // mencocokkan NAMA staging dengan item dikenal — berkas .part
        // asing (partial browser) yang kebetulan bernama sama ikut
        // terhapus. Kini yang menentukan adalah klaim tercatat.
        val body = fileSaverBody()
        val splitAt = body.indexOf("recordedStaging")
        assertTrue("recordedStaging harus dibangun di cleanupOrphanPartials", splitAt >= 0)
        val internal = body.substring(0, splitAt)
        val external = body.substring(splitAt)
        // Klaim berasal dari catatan klaim eksternal, bukan dari nama item.
        assertTrue(
            "recordedStaging harus dari externalStagingClaimEntries",
            external.contains("externalStagingClaimEntries(")
        )
        // Sapuan INTERNAL (downloadDir milik aplikasi) memakai predikat
        // nama — benar di sana, dan tak boleh memakai guard klaim.
        assertTrue("sapuan internal memakai isSweepablePartial", internal.contains("isSweepablePartial("))
        assertEquals(
            "sapuan internal tak boleh memakai guard klaim eksternal",
            0, countOccurrences(internal, "shouldSweepExternalStaging(")
        )
        // Sapuan EKSTERNAL (folder milik pengguna): tepat tiga jalur hapus
        // (klaim SAF yatim + pohon SAF + direktori File), masing-masing
        // didahului guard klaim — bukan hapus dulu.
        assertEquals(
            "sapuan eksternal harus punya tepat tiga guard klaim",
            3, countOccurrences(external, "shouldSweepExternalStaging(")
        )
        assertEquals(
            "sapuan eksternal harus punya tepat tiga titik hapus",
            3, countOccurrences(external, ".delete()")
        )
        val g1 = external.indexOf("shouldSweepExternalStaging(")
        assertTrue("guard pertama (SAF) harus ada", g1 >= 0)
        val d1 = external.indexOf(".delete()", g1)
        assertTrue("hapus pertama harus sesudah guard pertama", d1 > g1)
        val g2 = external.indexOf("shouldSweepExternalStaging(", d1)
        assertTrue("guard kedua (File) harus ada sesudah hapus pertama", g2 > d1)
        val d2 = external.indexOf(".delete()", g2)
        assertTrue("hapus kedua harus sesudah guard kedua", d2 > g2)
        val g3 = external.indexOf("shouldSweepExternalStaging(", d2)
        assertTrue("guard ketiga harus ada sesudah hapus kedua", g3 > d2)
        val d3 = external.indexOf(".delete()", g3)
        assertTrue("hapus ketiga harus sesudah guard ketiga", d3 > g3)
    }

    @Test
    fun `E16 - sapuan low-storage memakai angka ruang yang bisa null, bukan 0 gagal-baca`() {
        // Issue #1683: dulu runIfLow memakai destinationFreeBytes()
        // yang gagal-tertutup ke 0 bila StatFs gagal — glitch baca
        // sesaat langsung memicu sapuan destruktif walau storage lega.
        val rel = "src/main/java/com/tasirin/httpdownloadmanager/util/StorageCleanup.kt"
        val body = bodyOf(stripNonCode(source(rel)), "fun runIfLow(")
        assertEquals(
            // Issue #2438: bacaan dasar + bacaan per folder tujuan
            // item (volume SSD ikut memicu sapuan).
            "runIfLow harus membaca ruang lewat varian OrNull",
            2, countOccurrences(body, "destinationFreeBytesOrNull(")
        )
        assertEquals(
            "runIfLow tak boleh memakai varian gagal-tertutup ke 0",
            0, countOccurrences(body, "destinationFreeBytes(")
        )
        assertEquals(
            "runIfLow tak boleh memakai freeBytes() gagal-tertutup",
            0, countOccurrences(body, ".freeBytes()")
        )
        assertTrue(
            "runIfLow harus memvonis lewat predikat null-aware",
            body.contains("shouldRunLowStorageCleanup(free, LOW_THRESHOLD_BYTES)")
        )
    }

    @Test
    fun `E21 - notifikasi selesai memakai versi publik generik di lockscreen`() {
        // Issue #1688: nama berkas (bisa sensitif) + pesan error mentah
        // tak boleh tampil di lockscreen. Pemetaan resource generik
        // dikunci di NotificationPublicVersionTest; yang dikunci di
        // sini adalah pemakaiannya di builder notifikasi selesai.
        val rel = "src/main/java/com/tasirin/httpdownloadmanager/util/NotificationHelper.kt"
        val body = bodyOf(stripNonCode(source(rel)), "fun notifyItemFinished(")
        assertTrue(
            "notifikasi selesai harus VISIBILITY_PRIVATE",
            body.contains(".setVisibility(NotificationCompat.VISIBILITY_PRIVATE)")
        )
        assertTrue(
            "notifikasi selesai harus punya setPublicVersion",
            body.contains(".setPublicVersion(")
        )
        assertTrue(
            "judul publik harus dari mapper generik",
            body.contains("publicFinishedTitleRes(success)")
        )
        assertTrue(
            "teks publik harus dari mapper generik",
            body.contains("publicFinishedTextRes(success)")
        )
        val publicPart = body.substring(body.indexOf(".setVisibility("))
        assertFalse(
            "versi publik tak boleh memuat nama berkas",
            publicPart.contains("item.fileName")
        )
        assertFalse(
            "versi publik tak boleh memuat pesan error",
            publicPart.contains("item.error")
        )
    }

    @Test
    fun `E22 - crash serve hanya masuk crash log bila throttle mengizinkan`() {
        // Issue #1689: exception serve berulang menulis stack trace
        // lengkap tiap kali dan mengusir bukti crash sungguhan dari
        // jendela 100 KB. Predikat throttle dikunci di
        // ServeCrashThrottleTest; yang dikunci di sini adalah
        // pemakaiannya di logError — CrashLog.append hanya di dalam
        // cabang shouldLogServeCrash.
        val rel = "src/main/java/com/tasirin/httpdownloadmanager/remote/HttpControlServer.kt"
        val body = bodyOf(stripNonCode(source(rel)), "fun logError(")
        assertTrue(
            "logError harus menghitung tanda tangan crash",
            body.contains("serveCrashSignature(e)")
        )
        assertTrue(
            "logError harus memakai guard throttle",
            body.contains("shouldLogServeCrash(signature,")
        )
        assertEquals(
            "CrashLog.append di logError hanya boleh sekali (di dalam guard)",
            1, countOccurrences(body, "CrashLog.append(")
        )
        assertTrue(
            "tanda tangan harus dihitung sebelum guard",
            body.indexOf("serveCrashSignature(") < body.indexOf("shouldLogServeCrash(")
        )
        assertTrue(
            "guard throttle harus sebelum CrashLog.append",
            body.indexOf("shouldLogServeCrash(") < body.indexOf("CrashLog.append(")
        )
    }

    @Test
    fun `E23 - izin baca media diminta lewat selektor per-SDK, bukan hardcode`() {
        // Issue #1690: API 33+ granular READ_MEDIA_VIDEO, API 29-32
        // READ_EXTERNAL_STORAGE, di bawah 29 tak ada. Selektornya
        // dikunci di PermissionsMediaTest; yang dikunci di sini adalah
        // missingRuntime memakainya (bukan meng-hardcode salah satu).
        val rel = "src/main/java/com/tasirin/httpdownloadmanager/util/Permissions.kt"
        val body = bodyOf(stripNonCode(source(rel)), "fun missingRuntime(")
        assertTrue(
            "missingRuntime harus memakai selektor per-SDK",
            body.contains("mediaReadPermissionForSdk(Build.VERSION.SDK_INT)")
        )
        assertEquals(
            "missingRuntime tak boleh hardcode READ_MEDIA_VIDEO",
            0, countOccurrences(body, "READ_MEDIA_VIDEO")
        )
        assertEquals(
            "missingRuntime tak boleh hardcode READ_EXTERNAL_STORAGE",
            0, countOccurrences(body, "READ_EXTERNAL_STORAGE")
        )
    }

    @Test
    fun `E24 - thumbnail didekode langsung ke 480 dan OOM ditangkap`() {
        // Issue #1584: getFrameAtTime mendekode frame RESOLUSI PENUH
        // (4K ~33 MB) baru scaleDown — puncaknya dua bitmap besar
        // sekaligus. API 27+ wajib decode langsung ke 480x480, dan
        // OOM wajib ditangkap (bukan lolos / dicatat gagal permanen).
        val rel = "src/main/java/com/tasirin/httpdownloadmanager/remote/ServerThumbnail.kt"
        val stripped = stripNonCode(source(rel))
        val body = stripped.substring(stripped.indexOf("internal fun videoThumb("))
        assertTrue(
            "videoThumb harus memakai getScaledFrameAtTime di cabang modern",
            body.contains("getScaledFrameAtTime(")
        )
        val callStart = body.indexOf("getScaledFrameAtTime(")
        val callEnd = body.indexOf(')', callStart)
        assertTrue(
            "getScaledFrameAtTime harus ke 480x480",
            callStart >= 0 && callEnd > callStart &&
                body.substring(callStart, callEnd).contains("480, 480")
        )
        assertTrue(
            "cabang modern harus di bawah cek O_MR1",
            body.indexOf("Build.VERSION_CODES.O_MR1") < callStart
        )
        assertEquals(
            "OOM harus ditangkap di decode DAN di scaleDown",
            2, countOccurrences(body, "OutOfMemoryError")
        )
        assertEquals(
            "frame harus di-recycle saat OOM di scaleDown",
            1, countOccurrences(body, "frame.recycle()")
        )
    }
}
