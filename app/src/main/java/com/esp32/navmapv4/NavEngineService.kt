package com.esp32.navmapv4

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.Canvas
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt

class NavEngineService : Service() {

    companion object {
        const val ACTION_START = "com.esp32.navmapv4.START"
        const val ACTION_STOP = "com.esp32.navmapv4.STOP"
        const val ACTION_STATUS = "com.esp32.navmapv4.STATUS"
        const val ACTION_POSE = "com.esp32.navmapv4.POSE"
        const val ACTION_ARRIVED = "com.esp32.navmapv4.ARRIVED"

        const val EXTRA_IP = "ip"
        const val EXTRA_PORT = "port"
        const val EXTRA_DEMO = "demo"
        const val EXTRA_STATUS_MSG = "status_msg"

        const val EXTRA_LAT = "lat"
        const val EXTRA_LON = "lon"
        const val EXTRA_BEARING = "bearing"
        const val EXTRA_SEG_IDX = "seg_idx"
        const val EXTRA_SNAP_LAT = "snap_lat"
        const val EXTRA_SNAP_LON = "snap_lon"
        const val EXTRA_ARRIVED = "arrived"
        const val EXTRA_DEST_LABEL = "dest_label"

        private const val CHANNEL_ID = "esp32_navmap_v4_ch"
        private const val NOTIF_ID = 4001
        private const val MAX_JPEG_BYTES = 14000

        @Volatile var isRunning = false
        @Volatile var lastStatus = "San sang"
        @Volatile var livePos: LatLon? = null
        @Volatile var liveBearing: Float = 0f
        @Volatile var liveSegIdx: Int = -1
        @Volatile var liveSnapped: LatLon? = null
        @Volatile var liveArrived: Boolean = false
    }

    private var locationManager: LocationManager? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var tileCache: TileCacheManager? = null
    private var workerThread: Thread? = null

    private val running = AtomicBoolean(false)
    private val rerouting = AtomicBoolean(false)

    private var targetIp = "10.13.150.33"
    private var targetPort = 5050
    private var demoMode = false

    @Volatile private var currentGpsPos: LatLon? = null
    @Volatile private var currentBearing: Float = 0f
    @Volatile private var currentSpeedMps: Float = 0f
    @Volatile private var gpsLocked: Boolean = false
    @Volatile private var activeRoute: RouteData? = null
    @Volatile private var lastRerouteMs: Long = 0L

    private val locationListener = object : LocationListener {
        override fun onLocationChanged(location: Location) {
            val pos = LatLon(location.latitude, location.longitude)
            val prev = currentGpsPos
            currentGpsPos = pos
            gpsLocked = location.provider == LocationManager.GPS_PROVIDER || location.accuracy <= 35f

            val spd = if (location.hasSpeed()) location.speed else 0f
            currentSpeedMps = if (spd < 0.7f) 0f else spd

            // Khoa goc xoay khi dung den do (< 4 km/h ~ 1.1 m/s) de ban do khong quay vong vong
            if (spd >= 1.1f) {
                val targetBrng = if (location.hasBearing()) {
                    location.bearing
                } else if (prev != null && GeoMath.distanceMeters(prev, pos) > 3.0) {
                    GeoMath.bearingDegrees(prev, pos)
                } else {
                    currentBearing
                }
                currentBearing = GeoMath.smoothBearing(currentBearing, targetBrng, 0.4f)
            }
        }

        @Suppress("OVERRIDE_DEPRECATION")
        override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
        override fun onProviderEnabled(provider: String) {}
        override fun onProviderDisabled(provider: String) {}
    }

    override fun onBind(intent: Intent?): IBinder? = null

    @SuppressLint("MissingPermission", "WakelockTimeout")
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopNav()
            stopSelf()
            return START_NOT_STICKY
        }
        if (intent?.action != ACTION_START) {
            stopSelf()
            return START_NOT_STICKY
        }

        targetIp = intent.getStringExtra(EXTRA_IP) ?: "10.13.150.33"
        targetPort = intent.getIntExtra(EXTRA_PORT, 5050)
        demoMode = intent.getBooleanExtra(EXTRA_DEMO, false)

        val hasFine = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val hasCoarse = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        if (!hasFine && !hasCoarse) {
            broadcastStatus("Loi: Chua cap quyen Vi tri (GPS)!")
            stopSelf()
            return START_NOT_STICKY
        }

        stopNav()
        createNotificationChannel()
        val notif = buildNotification(if (demoMode) "Mo phong tuyen -> $targetIp" else "Dan duong ngam -> $targetIp")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION)
        } else {
            startForeground(NOTIF_ID, notif)
        }

        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ESP32NavMapV4::NavLock").apply {
            acquire(4 * 60 * 60 * 1000L)
        }

        tileCache = TileCacheManager(cacheDir) {
            // Moi khi co tile moi tai xong -> kich hoat ve lai ngay de man ESP32 len map tuc thi
            NavLiveConfig.notifyChanged()
        }
        activeRoute = RouteSession.selectedRoute()
        gpsLocked = false
        liveArrived = false
        NavLiveConfig.demoPaused = false

        if (!demoMode) {
            startGpsUpdates()
        } else if (activeRoute == null) {
            Thread {
                val s = LatLon(21.0412, 105.7418)
                val d = LatLon(21.0313, 105.7826)
                val fetched = RoutingClient.fetchOsrmRoutes(s, d, "Cau Giay (Demo)")
                if (fetched.isNotEmpty()) {
                    activeRoute = fetched[0]
                    RouteSession.roadMeta = RoutingClient.fetchOverpassRoadMeta(fetched[0])
                    NavLiveConfig.notifyChanged()
                }
            }.start()
        }

        val r = activeRoute
        if (r != null && RouteSession.roadMeta.speedLimits.isEmpty() && RouteSession.roadMeta.cameras.isEmpty()) {
            Thread {
                RouteSession.roadMeta = RoutingClient.fetchOverpassRoadMeta(r)
            }.start()
        }

        startMainLoop()
        isRunning = true
        return START_NOT_STICKY
    }

    @SuppressLint("MissingPermission")
    private fun startGpsUpdates() {
        val lm = getSystemService(Context.LOCATION_SERVICE) as LocationManager
        locationManager = lm

        val lastGps = try { lm.getLastKnownLocation(LocationManager.GPS_PROVIDER) } catch (_: Exception) { null }
        val lastNet = try { lm.getLastKnownLocation(LocationManager.NETWORK_PROVIDER) } catch (_: Exception) { null }
        val bestLast = lastGps ?: lastNet
        if (bestLast != null) {
            currentGpsPos = LatLon(bestLast.latitude, bestLast.longitude)
        }

        try {
            if (lm.isProviderEnabled(LocationManager.GPS_PROVIDER)) {
                lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 500L, 0f, locationListener, Looper.getMainLooper())
            }
        } catch (_: Exception) {}

        try {
            if (lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER)) {
                lm.requestLocationUpdates(LocationManager.NETWORK_PROVIDER, 2000L, 5f, locationListener, Looper.getMainLooper())
            }
        } catch (_: Exception) {}
    }

    private fun triggerAutoReroute(curr: LatLon, oldRoute: RouteData) {
        val now = System.currentTimeMillis()
        if (now - lastRerouteMs < 12000L) return
        if (!rerouting.compareAndSet(false, true)) return

        lastRerouteMs = now
        Thread {
            try {
                broadcastStatus("Lech tuyen -> Tinh lai duong...")
                val routes = RoutingClient.fetchOsrmRoutes(curr, oldRoute.dest, oldRoute.destLabel, emptyList())
                if (routes.isNotEmpty()) {
                    activeRoute = routes[0]
                    RouteSession.roadMeta = RoutingClient.fetchOverpassRoadMeta(routes[0])
                    NavLiveConfig.notifyChanged()
                }
            } finally {
                rerouting.set(false)
            }
        }.start()
    }

    private fun startMainLoop() {
        running.set(true)
        workerThread = Thread {
            val renderer = NavRenderer(tileCache!!)
            val outBmp = Bitmap.createBitmap(NavRenderer.W, NavRenderer.H, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(outBmp)
            val baos = ByteArrayOutputStream(14336)
            val header = ByteArray(4)

            var socket: Socket? = null
            var out: OutputStream? = null
            var lastConnectTryMs = 0L

            var demoSegIdx = 0
            var demoSubFrac = 0.0
            var demoInitDone = false
            var lastSegIdx = -1
            var hasEnteredRoute = false
            var hasArrived = false
            var arrivalNotified = false
            var smoothMapBearing = 0f
            var bearingInitialized = false

            var lastTickMs = 0L
            var lastCfgVer = -1
            var sentFrames = 0
            var statMs = System.currentTimeMillis()

            while (running.get()) {
                val loopStart = System.currentTimeMillis()
                try {
                    val cfgVer = NavLiveConfig.version.get()
                    val cfgChanged = (cfgVer != lastCfgVer)

                    val isSlowOrPaused = hasArrived ||
                        (demoMode && NavLiveConfig.demoPaused) ||
                        (!demoMode && (currentSpeedMps * 3.6f) < 2f)
                    val targetIntervalMs = if (isSlowOrPaused) 1500L else 420L

                    // Neu nguoi dung vua keo thanh Zoom hoac doi che do ban do -> ve lai NGAY (< 60ms)
                    if (!cfgChanged && (loopStart - lastTickMs) < targetIntervalMs) {
                        Thread.sleep(60)
                        continue
                    }

                    val advanceDemo = demoMode && !cfgChanged || (demoMode && (loopStart - lastTickMs) >= targetIntervalMs)
                    lastTickMs = loopStart
                    lastCfgVer = cfgVer

                    val route = activeRoute

                    // 1. Cap nhat vi tri mo phong (KHONG quay lai diem dau khi da den noi!)
                    if (demoMode && route != null && route.points.size >= 2) {
                        if (!demoInitDone) {
                            currentGpsPos = route.points[0]
                            currentBearing = GeoMath.bearingDegrees(route.points[0], route.points[1])
                            smoothMapBearing = currentBearing
                            bearingInitialized = true
                            gpsLocked = true
                            demoInitDone = true
                            hasEnteredRoute = true
                        }
                        if (advanceDemo && !NavLiveConfig.demoPaused && !hasArrived) {
                            val mult = NavLiveConfig.demoSpeedMult.coerceIn(1f, 4f)
                            val stepM = 4.0 * mult // 1x ~34km/h, 2x ~68km/h, 4x ~136km/h
                            val a = route.points[demoSegIdx]
                            val b = route.points[demoSegIdx + 1]
                            val segLen = GeoMath.distanceMeters(a, b).coerceAtLeast(1.0)
                            demoSubFrac += stepM / segLen
                            while (demoSubFrac >= 1.0 && demoSegIdx < route.points.size - 2) {
                                demoSubFrac -= 1.0
                                demoSegIdx++
                            }
                            if (demoSegIdx >= route.points.size - 2 && demoSubFrac >= 1.0) {
                                // DA DEN DICH -> Dung tai dich, KHONG quay ve 0!
                                demoSegIdx = route.points.size - 2
                                demoSubFrac = 1.0
                                hasArrived = true
                                currentGpsPos = route.points.last()
                                currentSpeedMps = 0f
                            } else {
                                val pa = route.points[demoSegIdx]
                                val pb = route.points[demoSegIdx + 1]
                                val f = demoSubFrac.coerceIn(0.0, 1.0)
                                currentGpsPos = LatLon(pa.lat + (pb.lat - pa.lat) * f, pa.lon + (pb.lon - pa.lon) * f)
                                currentBearing = GeoMath.bearingDegrees(pa, pb)
                                currentSpeedMps = 9.0f * mult
                            }
                            gpsLocked = true
                        } else if (NavLiveConfig.demoPaused || hasArrived) {
                            currentSpeedMps = 0f
                        }
                    }

                    val rawPos = currentGpsPos ?: route?.points?.firstOrNull() ?: LatLon(21.0412, 105.7418)
                    val speedMps = if (hasArrived) 0f else currentSpeedMps
                    val speedKmh = (speedMps * 3.6f).roundToInt()

                    var displayPos = rawPos
                    var targetBearing = currentBearing
                    var turnDistText = "--"
                    var streetText = if (gpsLocked) "Dang theo doi GPS" else "Dang bat song GPS..."
                    var maneuverKey = "straight"
                    var etaSummary = ""
                    var turnAlertActive = false
                    var snappedForRender: LatLon? = null
                    var passedSegForRender = -1

                    val leadMeters = if (hasArrived || (demoMode && NavLiveConfig.demoPaused)) {
                        0.0
                    } else {
                        (speedMps * NavLiveConfig.leadSec).toDouble().coerceIn(0.0, 28.0)
                    }

                    if (route != null && route.points.size >= 2) {
                        if (hasArrived) {
                            displayPos = route.points.last()
                            snappedForRender = route.points.last()
                            passedSegForRender = route.points.lastIndex - 1
                            streetText = route.destLabel
                            etaSummary = "Den noi"
                        } else {
                            val snap = GeoMath.snapToRouteForward(rawPos, route.points, lastSegIdx)
                            if (snap.distToRouteM <= 42.0) {
                                hasEnteredRoute = true
                                lastSegIdx = snap.segIndex
                                snappedForRender = snap.snapped
                                passedSegForRender = snap.segIndex

                                val remToDestM = GeoMath.distanceAlongRoute(snap.snapped, snap.segIndex, route.points, route.points.lastIndex)
                                val directToDestM = GeoMath.distanceMeters(rawPos, route.dest)

                                // Kiem tra da den noi o che do GPS that
                                if (!demoMode && hasEnteredRoute && (remToDestM <= 20.0 || directToDestM <= 20.0)) {
                                    hasArrived = true
                                    displayPos = route.points.last()
                                    snappedForRender = route.points.last()
                                    passedSegForRender = route.points.lastIndex - 1
                                    streetText = route.destLabel
                                    etaSummary = "Den noi"
                                } else {
                                    val (advPos, advBrng) = GeoMath.advanceAlongRoute(snap.snapped, snap.segIndex, route.points, leadMeters)
                                    displayPos = advPos
                                    if (demoMode || speedMps >= 1.1f) {
                                        targetBearing = advBrng
                                    }

                                    val frac = if (route.totalDistanceM > 10.0) (remToDestM / route.totalDistanceM).coerceIn(0.0, 1.0) else 0.0
                                    val remDurSec = route.totalDurationSec * frac
                                    etaSummary = "${GeoMath.formatDurationCompact(remDurSec)} · ${GeoMath.formatTotalKm(remToDestM)}"

                                    val nextStep = route.steps.firstOrNull { it.routePointIndex > snap.segIndex } ?: route.steps.lastOrNull()
                                    if (nextStep != null) {
                                        val rawDist = GeoMath.distanceAlongRoute(snap.snapped, snap.segIndex, route.points, nextStep.routePointIndex)
                                        val compensatedDist = (rawDist - leadMeters - 8.0).coerceAtLeast(0.0)
                                        turnDistText = GeoMath.formatTurnDistance(compensatedDist)
                                        streetText = nextStep.streetName
                                        maneuverKey = if (nextStep.type == "arrive") "arrive"
                                        else if (nextStep.type == "roundabout" || nextStep.type == "rotary") "roundabout"
                                        else nextStep.modifier
                                        turnAlertActive = (compensatedDist <= 60.0 && maneuverKey != "straight")
                                    }
                                }
                            } else {
                                if (!demoMode && lastSegIdx == -1 && speedMps < 1.5f) {
                                    displayPos = rawPos
                                    val distToStart = GeoMath.distanceMeters(rawPos, route.points.first())
                                    turnDistText = GeoMath.formatTotalKm(distToStart)
                                    streetText = "Toi diem bat dau"
                                    etaSummary = "${GeoMath.formatDurationCompact(route.totalDurationSec)} · ${GeoMath.formatTotalKm(route.totalDistanceM)}"
                                } else {
                                    displayPos = GeoMath.offsetPoint(rawPos, leadMeters, currentBearing)
                                    turnDistText = "Tinh lai"
                                    streetText = "Dang bam tuyen moi..."
                                    if (!demoMode) triggerAutoReroute(rawPos, route)
                                }
                            }
                        }
                    } else {
                        displayPos = GeoMath.offsetPoint(rawPos, leadMeters, currentBearing)
                    }

                    // Lam muot goc xoay (EMA) va khoa goc khi dung yen
                    if (!bearingInitialized) {
                        smoothMapBearing = targetBearing
                        bearingInitialized = true
                    } else if (!hasArrived && (demoMode && !NavLiveConfig.demoPaused || speedMps >= 1.1f)) {
                        smoothMapBearing = GeoMath.smoothBearing(smoothMapBearing, targetBearing, 0.35f)
                    }

                    // Thong bao 1 lan duy nhat ngay khi vua den dich
                    if (hasArrived && !arrivalNotified) {
                        arrivalNotified = true
                        val destName = route?.destLabel ?: "Diem den"
                        broadcastArrived(destName)
                        broadcastStatus("DA DEN NOI: $destName!")
                        updateNotification("Da den noi: $destName")
                    }

                    // 2. Dong bo cham xanh + doan da di (xam) len ban do tren dien thoai
                    livePos = displayPos
                    liveBearing = smoothMapBearing
                    liveSegIdx = passedSegForRender
                    liveSnapped = snappedForRender
                    liveArrived = hasArrived
                    broadcastPose(displayPos, smoothMapBearing, passedSegForRender, snappedForRender, hasArrived)

                    // 3. Ket noi ESP32 khong lam treo vong lap
                    if (socket == null || socket.isClosed || !socket.isConnected) {
                        val nowConn = System.currentTimeMillis()
                        if (nowConn - lastConnectTryMs >= 2500L) {
                            lastConnectTryMs = nowConn
                            try {
                                val s = Socket()
                                s.tcpNoDelay = true
                                s.connect(InetSocketAddress(targetIp, targetPort), 1200)
                                socket = s
                                out = s.getOutputStream()
                                if (!hasArrived) broadcastStatus("Da noi ESP32 ($targetIp)")
                            } catch (_: Exception) {
                                try { socket?.close() } catch (_: Exception) {}
                                socket = null
                                out = null
                                if (!hasArrived) {
                                    val tag = if (demoMode) "Mo phong (Chua noi ESP32)" else "Mat noi ESP32 ($targetIp)"
                                    broadcastStatus("$tag | $etaSummary")
                                }
                            }
                        }
                    }

                    // 4. Ve 160x128 va day JPEG sang ESP32
                    if (out != null) {
                        val meta = RouteSession.roadMeta
                        val speedLimit = findNearestSpeedLimit(displayPos, streetText, meta.speedLimits)
                        val camDist = findNearestCameraDist(displayPos, meta.cameras)

                        renderer.render(
                            canvas = canvas,
                            centerPos = displayPos,
                            bearingDeg = smoothMapBearing,
                            route = route,
                            passedSegIndex = passedSegForRender,
                            snappedOnRoute = snappedForRender,
                            zoomFloat = NavLiveConfig.zoomFloat,
                            mapStyle = NavLiveConfig.mapStyle,
                            turnDistText = turnDistText,
                            streetText = streetText,
                            maneuverKey = maneuverKey,
                            etaSummaryText = etaSummary,
                            gpsLocked = gpsLocked,
                            speedKmh = speedKmh,
                            speedLimitKmh = speedLimit,
                            cameraDistMeters = camDist,
                            turnAlertActive = turnAlertActive,
                            hasArrived = hasArrived
                        )

                        val jpegData = compressWithinLimit(outBmp, baos, 86)
                        if (jpegData.size in 4..MAX_JPEG_BYTES) {
                            val len = jpegData.size
                            header[0] = 0xAA.toByte()
                            header[1] = 0x55.toByte()
                            header[2] = (len and 0xFF).toByte()
                            header[3] = ((len ushr 8) and 0xFF).toByte()

                            try {
                                out!!.write(header)
                                out.write(jpegData)
                                out.flush()
                                sentFrames++

                                val now = System.currentTimeMillis()
                                if (!hasArrived && now - statMs >= 3000L) {
                                    val fps = sentFrames * 1000f / (now - statMs)
                                    val modeTag = if (demoMode) {
                                        if (NavLiveConfig.demoPaused) "Tam dung" else "Demo ${NavLiveConfig.demoSpeedMult.toInt()}x"
                                    } else {
                                        "${speedKmh}km/h"
                                    }
                                    broadcastStatus(
                                        String.format(
                                            Locale.US,
                                            "ESP32 %.1f FPS | Z%.1f | %s | %s",
                                            fps, NavLiveConfig.zoomFloat, modeTag,
                                            etaSummary.ifEmpty { if (gpsLocked) "GPS OK" else "Cho GPS" }
                                        )
                                    )
                                    sentFrames = 0
                                    statMs = now
                                }
                            } catch (_: Exception) {
                                try { socket?.close() } catch (_: Exception) {}
                                socket = null
                                out = null
                                if (!hasArrived) broadcastStatus("Mat noi ESP32 ($targetIp). Thu lai...")
                            }
                        }
                    }
                } catch (_: InterruptedException) {
                    break
                } catch (_: Exception) {
                    try { Thread.sleep(200) } catch (_: InterruptedException) { break }
                }
            }

            try { socket?.close() } catch (_: Exception) {}
            outBmp.recycle()
        }.apply {
            name = "NavEngineV4Loop"
            start()
        }
    }

    private fun findNearestSpeedLimit(pos: LatLon, streetName: String, limits: List<SpeedLimitHint>): Int? {
        if (limits.isEmpty()) return null
        val normStreet = GeoMath.normalizeRoadName(streetName)
        var bestD = Double.MAX_VALUE
        var bestSpd: Int? = null
        for (h in limits) {
            val d = GeoMath.distanceMeters(pos, h.loc)
            val bonus = if (normStreet.isNotEmpty() && h.roadNameNorm == normStreet) 0.4 else 1.0
            val score = d * bonus
            if (d <= 280.0 && score < bestD) {
                bestD = score
                bestSpd = h.maxSpeedKmh
            }
        }
        return bestSpd
    }

    private fun findNearestCameraDist(pos: LatLon, cameras: List<SpeedCameraHint>): Int? {
        if (cameras.isEmpty()) return null
        var best = Double.MAX_VALUE
        for (c in cameras) {
            val d = GeoMath.distanceMeters(pos, c.loc)
            if (d < best) best = d
        }
        return if (best <= 600.0) ((best / 10.0).roundToInt() * 10).coerceAtLeast(10) else null
    }

    private fun compressWithinLimit(bmp: Bitmap, baos: ByteArrayOutputStream, startQ: Int): ByteArray {
        var q = startQ
        while (q >= 36) {
            baos.reset()
            bmp.compress(Bitmap.CompressFormat.JPEG, q, baos)
            if (baos.size() <= MAX_JPEG_BYTES) return baos.toByteArray()
            q -= 8
        }
        return baos.toByteArray()
    }

    private fun stopNav() {
        running.set(false)
        isRunning = false
        livePos = null
        liveSnapped = null
        liveSegIdx = -1
        liveArrived = false
        workerThread?.interrupt()
        workerThread = null
        try { locationManager?.removeUpdates(locationListener) } catch (_: Exception) {}
        locationManager = null
        tileCache?.shutdown()
        tileCache = null
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (_: Exception) {}
        wakeLock = null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
    }

    override fun onDestroy() {
        stopNav()
        super.onDestroy()
    }

    private fun broadcastStatus(msg: String) {
        lastStatus = msg
        val i = Intent(ACTION_STATUS).apply {
            setPackage(packageName)
            putExtra(EXTRA_STATUS_MSG, msg)
        }
        sendBroadcast(i)
    }

    private fun broadcastArrived(destLabel: String) {
        val i = Intent(ACTION_ARRIVED).apply {
            setPackage(packageName)
            putExtra(EXTRA_DEST_LABEL, destLabel)
        }
        sendBroadcast(i)
    }

    private fun broadcastPose(
        pos: LatLon,
        bearingDeg: Float,
        segIdx: Int,
        snapped: LatLon?,
        arrived: Boolean
    ) {
        val i = Intent(ACTION_POSE).apply {
            setPackage(packageName)
            putExtra(EXTRA_LAT, pos.lat)
            putExtra(EXTRA_LON, pos.lon)
            putExtra(EXTRA_BEARING, bearingDeg)
            putExtra(EXTRA_SEG_IDX, segIdx)
            if (snapped != null) {
                putExtra(EXTRA_SNAP_LAT, snapped.lat)
                putExtra(EXTRA_SNAP_LON, snapped.lon)
            }
            putExtra(EXTRA_ARRIVED, arrived)
        }
        sendBroadcast(i)
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val ch = NotificationChannel(CHANNEL_ID, "ESP32 NavMap V4", NotificationManager.IMPORTANCE_LOW)
            nm.createNotificationChannel(ch)
        }
    }

    private fun updateNotification(text: String) {
        try {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.notify(NOTIF_ID, buildNotification(text))
        } catch (_: Exception) {}
    }

    private fun buildNotification(text: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stopIntent = PendingIntent.getService(
            this, 1, Intent(this, NavEngineService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("ESP32 NavMap V4")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_dialog_map)
            .setContentIntent(openIntent)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Dung", stopIntent)
            .setOngoing(true)
            .build()
    }
}
