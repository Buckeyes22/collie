package com.lateapex.collie.data

import com.lateapex.collie.domain.ServerId
import java.util.UUID

/** Process-local reference identity. It has no parser or serializer and cannot be restored. */
class LaneId private constructor(internal val publicationStamp: String?) {
    override fun toString(): String = "LaneId(<process-local>)"
    companion object {
        fun create(): LaneId = LaneId(UUID.randomUUID().toString())
        internal fun legacy(): LaneId = LaneId(null)
    }
}

/** Compatibility for internal callers predating lanes, never used by repository admission. */
internal val legacyReadLane: LaneId = LaneId.legacy()

/** Durable owner lookup, still requiring a committed witness before admitting any live actor. */
data class LaneOwner(val serverId: ServerId, val credentialIncarnation: String) {
    init { require(credentialIncarnation.isNotBlank()) }
}

/** Nonserializable live publication lease. Navigation counters are meaningful inside [laneId]. */
data class LanePublicationLease(
    val owner: LaneOwner,
    val laneId: LaneId,
    val connectionGeneration: Long,
    val navigationGeneration: Long,
)

sealed interface RetirementRoute {
    data class Owner(val owner: LaneOwner) : RetirementRoute
    data class Lane(val lease: LanePublicationLease) : RetirementRoute

    fun affects(candidate: LanePublicationLease): Boolean = when (this) {
        is Owner -> candidate.owner == owner
        is Lane -> candidate.owner == lease.owner && candidate.laneId === lease.laneId &&
            candidate.connectionGeneration == lease.connectionGeneration &&
            candidate.navigationGeneration <= lease.navigationGeneration
    }
}

/** ACK echoes the exact event and original lease, never a sampled current lane or generation. */
data class LaneRetirementAcknowledgement(val eventId: String, val lease: LanePublicationLease)

/**
 * Snapshot the recipients when admission closes. This is a routing/ACK contract, not the owner
 * admission coordinator: MS-013 must perform the committed transition before creating it and
 * deliver cancellation/view callbacks outside locks. Replacements never join an old batch.
 */
class LaneRetirementBatch(route: RetirementRoute, recipients: Collection<LanePublicationLease>) {
    val eventId: String = UUID.randomUUID().toString()
    val recipients: Set<LanePublicationLease> = recipients.filter(route::affects).toSet()
    private val pending = this.recipients.toMutableSet()

    @Synchronized fun acknowledge(ack: LaneRetirementAcknowledgement): Boolean =
        ack.eventId == eventId && pending.remove(ack.lease)

    @Synchronized fun pending(): Set<LanePublicationLease> = pending.toSet()
}
