package io.legado.app.web.mcp

import com.google.gson.JsonParser
import io.legado.app.data.entities.rule.RowUi
import io.legado.app.model.debug.InteractionDebugProbe
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [InteractionDebugMcpTools] 单元测试：纯 JVM 部分。
 *
 * 只覆盖探针纯逻辑（脱敏/分类/形态判定）、工具清单 schema 与参数校验；
 * 涉及 ReadBook / appDb / evalJS 的分支留给真机冒烟（见交付说明）。
 */
class InteractionDebugMcpToolsTest {

    private val expectedTools = setOf(
        "reader_login_pay_state_get",
        "source_login_ui_inspect",
        "source_login_check",
        "source_login_probe",
        "reader_pay_probe",
        "eval_js",
    )

    private fun call(name: String, json: String = "{}"): Map<String, Any?>? =
        InteractionDebugMcpTools.call(name, JsonParser.parseString(json).asJsonObject)

    @Suppress("UNCHECKED_CAST")
    private fun warnings(result: Map<String, Any?>): List<String> = result["warnings"] as List<String>

    @Test
    fun `tools exposes the 6 interaction debug tools`() {
        val names = InteractionDebugMcpTools.tools().map { it["name"] }.toSet()
        assertEquals(expectedTools, names)
    }

    @Test
    fun `unknown tool returns null`() {
        assertNull(call("interaction_debug_unknown"))
    }

    @Test
    fun `unknown argument is rejected`() {
        val result = call("source_login_ui_inspect", """{"foo":1}""")!!
        assertEquals(false, result["ok"])
        assertEquals(listOf("Unknown argument for source_login_ui_inspect"), warnings(result))
        assertEquals("native://source_login_ui_inspect", result["upstream_endpoint"])
    }

    @Test
    fun `missing required argument is rejected`() {
        val result = call("source_login_check", "{}")!!
        assertEquals(false, result["ok"])
        assertTrue(warnings(result).single().contains("source_url is required"))
    }

    @Test
    fun `timeout out of range is rejected`() {
        val result = call("source_login_check", """{"source_url":"u","timeout_seconds":46}""")!!
        assertEquals(false, result["ok"])
        assertTrue(warnings(result).single().contains("must be in 1..45"))
    }

    @Test
    fun `password rows are sanitized`() {
        val row = RowUi(
            name = "密码",
            type = RowUi.Type.password,
            key = "pwd",
            value = "secret",
            default = "secret-default",
            hint = "输入密码",
        )
        val sanitized = InteractionDebugProbe.sanitizeRowUi(row)
        assertNull(sanitized["value"])
        assertNull(sanitized["default"])
        assertEquals(true, sanitized["value_masked"])
        assertEquals("pwd", sanitized["key"])
        assertEquals("输入密码", sanitized["hint"])
    }

    @Test
    fun `text rows keep their value`() {
        val row = RowUi(
            name = "用户名",
            type = RowUi.Type.text,
            key = "user",
            value = "alice",
            options = listOf("alice", "bob"),
        )
        val sanitized = InteractionDebugProbe.sanitizeRowUi(row)
        assertEquals("alice", sanitized["value"])
        assertEquals(false, sanitized["value_masked"])
        assertEquals(listOf("alice", "bob"), sanitized["options"])
    }

    @Test
    fun `pay result classification mirrors payAction branches`() {
        assertEquals(
            InteractionDebugProbe.PayResultKind.ABS_URL,
            InteractionDebugProbe.classifyPayResult("https://example.com/pay?x=1")
        )
        assertEquals(
            InteractionDebugProbe.PayResultKind.TRUE,
            InteractionDebugProbe.classifyPayResult("true")
        )
        assertEquals(
            InteractionDebugProbe.PayResultKind.OTHER,
            InteractionDebugProbe.classifyPayResult(null)
        )
        // isTrue() 把任意非 false/no/not/0/null 的字符串都当真，payAction 的第二分支同样如此，
        // 所以 "not-a-url" 会走 TRUE 分支（刷新目录），与 payAction 行为保持镜像。
        assertEquals(
            InteractionDebugProbe.PayResultKind.TRUE,
            InteractionDebugProbe.classifyPayResult("not-a-url")
        )
        assertEquals("abs_url", InteractionDebugProbe.payResultKindName(InteractionDebugProbe.PayResultKind.ABS_URL))
        assertEquals("true", InteractionDebugProbe.payResultKindName(InteractionDebugProbe.PayResultKind.TRUE))
        assertEquals("other", InteractionDebugProbe.payResultKindName(InteractionDebugProbe.PayResultKind.OTHER))
    }

    @Test
    fun `login form resolution mirrors SourceLoginActivity branching`() {
        assertEquals(
            InteractionDebugProbe.LoginForm.DIALOG_V2,
            InteractionDebugProbe.resolveLoginForm(loginUi = null, isV2 = true, canRenderV2 = true)
        )
        assertEquals(
            InteractionDebugProbe.LoginForm.DIALOG_V1,
            InteractionDebugProbe.resolveLoginForm(loginUi = "{\"rows\":[]}", isV2 = false, canRenderV2 = false)
        )
        // v2 标记存在但脚本缺函数 → 回退 WebView
        assertEquals(
            InteractionDebugProbe.LoginForm.WEBVIEW,
            InteractionDebugProbe.resolveLoginForm(loginUi = null, isV2 = true, canRenderV2 = false)
        )
        // 无 loginUi 数据 → WebView
        assertEquals(
            InteractionDebugProbe.LoginForm.WEBVIEW,
            InteractionDebugProbe.resolveLoginForm(loginUi = null, isV2 = false, canRenderV2 = false)
        )
        assertEquals("dialog_v2", InteractionDebugProbe.loginFormName(InteractionDebugProbe.LoginForm.DIALOG_V2))
        assertEquals("dialog_v1", InteractionDebugProbe.loginFormName(InteractionDebugProbe.LoginForm.DIALOG_V1))
        assertEquals("webview", InteractionDebugProbe.loginFormName(InteractionDebugProbe.LoginForm.WEBVIEW))
    }
}
