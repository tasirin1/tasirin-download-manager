package com.tasirin.httpdownloadmanager.util

/** Opsi batas kecepatan (Kbps) dipakai spinner MainActivity & SettingsActivity. */
/* Disentralisasi agar daftar tidak dobel dan mudah diubah di satu tempat. */
object SpeedOptions {
    val SPEED_KBPS = intArrayOf(0, 128, 256, 512, 1024, 2048, 5120)

    /** Vonis Simpan dialog Limit & Priority per field
     *  (issue #2889): field yang posisinya tak berubah dari
     *  saat dialog dibuka = tak disentuh pengguna, jadi nilai
     *  segar engine menang — snapshot dialog tak menimpa
     *  perubahan remote (limit_priority) diam-diam. Field
     *  yang disentuh memakai pilihan spinner; indeks tak sah
     *  (termasuk opsi custom di luar daftar) jatuh ke nilai
     *  segar, lalu snapshot. Murni agar bisa di-unit-test. */
    fun resolveLimitPrioritySave(
        initialSpeedIndex: Int,
        selectedSpeedIndex: Int,
        snapshotSpeedKbps: Int,
        freshSpeedKbps: Int?,
        initialPriorityIndex: Int,
        selectedPriorityIndex: Int,
        priorityValues: IntArray,
        snapshotPriority: Int,
        freshPriority: Int?
    ): Pair<Int, Int> {
        val speed = if (selectedSpeedIndex == initialSpeedIndex) {
            freshSpeedKbps ?: snapshotSpeedKbps
        } else {
            SPEED_KBPS.getOrElse(selectedSpeedIndex) {
                freshSpeedKbps ?: snapshotSpeedKbps
            }
        }
        val priority = if (selectedPriorityIndex == initialPriorityIndex) {
            freshPriority ?: snapshotPriority
        } else {
            priorityValues.getOrElse(selectedPriorityIndex) {
                freshPriority ?: snapshotPriority
            }
        }
        return speed to priority
    }
}
