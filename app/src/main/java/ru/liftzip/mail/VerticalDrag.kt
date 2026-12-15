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
import kotlin.math.roundToInt

/** Only direct vertical drags use this gain. Velocity and touch coordinates stay native. */
internal class VerticalDrag {
    companion object {
        private const val GAIN = 1.15f

        // Nested scroll must return finger distance so unused motion can still pull to refresh.
        inline fun consume(finger: Float, move: (Float) -> Float): Float {
            if (!finger.isFinite() || finger == 0f) return 0f
            val target = finger * GAIN
            val travel = move(target)
            if (travel == target) return finger
            return (travel / GAIN).coerceIn(minOf(0f, finger), maxOf(0f, finger))
        }
    }

    // WebView scrolls in integer pixels. Preserve the fraction even during very slow drags.
    private var remainder = 0f
    fun reset() { remainder = 0f }
    fun step(finger: Float): Int {
        val raw = finger * GAIN + remainder
        val pixels = raw.roundToInt()
        remainder = raw - pixels
        return pixels
    }
}

@Composable
internal fun Modifier.mailVerticalScroll(state: ScrollState): Modifier {
    val connection = remember(state) {
        object : NestedScrollConnection {
            override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                if (source != NestedScrollSource.UserInput || !state.isScrollInProgress) return Offset.Zero
                return Offset(0f, -VerticalDrag.consume(-available.y, state::dispatchRawDelta))
            }
        }
    }
    return nestedScroll(connection).verticalScroll(state)
}
