package app.ocmobile.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/** HTTP to a paired phone; every request carries the pairing token. */
object PeerHttp {
    suspend fun get(peer: Peer, path: String, timeoutMs: Int = 15_000): JSONObject = request("GET", peer, path, null, timeoutMs)
    suspend fun post(peer: Peer, path: String, body: JSONObject, timeoutMs: Int = 30_000): JSONObject = request("POST", peer, path, body, timeoutMs)

    suspend fun request(method: String, peer: Peer, path: String, body: JSONObject? = null, timeoutMs: Int = 15_000): JSONObject = withContext(Dispatchers.IO) {
        val c = (URL(peer.url.trimEnd('/') + path).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = minOf(timeoutMs, 10_000)
            readTimeout = timeoutMs
            setRequestProperty("Authorization", "Bearer " + peer.token)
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
            if (text.isBlank()) JSONObject() else JSONObject(text)
        } finally {
            c.disconnect()
        }
    }
}
