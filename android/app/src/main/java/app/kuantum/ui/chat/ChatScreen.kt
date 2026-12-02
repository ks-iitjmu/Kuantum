package app.kuantum.ui.chat

import android.content.ClipData
import android.content.ClipboardManager
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.KeyboardArrowUp
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.Person
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialShapes
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SmallFloatingActionButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.toShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import app.kuantum.core.Kind
import app.kuantum.core.Message
import app.kuantum.core.Messenger
import app.kuantum.core.Presence
import app.kuantum.ui.components.Avatar
import app.kuantum.ui.formatLastSeen
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Messages loaded per page; more are loaded while scrolling up. */
private const val PAGE = 60

@Composable
fun ChatScreen(messenger: Messenger, chat: String, focusMessage: String?, onBack: () -> Unit, onOpenProfile: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val contact by remember(chat) { messenger.db.contactFlow(chat) }.collectAsStateWithLifecycle(null)
    val typing by messenger.typing.collectAsStateWithLifecycle()
    val name = contact?.displayName ?: chat
    val listState = rememberLazyListState()
    val player = remember { VoicePlayer(messenger, scope) }
    DisposableEffect(Unit) { onDispose { player.release() } }

    // Paging: only the newest [limit] messages are loaded.
    var limit by rememberSaveable { mutableIntStateOf(PAGE) }
    var messages by remember { mutableStateOf<List<Message>?>(null) }
    LaunchedEffect(chat, limit) { messenger.db.messages(chat, limit).collect { messages = it } }
    val loaded = messages.orEmpty()
    val items = remember(loaded) { buildItems(loaded) }
    val currentItems by rememberUpdatedState(items) // for coroutines that outlive this composition
    LaunchedEffect(listState, items.size) {
        // Near the top (the end of the reversed list) with a full page loaded: load the next page.
        snapshotFlow { (listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0) >= items.size - 15 }
            .first { it }
        if (loaded.size >= limit) limit += PAGE
    }

    var text by rememberSaveable { mutableStateOf("") }
    var replyTo by remember { mutableStateOf<Message?>(null) }
    var menu by remember { mutableStateOf<Pair<Message, Rect>?>(null) }
    var confirmClear by remember { mutableStateOf(false) }
    var viewing by remember { mutableStateOf<Message?>(null) }
    var highlighted by remember { mutableStateOf<String?>(null) }

    // In-chat search.
    var searching by rememberSaveable { mutableStateOf(false) }
    var query by rememberSaveable { mutableStateOf("") }
    var matches by remember { mutableStateOf<List<String>>(emptyList()) }
    var matchIndex by remember { mutableIntStateOf(0) }

    /** Loads enough pages to include [id], scrolls to it and flashes it. */
    suspend fun focus(id: String) {
        val position = withContext(Dispatchers.IO) { messenger.db.messagePosition(chat, id) } ?: return
        if (position >= limit) limit = position + PAGE
        val index = snapshotFlow { currentItems.indexOfFirst { it.key == id } }.first { it >= 0 }
        listState.animateScrollToItem(index, scrollOffset = -listState.layoutInfo.viewportSize.height / 3)
        highlighted = id
        delay(1_600)
        if (highlighted == id) highlighted = null
    }
    LaunchedEffect(focusMessage) { focusMessage?.let { focus(it) } }
    LaunchedEffect(query, searching) {
        if (!searching || query.isBlank()) {
            matches = emptyList()
            return@LaunchedEffect
        }
        delay(250)
        matches = withContext(Dispatchers.IO) { messenger.db.searchChat(chat, query) }
        matchIndex = 0
        matches.firstOrNull()?.let { focus(it) }
    }

    // Online / last seen, refreshed while the chat is on screen.
    var presence by remember { mutableStateOf<Presence?>(null) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(chat) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                presence = messenger.presence(chat)
                delay(15_000)
            }
        }
    }

    // Attaching sends right away; whatever is typed becomes the caption.
    fun attach(uri: android.net.Uri?) {
        uri ?: return
        messenger.sendAttachment(chat, uri, text.trim(), replyTo)
        text = ""
        replyTo = null
        scope.launch { listState.animateScrollToItem(0) }
    }
    val pickPhoto = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { attach(it) }
    val pickFile = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { attach(it) }
    LaunchedEffect(messenger) {
        messenger.errors.collect { Toast.makeText(context, it, Toast.LENGTH_SHORT).show() }
    }

    // Read receipts and notifications depend on whether this chat is on screen.
    DisposableEffect(lifecycle, chat) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> {
                    messenger.activeChat = chat
                    messenger.markRead(chat)
                }
                Lifecycle.Event.ON_PAUSE -> {
                    if (messenger.activeChat == chat) messenger.activeChat = null
                    player.release()
                }
                else -> Unit
            }
        }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            if (messenger.activeChat == chat) messenger.activeChat = null
        }
    }

    // Follow new messages when already at the bottom; otherwise count them on the jump button.
    val atBottom by remember { derivedStateOf { listState.firstVisibleItemIndex <= 2 } }
    var unseen by remember { mutableIntStateOf(0) }
    var newestSeen by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(loaded.firstOrNull()?.id) {
        val newest = loaded.firstOrNull() ?: return@LaunchedEffect
        if (newestSeen != null && newestSeen != newest.id) {
            if (atBottom || newest.outgoing) listState.animateScrollToItem(0) else unseen++
        }
        newestSeen = newest.id
    }
    LaunchedEffect(atBottom) { if (atBottom) unseen = 0 }

    fun send() {
        val body = text.trim()
        if (body.isEmpty()) return
        messenger.send(chat, body, replyTo)
        text = ""
        replyTo = null
        scope.launch { listState.animateScrollToItem(0) }
    }

    BackHandler(searching) {
        searching = false
        query = ""
    }

    val blur by animateFloatAsState(if (menu != null) 12f else 0f, MaterialTheme.motionScheme.fastEffectsSpec(), label = "blur")

    Box(Modifier.fillMaxSize().background(colors.background)) {
        Column(Modifier.fillMaxSize().imePadding().blur(blur.dp)) {
            AnimatedContent(searching, transitionSpec = { fadeIn() togetherWith fadeOut() }, label = "topbar") { isSearching ->
                if (isSearching) {
                    SearchBar(
                        query = query,
                        onQuery = { query = it },
                        position = if (matches.isEmpty()) null else matchIndex + 1 to matches.size,
                        onOlder = {
                            if (matchIndex < matches.lastIndex) {
                                matchIndex++
                                scope.launch { focus(matches[matchIndex]) }
                            }
                        },
                        onNewer = {
                            if (matchIndex > 0) {
                                matchIndex--
                                scope.launch { focus(matches[matchIndex]) }
                            }
                        },
                        onClose = {
                            searching = false
                            query = ""
                        },
                    )
                } else {
                    ChatTopBar(
                        username = chat,
                        name = name,
                        photo = contact?.profile?.photo,
                        status = when {
                            typing.containsKey(chat) -> "typing…"
                            presence?.online == true -> "online"
                            else -> presence?.lastSeenMs?.let(::formatLastSeen)
                        },
                        onBack = onBack,
                        onOpenProfile = onOpenProfile,
                        onSearch = { searching = true },
                        onClear = { confirmClear = true },
                    )
                }
            }
            Box(Modifier.weight(1f).fillMaxWidth()) {
                if (messages?.isEmpty() == true) {
                    EmptyChat(name, chat, contact?.profile?.photo)
                }
                LazyColumn(
                    state = listState,
                    reverseLayout = true,
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(vertical = 8.dp),
                ) {
                    items(items, key = { it.key }, contentType = { it::class }) { item ->
                        when (item) {
                            is ChatItem.Day -> DayChip(item.label)
                            is ChatItem.Bubble -> if (item.message.kind == Kind.SYSTEM) {
                                SystemNotice(item.message.body)
                            } else {
                                MessageBubble(
                                    messenger = messenger,
                                    item = item,
                                    highlighted = highlighted == item.message.id,
                                    query = if (searching) query else null,
                                    player = player,
                                    modifier = Modifier.animateItem(),
                                    onMenu = { rect -> menu = item.message to rect },
                                    onOpenImage = { viewing = item.message },
                                    onReply = { replyTo = item.message },
                                    onOpenReply = { id -> scope.launch { focus(id) } },
                                )
                            }
                        }
                    }
                }
                androidx.compose.animation.AnimatedVisibility(
                    !atBottom,
                    enter = scaleIn() + fadeIn(),
                    exit = scaleOut() + fadeOut(),
                    modifier = Modifier.align(Alignment.BottomEnd).padding(16.dp),
                ) {
                    BadgedBox(badge = { if (unseen > 0) Badge { Text("$unseen") } }) {
                        SmallFloatingActionButton(
                            onClick = { scope.launch { listState.animateScrollToItem(0) } },
                            shape = MaterialShapes.Cookie9Sided.toShape(),
                            containerColor = colors.surfaceContainerHigh,
                        ) { Icon(Icons.Rounded.KeyboardArrowDown, contentDescription = "Jump to latest") }
                    }
                }
            }
            Composer(
                text = text,
                onTextChange = {
                    text = it
                    if (it.isNotBlank()) messenger.typing(chat)
                },
                replyTo = replyTo,
                replyName = name,
                onCancelReply = { replyTo = null },
                onSend = ::send,
                onPickPhoto = { pickPhoto.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) },
                onPickFile = { pickFile.launch(arrayOf("*/*")) },
                onVoice = { recording ->
                    messenger.sendVoice(chat, recording.file, recording.durationMs, recording.waveform, replyTo)
                    replyTo = null
                    scope.launch { listState.animateScrollToItem(0) }
                },
                onHint = { Toast.makeText(context, it, Toast.LENGTH_SHORT).show() },
            )
        }

        menu?.let { (message, rect) ->
            MessageMenu(
                message = message,
                anchor = rect,
                onDismiss = { menu = null },
                onReact = { messenger.react(message, it) },
                onReply = { replyTo = message },
                onCopy = {
                    context.getSystemService(ClipboardManager::class.java)
                        ?.setPrimaryClip(ClipData.newPlainText("message", message.body))
                },
                onRetry = { messenger.retry(message) },
                onDelete = { messenger.deleteMessage(message) },
            )
        }
    }

    viewing?.let { ImageViewer(messenger, it, onDismiss = { viewing = null }) }

    if (confirmClear) {
        AlertDialog(
            onDismissRequest = { confirmClear = false },
            title = { Text("Clear chat history?") },
            text = { Text("All messages with $name will be deleted from this phone.") },
            confirmButton = {
                TextButton(onClick = {
                    confirmClear = false
                    messenger.clearChat(chat)
                }) { Text("Clear", color = colors.error) }
            },
            dismissButton = { TextButton(onClick = { confirmClear = false }) { Text("Cancel") } },
        )
    }
}

@Composable
private fun ChatTopBar(
    username: String,
    name: String,
    photo: ByteArray?,
    status: String?,
    onBack: () -> Unit,
    onOpenProfile: () -> Unit,
    onSearch: () -> Unit,
    onClear: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    var overflow by remember { mutableStateOf(false) }
    Surface(color = colors.surfaceContainerLowest.copy(alpha = 0.96f), contentColor = colors.onSurface, shadowElevation = 1.dp) {
        Row(
            Modifier.fillMaxWidth().statusBarsPadding().height(64.dp).padding(horizontal = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "Back") }
            Row(
                Modifier.weight(1f).clip(RoundedCornerShape(20.dp)).clickable(onClick = onOpenProfile).padding(horizontal = 6.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Avatar(username, 42.dp, name = name, photo = photo)
                Spacer(Modifier.width(12.dp))
                Column {
                    Text(name, style = MaterialTheme.typography.titleLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    AnimatedVisibility(status != null) {
                        Text(
                            status.orEmpty(),
                            style = MaterialTheme.typography.labelMedium,
                            color = if (status == "typing…" || status == "online") colors.primary else colors.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
            IconButton(onClick = onSearch) { Icon(Icons.Rounded.Search, contentDescription = "Search in chat") }
            Box {
                IconButton(onClick = { overflow = true }) { Icon(Icons.Rounded.MoreVert, contentDescription = "More") }
                DropdownMenu(expanded = overflow, onDismissRequest = { overflow = false }, shape = RoundedCornerShape(20.dp)) {
                    DropdownMenuItem(
                        text = { Text("View profile") },
                        leadingIcon = { Icon(Icons.Rounded.Person, contentDescription = null) },
                        onClick = { overflow = false; onOpenProfile() },
                    )
                    DropdownMenuItem(
                        text = { Text("Clear history") },
                        leadingIcon = { Icon(Icons.Rounded.DeleteOutline, contentDescription = null) },
                        onClick = { overflow = false; onClear() },
                    )
                }
            }
        }
    }
}

/** Search inside one chat: a text field with "n of m" and arrows to step through the matches. */
@Composable
private fun SearchBar(
    query: String,
    onQuery: (String) -> Unit,
    position: Pair<Int, Int>?,
    onOlder: () -> Unit,
    onNewer: () -> Unit,
    onClose: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { focus.requestFocus() }
    Surface(color = colors.surfaceContainerLowest, shadowElevation = 1.dp) {
        Row(
            Modifier.fillMaxWidth().statusBarsPadding().height(64.dp).padding(horizontal = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = onClose) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "Close search") }
            Box(Modifier.weight(1f).padding(horizontal = 4.dp)) {
                if (query.isEmpty()) Text("Search this chat", style = MaterialTheme.typography.bodyLarge, color = colors.onSurfaceVariant)
                BasicTextField(
                    value = query,
                    onValueChange = onQuery,
                    singleLine = true,
                    textStyle = MaterialTheme.typography.bodyLarge.copy(color = colors.onSurface),
                    cursorBrush = SolidColor(colors.primary),
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                    keyboardActions = KeyboardActions(onSearch = { onOlder() }),
                    modifier = Modifier.fillMaxWidth().focusRequester(focus),
                )
            }
            if (query.isNotBlank()) {
                Text(
                    position?.let { "${it.first} of ${it.second}" } ?: "No results",
                    style = MaterialTheme.typography.labelMedium,
                    color = colors.onSurfaceVariant,
                )
            }
            IconButton(onClick = onOlder, enabled = position != null && position.first < position.second) {
                Icon(Icons.Rounded.KeyboardArrowUp, contentDescription = "Older match")
            }
            IconButton(onClick = onNewer, enabled = position != null && position.first > 1) {
                Icon(Icons.Rounded.KeyboardArrowDown, contentDescription = "Newer match")
            }
        }
    }
}

/** A friendly start for a chat with no messages yet. */
@Composable
private fun EmptyChat(name: String, username: String, photo: ByteArray?) {
    Column(
        Modifier.fillMaxSize().padding(32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Avatar(username, 96.dp, name = name, photo = photo)
        Spacer(Modifier.height(16.dp))
        Text(name, style = MaterialTheme.typography.titleLarge)
        Spacer(Modifier.height(6.dp))
        Text(
            "Say hi 👋 to start the conversation.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
    }
}
