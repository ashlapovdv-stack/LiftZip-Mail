package ru.liftzip.mail

import android.graphics.Bitmap
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

/** The renderer and its file descriptor live exactly as long as this preview. */
private class PdfPages(private val renderer: PdfRenderer, private val worker: CoroutineDispatcher) {
    val count = renderer.pageCount.also { check(it > 0) }
    val firstAspect = renderer.openPage(0).use { it.aspect() }

    private fun PdfRenderer.Page.aspect(): Float {
        check(width > 0 && height > 0)
        return width.toFloat() / height
    }

    suspend fun render(index: Int) = withContext(worker) {
        renderer.openPage(index).use { page ->
            val aspect = page.aspect()
            val scale = minOf(2048f / page.width, 2048f / page.height, 3f)
            val bitmap = Bitmap.createBitmap(
                (page.width * scale).roundToInt().coerceAtLeast(1),
                (page.height * scale).roundToInt().coerceAtLeast(1),
                Bitmap.Config.ARGB_8888
            )
            bitmap.eraseColor(android.graphics.Color.WHITE)
            page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
            aspect to bitmap.asImageBitmap()
        }
    }
}

@Composable
internal fun PdfPageCounter(list: LazyListState) {
    val label by remember(list) {
        derivedStateOf {
            val layout = list.layoutInfo
            val count = layout.totalItemsCount
            if (count < 2) return@derivedStateOf null
            val current = when {
                !list.canScrollBackward -> 1
                !list.canScrollForward -> count
                else -> {
                    val middle = (layout.viewportStartOffset + layout.viewportEndOffset) / 2
                    val atCenter = layout.visibleItemsInfo.lastOrNull { it.offset <= middle }
                    (atCenter?.index ?: list.firstVisibleItemIndex) + 1
                }
            }
            "$current / $count"
        }
    }
    label?.let { Text(it, Modifier.padding(horizontal = 8.dp), style = MaterialTheme.typography.labelLarge) }
}

@Composable
internal fun PdfPreview(uri: String, list: LazyListState, onExternal: () -> Unit) {
    val resolver = LocalContext.current.contentResolver
    val document by produceState<Result<PdfPages>?>(null, uri) {
        // Older Android versions permit one open page. Queue open, render and close
        // on the same serial dispatcher, including cancellation during a render.
        val worker = Dispatchers.IO.limitedParallelism(1)
        try {
            withContext(worker) {
                val fd = checkNotNull(resolver.openFileDescriptor(Uri.parse(uri), "r"))
                fd.use {
                    PdfRenderer(it).use { renderer ->
                        value = Result.success(PdfPages(renderer, worker))
                        awaitCancellation()
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            value = Result.failure(e)
        }
    }
    val result = document
    if (result == null) {
        CircularProgressIndicator()
        return
    }
    val pages = result.getOrNull()
    if (pages == null) {
        PreviewError("Не удалось открыть PDF.", onExternal)
        return
    }

    var zoom by rememberSaveable { mutableFloatStateOf(1f) }
    var left by rememberSaveable { mutableFloatStateOf(0f) }
    LazyColumn(
        state = list,
        verticalArrangement = Arrangement.spacedBy(6.dp),
        modifier = Modifier.fillMaxSize().testTag("pdf-document").pointerInput(list) {
            awaitEachGesture {
                awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                var anchorPage: Int? = null
                var anchorY = 0f
                do {
                    val event = awaitPointerEvent(PointerEventPass.Initial)
                    val fingers = event.changes.count { it.pressed && it.previousPressed }
                    if (fingers >= 2) {
                        val before = event.calculateCentroid(useCurrent = false)
                        val after = event.calculateCentroid()
                        // Keep the PDF point under the fingers even when several events
                        // arrive between two layout passes or the top sheet scrolls away.
                        if (anchorPage == null) {
                            val page = list.layoutInfo.visibleItemsInfo.lastOrNull { it.offset <= before.y }
                            if (page != null) {
                                anchorPage = page.index
                                anchorY = (before.y - page.offset) / zoom
                            }
                        }
                        val next = (zoom * event.calculateZoom()).coerceIn(1f, 5f)
                        left = ((left + before.x / size.width) * (next / zoom) - after.x / size.width)
                            .coerceIn(0f, next - 1f)
                        zoom = next
                        anchorPage?.let { list.requestScrollToItem(it, (anchorY * next - after.y).roundToInt()) }
                        event.changes.forEach { it.consume() }
                    } else {
                        anchorPage = null
                        // Leave one-finger vertical drag and fling to LazyColumn, even when zoomed.
                        if (zoom > 1f) left = (left - event.calculatePan().x / size.width).coerceIn(0f, zoom - 1f)
                    }
                } while (event.changes.any { it.pressed })
            }
        }
    ) {
        items(pages.count, key = { it }) { index ->
            PdfSheet(pages, index, zoom, left)
        }
    }
}

@Composable
private fun PdfSheet(pages: PdfPages, index: Int, zoom: Float, left: Float) {
    // Keep only the sheet's geometry when it leaves the lazy list, never the bitmap.
    var aspect by rememberSaveable { mutableFloatStateOf(pages.firstAspect) }
    val image by produceState<Result<ImageBitmap>?>(null, pages, index) {
        value = try {
            val (ratio, bitmap) = pages.render(index)
            aspect = ratio
            Result.success(bitmap)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }
    val bitmap = image?.getOrNull()
    Box(Modifier.layout { measurable, constraints ->
        // A very tall receipt can exceed Compose's representable height at 5x.
        val width = constraints.maxWidth
        val height = (width * zoom / aspect).roundToInt().coerceAtLeast(1)
        val sheet = measurable.measure(Constraints.fitPrioritizingWidth(width, width, height, height))
        layout(sheet.width, sheet.height) { sheet.place(0, 0) }
    }.background(Color.White),
        contentAlignment = Alignment.Center) {
        when {
            image == null -> CircularProgressIndicator(Modifier.size(28.dp))
            bitmap == null -> Text("Не удалось показать страницу ${index + 1}.", color = Color.DarkGray)
            else -> Image(
                bitmap, "Страница ${index + 1} из ${pages.count}",
                // Height is already scaled in the list. Only the width needs transforming.
                Modifier.fillMaxSize().graphicsLayer {
                    transformOrigin = TransformOrigin(0f, 0f)
                    scaleX = zoom
                    translationX = -left * size.width
                },
                contentScale = ContentScale.FillBounds
            )
        }
    }
}
