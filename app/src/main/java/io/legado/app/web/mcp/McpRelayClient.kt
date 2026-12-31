package io.legado.app.web.mcp

import com.google.gson.JsonParser
import io.legado.app.help.config.AppConfig
import io.legado.app.utils.GSON
import io.legado.app.utils.printOnDebug
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import android.util.Base64
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/**
 * 长连接中继客户端：与中继服务器保持一条 WebSocket 长连接，
 * 把云端投递的 MCP 请求实时转交给 [McpServer] 协议内核，结果原路推回。
 *
 * 中继是一根「傻管道」：不设防、不加新凭据，指令合法性由 MCP 自身令牌负责。
 * 消息信封沿用轮询方案的 `DTHZ1:` 约定（gzip + base64），云端与设备两侧自动识别：
 *
 * - 下行（云端 → 设备）：`{"type":"mcp","id":"<任务id>","body":"<JSON-RPC 文本或 DTHZ1: 信封>"}`
 * - 上行（设备 → 云端）：`{"type":"result","id":"<任务id>","response":"<文本或 DTHZ1: 信封>"}`
 * - 心跳：设备每 [HEARTBEAT_INTERVAL_MS] 发 `{"type":"ping"}`，服务端回 `{"type":"pong"}`；
 *   超过 [PONG_TIMEOUT_MS] 没收到任何服务端消息视为假死，主动重连。
 *
 * 与轮询方案的两处刻意差异：
 * - 大结果只压缩不分帧：分帧兜底是轮询时代为绕开「GET 查询串 8KB 上限」的产物，
 *   WebSocket 帧与 HTTP body 都没有这个限制，分帧反而增加两侧状态机复杂度。
 * - 压缩阈值只看长度（[COMPRESS_THRESHOLD_CHARS]），不再匹配 WorkBuddy 网关的
 *   WAF 敏感词——自建中继没有那道墙。
 *
 * 请求串行处理：与轮询脚本语义一致，避免两个调试类请求并发争抢 [McpServer] 内部的
 * 调试回调单例；心跳与消息处理分属不同协程，长工具调用不会拖死心跳。
 */
class McpRelayClient(
    private val onStateChanged: (Boolean) -> Unit = {},
) : WebSocketListener() {
    companion object {
        /** 信封前缀：与轮询脚本、云端读取侧共用同一约定 */
        const val ENVELOPE_PREFIX = "DTHZ1:"

        /** 超过该长度（字符）的回传结果先 gzip + base64 再发 */
        private const val COMPRESS_THRESHOLD_CHARS = 1200

        /** 心跳间隔 */
        private const val HEARTBEAT_INTERVAL_MS = 30_000L

        /** 超过该时长没有收到服务端任何消息（含 pong）即判定假死 */
        private const val PONG_TIMEOUT_MS = 90_000L

        /** 重连起始间隔与上限；退避位移最多 6 位（64 倍），避免溢出 */
        private const val RECONNECT_MIN_MS = 5_000L
        private const val RECONNECT_MAX_MS = 5 * 60_000L

        /** 设备标识：单设备中继场景固定一个，服务端按它路由指令 */
        private const val DEVICE_ID = "legado"

        private val okHttpClient: OkHttpClient by lazy {
            OkHttpClient
                .Builder()
                .connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(0, TimeUnit.MILLISECONDS) // 长连接不设读超时
                .writeTimeout(15, TimeUnit.SECONDS)
                .pingInterval(0, TimeUnit.MILLISECONDS) // 心跳由本类自己发，语义更可控
                .build()
        }
    }

    /** 连接生命周期归这个 scope 管；实例随 Service 销毁时整体取消 */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private var webSocket: WebSocket? = null

    /** 串行处理下行消息的工作协程，重连时重建 */
    private var workerJob: Job? = null

    /** 心跳协程，重连时重建 */
    private var heartbeatJob: Job? = null

    /** 重连协程 */
    private var reconnectJob: Job? = null

    @Volatile
    private var running = false

    /** 连续失败次数，决定重连退避；成功建立连接后归零 */
    private var failureCount = 0

    @Volatile
    private var lastServerMessageAt = 0L

    /** 供通知与 UI 展示当前连接状态 */
    @Volatile
    var isConnected = false
        private set

    // ---- 生命周期 ----

    /** 启动并保持连接；重复调用无副作用 */
    fun start() {
        if (running) return
        running = true
        failureCount = 0
        connect()
    }

    /** 断开连接并停止一切协程；之后可重新 start() */
    fun stop() {
        running = false
        reconnectJob?.cancel()
        reconnectJob = null
        heartbeatJob?.cancel()
        heartbeatJob = null
        workerJob?.cancel()
        workerJob = null
        webSocket?.close(1000, "client stop")
        webSocket = null
        setConnected(false)
    }

    /** 实例随 Service 销毁时调用：与 [stop] 相同，另取消常驻 scope */
    fun destroy() {
        stop()
        scope.cancel()
    }

    /** 网络切换、地址更新等场景下的立即重连：有连接则断开走统一重连路径，未连接则直接建连 */
    fun reconnectNow() {
        if (!running) return
        val ws = webSocket
        if (ws == null) {
            // 空地址待命后填好地址、或此前连接从未建立：直接发起连接
            connect()
        } else {
            ws.close(1000, "network changed")
        }
    }

    // ---- 连接管理 ----

    private fun connect() {
        if (!running) return
        val address = AppConfig.mcpRelayAddress.trim().trimEnd('/')
        if (address.isBlank()) {
            setConnected(false)
            return
        }
        val request =
            try {
                Request
                    .Builder()
                    .url("$address/ws?device=$DEVICE_ID")
                    .build()
            } catch (e: Exception) {
                // 地址不合法（缺 scheme 等）：按失败退避重试，用户改好地址后下一轮自然连上
                scheduleReconnect()
                return
            }
        webSocket = okHttpClient.newWebSocket(request, this)
    }

    private fun scheduleReconnect() {
        if (!running) return
        reconnectJob?.cancel()
        val backoff =
            (RECONNECT_MIN_MS shl failureCount.coerceAtMost(6))
                .coerceAtMost(RECONNECT_MAX_MS)
        failureCount++
        reconnectJob =
            scope.launch {
                delay(backoff)
                connect()
            }
    }

    private fun setConnected(connected: Boolean) {
        if (isConnected != connected) {
            isConnected = connected
            onStateChanged.invoke(connected)
        }
    }

    // ---- WebSocketListener ----

    override fun onOpen(
        webSocket: WebSocket,
        response: Response,
    ) {
        failureCount = 0
        lastServerMessageAt = System.currentTimeMillis()
        setConnected(true)
        startHeartbeat()
        startWorker()
    }

    override fun onMessage(
        webSocket: WebSocket,
        text: String,
    ) {
        lastServerMessageAt = System.currentTimeMillis()
        // 只入队，交给串行 worker 处理
        messageQueue.trySend(text)
    }

    override fun onFailure(
        webSocket: WebSocket,
        t: Throwable,
        response: Response?,
    ) {
        setConnected(false)
        t.printOnDebug()
        scheduleReconnect()
    }

    override fun onClosed(
        webSocket: WebSocket,
        code: Int,
        reason: String,
    ) {
        setConnected(false)
        scheduleReconnect()
    }

    // ---- 下行消息队列与串行处理 ----

    private val messageQueue = Channel<String>(Channel.UNLIMITED)

    private fun startWorker() {
        workerJob?.cancel()
        workerJob =
            scope.launch {
                for (text in messageQueue) {
                    if (!running) break
                    handleServerMessage(text)
                }
            }
    }

    private fun startHeartbeat() {
        heartbeatJob?.cancel()
        heartbeatJob =
            scope.launch {
                while (isActive && running) {
                    delay(HEARTBEAT_INTERVAL_MS)
                    if (!running) break
                    val stale = System.currentTimeMillis() - lastServerMessageAt > PONG_TIMEOUT_MS
                    val sent = webSocket?.send("""{"type":"ping"}""") ?: false
                    if (stale || !sent) {
                        // 假死或发送失败：主动断开，走 onFailure 的统一重连路径
                        webSocket?.close(1000, "heartbeat timeout")
                        break
                    }
                }
            }
    }

    private suspend fun handleServerMessage(text: String) {
        val root =
            runCatching { JsonParser.parseString(text) }.getOrNull()
                ?: return
        if (!root.isJsonObject) return
        val obj = root.asJsonObject
        when (obj.get("type")?.takeIf { it.isJsonPrimitive }?.asString) {
            "pong" -> return
            "mcp" ->
                handleMcpTask(
                    obj.get("id")?.takeIf { it.isJsonPrimitive }?.asString ?: return,
                    obj.get("body")?.takeIf { it.isJsonPrimitive }?.asString ?: "",
                )
        }
    }

    /** 解包信封 → 交给 MCP 内核 → 打包回传 */
    private suspend fun handleMcpTask(
        taskId: String,
        body: String,
    ) {
        val response =
            withContext(Dispatchers.IO) {
                val plain = unwrap(body)
                val json = McpServer.handleJsonRpc(plain)
                json?.let { GSON.toJson(it) } ?: ""
            }
        sendResult(taskId, response)
    }

    private fun sendResult(
        taskId: String,
        response: String,
    ) {
        val wire =
            if (response.length > COMPRESS_THRESHOLD_CHARS) {
                wrap(response)
            } else {
                response
            }
        val payload = GSON.toJson(mapOf("type" to "result", "id" to taskId, "response" to wire))
        webSocket?.send(payload)
    }

    // ---- DTHZ1: 信封 ----

    /** `DTHZ1:` 前缀的 gzip + base64 解包；无前缀原样返回 */
    private fun unwrap(text: String): String {
        if (!text.startsWith(ENVELOPE_PREFIX)) return text
        val bytes = Base64.decode(text.substring(ENVELOPE_PREFIX.length), Base64.DEFAULT)
        GZIPInputStream(ByteArrayInputStream(bytes)).use { gz ->
            return gz.readBytes().toString(Charsets.UTF_8)
        }
    }

    /** gzip + base64 打包为 `DTHZ1:` 信封 */
    private fun wrap(text: String): String {
        val baos = ByteArrayOutputStream()
        GZIPOutputStream(baos).use { gz ->
            gz.write(text.toByteArray(Charsets.UTF_8))
        }
        return ENVELOPE_PREFIX + Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)
    }
}
