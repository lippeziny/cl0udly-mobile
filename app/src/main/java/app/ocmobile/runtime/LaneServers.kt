package app.ocmobile.runtime

import app.ocmobile.Graph
import app.ocmobile.api.OpenCodeApi
import app.ocmobile.data.LaneRouter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.ConcurrentHashMap

/**
 * One `opencode serve` per chat lane: its HTTP_PROXY points at the lane's own WARP port (Egress.laneEnv),
 * so the model traffic — and the bash tool — of every session answered there leaves through that lane's
 * exit IP. All servers share the main server's data dir, database, config and auth.
 *
 * Started lazily when a chat of the lane sends a prompt, stopped after [IDLE_MS] without a running
 * session on it, so an extra lane costs memory only while it is actually in use. Its events are
 * streamed by EventHub from [ports], and OpenCodeApi sends /session/{id} calls to [baseUrl] while it runs.
 */
object LaneServers {
    /** 4201, 4202... (4097 is the phone MCP bridge; 4096 the main server). */
    private const val BASE_PORT = 4200
    private const val IDLE_MS = 10 * 60_000L
    private const val START_TIMEOUT_MS = 60_000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val jobs = ConcurrentHashMap<Int, Job>()
    private val locks = ConcurrentHashMap<Int, Mutex>()
    private val lastUsed = ConcurrentHashMap<Int, Long>()
    @Volatile private var ticker: Job? = null
    private val _ports = MutableStateFlow<Set<Int>>(emptySet())

    /**
     * Local ports of the lane servers that answered a health check right now. A server that is still
     * starting (or died) is not listed, so OpenCodeApi and EventHub never talk to a half-up lane.
     */
    val ports: StateFlow<Set<Int>> = _ports.asStateFlow()

    fun portOf(lane: Int): Int = BASE_PORT + lane
    fun baseUrl(lane: Int): String = "http://127.0.0.1:${portOf(lane)}"
    fun isRunning(lane: Int): Boolean = portOf(lane) in _ports.value
    fun runningLanes(): List<Int> = _ports.value.map { it - BASE_PORT }.sorted()
    fun touch(lane: Int) { lastUsed[lane] = System.currentTimeMillis() }

    /** Makes sure lane [lane]'s server answers; true when it is healthy. */
    suspend fun ensure(lane: Int): Boolean {
        if (lane <= 0) return true
        if (isRunning(lane)) { touch(lane); return true }
        val m = locks.getOrPut(lane) { Mutex() }
        return m.withLock {
            if (isRunning(lane)) { touch(lane); return@withLock true }
            val env = Egress.laneEnv(lane)
            if (env.isEmpty()) return@withLock false
            val port = portOf(lane)
            touch(lane)
            val job = jobs[lane]?.takeIf { it.isActive } ?: scope.launch {
                val me = coroutineContext[Job]
                runCatching {
                    Graph.runtime.runGuest(
                        listOf(RuntimeController.OC_BIN, "serve", "--hostname", "127.0.0.1", "--port", port.toString()),
                        cwd = app.ocmobile.data.CHAT_DIR,
                        timeoutSec = 86_400,
                        extraEnv = baseEnv() + env,
                        log = false,
                    )
                }
                if (jobs.remove(lane, me)) _ports.update { it - port }
            }.also { jobs[lane] = it; ensureTicker() }
            val deadline = System.currentTimeMillis() + START_TIMEOUT_MS
            while (System.currentTimeMillis() < deadline && job.isActive) {
                if (health(port)) {
                    touch(lane)
                    _ports.update { it + port }
                    return@withLock true
                }
                delay(350)
            }
            stop(lane)
            false
        }
    }

    /** Stops one lane's server (keeps its wireproxy). */
    fun stop(lane: Int) {
        jobs.remove(lane)?.cancel()
        lastUsed.remove(lane)
        _ports.update { it - portOf(lane) }
    }

    fun stopAll() {
        for (lane in jobs.keys.toList()) stop(lane)
    }

    private suspend fun health(port: Int): Boolean = runCatching {
        OpenCodeApi(Graph.prefs, "http://127.0.0.1:$port", Graph.prefs.serverPassword).healthVersion() != null
    }.getOrDefault(false)

    /** Same environment as the main server minus its exit route (the lane's proxy is added by the caller). */
    private fun baseEnv(): Map<String, String> = mapOf(
        "OPENCODE_SERVER_PASSWORD" to Graph.prefs.serverPassword,
        "OPENCODE_URL" to "http://127.0.0.1:${Graph.prefs.serverPort}",
        "OPENCODE_DISABLE_AUTOUPDATE" to "true",
        "OPENCODE_DISABLE_LSP_DOWNLOAD" to "true",
        "OPENCODE_EXPERIMENTAL_BASH_DEFAULT_TIMEOUT_MS" to "900000",
    )

    private fun ensureTicker() {
        if (ticker?.isActive == true) return
        ticker = scope.launch {
            while (isActive) {
                delay(60_000)
                runCatching { stopIdle() }
            }
        }
    }

    private fun stopIdle() {
        val now = System.currentTimeMillis()
        val busy = Graph.chats.statuses.value.keys + Graph.chats.permissions.value.map { it.sessionID } + Graph.chats.questions.value.map { it.sessionID }
        for (lane in jobs.keys.toList()) {
            if (busy.any { LaneRouter.laneOf(it) == lane }) { touch(lane); continue }
            if (now - (lastUsed[lane] ?: 0L) > IDLE_MS) stop(lane)
        }
    }
}
