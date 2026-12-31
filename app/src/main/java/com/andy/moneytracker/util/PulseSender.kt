package com.andy.moneytracker.util

import android.content.Context
import com.andy.moneytracker.DriveSyncManager
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.text.NumberFormat
import java.util.Locale
import kotlin.concurrent.thread

object PulseSender {
    private const val ENDPOINT = "https://pulse-web.nhatne.workers.dev/api/pulse"
    private const val API_KEY = "12341234"
    private const val TIMEOUT_MS = 5_000

    fun formatAmount(amount: Long): String {
        return NumberFormat.getIntegerInstance(Locale.GERMANY).format(amount)
    }

    /**
     * Chỉ gửi biến động lên Pulse Web khi thiết bị đang ở vai trò "out".
     */
    fun sendIfOutRole(context: Context, type: String, amount: Long) {
        if (DriveSyncManager.getRole(context) != DriveSyncManager.ROLE_OUT) return
        if (amount <= 0L) return
        send(type = type, amount = formatAmount(amount))
    }

    /**
     * Gửi biến động số tiền lên Pulse Web.
     * @param type "in"/"IN" (tiền vào - xanh biển) hoặc "out"/"OUT" (tiền ra - đỏ)
     * @param amount số tiền thuần đã định dạng phân cách nghìn (ví dụ: "150.000")
     */
    fun send(type: String, amount: String) {
        val normalizedType = when (type.trim().lowercase(Locale.ROOT)) {
            "in" -> "in"
            "out" -> "out"
            else -> return
        }
        val stripped = amount.replace("+", "").replace("-", "").trim()
        if (stripped.isEmpty()) return

        val cleanAmount = stripped.toLongOrNull()?.let { formatAmount(it) } ?: stripped

        thread(name = "PulseSender") {
            var conn: HttpURLConnection? = null
            try {
                val payloadBytes = JSONObject()
                    .put("type", normalizedType)
                    .put("amount", cleanAmount)
                    .toString()
                    .toByteArray(Charsets.UTF_8)

                val url = URL(ENDPOINT)
                conn = (url.openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    connectTimeout = TIMEOUT_MS
                    readTimeout = TIMEOUT_MS
                    doOutput = true
                    setFixedLengthStreamingMode(payloadBytes.size)
                    setRequestProperty("Content-Type", "application/json; charset=UTF-8")
                    setRequestProperty("X-Api-Key", API_KEY)
                }
                conn.outputStream.use { it.write(payloadBytes) }
                conn.responseCode
            } catch (_: Exception) {
                // Bỏ qua lỗi mạng để không ảnh hưởng luồng ghi log chính của app
            } finally {
                conn?.disconnect()
            }
        }
    }
}
