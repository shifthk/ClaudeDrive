package dev.claudedrive

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SpotifyTest {

    private fun playlist(name: String) = JSONObject().put("name", name).put("uri", "spotify:playlist:" + name.hashCode())

    @Test
    fun playlistsMatchLoosely() {
        val mine = listOf(playlist("Road Trip 🚗"), playlist("Chill Vibes"), playlist("Aussie Rock Classics"))
        assertEquals("Road Trip 🚗", Spotify.bestPlaylist(mine, "road trip")?.getString("name"))
        assertEquals("Chill Vibes", Spotify.bestPlaylist(mine, "chill vibes playlist")?.getString("name"))
        assertEquals("Aussie Rock Classics", Spotify.bestPlaylist(mine, "aussie rock")?.getString("name"))
        assertEquals("Aussie Rock Classics", Spotify.bestPlaylist(mine, "rock classics")?.getString("name"))
        assertNull(Spotify.bestPlaylist(mine, "jazz"))
    }

    @Test
    fun errorsAreExplained() {
        assertEquals("No active Spotify device",
            Spotify.errorMessage(404, """{"error":{"status":404,"message":"Player command failed: No active device found","reason":"NO_ACTIVE_DEVICE"}}"""))
        assertEquals("Spotify only lets Premium accounts control playback",
            Spotify.errorMessage(403, """{"error":{"status":403,"message":"Player command failed: Premium required","reason":"PREMIUM_REQUIRED"}}"""))
        assertEquals("Spotify answered with error 500", Spotify.errorMessage(500, ""))
    }

    @Test
    fun playerIsSummarised() {
        val player = JSONObject("""{"is_playing":true,"progress_ms":61000,"shuffle_state":false,"repeat_state":"off",
            "device":{"name":"ZEEKR 7X","volume_percent":60},
            "item":{"name":"Khe Sanh","duration_ms":250000,"artists":[{"name":"Cold Chisel"}],"album":{"name":"Cold Chisel"}}}""")
        val out = Spotify.describePlayer(player)
        assertEquals("Khe Sanh", out.getString("title"))
        assertEquals("Cold Chisel", out.getString("artists"))
        assertEquals(61, out.getInt("position_s"))
        assertEquals("ZEEKR 7X", out.getString("device"))
        assertEquals("\"Khe Sanh\" by Cold Chisel", Spotify.describeItem(player.getJSONObject("item"), "track"))
    }
}
