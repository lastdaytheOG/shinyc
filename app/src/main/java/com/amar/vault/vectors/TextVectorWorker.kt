package com.amar.vault.vectors

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.amar.vault.VaultDatabase
import com.amar.vault.VaultLog
import com.amar.vault.indexing.DeeperReadUpkeep
import com.amar.vault.indexing.ScanNow
import com.amar.vault.photos.photoSearchOf
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** At most one waiting successor per process. A late callback must not clear its successor. */
internal class PendingVectorWork {
    private var waiting: UUID? = null

    @Synchronized
    fun reserve(): UUID? {
        if (waiting != null) return null
        return UUID.randomUUID().also { waiting = it }
    }

    @Synchronized
    fun release(id: UUID) {
        if (waiting == id) waiting = null
    }
}

class TextVectorWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {

    // The charging and immediate chains use different WorkManager names but
    // consume the same missing rows. Never encode the same snapshot in parallel.
    override suspend fun doWork(): Result = try {
        drain.withLock { process() }
    } finally {
        if (!isStopped) DeeperReadUpkeep.startAfresh(applicationContext)
    }

    private suspend fun process(): Result {
        val app = applicationContext
        // Release the pending slot before reading the database. A commit racing the
        // last SELECT is then guaranteed a successor, even if this pass misses it.
        signals.release(id)
        val audit = auditOwed.getAndSet(false) || !inputData.getBoolean(KEY_INCREMENTAL, false)
        if (waitsForScan(audit)) return Result.success()
        val search = photoSearchOf(app)
        if (!search.isReady || !search.install()) return Result.success()
        val indexer = TextVectorIndexer(VaultDatabase.get(app), search)
        val all = inputData.getBoolean(KEY_ALL, false)
        if (DeviceTier.tier(app, true) == SearchTier.CORE) return Result.success()
        DeviceTier.measureOnce(app, search)
        if (Pacing.tooHot(app) || Pacing.saver(app)) {
            enqueueLater(app)
            return Result.success()
        }
        val until = SystemClock.elapsedRealtime() + DeeperReadUpkeep.SLICE_MS
        val over = { SystemClock.elapsedRealtime() >= until }
        val hold = if (Pacing.charging(app)) DeeperReadUpkeep.expected(app) else emptySet()
        val first = indexer.run(1, audit = audit, hold = hold, shouldStop = { isStopped || ScanNow.active || over() || Pacing.tooHot(app) }) { done, left ->
            setProgress(workDataOf(KEY_DONE to done, KEY_LEFT to left, KEY_TIER to 1))
        }
        if (first.remaining < 0 || isStopped || waitsForScan(audit)) return Result.success()
        if (first.remaining > 0) {
            // New items can arrive while a snapshot is being embedded. They need a
            // normal follow-up, not the two-minute thermal/model-error delay.
            if (first.embedded > 0 && !Pacing.tooHot(app)) changed(app, holdable = true) else enqueueLater(app)
            return Result.success()
        }
        if (!all && !DeviceTier.embedsEveryPiece(app)) return Result.success()
        if (!all && !Pacing.charging(app)) {
            enqueueOnCharge(app)
            return Result.success()
        }
        val second = indexer.run(2, audit = false, hold = hold, shouldStop = { isStopped || ScanNow.active || over() || Pacing.tooHot(app) || (!all && !Pacing.charging(app)) }) { done, left ->
            setProgress(workDataOf(KEY_DONE to done, KEY_LEFT to left, KEY_TIER to 2))
        }
        if (waitsForScan(audit)) return Result.success()
        if (second.remaining > 0 && !isStopped) {
            when {
                !all && !Pacing.charging(app) -> enqueueOnCharge(app)
                !all && second.embedded > 0 && !Pacing.tooHot(app) -> changed(app, holdable = true)
                else -> enqueueLater(app)
            }
        } else if (second.remaining == 0 && second.held == 0 && audit) {
            val model = search.textModelId
            if (model != null) {
                val dropped = VaultDatabase.get(app).textVectorDao().deleteAllBut(model)
                if (dropped > 0) VaultLog.i(TAG, "dropped $dropped vectors of an earlier text model")
            }
            indexer.refreshCoverage()
        }
        return Result.success()
    }

    private fun waitsForScan(audit: Boolean): Boolean {
        if (!ScanNow.active) return false
        if (audit) auditOwed.set(true)
        return true
    }

    companion object {
        private const val TAG = "TextVectorWorker"
        const val WORK_NAME = "text_vectors"
        const val WORK_ON_CHARGE = "text_vectors_on_charge"
        const val KEY_DONE = "done"
        const val KEY_LEFT = "left"
        const val KEY_TIER = "tier"
        const val KEY_ALL = "all"
        private const val KEY_INCREMENTAL = "incremental"
        private val drain = Mutex()
        private val signals = PendingVectorWork()
        private const val HOLD_AT_MOST = 1024
        private val heldBack = AtomicInteger()
        private val auditOwed = AtomicBoolean()

        // IndexPersister invalidates the previous vector in the row's write transaction.
        // The missing vectors are the durable queue. One signal covers all the writes
        // up to the next worker start. A process restart always schedules a full audit.
        fun changed(context: Context, holdable: Boolean = false) {
            if (ScanNow.active) return
            if (holdable && DeeperReadUpkeep.reading &&
                heldBack.incrementAndGet() < HOLD_AT_MOST) return
            heldBack.set(0)
            val id = signals.reserve() ?: return
            try {
                val request = OneTimeWorkRequestBuilder<TextVectorWorker>()
                    .setId(id)
                    .setConstraints(Constraints.Builder().setRequiresBatteryNotLow(true).build())
                    .setInputData(workDataOf(KEY_INCREMENTAL to true))
                    .setInitialDelay(2, TimeUnit.SECONDS)
                    .build()
                val result = WorkManager.getInstance(context)
                    .enqueueUniqueWork(WORK_NAME, ExistingWorkPolicy.APPEND_OR_REPLACE, request).result
                result.addListener({
                    if (runCatching { result.get() }.isFailure) signals.release(id)
                }, { command -> command.run() })
            } catch (e: IllegalStateException) {
                signals.release(id)
                // The image/document is already committed. Startup also drains missing rows.
                VaultLog.w(TAG, "Could not schedule the vector pass: ${e.message}")
            }
        }

        fun enqueue(context: Context, all: Boolean = false) {
            val request = OneTimeWorkRequestBuilder<TextVectorWorker>()
                .setConstraints(Constraints.Builder().setRequiresBatteryNotLow(true).build())
                .setInputData(workDataOf(KEY_ALL to all))
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(WORK_NAME, ExistingWorkPolicy.APPEND_OR_REPLACE, request)
        }

        private fun enqueueLater(context: Context) {
            val request = OneTimeWorkRequestBuilder<TextVectorWorker>()
                .setConstraints(Constraints.Builder().setRequiresBatteryNotLow(true).build())
                .setInitialDelay(2, TimeUnit.MINUTES)
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(WORK_NAME, ExistingWorkPolicy.APPEND_OR_REPLACE, request)
        }

        private fun enqueueOnCharge(context: Context) {
            val request = OneTimeWorkRequestBuilder<TextVectorWorker>()
                .setConstraints(Constraints.Builder().setRequiresCharging(true).setRequiresBatteryNotLow(true).build())
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(WORK_ON_CHARGE, ExistingWorkPolicy.KEEP, request)
        }
    }
}

object Pacing {
    fun charging(context: Context): Boolean {
        val status = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            ?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        return status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL
    }

    fun saver(context: Context): Boolean =
        (context.getSystemService(Context.POWER_SERVICE) as? PowerManager)?.isPowerSaveMode == true

    fun tooHot(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return false
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return false
        return pm.currentThermalStatus >= PowerManager.THERMAL_STATUS_MODERATE
    }
}
