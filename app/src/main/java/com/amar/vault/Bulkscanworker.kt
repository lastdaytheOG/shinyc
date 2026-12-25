package com.amar.vault

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.ServiceInfo
import android.graphics.BitmapFactory
import android.os.Build
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.hilt.work.HiltWorker
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.amar.vault.indexing.DecodeAhead
import com.amar.vault.indexing.DiscoveryEngine
import com.amar.vault.indexing.DiscoverySpec
import com.amar.vault.indexing.FixedBatchPolicy
import com.amar.vault.indexing.HeatPacer
import com.amar.vault.indexing.ScanNow
import com.amar.vault.vectors.TextVectorWorker
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext

/**
 * Background worker that bulk-indexes photos from user-selected folders.
 *
 * Features:
 * - Thermal-aware batching: burst 8 photos → pause 2s while the phone is warm → repeat
 * - Persistent notification with progress
 * - Resumable: pictures that have been read to the end, and not changed since, are not touched
 * - WorkManager guarantees completion even if app is killed
 */
@HiltWorker
class BulkScanWorker @dagger.assisted.AssistedInject constructor(
    @dagger.assisted.Assisted context: Context,
    @dagger.assisted.Assisted params: WorkerParameters,
    private val engine: DiscoveryEngine,
    private val pipeline: IndexingPipeline,
    private val health: IndexHealthState,
) : CoroutineWorker(context, params) {

    companion object {
        private const val TAG = "BulkScanWorker"
        private const val CHANNEL_ID = "bulk_scan"
        private const val NOTIFICATION_ID = 9001
        // Burst size + cooldown are centralized in VaultConfig.Indexing (same values).

        /** A notification and a progress record cost a trip to the system and a database write. */
        private const val PROGRESS_EVERY_MS = 1000L
        private const val ROOM_AHEAD = 512L * 1024 * 1024

        /** Enqueue a bulk scan. Safe to call multiple times — WorkManager deduplicates. */
        fun enqueue(context: Context) {
            val request = OneTimeWorkRequestBuilder<BulkScanWorker>()
                .addTag("bulk_scan")
                .build()
            WorkManager.getInstance(context)
                .enqueueUniqueWork("bulk_scan", androidx.work.ExistingWorkPolicy.KEEP, request)
        }

        private const val KEY_AGAIN = "read_again"

        fun enqueueAfterCurrent(context: Context, again: Boolean = false) {
            val request = OneTimeWorkRequestBuilder<BulkScanWorker>()
                .addTag("bulk_scan")
                .setInputData(workDataOf(KEY_AGAIN to again))
                .build()
            WorkManager.getInstance(context)
                .enqueueUniqueWork("bulk_scan", androidx.work.ExistingWorkPolicy.APPEND_OR_REPLACE, request)
        }

        data class Progress(val current: Int, val total: Int)

        fun progress(context: Context): Flow<Progress?> =
            WorkManager.getInstance(context).getWorkInfosForUniqueWorkFlow("bulk_scan").map { infos ->
                val running = infos.firstOrNull { it.state == WorkInfo.State.RUNNING }
                when {
                    running != null -> Progress(running.progress.getInt("current", 0), running.progress.getInt("total", 0))
                    infos.any { it.state == WorkInfo.State.ENQUEUED || it.state == WorkInfo.State.BLOCKED } -> Progress(0, 0)
                    else -> null
                }
            }

        /** Check if a bulk scan is currently running. */
        fun isRunning(context: Context): Boolean {
            val infos = WorkManager.getInstance(context)
                .getWorkInfosByTag("bulk_scan").get()
            return infos.any { it.state == WorkInfo.State.RUNNING }
        }
    }

    override suspend fun getForegroundInfo(): ForegroundInfo {
        createNotificationChannel()
        return buildForegroundInfo(0, 0, 0)
    }

    override suspend fun doWork(): Result =
        ScanNow.during(after = { TextVectorWorker.changed(applicationContext) }) { scan() }

    private fun hasRoomAhead(): Boolean {
        val memory = android.app.ActivityManager.MemoryInfo()
        applicationContext.getSystemService(android.app.ActivityManager::class.java)?.getMemoryInfo(memory) ?: return false
        return !memory.lowMemory && memory.availMem - memory.threshold > ROOM_AHEAD
    }

    private suspend fun scan(): Result = withContext(Dispatchers.IO) {
        try {
            createNotificationChannel()
            health.beginIndexingSession()
            val prefs = ScanPreferences.prefsFlow(applicationContext).first()
            val folders = prefs.foldersToScan()

            // Bulk scope: all volumes and user-selected folders. A picture is skipped by what has
            // been read (DiscoveryEngine.toRead); one that is new to the vault still goes through
            // the pipeline's own pHash check.
            val spec = DiscoverySpec(
                mediaScope = DiscoverySpec.MediaScope.ALL_VOLUMES,
                folders = folders,
                sinceEpochSeconds = null,
                dedupAgainstIndexed = false,
            )
            val toRead = engine.toRead(spec, again = inputData.getBoolean(KEY_AGAIN, false))
            val uris = toRead.map { it.uri }

            Log.d(TAG, "Starting bulk scan: ${uris.size} photos from ${folders.size} folders")

            if (uris.isEmpty()) {
                ScanPreferences.markInitialScanDone(applicationContext)
                health.endIndexingSession()
                return@withContext Result.success()
            }

            var indexed = 0
            var skipped = 0

            // 8-photo bursts with a 2s cool-down between them while the phone is warm (skipped after the final burst).
            var lastProgress = 0L
            val ahead = DecodeAhead<android.net.Uri, android.graphics.Bitmap>(this, ::hasRoomAhead) { uri ->
                com.amar.vault.indexing.BitmapDecoding.decodeStreamBounded(
                    openStream = { applicationContext.contentResolver.openInputStream(uri) }
                )
            }
            val outcome = engine.process(
                candidates = uris,
                policy = FixedBatchPolicy(VaultConfig.Indexing.BATCH_SIZE),
                isActive = { !isStopped },
                pacer = HeatPacer.of(applicationContext, HeatPacer.WHILE_SCANNING_MS),
                indexOne = { i, total, photoUri ->
                    val now = SystemClock.elapsedRealtime()
                    val report = i == 0 || now - lastProgress >= PROGRESS_EVERY_MS
                    if (report) {
                        lastProgress = now
                        setForeground(buildForegroundInfo(i + 1, total, indexed))
                    }

                    try {
                        val asked = SystemClock.elapsedRealtime()
                        val bitmap = ahead.take(photoUri)
                        IndexMetrics.recordDuration(IndexMetrics.Timing.INDEX_DECODE_WAIT, SystemClock.elapsedRealtime() - asked)
                        ahead.start(uris.getOrNull(i + 1))
                        if (bitmap != null) {
                            val stored = toRead[i].storedId
                            if (stored != null) pipeline.indexChanged(bitmap, photoUri.toString(), stored)
                            else pipeline.indexBitmap(bitmap, photoUri.toString())
                            bitmap.recycle()
                            indexed++
                        } else {
                            skipped++
                        }
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        IndexMetrics.increment(IndexMetrics.Event.INDEX_FAILURE)
                        Log.w(TAG, "Failed to index $photoUri: ${e.message}")
                        skipped++
                    } catch (e: OutOfMemoryError) {
                        // A picture too big for the phone is one picture left out, not a scan that
                        // stops at it every time it is started again.
                        IndexMetrics.increment(IndexMetrics.Event.INDEX_FAILURE)
                        Log.w(TAG, "Not enough memory to read $photoUri")
                        skipped++
                    }

                    if (report) {
                        setProgress(workDataOf(
                            "current" to (i + 1),
                            "total" to total,
                            "indexed" to indexed,
                        ))
                    }
                },
            )

            // Cancelled mid-run → fail fast, skipping finalization (unchanged: was an early return
            // on isStopped, leaving the indexing session open for next-launch reconciliation).
            if (outcome.cancelled) return@withContext Result.failure()

            ScanPreferences.markInitialScanDone(applicationContext)
            health.endIndexingSession()
            Log.d(TAG, "Bulk scan complete: $indexed indexed, $skipped skipped out of ${uris.size}")

            // Final notification
            val nm = applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.notify(NOTIFICATION_ID, NotificationCompat.Builder(applicationContext, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_menu_gallery)
                .setContentTitle("Scan Complete")
                .setContentText("$indexed photos indexed")
                .setAutoCancel(true)
                .build())

            Result.success(workDataOf("indexed" to indexed, "total" to uris.size))
        } catch (e: Exception) {
            IndexMetrics.increment(IndexMetrics.Event.INDEX_RETRY)
            // Leave the indexing session marked open so reconciliation runs next launch.
            Log.e(TAG, "Bulk scan failed", e)
            Result.retry()
        }
    }

    private fun buildForegroundInfo(current: Int, total: Int, indexed: Int): ForegroundInfo {
        val notification = NotificationCompat.Builder(applicationContext, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_gallery)
            .setContentTitle("Scanning Photos")
            .setContentText(if (total > 0) "$current of $total ($indexed indexed)" else "Preparing scan...")
            .setProgress(total, current, total == 0)
            .setOngoing(true)
            .setSilent(true)
            .build()

        // Android 10+ (Q) requires explicit foreground service type
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ForegroundInfo(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
            )
        } else {
            ForegroundInfo(NOTIFICATION_ID, notification)
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Photo Scanning",
                NotificationManager.IMPORTANCE_LOW,
            ).apply { description = "Shows progress while scanning your photos" }
            val nm = applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(channel)
        }
    }
}