package app.kuantum.core

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import java.io.File
import net.zetetic.database.sqlcipher.SQLiteDatabase
import net.zetetic.database.sqlcipher.SQLiteOpenHelper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onSubscription

object Status {
    const val FAILED = -1
    const val PENDING = 0
    const val SENT = 1
    const val DELIVERED = 2
    const val READ = 3
}

object Kind {
    const val TEXT = 0
    const val SYSTEM = 1
}

object AttachmentState {
    const val FAILED = -1
    const val UPLOADING = 0
    const val REMOTE = 1 // on the server, not downloaded yet
    const val DOWNLOADING = 2
    const val READY = 3 // encrypted blob stored locally
}

/** How an attachment blob is encrypted: 1 = one AES-GCM block (alpha.1/2), 2 = streamed chunks. */
object AttachmentFormat {
    const val SINGLE = 1
    const val STREAM = 2
}

/** A photo, file or voice message. The encrypted blob lives in files/attachments/<message id>. */
data class Attachment(
    val id: String?, // server id; null until uploaded
    val key: ByteArray,
    val digest: ByteArray,
    val size: Long,
    val mime: String,
    val name: String?,
    val width: Int?,
    val height: Int?,
    val thumbnail: ByteArray?,
    val state: Int,
    val format: Int = AttachmentFormat.SINGLE,
    val durationMs: Long? = null, // voice messages
    val waveform: ByteArray? = null, // voice messages: loudness samples, 0..255
) {
    val isImage: Boolean get() = mime.startsWith("image/")
    val isVoice: Boolean get() = mime.startsWith("audio/") && durationMs != null
}

/** An emoji reaction; [mine] is ours, otherwise it's from the chat partner. */
data class Reaction(val emoji: String, val mine: Boolean)

data class Message(
    val id: String,
    val chat: String,
    val outgoing: Boolean,
    val body: String,
    val sentAt: Long,
    val status: Int,
    val replyTo: String? = null,
    val replyPreview: String? = null,
    val kind: Int = Kind.TEXT,
    val attachment: Attachment? = null,
    val reactions: List<Reaction> = emptyList(),
)

/** One-line description for chat lists, replies and notifications. */
fun previewText(body: String, mime: String?, name: String?): String = when {
    mime == null -> body
    mime.startsWith("image/") -> if (body.isBlank()) "📷 Photo" else "📷 $body"
    mime.startsWith("audio/") && name == VOICE_NAME -> "🎤 Voice message"
    else -> if (body.isBlank()) "📎 ${name ?: "File"}" else "📎 $body"
}

/** File name given to recorded voice messages (also how previews recognise them). */
const val VOICE_NAME = "Voice message.m4a"

val Message.preview: String get() = previewText(body, attachment?.mime, attachment?.name)

data class Contact(val username: String, val identityKey: ByteArray?, val verified: Boolean, val profile: Profile? = null) {
    val displayName: String get() = displayName(username, profile)
}

data class ChatSummary(
    val username: String,
    val verified: Boolean,
    val lastBody: String?,
    val lastOutgoing: Boolean,
    val lastStatus: Int,
    val lastKind: Int,
    val lastAt: Long,
    val unread: Int,
    val name: String? = null,
    val photo: ByteArray? = null,
) {
    val displayName: String get() = name?.takeIf { it.isNotBlank() } ?: username
}

/** A message matching a search, for the results list. */
data class SearchHit(val id: String, val chat: String, val name: String, val photo: ByteArray?, val body: String, val sentAt: Long, val outgoing: Boolean)

class PendingSend(val clientSeq: Long, val chat: String, val envelope: ByteArray)

/** An encrypted control message (receipt, reaction, profile) waiting for the server to confirm it. */
class OutboxEntry(val clientSeq: Long, val chat: String, val envelope: ByteArray, val profileVersion: Long?)

/**
 * Local message store: SQLite encrypted with SQLCipher (AES-256, per-page HMAC) in WAL mode.
 * The 256-bit key is random, sealed by the Android Keystore (see [AppContainer]).
 * Session state inside it is additionally sealed by [SecureStore].
 *
 * Reads are Flows that re-run only when a write touches what they show: every write names the
 * keys it invalidates ([CHATS], [CONTACTS], [messagesKey] of one chat, ...), so a receipt in one
 * chat doesn't re-query the others.
 */
class Database private constructor(context: Context, rawKey: ByteArray) :
    SQLiteOpenHelper(context, NAME, rawKey, null, VERSION, 0, null, null, true) {
    private val invalidations = MutableSharedFlow<Set<String>>(extraBufferCapacity = 64, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    override fun onConfigure(db: SQLiteDatabase) {
        db.execSQL("PRAGMA foreign_keys = ON")
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """CREATE TABLE contacts (
                username TEXT PRIMARY KEY,
                identity_key BLOB,
                session BLOB,
                previous_session BLOB,
                verified INTEGER NOT NULL DEFAULT 0,
                created_at INTEGER NOT NULL)""",
        )
        db.execSQL(
            """CREATE TABLE messages (
                id TEXT PRIMARY KEY,
                chat TEXT NOT NULL REFERENCES contacts(username) ON DELETE CASCADE,
                outgoing INTEGER NOT NULL,
                body TEXT NOT NULL,
                sent_at INTEGER NOT NULL,
                status INTEGER NOT NULL,
                reply_to TEXT,
                reply_preview TEXT,
                kind INTEGER NOT NULL DEFAULT 0,
                read INTEGER NOT NULL DEFAULT 0,
                client_seq INTEGER,
                envelope BLOB)""",
        )
        addAttachmentColumns(db)
        addProfiles(db)
        db.execSQL("CREATE INDEX messages_by_chat ON messages (chat, sent_at)")
        db.execSQL("CREATE INDEX messages_by_seq ON messages (client_seq)")
        db.execSQL("CREATE TABLE processed (server_id INTEGER PRIMARY KEY, at INTEGER NOT NULL)")
        addVersion4(db)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) addAttachmentColumns(db)
        if (oldVersion < 3) addProfiles(db)
        if (oldVersion < 4) addVersion4(db)
    }

    /** Profiles (our own under our username) and the version of ours each contact has. */
    private fun addProfiles(db: SQLiteDatabase) {
        db.execSQL(
            """CREATE TABLE profiles (
                username TEXT PRIMARY KEY,
                name TEXT NOT NULL,
                about TEXT NOT NULL,
                birthday TEXT,
                photo BLOB,
                updated_at INTEGER NOT NULL)""",
        )
        db.execSQL("ALTER TABLE contacts ADD COLUMN profile_shared_at INTEGER NOT NULL DEFAULT 0")
    }

    private fun addAttachmentColumns(db: SQLiteDatabase) {
        listOf(
            "att_id TEXT", "att_key BLOB", "att_digest BLOB", "att_size INTEGER", "att_mime TEXT",
            "att_name TEXT", "att_width INTEGER", "att_height INTEGER", "att_thumb BLOB", "att_state INTEGER",
        ).forEach { db.execSQL("ALTER TABLE messages ADD COLUMN $it") }
    }

    /** Reactions, voice messages, streamed attachments, access keys and the control-message outbox. */
    private fun addVersion4(db: SQLiteDatabase) {
        db.execSQL(
            """CREATE TABLE reactions (
                message_id TEXT NOT NULL REFERENCES messages(id) ON DELETE CASCADE,
                chat TEXT NOT NULL,
                reactor TEXT NOT NULL, -- '' for us, otherwise the chat partner
                emoji TEXT NOT NULL,
                at INTEGER NOT NULL,
                PRIMARY KEY (message_id, reactor))""",
        )
        db.execSQL("CREATE INDEX reactions_by_chat ON reactions (chat)")
        listOf("att_format INTEGER NOT NULL DEFAULT 1", "att_duration INTEGER", "att_waveform BLOB")
            .forEach { db.execSQL("ALTER TABLE messages ADD COLUMN $it") }
        db.execSQL("ALTER TABLE profiles ADD COLUMN access_key BLOB")
        db.execSQL(
            """CREATE TABLE outbox (
                client_seq INTEGER PRIMARY KEY,
                chat TEXT NOT NULL REFERENCES contacts(username) ON DELETE CASCADE,
                envelope BLOB NOT NULL,
                profile_version INTEGER)""",
        )
    }

    /** A Flow of [query] that re-runs when a write invalidates any of [keys]. */
    private fun <T> observe(vararg keys: String, query: () -> T): Flow<T> =
        invalidations
            // Subscribed before the first query runs, so no write can slip in between.
            .onSubscription { emit(setOf(ALL)) }
            .filter { changed -> ALL in changed || keys.any { it in changed } }
            .buffer(1, BufferOverflow.DROP_OLDEST) // a burst of writes costs one re-query
            .map { query() }
            .distinctUntilChanged()
            .flowOn(Dispatchers.IO)

    // ---- Reads ----

    fun chats(): Flow<List<ChatSummary>> = observe(CHATS) {
        readableDatabase.rawQuery(
            """SELECT c.username, c.verified, m.body, m.outgoing, m.status, m.kind,
                      COALESCE(m.sent_at, c.created_at) AS at,
                      (SELECT COUNT(*) FROM messages u WHERE u.chat = c.username AND u.outgoing = 0 AND u.read = 0),
                      m.att_mime, m.att_name, p.name, p.photo
               FROM contacts c
               LEFT JOIN profiles p ON p.username = c.username
               LEFT JOIN messages m ON m.rowid =
                   (SELECT rowid FROM messages WHERE chat = c.username ORDER BY sent_at DESC, rowid DESC LIMIT 1)
               ORDER BY at DESC""",
            emptyArray<String>(),
        ).use { c ->
            c.map {
                ChatSummary(
                    username = c.getString(0),
                    verified = c.getInt(1) == 1,
                    lastBody = c.getStringOrNull(2)?.let { previewText(it, c.getStringOrNull(8), c.getStringOrNull(9)) },
                    lastOutgoing = c.getInt(3) == 1,
                    lastStatus = c.getInt(4),
                    lastKind = c.getInt(5),
                    lastAt = c.getLong(6),
                    unread = c.getInt(7),
                    name = c.getStringOrNull(10),
                    photo = c.getBlobOrNull(11),
                )
            }
        }
    }

    /** The newest [limit] messages of [chat], newest first, with their reactions. */
    fun messages(chat: String, limit: Int): Flow<List<Message>> = observe(messagesKey(chat)) {
        val messages = readableDatabase.rawQuery(
            "SELECT $MESSAGE_COLUMNS FROM messages WHERE chat = ? ORDER BY sent_at DESC, rowid DESC LIMIT ?",
            arrayOf(chat, limit.toString()),
        ).use { c -> c.map { c.toMessage() } }
        val reactions = HashMap<String, MutableList<Reaction>>()
        readableDatabase.rawQuery("SELECT message_id, reactor, emoji FROM reactions WHERE chat = ? ORDER BY at", arrayOf(chat))
            .use { c -> while (c.moveToNext()) reactions.getOrPut(c.getString(0)) { ArrayList(2) } += Reaction(c.getString(2), c.getString(1).isEmpty()) }
        if (reactions.isEmpty()) messages else messages.map { m -> reactions[m.id]?.let { m.copy(reactions = it) } ?: m }
    }

    /** How many messages of [chat] are newer than [id], i.e. its index in [messages]. */
    fun messagePosition(chat: String, id: String): Int? =
        readableDatabase.rawQuery(
            """SELECT COUNT(*) FROM messages m, (SELECT sent_at, rowid AS r FROM messages WHERE id = ? AND chat = ?) t
               WHERE m.chat = ? AND (m.sent_at > t.sent_at OR (m.sent_at = t.sent_at AND m.rowid > t.r))""",
            arrayOf(id, chat, chat),
        ).use { c -> if (c.moveToFirst() && exists(id)) c.getInt(0) else null }

    private fun exists(id: String) = readableDatabase.rawQuery("SELECT 1 FROM messages WHERE id = ?", arrayOf(id)).use { it.moveToFirst() }

    /** Text messages and captions containing [query] across all chats, newest first. */
    fun search(query: String, limit: Int = 60): List<SearchHit> =
        readableDatabase.rawQuery(
            """SELECT m.id, m.chat, COALESCE(NULLIF(p.name, ''), m.chat), p.photo, m.body, m.sent_at, m.outgoing
               FROM messages m LEFT JOIN profiles p ON p.username = m.chat
               WHERE m.kind = ? AND m.body LIKE ? ESCAPE '\' ORDER BY m.sent_at DESC LIMIT ?""",
            arrayOf(Kind.TEXT.toString(), likePattern(query), limit.toString()),
        ).use { c -> c.map { SearchHit(c.getString(0), c.getString(1), c.getString(2), c.getBlobOrNull(3), c.getString(4), c.getLong(5), c.getInt(6) == 1) } }

    /** Ids of messages in [chat] containing [query], newest first. */
    fun searchChat(chat: String, query: String): List<String> =
        readableDatabase.rawQuery(
            "SELECT id FROM messages WHERE chat = ? AND kind = ? AND body LIKE ? ESCAPE '\\' ORDER BY sent_at DESC, rowid DESC LIMIT 500",
            arrayOf(chat, Kind.TEXT.toString(), likePattern(query)),
        ).use { c -> c.map { c.getString(0) } }

    fun contacts(): Flow<List<Contact>> = observe(CONTACTS) {
        readableDatabase.rawQuery(
            "SELECT $CONTACT_COLUMNS FROM contacts c LEFT JOIN profiles p ON p.username = c.username " +
                "ORDER BY COALESCE(NULLIF(p.name, ''), c.username) COLLATE NOCASE",
            emptyArray<String>(),
        ).use { c -> c.map { c.toContact() } }
    }

    fun contactFlow(username: String): Flow<Contact?> = observe(contactKey(username)) { contact(username) }

    fun contact(username: String): Contact? =
        readableDatabase.rawQuery(
            "SELECT $CONTACT_COLUMNS FROM contacts c LEFT JOIN profiles p ON p.username = c.username WHERE c.username = ?",
            arrayOf(username),
        ).use { c -> if (c.moveToFirst()) c.toContact() else null }

    fun profile(username: String): Profile? =
        readableDatabase.rawQuery("SELECT $PROFILE_COLUMNS FROM profiles p WHERE username = ?", arrayOf(username))
            .use { c -> if (c.moveToFirst()) c.toProfile(0) else null }

    fun profileFlow(username: String): Flow<Profile?> = observe(profileKey(username)) { profile(username) }

    /** Contacts we have written to that don't have version [version] of our profile yet. */
    fun contactsNeedingProfile(version: Long): List<String> =
        readableDatabase.rawQuery(
            """SELECT username FROM contacts c
               WHERE session IS NOT NULL AND profile_shared_at < ?
                 AND (profile_shared_at > 0 OR EXISTS (SELECT 1 FROM messages WHERE chat = c.username AND outgoing = 1))""",
            arrayOf(version.toString()),
        ).use { c -> c.map { c.getString(0) } }

    /** (current, previous) sealed session blobs. */
    fun sessions(username: String): Pair<ByteArray?, ByteArray?> =
        readableDatabase.rawQuery("SELECT session, previous_session FROM contacts WHERE username = ?", arrayOf(username))
            .use { c -> if (c.moveToFirst()) c.getBlobOrNull(0) to c.getBlobOrNull(1) else null to null }

    fun pendingSends(): List<PendingSend> =
        readableDatabase.rawQuery(
            "SELECT client_seq, chat, envelope FROM messages WHERE status = ? AND envelope IS NOT NULL ORDER BY sent_at",
            arrayOf(Status.PENDING.toString()),
        ).use { c -> c.map { PendingSend(c.getLong(0), c.getString(1), c.getBlob(2)) } }

    fun outbox(): List<OutboxEntry> =
        readableDatabase.rawQuery("SELECT client_seq, chat, envelope, profile_version FROM outbox ORDER BY client_seq", emptyArray<String>())
            .use { c -> c.map { OutboxEntry(c.getLong(0), c.getString(1), c.getBlob(2), if (c.isNull(3)) null else c.getLong(3)) } }

    /** Outgoing uploads / incoming downloads that were still running when the app stopped. */
    fun interruptedTransfers(): List<Message> =
        readableDatabase.rawQuery(
            "SELECT $MESSAGE_COLUMNS FROM messages WHERE att_state IN (?, ?) AND status != ?",
            arrayOf(AttachmentState.UPLOADING.toString(), AttachmentState.DOWNLOADING.toString(), Status.FAILED.toString()),
        ).use { c -> c.map { c.toMessage() } }

    fun unreadIncoming(chat: String): List<String> =
        readableDatabase.rawQuery("SELECT id FROM messages WHERE chat = ? AND outgoing = 0 AND read = 0", arrayOf(chat))
            .use { c -> c.map { c.getString(0) } }

    /** Newest unread incoming messages (oldest first), for the notification. */
    fun unreadBodies(chat: String, limit: Int = 6): List<String> =
        readableDatabase.rawQuery(
            "SELECT body, att_mime, att_name FROM messages WHERE chat = ? AND outgoing = 0 AND read = 0 AND kind = ? ORDER BY sent_at DESC LIMIT ?",
            arrayOf(chat, Kind.TEXT.toString(), limit.toString()),
        ).use { c -> c.map { previewText(c.getString(0), c.getStringOrNull(1), c.getStringOrNull(2)) } }.reversed()

    /** Ids of messages in [chat] that have a local attachment blob (to delete with the chat). */
    fun attachmentMessageIds(chat: String): List<String> =
        readableDatabase.rawQuery("SELECT id FROM messages WHERE chat = ? AND att_mime IS NOT NULL", arrayOf(chat))
            .use { c -> c.map { c.getString(0) } }

    fun isProcessed(serverId: Long): Boolean =
        readableDatabase.rawQuery("SELECT 1 FROM processed WHERE server_id = ?", arrayOf(serverId.toString()))
            .use { it.moveToFirst() }

    private fun chatOf(messageId: String): String? =
        readableDatabase.rawQuery("SELECT chat FROM messages WHERE id = ?", arrayOf(messageId))
            .use { if (it.moveToFirst()) it.getString(0) else null }

    private fun chatOfSeq(clientSeq: Long): String? =
        readableDatabase.rawQuery("SELECT chat FROM messages WHERE client_seq = ?", arrayOf(clientSeq.toString()))
            .use { if (it.moveToFirst()) it.getString(0) else null }

    // ---- Writes ----

    fun ensureContact(username: String, identityKey: ByteArray?) = write(CHATS, CONTACTS, contactKey(username)) {
        insertWithOnConflict(
            "contacts",
            null,
            ContentValues().apply {
                put("username", username)
                put("identity_key", identityKey)
                put("created_at", System.currentTimeMillis())
            },
            SQLiteDatabase.CONFLICT_IGNORE,
        )
        if (identityKey != null) {
            update("contacts", ContentValues().apply { put("identity_key", identityKey) }, "username = ?", arrayOf(username))
        }
    }

    fun saveSessions(username: String, current: ByteArray, previous: ByteArray?) = write {
        update(
            "contacts",
            ContentValues().apply {
                put("session", current)
                put("previous_session", previous)
            },
            "username = ?",
            arrayOf(username),
        )
    }

    /** Forgets sessions that can no longer be read (e.g. made by an older protocol version). */
    fun clearSessions(username: String) = write {
        execSQL("UPDATE contacts SET session = NULL, previous_session = NULL WHERE username = ?", arrayOf(username))
    }

    /** Stores a profile unless we already have the same or a newer version. */
    fun saveProfile(username: String, p: Profile) = write(CHATS, CONTACTS, profileKey(username), contactKey(username)) {
        execSQL(
            """INSERT INTO profiles (username, name, about, birthday, photo, updated_at, access_key) VALUES (?, ?, ?, ?, ?, ?, ?)
               ON CONFLICT(username) DO UPDATE SET name = excluded.name, about = excluded.about, birthday = excluded.birthday,
                   photo = excluded.photo, updated_at = excluded.updated_at, access_key = excluded.access_key
               WHERE excluded.updated_at > profiles.updated_at""",
            arrayOf<Any?>(username, p.name, p.about, p.birthday, p.photo, p.updatedAt, p.accessKey),
        )
    }

    fun setProfileShared(username: String, version: Long) = write {
        execSQL(
            "UPDATE contacts SET profile_shared_at = ? WHERE username = ? AND profile_shared_at < ?",
            arrayOf<Any>(version, username, version),
        )
    }

    fun setVerified(username: String, verified: Boolean) = write(CHATS, CONTACTS, contactKey(username)) {
        update("contacts", ContentValues().apply { put("verified", if (verified) 1 else 0) }, "username = ?", arrayOf(username))
    }

    /** Returns false if a message with this id already exists. */
    fun insertMessage(m: Message, clientSeq: Long? = null, envelope: ByteArray? = null): Boolean = write(CHATS, messagesKey(m.chat)) {
        insertWithOnConflict(
            "messages",
            null,
            ContentValues().apply {
                put("id", m.id)
                put("chat", m.chat)
                put("outgoing", if (m.outgoing) 1 else 0)
                put("body", m.body)
                put("sent_at", m.sentAt)
                put("status", m.status)
                put("reply_to", m.replyTo)
                put("reply_preview", m.replyPreview)
                put("kind", m.kind)
                put("read", if (m.outgoing || m.kind == Kind.SYSTEM) 1 else 0)
                put("client_seq", clientSeq)
                put("envelope", envelope)
                m.attachment?.let { a ->
                    put("att_id", a.id)
                    put("att_key", a.key)
                    put("att_digest", a.digest)
                    put("att_size", a.size)
                    put("att_mime", a.mime)
                    put("att_name", a.name)
                    put("att_width", a.width)
                    put("att_height", a.height)
                    put("att_thumb", a.thumbnail)
                    put("att_state", a.state)
                    put("att_format", a.format)
                    put("att_duration", a.durationMs)
                    put("att_waveform", a.waveform)
                }
            },
            SQLiteDatabase.CONFLICT_IGNORE,
        ) != -1L
    }

    fun markSent(clientSeq: Long) = writeFor(chatOfSeq(clientSeq)) {
        execSQL(
            "UPDATE messages SET status = ?, envelope = NULL WHERE client_seq = ? AND status = ?",
            arrayOf<Any>(Status.SENT, clientSeq, Status.PENDING),
        )
    }

    fun markFailed(clientSeq: Long) = writeFor(chatOfSeq(clientSeq)) {
        execSQL("UPDATE messages SET status = ?, envelope = NULL WHERE client_seq = ?", arrayOf<Any>(Status.FAILED, clientSeq))
    }

    /** An already-inserted outgoing message has been encrypted and is ready to transmit. */
    fun setOutgoingEnvelope(id: String, clientSeq: Long, envelope: ByteArray) = writeFor(chatOf(id)) {
        update(
            "messages",
            ContentValues().apply {
                put("client_seq", clientSeq)
                put("envelope", envelope)
                put("status", Status.PENDING)
            },
            "id = ?",
            arrayOf(id),
        )
    }

    fun resetForRetry(id: String) = writeFor(chatOf(id)) {
        execSQL("UPDATE messages SET status = ? WHERE id = ?", arrayOf<Any>(Status.PENDING, id))
    }

    fun setAttachmentState(messageId: String, state: Int, serverId: String? = null) = writeFor(chatOf(messageId)) {
        val values = ContentValues().apply {
            put("att_state", state)
            if (serverId != null) put("att_id", serverId)
        }
        update("messages", values, "id = ?", arrayOf(messageId))
    }

    fun setFailed(id: String) = writeFor(chatOf(id)) {
        execSQL("UPDATE messages SET status = ?, envelope = NULL WHERE id = ?", arrayOf<Any>(Status.FAILED, id))
    }

    /** Receipts only move an outgoing message forward (sent -> delivered -> read). */
    fun applyReceipt(chat: String, ids: List<String>, status: Int) = write(CHATS, messagesKey(chat)) {
        ids.forEach { id ->
            execSQL(
                "UPDATE messages SET status = ? WHERE id = ? AND chat = ? AND outgoing = 1 AND status >= ? AND status < ?",
                arrayOf<Any>(status, id, chat, Status.SENT, status),
            )
        }
    }

    /**
     * Sets (or with an empty [emoji], removes) a reaction. [reactor] is '' for us. Only messages of
     * [chat] can be reacted to, so a contact can't touch another chat's messages.
     */
    fun setReaction(chat: String, messageId: String, reactor: String, emoji: String) = write(messagesKey(chat)) {
        if (emoji.isEmpty()) {
            execSQL("DELETE FROM reactions WHERE message_id = ? AND reactor = ? AND chat = ?", arrayOf(messageId, reactor, chat))
        } else {
            execSQL(
                """INSERT OR REPLACE INTO reactions (message_id, chat, reactor, emoji, at)
                   SELECT ?, ?, ?, ?, ? WHERE EXISTS (SELECT 1 FROM messages WHERE id = ? AND chat = ?)""",
                arrayOf<Any>(messageId, chat, reactor, emoji, System.currentTimeMillis(), messageId, chat),
            )
        }
    }

    fun markRead(chat: String) = write(CHATS) {
        execSQL("UPDATE messages SET read = 1 WHERE chat = ? AND read = 0", arrayOf(chat))
    }

    fun markProcessed(serverId: Long) = write {
        execSQL("INSERT OR IGNORE INTO processed (server_id, at) VALUES (?, ?)", arrayOf<Any>(serverId, System.currentTimeMillis()))
    }

    fun addToOutbox(clientSeq: Long, chat: String, envelope: ByteArray, profileVersion: Long?) = write {
        execSQL(
            "INSERT OR REPLACE INTO outbox (client_seq, chat, envelope, profile_version) VALUES (?, ?, ?, ?)",
            arrayOf<Any?>(clientSeq, chat, envelope, profileVersion),
        )
    }

    /** Removes a confirmed (or rejected) control message; returns it if it was in the outbox. */
    fun takeFromOutbox(clientSeq: Long): OutboxEntry? = write {
        rawQuery("SELECT client_seq, chat, envelope, profile_version FROM outbox WHERE client_seq = ?", arrayOf(clientSeq.toString()))
            .use { c -> if (c.moveToFirst()) OutboxEntry(c.getLong(0), c.getString(1), c.getBlob(2), if (c.isNull(3)) null else c.getLong(3)) else null }
            ?.also { delete("outbox", "client_seq = ?", arrayOf(clientSeq.toString())) }
    }

    fun deleteMessage(id: String) = writeFor(chatOf(id)) { delete("messages", "id = ?", arrayOf(id)) }

    fun clearChat(chat: String) = write(CHATS, messagesKey(chat)) { delete("messages", "chat = ?", arrayOf(chat)) }

    /** Runs [block] in one transaction, then re-runs the reads that show any of [keys]. */
    private fun <T> write(vararg keys: String, block: SQLiteDatabase.() -> T): T {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val result = db.block()
            db.setTransactionSuccessful()
            return result
        } finally {
            db.endTransaction()
            if (keys.isNotEmpty()) invalidations.tryEmit(keys.toSet())
        }
    }

    /** A write to one message: refreshes that message's chat (or everything if it's unknown). */
    private fun <T> writeFor(chat: String?, block: SQLiteDatabase.() -> T): T =
        if (chat != null) write(CHATS, messagesKey(chat), block = block) else write(ALL, block = block)

    companion object {
        const val NAME = "kuantum.db"
        private const val VERSION = 4
        private val SQLITE_HEADER = "SQLite format 3\u0000".toByteArray()

        private const val ALL = "*"
        private const val CHATS = "chats"
        private const val CONTACTS = "contacts"
        private fun messagesKey(chat: String) = "m:$chat"
        private fun contactKey(username: String) = "c:$username"
        private fun profileKey(username: String) = "p:$username"

        private fun likePattern(query: String) =
            "%" + query.trim().replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%"

        /** Opens the encrypted database, first encrypting a database left by an older version. */
        fun open(context: Context, key: ByteArray): Database {
            require(key.size == 32)
            System.loadLibrary("sqlcipher")
            // Raw-key form: the key is already random, so skip SQLCipher's PBKDF2 stretching.
            val rawKey = "x'${key.joinToString("") { "%02x".format(it) }}'"
            encryptLegacyPlaintext(context, rawKey)
            return Database(context, rawKey.toByteArray())
        }

        /** Copies an unencrypted database into an encrypted one (sqlcipher_export) and swaps it in. */
        private fun encryptLegacyPlaintext(context: Context, rawKey: String) {
            val file = context.getDatabasePath(NAME)
            if (!file.isPlaintextSqlite()) return
            val encrypted = context.getDatabasePath("$NAME.encrypting")
            context.deleteDatabase(encrypted.name)
            // CREATE_IF_NECESSARY: an ATTACHed database inherits the connection's open flags.
            val flags = SQLiteDatabase.OPEN_READWRITE or SQLiteDatabase.CREATE_IF_NECESSARY
            val plain = SQLiteDatabase.openDatabase(file.path, "", null, flags, null, null)
            try {
                // Key bound as a parameter so it never appears in SQL text or SQLite's error log.
                plain.execSQL("ATTACH DATABASE ? AS encrypted KEY ?", arrayOf<Any>(encrypted.path, rawKey))
                plain.rawQuery("SELECT sqlcipher_export('encrypted')", emptyArray<String>()).use { it.moveToFirst() }
                // Keep the old schema version so onUpgrade still runs on the encrypted copy.
                val version = plain.rawQuery("PRAGMA user_version", emptyArray<String>()).use { if (it.moveToFirst()) it.getInt(0) else 0 }
                plain.execSQL("PRAGMA encrypted.user_version = $version")
                plain.execSQL("DETACH DATABASE encrypted")
            } finally {
                plain.close()
            }
            context.deleteDatabase(NAME) // also removes the -wal / -shm files
            check(encrypted.renameTo(file)) { "could not replace the database" }
        }

        private fun File.isPlaintextSqlite(): Boolean =
            exists() && length() >= SQLITE_HEADER.size &&
                inputStream().use { it.readNBytesCompat(SQLITE_HEADER.size) }.contentEquals(SQLITE_HEADER)

        private fun java.io.InputStream.readNBytesCompat(n: Int): ByteArray {
            val out = ByteArray(n)
            var read = 0
            while (read < n) {
                val r = read(out, read, n - read)
                if (r < 0) break
                read += r
            }
            return out
        }
    }
}

private inline fun <T> Cursor.map(transform: () -> T): List<T> {
    val out = ArrayList<T>(count)
    while (moveToNext()) out += transform()
    return out
}

private fun Cursor.getStringOrNull(i: Int): String? = if (isNull(i)) null else getString(i)
private fun Cursor.getBlobOrNull(i: Int): ByteArray? = if (isNull(i)) null else getBlob(i)
private fun Cursor.getIntOrNull(i: Int): Int? = if (isNull(i)) null else getInt(i)
private fun Cursor.getLongOrNull(i: Int): Long? = if (isNull(i)) null else getLong(i)

private const val PROFILE_COLUMNS = "p.name, p.about, p.birthday, p.photo, p.updated_at, p.access_key"

/** Reads [PROFILE_COLUMNS] starting at column [at]. */
private fun Cursor.toProfile(at: Int) =
    Profile(getString(at), getString(at + 1), getStringOrNull(at + 2), getBlobOrNull(at + 3), getLong(at + 4), getBlobOrNull(at + 5))

private const val CONTACT_COLUMNS = "c.username, c.identity_key, c.verified, $PROFILE_COLUMNS"

private fun Cursor.toContact() = Contact(
    username = getString(0),
    identityKey = getBlobOrNull(1),
    verified = getInt(2) == 1,
    profile = if (isNull(7)) null else toProfile(3),
)

private const val MESSAGE_COLUMNS =
    "id, chat, outgoing, body, sent_at, status, reply_to, reply_preview, kind, " +
        "att_id, att_key, att_digest, att_size, att_mime, att_name, att_width, att_height, att_thumb, att_state, " +
        "att_format, att_duration, att_waveform"

private fun Cursor.toMessage() = Message(
    id = getString(0),
    chat = getString(1),
    outgoing = getInt(2) == 1,
    body = getString(3),
    sentAt = getLong(4),
    status = getInt(5),
    replyTo = getStringOrNull(6),
    replyPreview = getStringOrNull(7),
    kind = getInt(8),
    attachment = getStringOrNull(13)?.let { mime ->
        Attachment(
            id = getStringOrNull(9),
            key = getBlob(10),
            digest = getBlob(11),
            size = getLong(12),
            mime = mime,
            name = getStringOrNull(14),
            width = getIntOrNull(15),
            height = getIntOrNull(16),
            thumbnail = getBlobOrNull(17),
            state = getInt(18),
            format = getInt(19),
            durationMs = getLongOrNull(20),
            waveform = getBlobOrNull(21),
        )
    },
)
