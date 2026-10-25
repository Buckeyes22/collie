package com.lateapex.collie.data

import android.content.Context
import com.lateapex.collie.domain.ServerId
import kotlinx.serialization.Serializable

/** Durable presentation evidence only: no bearer, code, Connection or live witness is persisted. */
data class PairingAdditionReceipt(
    val attemptId: String,
    val serverId: ServerId,
    val credentialIncarnation: String,
    val credentialHash: String,
    val expectedNavigationRevision: Long,
    val expectedRegistryRevision: Long,
    val priorRecordCount: Int,
    val sortOrder: Int,
)

data class PairingAttemptMarker(
    val attemptId: String,
    val serverId: ServerId,
    val mode: Mode,
    val startedAtMillis: Long,
    val origin: String,
    val originalNavigationRevision: Long,
    val phase: Phase = Phase.DISPATCHED,
    val credentialIncarnation: String? = null,
    val credentialHash: String? = null,
    val addition: PairingAdditionReceipt? = null,
    val originalCredentialRevision: Long? = null,
    val originalCredentialIncarnation: String? = null,
) {
    enum class Mode { ADD, REPAIR }
    enum class Phase { DISPATCHED, REMOTE_PAIRED, PREPARED_ADD, LOCAL_COMMITTED }
    override fun toString() = "PairingAttemptMarker(attemptId=$attemptId, serverId=$serverId, mode=$mode, phase=$phase)"
}

@Serializable private data class StoredPairingReceipt(
    val attemptId: String, val serverId: String, val incarnation: String, val hash: String,
    val navigationRevision: Long, val registryRevision: Long, val count: Int, val sortOrder: Int,
)
@Serializable private data class StoredPairingMarker(
    val attemptId: String, val serverId: String, val mode: String, val startedAt: Long,
    val origin: String, val navigationRevision: Long, val phase: String,
    val incarnation: String? = null, val hash: String? = null, val addition: StoredPairingReceipt? = null,
    val originalRevision: Long? = null, val originalIncarnation: String? = null,
)
@Serializable private data class StoredPairingMarkers(val schema: Int = 1, val markers: List<StoredPairingMarker>)

/** Atomic encrypted file + exact readback; a fresh handle never adopts failed preference RAM. */
class PairingAttemptMarkerStore(context: Context, cipher: SecretCipher) {
    private val file = VerifiedEncryptedStateFile(context, "pairing-attempts-v1", cipher,
        StoredPairingMarkers.serializer(), ::validate)
    internal var beforeCommitForTesting: () -> Unit
        get() = file.beforeCommitForTesting
        set(value) { file.beforeCommitForTesting = value }

    fun snapshot(): List<PairingAttemptMarker> = synchronized(file.lock) { read().sortedBy { it.startedAtMillis } }

    fun begin(marker: PairingAttemptMarker) = synchronized(file.lock) {
        val prior = read()
        check(prior.size < MAX_MARKERS && prior.none { it.attemptId == marker.attemptId || it.origin == marker.origin }) {
            "Pairing attempt requires explicit recovery"
        }
        write(prior + marker)
    }

    /** The entire original row is a CAS witness, including its prepared addition receipt. */
    fun replace(expected: PairingAttemptMarker, replacement: PairingAttemptMarker): Boolean = synchronized(file.lock) {
        require(expected.attemptId == replacement.attemptId && expected.serverId == replacement.serverId &&
            expected.mode == replacement.mode && expected.origin == replacement.origin &&
            expected.originalNavigationRevision == replacement.originalNavigationRevision &&
            expected.startedAtMillis == replacement.startedAtMillis &&
            expected.originalCredentialRevision == replacement.originalCredentialRevision &&
            expected.originalCredentialIncarnation == replacement.originalCredentialIncarnation)
        val prior = read()
        if (prior.firstOrNull { it.attemptId == expected.attemptId } != expected) return@synchronized false
        write(prior.map { if (it.attemptId == expected.attemptId) replacement else it })
        true
    }

    fun complete(expected: PairingAttemptMarker): Boolean = synchronized(file.lock) {
        val prior = read()
        val actual = prior.firstOrNull { it.attemptId == expected.attemptId } ?: return@synchronized true
        if (actual != expected) return@synchronized false
        write(prior.filterNot { it.attemptId == expected.attemptId })
        true
    }

    private fun read() = file.read()?.markers?.map { it.public() }.orEmpty()
    private fun write(markers: List<PairingAttemptMarker>) = file.write(StoredPairingMarkers(markers = markers.map { it.stored() }))

    companion object {
        const val ALIAS = "com.lateapex.collie.pairing-attempts.v1"
        val ASSOCIATED_DATA: ByteArray get() = "collie-pairing-attempts-v1".encodeToByteArray()
        const val MAX_MARKERS = 20
        private val uuid = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
        private val hash = Regex("[0-9a-f]{64}")
        private fun validate(state: StoredPairingMarkers) {
            require(state.schema == 1 && state.markers.size <= MAX_MARKERS)
            require(state.markers.map { it.attemptId }.distinct().size == state.markers.size)
            require(state.markers.map { it.origin }.distinct().size == state.markers.size)
            state.markers.forEach { row ->
                require(uuid.matches(row.attemptId) && row.startedAt >= 0 && row.navigationRevision >= 1)
                ServerId.parse(row.serverId)
                require(row.origin.length in 1..2048 &&
                    com.lateapex.collie.network.OriginValidator().requireValid(row.origin).value == row.origin)
                val mode = PairingAttemptMarker.Mode.valueOf(row.mode)
                PairingAttemptMarker.Phase.valueOf(row.phase)
                if (mode == PairingAttemptMarker.Mode.REPAIR) require(row.originalRevision != null)
                else require(row.originalRevision == null && row.originalIncarnation == null && row.incarnation != null)
                require(row.incarnation == null || uuid.matches(row.incarnation))
                require(row.originalIncarnation == null || uuid.matches(row.originalIncarnation))
                require(row.originalRevision == null || row.originalRevision >= 0)
                require(row.hash == null || hash.matches(row.hash))
                if (row.phase != PairingAttemptMarker.Phase.DISPATCHED.name) require(row.hash != null)
                row.addition?.let { receipt ->
                    require(row.mode == PairingAttemptMarker.Mode.ADD.name && receipt.attemptId == row.attemptId &&
                        receipt.serverId == row.serverId && receipt.incarnation == row.incarnation && receipt.hash == row.hash &&
                        receipt.navigationRevision == row.navigationRevision && receipt.registryRevision >= 0 &&
                        receipt.count in 0 until EncryptedServerRegistryStore.MAX_SERVERS && receipt.sortOrder == receipt.count)
                }
                if (row.phase == PairingAttemptMarker.Phase.PREPARED_ADD.name) require(row.addition != null)
            }
        }
    }
}

private fun PairingAdditionReceipt.stored() = StoredPairingReceipt(attemptId, serverId.value, credentialIncarnation,
    credentialHash, expectedNavigationRevision, expectedRegistryRevision, priorRecordCount, sortOrder)
private fun StoredPairingReceipt.public() = PairingAdditionReceipt(attemptId, ServerId.parse(serverId), incarnation,
    hash, navigationRevision, registryRevision, count, sortOrder)
private fun PairingAttemptMarker.stored() = StoredPairingMarker(attemptId, serverId.value, mode.name,
    startedAtMillis, origin, originalNavigationRevision, phase.name, credentialIncarnation, credentialHash,
    addition?.stored(), originalCredentialRevision, originalCredentialIncarnation)
private fun StoredPairingMarker.public() = PairingAttemptMarker(attemptId, ServerId.parse(serverId),
    PairingAttemptMarker.Mode.valueOf(mode), startedAt, origin, navigationRevision,
    PairingAttemptMarker.Phase.valueOf(phase), incarnation, hash, addition?.public(), originalRevision, originalIncarnation)
