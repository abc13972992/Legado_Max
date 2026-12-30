package io.legado.app.service

import android.annotation.SuppressLint
import android.app.DownloadManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.Environment
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import io.legado.app.R
import io.legado.app.base.BaseService
import io.legado.app.constant.AppConst
import io.legado.app.constant.AppLog
import io.legado.app.constant.IntentAction
import io.legado.app.constant.NotificationId
import io.legado.app.help.DownloadMirror
import io.legado.app.utils.IntentType
import io.legado.app.utils.openFileUri
import io.legado.app.utils.servicePendingIntent
import io.legado.app.utils.startService
import io.legado.app.utils.toastOnUi
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import splitties.init.appCtx
import splitties.systemservices.downloadManager
import splitties.systemservices.notificationManager

/**
 * 下载文件
 */
class DownloadService : BaseService() {
    private val groupKey = "${appCtx.packageName}.download"
    private val downloads = hashMapOf<Long, DownloadInfo>()
    private val completeDownloads = hashSetOf<Long>()
    private val failedDownloads = hashSetOf<Long>()
    private var upStateJob: Job? = null
    private val downloadReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            queryState()
        }
    }

    companion object {
        fun getAllTasks(): List<DownloadTask> = DownloadState.getAllTasks()
        fun getTasksFlow() = DownloadState.tasks
        fun cancelDownload(id: Long) = DownloadState.cancelDownload(id)
        fun retryDownload(context: Context, id: Long) = DownloadState.retryDownload(context, id)
        fun clearAllTasks() = DownloadState.clear()

        /** 下载任务多少秒无字节进展视为卡住 */
        private const val STUCK_HINT_MS = 30_000L

        /**
         * 清除指定已完成任务：通知 Service 从 downloads 集合移除并取消通知。
         * 复用 IntentAction.stop 分支，避免 queryState 轮询让通知复活。
         */
        fun clearCompletedTasks(ids: List<Long>) {
            ids.forEach { id ->
                appCtx.startService<DownloadService> {
                    action = IntentAction.stop
                    putExtra("downloadId", id)
                }
            }
        }
    }

    @SuppressLint("UnspecifiedRegisterReceiverFlag")
    override fun onCreate() {
        super.onCreate()
        ContextCompat.registerReceiver(
            this,
            downloadReceiver,
            IntentFilter(DownloadManager.ACTION_DOWNLOAD_COMPLETE),
            ContextCompat.RECEIVER_EXPORTED
        )
    }

    override fun onDestroy() {
        super.onDestroy()
        unregisterReceiver(downloadReceiver)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            IntentAction.start -> startDownload(
                intent.getStringExtra("url"),
                intent.getStringExtra("fileName"),
                intent.getStringExtra("sourceUrl"),
                intent.getIntExtra("mirrorIndex", Int.MIN_VALUE)
            )

            IntentAction.play -> {
                val id = intent.getLongExtra("downloadId", 0)
                if (completeDownloads.contains(id)) {
                    openDownload(id, downloads[id]?.fileName)
                } else {
                    toastOnUi("未完成,下载的文件夹Download")
                }
            }

            IntentAction.stop -> {
                val downloadId = intent.getLongExtra("downloadId", 0)
                removeDownload(downloadId)
            }

            // 通知栏「换镜像重试」按钮：仅在用户点选后切换下一个下载源
            IntentAction.switchMirror -> {
                val downloadId = intent.getLongExtra("downloadId", 0)
                downloads[downloadId]?.let { info ->
                    val nextIndex = info.mirrorIndex + 1
                    if (DownloadMirror.isGithubUrl(info.url) && nextIndex < DownloadMirror.mirrorCount) {
                        switchMirror(downloadId, info, nextIndex)
                    }
                }
            }
        }
        return super.onStartCommand(intent, flags, startId)
    }

    /**
     * 开始下载
     */
    @Synchronized
    private fun startDownload(
        url: String?,
        fileName: String?,
        sourceUrl: String?,
        mirrorIndex: Int = Int.MIN_VALUE
    ) {
        if (url == null || fileName == null) {
            if (downloads.isEmpty()) {
                stopSelf()
            }
            return
        }
        if (downloads.values.any { it.url == url }) {
            toastOnUi("已在下载列表")
            return
        }
        kotlin.runCatching {
            // 下载源由用户在更新对话框选择（-1 直连，>=0 镜像），这里只按选择改写，不自动换源；
            // 非 GitHub 下载一律直连
            val effectiveMirror = if (DownloadMirror.isGithubUrl(url) &&
                mirrorIndex in -1 until DownloadMirror.mirrorCount
            ) mirrorIndex else -1
            val requestUrl = DownloadMirror.resolve(url, effectiveMirror) ?: url
            // 指定下载地址
            val request = DownloadManager.Request(Uri.parse(requestUrl))
            // 设置通知
            request.setNotificationVisibility(DownloadManager.Request.VISIBILITY_HIDDEN)
            // 设置下载文件保存的路径和文件名
            request.setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, fileName)
            // 添加一个下载任务
            val downloadId = downloadManager.enqueue(request)
            val notificationId = NotificationId.Download + downloads.size
            downloads[downloadId] = DownloadInfo(
                url, fileName, notificationId,
                requestUrl = requestUrl,
                mirrorIndex = effectiveMirror
            )
            DownloadState.addTask(
                downloadId, url, fileName, notificationId,
                sourceUrl = sourceUrl ?: "",
                downloadUrl = url,
                mirrorIndex = effectiveMirror
            )
            AppLog.put("📥开始下载: $fileName\nURL: $url")
            queryState()
            if (upStateJob == null) {
                checkDownloadState()
            }
        }.onFailure {
            it.printStackTrace()
            val msg = when (it) {
                is SecurityException -> "下载出错,没有存储权限"
                else -> "下载出错,${it.localizedMessage}"
            }
            toastOnUi(msg)
            AppLog.put(msg, it)
        }
    }

    /**
     * 换镜像重试：由用户在通知栏点「换镜像重试」触发（不自动切换），
     * 取消旧任务、按原 URL 换下一个镜像重新入队，
     * 保留原通知 ID 与任务信息，用户侧表现为同一个下载换了条线路。
     */
    @Synchronized
    private fun switchMirror(oldId: Long, info: DownloadInfo, nextIndex: Int) {
        kotlin.runCatching {
            downloadManager.remove(oldId)
            val requestUrl = DownloadMirror.resolve(info.url, nextIndex) ?: info.url
            val request = DownloadManager.Request(Uri.parse(requestUrl))
            request.setNotificationVisibility(DownloadManager.Request.VISIBILITY_HIDDEN)
            request.setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, info.fileName)
            val newId = downloadManager.enqueue(request)
            downloads.remove(oldId)
            downloads[newId] = info.copy(
                requestUrl = requestUrl,
                mirrorIndex = nextIndex,
                lastProgressBytes = 0,
                lastProgressTime = System.currentTimeMillis(),
                stuckNotified = false
            )
            DownloadState.removeTask(oldId)
            DownloadState.addTask(
                newId, info.url, info.fileName, info.notificationId,
                sourceUrl = "",
                downloadUrl = info.url,
                mirrorIndex = nextIndex
            )
            AppLog.put(
                "🔁用户换镜像重试(${nextIndex + 1}/${DownloadMirror.mirrorCount}): ${info.fileName}"
            )
        }.onFailure {
            AppLog.put("切换下载镜像失败: ${info.fileName}", it)
        }
    }

    /**
     * 取消下载
     */
    @Synchronized
    private fun removeDownload(downloadId: Long) {
        if (!completeDownloads.contains(downloadId)) {
            downloadManager.remove(downloadId)
        }
        val notificationId = downloads.remove(downloadId)?.notificationId
        completeDownloads.remove(downloadId)
        failedDownloads.remove(downloadId)
        DownloadState.removeTask(downloadId)
        // 通知以 notificationId 发出，必须用它取消；downloadId 是系统下载 ID，两者不同
        if (notificationId != null) {
            notificationManager.cancel(notificationId)
        }
    }

    /**
     * 下载成功
     */
    @Synchronized
    private fun successDownload(downloadId: Long) {
        if (!completeDownloads.contains(downloadId)) {
            completeDownloads.add(downloadId)
            val fileName = downloads[downloadId]?.fileName
            AppLog.put("✅下载完成: $fileName")
            openDownload(downloadId, fileName)
        }
    }

    private fun checkDownloadState() {
        upStateJob?.cancel()
        upStateJob = lifecycleScope.launch {
            while (isActive) {
                queryState()
                delay(1000)
            }
        }
    }

    /**
     * 查询下载进度
     */
    @Synchronized
    private fun queryState() {
        if (downloads.isEmpty()) {
            stopSelf()
            return
        }
        val ids = downloads.keys
        val query = DownloadManager.Query()
        query.setFilterById(*ids.toLongArray())
        downloadManager.query(query).use { cursor ->
            if (cursor.moveToFirst()) {
                val idIndex = cursor.getColumnIndex(DownloadManager.COLUMN_ID)
                val progressIndex =
                    cursor.getColumnIndex(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR)
                val fileSizeIndex = cursor.getColumnIndex(DownloadManager.COLUMN_TOTAL_SIZE_BYTES)
                val statusIndex = cursor.getColumnIndex(DownloadManager.COLUMN_STATUS)
                do {
                    val id = cursor.getLong(idIndex)
                    val progress = cursor.getInt(progressIndex)
                    val max = cursor.getInt(fileSizeIndex)
                    val statusInt = cursor.getInt(statusIndex)
                    val status = when (statusInt) {
                        DownloadManager.STATUS_PAUSED -> getString(R.string.pause)
                        DownloadManager.STATUS_PENDING -> getString(R.string.wait_download)
                        DownloadManager.STATUS_RUNNING -> getString(R.string.downloading)
                        DownloadManager.STATUS_SUCCESSFUL -> {
                            successDownload(id)
                            getString(R.string.download_success)
                        }
                        DownloadManager.STATUS_FAILED -> {
                            if (!failedDownloads.contains(id)) {
                                failedDownloads.add(id)
                                val failedFileName = downloads[id]?.fileName
                                AppLog.put("❌下载失败: $failedFileName")
                            }
                            getString(R.string.download_error)
                        }
                        else -> getString(R.string.unknown_state)
                    }
                    val dlStatus = when (statusInt) {
                        DownloadManager.STATUS_PAUSED -> DownloadStatus.PAUSED
                        DownloadManager.STATUS_PENDING -> DownloadStatus.PENDING
                        DownloadManager.STATUS_RUNNING -> DownloadStatus.RUNNING
                        DownloadManager.STATUS_SUCCESSFUL -> DownloadStatus.SUCCESSFUL
                        DownloadManager.STATUS_FAILED -> DownloadStatus.FAILED
                        else -> DownloadStatus.PENDING
                    }
                    val progressPercent = if (max > 0) (progress * 100 / max) else 0
                    DownloadState.updateTask(id, dlStatus, progressPercent, max, progress)
                    downloads[id]?.let { downloadInfo ->
                        val now = System.currentTimeMillis()
                        var info = downloadInfo
                        if (progress > info.lastProgressBytes) {
                            info = info.copy(
                                lastProgressBytes = progress,
                                lastProgressTime = now,
                                stuckNotified = false
                            )
                        } else if (statusInt != DownloadManager.STATUS_RUNNING) {
                            // 卡住计时只在 RUNNING 状态累积，排队/暂停不误判
                            info = info.copy(lastProgressTime = now)
                        }
                        // RUNNING 但超过阈值无字节进展视为卡住：只提示并在通知栏提供换镜像入口，不自动换源
                        val stuck = statusInt == DownloadManager.STATUS_RUNNING &&
                            now - info.lastProgressTime >= STUCK_HINT_MS
                        if (stuck && !info.stuckNotified) {
                            AppLog.put("⏳下载无进展: ${info.fileName} 已 ${STUCK_HINT_MS / 1000} 秒无字节进展")
                        }
                        if (stuck) {
                            info = info.copy(stuckNotified = true)
                        }
                        downloads[id] = info
                        upDownloadNotification(
                            id,
                            info.notificationId,
                            "${info.fileName} $status",
                            max,
                            progress,
                            info.startTime,
                            stuck = stuck,
                            canSwitchMirror = stuck && DownloadMirror.isGithubUrl(info.url) &&
                                info.mirrorIndex + 1 < DownloadMirror.mirrorCount
                        )
                    }
                } while (cursor.moveToNext())
            }
        }
    }

    /**
     * 打开下载文件
     */
    private fun openDownload(downloadId: Long, fileName: String?) {
        kotlin.runCatching {
            downloadManager.getUriForDownloadedFile(downloadId)?.let { uri ->
                val type = IntentType.from(fileName)
                openFileUri(uri, type)
            }
        }.onFailure {
            AppLog.put("打开下载文件${fileName}出错", it)
        }
    }

    override fun startForegroundNotification() {
        val notification = NotificationCompat.Builder(this, AppConst.channelIdDownload)
            .setSmallIcon(R.drawable.ic_download)
            .setSubText(getString(R.string.action_download))
            .setGroup(groupKey)
            .setGroupSummary(true)
            .setOngoing(true)
            .build()
        startForeground(NotificationId.DownloadService, notification)
    }

    /**
     * 更新通知
     */
    private fun upDownloadNotification(
        downloadId: Long,
        notificationId: Int,
        content: String,
        max: Int,
        progress: Int,
        startTime: Long,
        stuck: Boolean = false,
        canSwitchMirror: Boolean = false
    ) {
        val notificationBuilder = NotificationCompat.Builder(this, AppConst.channelIdDownload)
            .setSmallIcon(R.drawable.ic_download)
            .setSubText(getString(R.string.action_download))
            .setContentTitle(if (stuck) "$content\n连接缓慢，可取消后重试" else content)
            .setOnlyAlertOnce(true)
            .setContentIntent(
                servicePendingIntent<DownloadService>(IntentAction.play, downloadId.toInt()) {
                    putExtra("downloadId", downloadId)
                }
            )
            .setDeleteIntent(
                servicePendingIntent<DownloadService>(IntentAction.stop, downloadId.toInt()) {
                    putExtra("downloadId", downloadId)
                }
            )
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setGroup(groupKey)
            .setWhen(startTime)
        if (stuck && canSwitchMirror) {
            notificationBuilder.addAction(
                0,
                getString(R.string.download_switch_mirror),
                servicePendingIntent<DownloadService>(IntentAction.switchMirror, notificationId) {
                    putExtra("downloadId", downloadId)
                }
            )
        }
        if (max > 0 && progress < max) {
            notificationBuilder.setProgress(max, progress, false)
        } else if (max <= 0) {
            // 总大小未知时也显示不确定进度条，避免通知看起来像卡死
            notificationBuilder.setProgress(0, 0, true)
        }
        notificationManager.notify(notificationId, notificationBuilder.build())
    }

    private data class DownloadInfo(
        val url: String,
        val fileName: String,
        val notificationId: Int,
        val startTime: Long = System.currentTimeMillis(),
        val requestUrl: String = url,   // 实际请求 URL（GitHub 资产可能带镜像前缀）
        val mirrorIndex: Int = -1,      // 当前镜像序号；-1 表示非 GitHub 直连
        val lastProgressBytes: Int = 0, // 上次轮询的已下载字节
        val lastProgressTime: Long = System.currentTimeMillis(),
        val stuckNotified: Boolean = false
    )

}
