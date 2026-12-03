package com.landesk.client.ui

import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.widget.*
import android.widget.LinearLayout.HORIZONTAL
import android.widget.LinearLayout.VERTICAL
import com.landesk.client.stream.*

/**
 * Bidirectional Resumable File Transfer Dialog (Office Phase 2):
 * - Tab 1: Upload batch files from Phone -> PC
 * - Tab 2: Browse PC folders & batch download files from PC -> Phone
 * - Supports conflict policies (rename / resume / overwrite / skip), live progress bars, speed, pause/resume, cancel
 */
class FileTransferDialog(
    context: Context,
    private val manager: FileTransferManager,
    private val onPickPhoneFiles: (conflictPolicy: String, remoteDestDir: String) -> Unit
) : Dialog(context) {

    private var activeTab = 0 // 0 = Upload/Queue, 1 = Browse PC
    private var conflictPolicy = "resume" // "resume" | "rename" | "overwrite" | "skip"
    private var currentRemotePath = ""
    private var currentParentPath = ""
    private var currentEntries: List<RemoteFileEntry> = emptyList()
    private val selectedDownloadPaths = LinkedHashSet<String>()

    private lateinit var btnTabUpload: TextView
    private lateinit var btnTabBrowse: TextView
    private lateinit var uploadPanel: LinearLayout
    private lateinit var browsePanel: LinearLayout
    private lateinit var txtRemotePath: TextView
    private lateinit var btnGoParent: TextView
    private lateinit var btnDownloadSelected: Button
    private lateinit var remoteEntriesContainer: LinearLayout
    private lateinit var tasksContainer: LinearLayout
    private val policyViews = mutableMapOf<String, TextView>()

    init {
        requestWindowFeature(Window.FEATURE_NO_TITLE)
        setContentView(buildUi())
        window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        val dm = context.resources.displayMetrics
        val w = (dm.widthPixels * 0.88f).toInt().coerceAtMost(context.dp(680))
        val h = (dm.heightPixels * 0.86f).toInt().coerceAtMost(context.dp(560))
        window?.setLayout(w, h)

        manager.onDirectoryListing = { listing -> renderRemoteListing(listing) }
        manager.onTasksChanged = { tasks -> renderTasks(tasks) }
        setOnDismissListener {
            manager.onDirectoryListing = null
            manager.onTasksChanged = null
        }

        renderTasks(manager.getTasksSnapshot())
        switchTab(0)
    }

    private fun buildUi(): View {
        val root = LinearLayout(context).apply {
            orientation = VERTICAL
            background = context.roundedBg(Color.parseColor("#F5131824"), 20, Color.parseColor("#2B354A"))
            setPadding(context.dp(16), context.dp(14), context.dp(16), context.dp(14))
        }

        // Header bar (Unified Flat 2D icon badge + close button)
        val header = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val iconBadge = FrameLayout(context).apply {
            background = context.roundedBg(Color.parseColor("#1E3A5F"), 10)
            addView(FlatIconView(context, FlatIcon.FILE_TRANSFER, Color.parseColor("#38BDF8"), 1.85f),
                FrameLayout.LayoutParams(context.dp(18), context.dp(18), Gravity.CENTER))
        }
        header.addView(iconBadge, LinearLayout.LayoutParams(context.dp(34), context.dp(34)).apply { marginEnd = context.dp(10) })
        header.addView(TextView(context).apply {
            text = "双向文件传输 · 批量断点续传"
            textSize = 15.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val closeBtn = FrameLayout(context).apply {
            background = context.roundedBg(Color.parseColor("#1F2739"), 14)
            addView(FlatIconView(context, FlatIcon.CLOSE_X, Color.parseColor("#CBD5E1"), 1.85f),
                FrameLayout.LayoutParams(context.dp(14), context.dp(14), Gravity.CENTER))
            setOnClickListener { dismiss() }
        }
        header.addView(closeBtn, LinearLayout.LayoutParams(context.dp(28), context.dp(28)))
        root.addView(header, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = context.dp(10)
        })

        // Top Tabs: 发送到电脑 / 浏览并下载电脑文件
        val tabBar = LinearLayout(context).apply {
            orientation = HORIZONTAL
            background = context.roundedBg(Color.parseColor("#1B2232"), 11, Color.parseColor("#2B354A"))
            setPadding(context.dp(3), context.dp(3), context.dp(3), context.dp(3))
        }
        btnTabUpload = TextView(context).apply {
            text = "发送到电脑 & 队列"
            textSize = 12.5f
            setTypeface(null, Typeface.BOLD)
            gravity = Gravity.CENTER
            setPadding(context.dp(8), context.dp(8), context.dp(8), context.dp(8))
            setOnClickListener { switchTab(0) }
        }
        btnTabBrowse = TextView(context).apply {
            text = "浏览并下载电脑文件"
            textSize = 12.5f
            setTypeface(null, Typeface.BOLD)
            gravity = Gravity.CENTER
            setPadding(context.dp(8), context.dp(8), context.dp(8), context.dp(8))
            setOnClickListener {
                switchTab(1)
                if (currentEntries.isEmpty()) manager.browseRemoteDirectory(currentRemotePath)
            }
        }
        tabBar.addView(btnTabUpload, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        tabBar.addView(btnTabBrowse, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        root.addView(tabBar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = context.dp(8)
        })

        // Conflict Policy Selector Bar
        val policyRow = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        policyRow.addView(TextView(context).apply {
            text = "同名策略:"
            textSize = 11.5f
            setTextColor(Color.parseColor("#94A3B8"))
            setPadding(0, 0, context.dp(6), 0)
        })
        val policies = listOf(
            "resume" to "断点续传",
            "rename" to "自动重命名",
            "overwrite" to "覆盖",
            "skip" to "跳过"
        )
        for ((key, label) in policies) {
            val tv = TextView(context).apply {
                text = label
                textSize = 11f
                setPadding(context.dp(8), context.dp(4), context.dp(8), context.dp(4))
                setOnClickListener {
                    conflictPolicy = key
                    refreshPolicyStyles()
                }
            }
            policyViews[key] = tv
            policyRow.addView(tv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginEnd = context.dp(6)
            })
        }
        refreshPolicyStyles()
        root.addView(policyRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = context.dp(10)
        })

        // ==================== TAB 0: UPLOAD & TRANSFER QUEUE ====================
        uploadPanel = LinearLayout(context).apply { orientation = VERTICAL }

        val actionBar = LinearLayout(context).apply { orientation = HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val btnPick = Button(context).apply {
            text = "＋ 批量选择手机文件发送到电脑"
            textSize = 13f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
            background = context.roundedBg(Color.parseColor("#2F7CF6"), 10)
            setPadding(context.dp(14), context.dp(6), context.dp(14), context.dp(6))
            setOnClickListener { onPickPhoneFiles(conflictPolicy, "") }
        }
        actionBar.addView(btnPick, LinearLayout.LayoutParams(0, context.dp(40), 1f).apply { marginEnd = context.dp(8) })

        val btnClear = Button(context).apply {
            text = "清理已完成"
            textSize = 11.5f
            setTextColor(Color.parseColor("#CBD5E1"))
            background = context.roundedBg(Color.parseColor("#2D3342"), 10)
            setPadding(context.dp(10), context.dp(4), context.dp(10), context.dp(4))
            setOnClickListener { manager.clearFinished() }
        }
        actionBar.addView(btnClear, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, context.dp(40)))
        uploadPanel.addView(actionBar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = context.dp(8)
        })

        val taskScroll = ScrollView(context)
        tasksContainer = LinearLayout(context).apply { orientation = VERTICAL }
        taskScroll.addView(tasksContainer, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        uploadPanel.addView(taskScroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        root.addView(uploadPanel, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        // ==================== TAB 1: BROWSE PC & BATCH DOWNLOAD ====================
        browsePanel = LinearLayout(context).apply { orientation = VERTICAL; visibility = View.GONE }

        val pathBar = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = context.roundedBg(Color.parseColor("#262B37"), 9)
            setPadding(context.dp(8), context.dp(6), context.dp(8), context.dp(6))
        }
        btnGoParent = TextView(context).apply {
            text = "↑ 上级"
            textSize = 12f
            setTextColor(Color.parseColor("#93C5FD"))
            background = context.roundedBg(Color.parseColor("#333A4B"), 7)
            setPadding(context.dp(8), context.dp(4), context.dp(8), context.dp(4))
            setOnClickListener {
                selectedDownloadPaths.clear()
                updateDownloadBtn()
                manager.browseRemoteDirectory(currentParentPath)
            }
        }
        pathBar.addView(btnGoParent, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = context.dp(8) })

        txtRemotePath = TextView(context).apply {
            text = "电脑快捷目录与磁盘"
            textSize = 12f
            setTextColor(Color.parseColor("#E2E8F0"))
            maxLines = 1
        }
        pathBar.addView(txtRemotePath, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        val btnRefreshDir = TextView(context).apply {
            text = "刷新"
            textSize = 12f
            setTextColor(Color.parseColor("#38BDF8"))
            setPadding(context.dp(8), context.dp(4), context.dp(4), context.dp(4))
            setOnClickListener { manager.browseRemoteDirectory(currentRemotePath) }
        }
        pathBar.addView(btnRefreshDir)
        browsePanel.addView(pathBar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = context.dp(6)
        })

        val dirScroll = ScrollView(context)
        remoteEntriesContainer = LinearLayout(context).apply { orientation = VERTICAL }
        dirScroll.addView(remoteEntriesContainer, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        browsePanel.addView(dirScroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        btnDownloadSelected = Button(context).apply {
            text = "勾选电脑文件后批量下载到手机"
            textSize = 13f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
            background = context.roundedBg(Color.parseColor("#10B981"), 10)
            isEnabled = false
            alpha = 0.55f
            setOnClickListener {
                val chosen = currentEntries.filter { !it.isDir && selectedDownloadPaths.contains(it.fullPath) }
                if (chosen.isNotEmpty()) {
                    manager.enqueueDownloads(chosen, conflictPolicy)
                    selectedDownloadPaths.clear()
                    updateDownloadBtn()
                    switchTab(0)
                    Toast.makeText(context, "已加入 ${chosen.size} 个下载任务", Toast.LENGTH_SHORT).show()
                }
            }
        }
        browsePanel.addView(btnDownloadSelected, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, context.dp(40)).apply {
            topMargin = context.dp(8)
        })

        root.addView(browsePanel, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        return root
    }

    private fun switchTab(idx: Int) {
        activeTab = idx
        btnTabUpload.background = if (idx == 0) context.roundedBg(Color.parseColor("#2F7CF6"), 8) else null
        btnTabUpload.setTextColor(if (idx == 0) Color.WHITE else Color.parseColor("#94A3B8"))
        btnTabBrowse.background = if (idx == 1) context.roundedBg(Color.parseColor("#2F7CF6"), 8) else null
        btnTabBrowse.setTextColor(if (idx == 1) Color.WHITE else Color.parseColor("#94A3B8"))
        uploadPanel.visibility = if (idx == 0) View.VISIBLE else View.GONE
        browsePanel.visibility = if (idx == 1) View.VISIBLE else View.GONE
    }

    private fun refreshPolicyStyles() {
        for ((k, tv) in policyViews) {
            val active = k == conflictPolicy
            tv.background = context.roundedBg(if (active) Color.parseColor("#2563EB") else Color.parseColor("#2B3140"), 7)
            tv.setTextColor(if (active) Color.WHITE else Color.parseColor("#9CA3AF"))
        }
    }

    private fun updateDownloadBtn() {
        val cnt = selectedDownloadPaths.size
        btnDownloadSelected.isEnabled = cnt > 0
        btnDownloadSelected.alpha = if (cnt > 0) 1f else 0.55f
        btnDownloadSelected.text = if (cnt > 0) "批量下载所选 $cnt 个文件到手机" else "勾选电脑文件后批量下载到手机"
    }

    private fun stripLeadingEmoji(raw: String): String {
        return raw.replace(Regex("^[\\p{So}\\p{Cn}\\uFE0F\\s]+"), "").trim().ifEmpty { raw }
    }

    private fun renderRemoteListing(listing: RemoteDirectoryListing) {
        currentRemotePath = listing.path
        currentParentPath = listing.parentPath
        currentEntries = listing.entries
        selectedDownloadPaths.clear()
        updateDownloadBtn()

        txtRemotePath.text = listing.path.ifBlank { "电脑快捷目录与磁盘" }
        btnGoParent.visibility = if (listing.path.isNotBlank()) View.VISIBLE else View.GONE
        remoteEntriesContainer.removeAllViews()

        if (!listing.error.isNullOrBlank()) {
            remoteEntriesContainer.addView(TextView(context).apply {
                text = listing.error
                textSize = 12.5f
                setTextColor(Color.parseColor("#FCA5A5"))
                setPadding(context.dp(10), context.dp(12), context.dp(10), context.dp(12))
            })
            return
        }
        if (listing.entries.isEmpty()) {
            remoteEntriesContainer.addView(TextView(context).apply {
                text = "此目录为空"
                textSize = 12.5f
                setTextColor(Color.parseColor("#94A3B8"))
                setPadding(context.dp(10), context.dp(16), context.dp(10), context.dp(16))
            })
            return
        }

        for (entry in listing.entries) {
            val row = LinearLayout(context).apply {
                orientation = HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = context.roundedBg(Color.parseColor("#1E2534"), 11, Color.parseColor("#2B354A"))
                setPadding(context.dp(11), context.dp(9), context.dp(11), context.dp(9))
            }
            if (entry.isDir) {
                row.addView(
                    FlatIconView(context, FlatIcon.FOLDER_OPEN, Color.parseColor("#38BDF8"), 1.75f),
                    LinearLayout.LayoutParams(context.dp(18), context.dp(18)).apply { marginEnd = context.dp(9) }
                )
                row.addView(TextView(context).apply {
                    text = stripLeadingEmoji(entry.name)
                    textSize = 13f
                    setTextColor(Color.WHITE)
                }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                row.addView(FlatIconView(context, FlatIcon.CHEVRON_RIGHT, Color.parseColor("#60A5FA"), 1.8f),
                    LinearLayout.LayoutParams(context.dp(15), context.dp(15)))
                row.setOnClickListener { manager.browseRemoteDirectory(entry.fullPath) }
            } else {
                val cb = CheckBox(context).apply {
                    isChecked = selectedDownloadPaths.contains(entry.fullPath)
                    setOnCheckedChangeListener { _, checked ->
                        if (checked) selectedDownloadPaths.add(entry.fullPath) else selectedDownloadPaths.remove(entry.fullPath)
                        updateDownloadBtn()
                    }
                }
                row.addView(cb)
                val col = LinearLayout(context).apply { orientation = VERTICAL }
                col.addView(TextView(context).apply {
                    text = entry.name
                    textSize = 12.5f
                    setTextColor(Color.WHITE)
                })
                col.addView(TextView(context).apply {
                    text = FileTransferManager.formatBytes(entry.size)
                    textSize = 11f
                    setTextColor(Color.parseColor("#94A3B8"))
                })
                row.addView(col, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                row.setOnClickListener { cb.isChecked = !cb.isChecked }
            }
            remoteEntriesContainer.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = context.dp(5)
            })
        }
    }

    private fun renderTasks(tasks: List<TransferTaskUi>) {
        tasksContainer.removeAllViews()
        if (tasks.isEmpty()) {
            tasksContainer.addView(TextView(context).apply {
                text = "暂无传输任务。\n• 点击上方蓝色按钮可批量选择手机文件发送到电脑（保存至电脑「下载\\LanDesk」）。\n• 切换到「浏览并下载电脑文件」可批量下载电脑文件到手机。"
                textSize = 12f
                setTextColor(Color.parseColor("#94A3B8"))
                background = context.roundedBg(Color.parseColor("#242936"), 10)
                setPadding(context.dp(12), context.dp(14), context.dp(12), context.dp(14))
            })
            return
        }

        for (t in tasks) {
            val card = LinearLayout(context).apply {
                orientation = VERTICAL
                background = context.roundedBg(Color.parseColor("#282E3C"), 10)
                setPadding(context.dp(10), context.dp(8), context.dp(10), context.dp(8))
            }

            val top = LinearLayout(context).apply { orientation = HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
            val dirIconType = if (t.direction == TransferDirection.UPLOAD) FlatIcon.UPLOAD_ARROW else FlatIcon.DOWNLOAD_ARROW
            val dirTint = if (t.direction == TransferDirection.UPLOAD) Color.parseColor("#60A5FA") else Color.parseColor("#34D399")
            top.addView(
                FlatIconView(context, dirIconType, dirTint, 1.85f),
                LinearLayout.LayoutParams(context.dp(15), context.dp(15)).apply { marginEnd = context.dp(7) }
            )
            top.addView(TextView(context).apply {
                text = t.fileName
                textSize = 12.5f
                setTypeface(null, Typeface.BOLD)
                setTextColor(Color.WHITE)
                maxLines = 1
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

            val statusColor = when (t.status) {
                TransferStatus.COMPLETED -> "#34D399"
                TransferStatus.RUNNING -> "#38BDF8"
                TransferStatus.PAUSED -> "#FBBF24"
                TransferStatus.ERROR -> "#F87171"
                else -> "#94A3B8"
            }
            top.addView(TextView(context).apply {
                text = t.status.label
                textSize = 11f
                setTypeface(null, Typeface.BOLD)
                setTextColor(Color.parseColor(statusColor))
            })
            card.addView(top)

            val pct = if (t.totalBytes > 0) ((t.transferredBytes * 100L) / t.totalBytes).toInt().coerceIn(0, 100) else if (t.status == TransferStatus.COMPLETED) 100 else 0
            val bar = ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal).apply {
                max = 100
                progress = pct
            }
            card.addView(bar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, context.dp(10)).apply {
                topMargin = context.dp(4); bottomMargin = context.dp(4)
            })

            val bottom = LinearLayout(context).apply { orientation = HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
            val speedStr = if (t.speedBytesPerSec > 0) " · ${FileTransferManager.formatBytes(t.speedBytesPerSec)}/s" else ""
            bottom.addView(TextView(context).apply {
                text = "${FileTransferManager.formatBytes(t.transferredBytes)} / ${FileTransferManager.formatBytes(t.totalBytes)} ($pct%)$speedStr\n${t.detail}"
                textSize = 10.5f
                setTextColor(Color.parseColor("#CBD5E1"))
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

            if (t.status == TransferStatus.RUNNING || t.status == TransferStatus.WAITING || t.status == TransferStatus.PAUSED) {
                val isPaused = t.status == TransferStatus.PAUSED
                bottom.addView(TextView(context).apply {
                    text = if (isPaused) "继续" else "暂停"
                    textSize = 11.5f
                    setTextColor(Color.WHITE)
                    background = context.roundedBg(if (isPaused) Color.parseColor("#2F7CF6") else Color.parseColor("#D97706"), 7)
                    setPadding(context.dp(9), context.dp(5), context.dp(9), context.dp(5))
                    setOnClickListener {
                        if (isPaused) manager.resumeTransfer(t.id) else manager.pauseTransfer(t.id)
                    }
                }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = context.dp(6) })

                bottom.addView(TextView(context).apply {
                    text = "取消"
                    textSize = 11.5f
                    setTextColor(Color.WHITE)
                    background = context.roundedBg(Color.parseColor("#DC2626"), 7)
                    setPadding(context.dp(9), context.dp(5), context.dp(9), context.dp(5))
                    setOnClickListener { manager.cancelTransfer(t.id) }
                })
            }
            card.addView(bottom)

            tasksContainer.addView(card, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = context.dp(6)
            })
        }
    }
}
