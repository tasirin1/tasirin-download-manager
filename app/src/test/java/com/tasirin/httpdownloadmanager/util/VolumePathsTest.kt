package com.tasirin.httpdownloadmanager.util

import com.tasirin.httpdownloadmanager.thumbCleanupDue
import com.tasirin.httpdownloadmanager.SourceLocator
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class VolumePathsTest {

    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun `treeDocumentIdToPath - volume primer dan sekunder`() {
        assertEquals(
            "/storage/emulated/0/Download",
            VolumePaths.treeDocumentIdToPath("primary:Download")
        )
        assertEquals(
            "/storage/emulated/0/Download/Video",
            VolumePaths.treeDocumentIdToPath("primary:Download/Video")
        )
        assertEquals(
            "/storage/6EC3-C749/Movies",
            VolumePaths.treeDocumentIdToPath("6EC3-C749:Movies")
        )
        assertEquals(
            "/storage/6EC3-C749/Movies/Action",
            VolumePaths.treeDocumentIdToPath("6EC3-C749:Movies/Action")
        )
    }

    @Test
    fun `segmen titik-titik ditolak di fungsi konversi (issue 2380)`() {
        assertNull(VolumePaths.treeDocumentIdToPath("primary:../x"))
        assertNull(VolumePaths.treeDocumentIdToPath("primary:Download/../../data"))
        assertNull(VolumePaths.treeDocumentIdToPath("..:Download"))
        assertNull(VolumePaths.volumeRootFromUuid("..", false))
        assertNull(VolumePaths.volumeIdOf(File("/storage/..")))
    }

    @Test
    fun `treeDocumentIdToPath - akar volume dipetakan ke akar volume (issue #1904)`() {
        // Akar volume kini sah sebagai Extra folder bila fullAccess (#1886);
        // konversi tak lagi menolaknya — admission dinilai pemanggil.
        assertEquals("/storage/emulated/0", VolumePaths.treeDocumentIdToPath("primary:"))
        assertEquals("/storage/6EC3-C749", VolumePaths.treeDocumentIdToPath("6EC3-C749:"))
        assertEquals("/storage/emulated/0", VolumePaths.treeDocumentIdToPath("primary:/"))
        assertEquals("/storage/6EC3-C749", VolumePaths.treeDocumentIdToPath("6EC3-C749:/"))
    }

    @Test
    fun `normalizeLexically - segmen dot-dot diselesaikan tanpa I-O (issue #1905)`() {
        // Skenario issue: tree ID "primary:Download/../../Android" —
        // segmen pertama tampak sah, kanoniknya keluar dari akar primer
        // dan ditolak admission (bukan lagi /storage/emulated/0/...).
        assertEquals(
            "/storage/emulated/Android",
            VolumePaths.normalizeLexically("/storage/emulated/0/Download/../../Android")
        )
        assertEquals(
            "/storage/emulated/0/Android",
            VolumePaths.normalizeLexically("/storage/emulated/0/Download/../Android")
        )
        assertEquals(
            "/storage/emulated/0/Download",
            VolumePaths.normalizeLexically("/storage/emulated/0/Download/../Download")
        )
        assertEquals(
            "/storage/6EC3-C749/Movies/Action",
            VolumePaths.normalizeLexically("/storage/6EC3-C749/Movies/./Action")
        )
        // Path normal dan garis miring akhir tak berubah isinya.
        assertEquals(
            "/storage/emulated/0/Download",
            VolumePaths.normalizeLexically("/storage/emulated/0/Download")
        )
        assertEquals("/storage/emulated/0", VolumePaths.normalizeLexically("/storage/emulated/0/"))
        assertEquals("/", VolumePaths.normalizeLexically("/"))
        assertEquals("/", VolumePaths.normalizeLexically("/storage/emulated/0/../../../Download/../.."))
        // Path relatif bukan urusan pemanggil (hanya absolut /storage).
        assertEquals("Download/../Android", VolumePaths.normalizeLexically("Download/../Android"))
    }

    @Test
    fun `treeDocumentIdToPath - ID rusak ditolak`() {
        assertNull(VolumePaths.treeDocumentIdToPath("6EC3-C749"))
        assertNull(VolumePaths.treeDocumentIdToPath(""))
        assertNull(VolumePaths.treeDocumentIdToPath(":Download"))
        assertNull(VolumePaths.treeDocumentIdToPath("emulated:Download"))
    }

    @Test
    fun `treeDocumentIdToPath - garis miring akhir dibuang`() {
        assertEquals(
            "/storage/emulated/0/Download",
            VolumePaths.treeDocumentIdToPath("primary:Download/")
        )
    }

    @Test
    fun `volumeRootOf - akar diturunkan dari direktori aplikasi volume`() {
        assertEquals(
            File("/storage/6EC3-C749"),
            VolumePaths.volumeRootOf(
                File("/storage/6EC3-C749/Android/data/com.tasirin.httpdownloadmanager/files")
            )
        )
        assertEquals(
            File("/storage/emulated/0"),
            VolumePaths.volumeRootOf(
                File("/storage/emulated/0/Android/data/com.tasirin.httpdownloadmanager/files")
            )
        )
        assertNull(VolumePaths.volumeRootOf(File("/storage/emulated/0/Download")))
        assertNull(VolumePaths.volumeRootOf(File("/data/data/com.example/files")))
    }

    @Test
    fun `volumeIdOf - primer jadi primary, sekunder jadi uuid`() {
        assertEquals("primary", VolumePaths.volumeIdOf(File("/storage/emulated/0")))
        assertEquals("6EC3-C749", VolumePaths.volumeIdOf(File("/storage/6EC3-C749")))
        assertNull(VolumePaths.volumeIdOf(File("/storage/emulated")))
        assertNull(VolumePaths.volumeIdOf(File("/storage")))
        assertNull(VolumePaths.volumeIdOf(File("/data")))
        assertNull(VolumePaths.volumeIdOf(File("/storage/emulated/0/Download")))
    }

    @Test
    fun `volumeSegmentOfPath - segmen volume dari path hasil konversi (issue #1850 tahap 2)`() {
        assertEquals("6EC3-C749", VolumePaths.volumeSegmentOfPath("/storage/6EC3-C749/Download"))
        assertEquals("6EC3-C749", VolumePaths.volumeSegmentOfPath("/storage/6EC3-C749/Movies/Action"))
        assertEquals("primary", VolumePaths.volumeSegmentOfPath("/storage/emulated/0/Download"))
        assertEquals("primary", VolumePaths.volumeSegmentOfPath("/storage/emulated/0"))
        // Issue #2880 (port2880.py): alias self/primary adalah
        // primer; user emulated lain volumenya sendiri.
        assertEquals(
            "primary",
            VolumePaths.volumeSegmentOfPath("/storage/self/primary/Download")
        )
        assertNull(VolumePaths.volumeSegmentOfPath("/storage/self"))
        assertEquals(
            "emulated/1",
            VolumePaths.volumeSegmentOfPath("/storage/emulated/1/Download")
        )
        assertNull(VolumePaths.volumeSegmentOfPath("/storage/../etc"))
        assertEquals(
            File("/storage/emulated/1"),
            VolumePaths.volumeRootOfPath("/storage/emulated/1/Download")
        )
        assertEquals(
            "Download",
            VolumePaths.relativeOfPath("/storage/self/primary/Download")
        )
        assertEquals(
            "primary:Download",
            VolumePaths.documentIdOfPath("/storage/self/primary/Download")
        )
        assertNull(
            VolumePaths.documentIdOfPath("/storage/emulated/1/Download")
        )
        assertEquals(
            "primary",
            VolumePaths.volumeIdOf(File("/storage/self/primary"))
        )
        assertNull(VolumePaths.volumeIdOf(File("/storage/self")))
        assertNull(VolumePaths.volumeSegmentOfPath("/storage/emulated"))
        assertNull(VolumePaths.volumeSegmentOfPath("/storage"))
        assertNull(VolumePaths.volumeSegmentOfPath("/data/data/com.example/files"))
        assertNull(VolumePaths.volumeSegmentOfPath(""))
    }

    @Test
    fun `volumeRootOfPath - akar volume dari path hasil konversi (issue #1850 tahap 2)`() {
        assertEquals(
            File("/storage/6EC3-C749"),
            VolumePaths.volumeRootOfPath("/storage/6EC3-C749/Movies/Action")
        )
        assertEquals(
            File("/storage/emulated/0"),
            VolumePaths.volumeRootOfPath("/storage/emulated/0/Download")
        )
        assertNull(VolumePaths.volumeRootOfPath("/storage/emulated"))
        assertNull(VolumePaths.volumeRootOfPath("/data"))
    }

    @Test
    fun `relativeOfPath - relatif di bawah akar volume (issue #1850 tahap 2)`() {
        assertEquals("Download", VolumePaths.relativeOfPath("/storage/6EC3-C749/Download"))
        assertEquals("Movies/Action", VolumePaths.relativeOfPath("/storage/6EC3-C749/Movies/Action"))
        assertEquals("Download", VolumePaths.relativeOfPath("/storage/emulated/0/Download"))
        assertNull(VolumePaths.relativeOfPath("/storage/6EC3-C749"))
        assertNull(VolumePaths.relativeOfPath("/storage/emulated/0"))
        assertNull(VolumePaths.relativeOfPath("/data"))
    }

    @Test
    fun `documentIdOfPath - primer dan sekunder, akar jadi ID kosong (issue #1906)`() {
        // Volume primer tak berubah: pemetaan lama sudah benar di sini.
        assertEquals("primary:Download", VolumePaths.documentIdOfPath("/storage/emulated/0/Download"))
        assertEquals("primary:Download/Video", VolumePaths.documentIdOfPath("/storage/emulated/0/Download/Video"))
        // Volume sekunder: inilah yang dulu tak pernah dibuat — removePrefix
        // "/storage/emulated/0/" tak mengubah string, jadi folderIntents
        // tak menambahkan intent apa pun dan "Open folder" jatuh ke
        // aplikasi Downloads umum.
        assertEquals("6EC3-C749:Download", VolumePaths.documentIdOfPath("/storage/6EC3-C749/Download"))
        assertEquals("6EC3-C749:Movies/Action", VolumePaths.documentIdOfPath("/storage/6EC3-C749/Movies/Action"))
        // Akar volume (berkas langsung di akar): ID berujung ':'.
        assertEquals("primary:", VolumePaths.documentIdOfPath("/storage/emulated/0"))
        assertEquals("6EC3-C749:", VolumePaths.documentIdOfPath("/storage/6EC3-C749"))
        // Bukan path /storage yang dikenal -> null (folderIntents tak
        // menambahkan intent, perilaku lama dipertahankan).
        assertNull(VolumePaths.documentIdOfPath("/storage/emulated"))
        assertNull(VolumePaths.documentIdOfPath("/storage"))
        assertNull(VolumePaths.documentIdOfPath("/data/data/com.example/files"))
        assertNull(VolumePaths.documentIdOfPath(""))
        // Bolak-balik dengan treeDocumentIdToPath: ID yang dihasilkan
        // kembali ke path asal.
        assertEquals(
            "/storage/6EC3-C749/Download",
            VolumePaths.treeDocumentIdToPath(VolumePaths.documentIdOfPath("/storage/6EC3-C749/Download")!!)
        )
        assertEquals(
            "/storage/6EC3-C749",
            VolumePaths.treeDocumentIdToPath(VolumePaths.documentIdOfPath("/storage/6EC3-C749")!!)
        )
        assertEquals(
            "/storage/emulated/0/Download",
            VolumePaths.treeDocumentIdToPath(VolumePaths.documentIdOfPath("/storage/emulated/0/Download")!!)
        )
    }

    @Test
    fun `documentIdOfMediaVolume - primer, sekunder, dan gagal baca (issue #1919)`() {
        // Primer: "external_primary" (dan "external" lama) -> "primary".
        assertEquals("primary:Download", VolumePaths.documentIdOfMediaVolume("external_primary", "Download"))
        assertEquals("primary:Download", VolumePaths.documentIdOfMediaVolume("external", "Download"))
        assertEquals("primary:Download/Video", VolumePaths.documentIdOfMediaVolume("external_primary", "Download/Video/"))
        // Sekunder: UUID dipakai apa adanya — inilah yang dulu hardcode "primary:".
        assertEquals("6EC3-C749:Download", VolumePaths.documentIdOfMediaVolume("6EC3-C749", "Download"))
        assertEquals("6EC3-C749:Movies/Action", VolumePaths.documentIdOfMediaVolume("6EC3-C749", "Movies/Action"))
        // Gagal baca (null/kosong) -> "primary" (perilaku lama dipertahankan).
        assertEquals("primary:Download", VolumePaths.documentIdOfMediaVolume(null, "Download"))
        assertEquals("primary:Download", VolumePaths.documentIdOfMediaVolume("", "Download"))
        assertEquals("primary:Download", VolumePaths.documentIdOfMediaVolume("  ", "Download"))
        // Akar volume (relatif kosong) -> ID berujung ':'.
        assertEquals("primary:", VolumePaths.documentIdOfMediaVolume("external_primary", ""))
        assertEquals("6EC3-C749:", VolumePaths.documentIdOfMediaVolume("6EC3-C749", ""))
        // Bolak-balik dengan treeDocumentIdToPath: ID yang dihasilkan
        // kembali ke path asal.
        assertEquals(
            "/storage/6EC3-C749/Download",
            VolumePaths.treeDocumentIdToPath(VolumePaths.documentIdOfMediaVolume("6EC3-C749", "Download/"))
        )
        assertEquals(
            "/storage/emulated/0/Download",
            VolumePaths.treeDocumentIdToPath(VolumePaths.documentIdOfMediaVolume("external_primary", "Download"))
        )
    }

    @Test
    fun `volumeRootFromUuid - primer, sekunder, dan uuid rusak (issue #1968)`() {
        assertEquals(
            File("/storage/emulated/0"),
            VolumePaths.volumeRootFromUuid("ignored-uuid", true)
        )
        assertEquals(
            File("/storage/6EC3-C749"),
            VolumePaths.volumeRootFromUuid("6EC3-C749", false)
        )
        assertEquals(
            File("/storage/6EC3-C749"),
            VolumePaths.volumeRootFromUuid("  6EC3-C749  ", false)
        )
        assertNull(VolumePaths.volumeRootFromUuid(null, false))
        assertNull(VolumePaths.volumeRootFromUuid("", false))
        assertNull(VolumePaths.volumeRootFromUuid("   ", false))
        assertNull(VolumePaths.volumeRootFromUuid("emulated", false))
        assertNull(VolumePaths.volumeRootFromUuid("6EC3-C749/Movies", false))
    }

    @Test
    fun `storageChildRoots - hanya direktori volume, alias primer dibuang (issue #1968)`() {
        // Tata letak /storage tiruan: primer (emulated/0), satu USB,
        // satu berkas biasa, dan dua alias primer ("self" + "sdcard0").
        val storage = temp.newFolder("storage")
        val emulated0 = File(storage, "emulated/0").apply { mkdirs() }
        val usb = File(storage, "6EC3-C749").apply { mkdir() }
        File(storage, "notes.txt").createNewFile()
        Files.createSymbolicLink(
            File(storage, "self").toPath(), File(storage, "emulated").toPath()
        )
        Files.createSymbolicLink(
            File(storage, "sdcard0").toPath(), emulated0.toPath()
        )
        val roots = VolumePaths.storageChildRoots(storage)
        // Hanya USB yang lolos: primer dibuang lewat nama "emulated",
        // "self" lewat nama, "sdcard0" lewat kanonik yang sama dengan
        // emulated/0, berkas biasa karena bukan direktori.
        assertEquals(listOf(usb), roots)
    }

    @Test
    fun `storageChildRoots - direktori tak ada dan tanpa primer tetap aman (issue #1968)`() {
        assertEquals(
            emptyList<File>(),
            VolumePaths.storageChildRoots(File(temp.root, "tak-ada"))
        )
        // Tanpa emulated/0, tak ada kanonik primer untuk dibandingkan —
        // direktori volume tetap lolos, alias ke direktori lain ikut
        // lolos (bukan alias primer, jadi tak ada yang perlu dibuang).
        val storage = temp.newFolder("storage-tanpa-primer")
        val usb = File(storage, "6EC3-C749").apply { mkdir() }
        assertEquals(listOf(usb), VolumePaths.storageChildRoots(storage))
    }

    @Test
    fun `parseMountedPaths - kolom titik mount dan escape oktal (issue #2043)`() {
        val mounts = "/dev/block/vold/public:179,65 /storage/6EC3-C749 vfat rw,dirsync 0 0\n" +
            "/dev/fuse /storage/emulated fuse rw,nosuid,nodev 0 0\n" +
            "tmpfs /storage tmpfs rw,nosuid,nodev 0 0\n" +
            "/dev/block/vold/public:179,66 /storage/USB\\040Drive vfat rw 0 0\n"
        assertEquals(
            setOf(
                "/storage/6EC3-C749", "/storage/emulated",
                "/storage", "/storage/USB Drive"
            ),
            VolumePaths.parseMountedPaths(mounts)
        )
        assertEquals(emptySet<String>(), VolumePaths.parseMountedPaths(""))
        // Baris rusak (kurang dari dua kolom) dilewati, bukan melempar.
        assertEquals(
            emptySet<String>(),
            VolumePaths.parseMountedPaths("baris-rusak-tanpa-kolom\n")
        )
    }

    @Test
    fun `storageChildRoots - direktori hantu bukan titik mount dibuang (issue #2043)`() {
        val storage = temp.newFolder("storage-hantu")
        File(storage, "emulated/0").mkdirs()
        val usb = File(storage, "6EC3-C749").apply { mkdir() }
        // Direktori bekas volume yang sudah dicabut: ada di /storage
        // tapi tak ada di daftar titik mount hidup.
        val hantu = File(storage, "DEAD-BEEF").apply { mkdir() }
        val mounted = setOf(usb.canonicalPath)
        assertEquals(listOf(usb), VolumePaths.storageChildRoots(storage, mounted))
        // Tanpa daftar mount (null = keadaan tak diketahui), perilaku
        // lama dipertahankan: hantu tetap lolos (fail-open).
        assertEquals(
            listOf(hantu, usb).sortedBy { it.name },
            VolumePaths.storageChildRoots(storage).sortedBy { it.name }
        )
    }

    @Test
    fun `shouldAcceptPickedFolder - volume hantu yang terlihat direktori tetap ditolak (issue #2065)`() {
        // Skenario issue: /proc/mounts tak terbaca (fail-open #2043),
        // direktori /storage/6EC3-C749 tertinggal kosong sesudah USB
        // dicabut — isDir true, tapi StorageManager menyatakan volume
        // tak ter-mount. Dulu hasil pilih langsung diterima; kini tolak.
        assertFalse(VolumePaths.shouldAcceptPickedFolder(isDir = true, volumeMounted = false))
        // Folder tak terlihat tetap ditolak apa pun keadaan mount —
        // gerbang ini pelengkap cabang !isDir, bukan penggantinya.
        assertFalse(VolumePaths.shouldAcceptPickedFolder(isDir = false, volumeMounted = true))
        assertFalse(VolumePaths.shouldAcceptPickedFolder(isDir = false, volumeMounted = false))
        assertFalse(VolumePaths.shouldAcceptPickedFolder(isDir = false, volumeMounted = null))
        // Volume ter-mount yang terlihat direktori tetap diterima.
        assertTrue(VolumePaths.shouldAcceptPickedFolder(isDir = true, volumeMounted = true))
        // Keadaan sistem tak terbaca (null — API < 24 atau query gagal)
        // tetap diterima, fail-open seperti jalur #1850: volume sah di
        // perangkat lama tak boleh jadi tak pernah bisa dipilih.
        assertTrue(VolumePaths.shouldAcceptPickedFolder(isDir = true, volumeMounted = null))
    }

    @Test
    fun `classifyUnseenFolder - tiga sebab dibedakan (issue #1850 tahap 2)`() {
        // Volume tak ter-mount -> cabut-pasang, apa pun visibilitas mount.
        assertEquals(
            VolumePaths.UnseenFolderCause.NOT_MOUNTED,
            VolumePaths.classifyUnseenFolder(mountVisible = false, volumeMounted = false)
        )
        assertEquals(
            VolumePaths.UnseenFolderCause.NOT_MOUNTED,
            VolumePaths.classifyUnseenFolder(mountVisible = true, volumeMounted = false)
        )
        // Volume ter-mount tapi mount tak terlihat aplikasi -> restart.
        assertEquals(
            VolumePaths.UnseenFolderCause.MOUNT_NOT_VISIBLE,
            VolumePaths.classifyUnseenFolder(mountVisible = false, volumeMounted = true)
        )
        // Mount terlihat tapi folder tak terlihat -> diagnostik lama.
        assertEquals(
            VolumePaths.UnseenFolderCause.FOLDER_NOT_VISIBLE,
            VolumePaths.classifyUnseenFolder(mountVisible = true, volumeMounted = true)
        )
    }

    @Test
    fun `safGrantForPath - hibah menaungi folder tujuan SSD (issue #2424)`() {
        // Ekspektasi dibuktikan port Python 1:1 (port_saf_grant.py).
        assertEquals(
            "6EC3-C749:Download" to listOf("APK"),
            VolumePaths.safGrantForPath(
                "/storage/6EC3-C749/Download/APK", listOf("6EC3-C749:Download")
            )
        )
        assertEquals(
            "6EC3-C749:" to listOf("Download", "APK"),
            VolumePaths.safGrantForPath(
                "/storage/6EC3-C749/Download/APK", listOf("6EC3-C749:")
            )
        )
        assertEquals(
            "6EC3-C749:Download" to emptyList<String>(),
            VolumePaths.safGrantForPath(
                "/storage/6EC3-C749/Download", listOf("6EC3-C749:Download")
            )
        )
        // Hibah terpanjang menang.
        assertEquals(
            "6EC3-C749:Download" to listOf("APK"),
            VolumePaths.safGrantForPath(
                "/storage/6EC3-C749/Download/APK",
                listOf("6EC3-C749:", "6EC3-C749:Download")
            )
        )
        // Segmen .. dinormalisasi, tak menyelinap keluar hibah.
        assertEquals(
            "6EC3-C749:" to listOf("Movies"),
            VolumePaths.safGrantForPath(
                "/storage/6EC3-C749/Download/../Movies", listOf("6EC3-C749:")
            )
        )
    }

    @Test
    fun `safGrantForPath - tak menaungi berarti null (issue #2424)`() {
        // Prefix bukan batas segmen.
        assertEquals(
            null,
            VolumePaths.safGrantForPath(
                "/storage/6EC3-C749/Download2", listOf("6EC3-C749:Download")
            )
        )
        // Volume lain.
        assertEquals(
            null,
            VolumePaths.safGrantForPath(
                "/storage/ABCD-1234/Download", listOf("6EC3-C749:Download")
            )
        )
        assertEquals(
            null,
            VolumePaths.safGrantForPath("/storage/6EC3-C749/Download", emptyList())
        )
        assertEquals(
            null,
            VolumePaths.safGrantForPath("", listOf("6EC3-C749:"))
        )
    }

    @Test
    fun `needsSafForSecondaryWrite - hanya API 30+ full access yang mentah (issue #2424)`() {
        assertTrue(VolumePaths.needsSafForSecondaryWrite(sdk = 23, fullAccess = true))
        assertTrue(VolumePaths.needsSafForSecondaryWrite(sdk = 23, fullAccess = false))
        assertTrue(VolumePaths.needsSafForSecondaryWrite(sdk = 29, fullAccess = true))
        assertTrue(VolumePaths.needsSafForSecondaryWrite(sdk = 30, fullAccess = false))
        assertFalse(VolumePaths.needsSafForSecondaryWrite(sdk = 30, fullAccess = true))
        assertFalse(VolumePaths.needsSafForSecondaryWrite(sdk = 36, fullAccess = true))
    }

    @Test
    fun `secondaryChainAllowed - symlink keluar root ditolak`() {
        // Issue #2428.
        assertTrue(
            secondaryChainAllowed("/storage/A/Film", "/storage/A/Film", emptyList(), true)
        )
        assertFalse(
            secondaryChainAllowed("/storage/A/Film", "/data/korban", emptyList(), true)
        )
        assertTrue(
            secondaryChainAllowed(
                "/storage/A/Film", "/storage/A/Lain", listOf("/storage/A"), false
            )
        )
        assertFalse(
            secondaryChainAllowed(
                "/storage/A/Film", "/storage/A2/Film", listOf("/storage/A"), false
            )
        )
        assertFalse(
            secondaryChainAllowed("/storage/A", "/storage/A", emptyList(), false)
        )
        // Issue #2878 (port2878.py): kapital FAT dan alias mount
        // volume yang sama sah; folder lain tetap tertolak.
        assertTrue(
            secondaryChainAllowed(
                "/storage/6EC3-C749/download",
                "/storage/6EC3-C749/Download", emptyList(), true
            )
        )
        assertTrue(
            secondaryChainAllowed(
                "/storage/6EC3-C749/Download",
                "/mnt/media_rw/6EC3-C749/Download", emptyList(), true
            )
        )
        assertTrue(
            secondaryChainAllowed(
                "/storage/6EC3-C749/download",
                "/mnt/media_rw/6ec3-c749/Download", emptyList(), true
            )
        )
        assertFalse(
            secondaryChainAllowed(
                "/storage/6EC3-C749/Download",
                "/mnt/media_rw/6EC3-C749/Lain", emptyList(), true
            )
        )
        assertFalse(
            secondaryChainAllowed(
                "/storage/A/Film", "/storage/A/film", emptyList(), true
            )
        )
    }

    @Test
    fun `safTreeForFolder melewati gerbang kanonikal rantai sekunder`() {
        // Issue #2752: rute hibah SAF dicoba lebih dulu di semua
        // pemanggil; tanpa gerbang ini segmen folder yang ditukar
        // symlink diterima navigasi dokumen dan tulis mendarat di
        // target tautan. Gerbang wajib dinilai sebelum hibah
        // dicocokkan (safGrantForPath).
        val src = SourceLocator.findSource(
            "src/main/java/com/tasirin/httpdownloadmanager/util/FileSaver.kt"
        )?.readText() ?: error("FileSaver.kt tidak ditemukan")
        val start = src.indexOf("private fun safTreeForFolder(")
        assertTrue("safTreeForFolder tidak ditemukan", start >= 0)
        val body = src.substring(start, src.indexOf("private fun writeViaMediaStoreData(", start))
        val gate = body.indexOf("secondaryChainAllowed(")
        val grant = body.indexOf("VolumePaths.safGrantForPath(")
        assertTrue("gerbang kanonikal wajib ada di safTreeForFolder", gate >= 0)
        assertTrue("gerbang wajib sebelum pencocokan hibah", gate < grant)
        assertTrue(body.contains("normalizeLexically(folderPath.trim())"))
    }

    @Test
    fun `probeWritableDirectory tak menghapus berkas probe pengguna`() {
        // Issue #2432.
        val dir = temp.newFolder("probe")
        val userFile = File(dir, ".httpdm-write-probe")
        userFile.writeText("milik pengguna")
        assertTrue(probeWritableDirectory(dir))
        assertTrue(userFile.exists())
        assertEquals("milik pengguna", userFile.readText())
        // Sisa probe unik tak tertinggal.
        assertEquals(
            listOf(".httpdm-write-probe"),
            dir.listFiles()!!.map { it.name }
        )
        assertFalse(probeWritableDirectory(File(dir, "tidak-ada")))
    }

    @Test
    fun `akar MediaStore diagnostik berplafon dan probe bersih tanpa sisa`() {
        // Issue #2755, ekspektasi port-2755.py.
        assertEquals(
            listOf("a" to 3, "b" to 2) to (0 to 0),
            capDiagnosticRootCounts(mapOf("a" to 3, "b" to 2), 32)
        )
        assertEquals(
            listOf("b" to 5, "c" to 3) to (1 to 1),
            capDiagnosticRootCounts(mapOf("a" to 1, "b" to 5, "c" to 3), 2)
        )
        assertEquals(
            listOf("a" to 2, "b" to 2) to (1 to 2),
            capDiagnosticRootCounts(mapOf("b" to 2, "a" to 2, "c" to 2), 2)
        )
        assertEquals(
            emptyList<Pair<String, Int>>() to (0 to 0),
            capDiagnosticRootCounts(emptyMap(), 32)
        )
        // Probe yang berhasil dihapus tak memanggil pencatat sisa.
        val dir = temp.newFolder("probe-bersih")
        var leftover: File? = null
        assertTrue(probeWritableDirectory(dir) { leftover = it })
        assertNull(leftover)
        assertEquals(emptyList<String>(), dir.listFiles()!!.map { it.name })
        // Issue #2820: kueri MediaStore diagnostik ber-LIMIT.
        assertEquals("_id ASC LIMIT 20001", diagnosticMediaSortOrder(20_000))
        // Issue #2881 (port2881.py): ".." sesudah symlink dinilai
        // dari kanonikal OS, bukan penyelesaian leksikal.
        assertEquals(
            "/storage/Y/Download",
            diagnosticFolderPath(
                "/storage/X/link/../Download", "/storage/Y/Download"
            )
        )
        assertEquals(
            "/storage/X/link/../Download",
            diagnosticFolderPath("/storage/X/link/../Download", null)
        )
        assertEquals("LIMIT 20001", diagnosticMediaSortOrderFallback(20_000))
    }

    @Test
    fun `diagnostik menyamarkan path nama berkas dan URI hibah`() {
        // Issue #2433.
        assertEquals(
            "/storage/ABCD…/…/…",
            redactDiagnosticPath("/storage/ABCD-1234/Film/Pribadi.mp4")
        )
        assertEquals(
            "/storage/emulated/0/…/…",
            redactDiagnosticPath("/storage/emulated/0/Download/rahasia")
        )
        // Issue #2954 (port2954.py): segmen sesudah emulated
        // yang bukan ID user numerik ikut disamarkan.
        assertEquals(
            "/storage/emulated/…/…",
            redactDiagnosticPath("/storage/emulated/Keluarga/Download")
        )
        assertEquals(
            "/storage/emulated/10/…",
            redactDiagnosticPath("/storage/emulated/10/Download")
        )
        assertEquals(
            "/storage/emulated/legacy/…",
            redactDiagnosticPath("/storage/emulated/legacy/Download")
        )
        // Issue #2882 (port2882.py): paket aplikasi lain disamarkan,
        // paket sendiri dipertahankan.
        assertEquals(
            "/storage/ABCD…/Android/data/…/files/…",
            redactDiagnosticPath("/storage/ABCD-1234/Android/data/com.x/files/a.part")
        )
        assertEquals(
            "/storage/ABCD…/Android/data/" +
                "com.tasirin.httpdownloadmanager/files/…",
            redactDiagnosticPath(
                "/storage/ABCD-1234/Android/data/" +
                    "com.tasirin.httpdownloadmanager/files/a.part"
            )
        )
        assertEquals(
            "/mnt/runtime/write/ABCD…/…",
            redactDiagnosticPath("/mnt/runtime/write/ABCD-1234/Film")
        )
        assertEquals(
            "secondary write OK: /storage/ABCD…/…/…",
            redactDiagnosticText(
                "secondary write OK: /storage/ABCD-1234/Folder Pribadi/film.mp4"
            )
        )
        // Issue #2683; ekspektasi port Python 1:1
        // (audit-dm-20261225-4/port-2683.py): pesan diagnostik
        // realtime tersamar di sumber, bentuknya idempoten.
        assertEquals(
            "secondary write all routes refused: /storage/6EC3…/…/…",
            redactDiagnosticText(
                "secondary write all routes refused: " +
                    "/storage/6EC3-C749/Folder Pribadi/film.mp4"
            )
        )
        assertEquals(
            // Sufiks polos sesudah path dibuang (issue #2541):
            // hanya nama kelas eksepsi yang dipertahankan.
            "runtime write probe /mnt/runtime/write/6EC3…/…",
            redactDiagnosticText(
                "runtime write probe " +
                    "/mnt/runtime/write/6EC3-C749/Folder Pribadi: " +
                    "not writable"
            )
        )
        assertEquals(
            "MediaStore DATA insert /storage/ABCD…/…/…: IOException",
            redactDiagnosticText(
                "MediaStore DATA insert /storage/ABCD-1234/Film/film.mp4: " +
                    "IOException: ditolak"
            )
        )
        // Issue #2541 (port Python 1:1 /tmp/port_2541.py): sufiks
        // polos berisi nama berkas tak ikut terkirim.
        assertEquals(
            "probe /storage/ABCD…/…/…",
            redactDiagnosticText(
                "probe /storage/ABCD-1234/Film/rahasia.mp4: Permission denied"
            )
        )
        assertEquals(
            "probe /storage/ABCD…/…/…: IOException",
            redactDiagnosticText(
                "probe /storage/ABCD-1234/Film/f.mp4: IOException: rahasia.mp4"
            )
        )
        // Issue #2626; ekspektasi port Python 1:1
        // (audit-dm-20261225-3/port-2626.py): pesan ESP tanpa garis
        // miring awal disamarkan di sumbernya lewat kedua helper ini.
        assertEquals("6EC3…", redactDiagnosticVolume("6EC3-C749"))
        assertEquals(
            "6EC3…:…/…", redactDiagnosticDocId("6EC3-C749:Movies/Pribadi")
        )
        assertEquals("6EC3…:", redactDiagnosticDocId("6EC3-C749:"))
        // Issue #2687; ekspektasi port Python 1:1
        // (audit-dm-20261225-4/port-2687.py): segmen tunggal dan
        // segmen pertama path non-storage ikut disamarkan, akar
        // sistem yang dikenal tetap terbaca.
        assertEquals("/…", redactDiagnosticPath("/NamaFolderPribadi"))
        assertEquals("/…/…", redactDiagnosticPath("/NamaPribadi/sub"))
        assertEquals(
            "/…/…/…", redactDiagnosticPath("/home/pribadi/film.mp4")
        )
        assertEquals(
            "/data/…/…/…/…",
            redactDiagnosticPath("/data/data/com.x/files/a")
        )
        assertEquals("/mnt/…/…", redactDiagnosticPath("/mnt/usb/Film"))
        assertEquals(
            "/sdcard/…/…", redactDiagnosticPath("/sdcard/Download/rahasia")
        )
        assertEquals(
            "content://com.android.externalstorage.documents/…/ABCD…:…/…",
            redactDiagnosticUri(
                "content://com.android.externalstorage.documents/tree/" +
                    "ABCD-1234%3AFilm%2FPribadi"
            )
        )
    }

    @Test
    fun `grantStillNeeded hanya hibah yang menaungi folder terkonfigurasi`() {
        // Issue #2434.
        assertTrue(grantStillNeeded("/storage/A", listOf("/storage/A/Film"), false))
        assertTrue(
            grantStillNeeded("/storage/A/Film/Sub", listOf("/storage/A/Film"), false)
        )
        assertFalse(grantStillNeeded("/storage/A/Lain", listOf("/storage/A/Film"), false))
        assertFalse(
            grantStillNeeded("/storage/A/Film2", listOf("/storage/A/Film"), false)
        )
        assertTrue(grantStillNeeded(null, emptyList(), true))
        assertFalse(grantStillNeeded(null, listOf("/storage/A"), false))
    }

    @Test
    fun `pelepasan hibah saat gagal menilai inventaris penuh`() {
        // Issue #2513: jalur move MainActivity dan pemilih Extra
        // SettingsActivity wajib menilai safGrantStillNeeded
        // (Galeri + folder_uri + lokasi item, bukan hanya Extra +
        // teks) sebelum releasePersistableUriPermission, dan
        // sapuan yatim memakai inventaris yang sama.
        fun source(rel: String): String =
            SourceLocator.findSource(rel)?.readText()
                ?: error("$rel tidak ditemukan")
        val main = source(
            "src/main/java/com/tasirin/httpdownloadmanager/MainActivity.kt"
        )
        val settings = source(
            "src/main/java/com/tasirin/httpdownloadmanager/SettingsActivity.kt"
        )
        val saver = source(
            "src/main/java/com/tasirin/httpdownloadmanager/util/FileSaver.kt"
        )
        assertTrue(main.contains("!safGrantStillNeeded("))
        assertTrue(settings.contains("!safGrantStillNeeded("))
        assertTrue(saver.contains("configuredSafGrantPaths(appContext, items)"))
        assertTrue(saver.contains("StoragePrefs.getGalleryFolders(context)"))
        assertTrue(saver.contains("StoragePrefs.getFolderUri(context)"))
    }

    @Test
    fun `hibah SAF cocok beda kapital FAT dan alias primer`() {
        // Issue #2529; ekspektasi port Python 1:1 (/tmp/port_2529.py).
        assertEquals(
            "6EC3-C749:Movies" to listOf("APK"),
            VolumePaths.safGrantForPath(
                "/storage/6ec3-c749/movies/APK", listOf("6EC3-C749:Movies")
            )
        )
        assertEquals(
            "primary:Download" to listOf("APK"),
            VolumePaths.safGrantForPath(
                "/sdcard/./Download//APK", listOf("primary:Download")
            )
        )
        // Primer peka kapital: folder beda kapital adalah folder lain.
        assertEquals(
            null,
            VolumePaths.safGrantForPath(
                "/storage/emulated/0/download", listOf("primary:Download")
            )
        )
        assertTrue(
            grantStillNeeded(
                "/storage/6EC3-C749/Movies",
                listOf("/storage/6ec3-c749/movies/Sub"), false
            )
        )
        assertTrue(
            grantStillNeeded(
                "/storage/emulated/0/Movies", listOf("/sdcard/Movies/Sub"), false
            )
        )
        assertFalse(
            grantStillNeeded(
                "/storage/emulated/0/Movies",
                listOf("/storage/emulated/0/movies"), false
            )
        )
    }

    @Test
    fun `grantPathCovers searah sadar kapital FAT dan alias primer`() {
        // Issue #2686; ekspektasi port Python 1:1
        // (audit-dm-20261225-4/port-2686.py).
        assertTrue(
            VolumePaths.grantPathCovers(
                "/storage/6EC3-C749", "/storage/6ec3-c749/Download"
            )
        )
        assertTrue(
            VolumePaths.grantPathCovers(
                "/storage/emulated/0", "/sdcard/Download"
            )
        )
        assertTrue(
            VolumePaths.grantPathCovers(
                "/sdcard", "/storage/emulated/0/Download"
            )
        )
        assertFalse(
            VolumePaths.grantPathCovers(
                "/storage/6EC3-C749/Download", "/storage/6ec3-c749"
            )
        )
        assertFalse(
            VolumePaths.grantPathCovers(
                "/storage/6EC3-C749/Down", "/storage/6ec3-c749/Download"
            )
        )
        assertFalse(
            VolumePaths.grantPathCovers(
                "/storage/emulated/0/Movies",
                "/storage/emulated/0/movies/Sub"
            )
        )
        // Issue #3042: pasangan ſ/S di FAT adalah nama yang sama;
        // kunci lowercase lama tak mencocokkannya sehingga hibah
        // sah dinilai tak overlap dan dilepas prune.
        // Ekspektasi port-storage-maraton10.py.
        assertTrue(
            VolumePaths.grantPathCovers(
                "/storage/6EC3-C749/\u017Ftuff",
                "/storage/6ec3-c749/Stuff/Sub"
            )
        )
        assertTrue(
            VolumePaths.grantPathsOverlap(
                "/storage/6EC3-C749/Stuff",
                "/storage/6EC3-C749/\u017Ftuff"
            )
        )
        assertEquals(
            "6EC3-C749:\u017Ftuff" to listOf("Sub"),
            VolumePaths.safGrantForPath(
                "/storage/6EC3-C749/Stuff/Sub",
                listOf("6EC3-C749:\u017Ftuff")
            )
        )
        assertEquals(
            VolumePaths.fatCaseFoldKey("/storage/6EC3-C749/Stuff"),
            VolumePaths.fatCaseFoldKey("/storage/6EC3-C749/\u017Ftuff")
        )
    }

    @Test
    fun `claimedDocName menolak dokumen lama berisi dan length gagal`() {
        // Issue #2530; ekspektasi port Python 1:1 (/tmp/port_2530.py).
        assertEquals("film.mp4", claimedDocName("film.mp4", "film.mp4", 0L, true))
        assertEquals(
            "film (1).mp4", claimedDocName("film (1).mp4", "film.mp4", 0L, true)
        )
        assertEquals(null, claimedDocName("film (1).mp4", "film.mp4", 5L, true))
        assertEquals(null, claimedDocName("film.mp4", "film.mp4", null, true))
        // Issue #2972: direktori 0 byte dan ukuran negatif ditolak.
        assertEquals(null, claimedDocName("film.mp4", "film.mp4", 0L, false))
        assertEquals(null, claimedDocName("film.mp4", "film.mp4", -1L, true))
        assertEquals("film.mp4", claimedDocName(null, "film.mp4", 0L, true))
        // Issue #2581: nama aktual kosong/blank jatuh ke nama
        // diminta; ekspektasi port Python 1:1
        // (audit-dm-20261225-2/port-2581.py).
        assertEquals("film.mp4", claimedDocName("", "film.mp4", 0L, true))
        assertEquals("film.mp4", claimedDocName("   ", "film.mp4", 0L, true))
        // Issue #2819: dokumen ditolak hanya dibuang bila cek
        // ulang terbukti kosong.
        // Issue #2875: kedua bacaan wajib 0 (port2875.py).
        assertTrue(rejectedDocDeletable(0L, 0L, true))
        assertFalse(rejectedDocDeletable(null, 0L, true))
        assertFalse(rejectedDocDeletable(5L, 0L, true))
        assertFalse(rejectedDocDeletable(0L, 5L, true))
        assertFalse(rejectedDocDeletable(0L, null, true))
        assertFalse(rejectedDocDeletable(0L, 0L, false))
    }

    @Test
    fun `grantPruneDeferred menunda hibah baru 24 jam`() {
        // Issue #2531; ekspektasi port Python 1:1 (/tmp/port_2531.py).
        val grace = 24L * 60 * 60 * 1000
        assertTrue(grantPruneDeferred(1000L, 1000L))
        assertTrue(grantPruneDeferred(1000L, 1000L + grace - 1))
        assertFalse(grantPruneDeferred(1000L, 1000L + grace))
        assertTrue(grantPruneDeferred(2000L, 1000L))
        assertFalse(grantPruneDeferred(null, 1000L))
        // Issue #2952 (port2952.py): stempel masa depan jauh
        // tak menunda prune tanpa batas; dalam toleransi skew
        // 24 jam masih ditunda terbatas.
        assertTrue(grantPruneDeferred(1000L + grace, 1000L))
        assertFalse(
            grantPruneDeferred(1000L + 365L * grace, 1000L)
        )
    }

    @Test
    fun `actualNameOrFallback memakai nama aktual provider`() {
        // Issue #2532; ekspektasi port Python 1:1 (/tmp/port_2532.py).
        assertEquals(
            "film (1).mp4", actualNameOrFallback("film (1).mp4", "film.mp4")
        )
        assertEquals("film.mp4", actualNameOrFallback(null, "film.mp4"))
        assertEquals("film.mp4", actualNameOrFallback("  ", "film.mp4"))
    }

    @Test
    fun `klaim hanya dilupakan sesudah penghapusan terbukti`() {
        // Issue #2533; ekspektasi port Python 1:1 (/tmp/port_2533.py).
        assertTrue(claimForgetAllowed(completed = true, existsAfter = true))
        assertTrue(claimForgetAllowed(completed = false, existsAfter = false))
        assertFalse(claimForgetAllowed(completed = false, existsAfter = true))
        assertTrue(dataClaimForgetAllowed(1, rowGone = false, fileExists = false))
        assertFalse(dataClaimForgetAllowed(1, rowGone = false, fileExists = true))
        assertFalse(dataClaimForgetAllowed(0, rowGone = false, fileExists = false))
        assertTrue(dataClaimForgetAllowed(0, rowGone = true, fileExists = false))
    }

    @Test
    fun `ensureDirSegments membuat subfolder baru segmen demi segmen`() {
        // Issue #2534; ekspektasi port Python 1:1 (/tmp/port_2534.py).
        val root = temp.newFolder("volume")
        assertTrue(ensureDirSegments(root, listOf("Movies", "Baru")))
        assertTrue(File(root, "Movies/Baru").isDirectory)
        assertTrue(ensureDirSegments(root, listOf("Movies", "Baru")))
        File(root, "Berkas").writeText("x")
        assertFalse(ensureDirSegments(root, listOf("Berkas", "Sub")))
        assertFalse(ensureDirSegments(File(root, "tidak-ada"), listOf("Sub")))
        assertFalse(ensureDirSegments(root, listOf("..", "x")))
    }

    @Test
    fun `mediaStoreNameSelection akar volume dan nocase`() {
        // Issue #2538; ekspektasi port Python 1:1 (/tmp/port_2538.py).
        // Issue #2976: nama akhir dinilai ignoreCase Unicode di
        // Kotlin, bukan COLLATE NOCASE. Issue #3039: seleksi
        // selalu dipersempit pola awalan stem kandidat --
        // relativePath null tak lagi memuat seluruh koleksi.
        // Ekspektasi pola: port-storage-maraton10.py (sqlite3).
        assertEquals(
            "_display_name LIKE ? ESCAPE '\\'" to listOf("film%"),
            mediaStoreNameSelection(null, "film.mp4")
        )
        val root = mediaStoreNameSelection("", "film.mp4")
        assertTrue(root.first.contains("relative_path IS NULL"))
        assertEquals(listOf("film%"), root.second)
        // Issue #2576: bentuk RELATIVE_PATH tanpa garis miring ekor
        // ikut cocok; ekspektasi port Python 1:1
        // (audit-dm-20261225-2/port-2576.py).
        assertEquals(
            "_display_name LIKE ? ESCAPE '\\' AND " +
                "(relative_path LIKE ? ESCAPE '\\'" +
                " OR relative_path LIKE ? ESCAPE '\\')" to
                listOf("film%", "Movies/", "Movies"),
            mediaStoreNameSelection("/Movies/", "film.mp4")
        )
        assertEquals("D\\_wn\\%load%", mediaStoreNameLikePattern("D_wn%load.mp4"))
        assertEquals("_clair%", mediaStoreNameLikePattern("éclair.mp4"))
        assertEquals(
            "Download_%",
            mediaStoreNameLikePattern("Download\uD83C\uDFAC.mp4")
        )
        assertTrue(mediaStoreRowInFolder("movies/", "Movies"))
        assertTrue(mediaStoreRowInFolder("Été/", "été"))
        assertFalse(mediaStoreRowInFolder("Music/", "Movies"))
        assertTrue(mediaStoreRowInFolder(null, ""))
        assertTrue(mediaStoreRowInFolder("Apa/Saja/", null))
    }

    @Test
    fun `secondaryAppDirPath menormalisasi segmen volume`() {
        // Issue #2544; ekspektasi port Python 1:1 (/tmp/port_2544.py).
        assertEquals(
            "/storage/6EC3-C749/Android/data/com.x/files",
            secondaryAppDirPath("/storage/6EC3-C749/Movies", "com.x")
        )
        assertEquals(
            "/storage/6EC3-C749/Android/data/com.x/files",
            secondaryAppDirPath("/storage/../storage/6EC3-C749/Movies", "com.x")
        )
        assertEquals(
            null, secondaryAppDirPath("/storage/emulated/0/Movies", "com.x")
        )
        assertEquals(null, secondaryAppDirPath("/sdcard/Movies", "com.x"))
    }

    @Test
    fun `anggaran kunjungan scan galeri terbatas`() {
        // Issue #2440.
        assertFalse(MediaLibrary.scanVisitBudgetExhausted(0))
        assertFalse(
            MediaLibrary.scanVisitBudgetExhausted(
                MediaLibrary.MAX_SCAN_VISITED_NODES - 1
            )
        )
        assertTrue(
            MediaLibrary.scanVisitBudgetExhausted(
                MediaLibrary.MAX_SCAN_VISITED_NODES
            )
        )
        // Issue #2539 (port Python 1:1 /tmp/port_2539.py).
        assertEquals(20_000, MediaLibrary.scanVisitTake(0, 50_000))
        assertEquals(1, MediaLibrary.scanVisitTake(19_999, 50_000))
        assertEquals(0, MediaLibrary.scanVisitTake(20_000, 5))
        assertEquals(0, MediaLibrary.scanVisitTake(25_000, 5))
        assertEquals(50, MediaLibrary.scanVisitTake(100, 50))
    }

    @Test
    fun `enumerasi API lama menagih anggaran sebelum d_name (issue 2703)`() {
        val rel = "src/main/java/com/tasirin/httpdownloadmanager/util/MediaLibrary.kt"
        val src = SourceLocator.findSource(rel)!!.readText()
        val loopAt = src.indexOf("val entry = readdir.invoke")
        val budgetAt = src.indexOf("scanVisitBudgetExhausted(++visitedNodes)", loopAt)
        val nameAt = src.indexOf("getField(\"d_name\")", loopAt)
        assertTrue(loopAt >= 0 && budgetAt in loopAt until nameAt)
        assertTrue(src.contains("throw NoSuchFieldException(\"d_name bukan String\")"))
    }

    @Test
    fun `kursor cleanup thumbs tak selaras cadence mingguan (issue 2771)`() {
        // Benih waktu lama: seed naik 28 per minggu sehingga
        // offset untuk total 8192/16384 selalu 0 dan ekor tak
        // pernah dinilai. Kursor maju per run: total 8192
        // bergilir 0 lalu 4096, total 16384 menyapu empat
        // jendela. Ekspektasi dibuktikan port Python 1:1
        // (audit-dm-20261225-5/port-2771.py); urutan diturunkan
        // dari nextThumbCleanupCursor seperti pemanggilnya.
        fun sequence(total: Int, runs: Int): List<Int> {
            var cursor = 0
            val starts = mutableListOf<Int>()
            repeat(runs) {
                starts.add(cursor)
                val examinedFirst =
                    if (cursor < total) minOf(4096, total - cursor) else 0
                val firstCompleted = cursor + examinedFirst >= total
                val wrapExamined = if (firstCompleted && cursor > 0) {
                    minOf(4096 - examinedFirst, cursor, total)
                } else {
                    0
                }
                val wrapCompleted = firstCompleted && cursor > 0 &&
                    wrapExamined >= minOf(cursor, total)
                cursor = MediaLibrary.nextThumbCleanupCursor(
                    cursor, examinedFirst, firstCompleted,
                    wrapExamined, wrapCompleted
                )
            }
            return starts
        }
        assertEquals(listOf(0, 4096, 0, 4096), sequence(8192, 4))
        assertEquals(listOf(0, 4096, 8192, 12288, 0), sequence(16384, 5))
    }

    @Test
    fun `kursor cleanup thumbs satu lintasan maju dan membungkus (issue 2770)`() {
        // Ekspektasi dibuktikan port Python 1:1
        // (audit-dm-20261225-5/port-2770.py).
        assertEquals(4096, MediaLibrary.nextThumbCleanupCursor(0, 4096, false, 0, false))
        assertEquals(8192, MediaLibrary.nextThumbCleanupCursor(4096, 4096, false, 0, false))
        assertEquals(4096, MediaLibrary.nextThumbCleanupCursor(8192, 0, true, 4096, false))
        assertEquals(0, MediaLibrary.nextThumbCleanupCursor(4096, 100, true, 4096, true))
        assertEquals(0, MediaLibrary.nextThumbCleanupCursor(0, 100, true, 0, false))
        // Issue #2835: bungkus yang berhenti sesudah start
        // terperiksa adalah tuntas (kursor reset 0), anggaran
        // habis sebelum start bukan. Port Python 1:1.
        assertTrue(MediaLibrary.thumbWrapCompleted(51, 50, false))
        assertTrue(MediaLibrary.thumbWrapCompleted(50, 50, true))
        assertFalse(MediaLibrary.thumbWrapCompleted(50, 50, false))
        assertFalse(MediaLibrary.thumbWrapCompleted(10, 50, false))
        // Issue #2836: kegagalan enumerasi memajukan kursor
        // melewati titik gagal, bukan memacetkannya.
        assertEquals(11, MediaLibrary.thumbCleanupCursorAfterError(10, 5, 0))
        assertEquals(151, MediaLibrary.thumbCleanupCursorAfterError(150, 5, 0))
        // Gagal tanpa progres (direktori tak terbaca): kursor
        // tetap di titik mulai (issue #2917).
        assertEquals(500, MediaLibrary.thumbCleanupCursorAfterError(0, 0, 500))
        // Issue #2957 (port2957.py): gagal nol-progres beruntun
        // ketiga memajukan kursor satu titik; streak hanya naik
        // pada kegagalan tanpa entri terperiksa.
        assertEquals(
            500, MediaLibrary.thumbCleanupCursorAfterError(0, 0, 500, 2)
        )
        assertEquals(
            501, MediaLibrary.thumbCleanupCursorAfterError(0, 0, 500, 3)
        )
        // Issue #3002 (port-util-maraton9.py): kegagalan di
        // fase lewati-sebelum-kursor (seen < fallback) sesudah
        // streak mereset kursor ke awal, bukan fallback + 1
        // yang tak pernah melewati titik gagalnya; kegagalan
        // tepat di titik kursor tetap maju satu.
        assertEquals(
            0, MediaLibrary.thumbCleanupCursorAfterError(10, 0, 500, 3)
        )
        assertEquals(
            501, MediaLibrary.thumbCleanupCursorAfterError(500, 0, 500, 3)
        )
        assertEquals(
            500, MediaLibrary.thumbCleanupCursorAfterError(10, 0, 500, 2)
        )
        assertEquals(
            1, MediaLibrary.thumbCleanupFailureStreakNow(0, true, 0)
        )
        assertEquals(
            0, MediaLibrary.thumbCleanupFailureStreakNow(2, false, 0)
        )
        assertEquals(
            0, MediaLibrary.thumbCleanupFailureStreakNow(2, true, 5)
        )
        assertTrue(thumbCleanupDue(1000L, 0L, 100L))
        assertTrue(thumbCleanupDue(1000L, 2000L, 100L))
        assertFalse(thumbCleanupDue(1000L, 950L, 100L))
        assertTrue(thumbCleanupDue(1000L, 900L, 100L))
    }

    @Test
    fun `kegagalan cleanupOldThumbs dilempar agar cap 7 hari tak ditulis (issue 3067)`() {
        // Wiring: kegagalan enumerasi dicatat sesudah kursor
        // tersimpan lalu dilempar keluar runCatching, dan App
        // hanya mencap selesai bila panggilan itu sukses.
        val rel = "src/main/java/com/tasirin/httpdownloadmanager/util/MediaLibrary.kt"
        val found = SourceLocator.findSource(rel)
        assertTrue("MediaLibrary.kt tidak ditemukan", found != null)
        val src = found!!.readText()
        val cursorAt = src.indexOf("setThumbCleanupCursor(")
        val failedAt = src.indexOf("cleanupFailed = firstFailed || wrapFailed")
        val throwAt = src.indexOf("throw cleanupError")
        assertTrue(cursorAt >= 0 && failedAt > cursorAt && throwAt > failedAt)
        val appRel = "src/main/java/com/tasirin/httpdownloadmanager/App.kt"
        val appFound = SourceLocator.findSource(appRel)
        assertTrue("App.kt tidak ditemukan", appFound != null)
        val appSrc = appFound!!.readText()
        assertTrue(
            appSrc.contains(
                "runCatching { MediaLibrary.cleanupOldThumbs(this) }.isSuccess"
            )
        )
        assertTrue(appSrc.contains("if (ok) StoragePrefs.setThumbCleanupDone"))
    }

    @Test
    fun `isValidTreeUriString menolak folder_uri warisan rusak`() {
        // Issue #2437.
        assertTrue(
            StoragePrefs.isValidTreeUriString(
                "content://com.android.externalstorage.documents/tree/primary%3ADownload"
            )
        )
        assertFalse(
            StoragePrefs.isValidTreeUriString(
                "content://com.android.externalstorage.documents/document/primary%3ADownload"
            )
        )
        assertFalse(StoragePrefs.isValidTreeUriString("/storage/emulated/0/Download"))
        assertFalse(StoragePrefs.isValidTreeUriString(""))
        assertFalse(StoragePrefs.isValidTreeUriString(null))
        // Issue #2950 (port2950.py): yang dikembalikan bentuk
        // ter-trim yang divalidasi, bukan string mentah ber-spasi.
        val uri = "content://com.android.externalstorage.documents" +
            "/tree/primary%3ADownload"
        assertEquals(uri, StoragePrefs.cleanTreeUriString("  $uri  "))
        assertEquals(uri, StoragePrefs.cleanTreeUriString(uri))
        assertNull(StoragePrefs.cleanTreeUriString("  /storage/emulated/0  "))
        assertNull(StoragePrefs.cleanTreeUriString(null))
        assertNull(StoragePrefs.cleanTreeUriString("   "))
    }

    @Test
    fun `needsMediaStoreDataWrite - khusus API di bawah 29 (issue #2424)`() {
        assertTrue(VolumePaths.needsMediaStoreDataWrite(sdk = 23))
        assertTrue(VolumePaths.needsMediaStoreDataWrite(sdk = 28))
        assertFalse(VolumePaths.needsMediaStoreDataWrite(sdk = 29))
        assertFalse(VolumePaths.needsMediaStoreDataWrite(sdk = 36))
    }
}
