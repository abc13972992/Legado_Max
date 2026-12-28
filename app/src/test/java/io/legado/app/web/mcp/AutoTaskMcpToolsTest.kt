package io.legado.app.web.mcp

import com.google.gson.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [AutoTaskMcpTools] 单元测试：纯 JVM 部分。
 *
 * 只覆盖规则输入校验/归一化、工具清单 schema 与参数校验；
 * 涉及 AutoTask（Room/CacheManager）的分支留给真机冒烟（见交付说明）。
 */
class AutoTaskMcpToolsTest {

    private val expectedTools = setOf(
        "auto_task_list",
        "auto_task_get",
        "auto_task_upsert",
        "auto_task_set_enabled",
        "auto_task_delete",
        "auto_task_status_get",
    )

    private fun call(name: String, json: String = "{}"): Map<String, Any?>? =
        AutoTaskMcpTools.call(name, JsonParser.parseString(json).asJsonObject)

    @Suppress("UNCHECKED_CAST")
    private fun warnings(result: Map<String, Any?>): List<String> = result["warnings"] as List<String>

    @Test
    fun `tools exposes the 6 auto task tools`() {
        val names = AutoTaskMcpTools.tools().map { it["name"] }.toSet()
        assertEquals(expectedTools, names)
    }

    @Test
    fun `unknown tool returns null`() {
        assertNull(call("auto_task_unknown"))
    }

    @Test
    fun `unknown argument is rejected`() {
        val result = call("auto_task_list", """{"foo":1}""")!!
        assertEquals(false, result["ok"])
        assertEquals(listOf("Unknown argument for auto_task_list"), warnings(result))
        assertEquals("native://auto_task_list", result["upstream_endpoint"])
    }

    @Test
    fun `missing required argument is rejected`() {
        val result = call("auto_task_get", "{}")!!
        assertEquals(false, result["ok"])
        assertTrue(warnings(result).single().contains("id is required"))
    }

    @Test
    fun `upsert requires a rule object`() {
        val result = call("auto_task_upsert", """{"rule":"not-an-object"}""")!!
        assertEquals(false, result["ok"])
        assertTrue(warnings(result).single().contains("must be an object"))
    }

    @Test
    fun `upsert rejects blank cron`() {
        val result = call(
            "auto_task_upsert",
            """{"rule":{"cron":"   ","script":"java.hello()"}}""",
        )!!
        assertEquals(false, result["ok"])
        assertTrue(warnings(result).single().contains("cron must not be blank"))
    }

    @Test
    fun `upsert rejects blank script`() {
        val result = call(
            "auto_task_upsert",
            """{"rule":{"cron":"0 0 * * *","script":"   "}}""",
        )!!
        assertEquals(false, result["ok"])
        assertTrue(warnings(result).single().contains("script must not be blank"))
    }

    @Test
    fun `normalize strips the at-js wrapper`() {
        val rule = AutoTaskMcpTools.normalizeRuleInput(
            JsonParser.parseString("""{"cron":"0 0 * * *","script":"@js:\njava.hello()"}""").asJsonObject
        )
        assertEquals("java.hello()", rule.script)
    }

    @Test
    fun `normalize strips the js tag wrapper`() {
        val rule = AutoTaskMcpTools.normalizeRuleInput(
            JsonParser.parseString(
                """{"cron":"0 0 * * *","script":"<js>\njava.hello()\n</js>"}"""
            ).asJsonObject
        )
        assertEquals("java.hello()", rule.script)
    }

    @Test
    fun `normalize keeps a plain script untouched`() {
        val rule = AutoTaskMcpTools.normalizeRuleInput(
            JsonParser.parseString("""{"cron":"0 0 * * *","script":"  java.hello()  "}""").asJsonObject
        )
        assertEquals("java.hello()", rule.script)
    }
}
