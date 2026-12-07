package dev.claudedrive

import android.content.Context
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.InetAddress
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

/**
 * The driver's Home Assistant, through its REST API with a long-lived access token. Calls block, so
 * run them off the main thread. Errors are [IOException]s with a message for Claude or the driver.
 */
class HomeAssistant(context: Context) {

    private val prefs = Prefs(context)

    val configured get() = prefs.homeAssistantUrl != null && prefs.homeAssistantToken != null

    /** One of Home Assistant's entities, e.g. light.porch. */
    data class Entity(val id: String, val name: String, val state: String, val attributes: JSONObject, val area: String?) {
        val domain get() = id.substringBefore('.')
        val deviceClass: String get() = attributes.optString("device_class")

        /** e.g. "light.porch: Porch light (Front yard), on, 60% brightness". */
        fun describe(): String {
            val details = mutableListOf(state + attributes.optString("unit_of_measurement").let { if (it.isEmpty()) "" else " $it" })
            when (domain) {
                "light" -> attributes.optInt("brightness", -1).takeIf { it >= 0 && state == "on" }
                    ?.let { details += "${(it * 100 / 255.0).roundToInt()}% brightness" }
                "climate" -> {
                    attributes.optDouble("current_temperature").takeIf { !it.isNaN() }?.let { details += "currently $it°" }
                    attributes.optDouble("temperature").takeIf { !it.isNaN() }?.let { details += "set to $it°" }
                }
                "cover" -> attributes.optInt("current_position", -1).takeIf { it >= 0 }?.let { details += "$it% open" }
                "media_player" -> attributes.optString("media_title").takeIf { it.isNotEmpty() }?.let { details += "playing $it" }
            }
            if (deviceClass.isNotEmpty() && domain in setOf("cover", "binary_sensor", "sensor")) details += deviceClass
            return "$id: $name" + (area?.let { " ($it)" } ?: "") + ", " + details.joinToString(", ")
        }
    }

    // ---- Setting up ----

    /** Checks the address and token; returns the home's name as Home Assistant reports it. */
    fun test(url: String, token: String): String {
        val base = baseUrl(url)
        val config = JSONObject(request(base, token, "GET", "/api/config"))
        return config.optString("location_name").ifEmpty { "Home" }
    }

    // ---- Devices ----

    /**
     * Entities matching [query] (words in the name, room or entity id) and/or [domain], with their
     * state. Without either, a count of entities per type.
     */
    fun find(query: String?, domain: String?): String {
        val all = entities()
        val words = query.orEmpty().lowercase().split(Regex("\\s+")).filter { it.isNotEmpty() }
        val inDomain = all.filter { domain.isNullOrBlank() || it.domain == domain.trim() }
        if (words.isEmpty() && domain.isNullOrBlank()) {
            val counts = all.filter { it.domain !in NOISE }.groupingBy { it.domain }.eachCount()
                .entries.sortedByDescending { it.value }.joinToString(", ") { "${it.key} ${it.value}" }
            return "Home Assistant has: $counts. Search by name, room or type to list them."
        }
        fun haystack(e: Entity) = "${e.id} ${e.name} ${e.area.orEmpty()}".lowercase().replace('_', ' ')
        var found = inDomain.filter { e -> words.all { haystack(e).contains(it) } }
        if (found.isEmpty()) found = inDomain.filter { e -> words.any { haystack(e).contains(it) } }
        if (found.isEmpty()) return "Nothing in Home Assistant matches that."
        // Controllable things first; sensors after.
        found = found.sortedBy { if (it.domain in CONTROLLABLE) 0 else 1 }
        val shown = found.take(MAX_RESULTS).joinToString("\n") { it.describe() }
        return if (found.size > MAX_RESULTS) "$shown\n(${found.size - MAX_RESULTS} more; search more narrowly)" else shown
    }

    fun entity(id: String): Entity? = runCatching {
        val (base, token) = credentials()
        parseEntity(JSONObject(request(base, token, "GET", "/api/states/$id")), areas[id])
    }.getOrNull()

    /** Calls a Home Assistant service, e.g. light.turn_on, and reports what changed. */
    fun callService(domain: String, service: String, entityId: String?, data: JSONObject?): String {
        val (base, token) = credentials()
        val body = JSONObject(data?.toString() ?: "{}")
        entityId?.takeIf { it.isNotBlank() }?.let { body.put("entity_id", it) }
        val changed = JSONArray(request(base, token, "POST", "/api/services/$domain/$service", body).ifEmpty { "[]" })
        statesCache = null
        val states = (0 until changed.length()).map { parseEntity(changed.getJSONObject(it), areas[changed.getJSONObject(it).optString("entity_id")]) }
            .filter { entityId == null || it.id in entityId.split(',').map(String::trim) }
        return if (states.isEmpty()) "Done: $domain.$service." else "Done. Now: " + states.joinToString("; ") { it.describe() }
    }

    /** Hands a request to Home Assistant's own voice assistant (Assist) and returns its answer. */
    fun assist(text: String): String {
        val (base, token) = credentials()
        val body = JSONObject().put("text", text)
        conversationId?.takeIf { System.currentTimeMillis() - conversationAt < 5 * 60_000 }?.let { body.put("conversation_id", it) }
        val json = JSONObject(request(base, token, "POST", "/api/conversation/process", body))
        conversationId = json.optString("conversation_id").ifEmpty { null }
        conversationAt = System.currentTimeMillis()
        statesCache = null
        return json.optJSONObject("response")?.optJSONObject("speech")?.optJSONObject("plain")?.optString("speech")
            ?.ifEmpty { null } ?: "Home Assistant didn't answer."
    }

    // ---- Requests ----

    private fun credentials(): Pair<HttpUrl, String> {
        val url = prefs.homeAssistantUrl ?: throw IOException("Home Assistant isn't set up. The driver can add it in Claude Drive's settings")
        val token = prefs.homeAssistantToken ?: throw IOException("Home Assistant isn't set up")
        return baseUrl(url) to token
    }

    private fun entities(): List<Entity> {
        statesCache?.takeIf { System.currentTimeMillis() - it.first < STATES_CACHE_MS }?.let { return it.second }
        val (base, token) = credentials()
        refreshAreas(base, token)
        val list = JSONArray(request(base, token, "GET", "/api/states"))
        return (0 until list.length()).map { list.getJSONObject(it) }
            .map { parseEntity(it, areas[it.optString("entity_id")]) }
            .also { statesCache = System.currentTimeMillis() to it }
    }

    /** Rooms aren't in the states list; one template call gets them all. Best effort. */
    private fun refreshAreas(base: HttpUrl, token: String) {
        if (System.currentTimeMillis() - areasAt < AREAS_CACHE_MS) return
        runCatching {
            val template = "{% for s in states %}{{ s.entity_id }}|{{ area_name(s.entity_id) or '' }}\n{% endfor %}"
            val text = request(base, token, "POST", "/api/template", JSONObject().put("template", template))
            areas = text.lines().mapNotNull { line ->
                val id = line.substringBefore('|').trim()
                val area = line.substringAfter('|', "").trim()
                if (id.isEmpty() || area.isEmpty() || area == "None") null else id to area
            }.toMap()
            areasAt = System.currentTimeMillis()
        }
    }

    private fun parseEntity(o: JSONObject, area: String?): Entity {
        val attrs = o.optJSONObject("attributes") ?: JSONObject()
        val id = o.optString("entity_id")
        return Entity(id, attrs.optString("friendly_name").ifEmpty { id }, o.optString("state"), attrs, area)
    }

    private fun request(base: HttpUrl, token: String, method: String, path: String, body: JSONObject? = null): String {
        val url = base.newBuilder().encodedPath(path).build()
        val request = Request.Builder().url(url)
            .header("Authorization", "Bearer $token")
            .method(method, body?.toString()?.toRequestBody(JSON))
            .build()
        try {
            http.newCall(request).execute().use { response ->
                val text = response.body?.string().orEmpty()
                if (response.isSuccessful) return text
                throw IOException(
                    when (response.code) {
                        401, 403 -> "Home Assistant turned the access token away. Make a new long-lived token in Home Assistant (your profile, Security tab)"
                        404 -> "Home Assistant doesn't have that ($path)"
                        400 -> "Home Assistant refused the request: ${text.take(200)}"
                        else -> "Home Assistant answered with error ${response.code}"
                    }
                )
            }
        } catch (e: IOException) {
            if (e.message?.startsWith("Home Assistant") == true) throw e
            throw IOException("Couldn't reach Home Assistant at ${base.host}: ${e.message ?: e.javaClass.simpleName}. " +
                "If it's only reachable at home, the VPN may need to be on")
        }
    }

    companion object {
        private const val MAX_RESULTS = 30
        private const val STATES_CACHE_MS = 10_000L
        private const val AREAS_CACHE_MS = 10 * 60_000L
        private val JSON = "application/json".toMediaType()
        private val CONTROLLABLE = setOf(
            "light", "switch", "fan", "cover", "lock", "climate", "media_player", "scene", "script",
            "alarm_control_panel", "vacuum", "button", "input_boolean", "valve", "humidifier", "water_heater",
        )
        /** Hidden from the summary: many and rarely asked about. */
        private val NOISE = setOf("update", "sun", "zone", "persistent_notification", "event", "tts", "stt", "conversation")

        private val http = OkHttpClient.Builder()
            .connectTimeout(6, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .callTimeout(25, TimeUnit.SECONDS)
            .build()

        @Volatile private var statesCache: Pair<Long, List<Entity>>? = null
        @Volatile private var areas: Map<String, String> = emptyMap()
        @Volatile private var areasAt = 0L
        @Volatile private var conversationId: String? = null
        @Volatile private var conversationAt = 0L

        /**
         * The server address alone (no path), from what the driver typed. Plain http is only allowed
         * to addresses at home or on a VPN, since the token would otherwise cross the internet unencrypted.
         */
        fun baseUrl(typed: String): HttpUrl {
            val t = typed.trim().trimEnd('/')
            val withScheme = if (t.contains("://")) t else "http://$t"
            val url = withScheme.toHttpUrlOrNull() ?: throw IOException("That isn't a web address")
            if (url.scheme == "http" && !isLocal(url.host)) {
                throw IOException("Use an https:// address for Home Assistant over the internet (plain http only works for addresses at home or on the VPN)")
            }
            return url.newBuilder().encodedPath("/").query(null).fragment(null).build()
        }

        /** Private, VPN (100.64.0.0/10) and link-local addresses, and home network names like homeassistant.local. */
        internal fun isLocal(host: String): Boolean {
            val h = host.lowercase().trim('[', ']')
            if (!h.contains('.') && !h.contains(':')) return true
            if (listOf(".local", ".lan", ".home", ".internal", ".home.arpa", ".localdomain").any { h.endsWith(it) }) return true
            val ip = Regex("^(\\d{1,3})\\.(\\d{1,3})\\.\\d{1,3}\\.\\d{1,3}$").find(h)
            if (ip != null) {
                val a = ip.groupValues[1].toInt()
                val b = ip.groupValues[2].toInt()
                return a == 10 || a == 127 || (a == 192 && b == 168) || (a == 172 && b in 16..31) ||
                    (a == 100 && b in 64..127) || (a == 169 && b == 254)
            }
            if (h.contains(':')) {
                return runCatching {
                    val addr = InetAddress.getByName(h)
                    addr.isLoopbackAddress || addr.isLinkLocalAddress || addr.isSiteLocalAddress ||
                        (addr.address[0].toInt() and 0xfe) == 0xfc
                }.getOrDefault(false)
            }
            return false
        }

        /**
         * Actions that open the home or turn off its protection; the driver confirms these aloud first.
         * @return the question to ask, or null
         */
        fun confirmationFor(domain: String, service: String, entity: Entity?): String? {
            val name = entity?.name ?: "it"
            return when {
                domain == "lock" && service in setOf("unlock", "open") -> "Unlock $name?"
                domain == "alarm_control_panel" && service.startsWith("alarm_disarm") -> "Disarm $name?"
                domain == "cover" && service in setOf("open_cover", "toggle", "set_cover_position") &&
                    (entity == null || entity.deviceClass in setOf("garage", "gate", "door")) -> "Open $name?"
                domain == "valve" && service in setOf("open_valve", "toggle") -> "Open $name?"
                else -> null
            }
        }

        /** Free-text requests for Assist that sound like opening the home. */
        fun assistNeedsConfirmation(text: String): Boolean =
            Regex("\\b(unlock|disarm)\\b|\\bopen\\b.*\\b(garage|gate|door)\\b", RegexOption.IGNORE_CASE).containsMatchIn(text)
    }
}
