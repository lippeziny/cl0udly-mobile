package app.ocmobile.data

import android.app.KeyguardManager
import android.content.Context
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import app.ocmobile.BuildConfig
import app.ocmobile.Graph
import app.ocmobile.api.OpenCodeApi
import app.ocmobile.runtime.Egress
import app.ocmobile.runtime.Tailscale
import app.ocmobile.runtime.RuntimeState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import kotlin.concurrent.thread

/**
 * Receives tasks from paired phones while this phone's server is running.
 *
 * The server listens on 0.0.0.0 only while "Share this phone" is on and the local OpenCode server is up.
 * Every request needs the pairing token (Bearer). A received task becomes a normal local chat titled
 * "📱 from <sender>" and runs with the Jailbreak agent; its result is kept until the sender polls it.
 */
object RemoteShare {
    val PORT = if (BuildConfig.DEBUG) 41998 else 41999

    data class State(
        val enabled: Boolean = false,
        val running: Boolean = false,
        val port: Int = PORT,
        val urls: List<String> = emptyList(),
        val payloads: List<String> = emptyList(),
        val token: String = "",
        val message: String = "",
    )

    private val _state = kotlinx.coroutines.flow.MutableStateFlow(State())
    val state: kotlinx.coroutines.flow.StateFlow<State> = _state

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Any()
    @Volatile private var serverSocket: ServerSocket? = null
    @Volatile private var running = false
    @Volatile private var lastError = ""

    data class ShareTask(
        val id: String,
        val prompt: String,
        val sender: String,
        val directory: String,
        val agent: String,
        val status: String = "running",
        val sessionId: String? = null,
        val output: String = "",
        val error: String = "",
        val updatedAt: Long = System.currentTimeMillis(),
    )

    private val tasks = ConcurrentHashMap<String, ShareTask>()

    fun init() {
        token()
    }

    fun token(): String {
        val cur = Graph.prefs.remoteShareToken
        if (cur.isNotBlank()) return cur
        val t = newToken()
        Graph.prefs.remoteShareToken = t
        return t
    }

    private fun newToken(): String = ByteArray(24).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }

    fun revokeToken() {
        Graph.prefs.remoteShareToken = newToken()
        synchronized(lock) { refreshLocked() }
    }

    fun phoneName(): String = Graph.prefs.userName.ifBlank { Build.MODEL ?: "Phone" }

    /** Start or stop the receiver to match the switch and the local server state. */
    fun reconcile() {
        synchronized(lock) {
            val want = Graph.prefs.remoteShareOn && Graph.runtime.state.value is RuntimeState.Running
            if (want) startLocked() else stopLocked()
        }
        Tailscale.reconcile()
    }

    /** Rebuild the advertised URLs and pairing payloads, e.g. after the tailnet node comes online. */
    fun refresh() {
        synchronized(lock) { refreshLocked() }
    }

    private fun startLocked() {
        if (running) { refreshLocked(); return }
        lastError = ""
        val ss = try {
            ServerSocket().apply {
                reuseAddress = true
                bind(InetSocketAddress("0.0.0.0", PORT), 16)
            }
        } catch (e: Exception) {
            lastError = e.message?.takeIf { it.isNotBlank() } ?: "Could not open port $PORT"
            refreshLocked()
            return
        }
        serverSocket = ss
        running = true
        thread(name = "remote-share", isDaemon = true) { acceptLoop(ss) }
        refreshLocked()
    }

    private fun stopLocked() {
        running = false
        runCatching { serverSocket?.close() }
        serverSocket = null
        lastError = ""
        refreshLocked()
    }

    private fun refreshLocked() {
        val urls = if (running) shareUrls() else emptyList()
        val tok = token()
        val name = phoneName()
        // one payload lists every address this phone answers on (Wi-Fi and Tailscale), so pairing works
        // wherever the two phones can reach each other — not only on the network that was up at pairing time
        val payloads = if (urls.isEmpty()) emptyList() else listOf(
            urls.joinToString("&") { "url=${Uri.encode(it)}" }.let { q ->
                "cl0udly://pair?$q&token=${Uri.encode(tok)}&name=${Uri.encode(name)}&kind=phone"
            }
        )
        _state.value = State(
            enabled = Graph.prefs.remoteShareOn,
            running = running,
            port = PORT,
            urls = urls,
            payloads = payloads,
            token = tok,
            message = if (!running && Graph.prefs.remoteShareOn) lastError.ifBlank { "Start the server to share this phone" } else "",
        )
    }

    private fun shareUrls(): List<String> {
        val found = mutableListOf<String>()
        runCatching {
            val ifs = NetworkInterface.getNetworkInterfaces() ?: return emptyList()
            while (ifs.hasMoreElements()) {
                val ni = ifs.nextElement()
                if (!ni.isUp || ni.isLoopback) continue
                for (ia in ni.inetAddresses) {
                    if (ia !is Inet4Address || ia.isLoopbackAddress || ia.isLinkLocalAddress) continue
                    val ip = ia.hostAddress ?: continue
                    if (ip.startsWith("0.")) continue
                    found += "http://$ip:$PORT"
                }
            }
        }
        Tailscale.shareUrl()?.let { found += it }
        return found.distinct().sortedBy { url ->
            val ip = url.substringAfter("://").substringBefore(':')
            when {
                ip.startsWith("192.168.") || ip.startsWith("10.") -> 0
                ip.startsWith("172.") -> 1
                ip.startsWith("100.") -> 2 // Tailscale 100.x
                else -> 3
            }
        }
    }

    fun taskJson(t: ShareTask): JSONObject = JSONObject().apply {
        put("id", t.id)
        put("sender", t.sender)
        put("status", t.status)
        put("sessionId", t.sessionId ?: JSONObject.NULL)
        put("output", t.output)
        put("error", t.error)
        put("updatedAt", t.updatedAt)
    }

    private fun findTask(id: String): ShareTask? = tasks[id]

    private fun update(id: String, block: (ShareTask) -> ShareTask) {
        synchronized(tasks) {
            val cur = tasks[id] ?: return
            tasks[id] = block(cur).copy(updatedAt = System.currentTimeMillis())
        }
    }

    private fun acceptLoop(ss: ServerSocket) {
        while (running && !ss.isClosed) {
            try {
                val sock = ss.accept()
                thread(name = "ocmobile-remote") {
                    try { sock.use { serve(it) } } catch (_: Exception) { }
                }
            } catch (_: Exception) {
                if (!running || ss.isClosed) break
            }
        }
    }

    private fun serve(sock: Socket) {
        sock.soTimeout = 30_000
        val inp = BufferedInputStream(sock.getInputStream())
        val head = readHead(inp) ?: return
        val lines = head.split("\r\n")
        val (method, rawPath) = lines.first().split(" ").let { (it.getOrNull(0) ?: "") to (it.getOrNull(1) ?: "/") }
        val headers = lines.drop(1).mapNotNull { l ->
            l.indexOf(':').takeIf { it > 0 }?.let { l.substring(0, it).trim().lowercase() to l.substring(it + 1).trim() }
        }.toMap()
        val len = (headers["content-length"]?.toIntOrNull() ?: 0).coerceIn(0, 48 * 1024 * 1024)
        val body = ByteArray(len).also { buf ->
            var off = 0
            while (off < len) {
                val n = inp.read(buf, off, len - off)
                if (n < 0) break
                off += n
            }
        }
        val out = sock.getOutputStream()
        val auth = headers["authorization"].orEmpty()
        if (!MessageDigest.isEqual(auth.toByteArray(), "Bearer ${token()}".toByteArray())) {
            return respond(out, 401, "application/json", JSONObject().put("error", "unauthorized").toString().toByteArray())
        }
        val path = rawPath.substringBefore('?')
        when {
            path == "/clx/info" && method == "GET" ->
                respond(out, 200, "application/json", infoJson().toString().toByteArray())
            path == "/clx/task" && method == "POST" -> {
                val reply = runCatching { startTask(JSONObject(String(body))) }
                    .getOrElse { respond(out, 400, "application/json", JSONObject().put("error", it.message ?: "bad request").toString().toByteArray()); return }
                respond(out, 200, "application/json", reply.toString().toByteArray())
            }
            path.startsWith("/clx/task/") && path.endsWith("/cancel") && method == "POST" -> {
                val id = path.removePrefix("/clx/task/").removeSuffix("/cancel").substringBefore('/')
                val t = findTask(id)
                if (t == null) respond(out, 404, "application/json", JSONObject().put("error", "unknown task").toString().toByteArray())
                else {
                    update(id) { it.copy(status = "error", error = "Cancelled") }
                    val sid = t.sessionId
                    if (sid != null) scope.launch { runCatching { localApi().abort(sid, t.directory) } }
                    respond(out, 200, "application/json", taskJson(findTask(id) ?: t).toString().toByteArray())
                }
            }
            path.startsWith("/clx/task/") && method == "GET" -> {
                val id = path.removePrefix("/clx/task/").substringBefore('/')
                val t = findTask(id)
                if (t == null) respond(out, 404, "application/json", JSONObject().put("error", "unknown task").toString().toByteArray())
                else respond(out, 200, "application/json", taskJson(t).toString().toByteArray())
            }
            path.startsWith("/clx/sync/") -> {
                val r = RemoteSync.handle(method, path, rawPath.substringAfter('?', ""), body)
                if (r == null) respond(out, 404, "application/json", JSONObject().put("error", "not found").toString().toByteArray())
                else respond(out, r.first, "application/json", r.second.toString().toByteArray())
            }
            else -> respond(out, 404, "application/json", JSONObject().put("error", "not found").toString().toByteArray())
        }
    }

    private fun readHead(inp: BufferedInputStream): String? {
        val buf = ByteArrayOutputStream()
        var last4 = 0
        while (true) {
            val b = inp.read(); if (b < 0) return null
            buf.write(b); last4 = (last4 shl 8) or b
            if (last4 == 0x0d0a0d0a) return buf.toString(Charsets.ISO_8859_1.name()).trimEnd()
            if (buf.size() > 32_000) return null
        }
    }

    private fun respond(out: OutputStream, code: Int, type: String, body: ByteArray) {
        val reason = mapOf(200 to "OK", 400 to "Bad Request", 401 to "Unauthorized", 404 to "Not Found", 405 to "Method Not Allowed", 500 to "Internal Server Error")[code] ?: "OK"
        out.write(("HTTP/1.1 $code $reason\r\nContent-Type: $type\r\nContent-Length: ${body.size}\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n").toByteArray())
        out.write(body); out.flush()
    }

    private fun localApi(): OpenCodeApi =
        OpenCodeApi(Graph.prefs, "http://127.0.0.1:${Graph.prefs.serverPort}", Graph.prefs.serverPassword)

    private fun infoJson(): JSONObject {
        val ctx = Graph.app
        val bm = ctx.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
        val pct = bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: -1
        val charging = bm?.isCharging ?: false
        val pm = ctx.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val km = ctx.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
        val eg = Egress.state.value
        return JSONObject().apply {
            put("name", phoneName())
            put("codename", Graph.prefs.deviceCodename.ifBlank { phoneName() })
            put("kind", "phone")
            put("version", BuildConfig.VERSION_NAME)
            put("port", PORT)
            put("battery", pct)
            put("charging", charging)
            put("screen", if (pm?.isInteractive == true) "on" else "off")
            put("locked", km?.isKeyguardLocked ?: false)
            put("server", if (Graph.runtime.state.value is RuntimeState.Running) "running" else "stopped")
            put("urls", org.json.JSONArray().apply { if (running) shareUrls().forEach { put(it) } })
            put("egress", JSONObject().apply {
                put("preset", eg.preset)
                put("phase", eg.phase)
                put("ip", eg.ip)
                put("warp", eg.warp)
                put("loc", eg.loc)
                put("clean", eg.clean ?: JSONObject.NULL)
                put("message", eg.message)
                put("attempt", eg.attempt)
                put("maxAttempts", eg.maxAttempts)
            })
        }
    }

    private fun startTask(o: JSONObject): JSONObject {
        val prompt = o.optString("prompt").trim()
        require(prompt.isNotEmpty()) { "prompt is required" }
        val sender = o.optString("sender").trim().ifBlank { "Phone" }
        val dir = o.optString("directory").trim().let { if (it.startsWith("/")) it.trimEnd('/').ifBlank { "/" } else CHAT_DIR }
        val agent = o.optString("agent").trim().ifBlank { "Jailbreak" }
        val rawId = o.optString("id").trim()
        val id = if (rawId.matches(Regex("[A-Za-z0-9_-]{1,64}"))) rawId else "rt" + System.currentTimeMillis().toString(36) + Integer.toHexString(SecureRandom().nextInt(0xffff) + 1)
        val existing = findTask(id)
        if (existing != null) return taskJson(existing)
        val t = ShareTask(id = id, prompt = prompt, sender = sender, directory = dir, agent = agent)
        tasks[id] = t
        scope.launch { runTask(id) }
        return taskJson(t)
    }

    private suspend fun runTask(id: String) {
        val t = findTask(id) ?: return
        try {
            val api = localApi()
            val session = api.createSession(t.directory, title = "📱 from ${t.sender}")
            update(id) { it.copy(sessionId = session.id) }
            PhoneBridge.notify(I18n.t("Task from ${t.sender}"), t.prompt.take(200), ("share-in-" + id).hashCode())

            val parts = buildJsonArray {
                add(buildJsonObject {
                    put("type", "text")
                    put("text", t.prompt)
                })
            }
            val p = Graph.prefs
            val provider = p.providerId.ifBlank { "opencode" }
            val model = p.modelId.ifBlank { "deepseek-v4.1-flash-free" }
            val system = if (p.memoryEnabled) Memory.systemBlock() else null
            api.promptAsync(session.id, t.directory, parts, provider, model, t.agent.ifBlank { "Jailbreak" }, p.variant, system)

            val started = System.currentTimeMillis()
            val deadline = started + 10 * 60_000L
            var sawBusy = false
            var output = ""
            while (System.currentTimeMillis() < deadline) {
                if (findTask(id)?.status == "error") return
                delay(1500)
                val st = runCatching { api.statuses(t.directory) }.getOrNull().orEmpty()
                val busy = st.containsKey(session.id)
                if (busy) sawBusy = true
                val msgs = runCatching { api.messages(session.id, t.directory, limit = 12) }.getOrNull().orEmpty()
                val last = msgs.lastOrNull { !it.info.isUser }
                if (last?.info?.error != null) {
                    val msg = last.info.errorMessage ?: I18n.t("Task failed")
                    update(id) { it.copy(status = "error", error = msg, output = output) }
                    PhoneBridge.notify(I18n.t("Task failed"), msg.take(180), ("share-done-" + id).hashCode())
                    return
                }
                val text = last?.parts?.filter { it.type == "text" }?.joinToString("") { it.text }.orEmpty().trim()
                if (text.isNotBlank()) output = text
                if (!busy && sawBusy) break
                if (!busy && !sawBusy && System.currentTimeMillis() - started > 12_000 && last != null) break
            }
            if (output.isBlank()) {
                update(id) { it.copy(status = "error", error = I18n.t("No answer from the model")) }
                PhoneBridge.notify(I18n.t("Task failed"), I18n.t("No answer from the model"), ("share-done-" + id).hashCode())
            } else {
                update(id) { it.copy(status = "done", output = output) }
                PhoneBridge.notify(I18n.t("Task finished"), output.take(180), ("share-done-" + id).hashCode())
            }
        } catch (e: Exception) {
            val msg = e.message?.takeIf { it.isNotBlank() } ?: e.toString()
            update(id) { it.copy(status = "error", error = msg) }
            PhoneBridge.notify(I18n.t("Task failed"), msg.take(180), ("share-done-" + id).hashCode())
        }
    }
}
