package ru.liftzip.mail

import androidx.compose.runtime.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

internal const val ReaderProgressDelayMillis=250L

/** Only feedback waits. Content and errors are published as soon as they are ready. */
@Composable internal fun rememberReaderProgress(request: Any,loading: Boolean): Boolean {
    val elapsed=remember(request,loading){mutableStateOf(false)}
    LaunchedEffect(request,loading) {
        if(loading){delay(ReaderProgressDelayMillis);elapsed.value=true}
    }
    return loading && elapsed.value
}

internal data class PreparedReaderContent(val message: MailItem,val conversation: QuotedConversation,val history: HtmlMail.HistoryAnalysis)

/** Keep the last complete source/analysis pair while this letter is updated.
 * A preview is never substituted for a full body, and another letter starts a new session. */
@Composable internal fun rememberReaderContent(message: MailItem,
    prepare: suspend (ReaderAnalysisCache.Key)->Pair<QuotedConversation,HtmlMail.HistoryAnalysis> = {ReaderDocuments.analysis.prepare(it)}
): State<PreparedReaderContent?> {
    val identity="${message.accountId}:${message.id}:${message.validity}"
    val analysisKey=remember(identity,message.body,message.htmlBody,message.contentVersion,message.attachments){
        ReaderAnalysisCache.Key(identity,message.body,message.htmlBody,message.contentVersion,attachments=message.attachments)
    }
    val available=MailContent.canDisplay(message)
    val latestPrepare by rememberUpdatedState(prepare)
    return key(identity) {
        val cached=if(available)ReaderDocuments.analysis.peek(analysisKey)else null
        produceState(cached?.let{PreparedReaderContent(message,it.first,it.second)},analysisKey,available) {
            if(!available)return@produceState
            // Publish on Main even when a test frame interceptor resumes the producer
            // inline on the worker that finished parsing.
            withContext(Dispatchers.Main.immediate) {
                val prepareNow=latestPrepare
                val analysis=withContext(Dispatchers.Default){prepareNow(analysisKey)}
                value=PreparedReaderContent(message,analysis.first,analysis.second)
            }
        }
    }
}

/** Display data only. Neither the toggle nor the collapsed markup belongs in an outgoing MIME part. */
internal val PreparedReaderContent.displayText: String
    get() = conversation.current.ifBlank { "В письме нет доступного текстового содержимого." }

internal fun PreparedReaderContent.displayPage(expanded: Boolean): PreparedReaderContent {
    if (conversation.messages.isEmpty()) return this
    val current = if (message.htmlBody.isNotBlank()) history.currentHtml else CompactQuotes.fromText(conversation.current)
    val quoted = QuoteDisplay.nested(history.quotedHtml, conversation.messages).ifBlank {
        "<blockquote style='margin:0;padding-left:12px;border-left:2px solid #0077ff'>" +
            CompactQuotes.fromText(conversation.quotedBody.orEmpty()) + "</blockquote>"
    }
    val html = UnifiedReaderDocument.assemble(current, quoted, expanded, history.messageCount(conversation))
    return copy(message = message.copy(htmlBody = html), history = HtmlMail.noHistory(html))
}
