package ru.liftzip.mail

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathBuilder
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.unit.dp

/** Shared silhouettes for the list, message actions and selection tools. */
internal object MailIcons {
    private fun outline(name: String, dot: Boolean = false, width: Float = 1.8f, draw: PathBuilder.() -> Unit) =
        ImageVector.Builder(name, 24.dp, 24.dp, 24f, 24f).apply {
            path(stroke = SolidColor(Color.Black), strokeLineWidth = width,
                strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round) { draw() }
            if (dot) path(fill = SolidColor(Color.Black)) {
                moveTo(19.5f, 2f)
                curveTo(23.9f, 2f, 23.9f, 8.6f, 19.5f, 8.6f)
                curveTo(15.1f, 8.6f, 15.1f, 2f, 19.5f, 2f)
                close()
            }
        }.build()

    val blue = Color(0xFF1262D6)
    val violet = Color(0xFF713AC6)
    val gold = Color(0xFFE99C06)

    private fun response(forward: Boolean) = outline(if (forward) "Forward" else "Reply", width = 2.25f) {
        fun x(value: Float) = if (forward) 24f - value else value
        moveTo(x(9f), 5f); lineTo(x(3f), 11f); lineTo(x(9f), 17f)
        moveTo(x(3f), 11f); lineTo(x(13.5f), 11f)
        curveTo(x(18.5f), 11f, x(21f), 14f, x(21f), 19f)
    }

    val reply = response(false)
    val forward = response(true)
    val download = outline("SaveAttachment") {
        moveTo(12f, 3f); lineTo(12f, 15f)
        moveTo(7.5f, 10.5f); lineTo(12f, 15f); lineTo(16.5f, 10.5f)
        moveTo(3f, 15f); lineTo(3f, 18f); curveTo(3f, 20f, 4f, 21f, 6f, 21f)
        lineTo(18f, 21f); curveTo(20f, 21f, 21f, 20f, 21f, 18f); lineTo(21f, 15f)
    }
    val star = outline("Star") {
        moveTo(12f, 2.5f); lineTo(15f, 8.6f); lineTo(21.8f, 9.6f)
        lineTo(16.9f, 14.4f); lineTo(18.1f, 21.1f); lineTo(12f, 17.9f)
        lineTo(5.9f, 21.1f); lineTo(7.1f, 14.4f); lineTo(2.2f, 9.6f)
        lineTo(9f, 8.6f); close()
    }
    val scale = outline("OriginalSize") {
        moveTo(3f, 9f); lineTo(3f, 4f); lineTo(8f, 4f)
        moveTo(16f, 4f); lineTo(21f, 4f); lineTo(21f, 9f)
        moveTo(21f, 15f); lineTo(21f, 20f); lineTo(16f, 20f)
        moveTo(8f, 20f); lineTo(3f, 20f); lineTo(3f, 15f)
    }
    val selectAll = outline("SelectAll") {
        moveTo(16.5f, 14f); lineTo(16.5f, 19f)
        curveTo(16.5f, 20.4f, 15.4f, 21.5f, 14f, 21.5f); lineTo(5f, 21.5f)
        curveTo(3.6f, 21.5f, 2.5f, 20.4f, 2.5f, 19f); lineTo(2.5f, 10f)
        curveTo(2.5f, 8.6f, 3.6f, 7.5f, 5f, 7.5f); lineTo(10f, 7.5f)
        moveTo(7.5f, 4f); curveTo(8f, 3f, 8.8f, 2.5f, 10f, 2.5f); lineTo(19f, 2.5f)
        curveTo(20.4f, 2.5f, 21.5f, 3.6f, 21.5f, 5f); lineTo(21.5f, 14f)
        curveTo(21.5f, 15.2f, 21f, 16f, 20f, 16.5f)
        moveTo(6.5f, 13.8f); lineTo(9.4f, 16.7f); lineTo(17.5f, 8.6f)
    }

    val read = outline("OpenEnvelope") {
        moveTo(2.5f, 9f); lineTo(10.8f, 3.2f)
        curveTo(11.6f, 2.7f, 12.4f, 2.7f, 13.2f, 3.2f); lineTo(21.5f, 9f)
        lineTo(21.5f, 18.5f); curveTo(21.5f, 20f, 20.5f, 21f, 19f, 21f)
        lineTo(5f, 21f); curveTo(3.5f, 21f, 2.5f, 20f, 2.5f, 18.5f); close()
        moveTo(3f, 9.5f); lineTo(12f, 15.2f); lineTo(21f, 9.5f)
    }

    val unread = outline("UnreadEnvelope", dot = true) {
        moveTo(13.5f, 5f); lineTo(5f, 5f); curveTo(3.5f, 5f, 2.5f, 6f, 2.5f, 7.5f)
        lineTo(2.5f, 17.5f); curveTo(2.5f, 19f, 3.5f, 20f, 5f, 20f)
        lineTo(19f, 20f); curveTo(20.5f, 20f, 21.5f, 19f, 21.5f, 17.5f); lineTo(21.5f, 11f)
        moveTo(3f, 7f); lineTo(12f, 13.5f); lineTo(16.5f, 10.3f)
    }

    val spam = outline("SpamShield") {
        moveTo(12f, 2f); lineTo(20.5f, 5.5f); lineTo(20.5f, 11f)
        curveTo(20.5f, 15.7f, 17.4f, 19.4f, 12f, 22f)
        curveTo(6.6f, 19.4f, 3.5f, 15.7f, 3.5f, 11f); lineTo(3.5f, 5.5f); close()
        moveTo(12f, 7.4f); lineTo(12f, 12.1f)
        moveTo(12f, 15.7f); lineTo(12f, 15.8f)
    }

    val delete = outline("Trash") {
        moveTo(3f, 6f); lineTo(21f, 6f)
        moveTo(9f, 6f); lineTo(9f, 4f); curveTo(9f, 3f, 9.5f, 2.5f, 10.5f, 2.5f)
        lineTo(13.5f, 2.5f); curveTo(14.5f, 2.5f, 15f, 3f, 15f, 4f); lineTo(15f, 6f)
        moveTo(5f, 6f); lineTo(6f, 19f); curveTo(6.1f, 20.5f, 7f, 21.5f, 8.5f, 21.5f)
        lineTo(15.5f, 21.5f); curveTo(17f, 21.5f, 17.9f, 20.5f, 18f, 19f); lineTo(19f, 6f)
        moveTo(10f, 10f); lineTo(10f, 17f)
        moveTo(14f, 10f); lineTo(14f, 17f)
    }
}
