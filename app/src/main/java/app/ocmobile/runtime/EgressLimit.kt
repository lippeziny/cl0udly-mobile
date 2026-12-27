package app.ocmobile.runtime

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.Synchronized

/**
 * Estimated consumption of the free-model limit for the current exit IP.
 *
 * The estimate is time-based: the average lifetime of recent exit IPs that ended on a limit.
 * The UI reads `EgressLimit.state` (StateFlow) to drive a progress ring:
 *   - fills over time toward 100 %,
 *   - 100 % + blinking when the free-model limit actually hits,
 *   - resets and shows OK when a clean IP is ready.
 */
object EgressLimit {

    /** Lifetime estimate when there is no swap history yet (30 min). */
    const val DEFAULT_MS = 30 * 60_000L
    /** Keep only the last N samples for the average. */
    const val MAX_SAMPLES = 5

    /** Internal mutable state protected by a Synchronized lock. */
    @Volatile private var _state = State()
    private val lock = Any()

    data class State(
        /** true when a free-model 429 hit the current IP and no clean IP is ready yet. */
        val limited: Boolean = false,
        /** IP the current cycle belongs to. */
        val ip: String = "",
        /** epoch ms when the current clean IP became active; 0 when unknown. */
        val startedAt: Long = 0,
        /** estimated lifetime of one IP before the limit; DEFAULT_MS when no history. */
        val avgMs: Long = DEFAULT_MS,
        /** lifetimes (ms) of recent IPs that ended on a limit, trimmed to MAX_SAMPLES. */
        val samples: List<Long> = emptyList(),
    )

    /** StateFlow observed by the UI. */
    val state: StateFlow<State>
        get() = _state

    /** True while the free-model limit has been hit on the current IP and the ring should be full/blinking. */
    var limited get() = _state.limited

    /** IP the current cycle belongs to. */
    var ip get() = _state.ip

    /** epoch ms when the current clean IP became active; 0 when unknown. */
    var startedAt get() = _state.startedAt

    /** estimated lifetime of one IP before the limit; DEFAULT_MS when no history. */
    var avgMs get() = _state.avgMs

    /** lifetimes (ms) of recent IPs that ended on a limit, trimmed to MAX_SAMPLES. */
    var samples get() = _state.samples

    /** Compute progress 0..1 from now vs avgMs. Returns 1f while limited. */
    fun progress(now: Long = System.currentTimeMillis()): Float {
        if (limited) return 1f
        if (startedAt <= 0) return 0f
        val elapsed = (now - startedAt).toFloat()
        val prog = elapsed / avgMs.coerceIn(0f, 1f)
        return prog.coerceIn(0f, 1f)
    }

    /** Call once when a free-model limit is detected on the current IP (429 / usage cap). */
    fun onLimit(now: Long = System.currentTimeMillis()) {
        synchronized(lock) {
            if (limited) return // already limited
            val lifetime = if (startedAt > 0 && !ip.isBlank()) {
                now - startedAt
            } else 0L
            if (lifetime >= 30_000L) {
                // record this IP's lifetime
                val updated = mutableListOf(samples) + lifetime
                // keep last MAX_SAMPLES and clamp extreme outliers to reasonable bounds
                val clamped = updated
                    .map { it.coerceIn(60_000L, 21_600_000L) }
                val trimmed = clamped.takeLast(MAX_SAMPLES)
                val mean = trimmed.average() ?: DEFAULT_MS
                _state = State(
                    limited = true,
                    ip = ip,
                    startedAt = startedAt,
                    avgMs = mean,
                    samples = trimmed,
                )
            } else {
                // too short a lifetime to count; keep limited false but keep timer starting
                _state = State(
                    limited = true,
                    ip = ip,
                    startedAt = startedAt,
                    avgMs = DEFAULT_MS,
                    samples = samples,
                )
            }
        }
    }

    /** Call when a clean exit IP is ready (new IP after a swap, or first start). */
    fun onClean(ip: String, now: Long = System.currentTimeMillis()) {
        synchronized(lock) {
            limited.also { if (it) return } // keep previously set limited if already limited
            val curIp = _state.ip
            val curStarted = _state.startedAt
            // idempotent: if same IP and already have a running timer, keep it across restarts
            if (ip == curIp && curStarted > 0) return
            _state = State(
                limited = false,
                ip = ip,
                startedAt = now,
                avgMs = _state.avgMs,
                samples = _state.samples,
            )
        }
    }

    /** Reset all counters (called when preset is turned off). */
    fun reset() {
        synchronized(lock) {
            _state = State()
        }
    }

    /** Persist state to prefs; called from UI or after mutations. */
    fun persist() {
        synchronized(lock) {
            try {
                val o = JSONObject()
                o.put("ip", _state.ip)
                o.put("startedAt", _state.startedAt)
                o.put("limited", _state.limited)
                val arr = JSONArray()
                for (s in _state.samples) arr.put(s)
                o.put("samples", arr)
                o.put("avgMs", _state.avgMs)
                Graph.prefs.egressLimit = o.toString()
            } catch (_: Exception) {
                // keep running if prefs not ready yet
            }
        }
    }

    /** Load state from prefs; call once on startup. */
    fun loadFromPrefs() {
        synchronized(lock) {
            try {
                val raw = Graph.prefs.egressLimit
                if (raw.isBlank()) return
                val o = JSONObject(raw)
                val ip = o.optString("ip")
                val startedAt = o.optLong("startedAt", 0L)
                val limited = o.optBoolean("limited", false)
                val arr = o.optJSONArray("samples")
                val samples = if (arr != null) {
                    (0 until arr.length()).map { arr.getLong(it) }.coerceIn(60_000L, 21_600_000L)
                } else emptyList()
                val avgMs = if (samples.isNotBlank()) samples.average() else DEFAULT_MS
                _state = State(
                    limited = limited,
                    ip = ip.isNotBlank() ? ip : "",
                    startedAt = startedAt,
                    avgMs = avgMs,
                    samples = samples,
                )
            } catch (_: Exception) {
                // keep defaults if prefs corrupted
            }
        }
    }
}