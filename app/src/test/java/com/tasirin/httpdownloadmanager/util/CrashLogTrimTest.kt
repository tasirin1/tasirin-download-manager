package com.tasirin.httpdownloadmanager.util

import java.io.File
import java.nio.file.Files

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pengunci trim crash.log (issue #1733, E22).
 *
 * `CrashLog.append` menulis tiap crash ke berkas 100 KB di folder data
 * eksternal; tanpa trim, crash loop membanjiri storage. Logika trim
 * (ambang + offset awal jendela) diekstrak jadi fungsi murni supaya
 * bisa diuji unit — `append` sendiri butuh Context + File sehingga
 * tak bisa diuji JVM tanpa Robolectric (yang tidak dipakai repo ini).
 * Throttle crash serve per tanda tangan dikunci terpisah di
 * `ServeCrashThrottleTest` (#1689); yang dikunci di sini adalah
 * penjaga ukuran berkasnya.
 */
class CrashLogTrimTest {

    @Test
    fun `trim mulai sesudah newline pertama`() {
        // "ab\ncd" -> mulai di 3 (sesudah \n), sisakan "cd".
        assertEquals(3, CrashLog.crashLogTrimStart("ab\ncd".toByteArray()))
        assertEquals(1, CrashLog.crashLogTrimStart("\nabcdef".toByteArray()))
        // Newline pertama yang dipakai, bukan yang terakhir.
        assertEquals(2, CrashLog.crashLogTrimStart("a\nb\nc".toByteArray()))
    }

    @Test
    fun `tanpa newline seluruh jendela dipertahankan`() {
        // Satu baris raksasa tanpa newline: memangkas jadi kosong
        // justru menghapus satu-satunya bukti crash.
        assertEquals(0, CrashLog.crashLogTrimStart("abcdef".toByteArray()))
        assertEquals(0, CrashLog.crashLogTrimStart(ByteArray(0)))
    }

    @Test
    fun `newline di byte terakhir berarti jendela habis`() {
        // Perilaku saat ini (dipertahankan apa adanya): bila satu-satunya
        // newline adalah byte terakhir jendela, tak ada sisa sesudahnya.
        val buf = "abcdef\n".toByteArray()
        assertEquals(buf.size, CrashLog.crashLogTrimStart(buf))
    }

    @Test
    fun `teks crash raksasa dipangkas kepala ekor (issue 2480)`() {
        val text = "a".repeat(100) + "b".repeat(100)
        val capped = CrashLog.capCrashText(text, 50)
        assertEquals(true, capped.length < text.length)
        assertEquals(true, capped.startsWith("a".repeat(25)))
        assertEquals(true, capped.endsWith("b".repeat(25)))
        assertEquals("pendek", CrashLog.capCrashText("pendek", 50))
    }

    @Test
    fun `sumber ekspor bak yatim terlihat, bak basi tidak diduplikat`() {
        // Issue #2837, port Python 1:1.
        assertEquals("file", CrashLog.crashLogExportSource(true, true))
        assertEquals("bak", CrashLog.crashLogExportSource(false, true))
        assertEquals("file", CrashLog.crashLogExportSource(true, false))
        assertEquals("none", CrashLog.crashLogExportSource(false, false))
    }

    @Test
    fun `ekspor jatuh ke bak bila crash log berupa direktori`() {
        val dir = Files.createTempDirectory("crashlog").toFile()
        try {
            File(dir, "crash.log").mkdirs()
            File(dir, "crash.log.bak").writeText("log sungguhan\n")
            assertEquals("log sungguhan", CrashLog.readExportText(dir))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `ambang trim 150 ribu byte`() {
        // MAX_BYTES 100_000 x 1,5: tepat di ambang belum di-trim.
        assertFalse(CrashLog.shouldTrimCrashLog(0L))
        assertFalse(CrashLog.shouldTrimCrashLog(100_000L))
        assertFalse(CrashLog.shouldTrimCrashLog(150_000L))
        assertTrue(CrashLog.shouldTrimCrashLog(150_001L))
        assertTrue(CrashLog.shouldTrimCrashLog(1_000_000L))
    }

    @Test
    fun `rahasia melintasi batas potong tetap teredaksi (issue 2554)`() {
        val redact = { s: String ->
            s.replace(Regex("token=[A-Za-z0-9]+"), "token=***")
        }
        // Token melintasi batas kepala (separuh plafon 100 = 50).
        val headCross = "a".repeat(45) + " token=SECRET123 " + "b".repeat(200)
        val outHead = CrashLog.capAndRedactCrashText(headCross, 100, 64, redact)
        assertFalse(outHead.contains("SECRET"))
        // Token melintasi batas ekor.
        val tailCross = "a".repeat(200) + " token=SECRET456 " + "b".repeat(45)
        val outTail = CrashLog.capAndRedactCrashText(tailCross, 100, 64, redact)
        assertFalse(outTail.contains("SECRET"))
        // Teks pendek: redaksi utuh tanpa penanda potong.
        assertEquals(
            "token=***",
            CrashLog.capAndRedactCrashText("token=abc", 100, 64, redact)
        )
    }

    @Test
    fun `ringkasan log teredaksi sebelum dipotong (issue 2642)`() {
        // Ekspektasi dibuktikan port Python 1:1
        // (audit-dm-20261225-3/port-2642.py): pola redaksi
        // menilai nilai utuh berdelimiter, potongan parsial di
        // batas take() lolos.
        val redact = { s: String ->
            s.replace(Regex("""token=[A-Za-z0-9]+(?=[\s&])"""), "token=MASKED")
        }
        val msg = "x".repeat(70) + " token=ABCDEFGHIJ " + "y".repeat(100)
        val out = CrashLog.capRedactedLogMessage(msg, 80, 8192, redact)
        assertFalse(out.contains("ABC"))
        assertTrue(out.length <= 80)
        assertEquals("pendek", CrashLog.capRedactedLogMessage("pendek", 80, 8192, redact))
    }

    @Test
    fun `rahasia melebihi margin tak lolos sebagian (issue 2648)`() {
        // Ekspektasi dibuktikan port Python 1:1
        // (audit-dm-20261225-3/port-2648.py): pola redaksi
        // menilai nilai utuh berdelimiter; rahasia 20000 char
        // melintasi margin 64 tak terlihat utuh, fragmennya di
        // batas potong wajib dibuang.
        val redact = { s: String ->
            s.replace(Regex("""token=[A-Za-z0-9]+(?=[\s&])"""), "token=MASKED")
        }
        val text = "awal token=" + "A".repeat(20_000) + " akhir " +
            "b".repeat(500)
        val out = CrashLog.capAndRedactCrashText(text, 100, 64, redact)
        assertFalse(out.contains("AAAA"))
        val msg = CrashLog.capRedactedLogMessage(text, 50, 64, redact)
        assertFalse(msg.contains("AAAA"))
        assertEquals(
            "satu dua", CrashLog.trimPartialTokenHead("satu dua tiga empat", 11)
        )
    }
    @Test
    fun `bak yatim dipulihkan atau dibuang (issue 2707)`() {
        assertEquals("restore", CrashLog.crashLogBakAction(false, true))
        assertEquals("delete", CrashLog.crashLogBakAction(true, true))
        assertEquals("none", CrashLog.crashLogBakAction(false, false))
        assertEquals("none", CrashLog.crashLogBakAction(true, false))
        // Restore gagal: entri baru ke .bak, bukan crash.log
        // parsial (issue #2785).
        assertEquals("file", CrashLog.crashLogAppendTarget(true))
        assertEquals("bak", CrashLog.crashLogAppendTarget(false))
        // Issue #2961: penilaian isFile, bukan exists() —
        // crash.log direktori (isFile=false) + .bak log
        // sungguhan = restore, bukan delete; .bak direktori
        // + file absen = none, bukan restore. Tujuan append
        // crash.log direktori adalah .bak.
        assertEquals("restore", CrashLog.crashLogBakAction(false, true))
        assertEquals("none", CrashLog.crashLogBakAction(false, false))
        assertEquals("bak", CrashLog.crashLogAppendFileTarget(true, false))
        assertEquals("file", CrashLog.crashLogAppendFileTarget(true, true))
        assertEquals("file", CrashLog.crashLogAppendFileTarget(false, false))
    }

    @Test
    fun `ekspor crash log membaca ekor berplafon`() {
        // Issue #2830: berkas eksternal raksasa tak dibaca utuh.
        val dir = Files.createTempDirectory("crash-tail").toFile()
        try {
            val f = File(dir, "crash.log")
            assertEquals("", CrashLog.readCrashLogTail(f, 100))
            f.writeText("kecil")
            assertEquals("kecil", CrashLog.readCrashLogTail(f, 100))
            f.writeText("x".repeat(500) + "\nbaris terakhir")
            assertEquals(
                "baris terakhir", CrashLog.readCrashLogTail(f, 100)
            )
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `tag crash ber-newline tak memalsukan header`() {
        assertEquals(
            "serve__=== palsu ===",
            CrashLog.sanitizeCrashTag("serve\r\n=== palsu ===")
        )
        assertEquals("crash", CrashLog.sanitizeCrashTag(" \n "))
    }

    @Test
    fun `stack trace berplafon dan cap tak membelah surrogate`() {
        val e = RuntimeException("boom", IllegalStateException("sebab"))
        val trace = CrashLog.boundedStackTrace(e, 200)
        assertTrue(trace.length <= 240)
        assertTrue(trace.contains("boom"))
        // Issue #2965: pesan raksasa di-append berplafon sisa,
        // bukan utuh sebelum pemeriksaan plafon.
        val huge = RuntimeException("x".repeat(100_000))
        huge.addSuppressed(IllegalStateException("y".repeat(100_000)))
        val hugeTrace = CrashLog.boundedStackTrace(huge, 200)
        assertTrue(hugeTrace.length <= 240)
        assertTrue(hugeTrace.contains("[stack truncated]"))
        val sb = StringBuilder("ab")
        CrashLog.appendBounded(sb, "c\uD83D\uDE00d", 4)
        assertEquals("abc", sb.toString())
        val emoji = "\uD83D\uDE00".repeat(50)
        val capped = CrashLog.capCrashText(emoji, 51)
        assertFalse(capped.any { Character.isHighSurrogate(it) } &&
            capped.count { Character.isHighSurrogate(it) } !=
            capped.count { Character.isLowSurrogate(it) })
    }
}
