package com.lateapex.collie.data

import com.lateapex.collie.ServerRuntimeManager
import com.lateapex.collie.domain.Connection
import com.lateapex.collie.domain.ServerId
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

internal data class SavedServerRemovalStep(val id: String, val retire: (SavedServerRemovalReceipt) -> Boolean)
internal data class RemovalCleanupFailureFacts(val operationId: String, val step: String,
    val exceptionType: String, val frameClass: String?, val frameMethod: String?, val frameLine: Int?)
data class SavedServerRemovalStatus(
    val operationId: String,
    val serverId: ServerId,
    val friendlyName: String,
    val origin: String,
    val kind: String,
    val pendingStep: String?,
    val complete: Boolean,
)
internal sealed interface SavedServerRemovalResult {
    data class Completed(val status: SavedServerRemovalStatus) : SavedServerRemovalResult
    data class Pending(val status: SavedServerRemovalStatus) : SavedServerRemovalResult
    data class Conflict(val serverId: ServerId) : SavedServerRemovalResult
    data class StorageUnavailable(val serverId: ServerId?) : SavedServerRemovalResult
}
data class SavedCredentialReplacementResult(
    val mutation: RegistryMutationResult,
    val retirement: SavedServerRemovalStatus?,
)

/** Local-only retirement. A cleanup retry cannot pair, revoke, construct an actor, or revive a row. */
internal class SavedServerRemovalCoordinator(
    private val registry: EncryptedServerRegistryStore,
    private val admission: OwnerAdmissionCoordinator,
    private val runtimes: ServerRuntimeManager,
    cleanupSteps: List<SavedServerRemovalStep>,
    private val isReady: () -> Boolean,
) {
    private val steps = cleanupSteps.toList()
    private val required = listOf(ADMISSION, RUNTIMES) + steps.map { it.id }.sorted()
    private val running = ConcurrentHashMap.newKeySet<String>()
    /** Deterministic interruption before a local cleanup boundary; no-op in production. */
    @Volatile internal var beforeCleanupForTesting: (String) -> Unit = {}
    /** Bounded class/frame facts only: never retain an exception, its message, or private rows. */
    @Volatile internal var lastCleanupFailureForTesting: RemovalCleanupFailureFacts? = null
        private set
    init {
        require(steps.map { it.id }.toSet() == REQUIRED_STORE_STEPS && steps.size == REQUIRED_STORE_STEPS.size)
    }

    fun remove(expected: ServerRegistryRecord, expectedNavigationRevision: Long? = null): SavedServerRemovalResult {
        if (!isReady()) return SavedServerRemovalResult.StorageUnavailable(expected.serverId)
        val witness = ServerConnectionWitness(expected.serverId, expected.credentialRevision,
            expected.credentialIncarnationId, expected.connection)
        val deferred = try { registry.removeForRetirement(witness, UUID.randomUUID().toString(), required, expectedNavigationRevision) }
        catch (_: Exception) { return SavedServerRemovalResult.StorageUnavailable(expected.serverId) }
        if (!deferred.committed) return SavedServerRemovalResult.Conflict(expected.serverId)
        val receipt = requireNotNull(deferred.receipt)
        return finish(receipt)
    }

    /** Used only at the original repair's local commit. Remote registration is never repeated here. */
    fun replaceCredential(expected: ServerConnectionWitness, replacement: Connection): SavedCredentialReplacementResult {
        check(isReady()) { "Saved-server management is unavailable" }
        val deferred = registry.replaceForRetirement(expected, replacement, UUID.randomUUID().toString(), required)
        if (!deferred.committed) return SavedCredentialReplacementResult(RegistryMutationResult.Conflict(deferred.conflict), null)
        val result = finish(requireNotNull(deferred.receipt))
        val status = when (result) {
            is SavedServerRemovalResult.Completed -> result.status
            is SavedServerRemovalResult.Pending -> result.status
            else -> status(requireNotNull(deferred.receipt), "storage")
        }
        return SavedCredentialReplacementResult(RegistryMutationResult.Committed(requireNotNull(deferred.capture)), status)
    }

    fun pending(): List<SavedServerRemovalStatus> = registry.removalReceipts().filterNot { it.complete }.map { status(it) }

    fun retry(operationId: String): SavedServerRemovalResult {
        if (!isReady()) return SavedServerRemovalResult.StorageUnavailable(null)
        return try {
            val receipt = registry.removalReceipts().singleOrNull { it.operationId == operationId }
                ?: return SavedServerRemovalResult.StorageUnavailable(null)
            finish(receipt)
        } catch (_: Exception) { SavedServerRemovalResult.StorageUnavailable(null) }
    }

    /** Startup resumes only already-read-back retirement receipts, never an uncommitted intention. */
    fun resumeRetired(): List<SavedServerRemovalResult> {
        if (!isReady()) return listOf(SavedServerRemovalResult.StorageUnavailable(null))
        return registry.removalReceipts().filterNot { it.complete }.map { finish(it) }
    }

    private fun finish(initial: SavedServerRemovalReceipt): SavedServerRemovalResult {
        if (!running.add(initial.operationId)) return SavedServerRemovalResult.Pending(status(initial, "in-progress"))
        lastCleanupFailureForTesting = null
        var receipt = initial
        var activeStep = ADMISSION
        fun pending(step: String) = SavedServerRemovalResult.Pending(status(receipt, step))
        try {
            check(receipt.requiredSteps == required) { "Retirement cleanup contract changed" }
            // Prove original operation against the live committed registry, not a caller-supplied DTO.
            check(registry.removalReceipts().singleOrNull { it.operationId == receipt.operationId } == receipt)
            // Canonical admission already rejects the atomically retired registry witness.
            // Fan out the exact original leases synchronously, outside credential/publication locks.
            beforeCleanupForTesting(ADMISSION)
            admission.closeManagementRetirement(receipt).forEach(admission::deliver)
            registry.publishRetirement(receipt)
            var failed: String? = null
            if (admission.managementRetirementAcknowledged(receipt)) {
                if (ADMISSION !in receipt.completedSteps) receipt = registry.acknowledgeRemovalStep(receipt, ADMISSION)
            } else failed = ADMISSION
            activeStep = RUNTIMES
            beforeCleanupForTesting(RUNTIMES)
            if (runtimes.finishManagementRetirement(receipt)) {
                if (RUNTIMES !in receipt.completedSteps) receipt = registry.acknowledgeRemovalStep(receipt, RUNTIMES)
            } else if (failed == null) failed = RUNTIMES
            // Closure precedes cleanup, but an unacknowledged private copy must not prevent an
            // independently repairable store from recovering. Every missing ACK stays durable.
            for (step in steps) {
                if (step.id in receipt.completedSteps) continue
                activeStep = step.id
                beforeCleanupForTesting(step.id)
                val acknowledged = try { step.retire(receipt) } catch (_: Exception) { false }
                if (acknowledged) receipt = registry.acknowledgeRemovalStep(receipt, step.id)
                else if (failed == null) failed = step.id
            }
            // A store recovery can unblock a retained original callback; never create a new actor.
            admission.closeManagementRetirement(receipt).forEach(admission::deliver)
            if (admission.managementRetirementAcknowledged(receipt) && ADMISSION !in receipt.completedSteps) {
                receipt = registry.acknowledgeRemovalStep(receipt, ADMISSION)
            }
            if (!receipt.complete) return pending(receipt.requiredSteps.firstOrNull { it !in receipt.completedSteps } ?: failed ?: activeStep)
            return SavedServerRemovalResult.Completed(status(receipt))
        } catch (failure: Exception) {
            val frame = failure.stackTrace.firstOrNull()
            lastCleanupFailureForTesting = RemovalCleanupFailureFacts(receipt.operationId, activeStep,
                failure.javaClass.name, frame?.className, frame?.methodName, frame?.lineNumber)
            return pending(activeStep)
        } finally {
            // A retry revalidates the durable receipt and republishes current committed state.
            running.remove(initial.operationId)
        }
    }

    private fun status(receipt: SavedServerRemovalReceipt, failed: String? = null) = SavedServerRemovalStatus(
        receipt.operationId, receipt.id, receipt.friendlyName, receipt.origin, receipt.kind,
        failed ?: receipt.requiredSteps.firstOrNull { it !in receipt.completedSteps }, receipt.complete,
    )

    companion object {
        private const val ADMISSION = "original-admission"
        private const val RUNTIMES = "original-runtimes"
        val REQUIRED_STORE_STEPS = setOf("retained-content", "drafts-presentation", "launch-intents", "layout-intents",
            "durable-chat", "agent-custody", "control-receipts", "machine-rules", "queued-send", "plugin-receipts",
            "pane-pins", "proxy-identity", "native-push", "dashboard-navigation")
    }
}
