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

    // ------------------------------------------------------------------
    // parseIds：auto_task_delete / auto_task_set_enabled 的 ids 入参解析
    // ------------------------------------------------------------------

    @Test
    fun `parseIds reads the ids field`() {
        val ids = AutoTaskMcpTools.parseIds(
            JsonParser.parseString("""{"ids":["a","b"]}""").asJsonObject
        )
        assertEquals(listOf("a", "b"), ids)
    }

    @Test
    fun `parseIds rejects a missing or non-array ids field`() {
        listOf(
            """{}""",
            """{"ids":"a"}""",
            """{"urls":["a"]}""",
        ).forEach { json ->
            try {
                AutoTaskMcpTools.parseIds(JsonParser.parseString(json).asJsonObject)
                throw AssertionError("expected ids rejection for $json")
            } catch (expected: IllegalArgumentException) {
                assertTrue(expected.message!!.contains("ids"))
            }
        }
    }

    @Test
    fun `parseIds rejects blank and duplicate identifiers`() {
        listOf(
            """{"ids":["a",""]}""",
            """{"ids":["a","a"]}""",
        ).forEach { json ->
            try {
                AutoTaskMcpTools.parseIds(JsonParser.parseString(json).asJsonObject)
                throw AssertionError("expected rejection for $json")
            } catch (expected: IllegalArgumentException) {
                assertTrue(expected.message!!.isNotBlank())
            }
        }
    }

    @Test
    fun `delete and set_enabled validate ids without urls error`() {
        // 修复前：按 schema 传 ids 会在解析阶段报 "urls must contain 1..200 identifiers"。
        // 修复后：schema 校验与 ids 解析都通过；AutoTask 的 Room 依赖留给真机冒烟。
        listOf("auto_task_delete", "auto_task_set_enabled").forEach { name ->
            val json = if (name == "auto_task_set_enabled") """{"ids":["x"],"enabled":false}""" else """{"ids":["x"]}"""
            val args = JsonParser.parseString(json).asJsonObject
            McpModuleSupport.validate(name, args, AutoTaskMcpTools.tools())
            assertEquals(listOf("x"), AutoTaskMcpTools.parseIds(args))
        }
    }
}
