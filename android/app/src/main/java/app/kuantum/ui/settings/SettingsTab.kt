package app.kuantum.ui.settings

import android.content.Intent
import android.os.Build
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.DeleteForever
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Palette
import androidx.compose.material.icons.rounded.PersonAdd
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ButtonGroupDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.ToggleButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.kuantum.BuildConfig
import app.kuantum.core.AppContainer
import app.kuantum.core.Messenger
import app.kuantum.core.ThemeMode
import app.kuantum.core.displayName
import app.kuantum.ui.components.Avatar
import app.kuantum.ui.components.Group
import app.kuantum.ui.components.GroupItem
import app.kuantum.ui.components.MadeWithLove
import app.kuantum.ui.components.PhotoShape
import app.kuantum.ui.components.PhotoViewer
import app.kuantum.ui.components.rememberPhoto
import androidx.compose.foundation.clickable
import androidx.compose.ui.draw.clip
import app.kuantum.ui.components.SectionHeader
import app.kuantum.ui.home.TabHeader
import kotlinx.coroutines.launch

@Composable
fun SettingsTab(container: AppContainer, messenger: Messenger, openPrivacy: () -> Unit, openEditProfile: () -> Unit) {
    val context = LocalContext.current
    val themeMode by container.settings.themeMode.collectAsStateWithLifecycle()
    val dynamicColor by container.settings.dynamicColor.collectAsStateWithLifecycle()
    var about by remember { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf(false) }
    val chevron: @Composable () -> Unit = { Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, contentDescription = null) }

    Column(Modifier.fillMaxSize().statusBarsPadding().verticalScroll(rememberScrollState())) {
        TabHeader(title = "Settings", messenger = messenger)
        Column(Modifier.padding(horizontal = 12.dp)) {
            ProfileCard(messenger, onEdit = openEditProfile)

            SectionHeader("Appearance")
            Group {
                val dynamicAvailable = Build.VERSION.SDK_INT >= 31
                val count = if (dynamicAvailable) 2 else 1
                GroupItem(
                    index = 0,
                    count = count,
                    title = "Theme",
                    icon = Icons.Rounded.Palette,
                    supporting = { ThemePicker(themeMode, container.settings::setThemeMode) },
                )
                if (dynamicAvailable) {
                    GroupItem(
                        index = 1,
                        count = count,
                        title = "Dynamic color",
                        subtitle = "Match your wallpaper",
                        icon = Icons.Rounded.AutoAwesome,
                        onClick = { container.settings.setDynamicColor(!dynamicColor) },
                        trailing = { Switch(checked = dynamicColor, onCheckedChange = container.settings::setDynamicColor) },
                    )
                }
            }

            SectionHeader("General")
            Group {
                GroupItem(0, 3, "Privacy and Security", icon = Icons.Rounded.Lock, subtitle = "Encryption and security codes",
                    onClick = openPrivacy, trailing = chevron)
                GroupItem(1, 3, "Invite a friend", icon = Icons.Rounded.PersonAdd, subtitle = "Share your username", onClick = {
                    val share = Intent(Intent.ACTION_SEND).setType("text/plain")
                        .putExtra(Intent.EXTRA_TEXT, "Chat with me on Kuantum! My username is @${messenger.username}")
                    context.startActivity(Intent.createChooser(share, "Invite a friend"))
                }, trailing = chevron)
                GroupItem(2, 3, "About Kuantum", icon = Icons.Rounded.Info, subtitle = "Version ${BuildConfig.VERSION_NAME}",
                    onClick = { about = true }, trailing = chevron)
            }

            Spacer(Modifier.height(20.dp))
            Group {
                GroupItem(0, 1, "Delete account", icon = Icons.Rounded.DeleteForever, subtitle = "Permanently erase your account and chats",
                    destructive = true, onClick = { confirmDelete = true })
            }

            Box(Modifier.fillMaxWidth().padding(vertical = 28.dp), contentAlignment = Alignment.Center) { MadeWithLove() }
        }
    }

    if (about) {
        AlertDialog(
            onDismissRequest = { about = false },
            title = { Text("Kuantum ${BuildConfig.VERSION_NAME}") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text("Private messaging where only you and the people you talk to can read what's sent.")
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

/** Your photo, name and about, with an edit button. */
@Composable
private fun ProfileCard(messenger: Messenger, onEdit: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val profile by remember { messenger.db.profileFlow(messenger.username) }.collectAsStateWithLifecycle(null)
    val name = displayName(messenger.username, profile)
    var viewingPhoto by remember { mutableStateOf(false) }
    Surface(onClick = onEdit, shape = MaterialTheme.shapes.extraLarge, color = colors.secondaryContainer, modifier = Modifier.fillMaxWidth()) {
        Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
            Avatar(
                messenger.username,
                72.dp,
                name = name,
                photo = profile?.photo,
                modifier = if (profile?.photo != null) Modifier.clip(PhotoShape).clickable { viewingPhoto = true } else Modifier,
            )
            Spacer(Modifier.width(16.dp))
            Column(Modifier.weight(1f)) {
                Text(name, style = MaterialTheme.typography.titleLarge, color = colors.onSecondaryContainer, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(
                    profile?.about?.takeIf { it.isNotBlank() } ?: "@${messenger.username}",
                    style = MaterialTheme.typography.bodyMedium,
                    color = colors.onSecondaryContainer.copy(alpha = 0.75f),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Spacer(Modifier.width(8.dp))
            FilledTonalButton(
                onClick = onEdit,
                shapes = ButtonDefaults.shapes(),
                contentPadding = ButtonDefaults.SmallContentPadding,
            ) {
                Icon(Icons.Rounded.Edit, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text("Edit")
            }
        }
    }
    if (viewingPhoto) PhotoViewer(rememberPhoto(profile?.photo), onDismiss = { viewingPhoto = false }, title = name)
}

/** Connected toggle buttons (Material 3 Expressive button group). */
@Composable
private fun ThemePicker(selected: ThemeMode, onSelect: (ThemeMode) -> Unit) {
    val options = listOf(
        ThemeMode.SYSTEM to "System",
        ThemeMode.LIGHT to "Light",
        ThemeMode.DARK to "Dark",
    )
    Row(
        Modifier.fillMaxWidth().padding(top = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(ButtonGroupDefaults.ConnectedSpaceBetween),
    ) {
        options.forEachIndexed { index, (mode, label) ->
            ToggleButton(
                checked = selected == mode,
                onCheckedChange = { onSelect(mode) },
                modifier = Modifier.weight(1f),
                shapes = when (index) {
                    0 -> ButtonGroupDefaults.connectedLeadingButtonShapes()
                    options.lastIndex -> ButtonGroupDefaults.connectedTrailingButtonShapes()
                    else -> ButtonGroupDefaults.connectedMiddleButtonShapes()
                },
                contentPadding = ButtonDefaults.SmallContentPadding,
            ) {
                Text(label, maxLines = 1)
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
                Text("Your account, profile and all chats on this phone will be erased. This can't be undone.")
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
                        error = "Couldn't connect. Try again when you're online."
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
