package io.github.u1010628593.tokenmonitor.data

import android.content.Context
import androidx.datastore.preferences.core.edit
import io.github.u1010628593.tokenmonitor.core.DayUsage
import io.github.u1010628593.tokenmonitor.core.HubFailure
import io.github.u1010628593.tokenmonitor.core.HubOutcome
import io.github.u1010628593.tokenmonitor.core.StatsParser
import io.github.u1010628593.tokenmonitor.core.StatsSnapshot
import io.github.u1010628593.tokenmonitor.core.overlayLiveToday
import io.github.u1010628593.tokenmonitor.core.SurfaceStamp
import io.github.u1010628593.tokenmonitor.core.classifyHealth
import io.github.u1010628593.tokenmonitor.core.classifyStatsResponse
import io.github.u1010628593.tokenmonitor.core.normalizeHubUrl
import io.github.u1010628593.tokenmonitor.core.reduceSnapshot
import io.github.u1010628593.tokenmonitor.core.surfaceStamp
import io.github.u1010628593.tokenmonitor.island.FocusNotifications
import io.github.u1010628593.tokenmonitor.widget.WidgetUpdater
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.IOException
import javax.net.ssl.SSLException

private fun IOException.failure() = if (this is SSLException) HubFailure.Tls else HubFailure.Unreachable

sealed class ConnectResult {
    data object Connected : ConnectResult()
    data object InvalidUrl : ConnectResult()
    data object MissingSecret : ConnectResult()
    data class Rejected(val failure: HubFailure) : ConnectResult()
    data class StoreFailed(val message: String) : ConnectResult()
}

class HubRepository(
    private val appContext: Context,
    private val client: HubClient = HubClient(),
    private val secrets: SecureStore = SecureStore(appContext)
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutex = Mutex()
    private val externalMutex = Mutex()
    private val prefs = appContext.remoteDataStore

    private val _ready = MutableStateFlow(false)
    val ready: StateFlow<Boolean> = _ready

    private val _snapshot = MutableStateFlow<StatsSnapshot?>(null)
    val snapshot: StateFlow<StatsSnapshot?> = _snapshot

    private val _failure = MutableStateFlow<HubFailure?>(null)
    val failure: StateFlow<HubFailure?> = _failure

    private val _hubUrl = MutableStateFlow("")
    val hubUrl: StateFlow<String> = _hubUrl

    private val _islandEnabled = MutableStateFlow(false)
    val islandEnabled: StateFlow<Boolean> = _islandEnabled

    private val _refreshing = MutableStateFlow(false)
    val refreshing: StateFlow<Boolean> = _refreshing

    @Volatile
    private var foreground = false

    @Volatile
    private var connection: HubConnection? = null

    @Volatile
    private var failureCount = 0

    private var persistedStamp: SurfaceStamp? = null
    private var publishedStamp: SurfaceStamp? = null
    private var islandVisible = false
    private var streamJob: Job? = null
    @Volatile
    private var streamGeneration = 0
    private val historyLock = Any()
    private var historyJob: Job? = null
    @Volatile
    private var historyGeneration = 0
    @Volatile
    private var loadedHistoryRevision: String? = null
    @Volatile
    private var inflightHistoryRevision: String? = null

    init {
        scope.launch {
            val stored = prefs.data.first()
            connection = runCatching { secrets.read() }.getOrNull()
            val snapshot = connection?.let { SnapshotFile.read(appContext) }
            _snapshot.value = snapshot
            persistedStamp = snapshot?.surfaceStamp()
            _hubUrl.value = connection?.url.orEmpty()
            _islandEnabled.value = stored[RemoteKeys.island] == true
            failureCount = stored[RemoteKeys.failures] ?: 0
            _ready.value = true
            if (connection != null) refresh()
        }
    }

    fun setForeground(active: Boolean) {
        foreground = active
        if (active) {
            startStream()
        } else {
            stopStream()
            scope.launch { publishCurrent(force = true) }
        }
    }

    suspend fun connect(rawUrl: String, secret: String?): ConnectResult {
        val url = normalizeHubUrl(rawUrl) ?: return ConnectResult.InvalidUrl
        val effective = secret?.takeIf { it.isNotBlank() }
            ?: connection?.takeIf { it.url == url }?.secret
            ?: return ConnectResult.MissingSecret
        if (effective.any { it.code !in 32..126 }) return ConnectResult.Rejected(HubFailure.Unauthorized)
        val next = HubConnection(url, effective)
        val stats = try {
            val health = client.get("$url/api/health", null)
            classifyHealth(health.status, health.body)?.let { return ConnectResult.Rejected(it) }
            client.get("$url/api/stats", effective)
        } catch (error: IOException) {
            return ConnectResult.Rejected(error.failure())
        }
        val outcome = classifyStatsResponse(stats.status, stats.body)
        if (outcome is HubOutcome.Failure) return ConnectResult.Rejected(outcome.failure)
        return try {
            mutex.withLock {
                val changed = connection?.url != url || connection?.secret != effective
                if (changed) {
                    externalMutex.withLock {
                        SnapshotFile.write(appContext, null)
                        secrets.write(next)
                        persistedStamp = null
                        publishedStamp = null
                    }
                    _snapshot.value = null
                }
                synchronized(historyLock) {
                    historyJob?.cancel()
                    historyGeneration++
                    loadedHistoryRevision = null
                    inflightHistoryRevision = null
                    connection = next
                }
                _hubUrl.value = url
            }
            apply(next, outcome, forceHistory = true)
            if (foreground) {
                stopStream()
                startStream()
            }
            ConnectResult.Connected
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            ConnectResult.StoreFailed(error.message ?: "keystore")
        }
    }

    suspend fun refresh(): HubFailure? {
        ready.first { it }
        val config = connection ?: return null
        _refreshing.value = true
        try {
            val raw = try {
                client.get("${config.url}/api/stats", config.secret)
            } catch (error: IOException) {
                val failure = error.failure()
                apply(config, HubOutcome.Failure(failure))
                return failure
            }
            val outcome = classifyStatsResponse(raw.status, raw.body)
            apply(config, outcome, forceHistory = true)
            return (outcome as? HubOutcome.Failure)?.failure
        } finally {
            _refreshing.value = false
        }
    }

    suspend fun setIslandEnabled(enabled: Boolean) {
        prefs.edit { it[RemoteKeys.island] = enabled }
        _islandEnabled.value = enabled
        val current = mutex.withLock { _snapshot.value }
        externalMutex.withLock {
            if (!enabled || current == null || failureCount >= 2) {
                if (islandVisible) FocusNotifications.cancel(appContext)
                islandVisible = false
                return
            }
            FocusNotifications.publish(appContext, current)
            islandVisible = true
        }
    }

    @Synchronized
    private fun startStream() {
        if (streamJob?.isActive == true) return
        val generation = streamGeneration
        streamJob = scope.launch {
            ready.first { it }
            while (isActive && foreground && generation == streamGeneration) {
                val config = connection ?: break
                val events = Channel<HubOutcome>(Channel.UNLIMITED)
                val applyJob = launch {
                    for (outcome in events) apply(config, outcome)
                }
                try {
                    client.stream("${config.url}/api/stats/stream", config.secret) { outcome ->
                        events.trySend(outcome)
                    }
                } catch (error: CancellationException) {
                    events.close()
                    applyJob.cancel()
                    throw error
                } catch (_: IOException) {
                    // The next loop opens the stream again.
                } finally {
                    events.close()
                    applyJob.join()
                }
                if (!foreground || generation != streamGeneration) break
                delay(5_000)
            }
        }
    }

    @Synchronized
    private fun stopStream() {
        streamGeneration += 1
        client.cancelStream()
        streamJob?.cancel()
        streamJob = null
    }

    private suspend fun apply(config: HubConnection, outcome: HubOutcome, forceHistory: Boolean = false) {
        val snapshot: StatsSnapshot?
        val cancel: Boolean
        mutex.withLock {
            if (connection !== config) return
            val next = reduceSnapshot(_snapshot.value, outcome)
            _snapshot.value = next
            when (outcome) {
                is HubOutcome.Stats -> {
                    _failure.value = null
                    if (failureCount != 0) {
                        failureCount = 0
                        prefs.edit { it[RemoteKeys.failures] = 0 }
                    }
                    snapshot = next
                    cancel = false
                }
                is HubOutcome.Freshness -> {
                    snapshot = next
                    cancel = false
                }
                is HubOutcome.Failure -> {
                    _failure.value = outcome.failure
                    failureCount += 1
                    prefs.edit { it[RemoteKeys.failures] = failureCount }
                    snapshot = null
                    cancel = failureCount >= 2
                }
            }
        }
        if (cancel) {
            externalMutex.withLock {
                if (connection !== config) return
                if (islandVisible) FocusNotifications.cancel(appContext)
                islandVisible = false
            }
            return
        }
        if (snapshot != null) publishCurrent(force = false)
        if (outcome is HubOutcome.Stats) refreshHistory(config, outcome.snapshot.historyRevision, forceHistory)
    }

    private fun refreshHistory(config: HubConnection, revision: String, force: Boolean) {
        val key = revision
        val generation = synchronized(historyLock) {
            if (connection !== config) return
            if (!force && key.isNotEmpty() && key == loadedHistoryRevision) return
            if (!force && key.isEmpty() && loadedHistoryRevision != null) return
            if (!force && inflightHistoryRevision == key) return
            inflightHistoryRevision = key
            historyJob?.cancel()
            ++historyGeneration
        }
        historyJob = scope.launch {
            val days = loadHistoryDays(config)
            if (!isActive || connection !== config || generation != historyGeneration) return@launch
            if (days == null) {
                synchronized(historyLock) {
                    if (generation != historyGeneration) return@launch
                    if (inflightHistoryRevision == key) inflightHistoryRevision = null
                }
                return@launch
            }
            val published = mutex.withLock {
                if (connection !== config || generation != historyGeneration) return@withLock false
                val current = _snapshot.value ?: return@withLock false
                if (key.isNotEmpty() && current.historyRevision != key) return@withLock false
                _snapshot.value = current.copy(historyDaily = days.overlayLiveToday(current.daily))
                synchronized(historyLock) {
                    if (generation == historyGeneration) {
                        loadedHistoryRevision = key.ifEmpty { "loaded" }
                        inflightHistoryRevision = null
                    }
                }
                true
            }
            if (published) publishCurrent(force = false)
        }
    }

    private fun loadHistoryDays(config: HubConnection): List<DayUsage>? {
        val raw = try {
            client.get("${config.url}/api/history", config.secret)
        } catch (error: CancellationException) {
            throw error
        } catch (_: IOException) {
            return null
        }
        if (raw.status !in 200..299) return null
        return try {
            StatsParser.parseHistoryDays(raw.body)
        } catch (_: Exception) {
            null
        }
    }

    private suspend fun publishCurrent(force: Boolean) {
        externalMutex.withLock {
            val snapshot = _snapshot.value ?: return@withLock
            val stamp = snapshot.surfaceStamp()
            if (stamp != persistedStamp) {
                SnapshotFile.write(appContext, snapshot)
                persistedStamp = stamp
            }
            val widgetsDue = publishedStamp != stamp && (publishedStamp == null || !foreground || force)
            if (widgetsDue) {
                WidgetUpdater.update(appContext, snapshot)
                publishedStamp = stamp
            }
            val showIsland = _islandEnabled.value && failureCount < 2
            if (showIsland && (!islandVisible || widgetsDue)) {
                FocusNotifications.publish(appContext, snapshot)
                islandVisible = true
            } else if (!showIsland && islandVisible) {
                FocusNotifications.cancel(appContext)
                islandVisible = false
            }
        }
    }
}
