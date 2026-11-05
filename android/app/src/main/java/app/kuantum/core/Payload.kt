package app.kuantum.core

import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject

/** What goes inside an encrypted envelope. The server never sees any of this. */
sealed interface Payload {
    data class Text(
        val id: String,
        val body: String,
        val replyTo: String?,
        val replyPreview: String?,
        val attachment: AttachmentRef? = null,
    ) : Payload

    data class Receipt(val status: Int, val ids: List<String>) : Payload
    data object Typing : Payload

    /** The sender's name, about, birthday and photo, sent to the people they chat with. */
    data class ProfileUpdate(val profile: Profile) : Payload

    /** Everything needed to fetch and decrypt an attachment; only ever sent end-to-end encrypted. */
    class AttachmentRef(
        val id: String,
        val key: ByteArray,
        val digest: ByteArray,
        val size: Long,
        val mime: String,
        val name: String?,
        val width: Int?,
        val height: Int?,
        val thumbnail: ByteArray?,
    ) {
        fun toAttachment(state: Int) = Attachment(id, key, digest, size, mime, name, width, height, thumbnail, state)

        companion object {
            fun from(a: Attachment): AttachmentRef? =
                a.id?.let { AttachmentRef(it, a.key, a.digest, a.size, a.mime, a.name, a.width, a.height, a.thumbnail) }
        }
    }

    fun encode(): ByteArray = when (this) {
        is Text -> JSONObject().put("type", "text").put("id", id).put("body", body).apply {
            replyTo?.let { put("replyTo", it).put("replyPreview", replyPreview) }
            attachment?.let { a ->
                put(
                    "attachment",
                    JSONObject()
                        .put("id", a.id)
                        .put("key", a.key.b64())
                        .put("digest", a.digest.b64())
                        .put("size", a.size)
                        .put("mime", a.mime)
                        .apply {
                            a.name?.let { put("name", it) }
                            a.width?.let { put("width", it) }
                            a.height?.let { put("height", it) }
                            a.thumbnail?.let { put("thumb", it.b64()) }
                        },
                )
            }
        }
        is Receipt -> JSONObject().put("type", "receipt").put("status", status).put("ids", JSONArray(ids))
        Typing -> JSONObject().put("type", "typing")
        is ProfileUpdate -> JSONObject().put("type", "profile")
            .put("name", profile.name)
            .put("about", profile.about)
            .put("updatedAt", profile.updatedAt)
            .apply {
                profile.birthday?.let { put("birthday", it) }
                profile.photo?.let { put("photo", it.b64()) }
            }
    }.toString().encodeToByteArray()

    companion object {
        fun decode(bytes: ByteArray): Payload? = runCatching {
            val json = JSONObject(bytes.decodeToString())
            when (json.getString("type")) {
                "text" -> Text(
                    id = json.getString("id"),
                    body = json.getString("body"),
                    replyTo = json.optString("replyTo").ifEmpty { null },
                    replyPreview = json.optString("replyPreview").ifEmpty { null },
                    attachment = json.optJSONObject("attachment")?.let { a ->
                        AttachmentRef(
                            id = a.getString("id"),
                            key = a.getString("key").unb64().also { require(it.size == 32) },
                            digest = a.getString("digest").unb64().also { require(it.size == 32) },
                            size = a.getLong("size"),
                            mime = a.getString("mime"),
                            name = a.optString("name").ifEmpty { null },
                            width = if (a.has("width")) a.getInt("width") else null,
                            height = if (a.has("height")) a.getInt("height") else null,
                            thumbnail = a.optString("thumb").ifEmpty { null }?.unb64(),
                        )
                    },
                )
                "receipt" -> json.getJSONArray("ids").let { ids ->
                    Receipt(json.getInt("status"), List(ids.length()) { ids.getString(it) })
                }
                "typing" -> Typing
                "profile" -> ProfileUpdate(
                    Profile(
                        name = json.getString("name").take(Profile.MAX_NAME),
                        about = json.optString("about").take(Profile.MAX_ABOUT),
                        birthday = json.optString("birthday").takeIf { Profile.isValidBirthday(it) },
                        photo = json.optString("photo").ifEmpty { null }?.unb64()?.takeIf { it.size <= Profile.MAX_PHOTO_BYTES },
                        updatedAt = json.getLong("updatedAt"),
                    ),
                )
                else -> null
            }
        }.getOrNull()
    }
}

private fun ByteArray.b64(): String = Base64.encodeToString(this, Base64.NO_WRAP)
private fun String.unb64(): ByteArray = Base64.decode(this, Base64.NO_WRAP)
