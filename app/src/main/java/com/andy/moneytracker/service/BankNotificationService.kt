package com.andy.moneytracker.service

import android.app.Notification
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import com.andy.moneytracker.DriveSyncManager
import com.andy.moneytracker.data.AppDatabase
import com.andy.moneytracker.data.Transaction
import com.andy.moneytracker.util.ParserUtil
import com.andy.moneytracker.util.PulseSender
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

class BankNotificationService : NotificationListenerService() {
    private val scope = CoroutineScope(Dispatchers.IO)

    companion object {
        private const val PULSE_DEDUP_WINDOW_MS = 15_000L
        private val recentPulseLock = Any()
        private val recentPulseKeys = HashMap<String, Long>()

        private fun shouldSendPulse(key: String, now: Long = System.currentTimeMillis()): Boolean {
            synchronized(recentPulseLock) {
                val iterator = recentPulseKeys.entries.iterator()
                while (iterator.hasNext()) {
                    if (now - iterator.next().value >= PULSE_DEDUP_WINDOW_MS) {
                        iterator.remove()
                    }
                }
                val lastSent = recentPulseKeys[key]
                if (lastSent != null && now - lastSent < PULSE_DEDUP_WINDOW_MS) {
                    return false
                }
                recentPulseKeys[key] = now
                return true
            }
        }
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        super.onNotificationPosted(sbn)
        if (sbn == null) return
        if ((sbn.notification.flags and Notification.FLAG_GROUP_SUMMARY) != 0) return
        if (DriveSyncManager.getRole(applicationContext) == DriveSyncManager.ROLE_IN) return

        val allowedBanks = ParserUtil.getAllowedBanks(applicationContext)
        // Bắt buộc phải có trong danh sách đã chọn mới đọc
        if (allowedBanks.isEmpty() || !allowedBanks.contains(sbn.packageName)) return

        val extras = sbn.notification.extras
        val title = extras.getString("android.title") ?: ""
        val text = extras.getCharSequence("android.text")?.toString() ?: ""
        val fullText = "$title $text"

        val parsed = ParserUtil.parseText(fullText) ?: return
        val pulseKey = "${sbn.packageName}|${parsed.type}|${parsed.amount}|${fullText.trim()}"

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
            if (shouldSendPulse(pulseKey)) {
                PulseSender.sendIfOutRole(applicationContext, parsed.type, parsed.amount)
            }
        }
    }
}