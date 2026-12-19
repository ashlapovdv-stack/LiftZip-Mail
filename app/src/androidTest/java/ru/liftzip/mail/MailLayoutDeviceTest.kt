package ru.liftzip.mail

import android.content.Context
import androidx.activity.ComponentActivity
import androidx.compose.runtime.*
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MailLayoutDeviceTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()
    private val account = MailAccount("a", "veles", "mail@example.org", provider = Provider.REG,
        imapHost = "mail.example.org", smtpHost = "mail.example.org", colorSlot = 3)
    private val other = account.copy(id = "b", name = "lift-zip", email = "sales@example.org", colorSlot = 0)
    private val base = MailItem("delivery", "a", uid = 1, validity = 7, sender = "Анна Орлова",
        senderEmail = "a.orlova@example.org", recipients = account.email, subject = "Сроки поставки оборудования",
        body = "Добрый день!\n\nПодтверждаем отгрузку в пятницу. Во вложении счёт и спецификация.\n\nС уважением,\nАнна Орлова",
        date = System.currentTimeMillis() - 3_600_000L, contentVersion = MailContent.FORMAT_VERSION)
    private val files = listOf(Attachment("1", "Счёт.pdf", "application/pdf", 270 * 1024),
        Attachment("2", "Спецификация.pdf", "application/pdf", 365 * 1024))

    @Test fun changingAndReopeningLayoutKeepsThemeAndPanelPreferences() {
        val ctx = rule.activity.applicationContext
        val name = "mail-layout-test-" + System.nanoTime()
        val prefs = ctx.getSharedPreferences(name, Context.MODE_PRIVATE)
        AppearancePreferences.write(prefs, MailStyle.FROST)
        prefs.edit().putBoolean("auto-hide-panels", false).commit()
        var visible by mutableStateOf(true)
        try {
            rule.setContent {
                if (visible) {
                    var layout by remember { mutableStateOf(AppearancePreferences.readLayout(prefs)) }
                    CompositionLocalProvider(LocalMailLayout provides layout) {
                        MailTheme(MailStyle.FROST) {
                            AppearanceSettingsScreen(UiState(style=MailStyle.FROST), {}, {}, {}, {
                                AppearancePreferences.writeLayout(prefs, it)
                                layout = it
                            })
                        }
                    }
                }
            }
            rule.onNodeWithText("У даты").assertIsSelected()
            rule.onNodeWithText("С подписями").performClick().assertIsSelected()
            rule.runOnIdle { visible = false }
            rule.onNodeWithText("С подписями").assertDoesNotExist()
            rule.runOnIdle { visible = true }
            rule.onNodeWithText("С подписями").assertIsSelected()
            saveDeviceScreenshot(rule, "mail-layout-settings")
            rule.onNodeWithText("У даты").performClick().assertIsSelected()
            rule.runOnIdle {
                assertEquals(MailLayout.BY_DATE, AppearancePreferences.readLayout(prefs))
                assertEquals(MailStyle.FROST, AppearancePreferences.read(prefs))
                assertFalse(prefs.getBoolean("auto-hide-panels", true))
                visible = false
            }
        } finally { ctx.deleteSharedPreferences(name) }
    }

    @Test fun switchingInboxPreservesFlagsAndMakesMoreSpaceForSubject() {
        val messages = listOf(
            base.copy(answered = true, attachments = files),
            base.copy(id="quote", uid=2, accountId="b", sender="Сервис Лифт", subject="КП на комплект дверей",
                body="--\n_________________", attachments=files, forwarded=true, date=base.date-43_200_000L),
            base.copy(id="invoice", uid=3, sender="Транспортная компания", subject="Отправка заказа № 742",
                body="Груз принят на терминале отправления", unread=true, date=base.date-86_400_000L),
            base.copy(id="spare", uid=4, accountId="b", sender="Комплект Сервис", subject="Датчики и контакторы",
                body="Проверьте, пожалуйста, количество.", starred=true, date=base.date-100_000_000L),
            base.copy(id="order", uid=5, sender="Андрей Петров", subject="Re: Заказ на декабрь",
                body="Получил, спасибо!", date=base.date-200_000_000L),
            base.copy(id="cargo", uid=6, accountId="b", sender="Логистика", subject="Заявка на перевозку",
                body="Согласовали дату доставки.", date=base.date-240_000_000L)
        )
        val state = UiState(loaded=true,style=MailStyle.FROST,accounts=listOf(account,other),messages=messages,
            history=mapOf("a" to InboxHistory(3,false,1),"b" to InboxHistory(3,false,0)))
        val memory = InboxMemory()
        var layout by mutableStateOf(MailLayout.BY_DATE)
        var opened = ""
        rule.setContent {
            CompositionLocalProvider(LocalMailLayout provides layout) {
                MailTheme(MailStyle.FROST) {
                    InboxScreen(state,null,MailFolder.INBOX,null,memory,
                        onAccount={},onEnable={_,_->},onFolder={},onServerFolder={},onQueue={},onAdd={},onExit={},
                        onNoticeAnchor={},onSettings={},onDelivery={},onRefresh={},onCompose={},onStar={},
                        onMarkRead={_,_,_->},onDelete={_,_->},onSearch={},onOpen={opened=it.id})
                }
            }
        }
        val subject = rule.onNodeWithText(base.subject, useUnmergedTree=true)
        rule.onNodeWithContentDescription("Ответили",useUnmergedTree=true).assertIsDisplayed()
        rule.onNodeWithContentDescription("Переслали",useUnmergedTree=true).assertIsDisplayed()
        val width = subject.fetchSemanticsNode().boundsInRoot.width
        saveDeviceScreenshot(rule, "mail-list-date")
        rule.runOnIdle { layout = MailLayout.LABELS }
        rule.onAllNodesWithTag("sender-avatar", useUnmergedTree=true).assertCountEquals(0)
        rule.onNodeWithText("Вы ответили", useUnmergedTree=true).assertIsDisplayed()
        rule.onNodeWithText("Вы переслали", useUnmergedTree=true).assertIsDisplayed()
        assertTrue(subject.fetchSemanticsNode().boundsInRoot.width > width)
        saveDeviceScreenshot(rule, "mail-list-labels")
        val row = rule.onNodeWithTag("mail-row:delivery")
        val before = row.fetchSemanticsNode().boundsInRoot
        row.performTouchInput { longClick() }
        rule.onNodeWithContentDescription("Удалить выбранные письма").assertIsDisplayed()
        assertEquals(before, row.fetchSemanticsNode().boundsInRoot)
        rule.onNodeWithContentDescription("Снять выделение").performClick()
        row.performClick()
        rule.runOnIdle { assertEquals("delivery", opened) }
    }

    @Test fun pencilFollowsTheDragWithoutMovingPinnedNavigationOrCoveringTheLastStar() {
        val memory = InboxMemory()
        val messages = (0..24).map { index ->
            base.copy(id="row-$index", uid=index+1L, date=base.date-index*60000L, unread=index==2,
                subject="Документы по заявке № ${index+1}",
                body=when (index) {
                    0 -> "-------- Пересылаемое сообщение --------\nОт: Сервис\nТема: Заказ\n\nЗаказ собран"
                    1 -> "Получено.\n\nOn Tue, 3 Nov 2026, Service <service@example.org> wrote:\n> Запрос"
                    2 -> "12 × 6,50 = 78\n\nчетверг, 5 ноября 2026 г. в 14:30 +03:00 от Склад <stock@example.org>:\n> Запрос"
                    else -> "Согласовали дату отгрузки."
                },
                starred=index==2, attachments=if (index==0 || index==2) files else emptyList())
        }
        val state = UiState(loaded=true,style=MailStyle.FOREST,autoHidePanels=false,
            accounts=listOf(account),messages=messages)
        var starred = ""
        var composed = 0
        rule.setContent {
            CompositionLocalProvider(LocalMailLayout provides MailLayout.LABELS) {
                MailTheme(MailStyle.FOREST) {
                    InboxScreen(state,null,MailFolder.INBOX,null,memory,
                        onAccount={},onEnable={_,_->},onFolder={},onServerFolder={},onQueue={},onAdd={},onExit={},
                        onNoticeAnchor={},onSettings={},onDelivery={},onRefresh={},onCompose={composed++},
                        onStar={starred=it.id},onMarkRead={_,_,_->},onDelete={_,_->},onSearch={},onOpen={})
                }
            }
        }
        val list = rule.onNodeWithTag("inbox-list")
        val pencil = rule.onNodeWithContentDescription("Написать письмо")
        val bottom = rule.onNodeWithTag("inbox-bottom")
        val first = rule.onNodeWithTag("mail-row:row-0")
        val next = rule.onNodeWithTag("mail-row:row-1")
        rule.waitUntil(10_000) { first.isDisplayed() }
        rule.onNodeWithText("Заказ собран",useUnmergedTree=true).assertIsDisplayed()
        rule.onNodeWithText("Получено.",useUnmergedTree=true).assertIsDisplayed()
        rule.onNodeWithText("12 × 6,50 = 78",useUnmergedTree=true).assertIsDisplayed()
        val height = first.fetchSemanticsNode().boundsInRoot.height
        assertEquals(height,next.fetchSemanticsNode().boundsInRoot.height,1f)
        val pinned = bottom.fetchSemanticsNode().boundsInRoot
        pencil.assertIsDisplayed().assertWidthIsEqualTo(48.dp).assertHeightIsEqualTo(48.dp)
        saveDeviceScreenshot(rule,"mail-list-forest")
        fun drag(dy: Float) {
            list.performTouchInput { down(center); moveBy(Offset(0f,dy)); advanceEventTime(500); up() }
            rule.waitForIdle()
        }
        drag(-height * 0.65f)
        pencil.assertDoesNotExist()
        assertEquals(pinned,bottom.fetchSemanticsNode().boundsInRoot)
        assertEquals(height,next.fetchSemanticsNode().boundsInRoot.height,1f)
        saveDeviceScreenshot(rule,"mail-list-scrolled")
        list.performScrollToIndex(messages.lastIndex)
        rule.waitForIdle()
        pencil.assertDoesNotExist()
        val lastStar = rule.onNode(hasContentDescription("В избранное") and hasAnyAncestor(hasTestTag("mail-row:row-24")),
            useUnmergedTree=true).assertIsDisplayed()
        val star = lastStar.fetchSemanticsNode().boundsInRoot
        val arrow = rule.onNodeWithContentDescription("Вернуться к началу списка").fetchSemanticsNode().boundsInRoot
        saveDeviceScreenshot(rule, "mail-inbox-end")
        lastStar.performTouchInput { click() }
        rule.runOnIdle { assertEquals("row-24",starred) }
        assertTrue("Last star $star overlaps the return button $arrow", star.bottom < arrow.top)
        drag(height * 0.65f)
        pencil.assertIsDisplayed().performClick()
        rule.runOnIdle { assertEquals(1,composed) }
    }

    @Test fun bothReadersExposeTheAccountAndDispatchOnceWithoutAMenu() {
        var layout by mutableStateOf(MailLayout.BY_DATE)
        var busy by mutableStateOf(false)
        var sent by mutableStateOf(false)
        var replies = 0
        var forwards = 0
        val downloaded = mutableListOf<String>()
        val mail = base.copy(attachments=files, htmlBody="<p>Добрый день!</p><p>Подтверждаем отгрузку в пятницу. Во вложении счёт и спецификация.</p><p>С уважением,<br>Анна Орлова</p>")
        rule.setContent {
            CompositionLocalProvider(LocalMailLayout provides layout) {
                MailTheme(MailStyle.FROST) {
                    ReaderScreen(if(sent) mail.copy(id="sent",localFolder="sent") else mail, account, busy,
                        emptyList(),emptySet(),{},{},{error("No inline images")},{},{downloaded.add(it.path)},
                        {},{},{replies++},{forwards++},onDelete={})
                }
            }
        }
        val reply = rule.onNodeWithContentDescription("Ответить на письмо")
        val forward = rule.onNodeWithContentDescription("Переслать письмо")
        rule.waitUntil(30_000) { rule.onAllNodesWithTag("mail-body").fetchSemanticsNodes().isNotEmpty() &&
            rule.onAllNodesWithTag("reader-opening-progress").fetchSemanticsNodes().isEmpty() }
        for ((index, choice) in MailLayout.entries.withIndex()) {
            rule.runOnIdle { layout = choice }
            rule.onNodeWithTag("reader-account").assertIsDisplayed()
            rule.onNodeWithText(account.name).assertIsDisplayed()
            if (choice == MailLayout.LABELS) rule.onNodeWithText("Входящие").assertIsDisplayed()
            reply.assertIsDisplayed().assertIsEnabled()
            forward.assertIsDisplayed().assertIsEnabled()
            assertTrue(forward.fetchSemanticsNode().boundsInRoot.right <= reply.fetchSemanticsNode().boundsInRoot.left)
            saveDeviceScreenshot(rule, if(choice == MailLayout.BY_DATE) "mail-reader-date" else "mail-reader-labels")
            forward.performClick()
            rule.runOnIdle {
                assertEquals(index + 1, forwards)
                assertEquals(index, replies)
            }
            reply.performClick()
            rule.runOnIdle { assertEquals(index + 1, replies) }
            rule.onNodeWithContentDescription("Закрыть действия").assertDoesNotExist()
        }
        if (android.os.Build.VERSION.SDK_INT >= 29) {
            rule.onNodeWithText("Скачать все").performClick()
            rule.runOnIdle { assertEquals(files.map { it.path }, downloaded) }
        }
        rule.runOnIdle { assertEquals(2,replies);assertEquals(2,forwards);busy = true }
        reply.assertIsNotEnabled()
        forward.assertIsNotEnabled()
        rule.runOnIdle { busy = false;sent = true }
        reply.assertDoesNotExist()
        forward.assertIsEnabled().performClick()
        rule.runOnIdle { assertEquals(3,forwards) }
    }
}
