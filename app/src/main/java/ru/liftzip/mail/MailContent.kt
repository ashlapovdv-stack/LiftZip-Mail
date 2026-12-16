package ru.liftzip.mail

object MailContent {
    const val PREVIEW_LENGTH=240
    const val FORMAT_VERSION=1
    private val imageLabels=Regex("""(?i)\[(?:image|изображение)\s*:\s*[^\]\r\n]{0,240}]""")
    private val whitespace=Regex("\\s+")
    /** Some senders put image alt markers in their text/plain alternative. Keep the source intact. */
    internal fun withoutImageLabels(body: String)=imageLabels.replace(body,"").replace("\uFFFC","")
    // Only the list excerpt is normalised. Preserve part numbers, filenames and the stored body.
    private val separator = Regex("""(?:--|[-_—–=]{3,})(?:\s+[-_—–=]{2,})*""")
    private const val FORWARD_SCAN_LIMIT = 4096
    private val forwardMarker = Regex(
        """(?m)^[\t >\u00a0]*[-_—–=─]{2,}[\t \u00a0]*(?:(?:пересылаемое|пересланное|исходное|оригинальное)[\t \u00a0]+(?:сообщение|письмо)|(?:forwarded|original)[\t \u00a0]+message)[\t \u00a0]*[-_—–=─]{2,}""",
        RegexOption.IGNORE_CASE
    )
    private val forwardField = Regex(
        """^(?:от(?: кого)?|отправитель|кому|копия|дата|отправлено|тема|from|to|cc|date|sent|subject|reply-to)\s*:""",
        RegexOption.IGNORE_CASE
    )

    // A personal note before a forward wins. Only interpret header names inside
    // a recognised envelope, never in ordinary text or in the opened message.
    fun snippet(body: String): String {
        val result = StringBuilder()
        var forwarded = false
        var readingFields = false
        var sawField = false
        for (raw in withoutImageLabels(body).replace('\u00a0', ' ').lineSequence()) {
            val line = raw.trim()
            val marker = forwardMarker.find(line)
            if (marker != null) {
                if (result.isNotEmpty()) break
                forwarded = true
                readingFields = true
                sawField = false
            }
            val text = when {
                marker != null -> line.substring(marker.value.length).trimStart()
                forwarded -> line.trimStart { it == '>' || it.isWhitespace() }
                else -> line
            }
            if (readingFields) {
                if (text.isBlank()) {
                    if (sawField) readingFields = false
                    continue
                }
                if (forwardField.containsMatchIn(text)) {
                    sawField = true
                    continue
                }
                readingFields = false
            }
            if (text.isBlank() || (result.isEmpty() && separator.matches(text))) continue
            if (result.isNotEmpty()) result.append(' ')
            result.append(text)
            if (result.length >= PREVIEW_LENGTH) break
        }
        return result.toString().replace(whitespace, " ").take(PREVIEW_LENGTH).trim()
    }

    // Select the excerpt before truncation for long forwards. Keep the existing
    // 240-character cache budget and never copy the cleaned text into the full body.
    private fun listExcerpt(body: String): String {
        val prefix = body.take(PREVIEW_LENGTH)
        if (body.length <= PREVIEW_LENGTH || !forwardMarker.containsMatchIn(prefix)) return prefix
        return snippet(body.take(FORWARD_SCAN_LIMIT)).ifEmpty { prefix }
    }

    internal data class ListPreview(val text: String, val hasFiles: Boolean)

    // A cached excerpt can lose the line break before a Mail.ru attribution
    // or end inside a long sender name. A date by itself is ordinary mail.
    private val inlineAttribution = Regex(
        """\s(?:понедельник|вторник|среда|четверг|пятница|суббота|воскресенье),?\s+""" +
            """\d{1,2}\s+\p{L}+\s+\d{4}(?:\s*г\.?)?,?\s+(?:в\s+)?\d{1,2}:\d{2}""" +
            """(\s+[+-]\d{2}:?\d{2})?\s+от\s+""", RegexOption.IGNORE_CASE
    )
    private val quotedSender = Regex("""[^\s<>@]+@[^\s<>@]+>?\s*:""")

    // Only the bounded display copy goes through the plain-text quote splitter.
    // It needs the original line breaks to recognise wrapped and bottom-posted replies.
    private fun currentReply(excerpt: String): String {
        if (':' !in excerpt && '>' !in excerpt) return excerpt
        val text = excerpt.replace('\u00a0', ' ').replace('\u202f', ' ')
        if (forwardMarker.containsMatchIn(text)) return text
        val current = if ('\n' in text || '\r' in text) ReplyText.split(text).current else text
        val header = inlineAttribution.find(current) ?: return current
        val before = current.substring(0, header.range.first).trimEnd()
        if (before.isBlank()) return current
        val author = current.substring(header.range.last + 1)
        // A remaining quote block can contain interleaved answers the splitter kept.
        if (author.lineSequence().any { it.trimStart().startsWith('>') }) return current
        val clipped = current.length == PREVIEW_LENGTH && header.groups[1] != null
        return if (clipped || quotedSender.containsMatchIn(author)) before else current
    }

    internal fun listPreview(message: MailItem): ListPreview {
        val received = message.attachments.filter {
            it.explicitAttachment || it.contentId.isBlank() || !it.mime.startsWith("image/", true)
        }
        val outgoing = message.outgoing.filter { it.contentId.isBlank() }
        val count = received.size + outgoing.size
        val excerpt = listExcerpt(message.body)
        val text = snippet(currentReply(excerpt))
        val firstLine = excerpt.lineSequence().firstOrNull { it.isNotBlank() }?.trim()
        val description = when {
            count > 0 && (text.isEmpty() || firstLine == "--" && !forwardMarker.containsMatchIn(excerpt)) -> {
                val known = received.all { it.size >= 0 } && outgoing.all { it.size >= 0 }
                val size = received.sumOf { it.size.toLong() } + outgoing.sumOf { it.size }
                draftFileCount(count) + if (known) " · " + draftFileSize(size) else ""
            }
            !hasListPreview(message) -> "Текст загрузится при открытии"
            else -> text
        }
        return ListPreview(description, count > 0)
    }
    /** A body trimmed to the list excerpt remains useful even when the full message is evicted. */
    internal fun hasListPreview(message: MailItem) =
        message.contentCached || message.body.isNotEmpty() || message.cacheBytes>0
    fun bytes(message: MailItem)=message.body.toByteArray(Charsets.UTF_8).size.toLong()+message.htmlBody.toByteArray(Charsets.UTF_8).size
    fun needsRenderUpdate(message: MailItem)=message.contentCached && FolderRules.remote(message) && message.contentVersion<FORMAT_VERSION
    /** Completeness controls reading; an older format can still refresh in the background. */
    fun canDisplay(message: MailItem)=message.contentCached && !message.previewOnly
    fun preview(message: MailItem): MailItem = if(message.previewOnly)message.copy(composer=null,htmlBody="")else message.copy(composer=null,body=listExcerpt(message.body),htmlBody="",previewOnly=true,cacheBytes=if(message.contentCached)bytes(message)else message.cacheBytes)
    fun matches(message: MailItem,terms: List<String>): Boolean =
        matchesFields(terms,message.sender,message.senderEmail,message.subject,message.body,message.recipients,message.cc,message.bcc)

    internal fun searchTerms(query: String) = query.lowercase().trim().split(whitespace).filter(String::isNotBlank).distinct()

    internal fun searchText(vararg fields: String)=fields.joinToString(" ").lowercase()

    internal fun matchesFields(terms: List<String>,vararg fields: String): Boolean {
        if(terms.isEmpty())return true
        val text=searchText(*fields)
        return terms.all{it in text}
    }
    fun forStorage(message: MailItem,storedBody: String?,storedHtml: String?=null,storedVersion: Int?=null): MailItem = if(!message.previewOnly)message else
        message.copy(body=requireNotNull(storedBody){"Полное содержимое письма не найдено. Обновите почту."},htmlBody=storedHtml?:message.htmlBody,contentVersion=storedVersion?:message.contentVersion,previewOnly=false)
}
