package app.kuantum.ui.chat

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.scaleIn
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Reply
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.kuantum.core.Message
import app.kuantum.core.Status

/** Quick reactions offered on long press. */
val QuickReactions = listOf("👍", "❤️", "😂", "😮", "😢", "🙏")

/** Long-press menu over the blurred chat: a reaction bar above the actions (sample: message_menu). */
@Composable
fun MessageMenu(
    message: Message,
    anchor: Rect,
    onDismiss: () -> Unit,
    onReact: (String) -> Unit,
    onReply: () -> Unit,
    onCopy: () -> Unit,
    onRetry: () -> Unit,
    onDelete: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val visible = remember { MutableTransitionState(false).apply { targetState = true } }
    val mine = message.reactions.firstOrNull { it.mine }?.emoji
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
                Column(horizontalAlignment = if (message.outgoing) Alignment.End else Alignment.Start) {
                    Surface(shape = CircleShape, color = colors.surfaceContainerLowest, shadowElevation = 12.dp) {
                        Row(Modifier.padding(horizontal = 6.dp, vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                            QuickReactions.forEach { emoji ->
                                Box(
                                    Modifier
                                        .size(44.dp)
                                        .clip(CircleShape)
                                        .background(if (emoji == mine) colors.primaryContainer else colors.surfaceContainerLowest)
                                        .clickable {
                                            onReact(emoji)
                                            onDismiss()
                                        },
                                    contentAlignment = Alignment.Center,
                                ) { Text(emoji, fontSize = 24.sp) }
                            }
                        }
                    }
                    Spacer(Modifier.height(8.dp))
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
            }
        }) { measurables, constraints ->
            val card = measurables.first().measure(constraints.copy(minWidth = 0, minHeight = 0))
            layout(constraints.maxWidth, constraints.maxHeight) {
                val margin = 16.dp.roundToPx()
                val gap = 8.dp.roundToPx()
                var y = anchor.bottom.toInt() + gap
                if (y + card.height > constraints.maxHeight - margin * 3) y = anchor.top.toInt() - card.height - gap
                y = y.coerceIn(margin * 3, (constraints.maxHeight - card.height - margin).coerceAtLeast(margin * 3))
                val x = if (message.outgoing) (anchor.right.toInt() - card.width).coerceIn(margin, constraints.maxWidth - card.width - margin)
                else anchor.left.toInt().coerceIn(margin, (constraints.maxWidth - card.width - margin).coerceAtLeast(margin))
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
