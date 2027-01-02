package com.city16011.deliverytracker

import android.Manifest
import android.app.Activity
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.widget.Toast
import androidx.core.content.ContextCompat
import java.util.Locale

/**
 * APP 每次建立新的前景工作階段時執行一次。
 * 每個功能各自檢查，新增模組時可在此擴充，不要求 APP 長時間停留前景。
 * 不啟動麥克風、不建立收音工作階段。
 */
internal object StartupSelfCheck {
    private const val PREFS = "ai_background_guard"
    private const val KEY_OCR_ENABLED = "ocr_monitor_enabled"
    private const val KEY_OCR_ACTIVE = "ocr_monitor_active"
    private const val KEY_OCR_HEARTBEAT = "ocr_monitor_heartbeat_ms"
    private const val KEY_OVERLAY_HEARTBEAT = "overlay_service_heartbeat_ms"
    private const val KEY_OVERLAY_ATTACHED = "overlay_service_attached"
    private const val KEY_VOICE_GESTURE_READY = "voice_ball_gesture_ready"
    internal const val KEY_CORE_READY = "local_ai_core_ready"
    internal const val KEY_CORE_CHECKED_AT = "local_ai_core_checked_at_ms"
    private const val HEALTHY_WINDOW_MS = 45_000L

    data class Snapshot(
        val overlayHealthy: Boolean,
        val ocrHealthy: Boolean
    )

    fun capture(context: Context): Snapshot {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        return Snapshot(
            overlayHealthy = prefs.getBoolean(KEY_OVERLAY_ATTACHED, false) &&
                now - prefs.getLong(KEY_OVERLAY_HEARTBEAT, 0L) < 8_000L,
            ocrHealthy = prefs.getBoolean(KEY_OCR_ACTIVE, false) &&
                now - prefs.getLong(KEY_OCR_HEARTBEAT, 0L) < HEALTHY_WINDOW_MS
        )
    }

    fun run(activity: Activity, snapshot: Snapshot?) {
        val context = activity.applicationContext
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        val previous = snapshot ?: capture(context)
        val problems = mutableListOf<String>()
        val recovered = mutableListOf<String>()

        val overlayPermission = Settings.canDrawOverlays(context)
        val overlayWasHealthy = previous.overlayHealthy
        if (overlayPermission) {
            runCatching {
                ContextCompat.startForegroundService(
                    context,
                    Intent(context, OverlayService::class.java).apply {
                        action = OverlayService.ACTION_REFRESH
                    }
                )
            }.onFailure {
                android.util.Log.e("StartupSelfCheck", "Overlay service start failed", it)
            }
        } else {
            problems += "V01 尚未授予懸浮窗權限，懸浮球無法顯示"
        }

        val microphoneGranted =
            ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
                android.content.pm.PackageManager.PERMISSION_GRANTED
        if (!microphoneGranted) {
            problems += "V03 麥克風權限未開，語音球無法收音"
        } else if (!SpeechRecognizer.isRecognitionAvailable(context)) {
            problems += "V04 手機沒有可用的系統語音辨識服務"
        } else {
            runCatching {
                SpeechRecognizer.createSpeechRecognizer(context).destroy()
            }.onFailure {
                problems += "V05 系統語音辨識器無法建立"
            }
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val bluetoothGranted =
                ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) ==
                    android.content.pm.PackageManager.PERMISSION_GRANTED
            if (!bluetoothGranted) {
                problems += "B01 藍牙安全帽權限未開，語音會改用手機麥克風"
            } else {
                val adapterAvailable = runCatching {
                    (context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter != null
                }.getOrDefault(false)
                if (!adapterAvailable) {
                    problems += "B02 手機藍牙功能目前不可用，語音會改用手機麥克風"
                }
            }
        }

        val ocrEnabled = prefs.getBoolean(KEY_OCR_ENABLED, false)
        val ocrPermission = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            Manifest.permission.READ_MEDIA_IMAGES
        } else {
            Manifest.permission.READ_EXTERNAL_STORAGE
        }
        val ocrPermissionGranted =
            ContextCompat.checkSelfPermission(context, ocrPermission) ==
                android.content.pm.PackageManager.PERMISSION_GRANTED
        val ocrWasHealthy = previous.ocrHealthy

        if (ocrEnabled) {
            if (!ocrPermissionGranted) {
                problems += "O01 截圖監聽的相簿權限已失效"
            } else {
                runCatching {
                    ContextCompat.startForegroundService(
                        context,
                        Intent(context, AutoScreenshotOcrService::class.java)
                    )
                }.onFailure {
                    android.util.Log.e("StartupSelfCheck", "OCR service start failed", it)
                }
            }
        }

        // 等服務寫入心跳；未恢復時再嘗試一次，最後才回報故障。
        Handler(Looper.getMainLooper()).postDelayed({
            if (!activity.isFinishing && !activity.isDestroyed) {
                fun overlayHealthyAt(time: Long): Boolean =
                    prefs.getBoolean(KEY_OVERLAY_ATTACHED, false) &&
                        time - prefs.getLong(KEY_OVERLAY_HEARTBEAT, 0L) < 8_000L
                fun ocrHealthyAt(time: Long): Boolean =
                    prefs.getBoolean(KEY_OCR_ACTIVE, false) &&
                        time - prefs.getLong(KEY_OCR_HEARTBEAT, 0L) < HEALTHY_WINDOW_MS

                val checkTime = System.currentTimeMillis()
                val overlayHealthy = overlayHealthyAt(checkTime)
                val ocrHealthy = !ocrEnabled || ocrHealthyAt(checkTime)
                if (overlayPermission && !overlayHealthy) {
                    runCatching {
                        ContextCompat.startForegroundService(
                            context,
                            Intent(context, OverlayService::class.java).apply {
                                action = OverlayService.ACTION_REFRESH
                            }
                        )
                    }.onFailure {
                        android.util.Log.e("StartupSelfCheck", "Overlay retry failed", it)
                    }
                }
                if (ocrEnabled && ocrPermissionGranted && !ocrHealthy) {
                    runCatching {
                        ContextCompat.startForegroundService(
                            context,
                            Intent(context, AutoScreenshotOcrService::class.java)
                        )
                    }.onFailure {
                        android.util.Log.e("StartupSelfCheck", "OCR retry failed", it)
                    }
                }

                Handler(Looper.getMainLooper()).postDelayed({
                    if (activity.isFinishing || activity.isDestroyed) return@postDelayed
                    val finalTime = System.currentTimeMillis()
                    val finalOverlayHealthy = overlayHealthyAt(finalTime)
                    val finalOcrHealthy = !ocrEnabled || ocrHealthyAt(finalTime)
                    val coreCheckedRecently = finalTime - prefs.getLong(KEY_CORE_CHECKED_AT, 0L) < 30_000L
                    val coreReady = prefs.getBoolean(KEY_CORE_READY, false)

                    if (overlayPermission && (!coreCheckedRecently || !coreReady)) {
                        problems += "A01 新核心啟動自檢未通過，核心未就緒或心跳逾時"
                    }
                    if (overlayPermission && !finalOverlayHealthy) {
                        problems += "V02 懸浮球服務重試後仍未恢復，請檢查系統背景限制"
                    } else if (overlayPermission && !overlayWasHealthy) {
                        recovered += "懸浮球服務已自動恢復"
                    }
                    if (finalOverlayHealthy && !prefs.getBoolean(KEY_VOICE_GESTURE_READY, false)) {
                        problems += "V06 語音球雙擊入口沒有正常建立"
                    }
                    if (ocrEnabled && !ocrPermissionGranted) {
                        // 相簿權限問題已在前面明確列出。
                    } else if (ocrEnabled && !finalOcrHealthy) {
                        problems += "O03 截圖監聽重試後仍未恢復，請檢查相簿權限及系統背景限制"
                    } else if (ocrEnabled && !ocrWasHealthy) {
                        recovered += "截圖監聽已自動恢復"
                    }

                    val messages = recovered + problems
                    if (messages.isNotEmpty()) {
                        val report = messages.joinToString("。")
                        Toast.makeText(context, "助手自檢：$report", Toast.LENGTH_LONG).show()
                        speakReport(context, report)
                    }
                }, 3_000L)
            }
        }, 2_500L)
    }

    private fun speakReport(context: Context, report: String) {
        var engine: TextToSpeech? = null
        engine = TextToSpeech(context) { status ->
            val tts = engine ?: return@TextToSpeech
            if (status != TextToSpeech.SUCCESS) {
                tts.shutdown()
                return@TextToSpeech
            }
            val languageResult = tts.setLanguage(Locale.TAIWAN)
            if (languageResult == TextToSpeech.LANG_MISSING_DATA ||
                languageResult == TextToSpeech.LANG_NOT_SUPPORTED
            ) {
                tts.setLanguage(Locale.TRADITIONAL_CHINESE)
            }
            tts.speak("助手自我檢查。$report。", TextToSpeech.QUEUE_FLUSH, null, "startup_self_check")
            Handler(Looper.getMainLooper()).postDelayed({ tts.shutdown() }, 15_000L)
        }
    }
}
