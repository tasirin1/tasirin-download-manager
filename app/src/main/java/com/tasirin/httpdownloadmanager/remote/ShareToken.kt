package com.tasirin.httpdownloadmanager.remote

/** Token berbagi file sementara: id item + waktu kedaluwarsa + cap isi
 *  saat token dibuat (issue #1588). Cap mengikat tautan ke ISI, bukan
 *  sekadar path: berkas yang tertimpa/diganti di path yang sama tak
 *  boleh tersaji lewat tautan lama. Cap kosong = item tanpa berkas
 *  (contentUri): tak ada yang bisa dicocokkan, lolos seperti dulu. */
internal data class ShareEntry(
    val itemId: String,
    val expiresAt: Long,
    val stamp: String = ""
)
