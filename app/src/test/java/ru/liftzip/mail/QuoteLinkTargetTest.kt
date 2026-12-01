package ru.liftzip.mail

import jakarta.mail.Session
import jakarta.mail.internet.MimeMessage
import org.jsoup.Jsoup
import org.junit.Assert.*
import org.junit.Test
import java.util.Properties

class QuoteLinkTargetTest {
    private val header = "On 3 May 2026, Editor <editor@example.com> wrote:"
    private fun analyze(plain: String, html: String): HtmlMail.HistoryAnalysis {
        val body = "Reply\n\n$header\n" + plain.lines().joinToString("\n") { "> $it" }
        val source = "<p>Reply</p><div>${ComposeContent.escaped(header)}</div><blockquote>$html</blockquote>"
        return HtmlMail.analyzeHistory(HtmlMail.cleanSource(source), ConversationText.parse(body))
    }

    @Test fun cachedSentMultipartFoldsTheForwardEnvelopeAndKeepsAllRichContent() {
        val mime = javaClass.getResourceAsStream("/forwarded-link-targets.eml")!!.use {
            MimeReader().read(MimeMessage(Session.getInstance(Properties()), it))
        }
        val (conversation, history) = ReaderAnalysisCache().prepare(ReaderAnalysisCache.Key("cached-sent", mime.text, mime.html, 1))
        assertTrue(history.reason.toString(), history.separateHistory)
        assertEquals("Approved today.", Jsoup.parse(history.currentHtml).text())
        assertEquals(2, conversation.messages.size)
        val original = Jsoup.parse(mime.html).selectFirst("blockquote")!!
        val expanded = Jsoup.parse(history.quotedHtml).selectFirst("blockquote")!!
        assertEquals(original.outerHtml(), expanded.outerHtml())
        assertEquals("minutes", expanded.selectFirst("a b")!!.text())
        assertTrue(expanded.text().endsWith("Last archived line."))
    }

    @Test fun optionalDestinationsCanBeMixedAndWrappedWithinTheSameLevel() {
        val targets = listOf("//one.example/a?x=1&y=2", "mailto:group+list@example.org", "https://two.example/doc_(v2)")
        val html = targets.mapIndexed { i, url -> "<p><a href='$url'><b>Item $i</b></a>.</p>" }.joinToString("")
        for (mask in 0 until (1 shl targets.size)) {
            for (separator in listOf(" ", "\n")) {
                val plain = targets.mapIndexed { i, url ->
                    if (mask and (1 shl i) == 0) "Item $i." else "Item $i$separator($separator$url$separator)."
                }.joinToString("\n")
                assertTrue("mask=$mask", analyze(plain, html).separateHistory)
            }
        }
    }

    @Test fun webReferencesAreCheckedAgainstTheEntireTargetOfTheirOwnAnchor() {
        val path = "/library/section_(a)/v%2F2?lang=en&part=2#details"
        val authority = "docs.example.org:8443"
        for (scheme in listOf("http", "https")) {
            val target = "$scheme://$authority$path"
            val html = "<p><a href='${ComposeContent.escaped(target)}'><b>Handbook</b></a>.</p>"
            for (ref in listOf(target, "//$authority$path", path)) {
                val result = analyze("Handbook (\n$ref\n).", html)
                assertTrue("$scheme $ref: ${result.reason}", result.separateHistory)
                assertEquals(target, Jsoup.parse(result.quotedHtml).selectFirst("a")!!.attr("href"))
            }
            for (wrong in listOf(path.replace("section", "Section"), path.replace("%2F", "/"),
                path.replace("part=2", "part=3"), path.substringBefore('#'), "//other.example.org:8443$path",
                "//$authority/wrong", "/v%2F2?lang=en&part=2#details", "section_(a)/v%2F2", "?part=2", "#details")) {
                assertFalse(wrong, analyze("Handbook ($wrong).", html).separateHistory)
            }
            val withLiteral = "<a href='$target'>Handbook</a> ($path)"
            assertFalse(analyze("Handbook", withLiteral).separateHistory)
            assertTrue(analyze("Handbook ($path) ($path)", withLiteral).separateHistory)
        }
        for (target in listOf("mailto:entry@example.org", "mailto://contacts.example/entry")) {
            assertFalse(analyze("Handbook (/entry)", "<a href='$target'>Handbook</a>").separateHistory)
        }
    }

    @Test fun theOuterSenderLineUsesTheSameLinkEvidenceAsNestedHistory() {
        val address = "editor@example.com"
        val path = "/people/card?address=$address"
        val linkedHeader = ComposeContent.escaped(header).replace(address, "<a href='https://inbox.example$path'>$address</a>")
        val printedHeader = header.replace(address, "$address ( $path )")
        for (wrapped in listOf(false, true)) {
            val quote = if (wrapped) "<section><blockquote>Earlier note</blockquote></section>" else "<blockquote>Earlier note</blockquote>"
            val html = HtmlMail.cleanSource("<p>Reply</p><p>Another paragraph</p><div>$linkedHeader</div>$quote")
            val plain = "Reply\n\nAnother paragraph\n\n$printedHeader\n> Earlier note"
            val result = HtmlMail.analyzeHistory(html, ConversationText.parse(plain))
            assertTrue("wrapped=$wrapped: ${result.reason}", result.separateHistory)
            assertEquals("Reply Another paragraph", Jsoup.parse(result.currentHtml).text())
            assertEquals("https://inbox.example$path", Jsoup.parse(result.quotedHtml).selectFirst("a")!!.attr("href"))
            assertFalse(HtmlMail.analyzeHistory(html, ConversationText.parse(plain.replace(path, "/people/card?address=other@example.com"))).separateHistory)
            assertFalse(HtmlMail.analyzeHistory(html, ConversationText.parse(plain.replace("Editor <", "Reviewer <"))).separateHistory)
        }
    }

    @Test fun anExistingTargetOnAnotherLinkOrAnotherLevelCannotConfirmAnAnnotation() {
        val a = "https://example.com/a"
        val b = "https://example.com/b"
        val html = "<p><a href='$a'>Same</a> then <a href='$b'>Same</a></p><blockquote>Same</blockquote>"
        for (plain in listOf("Same ($b) then Same\n> Same", "Same then Same ($a)\n> Same",
            "Same then Same\n> Same ($a)", "Same ($a) then Same ($b)\n> Changed")) {
            assertFalse(analyze(plain, html).separateHistory)
        }
    }

    @Test fun visibleParenthesizedUrlsAndTextAfterAnInlineReplySurvive() {
        val url = "https://example.com/item"
        val html = "<p><a href='$url'>File</a> ($url)</p>"
        assertTrue(analyze("File ($url)", html).separateHistory)
        assertTrue(analyze("File ($url) ($url)", html).separateHistory)
        assertFalse(analyze("File", html).separateHistory)
        val quoted = "<p>Reply</p><div>${ComposeContent.escaped(header)}</div><blockquote>$html</blockquote><p>My inline answer</p>"
        val conversation = ConversationText.parse("Reply\n\n$header\n> File ($url)")
        val result = HtmlMail.analyzeHistory(quoted, conversation)
        assertFalse(result.separateHistory)
        assertTrue(Jsoup.parse(result.currentHtml).text().contains("My inline answer"))
    }
}
