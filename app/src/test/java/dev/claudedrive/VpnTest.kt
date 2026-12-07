package dev.claudedrive

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VpnTest {
    private val config = """
        [Interface]
        PrivateKey = abc
        Address = 10.0.0.2/32
        ExcludedApplications = com.example.bank

        [Peer]
        PublicKey = def
        Endpoint = vpn.example.com:51820
        AllowedIPs = 0.0.0.0/0
    """.trimIndent()

    @Test
    fun wholeCarKeepsTheConfigAsWritten() {
        assertEquals(config, Vpn.withScope(config, onlyThisApp = false, packageName = "dev.claudedrive"))
    }

    @Test
    fun onlyThisAppReplacesAnyAppList() {
        val scoped = Vpn.withScope(config, onlyThisApp = true, packageName = "dev.claudedrive")
        assertTrue(scoped.contains("[Interface]\nIncludedApplications = dev.claudedrive\n"))
        assertFalse(scoped.contains("ExcludedApplications"))
        // The peer is untouched.
        assertTrue(scoped.contains("Endpoint = vpn.example.com:51820"))
        assertEquals(1, Regex("IncludedApplications").findAll(scoped).count())
    }
}
