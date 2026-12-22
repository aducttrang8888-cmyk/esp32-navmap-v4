package com.esp32.navmapv4

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.Collections
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.Executors
import kotlin.math.floor

object SharedTileStore {
    private const val MAX_DISK_BYTES = 50L * 1024L * 1024L
    private const val MAX_AGE_MS = 14L * 24L * 3600L * 1000L

    // 72 o RGB_565 = ~9 MB RAM dung chung toan app (giam 80% RAM & tranh giat GC tren A04)
    private val cache = object : LruCache<String, Bitmap>(72) {}
    private val inFlight = Collections.synchronizedSet(HashSet<String>())
    private val uiListeners = CopyOnWriteArraySet<() -> Unit>()
    private val liveExecutor = Executors.newFixedThreadPool(3)
    private val prefetchExecutor = Executors.newFixedThreadPool(2)

    @Volatile
    private var diskDir: File? = null
    @Volatile
    private var initialized = false
    @Volatile
    var loadedCount: Int = 0
        private set

    fun init(context: Context) {
        if (initialized) return
        synchronized(this) {
            if (initialized) return
            val dir = File(context.applicationContext.cacheDir, "navmap_v4_tiles")
            diskDir = dir
            initialized = true
            prefetchExecutor.execute {
                try {
                    if (!dir.exists()) dir.mkdirs()
                    trimDiskCacheIfNeeded(dir)
                } catch (_: Exception) {}
            }
        }
    }

    fun addUiListener(listener: () -> Unit) {
        uiListeners.add(listener)
    }

    fun removeUiListener(listener: () -> Unit) {
        uiListeners.remove(listener)
    }

    fun getTile(z: Int, x: Int, y: Int, mapStyle: Int): Bitmap? {
        val maxTile = 1 shl z
        if (y < 0 || y >= maxTile) return null
        val wrappedX = ((x % maxTile) + maxTile) % maxTile

        val bucket = bucketFor(mapStyle)
        val key = "$bucket/$z/$wrappedX/$y"

        cache.get(key)?.let { if (!it.isRecycled) return it }

        if (inFlight.add(key)) {
            liveExecutor.execute {
                try {
                    val bmp = loadOrDownloadTile(bucket, z, wrappedX, y, decodeToRam = true)
                    if (bmp != null) {
                        cache.put(key, bmp)
                        loadedCount++
                        for (cb in uiListeners) {
                            try { cb.invoke() } catch (_: Exception) {}
                        }
                    }
                } catch (_: Exception) {
                } finally {
                    inFlight.remove(key)
                }
            }
        }
        return null
    }

    // Tai truoc toi da 32 o ban do doc theo tuyen vao Disk Cache truoc khi ra duong
    fun prefetchRouteTiles(points: List<LatLon>, zoom: Int, mapStyle: Int) {
        val dir = diskDir ?: return
        if (points.size < 2) return
        val bucket = bucketFor(mapStyle)
        val z = zoom.coerceIn(15, 17)

        prefetchExecutor.execute {
            try {
                val needed = LinkedHashSet<Pair<Int, Int>>()
                val step = (points.size / 36).coerceAtLeast(1)
                var i = 0
                while (i < points.size && needed.size < 32) {
                    val p = points[i]
                    val (wx, wy) = GeoMath.latLonToWorldPixel(p.lat, p.lon, z)
                    val tx = floor(wx / 256.0).toInt()
                    val ty = floor(wy / 256.0).toInt()
                    val maxTile = 1 shl z
                    if (ty in 0 until maxTile) {
                        val wxTile = ((tx % maxTile) + maxTile) % maxTile
                        needed.add(Pair(wxTile, ty))
                    }
                    i += step
                }
                for ((tx, ty) in needed) {
                    val f = File(dir, "$bucket/$z/$tx/$ty.tile")
                    if (f.exists() && f.length() > 100 && (System.currentTimeMillis() - f.lastModified()) <= MAX_AGE_MS) {
                        continue
                    }
                    val key = "$bucket/$z/$tx/$ty"
                    if (inFlight.add(key)) {
                        try {
                            loadOrDownloadTile(bucket, z, tx, ty, decodeToRam = false)
                        } finally {
                            inFlight.remove(key)
                        }
                        Thread.sleep(90)
                    }
                }
            } catch (_: Exception) {}
        }
    }

    private fun bucketFor(mapStyle: Int): String = when (mapStyle) {
        NavLiveConfig.STYLE_SATELLITE -> "sat"
        NavLiveConfig.STYLE_TERRAIN -> "topo"
        else -> "osm"
    }

    private fun loadOrDownloadTile(bucket: String, z: Int, x: Int, y: Int, decodeToRam: Boolean): Bitmap? {
        val file = diskDir?.let { File(it, "$bucket/$z/$x/$y.tile") }
        val opts = BitmapFactory.Options().apply {
            inPreferredConfig = Bitmap.Config.RGB_565
        }

        if (file != null && file.exists()) {
            val age = System.currentTimeMillis() - file.lastModified()
            if (age <= MAX_AGE_MS && file.length() > 100) {
                return if (decodeToRam) BitmapFactory.decodeFile(file.absolutePath, opts) else null
            }
        }

        val bytes = downloadTileBytes(bucket, z, x, y) ?: return null
        if (bytes.size <= 100) return null
        if (file != null) saveBytes(file, bytes)
        return if (decodeToRam) BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts) else null
    }

    private fun downloadTileBytes(bucket: String, z: Int, x: Int, y: Int): ByteArray? {
        return when (bucket) {
            "sat" -> {
                httpGetBytes("https://server.arcgisonline.com/ArcGIS/rest/services/World_Imagery/MapServer/tile/$z/$y/$x")
            }
            "topo" -> {
                httpGetBytes("https://server.arcgisonline.com/ArcGIS/rest/services/World_Topo_Map/MapServer/tile/$z/$y/$x")
                    ?: if (z <= 17) httpGetBytes("https://a.tile.opentopomap.org/$z/$x/$y.png") else null
            }
            else -> {
                httpGetBytes("https://tile.openstreetmap.org/$z/$x/$y.png")
                    ?: httpGetBytes("https://server.arcgisonline.com/ArcGIS/rest/services/World_Street_Map/MapServer/tile/$z/$y/$x")
                    ?: httpGetBytes("https://a.tile.openstreetmap.fr/osmfr/$z/$x/$y.png")
            }
        }
    }

    private fun httpGetBytes(urlStr: String): ByteArray? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                connectTimeout = 5000
                readTimeout = 5000
                setRequestProperty("User-Agent", "ESP32NavMapV4/4.1 (Android; DIY-Student)")
                setRequestProperty("Accept", "image/png,image/jpeg,image/*")
            }
            if (conn.responseCode != 200) return null
            val ct = conn.contentType.orEmpty().lowercase()
            if (ct.isNotEmpty() && !ct.startsWith("image/")) return null
            conn.inputStream.use { input ->
                val out = ByteArrayOutputStream(16384)
                val buf = ByteArray(4096)
                var n: Int
                while (input.read(buf).also { n = it } != -1) {
                    out.write(buf, 0, n)
                }
                out.toByteArray()
            }
        } catch (_: Exception) {
            null
        } finally {
            conn?.disconnect()
        }
    }

    private fun saveBytes(file: File, bytes: ByteArray) {
        try {
            file.parentFile?.mkdirs()
            val tmp = File(file.parentFile, "${file.name}.tmp")
            FileOutputStream(tmp).use { it.write(bytes) }
            tmp.renameTo(file)
        } catch (_: Exception) {}
    }

    private fun trimDiskCacheIfNeeded(root: File) {
        val allFiles = ArrayList<File>()
        fun walk(f: File) {
            val kids = f.listFiles() ?: return
            for (k in kids) {
                if (k.isDirectory) walk(k) else allFiles.add(k)
            }
        }
        walk(root)
        var total = 0L
        for (f in allFiles) total += f.length()
        if (total <= MAX_DISK_BYTES) return
        allFiles.sortBy { it.lastModified() }
        val target = (MAX_DISK_BYTES * 0.75).toLong()
        for (f in allFiles) {
            if (total <= target) break
            val len = f.length()
            if (f.delete()) total -= len
        }
    }
}
