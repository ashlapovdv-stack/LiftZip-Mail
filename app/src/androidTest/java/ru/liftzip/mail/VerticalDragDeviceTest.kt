package ru.liftzip.mail

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.ScrollState
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class VerticalDragDeviceTest {
    @get:Rule val rule = createComposeRule()

    // Measure mid-gesture to exclude both touch slop and fling velocity.
    private fun checkDrag(position: () -> Int) {
        val surface = rule.onNodeWithTag("surface")
        surface.performTouchInput { down(center); moveBy(Offset(0f, -80f)) }
        val start = rule.runOnIdle { position() }
        surface.performTouchInput { moveBy(Offset(0f, -200f)) }
        val up = rule.runOnIdle { position() }
        surface.performTouchInput { moveBy(Offset(0f, 100f)) }
        val back = rule.runOnIdle { position() }
        // Change speed without lifting. Each slow sample moves by just one pixel.
        surface.performTouchInput { repeat(60) { moveBy(Offset(0f, -1f), 16L) } }
        val slowUp = rule.runOnIdle { position() }
        surface.performTouchInput { repeat(40) { moveBy(Offset(0f, 1f), 16L) } }
        val slowBack = rule.runOnIdle { position() }
        surface.performTouchInput { cancel() }
        assertEquals(90f, (slowUp - back).toFloat(), 1f)
        assertEquals(60f, (slowUp - slowBack).toFloat(), 1f)
        assertEquals(230f, (up - start).toFloat(), 1f)
        assertEquals(115f, (up - back).toFloat(), 1f)
    }

    @Test fun inboxAdaptsToFingerSpeed() {
        val list = LazyListState()
        val connection = InboxScrollConnection(InboxChromeController(), mutableFloatStateOf(1f),
            mutableStateOf(true), { true }, { !list.canScrollBackward }, { false }, {}, {}, list)
        rule.setContent {
            LazyColumn(Modifier.fillMaxSize().testTag("surface").mailNestedScroll(connection, connection.drag), state = list) {
                items(30) { Spacer(Modifier.fillMaxWidth().height(100.dp)) }
            }
        }
        checkDrag { list.firstVisibleItemIndex * list.layoutInfo.visibleItemsInfo.first().size + list.firstVisibleItemScrollOffset }
    }

    @Test fun editorAdaptsToFingerSpeed() {
        val scroll = ScrollState(0)
        rule.setContent {
            Column(Modifier.fillMaxSize().testTag("surface").mailVerticalScroll(scroll)) {
                Spacer(Modifier.fillMaxWidth().height(3000.dp))
            }
        }
        checkDrag { scroll.value }
    }
}
