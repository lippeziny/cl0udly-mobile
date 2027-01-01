package app.ocmobile.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/** HTTP to a paired phone; every request carries the pairing token. */
object PeerHttp {
    suspend fun get(peer: Peer, path: String, timeoutMs: Int = 15_000): JSONObject = request("GET", peer, path, null, timeoutMs)
    suspend fun post(peer: Peer, path: String, body: JSONObject, timeoutMs: Int = 30_000): JSONObject = request("POST", peer, path, body, timeoutMs)

    suspend fun request(method: String, peer: Peer, path: String, body: JSONObject? = null, timeoutMs: Int = 15_000): JSONObject = withContext(Dispatchers.IO) {
        var last: IOException? = null
        for (base in peer.allUrls) {
            try {
                val out = requestAt(method, base, peer.token, path, body, timeoutMs)
                if (base != peer.url) PairedPhones.setWorking(peer.id, base)
                return@withContext out
            } catch (e: IOException) {
                // that address is gone (old Wi-Fi IP, Tailscale down): try the next one this phone was known by
                last = e
            }
        }
        throw last ?: IOException("No address for ${peer.label}")
    }

    private fun requestAt(method: String, base: String, token: String, path: String, body: JSONObject?, timeoutMs: Int): JSONObject {
        val c = (URL(base.trimEnd('/') + path).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = minOf(timeoutMs, 10_000)
            readTimeout = timeoutMs
            setRequestProperty("Authorization", "Bearer " + token)
            setRequestProperty("Accept", "application/json")
            if (body != null) {
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
                outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            }
        }
        try {
            val code = c.responseCode
            val text = (if (code in 200..299) c.inputStream else c.errorStream)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            if (code !in 200..299) {
                val msg = runCatching { JSONObject(text).optString("error") }.getOrNull().orEmpty()
                error(msg.ifBlank { "HTTP $code" })
            }
            return if (text.isBlank()) JSONObject() else JSONObject(text)
        } finally {
            c.disconnect()
        }
    }
}
