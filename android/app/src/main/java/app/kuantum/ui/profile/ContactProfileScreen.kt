package app.kuantum.ui.profile

import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Chat
import androidx.compose.material.icons.rounded.AlternateEmail
import androidx.compose.material.icons.rounded.Cake
import androidx.compose.material.icons.rounded.Info
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.kuantum.core.Messenger
import app.kuantum.ui.components.Group
import app.kuantum.ui.components.GroupItem
import app.kuantum.ui.components.PhotoViewer
import app.kuantum.ui.components.ProfileScaffold
import app.kuantum.ui.components.rememberPhoto
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.kuantum.ui.formatBirthday

@Composable
fun ContactProfileScreen(messenger: Messenger, username: String, onBack: () -> Unit, onMessage: () -> Unit) {
    val contact by remember(username) { messenger.db.contactFlow(username) }.collectAsStateWithLifecycle(null)
    val profile = contact?.profile
    val name = contact?.displayName ?: username
    var viewingPhoto by remember { mutableStateOf(false) }

    ProfileScaffold(
        username = username,
        name = name,
        subtitle = "@$username",
        photo = profile?.photo,
        fabIcon = Icons.AutoMirrored.Rounded.Chat,
        fabDescription = "Message",
        onFab = onMessage,
        onBack = onBack,
        onPhotoClick = { viewingPhoto = true },
    ) {
        val rows = buildList {
            profile?.about?.takeIf { it.isNotBlank() }?.let { add(Triple(Icons.Rounded.Info, it, "About")) }
            profile?.birthdayDate?.let { add(Triple(Icons.Rounded.Cake, formatBirthday(it), "Birthday")) }
            add(Triple(Icons.Rounded.AlternateEmail, "@$username", "Username"))
        }
        Group {
            rows.forEachIndexed { i, (icon, title, subtitle) -> GroupItem(i, rows.size, title, icon = icon, subtitle = subtitle, titleMaxLines = 4) }
        }
        Spacer(Modifier.height(16.dp))
    }

    if (viewingPhoto) PhotoViewer(rememberPhoto(profile?.photo), onDismiss = { viewingPhoto = false }, title = name)
}
