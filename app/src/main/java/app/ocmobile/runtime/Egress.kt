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

/**
 * Exit-IP rotation for the free OpenCode models, ported from opencode-infinite.
 *
 * The OpenCode server's traffic goes through a local TCP front (127.0.0.1:41000) that relays to the active
 * route: a Cloudflare WARP WireGuard tunnel run in user space by wireproxy (no root), a free HTTP proxy from
 * a public list, or Tor's HTTP tunnel. Because the server only sees the fixed front port, the route behind it
 * can be swapped without restarting the server: when a free model answers with a limit, a fresh exit IP is
 * brought up and the last message is sent again on the same model.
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
    )

    /** How many fresh exit IPs to try before giving up (same idea as ROTATE_TRIES_MAX in opencode-infinite). */
    const val MAX_TRIES = 4
    const val FRONT_PORT = 41000
    private const val SLOT_A_PORT = 41011
    private const val SLOT_B_PORT = 41012
    private const val TOR_PORT = 41018
    private const val EGRESS_ROOT = "/root/.config/cl0udly/egress"
    private const val WARP_DIR = "$EGRESS_ROOT/warp"
    private const val TOR_DIR = "$EGRESS_ROOT/tor"
    private const val PROXY_LIST_URL =
        "https://api.proxyscrape.com/v4/free-proxy-list/get?request=display_proxies&protocol=http&proxy_format=protocolipport&format=text"
    private val ENDPOINTS = listOf(
        "188.114.97.1:2408", "188.114.96.1:2408", "188.114.99.1:2408", "188.114.98.1:2408",
        "162.159.195.1:2408", "162.159.192.1:2408", "engage.cloudflareclient.com:2408",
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

    /** Its own scope: delayed cleanup of an old WARP slot outlives a screen. */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutex = Mutex()
    private val frontLock = Any()
    private var serverSocket: ServerSocket? = null
    private var pool: ExecutorService? = null
    @Volatile private var candidates: List<Pair<String, Int>> = emptyList()
    private val slots = HashMap<String, Process>()
    private var activeSlot: String? = null
    private var torProcess: Process? = null
    private var torIp = ""
    private val logLock = Any()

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
        val p = "http://127.0.0.1:$FRONT_PORT"
        return mapOf(
            "HTTP_PROXY" to p, "HTTPS_PROXY" to p, "ALL_PROXY" to p,
            "http_proxy" to p, "https_proxy" to p, "all_proxy" to p,
            "NO_PROXY" to "localhost,127.0.0.1,::1", "no_proxy" to "localhost,127.0.0.1,::1",
        )
    }

    /** Brings the selected route up if it is not up yet; true when the front has a working exit. */
    suspend fun ensureReady(): Boolean = mutex.withLock { ensureLocked(rotate = false) }

    /** Swaps the route for a brand-new exit IP (same preset). True when the front now uses a different exit. */
    suspend fun rotate(chat: String = ""): Boolean = mutex.withLock { ensureLocked(rotate = true, chat = chat) }

    /** Saves the preset, brings it up and restarts the server so it picks up the proxy environment. */
    suspend fun selectPreset(preset: String) {
        val rt = Graph.runtime.state.value
        val wasRunning = rt is RuntimeState.Running || rt is RuntimeState.Starting
        if (wasRunning) { Graph.runtime.stopServer(); delay(2000) }
        Graph.prefs.egressPreset = preset
        if (preset == "off") {
            mutex.withLock { stopAllLocked() }
            _state.update { State(preset = "off") }
        } else {
            runCatching { ensureReady() }
        }
        if (wasRunning) Graph.runtime.startServer()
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
        val before = _state.value
        // nothing to do when the route is already up and was verified on this preset
        if (!rotate && before.preset == preset && before.phase == "ready" && before.clean != null) return true
        if (before.preset != preset) {
            stopRoutesLocked()
            _state.update { it.copy(preset = preset) }
        }
        val startedAt = System.currentTimeMillis()
        var ok = false
        var clean: Boolean? = null
        var failMsg = ""
        for (attempt in 1..MAX_TRIES) {
            _state.update {
                it.copy(
                    preset = preset, busy = true,
                    phase = if (rotate || attempt > 1) "rotating" else "starting",
                    attempt = attempt, maxAttempts = MAX_TRIES, clean = null,
                    reason = when { chat.isNotBlank() -> "limit"; rotate -> "manual"; else -> "" },
                    chat = if (rotate) chat else "", message = "", endedAt = 0,
                )
            }
            if (rotate || attempt > 1) addLog("trying IP $attempt/$MAX_TRIES")
            val up = try {
                when (preset) {
                    "warp" -> ensureWarpLocked(rotate || attempt > 1)
                    "proxy" -> ensureProxyLocked(rotate || attempt > 1)
                    "tor" -> ensureTorLocked(rotate || attempt > 1)
                    else -> false
                }
            } catch (e: Exception) {
                addLog("$preset failed: ${e.message}")
                false
            }
            if (!up) {
                failMsg = when (preset) {
                    "warp" -> "Cloudflare WARP did not come up"
                    "proxy" -> "No working free proxy found"
                    "tor" -> "Tor did not come up"
                    else -> "Unknown route"
                }
                break
            }
            ok = true
            _state.update { it.copy(phase = "verifying", busy = true) }
            val res = probeLocked()
            clean = res
            if (res == false) {
                addLog("IP ${_state.value.ip} is rate limited — trying another")
                burnExitLocked(preset)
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
                    // keep the report on screen for a moment, then let it fade
                    log = it.log,
                )
            }
            if (clean != true) addLog("route ready: ${_state.value.ip} ${_state.value.loc}".trim())
            else addLog("clean IP ${_state.value.ip} ${_state.value.loc} ${_state.value.backend}".trim())
            return true
        }
        _state.update {
            it.copy(
                phase = "error", busy = false, preset = preset, clean = clean, endedAt = now,
                message = failMsg.ifBlank { "No working exit IP" },
            )
        }
        scope.launch { runCatching { addLog("no clean IP after ${((System.currentTimeMillis() - startedAt) / 1000)}s") } }
        return false
    }

    /**
     * A tiny free-model request through the local server (and so through the front proxy): a real answer means
     * the exit IP is clean, a limit answer means it is burned, anything else leaves it unknown (null).
     */
    private suspend fun probeLocked(): Boolean? {
        if (Graph.devices.isRemote) return null
        if (Graph.runtime.state.value !is RuntimeState.Running) return null
        val dir = "/root/.egress"
        val provider = Graph.prefs.providerId.ifBlank { "opencode" }
        val model = Graph.prefs.modelId.ifBlank { "deepseek-v4.1-flash-free" }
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

    /** Remembers the exit that just failed the probe, so the route helpers never pick it again. */
    private suspend fun burnExitLocked(preset: String) {
        val ip = _state.value.ip
        if (ip.isBlank()) return
        when (preset) {
            "warp" -> runCatching { burnKey(Graph.paths.host(WARP_DIR), ip64(ip)) }
            "proxy" -> runCatching {
                File(Graph.paths.host(EGRESS_ROOT), "proxy.ip").writeText("")
                File(Graph.paths.host(EGRESS_ROOT), "proxy.backend").writeText("")
            }
        }
    }

    private fun stopAllLocked() {
        stopRoutesLocked()
        stopFront()
        _state.update { it.copy(preset = "off", phase = "idle", ip = "", warp = "", loc = "", backend = "", message = "", busy = false) }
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
                val exec = Executors.newCachedThreadPool { r -> Thread(r, "egress-front").apply { isDaemon = true } }
                serverSocket = s
                pool = exec
                Thread({ acceptLoop(s, exec) }, "egress-accept").apply { isDaemon = true; start() }
                addLog("front listening on 127.0.0.1:$FRONT_PORT")
                true
            } catch (e: Exception) {
                addLog("front bind failed: ${e.message}")
                false
            }
        }
    }

    private fun stopFront() {
        synchronized(frontLock) {
            runCatching { serverSocket?.close() }
            serverSocket = null
            pool?.shutdownNow()
            pool = null
        }
        candidates = emptyList()
    }

    private fun acceptLoop(ss: ServerSocket, exec: ExecutorService) {
        while (!ss.isClosed) {
            val client = try { ss.accept() } catch (_: Exception) { break }
            try { exec.execute { handleClient(client) } } catch (_: Exception) { runCatching { client.close() } }
        }
    }

    private fun connectRoute(): Socket? {
        for ((h, p) in candidates) {
            val s = Socket()
            try {
                s.tcpNoDelay = true
                s.connect(InetSocketAddress(h, p), 1500)
                return s
            } catch (_: Exception) {
                runCatching { s.close() }
            }
        }
        return null
    }

    private fun tunnel(client: Socket, up: Socket) {
        client.tcpNoDelay = true
        up.tcpNoDelay = true
        val done = CountDownLatch(2)
        Thread({ pipe(client, up, done) }, "egress-c2u").apply { isDaemon = true; start() }
        Thread({ pipe(up, client, done) }, "egress-u2c").apply { isDaemon = true; start() }
    }

    private fun handleClient(client: Socket) {
        var upstream: Socket? = null
        try {
            client.soTimeout = 5000
            val input = client.getInputStream()
            val first = input.read()
            if (first < 0) { runCatching { client.close() }; return }
            // Anything that does not start with an HTTP method is not a proxy request: relay it untouched.
            if (first !in 'A'.code..'Z'.code) {
                val up = connectRoute() ?: run { runCatching { client.close() }; return }
                upstream = up
                up.getOutputStream().write(first)
                up.getOutputStream().flush()
                tunnel(client, up)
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
                tunnel(client, direct)
                return
            }
            val up = connectRoute() ?: run { runCatching { client.close() }; return }
            upstream = up
            up.getOutputStream().write(head)
            up.getOutputStream().flush()
            tunnel(client, up)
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

    private fun pipe(from: Socket, to: Socket, done: CountDownLatch) {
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
            done.countDown()
            if (done.count == 0L) {
                runCatching { from.close() }
                runCatching { to.close() }
            }
        }
    }

    // ---------- route helpers ----------

    private fun slotPort(slot: String) = if (slot == "b") SLOT_B_PORT else SLOT_A_PORT

    private fun stopSlot(slot: String) {
        val p = slots.remove(slot)
        val dir = Graph.paths.host(WARP_DIR)
        val pidFile = File(dir, "wireproxy.$slot.pid")
        killPidFile(pidFile, "wireproxy")
        if (p != null) {
            runCatching { p.destroy() }
            if (p.isAlive) runCatching { p.destroyForcibly() }
        }
        runCatching { pidFile.delete() }
    }

    /** Kills the process behind a pidfile after checking its cmdline, so a recycled pid is never touched. */
    private fun killPidFile(pidFile: File, marker: String) {
        val pid = runCatching { pidFile.readText().trim().toInt() }.getOrNull() ?: return
        if (pid <= 0) return
        val cmd = runCatching { File("/proc/$pid/cmdline").readBytes().toString(Charsets.ISO_8859_1) }.getOrNull() ?: return
        if (!cmd.contains(marker)) return
        runCatching { android.os.Process.sendSignal(pid, 9) }
    }

    private fun slotEnosys(dir: File, slot: String): Boolean =
        runCatching { File(dir, "wireproxy.$slot.log").readText().contains("function not implemented") }.getOrDefault(false)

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

    private fun stopRoutesLocked() {
        for (k in slots.keys.toList()) stopSlot(k)
        activeSlot = null
        stopTorLocked()
        torIp = ""
        candidates = emptyList()
    }

    private fun addLog(line: String) {
        val clean = line.trim().take(240)
        if (clean.isEmpty()) return
        Log.d("ocm-egress", clean)
        synchronized(logLock) { _state.update { it.copy(log = (it.log + clean).takeLast(80)) } }
    }

    private fun installBinary(name: String, asset: String): Boolean {
        val src = File(Graph.paths.nativeDir, asset)
        if (!src.isFile) { addLog("missing $asset in the apk"); return false }
        val dst = Graph.paths.host("/usr/local/bin/$name")
        return runCatching {
            dst.parentFile?.mkdirs()
            if (!dst.isFile || dst.length() != src.length()) src.copyTo(dst, overwrite = true)
            dst.setExecutable(true, false)
            true
        }.getOrElse { addLog("could not install $name: ${it.message}"); false }
    }

    private fun setRoute(t: Trace, backend: String) {
        _state.update {
            it.copy(
                ip = t.ip,
                warp = if (t.warp == "on" || t.warp == "plus") t.warp else "",
                loc = t.loc, backend = backend, message = "",
            )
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

    private fun httpGetText(url: String, timeoutMs: Int): String {
        val c = URL(url).openConnection() as HttpURLConnection
        return try {
            c.connectTimeout = timeoutMs
            c.readTimeout = timeoutMs
            c.setRequestProperty("User-Agent", "Mozilla/5.0")
            if (c.responseCode !in 200..299) "" else c.inputStream.bufferedReader().use { it.readText() }
        } finally {
            runCatching { c.disconnect() }
        }
    }

    private fun ip64(ip: String): String {
        val s = ip.trim().lowercase()
        return if (s.contains(':')) s.split(':').take(4).joinToString(":") else s
    }

    private fun parseHostPort(s: String): Pair<String, Int>? {
        val i = s.lastIndexOf(':')
        if (i <= 0) return null
        val p = s.substring(i + 1).toIntOrNull() ?: return null
        if (p !in 1..65535) return null
        return s.substring(0, i) to p
    }

    // ---------- WARP (wgcf + wireproxy, no root) ----------

    private suspend fun ensureWarpLocked(rotate: Boolean): Boolean {
        if (!installBinary("wgcf", "libwgcf.so") || !installBinary("wireproxy", "libwireproxy.so")) return false
        val dir = Graph.paths.host(WARP_DIR)
        dir.mkdirs()
        val profile = File(dir, "wgcf-profile.conf")
        if (!profile.isFile || profile.length() < 20) {
            addLog("registering a WARP peer")
            val r1 = runGuestLogged(listOf("/usr/local/bin/wgcf", "register", "--accept-tos"), WARP_DIR, 90)
            if (r1 == 0) runGuestLogged(listOf("/usr/local/bin/wgcf", "generate"), WARP_DIR, 60)
            if (!profile.isFile || profile.length() < 20) {
                addLog("wgcf did not produce a profile (rc=$r1)")
                return false
            }
        }
        val cur = activeSlot
        if (!rotate && cur != null) {
            val proc = slots[cur]
            if (proc != null && proc.isAlive) {
                val t = traceVia("127.0.0.1", slotPort(cur))
                if (t != null && (t.warp == "on" || t.warp == "plus") && gatewayOk("127.0.0.1", slotPort(cur))) {
                    setActive(cur)
                    setRoute(t, "warp:$cur")
                    return true
                }
            }
        }
        return rotateWarpLocked(dir, profile)
    }

    private suspend fun runGuestLogged(argv: List<String>, cwd: String, timeoutSec: Long): Int =
        runCatching {
            Graph.runtime.runGuest(
                argv, cwd = cwd, timeoutSec = timeoutSec, log = true, hostEnv = EGRESS_HOST_ENV,
                onLine = { addLog("wgcf: $it") },
            )
        }.getOrElse { addLog("exec failed: ${it.message}"); -1 }

    private fun nextEndpoint(dir: File): String {
        val f = File(dir, "endpoint.idx")
        val raw = runCatching { f.readText().trim().toInt() }.getOrDefault(0)
        val idx = if (raw in ENDPOINTS.indices) raw else 0
        runCatching { f.writeText(((idx + 1) % ENDPOINTS.size).toString()) }
        return ENDPOINTS[idx]
    }

    private fun loadUsed(dir: File): MutableSet<String> {
        val f = File(dir, "used64")
        val now = System.currentTimeMillis() / 1000
        val kept = mutableListOf<Pair<Long, String>>()
        runCatching {
            f.readLines().forEach { line ->
                val p = line.trim().split(Regex("\\s+"))
                if (p.size >= 2) {
                    val t = p[0].toLongOrNull() ?: return@forEach
                    if (now - t < 86_400) kept.add(t to p[1])
                }
            }
        }
        runCatching { f.writeText(kept.joinToString("\n") { "${it.first} ${it.second}" }) }
        return kept.map { it.second }.toMutableSet()
    }

    private fun burnKey(dir: File, key: String) {
        if (key.isBlank()) return
        val now = System.currentTimeMillis() / 1000
        runCatching { File(dir, "used64").appendText("$now $key\n") }
    }

    private fun slotConfig(profile: String, endpoint: String, port: Int): String {
        val lines = profile.lines().toMutableList()
        var replaced = false
        for (i in lines.indices) {
            val tr = lines[i].trimStart()
            if (tr.startsWith("Endpoint", ignoreCase = true) && (tr.length == 8 || tr[8] == ' ' || tr[8] == '=')) {
                lines[i] = "Endpoint = $endpoint"
                replaced = true
                break
            }
        }
        val sb = StringBuilder(lines.joinToString("\n").trimEnd())
        if (!replaced) sb.append("\nEndpoint = ").append(endpoint)
        sb.append("\n\n[http]\nBindAddress = 127.0.0.1:").append(port).append("\n")
        return sb.toString()
    }

    private fun setActive(slot: String, keepOld: String? = null) {
        activeSlot = slot
        val list = mutableListOf("127.0.0.1" to slotPort(slot))
        if (keepOld != null && keepOld != slot && slots[keepOld]?.isAlive == true) list.add("127.0.0.1" to slotPort(keepOld))
        candidates = list
        runCatching { File(Graph.paths.host(WARP_DIR), "backend.cur").writeText(slot) }
    }

    private suspend fun rotateWarpLocked(dir: File, profile: File): Boolean {
        val profileText = runCatching { profile.readText() }.getOrNull() ?: return false
        val old = activeSlot
        val oldTrace = if (old != null && slots[old]?.isAlive == true) traceVia("127.0.0.1", slotPort(old), 4000) else null
        val oldKey = oldTrace?.let { ip64(it.ip) }
        val target = if (old == "a") "b" else "a"
        stopSlot(target)
        val used = loadUsed(dir)
        var okTrace: Trace? = null
        for (tryNo in 1..8) {
            val ep = nextEndpoint(dir)
            val conf = File(dir, "wireproxy.$target.conf")
            val wrote = runCatching { conf.writeText(slotConfig(profileText, ep, slotPort(target))) }.isSuccess
            if (!wrote) { addLog("could not write the slot config"); continue }
            val pidFile = File(dir, "wireproxy.$target.pid")
            runCatching { pidFile.delete() }
            // $$ is the shell pid, which exec hands to wireproxy, so the pidfile can kill the real tracee.
            val proc = runCatching {
                Graph.runtime.startGuest(
                    listOf(
                        "/bin/sh", "-c",
                        "echo \$\$ > $WARP_DIR/wireproxy.$target.pid; exec /usr/local/bin/wireproxy -c $WARP_DIR/wireproxy.$target.conf",
                    ),
                    WARP_DIR, emptyMap(), File(dir, "wireproxy.$target.log"),
                    hostEnv = EGRESS_HOST_ENV,
                )
            }.getOrNull()
            if (proc == null) { addLog("try $tryNo via $ep: wireproxy would not start"); continue }
            slots[target] = proc
            var got: Trace? = null
            for (wait in 1..8) {
                delay(1000)
                if (!proc.isAlive) break
                val t = traceVia("127.0.0.1", slotPort(target), 4000)
                if (t != null && (t.warp == "on" || t.warp == "plus")) { got = t; break }
                if (slotEnosys(dir, target)) break
            }
            if (got == null) {
                addLog(if (slotEnosys(dir, target)) "try $tryNo via $ep: proot accept4 ENOSYS" else "try $tryNo via $ep: no WARP route")
                stopSlot(target)
                continue
            }
            if (!gatewayOk("127.0.0.1", slotPort(target))) {
                addLog("try $tryNo via $ep: opencode.ai TLS failed")
                stopSlot(target)
                continue
            }
            val key = ip64(got.ip)
            if (oldKey != null && key == oldKey) { addLog("try $tryNo via $ep: same exit /64 $key"); stopSlot(target); continue }
            if (key in used) { addLog("try $tryNo via $ep: $key was burned"); stopSlot(target); continue }
            okTrace = got
            break
        }
        val t = okTrace
        if (t == null) {
            addLog("no new WARP exit after 8 tries")
            if (old != null && slots[old]?.isAlive == true) setActive(old) else candidates = emptyList()
            return false
        }
        if (oldKey != null) burnKey(dir, oldKey)
        setActive(target, old)
        setRoute(t, "warp:$target")
        addLog("warp $target: ${t.ip} ${t.loc} warp=${t.warp}")
        if (old != null) {
            scope.launch {
                delay(15_000)
                mutex.withLock { if (activeSlot != old) stopSlot(old) }
            }
        }
        return true
    }

    // ---------- free proxy list ----------

    private suspend fun ensureProxyLocked(rotate: Boolean): Boolean {
        val dir = Graph.paths.host(EGRESS_ROOT)
        dir.mkdirs()
        val backendFile = File(dir, "proxy.backend")
        val ipFile = File(dir, "proxy.ip")
        if (!rotate) {
            val hp = parseHostPort(runCatching { backendFile.readText().trim() }.getOrDefault(""))
            if (hp != null) {
                val t = traceVia(hp.first, hp.second, 6000)
                if (t != null) { setProxyBackend(hp.first, hp.second, t); return true }
            }
        }
        val oldIp = if (rotate) _state.value.ip.ifBlank { runCatching { ipFile.readText().trim() }.getOrDefault("") } else ""
        addLog("fetching the free proxy list")
        val listText = runCatching { httpGetText(PROXY_LIST_URL, 10_000) }.getOrNull().orEmpty()
        val found = Regex("([0-9]{1,3}(?:\\.[0-9]{1,3}){3}):([0-9]{2,5})").findAll(listText)
            .mapNotNull { m ->
                val h = m.groupValues[1]
                val p = m.groupValues[2].toIntOrNull() ?: return@mapNotNull null
                if (h.split('.').any { (it.toIntOrNull() ?: 256) !in 0..255 } || p !in 1..65535) null else (h to p)
            }
            .toList().distinct().shuffled().take(200)
        if (found.isEmpty()) { addLog("no proxies in the list"); return false }
        var fallback: Pair<Pair<String, Int>, Trace>? = null
        var tries = 0
        for (hp in found) {
            if (++tries > 20) break
            val t = traceVia(hp.first, hp.second, 4000) ?: continue
            if (oldIp.isBlank() || t.ip != oldIp) {
                runCatching { ipFile.writeText(t.ip) }
                addLog("proxy ${hp.first}:${hp.second} -> ${t.ip} ${t.loc}")
                setProxyBackend(hp.first, hp.second, t)
                return true
            }
            if (fallback == null) fallback = hp to t
        }
        val fb = fallback
        if (fb != null) {
            runCatching { ipFile.writeText(fb.second.ip) }
            setProxyBackend(fb.first.first, fb.first.second, fb.second)
            return true
        }
        addLog("tried $tries proxies, none answered")
        return false
    }

    private fun setProxyBackend(host: String, port: Int, t: Trace) {
        candidates = listOf(host to port)
        runCatching { File(Graph.paths.host(EGRESS_ROOT), "proxy.backend").writeText("$host:$port") }
        setRoute(t, "proxy $host:$port")
    }

    // ---------- Tor ----------

    private suspend fun ensureTorLocked(rotate: Boolean): Boolean {
        val dir = Graph.paths.host(TOR_DIR)
        dir.mkdirs()
        if (!Graph.paths.host("/usr/bin/tor").isFile) {
            addLog("installing tor in Ubuntu")
            val rc = runCatching {
                Graph.runtime.runGuest(
                    listOf("/bin/bash", "-lc", "apt-get update >/dev/null 2>&1 && apt-get install -y --no-install-recommends tor"),
                    cwd = "/root", timeoutSec = 600, log = true, hostEnv = EGRESS_HOST_ENV,
                    onLine = { addLog("apt: $it") },
                )
            }.getOrElse { addLog("apt failed: ${it.message}"); -1 }
            if (!Graph.paths.host("/usr/bin/tor").isFile) { addLog("tor not installed (rc=$rc)"); return false }
        }
        val cur = torProcess
        if (!rotate && cur != null && cur.isAlive) {
            val t = traceVia("127.0.0.1", TOR_PORT)
            if (t != null) {
                torIp = t.ip
                candidates = listOf("127.0.0.1" to TOR_PORT)
                setRoute(t, "tor")
                return true
            }
        }
        val oldIp = if (rotate) torIp.ifBlank { _state.value.ip } else ""
        val rounds = if (rotate) 3 else 2
        for (round in 1..rounds) {
            stopTorLocked()
            delay(500)
            val proc = runCatching {
                Graph.runtime.startGuest(
                    listOf(
                        "/bin/sh", "-c",
                        "echo \$\$ > $TOR_DIR/tor.pid; exec /usr/bin/tor --SocksPort 0" +
                            " --HTTPTunnelPort 127.0.0.1:$TOR_PORT --DataDirectory $TOR_DIR/data --Log 'notice stdout'",
                    ),
                    "/root", emptyMap(), File(dir, "tor.log"),
                    hostEnv = EGRESS_HOST_ENV,
                )
            }.getOrNull()
            if (proc == null) { addLog("tor would not start"); continue }
            torProcess = proc
            var got: Trace? = null
            for (wait in 1..45) {
                delay(1000)
                if (!proc.isAlive) break
                val t = traceVia("127.0.0.1", TOR_PORT, 4000)
                if (t != null) { got = t; break }
            }
            if (got == null) { addLog("tor round $round: no exit yet"); stopTorLocked(); continue }
            if (oldIp.isNotBlank() && got.ip == oldIp) { addLog("tor round $round: same exit, restarting"); continue }
            torIp = got.ip
            candidates = listOf("127.0.0.1" to TOR_PORT)
            setRoute(got, "tor")
            addLog("tor: ${got.ip} ${got.loc}")
            return true
        }
        addLog("tor: no working exit")
        return false
    }

    private fun stopTorLocked() {
        val p = torProcess
        torProcess = null
        val pidFile = File(Graph.paths.host(TOR_DIR), "tor.pid")
        killPidFile(pidFile, "/usr/bin/tor")
        runCatching { pidFile.delete() }
        if (p != null) {
            runCatching { p.destroy() }
            if (p.isAlive) runCatching { p.destroyForcibly() }
        }
    }
}
