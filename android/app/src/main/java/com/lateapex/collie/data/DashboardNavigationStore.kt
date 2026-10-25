package com.lateapex.collie.data

import android.content.Context
import com.lateapex.collie.domain.DashboardSelection
import com.lateapex.collie.domain.Scope
import com.lateapex.collie.domain.ServerId
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.serialization.Serializable

/** Presentation only. A selected ID/scope never supplies credentials or a restored actor. */
internal data class DashboardNavigationCapture(
    val revision: Long,
    val initializationId: String?,
    val selection: DashboardSelection?,
    val scopes: Map<ServerId, Scope>,
) { override fun toString() = "DashboardNavigationCapture(revision=$revision, initialized=${initializationId != null})" }

internal sealed interface NavigationMutationResult {
    data class Committed(val capture: DashboardNavigationCapture) : NavigationMutationResult
    data class Conflict(val current: DashboardNavigationCapture) : NavigationMutationResult
}

/** A local commit can be admitted under an owner fence without invoking observers there. */
internal class DeferredNavigationMutation internal constructor(
    val result: NavigationMutationResult,
    private val notification: () -> Unit,
) {
    private val delivered = java.util.concurrent.atomic.AtomicBoolean(false)
    fun publish() { if (delivered.compareAndSet(false, true)) notification() }
}

@Serializable private data class StoredDashboardScope(val serverId: String, val host: String?, val session: String?, val viewAll: Boolean)
@Serializable private data class StoredDashboardNavigation(
    val schema: Int = 1,
    val revision: Long,
    val initializationId: String,
    val selectedServerId: String?, // null is the AllServers marker, never an owner fallback
    val scopes: List<StoredDashboardScope>,
)

/** Encrypted revisioned presentation state. It stores no connection or runtime authority. */
internal class DashboardNavigationStore(
    context: Context,
    cipher: SecretCipher = AndroidKeystoreCipher("com.lateapex.collie.dashboard-navigation.v1", "collie-dashboard-navigation-v1".encodeToByteArray()),
) {
    private val file = VerifiedEncryptedStateFile(context, "dashboard-navigation-v1", cipher,
        StoredDashboardNavigation.serializer(), ::validateNavigation)

    private val observers = CopyOnWriteArrayList<(DashboardNavigationCapture) -> Unit>()

    fun capture(): DashboardNavigationCapture = synchronized(file.lock) {
        file.read()?.capture() ?: DashboardNavigationCapture(0, null, null, emptyMap())
    }

    fun observe(observer: (DashboardNavigationCapture) -> Unit): AutoCloseable {
        val initial = capture()
        observers += observer
        runCatching { observer(capture().takeIf { it.revision >= initial.revision } ?: initial) }
        return AutoCloseable { observers -= observer }
    }

    fun initializeIfAbsent(migrationId: String, importedId: ServerId?, hint: Scope): DashboardNavigationCapture = synchronized(file.lock) {
        file.read()?.let {
            check(it.initializationId == migrationId) { "Navigation belongs to a different initialization" }
            return@synchronized it.capture() // Never overwrite an existing committed selection on retry.
        }
        val next = StoredDashboardNavigation(revision = 1, initializationId = migrationId,
            selectedServerId = importedId?.value,
            scopes = importedId?.let { listOf(StoredDashboardScope(it.value, hint.host, hint.session, hint.viewAll)) }.orEmpty())
        file.write(next)
        requireNotNull(file.read()).capture()
    }.also(::publish)

    fun select(expectedRevision: Long, selection: DashboardSelection): NavigationMutationResult = mutate(expectedRevision) { current ->
        current.copy(selectedServerId = when (selection) {
            DashboardSelection.AllServers -> null
            is DashboardSelection.OneServer -> selection.serverId.value
        })
    }

    fun rememberScope(expectedRevision: Long, serverId: ServerId, scope: Scope): NavigationMutationResult = mutate(expectedRevision) { current ->
        withScope(current, serverId, scope)
    }

    /** Caller publishes the receipt only after releasing repository/credential admission locks. */
    fun rememberScopeDeferred(expectedRevision: Long, serverId: ServerId, scope: Scope): DeferredNavigationMutation =
        mutateDeferred(expectedRevision) { current -> withScope(current, serverId, scope) }

    private fun withScope(current: StoredDashboardNavigation, serverId: ServerId, scope: Scope): StoredDashboardNavigation {
        val existing = current.scopes.firstOrNull { it.serverId == serverId.value }
        val nextScope = StoredDashboardScope(serverId.value, scope.host, scope.session, scope.viewAll)
        val scopes = if (existing == null) current.scopes + nextScope
            else current.scopes.map { if (it.serverId == serverId.value) nextScope else it }
        return current.copy(scopes = scopes)
    }

    /** Remove a retired owner's inert hint without changing the selected dashboard. */
    fun forgetScope(expectedRevision: Long, serverId: ServerId): NavigationMutationResult = mutate(expectedRevision) { current ->
        current.copy(scopes = current.scopes.filterNot { it.serverId == serverId.value })
    }

    /** Called only for a registry-proven durable retirement, never an arbitrary UI address. */
    internal fun retireSavedServer(receipt: SavedServerRemovalReceipt): Boolean {
        receipt.validate()
        // Re-pair keeps the same saved destination and its presentation hint.
        if (receipt.kind != "remove") return true
        val committed = synchronized(file.lock) {
            val prior = file.read()?.takeIf { it.initializationId.isNotBlank() }
                ?: throw IllegalStateException("Dashboard navigation is not initialized")
            val transformed = prior.copy(
                scopes = prior.scopes.filterNot { it.serverId == receipt.serverId },
                selectedServerId = if (prior.revision == receipt.originalNavigationRevision &&
                    prior.selectedServerId == receipt.serverId) null else prior.selectedServerId,
            )
            if (transformed == prior) return@synchronized null
            val next = transformed.copy(revision = Math.addExact(prior.revision, 1L))
            validateNavigation(next)
            file.write(next)
            val actual = requireNotNull(file.read())
            check(actual == next) { "Retired navigation cleanup was not read back" }
            actual.capture()
        }
        committed?.let(::publish)
        return true
    }

    /** Reconcile only the exact missing selection observed by the caller; never overwrites a newer choice. */
    fun reconcileRemovedSelection(expectedRevision: Long, removedServerId: ServerId): NavigationMutationResult {
        val result = synchronized(file.lock) {
            val prior = file.read()?.takeIf { it.initializationId.isNotBlank() }
                ?: throw IllegalStateException("Dashboard navigation is not initialized")
            if (prior.revision != expectedRevision ||
                prior.selectedServerId != removedServerId.value) {
                return@synchronized NavigationMutationResult.Conflict(prior.capture())
            }
            val next = prior.copy(
                revision = Math.addExact(prior.revision, 1L),
                selectedServerId = null,
                scopes = prior.scopes.filterNot { it.serverId == removedServerId.value },
            )
            validateNavigation(next)
            file.write(next)
            NavigationMutationResult.Committed(requireNotNull(file.read()).capture())
        }
        if (result is NavigationMutationResult.Committed) publish(result.capture)
        return result
    }

    private fun mutate(expectedRevision: Long, transform: (StoredDashboardNavigation) -> StoredDashboardNavigation): NavigationMutationResult {
        val deferred = mutateDeferred(expectedRevision, transform)
        deferred.publish()
        return deferred.result
    }

    private fun mutateDeferred(expectedRevision: Long, transform: (StoredDashboardNavigation) -> StoredDashboardNavigation): DeferredNavigationMutation {
        val result = synchronized(file.lock) {
            val prior = file.read()?.takeIf { it.initializationId.isNotBlank() }
                ?: throw IllegalStateException("Dashboard navigation is not initialized")
            if (prior.revision != expectedRevision) return@synchronized NavigationMutationResult.Conflict(prior.capture())
            val transformed = transform(prior)
            if (transformed.scopes.size > EncryptedServerRegistryStore.MAX_SERVERS) {
                throw IllegalStateException("Dashboard scope capacity is exhausted")
            }
            if (transformed == prior) return@synchronized NavigationMutationResult.Committed(prior.capture())
            val next = transformed.copy(revision = Math.addExact(prior.revision, 1L))
            validateNavigation(next)
            file.write(next)
            NavigationMutationResult.Committed(requireNotNull(file.read()).capture())
        }
        return DeferredNavigationMutation(result) {
            if (result is NavigationMutationResult.Committed && result.capture.revision > expectedRevision) publish(result.capture)
        }
    }

    private fun publish(capture: DashboardNavigationCapture) {
        observers.forEach { observer -> runCatching { observer(this.capture().takeIf { it.revision >= capture.revision } ?: capture) } }
    }
}

internal sealed interface DashboardSelectionState {
    data object RecoveryRequired : DashboardSelectionState
    data object Onboarding : DashboardSelectionState
    data object AllServersUnavailable : DashboardSelectionState
    data class OneServer(val record: ServerRegistryRecord, val scopeHint: Scope?) : DashboardSelectionState
}

/** Resolves presentation state only. It never creates a runtime or supplies connection authority. */
internal class DashboardSelectionController(
    private val navigation: DashboardNavigationStore,
    private val registry: ServerRegistryStore,
) {
    fun capture(): Pair<DashboardNavigationCapture, DashboardSelectionState> {
        val nav = navigation.capture()
        val servers = registry.capture()
        val state = when {
            nav.initializationId == null || nav.selection == null -> DashboardSelectionState.RecoveryRequired
            nav.selection == DashboardSelection.AllServers -> if (servers.records.isEmpty()) {
                DashboardSelectionState.Onboarding
            } else DashboardSelectionState.AllServersUnavailable
            else -> {
                val id = (nav.selection as DashboardSelection.OneServer).serverId
                val record = servers.find(id)
                when {
                    record != null -> DashboardSelectionState.OneServer(record, nav.scopes[id])
                    servers.records.isEmpty() -> DashboardSelectionState.Onboarding
                    else -> DashboardSelectionState.AllServersUnavailable
                }
            }
        }
        return nav to state
    }

    fun observe(observer: (DashboardNavigationCapture, DashboardSelectionState) -> Unit): AutoCloseable {
        var closed = false
        val gate = Any()
        fun publish() {
            val isOpen = synchronized(gate) { !closed }
            if (!isOpen) return
            runCatching { val (nav, state) = capture(); observer(nav, state) }
        }
        val navRegistration = navigation.observe { publish() }
        val registryRegistration = try { registry.observe { publish() } } catch (failure: Exception) {
            navRegistration.close()
            throw failure
        }
        return AutoCloseable {
            synchronized(gate) { closed = true }
            navRegistration.close()
            registryRegistration.close()
        }
    }

    fun select(expectedRevision: Long, selection: DashboardSelection): NavigationMutationResult {
        if (selection is DashboardSelection.OneServer && registry.find(selection.serverId) == null) {
            return NavigationMutationResult.Conflict(navigation.capture())
        }
        return navigation.select(expectedRevision, selection)
    }

    fun rememberScope(expectedRevision: Long, serverId: ServerId, scope: Scope): NavigationMutationResult {
        if (registry.find(serverId) == null) return NavigationMutationResult.Conflict(navigation.capture())
        return navigation.rememberScope(expectedRevision, serverId, scope)
    }

    fun reconcileRemovedSelection(expectedRevision: Long, serverId: ServerId): NavigationMutationResult =
        navigation.reconcileRemovedSelection(expectedRevision, serverId)

    fun forgetScope(expectedRevision: Long, serverId: ServerId): NavigationMutationResult =
        navigation.forgetScope(expectedRevision, serverId)
}

private fun StoredDashboardNavigation.capture() = DashboardNavigationCapture(revision, initializationId,
    selectedServerId?.let { DashboardSelection.OneServer(ServerId.parse(it)) } ?: DashboardSelection.AllServers,
    scopes.associate { ServerId.parse(it.serverId) to Scope(it.host, it.session, it.viewAll) })

private fun validateNavigation(value: StoredDashboardNavigation) {
    require(value.schema == 1 && value.revision >= 1 && java.util.UUID.fromString(value.initializationId).toString() == value.initializationId)
    value.selectedServerId?.let(ServerId::parse)
    require(value.scopes.size <= EncryptedServerRegistryStore.MAX_SERVERS && value.scopes.map { it.serverId }.distinct().size == value.scopes.size)
    value.scopes.forEach {
        ServerId.parse(it.serverId)
        require(listOfNotNull(it.host, it.session).all { field -> field.length in 1..512 && field.none(Char::isISOControl) })
        require(!it.viewAll || it.session == null)
    }
}
