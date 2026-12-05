package com.libexil.radarforge.core

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * The NWS storm-cell tracking product (Level III NST, code 58): every storm cell the radar is tracking, where it
 * has been and where it is forecast to be every 15 minutes. Positions are km east / north of the radar.
 */
object Nst {
    class Cell(val id: String, val x: Float, val y: Float, val past: FloatArray, val fcst: FloatArray) {
        /** Motion in km per minute (u east, v north), from the forecast positions; null when there are none. */
        val motion: FloatArray? get() {
            val n = fcst.size / 2
            if (n < 2) return null
            val mins = 15f * (n - 1)
            return floatArrayOf((fcst[2 * n - 2] - fcst[0]) / mins, (fcst[2 * n - 1] - fcst[1]) / mins)
        }
    }

    class Product(val lat: Double, val lon: Double, val volumeMs: Long, val cells: List<Cell>)

    private const val SCALE = 0.25f        // symbology positions are in 1/4 km

    /** Decodes an NST file (with or without its WMO header); throws on anything else. */
    fun parse(input: ByteArray): Product {
        val raw = if (findStart(input) == null) inflateBlocks(input) ?: input else input
        val start = findStart(raw) ?: throw IllegalArgumentException("not an NST product")
        var data = raw
        var base = start
        val b = ByteBuffer.wrap(data).order(ByteOrder.BIG_ENDIAN)
        val lat = b.getInt(base + 20) / 1000.0
        val lon = b.getInt(base + 24) / 1000.0
        val volDate = b.getShort(base + 40).toInt() and 0xffff
        val volTime = b.getInt(base + 42).toLong() and 0xffffffffL
        val volumeMs = ((volDate - 1) * 86_400L + volTime) * 1000L
        val compressed = (b.getShort(base + 100).toInt() and 0xffff) == 1
        val symOff = b.getInt(base + 108)
        if (compressed) {
            // everything after the description block is bzip2: rebuild header + description + the rest
            val rest = Bzip2.decompress(raw, base + 120, raw.size - base - 120)
            data = ByteArray(120 + rest.size)
            System.arraycopy(raw, base, data, 0, 120)
            System.arraycopy(rest, 0, data, 120, rest.size)
            base = 0
        }
        val cells = if (symOff > 0) symbology(ByteBuffer.wrap(data).order(ByteOrder.BIG_ENDIAN), base + symOff * 2) else emptyList()
        return Product(lat, lon, volumeMs, cells)
    }

    /** Products off the satellite broadcast come as zlib blocks after the headers: inflated and joined. */
    private fun inflateBlocks(raw: ByteArray): ByteArray? {
        var i = 0
        while (i < minOf(raw.size - 1, 120)) {
            if (raw[i] == 0x78.toByte() && ((raw[i].toInt() and 0xff) * 256 + (raw[i + 1].toInt() and 0xff)) % 31 == 0) break
            i++
        }
        if (i >= minOf(raw.size - 1, 120)) return null
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(16384)
        var off = i
        try {
            while (off < raw.size - 1 && raw[off] == 0x78.toByte()) {
                val inf = java.util.zip.Inflater()
                inf.setInput(raw, off, raw.size - off)
                while (!inf.finished()) {
                    val n = inf.inflate(buf)
                    if (n == 0 && (inf.needsInput() || inf.needsDictionary())) break
                    out.write(buf, 0, n)
                }
                off = raw.size - inf.remaining
                inf.end()
                if (!out.size().let { it > 0 }) break
            }
        } catch (e: java.util.zip.DataFormatException) {
            if (out.size() == 0) return null
        }
        if (off < raw.size) out.write(raw, off, raw.size - off)       // anything left uncompressed
        return out.toByteArray()
    }

    /** Where the message header starts: product code 58 there and the description block's -1 divider 18 bytes on. */
    private fun findStart(raw: ByteArray): Int? {
        for (i in 0 until minOf(raw.size - 140, 200)) {
            if (raw[i].toInt() == 0 && raw[i + 1].toInt() == 58 && raw[i + 18] == 0xff.toByte() && raw[i + 19] == 0xff.toByte()) return i
        }
        return null
    }

    private class Builder {
        var x = 0f; var y = 0f; var id: String? = null
        var past: FloatArray? = null; var fcst: FloatArray? = null
    }

    private fun symbology(b: ByteBuffer, off: Int): List<Cell> {
        if (b.getShort(off).toInt() != -1 || b.getShort(off + 2).toInt() != 1) return emptyList()
        val nLayers = b.getShort(off + 8).toInt() and 0xffff
        var p = off + 10
        val out = ArrayList<Builder>()
        var cur: Builder? = null
        repeat(nLayers) {
            if (p + 6 > b.limit() || b.getShort(p).toInt() != -1) return finish(out)
            val len = b.getInt(p + 2)
            var q = p + 6
            val end = minOf(b.limit(), q + len)
            while (q + 4 <= end) {
                val code = b.getShort(q).toInt() and 0xffff
                val n = b.getShort(q + 2).toInt() and 0xffff
                val body = q + 4
                when (code) {
                    2 -> {                                                 // special symbol: '"' = current position
                        val i = b.getShort(body) * SCALE; val j = b.getShort(body + 2) * SCALE
                        val txt = String(ByteArray(n - 4) { b.get(body + 4 + it) }, Charsets.US_ASCII)
                        if (txt.contains('"')) { cur = Builder().also { it.x = i; it.y = j; out.add(it) } }
                    }
                    15 -> {                                                // storm ID(s) at positions
                        var r = body
                        while (r + 6 <= body + n) {
                            val i = b.getShort(r) * SCALE; val j = b.getShort(r + 2) * SCALE
                            val id = String(byteArrayOf(b.get(r + 4), b.get(r + 5)), Charsets.US_ASCII).trim()
                            val owner = out.lastOrNull { it.id == null && it.x == i && it.y == j }
                            owner?.id = id
                            r += 6
                        }
                    }
                    23, 24 -> {                                            // SCIT past / forecast: markers and a track
                        var r = body
                        var track: FloatArray? = null
                        while (r + 4 <= body + n) {
                            val c2 = b.getShort(r).toInt() and 0xffff
                            val n2 = b.getShort(r + 2).toInt() and 0xffff
                            if (c2 == 6) track = FloatArray(n2 / 2) { b.getShort(r + 4 + it * 2) * SCALE }
                            r += 4 + n2
                        }
                        val owner = cur
                        if (owner != null && track != null) { if (code == 23) owner.past = track else owner.fcst = track }
                    }
                }
                q = body + n
            }
            p = end
        }
        return finish(out)
    }

    private fun finish(out: List<Builder>): List<Cell> = out.map {
        Cell(it.id ?: "", it.x, it.y, it.past ?: FloatArray(0), it.fcst ?: FloatArray(0))
    }

    /** "SHV" for KSHV (Level III files go by the three-letter id). */
    fun l3Id(site: String): String = if (site.length == 4 && site[0] in "KP") site.substring(1) else site

    private val KEY = Regex("_NST_(\\d{4})_(\\d{2})_(\\d{2})_(\\d{2})_(\\d{2})_(\\d{2})$")

    /** The time of an NST file on AWS from its key ("SHV_NST_2026_12_05_19_16_43"). */
    fun keyTime(key: String): Long? {
        val m = KEY.find(key) ?: return null
        val c = java.util.Calendar.getInstance(java.util.TimeZone.getTimeZone("UTC"))
        val g = m.groupValues
        c.clear()
        c.set(g[1].toInt(), g[2].toInt() - 1, g[3].toInt(), g[4].toInt(), g[5].toInt(), g[6].toInt())
        return c.timeInMillis
    }

    /** The file for a scan at [timeMs]: the newest made at most 3 minutes after it (they follow the volume). */
    fun pick(keys: List<Pair<String, Long>>, timeMs: Long): String? =
        keys.filter { it.second <= timeMs + 3 * 60_000L && it.second >= timeMs - 15 * 60_000L }.maxByOrNull { it.second }?.first
}
