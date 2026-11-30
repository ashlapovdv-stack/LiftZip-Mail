@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class, androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
package ru.liftzip.mail

import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

internal data class SelectionAction(val label: String,val icon: ImageVector,val onClick: ()->Unit)

// Reserve the title, close, delete and overflow before placing the other actions.
internal fun selectionActionsFitInline(width: Dp,actionCount: Int,fontScale: Float)=
    width>=48.dp*(actionCount+3)+(168f*fontScale).dp

@Composable internal fun SelectionToolbar(style: MailStyle,count: Int,enabled: Boolean,actions: List<SelectionAction>,onClear: ()->Unit,onDelete: ()->Unit) {
    var menu by remember{mutableStateOf(false)}
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val fontScale=LocalDensity.current.fontScale
        val inline=selectionActionsFitInline(maxWidth,actions.size,fontScale)
        val compactTitle=maxWidth<144.dp+(144f*fontScale).dp
        val shortcuts: @Composable ()->Unit = {
            actions.forEach{action->
                IconButton(onClick=action.onClick,enabled=enabled,modifier=Modifier.size(48.dp),
                    colors=IconButtonDefaults.iconButtonColors(contentColor=MaterialTheme.colorScheme.onSurfaceVariant)) {
                    Icon(action.icon,action.label)
                }
            }
        }
        Column(Modifier.fillMaxWidth()) {
            TopAppBar(modifier=Modifier.height(if(inline && style!=MailStyle.STANDARD)DecorativeHeaderHeight else 64.dp),
                windowInsets=WindowInsets(0,0,0,0),
                title={Text(if(compactTitle)count.toString()else "Выбрано: $count",
                    modifier=if(compactTitle)Modifier.semantics{contentDescription="Выбрано: $count"}else Modifier,
                    maxLines=1,overflow=TextOverflow.Ellipsis)},
                navigationIcon={IconButton(onClick=onClear,enabled=enabled){Icon(Icons.Outlined.Close,"Снять выделение")}},
                actions={
                    if(inline)shortcuts()
                    IconButton(onClick=onDelete,enabled=enabled){Icon(Icons.Outlined.DeleteOutline,"Удалить выбранные письма")}
                    Box {
                        IconButton(onClick={menu=true},enabled=enabled){Icon(Icons.Outlined.MoreVert,"Действия с выбранными письмами")}
                        DropdownMenu(expanded=menu,onDismissRequest={menu=false}) {
                            actions.forEach{action->
                                DropdownMenuItem(text={Text(action.label)},leadingIcon={Icon(action.icon,null)},enabled=enabled,
                                    onClick={menu=false;action.onClick()})
                            }
                        }
                    }
                })
            if(!inline)FlowRow(Modifier.fillMaxWidth().padding(horizontal=8.dp),horizontalArrangement=Arrangement.SpaceEvenly) {
                shortcuts()
            }
        }
    }
}
