package ru.liftzip.mail

import jakarta.mail.Session
import jakarta.mail.internet.MimeMessage
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.Properties

class DeepQuoteTest {
    private val url = "https://example.org/item?id=23&v=2"
    private val signature = "<div>-- </div><div>Отдел поставок</div><div>Тел. +7 000 111-22-33</div>" +
        "<div><a href='mailto:info@example.org'>info@example.org</a></div>"
    private val title = "среда, 4 ноября 2026 г. в 12:03 +03:00 от Автор &lt;author@example.org&gt;:"
    private val chain = (1..14).fold("<a href='$url'>Последняя позиция 【样品】</a>") { inner, i ->
        "<blockquote type='cite' style='margin:4px 10px 0 16px;padding-left:12px;border-left:1px solid grey'>" +
            "<div class='gmail_attr'>$title</div><p>Письмо №$i.</p>$signature$inner</blockquote>"
    }
    private fun page(html: String) = Jsoup.parse(HtmlMail.document(html, "", emptyList()).html)
    private fun assertNarrowMargins(root: Element, count: Int) {
        val quotes = root.select("blockquote")
        assertEquals(count, quotes.size)
        quotes.forEachIndexed { index, el ->
            val style = el.attr("style").replace(" ", "").lowercase()
            val border = style.substringAfterLast("border-left:").substringBefore(";")
            if (index < 2) assertTrue("visible level $index: $border", border.contains("#0077ff"))
            else {
                assertTrue("inner level $index: $border",border.startsWith("0") || border.startsWith("none"))
                assertTrue(style.substringAfterLast("margin-left:").startsWith("0"))
                assertTrue(style.substringAfterLast("padding-left:").startsWith("0"))
            }
        }
        assertEquals(url, root.select("a").single { it.text().startsWith("Последняя") }.attr("href"))
        assertTrue(root.text().contains("【样品】"))
        for(i in 1..14) assertEquals(1, root.select("p").count {it.text()=="Письмо №$i."})
    }

    @Test fun readerKeepsEveryMessageWithOnlyTwoIndents() {
        val root = page(chain)
        assertNarrowMargins(root, 14)
        assertEquals(14, root.select(".gmail_attr").count { it.attr("style").contains("color:") })
    }

    @Test fun onlyRepeatedSignaturesCollapseAndDifferentContactsStayVisible() {
        val root = page("Новое$signature$chain" + signature.replace("111-22-33","111-22-44"))
        assertEquals(14, root.select("a").count { it.text()=="Показать подпись" })
        assertEquals(1, HtmlMail.visibleText(root.html()).lines().count { it.trim()=="Тел. +7 000 111-22-33" })
        assertTrue(HtmlMail.visibleText(root.html()).contains("111-22-44"))
    }

    @Test fun deliveryHasBoundedMarginsFullHistoryAndNoViewerControls() {
        val account = MailAccount("a","Автор","author@example.org",provider=Provider.REG,
            imapHost="imap.example.org",smtpHost="smtp.example.org")
        val source = MailItem("m","a",sender="Коллега",senderEmail="user@example.org",recipients=account.email,
            subject="Письма",body=QuoteStructure.plainProjection(chain),date=1_800_000_000_000L,htmlBody=chain)
        val draft = ComposeDraft(accountId="a", to=source.senderEmail, subject="Re: Письма",
            body="Ответ",quote=ComposeContent.quote(source, "reply"))
        val session = Session.getInstance(Properties())
        for (purpose in listOf(MimePurpose.SEND, MimePurpose.SENT)) {
            val built = OutgoingMime { error("No attachment") }.build(session,account,draft,purpose).message
            val bytes = ByteArrayOutputStream().also{built.writeTo(it)}.toByteArray()
            val decoded = MimeReader().read(MimeMessage(session,bytes.inputStream()))
            val root = Jsoup.parse(decoded.html)
            assertNarrowMargins(root, 15)
            assertEquals(14,root.select("a[href^=mailto]").size)
            assertEquals(14,decoded.text.lines().count { it.contains("Тел. +7 000") })
            assertFalse(decoded.html.contains("Показать подпись"))
            assertFalse(decoded.html.contains("liftzip.invalid"))
            assertEquals(chain,draft.quote!!.html)
        }
    }

    @Test fun providerWrappersDoNotMultiplyIndentAndTableBordersAreUnchanged() {
        val style = "border-left:3px solid red;padding:6px"
        val table = "<table><tr><td style='$style'>Детали</td></tr></table>"
        val root = page("<div class='gmail_quote'><div class='gmail_attr'>$title</div>" +
            "<blockquote><div style='padding-left:12px;border-left:1px solid grey'>" +
            "<blockquote>$table</blockquote></div></blockquote></div>")
        assertEquals(style,root.selectFirst("td")!!.attr("style"))
        val inner = root.select("blockquote").last()!!
        assertTrue(inner.attr("style").substringAfterLast("border-left:").startsWith("0"))
        assertTrue(root.selectFirst("blockquote")!!.attr("style").contains("#0077ff"))
        assertEquals(2, root.select("[style]").count { it.attr("style").contains("#0077ff") })
    }

    @Test fun quotesWithTheSameWordsAreNotSignaturesAndDifferentTargetsDoNotFold() {
        val text = "<p>Получено</p><p>Тел. +7 000 111-22-33</p>"
        val different = signature.replace("mailto:info", "mailto:offers")
        val root = page(text + signature + "<blockquote>$text$different</blockquote>")
        assertTrue(root.select("a").none { it.text()=="Показать подпись" })
        assertEquals(2, root.select("p").count {it.text()=="Получено"})
        assertEquals(2, root.select("a[href^=mailto]").size)
    }

    @Test fun blockAndLineBreakSignaturesIncludeTheCompleteLinkOnExpansion() {
        val sig = "<div>--<br>Снабжение<br><a href='https://example.org'>Каталог</a><br>Тел. +7 000 111-22-33</div>"
        val source = "$sig<blockquote>Сообщение$sig<blockquote>Старое сообщение</blockquote></blockquote>"
        val collapsed = page(source)
        assertEquals(1, collapsed.select("a").count {it.text()=="Показать подпись"})
        assertTrue(HtmlMail.visibleText(collapsed.html()).contains("Старое сообщение"))
        assertEquals(1, collapsed.select("a").count { it.text()=="Каталог" })
    }

    @Test fun cachedEditorAndReaderHaveIndependentIndentsAndSignatureButtons() {
        val html = "<div>Новое</div>$signature<blockquote>Предыдущее$signature" +
            "<blockquote>Раннее$signature<a href='$url'>После подписи</a></blockquote></blockquote>"
        val cache = ReaderDocumentCache()
        val key = ReaderDocumentCache.Key("a:m",html,"",emptyList(),HtmlMail.noHistory(html),false,"#111","#fff")
        fun visible(doc: MailHtmlDocument) = Jsoup.parse(doc.html)
        val reader = cache.prepare(key)
        val editor = cache.prepare(key.copy(outerQuote=true))
        val expanded = cache.prepare(key.copy(openSignatures=setOf(1)))
        assertEquals(2,visible(reader).select("blockquote").count{it.attr("style").contains("#0077ff")})
        assertEquals(1,visible(editor).select("blockquote").count{it.attr("style").contains("#0077ff")})
        assertEquals(2,reader.signatureCount)
        assertEquals(1,visible(editor).select("a[href^=mailto]").size)
        assertEquals(2,visible(expanded).select("a[href^=mailto]").size)
        assertTrue(visible(reader).text().contains("После подписи"))
        assertEquals(url,visible(reader).select("a").single{it.text()=="После подписи"}.attr("href"))
        assertEquals("Показать подпись",visible(expanded).select("a[role=button]").first()!!.text())
        assertEquals("Скрыть подпись",visible(expanded).select("a[role=button]").last()!!.text())
        assertSame(reader,cache.prepare(key))
    }

    @Test fun plainLayersStayInOrderAndRenderingTwiceDoesNotAccumulateStyles() {
        val original="Новое письмо\n" + (1..18).joinToString("\n") { "> ".repeat(it)+"Номер $it." } +
            "\n" + "> ".repeat(18)+"https://example.org/items?ref=42"
        val html=CompactQuotes.fromText(original)
        val first=page(html)
        assertEquals(18,first.select("blockquote").size)
        assertEquals(2,first.select("blockquote").count{it.attr("style").contains("#0077ff")})
        assertEquals("https://example.org/items?ref=42",first.selectFirst("a")!!.attr("href"))
        assertEquals(1,Regex("Номер 18[.]").findAll(first.text()).count())
        val second=page(first.body().html())
        assertEquals(first.select("blockquote").map{it.attr("style")},second.select("blockquote").map{it.attr("style")})
    }
}
