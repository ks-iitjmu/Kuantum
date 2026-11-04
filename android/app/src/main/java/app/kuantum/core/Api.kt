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

    /** Downloads an encrypted blob. */
    suspend fun downloadAttachment(id: String, onProgress: (Float) -> Unit): ByteArray = withContext(Dispatchers.IO) {
        val request = authorized(Request.Builder().url("$baseUrl/v1/attachments/$id")).build()
        http.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw ApiException(response.code, "download failed (HTTP ${response.code})")
            val total = response.body.contentLength()
            val out = java.io.ByteArrayOutputStream(if (total > 0) total.toInt() else 64 * 1024)
            val source = response.body.source()
            val buffer = okio.Buffer()
            var received = 0L
            while (true) {
                val n = source.read(buffer, 64 * 1024L)
                if (n < 0) break
                received += n
                out.write(buffer.readByteArray())
                if (total > 0) onProgress(received.toFloat() / total)
            }
            out.toByteArray()
        }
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
                val message = runCatching { JSONObject(bytes.decodeToString()).getString("error") }
                    .getOrDefault("HTTP ${response.code}")
                throw ApiException(response.code, message)
            }
            bytes
        }
    }

    private companion object {
        val JSON = "application/json".toMediaType()
        val BINARY = "application/octet-stream".toMediaType()
    }
}
