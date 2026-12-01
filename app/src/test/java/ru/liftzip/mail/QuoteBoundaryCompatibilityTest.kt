package ru.liftzip.mail

import jakarta.mail.Session
import jakarta.mail.Multipart
import jakarta.mail.internet.MimeBodyPart
import jakarta.mail.internet.MimeMessage
import jakarta.mail.internet.MimeMultipart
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

    @Test fun savedSentReplyWithAnAdjacentInlineLinkFoldsTheCompleteNestedMimeHistory() {
        val outer="On Tue, 10 Mar 2026 12:00:00 +0300, Reviewer <reviewer@example.com> wrote:"
        val inner="понедельник, 9 марта 2026\u202fг. в 9:15 +03:00 от Author <author@example.com>:"
        val url="https://example.com/catalog?id=42"
        val plain="Подтвердил\n\n$outer\n\n> Смета согласована\n> \n> $inner\n> \n> > \n> > 1.\n"+
            "> > Каталог: 【目录】 $url REF-42\n> > 「样品」\n> > \n> > Количество: 2"
        val html="<div>Подтвердил</div><div class='gmail_attr'>${ComposeContent.escaped(outer)}</div>"+
            "<blockquote class='gmail_quote' type='cite' style='border-left:2px solid purple'>"+
            "<div><div>Смета согласована</div><div><br></div><div><br><br><br></div><br><br>"+
            "${ComposeContent.escaped(inner)}<br><div><blockquote style='border-left:1px solid blue'>"+
            "<div><p>1.<br>Каталог: 【目录】<a href='$url'>$url</a> REF-42 「样品」</p>"+
            "<p>Количество: 2</p></div></blockquote></div></div></blockquote>"
        val message=MimeMessage(session).apply{
            setContent(MimeMultipart("alternative").apply{
                addBodyPart(MimeBodyPart().apply{setText(plain,"UTF-8")})
                addBodyPart(MimeBodyPart().apply{setContent(html,"text/html; charset=UTF-8")})
            })
            saveChanges()
        }
        val raw=ByteArrayOutputStream().also{message.writeTo(it)}.toByteArray()
        val decoded=MimeReader().read(MimeMessage(session,raw.inputStream()))
        val (parsed,history)=ReaderAnalysisCache().prepare(ReaderAnalysisCache.Key("saved-sent",decoded.text,decoded.html,1))
        assertTrue(history.reason.toString(),history.separateHistory)
        assertEquals(2,parsed.messages.size)
        assertEquals("Подтвердил",Jsoup.parse(history.currentHtml).text())
        for(expanded in listOf(false,true)) {
            val page=Jsoup.parse(UnifiedReaderDocument.assemble(history.currentHtml,history.quotedHtml,expanded,2))
            val quote=page.getElementById(UnifiedReaderDocument.HISTORY_ID)!!
            assertEquals(!expanded,quote.attr("style").contains("display:none"))
            assertEquals(url,quote.selectFirst("a[href]")!!.attr("href"))
            assertEquals(2,quote.select("blockquote").size)
            assertTrue(quote.text().contains("Количество: 2"))
        }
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
