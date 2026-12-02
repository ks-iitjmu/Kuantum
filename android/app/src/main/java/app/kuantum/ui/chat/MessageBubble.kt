package app.kuantum.ui.chat

import android.util.Patterns
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Reply
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.kuantum.core.Kind
import app.kuantum.core.Message
import app.kuantum.core.Messenger
import app.kuantum.core.Status
import app.kuantum.ui.formatDay
import app.kuantum.ui.formatTime
import app.kuantum.ui.home.StatusIcon
import app.kuantum.ui.localDate
import app.kuantum.ui.theme.Bubble
import kotlin.math.roundToInt
import kotlinx.coroutines.launch

sealed interface ChatItem {
    val key: String

    data class Bubble(val message: Message, val joinsOlder: Boolean, val joinsNewer: Boolean) : ChatItem {
        override val key get() = message.id
    }

    data class Day(val label: String, override val key: String) : ChatItem
}

private const val GROUP_WINDOW_MS = 3 * 60 * 1000L

/** Newest-first list (for a reversed LazyColumn) with day chips and bubble grouping. */
fun buildItems(messages: List<Message>): List<ChatItem> {
    fun joins(a: Message, b: Message) = a.kind == Kind.TEXT && b.kind == Kind.TEXT && a.outgoing == b.outgoing &&
        a.reactions.isEmpty() && b.reactions.isEmpty() &&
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

/** One to three emoji and nothing else: shown large, without a bubble. */
private fun isJumboEmoji(text: String): Boolean {
    if (text.isBlank() || text.length > 24) return false
    var count = 0
    var i = 0
    while (i < text.length) {
        val cp = text.codePointAt(i)
        i += Character.charCount(cp)
        when {
            cp == 0x200D || cp in 0xFE00..0xFE0F || cp in 0x1F3FB..0x1F3FF || cp == 0x20E3 || cp in 0xE0020..0xE007F -> Unit
            cp in 0x1F000..0x1FAFF || cp in 0x2600..0x27BF || cp in 0x2B00..0x2BFF || cp in 0x1F1E6..0x1F1FF -> count++
            Character.isWhitespace(cp) -> Unit
            else -> return false
        }
    }
    return count in 1..3
}

/** Message text with tappable links and, while searching, the matches highlighted. */
private fun messageText(text: String, query: String?, link: Color, highlight: Color): AnnotatedString = buildAnnotatedString {
    append(text)
    val matcher = Patterns.WEB_URL.matcher(text)
    while (matcher.find()) {
        val url = matcher.group()
        // Only things that clearly are links: a scheme, "www." or a path.
        if (!url.contains("://") && !url.startsWith("www.", ignoreCase = true) && !url.contains('/')) continue
        val target = if (url.contains("://")) url else "https://$url"
        addLink(LinkAnnotation.Url(target, TextLinkStyles(SpanStyle(color = link, textDecoration = TextDecoration.Underline))), matcher.start(), matcher.end())
    }
    val q = query?.trim().orEmpty()
    if (q.isNotEmpty()) {
        var from = text.indexOf(q, ignoreCase = true)
        while (from >= 0) {
            addStyle(SpanStyle(background = highlight), from, from + q.length)
            from = text.indexOf(q, from + q.length, ignoreCase = true)
        }
    }
}

@Composable
fun MessageBubble(
    messenger: Messenger,
    item: ChatItem.Bubble,
    highlighted: Boolean,
    query: String?,
    player: VoicePlayer,
    modifier: Modifier,
    onMenu: (Rect) -> Unit,
    onOpenImage: () -> Unit,
    onReply: () -> Unit,
    onOpenReply: (String) -> Unit,
) {
    val m = item.message
    val colors = MaterialTheme.colorScheme
    val big = 22.dp
    val small = 6.dp
    // Expressive grouping: corners facing a neighbouring bubble from the same sender tighten up.
    val shape = if (m.outgoing) {
        RoundedCornerShape(topStart = big, topEnd = if (item.joinsOlder) small else big, bottomEnd = if (item.joinsNewer) small else big, bottomStart = big)
    } else {
        RoundedCornerShape(topStart = if (item.joinsOlder) small else big, topEnd = big, bottomEnd = big, bottomStart = if (item.joinsNewer) small else big)
    }
    val attachment = m.attachment
    val jumbo = attachment == null && m.replyPreview == null && isJumboEmoji(m.body)
    val base = if (m.outgoing) Bubble.outgoing else Bubble.incoming
    val container by animateColorAsState(
        when {
            highlighted -> colors.tertiaryContainer
            jumbo -> Color.Transparent
            else -> base
        },
        MaterialTheme.motionScheme.slowEffectsSpec(),
        label = "highlight",
    )
    val content = if (m.outgoing) Bubble.onOutgoing else Bubble.onIncoming
    var coordinates by remember { mutableStateOf<LayoutCoordinates?>(null) }
    val haptics = LocalHapticFeedback.current
    val openMenu = {
        coordinates?.takeIf { it.isAttached }?.let {
            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
            onMenu(it.boundsInRoot())
        } ?: Unit
    }

    // Swipe right to reply, like WhatsApp.
    val scope = rememberCoroutineScope()
    val swipe = remember { Animatable(0f) }
    val threshold = with(LocalDensity.current) { 64.dp.toPx() }
    val swipeModifier = Modifier.pointerInput(m.id) {
        var armed = false
        detectHorizontalDragGestures(
            onDragStart = { armed = false },
            onDragEnd = {
                if (swipe.value >= threshold) onReply()
                scope.launch { swipe.animateTo(0f) }
            },
            onDragCancel = { scope.launch { swipe.animateTo(0f) } },
            onHorizontalDrag = { change, delta ->
                val next = (swipe.value + delta * 0.6f).coerceIn(0f, threshold * 1.3f)
                if (!armed && next >= threshold) {
                    armed = true
                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                }
                change.consume()
                scope.launch { swipe.snapTo(next) }
            },
        )
    }

    Box(modifier.fillMaxWidth().then(swipeModifier)) {
        Icon(
            Icons.AutoMirrored.Rounded.Reply,
            contentDescription = null,
            tint = colors.primary,
            modifier = Modifier
                .align(Alignment.CenterStart)
                .padding(start = 16.dp)
                .graphicsLayer {
                    val p = (swipe.value / threshold).coerceIn(0f, 1f)
                    alpha = p
                    scaleX = 0.6f + 0.4f * p
                    scaleY = 0.6f + 0.4f * p
                },
        )
        Row(
            Modifier
                .fillMaxWidth()
                .offset { IntOffset(swipe.value.roundToInt(), 0) }
                .padding(start = 12.dp, end = 12.dp, top = if (item.joinsOlder) 1.dp else 6.dp, bottom = 1.dp),
            horizontalArrangement = if (m.outgoing) Arrangement.End else Arrangement.Start,
            verticalAlignment = Alignment.Bottom,
        ) {
            if (m.outgoing) {
                TimeLabel(m, Modifier.padding(bottom = if (m.reactions.isNotEmpty()) 22.dp else 0.dp))
                Spacer(Modifier.width(6.dp))
            }
            Column(horizontalAlignment = if (m.outgoing) Alignment.End else Alignment.Start, modifier = Modifier.weight(1f, fill = false)) {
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
                    when {
                        jumbo -> Text(m.body, fontSize = 44.sp, lineHeight = 52.sp, modifier = Modifier.padding(horizontal = 2.dp))
                        attachment != null && attachment.isImage -> Column(Modifier.width(IntrinsicSize.Min)) {
                            // Photo fills the bubble (inset 4dp so the bubble colour frames it); caption below.
                            m.replyPreview?.let { Box(Modifier.padding(start = 10.dp, end = 10.dp, top = 8.dp)) { ReplyQuote(it, content) { m.replyTo?.let(onOpenReply) } } }
                            Box(Modifier.padding(4.dp)) {
                                AttachmentImage(messenger, m, shape = RoundedCornerShape(18.dp), onOpen = onOpenImage, onLongClick = openMenu)
                            }
                            if (m.body.isNotBlank()) {
                                BodyText(m.body, query, Modifier.padding(start = 12.dp, end = 12.dp, bottom = 8.dp))
                            }
                        }
                        else -> Column(Modifier.padding(horizontal = 14.dp, vertical = 9.dp)) {
                            m.replyPreview?.let { ReplyQuote(it, content) { m.replyTo?.let(onOpenReply) } }
                            when {
                                attachment?.isVoice == true -> VoiceNote(messenger, m, player, content, onLongClick = openMenu)
                                attachment != null -> AttachmentFile(messenger, m, content, onLongClick = openMenu)
                            }
                            if (m.body.isNotBlank()) BodyText(m.body, query)
                        }
                    }
                }
                if (m.reactions.isNotEmpty()) {
                    ReactionPill(m, Modifier.offset(y = (-6).dp).padding(horizontal = 10.dp))
                }
            }
            if (!m.outgoing) {
                Spacer(Modifier.width(6.dp))
                TimeLabel(m, Modifier.padding(bottom = if (m.reactions.isNotEmpty()) 22.dp else 0.dp))
            }
        }
    }
}

@Composable
private fun BodyText(text: String, query: String?, modifier: Modifier = Modifier) {
    val colors = MaterialTheme.colorScheme
    val annotated = remember(text, query, colors.primary) { messageText(text, query, colors.primary, colors.tertiaryContainer) }
    Text(annotated, style = MaterialTheme.typography.bodyLarge, modifier = modifier)
}

/** The reactions on a message, in a small pill under the bubble. */
@Composable
private fun ReactionPill(m: Message, modifier: Modifier = Modifier) {
    val colors = MaterialTheme.colorScheme
    val emojis = m.reactions.map { it.emoji }.distinct()
    Surface(
        shape = CircleShape,
        color = colors.surfaceContainerHighest,
        border = androidx.compose.foundation.BorderStroke(2.dp, colors.background),
        modifier = modifier,
    ) {
        Row(Modifier.padding(horizontal = 7.dp, vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
            emojis.forEach { Text(it, fontSize = 15.sp) }
            if (m.reactions.size > 1) {
                Spacer(Modifier.width(3.dp))
                Text("${m.reactions.size}", style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant)
            }
        }
    }
}

@Composable
private fun TimeLabel(m: Message, modifier: Modifier = Modifier) {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = modifier.padding(bottom = 2.dp)) {
        Text(formatTime(m.sentAt), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (m.outgoing) {
            Spacer(Modifier.width(3.dp))
            StatusIcon(m.status, Modifier.size(15.dp))
        }
    }
}

/** The quoted message in a reply; tapping it jumps to the original. */
@Composable
private fun ReplyQuote(preview: String, content: Color, onClick: () -> Unit) {
    Row(
        Modifier
            .padding(bottom = 6.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(content.copy(alpha = 0.07f))
            .clickable(onClick = onClick)
            .height(IntrinsicSize.Min),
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
fun DayChip(label: String) {
    Box(Modifier.fillMaxWidth().padding(vertical = 10.dp), contentAlignment = Alignment.Center) {
        Surface(shape = CircleShape, color = MaterialTheme.colorScheme.surfaceContainerHighest) {
            Text(label, style = MaterialTheme.typography.labelMedium, modifier = Modifier.padding(horizontal = 14.dp, vertical = 5.dp),
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
fun SystemNotice(text: String) {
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
