package app.ocmobile.data

import android.os.Build
import app.ocmobile.Graph
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.URLEncoder

data class RemoteSession(
    val peerId: String,
    val peerName: String,
    val peerCodename: String,
    val id: String,
    val title: String,
    val directory: String,
    val updated: Long = 0L,
    val busy: Boolean = false,
    val agent: String = "",
    val model: String = "",
)

data class RemotePart(val type: String, val text: String = "", val tool: String = "", val title: String = "", val status: String = "", val output: String = "")

data class RemoteMessage(val id: String, val role: String, val agent: String = "", val error: String = "", val time: Long = 0L, val parts: List<RemotePart> = emptyList())

data class RemoteTranscript(val sessionId: String, val title: String, val directory: String, val busy: Boolean, val messages: List<RemoteMessage>)

private fun JSONObject.str(key: String): String = if (isNull(key)) "" else optString(key, "")

/** Chats that live on paired phones: list, transcript, prompt, handoff and memory shared over the pairing token. */


data class RemoteScheduled(val peer: Peer, val task: ScheduledTask)
object RemoteChats {
    private val _sessions = MutableStateFlow<List<RemoteSession>>(emptyList())
    val sessions: StateFlow<List<RemoteSession>> = _sessions.asStateFlow()

    private val _reachable = MutableStateFlow<Map<String, Boolean>>(emptyMap())
    val reachable: StateFlow<Map<String, Boolean>> = _reachable.asStateFlow()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile private var started = false

    fun ensureStarted() {
        if (started) return
        synchronized(this) {
            if (started) return
            started = true
        }
        scope.launch {
            while (true) {
                runCatching { refresh() }
                delay(15_000)
            }
        }
    }

    suspend fun refresh() {
        val peers = PairedPhones.peers.value
        val reach = _reachable.value.toMutableMap()
        val found = coroutineScope {
            peers.map { peer ->
                async {
                    runCatching {
                        val resp = PeerHttp.get(peer, "/clx/sync/sessions", 8_000)
                        reach[peer.id] = true
                        val arr = resp.optJSONArray("sessions") ?: JSONArray()
                        (0 until arr.length()).mapNotNull { i ->
                            val o = arr.optJSONObject(i) ?: return@mapNotNull null
                            val id = o.str("id").ifBlank { return@mapNotNull null }
                            RemoteSession(
                                peerId = peer.id,
                                peerName = peer.label,
                                peerCodename = peer.codename.ifBlank { peer.name },
                                id = id,
                                title = o.str("title"),
                                directory = o.str("directory"),
                                updated = o.optLong("updated", 0L),
                                busy = o.optBoolean("busy", false),
                                agent = o.str("agent"),
                                model = o.str("model"),
                            )
                        }
                    }.getOrElse {
                        reach[peer.id] = false
                        emptyList()
                    }
                }
            }.awaitAll().flatten()
        }
        _reachable.value = reach
        _sessions.value = found.sortedByDescending { it.updated }
    }

    suspend fun transcript(peerId: String, sessionId: String, directory: String): RemoteTranscript {
        val peer = PairedPhones.peers.value.firstOrNull { it.id == peerId } ?: error("Phone not paired")
        val dir = URLEncoder.encode(directory, "UTF-8")
        val resp = PeerHttp.get(peer, "/clx/sync/session/$sessionId?dir=$dir&limit=300")
        val session = resp.optJSONObject("session") ?: JSONObject()
        val arr = resp.optJSONArray("messages") ?: JSONArray()
        val messages = (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            val role = o.str("role")
            if (role != "user" && role != "assistant") return@mapNotNull null
            val partsArr = o.optJSONArray("parts") ?: JSONArray()
            val parts = (0 until partsArr.length()).mapNotNull { j ->
                val p = partsArr.optJSONObject(j) ?: return@mapNotNull null
                when (p.str("type")) {
                    "text" -> RemotePart(type = "text", text = p.str("text"))
                    "tool" -> RemotePart(type = "tool", tool = p.str("tool"), title = p.str("title"), status = p.str("status"), output = p.str("output"))
                    else -> null
                }
            }
            RemoteMessage(
                id = o.str("id"),
                role = role,
                agent = o.str("agent"),
                error = o.str("error"),
                time = o.optLong("time", 0L),
                parts = parts,
            )
        }
        return RemoteTranscript(
            sessionId = session.str("id").ifBlank { sessionId },
            title = session.str("title"),
            directory = session.str("directory").ifBlank { directory },
            busy = session.optBoolean("busy", false),
            messages = messages,
        )
    }

    suspend fun prompt(peerId: String, sessionId: String, directory: String, text: String, agent: String? = null) {
        val peer = PairedPhones.peers.value.firstOrNull { it.id == peerId } ?: error("Phone not paired")
        val body = JSONObject().apply {
            put("directory", directory)
            put("text", text)
            put("providerID", Graph.prefs.providerId)
            put("modelID", Graph.prefs.modelId)
            if (!agent.isNullOrBlank()) put("agent", agent)
        }
        PeerHttp.post(peer, "/clx/sync/session/$sessionId/prompt", body)
    }

    suspend fun abort(peerId: String, sessionId: String, directory: String) {
        val peer = PairedPhones.peers.value.firstOrNull { it.id == peerId } ?: error("Phone not paired")
        PeerHttp.post(peer, "/clx/sync/session/$sessionId/abort", JSONObject().put("directory", directory))
    }

    fun localCodename(): String = Graph.prefs.deviceCodename.ifBlank { Graph.prefs.userName.ifBlank { Build.MODEL ?: "Phone" } }

    suspend fun handoff(peer: Peer, title: String, context: String, prompt: String, sender: String = localCodename()): String {
        val body = JSONObject().apply {
            put("title", title)
            put("context", context)
            put("prompt", prompt)
            put("sender", sender)
            put("directory", CHAT_DIR)
        }
        val resp = PeerHttp.post(peer, "/clx/sync/handoff", body)
        return resp.str("sessionId").ifBlank { error("No session created") }
    }

    private val memoryDir: File get() = Graph.paths.host("/root/memory")

    suspend fun localMemoryFiles(): Map<String, String> = withContext(Dispatchers.IO) {
        val out = LinkedHashMap<String, String>()
        val root = memoryDir
        if (!root.isDirectory) return@withContext out
        root.walkTopDown().maxDepth(3).forEach { f ->
            if (!f.isFile || f.length() > 256 * 1024) return@forEach
            val bytes = runCatching { f.readBytes() }.getOrNull() ?: return@forEach
            if (bytes.any { it == 0.toByte() }) return@forEach
            val rel = f.relativeTo(root).path.replace(File.separatorChar, '/')
            out[rel] = String(bytes, Charsets.UTF_8)
        }
        out
    }

    fun writeLocalMemory(files: Map<String, String>): Int {
        val root = memoryDir
        var n = 0
        files.forEach { (rel, text) ->
            val clean = rel.trim().replace('\\', '/').trimStart('/')
            if (clean.isEmpty() || clean.contains("..")) return@forEach
            val segs = clean.split('/').filter { it.isNotBlank() }
            if (segs.isEmpty() || segs.size > 3 || segs.any { it == "." || it == ".." }) return@forEach
            val target = File(root, segs.joinToString("/"))
            runCatching {
                target.parentFile?.mkdirs()
                target.writeText(text, Charsets.UTF_8)
                n++
            }
        }
        return n
    }

    suspend fun sendMemory(peer: Peer): Int {
        val files = JSONObject()
        localMemoryFiles().forEach { (k, v) -> files.put(k, v) }
        val resp = PeerHttp.post(peer, "/clx/sync/memory", JSONObject().put("files", files))
        return resp.optInt("written", 0)
    }

    suspend fun pullMemory(peer: Peer): Int {
        val resp = PeerHttp.get(peer, "/clx/sync/memory")
        val obj = resp.optJSONObject("files") ?: return 0
        val map = LinkedHashMap<String, String>()
        obj.keys().forEach { k ->
            if (!obj.isNull(k)) map[k] = obj.optString(k, "")
        }
        return writeLocalMemory(map)
    }

    suspend fun schedules(peer: Peer): List<ScheduledTask> {
        val resp = PeerHttp.get(peer, "/clx/sync/schedules", 12_000)
        val arr = resp.optJSONArray("schedules") ?: return emptyList()
        return buildList {
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                add(parseSchedule(o))
            }
        }
    }

    suspend fun upsertSchedule(peer: Peer, task: ScheduledTask): ScheduledTask {
        val resp = PeerHttp.post(peer, "/clx/sync/schedules", JSONObject()
            .put("id", task.id)
            .put("title", task.title)
            .put("prompt", task.prompt)
            .put("directory", task.directory)
            .put("hour", task.hour)
            .put("minute", task.minute)
            .put("repeat", task.repeat)
            .put("enabled", task.enabled)
            .put("lastRun", task.lastRun)
            .put("day", task.day), 20_000)
        return parseSchedule(resp.optJSONObject("task") ?: taskToJsonObj(task))
    }

    suspend fun removeSchedule(peer: Peer, id: String) {
        PeerHttp.post(peer, "/clx/sync/schedules/remove", JSONObject().put("id", id), 15_000)
    }

    private fun parseSchedule(o: JSONObject): ScheduledTask = ScheduledTask(
        id = o.optString("id"),
        title = o.optString("title"),
        prompt = o.optString("prompt"),
        directory = o.optString("directory", CHAT_DIR),
        hour = o.optInt("hour", 9),
        minute = o.optInt("minute", 0),
        repeat = o.optString("repeat", "once"),
        enabled = o.optBoolean("enabled", true),
        lastRun = o.optLong("lastRun", 0L),
        day = o.optInt("day", 0),
    )

    private fun taskToJsonObj(t: ScheduledTask): JSONObject = JSONObject()
        .put("id", t.id).put("title", t.title).put("prompt", t.prompt)
        .put("directory", t.directory).put("hour", t.hour).put("minute", t.minute)
        .put("repeat", t.repeat).put("enabled", t.enabled).put("lastRun", t.lastRun).put("day", t.day)
}
