package dev.claudedrive

import ai.moonshine.voice.AssetDownloader
import ai.moonshine.voice.JNI
import ai.moonshine.voice.ModelSpec
import ai.moonshine.voice.Transcriber
import android.content.Context
import android.util.Log
import java.io.File
import java.io.IOException

/** Downloads and loads Moonshine's small streaming English model. */
object MoonshineModel {

    const val DESCRIPTION = "about 140 MB"
    const val ARCH = JNI.MOONSHINE_MODEL_ARCH_SMALL_STREAMING
    private const val TAG = "MoonshineModel"
    private val spec: ModelSpec = ModelSpec.stt("en", ARCH, false, false)

    @Volatile
    private var current: ModelState? = null
    private var transcriber: Transcriber? = null

    fun state(context: Context): ModelState =
        current ?: if (isReady(context)) ModelState.Ready else ModelState.NotDownloaded

    fun isReady(context: Context) = current?.isBusy != true && AssetDownloader().isModelPresent(dir(context), spec)

    private fun dir(context: Context) = File(context.applicationContext.filesDir, "moonshine-small-streaming-en")

    /** Starts the download in the background unless it is already running or done. */
    @Synchronized
    fun download(context: Context) {
        val app = context.applicationContext
        if (current?.isBusy == true || isReady(app)) return
        current = ModelState.Downloading(0)
        Thread({
            current = try {
                AssetDownloader().ensureModelPresent(dir(app), spec) { _, index, total, done, size ->
                    val fileFraction = if (size > 0) done.toDouble() / size else 0.0
                    val overall = (index.coerceIn(0, total) + fileFraction) / total.coerceAtLeast(1)
                    current = ModelState.Downloading((overall * 100).toInt().coerceIn(0, 99))
                }
                ModelState.Ready
            } catch (e: Exception) {
                Log.w(TAG, "Model download failed", e)
                ModelState.Failed(if (e is IOException) "download failed, check the data connection" else "download failed: ${e.message}")
            }
        }, "moonshine-model-download").start()
    }

    /** Loads the model on first use; slow (a second or two), so call off the main thread. */
    @Synchronized
    fun load(context: Context): Transcriber {
        transcriber?.let { return it }
        return Transcriber().apply { loadFromFiles(dir(context).absolutePath, ARCH) }.also { transcriber = it }
    }
}
