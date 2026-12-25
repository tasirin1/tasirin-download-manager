package com.tasirin.httpdownloadmanager

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Vonis networkUp (issue #2911): network tanpa kapabilitas
 *  internet (lokal/captive/VPN) tidak terhitung up. */
class AppNetworkTest {

    @Test
    fun `network tanpa internet tidak terhitung up`() {
        assertTrue(App.networkCountsAsUp(true, true))
        assertFalse(App.networkCountsAsUp(true, false))
        assertFalse(App.networkCountsAsUp(false, true))
        assertFalse(App.networkCountsAsUp(false, false))
    }
}
