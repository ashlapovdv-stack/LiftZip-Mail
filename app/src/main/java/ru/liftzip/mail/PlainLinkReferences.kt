package ru.liftzip.mail

/** Webmail can print anchor destinations in a numbered appendix instead of beside each label. */
internal object PlainLinkReferences {
    private val appendix = Regex("""(?im)^Links:[ \t]*\r?\n-{3,}[ \t]*\r?\n""")
    private val definition = Regex("""^\[(\d+)]\s+(\S+)$""")
    private val reference = Regex("""(?<=\S)[ \t]+\[(\d+)]""")

    fun expand(source: String): String {
        val marker = appendix.findAll(source).lastOrNull() ?: return source
        val urls = mutableMapOf<String, String>()
        for (line in source.substring(marker.range.last + 1).trim().lineSequence()) {
            val entry = definition.matchEntire(line.trim()) ?: return source
            val target = HtmlMail.link(entry.groupValues[2]) ?: return source
            if (urls.put(entry.groupValues[1], target) != null) return source
        }
        val body = source.substring(0, marker.range.first).trimEnd()
        val result = StringBuilder()
        val used = mutableSetOf<String>()
        var copied = 0
        for (match in reference.findAll(body)) {
            val number = match.groupValues[1]
            val target = urls[number] ?: continue
            if (result.length + match.range.first - copied + target.length > source.length * 2L) return source
            result.append(body, copied, match.range.first).append(" (").append(target).append(')')
            copied = match.range.last + 1
            used.add(number)
        }
        return if (used.isNotEmpty() && used == urls.keys) result.append(body, copied, body.length).toString() else source
    }
}
