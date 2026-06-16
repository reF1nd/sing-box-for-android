package io.nekohasekai.sfa.compose.screen.connections

import androidx.lifecycle.viewModelScope
import io.nekohasekai.libbox.ConnectionEvents
import io.nekohasekai.libbox.Connections
import io.nekohasekai.libbox.newConnections
import io.nekohasekai.sfa.compose.base.BaseViewModel
import io.nekohasekai.sfa.compose.base.ScreenEvent
import io.nekohasekai.sfa.compose.model.Connection
import io.nekohasekai.sfa.compose.model.ConnectionSort
import io.nekohasekai.sfa.compose.model.ConnectionStateFilter
import io.nekohasekai.sfa.constant.Status
import io.nekohasekai.sfa.utils.AppLifecycleObserver
import io.nekohasekai.sfa.utils.CommandClient
import io.nekohasekai.sfa.utils.CommandTarget
import io.nekohasekai.sfa.utils.RemoteControlManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class ConnectionsUiState(
    val connections: List<Connection> = emptyList(),
    val hasActiveConnections: Boolean = false,
    val isLoading: Boolean = false,
    val stateFilter: ConnectionStateFilter = ConnectionStateFilter.Active,
    val sort: ConnectionSort = ConnectionSort.ByDate,
    val searchText: String = "",
    val isSearchActive: Boolean = false,
)

sealed class ConnectionsEvent : ScreenEvent {
    data class ConnectionClosed(val id: String) : ConnectionsEvent()
    data object AllConnectionsClosed : ConnectionsEvent()
}

class ConnectionsViewModel : BaseViewModel<ConnectionsUiState, ConnectionsEvent>() {
    private val _serviceStatus = MutableStateFlow(Status.Stopped)
    val serviceStatus = _serviceStatus.asStateFlow()
    private var lastServiceStatus: Status = Status.Stopped

    private val _visibleCount = MutableStateFlow(0)

    private val sessionManager = ConnectionSessionManager<Connections> { store ->
        runCatching { store.close() }
    }
    private val retryBackoff = ConnectionRetryBackoff()
    private var activeClient: CommandClient? = null
    private var activeClientGeneration = 0L
    private var retryJob: Job? = null

    override fun createInitialState() = ConnectionsUiState()

    init {
        viewModelScope.launch {
            combine(
                AppLifecycleObserver.isForeground,
                AppLifecycleObserver.isScreenOn,
                _visibleCount,
                _serviceStatus,
                combine(
                    RemoteControlManager.remoteServer,
                    RemoteControlManager.isConnected,
                ) { remoteServer, remoteConnected -> remoteServer?.id to remoteConnected },
            ) { foreground, screenOn, visibleCount, status, (remoteServerId, remoteConnected) ->
                val serviceReady = if (remoteServerId != null) remoteConnected else status == Status.Started
                val shouldConnect = foreground && screenOn && visibleCount > 0 && serviceReady
                shouldConnect to remoteServerId
            }.distinctUntilChanged().collect { (shouldConnect, remoteServerId) ->
                retryJob?.cancel()
                retryJob = null
                if (shouldConnect) {
                    startSession(isRemote = remoteServerId != null, resetBackoff = true)
                } else {
                    stopSession()
                }
            }
        }
    }

    private fun startSession(isRemote: Boolean, resetBackoff: Boolean) {
        val previousClient = activeClient
        activeClient = null
        activeClientGeneration = 0L
        val (sessionGeneration, _) = sessionManager.beginSession(
            isRemote = isRemote,
            retryBackoff = if (resetBackoff) retryBackoff else null,
        )
        previousClient?.disconnect()
        updateState { copy(connections = emptyList(), hasActiveConnections = false, isLoading = true) }
        val client = CommandClient(
            viewModelScope,
            CommandClient.ConnectionType.Connections,
            SessionHandler(sessionGeneration),
        )
        activeClient = client
        activeClientGeneration = sessionGeneration
        client.connect()
    }

    private fun stopSession() {
        val previousClient = activeClient
        activeClient = null
        activeClientGeneration = 0L
        val revision = sessionManager.clearActiveSession(retryBackoff)
        previousClient?.disconnect()
        if (revision == sessionManager.currentRevision()) {
            updateState { copy(connections = emptyList(), hasActiveConnections = false, isLoading = false) }
        }
    }

    private fun detachClientIfMatches(sessionGeneration: Long) {
        if (activeClientGeneration != sessionGeneration) return
        val client = activeClient
        activeClient = null
        activeClientGeneration = 0L
        client?.disconnect()
    }

    fun setVisible(visible: Boolean) {
        _visibleCount.value += if (visible) 1 else -1
    }

    override fun onCleared() {
        super.onCleared()
        retryJob?.cancel()
        retryJob = null
        val previousClient = activeClient
        activeClient = null
        activeClientGeneration = 0L
        sessionManager.clearActiveSession(retryBackoff)
        previousClient?.disconnect()
    }

    private fun handleServiceStatusChange(status: Status) {
        if (RemoteControlManager.remoteServer.value != null) {
            return
        }
        if (status != Status.Started) {
            retryJob?.cancel()
            retryJob = null
            stopSession()
        }
    }

    fun updateServiceStatus(status: Status) {
        if (status == lastServiceStatus) return
        lastServiceStatus = status
        viewModelScope.launch {
            _serviceStatus.emit(status)
            handleServiceStatusChange(status)
        }
    }

    fun setStateFilter(filter: ConnectionStateFilter) {
        updateState { copy(stateFilter = filter) }
    }

    fun setSort(sort: ConnectionSort) {
        updateState { copy(sort = sort) }
    }

    fun setSearchText(text: String) {
        updateState { copy(searchText = text) }
    }

    fun toggleSearch() {
        val newSearchActive = !currentState.isSearchActive
        updateState {
            copy(
                isSearchActive = newSearchActive,
                searchText = if (newSearchActive) searchText else "",
            )
        }
    }

    fun closeConnection(connectionId: String) {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                CommandTarget.useStandaloneClient { it.closeConnection(connectionId) }
                withContext(Dispatchers.Main) {
                    sendEvent(ConnectionsEvent.ConnectionClosed(connectionId))
                }
            } catch (e: Exception) {
                sendError(e)
            }
        }
    }

    fun closeAllConnections() {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                CommandTarget.useStandaloneClient { it.closeConnections() }
                withContext(Dispatchers.Main) {
                    sendEvent(ConnectionsEvent.AllConnectionsClosed)
                }
            } catch (e: Exception) {
                sendError(e)
            }
        }
    }

    private inner class SessionHandler(
        private val sessionGeneration: Long,
    ) : CommandClient.Handler {
        override fun onDisconnected() {
            val revision = sessionManager.onSessionDisconnected(sessionGeneration) ?: return
            viewModelScope.launch {
                if (sessionManager.isCurrent(sessionGeneration) && revision == sessionManager.currentRevision()) {
                    updateState { copy(connections = emptyList(), hasActiveConnections = false, isLoading = false) }
                }
            }
        }

        override fun onConnectionError(message: String) {
            val outcome = sessionManager.onSessionError(sessionGeneration, message, retryBackoff) ?: return
            viewModelScope.launch {
                val delayMillis = outcome.retryDelayMillis
                if (delayMillis == null) {
                    detachClientIfMatches(sessionGeneration)
                    if (outcome.revision == sessionManager.currentRevision()) {
                        updateState { copy(connections = emptyList(), hasActiveConnections = false, isLoading = false) }
                    }
                    if (!outcome.isRemote && message.isNotBlank()) {
                        sendError(Exception(message))
                    }
                    return@launch
                }
                if (!sessionManager.isCurrent(sessionGeneration)) return@launch
                retryJob?.cancel()
                updateState { copy(connections = emptyList(), hasActiveConnections = false, isLoading = true) }
                retryJob = viewModelScope.launch {
                    delay(delayMillis)
                    if (sessionManager.isCurrent(sessionGeneration)) {
                        startSession(isRemote = false, resetBackoff = false)
                    }
                }
            }
        }

        override fun writeConnectionEvents(events: ConnectionEvents) {
            sessionManager.applyEvent(
                sessionGeneration = sessionGeneration,
                createStore = { checkNotNull(newConnections()) },
                apply = { store -> store.applyEvents(events) },
                retryBackoff = retryBackoff,
            )
        }
    }

    suspend fun collectConnections() {
        val query = uiState.map { Triple(it.stateFilter, it.sort, it.searchText) }.distinctUntilChanged()
        combine(sessionManager.revisionUpdates, query) { revision, (filter, sort, search) ->
            val page = sessionManager.withActiveStore { store ->
                store.query(filter.libboxValue, sort.libboxValue, search, 0)
            }
            Triple(revision, page?.items?.map { Connection.from(it) }, page?.hasActive == true)
        }.flowOn(Dispatchers.Default).conflate().collect { (revision, items, hasActive) ->
            if (items != null && revision == sessionManager.currentRevision()) {
                updateState { copy(connections = items, hasActiveConnections = hasActive, isLoading = false) }
            }
        }
    }

    fun connectionDetails(id: String): Flow<Connection?> = sessionManager.revisionUpdates.map {
        val connection = sessionManager.withActiveStore { store -> store.get(id) }
        connection?.takeIf { it.id.isNotEmpty() }?.let { Connection.from(it) }
    }.flowOn(Dispatchers.Default)
}
