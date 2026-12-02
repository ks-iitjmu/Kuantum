package app.kuantum.ui.home

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Chat
import androidx.compose.material.icons.automirrored.rounded.Chat
import androidx.compose.material.icons.outlined.People
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.rounded.People
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.ShortNavigationBar
import androidx.compose.material3.ShortNavigationBarItem
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.kuantum.core.AppContainer
import app.kuantum.core.Messenger
import app.kuantum.ui.settings.SettingsTab

private enum class Tab(val label: String, val selected: ImageVector, val unselected: ImageVector) {
    Chats("Chats", Icons.AutoMirrored.Rounded.Chat, Icons.AutoMirrored.Outlined.Chat),
    Contacts("Contacts", Icons.Rounded.People, Icons.Outlined.People),
    Settings("Settings", Icons.Rounded.Settings, Icons.Outlined.Settings),
}

@Composable
fun HomeScreen(
    container: AppContainer,
    messenger: Messenger,
    openChat: (chat: String, focusMessage: String?) -> Unit,
    openProfile: (String) -> Unit,
    openPrivacy: () -> Unit,
    openEditProfile: () -> Unit,
) {
    var tab by rememberSaveable { mutableStateOf(Tab.Chats) }
    var newChat by rememberSaveable { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val chats by messenger.db.chats().collectAsStateWithLifecycle(emptyList())
    val unread = chats.count { it.unread > 0 }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        contentWindowInsets = WindowInsets(0, 0, 0, 0), // each tab handles the status bar itself
        bottomBar = {
            ShortNavigationBar(containerColor = MaterialTheme.colorScheme.surfaceContainerLow) {
                Tab.entries.forEach { t ->
                    ShortNavigationBarItem(
                        selected = tab == t,
                        onClick = { tab = t },
                        icon = {
                            BadgedBox(badge = { if (t == Tab.Chats && unread > 0) Badge { Text("$unread") } }) {
                                Icon(if (tab == t) t.selected else t.unselected, contentDescription = null)
                            }
                        },
                        label = { Text(t.label) },
                    )
                }
            }
        },
    ) { padding ->
        Box(Modifier.fillMaxSize().padding(padding)) {
            AnimatedContent(tab, transitionSpec = { fadeIn() togetherWith fadeOut() }, label = "tab") { current ->
                when (current) {
                    Tab.Chats -> ChatsTab(messenger, chats, onOpen = openChat, onNew = { newChat = true })
                    Tab.Contacts -> ContactsTab(messenger, onOpen = openProfile, onNew = { newChat = true })
                    Tab.Settings -> SettingsTab(container, messenger, openPrivacy = openPrivacy, openEditProfile = openEditProfile)
                }
            }
        }
    }

    if (newChat) {
        NewChatSheet(messenger, scope, onDismiss = { newChat = false }, onStarted = { name ->
            newChat = false
            openChat(name, null)
        })
    }
}
