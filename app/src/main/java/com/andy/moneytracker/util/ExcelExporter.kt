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
import java.util.Date
import java.util.Locale

object ExcelExporter {
    fun exportTransactions(context: Context, transactions: List<Transaction>) {
        if (transactions.isEmpty()) {
            Toast.makeText(context, "Chưa có dữ liệu giao dịch để xuất!", Toast.LENGTH_SHORT).show()
            return
        }
        try {
            val workbook = XSSFWorkbook()
            val periods = ParserUtil.getClosingPeriods(context)
            val closedIds = periods.flatMap { it.txIds }.toSet()
            val dateFmt = SimpleDateFormat("dd/MM/yyyy HH:mm", Locale.getDefault())
            val monthFmt = SimpleDateFormat("MM_yyyy", Locale.getDefault())

            fun writeSheet(sheetName: String, list: List<Transaction>, initBal: Long) {
                val safeName = sheetName.replace(Regex("""[:\\/*?\[\]]"""), "_").take(31)
                val sheet = workbook.createSheet(safeName)
                val header = sheet.createRow(0)
                header.createCell(0).setCellValue("ID")
                header.createCell(1).setCellValue("Loại")
                header.createCell(2).setCellValue("Số tiền (VNĐ)")
                header.createCell(3).setCellValue("4 số đuôi TK")
                header.createCell(4).setCellValue("Thời gian giao dịch")
                header.createCell(5).setCellValue("Nguồn")
                header.createCell(6).setCellValue("Nội dung")

                var totalIn = 0L
                var totalOut = 0L
                list.forEachIndexed { idx, tx ->
                    val row = sheet.createRow(idx + 1)
                    row.createCell(0).setCellValue(tx.id.toDouble())
                    row.createCell(1).setCellValue(if (tx.type == "IN") "Nhận (+)" else "Chuyển (-)")
                    row.createCell(2).setCellValue(tx.amount.toDouble())
                    row.createCell(3).setCellValue("*${tx.accountLast4}")
                    row.createCell(4).setCellValue(dateFmt.format(Date(tx.timestamp)))
                    row.createCell(5).setCellValue(tx.source)
                    row.createCell(6).setCellValue(tx.rawContent)
                    if (tx.type == "IN") totalIn += tx.amount else totalOut += tx.amount
                }

                val sumRowStart = list.size + 2
                sheet.createRow(sumRowStart).apply {
                    createCell(0).setCellValue("Tổng nhận")
                    createCell(2).setCellValue(totalIn.toDouble())
                }
                sheet.createRow(sumRowStart + 1).apply {
                    createCell(0).setCellValue("Tổng chuyển")
                    createCell(2).setCellValue(totalOut.toDouble())
                }
                sheet.createRow(sumRowStart + 2).apply {
                    createCell(0).setCellValue("Tiền điều chỉnh tay")
                    createCell(2).setCellValue(initBal.toDouble())
                }
                sheet.createRow(sumRowStart + 3).apply {
                    createCell(0).setCellValue("Số tiền còn lại")
                    createCell(2).setCellValue(((totalIn + initBal) - totalOut).toDouble())
                }
            }

            // Xuất mỗi kỳ đã chốt thành 1 sheet riêng
            periods.forEach { p ->
                val pTx = transactions.filter { p.txIds.contains(it.id) }
                writeSheet(p.name, pTx, p.initialBalance)
            }

            // Xuất kỳ hiện tại (các giao dịch chưa chốt) vào sheet mới nhất
            val activeTx = transactions.filter { !closedIds.contains(it.id) }
            val currentName = "HienTai_${monthFmt.format(Date())}"
            writeSheet(currentName, activeTx, ParserUtil.getInitialBalance(context))

            val exportDir = File(context.cacheDir, "exports").apply { mkdirs() }
            val file = File(exportDir, "ChiTieu_${SimpleDateFormat("yyyyMMdd_HHmm", Locale.getDefault()).format(Date())}.xlsx")
            FileOutputStream(file).use { workbook.write(it) }
            workbook.close()

            val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
            val shareIntent = Intent(Intent.ACTION_SEND).apply {
                type = "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            context.startActivity(Intent.createChooser(shareIntent, "Xuất file Excel (.xlsx)"))
        } catch (e: Exception) {
            Toast.makeText(context, "Lỗi xuất Excel: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }
}
