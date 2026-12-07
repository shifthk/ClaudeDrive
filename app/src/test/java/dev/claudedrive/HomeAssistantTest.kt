package dev.claudedrive

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class HomeAssistantTest {
    @Test
    fun homeAndVpnAddressesCountAsLocal() {
        listOf("192.168.1.10", "10.0.0.5", "172.20.1.1", "100.101.102.103", "homeassistant.local", "homeassistant", "hass.home.arpa")
            .forEach { assertTrue(it, HomeAssistant.isLocal(it)) }
        listOf("8.8.8.8", "172.32.0.1", "example.duckdns.org", "abc.ui.nabu.casa")
            .forEach { assertFalse(it, HomeAssistant.isLocal(it)) }
    }

    @Test
    fun plainHttpOnlyAtHome() {
        assertEquals("http://192.168.1.10:8123/", HomeAssistant.baseUrl("192.168.1.10:8123/lovelace/0").toString())
        assertEquals("https://abc.ui.nabu.casa/", HomeAssistant.baseUrl("https://abc.ui.nabu.casa").toString())
        assertTrue(runCatching { HomeAssistant.baseUrl("http://example.duckdns.org:8123") }.exceptionOrNull() is IOException)
    }

    @Test
    fun openingTheHomeNeedsAYes() {
        fun cover(cls: String) = HomeAssistant.Entity("cover.x", "Garage door", "closed", JSONObject().put("device_class", cls), null)
        assertNotNull(HomeAssistant.confirmationFor("lock", "unlock", null))
        assertNull(HomeAssistant.confirmationFor("lock", "lock", null))
        assertNotNull(HomeAssistant.confirmationFor("cover", "open_cover", cover("garage")))
        assertNull(HomeAssistant.confirmationFor("cover", "open_cover", cover("blind")))
        assertNull(HomeAssistant.confirmationFor("cover", "close_cover", cover("garage")))
        assertNotNull(HomeAssistant.confirmationFor("alarm_control_panel", "alarm_disarm", null))
        assertTrue(HomeAssistant.assistNeedsConfirmation("open the garage door"))
        assertFalse(HomeAssistant.assistNeedsConfirmation("turn on the kitchen lights"))
    }
}
