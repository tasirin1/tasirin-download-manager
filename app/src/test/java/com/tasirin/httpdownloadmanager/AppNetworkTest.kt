package com.tasirin.httpdownloadmanager

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Vonis networkUp (issue #2911): network tanpa kapabilitas
 *  internet (lokal/captive/VPN) tidak terhitung up. */
class AppNetworkTest {

    @Test
    fun `seed ulang mengganti entri basi attempt gagal`() {
        // Issue #2960 (ekspektasi port-2960.py): attempt pertama
        // seed A lalu registrasi gagal, A hilang selama jeda
        // retry, retry seed B — himpunan tak boleh {A, B}.
        val networks = mutableSetOf<String>()
        assertTrue(App.seedAvailableNetworks(networks, "A", true))
        assertTrue(networks == setOf("A"))
        assertTrue(App.seedAvailableNetworks(networks, "B", true))
        assertTrue(networks == setOf("B"))
        // B hilang (onLost jalur LISTEN menghapusnya): kosong,
        // networkUp turun — dulu A basi menahannya true.
        networks.remove("B")
        assertTrue(networks.isEmpty())
    }

    @Test
    fun `seed tanpa network atau internet mengosongkan sisa lama`() {
        val networks = mutableSetOf("A")
        assertFalse(App.seedAvailableNetworks(networks, null, false))
        assertTrue(networks.isEmpty())
        networks.add("A")
        assertFalse(App.seedAvailableNetworks(networks, "B", false))
        assertTrue(networks.isEmpty())
        // Seed ulang network yang sama tetap singleton.
        assertTrue(App.seedAvailableNetworks(networks, "A", true))
        assertTrue(App.seedAvailableNetworks(networks, "A", true))
        assertTrue(networks == setOf("A"))
    }

    @Test
    fun `network tanpa internet tidak terhitung up`() {
        assertTrue(App.networkCountsAsUp(true, true))
        assertFalse(App.networkCountsAsUp(true, false))
        assertFalse(App.networkCountsAsUp(false, true))
        assertFalse(App.networkCountsAsUp(false, false))
    }
}
