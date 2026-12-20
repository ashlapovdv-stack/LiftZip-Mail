package ru.liftzip.mail

import android.graphics.Color
import android.graphics.Paint
import android.graphics.pdf.PdfDocument
import android.net.Uri
import androidx.activity.ComponentActivity
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.*
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PdfPreviewDeviceTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()
    private val file get() = File(rule.activity.cacheDir, "preview-test.pdf")
    private var back = false
    private var external = false

    @After fun cleanup() { file.delete() }

    private fun writePdf(pages: Int) {
        val pdf = PdfDocument()
        try {
            val ink = Paint(Paint.ANTI_ALIAS_FLAG)
            for (number in 1..pages) {
                val height = if (number == 3) 300 else 672
                val page = pdf.startPage(PdfDocument.PageInfo.Builder(480, height, number).create())
                with(page.canvas) {
                    drawColor(Color.WHITE)
                    ink.color = Color.rgb(27, 95, 188)
                    ink.textSize = 12f
                    drawText("СПЕЦИФИКАЦИЯ   /   0$number", 30f, 42f, ink)
                    drawLine(30f, 55f, 450f, 55f, ink)
                    ink.color = Color.rgb(30, 45, 70)
                    ink.textSize = 22f
                    drawText(listOf("Оборудование", "Комплектующие", "Размеры", "Итоги")[number - 1], 30f, 93f, ink)
                    ink.textSize = 13f
                    for (line in 1..(height - 145) / 30) {
                        val y = 110f + 30f * line
                        drawText("Позиция  $number.$line", 30f, y, ink)
                        drawText("${line + number} шт.", 405f, y, ink)
                        ink.alpha = 45
                        drawLine(30f, y + 10f, 450f, y + 10f, ink)
                        ink.alpha = 255
                    }
                    drawText("Лист $number", 30f, height - 20f, ink)
                }
                pdf.finishPage(page)
            }
            file.outputStream().use { pdf.writeTo(it) }
        } finally {
            pdf.close()
        }
    }

    private fun open(pages: Int = 4) {
        if (pages == 0) file.writeText("invalid PDF") else writePdf(pages)
        val attachment = OpenedAttachment(Uri.fromFile(file).toString(), "Спецификация.pdf", "application/pdf")
        rule.setContent {
            MailTheme { AttachmentPreviewScreen(attachment, onBack = { back = true }, onExternal = { external = true }) }
        }
    }

    private fun page(number: Int) = rule.onNodeWithContentDescription("Страница $number из 4")

    // Stop before lifting the finger so the assertion observes the drag, not a velocity-dependent fling.
    private fun drag(upwards: Boolean) {
        rule.onRoot().performTouchInput {
            val dy = width * if (upwards) -1f else 1f
            down(center - Offset(0f, dy / 2))
            repeat(10) { moveBy(Offset(0f, dy / 10)) }
            advanceEventTime(400)
            up()
        }
        rule.waitForIdle()
    }

    @Test fun scrollAcrossPagesByTouch() {
        open()
        rule.waitUntil(10_000) { rule.onNodeWithText("1 / 4").isDisplayed() }
        drag(true)
        rule.onNodeWithText("2 / 4").assertIsDisplayed()
        rule.waitUntil(10_000) { page(1).isDisplayed() && page(2).isDisplayed() }
        val first = page(1).fetchSemanticsNode().boundsInRoot
        val second = page(2).fetchSemanticsNode().boundsInRoot
        assertTrue(second.top > first.bottom && second.top - first.bottom < first.width * 0.05f)
        assertEquals(first.width, second.width, 1f)
        rule.onNodeWithContentDescription("Следующая страница").assertDoesNotExist()
        rule.onNodeWithContentDescription("Предыдущая страница").assertDoesNotExist()
        saveDeviceScreenshot(rule, "pdf-continuous")
        drag(true)
        rule.waitUntil(10_000) { page(3).isDisplayed() }
        val landscape = page(3).getUnclippedBoundsInRoot()
        assertTrue(landscape.width > landscape.height)
        repeat(3) { drag(true) }
        rule.waitUntil(10_000) { page(4).isDisplayed() }
        rule.onNodeWithText("4 / 4").assertIsDisplayed()
        repeat(5) { drag(false) }
        rule.waitUntil(10_000) { page(1).isDisplayed() }
        rule.onNodeWithText("1 / 4").assertIsDisplayed()
        rule.onNodeWithContentDescription("Открыть в другом приложении").performClick()
        rule.onNodeWithContentDescription("Назад к письму").performClick()
        rule.runOnIdle { assertTrue(back && external) }
    }

    @Test fun pinchKeepsTheFocusAndScalesTheNextSheet() {
        open()
        rule.waitUntil(10_000) { page(1).isDisplayed() }
        val list = rule.onNodeWithTag("pdf-document")
        val initial = page(1).getUnclippedBoundsInRoot()
        val focusY = list.getUnclippedBoundsInRoot().let { it.top + it.height / 2 }
        fun zoom(from: Float, to: Float) = list.performTouchInput {
            val a = Offset(width * from, 0f)
            val b = Offset(width * to, 0f)
            pinch(center - a, center - b, center + a, center + b)
        }
        zoom(0.13f, 0.26f)
        val enlarged = page(1).getUnclippedBoundsInRoot()
        assertEquals(2f, enlarged.height / initial.height, 0.05f)
        assertEquals((focusY - initial.top) / initial.height, (focusY - enlarged.top) / enlarged.height, 0.02f)
        drag(true)
        rule.waitUntil(10_000) { page(2).isDisplayed() }
        assertEquals(enlarged.height.value, page(2).getUnclippedBoundsInRoot().height.value, 1f)
        zoom(0.30f, 0.10f)
        assertEquals(initial.height.value, page(2).getUnclippedBoundsInRoot().height.value, 1f)
    }

    @Test fun singlePageNeedsNoCounter() {
        open(pages = 1)
        rule.waitUntil(10_000) { rule.onNodeWithContentDescription("Страница 1 из 1").isDisplayed() }
        rule.onNodeWithText("1 / 1").assertDoesNotExist()
    }

    @Test fun unreadableDocumentStillOffersExternalViewer() {
        open(pages = 0)
        val button = rule.onNodeWithText("Открыть в другом приложении")
        rule.waitUntil(10_000) { button.isDisplayed() }
        button.performClick()
        rule.runOnIdle { assertTrue(external) }
    }
}
