package com.lateapex.collie.data

import android.os.Looper
import com.lateapex.collie.domain.CollieOrigin
import com.lateapex.collie.domain.Connection
import com.lateapex.collie.domain.DashboardSelection
import com.lateapex.collie.domain.DeviceLabel
import com.lateapex.collie.domain.SavedServer
import com.lateapex.collie.domain.ServerId
import com.lateapex.collie.network.ApiFailure
import com.lateapex.collie.network.ApiResult
import com.lateapex.collie.network.OriginValidator
import com.lateapex.collie.network.PairResult
import com.lateapex.collie.network.mutationOutcomeUnknown
import java.security.MessageDigest
import java.util.UUID
import kotlinx.coroutines.CancellationException

fun interface PairingBootstrapTransport {
    suspend fun pair(origin: CollieOrigin, code: String, label: String): ApiResult<PairResult>
}

data class ServerPairingLimits(
    val maxOriginCharacters: Int = 2048,
    val maxFriendlyNameCharacters: Int = SavedServer.MAX_FRIENDLY_NAME_LENGTH,
    val maxDeviceLabelCharacters: Int = DeviceLabel.MAX_CHARS,
    val maxPairingCodeCharacters: Int = 64,
) {
    init {
        require(maxOriginCharacters in 1..2048 && maxFriendlyNameCharacters in 1..SavedServer.MAX_FRIENDLY_NAME_LENGTH &&
            maxDeviceLabelCharacters in 1..DeviceLabel.MAX_CHARS && maxPairingCodeCharacters in 1..64)
    }
}
sealed interface ServerPairingMode {
    data class Add(val serverId: ServerId, val friendlyName: String) : ServerPairingMode
    data class Repair(val serverId: ServerId) : ServerPairingMode
}
data class ServerPairingInput(val mode: ServerPairingMode, val rawOrigin: String, val deviceLabel: String, val pairingCode: String) {
    override fun toString() = "ServerPairingInput(fields=<redacted>)"
}
data class PreparedServerPairing internal constructor(val operationId: String)
class RepairPairingSnapshot internal constructor(
    val serverId: ServerId, val friendlyName: String, val origin: CollieOrigin,
    internal val witness: ServerConnectionWitness,
) { override fun toString() = "RepairPairingSnapshot(serverId=$serverId)" }
sealed interface PairingPrepareResult {
    data class Ready(val prepared: PreparedServerPairing) : PairingPrepareResult
    data class Duplicate(val serverId: ServerId, val friendlyName: String) : PairingPrepareResult
    data class Refused(val failure: PairingServiceFailure) : PairingPrepareResult
    data class Uncertain(val marker: PairingAttemptMarker) : PairingPrepareResult
    data object Stale : PairingPrepareResult
}
sealed interface PairingNetworkResult {
    data object Paired : PairingNetworkResult
    data object Refused : PairingNetworkResult
    data class Failed(val failure: PairingServiceFailure) : PairingNetworkResult
    data object Stale : PairingNetworkResult
}
sealed interface PairingSaveResult {
    data class Saved(val serverId: ServerId, val friendlyName: String, val credentialIncarnation: String,
        val selectionCompletion: PairingSelectionCompletion, val navigationReceipt: PairingNavigationReceipt? = null,
        val retirement: SavedServerRemovalStatus? = null) : PairingSaveResult
    data class LocalSaveFailed(val recovery: PairingSaveRecovery) : PairingSaveResult
    data class Conflict(val existingServerId: ServerId? = null, val existingFriendlyName: String? = null) : PairingSaveResult
    data class Uncertain(val attemptId: String) : PairingSaveResult
    data object Stale : PairingSaveResult
}
data class PairingSaveRecovery internal constructor(val actionId: String)
enum class PairingServiceFailure { NETWORK, UNAVAILABLE, INVALID_RESPONSE, LOCAL_STORAGE }
enum class PairingSelectionCompletion { ACKNOWLEDGED, SUPERSEDED, STORAGE_FAILED, NOT_REQUESTED }
enum class PairingVerificationResult { VERIFIED, UNAVAILABLE, SUPERSEDED }
data class PairingNavigationReceipt(val attemptId: String, val expectedNavigationRevision: Long,
    val committedNavigationRevision: Long, val selection: DashboardSelection) {
    init { require(expectedNavigationRevision >= 1 && committedNavigationRevision >= expectedNavigationRevision) }
}
data class PairingSelectionResult(val status: PairingSelectionCompletion, val navigation: PairingNavigationReceipt? = null) {
    init { require((status == PairingSelectionCompletion.ACKNOWLEDGED) == (navigation != null)) }
}

/** Candidate ownership is separate from all saved repositories. Final commit/cancel run on Main. */
class IsolatedServerPairingService(
    private val registry: ServerRegistryStore,
    private val markers: PairingAttemptMarkerStore,
    private val originValidator: OriginValidator,
    private val bootstrap: PairingBootstrapTransport,
    val limits: ServerPairingLimits = ServerPairingLimits(),
    private val isReady: () -> Boolean,
    private val completeSelection: (PairingAdditionReceipt) -> PairingSelectionResult,
    private val verifySaved: suspend (ServerId, String) -> PairingVerificationResult,
    private val nowMillis: () -> Long = System::currentTimeMillis,
    private val replaceCredential: (ServerConnectionWitness, Connection) -> SavedCredentialReplacementResult = { expected, replacement ->
        SavedCredentialReplacementResult(registry.replaceCredential(expected, replacement), null)
    },
) {
    private enum class Phase { READY, DISPATCHED, PAIRED, RECOVERY }
    private class Active(
        val inputHash: String,
        val origin: CollieOrigin,
        val friendlyName: String,
        val repair: RepairPairingSnapshot?,
        var marker: PairingAttemptMarker,
    ) {
        var phase = Phase.READY
        var connection: Connection? = null
        var recoveryActionId: String? = null
        var retryUsed = false
        var retirement: SavedServerRemovalStatus? = null
        val createdAtNanos = System.nanoTime()
    }
    private val lock = Any()
    private val active = mutableMapOf<String, Active>()

    fun captureRepair(serverId: ServerId): RepairPairingSnapshot? {
        if (!isReady()) return null
        val row = registry.find(serverId) ?: return null
        return RepairPairingSnapshot(row.serverId, row.savedServer.friendlyName, row.normalizedBaseUrl,
            ServerConnectionWitness(row.serverId, row.credentialRevision, row.credentialIncarnationId, row.connection))
    }

    /** Captures only the exact credential row that opened a repair presentation. */
    fun captureRepair(
        serverId: ServerId,
        expectedCredentialRevision: Long,
        expectedCredentialIncarnation: String?,
    ): RepairPairingSnapshot? {
        if (expectedCredentialRevision < 0 || !isReady()) return null
        val row = registry.capture().find(serverId) ?: return null
        if (row.credentialRevision != expectedCredentialRevision ||
            row.credentialIncarnationId != expectedCredentialIncarnation) return null
        if (!isReady()) return null
        return RepairPairingSnapshot(row.serverId, row.savedServer.friendlyName, row.normalizedBaseUrl,
            ServerConnectionWitness(row.serverId, row.credentialRevision, row.credentialIncarnationId, row.connection))
    }

    fun prepare(input: ServerPairingInput, isAdmitted: () -> Boolean, originalNavigationRevision: Long,
        repairSnapshot: RepairPairingSnapshot? = null): PairingPrepareResult {
        if (!admitted(isAdmitted)) return PairingPrepareResult.Stale
        val origin: CollieOrigin
        try {
            require(originalNavigationRevision >= 1 && input.rawOrigin.length <= limits.maxOriginCharacters)
            origin = originValidator.requireValid(input.rawOrigin)
            require(origin.value.length <= limits.maxOriginCharacters)
            require(input.deviceLabel == DeviceLabel.normalize(input.deviceLabel) && input.deviceLabel.isNotBlank() &&
                input.deviceLabel.length <= limits.maxDeviceLabelCharacters)
            require(input.pairingCode == input.pairingCode.trim() && input.pairingCode.isNotBlank() &&
                input.pairingCode.length <= limits.maxPairingCodeCharacters)
        } catch (_: Exception) { return PairingPrepareResult.Refused(PairingServiceFailure.INVALID_RESPONSE) }
        return try {
            val existingMarker = markers.snapshot().firstOrNull { it.origin == origin.value }
            if (existingMarker != null) return PairingPrepareResult.Uncertain(existingMarker)
            val capture = registry.capture()
            val id: ServerId
            val name: String
            val repair: RepairPairingSnapshot?
            when (val mode = input.mode) {
                is ServerPairingMode.Add -> {
                    capture.records.firstOrNull { it.normalizedBaseUrl == origin }?.let {
                        return PairingPrepareResult.Duplicate(it.serverId, it.savedServer.friendlyName)
                    }
                    require(mode.friendlyName == mode.friendlyName.trim() && mode.friendlyName.isNotBlank() &&
                        mode.friendlyName.length <= limits.maxFriendlyNameCharacters)
                    if (capture.records.size >= EncryptedServerRegistryStore.MAX_SERVERS) {
                        return PairingPrepareResult.Refused(PairingServiceFailure.UNAVAILABLE)
                    }
                    require(capture.find(mode.serverId) == null)
                    id = mode.serverId; name = mode.friendlyName; repair = null
                }
                is ServerPairingMode.Repair -> {
                    repair = repairSnapshot ?: return PairingPrepareResult.Stale
                    if (repair.serverId != mode.serverId || repair.origin != origin || !matches(capture.find(mode.serverId), repair.witness)) {
                        return PairingPrepareResult.Stale
                    }
                    id = mode.serverId; name = repair.friendlyName
                }
            }
            if (!admitted(isAdmitted)) return PairingPrepareResult.Stale
            val operationId = UUID.randomUUID().toString()
            val marker = PairingAttemptMarker(operationId, id,
                if (repair == null) PairingAttemptMarker.Mode.ADD else PairingAttemptMarker.Mode.REPAIR,
                nowMillis(), origin.value, originalNavigationRevision,
                credentialIncarnation = if (repair == null) ServerRegistryStore.newCredentialIncarnationId() else null,
                originalCredentialRevision = repair?.witness?.credentialRevision,
                originalCredentialIncarnation = repair?.witness?.credentialIncarnationId)
            // Even a kill before the call enters OkHttp leaves a conservative uncertainty notice.
            markers.begin(marker)
            if (!admitted(isAdmitted)) {
                markers.complete(marker)
                return PairingPrepareResult.Stale
            }
            synchronized(lock) {
                if (active.size >= PairingAttemptMarkerStore.MAX_MARKERS) error("Pairing capacity exhausted")
                active[operationId] = Active(inputHash(input), origin, name, repair, marker)
            }
            PairingPrepareResult.Ready(PreparedServerPairing(operationId))
        } catch (_: IllegalArgumentException) { PairingPrepareResult.Refused(PairingServiceFailure.INVALID_RESPONSE) }
        catch (_: Exception) { PairingPrepareResult.Refused(PairingServiceFailure.LOCAL_STORAGE) }
    }

    suspend fun pair(prepared: PreparedServerPairing, input: ServerPairingInput, isAdmitted: () -> Boolean): PairingNetworkResult {
        val state = synchronized(lock) {
            val current = active[prepared.operationId]
            if (current == null || current.phase != Phase.READY || current.inputHash != inputHash(input) || !admitted(isAdmitted)) {
                return PairingNetworkResult.Stale
            }
            current.phase = Phase.DISPATCHED
            current
        }
        try {
            val capture = registry.capture()
            if (state.repair != null && !matches(capture.find(state.repair.serverId), state.repair.witness) ||
                state.repair == null && (capture.records.size >= EncryptedServerRegistryStore.MAX_SERVERS ||
                    capture.records.any { it.normalizedBaseUrl == state.origin })) {
                completeDefinite(prepared, state)
                return PairingNetworkResult.Stale
            }
        } catch (_: Exception) { completeDefinite(prepared, state); return PairingNetworkResult.Failed(PairingServiceFailure.LOCAL_STORAGE) }
        if (!admitted(isAdmitted)) { completeDefinite(prepared, state); return PairingNetworkResult.Stale }
        val response = try { bootstrap.pair(state.origin, input.pairingCode, input.deviceLabel) }
        catch (cancelled: CancellationException) { drop(prepared); throw cancelled }
        catch (_: Exception) { drop(prepared); return if (admitted(isAdmitted)) PairingNetworkResult.Failed(PairingServiceFailure.NETWORK) else PairingNetworkResult.Stale }
        if (!admitted(isAdmitted) || synchronized(lock) { active[prepared.operationId] !== state }) {
            drop(prepared); return PairingNetworkResult.Stale
        }
        return when (response) {
            is ApiResult.Success -> when (val value = response.value) {
                is PairResult.Refused -> {
                    completeDefinite(prepared, state)
                    PairingNetworkResult.Refused
                }
                is PairResult.Paired -> {
                    if (value.token.isBlank() || value.token.any { it <= ' ' || it >= '\u007f' } ||
                        value.label.isBlank() || value.label.length > DeviceLabel.MAX_CHARS ||
                        DeviceLabel.normalize(value.label) != value.label) {
                        drop(prepared); return PairingNetworkResult.Failed(PairingServiceFailure.INVALID_RESPONSE)
                    }
                    val connection = Connection(state.origin, value.label, value.token)
                    val next = state.marker.copy(phase = PairingAttemptMarker.Phase.REMOTE_PAIRED,
                        credentialHash = credentialHash(connection))
                    // Failure to journal remote success cannot authorize a local save or replay.
                    try {
                        check(markers.replace(state.marker, next))
                        synchronized(lock) {
                            if (active[prepared.operationId] !== state || !admitted(isAdmitted)) {
                                active.remove(prepared.operationId); return PairingNetworkResult.Stale
                            }
                            state.marker = next; state.connection = connection; state.phase = Phase.PAIRED
                        }
                        PairingNetworkResult.Paired
                    } catch (_: Exception) {
                        drop(prepared); PairingNetworkResult.Failed(PairingServiceFailure.LOCAL_STORAGE)
                    }
                }
            }
            is ApiResult.Failure -> {
                if (!response.error.mutationOutcomeUnknown()) completeDefinite(prepared, state) else drop(prepared)
                PairingNetworkResult.Failed(mapFailure(response.error))
            }
            is ApiResult.NotModified -> { drop(prepared); PairingNetworkResult.Failed(PairingServiceFailure.INVALID_RESPONSE) }
        }
    }

    fun commit(prepared: PreparedServerPairing, isAdmitted: () -> Boolean): PairingSaveResult {
        checkMain()
        val state = state(prepared, Phase.PAIRED, isAdmitted) ?: return PairingSaveResult.Stale
        return save(prepared, state, isAdmitted)
    }

    fun recover(prepared: PreparedServerPairing, actionId: String, isAdmitted: () -> Boolean): PairingSaveResult {
        checkMain()
        val state = state(prepared, Phase.RECOVERY, isAdmitted) ?: return PairingSaveResult.Stale
        if (state.recoveryActionId != actionId || state.retryUsed) return PairingSaveResult.Stale
        state.recoveryActionId = null; state.retryUsed = true; state.phase = Phase.PAIRED
        return save(prepared, state, isAdmitted)
    }

    fun cancel(prepared: PreparedServerPairing) {
        checkMain()
        val removed = synchronized(lock) { active.remove(prepared.operationId) }
        if (removed?.phase == Phase.READY) runCatching { markers.complete(removed.marker) }
        // Dispatched or paired cancellation drops the only token reference and preserves evidence.
    }

    suspend fun verify(saved: PairingSaveResult.Saved): PairingVerificationResult {
        if (!isReady()) return PairingVerificationResult.SUPERSEDED
        val current = runCatching { registry.find(saved.serverId) }.getOrNull()
        if (current?.credentialIncarnationId != saved.credentialIncarnation) return PairingVerificationResult.SUPERSEDED
        return verifySaved(saved.serverId, saved.credentialIncarnation)
    }

    fun uncertainAttempts(): List<PairingAttemptMarker> = markers.snapshot()

    /** Explicit review only; this never pairs, revokes, reconstructs a witness or installs a token. */
    fun acknowledgeUncertain(expected: PairingAttemptMarker): Boolean {
        checkMain()
        if (!isReady() || synchronized(lock) { active.containsKey(expected.attemptId) }) return false
        val marker = markers.snapshot().firstOrNull { it.attemptId == expected.attemptId } ?: return true
        if (marker != expected) return false
        if (committedRow(marker) != null && marker.addition != null) {
            if (finishSelection(marker).status == PairingSelectionCompletion.STORAGE_FAILED) return false
            return true
        }
        return markers.complete(marker)
    }

    /** Restart completes only already-proven local presentation work under the ORIGINAL nav CAS. */
    fun reconcilePendingSelections(): List<PairingSelectionCompletion> {
        checkMain()
        if (!isReady()) return emptyList()
        return markers.snapshot().filter { it.addition != null && committedRow(it) != null }.map { finishSelection(it).status }
    }

    private fun save(prepared: PreparedServerPairing, state: Active, isAdmitted: () -> Boolean): PairingSaveResult {
        val connection = state.connection ?: return PairingSaveResult.Uncertain(prepared.operationId)
        try {
            if (!admitted(isAdmitted)) { drop(prepared); return PairingSaveResult.Stale }
            // A prior successful target write may have outlived a failed secondary receipt ACK.
            committedRow(state.marker)?.let { row -> return finishSaved(prepared, state, row) }
            val result = if (state.repair == null) {
                val capture = registry.capture()
                capture.records.firstOrNull { it.normalizedBaseUrl == state.origin }?.let {
                    drop(prepared); return PairingSaveResult.Conflict(it.serverId, it.savedServer.friendlyName)
                }
                check(capture.records.size < EncryptedServerRegistryStore.MAX_SERVERS)
                val order = capture.records.size
                val receipt = PairingAdditionReceipt(prepared.operationId, state.marker.serverId,
                    requireNotNull(state.marker.credentialIncarnation), requireNotNull(state.marker.credentialHash),
                    state.marker.originalNavigationRevision, capture.registryRevision, capture.records.size, order)
                updateMarker(state, state.marker.copy(phase = PairingAttemptMarker.Phase.PREPARED_ADD, addition = receipt))
                if (!admitted(isAdmitted)) { drop(prepared); return PairingSaveResult.Stale }
                registry.insertAtRevision(capture.registryRevision, SavedServer(state.marker.serverId, state.friendlyName,
                    connection, sortOrder = order), receipt.credentialIncarnation)
            } else {
                if (!matches(registry.find(state.repair.serverId), state.repair.witness)) {
                    drop(prepared); return PairingSaveResult.Conflict(state.repair.serverId)
                }
                replaceCredential(state.repair.witness, connection).also { state.retirement = it.retirement }.mutation
            }
            return when (result) {
                is RegistryMutationResult.Committed -> finishSaved(prepared, state, requireNotNull(result.capture.find(state.marker.serverId)))
                is RegistryMutationResult.DuplicateOrigin -> {
                    drop(prepared); PairingSaveResult.Conflict(result.existingServerId)
                }
                is RegistryMutationResult.Conflict -> localFailure(prepared, state, isAdmitted)
            }
        } catch (_: Exception) { return localFailure(prepared, state, isAdmitted) }
    }

    private fun finishSaved(prepared: PreparedServerPairing, state: Active, row: ServerRegistryRecord): PairingSaveResult.Saved {
        val incarnation = requireNotNull(row.credentialIncarnationId)
        val next = state.marker.copy(phase = PairingAttemptMarker.Phase.LOCAL_COMMITTED, credentialIncarnation = incarnation)
        // Registry commit is already authoritative. Secondary storage errors never become PAIR failures.
        runCatching { updateMarker(state, next) }
        val completion = if (state.marker.addition != null) finishSelection(state.marker) else {
            runCatching { markers.complete(state.marker) }; PairingSelectionResult(PairingSelectionCompletion.NOT_REQUESTED)
        }
        drop(prepared)
        return PairingSaveResult.Saved(row.serverId, row.savedServer.friendlyName, incarnation, completion.status, completion.navigation, state.retirement)
    }

    private fun finishSelection(marker: PairingAttemptMarker): PairingSelectionResult {
        val receipt = marker.addition ?: return PairingSelectionResult(PairingSelectionCompletion.NOT_REQUESTED)
        val result = try { completeSelection(receipt) } catch (_: Exception) { PairingSelectionResult(PairingSelectionCompletion.STORAGE_FAILED) }
        if (result.status != PairingSelectionCompletion.STORAGE_FAILED) {
            try { check(markers.complete(marker)) } catch (_: Exception) { return PairingSelectionResult(PairingSelectionCompletion.STORAGE_FAILED) }
        }
        return result
    }

    private fun localFailure(prepared: PreparedServerPairing, state: Active, isAdmitted: () -> Boolean): PairingSaveResult {
        if (!admitted(isAdmitted) || synchronized(lock) { active[prepared.operationId] !== state }) {
            drop(prepared); return PairingSaveResult.Stale
        }
        if (state.retryUsed) { drop(prepared); return PairingSaveResult.Uncertain(prepared.operationId) }
        state.phase = Phase.RECOVERY; state.recoveryActionId = UUID.randomUUID().toString()
        return PairingSaveResult.LocalSaveFailed(PairingSaveRecovery(requireNotNull(state.recoveryActionId)))
    }

    private fun committedRow(marker: PairingAttemptMarker): ServerRegistryRecord? {
        if (marker.credentialHash == null) return null
        val row = registry.find(marker.serverId) ?: return null
        val connection = row.connection ?: return null
        if (row.normalizedBaseUrl.value != marker.origin || credentialHash(connection) != marker.credentialHash) return null
        if (marker.mode == PairingAttemptMarker.Mode.ADD) {
            return row.takeIf { marker.addition != null && row.credentialRevision == 0L && row.credentialIncarnationId == marker.credentialIncarnation }
        }
        return row.takeIf { row.credentialRevision == Math.addExact(requireNotNull(marker.originalCredentialRevision), 1) &&
            row.credentialIncarnationId != null && row.credentialIncarnationId != marker.originalCredentialIncarnation }
    }

    private fun state(prepared: PreparedServerPairing, phase: Phase, isAdmitted: () -> Boolean): Active? = synchronized(lock) {
        val state = active[prepared.operationId] ?: return@synchronized null
        if (state.phase != phase || !admitted(isAdmitted) || System.nanoTime() - state.createdAtNanos > TOKEN_LIFETIME_NANOS) {
            active.remove(prepared.operationId); null
        } else state
    }
    private fun updateMarker(state: Active, next: PairingAttemptMarker) {
        check(markers.replace(state.marker, next)) { "Pairing receipt changed" }; state.marker = next
    }
    private fun completeDefinite(prepared: PreparedServerPairing, state: Active) {
        drop(prepared); runCatching { markers.complete(state.marker) }
    }
    private fun drop(prepared: PreparedServerPairing) { synchronized(lock) { active.remove(prepared.operationId)?.connection = null } }
    private fun admitted(isAdmitted: () -> Boolean) = isReady() && isAdmitted()
    private fun inputHash(input: ServerPairingInput) = hash(listOf(input.mode.toString(), input.rawOrigin, input.deviceLabel, input.pairingCode)
        .joinToString("") { "${it.length}:$it" })
    private fun credentialHash(connection: Connection) = hash(connection.origin.value + "\u0000" + connection.token.orEmpty())
    private fun hash(value: String) = MessageDigest.getInstance("SHA-256").digest(value.encodeToByteArray()).joinToString("") { "%02x".format(it.toInt() and 255) }
    private fun matches(row: ServerRegistryRecord?, witness: ServerConnectionWitness) = row != null &&
        row.serverId == witness.serverId && row.credentialRevision == witness.credentialRevision &&
        row.credentialIncarnationId == witness.credentialIncarnationId && row.connection === witness.connection
    private fun mapFailure(error: ApiFailure) = when (error) {
        is ApiFailure.Network, ApiFailure.Timeout -> PairingServiceFailure.NETWORK
        is ApiFailure.Http -> PairingServiceFailure.UNAVAILABLE
        is ApiFailure.Redirect, is ApiFailure.Protocol -> PairingServiceFailure.INVALID_RESPONSE
    }
    private fun checkMain() = check(Looper.myLooper() == Looper.getMainLooper()) { "Pairing commit/cancel requires main-thread admission" }
    private companion object { const val TOKEN_LIFETIME_NANOS = 5L * 60 * 1_000_000_000 }
}
