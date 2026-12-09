package com.tasirin.httpdownloadmanager.download

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CustomHeaderGateTest {

    @Test
    fun `http polos membuang header kredensial`() {
        // Issue #2000: applyAuthHeaders dulu hanya menggerbang
        // Authorization — Cookie tempelan pengguna lolos plaintext
        // pada hop pertama http (perbaikan #1964 hanya menutup sisi
        // ekstraktor). Kini semua header kredensial dibuang.
        assertFalse(shouldSendCustomHeader("Cookie", false))
        assertFalse(shouldSendCustomHeader("cookie", false))
        assertFalse(shouldSendCustomHeader("Authorization", false))
        assertFalse(shouldSendCustomHeader("Proxy-Authorization", false))
        assertFalse(shouldSendCustomHeader("X-Api-Key", false))
        assertFalse(shouldSendCustomHeader("X-Auth-Token", false))
    }

    @Test
    fun `http polos mempertahankan header standar`() {
        // Issue #2000: gerbang hanya menyasar kredensial — header
        // yang dibutuhkan unduhan http sah tetap jalan.
        assertTrue(shouldSendCustomHeader("Referer", false))
        assertTrue(shouldSendCustomHeader("User-Agent", false))
        assertTrue(shouldSendCustomHeader("Range", false))
        assertTrue(shouldSendCustomHeader("Accept", false))
        assertTrue(shouldSendCustomHeader("X-Custom-Header", false))
    }

    @Test
    fun `https dan loopback mempertahankan semua header`() {
        // Issue #2000: bila Basic Auth diizinkan (https/loopback),
        // perilaku lama tak berubah — kredensial tetap terkirim.
        assertTrue(shouldSendCustomHeader("Cookie", true))
        assertTrue(shouldSendCustomHeader("Authorization", true))
        assertTrue(shouldSendCustomHeader("X-Api-Key", true))
        assertTrue(shouldSendCustomHeader("Referer", true))
    }

    @Test
    fun `kunci kosong selalu ditolak`() {
        assertFalse(shouldSendCustomHeader("", false))
        assertFalse(shouldSendCustomHeader("", true))
    }
}
