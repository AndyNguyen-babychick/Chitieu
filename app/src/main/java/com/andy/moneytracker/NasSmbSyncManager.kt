package com.andy.moneytracker

import android.content.Context
import com.andy.moneytracker.data.Transaction
import com.andy.moneytracker.util.ClosingPeriod
import com.andy.moneytracker.util.ParserUtil
import com.hierynomus.msdtyp.AccessMask
import com.hierynomus.mssmb2.SMB2CreateDisposition
import com.hierynomus.mssmb2.SMB2ShareAccess
import com.hierynomus.smbj.SMBClient
import com.hierynomus.smbj.SmbConfig
import com.hierynomus.smbj.auth.AuthenticationContext
import com.hierynomus.smbj.share.DiskShare
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.EnumSet
import java.util.concurrent.TimeUnit

data class NasConfig(
    val role: String = "out", // "out" (máy nguồn) hoặc "in" (máy chỉ xem)
    val host: String = "",
    val share: String = "",
    val path: String = "",
    val user: String = "",
    val pass: String = "",
    val filename: String = NasSmbSyncManager.DEFAULT_FILENAME
) {
    fun isConfigured(): Boolean = host.isNotBlank() && share.isNotBlank()
}

data class SnapshotTx(
    val type: String,
    val amount: Long,
    val timestamp: Long,
    val content: String,
    val counterpartyName: String,
    val counterpartyAccount: String,
    val accountLast4: String = "Khác"
)

data class NasSnapshot(
    val schemaVersion: Int,
    val updatedAt: Long,
    val initialBalance: Long,
    val closingPeriods: List<ClosingPeriod>,
    val transactions: List<SnapshotTx>
)

data class NasResult(
    val success: Boolean,
    val message: String,
    val snapshot: NasSnapshot? = null
)

object NasSmbSyncManager {
    private const val PREF_NAME = "bank_prefs"
    private const val KEY_NAS_ROLE = "nas_role"
    private const val KEY_NAS_HOST = "nas_host"
    private const val KEY_NAS_SHARE = "nas_share"
    private const val KEY_NAS_PATH = "nas_path"
    private const val KEY_NAS_USER = "nas_user"
    private const val KEY_NAS_PASS = "nas_pass"
    private const val KEY_NAS_FILENAME = "nas_filename"
    private const val KEY_VIEWER_CACHE = "viewer_snapshot_cache"

    const val ROLE_OUT = "out"
    const val ROLE_IN = "in"
    const val DEFAULT_FILENAME = "chitieu_snapshot.json"

    fun getRole(context: Context): String {
        val prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        val raw = prefs.getString(KEY_NAS_ROLE, ROLE_OUT)?.trim()?.lowercase() ?: ROLE_OUT
        return if (raw == ROLE_IN) ROLE_IN else ROLE_OUT
    }

    fun getConfig(context: Context): NasConfig {
        val prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        return NasConfig(
            role = getRole(context),
            host = prefs.getString(KEY_NAS_HOST, "")?.trim() ?: "",
            share = prefs.getString(KEY_NAS_SHARE, "")?.trim() ?: "",
            path = prefs.getString(KEY_NAS_PATH, "")?.trim() ?: "",
            user = prefs.getString(KEY_NAS_USER, "")?.trim() ?: "",
            pass = prefs.getString(KEY_NAS_PASS, "") ?: "",
            filename = prefs.getString(KEY_NAS_FILENAME, DEFAULT_FILENAME)?.trim()
                ?.ifBlank { DEFAULT_FILENAME } ?: DEFAULT_FILENAME
        )
    }

    fun saveConfig(context: Context, config: NasConfig) {
        val safeRole = if (config.role.trim().lowercase() == ROLE_IN) ROLE_IN else ROLE_OUT
        val safeFile = config.filename.trim().ifBlank { DEFAULT_FILENAME }
        val prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        prefs.edit()
            .putString(KEY_NAS_ROLE, safeRole)
            .putString(KEY_NAS_HOST, config.host.trim())
            .putString(KEY_NAS_SHARE, config.share.trim())
            .putString(KEY_NAS_PATH, normalizePath(config.path))
            .putString(KEY_NAS_USER, config.user.trim())
            .putString(KEY_NAS_PASS, config.pass)
            .putString(KEY_NAS_FILENAME, safeFile)
            .apply()
    }

    fun getCachedSnapshot(context: Context): NasSnapshot? {
        val prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        val raw = prefs.getString(KEY_VIEWER_CACHE, null) ?: return null
        return parseSnapshotJson(raw)
    }

    private fun saveCachedSnapshot(context: Context, json: String) {
        val prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        prefs.edit().putString(KEY_VIEWER_CACHE, json).apply()
    }

    fun normalizePath(rawPath: String): String {
        return rawPath.trim()
            .replace('/', '\\')
            .trim('\\')
    }

    private fun joinSmbPath(dir: String, file: String): String {
        val cleanDir = normalizePath(dir)
        val cleanFile = file.trim().replace('/', '\\').trim('\\')
        return if (cleanDir.isEmpty()) cleanFile else "$cleanDir\\$cleanFile"
    }

    private fun ensureDirectoryExists(share: DiskShare, dir: String) {
        val cleanDir = normalizePath(dir)
        if (cleanDir.isEmpty()) return
        val parts = cleanDir.split('\\').filter { it.isNotBlank() }
        var current = ""
        for (part in parts) {
            current = if (current.isEmpty()) part else "$current\\$part"
            if (!share.folderExists(current)) {
                share.mkdir(current)
            }
        }
    }

    private fun buildClient(): SMBClient {
        val smbConfig = SmbConfig.builder()
            .withTimeout(10, TimeUnit.SECONDS)
            .withSoTimeout(10, TimeUnit.SECONDS)
            .build()
        return SMBClient(smbConfig)
    }

    private fun <T> withDiskShare(config: NasConfig, block: (DiskShare) -> T): T {
        val client = buildClient()
        client.use { c ->
            val connection = c.connect(config.host)
            connection.use { conn ->
                val auth = AuthenticationContext(config.user, config.pass.toCharArray(), "")
                val session = conn.authenticate(auth)
                session.use { sess ->
                    val share = sess.connectShare(config.share) as DiskShare
                    share.use { disk ->
                        return block(disk)
                    }
                }
            }
        }
    }

    fun buildSnapshotJson(
        initialBalance: Long,
        closingPeriods: List<ClosingPeriod>,
        transactions: List<Transaction>
    ): String {
        val root = JSONObject()
        root.put("schemaVersion", 1)
        root.put("updatedAt", System.currentTimeMillis())
        root.put("initialBalance", initialBalance)

        val periodsArr = JSONArray()
        closingPeriods.forEach { p ->
            val o = JSONObject().apply {
                put("id", p.id)
                put("name", p.name)
                put("totalIn", p.totalIn)
                put("totalOut", p.totalOut)
                put("initialBalance", p.initialBalance)
                put("remainingBalance", p.remainingBalance)
                put("closedAt", p.closedAt)
                val idsArr = JSONArray()
                p.txIds.forEach { idsArr.put(it) }
                put("txIds", idsArr)
            }
            periodsArr.put(o)
        }
        root.put("closingPeriods", periodsArr)

        val txArr = JSONArray()
        transactions.forEach { tx ->
            val info = ParserUtil.extractCounterparty(tx.rawContent, tx.type, tx.timestamp, tx.accountLast4)
            val o = JSONObject().apply {
                put("type", tx.type)
                put("amount", tx.amount)
                put("timestamp", tx.timestamp)
                put("accountLast4", tx.accountLast4)
                put("content", tx.rawContent)
                put("counterpartyName", info.name)
                put("counterpartyAccount", info.account)
                // Luôn để null trên snapshot để máy "in" không báo thiếu ảnh bill
                put("imagePath", JSONObject.NULL)
            }
            txArr.put(o)
        }
        root.put("transactions", txArr)
        return root.toString()
    }

    fun parseSnapshotJson(rawJson: String): NasSnapshot? {
        return try {
            val root = JSONObject(rawJson)
            val periods = mutableListOf<ClosingPeriod>()
            val periodsArr = root.optJSONArray("closingPeriods") ?: JSONArray()
            for (i in 0 until periodsArr.length()) {
                val o = periodsArr.optJSONObject(i) ?: continue
                val ids = mutableListOf<Long>()
                val idsArr = o.optJSONArray("txIds") ?: JSONArray()
                for (j in 0 until idsArr.length()) {
                    ids.add(idsArr.optLong(j))
                }
                periods.add(
                    ClosingPeriod(
                        id = o.optString("id"),
                        name = o.optString("name"),
                        totalIn = o.optLong("totalIn"),
                        totalOut = o.optLong("totalOut"),
                        initialBalance = o.optLong("initialBalance"),
                        remainingBalance = o.optLong("remainingBalance"),
                        closedAt = o.optLong("closedAt"),
                        txIds = ids
                    )
                )
            }

            val txList = mutableListOf<SnapshotTx>()
            val txArr = root.optJSONArray("transactions") ?: JSONArray()
            for (i in 0 until txArr.length()) {
                val o = txArr.optJSONObject(i) ?: continue
                val type = o.optString("type", "OUT").ifBlank { "OUT" }
                val amount = o.optLong("amount", 0L)
                val ts = o.optLong("timestamp", 0L)
                val content = o.optString("content", "")
                val cpName = o.optString("counterpartyName", "Không rõ").ifBlank { "Không rõ" }
                val cpAcc = o.optString("counterpartyAccount", "Không rõ").ifBlank { "Không rõ" }
                val last4 = o.optString("accountLast4", "Khác").ifBlank { "Khác" }
                txList.add(
                    SnapshotTx(
                        type = type,
                        amount = amount,
                        timestamp = ts,
                        content = content,
                        counterpartyName = cpName,
                        counterpartyAccount = cpAcc,
                        accountLast4 = last4
                    )
                )
            }

            NasSnapshot(
                schemaVersion = root.optInt("schemaVersion", 1),
                updatedAt = root.optLong("updatedAt", 0L),
                initialBalance = root.optLong("initialBalance", 0L),
                closingPeriods = periods,
                transactions = txList
            )
        } catch (_: Exception) {
            null
        }
    }

    suspend fun testConnection(config: NasConfig): NasResult = withContext(Dispatchers.IO) {
        if (!config.isConfigured()) {
            return@withContext NasResult(false, "Vui lòng nhập Host/IP và Share trên NAS.")
        }
        try {
            withDiskShare(config) { share ->
                val cleanDir = normalizePath(config.path)
                if (cleanDir.isNotEmpty() && !share.folderExists(cleanDir)) {
                    return@withDiskShare NasResult(
                        true,
                        "Kết nối share '${config.share}' OK (thư mục '$cleanDir' sẽ tự tạo khi đẩy)."
                    )
                }
                NasResult(true, "Kết nối NAS SMB thành công!")
            }
        } catch (e: Exception) {
            NasResult(false, "Lỗi kết nối SMB: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    suspend fun uploadSnapshot(
        context: Context,
        initialBalance: Long,
        closingPeriods: List<ClosingPeriod>,
        transactions: List<Transaction>
    ): NasResult = withContext(Dispatchers.IO) {
        val config = getConfig(context)
        if (!config.isConfigured()) {
            return@withContext NasResult(false, "Chưa cấu hình NAS SMB trong menu 'Quản lý Chi Tiêu'.")
        }
        val jsonBytes = buildSnapshotJson(initialBalance, closingPeriods, transactions).toByteArray(Charsets.UTF_8)
        val tmpName = "${config.filename}.tmp"
        val tmpPath = joinSmbPath(config.path, tmpName)
        val targetPath = joinSmbPath(config.path, config.filename)

        var stage = "Kết nối SMB"
        try {
            withDiskShare(config) { share ->
                ensureDirectoryExists(share, config.path)

                stage = "Ghi .tmp"
                val tmpFile = share.openFile(
                    tmpPath,
                    EnumSet.of(AccessMask.GENERIC_WRITE, AccessMask.DELETE),
                    null,
                    SMB2ShareAccess.ALL,
                    SMB2CreateDisposition.FILE_OVERWRITE_IF,
                    null
                )
                tmpFile.use { f ->
                    f.outputStream.use { out ->
                        out.write(jsonBytes)
                        out.flush()
                    }
                }

                // Đóng handle .tmp xong mới rename sang file đích (atomic write)
                stage = "Rename snapshot"
                val renameHandle = share.openFile(
                    tmpPath,
                    EnumSet.of(AccessMask.DELETE, AccessMask.GENERIC_WRITE),
                    null,
                    SMB2ShareAccess.ALL,
                    SMB2CreateDisposition.FILE_OPEN,
                    null
                )
                renameHandle.use { f ->
                    f.rename(targetPath, true)
                }
            }
            NasResult(true, "Đã đẩy lên NAS thành công!")
        } catch (e: Exception) {
            NasResult(false, "Lỗi ở bước [$stage]: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    suspend fun downloadSnapshot(context: Context): NasResult = withContext(Dispatchers.IO) {
        val config = getConfig(context)
        if (!config.isConfigured()) {
            return@withContext NasResult(false, "Chưa cấu hình NAS SMB trong menu 'Quản lý Chi Tiêu'.")
        }
        val targetPath = joinSmbPath(config.path, config.filename)
        var stage = "Kết nối SMB"
        try {
            val rawJson = withDiskShare(config) { share ->
                if (!share.fileExists(targetPath)) {
                    throw IllegalStateException("Chưa có file ${config.filename} trên NAS.")
                }
                stage = "Đọc snapshot"
                val remoteFile = share.openFile(
                    targetPath,
                    EnumSet.of(AccessMask.GENERIC_READ),
                    null,
                    SMB2ShareAccess.ALL,
                    SMB2CreateDisposition.FILE_OPEN,
                    null
                )
                remoteFile.use { f ->
                    val baos = ByteArrayOutputStream()
                    f.inputStream.use { input ->
                        input.copyTo(baos)
                    }
                    baos.toString(Charsets.UTF_8.name())
                }
            }

            val parsed = parseSnapshotJson(rawJson)
                ?: return@withContext NasResult(false, "File snapshot trên NAS không đúng định dạng JSON.")
            saveCachedSnapshot(context, rawJson)
            NasResult(true, "Đã tải dữ liệu mới từ NAS!", snapshot = parsed)
        } catch (e: Exception) {
            NasResult(false, "Lỗi ở bước [$stage]: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    suspend fun deleteSnapshot(context: Context): NasResult = withContext(Dispatchers.IO) {
        val config = getConfig(context)
        if (!config.isConfigured()) {
            return@withContext NasResult(false, "Chưa cấu hình NAS SMB.")
        }
        val targetPath = joinSmbPath(config.path, config.filename)
        val tmpPath = joinSmbPath(config.path, "${config.filename}.tmp")
        var stage = "Kết nối SMB"
        try {
            var deletedAny = false
            withDiskShare(config) { share ->
                stage = "Xóa snapshot"
                if (share.fileExists(targetPath)) {
                    share.rm(targetPath)
                    deletedAny = true
                }
                if (share.fileExists(tmpPath)) {
                    share.rm(tmpPath)
                    deletedAny = true
                }
            }
            if (deletedAny) {
                NasResult(true, "Đã xóa file đồng bộ trên NAS.")
            } else {
                NasResult(true, "Không tìm thấy file snapshot nào trên NAS để xóa.")
            }
        } catch (e: Exception) {
            NasResult(false, "Lỗi ở bước [$stage]: ${e.message ?: e.javaClass.simpleName}")
        }
    }
}
