package io.legado.app.web.mcp

import android.os.Handler
import android.os.Looper
import android.webkit.WebView
import android.webkit.WebViewClient
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import io.legado.app.help.http.BackstageWebView
import io.legado.app.help.http.CookieStore
import io.legado.app.help.webView.PooledWebView
import io.legado.app.help.webView.Scope
import io.legado.app.help.webView.WebViewPool
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeout
import splitties.init.appCtx
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * MCP web_session 模块：站点 Cookie 读写与 App 内 WebView 渲染/求值/一次性抓包。
 *
 * 设计边界：
 * - Cookie 三件套直接复用 [CookieStore] 的持久层 + 会话层合并逻辑，不绕过 App 自己的 Cookie 管理；
 * - clear_cookies 是破坏性操作，必须显式传 confirm=true 才执行；
 * - webview_render / webview_capture_once 用现成的 [BackstageWebView]，用完即归还 WebView 池；
 * - webview_eval 需要跨调用保留页面状态，自建会话表持有池化 WebView，
 *   会话空闲超时后归还 [WebViewPool]，避免长期占满池子影响正常阅读。
 */
object WebSessionMcpTools {

    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }

    private val toolNames = setOf(
        "get_cookies",
        "set_cookie",
        "clear_cookies",
        "webview_render",
        "webview_eval",
        "webview_capture_once"
    )

    /** 会话空闲多久后自动归还 WebView（毫秒）。 */
    private const val SESSION_IDLE_TIMEOUT_MS = 10 * 60 * 1000L

    /** 最多同时保留的 eval 会话数，超出时回收最久未用的。 */
    private const val MAX_SESSIONS = 3

    private val sessionCounter = AtomicInteger(0)
    private val sessions = ConcurrentHashMap<String, WebViewSession>()

    private class WebViewSession(
        val pooled: PooledWebView,
        var lastUrl: String? = null
    ) {
        var lastUse: Long = System.currentTimeMillis()
    }

    fun tools(): List<Map<String, Any>> = listOf(
        McpModuleSupport.tool(
            "get_cookies",
            "Read the app's merged cookie for one URL: persistent layer + in-memory session layer, " +
                "returned as both a cookie string and a key/value map. Read-only.",
            mapOf("url" to McpModuleSupport.field("string", "Target URL; the owning subdomain is derived from it")),
            "url"
        ),
        McpModuleSupport.tool(
            "set_cookie",
            "Merge-write cookies for one URL: keys in the new cookie override old values, other keys are kept. " +
                "Writes both the app's persistent cookie store and the system WebView cookie manager.",
            mapOf(
                "url" to McpModuleSupport.field("string", "Target URL; the owning subdomain is derived from it"),
                "cookie" to McpModuleSupport.field("string", "Cookie string like \"k1=v1; k2=v2\"")
            ),
            "url", "cookie"
        ),
        McpModuleSupport.tool(
            "clear_cookies",
            "Destructive: delete ALL cookies stored for the URL's subdomain, including the WebView layer. " +
                "Requires confirm=true explicitly; the call is rejected otherwise.",
            mapOf(
                "url" to McpModuleSupport.field("string", "Target URL; the owning subdomain is derived from it"),
                "confirm" to McpModuleSupport.field("boolean", "Must be true to actually delete")
            ),
            "url", "confirm"
        ),
        McpModuleSupport.tool(
            "webview_render",
            "Load a URL (or raw HTML) in a background WebView and return the rendered DOM " +
                "(document.documentElement.outerHTML) after page finish. The WebView is returned to the pool afterwards. " +
                "Large HTML is paged: read more with offset/max_chars.",
            mapOf(
                "url" to McpModuleSupport.field("string", "Page URL (provide url or html)"),
                "html" to McpModuleSupport.field("string", "Raw HTML to load instead of a URL"),
                "header_map" to McpModuleSupport.field("object", "Optional request headers for the initial load"),
                "offset" to McpModuleSupport.field("integer", "Character offset into the rendered HTML, default 0"),
                "max_chars" to McpModuleSupport.field("integer", "Max characters returned, 1..100000, default 20000"),
                "timeout_seconds" to McpModuleSupport.timeout.getValue("timeout_seconds")
            )
        ),
        McpModuleSupport.tool(
            "webview_eval",
            "Evaluate JavaScript inside a persistent in-app WebView session. First call without session_id " +
                "starts a session on the given url and waits for page finish; later calls reuse the same page state. " +
                "Pass close=true to release the session after this call. Idle sessions are auto-released after 10 minutes.",
            mapOf(
                "url" to McpModuleSupport.field("string", "Required when starting a new session (no session_id given)"),
                "session_id" to McpModuleSupport.field("string", "Session id returned by a previous webview_eval call"),
                "js" to McpModuleSupport.field("string", "JavaScript to evaluate; the JSON-encoded result is returned"),
                "close" to McpModuleSupport.field("boolean", "Release the session after this call, default false"),
                "timeout_seconds" to McpModuleSupport.timeout.getValue("timeout_seconds")
            )
        ),
        McpModuleSupport.tool(
            "webview_capture_once",
            "Load a page in a background WebView and capture the FIRST matching hit, then stop: " +
                "either the first resource URL matching source_regex (onLoadResource sniffing) " +
                "or the first redirect matching override_url_regex. One-shot, no persistent capture.",
            mapOf(
                "url" to McpModuleSupport.field("string", "Page URL to load"),
                "source_regex" to McpModuleSupport.field("string", "Regex for resource URLs to sniff (provide source_regex or override_url_regex)"),
                "override_url_regex" to McpModuleSupport.field("string", "Regex for redirected URLs to intercept"),
                "timeout_seconds" to McpModuleSupport.timeout.getValue("timeout_seconds")
            ),
            "url"
        )
    )

    fun call(name: String, arguments: JsonObject): Map<String, Any?>? {
        if (name !in toolNames) return null
        return try {
            McpModuleSupport.validate(name, arguments, tools())
            when (name) {
                "get_cookies" -> getCookies(arguments)
                "set_cookie" -> setCookie(arguments)
                "clear_cookies" -> clearCookies(arguments)
                "webview_render" -> webviewRender(arguments)
                "webview_eval" -> webviewEval(arguments)
                "webview_capture_once" -> webviewCaptureOnce(arguments)
                else -> null
            }
        } catch (e: Exception) {
            McpModuleSupport.result(name, null, e.localizedMessage ?: e.javaClass.simpleName)
        }
    }

    // ------------------------------------------------------------------
    // Cookie 三件套
    // ------------------------------------------------------------------

    private fun getCookies(arguments: JsonObject): Map<String, Any?> = McpModuleSupport.run {
        val url = arguments.string("url", required = true)!!
        val cookieString = CookieStore.getCookie(url)
        val map = CookieStore.cookieToMap(cookieString)
        result(
            "get_cookies",
            mapOf(
                "url" to url,
                "cookie_string" to cookieString,
                "cookies" to map,
                "count" to map.size
            )
        )
    }

    private fun setCookie(arguments: JsonObject): Map<String, Any?> = McpModuleSupport.run {
        val url = arguments.string("url", required = true)!!
        val cookie = arguments.string("cookie", required = true)!!
        CookieStore.replaceCookie(url, cookie)
        // 同步写一份到 WebView 层，避免 App 内请求与 WebView 会话 Cookie 不一致
        CookieStore.setWebCookie(url, cookie)
        val merged = CookieStore.getCookie(url)
        result(
            "set_cookie",
            mapOf(
                "url" to url,
                "merged_cookie_string" to merged,
                "merged_cookies" to CookieStore.cookieToMap(merged)
            )
        )
    }

    private fun clearCookies(arguments: JsonObject): Map<String, Any?> = McpModuleSupport.run {
        val url = arguments.string("url", required = true)!!
        val confirm = arguments.bool("confirm") ?: false
        if (!confirm) {
            return@run result(
                "clear_cookies", null,
                "clear_cookies 是破坏性操作，会删除该域名下全部 Cookie（含 WebView 层）。" +
                    "确认执行请显式传 confirm=true"
            )
        }
        val before = CookieStore.getCookie(url)
        CookieStore.removeCookie(url)
        result(
            "clear_cookies",
            mapOf(
                "url" to url,
                "had_cookie" to before.isNotBlank(),
                "removed_keys" to CookieStore.cookieToMap(before).keys.toList()
            )
        )
    }

    // ------------------------------------------------------------------
    // WebView 渲染 / 求值 / 一次性抓包
    // ------------------------------------------------------------------

    private fun webviewRender(arguments: JsonObject): Map<String, Any?> = McpModuleSupport.run {
        val url = arguments.string("url")?.takeIf { it.isNotBlank() }
        val html = arguments.string("html")?.takeIf { it.isNotBlank() }
        require(url != null || html != null) { "url 或 html 必须提供一个" }
        val headerMap = arguments.get("header_map")?.takeIf { it.isJsonObject }?.asJsonObject?.entrySet()
            ?.associate { it.key to it.value.asString }
            ?.let { HashMap(it) }
        val offset = arguments.int("offset", 0)
        val maxChars = arguments.int("max_chars", 20_000, 1, 100_000)
        val timeoutMs = arguments.int("timeout_seconds", 60, 1, 120) * 1000L
        val response = runBlocking {
            withTimeout(timeoutMs) {
                BackstageWebView(
                    url = url,
                    html = html,
                    headerMap = headerMap,
                    timeout = timeoutMs
                ).getStrResponse()
            }
        }
        val body = response.body ?: ""
        val window = mcpTextWindow(body, offset, maxChars)
        result(
            "webview_render",
            mapOf(
                "final_url" to response.url,
                "status_code" to response.code(),
                "total_chars" to window["total_chars"],
                "content" to window["content"],
                "offset" to window["offset"],
                "next_offset" to window["next_offset"]
            )
        )
    }

    private fun webviewEval(arguments: JsonObject): Map<String, Any?> = McpModuleSupport.run {
        evictIdleSessions()
        val js = arguments.string("js", required = true)!!
        val close = arguments.bool("close") ?: false
        val sessionId = arguments.string("session_id")?.takeIf { it.isNotBlank() }
        val timeoutSeconds = arguments.int("timeout_seconds", 30, 1, 120)
        val session = if (sessionId != null) {
            sessions[sessionId] ?: return@run result(
                "webview_eval", null,
                "会话不存在或已释放（空闲 10 分钟自动回收），请不带 session_id 重新发起"
            )
        } else {
            val url = arguments.string("url", required = true)!!
            createSession(url, timeoutSeconds * 1000L)
        }
        session.lastUse = System.currentTimeMillis()
        try {
            val raw = evalOnSession(session, js, timeoutSeconds * 1000L)
            val data = linkedMapOf<String, Any?>(
                "session_id" to (sessions.entries.firstOrNull { it.value === session }?.key),
                "last_url" to session.lastUrl,
                "result" to parseJsValue(raw)
            )
            if (close) {
                data["session_closed"] = closeSession(session)
            }
            result("webview_eval", data)
        } catch (e: Exception) {
            if (close) closeSession(session)
            throw e
        }
    }

    private fun createSession(url: String, timeoutMs: Long): WebViewSession {
        // 超出会话上限时先回收最久未用的，避免占满 WebView 池
        while (sessions.size >= MAX_SESSIONS) {
            sessions.entries.minByOrNull { it.value.lastUse }?.let { closeSession(it.value) } ?: break
        }
        val pooled = runBlocking(Dispatchers.Main) {
            WebViewPool.acquire(appCtx, Scope.GLOBAL)
        }
        val session = WebViewSession(pooled)
        runBlocking {
            withTimeout(timeoutMs) {
                suspendCancellableCoroutine { block ->
                    var done = false
                    // WebView 只允许主线程触碰：webViewClient 赋值与 loadUrl 一并投递到主线程
                    mainHandler.post {
                        try {
                            pooled.realWebView.webViewClient = object : WebViewClient() {
                                override fun onPageFinished(view: WebView, finishedUrl: String) {
                                    session.lastUrl = finishedUrl
                                    if (!done) {
                                        done = true
                                        block.resume(Unit)
                                    }
                                }
                            }
                            pooled.realWebView.loadUrl(url)
                        } catch (e: Exception) {
                            if (!done) {
                                done = true
                                block.resumeWithException(e)
                            }
                        }
                    }
                    block.invokeOnCancellation {
                        if (!done) {
                            done = true
                        }
                    }
                }
            }
        }
        val id = "wv-${System.currentTimeMillis()}-${sessionCounter.incrementAndGet()}"
        sessions[id] = session
        return session
    }

    private fun evalOnSession(session: WebViewSession, js: String, timeoutMs: Long): String {
        return runBlocking {
            withTimeout(timeoutMs) {
                suspendCancellableCoroutine { block ->
                    mainHandler.post {
                        try {
                            session.pooled.realWebView.evaluateJavascript(js) { result: String ->
                                if (!block.isCompleted) block.resume(result)
                            }
                        } catch (e: Exception) {
                            if (!block.isCompleted) block.resumeWithException(e)
                        }
                    }
                }
            }
        }
    }

    /** evaluateJavascript 返回的是 JSON 编码字符串，这里还原为真实值。 */
    private fun parseJsValue(raw: String?): Any? {
        val text = raw?.trim().takeIf { !it.isNullOrEmpty() } ?: return null
        return runCatching { JsonParser.parseString(text) }.getOrNull()?.let { element ->
            when {
                element.isJsonNull -> null
                element.isJsonPrimitive -> element.asJsonPrimitive.let {
                    when {
                        it.isBoolean -> it.asBoolean
                        it.isNumber -> it.asNumber
                        else -> it.asString
                    }
                }
                else -> element
            }
        }
    }

    private fun closeSession(session: WebViewSession): Boolean {
        val removed = sessions.entries.removeIf { it.value === session }
        runCatching {
            mainHandler.post {
                WebViewPool.release(session.pooled)
            }
        }
        return removed
    }

    private fun evictIdleSessions() {
        val now = System.currentTimeMillis()
        sessions.entries.removeIf { (_, session) ->
            (now - session.lastUse > SESSION_IDLE_TIMEOUT_MS).also { expired ->
                if (expired) {
                    runCatching {
                        mainHandler.post { WebViewPool.release(session.pooled) }
                    }
                }
            }
        }
    }

    private fun webviewCaptureOnce(arguments: JsonObject): Map<String, Any?> = McpModuleSupport.run {
        val url = arguments.string("url", required = true)!!
        val sourceRegex = arguments.string("source_regex")?.takeIf { it.isNotBlank() }
        val overrideUrlRegex = arguments.string("override_url_regex")?.takeIf { it.isNotBlank() }
        require(sourceRegex != null || overrideUrlRegex != null) {
            "source_regex 或 override_url_regex 必须提供一个"
        }
        val timeoutMs = arguments.int("timeout_seconds", 60, 1, 120) * 1000L
        val response = runBlocking {
            withTimeout(timeoutMs) {
                BackstageWebView(
                    url = url,
                    sourceRegex = sourceRegex,
                    overrideUrlRegex = overrideUrlRegex,
                    timeout = timeoutMs
                ).getStrResponse()
            }
        }
        result(
            "webview_capture_once",
            mapOf(
                "page_url" to url,
                "captured_url" to response.url,
                "capture_mode" to if (sourceRegex != null) "source" else "override"
            )
        )
    }
}
