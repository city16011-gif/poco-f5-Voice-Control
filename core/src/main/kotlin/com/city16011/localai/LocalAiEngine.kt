package com.city16011.localai

import java.util.ArrayDeque

enum class Intent {
    GREETING,
    CHAT,
    QUESTION,
    COMMAND,
    COMPLAINT,
    JOKE,
    CONFIRMATION,
    NEGATION,
    FOLLOW_UP,
    UNKNOWN
}

data class AiReply(
    val intent: Intent,
    val reply: String,
    val confidence: Float,
    val operation: AssistantOperation? = null
)

/**
 * A small, offline conversational intent engine.
 *
 * It classifies text only. It never executes app actions or treats a
 * conversational confirmation as authorization for a sensitive operation.
 */
class LocalAiEngine(
    private val maxContext: Int = 6
) {
    private val context = ArrayDeque<String>()

    init {
        require(maxContext > 0) { "maxContext must be greater than zero" }
    }

    fun process(input: String): AiReply {
        val text = input.trim()
        if (text.isEmpty()) {
            return AiReply(Intent.UNKNOWN, "你剛剛沒有說話，再說一次？", 0.0f)
        }

        val previous = context.peekLast()
        val hasQuestionPunctuation = text.endsWith("?") || text.endsWith("？")
        val intent = classify(normalize(text), hasQuestionPunctuation)
        remember(text)

        return AiReply(
            intent = intent,
            reply = respond(intent, previous, text),
            confidence = confidence(intent),
            operation = resolveOperation(normalize(text))
        )
    }

    /** Parse cash-write details in the core; the host only resolves the ordinal to an APP order. */
    fun parseCashWriteRequest(input: String): ParsedCashWriteRequest {
        val normalized = input.replace(" ", "").replace("　", "")
        val hasQuestionPunctuation = input.trim().endsWith("?") || input.trim().endsWith("？")
        if (!isCashWriteRequest(normalize(input), hasQuestionPunctuation)) {
            return ParsedCashWriteRequest(null, null)
        }
        val ordinal = parseOrderOrdinal(normalized)
        val amountText = normalized
            .replace(Regex("""(?:[0-9]{4}[年/-])?[0-9]{1,2}[月/-][0-9]{1,2}(?:日|號|号)?"""), "")
            .replace(Regex("""第[一二兩三四五六七八九十0-9]+筆"""), "")
        val numeric = Regex("""(?<!\d)\d{1,6}(?:\.\d{1,2})?(?!\d)""").find(amountText)?.value
        val amount = numeric?.toDoubleOrNull() ?: run {
            val chinese = Regex("""[零〇一二兩三四五六七八九十百千萬万]+""").find(amountText)?.value
            chinese?.let { parseChineseNumber(it)?.toDouble() }
        }
        return ParsedCashWriteRequest(ordinal, amount)
    }

    /** Parse completed-order date references using Taiwan's 04:00 delivery-day boundary. */
    fun parseCompletedDate(input: String, nowEpochMs: Long): String? {
        val zone = java.time.ZoneId.of("Asia/Taipei")
        val uberToday = java.time.Instant.ofEpochMilli(nowEpochMs - 4L * 60L * 60L * 1000L)
            .atZone(zone).toLocalDate()
        val normalized = normalize(input)
        if (normalized.contains("今天") || normalized.contains("今日")) return uberToday.toString()
        if (normalized.contains("大前天")) return uberToday.minusDays(3).toString()
        if (normalized.contains("前天")) return uberToday.minusDays(2).toString()
        if (normalized.contains("昨天") || normalized.contains("昨日")) return uberToday.minusDays(1).toString()
        val match = Regex("""(?:(\d{4})[年/-])?(\d{1,2})[月/-](\d{1,2})(?:日|號|号)?""").find(normalized)
            ?: return null
        val yearText = match.groupValues[1]
        val month = match.groupValues[2].toIntOrNull() ?: return null
        val day = match.groupValues[3].toIntOrNull() ?: return null
        if (month !in 1..12 || day !in 1..31) return null
        var date = runCatching {
            java.time.LocalDate.of(yearText.toIntOrNull() ?: uberToday.year, month, day)
        }.getOrNull() ?: return null
        if (yearText.isBlank() && date.isAfter(uberToday)) date = date.minusYears(1)
        return date.toString()
    }

    fun parseCompletedOrderDetail(input: String): CompletedOrderDetail =
        if (normalize(input).contains("差額") || normalize(input).contains("專法")) {
            CompletedOrderDetail.LAW_DIFF
        } else {
            CompletedOrderDetail.FULL
        }

    /** Resolve a single order field so the host can read only the requested value. */
    fun parseOrderDetailField(input: String): OrderDetailField? {
        val value = normalize(input)
        return when {
            listOf("完整明細", "全部明細", "完整資料", "全部資料", "詳細資料").any(value::contains) ->
                OrderDetailField.FULL
            listOf("專法差額", "補差額", "差額", "專法").any(value::contains) ->
                OrderDetailField.LAW_DIFF
            listOf("現金", "現金收款", "現金已收").any(value::contains) ->
                OrderDetailField.CASH
            listOf("加成", "獎勵", "小費", "bonus").any(value::contains) ->
                OrderDetailField.BONUS
            listOf("公里", "里程", "距離").any(value::contains) ->
                OrderDetailField.DISTANCE
            listOf("送達時間", "完成時間").any(value::contains) ->
                OrderDetailField.DELIVERED_TIME
            listOf("接單時間", "開始時間").any(value::contains) ->
                OrderDetailField.START_TIME
            listOf("分鐘", "工時", "服務時間", "耗時", "時間").any(value::contains) ->
                OrderDetailField.MINUTES
            listOf("日期", "哪一天").any(value::contains) ->
                OrderDetailField.DATE
            listOf("店家", "店名", "餐廳").any(value::contains) ->
                OrderDetailField.STORE
            listOf("付款方式", "支付方式").any(value::contains) ->
                OrderDetailField.PAYMENT
            listOf("狀態", "進行中", "已完成").any(value::contains) ->
                OrderDetailField.STATUS
            listOf("實收", "淨收入", "淨額").any(value::contains) ->
                OrderDetailField.NET_INCOME
            listOf("金額", "車資", "報酬", "多少錢").any(value::contains) ->
                OrderDetailField.FARE
            else -> null
        }
    }

    fun parseOrderOrdinal(input: String): Int? {
        val raw = Regex("""第([一二兩三四五六七八九十\d]+)筆""").find(input)?.groupValues?.getOrNull(1)
            ?: return null
        return raw.toIntOrNull() ?: parseChineseNumber(raw)?.toInt()
    }

    private fun parseChineseNumber(value: String): Long? {
        val digits = mapOf('零' to 0L, '〇' to 0L, '一' to 1L, '二' to 2L, '兩' to 2L, '三' to 3L, '四' to 4L, '五' to 5L, '六' to 6L, '七' to 7L, '八' to 8L, '九' to 9L)
        if (value.isBlank()) return null
        if (value.all { it in digits }) return value.fold(0L) { acc, ch -> acc * 10L + (digits[ch] ?: 0L) }
        var total = 0L
        var section = 0L
        var number = 0L
        for (ch in value) {
            val digit = digits[ch]
            if (digit != null) number = digit
            else {
                val unit = when (ch) { '十' -> 10L; '百' -> 100L; '千' -> 1000L; '萬', '万' -> 10000L; else -> return null }
                if (unit == 10000L) {
                    section = (section + number) * unit
                    total += section
                    section = 0L
                    number = 0L
                } else {
                    section += (if (number == 0L) 1L else number) * unit
                    number = 0L
                }
            }
        }
        return total + section + number
    }

    fun recentContext(): List<String> = context.toList()

    fun clearSession() {
        context.clear()
    }

    private fun remember(text: String) {
        context.addLast(text)
        while (context.size > maxContext) context.removeFirst()
    }

    private fun normalize(text: String): String =
        text.lowercase()
            .replace("　", "")
            .replace(Regex("[\\s，。！、,.!；;：:「」『』（）()～~…]+"), "")

    private fun classify(value: String, hasQuestionPunctuation: Boolean): Intent {
        if (value.isEmpty()) return Intent.UNKNOWN

        // Treat a refusal as a refusal only when it leads the utterance (or is the whole reply).
        // This avoids misreading questions such as "這個是不是可以用？" as a refusal.
        if (value == "不是" || NEGATION_PREFIXES.any { phrase -> value == phrase || value.startsWith(phrase) }) {
            return Intent.NEGATION
        }
        if (GREETING_WORDS.any { phrase -> value == normalize(phrase) }) return Intent.GREETING

        // Short follow-ups depend on the previous turn, so recognize them before generic questions.
        if (FOLLOW_UP_PHRASES.any { phrase -> value.contains(phrase) } || isReportMetricFollowUp(value)) {
            return Intent.FOLLOW_UP
        }

        // Explicit app-navigation and floating-ball requests are commands, even when
        // phrased naturally or softened as a polite question.
        val commandText = value.removePrefix("助手").removePrefix("請")
        if (NEGATION_PREFIXES.any(commandText::startsWith)) return Intent.NEGATION
        val isPoliteActionRequest = POLITE_ACTION_PREFIXES.any(value::startsWith) &&
            resolveOperation(value) != null
        val isAppOperationRequest = resolveOperation(value) != null
        if (isCashWriteRequest(value, hasQuestionPunctuation) ||
            isPoliteActionRequest ||
            isAppOperationRequest ||
            isActiveOrdersQuery(commandText) ||
            (!hasQuestionPunctuation && !value.endsWith("嗎") &&
                APP_OPERATION_REQUESTS.any { phrase -> commandText.startsWith(phrase) })
        ) {
            return Intent.COMMAND
        }

        // A direct, recognizable tease aimed at the assistant is conversational,
        // even if the sentence ends with a common question word such as "什麼".
        if (value.startsWith("你") &&
            ASSISTANT_TEASING_PHRASES.any { phrase -> value.contains(phrase) }
        ) return Intent.JOKE

        // Questions remain questions; explicit requests take priority over emotional wording.
        if (hasQuestionPunctuation ||
            value.endsWith("嗎") ||
            QUESTION_WORDS.any { phrase -> value.contains(phrase) } ||
            isDatedReportQuery(commandText)
        ) {
            return Intent.QUESTION
        }
        val commandCandidate = value.removePrefix("哈哈")
        if (COMMAND_PREFIXES.any { phrase -> commandCandidate.startsWith(phrase) }) return Intent.COMMAND

        if (COMPLAINT_WORDS.any { phrase -> value.contains(phrase) }) return Intent.COMPLAINT
        if (JOKE_WORDS.any { phrase -> value.contains(phrase) }) return Intent.JOKE
        if (matchesWhole(value, CONFIRMATION_PHRASES)) return Intent.CONFIRMATION

        // Ordinary statements, including longer ones, are conversation rather than errors.
        return Intent.CHAT
    }

    /** Short metric references inherit the active report period from the runtime conversation. */
    private fun isReportMetricFollowUp(value: String): Boolean {
        if (!value.startsWith("那") || value.length > 10) return false
        return listOf(
            "收入", "現金", "加成", "獎勵", "小費", "幾單", "幾筆",
            "公里", "里程", "工時", "接單時間", "差額", "專法", "每公里", "時薪", "報表"
        ).any(value::contains)
    }

    /** Short date+metric utterances such as「昨天收入」are read queries, not casual chat. */
    private fun isDatedReportQuery(value: String): Boolean {
        val hasDate = listOf("今天", "今日", "昨天", "昨日", "前天", "大前天").any(value::contains)
        val hasMetric = listOf(
            "收入", "賺", "現金", "加成", "獎勵", "小費", "幾單", "幾筆",
            "公里", "里程", "工時", "接單時間", "差額", "專法", "每公里", "時薪", "報表", "統計"
        ).any(value::contains)
        val queryLead = listOf("今天", "今日", "昨天", "昨日", "前天", "大前天", "看", "查", "問", "那").any(value::startsWith)
        val conversationalTail = listOf("不錯", "還不錯", "很好", "很少", "很多", "不多", "蠻好", "還好", "不太好").any(value::contains)
        return hasDate && hasMetric && queryLead && !conversationalTail
    }

    private fun matchesWhole(value: String, phrases: List<String>): Boolean =
        phrases.any { phrase -> value == normalize(phrase) }

    private fun respond(intent: Intent, previous: String?, current: String): String =
        when (intent) {
            Intent.GREETING -> "在啊，怎麼啦？"
            Intent.CHAT -> respondToChat(current, previous)
            Intent.QUESTION -> "你問，我跟你一起看。"
            Intent.COMMAND -> "好，我先確認你要做的事。"
            Intent.COMPLAINT -> if (isDirectedAtAssistant(current)) {
                "被你吐槽到了，我先檢討一下。你說，我把事情弄簡單。"
            } else {
                "聽起來真的很煩，怎麼回事？"
            }
            Intent.JOKE -> if (isDirectedAtAssistant(current)) {
                "哈哈，被你抓到了。我剛剛想太複雜，這次直接照你的方向來。"
            } else {
                "哈哈，你很會講。"
            }
            Intent.CONFIRMATION -> "好，我知道你的意思了。"
            Intent.NEGATION -> "好，先不做。"
            Intent.FOLLOW_UP -> followUpReply(current, previous)
            Intent.UNKNOWN -> "我還沒聽懂，你換個方式跟我說說。"
        }

    private fun respondToChat(text: String, previous: String?): String =
        when {
            RETURN_FROM_ACTIVITY_PHRASES.any { text.contains(it) } && hasRecentActivityContext() ->
                "回來啦，辛苦了。今天跑得還順嗎？"
            previous != null && (text.contains("對啊") || text.contains("就是") || text.contains("真的")) ->
                "嗯，我有接到你剛剛說的「${shortContext(previous)}」。你繼續，我聽著。"
            text.contains("累") || text.contains("好忙") || text.contains("快瘋") || text.contains("忙到") ->
                "辛苦了，先喘口氣啦。今天是單多，還是一路都不順？"
            text.contains("煩") || text.contains("心情不好") || text.contains("很悶") ->
                "聽起來今天不太順。要不要跟我說說，卡在哪裡？"
            text.contains("成功") || text.contains("弄好了") || text.contains("終於好了") ->
                "漂亮，這次總算搞定了！"
            text.contains("賺到") || text.contains("今天不錯") || text.contains("跑得順") ->
                "這樣就舒服了，今天有順順跑起來。"
            text.contains("下雨") || text.contains("塞車") ->
                "這種天氣跑單真的比較辛苦，慢慢來，安全比趕那一單重要。"
            text.contains("謝謝") || text.contains("感謝") ->
                "不客氣啦，有需要就叫我。"
            text.contains("吃飯") || text.contains("吃飽") ->
                "先顧好肚子啦，吃飽再繼續。"
            CASUAL_ACTIVITY_PHRASES.any { text.contains(it) } ->
                "好啊，你先忙，路上注意安全，晚點再接著聊。"
            RETURN_FROM_ACTIVITY_PHRASES.any { text.contains(it) } ->
                "回來啦，剛忙完喔？"
            text.contains("還不錯") || text.contains("蠻順") || text.contains("滿順") ->
                "那不錯耶，今天有順順跑就好。"
            text.contains("哈哈") || text.contains("笑死") ->
                "哈哈，你這句有戳到我。"
            else -> "喔，原來是這樣。後來呢？"
        }

    private fun followUpReply(current: String, previous: String?): String {
        val recent = context.toList().dropLast(1).asReversed().take(3)
        val hasOrderContext = recent.any {
            it.contains("訂單") || it.contains("金額") || it.contains("多少錢")
        }
        val normalized = normalize(current)
        val isShortNavigationReference = SHORT_NAVIGATION_REFERENCES.any(normalized::contains)
        val recentTargets = recent.mapNotNull(::resolveOperation).distinct()
        return when {
            isShortNavigationReference && recentTargets.size == 1 ->
                "你是想接著剛剛提到的「${operationLabel(recentTargets.single())}」嗎？我先不直接操作，等你說清楚。"
            isShortNavigationReference && recentTargets.size > 1 ->
                "剛剛提到不只一個功能，你要開哪一個？我先不猜。"
            isShortNavigationReference ->
                "你說的「那個」是指哪個頁面或功能？我先確認，不會亂開。"
            (normalized.contains("多少錢") || normalized.contains("多少")) && hasOrderContext ->
                "你是問剛剛那筆訂單的金額嗎？我先確認是哪一筆，避免答錯。"
            (normalized.contains("這筆") || normalized.contains("上一筆") || normalized.contains("那筆")) && hasOrderContext ->
                "你是接著剛剛那筆訂單問的，對嗎？"
            previous != null ->
                "接著剛剛「${shortContext(previous)}」來看，你是想問這個延伸情況嗎？"
            else -> "你想接著哪件事聊？"
        }
    }

    private fun operationLabel(operation: AssistantOperation): String =
        when (operation) {
            AssistantOperation.RUN_SELF_DIAGNOSTIC -> "全系統自檢"
            AssistantOperation.SHOW_DIAGNOSTIC_REPORT -> "查看自檢報告"
            AssistantOperation.SHOW_REPORT -> "報表"
            AssistantOperation.SHOW_HOME -> "主頁"
            AssistantOperation.SHOW_COMPLETED -> "完成單"
            AssistantOperation.SHOW_SETTINGS -> "設定"
            AssistantOperation.EXPAND_ACTIVE_ORDERS -> "展開進行中訂單"
            AssistantOperation.COLLAPSE_ACTIVE_ORDERS -> "收起進行中訂單"
            AssistantOperation.SHOW_FLOATING_BALL -> "懸浮球"
            AssistantOperation.HIDE_FLOATING_BALL -> "收起懸浮球"
            AssistantOperation.APP_TO_BACKGROUND -> "APP 回到背景"
            AssistantOperation.APP_TO_FOREGROUND -> "開啟 APP"
            AssistantOperation.QUERY_COMPLETED_ORDERS -> "完成訂單查詢"
            AssistantOperation.QUERY_TODAY_ORDERS -> "今日全部訂單查詢"
            AssistantOperation.QUERY_ORDER_DETAILS -> "訂單明細欄位查詢"
            AssistantOperation.QUERY_ACTIVE_ORDERS -> "進行中訂單查詢"
            AssistantOperation.QUERY_CASH_STATS -> "現金統計查詢"
            AssistantOperation.QUERY_TIRE_PRESSURE -> "胎壓查詢"
            AssistantOperation.PREPARE_CASH_WRITE -> "現金資料填寫"
            AssistantOperation.QUERY_PERIOD_REPORT -> "週月統計查詢"
            AssistantOperation.START_SCREENSHOT_MONITOR -> "截圖監聽"
            AssistantOperation.RELOAD_LATEST_SCREENSHOT -> "重載最新截圖"
            AssistantOperation.SET_DELIVERY_MODE -> "外送模式"
            AssistantOperation.SET_MANUAL_MODE -> "手動模式"
            AssistantOperation.OPEN_LAW_CONFIG_EDITOR -> "專法參數設定"
            AssistantOperation.OPEN_TIRE_PRESSURE_EDITOR -> "胎壓設定"
            AssistantOperation.OPEN_TOTAL_INCOME_EDITOR -> "總收入編輯"
            AssistantOperation.OPEN_BIWEEKLY_DRAWER -> "雙週結算抽屜"
            AssistantOperation.OPEN_BIWEEKLY_SETTLEMENT_EDITOR -> "新增雙週結算資料"
            AssistantOperation.OPEN_SCREENSHOT_SWAP_MODE -> "夾疊截圖互換"
            AssistantOperation.DENY_ORDER_MUTATION -> "訂單狀態變更（未授權）"
            AssistantOperation.DENY_BACKUP_OPERATION -> "備份操作（未授權）"
            AssistantOperation.DENY_TIME_MUTATION -> "時間修改（未授權）"
        }

    private fun hasRecentActivityContext(): Boolean =
        context.toList().asReversed().take(6).any { previous ->
            CASUAL_ACTIVITY_PHRASES.any { previous.contains(it) }
        }

    private fun shortContext(value: String): String =
        if (value.length > 32) value.take(32) + "…" else value

    private fun resolveOperation(value: String): AssistantOperation? {
        var command = value
        val politePrefixes = listOf(
            "助手", "可不可以幫我", "可以幫我", "能不能幫我", "麻煩幫我", "請幫我", "幫我把",
            "幫我", "幫忙", "我想要", "我想", "我要", "請問", "請", "把"
        )
        var changed: Boolean
        do {
            changed = false
            for (prefix in politePrefixes) {
                if (command.startsWith(prefix)) {
                    command = command.removePrefix(prefix)
                    changed = true
                    break
                }
            }
        } while (changed)
        // Explicit order cancellation/deletion is a restricted command, not a conversational negation.
        val conversationalNegation = listOf(
            "先不要", "不要", "不用", "不對", "否", "算了", "我不想", "我不要"
        ).any(command::startsWith)
        if (isOrderMutationRequest(command) && !conversationalNegation) {
            return AssistantOperation.DENY_ORDER_MUTATION
        }
        if (NEGATION_PREFIXES.any(command::startsWith)) return null
        // Safety-sensitive and write intents must win over overlapping read-field keywords.
        if (isTimeMutationRequest(command)) return AssistantOperation.DENY_TIME_MUTATION
        if (isBackupOperationRequest(command)) return AssistantOperation.DENY_BACKUP_OPERATION
        if (isCashWriteRequest(command, hasQuestionPunctuation = false)) return AssistantOperation.PREPARE_CASH_WRITE
        return when {
            OP_SELF_DIAGNOSTIC.any(command::startsWith) -> AssistantOperation.RUN_SELF_DIAGNOSTIC
            OP_SHOW_DIAGNOSTIC_REPORT.any(command::startsWith) -> AssistantOperation.SHOW_DIAGNOSTIC_REPORT
            OP_SHOW_REPORT.any(command::startsWith) -> AssistantOperation.SHOW_REPORT
            OP_SHOW_HOME.any(command::startsWith) -> AssistantOperation.SHOW_HOME
            OP_SHOW_COMPLETED.any(command::startsWith) -> AssistantOperation.SHOW_COMPLETED
            OP_SHOW_SETTINGS.any(command::startsWith) -> AssistantOperation.SHOW_SETTINGS
            OP_EXPAND_ACTIVE_ORDERS.any(command::startsWith) -> AssistantOperation.EXPAND_ACTIVE_ORDERS
            OP_COLLAPSE_ACTIVE_ORDERS.any(command::startsWith) -> AssistantOperation.COLLAPSE_ACTIVE_ORDERS
            OP_SHOW_FLOATING_BALL.any(command::startsWith) -> AssistantOperation.SHOW_FLOATING_BALL
            OP_HIDE_FLOATING_BALL.any(command::startsWith) -> AssistantOperation.HIDE_FLOATING_BALL
            OP_APP_TO_BACKGROUND.any(command::startsWith) -> AssistantOperation.APP_TO_BACKGROUND
            OP_APP_TO_FOREGROUND.any(command::startsWith) -> AssistantOperation.APP_TO_FOREGROUND
            OP_START_SCREENSHOT_MONITOR.any(command::startsWith) -> AssistantOperation.START_SCREENSHOT_MONITOR
            OP_RELOAD_LATEST_SCREENSHOT.any(command::startsWith) -> AssistantOperation.RELOAD_LATEST_SCREENSHOT
            OP_SET_DELIVERY_MODE.any(command::startsWith) -> AssistantOperation.SET_DELIVERY_MODE
            OP_SET_MANUAL_MODE.any(command::startsWith) -> AssistantOperation.SET_MANUAL_MODE
            OP_OPEN_LAW_CONFIG_EDITOR.any(command::startsWith) -> AssistantOperation.OPEN_LAW_CONFIG_EDITOR
            OP_OPEN_TIRE_PRESSURE_EDITOR.any(command::startsWith) -> AssistantOperation.OPEN_TIRE_PRESSURE_EDITOR
            OP_OPEN_TOTAL_INCOME_EDITOR.any(command::startsWith) -> AssistantOperation.OPEN_TOTAL_INCOME_EDITOR
            OP_OPEN_BIWEEKLY_DRAWER.any(command::startsWith) -> AssistantOperation.OPEN_BIWEEKLY_DRAWER
            OP_OPEN_BIWEEKLY_SETTLEMENT_EDITOR.any(command::startsWith) -> AssistantOperation.OPEN_BIWEEKLY_SETTLEMENT_EDITOR
            OP_OPEN_SCREENSHOT_SWAP_MODE.any(command::startsWith) -> AssistantOperation.OPEN_SCREENSHOT_SWAP_MODE
            isActiveOrdersQuery(command) -> AssistantOperation.QUERY_ACTIVE_ORDERS
            isOrderDetailFollowUp(command) -> AssistantOperation.QUERY_ORDER_DETAILS
            isOrderDetailsQuery(command) -> AssistantOperation.QUERY_ORDER_DETAILS
            isTodayOrdersQuery(command) -> AssistantOperation.QUERY_TODAY_ORDERS
            (OP_QUERY_COMPLETED_ORDERS.any(command::contains) || isCompletedOrderQuery(command)) ->
                AssistantOperation.QUERY_COMPLETED_ORDERS
            isCashWriteRequest(command, hasQuestionPunctuation = false) -> AssistantOperation.PREPARE_CASH_WRITE
            // A today-specific cash balance remains the dedicated cash query.
            // Other period metrics (including weekly/monthly cash) use the period report.
            isTodayCashStatsQuery(command) -> AssistantOperation.QUERY_CASH_STATS
            isPeriodReportQuery(command) || isPeriodReportOpenRequest(command) ->
                AssistantOperation.QUERY_PERIOD_REPORT
            isCashStatsQuery(command) -> AssistantOperation.QUERY_CASH_STATS
            isTirePressureQuery(command) -> AssistantOperation.QUERY_TIRE_PRESSURE
            isOrderMutationRequest(command) -> AssistantOperation.DENY_ORDER_MUTATION
            isBackupOperationRequest(command) -> AssistantOperation.DENY_BACKUP_OPERATION
            isTimeMutationRequest(command) -> AssistantOperation.DENY_TIME_MUTATION
            else -> null
        }
    }

    private fun isActiveOrdersQuery(command: String): Boolean {
        val asksActiveOrders = listOf(
            "進行中訂單", "目前訂單", "現在訂單", "目前幾筆單", "現在幾筆單",
            "還有幾筆單", "手上幾筆單", "正在跑的單", "正在處理的訂單"
        ).any(command::contains)
        if (!asksActiveOrders) return false
        return listOf("看", "查", "目前", "現在", "幾筆", "有哪些", "明細", "訂單", "單").any(command::contains)
    }

    private fun isTodayOrdersQuery(command: String): Boolean {
        val hasToday = listOf("今天", "今日", "今天的", "今日的").any(command::contains)
        if (!hasToday) return false
        if (listOf("完成幾單", "完成幾筆", "今天完成", "今日完成").any(command::contains)) return false
        return listOf("所有訂單", "全部訂單", "所有單", "全部單", "今天訂單", "今日訂單", "今天的訂單", "今日的訂單")
            .any(command::contains)
    }

    private fun isOrderDetailsQuery(command: String): Boolean {
        val hasOrdinal = Regex("""第[一二兩三四五六七八九十\d]+筆""").containsMatchIn(command)
        val hasOrderReference = hasOrdinal || listOf(
            "訂單", "每筆", "每一筆", "這筆", "那筆", "上一筆", "所有單", "全部單"
        ).any(command::contains)
        val hasDetailField = listOf(
            "明細", "資料", "金額", "車資", "報酬", "收入", "實收", "淨額",
            "公里", "里程", "距離", "分鐘", "工時", "時間", "現金",
            "加成", "獎勵", "小費", "差額", "專法", "店家", "店名",
            "餐廳", "狀態", "付款", "日期"
        ).any(command::contains)
        return hasOrderReference && hasDetailField
    }

    private fun isOrderDetailFollowUp(command: String): Boolean {
        if (parseOrderDetailField(command) == null) return false
        if (!listOf("那", "還有", "另外", "再查", "再看").any(command::startsWith)) return false
        return context.toList().dropLast(1).takeLast(4).any { previous ->
            val value = normalize(previous)
            isOrderDetailsQuery(value) || isCompletedOrderQuery(value)
        }
    }

    private fun isCompletedOrderQuery(command: String): Boolean {
        if (command.contains("這單")) {
            return listOf("多少", "差額", "資料", "金額", "店家", "哪家", "公里", "時間")
                .any(command::contains)
        }
        val mentionsCompletedOrder = command.contains("完成單") || command.contains("完成訂單")
        if (!mentionsCompletedOrder) return false
        val hasDate = listOf("今天", "今日", "昨天", "昨日").any(command::contains) ||
            Regex("""(?:(\d{4})[年/-])?\d{1,2}[月/-]\d{1,2}""").containsMatchIn(command)
        return hasDate ||
            listOf("查", "看", "列", "念", "讀", "第", "資料", "差額", "多少", "幾筆", "幾單", "有哪些")
                .any(command::contains)
    }

    private fun isCashStatsQuery(command: String): Boolean {
        if (!OP_QUERY_CASH_STATS.any(command::contains)) return false
        return parseCashWriteRequest(command).amount == null
    }

    private fun isTodayCashStatsQuery(command: String): Boolean {
        val isToday = listOf("今天", "今日").any(command::contains)
        return isToday && isCashStatsQuery(command)
    }

    private fun isCashWriteRequest(command: String, hasQuestionPunctuation: Boolean): Boolean {
        if (!command.contains("現金") || hasQuestionPunctuation || command.endsWith("嗎")) return false
        return listOf("填", "補", "輸入", "登記", "記錄").any(command::contains)
    }

    private fun isTirePressureQuery(command: String): Boolean {
        if (!command.contains("胎壓")) return false
        return listOf("多少", "查", "看", "狀態", "數值", "前輪", "後輪", "記錄", "幾")
            .any(command::contains)
    }

    fun parseReportPeriod(input: String): ReportPeriod? {
        val command = normalize(input)
        if (!isPeriodReportQuery(command) && !isPeriodReportOpenRequest(command)) return null
        return when {
            listOf("上週", "上周", "上禮拜", "上個禮拜").any(command::contains) -> ReportPeriod.LAST_WEEK
            command.contains("上個月") -> ReportPeriod.LAST_MONTH
            listOf("雙週", "雙周", "兩週", "兩周").any(command::contains) -> ReportPeriod.BIWEEK
            listOf("本月", "這個月").any(command::contains) -> ReportPeriod.THIS_MONTH
            listOf("本週", "本周", "這週", "這周", "這禮拜", "本禮拜").any(command::contains) -> ReportPeriod.THIS_WEEK
            else -> ReportPeriod.TODAY
        }
    }

    fun isPeriodReportOpenRequest(input: String): Boolean {
        var command = normalize(input)
        val politePrefixes = listOf(
            "可不可以幫我", "可以幫我", "能不能幫我", "麻煩幫我", "請幫我",
            "幫我", "我想要", "我想", "我要"
        )
        politePrefixes.firstOrNull(command::startsWith)?.let { command = command.removePrefix(it) }
        val hasPeriod = listOf(
            "本週", "本周", "這週", "這周", "這禮拜", "本禮拜",
            "上週", "上周", "上禮拜", "上個禮拜", "本月", "這個月", "上個月",
            "今天", "今日"
        ).any(command::contains)
        val asksToOpen = listOf(
            "切換到", "切換", "切到", "切", "跳到", "跳去", "換成", "打開", "開啟", "開", "進入"
        ).any(command::startsWith)
        return hasPeriod && asksToOpen
    }

    private fun isPeriodReportQuery(command: String): Boolean {
        val hasPeriod = listOf(
            "本週", "本周", "這週", "這周", "這禮拜", "本禮拜",
            "上週", "上周", "上禮拜", "上個禮拜", "本月", "這個月", "上個月",
            "雙週", "雙周", "兩週", "兩周", "今天", "今日"
        )
            .any(command::contains)
        if (!hasPeriod) return false
        return listOf("收入", "賺", "多少", "統計", "幾單", "幾筆", "單數", "接單", "公里", "里程", "時間", "工時", "現金", "加成", "獎勵", "小費", "差額", "每公里", "平均", "多久", "報表")
            .any(command::contains)
    }

    private fun isOrderMutationRequest(command: String): Boolean =
        listOf(
            "取消訂單", "取消單", "取消這筆", "取消這張單", "取消第",
            "刪除訂單", "刪除單", "刪除這筆", "刪除這張單", "刪除第",
            "移除訂單", "移除這筆", "改狀態", "修改狀態",
            "已取餐", "標記取餐", "取餐狀態", "標記完成訂單", "完成訂單狀態", "完成這筆", "標記完成", "送達"
        ).any(command::contains)

    private fun isBackupOperationRequest(command: String): Boolean {
        val restoreRequest =
            listOf("還原", "恢復", "復原").any(command::startsWith) ||
                (command.contains("備份") && command.contains("還原")) ||
                (command.contains("合併") && command.contains("備份"))
        if (restoreRequest) return true
        if (!command.contains("備份")) return false
        return command == "備份" ||
            listOf(
                "備份", "資料備份", "所有資料備份", "執行備份", "建立備份",
                "做備份", "進行備份", "開始備份", "自動備份",
                "關閉自動備份", "啟用自動備份", "設定自動備份",
                "關掉自動備份", "停用自動備份", "自動備份關掉", "自動備份停用",
                "自動備份開啟", "自動備份啟用", "開啟自動備份"
            ).any(command::startsWith)
    }

    private fun isTimeMutationRequest(command: String): Boolean =
        listOf(
            "重設時間", "重置時間", "重設時間戳", "重置時間戳",
            "重設接單時間", "重置接單時間", "修改接單時間", "改接單時間",
            "調整接單時間", "重設訂單時間", "修改訂單時間", "改訂單時間",
            "修改時間戳", "修改計時", "調整計時"
        ).any(command::contains)

    private fun isDirectedAtAssistant(text: String): Boolean {
        val value = normalize(text)
        return value.startsWith("你") &&
            (ASSISTANT_TEASING_PHRASES.any { value.contains(it) })
    }

    private fun confidence(intent: Intent): Float =
        when (intent) {
            Intent.GREETING, Intent.COMPLAINT, Intent.JOKE,
            Intent.CONFIRMATION, Intent.NEGATION -> 0.92f
            Intent.COMMAND, Intent.QUESTION, Intent.FOLLOW_UP -> 0.82f
            Intent.CHAT -> 0.70f
            Intent.UNKNOWN -> 0.30f
        }

    private companion object {
        val GREETING_WORDS = listOf("你好", "您好", "嗨", "哈囉", "hello", "早安", "午安", "晚安", "在嗎")
        val COMPLAINT_WORDS = listOf("煩死", "靠北", "氣死", "爛透", "受不了", "很扯", "有夠煩", "搞什麼")
        val JOKE_WORDS = listOf("哈哈", "呵呵", "笑死", "開玩笑", "逗你", "太好笑", "才怪", "最好是", "騙肖")
        val ASSISTANT_TEASING_PHRASES = listOf(
            "搞什麼", "在搞", "亂搞", "搞太複雜", "想太多", "蓋台北101",
            "台北101", "蓋大樓", "搞兩小時", "拖兩小時", "搞半天", "弄半天", "很會", "龜"
        )
        val CASUAL_ACTIVITY_PHRASES = listOf(
            "去跑", "跑單", "先去忙", "晚點再", "等等再", "等等要去跑",
            "等一下去跑", "要去跑單", "先去跑單", "出門跑單",
            "我先去忙", "我去忙一下", "先去處理一下", "晚點回來", "等下回來",
            "我先去休息", "先去休息", "我先休息一下", "我先去睡", "先去睡覺",
            "我去洗澡", "我先出門", "我先去處理事情", "晚點再聊"
        )
        val RETURN_FROM_ACTIVITY_PHRASES = listOf("我回來了", "回來了", "忙完了", "跑完了", "我到家了")
        val POLITE_ACTION_PREFIXES = listOf(
            "可不可以幫我", "可以幫我", "能不能幫我", "麻煩幫我", "請幫我",
            "幫我", "我想要", "我想", "我要"
        )
        val OP_SELF_DIAGNOSTIC = listOf("自檢", "自我檢查", "系統自檢", "系統檢查", "檢查全部功能", "檢查所有功能", "全功能檢查")
        val OP_SHOW_DIAGNOSTIC_REPORT = listOf("查看自檢結果", "看自檢報告", "查看自檢報告", "看自檢錯誤碼", "查看自檢錯誤碼")
        val OP_SHOW_REPORT = listOf(
            "看報表", "看統計", "統計頁", "統計", "開啟統計", "打開統計", "進入統計", "打開統計頁", "開啟統計頁", "進入統計頁",
            "我要看統計頁", "我想看統計頁", "我要開統計", "幫我開統計", "我要看報表", "我想看報表", "我想看一下報表", "給我看報表", "給我看一下報表",
            "看一下報表", "打開報表", "我要看統計", "我想看統計",
            "我想看一下統計", "給我看統計", "給我看一下統計", "看一下統計"
        )
        val OP_SHOW_HOME = listOf("看主頁", "主頁", "我要看主頁", "我想看主頁", "回主頁", "回到主頁", "打開主頁", "我要接單")
        val OP_SHOW_COMPLETED = listOf("看完成頁", "看完成單", "完成頁", "我要看完成頁", "我想看完成頁", "我要看完成單", "我想看完成單", "打開完成頁", "開啟完成頁", "進入完成頁", "打開完成單頁", "開啟完成單頁", "進入完成單頁", "完成紀錄頁")
        val OP_SHOW_SETTINGS = listOf("看設定", "設定頁", "我要看設定", "我想看設定", "打開設定", "進入設定")
        val OP_QUERY_COMPLETED_ORDERS = listOf(
            "查完成訂單", "查一下完成訂單", "看完成訂單", "查完成單", "查一下完成單",
            "看完成單", "今天完成幾單", "今日完成幾單", "完成訂單有哪些", "完成單有哪些",
            "完成訂單資料", "完成單資料", "第幾筆完成單", "第幾筆完成訂單"
        )
        val OP_QUERY_CASH_STATS = listOf(
            "現金多少", "現金收入", "現金總額", "今天現金", "今日現金", "查現金", "現金統計",
            "現金收了多少", "現金有多少"
        )
        val OP_QUERY_TIRE_PRESSURE = listOf(
            "胎壓多少", "查胎壓", "胎壓數值", "胎壓狀態", "前輪胎壓", "後輪胎壓"
        )
        val OP_SHOW_FLOATING_BALL = listOf(
            "我要看懸浮球", "我想看懸浮球", "給我看懸浮球", "叫出懸浮球",
            "把懸浮球叫出來", "懸浮球叫出來", "懸浮球顯示", "顯示懸浮球",
            "開啟懸浮球", "打開懸浮球"
        )
        val OP_HIDE_FLOATING_BALL = listOf("收起懸浮球", "把懸浮球收起來", "隱藏懸浮球", "關掉懸浮球")
        val OP_APP_TO_BACKGROUND = listOf(
            "app回到背景", "app退到背景", "讓app回到背景", "把app退到背景", "app退到後台",
            "把app縮到背景", "主畫面回到背景", "主畫面退到背景",
            "回到桌面", "回手機桌面", "回手機主畫面", "回到手機主畫面",
            "退回桌面", "退到桌面", "最小化外送助手", "把外送助手縮小",
            "外送助手縮小", "外送助手退到背景", "外送助手回到背景", "外送助手退到後台"
        )
        val OP_APP_TO_FOREGROUND = listOf(
            "打開app", "開啟app", "把app打開", "app打開", "app開啟",
            "回到app", "打開外送助手", "開啟外送助手", "顯示app"
        )
        val OP_START_SCREENSHOT_MONITOR = listOf(
            "監聽新截圖", "開始監聽截圖", "開啟截圖監聽", "啟用截圖監聽", "開始截圖監聽", "監聽截圖"
        )
        val OP_RELOAD_LATEST_SCREENSHOT = listOf(
            "重載截圖", "重新載入截圖", "重新讀取截圖", "重讀截圖", "重新辨識最新截圖", "重跑最新截圖"
        )
        val OP_SET_DELIVERY_MODE = listOf("切換外送模式", "切到外送模式", "使用外送模式", "外送模式")
        val OP_SET_MANUAL_MODE = listOf("切換手動模式", "切到手動模式", "使用手動模式", "手動模式", "打開手動", "開手動", "打開手動模式", "開啟手動模式", "開手動模式", "手動開單", "新增手動訂單", "手動輸入訂單", "開啟手動輸入", "我要手動輸入", "新增訂單")
        val OP_OPEN_LAW_CONFIG_EDITOR = listOf("編輯專法參數", "設定專法參數", "修改專法設定", "調整專法參數", "開啟專法設定")
        val OP_OPEN_TIRE_PRESSURE_EDITOR = listOf("設定胎壓", "修改胎壓", "調整胎壓", "設定前後輪胎壓", "編輯胎壓")
        val OP_OPEN_TOTAL_INCOME_EDITOR = listOf("編輯總收入", "修改總收入", "調整總收入", "手動輸入總收入")
        val OP_OPEN_BIWEEKLY_DRAWER = listOf("打開雙週結算", "查看雙週結算", "展開雙週結算", "看雙週結算抽屜", "雙週結算明細")
        val OP_OPEN_BIWEEKLY_SETTLEMENT_EDITOR = listOf("新增結算本期雙週資料", "新增雙週資料", "結算本期雙週", "新增雙週結算", "開啟雙週結算輸入")
        val OP_EXPAND_ACTIVE_ORDERS = listOf("展開進行中訂單", "打開進行中訂單清單", "展開訂單清單", "顯示所有進行中訂單")
        val OP_COLLAPSE_ACTIVE_ORDERS = listOf("收起進行中訂單", "收起訂單清單", "隱藏進行中訂單", "摺疊進行中訂單")
        val OP_OPEN_SCREENSHOT_SWAP_MODE = listOf("互換夾疊截圖", "開啟截圖互換", "開始互換相片", "互換相片模式")
        val APP_OPERATION_REQUESTS = OP_SELF_DIAGNOSTIC + OP_SHOW_DIAGNOSTIC_REPORT + OP_SHOW_REPORT + OP_SHOW_HOME + OP_SHOW_COMPLETED +
            OP_SHOW_SETTINGS + OP_EXPAND_ACTIVE_ORDERS + OP_COLLAPSE_ACTIVE_ORDERS + OP_SHOW_FLOATING_BALL + OP_HIDE_FLOATING_BALL +
            OP_APP_TO_BACKGROUND + OP_APP_TO_FOREGROUND + OP_START_SCREENSHOT_MONITOR +
            OP_RELOAD_LATEST_SCREENSHOT + OP_SET_DELIVERY_MODE + OP_SET_MANUAL_MODE +
            OP_OPEN_LAW_CONFIG_EDITOR + OP_OPEN_TIRE_PRESSURE_EDITOR +
            OP_OPEN_TOTAL_INCOME_EDITOR + OP_OPEN_BIWEEKLY_DRAWER + OP_OPEN_BIWEEKLY_SETTLEMENT_EDITOR + OP_OPEN_SCREENSHOT_SWAP_MODE
        val COMMAND_PREFIXES = listOf(
            "幫我", "幫忙", "打開", "關掉", "切換", "設定", "查詢", "查一下",
            "填寫", "新增", "刪除", "修改", "整理", "請幫我", "麻煩幫我", "我想查", "我想看"
        )
        val QUESTION_WORDS = listOf("怎麼", "為什麼", "多少", "哪裡", "幾點", "誰", "什麼", "可不可以", "能不能", "是不是")
        val CONFIRMATION_PHRASES = listOf("確認", "確定", "沒錯", "對", "對啊", "對啦", "是", "是的", "好", "好啊", "好的", "可以", "沒問題", "收到")
        val NEGATION_PREFIXES = listOf("先不要", "不要", "不用", "取消", "不對", "否", "算了", "我不想", "我不要")
        val SHORT_NAVIGATION_REFERENCES = listOf(
            "那個打開", "那個開", "剛剛那頁", "剛才那頁",
            "回去上一個", "回到上一個", "回上一頁", "回去上一頁", "上一頁"
        )
        val FOLLOW_UP_PHRASES = listOf(
            "那個打開", "那個開", "剛剛那頁", "剛才那頁",
            "回去上一個", "回到上一個", "回上一頁", "回去上一頁", "上一頁",
            "然後呢", "後來呢", "接下來呢", "所以呢", "那然後", "那後來",
            "那如果", "那這樣的話", "如果照這樣", "照這樣", "繼續說", "還有呢",
            "那這個呢", "這個呢", "那個呢", "這樣呢",
            "那他呢", "那它呢", "那所以", "所以現在", "剛剛那個",
            "那多少", "那多少錢", "剛剛那筆", "上一筆", "那筆呢", "這筆呢", "它呢", "他呢"
        )
    }
}
