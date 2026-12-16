package ru.liftzip.mail

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import kotlin.math.abs
import kotlin.math.roundToInt

/** Only direct vertical drags use this gain. Velocity and touch coordinates stay native. */
internal class VerticalDrag {
    private var gain = FAST_GAIN

    private companion object {
        const val SLOW_GAIN = 1.50f
        const val FAST_GAIN = 1.15f
        const val SLOW_DP_PER_SECOND = 180f
        const val FAST_DP_PER_SECOND = 700f
    }

    // Use event time and screen density so the response is the same at 60 and 120 Hz.
    fun sample(deltaY: Float, elapsedMs: Long, density: Float) {
        if (elapsedMs <= 0L || deltaY == 0f || !deltaY.isFinite()) return
        val speed = abs(deltaY) * 1000f / (elapsedMs * density)
        val fraction = ((speed - SLOW_DP_PER_SECOND) /
            (FAST_DP_PER_SECOND - SLOW_DP_PER_SECOND)).coerceIn(0f, 1f)
        gain = SLOW_GAIN + (FAST_GAIN - SLOW_GAIN) * fraction
    }

    // Nested scroll must return finger distance so unused motion can still pull to refresh.
    inline fun consume(finger: Float, move: (Float) -> Float): Float {
        if (!finger.isFinite() || finger == 0f) return 0f
        val target = finger * gain
        val travel = move(target)
        if (travel == target) return finger
        return (travel / gain).coerceIn(minOf(0f, finger), maxOf(0f, finger))
    }

    // WebView scrolls in integer pixels. Preserve the fraction even during very slow drags.
    private var remainder = 0f
    fun reset() { remainder = 0f; gain = FAST_GAIN }
    fun step(finger: Float): Int {
        val raw = finger * gain + remainder
        val pixels = raw.roundToInt()
        remainder = raw - pixels
        return pixels
    }
}

// Observe the actual input before nested scroll. Do not consume taps, selection or pinch.
internal fun Modifier.mailNestedScroll(connection: NestedScrollConnection, drag: VerticalDrag): Modifier =
    pointerInput(drag) {
        awaitPointerEventScope {
            while (true) {
                val point = awaitPointerEvent(PointerEventPass.Initial).changes.singleOrNull()
                if (point == null || !point.previousPressed || !point.pressed) {
                    drag.reset()
                } else {
                    drag.sample(point.position.y - point.previousPosition.y,
                        point.uptimeMillis - point.previousUptimeMillis, density)
                }
            }
        }
    }.nestedScroll(connection)

@Composable
internal fun Modifier.mailVerticalScroll(state: ScrollState): Modifier {
    val drag = remember(state) { VerticalDrag() }
    val connection = remember(state) {
        object : NestedScrollConnection {
            override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                if (source != NestedScrollSource.UserInput || !state.isScrollInProgress) return Offset.Zero
                return Offset(0f, -drag.consume(-available.y, state::dispatchRawDelta))
            }
        }
    }
    return mailNestedScroll(connection, drag).verticalScroll(state)
}
