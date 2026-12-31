package io.legado.app.service

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import io.legado.app.R
import io.legado.app.base.BaseService
import io.legado.app.constant.AppConst
import io.legado.app.constant.IntentAction
import io.legado.app.constant.NotificationId
import io.legado.app.receiver.NetworkChangedListener
import io.legado.app.ui.mcp.McpManageActivity
import io.legado.app.utils.servicePendingIntent
import io.legado.app.utils.startForegroundServiceCompat
import io.legado.app.utils.startService
import io.legado.app.utils.stopService
import io.legado.app.web.mcp.McpRelayClient

/**
 * 长连接中继前台服务：托管 [McpRelayClient]，与中继服务器保持一条 WebSocket 长连接。
 *
 * 与 [McpService] 的分工：MCP 本地服务负责监听局域网端口，本服务只负责「出站」的
 * 中继通道，两者开关独立、生命周期互不依赖——中继开着而本地服务没开时，指令
 * 依然能被 [McpServer] 内核处理（内核不依赖 HTTP 壳）。
 *
 * 通知栏常驻「运行中」是系统对前台服务的要求，同时充当状态灯：通知在 = 通道在。
 */
class McpRelayService : BaseService() {
    companion object {
        private const val ACTION_REFRESH_ADDRESS = "refreshRelayAddress"

        fun start(context: Context) {
            val intent = Intent(context, McpRelayService::class.java)
            context.startForegroundServiceCompat(intent)
        }

        fun stop(context: Context) {
            context.stopService<McpRelayService>()
        }

        /** 中继地址改动后让运行中的服务立即用新地址重连 */
        fun refreshAddress(context: Context) {
            context.startService<McpRelayService> {
                action = ACTION_REFRESH_ADDRESS
            }
        }
    }

    private val relayClient by lazy {
        McpRelayClient { connected -> updateNotification(connected) }
    }

    private val networkChangedListener by lazy {
        NetworkChangedListener(this)
    }

    override fun onCreate() {
        super.onCreate()
        networkChangedListener.register()
        networkChangedListener.onNetworkChanged = {
            // Wi-Fi/流量切换、飞行模式恢复：立即重连，不等退避计时
            relayClient.reconnectNow()
        }
    }

    override fun onStartCommand(
        intent: Intent?,
        flags: Int,
        startId: Int,
    ): Int {
        when (intent?.action) {
            IntentAction.stop -> stopSelf()
            ACTION_REFRESH_ADDRESS -> relayClient.reconnectNow()
            else -> {
                startForegroundNotification()
                relayClient.start()
            }
        }
        return super.onStartCommand(intent, flags, startId)
    }

    override fun onDestroy() {
        super.onDestroy()
        networkChangedListener.unRegister()
        relayClient.destroy()
    }

    private fun updateNotification(connected: Boolean) {
        val text =
            if (connected) {
                getString(R.string.mcp_relay_notification_connected)
            } else {
                getString(R.string.mcp_relay_notification_connecting)
            }
        val builder = buildNotification(text)
        val notification = builder.build()
        try {
            startForeground(NotificationId.McpRelayService, notification)
        } catch (e: Exception) {
            // 服务停止竞态下 startForeground 可能抛出，忽略即可
        }
    }

    override fun startForegroundNotification() {
        updateNotification(relayClient.isConnected)
    }

    private fun buildNotification(text: String): NotificationCompat.Builder {
        // 点通知打开 MCP 管理页：状态与开关都在那一页，不用为中继单设入口
        val contentIntent =
            PendingIntent.getActivity(
                this,
                0,
                Intent(this, McpManageActivity::class.java),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        return NotificationCompat
            .Builder(this, AppConst.channelIdWeb)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setSmallIcon(R.drawable.ic_web_service_noti)
            .setOngoing(true)
            .setContentTitle(getString(R.string.mcp_relay_notification_title))
            .setContentText(text)
            .setContentIntent(contentIntent)
            .addAction(
                R.drawable.ic_stop_black_24dp,
                getString(R.string.cancel),
                servicePendingIntent<McpRelayService>(IntentAction.stop),
            )
    }
}
