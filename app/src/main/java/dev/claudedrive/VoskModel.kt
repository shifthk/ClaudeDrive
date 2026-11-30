package dev.claudedrive

import android.content.Context
import android.util.Log
import okhttp3.OkHttpClient
import okhttp3.Request
import org.vosk.LibVosk
import org.vosk.LogLevel
import org.vosk.Model
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.zip.ZipInputStream

/** Downloads, unpacks and loads the small offline Vosk model. */
object VoskModel {

    const val DESCRIPTION = "about 40 MB"
    private const val TAG = "VoskModel"
    private const val URL = "https://alphacephei.com/vosk/models/vosk-model-small-en-us-0.15.zip"
    private const val READY_MARKER = ".ready"

    @Volatile
    private var current: ModelState? = null
    private var model: Model? = null

    fun state(context: Context): ModelState =
        current ?: if (isReady(context)) ModelState.Ready else ModelState.NotDownloaded

    fun isReady(context: Context) = File(dir(context), READY_MARKER).exists()

    private fun dir(context: Context) = File(context.applicationContext.filesDir, "vosk-model")

    /** Starts the download in the background unless it is already running or done. */
    @Synchronized
    fun download(context: Context) {
        val app = context.applicationContext
        if (current?.isBusy == true || isReady(app)) return
        current = ModelState.Downloading(0)
        Thread({
            current = try {
                fetchAndUnpack(app)
                ModelState.Ready
            } catch (e: Exception) {
                Log.w(TAG, "Model download failed", e)
                ModelState.Failed(if (e is IOException) "download failed, check the data connection" else "download failed: ${e.message}")
            }
        }, "vosk-model-download").start()
    }

    private fun fetchAndUnpack(context: Context) {
        val zip = File(context.cacheDir, "vosk-model.zip")
        val http = OkHttpClient.Builder().readTimeout(60, TimeUnit.SECONDS).build()
        http.newCall(Request.Builder().url(URL).build()).execute().use { resp ->
            if (!resp.isSuccessful) throw IOException("HTTP ${resp.code}")
            val body = resp.body ?: throw IOException("Empty response")
            val total = body.contentLength()
            body.byteStream().use { input ->
                zip.outputStream().use { out ->
                    val buf = ByteArray(64 * 1024)
                    var done = 0L
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        done += n
                        if (total > 0) current = ModelState.Downloading((done * 100 / total).toInt())
                    }
                }
            }
        }

        current = ModelState.Unpacking
        val target = dir(context)
        val staging = File(context.filesDir, "vosk-model-staging")
        staging.deleteRecursively()
        staging.mkdirs()
        val root = staging.canonicalPath + File.separator
        ZipInputStream(zip.inputStream().buffered()).use { zin ->
            while (true) {
                val entry = zin.nextEntry ?: break
                // Drop the archive's top-level folder so files land directly in the model dir.
                val relative = entry.name.substringAfter('/', "")
                if (relative.isEmpty()) continue
                val out = File(staging, relative)
                if (!out.canonicalPath.startsWith(root)) throw IOException("Bad entry in model archive")
                if (entry.isDirectory) {
                    out.mkdirs()
                } else {
                    out.parentFile?.mkdirs()
                    out.outputStream().use { zin.copyTo(it) }
                }
            }
        }
        zip.delete()
        target.deleteRecursively()
        if (!staging.renameTo(target)) throw IOException("Couldn't move the model into place")
        File(target, READY_MARKER).createNewFile()
    }

    /** Loads the model on first use; slow (about a second), so call off the main thread. */
    @Synchronized
    fun load(context: Context): Model {
        model?.let { return it }
        LibVosk.setLogLevel(LogLevel.WARNINGS)
        return Model(dir(context).absolutePath).also { model = it }
    }
}
