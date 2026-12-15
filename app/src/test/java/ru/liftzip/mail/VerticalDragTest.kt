package ru.liftzip.mail

import org.junit.Assert.*
import org.junit.Test

class VerticalDragTest {
    @Test fun consumedDistanceIsInFingerPixelsEvenAtAnEdge() {
        for (direction in listOf(1f, -1f)) {
            val drag = VerticalDrag()
            drag.sample(direction * 50f, 16L, 2f)
            val finger = direction * 100f
            val consumed = drag.consume(finger) { target ->
                assertEquals(direction * 115f, target, 0.001f)
                target
            }
            assertEquals(finger, consumed, 0f)
            assertEquals(direction * 40f, drag.consume(finger) { direction * 46f }, 0.001f)
            assertEquals(0f, drag.consume(finger) { 0f }, 0f)
            assertEquals(finger, drag.consume(finger) { direction * 116f }, 0f)
        }
    }

    @Test fun slowGesturesKeepFractionalPixelsAndReverseWithoutDrift() {
        val drag = VerticalDrag()
        drag.sample(1f, 16L, 3f)
        assertEquals(150, (1..100).sumOf { drag.step(1f) })
        assertEquals(-150, (1..100).sumOf { drag.step(-1f) })
        drag.reset()
        drag.sample(80f, 16L, 3f)
        assertEquals(115, drag.step(100f))
        drag.step(0.4f)
        drag.reset()
        assertEquals(0, drag.step(0.4f))
    }

    @Test fun slowAndFastMotionAreIndependentOfDisplayDensityAndEventRate() {
        for (density in listOf(1f, 2.625f, 3.5f)) {
            for (ms in listOf(8L, 16L, 32L)) {
                val drag = VerticalDrag()
                fun travel(dpPerSecond: Float): Float {
                    drag.sample(dpPerSecond * ms * density / 1000f, ms, density)
                    var result = 0f
                    drag.consume(100f) { result = it; it }
                    return result
                }
                assertEquals(150f, travel(100f), 0.001f)
                assertEquals(132.5f, travel(-440f), 0.001f)
                assertEquals(115f, travel(900f), 0.001f)
                assertEquals(150f, travel(-100f), 0.001f)
                assertEquals(40f, drag.consume(100f) { 60f }, 0.001f)
                assertEquals(0f, drag.consume(-100f) { 0f }, 0f)
            }
        }
    }
}
