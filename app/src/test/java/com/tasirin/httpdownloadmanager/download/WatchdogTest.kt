package com.tasirin.httpdownloadmanager.download

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException

class WatchdogTest {
    @Test fun lambatTapiBergerak_tidakDivonis() {
        val w = DownloadHealthWatchdog(0)
        var downloaded = 0L
        var t = 0L
        try {
            repeat(120) {
                t += 1000
                downloaded += 1500
                w.check(t, downloaded, 1_000_000L, 1500L)
            }
        } catch (e: IOException) {
            fail("byte bergerak 120 detik tak boleh divonis: ${e.message}")
        }
        // Asersi nilai nyata (bukan `downloaded > 0` yang trivial):
        // 120 panggilan x 1500 byte = 180.000 byte terakumulasi.
        assertEquals(180_000L, downloaded)
        // Kontrol positif: byte yang sama-sama lambat tetapi MACET wajib
        // divonis — bila check() jadi no-op, kontrol ini yang memerahkan tes.
        val beku = DownloadHealthWatchdog(0)
        var tb = 0L
        repeat(19) {
            tb += 1000
            beku.check(tb, 5000L, 1_000_000L, 1500L)
        }
        try {
            beku.check(22_000L, 5000L, 1_000_000L, 1500L)
            fail("kontrol: byte macet 20 detik harus divonis")
        } catch (_: IOException) { // audit-ignore: kotlin_empty_catch (pola uji: tangkapan IOException adalah jalur sukses yang diharapkan)
        }
    }

    @Test fun macetDenganSpeedBasi_divonis20Detik() {
        val w = DownloadHealthWatchdog(0)
        var t = 0L
        repeat(19) {
            t += 1000
            w.check(t, 5000L, 1_000_000L, 1500L)
        }
        // Panggilan pertama (t=1000) tercatat sebagai progres sehingga
        // slowSince mulai di t=2000 -> vonis jatuh di t=22000.
        try {
            w.check(22_000L, 5000L, 1_000_000L, 1500L)
            fail("harus melempar IOException saat byte macet 20 detik")
        } catch (_: IOException) { // audit-ignore: kotlin_empty_catch (pola uji: tangkapan IOException adalah jalur sukses yang diharapkan)
        }
    }

    @Test fun stallNol_divonis30Detik() {
        val w = DownloadHealthWatchdog(0)
        var t = 0L
        repeat(29) {
            t += 1000
            w.check(t, 5000L, 1_000_000L, 0L)
        }
        // Panggilan pertama (t=1000) tercatat sebagai progres sehingga
        // lastAt mulai di t=1000 -> vonis stall jatuh di t=31000.
        try {
            w.check(31_000L, 5000L, 1_000_000L, 0L)
            fail("harus melempar IOException saat stall 30 detik")
        } catch (_: IOException) { // audit-ignore: kotlin_empty_catch (pola uji: tangkapan IOException adalah jalur sukses yang diharapkan)
        }
    }

    @Test fun macetDenganSpeedEmaTinggi_divonisStall30Detik() {
        // Issue #1898: EMA SpeedTracker dipertahankan saat aliran macet
        // (tak pernah turun ke 0 sesudah sempat jalan), jadi watchdog
        // yang hanya memvonis `speed == 0L` lumpuh di jalur single-stream.
        // Byte beku 30 detik + EMA basi 500 KB/s wajib divonis stall
        // oleh helper `isStalled` (gerak byte, bukan proksi speed-nol).
        val w = DownloadHealthWatchdog(0)
        w.check(1_000L, 5000L, 1_000_000L, 500_000L)
        try {
            w.check(31_000L, 5000L, 1_000_000L, 500_000L)
            fail("harus melempar IOException saat byte macet 30 detik walau speed EMA masih tinggi")
        } catch (_: IOException) { // audit-ignore: kotlin_empty_catch (pola uji: tangkapan IOException adalah jalur sukses yang diharapkan)
        }
        // Kontrol positif total tak diketahui: vonis yang sama wajib jatuh.
        val tanpaTotal = DownloadHealthWatchdog(0)
        tanpaTotal.check(1_000L, 5000L, 0L, 500_000L)
        try {
            tanpaTotal.check(31_000L, 5000L, 0L, 500_000L)
            fail("kontrol: total tak diketahui tapi stall 30 detik harus divonis walau speed EMA tinggi")
        } catch (_: IOException) { // audit-ignore: kotlin_empty_catch (pola uji: tangkapan IOException adalah jalur sukses yang diharapkan)
        }
        // Kontrol negatif: limit rendah tetap membebaskan vonis (kunci tes
        // limitTurunKeRendahDiTengah_membebaskanVonisLambat) — byte beku
        // 40 detik di bawah limit 1 KB/s tak boleh divonis stall.
        val berlimit = DownloadHealthWatchdog(1)
        var t = 0L
        try {
            repeat(40) {
                t += 1000
                berlimit.check(t, 5000L, 1_000_000L, 500_000L)
            }
        } catch (e: IOException) {
            fail("limit 1 KB/s membebaskan vonis stall: ${e.message}")
        }
        assertEquals(40_000L, t)
    }

    @Test fun limitUserRendah_bebasVonisLambat() {
        val w = DownloadHealthWatchdog(1)
        var t = 0L
        try {
            repeat(25) {
                t += 1000
                w.check(t, 5000L, 1_000_000L, 1000L)
            }
        } catch (e: IOException) {
            fail("limit 1 KB/s membebaskan vonis lambat: ${e.message}")
        }
        // Kontrol positif: tanpa limit, kecepatan yang sama wajib divonis.
        val tanpaLimit = DownloadHealthWatchdog(0)
        var tc = 0L
        repeat(19) {
            tc += 1000
            tanpaLimit.check(tc, 5000L, 1_000_000L, 1000L)
        }
        try {
            tanpaLimit.check(22_000L, 5000L, 1_000_000L, 1000L)
            fail("kontrol: kecepatan 1000 B/s tanpa limit harus divonis lambat")
        } catch (_: IOException) { // audit-ignore: kotlin_empty_catch (pola uji: tangkapan IOException adalah jalur sukses yang diharapkan)
        }
    }

    @Test fun batasLimitedLow_tepatDiAmbang() {
        // isLimitedLow murni (issue #1509): 2 KB/s tepat di ambang
        // 2048 B/s (<=) sehingga bebas vonis; 3 KB/s di atasnya.
        // Ekspektasi dibuktikan port Python 1:1 (port_1509_watchdog.py).
        assertTrue(!DownloadHealthWatchdog.isLimitedLow(0))
        assertTrue(DownloadHealthWatchdog.isLimitedLow(1))
        assertTrue(DownloadHealthWatchdog.isLimitedLow(2))
        assertTrue(!DownloadHealthWatchdog.isLimitedLow(3))
        assertTrue(!DownloadHealthWatchdog.isLimitedLow(-1))
    }

    @Test fun limitTurunKeRendahDiTengah_membebaskanVonisLambat() {
        // Issue #1509 arah A: watchdog dibuat TANPA limit, lalu pengguna
        // menurunkan limit ke 1 KB/s di tengah attempt (fitur #747
        // berlaku langsung). Vonis dinilai dari limit TERKINI, jadi
        // kecepatan rendah sesudahnya adalah akibat limit yang sah —
        // watchdog beku ala lama akan memvonis palsu di t=22000.
        var limit = 0
        val w = DownloadHealthWatchdog(limitSupplier = { limit })
        var t = 0L
        try {
            repeat(10) {
                t += 1000
                w.check(t, 5000L, 1_000_000L, 1500L)
            }
            limit = 1
            repeat(30) {
                t += 1000
                w.check(t, 5000L, 1_000_000L, 1000L)
            }
        } catch (e: IOException) {
            fail("limit turun ke 1 KB/s di tengah harus membebaskan vonis: ${e.message}")
        }
        // Kontrol positif: limit tetap 0, kecepatan yang sama wajib divonis.
        val tetapTanpaLimit = DownloadHealthWatchdog(0)
        var tc = 0L
        repeat(19) {
            tc += 1000
            tetapTanpaLimit.check(tc, 5000L, 1_000_000L, 1500L)
        }
        try {
            tetapTanpaLimit.check(22_000L, 5000L, 1_000_000L, 1500L)
            fail("kontrol: kecepatan 1500 B/s tanpa limit harus divonis lambat")
        } catch (_: IOException) { // audit-ignore: kotlin_empty_catch (pola uji: tangkapan IOException adalah jalur sukses yang diharapkan)
        }
    }

    @Test fun limitDihapusDiTengah_vonisLambatAktifLagi() {
        // Issue #1509 arah B: limit 1 KB/s membebaskan vonis selama
        // aktif; sesudah pengguna menghapus limit di tengah attempt,
        // kecepatan rendah bukan lagi akibat limit dan vonis lambat
        // 20 detik wajib hidup lagi (slowSince mulai dari peralihan).
        var limit = 1
        val w = DownloadHealthWatchdog(limitSupplier = { limit })
        var t = 0L
        repeat(10) {
            t += 1000
            w.check(t, 5000L, 1_000_000L, 1000L)
        }
        limit = 0
        repeat(19) {
            t += 1000
            w.check(t, 5000L, 1_000_000L, 1000L)
        }
        // slowSince mulai di t=11000 (panggilan pertama sesudah limit
        // dihapus) -> vonis jatuh di t=31000.
        try {
            w.check(31_000L, 5000L, 1_000_000L, 1000L)
            fail("harus melempar IOException: vonis lambat aktif lagi sesudah limit dihapus")
        } catch (_: IOException) { // audit-ignore: kotlin_empty_catch (pola uji: tangkapan IOException adalah jalur sukses yang diharapkan)
        }
    }

    @Test fun selesaiAtauTotalNol_tidakDivonis() {
        val w = DownloadHealthWatchdog(0)
        try {
            w.check(100_000L, 1_000_000L, 1_000_000L, 0L)
            w.check(100_000L, 0L, 0L, 0L)
        } catch (e: IOException) {
            fail("unduhan selesai / total nol tak boleh divonis: ${e.message}")
        }
        // Kontrol positif: unduhan yang BELUM selesai dan macet 30 detik
        // dengan parameter yang sama wajib divonis stall.
        val belumSelesai = DownloadHealthWatchdog(0)
        belumSelesai.check(1_000L, 5000L, 1_000_000L, 0L)
        try {
            belumSelesai.check(31_000L, 5000L, 1_000_000L, 0L)
            fail("kontrol: byte macet 30 detik sebelum selesai harus divonis stall")
        } catch (_: IOException) { // audit-ignore: kotlin_empty_catch (pola uji: tangkapan IOException adalah jalur sukses yang diharapkan)
        }
    }

    @Test fun melewatiTotalLaluMacet_divonisStall() {
        // Issue #618: total dinyatakan 100_000 tetapi 150_000 byte
        // terkirim (server under-declare, ditoleransi #170) lalu
        // koneksi macet total — vonis macet wajib tetap hidup dengan
        // memperlakukan total sebagai tak diketahui.
        val w = DownloadHealthWatchdog(0)
        w.check(1_000L, 150_000L, 100_000L, 0L)
        try {
            w.check(31_000L, 150_000L, 100_000L, 0L)
            fail("harus melempar IOException saat byte macet 30 detik sesudah melewati total")
        } catch (_: IOException) { // audit-ignore: kotlin_empty_catch (pola uji: tangkapan IOException adalah jalur sukses yang diharapkan)
        }
    }

    @Test fun melewatiTotalLambatBergerak_tidakDivonisLambat() {
        // Mode total-tak-diketahui tak punya vonis lambat: byte yang
        // melewati total tetapi terus bergerak tak boleh divonis.
        val w = DownloadHealthWatchdog(0)
        var downloaded = 150_000L
        var t = 0L
        try {
            while (t <= 120_000L) {
                w.check(t, downloaded, 100_000L, 1500L)
                downloaded += 150L
                t += 1_000L
            }
        } catch (e: IOException) {
            fail("byte melewati total tapi bergerak tak boleh divonis lambat: ${e.message}")
        }
        // 121 panggilan x 150 byte: nilai akhir membuktikan loop benar jalan.
        assertEquals(150_000L + 121L * 150L, downloaded)
        // Kontrol positif: byte melewati total lalu MACET wajib divonis stall.
        val macet = DownloadHealthWatchdog(0)
        macet.check(1_000L, 150_000L, 100_000L, 0L)
        try {
            macet.check(31_000L, 150_000L, 100_000L, 0L)
            fail("kontrol: byte macet 30 detik sesudah melewati total harus divonis stall")
        } catch (_: IOException) { // audit-ignore: kotlin_empty_catch (pola uji: tangkapan IOException adalah jalur sukses yang diharapkan)
        }
    }


    @Test fun totalNolBergerak_tidakDivonisLambat() {
        // Unknown-length bersifat burst: byte bergerak tak boleh kena
        // vonis lambat 20 detik seperti total diketahui.
        val w = DownloadHealthWatchdog(0)
        var downloaded = 0L
        var t = 0L
        try {
            repeat(60) {
                t += 1000
                downloaded += 1500
                w.check(t, downloaded, 0L, 1500L)
            }
        } catch (e: IOException) {
            fail("total tak diketahui tapi byte bergerak tak boleh divonis: ${e.message}")
        }
        assertEquals(90_000L, downloaded)
        // Kontrol positif: total tak diketahui tapi byte MACET wajib divonis stall.
        val macet = DownloadHealthWatchdog(0)
        macet.check(1_000L, 5000L, 0L, 0L)
        try {
            macet.check(31_000L, 5000L, 0L, 0L)
            fail("kontrol: total tak diketahui tapi stall 30 detik harus divonis")
        } catch (_: IOException) { // audit-ignore: kotlin_empty_catch (pola uji: tangkapan IOException adalah jalur sukses yang diharapkan)
        }
    }

    @Test fun tetesanSatuBytePer29Detik_divonis() {
        // Issue #2733: 1 byte/29 detik mereset vonis macet dan
        // lambat selamanya. Jendela laju mentah memvonis pada
        // check t=116000 (gain 3 byte dalam 87 detik jendela).
        val w = DownloadHealthWatchdog(0)
        var verdictAt = -1L
        var now = 0L
        try {
            for (i in 1..20) {
                now = i * 29_000L
                w.check(now, i.toLong(), 1_000_000L, 0L)
            }
        } catch (_: IOException) { // audit-ignore: kotlin_empty_catch (pola uji: tangkapan IOException adalah jalur sukses yang diharapkan)
            verdictAt = now
        }
        assertEquals(116_000L, verdictAt)
        // Total tak diketahui pun divonis (chunked menetes).
        val chunked = DownloadHealthWatchdog(0)
        try {
            for (i in 1..20) {
                chunked.check(i * 29_000L, i.toLong(), 0L, 0L)
            }
            fail("tetesan chunked harus divonis")
        } catch (_: IOException) { // audit-ignore: kotlin_empty_catch (pola uji: tangkapan IOException adalah jalur sukses yang diharapkan)
        }
        // Kontrol negatif: lambat berguna 150 B/s lolos 180 detik.
        val berguna = DownloadHealthWatchdog(0)
        try {
            var t = 0L
            repeat(180) {
                t += 1000
                berguna.check(t, 150L * t / 1000L, 1_000_000L, 150L)
            }
        } catch (e: IOException) {
            fail("150 B/s stabil tak boleh divonis tetesan: ${e.message}")
        }
    }

    @Test fun limitDinaikkanDiAkhirJendela_takDivonisTetesan() {
        // Issue #2801: jendela 60 detik yang gain-nya kecil karena
        // limit pengguna 1 KB/s tak boleh divonis tetesan hanya
        // karena limit dinaikkan/dihapus di akhir jendela. Nilai
        // harapan dibuktikan port Python 1:1
        // (audit-dm-20261225-6/port-2801.py).
        var limit = 1
        val w = DownloadHealthWatchdog(limitSupplier = { limit })
        try {
            w.check(1_000L, 0L, 1_000_000L, 0L)
            for (t in 2_000L..60_000L step 1_000L) {
                w.check(t, t / 1000L, 1_000_000L, 0L)
            }
            limit = 0
            w.check(61_000L, 60L, 1_000_000L, 0L)
        } catch (e: IOException) {
            fail("jendela tertahan limit sah tak boleh divonis: ${e.message}")
        }
        // Jendela berikutnya tanpa limit dan tetap menetes: vonis.
        w.check(62_000L, 61L, 1_000_000L, 0L)
        try {
            w.check(121_000L, 120L, 1_000_000L, 0L)
            fail("tetesan tanpa limit di jendela berikut harus divonis")
        } catch (_: IOException) { // audit-ignore: kotlin_empty_catch (pola uji: tangkapan IOException adalah jalur sukses yang diharapkan)
        }
    }

    @Test fun limitGabunganTerbagiBanyakAliran_bebasVonisTetesan() {
        // Issue #2859: limit global 3 KB/s terbagi ke 40 aliran —
        // jatah per aliran jauh di bawah ambang, tetesan sah tak
        // boleh divonis macet. Nilai harapan port Python 1:1.
        assertTrue(DownloadHealthWatchdog.isLimitedLow(3, streams = 2))
        assertTrue(DownloadHealthWatchdog.isLimitedLow(80, streams = 40))
        assertTrue(!DownloadHealthWatchdog.isLimitedLow(100, streams = 40))
        assertTrue(!DownloadHealthWatchdog.isLimitedLow(0, streams = 40))
        val w = DownloadHealthWatchdog({ 3 }, streamsSupplier = { 40 })
        try {
            w.check(1_000L, 0L, 1_000_000L, 0L)
            for (t in 2_000L..61_000L step 1_000L) {
                w.check(t, t / 1000L, 1_000_000L, 0L)
            }
        } catch (e: IOException) {
            fail("tetesan akibat limit gabungan sah tak boleh divonis: ${e.message}")
        }
    }

    @Test fun agregatSehat_segmenTersepiTakDivonisTetesan() {
        // Issue #2859 tanpa limit: aliran ini menetes 60 byte/60 dtk
        // tetapi agregat item bergerak 6000 byte — hanya tersepi
        // pembagian, bukan mati. Agregat ikut diam di jendela
        // berikutnya = vonis jatuh.
        var aggregate = 0L
        val w = DownloadHealthWatchdog(
            { 0 },
            aggregateSupplier = { aggregate }
        )
        try {
            aggregate = 0L
            w.check(1_000L, 0L, 1_000_000L, 0L)
            for (t in 2_000L..61_000L step 1_000L) {
                aggregate = (t / 1000L) * 100L
                w.check(t, t / 1000L, 1_000_000L, 0L)
            }
        } catch (e: IOException) {
            fail("agregat sehat tak boleh memvonis aliran tersepi: ${e.message}")
        }
        try {
            for (t in 62_000L..121_000L step 1_000L) {
                w.check(t, 61L + (t / 1000L - 61L), 1_000_000L, 0L)
            }
            fail("agregat diam + tetesan harus divonis")
        } catch (_: IOException) { // audit-ignore: kotlin_empty_catch (pola uji: tangkapan IOException adalah jalur sukses yang diharapkan)
        }
    }

    @Test fun totalNolMacetTotal_divonisStall() {
        val w = DownloadHealthWatchdog(0)
        w.check(1_000L, 5000L, 0L, 0L)
        try {
            w.check(31_000L, 5000L, 0L, 0L)
            fail("harus melempar IOException saat total tak diketahui tapi stall 30 detik")
        } catch (_: IOException) { // audit-ignore: kotlin_empty_catch (pola uji: tangkapan IOException adalah jalur sukses yang diharapkan)
        }
    }
}
