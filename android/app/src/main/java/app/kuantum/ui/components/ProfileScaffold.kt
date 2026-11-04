package app.kuantum.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialShapes
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.toShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/**
 * Profile layout from the sample: a coloured header with the avatar and name, content cards that
 * overlap it with large rounded corners, and an action button sitting on the seam. The avatar and
 * the button use Material 3 Expressive shapes.
 */
@Composable
fun ProfileScaffold(
    name: String,
    subtitle: String,
    verified: Boolean,
    fabIcon: ImageVector,
    fabDescription: String,
    onFab: () -> Unit,
    onBack: (() -> Unit)? = null,
    actions: @Composable () -> Unit = {},
    content: @Composable ColumnScope.() -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Column(
        Modifier
            .fillMaxSize()
            .background(colors.background)
            .verticalScroll(rememberScrollState()),
    ) {
        Box(Modifier.fillMaxWidth().background(colors.secondaryContainer)) {
            SpinningShape(
                MaterialShapes.Cookie12Sided,
                colors.onSecondaryContainer.copy(alpha = 0.06f),
                300.dp,
                Modifier.align(Alignment.TopEnd).offset(x = 110.dp, y = (-40).dp),
                periodMs = 40_000,
            )
            Column(Modifier.statusBarsPadding()) {
                Row(Modifier.fillMaxWidth().height(56.dp).padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (onBack != null) {
                        IconButton(onClick = onBack, colors = IconButtonDefaults.iconButtonColors(contentColor = colors.onSecondaryContainer)) {
                            Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "Back")
                        }
                    }
                    Spacer(Modifier.weight(1f))
                    actions()
                }
                Box(Modifier.fillMaxWidth().padding(top = 4.dp), contentAlignment = Alignment.Center) {
                    Avatar(name, 120.dp, polygon = MaterialShapes.Cookie12Sided)
                }
                Column(Modifier.padding(start = 24.dp, end = 96.dp, top = 20.dp, bottom = 52.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            name,
                            style = MaterialTheme.typography.headlineLarge,
                            color = colors.onSecondaryContainer,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (verified) {
                            Spacer(Modifier.width(6.dp))
                            VerifiedBadge(size = 22.dp)
                        }
                    }
                    Text(subtitle, style = MaterialTheme.typography.titleSmall, color = colors.onSecondaryContainer.copy(alpha = 0.7f))
                }
            }
        }
        Box(Modifier.offset(y = (-28).dp)) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(topStart = 32.dp, topEnd = 32.dp))
                    .background(colors.background)
                    .padding(start = 12.dp, end = 12.dp, top = 16.dp)
                    .navigationBarsPadding(),
                verticalArrangement = Arrangement.spacedBy(12.dp),
                content = content,
            )
            FloatingActionButton(
                onClick = onFab,
                shape = MaterialShapes.Cookie9Sided.toShape(),
                containerColor = colors.primary,
                contentColor = colors.onPrimary,
                modifier = Modifier.align(Alignment.TopEnd).offset(x = (-24).dp, y = (-34).dp).size(68.dp),
            ) { Icon(fabIcon, contentDescription = fabDescription) }
        }
    }
}

/** First 16 bytes of a key as grouped hex, for display. */
fun ByteArray.fingerprint(): String =
    take(16).joinToString("") { "%02x".format(it) }.chunked(4).joinToString(" ")
