package app.kuantum.ui.onboarding

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AlternateEmail
import androidx.compose.material.icons.rounded.Dns
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Person
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialShapes
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.toShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import app.kuantum.BuildConfig
import app.kuantum.core.ApiException
import app.kuantum.core.Profile
import app.kuantum.core.AppContainer
import app.kuantum.ui.components.MadeWithLove
import app.kuantum.ui.components.SpinningShape
import kotlinx.coroutines.launch

private val UsernamePattern = Regex("^[a-z][a-z0-9_.]{2,31}$")

@Composable
fun WelcomeScreen(container: AppContainer) {
    val colors = MaterialTheme.colorScheme
    val scope = rememberCoroutineScope()
    var name by remember { mutableStateOf("") }
    var username by remember { mutableStateOf("") }
    var server by remember { mutableStateOf(container.defaultServer) }
    var showServer by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val valid = UsernamePattern.matches(username)

    fun submit() {
        if (!valid || busy) return
        busy = true
        error = null
        scope.launch {
            runCatching {
                container.register(server, username)
                if (name.isNotBlank()) container.messenger.value?.updateProfile(name, "", null, null)
            }.onFailure { e ->
                android.util.Log.w("Welcome", "registration failed", e)
                error = when {
                    e is ApiException && e.status == 409 -> "@$username is taken. Try another one."
                    e is ApiException -> e.message
                    else -> "Couldn't connect. Check your internet connection and try again."
                }
                busy = false
            }
        }
    }

    Column(
        Modifier
            .fillMaxSize()
            .background(colors.background)
            .systemBarsPadding()
            .imePadding()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Spacer(Modifier.height(36.dp))
        // Hero: a lock inside an expressive cookie, with two matching shapes on opposite corners.
        Box(Modifier.size(240.dp), contentAlignment = Alignment.Center) {
            SpinningShape(MaterialShapes.Cookie12Sided, colors.primaryContainer, 190.dp)
            SpinningShape(MaterialShapes.Sunny, colors.secondaryContainer, 52.dp,
                Modifier.align(Alignment.TopEnd).offset(x = (-16).dp, y = 12.dp), periodMs = 12_000)
            SpinningShape(MaterialShapes.Sunny, colors.secondaryContainer, 52.dp,
                Modifier.align(Alignment.BottomStart).offset(x = 16.dp, y = (-12).dp), periodMs = 12_000)
            Box(
                Modifier.size(96.dp).clip(MaterialShapes.Cookie9Sided.toShape()).background(colors.primary),
                contentAlignment = Alignment.Center,
            ) { Icon(Icons.Rounded.Lock, contentDescription = null, tint = colors.onPrimary, modifier = Modifier.size(40.dp)) }
        }
        Spacer(Modifier.height(20.dp))
        Text("Welcome to Kuantum", style = MaterialTheme.typography.headlineLarge, textAlign = TextAlign.Center)
        Spacer(Modifier.height(10.dp))
        Text(
            "Your conversations stay between you and the people you talk to.",
            style = MaterialTheme.typography.bodyLarge,
            color = colors.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(32.dp))

        OutlinedTextField(
            value = name,
            onValueChange = { name = it.take(Profile.MAX_NAME) },
            modifier = Modifier.fillMaxWidth(),
            label = { Text("Your name") },
            leadingIcon = { Icon(Icons.Rounded.Person, contentDescription = null) },
            supportingText = { Text("Shown to the people you chat with") },
            singleLine = true,
            shape = MaterialTheme.shapes.large,
            keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Words, imeAction = ImeAction.Next),
            enabled = !busy,
        )
        Spacer(Modifier.height(4.dp))
        OutlinedTextField(
            value = username,
            onValueChange = { username = it.lowercase().filter { c -> c.isLetterOrDigit() || c == '_' || c == '.' }.take(32) },
            modifier = Modifier.fillMaxWidth(),
            label = { Text("Choose a username") },
            leadingIcon = { Icon(Icons.Rounded.AlternateEmail, contentDescription = null) },
            supportingText = { Text("How people find you. Letters, numbers, _ and .") },
            singleLine = true,
            shape = MaterialTheme.shapes.large,
            isError = username.isNotEmpty() && !valid,
            keyboardOptions = KeyboardOptions(
                capitalization = KeyboardCapitalization.None,
                autoCorrectEnabled = false,
                keyboardType = KeyboardType.Ascii,
                imeAction = ImeAction.Go,
            ),
            keyboardActions = KeyboardActions(onGo = { submit() }),
            enabled = !busy,
        )

        // Choosing another server is only for development builds.
        if (BuildConfig.DEBUG) AnimatedVisibility(showServer) {
            OutlinedTextField(
                value = server,
                onValueChange = { server = it.trim() },
                modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                label = { Text("Server address") },
                leadingIcon = { Icon(Icons.Rounded.Dns, contentDescription = null) },
                supportingText = { Text("Local testing: adb reverse tcp:8080 tcp:8080") },
                singleLine = true,
                shape = MaterialTheme.shapes.large,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false),
                enabled = !busy,
            )
        }
        if (BuildConfig.DEBUG) {
            TextButton(onClick = { showServer = !showServer }, modifier = Modifier.align(Alignment.Start)) {
                Text(if (showServer) "Hide server settings" else "Server settings")
            }
        }

        error?.let {
            Text(it, color = colors.error, style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp))
        }

        Spacer(Modifier.height(8.dp))
        // Expressive button: its corners morph when pressed.
        Button(
            onClick = ::submit,
            shapes = ButtonDefaults.shapes(),
            enabled = valid,
            modifier = Modifier.fillMaxWidth().height(ButtonDefaults.MediumContainerHeight),
            contentPadding = ButtonDefaults.contentPaddingFor(ButtonDefaults.MediumContainerHeight),
        ) {
            if (busy) {
                LoadingIndicator(Modifier.size(32.dp), color = colors.onPrimary)
                Spacer(Modifier.size(12.dp))
                Text("Setting things up…", style = ButtonDefaults.textStyleFor(ButtonDefaults.MediumContainerHeight))
            } else {
                Text("Get started", style = ButtonDefaults.textStyleFor(ButtonDefaults.MediumContainerHeight))
            }
        }
        Spacer(Modifier.weight(1f, fill = false).height(32.dp))
        Column(Modifier.padding(vertical = 24.dp), verticalArrangement = Arrangement.Center) { MadeWithLove() }
    }
}
