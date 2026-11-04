package app.kuantum.ui.home

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AlternateEmail
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedListItem
import androidx.compose.material3.Text
import androidx.compose.material3.SheetValue
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.kuantum.core.Messenger
import app.kuantum.ui.components.Avatar
import app.kuantum.ui.components.VerifiedBadge
import kotlinx.coroutines.launch

@Composable
fun ContactsTab(messenger: Messenger, onOpen: (String) -> Unit, onNew: () -> Unit) {
    val contacts by messenger.db.contacts().collectAsStateWithLifecycle(emptyList())
    Column(Modifier.fillMaxSize().statusBarsPadding()) {
        TabHeader(title = "Contacts", messenger = messenger, actionLabel = "Add", onAction = onNew)
        if (contacts.isEmpty()) {
            EmptyState(
                title = "No contacts yet",
                body = "People you chat with show up here, along with their safety numbers.",
                action = "Add someone",
                onAction = onNew,
            )
        } else {
            LazyColumn(
                contentPadding = PaddingValues(12.dp),
                verticalArrangement = Arrangement.spacedBy(ListItemDefaults.SegmentedGap),
            ) {
                itemsIndexed(contacts, key = { _, c -> c.username }) { index, contact ->
                    SegmentedListItem(
                        onClick = { onOpen(contact.username) },
                        shapes = ListItemDefaults.segmentedShapes(index, contacts.size),
                        colors = ListItemDefaults.segmentedColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLowest),
                        leadingContent = { Avatar(contact.username, 44.dp) },
                        supportingContent = {
                            Text(
                                if (contact.verified) "Safety number verified" else "Not verified yet",
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        },
                        modifier = Modifier.animateItem(),
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("@${contact.username}", style = MaterialTheme.typography.titleMedium)
                            if (contact.verified) {
                                Spacer(Modifier.width(4.dp))
                                VerifiedBadge()
                            }
                        }
                    }
                }
            }
        }
    }
}

/** Bottom sheet: look someone up by username and start an encrypted session. */
@Composable
fun NewChatSheet(messenger: Messenger, onDismiss: () -> Unit, onStarted: (String) -> Unit) {
    val scope = rememberCoroutineScope()
    var name by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { focus.requestFocus() }

    fun start() {
        if (name.length < 3 || busy) return
        busy = true
        error = null
        scope.launch {
            messenger.startChat(name)
                .onSuccess { onStarted(name) }
                .onFailure { error = if (it is IllegalArgumentException) it.message else "Couldn't reach the server." }
            busy = false
        }
    }

    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberBottomSheetState(SheetValue.Hidden, enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded))) {
        Column(
            Modifier.fillMaxWidth().padding(horizontal = 24.dp).padding(bottom = 24.dp).navigationBarsPadding().imePadding(),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Text("New chat", style = MaterialTheme.typography.headlineSmall)
            Text(
                "We'll fetch their public keys and set up a post-quantum encrypted session.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            OutlinedTextField(
                value = name,
                onValueChange = { name = it.lowercase().filter { c -> c.isLetterOrDigit() || c == '_' || c == '.' }.take(32) },
                modifier = Modifier.fillMaxWidth().focusRequester(focus),
                label = { Text("Username") },
                leadingIcon = { Icon(Icons.Rounded.AlternateEmail, contentDescription = null) },
                singleLine = true,
                isError = error != null,
                supportingText = error?.let { { Text(it) } },
                shape = MaterialTheme.shapes.large,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii, autoCorrectEnabled = false, imeAction = ImeAction.Go),
                keyboardActions = KeyboardActions(onGo = { start() }),
            )
            Button(
                onClick = ::start,
                shapes = ButtonDefaults.shapes(),
                enabled = name.length >= 3,
                modifier = Modifier.fillMaxWidth().height(ButtonDefaults.MediumContainerHeight),
            ) {
                if (busy) LoadingIndicator(Modifier.size(28.dp), color = MaterialTheme.colorScheme.onPrimary)
                else Text("Start encrypted chat", style = ButtonDefaults.textStyleFor(ButtonDefaults.MediumContainerHeight))
            }
        }
    }
}
