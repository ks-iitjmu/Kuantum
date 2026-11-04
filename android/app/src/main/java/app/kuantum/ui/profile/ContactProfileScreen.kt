package app.kuantum.ui.profile

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Chat
import androidx.compose.material.icons.rounded.AlternateEmail
import androidx.compose.material.icons.rounded.Key
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.VerifiedUser
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.kuantum.core.Messenger
import app.kuantum.crypto.safetyNumber
import app.kuantum.ui.components.InfoRow
import app.kuantum.ui.components.ProfileScaffold
import app.kuantum.ui.components.SectionCard
import app.kuantum.ui.components.fingerprint
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun ContactProfileScreen(messenger: Messenger, username: String, onBack: () -> Unit, onMessage: () -> Unit) {
    val contact by remember(username) { messenger.db.contactFlow(username) }.collectAsStateWithLifecycle(null)
    val scope = rememberCoroutineScope()
    val identity = contact?.identityKey
    val safety = remember(identity) {
        identity?.let { runCatching { safetyNumber(messenger.identityKey, messenger.username, it, username) }.getOrNull() }
    }
    val verified = contact?.verified == true

    ProfileScaffold(
        name = username,
        subtitle = if (verified) "Verified contact" else "end-to-end encrypted",
        verified = verified,
        fabIcon = Icons.AutoMirrored.Rounded.Chat,
        fabDescription = "Message",
        onFab = onMessage,
        onBack = onBack,
    ) {
        SectionCard {
            InfoRow(Icons.Rounded.AlternateEmail, username, "Username")
            InfoRow(Icons.Rounded.Key, identity?.fingerprint() ?: "Not known yet", "Identity key")
        }

        SectionCard {
            InfoRow(Icons.Rounded.Shield, "Safety number", "Compare with @$username in person or over a call")
            if (safety != null) {
                Surface(
                    shape = RoundedCornerShape(20.dp),
                    color = MaterialTheme.colorScheme.surfaceContainer,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                ) {
                    // 12 groups of 5 digits, shown as a 3 x 4 grid.
                    Column(Modifier.padding(vertical = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        safety.split(" ").chunked(4).forEach { row ->
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                                row.forEach {
                                    Text(it, fontFamily = FontFamily.Monospace, fontSize = 18.sp, textAlign = TextAlign.Center,
                                        color = MaterialTheme.colorScheme.onSurface)
                                }
                            }
                        }
                    }
                }
                Spacer(Modifier.height(4.dp))
                InfoRow(
                    Icons.Rounded.VerifiedUser,
                    "Mark as verified",
                    "Only after the numbers match on both phones",
                    trailing = {
                        Switch(checked = verified, onCheckedChange = { checked ->
                            scope.launch { withContext(Dispatchers.IO) { messenger.db.setVerified(username, checked) } }
                        })
                    },
                )
            } else {
                Text(
                    "Send or receive a message first to set up the encrypted session.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(start = 20.dp, end = 20.dp, bottom = 16.dp),
                )
            }
        }
        Spacer(Modifier.height(16.dp))
    }
}
