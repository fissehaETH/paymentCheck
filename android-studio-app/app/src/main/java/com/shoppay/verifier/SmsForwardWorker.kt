package com.shoppay.verifier

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.net.UnknownHostException
import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit

data class SmsFlushResult(
    val sentCount: Int,
    val stillPendingCount: Int,
    val failedCount: Int,
    val shouldRetry: Boolean,
    val alreadyRunning: Boolean = false,
    val paused: Boolean = false
)

class SmsForwardWorker(
    appContext: Context,
    workerParams: WorkerParameters
) : CoroutineWorker(appContext, workerParams) {

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        if (!BridgeConfig.isForwardingEnabled(applicationContext)) {
            MonitorService.stop(applicationContext)
            return@withContext Result.success()
        }

        // Watchdog: keep the 24/7 foreground monitor alive and catch any missed SMS
        MonitorService.startIfEligible(applicationContext)
        SmsCatchUpScanner.scanAndQueueMissedSms(applicationContext)

        val result = flushPendingQueue(applicationContext)
        if (result.paused) {
            Result.success()
        } else if (result.shouldRetry || result.stillPendingCount > 0) {
            Result.retry()
        } else {
            Result.success()
        }
    }

    companion object {
        private const val CHANNEL_ID = "shoppay_sms_forward"
        private const val UNIQUE_FLUSH_WORK = "shoppay_pending_sms_flush"
        private const val UNIQUE_PERIODIC_FLUSH_WORK = "shoppay_periodic_sms_flush"
        private const val MAX_CONSECUTIVE_IO_ERRORS = 2
        private const val MAX_CONSECUTIVE_SERVER_ERRORS = 3

        private val flushMutex = Mutex()

        @Volatile
        var isFlushing: Boolean = false
            private set

        /**
         * Drains the encrypted pending queue immediately and safely.
         * Serialized with a Mutex so manual retries, network callbacks, and WorkManager
         * never race or send duplicate requests simultaneously.
         */
        suspend fun flushPendingQueue(context: Context): SmsFlushResult = withContext(Dispatchers.IO) {
            val appContext = context.applicationContext
            val ownerId = BridgeConfig.getUserId(appContext)
                .ifEmpty { BridgeConfig.getUserEmail(appContext) }

            if (!BridgeConfig.isForwardingEnabled(appContext)) {
                val pending = LocalDeviceStore.loadPendingForwardedMessages(appContext, ownerId).size
                return@withContext SmsFlushResult(
                    sentCount = 0,
                    stillPendingCount = pending,
                    failedCount = 0,
                    shouldRetry = false,
                    paused = true
                )
            }

            if (!flushMutex.tryLock()) {
                val pending = LocalDeviceStore.loadPendingForwardedMessages(appContext, ownerId).size
                return@withContext SmsFlushResult(
                    sentCount = 0,
                    stillPendingCount = pending,
                    failedCount = 0,
                    shouldRetry = pending > 0,
                    alreadyRunning = true
                )
            }

            isFlushing = true
            try {
                var webhookUrl = BridgeConfig.getWebhookUrl(appContext)
                var apiKey = BridgeConfig.getApiKey(appContext)
                var keyRefreshAttempted = false

                // If webhook config is missing locally, try refreshing it using the saved sign-in token
                if ((!webhookUrl.startsWith("https://") || apiKey.isEmpty()) &&
                    BridgeConfig.getAuthToken(appContext).isNotEmpty()
                ) {
                    keyRefreshAttempted = true
                    refreshWebhookKeyFromServer(appContext, ownerId)?.let { (url, key) ->
                        webhookUrl = url
                        apiKey = key
                    }
                }

                if (!webhookUrl.startsWith("https://") || apiKey.isEmpty()) {
                    val pending = LocalDeviceStore.loadPendingForwardedMessages(appContext, ownerId).size
                    if (pending > 0) {
                        BridgeConfig.recordForwardResult(
                            appContext,
                            appContext.getString(R.string.sms_waiting_signin_log),
                            DeviceTime.nowLocalIso()
                        )
                    }
                    return@withContext SmsFlushResult(
                        sentCount = 0,
                        stillPendingCount = pending,
                        failedCount = 0,
                        shouldRetry = pending > 0
                    )
                }

                var totalSent = 0
                var totalFailed = 0
                var shouldRetry = false
                var safetyPasses = 0

                while (safetyPasses < 25) {
                    safetyPasses++
                    val pendingList = LocalDeviceStore.loadPendingForwardedMessages(appContext, ownerId)
                    if (pendingList.isEmpty()) break

                    var sentAnyInPass = false
                    var consecutiveIoErrors = 0
                    var consecutiveServerErrors = 0

                    for (record in pendingList) {
                        val attemptIso = DeviceTime.nowLocalIso()
                        val outcome = sendSingleRecord(
                            appContext = appContext,
                            webhookUrl = webhookUrl,
                            apiKey = apiKey,
                            record = record
                        )

                        when (outcome) {
                            is SendOutcome.Sent -> {
                                consecutiveIoErrors = 0
                                consecutiveServerErrors = 0
                                totalSent++
                                sentAnyInPass = true
                                val detail = appContext.getString(R.string.sms_sent_detail)
                                LocalDeviceStore.updateForwardedMessageStatus(
                                    context = appContext,
                                    ownerId = ownerId,
                                    id = record.id,
                                    status = "Sent",
                                    statusDetail = detail,
                                    lastAttemptAtIso = attemptIso
                                )
                                BridgeConfig.recordForwardResult(
                                    appContext,
                                    appContext.getString(R.string.sms_sent_log, record.sender),
                                    attemptIso,
                                    succeeded = true
                                )
                                postStatusNotification(
                                    appContext,
                                    record.sender,
                                    appContext.getString(R.string.sms_notif_body)
                                )
                            }

                            is SendOutcome.Unauthorized -> {
                                // Try refreshing webhook key from server once per run and retry immediately
                                if (!keyRefreshAttempted && BridgeConfig.getAuthToken(appContext).isNotEmpty()) {
                                    keyRefreshAttempted = true
                                    val refreshed = refreshWebhookKeyFromServer(appContext, ownerId)
                                    if (refreshed != null) {
                                        webhookUrl = refreshed.first
                                        apiKey = refreshed.second
                                        val retryOutcome = sendSingleRecord(
                                            appContext = appContext,
                                            webhookUrl = webhookUrl,
                                            apiKey = apiKey,
                                            record = record
                                        )
                                        if (retryOutcome is SendOutcome.Sent) {
                                            consecutiveIoErrors = 0
                                            consecutiveServerErrors = 0
                                            totalSent++
                                            sentAnyInPass = true
                                            val detail = appContext.getString(R.string.sms_sent_detail)
                                            LocalDeviceStore.updateForwardedMessageStatus(
                                                context = appContext,
                                                ownerId = ownerId,
                                                id = record.id,
                                                status = "Sent",
                                                statusDetail = detail,
                                                lastAttemptAtIso = attemptIso
                                            )
                                            BridgeConfig.recordForwardResult(
                                                appContext,
                                                appContext.getString(R.string.sms_sent_log, record.sender),
                                                attemptIso,
                                                succeeded = true
                                            )
                                            postStatusNotification(
                                                appContext,
                                                record.sender,
                                                appContext.getString(R.string.sms_notif_body)
                                            )
                                            continue
                                        }
                                    }
                                }
                                val detail = appContext.getString(R.string.sms_retry_key_detail)
                                LocalDeviceStore.updateForwardedMessageStatus(
                                    context = appContext,
                                    ownerId = ownerId,
                                    id = record.id,
                                    status = "Pending",
                                    statusDetail = detail,
                                    lastAttemptAtIso = attemptIso
                                )
                                BridgeConfig.recordForwardResult(
                                    appContext,
                                    detail,
                                    attemptIso,
                                    succeeded = false
                                )
                                shouldRetry = true
                                break
                            }

                            is SendOutcome.PermanentReject -> {
                                consecutiveIoErrors = 0
                                consecutiveServerErrors = 0
                                totalFailed++
                                val detail = appContext.getString(
                                    R.string.sms_rejected_code_detail,
                                    outcome.httpCode
                                )
                                LocalDeviceStore.updateForwardedMessageStatus(
                                    context = appContext,
                                    ownerId = ownerId,
                                    id = record.id,
                                    status = "Failed",
                                    statusDetail = detail,
                                    lastAttemptAtIso = attemptIso
                                )
                                BridgeConfig.recordForwardResult(
                                    appContext,
                                    detail,
                                    attemptIso,
                                    succeeded = false
                                )
                                // Continue draining remaining messages!
                            }

                            is SendOutcome.RateLimited -> {
                                val detail = appContext.getString(R.string.sms_retry_busy_detail)
                                LocalDeviceStore.updateForwardedMessageStatus(
                                    context = appContext,
                                    ownerId = ownerId,
                                    id = record.id,
                                    status = "Pending",
                                    statusDetail = detail,
                                    lastAttemptAtIso = attemptIso
                                )
                                BridgeConfig.recordForwardResult(
                                    appContext,
                                    detail,
                                    attemptIso,
                                    succeeded = false
                                )
                                shouldRetry = true
                                break
                            }

                            is SendOutcome.ServerError -> {
                                consecutiveServerErrors++
                                val detail = appContext.getString(
                                    R.string.sms_retry_server_code_detail,
                                    outcome.httpCode
                                )
                                LocalDeviceStore.updateForwardedMessageStatus(
                                    context = appContext,
                                    ownerId = ownerId,
                                    id = record.id,
                                    status = "Pending",
                                    statusDetail = detail,
                                    lastAttemptAtIso = attemptIso
                                )
                                BridgeConfig.recordForwardResult(
                                    appContext,
                                    detail,
                                    attemptIso,
                                    succeeded = false
                                )
                                shouldRetry = true
                                // Do not let one failing receipt block newer receipts behind it
                                if (consecutiveServerErrors >= MAX_CONSECUTIVE_SERVER_ERRORS) {
                                    break
                                }
                            }

                            is SendOutcome.IoError -> {
                                consecutiveIoErrors++
                                val detail = appContext.getString(
                                    R.string.sms_offline_reason_detail,
                                    outcome.reason
                                )
                                LocalDeviceStore.updateForwardedMessageStatus(
                                    context = appContext,
                                    ownerId = ownerId,
                                    id = record.id,
                                    status = "Pending",
                                    statusDetail = detail,
                                    lastAttemptAtIso = attemptIso
                                )
                                BridgeConfig.recordForwardResult(
                                    appContext,
                                    appContext.getString(R.string.sms_offline_log),
                                    attemptIso,
                                    succeeded = false
                                )
                                shouldRetry = true
                                if (consecutiveIoErrors >= MAX_CONSECUTIVE_IO_ERRORS) {
                                    break
                                }
                            }
                        }
                    }

                    if (!sentAnyInPass) break
                }

                val remaining = LocalDeviceStore.loadPendingForwardedMessages(appContext, ownerId).size
                SmsFlushResult(
                    sentCount = totalSent,
                    stillPendingCount = remaining,
                    failedCount = totalFailed,
                    shouldRetry = shouldRetry || remaining > 0
                )
            } finally {
                isFlushing = false
                flushMutex.unlock()
            }
        }

        private sealed class SendOutcome {
            object Sent : SendOutcome()
            object Unauthorized : SendOutcome()
            object RateLimited : SendOutcome()
            data class PermanentReject(val httpCode: Int) : SendOutcome()
            data class ServerError(val httpCode: Int) : SendOutcome()
            data class IoError(val reason: String) : SendOutcome()
        }

        private fun sendSingleRecord(
            appContext: Context,
            webhookUrl: String,
            apiKey: String,
            record: ForwardedSmsRecord
        ): SendOutcome {
            var conn: HttpURLConnection? = null
            return try {
                val payload = JSONObject()
                    .put("clientMessageId", record.id)
                    .put("sender", record.sender)
                    .put("message", record.message)
                    .put("timestamp", record.timestampIso)
                    .put("deviceTimezone", DeviceTime.deviceTimeZoneId())
                    .toString()

                conn = (URL(webhookUrl).openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    connectTimeout = 15_000
                    readTimeout = 25_000
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json; charset=UTF-8")
                    setRequestProperty("x-api-key", apiKey)
                    setRequestProperty(BridgeConfig.CLIENT_HEADER_NAME, BridgeConfig.CLIENT_HEADER_VALUE)
                    setRequestProperty(BridgeConfig.TIMEZONE_HEADER_NAME, DeviceTime.deviceTimeZoneId())
                }

                OutputStreamWriter(conn.outputStream, StandardCharsets.UTF_8).use { writer ->
                    writer.write(payload)
                    writer.flush()
                }

                val code = conn.responseCode
                val stream = if (code in 200..299) conn.inputStream else conn.errorStream
                stream?.let {
                    BufferedReader(InputStreamReader(it, StandardCharsets.UTF_8)).use { reader ->
                        reader.readText()
                    }
                }

                when {
                    code in 200..299 -> SendOutcome.Sent
                    code == 401 -> SendOutcome.Unauthorized
                    code == 408 || code == 429 -> SendOutcome.RateLimited
                    code == 400 || code == 403 || code == 404 || code == 422 ->
                        SendOutcome.PermanentReject(code)
                    else -> SendOutcome.ServerError(code)
                }
            } catch (ex: Exception) {
                val reason = when (ex) {
                    is UnknownHostException -> appContext.getString(R.string.sms_err_dns)
                    is SocketTimeoutException -> appContext.getString(R.string.sms_err_timeout)
                    else -> appContext.getString(R.string.sms_err_network)
                }
                SendOutcome.IoError(reason)
            } finally {
                conn?.disconnect()
            }
        }

        private suspend fun refreshWebhookKeyFromServer(
            appContext: Context,
            ownerId: String
        ): Pair<String, String>? {
            return try {
                val authToken = BridgeConfig.getAuthToken(appContext)
                if (authToken.isEmpty()) return null
                val baseUrl = BridgeConfig.DEFAULT_APP_URL
                val remote = ApiClient.fetchSettings(baseUrl, authToken)
                val newKey = remote.webhookApiKey.trim()
                if (newKey.isEmpty()) return null
                val newUrl = "$baseUrl/api/webhook/sms"
                BridgeConfig.saveWebhookConfig(appContext, newUrl, newKey)
                LocalDeviceStore.saveSettings(
                    context = appContext,
                    ownerId = ownerId,
                    settings = remote,
                    pendingSync = false,
                    statusMessage = appContext.getString(R.string.sync_synced),
                    syncedAt = DeviceTime.nowLocalIso()
                )
                Pair(newUrl, newKey)
            } catch (_: Exception) {
                null
            }
        }

        private fun postStatusNotification(appContext: Context, sender: String, body: String) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                val granted = ContextCompat.checkSelfPermission(
                    appContext,
                    Manifest.permission.POST_NOTIFICATIONS
                ) == PackageManager.PERMISSION_GRANTED
                if (!granted) return
            }

            val manager =
                appContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val channel = NotificationChannel(
                CHANNEL_ID,
                appContext.getString(R.string.sms_notif_channel),
                NotificationManager.IMPORTANCE_LOW
            )
            manager.createNotificationChannel(channel)

            val hidePreview = BridgeConfig.isHideNotificationPreview(appContext)
            val title = if (hidePreview) {
                appContext.getString(R.string.sms_notif_private_title)
            } else {
                appContext.getString(R.string.sms_notif_title, sender)
            }

            val notification = NotificationCompat.Builder(appContext, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_notif_shield)
                .setContentTitle(title)
                .setContentText(body)
                .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
                .setAutoCancel(true)
                .build()

            NotificationManagerCompat.from(appContext).notify(sender.hashCode(), notification)
        }

        /**
         * Enqueues the queue flush worker.
         * Passing forceNow = true replaces any worker stuck in long exponential backoff
         * as long as no HTTP flush is actively running right now.
         */
        fun enqueueFlush(context: Context, forceNow: Boolean = false) {
            val appContext = context.applicationContext
            if (!BridgeConfig.isForwardingEnabled(appContext)) return

            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build()

            val request = OneTimeWorkRequestBuilder<SmsForwardWorker>()
                .setConstraints(constraints)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 15, TimeUnit.SECONDS)
                .build()

            val policy = if (forceNow && !isFlushing) {
                ExistingWorkPolicy.REPLACE
            } else {
                ExistingWorkPolicy.KEEP
            }

            WorkManager.getInstance(appContext)
                .enqueueUniqueWork(UNIQUE_FLUSH_WORK, policy, request)
        }

        fun cancelPendingFlush(context: Context) {
            WorkManager.getInstance(context.applicationContext)
                .cancelUniqueWork(UNIQUE_FLUSH_WORK)
        }

        fun ensurePeriodicFlush(context: Context) {
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build()

            val periodicRequest = PeriodicWorkRequestBuilder<SmsForwardWorker>(15, TimeUnit.MINUTES)
                .setConstraints(constraints)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
                .build()

            WorkManager.getInstance(context.applicationContext)
                .enqueueUniquePeriodicWork(
                    UNIQUE_PERIODIC_FLUSH_WORK,
                    ExistingPeriodicWorkPolicy.KEEP,
                    periodicRequest
                )
        }
    }
}
