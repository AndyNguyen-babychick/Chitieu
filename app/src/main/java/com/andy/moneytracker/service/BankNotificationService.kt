package com.andy.moneytracker.service

import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import com.andy.moneytracker.DriveSyncManager
import com.andy.moneytracker.data.AppDatabase
import com.andy.moneytracker.data.Transaction
import com.andy.moneytracker.util.ParserUtil
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

class BankNotificationService : NotificationListenerService() {
    private val scope = CoroutineScope(Dispatchers.IO)

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        super.onNotificationPosted(sbn)
        if (sbn == null) return
        if (DriveSyncManager.getRole(applicationContext) == DriveSyncManager.ROLE_IN) return

        val allowedBanks = ParserUtil.getAllowedBanks(applicationContext)
        // Bắt buộc phải có trong danh sách đã chọn mới đọc
        if (allowedBanks.isEmpty() || !allowedBanks.contains(sbn.packageName)) return

        val extras = sbn.notification.extras
        val title = extras.getString("android.title") ?: ""
        val text = extras.getCharSequence("android.text")?.toString() ?: ""
        val fullText = "$title $text"

        val parsed = ParserUtil.parseText(fullText) ?: return

        scope.launch {
            AppDatabase.getDatabase(applicationContext).transactionDao().insert(
                Transaction(
                    type = parsed.type,
                    amount = parsed.amount,
                    accountLast4 = parsed.accountLast4,
                    bankPackage = sbn.packageName,
                    rawContent = fullText,
                    source = "NOTIFICATION",
                    imageHash = null,
                    timestamp = parsed.timestamp ?: System.currentTimeMillis()
                )
            )
            DriveSyncManager.markDirtyAndScheduleSync(applicationContext)
        }
    }
}