package com.tasirin.httpdownloadmanager.remote

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.attribute.BasicFileAttributes
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import kotlin.io.path.writeText
import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ZipCreatorTest {
    @get:Rule
    val temp = TemporaryFolder()

    // Pembuka berkas untuk uji JVM (issue #2034): Os di JVM hanya stub
    // yang melempar, jadi pembuka bawaan zipFile (openNoFollowInput)
    // selalu gagal di sini — uji menyuntik inputStream() polos; wiring
    // produksi (bawaan = openNoFollowInput) dikunci ZipNoFollowTest.
    private val jvmOpenInput: (java.io.File) -> java.io.InputStream = { it.inputStream() }

    @Test
    fun `recursive zip skips symlink outside allowed root`() {
        val allowedRoot = temp.newFolder("allowed").toPath()
        val secret = temp.newFolder("secret").toPath()
        val safeFile = allowedRoot.resolve("safe.txt")
        safeFile.writeText("safe")
        val allowedPath = allowedRoot.toFile().absolutePath
        val link = allowedRoot.resolve("link")
        Files.createSymbolicLink(link, secret)

        val bytes = ByteArrayOutputStream().use { raw ->
            ZipOutputStream(raw).use { zip ->
                ZipCreator.zipFile(zip, allowedRoot.toFile(), "", openInput = jvmOpenInput) { path ->
                    path == allowedPath || path.startsWith("$allowedPath/")
                }
            }
            raw.toByteArray()
        }

        val names = mutableListOf<String>()
        ByteArrayInputStream(bytes).use { input ->
            ZipInputStream(input).use { zip ->
                while (true) {
                    val entry: ZipEntry = zip.nextEntry ?: break
                    names.add(entry.name)
                    if (entry.name == "allowed/safe.txt") {
                        val content = zip.readBytes().toString(StandardCharsets.UTF_8)
                        assertTrue(content.contains("safe"))
                    }
                    zip.closeEntry()
                }
            }
        }

        assertTrue(names.contains("allowed/safe.txt"))
        assertFalse(names.any { it.startsWith("link") })
    }

    @Test
    fun `recursive zip terminates on symlink cycle`() {
        val root = temp.newFolder("root")
        java.io.File(root, "a.txt").writeText("a")
        Files.createSymbolicLink(root.toPath().resolve("loop"), root.toPath())
        val allowedPath = root.absolutePath
        val bytes = ByteArrayOutputStream().use { raw ->
            ZipOutputStream(raw).use { zip ->
                ZipCreator.zipFile(zip, root, "", openInput = jvmOpenInput) { path ->
                    path == allowedPath || path.startsWith("$allowedPath/")
                }
            }
            raw.toByteArray()
        }
        val names = mutableListOf<String>()
        ByteArrayInputStream(bytes).use { input ->
            ZipInputStream(input).use { zip ->
                while (true) {
                    val entry: ZipEntry = zip.nextEntry ?: break
                    names.add(entry.name)
                    zip.closeEntry()
                }
            }
        }
        assertTrue(names.contains("root/a.txt"))
    }

    @Test
    fun `zip entry names are deduplicated`() {
        val used = mutableMapOf<String, Int>()
        assertEquals("a.mp4", ZipCreator.uniqueZipName("a.mp4", used))
        assertEquals("a (1).mp4", ZipCreator.uniqueZipName("a.mp4", used))
        assertEquals("a (2).mp4", ZipCreator.uniqueZipName("a.mp4", used))
        assertEquals("file", ZipCreator.uniqueZipName("file", used))
        assertEquals("file (1)", ZipCreator.uniqueZipName("file", used))
    }

    @Test
    fun `zip entry names never collide with literal suffixed names`() {
        // Nilai harapan dibuktikan port Python 1:1 (issue #912): nama
        // hasil dedupe ikut terdaftar sehingga berkas literal bernama
        // "movie (1).mp4" tidak menghasilkan entri duplikat.
        val used = mutableMapOf<String, Int>()
        assertEquals("movie.mp4", ZipCreator.uniqueZipName("movie.mp4", used))
        assertEquals("movie (1).mp4", ZipCreator.uniqueZipName("movie.mp4", used))
        assertEquals("movie (1) (1).mp4", ZipCreator.uniqueZipName("movie (1).mp4", used))

        val used2 = mutableMapOf<String, Int>()
        assertEquals("movie (1).mp4", ZipCreator.uniqueZipName("movie (1).mp4", used2))
        assertEquals("movie.mp4", ZipCreator.uniqueZipName("movie.mp4", used2))
        assertEquals("movie (2).mp4", ZipCreator.uniqueZipName("movie.mp4", used2))
    }

    @Test
    fun `zip entry names fold case and unicode normalization`() {
        // Issue #3055: A.txt/a.txt/A.TXT sah berdampingan di
        // Android tetapi saling menimpa saat diekstrak ke
        // filesystem tak peka kapital; varian NFC/NFD sama di
        // macOS. Ekspektasi dibuktikan port Python 1:1
        // (port-3055-zip-name-fold.py).
        val used = mutableMapOf<String, Int>()
        assertEquals("A.txt", ZipCreator.uniqueZipName("A.txt", used))
        assertEquals("a (1).txt", ZipCreator.uniqueZipName("a.txt", used))
        assertEquals("A (2).TXT", ZipCreator.uniqueZipName("A.TXT", used))

        val folderVsFile = mutableMapOf<String, Int>()
        assertEquals("Foo", ZipCreator.uniqueZipName("Foo", folderVsFile))
        assertEquals("foo (1)", ZipCreator.uniqueZipName("foo", folderVsFile))

        val nested = mutableMapOf<String, Int>()
        assertEquals("Dir/A.txt", ZipCreator.uniqueZipName("Dir/A.txt", nested))
        assertEquals("dir/a (1).txt", ZipCreator.uniqueZipName("dir/a.txt", nested))
        assertEquals("Dir.v1/file", ZipCreator.uniqueZipName("Dir.v1/file", nested))
        assertEquals(
            "dir.v1/FILE (1)",
            ZipCreator.uniqueZipName("dir.v1/FILE", nested)
        )

        val unicode = mutableMapOf<String, Int>()
        val nfc = "caf\u00e9.txt"
        val nfd = "cafe\u0301.txt"
        assertEquals(nfc, ZipCreator.uniqueZipName(nfc, unicode))
        assertEquals(
            "cafe\u0301 (1).txt",
            ZipCreator.uniqueZipName(nfd, unicode)
        )
    }

    @Test
    fun `recursive zip deduplicates normalized entry names`() {
        val root = temp.newFolder("dup")
        // Dua nama berbeda yang ternormalisasi sama (kontrol C0 -> '_'):
        // tanpa dedupe, ZipException duplikat menggugurkan seluruh arsip.
        java.io.File(root, "bad\u0001name.txt").writeText("one")
        java.io.File(root, "bad\u0002name.txt").writeText("two")
        val allowedPath = root.absolutePath
        val bytes = ByteArrayOutputStream().use { raw ->
            ZipOutputStream(raw).use { zip ->
                ZipCreator.zipFile(zip, root, "", openInput = jvmOpenInput) { path ->
                    path == allowedPath || path.startsWith("$allowedPath/")
                }
            }
            raw.toByteArray()
        }
        val names = mutableListOf<String>()
        ByteArrayInputStream(bytes).use { input ->
            ZipInputStream(input).use { zip ->
                while (true) {
                    val entry: ZipEntry = zip.nextEntry ?: break
                    names.add(entry.name)
                    zip.closeEntry()
                }
            }
        }
        assertTrue(names.contains("dup/bad_name.txt"))
        assertTrue(names.contains("dup/bad_name (1).txt"))
    }

    @Test
    fun `token dir root name is sanitized like other entries`() {
        val used = mutableMapOf<String, Int>()
        assertEquals("folder", ZipCreator.tokenDirRootName("..", used))
        assertEquals("file.txt", ZipCreator.tokenDirRootName("..\\file.txt", used))
        assertEquals("bad_name", ZipCreator.tokenDirRootName("bad\u0001name", used))
        assertEquals("folder (1)", ZipCreator.tokenDirRootName("..", used))
    }

    @Test
    fun `zip budget caps entries at max`() {
        val budget = ZipCreator.ZipBudget()
        var taken = 0
        while (budget.tryTake()) taken++
        assertEquals(ZipCreator.MAX_ZIP_ENTRIES, taken)
        assertFalse(budget.tryTake())
    }

    @Test
    fun `smallestChildren hanya mengambil terkecil menurut urutan nama`() {
        // Issue #1596: seleksi heap terbatas — bukan sortir penuh.
        val dir = temp.newFolder("sel")
        val names = listOf("d.txt", "B.txt", "a.txt", "C.txt", "e.txt")
        val files = names.map { java.io.File(dir, it).apply { writeText(it) } }.toTypedArray()
        assertEquals(
            listOf("a.txt", "B.txt"),
            ZipCreator.smallestChildren(files, 2).map { it.name }
        )
        assertEquals(
            listOf("a.txt", "B.txt", "C.txt", "d.txt", "e.txt"),
            ZipCreator.smallestChildren(files, 99).map { it.name }
        )
        assertEquals(emptyList<java.io.File>(), ZipCreator.smallestChildren(files, 0))
        assertEquals(emptyList<java.io.File>(), ZipCreator.smallestChildren(files, -3))
    }

    @Test
    fun `zipFile menulis symlink ke berkas sama sekali saja`() {
        // Issue #1598: 3 symlink ke video yang sama dulu menulis isinya
        // 3x sampai plafon 256 MB lalu ZIP gagal total. Kini yang pertama
        // (menurut urutan nama) menang, sisanya terlewat.
        val root = temp.newFolder("dup")
        val target = java.io.File(root, "video.mp4").apply { writeText("isi-video") }
        Files.createSymbolicLink(root.toPath().resolve("tautan1.mp4"), target.toPath())
        Files.createSymbolicLink(root.toPath().resolve("tautan2.mp4"), target.toPath())
        val allowedPath = root.absolutePath
        var reported: Pair<Int, Int>? = null
        val bytes = ByteArrayOutputStream().use { raw ->
            ZipOutputStream(raw).use { zip ->
                reported = ZipCreator.zipFile(zip, root, "", openInput = jvmOpenInput) { path ->
                    path == allowedPath || path.startsWith("$allowedPath/")
                }
            }
            raw.toByteArray()
        }
        assertEquals(1 to 2, reported)
        val names = mutableListOf<String>()
        ByteArrayInputStream(bytes).use { input ->
            ZipInputStream(input).use { zip ->
                while (true) {
                    val entry: ZipEntry = zip.nextEntry ?: break
                    names.add(entry.name)
                    zip.closeEntry()
                }
            }
        }
        assertEquals(listOf("dup/tautan1.mp4"), names)
    }

    @Test
    fun `zipFile dengan pembuka tanpa-follow tetap menulis berkas asli yang dibayangi symlink`() {
        // Issue #2034: pembuka menolak symlink (ELOOP) — reservasi dedup
        // yang sudah ditanam sebelum buka wajib dilepas, kalau tidak
        // symlink yang terurut sebelum target aslinya membayangi berkas
        // itu dan arsip kehilangan berkas yang sah. Pembuka di sini
        // meniru O_NOFOLLOW di JVM (Os hanya stub): symlink -> lempar,
        // berkas biasa -> inputStream(). Tanpa pelepas reservasi,
        // tes ini menghasilkan 0 tertulis / 2 terlewat.
        val root = temp.newFolder("shadow")
        val target = java.io.File(root, "video.mp4").apply { writeText("isi-video") }
        Files.createSymbolicLink(root.toPath().resolve("a-tautan.mp4"), target.toPath())
        val allowedPath = root.absolutePath
        var reported: Pair<Int, Int>? = null
        val bytes = ByteArrayOutputStream().use { raw ->
            ZipOutputStream(raw).use { zip ->
                reported = ZipCreator.zipFile(zip, root, "", openInput = { f ->
                    if (Files.isSymbolicLink(f.toPath())) throw IOException("symlink ditolak")
                    f.inputStream()
                }) { path ->
                    path == allowedPath || path.startsWith("$allowedPath/")
                }
            }
            raw.toByteArray()
        }
        assertEquals(1 to 1, reported)
        val names = mutableListOf<String>()
        val contents = mutableMapOf<String, String>()
        ByteArrayInputStream(bytes).use { input ->
            ZipInputStream(input).use { zip ->
                while (true) {
                    val entry: ZipEntry = zip.nextEntry ?: break
                    names.add(entry.name)
                    contents[entry.name] = zip.readBytes().toString(StandardCharsets.UTF_8)
                    zip.closeEntry()
                }
            }
        }
        assertEquals(listOf("shadow/video.mp4"), names)
        assertEquals("isi-video", contents["shadow/video.mp4"])
    }

    @Test
    fun `zipFile menolak isi korban bila induk ditukar saat buka`() {
        // Issue #2867: verifikasi induk dulu hanya SEBELUM buka,
        // jadi penukaran folder induk menjadi symlink keluar root
        // di antara cek dan buka meloloskan isi berkas senama
        // berukuran sama. Pembuka suntikan meniru balapan itu:
        // menukar induk tepat saat buka, lalu membuka path yang
        // kini menunjuk korban. Kini induk dinilai ulang sesudah
        // buka, stream ditutup, entri terlewat.
        val root = temp.newFolder("swaproot")
        val sub = java.io.File(root, "sub").apply { mkdirs() }
        java.io.File(sub, "data.txt").writeText("isi-asli!!")
        val victim = temp.newFolder("victim")
        java.io.File(victim, "data.txt").writeText("isi-korban")
        val allowedPath = root.absolutePath
        var reported: Pair<Int, Int>? = null
        val bytes = ByteArrayOutputStream().use { raw ->
            ZipOutputStream(raw).use { zip ->
                reported = ZipCreator.zipFile(zip, root, "", openInput = { f ->
                    val parent = f.parentFile
                    val aside = java.io.File(parent.parentFile, "sub-asli")
                    Files.move(parent.toPath(), aside.toPath())
                    Files.createSymbolicLink(parent.toPath(), victim.toPath())
                    f.inputStream()
                }) { path ->
                    path == allowedPath || path.startsWith("$allowedPath/")
                }
            }
            raw.toByteArray()
        }
        assertEquals(0 to 1, reported)
        val names = mutableListOf<String>()
        ByteArrayInputStream(bytes).use { input ->
            ZipInputStream(input).use { zip ->
                while (true) {
                    val entry: ZipEntry = zip.nextEntry ?: break
                    names.add(entry.name)
                    zip.closeEntry()
                }
            }
        }
        assertEquals(emptyList<String>(), names)
    }

    @Test
    fun `zipFile menulis hardlink ke berkas sama sekali saja`() {
        // Issue #1894: 2 hardlink + berkas aslinya berbagi satu inode
        // tetapi canonical-nya berbeda, sehingga dedup kanonik #1598
        // lolos dan isi yang sama tertulis 3x. Resolver disuntik dari
        // fileKey (Os.stat bawaan di JVM hanya stub yang melempar).
        // Urutan nama: keras1 < keras2 < lain.txt < video.mp4 — yang
        // pertama (keras1) menang, keras2 + video terlewat, lain.txt
        // (berkas berbeda, inode berbeda) tetap tertulis.
        val root = temp.newFolder("hard")
        val target = java.io.File(root, "video.mp4").apply { writeText("isi-video") }
        Files.createLink(root.toPath().resolve("keras1.mp4"), target.toPath())
        Files.createLink(root.toPath().resolve("keras2.mp4"), target.toPath())
        java.io.File(root, "lain.txt").writeText("lain")
        val allowedPath = root.absolutePath
        var reported: Pair<Int, Int>? = null
        val bytes = ByteArrayOutputStream().use { raw ->
            ZipOutputStream(raw).use { zip ->
                reported = ZipCreator.zipFile(zip, root, "", fileIdentity = { f ->
                    runCatching {
                        Files.readAttributes(f.toPath(), BasicFileAttributes::class.java).fileKey()?.toString()
                    }.getOrNull()
                }, openInput = jvmOpenInput) { path ->
                    path == allowedPath || path.startsWith("$allowedPath/")
                }
            }
            raw.toByteArray()
        }
        assertEquals(2 to 2, reported)
        val names = mutableListOf<String>()
        val contents = mutableMapOf<String, String>()
        ByteArrayInputStream(bytes).use { input ->
            ZipInputStream(input).use { zip ->
                while (true) {
                    val entry: ZipEntry = zip.nextEntry ?: break
                    names.add(entry.name)
                    contents[entry.name] = zip.readBytes().toString(StandardCharsets.UTF_8)
                    zip.closeEntry()
                }
            }
        }
        assertEquals(listOf("hard/keras1.mp4", "hard/lain.txt"), names)
        assertEquals("isi-video", contents["hard/keras1.mp4"])
        assertEquals("lain", contents["hard/lain.txt"])
    }

    @Test
    fun `zipFileIdentity mengembalikan null di JVM tanpa melempar`() {
        // Issue #1894: Os.stat di uji JVM hanya stub yang melempar,
        // jadi resolver bawaan selalu null di sini — dedup hardlink di
        // uji memakai resolver suntikan (fileKey), bukan resolver ini.
        val f = temp.newFile("satu.txt").apply { writeText("x") }
        assertNull(ZipCreator.zipFileIdentity(f))
        assertNull(ZipCreator.zipFileIdentity(java.io.File(f.parentFile, "hilang.txt")))
    }

    @Test
    fun `zipFile dengan budget hampir habis hanya menulis sisa anggaran terkecil`() {
        // Issue #1596: enumerasi dibatasi anggaran — ZIP berisi 2
        // terkecil (f01, f02), sisanya terlewat; hasil sama seperti
        // sortir-penuh kode lama, tanpa menyortir semua anak.
        val root = temp.newFolder("cap")
        (1..10).forEach { java.io.File(root, "f%02d.txt".format(it)).writeText("x$it") }
        val budget = ZipCreator.ZipBudget(ZipCreator.MAX_ZIP_ENTRIES - 2)
        var reported: Pair<Int, Int>? = null
        val bytes = ByteArrayOutputStream().use { raw ->
            ZipOutputStream(raw).use { zip ->
                reported = ZipCreator.zipFile(zip, root, "", budget = budget, openInput = jvmOpenInput) { true }
            }
            raw.toByteArray()
        }
        assertEquals(2 to 8, reported)
        val names = mutableListOf<String>()
        ByteArrayInputStream(bytes).use { input ->
            ZipInputStream(input).use { zip ->
                while (true) {
                    val entry: ZipEntry = zip.nextEntry ?: break
                    names.add(entry.name)
                    zip.closeEntry()
                }
            }
        }
        assertEquals(listOf("cap/f01.txt", "cap/f02.txt"), names)
    }

    @Test
    fun `entry path blocks traversal separators and control chars`() {
        assertEquals("folder/file.txt", ZipCreator.safeEntryPath("../folder/..\\file.txt"))
        assertEquals("file.txt", ZipCreator.safeEntryPath("/../../file.txt"))
        assertEquals("bad_name.txt", ZipCreator.safeEntryPath("bad\u0000name.txt"))
        assertEquals("", ZipCreator.safeEntryPath(".."))
    }

    @Test
    fun `entry path menetralkan drive letter dan nama khusus windows`() {
        // Issue #1597: extractor Windows menafsir "C:" sebagai absolut,
        // memangkas titik/spasi akhir segmen, dan CON/NUL dkk. bertabrakan
        // dengan perangkat sistem.
        assertEquals("C_/evil.txt", ZipCreator.safeEntryPath("C:/evil.txt"))
        assertEquals("C_", ZipCreator.safeEntryPath("C:"))
        assertEquals("D_/a.txt", ZipCreator.safeEntryPath("D:\\a.txt"))
        assertEquals("12_30.mp4", ZipCreator.safeEntryPath("12:30.mp4"))
        assertEquals("evil", ZipCreator.safeEntryPath("evil."))
        assertEquals("evil", ZipCreator.safeEntryPath("evil. "))
        assertEquals("a/file.txt", ZipCreator.safeEntryPath("a/file.txt "))
        assertEquals("a/b", ZipCreator.safeEntryPath("a/.../b"))
        assertEquals("_CON", ZipCreator.safeEntryPath("CON"))
        assertEquals("_con.txt", ZipCreator.safeEntryPath("con.txt"))
        assertEquals("_NUL", ZipCreator.safeEntryPath("NUL"))
        assertEquals("_COM1", ZipCreator.safeEntryPath("COM1"))
        assertEquals("_LPT9", ZipCreator.safeEntryPath("LPT9"))
        assertEquals("COM10", ZipCreator.safeEntryPath("COM10"))
        assertEquals("CON2", ZipCreator.safeEntryPath("CON2"))
        assertEquals("folder/_AUX/data.bin", ZipCreator.safeEntryPath("folder/AUX/data.bin"))
        // Nama biasa tak berubah (spasi di tengah dipertahankan).
        assertEquals("video.mp4", ZipCreator.safeEntryPath("video.mp4"))
        assertEquals("my file.txt", ZipCreator.safeEntryPath("my file.txt"))
    }

    @Test
    fun `stamp fold matches fnv1a reference vectors`() {
        // Basis FNV-1a 64 yang dipakai zipFsSourceStamp; nilai harapan
        // dibuktikan port Python 1:1 dari implementasi Kotlin (issue #973).
        val basis = -3750763034362895579L
        assertEquals(basis, ZipCreator.zipStampFold(basis, ""))
        assertEquals(-5808556873153909620L, ZipCreator.zipStampFold(basis, "a"))
        assertEquals(-1792535898324117685L, ZipCreator.zipStampFold(basis, "abc"))
        assertEquals(
            -1676209753061295567L,
            ZipCreator.zipStampFold(basis, "/storage/emulated/0/Download")
        )
        assertEquals(-1912366794928059912L, ZipCreator.zipStampFold(basis, "12345"))
    }

    @Test
    fun `fs stamp of single file is length and mtime`() {
        val f = temp.newFile("one.bin")
        f.writeBytes(ByteArray(7))
        assertTrue(f.setLastModified(1700000000000L))
        assertEquals("f7:1700000000000", ZipCreator.zipFsSourceStamp(f))
        assertEquals(
            "none",
            ZipCreator.zipFsSourceStamp(java.io.File(f.parentFile, "missing.bin"))
        )
    }

    @Test
    fun `fs stamp of empty folder has zero count and complete flag`() {
        val dir = temp.newFolder("empty")
        assertTrue(dir.setLastModified(1700000000000L))
        val stamp = ZipCreator.zipFsSourceStamp(dir)
        assertTrue(stamp.startsWith("d0:"))
        assertTrue(stamp.endsWith(":c:1700000000000"))
    }

    @Test
    fun `fs stamp is deterministic and detects content add and rename changes`() {
        val dir = temp.newFolder("tree")
        val a = java.io.File(dir, "a.txt")
        a.writeText("alpha")
        val sub = java.io.File(dir, "sub")
        assertTrue(sub.mkdir())
        java.io.File(sub, "b.txt").writeText("beta")
        val first = ZipCreator.zipFsSourceStamp(dir)
        assertEquals(first, ZipCreator.zipFsSourceStamp(dir))
        // Perubahan isi (panjang berubah) menggerakkan cap.
        a.writeText("alpha-longer")
        val afterEdit = ZipCreator.zipFsSourceStamp(dir)
        assertTrue(first != afterEdit)
        // Penambahan berkas menggerakkan cap.
        java.io.File(dir, "c.txt").writeText("gamma")
        val afterAdd = ZipCreator.zipFsSourceStamp(dir)
        assertTrue(afterEdit != afterAdd)
        // Ganti nama menggerakkan cap (path ikut dilipat).
        assertTrue(a.renameTo(java.io.File(dir, "a-renamed.txt")))
        assertTrue(afterAdd != ZipCreator.zipFsSourceStamp(dir))
    }

    // Oracle INDEPENDEN (issue #1698): acuan lama `referenceFsStamp`
    // menyalin mentah algoritma produksi (tumpukan LIFO, plafon 8192,
    // drain dangkal, agregat `kids:`) — bug yang sama di kedua sisi tetap
    // hijau, mis. kesalahan agregat drain dangkal (#1223) lolos di
    // produksi dan di acuan sekaligus. Oracle ini TIDAK menyalin
    // mekanika itu: rekursi pre-order sederhana atas pohon kecil tanpa
    // pemotongan, tanpa tumpukan/heap/drain, dengan lipatan FNV-1a yang
    // ditulis sendiri (lipatan itu sendiri sudah dikunci vektor emas
    // independen di tes `stamp fold matches fnv1a reference vectors`).
    //
    // Syarat sah: tiap direktori punya PALING BANYAK satu subdirektori
    // DAN subdirektori itu terurut TERAKHIR di antara saudaranya — pada
    // bentuk itu urutan tumpukan-LIFO produksi sama persis dengan
    // pre-order rekursif (anak terlipat saat induk diproses, lalu satu
    // subdirektori itu diproses). Pohon dengan dua subdirektori atau
    // subdirektori di tengah urutan TIDAK BOLEH memakai oracle ini
    // (produksi memproses subdirektori bernama terbesar dulu).
    private val oracleNameOrder = Comparator<java.io.File> { a, b ->
        val c = a.name.compareTo(b.name, ignoreCase = true)
        if (c != 0) c else a.name.compareTo(b.name)
    }

    private fun independentFsStamp(root: java.io.File): String {
        if (root.isFile) return "f" + root.length() + ":" + root.lastModified()
        if (!root.isDirectory) return "none"
        var hash = -3750763034362895579L
        var count = 0
        fun fold(text: String) {
            for (ch in text) {
                hash = hash xor ch.code.toLong()
                hash *= 1099511628211L
            }
        }
        fun walk(dir: java.io.File) {
            val children = dir.listFiles()?.sortedWith(oracleNameOrder) ?: return
            for (child in children) {
                count++
                fold(child.absolutePath)
                fold(child.length().toString())
                fold(child.lastModified().toString())
                if (child.isDirectory) walk(child)
            }
        }
        walk(root)
        return "d" + count + ":" + hash + ":c:" + root.lastModified()
    }

    @Test
    fun `fs stamp matches independent oracle and detects deletion`() {
        // Pohon memenuhi syarat oracle: tiap direktori paling banyak satu
        // subdirektori dan `sub` terurut terakhir di antara saudaranya.
        val dir = temp.newFolder("parity")
        val sub = java.io.File(dir, "sub")
        assertTrue(sub.mkdir())
        java.io.File(dir, "a.txt").writeText("alpha")
        val victim = java.io.File(sub, "b.txt")
        victim.writeText("beta")
        java.io.File(sub, "c.txt").writeText("gamma")
        val before = ZipCreator.zipFsSourceStamp(dir)
        assertEquals(independentFsStamp(dir), before)
        // Hapus berkas menggerakkan cap (arah yang belum terkunci #979).
        assertTrue(victim.delete())
        val after = ZipCreator.zipFsSourceStamp(dir)
        assertTrue(before != after)
        assertEquals(independentFsStamp(dir), after)
    }

    @Test
    fun `fs stamp matches independent oracle on a deeper single chain`() {
        // Rantai tunggal: tiap tingkat satu subdirektori terurut terakhir.
        val dir = temp.newFolder("chain")
        java.io.File(dir, "a.txt").writeText("alpha")
        val mid = java.io.File(dir, "m-mid")
        assertTrue(mid.mkdir())
        java.io.File(mid, "b.txt").writeText("beta")
        val leaf = java.io.File(mid, "z-leaf")
        assertTrue(leaf.mkdir())
        java.io.File(leaf, "c.txt").writeText("gamma")
        assertEquals(independentFsStamp(dir), ZipCreator.zipFsSourceStamp(dir))
    }

    @Test
    fun `fs stamp shallow drain detects changes inside queued folders`() {
        // Pohon terpotong DENGAN direktori terantre (issue #1004):
        // uji terpotong lama menaruh semua berkas di akar sehingga
        // tumpukan kosong saat plafon tercapai dan drain dangkal
        // (#972/#981/#993) nol iterasi. Di sini folder besar bernama
        // paling akhir menurut urutan sortir diproses lebih dulu
        // (tumpukan LIFO), menghabiskan plafon selagi dua folder
        // lain masih terantre untuk dilipat dangkal.
        //
        // Tanpa acuan beku (issue #1698): oracle rekursif tak bisa
        // dipakai di sini — pohon bercabang tiga subdirektori, urutan
        // LIFO produksi berbeda dari pre-order. Yang dikunci adalah
        // PERILAKU: bendera terpotong + perubahan di dalam direktori
        // terantre wajib menggerakkan cap.
        val dir = temp.newFolder("drained")
        val qa = java.io.File(dir, "a-queued")
        assertTrue(qa.mkdir())
        for (i in 1..40) java.io.File(qa, "qa" + i + ".bin").createNewFile()
        // Pasangan seri ignoreCase di dalam direktori terantre.
        java.io.File(qa, "A.txt").writeText("upper")
        java.io.File(qa, "a.txt").writeText("lower")
        val qb = java.io.File(dir, "b-queued")
        assertTrue(qb.mkdir())
        // 9000 anak: drain hanya melipat 8192 terkecil secara individual,
        // jadi anak bernama terbesar (qb999.bin, lihat di bawah) HANYA
        // tercakup agregat `kids:` — kunci khusus untuk #1223.
        for (i in 1..9000) java.io.File(qb, "qb" + i + ".bin").createNewFile()
        val big = java.io.File(dir, "z-big")
        assertTrue(big.mkdir())
        for (i in 1..8300) java.io.File(big, "z" + i + ".bin").createNewFile()
        val stamp = ZipCreator.zipFsSourceStamp(dir)
        assertTrue(stamp.contains(":t:"))
        // Tambah berkas ke direktori terantre menggerakkan cap
        // (agregat `kids:` #1223: jumlah anak berubah).
        java.io.File(qa, "qa41.bin").createNewFile()
        assertTrue(stamp != ZipCreator.zipFsSourceStamp(dir))
        // Hapus berkas dari direktori terantre lain juga menggerakkan cap.
        val stamp2 = ZipCreator.zipFsSourceStamp(dir)
        assertTrue(java.io.File(qb, "qb1.bin").delete())
        assertTrue(stamp2 != ZipCreator.zipFsSourceStamp(dir))
        // Perpanjang isi anak yang HANYA tercakup agregat `kids:` (#1223):
        // qb999.bin adalah nama TERBESAR di antara qb1..qb9000 menurut
        // urutan nama (ignoreCase lalu case-sensitive), jadi ia di luar
        // 8192 anak terkecil yang dilipat individual — mtime/path
        // direktori induknya TAK berubah dan ia tak dilipat individual,
        // sehingga hanya agregat (total ukuran + mtime maksimum) yang
        // bisa menggerakkan cap. Bila agregat itu hilang/rusak, tes ini
        // merah; bila produksi dan acuan sama-sama salah di sini, tak ada
        // acuan beku yang menutupi — inilah inti perbaikan #1698.
        val stamp3 = ZipCreator.zipFsSourceStamp(dir)
        java.io.File(qb, "qb999.bin").writeText("isi-lebih-panjang-dari-nol-byte")
        assertTrue(stamp3 != ZipCreator.zipFsSourceStamp(dir))
    }

    @Test
    fun `fs stamp flags truncation past the entry ceiling`() {
        val dir = temp.newFolder("wide")
        for (i in 1..8200) {
            java.io.File(dir, "f" + i + ".bin").createNewFile()
        }
        val stamp = ZipCreator.zipFsSourceStamp(dir)
        assertTrue(stamp.startsWith("d8192:"))
        assertTrue(stamp.contains(":t:"))
        // Perilaku, bukan paritas acuan (issue #1698): hapus berkas
        // yang pasti masuk himpunan terlipat (f1.bin terurut pertama)
        // wajib menggerakkan cap — himpunan 8192 terkecil bergeser.
        assertTrue(java.io.File(dir, "f1.bin").delete())
        assertTrue(stamp != ZipCreator.zipFsSourceStamp(dir))
    }

    @Test
    fun `stamp fold is order sensitive and chains like concatenation`() {
        val basis = -3750763034362895579L
        val chained = ZipCreator.zipStampFold(ZipCreator.zipStampFold(basis, "ab"), "c")
        assertEquals(ZipCreator.zipStampFold(basis, "abc"), chained)
        val reversed = ZipCreator.zipStampFold(ZipCreator.zipStampFold(basis, "c"), "ab")
        assertEquals(-728750701741308783L, reversed)
        assertTrue(chained != reversed)
    }

    @Test
    fun `entri media terkompresi dikenali dari ekstensi terakhir`() {
        // Nilai harapan dibuktikan port Python 1:1 (audit 14, port-1432.py).
        for (name in listOf(
            "movie.mp4", "Movie.MP4", "clip.webm", "song.mp3", "photo.JPG",
            "backup.zip", "app.apk", "archive.tar.gz", "a/b/song.flac"
        )) {
            assertTrue(name, ZipCreator.isIncompressibleZipEntry(name))
        }
        for (name in listOf(
            "notes.txt", "voice.wav", "noext", "file.", "folder.v1/movie", "data.json"
        )) {
            assertFalse(name, ZipCreator.isIncompressibleZipEntry(name))
        }
    }

    @Test
    fun `preparedZipEntry stored hanya bila media ukuran dan crc tersedia dari sumber lain`() {
        // Kontrak diubah issue #1451 (dulu #1432): STORED tidak lagi
        // memperoleh CRC dari lintasan baca terpisah — itu membaca tiap
        // entri media besar dua kali. Kini CRC wajib SUDAH tersedia dari
        // sumber lain (parameter knownCrc); tanpa itu DEFLATED streaming.
        // Nilai harapan dibuktikan port Python 1:1 (audit-dm-r15/port-1451.py).
        val data = ByteArray(100_000) { (it % 251).toByte() }
        val crc = java.util.zip.CRC32()
        crc.update(data)
        val stored = ZipCreator.preparedZipEntry("clip.mp4", data.size.toLong(), crc.value)
        assertEquals(ZipEntry.STORED, stored.method)
        assertEquals(data.size.toLong(), stored.size)
        assertEquals(data.size.toLong(), stored.compressedSize)
        assertEquals(crc.value, stored.crc)
        // Media + ukuran diketahui tetapi CRC tak tersedia -> DEFLATED
        // (inilah perubahan kontrak #1451; dulu STORED via lintasan CRC).
        assertEquals(
            ZipEntry.DEFLATED,
            ZipCreator.preparedZipEntry("clip.mp4", data.size.toLong()).method
        )
        // Ukuran tak diketahui -> DEFLATED walau CRC tersedia.
        assertEquals(
            ZipEntry.DEFLATED,
            ZipCreator.preparedZipEntry("clip.mp4", -1L, crc.value).method
        )
        // Bukan media -> DEFLATED walau ukuran + CRC tersedia.
        assertEquals(
            ZipEntry.DEFLATED,
            ZipCreator.preparedZipEntry("notes.txt", data.size.toLong(), crc.value).method
        )
        // WAV sengaja bukan media terkompresi -> DEFLATED.
        assertEquals(
            ZipEntry.DEFLATED,
            ZipCreator.preparedZipEntry("voice.wav", data.size.toLong(), crc.value).method
        )
    }

    @Test
    fun `zipFile menulis mp4 dan txt sebagai deflated tanpa baca ganda`() {
        val dir = temp.newFolder("zipsrc")
        val mp4Bytes = ByteArray(50_000) { (it % 253).toByte() }
        java.io.File(dir, "clip.mp4").writeBytes(mp4Bytes)
        val txtBytes = "hello hello hello".toByteArray(StandardCharsets.UTF_8)
        java.io.File(dir, "notes.txt").writeBytes(txtBytes)

        val bytes = ByteArrayOutputStream().use { raw ->
            ZipOutputStream(raw).use { zip ->
                ZipCreator.zipFile(zip, dir, "", openInput = jvmOpenInput) { true }
            }
            raw.toByteArray()
        }
        val methods = mutableMapOf<String, Int>()
        val contents = mutableMapOf<String, ByteArray>()
        ZipInputStream(ByteArrayInputStream(bytes)).use { zin ->
            while (true) {
                val e = zin.nextEntry ?: break
                methods[e.name] = e.method
                contents[e.name] = zin.readBytes()
            }
        }
        // Nama entri membawa prefiks folder sumber ("zipsrc/...").
        // Kontrak #1451: mp4 TIDAK lagi STORED — File tak menyediakan
        // CRC dan lintasan CRC terpisah dihapus; isi byte tetap identik.
        val mp4Name = methods.keys.single { it.endsWith("clip.mp4") }
        val txtName = methods.keys.single { it.endsWith("notes.txt") }
        assertEquals(ZipEntry.DEFLATED, methods[mp4Name])
        assertEquals(ZipEntry.DEFLATED, methods[txtName])
        assertTrue(mp4Bytes.contentEquals(contents[mp4Name]))
        assertTrue(txtBytes.contentEquals(contents[txtName]))
    }

    @Test
    fun `sumZipSourceSizes menjumlah ukuran di bawah ambang tanpa terpotong`() {
        val (total, truncated) = ZipCreator.sumZipSourceSizes(sequenceOf(10L, 20L, 30L), 1000L)
        assertEquals(60L, total)
        assertFalse(truncated)
    }

    @Test
    fun `sumZipSourceSizes berhenti begitu total melewati ambang`() {
        var consumed = 0
        val sizes = sequence {
            for (size in listOf(150L * 1024 * 1024, 150L * 1024 * 1024, 1L, 2L, 3L)) {
                consumed++
                yield(size)
            }
        }
        val (total, truncated) = ZipCreator.sumZipSourceSizes(sizes, 200L * 1024 * 1024)
        assertEquals(300L * 1024 * 1024, total)
        assertFalse(truncated)
        assertEquals(2, consumed)
    }

    @Test
    fun `sumZipSourceSizes menandai ukuran tak diketahui sebagai terpotong`() {
        val (total, truncated) = ZipCreator.sumZipSourceSizes(sequenceOf(10L, -1L, 20L), 1000L)
        assertEquals(30L, total)
        assertTrue(truncated)
    }

    @Test
    fun `sumZipSourceSizes kosong menghasilkan nol tanpa terpotong`() {
        val (total, truncated) = ZipCreator.sumZipSourceSizes(emptySequence(), 1000L)
        assertEquals(0L, total)
        assertFalse(truncated)
    }

    @Test
    fun `sumZipSourceSizes di atas ambang ditolak gerbang sumber ZIP`() {
        val max = 200L * 1024 * 1024
        val (total, truncated) = ZipCreator.sumZipSourceSizes(sequenceOf(150L * 1024 * 1024, 150L * 1024 * 1024), max)
        assertTrue(ServerSecurity.isZipSourceTooLarge(total, truncated, max))
        val (smallTotal, smallTruncated) = ZipCreator.sumZipSourceSizes(sequenceOf(10L, 20L), max)
        assertFalse(ServerSecurity.isZipSourceTooLarge(smallTotal, smallTruncated, max))
    }

    @Test
    fun `pra-cek ZIP tak meluap oleh total folder jenuh sesudah token kecil`() {
        // Issue #2806: ekspektasi dibuktikan port-maraton6-remote.py.
        // Urutan pemicu: 1 byte lalu folder sparse Long.MAX_VALUE —
        // penjumlahan biasa meluap ke Long.MIN_VALUE dan lolos.
        val max = 200L * 1024 * 1024
        val (total, truncated) =
            ZipCreator.sumZipSourceSizes(sequenceOf(1L, Long.MAX_VALUE), max)
        assertEquals(Long.MAX_VALUE, total)
        assertFalse(truncated)
        assertTrue(ServerSecurity.isZipSourceTooLarge(total, truncated, max))
        val (total2, _) =
            ZipCreator.sumZipSourceSizes(sequenceOf(Long.MAX_VALUE, 1L), max)
        assertEquals(Long.MAX_VALUE, total2)
        // Wiring: penjumlahan antar-token zipTokensSourceSize juga
        // jenuh di ketiga cabangnya, bukan hanya sumZipSourceSizes.
        val src = com.tasirin.httpdownloadmanager.SourceLocator.findSource(
            "src/main/java/com/tasirin/httpdownloadmanager/remote/HttpControlServer.kt"
        )!!.readText()
        val start = src.indexOf("private fun zipTokensSourceSize(")
        assertTrue(start >= 0)
        val body = src.substring(start, src.indexOf("\n    private fun ", start + 1))
        assertEquals(
            3,
            body.split("ServerSecurity.saturatingAddSizes(total,").size - 1
        )
        assertFalse(body.contains("total +="))
    }
}
