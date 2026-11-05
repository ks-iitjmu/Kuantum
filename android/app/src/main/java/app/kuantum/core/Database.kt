package app.kuantum.core

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import java.io.File
import net.zetetic.database.sqlcipher.SQLiteDatabase
import net.zetetic.database.sqlcipher.SQLiteOpenHelper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map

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

/** A photo or file. The encrypted blob lives in files/attachments/<message id>. */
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
) {
    val isImage: Boolean get() = mime.startsWith("image/")
}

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
)

/** One-line description for chat lists, replies and notifications. */
fun previewText(body: String, mime: String?, name: String?): String = when {
    mime == null -> body
    mime.startsWith("image/") -> if (body.isBlank()) "📷 Photo" else "📷 $body"
    else -> if (body.isBlank()) "📎 ${name ?: "File"}" else "📎 $body"
}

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

class PendingSend(val clientSeq: Long, val chat: String, val envelope: ByteArray)

/**
 * Local message store: SQLite encrypted with SQLCipher (AES-256, per-page HMAC) in WAL mode.
 * The 256-bit key is random, sealed by the Android Keystore (see [AppContainer]).
 * Session state inside it is additionally sealed by [SecureStore].
 * Reads are exposed as Flows that re-query whenever anything is written.
 */
class Database private constructor(context: Context, rawKey: ByteArray) :
    SQLiteOpenHelper(context, NAME, rawKey, null, VERSION, 0, null, null, true) {
    private val changes = MutableStateFlow(0L)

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
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) addAttachmentColumns(db)
        if (oldVersion < 3) addProfiles(db)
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

    private fun changed() {
        changes.value++
    }

    private fun <T> observe(query: () -> T): Flow<T> =
        changes.map { query() }.distinctUntilChanged().flowOn(Dispatchers.IO)

    // ---- Reads ----

    fun chats(): Flow<List<ChatSummary>> = observe {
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

    fun messages(chat: String): Flow<List<Message>> = observe {
        readableDatabase.rawQuery(
            "SELECT $MESSAGE_COLUMNS FROM messages WHERE chat = ? ORDER BY sent_at DESC, rowid DESC",
            arrayOf(chat),
        ).use { c -> c.map { c.toMessage() } }
    }

    fun contacts(): Flow<List<Contact>> = observe {
        readableDatabase.rawQuery(
            "SELECT $CONTACT_COLUMNS FROM contacts c LEFT JOIN profiles p ON p.username = c.username " +
                "ORDER BY COALESCE(NULLIF(p.name, ''), c.username) COLLATE NOCASE",
            emptyArray<String>(),
        ).use { c -> c.map { c.toContact() } }
    }

    fun contactFlow(username: String): Flow<Contact?> = observe { contact(username) }

    fun contact(username: String): Contact? =
        readableDatabase.rawQuery(
            "SELECT $CONTACT_COLUMNS FROM contacts c LEFT JOIN profiles p ON p.username = c.username WHERE c.username = ?",
            arrayOf(username),
        ).use { c -> if (c.moveToFirst()) c.toContact() else null }

    fun profile(username: String): Profile? =
        readableDatabase.rawQuery("SELECT name, about, birthday, photo, updated_at FROM profiles WHERE username = ?", arrayOf(username))
            .use { c ->
                if (c.moveToFirst()) Profile(c.getString(0), c.getString(1), c.getStringOrNull(2), c.getBlobOrNull(3), c.getLong(4)) else null
            }

    fun profileFlow(username: String): Flow<Profile?> = observe { profile(username) }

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

    // ---- Writes ----

    fun ensureContact(username: String, identityKey: ByteArray?) = write {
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

    /** Stores a profile unless we already have the same or a newer version. */
    fun saveProfile(username: String, p: Profile) = write {
        execSQL(
            """INSERT INTO profiles (username, name, about, birthday, photo, updated_at) VALUES (?, ?, ?, ?, ?, ?)
               ON CONFLICT(username) DO UPDATE SET name = excluded.name, about = excluded.about, birthday = excluded.birthday,
                   photo = excluded.photo, updated_at = excluded.updated_at
               WHERE excluded.updated_at > profiles.updated_at""",
            arrayOf<Any?>(username, p.name, p.about, p.birthday, p.photo, p.updatedAt),
        )
    }

    fun setProfileShared(username: String, version: Long) = write {
        execSQL(
            "UPDATE contacts SET profile_shared_at = ? WHERE username = ? AND profile_shared_at < ?",
            arrayOf<Any>(version, username, version),
        )
    }

    fun setVerified(username: String, verified: Boolean) = write {
        update("contacts", ContentValues().apply { put("verified", if (verified) 1 else 0) }, "username = ?", arrayOf(username))
    }

    /** Returns false if a message with this id already exists. */
    fun insertMessage(m: Message, clientSeq: Long? = null, envelope: ByteArray? = null): Boolean = write {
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
                }
            },
            SQLiteDatabase.CONFLICT_IGNORE,
        ) != -1L
    }

    fun markSent(clientSeq: Long) = write {
        execSQL(
            "UPDATE messages SET status = ?, envelope = NULL WHERE client_seq = ? AND status = ?",
            arrayOf<Any>(Status.SENT, clientSeq, Status.PENDING),
        )
    }

    fun markFailed(clientSeq: Long) = write {
        execSQL("UPDATE messages SET status = ?, envelope = NULL WHERE client_seq = ?", arrayOf<Any>(Status.FAILED, clientSeq))
    }

    /** An already-inserted outgoing message has been encrypted and is ready to transmit. */
    fun setOutgoingEnvelope(id: String, clientSeq: Long, envelope: ByteArray) = write {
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

    fun resetForRetry(id: String) = write {
        execSQL("UPDATE messages SET status = ? WHERE id = ?", arrayOf<Any>(Status.PENDING, id))
    }

    fun setAttachmentState(messageId: String, state: Int, serverId: String? = null) = write {
        val values = ContentValues().apply {
            put("att_state", state)
            if (serverId != null) put("att_id", serverId)
        }
        update("messages", values, "id = ?", arrayOf(messageId))
    }

    fun setFailed(id: String) = write {
        execSQL("UPDATE messages SET status = ?, envelope = NULL WHERE id = ?", arrayOf<Any>(Status.FAILED, id))
    }

    /** Receipts only move an outgoing message forward (sent -> delivered -> read). */
    fun applyReceipt(chat: String, ids: List<String>, status: Int) = write {
        ids.forEach { id ->
            execSQL(
                "UPDATE messages SET status = ? WHERE id = ? AND chat = ? AND outgoing = 1 AND status >= ? AND status < ?",
                arrayOf<Any>(status, id, chat, Status.SENT, status),
            )
        }
    }

    fun markRead(chat: String) = write {
        execSQL("UPDATE messages SET read = 1 WHERE chat = ? AND read = 0", arrayOf(chat))
    }

    fun markProcessed(serverId: Long) = write {
        execSQL("INSERT OR IGNORE INTO processed (server_id, at) VALUES (?, ?)", arrayOf<Any>(serverId, System.currentTimeMillis()))
    }

    fun deleteMessage(id: String) = write { delete("messages", "id = ?", arrayOf(id)) }

    fun clearChat(chat: String) = write { delete("messages", "chat = ?", arrayOf(chat)) }

    /** Runs [block] in one transaction and notifies observers. */
    fun <T> write(block: SQLiteDatabase.() -> T): T {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val result = db.block()
            db.setTransactionSuccessful()
            return result
        } finally {
            db.endTransaction()
            changed()
        }
    }

    companion object {
        const val NAME = "kuantum.db"
        private const val VERSION = 3
        private val SQLITE_HEADER = "SQLite format 3\u0000".toByteArray()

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

private const val MESSAGE_COLUMNS =
    "id, chat, outgoing, body, sent_at, status, reply_to, reply_preview, kind, " +
        "att_id, att_key, att_digest, att_size, att_mime, att_name, att_width, att_height, att_thumb, att_state"

private const val CONTACT_COLUMNS =
    "c.username, c.identity_key, c.verified, p.name, p.about, p.birthday, p.photo, p.updated_at"

private fun Cursor.toContact() = Contact(
    username = getString(0),
    identityKey = getBlobOrNull(1),
    verified = getInt(2) == 1,
    profile = if (isNull(7)) null else Profile(getString(3), getString(4), getStringOrNull(5), getBlobOrNull(6), getLong(7)),
)

private fun Cursor.getIntOrNull(i: Int): Int? = if (isNull(i)) null else getInt(i)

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
        )
    },
)
