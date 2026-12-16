package ru.liftzip.mail

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Composable internal fun ReaderAccount(account: MailAccount?, m: MailItem) {
    if (account == null) {
        Text("Письмо", style = MaterialTheme.typography.titleMedium)
        return
    }
    val color = accountColor(account)
    if (LocalMailLayout.current == MailLayout.BY_DATE) {
        Row(Modifier.testTag("reader-account").background(color.background, RoundedCornerShape(11.dp))
            .padding(vertical = 5.dp, horizontal = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Outlined.MailOutline, null, Modifier.size(18.dp), tint = color.foreground)
            Spacer(Modifier.width(6.dp))
            Text(account.name, maxLines = 1, overflow = TextOverflow.Ellipsis, color = color.foreground,
                fontSize = 16.sp, lineHeight = 21.sp, fontWeight = FontWeight.SemiBold)
        }
    } else {
        Row(Modifier.testTag("reader-account"), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(4.dp, 34.dp).background(lerp(color.background, color.foreground, 0.38f), CircleShape))
            Spacer(Modifier.width(9.dp))
            Column {
                Text(account.name, fontSize = 17.sp, lineHeight = 21.sp, fontWeight = FontWeight.SemiBold,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(FolderRules.searchLabel(m, emptyList()), color = Color(0xFF536882), fontSize = 12.sp,
                    lineHeight = 16.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

@Composable private fun ResponseButton(
    reply: Boolean, filled: Boolean, stacked: Boolean, enabled: Boolean, onClick: () -> Unit, modifier: Modifier
) {
    val ink = if (reply) MailIcons.blue else MailIcons.violet
    val background = when {
        !filled -> Color.White
        reply -> ink
        else -> Color(0xFFF0EBFF)
    }
    val foreground = if (filled && reply) Color.White else ink
    val label = if (reply) "Ответить" else "Переслать"
    val icon = if (reply) MailIcons.reply else MailIcons.forward
    Surface(onClick = onClick, enabled = enabled,
        modifier = modifier.heightIn(min = 48.dp).semantics { contentDescription = if (reply) "Ответить на письмо" else "Переслать письмо" },
        shape = RoundedCornerShape(15.dp), color = if (enabled) background else Color(0xFFEAF0F6),
        contentColor = if (enabled) foreground else Color(0xFF607089)) {
        val title: @Composable () -> Unit = {
            Text(label, fontWeight = FontWeight.Medium, fontSize = 14.sp, lineHeight = 18.sp,
                letterSpacing = 0.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (stacked) Column(Modifier.padding(vertical = 5.dp), horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center) {
            Icon(icon, null, Modifier.size(21.dp))
            title()
        } else Row(Modifier.padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally)) {
            Icon(icon, null, Modifier.size(22.dp))
            title()
        }
    }
}

@Composable private fun ReaderTool(
    icon: ImageVector, label: String, onClick: () -> Unit, filled: Boolean, modifier: Modifier = Modifier
) {
    IconButton(onClick = onClick, modifier = modifier.size(48.dp)
        .background(if (filled) Color(0xFFECF4FF) else Color.White, RoundedCornerShape(15.dp))) {
        Icon(icon, label, Modifier.size(21.dp), tint = MailIcons.blue)
    }
}

@Composable internal fun ReaderActions(
    canReply: Boolean, enabled: Boolean, onReply: () -> Unit, onForward: () -> Unit,
    originalScale: Boolean, onToggleScale: (() -> Unit)?, imagesVisible: Boolean,
    onToggleImages: (() -> Unit)?, modifier: Modifier = Modifier
) {
    val filled = LocalMailLayout.current == MailLayout.BY_DATE
    Column(modifier.fillMaxWidth().background(Color.White).testTag("reader-actions")) {
        HorizontalDivider(color = Color(0xFFE1EAF4))
        BoxWithConstraints(Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 10.dp)) {
            val scale = LocalDensity.current.fontScale
            val tools = (if (onToggleScale == null) 0 else 1) + (if (onToggleImages == null) 0 else 1)
            val actionSpace = (maxWidth - 54.dp * tools - if (canReply) 6.dp else 0.dp) / (if (canReply) 2 else 1)
            val stacked = actionSpace < (76f * scale + 34f).dp
            val toolsBelow = tools > 0 && actionSpace < (76f * scale).dp
            val controls: @Composable RowScope.() -> Unit = {
                if (onToggleScale != null) ReaderTool(if (originalScale) Icons.Outlined.FitScreen else MailIcons.scale,
                    if (originalScale) "Подогнать HTML по ширине" else "Оригинальный масштаб HTML",
                    onToggleScale, filled, Modifier.semantics { stateDescription = if (originalScale) "100%" else "По ширине" })
                if (onToggleImages != null) ReaderImageAction(imagesVisible, onToggleImages, filled)
            }
            Column {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    ResponseButton(false, filled, stacked, enabled, onForward, Modifier.weight(1.08f))
                    if (canReply) {
                        if (!filled) VerticalDivider(Modifier.height(26.dp), color = Color(0xFFDEE6EF))
                        ResponseButton(true, filled, stacked, enabled, onReply, Modifier.weight(1f))
                    }
                    if (!toolsBelow) controls()
                }
                if (toolsBelow) Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center, content = controls)
            }
        }
    }
}

@Composable internal fun ReaderImageAction(visible: Boolean, toggle: () -> Unit, filled: Boolean) {
    ReaderTool(if (visible) Icons.Outlined.HideImage else Icons.Outlined.Image,
        if (visible) "Скрыть внешние изображения" else "Показать изображения", toggle, filled)
}
