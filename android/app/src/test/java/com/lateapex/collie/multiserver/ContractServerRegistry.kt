package com.lateapex.collie.multiserver

import com.lateapex.collie.data.CommittedConnectionSnapshot
import com.lateapex.collie.data.EncryptedServerRegistryStore
import com.lateapex.collie.data.FieldUpdate
import com.lateapex.collie.data.RegistryMutationResult
import com.lateapex.collie.data.RegistryOrderResult
import com.lateapex.collie.data.ServerConnectionStore
import com.lateapex.collie.data.ServerConnectionWitness
import com.lateapex.collie.data.ServerMetadataPatch
import com.lateapex.collie.data.ServerRegistryCapture
import com.lateapex.collie.data.ServerRegistryRecord
import com.lateapex.collie.data.ServerRegistryStore
import com.lateapex.collie.domain.Connection
import com.lateapex.collie.domain.SavedServer
import com.lateapex.collie.domain.ServerId
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.ExperimentalForInheritanceCoroutinesApi

/** Thread-safe in-memory contract fixture. It is not production persistence. */
class ContractServerRegistry : ServerRegistryStore {
    private val mutationLock = Any()
    private var committed = ServerRegistryCapture(0, emptyList())
    private val observers = CopyOnWriteArrayList<(ServerRegistryCapture) -> Unit>()
    private val credentialTombstones = mutableMapOf<ServerId, Long>()
    private val retiredIds = mutableSetOf<ServerId>()

    override fun capture(): ServerRegistryCapture = synchronized(mutationLock) { committed }

    fun mutationLockForTest(): Any = mutationLock

    override fun observe(observer: (ServerRegistryCapture) -> Unit): AutoCloseable {
        observers += observer
        observer(capture())
        return AutoCloseable { observers -= observer }
    }

    override fun insert(server: SavedServer, credentialIncarnationId: String?): RegistryMutationResult =
        transact { current ->
            val duplicate = current.records.firstOrNull { it.normalizedBaseUrl == server.normalizedBaseUrl }
            if (duplicate != null) return@transact Mutation(RegistryMutationResult.DuplicateOrigin(duplicate.serverId))
            if (current.records.any { it.serverId == server.id } || server.id in retiredIds) {
                return@transact Mutation(RegistryMutationResult.Conflict(current.find(server.id)))
            }
            val record = ServerRegistryRecord(server, 0, 0, credentialIncarnationId)
            Mutation(committed(current.copy(records = current.records + record)), changed = true)
        }

    override fun insertAtRevision(expectedRegistryRevision: Long, server: SavedServer, credentialIncarnationId: String): RegistryMutationResult {
        val result = synchronized(mutationLock) {
            val current = committed
            if (current.registryRevision != expectedRegistryRevision) {
                return RegistryMutationResult.Conflict(current.find(server.id))
            }
            val duplicate = current.records.firstOrNull { it.normalizedBaseUrl == server.normalizedBaseUrl }
            if (duplicate != null) return RegistryMutationResult.DuplicateOrigin(duplicate.serverId)
            if (current.records.any { it.serverId == server.id } || server.id in retiredIds) {
                return RegistryMutationResult.Conflict(current.find(server.id))
            }
            require(current.records.size < EncryptedServerRegistryStore.MAX_SERVERS)
            require(server.sortOrder == current.records.size)
            val record = ServerRegistryRecord(server, 0, 0, credentialIncarnationId)
            val ordered = current.records.sortedWith(compareBy<ServerRegistryRecord> { it.savedServer.sortOrder }.thenBy { it.serverId.value })
                .mapIndexed { index, row -> if (row.savedServer.sortOrder == index) row else row.copy(
                    savedServer = row.savedServer.copy(sortOrder = index), metadataRevision = Math.addExact(row.metadataRevision, 1),
                ) }
            committed = ServerRegistryCapture(Math.addExact(current.registryRevision, 1L), ordered + record)
            RegistryMutationResult.Committed(committed)
        }
        if (result is RegistryMutationResult.Committed) observers.forEach { observer -> runCatching { observer(capture()) } }
        return result
    }

    override fun updateMetadata(
        serverId: ServerId,
        expectedMetadataRevision: Long?,
        patch: ServerMetadataPatch,
    ): RegistryMutationResult = transact { current ->
        val old = current.find(serverId) ?: return@transact Mutation(RegistryMutationResult.Conflict(null))
        if (expectedMetadataRevision != null && expectedMetadataRevision != old.metadataRevision) {
            return@transact Mutation(RegistryMutationResult.Conflict(old))
        }
        val updatedServer = old.savedServer.copy(
            friendlyName = patch.friendlyName.apply(old.savedServer.friendlyName),
            colorKey = patch.colorKey.apply(old.savedServer.colorKey),
            monitoringEnabled = patch.monitoringEnabled.apply(old.savedServer.monitoringEnabled),
            sortOrder = patch.sortOrder.apply(old.savedServer.sortOrder),
        )
        if (updatedServer == old.savedServer) return@transact Mutation(RegistryMutationResult.Committed(current))
        val updated = old.copy(savedServer = updatedServer, metadataRevision = old.metadataRevision + 1)
        Mutation(committed(current.copy(records = current.records.replace(old, updated))), changed = true)
    }

    override fun reorder(expectedRegistryRevision: Long, orderedServerIds: List<ServerId>): RegistryOrderResult {
        val next = synchronized(mutationLock) {
            val current = committed
            if (current.registryRevision != expectedRegistryRevision ||
                orderedServerIds.size != current.records.size ||
                orderedServerIds.distinct().size != orderedServerIds.size ||
                orderedServerIds.toSet() != current.records.map { it.serverId }.toSet()) {
                return RegistryOrderResult.Conflict(current)
            }
            val byId = current.records.associateBy { it.serverId }
            val records = orderedServerIds.mapIndexed { index, id ->
                val record = requireNotNull(byId[id])
                if (record.savedServer.sortOrder == index) record else record.copy(
                    savedServer = record.savedServer.copy(sortOrder = index),
                    metadataRevision = Math.addExact(record.metadataRevision, 1),
                )
            }
            if (records == current.records) return RegistryOrderResult.Committed(current)
            committed = ServerRegistryCapture(Math.addExact(current.registryRevision, 1), records)
            committed
        }
        observers.forEach { observer -> runCatching { observer(capture()) } }
        return RegistryOrderResult.Committed(next)
    }

    override fun replaceCredential(
        expected: ServerConnectionWitness,
        replacement: Connection?,
    ): RegistryMutationResult = transact { current ->
        val old = current.find(expected.serverId)
        if (!old.matches(expected)) return@transact Mutation(RegistryMutationResult.Conflict(old))
        val previous = old!!
        require(replacement == null || replacement.origin == previous.normalizedBaseUrl) { "Credential replacement cannot change server origin" }
        val descriptor = replacement ?: Connection(previous.normalizedBaseUrl, previous.savedServer.connection.label, token = null)
        val updated = previous.copy(
            savedServer = previous.savedServer.copy(connection = descriptor),
            credentialRevision = Math.addExact(previous.credentialRevision, 1),
            credentialIncarnationId = if (replacement == null) null else if (replacement === previous.connection)
                previous.credentialIncarnationId ?: ServerRegistryStore.newCredentialIncarnationId()
                else ServerRegistryStore.newCredentialIncarnationId(),
            activeConnection = replacement,
        )
        Mutation(committed(current.copy(records = current.records.replace(old, updated))), changed = true)
    }

    override fun remove(expected: ServerConnectionWitness): RegistryMutationResult = transact { current ->
        val old = current.find(expected.serverId)
        if (!old.matches(expected)) return@transact Mutation(RegistryMutationResult.Conflict(old))
        credentialTombstones[old!!.serverId] = Math.addExact(old.credentialRevision, 1)
        retiredIds += old.serverId
        Mutation(committed(current.copy(records = current.records - old)), changed = true)
    }

    fun projection(serverId: ServerId): ServerConnectionStore = Projection(serverId)

    private fun transact(block: (ServerRegistryCapture) -> Mutation): RegistryMutationResult {
        val mutation = synchronized(mutationLock) {
            val next = block(committed)
            if (next.changed) committed = next.resultCapture()
            next
        }
        if (mutation.changed) observers.forEach { observer -> runCatching { observer(capture()) } }
        return mutation.result
    }

    private fun committed(capture: ServerRegistryCapture): RegistryMutationResult.Committed =
        RegistryMutationResult.Committed(capture.copy(registryRevision = Math.addExact(capture.registryRevision, 1)))

    private data class Mutation(
        val result: RegistryMutationResult,
        val changed: Boolean = false,
    ) {
        fun resultCapture(): ServerRegistryCapture = (result as RegistryMutationResult.Committed).capture
    }

    private inner class Projection(override val serverId: ServerId) : ServerConnectionStore {
        override val normalizedBaseUrl = requireNotNull(currentRecord()).normalizedBaseUrl
        private var cachedServerWitness: ServerConnectionWitness? = null
        private var cachedCommittedWitness: CommittedConnectionSnapshot? = null
        private val flow = MutableStateFlow(captureServerCommitted())
        private val publication = this@ContractServerRegistry.observe {
            flow.value = captureServerCommitted()
        }

        @OptIn(ExperimentalForInheritanceCoroutinesApi::class)
        override val connection: StateFlow<Connection?> = object : StateFlow<Connection?> {
            override val value: Connection? get() = captureServerCommitted().connection
            override val replayCache: List<Connection?> get() = listOf(value)

            @OptIn(InternalCoroutinesApi::class)
            override suspend fun collect(collector: FlowCollector<Connection?>): Nothing {
                var seenRevision = -1L
                var initialized = false
                var emitted: Connection? = null
                return flow.collect(object : FlowCollector<ServerConnectionWitness> {
                    override suspend fun emit(value: ServerConnectionWitness) {
                        val latest = captureServerCommitted()
                        if (latest.credentialRevision > seenRevision) {
                            seenRevision = latest.credentialRevision
                            if (!initialized || emitted !== latest.connection) {
                                initialized = true
                                emitted = latest.connection
                                collector.emit(latest.connection)
                            }
                        }
                    }
                })
            }
        }

        override fun captureServerCommitted(): ServerConnectionWitness = synchronized(mutationLock) {
            val actual = currentRecord()?.let(::witness) ?: ServerConnectionWitness(
                serverId = serverId,
                credentialRevision = credentialTombstones[serverId] ?: 0,
                credentialIncarnationId = null,
                connection = null,
            )
            cachedServerWitness?.takeIf { it == actual } ?: actual.also { cachedServerWitness = it }
        }

        override fun observeServerCommitted(observer: (ServerConnectionWitness) -> Unit): AutoCloseable =
            this@ContractServerRegistry.observe {
                observer(captureServerCommitted())
            }

        override fun compareAndSetServer(expected: ServerConnectionWitness, replacement: Connection?): Boolean {
            if (expected.serverId != serverId) return false
            val result = replaceCredential(expected, replacement)
            return result is RegistryMutationResult.Committed
        }

        override fun captureCommitted(): CommittedConnectionSnapshot = synchronized(mutationLock) {
            val expected = captureServerCommitted()
            val actual = CommittedConnectionSnapshot(
                expected.credentialRevision,
                expected.credentialIncarnationId,
                expected.connection,
            )
            cachedCommittedWitness?.takeIf { it == actual } ?: actual.also { cachedCommittedWitness = it }
        }

        override fun compareAndSet(
            expected: CommittedConnectionSnapshot,
            replacement: Connection?,
        ): Boolean = compareAndSetServer(
            ServerConnectionWitness(serverId, expected.revision, expected.incarnationId, expected.connection),
            replacement,
        )

        override fun observeCommitted(observer: (CommittedConnectionSnapshot) -> Unit): AutoCloseable =
            observeServerCommitted {
                observer(captureCommitted())
            }

        private fun currentRecord() = find(serverId)
    }

    private fun <T> FieldUpdate<T>.apply(current: T): T = when (this) {
        FieldUpdate.Keep -> current
        is FieldUpdate.Set -> value
    }

    private fun List<ServerRegistryRecord>.replace(old: ServerRegistryRecord, replacement: ServerRegistryRecord) =
        map { if (it.serverId == old.serverId) replacement else it }

    private fun ServerRegistryRecord?.matches(expected: ServerConnectionWitness): Boolean =
        this != null && serverId == expected.serverId &&
            credentialRevision == expected.credentialRevision &&
            credentialIncarnationId == expected.credentialIncarnationId &&
            connection === expected.connection

    private fun witness(record: ServerRegistryRecord) = ServerConnectionWitness(
        serverId = record.serverId,
        credentialRevision = record.credentialRevision,
        credentialIncarnationId = record.credentialIncarnationId,
        connection = record.connection,
    )
}
