package com.city16011.deliverytracker

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Settings
import androidx.core.content.ContextCompat

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        if (action != Intent.ACTION_BOOT_COMPLETED && action != Intent.ACTION_MY_PACKAGE_REPLACED) return

        if (Settings.canDrawOverlays(context)) {
            ContextCompat.startForegroundService(
                context,
                Intent(context, OverlayService::class.java)
            )
        }

        val prefs = context.getSharedPreferences("ai_background_guard", Context.MODE_PRIVATE)
        val monitorWasEnabled = prefs.getBoolean("ocr_monitor_enabled", false)

        // 更新後一律通知懸浮球服務執行一次監聽狀態檢查：
        // 已啟用者由下方恢復；尚未啟用者由 OverlayService 語音提醒。
        if (action == Intent.ACTION_MY_PACKAGE_REPLACED && Settings.canDrawOverlays(context)) {
            ContextCompat.startForegroundService(
                context,
                Intent(context, OverlayService::class.java).apply {
                    this.action = OverlayService.ACTION_POST_UPDATE_CHECK
                }
            )
        }

        if (!monitorWasEnabled) return

        val permission = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            android.Manifest.permission.READ_MEDIA_IMAGES
        } else {
            android.Manifest.permission.READ_EXTERNAL_STORAGE
        }
        if (ContextCompat.checkSelfPermission(context, permission) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            ContextCompat.startForegroundService(
                context,
                Intent(context, AutoScreenshotOcrService::class.java)
            )
        }
    }
}
