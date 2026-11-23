package com.transportsense.collector.sync

import android.content.Context
import android.util.Log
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
import androidx.work.workDataOf
import com.transportsense.collector.core.Collector
import com.transportsense.collector.data.SessionRepository
import com.transportsense.collector.data.SessionSummary
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit

private const val TAG = "Sync"
private const val MAX_AUTO_ATTEMPTS = 8

/** Sessions that are finished (not the one being recorded right now). */
private fun finishedSessions(ctx: Context): List<SessionSummary> {
    val active = Collector.state.value.session?.sessionId
    return SessionRepository.load(ctx, active)
        .filter { it.sessionId != active && it.status != "recording" }
        .sortedBy { it.startWallMs }
}

/** Copies finished sessions to Documents/TransportSense. */
class ExportWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val ctx = applicationContext
        if (!SyncSettings.current(ctx).copyToDocuments) return@withContext Result.success()
        var failed = false
        for (s in finishedSessions(ctx).filter { !it.sync.exported }) {
            try {
                val path = PublicExporter.export(ctx, s.dir)
                SyncStore.update(s.dir) { it.copy(exported = true, exportPath = path, exportError = null) }
            } catch (e: Exception) {
                Log.w(TAG, "export ${s.dir.name} failed", e)
                failed = true
                SyncStore.update(s.dir) { it.copy(exportError = e.message ?: e.javaClass.simpleName) }
            }
        }
        if (failed && runAttemptCount < 3) Result.retry() else Result.success()
    }
}

/** Uploads finished sessions to the server, oldest first. */
class UploadWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val ctx = applicationContext
        val manual = inputData.getBoolean(KEY_MANUAL, false)
        val cfg = SyncSettings.current(ctx)
        if (!cfg.isServerConfigured) return@withContext Result.success()
        if (!manual && !cfg.autoUpload) return@withContext Result.success()

        val todo = finishedSessions(ctx).filter { s ->
            s.sync.uploadState != UploadState.UPLOADED &&
                (manual || (!s.sync.authError && s.sync.attempts < MAX_AUTO_ATTEMPTS))
        }
        var retry = false
        for (s in todo) {
            if (isStopped) break
            SyncStore.update(s.dir) { it.copy(uploadState = UploadState.UPLOADING) }
            try {
                Uploader.upload(ctx, s.dir, cfg)
                SyncStore.update(s.dir) {
                    it.copy(
                        uploadState = UploadState.UPLOADED, lastError = null, authError = false,
                        uploadedAtMs = System.currentTimeMillis(), attempts = it.attempts + 1,
                    )
                }
            } catch (e: UploadException) {
                Log.w(TAG, "upload ${s.dir.name}: ${e.message}")
                SyncStore.update(s.dir) {
                    it.copy(uploadState = UploadState.FAILED, lastError = e.message, authError = e.auth, attempts = it.attempts + 1)
                }
                if (e.auth) return@withContext Result.failure() // same token for all sessions – stop here
                if (e.retryable) retry = true
            } catch (e: Exception) {
                Log.w(TAG, "upload ${s.dir.name}", e)
                SyncStore.update(s.dir) {
                    it.copy(uploadState = UploadState.FAILED, lastError = e.message ?: e.javaClass.simpleName, attempts = it.attempts + 1)
                }
                retry = true
            }
        }
        if (retry && runAttemptCount < 5) Result.retry() else Result.success()
    }

    companion object {
        const val KEY_MANUAL = "manual"
    }
}

object SyncScheduler {
    private const val EXPORT = "ts-export"
    private const val UPLOAD = "ts-upload"
    private const val UPLOAD_PERIODIC = "ts-upload-periodic"

    private fun networkConstraints(cfg: SyncConfig, manual: Boolean) = Constraints.Builder()
        .setRequiredNetworkType(if (cfg.wifiOnly && !manual) NetworkType.UNMETERED else NetworkType.CONNECTED)
        .build()

    /** Called when a session ends on this phone. */
    fun onSessionFinished(ctx: Context) {
        enqueueExport(ctx)
        enqueueUpload(ctx, manual = false)
    }

    fun enqueueExport(ctx: Context) {
        if (!SyncSettings.current(ctx).copyToDocuments) return
        WorkManager.getInstance(ctx).enqueueUniqueWork(
            EXPORT, ExistingWorkPolicy.APPEND_OR_REPLACE,
            OneTimeWorkRequestBuilder<ExportWorker>().build(),
        )
    }

    fun enqueueUpload(ctx: Context, manual: Boolean) {
        val cfg = SyncSettings.current(ctx)
        if (!cfg.isServerConfigured) return
        if (!manual && !cfg.autoUpload) return
        val req = OneTimeWorkRequestBuilder<UploadWorker>()
            .setConstraints(networkConstraints(cfg, manual))
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 1, TimeUnit.MINUTES)
            .setInputData(workDataOf(UploadWorker.KEY_MANUAL to manual))
            .build()
        WorkManager.getInstance(ctx).enqueueUniqueWork(
            UPLOAD,
            if (manual) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.APPEND_OR_REPLACE,
            req,
        )
    }

    /** Hourly safety net for sessions whose upload failed or was postponed. Call after settings change. */
    fun schedulePeriodic(ctx: Context) {
        val cfg = SyncSettings.current(ctx)
        val wm = WorkManager.getInstance(ctx)
        if (!cfg.isServerConfigured || !cfg.autoUpload) {
            wm.cancelUniqueWork(UPLOAD_PERIODIC)
            return
        }
        val req = PeriodicWorkRequestBuilder<UploadWorker>(1, TimeUnit.HOURS)
            .setConstraints(networkConstraints(cfg, manual = false))
            .build()
        wm.enqueueUniquePeriodicWork(UPLOAD_PERIODIC, ExistingPeriodicWorkPolicy.UPDATE, req)
    }

    /** After the server settings changed: clear auth errors, re-plan and try again. Call off the main thread. */
    fun onSettingsChanged(ctx: Context) {
        resetFailures(ctx)
        schedulePeriodic(ctx)
        enqueueExport(ctx)
        enqueueUpload(ctx, manual = false)
    }

    /** Resets the failure counters so that automatic upload retries these sessions. */
    fun resetFailures(ctx: Context) {
        val active = Collector.state.value.session?.sessionId
        SessionRepository.load(ctx, active)
            .filter { it.sync.uploadState == UploadState.FAILED || it.sync.authError }
            .forEach { s -> SyncStore.update(s.dir) { it.copy(authError = false, attempts = 0) } }
    }
}
