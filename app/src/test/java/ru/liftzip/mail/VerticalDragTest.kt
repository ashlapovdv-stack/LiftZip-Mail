package ru.liftzip.mail

import org.junit.Assert.*
import org.junit.Test

class VerticalDragTest {
    @Test fun consumedDistanceIsInFingerPixelsEvenAtAnEdge() {
        for (direction in listOf(1f, -1f)) {
            val finger = direction * 100f
            val consumed = VerticalDrag.consume(finger) { target ->
                assertEquals(direction * 115f, target, 0.001f)
                target
            }
            assertEquals(finger, consumed, 0f)
            assertEquals(direction * 40f, VerticalDrag.consume(finger) { direction * 46f }, 0.001f)
            assertEquals(0f, VerticalDrag.consume(finger) { 0f }, 0f)
            assertEquals(finger, VerticalDrag.consume(finger) { direction * 116f }, 0f)
        }
    }

    @Test fun slowGesturesKeepFractionalPixelsAndReverseWithoutDrift() {
        val drag = VerticalDrag()
        assertEquals(115, (1..100).sumOf { drag.step(1f) })
        assertEquals(-115, (1..100).sumOf { drag.step(-1f) })
        drag.step(0.4f)
        drag.reset()
        assertEquals(0, drag.step(0.4f))
    }
}
