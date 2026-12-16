package ru.liftzip.mail

import android.content.ClipboardManager
import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class ReaderCopyNoticeDeviceTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    @Test fun longPressShowsConfirmationWithoutMovingTheLetter() {
        val url = "https://shop.example.org/product/123456789?source=mail&ref=example"
        val mail = MailItem("copy-notice", "a", sender = "Сергей", senderEmail = "sender@example.org",
            recipients = "reader@example.org", subject = "Дисплей", body = url + "\n\nПодойдёт ли этот дисплей?",
            date = 1, contentVersion = MailContent.FORMAT_VERSION)
        var opened = 0
        rule.setContent {
            MailTheme {
                ReaderScreen(mail, null, false, emptyList(), emptySet(), {}, {}, { error("No images") },
                    { opened++ }, {}, {}, {}, {}, {})
            }
        }
        val text = "Ссылка скопирована"
        rule.waitUntil(30_000) { rule.onAllNodesWithTag("mail-body").fetchSemanticsNodes().isNotEmpty() }
        val body = rule.onNodeWithTag("mail-body")
        val before = body.fetchSemanticsNode().boundsInRoot
        val scale = rule.activity.resources.displayMetrics.density
        rule.onNodeWithText(text).assertDoesNotExist()
        // Deliver DOWN to WebView in real time, without batching the release with it.
        body.performTouchInput { down(Offset(36f * scale, 10f * scale)) }
        try {
            rule.waitUntil(6000) { rule.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() }
        } finally { body.performTouchInput { up() } }
        rule.onNodeWithText(text).assertIsDisplayed()
        rule.runOnIdle {
            assertEquals(0, opened)
            val manager = requireNotNull(rule.activity.getSystemService(ClipboardManager::class.java))
            assertEquals(url, manager.primaryClip!!.getItemAt(0).text.toString())
        }
        assertEquals(before, body.fetchSemanticsNode().boundsInRoot)
        val notice = rule.onNodeWithText(text).fetchSemanticsNode().boundsInRoot
        val header = rule.onNodeWithTag("reader-message-header").fetchSemanticsNode().boundsInRoot
        val viewport = rule.onNodeWithTag("reader-viewport").fetchSemanticsNode().boundsInRoot
        val reply = rule.onNode(hasContentDescription("Ответить на письмо") or hasContentDescription("Ответить или переслать")).fetchSemanticsNode().boundsInRoot
        assertTrue("Copy notice overlaps the message header", notice.top > header.bottom)
        assertTrue("Copy notice must be in the lower half above reply",
            notice.top > viewport.center.y && notice.bottom < reply.top)
        val frame = requireNotNull(InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot())
        try {
            rule.activity.openFileOutput("reader-copy-notice.png", 0).use {
                check(frame.compress(Bitmap.CompressFormat.PNG, 100, it))
            }
        } finally { frame.recycle() }
        rule.waitUntil(12_000) { rule.onAllNodesWithText(text).fetchSemanticsNodes().isEmpty() }
        body.assertIsDisplayed()
    }
}
