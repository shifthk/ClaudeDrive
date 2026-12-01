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
            description = "Control whichever media app is currently playing.",
            properties = JSONObject().put("action", JSONObject()
                .put("type", "string")
                .put("enum", JSONArray().put("play").put("pause").put("next").put("previous"))),
            required = JSONArray().put("action"),
        ))
        return tools
    }

    fun label(toolName: String): String = when (toolName) {
        GET_VEHICLE_STATUS -> "Car status"
        GET_LOCATION -> "Location"
        START_NAVIGATION -> "Navigation"
        CONTROL_MEDIA -> "Media"
        SAVE_PLACE, REMEMBER, FORGET -> "Memory"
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
    }
}
