package ru.liftzip.mail

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp

@Composable fun HistoryScreen(
    s: UiState,
    onBack: () -> Unit,
    onStart: (List<String>) -> Unit,
    onPause: () -> Unit,
    onRetry: () -> Unit,
    onMobile: (Boolean) -> Unit
) {
    val archive = s.archive
    val available = s.accounts.filter { it.enabled }.map { it.id }
    var chosen by rememberSaveable(archive.selected, available) {
        mutableStateOf(ArrayList(if (archive.selected.isEmpty() && !archive.enabled && !archive.paused) available
            else available.filter { it in archive.selected }))
    }
    val active = archive.enabled && !archive.paused
    val editSelection = !active && !s.busy
    val selected = if (active) available.filter { it in archive.selected } else available.filter { it in chosen }
    val counts = selected.mapNotNull { archive.accounts[it] }
    val countKnown = selected.isNotEmpty() && counts.size == selected.size && counts.all { it.countKnown }
    val ready = countKnown && counts.all { it.ready }
    val hasErrors = selected.any { !archive.errors[it].isNullOrBlank() || (archive.accounts[it]?.failed ?: 0) > 0 }
    val status = when {
        archive.paused -> "Загрузка приостановлена"
        !active -> "Выберите ящики для загрузки"
        selected.isEmpty() -> "Выбранные ящики отключены"
        hasErrors -> "Часть писем ожидает повторной попытки"
        ready -> "История загружена"
        !archive.networkAllowed -> if (archive.mobile) "Ожидание подключения к интернету" else "Ожидание Wi-Fi"
        archive.running && !countKnown -> "Получаем список писем"
        archive.running -> "Сохраняем тексты писем"
        else -> "В очереди на фоновую загрузку"
    }
    SettingsPage("Загрузка истории", onBack) {
        Text("Все папки выбранных ящиков будут доступны для поиска и чтения без интернета. Вложения скачиваются при открытии.",
            style=MaterialTheme.typography.bodyMedium)
        Text(status, style=MaterialTheme.typography.titleMedium)
        if (selected.isNotEmpty()) {
            Text("Всего по выбранным ящикам", style=MaterialTheme.typography.labelLarge)
            HistoryProgress(counts.sumOf { it.saved.toLong() }, counts.sumOf { it.total.toLong() }, countKnown, ready)
        }
        if (active) {
            OutlinedButton(onClick=onPause, enabled=!s.busy, modifier=Modifier.fillMaxWidth()) { Text("Приостановить") }
        } else {
            Button(onClick={onStart(selected)}, enabled=selected.isNotEmpty() && !s.busy, modifier=Modifier.fillMaxWidth()) {
                Text(if (archive.paused) "Продолжить" else "Начать")
            }
        }
        if (hasErrors && active) {
            Button(onClick=onRetry, enabled=!s.busy, modifier=Modifier.fillMaxWidth()) { Text("Повторить попытку") }
        }
        ListItem(headlineContent={Text("Загружать историю по мобильной сети")},
            supportingContent={Text(if (archive.mobile) "Разрешены Wi-Fi и мобильная сеть" else "Только по Wi-Fi")},
            trailingContent={Switch(checked=archive.mobile,onCheckedChange=null)},
            modifier=Modifier.fillMaxWidth().toggleable(value=archive.mobile,enabled=!s.busy,role=Role.Switch,onValueChange=onMobile))
        HorizontalDivider()
        Text("Почтовые ящики", style=MaterialTheme.typography.titleMedium)
        if (active) Text("Приостановите загрузку, чтобы изменить выбор ящиков.",style=MaterialTheme.typography.bodySmall)
        s.accounts.forEach { account ->
            key(account.id) {
                val checked = account.id in selected
                val progress = archive.accounts[account.id]
                Row(Modifier.fillMaxWidth().testTag("history-account:${account.id}")
                    .toggleable(value=checked,enabled=editSelection && account.enabled,role=Role.Checkbox) { value ->
                        chosen = ArrayList(if (value) chosen + account.id else chosen - account.id)
                    }.padding(vertical=6.dp), verticalAlignment=Alignment.CenterVertically) {
                    Checkbox(checked=checked,onCheckedChange=null,enabled=editSelection && account.enabled)
                    Column(Modifier.weight(1f).padding(start=12.dp)) {
                        Text(account.name,style=MaterialTheme.typography.titleSmall)
                        if (account.email != account.name) Text(account.email,style=MaterialTheme.typography.bodySmall)
                    }
                }
                when {
                    !account.enabled -> Text("Ящик отключён",style=MaterialTheme.typography.bodySmall)
                    progress != null -> HistoryProgress(progress.saved.toLong(),progress.total.toLong(),progress.countKnown,progress.ready)
                    checked && active -> Text("Ожидает списка писем",style=MaterialTheme.typography.bodySmall)
                }
                if (checked) {
                    listOfNotNull(archive.errors[account.id], progress?.error).filter { it.isNotBlank() }.distinct().forEach {
                        Text(it,style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.error)
                    }
                }
                HorizontalDivider()
            }
        }
    }
}

@Composable private fun HistoryProgress(saved: Long,total: Long,countKnown: Boolean,ready: Boolean) {
    if (countKnown) {
        val percent = if (total > 0) (saved * 100 / total).coerceIn(0,100).toInt() else if (ready) 100 else 0
        Text("$saved из $total писем · $percent%",style=MaterialTheme.typography.bodyMedium)
        LinearProgressIndicator(progress={percent / 100f},modifier=Modifier.fillMaxWidth())
    } else {
        Text("Сохранено писем: $saved · общее число пока неизвестно",style=MaterialTheme.typography.bodySmall)
    }
}
