package com.tasirin.httpdownloadmanager.remote

import com.tasirin.httpdownloadmanager.SourceLocator
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Penjaga struktural + simulasi balapan keluar pump SSE (issue #2059).
 *
 * Latar: cek kosong kedua pump (`sseClients.isEmpty()`) dulu berada DI
 * LUAR `synchronized(ssePumpLock)`, sementara `ensureSsePump` memutuskan
 * di dalam kunci itu. Klien yang tiba di jendela cek-kunci masuk daftar
 * lalu `ensureSsePump` melihat `sseJob` masih aktif dan tak memulai pump
 * baru; sesudah itu pump lama me-null-kan `sseJob` dan keluar — klien
 * itu tertinggal tanpa update live (hanya payload awal) sampai ada
 * klien lain atau halaman dimuat ulang. Perbaikan: cek kosong kedua +
 * null atomik dalam satu kunci yang sama dengan `ensureSsePump`, jadi
 * klien yang tiba sebelum kunci dipegang terlihat tidak kosong (pump
 * bertahan) dan yang tiba sesudah kunci dilepas melihat `sseJob` sudah
 * null lalu memulai pump baru.
 *
 * Yang dijaga di sini: (1) cek kosong kedua kini berada DI DALAM kunci
 * yang sama dengan `sseJob = null` (tak ada lagi cek di luar kunci di
 * jalur keluar), (2) cek identitas `sseJob === me` tetap dijaga supaya
 * pump lama tak me-null-kan pump baru, (3) `sseResponse` tetap menambah
 * klien SEBELUM memanggil `ensureSsePump` (urutan yang diandalkan
 * perbaikan ini), dan (4) simulasi protokol yang sama membuktikan kedua
 * urutan kedatangan di jendela cek-kunci berakhir dengan pump yang
 * berjalan — bukan klien tertinggal.
 */
class SsePumpExitRaceTest {

    private fun source(rel: String): String {
        val found = SourceLocator.findSource(rel)
        assertTrue("$rel tidak ditemukan", found != null)
        return found!!.readText()
    }

    // Buang komentar blok (/** ... */) dan baris (// ...): KDoc di atas
    // ensureSsePump menyebut ssePumpLock/sseJob — itu bukan pemakaian
    // kode. (Pola StaleFolderRowTest / SaveWaitsForPickerTest.)
    private fun stripComments(src: String): String {
        val noBlock = src.replace(Regex("/\\*.*?\\*/", RegexOption.DOT_MATCHES_ALL), "")
        return noBlock.lines().joinToString("\n") { line ->
            val idx = line.indexOf("//")
            if (idx >= 0) line.substring(0, idx) else line
        }
    }

    // Badan satu fungsi: dari tanda tangannya sampai "private " berikutnya
    // di indentasi yang sama (pola StaleFolderRowTest).
    private fun functionBody(src: String, signature: String): String {
        val start = src.indexOf(signature)
        assertTrue("fungsi $signature tidak ditemukan", start >= 0)
        val end = src.indexOf("\n    private ", start + signature.length)
        return if (end >= 0) src.substring(start, end) else src.substring(start)
    }

    private fun serverSource(): String =
        stripComments(source("src/main/java/com/tasirin/httpdownloadmanager/remote/HttpControlServer.kt"))

    // Jalur keluar pump: dari delay kedua (sesudah cek kosong pertama)
    // sampai return@launch. Cek kosong pertama berada SEBELUM delay ini,
    // jadi tak ikut terhitung.
    private fun exitPathBody(): String {
        val body = functionBody(serverSource(), "private fun ensureSsePump()")
        val ret = body.indexOf("return@launch")
        assertTrue("jalur keluar pump (return@launch) tidak ditemukan", ret >= 0)
        val delay = body.lastIndexOf("delay(1_000)", ret)
        assertTrue("delay kedua jalur keluar pump tidak ditemukan", delay >= 0)
        return body.substring(delay, ret)
    }

    @Test
    fun `cek kosong kedua berada di dalam kunci yang sama dengan null pump`() {
        val exit = exitPathBody()
        val lock = exit.indexOf("synchronized(ssePumpLock)")
        assertTrue("jalur keluar harus memakai synchronized(ssePumpLock)", lock >= 0)
        val empty = exit.indexOf("sseClients.isEmpty()")
        assertTrue("cek kosong kedua harus ada di jalur keluar", empty >= 0)
        assertTrue(
            "cek kosong kedua harus berada DI DALAM synchronized(ssePumpLock), bukan di luar kunci",
            empty > lock
        )
        // Tepat satu cek kosong di jalur keluar: cek pertama ada di luar
        // (sebelum delay) sebagai jalan cepat, cek kedua yang atomik ini.
        assertEquals(1, exit.split("sseClients.isEmpty()").size - 1)
    }

    @Test
    fun `null pump di jalur keluar tetap dijaga cek identitas`() {
        val exit = exitPathBody()
        val lock = exit.indexOf("synchronized(ssePumpLock)")
        assertTrue("jalur keluar harus memakai synchronized(ssePumpLock)", lock >= 0)
        val tail = exit.substring(lock)
        assertTrue(
            "null pump harus dijaga cek identitas sseJob === me supaya tak menghapus pump baru",
            tail.contains("sseJob === me")
        )
        assertTrue("jalur keluar harus me-null-kan sseJob", tail.contains("sseJob = null"))
        assertTrue(
            "cek identitas dan cek kosong harus satu kondisi (satu keputusan keluar atomik)",
            tail.contains("sseJob === me && sseClients.isEmpty()")
        )
    }

    @Test
    fun `ensureSsePump tetap memutuskan di dalam kunci yang sama`() {
        val body = functionBody(serverSource(), "private fun ensureSsePump()")
        val lock = body.indexOf("synchronized(ssePumpLock)")
        assertTrue("ensureSsePump harus memakai synchronized(ssePumpLock)", lock >= 0)
        val active = body.indexOf("if (sseJob?.isActive == true) return")
        assertTrue("ensureSsePump harus memeriksa sseJob aktif", active >= 0)
        assertTrue(
            "cek sseJob aktif harus berada di dalam synchronized(ssePumpLock)",
            active > lock
        )
    }

    @Test
    fun `klien ditambah ke daftar sebelum ensureSsePump dipanggil`() {
        val body = functionBody(serverSource(), "private fun sseResponse()")
        val add = body.indexOf("sseClients.add(stream)")
        val ensure = body.indexOf("ensureSsePump()")
        assertTrue("sseResponse harus menambah klien ke sseClients", add >= 0)
        assertTrue("sseResponse harus memanggil ensureSsePump", ensure >= 0)
        assertTrue(
            "tambah klien harus terjadi SEBELUM ensureSsePump — urutan inilah yang membuat cek atomik melihat klien baru",
            add < ensure
        )
    }

    @Test
    fun `cap SSE jauh di bawah jumlah worker HTTP`() {
        // Issue #2459: tiap SSE menahan satu worker; cap sebesar pool
        // membuat SSE menghabiskan seluruh worker. Nilai dibaca dari
        // sumber agar menaikkan salah satunya tanpa yang lain tertangkap.
        val src = serverSource()
        fun constOf(name: String): Int {
            val m = Regex("const val $name = (\\d+)").find(src)
            assertTrue("konstanta $name tidak ditemukan", m != null)
            return m!!.groupValues[1].toInt()
        }
        val workers = constOf("HTTP_WORKER_THREADS")
        val sseCap = constOf("MAX_SSE_CLIENTS")
        assertTrue(
            "cap SSE ($sseCap) harus menyisakan mayoritas worker ($workers) untuk request biasa",
            sseCap * 2 < workers
        )
    }

    // --- Simulasi protokol (cermin logika produksi pasca-perbaikan) ---

    /**
     * Protokol tiruan yang sama persis dengan produksi: satu kunci untuk
     * keputusan ensure dan keputusan keluar, satu daftar klien, satu slot
     * job. `pumpRunning` = `sseJob?.isActive`, `ensurePump` =
     * `ensureSsePump`, `exitPump` = jalur keluar pump.
     */
    private class ProtokolPump {
        val lock = Any()
        val clients = mutableListOf<String>()
        var pumpRunning = false

        fun ensurePump() {
            synchronized(lock) {
                if (pumpRunning) return
                pumpRunning = true
            }
        }

        /** Keluar atomik (pasca-#2059): cek kosong + null satu kunci. */
        fun exitPump(): Boolean {
            synchronized(lock) {
                if (pumpRunning && clients.isEmpty()) {
                    pumpRunning = false
                    return true
                }
                return false
            }
        }
    }

    @Test
    fun `klien yang tiba di jendela cek kunci tidak tertinggal tanpa pump`() {
        // Urutan paksa skenario issue: pump lolos cek kosong pertama,
        // lalu klien tiba (tambah + ensure melihat pump masih aktif),
        // baru pump memutuskan keluar. Dengan cek atomik, pump melihat
        // daftar tak kosong dan BERTAHAN — klien mendapat update live.
        val proto = ProtokolPump()
        proto.pumpRunning = true
        assertTrue("prasyarat: daftar klien kosong saat cek pertama", proto.clients.isEmpty())
        val klienTiba = CountDownLatch(1)
        val pumpLanjut = CountDownLatch(1)
        val pumpThread = Thread {
            klienTiba.await(5, TimeUnit.SECONDS)
            val keluar = proto.exitPump()
            assertFalse("pump harus BERTAHAN: klien tiba sebelum keputusan keluar", keluar)
            pumpLanjut.countDown()
        }
        pumpThread.start()
        proto.clients.add("tab-baru")
        proto.ensurePump()
        klienTiba.countDown()
        assertTrue("pump harus selesai memutuskan", pumpLanjut.await(5, TimeUnit.SECONDS))
        pumpThread.join(5000)
        assertTrue("pump harus tetap berjalan untuk klien baru", proto.pumpRunning)
    }

    @Test
    fun `klien yang tiba sesudah pump keluar tetap mendapat pump baru`() {
        // Urutan sebaliknya: pump memutuskan keluar dulu (daftar memang
        // kosong), lalu klien tiba — ensure melihat job sudah null dan
        // memulai pump baru. Klien tak tertinggal di arah ini juga.
        val proto = ProtokolPump()
        proto.pumpRunning = true
        assertTrue("pump keluar saat daftar kosong", proto.exitPump())
        assertFalse("pump sudah berhenti", proto.pumpRunning)
        proto.clients.add("tab-baru")
        proto.ensurePump()
        assertTrue("pump baru harus berjalan untuk klien yang tiba sesudah keluar", proto.pumpRunning)
    }
}
