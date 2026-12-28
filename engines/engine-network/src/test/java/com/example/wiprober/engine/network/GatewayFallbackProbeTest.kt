package com.example.wiprober.engine.network

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class GatewayFallbackProbeTest {

    @Test
    fun probeGatewayFallbackUsesActiveArpEntryWhenTcpPortsUnreachable() = runBlocking {
        val arpTable = """
            IP address       HW type     Flags       HW address            Mask     Device
            192.0.2.1        0x1         0x2         aa:bb:cc:dd:ee:ff     *        wlan0
            192.0.2.2        0x1         0x0         00:00:00:00:00:00     *        wlan0
        """.trimIndent()
        val tools = NetToolsEngine()

        val hit = tools.probeGatewayFallback("192.0.2.1", timeoutMs = 100) { arpTable }
        assertNotNull(hit)

        val zeroMac = tools.probeGatewayFallback("192.0.2.2", timeoutMs = 100) { arpTable }
        assertNull(zeroMac)

        val missing = tools.probeGatewayFallback("192.0.2.9", timeoutMs = 100) { arpTable }
        assertNull(missing)
    }
}
