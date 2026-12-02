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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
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
import app.kuantum.core.SearchHit
import app.kuantum.ui.components.Avatar
import app.kuantum.ui.components.GroupItem
import app.kuantum.ui.components.SectionHeader
import app.kuantum.ui.components.SpinningShape
import app.kuantum.ui.formatListTime

@Composable
fun ChatsTab(messenger: Messenger, chats: List<ChatSummary>, onOpen: (chat: String, focusMessage: String?) -> Unit, onNew: () -> Unit) {
    var query by rememberSaveable { mutableStateOf("") }
    val typing by messenger.typing.collectAsStateWithLifecycle()
    val visible = if (query.isBlank()) chats else chats.filter {
        it.username.contains(query.trim(), ignoreCase = true) || it.displayName.contains(query.trim(), ignoreCase = true)
    }
    // Message search runs in the background, a moment after typing stops.
    var hits by remember { mutableStateOf<List<SearchHit>>(emptyList()) }
    LaunchedEffect(query) {
        hits = emptyList()
        if (query.isBlank()) return@LaunchedEffect
        delay(250)
        hits = withContext(Dispatchers.IO) { messenger.db.search(query) }
    }

    Column(Modifier.fillMaxSize().statusBarsPadding()) {
        TabHeader(title = "Chats", messenger = messenger, actionLabel = "New", onAction = onNew)
        SearchField(query, onChange = { query = it }, modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp))

        if (query.isNotBlank()) {
            SearchResults(query.trim(), visible, hits, typing.keys, onOpen)
        } else if (chats.isEmpty()) {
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
                        onClick = { onOpen(chat.username, null) },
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
        leadingContent = { Avatar(chat.username, 52.dp, name = chat.displayName, photo = chat.photo) },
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
        Text(chat.displayName, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/** Chats whose name matches, then messages containing the query (tap one to jump to it). */
@Composable
private fun SearchResults(query: String, chats: List<ChatSummary>, hits: List<SearchHit>, typing: Set<String>, onOpen: (String, String?) -> Unit) {
    val colors = MaterialTheme.colorScheme
    LazyColumn(
        contentPadding = PaddingValues(start = 12.dp, end = 12.dp, top = 4.dp, bottom = 16.dp),
        verticalArrangement = Arrangement.spacedBy(ListItemDefaults.SegmentedGap),
    ) {
        if (chats.isNotEmpty()) {
            item(key = "h-chats") { SectionHeader("Chats") }
            itemsIndexed(chats, key = { _, c -> "c-" + c.username }) { index, chat ->
                ChatRow(chat, chat.username in typing, index, chats.size, onClick = { onOpen(chat.username, null) }, modifier = Modifier.animateItem())
            }
        }
        if (hits.isNotEmpty()) {
            item(key = "h-messages") { SectionHeader("Messages") }
            itemsIndexed(hits, key = { _, h -> "m-" + h.id }) { index, hit ->
                GroupItem(
                    index = index,
                    count = hits.size,
                    title = hit.name,
                    leading = { Avatar(hit.chat, 44.dp, name = hit.name, photo = hit.photo) },
                    supporting = {
                        Text(
                            highlighted((if (hit.outgoing) "You: " else "") + snippet(hit.body, query), query, colors.primary),
                            style = MaterialTheme.typography.bodyMedium,
                            color = colors.onSurfaceVariant,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    },
                    trailing = { Text(formatListTime(hit.sentAt), style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant) },
                    onClick = { onOpen(hit.chat, hit.id) },
                    modifier = Modifier.animateItem(),
                )
            }
        }
        if (chats.isEmpty() && hits.isEmpty()) {
            item(key = "none") {
                Text(
                    "No chats or messages match \"$query\"",
                    style = MaterialTheme.typography.bodyMedium,
                    color = colors.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth().padding(32.dp),
                )
            }
        }
    }
}

/** The part of [body] around the first match, so the match is visible in two lines. */
private fun snippet(body: String, query: String): String {
    val at = body.indexOf(query, ignoreCase = true)
    val flat = body.replace('\n', ' ')
    return if (at <= 40) flat else "…" + flat.substring(at - 30)
}

private fun highlighted(text: String, query: String, color: androidx.compose.ui.graphics.Color) = buildAnnotatedString {
    append(text)
    var from = text.indexOf(query, ignoreCase = true)
    while (from >= 0) {
        addStyle(SpanStyle(color = color, fontWeight = FontWeight.SemiBold), from, from + query.length)
        from = text.indexOf(query, from + query.length, ignoreCase = true)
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

/**
 * Header of every tab (from the sample): big title on the left, optional pill button on the
 * right. A small status line appears only while the app is offline or reconnecting.
 */
@Composable
fun TabHeader(title: String, messenger: Messenger, actionLabel: String? = null, onAction: () -> Unit = {}) {
    val connection by messenger.connection.collectAsStateWithLifecycle()
    Row(
        Modifier.fillMaxWidth().heightIn(min = 72.dp).padding(start = 20.dp, end = 16.dp, top = 12.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.headlineLarge)
            AnimatedVisibility(connection != ConnectionState.ONLINE) { ConnectionLine(connection) }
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
        LoadingIndicator(Modifier.size(20.dp), color = colors.onSurfaceVariant)
        Spacer(Modifier.width(4.dp))
        Text(
            if (state == ConnectionState.OFFLINE) "Waiting for network…" else "Connecting…",
            style = MaterialTheme.typography.labelMedium,
            color = colors.onSurfaceVariant,
        )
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
