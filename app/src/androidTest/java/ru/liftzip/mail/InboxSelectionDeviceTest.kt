package ru.liftzip.mail

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.MarkEmailRead
import androidx.compose.material.icons.outlined.MarkEmailUnread
import androidx.compose.material.icons.outlined.Report
import androidx.compose.material.icons.outlined.SelectAll
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class InboxSelectionDeviceTest {
    @get:Rule val rule=createAndroidComposeRule<ComponentActivity>()
    private val account=MailAccount("a","Тестовый ящик","test@example.com",provider=Provider.REG,
        imapHost="mail.hosting.reg.ru",smtpHost="mail.hosting.reg.ru")
    private fun subject(i: Int)="Письмо $i — длинная тема для проверки ширины текста"
    private fun snippet(i: Int)="Сохранённый текст черновика $i для проверки геометрии карточки."
    private fun row(i: Int)=rule.onNodeWithTag("mail-row:selection-$i")
    private fun geometry(i: Int)=listOf(row(i).fetchSemanticsNode().boundsInRoot,
        rule.onNodeWithText("Отправитель $i",useUnmergedTree=true).fetchSemanticsNode().boundsInRoot,
        rule.onNodeWithText(subject(i),useUnmergedTree=true).fetchSemanticsNode().boundsInRoot,
        rule.onNodeWithText(snippet(i),useUnmergedTree=true).fetchSemanticsNode().boundsInRoot)
    private fun sameGeometry(expected: List<Rect>,actual: List<Rect>) {
        expected.zip(actual).forEach{(before,after)->
            assertEquals("Left edge moved",before.left,after.left,1f)
            assertEquals("Top edge moved",before.top,after.top,1f)
            assertEquals("Width changed",before.width,after.width,1f)
            assertEquals("Height changed",before.height,after.height,1f)
        }
    }
    private fun back() {
        rule.runOnUiThread{rule.activity.onBackPressedDispatcher.onBackPressed()}
        rule.waitForIdle()
    }
    private fun checkSelection(style: MailStyle) {
        val count=mutableIntStateOf(5)
        val memory=InboxMemory()
        var marked: Pair<Set<String>,Boolean>?=null
        rule.runOnUiThread{rule.activity.edgeMailWindow()}
        rule.setContent {
            val messages=remember(count.intValue){(0 until count.intValue).map{i->
                MailItem("selection-$i","a",sender="Отправитель $i",senderEmail="sender@example.com",
                    recipients="test@example.com",subject=subject(i),body=snippet(i),
                    date=1_800_000_000_000L-i*60_000,localFolder="drafts")
            }}
            MailTheme(style){InboxScreen(UiState(loaded=true,style=style,accounts=listOf(account),messages=messages),
                null,MailFolder.DRAFTS,null,memory,onAccount={},onEnable={_,_->},onFolder={},onServerFolder={},onQueue={},
                onAdd={},onExit={error("Selection must close before navigation")},onNoticeAnchor={},onSettings={},onDelivery={},
                onRefresh={},onCompose={},onStar={},onMarkRead={ids,unread,done->marked=ids to unread;done(ids)},onDelete={_,_->},onSearch={},onOpen={error("Long press must select")})}
        }
        rule.waitUntil(15_000){rule.onAllNodesWithTag("mail-row:selection-1").fetchSemanticsNodes().isNotEmpty()}
        rule.waitForIdle()
        val first=geometry(0);val second=geometry(1)
        val initialPosition=memory.position()
        saveDeviceScreenshot(rule,"selection-${style.key}-before")
        row(1).performTouchInput{longClick()}
        rule.onNodeWithText("Выбрано: 1").assertIsDisplayed()
        sameGeometry(first,geometry(0));sameGeometry(second,geometry(1))
        assertEquals(initialPosition,memory.position())
        row(0).performClick()
        rule.onNodeWithText("Выбрано: 2").assertIsDisplayed()
        sameGeometry(first,geometry(0));sameGeometry(second,geometry(1))
        val labels=listOf("Выбрать все загруженные","Отметить прочитанными","Отметить непрочитанными")
        labels.forEach{rule.onNodeWithContentDescription(it).assertIsDisplayed().assertHasClickAction()}
        if(style==MailStyle.STANDARD)rule.onNodeWithText("Поиск писем").assertDoesNotExist()
        saveDeviceScreenshot(rule,"selection-${style.key}-active")
        rule.onNodeWithContentDescription("Снять выделение").performClick()
        rule.onNodeWithText("Поиск писем").assertIsDisplayed()
        sameGeometry(first,geometry(0));sameGeometry(second,geometry(1))
        assertEquals(initialPosition,memory.position())

        row(1).performTouchInput{longClick()}
        rule.onNodeWithContentDescription("Выбрать все загруженные").performClick()
        rule.onNodeWithText("Выбрано: 5").assertIsDisplayed()
        rule.onNodeWithContentDescription("Отметить прочитанными").performClick()
        rule.runOnIdle{assertEquals((0 until 5).map{"selection-$it"}.toSet() to false,marked)}
        rule.onNodeWithContentDescription("Снять выделение").assertDoesNotExist()
        row(0).performTouchInput{longClick()}
        rule.onNodeWithContentDescription("Отметить непрочитанными").performClick()
        rule.runOnIdle{assertEquals(setOf("selection-0") to true,marked)}
        row(1).performTouchInput{longClick()}
        rule.onNodeWithContentDescription("Действия с выбранными письмами").performClick()
        labels.forEach{rule.onNodeWithText(it).assertIsDisplayed().assertHasClickAction()}
        rule.onNodeWithText("Отметить прочитанными").performClick()
        rule.runOnIdle{assertEquals(setOf("selection-1") to false,marked)}
        row(1).performTouchInput{longClick()}
        rule.onNodeWithContentDescription("Удалить выбранные письма").performClick()
        rule.onNodeWithText("Удалить выбранные письма?").assertIsDisplayed()
        rule.onNodeWithText("Отмена").performClick()
        rule.onNodeWithText("Выбрано: 1").assertIsDisplayed()
        rule.onNodeWithContentDescription("Снять выделение").performClick()
        sameGeometry(first,geometry(0));sameGeometry(second,geometry(1))
        assertEquals(initialPosition,memory.position())

        rule.runOnIdle{count.intValue=100}
        rule.waitUntil(15_000){memory.list.layoutInfo.totalItemsCount==100}
        rule.waitForIdle()
        rule.runOnIdle{memory.list.requestScrollToItem(8,31);memory.controlsProgress.floatValue=0.45f}
        rule.waitForIdle()
        val partial=geometry(10);val partialPosition=memory.position()
        row(10).performTouchInput{longClick()}
        rule.waitForIdle()
        assertEquals(0.45f,memory.controlsProgress.floatValue,0f)
        sameGeometry(partial,geometry(10));assertEquals(partialPosition,memory.position())
        back()
        assertEquals(0.45f,memory.controlsProgress.floatValue,0f)
        sameGeometry(partial,geometry(10));assertEquals(partialPosition,memory.position())

        rule.runOnIdle{memory.controlsProgress.floatValue=0f}
        rule.waitForIdle()
        val hidden=geometry(10);val hiddenPosition=memory.position()
        row(10).performTouchInput{longClick()}
        rule.waitForIdle()
        assertEquals(0f,memory.controlsProgress.floatValue,0f)
        sameGeometry(hidden,geometry(10));assertEquals(hiddenPosition,memory.position())
        rule.onNodeWithTag("inbox-list").performTouchInput{swipeDown(durationMillis=600)}
        rule.waitForIdle()
        rule.onNodeWithContentDescription("Снять выделение").assertIsDisplayed()
        val restoredPosition=memory.position()
        back()
        assertEquals(restoredPosition,memory.position())
        rule.onNodeWithContentDescription("Снять выделение").assertDoesNotExist()

        rule.runOnIdle{memory.list.requestScrollToItem(99);memory.controlsProgress.floatValue=1f}
        rule.waitForIdle()
        val last=geometry(99);val endPosition=memory.position()
        row(99).performTouchInput{longClick()}
        sameGeometry(last,geometry(99));assertEquals(endPosition,memory.position())
        back()
        sameGeometry(last,geometry(99));assertEquals(endPosition,memory.position())
    }
    @Test fun standardSelectionKeepsRowsAndScrollPosition()=checkSelection(MailStyle.STANDARD)
    @Test fun cozySelectionKeepsRowsAndScrollPosition()=checkSelection(MailStyle.COZY)
    @Test fun businessSelectionKeepsRowsAndScrollPosition()=checkSelection(MailStyle.BUSINESS)

    @Test fun allSelectionShortcutsFitOnANarrowScreenWithAReadableCount() {
        val actions=listOf(
            SelectionAction("Выбрать все загруженные",Icons.Outlined.SelectAll){},
            SelectionAction("Отметить прочитанными",Icons.Outlined.MarkEmailRead){},
            SelectionAction("Отметить непрочитанными",Icons.Outlined.MarkEmailUnread){},
            SelectionAction("В спам",Icons.Outlined.Report){}
        )
        rule.setContent {
            MailTheme(MailStyle.COZY){Box(Modifier.width(320.dp).testTag("compact-selection")){
                SelectionToolbar(MailStyle.COZY,1234,true,actions,onClear={},onDelete={})
            }}
        }
        rule.onNodeWithText("Выбрано: 1234").assertIsDisplayed()
        val container=rule.onNodeWithTag("compact-selection").fetchSemanticsNode().boundsInRoot
        val labels=actions.map{it.label}+listOf("Снять выделение","Удалить выбранные письма","Действия с выбранными письмами")
        val bounds=labels.map{label->rule.onNodeWithContentDescription(label).assertIsDisplayed().assertHasClickAction().fetchSemanticsNode().boundsInRoot}
        bounds.forEach { rect->
            assertTrue("Action clipped horizontally",rect.left>=container.left-1f && rect.right<=container.right+1f)
            assertTrue("Action clipped vertically",rect.top>=container.top-1f && rect.bottom<=container.bottom+1f)
        }
        for(i in bounds.indices)for(j in i+1 until bounds.size)assertFalse("Action bounds overlap",bounds[i].overlaps(bounds[j]))
        rule.onNodeWithContentDescription("Действия с выбранными письмами").performClick()
        actions.forEach{rule.onNodeWithText(it.label).assertIsDisplayed()}
    }
}
