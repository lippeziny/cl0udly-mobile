package app.ocmobile.runtime

import app.ocmobile.Graph
import app.ocmobile.api.long
import app.ocmobile.api.obj
import app.ocmobile.api.str
import app.ocmobile.data.LaneRouter
import app.ocmobile.data.Team
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.json.JsonObject
import org.json.JSONArray
import org.json.JSONObject

/**
 * Use of the free-model limit on each exit IP: the main route and every per-chat lane have their own track,
 * so the ring follows the chat that is open.
 *
 * What moves it is real use: the tokens of finished replies from OpenCode's own free models on that IP since
 * it came up. Time alone does not. Every time the limit hits, the use the IP had taken becomes a sample;
 * the most recent sample (the last IP that actually hit the limit) is what one IP is expected to hold, so
 * the forecast adapts as soon as a fuller IP is seen, and the ring is the share of it already used, capped
 * at 100 %. The UI reads `EgressLimit.state`; a clean answer (new IP up, or a reply that got through)
 * clears the blinking, and only a genuinely different IP starts consumed at 0.
 */
object EgressLimit {
    /** Key of the main route's exit IP (lane 0). */
    const val MAIN = "main"
    /** Key of chat lane [index] (1..Egress.CHAT_LANES). */
    fun laneKey(index: Int): String = "lane:$index"

    private const val MAX_SAMPLES = 12
    private const val MAX_COUNTED = 500
    /** Stored tracks from this format on count tokens; older ones held milliseconds of IP lifetime. */
    private const val FORMAT = 2

    /** One exit IP's history: who it is, the tokens used on it, what recent IPs held, and whether it hit the limit. */
    data class Track(
        val limited: Boolean = false,
        val ip: String = "",
        val startedAt: Long = 0L,
        /** Tokens of free-model replies counted on this IP since it started. */
        val consumed: Long = 0L,
        /** Tokens each recent IP had taken when its limit hit. */
        val samples: List<Long> = emptyList(),
        /** Message id to the tokens already counted for it: a repeated event (reconnect, backfill) never adds twice. */
        val counted: Map<String, Long> = emptyMap(),
    ) {
        /**
         * Tokens one IP of this track is expected to hold before the limit: the most recent sample (the last
         * IP that hit the limit), so a fuller IP immediately raises the allowance; 0 while none was seen.
         * The name is kept for existing consumers.
         */
        val avgTokens: Long get() = samples.lastOrNull() ?: 0L

        /** Share of the learned allowance, clamped to 0..1: 1 = 100 %. 0 until a limit has shown its size. */
        fun ratio(): Float = if (avgTokens <= 0L) 0f else (consumed.toFloat() / avgTokens).coerceIn(0f, 1f)

        /** 0..1 for the arc. */
        fun progress(): Float = ratio().coerceIn(0f, 1f)

        /** Whole percent shown inside the ring, never above 100. */
        fun percent(): Int = (ratio() * 100f).toInt().coerceIn(0, 100)
    }

    private val _state = MutableStateFlow<Map<String, Track>>(emptyMap())
    val state: StateFlow<Map<String, Track>>
        get() {
            ensureLoaded()
            return _state
        }

    private val lock = Any()
    @Volatile private var loaded = false

    /** Kept for OcApp.init; the same lazy load as the first read of [state]. */
    fun loadFromPrefs() = ensureLoaded()

    fun track(key: String = MAIN): Track = state.value[key] ?: Track()

    /**
     * A finished reply from OpenCode's built-in free models: its tokens count toward the IP of the chat's
     * track. Paid models, subscriptions and other providers do not spend the free allowance.
     */
    fun onMessage(info: JsonObject) {
        if (info.str("role") != "assistant") return
        val provider = info.str("providerID") ?: return
        if (provider != "opencode") return
        val cost = runCatching { Team.cost(provider + "/" + info.str("modelID").orEmpty()) }.getOrNull()
        if (cost != "free") return
        // only a finished reply has its whole count
        if (info.obj("time")?.long("completed") == null) return
        val id = info.str("id") ?: return
        val tokens = info.obj("tokens")?.let { t ->
            t.long("total") ?: ((t.long("input") ?: 0L) + (t.long("output") ?: 0L) + (t.long("reasoning") ?: 0L))
        } ?: 0L
        onReply(id, info.str("sessionID").orEmpty(), tokens)
    }

    /** Track of a session's exit IP; a helper's sub-session uses the lane of its parent chat. */
    private fun keyOf(sessionId: String): String {
        // the app may not be up yet (unit tests): no lane then
        val lane = runCatching {
            if (!Graph.isPrefsReady() || sessionId.isBlank()) return@runCatching 0
            var l = LaneRouter.laneOf(sessionId)
            // a sub-session (team helper) lives wherever its parent chat lives
            if (l == 0) l = Graph.chats.session(sessionId)?.parentID
                ?.takeIf { it.isNotBlank() }?.let { LaneRouter.laneOf(it) } ?: 0
            l
        }.getOrDefault(0)
        return if (lane > 0) laneKey(lane) else MAIN
    }

    /** Tokens of the reply [id] on the IP of [sessionId]'s chat: added once, however many times the event comes. */
    fun onReply(id: String, sessionId: String, tokens: Long) {
        if (id.isBlank() || tokens <= 0L) return
        val key = keyOf(sessionId)
        synchronized(lock) {
            ensureLoadedLocked()
            val t = _state.value[key] ?: Track(startedAt = System.currentTimeMillis())
            val had = t.counted[id]
            if (had != null && had >= tokens) return
            val added = tokens - (had ?: 0L)
            val counted = LinkedHashMap<String, Long>()
            counted.putAll(t.counted)
            counted[id] = tokens
            while (counted.size > MAX_COUNTED) counted.remove(counted.keys.first())
            // a reply that got through means the IP answers again: stop the blinking
            _state.value = _state.value + (key to t.copy(
                limited = false,
                consumed = t.consumed + added,
                counted = counted,
            ))
            persistLocked()
        }
    }

    /** A chat just hit the free-model limit on [key]'s current IP: what that IP took is what an IP holds. */
    fun onLimit(key: String = MAIN) {
        synchronized(lock) {
            ensureLoadedLocked()
            val t = _state.value[key] ?: Track()
            if (t.limited) return
            val samples = if (t.consumed > 0L) (t.samples + t.consumed).takeLast(MAX_SAMPLES) else t.samples
            _state.value = _state.value + (key to t.copy(limited = true, samples = samples))
            persistLocked()
        }
    }

    /**
     * The IP answered cleanly: stop blinking. Only a different IP from the one tracked before starts again
     * at 0 %; a clean probe on the same IP keeps its consumed count and start time (just stops the blinking
     * or, on a fresh track, notes when it started). The learned samples and the messages already counted
     * always stay, so old replies coming back from a reload are not counted a second time.
     */
    fun onClean(ip: String, key: String = MAIN, now: Long = System.currentTimeMillis()) {
        synchronized(lock) {
            ensureLoadedLocked()
            val t = _state.value[key] ?: Track()
            val started = if (now > 0L) now else System.currentTimeMillis()
            if (t.ip != ip) {
                // genuinely new exit IP: usage starts from zero, the samples are kept for the forecast
                _state.value = _state.value + (key to t.copy(limited = false, ip = ip, startedAt = started, consumed = 0L))
                persistLocked()
                return
            }
            if (!t.limited && t.startedAt > 0L) return
            // same IP: keep what it already consumed, just clear the blink and make sure it has a start time
            _state.value = _state.value + (key to t.copy(
                limited = false,
                startedAt = if (t.startedAt > 0L) t.startedAt else started,
            ))
            persistLocked()
        }
    }

    fun reset() {
        synchronized(lock) {
            loaded = true
            _state.value = emptyMap()
            runCatching { Graph.prefs.egressLimit = "" }
        }
    }

    private fun ensureLoaded() {
        if (loaded) return
        synchronized(lock) { ensureLoadedLocked() }
    }

    private fun ensureLoadedLocked() {
        if (loaded) return
        val raw = runCatching { Graph.prefs.egressLimit }.getOrNull() ?: return
        loaded = true
        if (raw.isBlank()) return
        runCatching {
            val o = JSONObject(raw)
            val all = LinkedHashMap<String, Track>()
            val tracks = o.optJSONObject("tracks")
            if (tracks != null) {
                for (k in tracks.keys()) tracks.optJSONObject(k)?.let { all[k] = parseTrack(it) }
            } else if (o.has("startedAt") || o.has("ip") || o.has("limited")) {
                // single-track format from before per-chat lanes
                all[MAIN] = parseTrack(o)
            }
            _state.value = all
        }
    }

    private fun parseTrack(o: JSONObject): Track {
        val current = o.optInt("format", 1) >= FORMAT
        val samples = ArrayList<Long>()
        val counted = LinkedHashMap<String, Long>()
        if (current) {
            o.optJSONArray("samples")?.let { arr ->
                for (i in 0 until arr.length()) {
                    // a non-positive sample would make the forecast 0 % or invalid: drop it
                    runCatching { arr.getLong(i) }.getOrNull()?.takeIf { it > 0L }?.let { samples.add(it) }
                }
            }
            o.optJSONObject("counted")?.let { c ->
                for (k in c.keys()) c.optLong(k, 0L).takeIf { it > 0L }?.let { counted[k] = it }
            }
        }
        return Track(
            limited = o.optBoolean("limited", false),
            ip = o.optString("ip", ""),
            startedAt = o.optLong("startedAt", 0L),
            consumed = if (current) o.optLong("consumed", 0L).coerceAtLeast(0L) else 0L,
            samples = samples.takeLast(MAX_SAMPLES),
            counted = counted.entries.toList().takeLast(MAX_COUNTED).associateTo(LinkedHashMap()) { it.key to it.value },
        )
    }

    private fun persistLocked() {
        runCatching {
            val tracks = JSONObject()
            _state.value.forEach { (key, t) ->
                val arr = JSONArray()
                t.samples.forEach { arr.put(it) }
                val counted = JSONObject()
                t.counted.forEach { (id, n) -> counted.put(id, n) }
                tracks.put(key, JSONObject()
                    .put("format", FORMAT)
                    .put("ip", t.ip)
                    .put("startedAt", t.startedAt)
                    .put("limited", t.limited)
                    .put("consumed", t.consumed)
                    .put("samples", arr)
                    .put("counted", counted))
            }
            Graph.prefs.egressLimit = if (_state.value.isEmpty()) "" else JSONObject().put("tracks", tracks).toString()
        }
    }
}
