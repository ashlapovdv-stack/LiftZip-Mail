package ru.liftzip.mail

import jakarta.mail.Multipart
import jakarta.mail.Session
import jakarta.mail.internet.MimeMessage
import org.jsoup.Jsoup
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.Properties

class ReplyDeliveryTest {
    private val session = Session.getInstance(Properties())
    private val account = MailAccount("a", "Автор", "author@example.org", provider = Provider.REG,
        imapHost = "imap.example.org", smtpHost = "smtp.example.org")
    private val url = "https://example.org/items?ref=123&lang=zh"
    private val heading = "среда, 4 ноября 2026 г. в 12:03 +03:00 от Автор <author@example.org>:"
    private val rows = (1..18).map { "Строка №$it 【样品】" } + url + "Итого 18 позиций"
    private val source = MailItem("source", "a", sender = "Коллега", senderEmail = "sender@example.org",
        subject = "Переписка", recipients = account.email, date = 1_800_000_000_000L,
        body = "Проверено\n\n$heading\n" + rows.joinToString("\n") { "> $it" },
        htmlBody = "<div>Проверено</div><div>${ComposeContent.escaped(heading)}</div><blockquote>" +
            rows.joinToString("") { if (it == url) "<a href='$url'>$url</a>" else "<p>$it</p>" } + "</blockquote>",
        headers = MessageHeaders("<parent@example.org>", references = listOf("<root@example.org>")))
    private val draft = ComposeDraft(accountId = account.id, to = source.senderEmail, subject = "Re: Переписка",
        body = "Принято", quote = ComposeContent.quote(source, "reply"), responseTo = source.id, responseKind = "reply")

    private fun wire(d: ComposeDraft, purpose: MimePurpose = MimePurpose.SEND): MimeMessage {
        val message = OutgoingMime { error("No files") }.build(session, account, d, purpose).message
        val bytes = ByteArrayOutputStream().also { message.writeTo(it) }.toByteArray()
        return MimeMessage(session, bytes.inputStream())
    }

    @Test fun deliveredAlternativesIncludeEveryLineAndNestedLinkExactlyOnce() {
        for (purpose in listOf(MimePurpose.SEND, MimePurpose.SENT)) {
            val message = wire(draft, purpose)
            assertTrue(message.isMimeType("multipart/alternative"))
            assertEquals("<parent@example.org>", message.getHeader("In-Reply-To", null))
            assertEquals("<root@example.org> <parent@example.org>", message.getHeader("References", null))
            val parts = message.content as Multipart
            assertEquals(2, parts.count)
            assertTrue(parts.getBodyPart(0).isMimeType("text/plain"))
            assertTrue(parts.getBodyPart(1).isMimeType("text/html"))
            val plain = parts.getBodyPart(0).content as String
            val html = parts.getBodyPart(1).content as String
            val page = Jsoup.parse(html)
            assertEquals(2, page.select("blockquote").size)
            assertEquals(url, page.select("blockquote blockquote a").single().attr("href"))
            for (line in rows + listOf("Проверено", "Принято")) {
                assertEquals(1, Regex.escape(line).toRegex().findAll(plain).count())
                assertEquals(1, Regex.escape(line).toRegex().findAll(page.text()).count())
            }
            assertTrue(plain.lines().contains("> > Итого 18 позиций"))
            assertFalse(html.contains("mail-history-toggle"))
            assertFalse(html.contains("liftzip.invalid"))
            assertFalse(html.contains("Исключить цитату"))
            val decoded = MimeReader().read(message)
            val parsed = ConversationText.parse(decoded.text)
            assertEquals(2, parsed.messages.size)
            assertTrue(HtmlMail.analyzeHistory(decoded.html, parsed).separateHistory)
        }
    }

    @Test fun newAttributionIsRussianAndTheOuterCitationIsBlue() {
        val decoded = MimeReader().read(wire(draft))
        val outer = Jsoup.parse(decoded.html).selectFirst("blockquote")!!
        val title = outer.selectFirst(".gmail_attr")!!.text()
        assertTrue(title.contains("от Коллега <sender@example.org>"))
        assertTrue(Regex("""[+-]\d{2}:\d{2} от """).containsMatchIn(title))
        assertTrue(decoded.text.lines().contains(title))
        assertFalse(decoded.text.contains("wrote:"))
        assertTrue(outer.attr("style").contains("#0077ff"))
    }

    @Test fun excludingHistoryRemovesBothVersionsButKeepsTheThread() {
        val message = wire(draft.copy(quoteIncluded = false))
        val decoded = MimeReader().read(message)
        assertEquals("Принято", decoded.text.trim())
        assertEquals("Принято", Jsoup.parse(decoded.html).text())
        assertEquals("<parent@example.org>", message.getHeader("In-Reply-To", null))
    }

    @Test fun olderServerDraftRetainsEditableTextButAnExternalEditWins() {
        val message = wire(draft, MimePurpose.DRAFT)
        val mixed = message.content as Multipart
        val parts = mixed.getBodyPart(0).content as Multipart
        val oldDate = java.text.SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss Z", java.util.Locale.US)
            .format(java.util.Date(source.date))
        val oldTitle = "On $oldDate, Коллега <sender@example.org> wrote:"
        val title = draft.quote!!.attribution()
        val plain = (parts.getBodyPart(0).content as String).replace(title, oldTitle)
        // Construct the earlier layout as it was sent, without 0.5.85 quote styles.
        val oldRussian = ComposeContent.render(draft,legacyReplyLayout=false,compact=false).html
        val html = oldRussian
            .replace(ComposeContent.escaped(title), ComposeContent.escaped(oldTitle))
            .replace("#0077ff", "#a58ac7")
        fun read(content: String, text: String = plain): DecodedMail {
            parts.getBodyPart(0).setContent(text, "text/plain; charset=UTF-8")
            parts.getBodyPart(1).setContent(content, "text/html; charset=UTF-8")
            mixed.getBodyPart(0).setContent(parts)
            message.setContent(mixed)
            message.saveChanges()
            val bytes = ByteArrayOutputStream().also { message.writeTo(it) }.toByteArray()
            return MimeReader().read(MimeMessage(session, bytes.inputStream()))
        }
        val russianDraft = read(oldRussian, plain.replace(oldTitle, title))
        assertEquals(draft.quote, russianDraft.composer?.quote)
        val restored = read(html)
        assertEquals(draft.body, restored.composer?.text)
        assertEquals(draft.quote, restored.composer?.quote)
        assertNull(read(html.replace("Принято", "Другое решение")).composer)
    }
}
