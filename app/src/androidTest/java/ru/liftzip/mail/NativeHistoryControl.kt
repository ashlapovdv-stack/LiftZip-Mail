package ru.liftzip.mail

import android.graphics.Rect
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.ComponentActivity
import androidx.compose.ui.geometry.Rect as ComposeRect
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.ComposeContentTestRule
import androidx.compose.ui.test.junit4.AndroidComposeTestRule
import androidx.test.ext.junit.rules.ActivityScenarioRule
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.jsoup.Jsoup

// These fixtures have no other grey fill in the left quarter of the reader.
internal fun ComposeContentTestRule.paintedHistoryCapsule(): Offset {
    val root = onRoot()
    var target: Offset? = null
    waitUntil(15_000) {
        val pixels = root.captureToImage().toPixelMap()
        find@ for (y in pixels.height / 5 until pixels.height * 3 / 4 step 2) {
            for (x in 0 until pixels.width / 4 - 8 step 2) {
                val solid = (0..8 step 2).all { dx ->
                    (0..4 step 2).all { dy ->
                        val pixel = pixels[x + dx, y + dy]
                        kotlin.math.abs(pixel.red - 230f / 255f) < 0.005f &&
                            kotlin.math.abs(pixel.green - pixel.red) < 0.005f &&
                            kotlin.math.abs(pixel.blue - pixel.red) < 0.005f
                    }
                }
                if (solid) {
                    target = Offset(x + 4f, y + 2f)
                    break@find
                }
            }
        }
        target != null
    }
    return checkNotNull(target)
}

/** Tests interact with the actual WebView accessibility button, not a Compose proxy. */
internal class NativeHistoryControl(
    private val rule: AndroidComposeTestRule<ActivityScenarioRule<ComponentActivity>, ComponentActivity>,
    private val label: String
) {
    private fun node(): AccessibilityNodeInfo? {
        fun find(root: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
            root ?: return null
            if(root.contentDescription?.toString()==label || root.text?.toString()==label)return root
            for(i in 0 until root.childCount)find(root.getChild(i))?.let{return it}
            return null
        }
        val automation=InstrumentationRegistry.getInstrumentation().uiAutomation
        // Native page replacement invalidates Chromium virtual node IDs. Query a
        // fresh accessibility snapshot rather than a cached pre-navigation tree.
        if(android.os.Build.VERSION.SDK_INT>=34)automation.clearCache()
        return find(automation.rootInActiveWindow)
    }
    fun exists() = node()!=null
    fun assertExists()=apply {
        try {
            rule.waitUntil(15_000){exists()}
        } catch (failure: androidx.compose.ui.test.ComposeTimeoutException) {
            // Distinguish missing HTML from a Chromium accessibility bridge failure.
            rule.runOnUiThread {
                fun locate(v: View): MailHtmlWebView? {
                    if(v is MailHtmlWebView)return v
                    if(v is ViewGroup)for(i in 0 until v.childCount)locate(v.getChildAt(i))?.let{return it}
                    return null
                }
                val view=locate(rule.activity.window.decorView)
                val document=runCatching {
                    val field=MailHtmlWebView::class.java.getDeclaredField("document").apply{isAccessible=true}
                    field.get(view) as? MailHtmlDocument
                }.getOrNull()
                val html=document?.html.orEmpty()
                if(view!=null) {
                    val visible=Rect()
                    val shown=view.getGlobalVisibleRect(visible)
                    val chain=mutableListOf<String>()
                    var ancestor: View?=view
                    while(ancestor!=null) {
                        val location=IntArray(2);ancestor.getLocationOnScreen(location)
                        chain+="${ancestor.javaClass.simpleName}(shown=${ancestor.isShown},visibility=${ancestor.visibility},alpha=${ancestor.alpha},xy=${location.joinToString()},size=${ancestor.width}x${ancestor.height},scroll=${ancestor.scrollX},${ancestor.scrollY})"
                        ancestor=ancestor.parent as? View
                    }
                    android.util.Log.e("MailHistoryDiagnosis","visible=$shown rect=$visible focus=${view.hasWindowFocus()} scale=${view.scale} relative=${view.relativeScale()} ancestors=${chain.joinToString(" -> ")}")
                }
                android.util.Log.e("MailHistoryDiagnosis",
                    "label=$label webView=${view!=null} attached=${view?.isAttachedToWindow} " +
                    "progress=${view?.progress} enabled=${view?.interactionEnabled} " +
                    "generation=${view?.documentGeneration()} htmlLength=${html.length} " +
                    "labelInHtml=${html.contains(label)} historyLinks=${org.jsoup.Jsoup.parse(html).select("a[aria-expanded]").size}")
            }
            val automation=InstrumentationRegistry.getInstrumentation().uiAutomation
            if(android.os.Build.VERSION.SDK_INT>=34)automation.clearCache()
            val root=automation.rootInActiveWindow
            val descriptions=mutableListOf<String>()
            fun collect(node: AccessibilityNodeInfo?,depth: Int) {
                if(node==null || depth>12 || descriptions.size>=80)return
                val value=node.contentDescription?.toString() ?: node.text?.toString()
                if(!value.isNullOrBlank())descriptions+=value.take(90)
                for(i in 0 until node.childCount)collect(node.getChild(i),depth+1)
            }
            collect(root,0)
            android.util.Log.e("MailHistoryDiagnosis","accessibilityRoot=${root!=null} labels=${descriptions.joinToString(" | ")}")
            runCatching {
                automation.takeScreenshot()?.let{saveDeviceBitmap(it,"history-accessibility-timeout")}
            }.onFailure{android.util.Log.e("MailHistoryDiagnosis","Could not capture failure screen",it)}
            throw failure
        }
    }
    fun assertIsDisplayed()=apply { assertExists();assertTrue(node()!!.isVisibleToUser) }
    fun performScrollTo()=apply {
        if(!exists()) {
            // Chromium exposes only nearby virtual nodes. Find scrolls the real
            // document to this text before requesting its accessibility action.
            var view: MailHtmlWebView?=null
            rule.runOnUiThread {
                fun find(v: View): MailHtmlWebView? {
                    if(v is MailHtmlWebView)return v
                    if(v is ViewGroup)for(i in 0 until v.childCount)find(v.getChildAt(i))?.let{return it}
                    return null
                }
                view=find(rule.activity.window.decorView)
                view?.setFindListener{active,total,done->
                    android.util.Log.e("MailHistoryDiagnosis","findCallback active=$active total=$total done=$done")
                    if(done && total>0){view?.setFindListener(null);view?.findNext(true)}
                }
                view?.findAllAsync("⋯ "+label.substringAfterLast(": "))
            }
            assertExists()
            rule.runOnUiThread{view?.setFindListener(null);view?.clearMatches()}
        }
        assertExists()
        node()!!.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SHOW_ON_SCREEN.id)
        rule.waitForIdle()
    }
    /** Measure actual paint in the long-letter fixture. Chromium can omit the virtual
     * node after a jump of 100,000 CSS pixels. Never use find or scroll to restore it.
     * The only solid #e6e6e6 shape in the left of the body is the history capsule. */
    private fun paintedBounds(viewport: Rect, density: Float): Rect {
        val root = rule.onRoot()
        val origin = root.fetchSemanticsNode().boundsInWindow
        val image = root.captureToImage().asAndroidBitmap()
        val clip = Rect(viewport).apply { offset(-origin.left.toInt(), -origin.top.toInt()) }
        if (!clip.intersect(0, 0, image.width / 3, image.height)) return Rect()
        val row = IntArray(clip.width())
        val bounds = Rect()
        for (y in clip.top until clip.bottom) {
            image.getPixels(row, 0, row.size, clip.left, y, row.size, 1)
            var first = row.size
            var last = -1
            var solid = 0
            for (x in row.indices) {
                val color = row[x]
                if (color == 0xffe6e6e6.toInt() || color == 0xffe5e5e5.toInt() || color == 0xffe7e7e7.toInt()) {
                    if (first == row.size) first = x
                    last = x
                    solid++
                }
            }
            // Require a filled area, not grey letter edges or a horizontal divider.
            if (solid >= 12f * density) bounds.union(clip.left + first, y, clip.left + last + 1, y + 1)
            else if (!bounds.isEmpty) {
                if (bounds.height() >= 12f * density) break
                bounds.setEmpty()
            }
        }
        return if (bounds.height() >= 12f * density && bounds.width() >= 28f * density) bounds else Rect()
    }

    fun settledPaintedBounds(view: MailHtmlWebView): Rect {
        val presented = java.util.concurrent.atomic.AtomicBoolean(false)
        rule.runOnUiThread { view.afterVisualLayout { presented.set(true) } }
        var previous: Pair<Int, Int>? = null
        var stableSince = 0L
        var bounds = Rect()
        val viewport = Rect()
        var scrollY = 0
        try {
            rule.waitUntil(15_000) {
                if (!presented.get()) return@waitUntil false
                rule.runOnUiThread {
                    if (!view.getGlobalVisibleRect(viewport)) viewport.setEmpty()
                    scrollY = view.scrollY
                }
                bounds = paintedBounds(viewport, view.resources.displayMetrics.density)
                val observed = if (bounds.isEmpty) null else scrollY to bounds.top
                val now = SystemClock.uptimeMillis()
                if (observed != previous) { previous = observed; stableSince = now }
                observed != null && now - stableSince >= 100L
            }
        } catch (e: androidx.compose.ui.test.ComposeTimeoutException) {
            throw AssertionError("Painted history button did not settle: $bounds viewport=$viewport scrollY=$scrollY", e)
        }
        val virtual = Rect().also { node()?.getBoundsInScreen(it) }
        android.util.Log.i("MailHistoryTest", "painted=$bounds accessibility=$virtual scrollY=$scrollY")
        return bounds
    }
    fun performClick()=apply {
        assertIsDisplayed()
        assertTrue("Native history button must accept clicks",node()!!.performAction(AccessibilityNodeInfo.ACTION_CLICK))
        rule.waitForIdle()
    }
    data class Bounds(val boundsInRoot: ComposeRect)
    fun fetchSemanticsNode(): Bounds {
        assertExists()
        val r=Rect();node()!!.getBoundsInScreen(r)
        val origin=IntArray(2);rule.runOnUiThread{rule.activity.window.decorView.getLocationOnScreen(origin)}
        val root=rule.onRoot().fetchSemanticsNode().boundsInWindow
        return Bounds(ComposeRect(r.left-origin[0]-root.left,r.top-origin[1]-root.top,r.right-origin[0]-root.left,r.bottom-origin[1]-root.top))
    }
    fun assertExpanded(expanded: Boolean)=apply {
        rule.waitUntil(15_000) {
            var result=false
            rule.runOnUiThread {
                fun find(view: View): MailHtmlWebView? {
                    if(view is MailHtmlWebView)return view
                    if(view is ViewGroup)for(i in 0 until view.childCount)find(view.getChildAt(i))?.let{return it}
                    return null
                }
                val view=find(rule.activity.window.decorView)
                if(view!=null && view.interactionEnabled) {
                    val field=MailHtmlWebView::class.java.getDeclaredField("document").apply{isAccessible=true}
                    val document=field.get(view) as? MailHtmlDocument
                    // Signatures can also have aria-expanded. Check this exact
                    // history button, including its localized accessible name.
                    val button=document?.let{Jsoup.parse(it.html).selectFirst("a#mail-history-toggle[role=button]")}
                    result=button!=null && button.attr("aria-label")==label &&
                        button.attr("aria-expanded")==expanded.toString()
                }
            }
            result
        }
    }
}
