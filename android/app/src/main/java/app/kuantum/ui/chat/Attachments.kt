package app.kuantum.ui.chat

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.util.LruCache
import android.widget.Toast
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.rememberTransformableState
import androidx.compose.foundation.gestures.transformable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.InsertDriveFile
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialShapes
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.toShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.FileProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.kuantum.core.AttachmentState
import app.kuantum.core.Media
import app.kuantum.core.Message
import app.kuantum.core.Messenger
import app.kuantum.core.formatSize
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Decoded (decrypted) images, keyed by message id and size. Only lives in memory. */
private object ImageCache {
    private val cache = object : LruCache<String, ImageBitmap>((Runtime.getRuntime().maxMemory() / 8).toInt()) {
        override fun sizeOf(key: String, value: ImageBitmap) = value.width * value.height * 4
    }

    fun get(key: String): ImageBitmap? = cache.get(key)
    fun put(key: String, value: ImageBitmap) {
        cache.put(key, value)
    }
}

@Composable
private fun rememberDecryptedImage(messenger: Messenger, message: Message, maxSide: Int): ImageBitmap? {
    val ready = message.attachment?.state == AttachmentState.READY
    val key = "${message.id}@$maxSide"
    return produceState(ImageCache.get(key), key, ready) {
        if (value != null || !ready) return@produceState
        value = withContext(Dispatchers.IO) {
            messenger.readAttachment(message)?.let { Media.decodeBytes(it, maxSide)?.asImageBitmap() }
        }?.also { ImageCache.put(key, it) }
    }.value
}

@Composable
private fun rememberThumbnail(message: Message): ImageBitmap? = remember(message.id) {
    message.attachment?.thumbnail?.let { BitmapFactory.decodeByteArray(it, 0, it.size)?.asImageBitmap() }
}

/** Photo inside a bubble: blurred preview → progress → the decrypted image. */
@Composable
fun AttachmentImage(messenger: Messenger, message: Message, shape: Shape, onOpen: () -> Unit, onLongClick: () -> Unit) {
    val attachment = message.attachment ?: return
    val image = rememberDecryptedImage(messenger, message, maxSide = 900)
    val thumbnail = rememberThumbnail(message)
    val transfers by messenger.transfers.collectAsStateWithLifecycle()
    val progress = transfers[message.id]
    val ratio = if ((attachment.width ?: 0) > 0 && (attachment.height ?: 0) > 0) {
        // Very tall or wide photos are cropped in the bubble (like WhatsApp); the viewer shows all of it.
        (attachment.width!!.toFloat() / attachment.height!!).coerceIn(0.75f, 1.8f)
    } else 1f

    Box(
        Modifier
            .widthIn(max = 260.dp)
            .aspectRatio(ratio)
            .clip(shape)
            .background(MaterialTheme.colorScheme.surfaceContainerHighest)
            // Tap opens (or downloads); a long press goes to the message menu like the rest of the bubble.
            .combinedClickable(onLongClick = onLongClick) {
                when (attachment.state) {
                    AttachmentState.READY -> onOpen()
                    AttachmentState.REMOTE, AttachmentState.FAILED -> if (!message.outgoing) messenger.download(message)
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        when {
            image != null -> Image(image, contentDescription = "Photo", contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
            thumbnail != null -> Image(
                thumbnail,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize().blur(16.dp),
            )
        }
        TransferBadge(message, progress)
    }
}

/** File card inside a bubble. */
@Composable
fun AttachmentFile(messenger: Messenger, message: Message, contentColor: Color, onLongClick: () -> Unit) {
    val attachment = message.attachment ?: return
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val transfers by messenger.transfers.collectAsStateWithLifecycle()
    val progress = transfers[message.id]
    val colors = MaterialTheme.colorScheme

    Row(
        Modifier
            .widthIn(min = 200.dp, max = 260.dp)
            .clip(MaterialTheme.shapes.medium)
            .combinedClickable(onLongClick = onLongClick) {
                when (attachment.state) {
                    AttachmentState.READY -> scope.launch { openExternally(context, messenger, message) }
                    AttachmentState.REMOTE, AttachmentState.FAILED -> if (!message.outgoing) messenger.download(message)
                }
            }
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(48.dp).clip(MaterialShapes.Cookie4Sided.toShape()).background(colors.primary), contentAlignment = Alignment.Center) {
            when {
                progress != null || attachment.state == AttachmentState.UPLOADING || attachment.state == AttachmentState.DOWNLOADING ->
                    if (progress != null) LoadingIndicator(progress = { progress }, Modifier.size(36.dp), color = colors.onPrimary)
                    else LoadingIndicator(Modifier.size(36.dp), color = colors.onPrimary)
                attachment.state == AttachmentState.REMOTE && !message.outgoing ->
                    Icon(Icons.Rounded.Download, contentDescription = "Download", tint = colors.onPrimary)
                attachment.state == AttachmentState.FAILED ->
                    Icon(Icons.Rounded.Refresh, contentDescription = "Retry", tint = colors.onPrimary)
                else -> Icon(Icons.AutoMirrored.Rounded.InsertDriveFile, contentDescription = null, tint = colors.onPrimary)
            }
        }
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f, fill = false)) {
            Text(attachment.name ?: "File", style = MaterialTheme.typography.titleSmall, color = contentColor, maxLines = 2, overflow = TextOverflow.Ellipsis)
            val type = attachment.name?.substringAfterLast('.', "")?.uppercase()?.takeIf { it.isNotEmpty() && it.length <= 5 }
            Text(
                listOfNotNull(formatSize(attachment.size), type).joinToString(" · "),
                style = MaterialTheme.typography.bodySmall,
                color = contentColor.copy(alpha = 0.7f),
            )
        }
    }
}

/** Progress / download / retry indicator over a photo. */
@Composable
private fun TransferBadge(message: Message, progress: Float?) {
    val state = message.attachment?.state ?: return
    if (state == AttachmentState.READY) return
    Surface(shape = CircleShape, color = Color.Black.copy(alpha = 0.45f), contentColor = Color.White) {
        Box(Modifier.size(56.dp), contentAlignment = Alignment.Center) {
            when {
                progress != null -> LoadingIndicator(progress = { progress }, Modifier.size(44.dp), color = Color.White)
                state == AttachmentState.UPLOADING || state == AttachmentState.DOWNLOADING -> LoadingIndicator(Modifier.size(44.dp), color = Color.White)
                state == AttachmentState.FAILED -> Icon(Icons.Rounded.Refresh, contentDescription = "Retry")
                !message.outgoing -> Icon(Icons.Rounded.Download, contentDescription = "Download")
            }
        }
    }
}

/** Full-screen photo with pinch-to-zoom. */
@Composable
fun ImageViewer(messenger: Messenger, message: Message, onDismiss: () -> Unit) {
    val image = rememberDecryptedImage(messenger, message, maxSide = 2400)
    var scale by remember { mutableFloatStateOf(1f) }
    var offset by remember { mutableStateOf(Offset.Zero) }
    // Zoom around the pinch centre (transform origin is the top-left corner).
    val transform = rememberTransformableState { centroid, zoom, pan, _ ->
        val newScale = (scale * zoom).coerceIn(1f, 6f)
        offset = if (newScale == 1f) Offset.Zero else (offset - centroid) * (newScale / scale) + centroid + pan
        scale = newScale
    }
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        Box(Modifier.fillMaxSize().background(Color.Black)) {
            if (image != null) {
                Image(
                    image,
                    contentDescription = "Photo",
                    contentScale = ContentScale.Fit,
                    modifier = Modifier
                        .fillMaxSize()
                        .transformable(transform)
                        .graphicsLayer {
                            transformOrigin = TransformOrigin(0f, 0f)
                            scaleX = scale
                            scaleY = scale
                            translationX = offset.x
                            translationY = offset.y
                        },
                )
            } else {
                LoadingIndicator(Modifier.align(Alignment.Center), color = Color.White)
            }
            Row(Modifier.statusBarsPadding().padding(8.dp), horizontalArrangement = Arrangement.Start) {
                // Dark scrim behind the icon keeps it visible on light photos.
                IconButton(onClick = onDismiss, modifier = Modifier.background(Color.Black.copy(alpha = 0.5f), CircleShape)) {
                    Icon(Icons.Rounded.Close, contentDescription = "Close", tint = Color.White)
                }
            }
            if (message.body.isNotBlank()) {
                Text(
                    message.body,
                    color = Color.White,
                    style = MaterialTheme.typography.bodyLarge,
                    modifier = Modifier.align(Alignment.BottomCenter).background(Color.Black.copy(alpha = 0.5f)).padding(24.dp),
                )
            }
        }
    }
}

/** Hands a decrypted copy of a file to another app (e.g. a PDF viewer). */
private suspend fun openExternally(context: Context, messenger: Messenger, message: Message) {
    val file = messenger.exportForViewing(message) ?: run {
        Toast.makeText(context, "This file couldn't be decrypted", Toast.LENGTH_SHORT).show()
        return
    }
    val uri = FileProvider.getUriForFile(context, "${context.packageName}.files", file)
    val intent = Intent(Intent.ACTION_VIEW)
        .setDataAndType(uri, message.attachment?.mime ?: "application/octet-stream")
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    try {
        context.startActivity(Intent.createChooser(intent, "Open with").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
    } catch (_: ActivityNotFoundException) {
        Toast.makeText(context, "No app can open this file", Toast.LENGTH_SHORT).show()
    }
}
