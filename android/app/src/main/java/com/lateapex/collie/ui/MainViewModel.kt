package com.lateapex.collie.ui

import android.app.Application
import android.content.res.Resources
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.lateapex.collie.CollieApplication
import com.lateapex.collie.R
import com.lateapex.collie.data.CollieRepository
import com.lateapex.collie.data.ScopedReadContext
import com.lateapex.collie.data.DashboardNavigationStore
import com.lateapex.collie.data.NavigationMutationResult
import com.lateapex.collie.data.CredentialPublicationFence
import com.lateapex.collie.data.DeferredNavigationMutation
import com.lateapex.collie.data.custodyOwner
import com.lateapex.collie.data.StoredLaunchIntent
import com.lateapex.collie.domain.DeviceLabel
import com.lateapex.collie.domain.PollingBackoff
import com.lateapex.collie.domain.Scope
import com.lateapex.collie.domain.ServerId
import com.lateapex.collie.network.retiresPairing
import com.lateapex.collie.network.ApiFailure
import com.lateapex.collie.network.ApiResult
import com.lateapex.collie.network.ActionResponse
import com.lateapex.collie.network.CreateResponse
import com.lateapex.collie.network.AddedLauncherResponse
import com.lateapex.collie.network.LaunchersResponse
import com.lateapex.collie.network.MuxConfigResponse
import com.lateapex.collie.network.PairResult
import com.lateapex.collie.network.PaneSummary
import com.lateapex.collie.network.SnapshotResponse
import com.lateapex.collie.network.WorktreeListResponse
import com.lateapex.collie.network.WorktreeOpenResponse
import com.lateapex.collie.network.WorktreePlanResponse
import com.lateapex.collie.network.StartTarget
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.Job
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

data class MainUiState(
    val configured: Boolean = false,
    val origin: String? = null,
    val label: String? = null,
    val paired: Boolean = false,
    val writeAuthorized: Boolean = false,
    val loading: Boolean = false,
    val refreshing: Boolean = false,
    val snapshot: SnapshotResponse? = null,
    val error: String? = null,
    val lastSuccessAt: Long? = null,
    val snapshotFailed: Boolean = false,
    val authError: Boolean = false,
    val requestStartedAt: Long? = null,
    val requestSettled: Long = 0,
    val pairingRequired: Boolean = false,
    val muxName: String? = null,
    val mux: MuxConfigResponse? = null,
    val launchers: LaunchersResponse? = null,
    val refreshNotice: String? = null,
    val receiptContextBound: Boolean? = null,
    val unknownLaunchIntents: List<StoredLaunchIntent> = emptyList(),
    val originalReadContext: ScopedReadContext? = null,
    val savedCopy: com.lateapex.collie.data.SavedCopyProvenance? = null,
    val savedCopyVersion: com.lateapex.collie.data.ScopedCustodyVersion? = null,
    val dashboardScopeSaveFailed: Boolean = false,
) {
    val panes: List<PaneSummary>
        get() = snapshot?.let { it.agents + it.shellPanes }.orEmpty()
}

class MainViewModel internal constructor(
    application: Application,
    private val repository: CollieRepository,
    preserveInitialSubject: Boolean = false,
    initialScope: Scope? = null,
    private val persistDashboardScope: Boolean = true,
    private val dashboardNavigation: DashboardNavigationStore? = null,
    private val dashboardServerId: ServerId? = null,
    private val scopePersistenceDispatcher: kotlinx.coroutines.CoroutineDispatcher = Dispatchers.IO,
) : AndroidViewModel(application) {
    // A retained saved dashboard never adopts a replacement credential while preparing a hint.
    private val dashboardCredential = dashboardServerId?.let {
        repository.connection.value?.let { connection ->
            repository.committedIncarnationFor(connection)?.let { incarnation -> connection to incarnation }
        }
    }
    private val mutableState = MutableStateFlow(MainUiState())
    val state: StateFlow<MainUiState> = mutableState.asStateFlow()
    val currentScope: Scope get() = repository.selectedScope.value

    private var pollingJob: Job? = null
    private var configRequested = false
    private val requestInFlight = AtomicBoolean(false)
    private val manualRefreshPending = AtomicBoolean(false)
    private val pollingBackoff = PollingBackoff()
    private val scopeBackStack = ScopeBackStack()
    private val nativePreferences = NativePreferences(application)
    private val navigationRevision = java.util.concurrent.atomic.AtomicLong(
        dashboardNavigation?.let { runCatching { it.capture().revision }.getOrDefault(0L) } ?: 0L,
    )
    private val navigationObserver = dashboardNavigation?.let { navigation ->
        runCatching {
            navigation.observe { capture -> navigationRevision.updateAndGet { maxOf(it, capture.revision) } }
        }.getOrNull()
    }
    private val scopePersistenceMutex = Mutex()
    private data class ScopeWrite(val epoch: Long, val presentationEpoch: Long, val scope: Scope,
        val revision: Long, val actor: ScopedReadContext)
    private val scopeWriteLock = Any()
    private var scopeWriteEpoch = 0L
    private var scopePresentationEpoch = 0L
    private var scopeWritesClosed = false
    private var latestScopeWrite: ScopeWrite? = null
    // One exact immediate predecessor is enough: each gesture observes all completed own writes.
    // A foreign revision can never be substituted for either endpoint of this link.
    private var lastOwnScopeCommit: Pair<Long, Long>? = null
    private var scopeValidationPending = true
    private var observedConnection = repository.connection.value

    @Volatile internal var originalContext: ScopedReadContext? = null
        private set
    private fun adoptOriginalContext(context: ScopedReadContext) {
        if (originalContext?.custodyOwner?.let { it != context.custodyOwner } == true) {
            mutableState.value = MainUiState(configured = true, origin = context.key.origin,
                label = context.connection.label, paired = context.connection.isPaired)
            configRequested = false
            scopeValidationPending = true
        }
        originalContext = context
        mutableState.value = mutableState.value.copy(originalReadContext = context.takeIf { mutableState.value.savedCopy == null })
    }

    private val authorityRegistration = repository.onAuthorityRetired { event ->
        synchronized(scopeWriteLock) {
            // Ordinary failed reads report a visible refusal without retiring their actor.
            // They cannot discard a pending, still-admitted local scope preference.
            if (event.retiresReadActor && latestScopeWrite?.actor?.let { event.affects(it) } == true) {
                latestScopeWrite = null
                if (event.reason != com.lateapex.collie.data.AuthorityInvalidation.SCOPE_CHANGED) lastOwnScopeCommit = null
                scopePresentationEpoch = Math.addExact(scopePresentationEpoch, 1L)
            }
        }
        withRetirementOnMain(event, { originalContext }) {
            val reason = event.reason
            if (reason == com.lateapex.collie.data.AuthorityInvalidation.ACCESS_FROZEN) {
                repository.accessFailure?.takeIf { it is ApiFailure.Http && it.status in setOf(401, 403) }?.let { failure ->
                    mutableState.value = mutableState.value.copy(loading = false, error = MainViewModel.describe(getApplication<Application>().resources, failure))
                }
            }
            mutableState.value = mutableState.value.copy(writeAuthorized = false)
            if (reason in setOf(com.lateapex.collie.data.AuthorityInvalidation.PAIRING_RETIRED,
                com.lateapex.collie.data.AuthorityInvalidation.CONNECTION_CHANGED, com.lateapex.collie.data.AuthorityInvalidation.DISCONNECTED)) {
                mutableState.value = MainUiState()
            } else if (reason == com.lateapex.collie.data.AuthorityInvalidation.LEAD_CHANGED) {
                mutableState.value = mutableState.value.copy(loading = false, refreshing = false)
            }
        }
    }

    private var savedSelection: com.lateapex.collie.data.OfflineReadSelection? = null
    private val savedCustodyLock = Any()
    private var savedExpiryJob: Job? = null
    private val savedClear = repository.offlineContentStore?.onReadsCleared { cutoff ->
        withMainCustodyAck {
            val retired = synchronized(savedCustodyLock) {
                val copy = mutableState.value.savedCopy ?: return@synchronized null
                if (copy.clearRevision >= cutoff) return@synchronized null
                val previous = savedSelection to savedExpiryJob
                savedSelection = null; savedExpiryJob = null
                mutableState.value = MainUiState(configured = repository.connection.value != null)
                previous
            }
            retired?.second?.cancel()
            retired?.first?.let(repository::expireSavedCopy)
        }
    }
    private val savedRetirement = repository.onReadContextRetired { event ->
        withOfflineRetirementOnMain(event, { mutableState.value.savedCopyVersion }) {
            val retiredJob = synchronized(savedCustodyLock) {
                if (!event.affectsCustody(mutableState.value.savedCopyVersion)) return@synchronized null
                val job = savedExpiryJob
                savedExpiryJob = null; savedSelection = null
                mutableState.value = MainUiState(configured = repository.connection.value != null)
                job
            }
            retiredJob?.cancel()
        }
    }

    private suspend fun restoreSavedDashboard(expected: ScopedReadContext? = null) {
        val store = repository.offlineContentStore ?: return
        val scope = currentScope
        val selected = repository.offlineSelection(scope, null) ?: return
        if (expected != null && (selected.committed.connection !== expected.connection ||
            selected.scope.incarnation != expected.connectionIncarnation || expected.requestScope != scope)) return
        val shown = mutableState.value.savedCopy
        if (expected == null && shown != null && shown.scope != selected.scope) return
        val copy = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { store.dashboard(selected.scope) }
        if (!repository.isOfflineSelectionCurrent(selected)) return
        if (copy == null) {
            if (mutableState.value.savedCopy != null) {
                savedSelection?.let(repository::expireSavedCopy)
                savedSelection = null; mutableState.value = mutableState.value.copy(snapshot = null, savedCopy = null, savedCopyVersion = null, writeAuthorized = false)
            }
            return
        }
        if (!repository.showSavedCopy(selected, copy.provenance.capturedAt, afterFailedRead = expected != null)) return
        if (!repository.isOfflineOwnerCurrent(selected)) return
        val displayVersion = repository.savedCopyVersion(selected) ?: return
        synchronized(savedCustodyLock) {
        if (!repository.isSavedCopyCurrent(selected.scope, displayVersion) || !store.isDisplayCurrent(copy.provenance)) return
        savedSelection = selected
        mutableState.value = mutableState.value.copy(snapshot = copy.value, loading = false, refreshing = false,
            savedCopy = copy.provenance, savedCopyVersion = displayVersion, originalReadContext = null,
            writeAuthorized = false, snapshotFailed = true, mux = null, launchers = null, lastSuccessAt = copy.provenance.capturedAt)
        }
        savedExpiryJob?.cancel()
        savedExpiryJob = viewModelScope.launch {
            delay((copy.provenance.expiresAt - System.currentTimeMillis()).coerceAtLeast(1))
            if (savedSelection === selected) {
                repository.expireSavedCopy(selected)
                savedSelection = null
                mutableState.value = mutableState.value.copy(snapshot = null, savedCopy = null, savedCopyVersion = null, writeAuthorized = false)
            }
        }
    }

    override fun onCleared() {
        synchronized(scopeWriteLock) {
            scopeWritesClosed = true
            latestScopeWrite = null
            lastOwnScopeCommit = null
        }
        navigationObserver?.close()
        authorityRegistration?.close()
        savedRetirement?.close()
        savedClear?.close()
        super.onCleared()
    }

    init {

            if (!preserveInitialSubject) repository.selectSubject(initialScope ?:
                dashboardServerId?.let { runCatching { dashboardNavigation?.capture()?.scopes?.get(it) }.getOrNull() }
                ?: initialScope ?: Scope(), null)
            syncConnection()
            viewModelScope.launch {
                restoreSavedDashboard()
                repository.offlineContentStore?.changes?.collectLatest { if (mutableState.value.savedCopy != null) restoreSavedDashboard() }
            }
            viewModelScope.launch {
                repository.connection.collectLatest { connection ->
                    val adopted = originalContext?.takeIf { !repository.isActorRetired(it) }
                    if (adopted != null && adopted.connection !== connection) return@collectLatest
                    val changed = connection != observedConnection && adopted?.connection !== connection
                    observedConnection = connection
                    if (changed) {
                        configRequested = false
                        scopeValidationPending = true
                    }
                    val previous = if (changed) mutableState.value.copy(
                        snapshot = null, mux = null, muxName = null, launchers = null, lastSuccessAt = null,
                        refreshing = false, refreshNotice = null,
                    ) else mutableState.value
                    val revoked = previous.configured && previous.paired && connection?.isPaired == false
                    mutableState.value = previous.copy(
                        configured = connection != null,
                        origin = connection?.origin?.value,
                        label = connection?.label,
                        paired = connection?.isPaired == true,
                        writeAuthorized = repository.writesAllowed(),
                        pairingRequired = revoked || (previous.pairingRequired && connection?.isPaired != true),
                    )
                }
            }

    }

    fun startPolling(refreshBridge: Boolean = true) {
        repository.selectSubject(currentScope, null)
        if (pollingJob != null || repository.connection.value == null) return
        val activePoll = viewModelScope.launch {
            if (refreshBridge) repository.refresh()
            while (true) {
                loadSnapshot(isManual = false)
                if (!configRequested) {
                    configRequested = true
                    loadConfig()
                }
                delay(pollDelay(mutableState.value.snapshot))
            }
        }
        pollingJob = activePoll
        activePoll.invokeOnCompletion { if (pollingJob === activePoll) pollingJob = null }
    }

    fun stopPolling() {
        // A valid scope gesture may finish its original persistence CAS while stopped, but its
        // delayed acknowledgment cannot publish into a later presentation of this ViewModel.
        synchronized(scopeWriteLock) { scopePresentationEpoch = Math.addExact(scopePresentationEpoch, 1L) }
        pollingJob?.cancel()
        pollingJob = null
    }

    fun refresh(expectedContext: ScopedReadContext? = null) {
        if (!manualRefreshPending.compareAndSet(false, true)) return
        val refreshScope = currentScope
        val readContext = expectedContext ?: repository.readContext(refreshScope, null)
        if (readContext == null) {
            manualRefreshPending.set(false)
            return
        }
        viewModelScope.launch {
            if (!isCurrentRefresh(readContext, refreshScope)) {
                manualRefreshPending.set(false)
                return@launch
            }
            mutableState.value = mutableState.value.copy(refreshing = true, error = null, refreshNotice = null)
            try {
                while (requestInFlight.get() && isCurrentRefresh(readContext, refreshScope)) delay(10)
                if (!isCurrentRefresh(readContext, refreshScope)) return@launch
                when (val refreshed = repository.refresh(refreshScope, readContext)) {
                    is ApiResult.Failure -> {
                        if (!isCurrentRefresh(readContext, refreshScope)) return@launch
                        mutableState.value = mutableState.value.copy(refreshNotice = getApplication<Application>().getString(
                            if (refreshed.error is ApiFailure.Http && refreshed.error.status == 404)
                                R.string.refresh_ordinary_reload else R.string.refresh_failed_fallback,
                        ))
                    }
                    is ApiResult.Success -> if (!refreshed.value.ok) {
                        if (!isCurrentRefresh(readContext, refreshScope)) return@launch
                        mutableState.value = mutableState.value.copy(
                            refreshNotice = getApplication<Application>().getString(R.string.refresh_failed_fallback),
                        )
                    }
                    is ApiResult.NotModified -> Unit
                }
                if (isCurrentRefresh(readContext, refreshScope)) loadSnapshot(
                    isManual = true, scopeOverride = refreshScope, expectedContext = readContext,
                )
            } finally {
                manualRefreshPending.set(false)
                if (isCurrentRefresh(readContext, refreshScope)) {
                    mutableState.value = mutableState.value.copy(refreshing = false)
                }
            }
        }
    }

    private fun isCurrentRefresh(context: ScopedReadContext, scope: Scope): Boolean =
        repository.selectedScope.value == scope && repository.isCurrent(context)

    /** Retry the read path only. The dashboard connection band never invokes a bridge mutation. */
    fun retryConnection() {
        viewModelScope.launch { loadSnapshot(isManual = true) }
    }

    fun selectScope(scope: Scope, remember: Boolean = true) {
        if (repository.selectedScope.value == scope) return
        if (remember) scopeBackStack.record(repository.selectedScope.value)
        applyScope(scope)
    }

    /** Mirrors browser history for dashboard host/session switches made in-place. */
    fun navigateBackScope(): Boolean {
        val previous = scopeBackStack.pop() ?: return false
        applyScope(previous)
        return true
    }

    private fun applyScope(scope: Scope) {
        val gestureRevision = navigationRevision.get()
        stopPolling()
        repository.selectScope(scope)
        if (persistDashboardScope) rememberDashboardScope(scope, gestureRevision)
        configRequested = false
        mutableState.value = mutableState.value.copy(
            loading = true,
            refreshing = false,
            snapshot = null,
            launchers = null,
            error = null,
            snapshotFailed = false,
            authError = false,
            refreshNotice = null,
        )
        startPolling()
    }

    private fun rememberDashboardScope(scope: Scope, gestureRevision: Long = navigationRevision.get()): Job? {
        val serverId = dashboardServerId
        val navigation = dashboardNavigation
        if (serverId == null) return null
        if (navigation == null) {
            mutableState.update { it.copy(dashboardScopeSaveFailed = true) }
            return null
        }
        val credential = dashboardCredential ?: return null
        val actor = repository.readContext(scope, null)?.takeIf {
            it.committedServerId == serverId && it.connection === credential.first &&
                it.connectionIncarnation == credential.second
        } ?: return null
        val request = synchronized(scopeWriteLock) {
            if (scopeWritesClosed) return null
            scopeWriteEpoch = Math.addExact(scopeWriteEpoch, 1L)
            ScopeWrite(scopeWriteEpoch, scopePresentationEpoch, scope, gestureRevision, actor).also {
                latestScopeWrite = it
                mutableState.update { state -> state.copy(dashboardScopeSaveFailed = false) }
            }
        }
        // Freeze the gesture's revision before dispatch. A delayed task must not borrow a newer
        // revision observed from another task, even when both tasks display the same saved ID.
        return viewModelScope.launch(scopePersistenceDispatcher) {
            scopePersistenceMutex.withLock {
                val expectedRevision = synchronized(scopeWriteLock) {
                    if (scopeWritesClosed || latestScopeWrite?.epoch != request.epoch) return@withLock
                    lastOwnScopeCommit?.takeIf { it.first == request.revision }?.second ?: request.revision
                }
                var deferred: DeferredNavigationMutation? = null
                runCatching {
                    repository.acknowledgeLocalCustody(request.actor) {
                        CredentialPublicationFence.withLock {
                            // Credential replacement may have won before the fence was acquired.
                            if (!repository.isCurrent(request.actor)) false else {
                                deferred = navigation.rememberScopeDeferred(expectedRevision, serverId, request.scope)
                                val committed = deferred?.result as? NavigationMutationResult.Committed
                                if (committed != null) synchronized(scopeWriteLock) {
                                    navigationRevision.updateAndGet { maxOf(it, committed.capture.revision) }
                                    if (!scopeWritesClosed && committed.capture.revision > expectedRevision) {
                                        lastOwnScopeCommit = expectedRevision to committed.capture.revision
                                    }
                                }
                                true
                            }
                        }
                    }
                }
                // No store observer is invoked inside repository or credential admission.
                deferred?.publish()
                val result = deferred?.result
                if (result is NavigationMutationResult.Conflict) {
                    navigationRevision.updateAndGet { maxOf(it, result.current.revision) }
                }
                runCatching {
                    repository.acknowledgeLocalCustody(request.actor) {
                        CredentialPublicationFence.withLock {
                            if (!repository.isCurrent(request.actor)) false else synchronized(scopeWriteLock) {
                                if (!scopeWritesClosed && latestScopeWrite?.epoch == request.epoch &&
                                    scopePresentationEpoch == request.presentationEpoch && repository.selectedScope.value == request.scope) {
                                    mutableState.update { it.copy(dashboardScopeSaveFailed = result !is NavigationMutationResult.Committed) }
                                }
                                true
                            }
                        }
                    }
                }
            }
        }
    }

    fun disconnect() {
        val gestureRevision = navigationRevision.get()
        stopPolling()
        scopeBackStack.clear()
        repository.selectScope(Scope())
        val actor = if (dashboardServerId != null) repository.readContext(Scope(), null) else null
        val scopeWrite = if (persistDashboardScope) rememberDashboardScope(Scope(), gestureRevision) else null
        scopeValidationPending = true
        viewModelScope.launch {
            // Finish the original owner's hint reset before deliberately retiring that owner.
            scopeWrite?.join()
            if (actor == null || !repository.disconnect(actor)) return@launch
            configRequested = false
            mutableState.value = MainUiState()
        }
    }

    suspend fun createWorkspace(label: String?, cwd: String?, scope: Scope = currentScope, expectedContext: ScopedReadContext? = null): ApiResult<CreateResponse> =
        repository.createWorkspace(scope = scope, label = label, cwd = cwd, expectedContext = expectedContext)

    suspend fun launch(command: String, scope: Scope = currentScope, expectedContext: ScopedReadContext? = null): ApiResult<CreateResponse> =
        repository.launch(command, scope, expectedContext = expectedContext)

    suspend fun launchIntent(
        target: StartTarget,
        requestId: String,
        cwd: String?,
        confirmedNoPrompts: Boolean,
        scope: Scope = currentScope,
        expectedContext: ScopedReadContext? = null,
    ): ApiResult<CreateResponse> {
        val actor = expectedContext ?: repository.readContext(scope)
        val result = repository.startLaunchIntent(scope, target, requestId, cwd, confirmedNoPrompts, actor)
        if (actor != null && !repository.isCurrent(actor)) return staleScopeResult()
        if (scope == currentScope) refreshLaunchIntentState(scope)
        return result
    }

    suspend fun retryLaunchIntent(requestId: String, scope: Scope = currentScope, expectedContext: ScopedReadContext? = null): ApiResult<CreateResponse> {
        val actor = expectedContext ?: repository.readContext(scope)
        val result = repository.retryLaunchIntent(scope, requestId, actor)
        if (actor != null && !repository.isCurrent(actor)) return staleScopeResult()
        if (scope == currentScope) refreshLaunchIntentState(scope)
        return result
    }

    fun abandonLaunchIntent(requestId: String, scope: Scope = currentScope, expectedContext: ScopedReadContext? = null): ApiResult<ActionResponse> {
        val actor = expectedContext ?: repository.readContext(scope)
        val result = repository.abandonLaunchIntent(scope, requestId, actor)
        if (actor != null && !repository.isCurrent(actor)) return staleScopeResult()
        if (scope == currentScope) refreshLaunchIntentState(scope)
        return result
    }

    suspend fun createWorktreeIntent(
        cwd: String,
        branch: String,
        target: StartTarget,
        requestId: String,
        base: com.lateapex.collie.network.WorktreeBase = com.lateapex.collie.network.WorktreeBase(),
        folder: com.lateapex.collie.network.WorktreeFolder = com.lateapex.collie.network.WorktreeFolder(),
        confirmedNoPrompts: Boolean,
        scope: Scope = currentScope,
        expectedContext: ScopedReadContext? = null,
    ): ApiResult<WorktreeOpenResponse> {
        val actor = expectedContext ?: repository.readContext(scope)
        val result = repository.createWorktreeAtIntent(scope, cwd, branch, target, requestId, base, folder, confirmedNoPrompts, actor)
        if (actor != null && !repository.isCurrent(actor)) return staleScopeResult()
        if (scope == currentScope) refreshLaunchIntentState(scope)
        return result
    }

    suspend fun retryWorktreeIntent(requestId: String, scope: Scope = currentScope, expectedContext: ScopedReadContext? = null): ApiResult<WorktreeOpenResponse> {
        val actor = expectedContext ?: repository.readContext(scope)
        val result = repository.retryWorktreeIntent(scope, requestId, actor)
        if (actor != null && !repository.isCurrent(actor)) return staleScopeResult()
        if (scope == currentScope) refreshLaunchIntentState(scope)
        return result
    }

    suspend fun addLauncherIntent(requestId: String, canonicalBody: String, scope: Scope = currentScope): ApiResult<AddedLauncherResponse> {
        val actor = repository.readContext(scope)
        val result = repository.addLauncherIntent(scope, requestId, canonicalBody)
        if (actor != null && !repository.isCurrent(actor)) return staleScopeResult()
        if (scope == currentScope) refreshLaunchIntentState(scope)
        return result
    }

    suspend fun retryAddedLauncherIntent(requestId: String, scope: Scope = currentScope, expectedContext: ScopedReadContext? = null): ApiResult<AddedLauncherResponse> {
        val actor = expectedContext ?: repository.readContext(scope)
        val result = repository.retryAddedLauncherIntent(scope, requestId, actor)
        if (actor != null && !repository.isCurrent(actor)) return staleScopeResult()
        if (scope == currentScope) refreshLaunchIntentState(scope)
        return result
    }

    suspend fun createWorkspaceWorktreeIntent(
        workspaceId: String,
        branch: String,
        requestId: String,
        scope: Scope = currentScope,
    ): ApiResult<WorktreeOpenResponse> {
        val actor = repository.readContext(scope)
        val result = repository.createWorkspaceWorktreeIntent(scope, workspaceId, branch, requestId)
        if (actor != null && !repository.isCurrent(actor)) return staleScopeResult()
        if (scope == currentScope) refreshLaunchIntentState(scope)
        return result
    }

    suspend fun createWorkspaceWorktreeLegacyInitial(
        workspaceId: String,
        branch: String,
        requestId: String,
        scope: Scope = currentScope,
        expectedContext: ScopedReadContext? = null,
    ): ApiResult<WorktreeOpenResponse> {
        val actor = expectedContext ?: repository.readContext(scope)
        val result = repository.createWorkspaceWorktreeLegacyInitial(scope, workspaceId, branch, requestId, actor)
        if (actor != null && !repository.isCurrent(actor)) return staleScopeResult()
        if (scope == currentScope) refreshLaunchIntentState(scope)
        return result
    }

    fun refreshLaunchIntentState(scope: Scope = currentScope) {
        if (scope == currentScope) {
            mutableState.value = mutableState.value.copy(unknownLaunchIntents = originalContext?.let { repository.unresolvedLaunchIntents(scope, it) }.orEmpty())
        }
    }

    private fun <T> staleScopeResult(): ApiResult<T> = ApiResult.Failure(
        ApiFailure.Protocol("Connection or scope changed; refresh before trying again"),
    )

    suspend fun listWorktrees(workspaceId: String, scope: Scope = currentScope, expectedContext: ScopedReadContext? = null): ApiResult<WorktreeListResponse> =
        repository.listWorktrees(workspaceId, scope, expectedContext)

    suspend fun planWorktree(cwd: String, branch: String?, parent: String?, scope: Scope = currentScope, expectedContext: ScopedReadContext? = null): ApiResult<WorktreePlanResponse> =
        repository.planWorktree(scope, cwd, branch, parent, expectedContext)

    suspend fun createWorktree(
        workspaceId: String,
        branch: String,
        scope: Scope = currentScope,
    ): ApiResult<WorktreeOpenResponse> = repository.createWorktree(workspaceId, branch, scope)

    suspend fun openWorktree(
        workspaceId: String,
        path: String,
        scope: Scope = currentScope,
    ): ApiResult<WorktreeOpenResponse> = repository.openWorktree(workspaceId, path, scope)

    suspend fun planWorktreeRemoval(
        workspaceId: String,
        force: Boolean = false,
        scope: Scope = currentScope,
        expectedContext: ScopedReadContext? = null,
    ): ApiResult<com.lateapex.collie.network.WorktreeRemovePlanResponse> {
        // A dirty-worktree refusal clears write authorization. The user's separate force
        // review must recheck this same actor before presenting an actionable plan.
        if (force && expectedContext != null) {
            if (!repository.isCurrent(expectedContext) || expectedContext.requestScope != scope) return staleScopeResult()
            if (!repository.writesAllowed(scope, expectedContext.key.subjectIdentity)) {
                when (val refreshed = repository.snapshot(scope, expectedContext)) {
                    is ApiResult.Failure -> return refreshed
                    is ApiResult.NotModified -> return refreshed
                    is ApiResult.Success -> {
                        if (!repository.isCurrent(expectedContext)) return staleScopeResult()
                        if (!repository.writesAllowed(scope, expectedContext.key.subjectIdentity)) {
                            return ApiResult.Failure(ApiFailure.Http(403, "device not authorised", "device.not_authorised"))
                        }
                    }
                }
            }
        }
        return repository.planWorktreeRemoval(workspaceId, force, scope, expectedContext)
    }

    suspend fun removeWorktreeIntent(workspaceId: String, requestId: String, planToken: String, force: Boolean, scope: Scope = currentScope, expectedContext: ScopedReadContext? = null, plan: com.lateapex.collie.network.WorktreeRemovePlanResponse? = null): ApiResult<com.lateapex.collie.network.WorktreeRemoveResponse> =
        repository.removeWorktreeIntent(workspaceId, requestId, planToken, force, scope, expectedContext, plan)

    suspend fun retryWorktreeRemovalIntent(requestId: String, scope: Scope = currentScope, expectedContext: ScopedReadContext? = null): ApiResult<com.lateapex.collie.network.WorktreeRemoveResponse> {
        val actor = expectedContext ?: repository.readContext(scope)
        val result = repository.retryWorktreeRemovalIntent(scope, requestId, actor)
        if (actor != null && !repository.isCurrent(actor)) return staleScopeResult()
        if (scope == currentScope) refreshLaunchIntentState(scope)
        return result
    }

    fun report(error: String?) {
        mutableState.value = mutableState.value.copy(error = error, snapshotFailed = false, authError = false)
    }

    private suspend fun loadConfig() {
        val context = repository.readContext(currentScope, null) ?: return
        adoptOriginalContext(context)
        val result = repository.config(currentScope, context)
        if (!repository.isCurrent(context)) return
        if (result is ApiResult.Success) {
            mutableState.value = mutableState.value.copy(
                muxName = result.value.mux?.name?.trim()?.takeIf(String::isNotEmpty),
                mux = result.value.mux,
                receiptContextBound = result.value.receiptContextBound,
            )
            val launchers = repository.launchers(currentScope, context)
            if (!repository.isCurrent(context)) return
            if (launchers is ApiResult.Success) {
                mutableState.value = mutableState.value.copy(launchers = launchers.value)
            }
            refreshLaunchIntentState()
        }
    }

    private suspend fun loadSnapshot(
        isManual: Boolean,
        scopeOverride: Scope? = null,
        expectedContext: ScopedReadContext? = null,
    ) {
        if (!isManual && manualRefreshPending.get()) return
        if (!requestInFlight.compareAndSet(false, true)) return
        val scopePersistenceRevision = navigationRevision.get()
        try {
            mutableState.value = mutableState.value.copy(
                loading = mutableState.value.snapshot == null,
                error = if (mutableState.value.snapshot == null) null else mutableState.value.error,
                requestStartedAt = System.currentTimeMillis(),
            )
            val requestedScope = scopeOverride ?: repository.selectedScope.value
            val context = expectedContext ?: repository.readContext(requestedScope) ?: return
            adoptOriginalContext(context)
            val initialScope = if (scopeValidationPending) Scope() else requestedScope
            val initialContext = if (initialScope == requestedScope) context else {
                if (!repository.isCurrent(context)) return
                repository.readContext(initialScope) ?: return
            }
            var result = repository.snapshot(initialScope, initialContext)
            if (!repository.isCurrent(context)) {
                val failure = (result as? ApiResult.Failure)?.error as? ApiFailure.Http
                if (failure?.status in setOf(401, 403)) restoreSavedDashboard(context)
                return
            }
            if (result is ApiResult.Success && scopeValidationPending) {
                val restore = DashboardScopePersistence.resolve(requestedScope, result.value)
                scopeValidationPending = false
                if (restore.scope != requestedScope) {
                    repository.selectScope(restore.scope)
                    if (persistDashboardScope) rememberDashboardScope(restore.scope, scopePersistenceRevision)
                    configRequested = false
                    mutableState.value = mutableState.value.copy(launchers = null)
                }
                restore.readScope?.let { restoredScope ->
                    val restoredContext = repository.readContext(restoredScope) ?: return
                    adoptOriginalContext(restoredContext)
                    result = repository.snapshot(restoredScope, restoredContext)
                    if (!repository.isCurrent(restoredContext)) return
                }
            }
            when (result) {
                is ApiResult.Success -> {
                    pollingBackoff.succeeded()
                    val accepted = originalContext ?: return
                    repository.retainSnapshot(accepted, result.value)
                    if (!repository.isCurrent(accepted)) return
                    savedExpiryJob?.cancel(); savedExpiryJob = null; savedSelection = null
                    val now = System.currentTimeMillis()
                    mutableState.value = mutableState.value.copy(
                        loading = false,
                        refreshing = false,
                        snapshot = result.value,
                        savedCopy = null, savedCopyVersion = null, originalReadContext = accepted,
                        writeAuthorized = repository.writesAllowed(),
                        error = null,
                        lastSuccessAt = now.takeIf { result.value.bridge != "disconnected" }
                            ?: mutableState.value.lastSuccessAt,
                        snapshotFailed = false,
                        authError = false,
                        refreshNotice = if (isManual) mutableState.value.refreshNotice else null,
                    )
                }
                is ApiResult.Failure -> {
                    pollingBackoff.failed()
                    val pairingRequired = result.error is ApiFailure.Http && result.error.retiresPairing()
                    val authError = result.error is ApiFailure.Redirect ||
                        result.error is ApiFailure.Http && result.error.status in setOf(401, 403)
                    mutableState.value = mutableState.value.copy(
                        loading = false,
                        refreshing = false,
                        error = describe(getApplication<Application>().resources, result.error),
                        paired = if (pairingRequired) false else mutableState.value.paired,
                        writeAuthorized = if (pairingRequired) false else repository.writesAllowed(),
                        pairingRequired = pairingRequired,
                        snapshotFailed = !pairingRequired,
                        authError = authError && !pairingRequired,
                    )
                    restoreSavedDashboard(context)
                }
                is ApiResult.NotModified -> {
                    pollingBackoff.succeeded()
                    mutableState.value = mutableState.value.copy(
                        loading = false,
                        refreshing = false,
                        error = null,
                        lastSuccessAt = System.currentTimeMillis().takeIf {
                            mutableState.value.snapshot?.bridge != "disconnected"
                        } ?: mutableState.value.lastSuccessAt,
                        snapshotFailed = false,
                        authError = false,
                        refreshNotice = if (isManual) mutableState.value.refreshNotice else null,
                    )
                }
            }
        } finally {
            requestInFlight.set(false)
            mutableState.value = mutableState.value.copy(
                refreshing = if (isManual) false else mutableState.value.refreshing,
                requestStartedAt = null,
                requestSettled = mutableState.value.requestSettled + 1,
            )
        }
    }

    private fun syncConnection() {
        val connection = repository.connection.value
        mutableState.value = mutableState.value.copy(
            configured = connection != null,
            origin = connection?.origin?.value,
            label = connection?.label,
            paired = connection?.isPaired == true,
            writeAuthorized = repository.writesAllowed(),
            pairingRequired = false,
            loading = false,
            snapshotFailed = false,
            authError = false,
            requestStartedAt = null,
        )
    }

    private fun pollDelay(snapshot: SnapshotResponse?): Long {
        val base = snapshot?.let(DashboardHostHealthModel::pollMs) ?: 5_000L
        return pollingBackoff.delayAfter(base)
    }



    private fun originError(error: IllegalArgumentException): String =
        error.message?.substringAfter("Invalid Collie origin: ", "")?.takeIf(String::isNotBlank)?.let {
            getApplication<Application>().getString(R.string.origin_invalid_detail, it)
        } ?: getApplication<Application>().getString(R.string.origin_invalid)

    companion object {
        fun describe(resources: Resources, failure: ApiFailure): String = when (failure) {
            is ApiFailure.Redirect -> resources.getString(R.string.error_proxy_sign_in, failure.status)
            is ApiFailure.Http -> when {
                failure.source == com.lateapex.collie.network.FailureSource.GATEWAY && failure.factor == com.lateapex.collie.network.FailureFactor.IDENTITY -> resources.getString(R.string.proxy_identity_required)
                failure.source == com.lateapex.collie.network.FailureSource.GATEWAY && failure.factor == com.lateapex.collie.network.FailureFactor.DEVICE -> resources.getString(R.string.proxy_identity_binding_required)
                failure.retiresPairing() -> resources.getString(R.string.error_device_not_paired)
                failure.message == "device not authorised" -> resources.getString(R.string.error_device_unauthorised)
                else -> failure.message ?: resources.getString(R.string.error_http, failure.status)
            }
            is ApiFailure.Network -> failure.message ?: resources.getString(R.string.error_network)
            is ApiFailure.Protocol -> failure.message
            ApiFailure.Timeout -> resources.getString(R.string.error_timeout)
        }
    }
}

/** Small, lifecycle-independent model so dashboard scope navigation survives Activity recreation. */
internal class ScopeBackStack {
    private val scopes = ArrayDeque<Scope>()

    fun record(scope: Scope) {
        if (scopes.lastOrNull() != scope) scopes.addLast(scope)
    }

    fun pop(): Scope? = scopes.removeLastOrNull()

    fun clear() = scopes.clear()
}

/** Validates durable navigation against an unscoped fresh roster before it drives the dashboard. */
internal object DashboardScopePersistence {
    /**
     * Resolves a durable selection from an unscoped roster. A non-null [Restore.readScope]
     * deliberately requires a second read: the validating roster must never masquerade as the
     * filtered dashboard response.
     */
    fun resolve(scope: Scope, snapshot: SnapshotResponse): Restore {
        val servers = snapshot.servers.orEmpty()
        val leadId = servers.firstOrNull { it.isLead }?.id
        val host = when {
            scope.host == null -> null
            servers.any { it.id == scope.host } -> scope.host
            else -> return Restore(Scope(), null)
        }
        if (scope.viewAll) return reread(Scope(host = host, viewAll = true))
        val session = scope.session ?: return reread(Scope(host = host))
        val hostKey = host ?: leadId
        val available = snapshot.sessions.any {
            it.name == session && it.reachable && (it.host == null || it.host == hostKey)
        }
        return reread(if (available) Scope(host = host, session = session) else Scope(host = host))
    }

    fun validate(scope: Scope, snapshot: SnapshotResponse): Scope = resolve(scope, snapshot).scope

    private fun reread(scope: Scope): Restore = Restore(scope, scope.takeUnless { it == Scope() })

    data class Restore(val scope: Scope, val readScope: Scope?)
}

/** A Space inherits an explicit ambient session; absence deliberately resolves to server primary. */
internal object DashboardNavigationModel {
    fun spaceSession(scope: Scope): String? = scope.session
}
