package com.lateapex.collie.data

import com.lateapex.collie.domain.Connection
import com.lateapex.collie.domain.ServerId
import java.util.UUID

/** The exact live credential identity shared by every repository lane for one saved server. */
internal class OwnerAdmissionWitness(
    val serverId: ServerId,
    val connection: Connection,
    val incarnation: String,
) {
    init { require(incarnation.isNotBlank()) }

    override fun equals(other: Any?): Boolean = other is OwnerAdmissionWitness &&
        serverId == other.serverId && connection === other.connection && incarnation == other.incarnation

    override fun hashCode(): Int = 31 * (31 * serverId.hashCode() + System.identityHashCode(connection)) + incarnation.hashCode()

    override fun toString(): String = "OwnerAdmissionWitness(serverId=$serverId, hasIncarnation=true)"
}

internal enum class OwnerAdmissionCloseReason { ACCESS_FROZEN, CONTROL_AUTHORITY_CHANGED, PAIRING_RETIRED, CREDENTIAL_REPLACED, REMOVED }

/** One immutable recipient captured when the owner fence closes. */
internal class OwnerAdmissionDelivery internal constructor(
    val eventId: String,
    val witness: OwnerAdmissionWitness,
    val reason: OwnerAdmissionCloseReason,
    val controlAuthority: String?,
    val refusal: AuthorityRefusal?,
    val leadEpoch: Long?,
    val lease: LanePublicationLease,
) {
    override fun toString(): String = "OwnerAdmissionDelivery(reason=$reason, lane=${lease.laneId})"
}

/** Work is snapshotted under the coordinator lock and delivered only after every lock is released. */
internal class OwnerAdmissionCloseWork internal constructor(
    val eventId: String,
    val witness: OwnerAdmissionWitness,
    val reason: OwnerAdmissionCloseReason,
    val controlAuthority: String?,
    internal val deliveries: List<Pair<(OwnerAdmissionDelivery) -> Boolean, OwnerAdmissionDelivery>>,
) {
    val recipients: List<OwnerAdmissionDelivery> get() = deliveries.map { it.second }
}

/**
 * Synchronous owner-wide admission fence shared by overview and interactive repository lanes.
 * The coordinator never samples a repository or invokes a callback while holding its lock.
 * Callers follow repository -> coordinator -> committed-store ordering for final admission.
 */
class OwnerAdmissionCoordinator internal constructor() {
    private val lock = Any()
    private val registrations = java.util.IdentityHashMap<LaneId, Registration>()
    private val owners = mutableMapOf<ServerId, OwnerState>()
    // Cleanup history is separate from current admission: successor adoption never erases old work.
    private val predecessors = mutableMapOf<OwnerAdmissionWitness, OwnerState>()

    private class Registration(val laneId: LaneId, val deliver: (OwnerAdmissionDelivery) -> Boolean) {
        var witness: OwnerAdmissionWitness? = null
        var lease: LanePublicationLease? = null
    }

    private class OwnerState(val witness: OwnerAdmissionWitness) {
        var closed = false
        var permanent = false
        var managementOperationId: String? = null
        val pending = linkedMapOf<String, MutableMap<LanePublicationLease, OwnerAdmissionDelivery>>()
        var controlAuthority: String? = null
    }

    /**
     * Closing unregisters a successfully disposed lane. Outstanding original owner cleanup must
     * first acknowledge its exact delivery; unregistering never substitutes for that cleanup.
     */
    internal fun registerLane(laneId: LaneId, deliver: (OwnerAdmissionDelivery) -> Boolean): AutoCloseable {
        val registration = Registration(laneId, deliver)
        synchronized(lock) {
            check(!registrations.containsKey(laneId)) { "Lane is already registered" }
            registrations[laneId] = registration
        }
        var closed = false
        return AutoCloseable {
            synchronized(lock) {
                if (closed) return@synchronized
                if (registrations[laneId] === registration) {
                    check(pendingDeliveryLocked(registration) == null) { "Original owner cleanup is still pending" }
                    registrations.remove(laneId)
                    prunePredecessorsLocked()
                }
                closed = true
            }
        }
    }

    /** Capture and publish a lane lease atomically against an owner close. */
    internal fun capture(
        projection: ServerConnectionStore,
        witness: OwnerAdmissionWitness,
        lease: LanePublicationLease,
    ): Boolean = synchronized(lock) {
        require(lease.owner == LaneOwner(witness.serverId, witness.incarnation))
        if (!isCommittedLocked(projection, witness)) {
            synchronizeFromProjectionLocked(projection)
            return@synchronized false
        }
        val registration = registrations[lease.laneId] ?: return@synchronized false
        val state = currentStateLocked(witness)
        if (state.closed) return@synchronized false
        registration.witness = witness
        registration.lease = lease
        prunePredecessorsLocked()
        true
    }

    /** Final callback-free coordinator check, called under the repository admission lock. */
    internal fun isAllowed(
        projection: ServerConnectionStore,
        witness: OwnerAdmissionWitness,
        lease: LanePublicationLease,
    ): Boolean = synchronized(lock) {
        if (!isCommittedLocked(projection, witness)) {
            synchronizeFromProjectionLocked(projection)
            return@synchronized false
        }
        val state = currentStateLocked(witness)
        val registration = registrations[lease.laneId] ?: return@synchronized false
        !state.closed && state.witness == witness && registration.witness == witness && registration.lease == lease
    }

    /** Shared write fence for compatibility gates that do not receive a ScopedReadContext. */
    internal fun isOwnerOpen(projection: ServerConnectionStore, witness: OwnerAdmissionWitness): Boolean =
        synchronized(lock) {
            if (!isCommittedLocked(projection, witness)) {
                synchronizeFromProjectionLocked(projection)
                return@synchronized false
            }
            !currentStateLocked(witness).closed
        }

    /** A stale delivery may ACK only after caller proves cleanup; it cannot affect a newer batch. */
    internal fun isDeliveryCurrent(delivery: OwnerAdmissionDelivery): Boolean = synchronized(lock) {
        val state = stateForCleanupLocked(delivery.witness) ?: return@synchronized false
        state.witness == delivery.witness &&
            state.pending[delivery.eventId]?.get(delivery.lease)?.reason == delivery.reason
    }

    /**
     * Record one owner-level control-authority baseline. A changed baseline closes every lane,
     * including lanes whose local baseline is still null.
     */
    internal fun observeControlAuthority(
        projection: ServerConnectionStore,
        witness: OwnerAdmissionWitness,
        authority: String,
    ): OwnerAdmissionCloseWork? =
        synchronized(lock) {
            if (!isCommittedLocked(projection, witness)) {
                synchronizeFromProjectionLocked(projection)
                return@synchronized null
            }
            val state = currentStateLocked(witness)
            val previous = state.controlAuthority
            if (previous == null) {
                state.controlAuthority = authority
                null
            } else if (previous == authority) null
            else {
                state.controlAuthority = authority
                closeLocked(state, OwnerAdmissionCloseReason.CONTROL_AUTHORITY_CHANGED, permanent = false, controlAuthority = authority)
            }
        }

    /** Close only this exact committed witness. A stale actor cannot close its successor. */
    internal fun closeOwner(
        projection: ServerConnectionStore,
        witness: OwnerAdmissionWitness,
        reason: OwnerAdmissionCloseReason,
        permanent: Boolean = false,
        refusal: AuthorityRefusal? = null,
        leadEpoch: Long? = null,
    ): OwnerAdmissionCloseWork? = synchronized(lock) {
        if (!isCommittedLocked(projection, witness)) {
            synchronizeFromProjectionLocked(projection)
            return@synchronized null
        }
        val state = currentStateLocked(witness)
        closeLocked(state, reason, permanent, refusal = refusal, leadEpoch = leadEpoch)
    }

    /** Close an owner after its exact retirement CAS committed; this method never adopts state. */
    internal fun closeRetiredOwner(
        witness: OwnerAdmissionWitness,
        reason: OwnerAdmissionCloseReason,
        refusal: AuthorityRefusal? = null,
    ): OwnerAdmissionCloseWork? = synchronized(lock) {
        val state = stateForCleanupLocked(witness) ?: return@synchronized null
        closeLocked(state, reason, permanent = true, refusal = refusal)
    }

    /** The caller already proved this exact durable registry retirement; no actor is minted. */
    internal fun closeManagementRetirement(receipt: SavedServerRemovalReceipt): List<OwnerAdmissionCloseWork> = synchronized(lock) {
        managementStatesLocked(receipt).flatMap { state ->
            if (state.managementOperationId == null) {
                state.managementOperationId = receipt.operationId
                listOf(closeLocked(state, if (receipt.kind == "remove") OwnerAdmissionCloseReason.REMOVED
                    else OwnerAdmissionCloseReason.CREDENTIAL_REPLACED, permanent = true))
            } else {
                check(state.managementOperationId == receipt.operationId)
                state.pending.map { (eventId, batch) ->
                    val deliveries = batch.values.mapNotNull { delivery ->
                        registrations[delivery.lease.laneId]?.let { it.deliver to delivery }
                    }
                    OwnerAdmissionCloseWork(eventId, state.witness,
                        batch.values.first().reason, null, deliveries)
                }
            }
        }
    }

    internal fun managementRetirementAcknowledged(receipt: SavedServerRemovalReceipt): Boolean = synchronized(lock) {
        managementStatesLocked(receipt).all { it.closed && it.pending.isEmpty() }
    }

    private fun managementStatesLocked(receipt: SavedServerRemovalReceipt): List<OwnerState> =
        (owners.values + predecessors.values).distinct().filter { state ->
            state.witness.serverId.value == receipt.serverId && state.witness.incarnation == receipt.credentialIncarnation &&
                removalOriginalOwner(state.witness.connection, state.witness.incarnation) == receipt.originalOwner
        }

    private fun currentStateLocked(witness: OwnerAdmissionWitness): OwnerState {
        val current = owners[witness.serverId]
        if (current != null && current.witness == witness) return current
        if (current != null) predecessors[current.witness] = current
        return OwnerState(witness).also { owners[witness.serverId] = it }
    }

    private fun isCommittedLocked(projection: ServerConnectionStore, witness: OwnerAdmissionWitness): Boolean {
        if (projection.serverId != witness.serverId) return false
        val committed = projection.captureServerCommitted()
        return committed.serverId == witness.serverId && committed.connection === witness.connection &&
            committed.credentialIncarnationId == witness.incarnation
    }

    /** Synchronize only from the projection's observed committed value, never from a stale caller. */
    private fun synchronizeFromProjectionLocked(projection: ServerConnectionStore) {
        val serverId = projection.serverId
        val committed = projection.captureServerCommitted()
        if (committed.serverId != serverId || committed.connection == null || committed.credentialIncarnationId == null) {
            // Retain the exact predecessor as permanently closed so a successful retirement CAS
            // can still fan out cleanup. It is never authority: every admission rechecks capture.
            owners[serverId]?.let {
                it.closed = true
                it.permanent = true
            }
            return
        }
        currentStateLocked(OwnerAdmissionWitness(serverId, committed.connection, committed.credentialIncarnationId))
    }

    private fun closeLocked(
        state: OwnerState,
        reason: OwnerAdmissionCloseReason,
        permanent: Boolean,
        controlAuthority: String? = null,
        refusal: AuthorityRefusal? = null,
        leadEpoch: Long? = null,
    ): OwnerAdmissionCloseWork {
        val eventId = UUID.randomUUID().toString()
        state.closed = true
        state.permanent = state.permanent || permanent
        val batch = mutableMapOf<LanePublicationLease, OwnerAdmissionDelivery>()
        val deliveries = registrations.values.mapNotNull { registration ->
            val lease = registration.lease ?: return@mapNotNull null
            if (registration.witness != state.witness || lease.owner != LaneOwner(state.witness.serverId, state.witness.incarnation)) {
                return@mapNotNull null
            }
            val delivery = OwnerAdmissionDelivery(eventId, state.witness, reason, controlAuthority, refusal, leadEpoch, lease)
            batch[lease] = delivery
            registration.deliver to delivery
        }
        if (batch.isNotEmpty()) state.pending[eventId] = batch
        if (state.pending.isEmpty() && !state.permanent) state.closed = false
        return OwnerAdmissionCloseWork(eventId, state.witness, reason, controlAuthority, deliveries)
    }

    /** Exact frozen cleanup obligation, including its original refusal and control facts. */
    internal fun pendingDelivery(laneId: LaneId): OwnerAdmissionDelivery? = synchronized(lock) {
        registrations[laneId]?.let(::pendingDeliveryLocked)
    }

    private fun stateForCleanupLocked(witness: OwnerAdmissionWitness): OwnerState? =
        owners[witness.serverId]?.takeIf { it.witness == witness } ?: predecessors[witness]

    private fun pendingDeliveryLocked(registration: Registration): OwnerAdmissionDelivery? =
        (predecessors.values.asSequence() + owners.values.asSequence()).firstNotNullOfOrNull { state ->
            state.pending.values.firstNotNullOfOrNull { batch ->
                batch.values.firstOrNull { it.lease.laneId === registration.laneId }
            }
        }

    private fun prunePredecessorsLocked() {
        predecessors.entries.removeAll { (_, state) ->
            state.pending.isEmpty() && registrations.values.none { it.witness == state.witness }
        }
    }

    /** Invoke recipients and acknowledge only successful cleanup, always outside the lock. */
    internal fun deliver(work: OwnerAdmissionCloseWork) {
        work.deliveries.forEach { (callback, delivery) ->
            val completed = try { callback(delivery) } catch (_: Throwable) { false }
            if (completed) acknowledge(delivery)
        }
    }

    /** Exact event and original lease ACK. Old work cannot settle a replacement closure. */
    internal fun acknowledge(delivery: OwnerAdmissionDelivery): Boolean = synchronized(lock) {
        val state = stateForCleanupLocked(delivery.witness) ?: return@synchronized false
        if (state.witness != delivery.witness) return@synchronized false
        val batch = state.pending[delivery.eventId] ?: return@synchronized false
        if (batch[delivery.lease]?.reason != delivery.reason) return@synchronized false
        if (batch.remove(delivery.lease) == null) return@synchronized false
        if (batch.isEmpty()) state.pending.remove(delivery.eventId)
        val registration = registrations[delivery.lease.laneId]
        if (registration?.witness == delivery.witness && registration.lease == delivery.lease &&
            state.pending.values.none { it.containsKey(delivery.lease) }) {
            registration.lease = null
        }
        if (state.pending.isEmpty() && !state.permanent) state.closed = false
        prunePredecessorsLocked()
        true
    }

}
