package ru.liftzip.mail

import org.jsoup.nodes.Element
import org.jsoup.nodes.Node
import org.jsoup.nodes.TextNode

/** Only view HTML passes here. Match a whole, delimited signature including its
 * link/image destinations. Repeated prose, dates and phone numbers alone are not signatures. */
internal object RepeatedSignatures {
    private val classes = setOf("gmail_signature", "moz-signature", "mail-signature", "mail_signature",
        "signature", "protonmail_signature", "yahoo_signature")
    private val separator = Regex("""[_─━—-]{8,}""")
    private val contacts = Regex("""(?i)(?:\S+@\S+\.\S+|https?://|www\.|(?:\d[ ()+.-]*){7})""")
    private data class Signature(val text: String, val targets: List<String>)

    private fun elementStart(node: TextNode, stops: Set<Element>): Node {
        var current: Node = node
        while (true) {
            val parent = current.parent() as? Element ?: break
            if (parent.normalName() !in setOf("span","div","p","font","b","i","strong") || parent in stops) break
            if (parent.childNodes().any { it !== current && !(it is TextNode && it.isBlank) && it.nodeName()!="br" }) break
            current = parent
        }
        return current
    }

    private fun signature(copy: Element): Signature {
        val text = copy.text().replace('\u00a0',' ').trim()
        return Signature(text, copy.select("[href],img[src]").map {
            it.attr("href")+"|"+it.attr("src")+"|"+it.attr("alt")
        })
    }

    fun fold(body: Element, stops: Set<Element>, expanded: Set<Int>): Int {
        val explicit = body.getAllElements().filterTo(linkedSetOf()) { el ->
            el.hasAttr("class") && el.classNames().any { it.lowercase() in classes }
        }
        val candidates = linkedSetOf<Node>()
        val decorative = mutableSetOf<Node>()
        for (parent in body.getAllElements()) {
            if (parent in explicit) candidates.add(parent)
            for (text in parent.textNodes()) {
                val line = text.wholeText.trim().trim('\u00a0')
                if (line!="--" && !separator.matches(line)) continue
                val start = elementStart(text, stops)
                if (start.parent() !is Element || start.parent()?.nodeName() in setOf("tr","td","th","table","pre","code")) continue
                if (start is TextNode && start.previousSibling()?.let { it.nodeName()!="br" && (it as? Element)?.isBlock!=true }==true) continue
                candidates.add(start)
                if (line!="--") decorative.add(start)
            }
        }
        if (candidates.size < 2) return 0
        val boundaries = mutableSetOf<Node>()
        stops.forEach { stop ->
            var current: Node? = stop
            while (current != null && boundaries.add(current)) current=current.parent()
        }
        // Process in document order, not by hierarchy. The newest visible copy wins.
        val seen = mutableSetOf<Signature>()
        val sizes = mutableSetOf<Int>()
        val used = mutableSetOf<Node>()
        var count=0
        for (start in body.nodeStream(Node::class.java).filter { it in candidates }.toArray().filterIsInstance<Node>()) {
            if (start in boundaries || start in used || start.parent()==null) continue
            if ((start.parent() as? Element)?.parents()?.any { it in used || it in explicit }==true ||
                (start.parent() as? Element) in explicit) continue
            val nodes = mutableListOf<Node>()
            var current: Node?=start
            while (current!=null && current !in boundaries && nodes.size<120) {
                if (current!==start && current in candidates && current !in decorative) break
                nodes.add(current)
                if ((start as? Element) in explicit) break
                current=current.nextSibling()
            }
            if (nodes.isEmpty() || nodes.size>=120) continue
            // A postscript or link may follow the signature with no enclosing div.
            // Match only a complete previously seen signature at a node boundary,
            // leaving every additional node in place even in the collapsed view.
            val copy = Element("div")
            var matched = 0
            for ((i, node) in nodes.withIndex()) {
                copy.appendChild(node.clone())
                if ((i+1 in sizes || i == nodes.lastIndex) && signature(copy) in seen) matched = i+1
            }
            if (matched == 0) {
                if (copy.select("table,pre,code,blockquote,section").isNotEmpty() && (start as? Element) !in explicit) continue
                val key = signature(copy)
                val text = key.text
                if (text.isBlank() || text.length>1800 || text=="--" || (nodes.size==1 && start is TextNode)) continue
                if (start in decorative && !contacts.containsMatchIn(text)) continue
                seen.add(key)
                sizes.add(nodes.size)
                used.addAll(nodes)
            } else {
                val repeated=nodes.take(matched)
                used.addAll(repeated)
                val index=count++
                val open = index in expanded
                val label = if (open) "Скрыть подпись" else "Показать подпись"
                val control = Element("a").attr("href", CompactQuotes.SIGNATURE_URL + index)
                    .attr("role","button").attr("aria-label",label).attr("aria-expanded",open.toString())
                    .attr("style","display:block!important;width:fit-content!important;padding:8px 0!important;" +
                        "color:#1769c2!important;font:14px/1.5 sans-serif!important;text-decoration:none!important")
                    .text(label)
                start.before(control)
                if (!open) repeated.forEach { it.remove() }
            }
        }
        return count
    }
}
