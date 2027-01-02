package app.ocmobile.data

import app.ocmobile.Graph
import app.ocmobile.api.OpenCodeApi
import app.ocmobile.runtime.Egress
import app.ocmobile.runtime.RuntimeState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Log doctor: reads the last crash and WARP/egress failures, asks the current model for a possible
 * cause and fix, and can open a GitHub issue with everything attached. In the background it reports
 * a new crash or WARP failure once, without asking.
 */
object LogDoctor {
    sealed interface State {
        data object Idle : State
        data class Working(val step: String) : State
        data class Done(val title: String, val url: String, val cause: String, val fix: String) : State
        data class Failed(val message: String) : State
    }

    private val _state = MutableStateFlow<State>(State.Idle)
    val state: StateFlow<State> = _state.asStateFlow()

    private val _auto = MutableStateFlow("")
    /** Short status line for the background checks. */
    val auto: StateFlow<String> = _auto.asStateFlow()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val started = AtomicBoolean(false)
    private val autoGate = AtomicBoolean(false)
    private val workMutex = Mutex()
    private val http = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .build()
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    @Volatile private var lastModelUsed = false

    private val warpRe = Regex("(?i)warp|egress|route|proxy|tor|cloudflare|tunnel|handshake|timed out")
    private val warpFailRe = Regex("(?i)(warp|egress|proxy|tor|cloudflare|tunnel|handshake)[^\\n]{0,120}(fail|error|timed out|timeout|refused|unreachable|429|503|502)")

    /** At most one automatic report per window, even when the failure fingerprint keeps changing. */
    private const val AUTO_COOLDOWN_MS = 6 * 60 * 60 * 1000L

    /** Starts the background loop once: a check 15 s after launch, then every 60 s. */
    fun start() {
        if (!started.compareAndSet(false, true)) return
        scope.launch {
            delay(15_000)
            runCatching { sweepOldReports() }
            runCatching { autoCheck() }
            while (true) {
                delay(60_000)
                runCatching { sweepOldReports() }
                runCatching { autoCheck() }
            }
        }
    }

    /**
     * Old builds opened a visible "Log report" chat for every automatic check, one per minute while the
     * route was down. Hide them at once and delete them in the background so they leave the chat list.
     */
    suspend fun sweepOldReports() {
        if (Graph.devices.isRemote || !BugReport.chatAvailable) return
        if (Graph.runtime.state.value !is RuntimeState.Running) return
        val api = OpenCodeApi(Graph.prefs, "http://127.0.0.1:${Graph.prefs.serverPort}", Graph.prefs.serverPassword)
        val old = runCatching { api.listSessions(directory = BugReport.CHAT_DIR, limit = 1000, roots = true) }
            .getOrDefault(emptyList())
            .filter { it.title == "Log report" } // i18n-ignore
        if (old.isEmpty()) return
        for (s in old) HiddenSessions.add(s.id)
        runCatching { Graph.chats.refreshSessions() }
        // A bounded batch per tick keeps a slow or half-up server from blocking the background loop.
        for (s in old.take(200)) runCatching { withTimeoutOrNull(3000) { api.deleteSession(s.id, BugReport.CHAT_DIR) } }
        runCatching { Graph.chats.refreshSessions() }
    }

    /** Full cleaned markdown report/context. */
    fun evidence(what: String = ""): String {
        val eg = Egress.state.value
        val sb = StringBuilder()
        sb.append("**Device**\n\n```\n").append(BugReport.deviceInfo()).append("\n```\n")
        val crash = BugReport.crashText()
        if (!crash.isNullOrBlank()) {
            val lines = BugReport.cleanLines(crash.lines()).joinToString("\n").take(6000)
            sb.append("\n**Crash**\n\n```\n").append(lines).append("\n```\n")
        }
        val egLine = "preset=${eg.preset}, phase=${eg.phase}, warp=${eg.warp}, ip=${eg.ip}, loc=${eg.loc}, backend=${eg.backend}, clean=${eg.clean}, attempt=${eg.attempt}/${eg.maxAttempts}, message=${eg.message}"
        sb.append("\n**WARP / Egress**\n\n```\n")
        sb.append(BugReport.cleanLines(listOf(egLine)).joinToString("\n")).append("\n```\n")
        val rawLog = runCatching { Graph.runtime.log.value }.getOrDefault(emptyList())
        val warpLines = BugReport.cleanLines(rawLog).filter { warpRe.containsMatchIn(it) }.takeLast(80)
        if (warpLines.isNotEmpty()) sb.append("\n```\n").append(warpLines.joinToString("\n")).append("\n```\n")
        val tail = BugReport.logTail(120)
        if (tail.isNotEmpty()) sb.append("\n**Server log (last lines)**\n\n```\n").append(tail.joinToString("\n")).append("\n```\n")
        val w = BugReport.cleanLines(listOf(what.trim())).joinToString("\n").trim()
        if (w.isNotEmpty()) sb.append("\n**What happened**\n\n").append(w).append("\n")
        return sb.toString().take(16_000)
    }

    private fun failureDetected(): Boolean {
        val eg = Egress.state.value
        if (!BugReport.crashText().isNullOrBlank()) return true
        if (eg.phase == "error") return true
        if (eg.preset.isNotBlank() && eg.preset != "off" && eg.clean == false) return true
        return runCatching { Graph.runtime.log.value.takeLast(200) }.getOrDefault(emptyList()).any { warpFailRe.containsMatchIn(it) }
    }

    private fun fingerprint(): String {
        val eg = Egress.state.value
        val crashLine = BugReport.lastCrashLines()?.firstOrNull().orEmpty()
        // Only stable facts: the volatile display message (and the ever-growing log) used to change the
        // fingerprint while the same failure was still going on, which made the check report it again.
        val raw = "$crashLine|${eg.preset}/${eg.phase}/${eg.warp}|${if (eg.clean == false) "limit" else ""}"
        return MessageDigest.getInstance("SHA-256").digest(raw.toByteArray())
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }

    /** Background issue on a new crash or WARP failure. Never touches [state]. */
    suspend fun autoCheck() {
        if (!runCatching { Graph.prefs.logAutoIssue }.getOrDefault(false)) return
        if (Graph.runtime.state.value !is RuntimeState.Running) return
        if (Egress.state.value.busy) return
        if (!failureDetected()) return
        if (!autoGate.compareAndSet(false, true)) return
        try {
            val fp = fingerprint()
            if (fp == Graph.prefs.logLastFingerprint) return
            if (Graph.prefs.logIssueToken.isBlank() && Graph.prefs.githubLogin.isBlank()) {
                val line = "Sign in to GitHub to report automatically"
                if (_auto.value != line) _auto.value = line
                return
            }
            val now = System.currentTimeMillis()
            val last = Graph.prefs.logLastAutoAt
            if (last > 0 && now - last < AUTO_COOLDOWN_MS) return
            // Mark the attempt before sending: a failed issue (rate limit, network down because the exit
            // is exactly what failed) must not send the same report every minute.
            Graph.prefs.logLastFingerprint = fp
            Graph.prefs.logLastAutoAt = now
            _auto.value = "reporting…"
            val what = "Crash or WARP failure seen automatically"
            val ev = evidence()
            // No model call here: this check runs exactly when the server or the route is failing, and
            // asking a model through that route opened a visible "Log report" chat per minute forever.
            val title = fallbackTitle().take(120)
            val cause = fallbackCause()
            val url = submit(title, issueBody(what, title, cause, "", ev))
            Graph.prefs.logLastIssueUrl = url
            _auto.value = "Reported automatically: $url"
        } catch (e: Exception) {
            _auto.value = "Auto report failed: ${e.message ?: e.javaClass.simpleName}"
        } finally {
            autoGate.set(false)
        }
    }

    /** User tap: collect, analyze and submit. Updates [state] and returns the result. */
    suspend fun analyzeAndSend(what: String = ""): State {
        workMutex.lock()
        try {
            _state.value = State.Working("Collecting logs")
            val ev = evidence()
            val provider = Graph.prefs.providerId.ifBlank { "opencode" }
            val model = Graph.prefs.modelId.ifBlank { "deepseek-v4.1-flash-free" }
            _state.value = State.Working("Analyzing with $provider/$model")
            val (title, cause, fix) = analyzeEvidence(what, ev)
            _state.value = State.Working("Opening issue on GitHub")
            val url = submit(title, issueBody(what, title, cause, fix, ev))
            runCatching { Graph.prefs.logLastFingerprint = fingerprint() }
            Graph.prefs.logLastIssueUrl = url
            val done = State.Done(title, url, cause, fix)
            _state.value = done
            return done
        } catch (e: Exception) {
            val failed = State.Failed(e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName)
            _state.value = failed
            return failed
        } finally {
            workMutex.unlock()
        }
    }

    /** Title, possible cause, possible fix. Uses the current model when possible; never throws. */
    suspend fun analyze(what: String): Triple<String, String, String> = analyzeEvidence(what, evidence())

    private suspend fun analyzeEvidence(what: String, ev: String): Triple<String, String, String> {
        lastModelUsed = false
        val provider = Graph.prefs.providerId.ifBlank { "opencode" }
        val model = Graph.prefs.modelId.ifBlank { "deepseek-v4.1-flash-free" }
        val w = what.trim()
        val prompt = buildString {
            append("You are diagnosing a bug in the Cl0udly Android app, using the cleaned evidence below.\n")
            append("Reply with ONLY strict JSON, no markdown fences and no text before or after:\n")
            append("{\"title\": \"short issue title under 70 characters\", \"cause\": \"possible cause in plain English, concise and technical\", \"fix\": \"possible fix or next step\"}\n")
            if (w.isNotEmpty()) append("\nWhat happened: ").append(w).append("\n")
            append("\nEvidence:\n").append(ev)
        }
        val modelText = runCatching { askModel(provider, model, prompt) }.getOrNull()?.trim().orEmpty()
        if (modelText.isNotEmpty()) {
            val parsed = parseAnswer(modelText)
            lastModelUsed = true
            if (parsed != null) {
                return Triple(parsed.first.ifBlank { fallbackTitle() }.take(120), parsed.second.ifBlank { fallbackCause() }, parsed.third)
            }
            return Triple(fallbackTitle(), modelText.take(1500), "")
        }
        return Triple(fallbackTitle(), fallbackCause(), "")
    }

    private suspend fun askModel(provider: String, model: String, prompt: String): String {
        if (Graph.runtime.state.value !is RuntimeState.Running) return ""
        if (Graph.devices.isRemote || !BugReport.chatAvailable) return ""
        // The route is exactly what failed: asking through it would only hang until the deadline.
        val eg = Egress.state.value
        if (eg.preset != "off" && (eg.busy || eg.phase == "error")) return ""
        Graph.paths.host(BugReport.CHAT_DIR).apply { mkdirs() }
        val api = OpenCodeApi(Graph.prefs, "http://127.0.0.1:${Graph.prefs.serverPort}", Graph.prefs.serverPassword)
        val session = runCatching { api.createSession(BugReport.CHAT_DIR, title = "Log report") }.getOrNull() ?: return ""
        val sid = session.id
        // A temporary session: never let it surface in the chat list, and remove it when the answer is in.
        HiddenSessions.add(sid)
        try {
            val parts = buildJsonArray {
                add(buildJsonObject {
                    put("type", "text")
                    put("text", prompt)
                })
            }
            runCatching { api.promptAsync(sid, BugReport.CHAT_DIR, parts, provider, model, "Jailbreak", Graph.prefs.variant, null) }
                .getOrElse { return "" }
            val started = System.currentTimeMillis()
            val deadline = started + 120_000L
            var sawBusy = false
            var text = ""
            while (System.currentTimeMillis() < deadline) {
                delay(1500)
                val st = runCatching { api.statuses(BugReport.CHAT_DIR) }.getOrNull().orEmpty()
                val busy = st.containsKey(sid)
                if (busy) sawBusy = true
                val msgs = runCatching { api.messages(sid, BugReport.CHAT_DIR, limit = 8) }.getOrNull().orEmpty()
                val last = msgs.lastOrNull { !it.info.isUser }
                if (last?.info?.error != null) return ""
                val t = last?.parts?.filter { it.type == "text" }?.joinToString("") { it.text }?.trim().orEmpty()
                if (t.isNotBlank()) text = t
                val elapsed = System.currentTimeMillis() - started
                if (!busy && sawBusy && text.isNotBlank()) break
                if (!busy && !sawBusy && text.isNotBlank() && elapsed > 15_000) break
            }
            return text
        } finally {
            runCatching { withTimeoutOrNull(4000) { api.deleteSession(sid, BugReport.CHAT_DIR) } }
        }
    }

    private fun parseAnswer(raw: String): Triple<String, String, String>? {
        val noFence = raw.replace(Regex("```[a-zA-Z]*\\s*"), "").replace("```", "")
        val start = noFence.indexOf('{')
        val end = noFence.lastIndexOf('}')
        if (start < 0 || end <= start) return null
        return runCatching {
            val obj = json.parseToJsonElement(noFence.substring(start, end + 1)).jsonObject
            fun pick(vararg keys: String): String {
                for (k in keys) {
                    val v = obj[k] as? JsonPrimitive
                    if (v != null && v.isString) return v.content.trim()
                }
                return ""
            }
            val title = pick("title", "Title", "name")
            val cause = pick("cause", "Cause", "possible_cause", "possibleCause", "reason", "analysis")
            val fix = pick("fix", "Fix", "possible_fix", "possibleFix", "solution", "next_step", "nextStep")
            if (title.isBlank() && cause.isBlank() && fix.isBlank()) null else Triple(title, cause, fix)
        }.getOrNull()
    }

    private fun fallbackTitle(): String {
        val crash = BugReport.lastCrashLines()
        val crashLine = crash?.drop(1)?.firstOrNull { it.isNotBlank() }?.trim() ?: crash?.firstOrNull { it.isNotBlank() }?.trim()
        if (!crashLine.isNullOrBlank()) return ("Crash: " + crashLine).take(80)
        val warpLine = runCatching { Graph.runtime.log.value }.getOrDefault(emptyList())
            .map { it.trim() }.firstOrNull { it.isNotBlank() && warpRe.containsMatchIn(it) }
        if (!warpLine.isNullOrBlank()) return ("WARP: " + warpLine).take(80)
        return "Cl0udly log report"
    }

    private fun fallbackCause(): String {
        val eg = Egress.state.value
        if (eg.message.isNotBlank()) return eg.message.trim()
        val crash = BugReport.lastCrashLines()
        val crashLine = crash?.drop(1)?.firstOrNull { it.isNotBlank() }?.trim() ?: crash?.firstOrNull { it.isNotBlank() }?.trim()
        if (!crashLine.isNullOrBlank()) return crashLine
        val failRe = Regex("(?i).*(error|failed|exception|timed out|timeout).*")
        val line = runCatching { Graph.runtime.log.value }.getOrDefault(emptyList())
            .map { it.trim() }.lastOrNull { it.isNotBlank() && failRe.matches(it) }
        return line?.take(500) ?: "See logs below."
    }

    private fun issueBody(what: String, title: String, cause: String, fix: String, ev: String): String {
        val provider = Graph.prefs.providerId.ifBlank { "opencode" }
        val model = Graph.prefs.modelId.ifBlank { "deepseek-v4.1-flash-free" }
        val modelLabel = if (lastModelUsed) "$provider/$model" else "not available"
        return buildString {
            append("**What happened**\n\n").append(what.trim().ifBlank { title }).append("\n\n")
            append("**Possible cause** (Cl0udly, model: ").append(modelLabel).append(")\n\n")
            append(cause.trim().ifBlank { "See logs below." }).append("\n\n")
            append("**Possible fix**\n\n").append(fix.trim().ifBlank { "(not suggested)" }).append("\n\n")
            append(ev.trim()).append("\n")
        }
    }

    /** Opens the issue and returns its html_url. Throws with a readable message on failure. */
    suspend fun submit(title: String, body: String, repoOverride: String? = null): String = withContext(Dispatchers.IO) {
        val repo = (repoOverride ?: Graph.prefs.logIssueRepo).trim()
        if (!Regex("^[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+$").matches(repo)) error("Set the issue repository as owner/repo")
        val token = Graph.prefs.logIssueToken.trim()
        if (token.isNotBlank()) {
            val payload = buildJsonObject { put("title", title); put("body", body) }.toString()
            val req = Request.Builder()
                .url("https://api.github.com/repos/$repo/issues")
                .post(payload.toRequestBody("application/json".toMediaType()))
                .header("Authorization", "Bearer $token")
                .header("Accept", "application/vnd.github+json")
                .header("X-GitHub-Api-Version", "2022-11-28")
                .build()
            http.newCall(req).execute().use { r ->
                val text = r.body?.string().orEmpty()
                if (r.code !in 200..299) {
                    val msg = runCatching {
                        (json.parseToJsonElement(text).jsonObject["message"] as? JsonPrimitive)?.content
                    }.getOrNull() ?: text.take(200)
                    error("GitHub said ${r.code}: $msg")
                }
                val url = runCatching {
                    (json.parseToJsonElement(text).jsonObject["html_url"] as? JsonPrimitive)?.content
                }.getOrNull().orEmpty()
                url.ifBlank { error("GitHub did not return the issue URL") }
            }
        } else if (Graph.prefs.githubLogin.isNotBlank()) {
            if (!Graph.paths.rootfsReady) error("The Ubuntu environment is not set up yet")
            val dir = Graph.paths.host(BugReport.CHAT_DIR).apply { mkdirs() }
            val safeTitle = title.replace(Regex("\\s+"), " ").trim()
            File(dir, "auto-title.txt").writeText(safeTitle)
            File(dir, "auto-body.md").writeText(body)
            val script = "GH_PROMPT_DISABLED=1 gh issue create --repo $repo --title \"$(cat /root/.config/cl0udly/report/auto-title.txt)\" --body-file /root/.config/cl0udly/report/auto-body.md"
            val out = mutableListOf<String>()
            val rc = Graph.runtime.runGuest(listOf("/bin/bash", "-lc", script), timeoutSec = 90, log = false) { line -> out.add(line) }
            val found = out.firstOrNull { it.trim().startsWith("http") || (it.contains("github.com") && it.contains("/issues/")) }?.trim().orEmpty()
            val url = when {
                found.startsWith("http") -> found
                found.contains("github.com/") -> "https://github.com/" + found.substringAfter("github.com/").substringBefore(" ")
                else -> ""
            }
            if (rc != 0 || url.isBlank()) {
                val last = out.lastOrNull { it.isNotBlank() }?.trim().orEmpty()
                error(last.ifBlank { "Could not create the issue" })
            }
            url
        } else {
            error("Sign in to GitHub (Settings → GitHub) or set a token to send issues.")
        }
    }
}
