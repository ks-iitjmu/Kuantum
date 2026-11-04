package app.kuantum.core

import android.content.Context
import android.util.Log
import app.kuantum.KuantumApp
import com.google.firebase.FirebaseApp
import com.google.firebase.messaging.FirebaseMessaging
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import kotlinx.coroutines.runBlocking

/**
 * Receives the server's content-free `{"type":"wake"}` pushes. The app then connects, downloads
 * its queue, decrypts locally and shows the notifications itself, so Google never sees who sent
 * what.
 */
class PushService : FirebaseMessagingService() {
    private val container get() = (application as KuantumApp).container

    /** Result of [PushTokens.register], and again whenever FCM rotates the token. */
    override fun onRegistered(token: String) {
        Log.i("Push", "received FCM token")
        container.onPushToken(token)
    }

    override fun onMessageReceived(message: RemoteMessage) {
        if (message.data["type"] != "wake") return
        // Runs on a background thread with about 20 s to finish.
        runBlocking { container.syncFromPush() }
    }
}

object PushTokens {
    /** False when the app was built without google-services.json. */
    fun available(context: Context): Boolean = FirebaseApp.getApps(context).isNotEmpty()

    /** Asks FCM for this device's token; it arrives in [PushService.onRegistered]. */
    fun register() {
        FirebaseMessaging.getInstance().register().addOnCompleteListener { task ->
            if (task.isSuccessful) Log.i(TAG, "FCM registration requested")
            else Log.w(TAG, "FCM registration failed", task.exception)
        }
    }

    private const val TAG = "Push"
}
