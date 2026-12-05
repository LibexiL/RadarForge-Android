package com.libexil.radarforge

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.os.Handler
import android.os.Looper
import android.widget.LinearLayout
import com.libexil.radarforge.core.Field
import com.libexil.radarforge.core.Nst
import com.libexil.radarforge.core.S3
import com.libexil.radarforge.core.Net
import com.libexil.radarforge.core.StormCone
import com.libexil.radarforge.core.Time
import com.libexil.radarforge.ui.C
import com.libexil.radarforge.ui.ConeDraw
import com.libexil.radarforge.ui.MapState
import com.libexil.radarforge.ui.OverlayView
import com.libexil.radarforge.ui.W
import com.libexil.radarforge.ui.dpi
import java.util.concurrent.Executors
import kotlin.math.atan2
import kotlin.math.hypot

/**
 * Automatic storm tracks: the NWS storm-cell tracking product (Level III NST) for the scan on screen. Strong storms
 * (50 dBZ and up) get a cone with quarter-hour times; weaker cells a thin line. Tapping a storm shows its speed,
 * heading and the towns in its path with arrival times.
 */
class StormTracks(private val a: MainActivity) {
    private val main = Handler(Looper.getMainLooper())
    private val exec = Executors.newSingleThreadExecutor { r -> Thread(r, "rf-nst").apply { isDaemon = true; priority = Thread.NORM_PRIORITY - 1 } }
    private val p get() = a.prefs

    private class Listing(val keys: List<Pair<String, Long>>, val atMs: Long)
    private val listings = HashMap<String, Listing>()            // "SHV_NST_2026_12_05_" -> keys
    private val products = object : LinkedHashMap<String, Nst.Product>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Nst.Product>) = size > 24
    }
    private val failed = HashMap<String, Long>()
    private val busy = HashSet<String>()

    /** What's on screen now. */
    private var shown: Nst.Product? = null
    private var cells: List<Shown> = emptyList()
    private var shownKey = ""

    private class Shown(val cell: Nst.Cell, val dbz: Float?, val cone: StormCone?)

    fun enabled() = p.layer("storm_tracks")

    /** Called on every rebuild: the scan on screen ([timeMs], 0 = now) and its lowest reflectivity tilt. */
    fun update(siteId: String?, timeMs: Long, ref: Field?) {
        if (!enabled() || siteId == null) { if (shown != null) { shown = null; cells = emptyList(); shownKey = "" }; return }
        val l3 = Nst.l3Id(siteId)
        val t = if (timeMs > 0) timeMs else System.currentTimeMillis()
        val keys = keysAround(l3, t)
        val key = keys?.let { Nst.pick(it, t) }
        val prod = key?.let { products[it] }
        if (key != null && prod == null) download(key)
        if (prod == null) {                       // nothing for this scan (yet)
            shown = null; cells = emptyList(); shownKey = ""
            return
        }
        val sk = "$key|${ref?.key}"
        if (sk == shownKey) return
        shown = prod
        shownKey = sk
        cells = prod.cells.map { c ->
            val dbz = ref?.let { strongest(it, c.x, c.y) }
            val strong = if (ref == null) true else (dbz ?: 0f) >= StormCone.STRONG_DBZ
            Shown(c, dbz, if (strong) StormCone.forStorm(c.x, c.y, c.motion, prod.volumeMs) else null)
        }
    }

    /** The listing of NST files for the day(s) around [t] (null while it's being fetched). */
    private fun keysAround(l3: String, t: Long): List<Pair<String, Long>>? {
        val days = linkedSetOf(dayPrefix(l3, t - 30 * 60_000L), dayPrefix(l3, t))
        val out = ArrayList<Pair<String, Long>>()
        var missing = false
        val now = System.currentTimeMillis()
        for (prefix in days) {
            val l = listings[prefix]
            val today = prefix == dayPrefix(l3, now)
            // today's list is looked at again once a minute (a new file follows each volume)
            if (l == null || (today && now - l.atMs > 60_000L)) list(prefix)
            if (l == null) missing = true else out.addAll(l.keys)
        }
        return if (missing && out.isEmpty()) null else out
    }

    private fun dayPrefix(l3: String, t: Long) = "${l3.uppercase()}_NST_${Time.fmtUtc(t, "yyyy_MM_dd")}_"

    private fun list(prefix: String) {
        if (!busy.add("L$prefix")) return
        if (System.currentTimeMillis() - (failed["L$prefix"] ?: 0L) < 60_000L) { busy.remove("L$prefix"); return }
        exec.execute {
            val keys = try {
                S3.listAll(L3_BUCKET, prefix).objects.mapNotNull { o -> Nst.keyTime(o.key)?.let { o.key to it } }
            } catch (e: Exception) { RfLog.w("NST list $prefix: $e"); null }
            main.post {
                busy.remove("L$prefix")
                if (keys == null) failed["L$prefix"] = System.currentTimeMillis()
                else { listings[prefix] = Listing(keys, System.currentTimeMillis()); shownKey = ""; a.rebuild() }
            }
        }
    }

    private fun download(key: String) {
        if (!busy.add(key)) return
        if (System.currentTimeMillis() - (failed[key] ?: 0L) < 60_000L) { busy.remove(key); return }
        exec.execute {
            val prod = try { Nst.parse(Net.getBytes(S3.objectUrl(L3_BUCKET, key), 20_000)) }
                       catch (e: Exception) { RfLog.w("NST $key: $e"); null }
            main.post {
                busy.remove(key)
                if (prod == null) failed[key] = System.currentTimeMillis()
                else { products[key] = prod; shownKey = ""; a.rebuild() }
            }
        }
    }

    /** Strongest reflectivity within 4 km of (x, y). */
    private fun strongest(f: Field, x: Float, y: Float): Float? {
        var best = Float.NaN
        var dy = -4f
        while (dy <= 4f) {
            var dx = -4f
            while (dx <= 4f) {
                if (dx * dx + dy * dy <= 16f) {
                    val px = x + dx; val py = y + dy
                    val az = (Math.toDegrees(atan2(px.toDouble(), py.toDouble())) + 360.0) % 360.0
                    val v = f.sample(az, hypot(px, py).toDouble())?.value
                    if (v != null && !v.isNaN() && (best.isNaN() || v > best)) best = v
                }
                dx += 1f
            }
            dy += 1f
        }
        return if (best.isNaN()) null else best
    }

    fun shutdown() = exec.shutdownNow()

    // ---------------------------------------------------------------- drawing
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeJoin = Paint.Join.ROUND; strokeCap = Paint.Cap.ROUND }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val label = Paint(Paint.ANTI_ALIAS_FLAG).apply { typeface = android.graphics.Typeface.DEFAULT_BOLD }
    private val halo = Paint(Paint.ANTI_ALIAS_FLAG).apply { typeface = android.graphics.Typeface.DEFAULT_BOLD; style = Paint.Style.STROKE; color = 0xe6000000.toInt(); strokeJoin = Paint.Join.ROUND }
    private val path = Path()

    inner class Decor : OverlayView.Decor {
        override fun draw(c: Canvas, r: RectF, state: MapState, density: Float) {
            val prod = shown ?: return
            if (!enabled() || cells.isEmpty() || state.viewWidthKm() > 1200) return
            val textPx = 11f * a.resources.displayMetrics.scaledDensity * p.mapTextScale
            val fx = { km: Float -> state.toScreenX(r, km) }
            val fy = { km: Float -> state.toScreenY(r, km) }
            // weak cells under the cones
            for (s in cells) if (s.cone == null) drawCell(c, r, state, s, density, textPx)
            for (s in cells) {
                val cone = s.cone ?: continue
                drawPast(c, r, state, s.cell, density, true)
                ConeDraw.draw(c, cone, prod.volumeMs, fx, fy, density, textPx)
                dot(c, fx(s.cell.x), fy(s.cell.y), 4.2f * density)
                if (s.cell.id.isNotEmpty()) text(c, s.cell.id, fx(s.cell.x) + 7 * density, fy(s.cell.y) - 6 * density, textPx, density)
            }
        }

        override fun tap(km: FloatArray, r: RectF, state: MapState, density: Float): Boolean {
            if (!enabled() || shown == null) return false
            val tol = 16f * density / state.scale
            val near = cells.minByOrNull { hypot(it.cell.x - km[0], it.cell.y - km[1]) }
            val hit = near?.takeIf { hypot(it.cell.x - km[0], it.cell.y - km[1]) <= tol }
                ?: cells.filter { it.cone?.nearCentre(km[0], km[1], tol) == true }.minByOrNull { it.cone!!.length }
                ?: return false
            showCard(hit)
            return true
        }
    }

    private fun drawCell(c: Canvas, r: RectF, state: MapState, s: Shown, density: Float, textPx: Float) {
        val cell = s.cell
        val x = state.toScreenX(r, cell.x); val y = state.toScreenY(r, cell.y)
        if (x < r.left - 300 || x > r.right + 300 || y < r.top - 300 || y > r.bottom + 300) return
        drawPast(c, r, state, cell, density, false)
        if (cell.fcst.size >= 4) {
            poly(r, state, cell.fcst)
            stroke.color = 0x8c000000.toInt(); stroke.strokeWidth = 3f * density; c.drawPath(path, stroke)
            stroke.color = 0xbe96d2ff.toInt(); stroke.strokeWidth = 1.3f * density; c.drawPath(path, stroke)
        }
        dot(c, x, y, 3f * density)
        if (cell.id.isNotEmpty() && state.viewWidthKm() < 350) text(c, cell.id, x + 6 * density, y - 5 * density, textPx * 0.9f, density)
    }

    private fun drawPast(c: Canvas, r: RectF, state: MapState, cell: Nst.Cell, density: Float, strong: Boolean) {
        if (cell.past.size < 4) return
        poly(r, state, cell.past)
        stroke.color = 0xaa000000.toInt(); stroke.strokeWidth = 3f * density; c.drawPath(path, stroke)
        stroke.color = if (strong) 0xe6ffffff.toInt() else 0xa0ffffff.toInt(); stroke.strokeWidth = 1.3f * density; c.drawPath(path, stroke)
        fill.color = stroke.color
        var i = 2
        while (i + 1 < cell.past.size) { c.drawCircle(state.toScreenX(r, cell.past[i]), state.toScreenY(r, cell.past[i + 1]), 1.9f * density, fill); i += 2 }
    }

    private fun poly(r: RectF, state: MapState, xy: FloatArray) {
        path.reset()
        var i = 0
        while (i + 1 < xy.size) {
            val x = state.toScreenX(r, xy[i]); val y = state.toScreenY(r, xy[i + 1])
            if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
            i += 2
        }
    }

    private fun dot(c: Canvas, x: Float, y: Float, rad: Float) {
        fill.color = 0xff000000.toInt(); c.drawCircle(x, y, rad + 1.2f, fill)
        fill.color = 0xffffffff.toInt(); c.drawCircle(x, y, rad, fill)
    }

    private fun text(c: Canvas, s: String, x: Float, y: Float, px: Float, density: Float) {
        label.textSize = px; halo.textSize = px; halo.strokeWidth = 3f * density
        c.drawText(s, x, y, halo)
        label.color = 0xffffffff.toInt()
        c.drawText(s, x, y, label)
    }

    // ---------------------------------------------------------------- the card
    private fun showCard(s: Shown) {
        val prod = shown ?: return
        val cell = s.cell
        val uv = cell.motion
        val col = W.vCol(a)
        fun lp(top: Int = 0) = LinearLayout.LayoutParams(-1, -2).apply { topMargin = top }
        val head = if (uv != null && StormCone.speedKmh(uv) >= StormCone.MIN_KMH) {
            val hd = StormCone.heading(uv)
            "${StormCone.speedText(StormCone.speedKmh(uv), p.distUnits)}  ${Math.round(hd)}° ${StormCone.compass(hd)}"
        } else "Barely moving"
        col.addView(W.text(a, head, 22f, C.text, true), lp(a.dpi(2f)))
        val sub = listOfNotNull("Storm ${cell.id}".trim(), s.dbz?.let { "${Math.round(it)} dBZ" },
            "tracked ${Time.local(prod.volumeMs, "h:mm a")}").joinToString(" · ")
        col.addView(W.text(a, sub, 13.5f, C.dim), lp(a.dpi(4f)))
        val cone = s.cone ?: StormCone.forStorm(cell.x, cell.y, uv, prod.volumeMs)
        val towns = cone?.towns(a.geo?.cities) ?: emptyList()
        val live = System.currentTimeMillis() - prod.volumeMs < 20 * 60_000L
        if (towns.isEmpty()) {
            col.addView(W.text(a, if (cone == null) "Not moving enough to forecast a path." else "No towns in its path in the next hour.", 15f, C.text), lp(a.dpi(14f)))
        }
        for (t in towns) {
            val row = W.hRow(a, 0f)
            row.addView(W.text(a, t.name, 17f, C.text, true), LinearLayout.LayoutParams(0, -2, 1f))
            val at = prod.volumeMs + (t.minutes * 60_000).toLong()
            val left = Math.round((at - System.currentTimeMillis()) / 60_000.0)
            val txt = if (live) (if (left > 0) "$left min" else "now") else Time.local(at, "h:mm a")
            row.addView(W.text(a, txt, 15f, C.dim))
            col.addView(row, lp(a.dpi(12f)))
            col.addView(android.view.View(a).apply { setBackgroundColor(C.border) }, LinearLayout.LayoutParams(-1, a.dpi(1f)).apply { topMargin = a.dpi(10f) })
        }
        col.addView(W.note(a, "From the NWS storm cell tracking (NST). The cone allows for the storm turning; times are estimates – follow the official warnings."), lp(a.dpi(14f)))
        a.sheets.show("Storm track", col, fullHeight = towns.size > 6)
    }

    companion object {
        const val L3_BUCKET = "unidata-nexrad-level3"
    }
}
