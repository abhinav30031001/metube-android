package com.metube.player.studio

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * Process-level singleton coordinator for VideoLimit Studio exports & bulk jobs.
 * Survives ViewModel clearing and app swipe-away when paired with StudioExportService.
 */
object StudioExportCoordinator {

    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var activeJob: Job? = null

    @Volatile
    private var bulkJob: Job? = null

    private val _isRunning = MutableStateFlow(false)
    val isRunning = _isRunning.asStateFlow()

    private val _label = MutableStateFlow("")
    val label = _label.asStateFlow()

    private val _progress = MutableStateFlow(0f)
    val progress = _progress.asStateFlow()

    fun shouldUseForegroundService(
        clipDurMs: Long,
        needsTranscode: Boolean,
        maxHeight: Int,
        isBulk: Boolean
    ): Boolean {
        return isBulk || needsTranscode || maxHeight >= 1440 || clipDurMs > 30_000L
    }

    @Volatile
    private var activeUsesFgs: Boolean = false

    private fun updateRunningAndServiceLocked(appCtx: Context) {
        val activeAlive = activeJob?.isActive == true
        val bulkAlive = bulkJob?.isActive == true
        _isRunning.value = activeAlive || bulkAlive
        if (!bulkAlive && !(activeAlive && activeUsesFgs)) {
            StudioExportService.stop(appCtx)
        }
    }

    fun launchExport(
        context: Context,
        useForegroundService: Boolean,
        initialLabel: String,
        block: suspend CoroutineScope.() -> Unit
    ): Job {
        val appCtx = context.applicationContext
        lateinit var thisJob: Job
        synchronized(this) {
            activeJob?.cancel()
            activeUsesFgs = useForegroundService
            _isRunning.value = true
            _label.value = initialLabel
            _progress.value = 0.02f
            if (useForegroundService) {
                StudioExportService.start(appCtx, initialLabel)
            }
            thisJob = scope.launch(start = CoroutineStart.LAZY) {
                try {
                    block()
                } finally {
                    synchronized(this@StudioExportCoordinator) {
                        if (activeJob === thisJob) {
                            activeJob = null
                            activeUsesFgs = false
                        }
                        updateRunningAndServiceLocked(appCtx)
                    }
                }
            }
            activeJob = thisJob
        }
        thisJob.start()
        return thisJob
    }

    fun launchBulk(
        context: Context,
        initialLabel: String,
        block: suspend CoroutineScope.() -> Unit
    ): Job {
        val appCtx = context.applicationContext
        lateinit var thisJob: Job
        synchronized(this) {
            bulkJob?.cancel()
            _isRunning.value = true
            _label.value = initialLabel
            _progress.value = 0.02f
            StudioExportService.start(appCtx, initialLabel)
            thisJob = scope.launch(start = CoroutineStart.LAZY) {
                try {
                    block()
                } finally {
                    synchronized(this@StudioExportCoordinator) {
                        if (bulkJob === thisJob) {
                            bulkJob = null
                        }
                        updateRunningAndServiceLocked(appCtx)
                    }
                }
            }
            bulkJob = thisJob
        }
        thisJob.start()
        return thisJob
    }

    fun reportProgress(context: Context, useForegroundService: Boolean, label: String, progress: Float) {
        _label.value = label
        _progress.value = progress
        if (useForegroundService) {
            StudioExportService.updateProgress(context.applicationContext, label, (progress * 100).toInt())
        }
    }

    fun cancelAll(context: Context? = null) {
        activeJob?.cancel()
        activeJob = null
        bulkJob?.cancel()
        bulkJob = null
        _isRunning.value = false
        _progress.value = 0f
        _label.value = ""
        context?.let { ctx ->
            val appCtx = ctx.applicationContext
            StudioExportService.stop(appCtx)
            scope.launch { VideoLimitEngine.cleanupStaleTempFiles(appCtx) }
        }
    }
}
