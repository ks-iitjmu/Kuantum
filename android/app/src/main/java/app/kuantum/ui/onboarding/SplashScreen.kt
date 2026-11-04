package app.kuantum.ui.onboarding

import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialShapes
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.dp
import app.kuantum.ui.components.MadeWithLove
import app.kuantum.ui.components.SpinningShape

/** Loading page shown while the account and keys are unlocked. */
@Composable
fun SplashScreen() {
    val colors = MaterialTheme.colorScheme
    val enter = remember { Animatable(0f) }
    val spec = MaterialTheme.motionScheme.slowSpatialSpec<Float>()
    LaunchedEffect(Unit) { enter.animateTo(1f, spec) }

    Box(Modifier.fillMaxSize().background(colors.background)) {
        // Soft decorative shapes in the corners.
        SpinningShape(MaterialShapes.Cookie12Sided, colors.primaryContainer.copy(alpha = 0.55f), 260.dp,
            Modifier.align(Alignment.TopEnd).offset(x = 90.dp, y = (-70).dp))
        SpinningShape(MaterialShapes.Clover8Leaf, colors.tertiaryContainer.copy(alpha = 0.5f), 200.dp,
            Modifier.align(Alignment.BottomStart).offset(x = (-70).dp, y = 40.dp), periodMs = 30_000)

        Column(
            Modifier.align(Alignment.Center).graphicsLayer {
                scaleX = 0.85f + 0.15f * enter.value
                scaleY = 0.85f + 0.15f * enter.value
                alpha = enter.value.coerceIn(0f, 1f)
            },
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            // The expressive loading indicator morphs through Material shapes.
            LoadingIndicator(Modifier.size(120.dp), color = colors.primary)
            Spacer(Modifier.height(28.dp))
            Text("Kuantum", style = MaterialTheme.typography.displayMedium, color = colors.onBackground)
            Spacer(Modifier.height(6.dp))
            Text(
                "Post-quantum private messaging",
                style = MaterialTheme.typography.bodyLarge,
                color = colors.onSurfaceVariant,
            )
        }

        Column(
            Modifier.align(Alignment.BottomCenter).navigationBarsPadding().padding(bottom = 28.dp).alpha(enter.value.coerceIn(0f, 1f)),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            MadeWithLove()
        }
    }
}
