package com.andy.moneytracker

import android.content.Context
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
            return Result.failure()
        }

        val db = AppDatabase.getDatabase(applicationContext)
        val allList = db.transactionDao().getAll().first()
        val initBal = ParserUtil.getInitialBalance(applicationContext)
        val periods = ParserUtil.getClosingPeriods(applicationContext)

        val res = DriveSyncManager.uploadSnapshot(applicationContext, initBal, periods, allList)
        return when {
            res.success -> Result.success()
            res.isTransient -> Result.retry()
            else -> Result.failure()
        }
    }
}
