package ru.liftzip.mail

import android.content.ClipData
import android.content.Intent
import android.net.Uri
import androidx.compose.ui.test.*
import androidx.test.platform.app.InstrumentationRegistry
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class OrderShareDeviceTest {
    @get:Rule val ui = createEmptyComposeRule()
    private val app = ApplicationProvider.getApplicationContext<MailApplication>()
    private val repo get() = app.repository
    private val body = "Две штуки\n\nhttps://example.invalid/?p=1&n=2+3\n<текст>"
    private fun source(path: String) = Uri.parse("content://ru.liftzip.mail.test.orders/$path")
    private fun share(subject: String, vararg files: Uri) =
        Intent(if (files.isEmpty()) Intent.ACTION_SENDTO else Intent.ACTION_SEND_MULTIPLE).apply {
            setPackage(app.packageName)
            if (files.isEmpty()) data = Uri.parse("mailto:") else {
                type = "*/*"
                putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(files.toList()))
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                clipData = ClipData.newRawUri("files", files.first()).also { clip ->
                    files.drop(1).forEach { clip.addItem(ClipData.Item(it)) }
                }
            }
            putExtra(Intent.EXTRA_EMAIL, if (files.isEmpty()) emptyArray<String>() else arrayOf("test@example.invalid"))
            putExtra(Intent.EXTRA_SUBJECT, subject)
            putExtra(Intent.EXTRA_TEXT, body)
        }

    private fun awaitSubject(subject: String) {
        ui.waitUntil(15000) { ui.onAllNodesWithText(subject).fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithTag("compose-body").assertTextEquals(body)
    }

    @Test fun chooserAndEditorRetainSeparateDraftsAndPrivateCopies() {
        val account = MailAccount(name="Orders test", email="from@example.invalid",
            provider=Provider.CUSTOM, imapHost="imap.example.invalid", smtpHost="smtp.example.invalid")
        val second = account.copy(id=java.util.UUID.randomUUID().toString(), email="other@example.invalid")
        runBlocking { repo.load() }
        val original = repo.snapshot.value.defaultAccountId
        LocalStore(app).use { db ->
            db.putAccount(account)
            db.putAccount(second)
            try {
                runBlocking { repo.setDefaultAccount(account.id) }
                val first = share("Заказ без файлов")
                val photo = source("1/фото.jpg")
                val pdf = source("2/счёт.pdf")
                val other = source("3/фото.jpg")
                val single = share("Одно фото", photo)
                listOf(first, single).forEach {
                    assertEquals(MainActivity::class.java.name, it.resolveActivity(app.packageManager)?.className)
                }
                app.contentResolver.call(photo, "grant", null, null)
                ActivityScenario.launch<MainActivity>(first.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)).use { screen ->
                    awaitSubject("Заказ без файлов")
                    ui.onNodeWithTag("compose-Кому").assertTextEquals("")
                    ui.onNodeWithText(account.email).assertExists()
                    ui.onNodeWithContentDescription("Выбрать отправителя").performClick()
                    ui.onNodeWithText(second.email).performClick()
                    ui.onNodeWithText(second.email).assertExists()
                    ui.onNodeWithTag("compose-Тема").performTextReplacement("Моя правка")
                    screen.onActivity { it.startActivity(single) }
                    awaitSubject("Одно фото")
                    ui.onNodeWithTag("compose-Кому").assertTextEquals("test@example.invalid")
                    ui.onNodeWithText(account.email).assertExists()
                    ui.onNodeWithText("фото.jpg").assertExists()
                    screen.onActivity { it.startActivity(share("Несколько файлов", photo, pdf, other)) }
                    awaitSubject("Несколько файлов")
                    ui.onAllNodesWithText("фото.jpg").assertCountEquals(2)
                    screen.recreate()
                    awaitSubject("Несколько файлов")
                    ui.onNodeWithContentDescription("Сохранить черновик и закрыть").performClick()
                    ui.waitUntil(15000) { ui.onAllNodesWithTag("compose-screen").fetchSemanticsNodes().isEmpty() }
                    app.contentResolver.call(photo, "revoke", null, null)
                    val ids = setOf(account.id, second.id)
                    val rows = db.messages().filter { it.accountId in ids }
                    assertEquals(3, rows.size)
                    assertTrue(rows.all { it.localFolder == "drafts" })
                    fun reopen(subject: String) = runBlocking {
                        repo.draftForEditing(rows.single { it.subject == subject }.id)
                    }
                    assertEquals(second.id, reopen("Моя правка").accountId)
                    assertTrue(reopen("Моя правка").attachments.isEmpty())
                    assertEquals(1, reopen("Одно фото").attachments.size)
                    val draft = reopen("Несколько файлов")
                    assertEquals(body, draft.body)
                    assertEquals(listOf("фото.jpg","счёт.pdf","фото.jpg"), draft.attachments.map { it.name })
                    assertEquals(listOf(1,2,3), draft.attachments.map {
                        app.contentResolver.openInputStream(Uri.parse(it.uri))!!.use { input -> input.read() }
                    })
                    app.contentResolver.call(photo, "grant", null, null)
                    screen.onActivity { it.startActivity(share("Заказ с фото", source("6/1.jpg"), pdf)) }
                    awaitSubject("Заказ с фото")
                    app.contentResolver.call(photo, "revoke", null, null)
                    screen.recreate()
                    awaitSubject("Заказ с фото")
                    ui.waitUntil(15000) { ui.onAllNodesWithTag("draft-photo", useUnmergedTree=true).fetchSemanticsNodes().size == 1 }
                    val strip = ui.onNodeWithTag("draft-attachments").fetchSemanticsNode().boundsInRoot
                    assertTrue(strip.top >= ui.onNodeWithTag("compose-Тема").fetchSemanticsNode().boundsInRoot.bottom)
                    assertTrue(strip.bottom <= ui.onNodeWithTag("compose-body").fetchSemanticsNode().boundsInRoot.top)
                    ui.onNodeWithText("2 вложения", substring=true).assertExists()
                    ui.onNodeWithContentDescription("Удалить счёт.pdf").performClick()
                    ui.onNodeWithText("1 вложение", substring=true).assertExists()
                    ui.onNodeWithTag("draft-photo", useUnmergedTree=true).assertIsDisplayed()
                    assertPhotoDrawn()
                    ui.onNodeWithContentDescription("Удалить 1.jpg").performClick()
                    ui.onNodeWithTag("draft-attachments").assertDoesNotExist()
                    ui.onNodeWithTag("compose-body").assertTextEquals(body)
                    app.contentResolver.call(photo, "grant", null, null)
                    screen.onActivity {
                        it.startActivity(share("Не все файлы", source("4/большой.pdf"), source("5/пропал.txt")))
                    }
                    ui.waitUntil(15000) { ui.onAllNodesWithText("Импорт письма").fetchSemanticsNodes().isNotEmpty() }
                    ui.onNodeWithText("большой.pdf", substring=true).assertExists()
                    ui.onNodeWithText("пропал.txt", substring=true).assertExists()
                    ui.onNodeWithText("Понятно").performClick()
                    awaitSubject("Не все файлы")
                    assertFalse(db.actions().any { it.accountId in ids && it.kind == ActionKind.SEND })
                    assertFalse(db.messages().any { it.accountId in ids && it.localFolder == "outbox" })
                }
            } finally {
                runBlocking { repo.setDefaultAccount(original); repo.removeAccount(account.id); repo.removeAccount(second.id) }
            }
        }
    }

    // Check the rendered window as well as Compose semantics. PixelCopy of just the
    // Compose layer can miss a scrolling parent around a hardware-accelerated WebView.
    private fun assertPhotoDrawn() {
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        var last: android.graphics.Bitmap? = null
        try {
            ui.waitUntil(15000) {
                val capture = automation.takeScreenshot() ?: return@waitUntil false
                val frame = try { capture.copy(android.graphics.Bitmap.Config.ARGB_8888, false) }
                    finally { capture.recycle() } ?: return@waitUntil false
                last?.recycle()
                last = frame
                val pixels = IntArray(frame.width * frame.height)
                frame.getPixels(pixels, 0, frame.width, 0, 0, frame.width, frame.height)
                var gold = 0
                var red = 0
                var blue = 0
                for (y in 0 until frame.height step 4) {
                    for (x in 0 until frame.width step 4) {
                        val pixel = pixels[y * frame.width + x]
                        val r = android.graphics.Color.red(pixel)
                        val g = android.graphics.Color.green(pixel)
                        val b = android.graphics.Color.blue(pixel)
                        if (r > 225 && g in 170..224 && b < 130) gold++
                        if (r > 180 && g < 65 && b < 105) red++
                        if (b > 190 && g in 80..160 && r < 80) blue++
                    }
                }
                gold > 25 && red > 8 && blue > 8
            }
        } finally {
            last?.let { frame ->
                app.openFileOutput("compose-shared-photo.png", 0).use {
                    check(frame.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it))
                }
                frame.recycle()
            }
        }
    }

    @Test fun failedFilesAreNamedAndGoodOnesRemainInOrder() {
        val first = source("1/фото.jpg")
        app.contentResolver.call(first, "grant", null, null)
        val intent = share("Ошибки", first, source("4/большой.pdf"), source("5/пропал.txt"))
        intent.clipData!!.addItem(ClipData.Item(source("2/счёт.pdf")))
        val result = runBlocking { SharedDrafts(app).read(intent, "sender") }
        try {
            assertEquals(body, result.draft.body)
            assertEquals(listOf("фото.jpg", "счёт.pdf"), result.draft.attachments.map { it.name })
            assertEquals(2, result.errors.size)
            assertTrue(result.errors[0].contains("большой.pdf") && result.errors[0].contains("20 МБ"))
            assertTrue(result.errors[1].contains("пропал.txt") && result.errors[1].contains("прочитать"))
        } finally {
            SharedDrafts(app).discard(result.draft.id)
            app.contentResolver.call(first, "revoke", null, null)
        }
    }
}
