package dev.claudedrive

import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.util.Log
import com.wireguard.android.backend.BackendException
import com.wireguard.android.backend.GoBackend
import com.wireguard.android.backend.Tunnel
import com.wireguard.config.BadConfigException
import com.wireguard.config.Config
import java.io.BufferedReader
import java.io.StringReader
import java.util.concurrent.Executors

/**
 * A WireGuard VPN with the driver's own tunnel config, using WireGuard's official library (its Go
 * implementation inside Android's VPN service, so no root is needed). Android runs one VPN at a
 * time: turning this on replaces any other VPN app's tunnel.
 */
object Vpn {

    private const val TAG = "Vpn"
    const val TUNNEL_NAME = "claudedrive"

    private val worker = Executors.newSingleThreadExecutor { Thread(it, "vpn") }
    private var backend: GoBackend? = null

    /** What the settings screen shows, e.g. after a failed connection. */
    @Volatile
    var lastError: String? = null
        private set

    private object ClaudeDriveTunnel : Tunnel {
        override fun getName() = TUNNEL_NAME
        override fun onStateChange(newState: Tunnel.State) {
            Log.i(TAG, "Tunnel is now $newState")
        }
    }

    @Synchronized
    private fun backend(context: Context): GoBackend =
        backend ?: GoBackend(context.applicationContext).also { backend = it }

    /** Brings the tunnel up when Android starts the VPN by itself ("Always-on VPN" in Android's settings). */
    fun registerAlwaysOn(context: Context) {
        val app = context.applicationContext
        GoBackend.setAlwaysOnCallback { worker.execute { connectNow(app) } }
    }

    fun isConfigured(context: Context) = Prefs(context).wireGuardConfig != null

    /** Non-null when the driver must allow Claude Drive to run a VPN first: start it from an activity. */
    fun consentIntent(context: Context): Intent? = VpnService.prepare(context)

    /** Checks a pasted or opened config. @return null if it's usable, otherwise what's wrong */
    fun check(text: String): String? = try {
        parse(text, onlyThisApp = false, packageName = "")
        null
    } catch (e: BadConfigException) {
        describe(e)
    } catch (e: Exception) {
        e.message ?: "That isn't a WireGuard config"
    }

    fun connect(context: Context, done: (String?) -> Unit = {}) {
        val app = context.applicationContext
        worker.execute { done(connectNow(app)) }
    }

    fun disconnect(context: Context, done: (String?) -> Unit = {}) {
        val app = context.applicationContext
        worker.execute { done(disconnectNow(app)) }
    }

    /** Blocks; not on the main thread. @return null if connected, otherwise why not */
    fun connectNow(context: Context): String? {
        val prefs = Prefs(context)
        val text = prefs.wireGuardConfig ?: return "No WireGuard config has been added".also { lastError = it }
        if (consentIntent(context) != null) {
            return "Claude Drive needs to be allowed to run a VPN. Allow it in Claude Drive's settings".also { lastError = it }
        }
        return try {
            val config = parse(text, prefs.wireGuardOnlyThisApp, context.packageName)
            backend(context).setState(ClaudeDriveTunnel, Tunnel.State.UP, config)
            lastError = null
            null
        } catch (e: Exception) {
            Log.w(TAG, "Couldn't connect", e)
            describe(e).also { lastError = it }
        }
    }

    /** Blocks; not on the main thread. */
    fun disconnectNow(context: Context): String? = try {
        backend(context).setState(ClaudeDriveTunnel, Tunnel.State.DOWN, null)
        lastError = null
        null
    } catch (e: Exception) {
        Log.w(TAG, "Couldn't disconnect", e)
        describe(e).also { lastError = it }
    }

    fun isUp(context: Context): Boolean =
        runCatching { backend(context).getState(ClaudeDriveTunnel) == Tunnel.State.UP }.getOrDefault(false)

    /** e.g. "connected to vpn.example.com, last handshake 12 s ago". */
    fun status(context: Context): String {
        if (!isConfigured(context)) return "not set up"
        if (!isUp(context)) return lastError?.let { "off: $it" } ?: "off"
        val server = runCatching {
            parse(Prefs(context).wireGuardConfig!!, false, "").peers.firstOrNull()?.endpoint?.orElse(null)?.host
        }.getOrNull()
        val handshake = runCatching {
            val stats = backend(context).getStatistics(ClaudeDriveTunnel)
            stats.peers().maxOfOrNull { stats.peer(it)?.latestHandshakeEpochMillis() ?: 0L } ?: 0L
        }.getOrDefault(0L)
        val to = server?.let { " to $it" } ?: ""
        return if (handshake <= 0) {
            "connecting$to (no reply from the server yet)"
        } else {
            val seconds = (System.currentTimeMillis() - handshake) / 1000
            // WireGuard renews the handshake every 2 minutes while traffic flows; much older means the server isn't answering.
            if (seconds > 180) "connected$to, but the server hasn't answered for ${seconds / 60} min"
            else "connected$to, last handshake $seconds s ago"
        }
    }

    internal fun parse(text: String, onlyThisApp: Boolean, packageName: String): Config =
        Config.parse(BufferedReader(StringReader(withScope(text, onlyThisApp, packageName))))

    /**
     * For "only Claude Drive": replaces any app list in the [Interface] section with this app alone.
     * Otherwise the config is used as written (all apps, unless it lists some itself).
     */
    internal fun withScope(text: String, onlyThisApp: Boolean, packageName: String): String {
        if (!onlyThisApp) return text
        val out = StringBuilder()
        var section = ""
        for (line in text.lines()) {
            val trimmed = line.trim()
            if (trimmed.startsWith("[")) {
                section = trimmed.lowercase()
                out.append(line).append('\n')
                if (section == "[interface]") out.append("IncludedApplications = ").append(packageName).append('\n')
                continue
            }
            val key = trimmed.substringBefore('=').trim().lowercase()
            if (section == "[interface]" && (key == "includedapplications" || key == "excludedapplications")) continue
            out.append(line).append('\n')
        }
        return out.toString()
    }

    private fun describe(e: Exception): String = when (e) {
        is BadConfigException -> "The config has a problem in [${e.section.name.lowercase()}] " +
            "${e.location.name.lowercase().replace('_', ' ')}: ${e.reason.name.lowercase().replace('_', ' ')}"
        is BackendException -> when (e.reason) {
            BackendException.Reason.VPN_NOT_AUTHORIZED -> "Claude Drive isn't allowed to run a VPN. Allow it in Claude Drive's settings"
            BackendException.Reason.UNABLE_TO_START_VPN -> "Android wouldn't start the VPN"
            BackendException.Reason.DNS_RESOLUTION_FAILURE -> "Couldn't look up the server's address. Is the car online?"
            BackendException.Reason.TUN_CREATION_ERROR -> "Android couldn't create the VPN connection"
            else -> "WireGuard error: ${e.reason.name.lowercase().replace('_', ' ')}"
        }
        else -> e.message ?: e.javaClass.simpleName
    }
}
