package ru.liftzip.mail

import jakarta.mail.Session
import jakarta.mail.Multipart
import jakarta.mail.internet.MimeMessage
import org.json.JSONObject
import org.jsoup.Jsoup
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.Properties

class QuoteBoundaryCompatibilityTest {
    private val recentHeader="понедельник, 30 ноября 2026 г. в 10:30 +09:00 от Коллега <colleague@example.com>:"
    private val oldHeader="On Fri, 27 Nov 2026, Author <author@example.com> wrote:"
    private val oldPlain="*Исходный заказ*\nКаталог (https://example.com/item)"
    private val oldHtml="<p><b>Исходный заказ</b></p><p><a href='https://example.com/item'>Каталог</a></p>"
    private val replyPlain="Цена согласована\n\n$oldHeader\n"+oldPlain.lineSequence().joinToString("\n"){"> $it"}
    private val replyHtml="<p>Цена согласована</p><div class='gmail_attr'>${ComposeContent.escaped(oldHeader)}</div>"+
        "<blockquote class='gmail_quote'>$oldHtml</blockquote>"
    private val account=MailAccount("a","Author","author@example.com",provider=Provider.REG,imapHost="imap.example.com",smtpHost="smtp.example.com")
    private val session=Session.getInstance(Properties())
    private val mime=OutgoingMime{error("No attachment access")}

    private fun analyze(plain: String,html: String)=HtmlMail.analyzeHistory(HtmlMail.cleanSource(html),ConversationText.parse(plain))

    @Test fun outerMailRuCitationIsFoundEvenWhenItContainsAnotherClientsProviderMarker() {
        val plain="Передал\n\n$recentHeader\n"+replyPlain.lineSequence().joinToString("\n"){"> $it"}
        val html="<p>Передал</p><div>${ComposeContent.escaped(recentHeader)}</div>"+
            "<blockquote style='border-left:1px solid blue'>$replyHtml</blockquote>"
        val result=analyze(plain,html)
        assertTrue(result.reason.toString(),result.separateHistory)
        assertEquals("Передал",Jsoup.parse(result.currentHtml).text())
        assertEquals(2,Jsoup.parse(result.quotedHtml).select("blockquote").size)
        assertEquals("Исходный заказ",Jsoup.parse(result.quotedHtml).select("b").text())
        assertFalse(analyze(plain,html+"<p>Новый ответ после истории</p>").separateHistory)
        assertFalse(analyze(plain,html.replace("Цена согласована","Цена изменилась")).separateHistory)
    }

    @Test fun aProviderGroupWithAnInternalHeaderAndRealBlockquoteIsOneCitation() {
        val groupedReplyHtml="<p>Цена согласована</p><div class='gmail_quote'>"+
            "<div class='gmail_attr'>${ComposeContent.escaped(oldHeader)}</div><blockquote class='gmail_quote'>$oldHtml</blockquote></div>"
        val result=analyze(replyPlain,groupedReplyHtml)
        assertTrue(result.reason.toString(),result.separateHistory)
        assertEquals("Цена согласована",Jsoup.parse(result.currentHtml).text())
        assertEquals("Исходный заказ",Jsoup.parse(result.quotedHtml).select("b").text())
        assertFalse(analyze(replyPlain,groupedReplyHtml.replace("author@example.com","someone@example.com")).separateHistory)
        assertFalse(analyze(replyPlain,groupedReplyHtml.replace("Каталог</a>","Иная ссылка</a>")).separateHistory)

        val plain="Передал\n\n$recentHeader\n"+replyPlain.lineSequence().joinToString("\n"){"> $it"}
        val html="<p>Передал</p><div class='gmail_attr'>${ComposeContent.escaped(recentHeader)}</div>"+
            "<blockquote class='gmail_quote'>$groupedReplyHtml</blockquote>"
        val nested=analyze(plain,html)
        assertTrue(nested.reason.toString(),nested.separateHistory)
        assertEquals("Передал",Jsoup.parse(nested.currentHtml).text())
        assertEquals(2,Jsoup.parse(nested.quotedHtml).select("blockquote").size)
    }

    @Test fun aLayoutBorderDoesNotMaskTheActualProviderCitation() {
        val html="<div style='border-left:3px solid green'>$replyHtml</div>"
        val result=analyze(replyPlain,html)
        assertTrue(result.reason.toString(),result.separateHistory)
        assertEquals("Цена согласована",Jsoup.parse(result.currentHtml).text())
    }

    @Test fun outgoingReplyContainsItsAttributionAndWholeHistoryInOneActualCitation() {
        var source=MailItem("source","a",sender="Коллега",senderEmail="colleague@example.com",recipients=account.email,
            subject="Заказ",body=replyPlain,date=1_800_000_000_000L,htmlBody=replyHtml,
            headers=MessageHeaders("<source@example.com>"))
        repeat(3){index->
            val draft=ComposeDraft(id="reply-$index",accountId="a",to="colleague@example.com",subject="Re: Заказ",
                body="Передал $index",quote=ComposeContent.quote(source,"reply"))
            val message=mime.build(session,account,draft).message
            val wire=MimeMessage(session,ByteArrayOutputStream().also{message.writeTo(it)}.toByteArray().inputStream())
            val decoded=MimeReader().read(wire)
            val page=Jsoup.parse(decoded.html)
            val citation=page.selectFirst("blockquote.gmail_quote")!!
            assertEquals(draft.quote!!.attribution(),citation.children().first()!!.text())
            assertTrue(citation.children().first()!!.hasClass("gmail_attr"))
            assertEquals(index+2,page.select("blockquote").size)
            citation.remove()
            assertEquals("Передал $index",page.body().text())

            val conversation=ConversationText.parse(decoded.text)
            val analysis=HtmlMail.analyzeHistory(decoded.html,conversation)
            assertTrue(analysis.reason.toString(),analysis.separateHistory)
            assertEquals(index+2,conversation.messages.size)
            assertEquals("Передал $index",Jsoup.parse(analysis.currentHtml).text())
            assertEquals("https://example.com/item",Jsoup.parse(analysis.quotedHtml).selectFirst("a[href]")!!.attr("href"))
            source=source.copy(id="received-$index",body=decoded.text,htmlBody=decoded.html,headers=ReplyHeaders.read(wire))
        }
    }

    @Test fun pastedGroupAndContainedAttributionDoNotAddAQuotationLevelToThePlainAlternative() {
        for(html in listOf(
            "<p>Ответ</p><div class='gmail_quote'><div class='gmail_attr'>${ComposeContent.escaped(oldHeader)}</div><blockquote>$oldHtml</blockquote></div>",
            "<p>Ответ</p><blockquote class='gmail_quote'><div class='gmail_attr'>${ComposeContent.escaped(oldHeader)}</div>$oldHtml</blockquote>"
        )) {
            val draft=ComposerHtml.replace(ComposeDraft(accountId="a"),html)
            val rendered=ComposeContent.render(draft)
            assertTrue(rendered.plain.lines().contains(oldHeader))
            assertTrue(rendered.plain.lines().contains("> Исходный заказ"))
            assertFalse(rendered.plain.lines().contains("> > Исходный заказ"))
            assertTrue(analyze(rendered.plain,rendered.html).separateHistory)
        }
    }

    @Test fun previouslySavedReplyDraftKeepsItsStructuredEditorState() {
        val source=MailItem("source","a",sender="Коллега",senderEmail="colleague@example.com",recipients=account.email,
            subject="Заказ",body=replyPlain,date=1_800_000_000_000L,htmlBody=replyHtml)
        val draft=ComposeDraft(id="existing",accountId="a",to="colleague@example.com",subject="Re: Заказ",
            body="Передал",quote=ComposeContent.quote(source,"reply"))
        val message=mime.build(session,account,draft,MimePurpose.DRAFT,1).message
        val mixed=message.content as Multipart
        val alternatives=mixed.getBodyPart(0).content as Multipart
        val legacy=Jsoup.parse(ComposeContent.render(draft).html)
        legacy.outputSettings().prettyPrint(false)
        val quote=legacy.selectFirst("blockquote.gmail_quote")!!
        quote.children().firstOrNull()?.takeIf{it.hasClass("gmail_attr")}?.let{quote.before(it)}
        alternatives.getBodyPart(1).setContent(legacy.outerHtml(),"text/html; charset=UTF-8")
        message.setContent(mixed)
        message.saveChanges()
        val decoded=MimeReader().read(MimeMessage(session,ByteArrayOutputStream().also{message.writeTo(it)}.toByteArray().inputStream()))
        assertEquals(draft.quote,decoded.composer?.quote)
        assertEquals(draft.body,decoded.composer?.text)
    }

    @Test fun pastedHistoryInAnExistingDraftCanRecoverItsOldPlainProjection() {
        val grouped="<p>Ответ</p><div class='gmail_quote'><div class='gmail_attr'>${ComposeContent.escaped(oldHeader)}</div><blockquote>$oldHtml</blockquote></div>"
        val draft=ComposerHtml.replace(ComposeDraft(id="pasted",accountId="a",to="colleague@example.com",subject="Заказ"),grouped)
        val oldPlain="Ответ\n> $oldHeader\n> > Исходный заказ\n> > Каталог (https://example.com/item)"
        val message=mime.build(session,account,draft,MimePurpose.DRAFT,1).message
        val mixed=message.content as Multipart
        val alternatives=mixed.getBodyPart(0).content as Multipart
        alternatives.getBodyPart(0).setContent(oldPlain,"text/plain; charset=UTF-8")
        val metadata=JSONObject(ComposeCodec.draftMetadata(draft)).put("text",oldPlain).toString()
        mixed.getBodyPart(1).setContent(metadata,"${ComposeCodec.MIME}; charset=UTF-8")
        message.setContent(mixed)
        message.saveChanges()
        val decoded=MimeReader().read(MimeMessage(session,ByteArrayOutputStream().also{message.writeTo(it)}.toByteArray().inputStream()))
        assertEquals(draft.bodyHtml,decoded.composer?.bodyHtml)
    }
}
