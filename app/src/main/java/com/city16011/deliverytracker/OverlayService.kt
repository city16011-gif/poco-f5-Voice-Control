package com.city16011.deliverytracker

import android.app.AlertDialog
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.pm.ServiceInfo
import android.util.Log
import android.speech.SpeechRecognizer
import android.speech.RecognizerIntent
import android.speech.RecognitionListener
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Path
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Shader
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.text.InputType
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import java.io.File
import java.util.Calendar
import java.text.SimpleDateFormat
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt
import com.city16011.localai.Intent as LocalAiIntent
import com.city16011.localai.ParsedReportQuery
import com.city16011.localai.ReportMetric

class OverlayService : Service() {

    private lateinit var windowManager: WindowManager
    private lateinit var store: OrderStore

    private var root: LinearLayout? = null
    private var bubble: LinearLayout? = null
    private var bubbleCount: TextView? = null
    private var bubbleStack: TextView? = null
    private var bubbleCash: TextView? = null
    private var bubbleDiffBadge: TextView? = null
    private var idleBlueSweepDrawable: IdlePurpleRedSweepDrawable? = null
    private var idleBlueSweepActive = false
    private var voiceBallActive = false
    private var voiceBallOffsetApplied = false
    private var voiceBallDrawable: android.graphics.drawable.Drawable? = null
    private var textToSpeech: TextToSpeech? = null
    private var voiceAssistantCore: VoiceAssistantCore? = null
    private var ttsReady = false
    private var speechRecognizer: SpeechRecognizer? = null
    private var voiceCaptureActive = false
    private var voiceReadyForSpeech = false
    private var voiceRestartAttempts = 0
    private var voiceColdStartRetryUsed = false
    private var voiceLanguageFallbackUsed = false
    private var voiceUseSystemRecognizer = false
    private var voiceStartAttemptAtMs = 0L
    private var voiceConversationActive = false
    private var voiceSpeechDetected = false
    private var voiceIdleDeadlineMs = 0L
    private val voiceIdleTimeout = Runnable { if (voiceConversationActive && !voiceSpeechDetected) endVoiceConversation() }
    private var microphoneForegroundEnabled = false
    private var voiceAudioManager: AudioManager? = null
    private var previousAudioMode: Int? = null
    private var previousCommunicationDevice: AudioDeviceInfo? = null
    private var bluetoothScoStarted = false
    private var voiceRouteAwaitingTts = false
    private var pendingAiSpeech: String? = null
    private var pendingAiSpeechContinueConversation = false
    private var aiSpeechActive = false
    @Volatile private var speechPulseAtMs = 0L
    @Volatile private var speechPulseStrength = 0f
    private var lastHealthCheckMs = 0L
    private var lastOcrRestartAttemptMs = 0L
    private var ocrFailureAnnounced = false
    private var pendingIdleTap: Runnable? = null
    private data class PendingCashWrite(val orderId: String, val amount: Double, val ordinal: Int, val createdAtMs: Long)
    private var pendingCashWrite: PendingCashWrite? = null
    private val pendingCashTimeout = Runnable {
        val hadPendingWrite = pendingCashWrite != null
        pendingCashWrite = null
        voiceAssistantCore?.cancelPendingCashWrite()
        if (hadPendingWrite && voiceConversationActive) {
            speakAiMessage("操作確認已逾時，沒有寫入。", continueConversation = true)
        }
    }
    private val voiceBallTick = object : Runnable {
        override fun run() {
            if (!voiceBallActive) return
            voiceBallDrawable?.invalidateSelf()
            handler.postDelayed(this, 16L)
        }
    }
    private val voiceBallTimeout = Runnable {
        stopVoiceCapture()
        stopVoiceBall()
        updateBallValues()
    }
    private val idleBlueSweepTick = object : Runnable {
        override fun run() {
            if (!idleBlueSweepActive) return
            idleBlueSweepDrawable?.invalidateSelf()
            handler.postDelayed(this, 16L)
        }
    }
    private var panelHeader: LinearLayout? = null
    private var panelBadge: TextView? = null
    private var scroll: ScrollView? = null
    private var content: LinearLayout? = null
    private val previewBitmaps = ArrayList<Bitmap>()
    private var windowParams: WindowManager.LayoutParams? = null
    private var imagePopup: ImageView? = null

    private var attached = false
    private var appIsVisible = false
    private var expanded = false
    private var lastSignature = ""
    private var ocrPreviewActive = false
    private var ocrPreviewStacked = false
    private data class LawDiffViewTag(val order: DeliveryOrder, val groupOrderCount: Int)

    private var dragDownX = 0f
    private var dragDownY = 0f
    private var dragStartX = 0
    private var dragStartY = 0
    private var dragMoved = false
    private var ballDownX = 0f
    private var ballDownY = 0f
    private var ballStartX = 0
    private var ballStartY = 0
    private var ballMoved = false

    private val handler = Handler(Looper.getMainLooper())
    private var isDaytime = true
    private val tick = object : Runnable {
        override fun run() {
            isDaytime = isTaiwanDaytime()
            updateTimers()
            updateBallValues()
            refreshOverlay()
            val heartbeatAt = System.currentTimeMillis()
            val coreReady = runCatching { voiceAssistantCore?.isReady() == true }.getOrDefault(false)
            getSharedPreferences(AI_GUARD_PREFS, MODE_PRIVATE).edit()
                .putLong(KEY_OVERLAY_HEARTBEAT_MS, heartbeatAt)
                .putBoolean(KEY_OVERLAY_ATTACHED, root?.isAttachedToWindow == true)
                .putBoolean(StartupSelfCheck.KEY_CORE_READY, coreReady)
                .putLong(StartupSelfCheck.KEY_CORE_CHECKED_AT, heartbeatAt)
                .apply()
            checkAiBackgroundHealth()
            handler.postDelayed(this, 1000L)
        }
    }

    override fun onCreate() {
        super.onCreate()
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        store = OrderStore(applicationContext)
        voiceAssistantCore = VoiceAssistantCore().also { core ->
            val coreReady = runCatching { core.start() }.getOrDefault(false)
            getSharedPreferences("ai_background_guard", MODE_PRIVATE).edit()
                .putBoolean(StartupSelfCheck.KEY_CORE_READY, coreReady)
                .putLong(StartupSelfCheck.KEY_CORE_CHECKED_AT, System.currentTimeMillis())
                .apply()
            if (!coreReady) Log.e("VoiceAssistantCore", "Local-AI core startup check failed")
        }
        initializeAiSpeech()
        appIsVisible = getSharedPreferences("overlay_visibility", MODE_PRIVATE)
            .getBoolean("app_visible", false)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                buildNotification(),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else {
            startForeground(NOTIFICATION_ID, buildNotification())
        }
        isDaytime = isTaiwanDaytime()
        ensureOverlay()
        handler.post(tick)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                detachSafely()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_HIDE -> {
                appIsVisible = true
                promoteMicrophoneForegroundIfEligible()
                dismissImagePopup()
                root?.visibility = View.GONE
            }
            ACTION_SHOW -> {
                appIsVisible = false
                root?.visibility = View.VISIBLE
                refreshOverlay()
            }
            ACTION_AI_SPEAK -> {
                val message = intent.getStringExtra(EXTRA_AI_SPEAK_TEXT).orEmpty()
                if (message.isNotBlank()) speakAiMessage(message)
            }
            ACTION_RUN_SELF_DIAGNOSTIC -> runFullSelfDiagnostic(openPage = true)
            ACTION_POST_UPDATE_CHECK -> {
                handler.postDelayed({
                    val prefs = getSharedPreferences(AI_GUARD_PREFS, MODE_PRIVATE)
                    if (!prefs.getBoolean(KEY_OCR_MONITOR_ENABLED, false)) {
                        speakAiMessage("外送助手已更新。截圖監聽尚未開啟，請進入外送助手主畫面，按下截圖監聽啟用。")
                    }
                }, 1_500L)
            }
            ACTION_OCR_PREVIEW -> {
                ocrPreviewActive = true
                ocrPreviewStacked = intent.getBooleanExtra(EXTRA_OCR_PREVIEW_STACKED, false)
                ensureOverlay()
                updateBallValues()
            }
            ACTION_OCR_ORDER_EVENT -> {
                val orderId = intent.getStringExtra(EXTRA_OCR_ORDER_ID).orEmpty()
                val hasCash = intent.getBooleanExtra(EXTRA_OCR_HAS_CASH, false)
                val cashCollected = intent.getDoubleExtra(EXTRA_OCR_CASH_COLLECTED, 0.0)
                val fare = intent.getDoubleExtra(EXTRA_OCR_FARE, 0.0)
                val distanceKm = intent.getDoubleExtra(EXTRA_OCR_DISTANCE_KM, 0.0)
                val ocrMinutes = if (intent.hasExtra(EXTRA_OCR_MINUTES)) {
                    intent.getDoubleExtra(EXTRA_OCR_MINUTES, 0.0)
                } else null
                val core = voiceAssistantCore
                if (core == null) {
                    Log.e("LocalAiOcrBridge", "OCR event received but Local-AI core is unavailable")
                } else {
                    val reminder = runCatching {
                        core.observeOcrOrder(orderId, hasCash, cashCollected, fare, distanceKm, ocrMinutes)
                    }.onFailure {
                        Log.e("LocalAiOcrBridge", "Local-AI core rejected OCR order event", it)
                    }.getOrNull()
                    if (!reminder.isNullOrBlank()) speakAiMessage(reminder)
                }
            }
            ACTION_REFRESH -> {
                ocrPreviewActive = false
                ocrPreviewStacked = false
                ensureOverlay()
                lastSignature = ""
                refreshOverlay()
                updateBallValues()
            }
            else -> {
                ensureOverlay()
                refreshOverlay()
            }
        }
        return START_STICKY
    }


    /**
     * 背景守護：只監控使用者曾啟用過的 OCR 監聽。
     * 以 OCR 服務心跳判斷存活，異常時嘗試恢復並透過懸浮球語音提醒。
     */
    private fun checkAiBackgroundHealth() {
        val now = System.currentTimeMillis()
        if (now - lastHealthCheckMs < 15_000L) return
        lastHealthCheckMs = now

        val prefs = getSharedPreferences(AI_GUARD_PREFS, MODE_PRIVATE)
        if (!prefs.getBoolean(KEY_OCR_MONITOR_ENABLED, false)) return

        val permission = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            android.Manifest.permission.READ_MEDIA_IMAGES
        } else {
            android.Manifest.permission.READ_EXTERNAL_STORAGE
        }
        if (checkSelfPermission(permission) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            if (!ocrFailureAnnounced || now - lastOcrRestartAttemptMs > 10 * 60_000L) {
                speakAiMessage("相簿照片權限已失效，截圖監聽無法運作，請重新授權")
                ocrFailureAnnounced = true
                lastOcrRestartAttemptMs = now
            }
            return
        }

        val heartbeatMs = prefs.getLong(KEY_OCR_HEARTBEAT_MS, 0L)
        val isHealthy = heartbeatMs > 0L && now - heartbeatMs < 45_000L
        if (isHealthy) {
            if (ocrFailureAnnounced) {
                speakAiMessage("截圖監聽已恢復")
                ocrFailureAnnounced = false
            }
            return
        }

        if (now - lastOcrRestartAttemptMs >= 30_000L) {
            lastOcrRestartAttemptMs = now
            runCatching {
                ContextCompat.startForegroundService(
                    this,
                    Intent(this, AutoScreenshotOcrService::class.java)
                )
            }
        }
        if (!ocrFailureAnnounced) {
            speakAiMessage("截圖監聽中斷，助手正在嘗試恢復")
            ocrFailureAnnounced = true
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    /**
     * 使用者在主畫面前景啟動懸浮球時，將既有服務升級為 microphone FGS。
     * 此處只建立前景服務資格，不啟動 SpeechRecognizer、不開啟麥克風。
     */
    private fun promoteMicrophoneForegroundIfEligible() {
        if (microphoneForegroundEnabled) return
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            Log.w("VoiceCapture", "Microphone FGS not promoted: RECORD_AUDIO not granted")
            return
        }

        val foregroundTypes = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE or
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        } else {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        }

        runCatching {
            ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                buildNotification(),
                foregroundTypes
            )
            microphoneForegroundEnabled = true
            Log.i("VoiceCapture", "OverlayService promoted to microphone FGS while app is visible")
        }.onFailure {
            Log.e("VoiceCapture", "Unable to promote OverlayService to microphone FGS", it)
            reportVoiceDiagnostic("V09", "麥克風前景服務升級失敗", it)
        }
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        handler.removeCallbacks(tick)
        stopIdleBlueSweep()
        stopVoiceCapture()
        stopVoiceBall()
        detachSafely()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        handler.removeCallbacks(tick)
        stopIdleBlueSweep()
        stopVoiceCapture()
        stopVoiceBall()
        voiceAssistantCore?.stop()
        voiceAssistantCore = null
        textToSpeech?.stop()
        textToSpeech?.shutdown()
        textToSpeech = null
        getSharedPreferences(AI_GUARD_PREFS, MODE_PRIVATE).edit()
            .putBoolean(KEY_OVERLAY_ATTACHED, false)
            .putBoolean(KEY_VOICE_GESTURE_READY, false)
            .apply()
        detachSafely()
        super.onDestroy()
    }

    private fun ensureOverlay() {
        if (!Settings.canDrawOverlays(this)) return
        if (root != null && (attached || root?.isAttachedToWindow == true)) return

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.TOP or Gravity.START
            setPadding(0, 0, 0, 0)
            elevation = dp(12).toFloat()
        }

        val stackLabel = TextView(this).apply {
            text = "夾疊"
            gravity = Gravity.CENTER
            setTextColor(Color.rgb(255, 183, 77))
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            includeFontPadding = false
            setPadding(0, 0, 0, 0)
            background = null
            visibility = View.GONE
        }
        val cashLabel = TextView(this).apply {
            gravity = Gravity.CENTER
            setTextColor(Color.rgb(85, 230, 193))
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            includeFontPadding = false
            setPadding(0, 0, 0, 0)
            background = null
            visibility = View.GONE
        }

        val ball = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(9), dp(7), dp(9), dp(7))
            background = bubbleBlueBackground(false)
            layoutParams = LinearLayout.LayoutParams(dp(66), dp(64))
        }
        val labelsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        labelsRow.addView(stackLabel, LinearLayout.LayoutParams(-2, -2).apply {
            marginEnd = dp(1)
        })
        labelsRow.addView(cashLabel, LinearLayout.LayoutParams(-2, -2))
        ball.addView(labelsRow, LinearLayout.LayoutParams(-1, -2))
        val count = TextView(this).apply {
            text = "0"
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 1
            includeFontPadding = false
        }
        ball.addView(count, LinearLayout.LayoutParams(-1, -2))
        ball.setOnTouchListener(createBallTouchListener())
        getSharedPreferences(AI_GUARD_PREFS, MODE_PRIVATE).edit()
            .putBoolean(KEY_VOICE_GESTURE_READY, true)
            .apply()
        container.addView(ball, LinearLayout.LayoutParams(-2, -2).apply {
            gravity = Gravity.CENTER_HORIZONTAL
        })

        val diffBadge = TextView(this).apply {
            gravity = Gravity.CENTER
            setTextColor(Color.rgb(255, 229, 138))
            textSize = 17f
            typeface = Typeface.DEFAULT_BOLD
            includeFontPadding = false
            setPadding(0, 0, 0, 0)
            background = null
            visibility = View.GONE
        }
        ball.addView(diffBadge, LinearLayout.LayoutParams(-2, -2).apply {
            topMargin = dp(2)
        })

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(7), dp(8), dp(7))
            background = rounded(Color.rgb(25, 35, 52), Color.rgb(59, 82, 117), 12)
        }
        val panelTitle = TextView(this).apply {
            text = "進行中訂單"
            setTextColor(Color.WHITE)
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
        }
        header.addView(panelTitle, LinearLayout.LayoutParams(0, -2, 1f))
        val stackBadge = makeBadge("夾疊", Color.rgb(146, 64, 14))
        header.addView(stackBadge)
        val collapse = makeButton("收合", Color.rgb(55, 65, 81))
        header.addView(collapse, LinearLayout.LayoutParams(dp(56), ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = dp(6) })
        collapse.setOnClickListener { setExpanded(false) }
        header.setOnTouchListener(createPanelDragListener())
        container.addView(header, LinearLayout.LayoutParams(dp(328), -2))
        header.visibility = View.GONE

        val scrollView = object : ScrollView(this) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val maxHeight = (resources.displayMetrics.heightPixels - dp(150)).coerceAtLeast(dp(180))
                super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(maxHeight, MeasureSpec.AT_MOST))
            }
        }.apply {
            isFillViewport = true
            clipToPadding = false
            setPadding(0, 0, 0, 0)
        }
        val cards = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(8), dp(3), dp(8), dp(10))
        }
        scrollView.addView(cards)
        container.addView(scrollView, LinearLayout.LayoutParams(dp(328), -2))
        scrollView.visibility = View.GONE

        container.visibility = if (appIsVisible) View.GONE else View.VISIBLE

        val params = WindowManager.LayoutParams(
            dp(66), WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = (resources.displayMetrics.widthPixels - dp(78)).coerceAtLeast(0)
            y = dp(180)
        }

        runCatching {
            windowManager.addView(container, params)
            root = container
            bubble = ball
            bubbleCount = count
            bubbleStack = stackLabel
            bubbleCash = cashLabel
            bubbleDiffBadge = diffBadge
            panelHeader = header
            panelBadge = stackBadge
            scroll = scrollView
            content = cards
            windowParams = params
            attached = true
            updateBallValues()
            refreshOverlay()
        }.onFailure {
            root = null
            attached = false
        }
    }

    private fun createBallTouchListener() = View.OnTouchListener { _, event ->
        val params = windowParams ?: return@OnTouchListener false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                ballDownX = event.rawX
                ballDownY = event.rawY
                ballStartX = params.x
                ballStartY = params.y
                ballMoved = false
                true
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = (event.rawX - ballDownX).toInt()
                val dy = (event.rawY - ballDownY).toInt()
                if (abs(dx) > dp(28) || abs(dy) > dp(28)) ballMoved = true
                if (ballMoved) moveOverlay(ballStartX + dx, ballStartY + dy)
                true
            }
            MotionEvent.ACTION_UP -> {
                if (!ballMoved) handleBallTap()
                true
            }
            MotionEvent.ACTION_CANCEL -> true
            else -> false
        }
    }

    private fun handleBallTap() {
        val pending = pendingIdleTap
        if (pending != null) {
            handler.removeCallbacks(pending); pendingIdleTap = null
            reportVoiceDiagnostic("V01", "雙擊入口已觸發")
            if (voiceConversationActive || voiceCaptureActive || voiceRouteAwaitingTts || aiSpeechActive) {
                pendingAiSpeech = null; endVoiceConversation(); textToSpeech?.stop(); updateBallValues(); return
            }
            voiceConversationActive = true; voiceSpeechDetected = false; voiceIdleDeadlineMs = 0L
            voiceLanguageFallbackUsed = false; voiceUseSystemRecognizer = false
            voiceRestartAttempts = 0
            voiceColdStartRetryUsed = false
            voiceLanguageFallbackUsed = false
            // 冷啟動或服務重建後，若前景麥克風資格尚未成功建立，
            // 在使用者實際雙擊懸浮球時再補做一次升級，避免直接啟動辨識器後立刻被系統中止。
            promoteMicrophoneForegroundIfEligible()
            startVoiceCapture(); return
        }
        val singleTap = Runnable {
            pendingIdleTap = null
            reportVoiceDiagnostic("V00", "只收到單擊，未判定為雙擊")
            setExpanded(!expanded)
        }
        pendingIdleTap = singleTap
        handler.postDelayed(singleTap, DOUBLE_TAP_TIMEOUT_MS)
    }

    private fun scheduleVoiceIdleTimeout(resetDeadline: Boolean) {
        if (!voiceConversationActive) return
        if (resetDeadline || voiceIdleDeadlineMs <= System.currentTimeMillis()) voiceIdleDeadlineMs = System.currentTimeMillis() + VOICE_BALL_DURATION_MS
        handler.removeCallbacks(voiceIdleTimeout)
        val remaining = voiceIdleDeadlineMs - System.currentTimeMillis()
        if (remaining <= 0L) endVoiceConversation() else handler.postDelayed(voiceIdleTimeout, remaining)
    }

    private fun clearPendingCashWrite() {
        handler.removeCallbacks(pendingCashTimeout)
        pendingCashWrite = null
        voiceAssistantCore?.cancelPendingCashWrite()
    }

    private fun formatMoney(value: Double): String = String.format(Locale.TAIWAN, "%.0f", value)

    /** TTS should say the sign explicitly instead of reading a minus symbol ambiguously. */
    private fun formatIncomeMoney(value: Double): String =
        if (value < 0.0) "負" + formatMoney(kotlin.math.abs(value)) else formatMoney(value)

    /** Read-only daily report adapter. Date keys follow OrderStore's 04:00 Uber-day rule. */
    private fun dateReportReply(query: ParsedReportQuery): String {
        val dateKey = query.date.toString()
        val orders = store.getCompletedOrdersByDate(dateKey)
        val dateLabel = query.date.format(java.time.format.DateTimeFormatter.ofPattern("yyyy/MM/dd", Locale.TAIWAN))
        if (orders.isEmpty()) return "${dateLabel} 目前沒有完成的訂單資料。"

        val config = store.getLawConfig(query.date.atStartOfDay(java.time.ZoneId.of("Asia/Taipei")).toInstant().toEpochMilli())
        val stats = DiffEngine.summarize(orders, config)
        val bonus = orders.sumOf { it.bonusAmount?.takeIf { amount -> amount > 0.0 } ?: 0.0 }
        val workMs = orders.sumOf { order ->
            DiffEngine.calcOrderServiceDurationMs(
                order,
                order.deliveredAtMs.takeIf { it > 0L } ?: System.currentTimeMillis()
            )
        }
        val workMinutes = workMs / 60_000L
        val lawDiff = orders.sumOf { order ->
            order.lawDiffAmount ?: DiffEngine.calcOrderLawDiff(
                order,
                store.getLawConfig(order.timerStartedAtMs.takeIf { it > 0L } ?: order.createdAtMs),
                order.deliveredAtMs.takeIf { it > 0L } ?: System.currentTimeMillis(),
                orders.count { it.groupId == order.groupId }.coerceAtLeast(1)
            )
        }
        val perKm = if (stats.totalKm > 0.0) stats.grossFare / stats.totalKm else 0.0
        val averageFare = if (stats.orderCount > 0) stats.grossFare / stats.orderCount else 0.0
        val workHours = workMs / 3_600_000.0
        val averageHourly = if (workHours > 0.0) stats.grossFare / workHours else 0.0
        val income = stats.netIncome

        return when (query.metric) {
            ReportMetric.TOTAL_INCOME ->
                "${dateLabel} 總收入是${formatIncomeMoney(income)}元。"
            ReportMetric.GROSS_FARE ->
                "${dateLabel} 跑單總金額是${formatMoney(stats.grossFare)}元。"
            ReportMetric.CASH ->
                "${dateLabel} 現金收取總額是${formatMoney(stats.cashCollected)}元。"
            ReportMetric.BONUS ->
                "${dateLabel} 加成、小費和獎勵總共${formatMoney(bonus)}元。"
            ReportMetric.ORDER_COUNT ->
                "${dateLabel} 完成${stats.orderCount}單。"
            ReportMetric.DISTANCE ->
                "${dateLabel} 總里程${String.format(Locale.TAIWAN, "%.1f", stats.totalKm)}公里。"
            ReportMetric.WORK_DURATION ->
                "${dateLabel} 累計接單時間${workMinutes / 60}小時${workMinutes % 60}分鐘。"
            ReportMetric.LAW_DIFF ->
                "${dateLabel} 專法差額合計${formatMoney(lawDiff)}元。"
            ReportMetric.RATE_PER_KM ->
                "${dateLabel} 平均每公里${String.format(Locale.TAIWAN, "%.1f", perKm)}元。"
            ReportMetric.AVERAGE_FARE ->
                "${dateLabel} 平均每單${formatMoney(averageFare)}元。"
            ReportMetric.AVERAGE_HOURLY ->
                "${dateLabel} 平均時薪${formatMoney(averageHourly)}元。"
            ReportMetric.FULL_REPORT ->
                "${dateLabel} 完成${stats.orderCount}單，跑單總金額${formatMoney(stats.grossFare)}元，" +
                    "現金${formatMoney(stats.cashCollected)}元，總收入${formatIncomeMoney(income)}元，" +
                    "加成與獎勵${formatMoney(bonus)}元，里程${String.format(Locale.TAIWAN, "%.1f", stats.totalKm)}公里，" +
                    "接單時間${workMinutes / 60}小時${workMinutes % 60}分鐘，平均每單${formatMoney(averageFare)}元，" +
                    "平均時薪${formatMoney(averageHourly)}元，專法差額${formatMoney(lawDiff)}元。"
        }
    }

    private fun todayStatsReply(query: com.city16011.localai.ParsedPeriodReportQuery): String {
        val now = System.currentTimeMillis()
        val todayStart = Calendar.getInstance(Locale.TAIWAN).apply {
            timeInMillis = now
            add(Calendar.HOUR_OF_DAY, -4)
            set(Calendar.HOUR_OF_DAY, 4)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis

        val periodName: String
        val start: Long
        val end: Long
        when (query.period) {
            com.city16011.localai.ReportPeriod.LAST_WEEK -> {
                periodName = "上週"
                val thisWeekStart = Calendar.getInstance(Locale.TAIWAN).apply {
                    timeInMillis = todayStart
                    while (get(Calendar.DAY_OF_WEEK) != Calendar.MONDAY) add(Calendar.DAY_OF_MONTH, -1)
                }.timeInMillis
                start = thisWeekStart - 7L * 24L * 60L * 60L * 1000L
                end = thisWeekStart
            }
            com.city16011.localai.ReportPeriod.BIWEEK -> {
                periodName = "雙週"
                val anchor = Calendar.getInstance(Locale.TAIWAN).apply {
                    set(2026, Calendar.DECEMBER, 21, 4, 0, 0)
                    set(Calendar.MILLISECOND, 0)
                }.timeInMillis
                val days = Math.floorDiv(todayStart - anchor, 24L * 60L * 60L * 1000L)
                val periodIndex = Math.floorDiv(days, 14L)
                start = anchor + periodIndex * 14L * 24L * 60L * 60L * 1000L
                end = start + 14L * 24L * 60L * 60L * 1000L
            }
            com.city16011.localai.ReportPeriod.THIS_MONTH -> {
                periodName = "本月"
                start = Calendar.getInstance(Locale.TAIWAN).apply {
                    timeInMillis = System.currentTimeMillis()
                    set(Calendar.DAY_OF_MONTH, 1)
                    // APP reporting follows the same 04:00 Uber-day boundary as OrderStore.
                    set(Calendar.HOUR_OF_DAY, 4)
                    set(Calendar.MINUTE, 0)
                    set(Calendar.SECOND, 0)
                    set(Calendar.MILLISECOND, 0)
                }.timeInMillis
                end = Calendar.getInstance(Locale.TAIWAN).apply {
                    timeInMillis = start
                    add(Calendar.MONTH, 1)
                }.timeInMillis
            }
            com.city16011.localai.ReportPeriod.LAST_MONTH -> {
                periodName = "上月"
                end = Calendar.getInstance(Locale.TAIWAN).apply {
                    timeInMillis = System.currentTimeMillis()
                    set(Calendar.DAY_OF_MONTH, 1)
                    // APP reporting follows the same 04:00 Uber-day boundary as OrderStore.
                    set(Calendar.HOUR_OF_DAY, 4)
                    set(Calendar.MINUTE, 0)
                    set(Calendar.SECOND, 0)
                    set(Calendar.MILLISECOND, 0)
                }.timeInMillis
                start = Calendar.getInstance(Locale.TAIWAN).apply {
                    timeInMillis = end
                    add(Calendar.MONTH, -1)
                }.timeInMillis
            }
            com.city16011.localai.ReportPeriod.THIS_WEEK -> {
                periodName = "本週"
                start = Calendar.getInstance(Locale.TAIWAN).apply {
                    timeInMillis = todayStart
                    while (get(Calendar.DAY_OF_WEEK) != Calendar.MONDAY) add(Calendar.DAY_OF_MONTH, -1)
                }.timeInMillis
                end = start + 7L * 24L * 60L * 60L * 1000L
            }
            com.city16011.localai.ReportPeriod.TODAY -> {
                periodName = "今日"
                start = todayStart
                end = start + 24L * 60L * 60L * 1000L
            }
        }

        val orders = store.getAllOrders().filter {
            val timestamp = it.deliveredAtMs.takeIf { value -> value > 0L } ?: it.createdAtMs
            it.isCompleted && !it.isCancelled && timestamp >= start && timestamp < end
        }
        val config = store.getLawConfig()
        val snapshot = if (query.period == com.city16011.localai.ReportPeriod.LAST_WEEK) store.getLastWeekStatsSnapshot() else null
        val stats = DiffEngine.summarize(orders, config)
        val diff = snapshot?.totalLawDiff ?: orders.sumOf { order ->
            val groupCount = orders.count {
                if (order.groupId.isBlank()) it.orderId == order.orderId else it.groupId == order.groupId
            }
            DiffEngine.calcOrderLawDiff(order, config, now, groupCount)
        }
        val workMs = snapshot?.totalWorkDurationMs ?: orders.sumOf { DiffEngine.calcOrderServiceDurationMs(it, now) }
        val minutes = workMs / 60_000L
        val bonus = snapshot?.totalBonus
            ?: orders.sumOf { it.bonusAmount?.takeIf { amount -> amount > 0.0 } ?: 0.0 }
        val grossFare = snapshot?.grossFare ?: stats.grossFare
        val cash = snapshot?.cashCollected ?: stats.cashCollected
        val orderCount = snapshot?.orderCount ?: stats.orderCount
        val totalKm = stats.totalKm
        val perKm = snapshot?.averagePerKm ?: if (totalKm > 0.0) grossFare / totalKm else 0.0
        // Today and biweekly voice queries must report the selected range, not the weekly accumulator.
        // Keep the APP's existing weekly accumulator for THIS_WEEK and its saved snapshot for LAST_WEEK.
        val income = snapshot?.totalIncome ?: if (
            query.period == com.city16011.localai.ReportPeriod.TODAY ||
            query.period == com.city16011.localai.ReportPeriod.BIWEEK ||
            query.period == com.city16011.localai.ReportPeriod.THIS_MONTH ||
            query.period == com.city16011.localai.ReportPeriod.LAST_MONTH ||
            query.period == com.city16011.localai.ReportPeriod.LAST_WEEK
        ) {
            orders.sumOf { it.fare - it.cashCollected }
        } else {
            store.getCumulativeTotalIncome(now)
        }
        val threshold = config.kmGreenThreshold
        val averageFare = if (orderCount > 0) grossFare / orderCount else 0.0
        val workHours = workMs / 3_600_000.0
        val averageHourly = if (workHours > 0.0) grossFare / workHours else 0.0

        return when (query.metric) {
            com.city16011.localai.ReportMetric.LAW_DIFF ->
                periodName + "專法差額" + formatMoney(diff) + "元。"
            com.city16011.localai.ReportMetric.CASH ->
                periodName + "收了" + formatMoney(cash) + "元現金。"
            com.city16011.localai.ReportMetric.BONUS ->
                periodName + "加成、小費和獎勵總共" + formatMoney(bonus) + "元。"
            com.city16011.localai.ReportMetric.RATE_PER_KM ->
                periodName + "平均一公里" + String.format(Locale.TAIWAN, "%.1f", perKm) + "元，" +
                    if (perKm >= threshold) "有達到目標。" else "還沒達到目標。"
            com.city16011.localai.ReportMetric.DISTANCE ->
                periodName + "總里程" + String.format(Locale.TAIWAN, "%.1f", totalKm) + "公里。"
            com.city16011.localai.ReportMetric.WORK_DURATION ->
                periodName + "累計接單時間大約" + minutes + "分鐘。"
            com.city16011.localai.ReportMetric.ORDER_COUNT ->
                periodName + "目前完成" + orderCount + "單。"
            com.city16011.localai.ReportMetric.GROSS_FARE ->
                periodName + "跑單總金額是" + formatMoney(grossFare) + "元。"
            com.city16011.localai.ReportMetric.AVERAGE_FARE ->
                periodName + "平均每單" + formatMoney(averageFare) + "元。"
            com.city16011.localai.ReportMetric.AVERAGE_HOURLY ->
                periodName + "平均時薪" + formatMoney(averageHourly) + "元。"
            com.city16011.localai.ReportMetric.TOTAL_INCOME ->
                periodName + "目前收入是" + formatIncomeMoney(income) + "元。"
            com.city16011.localai.ReportMetric.FULL_REPORT ->
                periodName + "完成" + orderCount + "單，總金額" + formatMoney(grossFare) +
                    "元，收入" + formatIncomeMoney(income) + "元，現金" + formatMoney(cash) +
                    "元，接單時間" + minutes + "分鐘，專法差額" + formatMoney(diff) + "元。"
        }
    }

    private fun activeOrdersReply(): String {
        val orders = store.getActiveOrders()
        if (orders.isEmpty()) return "目前沒有進行中的訂單。"
        val details = orders.mapIndexed { index, order ->
            val elapsed = if (order.timerStartedAtMs > 0L) formatElapsed(order.timerStartedAtMs) else "尚未開始計時"
            "第${index + 1}筆，車資${formatMoney(order.fare)}元，${String.format(Locale.TAIWAN, "%.1f", order.distanceKm)}公里，已接單$elapsed"
        }
        return "目前進行中共${orders.size}筆。" + details.joinToString("；") + "。"
    }

    private fun todayAllOrdersReply(): String {
        val dayKey = SimpleDateFormat("yyyy-MM-dd", Locale.TAIWAN)
            .format(java.util.Date(System.currentTimeMillis() - 4L * 60L * 60L * 1000L))
        val orders = store.getAllOrders().filter { order ->
            val timestamp = if (order.isCompleted && order.deliveredAtMs > 0L) {
                order.deliveredAtMs
            } else {
                order.createdAtMs
            }
            SimpleDateFormat("yyyy-MM-dd", Locale.TAIWAN)
                .format(java.util.Date(timestamp - 4L * 60L * 60L * 1000L)) == dayKey
        }.sortedBy { it.createdAtMs }

        if (orders.isEmpty()) return "今天目前沒有訂單。"
        val activeCount = orders.count { !it.isCompleted }
        val completedCount = orders.count { it.isCompleted }
        val details = orders.mapIndexed { index, order ->
            val status = if (order.isCompleted) "已完成" else "進行中"
            val payment = if (order.cashCollected > 0.0) {
                "，現金已收" + formatMoney(order.cashCollected) + "元"
            } else if (order.hasCashPayment) {
                "，現金待補登"
            } else {
                ""
            }
            (index + 1).toString() + "，" + order.storeName.ifBlank { "未辨識店家" } +
                "，" + formatMoney(order.fare) + "元，" +
                String.format(Locale.TAIWAN, "%.1f", order.distanceKm) + "公里，" +
                status + payment
        }
        return "今天共" + orders.size + "筆，進行中" + activeCount +
            "筆，已完成" + completedCount + "筆。" + details.joinToString("。")
    }

    /** Read a requested field from the retained order history; never assumes "today". */
    private fun orderDetailsReply(question: String): String {
        val now = System.currentTimeMillis()
        val dateKey = voiceAssistantCore?.parseCompletedDate(question, now)
        val allOrders = store.getAllOrders().sortedByDescending { order ->
            order.deliveredAtMs.takeIf { order.isCompleted && it > 0L } ?: order.createdAtMs
        }
        if (allOrders.isEmpty()) return "目前沒有可查詢的訂單資料。"

        val scopedOrders = if (dateKey == null) {
            allOrders
        } else {
            allOrders.filter { order ->
                val timestamp = order.deliveredAtMs.takeIf { order.isCompleted && it > 0L } ?: order.createdAtMs
                SimpleDateFormat("yyyy-MM-dd", Locale.TAIWAN)
                    .format(java.util.Date(timestamp - 4L * 60L * 60L * 1000L)) == dateKey
            }
        }
        if (scopedOrders.isEmpty()) return "這個日期沒有可查詢的訂單資料。"

        val ordinal = voiceAssistantCore?.parseOrderOrdinal(question)
        val allRequested = listOf("每一筆", "每筆", "所有訂單", "全部訂單", "所有單", "全部單")
            .any(question.replace(" ", "")::contains)
        val prefs = getSharedPreferences("voice_order_detail_selection", MODE_PRIVATE)
        val selectedOrder = when {
            ordinal != null -> scopedOrders.getOrNull(ordinal - 1)
                ?: return "目前這個範圍只有${scopedOrders.size}筆訂單，找不到第${ordinal}筆。"
            !allRequested && dateKey == null && prefs.getString("order_id", null) != null ->
                allOrders.firstOrNull { it.orderId == prefs.getString("order_id", null) }
            else -> null
        }
        if (ordinal != null && selectedOrder != null) {
            prefs.edit().putString("order_id", selectedOrder.orderId).apply()
        } else if (allRequested) {
            prefs.edit().remove("order_id").apply()
        }

        val field = voiceAssistantCore?.parseOrderDetailField(question)
        if (field == null && selectedOrder == null) {
            return "你要查訂單裡的哪個項目？可以查金額、公里、分鐘、現金、加成、差額、店家或時間。"
        }
        if (selectedOrder == null && ordinal == null && dateKey == null && !allRequested &&
            prefs.getString("order_id", null) == null && scopedOrders.size > 1
        ) {
            return "你要查第幾筆訂單？也可以指定日期，或直接說每筆訂單的哪個欄位。"
        }
        val targets = selectedOrder?.let(::listOf) ?: scopedOrders
        if (selectedOrder == null && targets.size > 20) {
            return "目前符合${targets.size}筆訂單。你可以指定日期或第幾筆，我就只查你要的欄位，避免一次唸太長。"
        }

        fun dateText(timestamp: Long): String =
            if (timestamp > 0L) SimpleDateFormat("yyyy/MM/dd", Locale.TAIWAN).format(java.util.Date(timestamp - 4L * 60L * 60L * 1000L))
            else "未記錄"
        fun timeText(timestamp: Long): String =
            if (timestamp > 0L) SimpleDateFormat("HH:mm", Locale.TAIWAN).format(java.util.Date(timestamp))
            else "未記錄"
        fun minutesText(order: DeliveryOrder): String {
            val stored = order.ocrMinutes?.takeIf { it > 0.0 }
            val end = order.deliveredAtMs.takeIf { it > 0L } ?: now
            val start = order.timerStartedAtMs.takeIf { it > 0L } ?: order.createdAtMs
            val minutes = stored ?: ((end - start).coerceAtLeast(0L) / 60000.0)
            return String.format(Locale.TAIWAN, "%.0f", minutes)
        }
        fun valueFor(order: DeliveryOrder, index: Int): String {
            val label = "第${index + 1}筆"
            val payment = when {
                order.cashCollected > 0.0 -> "現金已收${formatMoney(order.cashCollected)}元"
                order.hasCashPayment -> "現金待補登"
                else -> "非現金／未標示現金"
            }
            val status = if (order.isCompleted) "已完成" else "進行中"
            val date = order.deliveredAtMs.takeIf { order.isCompleted && it > 0L } ?: order.createdAtMs
            val detail = when (field ?: com.city16011.localai.OrderDetailField.FULL) {
                com.city16011.localai.OrderDetailField.FARE -> "金額${formatMoney(order.fare)}元"
                com.city16011.localai.OrderDetailField.NET_INCOME -> "淨收入${formatMoney(order.fare - order.cashCollected)}元"
                com.city16011.localai.OrderDetailField.DISTANCE -> "${String.format(Locale.TAIWAN, "%.1f", order.distanceKm)}公里"
                com.city16011.localai.OrderDetailField.MINUTES -> "${minutesText(order)}分鐘"
                com.city16011.localai.OrderDetailField.CASH -> payment
                com.city16011.localai.OrderDetailField.BONUS -> order.bonusAmount?.let { "加成${formatMoney(it)}元" } ?: "加成未記錄"
                com.city16011.localai.OrderDetailField.LAW_DIFF -> order.lawDiffAmount?.let { "專法差額${formatMoney(it)}元" } ?: "專法差額未留存"
                com.city16011.localai.OrderDetailField.STORE -> order.storeName.ifBlank { "店家未辨識" }
                com.city16011.localai.OrderDetailField.STATUS -> status
                com.city16011.localai.OrderDetailField.DATE -> dateText(date)
                com.city16011.localai.OrderDetailField.START_TIME -> timeText(order.createdAtMs)
                com.city16011.localai.OrderDetailField.DELIVERED_TIME -> timeText(order.deliveredAtMs)
                com.city16011.localai.OrderDetailField.PAYMENT -> payment
                com.city16011.localai.OrderDetailField.FULL -> {
                    "${order.storeName.ifBlank { "店家未辨識" }}，金額${formatMoney(order.fare)}元，${payment}，" +
                        "${String.format(Locale.TAIWAN, "%.1f", order.distanceKm)}公里，${minutesText(order)}分鐘，" +
                        "${order.bonusAmount?.let { "加成${formatMoney(it)}元" } ?: "加成未記錄"}，${status}，" +
                        "接單${timeText(order.createdAtMs)}，送達${timeText(order.deliveredAtMs)}，" +
                        "${order.lawDiffAmount?.let { "專法差額${formatMoney(it)}元" } ?: "專法差額未留存"}"
                }
            }
            return "${label}，${detail}"
        }

        if (selectedOrder != null) {
            val index = scopedOrders.indexOfFirst { it.orderId == selectedOrder.orderId }.takeIf { it >= 0 } ?: allOrders.indexOf(selectedOrder)
            return valueFor(selectedOrder, index.coerceAtLeast(0)) + "。"
        }
        return "共${targets.size}筆，" + targets.mapIndexed { index, order -> valueFor(order, index) }.joinToString("；") + "。"
    }

    private fun completedOrderReply(question: String, dateOverride: String? = null): String {
        val prefs = getSharedPreferences("voice_completed_selection", MODE_PRIVATE)
        val date = dateOverride ?: voiceAssistantCore?.parseCompletedDate(question, System.currentTimeMillis()) ?: prefs.getString("date", null) ?: SimpleDateFormat(
            "yyyy-MM-dd", Locale.TAIWAN
        ).format(java.util.Date(System.currentTimeMillis() - 4L * 60L * 60L * 1000L))
        val dayOrders = store.getCompletedOrdersByDate(date)
        if (dayOrders.isEmpty()) return "這天還沒有完成的訂單耶。"

        val ordinal = voiceAssistantCore?.parseOrderOrdinal(question)
        val selectedId = prefs.getString("order_id", "").orEmpty()
        val selectedIndex = dayOrders.indexOfFirst { it.orderId == selectedId }
        val index = when {
            ordinal != null -> dayOrders.size - ordinal
            selectedIndex >= 0 -> selectedIndex
            else -> 0
        }
        val order = dayOrders.getOrNull(index)
            ?: return "我這邊找不到第${ordinal ?: index + 1}筆訂單。"
        val completedAt = order.deliveredAtMs.takeIf { it > 0L } ?: order.createdAtMs
        val dateLabel = SimpleDateFormat("yyyy/MM/dd", Locale.TAIWAN)
            .format(java.util.Date(completedAt - 4L * 60L * 60L * 1000L))
        val startText = order.createdAtMs.takeIf { it > 0L }?.let {
            SimpleDateFormat("HH:mm", Locale.TAIWAN).format(java.util.Date(it))
        } ?: "未記錄"
        val endText = order.deliveredAtMs.takeIf { it > 0L }?.let {
            SimpleDateFormat("HH:mm", Locale.TAIWAN).format(java.util.Date(it))
        } ?: "未記錄"
        val diffText = order.lawDiffAmount?.let { formatMoney(it) + "元" } ?: "未留存"
        val paymentText = if (order.cashCollected > 0.0) {
            "現金" + formatMoney(order.cashCollected) + "元"
        } else "信用卡"
        val label = dateLabel + "#" + (dayOrders.size - index)
        return if (voiceAssistantCore?.parseCompletedOrderDetail(question) ==
            com.city16011.localai.CompletedOrderDetail.LAW_DIFF
        ) {
            "${label}，本單補差額${diffText}。"
        } else {
            "${label}這筆是${order.storeName}，金額${formatMoney(order.fare)}元，${paymentText}，接單時間${startText}，送達時間${endText}，跑了${String.format(Locale.TAIWAN, "%.1f", order.distanceKm)}公里，專法補差額${diffText}。"
        }
    }

    private fun completedDateSummaryReply(date: String): String {
        val orders = store.getCompletedOrdersByDate(date)
        if (orders.isNotEmpty()) voiceAssistantCore?.rememberCompletedDate(date, System.currentTimeMillis())
        val label = runCatching {
            SimpleDateFormat("M月d號", Locale.TAIWAN).format(
                SimpleDateFormat("yyyy-MM-dd", Locale.TAIWAN).parse(date)!!
            )
        }.getOrDefault(date)
        return if (orders.isEmpty()) {
            "${label}目前沒有完成的訂單喔。"
        } else {
            "${label}總共完成${orders.size}單。你想聽哪一筆？"
        }
    }

    /** Read-only end-to-end health report. Hardware-dependent paths are never reported as PASS without a live signal. */
    private fun fullSelfDiagnosticReply(): String {
        val results = mutableListOf<String>()
        fun add(code: String, ok: Boolean?, label: String, detail: String = "") {
            val status = when (ok) {
                true -> "正常"
                false -> "故障"
                null -> "待實機驗證"
            }
            results += "$code $label：$status" + if (detail.isBlank()) "" else "（$detail）"
        }

        val coreReport = runCatching { voiceAssistantCore?.runDiagnostics() }.getOrNull()
        if (coreReport == null) {
            add("E-CORE-01", false, "新核心診斷", "核心不存在或診斷例外")
        } else {
            coreReport.items.forEach { item ->
                val code = when (item.id) {
                    "local_ai_conversation" -> "E-SEM-01"
                    "local_ai_navigation" -> "E-NAV-01"
                    "local_ai_report_parser", "local_ai_report_periods" -> "E-REPORT-01"
                    "local_ai_cash_parser" -> "E-CASH-01"
                    "local_ai_completed_date_parser" -> "E-DATE-01"
                    "local_ai_delivery_queries" -> "E-ORDER-01"
                    "local_ai_mutation_guard" -> "E-SAFE-01"
                    "local_ai_app_routes" -> "E-ROUTE-01"
                    else -> "E-CORE-99"
                }
                val status = when (item.status) {
                    com.city16011.localai.DiagnosticStatus.PASS -> "正常"
                    com.city16011.localai.DiagnosticStatus.WARN -> "待實機驗證"
                    com.city16011.localai.DiagnosticStatus.FAIL -> "故障"
                }
                results += "$code 核心${item.message}：$status"
            }
        }

        val prefs = getSharedPreferences("ai_background_guard", MODE_PRIVATE)
        val now = System.currentTimeMillis()
        val overlayAlive = root?.isAttachedToWindow == true &&
            prefs.getBoolean("overlay_service_attached", false) &&
            now - prefs.getLong("overlay_service_heartbeat_ms", 0L) < 8_000L
        add("E-OVERLAY-01", overlayAlive, "懸浮球服務與視窗接線")
        add(
            "E-CORE-02",
            voiceAssistantCore?.isReady() == true,
            "新核心執行個體與 APP 接線",
            "確認核心已啟動且仍處於可接收語音／OCR 事件狀態"
        )

        val micGranted = checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED
        add("E-VOICE-01", micGranted, "麥克風權限")
        val recognizerAvailable = runCatching { SpeechRecognizer.isRecognitionAvailable(this) }.getOrDefault(false)
        add("E-VOICE-02", recognizerAvailable, "系統語音辨識服務")
        add(
            "E-VOICE-03",
            if (voiceCaptureActive) speechRecognizer != null else null,
            "語音辨識器收音接線",
            if (voiceCaptureActive) "收音中必須持有辨識器" else "閒置時會釋放辨識器，需啟動語音入口驗證"
        )
        add("E-VOICE-04", ttsReady, "TTS 語音輸出初始化")
        val gestureReady = prefs.getBoolean("voice_ball_gesture_ready", false)
        add("E-VOICE-05", gestureReady, "語音球雙擊入口")

        val bluetoothPermission = Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            checkSelfPermission(android.Manifest.permission.BLUETOOTH_CONNECT) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED
        val bluetoothAdapterReady = if (!bluetoothPermission) false else runCatching {
            (getSystemService(BLUETOOTH_SERVICE) as android.bluetooth.BluetoothManager).adapter?.isEnabled == true
        }.getOrDefault(false)
        add(
            "E-BT-01",
            if (bluetoothPermission && bluetoothAdapterReady) true else null,
            "藍牙介面",
            when {
                !bluetoothPermission -> "藍牙權限未授權；藍牙輸入為選用功能"
                !bluetoothAdapterReady -> "藍牙未開啟；手機內建麥克風仍可使用"
                else -> "藍牙介面已就緒"
            }
        )
        val bluetoothInputConnected = runCatching {
            val manager = getSystemService(AUDIO_SERVICE) as android.media.AudioManager
            manager.getDevices(android.media.AudioManager.GET_DEVICES_INPUTS).any {
                it.type == android.media.AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                    (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                        it.type == android.media.AudioDeviceInfo.TYPE_BLE_HEADSET)
            }
        }.getOrDefault(false)
        add("E-BT-02", if (bluetoothInputConnected) true else null, "藍牙耳機麥克風路由", "未連接時不判定故障")

        val mainActivityReady = runCatching {
            packageManager.getActivityInfo(
                android.content.ComponentName(this, MainActivity::class.java), 0
            )
        }.isSuccess
        add("E-NAV-02", mainActivityReady, "主頁／統計／完成／設定導覽入口")
        add("E-NAV-03", null, "統計頁實際畫面切換", "需在手機點開驗證，靜態檢查不能冒充成功")

        val orderRead = runCatching { store.getAllOrders(); true }.getOrDefault(false)
        add("E-DATA-01", orderRead, "訂單資料讀取")
        val ocrEnabled = prefs.getBoolean("ocr_monitor_enabled", false)
        val ocrActive = prefs.getBoolean("ocr_monitor_active", false)
        val ocrHeartbeatMs = prefs.getLong("ocr_monitor_heartbeat_ms", 0L)
        val ocrAlive = ocrEnabled && ocrActive && ocrHeartbeatMs > 0L &&
            now - ocrHeartbeatMs < 45_000L
        when {
            !ocrEnabled -> add("E-OCR-01", null, "OCR 截圖監聽", "未開啟")
            ocrAlive -> add("E-OCR-01", true, "OCR 截圖監聽", "已啟用且背景心跳正常")
            else -> add("E-OCR-01", false, "OCR 截圖監聽", "設定已啟用但服務未運作或心跳逾時")
        }
        add("E-BG-01", overlayAlive, "背景懸浮服務心跳")
        add("E-SAFE-02", coreReport?.items?.any { it.id == "local_ai_mutation_guard" && it.status == com.city16011.localai.DiagnosticStatus.PASS } == true,
            "語音危險操作防護")

        val failed = results.count { it.contains("：故障") }
        val pending = results.count { it.contains("：待實機驗證") }
        val passed = results.size - failed - pending
        val heading = "全系統自檢完成。正常${passed}項，故障${failed}項，待實機驗證${pending}項。"
        return heading + results.joinToString("\n")
    }

    private fun runFullSelfDiagnostic(openPage: Boolean) {
        val prefs = getSharedPreferences(AI_GUARD_PREFS, MODE_PRIVATE)
        val now = System.currentTimeMillis()
        val ocrEnabled = prefs.getBoolean(KEY_OCR_MONITOR_ENABLED, false)
        val ocrWasHealthy = prefs.getBoolean("ocr_monitor_active", false) &&
            now - prefs.getLong(KEY_OCR_HEARTBEAT_MS, 0L) < 45_000L
        val coreWasReady = voiceAssistantCore?.isReady() == true
        val recoveryNotes = mutableListOf<String>()

        // 自檢時先修復可安全重啟的本機服務；不啟動麥克風、不改動藍牙路由。
        runCatching { ensureOverlay() }.onFailure {
            Log.e("SelfDiagnostic", "Unable to reattach overlay", it)
            recoveryNotes += "懸浮球視窗重建失敗"
        }

        if (!coreWasReady) {
            val core = voiceAssistantCore ?: VoiceAssistantCore().also { voiceAssistantCore = it }
            val restarted = runCatching { core.start() }.getOrDefault(false)
            if (!restarted) {
                recoveryNotes += "新核心重新啟動失敗"
                Log.e("SelfDiagnostic", "Local-AI core restart did not become ready")
            }
        }

        if (ocrEnabled) {
            val permission = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                android.Manifest.permission.READ_MEDIA_IMAGES
            } else {
                android.Manifest.permission.READ_EXTERNAL_STORAGE
            }
            if (checkSelfPermission(permission) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                recoveryNotes += "截圖監聽無法自動恢復：相簿權限未授權"
            } else if (!ocrWasHealthy) {
                runCatching {
                    ContextCompat.startForegroundService(
                        this,
                        Intent(this, AutoScreenshotOcrService::class.java)
                    )
                }.onFailure {
                    Log.e("SelfDiagnostic", "OCR monitor restart failed", it)
                    recoveryNotes += "截圖監聽服務啟動指令失敗"
                }
            }
        }

        // 等服務完成啟動並更新心跳後才做最終診斷，不能把「送出啟動指令」當成修復成功。
        handler.postDelayed({
            val rawReport = fullSelfDiagnosticReply()
            val finalOcrHealthy = prefs.getBoolean("ocr_monitor_active", false) &&
                System.currentTimeMillis() - prefs.getLong(KEY_OCR_HEARTBEAT_MS, 0L) < 45_000L
            if (ocrEnabled && !ocrWasHealthy && finalOcrHealthy) {
                recoveryNotes += "截圖監聽已自動恢復並通過心跳複查"
            } else if (ocrEnabled && !finalOcrHealthy &&
                recoveryNotes.none { it.contains("相簿權限") || it.contains("啟動指令失敗") }
            ) {
                recoveryNotes += "截圖監聽重啟後仍無有效心跳，未能自動恢復"
            }

            val finalCoreReady = voiceAssistantCore?.isReady() == true
            if (!coreWasReady && finalCoreReady) {
                recoveryNotes += "新核心已重新啟動並通過就緒檢查"
            } else if (!finalCoreReady && recoveryNotes.none { it.contains("新核心重新啟動失敗") }) {
                recoveryNotes += "新核心仍未就緒，無法自動恢復"
            }

            val report = if (recoveryNotes.isEmpty()) rawReport else {
                rawReport + "\n自動修復結果：" + recoveryNotes.joinToString("；")
            }
            val summary = report.substringBefore("\n")
            prefs.edit()
                .putString("latest_report", report)
                .putString("latest_summary", summary)
                .putLong("latest_at_ms", System.currentTimeMillis())
                .apply()
            if (openPage) openMainActivity(3, showDiagnostic = true)

            val ocrStatus = if (!ocrEnabled) {
                "截圖監聽目前未開啟。"
            } else if (finalOcrHealthy) {
                "截圖監聽背景心跳正常。"
            } else {
                "截圖監聽仍有故障，請看自檢報告中的原因。"
            }
            val repairStatus = if (recoveryNotes.isEmpty()) "" else "修復結果：" + recoveryNotes.joinToString("；") + "。"
            speakAiMessage("$summary $ocrStatus $repairStatus", continueConversation = true)
        }, 3_500L)
    }

    /** New core selects the operation; this adapter invokes existing APP capabilities. */
    private fun dispatchCoreOperation(
        operation: com.city16011.localai.AssistantOperation?,
        utterance: String,
        reportQuery: com.city16011.localai.ParsedReportQuery?
    ): Boolean {
        when (operation) {
            com.city16011.localai.AssistantOperation.START_SCREENSHOT_MONITOR -> {
                val opened = openMainActivity(0, voiceAction = EXTRA_ACTION_START_SCREENSHOT_MONITOR)
                speakAiMessage(
                    if (opened) "好，已開啟截圖監聽功能；如果手機要求權限，請在畫面上允許。"
                    else "目前無法開啟截圖監聽功能。",
                    continueConversation = true
                )
                return true
            }
            com.city16011.localai.AssistantOperation.RELOAD_LATEST_SCREENSHOT -> {
                val opened = openMainActivity(0, voiceAction = EXTRA_ACTION_RELOAD_LATEST_SCREENSHOT)
                speakAiMessage(
                    if (opened) "好，已呼叫重載最新截圖。"
                    else "目前無法開啟重載截圖功能。",
                    continueConversation = true
                )
                return true
            }
            com.city16011.localai.AssistantOperation.SET_DELIVERY_MODE -> {
                val opened = openMainActivity(0, voiceAction = EXTRA_ACTION_SET_DELIVERY_MODE)
                speakAiMessage(
                    if (opened) "好，切換到外送模式。"
                    else "目前無法切換外送模式。",
                    continueConversation = true
                )
                return true
            }
            com.city16011.localai.AssistantOperation.SET_MANUAL_MODE -> {
                val opened = openMainActivity(0, voiceAction = EXTRA_ACTION_SET_MANUAL_MODE)
                speakAiMessage(
                    if (opened) "好，切換到手動模式。"
                    else "目前無法切換手動模式。",
                    continueConversation = true
                )
                return true
            }
            com.city16011.localai.AssistantOperation.OPEN_LAW_CONFIG_EDITOR -> {
                val opened = openMainActivity(3, voiceAction = EXTRA_ACTION_OPEN_LAW_CONFIG_EDITOR)
                speakAiMessage(
                    if (opened) "好，已開啟專法參數編輯畫面；修改後請在畫面上確認儲存。"
                    else "目前無法開啟專法參數設定。",
                    continueConversation = true
                )
                return true
            }
            com.city16011.localai.AssistantOperation.OPEN_TIRE_PRESSURE_EDITOR -> {
                val opened = openMainActivity(3, voiceAction = EXTRA_ACTION_OPEN_TIRE_PRESSURE_EDITOR)
                speakAiMessage(
                    if (opened) "好，已開啟胎壓設定畫面；修改後請在畫面上確認儲存。"
                    else "目前無法開啟胎壓設定。",
                    continueConversation = true
                )
                return true
            }
            com.city16011.localai.AssistantOperation.OPEN_TOTAL_INCOME_EDITOR -> {
                val opened = openMainActivity(1, voiceAction = EXTRA_ACTION_OPEN_TOTAL_INCOME_EDITOR)
                speakAiMessage(
                    if (opened) "好，已開啟總收入編輯畫面；請確認數字後再儲存。"
                    else "目前無法開啟總收入編輯畫面。",
                    continueConversation = true
                )
                return true
            }
            com.city16011.localai.AssistantOperation.OPEN_BIWEEKLY_DRAWER -> {
                val opened = openMainActivity(1, voiceAction = EXTRA_ACTION_OPEN_BIWEEKLY_DRAWER)
                speakAiMessage(
                    if (opened) "好，已展開雙週結算明細。"
                    else "目前無法開啟雙週結算明細。",
                    continueConversation = true
                )
                return true
            }
            com.city16011.localai.AssistantOperation.OPEN_BIWEEKLY_SETTLEMENT_EDITOR -> {
                val opened = openMainActivity(1, voiceAction = EXTRA_ACTION_OPEN_BIWEEKLY_SETTLEMENT_EDITOR)
                speakAiMessage(
                    if (opened) "好，已開啟本期雙週資料輸入；資料確認後再按結算。"
                    else "目前無法開啟雙週資料輸入。",
                    continueConversation = true
                )
                return true
            }
            com.city16011.localai.AssistantOperation.OPEN_SCREENSHOT_SWAP_MODE -> {
                val opened = openMainActivity(0, voiceAction = EXTRA_ACTION_OPEN_SCREENSHOT_SWAP_MODE)
                speakAiMessage(
                    if (opened) "好，已開啟夾疊截圖互換模式，請依畫面提示選同一組的兩筆訂單。"
                    else "目前無法開啟截圖互換模式。",
                    continueConversation = true
                )
                return true
            }
            com.city16011.localai.AssistantOperation.RUN_SELF_DIAGNOSTIC -> {
                runFullSelfDiagnostic(openPage = true)
                return true
            }
            com.city16011.localai.AssistantOperation.SHOW_DIAGNOSTIC_REPORT -> {
                val opened = openMainActivity(3, showDiagnostic = true)
                speakAiMessage(
                    if (opened) "好，幫你打開最近一次的自檢結果。"
                    else "目前無法開啟自檢結果。",
                    continueConversation = true
                )
                return true
            }
            com.city16011.localai.AssistantOperation.QUERY_TODAY_ORDERS -> {
                speakAiMessage(todayAllOrdersReply(), continueConversation = true)
                return true
            }
            com.city16011.localai.AssistantOperation.QUERY_ORDER_DETAILS -> {
                speakAiMessage(orderDetailsReply(utterance), continueConversation = true)
                return true
            }
            com.city16011.localai.AssistantOperation.QUERY_ACTIVE_ORDERS -> {
                speakAiMessage(activeOrdersReply(), continueConversation = true)
                return true
            }
            com.city16011.localai.AssistantOperation.QUERY_COMPLETED_ORDERS -> {
                val queryDate = voiceAssistantCore?.parseCompletedDate(utterance, System.currentTimeMillis()) ?: SimpleDateFormat("yyyy-MM-dd", Locale.TAIWAN)
                    .format(java.util.Date(System.currentTimeMillis() - 4L * 60L * 60L * 1000L))
                val ordinal = voiceAssistantCore?.parseOrderOrdinal(utterance)
                openMainActivity(2, completedDate = queryDate, completedOrdinal = ordinal)
                if (ordinal != null) {
                    speakAiMessage(completedOrderReply(utterance, queryDate), continueConversation = true)
                } else {
                    speakAiMessage(completedDateSummaryReply(queryDate), continueConversation = true)
                }
                return true
            }
            com.city16011.localai.AssistantOperation.QUERY_CASH_STATS -> {
                val periodQuery = voiceAssistantCore?.parsePeriodReportQuery(utterance, System.currentTimeMillis())
                if (periodQuery != null) openStatsPeriod(periodQuery.period)
                // Explicit period (including a remembered period follow-up) wins over the
                // date parser's fallback-to-today result.
                val reply = periodQuery?.let(::todayStatsReply) ?: reportQuery?.let(::dateReportReply)
                    ?: "我有接到你要查現金統計，但日期或統計範圍還不夠明確。你要查今天、本週還是上週？"
                speakAiMessage(reply, continueConversation = true)
                return true
            }
            com.city16011.localai.AssistantOperation.QUERY_TIRE_PRESSURE -> {
                val tire = TirePressurePrefs.load(this)
                val sensor = if (tire.sensorBound) "目前以感測器讀值為準。" else "目前尚未接上胎壓感測器，先以手動基準值為準。"
                speakAiMessage(
                    "前輪基準" + formatMoney(tire.front) + tire.unit +
                        "，後輪基準" + formatMoney(tire.rear) + tire.unit + "。" + sensor,
                    continueConversation = true
                )
                return true
            }
            com.city16011.localai.AssistantOperation.PREPARE_CASH_WRITE -> return false
            com.city16011.localai.AssistantOperation.QUERY_PERIOD_REPORT -> {
                val periodQuery = voiceAssistantCore?.parsePeriodReportQuery(utterance, System.currentTimeMillis())
                val isOpenRequest = voiceAssistantCore?.isPeriodReportOpenRequest(utterance) == true
                val opened = periodQuery?.let { openStatsPeriod(it.period) } ?: false
                if (isOpenRequest && periodQuery != null) {
                    val periodLabel = when (periodQuery.period) {
                        com.city16011.localai.ReportPeriod.TODAY -> "今天"
                        com.city16011.localai.ReportPeriod.THIS_WEEK -> "本週"
                        com.city16011.localai.ReportPeriod.LAST_WEEK -> "上週"
                        com.city16011.localai.ReportPeriod.THIS_MONTH -> "本月"
                        com.city16011.localai.ReportPeriod.LAST_MONTH -> "上個月"
                        com.city16011.localai.ReportPeriod.BIWEEK -> "雙週"
                    }
                    speakAiMessage(
                        if (opened) "好，幫你打開${periodLabel}統計。"
                        else "目前無法切換到${periodLabel}統計頁。",
                        continueConversation = true
                    )
                } else {
                    speakAiMessage(
                        periodQuery?.let(::todayStatsReply) ?: reportQuery?.let(::dateReportReply)
                            ?: "我知道你要看統計，請告訴我要查今天、本週、上週、本月或上個月。",
                        continueConversation = true
                    )
                }
                return true
            }
            com.city16011.localai.AssistantOperation.APP_TO_BACKGROUND,
            com.city16011.localai.AssistantOperation.DENY_ORDER_MUTATION,
            com.city16011.localai.AssistantOperation.DENY_BACKUP_OPERATION,
            com.city16011.localai.AssistantOperation.DENY_TIME_MUTATION -> {
                speakAiMessage("這項操作目前不允許透過語音執行，APP 資料不會被修改。", continueConversation = true)
                return true
            }
            else -> Unit
        }

        when (operation) {
            com.city16011.localai.AssistantOperation.EXPAND_ACTIVE_ORDERS -> {
                val opened = openMainActivity(0, voiceAction = EXTRA_ACTION_EXPAND_ACTIVE_ORDERS)
                speakAiMessage(if (opened) "好，已展開進行中訂單。" else "目前無法展開訂單清單。", continueConversation = true)
                return true
            }
            com.city16011.localai.AssistantOperation.COLLAPSE_ACTIVE_ORDERS -> {
                val opened = openMainActivity(0, voiceAction = EXTRA_ACTION_COLLAPSE_ACTIVE_ORDERS)
                speakAiMessage(if (opened) "好，已收起進行中訂單。" else "目前無法收起訂單清單。", continueConversation = true)
                return true
            }
            com.city16011.localai.AssistantOperation.SHOW_FLOATING_BALL -> {
                appIsVisible = false
                root?.visibility = View.VISIBLE
                refreshOverlay()
                speakAiMessage("好，懸浮球已顯示。", continueConversation = true)
                return true
            }
            com.city16011.localai.AssistantOperation.HIDE_FLOATING_BALL -> {
                appIsVisible = true
                promoteMicrophoneForegroundIfEligible()
                dismissImagePopup()
                root?.visibility = View.GONE
                speakAiMessage("好，懸浮球已收起。", continueConversation = true)
                return true
            }
            com.city16011.localai.AssistantOperation.APP_TO_FOREGROUND -> {
                if (openMainActivity(null)) {
                    speakAiMessage("好，幫你把外送助手切到前景。", continueConversation = true)
                } else {
                    speakAiMessage("目前無法把外送助手切到前景。", continueConversation = true)
                }
                return true
            }
            com.city16011.localai.AssistantOperation.APP_TO_BACKGROUND -> {
                val movedToHome = runCatching {
                    appIsVisible = false
                    dismissImagePopup()
                    root?.visibility = View.VISIBLE
                    val homeIntent = Intent(Intent.ACTION_MAIN).apply {
                        addCategory(Intent.CATEGORY_HOME)
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    startActivity(homeIntent)
                    true
                }.onFailure {
                    Log.e("VoiceNavigation", "Unable to move delivery app to background", it)
                }.getOrDefault(false)
                speakAiMessage(
                    if (movedToHome) "好，外送助手已退到背景，懸浮球會留在畫面上。"
                    else "目前無法把外送助手退到背景。",
                    continueConversation = true
                )
                return true
            }
            else -> Unit
        }

        val targetTab = when (operation) {
            com.city16011.localai.AssistantOperation.SHOW_HOME -> 0
            com.city16011.localai.AssistantOperation.SHOW_REPORT -> 1
            com.city16011.localai.AssistantOperation.SHOW_COMPLETED -> 2
            com.city16011.localai.AssistantOperation.SHOW_SETTINGS -> 3
            else -> return false
        }
        val label = when (targetTab) {
            0 -> "主頁"
            1 -> "統計頁"
            2 -> "完成頁"
            else -> "設定頁"
        }
        if (openMainActivity(targetTab)) {
            speakAiMessage("好，幫你打開" + label + "。", continueConversation = true)
        } else {
            speakAiMessage("目前無法把外送助手切到前景。", continueConversation = true)
        }
        return true
    }

    private fun openStatsPeriod(period: com.city16011.localai.ReportPeriod): Boolean {
        val range = when (period) {
            com.city16011.localai.ReportPeriod.TODAY -> "TODAY"
            com.city16011.localai.ReportPeriod.THIS_WEEK -> "WEEK"
            com.city16011.localai.ReportPeriod.LAST_WEEK -> "LAST_WEEK"
            com.city16011.localai.ReportPeriod.THIS_MONTH,
            com.city16011.localai.ReportPeriod.LAST_MONTH -> "MONTH"
            com.city16011.localai.ReportPeriod.BIWEEK -> "BIWEEK"
        }
        val monthOffset = if (period == com.city16011.localai.ReportPeriod.LAST_MONTH) 1 else 0
        return openMainActivity(1, statsRange = range, statsMonthOffset = monthOffset)
    }

    private fun openMainActivity(
        targetTab: Int?,
        showDiagnostic: Boolean = false,
        statsRange: String? = null,
        statsMonthOffset: Int? = null,
        voiceAction: String? = null,
        completedDate: String? = null,
        completedOrdinal: Int? = null
    ): Boolean {
        return runCatching {
            val intent = Intent(this, MainActivity::class.java).apply {
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP
                )
                if (targetTab != null) {
                    putExtra(EXTRA_VOICE_TARGET_TAB, targetTab)
                }
                if (statsRange != null) putExtra(EXTRA_VOICE_STATS_RANGE, statsRange)
                if (statsMonthOffset != null) putExtra(EXTRA_VOICE_STATS_MONTH_OFFSET, statsMonthOffset)
                if (completedDate != null) putExtra(EXTRA_VOICE_COMPLETED_DATE, completedDate)
                if (completedOrdinal != null) putExtra(EXTRA_VOICE_COMPLETED_ORDINAL, completedOrdinal)
                if (voiceAction != null) putExtra(EXTRA_VOICE_ACTION, voiceAction)
                if (showDiagnostic) putExtra(EXTRA_SHOW_DIAGNOSTIC, true)
            }
            startActivity(intent)
            true
        }.onFailure {
            Log.e("VoiceNavigation", "Unable to bring delivery app to foreground", it)
        }.getOrDefault(false)
    }

    private fun handleVoiceUtterance(rawText: String) {
        val semantic = runCatching { voiceAssistantCore?.interpret(rawText) }.getOrNull()
        val text = rawText.replace(" ", "").replace("　", "")

        val pending = pendingCashWrite
        if (pending != null) {
            val confirmationText = text.trim().trimEnd('。', '！', '!', '，', ',')
            val isConfirm = confirmationText == "確認"
            val isCancel = confirmationText == "取消" || confirmationText == "取消操作"
            if (isCancel) {
                clearPendingCashWrite()
                speakAiMessage("好，取消了，資料沒有改動。", continueConversation = true)
                return
            }
            if (isConfirm) {
                val cashAuthorized = voiceAssistantCore?.confirmCashWrite(
                    confirmationText, pending.orderId, pending.ordinal, pending.amount, System.currentTimeMillis()
                ) == true
                clearPendingCashWrite()
                if (!cashAuthorized) {
                    speakAiMessage("確認授權未通過，資料沒有寫入。", continueConversation = true)
                    return
                }
                val order = store.getActiveOrders().firstOrNull { it.orderId == pending.orderId }
                when {
                    order == null || (!order.hasCashPayment && order.cashCollected <= 0.0) ->
                        speakAiMessage("原本指定的現金單已不存在，沒有寫入。", continueConversation = true)
                    order.cashCollected > 0.0 ->
                        speakAiMessage("這筆已有手動現金資料，為避免覆蓋，沒有寫入。", continueConversation = true)
                    else -> {
                        store.updateManualCash(pending.orderId, pending.amount)
                        lastSignature = ""
                        refreshOverlay()
                        updateBallValues()
                        speakAiMessage("已確認，第" + pending.ordinal + "筆現金單已填入" + formatMoney(pending.amount) + "元。", continueConversation = true)
                    }
                }
                return
            }
            clearPendingCashWrite()
            speakAiMessage("這次沒有收到明確的『確認』，已取消，資料沒有改動。", continueConversation = true)
            return
        }
        // The new core selects the APP operation; existing host APIs perform the navigation.
        val cashDetails = runCatching { voiceAssistantCore?.parseCashWriteRequest(rawText) }.getOrNull()
        val amount = cashDetails?.amount
        val reportQuery = if (amount == null &&
            (semantic?.operation == null ||
                semantic.operation == com.city16011.localai.AssistantOperation.QUERY_CASH_STATS ||
                semantic.operation == com.city16011.localai.AssistantOperation.QUERY_PERIOD_REPORT)
        ) {
            runCatching { voiceAssistantCore?.parseReportQuery(rawText, System.currentTimeMillis()) }.getOrNull()
        } else null
        val operationDecision = semantic?.decision?.nextStep
        val operationMayDispatch = operationDecision == com.city16011.localai.NextStep.PROPOSE_SKILL ||
            operationDecision == com.city16011.localai.NextStep.DECLINE
        if (operationMayDispatch && dispatchCoreOperation(semantic?.operation, rawText, reportQuery)) return
        if (semantic?.operation != null && !operationMayDispatch) {
            speakAiMessage(semantic.message, continueConversation = true)
            return
        }
        if (reportQuery != null) {
            speakAiMessage(dateReportReply(reportQuery), continueConversation = true)
            return
        }

        if (semantic?.operation == null && amount == null) {
            val completedFollowUp = runCatching {
                voiceAssistantCore?.resolveCompletedOrderFollowUp(rawText, System.currentTimeMillis())
            }.getOrNull()
            if (completedFollowUp != null) {
                openMainActivity(
                    2,
                    completedDate = completedFollowUp.date,
                    completedOrdinal = completedFollowUp.ordinal
                )
                speakAiMessage(completedOrderReply(rawText, completedFollowUp.date), continueConversation = true)
                return
            }
        }




        if (semantic?.proposedSkillId == "cash_write" &&
            semantic.operation == com.city16011.localai.AssistantOperation.PREPARE_CASH_WRITE
        ) {
            if (amount == null) {
                speakAiMessage("請一次說明第幾筆現金單和金額，例如「填第2筆現金300」。", continueConversation = true)
                return
            }
            val cashOrders = store.getActiveOrders().filter { it.hasCashPayment || it.cashCollected > 0.0 }
            if (cashOrders.isEmpty()) {
                speakAiMessage("現在沒有需要補填現金的訂單喔。", continueConversation = true)
                return
            }
            val ordinal = cashDetails?.ordinal
            if (ordinal == null) {
                speakAiMessage("請再說一次，明確包含第幾筆現金單和金額，我才不會填錯。", continueConversation = true)
                return
            }
            val index = ordinal - 1
            if (index < 0) {
                speakAiMessage("第幾筆現金單的編號不正確。", continueConversation = true)
                return
            }
            val order = cashOrders.getOrNull(index)
            if (order == null) {
                speakAiMessage("目前沒有第" + (ordinal ?: index + 1) + "筆現金單。", continueConversation = true)
                return
            }
            if (order.cashCollected > 0.0) {
                speakAiMessage("這筆已經填過現金了，我先不覆蓋，避免把原本資料弄掉。", continueConversation = true)
                return
            }
            clearPendingCashWrite()
            val cashTargetReady = voiceAssistantCore?.prepareCashWrite(
                order.orderId, index + 1, amount, System.currentTimeMillis()
            ) == true
            if (!cashTargetReady) {
                speakAiMessage("現金輸入安全檢查未通過，資料沒有寫入。", continueConversation = true)
                return
            }
            pendingCashWrite = PendingCashWrite(order.orderId, amount, index + 1, System.currentTimeMillis())
            handler.postDelayed(pendingCashTimeout, 10_000L)
            speakAiMessage("第" + (index + 1) + "筆現金單，要填" + formatMoney(amount) + "元，這樣對嗎？說『確認』才會寫入。", continueConversation = true)
            return
        }
        val conversationalReply = semantic?.takeIf {
            it.intent in setOf(
                LocalAiIntent.GREETING, LocalAiIntent.CHAT, LocalAiIntent.COMPLAINT,
                LocalAiIntent.JOKE, LocalAiIntent.FOLLOW_UP, LocalAiIntent.CONFIRMATION,
                LocalAiIntent.NEGATION
            )
        }?.message
        speakAiMessage(conversationalReply ?: "這個沒設定。", continueConversation = true)
    }

    private fun reportVoiceDiagnostic(code: String, detail: String, error: Throwable? = null) {
        val message = "語音診斷 $code：$detail"
        val isFailure = code in setOf("V03", "V04", "V05", "V06", "V07", "V09", "V10", "V11")
        if (isFailure) {
            if (error == null) Log.e("VoiceCapture", message) else Log.e("VoiceCapture", message, error)
            val errorCode = Regex("E=\\d+").find(detail)?.value
            val visibleMessage = if (errorCode != null) "$code $errorCode" else code
            android.widget.Toast.makeText(applicationContext, visibleMessage, android.widget.Toast.LENGTH_LONG).show()
        } else {
            Log.d("VoiceCapture", message)
        }
    }

    private fun startVoiceCapture(keepAudioRoute: Boolean = false, resetIdleTimeout: Boolean = true, forceSystemRecognizer: Boolean = false) {
        if (!voiceConversationActive || voiceCaptureActive || aiSpeechActive) {
            reportVoiceDiagnostic("V02", "啟動被狀態條件擋下")
            return
        }
        if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            reportVoiceDiagnostic("V03", "沒有麥克風權限")
            voiceConversationActive = false
            speakAiMessage("這個沒設定。"); return
        }
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            reportVoiceDiagnostic("V04", "手機沒有可用的語音辨識服務")
            endVoiceConversation(); speakAiMessage("目前手機沒有可用的語音辨識服務。"); return
        }
        // 第一順位固定使用手機內建麥克風；只有首次啟動快速失敗時，才嘗試藍牙安全帽。
        if (!keepAudioRoute) releaseVoiceAudioRoute()
        val routedToBluetooth = bluetoothScoStarted
        // 語音球直接使用 Android 系統語音辨識器，避免先走離線辨識造成 zh-TW E=12。
        val useOnDeviceRecognizer = false
        val recognizer = runCatching {
            if (useOnDeviceRecognizer) SpeechRecognizer.createOnDeviceSpeechRecognizer(this)
            else SpeechRecognizer.createSpeechRecognizer(this)
        }.getOrElse { error ->
            reportVoiceDiagnostic("V05", "建立辨識器失敗：${error.javaClass.simpleName}", error)
            endVoiceConversation(); speakAiMessage("助手目前無法啟動語音辨識，請稍後再試。"); return
        }
        speechRecognizer = recognizer; voiceCaptureActive = true; voiceReadyForSpeech = false; voiceSpeechDetected = false
        try {
        recognizer.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: android.os.Bundle?) {
                voiceReadyForSpeech = true
                reportVoiceDiagnostic("V08", "辨識器已就緒，可以說話")
                if (isIdleZeroBall()) startVoiceBall() else if (hasBallData()) startSquareVoiceFrame()
            }
            override fun onBeginningOfSpeech() { voiceSpeechDetected = true; handler.removeCallbacks(voiceIdleTimeout) }
            override fun onRmsChanged(rmsdB: Float) = Unit
            override fun onBufferReceived(buffer: ByteArray?) = Unit
            override fun onPartialResults(partialResults: android.os.Bundle?) { voiceSpeechDetected = true; handler.removeCallbacks(voiceIdleTimeout) }
            override fun onEndOfSpeech() = Unit
            override fun onEvent(eventType: Int, params: android.os.Bundle?) = Unit
            override fun onResults(results: android.os.Bundle?) {
                if (speechRecognizer !== recognizer || !voiceConversationActive) return
                val phrases = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty()
                val normalized = phrases.map {
                    it.replace(Regex("[\\s，。！？、,.!?；;：:「」『』（）()\\\"']"), "")
                        .replace(Regex("^(欸|喂|嘿|嗨)+"), "")
                }
                voiceRestartAttempts = 0
                stopSpeechRecognizerOnly()
                if (normalized.any { p -> listOf("好了", "沒事", "没事", "關閉", "关闭", "拜拜").any(p::contains) }) { endVoiceConversation(); return }
                if (normalized.none(String::isNotBlank)) {
                    val hadSpeech = voiceSpeechDetected; voiceSpeechDetected = false
                    handler.postDelayed({ if (voiceConversationActive) startVoiceCapture(true, hadSpeech) }, 250L); return
                }
                // Examine every ASR candidate: the best transcript is not always returned first.
                // Strip punctuation before matching so "助手。" is still a wake-only utterance.
                val wakeWords = listOf("小助手", "助手", "住手", "主手", "助理")
                val wakeCandidate = normalized.firstOrNull { candidate ->
                    wakeWords.any { candidate.startsWith(it) }
                }
                val utterance = wakeCandidate ?: normalized.firstOrNull(String::isNotBlank).orEmpty()
                val wakeWord = wakeWords.firstOrNull { utterance.startsWith(it) }
                val commandAfterWake = if (wakeWord != null) {
                    utterance.removePrefix(wakeWord)
                        .replace(Regex("^(啊|喔|哦|欸|诶)+"), "")
                        .trim()
                } else utterance
                // Treat a wake phrase with a trailing casual particle as wake-only.
                val wakeOnly = wakeWord != null && commandAfterWake.isBlank()
                voiceRouteAwaitingTts = true
                if (wakeOnly) {
                    speakAiMessage("我在。", continueConversation = true)
                } else {
                    handleVoiceUtterance(commandAfterWake)
                }
            }
            override fun onError(error: Int) {
                if (speechRecognizer !== recognizer || !voiceConversationActive) return
                val hadSpeech = voiceSpeechDetected
                val elapsedSinceStart = android.os.SystemClock.elapsedRealtime() - voiceStartAttemptAtMs
                Log.w("VoiceCapture", "SpeechRecognizer error=$error, retry=$voiceRestartAttempts, elapsed=${elapsedSinceStart}ms")
                // 若離線辨識器不支援繁體中文，改用系統預設辨識器重試一次；保留手機麥克風，不切換藍牙。
                if (error == SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED && useOnDeviceRecognizer &&
                    !voiceLanguageFallbackUsed && voiceConversationActive) {
                    voiceLanguageFallbackUsed = true
                    voiceUseSystemRecognizer = true
                    Log.w("VoiceCapture", "On-device recognizer does not support zh-TW; switching this conversation to system recognizer")
                    stopSpeechRecognizerOnly()
                    handler.post {
                        if (voiceConversationActive && !voiceCaptureActive) {
                            startVoiceCapture(keepAudioRoute = true, resetIdleTimeout = false, forceSystemRecognizer = true)
                        }
                    }
                    return
                }
                // ERROR_NO_MATCH (7) and ERROR_SPEECH_TIMEOUT are ordinary ASR
                // no-result outcomes, not app/recognizer faults. Keep the existing
                // retry/idle handling below, but do not surface a false V07 failure.
                if (error != SpeechRecognizer.ERROR_NO_MATCH &&
                    error != SpeechRecognizer.ERROR_SPEECH_TIMEOUT
                ) {
                    reportVoiceDiagnostic("V07", "SpeechRecognizer 錯誤碼 E=$error（已重試 $voiceRestartAttempts 次）")
                } else {
                    Log.i("VoiceCapture", "SpeechRecognizer returned no match/timeout (error=$error); handled as normal retry")
                }
                stopSpeechRecognizerOnly()
                voiceSpeechDetected = false
                val coldStartError = error == SpeechRecognizer.ERROR_CLIENT ||
                    error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY || error == SpeechRecognizer.ERROR_NETWORK
                if (coldStartError && (elapsedSinceStart in 0..500L || voiceColdStartRetryUsed)) {
                    if (!voiceColdStartRetryUsed && voiceConversationActive) {
                        voiceColdStartRetryUsed = true
                        // 手機麥克風首次啟動失敗後，第二順位才嘗試可用的藍牙安全帽；沒有藍牙就仍用手機麥克風。
                        prepareVoiceAudioRoute()
                        handler.postDelayed({
                            if (voiceConversationActive && !voiceCaptureActive) startVoiceCapture(true, false)
                        }, 250L)
                    } else {
                        endVoiceConversation()
                        speakAiMessage("語音監聽中斷，錯誤碼：$error")
                    }
                    return
                }
                val transientError = error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY ||
                    error == SpeechRecognizer.ERROR_CLIENT ||
                    error == SpeechRecognizer.ERROR_SERVER ||
                    error == SpeechRecognizer.ERROR_AUDIO ||
                    error == SpeechRecognizer.ERROR_NETWORK ||
                    error == SpeechRecognizer.ERROR_NETWORK_TIMEOUT
                if (transientError && voiceRestartAttempts < 3 && voiceIdleDeadlineMs > System.currentTimeMillis()) {
                    voiceRestartAttempts++
                    handler.postDelayed({
                        if (voiceConversationActive && !voiceCaptureActive) startVoiceCapture(true, false)
                    }, 600L)
                } else if (error == SpeechRecognizer.ERROR_NO_MATCH || error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT) {
                    if (voiceIdleDeadlineMs > System.currentTimeMillis()) handler.postDelayed({ if (voiceConversationActive) startVoiceCapture(true, hadSpeech) }, 250L)
                    else endVoiceConversation()
                } else endVoiceConversation()
            }
        })
        } catch (error: Throwable) {
            reportVoiceDiagnostic("V06", "設定辨識監聽器失敗：${error.javaClass.simpleName}", error)
            stopSpeechRecognizerOnly(); endVoiceConversation()
            speakAiMessage("助手目前無法啟動語音辨識，請稍後再試。"); return
        }
        val request = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "zh-TW")
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, false)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 2_500L)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 1_800L)
        }
        runCatching {
            voiceStartAttemptAtMs = android.os.SystemClock.elapsedRealtime()
            recognizer.startListening(request)
            Log.i("VoiceCapture", "startListening returned; waiting for onReadyForSpeech")
            handler.postDelayed({
                if (speechRecognizer === recognizer && voiceCaptureActive && !voiceReadyForSpeech) {
                    reportVoiceDiagnostic("V10", "啟動後 5 秒仍未收到辨識器就緒回報")
                }
            }, 5_000L)
            scheduleVoiceIdleTimeout(resetIdleTimeout)
        }
            .onFailure {
                reportVoiceDiagnostic("V11", "startListening 啟動失敗：${it.javaClass.simpleName}", it)
                stopSpeechRecognizerOnly(); endVoiceConversation()
                speakAiMessage("助手目前無法啟動語音辨識，請稍後再試。")
            }
    }

    private fun endVoiceConversation() {
        handler.removeCallbacks(voiceIdleTimeout); clearPendingCashWrite(); voiceConversationActive = false; voiceRestartAttempts = 0; voiceColdStartRetryUsed = false; voiceLanguageFallbackUsed = false; voiceUseSystemRecognizer = false; voiceStartAttemptAtMs = 0L; voiceSpeechDetected = false; voiceIdleDeadlineMs = 0L
        stopSpeechRecognizerOnly(); voiceRouteAwaitingTts = false; releaseVoiceAudioRoute(); stopVoiceBall(); updateBallValues()
        Log.i("VoiceCapture", "Conversation closed; microphone and communication route released")
    }

    private fun prepareVoiceAudioRoute() {
        val audio = getSystemService(AUDIO_SERVICE) as? AudioManager ?: return
        voiceAudioManager = audio
        previousAudioMode = audio.mode
        bluetoothScoStarted = false

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (checkSelfPermission(android.Manifest.permission.BLUETOOTH_CONNECT) !=
                android.content.pm.PackageManager.PERMISSION_GRANTED
            ) {
                voiceAudioManager = null
                previousAudioMode = null
                return
            }
            runCatching {
                previousCommunicationDevice = audio.communicationDevice
                val devices = audio.availableCommunicationDevices
                val bluetoothDevice =
                    devices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO && it.isSink } ?:
                    devices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BLE_HEADSET && it.isSink }

                if (bluetoothDevice != null) {
                    audio.mode = AudioManager.MODE_IN_COMMUNICATION
                    val routeRequested = audio.setCommunicationDevice(bluetoothDevice)
                    val activeDevice = audio.communicationDevice
                    bluetoothScoStarted = routeRequested && activeDevice != null &&
                        activeDevice.id == bluetoothDevice.id &&
                        (activeDevice.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO || activeDevice.type == AudioDeviceInfo.TYPE_BLE_HEADSET)
                    if (!bluetoothScoStarted) {
                        previousAudioMode?.let { audio.mode = it }
                        voiceAudioManager = null
                        previousAudioMode = null
                        previousCommunicationDevice = null
                    }
                } else {
                    voiceAudioManager = null
                    previousAudioMode = null
                    previousCommunicationDevice = null
                }
            }.onFailure {
                runCatching { previousAudioMode?.let { mode -> audio.mode = mode } }
                voiceAudioManager = null
                previousAudioMode = null
                previousCommunicationDevice = null
                bluetoothScoStarted = false
            }
        } else {
            // 舊版 Android 保留系統預設手機麥克風，避免使用已淘汰的 SCO 強制切換 API。
            voiceAudioManager = null
            previousAudioMode = null
        }
    }

    private fun releaseVoiceAudioRoute() {
        val audio = voiceAudioManager
        voiceAudioManager = null
        if (audio == null) {
            bluetoothScoStarted = false
            previousAudioMode = null
            previousCommunicationDevice = null
            return
        }
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && bluetoothScoStarted) {
                audio.clearCommunicationDevice()
                previousCommunicationDevice?.let { audio.setCommunicationDevice(it) }
            }
            previousAudioMode?.let { audio.mode = it }
        }
        bluetoothScoStarted = false
        previousAudioMode = null
        previousCommunicationDevice = null
    }

    private fun stopSpeechRecognizerOnly() {
        val recognizer = speechRecognizer; speechRecognizer = null; voiceCaptureActive = false; voiceReadyForSpeech = false
        if (recognizer != null) { runCatching { recognizer.cancel() }; runCatching { recognizer.destroy() } }
    }
    private fun stopVoiceCapture() { endVoiceConversation() }

    private fun hasBallData(): Boolean {
        val active = store.getActiveOrders()
        val all = store.getAllOrders()
        return active.isNotEmpty() || ocrPreviewActive ||
            getUberDayBadgeTotal(active, all) > 0
    }

    private fun isIdleZeroBall(): Boolean {
        if (!attached || expanded || ocrPreviewActive) return false
        val active = store.getActiveOrders()
        if (active.isNotEmpty()) return false
        val all = store.getAllOrders()
        val hasCash = active.any { it.hasCashPayment || it.cashCollected > 0.0 }
        return !hasCash && getUberDayBadgeTotal(active, all) <= 0
    }

    private fun startVoiceBall() {
        if (!isIdleZeroBall()) return
        voiceBallActive = true
        // Expand only the temporary voice-ball drawing area; the gold ball itself keeps its original diameter.
        bubble?.let { ball ->
            val lp = ball.layoutParams as? LinearLayout.LayoutParams
            if (lp != null) {
                lp.width = dp(110)
                lp.height = dp(108)
                ball.layoutParams = lp
            }
            ball.setPadding(dp(9), dp(7), dp(9), dp(7))
        }
        windowParams?.let { params ->
            params.width = dp(110)
            params.x = (params.x - dp(22)).coerceAtLeast(0)
            voiceBallOffsetApplied = true
            if (attached) runCatching { windowManager.updateViewLayout(root, params) }
        }
        voiceBallDrawable = VoiceBallDrawable()
        bubble?.background = voiceBallDrawable
        handler.removeCallbacks(voiceBallTick)
        handler.post(voiceBallTick)
        handler.removeCallbacks(voiceBallTimeout)
        if (!voiceConversationActive) handler.postDelayed(voiceBallTimeout, VOICE_BALL_DURATION_MS)
    }

    private fun startAiSpeakingAnimation() {
        if (expanded || appIsVisible || !attached) return
        if (isIdleZeroBall()) {
            startVoiceBall()
        } else if (hasBallData()) {
            startSquareVoiceFrame()
        } else {
            startVoiceBall()
        }
        handler.removeCallbacks(voiceBallTimeout)
    }

    private fun stopAiSpeakingAnimation() {
        if (!aiSpeechActive) return
        aiSpeechActive = false
        stopVoiceBall()
        updateBallValues()
    }

    private fun initializeAiSpeech() {
        textToSpeech = TextToSpeech(applicationContext) { status ->
            if (status == TextToSpeech.SUCCESS) {
                val languageResult = textToSpeech?.setLanguage(Locale.TRADITIONAL_CHINESE)
                ttsReady = languageResult != TextToSpeech.LANG_MISSING_DATA &&
                    languageResult != TextToSpeech.LANG_NOT_SUPPORTED
                textToSpeech?.setSpeechRate(1.0f)
                if (ttsReady) {
                    pendingAiSpeech?.also { message ->
                        val continueConversation = pendingAiSpeechContinueConversation
                        pendingAiSpeech = null
                        pendingAiSpeechContinueConversation = false
                        speakAiMessage(message, continueConversation)
                    }
                }
            }
        }
    }

    private fun speakAiMessage(message: String, continueConversation: Boolean = false) {
        if (!ttsReady || textToSpeech == null) {
            pendingAiSpeech = message
            pendingAiSpeechContinueConversation = continueConversation
            return
        }
        textToSpeech?.setAudioAttributes(android.media.AudioAttributes.Builder()
            .setUsage(if (bluetoothScoStarted && voiceRouteAwaitingTts) android.media.AudioAttributes.USAGE_VOICE_COMMUNICATION else android.media.AudioAttributes.USAGE_MEDIA)
            .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SPEECH).build())
        textToSpeech?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {
                speechPulseStrength = 0.72f
                speechPulseAtMs = android.os.SystemClock.uptimeMillis()
                handler.post { aiSpeechActive = true; startAiSpeakingAnimation() }
            }
            override fun onRangeStart(utteranceId: String?, start: Int, end: Int, frame: Int) {
                val spokenLength = (end - start).coerceAtLeast(1)
                speechPulseStrength = (0.58f + spokenLength.coerceAtMost(8) * 0.045f).coerceAtMost(0.94f)
                speechPulseAtMs = android.os.SystemClock.uptimeMillis()
            }
            override fun onDone(utteranceId: String?) {
                handler.post {
                    if (continueConversation && voiceConversationActive) {
                        voiceRouteAwaitingTts = false
                        handler.postDelayed({ stopAiSpeakingAnimation(); if (voiceConversationActive) startVoiceCapture(true, true) }, 150L)
                    } else {
                        if (voiceRouteAwaitingTts) { voiceRouteAwaitingTts = false; releaseVoiceAudioRoute() }
                        handler.postDelayed({ if (textToSpeech?.isSpeaking != true) stopAiSpeakingAnimation() }, 150L)
                    }
                }
            }
            @Deprecated("Deprecated in Java") override fun onError(utteranceId: String?) { handleTtsCompletionError(continueConversation) }
            override fun onError(utteranceId: String?, errorCode: Int) { handleTtsCompletionError(continueConversation) }
            override fun onStop(utteranceId: String?, interrupted: Boolean) { handleTtsCompletionError(continueConversation) }
        })
        textToSpeech?.speak(message, if (continueConversation) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD, null, "delivery_ai_${System.currentTimeMillis()}")
    }
    private fun handleTtsCompletionError(continueConversation: Boolean) {
        handler.post {
            if (continueConversation && voiceConversationActive) {
                voiceRouteAwaitingTts = false; stopAiSpeakingAnimation(); startVoiceCapture(true, true)
            } else {
                if (voiceRouteAwaitingTts) { voiceRouteAwaitingTts = false; releaseVoiceAudioRoute() }
                stopAiSpeakingAnimation()
            }
        }
    }

    private fun currentSpeechEnvelope(): Float {
        if (!aiSpeechActive) return 0f
        val elapsed = (android.os.SystemClock.uptimeMillis() - speechPulseAtMs).coerceAtLeast(0L)
        return (speechPulseStrength * kotlin.math.exp(-elapsed / 260.0)).toFloat().coerceIn(0f, 1f)
    }

    private fun startSquareVoiceFrame() {
        if (!hasBallData() || expanded) return
        voiceBallActive = true
        voiceBallOffsetApplied = false
        voiceBallDrawable = SquareVoiceFrameDrawable()
        bubble?.background = voiceBallDrawable
        handler.removeCallbacks(voiceBallTick)
        handler.post(voiceBallTick)
        handler.removeCallbacks(voiceBallTimeout)
        if (!voiceConversationActive) handler.postDelayed(voiceBallTimeout, VOICE_BALL_DURATION_MS)
    }

    private fun stopVoiceBall() {
        val wasActive = voiceBallActive
        voiceBallActive = false
        handler.removeCallbacks(voiceBallTick)
        handler.removeCallbacks(voiceBallTimeout)
        voiceBallDrawable = null
        if (wasActive && voiceBallOffsetApplied) {
            windowParams?.let { params ->
                params.x = (params.x + dp(22)).coerceAtMost(
                    (resources.displayMetrics.widthPixels - params.width).coerceAtLeast(0)
                )
            }
        }
        voiceBallOffsetApplied = false
    }

    private fun createPanelDragListener() = View.OnTouchListener { _, event ->
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val params = windowParams ?: return@OnTouchListener false
                dragDownX = event.rawX
                dragDownY = event.rawY
                dragStartX = params.x
                dragStartY = params.y
                dragMoved = false
                true
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = (event.rawX - dragDownX).toInt()
                val dy = (event.rawY - dragDownY).toInt()
                if (abs(dx) > dp(7) || abs(dy) > dp(7)) dragMoved = true
                if (dragMoved) moveOverlay(dragStartX + dx, dragStartY + dy)
                true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> true
            else -> false
        }
    }

    private fun moveOverlay(x: Int, y: Int) {
        val params = windowParams ?: return
        val target = root ?: return
        val screenWidth = resources.displayMetrics.widthPixels
        val screenHeight = resources.displayMetrics.heightPixels
        val width = if (expanded) dp(328) else (windowParams?.width ?: dp(66))
        val height = target.height.takeIf { it > 0 } ?: if (expanded) dp(420) else dp(64)
        val bottomSafe = dp(104)
        params.x = x.coerceIn(0, (screenWidth - width).coerceAtLeast(0))
        params.y = y.coerceIn(dp(24), (screenHeight - height - bottomSafe).coerceAtLeast(dp(24)))
        if (attached) runCatching { windowManager.updateViewLayout(target, params) }
    }

    private fun setExpanded(value: Boolean) {
        if (!attached || expanded == value) return
        expanded = value
        if (!expanded) {
            dismissImagePopup()
            releasePreviewBitmaps()
        }
        val ball = bubble ?: return
        val header = panelHeader ?: return
        val scrollView = scroll ?: return
        ball.visibility = if (expanded) View.GONE else View.VISIBLE
        bubbleDiffBadge?.visibility = if (expanded || bubbleDiffBadge?.tag != true) View.GONE else View.VISIBLE
        header.visibility = if (expanded) View.VISIBLE else View.GONE
        scrollView.visibility = if (expanded) View.VISIBLE else View.GONE
        val params = windowParams ?: return
        params.width = if (expanded) dp(328) else ballWidthForCount(store.getActiveOrders().size)
        params.height = WindowManager.LayoutParams.WRAP_CONTENT
        root?.setBackground(if (expanded) rounded(Color.rgb(19, 27, 41), Color.rgb(59, 82, 117), 12) else null)
        root?.setPadding(if (expanded) dp(1) else 0, if (expanded) dp(1) else 0,
            if (expanded) dp(1) else 0, if (expanded) dp(1) else 0)
        runCatching { windowManager.updateViewLayout(root, params) }
        root?.post { moveOverlay(params.x, params.y) }
        lastSignature = ""
        refreshOverlay()
    }

    private fun refreshOverlay() {
        if (!attached) return
        val orders = store.getActiveOrders()
        val allOrders = store.getAllOrders()
        val groups = orders.groupBy {
            if (it.isStacked || orders.count { order -> order.groupId == it.groupId } > 1) it.groupId else it.orderId
        }
        val hasStack = groups.values.any { it.size > 1 || it.any(DeliveryOrder::isStacked) }
        panelBadge?.visibility = if (hasStack) View.VISIBLE else View.GONE
        updateBallValues()

        val signature = orders.joinToString("|") {
            "${it.orderId},${it.displayOrderId},${it.groupId},${it.storeName},${it.fare},${it.distanceKm},${it.ocrMinutes},${it.cashCollected},${it.hasCashPayment},${it.pickedUpAtMs},${it.deliveredAtMs},${it.createdAtMs},${it.timerStartedAtMs},${it.isStacked},${it.isCompleted},${it.isCancelled},${it.screenshotPath}"
        } + "|" + store.getLawConfig() + "|" + expanded
        if (signature == lastSignature) return
        lastSignature = signature

        val cards = content ?: return
        dismissImagePopup()
        releasePreviewBitmaps()
        cards.removeAllViews()
        if (orders.isEmpty()) {
            cards.addView(TextView(this).apply {
                text = "目前沒有進行中的訂單"
                setTextColor(Color.LTGRAY)
                textSize = 12f
                setPadding(dp(8), dp(14), dp(8), dp(14))
            })
            return
        }

        groups.values.forEachIndexed { groupIndex, group ->
            val groupOrderCount = allOrders.count {
                if (group.first().groupId.isBlank()) it.orderId == group.first().orderId
                else it.groupId == group.first().groupId
            }
            val stacked = group.size > 1 || group.any { it.isStacked }
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(9), dp(1), dp(9), dp(4))
                background = rounded(Color.rgb(55, 65, 81), Color.rgb(107, 114, 128), 9)
            }
            cards.addView(card, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(5) })

            if (!stacked) {
                card.addView(TextView(this).apply {
                    text = "獨立單"
                    setTextColor(Color.rgb(96, 165, 250))
                    textSize = 11f
                    setPadding(dp(6), dp(3), dp(6), dp(3))
                    background = rounded(Color.rgb(107, 114, 128), Color.rgb(107, 114, 128), 10)
                }, LinearLayout.LayoutParams(-2, -2))
            }

            if (stacked) {
                val stackedHeader = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                stackedHeader.addView(TextView(this).apply {
                    text = "夾疊 · ${group.size}單"
                    setTextColor(Color.WHITE)
                    textSize = 13f
                    typeface = Typeface.DEFAULT_BOLD
                })
                stackedHeader.addView(TextView(this).apply {
                    text = "  總額 $" + money(group.sumOf { it.fare })
                    setTextColor(Color.rgb(251, 191, 36))
                    textSize = 13f
                    typeface = Typeface.DEFAULT_BOLD
                })
                card.addView(stackedHeader)
            }

            group.forEachIndexed { orderIndex, order ->
                if (stacked && orderIndex == 1) {
                    card.addView(makeBadge("夾疊", Color.rgb(146, 64, 14)))
                } else if (stacked && orderIndex >= 2) {
                    card.addView(makeBadge("夾", Color.rgb(146, 64, 14)))
                }

                if (stacked) {
                    card.addView(TextView(this).apply {
                        text = "子單 ${orderIndex + 1}"
                        setTextColor(Color.LTGRAY)
                        textSize = 12f
                        setPadding(0, dp(6), 0, 0)
                    })
                }

                if (expanded && order.screenshotPath.isNotBlank()) {
                    val imageFile = File(order.screenshotPath)
                    if (imageFile.isFile) {
                        val bitmap = BitmapFactory.decodeFile(imageFile.absolutePath)
                        if (bitmap != null) {
                            previewBitmaps.add(bitmap)
                            val imageRow = LinearLayout(this).apply {
                                orientation = LinearLayout.VERTICAL
                                clipChildren = true
                                clipToPadding = true
                                setPadding(0, 0, 0, dp(2))
                            }
                            val imageFrame = android.widget.FrameLayout(this).apply {
                                layoutParams = LinearLayout.LayoutParams(-1, dp(140))
                            }
                            val imageBacking = android.view.View(this).apply {
                                setBackgroundColor(Color.rgb(12, 18, 28))
                            }
                            imageFrame.addView(
                                imageBacking,
                                android.widget.FrameLayout.LayoutParams(-1, -1, android.view.Gravity.CENTER)
                            )
                            val preview = ImageView(this).apply {
                                setImageBitmap(bitmap)
                                scaleType = ImageView.ScaleType.FIT_CENTER
                                layoutParams = android.widget.FrameLayout.LayoutParams(-1, -1)
                                setBackgroundColor(Color.TRANSPARENT)
                            }
                            imageFrame.addView(preview)
                            imageFrame.addOnLayoutChangeListener { view, _, _, _, _, _, _, _, _ ->
                                val frameWidth = view.width
                                val frameHeight = view.height
                                if (frameWidth > 0 && frameHeight > 0 && bitmap.width > 0 && bitmap.height > 0) {
                                    val fittedWidth = minOf(
                                        frameWidth.toFloat(),
                                        frameHeight.toFloat() * bitmap.width.toFloat() / bitmap.height.toFloat()
                                    ).toInt().coerceIn(1, frameWidth)
                                    val backingParams = imageBacking.layoutParams as android.widget.FrameLayout.LayoutParams
                                    if (backingParams.width != fittedWidth) {
                                        backingParams.width = fittedWidth
                                        backingParams.gravity = android.view.Gravity.CENTER
                                        imageBacking.layoutParams = backingParams
                                    }
                                }
                            }
                            preview.setOnClickListener { showImagePopup(preview) }
                            imageRow.addView(imageFrame)
                            card.addView(imageRow)
                        }
                    }
                }

                val ratio = DiffEngine.calcRatePerKm(order)
                val ratioColor = when {
                    order.distanceKm <= 0.0 -> Color.LTGRAY
                    ratio < 18.0 -> Color.rgb(248, 113, 113)
                    else -> Color.rgb(96, 165, 250)
                }
                card.addView(TextView(this).apply {
                    val amountText = "\$${money(order.fare)}"
                    val kmText = "${String.format(Locale.TAIWAN, "%.1f", order.distanceKm)}公里"
                    val minutesText = order.ocrMinutes?.let { String.format(Locale.TAIWAN, "%.0f 分鐘", it) }.orEmpty()
                    val ratioText = if (order.distanceKm > 0) "\$" + String.format(Locale.TAIWAN, "%.1f", ratio) else "—"
                    val line = SpannableStringBuilder()
                    fun appendColored(value: String, color: Int) {
                        val spanStart = line.length
                        line.append(value)
                        line.setSpan(ForegroundColorSpan(color), spanStart, line.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    }
                    appendColored(amountText, Color.rgb(74, 222, 128))
                    line.append("  ")
                    appendColored(kmText, Color.rgb(56, 189, 248))
                    if (minutesText.isNotBlank()) {
                        line.append("  ")
                        appendColored(minutesText, Color.rgb(251, 146, 60))
                    }
                    line.append("  ")
                    appendColored(ratioText, ratioColor)
                    text = line
                    textSize = 14f
                })
                val timer = TextView(this).apply {
                    tag = order.timerStartedAtMs
                    setTextColor(Color.WHITE)
                    textSize = 16f
                    typeface = Typeface.DEFAULT_BOLD
                    text = formatElapsed(order.timerStartedAtMs)
                }
                val timerRow = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                timerRow.addView(timer)
                order.bonusAmount?.takeIf { it > 0.0 }?.coerceAtMost(150.0)?.let { bonus ->
                    timerRow.addView(TextView(this).apply {
                        text = "  含基本加成\$${bonus.toInt()}"
                        setTextColor(Color.rgb(251, 191, 36))
                        textSize = 13f
                    })
                }
                card.addView(timerRow)
                val expectedSeconds = DiffEngine.calcOrderLawDiffThresholdSeconds(order, groupOrderCount)
                val expectedMinutes = expectedSeconds / 60L
                val expectedRemainder = expectedSeconds % 60L
                card.addView(TextView(this).apply {
                    text = "預計 ${expectedMinutes}分${String.format(Locale.TAIWAN, "%02d", expectedRemainder)}秒跳差額"
                    setTextColor(Color.WHITE)
                    textSize = 13f
                    typeface = Typeface.DEFAULT_BOLD
                    background = null
                    setPadding(0, 0, 0, 0)
                    addOnLayoutChangeListener { view, _, _, _, _, _, _, _, _ ->
                        if (view.width > 0 && view.height > 0) {
                            (view as TextView).paint.shader = LinearGradient(
                                0f, 0f, view.width.toFloat(), view.height.toFloat(),
                                intArrayOf(
                                    Color.parseColor("#FFFF8A00"),
                                    Color.parseColor("#FFFF8A00"),
                                    Color.parseColor("#00FF8A00")
                                ),
                                floatArrayOf(0f, 0.5f, 1f),
                                Shader.TileMode.CLAMP
                            )
                            view.invalidate()
                        }
                    }
                })
                val lawDiff = DiffEngine.calcOrderLawDiff(
                    order,
                    store.getLawConfig(),
                    groupOrderCount = groupOrderCount
                )
                val diffText = TextView(this).apply {
                    tag = LawDiffViewTag(order, groupOrderCount)
                    text = "專法差額 \$${money(lawDiff)}"
                    setTextColor(Color.rgb(255, 215, 80))
                    textSize = if (lawDiff > 0.0) 17f else 15f
                    typeface = if (lawDiff > 0.0) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
                }
                if (order.hasCashPayment || order.cashCollected > 0.0) {
                    val infoRow = LinearLayout(this).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                    }
                    infoRow.addView(diffText, LinearLayout.LayoutParams(0, -2, 1f))
                    infoRow.addView(TextView(this).apply {
                        text = "現金"
                        setTextColor(Color.rgb(255, 215, 80))
                        textSize = 14f
                        setPadding(0, 0, dp(5), 0)
                    }, LinearLayout.LayoutParams(-2, -2).apply {
                        marginStart = -dp(12)
                    })
                    val cashInput = EditText(this).apply {
                        var confirmedCashText = if (order.cashCollected > 0.0) money(order.cashCollected) else ""
                        var editingCash = false
                        hint = ""
                        setTextColor(Color.WHITE)
                        setHintTextColor(Color.LTGRAY)
                        textSize = 14f
                        setSingleLine(true)
                        inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
                        imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_DONE
                        setText(confirmedCashText)
                        setSelectAllOnFocus(true)
                        setPadding(dp(5), dp(2), dp(5), dp(2))
                        background = rounded(Color.rgb(51, 65, 85), Color.rgb(245, 180, 45), 5)
                        layoutParams = LinearLayout.LayoutParams(dp(65), dp(40))
                        onFocusChangeListener = View.OnFocusChangeListener { _, hasFocus ->
                            val params = windowParams
                            if (hasFocus) {
                                editingCash = true
                                params?.flags = (params?.flags ?: 0) and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE.inv()
                                params?.softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING
                                if (attached && params != null) runCatching { windowManager.updateViewLayout(root, params) }
                            } else {
                                if (editingCash) {
                                    // 未按鍵盤確認就離開：還原上次已確認金額，不寫入空值或暫存值。
                                    setText(confirmedCashText)
                                    editingCash = false
                                }
                                params?.flags = (params?.flags ?: 0) or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                                if (attached && params != null) runCatching { windowManager.updateViewLayout(root, params) }
                            }
                        }
                        fun confirmCashInput() {
                            val entered = text.toString().trim().toDoubleOrNull()
                            if (entered != null && entered >= 0.0) {
                                store.updateManualCash(order.orderId, entered)
                                confirmedCashText = if (entered > 0.0) money(entered) else ""
                            } else {
                                setText(confirmedCashText)
                            }
                            editingCash = false
                            clearFocus()
                            (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager)
                                .hideSoftInputFromWindow(windowToken, 0)
                            lastSignature = ""
                            refreshOverlay()
                        }
                        setOnEditorActionListener { _, actionId, _ ->
                            if (actionId == android.view.inputmethod.EditorInfo.IME_ACTION_DONE) {
                                confirmCashInput()
                                true
                            } else false
                        }
                        setOnClickListener {
                            if (!hasFocus()) {
                                requestFocus()
                                post {
                                    setSelection(0, text.length)
                                    (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager)
                                        .showSoftInput(this, InputMethodManager.SHOW_IMPLICIT)
                                }
                            } else {
                                selectAll()
                                (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager)
                                    .showSoftInput(this, InputMethodManager.SHOW_IMPLICIT)
                            }
                        }
                    }
                    infoRow.addView(cashInput)
                    card.addView(infoRow)
                } else {
                    card.addView(diffText)
                }
                if (order.pickedUpAtMs > 0L) {
                    card.addView(makeBadge("已取餐", Color.rgb(146, 64, 14)))
                } else {
                    card.addView(makeBadge("待取餐", Color.rgb(71, 85, 105)))
                }

                val actions = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    setPadding(0, dp(6), 0, dp(2))
                }
                val cancel = makeButton("取消", Color.rgb(185, 28, 28)).apply {
                    backgroundTintList = null
                    background = OverlayActionCapsuleLineDrawable(Color.rgb(255, 138, 128), resources.displayMetrics.density)
                }
                val pickup = makeButton(if (order.pickedUpAtMs > 0L) "已取餐" else "待取餐", Color.rgb(180, 83, 9)).apply {
                    backgroundTintList = null
                    background = OverlayActionCapsuleLineDrawable(Color.rgb(255, 213, 128), resources.displayMetrics.density)
                }
                val deliver = makeButton("送達", Color.rgb(37, 99, 235)).apply {
                    backgroundTintList = null
                    background = OverlayActionCapsuleLineDrawable(Color.rgb(144, 202, 249), resources.displayMetrics.density)
                }
                listOf(cancel, pickup, deliver).forEachIndexed { index, button ->
                    actions.addView(button, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                        if (index > 0) marginStart = dp(4)
                    })
                }
                cancel.setOnClickListener { performOrderAction(order.orderId, ACTION_CANCEL_ORDER) }
                pickup.isEnabled = order.pickedUpAtMs <= 0L
                pickup.alpha = if (pickup.isEnabled) 1f else 0.65f
                pickup.setOnClickListener { performOrderAction(order.orderId, ACTION_PICKUP_ORDER) }
                deliver.setOnClickListener { performOrderAction(order.orderId, ACTION_DELIVER_ORDER) }
                card.addView(actions)

                if (orderIndex < group.lastIndex) {
                    card.addView(View(this).apply { setBackgroundColor(Color.rgb(71, 85, 105)) },
                        LinearLayout.LayoutParams(-1, dp(1)))
                }
            }
        }
    }

    private fun showImagePopup(source: ImageView) {
        if (imagePopup != null || !source.isAttachedToWindow) return

        val screenWidth = resources.displayMetrics.widthPixels
        val screenHeight = resources.displayMetrics.heightPixels
        val sourceBitmap = (source.drawable as? BitmapDrawable)?.bitmap ?: return
        if (sourceBitmap.width <= 0 || sourceBitmap.height <= 0) return

        val maxWidth = (screenWidth - dp(32)).coerceAtLeast(dp(1))
        val maxHeight = (screenHeight - dp(64)).coerceAtLeast(dp(1))
        val scale = minOf(
            2.0,
            maxWidth.toDouble() / sourceBitmap.width,
            maxHeight.toDouble() / sourceBitmap.height
        )
        val popupWidth = (sourceBitmap.width * scale).toInt().coerceAtLeast(1)
        val popupHeight = (sourceBitmap.height * scale).toInt().coerceAtLeast(1)
        val popupBitmap = if (popupWidth == sourceBitmap.width && popupHeight == sourceBitmap.height) {
            sourceBitmap.copy(Bitmap.Config.ARGB_8888, false)
        } else {
            Bitmap.createScaledBitmap(sourceBitmap, popupWidth, popupHeight, true)
        }

        val popup = ImageView(this).apply {
            setImageBitmap(popupBitmap)
            scaleType = ImageView.ScaleType.FIT_CENTER
            setBackgroundColor(Color.TRANSPARENT)
        }
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            popupHeight,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = ((screenWidth - popupWidth) / 2).coerceAtLeast(0)
            y = ((screenHeight - popupHeight) / 2).coerceAtLeast(0)
        }

        var downRawX = 0f
        var downRawY = 0f
        var startX = 0
        var startY = 0
        var dragged = false
        val dragThreshold = dp(10)

        popup.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = event.rawX
                    downRawY = event.rawY
                    startX = params.x
                    startY = params.y
                    dragged = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - downRawX).toInt()
                    val dy = (event.rawY - downRawY).toInt()
                    if (dx * dx + dy * dy > dragThreshold * dragThreshold) dragged = true
                    if (dragged) {
                        params.x = (startX + dx).coerceIn(0, (screenWidth - popupWidth).coerceAtLeast(0))
                        params.y = (startY + dy).coerceIn(0, (screenHeight - popupHeight).coerceAtLeast(0))
                        runCatching { windowManager.updateViewLayout(popup, params) }
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!dragged) dismissImagePopup()
                    true
                }
                MotionEvent.ACTION_CANCEL -> true
                else -> true
            }
        }

        runCatching {
            windowManager.addView(popup, params)
            imagePopup = popup
        }
    }

    private fun dismissImagePopup() {
        val popup = imagePopup ?: return
        imagePopup = null
        runCatching {
            if (popup.isAttachedToWindow) windowManager.removeView(popup)
        }
        val drawable = popup.drawable
        popup.setImageDrawable(null)
        (drawable as? BitmapDrawable)?.bitmap?.let { bitmap ->
            if (!bitmap.isRecycled) bitmap.recycle()
        }
    }

    private fun updateBallValues() {
        val currentDaytime = isTaiwanDaytime()
        if (currentDaytime != isDaytime) {
            isDaytime = currentDaytime
            idleBlueSweepDrawable?.invalidateSelf()
        }
        if (!attached) return
        val active = store.getActiveOrders()
        val all = store.getAllOrders()
        val activeGroups = active.groupBy { order ->
            if (order.isStacked || active.count { it.groupId == order.groupId } > 1) order.groupId
            else order.orderId
        }
        val hasStack = ocrPreviewStacked || activeGroups.values.any { group ->
            group.size > 1 || group.any { it.isStacked }
        }
        val hasCashOrder = active.any { it.hasCashPayment || it.cashCollected > 0.0 }
        val total = getUberDayBadgeTotal(active, all)
        val badgeValue = if (total > 0) "+\$" + total else ""
        bubbleDiffBadge?.let {
            if (it.text.toString() != badgeValue) it.text = badgeValue
            it.setTextColor(Color.rgb(255, 229, 138))
            it.tag = total > 0
            it.visibility = if (total > 0 && !expanded) View.VISIBLE else View.GONE
        }

        val hasExtraContent = hasStack || hasCashOrder || total > 0
        val displayedCount = active.size + if (ocrPreviewActive) 1 else 0
        updateIdleBlueSweep(displayedCount == 0 && !hasExtraContent, hasExtraContent)
        bubbleCount?.let {
            val value = (active.size + if (ocrPreviewActive) 1 else 0).toString()
            if (it.text.toString() != value) it.text = value
            it.setTextColor(Color.WHITE)
            it.textSize = when {
                (active.size + (if (ocrPreviewActive) 1 else 0)) >= 100 -> 17f
                (active.size + (if (ocrPreviewActive) 1 else 0)) >= 10 -> 18f
                else -> 20f
            }
        }
        val countTextWidth = bubbleCount?.let { it.paint.measureText(displayedCount.toString()).toInt() } ?: dp(20)
        val stackWidth = if (hasStack) (bubbleStack?.paint?.measureText("夾疊")?.toInt() ?: 0) else 0
        val cashWidth = if (hasCashOrder) (bubbleCash?.paint?.measureText("現金")?.toInt() ?: 0) else 0
        val badgeWidth = if (total > 0) {
            (bubbleDiffBadge?.let { it.paint.measureText(badgeValue).toInt() } ?: 0) + dp(8)
        } else 0
        val labelsWidth = if (hasStack || hasCashOrder) { stackWidth + cashWidth + (if (hasStack && hasCashOrder) dp(1) else 0) } else 0
        val contentWidth = maxOf(countTextWidth, labelsWidth, badgeWidth)
        val countHeight = bubbleCount?.let { it.lineHeight + it.paddingTop + it.paddingBottom } ?: dp(25)
        val labelsHeight = if (hasStack || hasCashOrder) {
            maxOf(
                bubbleStack?.let { it.lineHeight + it.paddingTop + it.paddingBottom } ?: 0,
                bubbleCash?.let { it.lineHeight + it.paddingTop + it.paddingBottom } ?: 0
            )
        } else 0
        val diffHeight = if (total > 0) {
            (bubbleDiffBadge?.let { it.lineHeight + it.paddingTop + it.paddingBottom } ?: dp(18)) + dp(2)
        } else 0
        val contentHeight = countHeight + labelsHeight + diffHeight
        val bothLabels = hasStack && hasCashOrder
        val hasStatusLabels = hasStack || hasCashOrder
        val extraVerticalSpace = if (bothLabels) dp(5) else if (hasStatusLabels && total > 0) dp(10) else dp(14)
        val ballWidth = if (bothLabels) {
            contentWidth + dp(2)
        } else if (hasStatusLabels) {
            maxOf(contentWidth + dp(26), ballWidthForCount(displayedCount))
        } else if (hasExtraContent) {
            if (total > 0 && !hasStatusLabels) {
                maxOf(contentWidth + dp(6), contentHeight + dp(6))
            } else {
                maxOf(contentWidth + dp(26), contentHeight + extraVerticalSpace)
            }
        } else ballWidthForCount(displayedCount)
        val ballHeight = if (hasStatusLabels) {
            contentHeight + extraVerticalSpace
        } else if (hasExtraContent) {
            if (total > 0 && !hasStatusLabels) ballWidth
            else maxOf(contentHeight + extraVerticalSpace, ballWidth)
        } else ballHeightForCount(displayedCount)

        var ballSizeChanged = false
        if (!voiceBallActive) {
            bubble?.let { ball ->
                val lp = ball.layoutParams as? LinearLayout.LayoutParams
                if (lp != null && (lp.width != ballWidth || lp.height != ballHeight)) {
                    lp.width = ballWidth
                    lp.height = ballHeight
                    ball.layoutParams = lp
                    ballSizeChanged = true
                }
            }
        }
        bubbleStack?.visibility = if (hasStack) View.VISIBLE else View.GONE
        bubbleCash?.let {
            val value = if (hasCashOrder) "現金" else ""
            if (it.text.toString() != value) it.text = value
            it.visibility = if (hasCashOrder) View.VISIBLE else View.GONE
        }
        val hasDiffOnly = total > 0 && !hasStatusLabels
        bubble?.setPadding(
            if (bothLabels) dp(1) else if (hasDiffOnly) dp(3) else dp(9),
            if (hasStack || hasCashOrder) dp(0) else if (hasDiffOnly) dp(3) else dp(7),
            if (bothLabels) dp(1) else if (hasDiffOnly) dp(3) else dp(9),
            if (bothLabels) dp(2) else if (hasDiffOnly) dp(3) else dp(7)
        )
        bubble?.gravity = when {
            hasStack || hasCashOrder -> Gravity.TOP or Gravity.CENTER_HORIZONTAL
            hasDiffOnly -> Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            else -> Gravity.CENTER
        }
        if (displayedCount > 0 && !voiceBallActive) {
            bubble?.background = bubbleBlueBackground(hasExtraContent)
        }
        windowParams?.let { params ->
            if (!expanded && !voiceBallActive && (params.width != ballWidth || ballSizeChanged)) {
                params.width = ballWidth
                if (attached) runCatching { windowManager.updateViewLayout(root, params) }
            }
        }
    }

    private fun ballWidthForCount(count: Int): Int = when {
        count >= 100 -> dp(94)
        count >= 10 -> dp(82)
        else -> dp(66)
    }

    private fun ballHeightForCount(count: Int): Int = when {
        count >= 100 -> dp(82)
        count >= 10 -> dp(74)
        else -> dp(64)
    }

    private fun getUberDayBadgeTotal(activeOrders: List<DeliveryOrder>, allOrders: List<DeliveryOrder>): Int {
        val day = Calendar.getInstance().apply {
            if (get(Calendar.HOUR_OF_DAY) < 4) add(Calendar.DAY_OF_YEAR, -1)
        }
        val dayKey = SimpleDateFormat("yyyyMMdd", Locale.TAIWAN).format(day.time)
        val prefs = getSharedPreferences("overlay_badge_day", MODE_PRIVATE)
        val settled = store.settledLawDiffTotal
        if (prefs.getString("uber_day_key", null) != dayKey ||
            !prefs.contains("settled_baseline_bits")) {
            val dayStart = (day.clone() as Calendar).apply {
                set(Calendar.HOUR_OF_DAY, 4)
                set(Calendar.MINUTE, 0)
                set(Calendar.SECOND, 0)
                set(Calendar.MILLISECOND, 0)
            }.timeInMillis
            val completedToday = allOrders.filter {
                it.isCompleted && !it.isCancelled && it.deliveredAtMs >= dayStart
            }.sumOf { order ->
                val groupCount = allOrders.count {
                    if (order.groupId.isBlank()) it.orderId == order.orderId else it.groupId == order.groupId
                }
                DiffEngine.calcOrderLawDiff(order, store.getLawConfig(), groupOrderCount = groupCount)
            }
            val baseline = (settled - completedToday).coerceAtLeast(0.0)
            prefs.edit().putString("uber_day_key", dayKey)
                .putLong("settled_baseline_bits", baseline.toRawBits()).apply()
        }
        val baseline = Double.fromBits(prefs.getLong("settled_baseline_bits", settled.toRawBits()))
        val activeDiff = activeOrders.sumOf { order ->
            val groupCount = allOrders.count {
                if (order.groupId.isBlank()) it.orderId == order.orderId else it.groupId == order.groupId
            }
            DiffEngine.calcOrderLawDiff(order, store.getLawConfig(), groupOrderCount = groupCount)
        }
        return ((settled - baseline).coerceAtLeast(0.0) + activeDiff).roundToInt().coerceIn(0, 9999)
    }

    private fun showCashInput(order: DeliveryOrder) {
        val input = EditText(this).apply {
            hint = "手動輸入現金（不走 OCR）"
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
            setText(money(order.cashCollected))
        }
        AlertDialog.Builder(this)
            .setTitle("收取現金")
            .setView(input)
            .setPositiveButton("確認") { _, _ ->
                val value = input.text.toString().toDoubleOrNull() ?: 0.0
                store.updateManualCash(order.orderId, value)
                lastSignature = ""
                refreshOverlay()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun convexGoldBadge(): GradientDrawable =
        GradientDrawable(
            GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(Color.rgb(255, 236, 150), Color.rgb(245, 180, 45), Color.rgb(190, 125, 20))
        ).apply {
            cornerRadius = dp(999).toFloat()
            setStroke(dp(1), Color.rgb(255, 225, 125))
        }

    private fun updateIdleBlueSweep(idle: Boolean, hasExtraContent: Boolean) {
        val ball = bubble ?: return
        if (voiceBallActive) {
            voiceBallDrawable?.let { ball.background = it }
            return
        }
        if (idle) {
            if (idleBlueSweepDrawable == null) {
                idleBlueSweepDrawable = IdlePurpleRedSweepDrawable()
            }
            // Re-apply the original marquee after the temporary voice-ball background is removed.
            ball.background = idleBlueSweepDrawable
            if (!idleBlueSweepActive) {
                idleBlueSweepActive = true
                handler.removeCallbacks(idleBlueSweepTick)
                handler.post(idleBlueSweepTick)
            }
        } else {
            stopIdleBlueSweep()
            idleBlueSweepDrawable = null
            ball.background = bubbleBlueBackground(hasExtraContent)
        }
    }

    private inner class VoiceBallDrawable : android.graphics.drawable.Drawable() {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val density = resources.displayMetrics.density
        private fun dpF(value: Float) = value * density

        override fun draw(canvas: Canvas) {
            val b = bounds
            val width = b.width().toFloat()
            val height = b.height().toFloat()
            if (width <= 0f || height <= 0f) return

            val cx = b.exactCenterX()
            val cy = b.exactCenterY()
            // The view grows temporarily, while this radius keeps the gold ball the same size.
            val radius = minOf(width, height) * 0.48f
            val innerRadius = radius - dpF(22.0f)
            val speech = currentSpeechEnvelope()

            // Three blue rings react to TTS speech segments and fade during pauses, outside the fixed gold frame.
            // Each ring has its own phase so the expansion travels outward in waves.
            paint.shader = null
            paint.style = Paint.Style.STROKE
            paint.strokeCap = Paint.Cap.ROUND
            for (index in 0..2) {
                val pulse = (speech * (0.72f + index * 0.14f)).coerceIn(0f, 1f)
                val baseOffset = 4.0f + index * 5.0f
                val outwardTravel = pulse * 4.5f
                val ringRadius = innerRadius + dpF(baseOffset + outwardTravel)
                paint.color = Color.argb(
                    (85 + pulse * 170).toInt().coerceIn(0, 255), 35, 155, 255
                )
                paint.strokeWidth = dpF(3.2f)
                canvas.drawCircle(cx, cy, ringRadius, paint)
            }

            // Dark blue base fills the interior.
            paint.style = Paint.Style.FILL
            paint.alpha = 255
            paint.color = Color.rgb(5, 18, 43)
            canvas.drawCircle(cx, cy, innerRadius, paint)

            // Three thick vertical blue light columns fill the circular interior.
            // Clip them to the inner circle so no light spills over the gold frame.
            val interiorSave = canvas.save()
            canvas.clipPath(Path().apply {
                addCircle(cx, cy, innerRadius - dpF(1.0f), Path.Direction.CW)
            })
            paint.style = Paint.Style.STROKE
            paint.strokeCap = Paint.Cap.ROUND
            // Broad, voice-assistant-style columns: spread across and fill the ball interior.
            val columnX = floatArrayOf(cx - dpF(15.5f), cx, cx + dpF(15.5f))
            for (index in columnX.indices) {
                // Independent, layered movement makes the columns feel like a live speech waveform.
                val columnWeight = 0.78f + index * 0.11f
                val wave = (0.08f + speech * columnWeight).coerceIn(0.06f, 1f)
                val halfHeight = innerRadius * (0.24f + wave * 0.70f)
                val top = cy - halfHeight
                val bottom = cy + halfHeight
                paint.color = Color.argb(
                    (35 + wave * 55).toInt().coerceIn(0, 255), 25, 135, 255
                )
                paint.strokeWidth = dpF(19.0f)
                canvas.drawLine(columnX[index], top, columnX[index], bottom, paint)
                paint.color = Color.argb(
                    (125 + wave * 130).toInt().coerceIn(0, 255), 45, 175, 255
                )
                paint.strokeWidth = dpF(12.5f)
                canvas.drawLine(columnX[index], top, columnX[index], bottom, paint)
            }
            canvas.restoreToCount(interiorSave)

            // Thick gold circular frame separates the interior from the outer blue rings.
            paint.style = Paint.Style.STROKE
            paint.strokeCap = Paint.Cap.ROUND
            paint.strokeWidth = dpF(4.2f)
            paint.color = Color.rgb(255, 205, 75)
            canvas.drawCircle(cx, cy, innerRadius, paint)
            paint.strokeCap = Paint.Cap.BUTT
        }

        override fun setAlpha(alpha: Int) { paint.alpha = alpha }
        override fun setColorFilter(colorFilter: android.graphics.ColorFilter?) {
            paint.colorFilter = colorFilter
        }
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
    }

    private inner class SquareVoiceFrameDrawable : android.graphics.drawable.Drawable() {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val density = resources.displayMetrics.density
        private fun dpF(value: Float) = value * density

        override fun draw(canvas: Canvas) {
            val b = bounds
            val w = b.width().toFloat()
            val h = b.height().toFloat()
            if (w <= 0f || h <= 0f) return
            val cx = b.exactCenterX()
            val cy = b.exactCenterY()
            // Match the live data bubble's full square footprint instead of drawing a small inset square.
            val halfW = w / 2f - dpF(2f)
            val halfH = h / 2f - dpF(2f)
            val side = minOf(halfW, halfH) * 2f
            val half = side / 2f
            val speech = currentSpeechEnvelope()
            val base = RectF(cx - half, cy - half, cx + half, cy + half)

            // Preserve the existing day/night blue background, changing only its shape treatment.
            paint.shader = null
            paint.style = Paint.Style.FILL
            paint.color = if (isDaytime) Color.rgb(30, 115, 220) else Color.rgb(18, 48, 92)
            canvas.drawRoundRect(base, dpF(4f), dpF(4f), paint)

            // Three thick blue square pulse rings expand outward and contract in sequence.
            paint.style = Paint.Style.STROKE
            paint.strokeCap = Paint.Cap.SQUARE
            for (index in 0..2) {
                val pulse = (speech * (0.72f + index * 0.14f)).coerceIn(0f, 1f)
                val outward = dpF(2.0f + index * 3.5f + pulse * 3.0f)
                val rect = RectF(base).apply { inset(-outward, -outward) }
                paint.color = Color.argb((105 + pulse * 150).toInt(), 35, 145, 255)
                paint.strokeWidth = dpF(4.0f)
                canvas.drawRect(rect, paint)
            }

            // Blue voice columns stay inside the square and behind all TextViews.
            val save = canvas.save()
            canvas.clipRect(base)
            paint.style = Paint.Style.STROKE
            paint.strokeCap = Paint.Cap.ROUND
            val xs = floatArrayOf(cx - side * 0.23f, cx, cx + side * 0.23f)
            for (i in xs.indices) {
                // Each column changes height independently, like a speaking waveform.
                val wave = (0.08f + speech * (0.78f + i * 0.11f)).coerceIn(0.06f, 1f)
                val halfHeight = side * 0.5f * (0.24f + wave * 0.70f)
                val top = cy - halfHeight
                val bottom = cy + halfHeight
                paint.color = Color.argb((35 + wave * 55).toInt(), 25, 135, 255)
                paint.strokeWidth = dpF(17f)
                canvas.drawLine(xs[i], top, xs[i], bottom, paint)
                paint.color = Color.argb((125 + wave * 130).toInt(), 45, 175, 255)
                paint.strokeWidth = dpF(10.5f)
                canvas.drawLine(xs[i], top, xs[i], bottom, paint)
            }
            canvas.restoreToCount(save)

            // Fixed gold square frame.
            paint.style = Paint.Style.STROKE
            paint.strokeCap = Paint.Cap.SQUARE
            paint.strokeWidth = dpF(4.2f)
            paint.color = Color.rgb(255, 205, 75)
            canvas.drawRect(base, paint)
            paint.strokeCap = Paint.Cap.BUTT
        }

        override fun setAlpha(alpha: Int) { paint.alpha = alpha }
        override fun setColorFilter(colorFilter: android.graphics.ColorFilter?) {
            paint.colorFilter = colorFilter
        }
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
    }

    private fun stopIdleBlueSweep() {
        idleBlueSweepActive = false
        handler.removeCallbacks(idleBlueSweepTick)
        idleBlueSweepDrawable = null
    }

    private inner class IdlePurpleRedSweepDrawable : android.graphics.drawable.Drawable() {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val cycleMs = 680L

        override fun draw(canvas: Canvas) {
            val bounds = bounds
            val width = bounds.width().toFloat()
            val height = bounds.height().toFloat()
            if (width <= 0f || height <= 0f) return

            val save = canvas.save()
            canvas.translate(bounds.left.toFloat(), bounds.top.toFloat())
            canvas.clipPath(Path().apply { addOval(RectF(0f, 0f, width, height), Path.Direction.CW) })

            // Keep the original idle marquee appearance; day/night colors apply only when data exists.
            paint.shader = null
            paint.style = Paint.Style.FILL
            paint.color = Color.rgb(217, 184, 242)
            canvas.drawOval(0f, 0f, width, height, paint)

            val beamWidth = width * 1.30f
            val progress = (android.os.SystemClock.uptimeMillis() % cycleMs).toFloat() / cycleMs
            val beamLeft = -beamWidth + (width + beamWidth) * progress
            paint.shader = LinearGradient(
                beamLeft, 0f, beamLeft + beamWidth, 0f,
                intArrayOf(
                    Color.TRANSPARENT,
                    Color.argb(150, 220, 55, 30),
                    Color.rgb(255, 128, 96),
                    Color.argb(230, 255, 87, 51),
                    Color.TRANSPARENT
                ),
                floatArrayOf(0f, 0.22f, 0.5f, 0.76f, 1f),
                Shader.TileMode.CLAMP
            )
            canvas.drawRect(beamLeft, 0f, beamLeft + beamWidth, height, paint)
            paint.shader = null

            paint.style = Paint.Style.STROKE
            paint.strokeWidth = dp(1).toFloat()
            paint.color = Color.argb(170, 255, 87, 51)
            canvas.drawOval(dp(1).toFloat(), dp(1).toFloat(),
                width - dp(1).toFloat(), height - dp(1).toFloat(), paint)
            paint.style = Paint.Style.FILL
            canvas.restoreToCount(save)
        }

        override fun setAlpha(alpha: Int) { paint.alpha = alpha }
        override fun setColorFilter(colorFilter: android.graphics.ColorFilter?) {
            paint.colorFilter = colorFilter
        }
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
    }

    private fun isTaiwanDaytime(): Boolean {
        val taiwanTimeZone = java.util.TimeZone.getTimeZone("Asia/Taipei")
        val now = java.util.GregorianCalendar(taiwanTimeZone, Locale.US)
        val dayOfYear = now.get(java.util.Calendar.DAY_OF_YEAR)
        val currentMinutes = now.get(java.util.Calendar.HOUR_OF_DAY) * 60 +
            now.get(java.util.Calendar.MINUTE)

        // NOAA solar-position approximation for Taipei; no location permission is used.
        val latitude = Math.toRadians(25.0330)
        val longitude = 121.5654
        val gamma = 2.0 * Math.PI / 365.0 * (dayOfYear - 1)
        val equationOfTime = 229.18 * (
            0.000075 +
                0.001868 * kotlin.math.cos(gamma) -
                0.032077 * kotlin.math.sin(gamma) -
                0.014615 * kotlin.math.cos(2.0 * gamma) -
                0.040849 * kotlin.math.sin(2.0 * gamma)
            )
        val declination =
            0.006918 -
                0.399912 * kotlin.math.cos(gamma) +
                0.070257 * kotlin.math.sin(gamma) -
                0.006758 * kotlin.math.cos(2.0 * gamma) +
                0.000907 * kotlin.math.sin(2.0 * gamma) -
                0.002697 * kotlin.math.cos(3.0 * gamma) +
                0.00148 * kotlin.math.sin(3.0 * gamma)

        val cosineHourAngle = (
            kotlin.math.cos(Math.toRadians(90.833)) /
                (kotlin.math.cos(latitude) * kotlin.math.cos(declination)) -
                kotlin.math.tan(latitude) * kotlin.math.tan(declination)
            ).coerceIn(-1.0, 1.0)
        val daylightMinutes = 8.0 * Math.toDegrees(kotlin.math.acos(cosineHourAngle))
        val solarNoonMinutes = 720.0 - 4.0 * longitude - equationOfTime + 480.0
        val sunriseMinutes = solarNoonMinutes - daylightMinutes / 2.0
        val sunsetMinutes = solarNoonMinutes + daylightMinutes / 2.0

        return currentMinutes >= sunriseMinutes && currentMinutes < sunsetMinutes
    }

    private fun bubbleBlueBackground(hasExtraContent: Boolean): GradientDrawable =
        GradientDrawable().apply {
            setColor(if (isDaytime) Color.rgb(30, 115, 220) else Color.rgb(18, 48, 92))
            cornerRadius = dp(if (hasExtraContent) 12 else 999).toFloat()
            setStroke(dp(1), if (isDaytime) Color.rgb(105, 170, 255) else Color.rgb(30, 49, 72))
        }

    private fun updateTimers() {
        val cards = content ?: return
        updateTimerViews(cards)
    }

    private fun updateTimerViews(view: View) {
        if (view is TextView) {
            val start = view.tag as? Long
            if (start != null && start > 0L) {
                val value = formatElapsed(start)
                if (view.text.toString() != value) view.text = value
            }
            val diffTag = view.tag as? LawDiffViewTag
            if (diffTag != null) {
                val diff = DiffEngine.calcOrderLawDiff(
                    diffTag.order, store.getLawConfig(),
                    groupOrderCount = diffTag.groupOrderCount
                )
                val value = "專法差額 \$${money(diff)}"
                if (view.text.toString() != value) view.text = value
                view.setTextColor(Color.rgb(255, 215, 80))
                view.textSize = if (diff > 0.0) 17f else 15f
                view.typeface = if (diff > 0.0) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
            }
        } else if (view is android.view.ViewGroup) {
            for (i in 0 until view.childCount) updateTimerViews(view.getChildAt(i))
        }
    }

    private fun performOrderAction(orderId: String, action: String) {
        when (action) {
            ACTION_CANCEL_ORDER -> store.cancelOrder(orderId)
            ACTION_PICKUP_ORDER -> store.markPickedUp(orderId)
            ACTION_DELIVER_ORDER -> store.markDelivered(orderId)
        }
        lastSignature = ""
        refreshOverlay()
    }

    private fun releasePreviewBitmaps() {
        val cards = content
        if (cards != null) clearImageViews(cards)
        previewBitmaps.forEach { if (!it.isRecycled) it.recycle() }
        previewBitmaps.clear()
    }

    private fun clearImageViews(view: View) {
        if (view is ImageView) {
            view.setImageDrawable(null)
        } else if (view is android.view.ViewGroup) {
            for (i in 0 until view.childCount) clearImageViews(view.getChildAt(i))
        }
    }

    private fun makeBadge(text: String, color: Int): TextView =
        TextView(this).apply {
            this.text = text
            setTextColor(Color.WHITE)
            textSize = 11f
            setPadding(dp(6), dp(3), dp(6), dp(3))
            background = rounded(color, color, 10)
        }

    private fun actionGradient(startColor: Int, endColor: Int): GradientDrawable =
        GradientDrawable(
            GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(startColor, endColor)
        ).apply {
            cornerRadius = dp(999).toFloat()
            val frameColor = Color.rgb(
                (Color.red(startColor) + 255) / 2,
                (Color.green(startColor) + 255) / 2,
                (Color.blue(startColor) + 255) / 2
            )
            // 膠囊四周完整提亮，不只讓上緣出現一條亮線。
            setStroke(dp(2), frameColor)
        }

    private fun makeButton(text: String, color: Int): Button =
        Button(this).apply {
            this.text = text
            textSize = 11f
            isAllCaps = false
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            minHeight = dp(42)
            minimumHeight = dp(42)
            setPadding(dp(4), dp(8), dp(4), dp(8))
            backgroundTintList = android.content.res.ColorStateList.valueOf(color)
        }

    private fun rounded(color: Int, stroke: Int, radius: Int): GradientDrawable =
        GradientDrawable().apply {
            setColor(color)
            cornerRadius = dp(radius).toFloat()
            setStroke(dp(1), stroke)
        }

    private fun money(value: Double): String =
        if (value % 1.0 == 0.0) value.toInt().toString()
        else String.format(Locale.TAIWAN, "%.1f", value)

    private fun formatClock(seconds: Long): String {
        val h = seconds / 3600L
        val m = (seconds / 60L) % 60L
        val s = seconds % 60L
        return if (h > 0L) String.format(Locale.TAIWAN, "%02d:%02d:%02d", h, m, s)
        else String.format(Locale.TAIWAN, "%02d:%02d", m, s)
    }

    private fun formatElapsed(startMs: Long, nowMs: Long = System.currentTimeMillis()): String =
        formatClock(((nowMs - startMs) / 1000L).coerceAtLeast(0L))

    private fun detachSafely() {
        pendingIdleTap?.let(handler::removeCallbacks)
        pendingIdleTap = null
        stopIdleBlueSweep()
        stopVoiceBall()
        dismissImagePopup()
        val target = root ?: return
        attached = false
        runCatching { if (target.isAttachedToWindow) windowManager.removeView(target) }
        releasePreviewBitmaps()
        root = null
        bubble = null
        bubbleCount = null
        bubbleStack = null
        bubbleCash = null
        bubbleDiffBadge = null
        panelHeader = null
        panelBadge = null
        scroll = null
        content = null
        windowParams = null
    }

    private fun buildNotification(): Notification {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "外送懸浮球服務", NotificationManager.IMPORTANCE_LOW)
            )
        }
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("外送專法助手懸浮球運作中")
            .setContentText("訂單狀態可直接在懸浮球操作")
            .setSmallIcon(android.R.drawable.ic_menu_compass)
            .setOngoing(true)
            .build()
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    companion object {
        const val ACTION_REFRESH = "com.city16011.deliverytracker.action.REFRESH_OVERLAY"
        const val ACTION_OCR_PREVIEW = "com.city16011.deliverytracker.action.OCR_PREVIEW"
        const val ACTION_OCR_ORDER_EVENT = "com.city16011.deliverytracker.action.OCR_ORDER_EVENT"
        const val EXTRA_OCR_ORDER_ID = "ocr_order_id"
        const val EXTRA_OCR_HAS_CASH = "ocr_has_cash"
        const val EXTRA_OCR_CASH_COLLECTED = "ocr_cash_collected"
        const val EXTRA_OCR_FARE = "ocr_fare"
        const val EXTRA_OCR_DISTANCE_KM = "ocr_distance_km"
        const val EXTRA_OCR_MINUTES = "ocr_minutes"
        const val ACTION_AI_SPEAK = "com.city16011.deliverytracker.action.AI_SPEAK"
        const val ACTION_POST_UPDATE_CHECK = "com.city16011.deliverytracker.action.POST_UPDATE_CHECK"
        const val EXTRA_AI_SPEAK_TEXT = "ai_speak_text"
        const val EXTRA_VOICE_TARGET_TAB = "voice_target_tab"
        const val EXTRA_VOICE_STATS_RANGE = "voice_stats_range"
        const val EXTRA_VOICE_STATS_MONTH_OFFSET = "voice_stats_month_offset"
        const val EXTRA_VOICE_COMPLETED_DATE = "voice_completed_date"
        const val EXTRA_VOICE_COMPLETED_ORDINAL = "voice_completed_ordinal"
        const val EXTRA_VOICE_ACTION = "voice_action"
        const val EXTRA_ACTION_START_SCREENSHOT_MONITOR = "START_SCREENSHOT_MONITOR"
        const val EXTRA_ACTION_RELOAD_LATEST_SCREENSHOT = "RELOAD_LATEST_SCREENSHOT"
        const val EXTRA_ACTION_SET_DELIVERY_MODE = "SET_DELIVERY_MODE"
        const val EXTRA_ACTION_SET_MANUAL_MODE = "SET_MANUAL_MODE"
        const val EXTRA_ACTION_OPEN_LAW_CONFIG_EDITOR = "OPEN_LAW_CONFIG_EDITOR"
        const val EXTRA_ACTION_OPEN_TIRE_PRESSURE_EDITOR = "OPEN_TIRE_PRESSURE_EDITOR"
        const val EXTRA_ACTION_OPEN_TOTAL_INCOME_EDITOR = "OPEN_TOTAL_INCOME_EDITOR"
        const val EXTRA_ACTION_OPEN_BIWEEKLY_DRAWER = "OPEN_BIWEEKLY_DRAWER"
        const val EXTRA_ACTION_OPEN_BIWEEKLY_SETTLEMENT_EDITOR = "OPEN_BIWEEKLY_SETTLEMENT_EDITOR"
        const val EXTRA_ACTION_EXPAND_ACTIVE_ORDERS = "EXPAND_ACTIVE_ORDERS"
        const val EXTRA_ACTION_COLLAPSE_ACTIVE_ORDERS = "COLLAPSE_ACTIVE_ORDERS"
        const val EXTRA_ACTION_OPEN_SCREENSHOT_SWAP_MODE = "OPEN_SCREENSHOT_SWAP_MODE"
        const val EXTRA_SHOW_DIAGNOSTIC = "show_self_diagnostic"
        const val ACTION_RUN_SELF_DIAGNOSTIC = "com.city16011.deliverytracker.action.RUN_SELF_DIAGNOSTIC"
        private const val AI_GUARD_PREFS = "ai_background_guard"
        private const val KEY_OCR_MONITOR_ENABLED = "ocr_monitor_enabled"
        private const val KEY_OCR_HEARTBEAT_MS = "ocr_monitor_heartbeat_ms"
        const val KEY_OVERLAY_HEARTBEAT_MS = "overlay_service_heartbeat_ms"
        const val KEY_OVERLAY_ATTACHED = "overlay_service_attached"
        const val KEY_VOICE_GESTURE_READY = "voice_ball_gesture_ready"
        const val EXTRA_OCR_PREVIEW_STACKED = "ocr_preview_stacked"
        const val ACTION_STOP = "com.city16011.deliverytracker.action.STOP_OVERLAY"
        const val ACTION_HIDE = "com.city16011.deliverytracker.action.HIDE_OVERLAY"
        const val ACTION_SHOW = "com.city16011.deliverytracker.action.SHOW_OVERLAY"
        private const val ACTION_CANCEL_ORDER = "cancel"
        private const val ACTION_PICKUP_ORDER = "pickup"
        private const val ACTION_DELIVER_ORDER = "deliver"
        private const val CHANNEL_ID = "overlay_fg_channel"
        private const val NOTIFICATION_ID = 1001
        private const val DOUBLE_TAP_TIMEOUT_MS = 350L
        private const val VOICE_BALL_DURATION_MS = 10_000L
    }
}

private class OverlayActionCapsuleLineDrawable(
    private val lineColor: Int,
    density: Float
) : android.graphics.drawable.Drawable() {
    private val frameWidth = 1f * density
    private val lineWidth = 2.5f * density
    private val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
    private val fillPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
        style = android.graphics.Paint.Style.FILL
        color = android.graphics.Color.parseColor("#111620")
    }
    private val beamPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
    private val framePaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
        style = android.graphics.Paint.Style.STROKE
        strokeWidth = frameWidth
        color = android.graphics.Color.rgb(105, 119, 137)
    }

    override fun draw(canvas: android.graphics.Canvas) {
        val b = bounds
        if (b.width() <= 0 || b.height() <= 0) return
        val rect = android.graphics.RectF(
            b.left + frameWidth / 2f,
            b.top + frameWidth / 2f,
            b.right - frameWidth / 2f,
            b.bottom - frameWidth / 2f
        )
        val radius = rect.height() / 2f
        val clip = android.graphics.Path().apply {
            addRoundRect(rect, radius, radius, android.graphics.Path.Direction.CW)
        }

        canvas.drawRoundRect(rect, radius, radius, fillPaint)
        val save = canvas.save()
        canvas.clipPath(clip)

        val color = lineColor
        beamPaint.shader = android.graphics.LinearGradient(
            rect.centerX(), rect.top, rect.centerX(), rect.bottom,
            intArrayOf(
                android.graphics.Color.argb(
                    105, android.graphics.Color.red(color),
                    android.graphics.Color.green(color), android.graphics.Color.blue(color)
                ),
                android.graphics.Color.argb(
                    48, android.graphics.Color.red(color),
                    android.graphics.Color.green(color), android.graphics.Color.blue(color)
                ),
                android.graphics.Color.argb(
                    0, android.graphics.Color.red(color),
                    android.graphics.Color.green(color), android.graphics.Color.blue(color)
                )
            ),
            floatArrayOf(0f, 0.48f, 1f),
            android.graphics.Shader.TileMode.CLAMP
        )
        beamPaint.style = android.graphics.Paint.Style.FILL
        canvas.drawRoundRect(rect, radius, radius, beamPaint)
        beamPaint.shader = null

        paint.style = android.graphics.Paint.Style.STROKE
        paint.color = lineColor
        paint.strokeWidth = lineWidth
        paint.strokeCap = android.graphics.Paint.Cap.ROUND
        val inset = radius * 0.55f
        val y = rect.top + lineWidth / 2f
        canvas.drawLine(rect.left + inset, y, rect.right - inset, y, paint)
        canvas.restoreToCount(save)

        canvas.drawRoundRect(rect, radius, radius, framePaint)
        paint.strokeCap = android.graphics.Paint.Cap.BUTT
    }

    override fun setAlpha(alpha: Int) {
        paint.alpha = alpha
        fillPaint.alpha = alpha
        beamPaint.alpha = alpha
        framePaint.alpha = alpha
    }
    override fun setColorFilter(colorFilter: android.graphics.ColorFilter?) {
        paint.colorFilter = colorFilter
        fillPaint.colorFilter = colorFilter
        beamPaint.colorFilter = colorFilter
        framePaint.colorFilter = colorFilter
    }
    override fun getOpacity(): Int = android.graphics.PixelFormat.TRANSLUCENT
}
