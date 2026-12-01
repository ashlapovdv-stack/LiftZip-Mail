package ru.liftzip.mail

import org.jsoup.nodes.Comment
import org.jsoup.nodes.Element
import org.jsoup.nodes.Node
import org.jsoup.nodes.TextNode
import org.jsoup.select.NodeTraversor
import org.jsoup.select.NodeVisitor

/** Exact content/depth evidence for MIME alternatives: > markers and blockquotes encode the same structure. */
internal object QuoteStructure {
    data class Run(val depth: Int,val text: String)
    private val blocks=setOf("br","p","div","tr","li","blockquote","h1","h2","h3","h4","h5","h6","hr")
    const val PROVIDER_SELECTOR=".gmail_quote,.yahoo_quoted,.protonmail_quote"
    fun providerBoundary(element: Element)=element.hasClass("gmail_quote") ||
        element.hasClass("yahoo_quoted") || element.hasClass("protonmail_quote")
    fun genericBoundary(element: Element): Boolean=element.normalName()=="blockquote" ||
        element.attr("type").equals("cite",true) || element.attr("style").split(';').any{declaration->
            val parts=declaration.split(':',limit=2)
            parts.size==2 && parts[0].trim().lowercase() in setOf("border-left","border-inline-start") &&
                parts[1].trim().isNotEmpty() && !parts[1].trim().equals("none",true)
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
    private class Runs(private val header: (String)->Boolean,private val normalizeHeader: (String)->String) {
        val values=mutableListOf<Run>()
        fun line(source: String,structuralDepth: Int) {
            var text=source.trim();var depth=structuralDepth
            while(text.startsWith('>')){depth++;text=text.drop(1).trimStart()}
            text=text.replace('\u00a0',' ').replace("\uFFFC","").replace(Regex("[\\s\\u200B\\uFEFF]+")," ").trim()
            if(text.isEmpty())return
            if(header(text))text=normalizeHeader(text.replace(Regex("\\s+:$"),":"))
            val previous=values.lastOrNull()
            if(previous?.depth==depth)values[values.lastIndex]=previous.copy(text=previous.text+" "+text)
            else values+=Run(depth,text)
        }
    }
    fun plain(source: String,header: (String)->Boolean,normalizeHeader: (String)->String={it}): List<Run> {
        val runs=Runs(header,normalizeHeader)
        source.lineSequence().forEach{runs.line(it,0)}
        return runs.values
    }
    fun html(source: Element,header: (String)->Boolean,isQuote: (Element)->Boolean,linkTargets: Boolean=false,normalizeHeader: (String)->String={it}): List<Run> {
        val root=source.clone()
        root.select("head,style,script,noscript,[hidden]").remove()
        root.select("[style]").filter{it.attr("style").contains(Regex("(?i)(display\\s*:\\s*none|visibility\\s*:\\s*hidden)"))}.forEach{it.remove()}
        if(linkTargets)root.select("a[href]").forEach{a->HtmlMail.link(a.attr("href"))?.let{url->if(a.text().trim()!=url)a.appendText(" ($url)")}}
        val runs=Runs(header,normalizeHeader);val line=StringBuilder();var depth=0
        fun flush(){runs.line(line.toString(),depth);line.setLength(0)}
        NodeTraversor.traverse(object: NodeVisitor {
            override fun head(node: Node,level: Int) {
                if(node is TextNode)line.append(node.text())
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
        return runs.values
    }
}
