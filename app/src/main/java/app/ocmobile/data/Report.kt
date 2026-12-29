package app.ocmobile.data

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.view.PixelCopy
import app.ocmobile.Graph
import app.ocmobile.api.MessageWithParts
import app.ocmobile.runtime.Egress
import app.ocmobile.runtime.LaneServers
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.math.roundToInt

/**
 * "Report a problem": a shake or the Settings row grabs the screen and a snapshot of what the app
 * can say about itself (server, WARP routes, sessions, last messages), then opens an issue on the
 * fork. The screenshot is committed to the `reports` branch and embedded in the issue.
 */
object Report {
    const val DEFAULT_REPO = "lippeziny/cl0udly-mobile"
    private const val MAX_BODY = 55_000
    private const val MAX_SESSIONS = 30
    private const val MAX_CHATS_WITH_MESSAGES = 3

    /** Session that was open when the shake happened: listed first in the messages section. */
    @Volatile var focusChatId: String? = null

    /** The last screen grab taken for a report. */
    @Volatile var lastShot: File? = null

    private val http by lazy {
        OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(40, TimeUnit.SECONDS)
            .writeTimeout(40, TimeUnit.SECONDS)
            .build()
    }

    private val repoRe = Regex("^[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+$")

    /** The fork issues go to: Settings → Log doctor repo, or the fork when that is blank/invalid. */
    fun repo(): String {
        val set = Graph.prefs.logIssueRepo.trim()
        return if (repoRe.matches(set)) set else DEFAULT_REPO
    }

    /** Issue title from the first line of the description. */
    fun title(what: String): String {
        val first = what.trim().lineSequence().firstOrNull().orEmpty().replace(Regex("\\s+"), " ").trim()
        return when {
            first.isBlank() -> "Bug report from the app"
            first.length <= 72 -> first
            else -> first.take(72).trimEnd() + "…"
        }
    }

    /** Copies the visible screen to filesDir/report-shot.png. Null when there is nothing to copy. */
    suspend fun capture(activity: Activity?): File? {
        val a = activity ?: return null
        val bmp = withContext(Dispatchers.Main) {
            try { grab(a) } catch (_: Exception) { null }
        } ?: return null
        return withContext(Dispatchers.IO) {
            try {
                val width = bmp.width.coerceAtMost(1080)
                val out = if (width == bmp.width) bmp
                else Bitmap.createScaledBitmap(bmp, width, (bmp.height * (width.toFloat() / bmp.width)).roundToInt().coerceAtLeast(1), true)
                val f = File(Graph.app.filesDir, "report-shot.png")
                f.outputStream().use { os -> out.compress(Bitmap.CompressFormat.PNG, 100, os) }
                lastShot = f
                f
            } catch (_: Exception) { null }
        }
    }

    private suspend fun grab(a: Activity): Bitmap? {
        val w = a.window ?: return null
        val v = w.decorView
        if (v.width < 16 || v.height < 16) return null
        val full = Bitmap.createBitmap(v.width, v.height, Bitmap.Config.ARGB_8888)
        val copied = withTimeoutOrNull(1500) {
            suspendCancellableCoroutine<Boolean> { k ->
                PixelCopy.request(w, full, { code -> if (k.isActive) k.resume(code == PixelCopy.SUCCESS) }, Handler(Looper.getMainLooper()))
            }
        } ?: false
        if (copied) return full
        val fallback = Bitmap.createBitmap(v.width, v.height, Bitmap.Config.ARGB_8888)
        v.draw(Canvas(fallback))
        return fallback
    }

    /** Markdown body: description, device, crash, server log, WARP routes, sessions, last messages. */
    suspend fun collect(what: String, includeMessages: Boolean): String {
        val sb = StringBuilder(LogDoctor.evidence(what))
        sb.append("\n**WARP routes**\n\n```\n").append(egressLines()).append("\n```\n")
        sb.append("\n**Sessions**\n\n```\n").append(sessionLines()).append("\n```\n")
        if (includeMessages) {
            val msgs = messagesSection()
            if (msgs.isNotBlank()) sb.append("\n**Last messages**\n\n").append(msgs)
        }
        return if (sb.length <= MAX_BODY) sb.toString() else sb.toString().take(MAX_BODY) + "\n\n…truncated…\n"
    }

    private fun egressLines(): String {
        val eg = Egress.state.value
        return buildString {
            append("preset=${eg.preset} phase=${eg.phase} busy=${eg.busy} reason=${eg.reason}")
            append("\nwarp=${eg.warp} ip=${eg.ip} loc=${eg.loc} backend=${eg.backend} clean=${eg.clean} attempt=${eg.attempt}/${eg.maxAttempts}")
            append("\nagent route: splitHelpers=${Graph.prefs.egressSplitHelpers} helperReady=${eg.helperReady} helperIp=${eg.helperIp} helperLoc=${eg.helperLoc} helperBackend=${eg.helperBackend}")
            append("\nper-chat IPs: egressPerChat=${Graph.prefs.egressPerChat}")
            val lanes = eg.lanes
            if (lanes.isEmpty()) append("\nlanes: none")
            else for (l in lanes.sortedBy { it.index }) {
                append("\nlane ${l.index}: ready=${l.ready} server=${if (LaneServers.isRunning(l.index)) "up" else "down"} ip=${l.ip.ifBlank { "-" }} loc=${l.loc.ifBlank { "-" }}")
            }
            if (eg.message.isNotBlank()) append("\nmessage=${eg.message}")
        }
    }

    private fun sessionLines(): String {
        val all = Graph.chats.sessions.value.sortedByDescending { it.time.updated }
        val active = Graph.chats.statuses.value
        val running = all.count { active.containsKey(it.id) }
        val head = "running=$running of ${all.size} visible"
        if (all.isEmpty()) return head
        return buildString {
            append(head)
            for (s in all.take(MAX_SESSIONS)) {
                val busy = active[s.id]
                append("\n").append(stamp(s.time.updated)).append(' ')
                append(if (busy != null) "RUNNING(${busy.ifBlank { "busy" }})" else "idle")
                append(" lane=").append(LaneRouter.laneOf(s.id))
                append(" id=").append(s.id.take(10))
                if (s.parentID != null) append(" subagent-of=").append(s.parentID.take(10))
                append(" agent=").append(s.agent?.ifBlank { null } ?: "-")
                append(" title=").append(s.displayTitle.replace('\n', ' ').take(70))
            }
        }
    }

    private suspend fun messagesSection(): String {
        val all = Graph.chats.sessions.value.sortedByDescending { it.time.updated }
        if (all.isEmpty()) return ""
        val focusId = focusChatId
        val picked = buildList {
            all.firstOrNull { it.id == focusId }?.let { add(it) }
            for (s in all) if (size < MAX_CHATS_WITH_MESSAGES && none { it.id == s.id }) add(s)
        }
        val sb = StringBuilder()
        for (s in picked) {
            val msgs: List<MessageWithParts> = try {
                withTimeoutOrNull(4000) { Graph.api.messages(s.id, s.directory, limit = 30) } ?: emptyList()
            } catch (_: Exception) { emptyList() }
            sb.append("### ").append(s.displayTitle.replace('\n', ' ').take(80))
                .append(" (`").append(s.id.take(10)).append("`)\n\n")
            if (msgs.isEmpty()) { sb.append("(no messages read)\n\n"); continue }
            var shown = 0
            for (m in msgs.takeLast(8)) {
                val text = m.parts.filter { it.type == "text" }.joinToString("\n") { it.text }.trim()
                if (text.isEmpty()) continue
                val who = if (m.info.isUser) "user" else (m.info.agent?.ifBlank { null } ?: "assistant")
                val cleaned = BugReport.cleanLines(text.lines()).joinToString("\n").take(1200)
                sb.append("**").append(who).append("**:\n\n").append(cleaned).append("\n\n")
                shown++
            }
            if (shown == 0) sb.append("(no text parts)\n\n")
        }
        return sb.toString()
    }

    private fun stamp(ms: Long): String =
        if (ms <= 0) "--" else SimpleDateFormat("MM-dd HH:mm", Locale.US).format(Date(ms))

    /**
     * Collects everything, uploads the screenshot (best effort), opens the issue on the fork and
     * returns its URL. Throws with a readable message when the issue could not be opened.
     */
    suspend fun send(
        what: String,
        includeMessages: Boolean,
        includeShot: Boolean,
        onStep: (String) -> Unit = {},
    ): String {
        val repo = repo()
        onStep("Collecting logs…")
        val body = StringBuilder(collect(what, includeMessages))
        val shot = lastShot?.takeIf { includeShot && it.isFile && it.length() > 0 }
        if (shot != null) {
            onStep("Uploading screenshot…")
            val url = try { uploadShot(repo, shot) } catch (_: Exception) { null }
            if (!url.isNullOrBlank()) body.append("\n**Screenshot**\n\n![](").append(url).append(")\n")
            else body.append("\n_Screenshot could not be uploaded._\n")
        }
        onStep("Opening the issue…")
        return LogDoctor.submit(title(what), body.toString().take(MAX_BODY), repo)
    }

    private suspend fun uploadShot(repo: String, file: File): String? = withContext(Dispatchers.IO) {
        val token = Graph.prefs.logIssueToken.trim()
        if (token.isNotBlank()) uploadWithToken(repo, token, file)
        else if (Graph.prefs.githubLogin.isNotBlank()) uploadWithGh(repo, file)
        else null
    }

    private fun shotPath(): String =
        "reports/shot-" + SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date()) + ".png"

    private fun api(method: String, path: String, token: String, body: String? = null): Pair<Int, String> {
        val b = Request.Builder().url("https://api.github.com" + path)
            .header("Authorization", "Bearer $token")
            .header("Accept", "application/vnd.github+json")
            .header("X-GitHub-Api-Version", "2022-11-28")
        val m = body ?: if (method == "GET") null else ""
        b.method(method, m?.toRequestBody("application/json".toMediaType()))
        http.newCall(b.build()).execute().use { r -> return r.code to r.body?.string().orEmpty() }
    }

    private fun uploadWithToken(repo: String, token: String, file: File): String {
        val path = shotPath()
        val (bc, _) = api("GET", "/repos/$repo/git/ref/heads/reports", token)
        if (bc == 404) {
            val (mc, mt) = api("GET", "/repos/$repo/git/ref/heads/main", token)
            if (mc !in 200..299) error("main branch lookup: $mc $mt")
            val sha = JSONObject(mt).getJSONObject("object").getString("sha")
            val body = JSONObject().put("ref", "refs/heads/reports").put("sha", sha).toString()
            val (cc, ct) = api("POST", "/repos/$repo/git/refs", token, body)
            if (cc !in 200..299) error("create reports branch: $cc $ct")
        } else if (bc !in 200..299) error("reports branch lookup: $bc")
        val b64 = Base64.encodeToString(file.readBytes(), Base64.NO_WRAP)
        val json = JSONObject().put("message", "report screenshot " + path.substringAfterLast('/'))
            .put("content", b64).put("branch", "reports").toString()
        val (uc, ut) = api("PUT", "/repos/$repo/contents/$path", token, json)
        if (uc !in 200..299) error("upload: $uc $ut")
        val url = runCatching { JSONObject(ut).getJSONObject("content").optString("download_url") }.getOrNull().orEmpty()
        return url.ifBlank { "https://raw.githubusercontent.com/$repo/reports/$path" }
    }

    private suspend fun uploadWithGh(repo: String, file: File): String? {
        if (!Graph.paths.rootfsReady) return null
        val dir = Graph.paths.host(BugReport.CHAT_DIR).apply { mkdirs() }
        val hostShot = File(dir, "shot.png")
        file.copyTo(hostShot, overwrite = true)
        val path = shotPath()
        val script = """
            set -e
            export GH_PROMPT_DISABLED=1
            if ! gh api repos/$repo/git/ref/heads/reports >/dev/null 2>&1; then
              SHA=${'$'}(gh api repos/$repo/git/ref/heads/main --jq .object.sha)
              gh api -X POST repos/$repo/git/refs -f ref=refs/heads/reports -f sha=${'$'}SHA >/dev/null
            fi
            { printf '{"message":"report screenshot","content":"'; base64 -w0 ${BugReport.CHAT_DIR}/shot.png; printf '","branch":"reports"}'; } \
              | gh api -X PUT repos/$repo/contents/$path -H "Content-Type: application/json" --input - --jq .content.download_url
        """.trimIndent()
        val out = mutableListOf<String>()
        val rc = try {
            Graph.runtime.runGuest(listOf("/bin/bash", "-lc", script), timeoutSec = 90, log = false) { line -> out.add(line) }
        } catch (_: Exception) { -1 } finally {
            runCatching { hostShot.delete() }
        }
        if (rc != 0) return null
        return out.lastOrNull { it.trim().startsWith("http") }?.trim()
    }
}
