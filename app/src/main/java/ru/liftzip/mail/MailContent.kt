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
    private fun isRule(line: String) = line.isBlank() || separator.matches(line.trim())
    fun snippet(body: String) = withoutImageLabels(body).lineSequence()
        .dropWhile(::isRule).joinToString(" ").replace(whitespace," ").trim()

    internal data class ListPreview(val text: String, val hasFiles: Boolean)

    internal fun listPreview(message: MailItem): ListPreview {
        val received = message.attachments.filter {
            it.explicitAttachment || it.contentId.isBlank() || !it.mime.startsWith("image/", true)
        }
        val outgoing = message.outgoing.filter { it.contentId.isBlank() }
        val count = received.size + outgoing.size
        val excerpt = message.body.take(PREVIEW_LENGTH)
        val text = snippet(excerpt)
        val firstLine = excerpt.lineSequence().firstOrNull { it.isNotBlank() }?.trim()
        val description = when {
            count > 0 && (text.isEmpty() || firstLine == "--") -> {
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
    fun preview(message: MailItem): MailItem = if(message.previewOnly)message.copy(composer=null,htmlBody="")else message.copy(composer=null,body=message.body.take(PREVIEW_LENGTH),htmlBody="",previewOnly=true,cacheBytes=if(message.contentCached)bytes(message)else message.cacheBytes)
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
