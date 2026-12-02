package app.kuantum.ui

import android.Manifest
import android.app.Activity
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.core.view.WindowCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import app.kuantum.core.AppContainer
import app.kuantum.core.Messenger
import app.kuantum.ui.chat.ChatScreen
import app.kuantum.ui.home.HomeScreen
import app.kuantum.ui.onboarding.SplashScreen
import app.kuantum.ui.onboarding.WelcomeScreen
import app.kuantum.ui.profile.ContactProfileScreen
import app.kuantum.ui.settings.EditProfileScreen
import app.kuantum.ui.settings.PrivacyScreen
import app.kuantum.ui.theme.KuantumTheme
import app.kuantum.ui.theme.isDark
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow

private const val MIN_SPLASH_MS = 1_800L

private enum class Stage { Loading, Welcome, Main }

@Composable
fun KuantumRoot(container: AppContainer, pendingChat: MutableStateFlow<String?>) {
    val themeMode by container.settings.themeMode.collectAsStateWithLifecycle()
    val dynamicColor by container.settings.dynamicColor.collectAsStateWithLifecycle()
    KuantumTheme(themeMode, dynamicColor) {
        SystemBarIcons()
        val messenger by container.messenger.collectAsStateWithLifecycle()
        var loaded by remember { mutableStateOf(false) }
        LaunchedEffect(Unit) {
            val started = System.currentTimeMillis()
            runCatching { container.restore() }
            delay((MIN_SPLASH_MS - (System.currentTimeMillis() - started)).coerceAtLeast(0))
            loaded = true
        }
        val stage = when {
            !loaded -> Stage.Loading
            messenger == null -> Stage.Welcome
            else -> Stage.Main
        }
        val scaleSpec = MaterialTheme.motionScheme.slowSpatialSpec<Float>()
        // Surface provides the default content colour (onBackground) for every screen.
        Surface(color = MaterialTheme.colorScheme.background, contentColor = MaterialTheme.colorScheme.onBackground) {
        AnimatedContent(
            targetState = stage,
            transitionSpec = {
                (fadeIn(tween(400)) + scaleIn(scaleSpec, initialScale = 0.92f)) togetherWith
                    (fadeOut(tween(250)) + scaleOut(targetScale = 1.04f))
            },
            modifier = Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background),
            label = "stage",
        ) { current ->
            when (current) {
                Stage.Loading -> SplashScreen()
                Stage.Welcome -> WelcomeScreen(container)
                Stage.Main -> messenger?.let { MainNavigation(container, it, pendingChat) } ?: Box(Modifier.fillMaxSize())
            }
        }
        }
    }
}

@Composable
private fun MainNavigation(container: AppContainer, messenger: Messenger, pendingChat: MutableStateFlow<String?>) {
    val nav = rememberNavController()
    val openChat by pendingChat.collectAsStateWithLifecycle()
    LaunchedEffect(openChat) {
        openChat?.let {
            nav.navigate("chat/$it") { launchSingleTop = true }
            pendingChat.value = null
        }
    }
    NotificationPermission()

    val spatial = MaterialTheme.motionScheme.defaultSpatialSpec<androidx.compose.ui.unit.IntOffset>()
    NavHost(
        navController = nav,
        startDestination = "home",
        enterTransition = { slideInHorizontally(spatial) { it / 3 } + fadeIn() },
        exitTransition = { slideOutHorizontally(spatial) { -it / 6 } + fadeOut() },
        popEnterTransition = { slideInHorizontally(spatial) { -it / 6 } + fadeIn() },
        popExitTransition = { slideOutHorizontally(spatial) { it / 3 } + fadeOut() },
    ) {
        composable("home") {
            HomeScreen(
                container = container,
                messenger = messenger,
                openChat = { chat, focus -> nav.navigate(if (focus != null) "chat/$chat?focus=$focus" else "chat/$chat") },
                openProfile = { nav.navigate("profile/$it") },
                openPrivacy = { nav.navigate("privacy") },
                openEditProfile = { nav.navigate("editProfile") },
            )
        }
        composable(
            "chat/{name}?focus={focus}",
            arguments = listOf(
                navArgument("name") { type = NavType.StringType },
                navArgument("focus") { type = NavType.StringType; nullable = true; defaultValue = null },
            ),
        ) { entry ->
            val name = entry.arguments?.getString("name").orEmpty()
            ChatScreen(
                messenger,
                name,
                focusMessage = entry.arguments?.getString("focus"),
                onBack = { nav.popBackStack() },
                onOpenProfile = { nav.navigate("profile/$name") },
            )
        }
        composable("profile/{name}", arguments = listOf(navArgument("name") { type = NavType.StringType })) { entry ->
            val name = entry.arguments?.getString("name").orEmpty()
            ContactProfileScreen(messenger, name, onBack = { nav.popBackStack() }, onMessage = {
                if (!nav.popBackStack("chat/$name", inclusive = false)) nav.navigate("chat/$name")
            })
        }
        composable("privacy") { PrivacyScreen(messenger, onBack = { nav.popBackStack() }) }
        composable("editProfile") { EditProfileScreen(messenger, onBack = { nav.popBackStack() }) }
    }
}

/** Ask once for notification permission (Android 13+). */
@Composable
private fun NotificationPermission() {
    if (Build.VERSION.SDK_INT < 33) return
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {}
    LaunchedEffect(Unit) { launcher.launch(Manifest.permission.POST_NOTIFICATIONS) }
}

/** Dark status/navigation bar icons on light themes and vice versa. */
@Composable
private fun SystemBarIcons() {
    val view = LocalView.current
    val dark = MaterialTheme.colorScheme.isDark
    if (!view.isInEditMode) {
        SideEffect {
            val window = (view.context as Activity).window
            WindowCompat.getInsetsController(window, view).apply {
                isAppearanceLightStatusBars = !dark
                isAppearanceLightNavigationBars = !dark
            }
        }
    }
}
