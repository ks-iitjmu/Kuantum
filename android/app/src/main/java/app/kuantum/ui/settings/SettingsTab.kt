package app.kuantum.ui.settings

import android.content.Intent
import android.os.Build
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.AlternateEmail
import androidx.compose.material.icons.rounded.ColorLens
import androidx.compose.material.icons.rounded.DarkMode
import androidx.compose.material.icons.rounded.DeleteForever
import androidx.compose.material.icons.rounded.Dns
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Key
import androidx.compose.material.icons.rounded.LightMode
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Palette
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material.icons.rounded.SettingsSuggest
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonGroupDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.ToggleButton
import androidx.compose.material3.ToggleButtonDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.kuantum.BuildConfig
import app.kuantum.core.AppContainer
import app.kuantum.core.ConnectionState
import app.kuantum.core.Messenger
import app.kuantum.core.ThemeMode
import app.kuantum.ui.components.InfoRow
import app.kuantum.ui.components.MadeWithLove
import app.kuantum.ui.components.ProfileScaffold
import app.kuantum.ui.components.SectionCard
import app.kuantum.ui.components.fingerprint
import kotlinx.coroutines.launch

@Composable
fun SettingsTab(container: AppContainer, messenger: Messenger, openPrivacy: () -> Unit) {
    val context = LocalContext.current
    val connection by messenger.connection.collectAsStateWithLifecycle()
    val themeMode by container.settings.themeMode.collectAsStateWithLifecycle()
    val dynamicColor by container.settings.dynamicColor.collectAsStateWithLifecycle()
    var about by remember { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf(false) }

    ProfileScaffold(
        name = messenger.username,
        subtitle = when (connection) {
            ConnectionState.ONLINE -> "online"
            ConnectionState.CONNECTING -> "connecting…"
            ConnectionState.OFFLINE -> "offline"
        },
        verified = false,
        fabIcon = Icons.Rounded.Share,
        fabDescription = "Share username",
        onFab = {
            val share = Intent(Intent.ACTION_SEND).setType("text/plain")
                .putExtra(Intent.EXTRA_TEXT, "Chat with me privately on Kuantum: my username is @${messenger.username}")
            context.startActivity(Intent.createChooser(share, "Share your username"))
        },
    ) {
        SectionCard {
            InfoRow(Icons.Rounded.AlternateEmail, messenger.username, "Username")
            InfoRow(Icons.Rounded.Key, messenger.identityKey.fingerprint(), "Identity key")
            InfoRow(Icons.Rounded.Dns, messenger.api.baseUrl.removePrefix("https://").removePrefix("http://"), "Server")
        }

        SectionCard {
            InfoRow(Icons.Rounded.Palette, "Theme")
            ThemePicker(themeMode, container.settings::setThemeMode)
            if (Build.VERSION.SDK_INT >= 31) {
                InfoRow(
                    Icons.Rounded.ColorLens,
                    "Dynamic color",
                    "Match your wallpaper",
                    trailing = { Switch(checked = dynamicColor, onCheckedChange = container.settings::setDynamicColor) },
                )
            }
        }

        SectionCard {
            InfoRow(
                Icons.Rounded.Lock,
                "Privacy and Security",
                "Encryption details and prekeys",
                modifier = Modifier.clickable(onClick = openPrivacy),
                trailing = { Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, contentDescription = null) },
            )
            InfoRow(
                Icons.Rounded.Info,
                "About Kuantum",
                "Version ${BuildConfig.VERSION_NAME}",
                modifier = Modifier.clickable { about = true },
                trailing = { Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, contentDescription = null) },
            )
        }

        SectionCard {
            InfoRow(
                Icons.Rounded.DeleteForever,
                "Delete account",
                "Removes your keys from the server and this phone",
                titleColor = MaterialTheme.colorScheme.error,
                modifier = Modifier.clickable { confirmDelete = true },
            )
        }

        Box(Modifier.fillMaxWidth().padding(vertical = 20.dp), contentAlignment = Alignment.Center) { MadeWithLove() }
    }

    if (about) {
        AlertDialog(
            onDismissRequest = { about = false },
            title = { Text("Kuantum ${BuildConfig.VERSION_NAME}") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text("A post-quantum, end-to-end encrypted messenger. The Signal protocol (PQXDH + Double Ratchet) is implemented from scratch in Rust on top of basic cryptographic primitives.")
                    MadeWithLove()
                }
            },
            confirmButton = { TextButton(onClick = { about = false }) { Text("Close") } },
        )
    }

    if (confirmDelete) {
        DeleteAccountDialog(container, onDismiss = { confirmDelete = false })
    }
}

/** Connected toggle buttons (Material 3 Expressive button group). */
@Composable
private fun ThemePicker(selected: ThemeMode, onSelect: (ThemeMode) -> Unit) {
    val options = listOf(
        Triple(ThemeMode.SYSTEM, "System", Icons.Rounded.SettingsSuggest),
        Triple(ThemeMode.LIGHT, "Light", Icons.Rounded.LightMode),
        Triple(ThemeMode.DARK, "Dark", Icons.Rounded.DarkMode),
    )
    Row(
        Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(ButtonGroupDefaults.ConnectedSpaceBetween),
    ) {
        options.forEachIndexed { index, (mode, label, icon) ->
            ToggleButton(
                checked = selected == mode,
                onCheckedChange = { onSelect(mode) },
                modifier = Modifier.weight(1f),
                shapes = when (index) {
                    0 -> ButtonGroupDefaults.connectedLeadingButtonShapes()
                    options.lastIndex -> ButtonGroupDefaults.connectedTrailingButtonShapes()
                    else -> ButtonGroupDefaults.connectedMiddleButtonShapes()
                },
            ) {
                Icon(icon, contentDescription = null, modifier = Modifier.padding(end = ToggleButtonDefaults.IconSpacing))
                Text(label)
            }
        }
    }
}

@Composable
private fun DeleteAccountDialog(container: AppContainer, onDismiss: () -> Unit) {
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        icon = { Icon(Icons.Rounded.DeleteForever, contentDescription = null) },
        title = { Text("Delete your account?") },
        text = {
            Column {
                Text("Your username, keys and all chats on this phone are erased. This can't be undone.")
                error?.let {
                    Spacer(Modifier.height(8.dp))
                    Text(it, color = MaterialTheme.colorScheme.error)
                }
            }
        },
        confirmButton = {
            TextButton(enabled = !busy, onClick = {
                busy = true
                scope.launch {
                    runCatching { container.deleteAccount() }.onFailure {
                        android.util.Log.w("Settings", "account deletion failed", it)
                        error = "Couldn't reach the server. Try again when you're online."
                        busy = false
                    }
                }
            }) {
                if (busy) LoadingIndicator() else Text("Delete", color = MaterialTheme.colorScheme.error)
            }
        },
        dismissButton = { TextButton(enabled = !busy, onClick = onDismiss) { Text("Cancel") } },
    )
}
