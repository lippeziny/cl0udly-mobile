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
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID

data class RemoteTask(
    val id: String,
    val peerId: String,
    val peerName: String,
    val prompt: String,
    val remoteId: String = "",
    val status: String = "queued", // queued | running | done | error
    val output: String = "",
    val error: String = "",
    val sessionId: String? = null,
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis(),
)

/** Sends tasks to paired phones and follows them until they finish. */
object RemoteTasks {
    private val _tasks = MutableStateFlow<List<RemoteTask>>(emptyList())
    val tasks: StateFlow<List<RemoteTask>> = _tasks
    private val _online = MutableStateFlow<Map<String, Boolean>>(emptyMap())
    val online: StateFlow<Map<String, Boolean>> = _online
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun load() {
        val list = runCatching {
            val arr = JSONArray(Graph.prefs.remoteTasksJson)
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                RemoteTask(
                    id = o.optString("id"),
                    peerId = o.optString("peerId"),
                    peerName = o.optString("peerName"),
                    prompt = o.optString("prompt"),
                    remoteId = o.optString("remoteId"),
                    status = o.optString("status", "error"),
                    output = o.optString("output"),
                    error = o.optString("error"),
                    sessionId = o.optString("sessionId").takeIf { it.isNotBlank() && it != "null" },
                    createdAt = o.optLong("createdAt", 0L),
                    updatedAt = o.optLong("updatedAt", 0L),
                )
            }.filter { it.id.isNotBlank() }
        }.getOrDefault(emptyList())
        // anything still in flight from a previous process can't be followed anymore
        _tasks.value = list.map { if (it.status == "queued" || it.status == "running") it.copy(status = "error", error = "Interrupted") else it }
        save()
    }

    private fun save() {
        val arr = JSONArray()
        _tasks.value.forEach { t ->
            arr.put(JSONObject().apply {
                put("id", t.id); put("peerId", t.peerId); put("peerName", t.peerName); put("prompt", t.prompt)
                put("remoteId", t.remoteId); put("status", t.status); put("output", t.output); put("error", t.error)
                put("sessionId", t.sessionId ?: JSONObject.NULL); put("createdAt", t.createdAt); put("updatedAt", t.updatedAt)
            })
        }
        Graph.prefs.remoteTasksJson = arr.toString()
    }

    fun find(id: String): RemoteTask? = _tasks.value.firstOrNull { it.id == id || it.remoteId == id }

    private fun update(id: String, block: (RemoteTask) -> RemoteTask) {
        val cur = _tasks.value
        val i = cur.indexOfFirst { it.id == id }
        if (i < 0) return
        val next = cur.toMutableList()
        next[i] = block(cur[i]).copy(updatedAt = System.currentTimeMillis())
        _tasks.value = next
        save()
    }

    fun remove(id: String) {
        _tasks.value = _tasks.value.filterNot { it.id == id }
        save()
    }

    fun clearFinished() {
        _tasks.value = _tasks.value.filter { it.status == "queued" || it.status == "running" }
        save()
    }

    private fun localName(): String = Graph.prefs.userName.ifBlank { Build.MODEL ?: "Phone" }

    private fun httpPeer(method: String, peer: Peer, path: String, body: JSONObject? = null, timeoutMs: Int = 15_000): JSONObject {
        var last: IOException? = null
        for (base in peer.allUrls) {
            try {
                val out = http(method, base.trimEnd('/') + path, peer.token, body, timeoutMs)
                if (base != peer.url) PairedPhones.setWorking(peer.id, base)
                return out
            } catch (e: IOException) { last = e }
        }
        throw last ?: IOException("No address for ${peer.label}")
    }

    private fun http(method: String, url: String, token: String, body: JSONObject? = null, timeoutMs: Int = 15_000): JSONObject {
        val conn = URL(url).openConnection() as HttpURLConnection
        try {
            conn.requestMethod = method
            conn.connectTimeout = timeoutMs
            conn.readTimeout = timeoutMs
            conn.setRequestProperty("Authorization", "Bearer $token")
            conn.setRequestProperty("Accept", "application/json")
            if (body != null) {
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/json")
                conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
            if (code !in 200..299) throw IOException("Phone answered $code: ${text.take(240)}")
            return JSONObject(text)
        } finally {
            conn.disconnect()
        }
    }

    suspend fun checkPair(url: String, token: String): Boolean = withContext(Dispatchers.IO) {
        runCatching { http("GET", url.trimEnd('/') + "/clx/info", token, timeoutMs = 3_000); true }.getOrDefault(false)
    }

    /** Refreshes online state for every paired phone (called by the UI while it is visible). */
    suspend fun refreshOnline() {
        val peers = PairedPhones.peers.value
        val map = HashMap<String, Boolean>()
        withContext(Dispatchers.IO) {
            coroutineScope {
                peers.map { p ->
                    async {
                        var ok = false
                        for (u in p.allUrls) {
                            val info = runCatching { http("GET", u.trimEnd('/') + "/clx/info", p.token, timeoutMs = 3_500) }.getOrNull()
                            if (info != null && info.optString("name").isNotBlank()) {
                                ok = true
                                PairedPhones.setWorking(p.id, u)
                                info.optJSONArray("urls")?.let { arr ->
                                    val list = (0 until arr.length()).mapNotNull { i -> arr.optString(i).takeIf { it.isNotBlank() } }
                                    if (list.isNotEmpty()) PairedPhones.mergeUrls(p.id, list)
                                }
                                break
                            }
                        }
                        if (ok) PairedPhones.touch(p.id)
                        p.id to ok
                    }
                }.awaitAll().forEach { map[it.first] = it.second }
            }
        }
        _online.value = map
    }

    /** Sends [prompt] to [peer], returning the local task immediately; polling continues in the background. */
    suspend fun send(peer: Peer, prompt: String, agent: String? = null, directory: String? = null): RemoteTask {
        val localId = "r" + System.currentTimeMillis().toString(36) + UUID.randomUUID().toString().take(6)
        val created = RemoteTask(id = localId, peerId = peer.id, peerName = peer.name, prompt = prompt)
        _tasks.value = listOf(created) + _tasks.value
        save()
        try {
            val body = JSONObject().apply {
                put("id", localId)
                put("prompt", prompt)
                put("sender", localName())
                if (!agent.isNullOrBlank()) put("agent", agent)
                if (!directory.isNullOrBlank()) put("directory", directory)
            }
            val res = withContext(Dispatchers.IO) { httpPeer("POST", peer, "/clx/task", body, timeoutMs = 20_000) }
            val remoteId = res.optString("id").ifBlank { localId }
            val sessionId = res.optString("sessionId").takeIf { it.isNotBlank() && it != "null" }
            val status = res.optString("status", "running").let { if (it == "queued") "running" else it }
            update(localId) { it.copy(remoteId = remoteId, sessionId = sessionId, status = status) }
            _online.value = _online.value + (peer.id to true)
            PairedPhones.touch(peer.id)
            scope.launch { poll(localId) }
        } catch (e: Exception) {
            val msg = e.message?.takeIf { it.isNotBlank() } ?: e.toString()
            update(localId) { it.copy(status = "error", error = msg) }
            _online.value = _online.value + (peer.id to false)
        }
        return find(localId) ?: created
    }

    private suspend fun poll(localId: String) {
        val deadline = System.currentTimeMillis() + 30 * 60_000L
        while (System.currentTimeMillis() < deadline) {
            delay(2_000)
            val cur = find(localId) ?: return
            if (cur.status == "done" || cur.status == "error") return
            val peer = PairedPhones.peers.value.firstOrNull { it.id == cur.peerId } ?: return
            if (cur.remoteId.isBlank()) return
            try {
                val j = httpPeer("GET", peer, "/clx/task/" + cur.remoteId, timeoutMs = 10_000)
                val st = j.optString("status", "running")
                val out = j.optString("output")
                val err = j.optString("error")
                val sid = j.optString("sessionId").takeIf { it.isNotBlank() && it != "null" }
                if (st == "done" || st == "error") {
                    update(localId) { it.copy(status = st, output = out, error = err, sessionId = sid ?: it.sessionId) }
                    PairedPhones.touch(peer.id)
                    PhoneBridge.notify(
                        if (st == "done") "Remote task finished" else "Remote task failed",
                        (if (st == "done") out else err.ifBlank { out }).take(180),
                        ("remote-" + localId).hashCode(),
                    )
                    return
                }
                if (st != cur.status || out != cur.output) update(localId) { it.copy(status = st, output = out) }
                if (st == "running") _online.value = _online.value + (peer.id to true)
            } catch (_: Exception) {
                // transient: keep following until the deadline
            }
        }
        val cur = find(localId)
        if (cur != null && cur.status != "done" && cur.status != "error") {
            update(localId) { it.copy(status = "error", error = "Timed out waiting for the phone") }
        }
    }

    /** Sends and waits up to [maxMs] for the answer (the agent tool's default). */
    suspend fun sendAndWait(peer: Peer, prompt: String, maxMs: Long = 90_000, agent: String? = null, directory: String? = null): RemoteTask {
        val t = send(peer, prompt, agent, directory)
        if (t.status == "done" || t.status == "error") return t
        withTimeoutOrNull(maxMs) {
            _tasks.first { list -> list.firstOrNull { it.id == t.id }?.let { it.status == "done" || it.status == "error" } == true }
        }
        return find(t.id) ?: t
    }
}
