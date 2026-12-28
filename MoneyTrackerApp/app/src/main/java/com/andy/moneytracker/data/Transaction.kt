package com.andy.moneytracker.data

import androidx.room.Entity
import androidx.room.PrimaryKey

@Entity(tableName = "transactions")
data class Transaction(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val type: String,          // "IN" (Nhận) hoặc "OUT" (Chuyển)
    val amount: Long,          // Số tiền (VNĐ)
    val accountLast4: String,  // 4 số đuôi tài khoản để gom nhóm
    val bankPackage: String,   // Package app ngân hàng hoặc "OCR_IMAGE"
    val rawContent: String,    // Nội dung gốc
    val source: String,        // "NOTIFICATION", "IMAGE_SHARE", "CAMERA"
    val imageHash: String?,    // SHA-256 hash của ảnh để chống trùng lặp
    val imagePath: String? = null, // Đường dẫn lưu ảnh bill trong máy
    val timestamp: Long = System.currentTimeMillis()
)