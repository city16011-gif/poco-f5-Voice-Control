package com.city16011.localai

/**
 * Portable contracts shared by phone and future host adapters.
 * Keep Android and host-specific APIs outside this package.
 */
data class AssistantRequest(
    val text: String,
    val sessionId: String,
    val source: InputSource = InputSource.TEXT
)

enum class InputSource { TEXT, SPEECH, APP_EVENT }

/** Semantic hand-off only; the Android host remains responsible for execution. */
enum class AssistantOperation {
    RUN_SELF_DIAGNOSTIC,
    SHOW_DIAGNOSTIC_REPORT,
    SHOW_REPORT,
    SHOW_HOME,
    SHOW_COMPLETED,
    SHOW_SETTINGS,
    EXPAND_ACTIVE_ORDERS,
    COLLAPSE_ACTIVE_ORDERS,
    SHOW_FLOATING_BALL,
    HIDE_FLOATING_BALL,
    APP_TO_BACKGROUND,
    APP_TO_FOREGROUND,
    QUERY_COMPLETED_ORDERS,
    QUERY_TODAY_ORDERS,
    QUERY_ORDER_DETAILS,
    QUERY_ACTIVE_ORDERS,
    QUERY_CASH_STATS,
    QUERY_TIRE_PRESSURE,
    PREPARE_CASH_WRITE,
    QUERY_PERIOD_REPORT,
    START_SCREENSHOT_MONITOR,
    RELOAD_LATEST_SCREENSHOT,
    SET_DELIVERY_MODE,
    SET_MANUAL_MODE,
    OPEN_LAW_CONFIG_EDITOR,
    OPEN_TIRE_PRESSURE_EDITOR,
    OPEN_TOTAL_INCOME_EDITOR,
    OPEN_BIWEEKLY_DRAWER,
    OPEN_BIWEEKLY_SETTLEMENT_EDITOR,
    OPEN_SCREENSHOT_SWAP_MODE,
    DENY_ORDER_MUTATION,
    DENY_BACKUP_OPERATION,
    DENY_TIME_MUTATION
}

data class ParsedCashWriteRequest(val ordinal: Int?, val amount: Double?)
data class CompletedOrderFollowUp(val date: String, val ordinal: Int)
enum class CompletedOrderDetail { FULL, LAW_DIFF }
enum class OrderDetailField { FARE, NET_INCOME, DISTANCE, MINUTES, CASH, BONUS, LAW_DIFF, STORE, STATUS, DATE, START_TIME, DELIVERED_TIME, PAYMENT, FULL }

enum class ReportPeriod { TODAY, THIS_WEEK, LAST_WEEK, THIS_MONTH, LAST_MONTH, BIWEEK }

data class ParsedPeriodReportQuery(val period: ReportPeriod, val metric: ReportMetric)

data class AssistantResponse(
    val intent: Intent,
    val message: String,
    val confidence: Float,
    val readiness: RuntimeReadiness,
    val decision: Decision,
    val proposedSkillId: String? = null,
    val clarificationOptions: List<String> = emptyList(),
    val operation: AssistantOperation? = null,
    /** Metadata for the host app to route to its existing implementation; core never executes it. */
    val proposedSkill: SkillDescriptor? = null
)

enum class RuntimeReadiness { READY, LIMITED, NOT_READY }
