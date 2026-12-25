package com.tasirin.httpdownloadmanager.remote

import com.tasirin.httpdownloadmanager.SourceLocator
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ServerVideoDurationsTest {

    @Test
    fun `prune cache besar - sisakan TARGET_ENTRIES`() {
        val cache = JSONObject()
        repeat(2500) { cache.put("token-$it", it.toLong()) }
        val pruned = ServerVideoDurations.prune(cache)
        assertTrue(pruned.length() <= ServerVideoDurations.TARGET_ENTRIES)
        assertTrue(pruned.length() > 0)
    }

    @Test
    fun `prune cache kecil - tidak berubah`() {
        val cache = JSONObject().put("a", 1L)
        assertEquals(cache, ServerVideoDurations.prune(cache))
    }

    @Test
    fun `prune menegakkan anggaran byte untuk kunci panjang`() {
        // Issue #940: 2000 entri berkunci 300 char terserialisasi
        // ~620KB — melewati plafon muat 512KB sehingga seluruh cache
        // dibuang di start dingin. Prune byte menyisakan himpunan
        // yang JSON-nya muat di bawah plafon.
        val cache = JSONObject()
        repeat(2000) { cache.put("k".repeat(300) + it, 123456L) }
        val pruned = ServerVideoDurations.prune(cache)
        assertTrue(pruned.length() < 2000)
        assertTrue(pruned.length() > 0)
        assertTrue(pruned.toString().length <= 524_288)
    }

    @Test
    fun `prune mengevakuasi seq terkecil tanpa peduli urutan sisip`() {
        // Issue #1388: korban eviksi hanya ditentukan seq di dalam
        // nilai — jar org.json tak menjamin urutan keys(), jadi uji
        // TIDAK PERNAH mengasersi urutan keys(); yang diasersi isi
        // hasil prune. Entri disisipkan dengan seq ACAK (deterministik
        // via Random(42)): yang selamat harus tepat TARGET entri
        // ber-seq terbesar. Dibuktikan port-1388-fix.py skenario A.
        val seqs = (0 until ServerVideoDurations.MAX_ENTRIES + 2).shuffled(kotlin.random.Random(42))
        val cache = JSONObject()
        for (s in seqs) {
            cache.put(
                "token-$s",
                JSONObject().put("d", s.toLong()).put("s", s.toLong())
            )
        }
        val pruned = ServerVideoDurations.prune(cache)
        assertEquals(ServerVideoDurations.TARGET_ENTRIES, pruned.length())
        for (s in 0..501) assertFalse("token-$s harus tereviksi", pruned.has("token-$s"))
        for (s in 502 until ServerVideoDurations.MAX_ENTRIES + 2) {
            assertTrue("token-$s harus selamat", pruned.has("token-$s"))
        }
    }

    @Test
    fun `readDuration menyegarkan seq entri kena-hit saja`() {
        // Issue #1420: ekspektasi dibuktikan port-1420.py (port 1:1).
        val kosong = JSONObject()
        assertEquals(0L, ServerVideoDurations.readDuration(kosong, "tak-ada", 10L))
        assertEquals(0, kosong.length())

        val cache = JSONObject()
            .put("fav", JSONObject().put("d", 5000L).put("s", 3L))
            .put("lain", JSONObject().put("d", 7000L).put("s", 9L))
        assertEquals(5000L, ServerVideoDurations.readDuration(cache, "fav", 10L))
        assertEquals(10L, ServerVideoDurations.seqOf(cache.opt("fav")))
        assertEquals(9L, ServerVideoDurations.seqOf(cache.opt("lain")))

        // Durasi 0 tersimpan bukan hit: seq tidak disegarkan.
        val nol = JSONObject().put("nol", JSONObject().put("d", 0L).put("s", 4L))
        assertEquals(0L, ServerVideoDurations.readDuration(nol, "nol", 10L))
        assertEquals(4L, ServerVideoDurations.seqOf(nol.opt("nol")))

        // Nilai Long warisan terbaca dan dinormalkan ke objek ber-seq baru.
        val warisan = JSONObject().put("lama", 123456L)
        assertEquals(123456L, ServerVideoDurations.readDuration(warisan, "lama", 7L))
        assertEquals(7L, ServerVideoDurations.seqOf(warisan.opt("lama")))
    }

    @Test
    fun `entri yang disegarkan dengan seq baru lolos prune berikutnya`() {
        // Entri tertua (seq 0) yang baru di-probe ulang membawa seq
        // terbesar lewat putRefreshed, jadi prune membuang seq
        // terkecil berikutnya (1) lebih dulu. Ekspektasi dibuktikan
        // port-1388-fix.py skenario B.
        val cache = JSONObject()
        repeat(ServerVideoDurations.MAX_ENTRIES + 2) {
            cache.put(
                "token-$it",
                JSONObject().put("d", it.toLong()).put("s", it.toLong())
            )
        }
        ServerVideoDurations.putRefreshed(cache, "token-0", 999L, 5000L)
        val pruned = ServerVideoDurations.prune(cache)
        assertEquals(ServerVideoDurations.TARGET_ENTRIES, pruned.length())
        assertTrue(pruned.has("token-0"))
        assertFalse(pruned.has("token-1"))
        assertEquals(999L, ServerVideoDurations.durationOf(pruned, "token-0"))
    }

    @Test
    fun `nilai Long warisan terbaca benar dan tereviksi paling dulu`() {
        // Berkas lama menyimpan Long polos: durationOf membacanya
        // sebagai durasinya sendiri, dan seqOf memberinya urutan
        // terkecil sehingga prune mengevaksinya sebelum nilai objek
        // mana pun — termasuk objek ber-seq 0. Dibuktikan
        // port-1388-fix.py skenario C.
        val legacy = JSONObject().put("lama", 123456L)
        assertEquals(123456L, ServerVideoDurations.durationOf(legacy, "lama"))
        assertEquals(
            Long.MIN_VALUE,
            ServerVideoDurations.seqOf(legacy.opt("lama"))
        )
        val cache = JSONObject().put("warisan", 42L)
        repeat(ServerVideoDurations.MAX_ENTRIES) {
            cache.put(
                "token-$it",
                JSONObject().put("d", it.toLong()).put("s", it.toLong())
            )
        }
        val pruned = ServerVideoDurations.prune(cache)
        assertFalse(pruned.has("warisan"))
        assertFalse(pruned.has("token-0"))
        assertTrue(pruned.has("token-1999"))
    }

    @Test
    fun `keyFor memasang cap ubah pada token`() {
        // #417: cap berubah -> kunci berubah -> durasi lama tak terwarisi.
        // #441: ukuran ikut dikunci — cap sama tetapi ukuran beda
        // (penggantian penjaga mtime) tetap menghasilkan kunci beda.
        assertEquals("f:abc@123:1000", ServerVideoDurations.keyFor("f:abc", 123L, 1000L))
        assertTrue(
            ServerVideoDurations.keyFor("f:abc", 123L, 1000L) !=
                ServerVideoDurations.keyFor("f:abc", 456L, 1000L)
        )
        assertTrue(
            ServerVideoDurations.keyFor("f:abc", 123L, 1000L) !=
                ServerVideoDurations.keyFor("f:abc", 123L, 2000L)
        )
        // Cap tak tersedia jatuh ke token polos seperti perilaku lama.
        assertEquals("f:abc", ServerVideoDurations.keyFor("f:abc", 0L, 1000L))
        assertEquals("f:abc", ServerVideoDurations.keyFor("f:abc", -5L, 1000L))
    }

    @Test
    fun `probe failure dalam TTL - throttled`() {
        val ttl = ServerVideoDurations.PROBE_FAILURE_TTL_MS
        val now = System.currentTimeMillis()
        assertTrue(ServerVideoDurations.isProbeFailureThrottled(now - 1000, now, ttl))
        assertFalse(ServerVideoDurations.isProbeFailureThrottled(now - ttl - 1, now, ttl))
        assertFalse(ServerVideoDurations.isProbeFailureThrottled(null, now, ttl))
        // Issue #1389: stempel di masa depan (jam mundur) tidak
        // menahan probe ulang; port Python port-1389 membuktikannya.
        assertFalse(ServerVideoDurations.isProbeFailureThrottled(now + 60_000, now, ttl))
        assertTrue(ServerVideoDurations.isProbeFailureThrottled(now, now, ttl))
    }

    @Test
    fun `save gagal finalize tak lagi menghapus cache durasi lama`() {
        // Issue #2162: pola lama menghapus file (cache durasi lama yang
        // masih sah) bila rename pertama gagal, lalu mencoba rename
        // kedua — proses yang mati di antaranya meninggalkan cache
        // hilang. Kini satu rename atomik tanpa delete() pendahulu:
        // rename gagal membiarkan berkas lama utuh; save() berikut
        // mencoba lagi. (Hapus berkas saat cache KOSONG tetap sah —
        // itu cabang lain dan tidak disentuh.)
        val found = SourceLocator.findSource("src/main/java/com/tasirin/httpdownloadmanager/remote/ServerVideoDurations.kt")
        assertTrue("ServerVideoDurations.kt tidak ditemukan", found != null)
        val src = found!!.readText()
        val start = src.indexOf("    fun save() {")
        assertTrue("save() tidak ditemukan", start >= 0)
        val open = src.indexOf('{', start)
        var depth = 0
        var i = open
        var end = -1
        while (i < src.length) {
            when (src[i]) {
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) { end = i + 1; break }
                }
            }
            i++
        }
        assertTrue("badan save() tidak ditemukan", end >= 0)
        val body = src.substring(open, end)
        assertFalse(
            "finalisasi save tak boleh menghapus berkas cache lama",
            body.contains("runCatching { file.delete() }")
        )
        assertEquals(
            "save hanya boleh satu kali rename staging ke berkas cache (tanpa coba-ulang sesudah hapus)",
            1, body.split("staging.renameTo(file)").size - 1
        )
    }

    @Test
    fun `state cache durasi milik proses bukan instance`() {
        // Issue #2808: save instance lama tak boleh menghidupkan
        // invalidasi instance baru — generasi/cache/seq/throttle/
        // antrean simpan wajib satu untuk semua instance, jadi
        // deklarasinya hidup di companion (sebelum berkas instance),
        // bukan di badan kelas.
        val src = SourceLocator.findSource(
            "src/main/java/com/tasirin/httpdownloadmanager/remote/ServerVideoDurations.kt"
        )!!.readText()
        val fileDecl = src.indexOf("private val file = File(")
        assertTrue(fileDecl > 0)
        for (decl in listOf(
            "private val lock = Any()",
            "private var generation = 0L",
            "private var cache: JSONObject? = null",
            "private var nextSeq = 0L",
            "private val probeFailAt = HashMap<String, Long>()",
            "@Volatile private var saveQueued = false"
        )) {
            val at = src.indexOf(decl)
            assertTrue("$decl harus ada sekali di companion", at in 0 until fileDecl)
            assertEquals(1, src.split(decl).size - 1)
        }
    }
}
