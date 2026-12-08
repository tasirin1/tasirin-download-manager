package com.tasirin.httpdownloadmanager.util

import java.io.File

/**
 * Turunan path volume + konversi tree URI SAF ke path berkas (issue #1846).
 *
 * Dipakai pemilih folder Extra folders di Settings: daftar volume diturunkan
 * dari direktori aplikasi tiap volume (getExternalFilesDirs), lalu folder
 * yang dipilih lewat pemilih sistem (ACTION_OPEN_DOCUMENT_TREE) diubah
 * kembali ke path berkas supaya tetap tersimpan sebagai path seperti Extra
 * folders selama ini (StoragePrefs extra_folders) — bukan URI. Semua fungsi
 * di sini murni (tanpa Context) supaya bisa di-unit-test JVM.
 */
object VolumePaths {

    // Penanda folder aplikasi di tiap volume:
    // <akar volume>/Android/data/<paket>/files (getExternalFilesDirs).
    private const val APP_DATA_MARKER = "/Android/data/"

    /**
     * Akar volume dari direktori aplikasi di volume itu (satu entri
     * getExternalFilesDirs). null bila jalurnya tak memuat penanda folder
     * aplikasi (bukan direktori aplikasi volume yang dikenal).
     */
    fun volumeRootOf(appFilesDir: File): File? {
        val path = appFilesDir.absolutePath
        val idx = path.indexOf(APP_DATA_MARKER)
        if (idx <= 0) return null
        return File(path.substring(0, idx))
    }

    /**
     * ID volume dokumen SAF ("primary" / "<uuid>") dari akar volume.
     * Dipakai sebagai awal URI pemilih (DocumentsContract.buildDocumentUri).
     * null untuk akar yang bukan volume /storage yang dikenal.
     */
    fun volumeIdOf(volumeRoot: File): String? {
        val path = volumeRoot.absolutePath
        if (path == "/storage/emulated/0") return "primary"
        val rest = path.removePrefix("/storage/")
        if (rest == path) return null
        // Satu segmen = tanpa '/' sama sekali (tanpa split: pemisah
        // string dikompilasi tiap panggil bila lewat split).
        if (rest.isEmpty() || rest == "emulated" || rest.contains('/')) return null
        return rest
    }

    /**
     * Path berkas dari ID dokumen tree SAF, mis. "primary:Download" atau
     * "6EC3-C749:Movies/Action". null bila ID tak berbentuk volume:path,
     * volumenya tak dikenal, atau menunjuk AKAR volume (tanpa subfolder) —
     * akar volume bukan folder extra yang sah (ditolak validator
     * isUserFolderPathAllowed karena wajib satu segmen di bawah volume).
     * Pengecualian "Android" TIDAK dinilai di sini — itu urusan validator
     * saat dipilih/disimpan, supaya satu sumber kebenaran admission.
     */
    fun treeDocumentIdToPath(treeDocumentId: String): String? {
        val colon = treeDocumentId.indexOf(':')
        if (colon <= 0) return null
        val volume = treeDocumentId.substring(0, colon)
        val relative = treeDocumentId.substring(colon + 1).trimEnd('/')
        if (relative.isEmpty()) return null
        if (volume == "primary") return "/storage/emulated/0/$relative"
        if (volume.isEmpty() || volume == "emulated") return null
        return "/storage/$volume/$relative"
    }
}
