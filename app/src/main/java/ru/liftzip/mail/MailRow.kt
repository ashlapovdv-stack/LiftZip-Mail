@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
package ru.liftzip.mail

import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AttachFile
import androidx.compose.material.icons.outlined.Star
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Composable private fun MailboxLabel(account: MailAccount, compact: Boolean) {
    val color = accountColor(account)
    Text(account.name, Modifier.testTag("mail-row-account")
        .widthIn(max = if (compact) 54.dp else 120.dp)
        .background(color.background, RoundedCornerShape(6.dp)).padding(horizontal = 5.dp, vertical = 1.dp),
        maxLines = 1, overflow = TextOverflow.Ellipsis, fontSize = 11.sp, lineHeight = 15.sp,
        fontWeight = FontWeight.Medium, color = color.foreground)
}

@Composable internal fun ResponseMark(reply: Boolean, words: Boolean, dark: Boolean) {
    val tint = if (reply) {
        if (dark) Color(0xFF92CBFF) else MailIcons.blue
    } else {
        if (dark) Color(0xFFD8B6FF) else MailIcons.violet
    }
    val verb = if (reply) "Ответили" else "Переслали"
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(3.dp)) {
        Icon(if (reply) MailIcons.reply else MailIcons.forward, if (words) null else verb,
            Modifier.size(if (words) 17.dp else 21.dp), tint = tint)
        if (words) Text(if (reply) "Вы ответили" else "Вы переслали", fontSize = 12.sp,
            fontWeight = FontWeight.Medium, lineHeight = 17.sp, color = tint)
    }
}

@Composable internal fun MailRow(
    m: MailItem, account: MailAccount?, onOpen: ()->Unit, onSelect: (() -> Unit)?,
    selectionMode: Boolean, checked: Boolean, onStar: ()->Unit, busy: Boolean,
    contactPhotos: ContactPhotoCache?, last: Boolean = false, folderLabel: String? = null
) {
    val compact = LocalMailLayout.current == MailLayout.BY_DATE
    val rowPadding = 11.dp
    val labelHeight = 18.dp
    val actionSize = 48.dp
    val colors = MaterialTheme.colorScheme
    val canvas = inboxListColor()
    val background = if (checked) colors.primaryContainer else canvas
    val dark = background.luminance() < 0.45f
    val ink = if (checked) colors.onPrimaryContainer else colors.onSurface
    val secondary = lerp(if (checked) ink else colors.onSurfaceVariant, background, 0.12f)
    val blue = if (dark) Color(0xFF92CBFF) else MailIcons.blue
    val date = remember(m.date, System.currentTimeMillis() / 60_000L) { displayDate(m.date) }
    val sender = remember(m.sender, m.senderEmail) {
        HeaderText.displayName(m.sender).trim().ifBlank { m.senderEmail.ifBlank { "Неизвестный отправитель" } }
    }
    val preview = remember(m.body, m.attachments, m.outgoing, m.contentCached, m.cacheBytes) {
        MailContent.listPreview(m)
    }
    val weight = if (m.unread) FontWeight.SemiBold else FontWeight.Normal

    Column(Modifier.fillMaxWidth().background(background).testTag("mail-row:${m.id}")
        .combinedClickable(onClick = onOpen, onLongClick = onSelect, onLongClickLabel = "Выделить письмо")
        .semantics { stateDescription = if (m.unread) "Не прочитано" else "Прочитано"; selected = checked }) {
        Box(Modifier.fillMaxWidth()) {
            Row(Modifier.fillMaxWidth().padding(start = if (compact) 8.dp else 16.dp, end = 12.dp, top = rowPadding, bottom = rowPadding),
                verticalAlignment = Alignment.CenterVertically) {
                if (compact) {
                    Column(Modifier.width(54.dp), horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Box(Modifier.size(46.dp), contentAlignment = Alignment.Center) {
                            if (selectionMode) MessageSelector(checked, sender) { onSelect?.invoke() }
                            else SenderAvatar(sender, m.senderEmail, background, contactPhotos)
                        }
                        if (account != null) MailboxLabel(account, true)
                    }
                    Spacer(Modifier.width(12.dp))
                }
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                            if (m.unread) Box(Modifier.offset(x = (-11).dp).size(8.dp)
                                .background(blue, CircleShape).testTag("unread-message-dot"))
                            Text(sender, Modifier.fillMaxWidth().testTag("mail-row-sender"), maxLines = 1,
                                overflow = TextOverflow.Ellipsis, fontWeight = weight, fontSize = 16.sp,
                                lineHeight = 21.sp, color = ink)
                        }
                        if (compact && m.answered) ResponseMark(reply = true, words = false, dark = dark)
                        if (compact && m.forwarded) ResponseMark(reply = false, words = false, dark = dark)
                        Text(date, Modifier.padding(start = 6.dp).testTag("mail-row-date"), fontSize = 12.sp,
                            lineHeight = 17.sp, color = if (m.unread) blue else secondary, maxLines = 1)
                    }
                    Text(m.subject.ifBlank { "Без темы" }, Modifier.fillMaxWidth().testTag("mail-row-subject"),
                        maxLines = 1, overflow = TextOverflow.Ellipsis, fontWeight = weight,
                        fontSize = 16.sp, lineHeight = 21.sp, color = ink)
                    Row(Modifier.fillMaxWidth().padding(end = if (compact) 36.dp else 0.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Text(preview.text, Modifier.weight(1f).testTag("mail-row-preview"), maxLines = 1,
                            overflow = TextOverflow.Ellipsis, fontSize = 13.5.sp, lineHeight = 19.sp, color = secondary)
                        if (compact && folderLabel != null) Text(folderLabel, Modifier.widthIn(max = 90.dp).padding(start = 4.dp),
                            maxLines = 1, overflow = TextOverflow.Ellipsis, fontSize = 11.sp, color = secondary)
                        if (preview.hasFiles) {
                            Spacer(Modifier.width(4.dp))
                            // Keep the paperclip centred on the original preview line.
                            Icon(Icons.Outlined.AttachFile, "Есть вложения",
                                Modifier.width(if (compact) 20.dp else 24.dp).height(16.dp)
                                    .requiredSize(20.dp).rotate(45f),
                                tint = secondary)
                        }
                    }
                    if (!compact) {
                        FlowRow(Modifier.fillMaxWidth().padding(end = 36.dp, top = 2.dp).heightIn(min = labelHeight),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            if (account != null) MailboxLabel(account, false)
                            if (m.answered) ResponseMark(reply = true, words = true, dark = dark)
                            if (m.forwarded) ResponseMark(reply = false, words = true, dark = dark)
                            if (folderLabel != null) Text(folderLabel, fontSize = 12.sp, lineHeight = 17.sp, color = secondary)
                        }
                    }
                    if (m.delivery == "uncertain") Text("Результат отправки неизвестен", Modifier.padding(end = 36.dp),
                        color = colors.error, style = MaterialTheme.typography.labelSmall)
                }
            }
            // In the label layout the selector uses the star's slot; selection never reflows text.
            Box(Modifier.align(Alignment.BottomEnd).size(actionSize), contentAlignment = Alignment.Center) {
                if (selectionMode) {
                    if (!compact) MessageSelector(checked, sender) { onSelect?.invoke() }
                } else IconButton(onClick = onStar, enabled = !busy) {
                    // Align the glyph with the mailbox line, keeping the full touch target in the row.
                    val starOffset = if (compact) 0.dp else actionSize / 2 - rowPadding - labelHeight / 2
                    Icon(if (m.starred) Icons.Outlined.Star else MailIcons.star,
                        if (m.starred) "Убрать из избранного" else "В избранное", Modifier.offset(y = starOffset).size(21.dp),
                        tint = if (m.starred) MailIcons.gold else if (dark) Color(0xFFADBFDA) else Color(0xFF7089A7))
                }
            }
        }
        HorizontalDivider(Modifier.padding(start = if (compact) 74.dp else 16.dp, end = 12.dp),
            color = if (last) Color.Transparent else lerp(colors.outlineVariant, canvas, 0.55f))
    }
}
