package com.tasirin.httpdownloadmanager.remote

import com.tasirin.httpdownloadmanager.SourceLocator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class ServerThumbnailTest {

    @Test
    fun `prune thumbs hanya membuang di luar 300 terbaru atau 7 hari`() {
        // Issue #1599: kebijakan pemangkasan — peringkat + umur.
        val now = 1_000_000_000L
        val day = 24L * 60 * 60 * 1000
        fun f(name: String, ageDays: Long) =
            java.io.File(name) to (now - ageDays * day)
        // keep 3, maxAge 2 hari: tepat 2 hari TIDAK lebih tua (batas
        // eksklusif, sama seperti kode lama: now - modified > maxAge).
        val files = listOf(f("a", 0), f("b", 1), f("c", 2), f("d", 3), f("e", 4))
        assertEquals(
            listOf(java.io.File("d"), java.io.File("e")),
            thumbPruneVictims(files, now, keep = 3, maxAgeMs = 2 * day)
        )
        // Hanya peringkat yang bicara (semua baru): di luar keep dibuang.
        assertEquals(
            listOf(java.io.File("c"), java.io.File("d"), java.io.File("e")),
            thumbPruneVictims(files, now, keep = 2, maxAgeMs = 365 * day)
        )
        // Hanya umur yang bicara (keep besar): yang tua dibuang.
        assertEquals(
            listOf(java.io.File("d"), java.io.File("e")),
            thumbPruneVictims(files, now, keep = 99, maxAgeMs = 2 * day)
        )
        assertEquals(emptyList<java.io.File>(), thumbPruneVictims(emptyList(), now))
        // Default: 300 terbaru / 7 hari.
        assertEquals(300, THUMB_CACHE_KEEP)
        assertEquals(7 * day, THUMB_CACHE_MAX_AGE_MS)
    }

    @Test
    fun `oom thumbnail tidak dicatat sebagai kegagalan permanen`() {
        // Issue #1584: OOM = tekanan memori sesaat, bukan video korup.
        // Hanya gagal decode permanen pada berkas diam yang dicatat
        // (aturan #1419 untuk berkas bertumbuh tetap berlaku).
        assertTrue(shouldRecordThumbFailure(ThumbDecode.Failed, growing = false))
        assertFalse(shouldRecordThumbFailure(ThumbDecode.Failed, growing = true))
        assertFalse(shouldRecordThumbFailure(ThumbDecode.OutOfMemory, growing = false))
        assertFalse(shouldRecordThumbFailure(ThumbDecode.OutOfMemory, growing = true))
    }

    @Test
    fun `kegagalan thumbnail masih dalam TTL - tidak dicoba ulang`() {
        val ttl = 30L * 60 * 1000
        val now = System.currentTimeMillis()
        assertTrue(isThumbFailureFresh(now - 1000, now, ttl))
        assertTrue(isThumbFailureFresh(now - ttl + 1, now, ttl))
    }

    @Test
    fun `kegagalan thumbnail tanpa cap isi memakai TTL pendek`() {
        // Issue #2091: kunci path-saja tak membawa identitas isi, jadi
        // vonis gagal atas isi tak dikenal tak boleh menahan 30 menit.
        // 5 menit tetap meredam decode ulang tiap scroll galeri untuk
        // video yang memang korup, tetapi isi yang diperbaiki dicoba
        // lagi jauh sebelum TTL bercap habis.
        assertEquals(30L * 60 * 1000, thumbFailureTtlMs(stamped = true))
        assertEquals(5L * 60 * 1000, thumbFailureTtlMs(stamped = false))
        val now = 1_000_000_000L
        val minute = 60_000L
        // 4 menit: segar di kedua TTL.
        assertTrue(isThumbFailureFresh(now - 4 * minute, now, thumbFailureTtlMs(stamped = false)))
        assertTrue(isThumbFailureFresh(now - 4 * minute, now, thumbFailureTtlMs(stamped = true)))
        // 6 menit: kedaluwarsa tanpa cap, masih segar bila bercap.
        assertFalse(isThumbFailureFresh(now - 6 * minute, now, thumbFailureTtlMs(stamped = false)))
        assertTrue(isThumbFailureFresh(now - 6 * minute, now, thumbFailureTtlMs(stamped = true)))
    }

    @Test
    fun `cap segar berarti masih bertumbuh`() {
        val now = 1_000_000L
        // #418: mtime dalam jendela 20 dtk (termasuk sedikit di masa
        // depan karena jam tak sinkron) = bertumbuh; di luar = diam.
        // #440: masa depan hanya ditoleransi sampai batas skew 60 dtk —
        // mtime jauh di masa depan adalah cap salah, bukan pertumbuhan.
        assertTrue(isThumbStampGrowing("${now - 5_000}:100", now))
        assertTrue(isThumbStampGrowing("${now + 5_000}:100", now))
        assertTrue(isThumbStampGrowing("${now + 30_000}:100", now))
        assertFalse(isThumbStampGrowing("${now + 120_000}:100", now))
        assertFalse(isThumbStampGrowing("${now + 86_400_000}:100", now))
        assertFalse(isThumbStampGrowing("${now - 25_000}:100", now))
        assertFalse(isThumbStampGrowing("", now))
        assertFalse(isThumbStampGrowing("bukan-angka:100", now))
    }

    @Test
    fun `kegagalan thumbnail kedaluwarsa - boleh dicoba ulang`() {
        val ttl = 30L * 60 * 1000
        val now = System.currentTimeMillis()
        assertFalse(isThumbFailureFresh(now - ttl, now, ttl))
        assertFalse(isThumbFailureFresh(now - ttl - 5000, now, ttl))
        assertFalse(isThumbFailureFresh(0, now, ttl))
    }

    @Test
    fun `stempel kegagalan di masa depan tidak segar`() {
        // Issue #1389; nilai harapan dibuktikan port Python 1:1
        // (maraton 12, port-1389). Jam mundur sesudah stempel ditulis
        // tak boleh menahan percobaan ulang.
        val ttl = 30L * 60 * 1000
        val now = 10_000_000L
        assertFalse(isThumbFailureFresh(now + 1, now, ttl))
        assertFalse(isThumbFailureFresh(now + 60_000, now, ttl))
        assertFalse(isThumbFailureFresh(now + 86_400_000, now, ttl))
        assertTrue(isThumbFailureFresh(now, now, ttl))
    }

    @Test
    fun `kunci thumbnail diturunkan dari nama berkas cache`() {
        // Issue #1649: hapus di bawah kunci yang sama dengan saji —
        // kunci harus cocok dengan nama berkas yang ditulis
        // getOrCreateThumb (`<key>.jpg`, `<key>.once.jpg` #1390/#1418,
        // staging `<key>.jpg.tmp`).
        assertEquals("abc123", thumbKeyOfFile("abc123.jpg"))
        assertEquals("abc123", thumbKeyOfFile("abc123.once.jpg"))
        assertEquals("abc123", thumbKeyOfFile("abc123.jpg.tmp"))
        assertEquals("aneh", thumbKeyOfFile("aneh"))
        assertEquals("x.png", thumbKeyOfFile("x.png"))
    }

    @Test
    fun `decode cepat di bawah deadline mengembalikan nilainya`() {
        // Issue #1891: jalur cepat tidak berubah — nilai decode lolos.
        val executor = java.util.concurrent.Executors.newSingleThreadExecutor()
        try {
            assertEquals(42, runThumbDecodeWithDeadline(executor, timeoutMs = 2_000L) { 42 })
            assertEquals(THUMB_DECODE_TIMEOUT_MS, 3_000L)
            assertEquals(THUMB_DECODE_THREADS, 3)
            assertEquals(THUMB_DECODE_QUEUE_MAX, 8)
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun `decode lambat melewati deadline mengembalikan null dengan cepat`() {
        // Issue #1891: inti perbaikan — decode yang menggantung (video
        // korup) tidak boleh menahan pemanggil tanpa batas; pemanggil
        // kembali sesudah deadline, bukan sesudah block selesai.
        val executor = java.util.concurrent.Executors.newSingleThreadExecutor()
        try {
            val start = System.nanoTime()
            val result = runThumbDecodeWithDeadline(executor, timeoutMs = 200L) {
                Thread.sleep(10_000L)
                "tak pernah sampai"
            }
            val elapsedMs = (System.nanoTime() - start) / 1_000_000
            assertNull(result)
            assertTrue("kembali sesudah deadline, bukan sesudah block: ${elapsedMs}ms", elapsedMs < 5_000L)
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun `vonis pool menggantung hanya bila semua thread sibuk melewati ambang`() {
        // Issue #1922: predikat murni di balik penggantian pool — satu
        // thread sibuk saja bukan bukti menggantung, decode sehat memang
        // memakai satu slot penuh sampai selesai.
        assertTrue(isThumbDecodePoolStuck(3, 6_000L, THUMB_DECODE_STUCK_MS))
        assertTrue(isThumbDecodePoolStuck(3, 60_000L, THUMB_DECODE_STUCK_MS))
        assertFalse(isThumbDecodePoolStuck(2, 60_000L, THUMB_DECODE_STUCK_MS))
        assertFalse(isThumbDecodePoolStuck(3, 5_999L, THUMB_DECODE_STUCK_MS))
        assertFalse(isThumbDecodePoolStuck(0, 0L, THUMB_DECODE_STUCK_MS))
        assertEquals(THUMB_DECODE_TIMEOUT_MS * 2, THUMB_DECODE_STUCK_MS)
    }

    @Test
    fun `umur tugas berjalan tertua dihitung dari cap mulai`() {
        // Issue #1922: -1 bila tak ada tugas berjalan, yang tertua menang.
        val now = 10_000_000_000L
        assertEquals(-1L, oldestThumbDecodeRunningMs(emptyList(), now))
        assertEquals(500L, oldestThumbDecodeRunningMs(listOf(now - 500_000_000L), now))
        val tiga = listOf(now - 500_000_000L, now - 2_000_000_000L, now - 100_000_000L)
        assertEquals(2_000L, oldestThumbDecodeRunningMs(tiga, now))
    }

    @Test
    fun `pool pensiun pulih hanya bila tak ada tugas berjalan antre atau tercatat`() {
        // Issue #1952: predikat murni di balik pemakaian-ulang generasi
        // pensiun — satu tugas tersisa saja (berjalan, antre, atau cap
        // startedAt yang belum dibersihkan) berarti pool belum pulih.
        assertTrue(isThumbDecodePoolRecovered(0, 0, 0))
        assertFalse(isThumbDecodePoolRecovered(1, 0, 0))
        assertFalse(isThumbDecodePoolRecovered(0, 1, 0))
        assertFalse(isThumbDecodePoolRecovered(0, 0, 1))
        assertFalse(isThumbDecodePoolRecovered(3, 8, 3))
        assertEquals(2, THUMB_DECODE_MAX_RETIRED_POOLS)
        // isRecovered() pada executor menganggur: tak ada tugas berjalan,
        // antre, maupun cap tercatat — benar-benar pulih.
        val idle = newThumbDecodeExecutor()
        try {
            assertTrue(idle.isRecovered())
        } finally {
            idle.shutdownNow()
        }
    }

    @Test
    fun `pool decode yang menggantung diganti - request berikut lolos`() {
        // Issue #1922: inti perbaikan — 3 decode yang menggantung di MMR
        // natif (di sini ditiru tugas yang mengabaikan interupsi, seperti
        // MMR) tidak boleh menghabiskan thumbnail selamanya; submit
        // berikut harus lolos lewat pool pengganti yang segar. Jalur yang
        // dilalui tes ini: liveExecutor() -> replaceIfCurrent() (pool
        // diganti), pool baru lewat newThumbDecodeExecutor(), dan
        // beforeExecute()/afterExecute() tugas cepat di pool pengganti.
        val pool = ThumbDecodePool(stuckAfterMs = 200L)
        repeat(THUMB_DECODE_THREADS) {
            val start = System.nanoTime()
            val result = runThumbDecodeWithDeadline(pool.liveExecutor(), timeoutMs = 100L) {
                // Tiru MMR natif yang menggantung: cancel(true) menginterupsi,
                // tetapi tugas mengabaikannya dan terus menggantung.
                val end = System.nanoTime() + 30_000_000_000L
                while (System.nanoTime() < end) {
                    try {
                        Thread.sleep(100L)
                    } catch (_: InterruptedException) {
                        // Abaikan, seperti MMR natif — lanjut menggantung.
                    }
                }
                1
            }
            val elapsedMs = (System.nanoTime() - start) / 1_000_000
            assertNull(result)
            assertTrue("pemanggil kembali sesudah deadline, bukan sesudah block: ${elapsedMs}ms", elapsedMs < 5_000L)
        }
        // Ketiga thread pool pertama kini menggantung melewati ambang 200ms;
        // request berikut harus lolos lewat pool pengganti, bukan 404 selamanya.
        assertEquals(7, runThumbDecodeWithDeadline(pool.liveExecutor(), timeoutMs = 2_000L) { 7 })
    }

    @Test
    fun `penggantian pool dibatasi - generasi yatim tak tumbuh tanpa batas`() {
        // Issue #1952: inti perbaikan — tiap batch 3 decode menggantung
        // dulu menambah 3 thread daemon yatim tanpa batas (pool lama
        // "SENGAJA tidak di-shutdown" dan tak pernah dihitung). Dengan
        // maxRetiredPools = 1, penggantian kedua ditolak: liveExecutor
        // mengembalikan pool yang sama dan request gagal cepat (null),
        // bukan membuat pool ketiga.
        val pool = ThumbDecodePool(stuckAfterMs = 200L, maxRetiredPools = 1)
        repeat(THUMB_DECODE_THREADS) {
            val result = runThumbDecodeWithDeadline(pool.liveExecutor(), timeoutMs = 100L) {
                val end = System.nanoTime() + 30_000_000_000L
                while (System.nanoTime() < end) {
                    try {
                        Thread.sleep(100L)
                    } catch (_: InterruptedException) {
                        // Abaikan, seperti MMR natif — lanjut menggantung.
                    }
                }
                1
            }
            assertNull(result)
        }
        // Generasi pertama diganti sekali dan kini pensiun (1 = batas).
        val gen1 = pool.liveExecutor()
        assertEquals(1, pool.retiredCount())
        // Gantung ketiga thread generasi pengganti juga.
        repeat(THUMB_DECODE_THREADS) {
            val result = runThumbDecodeWithDeadline(pool.liveExecutor(), timeoutMs = 100L) {
                val end = System.nanoTime() + 30_000_000_000L
                while (System.nanoTime() < end) {
                    try {
                        Thread.sleep(100L)
                    } catch (_: InterruptedException) {
                        // Abaikan, seperti MMR natif — lanjut menggantung.
                    }
                }
                1
            }
            assertNull(result)
        }
        // Batas tercapai dan semua pensiun masih menggantung: penggantian
        // ditolak — pool yang sama, bukan pool baru; pensiun tetap 1.
        assertSame(gen1, pool.liveExecutor())
        assertEquals(1, pool.retiredCount())
        // Request berikut gagal cepat (null sesudah deadline), bukan
        // menambah thread baru.
        val start = System.nanoTime()
        assertNull(runThumbDecodeWithDeadline(pool.liveExecutor(), timeoutMs = 2_000L) { 7 })
        val elapsedMs = (System.nanoTime() - start) / 1_000_000
        assertTrue("gagal cepat sesudah deadline, bukan sesudah block: ${elapsedMs}ms", elapsedMs < 5_000L)
    }

    @Test
    fun `pool pensiun yang pulih dipakai lagi bukan dibuatkan pengganti baru`() {
        // Issue #1952: generasi pensiun bukan sampah sekali pakai — bila
        // MMR natif akhirnya kembali, thread-nya bebas dan pool itu
        // dipakai lagi sebagai pengganti, jadi batch gantung berikutnya
        // tidak menambah thread baru. Identitas objek membuktikannya:
        // executor sesudah penggantian kedua adalah generasi pertama.
        val pool = ThumbDecodePool(stuckAfterMs = 200L, maxRetiredPools = 1)
        val gen0 = pool.liveExecutor()
        // Gantung gen0 sebentar saja (700ms, abaikan interupsi seperti
        // MMR) — cukup melewati ambang 200ms untuk memicu penggantian,
        // tetapi pulih sendiri tak lama sesudahnya.
        repeat(THUMB_DECODE_THREADS) {
            val result = runThumbDecodeWithDeadline(pool.liveExecutor(), timeoutMs = 100L) {
                val end = System.nanoTime() + 700_000_000L
                while (System.nanoTime() < end) {
                    try {
                        Thread.sleep(100L)
                    } catch (_: InterruptedException) {
                        // Abaikan, seperti MMR natif — lanjut menggantung.
                    }
                }
                1
            }
            assertNull(result)
        }
        val gen1 = pool.liveExecutor()
        assertNotSame(gen0, gen1)
        assertEquals(1, pool.retiredCount())
        // Tunggu gen0 pulih: tugas 700ms-nya selesai (terakhir mulai
        // ~200ms sesudah yang pertama, jadi selesai ~900ms sesudah
        // awal; tidur 900ms dari sini memberi margin lebar).
        Thread.sleep(900L)
        // Gantung ketiga thread generasi pengganti (30 detik, seperti MMR).
        repeat(THUMB_DECODE_THREADS) {
            val result = runThumbDecodeWithDeadline(pool.liveExecutor(), timeoutMs = 100L) {
                val end = System.nanoTime() + 30_000_000_000L
                while (System.nanoTime() < end) {
                    try {
                        Thread.sleep(100L)
                    } catch (_: InterruptedException) {
                        // Abaikan, seperti MMR natif — lanjut menggantung.
                    }
                }
                1
            }
            assertNull(result)
        }
        // Penggantian berikut memakai lagi gen0 yang sudah pulih
        // (bukan pool baru), dan gen1 kini yang pensiun (tetap 1).
        assertSame(gen0, pool.liveExecutor())
        assertEquals(1, pool.retiredCount())
    }

    @Test
    fun `decode bawaan memakai pool penyembuh-diri bukan executor tetap`() {
        // Issue #1922: penjaga struktural — executor bawaan
        // runThumbDecodeWithDeadline harus lewat thumbDecodePool.liveExecutor(),
        // bukan val executor tetap yang tak pernah diganti.
        val found = SourceLocator.findSource("src/main/java/com/tasirin/httpdownloadmanager/remote/ServerThumbnail.kt")
        assertTrue("ServerThumbnail.kt tidak ditemukan", found != null)
        val src = found!!.readText()
        val wiring = "executor: ExecutorService = thumbDecodePool.liveExecutor(),"
        assertTrue("executor bawaan harus liveExecutor() penyembuh-diri", src.contains(wiring))
        assertFalse("executor tetap by lazy tidak boleh tersisa", src.contains("by lazy"))
    }

    @Test
    fun `executor jenuh atau mati mengembalikan null bukan melempar`() {
        // Issue #1891: pool jenuh (32 video korup bersamaan) harus gagal
        // cepat per request, bukan menumpuk tugas yatim / melempar ke
        // serveThumb.
        val executor = java.util.concurrent.Executors.newSingleThreadExecutor().also { it.shutdown() }
        assertNull(runThumbDecodeWithDeadline(executor, timeoutMs = 2_000L) { 1 })
    }

    @Test
    fun `block yang melempar mengembalikan null`() {
        // Issue #1891: generateThumb sendiri menelan exception, tapi
        // bila block apa pun melempar, deadline-helper tidak boleh
        // melemparkannya ke pemanggil — vonisnya "tak bisa disimpulkan".
        val executor = java.util.concurrent.Executors.newSingleThreadExecutor()
        try {
            assertNull(runThumbDecodeWithDeadline(executor, timeoutMs = 2_000L) { throw IllegalStateException("boom") })
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun `generateThumb di withThumbFile berjalan lewat deadline executor`() {
        // Issue #1891: penjaga struktural — decode MMR di withThumbFile
        // (satu-satunya pemanggil generateThumb; dipakai serveThumb dan
        // galeri native) harus lewat runThumbDecodeWithDeadline, bukan
        // panggilan sinkron langsung. Komentar tak dihitung: cek bentuk
        // pemanggilan dengan kurung kurawal pembuka.
        val found = SourceLocator.findSource("src/main/java/com/tasirin/httpdownloadmanager/remote/ServerThumbnail.kt")
        assertTrue("ServerThumbnail.kt tidak ditemukan", found != null)
        val src = found!!.readText()
        val start = src.indexOf("internal fun <T> withThumbFile(")
        assertTrue("withThumbFile tidak ditemukan", start >= 0)
        val end = src.indexOf("\ninternal fun ", start + 1)
        val body = if (end >= 0) src.substring(start, end) else src.substring(start)
        val wrapped = body.indexOf("runThumbDecodeWithDeadline {")
        val direct = body.indexOf("generateThumb(ctx, raw")
        assertTrue("generateThumb di withThumbFile harus lewat runThumbDecodeWithDeadline", wrapped >= 0 && direct > wrapped)
    }

    @Test
    fun `placeholder thumbnail dikenali dari namanya saja`() {
        // Issue #2069: penanda placeholder murni — berkasnya satu untuk
        // semua video, jadi nama adalah identitasnya; kunci cache video
        // (`<sha>.jpg`) tak pernah cocok.
        assertTrue(isThumbPlaceholderFile(java.io.File("placeholder.jpg")))
        assertTrue(isThumbPlaceholderFile(java.io.File("thumbs/placeholder.jpg")))
        assertFalse(isThumbPlaceholderFile(java.io.File("abc123.jpg")))
        assertFalse(isThumbPlaceholderFile(java.io.File("placeholder.jpg.tmp")))
        assertFalse(isThumbPlaceholderFile(java.io.File("placeholder.png")))
        assertEquals("placeholder.jpg", THUMB_PLACEHOLDER_NAME)
        assertEquals(480, THUMB_PLACEHOLDER_WIDTH)
        assertEquals(270, THUMB_PLACEHOLDER_HEIGHT)
    }

    @Test
    fun `placeholder thumbnail tidak ikut ter-cache peramban`() {
        // Issue #2805: placeholder wajib no-store agar request
        // berikut mengulang decode; thumbnail asli tetap 300 detik.
        assertEquals("no-store", thumbCacheControl(true))
        assertEquals("private, max-age=300", thumbCacheControl(false))
        // Wiring: serveThumb menilai placeholder dari berkas yang
        // dibuka dan memasang header lewat helper ini.
        val src = SourceLocator.findSource(
            "src/main/java/com/tasirin/httpdownloadmanager/remote/HttpControlServer.kt"
        )!!.readText()
        assertTrue(src.contains("isThumbPlaceholderFile(thumb)"))
        assertTrue(src.contains("thumbCacheControl(isPlaceholder)"))
    }

    @Test
    fun `decode yang tak bisa disimpulkan menyajikan placeholder bukan null diam-diam`() {
        // Issue #2069: inti perbaikan — bila pool decode jenuh karena
        // batas generasi pensiun #1952 (atau antrean penuh/deadline
        // habis), withThumbFile tak lagi mengembalikan null (404
        // diam-diam) melainkan menjalankan block atas placeholder
        // generik; video sehat tetap terlihat di galeri sampai pool
        // pulih. Placeholder juga tak boleh dicatat sebagai kegagalan:
        // thumbPlaceholderFile tak menyentuh thumbFailures, jadi
        // request berikut mengulang decode aslinya (retry).
        val found = SourceLocator.findSource("src/main/java/com/tasirin/httpdownloadmanager/remote/ServerThumbnail.kt")
        assertTrue("ServerThumbnail.kt tidak ditemukan", found != null)
        val src = found!!.readText()
        val start = src.indexOf("internal fun <T> withThumbFile(")
        assertTrue("withThumbFile tidak ditemukan", start >= 0)
        val end = src.indexOf("\ninternal fun ", start + 1)
        val body = if (end >= 0) src.substring(start, end) else src.substring(start)
        assertTrue(
            "decode null harus jatuh ke placeholder, bukan return null",
            body.contains("} ?: return@withThumbLock thumbPlaceholderFile(ctx)?.let(block)")
        )
        val phStart = src.indexOf("internal fun thumbPlaceholderFile(")
        assertTrue("thumbPlaceholderFile tidak ditemukan", phStart >= 0)
        val phEnd = src.indexOf("\ninternal fun ", phStart + 1)
        val phBody = if (phEnd >= 0) src.substring(phStart, phEnd) else src.substring(phStart)
        assertFalse("placeholder tak boleh dicatat di cache kegagalan", phBody.contains("thumbFailures"))
        assertFalse("placeholder tak boleh ditulis di bawah kunci video", phBody.contains("\$key.jpg"))
    }

    @Test
    fun `placeholder ditulis lewat staging lalu rename bukan langsung ke berkas final`() {
        // Issue #2090: placeholder dulu ditulis langsung ke
        // placeholder.jpg lewat FileOutputStream(file) — proses yang
        // mati di tengah compress meninggalkan JPEG setengah-tulis yang
        // lolos cek panjang > 0 dan dianggap valid selamanya, dan
        // pembaca bersamaan bisa membuka berkas yang masih ditulis.
        // Kini tulis lewat staging placeholder.jpg.tmp lalu rename
        // atomik (pola yang sama dengan thumbnail biasa): yang terlihat
        // pembaca selalu berkas utuh, dan tulis yang gagal tak pernah
        // menyentuh (apalagi menghapus) berkas final lama yang valid.
        val found = SourceLocator.findSource("src/main/java/com/tasirin/httpdownloadmanager/remote/ServerThumbnail.kt")
        assertTrue("ServerThumbnail.kt tidak ditemukan", found != null)
        val src = found!!.readText()
        val phStart = src.indexOf("internal fun thumbPlaceholderFile(")
        assertTrue("thumbPlaceholderFile tidak ditemukan", phStart >= 0)
        val phEnd = src.indexOf("\ninternal fun ", phStart + 1)
        val phBody = if (phEnd >= 0) src.substring(phStart, phEnd) else src.substring(phStart)
        assertTrue(
            "placeholder harus ditulis ke berkas staging .tmp",
            phBody.contains("THUMB_PLACEHOLDER_NAME.tmp")
        )
        assertTrue(
            "staging harus difinalisasi lewat rename ke berkas final",
            phBody.contains("staging.renameTo(file)")
        )
        assertFalse(
            "placeholder tak boleh lagi ditulis langsung ke berkas final",
            phBody.contains("FileOutputStream(file)")
        )
        assertFalse(
            "tulis gagal tak boleh menghapus berkas final lama yang valid",
            phBody.contains("if (drawn.isFailure)")
        )
    }

    @Test
    fun `hapus thumbnail tua di bawah kunci, yang segar dipertahankan`() {
        // Issue #1649: cek umur + hapus harus atomik di dalam kunci
        // per-thumbnail (bukan cek di luar lalu hapus polos) — di sini
        // diuji vonis umurnya pada berkas nyata; serialisasi lawan saji
        // dibuktikan probe model kunci (probe_1649.py).
        val day = 24L * 60 * 60 * 1000
        val now = System.currentTimeMillis()
        val dir = java.nio.file.Files.createTempDirectory("thumb1649").toFile()
        try {
            val old = java.io.File(dir, "aa.jpg").apply {
                writeText("lama")
                setLastModified(now - 8 * day)
            }
            val fresh = java.io.File(dir, "bb.jpg").apply {
                writeText("baru")
                setLastModified(now - 1 * day)
            }
            val edge = java.io.File(dir, "cc.jpg").apply {
                writeText("tepi")
                setLastModified(now - 7 * day)
            }
            assertTrue(deleteThumbCacheFileIfOld(old, now, 7 * day))
            assertFalse(old.exists())
            assertFalse(deleteThumbCacheFileIfOld(fresh, now, 7 * day))
            assertTrue(fresh.exists())
            // Tepat 7 hari TIDAK lebih tua (batas eksklusif, sama seperti
            // kode lama: now - modified > maxAge).
            assertFalse(deleteThumbCacheFileIfOld(edge, now, 7 * day))
            assertTrue(edge.exists())
            // Berkas yang sudah tak ada -> false, bukan lempar.
            assertFalse(deleteThumbCacheFileIfOld(old, now, 7 * day))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `prune thumbnail menghapus lewat kunci dan menghormati mtime korban`() {
        // Issue #2463: korban prune dihapus di dalam kunci
        // per-thumbnail; berkas yang dibuat ulang sesudah dipilih
        // (mtime berubah) tidak ikut terhapus.
        val dir = java.nio.file.Files.createTempDirectory("thumb2463").toFile()
        try {
            val victim = java.io.File(dir, "aa.jpg").apply {
                writeText("lama")
                setLastModified(1_000_000L)
            }
            val regenerated = java.io.File(dir, "bb.jpg").apply {
                writeText("baru")
                setLastModified(2_000_000L)
            }
            assertTrue(deleteThumbCacheFileLocked(victim, 1_000_000L))
            assertFalse(victim.exists())
            assertFalse(deleteThumbCacheFileLocked(regenerated, 1_000_000L))
            assertTrue(regenerated.exists())
            // Sudah tak ada -> false, bukan lempar.
            assertFalse(deleteThumbCacheFileLocked(victim, 1_000_000L))
            // Wiring: pruneThumbCache memakai helper berkunci dan
            // mengecualikan placeholder, bukan delete() langsung.
            val src = com.tasirin.httpdownloadmanager.SourceLocator.findSource(
                "src/main/java/com/tasirin/httpdownloadmanager/remote/HttpControlServer.kt"
            )!!.readText()
            val start = src.indexOf("private fun pruneThumbCache()")
            assertTrue(start >= 0)
            val body = src.substring(start, src.indexOf("\n    private ", start + 10))
            assertTrue(body.contains("deleteThumbCacheFileLocked("))
            assertTrue(body.contains("isThumbPlaceholderFile("))
            assertFalse(body.contains("forEach { it.delete() }"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `placeholder gagal finalize tak lagi menghapus berkas final lama`() {
        // Issue #2162: pola lama menghapus file (placeholder lama yang
        // masih sah) bila rename pertama gagal, lalu mencoba rename
        // kedua — proses yang mati di antaranya meninggalkan cache
        // hilang. Kini satu rename atomik tanpa delete() pendahulu:
        // rename gagal membiarkan berkas lama utuh dan melempar.
        val found = SourceLocator.findSource("src/main/java/com/tasirin/httpdownloadmanager/remote/ServerThumbnail.kt")
        assertTrue("ServerThumbnail.kt tidak ditemukan", found != null)
        val src = found!!.readText()
        val phStart = src.indexOf("internal fun thumbPlaceholderFile(")
        assertTrue("thumbPlaceholderFile tidak ditemukan", phStart >= 0)
        val phEnd = src.indexOf("\ninternal fun ", phStart + 1)
        val phBody = if (phEnd >= 0) src.substring(phStart, phEnd) else src.substring(phStart)
        assertFalse(
            "finalisasi placeholder tak boleh menghapus berkas final lama",
            phBody.contains("file.delete()")
        )
        assertEquals(
            "placeholder hanya boleh satu kali rename staging ke final (tanpa coba-ulang sesudah hapus)",
            1, phBody.split("staging.renameTo(file)").size - 1
        )
    }

    @Test
    fun `thumbnail gagal finalize tak lagi menghapus cache target yang masih sah`() {
        // Issue #2162: pola lama menghapus serveTarget bila rename
        // pertama gagal lalu mencoba rename kedua, DAN onFailure
        // menghapus serveTarget tanpa syarat — bila compress gagal
        // sebelum rename apa pun, yang dihapus adalah cache lama yang
        // masih sah. Kini satu rename atomik tanpa delete() pendahulu,
        // dan onFailure hanya menghapus bila rename SUDAH mengganti
        // target dengan berkas baru yang rusak (penanda replacedTarget).
        val found = SourceLocator.findSource("src/main/java/com/tasirin/httpdownloadmanager/remote/ServerThumbnail.kt")
        assertTrue("ServerThumbnail.kt tidak ditemukan", found != null)
        val src = found!!.readText()
        val start = src.indexOf("internal fun <T> withThumbFile(")
        assertTrue("withThumbFile tidak ditemukan", start >= 0)
        val end = src.indexOf("\ninternal fun ", start + 1)
        val body = if (end >= 0) src.substring(start, end) else src.substring(start)
        assertEquals(
            "hanya boleh satu kali rename staging ke target (tanpa coba-ulang sesudah hapus)",
            1, body.split("staging.renameTo(serveTarget)").size - 1
        )
        assertEquals(
            "serveTarget hanya boleh dihapus sekali, dan hanya bila sudah terganti",
            1, body.split("serveTarget.delete()").size - 1
        )
        assertTrue(
            "hapus serveTarget di onFailure harus dijaga penanda replacedTarget",
            body.contains("if (replacedTarget) runCatching { serveTarget.delete() }")
        )
    }

    @Test
    fun `decode thumbnail dan durasi lewat FD tanpa follow`() {
        // Issue #2466: setDataSource(path) mengikuti symlink yang
        // ditanam sesudah cek izin; kedua decode wajib membuka
        // O_NOFOLLOW + verifikasi induk lalu memberi FD ke MMR.
        fun srcOf(rel: String): String =
            SourceLocator.findSource(rel)!!.readText()
        val thumb = srcOf(
            "src/main/java/com/tasirin/httpdownloadmanager/remote/ServerThumbnail.kt"
        )
        val durations = srcOf(
            "src/main/java/com/tasirin/httpdownloadmanager/remote/ServerVideoDurations.kt"
        )
        assertTrue(thumb.contains("internal fun openVideoNoFollow("))
        assertTrue(thumb.contains("openNoFollowInput(file)"))
        assertTrue(thumb.contains("dirStillCanonical(parent, parentCanon)"))
        assertTrue(thumb.contains("mmr.setDataSource(opened.fd)"))
        assertFalse(thumb.contains("mmr.setDataSource(path)"))
        assertTrue(durations.contains("openVideoNoFollow(file, isFsPathAllowed)"))
        assertTrue(durations.contains("mmr.setDataSource(opened.fd)"))
        assertFalse(durations.contains("mmr.setDataSource(file.absolutePath)"))
    }

    @Test
    fun `thumbnail disajikan private bukan public`() {
        // Issue #2747: endpoint thumbnail ber-PIN; Cache-Control
        // public mengizinkan cache bersama menyimpan salinannya.
        val src = SourceLocator.findSource(
            "src/main/java/com/tasirin/httpdownloadmanager/remote/HttpControlServer.kt"
        )!!.readText()
        // Issue #2805: nilai dipilih thumbCacheControl dari
        // penanda placeholder; asli tetap private 300 detik.
        assertTrue(src.contains("thumbCacheControl(isPlaceholder)"))
        assertFalse(src.contains("\"Cache-Control\", \"public"))
        val thumb = SourceLocator.findSource(
            "src/main/java/com/tasirin/httpdownloadmanager/remote/ServerThumbnail.kt"
        )!!.readText()
        assertTrue(thumb.contains("\"private, max-age=300\""))
        assertTrue(thumb.contains("\"no-store\""))
    }
}
