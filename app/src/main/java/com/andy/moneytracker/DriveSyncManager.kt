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
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.time.Instant
import java.util.concurrent.TimeUnit

data class SnapshotTx(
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
    val initialBalance: Long,
    val closingPeriods: List<ClosingPeriod>,
    val transactions: List<SnapshotTx>
)

data class DriveResult(
    val success: Boolean,
    val message: String,
    val snapshot: DriveSnapshot? = null,
    val updated: Boolean = false,
    val isTransient: Boolean = false,
    val recoverableIntent: Intent? = null
)

object DriveSyncManager {
    private const val PREFS = "bank_prefs"
    private const val KEY_ROLE = "sync_role"
    private const val KEY_LEGACY_NAS_ROLE = "nas_role"
    private const val KEY_AUTO_SYNC = "auto_sync_enabled"
    private const val KEY_IS_DIRTY = "is_dirty"
    private const val KEY_LAST_SYNC_AT = "last_sync_at"
    private const val KEY_FILENAME = "drive_filename"
    private const val KEY_FILE_ID = "drive_file_id"
    private const val KEY_VIEWER_CACHE = "viewer_snapshot_cache"

    private const val UNIQUE_WORK_NAME = "drive_auto_sync"
    private const val CONNECT_TIMEOUT_MS = 10_000
    private const val READ_TIMEOUT_MS = 10_000
    private const val DRIVE_FILES_API = "https://www.googleapis.com/drive/v3/files"
    private const val DRIVE_UPLOAD_API = "https://www.googleapis.com/upload/drive/v3/files"

    const val DRIVE_APPDATA_SCOPE = "https://www.googleapis.com/auth/drive.appdata"
    const val ROLE_OUT = "out"
    const val ROLE_IN = "in"
    const val DEFAULT_FILENAME = "chitieu_snapshot.json"

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun getRole(context: Context): String {
        val p = prefs(context)
        if (!p.contains(KEY_ROLE) && p.contains(KEY_LEGACY_NAS_ROLE)) {
            val migrated = if (p.getString(KEY_LEGACY_NAS_ROLE, ROLE_OUT) == ROLE_IN) ROLE_IN else ROLE_OUT
            p.edit().putString(KEY_ROLE, migrated).apply()
            return migrated
        }
        return if (p.getString(KEY_ROLE, ROLE_OUT) == ROLE_IN) ROLE_IN else ROLE_OUT
    }

    fun setRole(context: Context, role: String) {
        val normalized = if (role == ROLE_IN) ROLE_IN else ROLE_OUT
        prefs(context).edit().putString(KEY_ROLE, normalized).apply()
    }

    fun isAutoSyncEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_AUTO_SYNC, true)

    fun setAutoSyncEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_AUTO_SYNC, enabled).apply()
    }

    fun isDirty(context: Context): Boolean =
        prefs(context).getBoolean(KEY_IS_DIRTY, false)

    fun setDirty(context: Context, dirty: Boolean) {
        prefs(context).edit().putBoolean(KEY_IS_DIRTY, dirty).apply()
    }

    fun getLastSyncAt(context: Context): Long =
        prefs(context).getLong(KEY_LAST_SYNC_AT, 0L)

    fun setLastSyncAt(context: Context, timestamp: Long) {
        prefs(context).edit().putLong(KEY_LAST_SYNC_AT, timestamp).apply()
    }

    fun getFilename(context: Context): String =
        prefs(context).getString(KEY_FILENAME, DEFAULT_FILENAME)?.trim().takeUnless { it.isNullOrBlank() } ?: DEFAULT_FILENAME

    fun setFilename(context: Context, filename: String) {
        val clean = filename.trim().ifBlank { DEFAULT_FILENAME }
        val current = getFilename(context)
        val editor = prefs(context).edit().putString(KEY_FILENAME, clean)
        if (clean != current) {
            editor.remove(KEY_FILE_ID)
        }
        editor.apply()
    }

    fun getFileId(context: Context): String? =
        prefs(context).getString(KEY_FILE_ID, null)?.takeIf { it.isNotBlank() }

    fun setFileId(context: Context, fileId: String?) {
        val editor = prefs(context).edit()
        if (fileId.isNullOrBlank()) editor.remove(KEY_FILE_ID) else editor.putString(KEY_FILE_ID, fileId)
        editor.apply()
    }

    fun getCachedSnapshot(context: Context): DriveSnapshot? {
        val raw = prefs(context).getString(KEY_VIEWER_CACHE, null) ?: return null
        return runCatching { parseSnapshot(raw) }.getOrNull()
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

    fun markDirtyAndScheduleSync(context: Context) {
        if (getRole(context) != ROLE_OUT) return
        setDirty(context, true)
        if (!isAutoSyncEnabled(context)) return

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

    private fun acquireToken(context: Context): Pair<String?, DriveResult?> {
        val account = getSignedInAccount(context)
            ?: return null to DriveResult(
                success = false,
                message = "Chưa đăng nhập tài khoản Google."
            )
        val androidAccount = account.account
            ?: return null to DriveResult(
                success = false,
                message = "Không đọc được tài khoản Google. Hãy đăng nhập lại."
            )
        return try {
            val token = GoogleAuthUtil.getToken(context, androidAccount, "oauth2:$DRIVE_APPDATA_SCOPE")
            token to null
        } catch (e: UserRecoverableAuthException) {
            null to DriveResult(
                success = false,
                message = "Cần cấp lại quyền truy cập Google Drive.",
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
                message = "Lỗi xác thực Google: ${e.message}"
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

    private fun findFileByName(token: String, filename: String): Pair<RemoteFileInfo?, HttpResponse> {
        val escapedName = filename.replace("'", "\\'")
        val query = URLEncoder.encode("name = '$escapedName' and trashed = false", "UTF-8")
        val url = "$DRIVE_FILES_API?spaces=appDataFolder&q=$query&fields=files(id,name,modifiedTime)&pageSize=1"
        val resp = httpRequest(url, "GET", token)
        if (resp.code !in 200..299) return null to resp
        val json = JSONObject(resp.body)
        val files = json.optJSONArray("files") ?: return null to resp
        if (files.length() == 0) return null to resp
        val f = files.getJSONObject(0)
        val id = f.optString("id", "")
        val modStr = f.optString("modifiedTime", "")
        val modMs = if (modStr.isNotBlank()) runCatching { Instant.parse(modStr).toEpochMilli() }.getOrDefault(0L) else 0L
        return if (id.isNotBlank()) RemoteFileInfo(id, modMs) to resp else null to resp
    }

    private fun isTransientHttp(code: Int): Boolean = code == 429 || code in 500..599

    private fun buildSnapshotJson(
        initialBalance: Long,
        periods: List<ClosingPeriod>,
        transactions: List<Transaction>,
        updatedAt: Long
    ): String {
        val root = JSONObject()
        root.put("schemaVersion", 1)
        root.put("updatedAt", updatedAt)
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
            val dateStr = java.text.SimpleDateFormat("dd/MM/yyyy", java.util.Locale.getDefault())
                .format(java.util.Date(tx.timestamp))
            val partner = ParserUtil.extractCounterparty(tx.rawContent, tx.type, tx.timestamp, tx.accountLast4)
            val obj = JSONObject()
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
        return if (code in 200..299) {
            DriveResult(true, "Kết nối Google Drive (appDataFolder) thành công!")
        } else {
            DriveResult(false, "Lỗi Drive HTTP $code: ${resp?.body?.take(120) ?: ""}", isTransient = isTransientHttp(code))
        }
    }

    suspend fun uploadSnapshot(
        context: Context,
        initialBalance: Long,
        periods: List<ClosingPeriod>,
        transactions: List<Transaction>
    ): DriveResult {
        val filename = getFilename(context)
        val now = System.currentTimeMillis()
        val payloadJson = buildSnapshotJson(initialBalance, periods, transactions, now)
        val payloadBytes = payloadJson.toByteArray(Charsets.UTF_8)

        val (resp, err) = withAuthRetry(context) { token ->
            var fileId = getFileId(context)
            var patchResp: HttpResponse? = null

            if (!fileId.isNullOrBlank()) {
                patchResp = httpRequest(
                    urlStr = "$DRIVE_UPLOAD_API/$fileId?uploadType=media",
                    method = "PATCH",
                    token = token,
                    contentType = "application/json; charset=UTF-8",
                    bodyBytes = payloadBytes
                )
                if (patchResp.code == 401) return@withAuthRetry patchResp to null
                if (patchResp.code in 200..299) {
                    return@withAuthRetry patchResp to null
                }
                if (patchResp.code == 404) {
                    setFileId(context, null)
                    fileId = null
                } else {
                    return@withAuthRetry patchResp to null
                }
            }

            val (existing, findResp) = findFileByName(token, filename)
            if (findResp.code == 401) return@withAuthRetry findResp to null
            if (findResp.code !in 200..299) return@withAuthRetry findResp to null

            if (existing != null) {
                setFileId(context, existing.id)
                val r = httpRequest(
                    urlStr = "$DRIVE_UPLOAD_API/${existing.id}?uploadType=media",
                    method = "PATCH",
                    token = token,
                    contentType = "application/json; charset=UTF-8",
                    bodyBytes = payloadBytes
                )
                return@withAuthRetry r to null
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
                urlStr = "$DRIVE_UPLOAD_API?uploadType=multipart&fields=id",
                method = "POST",
                token = token,
                contentType = "multipart/related; boundary=$boundary",
                bodyBytes = multipartBody
            )
            createResp to null
        }

        if (err != null) return err
        val code = resp?.code ?: 0
        return if (code in 200..299) {
            runCatching {
                val createdId = JSONObject(resp?.body ?: "{}").optString("id", "")
                if (createdId.isNotBlank()) setFileId(context, createdId)
            }
            setDirty(context, false)
            setLastSyncAt(context, now)
            DriveResult(true, "Đã đồng bộ lên Google Drive.")
        } else {
            DriveResult(
                success = false,
                message = "Lỗi tải lên Drive (HTTP $code).",
                isTransient = isTransientHttp(code)
            )
        }
    }

    suspend fun downloadSnapshotIfNewer(context: Context, force: Boolean = false): DriveResult {
        val filename = getFilename(context)
        val cached = getCachedSnapshot(context)
        val cachedUpdatedAt = cached?.updatedAt ?: 0L

        var downloadedRaw: String? = null
        var skippedNotNewer = false
        var notFound = false

        val (resp, err) = withAuthRetry(context) { token ->
            var fileId = getFileId(context)
            var remoteModMs = 0L

            if (!fileId.isNullOrBlank()) {
                val metaResp = httpRequest("$DRIVE_FILES_API/$fileId?fields=id,modifiedTime", "GET", token)
                if (metaResp.code == 401) return@withAuthRetry metaResp to null
                if (metaResp.code in 200..299) {
                    val modStr = JSONObject(metaResp.body).optString("modifiedTime", "")
                    if (modStr.isNotBlank()) {
                        remoteModMs = runCatching { Instant.parse(modStr).toEpochMilli() }.getOrDefault(0L)
                    }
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

            if (!force && cached != null && remoteModMs > 0L && remoteModMs <= cachedUpdatedAt) {
                skippedNotNewer = true
                return@withAuthRetry HttpResponse(200, "") to null
            }

            val dlResp = httpRequest("$DRIVE_FILES_API/$fileId?alt=media", "GET", token)
            if (dlResp.code in 200..299) {
                downloadedRaw = dlResp.body
            }
            dlResp to null
        }

        if (err != null) return err
        if (notFound) {
            return DriveResult(false, "Chưa có file $filename trên Google Drive.", snapshot = cached)
        }
        if (skippedNotNewer && cached != null) {
            return DriveResult(true, "Đang dùng bản mới nhất.", snapshot = cached, updated = false)
        }
        val code = resp?.code ?: 0
        if (code !in 200..299 || downloadedRaw == null) {
            return DriveResult(
                success = false,
                message = "Lỗi tải từ Drive (HTTP $code).",
                snapshot = cached,
                isTransient = isTransientHttp(code)
            )
        }
        return try {
            val parsed = parseSnapshot(downloadedRaw!!)
            prefs(context).edit()
                .putString(KEY_VIEWER_CACHE, downloadedRaw)
                .putLong(KEY_LAST_SYNC_AT, System.currentTimeMillis())
                .apply()
            DriveResult(true, "Đã cập nhật dữ liệu mới từ Google Drive.", snapshot = parsed, updated = true)
        } catch (e: Exception) {
            DriveResult(false, "Lỗi đọc dữ liệu JSON từ Drive: ${e.message}", snapshot = cached)
        }
    }

    suspend fun deleteSnapshot(context: Context): DriveResult {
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

        if (err != null) return err
        if (notFound) {
            setFileId(context, null)
            return DriveResult(true, "Không tìm thấy file $filename trên Google Drive (đã sạch).")
        }
        val code = resp?.code ?: 0
        return if (code in 200..299 || code == 404) {
            setFileId(context, null)
            setDirty(context, false)
            DriveResult(true, "Đã xóa sạch $filename trên Google Drive.")
        } else {
            DriveResult(false, "Lỗi xóa file trên Drive (HTTP $code).", isTransient = isTransientHttp(code))
        }
    }
}
