package com.lateapex.collie.multiserver

import com.lateapex.collie.data.*
import com.lateapex.collie.domain.*
import com.lateapex.collie.network.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

@RunWith(RobolectricTestRunner::class)
class LaneIdentityContractTest {
    private val json = Json { ignoreUnknownKeys = true }

    @Test fun identicalNumericActorsCannotDispatchPublishRetireOrInstallCopiesInSiblingLane() {
        MultiEndpointHttpsFixture().use { fixture ->
            val endpoint = fixture.endpoints.first()
            val registry = ContractServerRegistry()
            val server = SavedServer(ServerId.random(), "A", Connection(CollieOrigin(endpoint.baseUrl), "phone", endpoint.identity.token))
            registry.insert(server, "12345678-1234-1234-1234-123456789abc")
            val store = registry.projection(server.id)
            val api = CollieApiClient(fixture.client, json)
            val a = CollieRepository(api, store, OriginValidator())
            val b = CollieRepository(api, store, OriginValidator())
            val actorA = a.readContext()!!
            val actorB = b.readContext()!!
            assertEquals(actorA.key.connectionGeneration, actorB.key.connectionGeneration)
            assertEquals(actorA.navigationGeneration, actorB.navigationGeneration)
            assertNotSame(actorA.laneId, actorB.laneId)
            assertEquals(LaneOwner(server.id, "12345678-1234-1234-1234-123456789abc"), actorA.publicationLease()!!.owner)
            assertSame(actorA.laneId, actorA.publicationLease()!!.laneId)
            assertFalse(a.isCurrent(actorB)); assertFalse(b.isCurrent(actorA))
            assertTrue(runBlocking { a.snapshot(expectedContext = actorB) } is ApiResult.Failure)
            assertEquals(0, endpoint.server.requestCount)
            val selectionB = b.offlineSelection(Scope(), null)!!
            assertFalse(a.showSavedCopy(selectionB, 1))
            val events = mutableListOf<AuthorityRetirement>()
            a.onReadContextRetired(events::add).use {
                // Deliver a real successful response, then retire A before publication.
                endpoint.success(endpoint.snapshotResponse())
                a.beforeSnapshotPublicationForTesting = { a.selectScope(Scope(host = "other")) }
                assertTrue(runBlocking { a.snapshot(expectedContext = actorA) } is ApiResult.Failure)
            }
            val event = events.single { it.reason == AuthorityInvalidation.SCOPE_CHANGED }
            assertTrue(event.affects(actorA)); assertFalse(event.affects(actorB))
            val copiedA = json.decodeFromString(ScopedCustodyVersion.serializer(), json.encodeToString(ScopedCustodyVersion.serializer(), actorA.custodyVersion))
            val copiedB = json.decodeFromString(ScopedCustodyVersion.serializer(), json.encodeToString(ScopedCustodyVersion.serializer(), actorB.custodyVersion))
            assertTrue(event.affectsCustody(copiedA)); assertFalse(event.affectsCustody(copiedB))
            assertFalse(event.affectsCustody(copiedA.copy(publicationLaneStamp = null)))
            assertTrue(b.isCurrent(actorB))
            assertTrue(b.isOfflineSelectionCurrent(selectionB))
        }
    }

    @Test fun ownerRoutesAllLanesAndExactEventAckCannotReleaseAnotherLaneOrSuccessor() {
        val owner = LaneOwner(ServerId.random(), "inc-a")
        val a = LanePublicationLease(owner, LaneId.create(), 4, 100)
        val b = LanePublicationLease(owner, LaneId.create(), 4, 1)
        val successor = a.copy(owner = owner.copy(credentialIncarnation = "inc-b"))
        val laneBatch = LaneRetirementBatch(RetirementRoute.Lane(a), listOf(a, b, successor))
        assertEquals(setOf(a), laneBatch.recipients)
        val ownerBatch = LaneRetirementBatch(RetirementRoute.Owner(owner), listOf(a, b, successor))
        assertEquals(setOf(a, b), ownerBatch.recipients)
        assertFalse(ownerBatch.acknowledge(LaneRetirementAcknowledgement(laneBatch.eventId, a)))
        assertFalse(ownerBatch.acknowledge(LaneRetirementAcknowledgement(ownerBatch.eventId, successor)))
        assertFalse(ownerBatch.acknowledge(LaneRetirementAcknowledgement(ownerBatch.eventId, a.copy(laneId = LaneId.create()))))
        assertEquals(setOf(a, b), ownerBatch.pending())
        assertTrue(ownerBatch.acknowledge(LaneRetirementAcknowledgement(ownerBatch.eventId, a)))
        assertEquals(setOf(b), ownerBatch.pending())
        assertFalse(ownerBatch.acknowledge(LaneRetirementAcknowledgement(ownerBatch.eventId, a)))
        assertTrue(ownerBatch.acknowledge(LaneRetirementAcknowledgement(ownerBatch.eventId, b)))
        assertTrue(ownerBatch.pending().isEmpty())
    }

    @Test fun heldOldRepositoryCleanupDoesNotFenceOrAcknowledgeSuccessorIncarnation() {
        MultiEndpointHttpsFixture().use { fixture ->
            val endpoint = fixture.endpoints.first()
            val registry = ContractServerRegistry()
            val server = SavedServer(ServerId.random(), "A", Connection(CollieOrigin(endpoint.baseUrl), "phone", endpoint.identity.token))
            registry.insert(server, "12345678-1234-1234-1234-123456789abc")
            val store = registry.projection(server.id)
            val api = CollieApiClient(fixture.client, json)
            val a = CollieRepository(api, store, OriginValidator())
            val b = CollieRepository(api, store, OriginValidator())
            val actorA = a.readContext()!!
            val actorB = b.readContext()!!
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val failure = AtomicReference<Throwable?>()
            val held = AtomicReference<AuthorityRetirement>()
            val registration = a.onReadContextRetired { event ->
                if (event.reason == AuthorityInvalidation.SCOPE_CHANGED) {
                    held.set(event); entered.countDown()
                    check(release.await(5, TimeUnit.SECONDS))
                }
            }
            val worker = Thread {
                try { a.selectScope(Scope(host = "next")) } catch (error: Throwable) { failure.set(error) }
            }
            worker.start()
            try {
                assertTrue(entered.await(5, TimeUnit.SECONDS))
                assertTrue(b.isCurrent(actorB))
                val permanent = AuthorityRetirement(AuthorityInvalidation.DISCONNECTED, actorA.custodyOwner, true,
                    actorA.connection, actorA.connectionIncarnation, actorA.key.connectionGeneration, actorA.navigationGeneration,
                    laneId = actorA.laneId)
                assertTrue(permanent.affects(actorA)); assertTrue(permanent.affects(actorB))
                assertTrue(permanent.affectsCustody(actorB.custodyVersion.copy(connectionGeneration = 99, navigationGeneration = 999)))
                registry.replaceCredential(store.captureServerCommitted(), Connection(server.normalizedBaseUrl, "new", "new-token"))
                val successor = a.readContext()!!
                assertTrue(a.isCurrent(successor))
                assertFalse(held.get().affects(successor)); assertFalse(permanent.affects(successor))
                release.countDown(); worker.join(5000)
                assertFalse(worker.isAlive); assertNull(failure.get())
                assertTrue(a.isCurrent(successor))
            } finally { release.countDown(); worker.join(5000); registration.close() }
        }
    }

    @Test fun legacyMissingIncarnationAndProvenanceNeverAcquireCrossProcessRetirementAuthority() {
        val connection = Connection(CollieOrigin("https://example.test/"), "phone", "token")
        val lane = LaneId.create()
        val key = ScopedRequestKey(connection.origin.value, 0, "identity", 0, null, null, null, lane)
        val actor = ScopedReadContext(key, connection, 0, custodyProcessIdentity = "old-process", laneId = lane)
        assertNull(actor.publicationLease())
        val event = AuthorityRetirement(AuthorityInvalidation.DISCONNECTED, actor.custodyOwner, true,
            connection, null, 0, 0, processIdentity = "new-process", laneId = lane)
        assertFalse(event.affects(actor)); assertFalse(event.affectsCustody(actor.custodyVersion))
    }

    @Test fun temporaryOwnerRetirementIgnoresSiblingCountersButRequiresOriginalProcessAndIncarnation() {
        val connection = Connection(CollieOrigin("https://example.test/"), "phone", "token")
        val lane = LaneId.create()
        val key = ScopedRequestKey(connection.origin.value, 1, "identity", 0, null, null, null, lane)
        val actor = ScopedReadContext(key, connection, 10, connectionIncarnation = "inc-a", laneId = lane)
        val sibling = actor.custodyVersion.copy(connectionGeneration = 99, navigationGeneration = 999,
            publicationLaneStamp = LaneId.create().publicationStamp)
        for (reason in listOf(AuthorityInvalidation.ACCESS_FROZEN, AuthorityInvalidation.LEAD_CHANGED)) {
            val event = AuthorityRetirement(reason, actor.custodyOwner, true, connection, "inc-a", 1, 10, laneId = lane)
            assertTrue(event.affectsCustody(sibling))
            assertFalse(event.affectsCustody(sibling.copy(connectionIncarnation = "inc-b")))
            assertFalse(event.affectsCustody(sibling.copy(processIdentity = "another-process")))
            val legacy = AuthorityRetirement(reason, actor.custodyOwner, true, connection, null, 1, 10, laneId = lane)
            assertFalse(legacy.affectsCustody(sibling.copy(connectionIncarnation = null)))
        }
    }

    @Test fun realRepositoryNetworkFailureStaysLocalWhileForbiddenRefusalRoutesOwnerWide() {
        MultiEndpointHttpsFixture().use { fixture ->
            val endpoint = fixture.endpoints.first()
            val registry = ContractServerRegistry()
            val server = SavedServer(ServerId.random(), "A", Connection(CollieOrigin(endpoint.baseUrl), "phone", endpoint.identity.token))
            registry.insert(server)
            val store = registry.projection(server.id)
            val api = CollieApiClient(fixture.client, json)
            val a = CollieRepository(api, store, OriginValidator())
            val b = CollieRepository(api, store, OriginValidator())
            val actorA = a.readContext()!!
            val actorB = b.readContext()!!
            val events = mutableListOf<AuthorityRetirement>()
            a.onAuthorityRetired(events::add).use {
                endpoint.dropNextReplyAfterMutation() // Drops this GET response on the controlled TLS socket.
                val result = runBlocking { a.snapshot(expectedContext = actorA) } as ApiResult.Failure
                assertTrue(result.error is ApiFailure.Network)
                val ordinary = events.single()
                assertFalse(ordinary.retiresReadActor); assertFalse(ordinary.ownerWide)
                assertTrue(a.isCurrent(actorA)); assertTrue(b.isCurrent(actorB))
                assertFalse(ordinary.affects(actorB)); assertFalse(ordinary.affectsCustody(actorB.custodyVersion))
                endpoint.gatewayForbidden()
                assertTrue(runBlocking { a.snapshot(expectedContext = actorA) } is ApiResult.Failure)
                val refusal = events.last()
                assertTrue(refusal.retiresReadActor); assertTrue(refusal.ownerWide)
                assertTrue(refusal.affects(actorB)); assertTrue(refusal.affectsCustody(actorB.custodyVersion))
                assertFalse(a.isCurrent(actorA))
                // Owner-wide routing is delivered here; MS-013 will coordinate sibling admission.
            }
            a.dispose(); b.dispose()
        }
    }

    @Test fun unboundOrUnsupportedActorCannotExportArbitraryServerRouting() {
        val connection = Connection(CollieOrigin("https://example.test/"), "phone", "token")
        val key = ScopedRequestKey(connection.origin.value, 1, "identity", 0, null, null, null)
        val unbound = ScopedReadContext(key, connection, 1, connectionIncarnation = "inc-a")
        assertNull(unbound.publicationLease())
        val unsupported = ScopedReadContext(key, connection, 1, connectionIncarnation = "inc-a",
            committedServerId = ServerId.random())
        assertNull(unsupported.publicationLease())
    }
}
