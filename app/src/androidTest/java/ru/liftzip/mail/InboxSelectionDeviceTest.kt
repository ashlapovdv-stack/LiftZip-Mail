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
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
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
    private fun assertCount(n: Int) {
        val label="Выбрано: $n"
        rule.onNode(hasText(label) or (hasText(n.toString()) and hasContentDescription(label))).assertIsDisplayed()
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
        assertCount(1)
        sameGeometry(first,geometry(0));sameGeometry(second,geometry(1))
        assertEquals(initialPosition,memory.position())
        row(0).performClick()
        assertCount(2)
        sameGeometry(first,geometry(0));sameGeometry(second,geometry(1))
        val labels=listOf("Выбрать все загруженные","Отметить прочитанными","Отметить непрочитанными")
        labels.forEach{rule.onNodeWithContentDescription(it).assertIsDisplayed().assertHasClickAction()}
        // A single row leaves the filter exposed even with the standard theme.
        val close=rule.onNodeWithContentDescription("Снять выделение").fetchSemanticsNode().boundsInRoot
        val selectAll=rule.onNodeWithContentDescription(labels.first()).fetchSemanticsNode().boundsInRoot
        if (selectAll.top>=close.bottom) {
            rule.onNodeWithText("Поиск писем").assertDoesNotExist()
        } else {
            val search=rule.onNodeWithText("Поиск писем").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            assertTrue(rule.onNodeWithTag("inbox-selection-actions").fetchSemanticsNode().boundsInRoot.bottom<=search.top)
        }
        saveDeviceScreenshot(rule,"selection-${style.key}-active")
        rule.onNodeWithContentDescription("Снять выделение").performClick()
        rule.onNodeWithText("Поиск писем").assertIsDisplayed()
        sameGeometry(first,geometry(0));sameGeometry(second,geometry(1))
        assertEquals(initialPosition,memory.position())

        row(1).performTouchInput{longClick()}
        rule.onNodeWithContentDescription("Выбрать все загруженные").performClick()
        assertCount(5)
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
        assertCount(1)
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

    @Test fun frostSelectionKeepsInboxActionsInOneRow() {
        val memory=InboxMemory()
        val subjects=listOf("Счёт на оплату", "Сроки поставки", "Документы к заказу", "Отчёт за неделю",
            "Фотографии с объекта", "Встреча в пятницу", "Заявка на доставку", "Изменения в графике")
        val senders=listOf("Елена Петрова", "Отдел закупок", "Андрей Соколов", "Мария Котова",
            "Алексей Орлов", "Виктор Смирнов", "Служба доставки", "Ирина Белова")
        val now=System.currentTimeMillis()
        val messages=subjects.mapIndexed { i,title ->
            MailItem("selection-$i","a",i.toLong()+1,7,sender=senders[i],senderEmail="sender@example.com",
                recipients="test@example.com",subject=title,body=when(i){
                    0->"Добрый день! Высылаю счёт на оплату."
                    1->"Поставка запланирована на четверг."
                    2->"Во вложении договор и накладная."
                    3->"Итоги работы за прошлую неделю."
                    4->"Направляю фотографии оборудования."
                    5->"Предлагаю встретиться в 12 часов."
                    else->"Подтвердите, пожалуйста, получение."
                },date=now-(i+1)*600_000L,unread=i<2)
        }
        val model=UiState(loaded=true,style=MailStyle.FROST,accounts=listOf(account.copy(name="Работа")),messages=messages)
        rule.runOnUiThread{rule.activity.edgeMailWindow()}
        rule.setContent { MailTheme(MailStyle.FROST) {
            InboxScreen(model,null,MailFolder.INBOX,null,memory,onAccount={},onEnable={_,_->},onFolder={},
                onServerFolder={},onQueue={},onAdd={},onExit={},onNoticeAnchor={},onSettings={},onDelivery={},
                onRefresh={},onCompose={},onStar={},onMarkRead={_,_,_->},onDelete={_,_->},onSearch={},
                onOpen={error("Tapping a selector must not open the message")})
        } }
        rule.waitUntil(15_000){rule.onAllNodesWithTag("mail-row:selection-2").fetchSemanticsNodes().isNotEmpty()}
        val before=row(2).fetchSemanticsNode().boundsInRoot
        saveDeviceScreenshot(rule,"selection-frost-before")
        row(2).performTouchInput{longClick()}
        val controls=listOf("Снять выделение","Выбрать все загруженные","Отметить прочитанными",
            "Отметить непрочитанными","В спам","Удалить выбранные письма","Действия с выбранными письмами")
        val bounds=controls.map{rule.onNodeWithContentDescription(it).assertIsDisplayed().assertHasClickAction().fetchSemanticsNode().boundsInRoot}
        val resources=rule.activity.resources
        val width=rule.onNodeWithTag("inbox-selection-actions").fetchSemanticsNode().boundsInRoot.width
        if (width>=360f*resources.displayMetrics.density && resources.configuration.fontScale<=1f) {
            bounds.forEach { assertEquals("Commands must share a single toolbar", bounds.first().center.y,it.center.y,1f) }
        }
        assertEquals(before,row(2).fetchSemanticsNode().boundsInRoot)
        fun checkmark(i: Int)=rule.onNode(isToggleable() and hasAnyAncestor(hasTestTag("mail-row:selection-$i")))
        checkmark(2).assertIsOn()
        saveDeviceScreenshot(rule,"selection-frost-active")
        checkmark(0).assertIsOff().performClick().assertIsOn()
        row(0).assertIsSelected()
        checkmark(2).performClick().assertIsOff()
        row(2).assertIsNotSelected()
        checkmark(0).performClick()
        rule.onNodeWithTag("inbox-selection-actions").assertDoesNotExist()
        assertEquals(before,row(2).fetchSemanticsNode().boundsInRoot)
    }

    private fun inboxActions() = listOf(
        SelectionAction("Выбрать все загруженные",Icons.Outlined.SelectAll){},
        SelectionAction("Отметить прочитанными",Icons.Outlined.MarkEmailRead){},
        SelectionAction("Отметить непрочитанными",Icons.Outlined.MarkEmailUnread){},
        SelectionAction("В спам",Icons.Outlined.Report){}
    )

    @Test fun phoneWidthRetainsTheCountAndTouchTargetsWhenFontSizeChanges() {
        val scale=mutableFloatStateOf(1f)
        val actions=inboxActions()
        val labels=actions.map{it.label}+listOf("Снять выделение","Удалить выбранные письма","Действия с выбранными письмами")
        // Give the toolbar a consistent 360 dp viewport, including on smaller emulators.
        val metrics=rule.activity.resources.displayMetrics
        val density=minOf(2f,metrics.widthPixels/360f)
        rule.setContent {
            CompositionLocalProvider(LocalDensity provides Density(density,scale.floatValue)) {
                MailTheme(MailStyle.FROST){Box(Modifier.width(360.dp).testTag("phone-selection")){
                    SelectionToolbar(MailStyle.FROST,12,true,actions,onClear={},onDelete={})
                }}
            }
        }
        fun checkRow(single: Boolean) {
            val box=rule.onNodeWithTag("phone-selection").fetchSemanticsNode().boundsInRoot
            val count=rule.onNode(if(single) hasText("12") and hasContentDescription("Выбрано: 12")
                else hasText("Выбрано: 12")).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            val buttons=labels.map{rule.onNodeWithContentDescription(it).assertIsDisplayed().assertHasClickAction().fetchSemanticsNode().boundsInRoot}
            buttons.forEach {
                assertTrue("Button must keep a 48 dp target", minOf(it.width,it.height)>=box.width*48f/360f-1f)
                assertFalse("Counter and button overlap",it.overlaps(count))
            }
            if(single)buttons.forEach{assertEquals(buttons.first().center.y,it.center.y,1f)}
            else assertTrue("Larger text must wrap actions",buttons.first().top>=buttons.last().bottom)
        }
        checkRow(true)
        rule.runOnIdle{scale.floatValue=1.5f}
        checkRow(false)
    }

    @Test fun allSelectionShortcutsFitOnANarrowScreenWithAReadableCount() {
        val actions=inboxActions()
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
