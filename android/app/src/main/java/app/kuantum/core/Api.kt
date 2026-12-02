package app.kuantum.core

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Credentials
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.source
import org.json.JSONObject

class ApiException(val status: Int, message: String) : Exception(message)

/** A contact's presence: online now, or when they were last seen (null if never or unknown). */
data class Presence(val online: Boolean, val lastSeenMs: Long?)

/** HTTP client for the Kuantum server (see crates/server/src/api.rs). */
class Api(
    val baseUrl: String,
    private val http: OkHttpClient,
    private val username: String? = null,
    private val password: String? = null,
) {
    suspend fun register(username: String, password: String) {
        val body = JSONObject().put("username", username).put("password", password).toString()
        call(Request.Builder().url("$baseUrl/v1/register").post(body.toRequestBody(JSON)), auth = false)
    }

    suspend fun putKeys(upload: ByteArray) {
        call(Request.Builder().url("$baseUrl/v1/keys").put(upload.toRequestBody(BINARY)))
    }

    suspend fun addKeys(upload: ByteArray) {
        call(Request.Builder().url("$baseUrl/v1/keys").post(upload.toRequestBody(BINARY)))
    }

    /** (one-time X25519 keys, one-time ML-KEM keys) left on the server. */
    suspend fun keyCounts(): Pair<Int, Int> {
        val json = JSONObject(call(Request.Builder().url("$baseUrl/v1/keys/count")).decodeToString())
        return json.getInt("one_time") to json.getInt("kem_one_time")
    }

    /** Throws [ApiException] with status 404 if the user doesn't exist. */
    suspend fun fetchBundle(username: String): ByteArray =
        call(Request.Builder().url("$baseUrl/v1/users/$username/keys"))

    suspend fun setPushToken(token: String) {
        val body = JSONObject().put("token", token).toString()
        call(Request.Builder().url("$baseUrl/v1/push-token").put(body.toRequestBody(JSON)))
    }

    /** Uploads an already-encrypted blob; returns its server id. */
    suspend fun uploadAttachment(blob: java.io.File, onProgress: (Float) -> Unit): String = withContext(Dispatchers.IO) {
        val body = object : RequestBody() {
            override fun contentType() = BINARY
            override fun contentLength() = blob.length()
            override fun writeTo(sink: okio.BufferedSink) {
                blob.source().use { source ->
                    var sent = 0L
                    while (true) {
                        val n = source.read(sink.buffer, 64 * 1024L)
                        if (n < 0) break
                        sent += n
                        sink.flush()
                        onProgress(sent.toFloat() / contentLength())
                    }
                }
            }
        }
        val bytes = call(Request.Builder().url("$baseUrl/v1/attachments").post(body))
        JSONObject(bytes.decodeToString()).getString("id")
    }

    /** Downloads an encrypted blob into [target], streaming (never the whole file in memory). */
    suspend fun downloadAttachment(id: String, target: java.io.File, onProgress: (Float) -> Unit) = withContext(Dispatchers.IO) {
        val request = authorized(Request.Builder().url("$baseUrl/v1/attachments/$id")).build()
        http.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw ApiException(response.code, "download failed (HTTP ${response.code})")
            val total = response.body.contentLength()
            val source = response.body.source()
            val buffer = okio.Buffer()
            var received = 0L
            target.outputStream().buffered().use { out ->
                while (true) {
                    val n = source.read(buffer, 64 * 1024L)
                    if (n < 0) break
                    received += n
                    buffer.copyTo(out)
                    buffer.clear()
                    if (total > 0) onProgress(received.toFloat() / total)
                }
            }
        }
    }

    /** Registers our access key (only its hash is stored), which contacts need for sealed sends and presence. */
    suspend fun setAccessKey(key: ByteArray) {
        val body = JSONObject().put("key", key.b64()).toString()
        call(Request.Builder().url("$baseUrl/v1/access-key").put(body.toRequestBody(JSON)))
    }

    /**
     * Sends a sealed-sender envelope without logging in, so the server can't tell who sent it.
     * [accessKey] is the recipient's. Returns (server id, server time).
     */
    suspend fun sendSealed(to: String, accessKey: ByteArray, sealed: ByteArray, ephemeral: Boolean): Pair<Long, Long> {
        val url = "$baseUrl/v1/sealed/$to" + if (ephemeral) "?ephemeral=true" else ""
        val request = Request.Builder().url(url).header(ACCESS_KEY, accessKey.b64()).post(sealed.toRequestBody(BINARY))
        val json = JSONObject(call(request, auth = false).decodeToString())
        return json.getLong("serverId") to json.getLong("sentAtMs")
    }

    /** Whether the app is in the foreground (the server shows us as online only then). */
    suspend fun setActive(active: Boolean) {
        val body = JSONObject().put("active", active).toString()
        call(Request.Builder().url("$baseUrl/v1/presence/active").put(body.toRequestBody(JSON)))
    }

    suspend fun setPresenceVisible(visible: Boolean) {
        val body = JSONObject().put("visible", visible).toString()
        call(Request.Builder().url("$baseUrl/v1/presence/settings").put(body.toRequestBody(JSON)))
    }

    /** A contact's presence (asked without logging in, using their access key); null if hidden. */
    suspend fun presence(username: String, accessKey: ByteArray): Presence? = try {
        val request = Request.Builder().url("$baseUrl/v1/presence/$username").header(ACCESS_KEY, accessKey.b64())
        val json = JSONObject(call(request, auth = false).decodeToString())
        Presence(json.getBoolean("online"), if (json.isNull("lastSeenMs")) null else json.getLong("lastSeenMs"))
    } catch (e: ApiException) {
        if (e.status == 404) null else throw e
    }

    suspend fun deleteAccount() {
        call(Request.Builder().url("$baseUrl/v1/account").delete())
    }

    fun webSocket(listener: WebSocketListener): WebSocket {
        val wsUrl = baseUrl.replaceFirst("http", "ws") + "/v1/ws"
        return http.newWebSocket(authorized(Request.Builder().url(wsUrl)).build(), listener)
    }

    private fun authorized(builder: Request.Builder): Request.Builder =
        if (username != null && password != null) builder.header("Authorization", Credentials.basic(username, password))
        else builder

    private suspend fun call(builder: Request.Builder, auth: Boolean = true): ByteArray = withContext(Dispatchers.IO) {
        val request = (if (auth) authorized(builder) else builder).build()
        http.newCall(request).execute().use { response ->
            val bytes = response.body.bytes()
            if (!response.isSuccessful) {
                val message = when (response.code) {
                    429 -> "Too many requests. Try again in a moment."
                    else -> runCatching { JSONObject(bytes.decodeToString()).getString("error") }.getOrDefault("HTTP ${response.code}")
                }
                throw ApiException(response.code, message)
            }
            bytes
        }
    }

    private companion object {
        const val ACCESS_KEY = "X-Access-Key"
        val JSON = "application/json".toMediaType()
        val BINARY = "application/octet-stream".toMediaType()
    }
}

private fun ByteArray.b64(): String = android.util.Base64.encodeToString(this, android.util.Base64.NO_WRAP)
