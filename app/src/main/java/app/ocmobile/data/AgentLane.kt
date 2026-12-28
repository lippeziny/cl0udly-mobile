package app.ocmobile.data

import app.ocmobile.Graph
import app.ocmobile.runtime.Egress
import app.ocmobile.runtime.RuntimeController
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.util.Collections

/**
 * Team helpers on this phone's own exit lane: each task runs in its own `opencode run` child process
 * (same Ubuntu, same config/auth) with HTTP_PROXY pointing at the helpers front
 * (Egress.HELPER_FRONT_PORT) when "Helpers on a separate IP" is on, and at the chat route otherwise.
 * Child sessions are hidden from the chat list.
 */
object AgentLane {
    const val MAX_TASKS = 5
    private const val TIMEOUT_SEC = 900L

    data class Outcome(val task: String, val ok: Boolean, val text: String)

    suspend fun runAll(tasks: List<String>, agent: String? = null): List<Outcome> = coroutineScope {
        val list = tasks.map { it.trim() }.filter { it.isNotBlank() }.take(MAX_TASKS)
        list.map { t -> async(Dispatchers.IO) { runOne(t, agent) } }.awaitAll()
    }

    private suspend fun runOne(task: String, agent: String?): Outcome {
        if (Graph.prefs.providerId.isBlank() || Graph.prefs.modelId.isBlank()) {
            return Outcome(task, false, "Pick a model first")
        }
        val a = agent?.trim()?.ifBlank { null } ?: Graph.prefs.agent.ifBlank { "build" }
        val model = "${Graph.prefs.providerId}/${Graph.prefs.modelId}"
        val env = mapOf(
            "OPENCODE_DISABLE_AUTOUPDATE" to "true",
            "OPENCODE_DISABLE_LSP_DOWNLOAD" to "true",
            "OPENCODE_EXPERIMENTAL_BASH_DEFAULT_TIMEOUT_MS" to "900000",
        ) + Egress.envForAgents()
        val argv = listOf(
            RuntimeController.OC_BIN, "run",
            "--agent", a,
            "--model", model,
            "--format", "json",
            "--dir", "/root",
            task,
        )
        val lines = Collections.synchronizedList(ArrayList<String>())
        val rc = runCatching {
            Graph.runtime.runGuest(argv, cwd = "/root", timeoutSec = TIMEOUT_SEC, extraEnv = env) { line -> lines.add(line) }
        }.getOrElse { -1 }
        var text = ""
        var sid = ""
        val raw = ArrayList<String>()
        synchronized(lines) { raw.addAll(lines) }
        for (line in raw) {
            val t = line.trim()
            if (!t.startsWith("{")) continue
            val o = runCatching { JSONObject(t) }.getOrNull() ?: continue
            if (sid.isBlank()) o.optString("sessionID", "").takeIf { it.isNotBlank() }?.let { sid = it }
            if (o.optString("type") == "text") {
                o.optJSONObject("part")?.optString("text", "")?.takeIf { it.isNotBlank() }?.let { text += it }
            }
        }
        if (sid.isNotBlank()) runCatching { HiddenSessions.add(sid) }
        if (text.isNotBlank()) return Outcome(task, true, text.trim())
        val tail = raw.filter { it.isNotBlank() }.takeLast(6).joinToString("\n").take(600)
        return Outcome(task, false, if (tail.isNotBlank()) tail else "helper failed (exit $rc)")
    }
}
