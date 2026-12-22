package com.esp32.navmapv4

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.Collections
import java.util.concurrent.Executors

class TileCacheManager(
    cacheRoot: File? = null,
    private val onTileLoaded: (() -> Unit)? = null
) {
    private val cache = object : LruCache<String, Bitmap>(110) {}
    private val inFlight = Collections.synchronizedSet(HashSet<String>())
    private val executor = Executors.newFixedThreadPool(4)
    private val diskDir: File? = cacheRoot?.let { File(it, "navmap_v4_tiles") }

    companion object {
        private const val MAX_DISK_BYTES = 50L * 1024L * 1024L
        private const val MAX_AGE_MS = 14L * 24L * 3600L * 1000L
    }

    @Volatile
    var loadedCount: Int = 0
        private set

    init {
        diskDir?.let { dir ->
            executor.execute {
                try {
                    if (!dir.exists()) dir.mkdirs()
                    trimDiskCacheIfNeeded(dir)
                } catch (_: Exception) {}
            }
        }
    }

    fun getTile(z: Int, x: Int, y: Int, mapStyle: Int): Bitmap? {
        val maxTile = 1 shl z
        if (y < 0 || y >= maxTile) return null
        val wrappedX = ((x % maxTile) + maxTile) % maxTile

        // Navy dung chung tile voi OSM mac dinh (doi mau bang ColorMatrix -> tiet kiem 4G & bo nho)
        val bucket = when (mapStyle) {
            NavLiveConfig.STYLE_SATELLITE -> "sat"
            NavLiveConfig.STYLE_TERRAIN -> "topo"
            else -> "osm"
        }
        val key = "$bucket/$z/$wrappedX/$y"

        cache.get(key)?.let { if (!it.isRecycled) return it }

        if (inFlight.add(key)) {
            executor.execute {
                try {
                    val file = diskDir?.let { File(it, "$bucket/$z/$wrappedX/$y.tile") }
                    var bmp: Bitmap? = null

                    // 1. Doc tu Disk Cache truoc (chay tuc thi, khong ton 4G)
                    if (file != null && file.exists()) {
                        val age = System.currentTimeMillis() - file.lastModified()
                        if (age <= MAX_AGE_MS && file.length() > 100) {
                            bmp = BitmapFactory.decodeFile(file.absolutePath)
                        }
                    }

                    // 2. Neu chua co tren may thi tai tu server mien phi
                    if (bmp == null) {
                        val bytes = downloadTileBytes(bucket, z, wrappedX, y)
                        if (bytes != null && bytes.size > 100) {
                            bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                            if (bmp != null && file != null) {
                                saveBytes(file, bytes)
                            }
                        }
                    }

                    if (bmp != null) {
                        cache.put(key, bmp)
                        loadedCount++
                        onTileLoaded?.invoke()
                    }
                } catch (_: Exception) {
                } finally {
                    inFlight.remove(key)
                }
            }
        }
        return null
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
                connectTimeout = 6000
                readTimeout = 6000
                setRequestProperty("User-Agent", "ESP32NavMapV4/4.0 (Android; DIY-Student)")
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

    fun shutdown() {
        executor.shutdownNow()
        cache.evictAll()
    }
}
