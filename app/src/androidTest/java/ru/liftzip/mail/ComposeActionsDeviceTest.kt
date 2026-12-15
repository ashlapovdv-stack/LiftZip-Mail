package ru.liftzip.mail

import androidx.activity.ComponentActivity
import androidx.compose.runtime.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class ComposeActionsDeviceTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()
    private val app = InstrumentationRegistry.getInstrumentation().targetContext
    private val account = MailAccount("contact-test", "Sender", "sender@example.com",
        provider = Provider.REG, imapHost = "imap.example.com", smtpHost = "smtp.example.com")
    private var draft by mutableStateOf(ComposeDraft(accountId = account.id, subject = "Заказ с фото",
        to = "first@example.com", body = "Первая строка\nВторая строка"))
    private var deleted = 0

    private fun openEditor() {
        rule.setContent {
            MailTheme {
                ComposeScreen(draft, UiState(accounts = listOf(account)), { draft = it },
                    { error("Unexpected navigation") }, { deleted++ }, { error("Unexpected send") }, {}, {}, {})
            }
        }
    }

    private fun screenshot(name: String) {
        rule.waitForIdle()
        val frame = requireNotNull(InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot())
        try {
            app.openFileOutput(name, 0).use {
                check(frame.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it))
            }
        } finally { frame.recycle() }
    }

    @Test fun toolbarDeleteCanBeCancelledAndConfirmed() {
        openEditor()
        val remove = rule.onNodeWithContentDescription("Удалить черновик")
        remove.assertIsDisplayed().performClick()
        rule.onNodeWithText("Отмена").performClick()
        rule.onNodeWithTag("compose-Тема").assertTextContains("Заказ с фото")
        rule.runOnIdle {
            assertEquals(0, deleted)
            assertEquals("Первая строка\nВторая строка", draft.body)
        }
        remove.performClick()
        rule.onNodeWithText("Удалить").performClick()
        rule.runOnIdle { assertEquals(1, deleted) }
    }

    @Test fun newContactValidatesAddressesAndDeletionRequiresConfirmation() {
        val book = ContactStore(app)
        val name = "Ирина Миронова"
        val emails = listOf("irina@example.com", "work@example.org")
        val initial = book.all().map { it.id }.toSet()
        check(book.all().none { it.name == name })
        try {
            openEditor()
            rule.onNodeWithContentDescription("Адресная книга").performClick()
            rule.onNodeWithContentDescription("Добавить контакт").performClick()
            rule.onNodeWithContentDescription("Удалить контакт").assertDoesNotExist()
            rule.onNodeWithTag("contact-name").performClick().performTextInput(name)
            val addresses = rule.onNodeWithTag("contact-addresses")
            addresses.performClick().performTextReplacement("invalid")
            rule.onNodeWithText("Сохранить").assertIsDisplayed().performClick()
            rule.onNodeWithText("Укажите имя и корректные адреса электронной почты").assertIsDisplayed()
            addresses.performTextReplacement(emails.joinToString("\n"))
            if (initial.isEmpty()) screenshot("contact-new.png")
            rule.onNodeWithText("Сохранить").assertIsDisplayed().performClick()
            rule.waitUntil(10_000) {
                rule.onAllNodesWithContentDescription("Изменить контакт $name").fetchSemanticsNodes().isNotEmpty()
            }
            val saved = book.all().single { it.name == name }
            assertEquals(emails, saved.emails)
            rule.onNodeWithContentDescription("Изменить контакт $name").performClick()
            rule.onNodeWithTag("contact-addresses").assertTextContains(emails.joinToString("\n"))
            if (initial.isEmpty()) screenshot("contact-edit.png")
            val trash = rule.onNodeWithContentDescription("Удалить контакт")
            trash.assertIsDisplayed().performClick()
            rule.onNodeWithText("Оставить").performClick()
            assertTrue(book.all().any { it.id == saved.id })
            trash.performClick()
            rule.onNodeWithText("Удалить").performClick()
            rule.waitUntil(10_000) {
                rule.onAllNodesWithTag("contact-name").fetchSemanticsNodes().isEmpty() &&
                    rule.onAllNodesWithContentDescription("Изменить контакт $name").fetchSemanticsNodes().isEmpty()
            }
            assertFalse(book.all().any { it.id == saved.id })
            rule.runOnIdle { assertEquals("first@example.com", draft.to); assertEquals(0, deleted) }
        } finally {
            book.all().filter { it.id !in initial && it.name == name && it.emails == emails }.forEach { book.delete(it.id) }
            book.close()
        }
    }

    @Test fun searchEditAndChooseOneOfSeveralAddresses() {
        val people = listOf(
            MailContact(name = "Анна Соколова", emails = listOf("anna@example.com")),
            MailContact(name = "Борис Орлов", emails = listOf("boris@example.com", "office@example.org")),
            MailContact(name = "Марина Александрова", emails = listOf("marina.aleksandrova@engineering.example.org"))
        )
        val book = ContactStore(app)
        try {
            people.forEach(book::save)
            openEditor()
            rule.onNodeWithContentDescription("Адресная книга").performClick()
            rule.waitUntil(10_000) { rule.onAllNodesWithText("Борис Орлов").fetchSemanticsNodes().isNotEmpty() }
            rule.onNodeWithText(people.last().emails.first()).assertIsDisplayed()
            if (book.all().size == people.size) screenshot("contact-picker.png")
            rule.onNodeWithTag("contact-search").performTextInput("office@")
            rule.onNodeWithText("Анна Соколова").assertDoesNotExist()
            rule.onNodeWithText("Борис Орлов").assertIsDisplayed()
            rule.onNodeWithContentDescription("Очистить поиск").performClick()
            rule.onNodeWithContentDescription("Изменить контакт Анна Соколова").performClick()
            rule.onNodeWithTag("contact-name").performTextReplacement("Анна")
            rule.onNodeWithText("Сохранить").performClick()
            rule.waitUntil(10_000) {
                rule.onAllNodesWithTag("contact-name").fetchSemanticsNodes().isEmpty() &&
                    rule.onAllNodesWithText("Анна").fetchSemanticsNodes().isNotEmpty()
            }
            rule.onNodeWithText("Борис Орлов").performClick()
            rule.onNodeWithText("office@example.org").performClick()
            rule.runOnIdle {
                assertEquals("first@example.com, office@example.org", draft.to)
                assertEquals("Анна", book.all().first { it.id == people.first().id }.name)
                assertEquals(0, deleted)
            }
        } finally {
            people.forEach { book.delete(it.id) }
            book.close()
        }
    }
}
