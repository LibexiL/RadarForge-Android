package com.libexil.radarforge.tests

import com.libexil.radarforge.core.Nst
import com.libexil.radarforge.core.ProjectedCities
import com.libexil.radarforge.core.StormCone
import java.io.File
import kotlin.math.abs

private val SDATA = File("tests/data")

private fun ok(cond: Boolean, msg: String) {
    if (!cond) throw AssertionError(msg)
}

fun registerStormTests() {
    Extra.all.add("storms: NST decoding (Oklahoma 2013)" to ::nstTlx)
    Extra.all.add("storms: NST decoding (Kansas City 2016)" to ::nstMci)
    Extra.all.add("storms: cone marks, shape, towns" to ::cone)
}

private fun near(a: Float, b: Float, tol: Float = 0.01f) = abs(a - b) <= tol

private fun nstTlx() {
    val p = Nst.parse(File(SDATA, "nst_tlx_2013.nids").readBytes())
    ok(p.cells.size == 22, "22 cells (got ${p.cells.size})")
    ok(abs(p.lat - 35.333) < 1e-3 && abs(p.lon + 97.278) < 1e-3, "radar position")
    ok(p.volumeMs == Nst.keyTime("TLX_NST_2013_05_20_20_16_43"), "volume time 20:16:43Z")
    val y1 = p.cells.first { it.id == "Y1" }
    ok(near(y1.x, -96f) && near(y1.y, -139.5f), "Y1 position")
    ok(y1.past.size == 6 && near(y1.past[4], -101f) && near(y1.past[5], -141.25f), "Y1 past track")
    ok(y1.fcst.size == 8 && near(y1.fcst[6], -69.75f) && near(y1.fcst[7], -129.75f), "Y1 forecast")
    val m = y1.motion!!
    ok(abs(StormCone.speedKmh(m) - 37.3f) < 0.5f && StormCone.compass(StormCone.heading(m)) == "E", "Y1 motion ~20 kt to the E")
    ok(p.cells.none { it.id.isEmpty() }, "every cell has its ID")
}

private fun nstMci() {
    val p = Nst.parse(File(SDATA, "nst_mci_2016.nids").readBytes())
    ok(p.cells.size == 44, "44 cells (got ${p.cells.size})")
    val q1 = p.cells.first { it.id == "Q1" }
    ok(near(q1.x, 27f) && near(q1.y, -27f) && q1.fcst.size == 10 && near(q1.fcst[8], 44.75f) && near(q1.fcst[9], 34.5f), "Q1 forecast to 60 min")
    val r2 = p.cells.first { it.id == "R2" }
    ok(r2.fcst.size == 4 && r2.past.size == 12, "R2 short forecast, long past")
    ok(Nst.l3Id("KSHV") == "SHV" && Nst.l3Id("TJUA") == "TJUA", "Level III site ids")
    val t = Nst.keyTime("SHV_NST_2026_12_05_19_16_43")!!
    ok(t % 86_400_000L == (19 * 3600 + 16 * 60 + 43) * 1000L, "time from an AWS key")
    val keys = listOf("a" to t - 600_000L, "b" to t, "c" to t + 300_000L)
    ok(Nst.pick(keys, t + 60_000L) == "b" && Nst.pick(keys, t + 120_000L + 300_000L) == "c", "the file for a scan")
}

private fun cone() {
    val start = Nst.keyTime("SHV_NST_2026_12_05_19_16_00")!!
    val mk = StormCone.marks(start)
    ok(mk == listOf(14f, 29f, 44f, 59f), "quarter-hour marks (got $mk)")
    val c = StormCone.forStorm(0f, 0f, floatArrayOf(0f, 0.5f), start)!!
    ok(near(c.length, 29.5f), "cone length")
    ok(c.contains(0f, 10f) && c.contains(4f, 20f) && !c.contains(15f, 10f) && !c.contains(0f, -2f) && !c.contains(0f, 40f), "inside / outside")
    ok(c.nearCentre(0.5f, 15f, 1f) && !c.nearCentre(5f, 15f, 1f), "tap near the centre line")
    ok(c.chords().size == 4 && c.chords().last().left == null, "cross lines, the last on the arc")
    val cities = ProjectedCities(floatArrayOf(0f, 8f, 15f, 0f, 0.5f), floatArrayOf(10f, 25f, 10f, -5f, 12f),
        intArrayOf(5000, 5000, 5000, 5000, 500), arrayOf("A", "B", "C", "D", "tiny"))
    val towns = c.towns(cities)
    ok(towns.map { it.name } == listOf("A", "B") && near(towns[0].minutes, 20f), "towns in the cone")
    ok(StormCone.forStorm(0f, 0f, floatArrayOf(0f, 0.05f), start) == null, "too slow: no cone")
    ok(StormCone.speedText(40.2336f, "mi") == "25 mph" && StormCone.speedText(37.04f, "nm") == "20 kt", "speed text")
}
