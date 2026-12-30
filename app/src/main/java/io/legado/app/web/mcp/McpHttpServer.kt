package io.legado.app.web.mcp

import fi.iki.elonen.NanoHTTPD
import io.legado.app.help.config.AppConfig
import io.legado.app.service.McpService

/**
 * NanoHTTPD shell for the MCP endpoint.
 *
 * Deliberately thin: it only normalizes the body/charset and keeps the foreground service
 * alive, so all protocol decisions (path, method, status codes) live in [McpServer] and can
 * be tested without a socket. [McpService.serve] is called before dispatch because Android
 * may have killed the service while the socket stayed bound; poking it on each request
 * restores the notification the same way the Web service does.
 *
 * 接口鉴权（计划 C2）：管理页开启后，分发前校验令牌——与 Web 服务共用同一令牌，
 * 自动任务轮询脚本带 `?k=` 即可继续工作；无令牌或不匹配一律 401。
 */
class McpHttpServer(port: Int) : NanoHTTPD(port) {

    override fun serve(session: IHTTPSession): Response {
        McpService.serve()
        if (AppConfig.mcpAuthEnabled) {
            val token = McpAuth.extractToken(
                session.queryParameterString,
                session.headers["authorization"],
                session.headers["token"],
            )
            if (!McpAuth.isAuthorized(AppConfig.webServiceToken, token)) {
                return newFixedLengthResponse(
                    Response.Status.UNAUTHORIZED,
                    "application/json",
                    """{"isSuccess":false,"errorMsg":"Unauthorized: invalid or missing token"}""",
                ).apply {
                    addHeader("WWW-Authenticate", "Bearer realm=\"legado-mcp\"")
                }
            }
        }
        val contentType = ContentType(session.headers["content-type"]).tryUTF8()
        session.headers["content-type"] = contentType.contentTypeHeader
        val files = HashMap<String, String>()
        val postData = if (session.method == Method.POST) {
            session.parseBody(files)
            files["postData"]
        } else {
            null
        }
        return McpServer.serve(session.method, session.uri, postData)
    }
}
