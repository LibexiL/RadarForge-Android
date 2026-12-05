package com.libexil.radarforge.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.widget.OverScroller
import com.libexil.radarforge.core.Alert
import com.libexil.radarforge.core.Chaser
import com.libexil.radarforge.core.ColorTable
import com.libexil.radarforge.core.Field
import com.libexil.radarforge.core.Geo
import com.libexil.radarforge.core.MapRaster
import com.libexil.radarforge.core.Measure
import com.libexil.radarforge.core.MesoDiscussion
import com.libexil.radarforge.core.Product
import com.libexil.radarforge.core.ProjectedCities
import com.libexil.radarforge.core.StormCone
import com.libexil.radarforge.core.Site
import com.libexil.radarforge.core.StormReport
import com.libexil.radarforge.core.Time
import java.util.IdentityHashMap
import java.util.Locale
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/**
 * Drawn above the GL map: city labels, radar sites, storm reports, chasers, panel headers,
 * colour legends, the inspector, and the measuring tools. Also turns touches into pan / zoom / taps.
 */
class OverlayView(ctx: Context, private val state: MapState) : View(ctx) {

    interface Callbacks {
        fun onMapMoved()
        fun onSiteTapped(site: Site)
        fun onAlertsTapped(alerts: List<Alert>)
        fun onPanelTapped(index: Int)
        fun onReportsTapped(reports: List<StormReport>)
        fun onChasersTapped(chasers: List<Chaser>)
        fun onMcdTapped(mcds: List<MesoDiscussion>)
        /** A tap on the map at (lat, lon) that nothing else claimed; true if it was used (SPC outlook). */
        fun onMapTapped(lat: Double, lon: Double): Boolean
        /** The user dragged the map (stops following their location; zooming doesn't). */
        fun onUserMovedMap()
        /** A measuring tool changed (points added / moved, mode switched). */
        fun onToolChanged()
        /** Where a storm placed at [startKm] will be after [minutes] (from the storm motion setting). */
        fun trackEndFor(startKm: FloatArray, minutes: Int): FloatArray
        /** The inspector cross-hair moved to [km] in panel [panel] (null: hidden). */
        fun onInspect(km: FloatArray?, panel: Int)
    }

    enum class Tool { NONE, DISTANCE, TRACK, PEN }

    /** A text label on the map at a km position (SPC outlook risk names). */
    class MapLabel(val text: String, val color: Int, val x: Float, val y: Float)

    class PanelInfo(
        val product: Product,
        val field: Field?,
        val table: ColorTable,
        val title: String,          // "KTLX  BR 0.5°"
        val subtitle: String,       // "19:42:10Z · 3 min ago"
        val note: String?,          // e.g. "previous volume" / "loading…"
        /** Model maps: a stepped legend instead of the colour table's. */
        val legend: Legend? = null,
        /** Model maps: what the inspector says at a point (replaces the radar readout). */
        val readout: ((FloatArray) -> List<String>)? = null,
        /** Model maps: wind barbs as x, y (km), u, v (kts) per barb, drawn with north corrected for [barbProj]. */
        val barbs: FloatArray? = null,
        val barbProj: Geo.Aeqd? = null,
        /** Model maps: contour labels (km positions). */
        val labels: List<MapLabel> = emptyList(),
        /** Show [title] / [subtitle] in the corner (model maps: which field each panel is); radar panels show just a note. */
        val labelled: Boolean = false,
    )

    /** A legend of coloured steps: [stops] value -> colour; [names] labels whole sections (precipitation type). */
    class Legend(val stops: List<Pair<Float, Int>>, val units: String, val names: List<Pair<Int, String>>? = null, val decimals: Int = 0)

    /** Extra things drawn on the map (tropical storms, winter / tropical warning areas). */
    interface Decor {
        /** Drawn under the labels ([below]) or above the markers. */
        val below: Boolean get() = false
        fun draw(c: Canvas, r: RectF, state: MapState, density: Float)
        /** A tap at [km]; true if handled. */
        fun tap(km: FloatArray, r: RectF, state: MapState, density: Float): Boolean = false
    }

    var decor: List<Decor> = emptyList()
    /** More inspector lines for the radar map (snowfall / rainfall totals at the spot). */
    var extraReadout: ((FloatArray) -> List<String>)? = null

    var callbacks: Callbacks? = null
    var panels: List<PanelInfo> = emptyList()
    var cities: ProjectedCities? = null
    var sites: List<Site> = emptyList()
    var siteXY = FloatArray(0)
    var currentSite = ""
    var alerts: List<Alert> = emptyList()
    var proj: Geo.Aeqd? = null
    var locationKm: FloatArray? = null
    var showCities = true
    var showSites = true
    var showLegend = true
    var velUnits = "kts"
    var distUnits = "mi"

    // storm reports, chasers and SPC labels (positions in km, two floats per item)
    var reports: List<StormReport> = emptyList()
    var reportXY = FloatArray(0)
    var reportHours = 6
    var chasers: List<Chaser> = emptyList()
    var chaserXY = FloatArray(0)
    var chaserNames = true
    var mcds: List<MesoDiscussion> = emptyList()
    var mcdXY = FloatArray(0)
    var outlookLabels: List<MapLabel> = emptyList()

    /** Time of the scan shown in the active panel (storm-track times count from it). */
    var dataTimeMs = 0L

    // ---------------------------------------------------------------- the pen
    /** One finger draws a stroke; a second finger cancels it and pans / zooms instead. */
    private fun penTouch(e: MotionEvent) {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                penTwoFinger = false
                val p = state.panelAt(e.x, e.y)
                if (p < 0) return
                penPanel = p
                penLive.clear()
                val km = state.toKm(p, e.x, e.y)
                penLive.add(km[0]); penLive.add(km[1])
                penLastX = e.x; penLastY = e.y
                penDrawing = true
                scroller.forceFinished(true)
            }
            MotionEvent.ACTION_MOVE -> if (penDrawing && e.pointerCount == 1) {
                if (hypot(e.x - penLastX, e.y - penLastY) >= 2.5f * density) {
                    val km = state.toKm(penPanel, e.x, e.y)
                    penLive.add(km[0]); penLive.add(km[1])
                    penLastX = e.x; penLastY = e.y
                    invalidate()
                }
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                penTwoFinger = true
                if (penDrawing) { penDrawing = false; penLive.clear(); invalidate() }
            }
            MotionEvent.ACTION_UP -> if (penDrawing) {
                penDrawing = false
                commitPenStroke()
            }
            MotionEvent.ACTION_CANCEL -> { penDrawing = false; penLive.clear(); invalidate() }
        }
    }

    private fun commitPenStroke() {
        val p = proj
        if (p == null || penLive.isEmpty()) { penLive.clear(); invalidate(); return }
        if (penLive.size == 2) { penLive.add(penLive[0] + 0.01f); penLive.add(penLive[1]) }   // a tap: a dot
        val n = penLive.size / 2
        val ll = DoubleArray(n * 2)
        for (k in 0 until n) {
            val g = p.inverse(penLive[2 * k].toDouble(), penLive[2 * k + 1].toDouble())
            ll[2 * k] = g[0]; ll[2 * k + 1] = g[1]
        }
        penStrokes.add(PenStroke(ll, penColor, penWidthDp))
        penLive.clear()
        invalidate()
        onPenChanged?.invoke()
    }

    private fun penKmOf(st: PenStroke, p: Geo.Aeqd): FloatArray {
        if (penKmProj !== p) { penKm.clear(); penKmProj = p }
        return penKm.getOrPut(st) {
            val n = st.ll.size / 2
            FloatArray(n * 2).also { out -> for (k in 0 until n) p.forward(st.ll[2 * k], st.ll[2 * k + 1], out, 2 * k) }
        }
    }

    private fun strokePath(r: RectF, km: FloatArray, count: Int) {
        penPath.rewind()
        if (count < 2) return
        penPath.moveTo(state.toScreenX(r, km[0]), state.toScreenY(r, km[1]))
        var k = 2
        while (k + 1 < count) {
            val x = state.toScreenX(r, km[k]); val y = state.toScreenY(r, km[k + 1])
            if (k + 3 < count) {          // smooth: curve through the midpoints
                val nx = state.toScreenX(r, km[k + 2]); val ny = state.toScreenY(r, km[k + 3])
                penPath.quadTo(x, y, (x + nx) / 2, (y + ny) / 2)
            } else penPath.lineTo(x, y)
            k += 2
        }
    }

    private fun drawPen(c: Canvas, r: RectF) {
        if (penStrokes.isEmpty() && penLive.isEmpty()) return
        val p = proj
        // drawings scale a little with the zoom so they keep matching what was circled, within limits
        val zoomF = (state.scale / 1.5f).coerceIn(0.6f, 1.6f).let { Math.sqrt(it.toDouble()).toFloat() }
        fun stroke(km: FloatArray, count: Int, color: Int, w: Float) {
            strokePath(r, km, count)
            penPaint.color = 0x99000000.toInt()
            penPaint.strokeWidth = (w + 2.2f) * density * zoomF
            c.drawPath(penPath, penPaint)
            penPaint.color = color
            penPaint.strokeWidth = w * density * zoomF
            c.drawPath(penPath, penPaint)
        }
        if (p != null) for (st in penStrokes) { val km = penKmOf(st, p); stroke(km, km.size, st.color, st.widthDp) }
        if (penLive.size >= 2) {
            val km = FloatArray(penLive.size) { penLive[it] }
            val pts = if (km.size == 2) floatArrayOf(km[0], km[1], km[0] + 0.01f, km[1]) else km
            stroke(pts, pts.size, penColor, penWidthDp)
        }
    }

    /** Saved form: "color,width,lat,lon,lat,lon…" per stroke, strokes separated by ";". */
    fun penText(): String = penStrokes.joinToString(";") { st ->
        buildString {
            append(st.color); append(','); append(st.widthDp)
            for (v in st.ll) { append(','); append(String.format(java.util.Locale.US, "%.5f", v)) }
        }
    }

    fun setPenText(text: String) {
        penStrokes.clear(); penKm.clear()
        for (part in text.split(';')) {
            val f = part.split(',')
            if (f.size < 6) continue
            try {
                val ll = DoubleArray((f.size - 2) / 2 * 2) { f[2 + it].toDouble() }
                penStrokes.add(PenStroke(ll, f[0].toInt(), f[1].toFloat()))
            } catch (_: NumberFormatException) {}
        }
        invalidate()
    }

    // ---------------------------------------------------------------- measuring tools
    var tool = Tool.NONE
        private set

    /** Screen y where the floating top bar ends and the bottom dock starts: labels and legends stay between. */
    var insetTop = 0f
    var insetBottom = Float.MAX_VALUE
    /** The display cutout / side navigation bar (landscape): labels and legends keep clear of them too. */
    var insetLeft = 0f
    var insetRight = 0f
    private val safe = RectF()

    // ---- the pen: freehand drawings kept in latitude/longitude, so they stay put across radars and zooms
    class PenStroke(val ll: DoubleArray, val color: Int, val widthDp: Float)
    val penStrokes = ArrayList<PenStroke>()
    var penColor = 0xffffd400.toInt()
    var penWidthDp = 3.5f
    /** Called when a stroke is added or removed (to save them). */
    var onPenChanged: (() -> Unit)? = null
    private val penKm = java.util.IdentityHashMap<PenStroke, FloatArray>()
    private var penKmProj: Geo.Aeqd? = null
    private val penLive = ArrayList<Float>()          // the stroke being drawn, km x,y pairs
    private var penPanel = -1
    private var penDrawing = false
    private var penTwoFinger = false
    private var penLastX = 0f
    private var penLastY = 0f
    private val penPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND
    }
    private val penPath = Path()
    /** Distance tool points (km). */
    val ruler = ArrayList<FloatArray>()
    /** Storm track: the storm now (A) and after [trackMinutes] (B), km. */
    var trackA: FloatArray? = null
        private set
    var trackB: FloatArray? = null
        private set
    var trackMinutes = 60
        private set
    var trackStartMs = 0L
        private set
    var trackEtas: List<Measure.Eta> = emptyList()
        private set
    val trackHalfWidthKm = 10.0
    private var dragHandle: Int? = null
    private var dragPanel = 0
    private var dragDownX = 0f
    private var dragDownY = 0f
    private var dragMoved = false
    private val touchSlop = android.view.ViewConfiguration.get(ctx).scaledTouchSlop

    /** Inspector position (km) or null when hidden. */
    var inspectKm: FloatArray? = null
        private set(v) {
            field = v
            callbacks?.onInspect(v, inspectPanel)
        }
    private var inspectPanel = 0
    private var inspectDragging = false

    // ---------------------------------------------------------------- paints
    private val density = resources.displayMetrics.density
    private val sp = resources.displayMetrics.scaledDensity
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val cityPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 12.5f * sp; color = C.cityText }
    private val cityHalo = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 12.5f * sp; color = C.halo; style = Paint.Style.STROKE; strokeWidth = 3.2f * density; strokeJoin = Paint.Join.ROUND
    }
    private val headBold = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 14f * sp; typeface = Typeface.DEFAULT_BOLD; color = C.labelText }
    private val headSmall = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 12f * sp; color = Themes.withAlpha(C.labelText, 0xc0) }
    private val legendText = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 10.5f * sp; color = C.labelText; textAlign = Paint.Align.CENTER }
    private val siteText = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 11f * sp; typeface = Typeface.DEFAULT_BOLD; color = C.siteText }
    private val siteHalo = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 11f * sp; typeface = Typeface.DEFAULT_BOLD; color = C.halo; style = Paint.Style.STROKE; strokeWidth = 3f * density
    }
    private val readBig = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 17f * sp; typeface = Typeface.DEFAULT_BOLD; color = C.labelText }
    private val readSmall = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 12f * sp; color = Themes.withAlpha(C.labelText, 0xd0) }
    private val tmpRect = RectF()
    private val occupied = ArrayList<RectF>()
    private val legendBitmaps = IdentityHashMap<ColorTable, Bitmap>()
    private val legendClip = Path()

    // ---------------------------------------------------------------- gestures
    private val scroller = OverScroller(ctx)
    private var flingX = 0
    private var flingY = 0
    private var scaledInGesture = false

    private val scaleDetector = ScaleGestureDetector(ctx, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScaleBegin(d: ScaleGestureDetector): Boolean {
            scroller.forceFinished(true)
            scaledInGesture = true
            return true
        }

        override fun onScale(d: ScaleGestureDetector): Boolean {
            val i = state.panelAt(d.focusX, d.focusY).coerceAtLeast(0)
            state.zoomAt(i, d.focusX, d.focusY, d.scaleFactor)
            moved()
            return true
        }
    })

    private val gestures = GestureDetector(ctx, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent): Boolean {
            scroller.forceFinished(true)
            scaledInGesture = false
            return true
        }

        override fun onScroll(e1: MotionEvent?, e2: MotionEvent, dx: Float, dy: Float): Boolean {
            if (inspectDragging) return true
            if (tool == Tool.PEN && e2.pointerCount < 2) return true      // one finger draws; two pan
            state.panBy(-dx, -dy)
            if (!scaledInGesture && e2.pointerCount == 1 && hypot(dx, dy) > 0.5f) callbacks?.onUserMovedMap()
            moved()
            return true
        }

        override fun onFling(e1: MotionEvent?, e2: MotionEvent, vx: Float, vy: Float): Boolean {
            if (inspectDragging || scaledInGesture) return true
            if (tool == Tool.PEN && !penTwoFinger) return true
            flingX = 0; flingY = 0
            scroller.fling(0, 0, vx.toInt(), vy.toInt(), -100_000, 100_000, -100_000, 100_000)
            postInvalidateOnAnimation()
            return true
        }

        override fun onDoubleTap(e: MotionEvent): Boolean = true

        override fun onDoubleTapEvent(e: MotionEvent): Boolean {
            if (e.actionMasked == MotionEvent.ACTION_UP && !scaledInGesture && tool != Tool.PEN) {
                val fx = e.x
                val fy = e.y                     // the event object is reused after this call
                val i = state.panelAt(fx, fy).coerceAtLeast(0)
                var last = 1f
                animateFloat(1f, 2f, 260) { f ->
                    state.zoomAt(i, fx, fy, f / last)
                    last = f
                    moved()
                }
            }
            return true
        }

        override fun onLongPress(e: MotionEvent) {
            if (tool == Tool.PEN) return
            val i = state.panelAt(e.x, e.y)
            if (i < 0) return
            inspectPanel = i
            inspectKm = state.toKm(i, e.x, e.y)
            inspectDragging = true
            performHapticFeedback(HAPTIC_FEEDBACK_ENABLED_LONG_PRESS)
            invalidate()
        }

        override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
            if (inspectKm != null) {
                inspectKm = null
                invalidate()
                return true
            }
            val i = state.panelAt(e.x, e.y)
            if (i < 0) return false
            if (tool != Tool.NONE) {
                toolTap(i, e.x, e.y)
                return true
            }
            if (tapMarkers(i, e.x, e.y)) return true
            run {
                val km = state.toKm(i, e.x, e.y)
                val r = state.panelRects().getOrNull(i) ?: return@run
                for (d in decor.asReversed()) if (d.tap(km, r, state, density)) return true
            }
            if (tapSite(i, e.x, e.y)) return true
            if (tapAlerts(i, e.x, e.y)) return true
            if (state.panelCount > 1 && i != state.activePanel) {
                callbacks?.onPanelTapped(i)
                return true
            }
            if (tapMcd(i, e.x, e.y)) return true
            val ll = proj?.let { p -> state.toKm(i, e.x, e.y).let { km -> p.inverse(km[0].toDouble(), km[1].toDouble()) } }
            if (ll != null && callbacks?.onMapTapped(ll[0], ll[1]) == true) return true
            callbacks?.onPanelTapped(i)
            return true
        }
    })

    private fun moved() {
        callbacks?.onMapMoved()
        invalidate()
    }

    /** HAPTIC_FEEDBACK_ENABLED_LONG_PRESS isn't public: use the long-press constant. */
    private val HAPTIC_FEEDBACK_ENABLED_LONG_PRESS = android.view.HapticFeedbackConstants.LONG_PRESS

    // two-finger tap: zoom out
    private var twoDownMs = 0L
    private var twoMoved = false
    private val twoStart = FloatArray(4)

    private fun trackTwoFingerTap(e: MotionEvent) {
        when (e.actionMasked) {
            MotionEvent.ACTION_POINTER_DOWN -> if (e.pointerCount == 2) {
                twoDownMs = e.eventTime; twoMoved = false
                twoStart[0] = e.getX(0); twoStart[1] = e.getY(0); twoStart[2] = e.getX(1); twoStart[3] = e.getY(1)
            } else twoDownMs = 0L
            MotionEvent.ACTION_MOVE -> if (twoDownMs > 0 && e.pointerCount >= 2) {
                if (hypot(e.getX(0) - twoStart[0], e.getY(0) - twoStart[1]) > touchSlop ||
                    hypot(e.getX(1) - twoStart[2], e.getY(1) - twoStart[3]) > touchSlop) twoMoved = true
            }
            MotionEvent.ACTION_POINTER_UP -> {
                if (twoDownMs > 0 && e.pointerCount == 2 && !twoMoved && e.eventTime - twoDownMs < 320) {
                    val fx = (twoStart[0] + twoStart[2]) / 2; val fy = (twoStart[1] + twoStart[3]) / 2
                    val i = state.panelAt(fx, fy).coerceAtLeast(0)
                    var last = 1f
                    animateFloat(1f, 0.5f, 240) { f ->
                        state.zoomAt(i, fx, fy, f / last)
                        last = f
                        moved()
                    }
                }
                twoDownMs = 0L
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> twoDownMs = 0L
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        trackTwoFingerTap(e)
        if (tool == Tool.PEN) penTouch(e)
        else if (tool != Tool.NONE && !inspectDragging && handleDrag(e)) return true
        if (inspectDragging) {
            when (e.actionMasked) {
                MotionEvent.ACTION_MOVE -> {
                    val i = state.panelAt(e.x, e.y)
                    if (i >= 0) { inspectPanel = i; inspectKm = state.toKm(i, e.x, e.y); invalidate() }
                    return true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    inspectDragging = false
                    gestures.onTouchEvent(e)
                    return true
                }
            }
        }
        scaleDetector.onTouchEvent(e)
        gestures.onTouchEvent(e)
        return true
    }

    override fun computeScroll() {
        if (scroller.computeScrollOffset()) {
            val x = scroller.currX
            val y = scroller.currY
            state.panBy((x - flingX).toFloat(), (y - flingY).toFloat())
            flingX = x; flingY = y
            callbacks?.onMapMoved()
            postInvalidateOnAnimation()
        }
    }

    fun hideInspector() {
        if (inspectKm == null) return
        inspectKm = null
        invalidate()
    }

    private fun tapSite(panel: Int, x: Float, y: Float): Boolean {
        if (!showSites || state.viewWidthKm() > 3000) return false
        val r = state.panelRects().getOrNull(panel) ?: return false
        val tol = 22f * density
        var best = -1
        var bestD = tol
        for (k in sites.indices) {
            val sx = state.toScreenX(r, siteXY[2 * k])
            val sy = state.toScreenY(r, siteXY[2 * k + 1])
            val d = hypot(sx - x, sy - y)
            if (d < bestD) { bestD = d; best = k }
        }
        if (best < 0) return false
        callbacks?.onSiteTapped(sites[best])
        return true
    }

    private fun tapAlerts(panel: Int, x: Float, y: Float): Boolean {
        val p = proj ?: return false
        if (alerts.isEmpty()) return false
        val km = state.toKm(panel, x, y)
        val ll = p.inverse(km[0].toDouble(), km[1].toDouble())
        val hits = alerts.filter { it.contains(ll[0], ll[1]) }.sortedByDescending { it.style.priority }
        if (hits.isEmpty()) return false
        callbacks?.onAlertsTapped(hits)
        return true
    }

    /** Storm reports and chasers under the finger: the closest kind wins, with everything of it nearby. */
    private fun tapMarkers(panel: Int, x: Float, y: Float): Boolean {
        if (reports.isEmpty() && chasers.isEmpty()) return false
        val r = state.panelRects().getOrNull(panel) ?: return false
        val tol = 20f * density
        fun dist(xy: FloatArray, k: Int) = hypot(state.toScreenX(r, xy[2 * k]) - x, state.toScreenY(r, xy[2 * k + 1]) - y)
        var best = tol
        var kind = 0
        for (k in reports.indices) if (2 * k + 1 < reportXY.size) dist(reportXY, k).let { if (it < best) { best = it; kind = 1 } }
        for (k in chasers.indices) if (2 * k + 1 < chaserXY.size) dist(chaserXY, k).let { if (it < best) { best = it; kind = 2 } }
        when (kind) {
            1 -> callbacks?.onReportsTapped(reports.indices.filter { 2 * it + 1 < reportXY.size && dist(reportXY, it) < tol }
                .sortedBy { dist(reportXY, it) }.map { reports[it] })
            2 -> callbacks?.onChasersTapped(chasers.indices.filter { 2 * it + 1 < chaserXY.size && dist(chaserXY, it) < tol }
                .sortedBy { dist(chaserXY, it) }.map { chasers[it] })
            else -> return false
        }
        return true
    }

    private fun tapMcd(panel: Int, x: Float, y: Float): Boolean {
        val p = proj ?: return false
        if (mcds.isEmpty()) return false
        val km = state.toKm(panel, x, y)
        val ll = p.inverse(km[0].toDouble(), km[1].toDouble())
        val hits = mcds.filter { it.contains(ll[0], ll[1]) }
        if (hits.isEmpty()) return false
        callbacks?.onMcdTapped(hits)
        return true
    }

    // ---------------------------------------------------------------- measuring tools
    fun setTool(t: Tool) {
        if (t == tool) return
        tool = t
        dragHandle = null
        invalidate()
        callbacks?.onToolChanged()
    }

    fun clearTool() {
        when (tool) {
            Tool.DISTANCE -> ruler.clear()
            Tool.TRACK -> { trackA = null; trackB = null; trackEtas = emptyList() }
            Tool.PEN -> if (penStrokes.isNotEmpty()) { penStrokes.clear(); penKm.clear(); onPenChanged?.invoke() }
            Tool.NONE -> {}
        }
        invalidate()
        callbacks?.onToolChanged()
    }

    fun undoTool() {
        when (tool) {
            Tool.DISTANCE -> if (ruler.isNotEmpty()) ruler.removeAt(ruler.size - 1)
            Tool.TRACK -> { trackA = null; trackB = null; trackEtas = emptyList() }
            Tool.PEN -> if (penStrokes.isNotEmpty()) { penKm.remove(penStrokes.removeAt(penStrokes.size - 1)); onPenChanged?.invoke() }
            Tool.NONE -> {}
        }
        invalidate()
        callbacks?.onToolChanged()
    }

    /** Changes how long the track covers, keeping the storm's speed. */
    fun setTrackMinutes(m: Int) {
        val a = trackA; val b = trackB
        if (a != null && b != null && trackMinutes > 0) {
            val f = m.toFloat() / trackMinutes
            trackB = floatArrayOf(a[0] + (b[0] - a[0]) * f, a[1] + (b[1] - a[1]) * f)
        }
        trackMinutes = m
        updateTrack()
    }

    /** Sets the track's motion (e.g. from the storm motion setting) keeping the storm where it is. */
    fun setTrackEnd(b: FloatArray) {
        if (trackA == null) return
        trackB = b
        updateTrack()
    }

    /** Recomputes the towns on the track (also after the map data changes). */
    fun updateTrack() {
        val a = trackA; val b = trackB
        trackEtas = trackCone()?.towns(cities, minPop = 2000)?.map { Measure.Eta(it.name, it.minutes.toDouble(), 0.0, it.x, it.y) } ?: emptyList()
        invalidate()
        callbacks?.onToolChanged()
    }

    /** The radar changed: km positions mean something else now. */
    fun resetTools() {
        ruler.clear(); trackA = null; trackB = null; trackEtas = emptyList()
        dragHandle = null
        invalidate()
        callbacks?.onToolChanged()
    }

    private fun toolTap(panel: Int, x: Float, y: Float) {
        val km = state.toKm(panel, x, y)
        when (tool) {
            Tool.DISTANCE -> {
                if (ruler.size >= 25) return
                ruler.add(floatArrayOf(km[0], km[1]))
                invalidate()
                callbacks?.onToolChanged()
            }
            Tool.TRACK -> {
                val a = trackA; val b = trackB
                if (a != null && b != null) {
                    // tap somewhere else: move the storm, keep its motion
                    trackB = floatArrayOf(b[0] + km[0] - a[0], b[1] + km[1] - a[1])
                    trackA = floatArrayOf(km[0], km[1])
                } else {
                    trackA = floatArrayOf(km[0], km[1])
                    trackB = callbacks?.trackEndFor(trackA!!, trackMinutes) ?: floatArrayOf(km[0] + 40f, km[1] + 20f)
                }
                trackStartMs = if (dataTimeMs > 0) dataTimeMs else System.currentTimeMillis()
                updateTrack()
            }
            Tool.PEN, Tool.NONE -> {}
        }
    }

    private val HANDLE_A = -1
    private val HANDLE_B = -2

    /** The handle (ruler point index, HANDLE_A, HANDLE_B) under the finger in panel [panel], or null. */
    private fun handleAt(panel: Int, x: Float, y: Float): Int? {
        val r = state.panelRects().getOrNull(panel) ?: return null
        var best: Int? = null
        var bestD = 26f * density
        fun test(h: Int, km: FloatArray?) {
            km ?: return
            val d = hypot(state.toScreenX(r, km[0]) - x, state.toScreenY(r, km[1]) - y)
            if (d < bestD) { bestD = d; best = h }
        }
        when (tool) {
            Tool.DISTANCE -> for (k in ruler.indices.reversed()) test(k, ruler[k])
            Tool.TRACK -> { test(HANDLE_B, trackB); test(HANDLE_A, trackA) }
            Tool.PEN, Tool.NONE -> {}
        }
        return best
    }

    /** Dragging a ruler point or the storm track's ends. True when the event was used. */
    private fun handleDrag(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val panel = state.panelAt(e.x, e.y)
                if (panel < 0) return false
                val h = handleAt(panel, e.x, e.y) ?: return false
                dragHandle = h
                dragPanel = panel
                dragDownX = e.x; dragDownY = e.y
                dragMoved = false
                scroller.forceFinished(true)
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val h = dragHandle ?: return false
                if (!dragMoved) {
                    if (hypot(e.x - dragDownX, e.y - dragDownY) < touchSlop) return true
                    dragMoved = true
                    performHapticFeedback(android.view.HapticFeedbackConstants.VIRTUAL_KEY)
                }
                val km = state.toKm(dragPanel, e.x, e.y)
                when (h) {
                    HANDLE_A -> {
                        val a = trackA; val b = trackB
                        if (a != null && b != null) {
                            trackB = floatArrayOf(b[0] + km[0] - a[0], b[1] + km[1] - a[1])
                            trackA = floatArrayOf(km[0], km[1])
                        }
                        updateTrack()
                    }
                    HANDLE_B -> { trackB = floatArrayOf(km[0], km[1]); updateTrack() }
                    else -> if (h in ruler.indices) {
                        ruler[h] = floatArrayOf(km[0], km[1])
                        invalidate()
                        callbacks?.onToolChanged()
                    }
                }
                return true
            }
            MotionEvent.ACTION_POINTER_DOWN -> return dragHandle != null
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                val h = dragHandle ?: return false
                dragHandle = null
                // a tap (no drag) near, but not on, a ruler point still adds a point;
                // a tap on a point or on the track's ends does nothing
                if (!dragMoved && e.actionMasked == MotionEvent.ACTION_UP && h in ruler.indices) {
                    val r = state.panelRects().getOrNull(dragPanel)
                    val p = ruler[h]
                    if (r != null && hypot(state.toScreenX(r, p[0]) - e.x, state.toScreenY(r, p[1]) - e.y) > 8f * density) toolTap(dragPanel, e.x, e.y)
                }
                return true
            }
        }
        return dragHandle != null
    }

    /** Great-circle (km, bearing) of each ruler leg. */
    fun rulerLegs(): List<Pair<Double, Double>> {
        val p = proj ?: return emptyList()
        val ll = ruler.map { p.inverse(it[0].toDouble(), it[1].toDouble()) }
        return (1 until ll.size).map { k ->
            Geo.distanceKm(ll[k - 1][0], ll[k - 1][1], ll[k][0], ll[k][1]) to Geo.bearingDeg(ll[k - 1][0], ll[k - 1][1], ll[k][0], ll[k][1])
        }
    }

    /** Storm track: (km per hour, heading in degrees) or null. */
    fun trackMotion(): Pair<Double, Double>? {
        val p = proj ?: return null
        val a = trackA ?: return null
        val b = trackB ?: return null
        val la = p.inverse(a[0].toDouble(), a[1].toDouble())
        val lb = p.inverse(b[0].toDouble(), b[1].toDouble())
        val km = Geo.distanceKm(la[0], la[1], lb[0], lb[1])
        if (km < 0.05) return null
        return km / (trackMinutes / 60.0) to Geo.bearingDeg(la[0], la[1], lb[0], lb[1])
    }

    // ---------------------------------------------------------------- drawing
    override fun onDraw(c: Canvas) {
        val rects = state.panelRects()
        for ((i, r) in rects.withIndex()) {
            c.save()
            c.clipRect(r)
            occupied.clear()
            for (d in decor) if (d.below) d.draw(c, r, state, density)
            val info0 = panels.getOrNull(i)
            if (info0 != null) {
                info0.barbs?.let { drawBarbs(c, r, it, info0.barbProj) }
                if (info0.labels.isNotEmpty()) drawContourLabels(c, r, info0.labels)
            }
            if (showSites) drawSites(c, r)
            if (showCities) drawCities(c, r)
            drawOutlookLabels(c, r)
            drawMcdLabels(c, r)
            drawReports(c, r)
            drawChasers(c, r)
            for (d in decor) if (!d.below) d.draw(c, r, state, density)
            drawLocation(c, r)
            drawPen(c, r)
            when (tool) {
                Tool.DISTANCE -> drawRuler(c, r)
                Tool.TRACK -> drawTrack(c, r)
                Tool.PEN, Tool.NONE -> {}
            }
            val info = panels.getOrNull(i)
            if (info != null) {
                safe.set(maxOf(r.left, insetLeft), maxOf(r.top, insetTop), minOf(r.right, width - insetRight), minOf(r.bottom, insetBottom))
                if (safe.height() < 80 * density) safe.set(r)
                drawHeader(c, safe, info)
                if (showLegend) { if (info.legend != null) drawStepLegend(c, safe, info.legend) else drawLegend(c, safe, info) }
                inspectKm?.let { drawInspector(c, r, info, it) }
            }
            c.restore()
            if (rects.size > 1) {
                stroke.color = if (i == state.activePanel) C.activeBorder else C.panelBorder
                stroke.strokeWidth = if (i == state.activePanel) 2.2f * density else 1f * density
                val h = stroke.strokeWidth / 2
                c.drawRect(r.left + h, r.top + h, r.right - h, r.bottom - h, stroke)
            }
        }
    }

    private fun drawLocation(c: Canvas, r: RectF) {
        val l = locationKm ?: return
        val x = state.toScreenX(r, l[0]); val y = state.toScreenY(r, l[1])
        fill.color = 0x553a8dff
        c.drawCircle(x, y, 13f * density, fill)
        fill.color = 0xffffffff.toInt()
        c.drawCircle(x, y, 7f * density, fill)
        fill.color = C.location
        c.drawCircle(x, y, 5f * density, fill)
    }

    private fun drawSites(c: Canvas, r: RectF) {
        if (state.viewWidthKm() > 3000) return
        val s = 4.2f * density
        for (k in sites.indices) {
            val x = state.toScreenX(r, siteXY[2 * k])
            val y = state.toScreenY(r, siteXY[2 * k + 1])
            if (x < r.left - 40 || x > r.right + 40 || y < r.top - 20 || y > r.bottom + 20) continue
            val cur = sites[k].id == currentSite
            fill.color = 0xff000000.toInt()
            c.drawRect(x - s - 1.5f * density, y - s - 1.5f * density, x + s + 1.5f * density, y + s + 1.5f * density, fill)
            fill.color = if (cur) C.siteCurrent else C.site88d
            c.drawRect(x - s, y - s, x + s, y + s, fill)
            val label = sites[k].id
            val tx = x + s + 4f * density
            val ty = y + siteText.textSize * 0.36f
            c.drawText(label, tx, ty, siteHalo)
            siteText.color = if (cur) C.siteCurrent else C.siteText
            c.drawText(label, tx, ty, siteText)
            occupied.add(RectF(x - s, y - s, tx + siteText.measureText(label), y + s))
        }
    }

    private fun drawCities(c: Canvas, r: RectF) {
        val cs = cities ?: return
        val w = state.viewWidthKm()
        val minPop = when {
            w > 1500 -> 400_000
            w > 800 -> 150_000
            w > 400 -> 40_000
            w > 200 -> 12_000
            w > 100 -> 5_000
            else -> 2_000
        }
        val maxLabels = ((r.width() * r.height()) / (density * density * 9000f)).toInt().coerceIn(6, 60)
        var n = 0
        val dot = 2.6f * density
        val fm = cityPaint.fontMetrics
        for (k in cs.x.indices) {
            if (cs.pop[k] < minPop) break                       // sorted biggest first
            val x = state.toScreenX(r, cs.x[k])
            val y = state.toScreenY(r, cs.y[k])
            if (x < r.left || x > r.right || y < r.top + 40 * density || y > r.bottom - 10 * density) continue
            val name = cs.names[k]
            val tw = cityPaint.measureText(name)
            tmpRect.set(x - dot, y + fm.ascent * 0.6f, x + dot + 4 * density + tw, y - fm.ascent * 0.6f)
            if (occupied.any { RectF.intersects(it, tmpRect) }) continue
            occupied.add(RectF(tmpRect).apply { inset(-3 * density, -2 * density) })
            fill.color = C.halo
            c.drawCircle(x, y, dot + 1.2f * density, fill)
            fill.color = C.cityDot
            c.drawCircle(x, y, dot, fill)
            val ty = y - (fm.ascent + fm.descent) / 2
            c.drawText(name, x + dot + 4 * density, ty, cityHalo)
            c.drawText(name, x + dot + 4 * density, ty, cityPaint)
            if (++n >= maxLabels) break
        }
    }

    // ---------------------------------------------------------------- reports, chasers, SPC labels
    private val markerText = Paint(Paint.ANTI_ALIAS_FLAG).apply { typeface = Typeface.DEFAULT_BOLD; textAlign = Paint.Align.CENTER; color = 0xff000000.toInt() }
    private val smallLabel = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 11f * sp; typeface = Typeface.DEFAULT_BOLD }
    private val smallHalo = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 11f * sp; typeface = Typeface.DEFAULT_BOLD; color = C.halo; style = Paint.Style.STROKE; strokeWidth = 3f * density
        strokeJoin = Paint.Join.ROUND
    }

    /** Scales every map label (Settings → Theme → Map text size). */
    var textScale = 1f
        set(f) {
            field = f
            cityPaint.textSize = 12.5f * sp * f; cityHalo.textSize = 12.5f * sp * f
            headBold.textSize = 14f * sp * f; headSmall.textSize = 12f * sp * f
            legendText.textSize = 10.5f * sp * f
            siteText.textSize = 11f * sp * f; siteHalo.textSize = 11f * sp * f
            readBig.textSize = 17f * sp * f; readSmall.textSize = 12f * sp * f
            smallLabel.textSize = 11f * sp * f; smallHalo.textSize = 11f * sp * f
            invalidate()
        }
    private val path = Path()

    private fun inView(r: RectF, x: Float, y: Float, pad: Float) = x >= r.left - pad && x <= r.right + pad && y >= r.top - pad && y <= r.bottom + pad

    private fun haloText(c: Canvas, s: String, x: Float, y: Float, color: Int, align: Paint.Align = Paint.Align.LEFT) {
        smallLabel.textAlign = align; smallHalo.textAlign = align
        c.drawText(s, x, y, smallHalo)
        smallLabel.color = color
        c.drawText(s, x, y, smallLabel)
    }

    private fun drawOutlookLabels(c: Canvas, r: RectF) {
        if (outlookLabels.isEmpty() || state.viewWidthKm() > 4000) return
        for (l in outlookLabels) {
            val x = state.toScreenX(r, l.x); val y = state.toScreenY(r, l.y)
            if (!inView(r, x, y, 0f)) continue
            haloText(c, l.text, x, y, l.color, Paint.Align.CENTER)
        }
    }

    private fun drawMcdLabels(c: Canvas, r: RectF) {
        if (mcds.isEmpty() || state.viewWidthKm() > 4000) return
        for (k in mcds.indices) {
            if (2 * k + 1 >= mcdXY.size) break
            val x = state.toScreenX(r, mcdXY[2 * k]); val y = state.toScreenY(r, mcdXY[2 * k + 1])
            if (!inView(r, x, y, 0f)) continue
            haloText(c, "MD ${mcds[k].number}", x, y - 4f * density, com.libexil.radarforge.core.Spc.MCD_COLOR, Paint.Align.CENTER)
        }
    }

    private fun drawReports(c: Canvas, r: RectF) {
        if (reports.isEmpty()) return
        val far = state.viewWidthKm() > 1600
        val now = System.currentTimeMillis()
        val window = maxOf(2L, reportHours.toLong()) * 3_600_000L
        // the list is newest first: draw backwards so the newest end up on top
        for (k in reports.indices.reversed()) {
            if (2 * k + 1 >= reportXY.size) continue
            val x = state.toScreenX(r, reportXY[2 * k]); val y = state.toScreenY(r, reportXY[2 * k + 1])
            if (!inView(r, x, y, 12f * density)) continue
            val rep = reports[k]
            val age = if (rep.timeMs > 0) now - rep.timeMs else 0L
            // reports fade with age, from full colour in the first hour to about half at the end of the window
            val a = if (age <= 3_600_000L) 1f else (1f - 0.55f * (age - 3_600_000L).toFloat() / (window - 3_600_000L)).coerceIn(0.45f, 1f)
            val two = rep.kind.letter.length > 1
            val rad = (if (far) 4f else if (two) 10f else 9f) * density
            fill.color = 0xff000000.toInt()
            fill.alpha = (a * 230).toInt()
            c.drawCircle(x, y, rad + 1.4f * density, fill)
            fill.color = rep.kind.color
            fill.alpha = (a * 255).toInt()
            c.drawCircle(x, y, rad, fill)
            fill.alpha = 255
            if (!far) {
                markerText.textSize = (if (two) 8.5f else 11f) * sp
                markerText.alpha = (a * 255).toInt()
                c.drawText(rep.kind.letter, x, y - (markerText.descent() + markerText.ascent()) / 2, markerText)
            }
            // snow totals next to snow reports
            rep.snowInches?.let { inch ->
                if (state.viewWidthKm() < 2500) {
                    val t = (if (inch >= 10 || inch == Math.floor(inch)) String.format(Locale.US, "%.0f", inch) else String.format(Locale.US, "%.1f", inch)) + "\""
                    haloText(c, t, x + rad + 3f * density, y + smallLabel.textSize * 0.36f, rep.kind.color)
                }
            }
        }
    }

    /** Chaser colour by how fresh the position is. */
    private fun chaserColor(timeMs: Long, now: Long): Int {
        val age = if (timeMs > 0) now - timeMs else Long.MAX_VALUE
        return when {
            age < 15 * 60_000L -> 0xff4fe3ff.toInt()
            age < 60 * 60_000L -> 0xffffc35a.toInt()
            else -> 0xff9aa0ab.toInt()
        }
    }

    private fun drawChasers(c: Canvas, r: RectF) {
        if (chasers.isEmpty()) return
        val now = System.currentTimeMillis()
        val w = state.viewWidthKm()
        val small = w > 1600
        val names = chaserNames && w < 600
        for (k in chasers.indices) {
            if (2 * k + 1 >= chaserXY.size) continue
            val x = state.toScreenX(r, chaserXY[2 * k]); val y = state.toScreenY(r, chaserXY[2 * k + 1])
            if (!inView(r, x, y, 12f * density)) continue
            val ch = chasers[k]
            val col = chaserColor(ch.timeMs, now)
            val h = ch.heading
            if (h != null && !small) {
                // an arrowhead pointing the way they're driving
                val rad = Math.toRadians(h.toDouble())
                fun pt(ang: Double, len: Float) = floatArrayOf(x + (sin(ang) * len).toFloat(), y - (cos(ang) * len).toFloat())
                val tip = pt(rad, 10f * density)
                val l = pt(rad + Math.toRadians(140.0), 8f * density)
                val m = pt(rad + Math.PI, 3.5f * density)
                val rr = pt(rad - Math.toRadians(140.0), 8f * density)
                path.reset()
                path.moveTo(tip[0], tip[1]); path.lineTo(l[0], l[1]); path.lineTo(m[0], m[1]); path.lineTo(rr[0], rr[1]); path.close()
                fill.color = col
                c.drawPath(path, fill)
                stroke.color = 0xff000000.toInt()
                stroke.strokeWidth = 1.5f * density
                stroke.strokeJoin = Paint.Join.ROUND
                c.drawPath(path, stroke)
            } else {
                val rad = (if (small) 3f else 5.5f) * density
                fill.color = 0xff000000.toInt()
                c.drawCircle(x, y, rad + 1.5f * density, fill)
                fill.color = col
                c.drawCircle(x, y, rad, fill)
            }
            if (names) haloText(c, ch.label, x + 11f * density, y + smallLabel.textSize * 0.36f, C.cityText)
        }
    }

    // ---------------------------------------------------------------- measuring tools: drawing
    private val toolYellow = 0xffffd23c.toInt()

    private fun line2(c: Canvas, x0: Float, y0: Float, x1: Float, y1: Float, color: Int, w: Float) {
        stroke.strokeCap = Paint.Cap.ROUND
        stroke.color = 0xe6000000.toInt(); stroke.strokeWidth = w + 2.6f * density
        c.drawLine(x0, y0, x1, y1, stroke)
        stroke.color = color; stroke.strokeWidth = w
        c.drawLine(x0, y0, x1, y1, stroke)
        stroke.strokeCap = Paint.Cap.BUTT
    }

    private fun handle(c: Canvas, x: Float, y: Float, color: Int, rad: Float = 6.5f * density) {
        fill.color = 0xff000000.toInt()
        c.drawCircle(x, y, rad + 1.6f * density, fill)
        fill.color = color
        c.drawCircle(x, y, rad, fill)
    }

    /** A small dark label box centred at (x, y). */
    private fun tag(c: Canvas, s: String, x: Float, y: Float, color: Int = C.text) {
        smallLabel.textAlign = Paint.Align.CENTER
        val w = smallLabel.measureText(s) + 10f * density
        val h = smallLabel.textSize + 7f * density
        tmpRect.set(x - w / 2, y - h / 2, x + w / 2, y + h / 2)
        fill.color = 0xd9000000.toInt()
        c.drawRoundRect(tmpRect, 6f * density, 6f * density, fill)
        smallLabel.color = color
        c.drawText(s, x, y - (smallLabel.descent() + smallLabel.ascent()) / 2, smallLabel)
    }

    private fun drawRuler(c: Canvas, r: RectF) {
        if (ruler.isEmpty()) return
        val xs = FloatArray(ruler.size) { state.toScreenX(r, ruler[it][0]) }
        val ys = FloatArray(ruler.size) { state.toScreenY(r, ruler[it][1]) }
        for (k in 1 until ruler.size) line2(c, xs[k - 1], ys[k - 1], xs[k], ys[k], 0xffffffff.toInt(), 2.4f * density)
        val legs = rulerLegs()
        for ((k, leg) in legs.withIndex()) {
            val mx = (xs[k] + xs[k + 1]) / 2; val my = (ys[k] + ys[k + 1]) / 2
            // beside the line, not on it
            val dx = xs[k + 1] - xs[k]; val dy = ys[k + 1] - ys[k]
            val len = maxOf(1f, hypot(dx, dy))
            val off = 14f * density
            tag(c, Geo.distText(leg.first, distUnits), mx - dy / len * off, my + dx / len * off)
        }
        for (k in ruler.indices) handle(c, xs[k], ys[k], if (k == 0) C.location else 0xffffffff.toInt())
    }

    /** The hand-placed track as a cone: the storm at A, moving to B in [trackMinutes]. */
    private fun trackCone(): StormCone? {
        val a = trackA ?: return null
        val b = trackB ?: return null
        if (trackMinutes <= 0) return null
        val u = (b[0] - a[0]) / trackMinutes; val v = (b[1] - a[1]) / trackMinutes
        if (hypot(u, v) < 1e-4f) return null
        val step = Measure.tickMinutes(trackMinutes)
        val marks = (step until trackMinutes step step).map { it.toFloat() } + trackMinutes.toFloat()
        return StormCone(a[0], a[1], u, v, trackMinutes.toFloat(), marks)
    }

    private fun drawTrack(c: Canvas, r: RectF) {
        val a = trackA ?: return
        val b = trackB ?: return
        val ax = state.toScreenX(r, a[0]); val ay = state.toScreenY(r, a[1])
        val bx = state.toScreenX(r, b[0]); val by = state.toScreenY(r, b[1])
        trackCone()?.let { cone ->
            val textPx = 11f * resources.displayMetrics.scaledDensity
            ConeDraw.draw(c, cone, trackStartMs, { state.toScreenX(r, it) }, { state.toScreenY(r, it) }, density, textPx,
                edge = toolYellow, fill = (toolYellow and 0x00ffffff) or 0x2a000000)
        }
        // towns the storm passes: ring them and show the arrival time
        for (e in trackEtas) {
            val x = state.toScreenX(r, e.x); val y = state.toScreenY(r, e.y)
            if (!inView(r, x, y, 20f * density)) continue
            stroke.color = toolYellow; stroke.strokeWidth = 2f * density
            c.drawCircle(x, y, 6f * density, stroke)
            haloText(c, Time.local(trackStartMs + (e.minutes * 60_000).toLong(), "h:mm"), x, y + 17f * density, toolYellow, Paint.Align.CENTER)
        }
        handle(c, ax, ay, 0xffffffff.toInt(), 7f * density)
        handle(c, bx, by, toolYellow, 5f * density)
    }

    /**
     * The panel's own label is gone (the top bar already says the radar, product, tilt and time); only a passing note
     * ("scanning…", "loading…", "not in this frame") still shows, small, in the corner.
     */
    private fun drawHeader(c: Canvas, r: RectF, p: PanelInfo) {
        if (p.labelled) return drawFullHeader(c, r, p)
        val note = p.note ?: return
        val padX = 8f * density
        val padY = 4f * density
        val w = headSmall.measureText(note) + padX * 2
        val h = padY * 2 + headSmall.textSize
        tmpRect.set(r.left + 8 * density, r.top + 6 * density, r.left + 8 * density + w, r.top + 6 * density + h)
        fill.color = C.labelBg
        c.drawRoundRect(tmpRect, 9 * density, 9 * density, fill)
        val old = headSmall.color
        headSmall.color = C.noteText
        c.drawText(note, tmpRect.left + padX, tmpRect.top + padY + headSmall.textSize * 0.85f, headSmall)
        headSmall.color = old
        occupied.add(RectF(tmpRect))
    }

    private fun drawFullHeader(c: Canvas, r: RectF, p: PanelInfo) {
        // one line: "HRRR  Temperature  Sat 3 PM · F06 · 12Z run", and a second for a note ("loading…")
        val padX = 8f * density
        val padY = 5f * density
        val gap = 7f * density
        val w1 = headBold.measureText(p.title)
        val w2 = headSmall.measureText(p.subtitle)
        val oneLine = w1 + gap + w2 + padX * 2 <= r.width() - 12 * density
        val w3 = if (p.note != null) headSmall.measureText(p.note) else 0f
        val w = (if (oneLine) w1 + gap + w2 else maxOf(w1, w2)).coerceAtLeast(w3) + padX * 2
        val lineH = headSmall.textSize + 4 * density
        val lines = (if (oneLine) 0 else 1) + (if (p.note != null) 1 else 0)
        val h = padY * 2 + headBold.textSize + lines * lineH
        tmpRect.set(r.left + 8 * density, r.top + 6 * density, r.left + 8 * density + w, r.top + 6 * density + h)
        fill.color = C.labelBg
        c.drawRoundRect(tmpRect, 9 * density, 9 * density, fill)
        var y = tmpRect.top + padY + headBold.textSize * 0.85f
        c.drawText(p.title, tmpRect.left + padX, y, headBold)
        if (oneLine) c.drawText(p.subtitle, tmpRect.left + padX + w1 + gap, y, headSmall)
        else { y += lineH; c.drawText(p.subtitle, tmpRect.left + padX, y, headSmall) }
        if (p.note != null) {
            y += lineH
            val old = headSmall.color
            headSmall.color = C.noteText
            c.drawText(p.note, tmpRect.left + padX, y, headSmall)
            headSmall.color = old
        }
        occupied.add(RectF(tmpRect))
    }

    private fun legendBitmap(ct: ColorTable): Bitmap = legendBitmaps.getOrPut(ct) {
        val lut = ct.lut(256)
        val bg = C.mapBg
        val px = IntArray(256) { i ->
            val a = lut[i * 4 + 3].toInt() and 0xff
            // show the table over the map background so transparent ends read correctly
            fun ch(k: Int, b: Int) = ((lut[i * 4 + k].toInt() and 0xff) * a + b * (255 - a)) / 255
            (0xff shl 24) or (ch(0, (bg shr 16) and 0xff) shl 16) or (ch(1, (bg shr 8) and 0xff) shl 8) or ch(2, bg and 0xff)
        }
        Bitmap.createBitmap(px, 256, 1, Bitmap.Config.ARGB_8888)
    }

    private fun drawLegend(c: Canvas, r: RectF, p: PanelInfo) {
        val ct = p.table
        if (ct.entries.isEmpty()) return
        val margin = 8f * density
        val barH = 6f * density
        val labelH = legendText.textSize + 3 * density
        val box = RectF(r.left + margin, r.bottom - margin - barH - labelH - 6 * density, r.right - margin, r.bottom - margin)
        if (box.width() < 120 * density) return
        fill.color = C.labelBg
        c.drawRoundRect(box, 9 * density, 9 * density, fill)
        val unit = legendUnits(p)
        val unitW = if (unit.isNotEmpty()) legendText.measureText(unit) + 10 * density else 0f
        val bar = RectF(box.left + 9 * density, box.bottom - 5 * density - barH, box.right - 9 * density - unitW, box.bottom - 5 * density)
        val bmp = legendBitmap(ct)
        fill.isFilterBitmap = true
        c.save()
        legendClip.rewind(); legendClip.addRoundRect(bar, barH / 2, barH / 2, Path.Direction.CW)
        c.clipPath(legendClip)
        c.drawBitmap(bmp, null, bar, fill)
        c.restore()
        val lo = ct.vmin; val hi = ct.vmax
        val ty = bar.top - 4 * density
        if (ct.labels.isNotEmpty()) {
            // a categorical table (precipitation type): name each section
            for ((v, name) in ct.labels) c.drawText(name, bar.left + (v - lo) / (hi - lo) * bar.width(), ty, legendText)
            occupied.add(RectF(box))
            return
        }
        val stops = ct.legendStops(((bar.width() / (34 * density)).toInt()).coerceIn(3, 14))
        var lastX = -1e9f
        for (v in stops) {
            val x = bar.left + (v - lo) / (hi - lo) * bar.width()
            val label = fmtLegend(v, ct)
            val lw = legendText.measureText(label)
            if (x - lw / 2 < lastX + 3 * density || x + lw / 2 > bar.right + 8 * density) continue
            c.drawText(label, x, ty, legendText)
            lastX = x + lw / 2
        }
        if (unit.isNotEmpty()) {
            legendText.textAlign = Paint.Align.LEFT
            c.drawText(unit, bar.right + 6 * density, bar.bottom, legendText)
            legendText.textAlign = Paint.Align.CENTER
        }
        occupied.add(RectF(box))
    }

    private fun legendUnits(p: PanelInfo): String {
        val u = p.table.units.trim()
        if (u.isNotEmpty()) return u.uppercase(Locale.US).let { if (it == "DBZ") "dBZ" else if (it == "DB") "dB" else it }
        return when (p.product) { Product.REF, Product.PTYPE -> "dBZ"; Product.ZDR -> "dB"; Product.PHI -> "°"; else -> "" }
    }

    private fun fmtLegend(v: Float, ct: ColorTable): String {
        val span = ct.vmax - ct.vmin
        return when {
            span <= 2f -> String.format(Locale.US, "%.2f", v).trimEnd('0').trimEnd('.')
            span <= 20f && v != v.toInt().toFloat() -> String.format(Locale.US, "%.1f", v)
            else -> v.toInt().toString()
        }
    }

    /** Model legend: equal-width steps, one per colour stop, labelled at the stops. */
    private fun drawStepLegend(c: Canvas, r: RectF, lg: Legend) {
        val margin = 8f * density
        val barH = 9f * density
        val labelH = legendText.textSize + 4 * density
        val box = RectF(r.left + margin, r.bottom - margin - barH - labelH - 6 * density, r.right - margin, r.bottom - margin)
        if (box.width() < 120 * density || lg.stops.size < 2) return
        fill.color = C.labelBg
        c.drawRoundRect(box, 7 * density, 7 * density, fill)
        val unit = lg.units
        val unitW = if (unit.isNotEmpty() && lg.names == null) legendText.measureText(unit) + 10 * density else 0f
        val bar = RectF(box.left + 8 * density, box.bottom - 5 * density - barH, box.right - 8 * density - unitW, box.bottom - 5 * density)
        val n = lg.stops.size
        val ty = bar.top - 4 * density
        if (lg.names != null) {
            // whole sections (rain / snow / sleet / freezing rain), each a gradient of its own stops
            val sections = lg.names.size
            val sw = bar.width() / sections
            for ((k, nm) in lg.names.withIndex()) {
                val lo = nm.first.toFloat(); val hi = lo + 99f
                val inSec = lg.stops.filter { it.first >= lo && it.first < hi }
                for ((j, st) in inSec.withIndex()) {
                    fill.color = st.second or 0xff000000.toInt()
                    c.drawRect(bar.left + k * sw + j * sw / inSec.size, bar.top, bar.left + k * sw + (j + 1) * sw / inSec.size + 0.5f, bar.bottom, fill)
                }
                c.drawText(nm.second, bar.left + (k + 0.5f) * sw, ty, legendText)
            }
            occupied.add(RectF(box))
            return
        }
        val sw = bar.width() / (n - 1)
        for (k in 0 until n - 1) {
            val col = lg.stops[k].second
            fill.color = blendOverMap(col)
            c.drawRect(bar.left + k * sw, bar.top, bar.left + (k + 1) * sw + 0.5f, bar.bottom, fill)
        }
        var lastX = -1e9f
        for (k in 0 until n) {
            val x = bar.left + k * sw
            val v = lg.stops[k].first
            val label = if (lg.decimals > 0 && v != v.toInt().toFloat()) String.format(Locale.US, "%.${lg.decimals}f", v).trimEnd('0').trimEnd('.')
                else v.toInt().toString()
            val lw = legendText.measureText(label)
            if (x - lw / 2 < lastX + 3 * density || x + lw / 2 > bar.right + 10 * density) continue
            c.drawText(label, x, ty, legendText)
            lastX = x + lw / 2
        }
        if (unit.isNotEmpty()) {
            legendText.textAlign = Paint.Align.LEFT
            c.drawText(unit, bar.right + 6 * density, bar.bottom, legendText)
            legendText.textAlign = Paint.Align.CENTER
        }
        occupied.add(RectF(box))
    }

    private fun blendOverMap(col: Int): Int {
        val a = (col ushr 24) and 0xff
        val bg = C.mapBg
        fun ch(s: Int) = (((col shr s) and 0xff) * a + ((bg shr s) and 0xff) * (255 - a)) / 255
        return (0xff shl 24) or (ch(16) shl 16) or (ch(8) shl 8) or ch(0)
    }

    private fun drawContourLabels(c: Canvas, r: RectF, labels: List<MapLabel>) {
        if (state.viewWidthKm() > 6000) return
        val minGap = 70f * density
        val placed = ArrayList<FloatArray>()
        for (l in labels) {
            val x = state.toScreenX(r, l.x); val y = state.toScreenY(r, l.y)
            if (!inView(r, x, y, -10f * density)) continue
            if (placed.any { abs(it[0] - x) < minGap && abs(it[1] - y) < minGap * 0.5f }) continue
            placed.add(floatArrayOf(x, y))
            haloText(c, l.text, x, y + smallLabel.textSize * 0.36f, l.color, Paint.Align.CENTER)
        }
    }

    /** Wind barbs (kts), thinned so they're at least ~38 dp apart; north corrected for the projection. */
    private fun drawBarbs(c: Canvas, r: RectF, b: FloatArray, proj: Geo.Aeqd?) {
        val n = b.size / 4
        if (n == 0) return
        // the lattice spacing in km, from the first two barbs in a row
        var stepKm = 0f
        for (k in 1 until n) { val d = abs(b[4 * k] - b[0]); if (d > 1e-3f && abs(b[4 * k + 1] - b[1]) < 1e-3f) { stepKm = d; break } }
        if (stepKm <= 0f) stepKm = 50f
        val stepPx = stepKm * state.scale
        val skip = maxOf(1, Math.ceil((38f * density / stepPx).toDouble()).toInt())
        val len = 22f * density
        stroke.strokeCap = Paint.Cap.ROUND
        for (k in 0 until n) {
            val x = state.toScreenX(r, b[4 * k]); val y = state.toScreenY(r, b[4 * k + 1])
            if (!inView(r, x, y, len)) continue
            if (skip > 1) {
                val gi = Math.round(b[4 * k] / stepKm).toInt(); val gj = Math.round(b[4 * k + 1] / stepKm).toInt()
                if (Math.floorMod(gi, skip) != 0 || Math.floorMod(gj, skip) != 0) continue
            }
            val u = b[4 * k + 2]; val v = b[4 * k + 3]
            val spd = hypot(u, v)
            val rot = proj?.let { p -> MapRaster.northAngle(p, b[4 * k], b[4 * k + 1]) } ?: 0.0
            for (pass in 0..1) {
                stroke.color = if (pass == 0) 0xcc000000.toInt() else 0xffffffff.toInt()
                stroke.strokeWidth = (if (pass == 0) 3.2f else 1.4f) * density
                fill.color = stroke.color
                barb(c, x, y, u, v, spd, len, rot, pass == 0)
            }
        }
        stroke.strokeCap = Paint.Cap.BUTT
    }

    private fun barb(c: Canvas, x: Float, y: Float, u: Float, v: Float, spd: Float, len: Float, rot: Double, halo: Boolean) {
        if (spd < 2.5f) { c.drawCircle(x, y, 3f * density, stroke); return }
        // the shaft points to where the wind comes from
        val ang = Math.atan2(-u.toDouble(), -v.toDouble()) + rot
        val dx = sin(ang).toFloat(); val dy = -cos(ang).toFloat()       // screen y is down
        val tx = x + dx * len; val ty = y + dy * len
        c.drawLine(x, y, tx, ty, stroke)
        val parts = MapRaster.barbParts(spd)
        // barbs on the left of the shaft looking from the station (northern hemisphere)
        val px = -dy; val py = dx
        val bl = len * 0.45f
        var pos = 0f
        val gap = len * 0.14f
        repeat(parts[0]) {
            val bx = tx - dx * pos; val by = ty - dy * pos
            path.reset()
            path.moveTo(bx, by)
            path.lineTo(bx - px * bl + dx * gap * 0.3f, by - py * bl + dy * gap * 0.3f)
            path.lineTo(bx - dx * gap, by - dy * gap)
            path.close()
            fill.style = Paint.Style.FILL
            c.drawPath(path, fill)
            if (halo) c.drawPath(path, stroke)
            pos += gap * 1.25f
        }
        repeat(parts[1]) {
            val bx = tx - dx * pos; val by = ty - dy * pos
            c.drawLine(bx, by, bx - px * bl + dx * gap * 0.6f, by - py * bl + dy * gap * 0.6f, stroke)
            pos += gap
        }
        if (parts[2] == 1) {
            if (pos == 0f) pos = gap
            val bx = tx - dx * pos; val by = ty - dy * pos
            c.drawLine(bx, by, bx - px * bl * 0.5f + dx * gap * 0.3f, by - py * bl * 0.5f + dy * gap * 0.3f, stroke)
        }
    }

    // ---------------------------------------------------------------- inspector
    private fun drawInspector(c: Canvas, r: RectF, p: PanelInfo, km: FloatArray) {
        val x = state.toScreenX(r, km[0])
        val y = state.toScreenY(r, km[1])
        stroke.color = 0xff000000.toInt()
        stroke.strokeWidth = 4f * density
        val a = 14f * density
        c.drawLine(x - a, y, x + a, y, stroke); c.drawLine(x, y - a, x, y + a, stroke)
        stroke.color = 0xffffffff.toInt()
        stroke.strokeWidth = 1.8f * density
        c.drawLine(x - a, y, x + a, y, stroke); c.drawLine(x, y - a, x, y + a, stroke)
        c.drawCircle(x, y, 5f * density, stroke)

        val lines = p.readout?.invoke(km) ?: readout(p, km)
        if (lines.isEmpty()) return
        val pad = 9f * density
        val w = maxOf(readBig.measureText(lines[0]), lines.drop(1).maxOfOrNull { readSmall.measureText(it) } ?: 0f) + pad * 2
        val h = pad * 2 + readBig.textSize + (lines.size - 1) * (readSmall.textSize + 5 * density)
        // keep the box away from the finger: above the point, flipped when near the top
        var left = x - w / 2
        var top = y - a - 14 * density - h
        if (top < r.top + 4 * density) top = y + a + 14 * density
        left = left.coerceIn(r.left + 4 * density, maxOf(r.left + 4 * density, r.right - w - 4 * density))
        tmpRect.set(left, top, left + w, top + h)
        fill.color = Themes.withAlpha(C.labelBg, maxOf(0xe6, (C.labelBg ushr 24) and 0xff))
        c.drawRoundRect(tmpRect, 9 * density, 9 * density, fill)
        stroke.color = C.border
        stroke.strokeWidth = 1f * density
        c.drawRoundRect(tmpRect, 9 * density, 9 * density, stroke)
        var ty = top + pad + readBig.textSize * 0.85f
        c.drawText(lines[0], left + pad, ty, readBig)
        for (k in 1 until lines.size) {
            ty += readSmall.textSize + 5 * density
            c.drawText(lines[k], left + pad, ty, readSmall)
        }
    }

    private fun readout(p: PanelInfo, km: FloatArray): List<String> {
        val ground = hypot(km[0].toDouble(), km[1].toDouble())
        val az = Geo.azimuthDeg(km[0].toDouble(), km[1].toDouble())
        val dist = when (distUnits) {
            "km" -> String.format(Locale.US, "%.1f km", ground)
            "nm" -> String.format(Locale.US, "%.1f nm", ground * 0.539957)
            else -> String.format(Locale.US, "%.1f mi", ground * 0.621371)
        }
        val where = "$dist ${Geo.compass(az)} (${az.toInt()}°)"
        val f = p.field
        val s = f?.sample(az, ground)
        val value: String
        var beam: String? = null
        if (f == null) {
            value = "No data"
        } else {
            val h = Geo.beamHeight(Geo.slantRange(ground, f.elevation.toDouble()), f.elevation.toDouble())
            beam = if (distUnits == "km") String.format(Locale.US, "Beam %,d m ARL", (h * 1000).toInt())
            else String.format(Locale.US, "Beam %,d ft ARL", (h * 3280.84).toInt())
            value = when {
                s == null -> "${p.product.short}: no echo"
                s.rangeFolded -> "Range folded"
                else -> formatValue(p.product, s.value)
            }
        }
        val ll = proj?.inverse(km[0].toDouble(), km[1].toDouble())
        val extra = extraReadout?.invoke(km) ?: emptyList()
        return listOfNotNull(value, where, beam) + extra + listOfNotNull(ll?.let { Geo.latLonText(it[0], it[1]) })
    }

    fun formatValue(product: Product, v: Float): String = when {
        product.isVelocity -> {
            val conv = when (velUnits) { "mph" -> 2.236936f; "m/s" -> 1f; else -> 1.943844f }
            val u = when (velUnits) { "mph" -> "mph"; "m/s" -> "m/s"; else -> "kts" }
            val x = v * conv
            if (product == Product.SW) String.format(Locale.US, "%.0f %s", abs(x), u)
            else String.format(Locale.US, "%.0f %s %s", abs(x), u, if (x < 0) "inbound" else "outbound")
        }
        product == Product.REF -> String.format(Locale.US, "%.1f dBZ", v)
        product == Product.PTYPE -> {
            val t = (v / 100f).toInt().coerceIn(0, 3)
            String.format(Locale.US, "%s, %.0f dBZ", com.libexil.radarforge.core.Winter.TYPE_NAMES[t], v - 100f * t)
        }
        product == Product.ZDR -> String.format(Locale.US, "%.2f dB", v)
        product == Product.CC -> String.format(Locale.US, "CC %.3f", v)
        product == Product.PHI -> String.format(Locale.US, "%.1f°", v)
        else -> String.format(Locale.US, "%.1f", v)
    }
}
