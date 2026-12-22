package com.esp32.navmapv4

import android.Manifest
import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Color
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import org.json.JSONArray
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

class MainActivity : AppCompatActivity() {

    private lateinit var tvStatus: TextView
    private lateinit var etIp: EditText
    private lateinit var etPort: EditText
    private lateinit var etOrigin: EditText
    private lateinit var etDest: EditText
    private lateinit var rgLongPressMode: RadioGroup
    private lateinit var routePreview: RoutePreviewView
    private lateinit var btnClearVia: Button
    private lateinit var routeButtonsContainer: LinearLayout
    private lateinit var btnStyleDefault: Button
    private lateinit var btnStyleNavy: Button
    private lateinit var btnStyleSat: Button
    private lateinit var btnStyleTerrain: Button
    private lateinit var tvZoomLabel: TextView
    private lateinit var sbZoom: SeekBar
    private lateinit var tvLeadLabel: TextView
    private lateinit var sbLead: SeekBar
    private lateinit var btnDemoSpeed: Button
    private lateinit var btnDemoPause: Button

    private val prefs by lazy { getSharedPreferences("navmap_v4_prefs", MODE_PRIVATE) }

    private var currentOrigin: LatLon = LatLon(21.0412, 105.7418)
    private var hasCustomOrigin: Boolean = false
    private var currentDest: LatLon? = null
    private var currentDestLabel: String = "Diem den"
    private val currentViaPoints = ArrayList<LatLon>()
    private var pendingAction: (() -> Unit)? = null
    private var firstPoseAfterStart = false

    private val udpRunning = AtomicBoolean(false)
    private var udpThread: Thread? = null
    private var udpSocket: DatagramSocket? = null

    private val permLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        val ok = grants[Manifest.permission.ACCESS_FINE_LOCATION] == true ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        if (ok) {
            if (!hasCustomOrigin) refreshOriginFromDevice()
            pendingAction?.invoke()
            pendingAction = null
        } else {
            Toast.makeText(this, "Can cap quyen Vi tri (GPS) de tim tuyen!", Toast.LENGTH_LONG).show()
        }
    }

    private val statusReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                NavEngineService.ACTION_STATUS -> {
                    val msg = intent.getStringExtra(NavEngineService.EXTRA_STATUS_MSG) ?: return
                    tvStatus.text = msg
                }
                NavEngineService.ACTION_ARRIVED -> {
                    val label = intent.getStringExtra(NavEngineService.EXTRA_DEST_LABEL) ?: "Diem den"
                    tvStatus.text = "DA DEN NOI: $label!"
                    Toast.makeText(this@MainActivity, "Da den noi: $label!", Toast.LENGTH_LONG).show()
                }
                NavEngineService.ACTION_POSE -> {
                    val lat = intent.getDoubleExtra(NavEngineService.EXTRA_LAT, Double.NaN)
                    val lon = intent.getDoubleExtra(NavEngineService.EXTRA_LON, Double.NaN)
                    val brng = intent.getFloatExtra(NavEngineService.EXTRA_BEARING, 0f)
                    val segIdx = intent.getIntExtra(NavEngineService.EXTRA_SEG_IDX, -1)
                    val snapLat = intent.getDoubleExtra(NavEngineService.EXTRA_SNAP_LAT, Double.NaN)
                    val snapLon = intent.getDoubleExtra(NavEngineService.EXTRA_SNAP_LON, Double.NaN)
                    val arrived = intent.getBooleanExtra(NavEngineService.EXTRA_ARRIVED, false)
                    val snapped = if (!snapLat.isNaN() && !snapLon.isNaN()) LatLon(snapLat, snapLon) else null
                    if (!lat.isNaN() && !lon.isNaN()) {
                        routePreview.updateLivePose(
                            pos = LatLon(lat, lon),
                            bearingDeg = brng,
                            segIndex = segIdx,
                            snapped = snapped,
                            arrived = arrived,
                            recenter = firstPoseAfterStart
                        )
                        firstPoseAfterStart = false
                    }
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        SharedTileStore.init(this)
        setContentView(R.layout.activity_main)

        tvStatus = findViewById(R.id.tvStatus)
        etIp = findViewById(R.id.etIp)
        etPort = findViewById(R.id.etPort)
        etOrigin = findViewById(R.id.etOrigin)
        etDest = findViewById(R.id.etDest)
        rgLongPressMode = findViewById(R.id.rgLongPressMode)
        routePreview = findViewById(R.id.routePreview)
        btnClearVia = findViewById(R.id.btnClearVia)
        routeButtonsContainer = findViewById(R.id.routeButtonsContainer)
        btnStyleDefault = findViewById(R.id.btnStyleDefault)
        btnStyleNavy = findViewById(R.id.btnStyleNavy)
        btnStyleSat = findViewById(R.id.btnStyleSat)
        btnStyleTerrain = findViewById(R.id.btnStyleTerrain)
        tvZoomLabel = findViewById(R.id.tvZoomLabel)
        sbZoom = findViewById(R.id.sbZoom)
        tvLeadLabel = findViewById(R.id.tvLeadLabel)
        sbLead = findViewById(R.id.sbLead)
        btnDemoSpeed = findViewById(R.id.btnDemoSpeed)
        btnDemoPause = findViewById(R.id.btnDemoPause)

        etIp.setText(prefs.getString("ip", "10.13.150.33"))
        etPort.setText(prefs.getInt("port", 5050).toString())
        etOrigin.setText(prefs.getString("origin", ""))
        etDest.setText(prefs.getString("dest", ""))

        // Khoi phuc che do ban do (Mac dinh / Toi Navy / Ve tinh / Dia hinh)
        val savedStyle = prefs.getInt("map_style", NavLiveConfig.STYLE_DEFAULT)
        applyMapStyle(savedStyle)

        // Khoi phuc muc Zoom live (15.0 .. 18.5, buoc 0.25 -> max=14)
        val savedZoomProg = prefs.getInt("zoom_prog", 8).coerceIn(0, 14)
        sbZoom.progress = savedZoomProg
        applyZoomFromProgress(savedZoomProg)

        val savedLead = prefs.getInt("lead_prog", 10).coerceIn(0, 20)
        sbLead.progress = savedLead
        applyLeadFromProgress(savedLead)

        sbZoom.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar?, p: Int, u: Boolean) {
                applyZoomFromProgress(p)
                prefs.edit().putInt("zoom_prog", p).apply()
            }
            override fun onStartTrackingTouch(s: SeekBar?) {}
            override fun onStopTrackingTouch(s: SeekBar?) {}
        })

        sbLead.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar?, p: Int, u: Boolean) {
                applyLeadFromProgress(p)
                prefs.edit().putInt("lead_prog", p).apply()
            }
            override fun onStartTrackingTouch(s: SeekBar?) {}
            override fun onStopTrackingTouch(s: SeekBar?) {}
        })

        btnStyleDefault.setOnClickListener { applyMapStyle(NavLiveConfig.STYLE_DEFAULT) }
        btnStyleNavy.setOnClickListener { applyMapStyle(NavLiveConfig.STYLE_NAVY) }
        btnStyleSat.setOnClickListener { applyMapStyle(NavLiveConfig.STYLE_SATELLITE) }
        btnStyleTerrain.setOnClickListener { applyMapStyle(NavLiveConfig.STYLE_TERRAIN) }

        findViewById<Button>(R.id.btnPreviewZoomIn).setOnClickListener { routePreview.zoomIn() }
        findViewById<Button>(R.id.btnPreviewZoomOut).setOnClickListener { routePreview.zoomOut() }

        findViewById<Button>(R.id.btnSaveFav).setOnClickListener { showSaveFavoriteDialog() }
        findViewById<Button>(R.id.btnLoadFav).setOnClickListener { showLoadFavoriteDialog() }

        findViewById<Button>(R.id.btnUseGps).setOnClickListener {
            etOrigin.setText("")
            hasCustomOrigin = false
            refreshOriginFromDevice()
            tvStatus.text = "Da chuyen diem bat dau ve GPS hien tai"
            if (currentDest != null) {
                fetchRoutesAsync(currentOrigin, currentDest!!, currentDestLabel, currentViaPoints)
            } else {
                routePreview.setData(currentOrigin, null, currentViaPoints, emptyList(), 0, fitCamera = true)
            }
        }

        routePreview.onMapLongPress = { tappedPt ->
            if (rgLongPressMode.checkedRadioButtonId == R.id.rbTapOrigin) {
                currentOrigin = tappedPt
                hasCustomOrigin = true
                etOrigin.setText(String.format(Locale.US, "%.5f, %.5f", tappedPt.lat, tappedPt.lon))
                if (currentDest != null) {
                    tvStatus.text = "Da dat diem bat dau moi -> Dang tinh tuyen..."
                    fetchRoutesAsync(currentOrigin, currentDest!!, currentDestLabel, currentViaPoints)
                } else {
                    routePreview.setData(currentOrigin, null, currentViaPoints, emptyList(), 0, fitCamera = false)
                    tvStatus.text = "Da dat diem bat dau moi! Nhap hoac Share diem den."
                }
            } else {
                if (currentDest != null) {
                    currentViaPoints.add(tappedPt)
                    updateViaButton()
                    tvStatus.text = "Da them diem ep #${currentViaPoints.size} -> Dang tinh lai tuyen..."
                    fetchRoutesAsync(currentOrigin, currentDest!!, currentDestLabel, currentViaPoints)
                } else {
                    Toast.makeText(this, "Hay Share diem den truoc roi cham giu de ep duong!", Toast.LENGTH_SHORT).show()
                }
            }
        }

        btnClearVia.setOnClickListener {
            currentViaPoints.clear()
            updateViaButton()
            currentDest?.let {
                tvStatus.text = "Da xoa cac diem ep -> Dang tai lai cung duong..."
                fetchRoutesAsync(currentOrigin, it, currentDestLabel, currentViaPoints)
            }
        }

        findViewById<Button>(R.id.btnFindRoutes).setOnClickListener {
            ensurePermsAndRun {
                resolveAndLoadRoutes(
                    rawOrigin = etOrigin.text.toString().trim(),
                    rawDest = etDest.text.toString().trim(),
                    fromShare = false
                )
            }
        }

        findViewById<Button>(R.id.btnStart).setOnClickListener {
            ensurePermsAndRun { launchService(demo = false) }
        }

        findViewById<Button>(R.id.btnDemo).setOnClickListener {
            NavLiveConfig.demoPaused = false
            btnDemoPause.text = "TAM DUNG"
            ensurePermsAndRun { launchService(demo = true) }
        }

        btnDemoSpeed.setOnClickListener {
            val next = when (NavLiveConfig.demoSpeedMult.toInt()) {
                1 -> 2f
                2 -> 4f
                else -> 1f
            }
            NavLiveConfig.demoSpeedMult = next
            btnDemoSpeed.text = "${next.toInt()}x"
            NavLiveConfig.notifyChanged()
        }

        btnDemoPause.setOnClickListener {
            NavLiveConfig.demoPaused = !NavLiveConfig.demoPaused
            btnDemoPause.text = if (NavLiveConfig.demoPaused) "TIEP TUC" else "TAM DUNG"
            NavLiveConfig.notifyChanged()
        }

        findViewById<Button>(R.id.btnStop).setOnClickListener {
            startService(Intent(this, NavEngineService::class.java).apply { action = NavEngineService.ACTION_STOP })
            routePreview.updateLivePose(null, 0f, -1, null, false, recenter = false)
            tvStatus.text = "Da dung dan duong"
        }

        refreshOriginFromDevice()
        if (RouteSession.routes.isNotEmpty()) {
            val sel = RouteSession.selectedRoute()!!
            currentOrigin = sel.points.firstOrNull() ?: currentOrigin
            currentDest = sel.dest
            currentDestLabel = sel.destLabel
            currentViaPoints.clear()
            currentViaPoints.addAll(sel.viaPoints)
            updateViaButton()
            renderRouteChoices(fitCamera = true)
        } else {
            routePreview.setData(currentOrigin, null, currentViaPoints, emptyList(), 0, fitCamera = true)
        }

        handleShareIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleShareIntent(intent)
    }

    private fun applyMapStyle(style: Int) {
        NavLiveConfig.mapStyle = style
        NavLiveConfig.notifyChanged()
        prefs.edit().putInt("map_style", style).apply()
        routePreview.setMapStyle(style)
        RouteSession.selectedRoute()?.let { SharedTileStore.prefetchRouteTiles(it.points, NavLiveConfig.zoomFloat.toInt(), style) }

        val activeColor = Color.rgb(21, 101, 192)
        val idleColor = Color.rgb(55, 71, 79)
        btnStyleDefault.setBackgroundColor(if (style == NavLiveConfig.STYLE_DEFAULT) activeColor else idleColor)
        btnStyleNavy.setBackgroundColor(if (style == NavLiveConfig.STYLE_NAVY) activeColor else idleColor)
        btnStyleSat.setBackgroundColor(if (style == NavLiveConfig.STYLE_SATELLITE) activeColor else idleColor)
        btnStyleTerrain.setBackgroundColor(if (style == NavLiveConfig.STYLE_TERRAIN) activeColor else idleColor)
    }

    private fun applyZoomFromProgress(progress: Int) {
        val z = 15.0f + progress * 0.25f
        NavLiveConfig.zoomFloat = z
        NavLiveConfig.notifyChanged()
        tvZoomLabel.text = String.format(Locale.US, "Zoom truc tiep man ESP32: %.2fx (Keo la doi ngay)", z)
    }

    private fun applyLeadFromProgress(progress: Int) {
        val sec = progress / 10f
        NavLiveConfig.leadSec = sec
        NavLiveConfig.notifyChanged()
        tvLeadLabel.text = String.format(Locale.US, "Bu tre GPS (khac phuc loi bao 50m): +%.1f giay", sec)
    }

    private fun updateViaButton() {
        if (currentViaPoints.isEmpty()) {
            btnClearVia.visibility = View.GONE
        } else {
            btnClearVia.visibility = View.VISIBLE
            btnClearVia.text = "Xoa diem ep (${currentViaPoints.size})"
        }
    }

    private fun showSaveFavoriteDialog() {
        val dest = currentDest
        if (dest == null) {
            Toast.makeText(this, "Chua co tuyen nao de luu!", Toast.LENGTH_SHORT).show()
            return
        }
        val input = EditText(this).apply {
            setText(currentDestLabel)
            setSelection(text.length)
        }
        AlertDialog.Builder(this)
            .setTitle("Luu tuyen quen")
            .setMessage("Dat ten cho cung duong nay:")
            .setView(input)
            .setPositiveButton("Luu") { _, _ ->
                val name = input.text.toString().trim().ifEmpty { currentDestLabel }
                saveFavoriteRoute(name, dest)
                Toast.makeText(this, "Da luu tuyen '$name'", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Huy", null)
            .show()
    }

    private fun saveFavoriteRoute(name: String, dest: LatLon) {
        val arr = try { JSONArray(prefs.getString("fav_routes", "[]")) } catch (_: Exception) { JSONArray() }
        val obj = JSONObject().apply {
            put("name", name)
            put("hasCustomOrigin", hasCustomOrigin)
            put("originLat", currentOrigin.lat)
            put("originLon", currentOrigin.lon)
            put("originText", etOrigin.text.toString().trim())
            put("destLat", dest.lat)
            put("destLon", dest.lon)
            put("destLabel", currentDestLabel)
            val vArr = JSONArray()
            for (v in currentViaPoints) {
                vArr.put(JSONObject().put("lat", v.lat).put("lon", v.lon))
            }
            put("vias", vArr)
        }
        arr.put(obj)
        prefs.edit().putString("fav_routes", arr.toString()).apply()
    }

    private fun showLoadFavoriteDialog() {
        val arr = try { JSONArray(prefs.getString("fav_routes", "[]")) } catch (_: Exception) { JSONArray() }
        if (arr.length() == 0) {
            Toast.makeText(this, "Chua co tuyen nao duoc luu!", Toast.LENGTH_SHORT).show()
            return
        }
        val names = Array(arr.length()) { i -> arr.getJSONObject(i).optString("name", "Tuyen ${i + 1}") }
        AlertDialog.Builder(this)
            .setTitle("Chon tuyen da luu")
            .setItems(names) { _, which ->
                val obj = arr.getJSONObject(which)
                val customO = obj.optBoolean("hasCustomOrigin", false)
                if (customO) {
                    hasCustomOrigin = true
                    currentOrigin = LatLon(obj.getDouble("originLat"), obj.getDouble("originLon"))
                    etOrigin.setText(obj.optString("originText", ""))
                } else {
                    hasCustomOrigin = false
                    etOrigin.setText("")
                    refreshOriginFromDevice()
                }
                val d = LatLon(obj.getDouble("destLat"), obj.getDouble("destLon"))
                val dLabel = obj.optString("destLabel", names[which])
                currentDest = d
                currentDestLabel = dLabel
                etDest.setText(String.format(Locale.US, "%.5f, %.5f", d.lat, d.lon))
                currentViaPoints.clear()
                val vArr = obj.optJSONArray("vias")
                if (vArr != null) {
                    for (k in 0 until vArr.length()) {
                        val vo = vArr.getJSONObject(k)
                        currentViaPoints.add(LatLon(vo.getDouble("lat"), vo.getDouble("lon")))
                    }
                }
                updateViaButton()
                tvStatus.text = "Dang tai tuyen da luu: ${names[which]}..."
                fetchRoutesAsync(currentOrigin, d, dLabel, currentViaPoints)
            }
            .setNeutralButton("Xoa tat ca") { _, _ ->
                prefs.edit().putString("fav_routes", "[]").apply()
                Toast.makeText(this, "Da xoa danh sach tuyen luu", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Dong", null)
            .show()
    }

    private fun handleShareIntent(intent: Intent?) {
        if (intent?.action == Intent.ACTION_SEND && intent.type == "text/plain") {
            val shared = intent.getStringExtra(Intent.EXTRA_TEXT)?.trim()
            if (!shared.isNullOrEmpty()) {
                etDest.setText(shared)
                tvStatus.text = "Da nhan link tu Google Maps! Dang doc tuyen..."
                ensurePermsAndRun {
                    resolveAndLoadRoutes(
                        rawOrigin = etOrigin.text.toString().trim(),
                        rawDest = shared,
                        fromShare = true
                    )
                }
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun refreshOriginFromDevice() {
        val hasFine = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val hasCoarse = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        if (!hasFine && !hasCoarse) return
        val lm = getSystemService(Context.LOCATION_SERVICE) as LocationManager
        val gps = try { lm.getLastKnownLocation(LocationManager.GPS_PROVIDER) } catch (_: Exception) { null }
        val net = try { lm.getLastKnownLocation(LocationManager.NETWORK_PROVIDER) } catch (_: Exception) { null }
        val best = gps ?: net
        if (best != null) {
            currentOrigin = LatLon(best.latitude, best.longitude)
        }
    }

    private fun resolveAndLoadRoutes(rawOrigin: String, rawDest: String, fromShare: Boolean) {
        if (rawDest.isEmpty()) {
            Toast.makeText(this, "Hay Share tu Google Maps hoac nhap diem den!", Toast.LENGTH_SHORT).show()
            return
        }
        tvStatus.text = "Dang tach toa do diem bat dau & diem den..."
        Thread {
            val parsed = RoutingClient.resolveDestination(rawDest)
            if (parsed == null) {
                runOnUiThread {
                    tvStatus.text = "Khong doc duoc diem den! Thu tha ghim toa do tren Google Maps."
                }
                return@Thread
            }

            var resolvedOrigin: LatLon? = null
            var originDisplay: String? = null

            if (fromShare && parsed.origin != null) {
                resolvedOrigin = parsed.origin
                originDisplay = parsed.originLabel ?: String.format(Locale.US, "%.5f, %.5f", parsed.origin.lat, parsed.origin.lon)
                hasCustomOrigin = true
                runOnUiThread { etOrigin.setText(originDisplay) }
            } else if (rawOrigin.isNotEmpty()) {
                val oPair = RoutingClient.resolveSinglePlace(rawOrigin)
                if (oPair != null) {
                    resolvedOrigin = oPair.first
                    originDisplay = oPair.second
                    hasCustomOrigin = true
                } else {
                    runOnUiThread {
                        tvStatus.text = "Khong tim thay diem bat dau '$rawOrigin'!"
                    }
                    return@Thread
                }
            } else if (parsed.origin != null) {
                resolvedOrigin = parsed.origin
                originDisplay = parsed.originLabel ?: String.format(Locale.US, "%.5f, %.5f", parsed.origin.lat, parsed.origin.lon)
                hasCustomOrigin = true
                runOnUiThread { etOrigin.setText(originDisplay) }
            } else {
                hasCustomOrigin = false
                refreshOriginFromDevice()
                resolvedOrigin = currentOrigin
            }

            currentOrigin = resolvedOrigin
            currentDest = parsed.dest
            currentDestLabel = parsed.label
            currentViaPoints.clear()
            currentViaPoints.addAll(parsed.viaPoints)
            runOnUiThread {
                updateViaButton()
                val fromTxt = originDisplay ?: "GPS hien tai"
                tvStatus.text = "Dang tai tuyen: $fromTxt -> ${parsed.label}..."
            }
            fetchRoutesAsync(currentOrigin, parsed.dest, parsed.label, currentViaPoints)
        }.start()
    }

    private fun fetchRoutesAsync(origin: LatLon, dest: LatLon, label: String, vias: List<LatLon>) {
        val viasSnap = vias.toList()
        Thread {
            val list = RoutingClient.fetchOsrmRoutes(origin, dest, label, viasSnap)
            if (list.isEmpty()) {
                runOnUiThread {
                    tvStatus.text = "Khong tai duoc tuyen OSRM (kiem tra 4G)!"
                }
                return@Thread
            }
            RouteSession.routes = list
            RouteSession.selectedIndex = 0
            RouteSession.roadMeta = RoadMetaData()

            runOnUiThread {
                renderRouteChoices(fitCamera = true)
                val r0 = list[0]
                tvStatus.text = "Tim thay ${list.size} tuyen -> ${r0.destLabel} (${GeoMath.formatDurationShort(r0.totalDurationSec)} · ${GeoMath.formatTotalKm(r0.totalDistanceM)})."
            }

            SharedTileStore.prefetchRouteTiles(list[0].points, 17, NavLiveConfig.mapStyle)
            val meta = RoutingClient.fetchOverpassRoadMeta(list[0])
            RouteSession.roadMeta = meta
        }.start()
    }

    private fun renderRouteChoices(fitCamera: Boolean) {
        val list = RouteSession.routes
        val sel = RouteSession.selectedIndex.coerceIn(0, (list.size - 1).coerceAtLeast(0))
        routePreview.setData(currentOrigin, currentDest, currentViaPoints, list, sel, fitCamera = fitCamera)

        routeButtonsContainer.removeAllViews()
        for (i in list.indices) {
            val r = list[i]
            val btn = Button(this).apply {
                text = "T${i + 1}: ${GeoMath.formatDurationCompact(r.totalDurationSec)}\n${GeoMath.formatTotalKm(r.totalDistanceM)}"
                textSize = 11f
                setPadding(6, 4, 6, 4)
                val isSelected = (i == sel)
                setBackgroundColor(if (isSelected) Color.rgb(21, 101, 192) else Color.rgb(55, 71, 79))
                setTextColor(Color.WHITE)
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (i > 0) marginStart = 6
                }
                setOnClickListener {
                    RouteSession.selectedIndex = i
                    renderRouteChoices(fitCamera = false)
                    tvStatus.text = "Da chon Tuyen ${i + 1}: ${GeoMath.formatDurationShort(r.totalDurationSec)} · ${GeoMath.formatTotalKm(r.totalDistanceM)} (${r.summary})"
                    SharedTileStore.prefetchRouteTiles(r.points, 17, NavLiveConfig.mapStyle)
                    Thread {
                        RouteSession.roadMeta = RoutingClient.fetchOverpassRoadMeta(r)
                    }.start()
                }
            }
            routeButtonsContainer.addView(btn)
        }
    }

    private fun ensurePermsAndRun(action: () -> Unit) {
        val needed = ArrayList<String>()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            needed.add(Manifest.permission.ACCESS_FINE_LOCATION)
            needed.add(Manifest.permission.ACCESS_COARSE_LOCATION)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            needed.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (needed.isNotEmpty()) {
            pendingAction = action
            permLauncher.launch(needed.toTypedArray())
        } else {
            action()
        }
    }

    private fun launchService(demo: Boolean) {
        val ip = etIp.text.toString().trim()
        val port = etPort.text.toString().trim().toIntOrNull()
        if (ip.isEmpty() || port == null || port !in 1..65535) {
            Toast.makeText(this, "IP hoac Port khong hop le!", Toast.LENGTH_SHORT).show()
            return
        }
        prefs.edit()
            .putString("ip", ip)
            .putInt("port", port)
            .putString("origin", etOrigin.text.toString().trim())
            .putString("dest", etDest.text.toString().trim())
            .apply()

        val i = Intent(this, NavEngineService::class.java).apply {
            action = NavEngineService.ACTION_START
            putExtra(NavEngineService.EXTRA_IP, ip)
            putExtra(NavEngineService.EXTRA_PORT, port)
            putExtra(NavEngineService.EXTRA_DEMO, demo)
        }
        firstPoseAfterStart = true
        ContextCompat.startForegroundService(this, i)
        tvStatus.text = if (demo) "Dang mo phong tuyen -> $ip" else "Dang dan duong ngam -> $ip"
    }

    // Tu dong nghe goi tin UDP Broadcast port 5051 tu ESP32 de tu dien IP (khong phai go tay)
    private fun startUdpDiscovery() {
        if (!udpRunning.compareAndSet(false, true)) return
        udpThread = Thread {
            try {
                val sock = DatagramSocket(null).apply {
                    reuseAddress = true
                    broadcast = true
                    soTimeout = 1500
                    bind(InetSocketAddress(5051))
                }
                udpSocket = sock
                val buf = ByteArray(128)
                val pkt = DatagramPacket(buf, buf.size)
                while (udpRunning.get()) {
                    try {
                        sock.receive(pkt)
                        val msg = String(pkt.data, 0, pkt.length, Charsets.UTF_8).trim()
                        if (msg.startsWith("ESP32_NAVMAP_V4:")) {
                            val espIp = pkt.address?.hostAddress ?: continue
                            val espPort = msg.substringAfter(":").toIntOrNull() ?: 5050
                            runOnUiThread {
                                val curIp = etIp.text.toString().trim()
                                if (curIp != espIp) {
                                    etIp.setText(espIp)
                                    etPort.setText(espPort.toString())
                                    prefs.edit().putString("ip", espIp).putInt("port", espPort).apply()
                                    if (!NavEngineService.isRunning) {
                                        tvStatus.text = "Tu dong tim thay ESP32: $espIp:$espPort"
                                    }
                                }
                            }
                        }
                    } catch (_: Exception) {
                        // Timeout binh thuong -> lap tiep
                    }
                }
            } catch (_: Exception) {
            } finally {
                try { udpSocket?.close() } catch (_: Exception) {}
                udpSocket = null
                udpRunning.set(false)
            }
        }.apply {
            name = "Esp32UdpDiscovery"
            start()
        }
    }

    private fun stopUdpDiscovery() {
        udpRunning.set(false)
        try { udpSocket?.close() } catch (_: Exception) {}
        udpSocket = null
        udpThread?.interrupt()
        udpThread = null
    }

    override fun onStart() {
        super.onStart()
        NavEngineService.isUiVisible = true
        val filter = IntentFilter().apply {
            addAction(NavEngineService.ACTION_STATUS)
            addAction(NavEngineService.ACTION_POSE)
            addAction(NavEngineService.ACTION_ARRIVED)
        }
        ContextCompat.registerReceiver(
            this,
            statusReceiver,
            filter,
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
        if (NavEngineService.isRunning) {
            tvStatus.text = NavEngineService.lastStatus
            NavEngineService.livePos?.let {
                routePreview.updateLivePose(
                    pos = it,
                    bearingDeg = NavEngineService.liveBearing,
                    segIndex = NavEngineService.liveSegIdx,
                    snapped = NavEngineService.liveSnapped,
                    arrived = NavEngineService.liveArrived,
                    recenter = false
                )
            }
        }
        startUdpDiscovery()
    }

    override fun onStop() {
        NavEngineService.isUiVisible = false
        super.onStop()
        stopUdpDiscovery()
        try { unregisterReceiver(statusReceiver) } catch (_: Exception) {}
    }
}
