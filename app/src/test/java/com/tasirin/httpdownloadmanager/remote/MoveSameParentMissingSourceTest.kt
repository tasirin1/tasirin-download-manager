package com.tasirin.httpdownloadmanager.remote

import com.tasirin.httpdownloadmanager.SourceLocator
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pengunci gerbang sumber-hilang pada jalan pintas move-ke-induk-sendiri
 * (issue #2035).
 *
 * Cabang `"move"` di `fsActionFiles` mengembalikan `true` begitu
 * `parentCanon == destCanon`, tanpa memeriksa sumbernya masih ada.
 * `File.canonicalPath` tidak gagal untuk path yang sudah hilang, jadi
 * move atas berkas yang dihapus di luar aplikasi (atau oleh request
 * paralel) tepat sebelum dieksekusi tetap dilaporkan berhasil
 * (`{"ok": true}`, log `FS MOVE: ... -> OK`) padahal tak ada berkas
 * yang dipindah.
 *
 * Yang dikunci di sini adalah WIRING-nya: penjaga `file.exists()`
 * harus berdiri SEBELUM jalan pintas induk-sendiri di cabang move
 * `fsActionFiles`, sehingga sumber hilang gagal tertutup. `fsActionFiles`
 * privat dan butuh `Context` Android, jadi perilakunya tidak bisa
 * dieksekusi di unit test JVM — yang dijaga adalah posisi penjaganya
 * di sumber, mengikuti preseden `MoveMediaNoFollowTest` (#1942) dan
 * `ServePartialNoFollowTest` (#1945).
 */
class MoveSameParentMissingSourceTest {

    private fun source(): String {
        val found = SourceLocator.findSource(
            "src/main/java/com/tasirin/httpdownloadmanager/remote/HttpControlServer.kt"
        )
        assertTrue("HttpControlServer.kt tidak ditemukan", found != null)
        return found!!.readText()
    }

    @Test
    fun moveKeIndukSendiriSumberHilangGagal() {
        val src = source()
        val awalFsAction = src.indexOf("private fun fsActionFiles")
        assertTrue("fsActionFiles tidak ditemukan", awalFsAction >= 0)
        val cabangMove = src.indexOf("\"move\" -> {", awalFsAction)
        assertTrue("cabang move fsActionFiles tidak ditemukan", cabangMove >= 0)
        val penjaga = src.indexOf("if (!file.exists()) return false", cabangMove)
        val jalanPintas = src.indexOf(
            "if (parentCanon != null && parentCanon == destCanon) return true",
            cabangMove
        )
        assertTrue("penjaga exists() cabang move tidak ditemukan", penjaga >= 0)
        assertTrue(
            "jalan pintas parentCanon == destCanon tidak ditemukan",
            jalanPintas >= 0
        )
        assertTrue(
            "penjaga exists() harus berdiri SEBELUM jalan pintas induk-sendiri",
            penjaga < jalanPintas
        )
    }
}
