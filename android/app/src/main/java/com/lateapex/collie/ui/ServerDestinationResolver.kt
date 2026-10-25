package com.lateapex.collie.ui

import android.os.Bundle
import com.lateapex.collie.data.CollieRepository
import com.lateapex.collie.data.RegistryServerConnectionStore
import com.lateapex.collie.data.ScopedReadContext
import com.lateapex.collie.data.ServerRegistryRecord
import com.lateapex.collie.data.ServerRegistryStore

/**
 * Resolves an inert navigation address into a new repository lane for that committed server.
 * This deliberately has no selected-server input and never accepts a Connection from a caller.
 */
internal class ServerDestinationResolver(
    private val registry: ServerRegistryStore,
    private val laneFactory: OwnedDestinationLaneFactory,
    private val startupReady: () -> Boolean = { true },
) {
    fun resolve(bundle: Bundle?): ServerDestinationResolution {
        if (!startupReady()) return refused(ServerDestinationRefusal.StartupRecoveryRequired)
        val decoded = ServerNavigationEnvelope.fromBundle(bundle)
        val envelope = when (decoded) {
            is NavigationDecodeResult.Valid -> decoded.envelope
            is NavigationDecodeResult.Refused -> return ServerDestinationResolution.Refused(
                ServerDestinationRefusal.InvalidAddress(decoded.reason),
            )
        }

        // Capture the destination record once. The envelope codec checks its ID, incarnation
        // requirement, and current credential; the checks below then keep this exact credential
        // witness attached while a fresh lane is constructed.
        val record = registry.find(envelope.serverId)
            ?: return refused(ServerDestinationRefusal.UnknownOrRemovedServer)
        val address = envelope.resolve { requested ->
            if (requested == record.serverId) record else registry.find(requested)
        }
        val destination = when (address) {
            is DestinationResolution.Resolved -> address.destination
            is DestinationResolution.Refused -> return refused(
                address.reason.toResolverRefusal(),
            )
        }
        val connection = record.activeConnection
            ?: return refused(ServerDestinationRefusal.CredentialUnavailable)
        val incarnation = record.credentialIncarnationId
            ?: return refused(ServerDestinationRefusal.MissingCredentialIncarnation)

        val lane = try {
            laneFactory.open(record)
        } catch (failure: Exception) {
            // A factory that fails partway through construction owns any partial resources and
            // must retain/reconcile them itself. Keep the original failure available to callers.
            return ServerDestinationResolution.Refused(
                ServerDestinationRefusal.LaneConstructionFailed(FailureEvidence(failure)),
            )
        } ?: return refused(ServerDestinationRefusal.LaneUnavailable)

        return try {
            val projection = lane.connectionStore
            val repository = lane.repository
            if (!startupReady() || projection.serverId != record.serverId || !sameCredential(registry.find(record.serverId), record, connection, incarnation)) {
                return cleanupRefusal(lane, ServerDestinationRefusal.CredentialChangedDuringResolution)
            }

            val projected = projection.captureServerCommitted()
            if (projected.serverId != record.serverId || projected.connection !== connection ||
                projected.credentialIncarnationId != incarnation) {
                return cleanupRefusal(lane, ServerDestinationRefusal.ProjectionMismatch)
            }

            // The two-argument overload records an explicit nullable subject. It must not read a
            // selected subject from this fresh lane or another Activity's mutable state.
            val context = repository.readContext(destination.target.scope, destination.target.subjectId)
                ?: return cleanupRefusal(lane, ServerDestinationRefusal.AdmissionRefused)

            if (!contextMatches(context, lane, destination, connection, incarnation) ||
                !sameCredential(registry.find(record.serverId), record, connection, incarnation) ||
                !projectionMatches(projection, record.serverId, connection, incarnation) ||
                !repository.isCurrent(context)) {
                return cleanupRefusal(lane, ServerDestinationRefusal.CredentialChangedDuringResolution)
            }

            ServerDestinationResolution.Resolved(destination, lane, context)
        } catch (failure: Exception) {
            cleanupRefusal(lane, ServerDestinationRefusal.ResolutionFailed(FailureEvidence(failure)))
        }
    }

    private fun cleanupRefusal(
        lane: OwnedDestinationLane,
        reason: ServerDestinationRefusal,
    ): ServerDestinationResolution.Refused {
        val cleanup = try {
            laneFactory.dispose(lane)
        } catch (failure: Exception) {
            LaneCleanupResult.Failed(FailureEvidence(failure))
        }
        return ServerDestinationResolution.Refused(reason, cleanup)
    }

    private fun refused(reason: ServerDestinationRefusal) = ServerDestinationResolution.Refused(reason)

    private fun sameCredential(
        current: ServerRegistryRecord?,
        original: ServerRegistryRecord,
        connection: com.lateapex.collie.domain.Connection,
        incarnation: String,
    ): Boolean = current != null && current.serverId == original.serverId &&
        current.activeConnection === connection && current.credentialIncarnationId == incarnation

    private fun projectionMatches(
        projection: RegistryServerConnectionStore,
        serverId: com.lateapex.collie.domain.ServerId,
        connection: com.lateapex.collie.domain.Connection,
        incarnation: String,
    ): Boolean {
        val current = projection.captureServerCommitted()
        return projection.serverId == serverId && current.serverId == serverId &&
            current.connection === connection && current.credentialIncarnationId == incarnation
    }

    private fun contextMatches(
        context: ScopedReadContext,
        lane: OwnedDestinationLane,
        destination: ResolvedServerDestination,
        connection: com.lateapex.collie.domain.Connection,
        incarnation: String,
    ): Boolean = context.laneId === lane.repository.laneId &&
        context.committedServerId == destination.serverId && context.connection === connection &&
        context.connectionIncarnation == incarnation && context.requestScope == destination.target.scope &&
        context.key.subjectIdentity == destination.target.subjectId

    private fun DestinationRefusal.toResolverRefusal(): ServerDestinationRefusal = when (this) {
        DestinationRefusal.UnknownOrRemovedServer -> ServerDestinationRefusal.UnknownOrRemovedServer
        DestinationRefusal.CredentialReplaced -> ServerDestinationRefusal.CredentialReplaced
        DestinationRefusal.CredentialUnavailable -> ServerDestinationRefusal.CredentialUnavailable
        DestinationRefusal.RecordIdentityMismatch -> ServerDestinationRefusal.RecordIdentityMismatch
    }
}

/**
 * MS-019 supplies the concrete owner-bound constructor. It must create a fresh repository and
 * projection for [record.serverId], with the process-shared OwnerAdmissionCoordinator. The
 * returned lane must use the exact currently committed Connection object, not a copied credential.
 */
internal interface OwnedDestinationLaneFactory {
    fun open(record: ServerRegistryRecord): OwnedDestinationLane?

    /**
     * Dispose the repository before closing its projection. If repository disposal is incomplete,
     * retain the lane (including its open projection) for retry and return Pending; never drop it.
     */
    fun dispose(lane: OwnedDestinationLane): LaneCleanupResult
}

/** A newly constructed repository and its exact registry-backed connection projection. */
internal data class OwnedDestinationLane(
    val repository: CollieRepository,
    val connectionStore: RegistryServerConnectionStore,
    val imageLoader: com.lateapex.collie.data.ScopedImageLoader? = null,
    val proxyCoordinator: com.lateapex.collie.auth.ProxySignInCoordinator? = null,
)

internal sealed interface LaneCleanupResult {
    data object Complete : LaneCleanupResult
    data object Pending : LaneCleanupResult
    data class Failed(val cause: FailureEvidence) : LaneCleanupResult
}

/** Retains local failure detail for handling while keeping exception messages out of diagnostics. */
internal class FailureEvidence internal constructor(internal val exception: Exception) {
    override fun toString(): String = "FailureEvidence(<redacted>)"
}

internal sealed interface ServerDestinationResolution {
    data class Resolved(
        val destination: ResolvedServerDestination,
        val lane: OwnedDestinationLane,
        val context: ScopedReadContext,
    ) : ServerDestinationResolution

    data class Refused(
        val reason: ServerDestinationRefusal,
        val cleanup: LaneCleanupResult? = null,
    ) : ServerDestinationResolution
}

internal sealed interface ServerDestinationRefusal {
    data object StartupRecoveryRequired : ServerDestinationRefusal
    data class InvalidAddress(val reason: NavigationDecodeRefusal) : ServerDestinationRefusal
    data object UnknownOrRemovedServer : ServerDestinationRefusal
    data object CredentialReplaced : ServerDestinationRefusal
    data object CredentialUnavailable : ServerDestinationRefusal
    data object MissingCredentialIncarnation : ServerDestinationRefusal
    data object RecordIdentityMismatch : ServerDestinationRefusal
    data object LaneUnavailable : ServerDestinationRefusal
    data object ProjectionMismatch : ServerDestinationRefusal
    data object AdmissionRefused : ServerDestinationRefusal
    data object CredentialChangedDuringResolution : ServerDestinationRefusal
    data class LaneConstructionFailed(val cause: FailureEvidence) : ServerDestinationRefusal
    data class ResolutionFailed(val cause: FailureEvidence) : ServerDestinationRefusal
}
