package com.landesk.client.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.view.Gravity
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.FileProvider
import com.landesk.client.stream.StreamPerfLogger
import java.util.Locale

/**
 * Unified Modern Flat 2D Performance Diagnostic Log Viewer & Exporter.
 * Shared across RemoteDesktopActivity (DARK theme) and HomeActivity (LIGHT theme) —
 * zero stock Android AlertDialog chrome and zero skeuomorphic emojis!
 */
object PerfLogDialog {
    private const val MAX_CLIPBOARD_CHARS = 48_000

    fun show(context: Context, theme: ModernDialogTheme) {
        val p = ModernFlatDialog.palette(theme)
        val root = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }

        // Top summary bar + manual refresh pill
        val topBar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, context.dp(8))
        }
        val txtCount = TextView(context).apply {
            textSize = 12f
            setTextColor(p.mutedColor)
        }
        topBar.addView(txtCount, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        val txtLog = TextView(context).apply {
            textSize = 10f
            typeface = Typeface.MONOSPACE
            setTextColor(if (theme == ModernDialogTheme.DARK) Color.parseColor("#E2E8F0") else Color.parseColor("#1E293B"))
            setTextIsSelectable(true)
            setLineSpacing(context.dp(2).toFloat(), 1f)
            setPadding(context.dp(10), context.dp(10), context.dp(10), context.dp(10))
        }
        val hScroll = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = true
            addView(txtLog, ViewGroup.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        val vScroll = ScrollView(context).apply {
            isVerticalScrollBarEnabled = true
            background = context.roundedBg(p.inputBg, 12, p.surfaceBorder, 1)
            addView(hScroll, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }

        fun refreshPreview() {
            val totalLines = StreamPerfLogger.getLineCount(context)
            val recent = StreamPerfLogger.getRecentLogText(context, maxLines = 180)
            txtCount.text = if (totalLines > 0) {
                "已自动记录 $totalLines 行（预览最新 180 行，导出包含全部）"
            } else {
                "暂无日志记录 · 进入远程控制后每秒自动记录"
            }
            txtLog.text = if (recent.isNotBlank()) {
                recent
            } else {
                "尚未记录到远控性能日志。\n\n使用方法：\n1. 进入电脑远程桌面，按平时 4K 卡顿场景操作 10~15 秒\n2. 点击「一键复制」或「分享 .txt」即可发回排查根因"
            }
            vScroll.post { vScroll.fullScroll(ScrollView.FOCUS_DOWN) }
        }

        val btnRefresh = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = context.roundedBg(p.neutralBtnBg, 9, p.surfaceBorder)
            setPadding(context.dp(10), context.dp(5), context.dp(10), context.dp(5))
            setOnClickListener {
                refreshPreview()
                Toast.makeText(context, "已刷新最新性能日志", Toast.LENGTH_SHORT).show()
            }
            addView(
                FlatIconView(context, FlatIcon.REFRESH_ARROW, p.bodyColor, 1.8f),
                LinearLayout.LayoutParams(context.dp(13), context.dp(13)).apply { rightMargin = context.dp(4) }
            )
            addView(TextView(context).apply {
                text = "刷新"
                textSize = 11.5f
                setTypeface(null, Typeface.BOLD)
                setTextColor(p.bodyColor)
            })
        }
        topBar.addView(btnRefresh)
        root.addView(topBar)

        val logBoxHeight = minOf((context.resources.displayMetrics.heightPixels * 0.42f).toInt(), context.dp(270))
        root.addView(
            vScroll,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, logBoxHeight).apply {
                bottomMargin = context.dp(12)
            }
        )

        // 3 Crisp Flat 2D Action Buttons: [一键复制] [分享 .txt] [存到下载]
        fun makeActionChip(icon: FlatIcon, label: String, bg: Int, fg: Int, border: Int?, onClick: () -> Unit): LinearLayout {
            return LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
                background = context.roundedBg(bg, 11, border, 1)
                setPadding(context.dp(8), context.dp(10), context.dp(8), context.dp(10))
                setOnClickListener { onClick() }
                addView(
                    FlatIconView(context, icon, fg, 1.85f),
                    LinearLayout.LayoutParams(context.dp(15), context.dp(15)).apply { rightMargin = context.dp(5) }
                )
                addView(TextView(context).apply {
                    text = label
                    textSize = 12.2f
                    setTypeface(null, Typeface.BOLD)
                    setTextColor(fg)
                    maxLines = 1
                })
            }
        }

        val actionRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        actionRow.addView(
            makeActionChip(FlatIcon.COPY, "一键复制", p.accent, Color.WHITE, null) {
                copyLogToClipboard(context)
            },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = context.dp(7) }
        )
        actionRow.addView(
            makeActionChip(
                FlatIcon.UPLOAD_ARROW,
                "分享 .txt",
                p.accentSoftBg,
                if (theme == ModernDialogTheme.DARK) Color.parseColor("#93C5FD") else p.accent,
                if (theme == ModernDialogTheme.DARK) Color.parseColor("#3B82F6") else Color.parseColor("#BFDBFE")
            ) {
                shareLogFile(context)
            },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = context.dp(7) }
        )
        actionRow.addView(
            makeActionChip(FlatIcon.DOWNLOAD_ARROW, "存到下载", p.neutralBtnBg, p.neutralBtnText, p.surfaceBorder) {
                val savedPath = StreamPerfLogger.exportToDownloads(context)
                if (savedPath != null) {
                    Toast.makeText(context, "已导出至：$savedPath", Toast.LENGTH_LONG).show()
                } else {
                    Toast.makeText(context, "当前暂无日志可导出，请先连入电脑几秒", Toast.LENGTH_SHORT).show()
                }
            },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        )
        root.addView(actionRow)

        refreshPreview()

        ModernFlatDialog.showCustom(
            context = context,
            theme = theme,
            title = "性能诊断日志",
            subtitle = "全链路实时记录网络・硬解・面板刷新率・液态玻璃耗时",
            icon = FlatIcon.SPEED_GAUGE,
            contentView = root,
            neutralLabel = "清空日志",
            onNeutral = {
                StreamPerfLogger.clearLog(context)
                refreshPreview()
                Toast.makeText(context, "诊断日志已清空，现在可开始新一轮录制", Toast.LENGTH_SHORT).show()
            },
            negativeLabel = "关闭",
            maxWidthDp = 540
        )
    }

    private fun copyLogToClipboard(context: Context) {
        val full = StreamPerfLogger.getFullLogText(context)
        if (full.isBlank()) {
            Toast.makeText(context, "当前暂无日志可复制，请先进入远程桌面录制几秒", Toast.LENGTH_SHORT).show()
            return
        }
        val toCopy = trimForClipboard(full)
        try {
            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            cm?.setPrimaryClip(ClipData.newPlainText("LanDesk 性能诊断日志", toCopy))
            val kb = toCopy.toByteArray(Charsets.UTF_8).size / 1024f
            Toast.makeText(
                context,
                String.format(Locale.US, "已复制诊断日志 (%.1f KB)，可直接粘贴发给我", kb),
                Toast.LENGTH_LONG
            ).show()
        } catch (e: Exception) {
            Toast.makeText(context, "复制失败，请点击「分享 .txt」发送文件 (${e.message})", Toast.LENGTH_LONG).show()
        }
    }

    private fun shareLogFile(context: Context) {
        val file = StreamPerfLogger.prepareShareFile(context)
        if (file == null || !file.exists()) {
            Toast.makeText(context, "当前暂无日志可分享，请先进入远程桌面录制几秒", Toast.LENGTH_SHORT).show()
            return
        }
        try {
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_SUBJECT, "LanDesk 手机端性能诊断日志")
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            context.startActivity(Intent.createChooser(intent, "分享 LanDesk 性能诊断日志 (.txt)"))
        } catch (e: Exception) {
            Toast.makeText(context, "调用系统分享失败，已尝试改存下载目录 (${e.message})", Toast.LENGTH_LONG).show()
            val saved = StreamPerfLogger.exportToDownloads(context)
            if (saved != null) {
                Toast.makeText(context, "已导出至：$saved", Toast.LENGTH_LONG).show()
            }
        }
    }

    /**
     * Prevents Android Binder TransactionTooLargeException when copying very long sessions,
     * while ALWAYS preserving the latest session's hardware/device/decoder header lines.
     */
    internal fun trimForClipboard(fullText: String, maxChars: Int = MAX_CLIPBOARD_CHARS): String {
        if (fullText.length <= maxChars) return fullText
        val marker = "==================== LANDESK PERF SESSION"
        val lastSessionIdx = fullText.lastIndexOf(marker)
        if (lastSessionIdx >= 0 && fullText.length - lastSessionIdx <= maxChars) {
            return fullText.substring(lastSessionIdx)
        }
        val tailStart = (fullText.length - maxChars).coerceAtLeast(0)
        val nl = fullText.indexOf('\n', tailStart)
        val body = if (nl in tailStart until fullText.length - 1) fullText.substring(nl + 1) else fullText.substring(tailStart)
        return "...(较早日志已截断，完整版请点击「分享 .txt」)...\n$body"
    }
}
