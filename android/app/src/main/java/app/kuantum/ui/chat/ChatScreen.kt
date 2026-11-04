package app.kuantum.ui.chat

import android.content.ClipData
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material.icons.rounded.AddCircleOutline
import androidx.compose.material.icons.rounded.AttachFile
import androidx.compose.material.icons.rounded.Image
import app.kuantum.core.preview
import android.content.ClipboardManager
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.Reply
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialShapes
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.graphics.shapes.Morph
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.kuantum.core.Kind
import app.kuantum.core.Message
import app.kuantum.core.Messenger
import app.kuantum.core.Status
import app.kuantum.ui.components.Avatar
import app.kuantum.ui.components.MorphShape
import app.kuantum.ui.components.VerifiedBadge
import app.kuantum.ui.formatDay
import app.kuantum.ui.formatTime
import app.kuantum.ui.home.StatusIcon
import app.kuantum.ui.localDate
import app.kuantum.ui.theme.Bubble
import kotlinx.coroutines.launch

private sealed interface ChatItem {
    val key: String

    data class Bubble(val message: Message, val joinsOlder: Boolean, val joinsNewer: Boolean) : ChatItem {
        override val key get() = message.id
    }

    data class Day(val label: String, override val key: String) : ChatItem
}

private const val GROUP_WINDOW_MS = 3 * 60 * 1000L

/** Newest-first list (for a reversed LazyColumn) with day chips and bubble grouping. */
private fun buildItems(messages: List<Message>): List<ChatItem> {
    fun joins(a: Message, b: Message) = a.kind == Kind.TEXT && b.kind == Kind.TEXT && a.outgoing == b.outgoing &&
        a.sentAt.localDate() == b.sentAt.localDate() && kotlin.math.abs(a.sentAt - b.sentAt) < GROUP_WINDOW_MS

    val out = ArrayList<ChatItem>(messages.size + 8)
    messages.forEachIndexed { i, m ->
        val newer = messages.getOrNull(i - 1)
        val older = messages.getOrNull(i + 1)
        out += ChatItem.Bubble(m, joinsOlder = older != null && joins(m, older), joinsNewer = newer != null && joins(m, newer))
        val day = m.sentAt.localDate()
        if (older == null || older.sentAt.localDate() != day) out += ChatItem.Day(formatDay(day), "day-$day")
    }
    return out
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun ChatScreen(messenger: Messenger, chat: String, onBack: () -> Unit, onOpenProfile: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val messages by remember(chat) { messenger.db.messages(chat) }.collectAsStateWithLifecycle(emptyList())
    val contact by remember(chat) { messenger.db.contactFlow(chat) }.collectAsStateWithLifecycle(null)
    val typing by messenger.typing.collectAsStateWithLifecycle()
    val items = remember(messages) { buildItems(messages) }
    val listState = rememberLazyListState()

    var text by rememberSaveable { mutableStateOf("") }
    var replyTo by remember { mutableStateOf<Message?>(null) }
    var menu by remember { mutableStateOf<Pair<Message, Rect>?>(null) }
    var confirmClear by remember { mutableStateOf(false) }
    var viewing by remember { mutableStateOf<Message?>(null) }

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
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle, chat) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> {
                    messenger.activeChat = chat
                    messenger.markRead(chat)
                }
                Lifecycle.Event.ON_PAUSE -> if (messenger.activeChat == chat) messenger.activeChat = null
                else -> Unit
            }
        }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            if (messenger.activeChat == chat) messenger.activeChat = null
        }
    }
    LaunchedEffect(messages.firstOrNull()?.id) {
        if (listState.firstVisibleItemIndex <= 3) listState.animateScrollToItem(0)
    }

    fun send() {
        val body = text.trim()
        if (body.isEmpty()) return
        messenger.send(chat, body, replyTo)
        text = ""
        replyTo = null
        scope.launch { listState.animateScrollToItem(0) }
    }

    val blur by animateFloatAsState(if (menu != null) 12f else 0f, MaterialTheme.motionScheme.fastEffectsSpec(), label = "blur")

    Box(Modifier.fillMaxSize().background(colors.background)) {
        Column(Modifier.fillMaxSize().imePadding().blur(blur.dp)) {
            ChatTopBar(
                name = chat,
                verified = contact?.verified == true,
                typing = typing.containsKey(chat),
                onBack = onBack,
                onOpenProfile = onOpenProfile,
                onClear = { confirmClear = true },
            )
            LazyColumn(
                state = listState,
                reverseLayout = true,
                modifier = Modifier.weight(1f).fillMaxWidth(),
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
                                modifier = Modifier.animateItem(),
                                onMenu = { rect -> menu = item.message to rect },
                                onOpenImage = { viewing = item.message },
                            )
                        }
                    }
                }
            }
            InputBar(
                text = text,
                onTextChange = {
                    text = it
                    if (it.isNotBlank()) messenger.typing(chat)
                },
                replyTo = replyTo,
                onCancelReply = { replyTo = null },
                onSend = ::send,
                onPickPhoto = { pickPhoto.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) },
                onPickFile = { pickFile.launch(arrayOf("*/*")) },
            )
        }

        menu?.let { (message, rect) ->
            MessageMenu(
                message = message,
                anchor = rect,
                onDismiss = { menu = null },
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
            text = { Text("Messages with @$chat are deleted from this phone. Your encrypted session stays intact.") },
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
    name: String,
    verified: Boolean,
    typing: Boolean,
    onBack: () -> Unit,
    onOpenProfile: () -> Unit,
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
                Avatar(name, 42.dp)
                Spacer(Modifier.width(12.dp))
                Column {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(name, style = MaterialTheme.typography.titleLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        if (verified) {
                            Spacer(Modifier.width(4.dp))
                            VerifiedBadge()
                        }
                    }
                    if (typing) {
                        Text("typing…", style = MaterialTheme.typography.labelMedium, color = colors.primary)
                    } else {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Rounded.Lock, contentDescription = null, tint = colors.primary, modifier = Modifier.size(12.dp))
                            Spacer(Modifier.width(3.dp))
                            Text("end-to-end encrypted", style = MaterialTheme.typography.labelMedium, color = colors.primary)
                        }
                    }
                }
            }
            Box {
                IconButton(onClick = { overflow = true }) { Icon(Icons.Rounded.MoreVert, contentDescription = "More") }
                DropdownMenu(expanded = overflow, onDismissRequest = { overflow = false }, shape = RoundedCornerShape(20.dp)) {
                    DropdownMenuItem(
                        text = { Text("Verify safety number") },
                        leadingIcon = { Icon(Icons.Rounded.Shield, contentDescription = null) },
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

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun MessageBubble(
    messenger: Messenger,
    item: ChatItem.Bubble,
    modifier: Modifier,
    onMenu: (Rect) -> Unit,
    onOpenImage: () -> Unit,
) {
    val m = item.message
    val big = 22.dp
    val small = 6.dp
    // Expressive grouping: corners facing a neighbouring bubble from the same sender tighten up.
    val shape = if (m.outgoing) {
        RoundedCornerShape(topStart = big, topEnd = if (item.joinsOlder) small else big, bottomEnd = if (item.joinsNewer) small else big, bottomStart = big)
    } else {
        RoundedCornerShape(topStart = if (item.joinsOlder) small else big, topEnd = big, bottomEnd = big, bottomStart = if (item.joinsNewer) small else big)
    }
    val container = if (m.outgoing) Bubble.outgoing else Bubble.incoming
    val content = if (m.outgoing) Bubble.onOutgoing else Bubble.onIncoming
    var coordinates by remember { mutableStateOf<LayoutCoordinates?>(null) }
    val openMenu = { coordinates?.takeIf { it.isAttached }?.let { onMenu(it.boundsInRoot()) } ?: Unit }

    Row(
        modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, top = if (item.joinsOlder) 1.dp else 6.dp, bottom = 1.dp),
        horizontalArrangement = if (m.outgoing) Arrangement.End else Arrangement.Start,
        verticalAlignment = Alignment.Bottom,
    ) {
        if (m.outgoing) {
            TimeLabel(m)
            Spacer(Modifier.width(6.dp))
        }
        Surface(
            shape = shape,
            color = container,
            contentColor = content,
            modifier = Modifier
                .widthIn(max = 296.dp)
                .onGloballyPositioned { coordinates = it }
                .clip(shape)
                .combinedClickable(
                    onClick = { if (m.status == Status.FAILED) openMenu() },
                    onLongClick = openMenu,
                ),
        ) {
            val attachment = m.attachment
            if (attachment != null && attachment.isImage) {
                // Photo fills the bubble (inset 4dp so the bubble colour frames it); caption below.
                Column(Modifier.width(IntrinsicSize.Min)) {
                    m.replyPreview?.let { Box(Modifier.padding(start = 10.dp, end = 10.dp, top = 8.dp)) { ReplyQuote(it, content) } }
                    Box(Modifier.padding(4.dp)) {
                        AttachmentImage(messenger, m, shape = RoundedCornerShape(18.dp), onOpen = onOpenImage)
                    }
                    if (m.body.isNotBlank()) {
                        Text(m.body, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.padding(start = 12.dp, end = 12.dp, bottom = 8.dp))
                    }
                }
            } else {
                Column(Modifier.padding(horizontal = 14.dp, vertical = 9.dp)) {
                    m.replyPreview?.let { ReplyQuote(it, content) }
                    if (attachment != null) AttachmentFile(messenger, m, content)
                    if (m.body.isNotBlank()) Text(m.body, style = MaterialTheme.typography.bodyLarge)
                }
            }
        }
        if (!m.outgoing) {
            Spacer(Modifier.width(6.dp))
            TimeLabel(m)
        }
    }
}

@Composable
private fun TimeLabel(m: Message) {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(bottom = 2.dp)) {
        Text(formatTime(m.sentAt), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (m.outgoing) {
            Spacer(Modifier.width(3.dp))
            StatusIcon(m.status, Modifier.size(15.dp))
        }
    }
}

@Composable
private fun ReplyQuote(preview: String, content: Color) {
    Row(
        Modifier.padding(bottom = 6.dp).clip(RoundedCornerShape(12.dp)).background(content.copy(alpha = 0.07f)).height(IntrinsicSize.Min),
    ) {
        Box(Modifier.width(3.dp).fillMaxHeight().background(MaterialTheme.colorScheme.primary))
        Text(
            preview,
            style = MaterialTheme.typography.bodyMedium,
            fontStyle = FontStyle.Italic,
            color = content.copy(alpha = 0.7f),
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
        )
    }
}

@Composable
private fun DayChip(label: String) {
    Box(Modifier.fillMaxWidth().padding(vertical = 10.dp), contentAlignment = Alignment.Center) {
        Surface(shape = CircleShape, color = MaterialTheme.colorScheme.surfaceContainerHighest) {
            Text(label, style = MaterialTheme.typography.labelMedium, modifier = Modifier.padding(horizontal = 14.dp, vertical = 5.dp),
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun SystemNotice(text: String) {
    Box(Modifier.fillMaxWidth().padding(horizontal = 32.dp, vertical = 8.dp), contentAlignment = Alignment.Center) {
        Surface(shape = RoundedCornerShape(16.dp), color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.6f)) {
            Row(Modifier.padding(horizontal = 14.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Rounded.Shield, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(8.dp))
                Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onPrimaryContainer, textAlign = TextAlign.Center)
            }
        }
    }
}

@Composable
private fun InputBar(
    text: String,
    onTextChange: (String) -> Unit,
    replyTo: Message?,
    onCancelReply: () -> Unit,
    onSend: () -> Unit,
    onPickPhoto: () -> Unit,
    onPickFile: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    var attachMenu by remember { mutableStateOf(false) }
    Surface(color = colors.background) {
        Column(Modifier.navigationBarsPadding()) {
            AnimatedVisibility(replyTo != null, enter = expandVertically() + fadeIn(), exit = shrinkVertically() + fadeOut()) {
                Row(
                    Modifier.fillMaxWidth().padding(start = 20.dp, end = 8.dp, top = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(Icons.AutoMirrored.Rounded.Reply, contentDescription = null, tint = colors.primary)
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text(if (replyTo?.outgoing == true) "Replying to yourself" else "Replying", style = MaterialTheme.typography.labelMedium, color = colors.primary)
                        Text(replyTo?.preview.orEmpty(), maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium,
                            color = colors.onSurfaceVariant)
                    }
                    IconButton(onClick = onCancelReply) { Icon(Icons.Rounded.Close, contentDescription = "Cancel reply") }
                }
            }
            Row(Modifier.padding(horizontal = 10.dp, vertical = 8.dp), verticalAlignment = Alignment.Bottom) {
                // Attach (where the sample has its emoji button): photo or any file.
                Box {
                    IconButton(onClick = { attachMenu = true }, modifier = Modifier.size(52.dp)) {
                        Icon(Icons.Rounded.AddCircleOutline, contentDescription = "Attach", tint = colors.onSurfaceVariant, modifier = Modifier.size(28.dp))
                    }
                    DropdownMenu(expanded = attachMenu, onDismissRequest = { attachMenu = false }, shape = RoundedCornerShape(20.dp)) {
                        DropdownMenuItem(
                            text = { Text("Photo") },
                            leadingIcon = { Icon(Icons.Rounded.Image, contentDescription = null) },
                            onClick = { attachMenu = false; onPickPhoto() },
                        )
                        DropdownMenuItem(
                            text = { Text("File") },
                            leadingIcon = { Icon(Icons.Rounded.AttachFile, contentDescription = null) },
                            onClick = { attachMenu = false; onPickFile() },
                        )
                    }
                }
                Surface(Modifier.weight(1f).heightIn(min = 52.dp), shape = RoundedCornerShape(26.dp), color = colors.surfaceContainerHigh) {
                    Box(Modifier.padding(horizontal = 20.dp, vertical = 14.dp), contentAlignment = Alignment.CenterStart) {
                        if (text.isEmpty()) Text("Message", style = MaterialTheme.typography.bodyLarge, color = colors.onSurfaceVariant)
                        BasicTextField(
                            value = text,
                            onValueChange = onTextChange,
                            textStyle = MaterialTheme.typography.bodyLarge.copy(color = colors.onSurface),
                            cursorBrush = SolidColor(colors.primary),
                            maxLines = 6,
                            keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
                Spacer(Modifier.width(8.dp))
                SendButton(enabled = text.isNotBlank(), onClick = onSend)
            }
        }
    }
}

/** Circle when idle; morphs into a 9-sided cookie and spins into place when there's text to send. */
@Composable
private fun SendButton(enabled: Boolean, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val morph = remember { Morph(MaterialShapes.Circle, MaterialShapes.Cookie9Sided) }
    val progress by animateFloatAsState(if (enabled) 1f else 0f, MaterialTheme.motionScheme.defaultSpatialSpec(), label = "morph")
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val pressScale by animateFloatAsState(if (pressed) 0.88f else 1f, MaterialTheme.motionScheme.fastSpatialSpec(), label = "press")
    val container = if (enabled) colors.primary else colors.surfaceContainerHigh
    Box(
        Modifier
            .size(52.dp)
            .scale(pressScale)
            .clip(MorphShape(morph, progress, rotation = progress * 40f))
            .background(container)
            .clickable(enabled = enabled, interactionSource = interaction, indication = null, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            Icons.AutoMirrored.Rounded.Send,
            contentDescription = "Send",
            tint = if (enabled) colors.onPrimary else colors.onSurfaceVariant,
            modifier = Modifier.size(22.dp),
        )
    }
}

/** Long-press menu over the blurred chat (sample: message_menu). */
@Composable
private fun MessageMenu(
    message: Message,
    anchor: Rect,
    onDismiss: () -> Unit,
    onReply: () -> Unit,
    onCopy: () -> Unit,
    onRetry: () -> Unit,
    onDelete: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val visible = remember { MutableTransitionState(false).apply { targetState = true } }
    Box(
        Modifier
            .fillMaxSize()
            .background(colors.scrim.copy(alpha = 0.12f))
            .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null, onClick = onDismiss),
    ) {
        Layout(content = {
            AnimatedVisibility(
                visibleState = visible,
                enter = scaleIn(
                    MaterialTheme.motionScheme.fastSpatialSpec(),
                    initialScale = 0.6f,
                    transformOrigin = TransformOrigin(if (message.outgoing) 1f else 0f, 0f),
                ) + fadeIn(MaterialTheme.motionScheme.fastEffectsSpec()),
            ) {
                Surface(
                    shape = RoundedCornerShape(24.dp),
                    color = colors.surfaceContainerLowest,
                    shadowElevation = 12.dp,
                    modifier = Modifier.width(220.dp),
                ) {
                    Column(Modifier.padding(vertical = 6.dp)) {
                        val actions = buildList {
                            if (message.status == Status.FAILED) add(Triple(Icons.Rounded.Refresh, "Retry", onRetry))
                            add(Triple(Icons.AutoMirrored.Rounded.Reply, "Reply", onReply))
                            if (message.body.isNotBlank()) add(Triple(Icons.Rounded.ContentCopy, "Copy", onCopy))
                            add(Triple(Icons.Rounded.DeleteOutline, "Delete for me", onDelete))
                        }
                        actions.forEachIndexed { i, (icon, label, action) ->
                            if (i > 0) HorizontalDivider(Modifier.padding(horizontal = 16.dp), color = colors.outlineVariant)
                            MenuRow(icon, label, destructive = label.startsWith("Delete")) {
                                action()
                                onDismiss()
                            }
                        }
                    }
                }
            }
        }) { measurables, constraints ->
            val card = measurables.first().measure(constraints.copy(minWidth = 0, minHeight = 0))
            layout(constraints.maxWidth, constraints.maxHeight) {
                val margin = 16.dp.roundToPx()
                val gap = 8.dp.roundToPx()
                var y = anchor.bottom.toInt() + gap
                if (y + card.height > constraints.maxHeight - margin * 3) y = anchor.top.toInt() - card.height - gap
                y = y.coerceIn(margin * 3, (constraints.maxHeight - card.height - margin).coerceAtLeast(margin * 3))
                val x = if (message.outgoing) (anchor.right.toInt() - card.width).coerceAtLeast(margin)
                else anchor.left.toInt().coerceAtMost(constraints.maxWidth - card.width - margin)
                card.place(x, y)
            }
        }
    }
}

@Composable
private fun MenuRow(icon: ImageVector, label: String, destructive: Boolean, onClick: () -> Unit) {
    val tint = if (destructive) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface
    Row(
        Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 18.dp, vertical = 13.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, contentDescription = null, tint = if (destructive) tint else MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.width(16.dp))
        Text(label, style = MaterialTheme.typography.bodyLarge, color = tint)
    }
}
