package com.example.worker

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.pm.ServiceInfo
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.example.MainActivity
import com.example.R
import com.example.auth.MsalAuthManager
import com.example.data.local.AppDatabase
import com.example.data.local.DataStoreManager
import com.example.data.model.ConflictBehavior
import com.example.data.model.UploadJobEntity
import com.example.data.model.UploadStatus
import com.example.util.FileHelper
import com.example.util.LocaleHelper
import com.example.util.ProgressRequestBody
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import okhttp3.Callback
import okhttp3.ConnectionPool
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.InterruptedIOException
import java.io.RandomAccessFile
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

class UploadWorker(
    private val context: Context,
    workerParams: WorkerParameters
) : CoroutineWorker(context, workerParams) {

    companion object {
        private const val TAG = "UploadWorker"
        private const val CHANNEL_ID = "UploadsChannel"
        private const val CONFLICT_CHANNEL_ID = "UploadConflictsChannelV1"
        private const val NOTIFICATION_ID = 1001
        private const val CONFLICT_NOTIFICATION_ID = 1003

        // Chunk size for upload session: must be a multiple of 320 KiB (327,680 bytes)
        // 5 * 320 KiB = 1.6 MiB is an excellent responsive chunk size for mobile.
        private const val CHUNK_SIZE = 327680 * 5

        // Graph's simple PUT /content upload accepts files up to 250 MB.
        private const val SIMPLE_UPLOAD_MAX_BYTES = 250L * 1024 * 1024
    }

    /** The job was canceled or deleted from the UI while this worker was processing it. */
    private class JobNoLongerActiveException : Exception()

    private val db = AppDatabase.getDatabase(context)
    private val repository = db.uploadJobDao()
    private val dataStore = DataStoreManager(context)
    private val msalAuthManager = MsalAuthManager.getInstance(context)
    private val okHttpClient = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .callTimeout(90, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .connectionPool(ConnectionPool(5, 5, TimeUnit.MINUTES))
        .build()

    // A single PUT may carry up to 250 MB, which cannot finish within a 90 s call timeout on a
    // mobile connection. Stalls are still caught by the per-read/write timeouts.
    private val streamingClient = okHttpClient.newBuilder()
        .callTimeout(0, TimeUnit.MILLISECONDS)
        .build()

    private val notificationManager =
        context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    @Volatile
    private var textContext: Context = context

    init {
        createNotificationChannel()
    }

    override suspend fun doWork(): Result {
        // Only one worker of the unique chain runs at a time, so anything still marked
        // UPLOADING was interrupted (process death, system stop) and must be retried.
        repository.resetUploadingJobsToQueued(System.currentTimeMillis())
        if (repository.getNextQueuedJob() == null) {
            // Nothing to do (e.g. an appended request whose jobs the previous run already handled).
            return Result.success()
        }

        textContext = LocaleHelper.localizedContext(
            context,
            dataStore.appSettingsFlow.first().languageCode
        )
        // Run as Foreground Service to keep it alive
        setForeground(getForegroundInfo())

        var processedCount = 0
        while (!isStopped) {
            val queuedJob = repository.getNextQueuedJob() ?: break
            val now = System.currentTimeMillis()
            val initializingMessage = t(R.string.upload_stage_initializing)
            if (repository.claimQueuedJob(queuedJob.id, initializingMessage, now) == 0) {
                // Canceled or deleted between the query and the claim.
                continue
            }
            val job = queuedJob.copy(
                status = UploadStatus.UPLOADING,
                progress = 0,
                uploadedBytes = 0L,
                errorMessage = initializingMessage,
                updatedAt = now
            )
            processedCount++

            try {
                Log.d(TAG, "Processing job: ${job.id} - ${job.originalFileName}")
                processUpload(job)
            } catch (e: CancellationException) {
                // The worker itself was stopped (system constraint, user cancel from the
                // notification). Put the job back in the queue instead of leaving it stuck in
                // UPLOADING or wrongly marking it as failed.
                withContext(NonCancellable) {
                    repository.requeueActiveJob(job.id, System.currentTimeMillis())
                }
                throw e
            } catch (e: JobNoLongerActiveException) {
                Log.d(TAG, "Job ${job.id} was canceled or removed while uploading")
                cleanUpInactiveJob(job)
            } catch (e: Exception) {
                Log.e(TAG, "Job failed with exception: ${job.id}", e)
                val stillActive = markJobFailed(
                    job,
                    e.localizedMessage ?: e.message ?: t(R.string.error_unknown)
                )
                if (!stillActive) cleanUpInactiveJob(job)
            }

            // Small delay to prevent tight spin loops on failure
            delay(500)
        }

        // Post result summary notification
        if (processedCount > 0) {
            showSummaryNotification()
        }
        return Result.success()
    }

    private suspend fun processUpload(job: UploadJobEntity) {
        updateForegroundNotification(job, t(R.string.initializing))

        // 1. Fetch access token
        updateJobStage(job, t(R.string.upload_stage_get_token))
        val token = withTimeoutOrNull(30_000L) {
            msalAuthManager.getAccessTokenSilently(job.driveAccountId)
        }
        if (token == null) {
            val error = t(
                R.string.error_account_token_required,
                job.driveAccountLabel ?: t(R.string.no_onedrive_account_selected)
            )
            markJobFailed(job, error)
            return
        }

        val cacheFile = File(job.localCachePath)
        updateJobStage(job, t(R.string.upload_stage_checking_cache))
        if (job.localCachePath.isBlank() || !cacheFile.exists()) {
            markJobFailed(job, t(R.string.error_cache_missing))
            return
        }

        val fileLength = cacheFile.length()
        if (fileLength <= 0) {
            markJobFailed(job, t(R.string.error_cache_empty))
            return
        }

        // Read settings for behavior
        val settings = dataStore.appSettingsFlow.first()

        // 2. Resolve destination URL path
        val cleanFolder = job.targetFolder.trim('/')
        updateJobStage(job, t(R.string.upload_stage_preparing_folder))
        ensureFolderPathExists(token, cleanFolder)
        val encodedPath = buildEncodedPath(cleanFolder, job.sanitizedFileName)
        val selectedConflictBehavior = job.conflictChoice ?: settings.conflictBehavior

        if (
            settings.conflictBehavior == ConflictBehavior.ASK &&
            job.conflictChoice == null &&
            targetFileExists(token, encodedPath)
        ) {
            markJobWaitingForConflict(job)
            return
        }

        val conflictBehaviorStr = when (selectedConflictBehavior) {
            ConflictBehavior.ASK -> "fail"
            ConflictBehavior.RENAME -> "rename"
            ConflictBehavior.REPLACE -> "replace"
            ConflictBehavior.FAIL -> "fail"
        }

        // 3. Simple PUT (<= 250 MB) vs chunked upload session (> 250 MB)
        if (fileLength <= SIMPLE_UPLOAD_MAX_BYTES) {
            updateJobStage(job, t(R.string.upload_stage_graph))
            uploadSmallFile(job, token, cacheFile, encodedPath, conflictBehaviorStr)
        } else {
            updateJobStage(job, t(R.string.upload_stage_large_session))
            uploadLargeFile(job, token, cacheFile, encodedPath, conflictBehaviorStr)
        }
    }

    private suspend fun uploadSmallFile(
        job: UploadJobEntity,
        token: String,
        file: File,
        encodedPath: String,
        conflictBehavior: String
    ) {
        // PUT https://graph.microsoft.com/v1.0/me/drive/root:/folder/file:/content?@microsoft.graph.conflictBehavior=rename
        val url = "https://graph.microsoft.com/v1.0/me/drive/root:/$encodedPath:/content?@microsoft.graph.conflictBehavior=$conflictBehavior"

        val mediaType = (job.mimeType ?: "application/octet-stream").toMediaTypeOrNull()

        var lastUpdate = 0L
        val progressBody = ProgressRequestBody(file, mediaType) { written, total ->
            val rawProgress = if (total > 0L) ((written * 100) / total).toInt() else 0
            val progressPercent = rawProgress.coerceAtMost(99)
            val now = System.currentTimeMillis()
            if (now - lastUpdate > 500L) {
                lastUpdate = now
                val message = t(R.string.upload_stage_small_progress, progressPercent)
                // Runs on OkHttp's writer thread; Room uses its own executor so this cannot deadlock.
                val stillActive = runBlocking {
                    repository.updateActiveJobProgress(
                        job.id, progressPercent, written, total, message, now
                    ) > 0
                }
                if (!stillActive) {
                    // Job was canceled/deleted from the UI: abort the request body. An
                    // InterruptedIOException is not retried by OkHttp.
                    throw InterruptedIOException("Upload canceled")
                }
                updateForegroundNotification(job, message)
            }
        }

        val request = Request.Builder()
            .url(url)
            .put(progressBody)
            .addHeader("Authorization", "Bearer $token")
            .build()

        executeRequest(request, streamingClient).use { response ->
            if (response.isSuccessful) {
                val responseBody = response.body?.string()
                markJobSuccess(job, parseDriveItemName(responseBody))
            } else {
                val errorBody = response.body?.string() ?: ""
                if (conflictBehavior == "fail" && isNameConflict(response, errorBody)) {
                    markJobWaitingForConflict(job)
                } else {
                    val errorMessage = parseErrorMessage(response, errorBody)
                    markJobFailed(job, errorMessage)
                }
            }
        }
    }

    private suspend fun uploadLargeFile(
        job: UploadJobEntity,
        token: String,
        file: File,
        encodedPath: String,
        conflictBehavior: String
    ) {
        // 1. Create Upload Session
        // POST https://graph.microsoft.com/v1.0/me/drive/root:/folder/file:/createUploadSession
        val url = "https://graph.microsoft.com/v1.0/me/drive/root:/$encodedPath:/createUploadSession"
        updateForegroundNotification(job, t(R.string.upload_stage_large_session))

        val bodyJson = JSONObject().apply {
            put("item", JSONObject().apply {
                put("@microsoft.graph.conflictBehavior", conflictBehavior)
                put("name", job.sanitizedFileName)
            })
        }

        val sessionRequest = Request.Builder()
            .url(url)
            .post(bodyJson.toString().toRequestBody("application/json".toMediaTypeOrNull()))
            .addHeader("Authorization", "Bearer $token")
            .build()

        var uploadUrl: String? = null
        executeRequest(sessionRequest).use { response ->
            if (response.isSuccessful) {
                val respJson = JSONObject(response.body?.string() ?: "")
                uploadUrl = respJson.optString("uploadUrl").takeIf { it.isNotBlank() }
            } else {
                val errorBody = response.body?.string() ?: ""
                if (conflictBehavior == "fail" && isNameConflict(response, errorBody)) {
                    markJobWaitingForConflict(job)
                } else {
                    val errorMessage = t(R.string.error_session_creation, parseErrorMessage(response, errorBody))
                    markJobFailed(job, errorMessage)
                }
                return
            }
        }

        val destinationUrl = uploadUrl
        if (destinationUrl == null) {
            markJobFailed(job, t(R.string.error_upload_url_missing))
            return
        }

        // 2. Chunks Loop
        val totalBytes = file.length()
        val buffer = ByteArray(CHUNK_SIZE)
        var bytesUploaded: Long = 0
        var uploadedFileName: String? = null

        RandomAccessFile(file, "r").use { fileReader ->
            while (bytesUploaded < totalBytes) {
                fileReader.seek(bytesUploaded)
                val bytesRead = fileReader.read(buffer)
                if (bytesRead <= 0) {
                    throw IOException("Local cache file ended at $bytesUploaded of $totalBytes bytes")
                }

                val chunkStart = bytesUploaded
                val chunkEnd = bytesUploaded + bytesRead - 1

                // The upload URL is pre-authenticated; it must not carry the Authorization header.
                val chunkRequestBody = buffer.toRequestBody("application/octet-stream".toMediaTypeOrNull(), 0, bytesRead)
                val chunkRequest = Request.Builder()
                    .url(destinationUrl)
                    .put(chunkRequestBody)
                    .addHeader("Content-Range", "bytes $chunkStart-$chunkEnd/$totalBytes")
                    .build()

                executeRequest(chunkRequest).use { chunkResponse ->
                    val code = chunkResponse.code
                    if (code == 200 || code == 201 || code == 202) {
                        val responseBody = chunkResponse.body?.string()
                        if (code == 200 || code == 201) {
                            uploadedFileName = parseDriveItemName(responseBody)
                        }
                    } else {
                        val errorBody = chunkResponse.body?.string() ?: ""
                        // With conflictBehavior=fail Graph reports the name conflict when the
                        // last chunk is committed.
                        if (conflictBehavior == "fail" && isNameConflict(chunkResponse, errorBody)) {
                            markJobWaitingForConflict(job)
                        } else {
                            val chunkError = t(R.string.error_chunk_failed, chunkResponse.message, errorBody)
                            markJobFailed(job, chunkError)
                        }
                        return
                    }
                }

                bytesUploaded += bytesRead
                val rawProgress = ((bytesUploaded * 100) / totalBytes).toInt()
                val progressPercent = rawProgress.coerceAtMost(99)
                val message = if (rawProgress >= 100) {
                    t(R.string.upload_stage_finalizing)
                } else {
                    t(R.string.upload_stage_chunk_progress, progressPercent)
                }
                val stillActive = repository.updateActiveJobProgress(
                    job.id,
                    progressPercent,
                    bytesUploaded,
                    totalBytes,
                    message,
                    System.currentTimeMillis()
                ) > 0
                if (!stillActive) {
                    if (bytesUploaded < totalBytes) {
                        // Discard the partially uploaded session (best effort).
                        runCatching {
                            executeRequest(Request.Builder().url(destinationUrl).delete().build()).close()
                        }
                    }
                    throw JobNoLongerActiveException()
                }
                updateForegroundNotification(
                    job,
                    if (rawProgress >= 100) {
                        t(R.string.notification_finalizing)
                    } else {
                        t(R.string.upload_stage_chunk_progress, progressPercent)
                    }
                )
            }
        }

        // Finish
        markJobSuccess(job, uploadedFileName)
    }

    private fun buildEncodedPath(cleanFolder: String, fileName: String): String {
        return if (cleanFolder.isEmpty()) {
            FileHelper.encodeGraphPathSegment(fileName)
        } else {
            "${FileHelper.encodeGraphFolderPath(cleanFolder)}/${FileHelper.encodeGraphPathSegment(fileName)}"
        }
    }

    private suspend fun ensureFolderPathExists(token: String, cleanFolder: String) {
        val segments = cleanFolder
            .split("/")
            .map { it.trim() }
            .filter { it.isNotBlank() }

        if (segments.isEmpty()) return

        var parentPath = ""
        for (segment in segments) {
            val url = if (parentPath.isBlank()) {
                "https://graph.microsoft.com/v1.0/me/drive/root/children"
            } else {
                "https://graph.microsoft.com/v1.0/me/drive/root:/${FileHelper.encodeGraphFolderPath(parentPath)}:/children"
            }
            val bodyJson = JSONObject().apply {
                put("name", segment)
                put("folder", JSONObject())
                put("@microsoft.graph.conflictBehavior", "fail")
            }
            val request = Request.Builder()
                .url(url)
                .post(bodyJson.toString().toRequestBody("application/json".toMediaTypeOrNull()))
                .addHeader("Authorization", "Bearer $token")
                .build()

            executeRequest(request).use { response ->
                if (!response.isSuccessful && response.code != 409) {
                    val errorBody = response.body?.string() ?: ""
                    throw IllegalStateException(parseErrorMessage(response, errorBody))
                }
            }

            parentPath = if (parentPath.isBlank()) {
                segment
            } else {
                "$parentPath/$segment"
            }
        }
    }

    private suspend fun targetFileExists(token: String, encodedPath: String): Boolean {
        val request = Request.Builder()
            .url("https://graph.microsoft.com/v1.0/me/drive/root:/$encodedPath?\$select=id,name")
            .get()
            .addHeader("Authorization", "Bearer $token")
            .build()

        executeRequest(request).use { response ->
            val body = response.body?.string() ?: ""
            return when {
                response.isSuccessful -> true
                response.code == 404 -> false
                else -> throw IllegalStateException(parseErrorMessage(response, body))
            }
        }
    }

    private suspend fun markJobSuccess(job: UploadJobEntity, uploadedFileName: String?) {
        // Also applies if the user hit "cancel" after the bytes were already committed: the file
        // is on OneDrive, so the record should say so.
        repository.markActiveJobSuccess(job.id, uploadedFileName, System.currentTimeMillis())
        deleteCacheFile(job)
    }

    /** Returns false when the job is no longer active (canceled/deleted) and was left untouched. */
    private suspend fun markJobFailed(job: UploadJobEntity, error: String): Boolean {
        return repository.markActiveJobFailed(job.id, error, System.currentTimeMillis()) > 0
    }

    private suspend fun markJobWaitingForConflict(job: UploadJobEntity) {
        val updated = repository.markActiveJobWaitingConflict(
            job.id,
            t(R.string.conflict_waiting_message),
            System.currentTimeMillis()
        ) > 0
        if (updated) {
            showConflictNotification(job)
        } else {
            cleanUpInactiveJob(job)
        }
    }

    private suspend fun updateJobStage(job: UploadJobEntity, message: String) {
        if (repository.updateActiveJobStage(job.id, message, System.currentTimeMillis()) == 0) {
            throw JobNoLongerActiveException()
        }
    }

    /** Deletes the local copy of a job that was canceled or deleted while it was in flight. */
    private suspend fun cleanUpInactiveJob(job: UploadJobEntity) {
        val status = repository.getJobStatus(job.id)
        if (status == null || status == UploadStatus.CANCELED.name) {
            deleteCacheFile(job)
        }
    }

    private fun deleteCacheFile(job: UploadJobEntity) {
        if (job.localCachePath.isBlank()) return
        try {
            val file = File(job.localCachePath)
            if (file.exists()) file.delete()
        } catch (e: Exception) {
            Log.e(TAG, "Error deleting cache file", e)
        }
    }

    /**
     * Executes the request asynchronously so that stopping the worker (coroutine cancellation)
     * actually aborts the in-flight HTTP call instead of letting it run to completion.
     */
    private suspend fun executeRequest(
        request: Request,
        client: OkHttpClient = okHttpClient
    ): Response = suspendCancellableCoroutine { continuation ->
        val call = client.newCall(request)
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                continuation.resumeWithException(e)
            }

            override fun onResponse(call: Call, response: Response) {
                continuation.resume(response) { _ -> response.close() }
            }
        })
    }

    private fun parseErrorMessage(response: Response, body: String): String {
        return try {
            val obj = JSONObject(body)
            if (obj.has("error")) {
                val err = obj.getJSONObject("error")
                err.getString("message")
            } else {
                "HTTP ${response.code}: ${response.message}"
            }
        } catch (e: Exception) {
            "HTTP ${response.code}: ${response.message} (Raw: $body)"
        }
    }

    private fun isNameConflict(response: Response, body: String): Boolean {
        if (response.code != 409) return false
        return runCatching {
            val error = JSONObject(body).optJSONObject("error")
            val code = error?.optString("code").orEmpty()
            code.equals("nameAlreadyExists", ignoreCase = true) ||
                error?.optString("message").orEmpty().contains("already exists", ignoreCase = true)
        }.getOrDefault(true)
    }

    private fun parseDriveItemName(body: String?): String? {
        if (body.isNullOrBlank()) return null
        return runCatching {
            JSONObject(body).optString("name").takeIf { it.isNotBlank() }
        }.getOrNull()
    }

    // ==========================================
    // NOTIFICATION & FOREGROUND INFO MANAGEMENT
    // ==========================================

    override suspend fun getForegroundInfo(): ForegroundInfo {
        val notification = createNotification(
            t(R.string.notification_queue_initialized),
            t(R.string.notification_preparing_uploads)
        )
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ForegroundInfo(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            )
        } else {
            ForegroundInfo(NOTIFICATION_ID, notification)
        }
    }

    private fun createNotification(title: String, text: String): Notification {
        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
        }
        val pendingIntent = PendingIntent.getActivity(
            context,
            0,
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val cancelIntent = WorkManager.getInstance(context).createCancelPendingIntent(id)

        return NotificationCompat.Builder(context, CHANNEL_ID)
            .setContentTitle(title)
            .setContentText(text)
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(pendingIntent)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, t(R.string.notification_cancel), cancelIntent)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    private fun updateForegroundNotification(currentJob: UploadJobEntity, detail: String) {
        val title = t(R.string.notification_uploading_title)
        val text = t(R.string.notification_file_detail, currentJob.originalFileName, detail)
        
        val notification = createNotification(title, text)
        notificationManager.notify(NOTIFICATION_ID, notification)
    }

    private suspend fun showSummaryNotification() {
        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
        }
        val pendingIntent = PendingIntent.getActivity(
            context,
            0,
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val waitingConflictCount = repository.countWaitingConflictJobs()
        val hasWaitingConflict = waitingConflictCount > 0
        val completedNotification = NotificationCompat.Builder(
            context,
            if (hasWaitingConflict) CONFLICT_CHANNEL_ID else CHANNEL_ID
        )
            .setContentTitle(
                if (hasWaitingConflict) {
                    t(R.string.notification_conflict_title)
                } else {
                    t(R.string.notification_summary_title)
                }
            )
            .setContentText(
                if (hasWaitingConflict) {
                    t(R.string.notification_conflict_summary_text, waitingConflictCount)
                } else {
                    t(R.string.notification_summary_text)
                }
            )
            .setSmallIcon(
                if (hasWaitingConflict) {
                    android.R.drawable.stat_notify_error
                } else {
                    android.R.drawable.stat_sys_upload_done
                }
            )
            .setAutoCancel(true)
            .setContentIntent(pendingIntent)
            .setPriority(
                if (hasWaitingConflict) {
                    NotificationCompat.PRIORITY_HIGH
                } else {
                    NotificationCompat.PRIORITY_DEFAULT
                }
            )
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .apply {
                if (hasWaitingConflict) {
                    setCategory(NotificationCompat.CATEGORY_REMINDER)
                    setDefaults(NotificationCompat.DEFAULT_ALL)
                    setVibrate(longArrayOf(0, 280, 120, 280))
                }
            }
            .build()

        notificationManager.notify(NOTIFICATION_ID + 1, completedNotification)
    }

    private fun showConflictNotification(job: UploadJobEntity) {
        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
        }
        val pendingIntent = PendingIntent.getActivity(
            context,
            0,
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val text = t(R.string.notification_conflict_text, job.originalFileName)
        val notification = NotificationCompat.Builder(context, CONFLICT_CHANNEL_ID)
            .setContentTitle(t(R.string.notification_conflict_title))
            .setContentText(text)
            .setSmallIcon(android.R.drawable.stat_notify_error)
            .setAutoCancel(true)
            .setContentIntent(pendingIntent)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setDefaults(NotificationCompat.DEFAULT_ALL)
            .setVibrate(longArrayOf(0, 280, 120, 280))
            .setCategory(NotificationCompat.CATEGORY_REMINDER)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setTicker(t(R.string.notification_conflict_title))
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .build()

        notificationManager.notify(CONFLICT_NOTIFICATION_ID, notification)
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                t(R.string.notification_channel_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = t(R.string.notification_channel_desc)
            }
            notificationManager.createNotificationChannel(channel)

            val conflictChannel = NotificationChannel(
                CONFLICT_CHANNEL_ID,
                t(R.string.notification_conflict_channel_name),
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = t(R.string.notification_conflict_channel_desc)
                enableVibration(true)
                vibrationPattern = longArrayOf(0, 280, 120, 280)
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            }
            notificationManager.createNotificationChannel(conflictChannel)
        }
    }

    private fun t(resId: Int, vararg args: Any): String {
        return textContext.getString(resId, *args)
    }

}
