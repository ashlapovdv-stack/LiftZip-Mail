package ru.liftzip.mail

import jakarta.mail.Session
import jakarta.mail.internet.MimeBodyPart
import jakarta.mail.internet.MimeMessage
import jakarta.mail.internet.MimeMultipart
import org.jsoup.Jsoup
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.Properties

class AttributedReplyTest {
    private val russian = "Автор письма писал(а) 2026-10-14 10:32:"
    private val english = "On Wed, 14 Oct 2026 10:32:00 +0300, Sender <sender@example.org> wrote:"
    private val older = "вторник, 13 октября 2026 г. в 09:12 +03:00 от archive@example.org:"
    private val oldest = "Коллега писал(а) 2026-10-12 18:00:"
    private val url = "https://example.org/catalog/part"
    private val history = """<p>Уточните наличие <a href='$url'>в каталоге</a></p>
        <blockquote><span>$older</span><p>Предыдущая цена</p>
        <p>$oldest</p><blockquote><h1>Модуль управления</h1></blockquote><p>Отгрузка позже</p></blockquote>"""
    private val marked = "> Уточните наличие в каталоге [1]\n> $older\n> Предыдущая цена\n> $oldest\n> МОДУЛЬ УПРАВЛЕНИЯ\n> Отгрузка позже"
    private val footer = "\n\nLinks:\n------\n[1] $url"
    private val current = "Первая строка ответа.\n\nВторая строка ответа."
    private val currentHtml = "<p>Первая строка ответа.</p><p>Вторая строка ответа.</p>"

    private fun read(plain: String, html: String): Pair<QuotedConversation, HtmlMail.HistoryAnalysis> {
        val session = Session.getInstance(Properties())
        val message = MimeMessage(session).apply {
            setContent(MimeMultipart("alternative").apply {
                addBodyPart(MimeBodyPart().apply { setText(plain, "UTF-8") })
                addBodyPart(MimeBodyPart().apply { setContent(html, "text/html; charset=UTF-8") })
            })
            saveChanges()
        }
        val bytes = ByteArrayOutputStream().also(message::writeTo).toByteArray()
        val decoded = MimeReader().read(MimeMessage(session, bytes.inputStream()))
        return ReaderAnalysisCache().prepare(ReaderAnalysisCache.Key("saved", decoded.text, decoded.html, 1))
    }

    @Test fun richReplyStaysVisibleOnEitherSideOfAnAttributedHistory() {
        for (quoteFirst in listOf(false, true)) {
            val header = if (quoteFirst) russian else english
            val attr = if (quoteFirst) "id='reply-intro'" else "class='gmail_attr'"
            val quote = "<p $attr>${ComposeContent.escaped(header)}</p><blockquote type='cite'>$history</blockquote>"
            val plain = if (quoteFirst) "$header\n\n$marked\n\n$current$footer" else "$current\n\n$header\n\n$marked$footer"
            val (conversation, result) = read(plain, "<div>" + (if (quoteFirst) quote + currentHtml else currentHtml + quote) + "</div>")
            assertTrue("quoteFirst=$quoteFirst ${result.reason}", result.separateHistory)
            assertEquals(current.replace("\n\n", " "), Jsoup.parse(result.currentHtml).text())
            for (expanded in listOf(false, true)) {
                val page = Jsoup.parse(UnifiedReaderDocument.assemble(result.currentHtml, result.quotedHtml, expanded, result.messageCount(conversation)))
                assertEquals("⋯ 3", page.getElementById("mail-history-toggle")!!.text())
                val quoted = page.getElementById(UnifiedReaderDocument.HISTORY_ID)!!
                assertEquals(!expanded, quoted.attr("style").contains("display:none"))
                assertEquals(3, quoted.select("blockquote").size)
                assertEquals(url, quoted.selectFirst("a")!!.attr("href"))
                assertEquals("Модуль управления", quoted.select("h1").text())
                assertTrue(quoted.text().endsWith("Отгрузка позже"))
                assertFalse(quoted.text().contains("строка ответа"))
            }
        }
    }

    @Test fun interleavedCommentsAndAnUnmatchedHtmlAnswerRemainInView() {
        val header = ComposeContent.escaped(english)
        val one = "<div class='gmail_attr'>$header</div><blockquote>Первый вопрос</blockquote>"
        val two = "<p>Промежуточный ответ</p><blockquote>Второй вопрос</blockquote><p>Последний ответ</p>"
        val (_, interleaved) = read("$english\n> Первый вопрос\nПромежуточный ответ\n> Второй вопрос\nПоследний ответ", one + two)
        assertFalse(interleaved.separateHistory)
        assertTrue(Jsoup.parse(interleaved.currentHtml).text().contains("Промежуточный ответ"))
        val (_, mismatch) = read("$english\n> Первый вопрос\nФинальный ответ", one + "<p>Другой ответ</p>")
        assertFalse(mismatch.separateHistory)
        assertTrue(Jsoup.parse(mismatch.currentHtml).text().contains("Другой ответ"))
    }

    @Test fun twoAuthoredParagraphsAndTheEnglishAttributionCanShareAnHtmlContainer() {
        val plain = "$current\n$english\n> Сумма с доплатой\n> $older\n>> Товар из каталога"
        val head = "<div>Первая строка ответа.<br><br>Вторая строка ответа.<br>" +
            "On Wed, 14 Oct 2026 10:32:00 +0300, <span>Sender &lt;sender@example.org&gt;</span> wrote:</div>"
        val html = head + "<blockquote><p>Сумма с доплатой</p><div>$older</div>" +
            "<blockquote>Товар из каталога</blockquote></blockquote>"
        val (conversation, result) = read(plain, html)
        assertTrue(result.reason.toString(), result.separateHistory)
        assertEquals(current.replace("\n\n", " "), Jsoup.parse(result.currentHtml).text())
        assertEquals(2, conversation.messages.size)
        assertTrue(Jsoup.parse(result.quotedHtml).text().startsWith(english))
    }

    @Test fun anHtmlOnlyMessageKeepsItsQuoteBoundariesAfterMimeDecodingAndCaching() {
        val session = Session.getInstance(Properties())
        val wire = MimeMessage(session).apply {
            setContent("<p>$russian</p><blockquote><p>Старое сообщение</p></blockquote>$currentHtml", "text/html; charset=UTF-8")
            saveChanges()
        }
        val decoded = MimeReader().read(wire)
        val key = ReaderAnalysisCache.Key("html-only", decoded.text, decoded.html, 1)
        val cache = ReaderAnalysisCache()
        val (parsed, history) = cache.prepare(key)
        assertTrue(history.reason.toString(), history.separateHistory)
        assertEquals(1, parsed.messages.size)
        assertEquals(current.replace("\n\n", " "), Jsoup.parse(history.currentHtml).text())
        assertEquals("Старое сообщение", Jsoup.parse(history.quotedHtml).select("blockquote").text())
        assertSame(history, cache.prepare(key).second)
        assertFalse(cache.prepare(key.copy(body="Самостоятельный текст другого содержания")).second.separateHistory)
    }

    @Test fun aWrongFootnoteOrDifferentQuotedItemCannotConfirmTheHistory() {
        val html = "<p>$russian</p><blockquote>$history</blockquote>$currentHtml"
        for (plain in listOf(
            "$russian\n$marked\n$current" + footer.replace(url, "https://other.example.org/wrong"),
            "$russian\n$marked\n$current$footer".replace("Предыдущая цена", "Другая цена"),
            "$russian\n$marked\n$current$footer\n[2] https://example.org/unused"
        )) {
            val (_, result) = read(plain, html)
            assertFalse(result.reason.toString(), result.separateHistory)
        }
    }
}
