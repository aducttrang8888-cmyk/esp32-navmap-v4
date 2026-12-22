package com.esp32.navmapv4

import java.text.Normalizer
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.*

data class LatLon(val lat: Double, val lon: Double)

data class NavStep(
    val type: String,
    val modifier: String,
    val streetName: String,
    val maneuverLoc: LatLon,
    val routePointIndex: Int
)

data class SpeedLimitHint(
    val loc: LatLon,
    val roadNameNorm: String,
    val maxSpeedKmh: Int
)

data class SpeedCameraHint(
    val loc: LatLon,
    val maxSpeedKmh: Int?
)

data class RoadMetaData(
    val speedLimits: List<SpeedLimitHint> = emptyList(),
    val cameras: List<SpeedCameraHint> = emptyList()
)

data class RouteData(
    val points: List<LatLon>,
    val steps: List<NavStep>,
    val dest: LatLon,
    val destLabel: String,
    val totalDistanceM: Double,
    val totalDurationSec: Double,
    val summary: String,
    val viaPoints: List<LatLon> = emptyList()
)

object NavLiveConfig {
    const val STYLE_DEFAULT = 0
    const val STYLE_NAVY = 1
    const val STYLE_SATELLITE = 2
    const val STYLE_TERRAIN = 3

    @Volatile var mapStyle: Int = STYLE_DEFAULT
    @Volatile var zoomFloat: Float = 17.0f
    @Volatile var leadSec: Float = 1.0f
    @Volatile var demoSpeedMult: Float = 1.0f
    @Volatile var demoPaused: Boolean = false

    val version = AtomicInteger(0)

    fun notifyChanged() {
        version.incrementAndGet()
    }
}

object RouteSession {
    @Volatile
    var routes: List<RouteData> = emptyList()
    @Volatile
    var selectedIndex: Int = 0
    @Volatile
    var roadMeta: RoadMetaData = RoadMetaData()

    fun selectedRoute(): RouteData? {
        val list = routes
        if (list.isEmpty()) return null
        return list[selectedIndex.coerceIn(0, list.lastIndex)]
    }
}

object GeoMath {
    private const val R_EARTH = 6371000.0

    fun distanceMeters(a: LatLon, b: LatLon): Double {
        val dLat = Math.toRadians(b.lat - a.lat)
        val dLon = Math.toRadians(b.lon - a.lon)
        val lat1 = Math.toRadians(a.lat)
        val lat2 = Math.toRadians(b.lat)
        val sinDLat = sin(dLat / 2.0)
        val sinDLon = sin(dLon / 2.0)
        val h = sinDLat * sinDLat + cos(lat1) * cos(lat2) * sinDLon * sinDLon
        return 2.0 * R_EARTH * asin(min(1.0, sqrt(h)))
    }

    fun bearingDegrees(a: LatLon, b: LatLon): Float {
        val lat1 = Math.toRadians(a.lat)
        val lat2 = Math.toRadians(b.lat)
        val dLon = Math.toRadians(b.lon - a.lon)
        val y = sin(dLon) * cos(lat2)
        val x = cos(lat1) * sin(lat2) - sin(lat1) * cos(lat2) * cos(dLon)
        val brng = Math.toDegrees(atan2(y, x))
        return ((brng + 360.0) % 360.0).toFloat()
    }

    // Loc muot goc xoay ban do theo duong tron ngan nhat (tranh giat khi om cua)
    fun smoothBearing(current: Float, target: Float, alpha: Float): Float {
        var diff = (target - current) % 360f
        if (diff > 180f) diff -= 360f
        if (diff < -180f) diff += 360f
        return ((current + diff * alpha) % 360f + 360f) % 360f
    }

    fun offsetPoint(origin: LatLon, distanceMeters: Double, bearingDeg: Float): LatLon {
        if (distanceMeters <= 0.1) return origin
        val angDist = distanceMeters / R_EARTH
        val brng = Math.toRadians(bearingDeg.toDouble())
        val lat1 = Math.toRadians(origin.lat)
        val lon1 = Math.toRadians(origin.lon)
        val lat2 = asin(sin(lat1) * cos(angDist) + cos(lat1) * sin(angDist) * cos(brng))
        val lon2 = lon1 + atan2(
            sin(brng) * sin(angDist) * cos(lat1),
            cos(angDist) - sin(lat1) * sin(lat2)
        )
        return LatLon(Math.toDegrees(lat2), Math.toDegrees(lon2))
    }

    fun latLonToWorldPixel(lat: Double, lon: Double, zoom: Int): Pair<Double, Double> {
        val clampedLat = lat.coerceIn(-85.05112878, 85.05112878)
        val scale = (1 shl zoom) * 256.0
        val x = (lon + 180.0) / 360.0 * scale
        val latRad = Math.toRadians(clampedLat)
        val y = (1.0 - ln(tan(latRad) + 1.0 / cos(latRad)) / PI) / 2.0 * scale
        return Pair(x, y)
    }

    fun worldPixelToLatLon(wx: Double, wy: Double, zoom: Int): LatLon {
        val scale = (1 shl zoom) * 256.0
        val lon = wx / scale * 360.0 - 180.0
        val n = PI - 2.0 * PI * wy / scale
        val lat = Math.toDegrees(atan(sinh(n)))
        return LatLon(lat.coerceIn(-85.0, 85.0), lon.coerceIn(-180.0, 180.0))
    }

    data class SnapResult(
        val snapped: LatLon,
        val segIndex: Int,
        val distToRouteM: Double,
        val segBearing: Float
    )

    fun snapToRouteForward(pos: LatLon, route: List<LatLon>, lastSegIdx: Int): SnapResult {
        if (route.size < 2) {
            return SnapResult(pos, 0, Double.MAX_VALUE, 0f)
        }
        val maxSeg = route.size - 2
        if (lastSegIdx in 0..maxSeg) {
            val winStart = (lastSegIdx - 3).coerceAtLeast(0)
            val winEnd = (lastSegIdx + 35).coerceAtMost(maxSeg)
            val localSnap = snapRange(pos, route, winStart, winEnd)
            if (localSnap.distToRouteM <= 40.0) {
                return localSnap
            }
        }
        return snapRange(pos, route, 0, maxSeg)
    }

    private fun snapRange(pos: LatLon, route: List<LatLon>, startIdx: Int, endIdx: Int): SnapResult {
        val cosLat = cos(Math.toRadians(pos.lat))
        var bestDist = Double.MAX_VALUE
        var bestIdx = startIdx
        var bestPoint = route[startIdx]
        var bestBearing = 0f

        for (i in startIdx..endIdx) {
            val a = route[i]
            val b = route[i + 1]
            val ax = (a.lon - pos.lon) * cosLat * 111320.0
            val ay = (a.lat - pos.lat) * 111320.0
            val bx = (b.lon - pos.lon) * cosLat * 111320.0
            val by = (b.lat - pos.lat) * 111320.0

            val dx = bx - ax
            val dy = by - ay
            val lenSq = dx * dx + dy * dy
            val t = if (lenSq < 1e-6) 0.0 else ((-(ax * dx + ay * dy)) / lenSq).coerceIn(0.0, 1.0)
            val px = ax + t * dx
            val py = ay + t * dy
            val d = hypot(px, py)

            if (d < bestDist) {
                bestDist = d
                bestIdx = i
                bestPoint = LatLon(a.lat + t * (b.lat - a.lat), a.lon + t * (b.lon - a.lon))
                bestBearing = bearingDegrees(a, b)
            }
        }
        return SnapResult(bestPoint, bestIdx, bestDist, bestBearing)
    }

    fun distanceAlongRoute(snapped: LatLon, segIndex: Int, route: List<LatLon>, targetIdx: Int): Double {
        if (route.isEmpty() || targetIdx <= segIndex) {
            return if (route.isNotEmpty() && targetIdx in route.indices) {
                distanceMeters(snapped, route[targetIdx])
            } else 0.0
        }
        var total = distanceMeters(snapped, route[(segIndex + 1).coerceAtMost(route.lastIndex)])
        var i = segIndex + 1
        val end = targetIdx.coerceAtMost(route.lastIndex)
        while (i < end) {
            total += distanceMeters(route[i], route[i + 1])
            i++
        }
        return total
    }

    fun advanceAlongRoute(snapped: LatLon, segIndex: Int, route: List<LatLon>, leadMeters: Double): Pair<LatLon, Float> {
        if (route.size < 2 || leadMeters <= 0.5) {
            val b = if (segIndex + 1 < route.size) bearingDegrees(route[segIndex], route[segIndex + 1]) else 0f
            return Pair(snapped, b)
        }
        var remaining = leadMeters
        var curr = snapped
        var idx = segIndex
        while (idx < route.size - 1) {
            val nextPt = route[idx + 1]
            val segLen = distanceMeters(curr, nextPt)
            val brng = bearingDegrees(curr, nextPt)
            if (segLen >= remaining) {
                val frac = if (segLen > 1e-3) remaining / segLen else 0.0
                val p = LatLon(curr.lat + (nextPt.lat - curr.lat) * frac, curr.lon + (nextPt.lon - curr.lon) * frac)
                return Pair(p, brng)
            }
            remaining -= segLen
            curr = nextPt
            idx++
        }
        val lastBrng = bearingDegrees(route[route.size - 2], route[route.size - 1])
        return Pair(route.last(), lastBrng)
    }

    fun formatTurnDistance(meters: Double): String {
        val m = meters.coerceAtLeast(0.0)
        return when {
            m < 15.0 -> "Re ngay"
            m < 100.0 -> "${(m / 5.0).roundToInt() * 5} m"
            m < 1000.0 -> "${(m / 10.0).roundToInt() * 10} m"
            else -> String.format(Locale.US, "%.1f km", m / 1000.0)
        }
    }

    fun formatTotalKm(meters: Double): String {
        val m = meters.coerceAtLeast(0.0)
        return if (m < 1000.0) {
            "${(m / 10.0).roundToInt() * 10} m"
        } else {
            String.format(Locale.US, "%.1f km", m / 1000.0)
        }
    }

    fun formatDurationShort(sec: Double): String {
        val mins = (sec / 60.0).roundToInt().coerceAtLeast(1)
        return if (mins < 60) {
            "$mins phut"
        } else {
            val h = mins / 60
            val m = mins % 60
            if (m == 0) "${h}g" else "${h}g${m}p"
        }
    }

    fun formatDurationCompact(sec: Double): String {
        val mins = (sec / 60.0).roundToInt().coerceAtLeast(1)
        return if (mins < 60) "${mins}p" else "${mins / 60}g${mins % 60}p"
    }

    fun normalizeRoadName(input: String): String {
        val normalized = Normalizer.normalize(input, Normalizer.Form.NFD)
        return normalized
            .replace(Regex("\\p{InCombiningDiacriticalMarks}+"), "")
            .replace('đ', 'd')
            .replace('Đ', 'D')
            .lowercase(Locale.US)
            .replace(Regex("^(duong|pho|ngo|hem|dai lo|quoc lo)\\s+"), "")
            .trim()
    }

    fun shortenStreetForHud(input: String): String {
        val t = input.trim()
        if (t.equals("Duong phia truoc", ignoreCase = true) || t.equals("Đường phía trước", ignoreCase = true)) {
            return "Di thang"
        }
        return t.replace(Regex("^(Đường|Duong|Phố|Pho)\\s+", RegexOption.IGNORE_CASE), "")
            .ifEmpty { t }
    }
}
