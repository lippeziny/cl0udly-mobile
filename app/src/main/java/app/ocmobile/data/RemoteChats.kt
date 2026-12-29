package app.ocmobile.data

import android.content.Context
import android.os.Build
import android.util.Base64
import app.ocmobile.Graph
import app.ocmobile.api.Session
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
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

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

data class RemoteTranscript(
    val sessionId: String,
    val title: String,
    val directory: String,
    val busy: Boolean,
    val messages: List<RemoteMessage>,
    val memoryEnabled: Boolean = true,
    val memoryOn: Boolean = true,
    val agent: String = "",
    val model: String = "",
)

data class RemoteAgent(val name: String, val description: String = "", val mode: String = "primary")

data class RemoteModel(
    val id: String, val name: String = "", val reasoning: Boolean = false,
    val images: Boolean = true, val pdf: Boolean = false, val variants: List<String> = emptyList(),
)

data class RemoteProvider(val id: String, val name: String = "", val models: List<RemoteModel> = emptyList())

data class RemoteCommand(val name: String, val description: String = "", val source: String = "")

data class RemoteMeta(
    val agents: List<RemoteAgent> = emptyList(),
    val providers: List<RemoteProvider> = emptyList(),
    val commands: List<RemoteCommand> = emptyList(),
    val providerID: String = "",
    val modelID: String = "",
    val variant: String = "",
    val agent: String = "",
)

private fun JSONObject.str(key: String): String = if (isNull(key)) "" else optString(key, "")

/** Chats that live on paired phones: list, transcript, prompt, handoff and memory shared over the pairing token. */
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
        val pins = Graph.prefs.remotePinnedSet()
        _sessions.value = found.sortedWith(compareByDescending<RemoteSession> { pinKey(it.peerId, it.id) in pins }.thenByDescending { it.updated })
    }

    fun pinKey(peerId: String, sessionId: String): String = "$peerId|$sessionId"
    fun isPinned(peerId: String, sessionId: String): Boolean = pinKey(peerId, sessionId) in Graph.prefs.remotePinnedSet()
    fun togglePin(peerId: String, sessionId: String) { Graph.prefs.toggleRemotePin(pinKey(peerId, sessionId)) }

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
            memoryEnabled = session.optBoolean("memoryEnabled", true),
            memoryOn = session.optBoolean("memoryOn", true),
            agent = session.str("agent"),
            model = session.str("model"),
        )
    }

    suspend fun prompt(
        peerId: String, sessionId: String, directory: String, text: String, agent: String? = null,
        providerID: String? = null, modelID: String? = null, variant: String? = null,
        parts: JSONArray? = null, attachments: JSONArray? = null, timeoutMs: Int = 30_000,
    ) {
        val peer = PairedPhones.peers.value.firstOrNull { it.id == peerId } ?: error("Phone not paired")
        val body = JSONObject().apply {
            put("directory", directory)
            put("text", text)
            put("providerID", providerID?.takeIf { it.isNotBlank() } ?: Graph.prefs.providerId)
            put("modelID", modelID?.takeIf { it.isNotBlank() } ?: Graph.prefs.modelId)
            put("variant", variant ?: Graph.prefs.variant)
            if (!agent.isNullOrBlank()) put("agent", agent)
            if (parts != null && parts.length() > 0) put("parts", parts)
            if (attachments != null && attachments.length() > 0) put("attachments", attachments)
        }
        PeerHttp.post(peer, "/clx/sync/session/$sessionId/prompt", body, timeoutMs)
    }

    /** Agents (with sub-agents), models and their effort levels, commands and skills on a paired phone. */
    suspend fun meta(peerId: String): RemoteMeta {
        val peer = PairedPhones.peers.value.firstOrNull { it.id == peerId } ?: error("Phone not paired")
        val o = PeerHttp.get(peer, "/clx/sync/meta", timeoutMs = 20_000)
        val agents = o.optJSONArray("agents")?.let { arr ->
            (0 until arr.length()).mapNotNull { i ->
                arr.optJSONObject(i)?.let { a ->
                    RemoteAgent(a.str("name"), a.str("description"), a.str("mode").ifBlank { "primary" })
                }
            }
        }.orEmpty()
        val providers = o.optJSONArray("providers")?.let { arr ->
            (0 until arr.length()).mapNotNull { i ->
                val p = arr.optJSONObject(i) ?: return@mapNotNull null
                val models = p.optJSONArray("models")?.let { ms ->
                    (0 until ms.length()).mapNotNull { j ->
                        val m = ms.optJSONObject(j) ?: return@mapNotNull null
                        val vars = m.optJSONArray("variants")?.let { vs -> (0 until vs.length()).map { vs.optString(it) } }.orEmpty()
                        RemoteModel(m.str("id"), m.str("name").ifBlank { m.str("id") }, m.optBoolean("reasoning"), m.optBoolean("images", true), m.optBoolean("pdf"), vars)
                    }
                }.orEmpty()
                RemoteProvider(p.str("id"), p.str("name").ifBlank { p.str("id") }, models)
            }
        }.orEmpty()
        val commands = o.optJSONArray("commands")?.let { arr ->
            (0 until arr.length()).mapNotNull { i ->
                arr.optJSONObject(i)?.let { c -> RemoteCommand(c.str("name"), c.str("description"), c.str("source")) }
            }
        }.orEmpty()
        val d = o.optJSONObject("default")
        return RemoteMeta(agents, providers, commands, d?.str("providerID").orEmpty(), d?.str("modelID").orEmpty(), d?.str("variant").orEmpty(), d?.str("agent").orEmpty())
    }

    private const val UPLOAD_EACH_MAX = 10 * 1024 * 1024L
    private const val UPLOAD_TOTAL_MAX = 15 * 1024 * 1024L
    private const val INLINE_PDF_MAX = 8 * 1024 * 1024L

    /**
     * Sends a prompt with attachments the way a local chat would: pictures (and PDFs the model takes) go inline as
     * data: URLs; everything else is uploaded and saved on the other phone's disk with a <attached-file> note.
     */
    suspend fun promptWithAttachments(
        ctx: Context, peerId: String, sessionId: String, directory: String, text: String,
        atts: List<Attachment>, agent: String? = null, providerID: String? = null, modelID: String? = null,
        variant: String? = null, allowImages: Boolean = true, allowPdf: Boolean = false,
    ) {
        val parts = JSONArray()
        val uploads = JSONArray()
        if (atts.isNotEmpty()) withContext(Dispatchers.IO) {
            var total = 0L
            for (a in atts) {
                val picture = a.isImage && a.mime != "image/svg+xml"
                val pdf = a.mime == "application/pdf" && allowPdf
                val size = runCatching { ctx.contentResolver.openAssetFileDescriptor(a.uri, "r")?.use { it.length } }.getOrNull() ?: -1L
                if (picture && allowImages) {
                    parts.put(JSONObject(Attachments.toFilePart(ctx, a).toString()))
                    continue
                }
                if (pdf && size in 0..INLINE_PDF_MAX) {
                    parts.put(JSONObject(Attachments.toFilePart(ctx, a).toString()))
                    continue
                }
                if (size > UPLOAD_EACH_MAX) throw IOException("${a.name} is larger than 10 MB")
                val bytes = ctx.contentResolver.openInputStream(a.uri)?.use { inp ->
                    val o = ByteArrayOutputStream()
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val k = inp.read(buf)
                        if (k < 0) break
                        o.write(buf, 0, k)
                        if (o.size() > UPLOAD_EACH_MAX) throw IOException("${a.name} is larger than 10 MB")
                    }
                    o.toByteArray()
                } ?: throw IOException("Couldn't open ${a.name}")
                total += bytes.size
                if (total > UPLOAD_TOTAL_MAX) throw IOException("Attachments are larger than 15 MB in total")
                uploads.put(JSONObject().apply {
                    put("name", a.name)
                    put("mime", a.mime)
                    put("data", Base64.encodeToString(bytes, Base64.NO_WRAP))
                })
            }
        }
        prompt(peerId, sessionId, directory, text, agent, providerID, modelID, variant, parts, uploads, timeoutMs = 180_000)
    }

    suspend fun abort(peerId: String, sessionId: String, directory: String) {
        val peer = PairedPhones.peers.value.firstOrNull { it.id == peerId } ?: error("Phone not paired")
        PeerHttp.post(peer, "/clx/sync/session/$sessionId/abort", JSONObject().put("directory", directory))
    }

    suspend fun rename(peerId: String, sessionId: String, directory: String, title: String) {
        val peer = PairedPhones.peers.value.firstOrNull { it.id == peerId } ?: error("Phone not paired")
        PeerHttp.post(peer, "/clx/sync/session/$sessionId/rename", JSONObject().put("directory", directory).put("title", title))
    }

    suspend fun archive(peerId: String, sessionId: String, directory: String) {
        val peer = PairedPhones.peers.value.firstOrNull { it.id == peerId } ?: error("Phone not paired")
        PeerHttp.post(peer, "/clx/sync/session/$sessionId/archive", JSONObject().put("directory", directory))
    }

    suspend fun remove(peerId: String, sessionId: String, directory: String) {
        val peer = PairedPhones.peers.value.firstOrNull { it.id == peerId } ?: error("Phone not paired")
        PeerHttp.post(peer, "/clx/sync/session/$sessionId/delete", JSONObject().put("directory", directory))
    }

    suspend fun setMemory(peerId: String, sessionId: String, on: Boolean) {
        val peer = PairedPhones.peers.value.firstOrNull { it.id == peerId } ?: error("Phone not paired")
        PeerHttp.post(peer, "/clx/sync/session/$sessionId/memory", JSONObject().put("on", on))
    }

    suspend fun putMemoryFile(peer: Peer, rel: String, text: String) {
        val files = JSONObject()
        memoryFiles(peer).forEach { (k, v) -> files.put(k, if (k == rel) text else v) }
        files.put(rel, text)
        PeerHttp.post(peer, "/clx/sync/memory", JSONObject().put("files", files))
    }

    suspend fun memoryFiles(peer: Peer): Map<String, String> {
        val resp = PeerHttp.get(peer, "/clx/sync/memory")
        val obj = resp.optJSONObject("files") ?: return emptyMap()
        val out = LinkedHashMap<String, String>()
        obj.keys().forEach { k -> if (!obj.isNull(k)) out[k] = obj.optString(k, "") }
        return out
    }

    /** The conversation as Markdown, the way a local chat is saved as a file. */
    fun markdown(t: RemoteTranscript, you: String = "You", agent: String = "cl0udly", attached: String = "Attached"): String = buildString {
        append("# ").append(t.title.ifBlank { "Chat" }).append("\n")
        val time = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US)
        var side: String? = null
        t.messages.forEach { m ->
            val body = m.parts.mapNotNull { p ->
                when {
                    p.type == "text" && p.text.isNotBlank() -> p.text.trim()
                    p.type == "tool" && p.tool.isNotBlank() -> "> " + (p.tool + " " + p.title).trim()
                    else -> null
                }
            }.joinToString("\n\n").ifBlank { return@forEach }
            val who = if (m.role == "user") you else agent
            if (who != side || m.role == "user") {
                append("\n## ").append(who)
                if (m.time > 0) append(", ").append(time.format(Date(m.time)))
                append("\n")
            }
            side = who
            append("\n").append(body).append("\n")
        }
    }

    suspend fun export(ctx: Context, peerId: String, sessionId: String, directory: String): File = withContext(Dispatchers.IO) {
        val t = transcript(peerId, sessionId, directory)
        val dir = File(ctx.cacheDir, "view/chat").apply { deleteRecursively(); mkdirs() }
        val name = t.title.replace(Regex("[^\\p{L}\\p{N} ._-]+"), " ").replace(Regex("\\s+"), " ").trim(' ', '.').take(60).ifBlank { "chat" }
        File(dir, "$name.md").apply { writeText(markdown(t)) }
    }

    /** Brings the conversation to this phone: a new local chat seeded with what was said on the other phone. */
    suspend fun handoffToLocal(ctx: Context, peerId: String, sessionId: String, directory: String): Session {
        val t = transcript(peerId, sessionId, directory)
        val peer = PairedPhones.peers.value.firstOrNull { it.id == peerId }
        val source = peer?.let { p -> p.label.ifBlank { p.codename } }?.ifBlank { "a paired phone" } ?: "a paired phone"
        val context = contextOf(t)
        val local = Graph.chats.createSession(CHAT_DIR)
        val text = "Continuation of a conversation from $source:\n\n$context\n\n---\nContinue this conversation from where it stopped."
        Graph.chats.send(ctx, local.id, text, emptyList())
        return local
    }

    private fun contextOf(t: RemoteTranscript, max: Int = 14000): String {
        val lines = t.messages.mapNotNull { m ->
            val text = m.parts.filter { it.type == "text" }.map { it.text }.filter { it.isNotBlank() }.joinToString("\n").trim()
            if (text.isBlank()) null else (if (m.role == "user") "User: " else "Assistant: ") + text.take(1500)
        }
        val kept = ArrayDeque<String>()
        var total = 0
        for (line in lines.takeLast(40).asReversed()) {
            if (total + line.length > max) break
            kept.addFirst(line)
            total += line.length + 2
        }
        return kept.joinToString("\n\n")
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
}
