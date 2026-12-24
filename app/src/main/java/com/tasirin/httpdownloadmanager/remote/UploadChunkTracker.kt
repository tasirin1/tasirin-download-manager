package com.tasirin.httpdownloadmanager.remote

/** Batas alokasi sesi (issue #1592): cermin MAX_UPLOAD_CHUNKS pemanggil
 *  (HttpControlServer: 1024 chunk per upload = 2 GB / 2 MB). Tracker
 *  menolak sesi di luar batas ini sendiri, supaya pemanggil baru yang
 *  lupa memvalidasi tak memicu NegativeArraySizeException (negatif)
 *  atau alokasi raksasa (OOB). */
private const val MAX_TRACKER_CHUNKS = 1024

/** Bukti kelengkapan satu sesi upload chunk (issue #1036): mencatat indeks
 *  chunk yang sungguh diterima server beserta panjangnya, supaya finalisasi
 *  bisa menolak berkas yang potongan tengahnya tak pernah tiba. Sebelumnya
 *  finalisasi hanya dipicu chunk terakhir dan tak ada state sesi sama
 *  sekali — offset == EOF selalu lolos — sehingga berkas tak lengkap bisa
 *  terbit sebagai upload sukses.
 *
 *  Murni (tanpa Android) agar teruji JVM. Semua pemanggilan terjadi di
 *  bawah kunci per-ID server (synchronized(lock.lock) di writeUploadChunk),
 *  jadi kelas ini sengaja tanpa sinkronisasi sendiri. */
class UploadChunkTracker {
    private var expectedChunks = 0
    private var lengths = LongArray(0)
    private var received = BooleanArray(0)

    var receivedCount = 0
        private set
    var totalBytes = 0L
        private set

    /** Mulai sesi baru dengan jumlah chunk [chunks] (0 = kosongkan).
     *  Menolak jumlah di luar 0..MAX_TRACKER_CHUNKS (issue #1592):
     *  negatif melempar NegativeArraySizeException, raksasa mengalokasi
     *  LongArray/BooleanArray sebesar itu — keduanya kini ditolak
     *  eksplisit sebelum alokasi. */
    fun reset(chunks: Int) {
        require(chunks in 0..MAX_TRACKER_CHUNKS) {
            "chunks di luar batas tracker: $chunks (0..$MAX_TRACKER_CHUNKS)"
        }
        expectedChunks = chunks
        lengths = LongArray(chunks)
        received = BooleanArray(chunks)
        receivedCount = 0
        totalBytes = 0L
    }

    /** Samakan sesi dengan jumlah chunk request ini: jumlah yang berbeda
     *  berarti sesi/percobaan lain, catatan lama tak bisa dipercaya. */
    fun ensureSession(chunks: Int) {
        if (expectedChunks != chunks) reset(chunks)
    }

    /** Tanam potongan awalan yang sudah ada di berkas tmp dari sesi
     *  sebelum server restart (tracker per-instance hilang, tmp di disk
     *  bertahan untuk resume — pola retensi #252). Protokol klien resmi
     *  menulis berurutan dengan ukuran chunk tetap, jadi offset chunk
     *  [chunkIdx] adalah chunkIdx x ukuran chunk: awalan utuh di disk
     *  pasti chunk 0..k-1 berukuran penuh. Chunk yang sedang dikirim tak
     *  pernah ditebak (walau byte-nya kebetulan sudah di disk) — ia dicatat
     *  hanya sesudah penulisannya sendiri berhasil. No-op bila tracker
     *  sudah punya catatan sesi ini.
     *
     *  Grid wajib terbukti, bukan ditebak (issue #1895): dulu ukuran chunk
     *  dihitung dari `offset / chunkIdx` lalu prefix ditanam walau tmp
     *  lebih panjang/pendek dari offset — tmp yang disusun percobaan lain
     *  (ukuran chunk berbeda, byte di luar prefix) ikut ditandai diterima,
     *  sehingga berkas campuran byte lama+baru bisa terbit sebagai sukses.
     *  Kini seed hanya bila tmp BERAKHIR persis di offset chunk ini
     *  (`tmpLength == offset`): prefix di disk persis chunk 0..k-1 penuh
     *  menurut grid sesi berjalan, tanpa byte ekstra yang tak terverifikasi.
     *  Bila tmp lebih panjang/pendek, klien harus mengirim ulang dari
     *  chunk 0 (yang memotong tmp dan memulai sesi bersih). */
    fun seedPrefix(chunkIdx: Int, offset: Long, tmpLength: Long) {
        if (receivedCount > 0 || chunkIdx <= 0 || offset <= 0L) return
        if (offset % chunkIdx != 0L) return
        if (tmpLength != offset) return
        val chunkSize = offset / chunkIdx
        if (chunkSize <= 0L) return
        // Dijepit ke expectedChunks (issue #1592): chunkIdx boleh
        // melebihi sesi (pemanggil baru tanpa validasi) — dulu
        // received[0..present) bisa OOB bila present > expectedChunks.
        val present = minOf(chunkIdx.toLong(), tmpLength / chunkSize, expectedChunks.toLong()).toInt()
        for (i in 0 until present) {
            if (!received[i]) {
                received[i] = true
                lengths[i] = chunkSize
                receivedCount++
                totalBytes += chunkSize
            }
        }
    }

    /** Catat satu chunk yang penulisannya berhasil. Kirim-ulang indeks
     *  yang sama tak menggandakan hitungan; panjang yang berubah menyesuaikan
     *  total (selisihnya nanti tertangkap isComplete melawan panjang tmp). */
    fun record(chunkIdx: Int, length: Long) {
        // Panjang negatif juga ditolak (issue #1592): ia merusak
        // totalBytes dan bisa membuat isComplete salah menilai.
        if (chunkIdx < 0 || chunkIdx >= expectedChunks || length < 0) return
        if (received[chunkIdx]) {
            totalBytes += length - lengths[chunkIdx]
        } else {
            received[chunkIdx] = true
            receivedCount++
            totalBytes += length
        }
        lengths[chunkIdx] = length
    }

    /** Batalkan bukti satu chunk (issue #2462): penimpaan chunk yang
     *  gagal di tengah meninggalkan tmp tertimpa sebagian, jadi
     *  catatan "diterima utuh" dari percobaan sebelumnya tak boleh
     *  bertahan — kalau tidak, berkas campuran bisa lolos gerbang
     *  kelengkapan. Dipanggil SEBELUM byte penimpaan ditulis, jadi
     *  kegagalan salin apa pun sesudahnya otomatis tak terbukti.
     *  Idempoten dan aman untuk indeks di luar sesi. */
    fun invalidate(chunkIdx: Int) {
        if (chunkIdx < 0 || chunkIdx >= expectedChunks || !received[chunkIdx]) return
        received[chunkIdx] = false
        receivedCount--
        totalBytes -= lengths[chunkIdx]
        lengths[chunkIdx] = 0L
    }

    /** Lengkap hanya bila SEMUA indeks tercatat dan jumlah panjangnya
     *  persis panjang berkas tmp yang akan diterbitkan. */
    fun isComplete(tmpLength: Long): Boolean =
        expectedChunks > 0 && receivedCount == expectedChunks && totalBytes == tmpLength

    fun missingCount(): Int = expectedChunks - receivedCount
}
