package com.andy.moneytracker.util

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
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

object ParserUtil {
    private const val PREF_NAME = "bank_prefs"
    private const val KEY_ALLOWED_BANKS = "allowed_banks"

    fun getAllowedBanks(context: Context): Set<String> {
        val prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        return prefs.getStringSet(KEY_ALLOWED_BANKS, emptySet()) ?: emptySet()
    }

    fun toggleBank(context: Context, packageName: String, enabled: Boolean) {
        private const val KEY_INITIAL_BALANCE = "initial_balance"

    fun getInitialBalance(context: Context): Long {
        val prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        return prefs.getLong(KEY_INITIAL_BALANCE, 0L)
    }

    fun setInitialBalance(context: Context, amount: Long) {
        val prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        prefs.edit().putLong(KEY_INITIAL_BALANCE, amount).apply()
    }
        val prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        val current = getAllowedBanks(context).toMutableSet()
        if (enabled) current.add(packageName) else current.remove(packageName)
        prefs.edit().putStringSet(KEY_ALLOWED_BANKS, current).apply()
    }

    fun parseText(text: String): ParsedTx? {
        // 1. Tìm số tiền (hỗ trợ cả có +/- và không có +/- như "1,421,000 VND")
        val signRegex = Regex("""([+-])\s*([0-9]{1,3}(?:[.,][0-9]{3})+|[0-9]+)\s*(?:VND|đ|Đ)?""", RegexOption.IGNORE_CASE)
        val labelAmountRegex = Regex("""(?:Số tiền(?: chuyển| nhận| giao dịch)?|Tổng tiền|Amount)[:\s]*([0-9]{1,3}(?:[.,][0-9]{3})+|[0-9]+)\s*(?:VND|VNĐ|đ|Đ)?""", RegexOption.IGNORE_CASE)
        val plainVndRegex = Regex("""([0-9]{1,3}(?:[.,][0-9]{3})+)\s*(?:VND|VNĐ|đ|Đ)""", RegexOption.IGNORE_CASE)

        val signMatch = signRegex.find(text)
        val labelMatch = labelAmountRegex.find(text)
        val plainMatch = plainVndRegex.find(text)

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
            else -> return null
        }

        val amount = rawNum.replace(".", "").replace(",", "").toLongOrNull() ?: return null
        if (amount <= 0) return null

        // 2. Xác định loại giao dịch (Nhận hay Chuyển)
        val type = when {
            signHint == "+" -> "IN"
            signHint == "-" -> "OUT"
            text.contains("chuyển", true) || text.contains("trừ", true) || text.contains("thanh toán", true) -> "OUT"
            text.contains("nhận", true) || text.contains("cộng", true) -> "IN"
            else -> "OUT"
        }

        // 3. Tìm 4 số đuôi tài khoản
        val fullAccRegex = Regex("""(?:Tài khoản(?: chuyển| nhận)?|Số tài khoản|TK|\*{2,}|x+)[\s:]*([0-9]{4,20})\b""", RegexOption.IGNORE_CASE)
        val rawAccMatch = fullAccRegex.find(text)?.groupValues?.get(1)

        // Fallback khi ML Kit đọc tách 2 cột (như bill HDBank/Timo): tìm dãy 9-15 chữ số đứng riêng
        val standaloneAccRegex = Regex("""(?<!\d)([0-9]{9,15})(?!\d)""")
        val fallbackAcc = standaloneAccRegex.findAll(text)
            .map { it.groupValues[1] }
            .firstOrNull { digits ->
                // Tránh nhầm với số tiền vừa bóc được
                digits != amount.toString()
            }

        val accDigits = rawAccMatch ?: fallbackAcc
        val last4 = if (accDigits != null && accDigits.length >= 4) accDigits.takeLast(4) else "Khác"
        
        // 4. Tìm ngày giờ giao dịch (vd: 18/12/2026 11:05)
        val dateRegex = Regex("""(\d{2}/\d{2}/\d{4})\s+(\d{2}:\d{2})""")
        val dateMatch = dateRegex.find(text)
        val parsedTime = if (dateMatch != null) {
            try {
                val fmt = SimpleDateFormat("dd/MM/yyyy HH:mm", Locale.getDefault())
                fmt.parse("${dateMatch.groupValues[1]} ${dateMatch.groupValues[2]}")?.time
            } catch (e: Exception) {
                null
            }
        } else null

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
        val nf = NumberFormat.getNumberInstance(Locale("vi", "VN"))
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
        } catch (e: Exception) {
            null
        }
    }

    fun saveBitmapToFile(context: Context, bitmap: Bitmap, hash: String): String? {
        return try {
            val dir = File(context.filesDir, "receipts").apply { mkdirs() }
            val file = File(dir, "cam_${hash.take(12)}_${System.currentTimeMillis()}.jpg")
            file.outputStream().use { output ->
                bitmap.compress(Bitmap.CompressFormat.JPEG, 90, output)
            }
            file.absolutePath
        } catch (e: Exception) {
            null
        }
    }
}