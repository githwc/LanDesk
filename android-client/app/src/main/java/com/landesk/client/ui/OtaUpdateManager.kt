package com.landesk.client.ui

import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.FileProvider
import com.landesk.client.protocol.ProtocolConstants
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean

data class AndroidOtaManifest(
    val version: String,
    val versionCode: Int,
    val changelog: String,
    val apkFilename: String,
    val apkUrl: String,
    val apkSize: Long,
    val apkSha256: String
)

/**
 * Optional Self-Hosted OTA Auto-Update Manager for LanDesk Android Client:
 * - Queries http://<self-hosted-server>:<port>/ota/latest.json when configured (silently disabled when blank)
 * - Shows crisp flat light update sheet when newer version is available
 * - Downloads APK with real-time progress bar + SHA-256 verification + auto-cleanup of old cached APKs
 * - Launches system PackageInstaller cleanly via FileProvider!
 */
object OtaUpdateManager {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val checkInFlight = AtomicBoolean(false)

    val defaultManifestUrl: String
        get() = if (ProtocolConstants.BUILTIN_RELAY_HOST.isBlank()) ""
            else "http://${ProtocolConstants.BUILTIN_RELAY_HOST}:${ProtocolConstants.BUILTIN_RELAY_PORT}/ota/latest.json"

    fun isNewerVersion(remoteVersion: String, localVersion: String): Boolean {
        val r = parseParts(remoteVersion)
        val l = parseParts(localVersion)
        val n = maxOf(r.size, l.size)
        for (i in 0 until n) {
            val rv = r.getOrElse(i) { 0 }
            val lv = l.getOrElse(i) { 0 }
            if (rv != lv) return rv > lv
        }
        return false
    }

    private fun parseParts(raw: String): IntArray {
        val clean = raw.trim().removePrefix("v").removePrefix("V").substringBefore("-").substringBefore("+")
        return clean.split(".").map { it.toIntOrNull() ?: 0 }.toIntArray()
    }

    fun getLocalVersionInfo(context: Context): Pair<String, Int> {
        return try {
            val pm = context.packageManager
            val pi = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getPackageInfo(context.packageName, android.content.pm.PackageManager.PackageInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                pm.getPackageInfo(context.packageName, 0)
            }
            val code = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) pi.longVersionCode.toInt() else {
                @Suppress("DEPRECATION") pi.versionCode
            }
            (pi.versionName ?: "6.3.0") to code
        } catch (_: Exception) {
            "6.3.0" to 6300
        }
    }

    fun checkForUpdate(activity: Activity, userInitiated: Boolean, manifestUrl: String = defaultManifestUrl) {
        if (manifestUrl.isBlank()) {
            if (userInitiated) {
                Toast.makeText(activity, "未配置自建 OTA 更新服务器，请前往 GitHub Releases 获取最新版", Toast.LENGTH_SHORT).show()
            }
            return
        }
        if (!checkInFlight.compareAndSet(false, true)) return
        val (localVer, localCode) = getLocalVersionInfo(activity)
        if (userInitiated) {
            Toast.makeText(activity, "正在检查最新版本...", Toast.LENGTH_SHORT).show()
        }

        Thread({
            try {
                val conn = (URL(manifestUrl).openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = 8000
                    readTimeout = 8000
                    setRequestProperty("Cache-Control", "no-cache")
                }
                val code = conn.responseCode
                if (code !in 200..299) {
                    conn.disconnect()
                    notifyError(activity, userInitiated, "更新服务器响应 HTTP $code")
                    return@Thread
                }
                val body = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                conn.disconnect()

                val root = JSONObject(body)
                val remoteVer = root.optString("version", "").trim()
                val remoteCode = root.optInt("versionCode", 0)
                val changelog = root.optString("changelog", "")
                val andObj = root.optJSONObject("android")
                val apkUrl = andObj?.optString("url", "")?.trim().orEmpty()
                val apkName = andObj?.optString("filename", "LanDesk-Client-$remoteVer.apk")?.trim().orEmpty()
                val apkSize = andObj?.optLong("size", 0L) ?: 0L
                val apkSha = andObj?.optString("sha256", "")?.trim().orEmpty()

                if (remoteVer.isEmpty() || apkUrl.isEmpty()) {
                    notifyError(activity, userInitiated, "更新清单内容不完整")
                    return@Thread
                }

                val hasUpdate = isNewerVersion(remoteVer, localVer) || (remoteCode > localCode && remoteVer != localVer)
                val manifest = AndroidOtaManifest(remoteVer, remoteCode, changelog, apkName, apkUrl, apkSize, apkSha)

                mainHandler.post {
                    if (activity.isFinishing || activity.isDestroyed) return@post
                    if (hasUpdate) {
                        showUpdateDialog(activity, localVer, manifest)
                    } else if (userInitiated) {
                        Toast.makeText(activity, "当前已是最新版本 (v$localVer)", Toast.LENGTH_SHORT).show()
                    }
                }
            } catch (ex: Exception) {
                notifyError(activity, userInitiated, ex.message ?: "网络连接失败")
            } finally {
                checkInFlight.set(false)
            }
        }, "LanDesk-AndroidOtaCheck").start()
    }

    private fun notifyError(activity: Activity, userInitiated: Boolean, msg: String) {
        if (!userInitiated) return
        mainHandler.post {
            if (!activity.isFinishing && !activity.isDestroyed) {
                Toast.makeText(activity, "检查更新失败：$msg", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun showUpdateDialog(activity: Activity, localVer: String, manifest: AndroidOtaManifest) {
        val density = activity.resources.displayMetrics.density
        fun dp(v: Int) = (v * density + 0.5f).toInt()

        val dialog = Dialog(activity).apply {
            requestWindowFeature(Window.FEATURE_NO_TITLE)
            setCancelable(true)
            setCanceledOnTouchOutside(true)
        }

        val card = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(22), dp(20), dp(22), dp(20))
            background = GradientDrawable().apply {
                setColor(Color.WHITE)
                cornerRadius = dp(18).toFloat()
            }
        }

        card.addView(TextView(activity).apply {
            text = "发现 LanDesk 新版本"
            textSize = 18f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#141820"))
        })

        val sizeLabel = if (manifest.apkSize > 0) String.format(" · %.1f MB", manifest.apkSize / (1024.0 * 1024.0)) else ""
        card.addView(TextView(activity).apply {
            text = "当前 v$localVer  →  最新 v${manifest.version}$sizeLabel"
            textSize = 12.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#2563EB"))
            setPadding(0, dp(6), 0, dp(12))
        })

        val notesBox = TextView(activity).apply {
            text = manifest.changelog.ifBlank { "性能优化与体验升级，推荐一键从自建更新服务器更新。" }
            textSize = 13f
            setTextColor(Color.parseColor("#4B5565"))
            setLineSpacing(dp(3).toFloat(), 1f)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#F6F8FC"))
                cornerRadius = dp(12).toFloat()
                setStroke(dp(1), Color.parseColor("#EAEFF5"))
            }
        }
        card.addView(notesBox, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(14)
        })

        val statusTxt = TextView(activity).apply {
            text = ""
            textSize = 12f
            setTextColor(Color.parseColor("#4B5565"))
            visibility = View.GONE
        }
        card.addView(statusTxt, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(6)
        })

        val progressBar = ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = 0
            visibility = View.GONE
        }
        card.addView(progressBar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(8)).apply {
            bottomMargin = dp(14)
        })

        val btnRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val cancelled = AtomicBoolean(false)
        val downloading = AtomicBoolean(false)

        val btnLater = TextView(activity).apply {
            text = "暂不更新"
            textSize = 14f
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#4B5565"))
            setPadding(dp(12), dp(11), dp(12), dp(11))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#F1F5F9"))
                cornerRadius = dp(11).toFloat()
            }
            setOnClickListener {
                cancelled.set(true)
                dialog.dismiss()
            }
        }

        val btnUpdate = TextView(activity).apply {
            text = "立即更新"
            textSize = 14f
            setTypeface(null, Typeface.BOLD)
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setPadding(dp(12), dp(11), dp(12), dp(11))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#2563EB"))
                cornerRadius = dp(11).toFloat()
            }
        }

        btnUpdate.setOnClickListener {
            if (!downloading.compareAndSet(false, true)) return@setOnClickListener
            dialog.setCancelable(false)
            btnUpdate.isEnabled = false
            btnUpdate.alpha = 0.65f
            btnUpdate.text = "下载中..."
            btnLater.text = "取消"
            statusTxt.visibility = View.VISIBLE
            statusTxt.text = "正在从自建更新服务器高速下载..."
            progressBar.visibility = View.VISIBLE
            progressBar.progress = 0

            Thread({
                try {
                    val apkFile = downloadApk(activity, manifest, cancelled) { dl, tot, bps ->
                        mainHandler.post {
                            if (!dialog.isShowing) return@post
                            val pct = if (tot > 0) ((dl * 100L) / tot).toInt().coerceIn(0, 100) else 0
                            progressBar.progress = pct
                            val spd = if (bps >= 1024 * 1024) String.format("%.1f MB/s", bps / (1024.0 * 1024.0))
                            else String.format("%.0f KB/s", bps / 1024.0)
                            val dlMb = String.format("%.1f", dl / (1024.0 * 1024.0))
                            val totMb = if (tot > 0) String.format("/%.1f MB", tot / (1024.0 * 1024.0)) else " MB"
                            statusTxt.text = "下载中 $pct% · $dlMb$totMb ($spd)"
                        }
                    }
                    if (cancelled.get()) return@Thread
                    mainHandler.post {
                        if (dialog.isShowing) dialog.dismiss()
                        installApk(activity, apkFile)
                    }
                } catch (ex: Exception) {
                    if (cancelled.get()) return@Thread
                    mainHandler.post {
                        downloading.set(false)
                        dialog.setCancelable(true)
                        btnUpdate.isEnabled = true
                        btnUpdate.alpha = 1f
                        btnUpdate.text = "重试下载"
                        btnLater.text = "关闭"
                        statusTxt.setTextColor(Color.parseColor("#EF4444"))
                        statusTxt.text = "下载失败：${ex.message ?: "请检查网络"}"
                    }
                }
            }, "LanDesk-AndroidOtaDownload").start()
        }

        btnRow.addView(btnLater, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(10) })
        btnRow.addView(btnUpdate, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.4f))
        card.addView(btnRow)

        dialog.setContentView(card)
        dialog.window?.let { w ->
            w.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            val widthPx = (activity.resources.displayMetrics.widthPixels * 0.88f).toInt().coerceAtMost(dp(400))
            w.setLayout(widthPx, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        dialog.show()
    }

    private fun downloadApk(
        context: Context,
        manifest: AndroidOtaManifest,
        cancelled: AtomicBoolean,
        onProgress: (Long, Long, Double) -> Unit
    ): File {
        val dir = File(context.cacheDir, "ota_updates").apply { mkdirs() }
        val safeName = manifest.apkFilename.replace(Regex("[^A-Za-z0-9._-]"), "_").ifBlank { "LanDesk-Client-Latest.apk" }
        // Auto-delete older downloaded APKs
        dir.listFiles()?.forEach { f ->
            if (f.name != safeName) runCatching { f.delete() }
        }

        val finalFile = File(dir, safeName)
        if (finalFile.exists() && manifest.apkSha256.isNotBlank() && sha256Hex(finalFile).equals(manifest.apkSha256, ignoreCase = true)) {
            val sz = finalFile.length()
            onProgress(sz, sz, 0.0)
            return finalFile
        }

        val tmpFile = File(dir, "$safeName.tmp")
        runCatching { if (tmpFile.exists()) tmpFile.delete() }

        val conn = (URL(manifest.apkUrl).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 10_000
            readTimeout = 20_000
        }
        val code = conn.responseCode
        if (code !in 200..299) {
            conn.disconnect()
            throw IllegalStateException("服务器返回 HTTP $code")
        }

        val total = conn.contentLengthLong.takeIf { it > 0 } ?: manifest.apkSize
        val startNs = System.nanoTime()
        var lastUiMs = 0L
        var downloaded = 0L

        conn.inputStream.use { inp ->
            FileOutputStream(tmpFile).use { out ->
                val buf = ByteArray(32768)
                while (true) {
                    if (cancelled.get()) throw InterruptedException("已取消下载")
                    val n = inp.read(buf)
                    if (n <= 0) break
                    out.write(buf, 0, n)
                    downloaded += n
                    val nowMs = System.currentTimeMillis()
                    if (nowMs - lastUiMs >= 100L || (total > 0 && downloaded >= total)) {
                        lastUiMs = nowMs
                        val sec = ((System.nanoTime() - startNs) / 1_000_000_000.0).coerceAtLeast(0.05)
                        onProgress(downloaded, total, downloaded / sec)
                    }
                }
            }
        }
        conn.disconnect()

        if (manifest.apkSha256.isNotBlank()) {
            val actual = sha256Hex(tmpFile)
            if (!actual.equals(manifest.apkSha256, ignoreCase = true)) {
                runCatching { tmpFile.delete() }
                throw IllegalStateException("APK SHA-256 校验失败，请重试")
            }
        }

        if (finalFile.exists()) runCatching { finalFile.delete() }
        if (!tmpFile.renameTo(finalFile)) {
            tmpFile.copyTo(finalFile, overwrite = true)
            runCatching { tmpFile.delete() }
        }
        return finalFile
    }

    private fun installApk(activity: Activity, apkFile: File) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !activity.packageManager.canRequestPackageInstalls()) {
                Toast.makeText(activity, "请允许 LanDesk 安装应用更新，返回后再次点击立即更新", Toast.LENGTH_LONG).show()
                val permIntent = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${activity.packageName}"))
                activity.startActivity(permIntent)
                return
            }
            val uri = FileProvider.getUriForFile(activity, "${activity.packageName}.fileprovider", apkFile)
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            activity.startActivity(intent)
        } catch (ex: Exception) {
            Toast.makeText(activity, "调起系统安装器失败：${ex.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun sha256Hex(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { fis ->
            val buf = ByteArray(32768)
            while (true) {
                val n = fis.read(buf)
                if (n <= 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }
}
