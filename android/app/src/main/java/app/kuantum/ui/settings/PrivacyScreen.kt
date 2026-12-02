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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.AlternateEmail
import androidx.compose.material.icons.rounded.Attachment
import androidx.compose.material.icons.rounded.Autorenew
import androidx.compose.material.icons.rounded.Dns
import androidx.compose.material.icons.rounded.Fingerprint
import androidx.compose.material.icons.rounded.Handshake
import androidx.compose.material.icons.rounded.Inventory2
import androidx.compose.material.icons.rounded.Key
import androidx.compose.material.icons.rounded.PhoneAndroid
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.Sync
import androidx.compose.material.icons.rounded.GppBad
import androidx.compose.material.icons.rounded.QrCodeScanner
import androidx.compose.material.icons.rounded.VerifiedUser
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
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
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.kuantum.core.Contact
import app.kuantum.core.Messenger
import app.kuantum.crypto.safetyNumber
import app.kuantum.ui.components.Avatar
import app.kuantum.ui.components.Group
import app.kuantum.ui.components.GroupItem
import app.kuantum.ui.components.SectionHeader
import app.kuantum.ui.components.ShapedIcon
import app.kuantum.ui.components.TopBar
import app.kuantum.ui.components.VerifiedBadge
import app.kuantum.ui.components.fingerprint
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Everything technical lives here, so the rest of the app can stay simple. */
@Composable
fun PrivacyScreen(messenger: Messenger, onBack: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val contacts by messenger.db.contacts().collectAsStateWithLifecycle(emptyList())
    val showPresence by messenger.showPresence.collectAsStateWithLifecycle()
    var verifying by remember { mutableStateOf<String?>(null) }

    Column(Modifier.fillMaxSize().background(colors.background)) {
        TopBar("Privacy and Security", onBack = onBack)
        Column(
            Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 12.dp).navigationBarsPadding(),
        ) {
            Surface(shape = MaterialTheme.shapes.extraLarge, color = colors.primaryContainer, modifier = Modifier.fillMaxWidth().padding(top = 4.dp)) {
                Row(Modifier.padding(20.dp), verticalAlignment = Alignment.CenterVertically) {
                    ShapedIcon(Icons.Rounded.Shield)
                    Spacer(Modifier.width(16.dp))
                    Text(
                        "Messages, photos and files are end-to-end encrypted with a post-quantum version of the Signal " +
                            "protocol. Only you and the person you're talking to can read them; the server only relays " +
                            "encrypted data.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = colors.onPrimaryContainer,
                    )
                }
            }

            SectionHeader("Privacy")
            Group {
                GroupItem(
                    0, 1, "Last seen and online",
                    icon = Icons.Rounded.Visibility,
                    subtitle = if (showPresence) "Your contacts can see when you're online" else "Hidden. You also won't see other people's",
                    onClick = { messenger.setShowPresence(!showPresence) },
                    trailing = { Switch(checked = showPresence, onCheckedChange = messenger::setShowPresence) },
                )
            }

            SectionHeader("Security codes")
            if (contacts.isEmpty()) {
                Text(
                    "Once you chat with someone, you can compare safety numbers with them here to make sure no one is in between.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = colors.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 16.dp),
                )
            } else {
                Group {
                    contacts.forEachIndexed { i, contact ->
                        GroupItem(
                            index = i,
                            count = contacts.size,
                            title = contact.displayName,
                            subtitle = if (contact.verified) "Verified" else "Not verified",
                            leading = { Avatar(contact.username, 40.dp, name = contact.displayName, photo = contact.profile?.photo) },
                            onClick = { verifying = contact.username },
                            trailing = {
                                if (contact.verified) VerifiedBadge(size = 22.dp)
                                else Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, contentDescription = null)
                            },
                        )
                    }
                }
            }

            SectionHeader("Your account")
            Group {
                GroupItem(0, 3, "@${messenger.username}", icon = Icons.Rounded.AlternateEmail, subtitle = "Username")
                GroupItem(1, 3, messenger.identityKey.fingerprint(), icon = Icons.Rounded.Key, subtitle = "Identity key (Ed25519)", titleMaxLines = 2)
                GroupItem(2, 3, messenger.api.baseUrl.removePrefix("https://").removePrefix("http://"), icon = Icons.Rounded.Dns, subtitle = "Server")
            }

            SectionHeader("How it works")
            Group {
                val rows = listOf(
                    Triple(Icons.Rounded.Handshake, "PQXDH key agreement", "X25519 + ML-KEM-1024 (post-quantum), HKDF-SHA512"),
                    Triple(Icons.Rounded.Sync, "Post-quantum Double Ratchet", "A new AES-256-GCM key for every message; every ratchet step adds ML-KEM-768"),
                    Triple(Icons.Rounded.VisibilityOff, "Sealed sender", "The server delivers messages without learning who sent them"),
                    Triple(Icons.Rounded.Fingerprint, "Identity", "Ed25519 signatures on every prekey"),
                    Triple(Icons.Rounded.Attachment, "Attachments", "Encrypted in chunks with a fresh key per file, padded to hide the size"),
                    Triple(Icons.Rounded.PhoneAndroid, "On this phone", "SQLCipher database, keys sealed by the Android Keystore"),
                )
                rows.forEachIndexed { i, (icon, title, subtitle) -> GroupItem(i, rows.size, title, icon = icon, subtitle = subtitle) }
            }

            SectionHeader("Prekeys on the server")
            PreKeys(messenger)
            Spacer(Modifier.height(24.dp))
        }
    }

    verifying?.let { username ->
        contacts.firstOrNull { it.username == username }?.let { SafetyNumberSheet(messenger, it, onDismiss = { verifying = null }) }
    }
}

@Composable
private fun PreKeys(messenger: Messenger) {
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

    Group {
        val c = counts
        when {
            c != null -> {
                GroupItem(0, 3, "${c.first} one-time X25519 keys", icon = Icons.Rounded.Key, subtitle = "Used once each when someone starts a chat")
                GroupItem(1, 3, "${c.second} one-time ML-KEM-1024 keys", icon = Icons.Rounded.Inventory2, subtitle = "Topped up automatically below 20")
            }
            error != null -> GroupItem(0, 2, error!!, icon = Icons.Rounded.Key)
            else -> GroupItem(0, 2, "Loading…", leading = { LoadingIndicator(Modifier.size(40.dp)) })
        }
        GroupItem(
            index = if (c != null) 2 else 1,
            count = if (c != null) 3 else 2,
            title = "Signed prekey",
            subtitle = "Rotated weekly",
            icon = Icons.Rounded.Autorenew,
            supporting = {
                Row(Modifier.padding(top = 10.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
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
                        else Text(if (rotated) "Rotated" else "Rotate now")
                    }
                }
            },
        )
    }
}

/** The 60-digit safety number for one contact, and the switch to mark it verified. */
@Composable
private fun SafetyNumberSheet(messenger: Messenger, contact: Contact, onDismiss: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val scope = rememberCoroutineScope()
    val identity = contact.identityKey
    val safety = remember(identity) {
        identity?.let { runCatching { safetyNumber(messenger.identityKey, messenger.username, it, contact.username) }.getOrNull() }
    }
    var scanning by remember { mutableStateOf(false) }
    var scanResult by remember { mutableStateOf<Boolean?>(null) }
    fun setVerified(verified: Boolean) {
        scope.launch { withContext(Dispatchers.IO) { messenger.db.setVerified(contact.username, verified) } }
    }

    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 24.dp).padding(bottom = 24.dp).navigationBarsPadding(),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Text("Verify ${contact.displayName}", style = MaterialTheme.typography.titleLarge, textAlign = TextAlign.Center)
            if (safety == null) {
                Text(
                    "Send or receive a message first to set up the encrypted session.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = colors.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                )
                return@Column
            }
            // The QR code sits on white in both themes so any camera can read it.
            Surface(shape = RoundedCornerShape(32.dp), color = androidx.compose.ui.graphics.Color.White) {
                QrCode(safetyQrContent(safety), Modifier.padding(20.dp).size(196.dp), color = androidx.compose.ui.graphics.Color(0xFF18245A))
            }
            Surface(shape = RoundedCornerShape(24.dp), color = colors.surfaceContainer, modifier = Modifier.fillMaxWidth()) {
                // 12 groups of 5 digits, shown as a 3 x 4 grid.
                Column(Modifier.padding(vertical = 18.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    safety.split(" ").chunked(4).forEach { row ->
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                            row.forEach { Text(it, fontFamily = FontFamily.Monospace, fontSize = 18.sp, color = colors.onSurface) }
                        }
                    }
                }
            }
            Text(
                "Scan the code on ${contact.displayName}'s phone, or compare the numbers in person or over a call. " +
                    "If they match, your chat is secure and no one is in between.",
                style = MaterialTheme.typography.bodyMedium,
                color = colors.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
            scanResult?.let { ok ->
                Surface(shape = RoundedCornerShape(20.dp), color = if (ok) colors.primaryContainer else colors.errorContainer, modifier = Modifier.fillMaxWidth()) {
                    Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            if (ok) Icons.Rounded.VerifiedUser else Icons.Rounded.GppBad,
                            contentDescription = null,
                            tint = if (ok) colors.onPrimaryContainer else colors.onErrorContainer,
                        )
                        Spacer(Modifier.width(12.dp))
                        Text(
                            if (ok) "Codes match. ${contact.displayName} is verified."
                            else "This code doesn't match. Make sure you scanned ${contact.displayName}'s code for this chat.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = if (ok) colors.onPrimaryContainer else colors.onErrorContainer,
                        )
                    }
                }
            }
            Button(
                onClick = { scanning = true },
                shapes = ButtonDefaults.shapes(),
                modifier = Modifier.fillMaxWidth().height(ButtonDefaults.MediumContainerHeight),
            ) {
                Icon(Icons.Rounded.QrCodeScanner, contentDescription = null)
                Spacer(Modifier.width(10.dp))
                Text("Scan code", style = ButtonDefaults.textStyleFor(ButtonDefaults.MediumContainerHeight))
            }
            Box(Modifier.fillMaxWidth()) {
                GroupItem(
                    0, 1, "Mark as verified",
                    icon = Icons.Rounded.Shield,
                    onClick = { setVerified(!contact.verified) },
                    trailing = { Switch(checked = contact.verified, onCheckedChange = ::setVerified) },
                )
            }
        }
    }

    if (scanning) {
        QrScanner(
            onResult = { text ->
                scanning = false
                val ok = safety != null && text == safetyQrContent(safety)
                scanResult = ok
                if (ok) setVerified(true)
            },
            onDismiss = { scanning = false },
        )
    }
}
