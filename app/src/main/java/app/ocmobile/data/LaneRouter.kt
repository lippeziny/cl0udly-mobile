package app.ocmobile.data

import app.ocmobile.Graph
import app.ocmobile.runtime.Egress
import org.json.JSONObject

/**
 * Which exit lane a chat belongs to: 0 = the main route (the opencode server on the chat port),
 * 1..Egress.CHAT_LANES = that lane's own WARP exit and its own opencode server (see LaneServers).
 *
 * The assignment is stored per session in prefs ("egress_lane_map") so a chat keeps its exit IP
 * across restarts, and kept when the per-chat split is switched off.
 */
object LaneRouter {
    private val lock = Any()
    /** "egress_lane_map" parsed, read back on every request: kept until the stored text changes. */
    private var cachedRaw: String? = null
    private val cached = HashMap<String, Int>()

    /** True when per-chat IPs apply right now: split on, WARP route, local runtime. */
    fun enabled(): Boolean =
        Graph.prefs.egressPerChat && Graph.prefs.egressPreset == "warp" && !Graph.devices.isRemote

    /** The chat a helper session belongs to, if any: a child runs wherever its parent runs. */
    private fun parentOf(sessionId: String): String? =
        runCatching { Graph.chats.session(sessionId)?.parentID }.getOrNull()?.takeIf { it.isNotBlank() && it != sessionId }

    /** Stored lane of a session, 0 when unknown or off (never assigns). A helper inherits its parent chat's lane. */
    fun laneOf(sessionId: String): Int {
        if (!enabled() || sessionId.isBlank() || Egress.isProbe(sessionId)) return 0
        var cur = sessionId
        val seen = HashSet<String>()
        repeat(8) {
            if (!seen.add(cur)) return 0
            val lane = synchronized(lock) { load()[cur] ?: 0 }.coerceIn(0, Egress.CHAT_LANES)
            if (lane > 0) return lane
            cur = parentOf(cur) ?: return 0
        }
        return 0
    }

    /**
     * Lane of the session, assigning the least used one (among every chat mapped so far) when it has none yet.
     * A helper (child session) never gets a lane of its own: it follows the parent chat, main route included.
     */
    fun assign(sessionId: String): Int {
        if (!enabled() || sessionId.isBlank() || Egress.isProbe(sessionId)) return 0
        synchronized(lock) {
            val m = load()
            m[sessionId]?.let { return it.coerceIn(0, Egress.CHAT_LANES) }
        }
        parentOf(sessionId)?.let { return laneOf(it) }
        synchronized(lock) {
            val m = load()
            m[sessionId]?.let { return it.coerceIn(0, Egress.CHAT_LANES) }
            val counts = IntArray(Egress.CHAT_LANES + 1)
            m.forEach { (_, l) -> if (l in counts.indices) counts[l]++ }
            var best = 0
            for (l in 1..Egress.CHAT_LANES) if (counts[l] < counts[best]) best = l
            m[sessionId] = best
            save(m)
            return best
        }
    }

    /** Forgets the lane of a session (a chat deleted for good). */
    fun forget(sessionId: String) {
        synchronized(lock) {
            val m = load()
            if (m.remove(sessionId) != null) save(m)
        }
    }

    private fun load(): MutableMap<String, Int> {
        val raw = Graph.prefs.egressLaneMap
        if (raw == cachedRaw) return cached
        cached.clear()
        if (raw.isNotBlank()) runCatching {
            val o = JSONObject(raw)
            for (k in o.keys()) cached[k] = o.optInt(k, 0)
        }
        cachedRaw = raw
        return cached
    }

    private fun save(m: Map<String, Int>) {
        val o = JSONObject()
        m.forEach { (k, v) -> o.put(k, v) }
        val raw = if (m.isEmpty()) "" else o.toString()
        cachedRaw = raw
        Graph.prefs.egressLaneMap = raw
    }
}
