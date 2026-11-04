package app.kuantum

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import kotlinx.coroutines.flow.MutableStateFlow
import app.kuantum.ui.KuantumRoot

class MainActivity : ComponentActivity() {
    /** Chat to open from a notification tap. */
    private val pendingChat = MutableStateFlow<String?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        pendingChat.value = intent.getStringExtra(EXTRA_CHAT)
        val container = (application as KuantumApp).container
        setContent { KuantumRoot(container, pendingChat) }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        intent.getStringExtra(EXTRA_CHAT)?.let { pendingChat.value = it }
    }

    companion object {
        const val EXTRA_CHAT = "chat"
    }
}
