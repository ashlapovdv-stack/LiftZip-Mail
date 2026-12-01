package ru.liftzip.mail

import org.jsoup.nodes.Element
import org.jsoup.nodes.TextNode

/** Corroborate independent MIME alternatives without discarding meaningful words or quote depth.
 * Presentation markers are optional only when the HTML supplies the corresponding structure. */
internal object QuotePresentation {
    private fun text(value: String)=value.replace('\u00a0',' ').replace("\uFFFC","")
        .replace(Regex("[\\s\\u200B\\uFEFF]+")," ").trim()
        .replace(Regex("\\s+([.,;:!?])"),"$1")
        .replace(Regex("([:：])\\s+(?=https?://)",RegexOption.IGNORE_CASE),"$1")
    private val emphasis=Regex("(?<![\\p{L}\\p{N}])([*_]{1,2})(\\S(?:.*?\\S)?)\\1(?![\\p{L}\\p{N}])",RegexOption.DOT_MATCHES_ALL)
    private val bullet=Regex("^(\\s*(?:>\\s*)*)(?:[*+-]|\\d+[.)])\\s+(.+)$")
    private val phone=Regex("(\\+?[\\d(][\\d() \\-]{6,}\\d)\\s*\\(\\s*tel:([+\\d() \\-]+)\\s*\\)")
    private fun digits(value: String)=value.filter{it.isDigit()}.let{if(it.length==11 && it.startsWith('7'))it.drop(1)else it}

    private const val address="[A-Za-z0-9.!#$%&'*+/=?^`{|}~-]+@[A-Za-z0-9.-]+"
    private val quotePrefix=Regex("^(?:[ \t]*>[ \t]*)*")
    private val openingAddress = Regex("""\s*<\s*(?=$address)""")
    private val closingAddress = Regex("""\s+>(?=[:\s]|$)""")

    private fun headerText(value: String) = closingAddress.replace(openingAddress.replace(value, " <"), ">")

    private fun continuationAtDepth(line: String,depth: Int): String? {
        var content=line.trimStart()
        repeat(depth) {
            if(!content.startsWith('>'))return null
            content=content.drop(1).trimStart()
        }
        // A final >: may close the sender's angle address rather than start a quote.
        return content.takeIf{it.isNotBlank() && (!it.startsWith('>') || it==">:")}
    }

    /** A line-wrapped attribution, including a closing angle bracket, belongs to one depth.
     * Keep all link annotations here so the DOM comparison can verify their actual destinations. */
    private fun joinAttributions(source: String,header: (String)->Boolean): String {
        val lines=source.lines()
        val result=mutableListOf<String>()
        var i=0
        while(i<lines.size) {
            val line=lines[i++]
            val prefix=quotePrefix.find(line)!!.value
            val first=line.drop(prefix.length).trim()
            if('@' !in first || header(first)) {
                result+=line
                continue
            }
            val depth=prefix.count{it=='>'}
            var combined=first
            var joined=false
            // The same sender header may contain several links, each split at
            // different whitespace boundaries. Stop at blank or different-depth lines.
            for(end in i until minOf(i+15,lines.size)) {
                val next=continuationAtDepth(lines[end],depth)?:break
                combined+=if(next==">:")next else " $next"
                if(combined.length>8192)break
                if(combined.endsWith(':') && header(combined)) {
                    result+=prefix+combined
                    i=end+1
                    joined=true
                    break
                }
            }
            if(!joined)result+=line
        }
        return result.joinToString("\n")
    }

    fun matches(plain: String,boundary: Element,header: (String)->Boolean,isQuote: (Element)->Boolean): Boolean {
        val root=boundary.clone()
        root.select("head,style,script,noscript,[hidden]").remove()
        root.select("[style]").toList().filter{it.attr("style").contains(Regex("(?i)(display\\s*:\\s*none|visibility\\s*:\\s*hidden)"))}.forEach{it.remove()}
        // Text exporters often represent a heading in capitals. Change only the
        // comparison copy of that heading; URLs and normal case-sensitive text stay exact.
        val headings = root.select("h1,h2,h3,h4,h5,h6")
        if (headings.isNotEmpty()) {
            val plainText = text(plain.lineSequence().joinToString(" ") { it.trimStart(' ', '\t', '>') })
            for (heading in headings) {
                val label = text(heading.text())
                val capitals = label.uppercase()
                if (label != capitals && capitals in plainText && label !in plainText) {
                    heading.nodeStream(TextNode::class.java).forEach { it.text(it.wholeText.uppercase()) }
                }
            }
        }
        val styled=root.getAllElements().filter { element->
            element.normalName() in setOf("b","strong","i","em") ||
                Regex("(?i)(?:^|;)\\s*(?:font-weight\\s*:\\s*(?:bold|[6-9]00)|font-style\\s*:\\s*italic)(?:\\s*!important)?\\s*(?:;|$)").containsMatchIn(element.attr("style"))
        }.map{ text(it.text()) }.toSet()
        val items=root.select("li").map{text(it.text())}
        var normalized=emphasis.replace(joinAttributions(plain,header)){match->
            if(text(match.groupValues[2]) in styled)match.groupValues[2]else match.value
        }
        normalized=normalized.lineSequence().joinToString("\n"){line->
            val match=bullet.matchEntire(line)
            if(match!=null && items.any{it==text(match.groupValues[2]) || it.startsWith(text(match.groupValues[2])+" ")})
                match.groupValues[1]+match.groupValues[2] else line
        }
        // A sanitized tel link no longer has an href. Its plain annotation may be
        // omitted only when it repeats the immediately preceding visible phone number.
        normalized=phone.replace(normalized){match->
            val visible=digits(match.groupValues[1]);val target=digits(match.groupValues[2])
            if(visible.length>=7 && visible==target)match.groupValues[1]else match.value
        }
        val expected=QuoteStructure.plain(normalized,header,::headerText).map{it.copy(text=text(it.text))}
        if(expected.isEmpty())return false
        return listOf(false,true).any{includeAlt->
            val html=root.clone()
            if(includeAlt)html.select("img[alt]").forEach{img->img.replaceWith(TextNode(" "+img.attr("alt")+" "))}
            val actual=QuoteStructure.html(html,header,isQuote,normalizeHeader=::headerText)
                .map{it.copy(text=text(it.text))}
            QuoteStructure.matches(expected,actual)
        }
    }
}
