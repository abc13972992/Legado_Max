package io.legado.app.web.mcp

/**
 * MCP 接口鉴权的纯逻辑部分，与 NanoHTTPD 解耦以便 JVM 单测。
 *
 * 令牌取值优先级与 Web 服务 `HttpServer.checkAuth` 一致：
 * query 参数（token 或 k）→ `Authorization: Bearer` 头 → `token` 头。
 * 期望令牌与 Web 服务共用（`AppConfig.webServiceToken`），自动任务轮询脚本无需改动。
 */
object McpAuth {

    private val TOKEN_KEYS = setOf("token", "k")

    /**
     * 从请求中提取调用方令牌；三处都没有时返回 null。
     *
     * [query] 是原始查询串（如 `k=abc&x=1`，可为 null）；[authorization] 是
     * `Authorization` 头原值；[tokenHeader] 是 `token` 头原值。
     */
    fun extractToken(query: String?, authorization: String?, tokenHeader: String?): String? {
        query?.takeIf { it.isNotBlank() }
            ?.split('&')
            ?.forEach { pair ->
                val key = pair.substringBefore('=', missingDelimiterValue = "")
                val value = pair.substringAfter('=', missingDelimiterValue = "")
                if (key in TOKEN_KEYS && value.isNotEmpty()) return value
            }
        authorization?.takeIf { it.startsWith("Bearer ", ignoreCase = true) }
            ?.let { return it.substring("Bearer ".length).trim().takeIf { t -> t.isNotEmpty() } }
        return tokenHeader?.trim()?.takeIf { it.isNotEmpty() }
    }

    /** 令牌非空且与期望值一致才放行 */
    fun isAuthorized(expected: String, token: String?): Boolean {
        return token != null && token == expected
    }
}
