package app.ocmobile.runtime

import android.util.Log
import app.ocmobile.Graph
import app.ocmobile.data.RemoteShare
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * A Tailscale node of this phone for "Share this phone": tailscaled runs inside the Ubuntu proot in
 * userspace-networking mode (no TUN, no root), logs in with the saved auth key (or an API access
 * token that mints a one-use auth key) and publishes the RemoteShare port on the tailnet with
 * `tailscale serve --tcp`. A small asset script keeps it online for as long as we keep its proot
 * alive; when sharing stops the process is killed and proot takes tailscaled down with it.
 *
 * Optional: with no key saved nothing starts and sharing stays on the local network.
 */
object Tailscale {
    data class State(
        val enabled: Boolean = false,
        val wanted: Boolean = false,
        val starting: Boolean = false,
        val online: Boolean = false,
        val ip: String = "",
        val host: String = "",
        val message: String = "",
        /** The user's Tailscale switch (Graph.prefs.tailscaleEnabled). */
        val userEnabled: Boolean = true,
    )

    private const val TAG = "cl0udly-tailscale" // i18n-ignore
    private const val DIR = "/root/.config/cl0udly-tailscale"
    private const val SCRIPT = "$DIR/cl0udly-tailscale.sh"
    private const val STATUS = "$DIR/status"
    private const val LOG = "$DIR/run.log"
    private const val ASSET = "tailscale/cl0udly-tailscale.sh"

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Any()
    private var proc: Process? = null
    private var watch: Job? = null
    private var runningKey = ""

    private data class Report(val state: String, val ip: String, val host: String, val message: String)

    fun hasKey(): Boolean = Graph.prefs.tailscaleKey.isNotBlank()

    /** Whether Tailscale is allowed to run while sharing (the user's switch). */
    fun isEnabled(): Boolean = Graph.prefs.tailscaleEnabled

    /** Turn Tailscale on or off without touching the saved key; applies right away. */
    fun setEnabled(on: Boolean) {
        Graph.prefs.tailscaleEnabled = on
        reconcile()
    }

    fun setKey(raw: String) {
        Graph.prefs.tailscaleKey = raw.trim()
        reconcile()
    }

    fun clearKey() {
        Graph.prefs.tailscaleKey = ""
        reconcile()
    }

    /** Matches the node to "Share this phone" being on (and the local server up) with a key saved. */
    fun reconcile() {
        scope.launch { applyNow() }
    }

    private fun applyNow() {
        var refreshShare = false
        synchronized(lock) {
            val key = Graph.prefs.tailscaleKey.trim()
            val userEnabled = Graph.prefs.tailscaleEnabled
            val hadKey = key.isNotBlank()
            val want = hadKey && userEnabled &&
                Graph.prefs.remoteShareOn && Graph.runtime.state.value is RuntimeState.Running
            if (!want) {
                val wasOnline = _state.value.online || _state.value.ip.isNotBlank()
                stopLocked()
                Graph.paths.host(STATUS).delete()
                _state.value = State(
                    enabled = hadKey,
                    userEnabled = userEnabled,
                    message = when {
                        !hadKey -> ""
                        !userEnabled -> "Off"
                        else -> ""
                    },
                )
                refreshShare = wasOnline
            } else if (proc?.isAlive == true && runningKey == key) {
                _state.value = _state.value.copy(enabled = true, wanted = true, userEnabled = userEnabled)
            } else {
                val wasOnline = _state.value.online || _state.value.ip.isNotBlank()
                stopLocked()
                runningKey = key
                _state.value = State(
                    enabled = true, wanted = true, starting = true,
                    message = "Starting Tailscale…", userEnabled = userEnabled,
                )
                startLocked(key)
                refreshShare = wasOnline
            }
        }
        // Called outside the lock: refresh() only rebuilds the URL list from Tailscale.shareUrl()
        // (which reads the state flow without locking) and never calls reconcile(), so no loop.
        if (refreshShare) RemoteShare.refresh()
    }

    private fun startLocked(key: String) {
        if (!Graph.paths.rootfsReady) {
            _state.value = _state.value.copy(starting = false, message = "Install the Ubuntu environment first")
            return
        }
        val ok = runCatching {
            Graph.paths.host(DIR).mkdirs()
            val script = Graph.paths.host(SCRIPT)
            Graph.app.assets.open(ASSET).use { inp -> script.outputStream().use { out -> inp.copyTo(out) } }
            Graph.paths.host(LOG).also { if (it.length() > 64 * 1024) it.writeText("") }
            true
        }.getOrDefault(false)
        if (!ok) {
            _state.value = _state.value.copy(starting = false, message = "Could not write the Tailscale script")
            return
        }
        Graph.paths.host(STATUS).delete()
        val env = mapOf(
            "TS_DIR" to DIR,
            "TS_KEY" to key,
            "TS_PORT" to RemoteShare.PORT.toString(),
            "TS_HOST" to hostname(),
        )
        val p = runCatching {
            Graph.runtime.startGuest(
                listOf("/bin/bash", SCRIPT), "/root", env, Graph.paths.host(LOG),
                hostEnv = mapOf("PROOT_NO_SECCOMP" to "1"),
            )
        }.getOrNull()
        if (p == null) {
            _state.value = _state.value.copy(starting = false, message = "Could not start Tailscale")
            return
        }
        proc = p
        Log.i(TAG, "tailscale started for ${RemoteShare.PORT}") // i18n-ignore
        watch = scope.launch { watchStatus(p) }
    }

    private fun stopLocked() {
        watch?.cancel()
        watch = null
        val p = proc
        proc = null
        runningKey = ""
        if (p != null) {
            runCatching { p.destroy() }
            runCatching { if (!p.waitFor(1500, TimeUnit.MILLISECONDS)) p.destroyForcibly() }
        }
        Graph.paths.host(STATUS).delete()
    }

    private suspend fun watchStatus(p: Process) {
        val statusFile = Graph.paths.host(STATUS)
        var lastOnline = false
        var lastIp = ""
        while (true) {
            if (!p.isAlive) {
                val code = runCatching { p.exitValue() }.getOrNull()
                synchronized(lock) {
                    if (proc === p) {
                        proc = null
                        _state.value = _state.value.copy(
                            starting = false, online = false, ip = "", host = "",
                            message = "Tailscale stopped" + (code?.let { " ($it)" } ?: ""),
                        )
                    }
                }
                if (lastOnline) RemoteShare.refresh()
                return
            }
            val r = readStatus(statusFile)
            if (r != null) {
                val online = r.state == "online" && r.ip.isNotBlank()
                val starting = r.state != "online" && r.state != "error"
                synchronized(lock) {
                    if (proc === p) {
                        _state.value = _state.value.copy(
                            starting = starting,
                            online = online,
                            ip = r.ip,
                            host = r.host,
                            message = if (r.state == "online") "" else r.message,
                        )
                    }
                }
                if (online != lastOnline || r.ip != lastIp) {
                    lastOnline = online
                    lastIp = r.ip
                    RemoteShare.refresh()
                }
            }
            delay(1000)
        }
    }

    private fun readStatus(f: File): Report? = runCatching {
        if (!f.exists()) return@runCatching null
        val map = f.readLines().mapNotNull { line ->
            val i = line.indexOf('=')
            if (i > 0) line.substring(0, i) to line.substring(i + 1) else null
        }.toMap()
        val st = map["state"] ?: return@runCatching null
        Report(st, map["ip"].orEmpty(), map["host"].orEmpty(), map["message"].orEmpty())
    }.getOrNull()

    /** URL of the RemoteShare port on the tailnet, when the node is online. */
    fun shareUrl(): String? {
        val s = _state.value
        if (!s.online || s.ip.isBlank()) return null
        return "http://${s.ip}:${RemoteShare.PORT}"
    }

    private fun hostname(): String {
        val raw = Graph.prefs.userName.ifBlank { android.os.Build.MODEL ?: "phone" }
        val slug = raw.lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-').take(24).trim('-')
        return "cl0udly-" + slug.ifBlank { "phone" }
    }
}
