package ru.liftzip.mail

import java.io.Serializable
import java.text.SimpleDateFormat
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Date
import java.util.Locale
import org.jsoup.Jsoup
import org.jsoup.nodes.Element

/** null on an old cache row means unknown; an empty value means fetched but absent. */
data class MessageHeaders(val messageId: String="",val replyTo: String="",val inReplyTo: String="",val references: List<String> = emptyList()): Serializable

data class QuotedSource(
    val accountId: String,val messageId: String,val uid: Long,val validity: Long,val folder: String,
    val sender: String,val recipients: String,val subject: String,val date: Long,
    val plain: String,val html: String,val headers: MessageHeaders?,val kind: String="reply",val senderEmail: String="",val serverKey: String=""
): Serializable {
    fun sourceMessage()=MailItem(messageId,accountId,uid,validity,folder,sender=sender,senderEmail=senderEmail,recipients=recipients,subject=subject,body=plain,date=date,htmlBody=html,headers=headers)
    fun attribution(legacy: Boolean = false): String {
        if (kind == "reply" && !legacy) {
            val withAddress = '@' in sender
            val pattern = if (withAddress) "EEEE, d MMMM yyyy 'г. в' HH:mm xxx" else "d MMMM yyyy 'г.' HH:mm xxx"
            val dateText = Instant.ofEpochMilli(date).atZone(ZoneId.systemDefault())
                .format(DateTimeFormatter.ofPattern(pattern, Locale.forLanguageTag("ru-RU")))
            return if (withAddress) "$dateText от $sender:" else "$dateText $sender писал(а):"
        }
        val whenSent=SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss Z",Locale.US).format(Date(date))
        return if(kind=="forward")"---------- Forwarded Message ----------\nFrom: $sender\nDate: $whenSent\nSubject: $subject\nTo: $recipients"
            else "On $whenSent, $sender wrote:"
    }
}

/** Persisted editor state, distinct from the complete plain/HTML display projections. */
data class ComposerSnapshot(val text: String,val quote: QuotedSource?=null,val quoteIncluded: Boolean=true,val cc: String="",val bcc: String="",val resourceAliases: Map<String,String> = emptyMap(),val responseTo: String?=null,val responseKind: String="",val to: String?=null,val subject: String?=null,val bodyHtml: String?=null): Serializable

data class ComposedBody(val plain: String,val html: String,val inlineIds: Map<String,String>)

object ComposeContent {
    fun quote(m: MailItem,kind: String)=QuotedSource(m.accountId,m.id,m.uid,m.validity,m.remoteFolder,
        listOf(m.sender.takeIf{it.isNotBlank()},m.senderEmail.takeIf{it.isNotBlank()}?.let{"<$it>"}).filterNotNull().joinToString(" "),
        m.recipients,m.subject,m.date,m.body.ifBlank{HtmlMail.text(m.htmlBody)},m.htmlBody,m.headers?:if(m.uid<=0)MessageHeaders(messageId=m.internetMessageId)else null,kind,m.senderEmail)
    fun plain(d: ComposeDraft, legacy: Boolean = false): String {
        val quote=d.quote?.takeIf{d.quoteIncluded}
        val author=d.bodyHtml?.let(ComposerHtml::plain)?:d.body
        return if(quote==null)author else if(quote.kind=="draft")listOf(author,quote.plain).filter{it.isNotBlank()}.joinToString("\n\n") else listOf(author,quote.attribution(legacy),quote.plain.lineSequence().joinToString("\n"){"> $it"}).filter{it.isNotBlank()}.joinToString("\n\n")
    }
    fun render(d: ComposeDraft): ComposedBody = render(d,legacyReplyLayout=false)
    internal fun render(d: ComposeDraft,legacyReplyLayout: Boolean, legacy: Boolean = false, compact: Boolean = !legacy): ComposedBody {
        val quote=d.quote?.takeIf{d.quoteIncluded}
        val plain=plain(d, legacy)
        val doc=Jsoup.parseBodyFragment("")
        doc.outputSettings().prettyPrint(false)
        doc.body().appendElement("div").attr("data-liftzip-author","1").html(d.bodyHtml?.let(ComposerHtml::clean)?:escaped(d.body).replace("\n","<br>"))
        val inlineIds=linkedMapOf<String,String>()
        if(quote!=null) {
            // Only project the history. Leave the author's own HTML and editor snapshot intact.
            val history=Element("div")
            val block=if(quote.kind=="draft")history.appendElement("div") else {
                val contained=quote.kind=="reply" && !legacyReplyLayout
                val header=Element("div").attr("class","gmail_attr").html(escaped(quote.attribution(legacy)).replace("\n","<br>"))
                if(!contained)history.appendChild(header)
                val line = if (quote.kind == "reply" && !legacy) "#0077ff" else "#a58ac7"
                history.appendElement("blockquote").attr("class","gmail_quote").attr("type","cite").attr("style","border-left:2px solid $line;margin:8px 0 8px 8px;padding-left:10px")
                    .also{if(contained)it.appendChild(header)}
            }
            block.append(when {
                quote.html.isNotBlank() -> safeQuoteHtml(quote.html)
                compact && quote.kind!="draft" -> CompactQuotes.fromText(quote.plain)
                else -> escaped(quote.plain).replace("\n","<br>")
            })
            if (compact && quote.kind!="draft") CompactQuotes.apply(history)
            history.childNodes().toList().forEach { doc.body().appendChild(it) }
        }
        doc.body().select("img[src]").forEach { image->
            val src=image.attr("src")
            if(src.startsWith("cid:",true)) {
                val original=HtmlMail.cid(src.substring(4))
                val mapped=inlineIds.getOrPut(original){MailImageLimits.hash(d.id+":"+original).take(40)+"@liftzip.mail"}
                image.attr("src","cid:$mapped")
            }
        }
        return ComposedBody(plain,doc.outerHtml(),inlineIds)
    }
    fun requireResources(d: ComposeDraft,body: ComposedBody=render(d)) {
        val files=d.filesToSend().filter{it.contentId.isNotBlank()}.groupBy{HtmlMail.cid(it.contentId)}
        body.inlineIds.keys.forEach{cid->require(files[cid]?.size==1){"Недоступно встроенное изображение цитаты: $cid"}}
    }
    fun escaped(text: String)=text.replace("&","&amp;").replace("<","&lt;").replace(">","&gt;").replace("\"","&quot;").replace("\r\n","\n").replace('\r','\n')
    /** Source sanitization only; never uses reader document/canvas/resource URLs. */
    fun safeQuoteHtml(source: String): String {
        val doc=Jsoup.parse(HtmlMail.cleanSource(source))
        doc.outputSettings().prettyPrint(false)
        doc.select("[src],[href],[background]").forEach{node->listOf("src","href","background").forEach{attribute->
            if(node.hasAttr(attribute)) {
                val value=node.attr(attribute)
                val allowed=if(attribute=="src")value.startsWith("cid:",true)||value.startsWith("data:image/",true)||HtmlMail.imageUrl(value)!=null else HtmlMail.link(value)!=null
                if(!allowed || value.contains("mail.liftzip.invalid",true))node.removeAttr(attribute)
            }
        }}
        fun css(value: String)=value.replace(Regex("(?is)url\\s*\\([^)]*(?:file:|content:|mail\\.liftzip\\.invalid)[^)]*\\)"),"")
        doc.select("[style]").forEach{it.attr("style",css(it.attr("style")))}
        doc.select("style").forEach{it.text(css(it.data()))}
        return doc.head().select("style").joinToString(""){it.outerHtml()}+doc.body().html()
    }
}

object MessageThread {
    private val token=Regex("<[^<>\\s@]+@[^<>\\s@]+>")
    fun id(raw: String)=raw.trim().takeIf{!it.contains('\r') && !it.contains('\n') && token.matches(it)}
    fun ids(raw: String): List<String> = token.findAll(raw.replace(Regex("\\r?\\n[ \\t]+")," ")).mapNotNull{ id(it.value) }.distinct().toList().takeLast(100)
    fun outgoing(draft: ComposeDraft): MessageHeaders {
        val quote=draft.quote
        val source=quote?.headers
        val parent=when(quote?.kind){"reply"->source?.messageId;"draft"->source?.inReplyTo;else->null}?.let(::id).orEmpty()
        val ancestors=if(quote?.kind in setOf("reply","draft"))source?.references.orEmpty()else emptyList()
        return MessageHeaders(MessageIdentity.forDraft(draft.id,draft.internetMessageId),inReplyTo=parent,
            references=chain(MessageHeaders(parent,references=ancestors)))
    }
    fun chain(headers: MessageHeaders): List<String> {
        val parent=id(headers.messageId)
        return (headers.references.mapNotNull(::id).filter{it!=parent}.distinct()+listOfNotNull(parent)).takeLast(100)
    }
}
