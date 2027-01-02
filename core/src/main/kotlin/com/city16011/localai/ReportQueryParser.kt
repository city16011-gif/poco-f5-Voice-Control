package com.city16011.localai

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

enum class ReportMetric {
    TOTAL_INCOME,
    GROSS_FARE,
    CASH,
    BONUS,
    ORDER_COUNT,
    DISTANCE,
    WORK_DURATION,
    LAW_DIFF,
    RATE_PER_KM,
    AVERAGE_FARE,
    AVERAGE_HOURLY,
    FULL_REPORT
}

data class ParsedReportQuery(
    val date: LocalDate,
    val metric: ReportMetric,
    val usedPreviousDateContext: Boolean
)

/**
 * Parses date + report intent without accessing app data.
 * The host remains responsible for read-only data retrieval and presentation.
 * Uber-day boundaries use 04:00 Asia/Taipei, matching the app's completed-order date key.
 */
class ReportQueryParser {
    private val zone = ZoneId.of("Asia/Taipei")
    private var lastReportDate: LocalDate? = null

    fun parse(text: String, nowEpochMs: Long = System.currentTimeMillis()): ParsedReportQuery? {
        val value = normalize(text)
        if (value.isBlank() || !hasReportIntent(value)) return null

        val today = uberDate(nowEpochMs)
        val explicitDate = parseExplicitDate(value, today)
        val refersToPrevious = listOf("那天", "當天", "同一天", "那一天", "剛剛那天").any(value::contains)
        val date = when {
            explicitDate != null -> explicitDate
            refersToPrevious && lastReportDate != null -> lastReportDate!!
            listOf("前天", "大前天", "昨天", "昨日", "今天", "今日", "明天").any(value::contains) ->
                parseRelativeDate(value, today)
            lastReportDate != null && isShortFollowUp(value) -> lastReportDate!!
            else -> today
        }
        val metric = resolveMetric(value)
        lastReportDate = date
        return ParsedReportQuery(date, metric, explicitDate == null && date != today)
    }

    fun parseMetric(text: String): ReportMetric = resolveMetric(normalize(text))

    fun clearContext() {
        lastReportDate = null
    }

    private fun hasReportIntent(value: String): Boolean =
        listOf(
            "收入", "賺", "多少錢", "多少", "現金", "加成", "獎勵", "小費", "接單",
            "幾單", "幾筆", "單數", "完成單數", "完成訂單數", "總單數", "公里", "里程", "時間", "工時", "接單總時間", "分鐘",
            "差額", "專法", "報表", "統計", "總覽", "整理", "平均每單", "平均時薪", "時薪"
        ).any(value::contains)

    private fun resolveMetric(value: String): ReportMetric = when {
        listOf("報表", "統計", "總覽", "完整", "全部", "整理").any(value::contains) -> ReportMetric.FULL_REPORT
        listOf("平均時薪", "時薪").any(value::contains) -> ReportMetric.AVERAGE_HOURLY
        listOf("平均每單", "平均單價", "每單平均").any(value::contains) -> ReportMetric.AVERAGE_FARE
        listOf("每公里", "平均公里", "公里單價").any(value::contains) -> ReportMetric.RATE_PER_KM
        listOf("差額", "專法").any(value::contains) -> ReportMetric.LAW_DIFF
        listOf("現金").any(value::contains) -> ReportMetric.CASH
        listOf("加成", "獎勵", "小費", "bonus").any(value::contains) -> ReportMetric.BONUS
        listOf("幾單", "幾筆", "單數", "完成單數", "完成訂單數", "總單數", "接單數", "接單量", "完成幾單").any(value::contains) -> ReportMetric.ORDER_COUNT
        listOf("公里", "里程").any(value::contains) -> ReportMetric.DISTANCE
        listOf("工時", "接單總時間", "接單時間", "分鐘", "多久", "時間").any(value::contains) -> ReportMetric.WORK_DURATION
        listOf("完成收入", "跑單收入", "總金額", "營業額").any(value::contains) -> ReportMetric.GROSS_FARE
        else -> ReportMetric.TOTAL_INCOME
    }

    private fun isShortFollowUp(value: String): Boolean =
        value.length <= 18 && listOf("那", "那現金", "那收入", "那多少", "還有", "另外", "再查").any(value::contains)

    private fun parseRelativeDate(value: String, today: LocalDate): LocalDate = when {
        value.contains("大前天") -> today.minusDays(3)
        value.contains("前天") -> today.minusDays(2)
        value.contains("昨天") || value.contains("昨日") -> today.minusDays(1)
        value.contains("明天") -> today.plusDays(1)
        else -> today
    }

    private fun uberDate(nowEpochMs: Long): LocalDate =
        Instant.ofEpochMilli(nowEpochMs - 4L * 60L * 60L * 1000L).atZone(zone).toLocalDate()

    private fun parseExplicitDate(value: String, today: LocalDate): LocalDate? {
        val match = Regex("""(?:(\d{4})[年/-])?(\d{1,2})[月/-](\d{1,2})(?:日|號|号)?""").find(value)
            ?: return null
        val yearText = match.groupValues[1]
        val month = match.groupValues[2].toIntOrNull() ?: return null
        val day = match.groupValues[3].toIntOrNull() ?: return null
        var year = yearText.toIntOrNull() ?: today.year
        var date = runCatching { LocalDate.of(year, month, day) }.getOrNull() ?: return null
        if (yearText.isBlank() && date.isAfter(today)) {
            year -= 1
            date = runCatching { LocalDate.of(year, month, day) }.getOrNull() ?: return null
        }
        return date
    }

    private fun normalize(text: String): String =
        text.lowercase().replace(" ", "").replace("　", "")
}
