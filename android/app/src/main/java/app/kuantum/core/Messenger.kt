package app.kuantum.core

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.Uri
import android.util.Log
import app.kuantum.crypto.decryptAttachment
import app.kuantum.crypto.encryptAttachment
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.withContext
import app.kuantum.crypto.KuantumAccount
import app.kuantum.crypto.KuantumException
import app.kuantum.crypto.KuantumSession
import app.kuantum.crypto.isPrekeyEnvelope
import app.kuantum.crypto.prekeyEnvelopeIdentity
import app.kuantum.crypto.respond
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString

enum class ConnectionState { CONNECTING, ONLINE, OFFLINE }

/**
 * The messaging engine: keeps the WebSocket alive, encrypts/decrypts with the Rust protocol,
 * persists every state change, and handles receipts, typing and prekey maintenance.
 *
 * All protocol state is touched under [lock], and incoming frames are processed one at a time
 * in arrival order.
 */
class Messenger(
    context: Context,
    val db: Database,
    private val store: SecureStore,
    val api: Api,
    val username: String,
    private val account: KuantumAccount,
    private val scope: CoroutineScope,
    private val notifier: Notifier,
) {
    val identityKey: ByteArray = account.identityKey()

    private val resolver = context.contentResolver
    private val attachmentDir = File(context.filesDir, ATTACHMENT_DIR).apply { mkdirs() }
    private val openDir = File(context.cacheDir, OPEN_DIR)

    /** message id -> upload/download progress (0..1) for attachments in flight. */
    private val _transfers = MutableStateFlow<Map<String, Float>>(emptyMap())
    val transfers: StateFlow<Map<String, Float>> = _transfers.asStateFlow()
    private val inFlight = java.util.Collections.synchronizedSet(HashSet<String>())

    /** User-facing problems (e.g. a file that's too large), shown as a toast. */
    private val _errors = MutableSharedFlow<String>(extraBufferCapacity = 4)
    val errors: SharedFlow<String> = _errors

    private val _connection = MutableStateFlow(ConnectionState.CONNECTING)
    val connection: StateFlow<ConnectionState> = _connection.asStateFlow()

    /** username -> time their last typing indicator arrived. */
    private val _typing = MutableStateFlow<Map<String, Long>>(emptyMap())
    val typing: StateFlow<Map<String, Long>> = _typing.asStateFlow()

    /** Chat currently on screen (receives read receipts instead of notifications). */
    @Volatile var activeChat: String? = null
    @Volatile var inForeground: Boolean = false

    private val lock = Mutex()
    private val sessions = HashMap<String, SessionPair>()
    private val frames = Channel<ServerFrame>(Channel.UNLIMITED)
    private val wake = Channel<Unit>(Channel.CONFLATED)
    /** Whether a connection should be open (foreground, or syncing after a push). */
    private val wanted = MutableStateFlow(true)
    /** Fires when the server says the queue is empty (everything before it was processed). */
    private val drained = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    private val nextSeq = AtomicLong(System.currentTimeMillis() * 1000)
    private val lastTypingSent = HashMap<String, Long>()
    /** client seq -> (contact, version of our profile) for profile shares the server hasn't confirmed. */
    private val profileSends = java.util.concurrent.ConcurrentHashMap<Long, Pair<String, Long>>()
    @Volatile private var socket: WebSocket? = null
    private var job: Job? = null

    private val connectivity = context.getSystemService(ConnectivityManager::class.java)
    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) = reconnectNow()
    }

    /** The current session plus the one it replaced, which can still decrypt in-flight messages. */
    private class SessionPair(var current: KuantumSession, var previous: KuantumSession?)

    fun start() {
        if (job != null) return
        job = scope.launch {
            launch { for (frame in frames) handle(frame) }
            connectLoop()
        }
        runCatching { connectivity.registerDefaultNetworkCallback(networkCallback) }
    }

    fun stop() {
        runCatching { connectivity.unregisterNetworkCallback(networkCallback) }
        job?.cancel()
        socket?.close(1000, null)
    }

    fun reconnectNow() {
        wake.trySend(Unit)
    }

    /**
     * Opens or closes the connection. With push available the app disconnects in the background,
     * so the server wakes it with a push instead of queueing to a frozen process.
     */
    fun setConnected(connected: Boolean) {
        wanted.value = connected
        if (connected) reconnectNow()
    }

    /** Connects and waits until everything queued on the server has been received and decrypted. */
    suspend fun syncOnce(timeoutMs: Long): Boolean {
        if (_connection.value == ConnectionState.ONLINE) {
            delay(1_500) // already live; give in-flight frames a moment
            return true
        }
        return withTimeoutOrNull(timeoutMs) {
            coroutineScope {
                val done = async(start = CoroutineStart.UNDISPATCHED) { drained.first() }
                setConnected(true)
                done.await()
            }
        } != null
    }

    // ------------------------------------------------------------------------------------------
    // Public actions (safe to call from the UI; work runs on the app scope)

    fun send(chat: String, body: String, replyTo: Message? = null) {
        scope.launch { lock.withLock { sendText(chat, body, replyTo?.id, replyTo?.preview?.take(120)) } }
    }

    /**
     * Photo or file: prepared (photos compressed), encrypted with a fresh key, stored locally as the
     * encrypted blob, uploaded, and then announced in an end-to-end encrypted message.
     */
    fun sendAttachment(chat: String, uri: Uri, caption: String, replyTo: Message? = null) {
        scope.launch {
            val media = try {
                Media.prepare(resolver, uri)
            } catch (e: TooLargeException) {
                _errors.tryEmit(e.message!!)
                return@launch
            } catch (e: Exception) {
                Log.w(TAG, "can't read attachment", e)
                _errors.tryEmit("Couldn't read that file")
                return@launch
            }
            val encrypted = encryptAttachment(media.bytes)
            val id = UUID.randomUUID().toString()
            blobFile(id).writeBytes(encrypted.blob)
            val message = Message(
                id = id,
                chat = chat,
                outgoing = true,
                body = caption,
                sentAt = System.currentTimeMillis(),
                status = Status.PENDING,
                replyTo = replyTo?.id,
                replyPreview = replyTo?.preview?.take(120),
                attachment = Attachment(
                    id = null,
                    key = encrypted.key,
                    digest = encrypted.digest,
                    size = media.bytes.size.toLong(),
                    mime = media.mime,
                    name = media.name,
                    width = media.width,
                    height = media.height,
                    thumbnail = media.thumbnail,
                    state = AttachmentState.UPLOADING,
                ),
            )
            db.ensureContact(chat, null)
            db.insertMessage(message)
            uploadAndQueue(message)
        }
    }

    fun retry(failed: Message) {
        scope.launch {
            db.resetForRetry(failed.id)
            val attachment = failed.attachment
            if (attachment != null && attachment.id == null) {
                db.setAttachmentState(failed.id, AttachmentState.UPLOADING)
                uploadAndQueue(failed)
            } else {
                lock.withLock { queue(failed) }
            }
        }
    }

    /** Fetches, verifies and stores an incoming attachment (still encrypted at rest). */
    fun download(message: Message) {
        val attachment = message.attachment ?: return
        val serverId = attachment.id ?: return
        if (!inFlight.add(message.id)) return
        scope.launch {
            try {
                db.setAttachmentState(message.id, AttachmentState.DOWNLOADING)
                val blob = api.downloadAttachment(serverId) { progress(message.id, it) }
                // Checks the digest and the AES-GCM tag now, so tampering shows up as a failed download.
                decryptAttachment(blob, attachment.key, attachment.digest, attachment.size.toULong())
                val tmp = File(attachmentDir, "${message.id}.part").apply { writeBytes(blob) }
                check(tmp.renameTo(blobFile(message.id)))
                db.setAttachmentState(message.id, AttachmentState.READY)
            } catch (e: Exception) {
                Log.w(TAG, "attachment download failed", e)
                db.setAttachmentState(message.id, AttachmentState.FAILED)
            } finally {
                progressDone(message.id)
                inFlight.remove(message.id)
            }
        }
    }

    /** Decrypted bytes of a stored attachment, or null if it isn't available. */
    suspend fun readAttachment(message: Message): ByteArray? = withContext(Dispatchers.IO) {
        val attachment = message.attachment ?: return@withContext null
        val file = blobFile(message.id)
        if (!file.exists()) return@withContext null
        runCatching { decryptAttachment(file.readBytes(), attachment.key, attachment.digest, attachment.size.toULong()) }
            .onFailure { Log.w(TAG, "can't decrypt attachment", it) }
            .getOrNull()
    }

    /** Writes a decrypted copy to the cache (cleared on every start) so another app can open it. */
    suspend fun exportForViewing(message: Message): File? = withContext(Dispatchers.IO) {
        val bytes = readAttachment(message) ?: return@withContext null
        val name = (message.attachment?.name ?: "file").replace(Regex("[^A-Za-z0-9._ -]"), "_").take(80)
        File(openDir, message.id).apply { mkdirs() }.resolve(name).apply { writeBytes(bytes) }
    }

    fun deleteMessage(message: Message) {
        scope.launch {
            db.deleteMessage(message.id)
            blobFile(message.id).delete()
        }
    }

    fun clearChat(chat: String) {
        scope.launch {
            db.attachmentMessageIds(chat).forEach { blobFile(it).delete() }
            db.clearChat(chat)
        }
    }

    /** Creates a session with [name] (fetching their prekey bundle). */
    suspend fun startChat(name: String): Result<Unit> = runCatching {
        require(name != username) { "That's you! Pick someone else." }
        lock.withLock { loadSessions(name) ?: createSession(name) }
        Unit
    }.recoverCatching { e ->
        throw if (e is ApiException && e.status == 404) IllegalArgumentException("No one is called @$name") else e
    }

    fun markRead(chat: String) {
        scope.launch {
            val ids = db.unreadIncoming(chat)
            notifier.cancel(chat)
            if (ids.isEmpty()) return@launch
            db.markRead(chat)
            sendControl(chat, Payload.Receipt(Status.READ, ids), ephemeral = false)
        }
    }

    fun typing(chat: String) {
        val now = System.currentTimeMillis()
        synchronized(lastTypingSent) {
            if (now - (lastTypingSent[chat] ?: 0) < TYPING_THROTTLE_MS) return
            lastTypingSent[chat] = now
        }
        if (_connection.value != ConnectionState.ONLINE) return
        scope.launch { sendControl(chat, Payload.Typing, ephemeral = true) }
    }

    /** Saves our profile and sends it to everyone we've chatted with. */
    fun updateProfile(name: String, about: String, birthday: String?, photo: ByteArray?) {
        scope.launch {
            db.saveProfile(username, Profile(name.trim(), about.trim(), birthday, photo, System.currentTimeMillis()))
            shareProfile()
        }
    }

    suspend fun keyCounts(): Pair<Int, Int> = api.keyCounts()

    suspend fun rotateSignedPreKey() {
        val upload = lock.withLock {
            account.rotateSignedPreKey().also {
                account.pruneSignedPreKeys(SIGNED_PREKEY_MAX_AGE_S)
                saveAccount()
            }
        }
        api.addKeys(upload)
        store.putLong(KEY_SPK_ROTATED, System.currentTimeMillis())
    }

    // ------------------------------------------------------------------------------------------
    // Connection

    private suspend fun connectLoop() {
        var backoff = 1_000L
        while (currentCoroutineContext().isActive) {
            wanted.first { it }
            _connection.value = ConnectionState.CONNECTING
            val closed = CompletableDeferred<Unit>()
            val ws = api.webSocket(object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    _connection.value = ConnectionState.ONLINE
                    backoff = 1_000L
                    scope.launch { onConnected() }
                }

                override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                    Frames.decode(bytes.toByteArray())?.let { frames.trySend(it) }
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    webSocket.close(1000, null)
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    closed.complete(Unit)
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    closed.complete(Unit)
                }
            })
            socket = ws
            val closeWhenUnwanted = scope.launch {
                wanted.first { !it }
                ws.close(1000, "background") // queued frames are flushed before closing
            }
            try {
                closed.await()
            } finally {
                closeWhenUnwanted.cancel()
                socket = null
                ws.cancel()
            }
            _connection.value = ConnectionState.OFFLINE
            if (!wanted.value) continue
            withTimeoutOrNull(backoff) { wake.receive() }
            backoff = (backoff * 2).coerceAtMost(30_000L)
        }
    }

    private suspend fun onConnected() {
        // Anything written while offline goes out now, in order.
        val pending = lock.withLock { db.pendingSends() }
        pending.forEach { transmit(it.clientSeq, it.chat, it.envelope, ephemeral = false) }
        // Resume transfers cut short by the app being killed.
        db.interruptedTransfers().forEach { message ->
            when (message.attachment?.state) {
                AttachmentState.UPLOADING -> scope.launch { uploadAndQueue(message) }
                AttachmentState.DOWNLOADING -> download(message)
            }
        }
        profileSends.clear() // unconfirmed shares from the last connection are sent again
        runCatching { shareProfile() }.onFailure { Log.w(TAG, "profile share failed", it) }
        runCatching { maintainKeys() }.onFailure { Log.w(TAG, "key maintenance failed", it) }
    }

    private fun transmit(clientSeq: Long, to: String, envelope: ByteArray, ephemeral: Boolean) {
        socket?.send(Frames.send(clientSeq, to, envelope, ephemeral).toByteString())
    }

    private fun ack(serverId: Long) {
        socket?.send(Frames.ack(listOf(serverId)).toByteString())
    }

    private suspend fun handle(frame: ServerFrame) {
        when (frame) {
            is ServerFrame.Message -> receive(frame)
            is ServerFrame.Sent -> profileSends.remove(frame.clientSeq)?.let { (chat, version) -> db.setProfileShared(chat, version) }
                ?: db.markSent(frame.clientSeq)
            is ServerFrame.Error -> profileSends.remove(frame.clientSeq) ?: db.markFailed(frame.clientSeq)
            ServerFrame.QueueEmpty -> drained.tryEmit(Unit)
        }
    }

    // ------------------------------------------------------------------------------------------
    // Receiving

    private suspend fun receive(m: ServerFrame.Message) {
        val stored = m.serverId != 0L // 0 = ephemeral (typing)
        if (stored && db.isProcessed(m.serverId)) return ack(m.serverId)

        val plaintext = lock.withLock {
            runCatching { decrypt(m.from, m.envelope, m.sentAtMs) }
                .onFailure { Log.w(TAG, "could not decrypt message from ${m.from}: $it") }
                .getOrNull()
        }
        when (val payload = plaintext?.let(Payload::decode)) {
            is Payload.Text -> onText(m.from, payload, m.sentAtMs)
            is Payload.Receipt -> db.applyReceipt(m.from, payload.ids, payload.status)
            Payload.Typing -> onTyping(m.from)
            is Payload.ProfileUpdate -> db.saveProfile(m.from, payload.profile)
            null -> Unit
        }
        if (stored) {
            db.markProcessed(m.serverId)
            ack(m.serverId)
        }
    }

    private suspend fun onText(from: String, p: Payload.Text, sentAt: Long) {
        val attachment = p.attachment?.toAttachment(AttachmentState.REMOTE)
        val message = Message(p.id, from, outgoing = false, p.body, sentAt, Status.READ, p.replyTo, p.replyPreview, attachment = attachment)
        if (!db.insertMessage(message)) return
        if (attachment != null && attachment.size <= if (attachment.isImage) AUTO_DOWNLOAD_IMAGE else AUTO_DOWNLOAD_FILE) {
            download(message)
        }
        _typing.update { it - from }
        if (inForeground && activeChat == from) {
            db.markRead(from)
            sendControl(from, Payload.Receipt(Status.READ, listOf(p.id)), ephemeral = false)
        } else {
            sendControl(from, Payload.Receipt(Status.DELIVERED, listOf(p.id)), ephemeral = false)
            if (!inForeground) notifier.show(from, db.contact(from)?.displayName ?: from, db.unreadBodies(from))
        }
    }

    private fun onTyping(from: String) {
        val at = System.currentTimeMillis()
        _typing.update { it + (from to at) }
        scope.launch {
            delay(TYPING_VISIBLE_MS)
            _typing.update { if (it[from] == at) it - from else it }
        }
    }

    /** Must hold [lock]. */
    private fun decrypt(from: String, envelope: ByteArray, sentAt: Long): ByteArray {
        val pair = loadSessions(from)
        if (pair != null) {
            runCatching { pair.current.decrypt(envelope) }.getOrNull()?.let {
                persist(from, pair)
                return it
            }
            // A message for the session we just replaced (e.g. both sides started a chat at once).
            pair.previous?.let { previous ->
                runCatching { previous.decrypt(envelope) }.getOrNull()?.let {
                    pair.previous = pair.current
                    pair.current = previous
                    persist(from, pair)
                    return it
                }
            }
        }
        if (!isPrekeyEnvelope(envelope)) throw KuantumException.WrongSession("no session with $from")

        // A new handshake from [from].
        val identity = prekeyEnvelopeIdentity(envelope)!!
        val known = db.contact(from)?.identityKey
        val incoming = respond(account, envelope)
        saveAccount() // one-time prekeys were consumed
        if (known != null && !known.contentEquals(identity)) {
            db.setVerified(from, false)
            // Placed just before the message that revealed the change.
            db.insertMessage(systemMessage(from, "Safety number with @$from changed. You can verify it in Settings › Privacy and Security.", sentAt - 1))
        }
        db.ensureContact(from, identity)
        val replaced = SessionPair(incoming.session, pair?.current)
        sessions[from] = replaced
        persist(from, replaced)
        return incoming.plaintext
    }

    // ------------------------------------------------------------------------------------------
    // Sending

    /** Must hold [lock]. */
    private suspend fun sendText(chat: String, body: String, replyTo: String?, replyPreview: String?) {
        val message = Message(
            id = UUID.randomUUID().toString(),
            chat = chat,
            outgoing = true,
            body = body,
            sentAt = System.currentTimeMillis(),
            status = Status.PENDING,
            replyTo = replyTo,
            replyPreview = replyPreview,
        )
        db.ensureContact(chat, null)
        db.insertMessage(message)
        queue(message)
    }

    /** Must hold [lock]. Encrypts an already-stored outgoing message and sends (or queues) it. */
    private suspend fun queue(message: Message) {
        val pair = try {
            loadSessions(message.chat) ?: createSession(message.chat)
        } catch (e: Exception) {
            Log.w(TAG, "no session with ${message.chat}", e)
            db.setFailed(message.id)
            return
        }
        // The first message to someone (and the first after we edit our profile) carries our profile.
        if (socket != null) {
            db.profile(username)?.let { own ->
                if (message.chat in db.contactsNeedingProfile(own.updatedAt)) shareProfileLocked(message.chat, pair, own)
            }
        }
        val attachment = message.attachment?.let(Payload.AttachmentRef::from)
        val payload = Payload.Text(message.id, message.body, message.replyTo, message.replyPreview, attachment)
        val envelope = pair.current.encrypt(payload.encode())
        persist(message.chat, pair)
        val seq = nextSeq.incrementAndGet()
        db.setOutgoingEnvelope(message.id, seq, envelope)
        transmit(seq, message.chat, envelope, ephemeral = false)
    }

    private suspend fun uploadAndQueue(message: Message) {
        val attachment = message.attachment ?: return
        if (!inFlight.add(message.id)) return
        val serverId = try {
            api.uploadAttachment(blobFile(message.id)) { progress(message.id, it) }
        } catch (e: Exception) {
            Log.w(TAG, "attachment upload failed", e)
            db.setAttachmentState(message.id, AttachmentState.FAILED)
            db.setFailed(message.id)
            return
        } finally {
            progressDone(message.id)
            inFlight.remove(message.id)
        }
        db.setAttachmentState(message.id, AttachmentState.READY, serverId)
        lock.withLock { queue(message.copy(attachment = attachment.copy(id = serverId, state = AttachmentState.READY))) }
    }

    private fun blobFile(messageId: String) = File(attachmentDir, messageId)

    private fun progress(messageId: String, value: Float) {
        _transfers.update { it + (messageId to value.coerceIn(0f, 1f)) }
    }

    private fun progressDone(messageId: String) {
        _transfers.update { it - messageId }
    }

    /** Sends our latest profile to every contact we've written to that doesn't have it yet. */
    private suspend fun shareProfile() {
        if (socket == null) return
        val own = db.profile(username) ?: return
        lock.withLock {
            db.contactsNeedingProfile(own.updatedAt).forEach { chat ->
                runCatching { loadSessions(chat) }.getOrNull()?.let { shareProfileLocked(chat, it, own) }
            }
        }
    }

    /** Must hold [lock]. Stored by the server like a message; marked as shared once it confirms. */
    private fun shareProfileLocked(chat: String, pair: SessionPair, own: Profile) {
        if (profileSends.values.any { it.first == chat && it.second == own.updatedAt }) return // already on its way
        val envelope = runCatching { pair.current.encrypt(Payload.ProfileUpdate(own).encode()) }.getOrNull() ?: return
        persist(chat, pair)
        val seq = nextSeq.incrementAndGet()
        profileSends[seq] = chat to own.updatedAt
        transmit(seq, chat, envelope, ephemeral = false)
    }

    /** Receipts and typing indicators: encrypted like messages, but not shown or stored. */
    private suspend fun sendControl(chat: String, payload: Payload, ephemeral: Boolean) {
        if (socket == null) return
        val envelope = lock.withLock {
            val pair = loadSessions(chat) ?: return
            runCatching { pair.current.encrypt(payload.encode()) }.getOrNull()?.also { persist(chat, pair) }
        } ?: return
        transmit(nextSeq.incrementAndGet(), chat, envelope, ephemeral)
    }

    // ------------------------------------------------------------------------------------------
    // Session & key persistence (all under [lock])

    private fun loadSessions(username: String): SessionPair? {
        sessions[username]?.let { return it }
        val (current, previous) = db.sessions(username)
        current ?: return null
        return SessionPair(
            KuantumSession.fromBytes(store.open(current)),
            previous?.let { KuantumSession.fromBytes(store.open(it)) },
        ).also { sessions[username] = it }
    }

    private suspend fun createSession(username: String): SessionPair {
        val session = KuantumSession.initiate(account, api.fetchBundle(username))
        db.ensureContact(username, session.remoteIdentityKey())
        return SessionPair(session, null).also {
            sessions[username] = it
            persist(username, it)
        }
    }

    private fun persist(username: String, pair: SessionPair) {
        db.saveSessions(username, store.seal(pair.current.toBytes()), pair.previous?.let { store.seal(it.toBytes()) })
    }

    private fun saveAccount() = store.putBytes(AppContainer.KEY_ACCOUNT, account.toBytes())

    private suspend fun maintainKeys() {
        val (oneTime, kem) = api.keyCounts()
        if (oneTime < LOW_WATER || kem < LOW_WATER) {
            val upload = lock.withLock {
                account.topUpUpload(
                    (TARGET_KEYS - oneTime).coerceAtLeast(0).toUInt(),
                    (TARGET_KEYS - kem).coerceAtLeast(0).toUInt(),
                ).also { saveAccount() }
            }
            api.addKeys(upload)
        }
        if (System.currentTimeMillis() - store.getLong(KEY_SPK_ROTATED) > SIGNED_PREKEY_ROTATION_MS) {
            rotateSignedPreKey()
        }
    }

    private fun systemMessage(chat: String, text: String, at: Long) = Message(
        id = UUID.randomUUID().toString(),
        chat = chat,
        outgoing = false,
        body = text,
        sentAt = at,
        status = Status.READ,
        kind = Kind.SYSTEM,
    )

    companion object {
        private const val TAG = "Messenger"
        const val KEY_SPK_ROTATED = "spk_rotated_at"
        const val ATTACHMENT_DIR = "attachments"
        const val OPEN_DIR = "open"
        private const val AUTO_DOWNLOAD_IMAGE = 15L * 1024 * 1024
        private const val AUTO_DOWNLOAD_FILE = 2L * 1024 * 1024
        private const val TYPING_THROTTLE_MS = 3_000L
        private const val TYPING_VISIBLE_MS = 5_000L
        private const val LOW_WATER = 20
        private const val TARGET_KEYS = 100
        private const val SIGNED_PREKEY_ROTATION_MS = 7L * 24 * 60 * 60 * 1000
        private const val SIGNED_PREKEY_MAX_AGE_S = 2_592_000UL // 30 days
    }
}
