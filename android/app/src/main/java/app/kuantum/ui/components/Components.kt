package app.kuantum.ui.components

import android.graphics.BitmapFactory
import android.util.LruCache
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Favorite
import androidx.compose.material.icons.rounded.Verified
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialShapes
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedListItem
import androidx.compose.material3.Text
import androidx.compose.material3.toPath
import androidx.compose.material3.toShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Matrix
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.colorResource
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.graphics.shapes.Morph
import androidx.graphics.shapes.RoundedPolygon
import app.kuantum.R
import app.kuantum.ui.theme.HeartRed
import app.kuantum.ui.theme.isDark

// ---------------------------------------------------------------------------------------------
// Avatars: the profile photo, or an initial, inside a Material 3 Expressive shape picked
// deterministically per user.

private val AvatarShapes: List<RoundedPolygon> = listOf(
    MaterialShapes.Cookie9Sided,
    MaterialShapes.Clover4Leaf,
    MaterialShapes.Sunny,
    MaterialShapes.Cookie6Sided,
    MaterialShapes.SoftBurst,
    MaterialShapes.Pentagon,
    MaterialShapes.Gem,
    MaterialShapes.Cookie4Sided,
    MaterialShapes.Puffy,
    MaterialShapes.Flower,
)

private val LightAvatarColors = listOf(
    Color(0xFFD6DDFA) to Color(0xFF2F47B8),
    Color(0xFFFFDDE5) to Color(0xFFB0244B),
    Color(0xFFD7F5E6) to Color(0xFF16774A),
    Color(0xFFFFE9C7) to Color(0xFF9A5B00),
    Color(0xFFE8DDFF) to Color(0xFF5B34C2),
    Color(0xFFCFF3F7) to Color(0xFF0B6D7A),
)

private val DarkAvatarColors = listOf(
    Color(0xFF34407A) to Color(0xFFDDE3FF),
    Color(0xFF6E2238) to Color(0xFFFFD9E1),
    Color(0xFF1B5A3D) to Color(0xFFCDF5E0),
    Color(0xFF6A4300) to Color(0xFFFFE3B8),
    Color(0xFF45307F) to Color(0xFFEADFFF),
    Color(0xFF0F515A) to Color(0xFFC8F1F6),
)

/** Decoded profile photos, keyed by content, so lists don't decode the same photo twice. */
private val PhotoCache = LruCache<Int, ImageBitmap>(64)

@Composable
fun rememberPhoto(bytes: ByteArray?): ImageBitmap? {
    val key = bytes?.contentHashCode()
    return remember(key) {
        if (bytes == null || key == null) return@remember null
        PhotoCache.get(key) ?: BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap()?.also { PhotoCache.put(key, it) }
    }
}

/**
 * Profile photos use a rounded square (the app icon's shape): the playful shapes below would cut
 * into faces, so they're kept for letter avatars only.
 */
val PhotoShape = RoundedCornerShape(percent = 30)

/** [username] picks the shape and colour, so they stay the same when the display name changes. */
@Composable
fun Avatar(
    username: String,
    size: Dp,
    modifier: Modifier = Modifier,
    name: String = username,
    photo: ByteArray? = null,
    polygon: RoundedPolygon? = null,
) {
    val hash = username.hashCode().let { if (it == Int.MIN_VALUE) 0 else kotlin.math.abs(it) }
    val palette = if (MaterialTheme.colorScheme.isDark) DarkAvatarColors else LightAvatarColors
    val (container, content) = palette[hash % palette.size]
    val image = rememberPhoto(photo)
    val shape = if (image != null) PhotoShape else (polygon ?: AvatarShapes[(hash / 7) % AvatarShapes.size]).toShape()
    Box(
        modifier.size(size).clip(shape).background(container),
        contentAlignment = Alignment.Center,
    ) {
        if (image != null) {
            Image(image, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
        } else {
            Text(
                text = name.firstOrNull { it.isLetterOrDigit() }?.uppercase() ?: "?",
                color = content,
                fontWeight = FontWeight.SemiBold,
                fontSize = (size.value * 0.4f).sp,
            )
        }
    }
}

/** The launcher icon, drawn the way the home screen shows it. */
@Composable
fun AppIcon(size: Dp, modifier: Modifier = Modifier) {
    Box(
        modifier.size(size).clip(RoundedCornerShape(percent = 30)).background(colorResource(R.color.launcher_background)),
        contentAlignment = Alignment.Center,
    ) {
        // The adaptive-icon foreground is 108 units with a 72-unit visible area: scale to fill.
        Image(painterResource(R.drawable.ic_launcher_foreground), contentDescription = null, modifier = Modifier.fillMaxSize().scale(1.5f))
    }
}

/** A shape that morphs between two polygons as [progress] goes 0 -> 1. */
class MorphShape(private val morph: Morph, private val progress: Float, private val rotation: Float = 0f) : Shape {
    override fun createOutline(size: Size, layoutDirection: LayoutDirection, density: Density): Outline {
        val path = morph.toPath(progress)
        path.transform(
            Matrix().apply {
                scale(size.width, size.height)
                if (rotation != 0f) {
                    translate(0.5f, 0.5f)
                    rotateZ(rotation)
                    translate(-0.5f, -0.5f)
                }
            },
        )
        return Outline.Generic(path)
    }
}

/** Slowly spinning expressive shape, used as decoration on empty states and onboarding. */
@Composable
fun SpinningShape(polygon: RoundedPolygon, color: Color, size: Dp, modifier: Modifier = Modifier, periodMs: Int = 24_000) {
    val rotation by rememberInfiniteTransition(label = "spin").animateFloat(
        initialValue = 0f,
        targetValue = 360f,
        animationSpec = infiniteRepeatable(tween(periodMs, easing = LinearEasing)),
        label = "rotation",
    )
    Box(
        modifier
            .size(size)
            .graphicsLayer { rotationZ = rotation }
            .clip(polygon.toShape())
            .background(color),
    )
}

@Composable
fun VerifiedBadge(modifier: Modifier = Modifier, size: Dp = 16.dp) {
    Icon(Icons.Rounded.Verified, contentDescription = "Verified", tint = MaterialTheme.colorScheme.primary, modifier = modifier.size(size))
}

/** "Made with ♥ by Kunal Sharma", with a beating heart. */
@Composable
fun MadeWithLove(modifier: Modifier = Modifier) {
    val beat by rememberInfiniteTransition(label = "heart").animateFloat(
        initialValue = 1f,
        targetValue = 1.25f,
        animationSpec = infiniteRepeatable(tween(550), RepeatMode.Reverse),
        label = "beat",
    )
    Row(modifier, verticalAlignment = Alignment.CenterVertically) {
        Text("Made with", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.width(6.dp))
        Icon(Icons.Rounded.Favorite, contentDescription = "love", tint = HeartRed, modifier = Modifier.size(18.dp).scale(beat))
        Spacer(Modifier.width(6.dp))
        Text("by ", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text("Kunal Sharma", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onSurface)
    }
}

// ---------------------------------------------------------------------------------------------
// Shared screen pieces, so every screen has the same header, section labels and list rows.

/** Header for screens opened on top of the tabs: back arrow and a title. */
@Composable
fun TopBar(title: String, onBack: () -> Unit, actions: @Composable RowScope.() -> Unit = {}) {
    Row(
        Modifier.fillMaxWidth().statusBarsPadding().height(64.dp).padding(horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "Back") }
        Text(
            title,
            style = MaterialTheme.typography.titleLarge,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f).padding(start = 4.dp),
        )
        actions()
    }
}

@Composable
fun SectionHeader(text: String, modifier: Modifier = Modifier) {
    Text(
        text,
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.primary,
        modifier = modifier.padding(start = 16.dp, top = 20.dp, bottom = 8.dp),
    )
}

/** An icon inside a small tonal cookie, the leading element of every settings-style row. */
@Composable
fun ShapedIcon(icon: ImageVector, destructive: Boolean = false) {
    val colors = MaterialTheme.colorScheme
    Box(
        Modifier.size(40.dp).clip(MaterialShapes.Cookie6Sided.toShape())
            .background(if (destructive) colors.errorContainer else colors.secondaryContainer),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            icon,
            contentDescription = null,
            tint = if (destructive) colors.onErrorContainer else colors.onSecondaryContainer,
            modifier = Modifier.size(22.dp),
        )
    }
}

/**
 * One row of a rounded group (Material 3 Expressive segmented list): rows in a group share a
 * container, with large outer corners, small inner ones, and corners that morph when pressed.
 */
@Composable
fun GroupItem(
    index: Int,
    count: Int,
    title: String,
    modifier: Modifier = Modifier,
    icon: ImageVector? = null,
    subtitle: String? = null,
    destructive: Boolean = false,
    titleMaxLines: Int = 1,
    onClick: (() -> Unit)? = null,
    leading: (@Composable () -> Unit)? = null,
    supporting: (@Composable () -> Unit)? = null,
    trailing: (@Composable () -> Unit)? = null,
) {
    val colors = MaterialTheme.colorScheme
    val shapes = ListItemDefaults.segmentedShapes(index, count)
    val itemColors = ListItemDefaults.segmentedColors(containerColor = colors.surfaceContainerLowest)
    val leadingContent: (@Composable () -> Unit)? = leading ?: icon?.let { { ShapedIcon(it, destructive) } }
    val supportingContent: (@Composable () -> Unit)? = supporting ?: subtitle?.let {
        { Text(it, style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant) }
    }
    val headline: @Composable () -> Unit = {
        Text(
            title,
            style = MaterialTheme.typography.titleMedium,
            color = if (destructive) colors.error else colors.onSurface,
            maxLines = titleMaxLines,
            overflow = TextOverflow.Ellipsis,
        )
    }
    if (onClick != null) {
        SegmentedListItem(
            onClick = onClick,
            shapes = shapes,
            modifier = modifier,
            colors = itemColors,
            leadingContent = leadingContent,
            supportingContent = supportingContent,
            trailingContent = trailing,
            content = headline,
        )
    } else {
        SegmentedListItem(
            shapes = shapes,
            modifier = modifier,
            colors = itemColors,
            leadingContent = leadingContent,
            supportingContent = supportingContent,
            trailingContent = trailing,
            content = headline,
        )
    }
}

/** A column of [GroupItem]s with the standard segmented gap. */
@Composable
fun Group(modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(ListItemDefaults.SegmentedGap)) {
        content()
    }
}

/** First 16 bytes of a key as grouped hex, for display. */
fun ByteArray.fingerprint(): String =
    take(16).joinToString("") { "%02x".format(it) }.chunked(4).joinToString(" ")
