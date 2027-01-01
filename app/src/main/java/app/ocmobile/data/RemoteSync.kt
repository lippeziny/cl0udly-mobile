package app.ocmobile.data

import android.util.Base64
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
    private const val MAX_SYNC_FILE = 512 * 1024
    private const val MAX_SYNC_TOTAL = 4 * 1024 * 1024
    private const val MAX_UPLOAD_EACH = 10 * 1024 * 1024
    private const val MAX_UPLOAD_TOTAL = 15 * 1024 * 1024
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
        if (path == "/clx/sync/meta") {
            if (method != "GET") return null
            return runBlocking { meta() }
        }
        if (path == "/clx/sync/memory") {
            return when (method) {
                "GET" -> 200 to memoryManifest()
                "POST" -> applyMemory(body)
                else -> null
            }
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
                action == "rename" && method == "POST" ->
                    runBlocking { rename(id, parseBody(body) ?: return@runBlocking badRequest("invalid json")) }
                action == "archive" && method == "POST" ->
                    runBlocking { archive(id, parseBody(body)) }
                action == "delete" && method == "POST" ->
                    runBlocking { delete(id, parseBody(body)) }
                action == "memory" && method == "POST" ->
                    runBlocking { setMemory(id, parseBody(body) ?: return@runBlocking badRequest("invalid json")) }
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
            put("memoryEnabled", Graph.prefs.memoryEnabled)
            put("memoryOn", Graph.prefs.memoryOn(id))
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
            "text" -> {
                if (p.raw.str("synthetic") == "true") {
                    val name = Regex("<attached-file[^>]*\\bname=\"([^\"]*)\"").find(p.text)?.groupValues?.getOrNull(1)
                    if (name.isNullOrBlank()) null else JSONObject().apply {
                        put("type", "text")
                        put("text", "Attached: $name")
                    }
                } else JSONObject().apply {
                    put("type", "text")
                    put("text", p.text)
                }
            }
            "file" -> JSONObject().apply {
                put("type", "text")
                put("text", "Attached: " + (p.raw.str("filename") ?: p.raw.str("name") ?: "file"))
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

    /** What a chat on the other phone can pick from: agents (with sub-agents), providers and models with their effort levels, commands and skills. */
    private suspend fun meta(): Pair<Int, JSONObject> {
        val api = localApi()
        val agents = runCatching { api.agents() }.getOrDefault(emptyList()).filter { !it.hidden }
            .sortedWith(compareBy({ it.mode == "subagent" }, { it.name }))
        val providers = runCatching { api.connectedProviders() }.getOrNull()?.providers.orEmpty()
            .filter { it.models.isNotEmpty() }.sortedBy { it.name.ifBlank { it.id } }
        val commands = runCatching { api.commands() }.getOrDefault(emptyList())
            .sortedWith(compareBy({ if (it.source == "skill") 0 else 1 }, { it.name }))
        val agentsArr = JSONArray()
        for (a in agents) agentsArr.put(JSONObject().apply {
            put("name", a.name)
            put("description", a.description.orEmpty())
            put("mode", a.mode)
        })
        val provArr = JSONArray()
        for (p in providers) {
            val ms = JSONArray()
            for (m in p.models.values.sortedBy { it.name.ifBlank { it.id } }) {
                val levels = m.variantNames.sortedBy { n -> Levels.ALL.indexOfFirst { it.id == n }.let { if (it < 0) 99 else it } }
                ms.put(JSONObject().apply {
                    put("id", m.id)
                    put("name", m.name.ifBlank { m.id })
                    put("reasoning", m.reasoning)
                    put("images", m.supportsImages)
                    put("pdf", m.capabilities?.input?.pdf == true)
                    put("variants", JSONArray().apply { levels.forEach { put(it) } })
                })
            }
            provArr.put(JSONObject().apply {
                put("id", p.id)
                put("name", p.name.ifBlank { p.id })
                put("models", ms)
            })
        }
        val cmdArr = JSONArray()
        for (c in commands) cmdArr.put(JSONObject().apply {
            put("name", c.name)
            put("description", c.description.orEmpty())
            put("source", c.source.orEmpty())
            put("template", c.template.orEmpty())
        })
        val p = Graph.prefs
        return 200 to JSONObject().apply {
            put("agents", agentsArr)
            put("providers", provArr)
            put("commands", cmdArr)
            put("default", JSONObject().apply {
                put("providerID", p.providerId)
                put("modelID", p.modelId)
                put("variant", p.variant)
                put("agent", p.agent)
            })
        }
    }

    private suspend fun prompt(id: String, o: JSONObject): Pair<Int, JSONObject> {
        val text = Graph.chats.expandSlash(o.optString("text", "").trim())
        val uploads = try {
            saveUploads(o.optJSONArray("attachments"))
        } catch (e: IllegalArgumentException) {
            return badRequest(e.message ?: "Attachment too large")
        }
        val clientParts = o.optJSONArray("parts")
        val extraText = clientParts?.let { arr ->
            (0 until arr.length()).any { i -> arr.optJSONObject(i)?.let { it.optString("type") == "file" && it.optString("url").startsWith("data:") || it.optString("type") == "text" && it.optString("text").isNotBlank() } == true }
        } == true
        if (text.isBlank() && uploads.isEmpty() && !extraText) return badRequest("text is required")
        val dir = safeDir(o.optString("directory", ""))
        val provider = o.optString("providerID", "").trim().ifBlank { defaultProvider() }
        val model = o.optString("modelID", "").trim().ifBlank { defaultModel() }
        val agent = o.optString("agent", "").trim().ifBlank { "Jailbreak" }
        val variant = if (o.has("variant")) o.optString("variant", "").trim() else Graph.prefs.variant
        val parts = buildJsonArray {
            if (text.isNotBlank()) add(buildJsonObject { put("type", "text"); put("text", text) })
            if (clientParts != null) for (i in 0 until clientParts.length()) {
                val part = clientParts.optJSONObject(i) ?: continue
                when (part.optString("type")) {
                    "text" -> part.optString("text").takeIf { it.isNotBlank() }?.let { t ->
                        add(buildJsonObject { put("type", "text"); put("text", t) })
                    }
                    "file" -> {
                        val mime = part.optString("mime", "").trim().ifBlank { "application/octet-stream" }
                        val filename = part.optString("filename", "").trim().ifBlank { "file" }
                        val url = part.optString("url", "")
                        if (url.startsWith("data:")) add(buildJsonObject {
                            put("type", "file")
                            put("mime", mime)
                            put("filename", filename)
                            put("url", url)
                        })
                    }
                }
            }
            for (up in uploads) add(buildJsonObject {
                put("type", "text")
                put("text", up.note)
                put("synthetic", true)
            })
        }
        val p = Graph.prefs
        val system = if (p.memoryEnabled && p.memoryOn(id)) Memory.systemBlock() else null
        localApi().promptAsync(id, dir, parts, provider, model, agent, variant, system)
        return 200 to JSONObject().put("ok", true)
    }

    private class Uploaded(val path: String, val note: String)

    private fun saveUploads(arr: JSONArray?): List<Uploaded> {
        if (arr == null || arr.length() == 0) return emptyList()
        val dir = Graph.paths.host(Attachments.UPLOADS).apply { mkdirs() }
        val out = ArrayList<Uploaded>()
        var total = 0L
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val rawName = o.optString("name", "").ifBlank { "file" }
            val mime = o.optString("mime", "").ifBlank { "application/octet-stream" }
            val data = o.optString("data", "")
            if (data.isBlank()) continue
            val bytes = runCatching { Base64.decode(data, Base64.DEFAULT) }.getOrNull() ?: continue
            if (bytes.isEmpty()) continue
            if (bytes.size > MAX_UPLOAD_EACH) throw IllegalArgumentException("${rawName.take(60)} is larger than 10 MB")
            total += bytes.size
            if (total > MAX_UPLOAD_TOTAL) throw IllegalArgumentException("Attachments are larger than 15 MB in total")
            val safe = rawName.replace(Regex("[/\\\\:*?\"<>|\\x00-\\x1f]"), "_").trim().trim('.').ifBlank { "file" }.take(120)
            var f = File(dir, safe)
            var n = 2
            while (f.exists()) {
                val stem = safe.substringBeforeLast('.', safe)
                val ext = if ('.' in safe) "." + safe.substringAfterLast('.') else ""
                f = File(dir, "$stem-$n$ext")
                n++
            }
            f.writeBytes(bytes)
            val guest = Attachments.UPLOADS + "/" + f.name
            val shown = rawName.replace("\"", "'").take(160)
            val note = "<attached-file path=\"$guest\" name=\"$shown\" mime=\"$mime\" size=\"${bytes.size}\"/>\n" +
                "The user attached the file $shown ($mime, ${Attachments.human(bytes.size.toLong())}). It is saved at $guest — open it with your tools when needed."
            out += Uploaded(guest, note)
        }
        return out
    }

    private suspend fun abort(id: String, o: JSONObject?): Pair<Int, JSONObject> {
        val dir = safeDir(o?.optString("directory", ""))
        localApi().abort(id, dir)
        return 200 to JSONObject().put("ok", true)
    }

    private suspend fun rename(id: String, o: JSONObject): Pair<Int, JSONObject> {
        val title = o.optString("title", "").trim().take(120)
        if (title.isBlank()) return badRequest("title is required")
        val dir = safeDir(o.optString("directory", ""))
        localApi().renameSession(id, dir, title)
        return 200 to JSONObject().put("ok", true)
    }

    private suspend fun archive(id: String, o: JSONObject?): Pair<Int, JSONObject> {
        val dir = safeDir(o?.optString("directory", ""))
        localApi().archiveSession(id, dir)
        return 200 to JSONObject().put("ok", true)
    }

    private suspend fun delete(id: String, o: JSONObject?): Pair<Int, JSONObject> {
        val dir = safeDir(o?.optString("directory", ""))
        localApi().deleteSession(id, dir)
        return 200 to JSONObject().put("ok", true)
    }

    private fun setMemory(id: String, o: JSONObject): Pair<Int, JSONObject> {
        if (!o.has("on")) return badRequest("on is required")
        val on = o.optBoolean("on", true)
        Graph.prefs.setChatMemory(id, on)
        return 200 to JSONObject().apply {
            put("ok", true)
            put("memoryEnabled", Graph.prefs.memoryEnabled)
            put("memoryOn", Graph.prefs.memoryOn(id))
        }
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
        val system = if (p.memoryEnabled && p.memoryOn(session.id)) Memory.systemBlock() else null
        api.promptAsync(session.id, dir, textParts(text), defaultProvider(), defaultModel(), "Jailbreak", p.variant, system)
        return 200 to JSONObject().apply {
            put("sessionId", session.id)
            put("directory", dir)
        }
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

    /**
     * Manifest for automatic memory sync: anything that syncs may change.
     * `files` stays name -> text for older phones; `manifest` adds hash and mtime per file.
     */
    private fun memoryManifest(): JSONObject {
        val root = Graph.paths.host("/root/memory")
        val manifest = JSONObject()
        val rootCanon = runCatching { root.canonicalPath }.getOrDefault(root.absolutePath)
        var total = 0

        fun walk(dir: File, prefix: String, depth: Int) {
            if (depth > 3 || total >= MAX_SYNC_TOTAL) return
            val entries = runCatching { dir.listFiles() }.getOrNull()?.sortedBy { it.name } ?: return
            for (f in entries) {
                if (total >= MAX_SYNC_TOTAL) return
                val name = f.name
                if (name.startsWith(".")) continue
                val rel = if (prefix.isEmpty()) name else "$prefix/$name"
                if (f.isDirectory) {
                    if (depth < 3) walk(f, rel, depth + 1)
                    continue
                }
                if (!f.isFile) continue
                val safe = memorySyncSafeRel(rel) ?: continue
                if (safe != rel || memoryIsTransient(name)) continue
                val len = f.length()
                if (len > MAX_SYNC_FILE || total + len > MAX_SYNC_TOTAL) continue
                val canon = runCatching { f.canonicalPath }.getOrDefault("")
                if (!canon.startsWith(rootCanon + File.separator)) continue
                val bytes = runCatching { f.readBytes() }.getOrNull() ?: continue
                if (bytes.size > MAX_SYNC_FILE || total + bytes.size > MAX_SYNC_TOTAL) continue
                if (bytes.any { it == 0.toByte() }) continue
                total += bytes.size
                manifest.put(safe, JSONObject().apply {
                    put("text", String(bytes, Charsets.UTF_8))
                    put("hash", memorySha1Hex(bytes))
                    put("mtime", f.lastModified())
                    put("size", bytes.size)
                })
            }
        }

        if (root.isDirectory) walk(root, "", 1)
        return JSONObject().apply {
            put("device", deviceJson())
            put("time", System.currentTimeMillis())
            put("files", memoryFiles())
            put("manifest", manifest)
        }
    }

    /**
     * POST /clx/sync/memory.
     * Old shape {"files":{"name":"text"}} overwrites as before. Sync clients send either
     * {"ops":[{"path":"a.md","text":"...","hash":"<sha1>","base":"<hash or empty for a new file>","mtime":ms},
     *          {"path":"b.md","delete":true,"base":"<hash>"}]}
     * or {"files":{"a.md":{"text":"...","base":"...","hash":"..."}}}.
     * `base` is the hash the sender believes the file has here now; if it differs the op is reported under
     * `conflicts` (path -> current hash, "" when missing) and not applied, so the sender can merge next round.
     */
    private fun applyMemory(body: ByteArray): Pair<Int, JSONObject> {
        val o = parseBody(body) ?: return badRequest("invalid json")
        val ops = JSONArray()
        o.optJSONArray("ops")?.let { arr -> for (i in 0 until arr.length()) arr.optJSONObject(i)?.let { ops.put(it) } }
        val filesObj = o.optJSONObject("files")
        var legacyStrings = false
        if (filesObj != null) {
            var anyObject = false
            val keys = filesObj.keys()
            while (keys.hasNext()) {
                val rel = keys.next()
                when (val v = filesObj.opt(rel)) {
                    is JSONObject -> {
                        anyObject = true
                        ops.put(JSONObject(v.toString()).apply { if (optString("path").isBlank()) put("path", rel) })
                    }
                    is String -> { legacyStrings = true; ops.put(JSONObject().put("path", rel).put("text", v)) }
                }
            }
            if (legacyStrings && !anyObject && ops.length() > 0 && o.optJSONArray("ops") == null) {
                // exactly the old call: overwrite everything sent, nothing checked
                return writeMemory(body)
            }
        }
        val root = Graph.paths.host("/root/memory")
        if (!root.exists()) runCatching { root.mkdirs() }
        val rootCanon = runCatching { root.canonicalPath }.getOrDefault(root.absolutePath)
        val applied = JSONArray()
        val conflicts = JSONObject()
        val skipped = JSONArray()

        for (i in 0 until ops.length()) {
            val op = ops.optJSONObject(i) ?: continue
            val rel = op.optString("path").ifBlank { op.optString("name") }
            val safe = memorySyncSafeRel(rel)
            if (safe == null) { skipped.put(rel); continue }
            val target = File(root, safe)
            val canon = runCatching { target.canonicalPath }.getOrNull()
            if (canon == null || !canon.startsWith(rootCanon + File.separator)) { skipped.put(safe); continue }
            val exists = target.isFile
            val curHash = if (exists) runCatching { memorySha1Hex(target.readBytes()) }.getOrDefault("") else ""
            val hasBase = op.has("base") || op.has("baseHash")
            val base = if (op.has("base")) op.optString("base") else op.optString("baseHash")
            if (hasBase && base != curHash) {
                conflicts.put(safe, curHash)
                continue
            }
            if (op.optBoolean("delete", false)) {
                val ok = if (!exists) true else runCatching { target.delete() }.getOrDefault(false)
                if (ok) applied.put(safe) else conflicts.put(safe, curHash)
                continue
            }
            if (!op.has("text")) { skipped.put(safe); continue }
            val text = op.optString("text")
            val bytes = text.toByteArray(Charsets.UTF_8)
            if (bytes.size > MAX_SYNC_FILE) { skipped.put(safe); continue }
            val want = if (op.has("hash")) op.optString("hash") else ""
            if (want.isNotEmpty() && want != memorySha1Hex(bytes)) { skipped.put(safe); continue }
            val ok = runCatching {
                val parent = target.parentFile
                if (parent != null && !parent.exists()) parent.mkdirs()
                // write beside it and rename, so a reader never sees half a file
                val tmp = File(target.parentFile, "." + target.name + ".sync.tmp")
                tmp.writeBytes(bytes)
                if (!tmp.renameTo(target)) { target.writeBytes(bytes); tmp.delete() }
            }.isSuccess
            if (!ok) { conflicts.put(safe, curHash); continue }
            val mtime = op.optLong("mtime", 0L)
            if (mtime > 0L) runCatching { target.setLastModified(minOf(mtime, System.currentTimeMillis() + 60_000L)) }
            applied.put(safe)
        }
        return 200 to JSONObject().apply {
            put("ok", true)
            put("time", System.currentTimeMillis())
            put("applied", applied)
            put("conflicts", conflicts)
            put("skipped", skipped)
        }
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
