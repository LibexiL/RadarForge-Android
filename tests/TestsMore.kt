package com.libexil.radarforge.tests

import com.libexil.radarforge.core.*
import java.io.File

private fun ok(cond: Boolean, msg: String) {
    if (!cond) throw AssertionError(msg)
}

fun registerMore() {
    Extra.all.add("S3 listing parse" to ::s3Listing)
    Extra.all.add("latest volume search" to ::latestVolume)
    Extra.all.add("NWS alerts parse" to ::alerts)
    Extra.all.add("warnings at a scan's time" to ::alertsAtTime)
    Extra.all.add("sites" to ::sites)
    Extra.all.add("basemap read + project" to ::basemap)
    Extra.all.add("loop: read just enough" to ::loopEnough)
    Extra.all.add("scan in progress over the previous sweep" to ::overPrevious)
    registerFeeds()
    registerLoop()
    registerData()
    registerReleases()
    registerStormTests()
    registerModels()
}

private fun s3Listing() {
    val xml = """<?xml version="1.0" encoding="UTF-8"?>
<ListBucketResult xmlns="http://s3.amazonaws.com/doc/2006-03-01/"><Name>unidata-nexrad-level2</Name><Prefix>2026/09/30/KTLX/</Prefix>
<KeyCount>3</KeyCount><MaxKeys>1000</MaxKeys><IsTruncated>true</IsTruncated><NextContinuationToken>abc&amp;def</NextContinuationToken>
<Contents><Key>2026/09/30/KTLX/KTLX20260930_000338_V06</Key><LastModified>2026-09-30T00:09:00.000Z</LastModified><Size>9876543</Size></Contents>
<Contents><Key>2026/09/30/KTLX/KTLX20260930_000338_V06_MDM</Key><Size>12</Size></Contents>
<Contents><Key>2026/09/30/KTLX/KTLX20260930_001012_V06</Key><Size>8765432</Size></Contents>
<CommonPrefixes><Prefix>KTLX/12/</Prefix></CommonPrefixes></ListBucketResult>"""
    val l = S3.parseListing(xml)
    ok(l.objects.size == 3, "3 objects, got ${l.objects.size}")
    ok(l.truncated && l.nextToken == "abc&def", "continuation token ${l.nextToken}")
    ok(l.prefixes == listOf("KTLX/12/"), "prefixes ${l.prefixes}")
    val files = l.objects.mapNotNull(S3::parseL2)
    ok(files.size == 2, "MDM files skipped")
    ok(Time.iso(files[0].timeMs) == "2026-09-30 00:03:38Z", "L2 time ${Time.iso(files[0].timeMs)}")
    val c = S3.parseChunk("KTLX/417/20260930-193522-012-I")!!
    ok(c.volume == 417 && c.number == 12 && c.kind == 'I' && Time.iso(c.timeMs) == "2026-09-30 19:35:22Z", "chunk parse")
    val chunks = S3.newestChunks(listOf(S3.Obj("KTLX/5/20250101-000000-001-S", 1), S3.Obj("KTLX/5/20260930-100000-002-I", 1),
        S3.Obj("KTLX/5/20260930-100000-001-S", 1)))
    ok(chunks.map { it.number } == listOf(1, 2) && chunks.all { it.stamp.startsWith("20260930") }, "newest chunks only")
    ok(S3.listUrl(S3.CHUNKS, "KTLX/", "/").contains("prefix=KTLX%2F&delimiter=%2F"), "list url encoding")
}

private fun latestVolume() {
    // volume numbers wrap at 999; stamps increase with time
    fun stamps(newest: Int, present: List<Int>): (Int) -> String = { n ->
        val age = (newest - n + 999) % 999          // volumes ago
        String.format("20260930-%06d", 999999 - age * 7)
    }
    val all = (1..999).toList()
    for (newest in listOf(1, 2, 500, 998, 999)) {
        val got = S3.findLatestVolume(all, stamps(newest, all))
        ok(got == newest, "newest $newest found $got")
    }
    val few = listOf(3, 4, 5, 6, 997, 998, 999)          // only some volumes kept
    ok(S3.findLatestVolume(few, stamps(6, few)) == 6, "sparse wrap")
    ok(S3.nextVolume(999) == 1 && S3.nextVolume(5) == 6, "next volume")
}

private fun alerts() {
    val json = """{"type":"FeatureCollection","features":[
 {"id":"https://api.weather.gov/alerts/x1","type":"Feature","geometry":{"type":"Polygon","coordinates":[[[-97.5,35.2],[-97.2,35.2],[-97.2,35.5],[-97.5,35.5],[-97.5,35.2]]]},
  "properties":{"id":"x1","event":"Tornado Warning","sent":"2026-09-30T19:41:00-05:00","expires":"2026-09-30T20:15:00-05:00",
   "headline":"Tornado Warning issued","description":"...TORNADO EMERGENCY FOR MOORE...","instruction":"TAKE COVER NOW!","areaDesc":"Cleveland, OK",
   "senderName":"NWS Norman OK","parameters":{"tornadoDetection":["OBSERVED"],"maxHailSize":["1.75"]}}},
 {"id":"x2","type":"Feature","geometry":null,"properties":{"id":"x2","event":"Tornado Watch","geocode":{"SAME":["040027","040109"]},"description":""}},
 {"id":"x3","type":"Feature","geometry":null,"properties":{"id":"x3","event":"Air Quality Alert"}}
]}"""
    val rings = mapOf(40027 to listOf(floatArrayOf(-97.6f, 35.0f, -97.1f, 35.0f, -97.1f, 35.3f, -97.6f, 35.0f)))
    val a = Alerts.parse(json) { rings[it] ?: emptyList() }
    ok(a.size == 2, "2 alerts kept, got ${a.size}")
    val tor = a.first { it.event.startsWith("Tornado E") }
    ok(tor.contains(35.35, -97.35) && !tor.contains(35.6, -97.35), "point in polygon")
    ok(tor.tags.contains("OBSERVED") && tor.tags.contains("hail 1.75 in"), "tags ${tor.tags}")
    ok(Time.iso(tor.expiresMs) == "2026-10-01 01:15:00Z", "expires ${Time.iso(tor.expiresMs)}")
    ok(tor.office == "Norman OK", "office")
    val watch = a.first { it.isWatch }
    ok(watch.rings.size == 1, "watch filled from county outlines")
    ok(a.last().style.priority >= a.first().style.priority, "sorted by priority")
    ok(Alerts.NWS_COLORS.getValue("Flash Flood Warning") == 0xff8b0000.toInt() && Alerts.NWS_COLORS.getValue("Tornado Watch") == 0xffffff00.toInt() &&
        Alerts.STYLES.getValue("Extreme Wind Warning").color == 0xffff8c00.toInt(), "NWS colours")
    ok(Alerts.STYLES.keys == Alerts.NWS_COLORS.keys, "every style has an NWS colour")
    ok(tor.variant == "TORE", "tornado emergency variant ${tor.variant}")
    ok(watch.variant == "TOA", "watch variant")
    fun params(vararg kv: Pair<String, String>) = kv.associate { (k, v) -> k to listOf(v) }
    val cases = listOf(
        Triple("Tornado Warning", params("tornadoDetection" to "RADAR INDICATED"), "TOR"),
        Triple("Tornado Warning", params("tornadoDetection" to "OBSERVED"), "TORR"),
        Triple("Tornado Warning", params("tornadoDetection" to "OBSERVED", "tornadoDamageThreat" to "CONSIDERABLE"), "TORP"),
        Triple("Tornado Warning", params("tornadoDamageThreat" to "CATASTROPHIC"), "TORE"),
        Triple("Severe Thunderstorm Warning", params("thunderstormDamageThreat" to "CONSIDERABLE"), "SVRC"),
        Triple("Severe Thunderstorm Warning", params("thunderstormDamageThreat" to "DESTRUCTIVE"), "SVRD"),
        Triple("Severe Thunderstorm Warning", params("tornadoDetection" to "POSSIBLE"), "SVR"),
        Triple("Flash Flood Warning", params("flashFloodDamageThreat" to "CONSIDERABLE"), "FFWC"),
        Triple("Flash Flood Emergency", params(), "FFWE"),
        Triple("Snow Squall Warning", params(), "SQW"),
        Triple("Severe Thunderstorm Watch", params(), "SVA"))
    for ((ev, p, want) in cases) ok(Alerts.variantOf(ev, p) == want, "variant of $ev $p = ${Alerts.variantOf(ev, p)}, expected $want")
    ok(Alerts.BASE_CODE.values.all { it in Alerts.VARIANTS } && Alerts.CLASSIC_PRESET.keys.all { it in Alerts.VARIANTS }, "codes known")
    ok(Alerts.VARIANTS.getValue("TORE").line.kind == "double" && Alerts.VARIANTS.getValue("SVRD").line.innerShare > 0f, "line kinds")
    for ((ev, g) in mapOf("Tornado Warning" to "tornado", "Tornado Emergency" to "tornado", "Tornado Watch" to "watch",
            "Severe Thunderstorm Warning" to "severe", "Severe Thunderstorm Watch" to "watch", "Flash Flood Warning" to "flood",
            "Flash Flood Emergency" to "flood", "Extreme Wind Warning" to "other", "Special Weather Statement" to "other"))
        ok(Alerts.group(ev) == g, "group of $ev is ${Alerts.group(ev)}, expected $g")
    ok(Alerts.URL.contains("event=Tornado%20Warning,") && !Alerts.URL.contains("Emergency") && Alerts.URL.contains("Severe%20Thunderstorm%20Watch"), "alerts url ${Alerts.URL}")
}

private fun alertsAtTime() {
    fun piece(id: Int, b: String, e: String, poly: String, ph: String = "SV", extra: String = "") =
        """{"properties":{"phenomena":"$ph","significance":"W","wfo":"OUN","eventid":$id,"issue":"2026-05-20T20:00:00Z",
           "expire":"2026-05-20T21:00:00Z","polygon_begin":"$b","polygon_end":"$e","status":"CON"$extra},
           "geometry":{"type":"Polygon","coordinates":[$poly]}}"""
    val big = "[[-98,35],[-97,35],[-97,36],[-98,36],[-98,35]]"
    val small = "[[-97.8,35.2],[-97.4,35.2],[-97.4,35.6],[-97.8,35.2]]"
    val json = """{"features":[${piece(7, "2026-05-20T20:00:00Z", "2026-05-20T20:20:00Z", big)},
        ${piece(7, "2026-05-20T20:20:00Z", "2026-05-20T21:00:00Z", small)},
        ${piece(3, "2026-05-20T20:05:00Z", "2026-05-20T20:15:00Z", big, "TO", ",\"tornadotag\":\"OBSERVED\"")},
        {"properties":{"phenomena":"FL","significance":"W"},"geometry":null}]}"""
    val h = Alerts.parseIem(json)
    ok(h.size == 3, "3 pieces, got ${h.size}")
    ok(h.any { it.variant == "TORR" }, "observed tornado -> TORR")
    fun t(s: String) = Time.parseIso(s)
    val at10 = Alerts.at(t("2026-05-20T20:10:00Z"), emptyList(), h)
    ok(at10.size == 2 && at10.any { it.rings[0].size == 10 }, "20:10: big polygon + tornado, got ${at10.map { it.id }}")
    val at30 = Alerts.at(t("2026-05-20T20:30:00Z"), emptyList(), h)
    ok(at30.size == 1 && at30[0].rings[0].size == 8, "20:30: the shrunk polygon only, got ${at30.map { it.id }}")
    ok(Alerts.eventKey("KOUN.SV.W.0007") == Alerts.eventKey("OUN.SV.W.7"), "event keys match across sources")
    ok(Alerts.eventKey("KWNS.TO.A.0200") == Alerts.eventKey("OUN.TO.A.200"), "watch keys ignore the office")
    val live = Alert("x", "Severe Thunderstorm Warning", "SVR", Alerts.STYLES.getValue("Severe Thunderstorm Warning"),
        listOf(floatArrayOf(-98f, 35f, -97f, 35f, -97f, 36f)), t("2026-05-20T20:00:00Z"), t("2026-05-20T21:00:00Z"),
        "", "", "", "", "Norman OK", emptyList(), trackKey = "KOUN.SV.W.0007")
    val later = Alert("y", "Tornado Warning", "TOR", Alerts.STYLES.getValue("Tornado Warning"),
        listOf(floatArrayOf(-98f, 35f, -97f, 35f, -97f, 36f)), t("2026-05-20T20:40:00Z"), t("2026-05-20T21:10:00Z"),
        "", "", "", "", "Norman OK", emptyList(), trackKey = "KOUN.TO.W.0009")
    val mixed = Alerts.at(t("2026-05-20T20:30:00Z"), listOf(live, later), h)
    ok(mixed.size == 1 && mixed[0].rings[0].size == 8, "no duplicate of a live warning, none issued later: ${mixed.map { it.id }}")
    ok(Alerts.historyUrl(t("2026-05-20T20:00:00Z"), t("2026-05-20T21:00:00Z")).endsWith("sts=2026-05-20T20:00Z&ets=2026-05-20T21:00Z"), "history url")
}

private fun sites() {
    val s = Sites.parse(File("app/assets/sites.json").readText())
    ok(s.size == 160, "160 radars, got ${s.size}")
    val tlx = s.first { it.id == "KTLX" }
    ok(Sites.nearest(s, 35.47, -97.52)?.id == "KTLX", "nearest to OKC")
    ok(tlx.title.contains("OK"), "title ${tlx.title}")
}

private fun basemap() {
    val t0 = System.nanoTime()
    val m = Basemap.read(File("app/assets/basemap.bin").readBytes())
    val t1 = System.nanoTime()
    ok(m.layers.keys.containsAll(listOf("states", "counties", "countries", "lakes", "roads", "roads2")), "layers ${m.layers.keys}")
    ok(m.cities.names.size > 20000, "cities")
    val p = Geo.Aeqd(35.3331, -97.2778)
    val states = ProjectedLayer.project(m.layers.getValue("states"), p, 1600.0)
    val counties = ProjectedLayer.project(m.layers.getValue("counties"), p, 1600.0)
    val t2 = System.nanoTime()
    ok(states.chunks.isNotEmpty() && counties.chunks.size > 5, "chunks")
    val maxR = counties.pts.toList().chunked(2).filter { it[0] < 1e8f }.maxOf { Math.hypot(it[0].toDouble(), it[1].toDouble()) }
    ok(maxR < 2600, "projected within range ($maxR km)")
    ok(m.countyRings(40027).isNotEmpty(), "Cleveland County OK outline")
    val cities = ProjectedCities.project(m.cities, p, 600.0)
    ok(cities.names.take(12).contains("Oklahoma City") && cities.names[0] == "Dallas", "biggest nearby cities ${cities.names.take(12)}")
    println(String.format("       read %.0f ms, project states+counties %.0f ms (%d pts)", (t1 - t0) / 1e6, (t2 - t1) / 1e6, counties.pts.size / 2))
}

private fun loopEnough() {
    val f = File(dataDir, "Level2_KDDC_20200823_204121.ar2v")
    if (!f.exists()) return
    val bytes = f.readBytes()
    val whole = Level2.read(bytes)
    val wholeTilts = Tilts.build(whole)
    for ((tilt, moments) in listOf(0.5f to setOf("REF", "VEL"), 0.5f to setOf("RHO"), 1.5f to setOf("REF", "VEL", "ZDR"), 3.1f to setOf("VEL"))) {
        val copy = java.io.ByteArrayOutputStream()
        val v = Level2.readStreaming(java.io.ByteArrayInputStream(bytes), "", copy, setOf("CFP"), moments, LoopSupport.enoughFor(tilt, moments))
        val frame = LoopSupport.trimTo(v, tilt)
        val ts = Tilts.build(frame)
        ok(ts.size == 1, "tilt $tilt: one tilt kept, got ${ts.map { it.label }}")
        val t = ts[0]
        ok(Math.abs(t.elevation - tilt) < 0.3f, "tilt $tilt: kept ${t.elevation}")
        for (m in moments) {
            val sw = t.sweep(m)
            ok(sw != null && sw.complete, "tilt $tilt: $m complete")
            // same data as reading the whole file (first scan at that angle)
            val ref = wholeTilts[Tilts.closest(wholeTilts, tilt)].scans.first().sweeps[m]!!
            ok(sw!!.nRays == ref.nRays && sw.moments.getValue(m).nGates == ref.moments.getValue(m).nGates, "tilt $tilt $m matches whole-file decode")
        }
        ok(frame.sweeps.all { s -> s.moments.keys.all { it in moments } }, "only requested moments kept")
        ok(copy.size() < bytes.size * (if (tilt < 1f) 0.4 else 0.97), "tilt $tilt read ${copy.size()} of ${bytes.size}")
        println(String.format("       tilt %.1f %s: read %.1f of %.1f MB", tilt, moments, copy.size() / 1e6, bytes.size / 1e6))
    }
}

internal fun registerReleases() {
    Extra.all.add("updater: versions + GitHub release" to ::releases)
}

private fun releases() {
    ok(Releases.compare("1.10.0", "1.9.2") > 0, "1.10 > 1.9.2")
    ok(Releases.compare("v1.6", "1.6.0") == 0, "1.6 == 1.6.0")
    ok(Releases.compare("1.5.0", "1.6.0") < 0, "1.5 < 1.6")
    ok(Releases.compare("1.6.0-beta", "1.6.0") == 0, "suffix ignored")
    ok(Releases.isNewer("1.6.1", "1.6.0") && !Releases.isNewer("1.6.0", "1.6.0") && !Releases.isNewer("1.6.0", "?"), "isNewer")
    ok(Releases.versionOf("RadarForge-Android-1.6.0") == "1.6.0", "version from a long tag")
    val js = """{"tag_name":"v1.6.0","name":"RadarForge for Android 1.6.0","draft":false,"prerelease":false,
      "html_url":"https://github.com/LibexiL/RadarForge-Android/releases/tag/v1.6.0","published_at":"2026-10-14T18:00:00Z",
      "body":"## What's new\r\n* **Updates** in the app\r\n- See [the page](https://x.y) and `Settings`\r\n\r\n\r\n\r\nEnd",
      "assets":[{"name":"source.zip","size":5,"browser_download_url":"https://x/source.zip"},
                {"name":"RadarForge-Android-1.6.0.apk","size":9876543,"browser_download_url":"https://github.com/LibexiL/RadarForge-Android/releases/download/v1.6.0/RadarForge-Android-1.6.0.apk"}]}"""
    val r = Releases.parse(js) ?: throw AssertionError("release not parsed")
    ok(r.version == "1.6.0" && r.tag == "v1.6.0", "version ${r.version}")
    ok(r.apkUrl.endsWith("/RadarForge-Android-1.6.0.apk") && r.apkSize == 9876543L, "apk ${r.apkUrl} ${r.apkSize}")
    ok(r.publishedMs == Time.parseIso("2026-10-14T18:00:00Z") && r.publishedMs > 0, "published")
    ok(r.notes == "What's new\n• Updates in the app\n• See the page and Settings\n\nEnd", "notes: <${r.notes}>")
    ok(Releases.parse(js.replace("\"prerelease\":false", "\"prerelease\":true")) == null, "pre-releases are not offered")
    ok(Releases.parse("""{"tag_name":"v1.7.0","assets":[]}""")?.apkUrl == "", "release without an APK")
    ok(Releases.parse("not json") == null, "bad json")
}

/** A sweep of [n] one-degree rays starting at [from]°, every gate holding [code]. */
private fun sweepField(from: Int, n: Int, code: Int, sweepMs: Long, complete: Boolean): Field {
    val g = 4
    val az = FloatArray(n) { (from + it + 0.5f) % 360f }
    val order = (0 until n).sortedBy { az[it] }
    val ac = FloatArray(n) { az[order[it]] }
    return Field(Product.REF, "KTLX", sweepMs, sweepMs, 0.5f, n, g, 2f, 0.25f, 2f, 66f,
        ac, FloatArray(n) { ac[it] - 0.5f }, FloatArray(n) { ac[it] + 0.5f },
        ByteArray(n * g) { code.toByte() }, null, 0f, 0f, 0f, complete)
}

private fun overPrevious() {
    val prev = sweepField(0, 360, 100, 1000L, true)
    val part = sweepField(90, 180, 200, 2000L, false)          // scanned 90°..270° so far
    val m = part.overlaidOn(prev) ?: throw AssertionError("not combined")
    ok(m.nRays == 360, "every degree covered once, got ${m.nRays}")
    ok(!m.complete && m.sweepMs == 2000L, "keeps the new sweep's identity")
    ok((1 until m.nRays).all { m.azCenter[it] >= m.azCenter[it - 1] }, "rays sorted by azimuth")
    ok(m.code(m.azCenter.indices.first { m.azCenter[it] > 180f }, 0) == 200, "new data where scanned")
    ok(m.code(m.azCenter.indices.first { m.azCenter[it] > 300f }, 0) == 100, "previous data elsewhere")
    ok(m.sample(10.0, 2.5)?.value == (100 - 66f) / 2f, "sample in the old part")
    ok(m.key != part.key, "its own GPU key")
    val full = sweepField(0, 360, 200, 3000L, false)
    ok(full.overlaidOn(prev) == null, "nothing to fill: keep the sweep as is")
}
