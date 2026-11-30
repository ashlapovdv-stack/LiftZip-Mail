package ru.liftzip.mail

import java.net.URI

/** The notification is a short, readable projection of the message's current text. */
internal object NotificationText {
    private const val MAX_PLAIN_LENGTH=8*1024
    private const val MAX_HTML_LENGTH=32*1024
    private val starEmphasis=Regex("""(?<![\p{L}\p{N}*])(\*{1,2})(?![\s*])([^*]*?[^\s*])\1(?![\p{L}\p{N}*])""")
    private val underlineEmphasis=Regex("""(?<![\p{L}\p{N}_])(_{1,2})(?![\s_])([^_]*?[^\s_])\1(?![\p{L}\p{N}_])""")
    private val repeatedAddress=Regex("""(?i)(?<![\p{L}\p{N}])((?:https?://|www\.)[^\s<>()]+)\s*\(\s*(https?://[^\s<>()]+)\s*\)""")
    private val separator=Regex("""^[* \t]*([_\-─━])\1{7,}[* \t]*$""")
    private val spaces=Regex("[ \\t\\u00a0]+");private val blankLines=Regex("\\n{3,}")

    fun plain(source: String)=plainCurrent(ReplyText.split(source.take(MAX_PLAIN_LENGTH)).current)

    fun html(source: String)=paragraphs(ReplyText.split(HtmlMail.visibleText(source.take(MAX_HTML_LENGTH))).current)

    fun cached(message: MailItem): String {
        val plain=ReplyText.split(message.body.take(MAX_PLAIN_LENGTH))
        // The plain alternative supplies our established quote boundary. If it
        // identifies history, keep that current reply instead of exposing older HTML.
        if(!plain.canCollapse && message.htmlBody.isNotBlank()) {
            val visible=html(message.htmlBody)
            if(visible.isNotBlank())return visible
        }
        return plainCurrent(plain.current)
    }

    private fun plainCurrent(source: String): String {
        val text=source.replace('\u00a0',' ')
        val emphasis=underlineEmphasis.replace(starEmphasis.replace(text){it.groupValues[2]}){it.groupValues[2]}
        val links=repeatedAddress.replace(emphasis){match->
            val label=match.groupValues[1]
            if(sameAddress(label,match.groupValues[2]))label else match.value
        }
        return paragraphs(links)
    }

    private fun sameAddress(label: String,target: String): Boolean {
        val hasScheme=!label.startsWith("www.",true)
        val a=runCatching{URI(if(hasScheme)label else "https://$label")}.getOrNull()?:return false
        val b=runCatching{URI(target)}.getOrNull()?:return false
        val host=a.host?.lowercase()?.removePrefix("www.")?:return false
        if(a.userInfo!=null || b.userInfo!=null || host!=b.host?.lowercase()?.removePrefix("www."))return false
        if(hasScheme && !a.scheme.equals(b.scheme,true))return false
        fun port(uri: URI)=when {
            uri.port==80 && uri.scheme.equals("http",true)->-1
            uri.port==443 && uri.scheme.equals("https",true)->-1
            else->uri.port
        }
        return port(a)==port(b) && a.rawPath.orEmpty().ifEmpty{"/"}==b.rawPath.orEmpty().ifEmpty{"/"} &&
            a.rawQuery==b.rawQuery && a.rawFragment==b.rawFragment
    }

    private fun paragraphs(source: String)=MailContent.withoutImageLabels(source)
        .replace("\r\n","\n").replace('\r','\n')
        .lineSequence().map{spaces.replace(it," ").trim()}.joinToString("\n"){if(separator.matches(it))"" else it}
        .replace(blankLines,"\n\n").trim()
}
