package app.kuantum.ui.chat

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.rounded.Reply
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.rounded.AddCircleOutline
import androidx.compose.material.icons.rounded.AttachFile
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Image
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialShapes
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.graphics.shapes.Morph
import app.kuantum.core.Message
import app.kuantum.core.preview
import app.kuantum.ui.components.MorphShape
import kotlinx.coroutines.delay

/**
 * The message composer. With text it sends; when empty the button is a microphone:
 * hold to record a voice message, release to send, slide left to cancel.
 */
@Composable
fun Composer(
    text: String,
    onTextChange: (String) -> Unit,
    replyTo: Message?,
    replyName: String,
    onCancelReply: () -> Unit,
    onSend: () -> Unit,
    onPickPhoto: () -> Unit,
    onPickFile: () -> Unit,
    onVoice: (Recording) -> Unit,
    onHint: (String) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val context = LocalContext.current
    val haptics = LocalHapticFeedback.current
    val recorder = remember { VoiceRecorder(context) }
    var recording by remember { mutableStateOf(false) }
    var elapsed by remember { mutableLongStateOf(0L) }
    var level by remember { mutableFloatStateOf(0f) }
    var slide by remember { mutableFloatStateOf(0f) }
    var attachMenu by remember { mutableStateOf(false) }
    val askMic = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) onHint("Hold the microphone to record") else onHint("Voice messages need microphone access")
    }
    DisposableEffect(Unit) { onDispose { recorder.cancel() } }
    LaunchedEffect(recording) {
        while (recording) {
            level = recorder.sample()
            elapsed = recorder.elapsedMs
            delay(80)
        }
    }
    val cancelDistance = with(LocalDensity.current) { 120.dp.toPx() }

    Surface(color = colors.background) {
        Column(Modifier.navigationBarsPadding()) {
            AnimatedVisibility(replyTo != null && !recording, enter = expandVertically() + fadeIn(), exit = shrinkVertically() + fadeOut()) {
                Row(
                    Modifier.fillMaxWidth().padding(start = 20.dp, end = 8.dp, top = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(Icons.AutoMirrored.Rounded.Reply, contentDescription = null, tint = colors.primary)
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text(
                            if (replyTo?.outgoing == true) "Replying to yourself" else "Replying to $replyName",
                            style = MaterialTheme.typography.labelMedium,
                            color = colors.primary,
                        )
                        Text(replyTo?.preview.orEmpty(), maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium,
                            color = colors.onSurfaceVariant)
                    }
                    IconButton(onClick = onCancelReply) { Icon(Icons.Rounded.Close, contentDescription = "Cancel reply") }
                }
            }
            Row(Modifier.padding(horizontal = 10.dp, vertical = 8.dp), verticalAlignment = Alignment.Bottom) {
                AnimatedContent(recording, transitionSpec = { fadeIn() togetherWith fadeOut() }, modifier = Modifier.weight(1f), label = "composer") { isRecording ->
                    if (isRecording) {
                        RecordingBar(elapsed, level, slide, cancelDistance)
                    } else {
                        Row(verticalAlignment = Alignment.Bottom) {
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
                        }
                    }
                }
                Spacer(Modifier.width(8.dp))
                val sendMode = text.isNotBlank()
                ActionButton(
                    sendMode = sendMode,
                    recording = recording,
                    level = level,
                    modifier = if (sendMode) Modifier else Modifier.pointerInput(Unit) {
                        awaitEachGesture {
                            val down = awaitFirstDown()
                            if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                                askMic.launch(Manifest.permission.RECORD_AUDIO)
                                return@awaitEachGesture
                            }
                            if (!recorder.start()) {
                                onHint("Couldn't start recording")
                                return@awaitEachGesture
                            }
                            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                            recording = true
                            slide = 0f
                            var cancelled = false
                            while (true) {
                                val event = awaitPointerEvent()
                                val change = event.changes.firstOrNull { it.id == down.id } ?: break
                                change.consume()
                                if (!cancelled) {
                                    slide = (change.position.x - down.position.x).coerceAtMost(0f)
                                    if (-slide > cancelDistance) {
                                        cancelled = true
                                        recorder.cancel()
                                        recording = false
                                        haptics.performHapticFeedback(HapticFeedbackType.Reject)
                                    }
                                }
                                if (!change.pressed) break
                            }
                            if (!cancelled) {
                                recording = false
                                val result = recorder.stop()
                                if (result != null) {
                                    haptics.performHapticFeedback(HapticFeedbackType.Confirm)
                                    onVoice(result)
                                } else {
                                    onHint("Hold to record, release to send")
                                }
                            }
                            slide = 0f
                        }
                    },
                    onSend = onSend,
                )
            }
        }
    }
}

/** Shown instead of the text field while recording: a pulsing dot, the timer and "slide to cancel". */
@Composable
private fun RecordingBar(elapsedMs: Long, level: Float, slide: Float, cancelDistance: Float) {
    val colors = MaterialTheme.colorScheme
    val pulse by rememberInfiniteTransition(label = "rec").animateFloat(
        initialValue = 0.4f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(600), RepeatMode.Reverse),
        label = "pulse",
    )
    Surface(Modifier.fillMaxWidth().heightIn(min = 52.dp), shape = RoundedCornerShape(26.dp), color = colors.surfaceContainerHigh) {
        Row(Modifier.padding(horizontal = 18.dp, vertical = 14.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(12.dp).scale(0.8f + 0.4f * level).graphicsLayer { alpha = pulse }.clip(CircleShape).background(colors.error))
            Spacer(Modifier.width(10.dp))
            Text(formatDuration(elapsedMs), style = MaterialTheme.typography.bodyLarge, color = colors.onSurface)
            Spacer(Modifier.weight(1f))
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.graphicsLayer {
                    translationX = slide * 0.5f
                    alpha = (1f + slide / cancelDistance).coerceIn(0.2f, 1f)
                },
            ) {
                Icon(Icons.AutoMirrored.Rounded.KeyboardArrowLeft, contentDescription = null, tint = colors.onSurfaceVariant)
                Text("Slide to cancel", style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
            }
        }
    }
}

/** Send or microphone: a circle that morphs into a 9-sided cookie when there's something to send. */
@Composable
private fun ActionButton(sendMode: Boolean, recording: Boolean, level: Float, modifier: Modifier, onSend: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val morph = remember { Morph(MaterialShapes.Circle, MaterialShapes.Cookie9Sided) }
    val progress by animateFloatAsState(if (sendMode || recording) 1f else 0f, MaterialTheme.motionScheme.defaultSpatialSpec(), label = "morph")
    val grow by animateFloatAsState(if (recording) 1.35f + 0.15f * level else 1f, MaterialTheme.motionScheme.fastSpatialSpec(), label = "grow")
    Box(
        modifier
            .size(52.dp)
            .scale(grow)
            .clip(MorphShape(morph, progress, rotation = progress * 40f))
            .background(colors.primary)
            .then(if (sendMode) Modifier.clickable(onClick = onSend) else Modifier),
        contentAlignment = Alignment.Center,
    ) {
        AnimatedContent(sendMode, transitionSpec = { scaleIn() + fadeIn() togetherWith scaleOut() + fadeOut() }, label = "icon") { send ->
            Icon(
                if (send) Icons.AutoMirrored.Rounded.Send else Icons.Rounded.Mic,
                contentDescription = if (send) "Send" else "Hold to record a voice message",
                tint = colors.onPrimary,
                modifier = Modifier.size(24.dp),
            )
        }
    }
}
