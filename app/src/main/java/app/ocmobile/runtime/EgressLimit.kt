package app.ocmobile.runtime

import app.ocmobile.Graph
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONArray
import org.json.JSONObject

/**
 * Estimated consumption of the free-model limit for each exit IP: the main route and every per-chat lane
 * have their own track, so the ring follows the chat that is open.
 *
 * The estimate is time-based: the average lifetime of recent exit IPs of that track that ended on a limit.
 * `Track.ratio` keeps counting past 100 % when an IP outlives the forecast, and the UI resets that track
 * to 0 % when the swap finishes and the new IP answers the probe.
 */
object EgressLimit {
    const val DEFAULT_MS = 1_800_000L
    const val MAX_SAMPLES = 5
    private const val MIN_LIFETIME_MS = 30_000L
    private const val MIN_SAMPLE_MS = 60_000L
    private const val MAX_SAMPLE_MS = 21_600_000L

    /** Key of the main route's exit IP (lane 0). */
    const val MAIN = "main"
    /** Key of chat lane [index] (1..Egress.CHAT_LANES). */
    fun laneKey(index: Int): String = "lane:$index"

    /** One exit IP's history: when it started, how long IPs like it lasted on average, and whether it hit the limit. */
    data class Track(
        val limited: Boolean = false,
        val ip: String = "",
        val startedAt: Long = 0L,
        val avgMs: Long = DEFAULT_MS,
        val samples: List<Long> = emptyList(),
    ) {
        /** Unclamped: time on this IP divided by the average lifetime. 1.1 = 110 %. */
        fun ratio(now: Long = System.currentTimeMillis()): Float {
            if (startedAt <= 0L) return 0f
            return ((now - startedAt).toFloat() / avgMs).coerceAtLeast(0f)
        }

        /** 0..1 for the arc. */
        fun progress(now: Long = System.currentTimeMillis()): Float = ratio(now).coerceIn(0f, 1f)

        /** Whole percent shown inside the ring; it can pass 100 while an IP outlives the forecast. */
        fun percent(now: Long = System.currentTimeMillis()): Int = (ratio(now) * 100f).toInt().coerceIn(0, 999)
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

    /** Object-level alias used by existing callers; delegates to the main route's track. */
    fun progress(now: Long = System.currentTimeMillis()): Float = track(MAIN).progress(now)

    /** A chat just hit the free-model limit on [key]'s current IP. */
    fun onLimit(key: String = MAIN, now: Long = System.currentTimeMillis()) {
        synchronized(lock) {
            ensureLoadedLocked()
            val t = _state.value[key] ?: Track()
            if (t.limited) return
            val lifetime = now - t.startedAt
            val all = _state.value.toMutableMap()
            all[key] = if (t.ip.isNotBlank() && t.startedAt > 0L && lifetime >= MIN_LIFETIME_MS) {
                val samples = (t.samples + lifetime).takeLast(MAX_SAMPLES)
                t.copy(limited = true, samples = samples, avgMs = averageOf(samples))
            } else {
                t.copy(limited = true)
            }
            _state.value = all
            persistLocked()
        }
    }

    /**
     * The IP answered cleanly: stop blinking and (re)start the timer on this IP. A different IP from the one
     * tracked before starts again at 0 %; the average keeps the lifetime of the recent ones (the last one included).
     */
    fun onClean(ip: String, key: String = MAIN, now: Long = System.currentTimeMillis()) {
        synchronized(lock) {
            ensureLoadedLocked()
            val t = _state.value[key] ?: Track()
            if (!t.limited && t.ip == ip && t.startedAt > 0L) return
            val started = if (now > 0L) now else System.currentTimeMillis()
            val all = _state.value.toMutableMap()
            all[key] = t.copy(limited = false, ip = ip, startedAt = started)
            _state.value = all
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
        val arr = o.optJSONArray("samples")
        val samples = ArrayList<Long>()
        if (arr != null) {
            for (i in 0 until arr.length()) {
                val v = runCatching { arr.getLong(i) }.getOrNull()
                if (v != null) samples.add(v)
            }
        }
        val kept = samples.takeLast(MAX_SAMPLES)
        return Track(
            limited = o.optBoolean("limited", false),
            ip = o.optString("ip", ""),
            startedAt = o.optLong("startedAt", 0L),
            avgMs = averageOf(kept),
            samples = kept,
        )
    }

    private fun averageOf(samples: List<Long>): Long =
        if (samples.isEmpty()) DEFAULT_MS
        else (samples.sum() / samples.size).coerceIn(MIN_SAMPLE_MS, MAX_SAMPLE_MS)

    private fun persistLocked() {
        runCatching {
            val tracks = JSONObject()
            _state.value.forEach { (key, t) ->
                val arr = JSONArray()
                t.samples.forEach { arr.put(it) }
                tracks.put(key, JSONObject()
                    .put("ip", t.ip)
                    .put("startedAt", t.startedAt)
                    .put("limited", t.limited)
                    .put("samples", arr))
            }
            Graph.prefs.egressLimit = if (_state.value.isEmpty()) "" else JSONObject().put("tracks", tracks).toString()
        }
    }
}
