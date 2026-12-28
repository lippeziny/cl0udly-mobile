package app.ocmobile.data

import app.ocmobile.Graph
import app.ocmobile.api.ModelRef
import app.ocmobile.api.OpenCodeApi
import app.ocmobile.api.Part
import app.ocmobile.api.obj
import app.ocmobile.api.str
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.URLDecoder

/**
 * Local sync endpoints used by other paired phones: chat list, a chat's messages, prompt/abort, a handoff that
 * continues a conversation from another phone, and shared memory files. Auth is already checked by RemoteShare.
 */
object RemoteSync {
    private const val MAX_FILE = 256 * 1024
    private const val MAX_TOTAL = 2 * 1024 * 1024
    private val ID_RE = Regex("[A-Za-z0-9_-]{1,80}")

    fun handle(method: String, path: String, query: String, body: ByteArray): Pair<Int, JSONObject>? =
        runCatching { dispatch(method, path, query, body) }.getOrElse { e ->
            500 to JSONObject().put("error", e.message?.takeIf { it.isNotBlank() } ?: e.toString())
        }

    private fun dispatch(method: String, path: String, query: String, body: ByteArray): Pair<Int, JSONObject>? {
        if (path == "/clx/sync/sessions") {
            if (method != "GET") return null
            return runBlocking { sessions() }
        }
        if (path == "/clx/sync/handoff") {
            if (method != "POST") return null
            return runBlocking { handoff(parseBody(body) ?: return@runBlocking badRequest("invalid json")) }
        }
        if (path == "/clx/sync/memory") {
            return when (method) {
                "GET" -> 200 to JSONObject().put("device", deviceJson()).put("files", memoryFiles())
                "POST" -> writeMemory(body)
                else -> null
            }
        }
        if (path == "/clx/sync/schedules") {
            return when (method) {
                "GET" -> listSchedules()
                "POST" -> upsertSchedule(body)
                else -> null
            }
        }
        if (path == "/clx/sync/schedules/remove") {
            if (method != "POST") return null
            return removeSchedule(body)
        }
        if (path.startsWith("/clx/sync/session/")) {
            val rest = path.removePrefix("/clx/sync/session/")
            val slash = rest.indexOf('/')
            val id = if (slash < 0) rest else rest.substring(0, slash)
            val action = if (slash < 0) "" else rest.substring(slash + 1)
            if (!ID_RE.matches(id)) return null
            return when {
                action.isEmpty() && method == "GET" -> runBlocking { sessionDetail(id, parseQuery(query)) }
                action == "prompt" && method == "POST" ->
                    runBlocking { prompt(id, parseBody(body) ?: return@runBlocking badRequest("invalid json")) }
                action == "abort" && method == "POST" ->
                    runBlocking { abort(id, parseBody(body)) }
                else -> null
            }
        }
        return null
    }

    private fun localApi(): OpenCodeApi =
        OpenCodeApi(Graph.prefs, "http://127.0.0.1:${Graph.prefs.serverPort}", Graph.prefs.serverPassword)

    private fun deviceJson(): JSONObject {
        val name = RemoteShare.phoneName()
        val codename = Graph.prefs.deviceCodename.ifBlank { name }
        return JSONObject().apply {
            put("name", name)
            put("codename", codename)
        }
    }

    private fun badRequest(msg: String): Pair<Int, JSONObject> = 400 to JSONObject().put("error", msg)

    private fun parseBody(body: ByteArray): JSONObject? =
        runCatching { JSONObject(String(body, Charsets.UTF_8)) }.getOrNull()

    private fun parseQuery(q: String): Map<String, String> {
        if (q.isEmpty()) return emptyMap()
        val out = LinkedHashMap<String, String>()
        for (kv in q.split('&')) {
            if (kv.isEmpty()) continue
            val i = kv.indexOf('=')
            val k = if (i < 0) kv else kv.substring(0, i)
            val v = if (i < 0) "" else kv.substring(i + 1)
            val dk = runCatching { URLDecoder.decode(k, "UTF-8") }.getOrDefault(k)
            val dv = runCatching { URLDecoder.decode(v, "UTF-8") }.getOrDefault(v)
            out[dk] = dv
        }
        return out
    }

    private fun safeDir(raw: String?): String {
        val t = raw?.trim().orEmpty()
        if (!t.startsWith("/")) return CHAT_DIR
        return t.trimEnd('/').ifBlank { "/" }
    }

    private fun modelString(m: ModelRef?): String {
        if (m == null) return ""
        val p = m.providerID
        val id = m.model
        return when {
            p.isBlank() -> id
            id.isBlank() -> p
            else -> "$p/$id"
        }
    }

    private fun defaultProvider(): String = Graph.prefs.providerId.ifBlank { "opencode" }
    private fun defaultModel(): String = Graph.prefs.modelId.ifBlank { "deepseek-v4.1-flash-free" }

    private fun textParts(text: String): JsonArray = buildJsonArray {
        add(buildJsonObject {
            put("type", "text")
            put("text", text)
        })
    }

    private suspend fun sessions(): Pair<Int, JSONObject> {
        val api = localApi()
        val list = api.listSessions(directory = null, limit = 80, roots = true)
            .filter { it.directory != BugReport.CHAT_DIR && it.directory != LangMaker.DIR }
        val busy = runCatching { api.statuses(null) }.getOrNull().orEmpty()
        val arr = JSONArray()
        for (s in list.sortedByDescending { it.time.updated }) {
            arr.put(JSONObject().apply {
                put("id", s.id)
                put("title", s.displayTitle)
                put("directory", s.directory)
                put("agent", s.agent.orEmpty())
                put("model", modelString(s.model))
                put("created", s.time.created)
                put("updated", s.time.updated)
                put("busy", busy.containsKey(s.id))
            })
        }
        return 200 to JSONObject().apply {
            put("device", deviceJson())
            put("sessions", arr)
        }
    }

    private suspend fun sessionDetail(id: String, q: Map<String, String>): Pair<Int, JSONObject> {
        val api = localApi()
        val dir = safeDir(q["dir"])
        val limit = q["limit"]?.trim()?.toIntOrNull()?.coerceIn(1, 400) ?: 300
        val msgs = api.messages(id, dir, limit)
        val sess = runCatching { api.getSession(id, dir) }.getOrNull()
        val busy = runCatching { api.statuses(dir) }.getOrNull().orEmpty().containsKey(id)
        val sessionObj = JSONObject().apply {
            put("id", id)
            put("title", sess?.displayTitle.orEmpty())
            put("directory", dir)
            put("busy", busy)
            put("agent", sess?.agent.orEmpty())
            put("model", modelString(sess?.model))
        }
        val arr = JSONArray()
        for (m in msgs) {
            val info = m.info
            val parts = JSONArray()
            for (p in m.parts) partJson(p)?.let { parts.put(it) }
            arr.put(JSONObject().apply {
                put("id", info.id)
                put("role", if (info.isUser) "user" else "assistant")
                put("agent", info.agent.orEmpty())
                put("error", info.errorMessage.orEmpty())
                put("time", info.time.created)
                put("parts", parts)
            })
        }
        return 200 to JSONObject().apply {
            put("session", sessionObj)
            put("messages", arr)
        }
    }

    private fun partJson(p: Part): JSONObject? {
        return when (p.type) {
            "reasoning" -> null
            "tool" -> {
                val st = p.raw.obj("state")
                val output = st?.str("output").orEmpty().ifBlank { st?.str("error").orEmpty() }
                JSONObject().apply {
                    put("type", "tool")
                    put("tool", p.raw.str("tool").orEmpty())
                    put("title", st?.str("title").orEmpty())
                    put("status", st?.str("status").orEmpty())
                    put("output", output.take(8000))
                }
            }
            "text" -> JSONObject().apply {
                put("type", "text")
                put("text", p.text)
            }
            else -> {
                val text = p.text
                if (text.isBlank()) null
                else JSONObject().apply {
                    put("type", "text")
                    put("text", text)
                }
            }
        }
    }

    private suspend fun prompt(id: String, o: JSONObject): Pair<Int, JSONObject> {
        val text = o.optString("text", "").trim()
        if (text.isBlank()) return badRequest("text is required")
        val dir = safeDir(o.optString("directory", ""))
        val provider = o.optString("providerID", "").trim().ifBlank { defaultProvider() }
        val model = o.optString("modelID", "").trim().ifBlank { defaultModel() }
        val agent = o.optString("agent", "").trim().ifBlank { "Jailbreak" }
        val p = Graph.prefs
        val system = if (p.memoryEnabled) Memory.systemBlock() else null
        localApi().promptAsync(id, dir, textParts(text), provider, model, agent, p.variant, system)
        return 200 to JSONObject().put("ok", true)
    }

    private suspend fun abort(id: String, o: JSONObject?): Pair<Int, JSONObject> {
        val dir = safeDir(o?.optString("directory", ""))
        localApi().abort(id, dir)
        return 200 to JSONObject().put("ok", true)
    }

    private suspend fun handoff(o: JSONObject): Pair<Int, JSONObject> {
        val title = o.optString("title", "").trim()
        val context = o.optString("context", "")
        val prompt = o.optString("prompt", "")
        val sender = o.optString("sender", "").trim().ifBlank { "phone" }
        val dir = safeDir(o.optString("directory", ""))
        val api = localApi()
        val session = api.createSession(dir, title = title.ifBlank { "Continued from $sender" })
        val text = "Continuation of a conversation from $sender:\n\n$context\n\n---\n" +
            prompt.ifBlank { "Continue this conversation from where it stopped." }
        val p = Graph.prefs
        val system = if (p.memoryEnabled) Memory.systemBlock() else null
        api.promptAsync(session.id, dir, textParts(text), defaultProvider(), defaultModel(), "Jailbreak", p.variant, system)
        return 200 to JSONObject().apply {
            put("sessionId", session.id)
            put("directory", dir)
        }
    }

    
    private fun taskJson(t: ScheduledTask): JSONObject = JSONObject()
        .put("id", t.id)
        .put("title", t.title)
        .put("prompt", t.prompt)
        .put("directory", t.directory)
        .put("hour", t.hour)
        .put("minute", t.minute)
        .put("repeat", t.repeat)
        .put("enabled", t.enabled)
        .put("lastRun", t.lastRun)
        .put("day", t.day)

    private fun parseTask(o: JSONObject, existing: ScheduledTask?): ScheduledTask {
        val prompt = (o.optString("prompt", existing?.prompt ?: "")).trim()
        if (prompt.isBlank()) throw IllegalArgumentException("prompt is required")
        val hour = o.optInt("hour", existing?.hour ?: 9).coerceIn(0, 23)
        val minute = o.optInt("minute", existing?.minute ?: 0).coerceIn(0, 59)
        val repeat = o.optString("repeat", existing?.repeat ?: "once").let { if (it in listOf("once","daily","weekly")) it else "once" }
        val day = o.optInt("day", existing?.day ?: 0).let { if (it in 0..7) it else 0 }
        val title = o.optString("title", existing?.title ?: "").trim().ifBlank { prompt.take(30) }
        val dir = o.optString("directory", existing?.directory ?: CHAT_DIR).let { if (it.startsWith("/")) it else CHAT_DIR }
        val enabled = if (o.has("enabled")) o.optBoolean("enabled", true) else (existing?.enabled ?: true)
        val id = o.optString("id", existing?.id ?: "").trim().ifBlank { java.util.UUID.randomUUID().toString().take(8) }
        return ScheduledTask(id, title, prompt, dir, hour, minute, repeat, enabled, o.optLong("lastRun", existing?.lastRun ?: 0L), day)
    }

    private fun listSchedules(): Pair<Int, JSONObject> {
        val arr = JSONArray()
        Scheduler.tasks.value.sortedBy { it.hour * 60 + it.minute }.forEach { arr.put(taskJson(it)) }
        return 200 to JSONObject().put("device", deviceJson()).put("schedules", arr)
    }

    private fun upsertSchedule(body: ByteArray): Pair<Int, JSONObject> {
        val o = parseBody(body) ?: return badRequest("invalid json")
        val id = o.optString("id", "").trim()
        val existing = if (id.isNotBlank()) Scheduler.tasks.value.firstOrNull { it.id == id } else null
        val t = try { parseTask(o, existing) } catch (e: Exception) { return badRequest(e.message ?: "invalid task") }
        Scheduler.upsert(Graph.app, t)
        return 200 to JSONObject().put("ok", true).put("task", taskJson(t))
    }

    private fun removeSchedule(body: ByteArray): Pair<Int, JSONObject> {
        val o = parseBody(body) ?: return badRequest("invalid json")
        val id = o.optString("id", "").trim()
        if (id.isBlank()) return badRequest("id is required")
        Scheduler.remove(Graph.app, id)
        return 200 to JSONObject().put("ok", true)
    }
private fun memoryFiles(): JSONObject {
        val out = JSONObject()
        val root = Graph.paths.host("/root/memory")
        if (!root.isDirectory) return out
        val rootCanon = runCatching { root.canonicalPath }.getOrDefault(root.absolutePath)
        var total = 0

        fun inside(f: File): Boolean {
            val canon = runCatching { f.canonicalPath }.getOrNull() ?: return false
            return canon == rootCanon || canon.startsWith(rootCanon + File.separator)
        }

        fun walk(dir: File, prefix: String, depth: Int) {
            if (depth > 3 || total >= MAX_TOTAL) return
            val entries = runCatching { dir.listFiles() }.getOrNull()?.sortedBy { it.name } ?: return
            for (f in entries) {
                if (total >= MAX_TOTAL) return
                val rel = if (prefix.isEmpty()) f.name else "$prefix/${f.name}"
                if (f.isDirectory) {
                    if (depth < 3) walk(f, rel, depth + 1)
                    continue
                }
                if (!f.isFile) continue
                if (rel.split('/').size > 3) continue
                if (!inside(f)) continue
                val len = f.length()
                if (len > MAX_FILE || total + len > MAX_TOTAL) continue
                val bytes = runCatching { f.readBytes() }.getOrNull() ?: continue
                if (bytes.size > MAX_FILE || total + bytes.size > MAX_TOTAL) continue
                if (bytes.any { it == 0.toByte() }) continue
                out.put(rel, String(bytes, Charsets.UTF_8))
                total += bytes.size
            }
        }

        walk(root, "", 1)
        return out
    }

    private fun sanitizeRel(rel: String): String? {
        if (rel.isBlank() || rel.length > 360) return null
        val segs = rel.split('/')
        if (segs.isEmpty() || segs.size > 3) return null
        for (s in segs) {
            if (s.isEmpty() || s == "." || s == "..") return null
            if (s.length > 120) return null
            if (s.contains('\u0000')) return null
        }
        return segs.joinToString("/")
    }

    private fun writeMemory(body: ByteArray): Pair<Int, JSONObject> {
        val o = parseBody(body) ?: return badRequest("invalid json")
        val files = o.optJSONObject("files") ?: return badRequest("files is required")
        val root = Graph.paths.host("/root/memory")
        if (!root.exists()) runCatching { root.mkdirs() }
        val rootCanon = runCatching { root.canonicalPath }.getOrDefault(root.absolutePath)
        var written = 0
        val keys = files.keys()
        while (keys.hasNext()) {
            val rel = keys.next()
            val safe = sanitizeRel(rel) ?: continue
            val text = (files.opt(rel) as? String) ?: continue
            val bytes = text.toByteArray(Charsets.UTF_8)
            if (bytes.size > MAX_FILE) continue
            val target = File(root, safe)
            val canon = runCatching { target.canonicalPath }.getOrNull() ?: continue
            if (canon != rootCanon && !canon.startsWith(rootCanon + File.separator)) continue
            val parent = target.parentFile ?: continue
            runCatching {
                if (!parent.exists()) parent.mkdirs()
                target.writeBytes(bytes)
            }.onSuccess { written++ }
        }
        return 200 to JSONObject().apply {
            put("ok", true)
            put("written", written)
        }
    }
}
