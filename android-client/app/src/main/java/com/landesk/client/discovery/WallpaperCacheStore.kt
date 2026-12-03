package com.landesk.client.discovery

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import java.io.File

/**
 * Local disk + in-memory LRU cache for each PC's real desktop wallpaper thumbnail (JPEG).
 * Allows HomeActivity cards & secondary detail banners to show each Windows PC's actual
 * desktop wallpaper instantly (even while offline!) with zero scroll stutter.
 */
object WallpaperCacheStore {
    private val memCache = object : LruCache<String, Bitmap>(24 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }

    @Volatile private var legacyCleaned = false

    private fun dir(context: Context): File {
        val appCtx = context.applicationContext
        if (!legacyCleaned) {
            legacyCleaned = true
            try {
                // Purge old v3.6 480x270 low-res cache so phones immediately fetch fresh HD 1600x900 wallpapers!
                val oldDir = File(appCtx.filesDir, "wallpapers")
                if (oldDir.exists()) oldDir.deleteRecursively()
            } catch (_: Exception) {}
        }
        val d = File(appCtx.filesDir, "wallpapers_hd_v2")
        if (!d.exists()) d.mkdirs()
        return d
    }

    private fun keysFor(deviceId: String, ip: String, hostName: String): List<String> {
        val out = mutableListOf<String>()
        val normId = deviceId.trim().replace("-", "").replace(" ", "").uppercase()
        if (normId.isNotEmpty() && !normId.startsWith("TCP")) {
            out.add("id_${sanitize(normId)}")
        }
        val cleanIp = ip.trim()
        if (cleanIp.isNotEmpty() && cleanIp != "0.0.0.0") {
            out.add("ip_${sanitize(cleanIp)}")
        }
        val cleanName = hostName.trim().lowercase()
        if (cleanName.isNotEmpty() && cleanName != "windows pc" && !cleanName.startsWith("pc (")) {
            out.add("name_${sanitize(cleanName)}")
        }
        return out
    }

    private fun sanitize(raw: String): String {
        val sb = StringBuilder(raw.length)
        for (ch in raw) {
            if (ch.isLetterOrDigit() || ch == '_' || ch == '.') sb.append(ch) else sb.append('_')
        }
        return sb.toString().take(64)
    }

    fun getBitmap(context: Context, deviceId: String, ip: String, hostName: String): Bitmap? {
        val keys = keysFor(deviceId, ip, hostName)
        for (k in keys) {
            memCache.get(k)?.let { if (!it.isRecycled) return it }
        }
        val base = dir(context)
        for (k in keys) {
            val f = File(base, "$k.jpg")
            if (f.exists() && f.length() > 200) {
                try {
                    val opts = BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.ARGB_8888 }
                    val bmp = BitmapFactory.decodeFile(f.absolutePath, opts)
                    if (bmp != null) {
                        for (mk in keys) memCache.put(mk, bmp)
                        return bmp
                    }
                } catch (_: Exception) {}
            }
        }
        return null
    }

    fun saveJpeg(
        context: Context,
        deviceId: String,
        ip: String,
        hostName: String,
        jpegBytes: ByteArray
    ): Bitmap? {
        if (jpegBytes.size < 200) return null
        if ((jpegBytes[0].toInt() and 0xFF) != 0xFF || (jpegBytes[1].toInt() and 0xFF) != 0xD8) return null
        val bmp = try {
            val opts = BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.ARGB_8888 }
            BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes.size, opts)
        } catch (_: Exception) {
            null
        } ?: return null

        val keys = keysFor(deviceId, ip, hostName)
        val base = dir(context)
        for (k in keys) {
            memCache.put(k, bmp)
            try {
                File(base, "$k.jpg").writeBytes(jpegBytes)
            } catch (_: Exception) {}
        }
        return bmp
    }
}
