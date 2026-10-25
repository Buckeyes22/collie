package com.lateapex.collie.ui

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.lateapex.collie.data.CipherEnvelope
import com.lateapex.collie.data.CollieRepository
import com.lateapex.collie.data.CredentialRetirementFailure
import com.lateapex.collie.data.EncryptedServerRegistryStore
import com.lateapex.collie.data.OwnerAdmissionCoordinator
import com.lateapex.collie.data.RegistryServerConnectionStore
import com.lateapex.collie.data.SecretCipher
import com.lateapex.collie.data.ServerConnectionWitness
import com.lateapex.collie.data.ServerRegistryRecord
import com.lateapex.collie.data.ServerRegistryStore
import com.lateapex.collie.data.ScopedReadContext
import com.lateapex.collie.domain.CollieOrigin
import com.lateapex.collie.domain.Connection
import com.lateapex.collie.domain.DashboardSelection
import com.lateapex.collie.domain.SavedServer
import com.lateapex.collie.domain.Scope
import com.lateapex.collie.domain.ServerId
import com.lateapex.collie.multiserver.MultiEndpointHttpsFixture
import com.lateapex.collie.network.CollieApiClient
import com.lateapex.collie.network.OriginValidator
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import com.lateapex.collie.network.ApiResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class ServerDestinationResolverTest {
    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun bundleResolvesTwoOwnersWithTheSameInnerPaneAddressThroughRealRepositories() {
        MultiEndpointHttpsFixture().use { fixture ->
            val registry = registry()
            val (endpointA, endpointB) = fixture.endpoints
            val recordA = insert(registry, endpointA)
            val recordB = insert(registry, endpointB)
            val factory = RealLaneFactory(registry, fixture)
            val resolver = ServerDestinationResolver(registry, factory)
            val target = NavigationTarget(
                NavigationTargetKind.PANE,
                Scope(host = "peer", session = "same-session"),
                subjectId = "workspace:same-pane",
            )

            val resolvedA = resolver.resolve(ServerNavigationEnvelope(recordA.serverId, target).toBundle())
                as ServerDestinationResolution.Resolved
            val resolvedB = resolver.resolve(ServerNavigationEnvelope(recordB.serverId, target).toBundle())
                as ServerDestinationResolution.Resolved
            try {
                assertEquals(recordA.serverId, resolvedA.context.committedServerId)
                assertEquals(recordB.serverId, resolvedB.context.committedServerId)
                assertSame(recordA.activeConnection, resolvedA.context.connection)
                assertSame(recordB.activeConnection, resolvedB.context.connection)
                assertEquals("workspace:same-pane", resolvedA.context.key.subjectIdentity)
                assertEquals("workspace:same-pane", resolvedB.context.key.subjectIdentity)
                assertTrue(resolvedA.lane.repository.isCurrent(resolvedA.context))
                assertTrue(resolvedB.lane.repository.isCurrent(resolvedB.context))
                assertNotSame(resolvedA.context.laneId, resolvedB.context.laneId)

                endpointA.success(endpointA.snapshotResponse())
                endpointB.success(endpointB.snapshotResponse())
                val responseA = runBlocking {
                    resolvedA.lane.repository.snapshot(target.scope, resolvedA.context)
                }
                val responseB = runBlocking {
                    resolvedB.lane.repository.snapshot(target.scope, resolvedB.context)
                }
                assertEquals(endpointA.identity.marker, (responseA as ApiResult.Success).value.bridge)
                assertEquals(endpointB.identity.marker, (responseB as ApiResult.Success).value.bridge)
                assertEquals("Bearer ${endpointA.identity.token}", endpointA.takeRequest()!!.headers["Authorization"])
                assertEquals("Bearer ${endpointB.identity.token}", endpointB.takeRequest()!!.headers["Authorization"])
            } finally {
                factory.dispose(resolvedA.lane)
                factory.dispose(resolvedB.lane)
            }
        }
    }

    @Test
    fun simultaneousRestoresForOneOwnerAllocateSeparateCurrentLaneActors() {
        MultiEndpointHttpsFixture().use { fixture ->
            val registry = registry()
            val record = insert(registry, fixture.endpoints.first())
            val factory = RealLaneFactory(registry, fixture)
            val resolver = ServerDestinationResolver(registry, factory)
            val envelope = ServerNavigationEnvelope(
                record.serverId,
                NavigationTarget(NavigationTargetKind.PANE, Scope("peer", "session"), subjectId = "pane:same"),
            )

            val first = resolver.resolve(envelope.toBundle()) as ServerDestinationResolution.Resolved
            val second = resolver.resolve(envelope.toBundle()) as ServerDestinationResolution.Resolved
            try {
                assertNotSame(first.lane.repository, second.lane.repository)
                assertNotSame(first.context.laneId, second.context.laneId)
                assertTrue(first.lane.repository.isCurrent(first.context))
                assertTrue(second.lane.repository.isCurrent(second.context))
                assertEquals(first.context.key.subjectIdentity, second.context.key.subjectIdentity)
                assertEquals(first.context.key.connectionGeneration, second.context.key.connectionGeneration)
                assertTrue(factory.dispose(first.lane) is LaneCleanupResult.Complete)
                assertFalse(first.lane.repository.isCurrent(first.context))
                assertTrue(second.lane.repository.isCurrent(second.context))
            } finally {
                factory.dispose(first.lane)
                factory.dispose(second.lane)
            }
        }
    }

    @Test
    fun unknownClearedMissingIncarnationAndReplacedRecoveryOwnersRefuseWithoutFallback() {
        MultiEndpointHttpsFixture().use { fixture ->
            val registry = registry()
            val endpoint = fixture.endpoints.first()
            val record = insert(registry, endpoint)
            val factory = RealLaneFactory(registry, fixture)
            val resolver = ServerDestinationResolver(registry, factory)
            val target = NavigationTarget(NavigationTargetKind.PANE, subjectId = "pane:one")

            val unknown = resolver.resolve(ServerNavigationEnvelope(ServerId.random(), target).toBundle())
                as ServerDestinationResolution.Refused
            assertEquals(ServerDestinationRefusal.UnknownOrRemovedServer, unknown.reason)

            val recovery = ServerNavigationEnvelope(record.serverId, target, record.credentialIncarnationId,
                NavigationRestoreMode.RECOVERY)
            val missingIncarnation = insert(registry, fixture.endpoints[1], incarnation = null)
            val missing = resolver.resolve(ServerNavigationEnvelope(missingIncarnation.serverId, target).toBundle())
                as ServerDestinationResolution.Refused
            assertEquals(ServerDestinationRefusal.MissingCredentialIncarnation, missing.reason)

            val replacement = Connection(record.activeConnection!!.origin, "phone", "replacement-token")
            registry.replaceCredential(witness(record), replacement)
            val replaced = resolver.resolve(recovery.toBundle()) as ServerDestinationResolution.Refused
            assertEquals(ServerDestinationRefusal.CredentialReplaced, replaced.reason)

            val afterReplacement = requireNotNull(registry.find(record.serverId))
            registry.replaceCredential(witness(afterReplacement), null)
            val cleared = resolver.resolve(ServerNavigationEnvelope(record.serverId, target).toBundle())
                as ServerDestinationResolution.Refused
            assertEquals(ServerDestinationRefusal.CredentialUnavailable, cleared.reason)
            assertTrue(factory.opened.isEmpty())
        }
    }

    @Test
    fun removalDuringLaneConstructionDisposesTheExactFreshLaneAndCannotResolveSuccessor() {
        MultiEndpointHttpsFixture().use { fixture ->
            val registry = registry()
            val record = insert(registry, fixture.endpoints.first())
            val factory = RealLaneFactory(registry, fixture)
            factory.afterOpen = { _ ->
                val witness = witness(record)
                assertTrue(registry.remove(witness) !is com.lateapex.collie.data.RegistryMutationResult.Conflict)
            }
            val resolver = ServerDestinationResolver(registry, factory)
            val result = resolver.resolve(
                ServerNavigationEnvelope(record.serverId,
                    NavigationTarget(NavigationTargetKind.PANE, subjectId = "pane:removed")).toBundle(),
            ) as ServerDestinationResolution.Refused

            assertEquals(ServerDestinationRefusal.CredentialChangedDuringResolution, result.reason)
            assertEquals(LaneCleanupResult.Complete, result.cleanup)
            assertEquals(1, factory.opened.size)
            assertEquals(1, factory.completedDisposals.size)
            assertTrue(factory.opened.single().repository.disposalComplete)
            assertTrue(factory.opened.single().repository.isDisposed)
        }
    }

    @Test
    fun siblingPairingDenialClearsTheCommittedCredentialBeforeTheNewLaneCanCaptureAnActor() {
        MultiEndpointHttpsFixture().use { fixture ->
            val registry = registry()
            val endpoint = fixture.endpoints.first()
            val record = insert(registry, endpoint)
            val factory = RealLaneFactory(registry, fixture)
            factory.afterOpen = { lane -> factory.denyOwnerFromSibling(lane, endpoint) }
            val resolver = ServerDestinationResolver(registry, factory)

            val result = resolver.resolve(
                ServerNavigationEnvelope(record.serverId,
                    NavigationTarget(NavigationTargetKind.PANE, subjectId = "pane:denied")).toBundle(),
            ) as ServerDestinationResolution.Refused

            assertEquals(ServerDestinationRefusal.CredentialChangedDuringResolution, result.reason)
            assertEquals(LaneCleanupResult.Complete, result.cleanup)
            assertEquals(1, factory.opened.size)
            // Both the denied sibling and the newly refused lane complete their original cleanup.
            assertEquals(2, factory.completedDisposals.size)
            assertTrue(factory.completedDisposals.all { it.repository.disposalComplete })
            assertNull(registry.find(record.serverId)!!.activeConnection)
        }
    }

    @Test
    fun failedPairingRetirementPersistenceLeavesTheExactCredentialButClosesSharedAdmission() {
        MultiEndpointHttpsFixture().use { fixture ->
            val cipher = FixtureCipher()
            val registry = registry(cipher)
            val endpoint = fixture.endpoints.first()
            val record = insert(registry, endpoint)
            val factory = RealLaneFactory(registry, fixture)
            factory.afterOpen = { lane ->
                cipher.failEncryption = true
                try {
                    factory.denyOwnerFromSibling(lane, endpoint, expectPersistenceFailure = true)
                } finally {
                    cipher.failEncryption = false
                }
                val committed = requireNotNull(registry.find(record.serverId))
                assertSame(record.activeConnection, committed.activeConnection)
                assertEquals(record.credentialIncarnationId, committed.credentialIncarnationId)
                assertEquals(record.credentialRevision, committed.credentialRevision)
            }
            val resolver = ServerDestinationResolver(registry, factory)

            val result = resolver.resolve(
                ServerNavigationEnvelope(record.serverId,
                    NavigationTarget(NavigationTargetKind.PANE, subjectId = "pane:denied-persistence")).toBundle(),
            ) as ServerDestinationResolution.Refused

            assertEquals(ServerDestinationRefusal.AdmissionRefused, result.reason)
            assertEquals(LaneCleanupResult.Complete, result.cleanup)
            assertEquals(1, factory.opened.size)
            // Both the denied sibling and the newly refused lane complete their original cleanup.
            assertEquals(2, factory.completedDisposals.size)
            assertTrue(factory.completedDisposals.all { it.repository.disposalComplete })
            assertSame(record.activeConnection, registry.find(record.serverId)!!.activeConnection)
            assertEquals(1, endpoint.server.requestCount)
        }
    }

    @Test
    fun incompleteRefusalCleanupRetainsTheLaneAndProjectionUntilRetryCompletes() {
        MultiEndpointHttpsFixture().use { fixture ->
            val registry = registry()
            val record = insert(registry, fixture.endpoints.first())
            val factory = RealLaneFactory(registry, fixture)
            factory.afterOpen = { lane ->
                factory.installFailingDisposalListener(lane)
                assertTrue(registry.remove(witness(record)) !is com.lateapex.collie.data.RegistryMutationResult.Conflict)
            }
            val resolver = ServerDestinationResolver(registry, factory)

            val result = resolver.resolve(
                ServerNavigationEnvelope(record.serverId,
                    NavigationTarget(NavigationTargetKind.PANE, subjectId = "pane:cleanup")).toBundle(),
            ) as ServerDestinationResolution.Refused
            val lane = factory.opened.single()

            assertEquals(ServerDestinationRefusal.CredentialChangedDuringResolution, result.reason)
            assertEquals(LaneCleanupResult.Pending, result.cleanup)
            assertEquals(listOf(lane), factory.pendingDisposals)
            assertTrue(lane.repository.isDisposed)
            assertFalse(lane.repository.disposalComplete)
            assertFalse(result.toString().contains("private cleanup detail"))

            factory.retryPendingDisposals()
            assertTrue(lane.repository.disposalComplete)
            assertTrue(factory.pendingDisposals.isEmpty())
            assertEquals(listOf(lane), factory.completedDisposals)
        }
    }

    @Test
    fun structuralBackStateStaysInertWhileResolvedLaneUsesExplicitNullSubject() {
        MultiEndpointHttpsFixture().use { fixture ->
            val registry = registry()
            val record = insert(registry, fixture.endpoints.first())
            val factory = RealLaneFactory(registry, fixture)
            val resolver = ServerDestinationResolver(registry, factory)
            val back = DashboardReturn(DashboardSelection.OneServer(record.serverId), position = 12)
            val bundle = ServerNavigationEnvelope(
                record.serverId,
                NavigationTarget(NavigationTargetKind.SERVER_HOME, Scope("host", "session"), subjectId = null),
                dashboardReturn = back,
            ).toBundle()

            val resolved = resolver.resolve(bundle) as ServerDestinationResolution.Resolved
            try {
                assertEquals(back, resolved.destination.dashboardReturn)
                assertEquals("host", resolved.context.requestScope.host)
                assertNull(resolved.context.key.subjectIdentity)
                assertFalse(resolved.destination.grantsAuthority)
                assertTrue(resolved.lane.repository.isCurrent(resolved.context))
            } finally {
                factory.dispose(resolved.lane)
            }
        }
    }

    private fun registry(cipher: FixtureCipher = FixtureCipher()): ServerRegistryStore {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val preferences = context.getSharedPreferences("destination-${UUID.randomUUID()}", Context.MODE_PRIVATE)
        return EncryptedServerRegistryStore(context, cipher, json, OriginValidator(), preferences)
    }

    private fun insert(
        registry: ServerRegistryStore,
        endpoint: MultiEndpointHttpsFixture.Endpoint,
        incarnation: String? = UUID.randomUUID().toString(),
    ): ServerRegistryRecord {
        val server = SavedServer(
            ServerId.random(),
            "${endpoint.identity.marker} server",
            Connection(CollieOrigin(endpoint.baseUrl), "phone", endpoint.identity.token),
        )
        assertTrue(registry.insert(server, incarnation) is com.lateapex.collie.data.RegistryMutationResult.Committed)
        return requireNotNull(registry.find(server.id))
    }

    private fun witness(record: ServerRegistryRecord) = ServerConnectionWitness(
        record.serverId,
        record.credentialRevision,
        record.credentialIncarnationId,
        record.activeConnection,
    )

    private class RealLaneFactory(
        private val registry: ServerRegistryStore,
        private val fixture: MultiEndpointHttpsFixture,
    ) : OwnedDestinationLaneFactory {
        private val coordinator = OwnerAdmissionCoordinator()
        val opened = mutableListOf<OwnedDestinationLane>()
        val completedDisposals = mutableListOf<OwnedDestinationLane>()
        val pendingDisposals = mutableListOf<OwnedDestinationLane>()
        private val failingDisposalListeners = mutableMapOf<OwnedDestinationLane, AtomicBoolean>()
        var afterOpen: (OwnedDestinationLane) -> Unit = {}

        fun denyOwnerFromSibling(
            lane: OwnedDestinationLane,
            endpoint: MultiEndpointHttpsFixture.Endpoint,
            expectPersistenceFailure: Boolean = false,
        ) {
            val projection = RegistryServerConnectionStore(registry, lane.connectionStore.serverId)
            val sibling = CollieRepository(
                CollieApiClient(fixture.client, Json { ignoreUnknownKeys = true }),
                projection,
                OriginValidator(),
                ownerAdmissionCoordinator = coordinator,
            )
            try {
                val actor = requireNotNull(sibling.readContext())
                endpoint.pairingDenied()
                val response = runBlocking { sibling.snapshot(expectedContext = actor) }
                assertTrue(response is ApiResult.Failure)
                assertFalse(sibling.writesAllowed())
                assertEquals(
                    if (expectPersistenceFailure) CredentialRetirementFailure.PERSISTENCE_FAILED else null,
                    sibling.credentialRetirementFailure,
                )
            } finally {
                check(dispose(OwnedDestinationLane(sibling, projection)) is LaneCleanupResult.Complete)
            }
        }

        fun installFailingDisposalListener(lane: OwnedDestinationLane) {
            val failCleanup = AtomicBoolean(true)
            failingDisposalListeners[lane] = failCleanup
            lane.repository.onAuthorityRetired {
                if (failCleanup.get()) error("private cleanup detail")
            }
        }

        fun retryPendingDisposals() {
            pendingDisposals.toList().forEach { lane ->
                // Disposal retains its original callback snapshot. Recover that callback rather
                // than unregistering a live listener and pretending the original cleanup ran.
                failingDisposalListeners[lane]?.set(false)
                dispose(lane)
            }
        }

        override fun open(record: ServerRegistryRecord): OwnedDestinationLane {
            val projection = RegistryServerConnectionStore(registry, record.serverId)
            val repository = CollieRepository(
                CollieApiClient(fixture.client, Json { ignoreUnknownKeys = true }),
                projection,
                OriginValidator(),
                ownerAdmissionCoordinator = coordinator,
            )
            return OwnedDestinationLane(repository, projection).also {
                opened += it
                afterOpen(it)
            }
        }

        override fun dispose(lane: OwnedDestinationLane): LaneCleanupResult {
            lane.repository.dispose()
            if (!lane.repository.disposalComplete) {
                if (lane !in pendingDisposals) pendingDisposals += lane
                return LaneCleanupResult.Pending
            }
            lane.connectionStore.close()
            pendingDisposals -= lane
            failingDisposalListeners.remove(lane)
            if (lane !in completedDisposals) completedDisposals += lane
            return LaneCleanupResult.Complete
        }
    }

    private class FixtureCipher : SecretCipher {
        @Volatile var failEncryption = false

        override fun encrypt(plaintext: ByteArray): CipherEnvelope {
            check(!failEncryption) { "Registry persistence unavailable" }
            return CipherEnvelope(
                byteArrayOf(11), plaintext.map { (it.toInt() xor 0x5a).toByte() }.toByteArray(),
            )
        }

        override fun decrypt(envelope: CipherEnvelope): ByteArray =
            envelope.ciphertext.map { (it.toInt() xor 0x5a).toByte() }.toByteArray()
    }
}
