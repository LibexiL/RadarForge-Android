package com.libexil.radarforge.core

import java.util.Calendar
import java.util.TimeZone
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import kotlin.math.tan

/**
 * A storm track cone: where a storm is headed over the next hour, as a widening fan with a cross line and a clock
 * time every quarter hour, and the towns inside it. Positions are km east / north of the radar.
 */
class StormCone(val x0: Float, val y0: Float, val u: Float, val v: Float, val minutes: Float, marks: List<Float>) {
    val kmPerMin = hypot(u, v)
    val dx = if (kmPerMin > 0) u / kmPerMin else 0f
    val dy = if (kmPerMin > 0) v / kmPerMin else 1f
    val length = kmPerMin * minutes
    val marks = marks.filter { it > 0 && it <= minutes + 1e-3f }

    /** The point [s] km along the track and [t] km to its left. */
    fun at(s: Float, t: Float, out: FloatArray = FloatArray(2)): FloatArray {
        out[0] = x0 + dx * s - dy * t; out[1] = y0 + dy * s + dx * t
        return out
    }

    private val radius get() = hypot(length, halfWidth(length))
    fun end(): FloatArray = at(radius, 0f)

    /** Closed outline: down the left edge, round the far arc (centred on the storm), back up the right. */
    fun outline(steps: Int = 18): FloatArray {
        val w = halfWidth(length)
        val a = atan2(w, length)
        val out = FloatArray(2 * (steps + 3))
        var k = 0
        fun put(p: FloatArray) { out[k++] = p[0]; out[k++] = p[1] }
        put(at(0f, START_KM))
        for (i in 0..steps) {
            val ang = a - 2 * a * i / steps
            put(at(radius * cos(ang), radius * sin(ang)))
        }
        put(at(0f, -START_KM))
        return out
    }

    /** A cross line per mark: minutes, left end, right end (null at the far arc), centre. */
    class Chord(val minutes: Float, val left: FloatArray?, val right: FloatArray?, val centre: FloatArray)

    fun chords(): List<Chord> = marks.map { m ->
        val s = kmPerMin * m
        if (s >= length - 1e-3f) Chord(m, null, null, at(radius, 0f))
        else { val w = halfWidth(s); Chord(m, at(s, w), at(s, -w), at(s, 0f)) }
    }

    fun contains(x: Float, y: Float): Boolean {
        val qx = x - x0; val qy = y - y0
        val s = qx * dx + qy * dy
        val t = -qx * dy + qy * dx
        return s >= 0 && hypot(s, t) <= radius && kotlin.math.abs(t) <= halfWidth(s)
    }

    /** Whether (x, y) is within [tolKm] of the centre line (a tap on a cone has to hit it, so the warning around it stays tappable). */
    fun nearCentre(x: Float, y: Float, tolKm: Float): Boolean {
        val qx = x - x0; val qy = y - y0
        val s = (qx * dx + qy * dy).coerceIn(0f, radius)
        return hypot(qx - dx * s, qy - dy * s) <= tolKm
    }

    class Town(val name: String, val minutes: Float, val x: Float, val y: Float)

    /** Towns inside the cone, soonest first, each name once. */
    fun towns(c: ProjectedCities?, minPop: Int = 1000, limit: Int = 12): List<Town> {
        if (c == null || kmPerMin <= 0) return emptyList()
        val rows = ArrayList<Town>()
        for (i in c.x.indices) {
            if (c.pop[i] < minPop || !contains(c.x[i], c.y[i])) continue
            val s = (c.x[i] - x0) * dx + (c.y[i] - y0) * dy
            rows.add(Town(c.names[i], s / kmPerMin, c.x[i], c.y[i]))
        }
        rows.sortBy { it.minutes }
        val seen = HashSet<String>()
        return rows.filter { seen.add(it.name) }.take(limit)
    }

    companion object {
        const val HALF_ANGLE = 20.0         // degrees each side of the motion
        const val START_KM = 3f
        const val STRONG_DBZ = 50f          // storms this strong get a cone; weaker cells a thin track
        const val MIN_KMH = 8f
        const val MARK_MIN = 15
        const val FIRST_MARK_MIN = 6
        const val SPAN_MIN = 66

        fun halfWidth(s: Float): Float = START_KM + s * tan(Math.toRadians(HALF_ANGLE)).toFloat()

        /** Minutes from [startMs] to each quarter hour on the clock the cone marks (about the next hour). */
        fun marks(startMs: Long): List<Float> {
            val first = startMs + FIRST_MARK_MIN * 60_000L
            val c = Calendar.getInstance(TimeZone.getTimeZone("UTC"))
            c.timeInMillis = first
            c.set(Calendar.SECOND, 0); c.set(Calendar.MILLISECOND, 0)
            val min = c.get(Calendar.MINUTE)
            c.add(Calendar.MINUTE, (MARK_MIN - min % MARK_MIN) % MARK_MIN)
            if (c.timeInMillis < first) c.add(Calendar.MINUTE, MARK_MIN)
            val out = ArrayList<Float>()
            while (c.timeInMillis - startMs <= SPAN_MIN * 60_000L) {
                out.add((c.timeInMillis - startMs) / 60_000f)
                c.add(Calendar.MINUTE, MARK_MIN)
            }
            return out
        }

        /** The cone for a storm now at (x, y) moving [uv] km/min, marked from [startMs]; null when too slow. */
        fun forStorm(x: Float, y: Float, uv: FloatArray?, startMs: Long): StormCone? {
            if (uv == null || speedKmh(uv) < MIN_KMH) return null
            val mk = marks(startMs)
            if (mk.isEmpty()) return null
            return StormCone(x, y, uv[0], uv[1], mk.last(), mk)
        }

        fun speedKmh(uv: FloatArray) = hypot(uv[0], uv[1]) * 60f
        fun heading(uv: FloatArray): Double = (Math.toDegrees(atan2(uv[0].toDouble(), uv[1].toDouble())) + 360.0) % 360.0
        fun compass(deg: Double) = arrayOf("N", "NE", "E", "SE", "S", "SW", "W", "NW")[((deg % 360) / 45.0 + 0.5).toInt() % 8]

        /** "25 mph" / "22 kt" / "40 km/h" following the distance units ("mi", "nm", "km"). */
        fun speedText(kmh: Float, units: String): String = when (units) {
            "nm" -> "${Math.round(kmh / 1.852f)} kt"
            "km" -> "${Math.round(kmh)} km/h"
            else -> "${Math.round(kmh / 1.609344f)} mph"
        }
    }
}
