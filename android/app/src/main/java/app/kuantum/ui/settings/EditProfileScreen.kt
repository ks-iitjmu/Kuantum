package app.kuantum.ui.settings

import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Cake
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Person
import androidx.compose.material.icons.rounded.PhotoCamera
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialShapes
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SelectableDates
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.material3.toShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.unit.dp
import app.kuantum.core.Media
import app.kuantum.core.Messenger
import app.kuantum.core.Profile
import app.kuantum.ui.components.Avatar
import app.kuantum.ui.components.PhotoShape
import app.kuantum.ui.components.TopBar
import app.kuantum.ui.formatBirthday
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun EditProfileScreen(messenger: Messenger, onBack: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var loaded by remember { mutableStateOf(false) }
    var name by rememberSaveable { mutableStateOf("") }
    var about by rememberSaveable { mutableStateOf("") }
    var birthday by rememberSaveable { mutableStateOf<String?>(null) }
    var photo by remember { mutableStateOf<ByteArray?>(null) }
    var processingPhoto by remember { mutableStateOf(false) }
    var pickDate by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        withContext(Dispatchers.IO) { messenger.db.profile(messenger.username) }?.let {
            name = it.name
            about = it.about
            birthday = it.birthday
            photo = it.photo
        }
        loaded = true
    }

    val pickPhoto = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        uri ?: return@rememberLauncherForActivityResult
        processingPhoto = true
        scope.launch {
            val bytes = withContext(Dispatchers.IO) { runCatching { Media.profilePhoto(context.contentResolver, uri) }.getOrNull() }
            if (bytes != null) photo = bytes else Toast.makeText(context, "Couldn't use that photo", Toast.LENGTH_SHORT).show()
            processingPhoto = false
        }
    }

    fun save() {
        messenger.updateProfile(name, about, birthday, photo)
        onBack()
    }

    Column(Modifier.fillMaxSize().background(colors.background).imePadding()) {
        TopBar("Edit profile", onBack = onBack)
        Column(
            Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Spacer(Modifier.height(8.dp))
            // Photo with an expressive camera badge; tap either to choose a new one.
            Box(Modifier.size(168.dp)) {
                Avatar(
                    messenger.username,
                    160.dp,
                    name = name.ifBlank { messenger.username },
                    photo = photo,
                    polygon = MaterialShapes.Cookie12Sided,
                    modifier = Modifier.align(Alignment.Center).clip(if (photo != null) PhotoShape else MaterialShapes.Cookie12Sided.toShape()).clickable {
                        pickPhoto.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                    },
                )
                if (processingPhoto) LoadingIndicator(Modifier.align(Alignment.Center).size(56.dp))
                Box(
                    Modifier
                        .align(Alignment.BottomEnd)
                        .size(52.dp)
                        .clip(MaterialShapes.Cookie9Sided.toShape())
                        .background(colors.primary)
                        .clickable { pickPhoto.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) },
                    contentAlignment = Alignment.Center,
                ) { Icon(Icons.Rounded.PhotoCamera, contentDescription = "Choose photo", tint = colors.onPrimary) }
            }
            if (photo != null) {
                TextButton(onClick = { photo = null }) { Text("Remove photo") }
            } else {
                Spacer(Modifier.height(16.dp))
            }

            OutlinedTextField(
                value = name,
                onValueChange = { name = it.take(Profile.MAX_NAME) },
                modifier = Modifier.fillMaxWidth(),
                label = { Text("Name") },
                leadingIcon = { Icon(Icons.Rounded.Person, contentDescription = null) },
                singleLine = true,
                shape = MaterialTheme.shapes.large,
                keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Words, imeAction = ImeAction.Next),
                enabled = loaded,
            )
            OutlinedTextField(
                value = about,
                onValueChange = { about = it.replace('\n', ' ').take(Profile.MAX_ABOUT) },
                modifier = Modifier.fillMaxWidth(),
                label = { Text("About") },
                placeholder = { Text("A few words about you") },
                leadingIcon = { Icon(Icons.Rounded.Info, contentDescription = null) },
                supportingText = { Text("${about.length} / ${Profile.MAX_ABOUT}") },
                maxLines = 3,
                shape = MaterialTheme.shapes.large,
                keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
                enabled = loaded,
            )
            // Read-only field that opens a date picker.
            Box(Modifier.fillMaxWidth()) {
                OutlinedTextField(
                    value = birthday?.let { runCatching { formatBirthday(LocalDate.parse(it)) }.getOrNull() }.orEmpty(),
                    onValueChange = {},
                    readOnly = true,
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text("Birthday") },
                    placeholder = { Text("Add your birthday") },
                    leadingIcon = { Icon(Icons.Rounded.Cake, contentDescription = null) },
                    trailingIcon = if (birthday != null) {
                        { IconButton(onClick = { birthday = null }) { Icon(Icons.Rounded.Close, contentDescription = "Remove birthday") } }
                    } else null,
                    singleLine = true,
                    shape = MaterialTheme.shapes.large,
                    enabled = loaded,
                )
                // Covers the field (but not the clear button) so a tap opens the picker.
                Box(
                    Modifier
                        .matchParentSize()
                        .padding(end = if (birthday != null) 56.dp else 0.dp, top = 8.dp)
                        .clip(MaterialTheme.shapes.large)
                        .clickable(enabled = loaded) { pickDate = true },
                )
            }
            Spacer(Modifier.height(8.dp))
            Text(
                "Your photo, name, about and birthday are shown to the people you chat with.",
                style = MaterialTheme.typography.bodySmall,
                color = colors.onSurfaceVariant,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp),
            )
            Spacer(Modifier.height(16.dp))
        }
        Button(
            onClick = ::save,
            enabled = loaded && !processingPhoto,
            shapes = ButtonDefaults.shapes(),
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 24.dp, vertical = 16.dp)
                .height(ButtonDefaults.MediumContainerHeight),
            contentPadding = ButtonDefaults.contentPaddingFor(ButtonDefaults.MediumContainerHeight),
        ) { Text("Save", style = ButtonDefaults.textStyleFor(ButtonDefaults.MediumContainerHeight)) }
    }

    if (pickDate) BirthdayPicker(birthday, onPick = { birthday = it; pickDate = false }, onDismiss = { pickDate = false })
}

@Composable
private fun BirthdayPicker(current: String?, onPick: (String) -> Unit, onDismiss: () -> Unit) {
    val today = LocalDate.now()
    val toMillis = { d: LocalDate -> d.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli() }
    val state = rememberDatePickerState(
        initialSelectedDateMillis = current?.let { runCatching { toMillis(LocalDate.parse(it)) }.getOrNull() },
        initialDisplayedMonthMillis = toMillis(current?.let { runCatching { LocalDate.parse(it) }.getOrNull() } ?: today.minusYears(20)),
        yearRange = 1900..today.year,
        selectableDates = object : SelectableDates {
            override fun isSelectableDate(utcTimeMillis: Long) = utcTimeMillis <= toMillis(today)
        },
    )
    DatePickerDialog(
        onDismissRequest = onDismiss,
        confirmButton = {
            TextButton(enabled = state.selectedDateMillis != null, onClick = {
                state.selectedDateMillis?.let { onPick(Instant.ofEpochMilli(it).atZone(ZoneOffset.UTC).toLocalDate().toString()) }
            }) { Text("OK") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    ) { DatePicker(state) }
}
