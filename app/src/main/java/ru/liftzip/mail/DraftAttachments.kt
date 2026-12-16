package ru.liftzip.mail

import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.util.Size
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.Locale

internal fun draftFileSize(bytes: Long): String = when {
    bytes < 0 -> "Размер неизвестен"
    bytes == 0L -> "0 КБ"
    bytes < 1024 * 1024 -> "${(bytes + 1023) / 1024} КБ"
    else -> String.format(Locale.forLanguageTag("ru"), "%.1f МБ", bytes / 1048576.0)
}

internal fun draftFileCount(count: Int): String {
    val word = when {
        count % 100 in 11..14 -> "вложений"
        count % 10 == 1 -> "вложение"
        count % 10 in 2..4 -> "вложения"
        else -> "вложений"
    }
    return "$count $word"
}

@Composable
internal fun DraftAttachments(files: List<OutgoingFile>, enabled: Boolean,
                              onOpen: (OutgoingFile) -> Unit, onRemove: (OutgoingFile) -> Unit) {
    if (files.isEmpty()) return
    Column(Modifier.fillMaxWidth().testTag("draft-attachments").padding(top=8.dp)) {
        LazyRow(Modifier.fillMaxWidth(), contentPadding=PaddingValues(horizontal=16.dp),
            horizontalArrangement=Arrangement.spacedBy(8.dp)) {
            items(files, key={it.uri}) { file ->
                DraftTile(file, enabled, { onOpen(file) }, { onRemove(file) })
            }
        }
        val sum = if (files.all { it.size >= 0 }) "  " + draftFileSize(files.sumOf { it.size }) else ""
        Text(draftFileCount(files.size) + sum, Modifier.padding(start=16.dp, end=16.dp, top=8.dp, bottom=4.dp),
            color=Color(0xFF74777A), fontSize=13.sp, lineHeight=17.sp)
    }
}

@Composable
private fun DraftTile(file: OutgoingFile, enabled: Boolean, open: () -> Unit, remove: () -> Unit) {
    val resolver = LocalContext.current.contentResolver
    val isImage = AttachmentRules.isImage(file.name, file.mime)
    val bitmap by produceState<Bitmap?>(null, file) {
        if (!isImage || file.size > AttachmentRules.FILE_LIMIT) return@produceState
        value = withContext(Dispatchers.IO) {
            val uri = Uri.parse(file.uri)
            try {
                // Android's thumbnail API also handles the camera's EXIF orientation.
                val preview = if (Build.VERSION.SDK_INT >= 29) {
                    try { resolver.loadThumbnail(uri, Size(384, 384), null) }
                    catch (_: java.io.IOException) { null }
                } else null
                preview ?: decodeAttachmentThumbnail(resolver, uri)
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { null }
        }
    }
    val image = bitmap
    val height = 102.dp
    val width = if (image == null) 102.dp else height * (image.width.toFloat() / image.height).coerceIn(0.56f, 1.65f)
    Box(Modifier.size(width, height).clip(RoundedCornerShape(11.dp)).background(Color(0xFFEEF1F5))) {
        Box(Modifier.fillMaxSize().clickable(enabled=enabled, role=Role.Button, onClickLabel="Открыть", onClick=open)) {
            if (image != null) {
                Image(image.asImageBitmap(), file.name, Modifier.fillMaxSize().testTag("draft-photo"),
                    contentScale=ContentScale.Crop)
            } else {
                Column(Modifier.fillMaxWidth().align(Alignment.Center).padding(horizontal=6.dp),
                    horizontalAlignment=Alignment.CenterHorizontally) {
                    Text(AttachmentRules.format(file.name, file.mime), color=Color(0xFF356BA7),
                        style=MaterialTheme.typography.labelLarge)
                    Text(file.name, color=Color(0xFF344359), maxLines=2, overflow=TextOverflow.Ellipsis,
                        fontSize=12.sp, lineHeight=14.sp)
                }
            }
            if (file.size >= 0) Text(draftFileSize(file.size), fontSize=11.sp, lineHeight=14.sp,
                color=Color.White, maxLines=1, modifier=Modifier.align(Alignment.BottomStart)
                    .padding(4.dp).background(Color.Black.copy(alpha=0.56f), RoundedCornerShape(5.dp))
                    .padding(horizontal=4.dp, vertical=1.dp))
        }
        Box(Modifier.align(Alignment.TopEnd).size(34.dp)
            .clickable(enabled=enabled, role=Role.Button, onClick=remove).padding(top=4.dp, end=4.dp),
            contentAlignment=Alignment.TopEnd) {
            Icon(Icons.Filled.Close, "Удалить ${file.name}", tint=Color.White,
                modifier=Modifier.size(21.dp).background(Color(0xFFE70038), CircleShape).padding(2.dp))
        }
    }
}
