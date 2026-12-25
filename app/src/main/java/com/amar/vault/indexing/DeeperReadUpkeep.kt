package com.amar.vault.indexing

import android.content.Context
import android.net.Uri
import android.os.SystemClock
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.amar.vault.IndexingPipeline
import com.amar.vault.VaultDatabase
import com.amar.vault.VaultLog
import com.amar.vault.vectors.TextVectorWorker
import kotlinx.coroutines.CancellationException

class DeeperReadUpkeep(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        if (ScanNow.active) return Result.success()
        reading = true
        try {
            return readWaiting()
        } finally {
            reading = false
            TextVectorWorker.changed(applicationContext)
        }
    }

    private suspend fun readWaiting(): Result {
        val app = applicationContext
        val waiting = DeeperReads.get(app)
        val checks = DeeperReads.hindiChecks(app)
        val dao = VaultDatabase.get(app).vaultDao()
        val pipeline = IndexingPipeline.getInstance(app)
        val pacer = HeatPacer.of(app, HeatPacer.IN_THE_BACKGROUND_MS)
        val started = System.currentTimeMillis()
        val until = SystemClock.elapsedRealtime() + SLICE_MS
        val tried = HashSet<String>()
        var read = 0
        var gone = 0
        var checked = 0
        var hindi = 0
        var paused = false
        lists@ for ((list, full) in listOf(waiting to true, checks to false)) {
            while (!isStopped) {
                val next = list.waiting().filterNot { it in tried }
                if (next.isEmpty()) break
                for (id in next) {
                    if (isStopped) break
                    if (ScanNow.active || SystemClock.elapsedRealtime() >= until) {
                        paused = true
                        break@lists
                    }
                    pacer.awaitCool { !isStopped }
                    if (isStopped) break
                    tried += id
                    val row = dao.getByIds(listOf(id)).firstOrNull()
                    val bitmap = row?.takeIf { it.itemType.isImage }?.let { BitmapDecoding.loadSoftware(app, Uri.parse(it.uri)) }
                    if (row == null || bitmap == null) {
                        list.mark(id, false)
                        failed -= id
                        gone++
                        continue
                    }
                    try {
                        if (full) {
                            pipeline.rereadBitmap(bitmap, row.uri, id, resumeDeferred = true)
                            read++
                        } else {
                            if (pipeline.checkHindi(bitmap, row.uri, id, row.sourceFile)) hindi++
                            checked++
                        }
                        failed -= id
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        VaultLog.w(TAG, "reading $id again failed: ${e.message}")
                        failed += id
                        // Keep the committed first pass and retry the failed read later.
                    } finally {
                        bitmap.recycle()
                    }
                }
            }
        }
        if (isStopped) return Result.retry()
        if (!paused) failed += (waiting.waiting() + checks.waiting()).filter { it in tried }
        val left = waiting.size() + checks.size()
        val summary = "$read screens read in full in ${(System.currentTimeMillis() - started) / 1000} s" +
            (if (checked > 0) "; $checked checked for Hindi, $hindi had it" else "") +
            (if (gone > 0) "; $gone no longer in the vault or on the phone" else "") +
            (if (left > 0) "; $left still waiting" else "")
        app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_REPORT, "${System.currentTimeMillis()}|$summary").apply()
        VaultLog.i(TAG, summary)
        return if (left > 0 && !paused) Result.retry() else Result.success()
    }

    companion object {
        private const val TAG = "DeeperReadUpkeep"
        private const val WORK = "deeper_read_upkeep"
        private const val PREFS = "deeper_reads"
        private const val KEY_REPORT = "last_report"
        const val SLICE_MS = 8 * 60_000L

        @Volatile
        var reading = false
            private set

        private val failed: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

        fun enqueue(context: Context) = enqueue(context, ExistingWorkPolicy.KEEP)

        fun startAfresh(context: Context) {
            if (ScanNow.active || reading) return
            val checks = DeeperReads.hindiChecks(context).waiting()
            if (expected(context).isNotEmpty() || checks.any { it !in failed }) enqueue(context, ExistingWorkPolicy.REPLACE)
        }

        fun expected(context: Context): Set<String> =
            DeeperReads.get(context).waiting().filterNotTo(HashSet()) { it in failed }

        private fun enqueue(context: Context, policy: ExistingWorkPolicy) {
            val request = OneTimeWorkRequestBuilder<DeeperReadUpkeep>()
                .setConstraints(Constraints.Builder().setRequiresCharging(true).setRequiresBatteryNotLow(true).build())
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(WORK, policy, request)
        }

        fun enqueueIfNeeded(context: Context) {
            if (DeeperReads.get(context).size() > 0 || DeeperReads.hindiChecks(context).size() > 0) enqueue(context)
        }

        fun lastReport(context: Context): Pair<Long, String>? {
            val saved = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getString(KEY_REPORT, null) ?: return null
            val at = saved.substringBefore('|').toLongOrNull() ?: return null
            return at to saved.substringAfter('|')
        }
    }
}
