package com.city16011.deliverytracker

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.util.Log
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.LinearGradient
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.os.Bundle
import android.provider.Settings
import android.provider.MediaStore
import android.content.ContentUris
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.GridLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.ArrayAdapter
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import com.google.android.gms.auth.api.identity.AuthorizationRequest
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.gms.common.api.Scope
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.widget.NestedScrollView
import java.io.File
import java.io.FileInputStream
import java.util.zip.ZipInputStream
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import org.json.JSONArray
import org.json.JSONObject

private enum class TopActionIcon {
    LISTEN_SCREENSHOT,
    RELOAD_SCREENSHOT,
    SWAP_PHOTO
}

private enum class BottomNavTab(val label: String) {
    HOME("主頁"),
    STATS("統計"),
    DONE("完成"),
    SETTINGS("設定")
}

private data class BottomNavItemViews(
    val container: LinearLayout,
    val indicator: View,
    val iconView: ImageView,
    val labelView: TextView,
    val tab: BottomNavTab
)

private object DashboardTheme {
    val bgTop = Color.parseColor("#0B0F17")
    val bgMid = Color.parseColor("#0D121D")
    val bgBottom = Color.parseColor("#0E1420")
    val cardTop = Color.parseColor("#151E2C")
    val cardBottom = Color.parseColor("#101722")
    val cardStroke = Color.parseColor("#66F59E0B")
    val slotTop = Color.parseColor("#121A27")
    val slotBottom = Color.parseColor("#0E141E")
    val slotStroke = Color.parseColor("#55D97706")
    val activeStart = Color.parseColor("#D97706")
    val activeMid = Color.parseColor("#EA580C")
    val activeEnd = Color.parseColor("#B45309")
    val activeStroke = Color.parseColor("#FBBF24")
    val inactiveTop = Color.parseColor("#16202F")
    val inactiveBottom = Color.parseColor("#111824")
    val inactiveStroke = Color.parseColor("#3394A3B8")
    val dashedStroke = Color.parseColor("#88F59E0B")
    val textPrimary = Color.parseColor("#F8FAFC")
    val textMuted = Color.parseColor("#94A3B8")
    val textDisabled = Color.parseColor("#64748B")
    val goldFallback = Color.parseColor("#FFD54F")
    val bonusGradientColors = intArrayOf(
        Color.parseColor("#FFFFD7"),
        Color.parseColor("#FFE45C"),
        Color.parseColor("#FFB300"),
        Color.parseColor("#FFF3B0")
    )
}

class MainActivity : AppCompatActivity() {

    private lateinit var store: OrderStore
    private lateinit var backupManager: BackupManager

    private lateinit var contentContainer: NestedScrollView
    private lateinit var navItems: List<BottomNavItemViews>
    private var currentTab = 0 // 0:主頁, 1:統計, 2:完成, 3:設定
    private var statsRange = "TODAY" // TODAY | WEEK | LAST_WEEK | BIWEEK | MONTH
    private var selectedStatsMonthOffset = 0 // 0=本月，最多往前查看兩個月；歷史起點為 2026/12
    private var selectedStatsBiweekOffset = 0 // 0=本期，最多往前查看兩期
    private var lastStatsBiweekCurrentIndex: Long? = null
    private var drawerExpanded = false
    private var activeOrdersExpanded = true
    private var selectedCalendarDate: String = todayKey()
    private var expandedCompletedOrderId: String = ""
    private var lastBackupNoticePath: String = ""
    private var pendingMergeFirstZip: File? = null
    private var cloudArchiveInProgress: Boolean = false
    private var ocrStatusText: String = "等待截圖或手動輸入"
    private var isYouliMode = false
    private val knownActiveOrderIds = mutableSetOf<String>()
    private val startupSelfCheckHandler = Handler(Looper.getMainLooper())
    private var startupSelfCheckDone = false
    private var startupSelfCheckSnapshot: StartupSelfCheck.Snapshot? = null
    private val startupSelfCheckRunnable = Runnable {
        if (!isFinishing && !isDestroyed && !startupSelfCheckDone) {
            startupSelfCheckDone = true
            StartupSelfCheck.run(this, startupSelfCheckSnapshot)
        }
    }
    private val homeModeHandler = Handler(Looper.getMainLooper())
    private val homeTimerHandler = Handler(Looper.getMainLooper())
    private val homeTimerViews = mutableListOf<Pair<TextView, Long>>()
    private var homeCashValueView: TextView? = null
    private var homeHasCashField = false
    private val homeTimerWatcher = object : Runnable {
        override fun run() {
            if (currentTab != 0 || isFinishing) return
            homeTimerViews.forEach { (view, startMs) ->
                if (view.isAttachedToWindow) view.text = formatElapsedText(startMs)
            }
            homeTimerHandler.postDelayed(this, 1000L)
        }
    }
    private val homeModeWatcher = object : Runnable {
        override fun run() {
            val activeOrders = store.getActiveOrders()
            val nowMs = System.currentTimeMillis()
            val currentIds = activeOrders.map { it.orderId }.toSet()
            val ordersChanged = currentIds != knownActiveOrderIds
            val hasNewOrder = currentIds.any { it !in knownActiveOrderIds }
            val hasNewRecognizedAmount = activeOrders.any {
                it.orderId !in knownActiveOrderIds &&
                    it.fare > 0.0 &&
                    it.screenshotPath.isNotBlank() &&
                    File(it.screenshotPath).isFile
            }
            if (hasNewRecognizedAmount) totalCardRecognized = true
            knownActiveOrderIds.retainAll(currentIds)
            knownActiveOrderIds.addAll(currentIds)
            if (hasNewOrder && isYouliMode) {
                isYouliMode = false
            }
            val hasCashOrder = activeOrders.any { it.hasCashPayment || it.cashCollected > 0.0 }
            if (currentTab == 0 && (ordersChanged || hasCashOrder != homeHasCashField)) {
                // 主頁空白或訂單清單變動時，重新讀取共用 OrderStore；已有資料不另行複製。
                renderCurrentTab()
            } else if (currentTab == 0) {
                val cashTotal = activeOrders.sumOf { it.cashCollected }
                homeCashValueView?.text = if (cashTotal > 0.0) "$" + cashTotal.toInt() else "等待輸入"
            }
            homeModeHandler.postDelayed(this, 1200L)
        }
    }
    private var ocrFareText: String = ""
    // 僅控制主頁總額欄位的視覺辨識提示，不參與訂單或算帳資料。
    private var totalCardRecognized: Boolean = false
    private val homeRecognizedCardViews = mutableListOf<View>()
    private var homeAmountBox: View? = null
    private var homeAmountTv: TextView? = null
    private var homeKmBox: View? = null
    private var homeKmTv: TextView? = null
    private var homeMinBox: View? = null
    private var homeMinTv: TextView? = null
    private var homeMetricRatePerKm: Double? = null
    private var ocrKmText: String = ""
    private var ocrMinutesText: String = ""
    private var ocrBonusText: String = ""
    private var latestOcrOrderId: String = ""
    private var homePreviewOrderId: String = ""
    private var homePreviewImageView: ImageView? = null
    private var homePreviewBitmap: Bitmap? = null
    private var selectedScreenshotSwapOrderId: String = ""
    private var screenshotSwapModeEnabled: Boolean = false
    private var summaryStatusText: String = ""
    // 僅供主頁截圖卡顯示；不寫入 OrderStore，懸浮球不讀取這份資料。
    private val cardDisplayOverrides = LinkedHashMap<String, DeliveryOrder>()

    private val overlayPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            if (Settings.canDrawOverlays(this)) {
                startOverlayService()
            } else {
                Toast.makeText(this, "需要懸浮窗權限才能顯示懸浮球", Toast.LENGTH_SHORT).show()
            }
        }

    private val notifPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    private val screenshotPickerLauncher =
        registerForActivityResult(ActivityResultContracts.GetContent()) { uri: Uri? ->
            if (uri != null) processScreenshotUri(uri)
        }

    // 暫時補讀已完成訂單的加成；只更新 bonusAmount，不觸發送達流程。
    private var pendingBonusOrderId: String = ""
    private val bonusScreenshotPickerLauncher =
        registerForActivityResult(ActivityResultContracts.GetContent()) { uri: Uri? ->
            val orderId = pendingBonusOrderId
            pendingBonusOrderId = ""
            if (uri != null && orderId.isNotBlank()) processBonusScreenshotUri(orderId, uri)
        }

    private val restoreZipPickerLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
            if (uri != null) restoreBackupFromUri(uri)
        }

    // Google 授權成功後，讓使用者直接從 Android 文件選擇器挑選 Google Drive 資料夾。
    private val cloudFolderPickerLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            val uri = result.data?.data
            if (result.resultCode == Activity.RESULT_OK && uri != null) {
                runCatching {
                    val returnedFlags = result.data?.flags ?: 0
                    val persistFlags = returnedFlags and
                        (Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
                    contentResolver.takePersistableUriPermission(uri, persistFlags)
                    CloudArchiveManager.saveFolderUri(this, uri)
                }.onSuccess {
                    Toast.makeText(this, "Google Drive 資料夾已設定", Toast.LENGTH_LONG).show()
                    renderCurrentTab()
                }.onFailure { error ->
                    Log.e("DriveAuth", "Failed to save selected Drive folder", error)
                    Toast.makeText(this, "儲存資料夾權限失敗：${error.message}", Toast.LENGTH_LONG).show()
                }
            } else {
                Toast.makeText(this, "已取消選擇資料夾；原本設定不變", Toast.LENGTH_SHORT).show()
            }
        }

    private val mergeFirstBackupPickerLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
            if (uri != null) {
                handleFirstMergeBackupUri(uri)
            } else {
                pendingMergeFirstZip?.delete()
                pendingMergeFirstZip = null
            }
        }

    private val mergeSecondBackupPickerLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
            val firstZip = pendingMergeFirstZip
            if (uri == null) {
                firstZip?.delete()
                pendingMergeFirstZip = null
                Toast.makeText(this, "已取消合併還原", Toast.LENGTH_SHORT).show()
            } else if (firstZip == null) {
                Toast.makeText(this, "第一份備份未選取，請重新開始", Toast.LENGTH_LONG).show()
            } else {
                var secondZip: File? = null
                try {
                    val selectedSecondZip = copySelectedBackupToCache(uri, "merge_second_selected")
                    secondZip = selectedSecondZip
                    backupManager.mergeBackupZips(firstZip, selectedSecondZip)
                        .onSuccess { mergedZip ->
                            restoreBackupFile(mergedZip)
                            mergedZip.delete()
                        }
                        .onFailure { err ->
                            Toast.makeText(this, "合併失敗：${err.message}", Toast.LENGTH_LONG).show()
                        }
                } catch (err: Exception) {
                    Toast.makeText(this, "合併還原失敗：${err.message}", Toast.LENGTH_LONG).show()
                } finally {
                    firstZip.delete()
                    secondZip?.delete()
                    pendingMergeFirstZip = null
                }
            }
        }

    private fun requestGoogleDriveAuthorization() {
        val request = AuthorizationRequest.builder()
            .setRequestedScopes(
                listOf(Scope("https://www.googleapis.com/auth/drive.file"))
            )
            .build()

        Identity.getAuthorizationClient(this)
            .authorize(request)
            .addOnSuccessListener { authorizationResult ->
                if (authorizationResult.hasResolution()) {
                    val pendingIntent = authorizationResult.pendingIntent
                    if (pendingIntent != null) {
                        cloudAuthorizationResultLauncher.launch(
                            IntentSenderRequest.Builder(pendingIntent).build()
                        )
                        return@addOnSuccessListener
                    }
                }

                // 已經授權過、不需要再彈窗時，直接拿到 accessToken
                val token = authorizationResult.accessToken
                if (!token.isNullOrBlank()) {
                    onGoogleDriveAuthorized(token)
                } else {
                    Toast.makeText(
                        this,
                        "已授權但未取得存取權杖，請重試",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
            .addOnFailureListener { error ->
                Toast.makeText(
                    this,
                    "無法啟動 Google Drive 授權：${error.message}",
                    Toast.LENGTH_LONG
                ).show()
            }
    }

    private val cloudAuthorizationResultLauncher =
        registerForActivityResult(
            ActivityResultContracts.StartIntentSenderForResult()
        ) { result ->
            if (result.resultCode == Activity.RESULT_OK && result.data != null) {
                runCatching {
                    Identity.getAuthorizationClient(this)
                        .getAuthorizationResultFromIntent(result.data!!)
                }.onSuccess { authorizationResult ->
                    val token = authorizationResult.accessToken
                    if (!token.isNullOrBlank()) {
                        onGoogleDriveAuthorized(token)
                    } else {
                        Log.e("DriveAuth", "RESULT_OK but accessToken is empty")
                        Toast.makeText(
                            this,
                            "授權完成但未取得權杖",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }.onFailure { error ->
                    Log.e("DriveAuth", "Failed to parse successful authorization result", error)
                    Toast.makeText(
                        this,
                        "解析授權結果失敗：${error.message}",
                        Toast.LENGTH_LONG
                    ).show()
                }
            } else {
                var visibleStatusCode = "無"
                var visibleException = "無（沒有回傳例外）"

                Log.e(
                    "DriveAuth",
                    "Authorization activity not OK: resultCode=${result.resultCode}, " +
                        "dataPresent=${result.data != null}, " +
                        "dataAction=${result.data?.action}"
                )

                // 顯示並記錄 Intent extras；Token 等敏感欄位遮蔽。
                result.data?.extras?.let { extras ->
                    val extraDetails = extras.keySet().associateWith { key ->
                        if (key.contains("token", ignoreCase = true) ||
                            key.contains("authorization", ignoreCase = true)
                        ) {
                            "[REDACTED]"
                        } else {
                            runCatching { extras.get(key)?.toString() ?: "null" }
                                .getOrElse { "<unreadable: ${it.javaClass.simpleName}>" }
                        }
                    }
                    Log.e("DriveAuth", "Intent extras: $extraDetails")
                } ?: Log.e("DriveAuth", "Intent extras: <no data / no extras>")

                // 從 Google 回傳的 Intent 解析例外類別、訊息與 statusCode。
                result.data?.let { intent ->
                    runCatching {
                        Identity.getAuthorizationClient(this)
                            .getAuthorizationResultFromIntent(intent)
                    }.onFailure { error ->
                        val exceptionName = error.javaClass.simpleName.ifBlank {
                            error.javaClass.name.substringAfterLast('.')
                        }
                        val exceptionMessage = error.message
                            ?.replace('\n', ' ')
                            ?.replace('\r', ' ')
                            ?.take(1200)
                            ?: "（沒有例外訊息）"
                        visibleException = "$exceptionName：$exceptionMessage"
                        Log.e(
                            "DriveAuth",
                            "Authorization failure exception: ${error.javaClass.name}, message=${error.message}",
                            error
                        )
                        val apiError = error as? com.google.android.gms.common.api.ApiException
                        if (apiError != null) {
                            visibleStatusCode = apiError.statusCode.toString()
                            Log.e(
                                "DriveAuth",
                                "Google API statusCode=${apiError.statusCode}, status=${apiError.status}"
                            )
                        }
                    }
                } ?: Log.e("DriveAuth", "No result Intent; no exception payload available")

                val errorSummary =
                    "resultCode=${result.resultCode}\n" +
                        "statusCode=$visibleStatusCode\n" +
                        "Exception=$visibleException"
                Log.e("DriveAuth", "授權未完成：$errorSummary")

                val copyableErrorText = EditText(this).apply {
                    setText(errorSummary)
                    setTextIsSelectable(true)
                    isFocusable = true
                    isFocusableInTouchMode = true
                    isCursorVisible = true
                    inputType = android.text.InputType.TYPE_CLASS_TEXT or
                        android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE
                    minLines = 4
                    maxLines = 10
                    setPadding(dp(16), dp(12), dp(16), dp(12))
                }
                AlertDialog.Builder(this)
                    .setTitle("Google 授權失敗／取消")
                    .setMessage("長按下方文字即可選取並複製錯誤內容")
                    .setView(copyableErrorText)
                    .setPositiveButton("關閉", null)
                    .show()
            }
        }

    private fun onGoogleDriveAuthorized(accessToken: String) {
        // 帳號授權完成後，先讓使用者選擇要使用的 Google Drive 資料夾。
        Toast.makeText(
            this,
            "Google Drive 授權成功，請選擇雲端資料夾",
            Toast.LENGTH_LONG
        ).show()

        val pickerIntent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
            addFlags(
                Intent.FLAG_GRANT_READ_URI_PERMISSION or
                    Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                    Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
            )
        }
        cloudFolderPickerLauncher.launch(pickerIntent)
    }

    private val galleryPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) {
                startAutoScreenshotOcrService()
            } else {
                Toast.makeText(this, "需要完整相簿照片權限，才能監聽新截圖", Toast.LENGTH_LONG).show()
            }
            requestInitialMicrophonePermissionIfNeeded()
        }

    private val microphonePermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (!granted) {
                Toast.makeText(this, "未允許麥克風權限，語音球暫時無法收音", Toast.LENGTH_LONG).show()
            }
            requestInitialBluetoothPermissionIfNeeded()
        }

    private val bluetoothConnectPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (!granted) {
                Toast.makeText(this, "未允許藍牙裝置權限，語音球會改用手機麥克風", Toast.LENGTH_LONG).show()
            }
        }

    // 手動選取圖片後，直接交給原生 OCR 解析。
    private fun openScreenshotPicker() {
        screenshotPickerLauncher.launch("image/*")
    }

    private fun processLatestScreenshot() {
        resetTotalCardRecognizedState()
        // 重載截圖一律由使用者從相簿選取未裁切原圖，再重新辨識並建立新訂單。
        openScreenshotPicker()
    }

    private fun processScreenshotUri(uri: Uri) {
        resetTotalCardRecognizedState()
        ocrStatusText = "正在讀取最新截圖並辨識 Uber 小白卡..."
        Toast.makeText(this, ocrStatusText, Toast.LENGTH_SHORT).show()
        ScreenshotOcrParser.parseAndUpsertFromUri(this, uri, store, forceNewOrder = true) { result ->
            result.onSuccess { parsed ->
                totalCardRecognized = parsed.order.fare > 0.0
                latestOcrOrderId = parsed.order.orderId
                knownActiveOrderIds.add(parsed.order.orderId)
                isYouliMode = false
                ocrStatusText = "辨識完成：${parsed.order.displayOrderId.ifBlank { parsed.order.orderId }}"
                ocrFareText = if (parsed.order.fare > 0.0) "${parsed.order.fare.toInt()} 元" else ""
                ocrKmText = if (parsed.order.distanceKm > 0.0) "${parsed.order.distanceKm} km" else ""
                ocrMinutesText = parsed.order.ocrMinutes?.takeIf { it in 0.0..50.0 }?.let {
                    String.format(Locale.TAIWAN, "%.1f 分鐘", it)
                }.orEmpty()
                ocrBonusText = parsed.order.bonusAmount?.takeIf { it in 0.0..99.0 }?.toInt()?.toString().orEmpty()
                notifyOverlayRefresh()
                Toast.makeText(
                    this,
                    "已寫入 ${parsed.order.displayOrderId.ifBlank { parsed.order.orderId }}（資費 ${parsed.order.fare.toInt()} / ${parsed.order.distanceKm}km）",
                    Toast.LENGTH_LONG
                ).show()
                renderCurrentTab()
            }.onFailure { err ->
                ocrStatusText = "OCR 失敗：${err.message}"
                notifyOverlayRefresh()
                Toast.makeText(this, ocrStatusText, Toast.LENGTH_LONG).show()
                renderCurrentTab()
            }
        }
    }

    /** 只從指定圖片補讀加成；不建立訂單、不觸發送達、不改任何時間欄位。 */
    private fun processBonusScreenshotUri(orderId: String, uri: Uri) {
        val targetOrder = store.getAllOrders().firstOrNull {
            it.orderId == orderId && it.isCompleted && !it.isCancelled
        }
        if (targetOrder == null) {
            Toast.makeText(this, "找不到這筆已完成訂單", Toast.LENGTH_SHORT).show()
            return
        }
        Toast.makeText(this, "正在只辨識加成金額...", Toast.LENGTH_SHORT).show()
        ScreenshotOcrParser.parseBonusAmountFromUri(this, uri) { result ->
            result.onSuccess { amount ->
                val current = store.getAllOrders().firstOrNull { it.orderId == orderId }
                if (current == null || !current.isCompleted || current.isCancelled) {
                    Toast.makeText(this, "訂單狀態已變更，未寫入加成", Toast.LENGTH_LONG).show()
                    return@onSuccess
                }
                store.upsertOrder(current.copy(fare = current.fare + amount - (current.bonusAmount ?: 0.0), bonusAmount = amount))
                Toast.makeText(this, "補讀完成：加成 $ ${amount.toInt()}", Toast.LENGTH_LONG).show()
                renderCurrentTab()
            }.onFailure { err ->
                Toast.makeText(this, "補讀失敗：${err.message}", Toast.LENGTH_LONG).show()
            }
        }
    }

    /** 以訂單卡目前顯示的裁切圖，回推保留的原始截圖並重新裁切／辨識。 */
    private fun recropOriginalScreenshot(order: DeliveryOrder) {
        resetTotalCardRecognizedState()
        val displayedOrder = cardDisplayOverrides[order.orderId] ?: order
        val croppedFile = File(displayedOrder.screenshotPath)
        if (!croppedFile.isFile || !croppedFile.name.startsWith("crop_")) {
            Toast.makeText(this, "這筆舊截圖沒有保留原圖，無法重裁", Toast.LENGTH_LONG).show()
            return
        }
        val originalFile = File(croppedFile.parentFile, croppedFile.name.removePrefix("crop_"))
        if (!originalFile.isFile) {
            Toast.makeText(this, "找不到這筆訂單保留的原始截圖", Toast.LENGTH_LONG).show()
            return
        }
        val storedOrder = store.getActiveOrders().firstOrNull { it.orderId == order.orderId }
        if (storedOrder == null) {
            Toast.makeText(this, "找不到這筆進行中訂單", Toast.LENGTH_SHORT).show()
            return
        }

        ocrStatusText = "正在從原始截圖重新裁切與辨識..."
        Toast.makeText(this, ocrStatusText, Toast.LENGTH_SHORT).show()
        ScreenshotOcrParser.parseAndUpsertFromUri(
            this,
            Uri.fromFile(originalFile),
            store,
            sourceFileForCrop = originalFile,
            existingOrder = storedOrder,
            onComplete = { result ->
                result.onSuccess { parsed ->
                    totalCardRecognized = parsed.order.fare > 0.0
                    cardDisplayOverrides.remove(order.orderId)
                    latestOcrOrderId = order.orderId
                    homePreviewOrderId = order.orderId
                    knownActiveOrderIds.add(order.orderId)
                    ocrStatusText = "原圖重裁完成"
                    ocrFareText = if (parsed.order.fare > 0.0) "${parsed.order.fare.toInt()} 元" else ""
                    ocrKmText = if (parsed.order.distanceKm > 0.0) "${parsed.order.distanceKm} km" else ""
                    ocrMinutesText = parsed.order.ocrMinutes?.takeIf { it in 0.0..50.0 }?.let {
                        String.format(Locale.TAIWAN, "%.1f 分鐘", it)
                    }.orEmpty()
                    ocrBonusText = parsed.order.bonusAmount?.takeIf { it in 0.0..99.0 }?.toInt()?.toString().orEmpty()
                    notifyOverlayRefresh()
                    Toast.makeText(this, "已用原始截圖重新裁切並更新 OCR；手動現金已保留", Toast.LENGTH_LONG).show()
                    renderCurrentTab()
                }.onFailure { err ->
                    ocrStatusText = "原圖重裁失敗：${err.message}"
                    Toast.makeText(this, ocrStatusText, Toast.LENGTH_LONG).show()
                    renderCurrentTab()
                }
            }
        )
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        store = OrderStore(applicationContext)
        intent.getIntExtra(OverlayService.EXTRA_VOICE_TARGET_TAB, -1)
            .takeIf { it in 0..3 }
            ?.let { currentTab = it }
        intent.getStringExtra(OverlayService.EXTRA_VOICE_STATS_RANGE)
            ?.takeIf { it in setOf("TODAY", "WEEK", "LAST_WEEK", "BIWEEK", "MONTH") }
            ?.let { statsRange = it }
        if (intent.hasExtra(OverlayService.EXTRA_VOICE_STATS_MONTH_OFFSET)) {
            selectedStatsMonthOffset = intent.getIntExtra(OverlayService.EXTRA_VOICE_STATS_MONTH_OFFSET, 0)
                .coerceIn(0, 2)
        }
        AutoBackupScheduler.ensureMonthlyScreenshotCleanupScheduled(applicationContext)
        knownActiveOrderIds.addAll(store.getActiveOrders().map { it.orderId })
        loadCardDisplayOverrides()
        backupManager = BackupManager(applicationContext)
        OrderStore.onOrderRemoved = { removedId ->
            runOnUiThread {
                cardDisplayOverrides.remove(removedId)
                saveCardDisplayOverrides()
                if (homePreviewOrderId == removedId) {
                    clearHomePreview()
                }
                if (latestOcrOrderId == removedId) clearOcrDisplay()
                notifyOverlayRefresh()
                if (currentTab == 0) renderCurrentTab()
            }
        }

        requestPostNotificationIfNeeded()
        handleBackupIntent(intent)
        buildLayout()
        startupSelfCheckSnapshot = StartupSelfCheck.capture(this)
        ensureOverlayReady()
        renderCurrentTab()
        handleVoiceAction(intent)
        if (intent.getBooleanExtra(OverlayService.EXTRA_SHOW_DIAGNOSTIC, false)) {
            showLatestDiagnosticReport()
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        intent.getIntExtra(OverlayService.EXTRA_VOICE_TARGET_TAB, -1)
            .takeIf { it in 0..3 }
            ?.let { currentTab = it }
        intent.getStringExtra(OverlayService.EXTRA_VOICE_STATS_RANGE)
            ?.takeIf { it in setOf("TODAY", "WEEK", "LAST_WEEK", "BIWEEK", "MONTH") }
            ?.let { statsRange = it }
        if (intent.hasExtra(OverlayService.EXTRA_VOICE_STATS_MONTH_OFFSET)) {
            selectedStatsMonthOffset = intent.getIntExtra(OverlayService.EXTRA_VOICE_STATS_MONTH_OFFSET, 0)
                .coerceIn(0, 2)
        }
        handleBackupIntent(intent)
        if (intent.action == BackupManager.ACTION_OPEN_BACKUP_SETTINGS) {
            currentTab = 3
        }
        if (intent.getBooleanExtra(OverlayService.EXTRA_SHOW_DIAGNOSTIC, false)) currentTab = 3
        renderCurrentTab()
        handleVoiceAction(intent)
        if (intent.getBooleanExtra(OverlayService.EXTRA_SHOW_DIAGNOSTIC, false)) showLatestDiagnosticReport()
    }

    /** Reuse the same native handlers as the on-screen controls; consume each action once. */
    private fun handleVoiceAction(sourceIntent: Intent) {
        val completedDate = sourceIntent.getStringExtra(OverlayService.EXTRA_VOICE_COMPLETED_DATE)
        var completedDateChanged = false
        if (completedDate != null && Regex("""\d{4}-\d{2}-\d{2}""").matches(completedDate)) {
            selectedCalendarDate = completedDate
            currentTab = 2
            val ordinal = sourceIntent.getIntExtra(OverlayService.EXTRA_VOICE_COMPLETED_ORDINAL, 0)
            val completedOrders = store.getCompletedOrdersByDate(completedDate)
            expandedCompletedOrderId = if (ordinal > 0) {
                completedOrders.getOrNull(completedOrders.size - ordinal)?.orderId.orEmpty()
            } else ""
            getSharedPreferences("voice_completed_selection", MODE_PRIVATE).edit()
                .putString("date", selectedCalendarDate)
                .apply()
            completedDateChanged = true
        }
        sourceIntent.removeExtra(OverlayService.EXTRA_VOICE_COMPLETED_DATE)
        sourceIntent.removeExtra(OverlayService.EXTRA_VOICE_COMPLETED_ORDINAL)
        val action = sourceIntent.getStringExtra(OverlayService.EXTRA_VOICE_ACTION)
        if (action == null) {
            if (completedDateChanged) renderCurrentTab()
            return
        }
        sourceIntent.removeExtra(OverlayService.EXTRA_VOICE_ACTION)
        when (action) {
            OverlayService.EXTRA_ACTION_START_SCREENSHOT_MONITOR -> requestScreenshotMonitorPermission()
            OverlayService.EXTRA_ACTION_RELOAD_LATEST_SCREENSHOT -> processLatestScreenshot()
            OverlayService.EXTRA_ACTION_SET_DELIVERY_MODE -> {
                isYouliMode = false
                currentTab = 0
                renderCurrentTab()
            }
            OverlayService.EXTRA_ACTION_SET_MANUAL_MODE -> {
                isYouliMode = true
                currentTab = 0
                renderCurrentTab()
            }
            OverlayService.EXTRA_ACTION_OPEN_LAW_CONFIG_EDITOR -> showEditLawConfigDialog()
            OverlayService.EXTRA_ACTION_OPEN_TIRE_PRESSURE_EDITOR -> showEditTirePressureDialog()
            OverlayService.EXTRA_ACTION_OPEN_TOTAL_INCOME_EDITOR -> showEditTotalIncomeDialog()
            OverlayService.EXTRA_ACTION_OPEN_BIWEEKLY_DRAWER -> {
                currentTab = 1
                drawerExpanded = true
                renderCurrentTab()
            }
            OverlayService.EXTRA_ACTION_OPEN_BIWEEKLY_SETTLEMENT_EDITOR -> {
                currentTab = 1
                renderCurrentTab()
                showSettleBiweeklyDialog()
            }
            OverlayService.EXTRA_ACTION_EXPAND_ACTIVE_ORDERS -> {
                currentTab = 0
                activeOrdersExpanded = true
                renderCurrentTab()
            }
            OverlayService.EXTRA_ACTION_COLLAPSE_ACTIVE_ORDERS -> {
                currentTab = 0
                activeOrdersExpanded = false
                renderCurrentTab()
            }
            OverlayService.EXTRA_ACTION_OPEN_SCREENSHOT_SWAP_MODE -> {
                currentTab = 0
                screenshotSwapModeEnabled = true
                selectedScreenshotSwapOrderId = ""
                renderCurrentTab()
            }
        }
        if (completedDateChanged) renderCurrentTab()
    }

    private fun showLatestDiagnosticReport() {
        val report = getSharedPreferences("app_self_diagnostic", MODE_PRIVATE)
            .getString("latest_report", "尚未執行自檢。") ?: "尚未執行自檢。"
        AlertDialog.Builder(this)
            .setTitle("外送助手｜全功能自檢")
            .setMessage(report)
            .setPositiveButton("重新自檢") { _, _ ->
                runCatching {
                    ContextCompat.startForegroundService(
                        this,
                        Intent(this, OverlayService::class.java)
                            .setAction(OverlayService.ACTION_RUN_SELF_DIAGNOSTIC)
                    )
                }.onFailure { error ->
                    Log.e("SelfDiagnostic", "Unable to restart self-diagnostic service", error)
                    Toast.makeText(this, "自檢啟動失敗：SD01", Toast.LENGTH_LONG).show()
                }
            }
            .setNegativeButton("關閉", null)
            .show()
    }

    override fun onPause() {
        homeModeHandler.removeCallbacks(homeModeWatcher)
        homeTimerHandler.removeCallbacks(homeTimerWatcher)
        startupSelfCheckHandler.removeCallbacks(startupSelfCheckRunnable)
        setOverlayAppVisible(false)
        super.onPause()
    }

    override fun onDestroy() {
        homeModeHandler.removeCallbacks(homeModeWatcher)
        homeTimerHandler.removeCallbacks(homeTimerWatcher)
        homeTimerViews.clear()
        startupSelfCheckHandler.removeCallbacks(startupSelfCheckRunnable)
        if (OrderStore.onOrderRemoved != null) OrderStore.onOrderRemoved = null
        super.onDestroy()
    }

    override fun onResume() {
        super.onResume()
        setOverlayAppVisible(true)
        requestInitialGalleryPermissionIfNeeded()
        homeModeHandler.removeCallbacks(homeModeWatcher)
        homeModeHandler.postDelayed(homeModeWatcher, 1200L)
        store.pruneOlderThanThreeMonths()
        if (latestOcrOrderId.isNotBlank() &&
            store.getAllOrders().firstOrNull { it.orderId == latestOcrOrderId }?.screenshotPath.isNullOrBlank()
        ) {
            clearOcrDisplay()
        }
        notifyOverlayRefresh()
        renderCurrentTab()
        if (!startupSelfCheckDone) {
            startupSelfCheckHandler.removeCallbacks(startupSelfCheckRunnable)
            startupSelfCheckHandler.postDelayed(startupSelfCheckRunnable, 1800L)
        }
    }

    private fun loadCardDisplayOverrides() {
        val raw = getSharedPreferences("card_display_swap", MODE_PRIVATE).getString("items", "[]") ?: "[]"
        runCatching {
            val array = JSONArray(raw)
            for (i in 0 until array.length()) {
                val item = array.getJSONObject(i)
                val id = item.optString("orderId")
                val base = store.getAllOrders().firstOrNull { it.orderId == id } ?: continue
                cardDisplayOverrides[id] = base.copy(
                    displayOrderId = item.optString("displayOrderId", base.displayOrderId),
                    storeName = item.optString("storeName", base.storeName),
                    fare = item.optDouble("fare", base.fare),
                    distanceKm = item.optDouble("distanceKm", base.distanceKm),
                    screenshotPath = item.optString("screenshotPath", base.screenshotPath),
                    timerStartedAtMs = item.optLong("timerStartedAtMs", base.timerStartedAtMs),
                    pickedUpAtMs = item.optLong("pickedUpAtMs", base.pickedUpAtMs),
                    deliveredAtMs = item.optLong("deliveredAtMs", base.deliveredAtMs),
                    isCompleted = item.optBoolean("isCompleted", base.isCompleted),
                    isCancelled = item.optBoolean("isCancelled", base.isCancelled)
                )
            }
        }
    }

    private fun saveCardDisplayOverrides() {
        val array = JSONArray()
        cardDisplayOverrides.values.forEach { item ->
            array.put(JSONObject().apply {
                put("orderId", item.orderId)
                put("displayOrderId", item.displayOrderId)
                put("storeName", item.storeName)
                put("fare", item.fare)
                put("distanceKm", item.distanceKm)
                put("screenshotPath", item.screenshotPath)
                put("timerStartedAtMs", item.timerStartedAtMs)
                put("pickedUpAtMs", item.pickedUpAtMs)
                put("deliveredAtMs", item.deliveredAtMs)
                put("isCompleted", item.isCompleted)
                put("isCancelled", item.isCancelled)
            })
        }
        getSharedPreferences("card_display_swap", MODE_PRIVATE).edit()
            .putString("items", array.toString())
            .commit()
    }

    private fun clearHomePreview() {
        homePreviewImageView?.setImageDrawable(null)
        homePreviewImageView = null
        homePreviewBitmap?.let { if (!it.isRecycled) it.recycle() }
        homePreviewBitmap = null
        homePreviewOrderId = ""
    }

    /**
     * 辨識成功時讓整個欄位面呈現暖金色亮光；未辨識時恢復原本深色卡片。
     * 不更動欄位尺寸、圓角、位置或文字樣式。
     */
    private fun setTotalCardRecognizedState(cardView: View, recognized: Boolean) {
        if (recognized) {
            cardView.setLayerType(View.LAYER_TYPE_SOFTWARE, null)
            cardView.background = makeTotalCardGlowBackground(12)
        } else {
            cardView.background = makeSlotDrawable()
            cardView.setLayerType(View.LAYER_TYPE_NONE, null)
        }
    }

    private fun resetTotalCardRecognizedState() {
        totalCardRecognized = false
        homeRecognizedCardViews.forEach { cardView ->
            setTotalCardRecognizedState(cardView, recognized = false)
        }
        bindHomeMetricBoxes(hit = false)
    }

    /**
     * 金額辨識時保留深色卡面，只在圓角外框周圍呈現低亮度淡琥珀光暈。
     */
    private fun makeTotalCardGlowBackground(radiusDp: Int): Drawable = object : Drawable() {
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.parseColor("#14120E")
        }
        private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = dp(2).toFloat()
            color = Color.parseColor("#80D99A35")
            setShadowLayer(dp(8).toFloat(), 0f, 0f, Color.parseColor("#66D97706"))
        }
        private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = dp(1).toFloat()
            color = Color.parseColor("#665C4528")
        }

        override fun draw(canvas: Canvas) {
            val b = bounds
            val radius = dp(radiusDp).toFloat()
            val glowRect = RectF(
                b.left + dp(4).toFloat(), b.top + dp(4).toFloat(),
                b.right - dp(4).toFloat(), b.bottom - dp(4).toFloat()
            )
            val fillRect = RectF(
                b.left + dp(2).toFloat(), b.top + dp(2).toFloat(),
                b.right - dp(2).toFloat(), b.bottom - dp(2).toFloat()
            )
            canvas.drawRoundRect(glowRect, radius, radius, glowPaint)
            canvas.drawRoundRect(fillRect, radius, radius, fillPaint)
            canvas.drawRoundRect(fillRect, radius, radius, strokePaint)
        }

        override fun setAlpha(alpha: Int) {
            fillPaint.alpha = alpha
            glowPaint.alpha = alpha
            strokePaint.alpha = alpha
        }

        override fun setColorFilter(colorFilter: ColorFilter?) {
            fillPaint.colorFilter = colorFilter
            glowPaint.colorFilter = colorFilter
            strokePaint.colorFilter = colorFilter
        }

        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
    }

    private fun makeMetricBoxGlow(
        active: Boolean,
        borderHex: String,
        glowHex: String,
        topHex: String,
        cornerDp: Int = 12
    ): Drawable = object : Drawable() {
        private val glow = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = dp(4).toFloat()
            color = Color.parseColor(glowHex)
        }
        private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        private val border = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = resources.displayMetrics.density * (if (active) 1.5f else 1f)
            color = Color.parseColor(if (active) borderHex else "#2A3342")
        }
        override fun draw(canvas: Canvas) {
            val box = RectF(bounds).apply { inset(dp(2).toFloat(), dp(2).toFloat()) }
            val r = dp(cornerDp).toFloat()
            if (active) {
                canvas.drawRoundRect(box, r, r, glow)
                fill.shader = LinearGradient(
                    box.left, box.top, box.left, box.bottom,
                    intArrayOf(Color.parseColor(topHex), Color.parseColor("#1D1B18"), Color.parseColor("#151922")),
                    floatArrayOf(0f, 0.52f, 1f), Shader.TileMode.CLAMP
                )
            } else {
                fill.shader = null
                fill.color = Color.parseColor("#111620")
            }
            canvas.drawRoundRect(box, r, r, fill)
            canvas.drawRoundRect(box, r, r, border)
        }
        override fun setAlpha(alpha: Int) { glow.alpha = alpha; fill.alpha = alpha; border.alpha = alpha }
        override fun setColorFilter(cf: ColorFilter?) { glow.colorFilter = cf; fill.colorFilter = cf; border.colorFilter = cf }
        @Deprecated("Deprecated in Java") override fun getOpacity() = PixelFormat.TRANSLUCENT
    }

    // 主頁金額／公里／分鐘欄位：保留深色底，只顯示上方燈線與框內垂直下照光。
    private fun makeMetricLampBackground(
        active: Boolean,
        lampHex: String,
        cornerDp: Int = 12
    ): Drawable = object : Drawable() {
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.parseColor("#111620")
        }
        private val beamPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val lampPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = dp(2f).toFloat()
            strokeCap = Paint.Cap.BUTT
        }

        override fun draw(canvas: Canvas) {
            val box = RectF(bounds).apply { inset(dp(2f).toFloat(), dp(2f).toFloat()) }
            val radius = dp(cornerDp).toFloat()
            canvas.drawRoundRect(box, radius, radius, fillPaint)

            val save = canvas.save()
            canvas.clipPath(Path().apply {
                addRoundRect(box, radius, radius, Path.Direction.CW)
            })

            if (active) {
                val color = Color.parseColor(lampHex)
                beamPaint.shader = LinearGradient(
                    box.centerX(), box.top, box.centerX(), box.bottom,
                    intArrayOf(
                        Color.argb(105, Color.red(color), Color.green(color), Color.blue(color)),
                        Color.argb(48, Color.red(color), Color.green(color), Color.blue(color)),
                        Color.argb(0, Color.red(color), Color.green(color), Color.blue(color))
                    ),
                    floatArrayOf(0f, 0.48f, 1f),
                    Shader.TileMode.CLAMP
                )
                canvas.drawRoundRect(box, radius, radius, beamPaint)
                lampPaint.color = color
            } else {
                beamPaint.shader = null
                lampPaint.color = Color.parseColor("#526174")
            }

            // 上方燈線完整沿欄位寬度；光束只在框內向下淡出，不加外圍光暈。
            val lampY = box.top + dp(1f).toFloat()
            canvas.drawLine(box.left, lampY, box.right, lampY, lampPaint)
            canvas.restoreToCount(save)
        }

        override fun setAlpha(alpha: Int) {
            fillPaint.alpha = alpha
            beamPaint.alpha = alpha
            lampPaint.alpha = alpha
        }

        override fun setColorFilter(colorFilter: ColorFilter?) {
            fillPaint.colorFilter = colorFilter
            beamPaint.colorFilter = colorFilter
            lampPaint.colorFilter = colorFilter
        }

        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
    }

    private fun bindThreeBoxesGlow(
        amountBox: View, amountTv: TextView, amountHit: Boolean,
        kmBox: View, kmTv: TextView, kmHit: Boolean, ratePerKm: Double?,
        minBox: View, minTv: TextView, minHit: Boolean
    ) {
        val amountActive = amountHit && amountTv.text.isNotBlank()
        val kmActive = kmHit && kmTv.text.isNotBlank()
        val minActive = minHit && minTv.text.isNotBlank()

        val kmValue = Regex("""\d+(?:\.\d+)?""")
            .find(kmTv.text.toString())?.value?.toDoubleOrNull()
        val minValue = Regex("""\d+(?:\.\d+)?""")
            .find(minTv.text.toString())?.value?.toDoubleOrNull()

        val amountColor = "#FBBF24" // 金額：黃色
        val kmColor = when {
            kmValue == null -> "#7DD3FC"
            kmValue > 3.0 -> "#EF4444"
            else -> "#7DD3FC"
        }
        val minColor = when {
            minValue == null -> "#A78BFA"
            minValue > 15.0 -> "#EF4444"
            else -> "#A78BFA"
        }

        amountBox.background = makeMetricLampBackground(amountActive, amountColor)
        kmBox.background = makeMetricLampBackground(kmActive, kmColor)
        minBox.background = makeMetricLampBackground(minActive, minColor)

        // 文字維持原本白色並繪製在背景光束上方，確保不被燈光遮住。
        amountTv.setTextColor(Color.WHITE)
        amountTv.setShadowLayer(0f, 0f, 0f, Color.TRANSPARENT)
        kmTv.setTextColor(Color.WHITE)
        kmTv.setShadowLayer(0f, 0f, 0f, Color.TRANSPARENT)
        minTv.setTextColor(Color.WHITE)
        minTv.setShadowLayer(0f, 0f, 0f, Color.TRANSPARENT)
    }

    private fun bindHomeMetricBoxes(hit: Boolean) {
        val amountBox = homeAmountBox ?: return
        val amountTv = homeAmountTv ?: return
        val kmBox = homeKmBox ?: return
        val kmTv = homeKmTv ?: return
        val minBox = homeMinBox ?: return
        val minTv = homeMinTv ?: return
        bindThreeBoxesGlow(
            amountBox, amountTv, hit && amountTv.text.isNotBlank(),
            kmBox, kmTv, hit && kmTv.text.isNotBlank(), homeMetricRatePerKm,
            minBox, minTv, hit && minTv.text.isNotBlank()
        )
    }

    private fun clearOcrDisplay() {
        resetTotalCardRecognizedState()
        latestOcrOrderId = ""
        ocrStatusText = "等待截圖或手動輸入"
        ocrFareText = ""
        ocrKmText = ""
        ocrMinutesText = ""
        ocrBonusText = ""
    }

    private fun handleBackupIntent(intent: Intent?) {
        if (intent?.action == BackupManager.ACTION_OPEN_BACKUP_SETTINGS) {
            currentTab = 3
            lastBackupNoticePath = intent.getStringExtra(BackupManager.EXTRA_BACKUP_FILE_PATH).orEmpty()
        }
    }

    private fun requestPostNotificationIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) == android.content.pm.PackageManager.PERMISSION_GRANTED
            if (!granted) {
                notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    private fun ensureOverlayReady() {
        if (!Settings.canDrawOverlays(this)) {
            val intent = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:$packageName")
            )
            overlayPermissionLauncher.launch(intent)
        } else {
            startOverlayService()
        }
    }

    private fun startAutoScreenshotOcrService() {
        getSharedPreferences("ai_background_guard", MODE_PRIVATE).edit()
            .putBoolean("ocr_monitor_enabled", true)
            .apply()
        val intent = Intent(this, AutoScreenshotOcrService::class.java)
        ContextCompat.startForegroundService(this, intent)
        Toast.makeText(this, "相簿新截圖監聽已啟動", Toast.LENGTH_LONG).show()
    }

    private fun requestInitialGalleryPermissionIfNeeded() {
        val prefs = getSharedPreferences("app_first_launch", MODE_PRIVATE)
        if (prefs.getBoolean("gallery_permission_prompted", false)) {
            requestInitialMicrophonePermissionIfNeeded()
            return
        }

        val permission = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            Manifest.permission.READ_MEDIA_IMAGES
        } else {
            Manifest.permission.READ_EXTERNAL_STORAGE
        }
        val granted = ContextCompat.checkSelfPermission(this, permission) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED
        prefs.edit().putBoolean("gallery_permission_prompted", true).apply()
        if (!granted) {
            galleryPermissionLauncher.launch(permission)
        } else {
            requestInitialMicrophonePermissionIfNeeded()
        }
    }

    private fun requestInitialMicrophonePermissionIfNeeded() {
        val prefs = getSharedPreferences("app_first_launch", MODE_PRIVATE)
        if (prefs.getBoolean("microphone_permission_prompted", false)) {
            requestInitialBluetoothPermissionIfNeeded()
            return
        }
        prefs.edit().putBoolean("microphone_permission_prompted", true).apply()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            microphonePermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
        } else {
            requestInitialBluetoothPermissionIfNeeded()
        }
    }

    private fun requestInitialBluetoothPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        val prefs = getSharedPreferences("app_first_launch", MODE_PRIVATE)
        if (prefs.getBoolean("bluetooth_connect_permission_prompted", false)) return
        prefs.edit().putBoolean("bluetooth_connect_permission_prompted", true).apply()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            bluetoothConnectPermissionLauncher.launch(Manifest.permission.BLUETOOTH_CONNECT)
        }
    }

    private fun requestScreenshotMonitorPermission() {
        resetTotalCardRecognizedState()
        val permission = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            Manifest.permission.READ_MEDIA_IMAGES
        } else {
            Manifest.permission.READ_EXTERNAL_STORAGE
        }
        val granted = ContextCompat.checkSelfPermission(this, permission) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED
        if (granted) {
            startAutoScreenshotOcrService()
        } else {
            galleryPermissionLauncher.launch(permission)
        }
    }

    private fun startOverlayService() {
        getSharedPreferences("overlay_visibility", MODE_PRIVATE).edit()
            .putBoolean("app_visible", true).apply()
        val intent = Intent(this, OverlayService::class.java).apply {
            action = OverlayService.ACTION_HIDE
        }
        ContextCompat.startForegroundService(this, intent)
    }

    private fun setOverlayAppVisible(visible: Boolean) {
        getSharedPreferences("overlay_visibility", MODE_PRIVATE).edit()
            .putBoolean("app_visible", visible).apply()
        if (!Settings.canDrawOverlays(this)) return
        val intent = Intent(this, OverlayService::class.java).apply {
            action = if (visible) OverlayService.ACTION_HIDE else OverlayService.ACTION_SHOW
        }
        ContextCompat.startForegroundService(this, intent)
    }

    private fun notifyOverlayRefresh() {
        if (!Settings.canDrawOverlays(this)) return
        val intent = Intent(this, OverlayService::class.java).apply {
            action = OverlayService.ACTION_REFRESH
        }
        ContextCompat.startForegroundService(this, intent)
    }

    private fun buildLayout() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = makeScreenBgDrawable()
            layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        }
        contentContainer = NestedScrollView(this).apply {
            isFillViewport = true
            isNestedScrollingEnabled = true
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
            setPadding(dp(14), dp(14), dp(14), dp(14))
        }
        val bottomBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            background = makeScreenBgDrawable()
            setPadding(dp(6), dp(6), dp(6), dp(10))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        val tabs = BottomNavTab.values().toList()
        navItems = tabs.mapIndexed { idx, tab ->
            val indicator = View(this).apply {
                setBackgroundColor(Color.parseColor("#F59E0B"))
                visibility = View.INVISIBLE
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(2))
            }
            val iconView = ImageView(this).apply {
                scaleType = ImageView.ScaleType.CENTER_INSIDE
                layoutParams = LinearLayout.LayoutParams(dp(24), dp(24)).apply { topMargin = dp(5) }
            }
            val labelView = TextView(this).apply {
                text = tab.label
                textSize = 11f
                gravity = Gravity.CENTER
                maxLines = 1
                setPadding(0, dp(2), 0, 0)
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            }
            val item = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                setBackgroundColor(Color.parseColor("#0B0F17"))
                layoutParams = LinearLayout.LayoutParams(0, dp(58), 1f).apply {
                    if (idx > 0) marginStart = dp(6)
                }
                addView(indicator)
                addView(iconView)
                addView(labelView)
                setOnClickListener {
                    currentTab = idx
                    renderCurrentTab()
                }
            }
            bottomBar.addView(item)
            BottomNavItemViews(item, indicator, iconView, labelView, tab)
        }
        root.addView(contentContainer)
        root.addView(bottomBar)
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val statusTop = insets.getInsets(WindowInsetsCompat.Type.statusBars()).top
            val bottomInset = insets.getInsets(WindowInsetsCompat.Type.navigationBars()).bottom
            view.setPadding(0, statusTop + dp(12), 0, bottomInset)
            insets
        }
        setContentView(root)
        ViewCompat.requestApplyInsets(root)
    }

    private fun updateNavStyles() {
        navItems.forEachIndexed { idx, item ->
            bindBottomNavItem(item.container, item.indicator, item.iconView, item.labelView, item.tab, idx == currentTab)
        }
    }

    private fun makeNavIconDrawable(tab: BottomNavTab, selected: Boolean): Drawable =
        object : Drawable() {
            private val iconColor = Color.parseColor(if (selected) "#FBBF24" else "#94A3B8")
            private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = iconColor
                style = Paint.Style.STROKE
                strokeWidth = dp(2).toFloat()
                strokeCap = Paint.Cap.ROUND
                strokeJoin = Paint.Join.ROUND
            }

            override fun draw(canvas: Canvas) {
                val rect = RectF(bounds)
                val cx = rect.centerX()
                val cy = rect.centerY()
                val s = minOf(rect.width(), rect.height()) * 0.36f
                when (tab) {
                    BottomNavTab.HOME -> {
                        val path = Path().apply {
                            moveTo(cx - s, cy)
                            lineTo(cx, cy - s)
                            lineTo(cx + s, cy)
                            lineTo(cx + s * 0.72f, cy)
                            lineTo(cx + s * 0.72f, cy + s * 0.85f)
                            lineTo(cx - s * 0.72f, cy + s * 0.85f)
                            lineTo(cx - s * 0.72f, cy)
                            close()
                        }
                        paint.style = if (selected) Paint.Style.FILL else Paint.Style.STROKE
                        canvas.drawPath(path, paint)
                    }
                    BottomNavTab.STATS -> {
                        paint.style = Paint.Style.FILL
                        val w = s * 0.36f
                        val gap = s * 0.22f
                        val baseY = cy + s * 0.82f
                        canvas.drawRoundRect(RectF(cx - gap - 2*w, cy + s*0.08f, cx - gap - w, baseY), dp(2).toFloat(), dp(2).toFloat(), paint)
                        canvas.drawRoundRect(RectF(cx - w/2, cy - s*0.62f, cx + w/2, baseY), dp(2).toFloat(), dp(2).toFloat(), paint)
                        canvas.drawRoundRect(RectF(cx + gap + w, cy - s*0.18f, cx + gap + 2*w, baseY), dp(2).toFloat(), dp(2).toFloat(), paint)
                    }
                    BottomNavTab.DONE -> {
                        paint.style = Paint.Style.STROKE
                        canvas.drawRoundRect(RectF(cx-s*0.82f, cy-s*0.82f, cx+s*0.82f, cy+s*0.82f), dp(4).toFloat(), dp(4).toFloat(), paint)
                        val check = Path().apply {
                            moveTo(cx-s*0.42f, cy+s*0.02f)
                            lineTo(cx-s*0.10f, cy+s*0.36f)
                            lineTo(cx+s*0.48f, cy-s*0.34f)
                        }
                        canvas.drawPath(check, paint)
                    }
                    BottomNavTab.SETTINGS -> {
                        paint.style = Paint.Style.STROKE
                        canvas.drawCircle(cx, cy, s*0.42f, paint)
                        for (i in 0 until 6) {
                            val angle = Math.toRadians((i*60).toDouble())
                            val x1 = cx + (kotlin.math.cos(angle)*s*0.62f).toFloat()
                            val y1 = cy + (kotlin.math.sin(angle)*s*0.62f).toFloat()
                            val x2 = cx + (kotlin.math.cos(angle)*s*0.92f).toFloat()
                            val y2 = cy + (kotlin.math.sin(angle)*s*0.92f).toFloat()
                            canvas.drawLine(x1, y1, x2, y2, paint)
                        }
                    }
                }
            }
            override fun setAlpha(alpha: Int) { paint.alpha = alpha }
            override fun setColorFilter(colorFilter: ColorFilter?) { paint.colorFilter = colorFilter }
            @Deprecated("Deprecated in Java")
            override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
        }

    private fun makeActionIconDrawable(
        action: TopActionIcon,
        tintColor: Int = Color.parseColor("#F8FAFC")
    ): Drawable = object : Drawable() {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = dp(2).toFloat()
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
            color = tintColor
        }

        override fun draw(canvas: Canvas) {
            val r = RectF(bounds)
            val cx = r.centerX()
            val cy = r.centerY()
            val s = minOf(r.width(), r.height()) * 0.36f

            when (action) {
                TopActionIcon.LISTEN_SCREENSHOT -> {
                    canvas.drawRoundRect(
                        RectF(cx - s * 0.85f, cy - s * 0.65f, cx + s * 0.65f, cy + s * 0.75f),
                        dp(3).toFloat(), dp(3).toFloat(), paint
                    )
                    canvas.drawArc(
                        RectF(cx + s * 0.15f, cy - s * 0.95f, cx + s * 0.95f, cy - s * 0.15f),
                        -75f, 75f, false, paint
                    )
                }
                TopActionIcon.RELOAD_SCREENSHOT -> {
                    canvas.drawArc(
                        RectF(cx - s * 0.78f, cy - s * 0.78f, cx + s * 0.78f, cy + s * 0.78f),
                        -35f, 285f, false, paint
                    )
                    val tipX = cx + s * 0.78f
                    val tipY = cy
                    canvas.drawLine(tipX - s * 0.28f, tipY - s * 0.25f, tipX, tipY, paint)
                    canvas.drawLine(tipX + s * 0.28f, tipY - s * 0.25f, tipX, tipY, paint)
                    val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                        style = Paint.Style.FILL
                        color = tintColor
                    }
                    canvas.drawCircle(cx, cy, dp(2).toFloat(), dotPaint)
                }
                TopActionIcon.SWAP_PHOTO -> {
                    canvas.drawLine(cx - s * 0.8f, cy - s * 0.35f, cx + s * 0.8f, cy - s * 0.35f, paint)
                    canvas.drawLine(cx + s * 0.45f, cy - s * 0.7f, cx + s * 0.8f, cy - s * 0.35f, paint)
                    canvas.drawLine(cx + s * 0.45f, cy, cx + s * 0.8f, cy - s * 0.35f, paint)
                    canvas.drawLine(cx + s * 0.8f, cy + s * 0.35f, cx - s * 0.8f, cy + s * 0.35f, paint)
                    canvas.drawLine(cx - s * 0.45f, cy, cx - s * 0.8f, cy + s * 0.35f, paint)
                    canvas.drawLine(cx - s * 0.45f, cy + s * 0.7f, cx - s * 0.8f, cy + s * 0.35f, paint)
                }
            }
        }

        override fun setAlpha(alpha: Int) { paint.alpha = alpha }
        override fun setColorFilter(colorFilter: ColorFilter?) { paint.colorFilter = colorFilter }
        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
    }

    private fun bindTopActionButton(
        button: TextView,
        action: TopActionIcon,
        label: String,
        primary: Boolean
    ) {
        button.text = label
        // 沿用專案既有的主／次按鈕 Drawable，避免引入不存在的新樣式資源。
        button.background = if (primary && label == "監聽新截圖") MainActionCapsuleLineDrawable(
            DashboardTheme.activeStroke,
            resources.displayMetrics.density,
            intArrayOf(DashboardTheme.activeStart, DashboardTheme.activeMid, DashboardTheme.activeEnd)
        ) else if (primary) homeGradientBg(12) else homeOutlineBg(12)
        button.setTextColor(Color.parseColor("#F8FAFC"))
        val iconSize = dp(18)
        val icon = makeActionIconDrawable(
            action = action,
            tintColor = Color.parseColor(if (primary) "#FFFBEB" else "#FBBF24")
        ).apply { setBounds(0, 0, iconSize, iconSize) }
        button.compoundDrawablePadding = dp(6)
        button.setCompoundDrawables(icon, null, null, null)
    }

    // 底部導覽選取時只額外疊加柔和黃色燈光；保留原底色與上方黃色指示線。
    private fun makeBottomNavGlowDrawable(): Drawable = object : Drawable() {
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.parseColor("#0B0F17")
        }
        private val beamPaint = Paint(Paint.ANTI_ALIAS_FLAG)

        override fun draw(canvas: Canvas) {
            val rect = RectF(bounds).apply { inset(dp(3f).toFloat(), dp(3f).toFloat()) }
            val radius = dp(9f).toFloat()
            canvas.drawRoundRect(rect, radius, radius, fillPaint)

            // 只保留上方黃色燈條向下垂直照亮按鈕內部，不繪製周圍外框光暈。
            val save = canvas.save()
            canvas.clipPath(Path().apply {
                addRoundRect(rect, radius, radius, Path.Direction.CW)
            })
            beamPaint.shader = LinearGradient(
                rect.centerX(), rect.top, rect.centerX(), rect.bottom,
                intArrayOf(
                    Color.parseColor("#77FBBF24"),
                    Color.parseColor("#40FBBF24"),
                    Color.parseColor("#08FBBF24")
                ),
                floatArrayOf(0f, 0.52f, 1f),
                Shader.TileMode.CLAMP
            )
            canvas.drawRoundRect(rect, radius, radius, beamPaint)
            canvas.restoreToCount(save)
        }

        override fun setAlpha(alpha: Int) {
            fillPaint.alpha = alpha
            beamPaint.alpha = alpha
        }

        override fun setColorFilter(colorFilter: ColorFilter?) {
            fillPaint.colorFilter = colorFilter
            beamPaint.colorFilter = colorFilter
        }

        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
    }
    private fun bindBottomNavItem(
        container: LinearLayout,
        indicator: View,
        iconView: ImageView,
        labelView: TextView,
        tab: BottomNavTab,
        selected: Boolean
    ) {
        container.setLayerType(if (selected) View.LAYER_TYPE_SOFTWARE else View.LAYER_TYPE_NONE, null)
        container.background = if (selected) makeBottomNavGlowDrawable()
            else GradientDrawable().apply { setColor(Color.parseColor("#0B0F17")) }
        indicator.visibility = if (selected) View.VISIBLE else View.INVISIBLE
        indicator.setBackgroundColor(Color.parseColor("#F59E0B"))
        iconView.setImageDrawable(makeNavIconDrawable(tab, selected))
        iconView.imageTintList = null
        labelView.text = tab.label
        labelView.setTextColor(Color.parseColor(if (selected) "#FBBF24" else "#94A3B8"))
        labelView.setTypeface(labelView.typeface, if (selected) Typeface.BOLD else Typeface.NORMAL)
    }

    private fun buildPreviewPlaceholder(context: android.content.Context): LinearLayout =
        LinearLayout(context).apply {
            gravity = Gravity.CENTER
            val titleView = TextView(context).apply {
                text = "尚未選擇圖片"
                setTextColor(Color.parseColor("#F8FAFC"))
                textSize = 15f
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
            }
            addView(titleView)
        }

    private fun formatElapsedText(startMs: Long): String {
        val seconds = ((System.currentTimeMillis() - startMs).coerceAtLeast(0L) / 1000L)
        val hours = seconds / 3600
        val minutes = (seconds % 3600) / 60
        val secs = seconds % 60
        return if (hours > 0) String.format(Locale.TAIWAN, "%02d:%02d:%02d", hours, minutes, secs)
        else String.format(Locale.TAIWAN, "%02d:%02d", minutes, secs)
    }

    private fun renderCurrentTab() {
        updateNavStyles()
        val page = when (currentTab) {
            0 -> buildHomePage()
            1 -> buildStatsPage()
            2 -> buildCompletedCalendarPage()
            else -> buildSettingsPage()
        }
        contentContainer.removeAllViews()
        contentContainer.addView(page, ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ))
        if (currentTab == 0) bindHomeMetricBoxes(totalCardRecognized)
        homeTimerHandler.removeCallbacks(homeTimerWatcher)
        if (currentTab == 0) homeTimerHandler.postDelayed(homeTimerWatcher, 1000L)
    }

        private fun swapCardDisplayData(
        firstOrderId: String,
        secondOrderId: String
    ): Boolean {
        if (firstOrderId.isBlank() ||
            secondOrderId.isBlank() ||
            firstOrderId == secondOrderId
        ) return false

        val activeOrders = store.getActiveOrders()
        val firstOrder = activeOrders.firstOrNull { it.orderId == firstOrderId } ?: return false
        val secondOrder = activeOrders.firstOrNull { it.orderId == secondOrderId } ?: return false

        val firstCard = cardDisplayOverrides[firstOrderId] ?: firstOrder
        val secondCard = cardDisplayOverrides[secondOrderId] ?: secondOrder

        val firstHasFile = firstCard.screenshotPath.isNotBlank() && File(firstCard.screenshotPath).isFile
        val secondHasFile = secondCard.screenshotPath.isNotBlank() && File(secondCard.screenshotPath).isFile
        if (!firstHasFile && !secondHasFile) return false

        // 只互換主頁截圖與該圖的訂單資料；不改計時、取餐／送達狀態或懸浮球。
        cardDisplayOverrides[firstOrderId] = firstCard.copy(
            displayOrderId = secondCard.displayOrderId,
            storeName = secondCard.storeName,
            fare = secondCard.fare,
            distanceKm = secondCard.distanceKm,
            screenshotPath = secondCard.screenshotPath
        )

        cardDisplayOverrides[secondOrderId] = secondCard.copy(
            displayOrderId = firstCard.displayOrderId,
            storeName = firstCard.storeName,
            fare = firstCard.fare,
            distanceKm = firstCard.distanceKm,
            screenshotPath = firstCard.screenshotPath
        )

        saveCardDisplayOverrides()
        syncBottomCardInputsFromOverrides(firstOrderId, secondOrderId)
        return true
    }

    private fun syncBottomCardInputsFromOverrides(
        firstOrderId: String,
        secondOrderId: String
    ) {
        val currentOrderId = when {
            latestOcrOrderId == firstOrderId || latestOcrOrderId == secondOrderId -> latestOcrOrderId
            homePreviewOrderId == firstOrderId || homePreviewOrderId == secondOrderId -> homePreviewOrderId
            else -> return
        }

        val targetCard = cardDisplayOverrides[currentOrderId] ?: return
        resetTotalCardRecognizedState()
        latestOcrOrderId = currentOrderId
        homePreviewOrderId = currentOrderId
        ocrStatusText = "互換資料已同步"
        ocrFareText = if (targetCard.fare > 0.0) "${targetCard.fare.toInt()} 元" else ""
        ocrKmText = if (targetCard.distanceKm > 0.0) "${targetCard.distanceKm} km" else ""
        ocrMinutesText = ""
        ocrBonusText = ""
        summaryStatusText = targetCard.storeName.ifBlank {
            targetCard.displayOrderId.ifBlank { targetCard.orderId }
        }
    }

    /** 1. 主頁：摘要、可捲動進行中小卡、獨立截圖預覽與辨識資料 */
    private fun makePreviewFrameDrawable(
        outerCornerDp: Float = 18f,
        innerInsetDp: Float = 14f,
        innerCornerDp: Float = 12f,
        bracketLenDp: Float = 26f
    ): Drawable = object : Drawable() {
        private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.TRANSPARENT
        }
        private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = dp(6f).toFloat()
            color = Color.parseColor("#5538BDF8")
            maskFilter = BlurMaskFilter(dp(6f).toFloat(), BlurMaskFilter.Blur.NORMAL)
        }
        private val outerBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = dp(2.2f).toFloat()
            color = Color.parseColor("#38BDF8")
        }
        private val bracketPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = dp(2.2f).toFloat()
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
            color = Color.parseColor("#38BDF8")
        }
        // 保留原本內圈虛線顏色；只讓外框燈光改為冷藍色。
        private val dashedRectPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = dp(1.2f).toFloat()
            color = Color.parseColor("#6694A3B8")
            pathEffect = DashPathEffect(floatArrayOf(dp(5f).toFloat(), dp(4f).toFloat()), 0f)
        }

        override fun draw(canvas: Canvas) {
            val rect = RectF(bounds).apply { inset(dp(4f).toFloat(), dp(4f).toFloat()) }
            val rOut = dp(outerCornerDp).toFloat()

            canvas.drawRoundRect(rect, rOut, rOut, glowPaint)
            canvas.drawRoundRect(rect, rOut, rOut, bgPaint)
            canvas.drawRoundRect(rect, rOut, rOut, outerBorderPaint)

            val innerInset = dp(innerInsetDp).toFloat()
            val innerRect = RectF(rect).apply { inset(innerInset, innerInset) }
            canvas.drawRoundRect(innerRect, dp(innerCornerDp).toFloat(), dp(innerCornerDp).toFloat(), dashedRectPaint)

            val bPad = dp(8f).toFloat()
            val bRect = RectF(rect).apply { inset(bPad, bPad) }
            val len = dp(bracketLenDp).toFloat()
            val br = dp(12f).toFloat()

            canvas.drawPath(Path().apply {
                moveTo(bRect.left, bRect.top + len)
                lineTo(bRect.left, bRect.top + br)
                quadTo(bRect.left, bRect.top, bRect.left + br, bRect.top)
                lineTo(bRect.left + len, bRect.top)
            }, bracketPaint)

            canvas.drawPath(Path().apply {
                moveTo(bRect.right - len, bRect.top)
                lineTo(bRect.right - br, bRect.top)
                quadTo(bRect.right, bRect.top, bRect.right, bRect.top + br)
                lineTo(bRect.right, bRect.top + len)
            }, bracketPaint)

            canvas.drawPath(Path().apply {
                moveTo(bRect.left, bRect.bottom - len)
                lineTo(bRect.left, bRect.bottom - br)
                quadTo(bRect.left, bRect.bottom, bRect.left + br, bRect.bottom)
                lineTo(bRect.left + len, bRect.bottom)
            }, bracketPaint)

            canvas.drawPath(Path().apply {
                moveTo(bRect.right - len, bRect.bottom)
                lineTo(bRect.right - br, bRect.bottom)
                quadTo(bRect.right, bRect.bottom, bRect.right, bRect.bottom - br)
                lineTo(bRect.right, bRect.bottom - len)
            }, bracketPaint)
        }

        override fun setAlpha(alpha: Int) {
            bgPaint.alpha = alpha
            glowPaint.alpha = alpha
            outerBorderPaint.alpha = alpha
            bracketPaint.alpha = alpha
            dashedRectPaint.alpha = alpha
        }

        override fun setColorFilter(cf: ColorFilter?) {
            glowPaint.colorFilter = cf
            outerBorderPaint.colorFilter = cf
            bracketPaint.colorFilter = cf
            dashedRectPaint.colorFilter = cf
        }

        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
    }

    private fun buildHomePage(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        homeTimerViews.clear()
        homeRecognizedCardViews.clear()
        homeAmountBox = null
        homeAmountTv = null
        homeKmBox = null
        homeKmTv = null
        homeMinBox = null
        homeMinTv = null
        homeMetricRatePerKm = null
        val config = store.getLawConfig()
        val activeOrders = store.getActiveOrders()
        val allOrders = store.getAllOrders()
        val displayOrders = activeOrders.map { cardDisplayOverrides[it.orderId] ?: it }
        // 主頁 OCR 暫存 ID 為空時，直接以共用訂單資料補顯示，不建立或複製訂單。
        val displayOcrOrder = displayOrders.firstOrNull { it.orderId == latestOcrOrderId }
            ?: displayOrders.maxByOrNull { it.createdAtMs }
        val netIncome = DiffEngine.calcNetIncome(activeOrders)
        val cashTotal = activeOrders.sumOf { it.cashCollected }
        homeHasCashField = activeOrders.any { it.hasCashPayment || it.cashCollected > 0.0 }
        homeCashValueView = null
        val badgeTotal = DiffEngine.calcTotalLawDiffBadge(store)

        val idleLampDrawable = if (activeOrders.isEmpty()) ActiveOrdersIdleLampDrawable() else null
        val orderSection = column().apply {
            background = idleLampDrawable ?: makeCardDrawable()
            setPadding(dp(12), dp(10), dp(12), dp(if (activeOrders.isNotEmpty()) 20 else 10))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) }
            if (idleLampDrawable != null) {
                addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
                    override fun onViewAttachedToWindow(view: View) {
                        idleLampDrawable.start()
                    }

                    override fun onViewDetachedFromWindow(view: View) {
                        idleLampDrawable.stop()
                    }
                })
            }
        }
        val orderTitleRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        orderTitleRow.addView(labelText("進行中訂單", 16f, true, "#F8FAFC"))
        orderTitleRow.addView(View(this).apply {
            layoutParams = LinearLayout.LayoutParams(0, 1, 1f)
        })
        orderTitleRow.addView(labelText("${activeOrders.size} 筆", 12f, true, "#FBBF24").apply {
            background = makeSlotDrawable()
            setPadding(dp(8), dp(4), dp(8), dp(4))
        })
        orderTitleRow.isClickable = true
        orderTitleRow.isFocusable = true
        orderTitleRow.setOnClickListener {
            activeOrdersExpanded = !activeOrdersExpanded
            renderCurrentTab()
        }
        orderSection.addView(orderTitleRow)

        // 進行中訂單依舊版卡片順序呈現；店家與客戶地址不顯示。
        fun addElapsedTimer(target: LinearLayout, startMs: Long, sizeSp: Float) {
            val timerView = labelText(formatElapsedText(startMs), sizeSp, true, "#F8FAFC")
            homeTimerViews.add(timerView to startMs)
            target.addView(timerView)
        }
        fun lawDiffText(order: DeliveryOrder, groupOrderCount: Int = 1): String {
            val diff = DiffEngine.calcOrderLawDiff(order, config, groupOrderCount = groupOrderCount)
            return "專法差額 ${String.format(Locale.TAIWAN, "%.0f", diff)}"
        }

        fun expectedLawDiffText(order: DeliveryOrder, groupOrderCount: Int): String {
            val seconds = DiffEngine.calcOrderLawDiffThresholdSeconds(order, groupOrderCount)
            val minutes = seconds / 60L
            val remainSeconds = seconds % 60L
            return "預計 ${minutes}分${String.format(Locale.TAIWAN, "%02d", remainSeconds)}秒跳差額"
        }
        fun addOrderActions(target: LinearLayout, order: DeliveryOrder, stackedChild: Boolean) {
            val picked = order.pickedUpAtMs > 0L
            val actions = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(8), 0, 0)
            }
            actions.addView(actionButton("取消單") {
                store.cancelOrder(order.orderId)
                renderCurrentTab()
            }.apply {
                background = MainActionCapsuleLineDrawable(Color.parseColor("#FF8A80"), resources.displayMetrics.density)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            })
            actions.addView(actionButton(if (picked) "取消取餐" else "待取餐") {
                store.togglePickedUp(order.orderId)
                renderCurrentTab()
            }.apply {
                background = MainActionCapsuleLineDrawable(
                    Color.parseColor(if (picked) "#FF8A80" else "#FFD180"),
                    resources.displayMetrics.density
                )
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginStart = dp(6)
                }
            })
            actions.addView(actionButton(if (stackedChild) "此筆送達" else "送達") {
                store.markDelivered(order.orderId)
                renderCurrentTab()
            }.apply {
                background = MainActionCapsuleLineDrawable(Color.parseColor("#80E0B5"), resources.displayMetrics.density)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginStart = dp(6)
                }
            })
            target.addView(actions)
        }

        val orderList = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        if (displayOrders.isEmpty()) {
            orderList.addView(labelText("尚無進行中訂單", 13f, false, "#94A3B8").apply {
                setPadding(dp(4), dp(12), dp(4), dp(12))
            })
        }
        val grouped = displayOrders.groupBy { order ->
            if (order.groupId.isBlank()) "ORDER:${order.orderId}" else "GROUP:${order.groupId}"
        }
        val hasStackedOrders = grouped.values.any { it.size >= 2 }
        grouped.forEach { (_, groupOrders) ->
            val groupOrderCount = allOrders.count {
                if (groupOrders.first().groupId.isBlank()) it.orderId == groupOrders.first().orderId
                else it.groupId == groupOrders.first().groupId
            }
            val isStackGroup = groupOrders.size >= 2
            val groupCard = column().apply {
                background = makeCardDrawable()
                setPadding(dp(12), dp(12), dp(12), dp(12))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(8) }
            }

            if (isStackGroup) {
                val pending = groupOrders.filter { !it.isCompleted && !it.isCancelled }
                val totalFare = pending.sumOf { it.fare }
                val totalKm = pending.sumOf { it.distanceKm }
                val stackHead = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                stackHead.addView(labelText("夾疊單 · ${pending.size}/${groupOrders.size} 待送", 13f, true, "#FBBF24"))
                stackHead.addView(View(this).apply {
                    layoutParams = LinearLayout.LayoutParams(0, 1, 1f)
                })
                stackHead.addView(labelText("$" + totalFare.toInt(), 18f, true, "#F8FAFC"))
                groupCard.addView(stackHead)
                val totalRow = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(0, dp(3), 0, dp(5))
                }
                totalRow.addView(labelText("（${String.format(Locale.TAIWAN, "%.1f", totalKm)} km）", 13f, false, "#CBD5E1"))
                groupCard.addView(totalRow)
                val timerRow = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(0, dp(2), 0, dp(6))
                }
                addElapsedTimer(timerRow, pending.minOfOrNull { it.timerStartedAtMs } ?: System.currentTimeMillis(), 22f)
                val groupLawDiff = pending.sumOf {
                    DiffEngine.calcOrderLawDiff(it, config, groupOrderCount = groupOrderCount)
                }
                timerRow.addView(labelText(
                    "專法差額 ${String.format(Locale.TAIWAN, "%.0f", groupLawDiff)}",
                    15f,
                    true,
                    "#FBBF24"
                ).apply {
                    setPadding(dp(10), 0, 0, 0)
                })
                groupCard.addView(timerRow)
            }

            groupOrders.forEachIndexed { index, order ->
                val orderCard = if (isStackGroup) {
                    column().apply {
                        background = makeSlotDrawable()
                        setPadding(dp(10), dp(8), dp(10), dp(8))
                        layoutParams = LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT
                        ).apply { bottomMargin = dp(7) }
                    }
                } else {
                    groupCard
                }

                val rateConfirmed = order.fare > 0.0 && order.distanceKm > 0.0
                val rate = if (rateConfirmed) DiffEngine.calcRatePerKm(order) else 0.0
                val rateColor = when {
                    !rateConfirmed -> "#FBBF24"
                    rate >= config.kmGreenThreshold -> "#10B981"
                    else -> "#EF4444"
                }
                val rateLabel = if (rateConfirmed) "$" + String.format(Locale.TAIWAN, "%.1f", rate) else "待確認"
                val firstRow = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                firstRow.addView(labelText(
                    if (isStackGroup) "#${index + 1}  " + "$" + order.fare.toInt() else "$" + order.fare.toInt(),
                    if (order.pickedUpAtMs > 0L) 22f else 17f,
                    true,
                    "#F8FAFC"
                ))
                firstRow.addView(View(this).apply {
                    layoutParams = LinearLayout.LayoutParams(0, 1, 1f)
                })
                if (!isStackGroup) {
                    firstRow.addView(labelText("獨立單", 11f, true, "#CBD5E1").apply {
                        background = makeSlotDrawable()
                        setPadding(dp(6), dp(3), dp(6), dp(3))
                    })
                }
                if (order.cashCollected > 0.0) {
                    firstRow.addView(labelText("現金 $" + order.cashCollected.toInt(), 11f, true, "#FBBF24").apply {
                        setPadding(dp(5), 0, 0, 0)
                    })
                }
                if (order.pickedUpAtMs > 0L) {
                    firstRow.addView(labelText("已取餐", 11f, true, "#FBBF24").apply {
                        setPadding(dp(5), 0, 0, 0)
                    })
                }
                if (!isStackGroup) {
                    firstRow.addView(labelText(rateLabel, 11f, true, rateColor).apply {
                        setPadding(dp(5), 0, 0, 0)
                    })
                }
                orderCard.addView(firstRow)

                val distanceRow = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(0, dp(6), 0, dp(2))
                }
                distanceRow.addView(labelText(if (order.distanceKm > 0.0) "${order.distanceKm} km" else "公里待確認", 13f, false, "#CBD5E1"))
                if (isStackGroup) {
                    distanceRow.addView(labelText(rateLabel, 12f, true, rateColor).apply {
                        setPadding(dp(8), 0, 0, 0)
                    })
                }
                orderCard.addView(distanceRow)

                orderCard.addView(labelText(
                    expectedLawDiffText(order, groupOrderCount),
                    13f,
                    true,
                    "#FBBF24"
                ).apply {
                    setTextColor(Color.WHITE)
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

                if (isStackGroup) {
                    val stateRow = LinearLayout(this).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        setPadding(0, dp(4), 0, 0)
                    }
                    addElapsedTimer(stateRow, order.timerStartedAtMs, 16f)
                    stateRow.addView(labelText(
                        if (order.pickedUpAtMs > 0L) "已取餐" else "待取餐",
                        12f,
                        true,
                        if (order.pickedUpAtMs > 0L) "#FBBF24" else "#94A3B8"
                    ).apply {
                        setPadding(dp(8), 0, 0, 0)
                    })
                    stateRow.addView(View(this).apply {
                        layoutParams = LinearLayout.LayoutParams(0, 1, 1f)
                    })
                    stateRow.addView(labelText(lawDiffText(order, groupOrderCount), 15f, true, "#FBBF24"))
                    orderCard.addView(stateRow)
                } else {
                    val timerRow = LinearLayout(this).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        setPadding(0, dp(5), 0, 0)
                    }
                    addElapsedTimer(timerRow, order.timerStartedAtMs, 22f)
                    timerRow.addView(labelText(lawDiffText(order, groupOrderCount), 15f, true, "#FBBF24").apply {
                        setPadding(dp(10), 0, 0, 0)
                    })
                    orderCard.addView(timerRow)
                    orderCard.addView(labelText(
                        if (order.pickedUpAtMs > 0L) "已取餐" else "待取餐",
                        12f,
                        false,
                        "#94A3B8"
                    ).apply { setPadding(0, dp(2), 0, 0) })
                }

                if (isStackGroup) {
                    orderCard.setOnClickListener {
                        if (!screenshotSwapModeEnabled) return@setOnClickListener
                        if (selectedScreenshotSwapOrderId.isBlank()) {
                            if (order.screenshotPath.isBlank() || !File(order.screenshotPath).exists()) {
                                Toast.makeText(this, "這筆訂單沒有可互換的截圖", Toast.LENGTH_SHORT).show()
                                return@setOnClickListener
                            }
                            selectedScreenshotSwapOrderId = order.orderId
                            Toast.makeText(this, "已選第一張，請再點同組另一筆訂單", Toast.LENGTH_SHORT).show()
                        } else if (selectedScreenshotSwapOrderId == order.orderId) {
                            selectedScreenshotSwapOrderId = ""
                        } else {
                            val firstOrder = activeOrders.firstOrNull { it.orderId == selectedScreenshotSwapOrderId }
                            if (firstOrder == null || firstOrder.groupId != order.groupId) {
                                Toast.makeText(this, "請選同一組夾疊單", Toast.LENGTH_SHORT).show()
                                selectedScreenshotSwapOrderId = ""
                            } else {
                                val swapped = swapCardDisplayData(selectedScreenshotSwapOrderId, order.orderId)
                                selectedScreenshotSwapOrderId = ""
                                screenshotSwapModeEnabled = false
                                Toast.makeText(
                                    this,
                                    if (swapped) "兩筆訂單截圖已互換"
                                    else "互換略過：兩筆訂單都必須有有效截圖",
                                    Toast.LENGTH_SHORT
                                ).show()
                            }
                        }
                        renderCurrentTab()
                    }
                }
                addOrderActions(orderCard, order, isStackGroup)
                if (isStackGroup) groupCard.addView(orderCard)
            }
            orderList.addView(groupCard)
        }
        // 清單容器固定保留；預設收合，展開時重新綁定本次讀取的訂單卡片。
        val orderListScroll = object : NestedScrollView(this) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val maxHeight = (resources.displayMetrics.heightPixels * 0.45f).toInt()
                val cappedHeightSpec = View.MeasureSpec.makeMeasureSpec(
                    maxHeight,
                    View.MeasureSpec.AT_MOST
                )
                super.onMeasure(widthMeasureSpec, cappedHeightSpec)
            }
        }.apply {
            isFillViewport = false
            isNestedScrollingEnabled = true
            visibility = if (activeOrdersExpanded) View.VISIBLE else View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            addView(orderList, ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ))
        }
        orderSection.addView(orderListScroll)
        root.addView(orderSection)

        val latestScreenshotOrder = displayOrders
            .firstOrNull {
                it.orderId == latestOcrOrderId &&
                    it.screenshotPath.isNotBlank() &&
                    File(it.screenshotPath).isFile
            }
            ?: displayOrders
                .filter { it.screenshotPath.isNotBlank() && File(it.screenshotPath).isFile }
                .maxByOrNull { it.createdAtMs }
        val latestScreenshotPath = latestScreenshotOrder?.screenshotPath
        homePreviewOrderId = latestScreenshotOrder?.orderId.orEmpty()
        val previewCard = column().apply {
            background = makeOperationPanelDrawable()
            setPadding(dp(12), dp(8), dp(12), dp(8))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(6) }
            addView(labelText("截圖辨識與訂單建立", 14f, true, "#F8FAFC"))
        }

        val actionRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(8)
            }
        }
        actionRow.addView(actionButton("監聽新截圖") {
            requestScreenshotMonitorPermission()
        }.apply {
            bindTopActionButton(this, TopActionIcon.LISTEN_SCREENSHOT, "監聽新截圖", primary = true)
            elevation = dp(3).toFloat()
            layoutParams = LinearLayout.LayoutParams(0, dp(48), 1f)
            minWidth = 0
            minimumWidth = 0
            setPadding(dp(2), dp(8), dp(2), dp(8))
            textSize = 11f
        })
        actionRow.addView(actionButton("重載截圖") {
            // 優先讀取相簿中最新的完整原始截圖；沒有可用原圖時才開啟相簿選圖。
            processLatestScreenshot()
        }.apply {
            bindTopActionButton(this, TopActionIcon.RELOAD_SCREENSHOT, "重載截圖", primary = false)
            layoutParams = LinearLayout.LayoutParams(0, dp(48), 1f).apply { marginStart = dp(6) }
            minWidth = 0
            minimumWidth = 0
            setPadding(dp(2), dp(8), dp(2), dp(8))
            textSize = 11f
        })
        actionRow.addView(actionButton(
            if (screenshotSwapModeEnabled) "取消互換" else "互換相片"
        ) {
            screenshotSwapModeEnabled = !screenshotSwapModeEnabled
            selectedScreenshotSwapOrderId = ""
            renderCurrentTab()
        }.apply {
            isEnabled = hasStackedOrders
            bindTopActionButton(
                this,
                TopActionIcon.SWAP_PHOTO,
                if (screenshotSwapModeEnabled) "取消互換" else "互換相片",
                primary = false
            )
            setTextColor(Color.parseColor(if (hasStackedOrders) "#F8FAFC" else "#64748B"))
            minWidth = 0
            minimumWidth = 0
            setPadding(dp(2), dp(8), dp(2), dp(8))
            textSize = 11f
            layoutParams = LinearLayout.LayoutParams(0, dp(48), 1f).apply { marginStart = dp(6) }
        })

        previewCard.addView(actionRow)

        // 舊版截圖框：置中、固定 4:3，寬度最多 340dp。
        val previewWidth = minOf(340, (resources.displayMetrics.widthPixels / resources.displayMetrics.density).toInt() - 48)
            .coerceAtLeast(180)
        val previewHeight = previewWidth * 3 / 4
        val previewFile = latestScreenshotPath?.let { File(it) }
        clearHomePreview()
        homePreviewOrderId = latestScreenshotOrder?.orderId.orEmpty()
        fun createPreviewFrame(): android.widget.FrameLayout {
            val frame = android.widget.FrameLayout(this).apply {
                setLayerType(View.LAYER_TYPE_SOFTWARE, null)
                background = makePreviewFrameDrawable()
                layoutParams = LinearLayout.LayoutParams(dp(previewWidth), dp(previewHeight)).apply {
                    topMargin = dp(10)
                    gravity = Gravity.CENTER_HORIZONTAL
                }
                clipToOutline = true
            }
            val cornerMarks = object : View(this) {
                private val markPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                    color = Color.parseColor("#FBBF24")
                    style = android.graphics.Paint.Style.STROKE
                    strokeWidth = dp(3).toFloat()
                    strokeCap = android.graphics.Paint.Cap.ROUND
                }

                override fun onDraw(canvas: android.graphics.Canvas) {
                    super.onDraw(canvas)
                    val inset = dp(12).toFloat()
                    val length = dp(26).toFloat()
                    val radius = dp(6).toFloat()
                    val left = inset
                    val top = inset
                    val right = width.toFloat() - inset
                    val bottom = height.toFloat() - inset

                    // 四角使用曲線連接水平／垂直線，讓轉角本身成為圓弧。
                    val marksPath = android.graphics.Path().apply {
                        // 左上
                        moveTo(left + radius, top)
                        lineTo(left + length, top)
                        moveTo(left, top + radius)
                        quadTo(left, top, left + radius, top)

                        // 右上
                        moveTo(right - length, top)
                        lineTo(right - radius, top)
                        quadTo(right, top, right, top + radius)
                        lineTo(right, top + length)

                        // 左下
                        moveTo(left, bottom - length)
                        lineTo(left, bottom - radius)
                        quadTo(left, bottom, left + radius, bottom)
                        lineTo(left + length, bottom)

                        // 右下
                        moveTo(right - length, bottom)
                        lineTo(right - radius, bottom)
                        quadTo(right, bottom, right, bottom - radius)
                        lineTo(right, bottom - length)
                    }
                    canvas.drawPath(marksPath, markPaint)
                }
            }
            cornerMarks.visibility = View.GONE
            frame.addView(cornerMarks, android.widget.FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            ))
            return frame
        }

        if (previewFile != null && previewFile.exists()) {
            homePreviewBitmap = BitmapFactory.decodeFile(previewFile.absolutePath)
            val previewFrame = createPreviewFrame()
            val previewImage = ImageView(this).apply {
                setImageBitmap(homePreviewBitmap)
                scaleType = ImageView.ScaleType.FIT_CENTER
                layoutParams = android.widget.FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                ).apply {
                    setMargins(dp(12), dp(12), dp(12), dp(12))
                }
            }
            homePreviewImageView = previewImage
            previewFrame.addView(previewImage, 0)
            previewCard.addView(previewFrame)
        } else {
            val previewFrame = createPreviewFrame()
            val emptyContent = buildPreviewPlaceholder(this)
            previewFrame.addView(emptyContent, 0, android.widget.FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            ))
            previewCard.addView(previewFrame)
        }

        val captionText = displayOcrOrder?.let { order ->
            "接單時間：${order.createdAtMs.takeIf { it > 0L }?.let { SimpleDateFormat("HH:mm", Locale.TAIWAN).format(Date(it)) } ?: "未記錄"}"
        } ?: "目前沒有圖卡資料"
        previewCard.addView(labelText(captionText, 12f, true, "#CBD5E1").apply {
            setPadding(0, dp(6), 0, dp(2))
        })

        // 左側平台切換、右側確認鍵，分別對齊下方金額與公里欄位。
        val topControlRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(44)
            ).apply { topMargin = dp(8) }
        }
        val modeRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(0, dp(44), 1f)
            background = homeOutlineBg(22)
            setPadding(dp(3), dp(3), dp(3), dp(3))
        }
        fun modeButton(title: String, youli: Boolean): Button = Button(this).apply {
            text = title
            textSize = 14f
            isAllCaps = false
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(8), 0, dp(8), 0)
            minHeight = 0
            minWidth = 0
            background = if (isYouliMode == youli) {
                homeGradientBg(19)
            } else {
                homeOutlineBg(19)
            }
            elevation = if (isYouliMode == youli) dp(2).toFloat() else 0f
            setTextColor(Color.parseColor(if (isYouliMode == youli) "#FFFFFF" else "#A9C7D4"))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
            setOnClickListener {
                isYouliMode = youli
                renderCurrentTab()
            }
        }
        modeRow.addView(modeButton("外送", false))
        modeRow.addView(modeButton("手動", true))
        topControlRow.addView(modeRow)

        val confirmSlot = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.TOP or Gravity.START
            layoutParams = LinearLayout.LayoutParams(0, dp(44), 1f).apply {
                marginStart = dp(8)
            }
        }
        topControlRow.addView(confirmSlot)
        previewCard.addView(topControlRow)
        // 移除主頁「等待截圖」狀態提示，保留截圖辨識資料欄位。

        // 加成文字使用亮金色漸層；只影響文字繪製，不更動欄位資料或尺寸。
        fun applyBonusGoldGradient(view: TextView) {
            view.setTextColor(DashboardTheme.goldFallback)
            fun updateShader() {
                val textWidth = view.paint.measureText(view.text?.toString().orEmpty())
                val width = maxOf(view.width.toFloat() - view.paddingLeft - view.paddingRight, textWidth)
                if (width > 0f) {
                    view.paint.shader = android.graphics.LinearGradient(
                        0f, 0f, width, 0f,
                        intArrayOf(
                            DashboardTheme.bonusGradientColors[0],
                            DashboardTheme.bonusGradientColors[1],
                            DashboardTheme.bonusGradientColors[2],
                            DashboardTheme.bonusGradientColors[3]
                        ),
                        null,
                        android.graphics.Shader.TileMode.CLAMP
                    )
                    view.invalidate()
                }
            }
            view.post(::updateShader)
        }

        // 舊版欄位採自動換行的雙欄格狀排列；只重做外觀，不更動辨識資料。
        fun createOcrField(
            title: String,
            value: String,
            bonus: Boolean = false,
            recognizedGlowCard: Boolean = false
        ): LinearLayout =
            column().apply {
                gravity = Gravity.CENTER
                background = makeSlotDrawable()
                setPadding(dp(10), dp(12), dp(10), dp(12))
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                var titleView: TextView? = null
                if (title.isNotBlank()) {
                    val createdTitleView = labelText(title, 14f, false, if (bonus) "#92400E" else "#94A3B8").apply {
                        gravity = Gravity.CENTER
                    }
                    titleView = createdTitleView
                    if (bonus) applyBonusGoldGradient(createdTitleView)
                    addView(createdTitleView)
                }
                val valueView = labelText(value, 16f, true, if (bonus) "#92400E" else "#F8FAFC").apply {
                    gravity = Gravity.CENTER
                }
                if (bonus) applyBonusGoldGradient(valueView)
                addView(valueView)
                if (recognizedGlowCard) {
                    homeRecognizedCardViews.add(this)
                    setTotalCardRecognizedState(this, totalCardRecognized)
                }
            }
        fun addOcrFieldRow(first: View, second: View? = null) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(8) }
            }
            first.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            row.addView(first)
            if (second != null) {
                second.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginStart = dp(8)
                }
                row.addView(second)
            }
            previewCard.addView(row)
        }
        if (isYouliMode) {
            fun createManualInputField(title: String, hint: String, bonus: Boolean = false): Pair<LinearLayout, EditText> {
                val input = EditText(this).apply {
                    this.hint = hint
                    textSize = 16f
                    gravity = Gravity.CENTER
                    setTextColor(Color.parseColor(if (bonus) "#92400E" else "#F8FAFC"))
                    setHintTextColor(Color.parseColor(if (bonus) "#FFE08A" else "#64748B"))
                    if (bonus) applyBonusGoldGradient(this)
                    inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
                    setSingleLine(true)
                    backgroundTintList = android.content.res.ColorStateList.valueOf(Color.parseColor(if (bonus) "#F59E0B" else "#24B7D0"))
                }
                val field = column().apply {
                    gravity = Gravity.CENTER
                    background = makeSlotDrawable()
                    setPadding(dp(8), dp(7), dp(8), dp(7))
                    val titleView = labelText(title, 14f, false, if (bonus) "#92400E" else "#94A3B8").apply {
                        gravity = Gravity.CENTER
                    }
                    if (bonus) applyBonusGoldGradient(titleView)
                    addView(titleView)
                    addView(input, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(42)))
                }
                return field to input
            }
            val (fareField, fareInput) = createManualInputField("", "輸入金額")
            val (kmField, kmInput) = createManualInputField("", "輸入公里")
            val (minutesField, minutesInput) = createManualInputField("", "輸入分鐘")
            val (bonusField, bonusInput) = createManualInputField("含基本加成", "輸入加成", true)
            addOcrFieldRow(fareField, kmField)
            addOcrFieldRow(minutesField, bonusField)
            val confirmButtonRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.START
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(44))
            }
            confirmButtonRow.addView(actionButton("確認開單") {
                val fare = fareInput.text.toString().toDoubleOrNull()
                val km = kmInput.text.toString().toDoubleOrNull()
                val minutes = minutesInput.text.toString().toDoubleOrNull()
                if (fare == null || fare <= 0.0 || km == null || km <= 0.0 || minutes == null || minutes < 0.0) {
                    Toast.makeText(this, "請輸入有效的金額、公里與分鐘", Toast.LENGTH_SHORT).show()
                    return@actionButton
                }
                val now = System.currentTimeMillis()
                val order = DeliveryOrder(
                    orderId = "YOULI_$now",
                    groupId = "",
                    isStacked = false,
                    storeName = "優物流",
                    fare = fare,
                    distanceKm = km,
                    bonusAmount = bonusInput.text.toString().toDoubleOrNull()?.coerceAtLeast(0.0) ?: 0.0,
                    createdAtMs = now,
                    timerStartedAtMs = now,
                )
                store.upsertOrder(order)
                knownActiveOrderIds.add(order.orderId)
                isYouliMode = true
                notifyOverlayRefresh()
                renderCurrentTab()
                Toast.makeText(this, "優物流訂單已建立", Toast.LENGTH_SHORT).show()
            }.apply {
                layoutParams = LinearLayout.LayoutParams(0, dp(44), 1f)
                background = GradientDrawable().apply {
                    cornerRadius = dp(8).toFloat()
                    setColor(Color.parseColor("#DC2626"))
                }
                setTextColor(Color.WHITE)
            })
            confirmButtonRow.addView(View(this).apply {
                layoutParams = LinearLayout.LayoutParams(0, 1, 1f)
            })
            confirmSlot.addView(confirmButtonRow)
        } else {
            val homeFareText = ocrFareText.ifBlank {
                displayOcrOrder?.takeIf { it.fare > 0.0 }?.let { "${it.fare.toInt()} 元" }.orEmpty()
            }
            val homeKmText = ocrKmText.ifBlank {
                displayOcrOrder?.takeIf { it.distanceKm > 0.0 }?.let { "${it.distanceKm} km" }.orEmpty()
            }
            val homeMinutesText = Regex("""\d{1,2}(?:\.\d+)?""")
                .find(ocrMinutesText)?.value?.toDoubleOrNull()?.takeIf { it in 0.0..50.0 }?.let {
                    String.format(Locale.TAIWAN, "%.1f 分鐘", it)
                } ?: displayOcrOrder?.ocrMinutes?.takeIf { it in 0.0..50.0 }?.let {
                    String.format(Locale.TAIWAN, "%.1f 分鐘", it)
                }.orEmpty()
            val homeBonusText = ocrBonusText.ifBlank {
                displayOcrOrder?.bonusAmount?.takeIf { it in 0.0..99.0 }?.let { "${it.toInt()}" }.orEmpty()
            }.let { value -> value }
            val amountField = createOcrField("", homeFareText, recognizedGlowCard = true)
            val kmField = createOcrField("", homeKmText, recognizedGlowCard = true)
            val minField = createOcrField("", homeMinutesText, recognizedGlowCard = true)
            homeAmountBox = amountField
            homeAmountTv = amountField.getChildAt(0) as TextView
            homeKmBox = kmField
            homeKmTv = kmField.getChildAt(0) as TextView
            homeMinBox = minField
            homeMinTv = minField.getChildAt(0) as TextView
            homeMetricRatePerKm = displayOcrOrder?.takeIf { it.distanceKm > 0.0 }?.let {
                it.fare / it.distanceKm
            }
            addOcrFieldRow(amountField, kmField)
            val bonusField = createOcrField("含基本加成", homeBonusText, true).apply {
                visibility = if (homeBonusText.isNotBlank()) View.VISIBLE else View.INVISIBLE
            }
            addOcrFieldRow(minField, bonusField)
        }
        if (homeHasCashField) {
            val cashField = column().apply {
                gravity = Gravity.CENTER
                background = makeMetricBoxGlow(true, "#FBBF24", "#26F59E0B", "#26231C")
                setPadding(dp(10), dp(12), dp(10), dp(12))
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                addView(labelText("收取現金", 14f, false, "#FFFFFF").apply { gravity = Gravity.CENTER })
                val valueView = labelText(if (cashTotal > 0.0) "$" + cashTotal.toInt() else "等待輸入", 16f, true, "#FFFFFF").apply {
                    gravity = Gravity.CENTER
                }
                homeCashValueView = valueView
                addView(valueView)
            }
            val cashRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(8) }
                addView(cashField)
                addView(View(this@MainActivity), LinearLayout.LayoutParams(0, 1, 1f).apply {
                    marginStart = dp(8)
                })
            }
            previewCard.addView(cashRow)
        }

        root.addView(previewCard)

        return root
    }

        /** 2. 統計：今/週/月 + 抽屜式雙週專法結算（只留當期、上期 2 期） + 下方已結算 4 期 */
    private fun buildStatsPage(): View {
        val box = column()
        val config = store.getLawConfig()
        val now = System.currentTimeMillis()
        // Uber Eats 統計日以凌晨 04:00 為分界：04:00 前仍屬前一天。
        val statsDate = Calendar.getInstance(Locale.TAIWAN).apply {
            timeInMillis = now
            add(Calendar.HOUR_OF_DAY, -4)
            set(Calendar.HOUR_OF_DAY, 4)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }
        val todayStart = statsDate.timeInMillis
        val tomorrowStart = Calendar.getInstance(Locale.TAIWAN).apply {
            timeInMillis = todayStart
            add(Calendar.DAY_OF_MONTH, 1)
        }.timeInMillis
        val weekStart = Calendar.getInstance(Locale.TAIWAN).apply {
            timeInMillis = statsDate.timeInMillis
            // 本週固定從星期一凌晨 04:00 開始，不使用台灣日曆預設的星期日起始日。
            while (get(Calendar.DAY_OF_WEEK) != Calendar.MONDAY) {
                add(Calendar.DAY_OF_MONTH, -1)
            }
        }.timeInMillis
        val weekEnd = Calendar.getInstance(Locale.TAIWAN).apply {
            timeInMillis = weekStart
            add(Calendar.DAY_OF_MONTH, 7)
        }.timeInMillis
        val lastWeekStart = Calendar.getInstance(Locale.TAIWAN).apply {
            timeInMillis = weekStart
            add(Calendar.DAY_OF_MONTH, -7)
        }.timeInMillis
        val currentMonth = Calendar.getInstance(Locale.TAIWAN).apply {
            timeInMillis = now
            set(Calendar.DAY_OF_MONTH, 1)
            set(Calendar.HOUR_OF_DAY, 0)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }
        val monthsSinceArchiveStart =
            (currentMonth.get(Calendar.YEAR) - 2026) * 12 +
                currentMonth.get(Calendar.MONTH) - Calendar.DECEMBER
        val maxStatsMonthOffset = minOf(2, monthsSinceArchiveStart.coerceAtLeast(0))
        selectedStatsMonthOffset = selectedStatsMonthOffset.coerceIn(0, maxStatsMonthOffset)
        val selectedMonth = Calendar.getInstance(Locale.TAIWAN).apply {
            timeInMillis = currentMonth.timeInMillis
            add(Calendar.MONTH, -selectedStatsMonthOffset)
        }
        val monthStart = selectedMonth.timeInMillis
        val monthEnd = Calendar.getInstance(Locale.TAIWAN).apply {
            timeInMillis = monthStart
            add(Calendar.MONTH, 1)
        }.timeInMillis
        // 雙週統計從 2026/12/21 開始，只能往前查看，最多保留最近三期。
        val statsZone = java.time.ZoneId.systemDefault()
        val statsLocalDate = java.time.Instant.ofEpochMilli(statsDate.timeInMillis)
            .atZone(statsZone).toLocalDate()
        val biweeklyAnchor = java.time.LocalDate.of(2026, 12, 21)
        val daysFromBiweeklyAnchor = java.time.temporal.ChronoUnit.DAYS.between(biweeklyAnchor, statsLocalDate)
        val currentBiweeklyIndex = Math.floorDiv(daysFromBiweeklyAnchor, 14L)
        // 跨入新一期時自動回到本期；歷史資料不早於 2026/12/21。
        if (lastStatsBiweekCurrentIndex != currentBiweeklyIndex) {
            selectedStatsBiweekOffset = 0
            lastStatsBiweekCurrentIndex = currentBiweeklyIndex
        }
        val minStatsBiweekOffset = -minOf(2L, currentBiweeklyIndex.coerceAtLeast(0L)).toInt()
        selectedStatsBiweekOffset = selectedStatsBiweekOffset.coerceIn(minStatsBiweekOffset, 0)
        val biweeklyStartDate = biweeklyAnchor.plusDays((currentBiweeklyIndex + selectedStatsBiweekOffset) * 14L)
        val biweeklyEndDate = biweeklyStartDate.plusDays(14)
        // Uber 雙週期以星期一凌晨 04:00 為切換點；結束日期顯示下一期星期一。
        val biweeklyStart = biweeklyStartDate.atTime(4, 0).atZone(statsZone).toInstant().toEpochMilli()
        val biweeklyEnd = biweeklyEndDate.atTime(4, 0).atZone(statsZone).toInstant().toEpochMilli()
        val biweeklyDateLabel = "${biweeklyStartDate.monthValue}/${biweeklyStartDate.dayOfMonth}–${biweeklyEndDate.monthValue}/${biweeklyEndDate.dayOfMonth}"
        val rangeOrders = when (statsRange) {
            "BIWEEK" -> store.getAllOrders().filter {
                val timestamp = it.deliveredAtMs.takeIf { t -> t > 0L } ?: it.createdAtMs
                it.isCompleted && !it.isCancelled && timestamp >= biweeklyStart && timestamp < biweeklyEnd
            }
            "WEEK" -> store.getAllOrders().filter {
                val timestamp = it.deliveredAtMs.takeIf { t -> t > 0L } ?: it.createdAtMs
                it.isCompleted && !it.isCancelled && timestamp >= weekStart && timestamp < weekEnd
            }
            "LAST_WEEK" -> store.getAllOrders().filter {
                val timestamp = it.deliveredAtMs.takeIf { t -> t > 0L } ?: it.createdAtMs
                it.isCompleted && !it.isCancelled && timestamp >= lastWeekStart && timestamp < weekStart
            }
            "MONTH" -> store.getAllOrders().filter {
                val timestamp = it.deliveredAtMs.takeIf { t -> t > 0L } ?: it.createdAtMs
                it.isCompleted && !it.isCancelled && timestamp >= monthStart && timestamp < monthEnd
            }
            else -> store.getAllOrders().filter {
                val timestamp = it.deliveredAtMs.takeIf { t -> t > 0L } ?: it.createdAtMs
                it.isCompleted && !it.isCancelled && timestamp >= todayStart && timestamp < tomorrowStart
            }
        }
        val lastWeekSnapshot = if (statsRange == "LAST_WEEK") store.getLastWeekStatsSnapshot() else null
        val computedStats = DiffEngine.summarize(rangeOrders, config)
        val stats = lastWeekSnapshot?.let { snapshot ->
            PeriodStats(
                orderCount = snapshot.orderCount,
                grossFare = snapshot.grossFare,
                cashCollected = snapshot.cashCollected,
                netIncome = snapshot.grossFare - snapshot.cashCollected,
                totalKm = snapshot.totalKm,
                totalLawDiff = snapshot.totalLawDiff
            )
        } ?: computedStats
        val totalLawDiff = lastWeekSnapshot?.totalLawDiff ?: rangeOrders.sumOf { order ->
            val groupCount = rangeOrders.count {
                if (order.groupId.isBlank()) it.orderId == order.orderId else it.groupId == order.groupId
            }
            DiffEngine.calcOrderLawDiff(order, config, now, groupCount)
        }
        val totalLegalIncome = lastWeekSnapshot?.totalLegalIncome ?: (stats.grossFare + totalLawDiff)
        // 統計時間統一使用專法共用的逐筆服務時間，夾疊單各筆分別計算。
        val totalWorkDurationMs = lastWeekSnapshot?.totalWorkDurationMs ?: rangeOrders.sumOf { order ->
            DiffEngine.calcOrderServiceDurationMs(order, now)
        }
        val totalWorkSeconds = totalWorkDurationMs / 1000L
        val totalWorkTimeText = String.format(
            Locale.TAIWAN,
            "%02d:%02d:%02d",
            totalWorkSeconds / 3600L,
            (totalWorkSeconds % 3600L) / 60L,
            totalWorkSeconds % 60L
        )
        val totalHours = totalWorkDurationMs / 3600000.0
        val averageHourly = lastWeekSnapshot?.averageHourly ?: if (totalHours > 0.0) stats.grossFare / totalHours else 0.0
        val averageFare = lastWeekSnapshot?.averageFare ?: if (rangeOrders.isNotEmpty()) stats.grossFare / rangeOrders.size else 0.0
        val averagePerKm = lastWeekSnapshot?.averagePerKm ?: if (stats.totalKm > 0.0) stats.grossFare / stats.totalKm else 0.0
        val averageMinutes = if (rangeOrders.isNotEmpty()) {
            totalWorkDurationMs / 60000.0 / rangeOrders.size
        } else 0.0
        // 總收入跨日累計；每週一 04:00 僅在餘額為正數時歸零。
        val netIncome = lastWeekSnapshot?.totalIncome ?: if (statsRange == "LAST_WEEK") {
            rangeOrders.sumOf { it.fare - it.cashCollected }
        } else {
            store.getCumulativeTotalIncome(now)
        }
        // 加成統計只計入目前統計區間內已完成訂單的 OCR 加成；總額為 0 時不顯示。
        val totalBonus = lastWeekSnapshot?.totalBonus
            ?: rangeOrders.sumOf { it.bonusAmount?.takeIf { amount -> amount > 0.0 } ?: 0.0 }

        val rangeRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 0, 0, dp(10))
        }
        val monthButtonText = if (selectedStatsMonthOffset == 0) {
            "本月"
        } else {
            "${selectedMonth.get(Calendar.MONTH) + 1}月"
        }
        listOf(
            "TODAY" to "今日",
            "WEEK" to if (statsRange == "LAST_WEEK") "上週" else "本週",
            "BIWEEK" to "雙週",
            "MONTH" to monthButtonText
        ).forEachIndexed { i, (key, text) ->
            rangeRow.addView(actionButton(text) {
                when (key) {
                    "WEEK" -> {
                        statsRange = when (statsRange) {
                            "WEEK" -> "LAST_WEEK"
                            "LAST_WEEK" -> "WEEK"
                            else -> "WEEK"
                        }
                    }
                    "MONTH" -> {
                        statsRange = "MONTH"
                        selectedStatsMonthOffset = if (selectedStatsMonthOffset == 0) {
                            maxStatsMonthOffset
                        } else {
                            selectedStatsMonthOffset - 1
                        }
                    }
                    "BIWEEK" -> {
                        statsRange = "BIWEEK"
                        selectedStatsBiweekOffset = if (selectedStatsBiweekOffset <= minStatsBiweekOffset) {
                            0
                        } else {
                            selectedStatsBiweekOffset - 1
                        }
                    }
                    else -> statsRange = key
                }
                renderCurrentTab()
            }.apply {
                // 本週與上週共用原按鈕；選取任一週時維持相同燈光提示。
                background = if (statsRange == key || (key == "WEEK" && statsRange == "LAST_WEEK")) makeStatsLampButtonDrawable()
                    else makeInactiveButtonDrawable(8)
                layoutParams = LinearLayout.LayoutParams(0, dp(44), 1f).apply {
                    if (i > 0) marginStart = dp(6)
                }
            })
        }
        box.addView(rangeRow)
        if (statsRange == "BIWEEK") {
            box.addView(labelText("${biweeklyStartDate.monthValue}月（$biweeklyDateLabel）", 13f, true, "#FBBF24").apply {
                setPadding(dp(2), 0, 0, dp(8))
            })
        }

        // 統計明細：兩欄獨立圓角框；每個數值都由目前已送達訂單即時計算。
        val metrics = listOf(
            "完成單量" to "${stats.orderCount} 單",
            "完成收入" to "$" + stats.grossFare.toInt(),
            "專法差額總計" to "$" + totalLawDiff.toInt(),
            "收入總額" to "$" + totalLegalIncome.toInt(),
            "收取現金" to "$" + stats.cashCollected.toInt(),
            "總收入" to "$" + netIncome.toInt(),
            "實際均時薪" to "$" + averageHourly.toInt() + " /時",
            "平均收入" to "$" + averageFare.toInt() + " /單",
            "完成里程" to String.format(Locale.TAIWAN, "%.1f km", stats.totalKm),
            "平均每公里" to "$" + averagePerKm.toInt() + " /km",
            "接單總時間" to totalWorkTimeText
        ).toMutableList().apply {
            if (totalBonus > 0.0) add("加成收入" to "$" + totalBonus.toInt())
        }
        // 統計頁加成文字沿用主頁相同的亮金色四段漸層；只改文字繪製顏色。
        fun applyStatsBonusGoldGradient(view: TextView) {
            view.setTextColor(DashboardTheme.goldFallback)
            fun updateShader() {
                val textWidth = view.paint.measureText(view.text?.toString().orEmpty())
                val width = maxOf(view.width.toFloat() - view.paddingLeft - view.paddingRight, textWidth)
                if (width > 0f) {
                    view.paint.shader = android.graphics.LinearGradient(
                        0f, 0f, width, 0f,
                        DashboardTheme.bonusGradientColors,
                        null,
                        android.graphics.Shader.TileMode.CLAMP
                    )
                    view.invalidate()
                }
            }
            view.post(::updateShader)
        }

        metrics.chunked(2).forEach { rowMetrics ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(8) }
            }
            rowMetrics.forEachIndexed { index, metric ->
                val metricCard = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    gravity = Gravity.CENTER_VERTICAL
                    background = makeSlotDrawable()
                    setPadding(dp(12), dp(10), dp(12), dp(10))
                    addView(TextView(this@MainActivity).apply {
                        text = metric.first
                        textSize = 13f
                        typeface = Typeface.DEFAULT_BOLD
                        setTextColor(if (metric.first == "加成收入") DashboardTheme.goldFallback else Color.parseColor("#94A3B8"))
                        if (metric.first == "加成收入") applyStatsBonusGoldGradient(this)
                    })
                    addView(TextView(this@MainActivity).apply {
                        text = metric.second
                        textSize = 19f
                        typeface = Typeface.DEFAULT_BOLD
                        setTextColor(
                            when {
                                metric.first == "加成收入" -> DashboardTheme.goldFallback
                                metric.first == "總收入" && netIncome < 0.0 -> Color.parseColor("#EF4444")
                                else -> Color.parseColor("#F8FAFC")
                            }
                        )
                        if (metric.first == "加成收入") applyStatsBonusGoldGradient(this)
                        setPadding(0, dp(5), 0, 0)
                    })
                }
                if (metric.first == "總收入") {
                    metricCard.setOnClickListener { showEditTotalIncomeDialog() }
                }
                row.addView(metricCard, LinearLayout.LayoutParams(0, dp(82), 1f).apply {
                    if (index > 0) marginStart = dp(6)
                    if (index == 0 && rowMetrics.size == 1) marginEnd = dp(6)
                })
            }
            if (rowMetrics.size == 1) {
                row.addView(View(this), LinearLayout.LayoutParams(0, dp(82), 1f).apply {
                    marginStart = dp(6)
                })
            }
            box.addView(row)
        }

        // 抽屜式雙週專法結算（只留當期＋上期 2 期）
        val drawerHeader = actionButton(if (drawerExpanded) "▼ 雙週專法結算抽屜（當期/上期 2 期）" else "▶ 雙週專法結算抽屜（當期/上期 2 期）") {
            drawerExpanded = !drawerExpanded
            renderCurrentTab()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48)).apply {
                topMargin = dp(10)
            }
        }
        box.addView(drawerHeader)

        if (drawerExpanded) {
            val twoPeriods = store.getDrawerBiweeklyPeriods()
            if (twoPeriods.isEmpty()) {
                box.addView(labelText("目前尚無進行中／上期雙週結算資料", 13f, false, "#94A3B8"))
            } else {
                twoPeriods.forEach { p ->
                    box.addView(card(p.label, "單量 ${p.orderCount}｜差額 ${p.lawDiffAmount.toInt()}", Color.parseColor("#F59E0B")))
                }
            }
        }

        box.addView(actionButton("新增／結算本期雙週資料") {
            showSettleBiweeklyDialog()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48)).apply {
                topMargin = dp(8)
            }
        })

        // 下方已結算（固定保留 4 期）
        box.addView(labelText("已結算雙週期別（固定保留 4 期）", 15f, true, "#E2E8F0").apply {
            setPadding(0, dp(14), 0, dp(6))
        })
        val settledFour = store.getSettledBiweeklyPeriods()
        if (settledFour.isEmpty()) {
            box.addView(labelText("尚無已結算期別", 13f, false, "#94A3B8"))
        } else {
            settledFour.forEach { p ->
                val ueSummary = p.uePaidAmount?.let { ueAmount ->
                    val difference = ueAmount - p.lawDiffAmount
                    val result = when {
                        kotlin.math.abs(difference) < 0.5 -> "帳目相符"
                        difference > 0 -> "UE 多給 ${difference.toInt()}"
                        else -> "UE 少給 ${kotlin.math.abs(difference).toInt()}"
                    }
                    "｜UE 給付 ${ueAmount.toInt()}｜$result"
                } ?: "｜UE 給付尚未輸入"
                box.addView(card(p.label, "總額 ${p.totalFare.toInt()}｜APP 專法差額 ${p.lawDiffAmount.toInt()}$ueSummary", Color.parseColor("#10B981")))
            }
        }
        return box
    }

    /** 3. 完成：月曆式點選當日結算抽屜（保留 3 個月） */

    /** 3. 完成：月曆式點選當日結算抽屜（保留 3 個月） */
    private fun buildCompletedCalendarPage(): View {
        val box = column()
        val summaryMap = store.getCompletedDateSummaryMap()

        box.addView(labelText("完成月曆（自動保留近 3 個月）", 16f, true, "#F8FAFC"))

        val grid = GridLayout(this).apply {
            columnCount = 7
            setPadding(0, dp(8), 0, dp(12))
        }
        val cal = Calendar.getInstance().apply {
            add(Calendar.HOUR_OF_DAY, -4)
            set(Calendar.HOUR_OF_DAY, 0)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }
        val fmt = SimpleDateFormat("yyyy-MM-dd", Locale.TAIWAN)
        cal.add(Calendar.DAY_OF_MONTH, -27)
        for (i in 0 until 28) {
            val key = fmt.format(cal.time)
            val dayNum = cal.get(Calendar.DAY_OF_MONTH)
            val count = summaryMap[key]?.size ?: 0
            val btn = Button(this).apply {
                text = if (count > 0) "$dayNum\n($count)" else "$dayNum"
                textSize = 11f
                setPadding(2, 4, 2, 4)
                background = GradientDrawable().apply {
                    cornerRadius = dp(6).toFloat()
                    setColor(
                        when {
                            key == selectedCalendarDate -> Color.parseColor("#2563EB")
                            count > 0 -> Color.parseColor("#1E3A5F")
                            else -> Color.parseColor("#0F172A")
                        }
                    )
                }
                setTextColor(Color.WHITE)
                layoutParams = GridLayout.LayoutParams().apply {
                    width = dp(46)
                    height = dp(48)
                    setMargins(dp(2), dp(2), dp(2), dp(2))
                }
                setOnClickListener {
                    selectedCalendarDate = key
                    getSharedPreferences("voice_completed_selection", MODE_PRIVATE).edit()
                        .putString("date", selectedCalendarDate)
                        .remove("order_id")
                        .apply()
                    expandedCompletedOrderId = ""
                    renderCurrentTab()
                }
            }
            grid.addView(btn)
            cal.add(Calendar.DAY_OF_MONTH, 1)
        }
        val hsv = HorizontalScrollView(this).apply { addView(grid) }
        box.addView(hsv)

        val dayOrders = store.getCompletedOrdersByDate(selectedCalendarDate)
        val dayGross = dayOrders.sumOf { it.fare }
        val dayNet = DiffEngine.calcNetIncome(dayOrders)

        val weekTotalIncome = store.getCumulativeTotalIncome(System.currentTimeMillis())

        box.addView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = makeCardDrawable()
            setPadding(dp(12), dp(10), dp(12), dp(10))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) }
            addView(labelText(
                "當日結算抽屜：$selectedCalendarDate（${dayOrders.size} 單）",
                15f, true, "#38BDF8"
            ))
            addView(labelText(
                "當日完成收入：${dayGross.toInt()} 元",
                13f, false, "#CBD5E1"
            ).apply { setPadding(0, dp(4), 0, 0) })
            addView(LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(4), 0, 0)
                addView(labelText(
                    "當日淨額：${dayNet.toInt()} 元",
                    13f, false, if (dayNet < 0) "#EF4444" else "#CBD5E1"
                ))
                if (weekTotalIncome >= 0.0) {
                    addView(LinearLayout(this@MainActivity).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL or Gravity.END
                        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                        addView(labelText("本週總收入：", 12f, false, "#38BDF8"))
                        addView(labelText(
                            "${weekTotalIncome.toInt()} 元",
                            12f, false, "#38BDF8"
                        ))
                    })
                }
            })
        })
        dayOrders.forEachIndexed { index, o ->
            val completedAt = o.deliveredAtMs.takeIf { it > 0L } ?: o.createdAtMs
            val completedDate = SimpleDateFormat("yyyy/MM/dd", Locale.TAIWAN).format(Date(completedAt - 4L * 60L * 60L * 1000L))
            val paymentText = if (o.cashCollected <= 0.0) "信用卡" else "現金 ${o.cashCollected.toInt()}"
            val expanded = expandedCompletedOrderId == o.orderId
            val item = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = makeSlotDrawable()
                setPadding(dp(10), dp(9), dp(10), dp(9))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(8) }
            }
            val info = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                addView(labelText("${completedDate}#${dayOrders.size - index}｜${o.storeName}", 14f, true, "#E2E8F0"))
                val diffAmountText = o.lawDiffAmount?.takeIf { it > 0.0 }?.let { "$" + String.format(Locale.TAIWAN, "%.2f", it) }
                val diffDetailText = when {
                    o.lawDiffAmount == 0.0 -> null
                    diffAmountText != null -> "本單補差額：$diffAmountText"
                    else -> "本單補差額：未留存"
                }
                val detailText = if (expanded) {
                    listOfNotNull(
                        "接單時間：${o.createdAtMs.takeIf { it > 0L }?.let { SimpleDateFormat("HH:mm", Locale.TAIWAN).format(Date(it)) } ?: "未記錄"}",
                        "完成時間：${o.deliveredAtMs.takeIf { it > 0L }?.let { SimpleDateFormat("HH:mm", Locale.TAIWAN).format(Date(it)) } ?: "未記錄"}",
                        "資費：${o.fare.toInt()}｜$paymentText",
                        diffDetailText
                    ).joinToString("\n")
                } else {
                    "資費 ${o.fare.toInt()}｜$paymentText" + (diffDetailText?.let { "｜補差額 ${diffAmountText ?: "未留存"}" } ?: "")
                }
                val detailView = labelText(detailText, 12f, false, "#94A3B8").apply {
                    setPadding(0, dp(5), 0, 0)
                    if (diffAmountText != null) {
                        val valueStart = detailText.lastIndexOf(diffAmountText)
                        if (valueStart >= 0) {
                            val styledText = android.text.SpannableString(detailText)
                            styledText.setSpan(object : android.text.style.CharacterStyle() {
                                override fun updateDrawState(ds: android.text.TextPaint) {
                                    ds.shader = android.graphics.LinearGradient(
                                        0f, 0f, maxOf(ds.measureText(detailText), 1f), 0f,
                                        DashboardTheme.bonusGradientColors,
                                        null,
                                        android.graphics.Shader.TileMode.CLAMP
                                    )
                                }
                            }, valueStart, valueStart + diffAmountText.length, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                            text = styledText
                        }
                    }
                }
                addView(detailView)
            }
            info.setOnClickListener {
                expandedCompletedOrderId = if (expanded) "" else o.orderId
                getSharedPreferences("voice_completed_selection", MODE_PRIVATE).edit()
                    .putString("date", selectedCalendarDate)
                    .putString("order_id", expandedCompletedOrderId)
                    .apply()
                renderCurrentTab()
            }
            item.addView(info)
            if (o.screenshotPath.isNotBlank()) {
                val bitmap = runCatching { BitmapFactory.decodeFile(o.screenshotPath) }.getOrNull()
                if (bitmap != null) {
                    val thumbnail = ImageView(this).apply {
                        setImageBitmap(bitmap)
                        scaleType = ImageView.ScaleType.CENTER_CROP
                        layoutParams = LinearLayout.LayoutParams(dp(64), dp(64)).apply {
                            marginStart = dp(10)
                        }
                        setOnClickListener {
                            val enlarged = ImageView(this@MainActivity).apply {
                                setImageBitmap(bitmap)
                                adjustViewBounds = true
                                scaleType = ImageView.ScaleType.FIT_CENTER
                                setPadding(dp(8), dp(8), dp(8), dp(8))
                            }
                            AlertDialog.Builder(this@MainActivity)
                                .setView(enlarged)
                                .setPositiveButton("關閉", null)
                                .show()
                        }
                    }
                    item.addView(thumbnail)
                }
            }
            box.addView(item)
        }
        return box
    }

    private fun showEditTirePressureDialog() {
        val current = TirePressurePrefs.load(this)
        val frontInput = EditText(this).apply {
            hint = "前輪胎壓"
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
            setText(current.front.toString().removeSuffix(".0"))
            textSize = 16f
        }
        val rearInput = EditText(this).apply {
            hint = "後輪胎壓"
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
            setText(current.rear.toString().removeSuffix(".0"))
            textSize = 16f
        }
        val unitSpinner = Spinner(this).apply {
            adapter = ArrayAdapter(
                this@MainActivity,
                android.R.layout.simple_spinner_dropdown_item,
                listOf("PSI", "bar", "kPa")
            )
            setSelection(listOf("PSI", "bar", "kPa").indexOf(current.unit).coerceAtLeast(0))
        }
        val form = column().apply {
            setPadding(dp(18), dp(8), dp(18), dp(8))
            addView(labelText("前輪基準值", 13f, true, "#E2E8F0"))
            addView(frontInput)
            addView(labelText("後輪基準值", 13f, true, "#E2E8F0"))
            addView(rearInput)
            addView(labelText("單位", 13f, true, "#E2E8F0"))
            addView(unitSpinner)
            addView(labelText("目前尚未連接感測器；之後連接後以感測器讀值為準。", 12f, false, "#94A3B8"))
        }
        AlertDialog.Builder(this)
            .setTitle("胎壓基準設定")
            .setView(form)
            .setPositiveButton("儲存") { _, _ ->
                val front = frontInput.text.toString().toDoubleOrNull()
                val rear = rearInput.text.toString().toDoubleOrNull()
                val unit = unitSpinner.selectedItem?.toString() ?: "PSI"
                if (front == null || rear == null || !TirePressurePrefs.save(this, front, rear, unit)) {
                    Toast.makeText(this, "請輸入有效的前後輪胎壓數值", Toast.LENGTH_LONG).show()
                } else {
                    Toast.makeText(this, "胎壓基準已儲存", Toast.LENGTH_SHORT).show()
                    renderCurrentTab()
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun buildSettingsPage(): View {
        val box = column()
        val cfg = store.getLawConfig()

        val diagnosticSummary = getSharedPreferences("app_self_diagnostic", MODE_PRIVATE)
            .getString("latest_summary", "尚未執行自檢")
        box.addView(card("全功能自檢", diagnosticSummary ?: "尚未執行自檢", Color.parseColor("#38BDF8")))
        box.addView(actionButton("查看自檢錯誤碼與接線結果") {
            showLatestDiagnosticReport()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48)).apply {
                topMargin = dp(4)
            }
        })
        box.addView(actionButton("重新執行全功能自檢") {
            runCatching {
                ContextCompat.startForegroundService(
                    this,
                    Intent(this, OverlayService::class.java)
                        .setAction(OverlayService.ACTION_RUN_SELF_DIAGNOSTIC)
                )
            }.onFailure { error ->
                Log.e("SelfDiagnostic", "Unable to start self-diagnostic service", error)
                Toast.makeText(this, "自檢啟動失敗：SD01", Toast.LENGTH_LONG).show()
            }
        }.apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48)).apply {
                topMargin = dp(4)
            }
        })

        box.addView(
            card(
                "專法資料設定",
                "時薪 ${cfg.minHourlyWage.toInt()}｜基本 ${cfg.basePerOrder.toInt()}｜夾疊倍率 ${cfg.stackedSecondOrderRate}｜紅綠門檻 ${cfg.kmGreenThreshold.toInt()}/km",
                Color.parseColor("#38BDF8")
            )
        )

        box.addView(actionButton("編輯專法參數（時薪／基本／18km）") {
            showEditLawConfigDialog()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48)).apply {
                topMargin = dp(4)
            }
        })

        val tirePressure = TirePressurePrefs.load(this)
        box.addView(card(
            "胎壓基準設定",
            "前輪 ${tirePressure.front} ${tirePressure.unit}｜後輪 ${tirePressure.rear} ${tirePressure.unit}\n${if (tirePressure.sensorBound) "已連接胎壓感測器，後續以感測器讀值為準" else "尚未接感測器；目前使用手動基準值"}",
            Color.parseColor("#22C55E")
        ))
        box.addView(actionButton("設定前後輪胎壓") {
            showEditTirePressureDialog()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48)).apply {
                topMargin = dp(4)
            }
        })

        val guidePath = backupManager.getRestoreGuidePath()
        val noticeLine = if (lastBackupNoticePath.isNotBlank()) "\n最近通知檔案：$lastBackupNoticePath" else ""
        box.addView(
            card(
                "備份與還原路徑指引",
                "備份目錄：$guidePath$noticeLine",
                Color.parseColor("#A855F7")
            )
        )

        val cloudFolderConfigured = CloudArchiveManager.getSavedFolderUri(this) != null
        box.addView(
            card(
                "季度完成訂單雲端歸檔",
                if (cloudFolderConfigured) {
                    "已設定 Google Drive 資料夾。每季開始時，會將上一季完成訂單資料與圖片上傳；雲端檔案驗證成功才刪除手機副本。"
                } else {
                    "尚未設定雲端資料夾。請先選擇 Google Drive 中的「外送助手歷史訂單」資料夾。未設定前，上一季資料會繼續留在手機，不會自動刪除。"
                },
                Color.parseColor("#22C55E")
            )
        )
        box.addView(actionButton("Google 帳號授權") {
            requestGoogleDriveAuthorization()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(50)).apply {
                topMargin = dp(4)
            }
        })

        val selectedBackupDays = AutoBackupScheduler.getIntervalDays(this)
        val autoBackupOptions = RadioGroup(this).apply {
            orientation = RadioGroup.HORIZONTAL
            setPadding(dp(8), dp(4), dp(8), dp(4))
            listOf(1, 7, 14).forEach { days ->
                addView(RadioButton(this@MainActivity).apply {
                    id = days
                    text = when (days) {
                        1 -> "1 天"
                        7 -> "7 天"
                        else -> "14 天（雙週）"
                    }
                    textSize = 14f
                    setTextColor(Color.WHITE)
                    isChecked = days == selectedBackupDays
                })
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(4); bottomMargin = dp(4) }
        }
        val autoBackupEnabled = AutoBackupScheduler.isEnabled(this)
        val currentBackupDays = AutoBackupScheduler.getIntervalDays(this)
        val backupDescription = when (currentBackupDays) {
            1 -> "每天自動備份一次"
            7 -> "每 7 天自動備份一次"
            else -> "依照 App 雙週計算日期，每次新週期開始當天自動備份一次"
        }
        box.addView(
            card(
                "定期自動備份",
                if (autoBackupEnabled) {
                    "目前已啟用：$backupDescription"
                } else {
                    "目前未啟用；選擇備份週期後按下方按鈕即可開始"
                },
                Color.parseColor("#22C55E")
            )
        )
        box.addView(autoBackupOptions)
        box.addView(actionButton("儲存間隔並啟用自動備份") {
            val days = autoBackupOptions.checkedRadioButtonId
            if (days !in listOf(1, 7, 14)) {
                Toast.makeText(this, "請選擇 1 天、7 天或 14 天", Toast.LENGTH_LONG).show()
            } else {
                AutoBackupScheduler.enable(this, days)
                val description = when (days) {
                    1 -> "每天"
                    7 -> "每 7 天"
                    else -> "每次雙週週期開始當天"
                }
                Toast.makeText(this, "已啟用：${description}自動備份", Toast.LENGTH_LONG).show()
                renderCurrentTab()
            }
        }.apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(50)).apply {
                topMargin = dp(4)
            }
        })
        box.addView(actionButton("關閉自動備份") {
            AutoBackupScheduler.disable(this)
            Toast.makeText(this, "已關閉定期自動備份", Toast.LENGTH_SHORT).show()
            renderCurrentTab()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(50)).apply {
                topMargin = dp(4)
            }
        })

        box.addView(actionButton("備份全部紀錄與原圖（ZIP）") {
            val res = backupManager.exportAllBackup(store)
            res.onSuccess { file ->
                lastBackupNoticePath = file.absolutePath
                Toast.makeText(this, "備份完成：${file.name}", Toast.LENGTH_LONG).show()
                AlertDialog.Builder(this)
                    .setTitle("手動備份完成")
                    .setMessage("本機完整備份已保存在原本的備份資料夾。是否另外上傳一份到 Google Drive？本機備份不會被移動或刪除。")
                    .setPositiveButton("上傳到 Google Drive") { _, _ -> uploadManualBackupToDrive(file) }
                    .setNegativeButton("只保留手機", null)
                    .show()
                renderCurrentTab()
            }.onFailure { err ->
                Toast.makeText(this, "備份失敗：${err.message}", Toast.LENGTH_LONG).show()
            }
        }.apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(50)).apply {
                topMargin = dp(8)
            }
        })

        box.addView(actionButton("選擇備份 ZIP 檔案還原") {
            restoreZipPickerLauncher.launch(
                arrayOf("application/zip", "application/x-zip-compressed", "application/octet-stream", "*/*")
            )
        }.apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(50)).apply {
                topMargin = dp(8)
            }
        })

        box.addView(actionButton("從 Google Drive 選取完整備份還原") {
            Toast.makeText(this, "請在檔案選擇畫面切換到 Google Drive，再選取外送助手完整備份 ZIP", Toast.LENGTH_LONG).show()
            restoreZipPickerLauncher.launch(
                arrayOf("application/zip", "application/x-zip-compressed", "application/octet-stream", "*/*")
            )
        }.apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(50)).apply {
                topMargin = dp(8)
            }
        })

        box.addView(actionButton("合併兩份備份後還原") {
            beginMergeBackupSelection()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(50)).apply {
                topMargin = dp(8)
            }
        })
        box.addView(labelText("先選較舊的備份（例如昨天），再選較新的備份（例如今天）；合併後只還原一次。", 12f, false, "#94A3B8"))

        return box
    }


    private fun beginMergeBackupSelection() {
        pendingMergeFirstZip?.delete()
        pendingMergeFirstZip = null
        mergeFirstBackupPickerLauncher.launch(
            arrayOf("application/zip", "application/x-zip-compressed", "application/octet-stream", "*/*")
        )
    }

    private fun handleFirstMergeBackupUri(uri: Uri) {
        try {
            pendingMergeFirstZip?.delete()
            pendingMergeFirstZip = copySelectedBackupToCache(uri, "merge_first_selected")
            Toast.makeText(this, "第一份備份已選取，請再選第二份（較新的）備份", Toast.LENGTH_LONG).show()
            mergeSecondBackupPickerLauncher.launch(
                arrayOf("application/zip", "application/x-zip-compressed", "application/octet-stream", "*/*")
            )
        } catch (err: Exception) {
            pendingMergeFirstZip?.delete()
            pendingMergeFirstZip = null
            Toast.makeText(this, "讀取第一份備份失敗：${err.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun copySelectedBackupToCache(uri: Uri, prefix: String): File {
        val selectedZip = File(cacheDir, "${prefix}_${System.currentTimeMillis()}.zip")
        try {
            val input = contentResolver.openInputStream(uri)
                ?: throw IllegalArgumentException("無法讀取選取的 ZIP 檔案")
            input.use { source ->
                selectedZip.outputStream().use { target -> source.copyTo(target) }
            }
            validateRestoreZip(selectedZip)
            return selectedZip
        } catch (err: Exception) {
            selectedZip.delete()
            throw err
        }
    }

    private fun uploadManualBackupToDrive(backupZip: File) {
        val folderUri = CloudArchiveManager.getSavedFolderUri(this)
        if (folderUri == null) {
            AlertDialog.Builder(this)
                .setTitle("尚未設定 Google Drive 資料夾")
                .setMessage("請先設定 Google Drive 資料夾，才能上傳手動備份。原本保存在手機的 ZIP 不受影響。")
                .setPositiveButton("設定 Google Drive") { _, _ -> requestGoogleDriveAuthorization() }
                .setNegativeButton("稍後", null)
                .show()
            return
        }

        Toast.makeText(this, "正在上傳完整手動備份…", Toast.LENGTH_SHORT).show()
        Thread {
            val result = CloudArchiveManager.uploadManualBackup(applicationContext, folderUri, backupZip)
            runOnUiThread {
                result.onSuccess { name ->
                    Toast.makeText(this, "Google Drive 上傳並驗證成功：$name\n手機備份仍完整保留", Toast.LENGTH_LONG).show()
                }.onFailure { error ->
                    Log.e("ManualCloudBackup", "Google Drive upload failed", error)
                    Toast.makeText(this, "雲端上傳失敗：${error.message}\n手機備份仍完整保留", Toast.LENGTH_LONG).show()
                }
            }
        }.start()
    }

    private fun restoreBackupFromUri(uri: Uri) {
        val selectedZip = File(cacheDir, "selected_backup_${System.currentTimeMillis()}.zip")
        try {
            val input = contentResolver.openInputStream(uri)
                ?: throw IllegalArgumentException("無法讀取選取的 ZIP 檔案")
            input.use { source ->
                selectedZip.outputStream().use { target -> source.copyTo(target) }
            }
            validateRestoreZip(selectedZip)
            restoreBackupFile(selectedZip)
        } catch (err: Exception) {
            Toast.makeText(this, "還原失敗：${err.message}", Toast.LENGTH_LONG).show()
        } finally {
            selectedZip.delete()
        }
    }

    private fun validateRestoreZip(zipFile: File) {
        var hasRestoreRecord = false
        val canonicalRoot = File(cacheDir, "restore_zip_validation").canonicalFile
        val rootPrefix = canonicalRoot.path + File.separator
        ZipInputStream(FileInputStream(zipFile)).use { zis ->
            var entry = zis.nextEntry
            while (entry != null) {
                val entryName = entry.name.replace('\\', '/')
                val segments = entryName.split('/')
                require(
                    !entryName.startsWith("/") &&
                        !Regex("^[A-Za-z]:").containsMatchIn(entryName) &&
                        segments.none { it == ".." }
                ) { "ZIP 含不安全路徑：${entry.name}" }

                val output = File(canonicalRoot, entryName).canonicalFile
                require(output.path == canonicalRoot.path || output.path.startsWith(rootPrefix)) {
                    "ZIP 含不安全路徑：${entry.name}"
                }
                if (!entry.isDirectory && entryName == "backup_data.json") {
                    hasRestoreRecord = true
                }

                val buffer = ByteArray(8192)
                while (zis.read(buffer) != -1) { }
                zis.closeEntry()
                entry = zis.nextEntry
            }
        }
        require(hasRestoreRecord) { "備份 ZIP 缺少 backup_data.json" }
    }

    private fun restoreBackupFile(zipFile: File) {
        backupManager.restoreFromZip(zipFile, store)
            .onSuccess { count ->
                notifyOverlayRefresh()
                Toast.makeText(this, "已還原 $count 筆紀錄", Toast.LENGTH_LONG).show()
                renderCurrentTab()
            }
            .onFailure { err ->
                Toast.makeText(this, "還原失敗：${err.message}", Toast.LENGTH_LONG).show()
            }
    }

    private fun showManualAddOrderDialog() {
        val container = column().apply { setPadding(dp(16), dp(8), dp(16), dp(8)) }
        val storeInput = EditText(this).apply { hint = "店家名稱（含 + 自動歸夾疊單）" }
        val fareInput = EditText(this).apply {
            hint = "訂單資費"
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
        }
        val kmInput = EditText(this).apply {
            hint = "公里數"
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
        }
        container.addView(storeInput)
        container.addView(fareInput)
        container.addView(kmInput)

        AlertDialog.Builder(this)
            .setTitle("手動補抓／新增訂單")
            .setView(container)
            .setPositiveButton("儲存") { _, _ ->
                val now = System.currentTimeMillis()
                val storeName = storeInput.text.toString().trim()
                val order = DeliveryOrder(
                    orderId = "ORD_$now",
                    groupId = "",
                    isStacked = storeName.contains("+"),
                    storeName = storeName,
                    fare = fareInput.text.toString().toDoubleOrNull() ?: 0.0,
                    distanceKm = kmInput.text.toString().toDoubleOrNull() ?: 0.0,
                    createdAtMs = now,
                )
                store.upsertOrder(order)
                notifyOverlayRefresh()
                renderCurrentTab()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun showEditTotalIncomeDialog() {
        val current = store.getCumulativeTotalIncome()
        val input = EditText(this).apply {
            hint = "輸入總收入，可輸入負數"
            inputType = InputType.TYPE_CLASS_NUMBER or
                InputType.TYPE_NUMBER_FLAG_SIGNED or
                InputType.TYPE_NUMBER_FLAG_DECIMAL
            setText(if (current % 1.0 == 0.0) current.toLong().toString() else current.toString())
            setSelection(text.length)
        }
        AlertDialog.Builder(this)
            .setTitle("手動修改總收入")
            .setMessage("輸入 UE 目前核對後的總收入數字，支援負數。儲存後後續訂單仍會繼續累計。")
            .setView(input)
            .setPositiveButton("儲存") { _, _ ->
                val amount = input.text.toString().trim().toDoubleOrNull()
                if (amount == null) {
                    Toast.makeText(this, "請輸入有效金額", Toast.LENGTH_SHORT).show()
                } else {
                    store.setCumulativeTotalIncome(amount)
                    renderCurrentTab()
                    Toast.makeText(this, "總收入已更新", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun showManualCashDialog(order: DeliveryOrder) {
        val input = EditText(this).apply {
            hint = "手動輸入收取現金（不走 OCR）"
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
            setText(if (order.cashCollected > 0.0) order.cashCollected.toInt().toString() else "")
        }
        AlertDialog.Builder(this)
            .setTitle("收取現金 - ${order.displayOrderId.ifBlank { order.orderId }}")
            .setView(input)
            .setPositiveButton("確認") { _, _ ->
                val cash = input.text.toString().toDoubleOrNull() ?: 0.0
                store.updateManualCash(order.orderId, cash)
                renderCurrentTab()
            }
            .setNegativeButton("取消", null)
            .show()
    }


    private fun showEditLawConfigDialog() {
        val current = store.getLawConfig()
        val container = column().apply { setPadding(dp(16), dp(8), dp(16), dp(8)) }

        val wageInput = EditText(this).apply {
            hint = "最低時薪（116 年起依公告自動切換）"
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
            setText(current.minHourlyWage.toInt().toString())
        }
        val baseInput = EditText(this).apply {
            hint = "單筆基本保障（116 年起依公告自動切換）"
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
            setText(current.basePerOrder.toString())
        }
        val isYear116Config = current.minHourlyWage >= 205.0 && current.basePerOrder >= 47.1
        if (isYear116Config) {
            wageInput.isEnabled = false
            baseInput.isEnabled = false
        }
        val stackInput = EditText(this).apply {
            hint = "夾疊單倍率（預設 0.7）"
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
            setText(current.stackedSecondOrderRate.toString())
        }
        val kmInput = EditText(this).apply {
            hint = "每公里綠燈門檻（預設 18）"
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
            setText(current.kmGreenThreshold.toInt().toString())
        }

        container.addView(wageInput)
        container.addView(baseInput)
        container.addView(stackInput)
        container.addView(kmInput)

        AlertDialog.Builder(this)
            .setTitle("修改專法計算參數")
            .setView(container)
            .setPositiveButton("儲存") { _, _ ->
                val updated = LawConfig(
                    minHourlyWage = wageInput.text.toString().toDoubleOrNull() ?: current.minHourlyWage,
                    basePerOrder = baseInput.text.toString().toDoubleOrNull() ?: current.basePerOrder,
                    stackedSecondOrderRate = stackInput.text.toString().toDoubleOrNull() ?: current.stackedSecondOrderRate,
                    kmGreenThreshold = kmInput.text.toString().toDoubleOrNull() ?: current.kmGreenThreshold
                )
                store.saveLawConfig(updated)
                notifyOverlayRefresh()
                renderCurrentTab()
                Toast.makeText(this, "專法參數已更新", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun showSettleBiweeklyDialog() {
        val now = System.currentTimeMillis()
        val anchorDate = java.time.LocalDate.of(2026, 11, 9)
        val today = java.time.LocalDate.now()
        val daysFromAnchor = java.time.temporal.ChronoUnit.DAYS.between(anchorDate, today)
        val cycleStartDate = anchorDate.plusDays(Math.floorDiv(daysFromAnchor, 14L) * 14L)
        val zone = java.time.ZoneId.systemDefault()
        val periodStartMs = cycleStartDate.atStartOfDay(zone).toInstant().toEpochMilli()
        val periodEndMs = cycleStartDate.plusDays(14).atStartOfDay(zone).toInstant().toEpochMilli()
        val allDone = store.getAllOrders().filter { it.isCompleted }
        val periodOrders = allDone.filter {
            val deliveredAt = it.deliveredAtMs.takeIf { value -> value > 0L } ?: it.createdAtMs
            deliveredAt >= periodStartMs && deliveredAt < periodEndMs
        }
        val config = store.getLawConfig()
        val appLawAmount = periodOrders.sumOf { order ->
            val groupCount = periodOrders.count {
                if (order.groupId.isBlank()) it.orderId == order.orderId else it.groupId == order.groupId
            }
            DiffEngine.calcOrderLawDiff(order, config, now, groupCount)
        }
        val totalFare = allDone.sumOf { it.fare }
        val labelInput = EditText(this).apply {
            hint = "期別名稱（例如：2026/12 上半月）"
            setText(SimpleDateFormat("yyyy/MM", Locale.TAIWAN).format(Date()) + " 雙週期")
        }
        val uePaidInput = EditText(this).apply {
            hint = "輸入 Uber Eats 實際給付金額"
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
        }
        val appAmountView = TextView(this).apply {
            text = "APP 應得金額：$" + appLawAmount.toInt()
            textSize = 15f
            setTextColor(Color.parseColor("#F8FAFC"))
            background = makeSlotDrawable()
            setPadding(dp(12), dp(12), dp(12), dp(12))
        }
        val compareView = TextView(this).apply {
            text = "金額誤差：請輸入 UE 實際給付金額"
            textSize = 15f
            setTextColor(Color.parseColor("#F59E0B"))
            background = makeSlotDrawable()
            setPadding(dp(12), dp(12), dp(12), dp(12))
        }
        uePaidInput.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                val ueAmount = s?.toString()?.toDoubleOrNull()
                if (ueAmount == null) {
                    compareView.text = "金額誤差：請輸入 UE 實際給付金額"
                    compareView.setTextColor(Color.parseColor("#F59E0B"))
                } else {
                    val difference = ueAmount - appLawAmount
                    compareView.text = when {
                        kotlin.math.abs(difference) < 0.5 -> "核對結果：帳目相符"
                        difference > 0 -> "核對結果：UE 多給 $" + difference.toInt()
                        else -> "核對結果：UE 少給 $" + kotlin.math.abs(difference).toInt()
                    }
                    compareView.setTextColor(
                        if (kotlin.math.abs(difference) < 0.5) Color.parseColor("#10B981")
                        else Color.parseColor("#F59E0B")
                    )
                }
            }
            override fun afterTextChanged(s: android.text.Editable?) {}
        })
        val container = column().apply {
            setPadding(dp(16), dp(8), dp(16), dp(8))
            addView(labelInput)
            addView(labelText("本期專法補貼核對", 14f, true, "#E2E8F0"))
            addView(appAmountView)
            addView(uePaidInput)
            addView(compareView)
        }

        AlertDialog.Builder(this)
            .setTitle("結算本期雙週專法")
            .setView(container)
            .setPositiveButton("確認結算") { _, _ ->
                val uePaidAmount = uePaidInput.text.toString().toDoubleOrNull()
                val period = BiweeklyPeriod(
                    periodId = "PER_$now",
                    label = labelInput.text.toString().trim().ifBlank { "雙週期_$now" },
                    startMs = periodStartMs,
                    endMs = periodEndMs,
                    orderCount = allDone.size,
                    totalFare = totalFare,
                    onlineHours = 0.0,
                    lawDiffAmount = appLawAmount,
                    isSettled = true,
                    uePaidAmount = uePaidAmount
                )
                store.upsertBiweeklyPeriod(period)
                renderCurrentTab()
                Toast.makeText(this, "已轉入已結算（自動保留最新 4 期）", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun column() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        layoutParams = ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        )
    }

    private fun card(title: String, subtitle: String, accentColor: Int): View =
        LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = makeCardDrawable()
            setPadding(dp(12), dp(10), dp(12), dp(10))
            val lp = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            lp.bottomMargin = dp(8)
            layoutParams = lp
            addView(TextView(this@MainActivity).apply {
                text = title
                textSize = 15f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(accentColor)
            })
            addView(TextView(this@MainActivity).apply {
                text = subtitle
                textSize = 13f
                setTextColor(Color.parseColor("#CBD5E1"))
                setPadding(0, dp(4), 0, 0)
            })
        }

    private fun labelText(text: String, sizeSp: Float, bold: Boolean, hex: String) = TextView(this).apply {
        this.text = text
        textSize = sizeSp
        if (bold) typeface = Typeface.DEFAULT_BOLD
        setTextColor(Color.parseColor(hex))
    }

    private fun actionButton(label: String, onClick: () -> Unit) = Button(this).apply {
        text = label
        gravity = Gravity.CENTER
        setPadding(dp(8), dp(10), dp(8), dp(10))
        minHeight = dp(48)
        textSize = 13f
        typeface = Typeface.DEFAULT_BOLD
        isAllCaps = false
        setTextColor(DashboardTheme.textPrimary)
        background = makeInactiveButtonDrawable(8)
        setOnClickListener { onClick() }
    }

    private fun panelBg(fillHex: String, strokeHex: String) = GradientDrawable().apply {
        cornerRadius = dp(10).toFloat()
        setColor(Color.parseColor(fillHex))
        setStroke(dp(1), Color.parseColor(strokeHex))
    }

    private fun makeScreenBgDrawable() = GradientDrawable(
        GradientDrawable.Orientation.TOP_BOTTOM,
        intArrayOf(DashboardTheme.bgTop, DashboardTheme.bgMid, DashboardTheme.bgBottom)
    )

    private fun makeCardDrawable() = GradientDrawable(
        GradientDrawable.Orientation.TOP_BOTTOM,
        intArrayOf(DashboardTheme.cardTop, DashboardTheme.cardBottom)
    ).apply {
        cornerRadius = dp(14).toFloat()
        setStroke(dp(1), DashboardTheme.cardStroke)
    }

    // 僅供主頁中間操作大底板使用：保留原卡片底色，只替換外框為冷藍燈光。
    private fun makeOperationPanelDrawable(): Drawable = object : Drawable() {
        private val fill = GradientDrawable(
            GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(DashboardTheme.cardTop, DashboardTheme.cardBottom)
        ).apply {
            cornerRadius = dp(14).toFloat()
        }
        private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = dp(5f).toFloat()
            color = Color.parseColor("#5538BDF8")
            maskFilter = BlurMaskFilter(dp(7f).toFloat(), BlurMaskFilter.Blur.NORMAL)
        }
        private val innerGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = dp(12f).toFloat()
            color = Color.parseColor("#4438BDF8")
            maskFilter = BlurMaskFilter(dp(9f).toFloat(), BlurMaskFilter.Blur.NORMAL)
        }
        private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = dp(1.2f).toFloat()
            color = Color.parseColor("#6638BDF8")
        }

        override fun draw(canvas: Canvas) {
            val rect = RectF(bounds).apply { inset(dp(4f).toFloat(), dp(4f).toFloat()) }
            val radius = dp(14f).toFloat()
            fill.setBounds(bounds)
            fill.draw(canvas)

            // 只把柔和藍光限制在底板內緣，向內暈開，不覆蓋中央操作內容。
            val innerRect = RectF(bounds).apply { inset(dp(2f).toFloat(), dp(2f).toFloat()) }
            val innerPath = Path().apply {
                addRoundRect(innerRect, radius, radius, Path.Direction.CW)
            }
            val saveCount = canvas.save()
            canvas.clipPath(innerPath)
            canvas.drawRoundRect(rect, radius, radius, innerGlowPaint)
            canvas.restoreToCount(saveCount)

            canvas.drawRoundRect(rect, radius, radius, glowPaint)
            canvas.drawRoundRect(rect, radius, radius, borderPaint)
        }

        override fun setAlpha(alpha: Int) {
            fill.alpha = alpha
            glowPaint.alpha = alpha
            borderPaint.alpha = alpha
        }

        override fun setColorFilter(colorFilter: ColorFilter?) {
            fill.colorFilter = colorFilter
            glowPaint.colorFilter = colorFilter
            borderPaint.colorFilter = colorFilter
        }

        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
    }

    // 主頁進行中訂單為空時使用：金色光束由左往右循環，並由上往下照進框內。
    // Drawable 作為 View 背景繪製，所有文字與子 View 都會自然顯示在光效上方。
    private inner class ActiveOrdersIdleLampDrawable : Drawable() {
        private val base = makeCardDrawable()
        private val beamWidth = dp(36f).toFloat()
        private val durationMs = 2400L
        private var startedAt = 0L
        private var running = false

        private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#55FBBF24")
            maskFilter = BlurMaskFilter(dp(10f).toFloat(), BlurMaskFilter.Blur.NORMAL)
        }
        private val beamPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val frame = object : Runnable {
            override fun run() {
                if (!running) return
                invalidateSelf()
                scheduleSelf(this, SystemClock.uptimeMillis() + 16L)
            }
        }

        fun start() {
            if (running) return
            running = true
            startedAt = SystemClock.uptimeMillis()
            scheduleSelf(frame, SystemClock.uptimeMillis() + 16L)
        }

        fun stop() {
            running = false
            unscheduleSelf(frame)
        }

        override fun draw(canvas: Canvas) {
            base.bounds = bounds
            base.draw(canvas)
            if (!running || bounds.width() <= 0 || bounds.height() <= 0) return

            val progress = ((SystemClock.uptimeMillis() - startedAt) % durationMs).toFloat() / durationMs
            val leftLimit = bounds.left + dp(5f).toFloat()
            val rightLimit = bounds.right - dp(5f).toFloat()
            val centerX = leftLimit + (rightLimit - leftLimit) * progress
            val top = bounds.top + dp(3f).toFloat()
            val bottom = bounds.bottom - dp(3f).toFloat()
            val beamRect = RectF(
                centerX - beamWidth / 2f,
                top,
                centerX + beamWidth / 2f,
                bottom
            )
            val clipRect = RectF(bounds).apply { inset(dp(2f).toFloat(), dp(2f).toFloat()) }
            val radius = dp(14f).toFloat()
            val save = canvas.save()
            canvas.clipPath(Path().apply {
                addRoundRect(clipRect, radius, radius, Path.Direction.CW)
            })

            // 光束沿頂部水平移動，亮度由上往下逐漸淡出；範圍限制在框內。
            canvas.drawRoundRect(
                RectF(beamRect).apply { inset(-dp(5f).toFloat(), 0f) },
                dp(7f).toFloat(),
                dp(7f).toFloat(),
                glowPaint
            )
            beamPaint.shader = LinearGradient(
                centerX, top, centerX, bottom,
                intArrayOf(
                    Color.parseColor("#99FDE68A"),
                    Color.parseColor("#55FBBF24"),
                    Color.parseColor("#18F59E0B"),
                    Color.TRANSPARENT
                ),
                floatArrayOf(0f, 0.28f, 0.72f, 1f),
                Shader.TileMode.CLAMP
            )
            canvas.drawRect(beamRect, beamPaint)
            beamPaint.shader = null
            canvas.restoreToCount(save)
        }

        override fun setAlpha(alpha: Int) {
            base.alpha = alpha
            glowPaint.alpha = alpha
            beamPaint.alpha = alpha
        }

        override fun setColorFilter(colorFilter: ColorFilter?) {
            base.colorFilter = colorFilter
            glowPaint.colorFilter = colorFilter
            beamPaint.colorFilter = colorFilter
        }

        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
    }

    // 統計區間選取時使用：燈條完整貼齊按鈕寬度，藍光垂直向下覆蓋整個按鈕框。
    private fun makeStatsLampButtonDrawable(): Drawable = object : Drawable() {
        private val base = makeInactiveButtonDrawable(8)
        private val beamPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val lampGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#CC38BDF8")
            strokeWidth = dp(5f).toFloat()
            strokeCap = Paint.Cap.BUTT
            maskFilter = BlurMaskFilter(dp(5f).toFloat(), BlurMaskFilter.Blur.NORMAL)
        }
        private val lampPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#FF8ADFFF")
            strokeWidth = dp(2f).toFloat()
            strokeCap = Paint.Cap.BUTT
        }

        override fun draw(canvas: Canvas) {
            val b = bounds
            base.bounds = b
            base.draw(canvas)

            val inset = dp(1f).toFloat()
            val clipRect = RectF(b).apply { inset(inset, inset) }
            val radius = dp(8f).toFloat()
            val save = canvas.save()
            canvas.clipPath(Path().apply {
                addRoundRect(clipRect, radius, radius, Path.Direction.CW)
            })

            // 整個按鈕寬度同步受光，光線保持垂直，不向左右收窄。
            beamPaint.shader = LinearGradient(
                b.left.toFloat(), b.top.toFloat(),
                b.left.toFloat(), b.bottom.toFloat(),
                intArrayOf(
                    Color.parseColor("#7738BDF8"),
                    Color.parseColor("#4438BDF8"),
                    Color.parseColor("#1038BDF8")
                ),
                floatArrayOf(0f, 0.55f, 1f),
                Shader.TileMode.CLAMP
            )
            canvas.drawRect(clipRect, beamPaint)

            // 燈條從按鈕左緣延伸到右緣，長度與按鈕本身一致。
            val lampY = b.top + dp(3f).toFloat()
            canvas.drawLine(b.left.toFloat(), lampY, b.right.toFloat(), lampY, lampGlowPaint)
            canvas.drawLine(b.left.toFloat(), lampY, b.right.toFloat(), lampY, lampPaint)
            canvas.restoreToCount(save)
        }

        override fun setAlpha(alpha: Int) {
            base.alpha = alpha
            beamPaint.alpha = alpha
            lampGlowPaint.alpha = alpha
            lampPaint.alpha = alpha
        }

        override fun setColorFilter(colorFilter: ColorFilter?) {
            base.colorFilter = colorFilter
            beamPaint.colorFilter = colorFilter
            lampGlowPaint.colorFilter = colorFilter
            lampPaint.colorFilter = colorFilter
        }

        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
    }

    private fun makeSlotDrawable() = GradientDrawable(
        GradientDrawable.Orientation.TOP_BOTTOM,
        intArrayOf(DashboardTheme.slotTop, DashboardTheme.slotBottom)
    ).apply {
        cornerRadius = dp(12).toFloat()
        setStroke(dp(1), DashboardTheme.slotStroke)
    }

    private fun makeActiveButtonDrawable(radiusDp: Int = 12) = GradientDrawable(
        GradientDrawable.Orientation.LEFT_RIGHT,
        intArrayOf(DashboardTheme.activeStart, DashboardTheme.activeMid, DashboardTheme.activeEnd)
    ).apply {
        cornerRadius = dp(radiusDp).toFloat()
        setStroke(dp(1), DashboardTheme.activeStroke)
    }

    private fun makeInactiveButtonDrawable(radiusDp: Int = 12) = GradientDrawable(
        GradientDrawable.Orientation.TOP_BOTTOM,
        intArrayOf(DashboardTheme.inactiveTop, DashboardTheme.inactiveBottom)
    ).apply {
        cornerRadius = dp(radiusDp).toFloat()
        setStroke(dp(1), DashboardTheme.inactiveStroke)
    }

    private fun makeDashedPreviewDrawable() = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = dp(14).toFloat()
        setColor(DashboardTheme.cardBottom)
        setStroke(
            dp(1).coerceAtLeast(2),
            DashboardTheme.dashedStroke,
            dp(6).toFloat(),
            dp(4).toFloat()
        )
    }

    private fun applyTabState(button: TextView, selected: Boolean) {
        button.background = if (selected) makeActiveButtonDrawable(12) else makeInactiveButtonDrawable(12)
        button.paint.shader = null
        button.setTextColor(if (selected) DashboardTheme.textPrimary else DashboardTheme.textMuted)
    }

    private fun homePanelBg(fillHex: String) =
        requireNotNull(ContextCompat.getDrawable(this, R.drawable.bg_home_card)).mutate()

    private fun homeGradientBg(radiusDp: Int) = makeActiveButtonDrawable()

    private fun homeOutlineBg(radiusDp: Int) = makeInactiveButtonDrawable()

    private fun homeDashedPreviewBg() = makeDashedPreviewDrawable()

    private fun todayKey(): String =
        SimpleDateFormat("yyyy-MM-dd", Locale.TAIWAN).format(Date(System.currentTimeMillis() - 4L * 60L * 60L * 1000L))

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()
    private fun dp(value: Float): Int = (value * resources.displayMetrics.density).toInt()
}

private class MainActionCapsuleLineDrawable(
    private val lineColor: Int,
    density: Float,
    private val beamColors: IntArray? = null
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

        val colors = beamColors ?: intArrayOf(lineColor, lineColor, lineColor)
        beamPaint.shader = android.graphics.LinearGradient(
            rect.centerX(), rect.top, rect.centerX(), rect.bottom,
            intArrayOf(
                android.graphics.Color.argb(
                    150, android.graphics.Color.red(colors[1]),
                    android.graphics.Color.green(colors[1]), android.graphics.Color.blue(colors[1])
                ),
                android.graphics.Color.argb(
                    90, android.graphics.Color.red(colors[0]),
                    android.graphics.Color.green(colors[0]), android.graphics.Color.blue(colors[0])
                ),
                android.graphics.Color.argb(
                    0, android.graphics.Color.red(colors[2]),
                    android.graphics.Color.green(colors[2]), android.graphics.Color.blue(colors[2])
                )
            ),
            floatArrayOf(0f, 0.58f, 1f),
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
