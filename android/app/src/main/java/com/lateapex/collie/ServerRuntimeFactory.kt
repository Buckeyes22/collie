package com.lateapex.collie

import android.content.Context
import com.lateapex.collie.auth.KeystoreProxySigningKey
import com.lateapex.collie.auth.ProxyBindingRetirement
import com.lateapex.collie.auth.ProxySignInCoordinator
import com.lateapex.collie.data.AndroidKeystoreCipher
import com.lateapex.collie.data.CollieRepository
import com.lateapex.collie.data.ConnectionStore
import com.lateapex.collie.data.EncryptedConnectionStore
import com.lateapex.collie.data.LaneOwner
import com.lateapex.collie.data.MachineRuleAttemptStore
import com.lateapex.collie.data.OwnerAdmissionCoordinator
import com.lateapex.collie.data.RuntimeOwnerConnectionStore
import com.lateapex.collie.data.RegistryServerConnectionStore
import com.lateapex.collie.data.ScopedImageBudget
import com.lateapex.collie.data.ScopedImageLoader
import com.lateapex.collie.data.ServerConnectionStore
import com.lateapex.collie.data.ServerRegistryRecord
import com.lateapex.collie.data.ServerRegistryStore
import com.lateapex.collie.data.LaunchIntentStore
import com.lateapex.collie.data.OfflineContentStore
import com.lateapex.collie.data.ProxyIdentityStore
import com.lateapex.collie.diagnostics.DiagnosticsRecorder
import com.lateapex.collie.domain.Connection
import com.lateapex.collie.domain.ServerId
import com.lateapex.collie.network.CollieApi
import com.lateapex.collie.network.CollieApiClient
import com.lateapex.collie.network.OriginValidator
import com.lateapex.collie.network.OwnerBoundTransport
import com.lateapex.collie.network.ProxyIdentityInterceptor
import com.lateapex.collie.notifications.NativePushReceiverCustody
import com.lateapex.collie.notifications.NativePushOwner
import com.lateapex.collie.notifications.NativePushRegistry
import com.lateapex.collie.notifications.OwnerBoundNativePushStore
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

internal enum class ServerRuntimeLaneKind { OVERVIEW, INTERACTIVE, BACKGROUND, DESTINATION }

/** One server's three independent execution lanes. Metadata updates replace [record] in place. */
internal class ServerRuntime internal constructor(
    @Volatile var record: ServerRegistryRecord,
    val owner: LaneOwner,
    private val overviewLane: ServerRuntimeLane,
    val interactive: ServerRuntimeLane,
    val background: ServerRuntimeLane,
) {
    val overview = ServerOverviewLane(overviewLane)
    internal fun lanes(): List<ServerRuntimeLane> = listOf(overviewLane, interactive, background)
}

/** Overview consumers receive only read operations and explicit scope, never mutation methods. */
internal class ServerOverviewLane internal constructor(private val lane: ServerRuntimeLane) {
    val owner get() = lane.owner
    fun readContext(scope: com.lateapex.collie.domain.Scope) = lane.repository.readContext(scope, null)
    fun isCurrent(actor: com.lateapex.collie.data.ScopedReadContext) = lane.repository.isCurrent(actor)
    suspend fun snapshot(scope: com.lateapex.collie.domain.Scope, actor: com.lateapex.collie.data.ScopedReadContext) =
        lane.repository.snapshot(scope, actor)
    suspend fun config(scope: com.lateapex.collie.domain.Scope, actor: com.lateapex.collie.data.ScopedReadContext) =
        lane.repository.config(scope, actor)
}

/** The lane owns its repository, immutable transport projection, image reader and observer handles. */
internal class ServerRuntimeLane internal constructor(
    val kind: ServerRuntimeLaneKind,
    val owner: LaneOwner,
    val repository: CollieRepository,
    val connectionStore: RegistryServerConnectionStore,
    val transport: OwnerBoundTransport,
    val proxyCoordinator: ProxySignInCoordinator,
    val imageLoader: ScopedImageLoader,
    val pushAccess: OwnerBoundPushAccess,
    internal val observations: List<AutoCloseable>,
)

/** This handle cannot be obtained from a ServerId tuple alone; every access rechecks its actor. */
internal class OwnerBoundPushAccess internal constructor(
    val owner: LaneOwner,
    private val projection: ServerConnectionStore,
    private val repository: CollieRepository,
    private val store: OwnerBoundNativePushStore,
    private val pushRegistry: NativePushRegistry,
) {
    fun read(actor: com.lateapex.collie.data.ScopedReadContext): com.lateapex.collie.notifications.PushEnrollment? =
        withAdmittedActor(actor) { store.read() }

    fun write(actor: com.lateapex.collie.data.ScopedReadContext, state: com.lateapex.collie.notifications.PushEnrollment): Boolean =
        withAdmittedActor(actor) { store.write(state); true } == true

    fun compareAndSet(
        actor: com.lateapex.collie.data.ScopedReadContext,
        expected: com.lateapex.collie.notifications.PushEnrollment,
        replacement: com.lateapex.collie.notifications.PushEnrollment,
    ): Boolean = withAdmittedActor(actor) { store.compareAndSet(expected, replacement) } == true

    fun accept(
        actor: com.lateapex.collie.data.ScopedReadContext,
        content: ByteArray,
        decrypted: Boolean,
        instance: String,
    ): NativePushReceiverCustody.Accepted? = withAdmittedActor(actor) {
        NativePushReceiverCustody(store, { captured ->
            captured.origin == actor.connection.origin.value &&
                captured.credentialHash == store.owner.credentialHash &&
                captured.incarnation == owner.credentialIncarnation && isAdmitted(actor)
        }).accept(content, decrypted, instance)
    }

    /** Maintenance remains available after closure to preserve the original owner's retirement. */
    fun retireOriginalOwner() { pushRegistry.retire(store.owner) }

    private fun <T> withAdmittedActor(
        actor: com.lateapex.collie.data.ScopedReadContext,
        action: () -> T,
    ): T? {
        if (!isAdmitted(actor)) return null
        val result = action()
        // The encrypted registry may finish an inert ledger write after closure. The actor-aware
        // result is discarded, so receiver/display or enrollment effects cannot be accepted.
        return result.takeIf { isAdmitted(actor) }
    }

    private fun isAdmitted(actor: com.lateapex.collie.data.ScopedReadContext): Boolean {
        val lease = actor.publicationLease() ?: return false
        if (lease.owner != owner || actor.committedServerId != owner.serverId || !repository.isCurrent(actor)) return false
        val committed = runCatching { projection.captureServerCommitted() }.getOrNull() ?: return false
        return committed.connection === actor.connection && committed.credentialIncarnationId == owner.credentialIncarnation
    }
}

/**
 * Composes the existing one-server runtime and saved-server lanes from the same construction path.
 * It never imports the legacy connection, assigns it a ServerId, or follows dashboard selection.
 */
internal class ServerRuntimeFactory(
    private val context: Context,
    private val json: Json,
    private val originValidator: OriginValidator,
    private val registry: ServerRegistryStore,
    private val sharedHttpClient: OkHttpClient,
    private val proxyIdentityStore: ProxyIdentityStore,
    private val proxySigningKey: com.lateapex.collie.auth.ProxySigningKey,
    private val ownerAdmission: OwnerAdmissionCoordinator,
    private val imageBudget: ScopedImageBudget,
    private val pushRegistry: NativePushRegistry,
    private val launchIntentStore: LaunchIntentStore,
    private val machineRuleAttemptStore: MachineRuleAttemptStore,
    private val offlineContentStore: OfflineContentStore,
    private val onReadRetired: (com.lateapex.collie.data.AuthorityRetirement, com.lateapex.collie.data.SavedServerCustodyRoute) -> Unit = { _, _ -> },
    private val onSavedOwnerRetired: (ServerId, String, com.lateapex.collie.data.ScopedCustodyOwner) -> Unit = { _, _, _ -> },
    private val onPushRetired: (NativePushOwner, com.lateapex.collie.notifications.PushEnrollment) -> Unit = { _, _ -> },
    private val onPushBindingRetired: (ProxyBindingRetirement) -> Unit = {},
) {
    private val closed = java.util.concurrent.atomic.AtomicBoolean(false)
    @Volatile internal var beforeLanePublicationForTesting: (ServerRuntimeLane) -> Unit = {}
    private val pendingLanes = ConcurrentHashMap.newKeySet<ServerRuntimeLane>()
    private val pendingConstruction = ConcurrentHashMap.newKeySet<PendingLaneCleanup>()
    private val lanesByRepository = ConcurrentHashMap<CollieRepository, ServerRuntimeLane>()
    private val constructionLock = Any()
    private val constructions = mutableMapOf<LaneOwner, Int>()

    fun createRuntime(record: ServerRegistryRecord): ServerRuntime? {
        if (closed.get()) return null
        val connection = record.activeConnection?.takeIf { it.isPaired } ?: return null
        val incarnation = record.credentialIncarnationId ?: return null
        val owner = LaneOwner(record.serverId, incarnation)
        val opened = mutableListOf<ServerRuntimeLane>()
        var transferred = false
        try {
            val overview = openOwnedLane(record, ServerRuntimeLaneKind.OVERVIEW) ?: return null
            opened += overview
            val interactive = openOwnedLane(record, ServerRuntimeLaneKind.INTERACTIVE) ?: return null
            opened += interactive
            val background = openOwnedLane(record, ServerRuntimeLaneKind.BACKGROUND) ?: return null
            opened += background
            if (!sameCommittedRecord(registry.find(record.serverId), record, connection, incarnation)) return null
            return ServerRuntime(record, owner, overview, interactive, background).also { transferred = true }
        } catch (failure: Throwable) {
            throw failure
        } finally {
            // A partial, refused composition must not strand projections or owner registrations.
            if (!transferred) opened.forEach { lane -> runCatching { dispose(lane) } }
        }
    }

    /** MS-017 resolver seam: each destination gets a new exact projection and fresh lane. */
    fun openOwnedLane(record: ServerRegistryRecord, kind: ServerRuntimeLaneKind = ServerRuntimeLaneKind.DESTINATION): ServerRuntimeLane? {
        if (closed.get()) return null
        val connection = record.activeConnection?.takeIf { it.isPaired } ?: return null
        val incarnation = record.credentialIncarnationId ?: return null
        if (!sameCommittedRecord(registry.find(record.serverId), record, connection, incarnation)) return null
        val constructionOwner = LaneOwner(record.serverId, incarnation)
        synchronized(constructionLock) {
            if (closed.get() || !sameCommittedRecord(registry.find(record.serverId), record, connection, incarnation)) return null
            constructions[constructionOwner] = (constructions[constructionOwner] ?: 0) + 1
        }
        try {
        val projection = RegistryServerConnectionStore(registry, record.serverId)
        var repository: CollieRepository? = null
        var transport: OwnerBoundTransport? = null
        var loader: ScopedImageLoader? = null
        var coordinator: ProxySignInCoordinator? = null
        val observations = mutableListOf<AutoCloseable>()
        try {
            val owner = LaneOwner(record.serverId, incarnation)
            val boundTransport = OwnerBoundTransport.create(
                owner = owner,
                connection = connection,
                projection = projection,
                actorProvider = { repository?.readContext() },
                actorValidator = { actor -> repository?.isCurrent(actor) == true },
                sharedClient = sharedHttpClient,
                json = json,
                coordinatorFactory = { binding ->
                    ProxySignInCoordinator(
                        proxyIdentityStore, proxySigningKey,
                        current = binding::currentConnection,
                        context = binding::currentActor,
                        actorCurrent = binding::isCurrent,
                    ).also { coordinator = it }
                },
            )
            transport = boundTransport
            val repo = CollieRepository(
                boundTransport.api, RuntimeOwnerConnectionStore(projection, projection.captureServerCommitted().also { witness ->
                    check(witness.connection === connection && witness.credentialIncarnationId == incarnation)
                }), originValidator,
                launchIntentStore = launchIntentStore,
                intentJson = json,
                machineRuleAttemptStore = machineRuleAttemptStore,
                offlineContentStore = offlineContentStore,
                ownerAdmissionCoordinator = ownerAdmission,
            )
            repository = repo
            val laneCoordinator = requireNotNull(coordinator)
            val pushOwner = NativePushOwner(record.serverId, incarnation, connection.origin.value, credentialHash(connection))
            val pushStore = OwnerBoundNativePushStore(pushRegistry, pushOwner)
            val pushAccess = OwnerBoundPushAccess(owner, projection, repo, pushStore, pushRegistry)
            observations += repo.onReadContextRetired { event ->
                boundTransport.retire(event)
                val version = event.custodyVersion
                if (version != null && version.connectionIncarnation == incarnation) {
                    val route = com.lateapex.collie.data.SavedServerCustodyRoute(record.serverId, incarnation, version.owner)
                    onReadRetired(event, route)
                    laneCoordinator.retire(event, owner)
                }
            }
            observations += repo.onAuthorityRetired { event ->
                if (event.ownerWide && event.owner != null && event.custodyVersion?.connectionIncarnation == incarnation) {
                    val destructive = event.reason in setOf(
                        com.lateapex.collie.data.AuthorityInvalidation.PAIRING_RETIRED,
                        com.lateapex.collie.data.AuthorityInvalidation.CONNECTION_CHANGED,
                        com.lateapex.collie.data.AuthorityInvalidation.DISCONNECTED,
                    )
                    laneCoordinator.retire(event, owner, removeRecord = destructive)
                    if (destructive) pushRegistry.retire(pushOwner)?.let { onPushRetired(pushOwner, it) }
                    if (destructive) onSavedOwnerRetired(record.serverId, incarnation, event.owner)
                }
            }
            observations += laneCoordinator.bindingLifecycle.observeOwner(record.serverId.value, incarnation) { event ->
                if (pushRegistry.enqueueRetirement(event)) {
                    onPushBindingRetired(event)
                    laneCoordinator.bindingLifecycle.acknowledge(event)
                }
            }
            loader = ScopedImageLoader(repo, sharedBudget = imageBudget)
            val lane = ServerRuntimeLane(kind, owner, repo, projection, boundTransport, laneCoordinator, loader, pushAccess, observations.toList())
            beforeLanePublicationForTesting(lane)
            lanesByRepository[repo] = lane
            if (closed.get() || !sameCommittedRecord(registry.find(record.serverId), record, connection, incarnation) ||
                projection.captureServerCommitted().connection !== connection) {
                dispose(lane)
                return null
            }
            return lane
        } catch (failure: Throwable) {
            val pending = PendingLaneCleanup(constructionOwner, projection, repository, loader, observations.toList())
            pendingConstruction += pending
            runCatching { pending.dispose() }
            throw failure
        }
        } finally {
            synchronized(constructionLock) {
                val count = requireNotNull(constructions[constructionOwner])
                if (count == 1) constructions.remove(constructionOwner) else constructions[constructionOwner] = count - 1
            }
        }
    }

    /** Committed owner replacement/removal closes every original lane before teardown. */
    fun retireRuntime(runtime: ServerRuntime, removed: Boolean) {
        runtime.record.activeConnection?.let { connection ->
            val witness = com.lateapex.collie.data.OwnerAdmissionWitness(runtime.owner.serverId, connection, runtime.owner.credentialIncarnation)
            ownerAdmission.closeRetiredOwner(witness, if (removed) com.lateapex.collie.data.OwnerAdmissionCloseReason.REMOVED
                else com.lateapex.collie.data.OwnerAdmissionCloseReason.CREDENTIAL_REPLACED)?.let(ownerAdmission::deliver)
        }
        runtime.lanes().forEach { lane -> runCatching { dispose(lane) } }
    }

    /** Finite exact-owner cleanup, including independent destination and interrupted lanes. */
    internal fun finishManagementRetirement(receipt: com.lateapex.collie.data.SavedServerRemovalReceipt): Boolean {
        val incarnation = receipt.credentialIncarnation ?: return true
        val owner = LaneOwner(receipt.id, incarnation)
        var complete = true
        lanesByRepository.values.iterator().asSequence().toList().filter { it.owner == owner }.forEach {
            if (!runCatching { dispose(it) }.getOrDefault(false)) complete = false
        }
        pendingLanes.iterator().asSequence().toList().filter { it.owner == owner }.forEach {
            if (!runCatching { dispose(it) }.getOrDefault(false)) complete = false
        }
        pendingConstruction.iterator().asSequence().toList().filter { it.owner == owner }.forEach {
            if (!runCatching { it.dispose() }.getOrDefault(false)) complete = false
        }
        return synchronized(constructionLock) {
            complete && (constructions[owner] ?: 0) == 0 && lanesByRepository.values.none { it.owner == owner } &&
                pendingLanes.none { it.owner == owner } && pendingConstruction.none { it.owner == owner }
        }
    }

    /** Close a lane; an incomplete repository keeps its original projection and callbacks. */
    fun dispose(lane: ServerRuntimeLane): Boolean {
        pendingLanes += lane
        lane.repository.dispose()
        if (!lane.repository.disposalComplete) return false
        lane.observations.asReversed().forEach { it.close() }
        lane.imageLoader.close()
        lane.connectionStore.close()
        pendingLanes -= lane
        lanesByRepository.remove(lane.repository, lane)
        return true
    }

    fun disposeOwnedRepository(repository: CollieRepository): Boolean =
        lanesByRepository[repository]?.let(::dispose) ?: run {
            repository.dispose()
            repository.disposalComplete
        }

    fun retryPendingDisposals(): Boolean {
        var complete = true
        pendingLanes.iterator().asSequence().toList().forEach { lane -> if (!runCatching { dispose(lane) }.getOrDefault(false)) complete = false }
        pendingConstruction.iterator().asSequence().toList().forEach { pending -> if (!runCatching { pending.dispose() }.getOrDefault(false)) complete = false }
        return complete
    }

    /** Includes destination lanes and any construction racing manager shutdown. */
    fun closeOwnedLanes(): Boolean {
        closed.set(true)
        lanesByRepository.values.iterator().asSequence().toList().forEach { lane ->
            pendingLanes += lane
            runCatching { dispose(lane) }
        }
        return retryPendingDisposals()
    }

    internal val ownedLaneCountForTesting: Int get() = lanesByRepository.size
    internal val pendingCleanupCountForTesting: Int get() = pendingLanes.size + pendingConstruction.size

    private fun sameCommittedRecord(
        current: ServerRegistryRecord?,
        original: ServerRegistryRecord,
        connection: Connection,
        incarnation: String,
    ): Boolean = current != null && current.serverId == original.serverId &&
        current.activeConnection === connection && current.credentialIncarnationId == incarnation

    private fun credentialHash(connection: Connection): String = MessageDigest.getInstance("SHA-256")
        .digest((connection.origin.value + "\u0000" + connection.token.orEmpty()).encodeToByteArray())
        .joinToString("") { "%02x".format(it.toInt() and 255) }

    /** Construction failure still owns these objects; retry never silently closes the projection. */
    private inner class PendingLaneCleanup(
        val owner: LaneOwner,
        private val projection: RegistryServerConnectionStore,
        private val repository: CollieRepository?,
        private val loader: ScopedImageLoader?,
        private val observations: List<AutoCloseable>,
    ) {
        fun dispose(): Boolean {
            repository?.dispose()
            if (repository != null && !repository.disposalComplete) return false
            observations.asReversed().forEach { it.close() }
            loader?.close()
            projection.close()
            pendingConstruction -= this
            return true
        }
    }
}
