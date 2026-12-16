package ru.liftzip.mail

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.view.WindowCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private val ContactFieldColor = Color(0xFFF1F4F8)
private val ContactFieldShape = RoundedCornerShape(12.dp)
private val ContactSecondary = Color(0xFF657182)

@Composable
internal fun ContactPicker(
    store: ContactStore,
    onChoose: (String) -> Unit,
    onClose: () -> Unit
) {
    val view = LocalView.current
    DisposableEffect(view) {
        val window = (view.parent as? DialogWindowProvider)?.window
        if (window != null) {
            window.setDimAmount(0f)
            WindowCompat.getInsetsController(window, view).apply {
                isAppearanceLightStatusBars = true
                isAppearanceLightNavigationBars = true
            }
        }
        onDispose {}
    }
    var contacts by remember(store) { mutableStateOf<List<MailContact>?>(null) }
    var query by rememberSaveable { mutableStateOf("") }
    var editing by remember { mutableStateOf<MailContact?>(null) }
    var creating by remember { mutableStateOf(false) }
    var choosing by remember { mutableStateOf<MailContact?>(null) }
    var saving by remember { mutableStateOf(false) }
    var failure by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(store) { contacts = withContext(Dispatchers.IO) { store.all() } }
    val shown = remember(contacts, query) {
        if (query.isBlank()) contacts.orEmpty() else ContactAddresses.suggestions(contacts.orEmpty(), query)
    }
    val blue = MaterialTheme.colorScheme.primary
    val title = MaterialTheme.typography.titleMedium.copy(fontSize = 18.sp, lineHeight = 24.sp)
    fun closeEditor() { editing = null; creating = false; failure = null }
    fun update(change: () -> Unit) {
        if (saving) return
        saving = true
        scope.launch {
            try {
                contacts = withContext(Dispatchers.IO) { change(); store.all() }
                closeEditor()
            } catch (_: android.database.SQLException) {
                failure = "Не удалось обновить контакт"
            } finally { saving = false }
        }
    }

    Column(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing)) {
        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(horizontal = 4.dp),
            verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onClose) {
                Icon(Icons.AutoMirrored.Outlined.ArrowBack, "Назад", tint = blue)
            }
            Text("Контакты", style = title, modifier = Modifier.weight(1f))
            IconButton(onClick = { creating = true }) {
                Icon(Icons.Outlined.Add, "Добавить контакт", tint = blue)
            }
        }
        ContactSearch(query, { query = it }, Modifier.padding(horizontal = 16.dp, vertical = 6.dp))
        LazyColumn(Modifier.fillMaxWidth().weight(1f), contentPadding = PaddingValues(vertical = 4.dp)) {
            items(shown, key = { it.id }) { contact ->
                ContactRow(contact, onEdit = { editing = contact }, onChoose = {
                    if (contact.emails.size == 1) onChoose(contact.emails.first())
                    else choosing = contact
                })
            }
            if (shown.isEmpty() && contacts != null) item {
                Text(if (query.isBlank()) "Контактов пока нет" else "Ничего не найдено",
                    Modifier.padding(16.dp), color = ContactSecondary, style = MaterialTheme.typography.bodyMedium)
            }
        }
    }
    choosing?.let { contact ->
        AlertDialog(onDismissRequest = { choosing = null }, containerColor = Color.White,
            title = { Text(contact.name, style = title) },
            text = { Column(Modifier.verticalScroll(rememberScrollState())) {
                contact.emails.forEach { email ->
                    TextButton(onClick = { choosing = null; onChoose(email) }) { Text(email) }
                }
            } }, confirmButton = { TextButton(onClick = { choosing = null }) { Text("Закрыть") } })
    }
    if (creating || editing != null) {
        val original = editing
        ContactEditor(
            original = original, saving = saving, failure = failure,
            onDismiss = { closeEditor() },
            onInput = { failure = null },
            onDelete = { if (original != null) update { store.delete(original.id) } },
            onSave = { name, addresses ->
                val emails = ContactAddresses.clean(addresses.lines())
                if (name.isBlank() || emails.isEmpty() || emails.any {
                        !android.util.Patterns.EMAIL_ADDRESS.matcher(it).matches()
                    }) {
                    failure = "Укажите имя и корректные адреса электронной почты"
                } else {
                    val contact = MailContact(original?.id ?: java.util.UUID.randomUUID().toString(),
                        name.trim(), emails)
                    update { store.save(contact) }
                }
            }
        )
    }
}

@Composable
private fun ContactEditor(
    original: MailContact?, saving: Boolean, failure: String?,
    onDismiss: () -> Unit, onInput: () -> Unit, onDelete: () -> Unit,
    onSave: (String, String) -> Unit
) {
    var name by remember(original?.id) { mutableStateOf(original?.name.orEmpty()) }
    var addresses by remember(original?.id) {
        mutableStateOf(original?.emails?.joinToString("\n").orEmpty())
    }
    var confirmDelete by remember(original?.id) { mutableStateOf(false) }
    val blue = MaterialTheme.colorScheme.primary
    val title = MaterialTheme.typography.titleMedium.copy(fontSize = 18.sp, lineHeight = 24.sp)
    val inputStyle = MaterialTheme.typography.bodyMedium.copy(fontSize = 15.sp, lineHeight = 21.sp)
    val fieldColors = TextFieldDefaults.colors(
        focusedContainerColor = Color(0xFFEBF3FF), unfocusedContainerColor = ContactFieldColor,
        disabledContainerColor = ContactFieldColor, focusedIndicatorColor = Color.Transparent,
        unfocusedIndicatorColor = Color.Transparent, disabledIndicatorColor = Color.Transparent,
        focusedLeadingIconColor = blue, unfocusedLeadingIconColor = blue,
        unfocusedLabelColor = ContactSecondary, cursorColor = blue
    )
    Dialog(onDismissRequest = { if (!saving) onDismiss() },
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        Surface(
            modifier = Modifier.windowInsetsPadding(WindowInsets.safeDrawing)
                .padding(horizontal = 16.dp, vertical = 8.dp).widthIn(max = 420.dp).fillMaxWidth(),
            shape = RoundedCornerShape(20.dp), color = Color.White
        ) {
            Column(Modifier.padding(top = 6.dp, bottom = 10.dp)) {
                Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(start = 18.dp, end = 6.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Text(if (original == null) "Новый контакт" else "Изменить контакт",
                        style = title, modifier = Modifier.weight(1f))
                    if (original != null) {
                        IconButton(enabled = !saving, onClick = { confirmDelete = true }) {
                            Icon(Icons.Outlined.DeleteOutline, "Удалить контакт", tint = blue)
                        }
                    }
                }
                Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp, vertical = 6.dp)) {
                    TextField(name, { name = it; onInput() },
                        modifier = Modifier.fillMaxWidth().testTag("contact-name"),
                        enabled = !saving, singleLine = true, textStyle = inputStyle,
                        label = { Text("Имя") }, leadingIcon = { Icon(Icons.Outlined.Person, null) },
                        keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Words,
                            imeAction = ImeAction.Next),
                        shape = ContactFieldShape, colors = fieldColors)
                    Spacer(Modifier.height(10.dp))
                    TextField(addresses, { addresses = it; onInput() },
                        modifier = Modifier.fillMaxWidth().testTag("contact-addresses"),
                        enabled = !saving, maxLines = 5, textStyle = inputStyle,
                        label = { Text("Электронная почта") }, leadingIcon = { Icon(Icons.Outlined.Email, null) },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email),
                        shape = ContactFieldShape, colors = fieldColors)
                    Text(failure ?: "По одному адресу в строке",
                        modifier = Modifier.padding(start = 4.dp, top = 6.dp),
                        style = MaterialTheme.typography.bodySmall,
                        color = if (failure == null) ContactSecondary else MaterialTheme.colorScheme.error)
                }
                Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 2.dp),
                    horizontalArrangement = Arrangement.End, verticalAlignment = Alignment.CenterVertically) {
                    TextButton(onClick = onDismiss, enabled = !saving) { Text("Отмена") }
                    Spacer(Modifier.width(8.dp))
                    Button(onClick = { onSave(name, addresses) }, enabled = !saving,
                        shape = ContactFieldShape,
                        colors = ButtonDefaults.buttonColors(containerColor = blue, contentColor = Color.White)) {
                        Text("Сохранить")
                    }
                }
            }
        }
        if (confirmDelete && original != null) {
            AlertDialog(onDismissRequest = { confirmDelete = false }, containerColor = Color.White,
                shape = RoundedCornerShape(20.dp),
                title = { Text("Удалить контакт?", style = title) },
                text = { Text(original.name + "\n" + original.emails.joinToString("\n"),
                    modifier = Modifier.verticalScroll(rememberScrollState()), style = inputStyle) },
                confirmButton = {
                    TextButton(enabled = !saving, onClick = {
                        if (confirmDelete) { confirmDelete = false; onDelete() }
                    }) { Text("Удалить", color = MaterialTheme.colorScheme.error) }
                },
                dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text("Оставить") } })
        }
    }
}

@Composable
private fun ContactSearch(query: String, onChange: (String) -> Unit, modifier: Modifier) {
    val blue = MaterialTheme.colorScheme.primary
    val focus = LocalFocusManager.current
    val style = MaterialTheme.typography.bodyMedium.copy(fontSize = 15.sp, lineHeight = 20.sp,
        color = MaterialTheme.colorScheme.onSurface)
    BasicTextField(query, onChange, singleLine = true, textStyle = style, cursorBrush = SolidColor(blue),
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
        keyboardActions = KeyboardActions(onSearch = { focus.clearFocus() }),
        modifier = modifier.fillMaxWidth().testTag("contact-search").semantics { contentDescription = "Поиск контактов" },
        decorationBox = { input ->
            Row(Modifier.fillMaxWidth().background(ContactFieldColor, ContactFieldShape)
                .heightIn(min = 44.dp).padding(start = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Outlined.Search, null, Modifier.size(21.dp), tint = ContactSecondary)
                Box(Modifier.weight(1f).padding(horizontal = 8.dp, vertical = 8.dp)) {
                    if (query.isEmpty()) Text("Поиск контактов", style = style, color = ContactSecondary)
                    input()
                }
                if (query.isNotEmpty()) IconButton(onClick = { onChange("") }) {
                    Icon(Icons.Outlined.Close, "Очистить поиск", Modifier.size(20.dp), tint = blue)
                }
            }
        })
}

@Composable
private fun ContactRow(contact: MailContact, onEdit: () -> Unit, onChoose: () -> Unit) {
    val blue = MaterialTheme.colorScheme.primary
    Row(Modifier.fillMaxWidth().padding(end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Row(Modifier.weight(1f).clickable(onClick = onChoose).heightIn(min = 64.dp)
            .padding(start = 16.dp, top = 8.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(38.dp).background(Color(0xFFE7F1FF), CircleShape), contentAlignment = Alignment.Center) {
                Text(contact.name.take(1).uppercase(), fontSize = 17.sp, fontWeight = FontWeight.Medium,
                    color = Color(0xFF1864C4), maxLines = 1)
            }
            Column(Modifier.weight(1f).padding(start = 12.dp)) {
                Text(contact.name, fontSize = 16.sp, lineHeight = 21.sp, fontWeight = FontWeight.Medium,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(contact.emails.firstOrNull().orEmpty(), fontSize = 14.sp, lineHeight = 19.sp,
                    color = ContactSecondary, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
            if (contact.emails.size > 1) Text("+${contact.emails.size - 1}", Modifier.padding(start = 4.dp),
                color = ContactSecondary, style = MaterialTheme.typography.labelMedium)
        }
        IconButton(onClick = onEdit) {
            Icon(Icons.Outlined.Edit, "Изменить контакт ${contact.name}", Modifier.size(20.dp), tint = blue)
        }
    }
    HorizontalDivider(Modifier.padding(start = 66.dp), thickness = 0.5.dp, color = Color(0xFFE3E7ED))
}
