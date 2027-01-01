package com.city16011.deliverytracker

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.util.Log
import java.io.File
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.temporal.ChronoUnit

object AutoBackupScheduler {
    private const val PREFS = "auto_backup_settings"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_INTERVAL_DAYS = "interval_days"
    private const val KEY_DUE_AT = "due_at_ms"
    private const val ACTION_AUTO_BACKUP = "com.city16011.deliverytracker.action.AUTO_BACKUP"
    private const val ACTION_MONTHLY_SCREENSHOT_CLEANUP =
        "com.city16011.deliverytracker.action.MONTHLY_SCREENSHOT_CLEANUP"
    private const val ACTION_CLOUD_ARCHIVE =
        "com.city16011.deliverytracker.action.CLOUD_ARCHIVE"
    private const val REQUEST_CODE = 73021
    private const val CLEANUP_REQUEST_CODE = 73022
    private const val CLOUD_ARCHIVE_REQUEST_CODE = 73023
    private const val CLEANUP_PREFS = "monthly_screenshot_cleanup"
    private const val KEY_CLEANUP_DUE_AT = "due_at_ms"
    private const val DAY_MS = 24L * 60L * 60L * 1000L
    private val BIWEEKLY_ANCHOR = LocalDate.of(2026, 11, 9)
    private val TAIPEI_ZONE = ZoneId.of("Asia/Taipei")

    fun isEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_ENABLED, false)

    fun getIntervalDays(context: Context): Int =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getInt(KEY_INTERVAL_DAYS, 7).takeIf { it in listOf(1, 7, 14) } ?: 7

    fun enable(context: Context, intervalDays: Int) {
        require(intervalDays in listOf(1, 7, 14))
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        val dueAt = if (intervalDays == 14) {
            nextBiweeklyBoundary(now, includeCurrentCycleStart = true)
        } else {
            now + intervalDays * DAY_MS
        }
        prefs.edit()
            .putBoolean(KEY_ENABLED, true)
            .putInt(KEY_INTERVAL_DAYS, intervalDays)
            .putLong(KEY_DUE_AT, dueAt)
            .apply()
        schedule(context, dueAt)
    }

    fun disable(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putBoolean(KEY_ENABLED, false)
            .remove(KEY_DUE_AT)
            .apply()
        alarmPendingIntent(context)?.let {
            (context.getSystemService(Context.ALARM_SERVICE) as AlarmManager).cancel(it)
            it.cancel()
        }
    }

    fun restoreAfterBoot(context: Context) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (prefs.getBoolean(KEY_ENABLED, false)) {
            val dueAt = prefs.getLong(KEY_DUE_AT, 0L).takeIf { it > 0L }
                ?: nextDueAt(System.currentTimeMillis(), getIntervalDays(context))
            prefs.edit().putLong(KEY_DUE_AT, dueAt).apply()
            schedule(context, dueAt)
        }
        ensureMonthlyScreenshotCleanupScheduled(context)
    }

    fun ensureMonthlyScreenshotCleanupScheduled(context: Context) {
        scheduleQuarterlyCloudArchive(context)
        val prefs = context.getSharedPreferences(CLEANUP_PREFS, Context.MODE_PRIVATE)
        val storedDueAt = prefs.getLong(KEY_CLEANUP_DUE_AT, 0L)
        if (storedDueAt > 0L) {
            scheduleCleanup(context, storedDueAt)
            return
        }
        val firstDue = ZonedDateTime.of(2027, 2, 1, 4, 0, 0, 0, TAIPEI_ZONE)
        val now = ZonedDateTime.now(TAIPEI_ZONE)
        val due = if (now.isBefore(firstDue)) firstDue else nextMonthlyCleanup(now)
        val dueAt = due.toInstant().toEpochMilli()
        prefs.edit().putLong(KEY_CLEANUP_DUE_AT, dueAt).apply()
        File(context.filesDir, "screenshots/delete_queue").mkdirs()
        scheduleCleanup(context, dueAt)
    }

    fun runMonthlyScreenshotCleanup(context: Context) {
        val prefs = context.getSharedPreferences(CLEANUP_PREFS, Context.MODE_PRIVATE)
        val dueAt = prefs.getLong(KEY_CLEANUP_DUE_AT, 0L)
        if (dueAt <= 0L) {
            ensureMonthlyScreenshotCleanupScheduled(context)
            return
        }
        val dueDate = java.time.Instant.ofEpochMilli(dueAt).atZone(TAIPEI_ZONE).toLocalDate()
        val firstRunDate = LocalDate.of(2027, 2, 1)
        val startDate = if (dueDate == firstRunDate) {
            LocalDate.of(2026, 12, 22)
        } else {
            dueDate.minusMonths(1).withDayOfMonth(1)
        }
        val endDate = dueDate
        val queueDir = File(context.filesDir, "screenshots/delete_queue")
        queueDir.mkdirs()
        queueDir.listFiles()?.forEach { file ->
            if (file.isFile) {
                val modifiedDate = java.time.Instant.ofEpochMilli(file.lastModified())
                    .atZone(TAIPEI_ZONE).toLocalDate()
                if (!modifiedDate.isBefore(startDate) && modifiedDate.isBefore(endDate)) {
                    runCatching { file.delete() }
                        .onFailure { Log.e("ScreenshotCleanup", "Unable to delete queued image: ${file.name}", it) }
                }
            }
        }
        val nextDueAt = nextMonthlyCleanup(
            dueDate.plusDays(1).atStartOfDay(TAIPEI_ZONE)
        ).toInstant().toEpochMilli()
        prefs.edit().putLong(KEY_CLEANUP_DUE_AT, nextDueAt).apply()
        scheduleCleanup(context, nextDueAt)
    }

    private fun nextMonthlyCleanup(from: ZonedDateTime): ZonedDateTime {
        var candidate = from.withDayOfMonth(1).withHour(4).withMinute(0).withSecond(0).withNano(0)
        if (!candidate.isAfter(from)) candidate = candidate.plusMonths(1)
        return candidate
    }

    fun scheduleQuarterlyCloudArchive(context: Context) {
        val triggerAt = nextQuarterBoundary(ZonedDateTime.now(TAIPEI_ZONE)).toInstant().toEpochMilli()
        val intent = Intent(context, AutoBackupAlarmReceiver::class.java).apply {
            action = ACTION_CLOUD_ARCHIVE
        }
        val pendingIntent = PendingIntent.getBroadcast(
            context,
            CLOUD_ARCHIVE_REQUEST_CODE,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        alarmManager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pendingIntent)
    }

    private fun nextQuarterBoundary(from: ZonedDateTime): ZonedDateTime {
        val quarterStartMonth = ((from.monthValue - 1) / 3) * 3 + 1
        val thisQuarterStart = from.withMonth(quarterStartMonth)
            .withDayOfMonth(1).withHour(4).withMinute(0).withSecond(0).withNano(0)
        return thisQuarterStart.plusMonths(3)
    }

    fun runScheduledCloudArchive(context: Context, pendingResult: BroadcastReceiver.PendingResult) {
        val appContext = context.applicationContext
        try {
            val folderUri = CloudArchiveManager.getSavedFolderUri(appContext)
            val store = OrderStore(appContext)
            val expiredOrders = store.getExpiredCompletedOrders()
            if (folderUri == null || expiredOrders.isEmpty()) {
                scheduleQuarterlyCloudArchive(appContext)
                pendingResult.finish()
                return
            }
            if (!CloudArchiveManager.tryBeginArchive(appContext)) {
                scheduleQuarterlyCloudArchive(appContext)
                pendingResult.finish()
                return
            }

            Thread {
                val result = CloudArchiveManager.uploadExpiredOrders(appContext, folderUri, expiredOrders)
                Handler(Looper.getMainLooper()).post {
                    CloudArchiveManager.finishArchive(appContext)
                    result.onSuccess { archiveName ->
                        val removed = store.removeArchivedCompletedOrders(expiredOrders)
                        Log.i("CloudArchive", "Verified $archiveName; removed $removed local orders")
                    }.onFailure { error ->
                        Log.e("CloudArchive", "Cloud archive failed; local orders retained", error)
                    }
                    scheduleQuarterlyCloudArchive(appContext)
                    pendingResult.finish()
                }
            }.start()
        } catch (error: Exception) {
            CloudArchiveManager.finishArchive(appContext)
            Log.e("CloudArchive", "Unable to start cloud archive", error)
            scheduleQuarterlyCloudArchive(appContext)
            pendingResult.finish()
        }
    }

    private fun scheduleCleanup(context: Context, triggerAtMs: Long) {
        val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val intent = Intent(context, AutoBackupAlarmReceiver::class.java).apply {
            action = ACTION_MONTHLY_SCREENSHOT_CLEANUP
        }
        val pendingIntent = PendingIntent.getBroadcast(
            context,
            CLEANUP_REQUEST_CODE,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        alarmManager.setAndAllowWhileIdle(
            AlarmManager.RTC_WAKEUP,
            triggerAtMs.coerceAtLeast(System.currentTimeMillis() + 1000L),
            pendingIntent
        )
    }

    fun runScheduledBackup(context: Context) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (!prefs.getBoolean(KEY_ENABLED, false)) return

        val now = System.currentTimeMillis()
        val dueAt = prefs.getLong(KEY_DUE_AT, 0L)
        if (dueAt > now) {
            schedule(context, dueAt)
            return
        }

        val intervalDays = getIntervalDays(context)
        val nextDueAt = nextDueAt(now, intervalDays)
        prefs.edit().putLong(KEY_DUE_AT, nextDueAt).apply()
        schedule(context, nextDueAt)

        runCatching {
            BackupManager(context.applicationContext).exportAllBackup(
                OrderStore(context.applicationContext)
            ).getOrThrow()
        }.onFailure {
            Log.e("AutoBackup", "Scheduled backup failed", it)
        }
    }

    private fun nextDueAt(now: Long, intervalDays: Int): Long =
        if (intervalDays == 14) {
            nextBiweeklyBoundary(now, includeCurrentCycleStart = false)
        } else {
            now + intervalDays * DAY_MS
        }

    // 與設定頁雙週結算相同：以 2026/11/09 為起點，每 14 天切換一期。
    private fun nextBiweeklyBoundary(now: Long, includeCurrentCycleStart: Boolean): Long {
        val zone = ZoneId.systemDefault()
        val today = LocalDate.now(zone)
        val daysFromAnchor = ChronoUnit.DAYS.between(BIWEEKLY_ANCHOR, today)
        val cycleStartDate = BIWEEKLY_ANCHOR.plusDays(Math.floorDiv(daysFromAnchor, 14L) * 14L)
        val nextDate = if (includeCurrentCycleStart && today == cycleStartDate) {
            cycleStartDate
        } else {
            cycleStartDate.plusDays(14)
        }
        return nextDate.atStartOfDay(zone).toInstant().toEpochMilli()
    }

    private fun schedule(context: Context, triggerAtMs: Long) {
        val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val pendingIntent = alarmPendingIntent(context) ?: return
        alarmManager.setAndAllowWhileIdle(
            AlarmManager.RTC_WAKEUP,
            triggerAtMs.coerceAtLeast(System.currentTimeMillis() + 1000L),
            pendingIntent
        )
    }

    private fun alarmPendingIntent(context: Context): PendingIntent? {
        val intent = Intent(context, AutoBackupAlarmReceiver::class.java).apply {
            action = ACTION_AUTO_BACKUP
        }
        return PendingIntent.getBroadcast(
            context,
            REQUEST_CODE,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }
}

class AutoBackupAlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        when (intent?.action) {
            "com.city16011.deliverytracker.action.MONTHLY_SCREENSHOT_CLEANUP" ->
                AutoBackupScheduler.runMonthlyScreenshotCleanup(context.applicationContext)
            "com.city16011.deliverytracker.action.CLOUD_ARCHIVE" ->
                AutoBackupScheduler.runScheduledCloudArchive(context.applicationContext, goAsync())
            else -> AutoBackupScheduler.runScheduledBackup(context.applicationContext)
        }
    }
}

class AutoBackupBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action == Intent.ACTION_BOOT_COMPLETED) {
            AutoBackupScheduler.restoreAfterBoot(context.applicationContext)
        }
    }
}
