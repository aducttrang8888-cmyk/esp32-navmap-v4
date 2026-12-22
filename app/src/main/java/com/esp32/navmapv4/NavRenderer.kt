package com.esp32.navmapv4

import android.graphics.*
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.floor
import kotlin.math.pow

class NavRenderer {

    companion object {
        const val W = 160
        const val H = 128
        const val MAP_H = 96
        const val ARROW_X = 80f
        const val ARROW_Y = 68f
    }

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

    private val dayTilePaint = Paint(Paint.FILTER_BITMAP_FLAG).apply {
        val cm = ColorMatrix(
            floatArrayOf(
                1.08f, 0f, 0f, 0f, -10f,
                0f, 1.08f, 0f, 0f, -10f,
                0f, 0f, 1.08f, 0f, -10f,
                0f, 0f, 0f, 1f, 0f
            )
        )
        colorFilter = ColorMatrixColorFilter(cm)
    }

    private val rawTilePaint = Paint(Paint.FILTER_BITMAP_FLAG)

    private val passedRoutePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(144, 164, 174)
        style = Paint.Style.STROKE
        strokeWidth = 3.2f
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    private val routeGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(13, 71, 161)
        style = Paint.Style.STROKE
        strokeWidth = 7.4f
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    private val routeCorePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(41, 182, 246)
        style = Paint.Style.STROKE
        strokeWidth = 4.2f
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    private val routeNodePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.FILL
    }

    private val arrowCirclePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.FILL
    }

    private val arrowBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(21, 101, 192)
        style = Paint.Style.STROKE
        strokeWidth = 1.6f
    }

    private val arrowFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(21, 101, 192)
        style = Paint.Style.FILL
    }

    private val topPillBg = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(230, 14, 22, 34)
        style = Paint.Style.FILL
    }

    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(74, 92, 114)
        style = Paint.Style.STROKE
        strokeWidth = 1f
    }

    private val topTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 9.5f
        typeface = Typeface.DEFAULT_BOLD
        textAlign = Paint.Align.CENTER
    }

    private val gpsDotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val limitFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.FILL
    }
    private val limitRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(229, 57, 53)
        style = Paint.Style.STROKE
        strokeWidth = 2.8f
    }
    private val limitTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.BLACK
        textSize = 10.5f
        typeface = Typeface.DEFAULT_BOLD
        textAlign = Paint.Align.CENTER
    }

    private val speedBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(25, 118, 210)
        style = Paint.Style.FILL
    }
    private val speedNumPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 11f
        typeface = Typeface.DEFAULT_BOLD
        textAlign = Paint.Align.CENTER
    }
    private val speedUnitPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(210, 235, 255)
        textSize = 6.2f
        textAlign = Paint.Align.CENTER
    }

    private val camBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(211, 47, 47)
        style = Paint.Style.FILL
    }
    private val camLensPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.FILL
    }
    private val camTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 8f
        typeface = Typeface.DEFAULT_BOLD
        textAlign = Paint.Align.CENTER
    }

    private val bottomBarBg = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val yellowDistPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(255, 213, 79)
        textSize = 13.5f
        typeface = Typeface.DEFAULT_BOLD
        textAlign = Paint.Align.LEFT
    }
    private val streetPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 11f
        typeface = Typeface.DEFAULT_BOLD
        textAlign = Paint.Align.LEFT
    }
    private val arriveTitlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(185, 246, 202)
        textSize = 11.5f
        typeface = Typeface.DEFAULT_BOLD
        textAlign = Paint.Align.LEFT
    }
    private val arriveSubPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 9.8f
        typeface = Typeface.DEFAULT
        textAlign = Paint.Align.LEFT
    }
    private val iconPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.STROKE
        strokeWidth = 2.8f
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val iconFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.FILL
    }

    private val timeFmt = SimpleDateFormat("HH:mm", Locale.getDefault())

    fun render(
        canvas: Canvas,
        centerPos: LatLon,
        bearingDeg: Float,
        route: RouteData?,
        passedSegIndex: Int,
        snappedOnRoute: LatLon?,
        zoomFloat: Float,
        mapStyle: Int,
        turnDistText: String,
        streetText: String,
        maneuverKey: String,
        etaSummaryText: String,
        gpsLocked: Boolean,
        speedKmh: Int,
        speedLimitKmh: Int?,
        cameraDistMeters: Int?,
        turnAlertActive: Boolean,
        hasArrived: Boolean,
        healthBadge: String = ""
    ) {
        val bgColor = when (mapStyle) {
            NavLiveConfig.STYLE_NAVY -> Color.rgb(20, 36, 59)
            NavLiveConfig.STYLE_SATELLITE -> Color.rgb(18, 28, 24)
            else -> Color.rgb(238, 240, 242)
        }
        canvas.drawColor(bgColor)

        // 1. VUNG BAN DO NGANG (160 x 96) HO TRO ZOOM MUOT PHAN THAP PHAN (15.0 .. 18.5)
        canvas.save()
        canvas.clipRect(0, 0, W, MAP_H)

        val tileZ = floor(zoomFloat).toInt().coerceIn(15, 18)
        val zoomScale = 2.0.pow((zoomFloat - tileZ).toDouble()).toFloat()
        val (cx, cy) = GeoMath.latLonToWorldPixel(centerPos.lat, centerPos.lon, tileZ)

        canvas.translate(ARROW_X, ARROW_Y)
        canvas.scale(zoomScale, zoomScale)
        canvas.rotate(-bearingDeg)

        val centerTileX = floor(cx / 256.0).toInt()
        val centerTileY = floor(cy / 256.0).toInt()
        val tilePaint = when (mapStyle) {
            NavLiveConfig.STYLE_NAVY -> navyTilePaint
            NavLiveConfig.STYLE_DEFAULT -> dayTilePaint
            else -> rawTilePaint
        }

        for (dx in -1..1) {
            for (dy in -1..1) {
                val tx = centerTileX + dx
                val ty = centerTileY + dy
                val tileBmp = SharedTileStore.getTile(tileZ, tx, ty, mapStyle)
                if (tileBmp != null && !tileBmp.isRecycled) {
                    val drawX = (tx * 256.0 - cx).toFloat()
                    val drawY = (ty * 256.0 - cy).toFloat()
                    canvas.drawBitmap(tileBmp, drawX, drawY, tilePaint)
                }
            }
        }

        // Ve lo trinh: DOAN DA DI MAU XAM (ve truoc), DOAN SAP DI MAU XANH (ve de len tren)
        if (route != null && route.points.size >= 2) {
            passedRoutePaint.color = if (mapStyle == NavLiveConfig.STYLE_NAVY) Color.rgb(100, 118, 134) else Color.rgb(144, 164, 174)
            passedRoutePaint.strokeWidth = 3.2f / zoomScale
            routeGlowPaint.strokeWidth = 7.4f / zoomScale
            routeCorePaint.strokeWidth = 4.2f / zoomScale

            val pts = route.points
            if (hasArrived) {
                drawRouteSegment(canvas, pts, 0, pts.lastIndex, null, null, tileZ, cx, cy, passedRoutePaint)
            } else if (snappedOnRoute != null && passedSegIndex in 0 until pts.size - 1) {
                // Doan da di qua: 0 .. passedSegIndex -> snappedOnRoute (MAU XAM)
                drawRouteSegment(canvas, pts, 0, passedSegIndex, null, snappedOnRoute, tileZ, cx, cy, passedRoutePaint)

                // Doan sap di: snappedOnRoute -> passedSegIndex+1 .. last (MAU XANH DE LEN TREN)
                drawRouteSegment(canvas, pts, passedSegIndex + 1, pts.lastIndex, snappedOnRoute, null, tileZ, cx, cy, routeGlowPaint)
                drawRouteSegment(canvas, pts, passedSegIndex + 1, pts.lastIndex, snappedOnRoute, null, tileZ, cx, cy, routeCorePaint)
            } else {
                drawRouteSegment(canvas, pts, 0, pts.lastIndex, null, null, tileZ, cx, cy, routeGlowPaint)
                drawRouteSegment(canvas, pts, 0, pts.lastIndex, null, null, tileZ, cx, cy, routeCorePaint)
            }

            // Cham trang tai cac nga re phia truoc
            val nodeR = 2.2f / zoomScale
            if (!hasArrived) {
                for (step in route.steps) {
                    if (passedSegIndex >= 0 && step.routePointIndex <= passedSegIndex) continue
                    val (sx, sy) = GeoMath.latLonToWorldPixel(step.maneuverLoc.lat, step.maneuverLoc.lon, tileZ)
                    val rx = (sx - cx).toFloat()
                    val ry = (sy - cy).toFloat()
                    if (rx in -150f..150f && ry in -120f..120f) {
                        canvas.drawCircle(rx, ry, nodeR, routeNodePaint)
                    }
                }
            }
        }
        canvas.restore()

        // 2. MUI TEN VI TRI XE (KHOA CUNG TAI (80, 68))
        canvas.drawCircle(ARROW_X, ARROW_Y, 8f, arrowCirclePaint)
        canvas.drawCircle(ARROW_X, ARROW_Y, 8f, arrowBorderPaint)
        val arrowPath = Path().apply {
            moveTo(ARROW_X, ARROW_Y - 5.2f)
            lineTo(ARROW_X + 4.0f, ARROW_Y + 4.0f)
            lineTo(ARROW_X, ARROW_Y + 1.8f)
            lineTo(ARROW_X - 4.0f, ARROW_Y + 4.0f)
            close()
        }
        canvas.drawPath(arrowPath, arrowFillPaint)

        // 3. THANH DINH: ETA & KM + GIO + CHAM GPS
        val topText = if (hasArrived) {
            "Den noi  ${timeFmt.format(Date())}"
        } else if (etaSummaryText.isNotEmpty()) {
            "$etaSummaryText  ${timeFmt.format(Date())}"
        } else {
            timeFmt.format(Date())
        }
        val pillW = (topTextPaint.measureText(topText) + 22f).coerceIn(58f, 154f)
        val pillLeft = (W - pillW) / 2f
        val topPill = RectF(pillLeft, 3f, pillLeft + pillW, 18f)
        canvas.drawRoundRect(topPill, 7f, 7f, topPillBg)
        canvas.drawRoundRect(topPill, 7f, 7f, borderPaint)

        gpsDotPaint.color = if (gpsLocked || hasArrived) Color.rgb(0, 230, 118) else Color.rgb(255, 196, 0)
        canvas.drawCircle(pillLeft + 7f, 10.5f, 2.5f, gpsDotPaint)
        canvas.drawText(topText, pillLeft + pillW / 2f + 4f, 14f, topTextPaint)

        // 4. CUM TRAI: BIEN TOC DO + TOC DO THUC TE
        val leftX = 16f
        if (speedLimitKmh != null && !hasArrived) {
            val limY = 34f
            canvas.drawCircle(leftX, limY, 11f, limitFillPaint)
            canvas.drawCircle(leftX, limY, 10f, limitRingPaint)
            canvas.drawText("$speedLimitKmh", leftX, limY + 3.8f, limitTextPaint)
        }
        val spdY = if (speedLimitKmh != null && !hasArrived) 62f else 54f
        canvas.drawCircle(leftX, spdY, 12.5f, speedBgPaint)
        canvas.drawText("$speedKmh", leftX, spdY + 1.5f, speedNumPaint)
        canvas.drawText("km/h", leftX, spdY + 8.5f, speedUnitPaint)

        // 4b. CANH BAO NHANH NEU DIEN THOAI NONG (>=42C) HOAC PIN YEU (<=15%)
        if (healthBadge.isNotEmpty()) {
            val hPill = RectF(126f, 21f, 158f, 33f)
            canvas.drawRoundRect(hPill, 4f, 4f, camBgPaint)
            canvas.drawText(healthBadge, 142f, 30f, camTextPaint)
        }

        // 5. CUM PHAI: CAMERA PHAT NGUOI (NEU CO TRONG 600M)
        if (cameraDistMeters != null && !hasArrived) {
            val camX = 142f
            val camY = 44f
            canvas.drawCircle(camX, camY, 10.5f, camBgPaint)
            canvas.drawCircle(camX, camY, 9.5f, limitFillPaint)
            canvas.drawCircle(camX, camY, 7.2f, camBgPaint)
            canvas.drawRoundRect(RectF(camX - 4.5f, camY - 3f, camX + 4.5f, camY + 3f), 1.5f, 1.5f, camLensPaint)
            canvas.drawCircle(camX, camY, 1.6f, camBgPaint)

            val distPill = RectF(camX - 16f, camY + 12f, camX + 16f, camY + 24f)
            canvas.drawRoundRect(distPill, 5f, 5f, topPillBg)
            canvas.drawText("${cameraDistMeters}m", camX, camY + 21f, camTextPaint)
        }

        // 6. THANH DAY (160 x 32): DEN NOI (XANH LA) / SAP RE <60M (CAM NOI BAT) / BINH THUONG (DEN)
        bottomBarBg.color = when {
            hasArrived -> Color.rgb(27, 94, 32)
            turnAlertActive -> Color.rgb(191, 54, 12)
            else -> Color.rgb(16, 20, 26)
        }
        canvas.drawRect(0f, MAP_H.toFloat(), W.toFloat(), H.toFloat(), bottomBarBg)
        canvas.drawLine(0f, MAP_H.toFloat(), W.toFloat(), MAP_H.toFloat(), borderPaint)

        if (hasArrived) {
            drawCheckIcon(canvas, 16f, 112f)
            canvas.drawText("DA DEN NOI!", 32f, 109f, arriveTitlePaint)
            val trimmedDest = trimToWidth(streetText, arriveSubPaint, W - 36f)
            canvas.drawText(trimmedDest, 32f, 122.5f, arriveSubPaint)
        } else {
            drawTurnIcon(canvas, maneuverKey, 15f, 112f)
            val distX = 30f
            yellowDistPaint.color = if (turnAlertActive) Color.WHITE else Color.rgb(255, 213, 79)
            canvas.drawText(turnDistText, distX, 117f, yellowDistPaint)
            val distW = yellowDistPaint.measureText(turnDistText)

            val streetX = distX + distW + 6f
            val availW = (W - streetX - 4f).coerceAtLeast(30f)
            val shortStreet = GeoMath.shortenStreetForHud(streetText)
            streetPaint.textSize = if (availW < 68f) 9.5f else 10.8f
            val trimmed = trimToWidth(shortStreet, streetPaint, availW)
            canvas.drawText(trimmed, streetX, 116.5f, streetPaint)
        }
    }

    private fun drawRouteSegment(
        canvas: Canvas,
        pts: List<LatLon>,
        fromIdx: Int,
        toIdx: Int,
        prependPt: LatLon?,
        appendPt: LatLon?,
        tileZ: Int,
        cx: Double,
        cy: Double,
        paint: Paint
    ) {
        val path = Path()
        var started = false

        fun addPt(pt: LatLon) {
            val (px, py) = GeoMath.latLonToWorldPixel(pt.lat, pt.lon, tileZ)
            val rx = (px - cx).toFloat()
            val ry = (py - cy).toFloat()
            if (rx < -500f || rx > 500f || ry < -500f || ry > 500f) {
                if (started) {
                    path.lineTo(rx, ry)
                    started = false
                }
                return
            }
            if (!started) {
                path.moveTo(rx, ry)
                started = true
            } else {
                path.lineTo(rx, ry)
            }
        }

        if (prependPt != null) addPt(prependPt)
        if (fromIdx <= toIdx) {
            val s = fromIdx.coerceIn(0, pts.lastIndex)
            val e = toIdx.coerceIn(0, pts.lastIndex)
            for (i in s..e) addPt(pts[i])
        }
        if (appendPt != null) addPt(appendPt)
        canvas.drawPath(path, paint)
    }

    private fun drawCheckIcon(canvas: Canvas, cx: Float, cy: Float) {
        canvas.drawCircle(cx, cy, 9.5f, arrowCirclePaint)
        val p = Path().apply {
            moveTo(cx - 4.5f, cy + 0.5f)
            lineTo(cx - 1.2f, cy + 3.8f)
            lineTo(cx + 5.2f, cy - 3.5f)
        }
        val checkPaint = Paint(iconPaint).apply {
            color = Color.rgb(27, 94, 32)
            strokeWidth = 2.6f
        }
        canvas.drawPath(p, checkPaint)
    }

    private fun trimToWidth(text: String, paint: Paint, maxWidth: Float): String {
        if (paint.measureText(text) <= maxWidth) return text
        var end = text.length
        while (end > 1 && paint.measureText(text.substring(0, end) + "..") > maxWidth) {
            end--
        }
        return text.substring(0, end) + ".."
    }

    private fun drawTurnIcon(canvas: Canvas, key: String, cx: Float, cy: Float) {
        val k = key.lowercase(Locale.US)
        val p = Path()
        when {
            k.contains("arrive") -> {
                canvas.drawCircle(cx, cy, 7f, iconPaint)
                canvas.drawCircle(cx, cy, 2.5f, iconFillPaint)
            }
            k.contains("uturn") -> {
                p.moveTo(cx + 4.5f, cy + 9f)
                p.lineTo(cx + 4.5f, cy - 2f)
                p.arcTo(RectF(cx - 4.5f, cy - 8f, cx + 4.5f, cy + 2f), 0f, -180f, false)
                p.lineTo(cx - 4.5f, cy + 5f)
                canvas.drawPath(p, iconPaint)
                drawArrowHead(canvas, cx - 4.5f, cy + 8f, 180f)
            }
            k.contains("roundabout") || k.contains("rotary") -> {
                canvas.drawCircle(cx, cy + 1f, 5f, iconPaint)
                canvas.drawLine(cx, cy + 6f, cx, cy + 10f, iconPaint)
                canvas.drawLine(cx, cy - 4f, cx, cy - 9f, iconPaint)
                drawArrowHead(canvas, cx, cy - 10f, 0f)
            }
            k.contains("sharp left") -> {
                p.moveTo(cx + 4.5f, cy + 9f)
                p.lineTo(cx + 4.5f, cy - 5f)
                p.lineTo(cx - 5f, cy + 3f)
                canvas.drawPath(p, iconPaint)
                drawArrowHead(canvas, cx - 7f, cy + 5f, 225f)
            }
            k.contains("sharp right") -> {
                p.moveTo(cx - 4.5f, cy + 9f)
                p.lineTo(cx - 4.5f, cy - 5f)
                p.lineTo(cx + 5f, cy + 3f)
                canvas.drawPath(p, iconPaint)
                drawArrowHead(canvas, cx + 7f, cy + 5f, 135f)
            }
            k.contains("slight left") -> {
                p.moveTo(cx + 3.5f, cy + 9f)
                p.lineTo(cx + 3.5f, cy + 1f)
                p.lineTo(cx - 4.5f, cy - 7f)
                canvas.drawPath(p, iconPaint)
                drawArrowHead(canvas, cx - 6f, cy - 8.5f, 315f)
            }
            k.contains("slight right") -> {
                p.moveTo(cx - 3.5f, cy + 9f)
                p.lineTo(cx - 3.5f, cy + 1f)
                p.lineTo(cx + 4.5f, cy - 7f)
                canvas.drawPath(p, iconPaint)
                drawArrowHead(canvas, cx + 6f, cy - 8.5f, 45f)
            }
            k.contains("left") -> {
                p.moveTo(cx + 4.5f, cy + 9f)
                p.lineTo(cx + 4.5f, cy - 1.5f)
                p.quadTo(cx + 4.5f, cy - 5f, cx + 1f, cy - 5f)
                p.lineTo(cx - 5f, cy - 5f)
                canvas.drawPath(p, iconPaint)
                drawArrowHead(canvas, cx - 7.5f, cy - 5f, 270f)
            }
            k.contains("right") -> {
                p.moveTo(cx - 4.5f, cy + 9f)
                p.lineTo(cx - 4.5f, cy - 1.5f)
                p.quadTo(cx - 4.5f, cy - 5f, cx - 1f, cy - 5f)
                p.lineTo(cx + 5f, cy - 5f)
                canvas.drawPath(p, iconPaint)
                drawArrowHead(canvas, cx + 7.5f, cy - 5f, 90f)
            }
            else -> {
                canvas.drawLine(cx, cy + 9f, cx, cy - 6.5f, iconPaint)
                drawArrowHead(canvas, cx, cy - 9f, 0f)
            }
        }
    }

    private fun drawArrowHead(canvas: Canvas, tipX: Float, tipY: Float, angleDeg: Float) {
        canvas.save()
        canvas.translate(tipX, tipY)
        canvas.rotate(angleDeg)
        val head = Path().apply {
            moveTo(0f, -2f)
            lineTo(4.2f, 4.2f)
            lineTo(-4.2f, 4.2f)
            close()
        }
        canvas.drawPath(head, iconFillPaint)
        canvas.restore()
    }
}
