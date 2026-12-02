package app.kuantum.core

import android.content.Context
import android.util.Base64
import app.kuantum.BuildConfig
import app.kuantum.crypto.KuantumAccount
import java.security.SecureRandom
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient

/** App-wide singletons (manual dependency injection). */
class AppContainer(private val context: Context) {
    val store = SecureStore(context)
    /** Encrypted with a random key sealed by the Keystore; replaced when the account is deleted. */
    var db: Database = Database.open(context, databaseKey())
        private set
    val settings = Settings(context)
    val defaultServer: String = BuildConfig.DEFAULT_SERVER

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val notifier = Notifier(context)
    private val http = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .pingInterval(20, TimeUnit.SECONDS)
        .build()

    /** True when the app was built with google-services.json (push wake-ups available). */
    val pushAvailable: Boolean = PushTokens.available(context)

    @Volatile private var foreground = false
    private var backgroundJob: Job? = null
    private val startLock = Mutex()

    init {
        // Decrypted copies handed to other apps are temporary: remove them on every start.
        java.io.File(context.cacheDir, Messenger.OPEN_DIR).deleteRecursively()
    }

    private val _messenger = MutableStateFlow<Messenger?>(null)
    /** Non-null once this device has an account. */
    val messenger: StateFlow<Messenger?> = _messenger.asStateFlow()

    /** Loads the saved account, if any. Safe to call from both the UI and a push wake-up. */
    suspend fun restore(): Boolean = withContext(Dispatchers.IO) {
        startLock.withLock { restoreLocked() }
    }

    private fun restoreLocked(): Boolean {
        if (_messenger.value != null) return true
        val server = store.getString(KEY_SERVER) ?: return false
        val username = store.getString(KEY_USERNAME) ?: return false
        val password = store.getString(KEY_PASSWORD) ?: return false
        val account = store.getBytes(KEY_ACCOUNT)?.let { KuantumAccount.fromBytes(it) } ?: return false
        start(server, username, password, account)
        return true
    }

    /**
     * Creates an account: a random server password, a fresh identity with 100 one-time prekeys
     * of each kind, and uploads the public keys.
     */
    suspend fun register(server: String, username: String) = withContext(Dispatchers.IO) { startLock.withLock {
        val base = server.trim().trimEnd('/')
        // Resume a registration that was interrupted after the server accepted the username.
        val resumed = store.getString(KEY_PENDING)?.split('\n')?.takeIf { it.size == 3 && it[0] == base && it[1] == username }
        val password = resumed?.get(2) ?: randomPassword()
        val api = Api(base, http, username, password)
        if (resumed == null) {
            api.register(username, password)
            store.putString(KEY_PENDING, "$base\n$username\n$password")
        }
        val account = KuantumAccount.create(100u)
        api.putKeys(account.preKeyUpload())

        store.putBytes(KEY_ACCOUNT, account.toBytes())
        store.putString(KEY_SERVER, base)
        store.putString(KEY_USERNAME, username)
        store.putString(KEY_PASSWORD, password)
        store.putLong(Messenger.KEY_SPK_ROTATED, System.currentTimeMillis())
        store.putString(KEY_PENDING, null)
        start(base, username, password, account)
    } }

    /** Deletes the account on the server and wipes everything on this device. */
    suspend fun deleteAccount() = withContext(Dispatchers.IO) {
        val messenger = _messenger.value ?: return@withContext
        messenger.api.deleteAccount()
        messenger.stop()
        _messenger.value = null
        // Destroy the encrypted database along with its key, then start a fresh one.
        db.close()
        context.deleteDatabase(Database.NAME)
        java.io.File(context.filesDir, Messenger.ATTACHMENT_DIR).deleteRecursively()
        java.io.File(context.cacheDir, Messenger.OPEN_DIR).deleteRecursively()
        store.wipe()
        db = Database.open(context, databaseKey())
    }

    private fun databaseKey(): ByteArray =
        store.getBytes(KEY_DATABASE) ?: ByteArray(32).also {
            SecureRandom().nextBytes(it)
            store.putBytes(KEY_DATABASE, it)
        }

    fun setForeground(foreground: Boolean) {
        this.foreground = foreground
        val messenger = _messenger.value ?: return
        messenger.inForeground = foreground
        messenger.setActive(foreground)
        backgroundJob?.cancel()
        if (foreground) {
            messenger.setConnected(true)
        } else if (pushAvailable) {
            // Keep the socket briefly (quick app switches), then rely on push wake-ups.
            backgroundJob = scope.launch {
                delay(BACKGROUND_GRACE_MS)
                messenger.setConnected(false)
            }
        }
    }

    /** Called by [PushService]: fetch and decrypt queued messages, then go back to sleep. */
    suspend fun syncFromPush() {
        if (!restore()) return
        val messenger = _messenger.value ?: return
        backgroundJob?.cancel()
        messenger.syncOnce(PUSH_SYNC_TIMEOUT_MS)
        if (!foreground && pushAvailable) messenger.setConnected(false)
    }

    fun onPushToken(token: String) {
        store.putString(KEY_PUSH_TOKEN, token)
        val messenger = _messenger.value ?: return // uploaded on the next start instead
        scope.launch { runCatching { messenger.api.setPushToken(token) } }
    }

    private fun start(server: String, username: String, password: String, account: KuantumAccount) {
        val messenger = Messenger(context, db, store, settings, Api(server, http, username, password), username, account, scope, notifier)
        messenger.inForeground = foreground
        _messenger.value = messenger
        messenger.start()
        if (pushAvailable) {
            // Re-send the last token (cheap; repairs a server that lost it) and ask FCM for a
            // fresh one, which arrives in PushService.onRegistered.
            store.getString(KEY_PUSH_TOKEN)?.let { token -> scope.launch { runCatching { messenger.api.setPushToken(token) } } }
            runCatching { PushTokens.register() }
        }
    }

    private fun randomPassword(): String {
        val bytes = ByteArray(32).also { SecureRandom().nextBytes(it) }
        return Base64.encodeToString(bytes, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)
    }

    companion object {
        const val KEY_ACCOUNT = "account"
        private const val KEY_SERVER = "server"
        private const val KEY_USERNAME = "username"
        private const val KEY_PASSWORD = "password"
        private const val KEY_PENDING = "pending_registration"
        private const val KEY_PUSH_TOKEN = "push_token"
        private const val KEY_DATABASE = "database_key"
        private const val BACKGROUND_GRACE_MS = 20_000L
        private const val PUSH_SYNC_TIMEOUT_MS = 15_000L
    }
}
