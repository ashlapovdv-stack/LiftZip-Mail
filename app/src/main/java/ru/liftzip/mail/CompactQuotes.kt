package ru.liftzip.mail

import org.jsoup.nodes.Element
import org.jsoup.nodes.Node
import org.jsoup.nodes.TextNode
import org.jsoup.select.NodeTraversor
import org.jsoup.select.NodeVisitor

/** Apply to a sanitized projection only. Keep the actual blockquote nesting, even
 * after the visible indent has reached the width budget of the phone. */
internal object CompactQuotes {
    const val SIGNATURE_URL = HtmlMail.ORIGIN + "reader/signature/"
    private const val BLUE = "2px solid #0077ff"
    private const val TITLE = "display:block!important;margin:0!important;padding:10px 0 5px!important;" +
        "font:14px/1.4 sans-serif!important;color:#56667a!important;overflow-wrap:anywhere!important"
    private val spacing = Regex("""(?i)(^|;)\s*(?:(?:margin|padding)(?:-(?:top|bottom|left|right|inline(?:-start|-end)?))?|border-(?:left|right|inline-start)(?:-(?:style|width|color))?|text-indent|overflow-wrap)\s*:[^;]*""")
    private val headerProps = Regex("""(?i)(^|;)\s*(?:display|margin|padding|font|color|overflow-wrap)\s*:[^;]*""")

    private fun decorate(el: Element, properties: Regex, rules: String) {
        val keep = properties.replace(el.attr("style"), "").trim().trim(';')
        el.attr("style", if (keep.isEmpty()) rules else "$keep;$rules")
    }

    private fun isHeader(text: String): Boolean {
        val line = text.trim()
        if (line.length !in 6..900) return false
        if (line.endsWith(" пишет:",true)) return true
        if (':' !in line && !line.startsWith("--")) return false
        return ConversationText.attributionLength(listOf(line)) == 1
    }

    private fun isQuote(el: Element): Boolean {
        if (el.normalName()=="blockquote" || QuoteStructure.providerBoundary(el) ||
            el.attr("type").equals("cite",true) || el.id()=="mail-app-auto-quote") return true
        // Some providers use a div with a left rule. Do not restyle ordinary
        // table borders, product cards, or highlighted passages in the current mail.
        if (el.normalName() !in setOf("div","section") || !QuoteStructure.genericBoundary(el)) return false
        return el.parents().any { it.normalName()=="blockquote" || QuoteStructure.providerBoundary(it) } ||
            el.attr("style").contains("padding-left",true) || el.attr("style").contains("margin-left",true) ||
            el.previousElementSibling()?.let { isHeader(it.text()) } == true
    }

    /** Null expanded means outgoing HTML. It must not include any reader controls. */
    fun apply(body: Element, outer: Boolean = false, expanded: Set<Int>? = null): Int {
        val blocks = body.select("blockquote,[type=cite],#mail-app-auto-quote,${QuoteStructure.PROVIDER_SELECTOR},div[style],section[style]")
            .filter(::isQuote).toSet()
        val groups = blocks.filterTo(mutableSetOf()) { el ->
            QuoteStructure.providerBoundary(el) && el.normalName() != "blockquote" &&
                (QuoteStructure.groupedBody(el) != null ||
                    el.children().singleOrNull() in blocks && el.ownText().isBlank())
        }
        val headers = body.select(".gmail_attr,.moz-cite-prefix,.mail-reply-header").toMutableSet()
        fun headerCandidate(el: Element?) {
            if (el == null || el in blocks || el in headers || el.childrenSize() > 12) return
            if (el.children().any { it.isBlock || it.normalName()=="img" }) return
            if (isHeader(el.text())) headers.add(el)
        }
        for (block in blocks) {
            headerCandidate(block.previousElementSibling())
            headerCandidate(block.firstElementChild())
        }
        // Some clients use adjacent text/BR nodes instead of an attribution element.
        if (blocks.isNotEmpty()) {
            val lines = body.nodeStream(TextNode::class.java).filter { node ->
                val parent = node.parent() as? Element
                parent != null && parent !in headers && parent.normalName() in setOf("div","p","section","blockquote","body") &&
                    (node.nextSibling()?.nodeName()=="br" || (node.nextSibling() as? Element) in blocks) &&
                    isHeader(node.wholeText)
            }.toArray().filterIsInstance<TextNode>()
            for (line in lines) {
                val title = Element("span").addClass("mail-reply-header")
                line.before(title)
                title.appendChild(line)
                headers.add(title)
            }
        }
        for (title in headers) decorate(title,headerProps,TITLE)
        var depth = if (outer) 1 else 0
        if (blocks.isNotEmpty()) NodeTraversor.traverse(object : NodeVisitor {
            override fun head(node: Node, level: Int) {
                if (node !is Element || node !in blocks) return
                val grouped = node in groups
                if (!grouped) depth++
                val indent = !grouped && depth <= 2
                val border = if (indent) BLUE else "0"
                val pad = if (indent) "8px" else "0"
                val first = node.firstElementChild()
                val hasTitle = first in headers || node.previousElementSibling() in headers
                val container = first in blocks && node.ownText().isBlank()
                val gap = if (!grouped && !hasTitle && !container) "8px" else "0"
                decorate(node, spacing, "margin:0!important;margin-top:$gap!important;margin-left:0!important;" +
                    "padding:0!important;padding-left:$pad!important;border-left:$border!important;" +
                    "border-right:0!important;text-indent:0!important;overflow-wrap:anywhere!important")
            }
            override fun tail(node: Node, level: Int) {
                if (node is Element && node in blocks && node !in groups) depth--
            }
        }, body)
        return if (expanded==null) 0 else RepeatedSignatures.fold(body, blocks + headers, expanded)
    }

    /** Only the HTML projection of quoted plain text is reflowed. The plain MIME
     * alternative keeps its original > prefixes for threading in other clients. */
    fun fromText(text: String): String {
        val out=StringBuilder()
        var depth=0
        var first=true
        for (raw in text.lineSequence()) {
            var line=raw
            var next=0
            while (next < 64 && line.trimStart().startsWith('>')) {
                next++
                line=line.trimStart().drop(1).removePrefix(" ")
            }
            if (raw.isBlank()) next=depth
            if (!first && next==depth) out.append("<br>")
            first=false
            while (depth>next) { out.append("</blockquote>");depth-- }
            while (depth<next) { out.append("<blockquote>");depth++ }
            val content=HtmlMail.plainFragment(line)
            if (isHeader(line)) out.append("<span class='mail-reply-header'>$content</span>")
            else out.append(content)
        }
        repeat(depth){out.append("</blockquote>")}
        return "<div class=\"mail-plain\">$out</div>"
    }
}
