package ru.liftzip.mail

import android.content.ClipData
import android.content.ClipboardManager
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Exercise Chromium's native hit test and the system clipboard with a real, held touch. */
@RunWith(AndroidJUnit4::class)
class ReaderLinkDeviceTest {
    @Test fun wrappedPlainLinkCopiesEntireTarget() {
        val url = "https://shop.example.org/product/" + "a".repeat(180) +
            "?at=ab-12&sh=xy%2Bz+9#options"
        checkLink(HtmlMail.document("", url + "\n\nТекст письма", emptyList()), url, 31f)
    }

    @Test fun htmlLabelCopiesDestinationAndShortTapStillOpensIt() {
        val url = "https://shop.example.org/item?id=42&source=mail%20client#spec"
        val html = """<a href="https://shop.example.org/item?id=42&amp;source=mail%20client#spec">Посмотреть товар</a>"""
        checkLink(HtmlMail.document(html, "", emptyList()), url, 12f)
    }

    private fun checkLink(document: MailHtmlDocument, target: String, lineY: Float) {
        ActivityScenario.launch(ComponentActivity::class.java).use { screen ->
            val rendered = CountDownLatch(1)
            val copied = CountDownLatch(1)
            val navigated = CountDownLatch(1)
            val opened = CopyOnWriteArrayList<String>()
            val sentinel = "clipboard-before-hold"
            lateinit var view: MailHtmlWebView
            lateinit var clipboard: ClipboardManager
            val change = ClipboardManager.OnPrimaryClipChangedListener {
                if (clipboard.primaryClip?.getItemAt(0)?.text?.toString() == target) copied.countDown()
            }
            screen.onActivity { activity ->
                clipboard = requireNotNull(activity.getSystemService(ClipboardManager::class.java))
                view = MailHtmlWebView(activity, { null }, { opened.add(it); navigated.countDown() }, {}, ready = { rendered.countDown() })
                activity.setContentView(view)
                view.show(document)
            }
            try {
                assertTrue("Reader did not render", rendered.await(30, TimeUnit.SECONDS))
                screen.onActivity {
                    clipboard.setPrimaryClip(ClipData.newPlainText("test", sentinel))
                    clipboard.addPrimaryClipChangedListener(change)
                }
                fun touch(action: Int, down: Long) = screen.onActivity {
                    val scale = view.fittedScale()
                    val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, 36f * scale, lineY * scale, 0)
                    event.source = InputDevice.SOURCE_TOUCHSCREEN
                    try { view.dispatchTouchEvent(event) } finally { event.recycle() }
                }
                val start = SystemClock.uptimeMillis()
                touch(MotionEvent.ACTION_DOWN, start)
                try {
                    assertTrue("Holding a link must copy its complete URL before release",
                        copied.await(6, TimeUnit.SECONDS))
                } finally { touch(MotionEvent.ACTION_UP, start) }
                screen.onActivity {
                    assertEquals(target, clipboard.primaryClip!!.getItemAt(0).text.toString())
                    assertTrue("Holding a link must not open it", opened.isEmpty())
                }
                val tap = SystemClock.uptimeMillis()
                touch(MotionEvent.ACTION_DOWN, tap)
                touch(MotionEvent.ACTION_UP, tap)
                assertTrue("A short tap should open the link", navigated.await(5, TimeUnit.SECONDS))
                assertEquals(listOf(target), opened.toList())
            } finally {
                screen.onActivity {
                    clipboard.removePrimaryClipChangedListener(change)
                    (view.parent as? ViewGroup)?.removeView(view)
                    view.release()
                }
            }
        }
    }
}
