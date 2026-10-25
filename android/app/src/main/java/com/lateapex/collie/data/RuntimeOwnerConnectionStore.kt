package com.lateapex.collie.data

import com.lateapex.collie.domain.Connection
import kotlinx.coroutines.ExperimentalForInheritanceCoroutinesApi
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.StateFlow
import java.util.concurrent.atomic.AtomicBoolean

/** A runtime may retire its captured credential, but can never adopt its successor. */
internal class RuntimeOwnerConnectionStore(
    private val source: ServerConnectionStore,
    private val original: ServerConnectionWitness,
) : ServerConnectionStore {
    private val retired = AtomicBoolean(false)
    override val serverId = original.serverId
    override val normalizedBaseUrl = source.normalizedBaseUrl

    init {
        require(original.connection != null && original.credentialIncarnationId != null)
        require(source.serverId == original.serverId)
    }

    override fun captureServerCommitted(): ServerConnectionWitness {
        val actual = source.captureServerCommitted()
        if (actual.serverId != original.serverId || actual.connection !== original.connection ||
            actual.credentialIncarnationId != original.credentialIncarnationId) retired.set(true)
        return if (!retired.get()) original else ServerConnectionWitness(
            serverId, actual.credentialRevision, null, null,
        )
    }

    override fun captureCommitted(): CommittedConnectionSnapshot = captureServerCommitted().asSnapshot()

    @OptIn(ExperimentalForInheritanceCoroutinesApi::class)
    override val connection: StateFlow<Connection?> = object : StateFlow<Connection?> {
        override val value: Connection? get() = captureServerCommitted().connection
        override val replayCache: List<Connection?> get() = listOf(value)
        @OptIn(InternalCoroutinesApi::class)
        override suspend fun collect(collector: FlowCollector<Connection?>): Nothing =
            source.connection.collect(object : FlowCollector<Connection?> {
                override suspend fun emit(value: Connection?) { collector.emit(this@RuntimeOwnerConnectionStore.connection.value) }
            })
    }

    override fun observeServerCommitted(observer: (ServerConnectionWitness) -> Unit): AutoCloseable =
        source.observeServerCommitted { observer(captureServerCommitted()) }

    override fun observeCommitted(observer: (CommittedConnectionSnapshot) -> Unit): AutoCloseable =
        source.observeServerCommitted { observer(captureCommitted()) }

    override fun compareAndSetServer(expected: ServerConnectionWitness, replacement: Connection?): Boolean {
        if (retired.get() || expected.serverId != serverId || expected.connection !== original.connection ||
            expected.credentialIncarnationId != original.credentialIncarnationId ||
            expected.credentialRevision != original.credentialRevision || captureServerCommitted().connection !== original.connection) return false
        return source.compareAndSetServer(original, replacement)
    }

    override fun compareAndSet(expected: CommittedConnectionSnapshot, replacement: Connection?): Boolean =
        compareAndSetServer(ServerConnectionWitness(serverId, expected.revision, expected.incarnationId, expected.connection), replacement)

    private fun ServerConnectionWitness.asSnapshot() = CommittedConnectionSnapshot(credentialRevision, credentialIncarnationId, connection)
}
