package dev.claudedrive

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SpotifyShareTest {
    @Test
    fun onlySignInsWithPlaybackControlCanControl() {
        // What Car Maps asked for before 2.24: enough to show what's playing, not to control it.
        assertFalse(SpotifyShare.Status(true, "user-read-currently-playing user-read-playback-state", null).canControl)
        assertTrue(SpotifyShare.Status(true, "user-read-playback-state user-modify-playback-state", null).canControl)
        assertFalse(SpotifyShare.Status(false, "user-modify-playback-state", null).canControl)
        assertFalse(SpotifyShare.canControl(""))
    }
}
