package app.ocmobile.runtime

import android.util.Log
import app.ocmobile.Graph
import app.ocmobile.api.OpenCodeApi
import app.ocmobile.api.str
import app.ocmobile.data.HiddenSessions
import app.ocmobile.data.Limits
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Exit-IP rotation for the free OpenCode models, using the exact Mobile TK mtk-ipboost engine
 * (oc-switchboard + wireproxy + wgcf for WARP, Privoxy/Tor, or the free proxy list).
 *
 * The engine runs inside the Ubuntu rootfs under one long-lived proot session (the "holder"), because
 * proot --kill-on-exit would otherwise take down wireproxy/switchboard/tor when a short command ends.
 * OpenCode's traffic goes through a local TCP front on 127.0.0.1:41000 that relays to the engine's HTTP
 * proxy address (usually 127.0.0.1:40000). Local, LAN and Tailscale destinations stay on the device.
 * A route is only reported as ready after the trace through it shows WARP/plus (for WARP), gateway TLS
 * succeeds, and the exit IP key actually changed on rotation.
 */
object Egress {
    data class State(
        val preset: String = "off",
        val phase: String = "idle", // idle | starting | rotating | verifying | ready | error
        val ip: String = "",
        val warp: String = "",
        val loc: String = "",
        val backend: String = "",
        val message: String = "",
        val log: List<String> = emptyList(),
        val busy: Boolean = false,
        /** Which exit IP try this is (1-based) and how many are allowed before giving up. */
        val attempt: Int = 0,
        val maxAttempts: Int = 0,
        /** true = the free model answered over this IP, false = rate limited, null = not checked yet. */
        val clean: Boolean? = null,
        /** Why the route moved: "limit" (a chat hit the limit) or "manual" (the New IP button). */
        val reason: String = "",
        /** The chat that hit the limit, so its screen can show the live output card. */
        val chat: String = "",
        /** When the last rotation/check finished: the UI keeps the result up for a few seconds. */
        val endedAt: Long = 0,
        /** Second lane: helpers/subagents leave through the idle WARP slot with its own exit IP. */
        val helperReady: Boolean = false,
        val helperIp: String = "",
        val helperLoc: String = "",
        val helperBackend: String = "",
        /** Chat lanes: chat 1..CHAT_LANES get their own exit IP (own WARP slot), chat 0 = the main route. */
        val lanes: List<Lane> = emptyList(),
    )

    /** One chat lane: its WARP slot's local port and exit IP. */
    data class Lane(
        val index: Int,
        val port: Int = 0,
        val ip: String = "",
        val loc: String = "",
        val ready: Boolean = false,
    )

    /** How many fresh exit IPs to try before giving up (same idea as ROTATE_TRIES_MAX in opencode-infinite). */
    const val MAX_TRIES = 4
    /** Extra exit IPs for chats (lane 0 is the main route): each is a dedicated WARP slot. */
    const val CHAT_LANES = 2
    const val FRONT_PORT = 41000
    /** Front for the helpers lane (agents/subagents): same idea, exit IP from the idle WARP slot. */
    const val HELPER_FRONT_PORT = 41001

    /** Private ports for this app's copy of the engine; Mobile TK owns 40000/40011/40012. */
    private const val ENGINE_PORT = 40200
    private const val ENGINE_SLOT_A = 40211
    private const val ENGINE_SLOT_B = 40212

    private const val MTK_HOME = "/root/.config/mtk-ipboost"
    private const val OC_STATE = "/root/.config/opencode-infinite"
    private const val WG_DIR = "$OC_STATE/warp-wg"
    private const val BIN_DIR = "/root/.local/bin"
    private const val RUNNER = "$BIN_DIR/cl0udly-runner"
    private const val WRAPPER = "$MTK_HOME/cl0udly-egress.sh"
    private const val CMD_DIR = "/tmp/cl0udly-egress"

    private val ASSET_FILES = listOf(
        "hook.sh", "install.sh", "uninstall.sh", "mtk-ipboost.conf", "proxy_sources.txt",
        "bin/mtk-ip", "conf/endpoints.conf", "warp-cli", "cl0udly-egress.sh",
        "lib/core.sh", "lib/pool.sh", "lib/warp.sh", "lib/proxy.sh", "lib/tor.sh",
        "lib/hunt.sh", "lib/proxy_test.sh",
    )

    /**
     * proot's seccomp acceleration loses the accept4 exit stop on multi-thread tracees and injects -ENOSYS
     * into wireproxy/tor ("function not implemented"), killing their listeners. Force ptrace-only for the
     * egress helpers, like Mobile TK's mtk-debian.sh does. PROOT_NO_SECCOMP is read by proot itself, so it
     * must go in the host environment, never in the guest env passed to `env -i`.
     */
    private val EGRESS_HOST_ENV = mapOf("PROOT_NO_SECCOMP" to "1")

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    /** Its own scope: delayed work outlives a screen. */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutex = Mutex()
    private val frontLock = Any()
    private var serverSocket: ServerSocket? = null
    private var helperSocket: ServerSocket? = null
    private var pool: ExecutorService? = null
    @Volatile private var candidates: List<Pair<String, Int>> = emptyList()
    /** Upstream proxy for the helpers lane only (the idle WARP slot). */
    @Volatile private var helperCandidates: List<Pair<String, Int>> = emptyList()
    /** Open upstream sockets per front lane (0 = main route, 1 = helpers): closed when the exit changes. */
    private val tunnels = arrayOf(
        java.util.concurrent.ConcurrentHashMap.newKeySet<Socket>(),
        java.util.concurrent.ConcurrentHashMap.newKeySet<Socket>(),
    )
    private val logLock = Any()
    private val holderLock = Any()
    private var holder: Process? = null
    private var cacheLoaded = false

    /** Restores the last verified exit from prefs, so reopening the app does not rotate just to come up. */
    private fun loadCache() {
        if (cacheLoaded) return
        cacheLoaded = true
        val raw = runCatching { Graph.prefs.egressCache }.getOrDefault("")
        if (raw.isBlank()) return
        runCatching {
            val o = org.json.JSONObject(raw)
            val preset = o.optString("preset")
            if (preset.isBlank() || preset != Graph.prefs.egressPreset) return
            val host = o.optString("host")
            val port = o.optInt("port", 0)
            val ip = o.optString("ip")
            if (ip.isBlank() || host.isBlank() || port <= 0) return
            val clean = when (o.optString("clean")) { "true" -> true; "false" -> false; else -> null }
            candidates = listOf(host to port)
            _state.update {
                it.copy(
                    preset = preset, phase = "ready", ip = ip, warp = o.optString("warp"), loc = o.optString("loc"),
                    backend = o.optString("backend"), clean = clean, busy = false,
                    message = when (clean) { true -> "clean"; false -> "limit"; else -> "" },
                )
            }
            if (clean != false) EgressLimit.onClean(ip)
        }
    }

    /** Keeps the current verified exit on disk so the next app launch starts with the same IP. */
    private fun saveCache() {
        val st = _state.value
        val hp = candidates.firstOrNull()
        if (st.preset == "off" || st.ip.isBlank() || hp == null) { clearCache(); return }
        runCatching {
            val o = org.json.JSONObject()
            o.put("preset", st.preset)
            o.put("ip", st.ip)
            o.put("warp", st.warp)
            o.put("loc", st.loc)
            o.put("backend", st.backend)
            o.put("host", hp.first)
            o.put("port", hp.second)
            o.put("clean", when (st.clean) { true -> "true"; false -> "false"; else -> "" })
            Graph.prefs.egressCache = o.toString()
        }
    }

    private fun clearCache() {
        runCatching { Graph.prefs.egressCache = "" }
    }

    private data class Trace(val ip: String, val warp: String, val loc: String)

    // ---------- public entry points ----------

    /** The proxy environment for `opencode serve`, or empty when the route is off or could not come up. */
    suspend fun prepareForServer(): Map<String, String> {
        if (Graph.prefs.egressPreset == "off") return emptyMap()
        val ok = runCatching { ensureReady() }.getOrDefault(false)
        return if (ok) envForServer() else emptyMap()
    }

    fun envForServer(): Map<String, String> {
        if (Graph.prefs.egressPreset == "off") return emptyMap()
        return proxyEnv(FRONT_PORT)
    }

    /**
     * Proxy env for helper/subagent processes: the helpers lane (its own exit IP) when the split is on
     * and the lane came up, otherwise the main route — never a dead proxy address.
     */
    fun envForAgents(): Map<String, String> {
        if (Graph.prefs.egressPreset == "off") return emptyMap()
        val split = Graph.prefs.egressSplitHelpers && _state.value.helperReady
        return proxyEnv(if (split) HELPER_FRONT_PORT else FRONT_PORT)
    }

    private fun proxyEnv(port: Int): Map<String, String> {
        val p = "http://127.0.0.1:$port"
        return mapOf(
            "HTTP_PROXY" to p, "HTTPS_PROXY" to p, "ALL_PROXY" to p,
            "http_proxy" to p, "https_proxy" to p, "all_proxy" to p,
            "NO_PROXY" to "localhost,127.0.0.1,::1", "no_proxy" to "localhost,127.0.0.1,::1",
        )
    }

    /** Turns the helpers lane on or off (Settings → New IP: same IP or a separate one for helpers). */
    suspend fun setSplitHelpers(on: Boolean) {
        Graph.prefs.egressSplitHelpers = on
        if (Graph.prefs.egressPreset == "off") return
        runCatching { ensureReady() }
        mutex.withLock { withContext(Dispatchers.IO) { if (on) helperUpLocked() else helperStopLocked() } }
    }

    /** Brings the selected route up if it is not up yet; true when the front has a working exit. */
    suspend fun ensureReady(): Boolean = mutex.withLock {
        withContext(Dispatchers.IO) { ensureLocked(rotate = false) }
    }

    /**
     * Swaps the route for a brand-new exit IP (same preset). True when the front now uses a different exit.
     * The server stays up: connections pinned to the old exit are closed instead, so OpenCode's kept-alive
     * pool opens fresh ones through the new route (no server restart, no lost chat list or runtime state).
     */
    suspend fun rotate(chat: String = ""): Boolean {
        val ok = mutex.withLock {
            withContext(Dispatchers.IO) { ensureLocked(rotate = true, chat = chat) }
        }
        if (ok) cutTunnels(0)
        return ok
    }

    /**
     * Saves the preset and brings it up. The server is only restarted when the proxy is switched on or off
     * (its environment changes); between WARP, proxy list and Tor the front port stays the same, so the
     * running server follows the new route without going down.
     */
    suspend fun selectPreset(preset: String) {
        val before = Graph.prefs.egressPreset
        val rt = Graph.runtime.state.value
        val wasRunning = rt is RuntimeState.Running || rt is RuntimeState.Starting
        val crossesOff = (before == "off") != (preset == "off")
        if (wasRunning && crossesOff) { Graph.runtime.stopServer(); delay(2000) }
        Graph.prefs.egressPreset = preset
        if (preset == "off") {
            EgressLimit.reset()
            mutex.withLock { withContext(Dispatchers.IO) { stopAllLocked() } }
            cutTunnels(0); cutTunnels(1)
            _state.update { State(preset = "off") }
        } else {
            runCatching { ensureReady() }
            cutTunnels(0)
        }
        if (wasRunning && crossesOff) Graph.runtime.startServer()
    }

    /** Sessions the IP probe opens: hidden from the chat list and from the limit handlers. */
    fun isProbe(sessionId: String): Boolean = sessionId in probeIds

    private val probeIds = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    private suspend fun ensureLocked(rotate: Boolean, chat: String = ""): Boolean {
        val preset = Graph.prefs.egressPreset
        if (preset == "off") { stopAllLocked(); return false }
        if (!startFront()) {
            _state.update { it.copy(phase = "error", preset = preset, busy = false, message = "Local proxy could not listen on 127.0.0.1:$FRONT_PORT", endedAt = System.currentTimeMillis()) }
            return false
        }
        loadCache()
        val before = _state.value
        // Already verified on this preset: confirm the route still answers before trusting it.
        if (!rotate && before.preset == preset && before.phase == "ready") {
            val hp = candidates.firstOrNull()
            if (hp != null) {
                val t = traceVia(hp.first, hp.second, 5000)
                if (t != null && t.ip == before.ip &&
                    (preset != "warp" || t.warp == "on" || t.warp == "plus") &&
                    gatewayOk(hp.first, hp.second, 10_000)
                ) {
                    // same route as before: the helpers lane may still need raising (app reopened, toggle on)
                    if (Graph.prefs.egressSplitHelpers) { if (!_state.value.helperReady) helperUpLocked() }
                    else helperStopLocked()
                    return true
                }
                addLog("saved route stopped answering — bringing it up again")
            }
        }
        if (before.preset != preset) {
            if (before.preset == "warp" || before.lanes.isNotEmpty()) { LaneServers.stopAll(); stopLanesLocked() }
            stopBackendsLocked()
            clearCache()
            _state.update { it.copy(preset = preset, ip = "", warp = "", loc = "", backend = "", clean = null, lanes = if (preset == "warp") it.lanes else emptyList()) }
        }
        if (!prepareGuest()) {
            val msg = if (!Graph.paths.rootfsReady) "Install the Ubuntu environment first" else "Could not install the egress engine"
            _state.update { it.copy(phase = "error", busy = false, preset = preset, message = msg, endedAt = System.currentTimeMillis()) }
            addLog(msg)
            return false
        }
        if (!ensureDeps(preset)) {
            val msg = if (preset == "tor") "Could not install curl/tor/privoxy in Ubuntu" else "Could not install curl in Ubuntu"
            _state.update { it.copy(phase = "error", busy = false, preset = preset, message = msg, endedAt = System.currentTimeMillis()) }
            return false
        }
        val startedAt = System.currentTimeMillis()
        var ok = false
        var clean: Boolean? = null
        var failMsg = ""
        var lastIp = before.ip.trim()
        if (rotate && chat.isNotBlank()) EgressLimit.onLimit(EgressLimit.MAIN)
        for (attempt in 1..MAX_TRIES) {
            val doRotate = rotate || attempt > 1
            _state.update {
                it.copy(
                    preset = preset, busy = true,
                    phase = if (doRotate) "rotating" else "starting",
                    attempt = attempt, maxAttempts = MAX_TRIES, clean = null,
                    ip = "", warp = "", loc = "", backend = "",
                    reason = when { chat.isNotBlank() -> "limit"; rotate -> "manual"; else -> "" },
                    chat = if (rotate) chat else "", message = "", endedAt = 0,
                )
            }
            addLog(if (doRotate) "trying IP $attempt/$MAX_TRIES" else "bringing $preset up")
            val cmd = if (doRotate) "rotate" else "up"
            val timeout = if (preset == "tor") 360_000L else 240_000L
            val (rc, out) = guestRun("bash $WRAPPER $cmd $preset", timeout)
            logGuestOutput(preset, out, hideProxyUrl = true)
            if (rc == -2) {
                addLog("$preset: engine timed out")
                failMsg = when (preset) {
                    "warp" -> "Cloudflare WARP did not come up"
                    "proxy" -> "No working free proxy found"
                    "tor" -> "Tor did not come up"
                    else -> "Unknown route"
                }
                continue
            }
            if (rc != 0) {
                failMsg = when (preset) {
                    "warp" -> "Cloudflare WARP did not come up"
                    "proxy" -> "No working free proxy found"
                    "tor" -> "Tor did not come up"
                    else -> "Unknown route"
                }
                continue
            }
            val url = out.lines().lastOrNull { it.startsWith("PROXY_URL=") }?.substringAfter("=")?.trim().orEmpty()
            val hp = parseProxyUrl(url)
            if (hp == null) {
                addLog("$preset: engine returned no proxy address")
                failMsg = "No exit address from the $preset engine"
                continue
            }
            val t = traceVia(hp.first, hp.second, 8000)
            if (t == null) {
                addLog("$preset: trace failed via ${hp.first}:${hp.second}")
                failMsg = "No exit IP via $preset"
                continue
            }
            if (preset == "warp" && t.warp != "on" && t.warp != "plus") {
                addLog("warp: exit is not WARP (${t.warp.ifBlank { "off" }})")
                failMsg = "Cloudflare WARP did not come up"
                continue
            }
            if (!gatewayOk(hp.first, hp.second, 15_000)) {
                addLog("$preset: opencode.ai TLS failed via ${hp.first}:${hp.second}")
                failMsg = "Gateway TLS failed through the new route"
                continue
            }
            val newIp = t.ip.trim()
            // the free-model limit follows the /64 (and the engine's seen list keys on it), not the full address
            if (doRotate && ipKey(lastIp).isNotBlank() && ipKey(newIp) == ipKey(lastIp)) {
                addLog("$preset: exit is still on ${ipKey(newIp)} — asking for another")
                failMsg = "The exit IP did not change"
                continue
            }
            candidates = listOf(hp)
            setRoute(t, backendLabel(preset, hp))
            lastIp = newIp
            addLog("route $preset via ${hp.first}:${hp.second}: ${t.ip} ${t.loc}${if (t.warp.isNotBlank()) " warp=${t.warp}" else ""}")
            ok = true
            _state.update { it.copy(phase = "verifying", busy = true) }
            val res = probeLocked()
            clean = res
            if (res == false) {
                addLog("IP ${_state.value.ip} is rate limited — trying another")
                burnExit(t.ip)
                ok = false
                failMsg = "Every new IP was still rate limited"
                continue
            }
            break
        }
        val now = System.currentTimeMillis()
        if (ok) {
            _state.update {
                it.copy(
                    preset = preset, phase = "ready", busy = false, clean = clean, endedAt = now,
                    message = when (clean) { true -> "clean"; false -> "limit"; else -> "" },
                )
            }
            if (clean != false) EgressLimit.onClean(_state.value.ip, EgressLimit.MAIN, now)
            if (clean != true) addLog("route ready: ${_state.value.ip} ${_state.value.loc}".trim())
            else addLog("clean IP ${_state.value.ip} ${_state.value.loc} ${_state.value.backend}".trim())
            saveCache()
            if (Graph.prefs.egressSplitHelpers) helperUpLocked() else helperStopLocked()
            return true
        }
        _state.update {
            it.copy(
                phase = "error", busy = false, preset = preset, clean = clean, endedAt = now,
                message = failMsg.ifBlank { "No working exit IP" },
            )
        }
        // Do not restore a dead/limited exit as "ready" on the next launch.
        clearCache()
        helperStopLocked()
        scope.launch { runCatching { addLog("no working exit after ${((System.currentTimeMillis() - startedAt) / 1000)}s") } }
        return false
    }

    // ---------- helpers lane: a second exit IP for agents/subagents ----------

    /**
     * Brings the helpers lane up on the WARP slot the main route is not using: a fresh endpoint race
     * (preferring a /64 other than the chat's IP) with the idle slot left running as the upstream of the
     * 127.0.0.1:41001 front. Only WARP has a second slot; other presets keep helpers on the chat IP.
     */
    private fun helperUpLocked() {
        if (Graph.prefs.egressPreset != "warp" || !Graph.prefs.egressSplitHelpers) { helperStopLocked(); return }
        helperCandidates = emptyList()
        _state.update { it.copy(helperReady = false, helperIp = "", helperLoc = "", helperBackend = "") }
        val mainIp = _state.value.ip
        val (rc, out) = guestRun("bash $WRAPPER helper-up warp $mainIp", 150_000)
        val url = out.lines().lastOrNull { it.startsWith("PROXY_URL=") }?.substringAfter("=")?.trim().orEmpty()
        val hp = parseProxyUrl(url)
        if (rc != 0 || hp == null) {
            addLog("helpers lane: could not come up")
            return
        }
        val t = traceVia(hp.first, hp.second, 8000)
        if (t == null || (t.warp != "on" && t.warp != "plus")) {
            addLog("helpers lane: no WARP exit via ${hp.first}:${hp.second}")
            runCatching { guestRun("bash $WRAPPER helper-stop", 20_000) }
            return
        }
        helperCandidates = listOf(hp)
        _state.update { it.copy(helperReady = true, helperIp = t.ip, helperLoc = t.loc, helperBackend = "warp (${hp.second})") }
        cutTunnels(1)
        val same = if (mainIp.isNotBlank() && t.ip == mainIp) " (same /64 as chat)" else ""
        addLog("helpers lane: ${t.ip} ${t.loc} via ${hp.second}$same".trim())
    }

    /** Stops the helpers lane (its slot and its route) without touching the main route. */
    private fun helperStopLocked() {
        val had = _state.value.helperReady || _state.value.helperIp.isNotBlank() || _state.value.helperBackend.isNotBlank() || helperCandidates.isNotEmpty()
        helperCandidates = emptyList()
        if (had) {
            _state.update { it.copy(helperReady = false, helperIp = "", helperLoc = "", helperBackend = "") }
            if (holderAlive()) runCatching { guestRun("bash $WRAPPER helper-stop", 20_000) }
            cutTunnels(1)
        }
    }

    // ---------- chat lanes: one exit IP per chat ----------

    /** Turns per-chat exit IPs on or off (Settings → New IP). On: brings every WARP lane up; off: stops them. */
    suspend fun setSplitChats(on: Boolean) {
        Graph.prefs.egressPerChat = on
        if (!on) {
            LaneServers.stopAll()
            mutex.withLock { withContext(Dispatchers.IO) { stopLanesLocked() } }
            return
        }
        if (Graph.prefs.egressPreset == "off") return
        runCatching { ensureReady() }
        if (Graph.prefs.egressPreset == "warp") for (i in 1..CHAT_LANES) runCatching { ensureLane(i) }
    }

    /** Lane [index] (1..CHAT_LANES): its dedicated WARP slot up with an exit IP other than the main route and the other lanes. */
    suspend fun ensureLane(index: Int): Boolean = mutex.withLock {
        withContext(Dispatchers.IO) { ensureLaneLocked(index) }
    }

    /** Swaps one lane's exit IP (a chat of that lane hit a free-model limit): new endpoint, same port, same server. */
    suspend fun rotateLane(index: Int, chat: String = ""): Boolean = mutex.withLock {
        withContext(Dispatchers.IO) {
            if (Graph.prefs.egressPreset != "warp" || index !in 1..CHAT_LANES) return@withContext false
            // the limit that asked for this swap counts against the lane's own IP, not the main route's
            if (chat.isNotBlank()) EgressLimit.onLimit(EgressLimit.laneKey(index))
            val old = _state.value.lanes.firstOrNull { it.index == index }
            val oldKey = old?.ip?.takeIf { it.isNotBlank() }?.let { ipKey(it) }
            repeat(2) {
                setLane(Lane(index, old?.port ?: 0))
                if (!ensureLaneLocked(index)) return@withContext false
                val now = _state.value.lanes.firstOrNull { it.index == index }
                if (now == null || !now.ready) return@withContext false
                if (oldKey == null || ipKey(now.ip) != oldKey) {
                    addLog("lane $index: new exit ${now.ip} ${now.loc}".trim())
                    return@withContext true
                }
                addLog("lane $index: exit is still on $oldKey, trying another")
            }
            false
        }
    }

    /** Env for the lane's opencode server: its provider traffic (and its tools) leave through the lane's own port. */
    fun laneEnv(index: Int): Map<String, String> {
        if (Graph.prefs.egressPreset != "warp") return emptyMap()
        val l = _state.value.lanes.firstOrNull { it.index == index && it.ready && it.port > 0 } ?: return emptyMap()
        return proxyEnv(l.port)
    }

    fun lane(index: Int): Lane? = _state.value.lanes.firstOrNull { it.index == index }

    private fun ensureLaneLocked(index: Int): Boolean {
        if (Graph.prefs.egressPreset != "warp" || index !in 1..CHAT_LANES) return false
        val cur = _state.value.lanes.firstOrNull { it.index == index }
        if (cur?.ready == true && cur.port > 0 && lanePortOpen(cur.port)) return true
        val others = _state.value.lanes.filter { it.index != index && it.ready && it.ip.isNotBlank() }.map { it.ip }
        val cmd = "bash $WRAPPER lane-up warp c$index" + if (others.isEmpty()) "" else " " + others.joinToString(" ")
        val (rc, out) = guestRun(cmd, 150_000)
        val ip = out.lines().lastOrNull { it.startsWith("LANE_IP=") }?.substringAfter("=")?.trim().orEmpty()
        val loc = out.lines().lastOrNull { it.startsWith("LANE_LOC=") }?.substringAfter("=")?.trim().orEmpty()
        val url = out.lines().lastOrNull { it.startsWith("PROXY_URL=") }?.substringAfter("=")?.trim().orEmpty()
        val port = parseProxyUrl(url)?.second ?: cur?.port ?: 0
        val ok = rc == 0 && ip.isNotBlank() && port > 0
        setLane(Lane(index, port, if (ok) ip else "", if (ok) loc else "", ok))
        if (ok) EgressLimit.onClean(ip, EgressLimit.laneKey(index))
        addLog(if (ok) "lane $index: exit $ip $loc".trim() else "lane $index: could not come up")
        return ok
    }

    private fun stopLanesLocked() {
        for (i in 1..CHAT_LANES) laneStopLocked(i)
    }

    private fun laneStopLocked(index: Int) {
        if (index !in 1..CHAT_LANES) return
        val had = _state.value.lanes.any { it.index == index && (it.ready || it.port > 0) }
        if (had && holderAlive()) runCatching { guestRun("bash $WRAPPER lane-stop warp c$index", 20_000) }
        setLane(Lane(index, 0))
    }

    private fun setLane(l: Lane) {
        _state.update { st ->
            val rest = st.lanes.filter { it.index != l.index }
            st.copy(lanes = (rest + l).sortedBy { it.index })
        }
    }

    private fun lanePortOpen(port: Int): Boolean = runCatching {
        java.net.Socket().use { it.connect(java.net.InetSocketAddress("127.0.0.1", port), 600); true }
    }.getOrDefault(false)

    /**
     * A tiny free-model request through the local server (and so through the front proxy): a real answer means
     * the exit IP is clean, a limit answer means it is burned, anything else leaves it unknown (null).
     */
    private suspend fun probeLocked(): Boolean? {
        if (Graph.devices.isRemote) return null
        if (Graph.runtime.state.value !is RuntimeState.Running) return null
        val dir = "/root/.egress"
        // Probe with a free model whenever one exists: the check is about the free allowance on this
        // exit, and running it on a paid model would spend the user's credits or miss the limit answer.
        val current = "${Graph.prefs.providerId}/${Graph.prefs.modelId}"
        val free = if (app.ocmobile.data.Team.cost(current) == "free") null
            else runCatching { app.ocmobile.data.Limits.nextFree(current) }.getOrNull()
        val provider = free?.first ?: Graph.prefs.providerId.ifBlank { "opencode" }
        val model = free?.second ?: Graph.prefs.modelId.ifBlank { "deepseek-v4.1-flash-free" }
        return withContext(Dispatchers.IO) {
            runCatching { Graph.paths.host(dir).mkdirs() }
            val api = OpenCodeApi(Graph.prefs)
            val sid = try { api.createSession(dir, title = "IP check").id } catch (e: Exception) { addLog("probe: no session (${e.message})"); return@withContext null }
            probeIds.add(sid)
            HiddenSessions.add(sid)
            try {
                val parts = buildJsonArray {
                    add(buildJsonObject {
                        put("type", "text")
                        put("text", "Reply with one word: ok")
                    })
                }
                api.promptAsync(sid, dir, parts, providerID = provider, modelID = model, agent = null, variant = null)
                val deadline = System.currentTimeMillis() + 40_000
                while (System.currentTimeMillis() < deadline) {
                    delay(1200)
                    val msgs = runCatching { api.messages(sid, dir, limit = 6) }.getOrNull()
                    val a = msgs?.lastOrNull { !it.info.isUser } ?: continue
                    val err = a.info.error
                    if (err != null) {
                        val name = err.str("name") ?: ""
                        val msg = a.info.errorMessage ?: err.toString()
                        if (Limits.isLimit(name, msg)) { addLog("probe: exit is rate limited"); return@withContext false }
                        addLog("probe: model error $name")
                        return@withContext null
                    }
                    if (a.info.time.completed != null) {
                        val text = a.parts.filter { it.type == "text" }.joinToString(" ") { it.text }.trim()
                        if (text.length < 500 && Limits.isLimit(null, text)) return@withContext false
                        addLog("probe: clean exit (${text.take(24)})")
                        return@withContext true
                    }
                }
                runCatching { api.abort(sid, dir) }
                addLog("probe: timed out — exit marked unknown")
                null
            } catch (e: Exception) {
                addLog("probe failed: ${e.message}")
                null
            } finally {
                probeIds.remove(sid)
                runCatching { withTimeoutOrNull(4000) { api.deleteSession(sid, dir) } }
            }
        }
    }

    /** Remembers the exit that just failed the probe, so the engine never picks it again. */
    private fun burnExit(ip: String) {
        if (ip.isBlank()) return
        val key = ipKey(ip).ifBlank { ip }
        val safe = key.filter { it.isLetterOrDigit() || it == ':' || it == '.' }
        if (safe.isEmpty()) return
        val (rc, _) = guestRun("bash $WRAPPER burn $safe", 20_000)
        if (rc != 0) addLog("could not burn $key (rc=$rc)")
    }

    /** The engine's /64 key for IPv6 (first four hextets, zeros trimmed); /24 for IPv4. */
    private fun ipKey(ip: String): String {
        val s = ip.trim().lowercase()
        if (s.isEmpty()) return ""
        if (!s.contains(':')) {
            val p = s.substringBefore('%').split('.')
            return if (p.size >= 3) p.take(3).joinToString(".") else s
        }
        val addr = s.substringBefore('%')
        val head = addr.substringBefore("::")
        val hextets = head.split(':').filter { it.isNotEmpty() }
        return hextets.take(4).joinToString(":") { it.trimStart('0').ifEmpty { "0" } }
    }

    private fun stopAllLocked() {
        LaneServers.stopAll()
        stopLanesLocked()
        helperStopLocked()
        stopBackendsLocked()
        stopFront()
        clearCache()
        _state.update {
            it.copy(
                preset = "off", phase = "idle", ip = "", warp = "", loc = "", backend = "", message = "", busy = false,
                helperReady = false, helperIp = "", helperLoc = "", helperBackend = "", lanes = emptyList(),
            )
        }
    }

    // ---------- local TCP front ----------

    private fun startFront(): Boolean {
        synchronized(frontLock) {
            val ss = serverSocket
            if (ss != null && ss.isBound && !ss.isClosed) return true
            return try {
                val s = ServerSocket()
                s.reuseAddress = true
                s.bind(InetSocketAddress("127.0.0.1", FRONT_PORT), 64)
                val h = bindHelperFront()
                val exec = Executors.newCachedThreadPool { r -> Thread(r, "egress-front").apply { isDaemon = true } }
                serverSocket = s
                helperSocket = h
                pool = exec
                Thread({ acceptLoop(s, exec, 0) }, "egress-accept").apply { isDaemon = true; start() }
                if (h != null) Thread({ acceptLoop(h, exec, 1) }, "egress-accept-helpers").apply { isDaemon = true; start() }
                addLog("front listening on 127.0.0.1:$FRONT_PORT" + if (h != null) " and 127.0.0.1:$HELPER_FRONT_PORT (helpers)" else "")
                true
            } catch (e: Exception) {
                addLog("front bind failed: ${e.message}")
                false
            }
        }
    }

    /** The helpers lane has its own front; if the port is taken the main front still works. */
    private fun bindHelperFront(): ServerSocket? = try {
        ServerSocket().apply {
            reuseAddress = true
            bind(InetSocketAddress("127.0.0.1", HELPER_FRONT_PORT), 64)
        }
    } catch (e: Exception) {
        addLog("helpers front bind failed on $HELPER_FRONT_PORT: ${e.message}")
        null
    }

    private fun stopFront() {
        synchronized(frontLock) {
            runCatching { serverSocket?.close() }
            serverSocket = null
            runCatching { helperSocket?.close() }
            helperSocket = null
            pool?.shutdownNow()
            pool = null
        }
        candidates = emptyList()
        helperCandidates = emptyList()
    }

    /** lane 0 = chat/session front, lane 1 = helpers front. */
    private fun acceptLoop(ss: ServerSocket, exec: ExecutorService, lane: Int) {
        while (!ss.isClosed) {
            val client = try { ss.accept() } catch (_: Exception) { break }
            try { exec.execute { handleClient(client, lane) } } catch (_: Exception) { runCatching { client.close() } }
        }
    }

    private fun connectRoute(lane: Int): Socket? {
        // During a swap the engine briefly restarts its own front socket. Keep trying for a moment instead of
        // dropping the request on the first refused connect, so the agent sees a short wait, not a fetch error.
        val budget = if (_state.value.busy) 6000L else 2500L
        val deadline = System.currentTimeMillis() + budget
        while (true) {
            val list = if (lane == 1) helperCandidates else candidates
            for ((h, p) in list) {
                val s = Socket()
                try {
                    s.tcpNoDelay = true
                    s.connect(InetSocketAddress(h, p), 1500)
                    return s
                } catch (_: Exception) {
                    runCatching { s.close() }
                }
            }
            if (System.currentTimeMillis() >= deadline) return null
            try { Thread.sleep(250) } catch (_: InterruptedException) { return null }
        }
    }

    /** A clean HTTP answer when no exit is available, instead of a silently closed socket. */
    private fun writeBadGateway(client: Socket) {
        runCatching {
            val body = "the exit route is changing, try again in a moment\n"
            val head = "HTTP/1.1 502 Bad Gateway\r\nContent-Type: text/plain\r\nContent-Length: ${body.toByteArray().size}\r\nConnection: close\r\n\r\n"
            client.getOutputStream().write((head + body).toByteArray())
            client.getOutputStream().flush()
        }
    }

    private fun tunnel(client: Socket, up: Socket, lane: Int, routed: Boolean) {
        client.tcpNoDelay = true
        up.tcpNoDelay = true
        val set = if (routed) tunnels.getOrNull(lane) else null
        set?.add(up)
        val done = CountDownLatch(2)
        fun doneOne() {
            done.countDown()
            if (done.count == 0L) set?.remove(up)
        }
        Thread({ pipe(client, up, done, ::doneOne) }, "egress-c2u").apply { isDaemon = true; start() }
        Thread({ pipe(up, client, done, ::doneOne) }, "egress-u2c").apply { isDaemon = true; start() }
    }

    private fun handleClient(client: Socket, lane: Int) {
        var upstream: Socket? = null
        try {
            client.soTimeout = 5000
            val input = client.getInputStream()
            val first = input.read()
            if (first < 0) { runCatching { client.close() }; return }
            // Anything that does not start with an HTTP method is not a proxy request: relay it untouched.
            if (first !in 'A'.code..'Z'.code) {
                val up = connectRoute(lane) ?: run { runCatching { client.close() }; return }
                upstream = up
                up.getOutputStream().write(first)
                up.getOutputStream().flush()
                tunnel(client, up, lane, routed = true)
                return
            }
            val head = readRequestHead(input, first) ?: run { runCatching { client.close() }; return }
            client.soTimeout = 0
            val text = String(head, Charsets.ISO_8859_1)
            val lines = text.split("\r\n")
            val parts = lines[0].split(' ')
            val method = parts.getOrNull(0).orEmpty()
            val target = parts.getOrNull(1).orEmpty()
            val version = parts.getOrNull(2).orEmpty().ifBlank { "HTTP/1.1" }
            val local = localTarget(method, target, lines)
            if (local != null) {
                // Bun ignores NO_PROXY, so even 127.0.0.1 (MCP, tool bridge) and LAN/Tailscale peers get sent
                // to the proxy. Keep those on the device and only route public Internet traffic through WARP.
                val (host, port) = local
                val direct = Socket()
                try {
                    direct.tcpNoDelay = true
                    direct.connect(InetSocketAddress(host, port), 1500)
                } catch (_: Exception) {
                    runCatching { direct.close() }
                    runCatching {
                        client.getOutputStream().write(
                            "HTTP/1.1 502 Bad Gateway\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray()
                        )
                    }
                    runCatching { client.close() }
                    return
                }
                upstream = direct
                if (method.equals("CONNECT", ignoreCase = true)) {
                    client.getOutputStream().write("HTTP/1.1 200 Connection Established\r\n\r\n".toByteArray())
                    client.getOutputStream().flush()
                } else {
                    val outHead = if (target.startsWith("/")) text else rewriteLocalRequest(text, target, method, version)
                    direct.getOutputStream().write(outHead.toByteArray(Charsets.ISO_8859_1))
                    direct.getOutputStream().flush()
                }
                tunnel(client, direct, lane, routed = false)
                return
            }
            val up = connectRoute(lane)
            if (up == null) {
                writeBadGateway(client)
                runCatching { client.close() }
                return
            }
            upstream = up
            up.getOutputStream().write(head)
            up.getOutputStream().flush()
            tunnel(client, up, lane, routed = true)
        } catch (_: Exception) {
            runCatching { client.close() }
            runCatching { upstream?.close() }
        }
    }

    private fun readRequestHead(input: InputStream, first: Int): ByteArray? {
        val out = ByteArrayOutputStream(1024)
        out.write(first)
        var tail = first and 0xff
        while (out.size() < 16 * 1024) {
            val b = input.read()
            if (b < 0) return if (out.size() > 2) out.toByteArray() else null
            out.write(b)
            tail = (tail shl 8) or (b and 0xff)
            if (tail == 0x0d0a0d0a) return out.toByteArray()
        }
        return out.toByteArray()
    }

    /** Returns host/port when the proxy request targets the device itself or the local network. */
    private fun localTarget(method: String, target: String, lines: List<String>): Pair<String, Int>? {
        if (method.equals("CONNECT", ignoreCase = true)) {
            val hp = parseAuthority(target, 443) ?: return null
            return if (isLocalTarget(hp.first)) hp else null
        }
        if (target.startsWith("http://") || target.startsWith("https://")) {
            val afterScheme = target.substringAfter("://")
            val authority = afterScheme.substringBefore('/').substringBefore('?').substringBefore('#')
            val hp = parseAuthority(authority, if (target.startsWith("https://")) 443 else 80) ?: return null
            return if (isLocalTarget(hp.first)) hp else null
        }
        if (target.startsWith("/")) {
            val hostLine = lines.drop(1).firstOrNull { it.startsWith("Host:", ignoreCase = true) } ?: return null
            val hp = parseAuthority(hostLine.substringAfter(':').trim(), 80) ?: return null
            return if (isLocalTarget(hp.first)) hp else null
        }
        return null
    }

    private fun parseAuthority(auth: String, defaultPort: Int): Pair<String, Int>? {
        val a = auth.trim()
        if (a.isEmpty()) return null
        if (a.startsWith("[")) {
            val end = a.indexOf(']')
            if (end <= 1) return null
            val host = a.substring(1, end)
            val port = if (end + 1 < a.length && a[end + 1] == ':') a.substring(end + 2).toIntOrNull() ?: return null else defaultPort
            return if (port in 1..65535) host to port else null
        }
        val i = a.lastIndexOf(':')
        if (i > 0 && a.indexOf(':') == i) {
            val port = a.substring(i + 1).toIntOrNull() ?: return null
            return if (port in 1..65535) a.substring(0, i) to port else null
        }
        return a to defaultPort
    }

    private fun isLocalTarget(raw: String): Boolean {
        val h = raw.trim().trimStart('[').trimEnd(']').substringBefore('%').lowercase()
        if (h.isEmpty()) return false
        if (h == "localhost" || h.endsWith(".localhost") || h.endsWith(".local")) return true
        val v4 = h.split('.')
        if (v4.size == 4) {
            val o = v4.map { it.toIntOrNull() ?: return false }
            if (o.any { it !in 0..255 }) return false
            if (o[0] == 127) return true
            if (o[0] == 10) return true
            if (o[0] == 192 && o[1] == 168) return true
            if (o[0] == 172 && o[1] in 16..31) return true
            if (o[0] == 169 && o[1] == 254) return true
            if (o[0] == 100 && o[1] in 64..127) return true // Tailscale 100.64.0.0/10 and CGNAT
            return false
        }
        if (h.contains(':')) {
            if (h == "::1" || h == "::") return true
            if (h.startsWith("fe8") || h.startsWith("fe9") || h.startsWith("fea") || h.startsWith("feb")) return true
            if (h.startsWith("fc") || h.startsWith("fd")) return true // ULA, includes Tailscale fd7a:
            return false
        }
        return false
    }

    /** Rewrites an absolute-form proxy request to origin-form, dropping proxy-only headers. */
    private fun rewriteLocalRequest(headText: String, target: String, method: String, version: String): String {
        val afterScheme = target.substringAfter("://")
        val slash = afterScheme.indexOf('/')
        val q = afterScheme.indexOf('?')
        val path = when {
            slash >= 0 && (q < 0 || slash < q) -> afterScheme.substring(slash)
            q >= 0 -> "/" + afterScheme.substring(q)
            else -> "/"
        }
        val sb = StringBuilder()
        sb.append(method).append(' ').append(path).append(' ').append(version).append("\r\n")
        for (i in 1 until headText.split("\r\n").size) {
            val line = headText.split("\r\n")[i]
            if (line.isEmpty()) continue
            if (line.startsWith("Proxy-Connection:", ignoreCase = true)) continue
            sb.append(line).append("\r\n")
        }
        sb.append("\r\n")
        return sb.toString()
    }

    private fun pipe(from: Socket, to: Socket, done: CountDownLatch, onDone: () -> Unit = {}) {
        try {
            val input = from.getInputStream()
            val out = to.getOutputStream()
            val buf = ByteArray(16 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                if (n == 0) continue
                out.write(buf, 0, n)
                out.flush()
            }
            runCatching { to.shutdownOutput() }
        } catch (_: Exception) {
            runCatching { to.close() }
        } finally {
            onDone()
            if (done.count == 0L) {
                runCatching { from.close() }
                runCatching { to.close() }
            }
        }
    }

    // ---------- guest holder + engine files ----------

    private fun logGuestOutput(preset: String, out: String, hideProxyUrl: Boolean) {
        val lines = out.lines().map { it.trim() }.filter { it.isNotEmpty() }
        for (line in lines.takeLast(12)) {
            if (hideProxyUrl && line.startsWith("PROXY_URL=")) continue
            addLog("$preset: ${line.take(200)}")
        }
    }

    private fun addLog(line: String) {
        val clean = line.trim().take(240)
        if (clean.isEmpty()) return
        Log.d("ocm-egress", clean)
        synchronized(logLock) { _state.update { it.copy(log = (it.log + clean).takeLast(80)) } }
    }

    private fun holderAlive(): Boolean = synchronized(holderLock) { holder?.isAlive == true }

    private fun ensureHolder(): Boolean = synchronized(holderLock) {
        if (holder?.isAlive == true) return@synchronized true
        // Drop commands left by a previous holder before this one starts (never inside the runner
        // script: a command queued right after spawn raced that cleanup and was lost on first boot).
        runCatching { Graph.paths.host(CMD_DIR).listFiles()?.forEach { it.delete() } }
        val log = File(Graph.paths.tmp, "egress-runner.log")
        log.parentFile?.mkdirs()
        val p = runCatching {
            Graph.runtime.startGuest(
                listOf("/bin/bash", RUNNER), "/root", emptyMap(), log, hostEnv = EGRESS_HOST_ENV,
            )
        }.onFailure { addLog("runner failed to start: ${it.message}") }.getOrNull()
        if (p == null) { addLog("egress holder did not start"); return@synchronized false }
        holder = p
        addLog("egress holder started")
        true
    }

    private fun stopHolder() {
        val p = synchronized(holderLock) { holder.also { holder = null } }
        if (p != null) {
            runCatching { p.destroy() }
            runCatching { p.waitFor(2, TimeUnit.SECONDS) }
            if (p.isAlive) runCatching { p.destroyForcibly() }
        }
        val dir = Graph.paths.host(CMD_DIR)
        runCatching { dir.listFiles()?.forEach { it.delete() } }
    }

    /** Runs a shell script inside the holder session and waits for its rc + captured output. */
    private fun guestRun(script: String, timeoutMs: Long): Pair<Int, String> {
        if (!ensureHolder()) return -1 to "holder did not start"
        val dir = Graph.paths.host(CMD_DIR)
        if (!dir.isDirectory && !dir.mkdirs()) return -1 to "could not create command dir"
        val id = "c" + System.nanoTime() + "-" + (0..999).random()
        val cmd = File(dir, "$id.cmd")
        val tmp = File(dir, "$id.cmd.tmp")
        runCatching { tmp.writeText(script + "\n") }.getOrElse { return -1 to "could not write command" }
        if (!tmp.renameTo(cmd)) { runCatching { tmp.delete() }; return -1 to "could not queue command" }
        val rcFile = File(dir, "$id.rc")
        val outFile = File(dir, "$id.out")
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (rcFile.isFile) {
                val rc = runCatching { rcFile.readText().trim().toInt() }.getOrDefault(-1)
                val out = runCatching { outFile.readText() }.getOrDefault("")
                cleanupGuestFiles(dir, id)
                return rc to out
            }
            if (!holderAlive()) return -1 to "holder exited"
            try { Thread.sleep(120) } catch (_: InterruptedException) { return -1 to "interrupted" }
        }
        cleanupGuestFiles(dir, id)
        return -2 to ""
    }

    /** Removes every file a queued guest command can leave behind (cmd, output, rc and their .tmp forms). */
    private fun cleanupGuestFiles(dir: File, id: String) {
        for (suffix in listOf(".cmd", ".cmd.tmp", ".out", ".out.tmp", ".rc", ".rc.tmp")) {
            runCatching { File(dir, id + suffix).delete() }
        }
    }

    /** Content fingerprint for "does the guest already have this file?" (size first, then CRC32). */
    private fun checksum(f: File): Long = runCatching {
        val c = java.util.zip.CRC32()
        f.inputStream().use { inp ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = inp.read(buf)
                if (n < 0) break
                c.update(buf, 0, n)
            }
        }
        c.value
    }.getOrDefault(-1L)

    private fun sameFile(a: File, b: File): Boolean =
        a.isFile && b.isFile && a.length() == b.length() && checksum(a) == checksum(b)

    /**
     * Installs [asset] at [guestPath] only when the guest copy differs, writing a temp file and renaming it
     * over the old one. Rewriting every script on every swap raced with the holder executing them and could
     * hit "Text file busy" on a running binary; an unchanged file is left alone.
     */
    private fun copyAsset(asset: String, guestPath: String, exec: Boolean): Boolean = runCatching {
        val f = Graph.paths.host(guestPath)
        val dir = f.parentFile ?: return@runCatching false
        dir.mkdirs()
        val tmp = File(dir, f.name + ".new")
        tmp.delete()
        Graph.app.assets.open(asset).use { inp -> tmp.outputStream().use { out -> inp.copyTo(out) } }
        tmp.setExecutable(exec, false)
        if (sameFile(f, tmp)) {
            tmp.delete()
            f.setExecutable(exec, false)
            return@runCatching true
        }
        if (!tmp.renameTo(f)) {
            f.delete()
            if (!tmp.renameTo(f)) { tmp.delete(); return@runCatching false }
        }
        f.setExecutable(exec, false)
        true
    }.getOrElse { addLog("asset $asset: ${it.message}"); false }

    private fun copyNative(nativeName: String, guestPath: String): Boolean {
        val src = File(Graph.paths.nativeDir, nativeName)
        if (!src.isFile) { addLog("missing $nativeName in the apk"); return false }
        return runCatching {
            val dst = Graph.paths.host(guestPath)
            val dir = dst.parentFile ?: return@runCatching false
            dir.mkdirs()
            if (sameFile(src, dst)) {
                dst.setExecutable(true, false)
                return@runCatching true
            }
            val tmp = File(dir, dst.name + ".new")
            tmp.delete()
            src.copyTo(tmp, overwrite = true)
            tmp.setExecutable(true, false)
            if (!tmp.renameTo(dst)) {
                dst.delete()
                if (!tmp.renameTo(dst)) { tmp.delete(); return@runCatching false }
            }
            dst.setExecutable(true, false)
            true
        }.getOrElse { addLog("native $nativeName: ${it.message}"); false }
    }

    private fun writeGuestText(guestPath: String, text: String, exec: Boolean = false): Boolean {
        return runCatching {
            val f = Graph.paths.host(guestPath)
            f.parentFile?.mkdirs()
            if (f.isFile && runCatching { f.readText() == text }.getOrDefault(false)) {
                f.setExecutable(exec, false)
                return@runCatching true
            }
            val tmp = File(f.parentFile, f.name + ".tmp")
            tmp.writeText(text)
            tmp.setExecutable(exec, false)
            if (!tmp.renameTo(f)) {
                f.delete()
                if (!tmp.renameTo(f)) {
                    tmp.delete()
                    return@runCatching false
                }
            }
            f.setExecutable(exec, false)
            true
        }.getOrElse { addLog("write $guestPath: ${it.message}"); false }
    }

    private fun prepareGuest(): Boolean {
        if (!Graph.paths.rootfsReady) return false
        val execFiles = setOf("bin/mtk-ip", "warp-cli", "lib/proxy_test.sh", "cl0udly-egress.sh")
        var ok = true
        for (rel in ASSET_FILES) {
            if (!copyAsset("mtk-ipboost/$rel", "$MTK_HOME/$rel", rel in execFiles)) ok = false
        }
        if (!copyAsset("mtk-ipboost/cl0udly-runner.sh", RUNNER, true)) ok = false
        if (!copyAsset("mtk-ipboost/bin/mtk-ip", "$BIN_DIR/mtk-ip", true)) ok = false
        if (!copyNative("libwgcf.so", "$BIN_DIR/wgcf")) ok = false
        if (!copyNative("libwireproxy.so", "$BIN_DIR/wireproxy")) ok = false
        if (!copyNative("liboc_switchboard.so", "$OC_STATE/bin/oc-switchboard")) ok = false
        // Dedicated loopback ports: Mobile TK (and any other copy of this engine) already uses 40000,
        // 40011 and 40012 on the same device, so sharing them makes the front read another app's route.
        writeGuestText("$OC_STATE/config.env", "PROXY_PORT=$ENGINE_PORT\nOC_EGRESS_DEFAULT=WARP\n")
        writeGuestText("$WG_DIR/slot_a.port", "$ENGINE_SLOT_A\n")
        writeGuestText("$WG_DIR/slot_b.port", "$ENGINE_SLOT_B\n")
        // carry over a WARP identity registered by the previous version
        val newProfile = Graph.paths.host("$WG_DIR/wgcf-profile.conf")
        val oldProfile = Graph.paths.host("/root/.config/cl0udly/egress/warp/wgcf-profile.conf")
        if ((!newProfile.isFile || newProfile.length() < 20) && oldProfile.isFile && oldProfile.length() >= 20) {
            runCatching { newProfile.parentFile?.mkdirs(); oldProfile.copyTo(newProfile, overwrite = true) }
        }
        return ok
    }

    private suspend fun ensureDeps(preset: String): Boolean {
        val needTor = preset == "tor"
        val script = buildString {
            appendLine("export DEBIAN_FRONTEND=noninteractive")
            appendLine("export PATH=/root/.local/bin:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin")
            appendLine("need=0")
            appendLine("command -v curl >/dev/null 2>&1 || need=1")
            appendLine("command -v bash >/dev/null 2>&1 || need=1")
            if (needTor) {
                appendLine("command -v tor >/dev/null 2>&1 || need=1")
                appendLine("command -v privoxy >/dev/null 2>&1 || need=1")
            }
            appendLine("if [ \"\$need\" = 1 ]; then")
            appendLine("  apt-get update >/dev/null 2>&1 || true")
            appendLine("  apt-get install -y --no-install-recommends curl ca-certificates" + (if (needTor) " tor privoxy" else "") + " 2>&1 | tail -n 15")
            appendLine("fi")
            appendLine("command -v curl >/dev/null 2>&1 || exit 1")
            if (needTor) {
                appendLine("command -v tor >/dev/null 2>&1 || exit 1")
                appendLine("command -v privoxy >/dev/null 2>&1 || exit 1")
            }
            appendLine("exit 0")
        }
        val (rc, out) = guestRun(script, if (needTor) 600_000 else 300_000)
        if (out.isNotBlank()) logGuestOutput("dep", out, hideProxyUrl = true)
        if (rc != 0) addLog("guest dependencies missing (rc=$rc)")
        return rc == 0
    }

    private fun stopBackendsLocked() {
        candidates = emptyList()
        stopHolder()
    }

    private fun setRoute(t: Trace, backend: String) {
        val before = _state.value.ip
        _state.update {
            it.copy(
                ip = t.ip,
                warp = if (t.warp == "on" || t.warp == "plus") t.warp else "",
                loc = t.loc, backend = backend, message = "",
            )
        }
        // OpenCode (Bun) keeps HTTP connections alive; a connection left open would keep using the old
        // exit IP and hit its limit again. Close the main route's upstream sockets so the next request
        // (and the next pooled connection) goes out through the exit that was just verified.
        if (t.ip.isNotBlank() && t.ip != before) cutTunnels(0)
    }

    /** Closes the proxy front's open upstream sockets for [lane], dropping connections pinned to the old exit. */
    private fun cutTunnels(lane: Int) {
        val set = tunnels.getOrNull(lane) ?: return
        for (s in set) {
            set.remove(s)
            runCatching { s.close() }
        }
    }

    private fun traceVia(proxyHost: String, proxyPort: Int, timeoutMs: Int = 6000): Trace? {
        var conn: HttpURLConnection? = null
        try {
            val url = URL("https://www.cloudflare.com/cdn-cgi/trace")
            val proxy = Proxy(Proxy.Type.HTTP, InetSocketAddress(proxyHost, proxyPort))
            val c = url.openConnection(proxy) as HttpURLConnection
            conn = c
            c.connectTimeout = timeoutMs
            c.readTimeout = timeoutMs
            c.instanceFollowRedirects = false
            c.setRequestProperty("User-Agent", "Mozilla/5.0")
            c.setRequestProperty("Accept", "*/*")
            if (c.responseCode !in 200..299) return null
            val text = c.inputStream.bufferedReader().use { it.readText() }
            val map = HashMap<String, String>()
            for (line in text.lineSequence()) {
                val i = line.indexOf('=')
                if (i > 0) map[line.substring(0, i)] = line.substring(i + 1)
            }
            val ip = map["ip"]?.takeIf { it.isNotBlank() } ?: return null
            return Trace(ip, map["warp"] ?: "", map["loc"] ?: "")
        } catch (_: Exception) {
            return null
        } finally {
            runCatching { conn?.disconnect() }
        }
    }

    /** True when opencode.ai completes TLS through the proxy: trace alone can succeed on a dead exit. */
    private fun gatewayOk(proxyHost: String, proxyPort: Int, timeoutMs: Int = 12_000): Boolean {
        var conn: HttpURLConnection? = null
        return try {
            val url = URL("https://opencode.ai/")
            val c = url.openConnection(Proxy(Proxy.Type.HTTP, InetSocketAddress(proxyHost, proxyPort))) as HttpURLConnection
            conn = c
            c.connectTimeout = timeoutMs
            c.readTimeout = timeoutMs
            c.instanceFollowRedirects = false
            c.setRequestProperty("User-Agent", "Mozilla/5.0")
            val code = c.responseCode
            code in 200..299 || code in 300..399 || code == 401 || code == 403 || code == 404
        } catch (_: Exception) {
            false
        } finally {
            runCatching { conn?.disconnect() }
        }
    }

    private fun parseProxyUrl(url: String): Pair<String, Int>? {
        val a = url.trim()
        if (a.isEmpty()) return null
        val afterScheme = if (a.contains("://")) a.substringAfter("://") else a
        val authority = afterScheme.substringBefore('/')
        return parseAuthority(authority, 80)
    }

    private fun backendLabel(preset: String, hp: Pair<String, Int>): String = when (preset) {
        "warp" -> "warp (mtk-ipboost)"
        "tor" -> "tor (${hp.first}:${hp.second})"
        "proxy" -> "proxy ${hp.first}:${hp.second}"
        else -> preset
    }
}
