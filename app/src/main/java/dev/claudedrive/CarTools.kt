package dev.claudedrive

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.net.Uri
import android.os.SystemClock
import android.view.KeyEvent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.roundToInt

class CarTools(private val context: Context, private val car: CarState) {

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
        val encoded = Uri.encode(dest)
        val maps = Intent(Intent.ACTION_VIEW, Uri.parse("google.navigation:q=$encoded"))
            .setPackage("com.google.android.apps.maps")
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val generic = Intent(Intent.ACTION_VIEW, Uri.parse("geo:0,0?q=$encoded"))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return withContext(Dispatchers.Main) {
            try {
                context.startActivity(maps)
                Result("Navigation to $dest started in Google Maps.")
            } catch (_: ActivityNotFoundException) {
                try {
                    context.startActivity(generic)
                    Result("Opened $dest in the car's maps app. The driver may need to tap Start.")
                } catch (_: ActivityNotFoundException) {
                    Result("No maps app on this car accepts a destination from other apps.", isError = true)
                }
            }
        }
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

    companion object {
        const val GET_VEHICLE_STATUS = "get_vehicle_status"
        const val GET_LOCATION = "get_location"
        const val START_NAVIGATION = "start_navigation"
        const val CONTROL_MEDIA = "control_media"
    }
}
