@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
package ru.liftzip.mail

import android.content.SharedPreferences
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.BiasAlignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

val LocalMailStyle=staticCompositionLocalOf{MailStyle.STANDARD}
internal val LocalMailLayout = staticCompositionLocalOf { MailLayout.BY_DATE }
object AppearancePreferences {
    private const val LAYOUT = "mail-layout"
    fun readLayout(prefs: SharedPreferences) = MailLayout.fromKey(prefs.getString(LAYOUT, null))
    fun writeLayout(prefs: SharedPreferences, layout: MailLayout) {
        prefs.edit().putString(LAYOUT, layout.key).apply()
    }
    fun read(prefs: SharedPreferences)=MailStyle.fromKey(prefs.getString("mail-style",null))
    fun write(prefs: SharedPreferences,style: MailStyle){prefs.edit().putString("mail-style",style.key).apply()}
}
val MailStyle.artwork: Int get()=when(this) {
    MailStyle.COZY->R.drawable.header_cozy
    MailStyle.FOREST->R.drawable.header_forest
    MailStyle.FROST->R.drawable.header_frost
    MailStyle.EMERALD->R.drawable.header_emerald
    MailStyle.MEADOW->R.drawable.header_meadow
    else->R.drawable.header_business
}
val MailStyle.accent: Color get()=palette.accent
val MailStyle.navAccent: Color get()=if(this==MailStyle.COZY)Color(0xFF356331)else accent

@Composable internal fun inboxListColor(): Color {
    val colors = MaterialTheme.colorScheme
    return if (LocalMailStyle.current == MailStyle.STANDARD) colors.surface else colors.surfaceContainer
}

// Contextual actions replace the toolbar's content, not its layout footprint.
internal val DecorativeHeaderHeight
    @Composable get() = maxOf(64.dp, (44f * LocalDensity.current.fontScale + 10f).dp)

@Composable internal fun MailboxHeading(title: String, account: String, total: Int?, unread: Int, decorative: Boolean) {
    val ink = if (decorative) Color(0xFF171D28) else MaterialTheme.colorScheme.onSurface
    val secondary = if (decorative) Color(0xFF394F67) else MaterialTheme.colorScheme.onSurfaceVariant
    Column {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(title, Modifier.weight(1f, fill = false), maxLines=1, overflow=TextOverflow.Ellipsis,
                color=ink, fontSize=21.sp, lineHeight=26.sp, fontWeight=FontWeight.SemiBold)
            if (unread > 0) {
                Spacer(Modifier.width(8.dp))
                val accent = if (decorative) LocalMailStyle.current.accent else MaterialTheme.colorScheme.primary
                Text(unread.toString(), Modifier.background(accent, CircleShape)
                    .clearAndSetSemantics { contentDescription = "Непрочитанных: $unread" }
                    .padding(horizontal=7.dp, vertical=1.dp),
                    color=if (decorative) Color.White else MaterialTheme.colorScheme.onPrimary,
                    fontWeight=FontWeight.SemiBold, fontSize=13.sp, lineHeight=18.sp, maxLines=1)
            }
        }
        Row(verticalAlignment=Alignment.CenterVertically) {
            Text(account,Modifier.weight(1f,fill=false),maxLines=1,overflow=TextOverflow.Ellipsis,
                color=secondary,fontSize=13.sp,lineHeight=18.sp)
            if(total!=null) {
                val unit = when {
                    total%100 in 11..14 -> "писем"
                    total%10==1 -> "письмо"
                    total%10 in 2..4 -> "письма"
                    else -> "писем"
                }
                Text("  ·  $total $unit", maxLines=1, color=secondary,fontSize=13.sp,lineHeight=18.sp)
            }
        }
    }
}

@Composable fun DecorativeHeader(title: String,account: String,onMenu: ()->Unit,total: Int?=null,unread: Int=0) {
    Box(Modifier.fillMaxWidth().height(DecorativeHeaderHeight)) {
        Row(Modifier.align(Alignment.CenterStart).padding(start=12.dp).fillMaxWidth(0.76f),verticalAlignment=Alignment.CenterVertically) {
            HeaderButton(onMenu){Icon(Icons.Outlined.Menu,"Выбрать ящик")}
            Spacer(Modifier.width(12.dp))
            MailboxHeading(title,account,total,unread,decorative=true)
        }
    }
}
@Composable private fun HeaderButton(onClick: ()->Unit,enabled: Boolean=true,content: @Composable ()->Unit) {
    Surface(shape=CircleShape,color=Color.White.copy(alpha=0.94f),contentColor=LocalMailStyle.current.accent) {
        IconButton(onClick=onClick,enabled=enabled,modifier=Modifier.size(44.dp),content=content)
    }
}

@Composable fun StyleChoice(style: MailStyle,selected: Boolean,onSelect: ()->Unit) {
    OutlinedCard(onClick=onSelect,modifier=Modifier.fillMaxWidth(),shape=RoundedCornerShape(18.dp),
        border=androidx.compose.foundation.BorderStroke(if(selected)2.dp else 1.dp,if(selected)MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant)) {
        if(style!=MailStyle.STANDARD)DecorativeArtwork(style,Modifier.fillMaxWidth().height(84.dp))
        Row(Modifier.fillMaxWidth().padding(horizontal=12.dp,vertical=8.dp),verticalAlignment=Alignment.CenterVertically) {
            RadioButton(selected,onClick=null)
            Column(Modifier.weight(1f).padding(start=8.dp)){Text(style.title,fontWeight=FontWeight.SemiBold);Text(style.detail,style=MaterialTheme.typography.bodySmall)}
        }
    }
}

// The desk and laptop sit below the artwork's vertical midpoint.
private val BusinessArtworkAlignment=BiasAlignment(horizontalBias=1f,verticalBias=0.42f)

@Composable internal fun DecorativeArtwork(style: MailStyle,modifier: Modifier=Modifier) {
    Image(painterResource(style.artwork),null,modifier.background(style.palette.header),
        contentScale=ContentScale.Crop,
        alignment=if(style==MailStyle.BUSINESS)BusinessArtworkAlignment else Alignment.CenterEnd)
}
