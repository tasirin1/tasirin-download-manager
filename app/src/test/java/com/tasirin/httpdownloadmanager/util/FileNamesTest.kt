package com.tasirin.httpdownloadmanager.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FileNamesTest {

    @Test
    fun `safe - membuang traversal dan separator`() {
        // Issue #1681: awalan ".." hasil sanitasi ikut dinetralkan
        // dengan '_' (dulu ".._.._rahasia.txt").
        assertEquals("_.._.._rahasia.txt", FileNames.safe("../..\\rahasia.txt"))
        assertEquals("download", FileNames.safe("   "))
    }

    @Test
    fun `safe - bidi override, kontrol C1, dan awalan titik ganda dibuang`() {
        // Issue #1681: validator lengkap isFileNameValid menolak karakter
        // ini di jalur rename/remote, tetapi jalur pembuatan nama dari
        // server (resolveFinalName -> safe) meloloskannya.
        assertEquals("film.mp4_apk", FileNames.safe("film.mp4\u200Eapk"))
        assertEquals("film.mp4_apk", FileNames.safe("film.mp4\u202Eapk"))
        assertEquals("a_b.mp4", FileNames.safe("a\u0085b.mp4"))
        assertEquals("_..mp4", FileNames.safe("..mp4"))
        assertEquals("download", FileNames.safe(".."))
        // Nama bertitik satu di depan dinetralkan (issue #2710):
        // tak menjadi berkas tersembunyi.
        assertEquals("_.hidden", FileNames.safe(".hidden"))
        // Pemangkasan tak menghasilkan nama hanya-ekstensi
        // berawalan titik (issue #2778), cabang byte dan char.
        assertEquals(
            "_." + "\u6f22".repeat(79),
            FileNames.safe("\uD83D\uDE00." + "\u6f22".repeat(79))
        )
        assertEquals(
            "_." + "a".repeat(198),
            FileNames.safe("\uD83D\uDE00." + "a".repeat(198))
        )
        assertEquals("film_.mp4", FileNames.safe("film\u2060.mp4"))
        assertEquals("a_b.mp4", FileNames.safe("a\u00ADb.mp4"))
        assertEquals("a_b.mp4", FileNames.safe("a\uDB40\uDC41b.mp4"))
        // Variation selector + pemformat lain (issue #2738).
        assertEquals("a_b_c.mp4", FileNames.safe("a\uFE0Fb\u202Fc.mp4"))
        // Hasil sanitasi lolos validator lengkap.
        assertTrue(
            com.tasirin.httpdownloadmanager.remote.ServerSecurity
                .isFileNameValid(FileNames.safe("film.mp4\u202Eapk"))
        )
    }

    @Test
    fun `safe - basis berakhiran spasi tetap kena cek reserved Windows`() {
        // Issue #1477: Windows memangkas spasi/titik ekor komponen nama,
        // jadi "con .mp4" adalah nama perangkat CON di sana.
        assertEquals("_con .mp4", FileNames.safe("con .mp4"))
        assertEquals("_aux .txt", FileNames.safe("aux .txt"))
        assertEquals("_lpt1 .txt", FileNames.safe("lpt1 .txt"))
        assertEquals("_CON.mp4", FileNames.safe("CON.mp4"))
        assertEquals("_nul", FileNames.safe("nul"))
        assertEquals("console.mp4", FileNames.safe("console.mp4"))
        assertEquals("com10.mp4", FileNames.safe("com10.mp4"))
        // Truncasi 200 char menyisakan komponen pertama persis
        // reserved (issue #3065): basis awal CONX/COM1X bukan
        // reserved, hasil potongnya CON./COM1. berawalan '_'
        // dengan ekor dipangkas agar tetap 200 char.
        assertEquals(
            "_CON." + "a".repeat(195),
            FileNames.safe("CONX." + "a".repeat(196))
        )
        assertEquals(
            "_COM1." + "a".repeat(194),
            FileNames.safe("COM1X." + "a".repeat(195))
        )
        assertEquals(
            "_con." + "a".repeat(195),
            FileNames.safe("conx." + "a".repeat(196))
        )
    }

    @Test
    fun `safe - nama CJK panjang dipangkas per byte bukan char`() {
        // Batas filesystem 255 byte: 154 char tapi 304 byte (>240) wajib
        // dipangkas per byte (tanpa belah UTF-8) dengan ekstensi utuh.
        val long = "é".repeat(150) + ".mp4"
        val clean = FileNames.safe(long)
        assertTrue(clean.toByteArray(Charsets.UTF_8).size <= 240)
        assertTrue(clean.endsWith(".mp4"))
        // Nama ASCII pendek tidak berubah.
        assertEquals("video.mp4", FileNames.safe("video.mp4"))
    }

    @Test
    fun `safe - ekstensi raksasa tidak dipertahankan dan tetap di bawah batas byte`() {
        // Issue #336: ekstensi sendiri 451 byte membuat budget lama
        // negatif; hasil akhir waktu itu ekstensi utuh 451 byte (gagal
        // ENAMETOOLONG). Kini ekstensi raksasa diperlakukan sebagai
        // bagian nama: "a." (2 byte) + 79 huruf CJK (237 byte) = 239.
        val clean = FileNames.safe("a." + "あ".repeat(150))
        assertTrue(clean.toByteArray(Charsets.UTF_8).size <= 240)
        assertEquals("a." + "あ".repeat(79), clean)
    }

    @Test
    fun `safe - pangkas 200 char mempertahankan ekstensi utuh`() {
        // Issue #934 pita B: titik di posisi 197 — cara lama memotong
        // polos sehingga '.mp4' menjadi '.mp'.
        val bandB = FileNames.safe("a".repeat(197) + ".mp4")
        assertEquals(200, bandB.length)
        assertTrue(bandB.endsWith(".mp4"))
        // Pita A: titik di posisi 180 dengan ekstensi 50 — cara lama
        // menggandakan fragmen ekstensi dan menghasilkan 240 char.
        val bandA = FileNames.safe("a".repeat(180) + "." + "b".repeat(49))
        assertEquals(200, bandA.length)
        assertTrue(bandA.endsWith("." + "b".repeat(49)))
        assertEquals(1, bandA.count { it == '.' })
        // Issue #939: basis sendiri melewati 199 char (titik di
        // indeks 200+) — ekstensi tetap dipertahankan karena yang
        // digerbang panjang ekstensinya, bukan posisi titik.
        val bandC = FileNames.safe("a".repeat(201) + ".mp4")
        assertEquals(200, bandC.length)
        assertTrue(bandC.endsWith(".mp4"))
    }

    @Test
    fun `safe - potongan 200 char tak berakhir spasi atau titik (issue 1875)`() {
        // Spasi/titik di batas potong: potongan lama berakhir spasi/titik,
        // Windows memangkas ekor itu saat disalin sehingga nama berubah.
        assertEquals("a".repeat(195), FileNames.safe("a".repeat(195) + " ".repeat(10) + "b".repeat(50)))
        assertEquals("a".repeat(195) + ".mp4",
            FileNames.safe("a".repeat(195) + " ".repeat(10) + "b".repeat(50) + ".mp4"))
        assertEquals("a".repeat(195) + ".mp4",
            FileNames.safe("a".repeat(195) + ".".repeat(5) + "b".repeat(10) + ".mp4"))
    }

    @Test
    fun `safe - potongan tidak membelah pasangan surrogate`() {
        // Issue #941: emoji mengangkangi titik potong basis (potong
        // di 196 = tengah pasangan) -> potong mundur satu satuan,
        // nama terbit tanpa surrogate yatim.
        val withExt = FileNames.safe("a".repeat(195) + "😀" + "a".repeat(10) + ".mp4")
        assertEquals("a".repeat(195) + ".mp4", withExt)
        // Potong polos 200 di tengah pasangan: hasil 199 'a'.
        val plain = FileNames.safe("a".repeat(199) + "😀" + "a".repeat(10))
        assertEquals("a".repeat(199), plain)
    }

    @Test
    fun `unique - nama bebas tidak diubah`() {
        val result = FileNames.unique("video.mp4") { false }
        assertEquals("video.mp4", result)
    }

    @Test
    fun `suffixed - sufiks sebelum ekstensi dan muat 255 byte`() {
        // Issue #2576; ekspektasi port Python 1:1
        // (audit-dm-20261225-2/port-2576.py).
        assertEquals(
            "film (a1b2c3d4).mp4", FileNames.suffixed("film.mp4", "a1b2c3d4")
        )
        assertEquals("film (a1b2c3d4)", FileNames.suffixed("film", "a1b2c3d4"))
        assertEquals(".hidden (x)", FileNames.suffixed(".hidden", "x"))
        val panjang = FileNames.suffixed("a".repeat(250) + ".mp4", "a1b2c3d4")
        assertEquals(255, panjang.toByteArray(Charsets.UTF_8).size)
        assertTrue(panjang.endsWith(" (a1b2c3d4).mp4"))
    }

    @Test
    fun `sameName - beda kapital saja adalah nama yang sama (issue 2930)`() {
        // Folder FAT/exFAT tak peka kapital: kedua nama ini satu
        // berkas, jadi gerbang unik wajib menilainya sama.
        assertTrue(FileNames.sameName("Video.mp4", "video.MP4"))
        assertTrue(FileNames.sameName("video.mp4", "video.mp4"))
        assertFalse(FileNames.sameName("Video.mp4", "Video2.mp4"))
        // Admission di atas predikat ini: nama beda kapital
        // terunikkkan bersufiks, bukan lolos sebagai nama berbeda.
        val existing = listOf("Video.mp4")
        assertEquals(
            "video (1).mp4",
            FileNames.unique("video.mp4") { n ->
                existing.any { FileNames.sameName(it, n) }
            }
        )
    }

    @Test
    fun `unique - nama bentrok diberi angka`() {
        val taken = setOf("video.mp4", "video (1).mp4")
        val result = FileNames.unique("video.mp4") { it in taken }
        assertEquals("video (2).mp4", result)
    }

    @Test
    fun `unique - tanpa ekstensi`() {
        val result = FileNames.unique("video") { it == "video" }
        assertEquals("video (1)", result)
    }

    @Test
    fun `unique - ekstensi bertitik banyak tetap dipertahankan`() {
        val result = FileNames.unique("arsip.tar.gz") { it == "arsip.tar.gz" }
        assertEquals("arsip.tar (1).gz", result)
    }

    @Test
    fun `unique - tabrakan masif tetap selesai dengan fallback`() {
        // Tabrakan masif: semua nama ditolak kecuali satu kandidat
        // penghitung jauh — fungsi tetap selesai di kandidat bebas itu.
        val result = FileNames.unique("f.txt") { it != "f (u7).txt" }
        assertEquals("f (u7).txt", result)
    }

    @Test
    fun `unique - tak pernah mengembalikan nama yang taken walau sufiks baku habis`() {
        // Issue #1398: nama asli, (1)..(999), fallback UUID, dan semua
        // kandidat nanoTime ditolak — hasil tetap nama yang lolos
        // taken() (jalur terakhir dulu mengembalikan kandidat buta).
        // Dibuktikan port-1398.py (kasus C/D).
        val result = FileNames.unique("video.mp4") { it != "video (u7).mp4" }
        assertEquals("video (u7).mp4", result)
    }

    @Test
    fun `safeCut - tak membelah pasangan surrogate`() {
        assertEquals(3, FileNames.safeCut("abc", 3))
        assertEquals(3, FileNames.safeCut("abcdef", 3))
        // Emoji menempati indeks UTF-16 2..3: potong di 3 membelahnya.
        val s = "ab\uD83D\uDE00cd"
        assertEquals(2, FileNames.safeCut(s, 3))
        assertEquals(4, FileNames.safeCut(s, 4))
        assertEquals(0, FileNames.safeCut(s, 0))
    }

    @Test
    fun `take - potong aman surrogate di batas`() {
        // Issue #1234: 79 huruf + emoji (indeks 79..80) — potong 80
        // membelah pasangan, harus mundur ke 79; potong 81 utuh.
        val s = "a".repeat(79) + "\uD83D\uDE00" + "zzz"
        assertEquals("a".repeat(79), FileNames.take(s, 80))
        assertEquals("a".repeat(79) + "\uD83D\uDE00", FileNames.take(s, 81))
        assertEquals("abc", FileNames.take("abc", 80))
        assertEquals("", FileNames.take("abc", 0))
    }

    @Test
    fun `unique dan displayFolderPath - batas byte dan pengguna lain (issue 2480)`() {
        val long = "a".repeat(249) + ".mp4"
        val candidate = FileNames.unique(long) { it == long }
        assertEquals(true, candidate.toByteArray(Charsets.UTF_8).size <= 255)
        assertEquals(true, candidate.endsWith(" (1).mp4"))
        assertEquals(
            "Download",
            FileNames.displayFolderPath("/storage/emulated/10/Download")
        )
        assertEquals(
            "Download",
            FileNames.displayFolderPath("/storage/self/primary/Download")
        )
    }

    @Test
    fun `displayFolderPath - relatif ke root bersama, tanpa path absolut (issue 1670)`() {
        // Root primer: awalan /storage/emulated/0 dibuang.
        assertEquals("Download", FileNames.displayFolderPath("/storage/emulated/0/Download"))
        assertEquals(
            "Download/Musik",
            FileNames.displayFolderPath("/storage/emulated/0/Download/Musik")
        )
        // Volume sekunder: ID volume tak tampil, hanya relatifnya.
        assertEquals("Movies", FileNames.displayFolderPath("/storage/ABCD-1234/Movies"))
        // Tepat di root bersama -> "" (pemanggil memakai label umum).
        assertEquals("", FileNames.displayFolderPath("/storage/emulated/0"))
        assertEquals("", FileNames.displayFolderPath("/storage/ABCD-1234"))
        assertEquals("", FileNames.displayFolderPath("/storage"))
        // Di luar root bersama (mis. internal): segmen terakhir saja.
        assertEquals(
            "downloads",
            FileNames.displayFolderPath("/data/data/com.tasirin.httpdownloadmanager/files/downloads")
        )
        assertEquals("Download", FileNames.displayFolderPath("Download"))
        assertEquals("", FileNames.displayFolderPath(""))
        assertEquals("Download", FileNames.displayFolderPath("/storage/emulated/0/Download/"))
    }

    @Test
    fun `unique - angka melompati yang sudah terpakai`() {
        val taken = setOf("f.txt", "f (1).txt", "f (3).txt")
        val result = FileNames.unique("f.txt") { it in taken }
        assertEquals("f (2).txt", result)
    }

    @Test
    fun `unique - ekstensi raksasa kandidat tetap di bawah 255 byte (issue 2550)`() {
        val name = "a." + "x".repeat(252)
        val candidate = FileNames.unique(name) { it == name }
        assertTrue(candidate.toByteArray(Charsets.UTF_8).size <= 255)
        assertTrue(candidate.endsWith(" (1)"))
        // Tabrakan kandidat pertama menaikkan sufiks, tetap muat.
        val second = FileNames.unique(name) { it == name || it == candidate }
        assertTrue(second.toByteArray(Charsets.UTF_8).size <= 255)
        assertTrue(second.endsWith(" (2)"))
    }

    @Test
    fun `capNameBytes membersihkan ekor ekstensi dan basis reserved`() {
        // Issue #2910, ekspektasi port Python 1:1.
        assertEquals("vi.mp4", FileNames.capNameBytes("video.mp4 ", 6))
        assertEquals("abc", FileNames.capNameBytes("abc.", 3))
        assertEquals("", FileNames.capNameBytes("x".repeat(300), 0))
        assertEquals("_CON.mp4", FileNames.capNameBytes("CON.mp4", 240))
        val reserved = FileNames.capNameBytes(
            "CON" + "x".repeat(300) + "." + "e".repeat(251), 255
        )
        assertEquals("_CO." + "e".repeat(251), reserved)
        assertTrue(reserved.toByteArray(Charsets.UTF_8).size <= 255)
    }
}
