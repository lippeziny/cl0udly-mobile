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
    val urls: List<String> = emptyList(),
) {
    val label: String get() = codename.ifBlank { name }
    /** Every address this phone was known by, the last working one first. */
    val allUrls: List<String> get() = (listOf(url) + urls).filter { it.isNotBlank() }.distinct()
}

/** `cl0udly://pair?url=<address>&url=<other address>&token=<secret>&name=<phone>&kind=phone` */
data class PairOffer(val name: String, val url: String, val token: String, val urls: List<String> = emptyList()) {
    val allUrls: List<String> get() = (listOf(url) + urls).filter { it.isNotBlank() }.distinct()
}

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
                    urls = o.optJSONArray("urls")?.let { a -> (0 until a.length()).mapNotNull { i -> a.optString(i).takeIf { it.isNotBlank() } } }.orEmpty(),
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
                put("urls", JSONArray().apply { p.allUrls.drop(1).forEach { put(it) } })
            })
        }
        Graph.prefs.remotePeersJson = arr.toString()
    }

    fun add(name: String, url: String, token: String, urls: List<String> = emptyList()): Peer {
        val cleanUrl = normalizeUrl(url)
        val all = (listOf(cleanUrl) + urls.map { normalizeUrl(it) }).distinct()
        val now = System.currentTimeMillis()
        val existing = _peers.value.firstOrNull { it.allUrls.any { u -> all.contains(u) } }
        val p = Peer(
            id = existing?.id ?: UUID.randomUUID().toString(),
            name = name.ifBlank { existing?.name ?: "Phone" },
            url = cleanUrl,
            token = token.trim(),
            lastSeen = now,
            codename = existing?.codename.orEmpty(),
            urls = all.drop(1),
        )
        _peers.value = _peers.value.filterNot { it.id == p.id || it.allUrls.any { u -> all.contains(u) } } + p
        save()
        return p
    }

    /** Remember which address answered: it moves to the front and is tried first from now on. */
    fun setWorking(id: String, url: String) {
        val clean = normalizeUrl(url)
        val cur = _peers.value.firstOrNull { it.id == id } ?: return
        if (cur.url == clean) return
        val rest = cur.allUrls.filterNot { it == clean }
        _peers.value = _peers.value.map { if (it.id == id) it.copy(url = clean, urls = rest) else it }
        save()
    }

    /** Add addresses the other phone just advertised (new Wi-Fi network, Tailscale coming up). */
    fun mergeUrls(id: String, urls: List<String>) {
        val cur = _peers.value.firstOrNull { it.id == id } ?: return
        val news = urls.map { normalizeUrl(it) }.filter { it.isNotBlank() && it !in cur.allUrls }
        if (news.isEmpty()) return
        _peers.value = _peers.value.map { if (it.id == id) it.copy(urls = (it.urls + news).distinct()) else it }
        save()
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
        val urls = u.getQueryParameters("url").orEmpty().filter { it.isNotBlank() }.map { normalizeUrl(it) }.distinct()
        val url = urls.firstOrNull() ?: return null
        val token = u.getQueryParameter("token")?.takeIf { it.isNotBlank() } ?: return null
        val name = u.getQueryParameter("name").orEmpty().ifBlank { "Phone" }
        PairOffer(name, url, token, urls.drop(1))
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
        val all = o.allUrls
        val working = all.firstOrNull { u -> runCatching { RemoteTasks.checkPair(u, o.token) }.getOrDefault(false) }
            ?: error("Can't reach that phone. Check that Share this phone is on and you are on the same network.")
        val ordered = listOf(working) + all.filterNot { it == working }
        return PairedPhones.add(o.name, ordered.first(), o.token, ordered.drop(1))
    }
}
