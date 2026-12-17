package ru.liftzip.mail

import android.content.Intent
import android.net.Uri
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class ReplyExitDeviceTest {
    @get:Rule val ui = createEmptyComposeRule()

    @Test fun uneditedReplyIsNotSavedAndEditedReplyShowsConfirmationAboveActions() {
        val app = ApplicationProvider.getApplicationContext<MailApplication>()
        val repo = app.repository
        val account = MailAccount(name="Рабочая",email="user@example.invalid",provider=Provider.CUSTOM,
            imapHost="imap.example.invalid",smtpHost="smtp.example.invalid")
        val source = MailItem("reply-" + account.id,account.id,sender="Коллега",senderEmail="colleague@example.invalid",
            recipients=account.email,subject="Поставка",body="Стоимость согласована",date=1_800_000_000_000L,
            headers=MessageHeaders("<original@example.invalid>"),answered=true,contentVersion=MailContent.FORMAT_VERSION)
        runBlocking { repo.load() }
        val previous = repo.snapshot.value.defaultAccountId
        LocalStore(app).use { db ->
            db.putAccount(account)
            db.putMessage(source)
            try {
                runBlocking { repo.setDefaultAccount(account.id) }
                val intent = Intent(app, MainActivity::class.java).setAction(MailNotifications.REPLY)
                    .setData(Uri.parse(NotificationNavigation.uri(source.id))).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                ActivityScenario.launch<MainActivity>(intent).use { scenario ->
                    fun awaitEditor() = ui.waitUntil(20_000) {
                        ui.onAllNodesWithTag("compose-quote").fetchSemanticsNodes().isNotEmpty()
                    }
                    awaitEditor()
                    scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
                    ui.waitUntil(20_000) { ui.onAllNodesWithTag("reader-actions").fetchSemanticsNodes().isNotEmpty() }
                    // Returning to the reader consumed the notification. Recreating the
                    // Activity must not start another reply or leave a draft behind.
                    scenario.recreate()
                    ui.waitUntil(20_000) { ui.onAllNodesWithTag("reader-actions").fetchSemanticsNodes().isNotEmpty() }
                    ui.onNodeWithTag("compose-quote").assertDoesNotExist()
                    ui.onNodeWithContentDescription("Ответили").assertIsDisplayed()
                    ui.onNodeWithText("Черновик сохранён").assertDoesNotExist()
                    assertFalse(db.messages().any { it.accountId == account.id && it.localFolder == "drafts" })
                    assertFalse(db.actions().any { it.accountId == account.id && it.kind == ActionKind.APPEND_DRAFT })
                    ui.onNodeWithContentDescription("Ответить на письмо").performClick()
                    awaitEditor()
                    ui.onNodeWithTag("compose-Тема").performTextReplacement("Добавлен комментарий")
                    ui.onNodeWithContentDescription("Сохранить черновик и закрыть").performClick()
                    ui.waitUntil(20_000) { ui.onAllNodesWithText("Черновик сохранён").fetchSemanticsNodes().isNotEmpty() }
                    val notice = ui.onNodeWithText("Черновик сохранён").fetchSemanticsNode().boundsInRoot
                    val actions = ui.onNodeWithTag("reader-actions").fetchSemanticsNode().boundsInRoot
                    assertTrue("Notice $notice overlaps footer $actions", notice.bottom < actions.top)
                    assertTrue(db.messages().any { it.accountId == account.id && it.subject == "Добавлен комментарий" })
                    assertFalse(db.actions().any { it.accountId == account.id && it.kind == ActionKind.SEND })
                    saveDeviceScreenshot(ui,"reply-notice")
                }
            } finally {
                runBlocking { repo.setDefaultAccount(previous); repo.removeAccount(account.id) }
            }
        }
    }
}
