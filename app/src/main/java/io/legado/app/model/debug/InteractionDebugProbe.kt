package io.legado.app.model.debug

import io.legado.app.data.entities.rule.RowUi
import io.legado.app.utils.isAbsUrl
import io.legado.app.utils.isTrue

/**
 * 交互调试探针（MCP interaction_debug 模块）的纯逻辑部分。
 *
 * 只放脱敏、分类、形态判定这类不触碰 Android 运行时的函数，保证纯 JVM 可测；
 * 涉及 ReadBook / appDb / evalJS 的调用在 `web/mcp/InteractionDebugMcpTools.kt`。
 */
object InteractionDebugProbe {

    /**
     * 登录界面形态，与 `SourceLoginActivity.initView` 的分流保持一致：
     * - v2 标记存在且脚本能渲染 → 表单对话框（v2）；
     * - 非 v2 但 loginUi 数据存在 → 表单对话框（v1）；
     * - 其余（无 loginUi 数据、或 v2 标记存在但脚本缺函数）→ loginUrl 的 WebView 登录。
     */
    enum class LoginForm { DIALOG_V2, DIALOG_V1, WEBVIEW }

    fun resolveLoginForm(loginUi: String?, isV2: Boolean, canRenderV2: Boolean): LoginForm {
        return when {
            isV2 && canRenderV2 -> LoginForm.DIALOG_V2
            !isV2 && !loginUi.isNullOrEmpty() -> LoginForm.DIALOG_V1
            else -> LoginForm.WEBVIEW
        }
    }

    fun loginFormName(form: LoginForm): String = when (form) {
        LoginForm.DIALOG_V2 -> "dialog_v2"
        LoginForm.DIALOG_V1 -> "dialog_v1"
        LoginForm.WEBVIEW -> "webview"
    }

    /**
     * RowUi 控件清单脱敏：password 行的 value/default 不回传明文，
     * 只保留结构信息（key/name/type/action/hint/options/countdown）。
     */
    fun sanitizeRowUi(row: RowUi): Map<String, Any?> {
        val isPassword = row.type == RowUi.Type.password
        return mapOf<String, Any?>(
            "name" to row.name,
            "type" to row.type,
            "key" to row.key,
            "action" to row.action,
            "hint" to row.hint,
            "options" to (row.options ?: row.chars?.filterNotNull()),
            "countdown" to row.countdown,
            "view_name" to row.viewName,
            "value" to if (isPassword) null else row.value,
            "default" to if (isPassword) null else row.default,
            "value_masked" to isPassword
        )
    }

    /** 购买动作脚本返回值分类，与 ReadBookActivity.payAction 的三分支一致。 */
    enum class PayResultKind { ABS_URL, TRUE, OTHER }

    fun classifyPayResult(value: String?): PayResultKind = when {
        value == null -> PayResultKind.OTHER
        value.isAbsUrl() -> PayResultKind.ABS_URL
        value.isTrue() -> PayResultKind.TRUE
        else -> PayResultKind.OTHER
    }

    fun payResultKindName(kind: PayResultKind): String = when (kind) {
        PayResultKind.ABS_URL -> "abs_url"
        PayResultKind.TRUE -> "true"
        PayResultKind.OTHER -> "other"
    }
}
