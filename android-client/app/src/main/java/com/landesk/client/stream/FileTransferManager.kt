package com.landesk.client.stream

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.provider.OpenableColumns
import com.landesk.client.protocol.PacketCodec
import com.landesk.client.protocol.PacketFrame
import com.landesk.client.protocol.PacketType
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors

data class RemoteFileEntry(
    val name: String,
    val fullPath: String,
    val isDir: Boolean,
    val size: Long,
    val modifiedMs: Long
)

data class RemoteDirectoryListing(
    val path: String,
    val parentPath: String,
    val entries: List<RemoteFileEntry>,
    val error: String?
)

enum class TransferDirection(val label: String) {
    UPLOAD("发送到电脑"),
    DOWNLOAD("下载到手机")
}

enum class TransferStatus(val label: String) {
    WAITING("等待中"),
    RUNNING("传输中"),
    PAUSED("已暂停"),
    COMPLETED("已完成"),
    CANCELLED("已取消"),
    SKIPPED("已跳过"),
    ERROR("失败")
}

data class TransferTaskUi(
    val id: String,
    val direction: TransferDirection,
    val fileName: String,
    val totalBytes: Long,
    val transferredBytes: Long,
    val speedBytesPerSec: Long,
    val status: TransferStatus,
    val detail: String
)

/**
 * Bidirectional resumable file transfer manager for Android:
 * - Batch uploads (Phone -> PC) with resume offsets, pause/resume, cancel & conflict policy
 * - PC directory browsing & batch downloads (PC -> Phone) with .landesk.part checkpoints,
 *   conflict handling (rename / overwrite / skip / resume), and automatic publishing to Downloads/LanDesk
 */
class FileTransferManager(
    private val context: Context,
    private val sendPacket: (type: Byte, payload: ByteArray, blocking: Boolean) -> Boolean
) {
    private class ActiveUpload(
        val id: String,
        val uri: Uri,
        val fileName: String,
        val totalBytes: Long,
        var transferredBytes: Long = 0L,
        var speedBps: Long = 0L,
        @Volatile var status: TransferStatus = TransferStatus.WAITING,
        @Volatile var paused: Boolean = false,
        @Volatile var cancelled: Boolean = false,
        @Volatile var detail: String = "等待电脑响应...",
        val pauseLock: Object = Object()
    )

    private class ActiveDownload(
        val id: String,
        val fileName: String,
        val partFile: File,
        val finalFile: File,
        var totalBytes: Long,
        var transferredBytes: Long,
        var speedBps: Long = 0L,
        var raf: RandomAccessFile? = null,
        var lastStatMs: Long = System.currentTimeMillis(),
        var lastStatBytes: Long = transferredBytes,
        @Volatile var status: TransferStatus = TransferStatus.WAITING,
        @Volatile var paused: Boolean = false,
        @Volatile var detail: String = "正在请求下载..."
    ) {
        fun closeQuietly() {
            try { raf?.close() } catch (_: Exception) {}
            raf = null
        }
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val uploadExecutor = Executors.newFixedThreadPool(2)
    private val uploads = ConcurrentHashMap<String, ActiveUpload>()
    private val downloads = ConcurrentHashMap<String, ActiveDownload>()
    private val taskOrder = CopyOnWriteArrayList<String>()

    var onDirectoryListing: ((RemoteDirectoryListing) -> Unit)? = null
    var onTasksChanged: ((List<TransferTaskUi>) -> Unit)? = null

    val downloadDir: File
        get() {
            val base = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: context.filesDir
            return File(base, "LanDesk").apply { mkdirs() }
        }

    fun browseRemoteDirectory(path: String = "") {
        val j = JSONObject().put("path", path)
        sendPacket(PacketType.FILE_LIST_REQ, j.toString().toByteArray(Charsets.UTF_8), false)
    }

    fun enqueueUploads(uris: List<Uri>, conflictPolicy: String = "rename", remoteDestDir: String = "") {
        for (uri in uris) {
            val (name, size) = queryUriMeta(uri)
            val id = "up_" + UUID.randomUUID().toString().replace("-", "").take(10)
            val tx = ActiveUpload(id, uri, name, size)
            uploads[id] = tx
            taskOrder.add(0, id)
            notifyTasksChanged()

            val offer = JSONObject().apply {
                put("transferId", id)
                put("direction", "upload")
                put("fileName", name)
                put("remotePath", remoteDestDir)
                put("totalSize", size)
                put("conflictPolicy", conflictPolicy)
            }
            sendPacket(PacketType.FILE_OFFER, offer.toString().toByteArray(Charsets.UTF_8), false)
        }
    }

    fun enqueueDownloads(entries: List<RemoteFileEntry>, conflictPolicy: String = "rename") {
        val dir = downloadDir
        for (entry in entries) {
            if (entry.isDir) continue
            val id = "dl_" + UUID.randomUUID().toString().replace("-", "").take(10)
            val safeName = sanitizeFileName(entry.name)
            var finalFile = File(dir, safeName)
            var partFile = File(dir, "$safeName.landesk.part")
            var resumeOffset = 0L

            when (conflictPolicy.lowercase()) {
                "resume" -> {
                    if (partFile.exists()) {
                        resumeOffset = minOf(partFile.length(), entry.size)
                    } else if (finalFile.exists()) {
                        finalFile = makeUniqueFile(dir, safeName)
                        partFile = File(dir, "${finalFile.name}.landesk.part")
                    }
                }
                "skip" -> {
                    if (finalFile.exists()) {
                        val skipped = ActiveDownload(
                            id, safeName, partFile, finalFile, entry.size, entry.size,
                            status = TransferStatus.SKIPPED, detail = "本机已有同名文件，已跳过"
                        )
                        downloads[id] = skipped
                        taskOrder.add(0, id)
                        notifyTasksChanged()
                        continue
                    }
                }
                "rename" -> {
                    if (finalFile.exists()) {
                        finalFile = makeUniqueFile(dir, safeName)
                        partFile = File(dir, "${finalFile.name}.landesk.part")
                    }
                }
                // "overwrite" keeps finalFile as-is
            }

            val dl = ActiveDownload(
                id = id,
                fileName = finalFile.name,
                partFile = partFile,
                finalFile = finalFile,
                totalBytes = entry.size,
                transferredBytes = resumeOffset,
                status = TransferStatus.WAITING,
                detail = if (resumeOffset > 0) "断点续传起点 ${formatBytes(resumeOffset)}" else "请求电脑发送..."
            )
            downloads[id] = dl
            taskOrder.add(0, id)
            notifyTasksChanged()

            val offer = JSONObject().apply {
                put("transferId", id)
                put("direction", "download")
                put("fileName", entry.name)
                put("remotePath", entry.fullPath)
                put("totalSize", resumeOffset) // PC reads startOffset from offer.totalSize on download!
                put("conflictPolicy", conflictPolicy)
            }
            sendPacket(PacketType.FILE_OFFER, offer.toString().toByteArray(Charsets.UTF_8), false)
        }
    }

    fun pauseTransfer(id: String) {
        uploads[id]?.let { tx ->
            if (tx.status == TransferStatus.RUNNING || tx.status == TransferStatus.WAITING) {
                tx.paused = true
                tx.status = TransferStatus.PAUSED
                tx.speedBps = 0
                tx.detail = "已暂停（保留断点进度）"
                sendControl(id, "pause")
                notifyTasksChanged()
            }
        }
        downloads[id]?.let { dl ->
            if (dl.status == TransferStatus.RUNNING || dl.status == TransferStatus.WAITING) {
                dl.paused = true
                dl.status = TransferStatus.PAUSED
                dl.speedBps = 0
                dl.detail = "已暂停（已保存 .part 断点）"
                sendControl(id, "pause")
                notifyTasksChanged()
            }
        }
    }

    fun resumeTransfer(id: String) {
        uploads[id]?.let { tx ->
            if (tx.status == TransferStatus.PAUSED) {
                tx.paused = false
                tx.status = TransferStatus.RUNNING
                tx.detail = "已恢复发送..."
                sendControl(id, "resume")
                synchronized(tx.pauseLock) { tx.pauseLock.notifyAll() }
                notifyTasksChanged()
            }
        }
        downloads[id]?.let { dl ->
            if (dl.status == TransferStatus.PAUSED) {
                dl.paused = false
                dl.status = TransferStatus.RUNNING
                dl.detail = "已恢复下载..."
                sendControl(id, "resume")
                notifyTasksChanged()
            }
        }
    }

    fun cancelTransfer(id: String) {
        uploads[id]?.let { tx ->
            tx.cancelled = true
            tx.paused = false
            tx.status = TransferStatus.CANCELLED
            tx.speedBps = 0
            tx.detail = "已取消"
            synchronized(tx.pauseLock) { tx.pauseLock.notifyAll() }
            sendControl(id, "cancel")
            notifyTasksChanged()
        }
        downloads[id]?.let { dl ->
            dl.status = TransferStatus.CANCELLED
            dl.speedBps = 0
            dl.detail = "已取消"
            dl.closeQuietly()
            try { if (dl.partFile.exists()) dl.partFile.delete() } catch (_: Exception) {}
            sendControl(id, "cancel")
            notifyTasksChanged()
        }
    }

    fun clearFinished() {
        val finishedIds = taskOrder.filter { id ->
            val u = uploads[id]?.status
            val d = downloads[id]?.status
            val st = u ?: d
            st == TransferStatus.COMPLETED || st == TransferStatus.CANCELLED || st == TransferStatus.SKIPPED || st == TransferStatus.ERROR
        }
        for (id in finishedIds) {
            uploads.remove(id)
            downloads.remove(id)?.closeQuietly()
            taskOrder.remove(id)
        }
        notifyTasksChanged()
    }

    fun getTasksSnapshot(): List<TransferTaskUi> {
        val list = mutableListOf<TransferTaskUi>()
        for (id in taskOrder) {
            uploads[id]?.let { tx ->
                list.add(TransferTaskUi(tx.id, TransferDirection.UPLOAD, tx.fileName, tx.totalBytes, tx.transferredBytes, tx.speedBps, tx.status, tx.detail))
            } ?: downloads[id]?.let { dl ->
                list.add(TransferTaskUi(dl.id, TransferDirection.DOWNLOAD, dl.fileName, dl.totalBytes, dl.transferredBytes, dl.speedBps, dl.status, dl.detail))
            }
        }
        return list
    }

    fun handleIncomingPacket(pkt: PacketFrame) {
        when (pkt.type) {
            PacketType.FILE_LIST_RESP -> handleListResp(pkt.payload)
            PacketType.FILE_ACCEPT -> handleFileAccept(pkt.payload)
            PacketType.FILE_CHUNK -> handleFileChunk(pkt.payload)
            PacketType.FILE_COMPLETE -> handleFileComplete(pkt.payload)
            PacketType.FILE_CONTROL -> handleFileControl(pkt.payload)
        }
    }

    private fun handleListResp(payload: ByteArray) {
        try {
            val j = JSONObject(String(payload, Charsets.UTF_8))
            val entries = mutableListOf<RemoteFileEntry>()
            j.optJSONArray("entries")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    entries.add(
                        RemoteFileEntry(
                            name = o.optString("name", ""),
                            fullPath = o.optString("fullPath", ""),
                            isDir = o.optBoolean("isDir", false),
                            size = o.optLong("size", 0L),
                            modifiedMs = o.optLong("modifiedMs", 0L)
                        )
                    )
                }
            }
            val listing = RemoteDirectoryListing(
                path = j.optString("path", ""),
                parentPath = j.optString("parentPath", ""),
                entries = entries,
                error = j.optString("error", "").ifBlank { null }
            )
            mainHandler.post { onDirectoryListing?.invoke(listing) }
        } catch (_: Exception) {}
    }

    private fun handleFileAccept(payload: ByteArray) {
        try {
            val j = JSONObject(String(payload, Charsets.UTF_8))
            val id = j.optString("transferId", "")
            val accepted = j.optBoolean("accepted", false)
            val resumeOffset = j.optLong("resumeOffset", 0L)
            val totalSize = j.optLong("totalSize", 0L)
            val resolvedName = j.optString("resolvedName", "")
            val reason = j.optString("reason", "")

            uploads[id]?.let { tx ->
                if (!accepted) {
                    tx.status = if (reason.contains("跳过")) TransferStatus.SKIPPED else TransferStatus.ERROR
                    tx.detail = reason.ifBlank { "电脑端拒绝接收" }
                    notifyTasksChanged()
                    return
                }
                tx.status = TransferStatus.RUNNING
                tx.transferredBytes = resumeOffset
                tx.detail = if (resumeOffset > 0) "从 ${formatBytes(resumeOffset)} 断点续传中" else "正在发送至电脑 ($resolvedName)"
                notifyTasksChanged()
                startUploadWorker(tx, resumeOffset)
                return
            }

            downloads[id]?.let { dl ->
                if (!accepted) {
                    dl.status = TransferStatus.ERROR
                    dl.detail = reason.ifBlank { "电脑端拒绝下载" }
                    dl.closeQuietly()
                    notifyTasksChanged()
                    return
                }
                dl.totalBytes = if (totalSize > 0) totalSize else dl.totalBytes
                dl.transferredBytes = resumeOffset
                dl.raf = RandomAccessFile(dl.partFile, "rw").apply {
                    setLength(resumeOffset)
                    seek(resumeOffset)
                }
                dl.status = TransferStatus.RUNNING
                dl.detail = if (resumeOffset > 0) "断点续传下载中..." else "正在从电脑下载..."
                notifyTasksChanged()
            }
        } catch (_: Exception) {}
    }

    private fun startUploadWorker(tx: ActiveUpload, startOffset: Long) {
        uploadExecutor.execute {
            try {
                context.contentResolver.openInputStream(tx.uri)?.use { stream ->
                    if (startOffset > 0) {
                        var toSkip = startOffset
                        val skipBuf = ByteArray(16384)
                        while (toSkip > 0) {
                            val s = stream.skip(toSkip)
                            if (s > 0) {
                                toSkip -= s
                            } else {
                                val r = stream.read(skipBuf, 0, minOf(skipBuf.size.toLong(), toSkip).toInt())
                                if (r <= 0) break
                                toSkip -= r
                            }
                        }
                    }

                    val buf = ByteArray(64 * 1024)
                    var offset = startOffset
                    var lastReportMs = System.currentTimeMillis()
                    var lastReportBytes = offset

                    while (!tx.cancelled) {
                        while (tx.paused && !tx.cancelled) {
                            synchronized(tx.pauseLock) {
                                try { tx.pauseLock.wait(250) } catch (_: InterruptedException) {}
                            }
                        }
                        if (tx.cancelled) break

                        val read = stream.read(buf)
                        if (read <= 0) break

                        val chunkPayload = PacketCodec.buildFileChunkPayload(tx.id, offset, buf, read)
                        if (!sendPacket(PacketType.FILE_CHUNK, chunkPayload, true)) {
                            tx.status = TransferStatus.ERROR
                            tx.detail = "网络中断（已保留断点）"
                            notifyTasksChanged()
                            return@execute
                        }

                        offset += read
                        tx.transferredBytes = offset
                        val now = System.currentTimeMillis()
                        if (now - lastReportMs >= 350) {
                            val dt = (now - lastReportMs).coerceAtLeast(1L)
                            tx.speedBps = (offset - lastReportBytes) * 1000L / dt
                            lastReportMs = now
                            lastReportBytes = offset
                            notifyTasksChanged()
                        }
                    }

                    if (!tx.cancelled) {
                        val comp = JSONObject().apply {
                            put("transferId", tx.id)
                            put("totalBytes", offset)
                        }
                        sendPacket(PacketType.FILE_COMPLETE, comp.toString().toByteArray(Charsets.UTF_8), true)
                        tx.detail = "等待电脑保存落盘..."
                        notifyTasksChanged()
                    }
                } ?: run {
                    tx.status = TransferStatus.ERROR
                    tx.detail = "无法读取本地文件"
                    notifyTasksChanged()
                }
            } catch (e: Exception) {
                tx.status = TransferStatus.ERROR
                tx.speedBps = 0
                tx.detail = "发送失败: ${e.message}"
                notifyTasksChanged()
            }
        }
    }

    private fun handleFileChunk(payload: ByteArray) {
        if (payload.size < 10) return
        val bb = ByteBuffer.wrap(payload).order(ByteOrder.BIG_ENDIAN)
        val idLen = bb.short.toInt() and 0xFFFF
        if (payload.size < 2 + idLen + 8) return
        val id = String(payload, 2, idLen, Charsets.UTF_8)
        bb.position(2 + idLen)
        val offset = bb.long
        val dataStart = 2 + idLen + 8
        val dataLen = payload.size - dataStart

        val dl = downloads[id] ?: return
        val raf = dl.raf ?: return
        if (dl.status != TransferStatus.RUNNING) return

        try {
            if (raf.filePointer != offset) raf.seek(offset)
            raf.write(payload, dataStart, dataLen)
            dl.transferredBytes = maxOf(dl.transferredBytes, offset + dataLen)
            val now = System.currentTimeMillis()
            if (now - dl.lastStatMs >= 350) {
                val dt = (now - dl.lastStatMs).coerceAtLeast(1L)
                dl.speedBps = (dl.transferredBytes - dl.lastStatBytes) * 1000L / dt
                dl.lastStatMs = now
                dl.lastStatBytes = dl.transferredBytes
                notifyTasksChanged()
            }
        } catch (e: Exception) {
            dl.status = TransferStatus.ERROR
            dl.detail = "写入失败: ${e.message}"
            dl.closeQuietly()
            notifyTasksChanged()
        }
    }

    private fun handleFileComplete(payload: ByteArray) {
        try {
            val j = JSONObject(String(payload, Charsets.UTF_8))
            val id = j.optString("transferId", "")
            val savedPath = j.optString("savedPath", "")

            uploads[id]?.let { tx ->
                tx.status = TransferStatus.COMPLETED
                tx.transferredBytes = maxOf(tx.transferredBytes, tx.totalBytes)
                tx.speedBps = 0
                tx.detail = if (savedPath.isNotBlank()) "已保存至电脑: $savedPath" else "发送完成"
                notifyTasksChanged()
                return
            }

            downloads[id]?.let { dl ->
                dl.closeQuietly()
                if (dl.finalFile.exists()) dl.finalFile.delete()
                dl.partFile.renameTo(dl.finalFile)
                dl.status = TransferStatus.COMPLETED
                dl.transferredBytes = maxOf(dl.transferredBytes, dl.totalBytes)
                dl.speedBps = 0
                dl.detail = "正在保存至手机「下载/LanDesk」..."
                notifyTasksChanged()
                // CRITICAL: Offload MediaStore copy off socket receive thread so huge files NEVER freeze video/audio!
                uploadExecutor.execute {
                    val publicNote = publishToPublicDownloads(dl.finalFile)
                    dl.detail = publicNote ?: "已保存至 ${dl.finalFile.absolutePath}"
                    notifyTasksChanged()
                }
            }
        } catch (_: Exception) {}
    }

    private fun handleFileControl(payload: ByteArray) {
        try {
            val j = JSONObject(String(payload, Charsets.UTF_8))
            val id = j.optString("transferId", "")
            val act = j.optString("action", "")
            val msg = j.optString("message", "")
            if (act == "error") {
                uploads[id]?.let {
                    it.status = TransferStatus.ERROR
                    it.detail = msg.ifBlank { "电脑端报错" }
                    notifyTasksChanged()
                }
                downloads[id]?.let {
                    it.status = TransferStatus.ERROR
                    it.detail = msg.ifBlank { "电脑端报错" }
                    it.closeQuietly()
                    notifyTasksChanged()
                }
            }
        } catch (_: Exception) {}
    }

    private fun sendControl(transferId: String, action: String) {
        val j = JSONObject().put("transferId", transferId).put("action", action)
        sendPacket(PacketType.FILE_CONTROL, j.toString().toByteArray(Charsets.UTF_8), false)
    }

    private fun publishToPublicDownloads(src: File): String? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q || !src.exists()) return null
        return try {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, src.name)
                put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/LanDesk")
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val resolver = context.contentResolver
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return null
            resolver.openOutputStream(uri)?.use { out ->
                FileInputStream(src).use { inp -> inp.copyTo(out, 65536) }
            }
            values.clear()
            values.put(MediaStore.Downloads.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
            "已保存到手机「下载/LanDesk/${src.name}」"
        } catch (_: Exception) {
            null
        }
    }

    private fun queryUriMeta(uri: Uri): Pair<String, Long> {
        var name = "file_${System.currentTimeMillis()}"
        var size = 0L
        try {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val nIdx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val sIdx = c.getColumnIndex(OpenableColumns.SIZE)
                    if (nIdx >= 0 && !c.isNull(nIdx)) name = c.getString(nIdx)
                    if (sIdx >= 0 && !c.isNull(sIdx)) size = c.getLong(sIdx)
                }
            }
        } catch (_: Exception) {}
        return name to size
    }

    private fun notifyTasksChanged() {
        val snapshot = getTasksSnapshot()
        mainHandler.post { onTasksChanged?.invoke(snapshot) }
    }

    fun shutdown() {
        for ((_, u) in uploads) {
            u.cancelled = true
            synchronized(u.pauseLock) { u.pauseLock.notifyAll() }
        }
        for ((_, d) in downloads) d.closeQuietly()
        uploadExecutor.shutdownNow()
    }

    companion object {
        fun sanitizeFileName(name: String): String {
            return name.replace(Regex("[\\\\/:*?\"<>|]"), "_").ifBlank { "file.bin" }
        }

        fun makeUniqueFile(dir: File, fileName: String): File {
            val dot = fileName.lastIndexOf('.')
            val stem = if (dot > 0) fileName.substring(0, dot) else fileName
            val ext = if (dot > 0) fileName.substring(dot) else ""
            for (i in 1..999) {
                val f = File(dir, "$stem ($i)$ext")
                if (!f.exists()) return f
            }
            return File(dir, "${stem}_${System.currentTimeMillis()}$ext")
        }

        fun formatBytes(bytes: Long): String {
            return when {
                bytes >= 1024L * 1024L * 1024L -> "%.2f GB".format(bytes / (1024.0 * 1024.0 * 1024.0))
                bytes >= 1024L * 1024L -> "%.1f MB".format(bytes / (1024.0 * 1024.0))
                bytes >= 1024L -> "%.1f KB".format(bytes / 1024.0)
                else -> "$bytes B"
            }
        }
    }
}
