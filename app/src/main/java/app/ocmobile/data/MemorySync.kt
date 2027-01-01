package app.ocmobile.data

import android.content.Context
import app.ocmobile.Graph
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

/*
 * Automatic two-way sync of /root/memory with every paired phone.
 *
 * Each peer keeps a ledger of the hashes both sides last agreed on: {"<peerId>":{"about-me.md":"<sha1>"}}.
 * With that base we can tell which side changed a file and merge instead of overwriting:
 *  - local unchanged, remote changed  -> download
 *  - remote unchanged, local changed  -> upload
 *  - both changed, markdown/text      -> line-wise union (order kept, duplicates dropped), merged on both sides
 *  - both changed, other              -> newer mtime wins (ties broken by hash so both sides agree)
 *  - new on one side                  -> copied to the other
 *  - deleted on one side, unchanged   -> deleted on the other; otherwise the edit wins over the delete
 * Server side: RemoteSync /clx/sync/memory (GET manifest, POST ops).
 */

/** Low level state of a file on either side. */
internal data class MemoryEntry(val rel: String, val text: String, val hash: String, val mtime: Long)

/** SHA-1 hex of bytes; used as the file identity in manifests and the sync ledger. */
internal fun memorySha1Hex(bytes: ByteArray): String =
    MessageDigest.getInstance("SHA-1").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 0xFF) }

/** A relative path that is safe to touch inside the memory dir (no traversal, no dotfiles, no transient files). */
internal fun memorySyncSafeRel(rel: String): String? {
    if (rel.isBlank() || rel.length > 360) return null
    val clean = rel.replace('\\', '/').trim().trimStart('/')
    val segs = clean.split('/')
    if (segs.isEmpty() || segs.size > 3) return null
    for (s in segs) {
        if (s.isEmpty() || s == "." || s == ".." || s.length > 120) return null
        if (s.startsWith(".")) return null
        if (s.contains('\u0000')) return null
    }
    val name = segs.last()
    if (memoryIsTransient(name)) return null
    return segs.joinToString("/")
}

/** Files that exist for a moment only (editors' locks, temp files) never take part in sync. */
internal fun memoryIsTransient(name: String): Boolean {
    if (name.startsWith(".")) return true
    val lower = name.lowercase()
    return lower.endsWith(".lock") || lower.endsWith(".tmp") || lower.endsWith(".swp") || lower.endsWith(".part") || name.endsWith("~")
}

object MemorySync {
    /** What happened with one paired phone in the last cycle. */
    data class PeerStatus(
        val peerId: String,
        val name: String,
        val ok: Boolean,
        val at: Long,
        val message: String,
    )

    data class SyncState(
        val syncing: Boolean = false,
        val lastAt: Long = 0L,
        val error: String = "",
        val peers: List<PeerStatus> = emptyList(),
    )

    private val _state = MutableStateFlow(SyncState())
    val state: StateFlow<SyncState> = _state.asStateFlow()

    /** Ask the loop to sync right now (also used by the "Sync now" button). */
    fun kick() {
        kicks.trySend(Unit)
    }

    /** Turn automatic sync on/off and sync at once when it is turned on. */
    fun toggleAuto(on: Boolean) {
        if (!Graph.isPrefsReady()) return
        Graph.prefs.memorySyncAuto = on
        if (on) kick()
    }

    private const val PERIOD_MS = 45_000L
    private const val MAX_DEPTH = 3
    private const val MAX_FILE = 512 * 1024
    private const val MAX_TOTAL = 4 * 1024 * 1024
    private const val UPLOAD_TIMEOUT = 60_000

    private val kicks = Channel<Unit>(Channel.CONFLATED)
    private val lock = Any()
    private var started = false

    /** Starts the sync loop once; safe to call again. Peers may be empty now and appear later. */
    fun start(app: Context) {
        synchronized(lock) {
            if (started) return
            started = true
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        scope.launch {
            while (isActive) {
                try {
                    syncOnce()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    _state.update { it.copy(syncing = false, error = e.message ?: "Sync failed") }
                }
                // next cycle after the period, or as soon as someone kicks
                withTimeoutOrNull(PERIOD_MS) { kicks.receive() }
            }
        }
    }

    private data class Pending(val path: String, val value: String?, val record: Boolean = true)

    /** Per peer last synced hashes, persisted as {"<peerId>":{"<file>":"<sha1>"}}. */
    private fun loadLedger(): MutableMap<String, MutableMap<String, String>> {
        val out = LinkedHashMap<String, MutableMap<String, String>>()
        val raw = runCatching { Graph.prefs.memorySyncLedger }.getOrDefault("")
        if (raw.isBlank()) return out
        val root = runCatching { JSONObject(raw) }.getOrNull() ?: return out
        val pks = root.keys()
        while (pks.hasNext()) {
            val pid = pks.next()
            val files = root.optJSONObject(pid) ?: continue
            val m = LinkedHashMap<String, String>()
            val fks = files.keys()
            while (fks.hasNext()) {
                val k = fks.next()
                val v = files.optString(k, "")
                if (v.isNotBlank()) m[k] = v
            }
            if (m.isNotEmpty()) out[pid] = m
        }
        return out
    }

    private fun saveLedger(ledger: Map<String, Map<String, String>>) {
        runCatching {
            val root = JSONObject()
            for ((pid, files) in ledger) {
                if (files.isEmpty()) continue
                val f = JSONObject()
                for ((k, v) in files) f.put(k, v)
                root.put(pid, f)
            }
            Graph.prefs.memorySyncLedger = if (root.length() == 0) "" else root.toString()
        }
    }

    private fun memoryRoot(): File = Graph.paths.host(MEMORY_DIR)

    /** Reads every synced file of the local memory folder. */
    private fun readLocal(): Map<String, MemoryEntry> {
        val out = LinkedHashMap<String, MemoryEntry>()
        val root = memoryRoot()
        if (!root.isDirectory) return out
        val rootCanon = runCatching { root.canonicalPath }.getOrDefault(root.absolutePath)
        var total = 0
        val all = runCatching {
            root.walkTopDown().maxDepth(MAX_DEPTH).onEnter { it == root || !it.name.startsWith(".") }.toList()
        }.getOrNull().orEmpty()
        for (f in all) {
            if (!f.isFile) continue
            val rel = runCatching { f.relativeTo(root).path.replace(File.separatorChar, '/') }.getOrNull() ?: continue
            val safe = memorySyncSafeRel(rel) ?: continue
            if (safe != rel) continue
            if (f.length() > MAX_FILE || total + f.length() > MAX_TOTAL) continue
            val canon = runCatching { f.canonicalPath }.getOrDefault("")
            if (!canon.startsWith(rootCanon + File.separator)) continue
            val bytes = runCatching { f.readBytes() }.getOrNull() ?: continue
            if (bytes.size > MAX_FILE || total + bytes.size > MAX_TOTAL) continue
            if (bytes.any { it == 0.toByte() }) continue // not text: never sync
            total += bytes.size
            out[safe] = MemoryEntry(safe, String(bytes, Charsets.UTF_8), memorySha1Hex(bytes), f.lastModified())
        }
        return out
    }

    /** Writes one file into the local memory folder; mtime is clamped to now so a clock ahead can't win forever. */
    private fun writeLocalFile(rel: String, text: String, mtime: Long): Boolean {
        val safe = memorySyncSafeRel(rel) ?: return false
        val root = memoryRoot()
        if (!root.exists()) runCatching { root.mkdirs() }
        val rootCanon = runCatching { root.canonicalPath }.getOrDefault(root.absolutePath)
        val target = File(root, safe)
        val canon = runCatching { target.canonicalPath }.getOrNull() ?: return false
        if (!canon.startsWith(rootCanon + File.separator)) return false
        val bytes = text.toByteArray(Charsets.UTF_8)
        if (bytes.size > MAX_FILE) return false
        val ok = runCatching {
            target.parentFile?.let { if (!it.exists()) it.mkdirs() }
            target.writeBytes(bytes)
        }.isSuccess
        if (ok && mtime > 0L) runCatching { target.setLastModified(minOf(mtime, System.currentTimeMillis())) }
        return ok
    }

    private fun deleteLocalFile(rel: String): Boolean {
        val safe = memorySyncSafeRel(rel) ?: return false
        val root = memoryRoot()
        val rootCanon = runCatching { root.canonicalPath }.getOrDefault(root.absolutePath)
        val target = File(root, safe)
        val canon = runCatching { target.canonicalPath }.getOrNull() ?: return false
        if (!canon.startsWith(rootCanon + File.separator)) return false
        if (!target.exists()) return true
        return runCatching { target.delete() }.getOrDefault(false)
    }

    /** Remote manifest of a peer. Falls back to the old name->text "files" map for phones on an older build. */
    private suspend fun fetchRemote(peer: Peer): Map<String, MemoryEntry> {
        val resp = PeerHttp.get(peer, "/clx/sync/memory", 30_000)
        val out = LinkedHashMap<String, MemoryEntry>()
        var total = 0
        val manifest = resp.optJSONObject("manifest")
        if (manifest != null) {
            val keys = manifest.keys()
            while (keys.hasNext()) {
                val raw = keys.next()
                val rel = memorySyncSafeRel(raw) ?: continue
                if (rel != raw) continue
                val o = manifest.optJSONObject(rel) ?: continue
                val text = o.optString("text", "")
                val bytes = text.toByteArray(Charsets.UTF_8)
                if (bytes.size > MAX_FILE || total + bytes.size > MAX_TOTAL) continue
                if (bytes.any { it == 0.toByte() }) continue
                total += bytes.size
                val hash = o.optString("hash", "").ifBlank { memorySha1Hex(bytes) }
                out[rel] = MemoryEntry(rel, text, hash, o.optLong("mtime", 0L))
            }
            return out
        }
        val files = resp.optJSONObject("files") ?: return out
        val keys = files.keys()
        while (keys.hasNext()) {
            val raw = keys.next()
            val rel = memorySyncSafeRel(raw) ?: continue
            if (rel != raw) continue
            val text = files.optString(rel, "")
            val bytes = text.toByteArray(Charsets.UTF_8)
            if (bytes.size > MAX_FILE || total + bytes.size > MAX_TOTAL) continue
            if (bytes.any { it == 0.toByte() }) continue
            total += bytes.size
            out[rel] = MemoryEntry(rel, text, memorySha1Hex(bytes), 0L)
        }
        return out
    }

    private fun isMergeable(rel: String): Boolean {
        val lower = rel.lowercase()
        return lower.endsWith(".md") || lower.endsWith(".markdown") || lower.endsWith(".txt")
    }

    /** Line-wise union of two versions, first-seen order kept, lines equal after trimming trailing spaces counted once. */
    internal fun mergeText(a: String, b: String): String {
        val out = ArrayList<String>()
        val seen = HashSet<String>()
        for (t in listOf(a, b)) {
            for (line in t.replace("\r\n", "\n").replace('\r', '\n').split('\n')) {
                val clean = line.trimEnd()
                if (seen.add(clean)) out.add(clean)
            }
        }
        while (out.isNotEmpty() && out.last().isEmpty()) out.removeAt(out.size - 1)
        return if (out.isEmpty()) "" else out.joinToString("\n") + "\n"
    }

    private suspend fun syncOnce() {
        if (!Graph.isPrefsReady()) return
        val auto = runCatching { Graph.prefs.memorySyncAuto }.getOrDefault(false)
        val peers = PairedPhones.peers.value
        if (!auto || peers.isEmpty()) {
            _state.update { it.copy(syncing = false, error = "") }
            return
        }
        _state.update { it.copy(syncing = true) }
        val before = _state.value
        val ledger = loadLedger()
        val results = ArrayList<PeerStatus>()
        var anyOk = false
        for (peer in peers) {
            val at = System.currentTimeMillis()
            try {
                val st = syncPeer(peer, ledger)
                anyOk = anyOk || st.ok
                results.add(st)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                results.add(PeerStatus(peer.id, peer.label, false, at, e.message?.takeIf { it.isNotBlank() } ?: "Can't reach phone"))
            }
        }
        val now = System.currentTimeMillis()
        val error = if (!anyOk) results.firstOrNull { !it.ok }?.let { "${it.name}: ${it.message}" }.orEmpty() else ""
        _state.value = SyncState(
            syncing = false,
            lastAt = if (anyOk) now else before.lastAt,
            error = error,
            peers = results,
        )
    }

    /** One full three-way sync pass with one peer. Never throws for a per-file problem; network errors bubble to syncOnce. */
    private suspend fun syncPeer(peer: Peer, ledger: MutableMap<String, MutableMap<String, String>>): PeerStatus {
        val led = ledger.getOrPut(peer.id) { LinkedHashMap() }
        try {
            val remote = fetchRemote(peer)
            val local = readLocal()
            val names = LinkedHashSet<String>()
            names.addAll(led.keys)
            names.addAll(local.keys)
            names.addAll(remote.keys)

            val ops = JSONArray()
            val pending = ArrayList<Pending>()
            var localChanged = false
            var pushed = 0
            var pulled = 0
            var merged = 0
            var removedLocal = 0
            var removedRemote = 0

            fun upload(rel: String, text: String, hash: String, baseHash: String, record: Boolean = true): Boolean {
                val bytes = text.toByteArray(Charsets.UTF_8)
                if (bytes.size > MAX_FILE) return false
                ops.put(JSONObject().apply {
                    put("path", rel)
                    put("text", text)
                    put("hash", hash)
                    put("base", baseHash)
                    put("mtime", System.currentTimeMillis())
                })
                pending.add(Pending(rel, hash, record))
                return true
            }

            fun removeRemote(rel: String, baseHash: String) {
                ops.put(JSONObject().apply {
                    put("path", rel)
                    put("delete", true)
                    put("base", baseHash)
                })
                pending.add(Pending(rel, null))
            }

            fun download(r: MemoryEntry) {
                if (writeLocalFile(r.rel, r.text, r.mtime)) {
                    localChanged = true
                    led[r.rel] = r.hash
                    pulled++
                }
            }

            for (rel in names) {
                val b = led[rel] ?: ""
                val l = local[rel]
                val r = remote[rel]
                val lh = l?.hash ?: ""
                val rh = r?.hash ?: ""
                when {
                    l != null && r != null -> {
                        when {
                            lh == rh -> led[rel] = lh
                            lh == b -> download(r)                        // only remote changed
                            rh == b -> if (upload(rel, l.text, lh, rh)) pushed++
                            else -> {
                                // both changed since the last sync: merge text, else newer mtime wins
                                if (isMergeable(rel)) {
                                    val text = mergeText(l.text, r.text)
                                    if (text == l.text) {
                                        if (upload(rel, l.text, lh, rh)) pushed++
                                    } else if (text == r.text) {
                                        download(r)
                                    } else {
                                        val mh = memorySha1Hex(text.toByteArray(Charsets.UTF_8))
                                        val wrote = writeLocalFile(rel, text, System.currentTimeMillis())
                                        if (wrote) localChanged = true
                                        if (upload(rel, text, mh, rh, record = wrote)) pushed++
                                        merged++
                                    }
                                } else {
                                    // deterministic on both phones: newer mtime, ties to the larger hash
                                    val localWins = l.mtime > r.mtime || (l.mtime == r.mtime && lh >= rh)
                                    if (localWins) {
                                        if (upload(rel, l.text, lh, rh)) pushed++
                                    } else download(r)
                                }
                            }
                        }
                    }
                    l != null -> { // remote missing
                        if (b.isNotEmpty() && lh == b) {
                            // remote deleted it and we did not touch it: delete here too
                            if (deleteLocalFile(rel)) {
                                localChanged = true
                                led.remove(rel)
                                removedLocal++
                            }
                        } else {
                            // new here, or edited here while deleted there: keep the text
                            if (upload(rel, l.text, lh, "", record = true)) pushed++
                        }
                    }
                    r != null -> { // local missing
                        if (b.isNotEmpty() && rh == b) {
                            // we deleted it and the peer did not touch it: delete there too
                            removeRemote(rel, b)
                            removedRemote++
                        } else {
                            // new there, or edited there while deleted here: keep the text
                            download(r)
                        }
                    }
                    else -> led.remove(rel) // gone on both sides
                }
            }

            var conflictsN = 0
            if (ops.length() > 0) {
                val resp = PeerHttp.post(peer, "/clx/sync/memory", JSONObject().apply {
                    put("ops", ops)
                    put("device", remoteDevice())
                }, UPLOAD_TIMEOUT)
                val applied = HashSet<String>()
                resp.optJSONArray("applied")?.let { arr ->
                    for (i in 0 until arr.length()) applied.add(arr.optString(i))
                }
                conflictsN = resp.optJSONObject("conflicts")?.length() ?: 0
                for (p in pending) {
                    if (p.path !in applied) continue
                    if (!p.record) continue
                    if (p.value == null) led.remove(p.path) else led[p.path] = p.value
                }
            }

            if (localChanged) runCatching { Memory.sync() }

            val msg = buildString {
                val parts = ArrayList<String>()
                if (pushed > 0) parts.add("sent $pushed")
                if (pulled > 0) parts.add("got $pulled")
                if (merged > 0) parts.add("merged $merged")
                if (removedLocal > 0) parts.add("removed $removedLocal")
                if (removedRemote > 0) parts.add("deleted $removedRemote there")
                if (conflictsN > 0) parts.add("$conflictsN conflict(s), retrying")
                append(if (parts.isEmpty()) "Up to date" else parts.joinToString(" · ").replaceFirstChar { it.uppercase() })
            }
            return PeerStatus(peer.id, peer.label, true, System.currentTimeMillis(), msg)
        } finally {
            // keep whatever was agreed on before a network error too
            saveLedger(ledger)
        }
    }

    private fun remoteDevice(): String = runCatching {
        Graph.prefs.deviceCodename.ifBlank { Graph.prefs.userName.ifBlank { android.os.Build.MODEL ?: "Phone" } }
    }.getOrDefault("Phone")
}
