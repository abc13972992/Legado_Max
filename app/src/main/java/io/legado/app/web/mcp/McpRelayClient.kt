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
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import android.util.Base64
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/**
 * 中继客户端：与中继信箱之间走 HTTP 长轮询（与 WorkBuddy 托管中继同一套协议），
 * 把云端投递的 MCP 请求转交给 [McpServer] 协议内核，结果原路回传。
 *
 * 协议（地址可带 `?sharecode=..&k=..` 等私有凭据参数，客户端原样透传）：
 *
 * - 取件：`GET {base}/poll?{query}`，服务端长轮询最长约 20 秒；
 *   有任务返回 `{"id":"<任务id>","body":"<JSON-RPC 文本或 DTHZ1: 信封>"}`，
 *   无任务返回 `{"id":null,"body":""}`。
 * - 回传：`POST {base}/result?{query}&id=<任务id>`，body `{"id","response"}`。
 * - 存活判定：一次取到 HTTP 200 即视为在线；连续失败按退避重试。
 *
 * 消息信封沿用 `DTHZ1:` 约定（gzip + base64），云端与设备两侧自动识别。
 * 请求串行处理：取件 → 执行 → 回传 → 再取件，与轮询脚本语义一致，避免两个调试类
 * 请求并发争抢 [McpServer] 内部的调试回调单例。
 */
class McpRelayClient(
    private val onStateChanged: (Boolean) -> Unit = {},
) {
    companion object {
        /** 信封前缀：与轮询脚本、云端读取侧共用同一约定 */
        const val ENVELOPE_PREFIX = "DTHZ1:"

        /** 超过该长度（字符）的回传结果先 gzip + base64 再发 */
        private const val COMPRESS_THRESHOLD_CHARS = 1200

        /** 重连起始间隔与上限；退避位移最多 6 位（64 倍），避免溢出 */
        private const val RECONNECT_MIN_MS = 5_000L
        private const val RECONNECT_MAX_MS = 5 * 60_000L

        /** 服务端长轮询最长约 20 秒，读超时须留足余量 */
        private const val POLL_READ_TIMEOUT_MS = 35_000L

        /** 结果回传失败时的重试次数 */
        private const val RESULT_RETRIES = 2

        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        private val okHttpClient: OkHttpClient by lazy {
            OkHttpClient
                .Builder()
                .connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(POLL_READ_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                .writeTimeout(15, TimeUnit.SECONDS)
                .build()
        }
    }

    /** 连接生命周期归这个 scope 管；实例随 Service 销毁时整体取消 */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** 轮询主循环协程，地址更新或网络切换时重建 */
    private var pollJob: Job? = null

    @Volatile
    private var running = false

    /** 连续失败次数，决定重连退避；成功取件后归零 */
    private var failureCount = 0

    /** 供通知与 UI 展示当前连接状态 */
    @Volatile
    var isConnected = false
        private set

    // ---- 生命周期 ----

    /** 启动并保持轮询；重复调用无副作用 */
    fun start() {
        if (running) return
        running = true
        failureCount = 0
        startPolling()
    }

    /** 停止轮询；之后可重新 start() */
    fun stop() {
        running = false
        pollJob?.cancel()
        pollJob = null
        setConnected(false)
    }

    /** 实例随 Service 销毁时调用：与 [stop] 相同，另取消常驻 scope */
    fun destroy() {
        stop()
        scope.cancel()
    }

    /** 网络切换、地址更新等场景下的立即重启轮询 */
    fun reconnectNow() {
        if (!running) return
        pollJob?.cancel()
        pollJob = null
        setConnected(false)
        startPolling()
    }

    // ---- 轮询主循环 ----

    private fun startPolling() {
        pollJob?.cancel()
        pollJob =
            scope.launch {
                while (isActive && running) {
                    val endpoint = resolveEndpoint() ?: run {
                        // 地址为空或不合法：待命，用户改好地址后由 reconnectNow 唤醒
                        setConnected(false)
                        delay(RECONNECT_MIN_MS)
                        continue
                    }
                    try {
                        pollOnce(endpoint)
                        failureCount = 0
                        setConnected(true)
                    } catch (e: IOException) {
                        setConnected(false)
                        e.printOnDebug()
                        delay(backoffMs())
                    } catch (e: Exception) {
                        // 响应不是合法 JSON（如网关错误页）等：同样按失败退避
                        setConnected(false)
                        e.printOnDebug()
                        delay(backoffMs())
                    }
                }
            }
    }

    private fun setConnected(connected: Boolean) {
        if (isConnected != connected) {
            isConnected = connected
            onStateChanged.invoke(connected)
        }
    }

    private fun backoffMs(): Long {
        val backoff =
            (RECONNECT_MIN_MS shl failureCount.coerceAtMost(6))
                .coerceAtMost(RECONNECT_MAX_MS)
        failureCount++
        return backoff
    }

    /** 解析中继地址为 `{base, query}`；为空或非法返回 null */
    private fun resolveEndpoint(): Pair<String, String>? {
        val address = AppConfig.mcpRelayAddress.trim()
        if (address.isBlank()) return null
        val url =
            address.toHttpUrlOrNull() ?: return null
        val base = "${url.scheme}://${url.host}${url.encodedPath}".trimEnd('/')
        val query = url.encodedQuery ?: ""
        return base to query
    }

    private suspend fun pollOnce(endpoint: Pair<String, String>) {
        val (base, query) = endpoint
        val pollUrl = buildUrl(base, "/poll", query)
        val request = Request.Builder().url(pollUrl).get().build()
        okHttpClient.newCall(request).execute().use { resp ->
            if (!resp.isSuccessful) throw IOException("poll HTTP ${resp.code}")
            val text = resp.body?.string().orEmpty()
            val root =
                runCatching { JsonParser.parseString(text) }.getOrNull()
                    ?: throw IOException("poll response not json")
            if (!root.isJsonObject) throw IOException("poll response not object")
            val obj = root.asJsonObject
            val id = obj.get("id")?.takeIf { it.isJsonPrimitive }?.asString
            val body = obj.get("body")?.takeIf { it.isJsonPrimitive }?.asString ?: ""
            if (!id.isNullOrBlank() && body.isNotEmpty()) {
                handleMcpTask(base, query, id, body)
            }
        }
    }

    /** 解包信封 → 交给 MCP 内核 → 打包回传 */
    private suspend fun handleMcpTask(
        base: String,
        query: String,
        taskId: String,
        body: String,
    ) {
        val response =
            withContext(Dispatchers.IO) {
                val plain = unwrap(body)
                val json = McpServer.handleJsonRpc(plain)
                json?.let { GSON.toJson(it) } ?: ""
            }
        sendResult(base, query, taskId, response)
    }

    private fun sendResult(
        base: String,
        query: String,
        taskId: String,
        response: String,
    ) {
        val wire =
            if (response.length > COMPRESS_THRESHOLD_CHARS) {
                wrap(response)
            } else {
                response
            }
        val payload = GSON.toJson(mapOf("id" to taskId, "response" to wire))
        repeat(RESULT_RETRIES + 1) { attempt ->
            try {
                val url = buildUrl(base, "/result", if (query.isEmpty()) "id=$taskId" else "$query&id=$taskId")
                val request =
                    Request
                        .Builder()
                        .url(url)
                        .post(payload.toRequestBody(JSON_MEDIA_TYPE))
                        .build()
                okHttpClient.newCall(request).execute().use { resp ->
                    if (!resp.isSuccessful) throw IOException("result HTTP ${resp.code}")
                }
                return
            } catch (e: IOException) {
                e.printOnDebug()
                if (attempt == RESULT_RETRIES) return
            }
        }
    }

    private fun buildUrl(
        base: String,
        path: String,
        query: String,
    ): String = if (query.isEmpty()) "$base$path" else "$base$path?$query"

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
