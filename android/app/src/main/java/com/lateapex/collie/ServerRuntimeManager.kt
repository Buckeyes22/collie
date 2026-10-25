package com.lateapex.collie

import com.lateapex.collie.data.ServerRegistryRecord
import com.lateapex.collie.data.ServerRegistryStore
import com.lateapex.collie.domain.ServerId
import com.lateapex.collie.ui.LaneCleanupResult
import com.lateapex.collie.ui.OwnedDestinationLane
import com.lateapex.collie.ui.OwnedDestinationLaneFactory
import com.lateapex.collie.ui.FailureEvidence
import java.util.concurrent.atomic.AtomicBoolean

/** Composes explicit committed records only. Startup legacy import remains dormant. */
internal class ServerRuntimeManager(
    private val registry: ServerRegistryStore,
    private val factory: ServerRuntimeFactory,
    private val startupReady: () -> Boolean = { true },
) : OwnedDestinationLaneFactory, AutoCloseable {
    private val lock = Any()
    private val runtimes = linkedMapOf<ServerId, ServerRuntime>()
    private val closed = AtomicBoolean(false)
    private var draining = false
    private var requested = false
    private val reconcileQueued = AtomicBoolean(false)
    @Volatile private var initialized = false
    private val observation = registry.observe { if (initialized) enqueueReconcile() }

    init {
        // Initial availability is synchronous. Later store callbacks may originate under a
        // repository admission lock and must never enter sibling repositories on that stack.
        try {
            reconcileNow()
            initialized = true
            enqueueReconcile() // Re-read changes that raced the initial construction capture.
        } catch (failure: Throwable) {
            closed.set(true)
            observation.close()
            throw failure
        }
    }

    private fun enqueueReconcile() {
        if (closed.get() || !reconcileQueued.compareAndSet(false, true)) return
        reconciliationExecutor.execute {
            reconcileQueued.set(false)
            if (!closed.get()) runCatching { reconcileNow() }
        }
    }

    fun all(): List<ServerRuntime> = synchronized(lock) {
        runtimes.values.sortedWith(compareBy<ServerRuntime> { it.record.savedServer.sortOrder }
            .thenBy { it.owner.serverId.value })
    }

    fun find(serverId: ServerId): ServerRuntime? = synchronized(lock) { runtimes[serverId] }

    /** Joins work already enqueued by registry callbacks without moving it onto the caller's
     * admission stack. Tests use this after an explicit reconcile that may have coalesced with
     * the executor's active drainer, and after notification delivery before inspecting effects. */
    internal fun awaitQueuedReconciliationForTesting() {
        reconciliationExecutor.submit {}.get(10, java.util.concurrent.TimeUnit.SECONDS)
    }

    /** Notifications are triggers; stale payloads never become authority. Reentrant edits coalesce. */
    fun reconcileNow() {
        synchronized(lock) {
            if (closed.get()) return
            requested = true
            if (draining) return
            draining = true
        }
        while (true) {
            val work = synchronized(lock) {
                if (closed.get() || !requested) { draining = false; false }
                else { requested = false; true }
            }
            if (!work) return
            try { reconcileCommitted() }
            catch (failure: Throwable) {
                synchronized(lock) { draining = false }
                throw failure
            }
        }
    }

    private fun reconcileCommitted() {
        if (!startupReady()) return
        val capture = registry.capture()
        val desired = capture.records.associateBy { it.serverId }
        for (old in all()) {
            val current = desired[old.owner.serverId]
            if (current != null && sameCredential(old.record, current)) {
                old.record = current
            } else {
                synchronized(lock) { runtimes.remove(old.owner.serverId, old) }
                factory.retireRuntime(old, removed = current == null)
            }
        }
        for (record in capture.records) {
            if (closed.get()) break
            if (find(record.serverId) != null) continue
            val runtime = runCatching { factory.createRuntime(record) }.getOrNull() ?: continue
            val installed = synchronized(lock) {
                if (closed.get() || !sameCredential(record, registry.find(record.serverId)) || runtimes.containsKey(record.serverId)) false
                else { runtimes[record.serverId] = runtime; true }
            }
            if (!installed) runtime.lanes().forEach { runCatching { factory.dispose(it) } }
        }
        factory.retryPendingDisposals()
    }

    override fun open(record: ServerRegistryRecord): OwnedDestinationLane? {
        if (closed.get() || !startupReady()) return null
        val lane = factory.openOwnedLane(record, ServerRuntimeLaneKind.DESTINATION) ?: return null
        if (closed.get() || !startupReady()) { factory.dispose(lane); return null }
        return OwnedDestinationLane(lane.repository, lane.connectionStore, lane.imageLoader, lane.proxyCoordinator)
    }

    override fun dispose(lane: OwnedDestinationLane): LaneCleanupResult = try {
        if (factory.disposeOwnedRepository(lane.repository)) LaneCleanupResult.Complete else LaneCleanupResult.Pending
    } catch (failure: Exception) { LaneCleanupResult.Failed(FailureEvidence(failure)) }

    /** This receipt was read back with the registry retirement. Never selects another owner. */
    internal fun finishManagementRetirement(receipt: com.lateapex.collie.data.SavedServerRemovalReceipt): Boolean {
        val original = synchronized(lock) {
            runtimes[receipt.id]?.takeIf { it.owner.credentialIncarnation == receipt.credentialIncarnation }?.also {
                runtimes.remove(receipt.id, it)
            }
        }
        original?.let { factory.retireRuntime(it, removed = receipt.kind == "remove") }
        return factory.finishManagementRetirement(receipt)
    }

    override fun close() {
        if (closed.compareAndSet(false, true)) {
            observation.close()
            synchronized(lock) { runtimes.clear() }
        }
        // Repeated close retries retained original cleanup, including destination lanes.
        factory.closeOwnedLanes()
    }

    private fun sameCredential(first: ServerRegistryRecord, second: ServerRegistryRecord?): Boolean =
        second != null && first.serverId == second.serverId &&
            first.credentialIncarnationId == second.credentialIncarnationId && first.activeConnection === second.activeConnection
    private companion object {
        val reconciliationExecutor = java.util.concurrent.Executors.newSingleThreadExecutor { task ->
            Thread(task, "collie-runtime-reconciliation").apply { isDaemon = true }
        }
    }

}
