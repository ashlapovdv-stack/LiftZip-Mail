package ru.liftzip.mail

import java.net.URI
import org.jsoup.Jsoup
import org.jsoup.nodes.Comment
import org.jsoup.nodes.Element
import org.jsoup.nodes.Node
import org.jsoup.nodes.TextNode
import org.jsoup.select.NodeTraversor
import org.jsoup.select.NodeVisitor

/** Exact content/depth evidence for MIME alternatives: > markers and blockquotes encode the same structure. */
internal object QuoteStructure {
    /** Inline boundary positions count non-whitespace characters, so presentation
     * normalization can change spaces without changing the evidence. */
    data class Run(
        val depth: Int,
        val text: String,
        val inlineBoundaries: Set<Int> = emptySet(),
        val linkEnds: Map<Int, String> = emptyMap()
    )
    private val blocks=setOf("br","p","div","tr","li","blockquote","h1","h2","h3","h4","h5","h6","hr")
    const val PROVIDER_SELECTOR=".gmail_quote,.yahoo_quoted,.protonmail_quote"
    fun providerBoundary(element: Element)=element.hasClass("gmail_quote") ||
        element.hasClass("yahoo_quoted") || element.hasClass("protonmail_quote")
    fun genericBoundary(element: Element): Boolean=element.normalName()=="blockquote" ||
        element.attr("type").equals("cite",true) || element.attr("style").split(';').any{declaration->
            val parts=declaration.split(':',limit=2)
            parts.size==2 && parts[0].trim().lowercase() in setOf("border-left","border-inline-start") &&
                parts[1].substringBefore('!').trim().lowercase() !in setOf("", "none", "0", "0px", "0pt")
        }
    fun boundary(element: Element)=providerBoundary(element) || genericBoundary(element)

    private fun contentChildren(element: Element)=element.childNodes().filterNot{node->
        node is Comment || node is TextNode && node.isBlank() || node is Element && node.normalName()=="br"
    }

    /** A provider's attribution may be part of the citation itself. */
    fun enclosedAttribution(element: Element): Element? {
        if(!boundary(element))return null
        return (contentChildren(element).firstOrNull() as? Element)?.takeIf{it.hasClass("gmail_attr")}
    }

    /** Some clients put the header and the real blockquote inside a provider div. That div adds no quote depth. */
    fun groupedBody(element: Element): Element? {
        if(!providerBoundary(element) || genericBoundary(element))return null
        val children=contentChildren(element)
        if(children.size!=2 || enclosedAttribution(element)==null)return null
        return (children[1] as? Element)?.takeIf(::boundary)
    }

    fun depthChange(element: Element,root: Element,isQuote: (Element)->Boolean): Int {
        val parent=element.parent()
        // An attribution inside a physical blockquote is metadata for that level.
        // In text/plain it precedes the > lines at the parent's depth.
        if(element.hasClass("gmail_attr") && parent!=null && parent!==root && isQuote(parent) &&
            enclosedAttribution(parent)===element && groupedBody(parent)?.let(isQuote)!=true)return -1
        return if(element!==root && isQuote(element) && groupedBody(element)?.let(isQuote)!=true)1 else 0
    }
    /** Produce a text projection with quote depth from already sanitized HTML. */
    fun plainProjection(safe: String): String {
        val doc=Jsoup.parseBodyFragment(safe)
        fun quote(element: Element)=element.normalName()=="blockquote" || element.attr("type").equals("cite",true) ||
            providerBoundary(element)
        if(doc.body().getAllElements().none(::quote))return HtmlMail.text(safe)
        doc.select("a[href]").forEach{a->HtmlMail.link(a.attr("href"))?.let{url->if(a.text().trim()!=url)a.appendText(" ($url)")}}
        val lines=mutableListOf<String>();val line=StringBuilder();var depth=0
        fun flush(){val text=line.toString().trim();if(text.isNotEmpty())lines+=("> ".repeat(depth)+text);line.setLength(0)}
        NodeTraversor.traverse(object: NodeVisitor {
            override fun head(node: Node,level: Int) {
                if(node is TextNode)line.append(node.text())
                if(node is Element) {
                    val change=depthChange(node,doc.body(),::quote)
                    if(change!=0){flush();depth+=change}
                    if(node.isBlock || node.normalName()=="br")flush()
                    if(node.normalName() in setOf("td","th"))line.append(' ')
                }
            }
            override fun tail(node: Node,level: Int) {
                if(node is Element) {
                    if(node.isBlock)flush()
                    val change=depthChange(node,doc.body(),::quote)
                    if(change!=0){flush();depth-=change}
                }
            }
        },doc.body())
        flush();return lines.joinToString("\n")
    }

    private fun comparisonSpace(char: Char)=char.isWhitespace() || char=='\u200B' || char=='\uFEFF'
    private fun contentLength(text: String)=text.count{!comparisonSpace(it) && it!='\uFFFC'}

    private class RunBuffer(val depth: Int) {
        val text=StringBuilder()
        val inlineBoundaries=mutableSetOf<Int>()
        val linkEnds=mutableMapOf<Int, String>()
        var characters=0
    }

    private class Runs(private val header: (String)->Boolean,private val normalizeHeader: (String)->String) {
        private val buffers=mutableListOf<RunBuffer>()
        fun line(source: String,structuralDepth: Int,boundaries: Set<Int> = emptySet(),links: Map<Int, String> = emptyMap()) {
            var text=source.trim();var depth=structuralDepth
            while(text.startsWith('>')){depth++;text=text.drop(1).trimStart()}
            text=text.replace('\u00a0',' ').replace("\uFFFC","").replace(Regex("[\\s\\u200B\\uFEFF]+")," ").trim()
            if(text.isEmpty())return
            if(header(text))text=normalizeHeader(text.replace(Regex("\\s+:$"),":"))
            val buffer=buffers.lastOrNull()?.takeIf{it.depth==depth}?:RunBuffer(depth).also{buffers.add(it)}
            val characters=contentLength(text)
            val removedPrefixes=depth-structuralDepth
            boundaries.forEach{position->
                val relative=position-removedPrefixes
                if(relative in 1 until characters)buffer.inlineBoundaries.add(buffer.characters+relative)
            }
            for ((position, target) in links) {
                val relative = position - removedPrefixes
                if (relative in 1..characters) buffer.linkEnds[buffer.characters + relative] = target
            }
            if(buffer.text.isNotEmpty())buffer.text.append(' ')
            buffer.text.append(text)
            buffer.characters+=characters
        }
        fun result()=buffers.map{Run(it.depth,it.text.toString(),it.inlineBoundaries.toSet(),it.linkEnds.toMap())}
    }
    fun plain(source: String,header: (String)->Boolean,normalizeHeader: (String)->String={it}): List<Run> {
        val runs=Runs(header,normalizeHeader)
        source.lineSequence().forEach{runs.line(it,0)}
        return runs.result()
    }
    fun html(source: Element,header: (String)->Boolean,isQuote: (Element)->Boolean,
        normalizeHeader: (String)->String={it}): List<Run> {
        val root=source.clone()
        root.select("head,style,script,noscript,[hidden]").remove()
        root.select("[style]").filter{it.attr("style").contains(Regex("(?i)(display\\s*:\\s*none|visibility\\s*:\\s*hidden)"))}.forEach{it.remove()}
        // Associate each optional destination with the last visible character of its own label.
        // Text-node identity also works for links spanning formatting elements or block lines.
        val destinations = mutableMapOf<TextNode, String>()
        for (anchor in root.select("a[href]")) {
            val target = HtmlMail.link(anchor.attr("href")) ?: continue
            val end = anchor.nodeStream(TextNode::class.java)
                .filter { contentLength(it.text()) > 0 }.reduce { _, last -> last }.orElse(null)
            if (end != null) destinations[end] = target
        }
        val runs=Runs(header,normalizeHeader);val line=StringBuilder();var depth=0
        val inlineBoundaries=mutableSetOf<Int>()
        val lineLinks = mutableMapOf<Int, String>()
        var lineCharacters=0
        var previousTextParent: Node?=null
        fun append(node: TextNode) {
            val fragment=node.text()
            val characters=contentLength(fragment)
            if(characters>0) {
                val parent=node.parentNode()
                if(lineCharacters>0 && parent!==previousTextParent)inlineBoundaries.add(lineCharacters)
                lineCharacters+=characters
                destinations[node]?.let { lineLinks[lineCharacters] = it }
                previousTextParent=parent
            }
            line.append(fragment)
        }
        fun flush() {
            runs.line(line.toString(),depth,inlineBoundaries,lineLinks)
            line.setLength(0)
            inlineBoundaries.clear()
            lineLinks.clear()
            lineCharacters=0
            previousTextParent=null
        }
        NodeTraversor.traverse(object: NodeVisitor {
            override fun head(node: Node,level: Int) {
                if(node is TextNode)append(node)
                if(node is Element) {
                    val change=depthChange(node,root,isQuote)
                    if(change!=0){flush();depth+=change}
                    if(node.normalName() in blocks)flush()
                }
            }
            override fun tail(node: Node,level: Int) {
                if(node is Element) {
                    if(node.isBlock || node.normalName()=="br")flush()
                    val change=depthChange(node,root,isQuote)
                    if(change!=0){flush();depth-=change}
                }
            }
        },root)
        flush()
        return runs.result()
    }

    /** Compare each quote level, allowing inline spacing and destinations printed after their HTML label. */
    fun matches(expected: List<Run>,actual: List<Run>): Boolean =
        expected.size==actual.size && expected.indices.all{index->
            val plain=expected[index];val html=actual[index]
            plain.depth==html.depth && sameText(plain.text,html)
        }

    private fun skipSpace(value: String, start: Int): Int {
        var index = start
        while (index < value.length && comparisonSpace(value[index])) index++
        return index
    }

    // Compare the printed URI reference with this anchor, including its raw path, query
    // and fragment. The label can be followed by a full URL, //authority/path or /path.
    // Using the known length also keeps parentheses inside the URI unambiguous.
    private fun annotationEnd(value: String, start: Int, target: String): Int? {
        val open = skipSpace(value, start)
        if (value.getOrNull(open) != '(') return null
        val url = skipSpace(value, open + 1)
        val targetOffset = if (value.getOrNull(url) == '/') {
            val uri = URI(target) // Already validated by HtmlMail.link.
            if (!uri.scheme.equals("http", true) && !uri.scheme.equals("https", true)) return null
            val authority = uri.rawAuthority ?: return null
            val afterScheme = uri.scheme.length + 1
            if (value.startsWith("//", url)) afterScheme else afterScheme + 2 + authority.length
        } else 0
        val length = target.length - targetOffset
        if (!value.regionMatches(url, target, targetOffset, length)) return null
        val close = skipSpace(value, url + length)
        return if (value.getOrNull(close) == ')') close + 1 else null
    }

    private fun sameText(plain: String,run: Run): Boolean {
        val html = run.text
        if(plain==html)return true
        var plainIndex=0
        var htmlIndex=0
        var characters=0
        while(true) {
            run.linkEnds[characters]?.let { target ->
                val end = annotationEnd(plain, plainIndex, target)
                if (end != null) {
                    // Literal parenthesized URLs in the displayed HTML are part of the message.
                    if (annotationEnd(html, htmlIndex, target) == null || annotationEnd(plain, end, target) != null)
                        plainIndex = end
                }
            }
            val plainStart=plainIndex
            val htmlStart=htmlIndex
            while(plainIndex<plain.length && comparisonSpace(plain[plainIndex]))plainIndex++
            while(htmlIndex<html.length && comparisonSpace(html[htmlIndex]))htmlIndex++
            if((plainIndex>plainStart)!=(htmlIndex>htmlStart) && characters !in run.inlineBoundaries)return false
            if(plainIndex==plain.length || htmlIndex==html.length)return plainIndex==plain.length && htmlIndex==html.length
            if(plain[plainIndex]!=html[htmlIndex])return false
            plainIndex++
            htmlIndex++
            characters++
        }
    }
}
