package app.kuantum.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Autorenew
import androidx.compose.material.icons.rounded.Fingerprint
import androidx.compose.material.icons.rounded.Handshake
import androidx.compose.material.icons.rounded.Inventory2
import androidx.compose.material.icons.rounded.Key
import androidx.compose.material.icons.rounded.PhoneAndroid
import androidx.compose.material.icons.rounded.Sync
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import app.kuantum.core.Messenger
import app.kuantum.ui.components.InfoRow
import app.kuantum.ui.components.SectionCard
import kotlinx.coroutines.launch

@Composable
fun PrivacyScreen(messenger: Messenger, onBack: () -> Unit) {
    val scope = rememberCoroutineScope()
    var counts by remember { mutableStateOf<Pair<Int, Int>?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var refresh by remember { mutableIntStateOf(0) }
    var rotating by remember { mutableStateOf(false) }
    var rotated by remember { mutableStateOf(false) }

    LaunchedEffect(refresh) {
        counts = null
        error = null
        runCatching { messenger.keyCounts() }.onSuccess { counts = it }.onFailure { error = "Offline: can't read prekey counts" }
    }

    Column(
        Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).verticalScroll(rememberScrollState()).statusBarsPadding(),
    ) {
        Row(Modifier.fillMaxWidth().height(64.dp).padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "Back") }
            Text("Privacy and Security", style = MaterialTheme.typography.titleLarge)
        }
        Column(
            Modifier.padding(horizontal = 12.dp).navigationBarsPadding(),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                "How your messages are protected",
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.padding(start = 12.dp, top = 8.dp),
            )
            SectionCard {
                InfoRow(Icons.Rounded.Handshake, "PQXDH key agreement", "X25519 + ML-KEM-1024 (post-quantum), HKDF-SHA512")
                InfoRow(Icons.Rounded.Sync, "Double Ratchet", "A new AES-256-GCM key for every message")
                InfoRow(Icons.Rounded.Fingerprint, "Identity", "Ed25519 signatures on every prekey")
                InfoRow(Icons.Rounded.PhoneAndroid, "On this phone", "Keys sealed by the Android Keystore")
            }

            Text(
                "Prekeys on the server",
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.padding(start = 12.dp, top = 8.dp),
            )
            SectionCard {
                val c = counts
                when {
                    c != null -> {
                        InfoRow(Icons.Rounded.Key, "${c.first} one-time X25519 keys", "Used once each when someone starts a chat")
                        InfoRow(Icons.Rounded.Inventory2, "${c.second} one-time ML-KEM-1024 keys", "Topped up automatically below 20")
                    }
                    error != null -> InfoRow(Icons.Rounded.Key, error!!)
                    else -> Box(Modifier.fillMaxWidth().padding(20.dp), contentAlignment = Alignment.Center) { LoadingIndicator() }
                }
                Row(Modifier.padding(16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { refresh++ }, shapes = ButtonDefaults.shapes()) { Text("Refresh") }
                    Button(
                        onClick = {
                            rotating = true
                            scope.launch {
                                runCatching { messenger.rotateSignedPreKey() }
                                    .onSuccess { rotated = true }
                                    .onFailure { error = "Rotation failed: you're offline" }
                                rotating = false
                            }
                        },
                        enabled = !rotating,
                        shapes = ButtonDefaults.shapes(),
                    ) {
                        if (rotating) LoadingIndicator(Modifier.size(24.dp), color = MaterialTheme.colorScheme.onPrimary)
                        else {
                            Icon(Icons.Rounded.Autorenew, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.size(6.dp))
                            Text(if (rotated) "Rotated" else "Rotate signed prekey")
                        }
                    }
                }
            }
            Spacer(Modifier.height(24.dp))
        }
    }
}
