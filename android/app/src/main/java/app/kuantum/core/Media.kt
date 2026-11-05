package app.kuantum.core

import android.content.ContentResolver
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.Build
import android.provider.OpenableColumns
import java.io.ByteArrayOutputStream
import kotlin.math.max
import kotlin.math.roundToInt

class TooLargeException : Exception("Files up to 25 MB can be sent")

/** A picked photo or file, ready to encrypt. */
class PreparedMedia(
    val bytes: ByteArray,
    val mime: String,
    val name: String?,
    val width: Int?,
    val height: Int?,
    val thumbnail: ByteArray?,
)

/** Reads picked content, compresses photos like WhatsApp does, and makes a tiny preview. */
object Media {
    const val MAX_BYTES = 25L * 1024 * 1024
    private const val PHOTO_MAX_SIDE = 1600
    private const val PHOTO_QUALITY = 82
    private const val THUMB_SIDE = 48

    fun prepare(resolver: ContentResolver, uri: Uri): PreparedMedia {
        val mime = resolver.getType(uri) ?: "application/octet-stream"
        val (name, size) = resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)
            ?.use { c -> if (c.moveToFirst()) c.getString(0) to (if (c.isNull(1)) -1L else c.getLong(1)) else null }
            ?: (null to -1L)

        // Still images are re-encoded (≤1600 px JPEG); GIFs and other files are sent as they are.
        if (mime.startsWith("image/") && mime != "image/gif") {
            decode(resolver, uri, PHOTO_MAX_SIDE)?.let { bitmap ->
                val jpeg = bitmap.jpeg(PHOTO_QUALITY)
                val thumb = thumbnail(bitmap)
                return PreparedMedia(jpeg, "image/jpeg", photoName(), bitmap.width, bitmap.height, thumb)
                    .also { bitmap.recycle() }
            }
        }

        if (size > MAX_BYTES) throw TooLargeException()
        val bytes = resolver.openInputStream(uri)?.use { input ->
            val out = ByteArrayOutputStream()
            val buffer = ByteArray(64 * 1024)
            var total = 0L
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                total += n
                if (total > MAX_BYTES) throw TooLargeException()
                out.write(buffer, 0, n)
            }
            out.toByteArray()
        } ?: error("can't read $uri")

        val preview = if (mime.startsWith("image/")) BitmapFactory.decodeByteArray(bytes, 0, bytes.size) else null
        return PreparedMedia(bytes, mime, name, preview?.width, preview?.height, preview?.let(::thumbnail))
            .also { preview?.recycle() }
    }

    /** Decodes with EXIF rotation applied (API 28+), scaled so the longest side is ≤ [maxSide]. */
    fun decode(resolver: ContentResolver, uri: Uri, maxSide: Int): Bitmap? = runCatching {
        if (Build.VERSION.SDK_INT >= 28) {
            ImageDecoder.decodeBitmap(ImageDecoder.createSource(resolver, uri)) { decoder, info, _ ->
                val (w, h) = info.size.width to info.size.height
                val scale = maxSide.toFloat() / max(w, h)
                if (scale < 1f) decoder.setTargetSize((w * scale).roundToInt(), (h * scale).roundToInt())
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            }
        } else {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
            val options = BitmapFactory.Options().apply { inSampleSize = sampleSize(bounds.outWidth, bounds.outHeight, maxSide) }
            resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, options) }
        }
    }.getOrNull()

    /** Decodes image bytes for display, downsampled so the longest side is about [maxSide]. */
    fun decodeBytes(bytes: ByteArray, maxSide: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        val options = BitmapFactory.Options().apply { inSampleSize = sampleSize(bounds.outWidth, bounds.outHeight, maxSide) }
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
    }

    /** Centre-cropped square JPEG for a profile photo, small enough to travel inside a message. */
    fun profilePhoto(resolver: ContentResolver, uri: Uri): ByteArray? {
        val bitmap = decode(resolver, uri, 1024) ?: return null
        val side = minOf(bitmap.width, bitmap.height)
        val square = Bitmap.createBitmap(bitmap, (bitmap.width - side) / 2, (bitmap.height - side) / 2, side, side)
        var out: ByteArray? = null
        for ((size, quality) in listOf(384 to 82, 320 to 75, 256 to 70, 192 to 65)) {
            val scaled = Bitmap.createScaledBitmap(square, minOf(size, side), minOf(size, side), true)
            out = scaled.jpeg(quality).also { if (scaled !== square) scaled.recycle() }
            if (out.size <= Profile.MAX_PHOTO_BYTES) break
        }
        if (square !== bitmap) square.recycle()
        bitmap.recycle()
        return out?.takeIf { it.size <= Profile.MAX_PHOTO_BYTES }
    }

    private fun sampleSize(w: Int, h: Int, maxSide: Int): Int {
        var sample = 1
        while (max(w, h) / (sample * 2) >= maxSide) sample *= 2
        return sample
    }

    private fun thumbnail(bitmap: Bitmap): ByteArray {
        val scale = THUMB_SIDE.toFloat() / max(bitmap.width, bitmap.height)
        val small = Bitmap.createScaledBitmap(bitmap, max(1, (bitmap.width * scale).roundToInt()), max(1, (bitmap.height * scale).roundToInt()), true)
        return small.jpeg(40).also { if (small !== bitmap) small.recycle() }
    }

    private fun Bitmap.jpeg(quality: Int): ByteArray =
        ByteArrayOutputStream().also { compress(Bitmap.CompressFormat.JPEG, quality, it) }.toByteArray()
}

/** Camera-style name for re-encoded photos (the picker's own names are often just ids). */
private fun photoName(): String =
    "IMG_" + java.text.SimpleDateFormat("yyyyMMdd_HHmmss", java.util.Locale.US).format(java.util.Date()) + ".jpg"

fun formatSize(bytes: Long): String = when {
    bytes < 1024 -> "$bytes B"
    bytes < 1024 * 1024 -> "%.0f KB".format(bytes / 1024.0)
    else -> "%.1f MB".format(bytes / (1024.0 * 1024.0))
}
