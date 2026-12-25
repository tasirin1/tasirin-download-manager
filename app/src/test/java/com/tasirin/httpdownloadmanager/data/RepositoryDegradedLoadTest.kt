package com.tasirin.httpdownloadmanager.data

import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Penjaga blob korup SEBAGIAN di level repository (issue #1701, E6 #1673).
 *
 *  `DownloadItemCodecTest` sudah mengunci level codec (satu entri korup
 *  tak menghapus daftar; `countDropped` menghitung korup + duplikat),
 *  tetapi keputusan repository — "load ini terdegradasi, jadi save
 *  rutin diblokir sampai clear eksplisit" — masih inline di `load()`
 *  yang butuh Context dan tak punya tes. Repo ini tanpa Robolectric,
 *  jadi rantai keputusan itu diuji lewat predikat murninya
 *  (`isDegradedLoad` + `shouldBlockDegradedSave`) dengan komposisi
 *  yang sama persis seperti `load()` → `preparePersist()`. */
class RepositoryDegradedLoadTest {

    private fun blobTigaEntriTengahKorup(): JSONArray = JSONArray(
        """[{"id":"1","url":"https://a/x","fileName":"x","state":"PAUSED"},""" +
            """{"id":"2","fileName":"y","state":"PAUSED"},""" +
            """{"id":"3","url":"https://a/z","fileName":"z","state":"PAUSED"}]"""
    )

    @Test
    fun `satu entri korup di tengah daftar sehat - sehat bertahan, satu hilang`() {
        // Entri tengah (id 2, tanpa url) korup; id 1 dan 3 sehat.
        val arr = blobTigaEntriTengahKorup()
        assertEquals(1, DownloadItemCodec.countDropped(arr))
        val decoded = DownloadItemCodec.decode(arr)
        assertEquals(listOf("1", "3"), decoded.map { it.id })
    }

    @Test
    fun `kehilangan sebagian - load terdegradasi`() {
        // 3 entri di blob, 2 ter-decode, 1 hilang = degradasi SEBAGIAN.
        assertTrue(isDegradedLoad(dropped = 1, decodedCount = 2, arrLength = 3))
    }

    @Test
    fun `kehilangan total - load terdegradasi`() {
        assertTrue(isDegradedLoad(dropped = 3, decodedCount = 0, arrLength = 3))
        // Blob tak ter-parse sama sekali (JSONArray gagal): juga degradasi.
        assertTrue(isDegradedLoad(dropped = 0, decodedCount = 0, arrLength = null))
    }

    @Test
    fun `sehat dan antrean kosong - bukan degradasi`() {
        assertFalse(isDegradedLoad(dropped = 0, decodedCount = 2, arrLength = 2))
        assertFalse(isDegradedLoad(dropped = 0, decodedCount = 0, arrLength = 0))
    }

    @Test
    fun `rantai keputusan - hilang sebagian blokir save rutin, hanya clear eksplisit yang lolos`() {
        // Komposisi persis alur load() -> preparePersist(): blob dengan
        // satu entri korup di tengah daftar sehat.
        val arr = blobTigaEntriTengahKorup()
        val dropped = DownloadItemCodec.countDropped(arr)
        val decoded = DownloadItemCodec.decode(arr)
        val degraded = isDegradedLoad(dropped, decoded.size, arr.length())
        assertTrue(degraded)
        // Save rutin (tambah item baru / flush) DIBLOKIR — blob mentah
        // dipertahankan untuk forensik + pemulihan, tak ditimpa.
        assertTrue(shouldBlockDegradedSave(degraded, userCleared = false))
        // Satu-satunya jalan keluar: tap "bersihkan" eksplisit pengguna
        // (clearAll -> userCleared = true) — bukan no-op: ia menulis
        // blob kosong dan melepas flag degraded. Bila gerbang ini
        // dibalik (clear ikut diblokir), blob korup menetap selamanya.
        assertFalse(shouldBlockDegradedSave(degraded, userCleared = true))
    }

    @Test
    fun `state snapshot hanya diterapkan sesudah tulis terbukti`() {
        // Issue #2300.
        assertTrue(shouldApplyPreparedState(blocking = true, commitOk = true, stale = false))
        assertFalse(shouldApplyPreparedState(blocking = true, commitOk = false, stale = false))
        assertTrue(shouldApplyPreparedState(blocking = false, commitOk = false, stale = false))
        assertFalse(shouldApplyPreparedState(blocking = false, commitOk = true, stale = true))
    }

    @Test
    fun `tipe nilai prefs salah dibedakan dari blob absen (issue 2592)`() {
        // Ekspektasi dibuktikan port Python 1:1
        // (audit-dm-20261225-2/port_2592_prefs_string.py).
        assertEquals("[]" to false, readPrefsString { "[]" })
        assertEquals(null to false, readPrefsString { null })
        assertEquals(
            null to true,
            readPrefsString { throw ClassCastException("Integer cannot be cast") }
        )
        // Wiring: load() menilai tipe korup sebagai degradasi
        // (save rutin diblokir), bukan daftar kosong yang bisa
        // ditimpa save pertama.
        val rel =
            "src/main/java/com/tasirin/httpdownloadmanager/data/DownloadRepository.kt"
        val found = com.tasirin.httpdownloadmanager.SourceLocator.findSource(rel)
        assertTrue("DownloadRepository.kt tidak ditemukan", found != null)
        val src = found!!.readText()
        val loadStart = src.indexOf("fun load()")
        val corruptBranch = src.substring(
            src.indexOf("if (itemsTypeCorrupt)", loadStart),
            src.indexOf("if (raw == null)", loadStart)
        )
        assertTrue(corruptBranch.contains("degradedLoad = true"))
        assertTrue(src.contains("if (newTypeCorrupt)"))
        assertTrue(src.contains("if (legacyTypeCorrupt)"))
    }

    @Test
    fun `load blob absen mereset state degradasi dan kredensial (issue 2557)`() {
        // load() butuh Context: wiring reset di cabang blob-absen
        // dikunci struktural.
        val rel =
            "src/main/java/com/tasirin/httpdownloadmanager/data/DownloadRepository.kt"
        val found = com.tasirin.httpdownloadmanager.SourceLocator.findSource(rel)
        assertTrue("DownloadRepository.kt tidak ditemukan", found != null)
        val src = found!!.readText()
        val loadStart = src.indexOf("fun load()")
        val absentBranch = src.substring(loadStart, src.indexOf("val arr =", loadStart))
        assertTrue(absentBranch.contains("degradedLoad = false"))
        assertTrue(absentBranch.contains("storedCreds.clear()"))
        assertTrue(absentBranch.contains("recomputeWeakStorage()"))
    }
}
