package com.tasirin.httpdownloadmanager.remote

import com.tasirin.httpdownloadmanager.SourceLocator
import com.tasirin.httpdownloadmanager.util.VolumePaths
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class ServerSecurityTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun root(): File = tmp.newFolder("root")

    @Test
    fun zipToken_wajibHeader_tokenUnduhTanpaHeader() {
        // Penerbit token tak boleh dicetak CSRF tag-img.
        assertFalse(ServerSecurity.isStateChangeAllowed("GET", "/api/zip_token", null))
        assertTrue(ServerSecurity.isStateChangeAllowed("GET", "/api/zip_token", "XMLHttpRequest"))
        // ZIP tetap dijaga seperti sebelumnya.
        assertFalse(ServerSecurity.isStateChangeAllowed("GET", "/api/fs_zip?path=x", null))
        assertTrue(ServerSecurity.isHeaderRequiredGetUri("/api/zip_token"))
        assertTrue(ServerSecurity.isHeaderRequiredGetUri("/api/media_zip"))
        assertFalse(ServerSecurity.isHeaderRequiredGetUri("/api/downloads"))
    }

    @Test
    fun zipToken_terikatSatuTargetPersis() {
        // Issue #3056: kunci target dari URL yang dinyatakan saat
        // mencetak token wajib sama dengan kunci dari parameter
        // sesi sajian, dan target lain menghasilkan kunci beda.
        // Ekspektasi dibuktikan port-3056-zip-token-bind.py.
        assertEquals(
            ServerSecurity.zipTokenTargetKey(
                "/api/fs_zip", mapOf("path" to listOf("f:/storage/Download"))
            ),
            ServerSecurity.zipTokenTargetKeyForUrl(
                "/api/fs_zip?path=f%3A%2Fstorage%2FDownload"
            )
        )
        assertNull(ServerSecurity.zipTokenTargetKeyForUrl("/api/fs_zip"))
        assertNull(ServerSecurity.zipTokenTargetKeyForUrl("/api/other?path=x"))
        assertEquals(
            ServerSecurity.zipTokenTargetKey(
                "/api/media_zip",
                mapOf(
                    "tokens" to listOf("b,a"),
                    "paths" to listOf("f:/y", "f:/x")
                )
            ),
            ServerSecurity.zipTokenTargetKeyForUrl(
                "/api/media_zip?paths=f%3A%2Fx&tokens=a%2Cb" +
                    "&paths=f%3A%2Fy&zt=zzz"
            )
        )
        // Wiring: mint mewajibkan target, pemakaian pertama
        // mengonsumsi, klien remote menyatakan targetnya.
        val server = SourceLocator.findSource(
            "src/main/java/com/tasirin/httpdownloadmanager/remote/HttpControlServer.kt"
        )!!.readText()
        assertTrue(server.contains("zipTokenTargetKeyForUrl("))
        assertTrue(server.contains("live.targetKey != targetKey"))
        assertTrue(server.contains("burned.targetKey == targetKey"))
    }

    @Test
    fun redactUri_tokenShareDanStreamPartDisamarkan_idBiasaTampil() {
        // /share/<token> setara password: wajib disensor di log/ekspor TXT.
        assertEquals("/share/<redacted>", ServerSecurity.redactUriForLog("/share/AbC123xYz"))
        assertEquals("/stream_part/<redacted>", ServerSecurity.redactUriForLog("/stream_part/qwerty9"))
        // ID item biasa bukan rahasia: tetap tampil untuk korelasi debug.
        assertEquals("/file/abc123", ServerSecurity.redactUriForLog("/file/abc123"))
        assertEquals("/api/downloads", ServerSecurity.redactUriForLog("/api/downloads"))
        assertEquals("", ServerSecurity.redactUriForLog(""))
        // Issue #2569: matrix param kredensial di path request
        // sendiri ikut tersamar, segmen sesudahnya tetap tampil.
        assertEquals(
            "/token=<redacted>",
            ServerSecurity.redactUriForLog("/token=SECRET123")
        )
        assertEquals(
            "/app;token=<redacted>/f",
            ServerSecurity.redactUriForLog("/app;token=SECRET123/f")
        )
        assertEquals(
            "/cookie=<redacted>",
            ServerSecurity.redactUriForLog("/cookie=SECRET123")
        )
        assertEquals(
            "/tok%65n=<redacted>",
            ServerSecurity.redactUriForLog("/tok%65n=SECRET123")
        )
    }

    @Test
    fun redactQuery_namaTerenkodeHurufDisamarkan() {
        // Issue #2566: server men-decode nama parameter, jadi
        // p%69n/tok%65n/z%74 adalah pin/token/zt yang sah dan
        // nilainya tak boleh tercatat mentah di log/ekspor.
        assertEquals(
            "?p%69n=<redacted>&nonce=<redacted>",
            ServerSecurity.redactQueryForLog("?p%69n=SECRET123&nonce=abc")
        )
        assertEquals(
            "?tok%65n=<redacted>",
            ServerSecurity.redactQueryForLog("?tok%65n=SECRET123")
        )
        assertEquals(
            "?z%74=<redacted>",
            ServerSecurity.redactQueryForLog("?z%74=SECRET123")
        )
        assertEquals(
            "?%74oken=<redacted>",
            ServerSecurity.redactQueryForLog("?%74oken=SECRET123")
        )
        assertEquals(
            "?auth%5Ftok%65n=<redacted>",
            ServerSecurity.redactQueryForLog("?auth%5Ftok%65n=SECRET123")
        )
        // Penjaga hitung dan nama jinak terenkode tetap tampil.
        assertEquals(
            "?p%69n_count=3",
            ServerSecurity.redactQueryForLog("?p%69n_count=3")
        )
        assertEquals(
            "?n%61me=hello",
            ServerSecurity.redactQueryForLog("?n%61me=hello")
        )
        // Segmen path URL eksternal ikut dipindai nama terenkode.
        assertEquals(
            "https://cdn.example.com/tok%65n=<redacted>/f.mp4",
            ServerSecurity.redactUrlForLog("https://cdn.example.com/tok%65n=SECRET123/f.mp4")
        )
    }

    @Test
    fun redactQuery_namaKredensialUmumDisamarkan() {
        // Issue #2567: cookie/csrf/jwt/code dan kawan-kawannya,
        // termasuk bentuk bersegmen keluarga kode yang fused-nya
        // sudah ditutup #2206.
        val names = listOf(
            "cookie", "cookies", "set-cookie", "sessioncookie", "authcookie",
            "cookie_value", "cookie_hash", "csrf", "xsrf", "csrf_hash", "jwt",
            "code", "refresh", "access", "oauth", "ticket", "remember_me",
            "security_code", "securitycode", "access_code", "recovery_code",
            "backup_code", "sms_code", "email_code", "login_code", "one_time_code"
        )
        for (name in names) {
            assertEquals(
                "?$name=<redacted>",
                ServerSecurity.redactQueryForLog("?$name=SECRET123")
            )
        }
        // Bentuk camelCase ikut tertutup.
        assertEquals(
            "?userCookie=<redacted>",
            ServerSecurity.redactQueryForLog("?userCookie=SECRET123")
        )
        assertEquals(
            "?cookieValue=<redacted>",
            ServerSecurity.redactQueryForLog("?cookieValue=SECRET123")
        )
        assertEquals(
            "?accessCode=<redacted>",
            ServerSecurity.redactQueryForLog("?accessCode=SECRET123")
        )
        // Penjaga hitung dan keputusan tampil lama tetap berlaku.
        for (name in listOf("cookie_count", "code_count", "access_count", "mytoken", "client_id")) {
            assertEquals(
                "?$name=SECRET123",
                ServerSecurity.redactQueryForLog("?$name=SECRET123")
            )
        }
    }

    @Test
    fun redactLogText_headerJsonKolonDisamarkan() {
        // Issue #2568: bentuk header/JSON/kolon di teks bebas log
        // (pesan exception, dump header) tak boleh lolos ke ekspor.
        val cases = mapOf(
            "Authorization: Bearer SECRET123" to "Authorization: <redacted>",
            "Authorization: Basic SECRET123" to "Authorization: <redacted>",
            "Cookie: session=SECRET123; theme=dark" to "Cookie: <redacted>",
            "Set-Cookie: session=SECRET123; Path=/" to "Set-Cookie: <redacted>",
            "X-Api-Key: SECRET123" to "X-Api-Key: <redacted>",
            "token: SECRET123" to "token: <redacted>",
            "pin: SECRET123" to "pin: <redacted>",
            "{\"token\":\"SECRET123\"}" to "{\"token\":\"<redacted>\"}",
            "{\"pin\":123456}" to "{\"pin\":<redacted>}",
            "{\"cookie\":\"SECRET123\"}" to "{\"cookie\":\"<redacted>\"}",
            "{\"authorization\":\"Bearer SECRET123\"}"
                to "{\"authorization\":\"<redacted>\"}",
            "?data={\"token\":\"SECRET123\"}" to "?data={\"token\":\"<redacted>\"}",
            "ftp://user:SECRET123@h/f" to "ftp://<redacted>@h/f",
            "ws://user:SECRET123@h/f" to "ws://<redacted>@h/f",
            "//user:SECRET123@h/f" to "//<redacted>@h/f"
        )
        for ((input, expected) in cases) {
            assertEquals(expected, ServerSecurity.redactLogTextForExport(input))
        }
        // Log biasa dan nama hitung tetap tampil utuh.
        assertEquals(
            "LOGIN FAILED: wrong PIN (attempt 2)",
            ServerSecurity.redactLogTextForExport("LOGIN FAILED: wrong PIN (attempt 2)")
        )
        assertEquals(
            "token_count: 3",
            ServerSecurity.redactLogTextForExport("token_count: 3")
        )
    }

    @Test
    fun redactLogText_skemaAuthNamaNonstandarDisamarkan() {
        // Issue #2678: skema dua token pada nama auth/token dan
        // dump Authorization tanpa kolon tak boleh menyisakan
        // kredensial sesudah kata skema.
        val cases = mapOf(
            "Auth: Bearer SECRET123" to "Auth: <redacted>",
            "Token: Bearer SECRET123" to "Token: <redacted>",
            "auth=Basic SECRET123" to "auth=<redacted>",
            "Authorization Bearer SECRET123"
                to "Authorization Bearer <redacted>",
            "proxy-authorization Bearer SECRET123"
                to "proxy-authorization Bearer <redacted>",
            "Authorization Basic dXNlcjpwYXNz"
                to "Authorization Basic <redacted>",
            "Authorization Digest username=alice, response=0123456789abcdef"
                to "Authorization Digest <redacted>",
            "Auth: Digest response=0123456789abcdef" to "Auth: <redacted>",
            "Authorization Negotiate TlRMTVNTUAABAAAAB4IIog=="
                to "Authorization Negotiate <redacted>",
            "Authorization Bearer abcdefghij" to "Authorization Bearer <redacted>",
            "Authorization Bearer abc12" to "Authorization Bearer <redacted>",
            "Authorization\nBearer abcdefghij"
                to "Authorization\nBearer <redacted>"
        )
        for ((input, expected) in cases) {
            assertEquals(expected, ServerSecurity.redactLogTextForExport(input))
        }
        // Fail-closed (issue #2740): token sesudah nama+skema
        // eksplisit selalu disamarkan, termasuk kata yang tampak
        // prosa — token huruf-kecil/pendek tak terbedakan darinya.
        assertEquals(
            "authorization bearer <redacted> the note was checked",
            ServerSecurity.redactLogTextForExport(
                "authorization bearer expired the note was checked"
            )
        )
    }

    @Test
    fun redactLogText_digestTerlipatBerindentasi() {
        assertEquals(
            "Authorization Digest <redacted>",
            ServerSecurity.redactLogTextForExport("Authorization Digest username=x\n response=abc123hash")
        )
    }

    @Test
    fun redactLogText_headerDigestTerlipatBerindentasi() {
        assertEquals(
            "Authorization: <redacted>\nnext line",
            ServerSecurity.redactLogTextForExport("Authorization: Digest username=x\n response=abc123hash\nnext line")
        )
    }

    @Test
    fun redactLogText_digestBarisTakBerindentasi() {
        assertEquals(
            "Authorization Digest <redacted>\nresponse=<redacted>",
            ServerSecurity.redactLogTextForExport("Authorization Digest username=x\nresponse=abc123hash")
        )
    }

    @Test
    fun redactLogText_namaDigestTelanjang() {
        assertEquals(
            "cnonce=<redacted> opaque=<redacted>",
            ServerSecurity.redactLogTextForExport("cnonce=deadbeef opaque=xyz")
        )
    }

    @Test
    fun redactLogText_cookieBarisBerikutBukanKelanjutan() {
        assertEquals(
            "Cookie: <redacted>\nLOGIN OK",
            ServerSecurity.redactLogTextForExport("Cookie: a=b\nLOGIN OK")
        )
    }

    @Test
    fun redactLogText_segmenPanjangTanpaGarisMiringTetapDisamarkan() {
        // Issue #2676: pemeriksaan delimiter hanya menilai ekor
        // pendek, jadi segmen puluhan ribu karakter tanpa garis
        // miring tak lagi kuadratik; vonis redaksinya tak berubah,
        // termasuk delimiter terenkode di ujung segmen panjang.
        val panjang = "a".repeat(20_000)
        assertEquals(
            panjang + " token=<redacted>",
            ServerSecurity.redactLogTextForExport(panjang + " token=SECRET123")
        )
        assertEquals(
            // redactQueryForLog selalu mengawali hasil dengan "?".
            "?" + panjang + "%2526token%253D<redacted>",
            ServerSecurity.redactQueryForLog(panjang + "%2526token%253DSECRET123")
        )
    }

    @Test
    fun redactLogText_uriRaksasaTanpaSkemaTetapUtuhDanCepat() {
        // Issue #2866: skema URL di teks bebas kini dibatasi
        // 32 char; rentetan alfanumerik raksasa tanpa "://" tak
        // lagi kuadratik dan vonis redaksinya tak berubah.
        val panjang = "a".repeat(50_000)
        assertEquals(
            "GET /$panjang -> HTTP 401",
            ServerSecurity.redactLogTextForExport("GET /$panjang -> HTTP 401")
        )
        // Skema tepat 32 char dan skema lebih panjang sama-sama
        // tetap menyamarkan userinfo + query token.
        val skema32 = "a".repeat(32)
        assertEquals(
            "$skema32://<redacted>@h/f?token=<redacted>",
            ServerSecurity.redactLogTextForExport(
                "$skema32://user:sandi123@h/f?token=" + "abc123hash"
            )
        )
        val skema40 = "a".repeat(40)
        assertEquals(
            "$skema40://<redacted>@h/f?token=<redacted>",
            ServerSecurity.redactLogTextForExport(
                "$skema40://user:sandi123@h/f?token=" + "abc123hash"
            )
        )
    }

    @Test
    fun redactLogMessageForAppend_potongSebelumRedaksi() {
        // Issue #2866: pesan baris log dipotong 1.024 char
        // sebelum pipa redaksi; rahasia di dalam jendela tetap
        // tersamar, ekor raksasa tak diproses.
        val hasil = ServerSecurity.redactLogMessageForAppend(
            "FS DELETE: token=" + "abc123hash" + " /" + "p".repeat(5_000)
        )
        assertTrue(hasil.startsWith("FS DELETE: token=<redacted> /"))
        assertTrue(!hasil.contains("abc123hash"))
        assertTrue(hasil.length <= 1024)
        assertEquals(
            "LOGIN OK",
            ServerSecurity.redactLogMessageForAppend("LOGIN OK")
        )
    }

    @Test
    fun redactLogMessageForAppend_jsonPanjangTerpotongTetapTersamar() {
        // Issue #2948: potongan 1.024 char memutus nilai JSON
        // berkutip/array/objek panjang sehingga pola JSON tak
        // cocok dan awal rahasia tersimpan mentah. Penutup
        // sintetis sesudah potongan membuat pola menilai bentuk
        // utuhnya; nilai harapan dibuktikan port Python 1:1.
        val panjang = "A".repeat(2_000)
        val cases = mapOf(
            "ERROR {\"token\":\"$panjang\"}" to
                "ERROR {\"token\":\"<redacted>\"",
            "ERROR {\"token\": [\"$panjang\"]}" to
                "ERROR {\"token\": <redacted>",
            "ERROR {\"token\": {\"v\":\"$panjang\"}}" to
                "ERROR {\"token\": <redacted>",
            "ERROR {'token':'$panjang'}" to
                "ERROR {'token':'<redacted>'",
            "ERROR {\"token\":[[\"$panjang\"]]}" to
                "ERROR {\"token\":<redacted>",
            "ERROR {\"token\":{\"a\":{\"b\":\"$panjang\"}}}" to
                "ERROR {\"token\":<redacted>",
            "note: token: \"$panjang\"" to
                "note: token: \"<redacted>\"",
            "note: token='$panjang'" to
                "note: token='<redacted>'",
            "FS DELETE: token=$panjang /ppp" to
                "FS DELETE: token=<redacted>",
            "Authorization: Bearer $panjang" to
                "Authorization: <redacted>",
            "GET http://h/f?token=$panjang HTTP/1.1" to
                "GET http://h/f?token=<redacted>"
        )
        for ((input, expected) in cases) {
            assertEquals(
                expected,
                ServerSecurity.redactLogMessageForAppend(input)
            )
        }
        // Backslash tepat di batas potongan tak meng-escape
        // penutup sintetis; kontrol pendek dan jinak panjang
        // tetap persis seperti sebelumnya.
        assertEquals(
            "ERROR {\"token\":\"<redacted>\"",
            ServerSecurity.redactLogMessageForAppend(
                "ERROR {\"token\":\"" + "A".repeat(1_005) +
                    "\\" + panjang + "\"}"
            )
        )
        assertEquals(
            "ERROR {\"token\":\"<redacted>\"}",
            ServerSecurity.redactLogMessageForAppend(
                "ERROR {\"token\":\"shortsecret\"}"
            )
        )
        assertEquals(
            "LOGIN " + "a".repeat(1_018),
            ServerSecurity.redactLogMessageForAppend(
                "LOGIN " + "a".repeat(2_000)
            )
        )
        assertEquals(
            "note: name=\"hello " + "b".repeat(1_006),
            ServerSecurity.redactLogMessageForAppend(
                "note: name=\"hello " + "b".repeat(2_000) + "\" end"
            )
        )
        // Pasangan tertanam berjarak spasi ikut tertangkap
        // ekstensi nilai tahap nama-nilai.
        assertEquals(
            "note: token: \"<redacted>\" end",
            ServerSecurity.redactLogTextForExport(
                "note: token: \"abc123hash\" end"
            )
        )
        assertEquals(
            "note: token = <redacted> end",
            ServerSecurity.redactLogTextForExport(
                "note: token = abc123hash end"
            )
        )
    }

    @Test
    fun redactLogText_pasanganTertanamBerkolonBerkutipDisamarkan() {
        // Issue #2931: pasangan rahasia tertanam di nilai nama
        // luar yang jinak -- berkolon, bernilai berkutip, nama
        // berkutip, :=/=>, bersarang, di segmen path -- tak
        // boleh lolos ke buffer/ekspor. Nilai harapan dibuktikan
        // port Python 1:1 pemindai tertanam + pola nilai baru.
        val cases = mapOf(
            "FS DELETE: token=abc123hash /ppp/x.mp4" to
                "FS DELETE: token=<redacted> /ppp/x.mp4",
            "FS DELETE: token:abc123hash /ppp/x.mp4" to
                "FS DELETE: token:<redacted> /ppp/x.mp4",
            "FS DELETE: token=\"abc123hash\" /ppp/x.mp4" to
                "FS DELETE: token=\"<redacted>\" /ppp/x.mp4",
            "FS DELETE: token='abc123hash' /ppp/x.mp4" to
                "FS DELETE: token='<redacted>' /ppp/x.mp4",
            "note: \"token=abc123hash\" end" to
                "note: \"token=<redacted>\" end",
            "note: token:abc123hash end" to
                "note: token:<redacted> end",
            "note: \"token:abc123hash\" end" to
                "note: \"token:<redacted>\" end",
            "FS DELETE: token:=abc123hash /ppp" to
                "FS DELETE: token:=<redacted> /ppp",
            "note: token=>abc123hash end" to
                "note: token=><redacted> end",
            "note: \"token\"=abc123hash end" to
                "note: \"token\"=<redacted> end",
            "note: 'token':abc123hash end" to
                "note: 'token':<redacted> end",
            "FS DELETE: token=\"abc123hash /ppp" to
                "FS DELETE: token=\"<redacted>",
            "note: a:b:token=abc123hash end" to
                "note: a:b:token=<redacted> end",
            "note: next=token:abc123hash end" to
                "note: next=token:<redacted> end",
            "FS DELETE: /ppp/token:abc123hash.mp4" to
                "FS DELETE: /ppp/token:<redacted>",
            "FS DELETE: /ppp/token=abc123hash.mp4" to
                "FS DELETE: /ppp/token=<redacted>",
            "note: \"access_token: abc123hash\" end" to
                "note: \"access_token: <redacted>\" end",
            "note: token=abc123hash&next=1 end" to
                "note: token=<redacted>&next=1 end",
            "note: token=\"abc123hash\".mp4 end" to
                "note: token=\"<redacted>\".mp4 end",
            // Tahap URI tak menyamarkan ulang penanda hasil
            // tahap nama-nilai sampai menelan ekor jinak;
            // ekor menempel pada penanda tetap tersamar.
            // Sejak #2989 ekor menempel itu tersamar di tahap
            // tertanam sendiri (nilai telanjang tak lagi
            // berhenti di kurung sudut), jadi ekor jinak
            // sesudah spasi tampil -- ekspektasi lama yang
            // menelannya bergantung pada pemindai tahap URI.
            "note: token:=\"abc123hash\" end" to
                "note: token:=\"<redacted>\" end",
            "note: next=token:\"abc123hash\".mp4 end" to
                "note: next=token:\"<redacted>\".mp4 end",
            "note: token:=<redacted>abc123hash end" to
                "note: token:=<redacted> end"
        )
        for ((input, expected) in cases) {
            assertEquals(
                "kasus: $input",
                expected,
                ServerSecurity.redactLogTextForExport(input)
            )
        }
        // Jinak, sudah tersamar, dan penjaga hitung tetap tampil.
        val tampil = listOf(
            "note: token_count:3 end",
            "note: token=<redacted> end",
            "note: token=\"<redacted>\" end",
            "FS DELETE: /ppp/myfile.mp4",
            "note: name=\"hello world\" end",
            "note: file=report:final.mp4 end",
            "LOGIN FAILED: wrong PIN (attempt 2)"
        )
        for (input in tampil) {
            assertEquals(input, ServerSecurity.redactLogTextForExport(input))
        }
    }

    @Test
    fun redactLogText_pasanganTertanamBatasTakLazimDisamarkan() {
        // Issue #2989: pemindai pasangan tertanam #2931 lolos
        // pada batas `)`/`>`/`+` sebelum nama rahasia dan
        // menyisakan ekor sesudah `<` di nilai telanjang.
        // Ekspektasi dibuktikan port-2989-embedded-boundary.py.
        val cases = mapOf(
            "note=x)token=ZZQVAL99 end" to
                "note=x)token=<redacted> end",
            "note=x>token=ZZQVAL99 end" to
                "note=x>token=<redacted> end",
            "note=x+token=ZZQVAL99 end" to
                "note=x+token=<redacted> end",
            "note=x token=abc<ZZQVAL99 end" to
                "note=x token=<redacted> end",
            "note=x)token=ZZQVAL99,next=1" to
                "note=x)token=<redacted>,next=1",
            // Jinak, penjaga hitung, dan penanda lama tetap tampil.
            "note=x)token_count=3 end" to
                "note=x)token_count=3 end",
            "note=x)note=hello end" to
                "note=x)note=hello end",
            "note=x)token=<redacted> end" to
                "note=x)token=<redacted> end"
        )
        for ((input, expected) in cases) {
            assertEquals(
                expected,
                ServerSecurity.redactLogTextForExport(input)
            )
        }
    }

    @Test
    fun redactQuery_pemisahTakLazimDisamarkan() {
        // Issue #2570: pemisah ganda-terenkode dan tak lazim di
        // query bersarang tak lagi meloloskan rahasia pihak ketiga.
        val cases = mapOf(
            "?a=1%26token%253DSECRET123" to "?a=1%26token%253D<redacted>",
            "?a=1,token=SECRET123" to "?a=1,token=<redacted>",
            "?a=1|token=SECRET123" to "?a=1|token=<redacted>",
            "?a=1#token=SECRET123" to "?a=1#token=<redacted>",
            "?token:SECRET123" to "?token:<redacted>",
            "?token%3ASECRET123" to "?token%3A<redacted>",
            "?token%20=%20SECRET123" to "?token%20=%20<redacted>",
            "?token+=SECRET123" to "?token+=<redacted>",
            "?a=1%2526token%253DSECRET123" to "?a=1%2526token%253D<redacted>"
        )
        for ((input, expected) in cases) {
            assertEquals(expected, ServerSecurity.redactQueryForLog(input))
        }
        // Penjaga hitung berlaku juga untuk bentuk kolon.
        assertEquals(
            "?token_count:3",
            ServerSecurity.redactQueryForLog("?token_count:3")
        )
    }

    @Test
    fun redactQuery_namaTerenkodePemisahWhitespaceTerenkodeDisamarkan() {
        // Issue #2610: whitespace terenkode di antara nama
        // terenkode dan pemisah sebelumnya lolos karena kelas
        // nama regex menelan %20 lalu vonis menolak nama
        // ber-spasi tanpa mencoba nama yang lebih pendek.
        val cases = mapOf(
            "?p%69n%20=SECRET123" to "?p%69n%20=<redacted>",
            "?p%69n%20=%20SECRET123" to "?p%69n%20=%20<redacted>",
            "?tok%65n%20:SECRET123" to "?tok%65n%20:<redacted>",
            "?token%20%3DSECRET123" to "?token%20%3D<redacted>",
            "?token%09=SECRET123" to "?token%09=<redacted>",
            "?token%20:%20SECRET123" to "?token%20:%20<redacted>",
            "?a=1&token%09=SECRET123&b=2" to "?a=1&token%09=<redacted>&b=2"
        )
        for ((input, expected) in cases) {
            assertEquals(expected, ServerSecurity.redactQueryForLog(input))
        }
        // Penjaga hitung dan nama jinak tetap tampil.
        assertEquals(
            "?token_count%20=3",
            ServerSecurity.redactQueryForLog("?token_count%20=3")
        )
        assertEquals(
            "?mytoken%20=SECRET123",
            ServerSecurity.redactQueryForLog("?mytoken%20=SECRET123")
        )
        // Issue #2990: nama rahasia >128 karakter berpemisah
        // khusus-supplemental sebelumnya lolos karena pencarian
        // pemisah berhenti di karakter ke-128 dan posisi
        // berikutnya tak pernah jadi awal nama. Ekspektasi
        // dibuktikan port-2990-long-secret-name.py.
        val longToken = "a".repeat(134) + "_token"
        assertEquals(
            "?$longToken%09=<redacted>&b=2",
            ServerSecurity.redactQueryForLog(
                "?$longToken%09=ZZQVAL99&b=2"
            )
        )
        assertEquals(
            "?$longToken%20%3D<redacted>",
            ServerSecurity.redactQueryForLog(
                "?$longToken%20%3DZZQVAL99"
            )
        )
        // Nama hitung dan nama jinak sepanjang itu tetap tampil.
        val longCount = "a".repeat(134) + "_token_count"
        assertEquals(
            "?$longCount%09=3&b=2",
            ServerSecurity.redactQueryForLog("?$longCount%09=3&b=2")
        )
        val longBenign = "a".repeat(140) + "_note"
        assertEquals(
            "?$longBenign%09=hello&b=2",
            ServerSecurity.redactQueryForLog(
                "?$longBenign%09=hello&b=2"
            )
        )
    }

    @Test
    fun redact_namaBerawalanBerakhiranPemisahDisamarkan() {
        // Issue #2611: _token adalah nama CSRF baku Laravel/
        // Rails/Django; bentuk berawalan/berakhiran pemisah
        // sebelumnya tak dikenali pola nama mana pun.
        for (name in listOf(
            "_token", "__token", "_pin", "_csrf", "_session",
            "-token", ".token", "token_", "token-", "session_"
        )) {
            assertEquals(
                "?$name=<redacted>",
                ServerSecurity.redactQueryForLog("?$name=SECRET123")
            )
        }
        assertEquals(
            "/_token=<redacted>",
            ServerSecurity.redactUriForLog("/_token=SECRET123")
        )
        assertEquals(
            "/app;_token=<redacted>/f",
            ServerSecurity.redactUriForLog("/app;_token=SECRET123/f")
        )
        assertEquals(
            "12:00 _token=<redacted>",
            ServerSecurity.redactLogTextForExport("12:00 _token=SECRET123")
        )
        assertEquals(
            "{\"_token\":\"<redacted>\"}",
            ServerSecurity.redactLogTextForExport("{\"_token\":\"SECRET123\"}")
        )
        // Penjaga hitung dan nama jinak berawalan pemisah tampil.
        assertEquals(
            "?_token_count=3",
            ServerSecurity.redactQueryForLog("?_token_count=3")
        )
        assertEquals(
            "?_name=hello",
            ServerSecurity.redactQueryForLog("?_name=hello")
        )
    }

    @Test
    fun redact_namaFormBerkurungDisamarkan() {
        // Issue #2612: parameter bersarang PHP/Rails
        // (user[password], auth[token]) sebelumnya lolos
        // query, path, dan ekspor.
        val cases = mapOf(
            "?user[token]=SECRET123" to "?user[token]=<redacted>",
            "?token[]=SECRET123" to "?token[]=<redacted>",
            "?token[0]=SECRET123" to "?token[0]=<redacted>",
            "?[token]=SECRET123" to "?[token]=<redacted>",
            "?user[password]=SECRET123" to "?user[password]=<redacted>",
            "?auth[token]=SECRET123&x=1" to "?auth[token]=<redacted>&x=1",
            "?user%5Btoken%5D=SECRET123" to "?user%5Btoken%5D=<redacted>"
        )
        for ((input, expected) in cases) {
            assertEquals(expected, ServerSecurity.redactQueryForLog(input))
        }
        assertEquals(
            "/user[token]=<redacted>",
            ServerSecurity.redactUriForLog("/user[token]=SECRET123")
        )
        assertEquals(
            "/token[]=<redacted>",
            ServerSecurity.redactUriForLog("/token[]=SECRET123")
        )
        assertEquals(
            "12:00 user[token]=<redacted>",
            ServerSecurity.redactLogTextForExport("12:00 user[token]=SECRET123")
        )
        // Nama jinak dan penjaga hitung berkurung tetap tampil.
        assertEquals(
            "?user[name]=hello",
            ServerSecurity.redactQueryForLog("?user[name]=hello")
        )
        assertEquals(
            "?items[token_count]=3",
            ServerSecurity.redactQueryForLog("?items[token_count]=3")
        )
    }

    @Test
    fun redactLogText_namaTelanjangNilaiBerkutipDisamarkan() {
        // Issue #2613: campuran nama telanjang + nilai berkutip
        // (dump objek JS/Python) sebelumnya lolos ekspor.
        val cases = mapOf(
            "12:00 token: 'SECRET123'" to "12:00 token: '<redacted>'",
            "12:00 token: \"SECRET123\"" to "12:00 token: \"<redacted>\"",
            "12:00 token='SECRET123'" to "12:00 token='<redacted>'",
            "12:00 password = \"SECRET123\""
                to "12:00 password = \"<redacted>\"",
            "12:00 {token: 'SECRET123'}" to "12:00 {token: '<redacted>'}",
            "headers={token: 'SECRET123', name: 'bob'}"
                to "headers={token: '<redacted>', name: 'bob'}"
        )
        for ((input, expected) in cases) {
            assertEquals(expected, ServerSecurity.redactLogTextForExport(input))
        }
        // Nama hitung dan nama jinak bernilai berkutip tetap tampil.
        assertEquals(
            "token_count: '3'",
            ServerSecurity.redactLogTextForExport("token_count: '3'")
        )
        assertEquals(
            "name: 'hello'",
            ServerSecurity.redactLogTextForExport("name: 'hello'")
        )
    }

    @Test
    fun redactLogText_varianJsonDisamarkan() {
        // Issue #2614: nama JSON ber-spasi/escape-unicode,
        // nilai array/objek bersarang, dan PIN negatif
        // sebelumnya lolos ekspor.
        val cases = mapOf(
            "{\"api key\":\"SECRET123\"}" to "{\"api key\":\"<redacted>\"}",
            "{\"access token\":\"SECRET123\"}"
                to "{\"access token\":\"<redacted>\"}",
            "{\"tok\\u0065n\":\"SECRET123\"}"
                to "{\"tok\\u0065n\":\"<redacted>\"}",
            "{\"token\":[\"SECRET123\"]}" to "{\"token\":<redacted>}",
            "{\"credentials\":{\"value\":\"SECRET123\"}}"
                to "{\"credentials\":<redacted>}",
            "{\"pin\":-987654}" to "{\"pin\":<redacted>}"
        )
        for ((input, expected) in cases) {
            assertEquals(expected, ServerSecurity.redactLogTextForExport(input))
        }
        // Nama jinak ber-spasi dan array jinak tetap tampil.
        assertEquals(
            "{\"hello world\":\"SECRET123\"}",
            ServerSecurity.redactLogTextForExport("{\"hello world\":\"SECRET123\"}")
        )
        assertEquals(
            "{\"items\":[1,2,3]}",
            ServerSecurity.redactLogTextForExport("{\"items\":[1,2,3]}")
        )
    }

    @Test
    fun redact_namaBerSpasiTerenkodeDanEscapeTelanjangDisamarkan() {
        // Issue #3053: nama kredensial ber-spasi yang bepergian
        // terenkode di query (bentuk form `+`, `%20`/`%09`, dan
        // ganda-terenkode) sebelumnya lolos karena gerbang
        // charset menolak hasil decode ber-spasi dan `+` tak
        // pernah menjadi satu nama; escape unicode telanjang di
        // pasangan tertanam ekspor berhenti di backslash.
        // Ekspektasi dibuktikan port-3053-secret-space-name.py.
        val queryCases = mapOf(
            "?access+token=ZZZ123" to "?access+token=<redacted>",
            "?access%20token=ZZZ123" to "?access%20token=<redacted>",
            "?api+key=ZZZ123" to "?api+key=<redacted>",
            "?api%09key=ZZZ123" to "?api%09key=<redacted>",
            "?access%2520token=ZZZ123" to "?access%2520token=<redacted>",
            "?a=1&access+token=ZZZ123&b=2"
                to "?a=1&access+token=<redacted>&b=2"
        )
        for ((input, expected) in queryCases) {
            assertEquals(expected, ServerSecurity.redactQueryForLog(input))
        }
        val exportCases = mapOf(
            "x=tok\\u0065n=ZZZ123" to "x=tok\\u0065n=<redacted>",
            "x=9token=ZZZ123" to "x=9token=<redacted>",
            "x='token\"=ZZZ123" to "x='token\"=<redacted>"
        )
        for ((input, expected) in exportCases) {
            assertEquals(expected, ServerSecurity.redactLogTextForExport(input))
        }
        // Penjaga hitung dan nama jinak ber-`+` tetap tampil.
        assertEquals(
            "?token+count=3",
            ServerSecurity.redactQueryForLog("?token+count=3")
        )
        assertEquals(
            "?access%20count=3",
            ServerSecurity.redactQueryForLog("?access%20count=3")
        )
        assertEquals(
            "?foo+bar=ZZZ123",
            ServerSecurity.redactQueryForLog("?foo+bar=ZZZ123")
        )
        assertEquals(
            "foo=bar",
            ServerSecurity.redactLogTextForExport("foo=bar")
        )
    }

    @Test
    fun redactLogText_headerBentukEnvUnderscoreDisamarkan() {
        // Issue #2615: header bentuk =/underscore/skema
        // dua-token sebelumnya menyisakan ekor rahasia.
        val cases = mapOf(
            "12:00 Authorization=Bearer SECRET123"
                to "12:00 Authorization=<redacted>",
            "12:00 proxy_authorization: Basic SECRET123"
                to "12:00 proxy_authorization: <redacted>",
            "12:00 x-auth: Bearer SECRET123"
                to "12:00 x-auth: <redacted>",
            "12:00 set_cookie: a=b; c=SECRET123"
                to "12:00 set_cookie: <redacted>",
            "x_api_key=SECRET123" to "x_api_key=<redacted>"
        )
        for ((input, expected) in cases) {
            assertEquals(expected, ServerSecurity.redactLogTextForExport(input))
        }
        // Bentuk query proxy_authorization ikut tersamar;
        // header jinak tetap tampil.
        assertEquals(
            "?proxy_authorization=<redacted>",
            ServerSecurity.redactQueryForLog("?proxy_authorization=SECRET123")
        )
        assertEquals(
            "Content-Type: text/html",
            ServerSecurity.redactLogTextForExport("Content-Type: text/html")
        )
    }

    @Test
    fun redactQuery_delimiterBersarangDiNilaiDisamarkan() {
        // Issue #2616: parameter redirect/next yang membawa
        // path matrix-param pihak ketiga di dalam nilainya.
        val cases = mapOf(
            "?next=/cb/token=SECRET123&x=1"
                to "?next=/cb/token=<redacted>&x=1",
            "?next=token=SECRET123" to "?next=token=<redacted>",
            "?a=1%2Ftoken=SECRET123" to "?a=1%2Ftoken=<redacted>",
            "?a=1/token=SECRET123" to "?a=1/token=<redacted>",
            "?a=1\\token=SECRET123" to "?a=1\\token=<redacted>",
            "?a=1%5Ctoken=SECRET123" to "?a=1%5Ctoken=<redacted>"
        )
        for ((input, expected) in cases) {
            assertEquals(expected, ServerSecurity.redactQueryForLog(input))
        }
        // Nama jinak dan penjaga hitung bersarang tetap tampil.
        assertEquals(
            "?next=/cb/name=hello",
            ServerSecurity.redactQueryForLog("?next=/cb/name=hello")
        )
        assertEquals(
            "?next=/cb/token_count=3",
            ServerSecurity.redactQueryForLog("?next=/cb/token_count=3")
        )
        assertEquals(
            "?name=mytoken=x",
            ServerSecurity.redactQueryForLog("?name=mytoken=x")
        )
    }

    @Test
    fun redactQuery_keluargaGandaTerenkodeDisamarkan() {
        // Issue #2617: kolon ganda-terenkode, nama
        // ganda-terenkode, dan delimiter ,|# ganda-terenkode
        // sebelumnya belum sejajar bentuk tunggalnya.
        val cases = mapOf(
            "?a=1%2526token%253ASECRET123"
                to "?a=1%2526token%253A<redacted>",
            "?a=1%2526p%2569n%253DSECRET123"
                to "?a=1%2526p%2569n%253D<redacted>",
            "?access%255Ftoken=SECRET123"
                to "?access%255Ftoken=<redacted>",
            "?a=1%252Ctoken=SECRET123" to "?a=1%252Ctoken=<redacted>",
            "?a=1%257Ctoken=SECRET123" to "?a=1%257Ctoken=<redacted>",
            "?a=1%2523token=SECRET123" to "?a=1%2523token=<redacted>"
        )
        for ((input, expected) in cases) {
            assertEquals(expected, ServerSecurity.redactQueryForLog(input))
        }
        // Penjaga hitung dan nama jinak ganda-terenkode tampil.
        assertEquals(
            "?p%2569n_count=3",
            ServerSecurity.redactQueryForLog("?p%2569n_count=3")
        )
        assertEquals(
            "?n%2561me=hello",
            ServerSecurity.redactQueryForLog("?n%2561me=hello")
        )
    }

    @Test
    fun redact_pemisahEntitasHtmlJsonDisamarkan() {
        // Issue #2618: URL di dalam JSON/HTML yang dikutip
        // pesan error memakai entitas/escape sebagai pemisah.
        assertEquals(
            "12:00 token&#61;<redacted>",
            ServerSecurity.redactLogTextForExport("12:00 token&#61;SECRET123")
        )
        assertEquals(
            "12:00 token&equals;<redacted>",
            ServerSecurity.redactLogTextForExport(
                "12:00 token&equals;SECRET123"
            )
        )
        assertEquals(
            "url https://h/?a=1\\u0026token=<redacted>",
            ServerSecurity.redactLogTextForExport(
                "url https://h/?a=1\\u0026token=SECRET123"
            )
        )
        // Nama jinak dan penjaga hitung berentitas tetap tampil.
        assertEquals(
            "name&#61;hello",
            ServerSecurity.redactLogTextForExport("name&#61;hello")
        )
        assertEquals(
            "token_count&#61;3",
            ServerSecurity.redactLogTextForExport("token_count&#61;3")
        )
    }

    @Test
    fun redact_pemisahPanahDanNamaCsrfDjangoDisamarkan() {
        // Issue #2619: dump hash PHP/Ruby (=>, :=) dan nama
        // CSRF baku Django sebelumnya lolos.
        assertEquals(
            "12:00 token => <redacted>",
            ServerSecurity.redactLogTextForExport("12:00 token => SECRET123")
        )
        assertEquals(
            "12:00 token := <redacted>",
            ServerSecurity.redactLogTextForExport("12:00 token := SECRET123")
        )
        assertEquals(
            "\"token\" => \"<redacted>\"",
            ServerSecurity.redactLogTextForExport(
                "\"token\" => \"SECRET123\""
            )
        )
        assertEquals(
            "?csrfmiddlewaretoken=<redacted>",
            ServerSecurity.redactQueryForLog(
                "?csrfmiddlewaretoken=SECRET123"
            )
        )
        assertEquals(
            "X-CSRFToken: <redacted>",
            ServerSecurity.redactLogTextForExport("X-CSRFToken: SECRET123")
        )
        // Penjaga hitung dan nama jinak berpanah tetap tampil.
        assertEquals(
            "?csrfmiddlewaretoken_count=3",
            ServerSecurity.redactQueryForLog("?csrfmiddlewaretoken_count=3")
        )
        assertEquals(
            "name => hello",
            ServerSecurity.redactLogTextForExport("name => hello")
        )
    }

    @Test
    fun redact_ruteTokenPathTerenkodeDisamarkan() {
        // Issue #2620: URL share yang di-encode sekali di teks
        // bebas sebelumnya lolos ekspor sebagai tautan sah
        // yang tinggal di-decode penerima.
        assertEquals(
            "https://h/share/<redacted>",
            ServerSecurity.redactLogTextForExport(
                "https://h/share%2FSECRET123"
            )
        )
        assertEquals(
            "https://h/%73hare/<redacted>",
            ServerSecurity.redactLogTextForExport(
                "https://h/%73hare/SECRET123"
            )
        )
        assertEquals(
            "12:00 GET /share/<redacted> 200",
            ServerSecurity.redactLogTextForExport(
                "12:00 GET /share%2FSECRET123 200"
            )
        )
        assertEquals(
            "/stream%5Fpart/<redacted>",
            ServerSecurity.redactUriForLog("/stream%5Fpart%2FSECRET123")
        )
        // Rute jinak tetap tampil.
        assertEquals(
            "/shared/SECRET123",
            ServerSecurity.redactUriForLog("/shared/SECRET123")
        )
        assertEquals(
            "/file/abc123",
            ServerSecurity.redactUriForLog("/file/abc123")
        )
    }

    @Test
    fun redactUrl_urlLengkapDisamarkan_hostDanPathJinakTampil() {
        // Issue #1611: token query URL bertanda tangan tak boleh bocor
        // ke log server (bisa diekspor TXT).
        assertEquals(
            "https://release-assets.githubusercontent.com/x/app.apk?token=<redacted>",
            ServerSecurity.redactUrlForLog(
                "https://release-assets.githubusercontent.com/x/app.apk?token=SECRET123"
            )
        )
        assertEquals(
            "https://cdn.example.com/v.mp4?X-Amz-Signature=<redacted>&X-Amz-Expires=3600",
            ServerSecurity.redactUrlForLog(
                "https://cdn.example.com/v.mp4?X-Amz-Signature=ABCDEF&X-Amz-Expires=3600"
            )
        )
        assertEquals(
            "https://cdn.example.com/v.mp4?hd=1",
            ServerSecurity.redactUrlForLog("https://cdn.example.com/v.mp4?hd=1")
        )
        // Userinfo disamarkan, fragmen dibuang, URL polos utuh.
        assertEquals(
            "https://<redacted>@nas.local/f.zip",
            ServerSecurity.redactUrlForLog("https://user:pass123@nas.local/f.zip")
        )
        assertEquals(
            "https://cdn.example.com/v.mp4",
            ServerSecurity.redactUrlForLog("https://cdn.example.com/v.mp4#frag=SECRET")
        )
        assertEquals("", ServerSecurity.redactUrlForLog(""))
    }

    @Test
    fun redactUrl_nilaiTokenModernDiQueryDanPathDisamarkan_jinakTampil() {
        // Issue #2086: nilai berbentuk token modern wajib tersamar
        // walau nama parameternya generik (?id=, ?q=) atau tokennya
        // menumpang di segmen path. Token contoh dirakit runtime
        // (awalan + repeat) supaya sumber tes tak memuat literal
        // token utuh yang memicu security_audit/gitleaks.
        val googleKey = "AIza" + "A".repeat(35)  // audit-ignore: secret_split_literal (token contoh dari satu karakter berulang untuk uji redaksi, bukan secret asli)
        val projKey = "sk-proj-" + "B".repeat(48)  // audit-ignore: secret_split_literal (token contoh dari satu karakter berulang untuk uji redaksi, bukan secret asli)
        val npmToken = "npm_" + "C".repeat(36)  // audit-ignore: secret_split_literal (token contoh dari satu karakter berulang untuk uji redaksi, bukan secret asli)
        assertEquals(
            "https://api.example.com/dl?id=<redacted>",
            ServerSecurity.redactUrlForLog("https://api.example.com/dl?id=$googleKey")
        )
        assertEquals(
            "https://host/files/<redacted>/f.mp4",
            ServerSecurity.redactUrlForLog("https://host/files/$projKey/f.mp4")
        )
        assertEquals(
            "https://cdn.example.com/v.mp4?q=<redacted>&hd=1",
            ServerSecurity.redactUrlForLog("https://cdn.example.com/v.mp4?q=$npmToken&hd=1")
        )
        // Bentuk pendek / awalan mirip bukan token: tetap tampil.
        assertEquals(
            "https://cdn.example.com/v.mp4?q=npm_install",
            ServerSecurity.redactUrlForLog("https://cdn.example.com/v.mp4?q=npm_install")
        )
        assertEquals(
            "https://cdn.example.com/v.mp4?id=glpat-abc",
            ServerSecurity.redactUrlForLog("https://cdn.example.com/v.mp4?id=glpat-abc")
        )
        assertEquals(
            "https://cdn.example.com/v.mp4?v=AIzaSyAB",
            ServerSecurity.redactUrlForLog("https://cdn.example.com/v.mp4?v=AIzaSyAB")
        )
        assertEquals(
            "https://cdn.example.com/sk-live-report.mp4",
            ServerSecurity.redactUrlForLog("https://cdn.example.com/sk-live-report.mp4")
        )
    }

    @Test
    fun redactQuery_nilaiTokenModernDisamarkan_namaSkBukanKataKunci() {
        // Issue #2086: keluarga token lain di parameter generik,
        // plus ?sk=sk-proj-… yang lolos dari kedua sisi (nama `sk`
        // bukan kata kunci, nilai tak dikenal) — kini tertutup lewat
        // pola nilai, BUKAN lewat nama: ?sk= jinak tetap tampil.
        val gitlabToken = "glpat-" + "D".repeat(20)  // audit-ignore: secret_split_literal (token contoh dari satu karakter berulang untuk uji redaksi, bukan secret asli)
        val webhookSecret = "whsec_" + "E".repeat(32)  // audit-ignore: secret_split_literal (token contoh dari satu karakter berulang untuk uji redaksi, bukan secret asli)
        val slackToken = "xoxe-" + "F".repeat(12)  // audit-ignore: secret_split_literal (token contoh dari satu karakter berulang untuk uji redaksi, bukan secret asli)
        val stripeLive = "sk_live_" + "H".repeat(24)  // audit-ignore: secret_split_literal (token contoh dari satu karakter berulang untuk uji redaksi, bukan secret asli)
        val stripeTest = "rk_test_" + "H".repeat(20)  // audit-ignore: secret_split_literal (token contoh dari satu karakter berulang untuk uji redaksi, bukan secret asli)
        val projKey = "sk-proj-" + "B".repeat(48)  // audit-ignore: secret_split_literal (token contoh dari satu karakter berulang untuk uji redaksi, bukan secret asli)
        assertEquals("?v=<redacted>", ServerSecurity.redactQueryForLog("?v=$gitlabToken"))
        assertEquals("?x=<redacted>", ServerSecurity.redactQueryForLog("?x=$webhookSecret"))
        assertEquals("?x=<redacted>&a=1", ServerSecurity.redactQueryForLog("?x=$slackToken&a=1"))
        assertEquals("?k=<redacted>", ServerSecurity.redactQueryForLog("?k=$stripeLive"))
        assertEquals("?k=<redacted>", ServerSecurity.redactQueryForLog("?k=$stripeTest"))
        assertEquals("?sk=<redacted>", ServerSecurity.redactQueryForLog("?sk=$projKey"))
        assertEquals("?sk=de", ServerSecurity.redactQueryForLog("?sk=de"))
        // Awalan menempel pada kata lain bukan token (batas kata).
        assertEquals("?q=xoxe-abc", ServerSecurity.redactQueryForLog("?q=xoxe-abc"))
        assertEquals("?q=whsec_abc", ServerSecurity.redactQueryForLog("?q=whsec_abc"))
    }

    @Test
    fun redactLogTextForExport_nilaiTokenModernTelanjangDisamarkan() {
        // Issue #2086: token telanjang di teks bebas log (pesan
        // error/crash di luar URL) ikut tersamar di corong ekspor;
        // path absolut + IP klien tetap tampil seperti biasa.
        val googleKey = "AIza" + "A".repeat(35)  // audit-ignore: secret_split_literal (token contoh dari satu karakter berulang untuk uji redaksi, bukan secret asli)
        val npmToken = "npm_" + "C".repeat(36)  // audit-ignore: secret_split_literal (token contoh dari satu karakter berulang untuk uji redaksi, bukan secret asli)
        assertEquals(
            "DOWNLOAD FAILED: https://api.example.com/dl?id=<redacted>",
            ServerSecurity.redactLogTextForExport(
                "DOWNLOAD FAILED: https://api.example.com/dl?id=$googleKey"
            )
        )
        assertEquals(
            "ERROR token lepas <redacted> di pesan",
            ServerSecurity.redactLogTextForExport("ERROR token lepas $npmToken di pesan")
        )
        assertEquals(
            "FS move: /storage/emulated/0/Download/a.mp4",
            ServerSecurity.redactLogTextForExport(
                "FS move: /storage/emulated/0/Download/a.mp4"
            )
        )
    }

    @Test
    fun redactUrl_tokenBaru2112DiQueryDanPathDisamarkan_jinakTampil() {
        // Issue #2112: token GitHub, token bot Telegram, dan kunci
        // lawas OpenAI/Anthropic yang lolos dari pola #2086 kini
        // tersamar di query generik maupun segmen path. Token contoh
        // dirakit runtime (awalan + repeat) supaya sumber tes tak
        // memuat literal token utuh yang memicu security_audit.
        val githubClassic = "ghp_" + "A".repeat(36)  // audit-ignore: secret_split_literal (token contoh dari satu karakter berulang untuk uji redaksi, bukan secret asli)
        val githubFine = "github_pat_" + "A".repeat(22) + "_" + "B".repeat(59)  // audit-ignore: secret_split_literal (token contoh dari satu karakter berulang untuk uji redaksi, bukan secret asli)
        val botToken = "123456789:" + "C".repeat(35)
        val openaiLawas = "sk-" + "E".repeat(48)  // audit-ignore: secret_split_literal (token contoh dari satu karakter berulang untuk uji redaksi, bukan secret asli)
        val anthropicLawas = "sk-ant-api03-" + "F".repeat(93)  // audit-ignore: secret_split_literal (token contoh dari satu karakter berulang untuk uji redaksi, bukan secret asli)
        assertEquals(
            "https://cdn.example.com/v.mp4?q=<redacted>",
            ServerSecurity.redactUrlForLog("https://cdn.example.com/v.mp4?q=$githubClassic")
        )
        assertEquals(
            "https://cdn.example.com/v.mp4?q=<redacted>",
            ServerSecurity.redactUrlForLog("https://cdn.example.com/v.mp4?q=$githubFine")
        )
        assertEquals(
            "https://cdn.example.com/v.mp4?q=<redacted>",
            ServerSecurity.redactUrlForLog("https://cdn.example.com/v.mp4?q=$botToken")
        )
        assertEquals(
            "https://host/files/<redacted>/f.mp4",
            ServerSecurity.redactUrlForLog("https://host/files/$openaiLawas/f.mp4")
        )
        assertEquals(
            "https://cdn.example.com/<redacted>",
            ServerSecurity.redactUrlForLog("https://cdn.example.com/$anthropicLawas")
        )
        // Bentuk terenkode-persen di query dan path ikut tersamar.
        val googleTerenkode = "%41%49%7A%61" + "%41".repeat(35)
        val projTerenkode = "sk%2Dproj%2D" + "H".repeat(20)
        assertEquals(
            "https://cdn.example.com/v.mp4?q=<redacted>",
            ServerSecurity.redactUrlForLog("https://cdn.example.com/v.mp4?q=$googleTerenkode")
        )
        assertEquals(
            "https://host/files/<redacted>/f.mp4",
            ServerSecurity.redactUrlForLog("https://host/files/$projTerenkode/f.mp4")
        )
        // Bentuk pendek / id terlalu pendek bukan token: tetap tampil.
        val ghpPendek = "ghp_" + "S".repeat(20)  // audit-ignore: secret_split_literal (token contoh dari satu karakter berulang untuk uji redaksi, bukan secret asli)
        val botIdPendek = "1234:" + "Q".repeat(35)
        val botRahasiaPendek = "123456789:" + "R".repeat(34)
        val skPendek = "sk-" + "U".repeat(47)  // audit-ignore: secret_split_literal (token contoh dari satu karakter berulang untuk uji redaksi, bukan secret asli)
        assertEquals(
            "https://cdn.example.com/v.mp4?q=$ghpPendek",
            ServerSecurity.redactUrlForLog("https://cdn.example.com/v.mp4?q=$ghpPendek")
        )
        assertEquals(
            "https://cdn.example.com/v.mp4?q=$botIdPendek",
            ServerSecurity.redactUrlForLog("https://cdn.example.com/v.mp4?q=$botIdPendek")
        )
        assertEquals(
            "https://cdn.example.com/v.mp4?q=$botRahasiaPendek",
            ServerSecurity.redactUrlForLog("https://cdn.example.com/v.mp4?q=$botRahasiaPendek")
        )
        assertEquals(
            "https://cdn.example.com/v.mp4?q=$skPendek",
            ServerSecurity.redactUrlForLog("https://cdn.example.com/v.mp4?q=$skPendek")
        )
        // `sk-` di tengah kata (`task-…`) bukan kunci: tetap tampil.
        val tugasHash = "task-" + "Y".repeat(48)
        assertEquals(
            "https://cdn.example.com/files/$tugasHash/f.mp4",
            ServerSecurity.redactUrlForLog("https://cdn.example.com/files/$tugasHash/f.mp4")
        )
    }

    @Test
    fun redactQuery_tokenBaru2112Disamarkan_bentukAmanTampil() {
        // Issue #2112: keluarga token baru di parameter generik.
        val githubClassic = "ghp_" + "A".repeat(36)  // audit-ignore: secret_split_literal (token contoh dari satu karakter berulang untuk uji redaksi, bukan secret asli)
        val botToken = "123456789:" + "C".repeat(35)
        val openaiLawas = "sk-" + "E".repeat(48)  // audit-ignore: secret_split_literal (token contoh dari satu karakter berulang untuk uji redaksi, bukan secret asli)
        val anthropicLawas = "sk-ant-api03-" + "F".repeat(93)  // audit-ignore: secret_split_literal (token contoh dari satu karakter berulang untuk uji redaksi, bukan secret asli)
        assertEquals("?q=<redacted>", ServerSecurity.redactQueryForLog("?q=$githubClassic"))
        assertEquals("?x=<redacted>", ServerSecurity.redactQueryForLog("?x=$botToken"))
        assertEquals("?k=<redacted>", ServerSecurity.redactQueryForLog("?k=$openaiLawas"))
        assertEquals("?k=<redacted>", ServerSecurity.redactQueryForLog("?k=$anthropicLawas"))
        // Bentuk aman: jam, id pendek, dan `sk-` pendek tetap tampil.
        assertEquals("?q=123:abc", ServerSecurity.redactQueryForLog("?q=123:abc"))
        assertEquals("?q=12:34", ServerSecurity.redactQueryForLog("?q=12:34"))
        assertEquals("?q=sk-abc", ServerSecurity.redactQueryForLog("?q=sk-abc"))
    }

    @Test
    fun redactLogTextForExport_tokenBaru2112DanTerenkodeDisamarkan() {
        // Issue #2112: token baru + bentuk terenkode-persen di teks
        // bebas log (pesan error/crash di luar URL) ikut tersamar.
        val githubClassic = "ghp_" + "A".repeat(36)  // audit-ignore: secret_split_literal (token contoh dari satu karakter berulang untuk uji redaksi, bukan secret asli)
        val botToken = "123456789:" + "C".repeat(35)
        val googleTerenkode = "%41%49%7A%61" + "%41".repeat(35)
        val projTerenkode = "sk%2Dproj%2D" + "H".repeat(20)
        val ghpTerenkode = "ghp%5F" + "I".repeat(36)
        val botTerenkode = "123456789%3A" + "L".repeat(35)
        val skLawasTerenkode = "sk%2D" + "M".repeat(48)
        val anthropicLawas = "sk-ant-api03-" + "F".repeat(93)  // audit-ignore: secret_split_literal (token contoh dari satu karakter berulang untuk uji redaksi, bukan secret asli)
        assertEquals(
            "ERROR token lepas <redacted> di pesan",
            ServerSecurity.redactLogTextForExport("ERROR token lepas $githubClassic di pesan")
        )
        assertEquals(
            "ERROR token lepas <redacted> di pesan",
            ServerSecurity.redactLogTextForExport("ERROR token lepas $botToken di pesan")
        )
        assertEquals(
            "ERROR token lepas <redacted> di pesan",
            ServerSecurity.redactLogTextForExport("ERROR token lepas $googleTerenkode di pesan")
        )
        assertEquals(
            "ERROR token lepas <redacted> di pesan",
            ServerSecurity.redactLogTextForExport("ERROR token lepas $projTerenkode di pesan")
        )
        assertEquals(
            "ERROR token lepas <redacted> di pesan",
            ServerSecurity.redactLogTextForExport("ERROR token lepas $ghpTerenkode di pesan")
        )
        assertEquals(
            "ERROR token lepas <redacted> di pesan",
            ServerSecurity.redactLogTextForExport("ERROR token lepas $botTerenkode di pesan")
        )
        assertEquals(
            "ERROR token lepas <redacted> di pesan",
            ServerSecurity.redactLogTextForExport("ERROR token lepas $skLawasTerenkode di pesan")
        )
        // Skenario issue: token Anthropic lawas sebagai nama berkas.
        assertEquals(
            "DOWNLOAD FAILED: <redacted>",
            ServerSecurity.redactLogTextForExport("DOWNLOAD FAILED: $anthropicLawas")
        )
        // Bentuk aman tetap tampil.
        assertEquals(
            "ERROR token lepas 123:abc di pesan",
            ServerSecurity.redactLogTextForExport("ERROR token lepas 123:abc di pesan")
        )
        val tugasHash = "task-" + "Y".repeat(48)
        assertEquals(
            "ERROR token lepas $tugasHash di pesan",
            ServerSecurity.redactLogTextForExport("ERROR token lepas $tugasHash di pesan")
        )
    }

    @Test
    fun redactUrl_tokenGithub2132DiQueryPathDanTeksDisamarkan_jinakTampil() {
        // Issue #2132: token OAuth (gho_), user-to-server (ghu_),
        // server-to-server (ghs_), dan refresh (ghr_) GitHub yang
        // lolos dari port #2112 (hanya ghp_ + github_pat_) kini
        // tersamar di ketiga permukaan — query generik, segmen path,
        // dan teks bebas — termasuk bentuk terenkode-persennya.
        // Token contoh dirakit runtime supaya sumber tes tak memuat
        // literal token utuh yang memicu security_audit.
        val oauthToken = "gho_" + "A".repeat(36)  // audit-ignore: secret_split_literal (token contoh dari satu karakter berulang untuk uji redaksi, bukan secret asli)
        val userToken = "ghu_" + "B".repeat(36)  // audit-ignore: secret_split_literal (token contoh dari satu karakter berulang untuk uji redaksi, bukan secret asli)
        val serverToken = "ghs_" + "C".repeat(36)  // audit-ignore: secret_split_literal (token contoh dari satu karakter berulang untuk uji redaksi, bukan secret asli)
        val refreshToken = "ghr_" + "D".repeat(36)  // audit-ignore: secret_split_literal (token contoh dari satu karakter berulang untuk uji redaksi, bukan secret asli)
        assertEquals(
            "https://cdn.example.com/v.mp4?q=<redacted>",
            ServerSecurity.redactUrlForLog("https://cdn.example.com/v.mp4?q=$oauthToken")
        )
        assertEquals(
            "https://cdn.example.com/v.mp4?q=<redacted>",
            ServerSecurity.redactUrlForLog("https://cdn.example.com/v.mp4?q=$userToken")
        )
        assertEquals(
            "https://cdn.example.com/v.mp4?q=<redacted>",
            ServerSecurity.redactUrlForLog("https://cdn.example.com/v.mp4?q=$serverToken")
        )
        assertEquals(
            "https://host/files/<redacted>/f.mp4",
            ServerSecurity.redactUrlForLog("https://host/files/$refreshToken/f.mp4")
        )
        assertEquals(
            "ERROR token lepas <redacted> di pesan",
            ServerSecurity.redactLogTextForExport("ERROR token lepas $oauthToken di pesan")
        )
        // Bentuk terenkode-persen: garis bawah, awalan campur, dan
        // terenkode penuh ikut tersamar.
        val oauthTerenkode = "gho%5F" + "E".repeat(36)
        val userTerenkodeCampur = "gh%6F%5F" + "F".repeat(36)
        val serverTerenkodePenuh = "%67%68%73%5F" + "G".repeat(36)
        val refreshTerenkode = "ghr%5F" + "H".repeat(36)
        assertEquals(
            "https://cdn.example.com/v.mp4?q=<redacted>",
            ServerSecurity.redactUrlForLog("https://cdn.example.com/v.mp4?q=$oauthTerenkode")
        )
        assertEquals(
            "https://cdn.example.com/v.mp4?q=<redacted>",
            ServerSecurity.redactUrlForLog("https://cdn.example.com/v.mp4?q=$userTerenkodeCampur")
        )
        assertEquals(
            "ERROR token lepas <redacted> di pesan",
            ServerSecurity.redactLogTextForExport("ERROR token lepas $serverTerenkodePenuh di pesan")
        )
        assertEquals(
            "?q=<redacted>",
            ServerSecurity.redactQueryForLog("?q=$refreshTerenkode")
        )
        // Bentuk pendek bukan token: tetap tampil.
        val oauthPendek = "gho_" + "S".repeat(20)  // audit-ignore: secret_split_literal (token contoh dari satu karakter berulang untuk uji redaksi, bukan secret asli)
        assertEquals(
            "https://cdn.example.com/v.mp4?q=$oauthPendek",
            ServerSecurity.redactUrlForLog("https://cdn.example.com/v.mp4?q=$oauthPendek")
        )
    }

    @Test
    fun redactUrl_tokenTerenkode2133DiQueryPathDanTeksDisamarkan_jinakTampil() {
        // Issue #2133: bentuk terenkode-persen npm_/glpat-/whsec_/
        // xox[baprse]- dan (sk|rk)_(live|test)_ yang lolos dari pola
        // #2112 kini tersamar di ketiga permukaan — termasuk bentuk
        // setengah-terenkode (n%70m%5F…) dan terenkode penuh.
        val npmTerenkode = "npm%5F" + "C".repeat(20)
        val npmSetengah = "n%70m%5F" + "C".repeat(20)
        val npmPenuh = "%6E%70%6D%5F" + "C".repeat(20)
        val gitlabTerenkode = "glpat%2D" + "D".repeat(20)
        val gitlabKecil = "glpat%2d" + "D".repeat(20)
        val gitlabPenuh = "%67%6C%70%61%74%2D" + "D".repeat(20)
        val webhookTerenkode = "whsec%5F" + "E".repeat(32)
        val slackTerenkode = "xoxe%2D" + "F".repeat(12)
        val slackTerenkodeB = "xoxb%2D" + "F".repeat(12)
        val slackHurufTerenkode = "xox%62%2D" + "F".repeat(12)
        val slackPenuh = "%78%6F%78%65%2D" + "F".repeat(12)
        val stripeLiveTerenkode = "sk%5Flive%5F" + "H".repeat(24)
        val stripeTestTerenkode = "sk%5Ftest%5F" + "H".repeat(24)
        val stripeRkTerenkode = "rk%5Flive%5F" + "H".repeat(24)
        val stripePenuh = "%73%6B%5F%6C%69%76%65%5F" + "H".repeat(24)
        assertEquals(
            "https://cdn.example.com/v.mp4?q=<redacted>",
            ServerSecurity.redactUrlForLog("https://cdn.example.com/v.mp4?q=$npmTerenkode")
        )
        assertEquals(
            "https://cdn.example.com/v.mp4?q=<redacted>",
            ServerSecurity.redactUrlForLog("https://cdn.example.com/v.mp4?q=$npmSetengah")
        )
        assertEquals(
            "ERROR token lepas <redacted> di pesan",
            ServerSecurity.redactLogTextForExport("ERROR token lepas $npmPenuh di pesan")
        )
        assertEquals(
            "https://cdn.example.com/v.mp4?q=<redacted>",
            ServerSecurity.redactUrlForLog("https://cdn.example.com/v.mp4?q=$gitlabTerenkode")
        )
        assertEquals(
            "ERROR token lepas <redacted> di pesan",
            ServerSecurity.redactLogTextForExport("ERROR token lepas $gitlabKecil di pesan")
        )
        assertEquals(
            "https://cdn.example.com/v.mp4?q=<redacted>",
            ServerSecurity.redactUrlForLog("https://cdn.example.com/v.mp4?q=$gitlabPenuh")
        )
        assertEquals(
            "https://cdn.example.com/v.mp4?q=<redacted>",
            ServerSecurity.redactUrlForLog("https://cdn.example.com/v.mp4?q=$webhookTerenkode")
        )
        assertEquals(
            "https://cdn.example.com/v.mp4?q=<redacted>",
            ServerSecurity.redactUrlForLog("https://cdn.example.com/v.mp4?q=$slackTerenkode")
        )
        assertEquals(
            "ERROR token lepas <redacted> di pesan",
            ServerSecurity.redactLogTextForExport("ERROR token lepas $slackTerenkodeB di pesan")
        )
        assertEquals(
            "https://cdn.example.com/v.mp4?q=<redacted>",
            ServerSecurity.redactUrlForLog("https://cdn.example.com/v.mp4?q=$slackHurufTerenkode")
        )
        assertEquals(
            "https://host/files/<redacted>/f.mp4",
            ServerSecurity.redactUrlForLog("https://host/files/$slackPenuh/f.mp4")
        )
        assertEquals(
            "https://cdn.example.com/v.mp4?q=<redacted>",
            ServerSecurity.redactUrlForLog("https://cdn.example.com/v.mp4?q=$stripeLiveTerenkode")
        )
        assertEquals(
            "?q=<redacted>",
            ServerSecurity.redactQueryForLog("?q=$stripeTestTerenkode")
        )
        assertEquals(
            "ERROR token lepas <redacted> di pesan",
            ServerSecurity.redactLogTextForExport("ERROR token lepas $stripeRkTerenkode di pesan")
        )
        assertEquals(
            "https://cdn.example.com/v.mp4?q=<redacted>",
            ServerSecurity.redactUrlForLog("https://cdn.example.com/v.mp4?q=$stripePenuh")
        )
        // Bentuk pendek / ekor pendek bukan token: tetap tampil.
        val npmPendek = "npm%5F" + "C".repeat(10)
        assertEquals(
            "https://cdn.example.com/v.mp4?q=$npmPendek",
            ServerSecurity.redactUrlForLog("https://cdn.example.com/v.mp4?q=$npmPendek")
        )
        assertEquals(
            "https://cdn.example.com/v.mp4?q=glpat%2Dabc",
            ServerSecurity.redactUrlForLog("https://cdn.example.com/v.mp4?q=glpat%2Dabc")
        )
        val slackPendek = "xoxe%2D" + "F".repeat(5)
        assertEquals(
            "https://cdn.example.com/v.mp4?q=$slackPendek",
            ServerSecurity.redactUrlForLog("https://cdn.example.com/v.mp4?q=$slackPendek")
        )
        val stripePendek = "sk%5Flive%5F" + "H".repeat(10)
        assertEquals(
            "https://cdn.example.com/v.mp4?q=$stripePendek",
            ServerSecurity.redactUrlForLog("https://cdn.example.com/v.mp4?q=$stripePendek")
        )
    }

    @Test
    fun redactUrl_tokenTelegram2134TerenkodeSebagianDisamarkan_jinakTampil() {
        // Issue #2134: digit id bot Telegram yang terenkode SEBAGIAN
        // (sebagian literal, sebagian %XX) lolos penuh bila run
        // literal <5 DAN run terenkode <5 sekaligus — cabang lama
        // hanya menutup digit-literal-saja dan digit-terenkode-
        // penuh-saja. Cabang campuran kini menutup run digit yang
        // tiap digitnya boleh literal atau %XX (total 5–16 digit).
        val botCampur = "12%33%34%35%36%3A" + "Z".repeat(35)
        val botCampurTitikDua = "12%33%34%35%36:" + "Z".repeat(35)
        val botAwalanTerenkode = "%31%323456%3A" + "Z".repeat(35)
        val botTigaDigitTampilDulu = "123%34%35%36%37%38%39%3A" + "Z".repeat(35)
        val botEmpatDigitTampilDulu = "1234%35%36%37%38%39%3A" + "Z".repeat(35)
        assertEquals(
            "https://cdn.example.com/v.mp4?q=<redacted>",
            ServerSecurity.redactUrlForLog("https://cdn.example.com/v.mp4?q=$botCampur")
        )
        assertEquals(
            "https://cdn.example.com/v.mp4?q=<redacted>",
            ServerSecurity.redactUrlForLog("https://cdn.example.com/v.mp4?q=$botCampurTitikDua")
        )
        assertEquals(
            "https://cdn.example.com/v.mp4?q=<redacted>",
            ServerSecurity.redactUrlForLog("https://cdn.example.com/v.mp4?q=$botAwalanTerenkode")
        )
        assertEquals(
            "ERROR token lepas <redacted> di pesan",
            ServerSecurity.redactLogTextForExport("ERROR token lepas $botTigaDigitTampilDulu di pesan")
        )
        assertEquals(
            "https://host/files/<redacted>/f.mp4",
            ServerSecurity.redactUrlForLog("https://host/files/$botEmpatDigitTampilDulu/f.mp4")
        )
        // Bentuk aman: id <5 digit, rahasia <35 karakter, dan jam
        // pendek tetap tampil.
        assertEquals(
            "https://cdn.example.com/v.mp4?q=12%33:abc",
            ServerSecurity.redactUrlForLog("https://cdn.example.com/v.mp4?q=12%33:abc")
        )
        assertEquals(
            "https://cdn.example.com/v.mp4?q=1234%35:abc",
            ServerSecurity.redactUrlForLog("https://cdn.example.com/v.mp4?q=1234%35:abc")
        )
        val botIdPendekCampur = "1234%3A" + "Q".repeat(35)
        assertEquals(
            "https://cdn.example.com/v.mp4?q=$botIdPendekCampur",
            ServerSecurity.redactUrlForLog("https://cdn.example.com/v.mp4?q=$botIdPendekCampur")
        )
        val botRahasiaPendekCampur = "12345%3A" + "R".repeat(34)
        assertEquals(
            "https://cdn.example.com/v.mp4?q=$botRahasiaPendekCampur",
            ServerSecurity.redactUrlForLog("https://cdn.example.com/v.mp4?q=$botRahasiaPendekCampur")
        )
    }

    @Test
    fun redactUrl_tokenAws2138DiQueryPathDanTeksDisamarkan_jinakTampil() {
        // Issue #2138: ID kunci akses AWS (`AKIA`/`ASIA` + 16
        // karakter, cermin aturan linter `secret_aws_access_key`)
        // dan kunci Anthropic format lawas (`sk-ant-oat01-` + 93
        // karakter, saudara `sk-ant-api03-` dari #2112) yang lolos
        // dari port #2112 kini tersamar di ketiga permukaan —
        // query generik, segmen path, dan teks bebas — termasuk
        // bentuk terenkode-persennya. Token contoh dirakit runtime
        // supaya sumber tes tak memuat literal token utuh yang
        // memicu security_audit.
        val awsKey = "AKIA" + "A".repeat(16)  // audit-ignore: secret_split_literal (token contoh dari satu karakter berulang untuk uji redaksi, bukan secret asli)
        val awsSessionKey = "ASIA" + "B".repeat(16)  // audit-ignore: secret_split_literal (token contoh dari satu karakter berulang untuk uji redaksi, bukan secret asli)
        val anthropicLawas = "sk-ant-oat01-" + "K".repeat(93)  // audit-ignore: secret_split_literal (token contoh dari satu karakter berulang untuk uji redaksi, bukan secret asli)
        assertEquals(
            "https://cdn.example.com/v.mp4?q=<redacted>",
            ServerSecurity.redactUrlForLog("https://cdn.example.com/v.mp4?q=$awsKey")
        )
        assertEquals(
            "https://cdn.example.com/v.mp4?q=<redacted>",
            ServerSecurity.redactUrlForLog("https://cdn.example.com/v.mp4?q=$awsSessionKey")
        )
        assertEquals(
            "?q=<redacted>",
            ServerSecurity.redactQueryForLog("?q=$anthropicLawas")
        )
        assertEquals(
            "https://host/files/<redacted>/f.mp4",
            ServerSecurity.redactUrlForLog("https://host/files/$awsKey/f.mp4")
        )
        assertEquals(
            "https://host/files/<redacted>/f.mp4",
            ServerSecurity.redactUrlForLog("https://host/files/$anthropicLawas/f.mp4")
        )
        assertEquals(
            "ERROR token lepas <redacted> di pesan",
            ServerSecurity.redactLogTextForExport("ERROR token lepas $awsKey di pesan")
        )
        assertEquals(
            "ERROR token lepas <redacted> di pesan",
            ServerSecurity.redactLogTextForExport("ERROR token lepas $awsSessionKey di pesan")
        )
        assertEquals(
            "ERROR token lepas <redacted> di pesan",
            ServerSecurity.redactLogTextForExport("ERROR token lepas $anthropicLawas di pesan")
        )
        assertEquals(
            "gagal https://cdn.example.com/v.mp4?q=<redacted>",
            ServerSecurity.redactLogTextForExport("gagal https://cdn.example.com/v.mp4?q=$anthropicLawas")
        )
        // Bentuk terenkode-persen: awalan terenkode, ekor
        // terenkode, campur, dan terenkode penuh ikut tersamar.
        val awsTerenkodeAwal = "%41KIA" + "C".repeat(16)
        val awsTerenkodeEkor = "AKIA" + "%41".repeat(16)  // audit-ignore: secret_split_literal (token contoh dari satu karakter berulang untuk uji redaksi, bukan secret asli)
        val awsSessionCampur = "A%53IA" + "G".repeat(16)
        val awsSessionPenuh = "%41%53%49%41" + "F".repeat(16)
        val anthropicSetengah = "sk%2Dant%2Doat01%2D" + "D".repeat(93)
        val anthropicPenuh = "%73%6B%2D%61%6E%74%2D%6F%61%74%30%31%2D" + "E".repeat(93)
        assertEquals(
            "https://cdn.example.com/v.mp4?q=<redacted>",
            ServerSecurity.redactUrlForLog("https://cdn.example.com/v.mp4?q=$awsTerenkodeAwal")
        )
        assertEquals(
            "https://cdn.example.com/v.mp4?q=<redacted>",
            ServerSecurity.redactUrlForLog("https://cdn.example.com/v.mp4?q=$awsTerenkodeEkor")
        )
        assertEquals(
            "?q=<redacted>",
            ServerSecurity.redactQueryForLog("?q=$awsSessionCampur")
        )
        assertEquals(
            "ERROR token lepas <redacted> di pesan",
            ServerSecurity.redactLogTextForExport("ERROR token lepas $awsSessionPenuh di pesan")
        )
        assertEquals(
            "https://cdn.example.com/v.mp4?q=<redacted>",
            ServerSecurity.redactUrlForLog("https://cdn.example.com/v.mp4?q=$anthropicSetengah")
        )
        assertEquals(
            "ERROR token lepas <redacted> di pesan",
            ServerSecurity.redactLogTextForExport("ERROR token lepas $anthropicPenuh di pesan")
        )
        // Bentuk pendek / ekor pendek bukan token: tetap tampil.
        // `AKIA` + 16 huruf kecil juga tampil (ekor kunci AWS
        // hanya huruf kapital + angka, cermin aturan linter).
        val awsPendek = "AKIA" + "S".repeat(15)  // audit-ignore: secret_split_literal (token contoh dari satu karakter berulang untuk uji redaksi, bukan secret asli)
        assertEquals(
            "https://cdn.example.com/v.mp4?q=$awsPendek",
            ServerSecurity.redactUrlForLog("https://cdn.example.com/v.mp4?q=$awsPendek")
        )
        val awsSessionPendek = "ASIA" + "T".repeat(10)  // audit-ignore: secret_split_literal (token contoh dari satu karakter berulang untuk uji redaksi, bukan secret asli)
        assertEquals(
            "https://cdn.example.com/v.mp4?q=$awsSessionPendek",
            ServerSecurity.redactUrlForLog("https://cdn.example.com/v.mp4?q=$awsSessionPendek")
        )
        assertEquals(
            "https://cdn.example.com/v.mp4?q=AKIA",
            ServerSecurity.redactUrlForLog("https://cdn.example.com/v.mp4?q=AKIA")
        )
        val awsHurufKecil = "AKIA" + "a".repeat(16)  // audit-ignore: secret_split_literal (token contoh dari satu karakter berulang untuk uji redaksi, bukan secret asli)
        assertEquals(
            "https://cdn.example.com/v.mp4?q=$awsHurufKecil",
            ServerSecurity.redactUrlForLog("https://cdn.example.com/v.mp4?q=$awsHurufKecil")
        )
        val anthropicPendek = "sk-ant-oat01-" + "I".repeat(92)  // audit-ignore: secret_split_literal (token contoh dari satu karakter berulang untuk uji redaksi, bukan secret asli)
        assertEquals(
            "https://cdn.example.com/v.mp4?q=$anthropicPendek",
            ServerSecurity.redactUrlForLog("https://cdn.example.com/v.mp4?q=$anthropicPendek")
        )
        assertEquals(
            "https://cdn.example.com/v.mp4?q=sk-ant-oat01-abc",
            ServerSecurity.redactUrlForLog("https://cdn.example.com/v.mp4?q=sk-ant-oat01-abc")
        )
        // Kontrol regresi: `sk-ant-api03-` (#2112) tetap tersamar.
        val anthropicApi03 = "sk-ant-api03-" + "J".repeat(93)  // audit-ignore: secret_split_literal (token contoh dari satu karakter berulang untuk uji redaksi, bukan secret asli)
        assertEquals(
            "https://cdn.example.com/v.mp4?q=<redacted>",
            ServerSecurity.redactUrlForLog("https://cdn.example.com/v.mp4?q=$anthropicApi03")
        )
    }

    @Test
    fun redactUrl_tokenBaru2173DiQueryPathDanTeksDisamarkan_jinakTampil() {
        // Issue #2173: 12 keluarga token modern yang dibuktikan
        // lolos oleh port Python 1:1 kini tersamar di ketiga
        // permukaan — query generik, segmen path, dan teks bebas —
        // termasuk bentuk terenkode-persennya. Token contoh dirakit
        // runtime supaya sumber tes tak memuat literal token utuh
        // yang memicu security_audit.
        val digitalOcean = "dop_v1_" + "a".repeat(64)  // audit-ignore: secret_split_literal (token contoh dari satu karakter berulang untuk uji redaksi, bukan secret asli)
        val shopify = "shpat_" + "b".repeat(32)  // audit-ignore: secret_split_literal (token contoh dari satu karakter berulang untuk uji redaksi, bukan secret asli)
        val square = "sq0atp-" + "c".repeat(22)  // audit-ignore: secret_split_literal (token contoh dari satu karakter berulang untuk uji redaksi, bukan secret asli)
        val huggingFace = "hf_" + "d".repeat(34)  // audit-ignore: secret_split_literal (token contoh dari satu karakter berulang untuk uji redaksi, bukan secret asli)
        val groq = "gsk_" + "e".repeat(52)  // audit-ignore: secret_split_literal (token contoh dari satu karakter berulang untuk uji redaksi, bukan secret asli)
        val sendGrid = "SG." + "f".repeat(22) + "." + "g".repeat(43)  // audit-ignore: secret_split_literal (token contoh dari satu karakter berulang untuk uji redaksi, bukan secret asli)
        val xai = "xai-" + "h".repeat(48)  // audit-ignore: secret_split_literal (token contoh dari satu karakter berulang untuk uji redaksi, bukan secret asli)
        val perplexity = "pplx-" + "i".repeat(48)  // audit-ignore: secret_split_literal (token contoh dari satu karakter berulang untuk uji redaksi, bukan secret asli)
        val googleOauth = "ya29." + "j".repeat(40)  // audit-ignore: secret_split_literal (token contoh dari satu karakter berulang untuk uji redaksi, bukan secret asli)
        val googleSecret = "GOCSPX-" + "k".repeat(28)  // audit-ignore: secret_split_literal (token contoh dari satu karakter berulang untuk uji redaksi, bukan secret asli)
        val googleRefresh = "1//" + "l".repeat(40)  // audit-ignore: secret_split_literal (token contoh dari satu karakter berulang untuk uji redaksi, bukan secret asli)
        val jwt = "eyJ" + "m".repeat(20) + "." + "n".repeat(20) + "." + "o".repeat(20)  // audit-ignore: secret_split_literal (token contoh dari satu karakter berulang untuk uji redaksi, bukan secret asli)
        val tokens = listOf(
            digitalOcean, shopify, square, huggingFace, groq, sendGrid,
            xai, perplexity, googleOauth, googleSecret, googleRefresh, jwt
        )
        assertEquals(12, tokens.size)
        for (token in tokens) {
            assertEquals(
                "?q=<redacted>",
                ServerSecurity.redactQueryForLog("?q=$token")
            )
            assertEquals(
                "https://host/files/<redacted>/f.mp4",
                ServerSecurity.redactUrlForLog("https://host/files/$token/f.mp4")
            )
            assertEquals(
                "ERROR token lepas <redacted> di pesan",
                ServerSecurity.redactLogTextForExport("ERROR token lepas $token di pesan")
            )
        }
        // Bentuk terenkode-persen: awalan terenkode penuh (shpat_,
        // SG., ya29., 1//) dan campuran (dop_v1_, JWT) ikut tersamar.
        val shopifyTerenkode = "shpat%5F" + "%62".repeat(32)  // audit-ignore: secret_split_literal (token contoh terenkode untuk uji redaksi, bukan secret asli)
        val sendGridTerenkode = "SG%2E" + "%66".repeat(22) + "%2E" + "%67".repeat(43)  // audit-ignore: secret_split_literal (token contoh terenkode untuk uji redaksi, bukan secret asli)
        val oauthTerenkode = "ya29%2E" + "%6A".repeat(40)  // audit-ignore: secret_split_literal (token contoh terenkode untuk uji redaksi, bukan secret asli)
        val refreshTerenkode = "1%2F%2F" + "%6C".repeat(40)  // audit-ignore: secret_split_literal (token contoh terenkode untuk uji redaksi, bukan secret asli)
        val dopCampur = "dop%5Fv1%5F" + "a".repeat(32) + "%61".repeat(32)  // audit-ignore: secret_split_literal (token contoh dari satu karakter berulang untuk uji redaksi, bukan secret asli)
        val jwtCampur = "%65%79%4A" + "m".repeat(10) + "%2E" + "n".repeat(10) + "%2E" + "o".repeat(10)  // audit-ignore: secret_split_literal (token contoh dari satu karakter berulang untuk uji redaksi, bukan secret asli)
        for (token in listOf(
            shopifyTerenkode, sendGridTerenkode, oauthTerenkode,
            refreshTerenkode, dopCampur, jwtCampur
        )) {
            assertEquals(
                "?q=<redacted>",
                ServerSecurity.redactQueryForLog("?q=$token")
            )
        }
        // Bentuk pendek / teks biasa bukan token: tetap tampil.
        assertEquals(
            "https://cdn.example.com/v.mp4?q=dop_v1_abc",
            ServerSecurity.redactUrlForLog("https://cdn.example.com/v.mp4?q=dop_v1_abc")
        )
        assertEquals(
            "https://cdn.example.com/v.mp4?q=hf_abc",
            ServerSecurity.redactUrlForLog("https://cdn.example.com/v.mp4?q=hf_abc")
        )
        assertEquals(
            "https://cdn.example.com/v.mp4?q=ya29.abc",
            ServerSecurity.redactUrlForLog("https://cdn.example.com/v.mp4?q=ya29.abc")
        )
        assertEquals(
            "https://cdn.example.com/v.mp4?q=eyJabc.def",
            ServerSecurity.redactUrlForLog("https://cdn.example.com/v.mp4?q=eyJabc.def")
        )
        assertEquals(
            "ERROR unduhan selesai",
            ServerSecurity.redactLogTextForExport("ERROR unduhan selesai")
        )
        // Kontrol regresi: keluarga lama tetap tersamar.
        val githubClassic = "ghp_" + "A".repeat(36)  // audit-ignore: secret_split_literal (token contoh dari satu karakter berulang untuk uji redaksi, bukan secret asli)
        assertEquals(
            "?q=<redacted>",
            ServerSecurity.redactQueryForLog("?q=$githubClassic")
        )
    }

    @Test
    fun redactUrl_tokenBaru2205DiQueryPathDanTeksDisamarkan_jinakTampil() {
        // Issue #2205: 29 keluarga token modern yang dibuktikan
        // lolos oleh port Python 1:1 kini tersamar di ketiga
        // permukaan — query generik, segmen path, dan teks bebas —
        // termasuk bentuk terenkode-persennya (penuh + campuran).
        // Token contoh dirakit runtime supaya sumber tes tak memuat
        // literal token utuh yang memicu security_audit.
        val svcAcct = "sk-svcacct-" + "A".repeat(48)  // audit-ignore: secret_split_literal (token contoh dari satu karakter berulang untuk uji redaksi, bukan secret asli)
        val admin = "sk-admin-" + "A".repeat(48)  // audit-ignore: secret_split_literal (token contoh dari satu karakter berulang untuk uji redaksi, bukan secret asli)
        val openRouter = "sk-or-v1-" + "a".repeat(64)  // audit-ignore: secret_split_literal (token contoh dari satu karakter berulang untuk uji redaksi, bukan secret asli)
        val anthropicAdmin = "sk-ant-admin01-" + "B".repeat(93)  // audit-ignore: secret_split_literal (token contoh dari satu karakter berulang untuk uji redaksi, bukan secret asli)
        val replicate = "r8_" + "C".repeat(37)  // audit-ignore: secret_split_literal (token contoh dari satu karakter berulang untuk uji redaksi, bukan secret asli)
        val pypi = "pypi-" + "D".repeat(85)  // audit-ignore: secret_split_literal (token contoh dari satu karakter berulang untuk uji redaksi, bukan secret asli)
        val docker = "dckr_pat_" + "E".repeat(27)  // audit-ignore: secret_split_literal (token contoh dari satu karakter berulang untuk uji redaksi, bukan secret asli)
        val gitlabDeploy = "gldt-" + "F".repeat(20)  // audit-ignore: secret_split_literal (token contoh dari satu karakter berulang untuk uji redaksi, bukan secret asli)
        val gitlabRunner = "glrt-" + "F".repeat(20)  // audit-ignore: secret_split_literal (token contoh dari satu karakter berulang untuk uji redaksi, bukan secret asli)
        val gitlabCi = "glcbt-" + "F".repeat(20)  // audit-ignore: secret_split_literal (token contoh dari satu karakter berulang untuk uji redaksi, bukan secret asli)
        val gitlabPersonal = "glptt-" + "F".repeat(20)  // audit-ignore: secret_split_literal (token contoh dari satu karakter berulang untuk uji redaksi, bukan secret asli)
        val gitlabOauth = "gloas-" + "F".repeat(20)  // audit-ignore: secret_split_literal (token contoh dari satu karakter berulang untuk uji redaksi, bukan secret asli)
        val slackApp = "xapp-" + "G".repeat(48)  // audit-ignore: secret_split_literal (token contoh dari satu karakter berulang untuk uji redaksi, bukan secret asli)
        val slackOauth = "xoxo-" + "H".repeat(20)  // audit-ignore: secret_split_literal (token contoh dari satu karakter berulang untuk uji redaksi, bukan secret asli)
        val supabase = "sbp_" + "I".repeat(40)  // audit-ignore: secret_split_literal (token contoh dari satu karakter berulang untuk uji redaksi, bukan secret asli)
        val linear = "lin_api_" + "J".repeat(40)  // audit-ignore: secret_split_literal (token contoh dari satu karakter berulang untuk uji redaksi, bukan secret asli)
        val shopifyPrivate = "shppa_" + "K".repeat(32)  // audit-ignore: secret_split_literal (token contoh dari satu karakter berulang untuk uji redaksi, bukan secret asli)
        val shopifyCustom = "shpca_" + "K".repeat(32)  // audit-ignore: secret_split_literal (token contoh dari satu karakter berulang untuk uji redaksi, bukan secret asli)
        val shopifyShared = "shpss_" + "K".repeat(32)  // audit-ignore: secret_split_literal (token contoh dari satu karakter berulang untuk uji redaksi, bukan secret asli)
        val notion = "ntn_" + "L".repeat(43)  // audit-ignore: secret_split_literal (token contoh dari satu karakter berulang untuk uji redaksi, bukan secret asli)
        val awsAbia = "ABIA" + "M".repeat(16)  // audit-ignore: secret_split_literal (token contoh dari satu karakter berulang untuk uji redaksi, bukan secret asli)
        val awsAcca = "ACCA" + "N".repeat(16)  // audit-ignore: secret_split_literal (token contoh dari satu karakter berulang untuk uji redaksi, bukan secret asli)
        val databricks = "dapi" + "a".repeat(32)  // audit-ignore: secret_split_literal (token contoh dari satu karakter berulang untuk uji redaksi, bukan secret asli)
        val atlassian = "ATATT3" + "O".repeat(40)  // audit-ignore: secret_split_literal (token contoh dari satu karakter berulang untuk uji redaksi, bukan secret asli)
        val grafanaSa = "glsa_" + "P".repeat(32)  // audit-ignore: secret_split_literal (token contoh dari satu karakter berulang untuk uji redaksi, bukan secret asli)
        val grafanaCloud = "glc_" + "Q".repeat(32)  // audit-ignore: secret_split_literal (token contoh dari satu karakter berulang untuk uji redaksi, bukan secret asli)
        val tavily = "tvly-" + "R".repeat(48)  // audit-ignore: secret_split_literal (token contoh dari satu karakter berulang untuk uji redaksi, bukan secret asli)
        val fireworks = "fw_" + "S".repeat(36)  // audit-ignore: secret_split_literal (token contoh dari satu karakter berulang untuk uji redaksi, bukan secret asli)
        val doppler = "dp.pt." + "T".repeat(43)  // audit-ignore: secret_split_literal (token contoh dari satu karakter berulang untuk uji redaksi, bukan secret asli)
        val tokens = listOf(
            svcAcct, admin, openRouter, anthropicAdmin, replicate, pypi,
            docker, gitlabDeploy, gitlabRunner, gitlabCi, gitlabPersonal,
            gitlabOauth, slackApp, slackOauth, supabase, linear,
            shopifyPrivate, shopifyCustom, shopifyShared, notion,
            awsAbia, awsAcca, databricks, atlassian, grafanaSa,
            grafanaCloud, tavily, fireworks, doppler
        )
        assertEquals(29, tokens.size)
        for (token in tokens) {
            assertEquals(
                "?q=<redacted>",
                ServerSecurity.redactQueryForLog("?q=$token")
            )
            assertEquals(
                "https://host/files/<redacted>/f.mp4",
                ServerSecurity.redactUrlForLog("https://host/files/$token/f.mp4")
            )
            assertEquals(
                "ERROR token lepas <redacted> di pesan",
                ServerSecurity.redactLogTextForExport("ERROR token lepas $token di pesan")
            )
        }
        // Bentuk terenkode-persen: awalan terenkode penuh (ACCA,
        // r8_, pypi-) dan campuran (sk-or-v1-, dckr_pat_, glsa_)
        // ikut tersamar — cabang `\b` baru ditulis 2-backslash
        // supaya benar-benar word-boundary di Kotlin (beda dengan
        // 12 cabang warisan #2173 yang 1-backslash; lihat KDoc).
        val accaTerenkode = "%41%43%43%41" + "%4E".repeat(16)  // audit-ignore: secret_split_literal (token contoh terenkode untuk uji redaksi, bukan secret asli)
        val replicateTerenkode = "%72%38%5F" + "%43".repeat(37)  // audit-ignore: secret_split_literal (token contoh terenkode untuk uji redaksi, bukan secret asli)
        val pypiTerenkode = "%70%79%70%69%2D" + "%44".repeat(85)  // audit-ignore: secret_split_literal (token contoh terenkode untuk uji redaksi, bukan secret asli)
        val openRouterCampur = "sk-or-" + "%76%31%2D" + "%61".repeat(64)  // audit-ignore: secret_split_literal (token contoh dari satu karakter berulang untuk uji redaksi, bukan secret asli)
        val dockerCampur = "dckr_p" + "%61%74%5F" + "%45".repeat(27)  // audit-ignore: secret_split_literal (token contoh dari satu karakter berulang untuk uji redaksi, bukan secret asli)
        val grafanaCampur = "glsa_" + "%50".repeat(32)  // audit-ignore: secret_split_literal (token contoh dari satu karakter berulang untuk uji redaksi, bukan secret asli)
        val accaCampur = "ACCA" + "%4E".repeat(16)  // audit-ignore: secret_split_literal (token contoh dari satu karakter berulang untuk uji redaksi, bukan secret asli)
        for (token in listOf(
            accaTerenkode, replicateTerenkode, pypiTerenkode,
            openRouterCampur, dockerCampur, grafanaCampur, accaCampur
        )) {
            assertEquals(
                "?q=<redacted>",
                ServerSecurity.redactQueryForLog("?q=$token")
            )
        }
        // Bentuk pendek / teks biasa bukan token: tetap tampil.
        assertEquals(
            "https://cdn.example.com/v.mp4?q=sk-svcacct-abc",
            ServerSecurity.redactUrlForLog("https://cdn.example.com/v.mp4?q=sk-svcacct-abc")
        )
        assertEquals(
            "https://cdn.example.com/v.mp4?q=r8_abc",
            ServerSecurity.redactUrlForLog("https://cdn.example.com/v.mp4?q=r8_abc")
        )
        assertEquals(
            "https://cdn.example.com/v.mp4?q=ABIA123",
            ServerSecurity.redactUrlForLog("https://cdn.example.com/v.mp4?q=ABIA123")
        )
        assertEquals(
            "ERROR unduhan selesai",
            ServerSecurity.redactLogTextForExport("ERROR unduhan selesai")
        )
        // Kontrol regresi: keluarga lama tetap tersamar.
        val openaiProj = "sk-proj-" + "A".repeat(20)  // audit-ignore: secret_split_literal (token contoh dari satu karakter berulang untuk uji redaksi, bukan secret asli)
        assertEquals(
            "?q=<redacted>",
            ServerSecurity.redactQueryForLog("?q=$openaiProj")
        )
        val awsAkia = "AKIA" + "M".repeat(16)  // audit-ignore: secret_split_literal (token contoh dari satu karakter berulang untuk uji redaksi, bukan secret asli)
        assertEquals(
            "?q=<redacted>",
            ServerSecurity.redactQueryForLog("?q=$awsAkia")
        )
    }

    @Test
    fun redactUrl_tokenBaru2230DiQueryPathDanTeksDisamarkan_jinakTampil() {
        // Issue #2230: 18 keluarga token modern yang dibuktikan
        // lolos oleh port Python 1:1 kini tersamar di ketiga
        // permukaan — query generik, segmen path, dan teks bebas —
        // termasuk bentuk terenkode-persennya (penuh + campuran).
        // Token contoh dirakit runtime supaya sumber tes tak memuat
        // literal token utuh yang memicu security_audit.
        val awsAida = "AIDA" + "A".repeat(16)  // audit-ignore: secret_split_literal (token contoh dari satu karakter berulang untuk uji redaksi, bukan secret asli)
        val awsAroa = "AROA" + "B".repeat(16)  // audit-ignore: secret_split_literal (token contoh dari satu karakter berulang untuk uji redaksi, bukan secret asli)
        val awsAgpa = "AGPA" + "C".repeat(16)  // audit-ignore: secret_split_literal (token contoh dari satu karakter berulang untuk uji redaksi, bukan secret asli)
        val awsAipa = "AIPA" + "D".repeat(16)  // audit-ignore: secret_split_literal (token contoh dari satu karakter berulang untuk uji redaksi, bukan secret asli)
        val awsAnpa = "ANPA" + "E".repeat(16)  // audit-ignore: secret_split_literal (token contoh dari satu karakter berulang untuk uji redaksi, bukan secret asli)
        val awsAnva = "ANVA" + "F".repeat(16)  // audit-ignore: secret_split_literal (token contoh dari satu karakter berulang untuk uji redaksi, bukan secret asli)
        val awsApka = "APKA" + "G".repeat(16)  // audit-ignore: secret_split_literal (token contoh dari satu karakter berulang untuk uji redaksi, bukan secret asli)
        val twilioSk = "SK" + "a1".repeat(16)  // audit-ignore: secret_split_literal (token contoh dari satu karakter berulang untuk uji redaksi, bukan secret asli)
        val twilioAc = "AC" + "b2".repeat(16)  // audit-ignore: secret_split_literal (token contoh dari satu karakter berulang untuk uji redaksi, bukan secret asli)
        val brevo = "xkeysib-" + "a".repeat(64)  // audit-ignore: secret_split_literal (token contoh dari satu karakter berulang untuk uji redaksi, bukan secret asli)
        val postman = "PMAK-" + "H".repeat(24)  // audit-ignore: secret_split_literal (token contoh dari satu karakter berulang untuk uji redaksi, bukan secret asli)
        val planetScale = "pscale_tkn_" + "I".repeat(32)  // audit-ignore: secret_split_literal (token contoh dari satu karakter berulang untuk uji redaksi, bukan secret asli)
        val flyio = "fo1_" + "J".repeat(32)  // audit-ignore: secret_split_literal (token contoh dari satu karakter berulang untuk uji redaksi, bukan secret asli)
        val tailscaleApi = "tskey-api-" + "K".repeat(40)  // audit-ignore: secret_split_literal (token contoh dari satu karakter berulang untuk uji redaksi, bukan secret asli)
        val tailscaleAuth = "tskey-auth-" + "L".repeat(40)  // audit-ignore: secret_split_literal (token contoh dari satu karakter berulang untuk uji redaksi, bukan secret asli)
        val notionLama = "secret_" + "M".repeat(43)  // audit-ignore: secret_split_literal (token contoh dari satu karakter berulang untuk uji redaksi, bukan secret asli)
        val airtable = "pat" + "N".repeat(14) + "." + "a".repeat(64)  // audit-ignore: secret_split_literal (token contoh dari satu karakter berulang untuk uji redaksi, bukan secret asli)
        val mailgun = "key-" + "b".repeat(32)  // audit-ignore: secret_split_literal (token contoh dari satu karakter berulang untuk uji redaksi, bukan secret asli)
        val tokens = listOf(
            awsAida, awsAroa, awsAgpa, awsAipa, awsAnpa, awsAnva, awsApka,
            twilioSk, twilioAc, brevo, postman, planetScale, flyio,
            tailscaleApi, tailscaleAuth, notionLama, airtable, mailgun
        )
        assertEquals(18, tokens.size)
        for (token in tokens) {
            assertEquals(
                "?q=<redacted>",
                ServerSecurity.redactQueryForLog("?q=$token")
            )
            assertEquals(
                "https://host/files/<redacted>/f.mp4",
                ServerSecurity.redactUrlForLog("https://host/files/$token/f.mp4")
            )
            assertEquals(
                "ERROR token lepas <redacted> di pesan",
                ServerSecurity.redactLogTextForExport("ERROR token lepas $token di pesan")
            )
        }
        // Bentuk terenkode-persen: awalan terenkode penuh (AIDA,
        // pscale_tkn_) dan campuran (xkeysib-, PMAK-, tskey-,
        // SK, fo1_, secret_, key-, pat) ikut tersamar.
        val brevoTerenkode = "xkeysib%2D" + "%61".repeat(64)  // audit-ignore: secret_split_literal (token contoh terenkode untuk uji redaksi, bukan secret asli)
        val postmanTerenkode = "PMAK%2D" + "%41".repeat(24)  // audit-ignore: secret_split_literal (token contoh terenkode untuk uji redaksi, bukan secret asli)
        val tailscaleTerenkode = "tskey%2Dapi%2D" + "%42".repeat(40)  // audit-ignore: secret_split_literal (token contoh terenkode untuk uji redaksi, bukan secret asli)
        val twilioSkTerenkode = "SK%61" + "%62".repeat(31)  // audit-ignore: secret_split_literal (token contoh terenkode untuk uji redaksi, bukan secret asli)
        val awsAidaTerenkode = "%41IDA" + "%43".repeat(16)  // audit-ignore: secret_split_literal (token contoh terenkode untuk uji redaksi, bukan secret asli)
        val planetScaleTerenkode = "pscale%5Ftkn%5F" + "%44".repeat(32)  // audit-ignore: secret_split_literal (token contoh terenkode untuk uji redaksi, bukan secret asli)
        val flyioTerenkode = "fo1%5F" + "%45".repeat(32)  // audit-ignore: secret_split_literal (token contoh terenkode untuk uji redaksi, bukan secret asli)
        val notionTerenkode = "secret%5F" + "%46".repeat(43)  // audit-ignore: secret_split_literal (token contoh terenkode untuk uji redaksi, bukan secret asli)
        val mailgunTerenkode = "key%2D" + "%61".repeat(32)  // audit-ignore: secret_split_literal (token contoh terenkode untuk uji redaksi, bukan secret asli)
        val airtableTerenkode = "pat" + "%47".repeat(14) + "%2E" + "%61".repeat(64)  // audit-ignore: secret_split_literal (token contoh terenkode untuk uji redaksi, bukan secret asli)
        for (token in listOf(
            brevoTerenkode, postmanTerenkode, tailscaleTerenkode,
            twilioSkTerenkode, awsAidaTerenkode, planetScaleTerenkode,
            flyioTerenkode, notionTerenkode, mailgunTerenkode, airtableTerenkode
        )) {
            assertEquals(
                "?q=<redacted>",
                ServerSecurity.redactQueryForLog("?q=$token")
            )
        }
        // Bentuk pendek / teks biasa bukan token: tetap tampil.
        assertEquals(
            "https://cdn.example.com/v.mp4?q=xkeysib-abc",
            ServerSecurity.redactUrlForLog("https://cdn.example.com/v.mp4?q=xkeysib-abc")
        )
        assertEquals(
            "https://cdn.example.com/v.mp4?q=PMAK-abc",
            ServerSecurity.redactUrlForLog("https://cdn.example.com/v.mp4?q=PMAK-abc")
        )
        assertEquals(
            "https://cdn.example.com/v.mp4?q=tskey-api-abc",
            ServerSecurity.redactUrlForLog("https://cdn.example.com/v.mp4?q=tskey-api-abc")
        )
        assertEquals(
            "https://cdn.example.com/v.mp4?q=secret_abc",
            ServerSecurity.redactUrlForLog("https://cdn.example.com/v.mp4?q=secret_abc")
        )
        assertEquals(
            "https://cdn.example.com/v.mp4?q=AIDA123",
            ServerSecurity.redactUrlForLog("https://cdn.example.com/v.mp4?q=AIDA123")
        )
        // Kontrol regresi: keluarga lama tetap tersamar.
        val awsAkia = "AKIA" + "M".repeat(16)  // audit-ignore: secret_split_literal (token contoh dari satu karakter berulang untuk uji redaksi, bukan secret asli)
        assertEquals(
            "?q=<redacted>",
            ServerSecurity.redactQueryForLog("?q=$awsAkia")
        )
    }

    @Test
    fun redactUrl_tokenBaru2252DiQueryPathDanTeksDisamarkan_jinakTampil() {
        // Issue #2252 (residu #2211): 6 keluarga token modern yang
        // dibuktikan lolos oleh port Python 1:1 kini tersamar di ketiga
        // permukaan — query generik, segmen path, dan teks bebas —
        // termasuk bentuk terenkode-persennya (penuh + realistis).
        // Token contoh dirakit runtime supaya sumber tes tak memuat
        // literal token utuh yang memicu security_audit.
        val deepSeek = "sk-" + "a1".repeat(16)  // audit-ignore: secret_split_literal (token contoh dari satu karakter berulang untuk uji redaksi, bukan secret asli)
        val square40 = "sq0csp-" + "A".repeat(40)  // audit-ignore: secret_split_literal (token contoh dari satu karakter berulang untuk uji redaksi, bukan secret asli)
        val square43 = "sq0csp-" + "A".repeat(43)  // audit-ignore: secret_split_literal (token contoh dari satu karakter berulang untuk uji redaksi, bukan secret asli)
        val doo = "doo_v1_" + "ab".repeat(32)  // audit-ignore: secret_split_literal (token contoh dari satu karakter berulang untuk uji redaksi, bukan secret asli)
        val dor = "dor_v1_" + "cd".repeat(32)  // audit-ignore: secret_split_literal (token contoh dari satu karakter berulang untuk uji redaksi, bukan secret asli)
        val discord = "M" + "x".repeat(23) + "." + "y".repeat(6) + "." + "z".repeat(27)  // audit-ignore: secret_split_literal (token contoh dari satu karakter berulang untuk uji redaksi, bukan secret asli)
        val slack = "https://hooks.slack.com/services/T" + "A".repeat(8) + "/B" + "B".repeat(8) + "/" + "C".repeat(24)  // audit-ignore: secret_split_literal (token contoh dari satu karakter berulang untuk uji redaksi, bukan secret asli)
        val tokens = listOf(deepSeek, square40, square43, doo, dor, discord, slack)
        assertEquals(7, tokens.size)
        for (token in tokens) {
            assertEquals(
                "?q=<redacted>",
                ServerSecurity.redactQueryForLog("?q=$token")
            )
            assertEquals(
                "https://host/files/<redacted>/f.mp4",
                ServerSecurity.redactUrlForLog("https://host/files/$token/f.mp4")
            )
            assertEquals(
                "ERROR token lepas <redacted> di pesan",
                ServerSecurity.redactLogTextForExport("ERROR token lepas $token di pesan")
            )
        }
        // Bentuk terenkode-persen: awalan terenkode penuh (DeepSeek,
        // Square, DigitalOcean, Discord) dan realistis (Slack, hanya
        // `:`/`/` yang dikodekan seperti `?url=` biasa) ikut tersamar.
        val deepSeekTerenkode = "sk%2D" + "%61".repeat(32)  // audit-ignore: secret_split_literal (token contoh terenkode untuk uji redaksi, bukan secret asli)
        val squareTerenkode = "sq0csp%2D" + "%41".repeat(40)  // audit-ignore: secret_split_literal (token contoh terenkode untuk uji redaksi, bukan secret asli)
        val dooTerenkode = "doo%5Fv1%5F" + "%61".repeat(64)  // audit-ignore: secret_split_literal (token contoh terenkode untuk uji redaksi, bukan secret asli)
        val dorTerenkode = "dor%5Fv1%5F" + "%63".repeat(64)  // audit-ignore: secret_split_literal (token contoh terenkode untuk uji redaksi, bukan secret asli)
        val discordTerenkode = "%4D" + "%78".repeat(23) + "%2E" + "%79".repeat(6) + "%2E" + "%7A".repeat(27)  // audit-ignore: secret_split_literal (token contoh terenkode untuk uji redaksi, bukan secret asli)
        val slackTerenkode = "https%3A%2F%2Fhooks.slack.com%2Fservices%2FT" + "A".repeat(8) + "%2FB" + "B".repeat(8) + "%2F" + "C".repeat(24)  // audit-ignore: secret_split_literal (token contoh terenkode untuk uji redaksi, bukan secret asli)
        for (token in listOf(
            deepSeekTerenkode, squareTerenkode, dooTerenkode,
            dorTerenkode, discordTerenkode, slackTerenkode
        )) {
            assertEquals(
                "?q=<redacted>",
                ServerSecurity.redactQueryForLog("?q=$token")
            )
        }
        // Bentuk pendek / segmen salah bukan token: tetap tampil.
        val deepSeekPendek = "sk-" + "a1".repeat(15) + "a"  // audit-ignore: secret_split_literal (token contoh pendek untuk uji redaksi, bukan secret asli)
        val squarePendek = "sq0csp-" + "A".repeat(39)  // audit-ignore: secret_split_literal (token contoh pendek untuk uji redaksi, bukan secret asli)
        val dooPendek = "doo_v1_" + "ab".repeat(31) + "a"  // audit-ignore: secret_split_literal (token contoh pendek untuk uji redaksi, bukan secret asli)
        val discordSalah = "X" + "x".repeat(23) + "." + "y".repeat(6) + "." + "z".repeat(27)  // audit-ignore: secret_split_literal (token contoh pendek untuk uji redaksi, bukan secret asli)
        val slackPendek = "https://hooks.slack.com/services/T" + "A".repeat(8) + "/B" + "B".repeat(8) + "/" + "C".repeat(23)  // audit-ignore: secret_split_literal (token contoh pendek untuk uji redaksi, bukan secret asli)
        assertEquals(
            "https://cdn.example.com/v.mp4?q=$deepSeekPendek",
            ServerSecurity.redactUrlForLog("https://cdn.example.com/v.mp4?q=$deepSeekPendek")
        )
        assertEquals(
            "https://cdn.example.com/v.mp4?q=$squarePendek",
            ServerSecurity.redactUrlForLog("https://cdn.example.com/v.mp4?q=$squarePendek")
        )
        assertEquals(
            "https://cdn.example.com/v.mp4?q=$dooPendek",
            ServerSecurity.redactUrlForLog("https://cdn.example.com/v.mp4?q=$dooPendek")
        )
        assertEquals(
            "https://cdn.example.com/v.mp4?q=$discordSalah",
            ServerSecurity.redactUrlForLog("https://cdn.example.com/v.mp4?q=$discordSalah")
        )
        assertEquals(
            "https://cdn.example.com/v.mp4?q=$slackPendek",
            ServerSecurity.redactUrlForLog("https://cdn.example.com/v.mp4?q=$slackPendek")
        )
        // Kontrol regresi: cabang generik `sk-` + 48 tetap tersamar,
        // dan `sk-` + 47 non-heks tetap tampil (negatif lama #2112).
        val openaiLawas = "sk-" + "E".repeat(48)  // audit-ignore: secret_split_literal (token contoh dari satu karakter berulang untuk uji redaksi, bukan secret asli)
        val skPendek = "sk-" + "U".repeat(47)  // audit-ignore: secret_split_literal (token contoh dari satu karakter berulang untuk uji redaksi, bukan secret asli)
        assertEquals(
            "?q=<redacted>",
            ServerSecurity.redactQueryForLog("?q=$openaiLawas")
        )
        assertEquals(
            "?q=$skPendek",
            ServerSecurity.redactQueryForLog("?q=$skPendek")
        )
    }

    @Test
    fun redactUrl_tokenCampur2228DiQueryPathDanTeksDisamarkan_jinakTampil() {
        // Issue #2228: 12 cabang terenkode warisan #2173 tertulis
        // `\b` 1-backslash di string Kotlin biasa — di Kotlin itu
        // escape backspace (U+0008), bukan word-boundary regex —
        // jadi cabang itu mati dan bentuk terenkode-campuran
        // (karakter pertama literal, sisanya terenkode `%XX`)
        // ke-12 keluarga lolos redaksi. Perbaikan: `\\b`
        // 2-backslash di tiap cabang. Tes ini mengunci bentuk
        // campuran itu di ketiga permukaan — query generik, segmen
        // path, dan teks bebas — untuk semua 12 keluarga.
        // Token contoh dirakit runtime supaya sumber tes tak memuat
        // literal token utuh yang memicu security_audit.
        val dopCampur = "dop%5Fv1%5F" + "%61".repeat(64)  // audit-ignore: secret_split_literal (token contoh terenkode untuk uji redaksi, bukan secret asli)
        val shopifyCampur = "shpat%5F" + "%62".repeat(32)  // audit-ignore: secret_split_literal (token contoh terenkode untuk uji redaksi, bukan secret asli)
        val squareCampur = "sq0atp%2D" + "%63".repeat(22)  // audit-ignore: secret_split_literal (token contoh terenkode untuk uji redaksi, bukan secret asli)
        val huggingFaceCampur = "hf%5F" + "%64".repeat(34)  // audit-ignore: secret_split_literal (token contoh terenkode untuk uji redaksi, bukan secret asli)
        val groqCampur = "gsk%5F" + "%65".repeat(52)  // audit-ignore: secret_split_literal (token contoh terenkode untuk uji redaksi, bukan secret asli)
        val sendGridCampur = "SG%2E" + "%66".repeat(22) + "%2E" + "%67".repeat(43)  // audit-ignore: secret_split_literal (token contoh terenkode untuk uji redaksi, bukan secret asli)
        val xaiCampur = "xai%2D" + "%68".repeat(48)  // audit-ignore: secret_split_literal (token contoh terenkode untuk uji redaksi, bukan secret asli)
        val perplexityCampur = "pplx%2D" + "%69".repeat(48)  // audit-ignore: secret_split_literal (token contoh terenkode untuk uji redaksi, bukan secret asli)
        val googleOauthCampur = "ya29%2E" + "%6A".repeat(40)  // audit-ignore: secret_split_literal (token contoh terenkode untuk uji redaksi, bukan secret asli)
        val googleSecretCampur = "GOCSPX%2D" + "%6B".repeat(28)  // audit-ignore: secret_split_literal (token contoh terenkode untuk uji redaksi, bukan secret asli)
        val googleRefreshCampur = "1%2F%2F" + "%6C".repeat(40)  // audit-ignore: secret_split_literal (token contoh terenkode untuk uji redaksi, bukan secret asli)
        val jwtCampur = "eyJ" + "%6D".repeat(10) + "%2E" + "%6E".repeat(10) + "%2E" + "%6F".repeat(10)  // audit-ignore: secret_split_literal (token contoh terenkode untuk uji redaksi, bukan secret asli)
        val tokens = listOf(
            dopCampur, shopifyCampur, squareCampur, huggingFaceCampur,
            groqCampur, sendGridCampur, xaiCampur, perplexityCampur,
            googleOauthCampur, googleSecretCampur, googleRefreshCampur,
            jwtCampur
        )
        assertEquals(12, tokens.size)
        for (token in tokens) {
            assertEquals(
                "?q=<redacted>",
                ServerSecurity.redactQueryForLog("?q=$token")
            )
            assertEquals(
                "https://host/files/<redacted>/f.mp4",
                ServerSecurity.redactUrlForLog("https://host/files/$token/f.mp4")
            )
            assertEquals(
                "ERROR token lepas <redacted> di pesan",
                ServerSecurity.redactLogTextForExport("ERROR token lepas $token di pesan")
            )
        }
        // Bentuk campuran pendek bukan token: tetap tampil.
        assertEquals(
            "https://cdn.example.com/v.mp4?q=dop%5Fv1%5Fabc",
            ServerSecurity.redactUrlForLog("https://cdn.example.com/v.mp4?q=dop%5Fv1%5Fabc")
        )
        assertEquals(
            "https://cdn.example.com/v.mp4?q=hf%5Fabc",
            ServerSecurity.redactUrlForLog("https://cdn.example.com/v.mp4?q=hf%5Fabc")
        )
    }

    @Test
    fun redactUrl_matrixParam2207Disamarkan_jinakTampil() {
        // Issue #2207: bentuk `;nama=nilai` (matrix param di path,
        // pemisah `;` di query) lolos karena redactUrlForLog tak
        // pernah memindai nama di segmen path dan LOG_SECRET_RE
        // hanya mengenal delimiter `^|[?&]|%3F|%26` — termasuk
        // untuk nama yang SUDAH ada di allowlist.
        assertEquals(
            "https://x.com/app;jsessionid=<redacted>/f.mp4",
            ServerSecurity.redactUrlForLog("https://x.com/app;jsessionid=AbC123xYzQ9/f.mp4")
        )
        assertEquals(
            "https://x.com/app;sessionid=<redacted>/f.mp4",
            ServerSecurity.redactUrlForLog("https://x.com/app;sessionid=AbC123xYzQ9/f.mp4")
        )
        assertEquals(
            "https://x.com/app;token=<redacted>/f.mp4",
            ServerSecurity.redactUrlForLog("https://x.com/app;token=AbC123xYzQ9/f.mp4")
        )
        assertEquals(
            "https://x.com/app;api_key=<redacted>/f.mp4",
            ServerSecurity.redactUrlForLog("https://x.com/app;api_key=AbC123xYzQ9/f.mp4")
        )
        assertEquals(
            "https://x.com/app;userApikey=<redacted>/f.mp4",
            ServerSecurity.redactUrlForLog("https://x.com/app;userApikey=AbC123xYzQ9/f.mp4")
        )
        // Matrix param di akhir path (tanpa segmen sesudahnya).
        assertEquals(
            "https://x.com/app;jsessionid=<redacted>",
            ServerSecurity.redactUrlForLog("https://x.com/app;jsessionid=AbC123xYzQ9")
        )
        // Pemisah `;` di query — termasuk rantai beberapa nama.
        assertEquals(
            "https://x.com/f.mp4?a=1;token=<redacted>",
            ServerSecurity.redactUrlForLog("https://x.com/f.mp4?a=1;token=AbC123xYzQ9")
        )
        assertEquals(
            "https://x.com/f.mp4?a=1;token=<redacted>",
            ServerSecurity.redactUrlForLog("https://x.com/f.mp4?a=1;token=AAA;api_key=BBB;sessionid=CCC")
        )
        assertEquals(
            "?a=1;token=<redacted>",
            ServerSecurity.redactQueryForLog("?a=1;token=AbC123xYzQ9")
        )
        assertEquals(
            "?a=1;api_key=<redacted>&b=2",
            ServerSecurity.redactQueryForLog("?a=1;api_key=BBB&b=2")
        )
        // Bentuk terenkode `%3B` ikut tersamar (delimiter dipertahankan).
        assertEquals(
            "https://x.com/app%3Bjsessionid=<redacted>/f.mp4",
            ServerSecurity.redactUrlForLog("https://x.com/app%3Bjsessionid=AbC123xYzQ9/f.mp4")
        )
        // Jalur ekspor TXT ikut tertutup (melewati redactUrlForLog).
        assertEquals(
            "GET https://x.com/app;token=<redacted>/f.mp4",
            ServerSecurity.redactLogTextForExport("GET https://x.com/app;token=AbC123xYzQ9/f.mp4")
        )
        // Nama berkas sesudah matrix param tetap tampil; nama jinak
        // sesudah `;` tetap tampil; pemisah `&` tetap bekerja.
        assertEquals(
            "https://x.com/app;page=2/f.mp4",
            ServerSecurity.redactUrlForLog("https://x.com/app;page=2/f.mp4")
        )
        assertEquals(
            "?a=1;page=2",
            ServerSecurity.redactQueryForLog("?a=1;page=2")
        )
        assertEquals(
            "https://x.com/f.mp4?a=1&token=<redacted>",
            ServerSecurity.redactUrlForLog("https://x.com/f.mp4?a=1&token=AbC123xYzQ9")
        )
    }

    @Test
    fun redactLogTextForExport_urlDanTokenPathDisamarkan_jinakTampil() {
        // URL bertanda tangan di dalam baris log: query rahasia
        // disamarkan, host + path + param jinak tetap tampil.
        assertEquals(
            "DOWNLOAD FAILED: https://cdn.example.com/v.mp4?sig=<redacted>&hd=1",
            ServerSecurity.redactLogTextForExport(
                "DOWNLOAD FAILED: https://cdn.example.com/v.mp4?sig=ABC123&hd=1"
            )
        )
        // Userinfo + tanda tangan AWS disamarkan.
        assertEquals(
            "ERROR https://<redacted>@nas.local/f.zip?X-Amz-Signature=<redacted>",
            ServerSecurity.redactLogTextForExport(
                "ERROR https://user:pass123@nas.local/f.zip?X-Amz-Signature=ABCDEF"
            )
        )
        // Token path server di dalam teks: /share/ + /stream_part/.
        assertEquals(
            "GET /share/<redacted>/view",
            ServerSecurity.redactLogTextForExport("GET /share/AbC123xYz/view")
        )
        assertEquals(
            "PLAY http://127.0.0.1:8080/stream_part/<redacted>?token=<redacted>&expires=123",
            ServerSecurity.redactLogTextForExport(
                "PLAY http://127.0.0.1:8080/stream_part/abc9?token=HMACXYZ&expires=123"
            )
        )
        // Path absolut + IP klien sengaja dibiarkan (diagnosis).
        assertEquals(
            "FS move: /storage/emulated/0/Download/a.mp4",
            ServerSecurity.redactLogTextForExport(
                "FS move: /storage/emulated/0/Download/a.mp4"
            )
        )
        assertEquals(
            "LOGIN FAILED from 192.168.1.5",
            ServerSecurity.redactLogTextForExport("LOGIN FAILED from 192.168.1.5")
        )
        // URL tanpa rahasia + teks kosong utuh.
        assertEquals(
            "GET https://cdn.example.com/v.mp4?hd=1 ok",
            ServerSecurity.redactLogTextForExport("GET https://cdn.example.com/v.mp4?hd=1 ok")
        )
        assertEquals("", ServerSecurity.redactLogTextForExport(""))
    }

    @Test
    fun redactLogTextForExport_teksCrash_disensorBingkaiUtuh() {
        // Bentuk teks yang ditulis CrashLog.append (issue #1661):
        // URL bertanda tangan di pesan exception disamarkan, bingkai
        // stack + path absolut tetap tampil untuk diagnosis.
        val crash = "=== 2026-12-04 10:00:00 [onCreate] ===\n" +
            "java.io.IOException: GET https://cdn.example.com/v.mp4?sig=ABC123&hd=1 failed\n" +
            "\tat com.tasirin.httpdownloadmanager.MainActivity.onCreate(MainActivity.kt:123)\n" +
            "\tat android.app.Activity.performCreate(Activity.java:8000)\n"
        assertEquals(
            "=== 2026-12-04 10:00:00 [onCreate] ===\n" +
                "java.io.IOException: GET https://cdn.example.com/v.mp4?sig=<redacted>&hd=1 failed\n" +
                "\tat com.tasirin.httpdownloadmanager.MainActivity.onCreate(MainActivity.kt:123)\n" +
                "\tat android.app.Activity.performCreate(Activity.java:8000)\n",
            ServerSecurity.redactLogTextForExport(crash)
        )
    }

    @Test
    fun redactQuery_tokenUnduhDisamarkan_substringAman() {
        // zt ikut disamarkan (token sekali-pakai tak boleh bocor di log).
        assertEquals("?a=1&zt=<redacted>", ServerSecurity.redactQueryForLog("?a=1&zt=abc123"))
        // Delimiter wajib: mytoken= bukan nama param.
        assertEquals("?name=mytoken%3Dx", ServerSecurity.redactQueryForLog("?name=mytoken%3Dx"))
        assertEquals("?pin=<redacted>", ServerSecurity.redactQueryForLog("pin=1234"))
        // Tanda tangan di dalam nilai url= ikut disamarkan (#289): URL
        // bertanda tangan adalah kredensial pembawa untuk media itu.
        assertEquals(
            "?url=https://cdn.example/v.mp4?sig=<redacted>&hd=1",
            ServerSecurity.redactQueryForLog("?url=https://cdn.example/v.mp4?sig=ABC123&hd=1")
        )
        // Nilai rahasia kini ditelan sampai & mentah/akhir (#310):
        // parameter jinak sesudah sig di URL terenkode ikut tersamar
        // (dulu berhenti di %26 dan ekor nilai bisa bocor).
        assertEquals(
            "?url=https%3A%2F%2Fcdn.example%2Fv.mp4%3Fsig%3D<redacted>",
            ServerSecurity.redactQueryForLog(
                "?url=https%3A%2F%2Fcdn.example%2Fv.mp4%3Fsig%3DABC123%26hd%3D1"
            )
        )
        assertEquals(
            "?token=<redacted>",
            ServerSecurity.redactQueryForLog("?token=abc%26def")
        )
        // Nama rahasia tambahan (#310): lsig YouTube, oh Facebook,
        // kredensial AWS, token akses generik.
        assertEquals(
            "?url=https%3A%2F%2Fx%2Fv.mp4%3Flsig%3D<redacted>",
            ServerSecurity.redactQueryForLog(
                "?url=https%3A%2F%2Fx%2Fv.mp4%3Flsig%3DXYZ9%26foo%3Dbar"
            )
        )
        assertEquals(
            "?oh=<redacted>&e=1",
            ServerSecurity.redactQueryForLog("?oh=abcd1234&e=1")
        )
        assertEquals(
            "?x-amz-credential=<redacted>&y=1",
            ServerSecurity.redactQueryForLog("?x-amz-credential=AKID%2F2024&y=1")
        )
        assertEquals(
            "?access_token=<redacted>&y=1",
            ServerSecurity.redactQueryForLog("?access_token=XYZ&y=1")
        )
        assertEquals(
            "?session=<redacted>&a=1",
            ServerSecurity.redactQueryForLog("?session=zzz999&a=1")
        )
        // Nama rahasia tambahan (issue #1589): tokens media jamak dan
        // nonce login — keduanya dulu tampil mentah di log/ekspor TXT.
        assertEquals(
            "?tokens=<redacted>",
            ServerSecurity.redactQueryForLog("?tokens=tok123")
        )
        assertEquals(
            "?a=1&tokens=<redacted>&b=2",
            ServerSecurity.redactQueryForLog("?a=1&tokens=QUJD&b=2")
        )
        assertEquals(
            "?nonce=<redacted>",
            ServerSecurity.redactQueryForLog("?nonce=abc123def456")
        )
        // mytokens tetap aman (bukan nama param — delimiter harus tepat
        // sebelum nama) — aturan delimiter tak berubah oleh penambahan
        // nama baru di atas.
        assertEquals(
            "?mytokens=abc",
            ServerSecurity.redactQueryForLog("?mytokens=abc")
        )
        // Kredensial userinfo di dalam url= ikut disamarkan (#913):
        // bentuk terenkode penuh maupun mentah; URL ber-port tanpa
        // userinfo tidak berubah.
        // Nilai harapan dibuktikan port Python 1:1 dari kedua regex.
        assertEquals(
            "?url=https%3A%2F%2F<redacted>%40dl.example%2Ffile.zip",
            ServerSecurity.redactQueryForLog(
                "?url=https%3A%2F%2Fuser%3As3cret%40dl.example%2Ffile.zip"
            )
        )
        assertEquals(
            "?url=https://<redacted>@dl.example/file.zip",
            ServerSecurity.redactQueryForLog("?url=https://user:s3cret@dl.example/file.zip")
        )
        assertEquals(
            "?url=https://dl.example:8080/file.zip",
            ServerSecurity.redactQueryForLog("?url=https://dl.example:8080/file.zip")
        )
        // Userinfo tanpa kata sandi KINI ikut tersamar (#918):
        // token-sebagai-username adalah kredensial penuh.
        assertEquals(
            "?url=https://<redacted>@dl.example/file.zip",
            ServerSecurity.redactQueryForLog("?url=https://user@dl.example/file.zip")
        )
        // Kata sandi memuat @: samarkan sampai @ terakhir di otoritas
        // (#918); @ di path dan nama berkas %40 tanpa userinfo utuh.
        assertEquals(
            "?url=https://<redacted>@host/f.zip",
            ServerSecurity.redactQueryForLog("?url=https://user:p@ss@host/f.zip")
        )
        assertEquals(
            "?url=https%3A%2F%2F<redacted>%40host%2Ff.zip",
            ServerSecurity.redactQueryForLog(
                "?url=https%3A%2F%2Fuser%3Ap%40ss%40host%2Ff.zip"
            )
        )
        assertEquals(
            "?url=https://<redacted>@github.com/x/y.zip",
            ServerSecurity.redactQueryForLog("?url=https://tok123@github.com/x/y.zip")
        )
        assertEquals(
            "?url=https://dl.example:8080/p@ge",
            ServerSecurity.redactQueryForLog("?url=https://dl.example:8080/p@ge")
        )
        assertEquals(
            "?url=https%3A%2F%2Fhost%2Fa%40b.zip",
            ServerSecurity.redactQueryForLog("?url=https%3A%2F%2Fhost%2Fa%40b.zip")
        )
        // Kata sandi terenkode memuat %2F (#921): otoritas diperpanjang
        // melewati %2F di dalam sandi sampai %2F sesudah %40 terakhir;
        // host dan port tetap tampil.
        assertEquals(
            "?url=https%3A%2F%2F<redacted>%40host%2Ff.zip",
            ServerSecurity.redactQueryForLog(
                "?url=https%3A%2F%2Fuser%3Ap%2Fq%40host%2Ff.zip"
            )
        )
        assertEquals(
            "?url=https%3A%2F%2F<redacted>%40host%3A8080%2Ff.zip",
            ServerSecurity.redactQueryForLog(
                "?url=https%3A%2F%2Fuser%3Ap%2Fq%40host%3A8080%2Ff.zip"
            )
        )
        assertEquals(
            "?url=https%3A%2F%2F<redacted>%40host",
            ServerSecurity.redactQueryForLog("?url=https%3A%2F%2Fuser%40host")
        )
        // Sandi memuat %40 SEBELUM %2F-nya (#922): penyamaran berjalan
        // sampai %40 terakhir, ekor sesudah garis miring tak bocor.
        assertEquals(
            "?url=https%3A%2F%2F<redacted>%40host%2Ff.zip",
            ServerSecurity.redactQueryForLog(
                "?url=https%3A%2F%2Fuser%3Ap%40q%2FLONGTAIL%40host%2Ff.zip"
            )
        )
        // Bukti titik dua kini dijangkar di segmen sebelum %2F pertama
        // (#923): %3A di query-dalam-nilai dan %40 di path tidak lagi
        // menyamarkan URL tanpa userinfo; titik dua port pun dijaga.
        assertEquals(
            "?url=https%3A%2F%2Fcdn.example%2Fv.mp4%3Ft%3D12%3A30%26mail%3Da%40b.co",
            ServerSecurity.redactQueryForLog(
                "?url=https%3A%2F%2Fcdn.example%2Fv.mp4%3Ft%3D12%3A30%26mail%3Da%40b.co"
            )
        )
        assertEquals(
            "?url=https%3A%2F%2Fhost%2Fdir%3Aname%2Fa%40b.zip",
            ServerSecurity.redactQueryForLog(
                "?url=https%3A%2F%2Fhost%2Fdir%3Aname%2Fa%40b.zip"
            )
        )
        assertEquals(
            "?url=https%3A%2F%2Fhost%3A8080%2Fp%40ge",
            ServerSecurity.redactQueryForLog(
                "?url=https%3A%2F%2Fhost%3A8080%2Fp%40ge"
            )
        )
        assertEquals(
            "?url=https%3A%2F%2F<redacted>%40github.com%2Fx.zip",
            ServerSecurity.redactQueryForLog(
                "?url=https%3A%2F%2Ftok%40github.com%2Fx.zip"
            )
        )
        assertEquals(
            "?api_key=<redacted>&b=2",
            ServerSecurity.redactQueryForLog("?api_key=K-123&b=2")
        )
        assertEquals(
            "?x-amz-signature=<redacted>&y=2",
            ServerSecurity.redactQueryForLog("?x-amz-signature=DEADBEEF&y=2")
        )
    }

    @Test
    fun redactQuery_namaKredensialMajemukDanCamelCaseDisamarkan_jinakTampil() {
        // Issue #1974: nama majemuk (pemisah _/-) dan camelCase dulu
        // lolos karena pola hanya mengenal nama persis; kini kata kunci
        // rahasia sebagai segmen utuh ikut disamarkan. Nilai harapan
        // dibuktikan port Python 1:1 dari kedua regex (41 asersi lolos,
        // termasuk semua ekspektasi lama di atas).
        assertEquals(
            "?auth_token=<redacted>&y=1",
            ServerSecurity.redactQueryForLog("?auth_token=XYZ&y=1")
        )
        assertEquals(
            "?authorization=<redacted>",
            ServerSecurity.redactQueryForLog("?authorization=BearerXYZ")
        )
        assertEquals(
            "?sessionid=<redacted>&a=1",
            ServerSecurity.redactQueryForLog("?sessionid=abc&a=1")
        )
        assertEquals(
            "?session_id=<redacted>",
            ServerSecurity.redactQueryForLog("?session_id=abc")
        )
        assertEquals(
            "?refresh_token=<redacted>",
            ServerSecurity.redactQueryForLog("?refresh_token=abc")
        )
        assertEquals(
            "?accessToken=<redacted>",
            ServerSecurity.redactQueryForLog("?accessToken=abc")
        )
        assertEquals(
            "?apiKey=<redacted>",
            ServerSecurity.redactQueryForLog("?apiKey=abc")
        )
        assertEquals(
            "?client_secret=<redacted>",
            ServerSecurity.redactQueryForLog("?client_secret=abc")
        )
        assertEquals(
            "?x-token=<redacted>",
            ServerSecurity.redactQueryForLog("?x-token=abc")
        )
        assertEquals(
            "?sessionId=<redacted>",
            ServerSecurity.redactQueryForLog("?sessionId=abc")
        )
        assertEquals(
            "?myToken=<redacted>",
            ServerSecurity.redactQueryForLog("?myToken=abc")
        )
        // Tanda tangan CDN di dalam nilai url= maupun URL lengkap
        // (jalur DownloadEngine.redactUrlForLog saat unduhan gagal).
        assertEquals(
            "?url=https://cdn.example/v.mp4?accessToken=<redacted>&hd=1",
            ServerSecurity.redactQueryForLog(
                "?url=https://cdn.example/v.mp4?accessToken=ABC&hd=1"
            )
        )
        assertEquals(
            "https://cdn.example.com/f.mp4?auth_token=<redacted>",
            ServerSecurity.redactUrlForLog(
                "https://cdn.example.com/f.mp4?auth_token=SECRET"
            )
        )
        // Penjaga: kata kunci sebagai substring BUKAN segmen
        // (`mytoken`, `author`, `keyboard`, `signal`, `design`)
        // tetap tampil — redaksi substring akan menyensornya.
        assertEquals(
            "?mytoken=abc",
            ServerSecurity.redactQueryForLog("?mytoken=abc")
        )
        assertEquals(
            "?author=John&a=1",
            ServerSecurity.redactQueryForLog("?author=John&a=1")
        )
        assertEquals(
            "?keyboard=abc",
            ServerSecurity.redactQueryForLog("?keyboard=abc")
        )
        assertEquals(
            "?signal=abc",
            ServerSecurity.redactQueryForLog("?signal=abc")
        )
        assertEquals(
            "?design=abc",
            ServerSecurity.redactQueryForLog("?design=abc")
        )
    }

    @Test
    fun redactQuery_clientsecretDanPemisahTerenkodeDisamarkan() {
        // Residu #1974 yang ditutup issue #2018: nama fused huruf kecil
        // di luar daftar eksplisit dan pemisah terenkode di dalam nama.
        assertEquals(
            "?clientsecret=<redacted>",
            ServerSecurity.redactQueryForLog("?clientsecret=SECRET123")
        )
        assertEquals(
            "?appsecret=<redacted>",
            ServerSecurity.redactQueryForLog("?appsecret=SECRET123")
        )
        assertEquals(
            "?apisecret=<redacted>",
            ServerSecurity.redactQueryForLog("?apisecret=SECRET123")
        )
        assertEquals(
            "?consumersecret=<redacted>",
            ServerSecurity.redactQueryForLog("?consumersecret=SECRET123")
        )
        // Pemisah terenkode di dalam nama: %5F (= _), %2D (= -),
        // %2E (= .) — heksadesimal huruf kecil ikut cocok.
        assertEquals(
            "?auth%5Ftoken=<redacted>",
            ServerSecurity.redactQueryForLog("?auth%5Ftoken=SECRET123")
        )
        assertEquals(
            "?auth%5ftoken=<redacted>",
            ServerSecurity.redactQueryForLog("?auth%5ftoken=SECRET123")
        )
        assertEquals(
            "?client%5Fsecret=<redacted>",
            ServerSecurity.redactQueryForLog("?client%5Fsecret=SECRET123")
        )
        assertEquals(
            "?auth%2Dtoken=<redacted>",
            ServerSecurity.redactQueryForLog("?auth%2Dtoken=SECRET123")
        )
        assertEquals(
            "?auth%2Etoken=<redacted>",
            ServerSecurity.redactQueryForLog("?auth%2Etoken=SECRET123")
        )
        assertEquals(
            "?a=1&auth%5Ftoken=<redacted>&b=2",
            ServerSecurity.redactQueryForLog("?a=1&auth%5Ftoken=SECRET123&b=2")
        )
        // Jalur ekspor teks bebas (URL lengkap) memakai redaktor sama.
        assertEquals(
            "https://cdn.example.com/f.mp4?auth%5Ftoken=<redacted>",
            ServerSecurity.redactUrlForLog(
                "https://cdn.example.com/f.mp4?auth%5Ftoken=SECRET"
            )
        )
        // Penjaga: mytoken tetap tampil (keputusan #1974 — fused
        // lain di luar daftar eksplisit sengaja tak digeneralisasi).
        assertEquals(
            "?mytoken=abc",
            ServerSecurity.redactQueryForLog("?mytoken=abc")
        )
    }

    @Test
    fun redactQuery_passwdAccesskeyPwdPassOtpDisamarkan_kataHitungTampil() {
        // Issue #2032: kesembilan bentuk bukti bocor kini tersamar —
        // sebelumnya semuanya lolos mentah karena LOG_SECRET_RE hanya
        // kenal `password`/`accesstoken`, bukan `passwd`/`accesskey`.
        assertEquals("?passwd=<redacted>", ServerSecurity.redactQueryForLog("?passwd=ZZZ9"))
        assertEquals("?passwdHash=<redacted>", ServerSecurity.redactQueryForLog("?passwdHash=ZZZ9"))
        assertEquals("?passwds=<redacted>", ServerSecurity.redactQueryForLog("?passwds=ZZZ9"))
        assertEquals("?accesskey=<redacted>", ServerSecurity.redactQueryForLog("?accesskey=ZZZ9"))
        assertEquals("?userPasswd=<redacted>", ServerSecurity.redactQueryForLog("?userPasswd=ZZZ9"))
        assertEquals("?myPasswd=<redacted>", ServerSecurity.redactQueryForLog("?myPasswd=ZZZ9"))
        assertEquals("?pwd=<redacted>", ServerSecurity.redactQueryForLog("?pwd=ZZZ9"))
        assertEquals("?pass=<redacted>", ServerSecurity.redactQueryForLog("?pass=ZZZ9"))
        assertEquals("?otp=<redacted>", ServerSecurity.redactQueryForLog("?otp=ZZZ9"))
        // Saudara camelCase / komponen yang wajar ikut tertutup.
        assertEquals("?userPwd=<redacted>", ServerSecurity.redactQueryForLog("?userPwd=ZZZ9"))
        assertEquals("?myPass=<redacted>", ServerSecurity.redactQueryForLog("?myPass=ZZZ9"))
        assertEquals("?userOtp=<redacted>", ServerSecurity.redactQueryForLog("?userOtp=ZZZ9"))
        assertEquals("?otpCode=<redacted>", ServerSecurity.redactQueryForLog("?otpCode=ZZZ9"))
        assertEquals("?pwdHash=<redacted>", ServerSecurity.redactQueryForLog("?pwdHash=ZZZ9"))
        assertEquals("?user_pass=<redacted>", ServerSecurity.redactQueryForLog("?user_pass=ZZZ9"))
        assertEquals("?user_accesskey=<redacted>", ServerSecurity.redactQueryForLog("?user_accesskey=ZZZ9"))
        assertEquals("?OTP=<redacted>", ServerSecurity.redactQueryForLog("?OTP=ZZZ9"))
        assertEquals("?PASSWD=<redacted>", ServerSecurity.redactQueryForLog("?PASSWD=ZZZ9"))
        // Jalur ekspor/teks bebas memakai redaktor yang sama: URL
        // lengkap dengan ?passwd= ikut tersamar (crash.log + ekspor TXT).
        assertEquals(
            "https://cdn.example.com/v.mp4?passwd=<redacted>&hd=1",
            ServerSecurity.redactUrlForLog("https://cdn.example.com/v.mp4?passwd=ZZZ9&hd=1")
        )
        // Penjaga: substring (`bypass`, `compass`) tetap tampil.
        assertEquals("?bypass=abc", ServerSecurity.redactQueryForLog("?bypass=abc"))
        assertEquals("?compass=abc", ServerSecurity.redactQueryForLog("?compass=abc"))
        // Penjaga hitung: kata hitung BARU dari kata kunci baru ini
        // tetap tampil (cerminan pengecualian hitung #2024) — perbaikan
        // ini tak boleh menambah false-positive baru atas kata hitung.
        assertEquals("?passCount=3", ServerSecurity.redactQueryForLog("?passCount=3"))
        assertEquals("?passwdCount=3", ServerSecurity.redactQueryForLog("?passwdCount=3"))
        assertEquals("?pwdCount=3", ServerSecurity.redactQueryForLog("?pwdCount=3"))
        assertEquals("?otpCount=3", ServerSecurity.redactQueryForLog("?otpCount=3"))
        assertEquals("?PassCount=3", ServerSecurity.redactQueryForLog("?PassCount=3"))
        assertEquals("?PasswdCount=3", ServerSecurity.redactQueryForLog("?PasswdCount=3"))
        assertEquals("?otpCounts=3", ServerSecurity.redactQueryForLog("?otpCounts=3"))
        assertEquals("?passSize=3", ServerSecurity.redactQueryForLog("?passSize=3"))
        assertEquals("?otpLength=6", ServerSecurity.redactQueryForLog("?otpLength=6"))
        // Kata hitung LAMA kini tampil juga (issue #2044, residu
        // #1997): penjaga hitung yang sama kini menutup kata kunci
        // lama di kedua pola — dulu kedua baris ini tersensor.
        assertEquals("?sessionCount=5", ServerSecurity.redactQueryForLog("?sessionCount=5"))
        assertEquals("?pinCount=1", ServerSecurity.redactQueryForLog("?pinCount=1"))
    }

    @Test
    fun redactQuery_fusedHurufKecil2068Disamarkan_kataHitungTampil() {
        // Issue #2068: bentuk fused huruf kecil dari #2032 yang lolos
        // mentah karena LOG_SECRET_RE hanya kenal kata kunci sebagai
        // komponen (dipisah `_`/`-`/`.`) atau fused eksplisit —
        // `passcode`/`otpcode`/`passphrase`/`userpwd`/`mypwd`/
        // `accesskeyid`/`awsaccesskeyid` kini kata kunci komponen.
        assertEquals("?passcode=<redacted>", ServerSecurity.redactQueryForLog("?passcode=123456"))
        assertEquals("?otpcode=<redacted>", ServerSecurity.redactQueryForLog("?otpcode=123456"))
        assertEquals("?userpwd=<redacted>", ServerSecurity.redactQueryForLog("?userpwd=SECRET123"))
        assertEquals("?mypwd=<redacted>", ServerSecurity.redactQueryForLog("?mypwd=SECRET123"))
        assertEquals("?passphrase=<redacted>", ServerSecurity.redactQueryForLog("?passphrase=SECRET123"))
        assertEquals("?accesskeyid=<redacted>", ServerSecurity.redactQueryForLog("?accesskeyid=SECRET123"))
        assertEquals("?awsaccesskeyid=<redacted>", ServerSecurity.redactQueryForLog("?awsaccesskeyid=SECRET123"))
        // Bentuk kapital penuh (IGNORE_CASE di LOG_SECRET_RE).
        assertEquals("?PASSCODE=<redacted>", ServerSecurity.redactQueryForLog("?PASSCODE=123456"))
        assertEquals("?OTPCODE=<redacted>", ServerSecurity.redactQueryForLog("?OTPCODE=123456"))
        assertEquals("?ACCESSKEYID=<redacted>", ServerSecurity.redactQueryForLog("?ACCESSKEYID=SECRET123"))
        // Bentuk camelCase: `Accesskey` kini cabang kapital,
        // `passcode`/`otpcode`/`passphrase`/`accesskey` kini cabang
        // huruf-kecil-diikuti-kapital di LOG_SECRET_CAMEL_RE.
        assertEquals("?userAccesskey=<redacted>", ServerSecurity.redactQueryForLog("?userAccesskey=SECRET123"))
        assertEquals("?Accesskey=<redacted>", ServerSecurity.redactQueryForLog("?Accesskey=SECRET123"))
        assertEquals("?passcodeHash=<redacted>", ServerSecurity.redactQueryForLog("?passcodeHash=SECRET123"))
        assertEquals("?otpcodeValue=<redacted>", ServerSecurity.redactQueryForLog("?otpcodeValue=SECRET123"))
        assertEquals("?passphraseHash=<redacted>", ServerSecurity.redactQueryForLog("?passphraseHash=SECRET123"))
        assertEquals("?accesskeyId=<redacted>", ServerSecurity.redactQueryForLog("?accesskeyId=SECRET123"))
        assertEquals("?userAccesskeyId=<redacted>", ServerSecurity.redactQueryForLog("?userAccesskeyId=SECRET123"))
        // Bentuk komponen (pemisah) dari kata kunci baru ikut tertutup.
        assertEquals("?user_passcode=<redacted>", ServerSecurity.redactQueryForLog("?user_passcode=SECRET123"))
        assertEquals("?user_otpcode=<redacted>", ServerSecurity.redactQueryForLog("?user_otpcode=SECRET123"))
        assertEquals("?passcode_hash=<redacted>", ServerSecurity.redactQueryForLog("?passcode_hash=SECRET123"))
        // Skenario pemicu issue: URL unduhan terproteksi di log engine
        // (redactUrlForLog) — bukan hanya query telanjang.
        assertEquals(
            "https://cdn.example.com/f.mp4?passcode=<redacted>",
            ServerSecurity.redactUrlForLog("https://cdn.example.com/f.mp4?passcode=RAHASIA")
        )
        assertEquals(
            "https://cdn.example.com/f.mp4?otpcode=<redacted>&hd=1",
            ServerSecurity.redactUrlForLog("https://cdn.example.com/f.mp4?otpcode=123456&hd=1")
        )
        // Keputusan #2068: `sessioncount`/`tokencount` TETAP TAMPIL —
        // keduanya nama hitung (sufiks `count`), bukan rahasia;
        // cerminan pengecualian hitung #2044 yang mengunci
        // `sessionCount`/`tokenCount` tampil. Yang disamarkan adalah
        // inti rahasia (`pass`/`otp`/`pwd`/`accesskey`) + `code`/
        // `phrase`, bukan `count` — penjaga yang sama menutup
        // turunan hitung kata kunci baru (`passcodeCount`,
        // `passcode_count`, `AccesskeyCount`).
        assertEquals("?sessioncount=abc", ServerSecurity.redactQueryForLog("?sessioncount=abc"))
        assertEquals("?tokencount=abc", ServerSecurity.redactQueryForLog("?tokencount=abc"))
        assertEquals("?passcodeCount=3", ServerSecurity.redactQueryForLog("?passcodeCount=3"))
        assertEquals("?AccesskeyCount=3", ServerSecurity.redactQueryForLog("?AccesskeyCount=3"))
        assertEquals("?passcode_count=3", ServerSecurity.redactQueryForLog("?passcode_count=3"))
        assertEquals("?otpcode_count=3", ServerSecurity.redactQueryForLog("?otpcode_count=3"))
        // Kontrol lama tak berubah (issue #2032/#2044, #1939, #1974).
        assertEquals("?passwd=<redacted>", ServerSecurity.redactQueryForLog("?passwd=ZZZ9"))
        assertEquals("?otpCode=<redacted>", ServerSecurity.redactQueryForLog("?otpCode=ZZZ9"))
        assertEquals("?passCount=3", ServerSecurity.redactQueryForLog("?passCount=3"))
        assertEquals("?bypass=abc", ServerSecurity.redactQueryForLog("?bypass=abc"))
        assertEquals("?compass=abc", ServerSecurity.redactQueryForLog("?compass=abc"))
        assertEquals("?mytoken=abc", ServerSecurity.redactQueryForLog("?mytoken=abc"))
        assertEquals("?author=abc", ServerSecurity.redactQueryForLog("?author=abc"))
        assertEquals("?authority=abc", ServerSecurity.redactQueryForLog("?authority=abc"))
    }

    @Test
    fun redactQuery_fusedHurufKecil2085Disamarkan_kataHitungTampil() {
        // Issue #2085 (residu #2068): ke-36 nama fused yang
        // dibuktikan lolos oleh port Python 1:1 kini tersamar —
        // sebelumnya semuanya lolos mentah karena LOG_SECRET_RE
        // hanya kenal kata kunci sebagai komponen atau fused
        // eksplisit yang lebih pendek.
        val fused = listOf(
            "adminpwd", "userpasscode", "mypassword", "dbpass",
            "dbpassword", "oldpassword", "newpassword", "userpass",
            "masterpass", "adminpass", "loginpwd", "rootpwd",
            "userpasswd", "dbpasswd", "userotp", "adminotp",
            "userotpcode", "userpassphrase", "mysecret", "usersecret",
            "tokensecret", "webhooksecret", "signingsecret",
            "myapisecret", "myaccesstoken", "mysessionid",
            "myaccesskey", "authkey", "privatekey", "secretkey",
            "awssecretkey", "apitoken", "myapitoken", "bottoken",
            "userpin", "adminpin"
        )
        assertEquals(36, fused.size)
        for (name in fused) {
            assertEquals(
                "?$name=<redacted>",
                ServerSecurity.redactQueryForLog("?$name=RAHASIA")
            )
        }
        // Bentuk kapital penuh (IGNORE_CASE di LOG_SECRET_RE).
        assertEquals("?USERPIN=<redacted>", ServerSecurity.redactQueryForLog("?USERPIN=123456"))
        assertEquals("?ADMINPWD=<redacted>", ServerSecurity.redactQueryForLog("?ADMINPWD=SECRET123"))
        assertEquals("?DBPASS=<redacted>", ServerSecurity.redactQueryForLog("?DBPASS=SECRET123"))
        // Skenario pemicu issue: URL unduhan ber-`?userpin=` /
        // `?dbpass=` di log engine (redactUrlForLog) — bukan hanya
        // query telanjang — dan parameter rahasia di tengah query.
        assertEquals(
            "https://cdn.example.com/f.mp4?userpin=<redacted>",
            ServerSecurity.redactUrlForLog("https://cdn.example.com/f.mp4?userpin=123456")
        )
        assertEquals(
            "https://cdn.example.com/f.mp4?dbpass=<redacted>&hd=1",
            ServerSecurity.redactUrlForLog("https://cdn.example.com/f.mp4?dbpass=RAHASIA&hd=1")
        )
        assertEquals(
            "?a=1&adminpin=<redacted>&b=2",
            ServerSecurity.redactQueryForLog("?a=1&adminpin=123456&b=2")
        )
        // Penjaga: turunan hitung nama fused baru tetap tampil
        // (cerminan pengecualian hitung #2044 — nama fused harus
        // cocok utuh diikuti `=`), dan kontrol lama tak berubah.
        assertEquals("?userpincount=3", ServerSecurity.redactQueryForLog("?userpincount=3"))
        assertEquals("?dbpassCount=3", ServerSecurity.redactQueryForLog("?dbpassCount=3"))
        assertEquals("?sessioncount=abc", ServerSecurity.redactQueryForLog("?sessioncount=abc"))
        assertEquals("?tokencount=abc", ServerSecurity.redactQueryForLog("?tokencount=abc"))
        assertEquals("?mytoken=abc", ServerSecurity.redactQueryForLog("?mytoken=abc"))
        assertEquals("?bypass=abc", ServerSecurity.redactQueryForLog("?bypass=abc"))
        assertEquals("?compass=abc", ServerSecurity.redactQueryForLog("?compass=abc"))
        assertEquals("?passcode=<redacted>", ServerSecurity.redactQueryForLog("?passcode=123456"))
        assertEquals("?userpwd=<redacted>", ServerSecurity.redactQueryForLog("?userpwd=SECRET123"))
    }

    @Test
    fun redactQuery_fusedBaru2113DanSufiksSegmenDisamarkan_kataHitungTampil() {
        // Issue #2113 (residu #2085): dua nama fused yang diakui
        // lolos (`userpassword`, `adminpassword`) kini tersamar,
        // dan nama fused kini boleh diikuti sufiks segmen.
        assertEquals("?userpassword=<redacted>", ServerSecurity.redactQueryForLog("?userpassword=Q7x9K2mP4"))
        assertEquals("?adminpassword=<redacted>", ServerSecurity.redactQueryForLog("?adminpassword=Q7x9K2mP4"))
        assertEquals("?USERPASSWORD=<redacted>", ServerSecurity.redactQueryForLog("?USERPASSWORD=Q7x9K2mP4"))
        // Sufiks segmen: _hash (bukti issue) dan sufiks lain,
        // berantai, pemisah lain, pemisah terenkode, kapital penuh.
        assertEquals("?userpin_hash=<redacted>", ServerSecurity.redactQueryForLog("?userpin_hash=abc123hash"))
        assertEquals("?userpassword_hash=<redacted>", ServerSecurity.redactQueryForLog("?userpassword_hash=abc123hash"))
        assertEquals("?adminpassword_hash=<redacted>", ServerSecurity.redactQueryForLog("?adminpassword_hash=abc123hash"))
        assertEquals("?accesstoken_hash=<redacted>", ServerSecurity.redactQueryForLog("?accesstoken_hash=abc123hash"))
        assertEquals("?dbpass_hash=<redacted>", ServerSecurity.redactQueryForLog("?dbpass_hash=abc123hash"))
        assertEquals("?userpin_salt=<redacted>", ServerSecurity.redactQueryForLog("?userpin_salt=abc123"))
        assertEquals("?userpin_value=<redacted>", ServerSecurity.redactQueryForLog("?userpin_value=abc123"))
        assertEquals("?accesstoken_expires=<redacted>", ServerSecurity.redactQueryForLog("?accesstoken_expires=1700000000"))
        assertEquals("?dbpass_hash_v2=<redacted>", ServerSecurity.redactQueryForLog("?dbpass_hash_v2=abc123"))
        assertEquals("?userpin-hash=<redacted>", ServerSecurity.redactQueryForLog("?userpin-hash=abc123"))
        assertEquals("?userpin.hash=<redacted>", ServerSecurity.redactQueryForLog("?userpin.hash=abc123"))
        assertEquals("?userpin%5Fhash=<redacted>", ServerSecurity.redactQueryForLog("?userpin%5Fhash=abc123"))
        assertEquals("?USERPIN_HASH=<redacted>", ServerSecurity.redactQueryForLog("?USERPIN_HASH=abc123"))
        assertEquals(
            "?a=1&userpin_hash=<redacted>&b=2",
            ServerSecurity.redactQueryForLog("?a=1&userpin_hash=abc&b=2")
        )
        // Skenario pemicu issue: URL unduhan ber-`?userpassword=`
        // / `?userpin_hash=` di log engine (redactUrlForLog).
        assertEquals(
            "https://cdn.example.com/f.mp4?userpassword=<redacted>",
            ServerSecurity.redactUrlForLog("https://cdn.example.com/f.mp4?userpassword=hunter2")
        )
        assertEquals(
            "https://cdn.example.com/f.mp4?userpin_hash=<redacted>",
            ServerSecurity.redactUrlForLog("https://cdn.example.com/f.mp4?userpin_hash=abc123")
        )
        // Penjaga hitung #2044/#2068: nama fused + SATU pemisah +
        // sufiks hitung sebagai segmen terakhir TETAP TAMPIL, dan
        // bentuk tanpa pemisah juga tetap tampil.
        assertEquals("?userpin_count=3", ServerSecurity.redactQueryForLog("?userpin_count=3"))
        assertEquals("?dbpass_count=3", ServerSecurity.redactQueryForLog("?dbpass_count=3"))
        assertEquals("?userpassword_count=3", ServerSecurity.redactQueryForLog("?userpassword_count=3"))
        assertEquals("?adminpassword_count=3", ServerSecurity.redactQueryForLog("?adminpassword_count=3"))
        assertEquals("?accesstoken_count=3", ServerSecurity.redactQueryForLog("?accesstoken_count=3"))
        assertEquals("?userpin_counts=3", ServerSecurity.redactQueryForLog("?userpin_counts=3"))
        assertEquals("?userpin_size=3", ServerSecurity.redactQueryForLog("?userpin_size=3"))
        assertEquals("?userpin_length=6", ServerSecurity.redactQueryForLog("?userpin_length=6"))
        assertEquals("?userpin%5Fcount=3", ServerSecurity.redactQueryForLog("?userpin%5Fcount=3"))
        assertEquals("?USERPIN_COUNT=3", ServerSecurity.redactQueryForLog("?USERPIN_COUNT=3"))
        assertEquals("?userpincount=3", ServerSecurity.redactQueryForLog("?userpincount=3"))
        assertEquals("?dbpassCount=3", ServerSecurity.redactQueryForLog("?dbpassCount=3"))
        // Sufiks hitung BUKAN segmen terakhir / bukan segmen
        // langsung sesudah nama fused: tetap tersamar (sama
        // seperti `session_count_total` di cabang komponen).
        assertEquals("?userpin_count_total=<redacted>", ServerSecurity.redactQueryForLog("?userpin_count_total=3"))
        assertEquals("?userpin_hash_count=<redacted>", ServerSecurity.redactQueryForLog("?userpin_hash_count=abc"))
        assertEquals("?userpin_count_hash=<redacted>", ServerSecurity.redactQueryForLog("?userpin_count_hash=abc"))
        // Kontrol lama tak berubah.
        assertEquals("?mysecret_key=<redacted>", ServerSecurity.redactQueryForLog("?mysecret_key=abc"))
        assertEquals("?mytoken=abc", ServerSecurity.redactQueryForLog("?mytoken=abc"))
        assertEquals("?bypass=abc", ServerSecurity.redactQueryForLog("?bypass=abc"))
        assertEquals("?compass=abc", ServerSecurity.redactQueryForLog("?compass=abc"))
    }

    @Test
    fun redactQuery_sufiksCamelFused2135Disamarkan_kataHitungTampil() {
        // Issue #2135 (residu #2113): sufiks camelCase pada nama
        // fused huruf kecil (`userpinHash`, `userpasswordHash`,
        // `adminpasswordSalt`, `dbpassValue`, `bottokenHash`,
        // `authkeyValue`, `sessionidHash`, `userpassphraseHash`,
        // `accesstokenHash`, `apikeyHash`) dulu lolos mentah —
        // LOG_SECRET_RE menuntut pemisah sesudah nama fused, dan
        // LOG_SECRET_CAMEL_RE hanya mengenal kata kunci di awal
        // nama atau berhuruf kapital. Cabang kelima di pola camel
        // kini menutup daftar nama fused yang sama persis + huruf
        // kapital berikut. Nilai harapan dibuktikan port Python 1:1
        // dari kedua regex (10 contoh issue + 48 nama fused x
        // sufiks Hash/Value/Salt = 144 kasus tersamar; penjaga
        // hitung + kontrol jinak tetap benar).
        assertEquals("?userpinHash=<redacted>", ServerSecurity.redactQueryForLog("?userpinHash=abc123"))
        assertEquals("?userpasswordHash=<redacted>", ServerSecurity.redactQueryForLog("?userpasswordHash=abc123"))
        assertEquals("?adminpasswordSalt=<redacted>", ServerSecurity.redactQueryForLog("?adminpasswordSalt=abc"))
        assertEquals("?dbpassValue=<redacted>", ServerSecurity.redactQueryForLog("?dbpassValue=abc"))
        assertEquals("?bottokenHash=<redacted>", ServerSecurity.redactQueryForLog("?bottokenHash=abc"))
        assertEquals("?authkeyValue=<redacted>", ServerSecurity.redactQueryForLog("?authkeyValue=abc"))
        assertEquals("?sessionidHash=<redacted>", ServerSecurity.redactQueryForLog("?sessionidHash=abc"))
        assertEquals("?userpassphraseHash=<redacted>", ServerSecurity.redactQueryForLog("?userpassphraseHash=abc"))
        assertEquals("?accesstokenHash=<redacted>", ServerSecurity.redactQueryForLog("?accesstokenHash=abc"))
        assertEquals("?apikeyHash=<redacted>", ServerSecurity.redactQueryForLog("?apikeyHash=abc"))
        // Sistematis: seluruh daftar nama fused x sufiks camelCase.
        val fused = listOf(
            "authorization", "sessionid", "authtoken", "accesstoken",
            "refreshtoken", "apikey", "clientsecret", "appsecret",
            "apisecret", "consumersecret", "adminpwd", "loginpwd",
            "rootpwd", "userpasswd", "dbpasswd", "userpasscode",
            "mypassword", "dbpassword", "oldpassword", "newpassword",
            "userpass", "masterpass", "adminpass", "userotp", "adminotp",
            "userotpcode", "userpassphrase", "mysecret", "usersecret",
            "tokensecret", "webhooksecret", "signingsecret", "myapisecret",
            "myaccesstoken", "mysessionid", "myaccesskey", "authkey",
            "privatekey", "secretkey", "awssecretkey", "apitoken",
            "myapitoken", "bottoken", "userpin", "adminpin", "dbpass",
            "userpassword", "adminpassword"
        )
        assertEquals(48, fused.size)
        for (name in fused) {
            for (suffix in listOf("Hash", "Value", "Salt")) {
                assertEquals(
                    "?$name$suffix=<redacted>",
                    ServerSecurity.redactQueryForLog("?$name$suffix=abc123")
                )
            }
        }
        // Skenario pemicu issue: URL unduhan + parameter di tengah.
        assertEquals(
            "https://cdn.example.com/f.mp4?userpinHash=<redacted>",
            ServerSecurity.redactUrlForLog("https://cdn.example.com/f.mp4?userpinHash=abc123")
        )
        assertEquals(
            "https://cdn.example.com/f.mp4?dbpassValue=<redacted>",
            ServerSecurity.redactUrlForLog("https://cdn.example.com/f.mp4?dbpassValue=abc")
        )
        assertEquals(
            "?a=1&userpinHash=<redacted>&b=2",
            ServerSecurity.redactQueryForLog("?a=1&userpinHash=abc&b=2")
        )
        // Penjaga hitung #2044/#2068: nama fused + sufiks hitung
        // TETAP TAMPIL, termasuk sufiks hitung sesudah sufiks
        // camelCase (`userpinHashCount`, seperti `passcodeHashCount`
        // di cabang camel lama) — penjaga nama-utuh yang sama.
        assertEquals("?userpinCount=3", ServerSecurity.redactQueryForLog("?userpinCount=3"))
        assertEquals("?adminpasswordCount=3", ServerSecurity.redactQueryForLog("?adminpasswordCount=3"))
        assertEquals("?dbpassCount=3", ServerSecurity.redactQueryForLog("?dbpassCount=3"))
        assertEquals("?userpincount=3", ServerSecurity.redactQueryForLog("?userpincount=3"))
        assertEquals("?userpinHashCount=3", ServerSecurity.redactQueryForLog("?userpinHashCount=3"))
        assertEquals("?passcodeHashCount=3", ServerSecurity.redactQueryForLog("?passcodeHashCount=3"))
        // Kontrol: daftar eksplisit menjaga `mytokenValue` tetap
        // tampil (`mytoken` tak ada di daftar nama fused), dan
        // pengecualian yang sudah tertutup tetap tersamar.
        assertEquals("?mytoken=abc", ServerSecurity.redactQueryForLog("?mytoken=abc"))
        assertEquals("?mytokenValue=abc", ServerSecurity.redactQueryForLog("?mytokenValue=abc"))
        assertEquals("?bypass=abc", ServerSecurity.redactQueryForLog("?bypass=abc"))
        assertEquals("?compass=abc", ServerSecurity.redactQueryForLog("?compass=abc"))
        assertEquals("?userotpCode=<redacted>", ServerSecurity.redactQueryForLog("?userotpCode=abc123"))
        assertEquals("?mysecretKey=<redacted>", ServerSecurity.redactQueryForLog("?mysecretKey=abc123"))
    }

    @Test
    fun redactQuery_fusedBaru2171Disamarkan_kataHitungTampil() {
        // Issue #2171 (susulan #2085): ke-28 nama fused yang
        // dibuktikan lolos oleh port Python 1:1 kini tersamar —
        // sebelumnya semuanya lolos mentah. Daftar masuk KEDUA pola
        // (LOG_SECRET_RE + cabang kelima LOG_SECRET_CAMEL_RE)
        // supaya invarian "daftar yang SAMA persis" dari #2135
        // tetap berlaku: bentuk bersufiks camelCase-nya pun tertutup.
        val fused = listOf(
            "userapikey", "usertoken", "admintoken", "useraccesstoken",
            "adminapikey", "dbapikey", "userauthtoken", "usersessionid",
            "sessiontoken", "myapikey", "idtoken", "clientapikey",
            "appapikey", "serviceapikey", "authsecret", "apisecretkey",
            "usertotp", "adminkey", "userkey", "dbtoken",
            "userapisecret", "webhookkey", "signingkey", "adminsecret",
            "usersecretcode", "tokenkey", "apikeyid", "userpassword2"
        )
        assertEquals(28, fused.size)
        for (name in fused) {
            assertEquals(
                "?$name=<redacted>",
                ServerSecurity.redactQueryForLog("?$name=RAHASIA")
            )
            // Bentuk bersufiks segmen (#2113) + sufiks camelCase (#2135).
            assertEquals(
                "?${name}_hash=<redacted>",
                ServerSecurity.redactQueryForLog("?${name}_hash=abc123")
            )
            assertEquals(
                "?${name}Hash=<redacted>",
                ServerSecurity.redactQueryForLog("?${name}Hash=abc123")
            )
        }
        // Ejaan kapital di issue (`userTotp`) tertutup IGNORE_CASE.
        assertEquals("?userTotp=<redacted>", ServerSecurity.redactQueryForLog("?userTotp=123456"))
        assertEquals("?USERAPIKEY=<redacted>", ServerSecurity.redactQueryForLog("?USERAPIKEY=SECRET123"))
        // Skenario pemicu issue: URL unduhan + parameter di tengah.
        assertEquals(
            "https://cdn.example.com/f.mp4?userapikey=<redacted>",
            ServerSecurity.redactUrlForLog("https://cdn.example.com/f.mp4?userapikey=RAHASIA")
        )
        assertEquals(
            "?a=1&dbtoken=<redacted>&b=2",
            ServerSecurity.redactQueryForLog("?a=1&dbtoken=SECRET123&b=2")
        )
        // Penjaga hitung #2044/#2068 + kontrol jinak tak berubah.
        assertEquals("?userapikey_count=3", ServerSecurity.redactQueryForLog("?userapikey_count=3"))
        assertEquals("?userapikeycount=3", ServerSecurity.redactQueryForLog("?userapikeycount=3"))
        assertEquals("?dbtokenCount=3", ServerSecurity.redactQueryForLog("?dbtokenCount=3"))
        assertEquals("?userapikeyHashCount=3", ServerSecurity.redactQueryForLog("?userapikeyHashCount=3"))
        assertEquals("?mytoken=abc", ServerSecurity.redactQueryForLog("?mytoken=abc"))
        assertEquals("?mytokenValue=abc", ServerSecurity.redactQueryForLog("?mytokenValue=abc"))
        assertEquals("?bypass=abc", ServerSecurity.redactQueryForLog("?bypass=abc"))
        assertEquals("?compass=abc", ServerSecurity.redactQueryForLog("?compass=abc"))
    }

    @Test
    fun redactQuery_fusedBaru2206Disamarkan_kataHitungTampil() {
        // Issue #2206 (batch lanjutan #2171): 7 jamak kata kunci,
        // 14 keluarga kode, dan 75 nama fused (+ 5 ID sesi) yang
        // dibuktikan lolos oleh port Python 1:1 kini tersamar —
        // sebelumnya semuanya lolos mentah. Daftar fused masuk
        // KEDUA pola (LOG_SECRET_RE + cabang kelima
        // LOG_SECRET_CAMEL_RE) supaya invarian "daftar yang SAMA
        // persis" dari #2135 tetap berlaku.
        val jamak = listOf(
            "credentials", "secrets", "passwords", "pins", "keys",
            "nonces", "sessions"
        )
        val kode = listOf(
            "totp", "pincode", "authcode", "accesscode", "verifycode",
            "verificationcode", "verification_code",
            "verificationtoken", "verifytoken", "recoverycode",
            "backupcode", "backupcodes", "smscode", "emailcode"
        )
        val fused = listOf(
            "masterkey", "servicekey", "clientkey", "serverkey",
            "rootkey", "sessionkey", "consumerkey", "encryptionkey",
            "encryptkey", "newpass", "oldpass", "confirmpass",
            "changepass", "loginpass", "loginpassword", "serverpass",
            "serverpassword", "rootpass", "rootpassword",
            "clientpassword", "webhookpassword", "webhooktoken",
            "logintoken", "clienttoken", "apptoken", "appkey",
            "oauthtoken", "oauthsecret", "securetoken", "securekey",
            "privatetoken", "slacktoken", "botapikey", "sessionsecret",
            "refreshsecret", "accesssecret", "hmacsecret", "hmackey",
            "signkey", "masterpwd", "dbpwd", "dbsecret", "mysecretkey",
            "clientsecretkey", "password1", "password2",
            "confirmpassword", "userpassword3", "apikey2",
            "admintoken2", "accesstoken2", "otpcode2", "passcode2",
            "userpwd2", "loginpwd2", "dbpass2", "dbpassword2",
            "userpasswd2", "passphrase2", "adminpassphrase", "tokenid",
            "keyid", "secretid", "secrettoken", "bearertoken",
            "jwttoken", "jwtsecret", "privateapikey", "accesstokenid",
            "refreshtokenid", "jsessionid", "phpsessid",
            "aspsessionid", "csrftoken", "xsrftoken"
        )
        assertEquals(7, jamak.size)
        assertEquals(14, kode.size)
        assertEquals(75, fused.size)
        for (name in jamak + kode + fused) {
            assertEquals(
                "?$name=<redacted>",
                ServerSecurity.redactQueryForLog("?$name=RAHASIA")
            )
            // Bentuk bersufiks segmen (#2113) + sufiks camelCase (#2135).
            assertEquals(
                "?${name}_hash=<redacted>",
                ServerSecurity.redactQueryForLog("?${name}_hash=abc123")
            )
            assertEquals(
                "?${name}Hash=<redacted>",
                ServerSecurity.redactQueryForLog("?${name}Hash=abc123")
            )
            // Penjaga hitung #2044/#2068 — `count` dibebaskan
            // sebagai segmen LANGSUNG sesudah kata kunci. Sejak
            // `code` menjadi kata kunci komponen (issue #2567),
            // `verification_code_count` terbaca awalan
            // `verification_` + `code_count` sehingga hitungnya
            // tampil sejajar `code_count`/`access_code_count`;
            // bentuk `verification_codeCount` tetap tersamar
            // karena `Count` menempel tanpa pemisah segmen.
            if (name == "verification_code") {
                assertEquals(
                    "?verification_code_count=3",
                    ServerSecurity.redactQueryForLog("?verification_code_count=3")
                )
                assertEquals(
                    "?verification_codeCount=<redacted>",
                    ServerSecurity.redactQueryForLog("?verification_codeCount=3")
                )
            } else {
                assertEquals(
                    "?${name}_count=3",
                    ServerSecurity.redactQueryForLog("?${name}_count=3")
                )
                assertEquals(
                    "?${name}Count=3",
                    ServerSecurity.redactQueryForLog("?${name}Count=3")
                )
            }
        }
        // Skenario pemicu issue: nama field standar form registrasi.
        assertEquals(
            "?password2=<redacted>",
            ServerSecurity.redactQueryForLog("?password2=AbC123xYzQ9")
        )
        assertEquals(
            "https://cdn.example.com/f.mp4?masterkey=<redacted>",
            ServerSecurity.redactUrlForLog("https://cdn.example.com/f.mp4?masterkey=RAHASIA")
        )
        assertEquals(
            "?a=1&jsessionid=<redacted>&b=2",
            ServerSecurity.redactQueryForLog("?a=1&jsessionid=SECRET123&b=2")
        )
        // Bentuk camelCase keluarga kode + ejaan kapital issue.
        assertEquals("?userTotp=<redacted>", ServerSecurity.redactQueryForLog("?userTotp=123456"))
        assertEquals("?totpValue=<redacted>", ServerSecurity.redactQueryForLog("?totpValue=123456"))
        assertEquals("?verificationCode=<redacted>", ServerSecurity.redactQueryForLog("?verificationCode=123456"))
        assertEquals("?USERPASSWORD2=<redacted>", ServerSecurity.redactQueryForLog("?USERPASSWORD2=SECRET123"))
        // Kontrol jinak tak berubah (sengaja tampil).
        assertEquals("?mytoken=abc", ServerSecurity.redactQueryForLog("?mytoken=abc"))
        assertEquals("?mytokenValue=abc", ServerSecurity.redactQueryForLog("?mytokenValue=abc"))
        assertEquals("?client_id=abc", ServerSecurity.redactQueryForLog("?client_id=abc"))
        assertEquals("?clientid=abc", ServerSecurity.redactQueryForLog("?clientid=abc"))
        assertEquals("?publickey=abc", ServerSecurity.redactQueryForLog("?publickey=abc"))
        assertEquals("?userapi=abc", ServerSecurity.redactQueryForLog("?userapi=abc"))
        // Issue #2238: `secret2` dulu tampil, kini tersamar — generalisasi
        // sufiks digit sistematis menutup batang kunci + digit apa pun
        // (dulu inkonsisten: `password2` tersamar, `secret2` tampil).
        assertEquals("?secret2=<redacted>", ServerSecurity.redactQueryForLog("?secret2=abc"))
        assertEquals("?bypass=abc", ServerSecurity.redactQueryForLog("?bypass=abc"))
        assertEquals("?compass=abc", ServerSecurity.redactQueryForLog("?compass=abc"))
    }

    @Test
    fun redactQuery_sufiksDigitValueHash2238Disamarkan_kataHitungTampil() {
        // Issue #2238: tiga pola sistematis yang dibuktikan lolos oleh
        // port Python 1:1 — (a) sufiks digit sesudah batang kunci,
        // (b) sufiks value/hash huruf kecil sesudah batang kunci,
        // (c) sembilan nama fused lain — kini ditutup generalisasi,
        // bukan daftar satu-per-satu untuk (a)/(b).
        val digit = listOf(
            "authtoken2", "sessiontoken2", "refreshtoken2", "accesstoken3",
            "clientkey2", "serverkey2", "secretkey2", "privatekey2", "userkey2",
            "adminkey2", "tokenid2", "keyid2", "secretid2", "apikey3", "password3",
            "otpcode3", "passcode3", "userpwd3", "dbpass3"
        )
        val valueHash = listOf(
            "tokenvalue", "secretvalue", "keyvalue", "passwordvalue", "apikeyvalue",
            "accesstokenvalue", "sessionvalue", "otpvalue", "passvalue", "passwordhash",
            "passhash", "tokenhash", "keyhash", "secrethash", "authvalue", "authhash",
            "pinvalue", "pinhash", "totpvalue", "mysecretvalue", "userpasswordvalue",
            "dbpasswordvalue"
        )
        val fusedBaru = listOf(
            "mykey", "thekey", "devicekey", "accountkey", "paymentkey", "stripekey",
            "githubtoken", "gitlabtoken", "bearer"
        )
        assertEquals(19, digit.size)
        assertEquals(22, valueHash.size)
        assertEquals(9, fusedBaru.size)
        for (name in digit + valueHash + fusedBaru) {
            assertEquals(
                "?$name=<redacted>&ok=1",
                ServerSecurity.redactQueryForLog("?$name=VALOR123456&ok=1")
            )
        }
        // Generalisasi melampaui daftar issue: digit berapa pun,
        // kombinasi digit + value/hash, dan digit di belakangnya.
        for (name in listOf(
            "token2", "key9", "secret99", "auth0", "authtoken10", "password123",
            "apikey2value", "token2value", "token2hash", "keyvalue2", "tokenhash9",
            "mykey2", "githubtokenvalue", "bearer2", "stripekey9", "tokenvalue2",
            "passwordhash123", "sessiontoken2value", "userkey2hash", "dbpass3value"
        )) {
            assertEquals(
                "?$name=<redacted>&ok=1",
                ServerSecurity.redactQueryForLog("?$name=VALOR123456&ok=1")
            )
        }
        // Bentuk camelCase fused+digit pun tertutup (cabang kelima).
        assertEquals("?authtoken2Value=<redacted>", ServerSecurity.redactQueryForLog("?authtoken2Value=abc123"))
        assertEquals("?apikey3Hash=<redacted>", ServerSecurity.redactQueryForLog("?apikey3Hash=abc123"))
        assertEquals("?token2Value=<redacted>", ServerSecurity.redactQueryForLog("?token2Value=abc123"))
        // Skenario pemicu issue: URL unduhan ber-`?authtoken2=`.
        assertEquals(
            "https://h/x?authtoken2=<redacted>&ok=1",
            ServerSecurity.redactUrlForLog("https://h/x?authtoken2=RAHASIA&ok=1")
        )
        // Penjaga hitung tetap tampil — termasuk dengan sufiks baru.
        for (name in listOf(
            "userpin_count", "dbpass_count", "password_count", "apikey_count",
            "token_count", "session_count", "password2_count", "apikey2_" + "count",
            "tokenvalue_count", "tokenvalue2_count", "token2_count",
            "userpassword_count"
        )) {
            assertEquals("?$name=3", ServerSecurity.redactQueryForLog("?$name=3"))
        }
        assertEquals("?userpinCount=3", ServerSecurity.redactQueryForLog("?userpinCount=3"))
        assertEquals("?tokenCount=3", ServerSecurity.redactQueryForLog("?tokenCount=3"))
        assertEquals("?token2Count=3", ServerSecurity.redactQueryForLog("?token2Count=3"))
        assertEquals("?userpin2Count=3", ServerSecurity.redactQueryForLog("?userpin2Count=3"))
        // Kontrol jinak tak berubah (sengaja tampil).
        assertEquals("?mytoken=abc", ServerSecurity.redactQueryForLog("?mytoken=abc"))
        assertEquals("?mytokenValue=abc", ServerSecurity.redactQueryForLog("?mytokenValue=abc"))
        assertEquals("?mytoken2=abc", ServerSecurity.redactQueryForLog("?mytoken2=abc"))
        assertEquals("?mytoken2Value=abc", ServerSecurity.redactQueryForLog("?mytoken2Value=abc"))
        assertEquals("?client_id=abc", ServerSecurity.redactQueryForLog("?client_id=abc"))
        assertEquals("?clientid=abc", ServerSecurity.redactQueryForLog("?clientid=abc"))
        assertEquals("?publickey=abc", ServerSecurity.redactQueryForLog("?publickey=abc"))
        assertEquals("?userapi=abc", ServerSecurity.redactQueryForLog("?userapi=abc"))
        assertEquals("?2fa=abc", ServerSecurity.redactQueryForLog("?2fa=abc"))
        assertEquals("?twofactor=abc", ServerSecurity.redactQueryForLog("?twofactor=abc"))
    }

    @Test
    fun redactQuery_sufiksCamelApikey2172Disamarkan_kataHitungTampil() {
        // Issue #2172: sufiks camelCase `Apikey` (A kapital, k kecil)
        // bukan kata kunci cabang 1/2, dan `APIKey` gagal karena
        // prefiks cabang 1 wajib berakhir huruf kecil/digit sebelum
        // `Key` — keenam nama bukti issue dulu lolos mentah. Keduanya
        // kini kata kunci cabang pertama, jadi awalan bebas + ejaan
        // itu ikut tertutup (bukan hanya keenam nama issue).
        for (name in listOf(
            "userApikey", "myApikey", "adminApikey",
            "userAPIKey", "myAPIKey", "adminAPIKey"
        )) {
            assertEquals(
                "?$name=<redacted>",
                ServerSecurity.redactQueryForLog("?$name=SECRET123")
            )
        }
        // Generalisasi: awalan bebas + `Apikey`/`APIKey`, termasuk
        // sufiks sesudahnya.
        assertEquals("?xApikey=<redacted>", ServerSecurity.redactQueryForLog("?xApikey=abc123"))
        assertEquals("?clientApikey=<redacted>", ServerSecurity.redactQueryForLog("?clientApikey=abc123"))
        assertEquals("?customAPIKey=<redacted>", ServerSecurity.redactQueryForLog("?customAPIKey=abc123"))
        assertEquals("?userAPIKeyHash=<redacted>", ServerSecurity.redactQueryForLog("?userAPIKeyHash=abc123"))
        assertEquals("?userApikeyHash=<redacted>", ServerSecurity.redactQueryForLog("?userApikeyHash=abc123"))
        // Skenario pemicu issue: URL unduhan ber-`?userAPIKey=`.
        assertEquals(
            "https://cdn.example.com/f.mp4?userAPIKey=<redacted>",
            ServerSecurity.redactUrlForLog("https://cdn.example.com/f.mp4?userAPIKey=RAHASIA")
        )
        // Kontrol yang sudah tersamar sebelumnya tetap tersamar.
        assertEquals("?userApiKey=<redacted>", ServerSecurity.redactQueryForLog("?userApiKey=abc123"))
        assertEquals("?apiKey=<redacted>", ServerSecurity.redactQueryForLog("?apiKey=abc123"))
        assertEquals("?APIKey=<redacted>", ServerSecurity.redactQueryForLog("?APIKey=abc123"))
        assertEquals("?userApiToken=<redacted>", ServerSecurity.redactQueryForLog("?userApiToken=abc123"))
        // Penjaga hitung + nama sah tetap tampil.
        assertEquals("?userApikeyCount=3", ServerSecurity.redactQueryForLog("?userApikeyCount=3"))
        assertEquals("?userAPIKeyCount=3", ServerSecurity.redactQueryForLog("?userAPIKeyCount=3"))
        assertEquals("?apiKeyCount=3", ServerSecurity.redactQueryForLog("?apiKeyCount=3"))
        assertEquals("?mytoken=abc", ServerSecurity.redactQueryForLog("?mytoken=abc"))
        assertEquals("?mytokenValue=abc", ServerSecurity.redactQueryForLog("?mytokenValue=abc"))
    }

    @Test
    fun redactQuery_kataHitungLamaTampil_rahasiaTetapDisamarkan() {
        // Issue #2044 (residu #1997 di lapisan runtime): ketujuh
        // bentuk bukti issue kini tampil, bukan tersamar.
        assertEquals("?sessionCount=5", ServerSecurity.redactQueryForLog("?sessionCount=5"))
        assertEquals("?authCount=3", ServerSecurity.redactQueryForLog("?authCount=3"))
        assertEquals("?sessionSize=10", ServerSecurity.redactQueryForLog("?sessionSize=10"))
        assertEquals("?authLength=8", ServerSecurity.redactQueryForLog("?authLength=8"))
        assertEquals("?session_count=5", ServerSecurity.redactQueryForLog("?session_count=5"))
        assertEquals("?tokenCount=2", ServerSecurity.redactQueryForLog("?tokenCount=2"))
        assertEquals("?pinCount=1", ServerSecurity.redactQueryForLog("?pinCount=1"))
        // Saudara bentuk: kapital, konstanta, jamak, pemisah lain,
        // pemisah terenkode, awalan segmen, dan kata kunci lain.
        assertEquals("?secretCount=4", ServerSecurity.redactQueryForLog("?secretCount=4"))
        assertEquals("?SessionCount=5", ServerSecurity.redactQueryForLog("?SessionCount=5"))
        assertEquals("?TokenCount=2", ServerSecurity.redactQueryForLog("?TokenCount=2"))
        assertEquals("?SESSION_COUNT=5", ServerSecurity.redactQueryForLog("?SESSION_COUNT=5"))
        assertEquals("?sessionCounts=5", ServerSecurity.redactQueryForLog("?sessionCounts=5"))
        assertEquals("?pinSize=3", ServerSecurity.redactQueryForLog("?pinSize=3"))
        assertEquals("?secretLength=9", ServerSecurity.redactQueryForLog("?secretLength=9"))
        assertEquals("?session-count=5", ServerSecurity.redactQueryForLog("?session-count=5"))
        assertEquals("?session.count=5", ServerSecurity.redactQueryForLog("?session.count=5"))
        assertEquals("?session%5Fcount=5", ServerSecurity.redactQueryForLog("?session%5Fcount=5"))
        assertEquals("?user_session_count=5", ServerSecurity.redactQueryForLog("?user_session_count=5"))
        assertEquals("?pass_count=3", ServerSecurity.redactQueryForLog("?pass_count=3"))
        assertEquals("?otp_count=3", ServerSecurity.redactQueryForLog("?otp_count=3"))
        assertEquals("?mySessionCount=5", ServerSecurity.redactQueryForLog("?mySessionCount=5"))
        assertEquals(
            "?a=1&sessionCount=5&b=2",
            ServerSecurity.redactQueryForLog("?a=1&sessionCount=5&b=2")
        )
        // Penjaga regresi: rahasia sah tetap tersamar — kata kunci
        // polos, bentuk camelCase rahasia, dan nama yang hanya
        // MENGANDUNG sufiks hitung tanpa menjadi sufiks eksak.
        assertEquals("?session=<redacted>", ServerSecurity.redactQueryForLog("?session=zzz999"))
        assertEquals("?token=<redacted>", ServerSecurity.redactQueryForLog("?token=abc"))
        assertEquals("?sessionSecret=<redacted>", ServerSecurity.redactQueryForLog("?sessionSecret=xyz"))
        assertEquals("?sessionId=<redacted>", ServerSecurity.redactQueryForLog("?sessionId=abc"))
        assertEquals("?tokenValue=<redacted>", ServerSecurity.redactQueryForLog("?tokenValue=abc"))
        assertEquals("?authHeader=<redacted>", ServerSecurity.redactQueryForLog("?authHeader=xyz"))
        assertEquals("?sessionCounter=<redacted>", ServerSecurity.redactQueryForLog("?sessionCounter=5"))
        assertEquals("?sessionCountdown=<redacted>", ServerSecurity.redactQueryForLog("?sessionCountdown=5"))
        // Batas penjaga: sufiks hitung hanya dibebaskan sebagai
        // segmen TERAKHIR — segmen sesudah hitung bisa membawa
        // rahasia, jadi keduanya tetap tersamar (sejalan dengan
        // penjaga camelCase #2032 yang juga mensyaratkan `=`).
        assertEquals(
            "?session_count_total=<redacted>",
            ServerSecurity.redactQueryForLog("?session_count_total=5")
        )
        assertEquals(
            "?sessionCountTotal=<redacted>",
            ServerSecurity.redactQueryForLog("?sessionCountTotal=5")
        )
    }

    @Test
    fun isStateChangeAllowed_postWajibHeaderKhusus() {
        assertTrue(ServerSecurity.isStateChangeAllowed("GET", "/api/downloads", null))
        assertTrue(ServerSecurity.isStateChangeAllowed("POST", "/api/login", null))
        assertTrue(ServerSecurity.isStateChangeAllowed("post", "/api/action", "XMLHttpRequest"))
        assertFalse(ServerSecurity.isStateChangeAllowed("POST", "/api/action", null))
        assertFalse(ServerSecurity.isStateChangeAllowed("POST", "/api/upload", "form-data"))
    }

    @Test
    fun isHostHeaderAllowed_antiDnsRebinding() {
        // Nilai harapan dibuktikan port Python 1:1 (issue #2266).
        for (h in listOf(
            "192.168.1.5:8080", "127.0.0.1", "[::1]:8080", "localhost:8080",
            "tasirin.local", "phone.lan:8080", "myphone", "x.home.arpa",
            "[::ffff:192.168.1.1]:8080"
        )) assertTrue(h, ServerSecurity.isHostHeaderAllowed(h))
        for (h in listOf(
            "evil.example.com", "evil.com:8080", "192.168.1.999", "010.0.0.1",
            "", "evil.local.evil.com", "a b", "user@192.168.1.1",
            "192.168.1.1:99999", "x.arpa"
        )) assertFalse(h, ServerSecurity.isHostHeaderAllowed(h))
        assertFalse(ServerSecurity.isHostHeaderAllowed(null))
    }

    @Test
    fun fastVarian_setaraKlasik_rootCanonicalSekali() {
        val r = root()
        val dalam = File(r, "sub/file.txt").absolutePath
        val luar = File(tmp.root, "lain.txt").absolutePath
        val roots = listOf(r)
        val canonical = ServerSecurity.canonicalRootPaths(roots)
        // Wrapper isPathAllowed/isBrowseableAncestor dihapus pada issue
        // #1017 (tak pernah dipanggil produksi); uji semantiknya kini
        // langsung atas varian Fast di test-test khusus di bawah.
        assertEquals(
            ServerSecurity.isRemoteDestinationAllowed("f:$dalam", roots),
            ServerSecurity.isRemoteDestinationAllowedFast("f:$dalam", canonical)
        )
        assertTrue(ServerSecurity.isPathAllowedFast(dalam, canonical))
        assertFalse(ServerSecurity.isPathAllowedFast(luar, canonical))
        // Cabang MediaStore (tanpa sentuh filesystem): segmen buruk ditolak.
        // Wrapper List<File> dihapus pada issue #1387; yang diuji kini
        // konsistensi jalur canonicalisasi Fast itu sendiri.
        assertEquals(
            ServerSecurity.isMediaStorePathAllowedFast(
                "Download/x.mp4", ServerSecurity.canonicalRootPaths(roots), false
            ),
            ServerSecurity.isMediaStorePathAllowedFast("Download/x.mp4", canonical, false)
        )
        assertFalse(ServerSecurity.isMediaStorePathAllowedFast("a/../b", canonical, false))
        assertFalse(ServerSecurity.isMediaStorePathAllowedFast("a//b", canonical, false))
        assertEquals(
            ServerSecurity.isRemoteDestinationAllowed("m:Download/x.mp4", roots),
            ServerSecurity.isRemoteDestinationAllowedFast("m:Download/x.mp4", canonical)
        )
        assertFalse(ServerSecurity.isRemoteDestinationAllowedFast("m:a/../b", canonical))
    }

    @Test
    fun isUserFolderPathAllowed_batasAdmission() {
        // Sah: satu segmen nama (atau lebih) di bawah akar volume primer.
        assertTrue(ServerSecurity.isUserFolderPathAllowed("/storage/emulated/0/Download"))
        assertTrue(ServerSecurity.isUserFolderPathAllowed("/storage/emulated/0/Download/Video"))
        assertTrue(ServerSecurity.isUserFolderPathAllowed("/storage/emulated/0/DCIM/Camera"))
        // Sah: volume sekunder (SD/USB-OTG) dengan segmen nama.
        assertTrue(ServerSecurity.isUserFolderPathAllowed("/storage/1234-ABCD/Movies"))
        assertTrue(ServerSecurity.isUserFolderPathAllowed("/storage/1234-ABCD/Movies/Action"))
        // Ditolak: akar filesystem / di luar penyimpanan bersama.
        assertFalse(ServerSecurity.isUserFolderPathAllowed("/"))
        assertFalse(ServerSecurity.isUserFolderPathAllowed("/data"))
        assertFalse(ServerSecurity.isUserFolderPathAllowed("/data/data/com.example"))
        assertFalse(ServerSecurity.isUserFolderPathAllowed("/system"))
        assertFalse(ServerSecurity.isUserFolderPathAllowed(""))
        assertFalse(ServerSecurity.isUserFolderPathAllowed("   "))
        // Ditolak: akar penyimpanan bersama / akar volume utuh.
        assertFalse(ServerSecurity.isUserFolderPathAllowed("/storage"))
        assertFalse(ServerSecurity.isUserFolderPathAllowed("/storage/emulated"))
        assertFalse(ServerSecurity.isUserFolderPathAllowed("/storage/emulated/0"))
        assertFalse(ServerSecurity.isUserFolderPathAllowed("/storage/1234-ABCD"))
        // Ditolak: subtree Android (data privat aplikasi lain).
        assertFalse(ServerSecurity.isUserFolderPathAllowed("/storage/emulated/0/Android"))
        assertFalse(ServerSecurity.isUserFolderPathAllowed("/storage/emulated/0/Android/data"))
        assertFalse(ServerSecurity.isUserFolderPathAllowed("/storage/emulated/0/Android/data/com.example"))
        assertFalse(ServerSecurity.isUserFolderPathAllowed("/storage/1234-ABCD/Android/obb"))
        // Issue #2973: volume FAT/exFAT tak peka kapital, jadi
        // ejaan kapital apa pun adalah subtree Android yang sama.
        assertFalse(ServerSecurity.isUserFolderPathAllowed("/storage/emulated/0/android"))
        assertFalse(ServerSecurity.isUserFolderPathAllowed("/storage/emulated/0/ANDROID/data"))
        assertFalse(ServerSecurity.isUserFolderPathAllowed("/storage/1234-ABCD/android/data/com.other/files"))
        assertFalse(ServerSecurity.isUserFolderPathAllowed("/storage/EMULATED/10/Download"))
    }

    @Test
    fun userFolderRejectionReason_menyebutSebab_issue1971() {
        // Lolos admission -> tanpa sebab.
        assertNull(ServerSecurity.userFolderRejectionReason("/storage/emulated/0/Download"))
        assertNull(ServerSecurity.userFolderRejectionReason("/storage/1234-ABCD/Movies"))
        assertNull(ServerSecurity.userFolderRejectionReason("/storage/emulated/0", true))
        assertNull(ServerSecurity.userFolderRejectionReason("/storage/1234-ABCD", true))
        // Akar volume tanpa akses penuh -> "pilih subfolder" (pesan lama, benar di sini).
        assertEquals(
            ServerSecurity.UserFolderRejection.VOLUME_ROOT,
            ServerSecurity.userFolderRejectionReason("/storage/emulated/0")
        )
        assertEquals(
            ServerSecurity.UserFolderRejection.VOLUME_ROOT,
            ServerSecurity.userFolderRejectionReason("/storage/1234-ABCD")
        )
        assertEquals(
            ServerSecurity.UserFolderRejection.VOLUME_ROOT,
            ServerSecurity.userFolderRejectionReason("/storage")
        )
        assertEquals(
            ServerSecurity.UserFolderRejection.VOLUME_ROOT,
            ServerSecurity.userFolderRejectionReason("/storage/emulated")
        )
        // Skenario harfiah issue: primary:Android/data -> Android, bukan "pilih subfolder".
        assertEquals(
            ServerSecurity.UserFolderRejection.ANDROID_FOLDER,
            ServerSecurity.userFolderRejectionReason("/storage/emulated/0/Android/data")
        )
        assertEquals(
            ServerSecurity.UserFolderRejection.ANDROID_FOLDER,
            ServerSecurity.userFolderRejectionReason("/storage/emulated/0/Android")
        )
        assertEquals(
            ServerSecurity.UserFolderRejection.ANDROID_FOLDER,
            ServerSecurity.userFolderRejectionReason("/storage/1234-ABCD/Android/obb")
        )
        // Android tetap ditolak walau akses penuh ada.
        assertEquals(
            ServerSecurity.UserFolderRejection.ANDROID_FOLDER,
            ServerSecurity.userFolderRejectionReason("/storage/emulated/0/Android/data", true)
        )
        // Di luar penyimpanan bersama.
        assertEquals(
            ServerSecurity.UserFolderRejection.OUTSIDE_STORAGE,
            ServerSecurity.userFolderRejectionReason("/")
        )
        assertEquals(
            ServerSecurity.UserFolderRejection.OUTSIDE_STORAGE,
            ServerSecurity.userFolderRejectionReason("/data/data/com.example")
        )
        assertEquals(
            ServerSecurity.UserFolderRejection.OUTSIDE_STORAGE,
            ServerSecurity.userFolderRejectionReason("/system")
        )
        // Path kosong/tak terbaca.
        assertEquals(
            ServerSecurity.UserFolderRejection.UNREADABLE,
            ServerSecurity.userFolderRejectionReason("")
        )
        assertEquals(
            ServerSecurity.UserFolderRejection.UNREADABLE,
            ServerSecurity.userFolderRejectionReason("   ")
        )
        // Sebab non-null tepat bila admission menolak (satu sumber kebenaran):
        // pesan dan keputusan tak boleh berpisah di path mana pun.
        val cases = listOf(
            "/storage/emulated/0/Download" to false,
            "/storage/emulated/0/Download/Video" to false,
            "/storage/emulated/0/DCIM/Camera" to false,
            "/storage/1234-ABCD/Movies" to false,
            "/storage/1234-ABCD/Movies/Action" to false,
            "/" to false,
            "/data" to false,
            "/data/data/com.example" to false,
            "/system" to false,
            "" to false,
            "   " to false,
            "/storage" to false,
            "/storage/emulated" to false,
            "/storage/emulated/0" to false,
            "/storage/emulated/0" to true,
            "/storage/1234-ABCD" to false,
            "/storage/1234-ABCD" to true,
            "/storage/emulated/0/Android" to false,
            "/storage/emulated/0/Android/data" to false,
            "/storage/emulated/0/Android/data/com.example" to true,
            "/storage/1234-ABCD/Android/obb" to false,
            "/storage/emulated/0/android" to false
        )
        for ((path, full) in cases) {
            assertEquals(
                "alasan vs admission berpisah untuk '$path' (fullAccess=$full)",
                ServerSecurity.isUserFolderPathAllowed(path, full),
                ServerSecurity.userFolderRejectionReason(path, full) == null
            )
        }
    }

    @Test
    fun isUserFolderPathAllowed_segmenDotDotMenipuCekTekstual_issue1905() {
        // Cek ini murni tekstual atas parameter bernama canonicalPath:
        // path mentah ber-".." lolos (segmen pertama Download), padahal
        // sesudah dikanonik ia keluar dari akar primer yang sah dan
        // ditolak. Karena itu pemilih WAJIB menormalkan dulu seperti
        // Simpan (normalizeFolderPaths); tes ini mengunci alasannya.
        val raw = "/storage/emulated/0/Download/../../Android"
        assertTrue(ServerSecurity.isUserFolderPathAllowed(raw))
        assertFalse(ServerSecurity.isUserFolderPathAllowed(VolumePaths.normalizeLexically(raw)))
    }

    @Test
    fun isUserFolderPathAllowed_akarVolumeDenganAksesPenuh() {
        // Akar volume utuh: hanya bila akses penuh (issue #1886).
        assertTrue(ServerSecurity.isUserFolderPathAllowed("/storage/emulated/0", true))
        assertTrue(ServerSecurity.isUserFolderPathAllowed("/storage/1234-ABCD", true))
        assertTrue(ServerSecurity.isUserFolderPathAllowed("/storage/6EC3-C749", true))
        // Tanpa akses penuh, gerbang lama tetap berlaku (fail-closed).
        assertFalse(ServerSecurity.isUserFolderPathAllowed("/storage/emulated/0", false))
        assertFalse(ServerSecurity.isUserFolderPathAllowed("/storage/1234-ABCD", false))
        assertFalse(ServerSecurity.isUserFolderPathAllowed("/storage/emulated/0"))
        assertFalse(ServerSecurity.isUserFolderPathAllowed("/storage/1234-ABCD"))
        // Subtree Android tetap ditolak walau akses penuh.
        assertFalse(ServerSecurity.isUserFolderPathAllowed("/storage/emulated/0/Android", true))
        assertFalse(ServerSecurity.isUserFolderPathAllowed("/storage/emulated/0/Android/data", true))
        assertFalse(ServerSecurity.isUserFolderPathAllowed("/storage/1234-ABCD/Android", true))
        assertFalse(ServerSecurity.isUserFolderPathAllowed("/storage/1234-ABCD/Android/obb", true))
        // Bukan akar volume: tetap ditolak walau akses penuh.
        assertFalse(ServerSecurity.isUserFolderPathAllowed("/storage", true))
        assertFalse(ServerSecurity.isUserFolderPathAllowed("/storage/emulated", true))
        assertFalse(ServerSecurity.isUserFolderPathAllowed("/", true))
        // Subfolder biasa tetap lolos dengan akses penuh.
        assertTrue(ServerSecurity.isUserFolderPathAllowed("/storage/emulated/0/Download", true))
        assertTrue(ServerSecurity.isUserFolderPathAllowed("/storage/1234-ABCD/Movies", true))
    }

    @Test
    fun serveExtraFolders_tanpaAksesPenuh_akarVolumeGugur_subfolderTetap() {
        // Issue #1887: akar volume yang tersimpan saat akses penuh aktif
        // hilang dari daftar serve begitu akses penuh mati — tanpa
        // menghapus baris tersimpan (fungsi ini hanya menyaring).
        val kept = ServerSecurity.serveExtraFolders(
            listOf(
                "/storage/emulated/0",
                "/storage/1234-ABCD",
                "/storage/emulated/0/Download",
                "/storage/1234-ABCD/Movies",
                "/storage/emulated/0/Android",
                "/storage/emulated/0/Android/data",
                "/data/data/com.example",
                "",
                "   "
            ),
            fullAccess = false
        ).map { it.absolutePath }
        assertEquals(
            listOf("/storage/emulated/0/Download", "/storage/1234-ABCD/Movies"),
            kept
        )
    }

    @Test
    fun serveExtraFolders_denganAksesPenuh_akarVolumeTetap_androidTetapDitolak() {
        val kept = ServerSecurity.serveExtraFolders(
            listOf(
                "/storage/emulated/0",
                "/storage/6EC3-C749",
                "/storage/emulated/0/Download",
                "/storage/emulated/0/Android/data"
            ),
            fullAccess = true
        ).map { it.absolutePath }
        assertEquals(
            listOf(
                "/storage/emulated/0",
                "/storage/6EC3-C749",
                "/storage/emulated/0/Download"
            ),
            kept
        )
    }

    @Test
    fun serveExtraFolders_kanonikDulu_baruDinilai() {
        // Slash ganda / trailing slash dinormalkan; segmen ".." yang
        // lolos dari cek tekstual diselesaikan dulu — Download/.. lalu
        // Android adalah Android/.
        val kept = ServerSecurity.serveExtraFolders(
            listOf(
                "/storage/emulated/0//Download/",
                "/storage/emulated/0/Download/../Movies",
                "/storage/emulated/0/Download/../Android"
            ),
            fullAccess = false
        ).map { it.absolutePath }
        assertEquals(
            listOf("/storage/emulated/0/Download", "/storage/emulated/0/Movies"),
            kept
        )
    }

    @Test
    fun serveExtraFolders_plafonKonsumen_membatasiKanonikalisasi() {
        // Issue #2934: root serve hanya menilai entri pertama
        // berplafon; baris tersimpan tak disentuh fungsi ini.
        val many = (0 until 2000).map { "/storage/emulated/0/F$it" }
        val kept = ServerSecurity.serveExtraFolders(many, fullAccess = false)
        assertEquals(256, kept.size)
        assertEquals("/storage/emulated/0/F0", kept.first().absolutePath)
        assertEquals("/storage/emulated/0/F255", kept.last().absolutePath)
    }

    @Test
    fun serveTextFolder_tanpaAksesPenuh_akarVolumeGugur_subfolderTetap() {
        // Issue #1995: folder teks yang tersimpan sebagai akar volume
        // saat akses penuh aktif hilang dari daftar serve begitu akses
        // penuh mati — tanpa menghapus nilai tersimpan (fungsi ini
        // hanya menyaring, seperti serveExtraFolders).
        assertNull(ServerSecurity.serveTextFolder("/storage/6EC3-C749", fullAccess = false))
        assertNull(ServerSecurity.serveTextFolder("/storage/emulated/0", fullAccess = false))
        assertEquals(
            File("/storage/emulated/0/Download"),
            ServerSecurity.serveTextFolder("/storage/emulated/0/Download", fullAccess = false)
        )
        assertEquals(
            File("/storage/6EC3-C749/Movies"),
            ServerSecurity.serveTextFolder("/storage/6EC3-C749/Movies", fullAccess = false)
        )
        // Nilai kosong/blank dan subtree Android tetap gugur.
        assertNull(ServerSecurity.serveTextFolder(null, fullAccess = false))
        assertNull(ServerSecurity.serveTextFolder("   ", fullAccess = false))
        assertNull(
            ServerSecurity.serveTextFolder("/storage/emulated/0/Android/data", fullAccess = false)
        )
    }

    @Test
    fun serveTextFolder_denganAksesPenuh_akarVolumeTetap_androidTetapDitolak() {
        assertEquals(
            File("/storage/6EC3-C749"),
            ServerSecurity.serveTextFolder("/storage/6EC3-C749", fullAccess = true)
        )
        assertEquals(
            File("/storage/emulated/0"),
            ServerSecurity.serveTextFolder("/storage/emulated/0", fullAccess = true)
        )
        assertNull(
            ServerSecurity.serveTextFolder("/storage/emulated/0/Android/data", fullAccess = true)
        )
    }

    @Test
    fun serveTextFolder_kanonikDulu_baruDinilai() {
        // Slash ganda / trailing slash dinormalkan; segmen ".." yang
        // lolos dari cek tekstual diselesaikan dulu — Download/.. lalu
        // Android adalah Android/.
        assertEquals(
            File("/storage/emulated/0/Download"),
            ServerSecurity.serveTextFolder("/storage/emulated/0//Download/", fullAccess = false)
        )
        assertEquals(
            File("/storage/emulated/0/Movies"),
            ServerSecurity.serveTextFolder(
                "/storage/emulated/0/Download/../Movies", fullAccess = false
            )
        )
        assertNull(
            ServerSecurity.serveTextFolder(
                "/storage/emulated/0/Download/../Android", fullAccess = false
            )
        )
    }

    @Test
    fun isFsRootsCacheFresh_dalamTtlSegar_tepatTtlBasi() {
        // Pengunci issue #1917: cache root FS hanya segar di dalam TTL
        // 5 detik — sesudah itu root dibangun ulang terhadap izin live,
        // jadi pencabutan All files access menutup akses FS tanpa
        // menunggu onResume Activity. Batas tegas: tepat di TTL basi.
        assertTrue(ServerSecurity.isFsRootsCacheFresh(1000L, 1000L, 5_000L))
        assertTrue(ServerSecurity.isFsRootsCacheFresh(1000L, 5999L, 5_000L))
        assertFalse(ServerSecurity.isFsRootsCacheFresh(1000L, 6000L, 5_000L))
        assertFalse(ServerSecurity.isFsRootsCacheFresh(1000L, 60_000L, 5_000L))
        // Cache yang belum pernah dibangun (cap 0) tak pernah segar.
        assertFalse(ServerSecurity.isFsRootsCacheFresh(0L, 1000L, 5_000L))
        // Jam mundur (jam dinding yang dipakai keliru) tak membuat
        // cache basi jadi segar lagi.
        assertFalse(ServerSecurity.isFsRootsCacheFresh(6000L, 1000L, 5_000L))
    }

    @Test
    fun isPathAllowed_diDalamRoot_true() {
        val r = root()
        val child = File(r, "sub/file.txt")
        assertTrue(ServerSecurity.isPathAllowedFast(child.absolutePath, ServerSecurity.canonicalRootPaths(listOf(r))))
    }

    @Test
    fun isPathAllowed_rootItuSendiri_true() {
        val r = root()
        assertTrue(ServerSecurity.isPathAllowedFast(r.absolutePath, ServerSecurity.canonicalRootPaths(listOf(r))))
    }

    @Test
    fun isPathAllowed_siblingDiLuarRoot_false() {
        val r = root()
        val sibling = tmp.newFolder("lain")
        assertFalse(ServerSecurity.isPathAllowedFast(sibling.absolutePath, ServerSecurity.canonicalRootPaths(listOf(r))))
    }

    @Test
    fun isPathAllowed_parentTraversal_false() {
        val r = root()
        val luar = File(r.parentFile, "rahasia.txt")
        assertFalse(ServerSecurity.isPathAllowedFast(luar.absolutePath, ServerSecurity.canonicalRootPaths(listOf(r))))
    }

    @Test
    fun isPathAllowed_pathKosong_false() {
        val r = root()
        assertFalse(ServerSecurity.isPathAllowedFast("", ServerSecurity.canonicalRootPaths(listOf(r))))
        assertFalse(ServerSecurity.isPathAllowedFast("   ", ServerSecurity.canonicalRootPaths(listOf(r))))
    }

    @Test
    fun isPathAllowed_prefixMiripBukanAnak_false() {
        // root "storage/emulated/0" tidak boleh mengizinkan "storage/emulated/01".
        val base = tmp.newFolder("emulated", "0")
        val mirip = File(base.parentFile, "01/isi.txt")
        assertFalse(ServerSecurity.isPathAllowedFast(mirip.absolutePath, ServerSecurity.canonicalRootPaths(listOf(base))))
    }

    @Test
    fun isPinLocked_boundary() {
        assertTrue(ServerSecurity.isPinLocked(1000, 2000))
        assertFalse(ServerSecurity.isPinLocked(2000, 2000))
        assertFalse(ServerSecurity.isPinLocked(3000, 2000))
    }

    @Test
    fun canReserveLoginAttempt_batchParalelDibatasiAmbang() {
        // Issue #2677: kegagalan tercatat + verifikasi berjalan
        // bersama-sama dibatasi ambang, jadi batch paralel dari satu
        // IP tak lagi memverifikasi lebih dari lima tebakan per siklus.
        assertTrue(ServerSecurity.canReserveLoginAttempt(1000, 0, 0, 0, 5))
        assertTrue(ServerSecurity.canReserveLoginAttempt(1000, 0, 4, 0, 5))
        assertFalse(ServerSecurity.canReserveLoginAttempt(1000, 0, 4, 1, 5))
        assertFalse(ServerSecurity.canReserveLoginAttempt(1000, 0, 0, 5, 5))
        assertFalse(ServerSecurity.canReserveLoginAttempt(1000, 2000, 0, 0, 5))
        assertTrue(ServerSecurity.canReserveLoginAttempt(2000, 2000, 0, 0, 5))
    }

    @Test
    fun mediaFileWindow_jendelaHalamanMedia() {
        // Issue #1581: halaman atas (5 dir + 100 berkas) dipetakan ke
        // jendela berkas yang diambil provider — halaman yang hanya
        // berisi direktori mengambil 0 berkas.
        assertEquals(0 to 295, ServerSecurity.mediaFileWindow(0, 300, 5, 20_000))
        assertEquals(0 to 0, ServerSecurity.mediaFileWindow(0, 3, 5, 100))
        assertEquals(0 to 2, ServerSecurity.mediaFileWindow(4, 3, 5, 100))
        assertEquals(5 to 10, ServerSecurity.mediaFileWindow(10, 10, 5, 100))
        assertEquals(95 to 5, ServerSecurity.mediaFileWindow(100, 10, 5, 100))
        assertEquals(0 to 0, ServerSecurity.mediaFileWindow(500, 10, 5, 100))
        assertEquals(0 to 100, ServerSecurity.mediaFileWindow(0, 5000, 0, 100))
    }

    @Test
    fun zipSourceTooLarge_ambang200MBdanTerpotong() {
        // Issue #1579: pra-cek menolak sumber > 200 MB (cerminan penjaga
        // klien) dan angka tak pasti (terpotong plafon) — keduanya
        // sebelum kreasi ZIP dimulai.
        val max = 200L * 1024 * 1024
        assertFalse(ServerSecurity.isZipSourceTooLarge(0L, false, max))
        assertFalse(ServerSecurity.isZipSourceTooLarge(max, false, max))
        assertTrue(ServerSecurity.isZipSourceTooLarge(max + 1, false, max))
        assertTrue(ServerSecurity.isZipSourceTooLarge(1024L * 1024 * 1024, false, max))
        assertTrue(ServerSecurity.isZipSourceTooLarge(1L, true, max))
        assertTrue(ServerSecurity.isZipSourceTooLarge(0L, true, max))
    }

    @Test
    fun socialProbeThrottle_jendela5Detik() {
        // Issue #1578: probe kedua dalam 5 detik dari IP yang sama
        // ditolak instan (tanpa menahan worker); sesudah jendela lolos.
        assertFalse(ServerSecurity.isSocialProbeThrottled(0L, 10_000L, 5_000L))
        assertTrue(ServerSecurity.isSocialProbeThrottled(10_000L, 12_000L, 5_000L))
        assertTrue(ServerSecurity.isSocialProbeThrottled(10_000L, 14_999L, 5_000L))
        assertFalse(ServerSecurity.isSocialProbeThrottled(10_000L, 15_000L, 5_000L))
        assertFalse(ServerSecurity.isSocialProbeThrottled(10_000L, 20_000L, 5_000L))
    }

    @Test
    fun isLoginAttemptPrunable_entriSegarDanTerkunciDilindungi() {
        // Issue #2460: ekspektasi dibuktikan port2460.py (port 1:1).
        val decay = 15L * 60 * 1000
        val now = 10_000_000L
        // Entri baru lahir (updatedAt belum tercatat) bukan "kuno".
        assertFalse(ServerSecurity.isLoginAttemptPrunable(0, 0, now, decay))
        // Sedang terkunci: tak boleh dibuang walau diam melewati decay
        // (kunci progresif terpanjang 16 menit > decay 15 menit).
        assertFalse(ServerSecurity.isLoginAttemptPrunable(now + 60_000, now - decay - 1, now, decay))
        assertFalse(ServerSecurity.isLoginAttemptPrunable(now, now - decay - 1, now, decay))
        // Kunci lewat + diam melewati decay: boleh dibuang.
        assertTrue(ServerSecurity.isLoginAttemptPrunable(now - 1, now - decay - 1, now, decay))
        // Tepat di batas decay / baru diperbarui: dipertahankan.
        assertFalse(ServerSecurity.isLoginAttemptPrunable(0, now - decay, now, decay))
        assertFalse(ServerSecurity.isLoginAttemptPrunable(0, now, now, decay))
    }

    @Test
    fun isLoginAttemptPrunable_dipakaiKeduaJalurPrune() {
        // Wiring issue #2460: pruneLoginAttempts DAN periodicCleanup
        // wajib memakai predikat yang sama (dulu cleanup berkala tanpa
        // pengecualian kunci), dan entri login lahir dengan updatedAt
        // terisi, bukan 0.
        val src = SourceLocator.findSource(
            "src/main/java/com/tasirin/httpdownloadmanager/remote/HttpControlServer.kt"
        )!!.readText()
        assertEquals(2, src.split("ServerSecurity.isLoginAttemptPrunable(").size - 1)
        assertTrue(src.contains("var updatedAt = System.currentTimeMillis()"))
    }

    @Test
    fun isLoginAttemptEvictable_hanyaEntriPolos() {
        // Issue #2741: ekspektasi dibuktikan port Python 1:1.
        val now = 10_000_000L
        assertTrue(ServerSecurity.isLoginAttemptEvictable(0, 0, 0, 0, now))
        assertFalse(ServerSecurity.isLoginAttemptEvictable(now + 1, 0, 0, 0, now))
        assertFalse(ServerSecurity.isLoginAttemptEvictable(0, 4, 0, 0, now))
        assertFalse(ServerSecurity.isLoginAttemptEvictable(0, 0, 5, 0, now))
        assertFalse(ServerSecurity.isLoginAttemptEvictable(0, 0, 0, 1, now))
        // Wiring: eviksi plafon memakai predikat ini dan entri
        // login baru lahir sesudah nonce sah, bukan sebelumnya.
        val src = SourceLocator.findSource(
            "src/main/java/com/tasirin/httpdownloadmanager/remote/HttpControlServer.kt"
        )!!.readText()
        assertTrue(src.contains("ServerSecurity.isLoginAttemptEvictable("))
        val loginStart = src.indexOf("private fun login(session")
        val nonce = src.indexOf("isLoginNonceValid(", loginStart)
        val create = src.indexOf("val attempt = loginAttempt(ip)", loginStart)
        assertTrue("entri login lahir sebelum nonce sah", nonce in loginStart until create)
    }

    @Test
    fun canCreateLoginAttempt_plafonKerasMenolakAlamatBaruSaja() {
        // Issue #2804: ekspektasi dibuktikan port-maraton6-remote.py.
        assertTrue(ServerSecurity.canCreateLoginAttempt(false, 0, 2048))
        assertTrue(ServerSecurity.canCreateLoginAttempt(false, 2047, 2048))
        assertFalse(ServerSecurity.canCreateLoginAttempt(false, 2048, 2048))
        assertFalse(ServerSecurity.canCreateLoginAttempt(false, 5000, 2048))
        // Alamat yang sudah tercatat tak pernah ditolak plafon.
        assertTrue(ServerSecurity.canCreateLoginAttempt(true, 2048, 2048))
        assertTrue(ServerSecurity.canCreateLoginAttempt(true, 99999, 2048))
        // Wiring: pembuatan entri menilai plafon keras di bawah
        // kunci peta dan login menolak alamat baru saat penuh.
        val src = SourceLocator.findSource(
            "src/main/java/com/tasirin/httpdownloadmanager/remote/HttpControlServer.kt"
        )!!.readText()
        assertTrue(src.contains("ServerSecurity.canCreateLoginAttempt("))
        assertTrue(src.contains("MAX_LOGIN_ATTEMPT_ENTRIES_HARD = 2048"))
        assertTrue(src.contains("throttle table full"))
    }

    @Test
    fun login_jamDisegarkanSesudahBacaBody() {
        // Issue #2743: vonis nonce/reservasi/kunci memakai jam
        // sesudah readForm, bukan jam mulai request.
        val src = SourceLocator.findSource(
            "src/main/java/com/tasirin/httpdownloadmanager/remote/HttpControlServer.kt"
        )!!.readText()
        val loginStart = src.indexOf("private fun login(session")
        val read = src.indexOf("readForm(session, allowMultipart = false)", loginStart)
        val refresh = src.indexOf("now = System.currentTimeMillis()", read)
        val nonce = src.indexOf("isLoginNonceValid(", loginStart)
        assertTrue("jam login tak disegarkan sesudah baca body", refresh in read until nonce)
    }

    @Test
    fun isUploadLockPrunable_lockAktifTakDibuang() {
        // Issue #2744: ekspektasi dibuktikan port Python 1:1.
        val now = 10_000_000L
        val retention = 4L * 60 * 60 * 1000
        assertTrue(ServerSecurity.isUploadLockPrunable(now - retention - 1, 0, now, retention))
        assertFalse(ServerSecurity.isUploadLockPrunable(now - retention - 1, 1, now, retention))
        assertFalse(ServerSecurity.isUploadLockPrunable(now - retention, 0, now, retention))
        assertFalse(ServerSecurity.isUploadLockPrunable(now, 0, now, retention))
        // Issue #3058: vonis sapuan tmp yatim + wiring gerbangnya.
        // Ekspektasi dibuktikan port-3058-orphan-tmp-race.py.
        assertTrue(
            ServerSecurity.isOrphanUploadTmpDeletable(
                true, false, retention + 1, retention
            )
        )
        assertFalse(
            ServerSecurity.isOrphanUploadTmpDeletable(
                true, false, retention, retention
            )
        )
        assertFalse(
            ServerSecurity.isOrphanUploadTmpDeletable(
                false, false, retention + 1, retention
            )
        )
        assertFalse(
            ServerSecurity.isOrphanUploadTmpDeletable(
                true, true, retention + 1, retention
            )
        )
        val server = SourceLocator.findSource(
            "src/main/java/com/tasirin/httpdownloadmanager/remote/HttpControlServer.kt"
        )!!.readText()
        val sweepAt = server.indexOf("isOrphanUploadTmpDeletable(")
        assertTrue("sapuan tmp yatim harus memakai vonis murni", sweepAt >= 0)
        val gateAt = server.lastIndexOf("synchronized(uploadLockGate)", sweepAt)
        assertTrue(
            "cek + hapus tmp yatim wajib di dalam uploadLockGate",
            gateAt >= 0 && sweepAt - gateAt < 2_000
        )
    }

    @Test
    fun pinLockUntilAfter_belumAmbang_0() {
        assertEquals(0L, ServerSecurity.pinLockUntilAfter(4, 5, 30_000, 1234))
    }

    @Test
    fun pinLockUntilAfter_tepatAmbang_lock() {
        assertEquals(1_234 + 30_000, ServerSecurity.pinLockUntilAfter(5, 5, 30_000, 1_234))
    }

    @Test
    fun pinLockUntilAfter_melebihiAmbang_lock() {
        assertEquals(50L + 10_000, ServerSecurity.pinLockUntilAfter(7, 5, 10_000, 50L))
    }

    @Test
    fun pinLockUntilAfter_backoffProgresif_menggandaSampaiPlafon() {
        // Issue #1577: kunci datar 30 detik memberi 5 tebakan/30 detik
        // selamanya (PIN 4 digit habis ±17 jam). Tiap penguncian
        // beruntun menggandakan masa kunci sampai plafon 16 menit.
        assertEquals(1_000 + 30_000, ServerSecurity.pinLockUntilAfter(5, 5, 30_000, 1_000, 0))
        assertEquals(1_000 + 60_000, ServerSecurity.pinLockUntilAfter(5, 5, 30_000, 1_000, 1))
        assertEquals(1_000 + 120_000, ServerSecurity.pinLockUntilAfter(5, 5, 30_000, 1_000, 2))
        assertEquals(1_000 + 480_000, ServerSecurity.pinLockUntilAfter(5, 5, 30_000, 1_000, 4))
        assertEquals(1_000 + 960_000, ServerSecurity.pinLockUntilAfter(5, 5, 30_000, 1_000, 5))
        // Di atas plafon tetap 16 menit, tak tumbuh tanpa batas.
        assertEquals(1_000 + 960_000, ServerSecurity.pinLockUntilAfter(5, 5, 30_000, 1_000, 9))
        // Di bawah ambang tetap 0 walau lockCount besar.
        assertEquals(0L, ServerSecurity.pinLockUntilAfter(4, 5, 30_000, 1_000, 9))
    }

    @Test
    fun isUploadIdAllowed_menolakSeparatorDanTraversal() {
        assertTrue(ServerSecurity.isUploadIdAllowed("Abcdef1234567890"))
        assertTrue(ServerSecurity.isUploadIdAllowed("safe-upload_id-123"))
        assertFalse(ServerSecurity.isUploadIdAllowed("../../etc/passwd"))
        assertFalse(ServerSecurity.isUploadIdAllowed("a/b/c"))
        assertFalse(ServerSecurity.isUploadIdAllowed("a\\b"))
        assertFalse(ServerSecurity.isUploadIdAllowed("short"))
        assertFalse(ServerSecurity.isUploadIdAllowed(""))
    }

    @Test
    fun isChunkOffsetAllowed_boundary() {
        val max = 50L * 1024 * 1024
        assertTrue(ServerSecurity.isChunkOffsetAllowed(0, max))
        assertTrue(ServerSecurity.isChunkOffsetAllowed(max, max))
        assertFalse(ServerSecurity.isChunkOffsetAllowed(-1, max))
        assertFalse(ServerSecurity.isChunkOffsetAllowed(max + 1, max))
    }

    @Test
    fun isFirstChunkOffsetValid_chunk0HarusOffsetNol() {
        assertTrue(ServerSecurity.isFirstChunkOffsetValid(0, 0))
        assertFalse(ServerSecurity.isFirstChunkOffsetValid(0, 1))
        assertFalse(ServerSecurity.isFirstChunkOffsetValid(0, 1048576))
        assertTrue(ServerSecurity.isFirstChunkOffsetValid(1, 0))
        assertTrue(ServerSecurity.isFirstChunkOffsetValid(1, 1048576))
    }

    @Test
    fun safUri_hanyaDiDalamTreeBerizin() {
        val roots = listOf(
            "com.android.externalstorage.documents" to "/tree/primary%3ADownload"
        )
        assertTrue(
            ServerSecurity.isSafUriAllowed(
                "com.android.externalstorage.documents",
                "/tree/primary%3ADownload/document/primary%3ADownload/video.mp4",
                roots
            )
        )
        assertFalse(
            ServerSecurity.isSafUriAllowed(
                "com.android.externalstorage.documents",
                "/tree/primary%3ADocuments/video.mp4",
                roots
            )
        )
        assertFalse(
            ServerSecurity.isSafUriAllowed(
                "com.android.providers.downloads.documents",
                "/tree/downloads/document/video.mp4",
                roots
            )
        )
        assertFalse(ServerSecurity.isSafUriAllowed("com.android.externalstorage.documents", null, roots))
    }

    @Test
    fun docId_hanyaDiDalamTreeBerizin() {
        // Issue #1867: hapus dokumen SAF hanya bila ID dokumen berada
        // di bawah pohon yang dihibahkan (hibah tulis persisten).
        val tree = "primary:Download"
        assertTrue(ServerSecurity.isDocumentIdUnderTree(tree, tree))
        assertTrue(ServerSecurity.isDocumentIdUnderTree("$tree/sub/video.mp4", tree))
        assertFalse(ServerSecurity.isDocumentIdUnderTree("primary:DCIM/video.mp4", tree))
        assertFalse(ServerSecurity.isDocumentIdUnderTree("primary:Download2/video.mp4", tree))
        assertFalse(ServerSecurity.isDocumentIdUnderTree("primary:Download", "primary:DCIM"))
        // Issue #2751: segmen .. keluar pohon walau berawalan pohon;
        // nama mirip .. bukan segmen ...
        assertFalse(ServerSecurity.isDocumentIdUnderTree("primary:Download/../DCIM/korban.jpg", tree))
        assertFalse(ServerSecurity.isDocumentIdUnderTree("primary:Download/film.mp4", "primary:Download/.."))
        assertTrue(ServerSecurity.isDocumentIdUnderTree("primary:Download/..film.mp4", tree))
    }

    @Test
    fun safUri_menolakSegmenDotDotDalamBentukApaPun() {
        // Issue #1595: cek prefix saja tak melihat ".." — tolak di
        // validator (fail-closed; perilaku DocumentsProvider atas ".."
        // tak perlu dibuktikan lagi).
        val roots = listOf(
            "com.android.externalstorage.documents" to "/tree/primary%3ADownload"
        )
        val base = "com.android.externalstorage.documents"
        listOf(
            "/tree/primary%3ADownload/%2E%2E/%2E%2E/secret.mp4",
            "/tree/primary%3ADownload/%2e%2e/secret.mp4",
            "/tree/primary%3ADownload/%2E%2e/secret.mp4",
            "/tree/primary%3ADownload/../secret.mp4",
            "/tree/primary%3ADownload/document/primary%3ADownload%2F..%2F..%2Fsecret.mp4",
            "/tree/primary%3ADownload/%2E%2E"
        ).forEach { p ->
            assertFalse(ServerSecurity.isSafUriAllowed(base, p, roots))
        }
        // Nama sah yang MENGANDUNG titik tetap lolos (bukan segmen "..").
        assertTrue(
            ServerSecurity.isSafUriAllowed(
                base,
                "/tree/primary%3ADownload/document/primary%3ADownload/my..video.mp4",
                roots
            )
        )
        assertTrue(
            ServerSecurity.isSafUriAllowed(
                base,
                "/tree/primary%3ADownload/document/primary%3ADownload/video.mp4",
                roots
            )
        )
        // Predikat mentahnya (satu pass decode, sesuai pandangan provider).
        assertTrue(ServerSecurity.hasDotDotSegment("/a/%2E%2E/b"))
        assertTrue(ServerSecurity.hasDotDotSegment("/a/../b"))
        assertFalse(ServerSecurity.hasDotDotSegment("/a/my..video.mp4"))
        assertFalse(ServerSecurity.hasDotDotSegment("/a/%252E%252E/b"))
    }

    @Test
    fun isShareExpired_tepatWaktu_masihValid() {
        assertFalse(ServerSecurity.isShareExpired(5_000, 5_000))
        assertTrue(ServerSecurity.isShareExpired(4_999, 5_000))
        assertFalse(ServerSecurity.isShareExpired(10_000, 5_000))
    }

    @Test
    fun shareShortId_duaBelasHexSha256() {
        // Nilai harapan dihitung independen (SHA-256 token contoh,
        // 12 hex pertama) — id turunan, bukan potongan token itu sendiri.
        assertEquals(
            "bc3737d2f139",
            ServerSecurity.shareShortId("abcdef0123456789abcdef0123456789")
        )
        assertEquals(12, ServerSecurity.shareShortId("token-lain").length)
    }

    @Test
    fun isBrowseableAncestor_indukDariRoot_true() {
        val r = root()
        val induk = r.parentFile ?: return
        assertTrue(ServerSecurity.isBrowseableAncestorFast(induk.absolutePath, ServerSecurity.canonicalRootPaths(listOf(r))))
    }

    @Test
    fun isBrowseableAncestor_rootItuSendiri_false() {
        val r = root()
        // Root itu sendiri bukan "induk strict" — isPathAllowedFast yang menangani.
        assertFalse(ServerSecurity.isBrowseableAncestorFast(r.absolutePath, ServerSecurity.canonicalRootPaths(listOf(r))))
    }

    @Test
    fun isBrowseableAncestor_pathLuar_false() {
        val r = root()
        val luar = tmp.newFolder("lain")
        assertFalse(ServerSecurity.isBrowseableAncestorFast(luar.absolutePath, ServerSecurity.canonicalRootPaths(listOf(r))))
    }

    @Test
    fun isBrowseableAncestor_pathKosong_false() {
        val r = root()
        assertFalse(ServerSecurity.isBrowseableAncestorFast("", ServerSecurity.canonicalRootPaths(listOf(r))))
        assertFalse(ServerSecurity.isBrowseableAncestorFast("   ", ServerSecurity.canonicalRootPaths(listOf(r))))
    }

    @Test
    fun isBrowseableAncestor_anakDariInduk_true() {
        val r = root()
        // Induk dua tingkat: /tmp/.../root/sub — naik ke /tmp harus terdeteksi.
        val sub = File(r, "sub")
        val indukJauh = r.parentFile?.parentFile ?: return
        assertTrue(ServerSecurity.isBrowseableAncestorFast(indukJauh.absolutePath, ServerSecurity.canonicalRootPaths(listOf(sub))))
    }

    @Test
    fun isBrowseableAncestor_prefixMiripBukanInduk_false() {
        val r = root()
        val mirip = File(r.parentFile, r.name + "x")
        assertFalse(ServerSecurity.isBrowseableAncestorFast(mirip.absolutePath, ServerSecurity.canonicalRootPaths(listOf(r))))
    }

    @Test
    fun isRemoteDestinationAllowed_blank_dan_mediaStore_true() {
        val r = root()
        assertTrue(ServerSecurity.isRemoteDestinationAllowed("", listOf(r)))
        assertTrue(ServerSecurity.isRemoteDestinationAllowed("m:", listOf(r)))
        assertTrue(ServerSecurity.isRemoteDestinationAllowed("m:Download/APK", listOf(r)))
    }

    @Test
    fun isRemoteDestinationAllowed_pathDiDalamRoot_true() {
        val r = root()
        assertTrue(
            ServerSecurity.isRemoteDestinationAllowed("f:${r.absolutePath}/sub", listOf(r))
        )
        assertTrue(ServerSecurity.isRemoteDestinationAllowed(r.absolutePath, listOf(r)))
    }

    @Test
    fun loginNonce_terikatIpDanWaktu() {
        // Issue #1219: nonce form login harus menolak IP lain, expiry
        // lewat, secret salah, dan bentuk rusak.
        val nonce = ServerSecurity.createLoginNonce("192.168.1.5", 10_000L, "secret")
        assertTrue(ServerSecurity.isLoginNonceValid(nonce, "192.168.1.5", 9_999L, "secret"))
        assertFalse(ServerSecurity.isLoginNonceValid(nonce, "192.168.1.6", 9_999L, "secret"))
        assertFalse(ServerSecurity.isLoginNonceValid(nonce, "192.168.1.5", 10_001L, "secret"))
        assertFalse(ServerSecurity.isLoginNonceValid(nonce, "192.168.1.5", 9_999L, "wrong"))
        assertFalse(ServerSecurity.isLoginNonceValid(null, "192.168.1.5", 9_999L, "secret"))
        assertFalse(ServerSecurity.isLoginNonceValid("garbage", "192.168.1.5", 9_999L, "secret"))
    }

    @Test
    fun shareStamp_mengikatIsiBukanPath() {
        // Issue #1588: tautan dibuat untuk ISI saat itu — ganti isi di
        // path yang sama (rename, timpa di tempat, atau ubah ukuran)
        // harus membuat tautan lama tak berlaku lagi.
        val stamp = ServerSecurity.shareContentStamp(100L, 1024L, 9_999L, 555_000L)
        assertEquals("100:1024:9999:555000", stamp)
        assertTrue(ServerSecurity.isShareStampMatch(stamp, stamp))
        // Inode ganti (ganti via rename), mtime ganti (timpa di tempat),
        // ukuran ganti — ketiganya membatalkan tautan lama.
        assertFalse(ServerSecurity.isShareStampMatch(stamp, ServerSecurity.shareContentStamp(101L, 1024L, 9_999L, 555_000L)))
        assertFalse(ServerSecurity.isShareStampMatch(stamp, ServerSecurity.shareContentStamp(100L, 1024L, 10_000L, 555_000L)))
        assertFalse(ServerSecurity.isShareStampMatch(stamp, ServerSecurity.shareContentStamp(100L, 2048L, 9_999L, 555_000L)))
        // Issue #2870: timpa in-place ukuran sama + mtime dipulihkan
        // persis tetap membatalkan tautan karena ctime bergeser dan
        // tak bisa dipulihkan dari userspace.
        assertFalse(ServerSecurity.isShareStampMatch(stamp, ServerSecurity.shareContentStamp(100L, 1024L, 9_999L, 777_000L)))
        // Cap kosong tak pernah cocok (issue #2991): item tanpa
        // filePath/contentUri saat tautan dibuat tak boleh
        // tersaji tanpa ikatan isi bila kelak memperoleh path;
        // pembuatan tautan ber-cap kosong ditolak createShare.
        assertFalse(ServerSecurity.isShareStampMatch("", stamp))
        assertFalse(ServerSecurity.isShareStampMatch(stamp, ""))
        assertFalse(ServerSecurity.isShareStampMatch("", ""))
        // Issue #2991: cap API <27 ber-hash sampel isi --
        // timpa di tempat dalam detik yang sama (komponen stat
        // identik) tertangkap hash yang berubah, hash gagal
        // menjadi sentinel yang tak pernah cocok. Ekspektasi
        // dibuktikan port-2991-share-stamp.py.
        val sampled = ServerSecurity.shareStampWithSampleHash(
            stamp, "abc123"
        )
        assertEquals("100:1024:9999:555000:habc123", sampled)
        assertTrue(ServerSecurity.shareStampHasSampleHash(sampled))
        assertFalse(ServerSecurity.shareStampHasSampleHash(stamp))
        assertTrue(ServerSecurity.isShareStampMatch(sampled, sampled))
        assertFalse(ServerSecurity.isShareStampMatch(
            sampled,
            ServerSecurity.shareStampWithSampleHash(stamp, "def456")
        ))
        val sampleFailed = ServerSecurity.shareStampWithSampleHash(
            stamp, null
        )
        assertEquals("100:1024:9999:555000:h-", sampleFailed)
        assertFalse(
            ServerSecurity.isShareStampMatch(sampleFailed, sampleFailed)
        )
        assertFalse(ServerSecurity.isShareStampMatch(stamp, sampled))
        // Rentang sampel: kecil utuh, besar kepala/tengah/ekor.
        assertEquals(
            emptyList<Pair<Long, Long>>(),
            ServerSecurity.shareSampleRanges(0)
        )
        assertEquals(
            listOf(0L to 1L),
            ServerSecurity.shareSampleRanges(1)
        )
        val sample = 64L * 1024
        assertEquals(
            listOf(0L to 4 * sample),
            ServerSecurity.shareSampleRanges(4 * sample)
        )
        val big = 10L * 1024 * 1024
        assertEquals(
            listOf(
                0L to sample,
                (big / 2 - sample / 2) to sample,
                (big - sample) to sample
            ),
            ServerSecurity.shareSampleRanges(big)
        )
        // Stat gagal (inode/ctime -1) gagal-tertutup: cap tak pernah
        // cocok bahkan dengan dirinya sendiri (issue #2870).
        val gagal = ServerSecurity.shareContentStamp(null, 1024L, 9_999L, null)
        assertEquals("-1:1024:9999:-1", gagal)
        assertFalse(ServerSecurity.isShareStampMatch(gagal, gagal))
        val tanpaCtime = ServerSecurity.shareContentStamp(100L, 1024L, 9_999L, null)
        assertFalse(ServerSecurity.isShareStampMatch(tanpaCtime, tanpaCtime))
        // #2352: cap contentUri berubah bila URI/ukuran/mtime/nama beda.
        val uriStamp = ServerSecurity.shareUriStamp("content://x/1", 10L, 5L, "a.mp4")
        assertFalse(ServerSecurity.shareStampHasSampleHash(uriStamp))
        assertTrue(ServerSecurity.isShareStampMatch(uriStamp, uriStamp))
        assertFalse(ServerSecurity.isShareStampMatch(
            uriStamp, ServerSecurity.shareUriStamp("content://x/2", 10L, 5L, "a.mp4")))
        assertFalse(ServerSecurity.isShareStampMatch(
            uriStamp, ServerSecurity.shareUriStamp("content://x/1", 11L, 5L, "a.mp4")))
        assertFalse(ServerSecurity.isShareStampMatch(
            uriStamp, ServerSecurity.shareUriStamp("content://x/1", 10L, 6L, "a.mp4")))
        // Issue #3052: cap URI hasil query gagal (sentinel -1)
        // gagal-tertutup seperti cap stat gagal -- tak cocok
        // bahkan dengan dirinya sendiri, dan provider tanpa
        // DATE_MODIFIED (mtime -1) tak melemah jadi ikatan
        // ukuran+nama yang lolos timpa seukuran. Ekspektasi
        // dibuktikan port-3052-share-uri-stamp.py.
        assertEquals("uri:10:5:content://x/1:a.mp4", uriStamp)
        val uriGagal = ServerSecurity.shareUriStamp("content://x/1", -1L, -1L, "")
        assertFalse(ServerSecurity.isShareStampMatch(uriGagal, uriGagal))
        val uriTanpaMtime = ServerSecurity.shareUriStamp("content://x/1", 10L, -1L, "a.mp4")
        assertFalse(ServerSecurity.isShareStampMatch(uriTanpaMtime, uriTanpaMtime))
        val uriTanpaSize = ServerSecurity.shareUriStamp("content://x/1", -1L, 5L, "a.mp4")
        assertFalse(ServerSecurity.isShareStampMatch(uriTanpaSize, uriTanpaSize))
        // Ukuran/mtime nol adalah nilai nyata, tetap cocok; nama
        // ber-kolon tak menggeser posisi ukuran/mtime.
        val uriNol = ServerSecurity.shareUriStamp("content://x/1", 0L, 0L, "a.mp4")
        assertTrue(ServerSecurity.isShareStampMatch(uriNol, uriNol))
        val uriKolon = ServerSecurity.shareUriStamp("content://x/1", 10L, 5L, "a:b:c.mp4")
        assertTrue(ServerSecurity.isShareStampMatch(uriKolon, uriKolon))
        // Format cap URI lama (URI di depan) gagal-tertutup.
        val uriLama = "uri:content://x/1:10:5:a.mp4"
        assertFalse(ServerSecurity.isShareStampMatch(uriLama, uriLama))
    }

    @Test
    fun partialToken_hanyaLoopbackYangBolehMemakai() {
        // Issue #1586: token hanya untuk pemutar di perangkat ini
        // (URL 127.0.0.1 ke pemutar eksternal) — request dari LAN bukan
        // konsumen sah walau tokennya valid.
        assertTrue(ServerSecurity.isLoopbackAddress("127.0.0.1"))
        assertTrue(ServerSecurity.isLoopbackAddress("127.0.0.2"))
        assertTrue(ServerSecurity.isLoopbackAddress("::1"))
        assertTrue(ServerSecurity.isLoopbackAddress("0:0:0:0:0:0:0:1"))
        assertFalse(ServerSecurity.isLoopbackAddress("192.168.1.5"))
        assertFalse(ServerSecurity.isLoopbackAddress("10.0.0.2"))
        assertFalse(ServerSecurity.isLoopbackAddress("172.16.0.9"))
        assertFalse(ServerSecurity.isLoopbackAddress(""))
        assertFalse(ServerSecurity.isLoopbackAddress("unknown"))
        assertFalse(ServerSecurity.isLoopbackAddress("1270.0.0.1"))
        // Bentuk mapped IPv4 (issue #1797): dinilai sebagai IPv4-nya —
        // loopback mapped diterima, LAN mapped tetap ditolak.
        assertTrue(ServerSecurity.isLoopbackAddress("::ffff:127.0.0.1"))
        assertTrue(ServerSecurity.isLoopbackAddress("::ffff:127.0.0.2"))
        assertTrue(ServerSecurity.isLoopbackAddress("0:0:0:0:0:ffff:127.0.0.1"))
        assertFalse(ServerSecurity.isLoopbackAddress("::ffff:192.168.1.5"))
        assertFalse(ServerSecurity.isLoopbackAddress("0:0:0:0:0:ffff:10.0.0.2"))
    }

    @Test
    fun partialToken_validDanKedaluwarsa() {
        val token = ServerSecurity.createPartialToken("abc", 1000L, "secret")
        assertTrue(ServerSecurity.isPartialTokenValid(token, "abc", 999L, "secret"))
        assertFalse(ServerSecurity.isPartialTokenValid(token, "other", 999L, "secret"))
        assertFalse(ServerSecurity.isPartialTokenValid(token, "abc", 1000L, "wrong"))
        assertFalse(ServerSecurity.isPartialTokenValid(token, "abc", 1001L, "secret"))
    }

    @Test
    fun uploadSessionBinding_hanyaPengirimPertamaYangBolehLanjut() {
        // Issue #1575: chunk susulan wajib cocok dengan ikatan yang
        // dibuat chunk pertama ID itu — IP lain, nama lain, folder lain,
        // storage lain, atau jumlah chunk lain semuanya ditolak.
        val bound = ServerSecurity.UploadSessionBinding(
            "192.168.1.5", "video.mp4", "", "f:/storage/emulated/0/Download", 4
        )
        assertTrue(
            ServerSecurity.isUploadSessionMatch(
                bound, "192.168.1.5", "video.mp4", "", "f:/storage/emulated/0/Download", 4
            )
        )
        assertFalse(
            ServerSecurity.isUploadSessionMatch(
                bound, "192.168.1.6", "video.mp4", "", "f:/storage/emulated/0/Download", 4
            )
        )
        assertFalse(
            ServerSecurity.isUploadSessionMatch(
                bound, "192.168.1.5", "lain.mp4", "", "f:/storage/emulated/0/Download", 4
            )
        )
        assertFalse(
            ServerSecurity.isUploadSessionMatch(
                bound, "192.168.1.5", "video.mp4", "", "f:/storage/emulated/0/DCIM", 4
            )
        )
        assertFalse(
            ServerSecurity.isUploadSessionMatch(
                bound, "192.168.1.5", "video.mp4", "sdcard", "f:/storage/emulated/0/Download", 4
            )
        )
        assertFalse(
            ServerSecurity.isUploadSessionMatch(
                bound, "192.168.1.5", "video.mp4", "", "f:/storage/emulated/0/Download", 5
            )
        )
    }

    @Test
    fun uploadFastPath_hanyaPengirimTerikatYangDijawab() {
        // Issue #2464: ekspektasi dibuktikan port2464.py (port 1:1).
        // Cabang completed/finalizing tak boleh menjawab (apalagi
        // mencetak token verify) untuk pengirim lain / ikatan tak dikenal.
        val bound = ServerSecurity.UploadSessionBinding(
            "192.168.1.5", "video.mp4", "", "f:/storage/emulated/0/Download", 4
        )
        assertTrue(
            ServerSecurity.isUploadFastPathAllowed(
                bound, "192.168.1.5", "video.mp4", "", "f:/storage/emulated/0/Download", 4
            )
        )
        assertFalse(
            ServerSecurity.isUploadFastPathAllowed(
                null, "192.168.1.5", "video.mp4", "", "f:/storage/emulated/0/Download", 4
            )
        )
        assertFalse(
            ServerSecurity.isUploadFastPathAllowed(
                bound, "192.168.1.6", "video.mp4", "", "f:/storage/emulated/0/Download", 4
            )
        )
        assertFalse(
            ServerSecurity.isUploadFastPathAllowed(
                bound, "192.168.1.5", "lain.mp4", "", "f:/storage/emulated/0/Download", 4
            )
        )
        // Wiring: gerbang cabang cepat hidup di handleUploadChunk
        // SEBELUM kedua cabang completed/finalizing menjawab.
        val src = SourceLocator.findSource(
            "src/main/java/com/tasirin/httpdownloadmanager/remote/HttpControlServer.kt"
        )!!.readText()
        val gate = src.indexOf("ServerSecurity.isUploadFastPathAllowed(")
        val completed = src.indexOf("completedUploads[id]?.let { done ->")
        val finalizing = src.indexOf("finalizingUploads[id]?.let { pendingName ->")
        assertTrue(gate >= 0 && completed > gate && finalizing > gate)
    }

    @Test
    fun uploadSessionBinding_kedaluwarsaDariAktivitasTerakhir() {
        // Issue #2510: ekspektasi dibuktikan port2510.py (port 1:1).
        val ttl = 3_600_000L
        assertFalse(ServerSecurity.isUploadSessionBindingExpired(0L, ttl, ttl))
        assertTrue(ServerSecurity.isUploadSessionBindingExpired(0L, ttl + 1, ttl))
        assertFalse(ServerSecurity.isUploadSessionBindingExpired(ttl, ttl, ttl))
        assertFalse(ServerSecurity.isUploadSessionBindingExpired(2 * ttl, ttl, ttl))
        // Issue #2810: chunk yang sedang ditulis tak pernah
        // kedaluwarsa walau stempelnya jauh melewati TTL.
        assertFalse(
            ServerSecurity.isUploadSessionBindingExpired(0L, ttl + 1, ttl, activeChunks = 1)
        )
        assertFalse(
            ServerSecurity.isUploadSessionBindingExpired(0L, 10 * ttl, ttl, activeChunks = 2)
        )
        assertTrue(
            ServerSecurity.isUploadSessionBindingExpired(0L, 10 * ttl, ttl, activeChunks = 0)
        )
        // Wiring: stempel disegarkan pada chunk yang cocok, retry
        // cabang cepat, dan finalisasi selesai; prune berkala memakai
        // predikat yang sama terhadap stempel aktivitas terakhir.
        val src = SourceLocator.findSource(
            "src/main/java/com/tasirin/httpdownloadmanager/remote/HttpControlServer.kt"
        )!!.readText()
        assertTrue(src.contains("ServerSecurity.isUploadSessionBindingExpired("))
        assertTrue(
            src.split("uploadSessionBindings[id] = it.first to System.currentTimeMillis()")
                .size - 1 >= 2
        )
        assertTrue(
            src.contains("uploadSessionBindings[id] = it to System.currentTimeMillis()")
        )
        // Wiring #2810: cleanup menilai penanda aktif lock dan
        // stempel disegarkan lagi sesudah chunk selesai ditulis.
        assertTrue(src.contains("uploadLocks[it.key]?.active?.get() ?: 0"))
        val write = src.indexOf("val chunkResponse = writeUploadChunk(")
        val refresh = src.indexOf(
            "uploadSessionBindings[id] = it to System.currentTimeMillis()", write
        )
        assertTrue(write >= 0 && refresh > write)
    }

    @Test
    fun uploadVerifyToken_terikatIdDanWaktu() {
        val token = ServerSecurity.createUploadVerifyToken("upload-id", 1000L, "secret")
        assertTrue(
            ServerSecurity.isUploadVerifyTokenValid(token, "upload-id", 1000L, "secret")
        )
        assertFalse(
            ServerSecurity.isUploadVerifyTokenValid(token, "other-id", 1000L, "secret")
        )
        assertFalse(
            ServerSecurity.isUploadVerifyTokenValid(token, "upload-id", 1000L, "wrong")
        )
        assertFalse(
            ServerSecurity.isUploadVerifyTokenValid(token, "upload-id", 1001L, "secret")
        )
        assertFalse(
            ServerSecurity.isUploadVerifyTokenValid(null, "upload-id", 1000L, "secret")
        )
    }

    @Test
    fun tokenAntarJalur_tidakLolos() {
        // Secret + format kawat sama: tanpa domain HMAC, token partial
        // untuk ID yang sama lolos sebagai token verify-upload dan sebaliknya.
        val partial = ServerSecurity.createPartialToken("sama", 2000L, "secret")
        assertFalse(
            ServerSecurity.isUploadVerifyTokenValid(partial, "sama", 1999L, "secret")
        )
        val verify = ServerSecurity.createUploadVerifyToken("sama", 2000L, "secret")
        assertFalse(
            ServerSecurity.isPartialTokenValid(verify, "sama", 1999L, "secret")
        )
    }

    @Test
    fun isRemoteDestinationAllowed_traversal_atau_luarRoot_false() {
        val r = root()
        val luar = tmp.newFolder("luar")
        assertFalse(ServerSecurity.isRemoteDestinationAllowed("m:Download/../Rahasia", listOf(r)))
        assertFalse(ServerSecurity.isRemoteDestinationAllowed("m:Download\\APK", listOf(r)))
        assertFalse(
            ServerSecurity.isRemoteDestinationAllowed("/data/data/other/app/files", listOf(r))
        )
        assertFalse(
            ServerSecurity.isRemoteDestinationAllowed(luar.absolutePath, listOf(r))
        )
    }

    @Test
    fun partialToken_tandaLamaSha256Ditolak_hmacWajib() {
        // Token gaya lama sha256(payload:secret) wajib gagal setelah migrasi HMAC.
        val digest = java.security.MessageDigest.getInstance("SHA-256")
            .digest("vid1.2000:secret".toByteArray(Charsets.UTF_8))
        val legacy = "vid1.2000." + digest.joinToString("") { "%02x".format(it) }
        assertFalse(ServerSecurity.isPartialTokenValid(legacy, "vid1", 1999L, "secret"))
        // HMAC baru round-trip tetap valid; ubahan 1 hex menggugurkan.
        val fresh = ServerSecurity.createPartialToken("vid1", 2000L, "secret")
        assertTrue(ServerSecurity.isPartialTokenValid(fresh, "vid1", 1999L, "secret"))
        val tampered = fresh.dropLast(1) + (if (fresh.last() == 'a') 'b' else 'a')
        assertFalse(ServerSecurity.isPartialTokenValid(tampered, "vid1", 1999L, "secret"))
    }

    @Test
    fun clampGalleryPage_mentah_diclamp() {
        assertEquals(0, ServerSecurity.clampGalleryPage(null))
        assertEquals(0, ServerSecurity.clampGalleryPage("abc"))
        assertEquals(0, ServerSecurity.clampGalleryPage("-3"))
        assertEquals(2, ServerSecurity.clampGalleryPage(" 2 "))
    }

    @Test
    fun galleryScanLimit_query_penuh_lainnya_duaHalaman() {
        assertEquals(3000, ServerSecurity.galleryScanLimit(0, 100, 3000, true))
        assertEquals(200, ServerSecurity.galleryScanLimit(0, 100, 3000, false))
        assertEquals(400, ServerSecurity.galleryScanLimit(2, 100, 3000, false))
        assertEquals(3000, ServerSecurity.galleryScanLimit(99, 100, 3000, false))
    }

    @Test
    fun isMediaStorePathAllowed_hanya_diDalamRoot() {
        val root = tmp.newFolder("storage", "emulated", "0", "Download")
        val mediaRoot = tmp.root.resolve("storage/emulated/0").absolutePath
        // Varian Fast langsung (issue #1387): canonicalRootPaths adalah
        // langkah yang sama yang dulu dijalankan wrapper yang dihapus,
        // jadi nilai harapannya tak berubah.
        val canonical = ServerSecurity.canonicalRootPaths(listOf(root))
        assertTrue(ServerSecurity.isMediaStorePathAllowedFast("Download/sub", canonical, false, mediaRoot))
        assertFalse(ServerSecurity.isMediaStorePathAllowedFast("Movies/private.mp4", canonical, false, mediaRoot))
        assertFalse(ServerSecurity.isMediaStorePathAllowedFast("", canonical, false, mediaRoot))
        assertFalse(ServerSecurity.isMediaStorePathAllowedFast("../Rahasia", canonical, false, mediaRoot))
        assertFalse(ServerSecurity.isMediaStorePathAllowedFast("Download//x", canonical, false, mediaRoot))
        assertTrue(ServerSecurity.isMediaStorePathAllowedFast("Movies/private.mp4", canonical, true, mediaRoot))
    }

    @Test
    fun isMediaStoreUriPathAllowed_sadarVolume() {
        // Issue #2507: ekspektasi dibuktikan port2507.py (port 1:1).
        // RELATIVE_PATH relatif terhadap volume asal: berkas SD
        // berfolder Download tak boleh lolos lewat root primer
        // Download, dan hanya lolos bila root SD-nya terdaftar.
        val primaryDl = tmp.newFolder("storage", "emulated", "0", "Download")
        val mediaRoot = tmp.root.resolve("storage/emulated/0").absolutePath
        val storageRoot = tmp.root.resolve("storage").absolutePath
        val roots = ServerSecurity.canonicalRootPaths(listOf(primaryDl))
        fun verdict(rel: String, vol: String?, full: Boolean = false) =
            ServerSecurity.isMediaStoreUriPathAllowedFast(
                rel, vol, roots, full, mediaRoot, storageRoot
            )
        assertTrue(verdict("Download", "external_primary"))
        assertTrue(verdict("Download/sub", "external_primary"))
        assertTrue(verdict("Download", "external"))
        assertFalse(verdict("Movies", "external_primary"))
        assertFalse(verdict("Download", "1234-ABCD"))
        assertFalse(verdict("Download/sub", "1234-ABCD"))
        assertTrue(verdict("Download", "1234-ABCD", full = true))
        // Volume tak dikenal/kosong/traversal gagal tertutup.
        assertFalse(verdict("Download", null))
        assertFalse(verdict("Download", ""))
        assertFalse(verdict("Download", "../emulated/0"))
        assertFalse(verdict("Download", "1234/ABCD"))
        assertFalse(verdict("Download", ".."))
        assertFalse(verdict("", "external_primary"))
        assertTrue(verdict("", "external_primary", full = true))
        assertFalse(verdict("", null, full = true))
        assertFalse(verdict("../Rahasia", "external_primary", full = true))
        // Root SD terdaftar: berkas SD di folder itu lolos, sibling
        // berawalan sama tetap tertolak (batas segmen).
        val sdDl = tmp.newFolder("storage", "1234-ABCD", "Download")
        val sdRoots = ServerSecurity.canonicalRootPaths(listOf(sdDl))
        assertTrue(
            ServerSecurity.isMediaStoreUriPathAllowedFast(
                "Download", "1234-ABCD", sdRoots, false, mediaRoot, storageRoot
            )
        )
        assertFalse(
            ServerSecurity.isMediaStoreUriPathAllowedFast(
                "DownloadEvil", "1234-ABCD", sdRoots, false, mediaRoot, storageRoot
            )
        )
        // Wiring: vonis baca non-video, vonis tulis, dan tujuan move
        // m: semuanya lewat gerbang sadar volume, dan volume diambil
        // dari kolom baris (mediaStoreRow), bukan segmen URI klien.
        val src = SourceLocator.findSource(
            "src/main/java/com/tasirin/httpdownloadmanager/remote/HttpControlServer.kt"
        )!!.readText()
        assertTrue(
            src.split("ServerSecurity.isMediaStoreUriPathAllowedFast(").size - 1 >= 3
        )
        assertTrue(src.contains("mediaStoreRow(uri)?.volumeName"))
    }

    @Test
    fun isMediaZipRootRejected_akarKosongDitolak() {
        // Issue #2465: ekspektasi dibuktikan port2465.py (port 1:1).
        assertTrue(ServerSecurity.isMediaZipRootRejected(""))
        assertTrue(ServerSecurity.isMediaZipRootRejected("/"))
        assertTrue(ServerSecurity.isMediaZipRootRejected("///"))
        assertFalse(ServerSecurity.isMediaZipRootRejected("Download"))
        assertFalse(ServerSecurity.isMediaZipRootRejected("/Download/"))
        assertFalse(ServerSecurity.isMediaZipRootRejected("Download/Sub"))
        // Issue #2508 (port2508.py): akar yang hanya whitespace ikut
        // ditolak — dulu izin menilainya akar kosong yang lolos akses
        // penuh, penolakan akar tak menolaknya, dan ZIP kosong
        // tersaji sukses ter-cache.
        assertTrue(ServerSecurity.isMediaZipRootRejected(" "))
        assertTrue(ServerSecurity.isMediaZipRootRejected("  /  "))
        assertTrue(ServerSecurity.isMediaZipRootRejected("/ /"))
        assertFalse(ServerSecurity.isMediaZipRootRejected("Download "))
        assertFalse(ServerSecurity.isMediaZipRootRejected(" Download"))
        // Normalisasi satu definisi: tepi whitespace/slash dibuang,
        // spasi internal nama folder utuh.
        assertEquals("", ServerSecurity.normalizeMediaRelativePath(" / "))
        assertEquals("Download", ServerSecurity.normalizeMediaRelativePath(" Download/ "))
        assertEquals("Download", ServerSecurity.normalizeMediaRelativePath("/ Download /"))
        assertEquals(
            "Download/Sub Folder",
            ServerSecurity.normalizeMediaRelativePath("Download/Sub Folder")
        )
        // Issue #2572: idempoten untuk ejaan whitespace/slash
        // bergantian — fsZip (normalisasi dulu) dan fsList (nilai
        // mentah) kini memvonis ejaan yang sama sama.
        for (raw in listOf("/ /Download", "Download/ /", " / ", "/Download/")) {
            val once = ServerSecurity.normalizeMediaRelativePath(raw)
            assertEquals(once, ServerSecurity.normalizeMediaRelativePath(once))
        }
        assertEquals("Download", ServerSecurity.normalizeMediaRelativePath("/ /Download"))
        assertEquals("Download", ServerSecurity.normalizeMediaRelativePath("Download/ /"))
        // Wiring: fsZip menolak akar sebelum kreasi ZIP, dan relatif
        // m: dinormalkan sekali untuk izin/kunci/kreasi.
        val src = SourceLocator.findSource(
            "src/main/java/com/tasirin/httpdownloadmanager/remote/HttpControlServer.kt"
        )!!.readText()
        val gate = src.indexOf("ServerSecurity.isMediaZipRootRejected(")
        val create = src.indexOf("openZipStream(", gate)
        assertTrue(gate >= 0 && create > gate)
        assertTrue(src.contains("val msRelative = if (raw.startsWith(MS_PREFIX))"))
        assertTrue(src.contains("ZipCreator.zipMedia(zos, msRelative, context)"))
        // Issue #2571 (residu #2508): tujuan move MediaStore ditulis
        // dengan normalisasi yang sama seperti vonisnya — bukan
        // trim('/') saja yang membiarkan spasi ekor jadi folder
        // saudara di luar root yang dinilai.
        assertTrue(
            src.contains(
                "val relativeNorm = ServerSecurity.normalizeMediaRelativePath(relative)"
            )
        )
        assertTrue(
            src.contains(
                "val rel = ServerSecurity.normalizeMediaRelativePath(relative)"
            )
        )
        assertFalse(src.contains("dest.removePrefix(MS_PREFIX).trim('/')"))
    }

    @Test
    fun isMediaZipUnsupportedSdk_diBawah29Ditolak() {
        // Issue #2681: folder MediaStore ber-RELATIVE_PATH hanya
        // ada API 29+; di bawahnya ZIP kosong tersaji sukses.
        assertTrue(ServerSecurity.isMediaZipUnsupportedSdk(23))
        assertTrue(ServerSecurity.isMediaZipUnsupportedSdk(28))
        assertFalse(ServerSecurity.isMediaZipUnsupportedSdk(29))
        assertFalse(ServerSecurity.isMediaZipUnsupportedSdk(36))
        // Wiring: fsZip menolak sebelum cap/kreasi ZIP.
        val src = SourceLocator.findSource(
            "src/main/java/com/tasirin/httpdownloadmanager/remote/HttpControlServer.kt"
        )!!.readText()
        val gate = src.indexOf("ServerSecurity.isMediaZipUnsupportedSdk(")
        val stamp = src.indexOf("memoizedZipStamp(", gate)
        val create = src.indexOf("openZipStream(", gate)
        assertTrue(gate >= 0 && stamp > gate && create > gate)
    }

    @Test
    fun sessionCookieValue_hanyaNamaPas_dipakai() {
        assertEquals("abc123", ServerSecurity.sessionCookieValue("dm_pin=abc123", "dm_pin"))
        assertEquals("abc123", ServerSecurity.sessionCookieValue("other=1; dm_pin=abc123; x=2", "dm_pin"))
        assertEquals("abc123", ServerSecurity.sessionCookieValue("dm_pin=abc123; other=2", "dm_pin"))
        // Substring di nama/nilai cookie lain tidak boleh cocok.
        assertNull(ServerSecurity.sessionCookieValue("adm_pin=abc123", "dm_pin"))
        assertEquals("real", ServerSecurity.sessionCookieValue("adm_pin=junk; dm_pin=real", "dm_pin"))
        assertNull(ServerSecurity.sessionCookieValue("dm_pin=; other=1", "dm_pin"))
        assertNull(ServerSecurity.sessionCookieValue(null, "dm_pin"))
        assertNull(ServerSecurity.sessionCookieValue("dm_pin=abc", ""))
    }

    @Test
    fun escapeLike_backslashPersenUnderscore_diescape() {
        assertEquals("abc", ServerSecurity.escapeLike("abc"))
        assertEquals("100\\% hits", ServerSecurity.escapeLike("100% hits"))
        assertEquals("a\\_b", ServerSecurity.escapeLike("a_b"))
        assertEquals("a\\\\b", ServerSecurity.escapeLike("a\\b"))
        assertEquals("", ServerSecurity.escapeLike(""))
    }

    @Test
    fun isAllowedRootItself_hanyaPersisRoot() {
        val roots = listOf("/storage/emulated/0", "/storage/emulated/0/Download")
        assertTrue(ServerSecurity.isAllowedRootItself("/storage/emulated/0", roots))
        assertTrue(ServerSecurity.isAllowedRootItself("/storage/emulated/0/Download", roots))
        // Isi di dalam root BUKAN root itu sendiri: boleh dimanipulasi.
        assertFalse(ServerSecurity.isAllowedRootItself("/storage/emulated/0/Download/film.mp4", roots))
        assertFalse(ServerSecurity.isAllowedRootItself("/storage/emulated/0/Download2", roots))
        assertFalse(ServerSecurity.isAllowedRootItself("/storage/emulated/0", emptyList()))
    }

    @Test
    fun isOnExternalStorage_hanyaStorageDanSdcard() {
        // Nilai harapan dibuktikan port Python 1:1 (audit putaran 3,
        // port-1811.py, 13/13) sebelum asersi ini ditulis.
        assertTrue(ServerSecurity.isOnExternalStorage("/storage/emulated/0/Download"))
        assertTrue(ServerSecurity.isOnExternalStorage("/storage/emulated/0"))
        assertTrue(ServerSecurity.isOnExternalStorage("/storage/1234-5678/Movies"))
        assertTrue(ServerSecurity.isOnExternalStorage("/storage"))
        assertTrue(ServerSecurity.isOnExternalStorage("/sdcard/Download"))
        assertTrue(ServerSecurity.isOnExternalStorage("/sdcard"))
        // Privat aplikasi lain tak pernah eksternal (penjaga #1811).
        assertFalse(ServerSecurity.isOnExternalStorage("/data/data/com.other.app/files"))
        assertFalse(ServerSecurity.isOnExternalStorage("/data/user/0/com.tasirin.httpdownloadmanager/files/downloads"))
        // Awalan wajib batas segmen.
        assertFalse(ServerSecurity.isOnExternalStorage("/storageevil/Download"))
        assertFalse(ServerSecurity.isOnExternalStorage("/sdcardx"))
        assertFalse(ServerSecurity.isOnExternalStorage("/system/media"))
        assertFalse(ServerSecurity.isOnExternalStorage(""))
        assertFalse(ServerSecurity.isOnExternalStorage("/"))
    }

    @Test
    fun isKnownPublishDir_hanyaKandidatDanSubfoldernya() {
        // Nilai harapan dibuktikan port Python 1:1 (maraton putaran
        // 4, port_1838.py, 10/10) sebelum asersi ini ditulis.
        val known = setOf(
            "/data/user/0/com.tasirin.httpdownloadmanager/files/downloads",
            "/storage/emulated/0/Download",
            "/storage/emulated/0/FolderTeks",
            "/storage/emulated/0/Kustom",
            "/storage/emulated/0/FolderLama"
        )
        // Kandidat persis + subfolder organize di dalamnya.
        assertTrue(ServerSecurity.isKnownPublishDir("/storage/emulated/0/Download", known))
        assertTrue(ServerSecurity.isKnownPublishDir("/storage/emulated/0/Download/Videos", known))
        assertTrue(ServerSecurity.isKnownPublishDir("/storage/emulated/0/FolderLama", known))
        assertTrue(ServerSecurity.isKnownPublishDir("/storage/emulated/0/FolderTeks", known))
        // Folder asing di penyimpanan yang sama BUKAN kandidat.
        assertFalse(ServerSecurity.isKnownPublishDir("/storage/emulated/0/DCIM", known))
        assertFalse(ServerSecurity.isKnownPublishDir("/storage/emulated/0/Android/data/com.other.app/files", known))
        // Awalan wajib batas segmen: DownloadEvil bukan Download.
        assertFalse(ServerSecurity.isKnownPublishDir("/storage/emulated/0/DownloadEvil", known))
        // Kandidat kosong menolak semuanya.
        assertFalse(ServerSecurity.isKnownPublishDir("/storage/emulated/0/Download", emptySet()))
    }

    @Test
    fun hasEscapingSymlink_pohonNormalDanSymlinkKeDalam() {
        val rootDir = root()
        val sub = File(rootDir, "sub").apply { mkdirs() }
        File(sub, "a.txt").writeText("x")
        val roots = listOf(rootDir.canonicalPath)
        assertFalse(ServerSecurity.hasEscapingSymlink(rootDir, roots))
        // Symlink direktori ke target yang masih di dalam root: aman.
        val inside = File(rootDir, "inside").apply { mkdirs() }
        java.nio.file.Files.createSymbolicLink(
            File(rootDir, "link-in").toPath(), inside.toPath()
        )
        assertFalse(ServerSecurity.hasEscapingSymlink(rootDir, roots))
    }

    @Test
    fun hasEscapingSymlink_folderTakBisaDiListDianggapBerbahaya() {
        // Issue #1096: KDoc menjanjikan gagal-tertutup — ketidakmampuan
        // memverifikasi anak dianggap berbahaya. Folder yang listFiles-
        // nya null (galat I/O/izin) tak boleh dilewati diam-diam.
        val rootDir = root()
        val unlistable = object : File(rootDir, "sub") {
            override fun listFiles(): Array<File>? = null
        }
        assertTrue(
            ServerSecurity.hasEscapingSymlink(unlistable, listOf(rootDir.canonicalPath))
        )
    }

    @Test
    fun hasEscapingFileSymlink_symlinkFileKeLuarRoot() {
        // Issue #1582: fallback salin move mengikuti symlink file —
        // direktori berisi symlink file ke luar root wajib ditolak.
        val rootDir = root()
        val sub = File(rootDir, "sub").apply { mkdirs() }
        File(sub, "biasa.txt").writeText("x")
        val roots = listOf(rootDir.canonicalPath)
        assertFalse(ServerSecurity.hasEscapingFileSymlink(rootDir, roots))
        // Symlink file ke target di DALAM root: aman.
        java.nio.file.Files.createSymbolicLink(
            File(sub, "link-dalam").toPath(), File(sub, "biasa.txt").toPath()
        )
        assertFalse(ServerSecurity.hasEscapingFileSymlink(rootDir, roots))
        // Symlink file ke target di LUAR root: berbahaya.
        val outside = tmp.newFolder("outside")
        val rahasia = File(outside, "rahasia.pdf").apply { writeText("rahasia") }
        java.nio.file.Files.createSymbolicLink(
            File(sub, "link-luar").toPath(), rahasia.toPath()
        )
        assertTrue(ServerSecurity.hasEscapingFileSymlink(rootDir, roots))
        // ...tetapi guard direktori lama sengaja TIDAK menilainya
        // (menghapus symlink file hanya melepas tautan): delete atas
        // pohon ini tetap lolos guard itu.
        assertFalse(ServerSecurity.hasEscapingSymlink(rootDir, roots))
    }

    @Test
    fun hasEscapingFileSymlink_symlinkPutusDianggapBerbahaya() {
        // Issue #2076 (susulan #2060): canonicalFile JVM mengembalikan
        // path tautan sendiri untuk symlink putus, jadi vonis kanonikal
        // salah "aman" — anak yang tak exists() wajib berbahaya.
        val rootDir = root()
        val sub = File(rootDir, "sub").apply { mkdirs() }
        File(sub, "biasa.txt").writeText("x")
        val roots = listOf(rootDir.canonicalPath)
        assertFalse(ServerSecurity.hasEscapingFileSymlink(rootDir, roots))
        val outside = tmp.newFolder("outside")
        // Symlink putus ke target di LUAR root: berbahaya.
        java.nio.file.Files.createSymbolicLink(
            File(sub, "link-putus-luar").toPath(),
            File(outside, "tak-ada.mp4").toPath()
        )
        assertTrue(ServerSecurity.hasEscapingFileSymlink(rootDir, roots))
        // Symlink putus ke target di DALAM root pun berbahaya
        // (fail-closed seperti isSingleFileEscaping #2060): target
        // yang tak ada tak bisa diverifikasi. Nama folder wajib beda
        // dari root() pertama: newFolder("root") kedua melempar
        // IOException karena nama sudah ada.
        val rootDir2 = tmp.newFolder("root2")
        val sub2 = File(rootDir2, "sub").apply { mkdirs() }
        java.nio.file.Files.createSymbolicLink(
            File(sub2, "link-putus-dalam").toPath(),
            File(rootDir2, "tak-ada.txt").toPath()
        )
        assertTrue(
            ServerSecurity.hasEscapingFileSymlink(rootDir2, listOf(rootDir2.canonicalPath))
        )
    }

    @Test
    fun isSingleFileEscaping_symlinkBerkasTunggalKeLuarRoot() {
        // Issue #2060: kedua penjaga fallback salin dijaga
        // file.isDirectory — symlink BERKAS TUNGGAL ke luar root lolos
        // sampai copyTo yang mengikuti tautan. Vonis baru ini menilai
        // kanonikal berkas itu sendiri.
        val rootDir = root()
        val roots = listOf(rootDir.canonicalPath)
        val biasa = File(rootDir, "biasa.txt").apply { writeText("x") }
        assertFalse(ServerSecurity.isSingleFileEscaping(biasa, roots))
        // Symlink berkas ke target di DALAM root: aman menurut vonis
        // ini (isinya memang milik root; lapisan NO_FOLLOW di call-site
        // yang menolak menyalinnya sebagai berkas biasa).
        java.nio.file.Files.createSymbolicLink(
            File(rootDir, "link-dalam").toPath(), biasa.toPath()
        )
        assertFalse(
            ServerSecurity.isSingleFileEscaping(File(rootDir, "link-dalam"), roots)
        )
        // Symlink berkas ke target di LUAR root: berbahaya.
        val outside = tmp.newFolder("outside")
        val rahasia = File(outside, "rahasia.pdf").apply { writeText("rahasia") }
        java.nio.file.Files.createSymbolicLink(
            File(rootDir, "link-luar").toPath(), rahasia.toPath()
        )
        assertTrue(
            ServerSecurity.isSingleFileEscaping(File(rootDir, "link-luar"), roots)
        )
        // Jebakan awalan nama: root-evil bukan di dalam root.
        val evil = tmp.newFolder("root-evil")
        val jebakan = File(evil, "jebakan.txt").apply { writeText("y") }
        java.nio.file.Files.createSymbolicLink(
            File(rootDir, "link-jebakan").toPath(), jebakan.toPath()
        )
        assertTrue(
            ServerSecurity.isSingleFileEscaping(File(rootDir, "link-jebakan"), roots)
        )
        // Symlink putus ke target di luar root tetap berbahaya
        // (kanonikalnya tetap di luar root).
        java.nio.file.Files.createSymbolicLink(
            File(rootDir, "link-putus").toPath(),
            File(outside, "tak-ada.txt").toPath()
        )
        assertTrue(
            ServerSecurity.isSingleFileEscaping(File(rootDir, "link-putus"), roots)
        )
    }

    @Test
    fun isDanglingSymlinkPath_tautanPutusDibedakanDariNamaBelumAda() {
        // Issue #2210: canonicalFile JVM mengembalikan path tautan
        // itu sendiri untuk symlink putus, jadi vonis kanonik atasnya
        // butuh penjaga eksistensi eksplisit — penjaga ini (murni
        // java.io: tautan putus muncul di daftar induknya, nama yang
        // belum ada tidak).
        val rootDir = root()
        val biasa = File(rootDir, "biasa.txt").apply { writeText("x") }
        assertFalse(ServerSecurity.isDanglingSymlinkPath(biasa.absolutePath))
        // Nama yang memang belum ada: bukan tautan putus.
        assertFalse(ServerSecurity.isDanglingSymlinkPath(File(rootDir, "belum-ada").absolutePath))
        assertFalse(
            ServerSecurity.isDanglingSymlinkPath(File(rootDir, "belum-ada/sub").absolutePath)
        )
        // Symlink ke target yang ada: bukan putus (berkas maupun dir).
        java.nio.file.Files.createSymbolicLink(
            File(rootDir, "link-hidup").toPath(), biasa.toPath()
        )
        assertFalse(ServerSecurity.isDanglingSymlinkPath(File(rootDir, "link-hidup").absolutePath))
        val sub = File(rootDir, "sub").apply { mkdirs() }
        java.nio.file.Files.createSymbolicLink(
            File(rootDir, "link-dir").toPath(), sub.toPath()
        )
        assertFalse(ServerSecurity.isDanglingSymlinkPath(File(rootDir, "link-dir").absolutePath))
        // Symlink putus (target tak ada): putus — ke berkas maupun
        // ke direktori.
        java.nio.file.Files.createSymbolicLink(
            File(rootDir, "link-putus").toPath(),
            File(rootDir, "tak-ada.txt").toPath()
        )
        assertTrue(ServerSecurity.isDanglingSymlinkPath(File(rootDir, "link-putus").absolutePath))
        java.nio.file.Files.createSymbolicLink(
            File(rootDir, "link-putus-dir").toPath(),
            File(rootDir, "tak-ada-dir").toPath()
        )
        assertTrue(
            ServerSecurity.isDanglingSymlinkPath(File(rootDir, "link-putus-dir").absolutePath)
        )
        // Tautan putus di TENGAH jalan: komponen akhirnya pun putus.
        assertTrue(
            ServerSecurity.isDanglingSymlinkPath(
                File(rootDir, "link-putus-dir/sub").absolutePath
            )
        )
        // Path relatif: bukan vonis penjaga ini.
        assertFalse(ServerSecurity.isDanglingSymlinkPath("relatif/link-putus"))
    }

    @Test
    fun hasEscapingSymlink_symlinkDirektoriKeLuarRoot() {
        val rootDir = root()
        File(rootDir, "sub").mkdirs()
        val outside = tmp.newFolder("outside")
        File(outside, "penting.txt").writeText("jangan hapus")
        java.nio.file.Files.createSymbolicLink(
            File(rootDir, "sub/link-out").toPath(), outside.toPath()
        )
        assertTrue(
            ServerSecurity.hasEscapingSymlink(rootDir, listOf(rootDir.canonicalPath))
        )
    }

    @Test
    fun hasEscapingSymlink_symlinkDirektoriPutusDianggapBerbahaya() {
        // Issue #2076 (susulan #2060): tautan putus ke direktori
        // bernilai isDirectory == false, jadi dulu dilewati continue
        // tanpa pernah dikanonikkan — vonis salah "aman" walau
        // targetnya (yang dibuat belakangan) di luar root.
        val rootDir = root()
        File(rootDir, "sub").mkdirs()
        val roots = listOf(rootDir.canonicalPath)
        assertFalse(ServerSecurity.hasEscapingSymlink(rootDir, roots))
        val outside = tmp.newFolder("outside")
        // Symlink putus ke direktori di LUAR root: berbahaya.
        java.nio.file.Files.createSymbolicLink(
            File(rootDir, "link-putus-dir").toPath(),
            File(outside, "tak-ada-dir").toPath()
        )
        assertTrue(ServerSecurity.hasEscapingSymlink(rootDir, roots))
        // Tautan putus ke BERKAS pun ditolak di penjaga ini
        // (fail-closed: target tak terverifikasi, lihat KDoc).
        // Nama folder wajib beda dari root() pertama: newFolder
        // ("root") kedua melempar IOException karena nama sudah ada.
        val rootDir2 = tmp.newFolder("root2")
        java.nio.file.Files.createSymbolicLink(
            File(rootDir2, "link-putus-berkas").toPath(),
            File(outside, "tak-ada.mp4").toPath()
        )
        assertTrue(
            ServerSecurity.hasEscapingSymlink(rootDir2, listOf(rootDir2.canonicalPath))
        )
    }

    @Test
    fun isFileNameValid_menolakSeparatorDanTraversal() {
        assertTrue(ServerSecurity.isFileNameValid("video.mp4"))
        assertTrue(ServerSecurity.isFileNameValid("file (1).mp4"))
        assertFalse(ServerSecurity.isFileNameValid(""))
        assertFalse(ServerSecurity.isFileNameValid("   "))
        assertFalse(ServerSecurity.isFileNameValid("a/b.mp4"))
        assertFalse(ServerSecurity.isFileNameValid("a\\b.mp4"))
        assertFalse(ServerSecurity.isFileNameValid(".."))
        assertFalse(ServerSecurity.isFileNameValid("../x.mp4"))
        assertFalse(ServerSecurity.isFileNameValid("..\\x.mp4"))
        assertFalse(ServerSecurity.isFileNameValid("video."))
        assertFalse(ServerSecurity.isFileNameValid("video "))
        assertFalse(ServerSecurity.isFileNameValid("..."))
    }

    @Test
    fun visibleFsEntries_browseOnlyHanyaFolder() {
        // Issue #1585: nama/ukuran/mtime berkas di luar root yang
        // diizinkan tak boleh tampil di listing browse-only — hanya
        // folder (navigasi menuju root) yang tampil.
        val r = root()
        val folder = File(r, "sub").apply { mkdirs() }
        val berkas = File(r, "rahasia.mp4").apply { writeText("x") }
        val semua = listOf(folder, berkas)
        assertEquals(listOf(folder), ServerSecurity.visibleFsEntries(false, semua))
        assertEquals(semua, ServerSecurity.visibleFsEntries(true, semua))
        assertEquals(emptyList<File>(), ServerSecurity.visibleFsEntries(false, listOf(berkas)))
    }

    @Test
    fun isFileNameValid_menolakNamaMelebihi255Byte() {
        // Issue #1593: batas filesystem 255 byte, diukur UTF-8 — bukan
        // karakter (200 char CJK = 600 byte tetap gagal ENAMETOOLONG).
        assertTrue(ServerSecurity.isFileNameValid("a".repeat(255)))
        assertFalse(ServerSecurity.isFileNameValid("a".repeat(256)))
        assertFalse(ServerSecurity.isFileNameValid("a".repeat(5000)))
        assertFalse(ServerSecurity.isFileNameValid("中".repeat(200)))
        assertTrue(ServerSecurity.isFileNameValid("中".repeat(85))) // 255 byte
        assertFalse(ServerSecurity.isFileNameValid("中".repeat(86))) // 258 byte
        assertTrue(ServerSecurity.isFileNameValid("video.mp4"))
    }

    @Test
    fun isFileNameValid_menolakKontrolDanPemformatArah() {
        // Huruf Unicode biasa tetap sah (issue #1139 hanya menyasar
        // kontrol + pemformat arah, selaras saringan nama upload).
        assertTrue(ServerSecurity.isFileNameValid("vidéo.mp4"))
        // U+202E membalik tampilan nama (ekstensi tersamar).
        assertFalse(ServerSecurity.isFileNameValid("video\u202Emp4.exe"))
        assertFalse(ServerSecurity.isFileNameValid("video\u200F.mp4"))
        assertFalse(ServerSecurity.isFileNameValid("video\u2066.mp4"))
        // Karakter kontrol ISO, termasuk baris baru dan DEL.
        assertFalse(ServerSecurity.isFileNameValid("a\nb.mp4"))
        assertFalse(ServerSecurity.isFileNameValid("video\u007F.mp4"))
    }

    @Test
    fun aesGcmSeal_roundtripDanGagalTertutup() {
        val secret = "uji123"
        val raw = "f:/storage/emulated/0/WhatsApp/Media/video.mp4"
        val sealed = ServerSecurity.aesGcmSeal(secret, raw)
        // IV 12 + ciphertext (panjang plaintext) + tag 16.
        assertEquals(12 + raw.toByteArray(Charsets.UTF_8).size + 16, sealed.size)
        assertEquals(raw, ServerSecurity.aesGcmUnseal(secret, sealed))
        // IV acak: dua segel plaintext sama berbeda byte, keduanya terbuka.
        val sealed2 = ServerSecurity.aesGcmSeal(secret, raw)
        assertFalse(sealed.contentEquals(sealed2))
        assertEquals(raw, ServerSecurity.aesGcmUnseal(secret, sealed2))
        // Secret lain (ganti PIN / rotate) -> token lama tak terbuka.
        assertNull(ServerSecurity.aesGcmUnseal("secret-lain", sealed))
        assertNull(ServerSecurity.aesGcmUnseal("", sealed))
        // Satu byte dirusak (ciphertext/tag) -> tag GCM gagal.
        val tampered = sealed.copyOf().also { it[it.size - 1] = (it[it.size - 1].toInt() xor 0x01).toByte() }
        assertNull(ServerSecurity.aesGcmUnseal(secret, tampered))
        val tamperedIv = sealed.copyOf().also { it[0] = (it[0].toInt() xor 0x01).toByte() }
        assertNull(ServerSecurity.aesGcmUnseal(secret, tamperedIv))
        // Blob terpotong / kosong -> null, bukan exception.
        assertNull(ServerSecurity.aesGcmUnseal(secret, sealed.copyOf(20)))
        assertNull(ServerSecurity.aesGcmUnseal(secret, ByteArray(0)))
        assertNull(ServerSecurity.aesGcmUnseal(secret, ByteArray(28)))
    }

    @Test
    fun deleteGatePublishedFile_hanyaRootTulisAtauTerbitanDikenal() {
        // Issue #1912: komposisi isPublishedFileAllowed yang kini
        // murni — komponennya (isCanonicalAllowed, isOnExternalStorage,
        // isKnownPublishDir) sudah teruji sendiri; di sini vonis
        // gabungannya yang dikunci.
        val roots = listOf(
            "/storage/emulated/0/Download",
            "/data/user/0/com.tasirin.httpdownloadmanager/files/downloads"
        )
        val known = setOf("/storage/emulated/0/Download", "/storage/emulated/0/FolderTeks")
        // Di bawah root tulis saat ini.
        assertTrue(ServerSecurity.isPublishedFileAllowedPure("/storage/emulated/0/Download/film.mp4", "/storage/emulated/0/Download", roots, known))
        // Root itu sendiri (isCanonicalAllowed menerima target == root).
        assertTrue(ServerSecurity.isPublishedFileAllowedPure("/storage/emulated/0/Download", "/storage/emulated/0", roots, known))
        // Di luar root, induk terbitan dikenal di penyimpanan eksternal.
        assertTrue(ServerSecurity.isPublishedFileAllowedPure("/storage/emulated/0/FolderTeks/film.mp4", "/storage/emulated/0/FolderTeks", roots, known))
        // Di luar root dan di luar kandidat, tanpa induk dikenal.
        assertFalse(ServerSecurity.isPublishedFileAllowedPure("/storage/emulated/0/DCIM/foto.mp4", "/storage/emulated/0/DCIM", roots, known))
        // Induk privat aplikasi lain tak pernah lolos.
        assertFalse(ServerSecurity.isPublishedFileAllowedPure("/data/data/com.other.app/files/x", "/data/data/com.other.app/files", roots, known))
        // Batas segmen: DownloadEvil bukan Download.
        assertFalse(ServerSecurity.isPublishedFileAllowedPure("/storage/emulated/0/DownloadEvil/film.mp4", "/storage/emulated/0/DownloadEvil", roots, known))
        // Tanpa root dan tanpa kandidat sama sekali.
        assertFalse(ServerSecurity.isPublishedFileAllowedPure("/storage/emulated/0/Download/film.mp4", "/storage/emulated/0/Download", emptyList(), emptySet()))
        // Fail-closed: kanonik tak terbaca.
        assertFalse(ServerSecurity.isPublishedFileAllowedPure(null, "/storage/emulated/0/Download", roots, known))
        // Fail-closed: induk tak terbaca dan di luar root.
        assertFalse(ServerSecurity.isPublishedFileAllowedPure("/storage/emulated/0/DCIM/foto.mp4", null, roots, known))
    }

    @Test
    fun deleteGateAuthority_hanyaMediaStoreDanSafDocuments() {
        // Issue #1912: tabel routing isOwnedContentUri sebagai partisi
        // — tiap otoritas dikenal tepat satu predikat yang true.
        assertTrue(ServerSecurity.isMediaStoreDeleteAuthority("media"))
        assertFalse(ServerSecurity.isSafDocumentsDeleteAuthority("media"))
        assertTrue(ServerSecurity.isSafDocumentsDeleteAuthority("com.android.externalstorage.documents"))
        assertFalse(ServerSecurity.isMediaStoreDeleteAuthority("com.android.externalstorage.documents"))
        assertTrue(ServerSecurity.isSafDocumentsDeleteAuthority("com.android.providers.downloads.documents"))
        assertFalse(ServerSecurity.isMediaStoreDeleteAuthority("com.android.providers.downloads.documents"))
        // Otoritas lain, kosong, dan null ditolak kedua predikat.
        assertFalse(ServerSecurity.isMediaStoreDeleteAuthority("com.other.app.provider"))
        assertFalse(ServerSecurity.isSafDocumentsDeleteAuthority("com.other.app.provider"))
        assertFalse(ServerSecurity.isMediaStoreDeleteAuthority("com.android.contacts"))
        assertFalse(ServerSecurity.isSafDocumentsDeleteAuthority("com.android.contacts"))
        assertFalse(ServerSecurity.isMediaStoreDeleteAuthority(""))
        assertFalse(ServerSecurity.isSafDocumentsDeleteAuthority(""))
        assertFalse(ServerSecurity.isMediaStoreDeleteAuthority(null))
        assertFalse(ServerSecurity.isSafDocumentsDeleteAuthority(null))
    }

    @Test
    fun deleteGateUriShape_hanyaSatuItem() {
        // Issue #2811, ekspektasi port-storage-maraton6.py: koleksi
        // MediaStore tanpa id dan pohon SAF polos ditolak bentuknya.
        val esp = "com.android.externalstorage.documents"
        assertFalse(ServerSecurity.isSingleItemContentUriShape(
            "media", listOf("external", "downloads")))
        assertTrue(ServerSecurity.isSingleItemContentUriShape(
            "media", listOf("external", "downloads", "123")))
        assertFalse(ServerSecurity.isSingleItemContentUriShape(
            "media", listOf("external", "file", "0")))
        assertFalse(ServerSecurity.isSingleItemContentUriShape(
            esp, listOf("tree", "primary:Download")))
        assertTrue(ServerSecurity.isSingleItemContentUriShape(
            esp, listOf("document", "primary:Download/film.mp4")))
        assertTrue(ServerSecurity.isSingleItemContentUriShape(
            esp, listOf("tree", "primary:Download", "document",
                "primary:Download/film.mp4")))
        assertFalse(ServerSecurity.isSingleItemContentUriShape(
            "com.other.app.provider", listOf("document", "x")))
        assertFalse(ServerSecurity.isSingleItemContentUriShape("media", emptyList()))
    }

    @Test
    fun deleteGateMediaStoreOwner_hanyaPaketSendiri() {
        // Issue #1912: baris MediaStore hanya milik aplikasi bila
        // OWNER_PACKAGE_NAME sama dengan paket aplikasi.
        val pkg = "com.tasirin.httpdownloadmanager"
        assertTrue(ServerSecurity.isMediaStoreOwnerMatch(pkg, pkg))
        assertFalse(ServerSecurity.isMediaStoreOwnerMatch("com.other.app", pkg))
        assertFalse(ServerSecurity.isMediaStoreOwnerMatch(null, pkg))
        assertFalse(ServerSecurity.isMediaStoreOwnerMatch("", pkg))
    }

    @Test
    fun deleteGatePersistedGrant_uriPersisAtauDiBawahPohon() {
        // Issue #1912: hibah SAF persisten — URI persis yang dihibahkan
        // atau dokumen di bawah pohon yang dihibahkan.
        val doc = "primary:Download/film.mp4"
        val tree = "primary:Download"
        val esp = "com.android.externalstorage.documents"
        val uri = "content://com.android.externalstorage.documents/document/primary%3ADownload%2Ffilm.mp4"
        val treeUri = "content://com.android.externalstorage.documents/tree/primary%3ADownload"
        // Hibah dokumen tunggal: URI persis.
        assertTrue(ServerSecurity.isUriUnderPersistedGrant(uri, esp, listOf(uri to esp), doc, emptyList()))
        // Hibah pohon: anak di bawahnya, dan pohon itu sendiri.
        assertTrue(ServerSecurity.isUriUnderPersistedGrant(uri, esp, emptyList(), doc, listOf(tree to esp)))
        assertTrue(ServerSecurity.isUriUnderPersistedGrant(uri, esp, emptyList(), tree, listOf(tree to esp)))
        // Tanpa hibah apa pun.
        assertFalse(ServerSecurity.isUriUnderPersistedGrant(uri, esp, emptyList(), doc, emptyList()))
        // Hibah pohon TIDAK cocok lewat cabang URI persis (harus lewat ID pohon).
        assertFalse(ServerSecurity.isUriUnderPersistedGrant(uri, esp, listOf(treeUri to esp), doc, emptyList()))
        // Di bawah pohon lain, dan batas segmen (Download2 bukan Download).
        assertFalse(ServerSecurity.isUriUnderPersistedGrant(uri, esp, emptyList(), "primary:DCIM/foto.mp4", listOf(tree to esp)))
        assertFalse(ServerSecurity.isUriUnderPersistedGrant(uri, esp, emptyList(), "primary:Download2/film.mp4", listOf(tree to esp)))
        // Issue #2751, ekspektasi port-2751.py: hibah provider lain
        // ber-docId/URI sama tak membuktikan kepemilikan, segmen ..
        // keluar pohon ditolak, otoritas target null tak cocok.
        assertFalse(ServerSecurity.isUriUnderPersistedGrant(uri, esp, listOf(uri to "com.other.provider"), doc, emptyList()))
        assertFalse(ServerSecurity.isUriUnderPersistedGrant(uri, esp, emptyList(), doc, listOf(tree to "com.other.provider")))
        assertFalse(ServerSecurity.isUriUnderPersistedGrant(uri, esp, emptyList(), "primary:Download/../DCIM/korban.jpg", listOf(tree to esp)))
        assertFalse(ServerSecurity.isUriUnderPersistedGrant(uri, null, listOf(uri to esp), doc, listOf(tree to esp)))
        // Issue #2816: docId FAT beda kapital di bawah hibahnya
        // sah; primer tetap peka kapital; hibah dokumen tunggal
        // cocok lewat docId walau bentuk URI-nya beda pengkodean.
        assertTrue(ServerSecurity.isDocumentIdUnderTree(
            "6EC3-C749:download/film.mp4", "6EC3-C749:Download"))
        assertFalse(ServerSecurity.isDocumentIdUnderTree(
            "primary:download/film.mp4", "primary:Download"))
        assertTrue(ServerSecurity.isUriUnderPersistedGrant(
            "content://com.android.externalstorage.documents/tree/primary%3ADownload/document/primary%3ADownload%2Ffilm.mp4",
            esp, emptyList(), doc, emptyList(),
            listOf(doc to esp)))
        assertFalse(ServerSecurity.isUriUnderPersistedGrant(
            uri, esp, emptyList(), "primary:Download/lain.mp4",
            emptyList(), listOf(doc to esp)))
    }

    @Test
    fun deleteGateWiring_fileSaverMemakaiPredikatMurni() {
        // Issue #1912: predikat di atas bukan kode mati — keempat
        // fungsi gerbang hapus FileSaver wajib mendelegasikan vonisnya
        // ke sana (bukan logika inline sendiri).
        val found = SourceLocator.findSource("src/main/java/com/tasirin/httpdownloadmanager/util/FileSaver.kt")
        assertTrue("FileSaver.kt tidak ditemukan", found != null)
        val src = found!!.readText()
        assertTrue(src.contains("ServerSecurity.isPublishedFileAllowedPure("))
        assertTrue(src.contains("ServerSecurity.isMediaStoreDeleteAuthority("))
        assertTrue(src.contains("ServerSecurity.isSafDocumentsDeleteAuthority("))
        assertTrue(src.contains("ServerSecurity.isMediaStoreOwnerMatch("))
        assertTrue(src.contains("ServerSecurity.isUriUnderPersistedGrant("))
    }

    // -- Issue #2109: hapus/salin terverifikasi per-anak ----------

    /** Penyalin polos untuk uji traversal: mengikuti symlink seperti
     *  `copyTo` — vonis traversal wajib menolak SEBELUM penyalin ini
     *  dipanggil untuk anak berbahaya. */
    private fun salinBiasa(): (File, File) -> Boolean =
        { src, dst -> runCatching { src.copyTo(dst); true }.getOrDefault(false) }

    /** Penyalin peniru `O_NOFOLLOW` untuk uji JVM (Os di JVM hanya
     *  stub): menolak symlink apa pun, menyalin berkas biasa. */
    private fun salinTanpaFollow(): (File, File) -> Boolean =
        { src, dst ->
            if (java.nio.file.Files.isSymbolicLink(src.toPath())) false
            else runCatching { src.copyTo(dst); true }.getOrDefault(false)
        }

    @Test
    fun deleteTreeVerified_pohonBiasaTerhapusUtuh() {
        val rootDir = root()
        val film = File(rootDir, "Film").apply { mkdirs() }
        val sub = File(film, "sub").apply { mkdirs() }
        File(film, "a.txt").writeText("a")
        File(sub, "b.txt").writeText("b")
        assertTrue(ServerSecurity.deleteTreeVerified(film, listOf(rootDir.canonicalPath)))
        assertFalse(film.exists())
        assertTrue(rootDir.exists())
    }

    @Test
    fun deleteTreeVerified_symlinkDirektoriBersarangKeLuarRootKorbanUtuh() {
        // Issue #2109, keadaan sesudah penukaran: subdirektori asli
        // sudah ditukar symlink ke folder korban di luar root. Hapus
        // terverifikasi wajib hanya melepas tautannya — isi korban
        // tetap utuh — sementara deleteRecursively polos mengikuti
        // tautan itu dan menghapus isi korban.
        val rootDir = root()
        val film = File(rootDir, "Film").apply { mkdirs() }
        File(film, "biasa.txt").writeText("biasa")
        val outside = tmp.newFolder("outside")
        val rahasia = File(outside, "rahasia.pdf").apply { writeText("rahasia") }
        java.nio.file.Files.createSymbolicLink(
            File(film, "tautan").toPath(), outside.toPath()
        )
        assertTrue(ServerSecurity.deleteTreeVerified(film, listOf(rootDir.canonicalPath)))
        assertFalse(film.exists())
        assertTrue(rahasia.exists())
        assertEquals("rahasia", rahasia.readText())
    }

    @Test
    fun deleteTreeVerified_symlinkDirektoriKeDalamRootHanyaTautannyaYangLepas() {
        // Issue #2109: symlink direktori ke target DI DALAM root pun
        // tidak ditelusuri — hanya tautannya yang dilepas, isi target
        // tidak lagi ikut terhapus seperti deleteRecursively dulu.
        val rootDir = root()
        val keep = File(rootDir, "keep").apply { mkdirs() }
        File(keep, "jangan-hapus.txt").writeText("penting")
        val film = File(rootDir, "Film").apply { mkdirs() }
        java.nio.file.Files.createSymbolicLink(
            File(film, "tautan").toPath(), keep.toPath()
        )
        assertTrue(ServerSecurity.deleteTreeVerified(film, listOf(rootDir.canonicalPath)))
        assertFalse(film.exists())
        assertEquals("penting", File(keep, "jangan-hapus.txt").readText())
    }

    @Test
    fun deleteTreeVerified_symlinkPutusDitolak() {
        // Issue #2109 + #2076: tautan putus targetnya tak terverifikasi,
        // jadi hapus gagal-tertutup walau melepas tautannya aman.
        val rootDir = root()
        val film = File(rootDir, "Film").apply { mkdirs() }
        java.nio.file.Files.createSymbolicLink(
            File(film, "link-putus").toPath(),
            File(rootDir, "tak-ada.mp4").toPath()
        )
        assertFalse(ServerSecurity.deleteTreeVerified(film, listOf(rootDir.canonicalPath)))
        assertTrue(film.exists())
        assertTrue(java.nio.file.Files.isSymbolicLink(File(film, "link-putus").toPath()))
    }

    @Test
    fun copyTreeVerified_pohonBiasaTersalinUtuh() {
        val rootDir = root()
        val film = File(rootDir, "Film").apply { mkdirs() }
        val sub = File(film, "sub").apply { mkdirs() }
        File(film, "a.txt").writeText("a")
        File(sub, "b.txt").writeText("b")
        val dst = File(rootDir.parentFile, "Salinan")
        assertNotNull(
            ServerSecurity.copyTreeVerified(
                film, dst, listOf(rootDir.canonicalPath), salinBiasa()
            )
        )
        assertEquals("a", File(dst, "a.txt").readText())
        assertEquals("b", File(dst, "sub/b.txt").readText())
        assertTrue(film.exists())
    }

    @Test
    fun copyTreeVerified_symlinkDirektoriBersarangKeLuarRootDitolakKorbanTakTersalin() {
        // Issue #2109, keadaan sesudah penukaran: salin wajib ditolak
        // sebelum isi korban terbaca — copyRecursively polos menyalin
        // isi target luar sebagai berkas biasa di dalam root.
        val rootDir = root()
        val film = File(rootDir, "Film").apply { mkdirs() }
        File(film, "biasa.txt").writeText("biasa")
        val outside = tmp.newFolder("outside")
        File(outside, "rahasia.pdf").writeText("rahasia")
        java.nio.file.Files.createSymbolicLink(
            File(film, "tautan").toPath(), outside.toPath()
        )
        val dst = File(rootDir.parentFile, "Salinan")
        assertNull(
            ServerSecurity.copyTreeVerified(
                film, dst, listOf(rootDir.canonicalPath), salinBiasa()
            )
        )
        assertFalse(File(dst, "tautan").exists())
        assertFalse(File(dst, "tautan/rahasia.pdf").exists())
    }

    @Test
    fun copyTreeVerified_symlinkBerkasKeLuarRootDitolakSebelumPenyalinDipanggil() {
        // Issue #2109: vonis traversal wajib menolak symlink berkas ke
        // luar root SEBELUM penyalin dipanggil — dibuktikan dengan
        // penyalin pencatat yang mengikuti symlink (copyTo polos).
        val rootDir = root()
        val film = File(rootDir, "Film").apply { mkdirs() }
        File(film, "biasa.txt").writeText("biasa")
        val outside = tmp.newFolder("outside")
        val rahasia = File(outside, "rahasia.pdf").apply { writeText("rahasia") }
        java.nio.file.Files.createSymbolicLink(
            File(film, "link-luar").toPath(), rahasia.toPath()
        )
        val dst = File(rootDir.parentFile, "Salinan")
        val disalin = mutableListOf<String>()
        val pencatat: (File, File) -> Boolean = { src, d ->
            disalin.add(src.absolutePath)
            runCatching { src.copyTo(d); true }.getOrDefault(false)
        }
        assertNull(
            ServerSecurity.copyTreeVerified(
                film, dst, listOf(rootDir.canonicalPath), pencatat
            )
        )
        assertTrue(disalin.none { it.endsWith("link-luar") })
        assertFalse(File(dst, "link-luar").exists())
    }

    @Test
    fun copyTreeVerified_symlinkBerkasKeDalamRootDitolakPenyalinTanpaFollow() {
        // Issue #2109 + #2060: symlink berkas ke DALAM root lolos vonis
        // kanonikal (isinya memang milik root), tetapi penyalin
        // tanpa-follow di produksi menolak menyalinnya sebagai berkas
        // biasa — salinan gagal-tertutup, bukan menyalin isi tautan.
        val rootDir = root()
        val biasa = File(rootDir, "biasa.txt").apply { writeText("biasa") }
        val film = File(rootDir, "Film").apply { mkdirs() }
        java.nio.file.Files.createSymbolicLink(
            File(film, "link-dalam").toPath(), biasa.toPath()
        )
        val dst = File(rootDir.parentFile, "Salinan")
        assertNull(
            ServerSecurity.copyTreeVerified(
                film, dst, listOf(rootDir.canonicalPath), salinTanpaFollow()
            )
        )
    }

    @Test
    fun copyTreeVerified_targetSudahAdaMelemparFileAlreadyExists() {
        // Issue #2109 + #177: tujuan tingkat atas yang sudah ada wajib
        // melempar seperti copyRecursively(overwrite = false), supaya
        // pembersih pemanggil tidak menghapus berkas tujuan yang sah.
        val rootDir = root()
        val film = File(rootDir, "Film").apply { mkdirs() }
        File(film, "a.txt").writeText("a")
        val dst = File(rootDir.parentFile, "Salinan").apply { mkdirs() }
        File(dst, "milik-orang.txt").writeText("jangan-hapus")
        try {
            ServerSecurity.copyTreeVerified(
                film, dst, listOf(rootDir.canonicalPath), salinBiasa()
            )
            fail("target yang sudah ada wajib melempar FileAlreadyExistsException")
        } catch (e: kotlin.io.FileAlreadyExistsException) {
            // Diharapkan: pelindung #177.
        }
        assertEquals("jangan-hapus", File(dst, "milik-orang.txt").readText())
    }

    @Test
    fun copyTreeVerified_mengembalikanHimpunanPathRelatifYangTersalin() {
        // Issue #2129: himpunan rekonsiliasi — tiap simpul yang tersalin,
        // berkas maupun direktori, relatif terhadap akar sumber.
        val rootDir = root()
        val film = File(rootDir, "Film").apply { mkdirs() }
        val sub = File(film, "sub").apply { mkdirs() }
        File(film, "a.txt").writeText("a")
        File(sub, "b.txt").writeText("b")
        val dst = File(rootDir.parentFile, "Salinan")
        val copied = ServerSecurity.copyTreeVerified(
            film, dst, listOf(rootDir.canonicalPath), salinBiasa()
        )
        assertEquals(setOf("a.txt", "sub", "sub/b.txt"), copied)
    }

    @Test
    fun copyTreeVerified_berkasTunggalMengembalikanHimpunanKosong() {
        // Issue #2129: berkas tunggal bukan anak — akarnya sendiri tidak
        // masuk himpunan; hapus berkas tunggal tak butuh rekonsiliasi.
        val rootDir = root()
        val tunggal = File(rootDir, "tunggal.mp4").apply { writeText("x") }
        val dst = File(rootDir.parentFile, "Salinan.mp4")
        val copied = ServerSecurity.copyTreeVerified(
            tunggal, dst, listOf(rootDir.canonicalPath), salinBiasa()
        )
        assertEquals(emptySet<String>(), copied)
        assertEquals("x", dst.readText())
    }

    @Test
    fun deleteTreeVerified_denganHimpunanSalin_membiarkanBerkasLahirSesudahSalin() {
        // Issue #2129: berkas yang lahir di sumber SELAMA salin tidak
        // ada di himpunan tersalin — hapus terverifikasi wajib
        // melewatinya (beserta folder induknya yang tak kosong),
        // sementara yang tersalin tetap terhapus dan hasil tetap true.
        val rootDir = root()
        val film = File(rootDir, "Film").apply { mkdirs() }
        val sub = File(film, "sub").apply { mkdirs() }
        File(film, "a.txt").writeText("a")
        File(sub, "b.txt").writeText("b")
        val dst = File(rootDir.parentFile, "Salinan")
        val copied = ServerSecurity.copyTreeVerified(
            film, dst, listOf(rootDir.canonicalPath), salinBiasa()
        )
        assertNotNull(copied)
        // Lahir sesudah jepretan salin: di akar dan di subdirektori.
        val baruAkar = File(film, "baru.part").apply { writeText("baru") }
        val baruSub = File(sub, "baru2.part").apply { writeText("baru2") }
        assertTrue(
            ServerSecurity.deleteTreeVerified(film, listOf(rootDir.canonicalPath), copied)
        )
        assertFalse(File(film, "a.txt").exists())
        assertFalse(File(sub, "b.txt").exists())
        assertTrue(baruAkar.exists())
        assertEquals("baru", baruAkar.readText())
        assertTrue(baruSub.exists())
        assertEquals("baru2", baruSub.readText())
        assertTrue(film.exists())
        assertTrue(sub.exists())
    }

    @Test
    fun deleteTreeVerified_denganHimpunanSalin_membiarkanLeluhurBerkasBaruDiSubdir() {
        // Issue #2129: newborn HANYA di subdirektori — subdir itu
        // tertinggal, dan leluhurnya (akar) wajib ikut tertinggal,
        // bukan gagal di dir.delete() karena tak kosong (kegagalan itu
        // membuat pemanggil move me-rollback target salinan).
        val rootDir = root()
        val film = File(rootDir, "Film").apply { mkdirs() }
        val sub = File(film, "sub").apply { mkdirs() }
        File(film, "a.txt").writeText("a")
        File(sub, "b.txt").writeText("b")
        val dst = File(rootDir.parentFile, "Salinan")
        val copied = ServerSecurity.copyTreeVerified(
            film, dst, listOf(rootDir.canonicalPath), salinBiasa()
        )
        assertNotNull(copied)
        val baruSub = File(sub, "baru.part").apply { writeText("baru") }
        assertTrue(
            ServerSecurity.deleteTreeVerified(film, listOf(rootDir.canonicalPath), copied)
        )
        assertFalse(File(film, "a.txt").exists())
        assertFalse(File(sub, "b.txt").exists())
        assertTrue(baruSub.exists())
        assertEquals("baru", baruSub.readText())
        assertTrue(film.exists())
        assertTrue(sub.exists())
    }
}
