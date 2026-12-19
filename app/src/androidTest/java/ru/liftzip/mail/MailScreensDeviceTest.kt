package ru.liftzip.mail

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Rect
import androidx.compose.runtime.*
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import android.os.ParcelFileDescriptor
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MailScreensDeviceTest {
    @get:Rule val rule=createComposeRule()
    private val account=MailAccount(id="a",name="lift-zip",email="test@example.com",provider=Provider.REG,imapHost="mail.hosting.reg.ru",smtpHost="mail.hosting.reg.ru")
    private fun state()=UiState(loaded=true,accounts=listOf(account),messages=(1..30).map{i->MailItem("m$i","a",i.toLong(),7,sender="Отправитель $i",senderEmail="sender@example.com",recipients="test@example.com",subject="Запрос по оборудованию $i",body="Добрый день. Прошу сообщить срок поставки и стоимость.",date=1_800_000_000_000L-i*60_000,unread=i<4)},history=mapOf("a" to InboxHistory(30,false,3)),folders=listOf(ServerFolder("a","INBOX","INBOX",FolderRole.INBOX,30,3),ServerFolder("a","Sent","Sent",FolderRole.SENT,8,0),ServerFolder("a","Drafts","Drafts",FolderRole.DRAFTS,2,0),ServerFolder("a","Trash","Trash",FolderRole.TRASH,5,0)))
    private fun screen() {
        rule.setContent {
            val memory=remember{InboxMemory()}
            MailTheme {InboxScreen(state(),"a",MailFolder.INBOX,null,memory,onAccount={},onEnable={_,_->},onFolder={},onServerFolder={},onQueue={},
                onAdd={},onExit={},onNoticeAnchor={},onSettings={},onDelivery={},onRefresh={},onCompose={},onStar={},onMarkRead={_,_,_->},onDelete={_,_->},onSearch={},onOpen={})}
        }
        rule.waitForIdle()
    }
    private fun screenshot(name: String)=saveDeviceScreenshot(rule,name)
    @Test fun historyControlsUseSelectedAccountsAndKeepProgressWhilePaused() {
        val second = account.copy(id="b", name="Личный", email="second@example.com")
        var started = emptyList<String>()
        var retries = 0
        rule.setContent {
            var archive by remember {
                mutableStateOf(ArchiveStatus(accounts=mapOf(
                    "a" to ArchiveProgress(3,8,false), "b" to ArchiveProgress(7,12,false)
                )))
            }
            MailTheme {
                HistoryScreen(state().copy(accounts=listOf(account,second),archive=archive), onBack={},
                    onStart={ ids -> started=ids; archive=archive.copy(selected=ids.toSet(),enabled=true,paused=false) },
                    onPause={archive=archive.copy(enabled=false,paused=true)},
                    onRetry={retries++}, onMobile={archive=archive.copy(mobile=it)})
            }
        }
        val toggle=rule.onNodeWithText("Загружать историю по мобильной сети")
        toggle.performScrollTo().assertIsOff().performClick().assertIsOn()
        rule.onNodeWithText("10 из 20 писем · 50%").assertExists()
        rule.onNodeWithTag("history-account:b").performScrollTo().assertIsOn().performClick().assertIsOff()
        rule.onNodeWithText("Начать").performScrollTo().performClick()
        rule.runOnIdle { assertEquals(listOf("a"), started) }
        rule.onNodeWithText("Приостановить").performScrollTo().performClick()
        rule.onNodeWithText("Загрузка приостановлена").assertExists()
        rule.onNodeWithTag("history-account:b").performScrollTo().assertIsOff().performClick()
        rule.onNodeWithText("Продолжить").performScrollTo().performClick()
        rule.runOnIdle { assertEquals(listOf("a","b"),started); assertEquals(0,retries) }
    }

    @Test fun incompleteInventoryAndMessageFailureAreActionable() {
        var retries=0
        val archive=ArchiveStatus(enabled=true,selected=setOf("a"),
            accounts=mapOf("a" to ArchiveProgress(4,4,false,failed=1,error="INBOX · UID 12: неверная кодировка",countKnown=false)))
        rule.setContent { MailTheme { HistoryScreen(state().copy(archive=archive),onBack={},onStart={},onPause={},
            onRetry={retries++},onMobile={}) } }
        rule.onNodeWithText("INBOX · UID 12: неверная кодировка",substring=true).assertExists()
        rule.onNodeWithText("100%",substring=true).assertDoesNotExist()
        rule.onNodeWithText("Повторить попытку").performScrollTo().performClick()
        rule.runOnIdle { assertEquals(1,retries) }
    }

    @Test fun storageSeparatesArchivePayloadAndCacheSize() {
        val model=state().copy(archive=ArchiveStatus(accounts=mapOf("a" to ArchiveProgress(1,1,true,bytes=1048576))),
            storage=StorageStatus(bodyBytes=2097152,attachmentBytes=1048576,checkedAt=1))
        rule.setContent { MailTheme { StorageSettingsScreen(model,onBack={},onInspect={}) } }
        rule.onNodeWithText("Содержимое архива: 1,0 МБ").assertExists()
        rule.onNodeWithText("Кэш: 3,0 МБ").assertExists()
        rule.onNodeWithText("Загружать историю по мобильной сети").assertDoesNotExist()
    }

    @Test fun sentPreviewAppearsAfterBackgroundContentAndSurvivesCacheTrimming() {
        val model=state()
        var message by mutableStateOf(model.messages.first().copy(
            localFolder="remote-sent",remoteFolder="Sent",unread=false,
            body="",contentCached=false,cacheBytes=0
        ))
        var opened=false
        val memory=InboxMemory()
        rule.setContent {
            MailTheme {
                InboxScreen(model.copy(messages=listOf(message)),"a",MailFolder.SENT,null,memory,
                    onAccount={},onEnable={_,_->},onFolder={},onServerFolder={},onQueue={},onAdd={},onExit={},
                    onNoticeAnchor={},onSettings={},onDelivery={},onRefresh={},onCompose={},onStar={},
                    onMarkRead={_,_,_->},onDelete={_,_->},onSearch={},onOpen={opened=true})
            }
        }
        val preview=rule.onNodeWithTag("mail-row-preview",useUnmergedTree=true)
        fun assertPreview(expected: String) {
            rule.waitUntil(10_000){memory.visibleRows?.singleOrNull()==message}
            preview.assertTextEquals(expected)
        }
        assertPreview("Текст загрузится при открытии")
        rule.runOnIdle {
            message=message.copy(body="Текст отправленного письма",contentCached=true,cacheBytes=200)
        }
        assertPreview("Текст отправленного письма")
        rule.runOnIdle { message=message.copy(contentCached=false) }
        assertPreview("Текст отправленного письма")
        rule.runOnIdle { assertFalse(opened) }
    }

    @Test fun inboxSearchShowsSentAndServerOnlyResultsAndClearingRestoresInbox() {
        val model = state()
        val sent = model.messages[0].copy(id="sent", localFolder="remote-sent", remoteFolder="Sent", subject="Sent part")
        val incoming = model.messages[1].copy(id="in", body="", contentCached=false, subject="Server part")
        val other = sent.copy(id="private", accountId="b", subject="Other account")
        val visible = model.copy(messages=listOf(sent, incoming, other), accounts=model.accounts+account.copy(id="b"))
        var opened = ""
        rule.setContent {
            var query by remember { mutableStateOf("") }
            val results = visible.copy(searchQuery=query, searchAccountId="a", searchIds=setOf("sent","private"), serverSearchIds=setOf("in"))
            MailTheme { InboxScreen(results,"a",MailFolder.INBOX,null,remember { InboxMemory() },onAccount={},onEnable={_,_->},
                onFolder={},onServerFolder={},onQueue={},onAdd={},onExit={},onNoticeAnchor={},onSettings={},onDelivery={},
                onRefresh={},onCompose={},onStar={},onMarkRead={_,_,_->},onDelete={_,_->},onSearch={query=it},onOpen={opened=it.id}) }
        }
        rule.onNodeWithText("Поиск писем").performTextInput("ab123")
        rule.onNodeWithTag("mail-row:sent").assertIsDisplayed()
        rule.onNodeWithTag("mail-row:in").assertIsDisplayed().performClick()
        rule.runOnIdle { assertEquals("in", opened) }
        rule.onNodeWithTag("mail-row:private").assertDoesNotExist()
        rule.onNodeWithContentDescription("Очистить поиск").performClick()
        rule.onNodeWithTag("mail-row:sent").assertDoesNotExist()
        rule.onNodeWithTag("mail-row:in").assertIsDisplayed()
    }

    @Test fun mailboxMenusAndUnreadCountsRemainAccessible() {
        screen();rule.onNodeWithContentDescription("Непрочитанные").assertIsDisplayed()
        screenshot("inbox")
        rule.onNodeWithContentDescription("Выбрать ящик").performClick()
        rule.onNodeWithContentDescription("lift-zip: непрочитанных 3").assertIsDisplayed()
        rule.onNodeWithText("Папки на сервере").assertIsDisplayed()
        rule.onNodeWithText("Корзина").assertIsDisplayed()
        screenshot("drawer")
    }
    @Test fun singleUnreadMessageRestoresMenusAfterLeavingAPartlyHiddenInbox() {
        var composeRequests=0
        val folder=mutableStateOf(MailFolder.INBOX)
        val model=state().copy(messages=state().messages.mapIndexed{i,m->m.copy(unread=i==0)})
        rule.setContent {
            val memory=remember{InboxMemory()}
            MailTheme {InboxScreen(model,"a",folder.value,null,memory,onAccount={},onEnable={_,_->},onFolder={folder.value=it},onServerFolder={},onQueue={},
                onAdd={},onExit={},onNoticeAnchor={},onSettings={},onDelivery={},onRefresh={},onCompose={composeRequests++},onStar={},onMarkRead={_,_,_->},onDelete={_,_->},onSearch={},onOpen={})}
        }
        rule.waitForIdle()
        val list=rule.onNodeWithTag("inbox-list")
        val unread=rule.onNodeWithContentDescription("Непрочитанные")
        fun drag(distance: Float){
            list.performTouchInput{down(center);moveBy(Offset(0f,distance));advanceEventTime(500);up()}
        }
        drag(-40f)
        unread.assertIsDisplayed()
        repeat(4){
            if(unread.isDisplayed())list.performTouchInput{swipeUp(durationMillis=450)}
        }
        unread.assertIsNotDisplayed()
        screenshot("mail-partial")
        drag(40f)
        unread.assertIsNotDisplayed()
        repeat(4){
            if(!unread.isDisplayed())list.performTouchInput{swipeDown(durationMillis=450)}
        }
        unread.assertIsDisplayed().performClick()
        rule.waitUntil(10_000){rule.onNodeWithContentDescription("Написать письмо").isDisplayed()}
        screenshot("single-unread")
        rule.onNodeWithText("Поиск писем").assertIsDisplayed()
        rule.onNodeWithContentDescription("Выбрать ящик").assertIsDisplayed()
        rule.onNodeWithContentDescription("Написать письмо").assertIsDisplayed().assertHasClickAction().performClick()
        rule.runOnIdle{assertEquals(1,composeRequests)}
        rule.onNodeWithText("Запрос по оборудованию 1").assertIsDisplayed()
        rule.onNodeWithContentDescription("Отправленные").performClick();rule.waitForIdle()
        rule.onAllNodesWithText("Загружено",substring=true).assertCountEquals(0)
    }
    @Test fun uncertainSendingRequiresAnExplicitConfirmation() {
        var retries=0
        val a=MailAction("send","a","m1",ActionKind.SEND,"{}",subject="Проверка отправки",status="uncertain",error="Соединение прервалось после передачи письма.")
        rule.setContent{MailTheme{ActionsScreen(state().copy(actions=listOf(a)),onBack={},onRetry={_,_->retries++},onCancel={},onAccounts={})}}
        rule.onNodeWithText("Доставка не подтверждена").assertIsDisplayed();screenshot("queue")
        rule.onNodeWithText("Проверил, повторить").performClick();rule.runOnIdle{assertEquals(0,retries)}
        rule.onNodeWithText("Отправить ещё раз").performClick();rule.runOnIdle{assertEquals(1,retries)}
    }
}

// Sample the area *outside* the button too. A screenshot of the node alone
// misses the shadow popping in when the fade reaches full opacity.
internal fun captureButtonFade(rule: androidx.compose.ui.test.junit4.ComposeTestRule,
    label: String, name: String, trigger: () -> Unit) {
    val clock = rule.mainClock
    clock.autoAdvance = false
    try {
        trigger()
        clock.advanceTimeBy(48)
        val bounds = rule.onNodeWithContentDescription(label)
            .fetchSemanticsNode().boundsInRoot
        val margin = (bounds.width / 4).toInt()
        val src = Rect(bounds.left.toInt() - margin, bounds.top.toInt() - margin,
            bounds.right.toInt() + margin, bounds.bottom.toInt() + margin)
        val frames = 7
        val strip = Bitmap.createBitmap(src.width() * frames, src.height(), Bitmap.Config.ARGB_8888)
        val canvas = Canvas(strip)
        repeat(frames) { i ->
            if (i > 0) clock.advanceTimeBy(32)
            val screen = rule.onRoot().captureToImage().asAndroidBitmap()
            canvas.drawBitmap(screen, src, Rect(i * src.width(), 0, (i + 1) * src.width(), src.height()), null)
        }
        saveDeviceBitmap(strip, name)
    } finally {
        clock.autoAdvance = true
    }
}

internal fun saveDeviceScreenshot(rule: androidx.compose.ui.test.junit4.ComposeTestRule,name: String) {
    saveDeviceBitmap(rule.onRoot().captureToImage().asAndroidBitmap(),name)
}
internal fun saveDeviceBitmap(bitmap: Bitmap,name: String) {
    val c=ApplicationProvider.getApplicationContext<Context>()
    val file=File(c.filesDir,"ui-checks/$name.png");file.parentFile!!.mkdirs()
    file.outputStream().use{assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG,100,it))}
    // Export while the target APK is still installed: Gradle can remove it after the suite.
    val automation=InstrumentationRegistry.getInstrumentation().uiAutomation
    ParcelFileDescriptor.AutoCloseInputStream(automation.executeShellCommand("mkdir -p /data/local/tmp/liftzip-ui-checks")).use{it.readBytes()}
    val pipes=automation.executeShellCommandRw("dd of=/data/local/tmp/liftzip-ui-checks/$name.png bs=65536")
    ParcelFileDescriptor.AutoCloseOutputStream(pipes[1]).use{output->file.inputStream().use{it.copyTo(output)}}
    ParcelFileDescriptor.AutoCloseInputStream(pipes[0]).use{it.readBytes()}

}

/** Preserve the actual focus owner on failure without changing any test timeout or assertion. */
internal fun waitForTestWindowFocus(rule: androidx.compose.ui.test.junit4.ComposeContentTestRule,
    timeoutMillis: Long,focused: ()->Boolean) {
    try {rule.waitUntil(timeoutMillis,focused)}
    catch(e: androidx.compose.ui.test.ComposeTimeoutException) {
        runCatching {
            val automation=InstrumentationRegistry.getInstrumentation().uiAutomation
            val dump=ParcelFileDescriptor.AutoCloseInputStream(automation.executeShellCommand("dumpsys window windows"))
                .bufferedReader().use{it.readText()}
            val focus=dump.lineSequence().filter{line->listOf("mCurrentFocus","mFocusedApp","mFocusedWindow","mTopFocusedDisplayId").any{it in line}}.joinToString("\n")
            android.util.Log.e("MailTestFocus",focus.ifBlank{"No focused window in dumpsys"})
        }
        throw e
    }
}
