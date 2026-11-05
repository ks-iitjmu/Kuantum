package app.kuantum.ui.onboarding

import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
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
import app.kuantum.ui.components.AppIcon
import app.kuantum.ui.components.MadeWithLove
import kotlinx.coroutines.launch

/** Loading page shown while the account is unlocked: the app icon springs in, then the name fades up. */
@Composable
fun SplashScreen() {
    val colors = MaterialTheme.colorScheme
    val icon = remember { Animatable(0f) }
    val text = remember { Animatable(0f) }
    val spring = MaterialTheme.motionScheme.slowSpatialSpec<Float>()
    val fade = MaterialTheme.motionScheme.slowEffectsSpec<Float>()
    LaunchedEffect(Unit) {
        launch { icon.animateTo(1f, spring) }
        text.animateTo(1f, fade)
    }

    Box(Modifier.fillMaxSize().background(colors.background)) {
        Column(Modifier.align(Alignment.Center), horizontalAlignment = Alignment.CenterHorizontally) {
            AppIcon(
                128.dp,
                Modifier.graphicsLayer {
                    scaleX = 0.6f + 0.4f * icon.value
                    scaleY = 0.6f + 0.4f * icon.value
                    alpha = icon.value.coerceIn(0f, 1f)
                },
            )
            Spacer(Modifier.height(28.dp))
            Column(
                Modifier.graphicsLayer {
                    alpha = text.value
                    translationY = (1f - text.value) * 24.dp.toPx()
                },
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text("Kuantum", style = MaterialTheme.typography.displaySmall, color = colors.onBackground)
                Spacer(Modifier.height(6.dp))
                Text("Private messaging", style = MaterialTheme.typography.bodyLarge, color = colors.onSurfaceVariant)
            }
        }

        MadeWithLove(Modifier.align(Alignment.BottomCenter).navigationBarsPadding().padding(bottom = 28.dp).alpha(text.value))
    }
}
