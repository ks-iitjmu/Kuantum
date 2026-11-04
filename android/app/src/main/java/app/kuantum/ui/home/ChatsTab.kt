package app.kuantum.ui.home

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Done
import androidx.compose.material.icons.rounded.DoneAll
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialShapes
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedListItem
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.kuantum.core.ChatSummary
import app.kuantum.core.ConnectionState
import app.kuantum.core.Kind
import app.kuantum.core.Messenger
import app.kuantum.core.Status
import app.kuantum.ui.components.Avatar
import app.kuantum.ui.components.SpinningShape
import app.kuantum.ui.components.VerifiedBadge
import app.kuantum.ui.formatListTime

@Composable
fun ChatsTab(messenger: Messenger, chats: List<ChatSummary>, onOpen: (String) -> Unit, onNew: () -> Unit) {
    var query by rememberSaveable { mutableStateOf("") }
    val typing by messenger.typing.collectAsStateWithLifecycle()
    val visible = if (query.isBlank()) chats else chats.filter { it.username.contains(query.trim(), ignoreCase = true) }

    Column(Modifier.fillMaxSize().statusBarsPadding()) {
        TabHeader(title = "Chats", messenger = messenger, actionLabel = "New", onAction = onNew)
        SearchField(query, onChange = { query = it }, modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp))

        if (chats.isEmpty()) {
            EmptyState(
                title = "No chats yet",
                body = "Start a conversation by looking someone up by their username.",
                action = "Start a chat",
                onAction = onNew,
            )
        } else {
            LazyColumn(
                contentPadding = PaddingValues(start = 12.dp, end = 12.dp, top = 4.dp, bottom = 16.dp),
                verticalArrangement = Arrangement.spacedBy(ListItemDefaults.SegmentedGap),
            ) {
                itemsIndexed(visible, key = { _, c -> c.username }) { index, chat ->
                    ChatRow(
                        chat = chat,
                        isTyping = typing.containsKey(chat.username),
                        index = index,
                        count = visible.size,
                        onClick = { onOpen(chat.username) },
                        modifier = Modifier.animateItem(),
                    )
                }
            }
        }
    }
}

@Composable
private fun ChatRow(chat: ChatSummary, isTyping: Boolean, index: Int, count: Int, onClick: () -> Unit, modifier: Modifier) {
    val colors = MaterialTheme.colorScheme
    SegmentedListItem(
        onClick = onClick,
        shapes = ListItemDefaults.segmentedShapes(index, count),
        modifier = modifier,
        colors = ListItemDefaults.segmentedColors(containerColor = colors.surfaceContainerLowest),
        leadingContent = { Avatar(chat.username, 52.dp) },
        supportingContent = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                when {
                    isTyping -> Text("typing…", color = colors.primary, style = MaterialTheme.typography.bodyMedium)
                    chat.lastBody == null -> Text("Say hi 👋", color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
                    else -> {
                        if (chat.lastOutgoing && chat.lastKind == Kind.TEXT) {
                            Text("You: ", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium, color = colors.onSurface)
                        }
                        Text(
                            chat.lastBody,
                            style = MaterialTheme.typography.bodyMedium,
                            color = if (chat.lastKind == Kind.SYSTEM) colors.primary else colors.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        },
        trailingContent = {
            Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(formatListTime(chat.lastAt), style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant)
                when {
                    chat.unread > 0 -> Box(
                        Modifier.heightIn(min = 22.dp).background(colors.primary, CircleShape).padding(horizontal = 7.dp),
                        contentAlignment = Alignment.Center,
                    ) { Text("${chat.unread}", color = colors.onPrimary, style = MaterialTheme.typography.labelMedium) }
                    chat.lastOutgoing && chat.lastBody != null && chat.lastKind == Kind.TEXT -> StatusIcon(chat.lastStatus, Modifier.size(18.dp))
                    else -> Spacer(Modifier.height(22.dp))
                }
            }
        },
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(chat.username, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (chat.verified) {
                Spacer(Modifier.width(4.dp))
                VerifiedBadge()
            }
        }
    }
}

/** Clock while sending, ✓ stored on server, ✓✓ delivered, ✓✓ in accent colour when read. */
@Composable
fun StatusIcon(status: Int, modifier: Modifier = Modifier) {
    val colors = MaterialTheme.colorScheme
    val (icon, tint) = when (status) {
        Status.PENDING -> Icons.Rounded.Schedule to colors.onSurfaceVariant
        Status.SENT -> Icons.Rounded.Done to colors.onSurfaceVariant
        Status.DELIVERED -> Icons.Rounded.DoneAll to colors.onSurfaceVariant
        Status.READ -> Icons.Rounded.DoneAll to colors.primary
        else -> Icons.Rounded.ErrorOutline to colors.error
    }
    Icon(icon, contentDescription = null, tint = tint, modifier = modifier)
}

/** Header from the sample: big title on the left, pill "+ New" button on the right. */
@Composable
fun TabHeader(title: String, messenger: Messenger, actionLabel: String?, onAction: () -> Unit) {
    val connection by messenger.connection.collectAsStateWithLifecycle()
    Row(
        Modifier.fillMaxWidth().padding(start = 20.dp, end = 16.dp, top = 12.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.headlineLarge)
            ConnectionLine(connection)
        }
        if (actionLabel != null) {
            Button(
                onClick = onAction,
                shapes = ButtonDefaults.shapes(),
                contentPadding = PaddingValues(start = 16.dp, end = 20.dp),
            ) {
                Icon(Icons.Rounded.Add, contentDescription = null, modifier = Modifier.size(20.dp))
                Spacer(Modifier.width(6.dp))
                Text(actionLabel, style = MaterialTheme.typography.titleMedium)
            }
        }
    }
}

@Composable
private fun ConnectionLine(state: ConnectionState) {
    val colors = MaterialTheme.colorScheme
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.height(22.dp)) {
        when (state) {
            ConnectionState.ONLINE -> {
                Icon(Icons.Rounded.Lock, contentDescription = null, tint = colors.primary, modifier = Modifier.size(14.dp))
                Spacer(Modifier.width(4.dp))
                Text("Post-quantum end-to-end encrypted", style = MaterialTheme.typography.labelMedium, color = colors.primary)
            }
            else -> {
                LoadingIndicator(Modifier.size(20.dp), color = colors.onSurfaceVariant)
                Spacer(Modifier.width(4.dp))
                Text(
                    if (state == ConnectionState.CONNECTING) "Connecting…" else "Waiting for network…",
                    style = MaterialTheme.typography.labelMedium,
                    color = colors.onSurfaceVariant,
                )
            }
        }
    }
}

/** Rounded search pill from the sample. */
@Composable
fun SearchField(query: String, onChange: (String) -> Unit, modifier: Modifier = Modifier) {
    val colors = MaterialTheme.colorScheme
    Surface(modifier.fillMaxWidth().height(48.dp), shape = CircleShape, color = colors.surfaceContainerHigh) {
        Row(Modifier.padding(horizontal = 14.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Rounded.Search, contentDescription = null, tint = colors.onSurfaceVariant)
            Spacer(Modifier.width(10.dp))
            Box(Modifier.weight(1f)) {
                if (query.isEmpty()) Text("Search", color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodyLarge)
                BasicTextField(
                    value = query,
                    onValueChange = onChange,
                    singleLine = true,
                    textStyle = MaterialTheme.typography.bodyLarge.copy(color = colors.onSurface),
                    cursorBrush = SolidColor(colors.primary),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            AnimatedVisibility(query.isNotEmpty()) {
                IconButton(onClick = { onChange("") }) { Icon(Icons.Rounded.Close, contentDescription = "Clear") }
            }
        }
    }
}

@Composable
fun EmptyState(title: String, body: String, action: String, onAction: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Column(
        Modifier.fillMaxSize().padding(32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Box(contentAlignment = Alignment.Center) {
            SpinningShape(MaterialShapes.Cookie9Sided, colors.primaryContainer, 140.dp)
            SpinningShape(MaterialShapes.Clover4Leaf, colors.surfaceContainerLowest, 70.dp, periodMs = 10_000)
        }
        Spacer(Modifier.height(24.dp))
        Text(title, style = MaterialTheme.typography.titleLarge)
        Spacer(Modifier.height(8.dp))
        Text(body, style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant, textAlign = TextAlign.Center)
        Spacer(Modifier.height(20.dp))
        Button(onClick = onAction, shapes = ButtonDefaults.shapes()) { Text(action) }
    }
}
