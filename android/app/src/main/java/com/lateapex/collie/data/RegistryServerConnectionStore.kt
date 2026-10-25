package com.lateapex.collie.data

import com.lateapex.collie.domain.CollieOrigin
import com.lateapex.collie.domain.Connection
import com.lateapex.collie.domain.ServerId
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.ExperimentalForInheritanceCoroutinesApi
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * The existing repository-facing connection API, bound permanently to one registry record.
 * Reads always resolve the committed registry. Registry observations only request a later,
 * coalesced notification and can never become credential authority themselves.
 */
class RegistryServerConnectionStore(
    private val registry: ServerRegistryStore,
    override val serverId: ServerId,
) : ServerConnectionStore, AutoCloseable {
    private val stateLock = Any()
    private val observers = CopyOnWriteArrayList<ObserverSlot>()
    private val publicationScheduled = AtomicBoolean(false)
    override val normalizedBaseUrl: CollieOrigin
    private var lastRegistryRevision = -1L
    private var retired = false
    private lateinit var cachedServerWitness: ServerConnectionWitness
    private lateinit var cachedCommittedWitness: CommittedConnectionSnapshot
    private lateinit var notifications: MutableStateFlow<ServerConnectionWitness>
    private var registryObservation: AutoCloseable? = null
    @Volatile private var initialized = false
    @Volatile private var closed = false

    /** Deterministic seam for proving committed reads do not wait on notification delivery. */
    @Volatile internal var beforePublicationForTesting: () -> Unit = {}

    init {
        val initial = registry.capture()
        val record = requireNotNull(initial.find(serverId)) {
            "Cannot project a server that is absent from the registry"
        }
        normalizedBaseUrl = record.normalizedBaseUrl
        lastRegistryRevision = initial.registryRevision
        cachedServerWitness = record.asWitness()
        cachedCommittedWitness = cachedServerWitness.asCommittedSnapshot()
        notifications = MutableStateFlow(cachedServerWitness)

        // Subscribe first, then reconcile. This closes the gap between the constructor's initial
        // capture and observer registration without treating callback payloads as authority.
        registryObservation = registry.observe { if (initialized) schedulePublication() }
        try {
            refreshCommittedWitness()
        } catch (failure: Throwable) {
            close()
            throw failure
        }
        initialized = true
    }

    @OptIn(ExperimentalForInheritanceCoroutinesApi::class)
    override val connection: StateFlow<Connection?> = object : StateFlow<Connection?> {
        override val value: Connection? get() = captureCommitted().connection
        override val replayCache: List<Connection?> get() = listOf(value)

        @OptIn(InternalCoroutinesApi::class)
        override suspend fun collect(collector: FlowCollector<Connection?>): Nothing {
            val initial = captureServerCommitted()
            var seenRevision = initial.credentialRevision
            var emitted: Connection? = initial.connection
            collector.emit(initial.connection)
            return notifications.collect(object : FlowCollector<ServerConnectionWitness> {
                override suspend fun emit(value: ServerConnectionWitness) {
                    // A buffered registry event can be older than a committed read, or a prior
                    // callback can re-enter and commit another owner. Re-read the owner now.
                    val latest = captureServerCommitted()
                    if (latest.credentialRevision > seenRevision) {
                        seenRevision = latest.credentialRevision
                        if (emitted !== latest.connection) {
                            emitted = latest.connection
                            collector.emit(latest.connection)
                        }
                    }
                }
            })
        }
    }

    override fun captureServerCommitted(): ServerConnectionWitness = refreshCommittedWitness()

    override fun captureCommitted(): CommittedConnectionSnapshot {
        captureServerCommitted()
        // A concurrent refresh may have advanced the owner after the capture above. Return the
        // matching committed cache as it stands now; never let an older caller overwrite it.
        return synchronized(stateLock) { cachedCommittedWitness }
    }

    override fun observeServerCommitted(observer: (ServerConnectionWitness) -> Unit): AutoCloseable {
        val slot = ObserverSlot(observer)
        val registered = synchronized(stateLock) {
            if (closed) false else observers.add(slot)
        }
        if (!registered) return AutoCloseable { }
        schedulePublication()
        return AutoCloseable { observers -= slot }
    }

    override fun observeCommitted(observer: (CommittedConnectionSnapshot) -> Unit): AutoCloseable =
        observeServerCommitted { observer(snapshotFor(it)) }

    override fun compareAndSetServer(
        expected: ServerConnectionWitness,
        replacement: Connection?,
    ): Boolean {
        if (expected.serverId != serverId) return false
        require(replacement == null || replacement.origin == normalizedBaseUrl) {
            "A server-bound projection cannot change its normalized origin"
        }
        synchronized(stateLock) {
            if (retired) return false
        }
        return registry.replaceCredential(expected, replacement) is RegistryMutationResult.Committed
    }

    override fun compareAndSet(
        expected: CommittedConnectionSnapshot,
        replacement: Connection?,
    ): Boolean {
        if (expected.revision < 0) return false
        val witness = runCatching {
            ServerConnectionWitness(serverId, expected.revision, expected.incarnationId, expected.connection)
        }.getOrNull() ?: return false
        return compareAndSetServer(witness, replacement)
    }

    override fun close() {
        synchronized(stateLock) {
            if (closed) return
            closed = true
        }
        registryObservation?.close()
        registryObservation = null
        observers.clear()
    }

    internal val observerCountForTesting: Int get() = observers.size

    /** Join the queued projection-delivery frontier off Main. Recipients may require Main ACKs. */
    internal fun awaitPublicationForTesting() {
        ProjectionPublisher.executor.submit {}.get(10, java.util.concurrent.TimeUnit.SECONDS)
    }

    /** Ignore callback order and payloads; only the latest committed registry capture is read. */
    private fun schedulePublication() {
        if (closed || !publicationScheduled.compareAndSet(false, true)) return
        ProjectionPublisher.executor.execute {
            // Release before capture/callbacks. A concurrent or reentrant commit then queues one
            // later drain on the same executor instead of being lost or delivered concurrently.
            publicationScheduled.set(false)
            if (closed) return@execute
            runCatching(beforePublicationForTesting)
            val published = captureServerCommitted()
            notifications.value = published
            for (slot in observers) {
                if (closed) break
                if (!captureServerCommitted().matches(published)) {
                    schedulePublication()
                    break
                }
                if (slot.lastDelivered?.matches(published) == true) continue
                slot.lastDelivered = published
                runCatching { slot.callback(published) }
                // A reentrant observer may commit while this delivery is in progress. Stop this
                // batch and let the queued serialized drain publish the new committed witness.
                if (!captureServerCommitted().matches(published)) {
                    schedulePublication()
                    break
                }
            }
        }
    }

    private fun refreshCommittedWitness(): ServerConnectionWitness {
        val capture = registry.capture()
        synchronized(stateLock) {
            if (capture.registryRevision < lastRegistryRevision || retired) return cachedServerWitness
            lastRegistryRevision = capture.registryRevision
            val record = capture.find(serverId)
            if (record == null) {
                retired = true
                cachedServerWitness = ServerConnectionWitness(
                    serverId = serverId,
                    credentialRevision = Math.addExact(cachedServerWitness.credentialRevision, 1L),
                    credentialIncarnationId = null,
                    connection = null,
                )
                cachedCommittedWitness = cachedServerWitness.asCommittedSnapshot()
                return cachedServerWitness
            }

            val actual = record.asWitness()
            if (!cachedServerWitness.matches(actual)) {
                cachedServerWitness = actual
                cachedCommittedWitness = actual.asCommittedSnapshot()
            }
            return cachedServerWitness
        }
    }

    private fun snapshotFor(witness: ServerConnectionWitness): CommittedConnectionSnapshot = synchronized(stateLock) {
        if (cachedServerWitness.matches(witness)) cachedCommittedWitness
        else witness.asCommittedSnapshot()
    }

    private fun ServerRegistryRecord.asWitness() = ServerConnectionWitness(
        serverId = serverId,
        credentialRevision = credentialRevision,
        credentialIncarnationId = credentialIncarnationId,
        connection = activeConnection,
    )

    private fun ServerConnectionWitness.asCommittedSnapshot() = CommittedConnectionSnapshot(
        revision = credentialRevision,
        incarnationId = credentialIncarnationId,
        connection = connection,
    )

    private fun ServerConnectionWitness.matches(other: ServerConnectionWitness): Boolean =
        serverId == other.serverId && credentialRevision == other.credentialRevision &&
            credentialIncarnationId == other.credentialIncarnationId && connection === other.connection

    private fun CommittedConnectionSnapshot.matches(witness: ServerConnectionWitness): Boolean =
        revision == witness.credentialRevision && incarnationId == witness.credentialIncarnationId &&
            connection === witness.connection

    private class ObserverSlot(val callback: (ServerConnectionWitness) -> Unit) {
        @Volatile var lastDelivered: ServerConnectionWitness? = null
    }

    private object ProjectionPublisher {
        val executor = Executors.newSingleThreadExecutor { task ->
            Thread(task, "collie-server-connection-publisher").apply { isDaemon = true }
        }
    }
}
