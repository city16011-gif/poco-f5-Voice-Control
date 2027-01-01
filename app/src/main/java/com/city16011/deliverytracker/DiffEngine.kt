package com.city16011.deliverytracker

import java.math.BigDecimal
import java.math.RoundingMode
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.roundToInt

data class PeriodStats(
    val orderCount: Int,
    val grossFare: Double,
    val cashCollected: Double,
    val netIncome: Double, // < 0 紅色, >= 0 藍色
    val totalKm: Double,
    val totalLawDiff: Double
)

object DiffEngine {

    private fun isYear116Order(order: DeliveryOrder): Boolean {
        val serviceStartMs = order.timerStartedAtMs.takeIf { it > 0L } ?: order.createdAtMs
        val serviceDate = java.time.Instant.ofEpochMilli(serviceStartMs)
            .atZone(java.time.ZoneId.of("Asia/Taipei"))
            .toLocalDate()
        return !serviceDate.isBefore(java.time.LocalDate.of(2027, 1, 1))
    }

    /** 依接單時間套用年度時薪保障倍率；不再使用 1～6 單級距或疊單倍率。 */
    private fun hourlyGuaranteeRate(isYear116: Boolean): Double =
        if (isYear116) 205.0 * 1.25 else 245.0

    /** 公告範例採四捨五入至小數第一位（HALF_UP）。 */
    private fun roundGuaranteeAmount(amount: Double): Double =
        BigDecimal.valueOf(amount).setScale(1, RoundingMode.HALF_UP).toDouble()

    /** 每公里單價 */
    fun calcRatePerKm(order: DeliveryOrder): Double =
        if (order.distanceKm > 0.0) order.fare / order.distanceKm else 0.0

    /** >= 18 為綠色達標，否則紅色 */
    fun isRateGreen(order: DeliveryOrder, config: LawConfig): Boolean =
        calcRatePerKm(order) >= config.kmGreenThreshold

    /** 專法差額使用的單筆服務時間；統計接單總時間直接共用，不另算一套。 */
    fun calcOrderServiceDurationMs(
        order: DeliveryOrder,
        nowMs: Long = System.currentTimeMillis()
    ): Long {
        val startMs = order.timerStartedAtMs.takeIf { it > 0L } ?: order.createdAtMs
        val endMs = if (order.isCompleted && order.deliveredAtMs > 0L) {
            order.deliveredAtMs
        } else {
            nowMs
        }
        return (endMs - startMs).coerceAtLeast(0L)
    }

    /** 單筆專法差額：每趟依自己的接單時間與服務分鐘數獨立計算。 */
    fun calcOrderLawDiff(
        order: DeliveryOrder,
        config: LawConfig,
        nowMs: Long = System.currentTimeMillis(),
        groupOrderCount: Int = if (order.isStacked) 2 else 1
    ): Double {
        val serviceMinutes = calcOrderServiceDurationMs(order, nowMs) / 60_000.0
        val isYear116 = isYear116Order(order)
        val hourlyRate = hourlyGuaranteeRate(isYear116)
        val minimumPerOrder = if (isYear116) 48.0 else 45.0
        val hourlyGuarantee = roundGuaranteeAmount(serviceMinutes / 60.0 * hourlyRate)
        val legalMinimum = max(minimumPerOrder, hourlyGuarantee)
        val bonusAmount = order.bonusAmount?.takeIf { it > 0.0 } ?: 0.0
        val basePay = max(0.0, order.fare - bonusAmount)
        return max(0.0, legalMinimum - basePay)
    }

    /** 依同一年度倍率估算達到法定基本報酬門檻所需的服務秒數。 */
    fun calcOrderLawDiffThresholdSeconds(
        order: DeliveryOrder,
        groupOrderCount: Int = if (order.isStacked) 2 else 1
    ): Long {
        val isYear116 = isYear116Order(order)
        val hourlyRate = hourlyGuaranteeRate(isYear116)
        val minimumPerOrder = if (isYear116) 48.0 else 45.0
        val bonusAmount = order.bonusAmount?.takeIf { it > 0.0 } ?: 0.0
        val basePay = max(0.0, order.fare - bonusAmount)
        val targetGuarantee = max(minimumPerOrder, basePay)
        val seconds = (targetGuarantee - 0.05).coerceAtLeast(0.0) / hourlyRate * 3600.0
        return ceil(seconds).toLong().coerceAtLeast(0L)
    }

    /** 總累計專法差額 = settledLawDiffTotal + sum(activeLawDiffMap)，送達不歸零 */
    fun calcTotalLawDiffBadge(store: OrderStore): Int {
        val config = store.getLawConfig()
        val activeOrders = store.getActiveOrders()
        val allOrders = store.getAllOrders()
        val activeSum = activeOrders.sumOf { order ->
            val groupCount = allOrders.count {
                if (order.groupId.isBlank()) it.orderId == order.orderId else it.groupId == order.groupId
            }
            calcOrderLawDiff(order, config, groupOrderCount = groupCount)
        }
        return (store.settledLawDiffTotal + activeSum).roundToInt().coerceIn(0, 9999)
    }

    /** 淨額 = 總額 - 手動收取現金（負數紅字、正數藍字） */
    fun calcNetIncome(orders: List<DeliveryOrder>): Double =
        orders.sumOf { it.fare } - orders.sumOf { it.cashCollected }

    /** 統計頁今 / 週 / 月彙總 */
    fun summarize(orders: List<DeliveryOrder>, config: LawConfig): PeriodStats {
        val gross = orders.sumOf { it.fare }
        val cash = orders.sumOf { it.cashCollected }
        return PeriodStats(
            orderCount = orders.size,
            grossFare = gross,
            cashCollected = cash,
            netIncome = gross - cash,
            totalKm = orders.sumOf { it.distanceKm },
            totalLawDiff = orders.sumOf { order ->
                val groupCount = orders.count {
                    if (order.groupId.isBlank()) it.orderId == order.orderId else it.groupId == order.groupId
                }
                calcOrderLawDiff(order, config, groupOrderCount = groupCount)
            }
        )
    }
}
