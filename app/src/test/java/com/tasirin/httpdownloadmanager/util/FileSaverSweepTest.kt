package com.tasirin.httpdownloadmanager.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FileSaverSweepTest {

    @Test
    fun `partial basis dan segmen sweepable`() {
        assertTrue(isSweepablePartial("movie.mp4.part"))
        assertTrue(isSweepablePartial("movie.mp4.part.0"))
        assertTrue(isSweepablePartial("movie.mp4.part.12"))
    }

    @Test
    fun `temp remux sweepable`() {
        assertTrue(isSweepablePartial("movie.video.part"))
        assertTrue(isSweepablePartial("movie.audio.part"))
        assertTrue(isSweepablePartial("movie.muxed.part"))
    }

    @Test
    fun `sidecar warisan spool dan segs sweepable sebagai yatim`() {
        // Issue #1437: penulis sidecar ini (mesin lama) sudah dihapus,
        // jadi sisa instalasi lama adalah sampah warisan yang WAJIB
        // tersapu — bukan lagi penanda resume yang dilindungi.
        assertTrue(isSweepablePartial("movie.video.part.spool"))
        assertTrue(isSweepablePartial("movie.video.part.segs"))
        assertTrue(isSweepablePartial("movie.audio.part.segs"))
        assertTrue(isSweepablePartial("movie.video.part.spool.3"))
        // Nama final yang kebetulan memuat kata itu di tengah tetap aman:
        // pola warisan terjangkar di ekor nama.
        assertFalse(isSweepablePartial("movie.spool.mp4"))
        assertFalse(isSweepablePartial("movie.segs.mp4"))
    }

    @Test
    fun `staging publish di folder luar hanya disapu bila kuncinya tercatat`() {
        // Issue #1682: dulu sapuan hanya mencocokkan NAMA staging
        // dengan nama final item dikenal — berkas .part asing (mis.
        // partial browser) yang kebetulan bernama sama dengan item
        // ikut terhapus. Kini yang menentukan adalah klaim tercatat:
        // path absolut staging File, atau "uriPohon|nama.part" SAF.
        val hour = 60L * 60 * 1000
        val recorded = setOf(
            "/storage/emulated/0/Download/film.mp4.part",
            "content://com.android.externalstorage.documents/tree/primary%3ADownload|lagu.mp3.part"
        )
        // Staging kita yang yatim (>2 jam) tersapu.
        assertTrue(
            shouldSweepExternalStaging(
                "/storage/emulated/0/Download/film.mp4.part",
                recorded, 3 * hour
            )
        )
        assertTrue(
            shouldSweepExternalStaging(
                "content://com.android.externalstorage.documents/tree/primary%3ADownload|lagu.mp3.part",
                recorded, 3 * hour
            )
        )
        // Nama SAMA persis dengan item dikenal, tetapi kuncinya tak
        // tercatat (partial browser / aplikasi lain) — TIDAK disapu.
        assertFalse(
            shouldSweepExternalStaging(
                "/storage/emulated/0/Download/dokumen lain.mp4.part",
                recorded, 3 * hour
            )
        )
        assertFalse(
            shouldSweepExternalStaging(
                "/sdcard/Download/film.mp4.part",
                recorded, 3 * hour
            )
        )
        // Tercatat tetapi masih segar (sedang ditulis) — TIDAK disapu.
        assertFalse(
            shouldSweepExternalStaging(
                "/storage/emulated/0/Download/film.mp4.part",
                recorded, 30L * 60 * 1000
            )
        )
        // Tepat di ambang tidak disapu (harus LEBIH dari 2 jam).
        assertFalse(
            shouldSweepExternalStaging(
                "/storage/emulated/0/Download/film.mp4.part",
                recorded, 2 * hour
            )
        )
    }

    @Test
    fun `stagingClaimKey memisah pada pemisah terakhir`() {
        // Pola issue #1140: kunci boleh memuat '|' (path berkas /
        // URI SAF), stempel waktu di akhir tidak.
        assertEquals("a|b.txt", stagingClaimKey("a|b.txt|1733300000000"))
        assertEquals(
            "content://x/tree/y|film.mp4.part",
            stagingClaimKey("content://x/tree/y|film.mp4.part|1733300000000")
        )
        assertEquals("tanpa-pemisah", stagingClaimKey("tanpa-pemisah"))
    }

    @Test
    fun `klaim staging kunci ber-newline dan pipa pulang-pergi utuh`() {
        // Issue #2439.
        val key = "/storage/ABCD/Folder\nBaru/film|1.mp4.part"
        assertEquals(key, stagingClaimKey(stagingClaimEntry(key, 1733300000000L)))
    }

    @Test
    fun `staging merge sweepable`() {
        assertTrue(isSweepablePartial("movie.mp4.merge.123456789"))
    }

    @Test
    fun `file final bernama part di tengah TIDAK sweepable`() {
        // Regresi issue #137: pola longgar ".part." menyapu file selesai.
        assertFalse(isSweepablePartial("film.part.1.mp4"))
        assertFalse(isSweepablePartial("game.part.2.rar"))
        assertFalse(isSweepablePartial("movie.part.mp4"))
        assertFalse(isSweepablePartial("movie.mp4"))
    }

    @Test
    fun `ekor mirip tapi bukan partial TIDAK sweepable`() {
        assertFalse(isSweepablePartial("movie.mp4.part.bak"))
        assertFalse(isSweepablePartial("movie.mp4.merge.final"))
        assertFalse(isSweepablePartial("party.mp4"))
    }

    @Test
    fun `baris DATA membuktikan terbit hanya bila SIZE persis panjang berkas`() {
        // Issue #2748, ekspektasi port-2748.py: klaim atas nama
        // final rute MediaStore DATA yang tertinggal/bangkit lagi
        // sesudah publish tak boleh menyapu berkas sah; yatim
        // terpotong SIZE barisnya masih 0 sedangkan berkasnya
        // berisi, jadi tetap tersapu.
        assertTrue(dataRowProvesPublished(100L, 100L))
        assertTrue(dataRowProvesPublished(0L, 0L))
        assertFalse(dataRowProvesPublished(0L, 100L))
        assertFalse(dataRowProvesPublished(50L, 100L))
        assertFalse(dataRowProvesPublished(null, 100L))
        assertFalse(dataRowProvesPublished(null, 0L))
        // Issue #2812: semua baris DATA dinilai, SIZE null bukan 0.
        assertTrue(dataRowProvesPublished(listOf(0L, 5000L), 5000L))
        assertFalse(dataRowProvesPublished(listOf(null), 0L))
        assertFalse(dataRowProvesPublished(listOf(0L), 5000L))
        assertFalse(dataRowProvesPublished(emptyList(), 0L))
        // Issue #2974: bukti yang sama berlaku untuk terbitan
        // bernama clip.part (gerbang nama di sapuan dicabut);
        // yatim .part terpotong SIZE-nya 0 tetap tak terbukti.
        assertTrue(dataRowProvesPublished(listOf(5000L), 5000L))
        assertFalse(dataRowProvesPublished(listOf(0L), 5000L))
        // Issue #2975: kueri bukti gagal (null) = jangan sapu.
        assertFalse(dataRowSweepAllowed(null, 0L))
        assertTrue(dataRowSweepAllowed(emptyList(), 0L))
        assertTrue(dataRowSweepAllowed(listOf(0L), 5000L))
        assertFalse(dataRowSweepAllowed(listOf(5000L), 5000L))
        assertTrue(dataRowSweepAllowed(listOf(null), 0L))
        // Issue #2978: cap masa depan jauh jatuh tempo disapu,
        // dalam toleransi skew 24 jam tetap ditunda.
        val now = 1_700_000_000_000L
        val hour = 3_600_000L
        assertTrue(claimSweepDue(now - 3 * hour, now))
        assertFalse(claimSweepDue(now - hour, now))
        assertFalse(claimSweepDue(now + hour, now))
        assertFalse(claimSweepDue(now + 24 * hour, now))
        assertTrue(claimSweepDue(now + 365 * 24 * hour, now))
        assertTrue(claimSweepDue(0L, now))
        // Issue #3040: cap masa depan jauh tak menyapu baris yang
        // sedang ditulis proses ini; yatim tetap tersapu.
        // Ekspektasi port-storage-maraton10.py.
        assertFalse(pendingSweepAllowed(now + 365 * 24 * hour, now, true))
        assertTrue(pendingSweepAllowed(now + 365 * 24 * hour, now, false))
        assertFalse(pendingSweepAllowed(now - hour, now, false))
        assertTrue(pendingSweepAllowed(now - 3 * hour, now, false))
        assertFalse(pendingSweepAllowed(now - 3 * hour, now, true))
        // Issue #2979: hanya FD terbukti 0 byte yang boleh ditulis.
        assertTrue(dataClaimSafeToWrite(0L))
        assertFalse(dataClaimSafeToWrite(1L))
        assertFalse(dataClaimSafeToWrite(-1L))
        assertFalse(dataClaimSafeToWrite(null))
        // Issue #2932 (port2932.py): bukti terbit di volume FAT
        // dinilai tak peka kapital, primer tetap persis.
        // Issue #2976: NOCASE hanya ASCII; FAT memakai LIKE
        // sefolder + saring ignoreCase Unicode di Kotlin.
        assertEquals(
            "_data LIKE ? ESCAPE '\\'",
            dataRowSelection("/storage/6EC3-C749/Download/Film.MP4")
        )
        assertEquals(
            "/storage/6EC3-C749/Download/%",
            dataRowSelectionArg("/storage/6EC3-C749/Download/éclair.mp4")
        )
        assertTrue(
            dataRowMatchesPath(
                "/storage/6EC3-C749/Download/Éclair.mp4",
                "/storage/6EC3-C749/Download/éclair.mp4", true
            )
        )
        assertFalse(
            dataRowMatchesPath(
                "/storage/emulated/0/Download/Éclair.mp4",
                "/storage/emulated/0/Download/éclair.mp4", false
            )
        )
        assertEquals("D\\_wn\\%load", likePatternEscaped("D_wn%load"))
        assertEquals("_clair", likePatternEscaped("Éclair"))
        // Issue #3029: karakter astral (pasangan surrogate) wajib
        // menjadi SATU '_' -- '_' LIKE SQLite cocok satu karakter,
        // '__' tak pernah cocok. Ekspektasi port-storage-maraton10.py
        // (dibuktikan juga lawan sqlite3 LIKE).
        assertEquals(
            "/storage/X/Download_",
            likePatternEscaped("/storage/X/Download\uD83C\uDFAC")
        )
        assertEquals("__", likePatternEscaped("\uD83C\uDFAC\uD83C\uDFAC"))
        assertEquals(
            "/storage/6EC3-C749/Download_/%",
            dataRowSelectionArg(
                "/storage/6EC3-C749/Download\uD83C\uDFAC/éclair.mp4"
            )
        )
        assertEquals(
            "_data=?",
            dataRowSelection("/storage/emulated/0/Download/Film.MP4")
        )
        assertEquals("_data=?", dataRowSelection("/data/user/0/x"))
    }

    @Test
    fun `varian terunikkkan dan subfolder auto-sort terlindungi sapuan klaim`() {
        // Issue #2812, ekspektasi port-storage-maraton6.py.
        assertTrue(isUniquifiedVariantOf("film.mp4", "film.mp4"))
        assertTrue(isUniquifiedVariantOf("film (1).mp4", "film.mp4"))
        assertTrue(isUniquifiedVariantOf("film (12).mp4", "film.mp4"))
        // Issue #2876 (port2876.py): sufiks asing tak terlindungi,
        // bentuk sufiks FileNames.unique tetap terlindungi.
        assertTrue(isUniquifiedVariantOf("film (999).mp4", "film.mp4"))
        assertFalse(isUniquifiedVariantOf("film (2024).mp4", "film.mp4"))
        // Issue #2980: bentuk bukan cetakan nanoTime tak menahan.
        assertFalse(stagingBlocksFinalSweep("film.mp4 (0).part", "film.mp4", true))
        assertFalse(stagingBlocksFinalSweep("film.mp4 (0001).part", "film.mp4", true))
        assertFalse(stagingBlocksFinalSweep("film.mp4 (-1).part", "film.mp4", true))
        assertFalse(stagingBlocksFinalSweep("film.mp4 (01234).part", "film.mp4", true))
        assertFalse(isUniquifiedVariantOf("film (backup).mp4", "film.mp4"))
        assertFalse(isUniquifiedVariantOf("film (0).mp4", "film.mp4"))
        assertTrue(isUniquifiedVariantOf("film (a1b2c3d4).mp4", "film.mp4"))
        assertTrue(isUniquifiedVariantOf("film (u12).mp4", "film.mp4"))
        assertTrue(
            isUniquifiedVariantOf("film (1234567890123).mp4", "film.mp4")
        )
        assertFalse(
            isUniquifiedVariantOf("f (1).mp4", "f" + "x".repeat(40) + ".mp4")
        )
        assertTrue(
            isUniquifiedVariantOf(
                "a".repeat(40) + " (1).mp4",
                "a".repeat(40) + "b".repeat(40) + ".mp4"
            )
        )
        assertFalse(isUniquifiedVariantOf("film2.mp4", "film.mp4"))
        assertFalse(isUniquifiedVariantOf("film (1).mkv", "film.mp4"))
        val variants = listOf(
            "/storage/6EC3-C749/Download" to "film.mp4",
            "/storage/6EC3-C749/Download/Videos" to "film.mp4"
        )
        assertTrue(isProtectedFinalPath(
            "/storage/6EC3-C749/Download/film (1).mp4",
            emptySet(), variants))
        assertTrue(isProtectedFinalPath(
            "/storage/6EC3-C749/Download/Videos/film (1).mp4",
            emptySet(), variants))
        assertFalse(isProtectedFinalPath(
            "/storage/6EC3-C749/Lain/film (1).mp4",
            emptySet(), variants))
        // Issue #2814: klaim/protected beda kapital di FAT cocok,
        // di primer tetap berkas beda.
        assertTrue(isPathClaimed(
            "/storage/6EC3-C749/Download/film.mp4.part",
            setOf("/storage/6ec3-c749/download/Film.mp4.part")))
        assertFalse(isPathClaimed(
            "/storage/emulated/0/Download/film.mp4.part",
            setOf("/storage/emulated/0/download/Film.mp4.part")))
        assertTrue(isProtectedFinalPath(
            "/storage/6ec3-c749/download/FILM (1).MP4",
            emptySet(), variants))
    }

    @Test
    fun `kunci staging SAF ber-pipa dibelah di pipa pertama`() {
        // Issue #2818, ekspektasi port-storage-maraton6.py.
        assertEquals(
            "content://x/tree/primary%3ADownload" to "film|part.mp4.part",
            splitSafStagingKey(
                "content://x/tree/primary%3ADownload|film|part.mp4.part"))
        assertEquals("" to "", splitSafStagingKey("tanpa-pipa"))
    }

    @Test
    fun `area bawaan hanya segmen pertama persis Download`() {
        // Issue #1500: startsWith string utuh keliru menilai folder
        // kustom "Downloads/..." sebagai area bawaan. Ekspektasi
        // dibuktikan port_1500.py.
        assertTrue(FileSaver.isDefaultDownloadArea("Download"))
        assertTrue(FileSaver.isDefaultDownloadArea("Download/Koleksi"))
        assertTrue(FileSaver.isDefaultDownloadArea("download/Video"))
        assertFalse(FileSaver.isDefaultDownloadArea("Movies/Koleksi"))
        assertFalse(FileSaver.isDefaultDownloadArea("Downloads/Koleksi"))
        assertFalse(FileSaver.isDefaultDownloadArea("DownloadSaya/X"))
        assertFalse(FileSaver.isDefaultDownloadArea("Downloads"))
    }

    @Test
    fun `entri klaim tersapu cocok beda kapital FAT dan duplikat ikut`() {
        // Issue #2877, ekspektasi port2877.py.
        val entries = listOf(
            "/storage/6EC3-C749/Download/Film.mp4.part|100",
            "/storage/6EC3-C749/Download/Film.mp4.part|200",
            "/storage/emulated/0/Download/Film.mp4.part|300",
            "content://x/tree/p|a.part|400"
        )
        assertEquals(
            entries.take(2),
            sweptStagingEntries(
                entries,
                listOf("/storage/6ec3-c749/download/film.mp4.part")
            )
        )
        assertEquals(
            emptyList<String>(),
            sweptStagingEntries(
                entries,
                listOf("/storage/emulated/0/download/film.mp4.part")
            )
        )
        assertEquals(
            listOf(entries[3]),
            sweptStagingEntries(entries, listOf("content://x/tree/p|a.part"))
        )
        // Issue #2984: ſ/S cocok lewat ignoreCase, bukan lowercase.
        val longS = listOf("/storage/6EC3-C749/Download/ſong.mp4.part|500")
        assertEquals(
            longS,
            sweptStagingEntries(
                longS,
                listOf("/storage/6EC3-C749/Download/Song.mp4.part")
            )
        )
    }

    @Test
    fun `staging asing tak memblokir sapuan klaim final`() {
        // Issue #2879, ekspektasi port2879.py.
        assertTrue(stagingBlocksFinalSweep("film.mp4.part", "film.mp4", true))
        assertTrue(
            stagingBlocksFinalSweep("film.mp4 (1).part", "film.mp4", true)
        )
        assertFalse(
            stagingBlocksFinalSweep("film.mp4 (1).part", "film.mp4", false)
        )
        assertFalse(
            stagingBlocksFinalSweep(
                "film.mp4 (salinan).part", "film.mp4", true
            )
        )
        assertFalse(stagingBlocksFinalSweep("film.mp4.part", "film.mp4", false))
        // Issue #2956 (port2956.py): staging tercatat bersufiks
        // nanoTime pendek awal boot menahan sapuan; tanpa
        // catatan/in-flight pola yang sama tak memblokir, dan
        // perlindungan nama final tetap menolak (2024) asing.
        assertTrue(
            stagingBlocksFinalSweep(
                "film.mp4 (123456789).part", "film.mp4", true
            )
        )
        assertTrue(
            stagingBlocksFinalSweep(
                "film.mp4 (-12345).part", "film.mp4", true
            )
        )
        assertFalse(
            stagingBlocksFinalSweep(
                "film.mp4 (123456789).part", "film.mp4", false
            )
        )
        assertFalse(isUniquifiedVariantOf("film (2024).mp4", "film.mp4"))
        // Issue #2980: bentuk bukan cetakan nanoTime tak menahan.
        assertFalse(stagingBlocksFinalSweep("film.mp4 (0).part", "film.mp4", true))
        assertFalse(stagingBlocksFinalSweep("film.mp4 (0001).part", "film.mp4", true))
        assertFalse(stagingBlocksFinalSweep("film.mp4 (-1).part", "film.mp4", true))
        assertFalse(stagingBlocksFinalSweep("film.mp4 (01234).part", "film.mp4", true))
    }
}
