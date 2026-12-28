package app.ocmobile.data

import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.ocmobile.Graph
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/** A paired phone: another cl0udly install that accepted this phone's pairing code. */
data class Peer(
    val id: String,
    val name: String,
    val url: String,
    val token: String,
    val lastSeen: Long = 0L,
    val codename: String = "",
) {
    val label: String get() = codename.ifBlank { name }
}

/** `cl0udly://pair?url=<address>&token=<secret>&name=<phone>&kind=phone` */
data class PairOffer(val name: String, val url: String, val token: String)

object PairedPhones {
    private val _peers = MutableStateFlow<List<Peer>>(emptyList())
    val peers: StateFlow<List<Peer>> = _peers.asStateFlow()

    fun load() {
        val raw = Graph.prefs.remotePeersJson
        val list = runCatching {
            val arr = JSONArray(raw)
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                Peer(
                    id = o.optString("id").ifBlank { UUID.randomUUID().toString() },
                    name = o.optString("name").ifBlank { "Phone" },
                    url = o.optString("url"),
                    token = o.optString("token"),
                    lastSeen = o.optLong("lastSeen", 0L),
                    codename = o.optString("codename").ifBlank { "" },
                )
            }.filter { it.url.isNotBlank() && it.token.isNotBlank() }
        }.getOrDefault(emptyList())
        _peers.value = list
    }

    fun save() {
        val arr = JSONArray()
        _peers.value.forEach { p ->
            arr.put(JSONObject().apply {
                put("id", p.id); put("name", p.name); put("url", p.url); put("token", p.token); put("lastSeen", p.lastSeen); put("codename", p.codename)
            })
        }
        Graph.prefs.remotePeersJson = arr.toString()
    }

    fun add(name: String, url: String, token: String): Peer {
        val cleanUrl = normalizeUrl(url)
        val now = System.currentTimeMillis()
        val existing = _peers.value.firstOrNull { it.url == cleanUrl }
        val p = Peer(
            id = existing?.id ?: UUID.randomUUID().toString(),
            name = name.ifBlank { existing?.name ?: "Phone" },
            url = cleanUrl,
            token = token.trim(),
            lastSeen = now,
            codename = existing?.codename.orEmpty(),
        )
        _peers.value = _peers.value.filterNot { it.id == p.id || it.url == p.url } + p
        save()
        return p
    }

    fun setCodename(id: String, codename: String) {
        val clean = codename.trim().take(32)
        _peers.value = _peers.value.map { if (it.id == id) it.copy(codename = clean) else it }
        save()
    }

    fun remove(id: String) {
        _peers.value = _peers.value.filterNot { it.id == id }
        save()
    }

    fun touch(id: String, at: Long = System.currentTimeMillis()) {
        val cur = _peers.value.firstOrNull { it.id == id } ?: return
        if (at - cur.lastSeen < 5_000 && cur.lastSeen > 0) return
        _peers.value = _peers.value.map { if (it.id == id) it.copy(lastSeen = at) else it }
        save()
    }

    fun parsePair(raw: String): PairOffer? = runCatching {
        val u = Uri.parse(raw.trim())
        if (!u.scheme.equals("cl0udly", true) || !u.host.equals("pair", true)) return null
        val url = u.getQueryParameter("url")?.takeIf { it.isNotBlank() } ?: return null
        val token = u.getQueryParameter("token")?.takeIf { it.isNotBlank() } ?: return null
        val name = u.getQueryParameter("name").orEmpty().ifBlank { "Phone" }
        PairOffer(name, normalizeUrl(url), token)
    }.getOrNull()

    fun normalizeUrl(raw: String): String {
        var s = raw.trim().trimEnd('/')
        if (!s.startsWith("http://", true) && !s.startsWith("https://", true)) s = "http://$s"
        val u = runCatching { Uri.parse(s) }.getOrNull() ?: return s
        val scheme = u.scheme ?: "http"
        val host = u.host ?: return s
        val port = if (u.port > 0) u.port else RemoteShare.PORT
        val h = if (host.contains(':')) "[$host]" else host
        return "$scheme://$h:$port"
    }
}

/** Scanning/pasting a paired-phone code: ask first, then check the phone and save it. */
object PairLink {
    var pending by mutableStateOf<PairOffer?>(null)

    fun parse(raw: String): PairOffer? = PairedPhones.parsePair(raw)

    fun offer(raw: String): Boolean {
        val o = parse(raw) ?: return false
        pending = o
        return true
    }

    fun cancel() { pending = null }

    suspend fun accept(o: PairOffer): Peer {
        if (!RemoteTasks.checkPair(o.url, o.token)) error("Can't reach that phone. Check that Share this phone is on and you are on the same network.")
        val p = PairedPhones.add(o.name, o.url, o.token)
        return p
    }
}
