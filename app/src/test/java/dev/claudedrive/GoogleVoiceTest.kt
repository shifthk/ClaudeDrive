package dev.claudedrive

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class GoogleVoiceTest {

    @Test
    fun requestAsksForTheVoiceAndItsLanguage() {
        val json = JSONObject(GoogleVoice.requestJson("G'day.", "en-AU-Chirp3-HD-Aoede"))
        assertEquals("G'day.", json.getJSONObject("input").getString("text"))
        assertEquals("en-AU", json.getJSONObject("voice").getString("languageCode"))
        assertEquals("en-AU-Chirp3-HD-Aoede", json.getJSONObject("voice").getString("name"))
        assertEquals("LINEAR16", json.getJSONObject("audioConfig").getString("audioEncoding"))
    }

    @Test
    fun voicesAreAustralianAndMostNaturalFirst() {
        val json = """{"voices":[
            {"languageCodes":["en-AU"],"name":"en-AU-Standard-A","ssmlGender":"FEMALE"},
            {"languageCodes":["en-GB"],"name":"en-GB-Neural2-A","ssmlGender":"FEMALE"},
            {"languageCodes":["en-AU"],"name":"en-AU-Neural2-B","ssmlGender":"MALE"},
            {"languageCodes":["en-AU"],"name":"en-AU-Chirp3-HD-Puck","ssmlGender":"MALE"},
            {"languageCodes":["en-AU"],"name":"en-AU-Chirp3-HD-Aoede","ssmlGender":"FEMALE"}]}"""
        val voices = GoogleVoice.parseVoices(json)
        assertEquals(
            listOf("en-AU-Chirp3-HD-Aoede", "en-AU-Chirp3-HD-Puck", "en-AU-Neural2-B", "en-AU-Standard-A"),
            voices.map { it.name },
        )
        assertEquals("Aoede · woman · Chirp 3 HD, most natural", voices[0].label)
        assertEquals("B · man · Neural2", voices[2].label)
    }

    @Test
    fun wavIsDecodedAtItsOwnRate() {
        val samples = shortArrayOf(0, 16384, -32768, 32767)
        val wav = wav(22050, samples)
        val pcm = GoogleVoice.pcmFromWav(wav)
        assertEquals(22050, pcm.rate)
        assertEquals(4, pcm.samples.size)
        assertEquals(0.5f, pcm.samples[1], 1e-4f)
        assertEquals(-1f, pcm.samples[2], 1e-4f)
    }

    @Test
    fun errorsAreExplained() {
        val invalid = """{"error":{"code":400,"message":"API key not valid. Please pass a valid API key.",
            "details":[{"reason":"API_KEY_INVALID"}]}}"""
        assertEquals("Google rejected the API key", GoogleVoice.errorMessage(400, invalid))
        val disabled = """{"error":{"code":403,"message":"Cloud Text-to-Speech API has not been used in project 1 before or it is disabled.",
            "details":[{"reason":"SERVICE_DISABLED"}]}}"""
        assertTrue(GoogleVoice.errorMessage(403, disabled).contains("isn't turned on"))
        assertEquals("The API key's restrictions don't allow this app",
            GoogleVoice.errorMessage(403, """{"error":{"message":"Requests from this Android client application <empty> are blocked.","details":[{"reason":"API_KEY_ANDROID_APP_BLOCKED"}]}}"""))
        assertEquals("Google answered with error 500", GoogleVoice.errorMessage(500, "oops"))
    }

    private fun wav(rate: Int, samples: ShortArray): ByteArray {
        val data = samples.size * 2
        val b = ByteBuffer.allocate(44 + data).order(ByteOrder.LITTLE_ENDIAN)
        b.put("RIFF".toByteArray()).putInt(36 + data).put("WAVE".toByteArray())
        b.put("fmt ".toByteArray()).putInt(16).putShort(1).putShort(1).putInt(rate).putInt(rate * 2).putShort(2).putShort(16)
        b.put("data".toByteArray()).putInt(data)
        samples.forEach { b.putShort(it) }
        return b.array()
    }
}
