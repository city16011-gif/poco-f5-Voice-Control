package com.city16011.deliverytracker

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * 將上一個完整日曆季度的完成訂單及專屬圖片打包上傳至使用者指定的 Google Drive 資料夾。
 * 本類別只負責產生及驗證雲端 ZIP；本地訂單必須在呼叫端確認成功後才可刪除。
 */
object CloudArchiveManager {
    private const val PREFS = "cloud_archive_settings"
    private const val KEY_TREE_URI = "google_drive_tree_uri"

    fun getSavedFolderUri(context: Context): Uri? =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_TREE_URI, null)
            ?.let { runCatching { Uri.parse(it) }.getOrNull() }

    fun saveFolderUri(context: Context, uri: Uri) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_TREE_URI, uri.toString())
            .apply()
    }

    /** 主執行緒呼叫；避免前景檢查與每日鬧鐘同時上傳同一批資料。 */
    fun tryBeginArchive(context: Context): Boolean {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        val previousStart = prefs.getLong("archive_started_at_ms", 0L)
        if (previousStart > 0L && now - previousStart < 6L * 60L * 60L * 1000L) return false
        return prefs.edit().putLong("archive_started_at_ms", now).commit()
    }

    fun finishArchive(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .remove("archive_started_at_ms")
            .apply()
    }

    /** 上傳完整手動備份 ZIP；只新增雲端副本，不修改或刪除本機備份。 */
    fun uploadManualBackup(
        context: Context,
        folderTreeUri: Uri,
        backupZip: File
    ): Result<String> = runCatching {
        require(backupZip.isFile) { "找不到本機手動備份 ZIP" }
        val treeDocumentId = DocumentsContract.getTreeDocumentId(folderTreeUri)
        val parentDocumentUri = DocumentsContract.buildDocumentUriUsingTree(
            folderTreeUri,
            treeDocumentId
        )
        var remoteUri: Uri? = null
        try {
            val createdUri = DocumentsContract.createDocument(
                context.contentResolver,
                parentDocumentUri,
                "application/zip",
                backupZip.name
            ) ?: throw IllegalStateException("Google Drive 無法建立手動備份檔")
            remoteUri = createdUri

            val localDigest = sha256(backupZip.inputStream())
            context.contentResolver.openOutputStream(createdUri, "w")?.use { output ->
                backupZip.inputStream().use { input -> input.copyTo(output) }
                output.flush()
            } ?: throw IllegalStateException("無法寫入 Google Drive 手動備份檔")

            val remoteDigest = context.contentResolver.openInputStream(createdUri)?.use { sha256(it) }
                ?: throw IllegalStateException("無法重新讀取雲端備份，手機原始備份仍保留")
            check(localDigest.contentEquals(remoteDigest)) {
                "雲端備份驗證不一致，手機原始備份仍保留"
            }
            backupZip.name
        } catch (error: Exception) {
            remoteUri?.let { runCatching { DocumentsContract.deleteDocument(context.contentResolver, it) } }
            throw error
        }
    }

    fun uploadExpiredOrders(
        context: Context,
        folderTreeUri: Uri,
        orders: List<DeliveryOrder>
    ): Result<String> = runCatching {
        require(orders.isNotEmpty()) { "沒有需要歸檔的上一季度完成訂單" }
        require(orders.all { it.isCompleted && !it.isCancelled }) { "待搬移資料包含非完成訂單，已停止上傳" }

        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.TAIWAN).format(Date())
        val zipFile = File(context.cacheDir, "completed_orders_archive_$stamp.zip")
        var remoteUri: Uri? = null
        try {
            createArchiveZip(zipFile, orders)

            val treeDocumentId = DocumentsContract.getTreeDocumentId(folderTreeUri)
            val parentDocumentUri = DocumentsContract.buildDocumentUriUsingTree(
                folderTreeUri,
                treeDocumentId
            )
            val createdUri = DocumentsContract.createDocument(
                context.contentResolver,
                parentDocumentUri,
                "application/zip",
                "外送助手_季度完成單_$stamp.zip"
            ) ?: throw IllegalStateException("Google Drive 無法建立雲端檔案")
            remoteUri = createdUri

            val localDigest = sha256(zipFile.inputStream())
            context.contentResolver.openOutputStream(createdUri, "w")?.use { output ->
                zipFile.inputStream().use { input -> input.copyTo(output) }
            } ?: throw IllegalStateException("無法寫入 Google Drive 檔案")

            val remoteDigest = context.contentResolver.openInputStream(createdUri)?.use { sha256(it) }
                ?: throw IllegalStateException("無法重新讀取雲端檔案，為安全起見不刪除手機資料")
            if (!localDigest.contentEquals(remoteDigest)) {
                throw IllegalStateException("雲端檔案驗證不一致，手機資料保留不刪除")
            }

            "外送助手_季度完成單_$stamp.zip"
        } catch (error: Exception) {
            remoteUri?.let { runCatching { DocumentsContract.deleteDocument(context.contentResolver, it) } }
            throw error
        } finally {
            zipFile.delete()
        }
    }

    private fun createArchiveZip(zipFile: File, orders: List<DeliveryOrder>) {
        val images = ArrayList<Pair<File, String>>()
        val ordersJson = JSONArray()

        orders.forEachIndexed { index, order ->
            var relativeImagePath = ""
            if (order.screenshotPath.isNotBlank()) {
                val imageFile = File(order.screenshotPath)
                require(imageFile.isFile) {
                    "完成單 ${order.displayOrderId.ifBlank { order.orderId }} 的專屬圖片不存在，停止歸檔並保留手機資料"
                }
                val safeId = order.orderId.replace(Regex("[^A-Za-z0-9._-]"), "_")
                val extension = imageFile.extension.takeIf { it.isNotBlank() } ?: "img"
                val imageName = "images/${index}_${safeId}.$extension"
                images.add(imageFile to imageName)
                relativeImagePath = imageName
            }

            ordersJson.put(JSONObject().apply {
                put("orderId", order.orderId)
                put("groupId", order.groupId)
                put("isStacked", order.isStacked)
                put("storeName", order.storeName)
                put("fare", order.fare)
                put("distanceKm", order.distanceKm)
                order.ocrMinutes?.let { put("ocrMinutes", it) }
                order.bonusAmount?.let { put("bonusAmount", it) }
                order.lawDiffAmount?.let { put("lawDiffAmount", it) }
                put("cashCollected", order.cashCollected)
                put("hasCashPayment", order.hasCashPayment)
                put("displayOrderId", order.displayOrderId)
                put("timerStartedAtMs", order.timerStartedAtMs)
                put("screenshotRelPath", relativeImagePath)
                put("createdAtMs", order.createdAtMs)
                put("pickedUpAtMs", order.pickedUpAtMs)
                put("deliveredAtMs", order.deliveredAtMs)
                put("isCompleted", order.isCompleted)
                put("isCancelled", order.isCancelled)
            })
        }

        val payload = JSONObject().apply {
            put("archiveVersion", 1)
            put("exportedAtMs", System.currentTimeMillis())
            put("archiveType", "quarterly")
            put("orders", ordersJson)
        }

        ZipOutputStream(zipFile.outputStream().buffered()).use { zip ->
            zip.putNextEntry(ZipEntry("archive_data.json"))
            zip.write(payload.toString().toByteArray(Charsets.UTF_8))
            zip.closeEntry()

            images.forEach { (source, entryName) ->
                zip.putNextEntry(ZipEntry(entryName))
                source.inputStream().buffered().use { it.copyTo(zip) }
                zip.closeEntry()
            }
        }
    }

    private fun sha256(input: InputStream): ByteArray {
        val digest = MessageDigest.getInstance("SHA-256")
        input.buffered().use { stream ->
            val buffer = ByteArray(16 * 1024)
            while (true) {
                val count = stream.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        return digest.digest()
    }
}
