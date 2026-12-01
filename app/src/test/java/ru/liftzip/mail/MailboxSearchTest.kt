package ru.liftzip.mail

import org.junit.Assert.assertEquals
import org.junit.Test

class MailboxSearchTest {
    private fun mail(id: String, account: String, folder: String, date: Long) = MailItem(
        id = id, accountId = account, localFolder = folder, sender = "Sender", senderEmail = "sender@example.test",
        recipients = "recipient@example.test", subject = "Parts order", body = "Item AB123/BL2", date = date
    )

    @Test fun searchingFromInboxIncludesSentAndArchiveButKeepsTheAccountBoundary() {
        val items = listOf(
            mail("received", "a", "inbox", 1), mail("sent", "a", "remote-sent", 3),
            mail("old", "a", "remote-archive", 2), mail("other", "b", "inbox", 4),
            mail("hidden", "a", "inbox", 5).copy(pendingDelete = true)
        )
        assertEquals(listOf("sent", "old", "received"), MailRules.filter(items, "a", MailFolder.INBOX, "ab123").map { it.id })
        assertEquals(listOf("received"), MailRules.filter(items, "a", MailFolder.INBOX, "").map { it.id })
    }

    @Test fun remoteBodyMatchOpensTheSameLocalItemEvenWithoutACachedBody() {
        val known = mail("uid-hit", "a", "inbox", 3).copy(body = "", contentCached = false)
        val sent = mail("server-sent", "a", "remote-sent", 1).copy(uid = 3, internetMessageId = "<sent@example.test>")
        val localCopy = sent.copy(id = "local-sent", uid = 0, localFolder = "sent")
        val matches = setOf(known.id, sent.id, localCopy.id)
        assertEquals(listOf(known.id, sent.id),
            MailRules.searchResults(listOf(localCopy, known, sent), "a") { it.id in matches }.map { it.id })
    }

    @Test fun anOldSearchHitSurvivesPollingWithoutExtendingTheSyncedWindow() {
        val old = mail("old", "a", "inbox", 1).copy(uid = 2, validity = 7, contentCached = false, searchOnly = true)
        val recent = mail("recent", "a", "inbox", 2).copy(uid = 800, validity = 7)
        val before = listOf(old, recent)
        val page = InboxPage(listOf(recent), InboxHistory(800, true), 7)
        assertEquals(before, SyncRules.checkedPage(before, before, page, emptySet()))
        assertEquals(800L, InboxPaging.oldestWindowUid(before, FolderRole.INBOX))
        assertEquals(null, InboxPaging.oldestWindowUid(listOf(old), FolderRole.INBOX))
    }

}
