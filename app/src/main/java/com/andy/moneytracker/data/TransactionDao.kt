package com.andy.moneytracker.data

import androidx.room.*
import kotlinx.coroutines.flow.Flow

@Dao
interface TransactionDao {
    @Insert
    suspend fun insert(transaction: Transaction)
    
    @Update
    suspend fun update(transaction: Transaction)

    @Query("SELECT * FROM transactions WHERE type = :type ORDER BY timestamp DESC")
    fun getByType(type: String): Flow<List<Transaction>>

    @Query("SELECT * FROM transactions ORDER BY timestamp DESC")
    fun getAll(): Flow<List<Transaction>>

    @Query("SELECT EXISTS(SELECT 1 FROM transactions WHERE imageHash = :hash)")
    suspend fun isImageHashExists(hash: String): Boolean

    @Delete
    suspend fun delete(transaction: Transaction)
}
