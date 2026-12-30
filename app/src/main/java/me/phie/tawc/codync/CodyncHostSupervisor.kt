package me.phie.tawc.codync

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import me.phie.tawc.install.Installation
import me.phie.tawc.install.InstallationStore
import me.phie.tawc.install.TawcrootMethod
import me.phie.tawc.ops.MutableOperation
import me.phie.tawc.ops.OperationProgress
import me.phie.tawc.ops.OperationStage
import me.phie.tawc.ops.OperationsRegistry
import me.phie.tawc.session.Hold
import me.phie.tawc.session.Reason
import me.phie.tawc.session.SessionHolds
import java.net.HttpURLConnection
import java.net.URL

/**
 * Supervises `codync-host` running inside TAWC's Ubuntu 24.04 environment.
 *
 * Reuses TAWC's [SessionHolds] (which keeps [me.phie.tawc.session.SessionService]
 * alive) and [OperationsRegistry] for lifecycle status and logs.
 */
object CodyncHostSupervisor {
    private const val OP_ID = "codync-host"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _log = MutableSharedFlow<String>(extraBufferCapacity = 64)

    private val _status = MutableStateFlow(CodyncHostStatus.STOPPED)
    val status: StateFlow<CodyncHostStatus> = _status.asStateFlow()

    private val _lastError = MutableStateFlow<String?>(null)
    val lastError: StateFlow<String?> = _lastError.asStateFlow()

    private var nextRunId: Long = 0L

    @Volatile
    private var activeRunId: Long = 0L

    @Volatile
    private var process: Process? = null

    @Volatile
    private var hold: Hold? = null

    @Volatile
    private var monitorJob: Job? = null

    @Volatile
    private var logJob: Job? = null

    @Synchronized
    fun start(context: Context, config: CodyncHostConfig = CodyncHostConfig()) {
        if (_status.value == CodyncHostStatus.STARTING ||
            _status.value == CodyncHostStatus.HEALTHY ||
            process?.isAlive == true
        ) {
            return
        }

        val runId = ++nextRunId
        activeRunId = runId
        _lastError.value = null
        _status.value = CodyncHostStatus.STARTING

        if (!config.isLocal) {
            monitorJob?.cancel()
            monitorJob = scope.launch {
                val ok = checkHealth(config)
                updateIfCurrent(runId) {
                    _status.value = if (ok) CodyncHostStatus.HEALTHY else CodyncHostStatus.ERROR
                    if (!ok) _lastError.value = "Remote Codync host unreachable at ${config.healthUrl}"
                }
            }
            return
        }

        val app = context.applicationContext
        val store = InstallationStore(app)
        val ubuntu = store.list().firstOrNull {
            it.distro == Installation.DISTRO_UBUNTU && it.state == Installation.State.READY
        }
        if (ubuntu == null) {
            _lastError.value = "Ubuntu rootfs is not ready."
            _status.value = CodyncHostStatus.ERROR
            activeRunId = 0L
            return
        }

        val rootfs = store.rootfsDir(ubuntu.id).absolutePath
        val method = TawcrootMethod(app)
        val op = MutableOperation(
            id = OP_ID,
            title = "Codync Host",
            log = _log.asSharedFlow(),
            cancelHandler = { stop(app) },
        )
        OperationsRegistry.register(op)
        val runHold = SessionHolds.acquire(Reason.Command("Codync Host"))
        hold = runHold

        monitorJob?.cancel()
        monitorJob = scope.launch {
            var ownedProc: Process? = null
            var ownedLogJob: Job? = null
            try {
                updateIfCurrent(runId) {
                    op.publish(OperationProgress(OperationStage.RUNNING, "Checking Codync host binary…"))
                }
                CodyncHostInstaller.ensureInstalled(rootfs) { msg ->
                    updateIfCurrent(runId) { _log.tryEmit(msg) }
                }

                updateIfCurrent(runId) {
                    op.publish(OperationProgress(OperationStage.RUNNING, "Starting Codync host…"))
                    _log.tryEmit("[codync-host] starting on ${config.baseUrl} (data=${CodyncHostConfig.UBUNTU_DATA_DIR})")
                }
                val envelope = method.spawnEnvelope(rootfs)
                val cmd = "mkdir -p ${CodyncHostConfig.UBUNTU_DATA_DIR} && exec codync-host serve --bind 127.0.0.1 --port ${config.port}"
                val proc = ProcessBuilder(envelope.argv + listOf("/bin/sh", "-c", cmd)).apply {
                    val envMap = environment()
                    for (entry in envelope.hostEnv) {
                        val idx = entry.indexOf('=')
                        if (idx > 0) envMap[entry.substring(0, idx)] = entry.substring(idx + 1)
                    }
                    redirectErrorStream(true)
                }.start()
                ownedProc = proc

                if (!attachProcessIfCurrent(runId, proc)) {
                    proc.destroy()
                    return@launch
                }

                ownedLogJob = scope.launch {
                    try {
                        proc.inputStream.bufferedReader().useLines { lines ->
                            lines.forEach { line ->
                                if (isActive && activeRunId == runId) _log.tryEmit(line)
                            }
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Throwable) {
                    }
                }
                attachLogJobIfCurrent(runId, ownedLogJob)

                // Poll /health until ready or process exits
                var healthy = false
                for (attempt in 1..20) {
                    if (!isActive || !proc.isAlive || activeRunId != runId) break
                    if (checkHealth(config)) {
                        healthy = true
                        break
                    }
                    delay(500)
                }

                updateIfCurrent(runId) {
                    if (healthy) {
                        _status.value = CodyncHostStatus.HEALTHY
                        op.publish(OperationProgress(OperationStage.RUNNING, "Healthy at ${config.healthUrl}"))
                        _log.tryEmit("[codync-host] healthy at ${config.healthUrl}")
                    } else if (proc.isAlive) {
                        // Process is alive but /health timed out: surface ERROR while keeping
                        // the process supervised until it exits or stop() is called.
                        _status.value = CodyncHostStatus.ERROR
                        _lastError.value = "codync-host did not respond on ${config.healthUrl}"
                        op.publish(OperationProgress(OperationStage.FAILED, _lastError.value ?: ""))
                        _log.tryEmit("[codync-host] health check timed out")
                    }
                }

                val code = proc.waitFor()
                updateIfCurrent(runId) {
                    if (_status.value != CodyncHostStatus.STOPPED) {
                        _lastError.value = "codync-host exited unexpectedly (code=$code)"
                        _status.value = CodyncHostStatus.ERROR
                        op.publish(OperationProgress(OperationStage.FAILED, _lastError.value ?: ""))
                        _log.tryEmit("[codync-host] exited unexpectedly with code $code")
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                updateIfCurrent(runId) {
                    _lastError.value = t.message ?: t.javaClass.simpleName
                    _status.value = CodyncHostStatus.ERROR
                    op.publish(OperationProgress(OperationStage.FAILED, _lastError.value ?: ""))
                    _log.tryEmit("[codync-host] error: ${_lastError.value}")
                }
            } finally {
                cleanupRun(runId, ownedProc, runHold, ownedLogJob)
            }
        }
    }

    @Synchronized
    fun stop(context: Context) {
        activeRunId = 0L
        _status.value = CodyncHostStatus.STOPPED
        monitorJob?.cancel()
        monitorJob = null
        logJob?.cancel()
        logJob = null
        process?.destroy()
        process = null
        hold?.release()
        hold = null
        OperationsRegistry.unregister(OP_ID)
    }

    @Synchronized
    private fun attachProcessIfCurrent(runId: Long, proc: Process): Boolean {
        if (activeRunId != runId) return false
        process = proc
        return true
    }

    @Synchronized
    private fun attachLogJobIfCurrent(runId: Long, job: Job) {
        if (activeRunId == runId) {
            logJob = job
        } else {
            job.cancel()
        }
    }

    @Synchronized
    private inline fun updateIfCurrent(runId: Long, block: () -> Unit) {
        if (activeRunId == runId) block()
    }

    @Synchronized
    private fun cleanupRun(runId: Long, ownedProc: Process?, ownedHold: Hold, ownedLogJob: Job?) {
        ownedLogJob?.cancel()
        ownedProc?.destroy()
        ownedHold.release()
        if (activeRunId == runId) {
            activeRunId = 0L
            if (logJob === ownedLogJob) logJob = null
            if (process === ownedProc) process = null
            if (hold === ownedHold) hold = null
            OperationsRegistry.unregister(OP_ID)
        }
    }

    fun checkHealth(config: CodyncHostConfig = CodyncHostConfig()): Boolean {
        return try {
            val conn = (URL(config.healthUrl).openConnection() as HttpURLConnection).apply {
                connectTimeout = 2_000
                readTimeout = 2_000
                requestMethod = "GET"
            }
            try {
                conn.responseCode in 200..299
            } finally {
                conn.disconnect()
            }
        } catch (_: Throwable) {
            false
        }
    }
}
