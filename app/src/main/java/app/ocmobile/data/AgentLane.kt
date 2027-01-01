package app.ocmobile.data

import app.ocmobile.Graph
import app.ocmobile.runtime.Egress
import app.ocmobile.runtime.RuntimeController
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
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
    private const val TIMEOUT_SEC = 3600L
    /** One first run plus four retries (5s, 15s, 30s, 60s). */
    private const val MAX_ATTEMPTS = 5
    private val BACKOFF = longArrayOf(5_000, 15_000, 30_000, 60_000)

    data class Outcome(val task: String, val ok: Boolean, val text: String)

    suspend fun runAll(tasks: List<String>, agent: String? = null): List<Outcome> = coroutineScope {
        val list = tasks.map { it.trim() }.filter { it.isNotBlank() }.take(MAX_TASKS)
        list.map { t -> async(Dispatchers.IO) { runOne(t, agent) } }.awaitAll()
    }

    /**
     * Swaps the exit the helper process leaves through: its own lane when the split is on and up (re-raced for a
     * fresh exit), the main route otherwise. False when rotation is off or did not land; the caller then waits
     * and tries again rather than assuming a new IP.
     */
    private suspend fun rotateHelpers(): Boolean {
        if (Graph.prefs.egressPreset == "off" || !Graph.prefs.egressAuto) return false
        val helperLane = Graph.prefs.egressSplitHelpers && Egress.state.value.helperReady
        return runCatching {
            if (helperLane) {
                Egress.setSplitHelpers(true)
                Egress.state.value.helperReady
            } else Egress.rotate("team-helpers")
        }.getOrDefault(false)
    }

    private suspend fun runOne(task: String, agent: String?): Outcome {
        if (Graph.prefs.providerId.isBlank() || Graph.prefs.modelId.isBlank()) {
            return Outcome(task, false, "Pick a model first")
        }
        val a = agent?.trim()?.ifBlank { null } ?: Graph.prefs.agent.ifBlank { "build" }
        val model = "${Graph.prefs.providerId}/${Graph.prefs.modelId}"
        val baseEnv = mapOf(
            "OPENCODE_DISABLE_AUTOUPDATE" to "true",
            "OPENCODE_DISABLE_LSP_DOWNLOAD" to "true",
            "OPENCODE_EXPERIMENTAL_BASH_DEFAULT_TIMEOUT_MS" to "900000",
        )
        var text = ""
        var sid = ""
        var lastRaw = emptyList<String>()
        var lastRc = -1
        for (attempt in 1..MAX_ATTEMPTS) {
            // the server may be restarting or the phone offline: wait for it to run again
            var waited = 0L
            while (Graph.runtime.state.value !is app.ocmobile.runtime.RuntimeState.Running && waited < 30 * 60_000L) {
                delay(2_000)
                waited += 2_000
            }
            val cont = sid.isNotBlank() && attempt > 1
            val prompt = if (cont) "Continue from where you stopped." else task // i18n-ignore
            val argv = buildList {
                add(RuntimeController.OC_BIN); add("run")
                add("--agent"); add(a)
                add("--model"); add(model)
                add("--format"); add("json")
                add("--dir"); add("/root")
                if (cont) { add("--session"); add(sid) }
                add(prompt)
            }
            // asked again each attempt: a helper lane that went down falls back to the main route
            val env = baseEnv + Egress.envForAgents()
            val lines = Collections.synchronizedList(ArrayList<String>())
            val rc = runCatching {
                Graph.runtime.runGuest(argv, cwd = "/root", timeoutSec = TIMEOUT_SEC, extraEnv = env) { line -> lines.add(line) }
            }.getOrElse { -1 }
            val raw = ArrayList<String>()
            synchronized(lines) { raw.addAll(lines) }
            var chunk = ""
            for (line in raw) {
                val t = line.trim()
                if (!t.startsWith("{")) continue
                val o = runCatching { JSONObject(t) }.getOrNull() ?: continue
                if (sid.isBlank()) o.optString("sessionID", "").takeIf { it.isNotBlank() }?.let { sid = it }
                if (o.optString("type") == "text") {
                    o.optJSONObject("part")?.optString("text", "")?.takeIf { it.isNotBlank() }?.let { chunk += it }
                }
            }
            if (sid.isNotBlank()) runCatching { HiddenSessions.add(sid) }
            lastRaw = raw
            lastRc = rc
            if (rc == 0 && chunk.isNotBlank()) return Outcome(task, true, (text + chunk).trim())
            text += chunk
            // limit or dropped connection: rotate the exit the helpers use and go on (same session when known)
            val blob = raw.joinToString("\n") + "\nexit $rc"
            val limit = Limits.isLimit(null, blob)
            val transient = !limit && (rc == -1 || Limits.transient(blob))
            if (attempt < MAX_ATTEMPTS && (limit || transient)) {
                // a used-up allowance needs a fresh exit IP: swap the route these helpers leave through
                // (their own lane when "helpers on a separate IP" is up, the main route otherwise)
                rotateHelpers()
                delay(BACKOFF[(attempt - 1).coerceAtMost(BACKOFF.size - 1)])
                continue
            }
            break
        }
        if (text.isNotBlank()) return Outcome(task, true, text.trim())
        val tail = lastRaw.filter { it.isNotBlank() }.takeLast(6).joinToString("\n").take(600)
        return Outcome(task, false, if (tail.isNotBlank()) tail else "helper failed (exit $lastRc)")
    }
}
