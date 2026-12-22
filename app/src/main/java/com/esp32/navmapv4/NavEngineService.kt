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
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.Canvas
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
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
        private const val MAX_JPEG_BYTES = 12000

        @Volatile var isRunning = false
        @Volatile var isUiVisible = false
        @Volatile var lastStatus = "San sang"
        @Volatile var livePos: LatLon? = null
        @Volatile var liveBearing: Float = 0f
        @Volatile var liveSegIdx: Int = -1
        @Volatile var liveSnapped: LatLon? = null
        @Volatile var liveArrived: Boolean = false
    }

    private var locationManager: LocationManager? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var renderThread: Thread? = null
    private var tcpThread: Thread? = null

    private val running = AtomicBoolean(false)
    private val rerouting = AtomicBoolean(false)

    // Latest-Frame-Wins mailbox giua luong Ve va luong Gui TCP (khong bao gio un u frame cu!)
    private val latestFrameRef = AtomicReference<ByteArray?>(null)
    private val sendLock = Object()
    @Volatile private var tcpConnected = false
    @Volatile private var sentFramesCounter = 0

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

        SharedTileStore.init(this)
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
                    SharedTileStore.prefetchRouteTiles(fetched[0].points, 17, NavLiveConfig.mapStyle)
                    NavLiveConfig.notifyChanged()
                }
            }.start()
        }

        val r = activeRoute
        if (r != null) {
            SharedTileStore.prefetchRouteTiles(r.points, NavLiveConfig.zoomFloat.toInt(), NavLiveConfig.mapStyle)
            if (RouteSession.roadMeta.speedLimits.isEmpty() && RouteSession.roadMeta.cameras.isEmpty()) {
                Thread {
                    RouteSession.roadMeta = RoutingClient.fetchOverpassRoadMeta(r)
                }.start()
            }
        }

        running.set(true)
        startTcpSenderThread()
        startRenderThread()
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
                lm.requestLocationUpdates(LocationManager.NETWORK_PROVIDER, 2500L, 5f, locationListener, Looper.getMainLooper())
            }
        } catch (_: Exception) {}
    }

    private fun triggerAutoReroute(curr: LatLon, oldRoute: RouteData) {
        val now = SystemClock.elapsedRealtime()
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
                    SharedTileStore.prefetchRouteTiles(routes[0].points, 17, NavLiveConfig.mapStyle)
                    NavLiveConfig.notifyChanged()
                }
            } finally {
                rerouting.set(false)
            }
        }.start()
    }

    // ============== LUONG RIENG CHI LO GUI TCP (KHONG BAO GIO CHAN LUONG DAN DUONG) ==============
    private fun startTcpSenderThread() {
        tcpThread = Thread {
            var socket: Socket? = null
            var out: OutputStream? = null
            val header = ByteArray(4)
            var lastConnectTryMs = 0L

            while (running.get()) {
                try {
                    var frame = latestFrameRef.getAndSet(null)
                    if (frame == null) {
                        synchronized(sendLock) {
                            frame = latestFrameRef.getAndSet(null)
                            if (frame == null && running.get()) {
                                sendLock.wait(500)
                            }
                        }
                        frame = frame ?: latestFrameRef.getAndSet(null)
                    }
                    if (!running.get()) break

                    if (socket == null || socket.isClosed || !socket.isConnected) {
                        tcpConnected = false
                        val now = SystemClock.elapsedRealtime()
                        if (now - lastConnectTryMs < 2000L) {
                            Thread.sleep(150)
                            continue
                        }
                        lastConnectTryMs = now
                        try {
                            val s = Socket()
                            s.tcpNoDelay = true
                            s.soTimeout = 1500
                            s.connect(InetSocketAddress(targetIp, targetPort), 1200)
                            socket = s
                            out = s.getOutputStream()
                            tcpConnected = true
                            if (!liveArrived) broadcastStatus("Da noi ESP32 ($targetIp)")
                        } catch (_: Exception) {
                            try { socket?.close() } catch (_: Exception) {}
                            socket = null
                            out = null
                            tcpConnected = false
                            continue
                        }
                    }

                    val data = frame ?: continue
                    if (data.size !in 4..MAX_JPEG_BYTES) continue

                    val len = data.size
                    header[0] = 0xAA.toByte()
                    header[1] = 0x55.toByte()
                    header[2] = (len and 0xFF).toByte()
                    header[3] = ((len ushr 8) and 0xFF).toByte()

                    out!!.write(header)
                    out.write(data)
                    out.flush()
                    sentFramesCounter++
                } catch (_: InterruptedException) {
                    break
                } catch (_: Exception) {
                    try { socket?.close() } catch (_: Exception) {}
                    socket = null
                    out = null
                    tcpConnected = false
                    if (!liveArrived) broadcastStatus("Mat noi ESP32 ($targetIp). Dang noi lai...")
                    try { Thread.sleep(300) } catch (_: InterruptedException) { break }
                }
            }

            tcpConnected = false
            try { socket?.close() } catch (_: Exception) {}
        }.apply {
            name = "Esp32TcpSender"
            start()
        }
    }

    // ============== LUONG VE & GPS (DONG HO MONOTONIC DOC LAP, CHONG NONG PIN) ==============
    private fun startRenderThread() {
        renderThread = Thread {
            val renderer = NavRenderer()
            // RGB_565: giam 50% RAM va bang thong ve, khop 1:1 voi man ST7735 16-bit
            val outBmp = Bitmap.createBitmap(NavRenderer.W, NavRenderer.H, Bitmap.Config.RGB_565)
            val canvas = Canvas(outBmp)
            val baos = ByteArrayOutputStream(12288)

            var demoSegIdx = 0
            var demoSubFrac = 0.0
            var demoInitDone = false
            var lastSegIdx = -1
            var hasEnteredRoute = false
            var hasArrived = false
            var arrivalNotified = false
            var smoothMapBearing = 0f
            var bearingInitialized = false

            var lastRenderMs = 0L
            var lastDemoStepMs = SystemClock.elapsedRealtime()
            var lastCfgVer = -1
            var lastHealthCheckMs = 0L
            var batteryTempC = 32.0f
            var batteryPct = 100
            var thermalThrottle = false

            var statMs = SystemClock.elapsedRealtime()
            var lastSentCount = 0

            while (running.get()) {
                val nowMs = SystemClock.elapsedRealtime()
                try {
                    // 1. Bao ve nhiet do & pin Samsung A04 moi 10 giay
                    if (nowMs - lastHealthCheckMs >= 10000L) {
                        lastHealthCheckMs = nowMs
                        val (tC, pct) = readBatteryHealth()
                        batteryTempC = tC
                        batteryPct = pct
                        if (tC >= 42.0f) thermalThrottle = true
                        else if (tC <= 39.5f) thermalThrottle = false
                    }

                    val cfgVer = NavLiveConfig.version.get()
                    val cfgChanged = (cfgVer != lastCfgVer)

                    val isSlowOrPaused = hasArrived ||
                        (demoMode && NavLiveConfig.demoPaused) ||
                        (!demoMode && (currentSpeedMps * 3.6f) < 2.5f)
                    val isSat = (NavLiveConfig.mapStyle == NavLiveConfig.STYLE_SATELLITE)

                    // Nhip gui an toan: luon <= 2000ms de ESP32 khong bao mat tin hieu (nguong 4.5s)
                    val targetIntervalMs = when {
                        isSlowOrPaused -> 1800L
                        thermalThrottle -> 1000L
                        isSat -> 650L
                        else -> 400L // 2.5 FPS muot ma, nhe CPU & mat pin
                    }

                    // Debounce keo thanh Zoom (toi thieu 140ms/khung -> muot mat ma khong nghen ESP32)
                    val sinceLastRender = nowMs - lastRenderMs
                    if (cfgChanged) {
                        if (sinceLastRender < 140L) {
                            Thread.sleep(35)
                            continue
                        }
                    } else if (sinceLastRender < targetIntervalMs) {
                        Thread.sleep(50)
                        continue
                    }

                    lastRenderMs = nowMs
                    lastCfgVer = cfgVer

                    val route = activeRoute

                    // 2. Cap nhat mo phong theo dt thuc te (KHONG bi dung do khi doi Zoom hay tai Tile!)
                    if (demoMode && route != null && route.points.size >= 2) {
                        if (!demoInitDone) {
                            currentGpsPos = route.points[0]
                            currentBearing = GeoMath.bearingDegrees(route.points[0], route.points[1])
                            smoothMapBearing = currentBearing
                            bearingInitialized = true
                            gpsLocked = true
                            demoInitDone = true
                            hasEnteredRoute = true
                            lastDemoStepMs = nowMs
                        }
                        val dtSec = ((nowMs - lastDemoStepMs) / 1000.0).coerceIn(0.0, 1.5)
                        lastDemoStepMs = nowMs

                        if (!NavLiveConfig.demoPaused && !hasArrived && dtSec > 0.01) {
                            val mult = NavLiveConfig.demoSpeedMult.coerceIn(1f, 4f)
                            val speedMpsSim = 9.0 * mult // 1x = 32.4 km/h
                            val stepM = speedMpsSim * dtSec
                            val a = route.points[demoSegIdx]
                            val b = route.points[demoSegIdx + 1]
                            val segLen = GeoMath.distanceMeters(a, b).coerceAtLeast(1.0)
                            demoSubFrac += stepM / segLen
                            while (demoSubFrac >= 1.0 && demoSegIdx < route.points.size - 2) {
                                demoSubFrac -= 1.0
                                demoSegIdx++
                            }
                            if (demoSegIdx >= route.points.size - 2 && demoSubFrac >= 1.0) {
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
                                currentSpeedMps = speedMpsSim.toFloat()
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

                    if (!bearingInitialized) {
                        smoothMapBearing = targetBearing
                        bearingInitialized = true
                    } else if (!hasArrived && ((demoMode && !NavLiveConfig.demoPaused) || speedMps >= 1.1f)) {
                        smoothMapBearing = GeoMath.smoothBearing(smoothMapBearing, targetBearing, 0.35f)
                    }

                    if (hasArrived && !arrivalNotified) {
                        arrivalNotified = true
                        val destName = route?.destLabel ?: "Diem den"
                        broadcastArrived(destName)
                        broadcastStatus("DA DEN NOI: $destName!")
                        updateNotification("Da den noi: $destName")
                    }

                    livePos = displayPos
                    liveBearing = smoothMapBearing
                    liveSegIdx = passedSegForRender
                    liveSnapped = snappedForRender
                    liveArrived = hasArrived

                    // Chi gui cap nhat UI khi man hinh app dang mo (tat man hinh -> 0 tai UI, mat may!)
                    if (isUiVisible) {
                        broadcastPose(displayPos, smoothMapBearing, passedSegForRender, snappedForRender, hasArrived)
                    }

                    // 3. Ve khung 160x128 va nen JPEG 1 luot -> day vao hop thu Latest-Frame-Wins
                    if (tcpConnected) {
                        val meta = RouteSession.roadMeta
                        val speedLimit = findNearestSpeedLimit(displayPos, streetText, meta.speedLimits)
                        val camDist = findNearestCameraDist(displayPos, meta.cameras)
                        val healthBadge = when {
                            thermalThrottle -> "${batteryTempC.roundToInt()}C"
                            batteryPct <= 15 -> "${batteryPct}%"
                            else -> ""
                        }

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
                            hasArrived = hasArrived,
                            healthBadge = healthBadge
                        )

                        val initQ = when {
                            isSat -> 58
                            thermalThrottle -> 64
                            else -> 76
                        }
                        val jpegData = compressWithinLimit(outBmp, baos, initQ)
                        latestFrameRef.set(jpegData)
                        synchronized(sendLock) {
                            sendLock.notify()
                        }
                    }

                    if (!hasArrived && nowMs - statMs >= 3000L) {
                        val curSent = sentFramesCounter
                        val fps = (curSent - lastSentCount) * 1000f / (nowMs - statMs)
                        lastSentCount = curSent
                        statMs = nowMs

                        if (isUiVisible) {
                            val thermTag = if (thermalThrottle) " | HA NHIET ${batteryTempC.roundToInt()}C" else " | ${batteryTempC.roundToInt()}C"
                            val linkTag = if (tcpConnected) String.format(Locale.US, "ESP %.1f FPS", fps) else "Cho ESP32"
                            broadcastStatus(
                                String.format(
                                    Locale.US,
                                    "%s | Z%.1f | %s%s",
                                    linkTag, NavLiveConfig.zoomFloat,
                                    etaSummary.ifEmpty { if (gpsLocked) "GPS OK" else "Cho GPS" },
                                    thermTag
                                )
                            )
                        }
                    }
                } catch (_: InterruptedException) {
                    break
                } catch (_: Exception) {
                    try { Thread.sleep(150) } catch (_: InterruptedException) { break }
                }
            }

            outBmp.recycle()
        }.apply {
            name = "NavRenderV41"
            start()
        }
    }

    private fun readBatteryHealth(): Pair<Float, Int> {
        return try {
            val intent = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            val tempTenths = intent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 300) ?: 300
            val level = intent?.getIntExtra(BatteryManager.EXTRA_LEVEL, 100) ?: 100
            val scale = intent?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
            val pct = if (scale > 0) (level * 100 / scale) else 100
            Pair(tempTenths / 10.0f, pct)
        } catch (_: Exception) {
            Pair(32.0f, 100)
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
        while (q >= 32) {
            baos.reset()
            bmp.compress(Bitmap.CompressFormat.JPEG, q, baos)
            if (baos.size() <= MAX_JPEG_BYTES) return baos.toByteArray()
            q -= 10
        }
        return baos.toByteArray()
    }

    private fun stopNav() {
        running.set(false)
        isRunning = false
        tcpConnected = false
        latestFrameRef.set(null)
        synchronized(sendLock) { sendLock.notifyAll() }

        livePos = null
        liveSnapped = null
        liveSegIdx = -1
        liveArrived = false

        renderThread?.interrupt()
        renderThread = null
        tcpThread?.interrupt()
        tcpThread = null

        try { locationManager?.removeUpdates(locationListener) } catch (_: Exception) {}
        locationManager = null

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
            .setContentTitle("ESP32 NavMap V4.1")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_dialog_map)
            .setContentIntent(openIntent)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Dung", stopIntent)
            .setOngoing(true)
            .build()
    }
}
