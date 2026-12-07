package dev.claudedrive

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.net.Uri
import android.os.SystemClock
import android.util.Log
import android.view.KeyEvent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.roundToInt

class CarTools(private val context: Context, private val car: CarState) {

    private val memory = Memory(context)
    private val spotify = Spotify(context)
    private val home = HomeAssistant(context)

    data class Result(val content: String, val isError: Boolean = false)

    fun anthropicDefinitions(): JSONArray {
        val tools = JSONArray()
        tools.put(anthropicTool(
            name = GET_VEHICLE_STATUS,
            description = "Read the car's live status: speed, battery percentage, remaining range, " +
                "outside temperature, gear and charging state. Readings the car does not share " +
                "with this app are reported as unavailable.",
        ))
        tools.put(anthropicTool(
            name = GET_LOCATION,
            description = "Get the car's current position: street, town, coordinates, heading and speed. " +
                "Call this before searching for anything nearby or along the way.",
        ))
        tools.put(anthropicTool(
            name = START_NAVIGATION,
            description = "Start turn-by-turn navigation to a destination in the car's maps app. " +
                "The driver is asked to confirm before it starts.",
            properties = JSONObject().put("destination", JSONObject()
                .put("type", "string")
                .put("description", "Place name with town, or a full address, e.g. " +
                    "\"Northgate Plaza EV charging, Parramatta NSW\"")),
            required = JSONArray().put("destination"),
        ))
        tools.put(anthropicTool(
            name = SAVE_PLACE,
            description = "Save a place under a name such as home, work or gym, so the driver can later say " +
                "\"take me home\". Replaces a place with the same name. To save where the car is now, " +
                "call get_location first and use the street address, or the coordinates as \"lat,lng\".",
            properties = JSONObject()
                .put("name", JSONObject().put("type", "string").put("description", "Short name, e.g. \"home\""))
                .put("address", JSONObject().put("type", "string")
                    .put("description", "Full address with town, or \"lat,lng\"")),
            required = JSONArray().put("name").put("address"),
        ))
        tools.put(anthropicTool(
            name = REMEMBER,
            description = "Remember something the driver asked you to keep for future drives, such as a " +
                "preference (\"I prefer Tesla superchargers\"). Only use this when the driver asks you to remember.",
            properties = JSONObject().put("fact", JSONObject().put("type", "string")
                .put("description", "One short sentence")),
            required = JSONArray().put("fact"),
        ))
        tools.put(anthropicTool(
            name = FORGET,
            description = "Delete a saved place or remembered fact the driver asks you to forget.",
            properties = JSONObject().put("item", JSONObject().put("type", "string")
                .put("description", "The place name, or words from the fact")),
            required = JSONArray().put("item"),
        ))
        tools.put(anthropicTool(
            name = CONTROL_MEDIA,
            description = "Send play, pause, next or previous to whichever media app is currently playing " +
                "(for example the radio or a podcast app). For Spotify, use the spotify tools when they are available.",
            properties = JSONObject().put("action", JSONObject()
                .put("type", "string")
                .put("enum", JSONArray().put("play").put("pause").put("next").put("previous"))),
            required = JSONArray().put("action"),
        ))
        if (spotify.connected) addSpotifyTools(tools)
        if (home.configured) addHomeTools(tools)
        if (Vpn.isConfigured(context)) {
            tools.put(anthropicTool(
                name = VPN,
                description = "Turn the driver's WireGuard VPN on or off, or check whether it's connected. " +
                    "If Claude Drive's own traffic goes through the VPN and it breaks, you may lose the connection " +
                    "until it's fixed, so confirm before turning it on when the driver sounds unsure.",
                properties = JSONObject().put("action", JSONObject().put("type", "string")
                    .put("enum", JSONArray().put("on").put("off").put("status"))),
                required = JSONArray().put("action"),
            ))
        }
        return tools
    }

    private fun addSpotifyTools(tools: JSONArray) {
        tools.put(anthropicTool(
            name = SPOTIFY_PLAY,
            description = "Play music on the driver's Spotify: a song, album, artist or public playlist found by search, " +
                "one of the driver's own playlists by name, or their Liked Songs. Plays on the active Spotify device " +
                "(the car or the driver's phone), and opens Spotify on the car if none is active. Needs Spotify Premium. " +
                "For a mood or genre (\"something chilled\"), search for a playlist.",
            properties = JSONObject()
                .put("type", JSONObject().put("type", "string")
                    .put("enum", JSONArray().put("track").put("album").put("artist").put("playlist").put("my_playlist").put("liked_songs"))
                    .put("description", "track, album, artist or playlist search all of Spotify; my_playlist is one the driver saved or made"))
                .put("query", JSONObject().put("type", "string")
                    .put("description", "What to search for, e.g. \"Khe Sanh Cold Chisel\", \"Midnight Oil\", \"road trip\"; " +
                        "for my_playlist, the playlist's name. Not needed for liked_songs.")),
            required = JSONArray().put("type"),
        ))
        tools.put(anthropicTool(
            name = SPOTIFY_CONTROL,
            description = "Control Spotify playback: resume, pause, skip to the next or previous song, shuffle, repeat or volume.",
            properties = JSONObject()
                .put("action", JSONObject().put("type", "string").put("enum", JSONArray(SPOTIFY_ACTIONS)))
                .put("volume_percent", JSONObject().put("type", "integer").put("minimum", 0).put("maximum", 100)
                    .put("description", "For action volume: Spotify's own volume, 0 to 100")),
            required = JSONArray().put("action"),
        ))
        tools.put(anthropicTool(
            name = SPOTIFY_NOW_PLAYING,
            description = "What Spotify is playing now: song, artists, album, device, volume, shuffle and repeat.",
        ))
        tools.put(anthropicTool(
            name = SPOTIFY_QUEUE,
            description = "Add a song to the Spotify queue to play after the current one.",
            properties = JSONObject().put("query", JSONObject().put("type", "string")
                .put("description", "Song and artist, e.g. \"Down Under Men at Work\"")),
            required = JSONArray().put("query"),
        ))
        tools.put(anthropicTool(
            name = SPOTIFY_LIKE,
            description = "Save the song playing on Spotify to the driver's Liked Songs.",
        ))
    }

    private fun addHomeTools(tools: JSONArray) {
        tools.put(anthropicTool(
            name = HOME_FIND,
            description = "Find devices in the driver's Home Assistant and their current state: lights, garage door, " +
                "locks, heating, sensors and so on, by name, room or type. Use it to get the entity_id before " +
                "controlling something, or to answer questions like \"is the garage shut?\" or \"how warm is it at home?\".",
            properties = JSONObject()
                .put("query", JSONObject().put("type", "string")
                    .put("description", "Words from the device's name or room, e.g. \"garage\", \"kitchen light\", \"front door\""))
                .put("domain", JSONObject().put("type", "string")
                    .put("description", "Optional type, e.g. light, switch, cover, lock, climate, sensor, scene, script")),
        ))
        tools.put(anthropicTool(
            name = HOME_CONTROL,
            description = "Control a Home Assistant device by calling one of its services, e.g. light.turn_on " +
                "(data brightness_pct), light.turn_off, switch.toggle, cover.open_cover / close_cover (garage doors, " +
                "blinds), lock.lock / unlock, climate.set_temperature (data temperature), scene.turn_on, script.turn_on. " +
                "Find the entity_id with home_find first. Unlocking, disarming and opening garage doors or gates are " +
                "confirmed with the driver automatically, so don't ask them yourself first.",
            properties = JSONObject()
                .put("domain", JSONObject().put("type", "string").put("description", "e.g. light"))
                .put("service", JSONObject().put("type", "string").put("description", "e.g. turn_on"))
                .put("entity_id", JSONObject().put("type", "string")
                    .put("description", "One entity_id, or several separated by commas"))
                .put("data", JSONObject().put("type", "object")
                    .put("description", "Optional service data, e.g. {\"brightness_pct\": 40} or {\"temperature\": 21}")),
            required = JSONArray().put("domain").put("service").put("entity_id"),
        ))
        tools.put(anthropicTool(
            name = HOME_ASSIST,
            description = "Pass a request in plain words to Home Assistant's own assistant (Assist), e.g. " +
                "\"turn off all the lights\". Use it when home_find and home_control don't fit, such as areas or " +
                "Assist's custom sentences. Only covers what the driver has exposed to Assist.",
            properties = JSONObject().put("text", JSONObject().put("type", "string")),
            required = JSONArray().put("text"),
        ))
    }

    private suspend fun runHome(name: String, input: Map<String, Any?>, confirm: suspend (String) -> Boolean): Result {
        if (!home.configured) return Result("Home Assistant isn't set up. The driver can add it in Claude Drive's settings.", isError = true)
        return try {
            when (name) {
                HOME_FIND -> Result(withContext(Dispatchers.IO) { home.find(input["query"] as? String, input["domain"] as? String) })
                HOME_CONTROL -> {
                    val domain = (input["domain"] as? String)?.trim().orEmpty()
                    val service = (input["service"] as? String)?.trim().orEmpty()
                    val entityId = (input["entity_id"] as? String)?.trim().orEmpty()
                    if (domain.isEmpty() || service.isEmpty() || entityId.isEmpty()) {
                        return Result("domain, service and entity_id are required", isError = true)
                    }
                    val data = when (val d = input["data"]) {
                        is JSONObject -> d
                        is Map<*, *> -> JSONObject(d)
                        is String -> runCatching { JSONObject(d) }.getOrNull()
                        else -> null
                    }
                    for (id in entityId.split(',').map(String::trim).filter(String::isNotEmpty)) {
                        val entity = withContext(Dispatchers.IO) { home.entity(id) }
                        val question = HomeAssistant.confirmationFor(domain, service, entity)
                        if (question != null && !confirm(question)) return Result("The driver said no, so nothing was changed.")
                    }
                    Result(withContext(Dispatchers.IO) { home.callService(domain, service, entityId, data) })
                }
                HOME_ASSIST -> {
                    val text = (input["text"] as? String)?.trim().orEmpty()
                    if (text.isEmpty()) return Result("text is required", isError = true)
                    if (HomeAssistant.assistNeedsConfirmation(text) && !confirm("Ask Home Assistant to $text?")) {
                        return Result("The driver said no, so nothing was sent.")
                    }
                    Result("Home Assistant says: " + withContext(Dispatchers.IO) { home.assist(text) })
                }
                else -> Result("Unknown tool: $name", isError = true)
            }
        } catch (e: java.io.IOException) {
            Result(e.message ?: "Couldn't reach Home Assistant", isError = true)
        }
    }

    private suspend fun runVpn(action: String?): Result = withContext(Dispatchers.IO) {
        if (!Vpn.isConfigured(context)) return@withContext Result("No VPN is set up. The driver can add one in Claude Drive's settings.", isError = true)
        when (action) {
            "on" -> Vpn.connectNow(context)?.let { Result("The VPN didn't connect: $it", isError = true) }
                ?: Result("VPN on. WireGuard ${Vpn.status(context)}.")
            "off" -> Vpn.disconnectNow(context)?.let { Result("Couldn't turn the VPN off: $it", isError = true) }
                ?: Result("VPN off.")
            "status" -> Result("WireGuard VPN: ${Vpn.status(context)}.")
            else -> Result("action must be on, off or status", isError = true)
        }
    }

    private suspend fun runSpotify(name: String, input: Map<String, Any?>): Result {
        if (!spotify.connected) return Result("Spotify isn't connected. The driver can connect it in Claude Drive's settings.", isError = true)
        return try {
            when (name) {
                SPOTIFY_PLAY -> {
                    val type = input["type"] as? String ?: "track"
                    if (type !in setOf("track", "album", "artist", "playlist", "my_playlist", "liked_songs")) {
                        return Result("type must be track, album, artist, playlist, my_playlist or liked_songs", isError = true)
                    }
                    Result("Now playing ${spotify.play((input["query"] as? String)?.trim(), type)}.")
                }
                SPOTIFY_CONTROL -> {
                    when (val action = input["action"] as? String) {
                        "resume" -> spotify.resume()
                        "pause" -> spotify.pause()
                        "next" -> spotify.next()
                        "previous" -> spotify.previous()
                        "shuffle_on", "shuffle_off" -> spotify.shuffle(action == "shuffle_on")
                        "repeat_off" -> spotify.repeat("off")
                        "repeat_song" -> spotify.repeat("track")
                        "repeat_all" -> spotify.repeat("context")
                        "volume" -> {
                            val pct = (input["volume_percent"] as? Number)?.toInt()
                                ?: return Result("volume_percent is required for volume", isError = true)
                            spotify.volume(pct)
                        }
                        else -> return Result("action must be one of ${SPOTIFY_ACTIONS.joinToString()}", isError = true)
                    }
                    Result("Done: ${input["action"]}.")
                }
                SPOTIFY_NOW_PLAYING -> Result(spotify.nowPlaying()?.toString() ?: "Nothing is playing on Spotify.")
                SPOTIFY_QUEUE -> {
                    val query = (input["query"] as? String)?.trim()
                    if (query.isNullOrEmpty()) Result("query is required", isError = true)
                    else Result("Queued ${spotify.queue(query)}.")
                }
                SPOTIFY_LIKE -> Result("Saved ${spotify.likeCurrent()} to Liked Songs.")
                else -> Result("Unknown tool: $name", isError = true)
            }
        } catch (e: java.io.IOException) {
            Result(e.message ?: "Couldn't reach Spotify. The car may have no signal.", isError = true)
        }
    }

    fun label(toolName: String): String = when (toolName) {
        GET_VEHICLE_STATUS -> "Car status"
        GET_LOCATION -> "Location"
        START_NAVIGATION -> "Navigation"
        CONTROL_MEDIA -> "Media"
        SPOTIFY_PLAY, SPOTIFY_CONTROL, SPOTIFY_NOW_PLAYING, SPOTIFY_QUEUE, SPOTIFY_LIKE -> "Spotify"
        SAVE_PLACE, REMEMBER, FORGET -> "Memory"
        VPN -> "VPN"
        HOME_FIND, HOME_CONTROL, HOME_ASSIST -> "Home"
        else -> toolName
    }

    suspend fun run(
        name: String,
        input: Map<String, Any?>,
        confirm: suspend (String) -> Boolean,
    ): Result = when (name) {
        GET_VEHICLE_STATUS -> vehicleStatus()
        GET_LOCATION -> location()
        START_NAVIGATION -> {
            val dest = (input["destination"] as? String)?.trim()
            if (dest.isNullOrEmpty()) {
                Result("destination is required and must be a non-empty string", isError = true)
            } else {
                navigate(dest, confirm)
            }
        }
        SAVE_PLACE -> {
            val placeName = (input["name"] as? String)?.trim()
            val address = (input["address"] as? String)?.trim()
            if (placeName.isNullOrEmpty() || address.isNullOrEmpty()) {
                Result("name and address are both required", isError = true)
            } else {
                memory.savePlace(placeName, address)
                Result("Saved $placeName as $address.")
            }
        }
        REMEMBER -> {
            val fact = (input["fact"] as? String)?.trim()
            if (fact.isNullOrEmpty()) {
                Result("fact is required", isError = true)
            } else {
                memory.remember(fact)
                Result("Remembered.")
            }
        }
        FORGET -> {
            val gone = memory.forget(input["item"] as? String ?: "")
            if (gone.isEmpty()) Result("Nothing saved matches that.")
            else Result("Forgot: ${gone.joinToString("; ")}.")
        }
        CONTROL_MEDIA -> {
            val action = input["action"] as? String
            if (action !in setOf("play", "pause", "next", "previous")) {
                Result("action must be one of play, pause, next, previous", isError = true)
            } else {
                media(action!!)
            }
        }
        SPOTIFY_PLAY, SPOTIFY_CONTROL, SPOTIFY_NOW_PLAYING, SPOTIFY_QUEUE, SPOTIFY_LIKE -> runSpotify(name, input)
        VPN -> runVpn(input["action"] as? String)
        HOME_FIND, HOME_CONTROL, HOME_ASSIST -> runHome(name, input, confirm)
        else -> Result("Unknown tool: $name", isError = true)
    }

    private fun vehicleStatus(): Result {
        val json = JSONObject()
        val readings = car.vehicleReadings()
        readings.forEach { (k, v) -> json.put(k, v) }
        car.speedKmh?.let { json.put("speed_kmh", it.roundToInt()) }
        json.put("moving", car.isMoving)
        if (readings.isEmpty()) {
            json.put(
                "unavailable",
                "This car does not share battery, range, temperature or gear data with " +
                    "third-party apps. Only GPS speed is available.",
            )
        }
        return Result(json.toString())
    }

    private suspend fun location(): Result = withContext(Dispatchers.IO) {
        val loc = car.location()
            ?: return@withContext Result(
                "No recent GPS fix. Location permission may be off or the car may have no signal.",
                isError = true,
            )
        val json = JSONObject()
            .put("latitude", loc.latitude)
            .put("longitude", loc.longitude)
            .put("accuracy_m", loc.accuracy.roundToInt())
        car.placeName(loc)?.let { json.put("place", it) }
        if (loc.hasBearing()) json.put("heading_deg", loc.bearing.roundToInt())
        car.speedKmh?.let { json.put("speed_kmh", it.roundToInt()) }
        Result(json.toString())
    }

    private suspend fun navigate(dest: String, confirm: suspend (String) -> Boolean): Result {
        if (!confirm("Start navigation to $dest?")) {
            return Result("The driver declined. Navigation was not started.")
        }
        val chosen = Prefs(context).navigationApp
        return withContext(Dispatchers.Main) {
            if (chosen != null) {
                val label = mapsApps(context).firstOrNull { it.packageName == chosen }?.label ?: chosen
                if (launch(navigationIntent(chosen, dest))) {
                    return@withContext Result(
                        if (chosen in setOf(GOOGLE_MAPS, WAZE, CAR_MAPS)) "Navigation to $dest started in $label."
                        else "Opened $dest in $label. The driver may need to tap Start."
                    )
                }
                Log.w("CarTools", "Chosen maps app $chosen didn't open; using the default")
            }
            when {
                launch(navigationIntent(GOOGLE_MAPS, dest)) -> Result("Navigation to $dest started in Google Maps.")
                launch(navigationIntent(null, dest)) ->
                    Result("Opened $dest in the car's maps app. The driver may need to tap Start.")
                else -> Result("No maps app on this car accepts a destination from other apps.", isError = true)
            }
        }
    }

    private fun launch(intent: Intent): Boolean = try {
        context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        true
    } catch (_: ActivityNotFoundException) {
        false
    } catch (e: SecurityException) {
        Log.w("CarTools", "Not allowed to open ${intent.`package`}", e)
        false
    }

    /** Starts guidance directly in apps whose link format allows it; others open the destination. */
    private fun navigationIntent(packageName: String?, dest: String): Intent {
        val encoded = Uri.encode(dest)
        val uri = when (packageName) {
            GOOGLE_MAPS, CAR_MAPS -> "google.navigation:q=$encoded"
            WAZE -> "https://waze.com/ul?q=$encoded&navigate=yes"
            else -> "geo:0,0?q=$encoded"
        }
        return Intent(Intent.ACTION_VIEW, Uri.parse(uri)).apply { packageName?.let(::setPackage) }
    }

    private fun media(action: String): Result {
        val code = when (action) {
            "play" -> KeyEvent.KEYCODE_MEDIA_PLAY
            "pause" -> KeyEvent.KEYCODE_MEDIA_PAUSE
            "next" -> KeyEvent.KEYCODE_MEDIA_NEXT
            else -> KeyEvent.KEYCODE_MEDIA_PREVIOUS
        }
        val am = context.getSystemService(AudioManager::class.java)
        val now = SystemClock.uptimeMillis()
        am.dispatchMediaKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, code, 0))
        am.dispatchMediaKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_UP, code, 0))
        return Result("Sent '$action' to the active media app.")
    }

    private fun anthropicTool(
        name: String,
        description: String,
        properties: JSONObject = JSONObject(),
        required: JSONArray = JSONArray(),
    ): JSONObject {
        return JSONObject().apply {
            put("name", name)
            put("description", description)
            put("input_schema", JSONObject().apply {
                put("type", "object")
                put("properties", properties)
                put("required", required)
            })
        }
    }

    data class MapsApp(val packageName: String, val label: String)

    companion object {
        private const val GOOGLE_MAPS = "com.google.android.apps.maps"
        private const val WAZE = "com.waze"
        /** Our own floating map (github.com/shifthk/car-maps): starts guidance from a navigation link. */
        private const val CAR_MAPS = "com.carmaps"

        /** Installed apps that accept a destination from other apps. */
        fun mapsApps(context: Context): List<MapsApp> {
            val pm = context.packageManager
            return listOf("geo:0,0?q=Sydney", "google.navigation:q=Sydney")
                .flatMap { pm.queryIntentActivities(Intent(Intent.ACTION_VIEW, Uri.parse(it)), 0) }
                .distinctBy { it.activityInfo.packageName }
                .filter { it.activityInfo.packageName != context.packageName }
                .map { MapsApp(it.activityInfo.packageName, it.activityInfo.applicationInfo.loadLabel(pm).toString()) }
                .sortedBy { it.label.lowercase() }
        }

        const val GET_VEHICLE_STATUS = "get_vehicle_status"
        const val GET_LOCATION = "get_location"
        const val START_NAVIGATION = "start_navigation"
        const val CONTROL_MEDIA = "control_media"
        const val SAVE_PLACE = "save_place"
        const val REMEMBER = "remember"
        const val FORGET = "forget"
        const val SPOTIFY_PLAY = "spotify_play"
        const val SPOTIFY_CONTROL = "spotify_control"
        const val SPOTIFY_NOW_PLAYING = "spotify_now_playing"
        const val SPOTIFY_QUEUE = "spotify_queue"
        const val SPOTIFY_LIKE = "spotify_like_current_song"
        const val VPN = "vpn"
        const val HOME_FIND = "home_find"
        const val HOME_CONTROL = "home_control"
        const val HOME_ASSIST = "home_assist"
        private val SPOTIFY_ACTIONS = listOf(
            "resume", "pause", "next", "previous", "shuffle_on", "shuffle_off", "repeat_off", "repeat_song", "repeat_all", "volume",
        )
    }
}
