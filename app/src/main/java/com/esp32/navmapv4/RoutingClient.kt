package com.esp32.navmapv4

import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLDecoder
import java.net.URLEncoder
import kotlin.math.max
import kotlin.math.min

data class ParsedDestination(
    val dest: LatLon,
    val label: String,
    val viaPoints: List<LatLon> = emptyList(),
    val origin: LatLon? = null,
    val originLabel: String? = null
)

object RoutingClient {
    private const val USER_AGENT = "ESP32NavMapV4/4.0 (DIY-Embedded-Student)"

    fun resolveSinglePlace(rawInput: String): Pair<LatLon, String>? {
        val parsed = resolveDestination(rawInput) ?: return null
        return Pair(parsed.dest, parsed.label)
    }

    fun resolveDestination(rawInput: String): ParsedDestination? {
        val text = rawInput.trim()
        if (text.isEmpty()) return null

        extractDirectLatLon(text)?.let {
            return ParsedDestination(it, "Toa do")
        }

        val urlMatch = Regex("https?://\\S+").find(text)
        if (urlMatch != null) {
            val sharedUrl = urlMatch.value.trimEnd('.', ',', ')')
            val labelBeforeUrl = text.replace(sharedUrl, "")
                .trim()
                .lines()
                .firstOrNull { it.isNotBlank() }
                ?.take(36)
                ?: "Diem den"

            val finalUrl = followRedirects(sharedUrl)

            if (finalUrl.contains("/dir/") ||
                finalUrl.contains("saddr=") ||
                finalUrl.contains("origin=")
            ) {
                parseDirectionsUrl(finalUrl, labelBeforeUrl)?.let { return it }
            }

            val pts = extractAllCoordsFromUrl(finalUrl)
            if (pts.isNotEmpty()) {
                val placeLabel = extractPlaceNameFromUrl(finalUrl) ?: labelBeforeUrl
                return ParsedDestination(dest = pts.last(), label = placeLabel)
            }

            extractPlaceNameFromUrl(finalUrl)?.let { placeName ->
                geocodeNominatim(placeName)?.let { (pt, name) ->
                    return ParsedDestination(pt, name)
                }
            }

            if (labelBeforeUrl.length >= 2 && labelBeforeUrl != "Diem den") {
                geocodeNominatim(labelBeforeUrl)?.let { (pt, name) ->
                    return ParsedDestination(pt, name)
                }
            }
        }

        return geocodeNominatim(text)?.let { (pt, name) ->
            ParsedDestination(pt, name)
        }
    }

    private fun parseDirectionsUrl(url: String, fallbackLabel: String): ParsedDestination? {
        val saddr = extractQueryParam(url, "saddr") ?: extractQueryParam(url, "origin")
        val daddr = extractQueryParam(url, "daddr") ?: extractQueryParam(url, "destination")
        if (!daddr.isNullOrBlank()) {
            val destPair = resolveTextOrCoord(daddr)
            val origPair = if (!saddr.isNullOrBlank() && !isCurrentLocPhrase(saddr)) {
                resolveTextOrCoord(saddr)
            } else null
            if (destPair != null) {
                return ParsedDestination(
                    dest = destPair.first,
                    label = destPair.second,
                    origin = origPair?.first,
                    originLabel = origPair?.second
                )
            }
        }

        if (!url.contains("/dir/")) return null

        val dirPart = url.substringAfter("/dir/")
            .substringBefore("/@")
            .substringBefore("/data=")
            .substringBefore("?")
        val rawSegs = dirPart.split("/").toMutableList()
        while (rawSegs.isNotEmpty() && rawSegs.last().isBlank()) {
            rawSegs.removeAt(rawSegs.lastIndex)
        }

        val originIsGps = rawSegs.isNotEmpty() && (rawSegs[0].isBlank() || isCurrentLocPhrase(decodeUrlPart(rawSegs[0])))

        val dataPts = extractDirDataCoords(url)
        val segCoords = rawSegs.mapNotNull { seg ->
            val d = decodeUrlPart(seg)
            if (d.isBlank()) null else extractDirectLatLon(d)
        }

        val pts = when {
            dataPts.isNotEmpty() -> dataPts
            segCoords.isNotEmpty() -> segCoords
            else -> emptyList()
        }

        val decodedLabels = rawSegs.map { decodeUrlPart(it) }.filter { it.isNotBlank() }
        val destLabel = decodedLabels.lastOrNull()?.take(36) ?: fallbackLabel
        val origLabel = if (!originIsGps && decodedLabels.size >= 2) decodedLabels.first().take(36) else null

        if (!originIsGps && pts.size >= 2) {
            val vias = if (pts.size >= 3) pts.subList(1, pts.size - 1) else emptyList()
            return ParsedDestination(
                dest = pts.last(),
                label = destLabel,
                viaPoints = vias,
                origin = pts.first(),
                originLabel = origLabel
            )
        }

        if (originIsGps && pts.isNotEmpty()) {
            val vias = if (pts.size >= 2) pts.subList(0, pts.size - 1) else emptyList()
            return ParsedDestination(
                dest = pts.last(),
                label = destLabel,
                viaPoints = vias,
                origin = null,
                originLabel = null
            )
        }

        if (decodedLabels.size >= 2 && !originIsGps) {
            val o = resolveTextOrCoord(decodedLabels.first())
            val d = resolveTextOrCoord(decodedLabels.last())
            val vias = ArrayList<LatLon>()
            for (idx in 1 until decodedLabels.size - 1) {
                resolveTextOrCoord(decodedLabels[idx])?.first?.let { vias.add(it) }
            }
            if (d != null) {
                return ParsedDestination(
                    dest = d.first,
                    label = d.second,
                    viaPoints = vias,
                    origin = o?.first,
                    originLabel = o?.second
                )
            }
        } else if (decodedLabels.isNotEmpty()) {
            val d = resolveTextOrCoord(decodedLabels.last())
            if (d != null) {
                return ParsedDestination(dest = d.first, label = d.second)
            }
        }

        return null
    }

    private fun extractDirDataCoords(url: String): List<LatLon> {
        val out = ArrayList<LatLon>()
        for (m in Regex("!2m2!1d(-?\\d+\\.\\d+)!2d(-?\\d+\\.\\d+)").findAll(url)) {
            val lon = m.groupValues[1].toDoubleOrNull()
            val lat = m.groupValues[2].toDoubleOrNull()
            if (lat != null && lon != null && lat in -90.0..90.0 && lon in -180.0..180.0) {
                out.add(LatLon(lat, lon))
            }
        }
        if (out.isNotEmpty()) return out

        for (m in Regex("!3d(-?\\d+\\.\\d+)!4d(-?\\d+\\.\\d+)").findAll(url)) {
            val lat = m.groupValues[1].toDoubleOrNull()
            val lon = m.groupValues[2].toDoubleOrNull()
            if (lat != null && lon != null && lat in -90.0..90.0 && lon in -180.0..180.0) {
                out.add(LatLon(lat, lon))
            }
        }
        return out
    }

    private fun resolveTextOrCoord(raw: String): Pair<LatLon, String>? {
        val clean = raw.trim()
        extractDirectLatLon(clean)?.let { return Pair(it, clean.take(28)) }
        return geocodeNominatim(clean)
    }

    private fun isCurrentLocPhrase(s: String): Boolean {
        val low = GeoMath.normalizeRoadName(s)
        return low.isEmpty() ||
            low.contains("vi tri cua ban") ||
            low.contains("my location") ||
            low.contains("current location") ||
            low.contains("your location")
    }

    private fun decodeUrlPart(seg: String): String {
        return try {
            URLDecoder.decode(seg, "UTF-8").replace('+', ' ').trim()
        } catch (_: Exception) {
            seg.replace('+', ' ').trim()
        }
    }

    private fun extractQueryParam(url: String, key: String): String? {
        val m = Regex("[?&]$key=([^&]+)").find(url) ?: return null
        return decodeUrlPart(m.groupValues[1])
    }

    private fun extractPlaceNameFromUrl(url: String): String? {
        val m = Regex("/place/([^/@?]+)").find(url) ?: return null
        val name = decodeUrlPart(m.groupValues[1])
        return if (name.length >= 2) name.take(36) else null
    }

    private fun extractDirectLatLon(s: String): LatLon? {
        val m = Regex("^\\s*(-?\\d{1,2}\\.\\d+)\\s*,\\s*(-?\\d{1,3}\\.\\d+)\\s*\$").find(s) ?: return null
        val lat = m.groupValues[1].toDoubleOrNull() ?: return null
        val lon = m.groupValues[2].toDoubleOrNull() ?: return null
        return if (lat in -90.0..90.0 && lon in -180.0..180.0) LatLon(lat, lon) else null
    }

    private fun followRedirects(urlStr: String): String {
        var current = urlStr
        for (hop in 0 until 6) {
            try {
                val conn = (URL(current).openConnection() as HttpURLConnection).apply {
                    instanceFollowRedirects = false
                    connectTimeout = 6000
                    readTimeout = 6000
                    setRequestProperty("User-Agent", USER_AGENT)
                }
                val code = conn.responseCode
                val loc = conn.getHeaderField("Location")
                conn.disconnect()
                if (code in 300..399 && !loc.isNullOrBlank()) {
                    current = if (loc.startsWith("http")) loc else URL(URL(current), loc).toString()
                } else {
                    break
                }
            } catch (_: Exception) {
                break
            }
        }
        return current
    }

    private fun extractAllCoordsFromUrl(url: String): List<LatLon> {
        val out = ArrayList<LatLon>()
        for (m in Regex("!3d(-?\\d+\\.\\d+)!4d(-?\\d+\\.\\d+)").findAll(url)) {
            val lat = m.groupValues[1].toDoubleOrNull()
            val lon = m.groupValues[2].toDoubleOrNull()
            if (lat != null && lon != null && lat in -90.0..90.0 && lon in -180.0..180.0) {
                out.add(LatLon(lat, lon))
            }
        }
        if (out.isNotEmpty()) return out

        for (m in Regex("!2m2!1d(-?\\d+\\.\\d+)!2d(-?\\d+\\.\\d+)").findAll(url)) {
            val lon = m.groupValues[1].toDoubleOrNull()
            val lat = m.groupValues[2].toDoubleOrNull()
            if (lat != null && lon != null && lat in -90.0..90.0 && lon in -180.0..180.0) {
                out.add(LatLon(lat, lon))
            }
        }
        if (out.isNotEmpty()) return out

        Regex("[?&](?:q|ll|query|destination)=(-?\\d+\\.\\d+),(-?\\d+\\.\\d+)").find(url)?.let { m ->
            val lat = m.groupValues[1].toDoubleOrNull()
            val lon = m.groupValues[2].toDoubleOrNull()
            if (lat != null && lon != null) out.add(LatLon(lat, lon))
        }
        if (out.isNotEmpty()) return out

        Regex("@(-?\\d+\\.\\d+),(-?\\d+\\.\\d+)").find(url)?.let { m ->
            val lat = m.groupValues[1].toDoubleOrNull()
            val lon = m.groupValues[2].toDoubleOrNull()
            if (lat != null && lon != null) out.add(LatLon(lat, lon))
        }
        return out
    }

    private fun geocodeNominatim(query: String): Pair<LatLon, String>? {
        return try {
            val encoded = URLEncoder.encode(query, "UTF-8")
            val url = "https://nominatim.openstreetmap.org/search?format=json&limit=1&countrycodes=vn&q=$encoded"
            val body = httpGet(url) ?: return null
            val arr = JSONArray(body)
            if (arr.length() == 0) return null
            val obj = arr.getJSONObject(0)
            val lat = obj.getString("lat").toDouble()
            val lon = obj.getString("lon").toDouble()
            val name = obj.optString("display_name", query).substringBefore(",").trim()
            Pair(LatLon(lat, lon), name.ifEmpty { query })
        } catch (_: Exception) {
            null
        }
    }

    fun fetchOsrmRoutes(
        origin: LatLon,
        dest: LatLon,
        destLabel: String,
        viaPoints: List<LatLon> = emptyList()
    ): List<RouteData> {
        return try {
            val allPts = ArrayList<LatLon>(viaPoints.size + 2)
            allPts.add(origin)
            allPts.addAll(viaPoints)
            allPts.add(dest)
            val coordStr = allPts.joinToString(";") { "${it.lon},${it.lat}" }
            val altFlag = if (viaPoints.isEmpty()) "3" else "false"
            val url = "https://router.project-osrm.org/route/v1/driving/$coordStr" +
                "?overview=full&geometries=geojson&steps=true&alternatives=$altFlag"
            val body = httpGet(url) ?: return emptyList()
            val root = JSONObject(body)
            if (root.optString("code") != "Ok") return emptyList()
            val routesArr = root.getJSONArray("routes")
            val result = ArrayList<RouteData>()

            for (r in 0 until routesArr.length()) {
                val routeObj = routesArr.getJSONObject(r)
                val totalDist = routeObj.optDouble("distance", 0.0)
                val rawDur = routeObj.optDouble("duration", 0.0)
                val totalDur = max(rawDur * 1.45, totalDist / 5.5)
                val coords = routeObj.getJSONObject("geometry").getJSONArray("coordinates")
                val points = ArrayList<LatLon>(coords.length())
                for (i in 0 until coords.length()) {
                    val pair = coords.getJSONArray(i)
                    points.add(LatLon(pair.getDouble(1), pair.getDouble(0)))
                }
                if (points.size < 2) continue

                val stepsOut = ArrayList<NavStep>()
                val legs = routeObj.getJSONArray("legs")
                var summaryStr = ""
                var searchCursor = 0

                for (l in 0 until legs.length()) {
                    val legObj = legs.getJSONObject(l)
                    if (summaryStr.isEmpty()) summaryStr = legObj.optString("summary", "")
                    val steps = legObj.getJSONArray("steps")
                    val isLastLeg = (l == legs.length() - 1)
                    for (s in 0 until steps.length()) {
                        val stepObj = steps.getJSONObject(s)
                        val maneuver = stepObj.getJSONObject("maneuver")
                        val type = maneuver.optString("type", "continue")
                        val modifier = maneuver.optString("modifier", "straight")
                        val locArr = maneuver.getJSONArray("location")
                        val mLoc = LatLon(locArr.getDouble(1), locArr.getDouble(0))
                        val street = stepObj.optString("name", "").trim()

                        // Bo qua "arrive" trung gian o diem ep viaPoint
                        if (type == "arrive" && !isLastLeg) continue

                        val isMeaningfulTurn = when (type) {
                            "arrive", "roundabout", "rotary", "exit roundabout", "fork", "end of road", "merge" -> true
                            "turn", "on ramp", "off ramp" -> modifier != "straight"
                            "continue" -> modifier.contains("left") || modifier.contains("right") || modifier.contains("uturn")
                            else -> false
                        }
                        if (!isMeaningfulTurn) continue

                        var bestIdx = searchCursor.coerceAtMost(points.lastIndex)
                        var bestD = Double.MAX_VALUE
                        for (idx in searchCursor until points.size) {
                            val d = GeoMath.distanceMeters(mLoc, points[idx])
                            if (d < bestD) {
                                bestD = d
                                bestIdx = idx
                            }
                            if (bestD < 15.0 && d > bestD + 35.0) break
                        }
                        searchCursor = bestIdx

                        stepsOut.add(
                            NavStep(
                                type = type,
                                modifier = modifier,
                                streetName = street.ifEmpty { if (type == "arrive") destLabel else "Duong phia truoc" },
                                maneuverLoc = mLoc,
                                routePointIndex = bestIdx
                            )
                        )
                    }
                }

                if (stepsOut.isEmpty() || stepsOut.last().type != "arrive") {
                    stepsOut.add(NavStep("arrive", "straight", destLabel, points.last(), points.lastIndex))
                }

                result.add(
                    RouteData(
                        points = points,
                        steps = stepsOut,
                        dest = dest,
                        destLabel = destLabel,
                        totalDistanceM = totalDist,
                        totalDurationSec = totalDur,
                        summary = summaryStr.ifEmpty { "Tuyen ${r + 1}" },
                        viaPoints = viaPoints.toList()
                    )
                )
            }
            result
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun fetchOverpassRoadMeta(route: RouteData): RoadMetaData {
        return try {
            var minLat = 90.0
            var maxLat = -90.0
            var minLon = 180.0
            var maxLon = -180.0
            for (p in route.points) {
                minLat = min(minLat, p.lat)
                maxLat = max(maxLat, p.lat)
                minLon = min(minLon, p.lon)
                maxLon = max(maxLon, p.lon)
            }
            if ((maxLat - minLat) > 0.25 || (maxLon - minLon) > 0.25) {
                return RoadMetaData()
            }
            val pad = 0.004
            val bbox = String.format(
                java.util.Locale.US,
                "%.5f,%.5f,%.5f,%.5f",
                minLat - pad, minLon - pad, maxLat + pad, maxLon + pad
            )
            val query = "[out:json][timeout:8];(way[\"maxspeed\"]($bbox);node[\"highway\"=\"speed_camera\"]($bbox););out center tags;"
            val url = "https://overpass-api.de/api/interpreter?data=" + URLEncoder.encode(query, "UTF-8")
            val body = httpGet(url, 9000) ?: return RoadMetaData()
            val root = JSONObject(body)
            val elems = root.optJSONArray("elements") ?: return RoadMetaData()

            val limits = ArrayList<SpeedLimitHint>()
            val cams = ArrayList<SpeedCameraHint>()

            for (i in 0 until elems.length()) {
                val el = elems.getJSONObject(i)
                val elType = el.optString("type")
                val tags = el.optJSONObject("tags") ?: continue
                if (elType == "node" && tags.optString("highway") == "speed_camera") {
                    val lat = el.optDouble("lat", Double.NaN)
                    val lon = el.optDouble("lon", Double.NaN)
                    if (!lat.isNaN() && !lon.isNaN()) {
                        val ms = parseSpeedInt(tags.optString("maxspeed", ""))
                        cams.add(SpeedCameraHint(LatLon(lat, lon), ms))
                    }
                } else if (elType == "way" && tags.has("maxspeed")) {
                    val center = el.optJSONObject("center") ?: continue
                    val lat = center.optDouble("lat", Double.NaN)
                    val lon = center.optDouble("lon", Double.NaN)
                    val spd = parseSpeedInt(tags.optString("maxspeed", ""))
                    if (!lat.isNaN() && !lon.isNaN() && spd != null && spd in 20..120) {
                        val rName = GeoMath.normalizeRoadName(tags.optString("name", ""))
                        limits.add(SpeedLimitHint(LatLon(lat, lon), rName, spd))
                    }
                }
            }
            RoadMetaData(limits, cams)
        } catch (_: Exception) {
            RoadMetaData()
        }
    }

    private fun parseSpeedInt(raw: String): Int? {
        val m = Regex("(\\d{2,3})").find(raw) ?: return null
        return m.groupValues[1].toIntOrNull()
    }

    private fun httpGet(urlStr: String, timeoutMs: Int = 8000): String? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = timeoutMs
                readTimeout = timeoutMs
                setRequestProperty("User-Agent", USER_AGENT)
                setRequestProperty("Accept", "application/json")
            }
            if (conn.responseCode != 200) return null
            BufferedReader(InputStreamReader(conn.inputStream, "UTF-8")).use { it.readText() }
        } catch (_: Exception) {
            null
        } finally {
            conn?.disconnect()
        }
    }
}
