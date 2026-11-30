package ru.liftzip.mail

import android.content.res.Configuration
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.font.FontWeight
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class InboxRowAppearanceDeviceTest {
    @get:Rule val rule=createComposeRule()

    private val account=MailAccount("a","lift-zip","test@example.com",provider=Provider.REG,
        imapHost="mail.example.com",smtpHost="mail.example.com")
    private val read=MailItem("read","a",sender="Анна Иванова",senderEmail="anna@example.com",
        recipients=account.email,subject="Документы по заказу",body="Получены, спасибо",date=1_800_000_000_000L)
    private val unread=read.copy(id="unread",sender="Почта России",senderEmail="post@example.com",
        subject="Письмо в Благовещенск",unread=true,attachments=listOf(Attachment("file","notice.pdf","application/pdf",1024)))
    private val longAccount=account.copy(name="Длинное название почтового ящика")

    private fun element(id: String,tag: String)=rule.onNode(
        hasTestTag(tag) and hasAnyAncestor(hasTestTag("mail-row:$id")),useUnmergedTree=true)

    private fun textLayout(node: SemanticsNodeInteraction): TextLayoutResult {
        val results=mutableListOf<TextLayoutResult>()
        node.performSemanticsAction(SemanticsActions.GetTextLayoutResult){getResult->getResult(results)}
        return results.single()
    }

    private fun contrast(foreground: Color,background: Color): Float {
        val a=foreground.luminance()
        val b=background.luminance()
        return (maxOf(a,b)+0.05f)/(minOf(a,b)+0.05f)
    }

    @Test fun mailboxLabelsAndReadStateKeepTheSameLayoutAcrossThemes() {
        val style=mutableStateOf(MailStyle.STANDARD)
        val night=mutableStateOf(false)
        var background=Color.White
        var starred=""
        rule.setContent {
            val configuration=Configuration(LocalConfiguration.current).apply {
                uiMode=(uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or
                    (if(night.value)Configuration.UI_MODE_NIGHT_YES else Configuration.UI_MODE_NIGHT_NO)
            }
            CompositionLocalProvider(LocalConfiguration provides configuration) {
                MailTheme(style.value) {
                    val colors=MaterialTheme.colorScheme
                    val rowBackground=if(style.value==MailStyle.STANDARD)colors.surface else colors.surfaceContainer
                    SideEffect{background=rowBackground}
                    Column(Modifier.fillMaxWidth()) {
                        MailRow(read,account,{}, {},false,false,{starred=read.id},false,null,first=true)
                        MailRow(unread,longAccount,{}, {},false,false,{starred=unread.id},false,null,last=true)
                    }
                }
            }
        }
        for(dark in listOf(false,true))for(selected in MailStyle.entries) {
            rule.runOnIdle{night.value=dark;style.value=selected}
            rule.waitForIdle()
            rule.onNodeWithText("АИ",useUnmergedTree=true).assertIsDisplayed()
            rule.onNodeWithText("ПР",useUnmergedTree=true).assertIsDisplayed()
            rule.onAllNodesWithTag("unread-message-dot",useUnmergedTree=true).assertCountEquals(1)
            element(read.id,"unread-message-dot").assertDoesNotExist()

            for(message in listOf(read,unread)) {
                val avatar=element(message.id,"sender-avatar").fetchSemanticsNode().boundsInRoot
                val label=element(message.id,"mail-row-account").fetchSemanticsNode().boundsInRoot
                val sender=element(message.id,"mail-row-sender")
                val subject=element(message.id,"mail-row-subject")
                val preview=element(message.id,"mail-row-preview")
                val senderBounds=sender.fetchSemanticsNode().boundsInRoot
                val subjectBounds=subject.fetchSemanticsNode().boundsInRoot
                val previewBounds=preview.fetchSemanticsNode().boundsInRoot
                assertTrue("Mailbox label must be below its avatar",label.top>=avatar.bottom)
                assertEquals(avatar.center.x,label.center.x,1f)
                assertEquals("Sender, subject and preview must align",senderBounds.left,subjectBounds.left,1f)
                assertEquals(senderBounds.left,previewBounds.left,1f)
                assertTrue("Star must leave the full subject width available",subjectBounds.right>previewBounds.right)
                val weight=if(message.unread)FontWeight.SemiBold else FontWeight.Normal
                assertEquals(weight,textLayout(sender).layoutInput.style.fontWeight)
                assertEquals(weight,textLayout(subject).layoutInput.style.fontWeight)
                assertTrue("Preview contrast must stay readable: $selected ($dark)",
                    contrast(textLayout(preview).layoutInput.style.color,background)>=4.5f)
            }
            val dot=element(unread.id,"unread-message-dot").fetchSemanticsNode().boundsInRoot
            val unreadSender=element(unread.id,"mail-row-sender").fetchSemanticsNode().boundsInRoot
            assertTrue(dot.right<=unreadSender.left && dot.center.y in unreadSender.top..unreadSender.bottom)
            val longLabel=textLayout(element(unread.id,"mail-row-account"))
            assertEquals(longAccount.name,longLabel.layoutInput.text.text)
            assertTrue("Long account label stays on one line",longLabel.isLineEllipsized(0))
        }
        rule.onNode(hasContentDescription("В избранное") and hasAnyAncestor(hasTestTag("mail-row:read")),useUnmergedTree=true)
            .performClick()
        rule.runOnIdle{assertEquals("read",starred)}
        rule.onNodeWithContentDescription("Есть вложения").assertIsDisplayed()
    }
}
