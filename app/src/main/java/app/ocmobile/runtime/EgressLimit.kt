package app.ocmobile.runtime

import app.ocmobile.Graph
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONArray
import org.json.JSONObject

/**
 * Estimated consumption of the free-model limit for the current exit IP.
 *
 * The estimate is time-based and adapts to observed IP lifetimes:
 * when an IP lasted longer than estimated, the estimate grows a bit;
 * when it lasted less, it shrinks.
 * The UI reads `EgressLimit.state` (StateFlow) to drive a progress ring:
 *   - fills over time toward 100 %,
 *   - 100 % + blinking when the free-model limit actually hits,
 *   - resets and shows clean when the new IP answers the probe.
 */
object EgressLimit {
    const val DEFAULT_MS = 1_800_000L
    const val MAX_SAMPLES = 5
    private const val MIN_LIFETIME_MS = 30_000L
    private const val MIN_SAMPLE_MS = 60_000L
    private const val MAX_SAMPLE_MS = 21_600_000L
    private const val ADAPT = 0.35f

    data class State(
        val limited: Boolean = false,
        val ip: String = "",
        val startedAt: Long = 0,
        val avgMs: Long = DEFAULT_MS,
        val samples: List<Long> = emptyList(),
    ) {
        /** 0..1: time on this IP divided by the average lifetime of the recent ones. 1 while limited. */
        fun progress(now: Long = System.currentTimeMillis()): Float {
            if (limited) return 1f
            if (startedAt <= 0L) return 0f
            return ((now - startedAt).toFloat() / avgMs).coerceIn(0f, 1f)
        }
    }

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State>
        get() {
            ensureLoaded()
            return _state
        }

    private val lock = Any()
    @Volatile private var loaded = false

    /** Kept for OcApp.init; the same lazy load as the first read of [state]. */
    fun loadFromPrefs() = ensureLoaded()

    /** Object-level alias used by existing callers; delegates to [State.progress]. */
    fun progress(now: Long = System.currentTimeMillis()): Float = state.value.progress(now)

    /** A chat just hit the free-model limit on the current IP. */
    fun onLimit(now: Long = System.currentTimeMillis()) {
        synchronized(lock) {
            ensureLoadedLocked()
            val s = _state.value
            if (s.limited) return
            val lifetime = now - s.startedAt
            val next = if (s.ip.isNotBlank() && s.startedAt > 0L && lifetime >= MIN_LIFETIME_MS) {
                val observed = lifetime.coerceIn(MIN_SAMPLE_MS, MAX_SAMPLE_MS)
                val samples = (s.samples + observed).takeLast(MAX_SAMPLES)
                val base = if (s.avgMs <= 0L) DEFAULT_MS else s.avgMs
                val avg = (base + ((observed - base) * ADAPT).toLong()).coerceIn(MIN_SAMPLE_MS, MAX_SAMPLE_MS)
                s.copy(limited = true, samples = samples, avgMs = avg)
            } else {
                s.copy(limited = true)
            }
            _state.value = next
            persistLocked()
        }
    }

    /** The IP answered cleanly: stop blinking and (re)start the timer on this IP. */
    fun onClean(ip: String, now: Long = System.currentTimeMillis()) {
        synchronized(lock) {
            ensureLoadedLocked()
            val s = _state.value
            if (!s.limited && s.ip == ip && s.startedAt > 0L) return
            val started = if (now > 0L) now else System.currentTimeMillis()
            _state.value = s.copy(limited = false, ip = ip, startedAt = started)
            persistLocked()
        }
    }

    fun reset() {
        synchronized(lock) {
            loaded = true
            _state.value = State()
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
            val arr = o.optJSONArray("samples")
            val samples = ArrayList<Long>()
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val v = runCatching { arr.getLong(i) }.getOrNull()
                    if (v != null) samples.add(v)
                }
            }
            val kept = samples.takeLast(MAX_SAMPLES)
            val avg = o.optLong("avgMs", 0L).takeIf { it > 0 }?.coerceIn(MIN_SAMPLE_MS, MAX_SAMPLE_MS)
                ?: averageOf(kept)
            _state.value = State(
                limited = o.optBoolean("limited", false),
                ip = o.optString("ip", ""),
                startedAt = o.optLong("startedAt", 0L),
                avgMs = avg,
                samples = kept,
            )
        }
    }

    private fun averageOf(samples: List<Long>): Long =
        if (samples.isEmpty()) DEFAULT_MS
        else (samples.sum() / samples.size).coerceIn(MIN_SAMPLE_MS, MAX_SAMPLE_MS)

    private fun persistLocked() {
        runCatching {
            val s = _state.value
            val arr = JSONArray()
            s.samples.forEach { arr.put(it) }
            Graph.prefs.egressLimit = JSONObject()
                .put("ip", s.ip)
                .put("startedAt", s.startedAt)
                .put("limited", s.limited)
                .put("avgMs", s.avgMs)
                .put("samples", arr)
                .toString()
        }
    }
}
