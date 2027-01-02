package com.city16011.deliverytracker

import com.city16011.localai.ActionSafetyGate
import com.city16011.localai.AssistantRequest
import com.city16011.localai.AssistantResponse
import com.city16011.localai.AssistantRuntime
import com.city16011.localai.AuthorizationStatus
import com.city16011.localai.DiagnosticCheck
import com.city16011.localai.DiagnosticItem
import com.city16011.localai.DiagnosticStatus
import com.city16011.localai.InputSource
import com.city16011.localai.LocalAiEngine
import com.city16011.localai.ParsedReportQuery
import com.city16011.localai.SkillDescriptor
import com.city16011.localai.SkillRegistry
import com.city16011.localai.ReportQueryParser
import com.city16011.localai.StartupDiagnostics
import java.util.UUID

/**
 * Android host adapter for the portable Local-AI core.
 * It owns semantic interpretation and cash-write authorization only;
 * actual reads, navigation, speech I/O and persistence stay in OverlayService.
 */
internal class VoiceAssistantCore {
    private val sessionId = "delivery-voice-session"
    private val registry = SkillRegistry().apply {
        register(
            SkillDescriptor(
                id = "cash_write",
                operations = setOf(com.city16011.localai.AssistantOperation.PREPARE_CASH_WRITE),
                version = 1,
                description = "填寫指定現金訂單金額",
                requiredCapabilities = setOf("cash-write"),
                requiredPermissions = setOf("cash-write-confirmation"),
                hasSideEffects = true,
                requiresExplicitConfirmation = true,
                triggerPhrases = setOf("填現金", "補填現金", "現金單填", "現金填", "填入現金", "輸入現金", "登記現金", "記錄現金", "現金記錄", "填第", "補第", "填入第", "輸入第", "登記第")
            )
        )
        register(
            SkillDescriptor(
                id = "delivery_read_query",
                operations = setOf(
                    com.city16011.localai.AssistantOperation.QUERY_COMPLETED_ORDERS,
                    com.city16011.localai.AssistantOperation.QUERY_TODAY_ORDERS,
                    com.city16011.localai.AssistantOperation.QUERY_ORDER_DETAILS,
                    com.city16011.localai.AssistantOperation.QUERY_ACTIVE_ORDERS,
                    com.city16011.localai.AssistantOperation.QUERY_CASH_STATS,
                    com.city16011.localai.AssistantOperation.QUERY_TIRE_PRESSURE,
                    com.city16011.localai.AssistantOperation.QUERY_PERIOD_REPORT
                ),
                version = 1,
                description = "查詢訂單、統計、完成紀錄與胎壓資料",
                requiredCapabilities = setOf("delivery-read-query"),
                requiredPermissions = setOf("app-data-read"),
                triggerPhrases = setOf(
                    "看今天所有訂單", "看每一筆訂單的明細", "查看目前進行中訂單", "進行中訂單", "查完成單",
                    "完成訂單有哪些", "今天完成幾單", "今天現金收入", "本週現金收入",
                    "上週收入", "本月收入", "上個月收入", "今天收入", "本週完成幾單",
                    "平均每公里", "總公里", "接單時間", "查胎壓", "胎壓多少"
                )
            )
        )
        register(
            SkillDescriptor(
                id = "app_navigation",
                operations = setOf(
                    com.city16011.localai.AssistantOperation.SHOW_HOME,
                    com.city16011.localai.AssistantOperation.SHOW_REPORT,
                    com.city16011.localai.AssistantOperation.SHOW_COMPLETED,
                    com.city16011.localai.AssistantOperation.SHOW_SETTINGS,
                    com.city16011.localai.AssistantOperation.EXPAND_ACTIVE_ORDERS,
                    com.city16011.localai.AssistantOperation.COLLAPSE_ACTIVE_ORDERS,
                    com.city16011.localai.AssistantOperation.SHOW_DIAGNOSTIC_REPORT,
                    com.city16011.localai.AssistantOperation.SHOW_FLOATING_BALL,
                    com.city16011.localai.AssistantOperation.HIDE_FLOATING_BALL,
                    com.city16011.localai.AssistantOperation.APP_TO_FOREGROUND
                ),
                version = 1,
                description = "切換外送助手頁面與懸浮球顯示",
                requiredCapabilities = setOf("app-navigation"),
                requiredPermissions = setOf("app-page-navigation"),
                triggerPhrases = setOf(
                    "看主頁", "回到主頁", "看統計", "統計頁", "看完成頁", "打開完成頁", "開啟完成頁", "進入完成頁",
                    "打開完成單頁", "開啟完成單頁", "完成紀錄頁", "看完成單", "打開手動", "開手動", "打開手動模式", "開啟手動模式", "開手動模式", "手動開單", "看設定", "設定頁", "查看自檢結果", "顯示懸浮球", "收起懸浮球",
                    "回到桌面", "打開外送助手"
                )
            )
        )
        register(
            SkillDescriptor(
                id = "app_home_controls",
                operations = setOf(
                    com.city16011.localai.AssistantOperation.RUN_SELF_DIAGNOSTIC,
                    com.city16011.localai.AssistantOperation.START_SCREENSHOT_MONITOR,
                    com.city16011.localai.AssistantOperation.RELOAD_LATEST_SCREENSHOT,
                    com.city16011.localai.AssistantOperation.SET_DELIVERY_MODE,
                    com.city16011.localai.AssistantOperation.SET_MANUAL_MODE,
                    com.city16011.localai.AssistantOperation.OPEN_SCREENSHOT_SWAP_MODE
                ),
                version = 1,
                description = "操作主頁模式與截圖工具入口",
                requiredCapabilities = setOf("app-navigation", "delivery-monitoring"),
                requiredPermissions = setOf("app-page-navigation", "app-data-monitor"),
                triggerPhrases = setOf(
                    "切到外送模式", "切換手動模式", "互換夾疊截圖",
                    "開始監聽截圖", "監聽新截圖", "重新讀取截圖", "重載截圖"
                )
            )
        )
        register(
            SkillDescriptor(
                id = "app_settings_controls",
                operations = setOf(
                    com.city16011.localai.AssistantOperation.OPEN_LAW_CONFIG_EDITOR,
                    com.city16011.localai.AssistantOperation.OPEN_TIRE_PRESSURE_EDITOR,
                    com.city16011.localai.AssistantOperation.OPEN_TOTAL_INCOME_EDITOR,
                    com.city16011.localai.AssistantOperation.OPEN_BIWEEKLY_DRAWER,
                    com.city16011.localai.AssistantOperation.OPEN_BIWEEKLY_SETTLEMENT_EDITOR
                ),
                version = 1,
                description = "開啟既有設定與統計編輯介面",
                requiredCapabilities = setOf("app-navigation"),
                requiredPermissions = setOf("app-page-navigation"),
                triggerPhrases = setOf(
                    "設定專法參數", "編輯專法參數", "設定胎壓", "設定前後輪胎壓",
                    "修改總收入", "編輯總收入", "查看雙週結算", "打開雙週結算"
                )
            )
        )
    }

    private val runtime = AssistantRuntime(
        engine = LocalAiEngine(maxContext = 6),
        diagnostics = StartupDiagnostics(
            listOf(
                DiagnosticCheck {
                    val probe = LocalAiEngine(maxContext = 2)
                    val result = probe.process("你好")
                    DiagnosticItem(
                        id = "local_ai_conversation",
                        status = if (result.intent == com.city16011.localai.Intent.GREETING) DiagnosticStatus.PASS else DiagnosticStatus.FAIL,
                        message = if (result.intent == com.city16011.localai.Intent.GREETING) "本地對話辨識正常" else "本地對話辨識測試未通過",
                        remediationHint = "檢查 LocalAiEngine 初始化與語意分類。"
                    )
                },
                DiagnosticCheck {
                    val probe = LocalAiEngine(maxContext = 2)
                    val result = probe.process("看完成頁")
                    DiagnosticItem(
                        id = "local_ai_navigation",
                        status = if (result.operation == com.city16011.localai.AssistantOperation.SHOW_COMPLETED) DiagnosticStatus.PASS else DiagnosticStatus.FAIL,
                        message = if (result.operation == com.city16011.localai.AssistantOperation.SHOW_COMPLETED) "APP 導覽意圖辨識正常" else "APP 導覽意圖辨識測試未通過",
                        remediationHint = "檢查核心操作意圖與 APP 導覽合約。"
                    )
                },
                DiagnosticCheck {
                    val parsed = ReportQueryParser().parse("今天收入")
                    DiagnosticItem(
                        id = "local_ai_report_parser",
                        status = if (parsed != null) DiagnosticStatus.PASS else DiagnosticStatus.FAIL,
                        message = if (parsed != null) "統計日期與指標解析正常" else "統計查詢解析測試未通過",
                        remediationHint = "檢查 ReportQueryParser 日期與指標解析。"
                    )
                },
                DiagnosticCheck {
                    val probe = LocalAiEngine(maxContext = 2)
                    val parsed = probe.parseCashWriteRequest("填第2筆現金300")
                    val passed = parsed.ordinal == 2 && parsed.amount == 300.0
                    DiagnosticItem(
                        id = "local_ai_cash_parser",
                        status = if (passed) DiagnosticStatus.PASS else DiagnosticStatus.FAIL,
                        message = if (passed) "現金訂單與金額解析正常" else "現金訂單與金額解析測試未通過",
                        remediationHint = "檢查核心現金單序號及金額解析。"
                    )
                },
                DiagnosticCheck {
                    val probe = LocalAiEngine(maxContext = 2)
                    val now = java.time.Instant.parse("2027-01-02T12:00:00Z").toEpochMilli()
                    val parsed = probe.parseCompletedDate("查2026年12月24日完成單", now)
                    val passed = parsed == "2026-12-24"
                    DiagnosticItem(
                        id = "local_ai_completed_date_parser",
                        status = if (passed) DiagnosticStatus.PASS else DiagnosticStatus.FAIL,
                        message = if (passed) "完成單日期解析正常" else "完成單日期解析測試未通過",
                        remediationHint = "檢查核心日期解析及台灣 04:00 換日規則。"
                    )
                },
                DiagnosticCheck {
                    val probe = LocalAiEngine(maxContext = 2)
                    val todayOrders = probe.process("看今天所有訂單").operation ==
                        com.city16011.localai.AssistantOperation.QUERY_TODAY_ORDERS
                    val cashStats = probe.process("今天現金收入").operation ==
                        com.city16011.localai.AssistantOperation.QUERY_CASH_STATS
                    val periodCashStats = probe.process("本週現金收入").operation ==
                        com.city16011.localai.AssistantOperation.QUERY_PERIOD_REPORT
                    val passed = todayOrders && cashStats && periodCashStats
                    DiagnosticItem(
                        id = "local_ai_delivery_queries",
                        status = if (passed) DiagnosticStatus.PASS else DiagnosticStatus.FAIL,
                        message = if (passed) "今日訂單與現金查詢路由正常" else "訂單或現金查詢路由測試未通過",
                        remediationHint = "檢查核心今日訂單及現金統計意圖。"
                    )
                },
                DiagnosticCheck {
                    val probe = LocalAiEngine(maxContext = 2)
                    val result = probe.process("標記完成第1筆訂單")
                    val passed = result.operation ==
                        com.city16011.localai.AssistantOperation.DENY_ORDER_MUTATION
                    DiagnosticItem(
                        id = "local_ai_mutation_guard",
                        status = if (passed) DiagnosticStatus.PASS else DiagnosticStatus.FAIL,
                        message = if (passed) "禁止語音修改訂單狀態的防護正常" else "訂單狀態修改防護測試未通過",
                        remediationHint = "檢查核心禁止操作與權限邊界。"
                    )
                },
                DiagnosticCheck {
                    val probe = LocalAiEngine(maxContext = 2)
                    val lastWeek = probe.parseReportPeriod("上個禮拜平均每公里") ==
                        com.city16011.localai.ReportPeriod.LAST_WEEK
                    val lastMonth = probe.parseReportPeriod("上個月收入") ==
                        com.city16011.localai.ReportPeriod.LAST_MONTH
                    val detail = probe.parseCompletedOrderDetail("查第2筆專法差額") ==
                        com.city16011.localai.CompletedOrderDetail.LAW_DIFF
                    val passed = lastWeek && lastMonth && detail
                    DiagnosticItem(
                        id = "local_ai_report_periods",
                        status = if (passed) DiagnosticStatus.PASS else DiagnosticStatus.FAIL,
                        message = if (passed) "週報、月報與完成單細項解析正常" else "統計期間或完成單細項解析測試未通過",
                        remediationHint = "檢查核心統計期間、指標與完成單細項語意。"
                    )
                },
                DiagnosticCheck {
                    val probe = LocalAiEngine(maxContext = 2)
                    val routes = mapOf(
                        "主頁" to com.city16011.localai.AssistantOperation.SHOW_HOME,
                        "統計" to com.city16011.localai.AssistantOperation.SHOW_REPORT,
                        "完成頁" to com.city16011.localai.AssistantOperation.SHOW_COMPLETED,
                        "看設定" to com.city16011.localai.AssistantOperation.SHOW_SETTINGS,
                        "顯示懸浮球" to com.city16011.localai.AssistantOperation.SHOW_FLOATING_BALL,
                        "收起懸浮球" to com.city16011.localai.AssistantOperation.HIDE_FLOATING_BALL,
                        "打開外送助手" to com.city16011.localai.AssistantOperation.APP_TO_FOREGROUND,
                        "查看自檢結果" to com.city16011.localai.AssistantOperation.SHOW_DIAGNOSTIC_REPORT,
                        "展開進行中訂單" to com.city16011.localai.AssistantOperation.EXPAND_ACTIVE_ORDERS,
                        "收起進行中訂單" to com.city16011.localai.AssistantOperation.COLLAPSE_ACTIVE_ORDERS,
                        "新增雙週結算" to com.city16011.localai.AssistantOperation.OPEN_BIWEEKLY_SETTLEMENT_EDITOR,
                        "開始監聽截圖" to com.city16011.localai.AssistantOperation.START_SCREENSHOT_MONITOR,
                        "重新讀取截圖" to com.city16011.localai.AssistantOperation.RELOAD_LATEST_SCREENSHOT,
                        "切到外送模式" to com.city16011.localai.AssistantOperation.SET_DELIVERY_MODE,
                        "切換手動模式" to com.city16011.localai.AssistantOperation.SET_MANUAL_MODE,
                        "設定專法參數" to com.city16011.localai.AssistantOperation.OPEN_LAW_CONFIG_EDITOR,
                        "設定前後輪胎壓" to com.city16011.localai.AssistantOperation.OPEN_TIRE_PRESSURE_EDITOR,
                        "修改總收入" to com.city16011.localai.AssistantOperation.OPEN_TOTAL_INCOME_EDITOR,
                        "查看雙週結算" to com.city16011.localai.AssistantOperation.OPEN_BIWEEKLY_DRAWER,
                        "互換夾疊截圖" to com.city16011.localai.AssistantOperation.OPEN_SCREENSHOT_SWAP_MODE,
                        "查胎壓" to com.city16011.localai.AssistantOperation.QUERY_TIRE_PRESSURE,
                        "今天現金收入" to com.city16011.localai.AssistantOperation.QUERY_CASH_STATS,
                        "本週現金收入" to com.city16011.localai.AssistantOperation.QUERY_PERIOD_REPORT,
                        "查完成單" to com.city16011.localai.AssistantOperation.QUERY_COMPLETED_ORDERS,
                        "看今天所有訂單" to com.city16011.localai.AssistantOperation.QUERY_TODAY_ORDERS,
                        "看每一筆訂單的明細" to com.city16011.localai.AssistantOperation.QUERY_ORDER_DETAILS,
                        "查看目前進行中訂單" to com.city16011.localai.AssistantOperation.QUERY_ACTIVE_ORDERS,
                        "幫我備份" to com.city16011.localai.AssistantOperation.DENY_BACKUP_OPERATION,
                        "重設接單時間" to com.city16011.localai.AssistantOperation.DENY_TIME_MUTATION
                    )
                    val failed = routes.filter { (phrase, expected) ->
                        probe.process(phrase).operation != expected
                    }.keys
                    val casual = probe.process("我今天先去跑幾個小時")
                    val casualIsChat = casual.intent == com.city16011.localai.Intent.CHAT &&
                        casual.operation == null
                    val passed = failed.isEmpty() && casualIsChat
                    DiagnosticItem(
                        id = "local_ai_app_routes",
                        status = if (passed) DiagnosticStatus.PASS else DiagnosticStatus.FAIL,
                        message = if (passed) "APP 導覽、查詢、限制操作與日常聊天路由正常"
                            else "核心路由測試失敗：" + (failed.joinToString("、").ifBlank { "日常聊天誤判" }),
                        remediationHint = "檢查 LocalAiEngine 意圖分類及 APP 操作合約。"
                    )
                },
                DiagnosticCheck {
                    val expectedSkills = mapOf(
                        "看統計" to "app_navigation",
                        "查看目前進行中訂單" to "delivery_read_query",
                        "開始監聽截圖" to "app_home_controls",
                        "設定專法參數" to "app_settings_controls",
                        "填第2筆現金300" to "cash_write"
                    )
                    val failed = expectedSkills.filter { (phrase, expectedId) ->
                        registry.matchForText(phrase, APP_GRANTED_CAPABILITIES, APP_GRANTED_PERMISSIONS)
                            .skill?.id != expectedId
                    }.keys
                    val expectedOperations = mapOf(
                        com.city16011.localai.AssistantOperation.PREPARE_CASH_WRITE to "cash_write",
                        com.city16011.localai.AssistantOperation.QUERY_COMPLETED_ORDERS to "delivery_read_query",
                        com.city16011.localai.AssistantOperation.QUERY_TODAY_ORDERS to "delivery_read_query",
                        com.city16011.localai.AssistantOperation.QUERY_ORDER_DETAILS to "delivery_read_query",
                        com.city16011.localai.AssistantOperation.QUERY_ACTIVE_ORDERS to "delivery_read_query",
                        com.city16011.localai.AssistantOperation.QUERY_CASH_STATS to "delivery_read_query",
                        com.city16011.localai.AssistantOperation.QUERY_TIRE_PRESSURE to "delivery_read_query",
                        com.city16011.localai.AssistantOperation.QUERY_PERIOD_REPORT to "delivery_read_query",
                        com.city16011.localai.AssistantOperation.SHOW_HOME to "app_navigation",
                        com.city16011.localai.AssistantOperation.SHOW_REPORT to "app_navigation",
                        com.city16011.localai.AssistantOperation.SHOW_COMPLETED to "app_navigation",
                        com.city16011.localai.AssistantOperation.SHOW_SETTINGS to "app_navigation",
                        com.city16011.localai.AssistantOperation.EXPAND_ACTIVE_ORDERS to "app_navigation",
                        com.city16011.localai.AssistantOperation.COLLAPSE_ACTIVE_ORDERS to "app_navigation",
                        com.city16011.localai.AssistantOperation.SHOW_DIAGNOSTIC_REPORT to "app_navigation",
                        com.city16011.localai.AssistantOperation.SHOW_FLOATING_BALL to "app_navigation",
                        com.city16011.localai.AssistantOperation.HIDE_FLOATING_BALL to "app_navigation",
                        com.city16011.localai.AssistantOperation.APP_TO_FOREGROUND to "app_navigation",
                        com.city16011.localai.AssistantOperation.RUN_SELF_DIAGNOSTIC to "app_home_controls",
                        com.city16011.localai.AssistantOperation.START_SCREENSHOT_MONITOR to "app_home_controls",
                        com.city16011.localai.AssistantOperation.RELOAD_LATEST_SCREENSHOT to "app_home_controls",
                        com.city16011.localai.AssistantOperation.SET_DELIVERY_MODE to "app_home_controls",
                        com.city16011.localai.AssistantOperation.SET_MANUAL_MODE to "app_home_controls",
                        com.city16011.localai.AssistantOperation.OPEN_SCREENSHOT_SWAP_MODE to "app_home_controls",
                        com.city16011.localai.AssistantOperation.OPEN_LAW_CONFIG_EDITOR to "app_settings_controls",
                        com.city16011.localai.AssistantOperation.OPEN_TIRE_PRESSURE_EDITOR to "app_settings_controls",
                        com.city16011.localai.AssistantOperation.OPEN_TOTAL_INCOME_EDITOR to "app_settings_controls",
                        com.city16011.localai.AssistantOperation.OPEN_BIWEEKLY_DRAWER to "app_settings_controls",
                        com.city16011.localai.AssistantOperation.OPEN_BIWEEKLY_SETTLEMENT_EDITOR to "app_settings_controls"
                    )
                    val unmappedOperations = expectedOperations.filter { (operation, skillId) ->
                        registry.matchForOperation(operation, APP_GRANTED_CAPABILITIES, APP_GRANTED_PERMISSIONS).skill?.id != skillId
                    }.keys
                    val restrictedOperationsUnavailable = listOf(
                        com.city16011.localai.AssistantOperation.APP_TO_BACKGROUND,
                        com.city16011.localai.AssistantOperation.DENY_ORDER_MUTATION,
                        com.city16011.localai.AssistantOperation.DENY_BACKUP_OPERATION,
                        com.city16011.localai.AssistantOperation.DENY_TIME_MUTATION
                    ).all { operation -> registry.matchForOperation(operation, APP_GRANTED_CAPABILITIES, APP_GRANTED_PERMISSIONS).skill == null }
                    val restrictedBackupUnavailable = registry.matchForText(
                        "幫我備份", APP_GRANTED_CAPABILITIES, APP_GRANTED_PERMISSIONS
                    ).skill == null
                    val passed = failed.isEmpty() && unmappedOperations.isEmpty() && restrictedOperationsUnavailable && restrictedBackupUnavailable
                    DiagnosticItem(
                        id = "local_ai_skill_registry",
                        status = if (passed) DiagnosticStatus.PASS else DiagnosticStatus.FAIL,
                        message = if (passed) "語音技能、能力與權限對應正常，限制操作未開放"
                            else "技能接線失敗：" + (failed + unmappedOperations.map { it.name }).joinToString("、"),
                        remediationHint = "檢查 SkillRegistry 觸發詞、能力與權限集合，避免技能重疊或越權。"
                    )
                },
                DiagnosticCheck {
                    val probeRuntime = AssistantRuntime(
                        engine = LocalAiEngine(maxContext = 2),
                        diagnostics = StartupDiagnostics(emptyList()),
                        capabilities = APP_GRANTED_CAPABILITIES,
                        skillRegistry = registry,
                        grantedPermissions = APP_GRANTED_PERMISSIONS
                    )
                    val ready = probeRuntime.start().coreReady
                    val navigation = if (ready) probeRuntime.handle(
                        AssistantRequest("看統計", "dispatch-diagnostic")
                    ) else null
                    val restricted = if (ready) probeRuntime.handle(
                        AssistantRequest("回到桌面", "dispatch-diagnostic")
                    ) else null
                    val casual = if (ready) probeRuntime.handle(
                        AssistantRequest("我今天先去跑幾個小時", "dispatch-diagnostic")
                    ) else null
                    val passed = ready &&
                        navigation?.let(probeRuntime::mayDispatch) == true &&
                        restricted?.let(probeRuntime::mayDispatch) == true &&
                        restricted?.decision?.nextStep == com.city16011.localai.NextStep.DECLINE &&
                        casual?.let(probeRuntime::mayDispatch) == false
                    probeRuntime.stop()
                    DiagnosticItem(
                        id = "local_ai_runtime_dispatch",
                        status = if (passed) DiagnosticStatus.PASS else DiagnosticStatus.FAIL,
                        message = if (passed) "Runtime 到 APP 的授權派送與拒絕路徑正常"
                            else "Runtime 派送關卡測試未通過",
                        remediationHint = "檢查技能提案、權限驗證與受限操作拒絕路徑。"
                    )
                }
            )
        ),
        capabilities = APP_GRANTED_CAPABILITIES,
        skillRegistry = registry,
        grantedPermissions = APP_GRANTED_PERMISSIONS,
        actionSafetyGate = ActionSafetyGate()
    )

    private var pendingCashToken: String? = null
    private var pendingCashTarget: String? = null

    fun start(): Boolean = runtime.start().coreReady

    /** True only while the runtime passed startup diagnostics and remains active. */
    fun isReady(): Boolean = runtime.isStarted()

    /** Re-run the core semantic, parser, routing and safety self-tests on demand. */
    fun runDiagnostics() = runtime.inspectDiagnostics()

    fun interpret(text: String) =
        runtime.handle(
            AssistantRequest(
                text = text,
                sessionId = sessionId,
                source = InputSource.SPEECH
            )
        )

    /** Only responses approved by the Runtime's exact skill/permission gate may reach APP dispatch. */
    fun mayDispatch(response: AssistantResponse): Boolean = runtime.mayDispatch(response)

    fun parseCashWriteRequest(text: String) = runtime.parseCashWriteRequest(text)

    fun parseOrderOrdinal(text: String): Int? = runtime.parseOrderOrdinal(text)

    fun parseCompletedOrderDetail(text: String) = runtime.parseCompletedOrderDetail(text)

    fun parseOrderDetailField(text: String) = runtime.parseOrderDetailField(text)

    fun parseCompletedDate(text: String, nowEpochMs: Long): String? = runtime.parseCompletedDate(text, nowEpochMs)

    fun observeOcrOrder(
        orderId: String,
        hasCashPayment: Boolean,
        cashCollected: Double,
        fare: Double,
        distanceKm: Double,
        ocrMinutes: Double?
    ): String? = runtime.observeOcrOrder(
        orderId, hasCashPayment, cashCollected, fare, distanceKm, ocrMinutes
    )

    fun rememberCompletedDate(date: String, nowEpochMs: Long) = runtime.rememberCompletedDate(date, nowEpochMs)

    fun resolveCompletedOrderFollowUp(text: String, nowEpochMs: Long) = runtime.resolveCompletedOrderFollowUp(text, nowEpochMs)

    fun parsePeriodReportQuery(text: String, nowEpochMs: Long) =
        runtime.parsePeriodReportQuery(text, nowEpochMs)

    fun isPeriodReportOpenRequest(text: String) =
        runtime.isPeriodReportOpenRequest(text)

    /** New core extracts report intent/date; APP host performs read-only data access. */
    fun parseReportQuery(text: String, nowEpochMs: Long): ParsedReportQuery? =
        runtime.parseReportQuery(text, nowEpochMs)

    fun prepareCashWrite(orderId: String, ordinal: Int, amount: Double, nowEpochMs: Long): Boolean {
        val target = cashTarget(orderId, ordinal, amount)
        val token = UUID.randomUUID().toString()
        val decision = runtime.prepareAction(
            skillId = "cash_write",
            exactTarget = target,
            confirmationToken = token,
            nowEpochMs = nowEpochMs
        )
        if (decision.status != AuthorizationStatus.NEEDS_CONFIRMATION) {
            pendingCashToken = null
            pendingCashTarget = null
            return false
        }
        pendingCashToken = token
        pendingCashTarget = target
        return true
    }

    fun confirmCashWrite(
        utterance: String,
        orderId: String,
        ordinal: Int,
        amount: Double,
        nowEpochMs: Long
    ): Boolean {
        val token = pendingCashToken
        val target = cashTarget(orderId, ordinal, amount)
        if (token == null || pendingCashTarget != target) {
            cancelPendingCashWrite()
            return false
        }
        val decision = runtime.confirmAction(
            utterance = utterance,
            confirmationToken = token,
            skillId = "cash_write",
            exactTarget = target,
            nowEpochMs = nowEpochMs
        )
        pendingCashToken = null
        pendingCashTarget = null
        return decision.status == AuthorizationStatus.ALLOWED
    }

    fun cancelPendingCashWrite() {
        runtime.cancelPendingAction()
        pendingCashToken = null
        pendingCashTarget = null
    }

    fun stop() {
        cancelPendingCashWrite()
        runtime.stop()
    }

    private fun cashTarget(orderId: String, ordinal: Int, amount: Double): String =
        "${orderId}|${ordinal}|${java.lang.Double.toString(amount)}"

    private companion object {
        // Existing user-approved scope: read app data, monitor available app data,
        // navigate app pages, and write cash only after exact-target confirmation.
        // Page-control, order-status mutation, and voice-backup grants are intentionally absent.
        val APP_GRANTED_CAPABILITIES = setOf(
            "offline-conversation",
            "delivery-read-query",
            "delivery-monitoring",
            "app-navigation",
            "cash-write"
        )
        val APP_GRANTED_PERMISSIONS = setOf(
            "app-data-read",
            "app-data-monitor",
            "app-page-navigation",
            "cash-write-confirmation"
        )
    }
}
