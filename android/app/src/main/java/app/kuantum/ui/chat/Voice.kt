package app.kuantum.ui.chat

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaDataSource
import android.media.MediaPlayer
import android.media.MediaRecorder
import android.os.Build
import android.util.Log
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.Icon
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialShapes
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.toShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.kuantum.core.AttachmentState
import app.kuantum.core.Message
import app.kuantum.core.Messenger
import java.io.File
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sqrt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** Bars drawn for a voice message (and loudness samples sent with it). */
const val WAVEFORM_BARS = 48

/** A finished recording. */
class Recording(val file: File, val durationMs: Long, val waveform: ByteArray)

/** Records AAC voice messages and samples their loudness for the waveform. */
class VoiceRecorder(private val context: Context) {
    private var recorder: MediaRecorder? = null
    private var file: File? = null
    private var startedAt = 0L
    private val samples = ArrayList<Int>()

    val isRecording: Boolean get() = recorder != null
    val elapsedMs: Long get() = if (recorder != null) System.currentTimeMillis() - startedAt else 0L

    fun start(): Boolean {
        cancel()
        val target = File(context.cacheDir, "voice").apply { mkdirs() }.resolve("rec-${System.currentTimeMillis()}.m4a")
        @Suppress("DEPRECATION")
        val r = if (Build.VERSION.SDK_INT >= 31) MediaRecorder(context) else MediaRecorder()
        return try {
            r.setAudioSource(MediaRecorder.AudioSource.MIC)
            r.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            r.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            r.setAudioChannels(1)
            r.setAudioSamplingRate(44_100)
            r.setAudioEncodingBitRate(64_000)
            r.setOutputFile(target.path)
            r.prepare()
            r.start()
            recorder = r
            file = target
            startedAt = System.currentTimeMillis()
            samples.clear()
            true
        } catch (e: Exception) {
            Log.w("VoiceRecorder", "can't record", e)
            r.release()
            target.delete()
            false
        }
    }

    /** Called about every 80 ms while recording; returns the current loudness (0..1). */
    fun sample(): Float {
        val amplitude = runCatching { recorder?.maxAmplitude ?: 0 }.getOrDefault(0)
        samples += amplitude
        return (amplitude / 32767f).coerceIn(0f, 1f)
    }

    fun stop(): Recording? {
        val r = recorder ?: return null
        val f = file ?: return null
        val duration = System.currentTimeMillis() - startedAt
        recorder = null
        val ok = runCatching { r.stop() }.isSuccess // fails if nothing was recorded
        r.release()
        if (!ok || duration < MIN_DURATION_MS) {
            f.delete()
            return null
        }
        return Recording(f, duration, waveform(samples))
    }

    fun cancel() {
        recorder?.let { r ->
            runCatching { r.stop() }
            r.release()
        }
        recorder = null
        file?.delete()
        file = null
    }

    companion object {
        const val MIN_DURATION_MS = 700L
        private const val QUIET_PEAK = 60f // sqrt of a quiet amplitude (~3600 of 32767)

        /** Squeezes loudness samples into [WAVEFORM_BARS] bytes, scaled so the loudest bar is 255. */
        fun waveform(raw: List<Int>): ByteArray {
            if (raw.isEmpty()) return ByteArray(WAVEFORM_BARS)
            val bars = FloatArray(WAVEFORM_BARS) { i ->
                val from = i * raw.size / WAVEFORM_BARS
                val to = max(from + 1, (i + 1) * raw.size / WAVEFORM_BARS)
                (from until to.coerceAtMost(raw.size)).maxOfOrNull { sqrt(raw[it].toFloat()) } ?: 0f
            }
            // A floor so near-silence stays flat instead of being stretched to full height.
            val peak = maxOf(bars.max(), QUIET_PEAK)
            return ByteArray(WAVEFORM_BARS) { ((bars[it] / peak) * 255).roundToInt().toByte() }
        }
    }
}

/**
 * Plays one voice message at a time, straight from decrypted memory (nothing decrypted is
 * written to disk).
 */
class VoicePlayer(private val messenger: Messenger, private val scope: CoroutineScope) {
    var playingId by mutableStateOf<String?>(null)
        private set
    var playing by mutableStateOf(false)
        private set
    var progress by mutableFloatStateOf(0f)
        private set

    private var player: MediaPlayer? = null
    private var ticker: Job? = null

    fun toggle(message: Message) {
        val current = player
        if (playingId == message.id && current != null) {
            if (current.isPlaying) current.pause() else current.start()
            playing = current.isPlaying
            return
        }
        release()
        playingId = message.id
        scope.launch {
            val bytes = messenger.readAttachment(message) ?: run {
                playingId = null
                return@launch
            }
            val p = MediaPlayer()
            try {
                p.setAudioAttributes(
                    AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build(),
                )
                p.setDataSource(BytesDataSource(bytes))
                p.setOnCompletionListener {
                    progress = 1f
                    release()
                }
                p.prepare()
                p.start()
            } catch (e: Exception) {
                Log.w("VoicePlayer", "can't play", e)
                p.release()
                playingId = null
                return@launch
            }
            if (playingId != message.id) {
                p.release() // another message was chosen while this one was decrypting
                return@launch
            }
            player = p
            playing = true
            ticker = scope.launch {
                while (isActive) {
                    val duration = p.duration.takeIf { it > 0 } ?: break
                    progress = p.currentPosition.toFloat() / duration
                    delay(50)
                }
            }
        }
    }

    fun seek(message: Message, fraction: Float) {
        val p = player
        if (playingId != message.id || p == null) return
        p.seekTo((p.duration * fraction.coerceIn(0f, 1f)).toInt())
        progress = fraction
    }

    fun release() {
        ticker?.cancel()
        ticker = null
        player?.release()
        player = null
        playing = false
        playingId = null
        progress = 0f
    }
}

private class BytesDataSource(private val bytes: ByteArray) : MediaDataSource() {
    override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
        if (position >= bytes.size) return -1
        val n = minOf(size, bytes.size - position.toInt())
        System.arraycopy(bytes, position.toInt(), buffer, offset, n)
        return n
    }

    override fun getSize(): Long = bytes.size.toLong()
    override fun close() = Unit
}

fun formatDuration(ms: Long): String {
    val seconds = (ms / 1000).coerceAtLeast(0)
    return "%d:%02d".format(seconds / 60, seconds % 60)
}

/** Voice message bubble content: a play button in an expressive shape, the waveform and the time. */
@Composable
fun VoiceNote(messenger: Messenger, message: Message, player: VoicePlayer, content: Color, onLongClick: () -> Unit) {
    val attachment = message.attachment ?: return
    val colors = MaterialTheme.colorScheme
    val transfers by messenger.transfers.collectAsStateWithLifecycle()
    val transfer = transfers[message.id]
    val isCurrent = player.playingId == message.id
    val progress = if (isCurrent) player.progress else 0f
    val duration = attachment.durationMs ?: 0L

    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.width(236.dp)) {
        Box(
            Modifier
                .size(44.dp)
                .clip(MaterialShapes.Cookie9Sided.toShape())
                .background(if (message.outgoing) colors.primary else colors.secondary)
                .combinedClickable(onLongClick = onLongClick) {
                    when (attachment.state) {
                        AttachmentState.READY -> player.toggle(message)
                        AttachmentState.REMOTE, AttachmentState.FAILED -> if (!message.outgoing) messenger.download(message)
                    }
                },
            contentAlignment = Alignment.Center,
        ) {
            val tint = if (message.outgoing) colors.onPrimary else colors.onSecondary
            when {
                transfer != null -> LoadingIndicator(progress = { transfer }, Modifier.size(36.dp), color = tint)
                attachment.state == AttachmentState.UPLOADING || attachment.state == AttachmentState.DOWNLOADING ->
                    LoadingIndicator(Modifier.size(36.dp), color = tint)
                attachment.state == AttachmentState.FAILED -> Icon(Icons.Rounded.Refresh, contentDescription = "Retry", tint = tint)
                attachment.state == AttachmentState.REMOTE && !message.outgoing -> Icon(Icons.Rounded.Download, contentDescription = "Download", tint = tint)
                isCurrent && player.playing -> Icon(Icons.Rounded.Pause, contentDescription = "Pause", tint = tint)
                else -> Icon(Icons.Rounded.PlayArrow, contentDescription = "Play", tint = tint)
            }
        }
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Waveform(
                samples = attachment.waveform,
                progress = progress,
                played = content,
                unplayed = content.copy(alpha = 0.3f),
                modifier = Modifier
                    .height(30.dp)
                    .pointerInput(message.id, isCurrent) {
                        detectTapGestures(
                            onTap = { if (isCurrent) player.seek(message, it.x / size.width) else if (attachment.state == AttachmentState.READY) player.toggle(message) },
                            onLongPress = { onLongClick() },
                        )
                    },
            )
            Text(
                formatDuration(if (isCurrent && progress > 0f) (duration * progress).toLong() else duration),
                style = MaterialTheme.typography.labelSmall,
                color = content.copy(alpha = 0.7f),
            )
        }
    }
}

@Composable
private fun Waveform(samples: ByteArray?, progress: Float, played: Color, unplayed: Color, modifier: Modifier = Modifier) {
    Canvas(modifier.then(Modifier.width(180.dp))) {
        val bars = samples?.takeIf { it.isNotEmpty() } ?: ByteArray(WAVEFORM_BARS) { 40 }
        val gap = 2.dp.toPx()
        val barWidth = ((size.width - gap * (bars.size - 1)) / bars.size).coerceAtLeast(1f)
        bars.forEachIndexed { i, b ->
            val level = (b.toInt() and 0xFF) / 255f
            val h = (size.height * (0.12f + 0.88f * level)).coerceAtLeast(barWidth)
            val x = i * (barWidth + gap)
            drawRoundRect(
                color = if ((i + 0.5f) / bars.size <= progress) played else unplayed,
                topLeft = Offset(x, (size.height - h) / 2),
                size = Size(barWidth, h),
                cornerRadius = CornerRadius(barWidth / 2),
            )
        }
    }
}
