package com.andy.moneytracker.util

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.input.OffsetMapping
import androidx.compose.ui.text.input.TransformedText
import androidx.compose.ui.text.input.VisualTransformation
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.security.MessageDigest
import java.text.NumberFormat
import java.text.SimpleDateFormat
import java.util.Locale

data class ParsedTx(
    val type: String,
    val amount: Long,
    val accountLast4: String,
    val timestamp: Long? = null
)

data class ClosingPeriod(
    val id: String,
    val name: String,
    val totalIn: Long,
    val totalOut: Long,
    val initialBalance: Long,
    val remainingBalance: Long,
    val closedAt: Long,
    val txIds: List<Long>
)

class ThousandSeparatorTransformation : VisualTransformation {
    override fun filter(text: AnnotatedString): TransformedText {
        val original = text.text.filter { it.isDigit() }
        if (original.isEmpty()) return TransformedText(AnnotatedString(""), OffsetMapping.Identity)

        val formatted = buildString {
            val len = original.length
            for (i in 0 until len) {
                append(original[i])
                val rem = len - 1 - i
                if (rem > 0 && rem % 3 == 0) append(',')
            }
        }

        val offsetMapping = object : OffsetMapping {
            override fun originalToTransformed(offset: Int): Int {
                val safeOffset = offset.coerceIn(0, original.length)
                var digitsSeen = 0
                for (i in formatted.indices) {
                    if (digitsSeen == safeOffset) return i
                    if (formatted[i].isDigit()) digitsSeen++
                }
                return formatted.length
            }

            override fun transformedToOriginal(offset: Int): Int {
                val safeOffset = offset.coerceIn(0, formatted.length)
                return formatted.take(safeOffset).count { it.isDigit() }
            }
        }

        return TransformedText(AnnotatedString(formatted), offsetMapping)
    }
}

object ParserUtil {
    private const val PREF_NAME = "bank_prefs"
    private const val KEY_ALLOWED_BANKS = "allowed_banks"
    private const val KEY_INITIAL_BALANCE = "initial_balance"
    private const val KEY_CLOSING_PERIODS = "closing_periods"
    private const val KEY_PIN_HASH = "pin_hash"

    fun getAllowedBanks(context: Context): Set<String> {
        val prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        return prefs.getStringSet(KEY_ALLOWED_BANKS, emptySet()) ?: emptySet()
    }

    fun toggleBank(context: Context, packageName: String, enabled: Boolean) {
        val prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        val current = getAllowedBanks(context).toMutableSet()
        if (enabled) current.add(packageName) else current.remove(packageName)
        prefs.edit().putStringSet(KEY_ALLOWED_BANKS, current).apply()
    }

    fun getInitialBalance(context: Context): Long {
        val prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        return prefs.getLong(KEY_INITIAL_BALANCE, 0L)
    }

    fun setInitialBalance(context: Context, amount: Long) {
        val prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        prefs.edit().putLong(KEY_INITIAL_BALANCE, amount).apply()
    }

    private fun hashPin(pin: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
        return digest.digest(pin.toByteArray()).joinToString("") { "%02x".format(it) }
    }

    fun hasPin(context: Context): Boolean {
        val prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        return !prefs.getString(KEY_PIN_HASH, null).isNullOrEmpty()
    }

    fun setPin(context: Context, pin: String) {
        val prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        prefs.edit().putString(KEY_PIN_HASH, hashPin(pin)).apply()
    }

    fun clearPin(context: Context) {
        val prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        prefs.edit().remove(KEY_PIN_HASH).apply()
    }

    fun verifyPin(context: Context, pin: String): Boolean {
        val prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        val saved = prefs.getString(KEY_PIN_HASH, null) ?: return true
        return saved == hashPin(pin)
    }

    fun getClosingPeriods(context: Context): List<ClosingPeriod> {
        val prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        val raw = prefs.getString(KEY_CLOSING_PERIODS, "[]") ?: "[]"
        val result = mutableListOf<ClosingPeriod>()
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val idsArr = o.optJSONArray("txIds") ?: JSONArray()
                val ids = mutableListOf<Long>()
                for (j in 0 until idsArr.length()) ids.add(idsArr.getLong(j))
                result.add(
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
        } catch (_: Exception) {}
        return result
    }

    fun saveClosingPeriods(context: Context, list: List<ClosingPeriod>) {
        val arr = JSONArray()
        list.forEach { p ->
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
            arr.put(o)
        }
        val prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        prefs.edit().putString(KEY_CLOSING_PERIODS, arr.toString()).apply()
    }

    fun getClosedTxIds(context: Context): Set<Long> {
        return getClosingPeriods(context).flatMap { it.txIds }.toSet()
    }

    fun parseText(text: String): ParsedTx? {
        // 1. Tìm số tiền (hỗ trợ +/-, nhãn "Số tiền", "10,000 VND", "10.000 đ", "10 000 VND")
        val signRegex = Regex("""([+-])\s*([0-9]{1,3}(?:[.,\s][0-9]{3})+|[0-9]+)\s*(?:VND|VNĐ|đ|Đ)?""", RegexOption.IGNORE_CASE)
        val labelAmountRegex = Regex("""(?:Số tiền(?: chuyển| nhận| giao dịch)?|So tien|Tổng tiền|Amount)[:\s]*([0-9]{1,3}(?:[.,\s][0-9]{3})+|[0-9]+)\s*(?:VND|VNĐ|đ|Đ)?""", RegexOption.IGNORE_CASE)
        val plainVndRegex = Regex("""([0-9]{1,3}(?:[.,\s][0-9]{3})+|[0-9]{4,})\s*(?:VND|VNĐ|đ|Đ)\b""", RegexOption.IGNORE_CASE)
        val looseGroupedRegex = Regex("""\b([0-9]{1,3}(?:[.,][0-9]{3})+)\b""")

        val signMatch = signRegex.find(text)
        val labelMatch = labelAmountRegex.find(text)
        val plainMatch = plainVndRegex.find(text)
        val looseMatch = looseGroupedRegex.find(text)

        val rawNum: String
        val signHint: String?
        when {
            signMatch != null -> {
                signHint = signMatch.groupValues[1]
                rawNum = signMatch.groupValues[2]
            }
            labelMatch != null -> {
                signHint = null
                rawNum = labelMatch.groupValues[1]
            }
            plainMatch != null -> {
                signHint = null
                rawNum = plainMatch.groupValues[1]
            }
            looseMatch != null -> {
                signHint = null
                rawNum = looseMatch.groupValues[1]
            }
            else -> return null
        }

        val amount = rawNum.replace(".", "").replace(",", "").replace(" ", "").toLongOrNull() ?: return null
        if (amount <= 0) return null

        // 2. Xác định loại giao dịch (Nhận hay Chuyển) — hỗ trợ cả tiếng Việt không dấu
        val lower = text.lowercase(Locale.ROOT)
        val type = when {
            signHint == "+" -> "IN"
            signHint == "-" -> "OUT"
            lower.contains("chuyển") || lower.contains("chuyen tien") ||
                lower.contains("trừ") || lower.contains("thanh toán") ||
                lower.contains("tài khoản nguồn") || lower.contains("tai khoan nguon") ||
                lower.contains("tài khoản đích") || lower.contains("tai khoan dich") -> "OUT"
            lower.contains("nhận") || lower.contains("nhan tien") ||
                lower.contains("cộng") -> "IN"
            else -> "OUT"
        }

        // 3. Tìm 4 số đuôi tài khoản (ưu tiên mẫu ****8242 hoặc Tài khoản nguồn)
        val maskedAccRegex = Regex("""(?:\*{2,}|x+)\s*([0-9]{4,8})\b""", RegexOption.IGNORE_CASE)
        val fullAccRegex = Regex("""(?:Tài khoản(?: nguồn| chuyển| nhận)?|Số tài khoản|TK)[\s:|]*[A-Za-z\s*|]*([0-9]{4,20})\b""", RegexOption.IGNORE_CASE)
        val standaloneAccRegex = Regex("""(?<!\d)([0-9]{9,15})(?!\d)""")

        val accDigits = maskedAccRegex.find(text)?.groupValues?.get(1)
            ?: fullAccRegex.find(text)?.groupValues?.get(1)
            ?: standaloneAccRegex.findAll(text)
                .map { it.groupValues[1] }
                .firstOrNull { it != amount.toString() }

        val last4 = if (accDigits != null && accDigits.length >= 4) accDigits.takeLast(4) else "Khác"

        // 4. Tìm ngày giờ (hỗ trợ cả "28/12/2026 19:34" và "19:34:34, 28/12/2026" của SHB)
        val dateFirstRegex = Regex("""(\d{2}/\d{2}/\d{4})[,\s]+(\d{2}:\d{2})(?::\d{2})?""")
        val timeFirstRegex = Regex("""(\d{2}:\d{2})(?::\d{2})?[,\s]+(\d{2}/\d{2}/\d{4})""")

        val parsedTime = try {
            val fmt = SimpleDateFormat("dd/MM/yyyy HH:mm", Locale.getDefault())
            val d1 = dateFirstRegex.find(text)
            val d2 = timeFirstRegex.find(text)
            when {
                d1 != null -> fmt.parse("${d1.groupValues[1]} ${d1.groupValues[2]}")?.time
                d2 != null -> fmt.parse("${d2.groupValues[2]} ${d2.groupValues[1]}")?.time
                else -> null
            }
        } catch (_: Exception) { null }

        return ParsedTx(type, amount, last4, parsedTime)
    }

    fun computeSha256(inputStream: InputStream): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(8192)
        var read: Int
        while (inputStream.read(buffer).also { read = it } > 0) {
            digest.update(buffer, 0, read)
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    fun formatVnd(amount: Long): String {
        val nf = NumberFormat.getNumberInstance(Locale.US)
        return "${nf.format(amount)} đ"
    }

    fun saveImageFromUri(context: Context, uri: Uri, hash: String): String? {
        return try {
            val dir = File(context.filesDir, "receipts").apply { mkdirs() }
            val file = File(dir, "tx_${hash.take(12)}_${System.currentTimeMillis()}.jpg")
            context.contentResolver.openInputStream(uri)?.use { input ->
                file.outputStream().use { output -> input.copyTo(output) }
            }
            file.absolutePath
        } catch (_: Exception) { null }
    }

    fun saveBitmapToFile(context: Context, bitmap: Bitmap, hash: String): String? {
        return try {
            val dir = File(context.filesDir, "receipts").apply { mkdirs() }
            val file = File(dir, "cam_${hash.take(12)}_${System.currentTimeMillis()}.jpg")
            file.outputStream().use { output ->
                bitmap.compress(Bitmap.CompressFormat.JPEG, 90, output)
            }
            file.absolutePath
        } catch (_: Exception) { null }
    }
}
