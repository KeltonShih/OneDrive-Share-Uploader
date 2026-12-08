package com.example.data.local

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import com.example.data.model.UploadJobEntity
import kotlinx.coroutines.flow.Flow

@Dao
interface UploadJobDao {

    @Query("""
        SELECT * FROM upload_jobs 
        ORDER BY createdAt DESC
    """)
    fun getAllJobsFlow(): Flow<List<UploadJobEntity>>

    @Query("""
        SELECT * FROM upload_jobs 
        WHERE status IN ('SUCCESS', 'CANCELED') AND completedAt IS NOT NULL 
        ORDER BY completedAt DESC
    """)
    fun getHistoryFlow(): Flow<List<UploadJobEntity>>

    @Query("SELECT * FROM upload_jobs WHERE id = :id")
    suspend fun getJobById(id: String): UploadJobEntity?

    @Query("SELECT * FROM upload_jobs WHERE status = 'QUEUED' ORDER BY createdAt ASC LIMIT 1")
    suspend fun getNextQueuedJob(): UploadJobEntity?

    @Query("SELECT COUNT(*) FROM upload_jobs WHERE status = 'WAITING_CONFLICT'")
    suspend fun countWaitingConflictJobs(): Int

    @Query("UPDATE upload_jobs SET status = 'QUEUED', updatedAt = :now WHERE status = 'UPLOADING'")
    suspend fun resetUploadingJobsToQueued(now: Long)

    /**
     * Atomically moves a QUEUED job to UPLOADING. Returns 0 when the job was canceled,
     * deleted or picked up elsewhere in the meantime.
     */
    @Query("""
        UPDATE upload_jobs
        SET status = 'UPLOADING',
            progress = 0,
            uploadedBytes = 0,
            errorMessage = :message,
            updatedAt = :now
        WHERE id = :id AND status = 'QUEUED'
    """)
    suspend fun claimQueuedJob(id: String, message: String, now: Long): Int

    @Query("SELECT status FROM upload_jobs WHERE id = :id")
    suspend fun getJobStatus(id: String): String?

    /**
     * Progress/stage update that only applies while the job is still UPLOADING, so a
     * cancel or delete issued from the UI is never overwritten by the worker.
     */
    @Query("""
        UPDATE upload_jobs
        SET progress = :progress,
            uploadedBytes = :uploadedBytes,
            totalBytes = :totalBytes,
            errorMessage = :message,
            updatedAt = :now
        WHERE id = :id AND status = 'UPLOADING'
    """)
    suspend fun updateActiveJobProgress(
        id: String,
        progress: Int,
        uploadedBytes: Long,
        totalBytes: Long,
        message: String?,
        now: Long
    ): Int

    @Query("""
        UPDATE upload_jobs
        SET errorMessage = :message,
            updatedAt = :now
        WHERE id = :id AND status = 'UPLOADING'
    """)
    suspend fun updateActiveJobStage(id: String, message: String, now: Long): Int

    @Query("""
        UPDATE upload_jobs
        SET status = 'SUCCESS',
            progress = 100,
            errorMessage = NULL,
            uploadedFileName = COALESCE(:uploadedFileName, uploadedFileName),
            updatedAt = :now,
            completedAt = :now
        WHERE id = :id AND status IN ('UPLOADING', 'CANCELED')
    """)
    suspend fun markActiveJobSuccess(id: String, uploadedFileName: String?, now: Long): Int

    @Query("""
        UPDATE upload_jobs
        SET status = 'FAILED',
            errorMessage = :message,
            retryCount = retryCount + 1,
            updatedAt = :now,
            completedAt = NULL
        WHERE id = :id AND status = 'UPLOADING'
    """)
    suspend fun markActiveJobFailed(id: String, message: String, now: Long): Int

    @Query("""
        UPDATE upload_jobs
        SET status = 'WAITING_CONFLICT',
            progress = 0,
            uploadedBytes = 0,
            errorMessage = :message,
            updatedAt = :now,
            completedAt = NULL
        WHERE id = :id AND status = 'UPLOADING'
    """)
    suspend fun markActiveJobWaitingConflict(id: String, message: String, now: Long): Int

    @Query("""
        UPDATE upload_jobs
        SET status = 'QUEUED',
            updatedAt = :now
        WHERE id = :id AND status = 'UPLOADING'
    """)
    suspend fun requeueActiveJob(id: String, now: Long): Int

    @Query("""
        UPDATE upload_jobs
        SET status = 'CANCELED',
            errorMessage = :message,
            updatedAt = :now,
            completedAt = :now
        WHERE id = :id
    """)
    suspend fun markJobCanceled(id: String, message: String, now: Long)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertJob(job: UploadJobEntity)

    @Update
    suspend fun updateJob(job: UploadJobEntity)

    @Query("DELETE FROM upload_jobs WHERE id = :id")
    suspend fun deleteJobById(id: String)

    @Query("DELETE FROM upload_jobs WHERE status IN ('SUCCESS', 'CANCELED')")
    suspend fun clearHistory()
}
