package ru.liftzip.mail

import org.junit.Assert.*
import org.junit.Test

class DraftExitTest {
    private val source = MailItem("origin", "a", sender="Автор", senderEmail="author@example.org",
        recipients="me@example.org", subject="RE: Вопрос", body="Вопрос", date=1,
        headers=MessageHeaders(replyTo="group@example.org"))
    private val reply = ComposeDraft(accountId="a", to="group@example.org", subject=source.subject,
        quote=ComposeContent.quote(source, "reply"), responseTo=source.id, responseKind="reply")

    @Test fun automaticFieldsAndEditorMarkupAreNotUserInput() {
        assertFalse(reply.shouldSaveOnExit())
        assertFalse(reply.copy(bodyHtml="<div><br></div>").shouldSaveOnExit())
        assertFalse(reply.copy(forwarding=ForwardPlan("a","origin",1,2,"INBOX",listOf(
            ForwardFile("inline","logo.png","image/png",7,contentId="logo")))).shouldSaveOnExit())
        assertFalse(ComposeDraft(accountId="a", bodyHtml="<br>").shouldSaveOnExit())
    }

    @Test fun changesToAnyEditableFieldAndExistingDraftsAreKept() {
        listOf(reply.copy(accountId="b"),reply.copy(to=""),reply.copy(subject="Изменил тему"),
            reply.copy(cc="copy@example.org"),reply.copy(bcc="hidden@example.org"),
            reply.copy(body="Ответ"),reply.copy(bodyHtml="<img src='cid:photo'>"),
            reply.copy(attachments=listOf(OutgoingFile("content://test","doc","text/plain",1))),
            reply.copy(quoteIncluded=false),reply.copy(timestamp=1),reply.copy(sourceDraftId="saved"),
            reply.copy(previousDeliveryUncertain=true),reply.copy(responseKind="forward")
        ).forEachIndexed { index, draft -> assertTrue("case $index",draft.shouldSaveOnExit()) }
    }
}
