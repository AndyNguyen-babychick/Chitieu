package com.andy.moneytracker.util

import android.content.Context
import java.io.InputStream
import java.security.MessageDigest
import java.text.NumberFormat
import java.util.Locale

data class ParsedTx(val type: String, val amount: Long, val accountLast4: String)

object ParserUtil {
    private const val PREF_NAME = "bank_prefs"
    private const val KEY_ALLOWED_BANKS = "allowed_banks"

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

    // Bóc tách số tiền +/-, loại giao dịch và 4 số đuôi tài khoản
    fun parseText(text: String): ParsedTx? {
        val amountRegex = Regex("""([+-])\s*([0-9]{1,3}(?:[.,][0-9]{3})+|[0-9]+)\s*(?:VND|đ|Đ)?""", RegexOption.IGNORE_CASE)
        val match = amountRegex.find(text) ?: return null

        val sign = match.groupValues[1]
        val rawNum = match.groupValues[2].replace(".", "").replace(",", "")
        val amount = rawNum.toLongOrNull() ?: return null
        if (amount <= 0) return null

        val type = when {
            sign == "+" || text.contains("nhận", true) || text.contains("cộng", true) -> "IN"
            sign == "-" || text.contains("trừ", true) || text.contains("chuyển", true) -> "OUT"
            else -> if (sign == "+") "IN" else "OUT"
        }

        // Tìm 4 số đuôi tài khoản (vd: TK 1234, ****5678, x9999)
        val accRegex = Regex("""(?:TK|tài khoản|\*{2,}|x+)[\s:]*([0-9]{4})\b""", RegexOption.IGNORE_CASE)
        val last4 = accRegex.find(text)?.groupValues?.get(1) ?: "Khác"

        return ParsedTx(type, amount, last4)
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
fun saveImageFromUri(context: Context, uri: android.net.Uri, hash: String): String? {
        return try {
            val dir = java.io.File(context.filesDir, "receipts").apply { mkdirs() }
            val file = java.io.File(dir, "tx_${hash.take(12)}_${System.currentTimeMillis()}.jpg")
            context.contentResolver.openInputStream(uri)?.use { input ->
                file.outputStream().use { output -> input.copyTo(output) }
            }
            file.absolutePath
        } catch (e: Exception) {
            null
        }
    }

    fun saveBitmapToFile(context: Context, bitmap: android.graphics.Bitmap, hash: String): String? {
        return try {
            val dir = java.io.File(context.filesDir, "receipts").apply { mkdirs() }
            val file = java.io.File(dir, "cam_${hash.take(12)}_${System.currentTimeMillis()}.jpg")
            file.outputStream().use { output ->
                bitmap.compress(android.graphics.Bitmap.CompressFormat.JPEG, 90, output)
            }
            file.absolutePath
        } catch (e: Exception) {
            null
        }
    }
}
