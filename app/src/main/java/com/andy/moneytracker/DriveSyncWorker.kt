package com.andy.moneytracker

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.andy.moneytracker.data.AppDatabase
import com.andy.moneytracker.util.ParserUtil
import kotlinx.coroutines.flow.first

class DriveSyncWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        if (DriveSyncManager.getRole(applicationContext) != DriveSyncManager.ROLE_OUT) {
            return Result.success()
        }
        if (!DriveSyncManager.isAutoSyncEnabled(applicationContext)) {
            return Result.success()
        }
        if (!DriveSyncManager.isDirty(applicationContext)) {
            return Result.success()
        }
        if (DriveSyncManager.getSignedInAccount(applicationContext) == null) {
            showSyncNotification(
                title = "Chưa đăng nhập Google Drive",
                message = "Mở ứng dụng và đăng nhập Google để tiếp tục đồng bộ tự động."
            )
            return Result.failure()
        }

        // Lấy rev TRƯỚC khi đọc DB để không làm mất cờ dirty nếu có biến động mới trong lúc upload
        val capturedRev = DriveSyncManager.getLocalRev(applicationContext)
        val db = AppDatabase.getDatabase(applicationContext)
        val allList = db.transactionDao().getAll().first()
        val initBal = ParserUtil.getInitialBalance(applicationContext)
        val periods = ParserUtil.getClosingPeriods(applicationContext)

        val res = DriveSyncManager.uploadSnapshot(
            context = applicationContext,
            initialBalance = initBal,
            periods = periods,
            transactions = allList,
            capturedRev = capturedRev,
            forceOverwrite = false
        )
        return when {
            res.success -> Result.success()
            res.isConflict -> {
                showSyncNotification(
                    title = "Phát hiện xung đột Google Drive",
                    message = "File trên Drive khác với máy này. Mở app để xem chi tiết và xác nhận trước khi ghi đè."
                )
                Result.failure()
            }
            res.isAuthRequired -> {
                showSyncNotification(
                    title = "Cần cấp lại quyền Google Drive",
                    message = res.message
                )
                Result.failure()
            }
            res.isTransient -> Result.retry()
            else -> Result.failure()
        }
    }

    private fun showSyncNotification(title: String, message: String) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                applicationContext,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) return
        }

        val nm = applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Trạng thái đồng bộ Drive",
            NotificationManager.IMPORTANCE_DEFAULT
        )
        nm.createNotificationChannel(channel)

        val openIntent = Intent(applicationContext, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pi = PendingIntent.getActivity(
            applicationContext,
            0,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notification = NotificationCompat.Builder(applicationContext, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentTitle(title)
            .setContentText(message)
            .setStyle(NotificationCompat.BigTextStyle().bigText(message))
            .setContentIntent(pi)
            .setAutoCancel(true)
            .build()

        runCatching {
            NotificationManagerCompat.from(applicationContext).notify(NOTIFICATION_ID, notification)
        }
    }

    companion object {
        private const val CHANNEL_ID = "drive_sync_status"
        private const val NOTIFICATION_ID = 2101
    }
}
