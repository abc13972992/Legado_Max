package io.legado.app.web.mcp

import com.google.gson.JsonObject
import io.legado.app.model.AutoTaskRule
import io.legado.app.model.AutoTask
import io.legado.app.utils.GSON
import io.legado.app.utils.fromJsonObject

/**
 * MCP auto_task 模块：定时任务规则的正规增删改查。
 *
 * 底层走 AutoTask 的 Room DAO（getRules/upsert/delete/refreshSchedule），
 * 替代 cache.put('autoTaskRules', ...) + 临时书源的写入 hack。
 * 明确不提供 run_auto_task：禁止经 MCP 触发任务立即执行，
 * 避免绕过单次自动任务 90s 预算与两次任务间的恢复窗口。
 */
object AutoTaskMcpTools {

    private val idsField = mapOf(
        "type" to "array", "minItems" to 1, "maxItems" to 200,
        "items" to McpModuleSupport.field("string", "AutoTaskRule.id")
    )

    private val fieldWindow = mapOf(
        "field" to McpModuleSupport.field("string", "Read one top-level field only (e.g. script), paged with offset/max_chars"),
        "offset" to McpModuleSupport.field("integer", "Field read offset, default 0"),
        "max_chars" to McpModuleSupport.field("integer", "Field window length, default 20000, max 100000")
    )

    fun tools(): List<Map<String, Any>> = listOf(
        McpModuleSupport.tool(
            "auto_task_list",
            "List auto task rules with compact fields (id, name, enable, cron, comment, has_script, lastRunAt).",
            McpModuleSupport.paging
        ),
        McpModuleSupport.tool(
            "auto_task_get",
            "Get one auto task rule by id. String fields larger than 32k chars (typically script/jsLib) " +
                "are NOT inlined; read them with field=<name> and page via offset/max_chars.",
            mapOf(
                "id" to McpModuleSupport.field("string", "AutoTaskRule.id")
            ) + fieldWindow,
            "id"
        ),
        McpModuleSupport.tool(
            "auto_task_upsert",
            "Create or update one auto task rule. cron and script must not be blank; " +
                "script is normalized (@js:/<js> wrappers stripped) before saving. " +
                "The rule is only saved and rescheduled; it is never executed by this tool.",
            mapOf(
                "rule" to mapOf("type" to "object", "description" to "AutoTaskRule JSON object")
            ),
            "rule"
        ),
        McpModuleSupport.tool(
            "auto_task_set_enabled",
            "Enable or disable auto task rules by id and refresh the schedule.",
            mapOf(
                "ids" to idsField,
                "enabled" to McpModuleSupport.field("boolean", "Default true")
            ),
            "ids"
        ),
        McpModuleSupport.tool(
            "auto_task_delete",
            "Delete auto task rules by id and refresh the schedule.",
            mapOf("ids" to idsField),
            "ids"
        ),
        McpModuleSupport.tool(
            "auto_task_status_get",
            "Read one rule's last run status: lastRunAt, lastResult, lastError and lastLog (truncated).",
            mapOf(
                "id" to McpModuleSupport.field("string", "AutoTaskRule.id")
            ),
            "id"
        )
    )

    private val toolNames = setOf(
        "auto_task_list",
        "auto_task_get",
        "auto_task_upsert",
        "auto_task_set_enabled",
        "auto_task_delete",
        "auto_task_status_get"
    )

    fun call(name: String, arguments: JsonObject): Map<String, Any?>? {
        if (name !in toolNames) return null
        return try {
            McpModuleSupport.validate(name, arguments, tools())
            when (name) {
                "auto_task_list" -> listRules(arguments)
                "auto_task_get" -> getRule(arguments)
                "auto_task_upsert" -> upsertRule(arguments)
                "auto_task_set_enabled" -> setEnabled(arguments)
                "auto_task_delete" -> deleteRules(arguments)
                "auto_task_status_get" -> statusGet(arguments)
                else -> null
            }
        } catch (e: Exception) {
            McpModuleSupport.result(name, null, e.localizedMessage ?: e.javaClass.simpleName)
        }
    }

    // ------------------------------------------------------------------
    // 纯校验逻辑（不触碰 Room / Android 运行时，单测覆盖）
    // ------------------------------------------------------------------

    /** 校验并归一化 upsert 输入：cron 与脚本非空白，脚本剥掉 @js:/<js> 外壳。 */
    internal fun normalizeRuleInput(ruleJson: JsonObject): AutoTaskRule {
        val rule = GSON.fromJsonObject<AutoTaskRule>(ruleJson.toString()).getOrNull()
            ?: throw IllegalArgumentException("rule must be an AutoTaskRule JSON object")
        require(!rule.cron.isNullOrBlank()) { "cron must not be blank" }
        val script = AutoTask.normalizeScript(rule.script)
        require(script.isNotBlank()) { "script must not be blank" }
        rule.script = script
        return rule
    }

    private fun ruleToJson(rule: AutoTaskRule): JsonObject =
        GSON.toJsonTree(rule).asJsonObject

    // ------------------------------------------------------------------
    // 工具实现
    // ------------------------------------------------------------------

    private fun listRules(arguments: JsonObject): Map<String, Any?> {
        val rules = AutoTask.getRules()
        val page = McpModuleSupport.page(rules, arguments, "rules")
        return McpModuleSupport.result(
            "auto_task_list",
            page + mapOf(
                "rules" to (page["rules"] as? List<AutoTaskRule>)?.map { compactRule(it) }
            )
        )
    }

    private fun compactRule(rule: AutoTaskRule): Map<String, Any?> = mapOf(
        "id" to rule.id,
        "name" to rule.name,
        "enable" to rule.enable,
        "cron" to rule.cron,
        "comment" to rule.comment,
        "has_script" to rule.script.isNotBlank(),
        "last_run_at" to rule.lastRunAt
    )

    private fun getRule(arguments: JsonObject): Map<String, Any?> {
        val id = McpModuleSupport.run { arguments.string("id", required = true) }!!
        val rule = AutoTask.getRules().firstOrNull { it.id == id }
            ?: return McpModuleSupport.result("auto_task_get", null, "未找到定时任务规则: $id")
        val ruleJson = ruleToJson(rule)
        val field = McpModuleSupport.run { arguments.string("field") }?.trim()?.takeIf { it.isNotEmpty() }
        if (field != null) {
            val maxChars = McpModuleSupport.run {
                arguments.int("max_chars", McpSourceFieldWindow.DEFAULT_FIELD_WINDOW_CHARS, 1, McpSourceFieldWindow.MAX_FIELD_WINDOW_CHARS)
            }
            val window = McpSourceFieldWindow.readField(
                ruleJson, field,
                offset = McpModuleSupport.run { arguments.int("offset", 0) },
                maxChars = maxChars
            ) ?: return McpModuleSupport.result("auto_task_get", null, "规则没有字段 $field")
            return McpModuleSupport.result("auto_task_get", window)
        }
        val largeFields = McpSourceFieldWindow.largeStringFields(ruleJson)
        val inline = if (largeFields.isEmpty()) {
            ruleJson
        } else {
            JsonObject().apply {
                ruleJson.entrySet().forEach { (name, element) ->
                    if (name !in largeFields) add(name, element)
                }
            }
        }
        return McpModuleSupport.result(
            "auto_task_get",
            mapOf(
                "rule" to inline,
                "large_fields" to largeFields,
                "field_read_hint" to if (largeFields.isEmpty()) null else {
                    "auto_task_get(id=..., field=<large_fields 键名>, offset=<next_offset>, max_chars=<窗口长度>)"
                }
            ),
            if (largeFields.isEmpty()) null else "字段 ${largeFields.keys.joinToString()} 超长未内联，用 field 分页拉取全文"
        )
    }

    private fun upsertRule(arguments: JsonObject): Map<String, Any?> {
        val ruleJson = McpModuleSupport.run { arguments.obj("rule") }
        val rule = normalizeRuleInput(ruleJson)
        val existing = AutoTask.getRules().firstOrNull { it.id == rule.id }
        // sortOrder 由底层维护：已有规则保留原排序，新规则交给 AutoTask.upsert 追加
        existing?.sortOrder?.let { rule.sortOrder = it }
        AutoTask.upsert(rule)
        return McpModuleSupport.result(
            "auto_task_upsert",
            mapOf(
                "id" to rule.id,
                "created" to (existing == null),
                "note" to "规则已保存并刷新调度；本工具不会触发任务立即执行"
            )
        )
    }

    /**
     * 解析 auto_task 工具的 ids 入参（1..200 个非空且不重复的任务 ID）。
     * 与书源类工具的 identifiers()（读 urls 字段）区分开，避免参数名不匹配。
     */
    internal fun parseIds(arguments: JsonObject): List<String> {
        val value = arguments.get("ids")
        require(value?.isJsonArray == true && value.asJsonArray.size() in 1..200) {
            "ids must contain 1..200 identifiers"
        }
        val values = value.asJsonArray.map {
            require(it.isJsonPrimitive && it.asJsonPrimitive.isString && it.asString.isNotBlank()) {
                "Invalid task identifier"
            }
            it.asString
        }
        require(values.distinct().size == values.size) { "Duplicate task identifiers" }
        return values
    }

    private fun setEnabled(arguments: JsonObject): Map<String, Any?> {
        val ids = parseIds(arguments)
        val enabled = McpModuleSupport.run { arguments.bool("enabled") } ?: true
        val updated = mutableListOf<String>()
        val missing = mutableListOf<String>()
        ids.forEach { id ->
            val rule = AutoTask.update(id) { it.copy(enable = enabled) }
            if (rule == null) missing.add(id) else updated.add(id)
        }
        if (updated.isNotEmpty()) AutoTask.refreshSchedule()
        return McpModuleSupport.result(
            "auto_task_set_enabled",
            mapOf(
                "requested" to ids.size,
                "updated" to updated,
                "missing" to missing,
                "enabled" to enabled
            ),
            if (missing.isEmpty()) null else "部分规则未找到: $missing"
        )
    }

    private fun deleteRules(arguments: JsonObject): Map<String, Any?> {
        val ids = parseIds(arguments)
        AutoTask.delete(*ids.toTypedArray())
        return McpModuleSupport.result(
            "auto_task_delete",
            mapOf(
                "requested" to ids.size,
                "deleted" to ids
            )
        )
    }

    private fun statusGet(arguments: JsonObject): Map<String, Any?> {
        val id = McpModuleSupport.run { arguments.string("id", required = true) }!!
        val rule = AutoTask.getRules().firstOrNull { it.id == id }
            ?: return McpModuleSupport.result("auto_task_status_get", null, "未找到定时任务规则: $id")
        return McpModuleSupport.result(
            "auto_task_status_get",
            mapOf(
                "id" to rule.id,
                "name" to rule.name,
                "enable" to rule.enable,
                "cron" to rule.cron,
                "last_run_at" to rule.lastRunAt,
                "last_result" to rule.lastResult,
                "last_error" to rule.lastError,
                "last_log" to rule.lastLog?.take(4096)
            )
        )
    }
}
