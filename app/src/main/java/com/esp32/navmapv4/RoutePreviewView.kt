package com.esp32.navmapv4

import android.content.Context
import android.graphics.*
import android.util.AttributeSet
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

class RoutePreviewView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private val tileListener: () -> Unit = { postInvalidate() }
    init { SharedTileStore.init(context) }
    private var routes: List<RouteData> = emptyList()
    private var selectedIndex: Int = 0
    private var originPos: LatLon = LatLon(21.0412, 105.7418)
    private var destPos: LatLon? = null
    private var viaPoints: List<LatLon> = emptyList()
    private var mapStyle: Int = NavLiveConfig.STYLE_DEFAULT

    private var livePos: LatLon? = null
    private var liveBearing: Float = 0f
    private var liveSegIndex: Int = -1
    private var liveSnapped: LatLon? = null
    private var liveArrived: Boolean = false
    private var followLive: Boolean = false

    private var centerLat: Double = 21.0412
    private var centerLon: Double = 105.7418
    private var zoomFloat: Float = 14.0f

    var onMapLongPress: ((LatLon) -> Unit)? = null

    private val normalTilePaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val navyTilePaint = Paint(Paint.FILTER_BITMAP_FLAG).apply {
        val cm = ColorMatrix(
            floatArrayOf(
                -0.82f, 0f, 0f, 0f, 220f,
                0f, -0.78f, 0f, 0f, 228f,
                0f, 0f, -0.68f, 0f, 238f,
                0f, 0f, 0f, 1f, 0f
            )
        )
        colorFilter = ColorMatrixColorFilter(cm)
    }

    private val altRoutePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(120, 144, 156)
        style = Paint.Style.STROKE
        strokeWidth = 7f
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    private val passedRoutePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(144, 164, 174)
        style = Paint.Style.STROKE
        strokeWidth = 6f
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    private val selRouteGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(13, 71, 161)
        style = Paint.Style.STROKE
        strokeWidth = 12f
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    private val selRoutePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(41, 182, 246)
        style = Paint.Style.STROKE
        strokeWidth = 6.5f
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    private val markerStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.STROKE
        strokeWidth = 3f
    }

    private val startPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(0, 200, 83) }
    private val destPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(229, 57, 53) }
    private val viaPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(255, 145, 0) }
    private val viaNumPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 18f
        typeface = Typeface.DEFAULT_BOLD
        textAlign = Paint.Align.CENTER
    }

    private val liveHaloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(75, 26, 115, 232)
        style = Paint.Style.FILL
    }
    private val liveDotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(26, 115, 232)
        style = Paint.Style.FILL
    }
    private val liveRimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.STROKE
        strokeWidth = 3.5f
    }
    private val liveConePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(26, 115, 232)
        style = Paint.Style.FILL
    }

    private val hintBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(190, 16, 32, 51) }
    private val hintTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 25f
        textAlign = Paint.Align.CENTER
    }

    private val scaleDetector = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(detector: ScaleGestureDetector): Boolean {
            val delta = kotlin.math.ln(detector.scaleFactor.toDouble()) / kotlin.math.ln(2.0)
            zoomFloat = (zoomFloat + delta.toFloat()).coerceIn(11.0f, 18.5f)
            invalidate()
            return true
        }
    })

    private val gestureDetector = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent): Boolean = true

        override fun onScroll(e1: MotionEvent?, e2: MotionEvent, dx: Float, dy: Float): Boolean {
            if (scaleDetector.isInProgress) return false
            followLive = false
            val tileZ = floor(zoomFloat).toInt().coerceIn(11, 18)
            val sc = 2.0.pow((zoomFloat - tileZ).toDouble())
            val (cx, cy) = GeoMath.latLonToWorldPixel(centerLat, centerLon, tileZ)
            val newCenter = GeoMath.worldPixelToLatLon(cx + dx / sc, cy + dy / sc, tileZ)
            centerLat = newCenter.lat
            centerLon = newCenter.lon
            invalidate()
            return true
        }

        override fun onLongPress(e: MotionEvent) {
            if (width <= 0 || height <= 0) return
            val tileZ = floor(zoomFloat).toInt().coerceIn(11, 18)
            val sc = 2.0.pow((zoomFloat - tileZ).toDouble())
            val (cx, cy) = GeoMath.latLonToWorldPixel(centerLat, centerLon, tileZ)
            val wx = cx + (e.x - width / 2f) / sc
            val wy = cy + (e.y - height / 2f) / sc
            val tapped = GeoMath.worldPixelToLatLon(wx, wy, tileZ)
            onMapLongPress?.invoke(tapped)
        }
    })

    override fun onTouchEvent(event: MotionEvent): Boolean {
        parent?.requestDisallowInterceptTouchEvent(true)
        scaleDetector.onTouchEvent(event)
        gestureDetector.onTouchEvent(event)
        return true
    }

    fun setMapStyle(style: Int) {
        this.mapStyle = style
        invalidate()
    }

    fun setData(
        origin: LatLon,
        dest: LatLon?,
        vias: List<LatLon>,
        routesList: List<RouteData>,
        selIdx: Int,
        fitCamera: Boolean = true
    ) {
        this.originPos = origin
        this.destPos = dest
        this.viaPoints = vias.toList()
        this.routes = routesList
        this.selectedIndex = selIdx

        if (fitCamera) {
            followLive = false
            fitBounds()
        }
        invalidate()
    }

    fun updateLivePose(
        pos: LatLon?,
        bearingDeg: Float,
        segIndex: Int,
        snapped: LatLon?,
        arrived: Boolean,
        recenter: Boolean = false
    ) {
        this.livePos = pos
        this.liveBearing = bearingDeg
        this.liveSegIndex = segIndex
        this.liveSnapped = snapped
        this.liveArrived = arrived
        if (recenter && pos != null) {
            followLive = true
            if (zoomFloat < 15.5f) zoomFloat = 16.0f
        }
        if (followLive && pos != null) {
            centerLat = pos.lat
            centerLon = pos.lon
        }
        invalidate()
    }

    fun zoomIn() {
        zoomFloat = (zoomFloat + 0.75f).coerceAtMost(18.5f)
        invalidate()
    }

    fun zoomOut() {
        zoomFloat = (zoomFloat - 0.75f).coerceAtLeast(11.0f)
        invalidate()
    }

    private fun fitBounds() {
        val pts = ArrayList<LatLon>()
        pts.add(originPos)
        destPos?.let { pts.add(it) }
        pts.addAll(viaPoints)
        for (r in routes) {
            val step = max(1, r.points.size / 30)
            var i = 0
            while (i < r.points.size) {
                pts.add(r.points[i])
                i += step
            }
        }
        if (pts.size < 2) {
            centerLat = originPos.lat
            centerLon = originPos.lon
            zoomFloat = 15.0f
            return
        }
        var minLat = 90.0
        var maxLat = -90.0
        var minLon = 180.0
        var maxLon = -180.0
        for (p in pts) {
            minLat = min(minLat, p.lat)
            maxLat = max(maxLat, p.lat)
            minLon = min(minLon, p.lon)
            maxLon = max(maxLon, p.lon)
        }
        centerLat = (minLat + maxLat) / 2.0
        centerLon = (minLon + maxLon) / 2.0

        val vw = if (width > 100) width * 0.78 else 650.0
        val vh = if (height > 100) height * 0.72 else 400.0
        var bestZ = 16.0f
        for (z in 17 downTo 11) {
            val (x1, y1) = GeoMath.latLonToWorldPixel(maxLat, minLon, z)
            val (x2, y2) = GeoMath.latLonToWorldPixel(minLat, maxLon, z)
            if (kotlin.math.abs(x2 - x1) <= vw && kotlin.math.abs(y2 - y1) <= vh) {
                bestZ = z.toFloat()
                break
            }
        }
        zoomFloat = bestZ
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        canvas.drawColor(if (mapStyle == NavLiveConfig.STYLE_NAVY) Color.rgb(20, 36, 59) else Color.rgb(228, 232, 236))

        val tileZ = floor(zoomFloat).toInt().coerceIn(11, 18)
        val sc = 2.0.pow((zoomFloat - tileZ).toDouble()).toFloat()
        val (cx, cy) = GeoMath.latLonToWorldPixel(centerLat, centerLon, tileZ)
        val halfW = width / 2f
        val halfH = height / 2f
        val tilePaint = if (mapStyle == NavLiveConfig.STYLE_NAVY) navyTilePaint else normalTilePaint

        canvas.save()
        canvas.translate(halfW, halfH)
        canvas.scale(sc, sc)

        val centerTileX = floor(cx / 256.0).toInt()
        val centerTileY = floor(cy / 256.0).toInt()
        for (dx in -2..2) {
            for (dy in -2..2) {
                val tx = centerTileX + dx
                val ty = centerTileY + dy
                val bmp = SharedTileStore.getTile(tileZ, tx, ty, mapStyle)
                if (bmp != null && !bmp.isRecycled) {
                    val drawX = (tx * 256.0 - cx).toFloat()
                    val drawY = (ty * 256.0 - cy).toFloat()
                    canvas.drawBitmap(bmp, drawX, drawY, tilePaint)
                }
            }
        }
        canvas.restore()

        // Ve cac tuyen phu (mau xam)
        for (i in routes.indices) {
            if (i == selectedIndex) continue
            drawPointList(canvas, routes[i].points, tileZ, sc, cx, cy, halfW, halfH, altRoutePaint)
        }

        // Ve tuyen dang chon: doan da di -> XAM, doan sap di -> XANH DE LEN TREN
        if (selectedIndex in routes.indices) {
            val selRoute = routes[selectedIndex]
            val pts = selRoute.points
            if (liveArrived) {
                drawPointList(canvas, pts, tileZ, sc, cx, cy, halfW, halfH, passedRoutePaint)
            } else if (liveSnapped != null && liveSegIndex in 0 until pts.size - 1) {
                val passedPts = ArrayList<LatLon>(liveSegIndex + 2)
                for (i in 0..liveSegIndex) passedPts.add(pts[i])
                passedPts.add(liveSnapped!!)
                drawPointList(canvas, passedPts, tileZ, sc, cx, cy, halfW, halfH, passedRoutePaint)

                val remPts = ArrayList<LatLon>(pts.size - liveSegIndex)
                remPts.add(liveSnapped!!)
                for (i in (liveSegIndex + 1) until pts.size) remPts.add(pts[i])
                drawPointList(canvas, remPts, tileZ, sc, cx, cy, halfW, halfH, selRouteGlowPaint)
                drawPointList(canvas, remPts, tileZ, sc, cx, cy, halfW, halfH, selRoutePaint)
            } else {
                drawPointList(canvas, pts, tileZ, sc, cx, cy, halfW, halfH, selRouteGlowPaint)
                drawPointList(canvas, pts, tileZ, sc, cx, cy, halfW, halfH, selRoutePaint)
            }
        }

        drawMarker(canvas, originPos, tileZ, sc, cx, cy, halfW, halfH, startPaint, 10f, null)
        for (i in viaPoints.indices) {
            drawMarker(canvas, viaPoints[i], tileZ, sc, cx, cy, halfW, halfH, viaPaint, 12f, "${i + 1}")
        }
        destPos?.let { drawMarker(canvas, it, tileZ, sc, cx, cy, halfW, halfH, destPaint, 11f, null) }

        livePos?.let { lp ->
            drawLiveBlueDot(canvas, lp, liveBearing, tileZ, sc, cx, cy, halfW, halfH)
        }

        if (routes.isEmpty() && destPos == null) {
            canvas.drawRect(0f, height - 48f, width.toFloat(), height.toFloat(), hintBgPaint)
            canvas.drawText("Share tuyen tu Google Maps -> Bam TIM TUYEN", width / 2f, height - 16f, hintTextPaint)
        }
    }

    private fun drawLiveBlueDot(
        canvas: Canvas,
        pos: LatLon,
        bearingDeg: Float,
        tileZ: Int,
        sc: Float,
        cx: Double,
        cy: Double,
        halfW: Float,
        halfH: Float
    ) {
        val (px, py) = GeoMath.latLonToWorldPixel(pos.lat, pos.lon, tileZ)
        val sx = ((px - cx) * sc).toFloat() + halfW
        val sy = ((py - cy) * sc).toFloat() + halfH

        canvas.drawCircle(sx, sy, 22f, liveHaloPaint)
        canvas.save()
        canvas.translate(sx, sy)
        canvas.rotate(bearingDeg)
        val tip = Path().apply {
            moveTo(0f, -21f)
            lineTo(7f, -10f)
            lineTo(-7f, -10f)
            close()
        }
        canvas.drawPath(tip, liveConePaint)
        canvas.restore()

        canvas.drawCircle(sx, sy, 10.5f, liveDotPaint)
        canvas.drawCircle(sx, sy, 10.5f, liveRimPaint)
    }

    private fun drawPointList(
        canvas: Canvas,
        pts: List<LatLon>,
        tileZ: Int,
        sc: Float,
        cx: Double,
        cy: Double,
        halfW: Float,
        halfH: Float,
        paint: Paint
    ) {
        if (pts.size < 2) return
        val path = Path()
        for (i in pts.indices) {
            val (px, py) = GeoMath.latLonToWorldPixel(pts[i].lat, pts[i].lon, tileZ)
            val sx = ((px - cx) * sc).toFloat() + halfW
            val sy = ((py - cy) * sc).toFloat() + halfH
            if (i == 0) path.moveTo(sx, sy) else path.lineTo(sx, sy)
        }
        canvas.drawPath(path, paint)
    }

    private fun drawMarker(
        canvas: Canvas,
        pos: LatLon,
        tileZ: Int,
        sc: Float,
        cx: Double,
        cy: Double,
        halfW: Float,
        halfH: Float,
        fill: Paint,
        radius: Float,
        label: String?
    ) {
        val (px, py) = GeoMath.latLonToWorldPixel(pos.lat, pos.lon, tileZ)
        val sx = ((px - cx) * sc).toFloat() + halfW
        val sy = ((py - cy) * sc).toFloat() + halfH
        canvas.drawCircle(sx, sy, radius, fill)
        canvas.drawCircle(sx, sy, radius, markerStroke)
        if (label != null) {
            canvas.drawText(label, sx, sy + 6f, viaNumPaint)
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        SharedTileStore.addUiListener(tileListener)
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        SharedTileStore.removeUiListener(tileListener)
    }
}
