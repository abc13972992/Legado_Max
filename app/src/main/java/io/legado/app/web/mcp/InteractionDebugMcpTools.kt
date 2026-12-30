package io.legado.app.web.mcp

import com.google.gson.Gson
import com.google.gson.JsonObject
import io.legado.app.constant.AppLog
import io.legado.app.constant.BookType
import io.legado.app.data.appDb
import io.legado.app.data.entities.BaseSource
import io.legado.app.data.entities.BookSource
import io.legado.app.data.repository.debug.DebugEventCenter
import io.legado.app.help.LifecycleHelp
import io.legado.app.help.book.isLocal
import io.legado.app.help.http.StrResponse
import io.legado.app.model.AutoTask
import io.legado.app.model.Debug
import io.legado.app.model.ReadBook
import io.legado.app.model.analyzeRule.AnalyzeUrl
import io.legado.app.model.analyzeRule.RuleData
import io.legado.app.model.debug.DebugCategory
import io.legado.app.model.debug.InteractionDebugProbe
import io.legado.app.model.debug.ToastContext
import io.legado.app.model.login.LoginUiV2
import io.legado.app.model.login.canRenderLoginUiV2
import io.legado.app.model.login.evalLoginActionV2
import io.legado.app.model.login.evalLoginUiV2
import io.legado.app.model.login.isLoginUiV2
import io.legado.app.ui.login.SourceLoginJsExtensions
import io.legado.app.utils.recordSilentToast
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/**
 * MCP interaction_debug 模块：正文登录/购买与书源登录后弹窗的隐式静默观测与求值。
 *
 * 设计边界（见 docs/MCP_API.md 与开发计划 P0-0）：
 * - 全程 Dispatchers.IO，禁止 startActivity / Dialog.show() / 主线程切换，不干扰正在阅读的前台；
 * - 探针产生的提示走 ToastUtils.recordSilentToast()，只进 DebugEventCenter.TOAST，不在界面显示；
 * - reader_pay_probe 的 dry_run=false 会真实执行书源 payAction 并产生网络请求，
 *   仅用于诊断脚本返回值与失败原因，不模拟支付、不打开支付页、不绕过站内付费（C32）；
 * - 不返回明文账号密码；登录/购买的用户可见动作仍由用户在手机上完成。
 */
object InteractionDebugMcpTools {

    private val timeoutField =
        mapOf(
            "type" to "integer", "minimum" to 1, "maximum" to 45,
            "description" to "Timeout, 1..45 seconds, default 40"
        )

    private val toolNames = setOf(
        "reader_login_pay_state_get",
        "source_login_ui_inspect",
        "source_login_check",
        "source_login_probe",
        "reader_pay_probe",
        "eval_js"
    )

    fun tools(): List<Map<String, Any>> = listOf(
        McpModuleSupport.tool(
            "reader_login_pay_state_get",
            "Read-only snapshot of the current reading page: book/chapter, chapter pay flag, " +
                "whether payAction/loginCheckJs exist, login form type, foreground activity, " +
                "and recent related toasts/app errors. No UI is launched.",
            emptyMap()
        ),
        McpModuleSupport.tool(
            "source_login_ui_inspect",
            "Inspect one source's login configuration read-only: login form type (v2/v1/webview), " +
                "loginCheckJs presence, and for v2 sources the sanitized RowUi control list. " +
                "Does not open any dialog and never executes loginAction.",
            mapOf(
                "source_url" to McpModuleSupport.field(
                    "string", "BookSource.bookSourceUrl / RssSource key / auto_task:<id>"
                ),
                "state_json" to McpModuleSupport.field(
                    "string", "Optional loginUi(state) argument, default {}"
                )
            ),
            "source_url"
        ),
        McpModuleSupport.tool(
            "source_login_check",
            "Check a source's login state by running its loginCheckJs against a real search " +
                "response, mirroring the WebBook flow. Does not modify credentials or cookies.",
            mapOf(
                "source_url" to McpModuleSupport.field("string", "BookSource.bookSourceUrl"),
                "timeout_seconds" to timeoutField
            ),
            "source_url"
        ),
        McpModuleSupport.tool(
            "source_login_probe",
            "Silent login session probe: resolve the same form branch as SourceLoginActivity, " +
                "return the sanitized v2 RowUi structure, and optionally (include_action_result=true) " +
                "silently evaluate one loginAction. No Activity is started, no dialog is shown, " +
                "no credentials are filled. Returns silent=true, ui_action=none.",
            mapOf(
                "source_url" to McpModuleSupport.field(
                    "string", "BookSource.bookSourceUrl / RssSource key / auto_task:<id>"
                ),
                "state_json" to McpModuleSupport.field(
                    "string", "Optional loginUi(state)/loginAction state, default {}"
                ),
                "include_action_result" to McpModuleSupport.field(
                    "boolean", "Silently evaluate one loginAction; requires action"
                ),
                "action" to McpModuleSupport.field("string", "Action name for include_action_result"),
                "form_json" to McpModuleSupport.field(
                    "string", "Form values JSON for include_action_result, default {}"
                )
            ),
            "source_url"
        ),
        McpModuleSupport.tool(
            "reader_pay_probe",
            "Silent pay-action probe locked to the current reading page. dry_run=true (default) " +
                "only pre-checks isPay/payAction shape and the injection variable list. " +
                "dry_run=false really evaluates payAction with an activity-less host and returns " +
                "abs_url/true/error; it performs real network requests, never shows a confirm " +
                "dialog, never opens the payment WebView and never clears the content cache.",
            mapOf(
                "dry_run" to McpModuleSupport.field("boolean", "Default true; false really evaluates payAction"),
                "timeout_seconds" to timeoutField
            )
        ),
        McpModuleSupport.tool(
            "eval_js",
            "Evaluate one JavaScript snippet in the real book-source JS environment " +
                "(Rhino + java bindings from AnalyzeUrl): java/baseUrl/cookie/cache/page/key/book/source/result/infoMap. " +
                "Returns the evaluated value and the java.log outputs produced during evaluation. " +
                "The snippet runs once for diagnosis; nothing is saved.",
            mapOf(
                "source_url" to McpModuleSupport.field(
                    "string", "BookSource.bookSourceUrl / RssSource key; provides the JS environment and shared scope"
                ),
                "js" to McpModuleSupport.field("string", "JavaScript snippet to evaluate"),
                "base_url" to McpModuleSupport.field("string", "Optional baseUrl binding, defaults to the source key"),
                "result" to McpModuleSupport.field("string", "Optional `result` variable value passed into the snippet"),
                "timeout_seconds" to timeoutField
            ),
            "source_url", "js"
        )
    )

    fun call(name: String, arguments: JsonObject): Map<String, Any?>? {
        if (name !in toolNames) return null
        return try {
            McpModuleSupport.validate(name, arguments, tools())
            when (name) {
                "reader_login_pay_state_get" -> readerLoginPayStateGet()
                "source_login_ui_inspect" -> sourceLoginUiInspect(arguments)
                "source_login_check" -> sourceLoginCheck(arguments)
                "source_login_probe" -> sourceLoginProbe(arguments)
                "reader_pay_probe" -> readerPayProbe(arguments)
                "eval_js" -> evalJs(arguments)
                else -> null
            }
        } catch (e: Exception) {
            McpModuleSupport.result(name, null, e.localizedMessage ?: e.javaClass.simpleName)
        }
    }

    // ------------------------------------------------------------------
    // 数据源解析：书源 / 订阅源 / 定时任务虚拟源
    // ------------------------------------------------------------------

    private fun resolveSource(url: String): BaseSource? {
        appDb.bookSourceDao.getBookSource(url)?.let { return it }
        appDb.rssSourceDao.getByKey(url)?.let { return it }
        if (url.startsWith("${AutoTask.SOURCE_KEY}:")) {
            val id = url.removePrefix("${AutoTask.SOURCE_KEY}:")
            AutoTask.getRules().firstOrNull { it.id == id }?.let { return AutoTask.buildSource(it) }
        }
        return null
    }

    private fun sourceDisplayName(source: BaseSource): String? {
        return (source as? BookSource)?.bookSourceName ?: source.getKey()
    }

    private fun resolveLoginForm(source: BaseSource): InteractionDebugProbe.LoginForm {
        val v2 = source.isLoginUiV2()
        return InteractionDebugProbe.resolveLoginForm(source.loginUi, v2, source.canRenderLoginUiV2())
    }

    private fun recentToasts(limit: Int): List<Map<String, Any?>> {
        return DebugEventCenter.getLogsByCategory(DebugCategory.TOAST, limit).map { event ->
            mapOf(
                "id" to event.id,
                "time" to event.time,
                "text" to event.detail,
                "activity" to event.tags[ToastContext.KEY_ACTIVITY],
                "source_name" to event.tags[ToastContext.KEY_SOURCE_NAME],
                "silent" to (event.tags[SilentToastTag] == "true")
            )
        }
    }

    private const val SilentToastTag = "silent"

    private fun recentAppErrors(limit: Int): List<Map<String, Any?>> {
        return AppLog.logs
            .filter { it.third != null }
            .take(limit)
            .map { entry ->
                mapOf(
                    "id" to entry.first,
                    "message_preview" to entry.second.lineSequence().firstOrNull().orEmpty().take(300),
                    "throwable_class" to entry.third?.javaClass?.name
                )
            }
    }

    // ------------------------------------------------------------------
    // reader_login_pay_state_get
    // ------------------------------------------------------------------

    private fun readerLoginPayStateGet(): Map<String, Any?> {
        val book = ReadBook.book
        val source = ReadBook.bookSource
        if (book == null || source == null) {
            return McpModuleSupport.result(
                "reader_login_pay_state_get", null,
                "当前没有打开的书或书源；先在阅读页打开一本书"
            )
        }
        val chapter = appDb.bookChapterDao.getChapter(book.bookUrl, ReadBook.durChapterIndex)
        val payAction = source.getContentRule().payAction
        val form = resolveLoginForm(source)
        val data = linkedMapOf<String, Any?>(
            "book_name" to book.name,
            "book_url" to book.bookUrl,
            "book_source_url" to source.bookSourceUrl,
            "book_source_name" to source.bookSourceName,
            "chapter_index" to ReadBook.durChapterIndex,
            "chapter_title" to chapter?.title,
            "chapter_is_pay" to chapter?.isPay,
            "pay_action_present" to !payAction.isNullOrBlank(),
            "pay_action_chars" to payAction?.length,
            "login_check_js_present" to ((source as? BookSource)?.loginCheckJs?.isNotBlank() == true),
            "login_form" to InteractionDebugProbe.loginFormName(form),
            "foreground_activity" to LifecycleHelp.getCurrentActivityName(),
            "recent_toasts" to recentToasts(5),
            "recent_app_errors" to recentAppErrors(5),
            "note" to "chapter_is_pay 是章节已购买标记；是否需要购买由站点正文流程决定，结合 recent_toasts 判断"
        )
        return McpModuleSupport.result("reader_login_pay_state_get", data)
    }

    // ------------------------------------------------------------------
    // source_login_ui_inspect
    // ------------------------------------------------------------------

    private fun sourceLoginUiInspect(arguments: JsonObject): Map<String, Any?> {
        val url = McpModuleSupport.run { arguments.string("source_url", required = true) }!!
        val source = resolveSource(url)
            ?: return McpModuleSupport.result(
                "source_login_ui_inspect", null, "未找到书源或订阅源，请检查 source_url"
            )
        val stateJson = McpModuleSupport.run { arguments.string("state_json") } ?: "{}"
        val v2 = source.isLoginUiV2()
        val form = resolveLoginForm(source)
        val data = linkedMapOf<String, Any?>(
            "source_url" to source.getKey(),
            "source_name" to sourceDisplayName(source),
            "login_ui_v2" to v2,
            "can_render_login_ui_v2" to source.canRenderLoginUiV2(),
            "login_check_js_present" to ((source as? BookSource)?.loginCheckJs?.isNotBlank() == true),
            "login_url_present" to !source.loginUrl.isNullOrBlank(),
            "form" to InteractionDebugProbe.loginFormName(form)
        )
        if (form == InteractionDebugProbe.LoginForm.DIALOG_V2) {
            val render = runCatching { LoginUiV2.parseRender(source.evalLoginUiV2(stateJson)) }
            val rows = render.getOrNull()
            if (rows == null) {
                data["render_error"] = render.exceptionOrNull()?.localizedMessage
                    ?: "loginUi(state) 返回值不是 {rows:[...]}"
            } else {
                data["rows"] = rows.map { InteractionDebugProbe.sanitizeRowUi(it) }
            }
        }
        return McpModuleSupport.result("source_login_ui_inspect", data)
    }

    // ------------------------------------------------------------------
    // source_login_check
    // ------------------------------------------------------------------

    private fun sourceLoginCheck(arguments: JsonObject): Map<String, Any?> {
        val url = McpModuleSupport.run { arguments.string("source_url", required = true) }!!
        val source = resolveSource(url)
            ?: return McpModuleSupport.result(
                "source_login_check", null, "未找到书源或订阅源，请检查 source_url"
            )
        val checkJs = (source as? BookSource)?.loginCheckJs
        if (checkJs.isNullOrBlank()) {
            return McpModuleSupport.result(
                "source_login_check",
                mapOf(
                    "login_check_required" to false,
                    "note" to "书源未配置 loginCheckJs，抓取流程不会做登录检查"
                )
            )
        }
        val searchUrl = (source as? BookSource)?.searchUrl
        if (searchUrl.isNullOrBlank()) {
            return McpModuleSupport.result(
                "source_login_check", null,
                "书源配置了 loginCheckJs 但没有 searchUrl，无法发起检查请求"
            )
        }
        val outcome = runCatching {
            McpModuleSupport.timed(arguments) {
                val analyzeUrl = AnalyzeUrl(
                    mUrl = searchUrl,
                    key = "",
                    page = 1,
                    baseUrl = source.getKey(),
                    source = source,
                    ruleData = RuleData(),
                    coroutineContext = currentCoroutineContext()
                )
                val response = analyzeUrl.getStrResponseAwait()
                analyzeUrl.evalJS(checkJs, response) as StrResponse
            }
        }
        val checked = outcome.getOrNull()
        val needsLogin = outcome.isFailure || checked?.code() == 500
        val data = linkedMapOf<String, Any?>(
            "login_check_required" to true,
            "needs_login" to needsLogin,
            "response_code" to checked?.code(),
            "response_url" to checked?.url(),
            "body_preview" to checked?.body?.lineSequence()?.firstOrNull()?.take(500),
            "check_error" to outcome.exceptionOrNull()?.localizedMessage,
            "recent_toasts" to recentToasts(5)
        )
        return McpModuleSupport.result("source_login_check", data)
    }

    // ------------------------------------------------------------------
    // source_login_probe
    // ------------------------------------------------------------------

    private fun sourceLoginProbe(arguments: JsonObject): Map<String, Any?> {
        val url = McpModuleSupport.run { arguments.string("source_url", required = true) }!!
        val source = resolveSource(url)
            ?: return McpModuleSupport.result(
                "source_login_probe", null, "未找到书源或订阅源，请检查 source_url"
            )
        val stateJson = McpModuleSupport.run { arguments.string("state_json") } ?: "{}"
        val v2 = source.isLoginUiV2()
        val form = resolveLoginForm(source)
        val data = linkedMapOf<String, Any?>(
            "silent" to true,
            "ui_action" to "none",
            "source_url" to source.getKey(),
            "source_name" to sourceDisplayName(source),
            "login_ui_v2" to v2,
            "can_render_login_ui_v2" to source.canRenderLoginUiV2(),
            "form" to InteractionDebugProbe.loginFormName(form)
        )
        if (form == InteractionDebugProbe.LoginForm.DIALOG_V2) {
            val render = runCatching { LoginUiV2.parseRender(source.evalLoginUiV2(stateJson)) }
            val rows = render.getOrNull()
            if (rows == null) {
                data["render_error"] = render.exceptionOrNull()?.localizedMessage
                    ?: "loginUi(state) 返回值不是 {rows:[...]}"
            } else {
                data["rows"] = rows.map { InteractionDebugProbe.sanitizeRowUi(it) }
            }
        }
        val includeActionResult = McpModuleSupport.run { arguments.bool("include_action_result") } == true
        if (includeActionResult) {
            val action = McpModuleSupport.run { arguments.string("action") }
                ?: return McpModuleSupport.result(
                    "source_login_probe", null, "include_action_result=true 时 action 必填"
                )
            val formJson = McpModuleSupport.run { arguments.string("form_json") } ?: "{}"
            val outcome = runCatching { source.evalLoginActionV2(action, stateJson, formJson) }
            if (outcome.isFailure) {
                data["action_error"] = outcome.exceptionOrNull()?.localizedMessage
            } else {
                val parsed = LoginUiV2.parseActionResult(outcome.getOrNull())
                data["action_result"] = mapOf(
                    "state_json" to parsed.stateJson,
                    "error" to parsed.error,
                    "close" to parsed.close,
                    "malformed" to parsed.malformed,
                    "unknown_keys" to parsed.unknownKeys,
                    "has_login" to (parsed.loginJson != null)
                )
            }
            recordSilentToast(
                "MCP 静默登录探针执行动作 $action",
                ToastContext(sourceName = sourceDisplayName(source))
            )
        }
        return McpModuleSupport.result("source_login_probe", data)
    }

    // ------------------------------------------------------------------
    // reader_pay_probe
    // ------------------------------------------------------------------

    private fun readerPayProbe(arguments: JsonObject): Map<String, Any?> {
        val dryRun = McpModuleSupport.run { arguments.bool("dry_run") } ?: true
        val book = ReadBook.book
        val source = ReadBook.bookSource
        if (book == null || source == null) {
            return McpModuleSupport.result(
                "reader_pay_probe", null, "当前没有打开的书或书源；先在阅读页打开一本书"
            )
        }
        if (book.isLocal) {
            return McpModuleSupport.result(
                "reader_pay_probe", null, "本地书籍无需购买"
            )
        }
        val chapter = appDb.bookChapterDao.getChapter(book.bookUrl, ReadBook.durChapterIndex)
            ?: return McpModuleSupport.result(
                "reader_pay_probe", null, "未找到当前章节，请刷新目录后重试"
            )
        val payAction = source.getContentRule().payAction
        if (payAction.isNullOrBlank()) {
            return McpModuleSupport.result(
                "reader_pay_probe",
                mapOf(
                    "dry_run" to dryRun,
                    "pay_action_present" to false,
                    "chapter_title" to chapter.title,
                    "chapter_is_pay" to chapter.isPay,
                    "note" to "书源正文规则未配置 payAction，无购买动作可执行"
                )
            )
        }
        if (dryRun) {
            return McpModuleSupport.result(
                "reader_pay_probe",
                mapOf(
                    "dry_run" to true,
                    "pay_action_present" to true,
                    "book_name" to book.name,
                    "chapter_title" to chapter.title,
                    "chapter_is_pay" to chapter.isPay,
                    "pay_action_chars" to payAction.length,
                    "pay_action_preview" to payAction.take(500),
                    "injection_variables" to listOf(
                        "java", "book", "chapter", "title", "baseUrl", "result", "src"
                    ),
                    "note" to "dry_run=true 只做静态预检；真实执行请显式传 dry_run=false，" +
                        "会产生真实网络请求与站点侧状态变化，仅用于诊断脚本返回值与失败原因"
                )
            )
        }
        // dry_run=false：真实执行 payAction，占 C06 单调试锁，一次只跑一个调试任务
        if (!McpServer.debugRunLock.tryLock()) {
            return McpModuleSupport.result(
                "reader_pay_probe", null,
                "Another MCP debugger is active; finish it first (retry_after_seconds=35)"
            )
        }
        try {
            if (Debug.callback != null) {
                return McpModuleSupport.result(
                    "reader_pay_probe", null, "Another native debugger is active; finish it first"
                )
            }
            McpServer.debugSession.set(
                McpServer.DebugSessionInfo("reader_pay_probe", System.currentTimeMillis())
            )
            val timeoutMs = McpModuleSupport.run {
                arguments.int("timeout_seconds", 40, 1, 45)
            } * 1000L
            val start = System.currentTimeMillis()
            val outcome = runCatching {
                runBlocking(Dispatchers.IO) {
                    withTimeout(timeoutMs) {
                        source.evalJS(payAction) {
                            put("java", SourceLoginJsExtensions(null, source, BookType.text))
                            put("book", book)
                            put("chapter", chapter)
                            put("title", chapter.title)
                            put("baseUrl", chapter.url)
                            put("result", null)
                            put("src", null)
                        }
                    }
                }
            }
            val elapsed = System.currentTimeMillis() - start
            if (outcome.isFailure) {
                val error = outcome.exceptionOrNull()
                recordSilentToast(
                    "购买探针执行出错: ${error?.localizedMessage}",
                    ToastContext(sourceName = source.bookSourceName)
                )
                return McpModuleSupport.result(
                    "reader_pay_probe",
                    mapOf(
                        "dry_run" to false,
                        "elapsed_ms" to elapsed,
                        "error" to error?.localizedMessage,
                        "note" to "未弹确认框、未打开支付页、未清缓存刷新目录；购买确认仍需在手机上完成"
                    ),
                    error?.localizedMessage
                )
            }
            val value = outcome.getOrNull()?.toString()
            val kind = InteractionDebugProbe.classifyPayResult(value)
            recordSilentToast(
                "购买探针执行完成: ${InteractionDebugProbe.payResultKindName(kind)}",
                ToastContext(sourceName = source.bookSourceName)
            )
            return McpModuleSupport.result(
                "reader_pay_probe",
                mapOf(
                    "dry_run" to false,
                    "result_kind" to InteractionDebugProbe.payResultKindName(kind),
                    "result_value" to value?.take(1000),
                    "is_abs_url" to (kind == InteractionDebugProbe.PayResultKind.ABS_URL),
                    "elapsed_ms" to elapsed,
                    "note" to "未弹确认框、未打开支付页、未清缓存刷新目录；购买确认仍需在手机上完成"
                )
            )
        } finally {
            McpServer.debugSession.set(null)
            McpServer.debugRunLock.unlock()
        }
    }

    /**
     * eval_js：在真实书源 JS 环境求值一段脚本。
     *
     * 复用 [AnalyzeUrl.evalJS] 的完整 bindings（java/baseUrl/cookie/cache/page/key/book/source/result/infoMap
     * 与书源 sharedScope），保证诊断脚本看到的环境和抓取时一致。脚本只求值一次、不落库；
     * java.log 的输出从应用日志窗口按时间窗口捞回来，方便定位脚本内部行为。
     */
    private fun evalJs(arguments: JsonObject): Map<String, Any?> {
        val sourceUrl = McpModuleSupport.run { arguments.string("source_url", required = true) }!!
        val js = McpModuleSupport.run { arguments.string("js", required = true) }!!
        val baseUrlArg = McpModuleSupport.run { arguments.string("base_url") }?.takeIf { it.isNotBlank() }
        val resultArg = McpModuleSupport.run { arguments.string("result") }
        val source = resolveSource(sourceUrl)
            ?: return McpModuleSupport.result("eval_js", null, "未找到书源/订阅源，请检查 source_url")
        val effectiveBaseUrl = baseUrlArg ?: source.getKey()
        val startTime = System.currentTimeMillis()
        val outcome = runCatching {
            McpModuleSupport.timed(arguments) {
                val analyzeUrl = AnalyzeUrl(
                    mUrl = effectiveBaseUrl,
                    baseUrl = source.getKey(),
                    source = source,
                    ruleData = RuleData(),
                    coroutineContext = currentCoroutineContext()
                )
                analyzeUrl.evalJS(js, resultArg)
            }
        }
        val javaLogs = DebugEventCenter.getLogsByCategory(DebugCategory.APP)
            .filter { it.time >= startTime }
            .takeLast(20)
            .map { event ->
                mapOf(
                    "time_text" to formatEvalLogTime(event.time),
                    "message" to event.message.lineSequence().firstOrNull()?.take(500).orEmpty()
                )
            }
        return outcome.fold(
            onSuccess = { value ->
                McpModuleSupport.result(
                    "eval_js",
                    mapOf(
                        "result" to serializeEvalValue(value),
                        "result_type" to value?.javaClass?.simpleName,
                        "java_logs" to javaLogs
                    )
                )
            },
            onFailure = { e ->
                McpModuleSupport.result(
                    "eval_js",
                    mapOf("result" to null, "java_logs" to javaLogs),
                    e.localizedMessage ?: e.javaClass.simpleName
                )
            }
        )
    }

    private fun serializeEvalValue(value: Any?): Any? {
        if (value == null) return null
        if (value is String) return value
        return runCatching { Gson().toJson(value) }.getOrElse { value.toString() }
    }

    private fun formatEvalLogTime(time: Long): String {
        return java.text.SimpleDateFormat("HH:mm:ss.SSS", java.util.Locale.getDefault())
            .format(java.util.Date(time))
    }
}
