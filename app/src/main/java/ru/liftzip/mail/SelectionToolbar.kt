@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
package ru.liftzip.mail

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

internal data class SelectionAction(val label: String,val icon: ImageVector,val onClick: ()->Unit)

private val ActionSize = 48.dp
private val selectionBlue: Color
    @Composable get() = if (MaterialTheme.colorScheme.surface.luminance() > 0.45f)
        Color(0xFF1976E8) else Color(0xFF90CAFF)

// Never shrink a tap target to fit the selection count. The inbox and its pinned
// overlay use the same decision to keep the second row clear of the search field.
internal fun selectionActionsFitInline(width: Dp, actionCount: Int, fontScale: Float, count: Int): Boolean {
    val digits = count.toString().length.coerceAtLeast(2)
    val badge = (9f * digits * fontScale + 6f).dp
    return width >= ActionSize * (actionCount + 3) + badge
}

@Composable
internal fun MessageSelector(checked: Boolean, sender: String, onSelect: () -> Unit) {
    val blue = selectionBlue
    Box(Modifier.fillMaxSize().clip(CircleShape)
        .toggleable(value = checked, role = Role.Checkbox, onValueChange = { onSelect() })
        .semantics { contentDescription = "Письмо от $sender" },
        contentAlignment = Alignment.Center) {
        if (checked) {
            Box(Modifier.size(25.dp).background(blue, CircleShape), contentAlignment = Alignment.Center) {
                Icon(Icons.Rounded.Check, null, Modifier.size(19.dp),
                    tint = if (blue.luminance() > 0.45f) Color(0xFF123155) else Color.White)
            }
        } else {
            Box(Modifier.size(24.dp).border(1.6.dp,
                MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.56f), CircleShape))
        }
    }
}

@Composable
internal fun SelectionToolbar(style: MailStyle, count: Int, enabled: Boolean, actions: List<SelectionAction>,
    onClear: () -> Unit, onDelete: () -> Unit) {
    var menu by remember { mutableStateOf(false) }
    val blue = selectionBlue
    val buttonColors = IconButtonDefaults.iconButtonColors(contentColor = blue)
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val scale = LocalDensity.current.fontScale
        val inline = selectionActionsFitInline(maxWidth, actions.size, scale, count)
        val titleWidth = maxWidth - ActionSize * (3 + if (inline) actions.size else 0)
        val compact = titleWidth < ((87f + 10f * count.toString().length) * scale).dp
        val title = "Выбрано: $count"
        val shortcuts: @Composable () -> Unit = {
            actions.forEach { action ->
                IconButton(onClick = action.onClick, enabled = enabled, modifier = Modifier.size(ActionSize),
                    colors = buttonColors) { Icon(action.icon, action.label) }
            }
        }
        Column(Modifier.fillMaxWidth()) {
            val height = if (!inline) ActionSize else if (style == MailStyle.STANDARD) maxOf(64.dp, DecorativeHeaderHeight) else DecorativeHeaderHeight
            Row(Modifier.fillMaxWidth().heightIn(min = height), verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = onClear, enabled = enabled, colors = buttonColors, modifier = Modifier.size(ActionSize)) {
                    Icon(Icons.Outlined.Close, "Снять выделение")
                }
                Box(Modifier.weight(1f)) {
                    if (compact) {
                        Text(count.toString(), Modifier.semantics { contentDescription = title }
                            .background(blue.copy(alpha = 0.12f), CircleShape)
                            .widthIn(min = 24.dp).padding(horizontal = 3.dp, vertical = 2.dp),
                            textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                            color = blue, fontSize = 14.sp, lineHeight = 20.sp,
                            fontWeight = FontWeight.SemiBold, maxLines = 1)
                    } else {
                        Text(title, style = MaterialTheme.typography.titleMedium, maxLines = 1,
                            overflow = TextOverflow.Ellipsis, color = MaterialTheme.colorScheme.onSurface)
                    }
                }
                if (inline) shortcuts()
                IconButton(onClick = onDelete, enabled = enabled, colors = buttonColors, modifier = Modifier.size(ActionSize)) {
                    Icon(MailIcons.delete, "Удалить выбранные письма")
                }
                Box {
                    IconButton(onClick = { menu = true }, enabled = enabled, colors = buttonColors,
                        modifier = Modifier.size(ActionSize)) {
                        Icon(Icons.Outlined.MoreVert, "Действия с выбранными письмами")
                    }
                    DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                        actions.forEach { action ->
                            DropdownMenuItem(text = { Text(action.label) },
                                leadingIcon = { Icon(action.icon, null, tint = blue) }, enabled = enabled,
                                onClick = { menu = false; action.onClick() })
                        }
                    }
                }
            }
            if (!inline) FlowRow(Modifier.fillMaxWidth().padding(horizontal = 8.dp),
                horizontalArrangement = Arrangement.SpaceEvenly) { shortcuts() }
        }
    }
}
