package com.tasirin.httpdownloadmanager

import java.io.File

/**
 * Pencari berkas sumber untuk tes struktural (issue #1706).
 *
 * Tes struktural (`GatePlacementTest`, `StoragePrefsCommitTest`) membaca
 * sumber produksi dari disk. Pencarian lama hanya menelusuri `user.dir`
 * 8 tingkat ke atas dan gagal keras bila test runner dipanggil dari
 * layout direktori berbeda — rapuh terhadap cara runner dipanggil.
 * Kini: dua jangkar (direktori kerja + lokasi kelas tes itu sendiri di
 * `codeSource`, yang menunjuk ke dalam `build/` modul saat dijalankan
 * Gradle/IDE) dan penelusuran sampai akar filesystem tanpa batas
 * tingkat; tiap tingkat mencoba `app/<rel>` (root proyek) dan `<rel>`
 * (direktori modul `app/`). Bila tetap tak ditemukan, pemanggil yang
 * memutuskan (gagal dengan pesan diagnostik, bukan diam-diam lolos).
 */
object SourceLocator {

    fun findSource(relativePath: String): File? {
        val anchors = mutableListOf<File>()
        System.getProperty("user.dir")?.let { anchors += File(it).absoluteFile }
        runCatching {
            SourceLocator::class.java.protectionDomain?.codeSource?.location
                ?.toURI()?.let { anchors += File(it) }
        }
        for (anchor in anchors) {
            var dir: File? = if (anchor.isFile) anchor.parentFile else anchor
            while (dir != null) {
                for (candidate in listOf(
                    File(dir, "app/$relativePath"),
                    File(dir, relativePath)
                )) {
                    if (candidate.isFile) return candidate
                }
                dir = dir.parentFile
            }
        }
        return null
    }
}
