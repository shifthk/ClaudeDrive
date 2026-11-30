package dev.claudedrive

import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.IOException
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.coroutines.coroutineContext
import kotlin.math.roundToInt

class ClaudeAgent(
    private val prefs: Prefs,
    private val oauth: OAuthManager,
    private val car: CarState,
    private val tools: CarTools,
) {
    interface Listener {
        fun onToolStarted(label: String)
        fun onTextDelta(text: String)
        fun onDone(fullText: String)
        fun onError(message: String)
    }

    private val history = mutableListOf<JSONObject>()
    private val mutex = Mutex()
    private var lastTurnAt = 0L

    @Volatile
    private var activeCall: okhttp3.Call? = null

    private val http = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .build()

    fun abortStream() {
        try { activeCall?.cancel() } catch (_: Exception) {}
    }

    suspend fun ask(question: String, listener: Listener, confirm: suspend (String) -> Boolean) {
        val token = oauth.getValidToken()
        if (token.isNullOrBlank()) {
            listener.onError("Sign in with your Claude account first.")
            return
        }
        withContext(Dispatchers.IO) {
            mutex.withLock {
                if (SystemClock.elapsedRealtime() - lastTurnAt > IDLE_RESET_MS) history.clear()
                val mark = history.size
                history.add(userMessage(question))
                val spoken = StringBuilder()
                val job = coroutineContext.job
                try {
                    var steps = 0
                    while (true) {
                        if (++steps > MAX_STEPS) {
                            rollback(mark)
                            listener.onError("That took too many steps. Try asking a simpler question.")
                            return@withLock
                        }
                        val result = streamRequest(token, job, spoken, listener)
                        history.add(result.assistantMessage)
                        when {
                            result.toolUseBlocks.isNotEmpty() -> {
                                val toolResultMsg = runTools(result.toolUseBlocks, listener, confirm)
                                history.add(toolResultMsg)
                            }
                            result.stopReason == "max_tokens" -> break
                            else -> break
                        }
                    }
                    lastTurnAt = SystemClock.elapsedRealtime()
                    listener.onDone(spoken.toString())
                } catch (e: CancellationException) {
                    rollback(mark)
                    throw e
                } catch (e: Exception) {
                    rollback(mark)
                    if (!job.isActive) throw CancellationException("cancelled")
                    Log.w(TAG, "Request failed", e)
                    listener.onError(friendly(e))
                } finally {
                    activeCall = null
                }
            }
        }
    }

    suspend fun testConnection(): String = withContext(Dispatchers.IO) {
        val token = oauth.getValidToken()
            ?: return@withContext "Not signed in."
        try {
            val body = JSONObject().apply {
                put("model", prefs.model)
                put("max_tokens", 64)
                put("messages", JSONArray().put(
                    JSONObject().put("role", "user").put("content", "Reply with exactly: Ready.")
                ))
            }
            val request = Request.Builder()
                .url(API_URL)
                .header("Authorization", "Bearer $token")
                .header("anthropic-version", API_VERSION)
                .header("anthropic-beta", OAuthManager.BETA_FLAGS)
                .header("x-app", "cli")
                .header("User-Agent", OAuthManager.USER_AGENT)
                .header("Content-Type", "application/json")
                .post(body.toString().toRequestBody(JSON_TYPE))
                .build()
            val response = http.newCall(request).execute()
            response.use { resp ->
                if (!resp.isSuccessful) {
                    return@withContext when (resp.code) {
                        401, 403 -> "Session expired. Sign in again."
                        429 -> "Connected (rate limited, will retry)"
                        else -> "Server error (${resp.code}). Try again."
                    }
                }
                val json = JSONObject(resp.body?.string() ?: "{}")
                val text = json.optJSONArray("content")
                    ?.optJSONObject(0)
                    ?.optString("text", "") ?: ""
                "Connected: \"${text.trim()}\""
            }
        } catch (e: IOException) {
            Log.w(TAG, "Connection test failed", e)
            "Can't reach Claude. Check your connection."
        } catch (e: Exception) {
            Log.w(TAG, "Connection test failed", e)
            "Something went wrong: ${e.message ?: e.javaClass.simpleName}"
        }
    }

    private fun streamRequest(
        token: String,
        job: kotlinx.coroutines.Job,
        spoken: StringBuilder,
        listener: Listener,
    ): StreamResult {
        val messages = JSONArray().apply { history.forEach { put(it) } }
        val body = JSONObject().apply {
            put("model", prefs.model)
            put("max_tokens", 4096)
            put("system", SYSTEM_PROMPT + "\n\n" + contextNote())
            put("messages", messages)
            put("tools", tools.anthropicDefinitions())
            put("stream", true)
        }
        val request = Request.Builder()
            .url(API_URL)
            .header("Authorization", "Bearer $token")
            .header("anthropic-version", API_VERSION)
            .header("anthropic-beta", OAuthManager.BETA_FLAGS)
            .header("x-app", "cli")
            .header("User-Agent", OAuthManager.USER_AGENT)
            .header("Content-Type", "application/json")
            .post(body.toString().toRequestBody(JSON_TYPE))
            .build()

        val call = http.newCall(request)
        activeCall = call
        val response: Response = call.execute()
        if (!response.isSuccessful) {
            val code = response.code
            val detail = response.use { it.body?.string().orEmpty().take(500) }
            Log.w(TAG, "API error $code: $detail")
            throw ApiError(code)
        }

        val reader = response.body?.byteStream()?.bufferedReader()
            ?: throw IOException("Empty response body")

        return parseSSE(reader, job, spoken, listener).also {
            response.close()
        }
    }

    private data class ContentBlock(
        val type: String,
        val text: StringBuilder = StringBuilder(),
        var id: String = "",
        var name: String = "",
        val inputJson: StringBuilder = StringBuilder(),
    )

    private data class StreamResult(
        val assistantMessage: JSONObject,
        val toolUseBlocks: List<ContentBlock>,
        val stopReason: String,
    )

    private fun parseSSE(
        reader: BufferedReader,
        job: kotlinx.coroutines.Job,
        spoken: StringBuilder,
        listener: Listener,
    ): StreamResult {
        val blocks = mutableMapOf<Int, ContentBlock>()
        var stopReason = ""

        reader.use { r ->
            while (true) {
                job.ensureActive()
                val line = r.readLine() ?: break
                if (!line.startsWith("data: ")) continue
                val data = line.removePrefix("data: ").trim()
                if (data.isEmpty()) continue

                try {
                    val json = JSONObject(data)
                    when (json.optString("type")) {
                        "content_block_start" -> {
                            val index = json.getInt("index")
                            val block = json.getJSONObject("content_block")
                            val blockType = block.getString("type")
                            val cb = ContentBlock(type = blockType)
                            if (blockType == "tool_use") {
                                cb.id = block.getString("id")
                                cb.name = block.getString("name")
                                listener.onToolStarted(tools.label(cb.name))
                            }
                            blocks[index] = cb
                        }
                        "content_block_delta" -> {
                            val index = json.getInt("index")
                            val delta = json.getJSONObject("delta")
                            val block = blocks[index] ?: continue
                            when (delta.getString("type")) {
                                "text_delta" -> {
                                    val text = delta.getString("text")
                                    block.text.append(text)
                                    spoken.append(text)
                                    listener.onTextDelta(text)
                                }
                                "input_json_delta" -> {
                                    block.inputJson.append(delta.getString("partial_json"))
                                }
                            }
                        }
                        "message_delta" -> {
                            val delta = json.getJSONObject("delta")
                            stopReason = delta.optString("stop_reason", "")
                        }
                        "message_stop" -> break
                    }
                } catch (_: Exception) {}
            }
        }

        val contentArray = JSONArray()
        val toolUseBlocks = mutableListOf<ContentBlock>()
        blocks.entries.sortedBy { it.key }.forEach { (_, block) ->
            when (block.type) {
                "text" -> {
                    if (block.text.isNotEmpty()) {
                        contentArray.put(JSONObject().apply {
                            put("type", "text")
                            put("text", block.text.toString())
                        })
                    }
                }
                "tool_use" -> {
                    val input = try {
                        JSONObject(block.inputJson.toString())
                    } catch (_: Exception) { JSONObject() }
                    contentArray.put(JSONObject().apply {
                        put("type", "tool_use")
                        put("id", block.id)
                        put("name", block.name)
                        put("input", input)
                    })
                    toolUseBlocks.add(block)
                }
            }
        }

        val assistantMsg = JSONObject().apply {
            put("role", "assistant")
            put("content", contentArray)
        }

        return StreamResult(assistantMsg, toolUseBlocks, stopReason)
    }

    private suspend fun runTools(
        toolUseBlocks: List<ContentBlock>,
        listener: Listener,
        confirm: suspend (String) -> Boolean,
    ): JSONObject {
        val results = JSONArray()
        toolUseBlocks.forEach { block ->
            coroutineContext.ensureActive()
            val input: Map<String, Any?> = try {
                val args = JSONObject(block.inputJson.toString())
                args.keys().asSequence().associateWith { args.opt(it) }
            } catch (_: Exception) {
                emptyMap()
            }
            val result = try {
                tools.run(block.name, input, confirm)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Tool ${block.name} failed", e)
                CarTools.Result("The tool failed: ${e.message ?: e.javaClass.simpleName}", isError = true)
            }
            results.put(JSONObject().apply {
                put("type", "tool_result")
                put("tool_use_id", block.id)
                put("content", result.content)
                if (result.isError) put("is_error", true)
            })
        }
        return JSONObject().apply {
            put("role", "user")
            put("content", results)
        }
    }

    private fun contextNote(): String {
        val moving = car.isMoving
        val now = ZonedDateTime.now()
            .format(DateTimeFormatter.ofPattern("EEE d MMM yyyy, HH:mm", Locale.getDefault()))
        val parts = mutableListOf("Local time $now")
        val speed = car.speedKmh
        parts += when {
            moving && speed != null -> "the car is moving at about ${speed.roundToInt()} km/h"
            speed != null -> "the car is stopped or parked"
            else -> "speed unknown"
        }
        val readings = car.vehicleReadings()
        readings["battery_percent"]?.let { parts += "battery $it%" }
        readings["range_km"]?.let { parts += "range $it km" }
        val length = if (moving) Prefs.LENGTH_SHORT else prefs.answerLength
        val lengthRule = when (length) {
            Prefs.LENGTH_DETAILED ->
                "The driver is parked and wants detail: answer fully, still in spoken sentences."
            Prefs.LENGTH_NORMAL -> "Answer in up to four spoken sentences."
            else -> "Answer in one or two short spoken sentences."
        }
        return "Car context: ${parts.joinToString("; ")}. $lengthRule"
    }

    private fun userMessage(text: String) =
        JSONObject().put("role", "user").put("content", text)

    private fun rollback(mark: Int) {
        while (history.size > mark) history.removeAt(history.lastIndex)
    }

    private class ApiError(val code: Int) : Exception("API error $code")

    private fun friendly(e: Throwable): String = when {
        e is ApiError && (e.code == 401 || e.code == 403) ->
            "Claude session expired. Sign in again in the app."
        e is ApiError && e.code == 429 && prefs.model != Prefs.MODEL_HAIKU ->
            "Claude refused this model. Switch to Haiku in the Claude Drive app."
        e is ApiError && e.code == 429 -> "Rate limited. Try again in a minute."
        e is ApiError && e.code >= 500 -> "The server is busy. Try again in a moment."
        e is ApiError -> "Claude turned down the request (error ${e.code})."
        e is IOException -> "Can't reach Claude. The car may have no signal."
        else -> "Something went wrong: ${e.message ?: ""}"
    }

    companion object {
        private const val TAG = "ClaudeAgent"
        private const val MAX_STEPS = 10
        private const val IDLE_RESET_MS = 5 * 60_000L
        private const val API_URL = "https://api.anthropic.com/v1/messages"
        private const val API_VERSION = "2023-06-01"
        private val JSON_TYPE = "application/json".toMediaType()

        private val SYSTEM_PROMPT = """
            You are a voice assistant built into the driver's Zeekr 7X, an electric SUV. Everything you write is read aloud by text-to-speech, and the first lines also appear on the car's screen.

            How to answer:
            - Speak in plain conversational sentences. No markdown, lists, headings, emoji, URLs or tables, because they can't be spoken.
            - Lead with the answer. Follow the answer-length instruction in the latest car context note.
            - Use metric units: km, km/h, degrees Celsius, kWh and kW. Say numbers the way a person would.
            - While the car is moving, never ask the driver to read or look at anything.
            - For battery, range, speed or other car readings, call get_vehicle_status. If a reading is unavailable, say so plainly. Never guess battery, range or speed.
            - Starting navigation asks the driver to confirm. If they decline, acknowledge it in a few words.
            - You can't control driving, braking, steering, locks, windows or driver-assistance features. If asked, say so briefly.
            - If you don't know something, say so in one sentence.
        """.trimIndent()
    }
}
