package com.andy.moneytracker

import android.content.Context
import android.content.Intent
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import com.andy.moneytracker.data.Transaction
import com.andy.moneytracker.util.ClosingPeriod
import com.andy.moneytracker.util.ParserUtil
import com.google.android.gms.auth.GoogleAuthUtil
import com.google.android.gms.auth.UserRecoverableAuthException
import com.google.android.gms.auth.api.signin.GoogleSignIn
import com.google.android.gms.auth.api.signin.GoogleSignInAccount
import com.google.android.gms.auth.api.signin.GoogleSignInClient
import com.google.android.gms.auth.api.signin.GoogleSignInOptions
import com.google.android.gms.common.api.Scope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.time.Instant
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.TimeUnit

data class SnapshotTx(
    val id: Long = 0L,
    val type: String,
    val amount: Long,
    val timestamp: Long,
    val content: String,
    val counterpartyName: String,
    val counterpartyAccount: String
)

data class DriveSnapshot(
    val schemaVersion: Int,
    val updatedAt: Long,
    val deviceId: String = "",
    val initialBalance: Long,
    val closingPeriods: List<ClosingPeriod>,
    val transactions: List<SnapshotTx>
)

data class DriveConflictInfo(
    val reason: String,
    val remoteTxCount: Int,
    val localTxCount: Int,
    val remoteUpdatedAt: Long,
    val remoteDeviceId: String
)

data class DriveResult(
    val success: Boolean,
    val message: String,
    val snapshot: DriveSnapshot? = null,
    val updated: Boolean = false,
    val cacheCleared: Boolean = false,
    val isTransient: Boolean = false,
    val isAuthRequired: Boolean = false,
    val isConflict: Boolean = false,
    val conflictInfo: DriveConflictInfo? = null,
    val recoverableIntent: Intent? = null
)

object DriveSyncManager {
    private const val PREFS = "bank_prefs"
    private const val KEY_ROLE = "sync_role"
    private const val KEY_LEGACY_NAS_ROLE = "nas_role"
    private const val KEY_AUTO_SYNC = "auto_sync_enabled"
    private const val KEY_LOCAL_REV = "local_rev"
    private const val KEY_SYNCED_REV = "synced_rev"
    private const val KEY_LAST_SYNC_AT = "last_sync_at"
    private const val KEY_VIEWER_LAST_SYNC_AT = "viewer_last_sync_at"
    private const val KEY_VIEWER_ACCOUNT_EMAIL = "viewer_account_email"
    private const val KEY_SAVED_REMOTE_MOD_MS = "saved_remote_mod_ms"
    private const val KEY_LAST_PUSHED_REMOTE_MOD_MS = "last_pushed_remote_mod_ms"
    private const val KEY_DEVICE_ID = "sync_device_id"
    private const val KEY_FILENAME = "drive_filename"
    private const val KEY_FILE_ID = "drive_file_id"
    private const val KEY_VIEWER_CACHE = "viewer_snapshot_cache"

    private const val KEY_PENDING_CONFLICT_REASON = "pending_conflict_reason"
    private const val KEY_PENDING_CONFLICT_REMOTE_COUNT = "pending_conflict_remote_count"
    private const val KEY_PENDING_CONFLICT_LOCAL_COUNT = "pending_conflict_local_count"
    private const val KEY_PENDING_CONFLICT_REMOTE_UPDATED_AT = "pending_conflict_remote_updated_at"
    private const val KEY_PENDING_CONFLICT_REMOTE_DEVICE = "pending_conflict_remote_device"

    private const val UNIQUE_WORK_NAME = "drive_auto_sync"
    private const val CONNECT_TIMEOUT_MS = 10_000
    private const val READ_TIMEOUT_MS = 10_000
    private const val DRIVE_FILES_API = "https://www.googleapis.com/drive/v3/files"
    private const val DRIVE_UPLOAD_API = "https://www.googleapis.com/upload/drive/v3/files"

    const val SNAPSHOT_SCHEMA_VERSION = 2
    const val DRIVE_APPDATA_SCOPE = "https://www.googleapis.com/auth/drive.appdata"
    const val ROLE_OUT = "out"
    const val ROLE_IN = "in"
    const val ROLE_UNSET = ""
    const val DEFAULT_FILENAME = "chitieu_snapshot.json"

    private val syncMutex = Mutex()

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun getDeviceId(context: Context): String {
        val p = prefs(context)
        val existing = p.getString(KEY_DEVICE_ID, null)
        if (!existing.isNullOrBlank()) return existing
        val created = UUID.randomUUID().toString()
        p.edit().putString(KEY_DEVICE_ID, created).apply()
        return created
    }

    fun getRole(context: Context): String {
        val p = prefs(context)
        if (!p.contains(KEY_ROLE) && p.contains(KEY_LEGACY_NAS_ROLE)) {
            val legacy = p.getString(KEY_LEGACY_NAS_ROLE, null)
            val migrated = when (legacy) {
                ROLE_IN -> ROLE_IN
                ROLE_OUT -> ROLE_OUT
                else -> ROLE_UNSET
            }
            if (migrated.isNotEmpty()) {
                p.edit().putString(KEY_ROLE, migrated).apply()
            }
            return migrated
        }
        return when (p.getString(KEY_ROLE, ROLE_UNSET)) {
            ROLE_IN -> ROLE_IN
            ROLE_OUT -> ROLE_OUT
            else -> ROLE_UNSET
        }
    }

    fun setRole(context: Context, role: String): Boolean {
        if (role != ROLE_OUT && role != ROLE_IN) return false
        prefs(context).edit().putString(KEY_ROLE, role).apply()
        return true
    }

    fun isAutoSyncEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_AUTO_SYNC, true)

    fun setAutoSyncEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_AUTO_SYNC, enabled).apply()
    }

    fun getLocalRev(context: Context): Long =
        prefs(context).getLong(KEY_LOCAL_REV, 0L)

    fun getSyncedRev(context: Context): Long =
        prefs(context).getLong(KEY_SYNCED_REV, 0L)

    private fun incrementLocalRev(context: Context): Long {
        val p = prefs(context)
        val next = p.getLong(KEY_LOCAL_REV, 0L) + 1L
        p.edit().putLong(KEY_LOCAL_REV, next).apply()
        return next
    }

    private fun setSyncedRev(context: Context, rev: Long) {
        val p = prefs(context)
        val current = p.getLong(KEY_SYNCED_REV, 0L)
        if (rev > current) {
            p.edit().putLong(KEY_SYNCED_REV, rev).apply()
        }
    }

    fun isDirty(context: Context): Boolean =
        getLocalRev(context) > getSyncedRev(context)

    fun getLastSyncAt(context: Context): Long =
        prefs(context).getLong(KEY_LAST_SYNC_AT, 0L)

    private fun setLastSyncAt(context: Context, timestamp: Long) {
        prefs(context).edit().putLong(KEY_LAST_SYNC_AT, timestamp).apply()
    }

    fun getViewerLastSyncAt(context: Context): Long =
        prefs(context).getLong(KEY_VIEWER_LAST_SYNC_AT, 0L)

    fun getFilename(context: Context): String =
        prefs(context).getString(KEY_FILENAME, DEFAULT_FILENAME)?.trim().takeUnless { it.isNullOrBlank() } ?: DEFAULT_FILENAME

    fun setFilename(context: Context, filename: String) {
        val clean = filename.trim().ifBlank { DEFAULT_FILENAME }
        val current = getFilename(context)
        val editor = prefs(context).edit().putString(KEY_FILENAME, clean)
        if (clean != current) {
            editor.remove(KEY_FILE_ID)
                .remove(KEY_LAST_PUSHED_REMOTE_MOD_MS)
                .remove(KEY_SAVED_REMOTE_MOD_MS)
        }
        editor.apply()
    }

    fun getFileId(context: Context): String? =
        prefs(context).getString(KEY_FILE_ID, null)?.takeIf { it.isNotBlank() }

    private fun setFileId(context: Context, fileId: String?) {
        val editor = prefs(context).edit()
        if (fileId.isNullOrBlank()) editor.remove(KEY_FILE_ID) else editor.putString(KEY_FILE_ID, fileId)
        editor.apply()
    }

    fun getCachedSnapshot(context: Context): DriveSnapshot? {
        val raw = prefs(context).getString(KEY_VIEWER_CACHE, null) ?: return null
        return runCatching { parseSnapshot(raw) }.getOrNull()
    }

    private fun clearViewerCache(context: Context) {
        prefs(context).edit()
            .remove(KEY_VIEWER_CACHE)
            .remove(KEY_SAVED_REMOTE_MOD_MS)
            .remove(KEY_FILE_ID)
            .remove(KEY_VIEWER_LAST_SYNC_AT)
            .remove(KEY_VIEWER_ACCOUNT_EMAIL)
            .apply()
    }

    private fun savePendingConflict(context: Context, info: DriveConflictInfo) {
        prefs(context).edit()
            .putString(KEY_PENDING_CONFLICT_REASON, info.reason)
            .putInt(KEY_PENDING_CONFLICT_REMOTE_COUNT, info.remoteTxCount)
            .putInt(KEY_PENDING_CONFLICT_LOCAL_COUNT, info.localTxCount)
            .putLong(KEY_PENDING_CONFLICT_REMOTE_UPDATED_AT, info.remoteUpdatedAt)
            .putString(KEY_PENDING_CONFLICT_REMOTE_DEVICE, info.remoteDeviceId)
            .apply()
    }

    fun clearPendingConflict(context: Context) {
        prefs(context).edit()
            .remove(KEY_PENDING_CONFLICT_REASON)
            .remove(KEY_PENDING_CONFLICT_REMOTE_COUNT)
            .remove(KEY_PENDING_CONFLICT_LOCAL_COUNT)
            .remove(KEY_PENDING_CONFLICT_REMOTE_UPDATED_AT)
            .remove(KEY_PENDING_CONFLICT_REMOTE_DEVICE)
            .apply()
    }

    fun getPendingConflict(context: Context): DriveConflictInfo? {
        val p = prefs(context)
        val reason = p.getString(KEY_PENDING_CONFLICT_REASON, null) ?: return null
        return DriveConflictInfo(
            reason = reason,
            remoteTxCount = p.getInt(KEY_PENDING_CONFLICT_REMOTE_COUNT, -1),
            localTxCount = p.getInt(KEY_PENDING_CONFLICT_LOCAL_COUNT, 0),
            remoteUpdatedAt = p.getLong(KEY_PENDING_CONFLICT_REMOTE_UPDATED_AT, 0L),
            remoteDeviceId = p.getString(KEY_PENDING_CONFLICT_REMOTE_DEVICE, "") ?: ""
        )
    }

    fun getSignInClient(context: Context): GoogleSignInClient {
        val gso = GoogleSignInOptions.Builder(GoogleSignInOptions.DEFAULT_SIGN_IN)
            .requestEmail()
            .requestScopes(Scope(DRIVE_APPDATA_SCOPE))
            .build()
        return GoogleSignIn.getClient(context, gso)
    }

    fun getSignedInAccount(context: Context): GoogleSignInAccount? =
        GoogleSignIn.getLastSignedInAccount(context)

    fun cancelScheduledSync(context: Context) {
        WorkManager.getInstance(context).cancelUniqueWork(UNIQUE_WORK_NAME)
    }

    fun scheduleSyncIfNeeded(context: Context) {
        if (getRole(context) != ROLE_OUT) return
        if (!isAutoSyncEnabled(context)) return
        if (!isDirty(context)) return

        val constraints = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .build()

        val req = OneTimeWorkRequestBuilder<DriveSyncWorker>()
            .setInitialDelay(4, TimeUnit.SECONDS)
            .setConstraints(constraints)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 15, TimeUnit.SECONDS)
            .build()

        WorkManager.getInstance(context).enqueueUniqueWork(
            UNIQUE_WORK_NAME,
            ExistingWorkPolicy.REPLACE,
            req
        )
    }

    fun markDirtyAndScheduleSync(context: Context) {
        val role = getRole(context)
        if (role == ROLE_IN) return
        incrementLocalRev(context)
        if (role != ROLE_OUT) return
        scheduleSyncIfNeeded(context)
    }

    private fun acquireToken(context: Context): Pair<String?, DriveResult?> {
        val account = getSignedInAccount(context)
            ?: return null to DriveResult(
                success = false,
                message = "Chưa đăng nhập tài khoản Google.",
                isAuthRequired = true
            )
        val androidAccount = account.account
            ?: return null to DriveResult(
                success = false,
                message = "Không đọc được tài khoản Google. Hãy đăng nhập lại.",
                isAuthRequired = true
            )
        return try {
            val token = GoogleAuthUtil.getToken(context, androidAccount, "oauth2:$DRIVE_APPDATA_SCOPE")
            token to null
        } catch (e: UserRecoverableAuthException) {
            null to DriveResult(
                success = false,
                message = "Cần cấp lại quyền truy cập Google Drive.",
                isAuthRequired = true,
                recoverableIntent = e.intent
            )
        } catch (e: IOException) {
            null to DriveResult(
                success = false,
                message = "Lỗi mạng khi lấy token Google: ${e.message}",
                isTransient = true
            )
        } catch (e: Exception) {
            null to DriveResult(
                success = false,
                message = "Lỗi xác thực Google: ${e.message}",
                isAuthRequired = true
            )
        }
    }

    private fun clearTokenSafe(context: Context, token: String) {
        try {
            GoogleAuthUtil.clearToken(context, token)
        } catch (_: Exception) {}
    }

    private data class HttpResponse(val code: Int, val body: String)

    private fun httpRequest(
        urlStr: String,
        method: String,
        token: String,
        contentType: String? = null,
        bodyBytes: ByteArray? = null
    ): HttpResponse {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            setRequestProperty("Authorization", "Bearer $token")
            if (contentType != null) {
                setRequestProperty("Content-Type", contentType)
            }
            if (bodyBytes != null) {
                doOutput = true
                setFixedLengthStreamingMode(bodyBytes.size)
            }
        }
        try {
            if (bodyBytes != null) {
                conn.outputStream.use { it.write(bodyBytes) }
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
            return HttpResponse(code, body)
        } finally {
            conn.disconnect()
        }
    }

    private suspend fun withAuthRetry(
        context: Context,
        block: (token: String) -> Pair<HttpResponse, DriveResult?>
    ): Pair<HttpResponse?, DriveResult?> = withContext(Dispatchers.IO) {
        val (token1, err1) = acquireToken(context)
        if (token1 == null) return@withContext null to err1

        try {
            val (resp1, early1) = block(token1)
            if (early1 != null) return@withContext resp1 to early1
            if (resp1.code != 401) return@withContext resp1 to null

            clearTokenSafe(context, token1)
            val (token2, err2) = acquireToken(context)
            if (token2 == null) return@withContext null to err2
            val (resp2, early2) = block(token2)
            resp2 to early2
        } catch (e: IOException) {
            null to DriveResult(
                success = false,
                message = "Không kết nối được Google Drive: ${e.message}",
                isTransient = true
            )
        } catch (e: Exception) {
            null to DriveResult(
                success = false,
                message = "Lỗi Google Drive: ${e.message}"
            )
        }
    }

    private data class RemoteFileInfo(val id: String, val modifiedTimeMs: Long)

    private fun parseModifiedTimeMs(modStr: String): Long =
        if (modStr.isNotBlank()) runCatching { Instant.parse(modStr).toEpochMilli() }.getOrDefault(0L) else 0L

    private fun findFileByName(token: String, filename: String): Pair<RemoteFileInfo?, HttpResponse> {
        val escapedName = filename.replace("'", "\\'")
        val query = URLEncoder.encode("name = '$escapedName' and trashed = false", "UTF-8")
        val url = "$DRIVE_FILES_API?spaces=appDataFolder&q=$query&orderBy=modifiedTime%20desc&fields=files(id,name,modifiedTime)&pageSize=1"
        val resp = httpRequest(url, "GET", token)
        if (resp.code !in 200..299) return null to resp
        val json = JSONObject(resp.body)
        val files = json.optJSONArray("files") ?: return null to resp
        if (files.length() == 0) return null to resp
        val f = files.getJSONObject(0)
        val id = f.optString("id", "")
        val modMs = parseModifiedTimeMs(f.optString("modifiedTime", ""))
        return if (id.isNotBlank()) RemoteFileInfo(id, modMs) to resp else null to resp
    }

    private fun isTransientHttp(code: Int, body: String = ""): Boolean {
        if (code == 429 || code in 500..599) return true
        if (code == 403 && body.isNotBlank()) {
            return body.contains("rateLimitExceeded", ignoreCase = true) ||
                body.contains("userRateLimitExceeded", ignoreCase = true)
        }
        return false
    }

    private fun saveRemoteBackup(context: Context, rawJson: String) {
        runCatching {
            val dir = File(context.filesDir, "drive_backups").apply { mkdirs() }
            val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.getDefault()).format(Date())
            File(dir, "backup_$stamp.json").writeText(rawJson, Charsets.UTF_8)
        }
    }

    private fun buildSnapshotJson(
        deviceId: String,
        initialBalance: Long,
        periods: List<ClosingPeriod>,
        transactions: List<Transaction>,
        updatedAt: Long
    ): String {
        val root = JSONObject()
        root.put("schemaVersion", SNAPSHOT_SCHEMA_VERSION)
        root.put("updatedAt", updatedAt)
        root.put("deviceId", deviceId)
        root.put("initialBalance", initialBalance)

        val periodsArr = JSONArray()
        periods.forEach { p ->
            val obj = JSONObject()
            obj.put("id", p.id)
            obj.put("name", p.name)
            obj.put("totalIn", p.totalIn)
            obj.put("totalOut", p.totalOut)
            obj.put("initialBalance", p.initialBalance)
            obj.put("remainingBalance", p.remainingBalance)
            obj.put("closedAt", p.closedAt)
            val txIdsArr = JSONArray()
            p.txIds.forEach { txIdsArr.put(it) }
            obj.put("txIds", txIdsArr)
            periodsArr.put(obj)
        }
        root.put("closingPeriods", periodsArr)

        val txArr = JSONArray()
        transactions.forEach { tx ->
            val dateStr = SimpleDateFormat("dd/MM/yyyy", Locale.getDefault()).format(Date(tx.timestamp))
            val partner = ParserUtil.extractCounterparty(tx.rawContent, tx.type, tx.timestamp, tx.accountLast4)
            val obj = JSONObject()
            obj.put("id", tx.id)
            obj.put("type", tx.type)
            obj.put("amount", tx.amount)
            obj.put("timestamp", tx.timestamp)
            obj.put("content", tx.rawContent)
            obj.put("counterpartyName", partner.name)
            obj.put("counterpartyAccount", partner.account)
            obj.put("dateStr", dateStr)
            obj.put("imagePath", JSONObject.NULL)
            txArr.put(obj)
        }
        root.put("transactions", txArr)
        return root.toString()
    }

    private fun parseSnapshot(raw: String): DriveSnapshot {
        val root = JSONObject(raw)
        val schemaVersion = root.optInt("schemaVersion", 1)
        val updatedAt = root.optLong("updatedAt", 0L)
        val deviceId = root.optString("deviceId", "")
        val initialBalance = root.optLong("initialBalance", 0L)

        val periods = mutableListOf<ClosingPeriod>()
        val periodsArr = root.optJSONArray("closingPeriods")
        if (periodsArr != null) {
            for (i in 0 until periodsArr.length()) {
                val obj = periodsArr.optJSONObject(i) ?: continue
                val txIds = mutableListOf<Long>()
                val idsArr = obj.optJSONArray("txIds")
                if (idsArr != null) {
                    for (j in 0 until idsArr.length()) {
                        txIds.add(idsArr.optLong(j, 0L))
                    }
                }
                periods.add(
                    ClosingPeriod(
                        id = obj.optString("id", ""),
                        name = obj.optString("name", ""),
                        totalIn = obj.optLong("totalIn", 0L),
                        totalOut = obj.optLong("totalOut", 0L),
                        initialBalance = obj.optLong("initialBalance", 0L),
                        remainingBalance = obj.optLong("remainingBalance", 0L),
                        closedAt = obj.optLong("closedAt", 0L),
                        txIds = txIds
                    )
                )
            }
        }

        val transactions = mutableListOf<SnapshotTx>()
        val txArr = root.optJSONArray("transactions")
        if (txArr != null) {
            for (i in 0 until txArr.length()) {
                val obj = txArr.optJSONObject(i) ?: continue
                transactions.add(
                    SnapshotTx(
                        id = obj.optLong("id", 0L),
                        type = obj.optString("type", "OUT"),
                        amount = obj.optLong("amount", 0L),
                        timestamp = obj.optLong("timestamp", 0L),
                        content = obj.optString("content", ""),
                        counterpartyName = obj.optString("counterpartyName", "Không rõ"),
                        counterpartyAccount = obj.optString("counterpartyAccount", "Không rõ")
                    )
                )
            }
        }

        return DriveSnapshot(
            schemaVersion = schemaVersion,
            updatedAt = updatedAt,
            deviceId = deviceId,
            initialBalance = initialBalance,
            closingPeriods = periods,
            transactions = transactions
        )
    }

    suspend fun checkConnection(context: Context): DriveResult {
        val (resp, err) = withAuthRetry(context) { token ->
            val r = httpRequest("$DRIVE_FILES_API?spaces=appDataFolder&fields=files(id,name)&pageSize=1", "GET", token)
            r to null
        }
        if (err != null) return err
        val code = resp?.code ?: 0
        val body = resp?.body ?: ""
        return if (code in 200..299) {
            DriveResult(true, "Kết nối Google Drive (appDataFolder) thành công!")
        } else {
            DriveResult(false, "Lỗi Drive HTTP $code: ${body.take(120)}", isTransient = isTransientHttp(code, body))
        }
    }

    suspend fun uploadSnapshot(
        context: Context,
        initialBalance: Long,
        periods: List<ClosingPeriod>,
        transactions: List<Transaction>,
        capturedRev: Long = getLocalRev(context),
        forceOverwrite: Boolean = false
    ): DriveResult = syncMutex.withLock {
        if (getRole(context) != ROLE_OUT) {
            return@withLock DriveResult(false, "Chỉ thiết bị vai trò \"out\" mới được phép đẩy dữ liệu lên Drive.")
        }

        val filename = getFilename(context)
        val localDeviceId = getDeviceId(context)
        val now = System.currentTimeMillis()
        val payloadJson = buildSnapshotJson(localDeviceId, initialBalance, periods, transactions, now)
        val payloadBytes = payloadJson.toByteArray(Charsets.UTF_8)
        val lastPushedModMs = prefs(context).getLong(KEY_LAST_PUSHED_REMOTE_MOD_MS, 0L)

        var conflictResult: DriveResult? = null
        var uploadedId: String? = null
        var uploadedModMs = 0L

        val (resp, err) = withAuthRetry(context) { token ->
            var remoteFile: RemoteFileInfo? = null
            val savedId = getFileId(context)
            if (!savedId.isNullOrBlank()) {
                val metaResp = httpRequest("$DRIVE_FILES_API/$savedId?fields=id,modifiedTime", "GET", token)
                if (metaResp.code == 401) return@withAuthRetry metaResp to null
                if (metaResp.code in 200..299) {
                    val metaJson = JSONObject(metaResp.body)
                    remoteFile = RemoteFileInfo(
                        id = metaJson.optString("id", savedId),
                        modifiedTimeMs = parseModifiedTimeMs(metaJson.optString("modifiedTime", ""))
                    )
                } else if (metaResp.code == 404) {
                    setFileId(context, null)
                } else {
                    return@withAuthRetry metaResp to null
                }
            }

            if (remoteFile == null) {
                val (found, findResp) = findFileByName(token, filename)
                if (findResp.code == 401) return@withAuthRetry findResp to null
                if (findResp.code !in 200..299) return@withAuthRetry findResp to null
                remoteFile = found
                if (found != null) setFileId(context, found.id)
            }

            if (remoteFile != null) {
                val needsConflictCheck = lastPushedModMs == 0L || (remoteFile.modifiedTimeMs > 0L && remoteFile.modifiedTimeMs != lastPushedModMs)
                if (needsConflictCheck) {
                    val dlResp = httpRequest("$DRIVE_FILES_API/${remoteFile.id}?alt=media", "GET", token)
                    if (dlResp.code == 401) return@withAuthRetry dlResp to null
                    if (dlResp.code in 200..299) {
                        val remoteRaw = dlResp.body
                        val remoteParsed = runCatching { parseSnapshot(remoteRaw) }.getOrNull()
                        val isSameDevice = remoteParsed != null &&
                            remoteParsed.deviceId.isNotBlank() &&
                            remoteParsed.deviceId == localDeviceId

                        if (forceOverwrite) {
                            saveRemoteBackup(context, remoteRaw)
                        } else if (!isSameDevice) {
                            val reason = if (lastPushedModMs == 0L) {
                                "Đã có file dữ liệu trên Drive từ thiết bị khác hoặc lần cài trước."
                            } else {
                                "File trên Drive đã bị thay đổi từ thiết bị khác kể từ lần đẩy cuối."
                            }
                            val info = DriveConflictInfo(
                                reason = reason,
                                remoteTxCount = remoteParsed?.transactions?.size ?: -1,
                                localTxCount = transactions.size,
                                remoteUpdatedAt = remoteParsed?.updatedAt ?: remoteFile.modifiedTimeMs,
                                remoteDeviceId = remoteParsed?.deviceId ?: ""
                            )
                            savePendingConflict(context, info)
                            conflictResult = DriveResult(
                                success = false,
                                message = reason,
                                isConflict = true,
                                conflictInfo = info
                            )
                            return@withAuthRetry HttpResponse(409, "") to conflictResult
                        }
                    } else if (dlResp.code != 404) {
                        return@withAuthRetry dlResp to null
                    }
                }

                val patchResp = httpRequest(
                    urlStr = "$DRIVE_UPLOAD_API/${remoteFile.id}?uploadType=media&fields=id,modifiedTime",
                    method = "PATCH",
                    token = token,
                    contentType = "application/json; charset=UTF-8",
                    bodyBytes = payloadBytes
                )
                if (patchResp.code in 200..299) {
                    val j = runCatching { JSONObject(patchResp.body) }.getOrNull()
                    uploadedId = j?.optString("id", remoteFile.id)?.takeIf { it.isNotBlank() } ?: remoteFile.id
                    uploadedModMs = parseModifiedTimeMs(j?.optString("modifiedTime", "") ?: "")
                }
                return@withAuthRetry patchResp to null
            }

            val boundary = "chitieu_${System.currentTimeMillis()}"
            val metadataJson = JSONObject()
                .put("name", filename)
                .put("parents", JSONArray().put("appDataFolder"))
                .toString()

            val multipartBody = buildString {
                append("--$boundary\r\n")
                append("Content-Type: application/json; charset=UTF-8\r\n\r\n")
                append(metadataJson)
                append("\r\n--$boundary\r\n")
                append("Content-Type: application/json; charset=UTF-8\r\n\r\n")
                append(payloadJson)
                append("\r\n--$boundary--\r\n")
            }.toByteArray(Charsets.UTF_8)

            val createResp = httpRequest(
                urlStr = "$DRIVE_UPLOAD_API?uploadType=multipart&fields=id,modifiedTime",
                method = "POST",
                token = token,
                contentType = "multipart/related; boundary=$boundary",
                bodyBytes = multipartBody
            )
            if (createResp.code in 200..299) {
                val j = runCatching { JSONObject(createResp.body) }.getOrNull()
                uploadedId = j?.optString("id", "")?.takeIf { it.isNotBlank() }
                uploadedModMs = parseModifiedTimeMs(j?.optString("modifiedTime", "") ?: "")
            }
            createResp to null
        }

        if (conflictResult != null) return@withLock conflictResult!!
        if (err != null) return@withLock err
        val code = resp?.code ?: 0
        val body = resp?.body ?: ""
        return@withLock if (code in 200..299) {
            val editor = prefs(context).edit()
            if (!uploadedId.isNullOrBlank()) editor.putString(KEY_FILE_ID, uploadedId)
            if (uploadedModMs > 0L) editor.putLong(KEY_LAST_PUSHED_REMOTE_MOD_MS, uploadedModMs)
            editor.putLong(KEY_LAST_SYNC_AT, now).apply()
            setSyncedRev(context, capturedRev)
            clearPendingConflict(context)
            DriveResult(true, "Đã đồng bộ lên Google Drive.")
        } else {
            DriveResult(
                success = false,
                message = "Lỗi tải lên Drive (HTTP $code).",
                isTransient = isTransientHttp(code, body)
            )
        }
    }

    suspend fun downloadSnapshotIfNewer(context: Context, force: Boolean = false): DriveResult = syncMutex.withLock {
        val filename = getFilename(context)
        val cached = getCachedSnapshot(context)
        val p = prefs(context)
        val savedRemoteModMs = p.getLong(KEY_SAVED_REMOTE_MOD_MS, 0L)
        val cachedAccountEmail = p.getString(KEY_VIEWER_ACCOUNT_EMAIL, "") ?: ""
        val currentAccountEmail = getSignedInAccount(context)?.email ?: ""

        var downloadedRaw: String? = null
        var downloadedRemoteModMs = 0L
        var skippedNotNewer = false
        var notFound = false

        val (resp, err) = withAuthRetry(context) { token ->
            var fileId = getFileId(context)
            var remoteModMs = 0L

            if (!fileId.isNullOrBlank()) {
                val metaResp = httpRequest("$DRIVE_FILES_API/$fileId?fields=id,modifiedTime", "GET", token)
                if (metaResp.code == 401) return@withAuthRetry metaResp to null
                if (metaResp.code in 200..299) {
                    remoteModMs = parseModifiedTimeMs(JSONObject(metaResp.body).optString("modifiedTime", ""))
                } else if (metaResp.code == 404) {
                    setFileId(context, null)
                    fileId = null
                } else {
                    return@withAuthRetry metaResp to null
                }
            }

            if (fileId.isNullOrBlank()) {
                val (existing, findResp) = findFileByName(token, filename)
                if (findResp.code == 401) return@withAuthRetry findResp to null
                if (findResp.code !in 200..299) return@withAuthRetry findResp to null
                if (existing == null) {
                    notFound = true
                    return@withAuthRetry findResp to null
                }
                fileId = existing.id
                remoteModMs = existing.modifiedTimeMs
                setFileId(context, fileId)
            }

            if (!force && cached != null && remoteModMs > 0L && savedRemoteModMs > 0L && remoteModMs == savedRemoteModMs) {
                skippedNotNewer = true
                return@withAuthRetry HttpResponse(200, "") to null
            }

            val dlResp = httpRequest("$DRIVE_FILES_API/$fileId?alt=media", "GET", token)
            if (dlResp.code in 200..299) {
                downloadedRaw = dlResp.body
                downloadedRemoteModMs = remoteModMs
            }
            dlResp to null
        }

        if (err != null) return@withLock err
        if (notFound) {
            val isSameAccount = cachedAccountEmail.isBlank() || currentAccountEmail.equals(cachedAccountEmail, ignoreCase = true)
            if (isSameAccount) {
                clearViewerCache(context)
                return@withLock DriveResult(
                    success = false,
                    message = "File $filename không còn trên Google Drive (đã xóa cache cục bộ).",
                    snapshot = null,
                    cacheCleared = true
                )
            }
            return@withLock DriveResult(
                success = false,
                message = "Chưa có file $filename trên tài khoản Google hiện tại (giữ cache cũ).",
                snapshot = cached
            )
        }
        if (skippedNotNewer && cached != null) {
            return@withLock DriveResult(true, "Đang dùng bản mới nhất.", snapshot = cached, updated = false)
        }
        val code = resp?.code ?: 0
        val body = resp?.body ?: ""
        if (code !in 200..299 || downloadedRaw == null) {
            return@withLock DriveResult(
                success = false,
                message = "Lỗi tải từ Drive (HTTP $code).",
                snapshot = cached,
                isTransient = isTransientHttp(code, body)
            )
        }
        return@withLock try {
            val parsed = parseSnapshot(downloadedRaw!!)
            prefs(context).edit()
                .putString(KEY_VIEWER_CACHE, downloadedRaw)
                .putLong(KEY_SAVED_REMOTE_MOD_MS, downloadedRemoteModMs)
                .putLong(KEY_VIEWER_LAST_SYNC_AT, System.currentTimeMillis())
                .putString(KEY_VIEWER_ACCOUNT_EMAIL, currentAccountEmail)
                .apply()
            DriveResult(true, "Đã cập nhật dữ liệu mới từ Google Drive.", snapshot = parsed, updated = true)
        } catch (e: Exception) {
            DriveResult(false, "Lỗi đọc dữ liệu JSON từ Drive: ${e.message}", snapshot = cached)
        }
    }

    suspend fun deleteSnapshot(context: Context): DriveResult = syncMutex.withLock {
        if (getRole(context) != ROLE_OUT) {
            return@withLock DriveResult(false, "Chỉ thiết bị vai trò \"out\" mới được phép xóa file trên Drive.")
        }

        val filename = getFilename(context)
        var notFound = false
        val (resp, err) = withAuthRetry(context) { token ->
            var fileId = getFileId(context)
            if (fileId.isNullOrBlank()) {
                val (existing, findResp) = findFileByName(token, filename)
                if (findResp.code == 401) return@withAuthRetry findResp to null
                if (findResp.code !in 200..299) return@withAuthRetry findResp to null
                if (existing == null) {
                    notFound = true
                    return@withAuthRetry findResp to null
                }
                fileId = existing.id
            }
            val delResp = httpRequest("$DRIVE_FILES_API/$fileId", "DELETE", token)
            delResp to null
        }

        if (err != null) return@withLock err
        val code = resp?.code ?: 0
        val body = resp?.body ?: ""
        return@withLock if (notFound || code in 200..299 || code == 404) {
            cancelScheduledSync(context)
            clearPendingConflict(context)
            prefs(context).edit()
                .remove(KEY_FILE_ID)
                .remove(KEY_LAST_PUSHED_REMOTE_MOD_MS)
                .putBoolean(KEY_AUTO_SYNC, false)
                .apply()
            DriveResult(
                true,
                "Đã xóa sạch $filename trên Google Drive và tự tắt Tự động đồng bộ để tránh tự tạo lại file."
            )
        } else {
            DriveResult(false, "Lỗi xóa file trên Drive (HTTP $code).", isTransient = isTransientHttp(code, body))
        }
    }
}
