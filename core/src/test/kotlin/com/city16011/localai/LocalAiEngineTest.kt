package com.city16011.localai

import java.time.ZoneId
import java.time.ZonedDateTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LocalAiEngineTest {

    @Test
    fun operationSkillMappingRequiresItsDeclaredCapabilitiesAndPermissions() {
        val registry = SkillRegistry()
        val operation = AssistantOperation.QUERY_ACTIVE_ORDERS
        registry.register(
            SkillDescriptor(
                id = "delivery_read_query",
                version = 1,
                description = "查詢訂單資料",
                requiredCapabilities = setOf("delivery-read-query"),
                requiredPermissions = setOf("app-data-read"),
                operations = setOf(operation)
            )
        )

        assertEquals(
            "delivery_read_query",
            registry.matchForOperation(
                operation,
                setOf("delivery-read-query"),
                setOf("app-data-read")
            ).skill?.id
        )
        assertNull(
            registry.matchForOperation(
                operation,
                setOf("delivery-read-query"),
                emptySet()
            ).skill
        )
        assertNull(
            registry.matchForOperation(
                operation,
                emptySet(),
                setOf("app-data-read")
            ).skill
        )
    }


    @Test
    fun runtimeRequiresOperationSkillAndDeclinesRestrictedBackgroundAction() {
        val registry = SkillRegistry().apply {
            register(
                SkillDescriptor(
                    id = "app_navigation",
                    version = 1,
                    description = "APP 頁面導覽",
                    requiredCapabilities = setOf("app-navigation"),
                    requiredPermissions = setOf("app-page-navigation"),
                    operations = setOf(AssistantOperation.SHOW_REPORT, AssistantOperation.QUERY_PERIOD_REPORT)
                )
            )
        }
        val runtime = AssistantRuntime(
            engine = LocalAiEngine(),
            diagnostics = StartupDiagnostics(emptyList()),
            capabilities = setOf("app-navigation"),
            skillRegistry = registry,
            grantedPermissions = setOf("app-page-navigation")
        )
        runtime.start()

        val allowed = runtime.handle(AssistantRequest("看統計", "test-session"))
        assertEquals(AssistantOperation.SHOW_REPORT, allowed.operation)
        assertEquals(NextStep.PROPOSE_SKILL, allowed.decision.nextStep)
        assertEquals("app_navigation", allowed.proposedSkillId)

        val unmapped = runtime.handle(AssistantRequest("看完成頁", "test-session"))
        assertEquals(AssistantOperation.SHOW_COMPLETED, unmapped.operation)
        assertEquals(NextStep.ASK_CLARIFICATION, unmapped.decision.nextStep)

        val datedQuery = runtime.handle(AssistantRequest("昨天收入", "test-session"))
        assertEquals(AssistantOperation.QUERY_PERIOD_REPORT, datedQuery.operation)
        assertEquals(NextStep.PROPOSE_SKILL, datedQuery.decision.nextStep)

        val datedFollowUp = runtime.handle(AssistantRequest("那現金", "test-session"))
        assertEquals(AssistantOperation.QUERY_PERIOD_REPORT, datedFollowUp.operation)
        assertEquals(NextStep.PROPOSE_SKILL, datedFollowUp.decision.nextStep)

        runtime.handle(AssistantRequest("本週收入", "test-session"))
        assertEquals(ReportPeriod.THIS_WEEK, runtime.parsePeriodReportQuery("本週收入")?.period)
        runtime.handle(AssistantRequest("那現金", "test-session"))
        val periodFollowUp = runtime.parsePeriodReportQuery("那現金")
        assertEquals(ReportPeriod.THIS_WEEK, periodFollowUp?.period)
        assertEquals(ReportMetric.CASH, periodFollowUp?.metric)

        val denied = runtime.handle(AssistantRequest("回到桌面", "test-session"))
        assertEquals(AssistantOperation.APP_TO_BACKGROUND, denied.operation)
        assertEquals(NextStep.DECLINE, denied.decision.nextStep)
        runtime.stop()
    }


    @Test
    fun recognizesNaturalHomeAndBiweeklyUiActions() {
        val engine = LocalAiEngine()
        assertEquals(AssistantOperation.EXPAND_ACTIVE_ORDERS, engine.process("展開進行中訂單").operation)
        assertEquals(AssistantOperation.COLLAPSE_ACTIVE_ORDERS, engine.process("收起進行中訂單").operation)
        assertEquals(AssistantOperation.OPEN_BIWEEKLY_SETTLEMENT_EDITOR, engine.process("新增雙週結算").operation)
        assertEquals(AssistantOperation.SET_MANUAL_MODE, engine.process("手動開單").operation)
        assertEquals(AssistantOperation.SET_MANUAL_MODE, engine.process("新增手動訂單").operation)
    }

    @Test
    fun recognizesStatsPageNavigationPhrases() {
        val engine = LocalAiEngine()
        listOf("看統計", "打開統計頁", "我要看統計頁", "進入統計頁").forEach { phrase ->
            assertEquals(AssistantOperation.SHOW_REPORT, engine.process(phrase).operation)
        }
    }

    @Test
    fun opensCompletedPageForDirectAndPoliteOpenRequests() {
        val phrases = listOf(
            "完成頁",
            "打開完成頁",
            "幫我打開完成頁",
            "開啟完成頁",
            "幫我開啟完成頁",
            "進入完成頁",
            "打開完成單頁",
            "完成紀錄頁"
        )
        phrases.forEach { phrase ->
            val result = LocalAiEngine().process(phrase)
            assertEquals(AssistantOperation.SHOW_COMPLETED, result.operation, phrase)
            assertEquals(Intent.COMMAND, result.intent, phrase)
        }
    }

    @Test
    fun recognizesNaturalVoiceCommandsToSendAppToBackground() {
        val engine = LocalAiEngine()
        listOf(
            "回到桌面",
            "回手機主畫面",
            "把外送助手退到背景",
            "最小化外送助手"
        ).forEach { phrase ->
            assertEquals(AssistantOperation.APP_TO_BACKGROUND, engine.process(phrase).operation, phrase)
        }
        assertEquals(
            AssistantOperation.APP_TO_FOREGROUND,
            engine.process("打開外送助手").operation
        )
    }

    @Test
    fun routesExistingHomeScreenshotAndModeControls() {
        val engine = LocalAiEngine()
        assertEquals(AssistantOperation.START_SCREENSHOT_MONITOR, engine.process("開始監聽截圖").operation)
        assertEquals(AssistantOperation.START_SCREENSHOT_MONITOR, engine.process("監聽新截圖").operation)
        assertEquals(AssistantOperation.RELOAD_LATEST_SCREENSHOT, engine.process("重新讀取截圖").operation)
        assertEquals(AssistantOperation.SET_DELIVERY_MODE, engine.process("切到外送模式").operation)
        listOf(
            "切換手動模式",
            "打開手動",
            "幫我打開手動",
            "開手動",
            "幫我開手動",
            "打開手動模式",
            "開啟手動模式",
            "手動開單"
        ).forEach { phrase ->
            assertEquals(AssistantOperation.SET_MANUAL_MODE, engine.process(phrase).operation, phrase)
        }
        assertEquals(AssistantOperation.OPEN_LAW_CONFIG_EDITOR, engine.process("設定專法參數").operation)
        assertEquals(AssistantOperation.OPEN_TIRE_PRESSURE_EDITOR, engine.process("設定前後輪胎壓").operation)
        assertEquals(AssistantOperation.OPEN_TOTAL_INCOME_EDITOR, engine.process("修改總收入").operation)
        assertEquals(AssistantOperation.OPEN_BIWEEKLY_DRAWER, engine.process("查看雙週結算").operation)
        assertEquals(AssistantOperation.OPEN_SCREENSHOT_SWAP_MODE, engine.process("互換夾疊截圖").operation)
        assertNull(engine.process("不要切換手動模式").operation)
    }


    @Test
    fun explicitlyDeniesOrderDeletionAndBackupControlsWithoutMisreadingNegation() {
        val engine = LocalAiEngine()
        listOf("取消訂單第1筆", "刪除第2筆訂單", "移除這筆訂單").forEach { phrase ->
            assertEquals(AssistantOperation.DENY_ORDER_MUTATION, engine.process(phrase).operation, phrase)
        }
        assertEquals(AssistantOperation.QUERY_COMPLETED_ORDERS, engine.process("查完成訂單").operation)
        assertEquals(AssistantOperation.DENY_BACKUP_OPERATION, engine.process("把自動備份關掉").operation)
        assertEquals(AssistantOperation.DENY_TIME_MUTATION, engine.process("修改訂單時間").operation)
        assertNull(engine.process("不要取消訂單").operation)
        assertNull(engine.process("我平常會備份資料").operation)
    }

    @Test
    fun recognizesExplicitWholeAppSelfDiagnosticRequest() {
        val engine = LocalAiEngine()
        val spokenSelfCheck = engine.process("助手自檢")
        assertEquals(Intent.COMMAND, spokenSelfCheck.intent)
        assertEquals(AssistantOperation.RUN_SELF_DIAGNOSTIC, spokenSelfCheck.operation)
        val allFeaturesCheck = engine.process("檢查全部功能")
        assertEquals(Intent.COMMAND, allFeaturesCheck.intent)
        assertEquals(AssistantOperation.RUN_SELF_DIAGNOSTIC, allFeaturesCheck.operation)
        val showReport = engine.process("查看自檢結果")
        assertEquals(Intent.COMMAND, showReport.intent)
        assertEquals(AssistantOperation.SHOW_DIAGNOSTIC_REPORT, showReport.operation)
        assertNull(engine.process("我今天先去跑幾個小時").operation)
    }

    @Test
    fun routesTodayOrdersWithoutMisreadingCasualStatements() {
        val engine = LocalAiEngine()
        assertEquals(
            AssistantOperation.QUERY_TODAY_ORDERS,
            engine.process("看今天所有訂單").operation
        )
        assertEquals(
            AssistantOperation.QUERY_ORDER_DETAILS,
            engine.process("看每一筆訂單的明細").operation
        )
        val activeOrders = engine.process("查看目前進行中訂單")
        assertEquals(Intent.COMMAND, activeOrders.intent)
        assertEquals(AssistantOperation.QUERY_ACTIVE_ORDERS, activeOrders.operation)
        val casual = engine.process("我今天先去跑幾個小時")
        assertEquals(Intent.CHAT, casual.intent)
        assertNull(casual.operation)
    }

    @Test
    fun orderDetailsSupportSpecificFieldsAndContextualFollowUps() {
        val engine = LocalAiEngine()
        assertEquals(AssistantOperation.QUERY_ORDER_DETAILS, engine.process("看第2筆訂單金額").operation)
        assertEquals(AssistantOperation.QUERY_ORDER_DETAILS, engine.process("看第2筆金額").operation)
        assertEquals(AssistantOperation.QUERY_ORDER_DETAILS, engine.process("那公里").operation)
        assertEquals(AssistantOperation.QUERY_ORDER_DETAILS, engine.process("看每筆訂單的現金").operation)
        assertEquals(AssistantOperation.QUERY_TODAY_ORDERS, engine.process("看今天所有訂單").operation)

        assertEquals(OrderDetailField.FARE, engine.parseOrderDetailField("第2筆金額"))
        assertEquals(OrderDetailField.DISTANCE, engine.parseOrderDetailField("每筆訂單公里"))
        assertEquals(OrderDetailField.START_TIME, engine.parseOrderDetailField("接單時間"))
        assertEquals(OrderDetailField.DELIVERED_TIME, engine.parseOrderDetailField("送達時間"))
        assertEquals(OrderDetailField.MINUTES, engine.parseOrderDetailField("那分鐘"))
        assertEquals(OrderDetailField.CASH, engine.parseOrderDetailField("訂單現金"))
        assertEquals(OrderDetailField.BONUS, engine.parseOrderDetailField("這筆加成"))
        assertEquals(OrderDetailField.LAW_DIFF, engine.parseOrderDetailField("專法差額"))
        assertNull(engine.parseOrderDetailField("看每一筆訂單的明細"))
    }

    @Test
    fun routesCashAndPeriodQueriesSeparatelyFromCashWrites() {
        val engine = LocalAiEngine()
        val todayCash = engine.process("今天現金收入多少？")
        assertEquals(Intent.COMMAND, todayCash.intent)
        assertEquals(AssistantOperation.QUERY_CASH_STATS, todayCash.operation)
        val weeklyCash = engine.process("本週現金收入")
        assertEquals(Intent.COMMAND, weeklyCash.intent)
        assertEquals(AssistantOperation.QUERY_PERIOD_REPORT, weeklyCash.operation)
        assertEquals(
            AssistantOperation.PREPARE_CASH_WRITE,
            engine.process("填第2筆現金300").operation
        )
        val details = engine.parseCashWriteRequest("填第2筆現金300")
        assertEquals(2, details.ordinal)
        assertEquals(300.0, details.amount)
        assertNull(engine.parseCashWriteRequest("今天現金收入多少？").amount)
    }


    @Test
    fun shortRelativeDateMetricsAreQueriesButCasualStatementsStayChat() {
        val engine = LocalAiEngine()
        assertEquals(Intent.QUESTION, engine.process("昨天收入").intent)
        assertEquals(Intent.QUESTION, engine.process("前天工時").intent)
        assertEquals(Intent.CHAT, engine.process("我昨天收入不錯").intent)
        assertEquals(Intent.FOLLOW_UP, engine.process("那現金").intent)
    }


    @Test
    fun routesNaturalTaiwaneseStatsAndOrderDetailRequests() {
        val engine = LocalAiEngine()
        val expected = mapOf(
            "我要看今天的收入" to AssistantOperation.QUERY_PERIOD_REPORT,
            "看本週完成幾單" to AssistantOperation.QUERY_PERIOD_REPORT,
            "看上週現金收入" to AssistantOperation.QUERY_PERIOD_REPORT,
            "看本週工時" to AssistantOperation.QUERY_PERIOD_REPORT,
            "看每一筆訂單的明細" to AssistantOperation.QUERY_ORDER_DETAILS
        )
        expected.forEach { (phrase, operation) ->
            assertEquals(operation, engine.process(phrase).operation, phrase)
        }
        assertEquals(Intent.CHAT, engine.process("我今天先去跑幾個小時").intent)
    }

    @Test
    fun understandsTaiwanWeekAndMonthPhrasesAndReportMetrics() {
        val engine = LocalAiEngine()
        assertEquals(ReportPeriod.LAST_WEEK, engine.parseReportPeriod("上個禮拜平均每公里"))
        assertEquals(ReportPeriod.LAST_MONTH, engine.parseReportPeriod("上個月收入"))
        assertEquals(ReportPeriod.THIS_WEEK, engine.parseReportPeriod("這禮拜完成幾單"))
        assertEquals(ReportPeriod.BIWEEK, engine.parseReportPeriod("雙週現金收入"))
        val parser = ReportQueryParser()
        assertEquals(ReportMetric.RATE_PER_KM, parser.parseMetric("本週平均每公里"))
        assertEquals(ReportMetric.CASH, parser.parseMetric("本週現金收入"))
        assertEquals(ReportMetric.DISTANCE, parser.parseMetric("本週總公里"))
        assertEquals(ReportMetric.WORK_DURATION, parser.parseMetric("本週接單總時間"))
        assertEquals(ReportMetric.ORDER_COUNT, parser.parseMetric("本週完成訂單數"))
    }


    @Test
    fun routesWeekMonthLastWeekAndTodayReportOpeningPhrases() {
        val engine = LocalAiEngine()
        val expected = AssistantOperation.QUERY_PERIOD_REPORT
        listOf(
            "打開本週",
            "幫我打開本週",
            "幫我打開上週",
            "開本周統計",
            "打開本月",
            "開上個禮拜報表",
            "打開今日",
            "開今天統計",
            "切換到上週",
            "幫我切到上週",
            "跳到本週",
            "切本週",
            "換成上個月"
        ).forEach { phrase ->
            assertEquals(expected, engine.process(phrase).operation, phrase)
            assertEquals(true, engine.isPeriodReportOpenRequest(phrase), phrase)
        }
        assertEquals(null, engine.process("看上週").operation)
        assertEquals(ReportPeriod.THIS_WEEK, engine.parseReportPeriod("打開本週"))
        assertEquals(ReportPeriod.THIS_MONTH, engine.parseReportPeriod("打開本月"))
        assertEquals(ReportPeriod.LAST_WEEK, engine.parseReportPeriod("幫我打開上週"))
        assertEquals(ReportPeriod.TODAY, engine.parseReportPeriod("打開今日"))
        assertEquals(ReportPeriod.TODAY, engine.parseReportPeriod("今天統計"))
        assertEquals(ReportPeriod.LAST_WEEK, engine.parseReportPeriod("切換到上週"))
        assertEquals(ReportPeriod.THIS_WEEK, engine.parseReportPeriod("切本週"))
        assertEquals(ReportPeriod.LAST_MONTH, engine.parseReportPeriod("換成上個月"))
    }

    @Test
    fun metricOnlyParsingDoesNotOverwritePreviousDateContext() {
        val parser = ReportQueryParser()
        val now = ZonedDateTime.of(2027, 1, 2, 12, 0, 0, 0, ZoneId.of("Asia/Taipei"))
            .toInstant().toEpochMilli()
        assertEquals("2027-01-01", parser.parse("昨天收入", now)?.date?.toString())
        parser.parseMetric("本週現金收入")
        assertEquals("2027-01-01", parser.parse("那現金", now)?.date?.toString())
    }

    @Test
    fun completedOrderDateUsesUberFourAmBoundary() {
        val engine = LocalAiEngine()
        val zone = ZoneId.of("Asia/Taipei")
        val beforeBoundary = ZonedDateTime.of(2027, 1, 2, 3, 59, 0, 0, zone).toInstant().toEpochMilli()
        val atBoundary = ZonedDateTime.of(2027, 1, 2, 4, 0, 0, 0, zone).toInstant().toEpochMilli()
        assertEquals("2027-01-01", engine.parseCompletedDate("今天完成單", beforeBoundary))
        assertEquals("2027-01-02", engine.parseCompletedDate("今天完成單", atBoundary))
        assertEquals("2026-12-31", engine.parseCompletedDate("前天完成單", atBoundary))
        assertEquals("2026-12-30", engine.parseCompletedDate("大前天完成單", atBoundary))
    }

    @Test
    fun restrictedVoiceMutationsAreDeniedButTirePressureQueryIsAvailable() {
        val engine = LocalAiEngine()
        assertEquals(
            AssistantOperation.DENY_ORDER_MUTATION,
            engine.process("標記完成第1筆訂單").operation
        )
        assertEquals(
            AssistantOperation.DENY_BACKUP_OPERATION,
            engine.process("幫我備份").operation
        )
        assertEquals(
            AssistantOperation.DENY_BACKUP_OPERATION,
            engine.process("選擇備份 ZIP 檔案還原").operation
        )
        assertEquals(
            AssistantOperation.DENY_BACKUP_OPERATION,
            engine.process("關閉自動備份").operation
        )
        val casualBackupMention = engine.process("我昨天已經備份好了")
        assertEquals(Intent.CHAT, casualBackupMention.intent)
        assertNull(casualBackupMention.operation)
        assertEquals(
            AssistantOperation.DENY_TIME_MUTATION,
            engine.process("重設接單時間").operation
        )
        assertEquals(
            AssistantOperation.QUERY_TIRE_PRESSURE,
            engine.process("查胎壓").operation
        )
        assertTrue(engine.process("你好").intent == Intent.GREETING)
    }
    @Test
    fun runtimeFlagsInvalidOcrNumbersAndDeduplicatesPerOrder() {
        val runtime = AssistantRuntime(
            engine = LocalAiEngine(),
            diagnostics = StartupDiagnostics(emptyList())
        )
        assertTrue(runtime.start().coreReady)

        val first = runtime.observeOcrOrder(
            orderId = "order-ocr-1",
            hasCashPayment = true,
            cashCollected = 0.0,
            fare = Double.NaN,
            distanceKm = 0.0,
            ocrMinutes = Double.POSITIVE_INFINITY
        )
        assertTrue(first.orEmpty().contains("現金單"))
        assertTrue(first.orEmpty().contains("辨識異常或不完整"))
        assertNull(
            runtime.observeOcrOrder(
                orderId = "order-ocr-1",
                hasCashPayment = true,
                cashCollected = 0.0,
                fare = 0.0,
                distanceKm = 0.0,
                ocrMinutes = null
            )
        )
        runtime.stop()
    }

    @Test
    fun runtimeDoesNotWarnForValidOcrOrder() {
        val runtime = AssistantRuntime(
            engine = LocalAiEngine(),
            diagnostics = StartupDiagnostics(emptyList())
        )
        runtime.start()
        assertNull(
            runtime.observeOcrOrder(
                orderId = "order-ocr-valid",
                hasCashPayment = false,
                cashCollected = 0.0,
                fare = 85.0,
                distanceKm = 4.2,
                ocrMinutes = 18.0
            )
        )
        runtime.stop()
    }

    @Test
    fun colloquialNegationAndJokesNeverBecomeAppActions() {
        val engine = LocalAiEngine()
        val refused = engine.process("不要打開統計")
        assertEquals(Intent.NEGATION, refused.intent)
        assertNull(refused.operation)

        val joke = engine.process("你又在搞什麼啦")
        assertEquals(Intent.JOKE, joke.intent)
        assertNull(joke.operation)

        val casual = engine.process("我今天先去跑幾個小時")
        assertEquals(Intent.CHAT, casual.intent)
        assertNull(casual.operation)
    }

    @Test
    fun shortFollowUpIsConversationNotAnUnrelatedCommand() {
        val engine = LocalAiEngine()
        assertEquals(Intent.FOLLOW_UP, engine.process("那個打開").intent)
        assertNull(engine.process("那個打開").operation)
    }

    @Test
    fun runtimeWarnsWhenOcrDurationIsMissing() {
        val runtime = AssistantRuntime(
            engine = LocalAiEngine(),
            diagnostics = StartupDiagnostics(emptyList())
        )
        runtime.start()
        val warning = runtime.observeOcrOrder(
            orderId = "order-ocr-missing-minutes",
            hasCashPayment = false,
            cashCollected = 0.0,
            fare = 85.0,
            distanceKm = 4.2,
            ocrMinutes = null
        )
        assertTrue(warning.orEmpty().contains("辨識異常或不完整"))
        runtime.stop()
    }

}
