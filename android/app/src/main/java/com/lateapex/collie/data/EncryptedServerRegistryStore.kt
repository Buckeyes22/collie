package com.lateapex.collie.data

import android.content.Context
import android.content.SharedPreferences
import android.util.Base64
import com.lateapex.collie.domain.Connection
import com.lateapex.collie.domain.SavedServer
import com.lateapex.collie.domain.ServerId
import com.lateapex.collie.network.OriginValidator
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * One encrypted, bounded registry envelope. Construction only opens the new format; it never
 * imports or clears the legacy connection. MS-027 owns wiring [importLegacyIfNeeded] at startup.
 * A present but unreadable registry is retained and causes fail-closed recovery errors.
 */
class EncryptedServerRegistryStore(
    context: Context,
    private val cipher: SecretCipher,
    private val json: Json,
    private val originValidator: OriginValidator,
    preferencesOverride: SharedPreferences? = null,
) : ServerRegistryStore {
    private val preferences = preferencesOverride
        ?: context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
    // SharedPreferences.commit() changes its memory map even when the disk write fails. That map
    // is not committed authority. Share the validated state as well as its lock across all handles
    // for this preference identity; constructing another store cannot adopt a failed candidate.
    private val backend: CommittedBackend = synchronized(backends) {
        backends[preferences] ?: run {
            val raw = readRaw()
            CommittedBackend(readState(raw), raw).also { backends[preferences] = it }
        }
    }.also { shared -> synchronized(shared) { requireHealthy(shared) } }

    /** Deterministic crash seam for proving the durable handoff order in JVM tests. */
    @Volatile internal var beforeLegacyCleanupForTesting: () -> Unit = {}

    /** Production constructor using a key and authenticated-data namespace unique to this format. */
    constructor(
        context: Context,
        json: Json,
        originValidator: OriginValidator,
        preferencesOverride: SharedPreferences? = null,
    ) : this(
        context,
        AndroidKeystoreCipher(REGISTRY_KEY_ALIAS, REGISTRY_ASSOCIATED_DATA),
        json,
        originValidator,
        preferencesOverride,
    )

    override fun capture(): ServerRegistryCapture = synchronized(backend) {
        requireHealthy(backend)
        backend.state.capture()
    }

    override fun observe(observer: (ServerRegistryCapture) -> Unit): AutoCloseable {
        val initial = capture()
        backend.observers += observer
        runCatching { observer(capture().takeIf { it.registryRevision >= initial.registryRevision } ?: initial) }
        return AutoCloseable { backend.observers -= observer }
    }

    override fun insert(server: SavedServer, credentialIncarnationId: String?): RegistryMutationResult =
        mutate { prior ->
            require(credentialIncarnationId == null || INCARNATION.matches(credentialIncarnationId))
            val existing = prior.records.firstOrNull { it.serverId == server.id }
            require(existing == null && server.id.value !in prior.removedIds) { "Server ID has already been used" }
            val duplicate = prior.records.firstOrNull { it.normalizedBaseUrl == server.normalizedBaseUrl }
            if (duplicate != null) return@mutate Pair(prior, RegistryMutationResult.DuplicateOrigin(duplicate.serverId))
            val record = ServerRegistryRecord(server, 0, 0, credentialIncarnationId)
            val next = prior.copy(records = prior.records + record)
            Pair(next, RegistryMutationResult.Committed(next.capture()))
        }

    override fun insertAtRevision(
        expectedRegistryRevision: Long,
        server: SavedServer,
        credentialIncarnationId: String,
    ): RegistryMutationResult {
        val result: RegistryMutationResult
        synchronized(backend) {
            requireHealthy(backend)
            check(backend.state.startupImport?.activated != false) { "Startup reconciliation is incomplete" }
            val prior = backend.state
            if (prior.registryRevision != expectedRegistryRevision) {
                return RegistryMutationResult.Conflict(prior.records.firstOrNull { it.serverId == server.id })
            }
            require(INCARNATION.matches(credentialIncarnationId))
            val existing = prior.records.firstOrNull { it.serverId == server.id }
            require(existing == null && server.id.value !in prior.removedIds) { "Server ID has already been used" }
            val duplicate = prior.records.firstOrNull { it.normalizedBaseUrl == server.normalizedBaseUrl }
            if (duplicate != null) return RegistryMutationResult.DuplicateOrigin(duplicate.serverId)
            if (prior.records.size >= MAX_SERVERS) throw IllegalStateException("Saved server capacity is exhausted")
            require(server.sortOrder == prior.records.size) { "A revision-checked addition must append at the captured saved order" }
            val existingInDisplayOrder = prior.records.sortedWith(
                compareBy<ServerRegistryRecord> { it.savedServer.sortOrder }.thenBy { it.serverId.value },
            ).mapIndexed { index, record ->
                if (record.savedServer.sortOrder == index) record else record.copy(
                    savedServer = record.savedServer.copy(sortOrder = index),
                    metadataRevision = Math.addExact(record.metadataRevision, 1L),
                )
            }
            val record = ServerRegistryRecord(server, 0, 0, credentialIncarnationId)
            val next = prior.copy(
                registryRevision = Math.addExact(prior.registryRevision, 1L),
                records = existingInDisplayOrder + record,
                migrationComplete = prior.migrationComplete,
                hasRegistry = true,
            )
            validateState(next)
            commitLocked(next)
            result = RegistryMutationResult.Committed(backend.state.capture())
        }
        notifyCommitted()
        return result
    }

    override fun updateMetadata(
        serverId: ServerId,
        expectedMetadataRevision: Long?,
        patch: ServerMetadataPatch,
    ): RegistryMutationResult = mutate { prior ->
        val current = prior.records.firstOrNull { it.serverId == serverId }
            ?: return@mutate Pair(prior, RegistryMutationResult.Conflict(null))
        if (expectedMetadataRevision != null && current.metadataRevision != expectedMetadataRevision) {
            return@mutate Pair(prior, RegistryMutationResult.Conflict(current))
        }
        val saved = current.savedServer
        val updatedSaved = SavedServer(
            id = saved.id,
            friendlyName = when (val v = patch.friendlyName) { FieldUpdate.Keep -> saved.friendlyName; is FieldUpdate.Set -> v.value },
            connection = saved.connection,
            colorKey = when (val v = patch.colorKey) { FieldUpdate.Keep -> saved.colorKey; is FieldUpdate.Set -> v.value },
            monitoringEnabled = when (val v = patch.monitoringEnabled) { FieldUpdate.Keep -> saved.monitoringEnabled; is FieldUpdate.Set -> v.value },
            sortOrder = when (val v = patch.sortOrder) { FieldUpdate.Keep -> saved.sortOrder; is FieldUpdate.Set -> v.value },
        )
        val updated = current.copy(savedServer = updatedSaved, metadataRevision = Math.addExact(current.metadataRevision, 1L))
        val next = prior.copy(records = prior.records.map { if (it.serverId == serverId) updated else it })
        Pair(next, RegistryMutationResult.Committed(next.capture()))
    }

    override fun reorder(expectedRegistryRevision: Long, orderedServerIds: List<ServerId>): RegistryOrderResult {
        val result: RegistryOrderResult
        var changed = false
        synchronized(backend) {
            requireHealthy(backend)
            check(backend.state.startupImport?.activated != false) { "Startup reconciliation is incomplete" }
            val prior = backend.state
            val current = prior.capture()
            if (expectedRegistryRevision != prior.registryRevision ||
                orderedServerIds.size != prior.records.size ||
                orderedServerIds.size > MAX_SERVERS ||
                orderedServerIds.distinct().size != orderedServerIds.size ||
                orderedServerIds.toSet() != prior.records.map { it.serverId }.toSet()) {
                return RegistryOrderResult.Conflict(current)
            }
            val byId = prior.records.associateBy { it.serverId }
            val reordered = orderedServerIds.mapIndexed { index, id ->
                val record = requireNotNull(byId[id])
                if (record.savedServer.sortOrder == index) record else {
                    record.copy(
                        savedServer = record.savedServer.copy(sortOrder = index),
                        metadataRevision = Math.addExact(record.metadataRevision, 1L),
                    )
                }
            }
            if (reordered == prior.records) {
                return RegistryOrderResult.Committed(current)
            }
            val next = prior.copy(
                registryRevision = Math.addExact(prior.registryRevision, 1L),
                records = reordered,
                migrationComplete = prior.migrationComplete,
                hasRegistry = true,
            )
            validateState(next)
            commitLocked(next)
            changed = true
            result = RegistryOrderResult.Committed(backend.state.capture())
        }
        if (changed) notifyCommitted()
        return result
    }

    override fun replaceCredential(expected: ServerConnectionWitness, replacement: Connection?): RegistryMutationResult =
        credentialMutation(expected, replacement !== expected.connection || expected.credentialIncarnationId == null,
            validate = { current -> require(replacement == null || replacement.origin == current.normalizedBaseUrl) {
                "Credential replacement cannot change the saved origin"
            } },
        ) {
        mutate(publish = false) { prior ->
            val current = prior.records.firstOrNull { it.serverId == expected.serverId }
                ?: return@mutate Pair(prior, RegistryMutationResult.Conflict(null))
            if (!matches(current, expected)) return@mutate Pair(prior, RegistryMutationResult.Conflict(current))
            require(replacement == null || replacement.origin == current.normalizedBaseUrl) {
                "Credential replacement cannot change the saved origin"
            }
            val active = replacement
            val saved = current.savedServer.copy(
                connection = active ?: Connection(current.normalizedBaseUrl, current.savedServer.connection.label, null),
            )
            val updated = current.copy(
                savedServer = saved,
                credentialRevision = Math.addExact(current.credentialRevision, 1L),
                credentialIncarnationId = when {
                    active == null -> null
                    active === current.activeConnection -> current.credentialIncarnationId
                        ?: ServerRegistryStore.newCredentialIncarnationId()
                    else -> ServerRegistryStore.newCredentialIncarnationId()
                },
                activeConnection = active,
            )
            val next = prior.copy(records = prior.records.map { if (it.serverId == expected.serverId) updated else it })
            Pair(next, RegistryMutationResult.Committed(next.capture()))
        }
    }

    override fun remove(expected: ServerConnectionWitness): RegistryMutationResult = credentialMutation(expected, true) { mutate(publish = false) { prior ->
        val current = prior.records.firstOrNull { it.serverId == expected.serverId }
            ?: return@mutate Pair(prior, RegistryMutationResult.Conflict(null))
        if (!matches(current, expected)) return@mutate Pair(prior, RegistryMutationResult.Conflict(current))
        require(prior.removedIds.size < MAX_TOMBSTONES) { "Server removal tombstone capacity is exhausted" }
        val next = prior.copy(
            records = prior.records.filterNot { it.serverId == expected.serverId },
            removedIds = prior.removedIds + expected.serverId.value,
        )
        Pair(next, RegistryMutationResult.Committed(next.capture()))
    } }

    /** Atomic retirement/journal commit; observers wait until caller closes original admission. */
    internal fun removeForRetirement(expected: ServerConnectionWitness, operationId: String,
        requiredSteps: List<String>, originalNavigationRevision: Long? = null): DeferredServerRemoval =
        retireCredentialForManagement(expected, null, true, operationId, requiredSteps, originalNavigationRevision)

    internal fun replaceForRetirement(expected: ServerConnectionWitness, replacement: Connection,
        operationId: String, requiredSteps: List<String>): DeferredServerRemoval =
        retireCredentialForManagement(expected, replacement, false, operationId, requiredSteps)

    private fun retireCredentialForManagement(expected: ServerConnectionWitness, replacement: Connection?,
        remove: Boolean, operationId: String, requiredSteps: List<String>, originalNavigationRevision: Long? = null): DeferredServerRemoval =
        CredentialPublicationFence.withLock {
            val original = synchronized(backend) {
                requireHealthy(backend)
                check(backend.state.startupImport?.activated != false) { "Startup reconciliation is incomplete" }
                val kind = if (remove) "remove" else "repair"
                val owner = expected.connection?.let { removalOriginalOwner(it, expected.credentialIncarnationId) }
                val existing = backend.state.removals.firstOrNull { it.serverId == expected.serverId.value &&
                    it.credentialRevision == expected.credentialRevision && it.credentialIncarnation == expected.credentialIncarnationId &&
                    it.originalOwner == owner && it.kind == kind }
                if (existing != null) {
                    val row = backend.state.records.firstOrNull { it.serverId == expected.serverId }
                    val sameReplacement = remove || replacement != null && existing.replacementIncarnation != null &&
                        existing.replacementOwner == removalOriginalOwner(replacement, existing.replacementIncarnation) &&
                        row?.credentialIncarnationId == existing.replacementIncarnation &&
                        row.connection?.let { removalOriginalOwner(it, row.credentialIncarnationId) } == existing.replacementOwner
                    if (existing.requiredSteps == requiredSteps && sameReplacement) {
                        return@withLock DeferredServerRemoval(existing, null, true, backend.state.capture()) { notifyCommitted() }
                    }
                    return@withLock DeferredServerRemoval(null, row, false) {}
                }
                val current = backend.state.records.firstOrNull { it.serverId == expected.serverId }
                if (current == null || !matches(current, expected)) {
                    return@withLock DeferredServerRemoval(null, current, false) {}
                }
                require(replacement == null || replacement.origin == current.normalizedBaseUrl)
                require(backend.state.removals.size < MAX_TOMBSTONES) { "Retirement receipt capacity is exhausted" }
                if (remove) require(backend.state.removedIds.size < MAX_TOMBSTONES) { "Removal tombstone capacity is exhausted" }
                current
            }
            val newIncarnation = replacement?.let { ServerRegistryStore.newCredentialIncarnationId() }
            val receipt = SavedServerRemovalReceipt(operationId, expected.serverId.value,
                expected.credentialRevision, expected.credentialIncarnationId, original.normalizedBaseUrl.value,
                original.savedServer.friendlyName, expected.connection?.let { removalOriginalOwner(it, expected.credentialIncarnationId) },
                requiredSteps.toList(), if (remove) "remove" else "repair", newIncarnation,
                replacement?.let { removalOriginalOwner(it, newIncarnation) })
                .copy(originalPushCredentialHash = expected.connection?.let(::removalPushCredentialHash),
                    originalNavigationRevision = originalNavigationRevision).also { it.validate() }
            fun candidate(prior: RegistryState): RegistryState {
                val current = requireNotNull(prior.records.firstOrNull { it.serverId == expected.serverId })
                check(matches(current, expected)) { "Original retirement credential changed" }
                val records = if (remove) prior.records.filterNot { it.serverId == expected.serverId } else {
                    val changed = current.copy(savedServer = current.savedServer.copy(connection = requireNotNull(replacement)),
                        credentialRevision = Math.addExact(current.credentialRevision, 1L),
                        credentialIncarnationId = newIncarnation, activeConnection = replacement)
                    prior.records.map { if (it.serverId == expected.serverId) changed else it }
                }
                return prior.copy(registryRevision = Math.addExact(prior.registryRevision, 1L), hasRegistry = true,
                    records = records, removedIds = if (remove) prior.removedIds + expected.serverId.value else prior.removedIds,
                    removals = prior.removals + receipt).also(::validateState)
            }
            // Refuse encoding/capacity before any pre-retirement callback runs.
            synchronized(backend) { encode(candidate(backend.state)) }
            // Existing push retirement callbacks run outside backend, and never enter repository,
            // coordinator or runtime locks. Metadata may advance; rebuild from that latest state.
            if (expected.connection != null) backend.credentialRetirements.forEach { it(expected) }
            synchronized(backend) {
                requireHealthy(backend)
                commitLocked(candidate(backend.state))
                val durable = requireNotNull(backend.state.removals.singleOrNull { it.operationId == operationId })
                DeferredServerRemoval(durable, null, true, backend.state.capture()) { notifyCommitted() }
            }
        }

    internal fun removalReceipts(): List<SavedServerRemovalReceipt> = synchronized(backend) {
        requireHealthy(backend); backend.state.removals.toList()
    }

    /** Restart/retry can release a fresh committed notification after exact admission closure. */
    internal fun publishRetirement(expected: SavedServerRemovalReceipt) {
        synchronized(backend) {
            requireHealthy(backend)
            check(backend.state.removals.singleOrNull { it.operationId == expected.operationId } == expected &&
                provesRetirement(backend.state, expected)) { "Retirement publication proof changed" }
        }
        notifyCommitted()
    }

    /** Each ACK is a separate verified durable registry transaction; sibling records are retained. */
    internal fun acknowledgeRemovalStep(expected: SavedServerRemovalReceipt, stepId: String): SavedServerRemovalReceipt = synchronized(backend) {
        requireHealthy(backend)
        val prior = backend.state
        val current = requireNotNull(prior.removals.singleOrNull { it.operationId == expected.operationId })
        check(current == expected && provesRetirement(prior, current)) {
            "Removal cleanup receipt changed"
        }
        require(stepId in current.requiredSteps)
        if (stepId in current.completedSteps) return@synchronized current
        val nextReceipt = current.copy(completedSteps = current.completedSteps + stepId)
        val next = prior.copy(registryRevision = Math.addExact(prior.registryRevision, 1L),
            removals = prior.removals.map { if (it.operationId == current.operationId) nextReceipt else it })
        validateState(next); commitLocked(next)
        requireNotNull(backend.state.removals.singleOrNull { it.operationId == current.operationId })
    }

    /**
     * Push publication uses the same fence as every saved-credential CAS, including clears from
     * authoritative repository denials. Retirement callbacks run before backend mutation, never
     * under its lock, and must not enter repository, coordinator, or runtime admission locks.
     * A failed callback refuses the credential mutation; a later storage failure leaves push
     * safely retired and the original credential available for explicit retry.
     */
    internal fun beforeCredentialRetirement(callback: (ServerConnectionWitness) -> Unit): AutoCloseable {
        backend.credentialRetirements += callback
        return AutoCloseable { backend.credentialRetirements -= callback }
    }

    private fun credentialMutation(
        expected: ServerConnectionWitness,
        retiresOwner: Boolean,
        validate: (ServerRegistryRecord) -> Unit = {},
        mutation: () -> RegistryMutationResult,
    ): RegistryMutationResult {
        val result = CredentialPublicationFence.withLock {
            synchronized(backend) {
                requireHealthy(backend)
                check(backend.state.startupImport?.activated != false) { "Startup reconciliation is incomplete" }
            }
            val current = capture().find(expected.serverId)
            if (current == null || !matches(current, expected)) RegistryMutationResult.Conflict(current)
            else {
                validate(current)
                if (retiresOwner && expected.connection != null) {
                    backend.credentialRetirements.forEach { it(expected) }
                }
                mutation()
            }
        }
        // Observers may enter repositories. Never deliver while holding the publication fence.
        if (result is RegistryMutationResult.Committed) notifyCommitted()
        return result
    }

    /**
     * Explicit migration primitive. The registry and completion marker share one synchronous
     * SharedPreferences commit. The old store is cleared only after a second decrypt/validation
     * read proves the committed record. Re-entry after a crash is idempotent.
     */
    fun importLegacyIfNeeded(legacy: EncryptedConnectionStore): ServerRegistryCapture {
        val outcome = synchronized(backend) {
            requireHealthy(backend)
            val durable = backend.state
            check(durable.startupImport == null) { "Staged startup import cleanup belongs to its coordinator" }
            if (durable.migrationComplete) {
                // A prior process may have died after commit/read-back but before cleanup.
                return@synchronized ImportOutcome(durable.capture(), null, durable, false)
            }
            if (durable.hasRegistry || backend.committedRaw.markerPresent) {
                throw RegistryRecoveryException("Server registry migration marker and envelope disagree")
            }
            // Capture under the registry transaction lock. Cleanup itself occurs below, after this
            // lock is released, and uses this exact committed snapshot as its CAS witness.
            val legacySnapshot = legacy.captureCommitted()
            val connection = legacySnapshot.connection
            val records = if (connection == null) emptyList() else {
                val server = SavedServer(ServerId.random(), connection.label, connection)
                listOf(ServerRegistryRecord(server, 0, 0, legacySnapshot.incarnationId))
            }
            val intended = RegistryState(
                registryRevision = if (records.isEmpty()) 0 else 1,
                records = records,
                removedIds = emptyList(),
                migrationComplete = true,
                hasRegistry = true,
            )
            validateState(intended)
            commitLocked(intended)
            ImportOutcome(backend.state.capture(), legacySnapshot, backend.state, true)
        }

        // Cleanup and publication are both outside the registry lock. Retiring an old value is
        // conditional, so a concurrent legacy pairing cannot be erased by this migration.
        if (outcome.notify) {
            notifyCommitted()
            beforeLegacyCleanupForTesting()
        }
        val cleanup = if (outcome.sourceSnapshot != null) outcome.sourceSnapshot else {
            legacy.captureCommitted().takeIf { isExactUnmodifiedImport(outcome.state, it) }
        }
        if (cleanup != null && cleanup.connection != null && !legacy.compareAndSet(cleanup, null)) {
            val current = legacy.captureCommitted()
            check(current.revision != cleanup.revision || current.incarnationId != cleanup.incarnationId ||
                current.connection !== cleanup.connection) { "Legacy cleanup requires storage recovery" }
        }
        return outcome.capture
    }

    /** Stages authority without publication or legacy cleanup; overall readiness is separate. */
    internal fun stageStartupImport(
        migrationId: String,
        proof: LegacyMigrationSourceProof,
        importedId: ServerId?,
        source: LegacyMigrationCapture?,
    ): ServerRegistryCapture = synchronized(backend) {
        requireHealthy(backend)
        val prior = backend.state
        prior.startupImport?.let {
            check(it.migrationId == migrationId && it.sourceProof == proof && it.importedServerId == importedId?.value) {
                "Registry belongs to another startup source"
            }
            return@synchronized prior.capture()
        }
        check(!prior.hasRegistry && !backend.committedRaw.markerPresent) { "Registry lacks exact startup provenance" }
        val captured = requireNotNull(source) { "Startup source proof is required" }
        check(captured.proof == proof)
        val connection = captured.snapshot.connection
        check((connection == null) == (importedId == null))
        if (connection != null) check(LegacyMigrationSourceProof.credentialDigest(connection, proof.incarnation) == proof.credentialDigest)
        val records = connection?.let { listOf(ServerRegistryRecord(
            SavedServer(requireNotNull(importedId), it.label, it), 0, 0, captured.snapshot.incarnationId)) }.orEmpty()
        val next = RegistryState(if (records.isEmpty()) 0 else 1, records, emptyList(), true, true,
            RegistryStartupImport(migrationId, proof, importedId?.value))
        validateState(next)
        commitLocked(next)
        backend.state.capture()
    }

    internal fun hasStartupImport(migrationId: String): Boolean = synchronized(backend) {
        requireHealthy(backend)
        backend.state.startupImport?.let {
            check(it.migrationId == migrationId) { "Startup migration identity changed" }
            true
        } ?: false
    }

    internal fun verifyStartupImport(migrationId: String, proof: LegacyMigrationSourceProof, importedId: String?) = synchronized(backend) {
        requireHealthy(backend)
        val receipt = requireNotNull(backend.state.startupImport) { "Registry startup proof is missing" }
        check(receipt.migrationId == migrationId && receipt.sourceProof == proof && receipt.importedServerId == importedId) {
            "Registry startup proof changed"
        }
    }

    /** Called only after the coordinator's complete marker; no observers exist before activation. */
    internal fun activateStartupImport(migrationId: String) = synchronized(backend) {
        requireHealthy(backend)
        val receipt = requireNotNull(backend.state.startupImport)
        check(receipt.migrationId == migrationId)
        if (!receipt.activated) commitLocked(backend.state.copy(startupImport = receipt.copy(activated = true)))
    }

    private fun mutate(publish: Boolean = true, block: (RegistryState) -> Pair<RegistryState, RegistryMutationResult>): RegistryMutationResult {
        val result: RegistryMutationResult
        synchronized(backend) {
            requireHealthy(backend)
            val prior = backend.state
            check(prior.startupImport?.activated != false) { "Startup reconciliation is incomplete" }
            val (candidate, outcome) = block(prior)
            if (candidate == prior) {
                return outcome
            }
            val next = candidate.copy(
                registryRevision = Math.addExact(prior.registryRevision, 1L),
                migrationComplete = prior.migrationComplete,
                hasRegistry = true,
            )
            validateState(next)
            commitLocked(next)
            result = when (outcome) {
                is RegistryMutationResult.Committed -> RegistryMutationResult.Committed(backend.state.capture())
                else -> outcome
            }
        }
        if (publish) notifyCommitted()
        return result
    }

    private fun notifyCommitted() {
        // Refresh for every recipient: a reentrant observer may commit a newer record. A callback
        // is only a notification; capture() remains the synchronous committed authority.
        backend.observers.forEach { observer -> runCatching { observer(capture()) } }
    }

    /** Must hold backend. No callback runs here. */
    private fun commitLocked(next: RegistryState) {
        val encoded = encode(next)
        val committed = try {
            preferences.edit().putString(RECORD, encoded).applyMarker(next.migrationComplete).commit()
        } catch (_: Exception) {
            // A throwing persistence implementation has the same uncertain memory map as false.
            backend.raw = readRawOrRecover()
            throw IllegalStateException("Unable to commit encrypted server registry")
        }
        backend.raw = readRawOrRecover()
        check(committed) { "Unable to commit encrypted server registry" }
        val readBack = try {
            readState(backend.raw).also {
                if (!semanticallyEqual(next, it)) throw RegistryRecoveryException("Server registry read-back mismatch")
            }
        } catch (_: Exception) {
            val failure = RegistryRecoveryException("Committed server registry requires read-back recovery")
            backend.recovery = failure
            throw failure
        }
        backend.state = retainConnectionIdentities(next, readBack)
        backend.committedRaw = backend.raw
    }

    private fun readRawOrRecover(): RawRegistry = try { readRaw() } catch (_: Exception) {
        val failure = RegistryRecoveryException("Server registry storage requires recovery")
        backend.recovery = failure
        throw failure
    }

    private fun readRaw(): RawRegistry = try {
        RawRegistry(preferences.getString(RECORD, null), preferences.contains(MIGRATION_MARKER),
            preferences.getBoolean(MIGRATION_MARKER, false))
    } catch (_: Exception) {
        throw RegistryRecoveryException("Server registry storage is corrupt")
    }

    private fun requireHealthy(shared: CommittedBackend) {
        shared.recovery?.let { throw it }
        // Detect out-of-band preference edits without interpreting them as credential authority.
        // In particular, a known failed-commit memory value stays inert across new store handles.
        if (readRaw() != shared.raw) {
            val failure = RegistryRecoveryException("Server registry changed outside its committed store")
            shared.recovery = failure
            throw failure
        }
    }

    private fun readState(raw: RawRegistry): RegistryState {
        val encoded = raw.encoded
        val marker = raw.marker
        if (encoded == null) {
            if (marker) throw RegistryRecoveryException("Server registry migration is marked complete but its envelope is missing")
            return RegistryState(0, emptyList(), emptyList(), false, false)
        }
        val state = try { decode(encoded, marker) } catch (_: Exception) {
            throw RegistryRecoveryException("Encrypted server registry is corrupt or unsupported")
        }
        if (marker != state.migrationComplete) throw RegistryRecoveryException("Server registry migration marker mismatch")
        return state
    }

    private fun encode(state: RegistryState): String {
        val clear = json.encodeToString(StoredRegistry.serializer(), state.toStored()).encodeToByteArray()
        require(clear.size <= MAX_PLAINTEXT_BYTES) { "Server registry exceeds its storage limit" }
        val sealed = cipher.encrypt(clear)
        require(sealed.iv.size in 1..MAX_IV_BYTES)
        require(sealed.ciphertext.size <= MAX_ENCRYPTED_PAYLOAD_BYTES) { "Server registry ciphertext exceeds its storage limit" }
        val encoded = json.encodeToString(
            StoredEnvelope.serializer(),
            StoredEnvelope(VERSION, Base64.encodeToString(sealed.iv, Base64.NO_WRAP), Base64.encodeToString(sealed.ciphertext, Base64.NO_WRAP)),
        )
        require(encoded.length <= MAX_ENVELOPE_CHARS) { "Server registry envelope exceeds its storage limit" }
        return encoded
    }

    private fun decode(encoded: String, marker: Boolean): RegistryState {
        require(encoded.length <= MAX_ENVELOPE_CHARS)
        val envelope = json.decodeFromString(StoredEnvelope.serializer(), encoded)
        require(envelope.version == VERSION) { "Unsupported server registry envelope version" }
        require(envelope.iv.length <= MAX_IV_BASE64_CHARS)
        require(envelope.ciphertext.length <= MAX_CIPHERTEXT_BASE64_CHARS)
        val iv = Base64.decode(envelope.iv, Base64.NO_WRAP)
        val ciphertext = Base64.decode(envelope.ciphertext, Base64.NO_WRAP)
        require(iv.size in 1..MAX_IV_BYTES)
        require(ciphertext.size <= MAX_ENCRYPTED_PAYLOAD_BYTES)
        val bytes = cipher.decrypt(CipherEnvelope(iv, ciphertext))
        require(bytes.size <= MAX_PLAINTEXT_BYTES)
        val stored = json.decodeFromString(StoredRegistry.serializer(), bytes.decodeToString())
        require(stored.schemaVersion == SCHEMA_VERSION)
        val state = stored.toState(marker)
        validateState(state)
        return state
    }

    private fun validateState(state: RegistryState) {
        require(state.registryRevision >= 0)
        require(state.records.size <= MAX_SERVERS)
        require(state.removedIds.size <= MAX_TOMBSTONES)
        require(state.removedIds.distinct().size == state.removedIds.size)
        state.removedIds.forEach { ServerId.parse(it) }
        require(state.removals.size <= MAX_TOMBSTONES && state.removals.map { it.operationId }.distinct().size == state.removals.size &&
            state.removals.map { Triple(it.serverId, it.credentialRevision, it.credentialIncarnation) }.distinct().size == state.removals.size)
        state.removals.forEach { it.validate(); require(provesRetirement(state, it)) }
        require(state.records.map { it.serverId }.distinct().size == state.records.size)
        require(state.records.map { it.normalizedBaseUrl }.distinct().size == state.records.size)
        require(state.records.none { it.serverId.value in state.removedIds })
        state.startupImport?.let {
            require(java.util.UUID.fromString(it.migrationId).toString() == it.migrationId && state.migrationComplete)
            require((it.importedServerId == null) == (it.sourceProof.credentialDigest == null))
            it.importedServerId?.let(ServerId::parse)
        }
        // Bound caller-supplied strings before the serializer constructs its plaintext buffer.
        val fieldCharacters = state.records.sumOf {
            val saved = it.savedServer
            saved.id.value.length.toLong() + saved.friendlyName.length + saved.normalizedBaseUrl.value.length +
                saved.connection.label.length + (saved.connection.token?.length ?: 0) + (saved.colorKey?.length ?: 0)
        } + state.removedIds.sumOf { it.length.toLong() }
        require(fieldCharacters <= MAX_PLAINTEXT_BYTES) { "Server registry fields exceed its storage limit" }
        state.records.forEach { record ->
            require(record.metadataRevision >= 0 && record.credentialRevision >= 0)
            require(record.credentialIncarnationId == null || INCARNATION.matches(record.credentialIncarnationId))
            require(record.savedServer.friendlyName.length <= SavedServer.MAX_FRIENDLY_NAME_LENGTH)
            val active = record.activeConnection
            val saved = record.savedServer.connection
            require(saved.label.isNotBlank() && saved.label.length <= MAX_LABEL_CHARS) {
                "Pairing label must contain 1..$MAX_LABEL_CHARS characters"
            }
            require(originValidator.requireValid(record.normalizedBaseUrl.value) == record.normalizedBaseUrl)
            require(active == null || active === saved)
            require(active == null || originValidator.requireValid(active.origin.value) == record.normalizedBaseUrl)
            require(active != null || (record.credentialIncarnationId == null && saved.token == null))
            require(record.credentialIncarnationId == null || active != null)
        }
    }

    private fun provesRetirement(state: RegistryState, receipt: SavedServerRemovalReceipt): Boolean {
        val row = state.records.firstOrNull { it.serverId.value == receipt.serverId }
        return if (receipt.kind == "remove") receipt.serverId in state.removedIds && row == null
        else row == null && receipt.serverId in state.removedIds || row != null &&
            row.credentialRevision > receipt.credentialRevision
    }

    private fun matches(record: ServerRegistryRecord, witness: ServerConnectionWitness): Boolean =
        record.serverId == witness.serverId && record.credentialRevision == witness.credentialRevision &&
            record.credentialIncarnationId == witness.credentialIncarnationId && record.activeConnection === witness.connection

    private fun semanticallyEqual(a: RegistryState, b: RegistryState): Boolean {
        if (a.registryRevision != b.registryRevision || a.migrationComplete != b.migrationComplete ||
            a.removedIds != b.removedIds || a.removals != b.removals || a.records.size != b.records.size || a.startupImport != b.startupImport) return false
        return a.records.zip(b.records).all { (x, y) ->
            x.serverId == y.serverId && x.savedServer.friendlyName == y.savedServer.friendlyName &&
                x.normalizedBaseUrl == y.normalizedBaseUrl && x.savedServer.connection.label == y.savedServer.connection.label &&
                x.savedServer.connection.token == y.savedServer.connection.token &&
                x.savedServer.colorKey == y.savedServer.colorKey && x.savedServer.monitoringEnabled == y.savedServer.monitoringEnabled &&
                x.savedServer.sortOrder == y.savedServer.sortOrder && x.metadataRevision == y.metadataRevision &&
                x.credentialRevision == y.credentialRevision && x.credentialIncarnationId == y.credentialIncarnationId &&
                (x.activeConnection == null) == (y.activeConnection == null)
        }
    }

    private fun isExactUnmodifiedImport(state: RegistryState, legacy: CommittedConnectionSnapshot?): Boolean {
        val snapshot = legacy ?: return false
        val source = snapshot.connection ?: return false
        if (state.registryRevision != 1L || state.records.size != 1) return false
        val imported = state.records.single()
        val connection = imported.activeConnection ?: imported.savedServer.connection
        return imported.metadataRevision == 0L && imported.credentialRevision == 0L &&
            imported.credentialIncarnationId == snapshot.incarnationId &&
            imported.normalizedBaseUrl == source.origin && connection.label == source.label && connection.token == source.token
    }

    private fun RegistryState.capture() = ServerRegistryCapture(registryRevision, records.toList())

    private fun RegistryState.toStored() = StoredRegistry(
        SCHEMA_VERSION, registryRevision, migrationComplete, removedIds,
        records.map { record ->
            val connection = record.savedServer.connection
            StoredRecord(record.serverId.value, record.savedServer.friendlyName, record.normalizedBaseUrl.value,
                connection.label, connection.token, record.activeConnection != null, record.savedServer.colorKey,
                record.savedServer.monitoringEnabled, record.savedServer.sortOrder, record.metadataRevision,
                record.credentialRevision, record.credentialIncarnationId)
        }, startupImport, removals,
    )

    private fun StoredRegistry.toState(marker: Boolean) = RegistryState(
        registryRevision,
        records.map { stored ->
            val id = ServerId.parse(stored.serverId)
            val origin = originValidator.requireValid(stored.normalizedBaseUrl)
            require(stored.pairingLabel.isNotBlank() && stored.pairingLabel.length <= MAX_LABEL_CHARS)
            require(stored.active || stored.token == null)
            val descriptor = Connection(origin, stored.pairingLabel, stored.token)
            val saved = SavedServer(id, stored.friendlyName, descriptor, stored.colorKey, stored.monitoringEnabled, stored.sortOrder)
            ServerRegistryRecord(saved, stored.metadataRevision, stored.credentialRevision, stored.credentialIncarnationId,
                if (stored.active) descriptor else null)
        },
        removedIds, migrationComplete, true, startupImport, removals,
    ).also { require(it.migrationComplete == marker) }

    private fun retainConnectionIdentities(previous: RegistryState, next: RegistryState): RegistryState {
        val oldById = previous.records.associateBy { it.serverId }
        val merged = next.records.map { fresh ->
            val old = oldById[fresh.serverId] ?: return@map fresh
            val oldConnection = old.savedServer.connection
            val newConnection = fresh.savedServer.connection
            val sameCredential = old.credentialRevision == fresh.credentialRevision &&
                old.credentialIncarnationId == fresh.credentialIncarnationId &&
                oldConnection.origin == newConnection.origin && oldConnection.label == newConnection.label &&
                oldConnection.token == newConnection.token &&
                (old.activeConnection == null) == (fresh.activeConnection == null)
            if (!sameCredential) fresh else fresh.copy(
                savedServer = fresh.savedServer.copy(connection = oldConnection),
                activeConnection = old.activeConnection,
            )
        }
        return next.copy(records = merged)
    }

    private fun SharedPreferences.Editor.applyMarker(complete: Boolean): SharedPreferences.Editor =
        putBoolean(MIGRATION_MARKER, complete)

    private data class RegistryState(
        val registryRevision: Long,
        val records: List<ServerRegistryRecord>,
        val removedIds: List<String>,
        val migrationComplete: Boolean,
        val hasRegistry: Boolean,
        val startupImport: RegistryStartupImport? = null,
        val removals: List<SavedServerRemovalReceipt> = emptyList(),
    )

    private data class RawRegistry(val encoded: String?, val markerPresent: Boolean, val marker: Boolean)

    private class CommittedBackend(var state: RegistryState, var raw: RawRegistry) {
        var committedRaw: RawRegistry = raw
        var recovery: RegistryRecoveryException? = null
        val observers = CopyOnWriteArrayList<(ServerRegistryCapture) -> Unit>()
        val credentialRetirements = CopyOnWriteArrayList<(ServerConnectionWitness) -> Unit>()
    }

    private data class ImportOutcome(
        val capture: ServerRegistryCapture,
        val sourceSnapshot: CommittedConnectionSnapshot?,
        val state: RegistryState,
        val notify: Boolean,
    )

    @Serializable private data class StoredEnvelope(val version: Int, val iv: String, val ciphertext: String)
    @Serializable private data class StoredRegistry(
        val schemaVersion: Int, val registryRevision: Long, val migrationComplete: Boolean,
        val removedIds: List<String>, val records: List<StoredRecord>,
        val startupImport: RegistryStartupImport? = null,
        val removals: List<SavedServerRemovalReceipt> = emptyList(),
    )
    @Serializable private data class RegistryStartupImport(
        val migrationId: String, val sourceProof: LegacyMigrationSourceProof,
        val importedServerId: String?, val activated: Boolean = false,
    )
    @Serializable private data class StoredRecord(
        val serverId: String, val friendlyName: String, val normalizedBaseUrl: String, val pairingLabel: String,
        val token: String?, val active: Boolean, val colorKey: String?, val monitoringEnabled: Boolean,
        val sortOrder: Int, val metadataRevision: Long, val credentialRevision: Long,
        val credentialIncarnationId: String?,
    )

    companion object {
        internal const val PREFERENCES = "collie_server_registry"
        internal const val RECORD = "encrypted_registry_v1"
        internal const val MIGRATION_MARKER = "legacy_import_complete_v1"
        private const val VERSION = 1
        private const val SCHEMA_VERSION = 1
        internal const val MAX_SERVERS = 20
        internal const val MAX_TOMBSTONES = 128
        private const val MAX_LABEL_CHARS = 80
        internal const val MAX_ENCRYPTED_PAYLOAD_BYTES = 256 * 1024
        // Reserve the AES-GCM authentication tag inside the spec's 256 KiB encrypted payload.
        internal const val MAX_PLAINTEXT_BYTES = MAX_ENCRYPTED_PAYLOAD_BYTES - 16
        private const val MAX_IV_BYTES = 64
        private const val MAX_IV_BASE64_CHARS = ((MAX_IV_BYTES + 2) / 3) * 4
        private const val MAX_CIPHERTEXT_BASE64_CHARS = ((MAX_ENCRYPTED_PAYLOAD_BYTES + 2) / 3) * 4
        internal const val MAX_ENVELOPE_CHARS = MAX_CIPHERTEXT_BASE64_CHARS + MAX_IV_BASE64_CHARS + 128
        private const val REGISTRY_KEY_ALIAS = "com.lateapex.collie.server_registry.v1"
        private val REGISTRY_ASSOCIATED_DATA = "collie-server-registry-envelope-v1".encodeToByteArray()
        private val INCARNATION = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
        // Identity, not user-defined equals/hashCode on test or storage wrappers. Application
        // preferences are process-scoped singletons; keep the committed fence for that lifetime.
        private val backends = java.util.IdentityHashMap<SharedPreferences, CommittedBackend>()

        /** Simulates a new process in fault tests; production never drops a committed backend. */
        internal fun forgetBackendForTesting(preferences: SharedPreferences) {
            synchronized(backends) { backends.remove(preferences) }
        }
    }
}

class RegistryRecoveryException(message: String, cause: Throwable? = null) : IllegalStateException(message, cause)
