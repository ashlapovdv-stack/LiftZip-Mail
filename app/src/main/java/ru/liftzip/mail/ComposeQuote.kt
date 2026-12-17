package ru.liftzip.mail

import android.content.Intent
import android.widget.Toast
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** The author's editable DOM never contains sender markup. The read-only quote uses the
 * same history analysis, native reader and image policy as the original letter. */
@Composable
internal fun ComposeQuote(
    draft: ComposeDraft, quote: QuotedSource, scroll: ReaderScroll, enabled: Boolean,
    onLinkCopied: () -> Unit, toggleIncluded: () -> Unit
) {
    val context = LocalContext.current
    var expanded by rememberSaveable(draft.id, quote.messageId) { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().padding(start=16.dp, end=8.dp), verticalAlignment=Alignment.CenterVertically) {
        Text(when (quote.kind) {
            "forward" -> "Пересылаемое письмо"
            "draft" -> "Содержимое черновика"
            else -> "Цитируемое письмо"
        }, Modifier.weight(1f), style=MaterialTheme.typography.labelLarge)
        TextButton(onClick=toggleIncluded, enabled=enabled) {
            Text(if (draft.quoteIncluded) "Исключить цитату" else "Включить цитату")
        }
    }
    if (!draft.quoteIncluded) return

    val inline = draft.filesToSend().filter { it.contentId.isNotBlank() }
    // Only local files already prepared by our attachment pipeline can resolve a CID.
    val source = remember(quote, inline) {
        quote.sourceMessage().copy(contentVersion = MailContent.FORMAT_VERSION,
            attachments = inline.mapIndexed { i, file ->
                Attachment(i.toString(), file.name, file.mime, file.size.coerceIn(0, Int.MAX_VALUE.toLong()).toInt(), file.contentId)
            })
    }
    val content by rememberReaderContent(source)
    val prepared = content
    val displayed by produceState<PreparedReaderContent?>(null, prepared, expanded) {
        if (prepared != null) value = withContext(Dispatchers.Default) { prepared.displayPage(expanded) }
    }
    Column(Modifier.fillMaxWidth().testTag("compose-quote").clipToBounds().drawWithContent {
        drawContent()
        val x = 16.dp.toPx()
        drawLine(Color(0xFF0077FF), Offset(x, 0f), Offset(x, size.height), 1.5.dp.toPx())
    }.padding(start=10.dp)) {
        if (quote.kind != "draft") {
            Text(remember(quote) { quote.attribution() }, Modifier.padding(horizontal=16.dp).padding(bottom=6.dp),
                color=MaterialTheme.colorScheme.onSurfaceVariant, style=MaterialTheme.typography.bodyMedium)
        }
        val page = displayed ?: return@Column
        MailHtmlBody(page.message, page.displayText, page.history,
            onInline = { attachment ->
                val file = inline[attachment.path.toInt()]
                require(file.contentId == attachment.contentId)
                OpenedAttachment(file.uri, file.name, file.mime)
            },
            onLink = { url ->
                if (url == UnifiedReaderDocument.TOGGLE_URL && page.conversation.messages.isNotEmpty()) {
                    val change = { expanded = !expanded }
                    scroll.view?.retainFrameForHistoryChange(change) ?: change()
                } else HtmlMail.link(url)?.let { safe ->
                    runCatching {
                        context.startActivity(Intent(Intent.ACTION_VIEW, safe.toUri()).addCategory(Intent.CATEGORY_BROWSABLE))
                    }.onFailure { Toast.makeText(context, "Не удалось открыть ссылку", Toast.LENGTH_SHORT).show() }
                }
            },
            scroll = scroll, onLinkCopied = onLinkCopied, outerQuote = true)
    }
}
