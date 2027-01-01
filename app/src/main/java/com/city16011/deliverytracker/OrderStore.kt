package com.city16011.deliverytracker

import android.content.Context
import android.util.AtomicFile
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

data class LawConfig(
    val minHourlyWage: Double = 245.0,
    val basePerOrder: Double = 45.0,
    val stackedSecondOrderRate: Double = 0.7,
    val kmGreenThreshold: Double = 18.0
)

data class DeliveryOrder(
    val orderId: String,
    val groupId: String,
    val isStacked: Boolean,
    val storeName: String,
    val fare: Double,
    val distanceKm: Double,
    val cashCollected: Double = 0.0, // 手動輸入，絕不走 OCR
    val hasCashPayment: Boolean = false, // OCR 現金提示
    val screenshotPath: String = "",
    val createdAtMs: Long,
    val pickedUpAtMs: Long = 0L,
    val deliveredAtMs: Long = 0L,
    val isCompleted: Boolean = false,
    val isCancelled: Boolean = false,
    val displayOrderId: String = "",
    val timerStartedAtMs: Long = createdAtMs,
    val ocrMinutes: Double? = null,
    val bonusAmount: Double? = null,
    val lawDiffAmount: Double? = null
)

data class BiweeklyPeriod(
    val periodId: String,
    val label: String,
    val startMs: Long,
    val endMs: Long,
    val orderCount: Int,
    val totalFare: Double,
    val onlineHours: Double,
    val lawDiffAmount: Double,
    val isSettled: Boolean,
    val uePaidAmount: Double? = null
)


data class WeeklyStatsSnapshot(
    val startMs: Long,
    val endMs: Long,
    val orderCount: Int,
    val grossFare: Double,
    val totalLawDiff: Double,
    val totalLegalIncome: Double,
    val cashCollected: Double,
    val totalIncome: Double,
    val averageHourly: Double,
    val averageFare: Double,
    val totalKm: Double,
    val averagePerKm: Double,
    val totalWorkDurationMs: Long,
    val totalBonus: Double
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("startMs", startMs)
        put("endMs", endMs)
        put("orderCount", orderCount)
        put("grossFare", grossFare)
        put("totalLawDiff", totalLawDiff)
        put("totalLegalIncome", totalLegalIncome)
        put("cashCollected", cashCollected)
        put("totalIncome", totalIncome)
        put("averageHourly", averageHourly)
        put("averageFare", averageFare)
        put("totalKm", totalKm)
        put("averagePerKm", averagePerKm)
        put("totalWorkDurationMs", totalWorkDurationMs)
        put("totalBonus", totalBonus)
    }

    companion object {
        fun fromJson(obj: JSONObject): WeeklyStatsSnapshot = WeeklyStatsSnapshot(
            startMs = obj.optLong("startMs", 0L),
            endMs = obj.optLong("endMs", 0L),
            orderCount = obj.optInt("orderCount", 0),
            grossFare = obj.optDouble("grossFare", 0.0),
            totalLawDiff = obj.optDouble("totalLawDiff", 0.0),
            totalLegalIncome = obj.optDouble("totalLegalIncome", 0.0),
            cashCollected = obj.optDouble("cashCollected", 0.0),
            totalIncome = obj.optDouble("totalIncome", 0.0),
            averageHourly = obj.optDouble("averageHourly", 0.0),
            averageFare = obj.optDouble("averageFare", 0.0),
            totalKm = obj.optDouble("totalKm", 0.0),
            averagePerKm = obj.optDouble("averagePerKm", 0.0),
            totalWorkDurationMs = obj.optLong("totalWorkDurationMs", 0L),
            totalBonus = obj.optDouble("totalBonus", 0.0)
        )
    }
}

class OrderStore(private val context: Context) {

    private val ordersFile = File(context.filesDir, "orders_ssot.json")
    private val ordersAtomicFile = AtomicFile(ordersFile)
    private val periodsFile = File(context.filesDir, "biweekly_periods.json")
    private val prefs = context.getSharedPreferences("delivery_tracker_prefs", Context.MODE_PRIVATE)

    private val orders = sharedOrders
    private val periods = ArrayList<BiweeklyPeriod>()

    var settledLawDiffTotal: Double
        get() = Double.fromBits(prefs.getLong("settled_law_diff_total", 0L))
        set(value) = prefs.edit().putLong("settled_law_diff_total", value.toRawBits()).apply()

    init {
        loadFromDisk()
        pruneOlderThanThreeMonths()
        initializeCumulativeTotalIncome()
        initializeLastWeekStatsSnapshot()
    }

    private fun weeklyTotalIncomeBoundary(nowMs: Long): Long {
        val calendar = Calendar.getInstance(Locale.TAIWAN).apply {
            timeInMillis = nowMs
            set(Calendar.HOUR_OF_DAY, 4)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }
        while (calendar.timeInMillis > nowMs) {
            calendar.add(Calendar.DAY_OF_MONTH, -1)
        }
        while (calendar.get(Calendar.DAY_OF_WEEK) != Calendar.MONDAY) {
            calendar.add(Calendar.DAY_OF_MONTH, -1)
        }
        return calendar.timeInMillis
    }

    private fun initializeCumulativeTotalIncome(nowMs: Long = System.currentTimeMillis()) {
        val boundary = weeklyTotalIncomeBoundary(nowMs)
        val amountKey = "cumulative_total_income_bits"
        val boundaryKey = "cumulative_total_income_week_boundary"
        if (!prefs.contains(amountKey)) {
            // 首次啟用時，以目前週期已完成訂單建立起始餘額，避免升級後突然歸零。
            val initialAmount = orders.values
                .filter {
                    it.isCompleted && !it.isCancelled &&
                        (it.deliveredAtMs.takeIf { time -> time > 0L } ?: it.createdAtMs) >= boundary
                }
                .sumOf { it.fare - it.cashCollected }
            prefs.edit()
                .putLong(amountKey, initialAmount.toRawBits())
                .putLong(boundaryKey, boundary)
                .apply()
        } else {
            updateCumulativeTotalIncomeWeek(nowMs)
        }
    }

    private fun updateCumulativeTotalIncomeWeek(nowMs: Long) {
        val boundary = weeklyTotalIncomeBoundary(nowMs)
        val boundaryKey = "cumulative_total_income_week_boundary"
        val lastBoundary = prefs.getLong(boundaryKey, boundary)
        if (boundary > lastBoundary) {
            val currentAmount = Double.fromBits(prefs.getLong("cumulative_total_income_bits", 0L))
            savePreviousWeekStatsSnapshot(lastBoundary, boundary, currentAmount)
            val nextAmount = if (currentAmount > 0.0) 0.0 else currentAmount
            prefs.edit()
                .putLong("cumulative_total_income_bits", nextAmount.toRawBits())
                .putLong(boundaryKey, boundary)
                .apply()
        }
    }

    fun getCumulativeTotalIncome(nowMs: Long = System.currentTimeMillis()): Double {
        updateCumulativeTotalIncomeWeek(nowMs)
        return Double.fromBits(prefs.getLong("cumulative_total_income_bits", 0L))
    }

    fun setCumulativeTotalIncome(amount: Double, nowMs: Long = System.currentTimeMillis()) {
        updateCumulativeTotalIncomeWeek(nowMs)
        prefs.edit()
            .putLong("cumulative_total_income_bits", amount.toRawBits())
            .apply()
    }

    /** 備份總收入及其週期邊界，先套用到期週期規則再擷取同一份狀態。 */
    fun getCumulativeTotalIncomeBackupState(): Pair<Double, Long> {
        updateCumulativeTotalIncomeWeek(System.currentTimeMillis())
        return Pair(
            Double.fromBits(prefs.getLong("cumulative_total_income_bits", 0L)),
            prefs.getLong("cumulative_total_income_week_boundary", 0L)
        )
    }

    /** 還原備份中的總收入與週期邊界，不重新計算金額。 */
    fun restoreCumulativeTotalIncomeBackupState(amount: Double, weekBoundary: Long) {
        prefs.edit()
            .putLong("cumulative_total_income_bits", amount.toRawBits())
            .putLong("cumulative_total_income_week_boundary", weekBoundary)
            .apply()
    }

    /** 取得最近一個已結束週期的完整統計快照。 */
    fun getLastWeekStatsSnapshot(): WeeklyStatsSnapshot? =
        prefs.getString("last_week_stats_snapshot", null)?.let { raw ->
            runCatching { WeeklyStatsSnapshot.fromJson(JSONObject(raw)) }.getOrNull()
        }

    /** 備份／還原使用；傳入 null 代表舊備份沒有上週快照。 */
    fun restoreLastWeekStatsSnapshot(snapshot: WeeklyStatsSnapshot?) {
        val editor = prefs.edit()
        if (snapshot == null) {
            editor.remove("last_week_stats_snapshot")
        } else {
            editor.putString("last_week_stats_snapshot", snapshot.toJson().toString())
        }
        editor.apply()
        if (snapshot == null) initializeLastWeekStatsSnapshot()
    }

    /** 升級或還原舊版備份時，先用既有上週訂單建立初始快照。 */
    private fun initializeLastWeekStatsSnapshot(nowMs: Long = System.currentTimeMillis()) {
        if (prefs.contains("last_week_stats_snapshot")) return
        val currentBoundary = weeklyTotalIncomeBoundary(nowMs)
        val previousBoundary = currentBoundary - 7L * 24L * 60L * 60L * 1000L
        // 讓初始快照以訂單資料計算上週總收入，不誤用本週正在累計的金額。
        savePreviousWeekStatsSnapshot(
            previousBoundary - 7L * 24L * 60L * 60L * 1000L,
            currentBoundary,
            0.0
        )
    }

    private fun savePreviousWeekStatsSnapshot(
        lastBoundary: Long,
        boundary: Long,
        previousTotalIncome: Double
    ) {
        val weekStart = boundary - 7L * 24L * 60L * 60L * 1000L
        val weekOrders = orders.values.filter { order ->
            val timestamp = order.deliveredAtMs.takeIf { it > 0L } ?: order.createdAtMs
            order.isCompleted && !order.isCancelled && timestamp >= weekStart && timestamp < boundary
        }
        val config = getLawConfig()
        val stats = DiffEngine.summarize(weekOrders, config)
        val totalLawDiff = weekOrders.sumOf { order ->
            val groupCount = weekOrders.count {
                if (order.groupId.isBlank()) it.orderId == order.orderId else it.groupId == order.groupId
            }
            DiffEngine.calcOrderLawDiff(order, config, boundary, groupCount)
        }
        val workDurationMs = weekOrders.sumOf { DiffEngine.calcOrderServiceDurationMs(it, boundary) }
        val hours = workDurationMs / 3600000.0
        val totalBonus = weekOrders.sumOf { it.bonusAmount?.takeIf { amount -> amount > 0.0 } ?: 0.0 }
        // 正常每週切換時沿用手動校正後的累計值；若跨過多週未開啟，則只取最近一週訂單計算，避免把舊週餘額誤當上週。
        val savedIncome = if (lastBoundary == weekStart) previousTotalIncome
            else weekOrders.sumOf { it.fare - it.cashCollected }
        val snapshot = WeeklyStatsSnapshot(
            startMs = weekStart,
            endMs = boundary,
            orderCount = stats.orderCount,
            grossFare = stats.grossFare,
            totalLawDiff = totalLawDiff,
            totalLegalIncome = stats.grossFare + totalLawDiff,
            cashCollected = stats.cashCollected,
            totalIncome = savedIncome,
            averageHourly = if (hours > 0.0) stats.grossFare / hours else 0.0,
            averageFare = if (weekOrders.isNotEmpty()) stats.grossFare / weekOrders.size else 0.0,
            totalKm = stats.totalKm,
            averagePerKm = if (stats.totalKm > 0.0) stats.grossFare / stats.totalKm else 0.0,
            totalWorkDurationMs = workDurationMs,
            totalBonus = totalBonus
        )
        prefs.edit().putString("last_week_stats_snapshot", snapshot.toJson().toString()).apply()
    }

    private fun addCumulativeTotalIncome(amount: Double, nowMs: Long) {
        updateCumulativeTotalIncomeWeek(nowMs)
        val currentAmount = Double.fromBits(prefs.getLong("cumulative_total_income_bits", 0L))
        prefs.edit()
            .putLong("cumulative_total_income_bits", (currentAmount + amount).toRawBits())
            .apply()
    }

    /** 依訂單服務開始日期自動套用年度專法參數；116 年自 2027/01/01 起生效。 */
    fun getLawConfig(atMs: Long = System.currentTimeMillis()): LawConfig {
        val effectiveDate = java.time.Instant.ofEpochMilli(atMs)
            .atZone(java.time.ZoneId.of("Asia/Taipei"))
            .toLocalDate()
        val isYear116 = !effectiveDate.isBefore(java.time.LocalDate.of(2027, 1, 1))
        return LawConfig(
            minHourlyWage = if (isYear116) 256.25 else 245.0,
            basePerOrder = if (isYear116) 47.1 else 45.0,
            stackedSecondOrderRate = prefs.getFloat("stacked_rate", 0.7f).toDouble(),
            kmGreenThreshold = prefs.getFloat("km_green_threshold", 18f).toDouble()
        )
    }

    fun saveLawConfig(config: LawConfig) {
        prefs.edit()
            .putFloat("min_hourly_wage", config.minHourlyWage.toFloat())
            .putFloat("base_per_order", config.basePerOrder.toFloat())
            .putFloat("stacked_rate", config.stackedSecondOrderRate.toFloat())
            .putFloat("km_green_threshold", config.kmGreenThreshold.toFloat())
            .apply()
    }

    /** 單一主鍵寫入，空值絕不覆蓋既有非空資料；偵測 '+' 自動歸入同組夾疊單 */
    fun upsertOrder(incoming: DeliveryOrder) {
        if (incoming.orderId.isBlank()) return
        val existing = orders[incoming.orderId]
        val hasPlus = incoming.isStacked || incoming.storeName.contains("+") || incoming.orderId.contains("+")
        val resolvedGroupId = when {
            incoming.groupId.isNotBlank() -> incoming.groupId
            existing?.groupId?.isNotBlank() == true -> existing.groupId
            hasPlus -> findRecentActiveGroupId(incoming.createdAtMs) ?: "GRP_${incoming.createdAtMs}"
            else -> incoming.orderId
        }

        val merged = DeliveryOrder(
            orderId = incoming.orderId,
            groupId = resolvedGroupId,
            isStacked = incoming.isStacked || hasPlus || (existing?.isStacked == true),
            storeName = incoming.storeName.ifBlank { existing?.storeName ?: "" },
            fare = if (incoming.fare > 0.0) incoming.fare else (existing?.fare ?: 0.0),
            distanceKm = if (incoming.distanceKm > 0.0) incoming.distanceKm else (existing?.distanceKm ?: 0.0),
            ocrMinutes = incoming.ocrMinutes ?: existing?.ocrMinutes,
            bonusAmount = incoming.bonusAmount ?: existing?.bonusAmount,
            lawDiffAmount = existing?.lawDiffAmount ?: incoming.lawDiffAmount,
            cashCollected = existing?.cashCollected ?: incoming.cashCollected,
            hasCashPayment = incoming.hasCashPayment || (existing?.hasCashPayment == true),
            screenshotPath = incoming.screenshotPath.ifBlank { existing?.screenshotPath ?: "" },
            createdAtMs = existing?.createdAtMs ?: incoming.createdAtMs,
            pickedUpAtMs = if (incoming.pickedUpAtMs > 0L) incoming.pickedUpAtMs else (existing?.pickedUpAtMs ?: 0L),
            deliveredAtMs = if (incoming.deliveredAtMs > 0L) incoming.deliveredAtMs else (existing?.deliveredAtMs ?: 0L),
            isCompleted = incoming.isCompleted || (existing?.isCompleted == true),
            isCancelled = incoming.isCancelled || (existing?.isCancelled == true),
            displayOrderId = incoming.displayOrderId.ifBlank { existing?.displayOrderId ?: incoming.orderId },
            timerStartedAtMs = existing?.timerStartedAtMs ?: incoming.createdAtMs
        )
        orders[merged.orderId] = merged
        saveOrdersToDisk()
    }

    /** 同組兩張圖卡整包互換；orderId 保留作內部主鍵，displayOrderId 隨辨識資料移動。 */
    fun swapOrderScreenshots(firstOrderId: String, secondOrderId: String): Boolean {
        if (firstOrderId == secondOrderId) return false
        val first = orders[firstOrderId] ?: return false
        val second = orders[secondOrderId] ?: return false
        if (first.isCompleted || first.isCancelled || second.isCompleted || second.isCancelled) return false
        if (first.groupId != second.groupId) return false
        if (first.screenshotPath.isBlank() || second.screenshotPath.isBlank()) return false
        if (!File(first.screenshotPath).isFile || !File(second.screenshotPath).isFile) return false

        orders[firstOrderId] = first.copy(
            displayOrderId = second.displayOrderId.ifBlank { second.orderId },
            storeName = second.storeName,
            isStacked = second.isStacked,
            fare = second.fare,
            distanceKm = second.distanceKm,
            ocrMinutes = second.ocrMinutes,
            bonusAmount = second.bonusAmount,
            cashCollected = second.cashCollected,
            screenshotPath = second.screenshotPath,
            timerStartedAtMs = second.timerStartedAtMs,
            pickedUpAtMs = second.pickedUpAtMs,
            deliveredAtMs = second.deliveredAtMs,
            isCompleted = second.isCompleted,
            isCancelled = second.isCancelled
        )
        orders[secondOrderId] = second.copy(
            displayOrderId = first.displayOrderId.ifBlank { first.orderId },
            storeName = first.storeName,
            isStacked = first.isStacked,
            fare = first.fare,
            distanceKm = first.distanceKm,
            ocrMinutes = first.ocrMinutes,
            bonusAmount = first.bonusAmount,
            cashCollected = first.cashCollected,
            screenshotPath = first.screenshotPath,
            timerStartedAtMs = first.timerStartedAtMs,
            pickedUpAtMs = first.pickedUpAtMs,
            deliveredAtMs = first.deliveredAtMs,
            isCompleted = first.isCompleted,
            isCancelled = first.isCancelled
        )
        saveOrdersToDisk()
        return true
    }

    /** 手動輸入收取現金（不走 OCR） */
    fun updateManualCash(orderId: String, cash: Double) {
        val target = orders[orderId] ?: return
        orders[orderId] = target.copy(cashCollected = cash.coerceAtLeast(0.0))
        saveOrdersToDisk()
    }

    /** 取消訂單：標記取消，不列入進行中與送達統計。 */
    fun cancelOrder(orderId: String) {
        val target = orders[orderId] ?: return
        if (target.isCompleted || target.isCancelled) return
        deleteOrderScreenshot(target)
        orders[orderId] = target.copy(isCancelled = true, screenshotPath = "")
        saveOrdersToDisk()
        onOrderRemoved?.invoke(orderId)
    }

    /** 切換取餐狀態：待取餐與已取餐可由主頁同一按鈕切換。 */
    fun togglePickedUp(orderId: String, nowMs: Long = System.currentTimeMillis()) {
        val target = orders[orderId] ?: return
        if (target.isCompleted || target.isCancelled) return
        orders[orderId] = target.copy(pickedUpAtMs = if (target.pickedUpAtMs > 0L) 0L else nowMs)
        saveOrdersToDisk()
    }

    /** 保留原本標記取餐入口，避免其他既有呼叫受影響。 */
    fun markPickedUp(orderId: String, nowMs: Long = System.currentTimeMillis()) {
        val target = orders[orderId] ?: return
        if (target.isCompleted || target.isCancelled || target.pickedUpAtMs > 0L) return
        orders[orderId] = target.copy(pickedUpAtMs = nowMs)
        saveOrdersToDisk()
    }

    /** 送達結算：將該單差額累加至 settledLawDiffTotal（不歸零）並標記完成 */
    fun markDelivered(orderId: String, nowMs: Long = System.currentTimeMillis()) {
        val target = orders[orderId] ?: return
        if (target.isCompleted) return
        val groupOrderCount = orders.values.count {
            !it.isCancelled && if (target.groupId.isBlank()) {
                it.orderId == target.orderId
            } else {
                it.groupId == target.groupId
            }
        }
        val diff = DiffEngine.calcOrderLawDiff(target, getLawConfig(), nowMs, groupOrderCount)
        settledLawDiffTotal += diff
        addCumulativeTotalIncome(target.fare - target.cashCollected, nowMs)
        // 送達時先把裁切小圖複製到獨立目錄，與 30 天清理的跑單原圖隔離。
        val completedImagePath = copyCompletedOrderScreenshot(target, nowMs)
        orders[orderId] = target.copy(
            isCompleted = true,
            deliveredAtMs = nowMs,
            lawDiffAmount = diff,
            screenshotPath = completedImagePath
        )
        saveOrdersToDisk()
        // 結案後順便執行到期清理；90 天內的完成資料與小圖不會被 30 天規則碰到。
        pruneOlderThanThreeMonths(nowMs)
        onOrderRemoved?.invoke(orderId)
    }

    private fun copyCompletedOrderScreenshot(order: DeliveryOrder, deliveredAtMs: Long): String {
        if (order.screenshotPath.isBlank()) return ""
        val source = File(order.screenshotPath)
        if (!source.isFile) return order.screenshotPath

        val destinationDir = File(context.filesDir, "completed_order_images")
        if (!destinationDir.exists() && !destinationDir.mkdirs()) return order.screenshotPath
        val safeOrderId = order.orderId.replace(Regex("[^A-Za-z0-9._-]"), "_")
        val destination = File(destinationDir, "${safeOrderId}_${deliveredAtMs}.jpg")
        return runCatching {
            source.copyTo(destination, overwrite = true)
            // 完成頁改讀獨立副本，原 screenshots/ 裁切檔不再需要。
            runCatching { source.delete() }
            destination.absolutePath
        }.getOrElse {
            // 複製失敗時保留原裁切圖路徑，避免結案後圖片立即消失。
            order.screenshotPath
        }
    }

    private fun deleteOrderScreenshot(order: DeliveryOrder) {
        if (order.screenshotPath.isNotBlank()) {
            runCatching { File(order.screenshotPath).delete() }
        }
    }

    fun getActiveOrders(): List<DeliveryOrder> =
        orders.values.filter { !it.isCompleted && !it.isCancelled }.sortedBy { it.createdAtMs }

    fun getActiveOrderCount(): Int = orders.values.count { !it.isCompleted && !it.isCancelled }

    fun getAllOrders(): List<DeliveryOrder> = orders.values.filter { !it.isCancelled }

    /** 完成頁：取得指定日期（yyyy-MM-dd）已結算訂單（僅限近 3 個月內） */
    fun getCompletedOrdersByDate(dateKey: String): List<DeliveryOrder> {
        val fmt = SimpleDateFormat("yyyy-MM-dd", Locale.TAIWAN)
        return orders.values.filter {
            val completedAt = it.deliveredAtMs.takeIf { t -> t > 0L } ?: it.createdAtMs
            it.isCompleted && !it.isCancelled &&
                fmt.format(Date(completedAt - 4L * 60L * 60L * 1000L)) == dateKey
        }.sortedByDescending { it.deliveredAtMs }
    }

    /** 完成頁：取得近 3 個月內有完成單的日期摘要 */
    fun getCompletedDateSummaryMap(): Map<String, List<DeliveryOrder>> {
        val fmt = SimpleDateFormat("yyyy-MM-dd", Locale.TAIWAN)
        return orders.values
            .filter { it.isCompleted && !it.isCancelled }
            .groupBy {
                val completedAt = it.deliveredAtMs.takeIf { t -> t > 0L } ?: it.createdAtMs
                fmt.format(Date(completedAt - 4L * 60L * 60L * 1000L))
            }
    }

    /** 統計頁抽屜式雙週結算：只保留「當期」與「上期」共 2 期 */
    fun getDrawerBiweeklyPeriods(): List<BiweeklyPeriod> =
        periods.filter { !it.isSettled }.take(2)

    /** 統計頁下方已結算：固定保留最近 4 期 */
    fun getSettledBiweeklyPeriods(): List<BiweeklyPeriod> =
        periods.filter { it.isSettled }.take(4)

    fun upsertBiweeklyPeriod(period: BiweeklyPeriod) {
        periods.removeAll { it.periodId == period.periodId }
        periods.add(0, period)
        val activeTwo = periods.filter { !it.isSettled }.take(2)
        val settledFour = periods.filter { it.isSettled }.take(4)
        periods.clear()
        periods.addAll(activeTwo)
        periods.addAll(settledFour)
        savePeriodsToDisk()
    }

    /**
     * 原始跑單截圖：2026/12/22 起集中待刪，首次於 2027/02/01 04:00 清理；
     * 之後每月 1 日 04:00 清除上一個月以前的待刪原圖。
     * 清理在 App 啟動及訂單結案時檢查；裁切圖與完成訂單圖片不在此資料夾。
     */
    private fun pruneQueuedOriginalScreenshots(nowMs: Long) {
        val screenshotsDir = File(context.filesDir, "screenshots")
        val deleteQueueDir = File(screenshotsDir, "delete_queue")
        if (!deleteQueueDir.exists()) deleteQueueDir.mkdirs()

        val initialStart = Calendar.getInstance(Locale.TAIWAN).apply {
            set(2026, Calendar.DECEMBER, 22, 0, 0, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis

        // 將更新前已存在的 2026/12/22 起原始 OCR 圖搬入待刪區；保留檔案原始時間。
        screenshotsDir.listFiles()?.forEach { file ->
            val modifiedAt = file.lastModified()
            if (file.isFile && file.name.startsWith("ocr_") && modifiedAt >= initialStart) {
                val destination = File(deleteQueueDir, file.name)
                if (!destination.exists()) {
                    val moved = runCatching { file.renameTo(destination) }.getOrDefault(false)
                    if (!moved) {
                        runCatching {
                            file.copyTo(destination, overwrite = false)
                            destination.setLastModified(modifiedAt)
                            file.delete()
                        }
                    }
                }
            }
        }

        val firstCleanup = Calendar.getInstance(Locale.TAIWAN).apply {
            set(2027, Calendar.FEBRUARY, 1, 4, 0, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis
        if (nowMs < firstCleanup) return

        // 找出最近一次已到期的每月 1 日 04:00；若 App 當時未開啟，下一次啟動／結案時補做。
        val cleanupBoundary = Calendar.getInstance(Locale.TAIWAN).apply {
            timeInMillis = nowMs
            set(Calendar.DAY_OF_MONTH, 1)
            set(Calendar.HOUR_OF_DAY, 4)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
            if (timeInMillis > nowMs) add(Calendar.MONTH, -1)
        }.timeInMillis

        deleteQueueDir.listFiles()?.forEach { file ->
            val modifiedAt = file.lastModified()
            if (file.isFile && file.name.startsWith("ocr_") &&
                modifiedAt > 0L && modifiedAt < cleanupBoundary
            ) {
                runCatching { file.delete() }
            }
        }
    }

    /** 清理 30 天以上的原始 OCR 截圖；完成訂單滿 90 天後改由雲端搬移流程處理。 */
    fun pruneOlderThanThreeMonths(nowMs: Long = System.currentTimeMillis()) {
        // 先整理待刪區；只處理原始 ocr_ 圖，不碰裁切圖及完成訂單專用圖片。
        pruneQueuedOriginalScreenshots(nowMs)

        // 更新前未納入待刪區、且早於 2026/12/22 的舊原圖，維持既有 30 天清理。
        val originalScreenshotCutoffMs = nowMs - 30L * 24L * 60L * 60L * 1000L
        val screenshotsDir = File(context.filesDir, "screenshots")
        screenshotsDir.listFiles()?.forEach { file ->
            val modifiedAtMs = file.lastModified()
            if (file.isFile && file.name.startsWith("ocr_") &&
                modifiedAtMs > 0L && modifiedAtMs < originalScreenshotCutoffMs
            ) {
                runCatching { file.delete() }
            }
        }

        // 完成訂單滿 90 天後不在本地直接刪除；改由 CloudArchiveManager
        // 上傳資料與專用圖片，並在雲端檔案驗證成功後才呼叫 removeArchivedCompletedOrders。
    }

    /** 取得上一個完整日曆季度的完成單快照；以台灣時間季度起訖日篩選，不再使用 90 天門檻。 */
    fun getExpiredCompletedOrders(nowMs: Long = System.currentTimeMillis()): List<DeliveryOrder> {
        val zone = ZoneId.of("Asia/Taipei")
        val today = Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate()
        val quarterStartMonth = ((today.monthValue - 1) / 3) * 3 + 1
        val currentQuarterStart = LocalDate.of(today.year, quarterStartMonth, 1)
        val previousQuarterStart = currentQuarterStart.minusMonths(3)
        val startMs = previousQuarterStart.atStartOfDay(zone).toInstant().toEpochMilli()
        val endMs = currentQuarterStart.atStartOfDay(zone).toInstant().toEpochMilli()
        return orders.values.filter {
            val completedAt = it.deliveredAtMs.takeIf { t -> t > 0L } ?: it.createdAtMs
            it.isCompleted && !it.isCancelled && completedAt >= startMs && completedAt < endMs
        }.toList()
    }

    /** 雲端上傳並驗證成功後才刪除訂單；若圖片仍被其他訂單共用，不刪除該圖片。 */
    fun removeArchivedCompletedOrders(archivedOrders: List<DeliveryOrder>): Int {
        var removedCount = 0
        val imagePathsToCheck = LinkedHashSet<String>()
        archivedOrders.forEach { archived ->
            val current = orders[archived.orderId] ?: return@forEach
            if (current == archived && current.isCompleted && !current.isCancelled) {
                orders.remove(archived.orderId)
                if (current.screenshotPath.isNotBlank()) imagePathsToCheck.add(current.screenshotPath)
                onOrderRemoved?.invoke(archived.orderId)
                removedCount++
            }
        }
        imagePathsToCheck.forEach { path ->
            val stillUsed = orders.values.any { it.screenshotPath == path }
            if (!stillUsed) runCatching { File(path).delete() }
        }
        if (removedCount > 0) saveOrdersToDisk()
        return removedCount
    }

    fun replaceAllFromRestore(restoredOrders: List<DeliveryOrder>, restoredPeriods: List<BiweeklyPeriod>, settledDiff: Double) {
        orders.clear()
        restoredOrders.forEach { orders[it.orderId] = it }
        periods.clear()
        periods.addAll(restoredPeriods.filter { !it.isSettled }.take(2))
        periods.addAll(restoredPeriods.filter { it.isSettled }.take(4))
        settledLawDiffTotal = settledDiff
        saveOrdersToDisk()
        savePeriodsToDisk()
    }

    companion object {
        // MainActivity 與 OverlayService 共用同一份記憶體訂單狀態；兩者都在主執行緒操作。
        private val sharedOrders = LinkedHashMap<String, DeliveryOrder>()
        var onOrderRemoved: ((String) -> Unit)? = null
    }

    private fun findRecentActiveGroupId(nowMs: Long): String? =
        orders.values.lastOrNull { !it.isCompleted && (nowMs - it.createdAtMs) <= 20 * 60 * 1000 }?.groupId

    private fun saveOrdersToDisk() {
        val arr = JSONArray()
        orders.values.forEach { o ->
            arr.put(JSONObject().apply {
                put("orderId", o.orderId)
                put("groupId", o.groupId)
                put("isStacked", o.isStacked)
                put("storeName", o.storeName)
                put("fare", o.fare)
                put("distanceKm", o.distanceKm)
                o.ocrMinutes?.let { put("ocrMinutes", it) }
                o.bonusAmount?.let { put("bonusAmount", it) }
                o.lawDiffAmount?.let { put("lawDiffAmount", it) }
                put("cashCollected", o.cashCollected)
                put("hasCashPayment", o.hasCashPayment)
                put("screenshotPath", o.screenshotPath)
                put("createdAtMs", o.createdAtMs)
                put("pickedUpAtMs", o.pickedUpAtMs)
                put("deliveredAtMs", o.deliveredAtMs)
                put("isCompleted", o.isCompleted)
                put("isCancelled", o.isCancelled)
                put("displayOrderId", o.displayOrderId)
                put("timerStartedAtMs", o.timerStartedAtMs)
            })
        }
        val bytes = arr.toString().toByteArray(Charsets.UTF_8)
        var output: java.io.FileOutputStream? = null
        try {
            output = ordersAtomicFile.startWrite()
            output.write(bytes)
            ordersAtomicFile.finishWrite(output)
        } catch (error: Exception) {
            output?.let { ordersAtomicFile.failWrite(it) }
            throw error
        }
    }

    private fun savePeriodsToDisk() {
        val arr = JSONArray()
        periods.forEach { p ->
            arr.put(JSONObject().apply {
                put("periodId", p.periodId)
                put("label", p.label)
                put("startMs", p.startMs)
                put("endMs", p.endMs)
                put("orderCount", p.orderCount)
                put("totalFare", p.totalFare)
                put("onlineHours", p.onlineHours)
                put("lawDiffAmount", p.lawDiffAmount)
                p.uePaidAmount?.let { put("uePaidAmount", it) }
                put("isSettled", p.isSettled)
            })
        }
        periodsFile.writeText(arr.toString())
    }

    private fun loadFromDisk() {
        if (ordersFile.exists()) {
            runCatching {
                val arr = JSONArray(ordersAtomicFile.openRead().bufferedReader(Charsets.UTF_8).use { it.readText() })
                for (i in 0 until arr.length()) {
                    val obj = arr.getJSONObject(i)
                    val o = DeliveryOrder(
                        orderId = obj.getString("orderId"),
                        groupId = obj.optString("groupId", obj.getString("orderId")),
                        isStacked = obj.optBoolean("isStacked", false),
                        storeName = obj.optString("storeName", ""),
                        fare = obj.optDouble("fare", 0.0),
                        distanceKm = obj.optDouble("distanceKm", 0.0),
                        ocrMinutes = if (obj.has("ocrMinutes") && !obj.isNull("ocrMinutes")) obj.optDouble("ocrMinutes") else null,
                        bonusAmount = if (obj.has("bonusAmount") && !obj.isNull("bonusAmount")) obj.optDouble("bonusAmount") else null,
                        lawDiffAmount = if (obj.has("lawDiffAmount") && !obj.isNull("lawDiffAmount")) obj.optDouble("lawDiffAmount") else null,
                        cashCollected = obj.optDouble("cashCollected", 0.0),
                        hasCashPayment = obj.optBoolean("hasCashPayment", false),
                        screenshotPath = obj.optString("screenshotPath", ""),
                        createdAtMs = obj.optLong("createdAtMs", 0L),
                        pickedUpAtMs = obj.optLong("pickedUpAtMs", 0L),
                        deliveredAtMs = obj.optLong("deliveredAtMs", 0L),
                        isCompleted = obj.optBoolean("isCompleted", false),
                        isCancelled = obj.optBoolean("isCancelled", false),
                        displayOrderId = obj.optString("displayOrderId", obj.getString("orderId")),
                        timerStartedAtMs = obj.optLong("timerStartedAtMs", obj.optLong("createdAtMs", 0L))
                    )
                    orders[o.orderId] = o
                }
            }
        }
        if (periodsFile.exists()) {
            runCatching {
                val arr = JSONArray(periodsFile.readText())
                for (i in 0 until arr.length()) {
                    val obj = arr.getJSONObject(i)
                    periods.add(
                        BiweeklyPeriod(
                            periodId = obj.getString("periodId"),
                            label = obj.getString("label"),
                            startMs = obj.optLong("startMs", 0L),
                            endMs = obj.optLong("endMs", 0L),
                            orderCount = obj.optInt("orderCount", 0),
                            totalFare = obj.optDouble("totalFare", 0.0),
                            onlineHours = obj.optDouble("onlineHours", 0.0),
                            lawDiffAmount = obj.optDouble("lawDiffAmount", 0.0),
                            isSettled = obj.optBoolean("isSettled", false),
                            uePaidAmount = if (obj.has("uePaidAmount") && !obj.isNull("uePaidAmount")) obj.optDouble("uePaidAmount") else null
                        )
                    )
                }
            }
        }
    }
}
