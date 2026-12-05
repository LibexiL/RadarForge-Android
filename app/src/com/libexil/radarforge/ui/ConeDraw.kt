package com.libexil.radarforge.ui

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Typeface
import com.libexil.radarforge.core.StormCone
import com.libexil.radarforge.core.Time
import kotlin.math.hypot

/** Draws a storm track cone: its outline, the centre line, a cross line and clock time every quarter hour. */
object ConeDraw {
    private val fillP = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val strokeP = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeJoin = Paint.Join.ROUND; strokeCap = Paint.Cap.ROUND }
    private val label = Paint(Paint.ANTI_ALIAS_FLAG).apply { typeface = Typeface.DEFAULT_BOLD; textAlign = Paint.Align.CENTER }
    private val halo = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.DEFAULT_BOLD; textAlign = Paint.Align.CENTER; style = Paint.Style.STROKE
        color = 0xe6000000.toInt(); strokeJoin = Paint.Join.ROUND
    }
    private val path = Path()

    /**
     * [toX] / [toY]: km to screen. [edge]: outline and text colour; [fill]: the fan (with alpha). [textPx]: label size.
     */
    fun draw(c: Canvas, cone: StormCone, startMs: Long, toX: (Float) -> Float, toY: (Float) -> Float, density: Float,
             textPx: Float, edge: Int = 0xffffffff.toInt(), fill: Int = 0, labels: Boolean = true) {
        val o = cone.outline()
        path.reset()
        var i = 0
        while (i + 1 < o.size) {
            val x = toX(o[i]); val y = toY(o[i + 1])
            if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
            i += 2
        }
        path.close()
        if (fill != 0) { fillP.color = fill; c.drawPath(path, fillP) }     // an outline by default: the radar shows through
        stroke(c, edge, 1.6f * density) { c.drawPath(path, it) }
        val ax = toX(cone.x0); val ay = toY(cone.y0)
        val e = cone.end()
        val bx = toX(e[0]); val by = toY(e[1])
        stroke(c, edge, 1.8f * density) { c.drawLine(ax, ay, bx, by, it) }
        val span = hypot(bx - ax, by - ay)
        val chords = cone.chords()
        val gap = span / maxOf(1, chords.size)
        val every = if (gap >= 52 * density) 1 else if (gap >= 26 * density) 2 else chords.size
        label.textSize = textPx; halo.textSize = textPx; halo.strokeWidth = 3f * density
        label.color = edge
        for ((k, ch) in chords.withIndex()) {
            val l = ch.left; val r = ch.right
            if (l != null && r != null) {
                val x0 = toX(l[0]); val y0 = toY(l[1]); val x1 = toX(r[0]); val y1 = toY(r[1])
                stroke(c, edge, 1.4f * density) { c.drawLine(x0, y0, x1, y1, it) }
            }
            if (labels && span > 40 * density && (chords.size - 1 - k) % every == 0) {
                val t = Time.local(startMs + (ch.minutes * 60_000).toLong(), "h:mm a")
                val cx = toX(ch.centre[0]); val cy = toY(ch.centre[1]) - 5 * density
                c.drawText(t, cx, cy, halo)
                c.drawText(t, cx, cy, label)
            }
        }
    }

    private inline fun stroke(c: Canvas, color: Int, w: Float, draw: (Paint) -> Unit) {
        strokeP.color = 0xaa000000.toInt(); strokeP.strokeWidth = w + 2.2f * (w / 1.6f).coerceAtLeast(1f)
        draw(strokeP)
        strokeP.color = color; strokeP.strokeWidth = w
        draw(strokeP)
    }
}
