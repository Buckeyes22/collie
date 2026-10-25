package com.lateapex.collie.data

import com.lateapex.collie.domain.CollieOrigin
import com.lateapex.collie.domain.Connection
import com.lateapex.collie.domain.SavedServer
import com.lateapex.collie.domain.ServerId

/** Existing encrypted connection and navigation format; null alone denotes missing custody. */
private val REGISTRY_INCARNATION_ID = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")

/** Immutable registry view. Its revision orders registry transactions, not credential authority. */
data class ServerRegistryCapture(
    val registryRevision: Long,
    val records: List<ServerRegistryRecord>,
) {
    init {
        require(registryRevision >= 0)
        require(records.map { it.savedServer.id }.toSet().size == records.size)
    }

    fun find(serverId: ServerId): ServerRegistryRecord? = records.firstOrNull { it.savedServer.id == serverId }
}

/**
 * Committed record snapshot used by runtime/navigation resolution. A null incarnation represents
 * the explicit supported legacy-missing state; it is different from an unsupported/null capture.
 * [savedServer] retains the destination metadata after retirement. Only [activeConnection] is
 * projected into repository admission; an absent credential has neither a Connection nor an ID.
 */
data class ServerRegistryRecord(
    val savedServer: SavedServer,
    val metadataRevision: Long,
    val credentialRevision: Long,
    val credentialIncarnationId: String?,
    val activeConnection: Connection? = savedServer.connection,
) {
    init {
        require(metadataRevision >= 0)
        require(credentialRevision >= 0)
        require(credentialIncarnationId == null || REGISTRY_INCARNATION_ID.matches(credentialIncarnationId)) {
            "Credential incarnation must use the existing canonical UUID format"
        }
        require(activeConnection == null || activeConnection === savedServer.connection)
        require(activeConnection != null || (credentialIncarnationId == null && savedServer.connection.token == null))
    }

    val serverId: ServerId get() = savedServer.id
    val connection: Connection? get() = activeConnection
    val normalizedBaseUrl: CollieOrigin get() = savedServer.normalizedBaseUrl

    override fun toString(): String =
        "ServerRegistryRecord(serverId=$serverId, metadataRevision=$metadataRevision, " +
            "credentialRevision=$credentialRevision, hasIncarnation=${credentialIncarnationId != null})"
}

/** The exact per-server credential state captured for conditional replacement or retirement. */
data class ServerConnectionWitness(
    val serverId: ServerId,
    val credentialRevision: Long,
    val credentialIncarnationId: String?,
    val connection: Connection?,
) {
    init {
        require(credentialRevision >= 0)
        require(credentialIncarnationId == null || REGISTRY_INCARNATION_ID.matches(credentialIncarnationId)) {
            "Credential incarnation must use the existing canonical UUID format"
        }
    }

    override fun toString(): String =
        "ServerConnectionWitness(serverId=$serverId, credentialRevision=$credentialRevision, " +
            "hasIncarnation=${credentialIncarnationId != null}, connected=${connection != null})"
}

/**
 * A field-specific metadata patch. `Set(null)` explicitly clears optional color; `Keep` is a no-op.
 * Metadata never carries a copied Connection, so an old edit cannot overwrite a newer credential.
 */
sealed interface FieldUpdate<out T> {
    data object Keep : FieldUpdate<Nothing>
    data class Set<T>(val value: T) : FieldUpdate<T>
}

data class ServerMetadataPatch(
    val friendlyName: FieldUpdate<String> = FieldUpdate.Keep,
    val colorKey: FieldUpdate<String?> = FieldUpdate.Keep,
    val monitoringEnabled: FieldUpdate<Boolean> = FieldUpdate.Keep,
    val sortOrder: FieldUpdate<Int> = FieldUpdate.Keep,
)

sealed interface RegistryMutationResult {
    data class Committed(val capture: ServerRegistryCapture) : RegistryMutationResult
    data class Conflict(val current: ServerRegistryRecord?) : RegistryMutationResult
    data class DuplicateOrigin(val existingServerId: ServerId) : RegistryMutationResult
}

sealed interface RegistryOrderResult {
    data class Committed(val capture: ServerRegistryCapture) : RegistryOrderResult
    data class Conflict(val current: ServerRegistryCapture) : RegistryOrderResult
}

/**
 * Contract for transactional, committed registry operations. Implementations publish only after
 * commit and invoke observers outside mutation locks. Capture/find return committed values only.
 */
interface ServerRegistryStore {
    fun capture(): ServerRegistryCapture

    fun find(serverId: ServerId): ServerRegistryRecord? = capture().find(serverId)

    /** Register an observer, then deliver its initial committed capture outside mutation locks. */
    fun observe(observer: (ServerRegistryCapture) -> Unit): AutoCloseable

    /** Insert one record, rejecting a duplicate normalized origin. Null preserves legacy-missing. */
    fun insert(
        server: SavedServer,
        credentialIncarnationId: String? = newCredentialIncarnationId(),
    ): RegistryMutationResult

    /** Insert only if the complete pre-insert registry capture is still current. */
    fun insertAtRevision(
        expectedRegistryRevision: Long,
        server: SavedServer,
        credentialIncarnationId: String = newCredentialIncarnationId(),
    ): RegistryMutationResult

    /** Apply only the supplied metadata fields to the latest record; never accepts stale credentials. */
    fun updateMetadata(
        serverId: ServerId,
        expectedMetadataRevision: Long? = null,
        patch: ServerMetadataPatch,
    ): RegistryMutationResult

    /** Atomically set the complete saved order against one captured registry revision. */
    fun reorder(expectedRegistryRevision: Long, orderedServerIds: List<ServerId>): RegistryOrderResult

    /**
     * Exact server, credential revision, incarnation and Connection identity compare-and-set.
     * Null retires the active credential, removes its bearer and incarnation, and retains saved
     * metadata. A non-null replacement must have the same normalized origin. Metadata-only
     * transactions preserve this witness and the exact active Connection object.
     */
    fun replaceCredential(
        expected: ServerConnectionWitness,
        replacement: Connection?,
    ): RegistryMutationResult

    /** Exact witness removal; an old incarnation cannot remove a successor or a re-added ID. */
    fun remove(expected: ServerConnectionWitness): RegistryMutationResult

    companion object {
        fun newCredentialIncarnationId(): String = java.util.UUID.randomUUID().toString()
    }
}

/**
 * Projection of one immutable ServerId through the existing repository-facing API.
 *
 * Its owner and normalized origin never follow the picker. Compatibility methods translate to
 * the same mandatory atomic server-scoped CAS. Null clears active credentials while retaining the
 * saved destination; registry removal is a separate transaction. No check/save fallback is allowed.
 */
interface ServerConnectionStore : ConnectionStore {
    val serverId: ServerId
    val normalizedBaseUrl: CollieOrigin

    fun captureServerCommitted(): ServerConnectionWitness

    fun observeServerCommitted(observer: (ServerConnectionWitness) -> Unit): AutoCloseable

    fun compareAndSetServer(
        expected: ServerConnectionWitness,
        replacement: Connection?,
    ): Boolean

    /**
     * Required supported capture, including absent credentials and legacy-missing incarnation.
     * Unchanged credentials retain the exact Connection and capture object across metadata edits.
     */
    override fun captureCommitted(): CommittedConnectionSnapshot

    /** Required projection implementations publish this owner's committed witness. */
    override fun observeCommitted(observer: (CommittedConnectionSnapshot) -> Unit): AutoCloseable

    /** Required atomic CAS. Never inherit ConnectionStore's default false/no-op implementation. */
    override fun compareAndSet(
        expected: CommittedConnectionSnapshot,
        replacement: Connection?,
    ): Boolean

    /** Existing pairing flow remains usable, but can only replace credentials at this exact origin. */
    override fun save(connection: Connection) {
        val expected = captureServerCommitted()
        require(normalizedBaseUrl == connection.origin) {
            "A server-bound projection cannot change its normalized origin"
        }
        check(compareAndSetServer(expected, connection)) { "Server credential changed during save" }
    }

    override fun clear() {
        val expected = captureServerCommitted()
        if (expected.connection == null) return
        check(compareAndSetServer(expected, null)) {
            "Server credential changed during clear"
        }
    }

    /** Compatibility by object identity, followed by the exact atomic committed-witness CAS. */
    override fun compareAndSet(expected: Connection, replacement: Connection): Boolean {
        val snapshot = captureServerCommitted()
        return snapshot.connection === expected && compareAndSetServer(snapshot, replacement)
    }
}

