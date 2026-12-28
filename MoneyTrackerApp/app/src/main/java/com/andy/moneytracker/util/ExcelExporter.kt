package com.andy.moneytracker.util

import android.content.Context
import android.content.Intent
import android.widget.Toast
import androidx.core.content.FileProvider
import com.andy.moneytracker.data.Transaction
import org.apache.poi.xssf.usermodel.XSSFWorkbook
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.*

object ExcelExporter {
    fun exportTransactions(context: Context, list: List<Transaction>) {
        try {
            val workbook = XSSFWorkbook()
            val sheet = workbook.createSheet("ChiTieu")
            val dateFmt = SimpleDateFormat("dd/MM/yyyy HH:mm", Locale.getDefault())

            // Dòng tiêu đề
            val header = sheet.createRow(0)
            val cols = listOf("STT", "Thời gian", "Loại", "Số tiền (VNĐ)", "4 số đuôi TK", "Nguồn", "Nội dung")
            cols.forEachIndexed { idx, title -> header.createCell(idx).setCellValue(title) }

            // Dữ liệu
            list.forEachIndexed { i, tx ->
                val row = sheet.createRow(i + 1)
                row.createCell(0).setCellValue((i + 1).toDouble())
                row.createCell(1).setCellValue(dateFmt.format(Date(tx.timestamp)))
                row.createCell(2).setCellValue(if (tx.type == "IN") "Nhận tiền" else "Chuyển tiền")
                row.createCell(3).setCellValue(tx.amount.toDouble())
                row.createCell(4).setCellValue(tx.accountLast4)
                row.createCell(5).setCellValue(tx.source)
                row.createCell(6).setCellValue(tx.rawContent.replace("\n", " "))
            }

            val dir = File(context.cacheDir, "exports").apply { mkdirs() }
            val fileName = "ChiTieu_${SimpleDateFormat("yyyyMMdd_HHmm", Locale.getDefault()).format(Date())}.xlsx"
            val file = File(dir, fileName)
            FileOutputStream(file).use { workbook.write(it) }
            workbook.close()

            val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            context.startActivity(Intent.createChooser(intent, "Xuất / Chia sẻ file Excel"))
        } catch (e: Exception) {
            Toast.makeText(context, "Lỗi xuất Excel: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }
}