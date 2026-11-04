package app.kuantum.ui.components

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Favorite
import androidx.compose.material.icons.rounded.Verified
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialShapes
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.toShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Matrix
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.graphics.shapes.Morph
import androidx.graphics.shapes.RoundedPolygon
import app.kuantum.ui.theme.HeartRed
import app.kuantum.ui.theme.isDark
import androidx.compose.material3.toPath

// ---------------------------------------------------------------------------------------------
// Avatars: an initial inside a Material 3 Expressive shape, picked deterministically per user.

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

@Composable
fun Avatar(name: String, size: Dp, modifier: Modifier = Modifier, polygon: RoundedPolygon? = null) {
    val hash = name.hashCode().let { if (it == Int.MIN_VALUE) 0 else kotlin.math.abs(it) }
    val palette = if (MaterialTheme.colorScheme.isDark) DarkAvatarColors else LightAvatarColors
    val (container, content) = palette[hash % palette.size]
    val shape = (polygon ?: AvatarShapes[(hash / 7) % AvatarShapes.size]).toShape()
    Box(
        modifier.size(size).clip(shape).background(container),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = name.firstOrNull()?.uppercase() ?: "?",
            color = content,
            fontWeight = FontWeight.SemiBold,
            fontSize = (size.value * 0.4f).sp,
        )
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

/** Rounded group of rows, like the cards in the sample settings/profile screens. */
@Composable
fun SectionCard(modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    Surface(
        modifier = modifier,
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surfaceContainerLowest,
    ) { Column { content() } }
}

@Composable
fun InfoRow(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    title: String,
    subtitle: String? = null,
    modifier: Modifier = Modifier,
    titleColor: Color = MaterialTheme.colorScheme.onSurface,
    trailing: (@Composable () -> Unit)? = null,
) {
    Row(
        modifier.padding(horizontal = 20.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(18.dp),
    ) {
        Icon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleMedium, color = titleColor)
            if (subtitle != null) {
                Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        trailing?.invoke()
    }
}
