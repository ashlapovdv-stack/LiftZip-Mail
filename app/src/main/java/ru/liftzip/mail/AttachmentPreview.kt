@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
package ru.liftzip.mail

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.OpenInNew
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private data class RenderedImage(val bitmap: Bitmap? = null, val error: String? = null)

private fun renderImage(context: Context, file: OpenedAttachment): RenderedImage {
    val uri=Uri.parse(file.uri)
    val bounds=BitmapFactory.Options().apply{inJustDecodeBounds=true}
    context.contentResolver.openInputStream(uri)?.use{BitmapFactory.decodeStream(it,null,bounds)}
    check(bounds.outWidth>0 && bounds.outHeight>0){"Этот формат изображения не поддерживается встроенным просмотром."}
    var sample=1
    while(bounds.outWidth.toLong()*bounds.outHeight/(sample.toLong()*sample)>4_000_000L || maxOf(bounds.outWidth,bounds.outHeight)/sample>4096)sample*=2
    val options=BitmapFactory.Options().apply{inSampleSize=sample}
    val bitmap=context.contentResolver.openInputStream(uri)?.use{BitmapFactory.decodeStream(it,null,options)}?:error("Не удалось открыть изображение.")
    return RenderedImage(bitmap)
}

@Composable
fun AttachmentPreviewScreen(file: OpenedAttachment, onBack: () -> Unit, onExternal: () -> Unit) {
    key(file.uri) {
        val pages = if (file.mime == "application/pdf") rememberLazyListState() else null
        Scaffold(topBar = {
            TopAppBar(
                title = { Text(file.name, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                navigationIcon = {
                    IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Outlined.ArrowBack, "Назад к письму") }
                },
                actions = {
                    if (pages != null) PdfPageCounter(pages)
                    IconButton(onClick = onExternal) {
                        Icon(Icons.AutoMirrored.Outlined.OpenInNew, "Открыть в другом приложении")
                    }
                }
            )
        }) { padding ->
            Box(Modifier.padding(padding).fillMaxSize().background(Color(0xFF252825)).clipToBounds(),
                contentAlignment = Alignment.Center) {
                if (pages != null) PdfPreview(file.uri, pages, onExternal)
                else ImagePreview(file, onExternal)
            }
        }
    }
}

@Composable
internal fun PreviewError(message: String, onExternal: () -> Unit) {
    Column(Modifier.padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Text(message, color = Color.White)
        Spacer(Modifier.height(20.dp))
        Button(onClick = onExternal) { Text("Открыть в другом приложении") }
    }
}

@Composable
private fun ImagePreview(file: OpenedAttachment, onExternal: () -> Unit) {
    val context = LocalContext.current
    val rendered by produceState<RenderedImage?>(null, file.uri) {
        value = withContext(Dispatchers.IO) {
            try { renderImage(context, file) }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { RenderedImage(error = e.message ?: "Не удалось открыть файл.") }
        }
    }
    val item = rendered
    when {
        item == null -> CircularProgressIndicator()
        item.bitmap == null -> PreviewError(item.error.orEmpty(), onExternal)
        else -> {
            var zoom by remember { mutableFloatStateOf(1f) }
            var x by remember { mutableFloatStateOf(0f) }
            var y by remember { mutableFloatStateOf(0f) }
            Image(item.bitmap.asImageBitmap(), file.name, contentScale = ContentScale.Fit,
                modifier = Modifier.fillMaxSize()
                    .pointerInput(file.uri) {
                        detectTransformGestures { _, pan, scale, _ ->
                            zoom = (zoom * scale).coerceIn(1f, 5f)
                            val maxX = size.width * (zoom - 1) / 2
                            val maxY = size.height * (zoom - 1) / 2
                            x = (x + pan.x).coerceIn(-maxX, maxX)
                            y = (y + pan.y).coerceIn(-maxY, maxY)
                        }
                    }
                    .graphicsLayer(scaleX = zoom, scaleY = zoom, translationX = x, translationY = y))
        }
    }
}
